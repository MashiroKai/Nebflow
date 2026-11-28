package nebflow.neblink

import cats.effect.IO
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import munit.CatsEffectSuite
import nebflow.neblink.attachment.AttachUpload
import nebflow.neblink.core.{NeblinkClient, NeblinkEndpoint, NeblinkServerConfig}

import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.concurrent.duration.*

/**
 * #3334 稳定性优先 —— **隔离合成夹具**（in-process loopback fake server）。
 *
 * 口径申报（禁读成端到端）：
 *   - 被驱动的是**真实**生产代码：`NeblinkClient`（真实 JDK HttpClient、真实鉴权头、真实超时）
 *     + `AttachUpload`（真实 E1/E2 分块驱动、真实 sha256、真实重试）。
 *   - 被替换的只有**服务端**：一个 127.0.0.1 的 `HttpServer`，按契约 §B.1 应答 E1/E2/E3/E4。
 *     `offset <= receivedBytes ⇒ 截断重写` 的服务端续传语义由本夹具**按文档实现**（模型，
 *     非真服务端）——涉及该语义的结论一律标「模型内结论」。
 *   - 不用 Mac↔Windows 在途链路、不写生产数据根、不碰凭据、不访问外网（全 127.0.0.1）。
 *
 * 记分口径（稳定性验收）：成功率、恢复时间、重复传输字节、完整性。吞吐不作主判据。
 */
class NeblinkAttachStabilityFixtureSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 180.seconds

  // ── 合成夹具：极小的分块边界（协议块大小是会话参数，AttachUpload 固定用 AttachContract.ChunkSize，
  //    故文件大小必须 ≥ 2 块才能造出「中途失败」。这里用 8.6 MiB 级合成件，落临时目录。）──
  private val ChunkBytes = 4 * 1024 * 1024

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"$b%02x").mkString

  private def sha256File(p: os.Path): String =
    val d = MessageDigest.getInstance("SHA-256")
    val in = os.read.inputStream(p)
    try
      val buf = new Array[Byte](64 * 1024)
      var n = in.read(buf)
      while n > 0 do
        d.update(buf, 0, n)
        n = in.read(buf)
    finally in.close()
    d.digest().map(b => f"$b%02x").mkString

  private def makeSource(dir: os.Path, name: String, size: Long): IO[os.Path] =
    IO.blocking {
      val p = dir / name
      val rnd = new java.util.Random(7L)
      val buf = new Array[Byte](64 * 1024)
      val out = os.write.outputStream(p, createFolders = true)
      try
        var remaining = size
        while remaining > 0 do
          val n = math.min(buf.length.toLong, remaining).toInt
          rnd.nextBytes(buf)
          out.write(buf, 0, n)
          remaining -= n
      finally out.close()
      p
    }

  // ─────────────────────────────── 假服务端 ───────────────────────────────

  /** 每次 E2 尝试的观测记录（offset、字节数、注入后返回的状态码）。 */
  final case class ChunkAttempt(offset: Long, bytes: Int, status: Int)

  /**
   * 假 NebLink 服务端（仅好友附件腿的四条端点）。
   *
   * `policy(offset, attemptSeqAtOffset)` ⇒ Some(status) 表示按该状态码**拒绝本次**（并计入
   * 尝试记录）；None 表示正常接受。服务端状态 = 「已落盘前缀」按文档语义截断重写。
   */
  private final class FakeAttachServer(policy: (Long, Int) => Option[Int] = (_, _) => None):
    val attachments = mutable.LinkedHashMap[String, mutable.ArrayBuffer[Byte]]()
    val attempts = mutable.ListBuffer[ChunkAttempt]()
    val attemptByOffset = mutable.Map[Long, Int]()
    val totalPostBytes = new AtomicInteger(0)
    val probeRequests = new AtomicInteger(0)   // GET /api/attachments/{id} （E3 探针/下载）
    val receivedCalls = new AtomicInteger(0)   // POST .../received （E4）
    val e1Bodies = mutable.ListBuffer[String]()
    var lastDownloadStatus: Int = 0

    private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    private var seq = 0

    private def respond(ex: HttpExchange, status: Int, body: Array[Byte], headers: Map[String, String] = Map.empty): Unit =
      headers.foreach { case (k, v) => ex.getResponseHeaders.add(k, v) }
      ex.sendResponseHeaders(status, body.length.toLong)
      val os = ex.getResponseBody
      try os.write(body)
      finally os.close()

    private def json(ex: HttpExchange, status: Int, body: String): Unit =
      respond(ex, status, body.getBytes("UTF-8"), Map("Content-Type" -> "application/json"))

    def start(): String =
      server.createContext(
        "/api/device/login",
        ex => {
          ex.getRequestBody.readAllBytes()
          json(ex, 200, """{"token":"fixture-token","networkId":"n1","deviceId":"d1","peers":[]}""")
        }
      )
      server.createContext(
        "/api/friends/",
        ex => {
          val body = new String(ex.getRequestBody.readAllBytes(), "UTF-8")
          seq += 1
          val id = s"att-$seq"
          e1Bodies += body
          attachments.update(id, mutable.ArrayBuffer.empty[Byte])
          json(ex, 201, s"""{"attachmentId":"$id","receivedBytes":0,"state":"uploading"}""")
        }
      )
      server.createContext(
        "/api/attachments/",
        ex => handleAttachment(ex)
      )
      server.start()
      s"http://127.0.0.1:${server.getAddress.getPort}"

    def stop(): Unit = server.stop(0)

    private def handleAttachment(ex: HttpExchange): Unit =
      val path = ex.getRequestURI.getPath
      val parts = path.split("/").filter(_.nonEmpty) // api attachments <id> [chunks|received]
      val id = if parts.length >= 3 then parts(2) else ""
      val tail = if parts.length >= 4 then parts(3) else ""
      val buf = attachments.getOrElse(id, mutable.ArrayBuffer.empty[Byte])
      if tail == "chunks" then
        val q = Option(ex.getRequestURI.getQuery).getOrElse("")
        val offset = q.split("&").collectFirst { case s if s.startsWith("offset=") => s.drop(7).toLong }.getOrElse(0L)
        val bytes = ex.getRequestBody.readAllBytes()
        val declared = Option(ex.getRequestHeaders.getFirst("X-Chunk-Sha256")).getOrElse("")
        val attemptNo = attemptByOffset.getOrElse(offset, 0) + 1
        attemptByOffset.update(offset, attemptNo)
        totalPostBytes.addAndGet(bytes.length)
        policy(offset, attemptNo) match
          case Some(status) =>
            attempts += ChunkAttempt(offset, bytes.length, status)
            json(ex, status, s"""{"error":"fixture injected $status"}""")
          case None =>
            attempts += ChunkAttempt(offset, bytes.length, 200)
            val computed = sha256Hex(bytes)
            if computed != declared then json(ex, 422, s"""{"error":"CHUNK_DIGEST_MISMATCH"}""")
            else
              // 文档语义（§B.1 E2）：offset <= receivedBytes ⇒ 截断重写。
              if offset <= buf.length then
                buf.remove(offset.toInt, buf.length - offset.toInt)
                buf.appendAll(bytes)
                json(ex, 200, s"""{"attachmentId":"$id","receivedBytes":${buf.length},"state":"uploading"}""")
              else
                json(ex, 409, s"""{"error":"OFFSET_OUT_OF_RANGE","receivedBytes":${buf.length}}""")
      else if tail == "received" then
        receivedCalls.incrementAndGet()
        ex.getRequestBody.readAllBytes()
        json(ex, 200, """{"state":"deleted"}""")
      else
        probeRequests.incrementAndGet()
        val body = buf.toArray
        lastDownloadStatus = 200
        respond(ex, 200, body, Map("x-attachment-sha256" -> sha256Hex(body), "Content-Type" -> "application/octet-stream"))

    def storedBytes(id: String): Array[Byte] = attachments.getOrElse(id, mutable.ArrayBuffer.empty[Byte]).toArray

  private def withServer[A](policy: (Long, Int) => Option[Int] = (_, _) => None)(
    use: (FakeAttachServer, String) => IO[A]
  ): IO[A] =
    IO.blocking {
      val s = new FakeAttachServer(policy)
      s -> s.start()
    }.flatMap { case (s, url) =>
      use(s, url).guarantee(IO.blocking(s.stop()))
    }

  private def clientFor(url: String): NeblinkClient =
    val c = new NeblinkClient(NeblinkServerConfig(url = url, networkId = "n1", secret = "s"), 0)
    c

  private def login(c: NeblinkClient): IO[Unit] =
    c.login("d1", "fixture", "windows", List(NeblinkEndpoint("127.0.0.1", 1, "lan")))
      .flatMap(r => IO(assert(r.isRight, s"fixture login failed: $r")))

  private def withDirs[A](f: os.Path => IO[A]): IO[A] =
    IO.blocking(os.temp.dir(prefix = "nb-attach-fixture-")).flatMap { dir =>
      f(dir).guarantee(IO.blocking(os.remove.all(dir)).handleErrorWith(_ => IO.unit))
    }

  private def emit(line: String): Unit = println(s"EVIDENCE|$line")

  // ─────────────────────────────── 用例 ───────────────────────────────

  test("S1 可恢复失败：单次 500 抖动 ⇒ 同 offset 重试 1 次后成功；重复字节 = 1 块") {
    val errOffset = 1L * ChunkBytes
    withServer((offset, attempt) => if offset == errOffset && attempt == 1 then Some(500) else None) { (srv, url) =>
      withDirs { dir =>
        val size = 2L * ChunkBytes + 200_000L
        for
          src <- makeSource(dir, "s1.bin", size)
          sha = sha256File(src)
          c = clientFor(url)
          _ <- login(c)
          progress = mutable.ListBuffer.empty[(Int, Long)]
          out <- AttachUpload.uploadFile(
            c,
            "conv-1",
            src,
            "s1.bin",
            AttachUpload.Hooks(onChunk = p => IO(progress += (p.chunkIndex -> p.bytesSent)))
          )
          _ = assert(out.isRight, s"S1 upload should recover, got $out")
          up = out.toOption.get
          stored = srv.storedBytes(up.attachmentId)
          _ = assertEquals(stored.length, size.toInt)
          _ = assertEquals(sha256Hex(stored), sha)
          _ = assertEquals(sha, up.sha256, "client-returned digest must be the local whole-file digest")
          attempts = srv.attempts.toList
          _ = emit(s"S1 size=$size chunks=${progress.size} posts=${attempts.size} " +
            s"retry_offsets=${attempts.filter(_.status != 200).map(_.offset).distinct} " +
            s"total_post_bytes=${srv.totalPostBytes.get} duplicate_bytes=${srv.totalPostBytes.get - size} " +
            s"restored_sha_match=${sha256Hex(stored) == sha} probes=${srv.probeRequests.get} e4=${srv.receivedCalls.get}")
          _ = assertEquals(attempts.count(_.status != 200), 1, "exactly one injected failure")
          _ = assertEquals(attempts.size, 3 + 1, "3 chunks + exactly 1 retry (retry budget = 1)")
          _ = assertEquals(srv.probeRequests.get, 0, "upload leg issues no resume probe")
          _ = assertEquals(srv.receivedCalls.get, 0, "E4 is not part of the upload path")
          _ = assertEquals(progress.map(_._1).toList, List(0, 1, 2), "progress only after server-confirmed chunks")
        yield ()
      }
    }
  }

  test("S2 连续失败 ⇒ 终止：每块仅 1 次重试（共 2 次尝试），失败不报完成") {
    val errOffset = 1L * ChunkBytes
    withServer((offset, _) => if offset == errOffset then Some(500) else None) { (srv, url) =>
      withDirs { dir =>
        val size = 2L * ChunkBytes + 200_000L
        for
          src <- makeSource(dir, "s2.bin", size)
          c = clientFor(url)
          _ <- login(c)
          out <- AttachUpload.uploadFile(c, "conv-2", src, "s2.bin")
          attempts = srv.attempts.toList
          _ = emit(s"S2 result=${out.left.toOption.map(_.render)} attempts_at_err=${attempts.count(_.offset == errOffset)} " +
            s"total_attempts=${attempts.size} last_status=${attempts.last.status} " +
            s"server_prefix_bytes=${srv.attachments.head._2.length}")
          _ = assert(out.isLeft, "S2 must fail, never report completion")
          _ = assertEquals(attempts.count(_.offset == errOffset), 2, "1 initial + exactly 1 retry ⇒ then terminal")
          _ = assertEquals(attempts.last.status, 500)
        yield ()
      }
    }
  }

  test("S3 恢复成本：失败后第二次运行从 offset 0 重发（无客户端续传指针 ⇒ 已确认前缀全部重传）") {
    val errOffset = 2L * ChunkBytes
    // offset 2 的前两次尝试（= 第一轮的初次 + 唯一重试）都失败 ⇒ 第一轮终止；
    // 第三次尝试来自**第二个 client 实例**（模拟进程重启后重跑）⇒ 成功。
    withServer((offset, attempt) => if offset == errOffset && attempt <= 2 then Some(500) else None) { (srv, url) =>
      withDirs { dir =>
        val size = 2L * ChunkBytes + 200_000L
        for
          src <- makeSource(dir, "s3.bin", size)
          sha = sha256File(src)
          // 第 1 次运行：两连败 ⇒ 必失败（模拟用户看到失败）
          c1 = clientFor(url)
          _ <- login(c1)
          first <- AttachUpload.uploadFile(c1, "conv-3", src, "s3.bin")
          _ = assert(first.isLeft, "first run must fail after burning the retry budget")
          firstRunPostBytes <- IO.pure(srv.totalPostBytes.get)
          prefixAfterFirst = srv.attachments.head._2.length
          // 第 2 次运行：全新 client（= 进程重启后）—— 无任何共享内存状态
          c2 = clientFor(url)
          _ <- login(c2)
          out2 <- AttachUpload.uploadFile(c2, "conv-3", src, "s3.bin", AttachUpload.Hooks.none)
          totalPostBytes = srv.totalPostBytes.get
          stored = srv.storedBytes(out2.toOption.get.attachmentId)
          _ = emit(s"S3 first_run_post_bytes=$firstRunPostBytes server_prefix_after_first=$prefixAfterFirst " +
            s"total_post_bytes=$totalPostBytes duplicate_bytes=${totalPostBytes - size} duplicate_ratio=" +
            f"${totalPostBytes.toDouble / size.toDouble}%.3f post_restart_offsets_start=0 " +
            s"probes=${srv.probeRequests.get} final_sha_match=${sha256Hex(stored) == sha}")
          _ = assert(out2.isRight)
          _ = assertEquals(sha256Hex(stored), sha)
          // 关键判据：恢复不是「接着传」，而是把服务端已持有的前缀又传了一遍。
          _ = assert(totalPostBytes >= size + prefixAfterFirst,
            s"expected full re-send after restart: total=$totalPostBytes, prefix=$prefixAfterFirst, size=$size")
        yield ()
      }
    }
  }

  test("S4 重复投递幂等（模型内）：同一 offset 重放 ⇒ 截断重写，字节数不增长、内容不变") {
    val errOffset = 2L * ChunkBytes
    withServer((offset, attempt) => if offset == errOffset && attempt == 1 then Some(500) else None) { (srv, url) =>
      withDirs { dir =>
        val size = 2L * ChunkBytes + 200_000L
        for
          src <- makeSource(dir, "s4.bin", size)
          sha = sha256File(src)
          c = clientFor(url)
          _ <- login(c)
          out <- AttachUpload.uploadFile(c, "conv-4", src, "s4.bin")
          id = out.toOption.get.attachmentId
          before = srv.storedBytes(id).length
          // 显式重放最后一次已确认的块（ack 丢失 / 重试风暴的等价形态）
          lastOffset = 2L * ChunkBytes
          // 直接把整块再投一次（服务端会截断到 offset 再写）
          whole = java.nio.file.Files.readAllBytes(src.toNIO)
          chunk = whole.slice(lastOffset.toInt, whole.length)
          _ <- c.uploadAttachmentChunk(id, lastOffset, chunk, sha256Hex(chunk))
          after = srv.storedBytes(id)
          _ = emit(s"S4 bytes_before=$before bytes_after=${after.length} grown=${after.length - before} " +
            s"content_unchanged=${sha256Hex(after) == sha}")
          _ = assertEquals(after.length, before, "replay must not grow the stored prefix")
          _ = assertEquals(sha256Hex(after), sha)
        yield ()
      }
    }
  }

  test("S5 终止类错误也被重试一次，且最终码一律折叠为 upload_failed（分类锚被包装文案打断）") {
    val errOffset = 1L * ChunkBytes
    withServer((offset, _) => if offset == errOffset then Some(413) else None) { (srv, url) =>
      withDirs { dir =>
        val size = 2L * ChunkBytes + 200_000L
        for
          src <- makeSource(dir, "s5.bin", size)
          c = clientFor(url)
          _ <- login(c)
          out <- AttachUpload.uploadFile(c, "conv-5", src, "s5.bin")
          code = out.left.toOption.map(AttachUpload.errorCode)
          attempts = srv.attempts.toList
          _ = emit(s"S5 code=${code} attempts_at_413=${attempts.count(_.offset == errOffset)} " +
            s"wasted_bytes=${attempts.filter(_.offset == errOffset).map(_.bytes).sum}")
          // 实测：413 经分块驱动后**不是** attach_too_large —— 包装文案不再以 "HTTP " 起首，
          // 而 AttachmentCapability.httpStatus 的锚是 ^HTTP （AttachmentCapability.scala:64）
          // ⇒ 413/403/422/429/503/404 在分块腿全部折叠成 upload_failed。
          _ = assertEquals(code, Some("upload_failed"),
            "413 collapses to upload_failed: the error text no longer starts with 'HTTP '")
          _ = assertEquals(attempts.count(_.offset == errOffset), 2,
            "current code retries terminal 413 once (wasted one chunk read+send)")
        yield ()
      }
    }
  }

  test("S6 分类锚隔离：裸 \"HTTP 413\" 可判读，分块驱动的包装文案不可判读（缺陷定位）") {
    import nebflow.neblink.attachment.AttachmentCapability
    val raw = AttachmentCapability.httpStatus("HTTP 413: {\"error\":\"ATTACH_TOO_LARGE\"}")
    val wrapped =
      AttachmentCapability.httpStatus("attachment upload failed for 'x' at offset 0: HTTP 413: {\"error\":\"ATTACH_TOO_LARGE\"}")
    emit(s"S6 raw_status=$raw wrapped_status=$wrapped anchor=\\^HTTP")
    assertEquals(raw, Some(413))
    assertEquals(wrapped, None, "the ^HTTP anchor never matches a wrapped message ⇒ all codes collapse")
  }
