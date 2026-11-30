package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import munit.FunSuite
import nebflow.dropbox.{ChunkedSendLoop, ChunkedTransfer}
import nebflow.neblink.attachment.*
import nebflow.neblink.core.*
import nebflow.neblink.misc.*
import nebflow.shared.{AttachContract, TransferContract}

import java.net.InetSocketAddress
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.collection.mutable.ListBuffer

/**
 * 统一传输契约 Step 1 隔离回归（合成数据 + 本机 127.0.0.1 回环桩，不连生产）：
 *   1. [[TransferContract]] 共享裁决（重试分类、权威断点、整件校验、与 [[ChunkedSendLoop.isRetryable]] 同源）；
 *   2. [[AttachUpload]] + 真 [[NeblinkClient]] + 真盘读与 SHA-256：
 *      - 旧服务端无 `receivedBytes` 时诚实从 0 上传（不伪装续传）；
 *      - 权威 `receivedBytes` 断点恢复（跳过已落盘分块）；
 *      - `receivedBytes == totalBytes` 且 `wholeSha256` 匹配时幂等完成；缺摘要不伪装完成、摘要不符拒收、越界偏移拒收；
 *      - 永久拒绝（403/422）零重试，瞬态错误（429/503）按策略重试并可恢复；
 *      - 取消钩子立即停止后续分块并返回 `Failure.Cancelled`。
 */
