package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import munit.FunSuite
import nebflow.neblink.attachment.*
import nebflow.neblink.core.*
import nebflow.neblink.misc.*
import nebflow.shared.{AttachContract, TransferContract}

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable.ListBuffer

/**
 * 统一传输幂等续传 —— **客户端驱动层**隔离回归（合成数据 + 本机 127.0.0.1 回环桩，
 * 不连任何真实服务；真双端验收在 [[TransferIdempotencyDualEndSpec]]）。
 *
 * 桩的服务端镜像口径（逐条对应 link-server 实现，非自由发挥）：
 *   * E1 带键 create-or-status：未命中 201；同键同声明 200 + 权威视图
 *     （uploading → `.part` 实长、staged → size + `wholeSha256` 回显）；同键异声明 409；
 *   * E2 门序：`state != "uploading"` 一律 `404 attachment_not_found`（staged 会话
 *     收到块即 404 —— 末块回执丢失后客户端重试的真实形状）；
 *   * 能力头缺席 = 旧服务端形态：无头、每次必新建、末块 404 终态失败。
 *
 * 覆盖面（设计 §3.3 客户端四条增量）：带键 E1 / 门控重试（含保守失败与 409 零重试）/
 * 末块 404 有界探测（staged 收敛、全新会话回退、预算耗尽永久失败、探测 409）/
 * 操作键账本（跨实例复用、收口退役、键 ≠ 内容哈希）。
 */
