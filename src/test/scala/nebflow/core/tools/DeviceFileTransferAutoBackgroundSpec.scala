package nebflow.core.tools

import cats.effect.IO
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.actor.{ActorPath, ActorRef, AgentCommand, AgentDef, RootAgentIdentity}
import nebflow.core.xfer.EgressWhitelist
import nebflow.neblink.misc.FileTransferAction
import nebflow.shared.{AttachContract, BashResilienceConfig, PeerInfo}

import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*

/** DeviceFileTransfer 超时自动转后台端到端测试（本地回环夹具，不依赖真实远端设备）。 */
class DeviceFileTransferAutoBackgroundSpec extends CatsEffectSuite:

  override def munitIOTimeout: Duration = 60.seconds

  private var localRoot: Path = null
  private var peerRoot: Path = null
  private var ledgerFile: Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    localRoot = Files.createTempDirectory("xfer-autobg-local-")
    peerRoot = Files.createTempDirectory("xfer-autobg-peer-")
    ledgerFile = Files.createTempFile("xfer-autobg-ledger-", ".jsonl")
    Files.delete(ledgerFile)
    Seq(localRoot, peerRoot).foreach(_.toFile.deleteOnExit())
    EgressWhitelist.xferRootsOverride = Some(List(os.Path(localRoot), os.Path(peerRoot)))

  override def afterEach(context: munit.AfterEach): Unit =
    EgressWhitelist.xferRootsOverride = None

  private def localPath(rel: String): os.Path = os.Path(localRoot) / rel
  private def peerPath(rel: String): os.Path = os.Path(peerRoot) / rel

  private def writeBytes(p: os.Path, bytes: Array[Byte]): Unit =
    os.makeDir.all(p / os.up)
    os.write.over(p, bytes)

  private def payload(size: Int, seed: Int): Array[Byte] =
    Array.tabulate[Byte](size)(i => ((i * 31 + seed) % 251).toByte)

  private def shaOf(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  private def shaOfFile(p: os.Path): String = shaOf(os.read.bytes(p))

  private def peer: PeerInfo = PeerInfo("dev-peer-autobg", "PEERDEV", "linux", "10.0.0.9")

  private def recordingRef(sink: ConcurrentLinkedQueue[AgentCommand]): ActorRef[AgentCommand] =
    new ActorRef[AgentCommand]:
      val path: ActorPath = ActorPath("user", List("test-nebula"))
      def !(msg: AgentCommand): IO[Unit] = IO { sink.add(msg); () }
      def ?[R](makeMsg: ActorRef[R] => AgentCommand, t: Option[FiniteDuration]): IO[R] =
        IO.raiseError(new UnsupportedOperationException("ask not used in test"))

  private def rootCtx(
    budgetMs: Long,
    events: ConcurrentLinkedQueue[AgentCommand],
    wsFrames: ConcurrentLinkedQueue[Json] = new ConcurrentLinkedQueue[Json]()
  ): ToolContext =
    ToolContext(
      projectRoot = localRoot.toString,
      agentDef = Some(AgentDef(name = RootAgentIdentity.Name, description = "", tools = Nil)),
      depth = 0,
      sessionId = Some("root-test-session"),
      rootSessionId = Some("root-test-session"),
      agentActorRef = Some(recordingRef(events)),
      wsSend = Some(j => IO { wsFrames.add(j); () }),
      bashConfig = BashResilienceConfig(foregroundWaitBudgetMs = budgetMs)
    )

  /** 限速/断线可控的本地回环传输桩（纯 IO，避免在计算池内调用 unsafeRunSync）。 */
  private final class SlowLoopbackTransport(
    val chunkDelay: FiniteDuration = 0.millis,
    var failAfterChunkIndex: Option[Int] = None
  ) extends DeviceXferService.XferTransport:

    val putCount = new AtomicInteger(0)
    val getCount = new AtomicInteger(0)

    private def runReceiver(params: JsonObject): IO[Either[String, Json]] =
      FileTransferAction.handle(params)

    def probe(p: PeerInfo, path: String, directOnly: Boolean): IO[Either[String, RemoteExecutor.XferDispatch]] =
      val params = JsonObject("direction" -> "probe".asJson, "path" -> path.asJson, "scope" -> "xfer".asJson)
      runReceiver(params).map(_.map(RemoteExecutor.XferDispatch("p2p", _)))

    def putChunk(
      p: PeerInfo,
      path: String,
      contentB64: String,
      chunkIndex: Int,
      totalBytes: Long,
      chunkSize: Int,
      chunkSha256: String,
      wholeSha256: String,
      transferId: String,
      onConflict: String,
      directOnly: Boolean
    ): IO[Either[String, RemoteExecutor.XferDispatch]] =
      IO(putCount.incrementAndGet()) *> IO.sleep(chunkDelay) *> {
        if failAfterChunkIndex.exists(chunkIndex >= _) then IO.pure(Left("p2p: simulated connection drop (timed out)"))
        else
          val params = JsonObject(
            "direction" -> "put".asJson,
            "path" -> path.asJson,
            "content" -> contentB64.asJson,
            "chunkIndex" -> chunkIndex.asJson,
            "totalBytes" -> totalBytes.asJson,
            "chunkSize" -> chunkSize.asJson,
            "chunkSha256" -> chunkSha256.asJson,
            "wholeSha256" -> wholeSha256.asJson,
            "transferId" -> transferId.asJson,
            "onConflict" -> onConflict.asJson,
            "overwrite" -> true.asJson,
            "scope" -> "xfer".asJson
          )
          runReceiver(params).map(_.map(RemoteExecutor.XferDispatch("p2p", _)))
      }

    def getChunk(
      p: PeerInfo,
      path: String,
      chunkIndex: Int,
      chunkSize: Int,
      wantWholeSha256: Boolean,
      directOnly: Boolean
    ): IO[Either[String, RemoteExecutor.XferDispatch]] =
      IO(getCount.incrementAndGet()) *> IO.sleep(chunkDelay) *> {
        if failAfterChunkIndex.exists(chunkIndex >= _) then IO.pure(Left("p2p: simulated connection drop (timed out)"))
        else
          val params = JsonObject(
            "direction" -> "get".asJson,
            "path" -> path.asJson,
            "chunkIndex" -> chunkIndex.asJson,
            "chunkSize" -> chunkSize.asJson,
            "wantWholeSha256" -> wantWholeSha256.asJson,
            "scope" -> "xfer".asJson
          )
          runReceiver(params).map(_.map(RemoteExecutor.XferDispatch("p2p", _)))
      }

  private def pollEvent(
    events: ConcurrentLinkedQueue[AgentCommand],
    jobId: String,
    deadline: FiniteDuration = 15.seconds
  ): IO[AgentCommand.ExternalEvent] =
    def loop: IO[AgentCommand.ExternalEvent] =
      IO {
        events.toArray.toList.collectFirst {
          case e: AgentCommand.ExternalEvent if e.metadata("taskId").flatMap(_.asString).contains(jobId) => e
        }
      }.flatMap {
        case Some(ev) => IO.pure(ev)
        case None => IO.sleep(40.millis) *> loop
      }
    loop.timeout(deadline)

  test(
    "push slow transfer exceeding foregroundWaitBudgetMs auto-backgrounds, returns progress receipt, and notifies on completion"
  ) {
    val data = payload(5 * AttachContract.ChunkSize, seed = 11)
    val src = localPath("slow-push.bin")
    val dst = peerPath("landed-push.bin")
    writeBytes(src, data)

    val transport = new SlowLoopbackTransport(chunkDelay = 200.millis)
    val svc = new DeviceXferService(transport, os.Path(ledgerFile))
    val events = new ConcurrentLinkedQueue[AgentCommand]()
    val wsFrames = new ConcurrentLinkedQueue[Json]()
    val ctx = rootCtx(budgetMs = 450L, events = events, wsFrames = wsFrames)

    for
      out <- DeviceFileTransferTool
        .callWith(
          JsonObject(
            "op" -> "push".asJson,
            "device" -> peer.deviceName.asJson,
            "paths" -> Json.arr(src.toString.asJson),
            "remotePath" -> dst.toString.asJson
          ),
          ctx,
          svc,
          Some(peer)
        )
        .timeout(15.seconds)
      raw = out.fold(err => fail(s"expected background receipt, got error: ${err.message}"), identity)
      receiptJson = parse(raw).getOrElse(fail(s"receipt must be valid json: $raw"))
      hc = receiptJson.hcursor
      _ = assertEquals(hc.downField("status").as[String].toOption, Some("backgrounded"), s"raw=$raw")
      jobId = hc.downField("jobId").as[String].getOrElse(fail(s"missing jobId: $raw"))
      tid = hc.downField("transferId").as[String].getOrElse(fail(s"missing transferId: $raw"))
      bytesTransferred = hc.downField("bytesTransferred").as[Long].getOrElse(-1L)
      totalBytes = hc.downField("totalBytes").as[Long].getOrElse(-1L)
      percent = hc.downField("percent").as[Double].getOrElse(-1.0)
      receiptText = hc.downField("receipt").as[String].getOrElse("")
      _ = assert(
        bytesTransferred > 0L && bytesTransferred < data.length.toLong,
        s"expected partial bytes, got $bytesTransferred"
      )
      _ = assertEquals(totalBytes, data.length.toLong)
      _ = assert(percent > 0.0 && percent < 100.0, s"expected partial percent, got $percent")
      _ = assert(receiptText.contains(s"[Background job started] Job ID: $jobId"))
      _ = assert(receiptText.contains(tid))
      _ = assert(hc.downField("query").as[String].getOrElse("").contains("status"))
      _ = assert(hc.downField("cancel").as[String].getOrElse("").contains("cancel"))
      ev <- pollEvent(events, jobId)
      _ = assertEquals(ev.source, "background-task")
      _ = assertEquals(ev.eventType, "completed")
      _ = assert(ev.payload.contains("[Background task completed]"))
      _ = assert(ev.payload.contains(tid))
      _ = assertEquals(os.exists(dst), true)
      _ = assertEquals(shaOfFile(dst), shaOf(data))
      wsStatuses = wsFrames.toArray.toList.map(
        _.asInstanceOf[Json].hcursor.downField("status").as[String].getOrElse("")
      )
      _ = assert(wsStatuses.contains("running"))
      _ = assert(wsStatuses.contains("completed"))
    yield ()
  }

  test("explicit timeout overrides configured foregroundWaitBudgetMs (both shorter and longer)") {
    val data = payload(3 * AttachContract.ChunkSize, seed = 22)
    val src = localPath("timeout-override.bin")
    val dst1 = peerPath("timeout-short.bin")
    val dst2 = peerPath("timeout-long.bin")
    writeBytes(src, data)

    val transport = new SlowLoopbackTransport(chunkDelay = 80.millis)
    val svc = new DeviceXferService(transport, os.Path(ledgerFile))
    val events = new ConcurrentLinkedQueue[AgentCommand]()

    for
      shortRes <- DeviceFileTransferTool
        .callWith(
          JsonObject(
            "op" -> "push".asJson,
            "device" -> peer.deviceName.asJson,
            "paths" -> Json.arr(src.toString.asJson),
            "remotePath" -> dst1.toString.asJson,
            "timeout" -> 100.asJson
          ),
          rootCtx(budgetMs = 5000L, events = events),
          svc,
          Some(peer)
        )
        .timeout(15.seconds)
      shortOut = shortRes.fold(e => fail(e.message), identity)
      shortJson = parse(shortOut).getOrElse(fail(s"invalid json: $shortOut"))
      _ = assertEquals(
        shortJson.hcursor.downField("status").as[String].toOption,
        Some("backgrounded"),
        s"shortOut=$shortOut"
      )
      jobId = shortJson.hcursor.downField("jobId").as[String].getOrElse(fail(s"missing jobId: $shortOut"))
      _ <- pollEvent(events, jobId)
      longRes <- DeviceFileTransferTool
        .callWith(
          JsonObject(
            "op" -> "push".asJson,
            "device" -> peer.deviceName.asJson,
            "paths" -> Json.arr(src.toString.asJson),
            "remotePath" -> dst2.toString.asJson,
            "timeout" -> 3000.asJson
          ),
          rootCtx(budgetMs = 50L, events = events),
          svc,
          Some(peer)
        )
        .timeout(15.seconds)
      longOut = longRes.fold(e => fail(e.message), identity)
      longJson = parse(longOut).getOrElse(fail("invalid json"))
      _ = assertEquals(longJson.hcursor.downField("summary").downField("completed").as[Int].toOption, Some(1))
      _ = assertEquals(os.exists(dst2), true)
    yield ()
  }

  test("pull slow transfer auto-backgrounds and notifies; status and cancel never auto-background") {
    val data = payload(4 * AttachContract.ChunkSize, seed = 33)
    val remoteSrc = peerPath("pull-src.bin")
    val localDst = localPath("pull-dst.bin")
    writeBytes(remoteSrc, data)

    val transport = new SlowLoopbackTransport(chunkDelay = 110.millis)
    val svc = new DeviceXferService(transport, os.Path(ledgerFile))
    val events = new ConcurrentLinkedQueue[AgentCommand]()
    val ctx = rootCtx(budgetMs = 180L, events = events)

    for
      res <- DeviceFileTransferTool
        .callWith(
          JsonObject(
            "op" -> "pull".asJson,
            "device" -> peer.deviceName.asJson,
            "remotePath" -> remoteSrc.toString.asJson,
            "targetPath" -> localDst.toString.asJson
          ),
          ctx,
          svc,
          Some(peer)
        )
        .timeout(15.seconds)
      out = res.fold(e => fail(e.message), identity)
      j = parse(out).getOrElse(fail("invalid json"))
      _ = assertEquals(j.hcursor.downField("op").as[String].toOption, Some("pull"))
      _ = assertEquals(j.hcursor.downField("status").as[String].toOption, Some("backgrounded"))
      jobId = j.hcursor.downField("jobId").as[String].getOrElse(fail("missing jobId"))
      tid = j.hcursor.downField("transferId").as[String].getOrElse(fail("missing transferId"))
      stRes <- DeviceFileTransferTool
        .callWith(
          JsonObject("op" -> "status".asJson, "transferId" -> tid.asJson, "timeout" -> 1.asJson),
          rootCtx(budgetMs = 1L, events = events),
          svc,
          Some(peer)
        )
        .timeout(15.seconds)
      statusOut = stRes.fold(e => fail(e.message), identity)
      sj = parse(statusOut).getOrElse(fail("invalid status json"))
      _ = assertNotEquals(sj.hcursor.downField("status").as[String].toOption, Some("backgrounded"))
      _ = assertEquals(sj.hcursor.downField("transferId").as[String].toOption, Some(tid))
      ev <- pollEvent(events, jobId)
      _ = assertEquals(ev.eventType, "completed")
      _ = assertEquals(shaOfFile(localDst), shaOf(data))
    yield ()
  }

  test("cancel stops a backgrounded transfer between chunks and emits terminal notification") {
    val data = payload(6 * AttachContract.ChunkSize, seed = 44)
    val src = localPath("cancel-src.bin")
    val dst = peerPath("cancel-dst.bin")
    writeBytes(src, data)

    val transport = new SlowLoopbackTransport(chunkDelay = 120.millis)
    val svc = new DeviceXferService(transport, os.Path(ledgerFile))
    val events = new ConcurrentLinkedQueue[AgentCommand]()
    val ctx = rootCtx(budgetMs = 180L, events = events)

    for
      res <- DeviceFileTransferTool
        .callWith(
          JsonObject(
            "op" -> "push".asJson,
            "device" -> peer.deviceName.asJson,
            "paths" -> Json.arr(src.toString.asJson),
            "remotePath" -> dst.toString.asJson
          ),
          ctx,
          svc,
          Some(peer)
        )
        .timeout(15.seconds)
      out = res.fold(e => fail(e.message), identity)
      j = parse(out).getOrElse(fail(s"invalid json: $out"))
      jobId = j.hcursor.downField("jobId").as[String].getOrElse(fail(s"missing jobId: $out"))
      tid = j.hcursor.downField("transferId").as[String].getOrElse(fail(s"missing transferId: $out"))
      cRes <- DeviceFileTransferTool
        .callWith(
          JsonObject("op" -> "cancel".asJson, "transferId" -> tid.asJson, "timeout" -> 1.asJson),
          rootCtx(budgetMs = 1L, events = events),
          svc,
          Some(peer)
        )
        .timeout(15.seconds)
      cancelOut = cRes.fold(e => fail(e.message), identity)
      cj = parse(cancelOut).getOrElse(fail("invalid cancel json"))
      _ = assertEquals(cj.hcursor.downField("cancelRequested").as[Boolean].toOption, Some(true))
      ev <- pollEvent(events, jobId)
      _ = assertEquals(ev.eventType, "failed")
      _ = assert(ev.payload.contains("cancelled"))
      _ = assertEquals(os.exists(dst), false)
      stRes <- DeviceFileTransferTool
        .callWith(JsonObject("op" -> "status".asJson, "transferId" -> tid.asJson), ctx, svc, Some(peer))
        .timeout(15.seconds)
      st = stRes.fold(e => fail(e.message), identity)
      _ = assertEquals(parse(st).toOption.flatMap(_.hcursor.downField("state").as[String].toOption), Some("cancelled"))
    yield ()
  }

  test("disconnect failure notifies agent and allows status lookup + resume by transferId across service instances") {
    val data = payload(4 * AttachContract.ChunkSize, seed = 55)
    val src = localPath("resume-src.bin")
    val dst = peerPath("resume-dst.bin")
    writeBytes(src, data)

    val transport1 = new SlowLoopbackTransport(chunkDelay = 120.millis, failAfterChunkIndex = Some(2))
    val svc1 = new DeviceXferService(transport1, os.Path(ledgerFile))
    val events = new ConcurrentLinkedQueue[AgentCommand]()
    val ctx = rootCtx(budgetMs = 180L, events = events)

    for
      res <- DeviceFileTransferTool
        .callWith(
          JsonObject(
            "op" -> "push".asJson,
            "device" -> peer.deviceName.asJson,
            "paths" -> Json.arr(src.toString.asJson),
            "remotePath" -> dst.toString.asJson
          ),
          ctx,
          svc1,
          Some(peer)
        )
        .timeout(15.seconds)
      out = res.fold(e => fail(e.message), identity)
      j = parse(out).getOrElse(fail(s"invalid json: $out"))
      _ = assertEquals(j.hcursor.downField("status").as[String].toOption, Some("backgrounded"), s"out=$out")
      jobId = j.hcursor.downField("jobId").as[String].getOrElse(fail(s"missing jobId: $out"))
      tid = j.hcursor.downField("transferId").as[String].getOrElse(fail("missing transferId"))
      failEv <- pollEvent(events, jobId)
      _ = assertEquals(failEv.eventType, "failed")
      _ = assert(failEv.payload.contains("PEER_UNREACHABLE") || failEv.payload.contains("failed"))
      transport2 = new SlowLoopbackTransport(chunkDelay = 10.millis, failAfterChunkIndex = None)
      svc2 = new DeviceXferService(transport2, os.Path(ledgerFile))
      stRes <- DeviceFileTransferTool
        .callWith(JsonObject("op" -> "status".asJson, "transferId" -> tid.asJson), ctx, svc2, Some(peer))
        .timeout(15.seconds)
      statusOut = stRes.fold(e => fail(e.message), identity)
      sj = parse(statusOut).getOrElse(fail("invalid status json"))
      _ = assertEquals(sj.hcursor.downField("transferId").as[String].toOption, Some(tid))
      _ = assertEquals(sj.hcursor.downField("state").as[String].toOption, Some("failed"))
      _ = assert(sj.hcursor.downField("bytesVerified").as[Long].getOrElse(0L) >= AttachContract.ChunkSize.toLong)
      resumeRes <- DeviceFileTransferTool
        .callWith(
          JsonObject(
            "op" -> "push".asJson,
            "device" -> peer.deviceName.asJson,
            "paths" -> Json.arr(src.toString.asJson),
            "remotePath" -> dst.toString.asJson,
            "transferId" -> tid.asJson,
            "timeout" -> 10000.asJson
          ),
          ctx,
          svc2,
          Some(peer)
        )
        .timeout(15.seconds)
      resumeOut = resumeRes.fold(e => fail(e.message), identity)
      rj = parse(resumeOut).getOrElse(fail("invalid resume json"))
      _ = assertEquals(rj.hcursor.downField("summary").downField("completed").as[Int].toOption, Some(1))
      _ = assertEquals(shaOfFile(dst), shaOf(data))
    yield ()
  }

end DeviceFileTransferAutoBackgroundSpec