class AttachUploadTransferContractSpec extends FunSuite:

  private val zeroDelayPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit)

  private final class StubAttachServer(
    e1Response: (String, Long, String) => (Int, String),
    e2Handler: (Long, String, Int) => (Int, String)
  ):
    val e1Calls = new AtomicInteger(0)
    val chunkRequests: ListBuffer[(Long, Int, String)] = ListBuffer.empty
    private var server: HttpServer = null

    def start(): String =
      val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      s.createContext(
        "/",
        (ex: HttpExchange) =>
          val path = ex.getRequestURI.getPath
          val query = Option(ex.getRequestURI.getRawQuery).getOrElse("")
          val bodyBytes = ex.getRequestBody.readAllBytes()
          val (code, resp) =
            if path.startsWith("/api/device/") then
              (200, """{"token":"stub-session","networkId":"n1","deviceId":"d1","peers":[]}""")
            else if path.endsWith("/attachments") then
              e1Calls.incrementAndGet()
              val bodyStr = new String(bodyBytes, "UTF-8")
              val json = io.circe.parser.parse(bodyStr).getOrElse(io.circe.Json.Null)
              val name = json.hcursor.get[String]("name").getOrElse("")
              val size = json.hcursor.get[Long]("size").getOrElse(0L)
              val sha = json.hcursor.get[String]("sha256").getOrElse("")
              e1Response(name, size, sha)
            else if path.contains("/chunks") then
              val offset = query
                .split("&")
                .find(_.startsWith("offset="))
                .flatMap(_.drop("offset=".length).toLongOption)
                .getOrElse(-1L)
              val headerSha = Option(ex.getRequestHeaders.getFirst("X-Chunk-Sha256")).getOrElse("")
              val actualSha = ChunkedTransfer.sha256Hex(bodyBytes)
              val attemptIdx = chunkRequests.synchronized {
                chunkRequests += ((offset, bodyBytes.length, headerSha))
                chunkRequests.size
              }
              if headerSha != actualSha then (422, """{"error":"CHUNK_DIGEST_MISMATCH"}""")
              else e2Handler(offset, actualSha, attemptIdx)
            else (404, """{"error":"not_found"}""")

          val out = resp.getBytes("UTF-8")
          ex.getResponseHeaders.add("Content-Type", "application/json")
          ex.sendResponseHeaders(code, out.length.toLong)
          val os = ex.getResponseBody
          os.write(out)
          os.close()
      )
      s.start()
      server = s
      s"http://127.0.0.1:${s.getAddress.getPort}"

    def stop(): Unit =
      if server != null then server.stop(0)

  private def withTempFile(bytes: Array[Byte])(f: (os.Path, String) => Unit): Unit =
    val dir = os.temp.dir()
    val path = dir / "synthetic.bin"
    try
      os.write.over(path, bytes)
      val sha = NeblinkFiles.sha256OfFile(path)
      f(path, sha)
    finally os.remove.all(dir)

  private def mkClient(baseUrl: String): NeblinkClient =
    val c = new NeblinkClient(NeblinkServerConfig(url = baseUrl, networkId = "n1", secret = "s1"), serverPort = 1)
    c.login("dev-1", "TestHost", "linux", List(NeblinkEndpoint("127.0.0.1", 1, "lan"))).unsafeRunSync()
    c

  // ── 1. TransferContract 共享纯契约断言 ──────────────────────────────────────

  test("TransferContract.classifyHttpError separates permanent rejections from transient errors") {
    assertEquals(TransferContract.classifyHttpError(Some(400), "HTTP 400: bad"), TransferContract.RetryClass.Permanent)
    assertEquals(
      TransferContract.classifyHttpError(Some(401), "HTTP 401: unauth"),
      TransferContract.RetryClass.Permanent
    )
    assertEquals(
      TransferContract.classifyHttpError(Some(403), "HTTP 403: forbidden"),
      TransferContract.RetryClass.Permanent
    )
    assertEquals(
      TransferContract.classifyHttpError(Some(404), "HTTP 404: missing"),
      TransferContract.RetryClass.Permanent
    )
    assertEquals(
      TransferContract.classifyHttpError(Some(413), "HTTP 413: too large"),
      TransferContract.RetryClass.Permanent
    )
    assertEquals(
      TransferContract.classifyHttpError(Some(422), "HTTP 422: invalid"),
      TransferContract.RetryClass.Permanent
    )
    assertEquals(TransferContract.classifyHttpError(None, "Not logged in"), TransferContract.RetryClass.Permanent)

    assertEquals(
      TransferContract.classifyHttpError(Some(408), "HTTP 408: timeout"),
      TransferContract.RetryClass.Retryable
    )
    assertEquals(
      TransferContract.classifyHttpError(Some(429), "HTTP 429: rate limit"),
      TransferContract.RetryClass.Retryable
    )
    assertEquals(TransferContract.classifyHttpError(Some(500), "HTTP 500: err"), TransferContract.RetryClass.Retryable)
    assertEquals(TransferContract.classifyHttpError(Some(503), "HTTP 503: busy"), TransferContract.RetryClass.Retryable)
    assertEquals(
      TransferContract.classifyHttpError(None, "Connection reset by peer"),
      TransferContract.RetryClass.Retryable
    )
  }

  test("TransferContract.decideResume enforces honest capability and whole-file integrity") {
    val whole = "a" * 64
    val other = "b" * 64
    assertEquals(
      TransferContract.decideResume(None, None, 100L, whole),
      TransferContract.ResumeDecision
        .StartFresh(supported = false, "server did not report authoritative receivedBytes; starting from offset 0")
    )
    assertEquals(
      TransferContract.decideResume(Some(0L), None, 100L, whole),
      TransferContract.ResumeDecision
        .StartFresh(supported = true, "server reported receivedBytes=0; starting from offset 0")
    )
    assertEquals(
      TransferContract.decideResume(Some(50L), None, 100L, whole),
      TransferContract.ResumeDecision.ResumeAt(50L)
    )
    assertEquals(
      TransferContract.decideResume(Some(100L), Some(whole), 100L, whole),
      TransferContract.ResumeDecision.AlreadyComplete(whole)
    )
    TransferContract.decideResume(Some(100L), None, 100L, whole) match
      case TransferContract.ResumeDecision.StartFresh(false, _) => ()
      case other => fail(s"expected StartFresh(false), got $other")
    TransferContract.decideResume(Some(100L), Some(other), 100L, whole) match
      case TransferContract.ResumeDecision.InvalidResumeState(AttachContract.Codes.WholeDigestMismatch, _) => ()
      case otherRes => fail(s"expected WholeDigestMismatch, got $otherRes")
    TransferContract.decideResume(Some(101L), None, 100L, whole) match
      case TransferContract.ResumeDecision.InvalidResumeState("INVALID_RESUME_OFFSET", _) => ()
      case otherRes => fail(s"expected INVALID_RESUME_OFFSET, got $otherRes")
  }

  test("TransferContract.isRetryableCode matches ChunkedSendLoop.isRetryable") {
    val allCodes = List(
      AttachContract.Codes.AttachTooLarge,
      AttachContract.Codes.AttachTooMany,
      AttachContract.Codes.WholeDigestMismatch,
      AttachContract.Codes.UnsupportedProtocol,
      AttachContract.Codes.QueueFull,
      AttachContract.Codes.InvalidArgument,
      AttachContract.Codes.PeerUnreachable,
      AttachContract.Codes.ChunkDigestMismatch
    )
    allCodes.foreach { code =>
      val err = AttachContract.AttachError(code, "msg")
      assertEquals(ChunkedSendLoop.isRetryable(err), TransferContract.isRetryableCode(code), s"code=$code")
    }
  }

  // ── 2. AttachUpload 合成数据端到端隔离回归 ────────────────────────────────

  test("AttachUpload legacy server without receivedBytes starts from offset 0 and sends all chunks") {
    val size = AttachContract.ChunkSize + 1024
    val data = Array.tabulate[Byte](size)(i => (i % 251).toByte)
    withTempFile(data) { (path, sha) =>
      val stub = new StubAttachServer(
        e1Response = (_, _, _) => (200, """{"attachmentId":"att-legacy"}"""),
        e2Handler = (offset, _, _) => (200, s"""{"receivedBytes":${offset + 1}}""")
      )
      val url = stub.start()
      try
        val seenProgress = ListBuffer.empty[AttachUpload.Progress]
        val hooks = AttachUpload.Hooks(onChunk = p => IO { seenProgress += p; () })
        val res =
          AttachUpload.uploadFile(mkClient(url), "f1", path, "synthetic.bin", hooks, zeroDelayPolicy).unsafeRunSync()
        assertEquals(res, Right(AttachUpload.Uploaded("att-legacy", "synthetic.bin", size.toLong, sha)))
        assertEquals(stub.chunkRequests.map(_._1).toList, List(0L, AttachContract.ChunkSize.toLong))
        assertEquals(seenProgress.map(_.bytesSent).toList, List(AttachContract.ChunkSize.toLong, size.toLong))
      finally stub.stop()
    }
  }

  test("AttachUpload resumes from authoritative receivedBytes and skips already-landed chunks") {
    val size = AttachContract.ChunkSize + 2048
    val data = Array.tabulate[Byte](size)(i => ((i * 7) % 251).toByte)
    withTempFile(data) { (path, sha) =>
      val stub = new StubAttachServer(
        e1Response =
          (_, _, _) => (200, s"""{"attachmentId":"att-resume","receivedBytes":${AttachContract.ChunkSize}}"""),
        e2Handler = (_, _, _) => (200, s"""{"receivedBytes":$size,"wholeSha256":"$sha"}""")
      )
      val url = stub.start()
      try
        val seenProgress = ListBuffer.empty[AttachUpload.Progress]
        val hooks = AttachUpload.Hooks(onChunk = p => IO { seenProgress += p; () })
        val res =
          AttachUpload.uploadFile(mkClient(url), "f1", path, "synthetic.bin", hooks, zeroDelayPolicy).unsafeRunSync()
        assertEquals(res, Right(AttachUpload.Uploaded("att-resume", "synthetic.bin", size.toLong, sha)))
        assertEquals(stub.chunkRequests.map(_._1).toList, List(AttachContract.ChunkSize.toLong))
        assertEquals(seenProgress.map(_.bytesSent).toList, List(size.toLong))
      finally stub.stop()
    }
  }

  test("AttachUpload completes idempotently when receivedBytes == totalBytes and wholeSha256 matches") {
    val data = "idempotent-payload".getBytes("UTF-8")
    withTempFile(data) { (path, sha) =>
      val stub = new StubAttachServer(
        e1Response = (_, sz, _) => (200, s"""{"attachmentId":"att-done","receivedBytes":$sz,"wholeSha256":"$sha"}"""),
        e2Handler = (_, _, _) => (500, """{"error":"should_not_be_called"}""")
      )
      val url = stub.start()
      try
        val res = AttachUpload
          .uploadFile(mkClient(url), "f1", path, "synthetic.bin", retryPolicy = zeroDelayPolicy)
          .unsafeRunSync()
        assertEquals(res, Right(AttachUpload.Uploaded("att-done", "synthetic.bin", data.length.toLong, sha)))
        assertEquals(stub.chunkRequests.size, 0)
      finally stub.stop()
    }
  }

  test(
    "AttachUpload refuses to fake completion when wholeSha256 is missing or mismatched, and rejects out-of-bounds offset"
  ) {
    val data = "integrity-check-payload".getBytes("UTF-8")
    withTempFile(data) { (path, sha) =>
      // Case A: receivedBytes == totalBytes WITHOUT wholeSha256 => must re-upload from 0, not fake completion
      val stubNoDigest = new StubAttachServer(
        e1Response = (_, sz, _) => (200, s"""{"attachmentId":"att-nodigest","receivedBytes":$sz}"""),
        e2Handler = (_, _, _) => (200, s"""{"receivedBytes":${data.length},"wholeSha256":"$sha"}""")
      )
      val urlA = stubNoDigest.start()
      try
        val resA = AttachUpload
          .uploadFile(mkClient(urlA), "f1", path, "synthetic.bin", retryPolicy = zeroDelayPolicy)
          .unsafeRunSync()
        assertEquals(resA, Right(AttachUpload.Uploaded("att-nodigest", "synthetic.bin", data.length.toLong, sha)))
        assertEquals(stubNoDigest.chunkRequests.map(_._1).toList, List(0L))
      finally stubNoDigest.stop()

      // Case B: receivedBytes == totalBytes WITH mismatched wholeSha256 => fail loudly, 0 chunks sent
      val stubMismatch = new StubAttachServer(
        e1Response =
          (_, sz, _) => (200, s"""{"attachmentId":"att-badsha","receivedBytes":$sz,"wholeSha256":"${"0" * 64}"}"""),
        e2Handler = (_, _, _) => (500, """{"error":"should_not_be_called"}""")
      )
      val urlB = stubMismatch.start()
      try
        val resB = AttachUpload
          .uploadFile(mkClient(urlB), "f1", path, "synthetic.bin", retryPolicy = zeroDelayPolicy)
          .unsafeRunSync()
        resB match
          case Left(f @ AttachUpload.Failure.Failed(_)) if AttachUpload.errorCode(f) == "whole_digest_mismatch" => ()
          case other => fail(s"expected whole_digest_mismatch, got $other")
        assertEquals(stubMismatch.chunkRequests.size, 0)
      finally stubMismatch.stop()

      // Case C: out-of-bounds receivedBytes > totalBytes => fail loudly, 0 chunks sent
      val stubOob = new StubAttachServer(
        e1Response = (_, sz, _) => (200, s"""{"attachmentId":"att-oob","receivedBytes":${sz + 10}}"""),
        e2Handler = (_, _, _) => (500, """{"error":"should_not_be_called"}""")
      )
      val urlC = stubOob.start()
      try
        val resC = AttachUpload
          .uploadFile(mkClient(urlC), "f1", path, "synthetic.bin", retryPolicy = zeroDelayPolicy)
          .unsafeRunSync()
        resC match
          case Left(f @ AttachUpload.Failure.Failed(_)) if AttachUpload.errorCode(f) == "invalid_attachment" => ()
          case other => fail(s"expected invalid_attachment, got $other")
        assertEquals(stubOob.chunkRequests.size, 0)
      finally stubOob.stop()
    }
  }

  test("AttachUpload does not retry permanent 4xx rejections (403/422) and retries transient 429/503") {
    val data = "retry-classification".getBytes("UTF-8")
    withTempFile(data) { (path, sha) =>
      // Permanent 403 -> exactly 1 attempt (0 retries)
      val stub403 = new StubAttachServer(
        e1Response = (_, _, _) => (200, """{"attachmentId":"att-403"}"""),
        e2Handler = (_, _, _) => (403, """{"error":"forbidden"}""")
      )
      val url403 = stub403.start()
      try
        val res403 = AttachUpload
          .uploadFile(mkClient(url403), "f1", path, "synthetic.bin", retryPolicy = zeroDelayPolicy)
          .unsafeRunSync()
        res403 match
          case Left(f @ AttachUpload.Failure.Failed(_)) if AttachUpload.errorCode(f) == "forbidden" => ()
          case other => fail(s"expected forbidden, got $other")
        assertEquals(stub403.chunkRequests.size, 1)
      finally stub403.stop()

      // Transient 503 on first 2 attempts, 200 on 3rd attempt -> succeeds!
      val stub503Recover = new StubAttachServer(
        e1Response = (_, _, _) => (200, """{"attachmentId":"att-503"}"""),
        e2Handler = (_, _, attempt) =>
          if attempt <= 2 then (503, """{"error":"busy"}""")
          else (200, s"""{"receivedBytes":${data.length},"wholeSha256":"$sha"}""")
      )
      val url503 = stub503Recover.start()
      try
        val res503 = AttachUpload
          .uploadFile(mkClient(url503), "f1", path, "synthetic.bin", retryPolicy = zeroDelayPolicy)
          .unsafeRunSync()
        assertEquals(res503, Right(AttachUpload.Uploaded("att-503", "synthetic.bin", data.length.toLong, sha)))
        assertEquals(stub503Recover.chunkRequests.size, 3)
      finally stub503Recover.stop()

      // Transient 429 exhausting maxRetries=2 -> 3 attempts then rate_limited
      val stub429Exhaust = new StubAttachServer(
        e1Response = (_, _, _) => (200, """{"attachmentId":"att-429"}"""),
        e2Handler = (_, _, _) => (429, """{"error":"rate_limited"}""")
      )
      val url429 = stub429Exhaust.start()
      try
        val res429 = AttachUpload
          .uploadFile(mkClient(url429), "f1", path, "synthetic.bin", retryPolicy = zeroDelayPolicy)
          .unsafeRunSync()
        res429 match
          case Left(f @ AttachUpload.Failure.Failed(_)) if AttachUpload.errorCode(f) == "rate_limited" => ()
          case other => fail(s"expected rate_limited, got $other")
        assertEquals(stub429Exhaust.chunkRequests.size, 3)
      finally stub429Exhaust.stop()
    }
  }

  test("AttachUpload stops before next chunk when cancelled hook flips") {
    val size = AttachContract.ChunkSize + 512
    val data = Array.tabulate[Byte](size)(i => (i % 199).toByte)
    withTempFile(data) { (path, _) =>
      val cancelFlag = new AtomicBoolean(false)
      val stub = new StubAttachServer(
        e1Response = (_, _, _) => (200, """{"attachmentId":"att-cancel"}"""),
        e2Handler = (offset, _, _) =>
          cancelFlag.set(true)
          (200, s"""{"receivedBytes":${offset + 1}}""")
      )
      val url = stub.start()
      try
        val hooks = AttachUpload.Hooks(cancelled = IO(cancelFlag.get()))
        val res =
          AttachUpload.uploadFile(mkClient(url), "f1", path, "synthetic.bin", hooks, zeroDelayPolicy).unsafeRunSync()
        assertEquals(res, Left(AttachUpload.Failure.Cancelled))
        assertEquals(stub.chunkRequests.size, 1)
      finally stub.stop()
    }
  }

end AttachUploadTransferContractSpec