class AttachUploadIdempotencySpec extends FunSuite:

  private val zeroDelayPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit)
  private val FullCaps = "e1-idempotency,authoritative-offset,whole-sha256-echo"
  private val TestKey = "99999999-9999-4999-8999-999999999999"

  /**
   * 幂等语义桩。`capabilitiesHeader: Option[String]` = None 即旧服务端形态。
   * `dropFinalAckOnce` = 末块 200 **回执丢失注入**：响应头声明 Content-Length
   * 但零字节写出后断开 —— 客户端侧 = 传输层失败（与真实丢包同形）。
   * `freshSessionOnProbe` = 探测 E1 永远新建会话（旧服务端 / 键已消亡形态）。
   * `always404Final` = 每个会话的末块都回 404（回退轮再遇 404 的形态）。
   * `rejectAllKeyed` = 任何带键 E1 都 409（初建即冲突）。
   * `conflictOnReplay` = 同键重放 E1（探测）409（同键异声明守卫）。
   */
  private final class IdempotentStubServer(
    capabilitiesHeader: Option[String],
    dropFinalAckOnce: Boolean = false,
    freshSessionOnProbe: Boolean = false,
    always404Final: Boolean = false,
    rejectAllKeyed: Boolean = false,
    conflictOnReplay: Boolean = false
  ):
    private val sessions = ListBuffer.empty[Session]
    private var seq = 0
    private var transientLeft = 0 // E1 前置瞬态次数（门控重试钉）
    val e1Calls = new AtomicInteger(0)
    val e1Keys: ListBuffer[Option[String]] = ListBuffer.empty
    val chunk404s = new AtomicInteger(0)
    private var dropped = false
    private var server: HttpServer = null

    private final class Session(val id: String, val size: Long, val sha: String):
      var received: Long = 0L
      var state: String = "uploading" // uploading | staged

    def armTransient(n: Int): Unit = transientLeft = n

    def sessionsCount: Int = sessions.size
    def lastSessionId: Option[String] = sessions.lastOption.map(_.id)

    private val seenKeys = scala.collection.mutable.Set.empty[String]

    private def caps: Map[String, String] = capabilitiesHeader match
      case Some(v) if v.nonEmpty => Map(TransferContract.CapabilitiesHeader -> v)
      case _ => Map.empty

    private def respond(ex: HttpExchange, code: Int, json: String): Unit =
      val out = json.getBytes("UTF-8")
      caps.foreach { case (k, v) => ex.getResponseHeaders.add(k, v) }
      ex.getResponseHeaders.add("Content-Type", "application/json")
      ex.sendResponseHeaders(code, out.length.toLong)
      ex.getResponseBody.write(out)
      ex.getResponseBody.close()

    /** 回执丢失：头声明 N 字节、零写出、断开 —— 客户端 = 传输层失败。 */
    private def dropResponse(ex: HttpExchange, code: Int, json: String): Unit =
      val out = json.getBytes("UTF-8")
      caps.foreach { case (k, v) => ex.getResponseHeaders.add(k, v) }
      ex.getResponseHeaders.add("Content-Type", "application/json")
      ex.sendResponseHeaders(code, out.length.toLong)
      ex.getResponseBody.close() // 不写一个字节

    /** create-or-status 镜像：键首见 = create(201)；同键 = 命中(200)；守卫 = 409。 */
    private def e1HitView(key: Option[String], size: Long, sha: String): Either[Int, (Session, Boolean)] =
      key match
        case None => Right((newSession(size, sha), true)) // keyless：旧服务端行为，每次新建
        case Some(k) if rejectAllKeyed => Left(409)
        case Some(k) =>
          val firstUse = seenKeys.add(k)
          if conflictOnReplay && !firstUse then Left(409)
          else
            sessions.find(s => s.size == size && s.sha == sha) match
              case Some(hit) if !firstUse && freshSessionOnProbe => Right((newSession(size, sha), true)) // 键已消亡形态
              case Some(hit) => Right((hit, firstUse))
              case None => Right((newSession(size, sha), true))

    private def newSession(size: Long, sha: String): Session =
      seq += 1
      val s = Session(s"att-$seq", size, sha)
      sessions += s
      s

    def start(): String =
      val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      s.createContext(
        "/",
        (ex: HttpExchange) =>
          val path = ex.getRequestURI.getPath
          val query = Option(ex.getRequestURI.getRawQuery).getOrElse("")
          val bodyBytes = ex.getRequestBody.readAllBytes()
          if path.startsWith("/api/device/") then
            respond(ex, 200, """{"token":"stub-session","networkId":"n1","deviceId":"d1","peers":[]}""")
          else if path.endsWith("/attachments") then
            e1Calls.incrementAndGet()
            val json = io.circe.parser.parse(new String(bodyBytes, "UTF-8")).getOrElse(io.circe.Json.Null)
            val size = json.hcursor.get[Long]("size").getOrElse(0L)
            val sha = json.hcursor.get[String]("sha256").getOrElse("")
            val key = Option(ex.getRequestHeaders.getFirst(TransferContract.IdempotencyKeyHeader))
            e1Keys.synchronized { e1Keys += key }
            if transientLeft > 0 then
              transientLeft -= 1
              respond(ex, 503, """{"error":"busy"}""")
            else
              e1HitView(key, size, sha) match
                case Left(409) => respond(ex, 409, """{"error":"idempotency_key_mismatch"}""")
                case Left(other) =>
                  respond(ex, 500, s"""{"error":"stub-view-failure","detail":"$other"}""")
                case Right((hit, isNew)) =>
                  if isNew then
                    respond(ex, 201, s"""{"attachmentId":"${hit.id}","receivedBytes":0,"state":"uploading"}""")
                  else
                    val digest = if hit.state == "staged" then s""","wholeSha256":"${hit.sha}"""" else ""
                    respond(
                      ex,
                      200,
                      s"""{"attachmentId":"${hit.id}","receivedBytes":${hit.received},"state":"${hit.state}"$digest}"""
                    )
          else if path.contains("/chunks") then
            val offset = query
              .split("&")
              .find(_.startsWith("offset="))
              .flatMap(_.drop("offset=".length).toLongOption)
              .getOrElse(-1L)
            val hit = sessions.find(s => path.contains(s"/${s.id}/")).orElse(sessions.lastOption).getOrElse {
              newSession(Long.MaxValue, "na")
            }
            // E2 门序镜像：staged 会话收到块 ⇒ 404（末块重试的真实形状）。
            if hit.state == "staged" then
              chunk404s.incrementAndGet()
              respond(ex, 404, """{"error":"attachment_not_found"}""")
            else
              val newReceived = math.max(hit.received, offset + bodyBytes.length)
              val isFinal = newReceived >= hit.size
              if isFinal && always404Final then
                // 每轮末块都 404（回退轮仍失败 —— 预算耗尽钉）
                respond(ex, 404, """{"error":"attachment_not_found"}""")
              else if isFinal && dropFinalAckOnce && !dropped then
                dropped = true
                hit.received = newReceived
                hit.state = "staged" // 服务端已收完并 staged；回执丢失
                dropResponse(
                  ex,
                  200,
                  s"""{"receivedBytes":$newReceived,"complete":true,"state":"staged","wholeSha256":"${hit.sha}"}"""
                )
              else if isFinal then
                hit.received = newReceived
                hit.state = "staged"
                respond(
                  ex,
                  200,
                  s"""{"receivedBytes":$newReceived,"complete":true,"state":"staged","wholeSha256":"${hit.sha}"}"""
                )
              else
                hit.received = newReceived
                respond(ex, 200, s"""{"receivedBytes":$newReceived,"complete":false,"state":"uploading"}""")
          else respond(ex, 404, """{"error":"not_found"}""")
      )
      s.start()
      server = s
      s"http://127.0.0.1:${s.getAddress.getPort}"

    def stop(): Unit = if server != null then server.stop(0)
  end IdempotentStubServer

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

  private def upload(
    url: String,
    data: Array[Byte],
    sha: String,
    hooks: AttachUpload.Hooks = AttachUpload.Hooks.none,
    key: Option[String] = Some(TestKey)
  ): Either[AttachUpload.Failure, AttachUpload.Uploaded] =
    withTempFileBytes(data) { (path, _) =>
      AttachUpload
        .pushFile(
          mkClient(url),
          "friend-1",
          "synthetic.bin",
          data.length.toLong,
          sha,
          path,
          hooks = hooks,
          retryPolicy = zeroDelayPolicy,
          idempotencyKey = key
        )
        .unsafeRunSync()
    }

  /** 与 withTempFile 同形但把结果带出来（测试读数用）。 */
  private def withTempFileBytes[A](bytes: Array[Byte])(f: (os.Path, String) => A): A =
    val dir = os.temp.dir()
    val path = dir / "synthetic.bin"
    try
      os.write.over(path, bytes)
      val sha = NeblinkFiles.sha256OfFile(path)
      f(path, sha)
    finally os.remove.all(dir)

  // ── 1. E1 带键（§3.3 #1）───────────────────────────────────────────────

  test("keyed pushFile sends X-Idempotency-Key on E1 and capabilities reach the hook") {
    val data = "keyed-e1".getBytes("UTF-8")
    withTempFileBytes(data) { (_, sha) =>
      val stub = new IdempotentStubServer(Some(FullCaps))
      val url = stub.start()
      try
        val seenCaps = ListBuffer.empty[Set[String]]
        val hooks = AttachUpload.Hooks(onCapabilities = c => IO { seenCaps += c; () })
        val res = upload(url, data, sha, hooks = hooks)
        assert(res.isRight, s"upload must succeed: $res")
        assertEquals(stub.e1Keys.toList, List(Some(TestKey)), "E1 must carry the operation key")
        assert(
          seenCaps.nonEmpty && seenCaps.head == TransferContract.RequiredCapabilities,
          "capability advertisement must reach the hook"
        )
      finally stub.stop()
    }
  }

  test("keyless pushFile keeps the legacy request line (no idempotency header)") {
    val data = "keyless-e1".getBytes("UTF-8")
    withTempFileBytes(data) { (_, sha) =>
      val stub = new IdempotentStubServer(Some(FullCaps))
      val url = stub.start()
      try
        val res = upload(url, data, sha, key = None)
        assert(res.isRight, s"$res")
        assertEquals(stub.e1Keys.toList, List(None), "keyless callers must not send the header")
      finally stub.stop()
    }
  }

  // ── 2. 门控建会话重试（§3.3 #2）────────────────────────────────────────

  test("capability known + transient 503 => same-key retry converges") {
    val data = "gated-retry".getBytes("UTF-8")
    withTempFileBytes(data) { (_, sha) =>
      val stub = new IdempotentStubServer(Some(FullCaps))
      stub.armTransient(n = 1) // 第一次 E1 = 503（带能力头）
      val url = stub.start()
      try
        // 能力先验来自账本（钩子注入）——E1 回执丢失后重试的前提。
        val hooks = AttachUpload.Hooks(initialIdempotencyKnown = true)
        val res = upload(url, data, sha, hooks = hooks)
        assert(res.isRight, s"gated same-key retry must converge: $res")
        assertEquals(stub.e1Calls.get(), 2, "503 then retry")
        assertEquals(stub.e1Keys.toList.distinct, List(Some(TestKey)), "BOTH attempts carry the SAME key")
        assertEquals(stub.sessionsCount, 1, "one session — the retry hit, no orphan")
      finally stub.stop()
    }
  }

  test("capability unknown + transient 503 => conservative single attempt (no blind retry)") {
    val data = "conservative".getBytes("UTF-8")
    withTempFileBytes(data) { (_, sha) =>
      val stub = new IdempotentStubServer(None) // 旧服务端形态：无能力头
      stub.armTransient(n = 1)
      val url = stub.start()
      try
        val res = upload(url, data, sha)
        res match
          case Left(AttachUpload.Failure.Failed(msg)) => assert(msg.contains("create"), msg)
          case other => fail(s"expected create failure, got $other")
        assertEquals(stub.e1Calls.get(), 1, "capability unknown => exactly one E1, no blind retry")
      finally stub.stop()
    }
  }

  test("409 idempotency_key_mismatch is permanent: zero retry, zero session") {
    val data = "conflict".getBytes("UTF-8")
    withTempFileBytes(data) { (_, sha) =>
      val stub = new IdempotentStubServer(Some(FullCaps), rejectAllKeyed = true)
      val url = stub.start()
      try
        val hooks = AttachUpload.Hooks(initialIdempotencyKnown = true)
        val res = upload(url, data, sha, hooks = hooks)
        res match
          case Left(AttachUpload.Failure.Failed(msg)) =>
            assert(msg.contains("409"), s"failure must carry the 409: $msg")
          case other => fail(s"expected permanent failure, got $other")
        assertEquals(stub.e1Calls.get(), 1, "409 => zero retry")
        assertEquals(stub.sessionsCount, 0, "409 => no session created")
      finally stub.stop()
    }
  }

  // ── 3. 末块 404 有界探测（§3.3 #3）────────────────────────────────────

  test("final-chunk receipt loss => probe hits staged+digest => AlreadyComplete (404 never mapped to success)") {
    val data = Array.tabulate[Byte](AttachContract.ChunkSize + 128)(i => (i % 251).toByte)
    withTempFileBytes(data) { (_, sha) =>
      val stub = new IdempotentStubServer(Some(FullCaps), dropFinalAckOnce = true)
      val url = stub.start()
      try
        val res = upload(url, data, sha)
        res match
          case Right(up) =>
            assertEquals(up.sha256, sha, "completion proof = server-computed digest verified locally")
            assertEquals(up.attachmentId, stub.lastSessionId.getOrElse(""), "probe hit the SAME session")
          case other => fail(s"expected probe-converged completion, got $other")
        assertEquals(stub.chunk404s.get(), 1, "the retried final chunk hit the staged-404 gate")
        assertEquals(stub.e1Calls.get(), 2, "initial E1 + exactly one probe")
      finally stub.stop()
    }
  }

  test("final-chunk 404 with a dead key (fresh session on probe) => bounded full retry once, completes") {
    val data = Array.tabulate[Byte](AttachContract.ChunkSize + 128)(i => (i * 3 % 251).toByte)
    withTempFileBytes(data) { (_, sha) =>
      // freshSessionOnProbe：探测永远拿新会话 —— 旧服务端 / 键已消亡形态。
      val stub = new IdempotentStubServer(Some(FullCaps), dropFinalAckOnce = true, freshSessionOnProbe = true)
      val url = stub.start()
      try
        val res = upload(url, data, sha)
        assert(res.isRight, s"bounded fallback must complete: $res")
        assert(stub.sessionsCount >= 2, "the fallback opened a fresh session")
        assertEquals(stub.chunk404s.get(), 1, "only the first round hit the 404 gate")
      finally stub.stop()
    }
  }

  test("final-chunk 404 that persists across the bounded retry => permanent failure (budgets respected)") {
    val data = Array.tabulate[Byte](AttachContract.ChunkSize + 128)(i => (i * 5 % 251).toByte)
    withTempFileBytes(data) { (_, sha) =>
      val stub = new IdempotentStubServer(Some(FullCaps), always404Final = true, freshSessionOnProbe = true)
      val url = stub.start()
      try
        val res = upload(url, data, sha)
        res match
          case Left(AttachUpload.Failure.Failed(msg)) =>
            assert(msg.contains("404"), s"permanent failure carries the 404: $msg")
          case other => fail(s"expected permanent failure after budget exhaustion, got $other")
        assert(stub.e1Calls.get() <= 2, s"E1 budget 1+probe≤2, got ${stub.e1Calls.get()}")
        assert(stub.chunk404s.get() <= 2, s"final-chunk attempts bounded, got ${stub.chunk404s.get()}")
      finally stub.stop()
    }
  }

  test("probe answers 409 => permanent failure (key guard, no restart)") {
    val data = Array.tabulate[Byte](AttachContract.ChunkSize + 128)(i => (i * 7 % 251).toByte)
    withTempFileBytes(data) { (_, sha) =>
      // dropFinalAck + probeConflict：初传末块 staged，重试 404，探测 409。
      val stub = new IdempotentStubServer(Some(FullCaps), dropFinalAckOnce = true, conflictOnReplay = true)
      val url = stub.start()
      try
        val res = upload(url, data, sha)
        res match
          case Left(AttachUpload.Failure.Failed(msg)) =>
            assert(msg.contains("409"), s"probe 409 must surface: $msg")
          case other => fail(s"expected permanent failure on probe conflict, got $other")
        assertEquals(stub.e1Calls.get(), 2, "initial + probe; nothing further")
      finally stub.stop()
    }
  }

  // ── 4. 操作键账本（§3.3 #1）────────────────────────────────────────────

  test("op-key ledger: cross-instance reuse, retire on completion/abandon, key != content hash") {
    val dir = os.temp.dir()
    try
      val storePath = dir / "op-keys.json"
      val storeA = new UploadOpKeyStore(storePath)
      val k1 = storeA.resolveOpKey("conv-1", "a.bin", 100L, "aa" * 32).unsafeRunSync()
      val k1again = new UploadOpKeyStore(storePath).resolveOpKey("conv-1", "a.bin", 100L, "aa" * 32).unsafeRunSync()
      assertEquals(k1, k1again, "a fresh instance (simulated process restart) reuses the pending key")

      // 同内容不同绑定（改名）= 不同逻辑操作 = 不同键
      val k2 = storeA.resolveOpKey("conv-1", "b.bin", 100L, "aa" * 32).unsafeRunSync()
      assert(k1 != k2, "content hash must never impersonate the operation id")

      // 收口 completed ⇒ 同绑定再解析 = 新键（已完成操作不复用）
      storeA.markCompleted(k1).unsafeRunSync()
      val k3 = new UploadOpKeyStore(storePath).resolveOpKey("conv-1", "a.bin", 100L, "aa" * 32).unsafeRunSync()
      assert(k1 != k3, "completed key must retire")

      // abandon 同理（409 有毒键）
      val k4 = storeA.resolveOpKey("conv-2", "c.bin", 10L, "bb" * 32).unsafeRunSync()
      storeA.markAbandoned(k4).unsafeRunSync()
      val k5 = new UploadOpKeyStore(storePath).resolveOpKey("conv-2", "c.bin", 10L, "bb" * 32).unsafeRunSync()
      assert(k4 != k5, "abandoned key must retire")
      assertEquals(k1.length, 36, "keys are UUID-shaped")
    finally os.remove.all(dir)
  }

  test("op-key ledger: capability evidence persists per origin") {
    val dir = os.temp.dir()
    try
      val storePath = dir / "op-keys.json"
      val storeA = new UploadOpKeyStore(storePath)
      assert(!storeA.capabilityKnown("http://127.0.0.1:1").unsafeRunSync())
      storeA.noteCapability("http://127.0.0.1:1").unsafeRunSync()
      assert(new UploadOpKeyStore(storePath).capabilityKnown("http://127.0.0.1:1").unsafeRunSync())
      assert(!new UploadOpKeyStore(storePath).capabilityKnown("http://other-host:2").unsafeRunSync())
    finally os.remove.all(dir)
  }

end AttachUploadIdempotencySpec
