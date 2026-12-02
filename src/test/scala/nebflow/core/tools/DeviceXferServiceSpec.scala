package nebflow.core.tools

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.core.xfer.EgressWhitelist
import nebflow.neblink.misc.FileTransferAction
import nebflow.shared.{AttachContract, PeerInfo}

import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * DeviceXferService 端到端（agent 跨设备文件传输批 #3425；设计 §4.2/§4.5/§4.6、
 * M2-M4 里程碑 + §7「端到端（自环）」验收档）。
 *
 * ## 桩/真跑边界（如实申报；自环 ≠ 真双端）
 *
 * - **真的**：发送侧编排全链（probe 断点续传、逐块校验、台账、取消、路由聚合、
 *   结构化回执）+ **真实接收端**（`FileTransferAction.handle` 的 scope=xfer 分支：
 *   闸 / temp / 摘要 / commit / 三策略）——摘要由接收端从它盘上的字节自算，不是手写
 *   假语义；落点 = 本机临时目录里扮演「两端共享根」的两棵树（合成数据）。
 * - **假的**：网线与两条腿的路由（[[ScriptedPeer]] 桩按脚本让 p2p/relay 腿失败——
 *   leg 标签是桩里**显式声明**的，不是网络实测）；单 JVM 同时扮演两端（白名单根表
 *   经 `EgressWhitelist.xferRootsOverride` 注入，生产数据根零触碰）。
 * - **没有跑的**：真双端实机清单（设计 §7 [未验] 档）——两台实机需要部署新引擎并
 *   连现网，本批红线禁止 ⇒ 如实标注 [未验]，不以自环冒充实测。
 */
