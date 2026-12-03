package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.neblink.attachment.*
import nebflow.neblink.core.*
import nebflow.neblink.misc.*
import nebflow.shared.{AttachContract, TransferContract}

import java.io.{InputStream, OutputStream}
import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*
import scala.util.Using

/**
 * 统一传输幂等续传 —— **真双端本机隔离验收**（设计件 §5 条款的执行面）。
 *
 * 隔离纪律（任务书红线逐条）：
 *   * 服务端 = 本批工作树/基线工作树的**真实二进制**（cargo build --release 产物，
 *     由 `UT_IDEM_SERVER_BIN` / `UT_IDEM_SERVER_BASE_BIN` 指入；缺位 ⇒ 本规格
 *     cancel，绝不起真实部署）；
 *   * 数据面 = 临时目录（NEBLINK_DB_PATH / NEBLINK_ATTACHMENT_DIR / 随机
 *     NEBFLOW_JWT_SECRET），**不接真实服务、不读任何凭据、不碰生产库**；
 *   * 传输面 = 127.0.0.1 回环随机高位端口（**恒 ≠ 6138**）；
 *   * 客户端 = **真实客户端代码路径**（NeblinkClient 真 HTTP + AttachUpload
 *     真分块驱动 + UploadOpKeyStore 真盘账本），令牌经 `sessionTokenOverride`
 *     注入（测试专用缝，HS256 自铸）；
 *   * 回执丢失 = TCP 层半代理注入（转发字节流、按规则吞掉一条响应 —— 客户端
 *     侧与真实丢包同形：连接中断）。
 *
 * 判据 = 同判据**先红后绿**：旧客户端组合（= 候选 4f19d0a5 的 wire 形态：
 * createAttachment 无键头 + pushChunks 无探测，代码仍在、组合即旧链）× 旧服务端
 * 二进制跑出**红**（缺口实录），新对跑出**绿**（收敛）。逐场景证据落
 * `UT_IDEM_EVIDENCE_DIR`（缺省 temp）的 JSONL。
 */
class TransferIdempotencyDualEndSpec extends FunSuite:

  // ── 环境门 ──────────────────────────────────────────────────────────────

  private def newServerBin: Option[Path] =
    sys.props.get("ut.idem.serverBin").map(Paths.get(_)).filter(Files.exists(_))

  private def baseServerBin: Option[Path] =
    sys.props.get("ut.idem.serverBaseBin").map(Paths.get(_)).filter(Files.exists(_))

  private def evidenceDir: Path =
    sys.props.get("ut.idem.evidenceDir").map(Paths.get(_)).getOrElse {
      Files.createTempDirectory("ut-idem-dual-end")
    }

  private def record(scenario: String, verdict: String, detail: Map[String, Any]): Unit =
    try
      Files.createDirectories(evidenceDir)
      val line = scenarioRecord(scenario, verdict, detail)
      Files.writeString(
        evidenceDir.resolve("dual-end-results.jsonl"),
        s"$line\n",
        java.nio.file.StandardOpenOption.CREATE,
        java.nio.file.StandardOpenOption.APPEND
      )
    catch case _: Throwable => ()

  private def scenarioRecord(scenario: String, verdict: String, detail: Map[String, Any]): String =
    import io.circe.syntax.*
    io.circe.Json
      .obj(
        "ts" -> System.currentTimeMillis().asJson,
        "scenario" -> scenario.asJson,
        "verdict" -> verdict.asJson,
        "detail" -> io.circe.Json.fromFields(detail.map { case (k, v) =>
          k -> (v match
            case s: String => io.circe.Json.fromString(s)
            case b: Boolean => io.circe.Json.fromBoolean(b)
            case n: Int => io.circe.Json.fromInt(n)
            case n: Long => io.circe.Json.fromLong(n)
            case other => io.circe.Json.fromString(String.valueOf(other)))
        }.toList)
      )
      .noSpaces

  // ── 基础件：JWT / 临时目录 / 服务端进程 ─────────────────────────────────

  private def b64url(bytes: Array[Byte]): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

  private def mintJwt(sub: String, email: String, secret: String): String =
    val header = b64url("""{"alg":"HS256","typ":"JWT"}""".getBytes(StandardCharsets.UTF_8))
    val now = System.currentTimeMillis() / 1000
    val payload = b64url(
      io.circe.Json
        .obj(
          "sub" -> io.circe.Json.fromString(sub),
          "email" -> io.circe.Json.fromString(email),
          "iat" -> io.circe.Json.fromLong(now),
          "exp" -> io.circe.Json.fromLong(now + 900),
          "iss" -> io.circe.Json.fromString("neblink")
        )
        .noSpaces
        .getBytes(StandardCharsets.UTF_8)
    )
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
    val sig = b64url(mac.doFinal(s"$header.$payload".getBytes(StandardCharsets.UTF_8)))
    s"$header.$payload.$sig"

  private def sha256Hex(bytes: Array[Byte]): String =
    bytes.map("%02x" format _).mkString.foldLeft("")(_ + _) // placeholder, replaced below

  private def sha256Of(bytes: Array[Byte]): String =
    val d = MessageDigest.getInstance("SHA-256")
    d.digest(bytes).map("%02x" format _).mkString

  private def sha256OfFile(p: Path): String =
    val d = MessageDigest.getInstance("SHA-256")
    Using.resource(Files.newInputStream(p)) { in =>
      val buf = new Array[Byte](64 * 1024)
      var n = 0
      while { n = in.read(buf); n } >= 0 do d.update(buf, 0, n)
      d.digest().map("%02x" format _).mkString
    }

  private def randomSecret(): String =
    val buf = new Array[Byte](32)
    new java.security.SecureRandom().nextBytes(buf)
    Base64.getEncoder().encodeToString(buf)

  /** 服务端进程句柄（隔离环境：临时库/临时目录/回环随机高位端口）。 */
  private final class ServerHandle(
    val process: Process,
    val port: Int,
    val dbPath: Path,
    val attachDir: Path,
    val secret: String,
    val bin: Path,
    val logFile: Path
  ):

    def stop(): Unit =
      process.destroy()
      try process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
      catch case _: InterruptedException => ()
      if process.isAlive then process.destroyForcibly()

  private def freePort(): Int =
    Using.resource(new ServerSocket(0, 0, InetAddress.getLoopbackAddress)) { s => s.getLocalPort }

  /**
   * 末块的请求序号 = 1 (E1) + 块数（代理按转发序号计数，E1 也占一个序号；
   * 实证：staged 会话重发末块 ⇒ 服务端 404 attachment_not_found）。
   */
  private def finalChunkOrdinal(size: Long): Int =
    1 + math.max(1, ((size + AttachContract.ChunkSize - 1) / AttachContract.ChunkSize).toInt)

  /** 端口纪律：恒 ≠ 6138（任务书红线）。 */
  private def assertPortDiscipline(port: Int): Unit =
    assert(port != 6138, s"isolation discipline: never bind the production port, got $port")

  private def waitForHealth(port: Int, timeout: FiniteDuration = 45.seconds): Unit =
    val client = java.net.http.HttpClient.newHttpClient()
    val deadline = System.currentTimeMillis() + timeout.toMillis
    var ok = false
    while !ok && System.currentTimeMillis() < deadline do
      try
        val resp = client.send(
          java.net.http.HttpRequest
            .newBuilder(java.net.URI.create(s"http://127.0.0.1:$port/api/health"))
            .timeout(java.time.Duration.ofSeconds(2))
            .GET()
            .build(),
          java.net.http.HttpResponse.BodyHandlers.ofString()
        )
        ok = resp.statusCode() == 200
      catch case _: Throwable => ()
      if !ok then java.util.concurrent.locks.LockSupport.parkNanos(300_000_000L)
    assert(ok, s"server did not become healthy on :$port within $timeout")

  private def startServer(bin: Path, tag: String): ServerHandle =
    val port = freePort()
    assertPortDiscipline(port)
    val root = Files.createTempDirectory(s"ut-idem-$tag-")
    val dbPath = root.resolve("neblink-test.db")
    val attachDir = root.resolve("attach")
    Files.createDirectories(attachDir)
    val secret = randomSecret()
    val logFile = root.resolve("server.log")
    val pb = new ProcessBuilder(bin.toAbsolutePath.toString)
    pb.environment().put("NEBLINK_SERVER_PORT", port.toString)
    pb.environment().put("NEBLINK_DB_PATH", dbPath.toAbsolutePath.toString)
    pb.environment().put("NEBLINK_ATTACHMENT_DIR", attachDir.toAbsolutePath.toString)
    // 真双端验证基建（feature local-attachment-backend，见服务端 Cargo.toml）：
    // 字节后端 = 基线套件同款 Local 测试替身（红线：不接真实 OSS 凭据/服务）。
    pb.environment().put("NEBLINK_ATTACHMENT_LOCAL_BACKEND", attachDir.toAbsolutePath.toString)
    pb.environment().put("NEBFLOW_JWT_SECRET", secret)
    pb.environment().put("NEBLINK_LOGTO_DOMAIN", "") // 空域：不发 Logto 外联
    pb.environment().put("RUST_LOG", "info")
    pb.redirectOutput(logFile.toFile)
    pb.redirectErrorStream(true)
    val proc = pb.start()
    val handle = ServerHandle(proc, port, dbPath, attachDir, secret, bin, logFile)
    try waitForHealth(port)
    catch
      case e: Throwable =>
        handle.stop()
        val log = if Files.exists(logFile) then Files.readString(logFile).take(2000) else "<no log>"
        fail(s"server ($tag) failed to start: ${e.getMessage}\n$log")
    handle

  /** 种一枚 accepted 好友行（canonical pair = 字典序；store.rs canonical_pair 镜像）。 */
  private def seedFriendship(dbPath: Path, a: String, b: String): Unit =
    val lo = if a < b then a else b
    val hi = if a < b then b else a
    // Windows CRT 参数解析会吞裸双引号 ⇒ -c 内嵌 SQL 被腰斩；写临时 .py 再执行，
    // 文件路径无引号歧义，脚本内容原样到达 python3。
    val script = Files.createTempFile("ut-idem-seed", ".py")
    Files.writeString(
      script,
      s"""import sqlite3, time
         |c = sqlite3.connect(r'''${dbPath.toAbsolutePath.toString.replace("\\", "/")}''')
         |now = int(time.time())
         |c.execute("INSERT OR IGNORE INTO friendships (id, user_lo, user_hi, requester_id, status, blocked_by, request_note, created_at, updated_at, declined_at) VALUES ('seed-$lo', ?, ?, ?, 'accepted', NULL, NULL, ?, ?, NULL)", ('$lo', '$hi', '$lo', now, now))
         |c.commit()
         |c.close()
         |print('seeded')
         |""".stripMargin
    )
    try
      val proc = new ProcessBuilder("python3", script.toAbsolutePath.toString)
        .redirectErrorStream(true)
        .start()
      val out = new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
      proc.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
      assert(proc.exitValue() == 0, s"friendship seed failed: $out")
    finally Files.deleteIfExists(script)

  /** 服务端落盘字节清点（E3 下载不在本批范围：整件摘要直接对 blob 文件验证）。 */
  private def blobShas(dir: Path): Map[String, String] =
    val out = scala.collection.mutable.Map.empty[String, String]
    Files.walk(dir).forEach { p =>
      if Files.isRegularFile(p) && !p.getFileName.toString.endsWith(".part") then
        out += (p.getFileName.toString -> sha256OfFile(p))
    }
    out.toMap

  // ── 基础件：丢回执半代理 ────────────────────────────────────────────────

  /**
   * TCP 半代理：client → proxy → server。规则 = 「第 N 个匹配 path 的请求，
   * 其响应被整个吞掉」（读全响应后双端断开 ⇒ 客户端见传输层失败，与真实
   * 丢包同形）。逐请求串行转发；请求/响应体按 Content-Length 精确搬运。
   */
  private final class LossyProxy(val upstreamPort: Int):
    private var serverSocket: ServerSocket = null
    private var worker: Thread = null
    @volatile private var stopped = false
    private val requestCount = new java.util.concurrent.atomic.AtomicInteger(0)
    private val dropRules = ListBuffer.empty[(Int, String)]
    val droppedResponses: ListBuffer[String] = ListBuffer.empty

    /**
     * 预约吞掉「下一个匹配 path 的响应」，返回其请求序号（仅当它确实是
     * 下一个请求时成立——E1 场景）。
     */
    def armDropOnce(pathContains: String): Int =
      armDropOrdinal(requestCount.get() + 1, pathContains)

    /**
     * 预约吞掉第 n 个匹配 path 的请求的响应。末块丢失必须显式给末块序号
     * （= 块数）——「下一个请求」只对 E1 成立，E2 末块前面还有 n-1 块。
     */
    def armDropOrdinal(n: Int, pathContains: String): Int = synchronized {
      dropRules += ((n, pathContains))
      n
    }

    def port: Int = serverSocket.getLocalPort

    /** 同步绑定（端口即刻可读），只把 accept 循环放后台线程。 */
    def start(): Unit =
      serverSocket = new ServerSocket(0, 8, InetAddress.getLoopbackAddress)
      worker = new Thread(
        () =>
          while !stopped do
            try
              val client = serverSocket.accept()
              try relay(client)
              catch case _: Throwable => ()
              finally client.close()
            catch
              case _: Throwable =>
                if stopped then () else java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L),
        "lossy-proxy"
      )
      worker.setDaemon(true)
      worker.start()

    def shutdown(): Unit =
      stopped = true
      if serverSocket != null then serverSocket.close()

    private def relay(client: Socket): Unit =
      client.setSoTimeout(120000)
      val upstream = new Socket(InetAddress.getLoopbackAddress, upstreamPort)
      upstream.setSoTimeout(120000)
      Using.Manager { use =>
        val toServer = use(client.getInputStream)
        val fromServer = use(upstream.getInputStream)
        val toClient = use(client.getOutputStream)
        val toUpstream = use(upstream.getOutputStream)
        var serving = true
        while serving do
          // 1. 请求头 + 体：转发（计数）
          val headOrEof = readHttpHead(toServer)
          headOrEof match
            case None => serving = false
            case Some((headLine, headers)) =>
              val n = requestCount.incrementAndGet()
              val bodyLen = headers.get("content-length").map(_.toInt).getOrElse(0)
              val body = if bodyLen > 0 then readExactly(toServer, bodyLen) else Array.emptyByteArray
              writeHead(toUpstream, headLine, headers)
              if body.nonEmpty then toUpstream.write(body)
              toUpstream.flush()
              // 2. 响应头 + 体：转发或吞
              val (rLine, rHeaders) = readHttpHead(fromServer).getOrElse(("HTTP/1.1 502 no-resp", Map.empty))
              val rLen = rHeaders.get("content-length").map(_.toInt).getOrElse(-1)
              val path = headLine.split(" ").lift(1).getOrElse("")
              val drop = synchronized {
                val hit = dropRules.find { (ord, contains) => ord == n && path.contains(contains) }
                hit.foreach { _ =>
                  dropRules -= hit.get; droppedResponses.synchronized(droppedResponses += path)
                }
                hit.isDefined
              }
              if drop then
                // 读完上游响应（保持上游一致）但对客户端断开
                if rLen >= 0 then
                  val _ = readExactly(fromServer, rLen)
                else
                  val _ = readUntilClose(fromServer)
                serving = false
                client.close()
              else
                writeHead(toClient, rLine, rHeaders)
                if rLen >= 0 then
                  val body = readExactly(fromServer, rLen)
                  toClient.write(body)
                  toClient.flush()
                else
                  readUntilClose(fromServer)
                  serving = false
      } // Using.Manager

  private def readHttpHead(in: InputStream): Option[(String, Map[String, String])] =
    // 字节级读至 \r\n\r\n（4 字节滚动匹配）
    val buf = ListBuffer.empty[Byte]
    var matched = 0
    var eof = false
    while matched < 4 && !eof do
      val b = in.read()
      if b < 0 then eof = true
      else
        val byte = b.toByte
        buf += byte
        matched =
          if byte == '\r'.toByte && (matched == 0 || matched == 2) then matched + 1
          else if byte == '\n'.toByte && (matched == 1 || matched == 3) then matched + 1
          else 0
    if eof && buf.isEmpty then None
    else
      val head = new String(buf.toArray, StandardCharsets.UTF_8)
      val lines = head.stripSuffix("\r\n\r\n").split("\r\n").toList
      val first = lines.headOption.getOrElse("HTTP/1.1 400 malformed")
      val headers = lines
        .drop(1)
        .flatMap { l =>
          l.split(":", 2).toList match
            case k :: v :: _ => Some(k.trim.toLowerCase -> v.trim)
            case _ => None
        }
        .toMap
      Some((first, headers))

  private def writeHead(out: OutputStream, line: String, headers: Map[String, String]): Unit =
    val rendered =
      line + "\r\n" + headers.map { case (k, v) => s"$k: $v\r\n" }.mkString + "\r\n"
    out.write(rendered.getBytes(StandardCharsets.UTF_8))

  private def readExactly(in: InputStream, n: Int): Array[Byte] =
    val out = new Array[Byte](n)
    var read = 0
    while read < n do
      val r = in.read(out, read, n - read)
      if r < 0 then throw new java.io.EOFException(s"stream ended after $read/$n bytes")
      read += r
    out

  private def readUntilClose(in: InputStream): Array[Byte] =
    val buf = ListBuffer.empty[Byte]
    try
      var b = in.read()
      while b >= 0 do
        buf += b.toByte; b = in.read()
    catch case _: Throwable => ()
    buf.toArray

  // ── 客户端组合件 ────────────────────────────────────────────────────────

  /** 新客户端驱动（真 HTTP → 目标端口；令牌自铸注入）。 */
  private def mkDriver(port: Int, sub: String, secret: String): NeblinkClient =
    val token = mintJwt(sub, s"$sub@isolated.test", secret)
    val c = new NeblinkClient(
      NeblinkServerConfig(url = s"http://127.0.0.1:$port", networkId = "n1", secret = "s1"),
      serverPort = 1,
      sessionTokenOverride = Some(token)
    )
    c

  private final class TempLedger:
    val dir: Path = Files.createTempDirectory("ut-idem-ledger-")

    val store: UploadOpKeyStore = new UploadOpKeyStore(
      os.Path(dir.resolve("op-keys.json"))
    )

    def release(): Unit =
      try Files.walk(dir).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))
      catch case _: Throwable => ()

  private def syntheticFile(size: Int): (Path, String, Array[Byte]) =
    val dir = Files.createTempDirectory("ut-idem-file-")
    val p = dir.resolve("synthetic.bin")
    val data = Array.tabulate[Byte](size)(i => ((i * 31 + 7) % 251).toByte)
    Files.write(p, data)
    (p, sha256OfFile(p), data)

  /** 旧客户端链（= 候选 4f19d0a5 的 wire 形态：无键头、无探测、末块 404 即终态失败）。 */
  private def legacyUpload(
    cli: NeblinkClient,
    conversation: String,
    path: Path,
    size: Long,
    sha: String
  ): IO[Either[String, (String, String)]] =
    // E1 走既有 createAttachment（无键头），E2 走本规格的 legacyPushChunks
    // （4f19d0a5 的 wire + 判据：transient 有界重试、404 即死、**无末块探测**——
    // 探测是本批新加的编排，不属于旧客户端）。
    cli.createAttachment(conversation, "synthetic.bin", size, sha).flatMap {
      case Left(err) => IO.pure(Left(s"create: $err"))
      case Right(json) =>
        val id = json.hcursor.get[String]("attachmentId").toOption.getOrElse("")
        legacyPushChunks(cli, id, os.Path(path), size, "synthetic.bin").map {
          case Left(errText) => Left(s"chunks: $errText"): Either[String, (String, String)]
          case Right(_) => Right((id, sha))
        }
    }

  /**
   * 4f19d0a5 旧链的 E2 逐字重放：无探测、无幂等键；transient 有界重试、
   * 404/4xx 即死。末块回执被吞 ⇒ 传输层错误 ⇒ 同 offset 重试 ⇒ 服务端已
   * staged（.part 移走）⇒ 404 ⇒ Left——旧链的诚实失败（红腿判据）。
   */
  private def legacyPushChunks(
    cli: NeblinkClient,
    id: String,
    path: os.Path,
    size: Long,
    displayName: String
  ): IO[Either[String, Unit]] =
    def sendChunk(chunk: AttachContract.ChunkPlan, retriesLeft: Int): IO[Either[String, Unit]] =
      IO.blocking {
        val bytes = NeblinkFiles.readRange(path, chunk.offset, chunk.bytes)
        bytes -> nebflow.dropbox.ChunkedTransfer.sha256Hex(bytes)
      }.flatMap { case (bytes, sha) =>
        cli.uploadAttachmentChunk(id, chunk.offset, bytes, sha).flatMap {
          case Right(_) => IO.pure(Right(()))
          case Left(err) =>
            TransferContract.classifyHttpError(AttachmentCapability.httpStatus(err), err) match
              case TransferContract.RetryClass.Permanent => IO.pure(Left(err))
              case TransferContract.RetryClass.Retryable =>
                if retriesLeft > 0 then IO.sleep(200.millis) *> sendChunk(chunk, retriesLeft - 1)
                else IO.pure(Left(err))
        }
      }
    AttachContract.plan(size).foldLeft[IO[Either[String, Unit]]](IO.pure(Right(()))) { (acc, chunk) =>
      acc.flatMap {
        case Left(e) => IO.pure(Left(e))
        case Right(_) => sendChunk(chunk, 2)
      }
    }

  // ── 场景 ────────────────────────────────────────────────────────────────

  private def bothBinsAvailable: Boolean = newServerBin.isDefined && baseServerBin.isDefined

  /** 缺二进制 ⇒ assume 失败 = munit 侧「已取消/被跳过」语义，不算通过也不算缺陷。 */
  private def skipUnlessBins(): Unit =
    assume(
      bothBinsAvailable,
      "UT_IDEM_SERVER_BIN / UT_IDEM_SERVER_BASE_BIN not set — build both server worktrees first (real binaries only)"
    )

  /** T1 (R6): 新对素上传 + 服务端落盘整件摘要验证。 */
  test("dual-end T1: new pair plain upload verifies the SERVER-side whole-file digest") {
    if !bothBinsAvailable then skipUnlessBins()
    val bin = newServerBin.get
    val server = startServer(bin, "t1")
    try
      seedFriendship(server.dbPath, "alice", "bob")
      val driver = mkDriver(server.port, "alice", server.secret)
      val (path, sha, _) = syntheticFile(AttachContract.ChunkSize + 777)
      val res = AttachUpload
        .pushFile(
          driver,
          "bob",
          "synthetic.bin",
          AttachContract.ChunkSize + 777L,
          sha,
          os.Path(path),
          retryPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit)
        )
        .unsafeRunSync()
      assert(res.isRight, s"T1 upload must succeed: $res")
      val blobs = blobShas(server.attachDir)
      record(
        "T1-newpair-plain",
        "GREEN",
        Map(
          "attachmentId" -> res.fold(_.toString, _.attachmentId),
          "blobCount" -> blobs.size,
          "blobDigestMatch" -> blobs.values.exists(_.equalsIgnoreCase(sha)),
          "port" -> server.port
        )
      )
      assert(
        blobs.values.exists(_.equalsIgnoreCase(sha)),
        s"server blob digest must equal the declared sha256 ($sha); blobs=${blobs.keys}"
      )
      assertEquals(res.fold(_ => "", _.sha256), sha, "client completion proof = server digest")
    finally server.stop()
  }

  /** T2 (R1): 首包回执丢失 —— 新对同键收敛；旧对（同判据）红 = 失败且孤儿会话落库。 */
  test("dual-end T2: E1 receipt loss — new pair converges with the SAME key (red on old pair)") {
    if !bothBinsAvailable then skipUnlessBins()
    val newBin = newServerBin.get
    val baseBin = baseServerBin.get

    // ── 红腿：旧客户端链 × 旧服务端，E1 回执被吞 ⇒ 直接失败（无重试）。──
    val server = startServer(baseBin, "t2-red")
    try
      seedFriendship(server.dbPath, "alice", "bob")
      val proxy = new LossyProxy(server.port)
      proxy.start()
      val ord = proxy.armDropOnce("/attachments")
      val driver = mkDriver(proxy.port, "alice", server.secret)
      val (path, sha, _) = syntheticFile(4096)
      val res = legacyUpload(driver, "bob", path, 4096L, sha).unsafeRunSync()
      proxy.shutdown()
      record(
        "T2-first-packet-loss-OLDPAIR",
        "RED",
        Map(
          "failure" -> res.fold(err => err, _ => "unexpected-success"),
          "droppedRequest" -> ord,
          "port" -> server.port
        )
      )
      assert(res.isLeft, "RED: old pair must fail on the lost E1 receipt (no retry exists)")
    finally server.stop()

    // ── 绿腿：新客户端（带账本）× 新服务端：先建能力证据，再吞 E1 回执 ⇒ 同键收敛。──
    val serverG = startServer(newBin, "t2-green")
    try
      seedFriendship(serverG.dbPath, "alice", "bob")
      val ledger = new TempLedger
      try
        val driverA = mkDriver(serverG.port, "alice", serverG.secret)
        val (pathA, _, _) = syntheticFile(8192)
        // 第一步：素上传一件（E1 响应携带能力头 ⇒ 账本记 evidence）。
        // uploadFile 自行 stat/sha256 并经账本铸键收口（生产真链路）。
        val first = AttachUpload
          .uploadFile(
            driverA,
            "bob",
            os.Path(pathA),
            "synthetic.bin",
            retryPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit),
            opKeys = Some(ledger.store)
          )
          .unsafeRunSync()
        assert(first.isRight, s"capability-seeding upload must succeed: $first")
        assert(
          ledger.store.capabilityKnown(driverA.serverOrigin).unsafeRunSync(),
          "the ledger must hold capability evidence for this origin after a successful E1"
        )

        // 第二步：新驱动实例 + 代理吞 E1 回执 ⇒ 同键重试收敛（200 hit / ResumeAt）。
        val proxy = new LossyProxy(serverG.port)
        proxy.start()
        val ord = proxy.armDropOnce("/attachments")
        val driverB = mkDriver(proxy.port, "alice", serverG.secret)
        // 账本能力证据按 origin 保守查证（设计原文：证据按 origin 存 24 h）——
        // 代理端口 = 不同 origin，实现**理应**查不到直连 origin 的证据。
        // 这里预置「该 origin 的历史成功证据」（模拟客户端此前经同一代理成功过），
        // 再吞 E1 回执 ⇒ 同键重试获得许可。
        ledger.store.noteCapability(driverB.serverOrigin).unsafeRunSync()
        assert(
          ledger.store.capabilityKnown(driverB.serverOrigin).unsafeRunSync(),
          "proxy-origin evidence must be known after seeding"
        )
        val (pathB, _, _) = syntheticFile(12288)
        val res = AttachUpload
          .uploadFile(
            driverB,
            "bob",
            os.Path(pathB),
            "receipt-loss.bin",
            retryPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit),
            opKeys = Some(ledger.store)
          )
          .unsafeRunSync()
        proxy.shutdown()
        assert(res.isRight, s"GREEN: same-key retry must converge after the lost E1 receipt: $res")
        assert(proxy.droppedResponses.nonEmpty, "the proxy must actually have swallowed the E1 response")
        record(
          "T2-first-packet-loss-NEWPAIR",
          "GREEN",
          Map(
            "attachmentId" -> res.fold(_.toString, _.attachmentId),
            "droppedRequest" -> ord,
            "port" -> serverG.port
          )
        )
      finally ledger.release()
    finally serverG.stop()
  }

  /** T3 (R2): 末块回执丢失 —— 新对探测收敛（staged+摘要）；旧对红 = 客户端失败而 blob 已 staged。 */
  test("dual-end T3: final-chunk receipt loss — probe converges on staged+digest (red on old pair)") {
    if !bothBinsAvailable then skipUnlessBins()
    val newBin = newServerBin.get
    val baseBin = baseServerBin.get
    val zeroDelay = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit)
    val size = AttachContract.ChunkSize * 2 + 333

    // ── 红腿：旧链 × 旧服务端：客户端失败，而服务端 blob 已完整 staged（缺口实录）。──
    val server = startServer(baseBin, "t3-red")
    try
      seedFriendship(server.dbPath, "alice", "bob")
      val proxy = new LossyProxy(server.port)
      proxy.start()
      proxy.armDropOrdinal(finalChunkOrdinal(size), "/chunks")
      val driver = mkDriver(proxy.port, "alice", server.secret)
      val (path, sha, _) = syntheticFile(size)
      val res = legacyUpload(driver, "bob", path, size.toLong, sha).unsafeRunSync()
      proxy.shutdown()
      val blobs = blobShas(server.attachDir)
      record(
        "T3-final-chunk-loss-OLDPAIR",
        "RED",
        Map(
          "failure" -> res.fold(err => err, _ => "unexpected-success"),
          "stagedBlobOnServer" -> blobs.values.exists(_.equalsIgnoreCase(sha)),
          "port" -> server.port
        )
      )
      assert(res.isLeft, "RED: old chain must report permanent failure on the lost final receipt")
      assert(
        blobs.values.exists(_.equalsIgnoreCase(sha)),
        "RED evidence: the blob IS complete on the server while the client reports failure"
      )
    finally server.stop()

    // ── 绿腿：新客户端 × 新服务端：同判据 ⇒ 探测收敛 + 摘要自证。──
    val serverG = startServer(newBin, "t3-green")
    try
      seedFriendship(serverG.dbPath, "alice", "bob")
      val proxy = new LossyProxy(serverG.port)
      proxy.start()
      proxy.armDropOrdinal(finalChunkOrdinal(size), "/chunks")
      val driver = mkDriver(proxy.port, "alice", serverG.secret)
      val ledger = new TempLedger
      try
        val (path, sha, _) = syntheticFile(size)
        val res = AttachUpload
          .uploadFile(
            driver,
            "bob",
            os.Path(path),
            "final-loss.bin",
            retryPolicy = zeroDelay,
            opKeys = Some(ledger.store)
          )
          .unsafeRunSync()
        proxy.shutdown()
        res match
          case Right(up) =>
            assertEquals(up.sha256, sha, "completion proof = server-computed digest verified locally")
          case other => fail(s"GREEN: probe must converge on staged+digest, got $other")
        val blobs = blobShas(serverG.attachDir)
        record(
          "T3-final-chunk-loss-NEWPAIR",
          "GREEN",
          Map(
            "attachmentId" -> res.fold(_.toString, _.attachmentId),
            "blobDigestMatch" -> blobs.values.exists(_.equalsIgnoreCase(sha)),
            "port" -> serverG.port
          )
        )
      finally ledger.release()
    finally serverG.stop()
  }

  /** T4 (R3a): 客户端进程重启（新账本/新驱动实例，仅靠盘上文件）→ 同键 → 权威偏移续传。 */
  test("dual-end T4: client restart resumes from the authoritative offset under the SAME key") {
    if newServerBin.isEmpty then
      assume(newServerBin.isDefined, "UT_IDEM_SERVER_BIN not set — build the new server worktree first")
    val server = startServer(newServerBin.get, "t4")
    val serverResource = server
    try
      seedFriendship(serverResource.dbPath, "alice", "bob")
      val ledger = new TempLedger
      try
        val size = AttachContract.ChunkSize * 3 + 11
        val (path, sha, _) = syntheticFile(size)

        // 进程 A：首块确认后取消（取消 = 诚实未完成，键保持 pending）。
        val driverA = mkDriver(serverResource.port, "alice", serverResource.secret)
        val cancelled = new java.util.concurrent.atomic.AtomicBoolean(false)
        val hooksA = AttachUpload.Hooks(
          onChunk = p => IO { cancelled.set(true); () },
          cancelled = IO(cancelled.get())
        )
        val resA = AttachUpload
          .uploadFile(
            driverA,
            "bob",
            os.Path(path),
            "restart.bin",
            hooks = hooksA,
            retryPolicy = AttachUpload.RetryPolicy(maxRetries = 0, delay = _ => IO.unit),
            opKeys = Some(ledger.store)
          )
          .unsafeRunSync()
        assertEquals(resA, Left(AttachUpload.Failure.Cancelled), "process A must stop honestly at chunk 2")

        // 进程 B：全新实例（新账本对象 = 新进程语义；唯一通道 = 盘上账本文件）。
        val driverB = mkDriver(serverResource.port, "alice", serverResource.secret)
        val storeB = new UploadOpKeyStore(os.Path(ledger.dir.resolve("op-keys.json")))
        val resumed = ListBuffer.empty[AttachUpload.Progress]
        val hooksB = AttachUpload.Hooks(onChunk = p => IO { resumed += p; () })
        val resB = AttachUpload
          .uploadFile(
            driverB,
            "bob",
            os.Path(path),
            "restart.bin",
            hooks = hooksB,
            retryPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit),
            opKeys = Some(storeB)
          )
          .unsafeRunSync()
        assert(resB.isRight, s"process B must resume and complete: $resB")
        assert(resumed.nonEmpty, "process B must send at least one chunk")
        assert(
          resumed.head.bytesSent > AttachContract.ChunkSize,
          s"resume must SKIP landed bytes: first confirmed prefix = ${resumed.head.bytesSent}"
        )
        record(
          "T4-client-restart-resume",
          "GREEN",
          Map(
            "firstConfirmedPrefix" -> resumed.head.bytesSent,
            "totalBytes" -> size.toLong,
            "attachmentId" -> resB.fold(_.toString, _.attachmentId),
            "port" -> serverResource.port
          )
        )
      finally ledger.release()
    finally serverResource.stop()
  }

  /** T5 (R3b): 服务端进程重启（同库同目录重启）→ 上传链穿过停机窗口完成。 */
  test("dual-end T5: server restart mid-upload — the chain crosses the downtime and completes") {
    if newServerBin.isEmpty then
      assume(newServerBin.isDefined, "UT_IDEM_SERVER_BIN not set — build the new server worktree first")
    val bin = newServerBin.get
    val size = AttachContract.ChunkSize * 3 + 99
    val (path, sha, _) = syntheticFile(size)

    // 手工管理服务端生命周期（中途 kill + 同环境同端口重启）。
    // 🔴 端口必须固定：客户端拨的是 serverA.port——重启换端口 = 永远拨进
    // ConnectException（真实服务端重启也不换端口）。
    val root = Files.createTempDirectory("ut-idem-t5-")
    val dbPath = root.resolve("neblink-test.db")
    val attachDir = root.resolve("attach")
    Files.createDirectories(attachDir)
    val secret = randomSecret()
    val fixedPort = freePort()
    assertPortDiscipline(fixedPort)
    def launch(): ServerHandle =
      val port = fixedPort
      val logFile = root.resolve("server.log")
      val pb = new ProcessBuilder(bin.toAbsolutePath.toString)
      pb.environment().put("NEBLINK_SERVER_PORT", port.toString)
      pb.environment().put("NEBLINK_DB_PATH", dbPath.toAbsolutePath.toString)
      pb.environment().put("NEBLINK_ATTACHMENT_DIR", attachDir.toAbsolutePath.toString)
      // 同上：Local 字节后端测试替身（真双端验证基建）。
      pb.environment().put("NEBLINK_ATTACHMENT_LOCAL_BACKEND", attachDir.toAbsolutePath.toString)
      pb.environment().put("NEBFLOW_JWT_SECRET", secret)
      pb.environment().put("RUST_LOG", "info")
      pb.redirectOutput(logFile.toFile)
      pb.redirectErrorStream(true)
      val proc = pb.start()
      val h = ServerHandle(proc, port, dbPath, attachDir, secret, bin, logFile)
      waitForHealth(port)
      h

    val serverA = launch()
    val restarts = new java.util.concurrent.atomic.AtomicReference[ServerHandle](serverA)
    try
      seedFriendship(dbPath, "alice", "bob")
      val driver = mkDriver(serverA.port, "alice", serverA.secret)
      val killed = new java.util.concurrent.atomic.AtomicBoolean(false)
      val hooks = AttachUpload.Hooks(
        onChunk = p =>
          IO {
            if !killed.getAndSet(true) then
              // 第一块确认后：杀服务端（真实进程终止），同库重启。
              restarts.get().stop()
              restarts.set(launch())
          },
        cancelled = IO.pure(false)
      )
      val res = AttachUpload
        .pushFile(
          driver,
          "bob",
          "restart-srv.bin",
          size.toLong,
          sha,
          os.Path(path),
          hooks = hooks,
          // 重启窗口（Windows spawn + waitForHealth）可能 > 3.6 s ⇒ 预算加宽到 ~10 s。
          retryPolicy = AttachUpload.RetryPolicy(maxRetries = 14, delay = _ => IO.sleep(700.millis))
        )
        .unsafeRunSync()
      assert(res.isRight, s"upload must cross the server restart: $res")
      val blobs = blobShas(attachDir)
      assert(
        blobs.values.exists(_.equalsIgnoreCase(sha)),
        s"blob digest must match after restart-completion: ${blobs.keys}"
      )
      record(
        "T5-server-restart-midupload",
        "GREEN",
        Map(
          "attachmentId" -> res.fold(_.toString, _.attachmentId),
          "blobDigestMatch" -> true,
          "port" -> restarts.get().port
        )
      )
    finally
      restarts.get().stop()
      try Files.walk(root).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))
      catch case _: Throwable => ()
  }

  /** T6 (R4): 并发同键（双驱动同键同声明）→ 同一会话收敛。 */
  test("dual-end T6: concurrent same-key uploads converge to ONE session") {
    if newServerBin.isEmpty then
      assume(newServerBin.isDefined, "UT_IDEM_SERVER_BIN not set — build the new server worktree first")
    val server = startServer(newServerBin.get, "t6")
    val serverResource = server
    try
      seedFriendship(serverResource.dbPath, "alice", "bob")
      val driver1 = mkDriver(serverResource.port, "alice", serverResource.secret)
      val driver2 = mkDriver(serverResource.port, "alice", serverResource.secret)
      val size = AttachContract.ChunkSize + 55
      val (path, sha, _) = syntheticFile(size)
      val key = "77777777-7777-4777-8777-777777777777"

      def attempt(cli: NeblinkClient) =
        AttachUpload
          .pushFile(
            cli,
            "bob",
            "same.bin",
            size.toLong,
            sha,
            os.Path(path),
            retryPolicy = AttachUpload.RetryPolicy(maxRetries = 3, delay = _ => IO.sleep(100.millis)),
            idempotencyKey = Some(key)
          )

      // 两个互不相识的客户端实例，同键并发（服务端唯一索引 + 插入或查回收敛）。
      val (res1, res2) = (attempt(driver1), attempt(driver2)).parMapN((a, b) => (a, b)).unsafeRunSync()
      assert(res1.isRight, s"driver1 must complete: $res1")
      assert(res2.isRight, s"driver2 must complete: $res2")
      val id1 = res1.fold(_ => "", _.attachmentId)
      val id2 = res2.fold(_ => "", _.attachmentId)
      assertEquals(id1, id2, "concurrent same-key must share ONE session")
      val blobs = blobShas(serverResource.attachDir)
      assert(blobs.values.exists(_.equalsIgnoreCase(sha)), "the shared session's bytes are staged once")
      record(
        "T6-concurrent-same-key",
        "GREEN",
        Map(
          "sharedId" -> id1,
          "port" -> serverResource.port
        )
      )
    finally serverResource.stop()
  }

  /** T7 (R5): 不同操作同内容 → 两个独立会话（键 ≠ 内容哈希）。 */
  test("dual-end T7: different operations with identical content produce independent sessions") {
    if newServerBin.isEmpty then
      assume(newServerBin.isDefined, "UT_IDEM_SERVER_BIN not set — build the new server worktree first")
    val server = startServer(newServerBin.get, "t7")
    val serverResource = server
    try
      seedFriendship(serverResource.dbPath, "alice", "bob")
      val driver = mkDriver(serverResource.port, "alice", serverResource.secret)
      val size = 4096
      val (path, sha, _) = syntheticFile(size)
      val keyA = "88888888-8888-4888-8888-888888888888"
      val keyB = "88888889-8888-4888-8888-888888888889"
      val resA = AttachUpload
        .pushFile(
          driver,
          "bob",
          "content.bin",
          size.toLong,
          sha,
          os.Path(path),
          retryPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit),
          idempotencyKey = Some(keyA)
        )
        .unsafeRunSync()
      val resB = AttachUpload
        .pushFile(
          driver,
          "bob",
          "content.bin",
          size.toLong,
          sha,
          os.Path(path),
          retryPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit),
          idempotencyKey = Some(keyB)
        )
        .unsafeRunSync()
      assert(resA.isRight && resB.isRight, s"both operations must complete: $resA / $resB")
      val idA = resA.fold(_ => "", _.attachmentId)
      val idB = resB.fold(_ => "", _.attachmentId)
      assert(idA != idB, s"different keys must open independent sessions: $idA vs $idB")
      val blobs = blobShas(serverResource.attachDir)
      assert(
        blobs.values.count(_.equalsIgnoreCase(sha)) >= 2,
        s"both sessions' bytes must be on the server independently: ${blobs}"
      )
      record(
        "T7-different-ops-same-content",
        "GREEN",
        Map(
          "idA" -> idA,
          "idB" -> idB,
          "port" -> serverResource.port
        )
      )
    finally serverResource.stop()
  }

  /** T8 (R9): 新客户端 × 旧服务端 —— 探测得全新会话 ⇒ 有界全量回退完成。 */
  test("dual-end T8: new client × OLD server — final receipt loss falls back once and completes") {
    if baseServerBin.isEmpty then
      assume(baseServerBin.isDefined, "UT_IDEM_SERVER_BASE_BIN not set — build the baseline server worktree first")
    val server = startServer(baseServerBin.get, "t8")
    val serverResource = server
    try
      seedFriendship(serverResource.dbPath, "alice", "bob")
      val proxy = new LossyProxy(serverResource.port)
      proxy.start()
      val size = AttachContract.ChunkSize + 4321
      proxy.armDropOrdinal(finalChunkOrdinal(size.toLong), "/chunks")
      val driver = mkDriver(proxy.port, "alice", serverResource.secret)
      val (path, sha, _) = syntheticFile(size)
      val res = AttachUpload
        .pushFile(
          driver,
          "bob",
          "old-server.bin",
          size.toLong,
          sha,
          os.Path(path),
          retryPolicy = AttachUpload.RetryPolicy(maxRetries = 2, delay = _ => IO.unit),
          idempotencyKey = Some("66666666-6666-4666-8666-666666666666")
        )
        .unsafeRunSync()
      proxy.shutdown()
      assert(res.isRight, s"bounded fallback must complete against the old server: $res")
      val blobs = blobShas(serverResource.attachDir)
      assert(blobs.values.exists(_.equalsIgnoreCase(sha)), "the retried session's bytes must be staged")
      record(
        "T8-newclient-oldserver-fallback",
        "GREEN",
        Map(
          "attachmentId" -> res.fold(_.toString, _.attachmentId),
          "port" -> serverResource.port
        )
      )
    finally serverResource.stop()
  }

  /** T9 (R7, red): 旧客户端链 × 旧服务端 —— 末块回执丢失 = 客户端失败而 blob 已 staged。 */
  test("dual-end T9 (RED pin): old chain × old server fails while the blob is already staged") {
    if baseServerBin.isEmpty then
      assume(baseServerBin.isDefined, "UT_IDEM_SERVER_BASE_BIN not set — build the baseline server worktree first")
    val server = startServer(baseServerBin.get, "t9")
    val serverResource = server
    try
      seedFriendship(serverResource.dbPath, "alice", "bob")
      val proxy = new LossyProxy(serverResource.port)
      proxy.start()
      val size = AttachContract.ChunkSize + 999
      proxy.armDropOrdinal(finalChunkOrdinal(size.toLong), "/chunks")
      val driver = mkDriver(proxy.port, "alice", serverResource.secret)
      val (path, sha, _) = syntheticFile(size)
      val res = legacyUpload(driver, "bob", path, size.toLong, sha).unsafeRunSync()
      proxy.shutdown()
      assert(res.isLeft, "RED: the old chain must fail (this is the documented gap)")
      val blobs = blobShas(serverResource.attachDir)
      assert(blobs.values.exists(_.equalsIgnoreCase(sha)), "RED: the server nonetheless holds the complete staged blob")
      record(
        "T9-oldchain-oldserver-red",
        "RED",
        Map(
          "failure" -> res.fold(err => err, _ => "unexpected-success"),
          "stagedBlobOnServer" -> true,
          "port" -> serverResource.port
        )
      )
    finally serverResource.stop()
  }

  /** T10 (R8): 旧客户端链 × 新服务端 —— 行为零回归（同样的失败形状、同样 staged 落盘）。 */
  test("dual-end T10: legacy chain × NEW server behaves byte-identically to the old pair") {
    if newServerBin.isEmpty then
      assume(newServerBin.isDefined, "UT_IDEM_SERVER_BIN not set — build the new server worktree first")
    val server = startServer(newServerBin.get, "t10")
    val serverResource = server
    try
      seedFriendship(serverResource.dbPath, "alice", "bob")
      // 素上传：旧链在新服务端上必须照常完成（加法面不改变 keyless 行为）。
      val driver = mkDriver(serverResource.port, "alice", serverResource.secret)
      val sizeOk = 2048
      val (pathOk, shaOk, _) = syntheticFile(sizeOk)
      val okRes = legacyUpload(driver, "bob", pathOk, sizeOk.toLong, shaOk).unsafeRunSync()
      assert(okRes.isRight, s"plain legacy upload must complete on the new server: $okRes")

      // 末块回执丢失：旧链在新服务端上的失败形状与旧对一致（新服务端绝不伪造成功）。
      val proxy = new LossyProxy(serverResource.port)
      proxy.start()
      val size = AttachContract.ChunkSize + 1001
      proxy.armDropOrdinal(finalChunkOrdinal(size.toLong), "/chunks")
      val proxyDriver = mkDriver(proxy.port, "alice", serverResource.secret)
      val (path, sha, _) = syntheticFile(size)
      val res = legacyUpload(proxyDriver, "bob", path, size.toLong, sha).unsafeRunSync()
      proxy.shutdown()
      assert(res.isLeft, "legacy chain still fails on lost final receipts (server never fakes success)")
      assert(
        res.fold(_.contains("404"), _ => false),
        s"failure shape identical to old pair: ${res.fold(err => err, _.toString)}"
      )
      val blobs = blobShas(serverResource.attachDir)
      assert(blobs.values.exists(_.equalsIgnoreCase(sha)), "the staged blob is on the server (unchanged)")
      record(
        "T10-legacy-newserver-regression-pin",
        "GREEN",
        Map(
          "plainUpload" -> "ok",
          "failureShape" -> res.fold(err => err, _.toString).take(120),
          "port" -> serverResource.port
        )
      )
    finally serverResource.stop()
  }

end TransferIdempotencyDualEndSpec