class DeviceXferServiceSpec extends CatsEffectSuite:

  /** Either 解包（测试断言失败语义：Left ⇒ fail）。 */
  private def unwrap(e: Either[String, Json]): Json = e match
    case Right(j) => j
    case Left(err) => fail(s"expected receipt: $err")

  // ---------- 夹具 ----------

  private var localRoot: Path = null
  private var peerRoot: Path = null
  private var outsideRoot: Path = null
  private var ledgerFile: Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    localRoot = Files.createTempDirectory("xfer-svc-local-")
    peerRoot = Files.createTempDirectory("xfer-svc-peer-")
    outsideRoot = Files.createTempDirectory("xfer-svc-outside-")
    ledgerFile = Files.createTempFile("xfer-svc-ledger-", ".jsonl")
    Files.delete(ledgerFile) // 服务会按需建父目录；从空开始
    Seq(localRoot, peerRoot, outsideRoot).foreach(_.toFile.deleteOnExit())
    EgressWhitelist.xferRootsOverride = Some(List(os.Path(localRoot), os.Path(peerRoot)))

  override def afterEach(context: munit.AfterEach): Unit =
    EgressWhitelist.xferRootsOverride = None

  private def localPath(rel: String): os.Path = os.Path(localRoot) / rel
  private def peerPath(rel: String): os.Path = os.Path(peerRoot) / rel
  private def outsidePath(rel: String): os.Path = os.Path(outsideRoot) / rel

  private def writeBytes(p: os.Path, bytes: Array[Byte]): Unit =
    os.makeDir.all(p / os.up)
    os.write.over(p, bytes)

  private def payload(size: Int, seed: Int): Array[Byte] =
    Array.tabulate[Byte](size)(i => ((i * 31 + seed) % 251).toByte)

  private def shaOf(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  private def shaOfFile(p: os.Path): String = shaOf(os.read.bytes(p))

  private def peer: PeerInfo = PeerInfo("dev-peer-0001", "PEERDEV", "linux", "10.0.0.9")

  /**
   * 网线桩：入参转交**真实接收端**（FileTransferAction scope=xfer 分支）；p2p/relay
   * 双腿按脚本失败（leg 标签显式声明，非网络实测）。
   *
   * @param p2pFailChunkIndexes 这些 chunkIndex 在 p2p 腿传输层失败（dispatch 内换 relay 腿）
   * @param failAllP2p 全部 p2p 派发失败（directOnly / 双腿不通场景的驱动器）
   * @param relayDown relay 腿也不可用（双腿不通 / 中断场景）
   * @param legacyReceiver 旧引擎：剥 scope 键（回执无 scopeApplied 判据 ⇒ PEER_TOO_OLD 面）
   * @param onPutChunk 块级挂钩（取消测试用：index → 挂起效应）
   */
  private final class ScriptedPeer(
    var p2pFailChunkIndexes: Set[Int] = Set.empty,
    var failAllP2p: Boolean = false,
    var relayDown: Boolean = false,
    val legacyReceiver: Boolean = false,
    var onPutChunk: Int => IO[Unit] = _ => IO.unit
  ) extends DeviceXferService.XferTransport:

    val relayDispatches = new AtomicInteger(0)
    val p2pDispatches = new AtomicInteger(0)
    val pushedChunkIndexes = new java.util.concurrent.ConcurrentLinkedQueue[Integer]()
    val fetchedChunkIndexes = new java.util.concurrent.ConcurrentLinkedQueue[Integer]()

    private def runReceiver(params: JsonObject): Either[String, Json] =
      val effective =
        if legacyReceiver then JsonObject.fromMap(params.toMap - "scope") else params
      FileTransferAction.handle(effective).unsafeRunSync()

    private def dispatch(
      params: JsonObject,
      chunkIndex: Option[Int],
      directOnly: Boolean
    ): IO[Either[String, RemoteExecutor.XferDispatch]] =
      val failsOnP2p = failAllP2p || chunkIndex.exists(p2pFailChunkIndexes.contains)
      if !failsOnP2p then
        IO(p2pDispatches.incrementAndGet()).flatMap { _ =>
          chunkIndex.foreach(i => pushedChunkIndexes.add(i))
          onPutChunk(chunkIndex.getOrElse(-1)).attempt.flatMap {
            case Left(e) => IO.pure(Left(s"p2p: harness hook failed: ${e.getMessage}"))
            case Right(_) => IO.pure(runReceiver(params).map(RemoteExecutor.XferDispatch("p2p", _)))
          }
        }
      else
        IO(p2pDispatches.incrementAndGet()).flatMap { _ =>
          if directOnly then
            IO.pure(
              Left(
                s"[${AttachContract.Codes.RouteDirectOnlyUnavailable}] direct connection to ${peer.deviceName} failed " +
                  "(scripted) and directOnly=true disables the relay leg for this transfer — zero relay bytes were sent"
              )
            )
          else if relayDown then IO.pure(Left("p2p: connection refused (scripted); relay: relay failed (scripted)"))
          else
            IO(relayDispatches.incrementAndGet()).flatMap { _ =>
              IO.pure(runReceiver(params).map(RemoteExecutor.XferDispatch("relay", _)))
            }
        }

    def probe(peerInfo: PeerInfo, path: String, directOnly: Boolean): IO[Either[String, RemoteExecutor.XferDispatch]] =
      dispatch(
        JsonObject("direction" -> "probe".asJson, "path" -> path.asJson, "scope" -> "xfer".asJson),
        chunkIndex = None,
        directOnly
      )

    def putChunk(
      peerInfo: PeerInfo,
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
      dispatch(
        JsonObject(
          "direction" -> "put".asJson,
          "path" -> path.asJson,
          "content" -> contentB64.asJson,
          "scope" -> "xfer".asJson,
          "transferId" -> transferId.asJson,
          "onConflict" -> onConflict.asJson,
          "overwrite" -> true.asJson,
          "chunkIndex" -> chunkIndex.asJson,
          "totalBytes" -> totalBytes.asJson,
          "chunkSize" -> chunkSize.asJson,
          "chunkSha256" -> chunkSha256.asJson,
          "wholeSha256" -> wholeSha256.asJson
        ),
        chunkIndex = Some(chunkIndex),
        directOnly
      )

    def getChunk(
      peerInfo: PeerInfo,
      path: String,
      chunkIndex: Int,
      chunkSize: Int,
      wantWholeSha256: Boolean,
      directOnly: Boolean
    ): IO[Either[String, RemoteExecutor.XferDispatch]] =
      fetchedChunkIndexes.add(chunkIndex)
      dispatch(
        JsonObject(
          "direction" -> "get".asJson,
          "path" -> path.asJson,
          "scope" -> "xfer".asJson,
          "chunkIndex" -> chunkIndex.asJson,
          "chunkSize" -> chunkSize.asJson,
          "wantWholeSha256" -> wantWholeSha256.asJson
        ),
        chunkIndex = Some(chunkIndex),
        directOnly
      )
  end ScriptedPeer

  private def mkService(scripts: ScriptedPeer): DeviceXferService =
    new DeviceXferService(transport = scripts, ledgerPath = os.Path(ledgerFile))

  private def parseItems(receipt: String): List[Json] =
    io.circe.parser
      .parse(receipt)
      .toOption
      .flatMap(_.hcursor.downField("items").as[List[Json]].toOption)
      .getOrElse(Nil)

  private def itemField(item: Json, name: String): String =
    item.hcursor.downField(name).as[String].getOrElse("")

  private def errCode(item: Json): String =
    item.hcursor.downField("error").downField("code").as[String].getOrElse("")

  /** push 级结构化错误体（AttachError JSON 串）的码解析。 */
  private def errOfRaw(raw: String): (String, String) =
    val from = raw.indexOf('{')
    val json =
      if from < 0 then io.circe.parser.parse(raw).toOption.getOrElse(Json.obj())
      else io.circe.parser.parse(raw.substring(from)).toOption.getOrElse(Json.obj())
    val hc = json.hcursor
    (hc.downField("code").as[String].getOrElse(""), hc.downField("message").as[String].getOrElse(""))

  // ---------- push：端到端（自环） ----------

  test("push happy path: both-side sha256 match, canonical landedPath, legs=[p2p], no bytes in receipt") {
    val bytes = payload(5000, 7)
    val src = localPath("push-src.bin")
    writeBytes(src, bytes)
    val scripted = ScriptedPeer()
    val svc = mkService(scripted)
    val out = svc
      .push(
        peer,
        List(src),
        peerPath("push-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val json = out.getOrElse(fail(s"expected receipt, got ${out.swap.getOrElse("").take(300)}"))
    val items = json.hcursor.downField("items").as[List[Json]].getOrElse(Nil)
    assertEquals(items.size, 1)
    val item = items.head
    assertEquals(itemField(item, "status"), "completed")
    assertEquals(itemField(item, "sha256"), shaOf(bytes))
    assertEquals(itemField(item, "remoteSha256"), shaOf(bytes))
    assertEquals(
      EgressWhitelist.normalize(os.Path(itemField(item, "landedPath"))),
      EgressWhitelist.normalize(peerPath("push-landed.bin"))
    )
    assertEquals(shaOfFile(peerPath("push-landed.bin")), shaOf(bytes))
    assertEquals(json.hcursor.downField("route").downField("legs").as[List[String]].getOrElse(Nil), List("p2p"))
    // 冒烟红线①：回执不含文件字节（体积有界——无 content/base64 键）。
    assert(!json.noSpaces.contains("content"), "receipt must not carry a content key")
    assertEquals(json.noSpaces.length < 4096, true, "receipt must stay metadata-sized")
  }

  test("push batch: independent per-item outcomes across two files") {
    val b1 = payload(3000, 11)
    val b2 = payload(2000, 12)
    val s1 = localPath("b1.bin")
    val s2 = localPath("b2.bin")
    writeBytes(s1, b1)
    writeBytes(s2, b2)
    val svc = mkService(ScriptedPeer())
    val out = svc
      .push(
        peer,
        List(s1, s2),
        peerPath("batchdir").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val json = out.getOrElse(fail(s"expected receipt, got ${out.swap.getOrElse("").take(300)}"))
    val items = json.hcursor.downField("items").as[List[Json]].getOrElse(Nil)
    assertEquals(items.size, 2)
    assertEquals(items.count(i => itemField(i, "status") == "completed"), 2)
    assertEquals(shaOfFile(peerPath("batchdir") / "b1.bin"), shaOf(b1))
    assertEquals(shaOfFile(peerPath("batchdir") / "b2.bin"), shaOf(b2))
  }

  test("interrupted push fails explicitly, then the same transferId resumes from the authoritative offset") {
    val bytes = payload(4000, 13)
    val src = localPath("resume-src.bin")
    writeBytes(src, bytes)
    val tid = "resume-tid-0001"
    val scripted = ScriptedPeer(p2pFailChunkIndexes = Set(1), relayDown = true)
    val svc = mkService(scripted)
    val first = svc
      .push(
        peer,
        List(src),
        peerPath("resume-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = Some(tid),
        chunkSize = 1024
      )
      .unsafeRunSync()
    val items1 = parseItems(unwrap(first).noSpaces)
    assertEquals(items1.head.hcursor.downField("status").as[String].getOrElse(""), "failed")
    assertEquals(errCode(items1.head), AttachContract.Codes.PeerUnreachable)
    // 接收端 temp 已有第一块（128 B）。
    assertEquals(os.size(peerPath("resume-landed.bin.__xfer-resume-t.part")), 1024L)

    // 第二次推（同 transferId；腿恢复）：从权威 offset 续传——不再发第 0 块。
    scripted.relayDown = false
    scripted.p2pFailChunkIndexes = Set.empty
    val pushedBefore = scripted.pushedChunkIndexes.asScala.toList
    val second = svc
      .push(
        peer,
        List(src),
        peerPath("resume-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = Some(tid),
        chunkSize = 1024
      )
      .unsafeRunSync()
    val items2 = parseItems(unwrap(second).noSpaces)
    assertEquals(items2.head.hcursor.downField("status").as[String].getOrElse(""), "completed")
    assertEquals(shaOfFile(peerPath("resume-landed.bin")), shaOf(bytes))
    val pushedInSecond = scripted.pushedChunkIndexes.asScala.toList.drop(pushedBefore.size)
    assertEquals(!pushedInSecond.contains(0), true, "resume must not re-send the first chunk")
  }

  test("cancel: stops between chunks, bytes honest, temp kept; same-transferId push then completes") {
    val bytes = payload(4000, 17)
    val src = localPath("cancel-src.bin")
    writeBytes(src, bytes)
    val tid = "cancel-tid-0001"
    val enteredChunk1 = IO.deferred[Unit].unsafeRunSync()
    val releaseChunk1 = IO.deferred[Unit].unsafeRunSync()
    val entered = enteredChunk1.get.unsafeToFuture()
    val scripted = new ScriptedPeer(onPutChunk =
      idx =>
        if idx == 1 then enteredChunk1.complete(Right(())).void *> releaseChunk1.get.void
        else IO.unit
    )
    val svc = mkService(scripted)
    for
      fiber <- svc
        .push(
          peer,
          List(src),
          peerPath("cancel-landed.bin").toString,
          FileTransferAction.XferConflictPolicy.Fail,
          directOnly = false,
          transferId = Some(tid),
          chunkSize = 1024
        )
        .start
      _ <- IO { scala.concurrent.blocking { scala.concurrent.Await.result(entered, 15.seconds) } }
      cancelOut <- svc.cancel(tid)
      _ = assertEquals(cancelOut.isRight, true, "cancel must find the in-flight transfer")
      _ <- releaseChunk1.complete(Right(()))
      json <- fiber.join.flatMap {
        case cats.effect.kernel.Outcome.Succeeded(io) => io
        case cats.effect.kernel.Outcome.Errored(e) => IO.raiseError(e)
        case cats.effect.kernel.Outcome.Canceled() =>
          IO.raiseError(new IllegalStateException("transfer fiber cancelled"))
      }
      item = parseItems(unwrap(json).noSpaces).head
      _ = assertEquals(item.hcursor.downField("status").as[String].getOrElse(""), "cancelled")
      _ = assertEquals(
        item.hcursor.downField("bytes").as[Long].getOrElse(-1L),
        2048L,
        "bytes must be honest (chunk0+chunk1 acked)"
      )
      _ = assertEquals(os.exists(peerPath("cancel-landed.bin.__xfer-cancel-t.part")), true, "temp part is kept")
      _ = assertEquals(!os.exists(peerPath("cancel-landed.bin")), true, "nothing committed on cancel")
      // 同 transferId 重推 ⇒ 续传完成。
      _ <- IO(scripted.onPutChunk = _ => IO.unit)
      second <- svc.push(
        peer,
        List(src),
        peerPath("cancel-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = Some(tid),
        chunkSize = 1024
      )
      items2 = parseItems(unwrap(second).noSpaces)
      _ = assertEquals(items2.head.hcursor.downField("status").as[String].getOrElse(""), "completed")
      _ = assertEquals(shaOfFile(peerPath("cancel-landed.bin")), shaOf(bytes))
    yield ()
  }

  test("status: live bytesVerified while running, ledger row after completion") {
    val bytes = payload(4000, 19)
    val src = localPath("status-src.bin")
    writeBytes(src, bytes)
    val tid = "status-tid-0001"
    val enteredChunk1 = IO.deferred[Unit].unsafeRunSync()
    val releaseChunk1 = IO.deferred[Unit].unsafeRunSync()
    val entered = enteredChunk1.get.unsafeToFuture()
    val scripted = new ScriptedPeer(onPutChunk =
      idx =>
        if idx == 1 then enteredChunk1.complete(Right(())).void *> releaseChunk1.get.void
        else IO.unit
    )
    val svc = mkService(scripted)
    for
      fiber <- svc
        .push(
          peer,
          List(src),
          peerPath("status-landed.bin").toString,
          FileTransferAction.XferConflictPolicy.Fail,
          directOnly = false,
          transferId = Some(tid),
          chunkSize = 1024
        )
        .start
      _ <- IO { scala.concurrent.blocking { scala.concurrent.Await.result(entered, 15.seconds) } }
      live <- svc.status(tid)
      liveJson = live.getOrElse(fail("expected live status"))
      _ = assertEquals(liveJson.hcursor.downField("state").as[String].getOrElse(""), "running")
      _ = assertEquals(liveJson.hcursor.downField("bytesVerified").as[Long].getOrElse(-1L), 1024L)
      _ = assertEquals(liveJson.hcursor.downField("legs").as[List[String]].getOrElse(Nil), List("p2p"))
      _ <- releaseChunk1.complete(Right(()))
      _ <- fiber.join
      done <- svc.status(tid)
      doneJson = done.getOrElse(fail("expected ledger status"))
      _ = assertEquals(doneJson.hcursor.downField("state").as[String].getOrElse(""), "completed")
      _ = assertEquals(
        EgressWhitelist.normalize(os.Path(doneJson.hcursor.downField("landedPath").as[String].getOrElse(""))),
        EgressWhitelist.normalize(peerPath("status-landed.bin"))
      )
    yield ()
  }

  test("status/cancel with an unknown id fail explicitly") {
    val svc = mkService(ScriptedPeer())
    val st = svc.status("no-such-tid").unsafeRunSync()
    assert(st.isLeft)
    val cc = svc.cancel("no-such-tid").unsafeRunSync()
    assert(cc.isLeft)
    assert(cc.swap.toOption.exists(_.contains("cannot be cancelled here")))
  }

  // ---------- 路由（M4）：直连档 / 允许中继 / 回退如实 ----------

  test("directOnly=true with a dead direct leg fails with ROUTE_DIRECT_ONLY_UNAVAILABLE and zero relay bytes") {
    val bytes = payload(200, 23)
    val src = localPath("do-src.bin")
    writeBytes(src, bytes)
    val scripted = ScriptedPeer(failAllP2p = true)
    val svc = mkService(scripted)
    val out = svc
      .push(
        peer,
        List(src),
        peerPath("do-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = true,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val item = parseItems(unwrap(out).noSpaces).head
    assertEquals(item.hcursor.downField("status").as[String].getOrElse(""), "failed")
    assertEquals(errCode(item), AttachContract.Codes.RouteDirectOnlyUnavailable)
    assertEquals(scripted.relayDispatches.get(), 0, "zero relay bytes: the relay leg must never be touched")
    assertEquals(scripted.pushedChunkIndexes.size(), 0, "no chunk may land when only direct is allowed and dead")
  }

  test("direct blocked, relay allowed: the transfer completes and the receipt honestly reports legs=[relay]") {
    val bytes = payload(2000, 29)
    val src = localPath("relay-src.bin")
    writeBytes(src, bytes)
    val scripted = ScriptedPeer(failAllP2p = true)
    val svc = mkService(scripted)
    val out = svc
      .push(
        peer,
        List(src),
        peerPath("relay-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val json = unwrap(out)
    val item = parseItems(json.noSpaces).head
    assertEquals(item.hcursor.downField("status").as[String].getOrElse(""), "completed")
    assertEquals(item.hcursor.downField("route").downField("legs").as[List[String]].getOrElse(Nil), List("relay"))
    assertEquals(item.hcursor.downField("route").downField("fellBack").as[Boolean].getOrElse(true), true)
    assertEquals(shaOfFile(peerPath("relay-landed.bin")), shaOf(bytes))
  }

  test("mid-transfer fallback: legs accumulate [p2p, relay] and the receipt reports the switch") {
    val bytes = payload(4000, 31)
    val src = localPath("fb-src.bin")
    writeBytes(src, bytes)
    val scripted = ScriptedPeer(p2pFailChunkIndexes = Set(1))
    val svc = mkService(scripted)
    val out = svc
      .push(
        peer,
        List(src),
        peerPath("fb-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val json = unwrap(out)
    val item = parseItems(json.noSpaces).head
    assertEquals(item.hcursor.downField("status").as[String].getOrElse(""), "completed")
    assertEquals(
      item.hcursor.downField("route").downField("legs").as[List[String]].getOrElse(Nil),
      List("p2p", "relay")
    )
    assertEquals(scripted.relayDispatches.get() > 0, true)
    assertEquals(shaOfFile(peerPath("fb-landed.bin")), shaOf(bytes))
  }

  test("directOnly=true success path: legs contain no relay entry (red line ⑤)") {
    val bytes = payload(2000, 37)
    val src = localPath("dook-src.bin")
    writeBytes(src, bytes)
    val scripted = ScriptedPeer()
    val svc = mkService(scripted)
    val out = svc
      .push(
        peer,
        List(src),
        peerPath("dook-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = true,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val item = parseItems(unwrap(out).noSpaces).head
    assertEquals(item.hcursor.downField("status").as[String].getOrElse(""), "completed")
    assertEquals(item.hcursor.downField("route").downField("legs").as[List[String]].getOrElse(Nil), List("p2p"))
    assertEquals(scripted.relayDispatches.get(), 0)
  }

  // ---------- 授权面（L1：端点各自过闸） ----------

  test("sender read gate: a source outside the local share roots is refused before any dispatch") {
    val bytes = payload(1600, 41)
    val src = outsidePath("secret-src.bin")
    writeBytes(src, bytes)
    val scripted = ScriptedPeer()
    val svc = mkService(scripted)
    val out = svc
      .push(
        peer,
        List(src),
        peerPath("sneaky.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    // 发端读闸在**任何派发之前**整批拒绝（判据先行）⇒ push 级 Left + 结构化码，零回执。
    val (code, _) = errOfRaw(out.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.XferScopeDenied)
    assertEquals(scripted.p2pDispatches.get(), 0, "the gate is judge-first: zero dispatches, zero metadata")
  }

  test("receiver write gate: a target outside the peer share roots is refused with XFER_SCOPE_DENIED") {
    val bytes = payload(1600, 43)
    val src = localPath("ok-src.bin")
    writeBytes(src, bytes)
    val scripted = ScriptedPeer()
    val svc = mkService(scripted)
    val out = svc
      .push(
        peer,
        List(src),
        outsidePath("sneaky-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val item = parseItems(unwrap(out).noSpaces).head
    assertEquals(errCode(item), AttachContract.Codes.XferScopeDenied)
    assertEquals(!os.exists(outsidePath("sneaky-landed.bin")), true, "zero bytes may land for a denied target")
    assertEquals(
      !os.list(os.Path(outsideRoot)).map(_.last).exists(_.endsWith(".part")),
      true,
      "the write gate is judge-first: no temp part either"
    )
  }

  test("receiver read gate on pull: a remote source outside the peer share roots is refused") {
    val bytes = payload(1600, 47)
    writeBytes(outsidePath("remote-secret.bin"), bytes)
    val scripted = ScriptedPeer()
    val svc = mkService(scripted)
    val out = svc
      .pull(
        peer,
        List(outsidePath("remote-secret.bin").toString),
        localPath("stolen.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val item = parseItems(unwrap(out).noSpaces).head
    assertEquals(errCode(item), AttachContract.Codes.XferScopeDenied)
    assertEquals(!os.exists(localPath("stolen.bin")), true)
  }

  // ---------- pull：端到端（自环） ----------

  test("pull happy path: lands locally with matching sha, canonical landedPath, no overwrite by default") {
    val bytes = payload(4000, 53)
    val remote = peerPath("remote-doc.bin")
    writeBytes(remote, bytes)
    val scripted = ScriptedPeer()
    val svc = mkService(scripted)
    val out = svc
      .pull(
        peer,
        List(remote.toString),
        localPath("pulled-doc.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val json = unwrap(out)
    val item = parseItems(json.noSpaces).head
    assertEquals(item.hcursor.downField("status").as[String].getOrElse(""), "completed")
    assertEquals(itemField(item, "sha256"), shaOf(bytes))
    assertEquals(
      EgressWhitelist.normalize(os.Path(itemField(item, "landedPath"))),
      EgressWhitelist.normalize(localPath("pulled-doc.bin"))
    )
    assertEquals(shaOfFile(localPath("pulled-doc.bin")), shaOf(bytes))
    assertEquals(itemField(item, "remoteSha256"), shaOf(bytes))
  }

  test("pull default no-overwrite keeps the local original; autoRename lands fresh; overwrite replaces") {
    val bytes = payload(300, 59)
    val remote = peerPath("conflict-src.bin")
    writeBytes(remote, bytes)
    val original = payload(64, 60)
    val target = localPath("conflict-dst.bin")
    writeBytes(target, original)
    val scripted = ScriptedPeer()
    val svc = mkService(scripted)

    val failOut = svc
      .pull(
        peer,
        List(remote.toString),
        target.toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val failItem = parseItems(unwrap(failOut).noSpaces).head
    assertEquals(errCode(failItem), AttachContract.Codes.FileExists)
    assertEquals(os.read.bytes(target).toSeq, original.toSeq, "default fail must not touch the local original")

    val autoOut = svc
      .pull(
        peer,
        List(remote.toString),
        target.toString,
        FileTransferAction.XferConflictPolicy.AutoRename,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val autoItem = parseItems(unwrap(autoOut).noSpaces).head
    assertEquals(autoItem.hcursor.downField("status").as[String].getOrElse(""), "completed")
    assertEquals(autoItem.hcursor.downField("renamed").as[Boolean].getOrElse(false), true)
    assertEquals(os.read.bytes(target).toSeq, original.toSeq)
    assertEquals(shaOfFile(os.Path(itemField(autoItem, "landedPath"))), shaOf(bytes))

    val overOut = svc
      .pull(
        peer,
        List(remote.toString),
        target.toString,
        FileTransferAction.XferConflictPolicy.Overwrite,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val overItem = parseItems(unwrap(overOut).noSpaces).head
    assertEquals(overItem.hcursor.downField("status").as[String].getOrElse(""), "completed")
    assertEquals(shaOfFile(target), shaOf(bytes))
  }

  test("pull batch: several remote sources land into a local directory") {
    val b1 = payload(200, 61)
    val b2 = payload(150, 62)
    writeBytes(peerPath("m1.bin"), b1)
    writeBytes(peerPath("m2.bin"), b2)
    val svc = mkService(ScriptedPeer())
    val out = svc
      .pull(
        peer,
        List(peerPath("m1.bin").toString, peerPath("m2.bin").toString),
        localPath("pulleddir").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val json = unwrap(out)
    assertEquals(json.hcursor.downField("items").as[List[Json]].getOrElse(Nil).size, 2)
    assertEquals(shaOfFile(localPath("pulleddir") / "m1.bin"), shaOf(b1))
    assertEquals(shaOfFile(localPath("pulleddir") / "m2.bin"), shaOf(b2))
  }

  test("pull directOnly with a dead direct leg fails without any relay dispatch") {
    val bytes = payload(200, 67)
    writeBytes(peerPath("do-remote.bin"), bytes)
    val scripted = ScriptedPeer(failAllP2p = true)
    val svc = mkService(scripted)
    val out = svc
      .pull(
        peer,
        List(peerPath("do-remote.bin").toString),
        localPath("do-pull.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = true,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val item = parseItems(unwrap(out).noSpaces).head
    assertEquals(errCode(item), AttachContract.Codes.RouteDirectOnlyUnavailable)
    assertEquals(scripted.relayDispatches.get(), 0)
  }

  test("pull with a legacy receiver (no scopeApplied) refuses with PEER_TOO_OLD — no silent downgrade") {
    val bytes = payload(300, 71)
    writeBytes(peerPath("old-remote.bin"), bytes)
    val scripted = ScriptedPeer(legacyReceiver = true)
    val svc = mkService(scripted)
    val out = svc
      .pull(
        peer,
        List(peerPath("old-remote.bin").toString),
        localPath("old-pull.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val item = parseItems(unwrap(out).noSpaces).head
    assertEquals(errCode(item), AttachContract.Codes.PeerTooOld)
    assertEquals(!os.exists(localPath("old-pull.bin")), true, "legacy whole-file replies must never be consumed")
  }

  test("push with a legacy receiver refuses at the probe with PEER_TOO_OLD before any byte moves") {
    val bytes = payload(300, 73)
    val src = localPath("old-push.bin")
    writeBytes(src, bytes)
    val scripted = ScriptedPeer(legacyReceiver = true)
    val svc = mkService(scripted)
    val out = svc
      .push(
        peer,
        List(src),
        peerPath("old-push-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val item = parseItems(unwrap(out).noSpaces).head
    assertEquals(errCode(item), AttachContract.Codes.PeerTooOld)
    assertEquals(scripted.pushedChunkIndexes.size(), 0, "zero bytes before the capability check")
    assertEquals(!os.exists(peerPath("old-push-landed.bin")), true)
  }

  // ---------- fix3617 C：PEER_TOO_OLD 判据精度钉（只核对，不放宽） ----------
  //
  // 现场对端 2026.11.26-beta.1 早于 xfer 批（#3425，2026-11-29）：它忽略 scope 键，
  // 回执不带 scopeApplied=xfer ⇒ 判旧是**正确行为**。这里钉判据单点的精度：
  // 恰好 `scopeApplied=="xfer"` 才算新；缺失/其他值（旧引擎 / browse 回执误投）一律
  // 判旧——fail-closed，无放宽通道。
  test("appliedXfer is true only for the exact scopeApplied=xfer marker (fix3617 C)") {
    assert(DeviceXferService.appliedXfer(Json.obj("scopeApplied" -> "xfer".asJson)), "the exact marker passes")
    assert(
      DeviceXferService.appliedXfer(Json.obj("scopeApplied" -> "xfer".asJson, "landedPath" -> "/t.bin".asJson)),
      "extra receipt fields never disable the check"
    )
    assert(!DeviceXferService.appliedXfer(Json.obj()), "a reply without the marker is judged old")
    assert(
      !DeviceXferService.appliedXfer(Json.obj("scopeApplied" -> "browse".asJson)),
      "another scope's marker is not xfer"
    )
    assert(!DeviceXferService.appliedXfer(Json.obj("scopeApplied" -> Json.Null)), "a null marker is judged old")
  }

  // ---------- 完整性（设计 §7 端到端档） ----------

  test("source mutated mid-flight: the receiver's whole-file digest check refuses and deletes the part") {
    val bytes = payload(4000, 79)
    val src = localPath("corrupt-src.bin")
    writeBytes(src, bytes)
    val gate = IO.deferred[Unit].unsafeRunSync()
    val release = IO.deferred[Unit].unsafeRunSync()
    val entered = gate.get.unsafeToFuture()
    val scripted = new ScriptedPeer(onPutChunk =
      idx =>
        if idx == 2 then gate.complete(Right(())).void *> release.get.void
        else IO.unit
    )
    val svc = mkService(scripted)
    for
      // 推送中途改源：后续块读盘读到新字节（块摘要随之匹配），但整件摘要以推送起点的
      // 摘要比对 ⇒ 接收端自算整件不符 ⇒ 拒收 + 删 part（零 commit）。
      fiber <- svc
        .push(
          peer,
          List(src),
          peerPath("corrupt-landed.bin").toString,
          FileTransferAction.XferConflictPolicy.Fail,
          directOnly = false,
          transferId = None,
          chunkSize = 1024
        )
        .start
      _ <- IO { scala.concurrent.blocking { scala.concurrent.Await.result(entered, 15.seconds) } }
      _ <- IO(os.write.over(src, payload(4000, 80)))
      _ <- release.complete(Right(()))
      result <- fiber.join.flatMap {
        case cats.effect.kernel.Outcome.Succeeded(io) => io
        case cats.effect.kernel.Outcome.Errored(e) => IO.raiseError(e)
        case cats.effect.kernel.Outcome.Canceled() =>
          IO.raiseError(new IllegalStateException("transfer fiber cancelled"))
      }
      item = parseItems(unwrap(result).noSpaces).head
      _ = assertEquals(errCode(item), AttachContract.Codes.WholeDigestMismatch)
      _ = assertEquals(!os.exists(peerPath("corrupt-landed.bin")), true, "digest mismatch must never commit")
      partsLeft = os.list(os.Path(peerRoot)).map(_.last).filter(_.endsWith(".part")).toList
      _ = assertEquals(partsLeft, Nil, "the receiver deletes its own corrupted part")
    yield ()
  }

  // ---------- 台账（后端契约档） ----------

  test("ledger: running row on start, completed row on finish; find returns the last row") {
    val bytes = payload(200, 83)
    val src = localPath("ledger-src.bin")
    writeBytes(src, bytes)
    val tid = "ledger-tid-0001"
    val scripted = ScriptedPeer()
    val svc = mkService(scripted)
    svc
      .push(
        peer,
        List(src),
        peerPath("ledger-landed.bin").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = Some(tid),
        chunkSize = 1024
      )
      .unsafeRunSync()
    val row = svc.status(tid).unsafeRunSync()
    val json = row.getOrElse(fail("expected ledger row"))
    assertEquals(json.hcursor.downField("state").as[String].getOrElse(""), "completed")
    assertEquals(json.hcursor.downField("transferId").as[String].getOrElse(""), tid)
    assertEquals(json.hcursor.downField("bytesVerified").as[Long].getOrElse(-1L), 200L)
  }

  test("batch guards: over the 9-file limit fails with ATTACH_TOO_MANY; empty list fails explicitly") {
    val svc = mkService(ScriptedPeer())
    val many = (1 to 10).toList.map(i => localPath(s"many-$i.bin"))
    val out = svc
      .push(
        peer,
        many,
        peerPath("manydir").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    val (code, _) =
      val raw = out.swap.getOrElse("no error")
      val from = raw.indexOf('{')
      val json =
        if from < 0 then io.circe.parser.parse(raw).toOption.getOrElse(Json.obj())
        else io.circe.parser.parse(raw.substring(from)).toOption.getOrElse(Json.obj())
      (json.hcursor.downField("code").as[String].getOrElse(""), "")
    assertEquals(code, AttachContract.Codes.AttachTooMany)
    val empty = svc
      .push(
        peer,
        Nil,
        peerPath("x").toString,
        FileTransferAction.XferConflictPolicy.Fail,
        directOnly = false,
        transferId = None,
        chunkSize = 1024
      )
      .unsafeRunSync()
    assert(empty.swap.getOrElse("").contains("1..9"))
  }

end DeviceXferServiceSpec
