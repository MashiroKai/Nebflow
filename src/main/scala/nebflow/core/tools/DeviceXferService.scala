package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.delegate.RemoteAttachments
import nebflow.core.xfer.{EgressWhitelist, FileTransferAction, XferDigest}
import nebflow.shared.{AttachContract, NebflowLogger, PathUtil, PeerInfo}

import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}

import scala.util.Try

/**
 * DeviceXferService —— **共享传输服务**（agent 跨设备文件传输批 #3425，2026-11-29；
 * 设计：agent-cross-device-file-transfer-design__20261129_155541 §4.2/§4.5/§4.6）。
 *
 * 引擎侧**唯一编排点**：接收工具面（[[DeviceFileTransferTool]]）的 push / pull /
 * status / cancel，把字节搬运托付给既有设备分块通道（`FileTransfer` 动作分块形态 +
 * `scope="xfer"` 键），产出**结构化回执**（有界元数据：实际路由、结果设备、落盘绝对
 * 路径、双侧 SHA-256、字节数、状态与错误码——永不含文件字节）。
 *
 * == 复用边界（本服务**零传输实现**） ==
 *
 *   - push 腿 = 派发附件腿的泛化（`RemoteAttachments` 的逐块 put + 探针收口先例），
 *     两点不同：落点由调用方指定（非派发目录）；transferId 台账 + probe 权威断点续传
 *     （附件腿每次从零起，本腿可续）。
 *   - pull 腿 = 浏览取件游标的泛化（`BrowseGetCursor` 的逐块拉 / 本侧自算摘要 / 落盘
 *     断点 / 取消=停发下一块先例），scope 从 browse 换 xfer，browse 语义不动。
 *   - 块参全部引用 [[AttachContract]] 单点；重试遵循统一传输契约的重试分类（传输层
 *     失败重试一次；接收端结构化拒绝 = 确定性判定，不重试）。
 *
 * == 授权分层（L0 ≠ L1，设计 §4.3） ==
 *
 * 传输授权不来自远程执行授权：源端读闸与目标端写闸**由端点各自执行**——发送侧读闸
 * 在本服务（`EgressWhitelist.checkXferAccess` 本端根表，判据先行：白名单外零 stat 零
 * 字节），接收侧读/写闸在对端引擎（`FileTransferAction` scope=xfer 分支）。设备可信
 * （L0 既有鉴权）不等于任意路径可传。
 *
 * == 落盘语义（设计 §4.4） ==
 *
 * temp part（`<名>.__xfer-<tid8>.part`，归属 token 内嵌名中）→ 末块整件摘要通过 →
 * commit（同目录 move）；默认不覆盖（onConflict=fail 缺省 ⇒ `FILE_EXISTS` 零写零删）；
 * 回执永远带 canonical 实名（`landedPath`——设计缺口 G2 关闭）。
 *
 * == 断点续传的诚实边界（设计 §4.6，能力不足不伪装） ==
 *
 *   - 同 transferId 进程内可取消、可续（flight 表 + 台账）；
 *   - 接收端重启可续（part 名内嵌 token，接收端按 token 判归属）；
 *   - **台账行丢失 ⇒ 新 transferId 从零起**（不伪装续传）；
 *   - 对端引擎太旧（回执无 `scopeApplied="xfer"` 判据）⇒ 显式 `PEER_TOO_OLD`，
 *     禁静默降级到 legacy 任意路径腿。
 */
class DeviceXferService(
  transport: DeviceXferService.XferTransport = DeviceXferService.Transport.viaRemoteExecutor,
  ledgerPath: os.Path = DeviceXferService.defaultLedgerPath
):
  private val logger = NebflowLogger(getClass)
  private val ledger = new DeviceXferService.XferLedger(ledgerPath)
  private[tools] val flights = new DeviceXferService.FlightRegistry

  // ============================================================
  // push（源 = 本端已授权根内的文件；目标 = 对端显式授权根内）
  // ============================================================

  /**
   * push：把本端文件逐件送到对端。`remoteTarget` 语义：单件 = **对端目标文件路径**
   * （对端绝对路径或 `project:<名>/<相对>`——由**对端**注册表解析）；多件 = **对端
   * 目标目录**。逐件独立 outcome（SendMessage 先例）；预检失败（件数 / 本端读闸）⇒
   * 整批 `Left`（结构化错误串）。
   */
  def push(
    peer: PeerInfo,
    localFiles: List[os.Path],
    remoteTarget: String,
    policy: FileTransferAction.XferConflictPolicy,
    directOnly: Boolean,
    transferId: Option[String],
    chunkSize: Int = AttachContract.ChunkSize,
    tracker: Option[DeviceXferService.BatchTracker] = None
  ): IO[Either[String, Json]] =
    DeviceXferService.checkBatch(localFiles.size, "push: paths").flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right(_) =>
        val effectiveChunk = DeviceXferService.clampChunk(chunkSize)
        // 本端读闸（判据先行：白名单外的源路径零 stat、零字节读取）。
        localFiles.traverse(p => DeviceXferService.gateLocal(p)).map(_.sequence).flatMap {
          case Left(err) => IO.pure(Left(err))
          case Right(files) =>
            val entries = files.map { p =>
              val remote =
                if files.size == 1 then remoteTarget.trim
                else RemoteAttachments.joinPeerPath(remoteTarget.trim, List(p.last))
              val tid = transferId
                .filter(_ => files.size == 1)
                .map(_.trim)
                .filter(_.nonEmpty)
                .getOrElse(DeviceXferService.newTransferId())
              DeviceXferService.Entry(p, remote, tid)
            }
            tracker.foreach(_.setEntries(entries))
            entries
              .traverse(entry =>
                pushOne(peer, entry, policy, directOnly, effectiveChunk).map { rec =>
                  tracker.foreach(_.recordDone(rec))
                  rec
                }
              )
              .map { items =>
                Right(DeviceXferService.batchReceipt("push", peer, items, directOnly))
              }
        }
    }
  end push

  private def pushOne(
    peer: PeerInfo,
    entry: DeviceXferService.Entry,
    policy: FileTransferAction.XferConflictPolicy,
    directOnly: Boolean,
    chunkSize: Int
  ): IO[DeviceXferService.ItemReceipt] =
    val flight = flights.register(entry.tid, directOnly)
    val legs = DeviceXferService.LegCollector(flight)
    val landedRef = new AtomicReference[Option[(String, Boolean)]](None)
    val remoteTemp = RemoteAttachments.joinPeerPath(
      DeviceXferService.remoteParentOf(entry.remote),
      List(FileTransferAction.xferPartName(DeviceXferService.remoteNameOf(entry.remote), entry.tid))
    )
    val onConflict = DeviceXferService.wirePolicy(policy)
    val startedAt = System.currentTimeMillis()

    def row(
      state: String,
      bytes: Long,
      sha: String,
      landed: String,
      code: Option[String]
    ): DeviceXferService.LedgerRow =
      DeviceXferService.LedgerRow(
        entry.tid,
        "push",
        peer.deviceId,
        peer.deviceName,
        entry.local.toString,
        entry.remote,
        0L,
        sha,
        chunkSize,
        state,
        startedAt,
        System.currentTimeMillis(),
        bytes,
        landed,
        legs.legs,
        code
      )

    def fail(code: String, message: String, bytes: Long): IO[DeviceXferService.ItemReceipt] =
      val rec = DeviceXferService.ItemReceipt.failed(
        "push",
        entry.local.toString,
        entry.remote,
        entry.tid,
        peer,
        bytes,
        "",
        legs.legs,
        directOnly,
        code,
        message
      )
      ledger.append(row("failed", bytes, "", "", Some(code))).as(rec)

    def cancelled(bytes: Long): IO[DeviceXferService.ItemReceipt] =
      val rec = DeviceXferService.ItemReceipt.cancelled(
        "push",
        entry.local.toString,
        entry.remote,
        entry.tid,
        peer,
        bytes,
        "",
        legs.legs,
        directOnly,
        "transfer cancelled by request — no further chunks were sent (the receiver keeps the temp part; a same-transferId push resumes)"
      )
      ledger.append(row("cancelled", bytes, "", "", Some(DeviceXferService.CodeCancelled))).as(rec)

    /** 探针期失败走与逐块循环同一收口（Left(PushStop)）——分支类型统一为 StepResult。 */
    def stopNow(code: String, message: String, bytes: Long): IO[DeviceXferService.StepResult] =
      IO.pure(Left(DeviceXferService.PushStop(code, message, bytes, cancelled = false)))

    def completed(bytes: Long, sha: String, landed: String, renamed: Boolean): IO[DeviceXferService.ItemReceipt] =
      val rec = DeviceXferService.ItemReceipt(
        "push",
        entry.local.toString,
        entry.remote,
        "completed",
        entry.tid,
        peer.deviceName,
        peer.deviceId,
        bytes,
        sha,
        sha,
        landed,
        legs.legs,
        directOnly,
        renamed,
        None
      )
      ledger.append(row("completed", bytes, sha, landed, None)).as(rec)

    // ① 源 stat + 整件摘要（本端读闸已在 gateLocal 过——判据先行）。
    IO.blocking {
      if !os.exists(entry.local) || !os.isFile(entry.local) then
        Left(s"source is not a regular file: ${entry.local.toString}")
      else AttachContract.checkFileSize(os.size(entry.local)).left.map(_.render).map(_ => os.size(entry.local))
    }.flatMap {
      case Left(err) => fail(AttachContract.Codes.InvalidArgument, err, 0L)
      case Right(size) =>
        flight.totalBytes.set(size)
        IO.blocking(XferDigest.hashFileStreaming(entry.local)).flatMap { wholeSha =>
          ledger
            .append(row("running", 0L, wholeSha, "", None))
            .flatMap { _ =>
              // ② 探针（同时是引擎能力探针：scopeApplied 判据缺失 ⇒ PEER_TOO_OLD，零字节先落）。
              transport.probe(peer, remoteTemp, directOnly).flatMap {
                case Left(err) =>
                  val (code, msg) = DeviceXferService.classifyRoute(err)
                  stopNow(code, msg, 0L)
                case Right(dispatch) =>
                  legs.add(dispatch.leg)
                  val reply = dispatch.reply.hcursor
                  val bytesOnPeer = reply.downField("bytesReceived").as[Long].getOrElse(-1L)
                  if !DeviceXferService.appliedXfer(dispatch.reply) then
                    stopNow(DeviceXferService.CodePeerTooOld, DeviceXferService.peerTooOldMessage, 0L)
                  else if bytesOnPeer < 0L then
                    stopNow(
                      DeviceXferService.CodePeerTooOld,
                      "the receiver's resume probe reply carries no bytesReceived — that build predates the xfer scope",
                      0L
                    )
                  else if bytesOnPeer > size then
                    stopNow(
                      AttachContract.Codes.InvalidArgument,
                      s"the device already holds $bytesOnPeer bytes at the temp path, more than the $size B source — " +
                        "refusing to touch bytes this transfer does not own",
                      bytesOnPeer
                    )
                  else
                    // ③ 从权威断点起逐块推。零字节源发一个零块帧（附件腿先例：空件也必须
                    // 存在才能 commit）；「temp 已含整件、只欠 commit」的发**幂等末块**触发
                    // （接收端 alreadyAtOrPastTotal 支回 ack ⇒ xfer 包装层执行 commit）。
                    val plan = AttachContract.plan(size, chunkSize)
                    val firstIdx = AttachContract.indexForOffset(math.min(bytesOnPeer, size), chunkSize)
                    val rest =
                      if plan.isEmpty then List(AttachContract.ChunkPlan(0, 0L, 0))
                      else
                        val tail = plan.drop(firstIdx)
                        if tail.isEmpty then List(plan.last) else tail
                    pushChunks(
                      peer,
                      entry,
                      remoteTemp,
                      onConflict,
                      directOnly,
                      wholeSha,
                      size,
                      chunkSize,
                      rest,
                      legs,
                      flight,
                      landedRef,
                      isLastIndex = rest.lastOption.map(_.index).getOrElse(0)
                    )
              }
            }
            .guarantee(IO(flights.unregister(entry.tid)))
            .flatMap {
              case Left(stop) =>
                if stop.cancelled then cancelled(stop.bytes) else fail(stop.code, stop.message, stop.bytes)
              case Right(done) => completed(done.bytes, wholeSha, done.landedPath, done.renamed)
            }
        }
    }
  end pushOne

  /**
   * 逐块推循环。`Left(PushStop)` = 失败/取消（结构化码 + 已确认字节如实）；
   * `Right(StepDone)` = 完成（landedPath 来自**末块 ack**——commit 由接收端执行）。
   * 末块后收口探针（三段证据先例）从**对端盘上的字节**复核 bytes + 自算前缀摘要。
   */
  private def pushChunks(
    peer: PeerInfo,
    entry: DeviceXferService.Entry,
    remoteTemp: String,
    onConflict: String,
    directOnly: Boolean,
    wholeSha: String,
    size: Long,
    chunkSize: Int,
    rest: List[AttachContract.ChunkPlan],
    legs: DeviceXferService.LegCollector,
    flight: DeviceXferService.InFlight,
    landedRef: AtomicReference[Option[(String, Boolean)]],
    isLastIndex: Int
  ): IO[DeviceXferService.StepResult] =
    rest match
      case Nil =>
        // 无块可发：零块帧/幂等末块路径已覆盖 ⇒ 此支不应到达；到达即按取消语义收口
        // （零字节推进、如实状态），不装成功。
        IO.pure(
          Left(
            DeviceXferService.PushStop(
              DeviceXferService.CodeCancelled,
              "no chunks to send for this source (plan empty after resume alignment)",
              flight.bytesVerified.get(),
              cancelled = true
            )
          )
        )
      case chunk :: tail =>
        if flight.cancelled.get then
          IO.pure(
            Left(
              DeviceXferService.PushStop(
                DeviceXferService.CodeCancelled,
                "transfer cancelled by request — no further chunks were sent",
                flight.bytesVerified.get(),
                cancelled = true
              )
            )
          )
        else
          sendChunkOnce(
            peer,
            entry,
            remoteTemp,
            onConflict,
            directOnly,
            wholeSha,
            size,
            chunkSize,
            chunk,
            legs,
            flight,
            landedRef,
            isLastIndex,
            retry = 0
          ).flatMap {
            case Left(stop) => IO.pure(Left(stop))
            case Right(ackBytes) =>
              flight.bytesVerified.set(ackBytes)
              if tail.isEmpty then
                // 收口：对端盘上的字节数 + 对端自算的整件前缀摘要（offset 到底 = 整件摘要）。
                // 探针目标 = **落盘实名**（末块 ack 已回 landedPath ⇒ 接收端已把 part commit
                // 走——part 路径此刻不存在，探 temp 必报 0 字节）；无 landedPath（旧引擎）时
                // 回落 temp（该情形后续 landedPath 判据会如实报 PEER_TOO_OLD）。
                val probePath = landedRef.get().map(_._1).getOrElse(remoteTemp)
                transport.probe(peer, probePath, directOnly).map {
                  case Left(err) =>
                    val (code, msg) = DeviceXferService.classifyRoute(err)
                    Left(DeviceXferService.PushStop(code, msg, flight.bytesVerified.get(), cancelled = false))
                  case Right(dispatch) =>
                    legs.add(dispatch.leg)
                    val hc = dispatch.reply.hcursor
                    val bytesOnPeer = hc.downField("bytesReceived").as[Long].getOrElse(-1L)
                    val prefixSha = hc.downField("prefixSha256").as[String].getOrElse("")
                    if !DeviceXferService.appliedXfer(dispatch.reply) then
                      Left(
                        DeviceXferService.PushStop(
                          DeviceXferService.CodePeerTooOld,
                          DeviceXferService.peerTooOldMessage,
                          flight.bytesVerified.get(),
                          cancelled = false
                        )
                      )
                    else if bytesOnPeer != size then
                      Left(
                        DeviceXferService.PushStop(
                          "TRANSFER_INTERRUPTED",
                          s"the device holds $bytesOnPeer bytes but $size B were sent (receiver-computed prefix sha256 $prefixSha)",
                          math.max(0L, bytesOnPeer),
                          cancelled = false
                        )
                      )
                    else if prefixSha != wholeSha then
                      Left(
                        DeviceXferService.PushStop(
                          AttachContract.Codes.WholeDigestMismatch,
                          s"the device re-computed sha256 $prefixSha over its own bytes, which differs from the source's $wholeSha",
                          bytesOnPeer,
                          cancelled = false
                        )
                      )
                    else
                      landedRef.get() match
                        case Some((landed, renamed)) =>
                          Right(DeviceXferService.StepDone(bytesOnPeer, landed, renamed))
                        case None =>
                          // 末块 ack 缺 landedPath = 旧引擎 / 协议不完整——禁假装落名。
                          Left(
                            DeviceXferService.PushStop(
                              DeviceXferService.CodePeerTooOld,
                              "the receiver completed the transfer but no commit receipt (landedPath) was reported",
                              bytesOnPeer,
                              cancelled = false
                            )
                          )
                    end if
                }
              else
                pushChunks(
                  peer,
                  entry,
                  remoteTemp,
                  onConflict,
                  directOnly,
                  wholeSha,
                  size,
                  chunkSize,
                  tail,
                  legs,
                  flight,
                  landedRef,
                  isLastIndex
                )
          }
    end match
  end pushChunks

  /** 单块发送（传输层失败重试一次；接收端结构化拒绝 = 确定性，不重试）。 */
  private def sendChunkOnce(
    peer: PeerInfo,
    entry: DeviceXferService.Entry,
    remoteTemp: String,
    onConflict: String,
    directOnly: Boolean,
    wholeSha: String,
    size: Long,
    chunkSize: Int,
    chunk: AttachContract.ChunkPlan,
    legs: DeviceXferService.LegCollector,
    flight: DeviceXferService.InFlight,
    landedRef: AtomicReference[Option[(String, Boolean)]],
    isLastIndex: Int,
    retry: Int
  ): IO[DeviceXferService.ChunkResult] =
    IO.blocking {
      val payload = DeviceXferService.readRange(entry.local.toString, chunk.offset, chunk.bytes)
      payload -> XferDigest.sha256Hex(payload)
    }.attempt
      .flatMap {
        case Left(e) =>
          IO.pure(
            Left(
              DeviceXferService.PushStop(
                "TRANSFER_INTERRUPTED",
                s"cannot read the source on this machine (${e.getClass.getSimpleName}: ${Option(e.getMessage).getOrElse("")})",
                flight.bytesVerified.get(),
                cancelled = false
              )
            )
          )
        case Right((payload, chunkSha)) =>
          val b64 = Base64.getEncoder.encodeToString(payload)
          val isLast = chunk.index == isLastIndex
          transport
            .putChunk(
              peer,
              remoteTemp,
              b64,
              chunk.index,
              size,
              chunkSize,
              chunkSha,
              wholeSha,
              entry.tid,
              onConflict,
              directOnly
            )
            .flatMap {
              case Left(err) =>
                DeviceXferService.receiverError(err) match
                  case Some((code, msg)) =>
                    // 确定性拒绝（FILE_EXISTS / XFER_SCOPE_DENIED / 摘要不符…）——重试只会
                    // 拿到次生错误盖掉真原因（附件腿批的既定判读）。
                    IO.pure(Left(DeviceXferService.PushStop(code, msg, flight.bytesVerified.get(), cancelled = false)))
                  case None =>
                    if retry == 0 then
                      logger.warn(
                        s"[xfer] chunk ${chunk.index} of ${entry.local.last} failed on ${peer.deviceName} " +
                          s"(${err.take(160)}) — retrying once"
                      )
                      sendChunkOnce(
                        peer,
                        entry,
                        remoteTemp,
                        onConflict,
                        directOnly,
                        wholeSha,
                        size,
                        chunkSize,
                        chunk,
                        legs,
                        flight,
                        landedRef,
                        isLastIndex,
                        retry = 1
                      )
                    else
                      val (code, msg) = DeviceXferService.classifyRoute(err)
                      IO.pure(
                        Left(DeviceXferService.PushStop(code, msg, flight.bytesVerified.get(), cancelled = false))
                      )
              case Right(dispatch) =>
                legs.add(dispatch.leg)
                val hc = dispatch.reply.hcursor
                if !DeviceXferService.appliedXfer(dispatch.reply) then
                  IO.pure(
                    Left(
                      DeviceXferService.PushStop(
                        DeviceXferService.CodePeerTooOld,
                        DeviceXferService.peerTooOldMessage,
                        flight.bytesVerified.get(),
                        cancelled = false
                      )
                    )
                  )
                else
                  val ackChunkSha = hc.downField("chunkSha256").as[String].getOrElse("")
                  val bytesReceived = hc.downField("bytesReceived").as[Long].getOrElse(-1L)
                  val expectedMin = chunk.offset + chunk.bytes
                  val whole = hc.downField("wholeSha256").as[String].toOption.map(_.trim).filter(_.nonEmpty)
                  val landed = hc.downField("landedPath").as[String].toOption.map(_.trim).filter(_.nonEmpty)
                  val renamed = hc.downField("renamed").as[Boolean].getOrElse(false)
                  val result: DeviceXferService.ChunkResult =
                    if ackChunkSha.isEmpty then
                      Left(
                        DeviceXferService.PushStop(
                          DeviceXferService.CodePeerTooOld,
                          "the receiver acknowledged a chunk without its self-computed chunkSha256",
                          flight.bytesVerified.get(),
                          cancelled = false
                        )
                      )
                    else if ackChunkSha != chunkSha then
                      Left(
                        DeviceXferService.PushStop(
                          AttachContract.Codes.ChunkDigestMismatch,
                          s"chunk ${chunk.index} digest mismatch: this machine computed $chunkSha, the device computed $ackChunkSha",
                          flight.bytesVerified.get(),
                          cancelled = false
                        )
                      )
                    else if bytesReceived < expectedMin then
                      Left(
                        DeviceXferService.PushStop(
                          "TRANSFER_INTERRUPTED",
                          s"chunk ${chunk.index} was acknowledged but the device reports only $bytesReceived of $expectedMin bytes",
                          math.max(0L, bytesReceived),
                          cancelled = false
                        )
                      )
                    else if isLast && whole.isEmpty then
                      Left(
                        DeviceXferService.PushStop(
                          DeviceXferService.CodePeerTooOld,
                          "the receiver did not return the whole-file sha256 on the final chunk",
                          bytesReceived,
                          cancelled = false
                        )
                      )
                    else if isLast && whole.get != wholeSha then
                      Left(
                        DeviceXferService.PushStop(
                          AttachContract.Codes.WholeDigestMismatch,
                          s"whole-file digest mismatch: source is $wholeSha, the device computed ${whole.get} over the bytes it assembled",
                          bytesReceived,
                          cancelled = false
                        )
                      )
                    else if isLast && landed.isEmpty then
                      Left(
                        DeviceXferService.PushStop(
                          DeviceXferService.CodePeerTooOld,
                          "the receiver completed the transfer but its final ack carries no landedPath — that build " +
                            "predates the xfer scope commit receipt",
                          bytesReceived,
                          cancelled = false
                        )
                      )
                    else
                      if isLast then landedRef.set(Some((landed.get, renamed)))
                      Right(bytesReceived)
                  IO.pure(result)
            }
      }
  end sendChunkOnce

  // ============================================================
  // pull（源 = 对端已授权根内的文件；目标 = 本端显式授权根内）
  // ============================================================

  /**
   * pull：把对端文件逐件拉到本端。`localTarget` 语义：单件 = **本端目标文件路径**
   * （本端绝对路径或 `project:<名>/<相对>`——由**本端**注册表解析）；多件 = **本端
   * 目标目录**。本端写闸 + temp 落盘 + 整件摘要通过后 commit（默认不覆盖）——与 push
   * 的接收端同一纪律。
   */
  def pull(
    peer: PeerInfo,
    remoteSources: List[String],
    localTarget: String,
    policy: FileTransferAction.XferConflictPolicy,
    directOnly: Boolean,
    transferId: Option[String],
    chunkSize: Int = AttachContract.ChunkSize,
    tracker: Option[DeviceXferService.BatchTracker] = None
  ): IO[Either[String, Json]] =
    DeviceXferService.checkBatch(remoteSources.size, "pull: remotePaths").flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right(_) =>
        val effectiveChunk = DeviceXferService.clampChunk(chunkSize)
        val sources = remoteSources.map(_.trim).filter(_.nonEmpty)
        if sources.size != remoteSources.size then IO.pure(Left("pull: remotePaths contains an empty entry"))
        else
          // 本端落点解析（project: 由本端注册表解析）+ 本端写闸（判据先行）。
          val resolved: IO[Either[String, List[(String, os.Path)]]] =
            sources
              .traverse { src =>
                val name = DeviceXferService.remoteNameOf(src)
                val localFile =
                  if sources.size == 1 then localTarget.trim
                  else RemoteAttachments.joinPeerPath(localTarget.trim, List(name))
                EgressWhitelist.resolveProjectAddress(localFile).map {
                  case Left(reason) => Left(reason)
                  case Right(None) => Right((src, os.Path(PathUtil.expandTilde(localFile), PathUtil.dataRoot)))
                  case Right(Some(p)) => Right((src, p))
                }
              }
              .map(_.sequence)
          resolved.flatMap {
            case Left(reason) =>
              IO.pure(
                Left(
                  AttachContract
                    .AttachError(AttachContract.Codes.InvalidArgument, reason, phase = "address")
                    .toJson
                    .noSpaces
                )
              )
            case Right(pairs) =>
              val locals = pairs.map(_._2)
              locals.traverse(p => DeviceXferService.gateLocal(p)).map(_.sequence).flatMap {
                case Left(err) => IO.pure(Left(err))
                case Right(_) =>
                  val entries = sources.zip(locals).map { case (src, lp) =>
                    val tid = transferId
                      .filter(_ => sources.size == 1)
                      .map(_.trim)
                      .filter(_.nonEmpty)
                      .getOrElse(DeviceXferService.newTransferId())
                    DeviceXferService.Entry(lp, src, tid)
                  }
                  tracker.foreach(_.setEntries(entries))
                  entries
                    .traverse(entry =>
                      pullOne(peer, entry, policy, directOnly, effectiveChunk).map { rec =>
                        tracker.foreach(_.recordDone(rec))
                        rec
                      }
                    )
                    .map { items =>
                      Right(DeviceXferService.batchReceipt("pull", peer, items, directOnly))
                    }
              }
          }
    }
  end pull

  private def pullOne(
    peer: PeerInfo,
    entry: DeviceXferService.Entry,
    policy: FileTransferAction.XferConflictPolicy,
    directOnly: Boolean,
    chunkSize: Int
  ): IO[DeviceXferService.ItemReceipt] =
    val flight = flights.register(entry.tid, directOnly)
    val legs = DeviceXferService.LegCollector(flight)
    val temp = entry.local / os.up / FileTransferAction.xferPartName(entry.local.last, entry.tid)
    val startedAt = System.currentTimeMillis()

    def row(
      state: String,
      total: Long,
      bytes: Long,
      sha: String,
      landed: String,
      code: Option[String]
    ): DeviceXferService.LedgerRow =
      DeviceXferService.LedgerRow(
        entry.tid,
        "pull",
        peer.deviceId,
        peer.deviceName,
        entry.remote,
        entry.local.toString,
        total,
        sha,
        chunkSize,
        state,
        startedAt,
        System.currentTimeMillis(),
        bytes,
        landed,
        legs.legs,
        code
      )

    def fail(code: String, message: String, bytes: Long, sha: String): IO[DeviceXferService.ItemReceipt] =
      val guidance =
        if code == AttachContract.Codes.OffsetOutOfRange && bytes > 0L then
          " (the local temp part from a previous attempt already holds bytes — retry with a fresh transferId to start over)"
        else ""
      val rec = DeviceXferService.ItemReceipt.failed(
        "pull",
        entry.remote,
        entry.local.toString,
        entry.tid,
        peer,
        bytes,
        sha,
        legs.legs,
        directOnly,
        code,
        message + guidance
      )
      ledger.append(row("failed", 0L, bytes, sha, "", Some(code))).as(rec)

    IO.blocking {
      if os.exists(entry.local) && os.isDir(entry.local) then
        Left(s"local target is a directory: ${entry.local.toString}")
      else Right(if os.exists(temp) && os.isFile(temp) then os.size(temp) else 0L)
    }.flatMap {
      case Left(err) => fail(AttachContract.Codes.InvalidArgument, err, 0L, "")
      case Right(existingBytes) =>
        flight.bytesVerified.set(existingBytes)
        ledger
          .append(row("running", 0L, existingBytes, "", "", None))
          .flatMap { _ =>
            // 首块（wantWholeSha256 付清整件元数据与对端整件摘要——browse 取件腿同键同语义）。
            transport
              .getChunk(
                peer,
                entry.remote,
                AttachContract.indexForOffset(existingBytes, chunkSize),
                chunkSize,
                wantWholeSha256 = true,
                directOnly
              )
              .flatMap {
                case Left(err) =>
                  val (code, msg) = DeviceXferService.classifyRoute(err)
                  fail(code, msg, existingBytes, "").map(Left(_))
                case Right(dispatch) =>
                  legs.add(dispatch.leg)
                  if !DeviceXferService.appliedXfer(dispatch.reply) then
                    fail(DeviceXferService.CodePeerTooOld, DeviceXferService.peerTooOldMessage, existingBytes, "").map(
                      Left(_)
                    )
                  else
                    BrowseGetCursor.parseReply(dispatch.reply) match
                      case Left(msg) =>
                        fail(
                          DeviceXferService.CodePeerTooOld,
                          s"first chunk reply not parseable: $msg",
                          existingBytes,
                          ""
                        ).map(Left(_))
                      case Right(first) =>
                        if !first.chunked then
                          // legacy 整件回应 = 旧接收端（scope 键被忽略才可能走到）——禁静默
                          // 消费任意路径腿的回应（统一传输契约：能力不足不伪装）。
                          fail(DeviceXferService.CodePeerTooOld, DeviceXferService.peerTooOldMessage, existingBytes, "")
                            .map(Left(_))
                        else if first.totalBytes > AttachContract.MaxFileBytes then
                          fail(
                            AttachContract.Codes.AttachTooLarge,
                            s"source file is ${first.totalBytes} bytes, beyond the ${AttachContract.MaxFileBytes} single-transfer limit",
                            existingBytes,
                            ""
                          ).map(Left(_))
                        else if first.wholeSha256.getOrElse("").isEmpty then
                          fail(
                            DeviceXferService.CodePeerTooOld,
                            "the receiver did not return the whole-file sha256 (wantWholeSha256)",
                            existingBytes,
                            ""
                          ).map(Left(_))
                        else
                          flight.totalBytes.set(first.totalBytes)
                          val cursor = new BrowseGetCursor(temp, first.totalBytes, chunkSize)
                          IO.blocking(cursor.restore()).flatMap { _ =>
                            pullChunks(
                              peer,
                              entry,
                              chunkSize,
                              cursor,
                              legs,
                              flight,
                              first,
                              first.wholeSha256.getOrElse("")
                            )
                          }
              }
          }
          .guarantee(IO(flights.unregister(entry.tid)))
          .flatMap {
            case Left(rec) => IO.pure(rec)
            case Right(done) =>
              // 整件收口：本端流式自算 vs 对端声明；不符 ⇒ 删本端 temp（BrowseGetCursor
              // verifyWhole 同纪律：不符删落盘件）+ 显式失败。
              IO.blocking(done.cursor.verifyWhole()).flatMap {
                case Left(err) =>
                  val code =
                    if err.startsWith("WHOLE_DIGEST_MISMATCH") then AttachContract.Codes.WholeDigestMismatch
                    else AttachContract.Codes.InvalidArgument
                  val rec = DeviceXferService.ItemReceipt.failed(
                    "pull",
                    entry.remote,
                    entry.local.toString,
                    entry.tid,
                    peer,
                    done.bytes,
                    "",
                    legs.legs,
                    directOnly,
                    code,
                    err
                  )
                  ledger.append(row("failed", done.total, done.bytes, "", "", Some(code))).as(rec)
                case Right(sha) =>
                  // 本端 commit（冲突三策略；与接收端 push 的 commit 同纪律同策略表）。
                  IO.blocking(DeviceXferService.commitLocal(temp, entry.local, policy)).flatMap {
                    case Left((code, msg)) =>
                      val rec = DeviceXferService.ItemReceipt.failed(
                        "pull",
                        entry.remote,
                        entry.local.toString,
                        entry.tid,
                        peer,
                        done.bytes,
                        sha,
                        legs.legs,
                        directOnly,
                        code,
                        msg
                      )
                      ledger.append(row("failed", done.total, done.bytes, sha, "", Some(code))).as(rec)
                    case Right((landed, renamed)) =>
                      val landedCanonical = EgressWhitelist.normalize(landed).toString
                      val rec = DeviceXferService.ItemReceipt(
                        "pull",
                        entry.remote,
                        landedCanonical,
                        "completed",
                        entry.tid,
                        peer.deviceName,
                        peer.deviceId,
                        done.bytes,
                        sha,
                        done.declaredWhole,
                        landedCanonical,
                        legs.legs,
                        directOnly,
                        renamed,
                        None
                      )
                      ledger
                        .append(row("completed", done.total, done.bytes, sha, landedCanonical, None))
                        .as(rec)
                  }
              }
          }
    }
  end pullOne

  /** 逐块拉循环（取消旗标块间粒度；进度权威 = 本端落盘长度）。取消 = 保留 temp、字节如实。 */
  private def pullChunks(
    peer: PeerInfo,
    entry: DeviceXferService.Entry,
    chunkSize: Int,
    cursor: BrowseGetCursor,
    legs: DeviceXferService.LegCollector,
    flight: DeviceXferService.InFlight,
    first: BrowseGetCursor.ChunkReply,
    declaredWhole: String
  ): IO[Either[DeviceXferService.ItemReceipt, DeviceXferService.PullDone]] =
    def failNow(code: String, message: String): IO[Either[DeviceXferService.ItemReceipt, DeviceXferService.PullDone]] =
      val rec = DeviceXferService.ItemReceipt.failed(
        "pull",
        entry.remote,
        entry.local.toString,
        entry.tid,
        peer,
        cursor.bytesReceived,
        "",
        legs.legs,
        flight.directOnly,
        code,
        message
      )
      ledger
        .append(
          DeviceXferService
            .LedgerRow(
              entry.tid,
              "pull",
              peer.deviceId,
              peer.deviceName,
              entry.remote,
              entry.local.toString,
              cursor.totalBytes,
              "",
              chunkSize,
              "failed",
              flight.startedAt,
              System.currentTimeMillis(),
              cursor.bytesReceived,
              "",
              legs.legs,
              Some(code)
            )
        )
        .as(Left(rec))

    def step(): IO[Either[DeviceXferService.ItemReceipt, DeviceXferService.PullDone]] =
      if cursor.bytesReceived >= cursor.totalBytes then
        IO.pure(Right(DeviceXferService.PullDone(cursor, cursor.bytesReceived, cursor.totalBytes, declaredWhole)))
      else if flight.cancelled.get then
        // 取消 = 停发下一块请求；已收口字节如实写进取消回执，temp 保留（可续）。
        val rec = DeviceXferService.ItemReceipt.cancelled(
          "pull",
          entry.remote,
          entry.local.toString,
          entry.tid,
          peer,
          cursor.bytesReceived,
          "",
          legs.legs,
          flight.directOnly,
          "transfer cancelled by request — no further chunks were fetched (the local temp part is kept; a same-transferId pull resumes)"
        )
        ledger
          .append(
            DeviceXferService
              .LedgerRow(
                entry.tid,
                "pull",
                peer.deviceId,
                peer.deviceName,
                entry.remote,
                entry.local.toString,
                cursor.totalBytes,
                "",
                chunkSize,
                "cancelled",
                flight.startedAt,
                System.currentTimeMillis(),
                cursor.bytesReceived,
                "",
                legs.legs,
                Some(DeviceXferService.CodeCancelled)
              )
          )
          .as(Left(rec))
      else
        transport
          .getChunk(peer, entry.remote, cursor.expectedIndex, chunkSize, wantWholeSha256 = false, flight.directOnly)
          .flatMap {
            case Left(err) =>
              val (code, msg) = DeviceXferService.classifyRoute(err)
              failNow(code, msg)
            case Right(dispatch) =>
              legs.add(dispatch.leg)
              if !DeviceXferService.appliedXfer(dispatch.reply) then
                failNow(DeviceXferService.CodePeerTooOld, DeviceXferService.peerTooOldMessage)
              else
                BrowseGetCursor.parseReply(dispatch.reply) match
                  case Left(msg) => failNow("TRANSFER_INTERRUPTED", s"chunk reply not parseable: $msg")
                  case Right(reply) =>
                    if !reply.chunked then
                      failNow(DeviceXferService.CodePeerTooOld, DeviceXferService.peerTooOldMessage)
                    else
                      IO.blocking {
                        val payload = Base64.getDecoder.decode(reply.contentB64)
                        cursor.applyChunk(reply.chunkIndex, payload, reply.chunkSha256)
                      }.flatMap {
                        case Left(err) =>
                          // 块摘要不符 = 零写盘（applyChunk 先校验后落盘）；码从消息头解析。
                          val code =
                            if err.startsWith("CHUNK_DIGEST_MISMATCH") then AttachContract.Codes.ChunkDigestMismatch
                            else AttachContract.Codes.OffsetOutOfRange
                          failNow(code, err)
                        case Right(_) =>
                          flight.bytesVerified.set(cursor.bytesReceived)
                          step()
                      }
          }

    // 会话首块先应用（可能带续传对齐尾块——cursor.restore 已按落盘长度对齐）。
    IO.blocking {
      val payload = Base64.getDecoder.decode(first.contentB64)
      cursor.applyChunk(first.chunkIndex, payload, first.chunkSha256)
    }.flatMap {
      case Left(err) =>
        val code =
          if err.startsWith("CHUNK_DIGEST_MISMATCH") then AttachContract.Codes.ChunkDigestMismatch
          else AttachContract.Codes.OffsetOutOfRange
        failNow(code, err)
      case Right(_) =>
        flight.bytesVerified.set(cursor.bytesReceived)
        step()
    }
  end pullChunks

  // ============================================================
  // status / cancel（G5：进度/取消/状态的结构化 agent 面）
  // ============================================================

  /** 进度权威 = 落盘实际长度（push=接收端 ack、pull=本端落盘），禁本地假进度。 */
  def status(transferId: String): IO[Either[String, Json]] =
    val tid = Option(transferId).map(_.trim).filter(_.nonEmpty).getOrElse("")
    if tid.isEmpty then IO.pure(Left("status: transferId is required"))
    else
      flights.get(tid) match
        case Some(f) =>
          IO.pure(
            Right(
              Json.obj(
                "transferId" -> tid.asJson,
                "state" -> (if f.cancelled.get then "cancelling" else "running").asJson,
                "bytesVerified" -> f.bytesVerified.get().asJson,
                "totalBytes" -> f.totalBytes.get().asJson,
                "legs" -> f.legs.asJson,
                "startedAt" -> f.startedAt.asJson
              )
            )
          )
        case None =>
          ledger.find(tid).map {
            case Some(row) => Right(row.toJson)
            case None => Left(s"status: no transfer with id '$tid' in the ledger of this data root")
          }
  end status

  /**
   * cancel：push=停止发下一块（块间粒度）；pull=停发下一块请求（块间粒度，≤一块在途）。
   * 已收口字节如实写进取消回执。本进程无在途流 ⇒ 显式说明（上一进程的台账行不能在本
   * 进程取消——不伪装）。
   */
  def cancel(transferId: String): IO[Either[String, Json]] =
    val tid = Option(transferId).map(_.trim).filter(_.nonEmpty).getOrElse("")
    if tid.isEmpty then IO.pure(Left("cancel: transferId is required"))
    else
      flights.get(tid) match
        case Some(f) =>
          f.cancelled.set(true)
          IO.pure(
            Right(
              Json.obj(
                "transferId" -> tid.asJson,
                "cancelRequested" -> true.asJson,
                "bytesVerified" -> f.bytesVerified.get().asJson,
                "note" -> "cancellation takes effect between chunks; the transfer's own receipt reports the final state".asJson
              )
            )
          )
        case None =>
          IO.pure(
            Left(
              s"cancel: no in-flight transfer with id '$tid' in this process — a ledger row from a previous run " +
                "cannot be cancelled here (its transfer loop died with that process)"
            )
          )
  end cancel

end DeviceXferService

// ============================================================================
// 伴生对象：传输缝 / 回执与台账形态 / 纯函数判据（spec 直测面）
// ============================================================================

object DeviceXferService:

  private val logger = NebflowLogger.forName("nebflow.core.tools.DeviceXferService")

  /** 批量上限（作者给定数：单次 ≤9 件；SendMessage/附件腿同源）。 */
  val MaxBatch: Int = 9

  /** 服务级错误码（不进 AttachContract.Codes 的：服务编排面自有语义）。 */
  val CodePeerTooOld: String = AttachContract.Codes.PeerTooOld
  val CodeCancelled: String = "TRANSFER_CANCELLED"

  /** xfer 台账（发送端持久化：跨进程 status / 断点续传依据）。 */
  def defaultLedgerPath: os.Path = PathUtil.dataRoot / "xfer" / "ledger.jsonl"

  /** 新 transferId（UUID v4——幂等键批同源判据）。 */
  def newTransferId(): String = java.util.UUID.randomUUID().toString

  // ============================================================
  // 传输缝（唯一入口；生产 = RemoteExecutor，测试 = 环回桩）
  // ============================================================

  /**
   * 三个动作的**唯一**传输缝（腿事实随回执上浮——回执 route.legs 的来源）：
   *   - [[probe]]：续传/收口探针（scope=xfer；对端回 bytesReceived + 自算 prefixSha256）；
   *   - [[putChunk]]：推一块（scope=xfer；transferId/onConflict 键随帧）；
   *   - [[getChunk]]：取一块（scope=xfer；wantWholeSha256 会话首请求付清）。
   * `directOnly` = 显式禁 relay 腿（直连不通即失败，零 relay 字节）。
   */
  trait XferTransport:
    def probe(peer: PeerInfo, path: String, directOnly: Boolean): IO[Either[String, RemoteExecutor.XferDispatch]]

    def putChunk(
      peer: PeerInfo,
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
    ): IO[Either[String, RemoteExecutor.XferDispatch]]

    def getChunk(
      peer: PeerInfo,
      path: String,
      chunkIndex: Int,
      chunkSize: Int,
      wantWholeSha256: Boolean,
      directOnly: Boolean
    ): IO[Either[String, RemoteExecutor.XferDispatch]]

  object Transport:

    /** 生产腿：经 [[RemoteExecutor]] 的 xfer 派发三件（P2P 优先 → relay 回落 / directOnly）。 */
    val viaRemoteExecutor: XferTransport = new XferTransport:
      private def withExecutor[A](f: RemoteExecutor => IO[Either[String, A]]): IO[Either[String, A]] =
        RemoteExecutor.current match
          case Some(exec) => f(exec)
          case None =>
            IO.pure(
              Left(
                "the remote executor is not initialized on this host (NebLink off) — no device channel to transfer through"
              )
            )

      def probe(peer: PeerInfo, path: String, directOnly: Boolean): IO[Either[String, RemoteExecutor.XferDispatch]] =
        withExecutor(_.xferProbe(peer, path, directOnly))

      def putChunk(
        peer: PeerInfo,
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
        withExecutor(
          _.xferPutChunk(
            peer,
            path,
            contentB64,
            chunkIndex,
            totalBytes,
            chunkSize,
            chunkSha256,
            wholeSha256,
            transferId,
            onConflict,
            directOnly
          )
        )

      def getChunk(
        peer: PeerInfo,
        path: String,
        chunkIndex: Int,
        chunkSize: Int,
        wantWholeSha256: Boolean,
        directOnly: Boolean
      ): IO[Either[String, RemoteExecutor.XferDispatch]] =
        withExecutor(_.xferGetChunk(peer, path, chunkIndex, chunkSize, wantWholeSha256, directOnly))

    end viaRemoteExecutor
  end Transport

  // ============================================================
  // 回执与中间形态
  // ============================================================

  /** 一次逻辑传输的单件参数（本端路径 / 对端路径 / transferId）。 */
  final case class Entry(local: os.Path, remote: String, tid: String)

  /** 单件错误（机器可解析码 + 人可读信息；回执元数据，永不含字节）。 */
  final case class ItemError(code: String, message: String)

  /**
   * 单件结构化回执（设计 §4.1：体积有界、如实、不含文件字节）。
   * `landedPath` = **落盘端 canonical 实名**（G2 关闭点）；`sha256` = 双侧比对一致的
   * 整件摘要；`remoteSha256` = 对端自算值（push=接收端 / pull=源端声明）。
   */
  final case class ItemReceipt(
    op: String,
    sourcePath: String,
    remotePath: String,
    status: String,
    transferId: String,
    deviceName: String,
    deviceId: String,
    bytes: Long,
    sha256: String,
    remoteSha256: String,
    landedPath: String,
    legs: List[String],
    directOnly: Boolean,
    renamed: Boolean,
    error: Option[ItemError]
  ):

    def toJson: Json =
      Json
        .obj(
          "op" -> op.asJson,
          "path" -> sourcePath.asJson,
          "remotePath" -> remotePath.asJson,
          "status" -> status.asJson,
          "transferId" -> transferId.asJson,
          "device" -> deviceName.asJson,
          "deviceId" -> deviceId.asJson,
          "bytes" -> bytes.asJson,
          "sha256" -> sha256.asJson,
          "remoteSha256" -> (if remoteSha256.isEmpty then Json.Null else remoteSha256.asJson),
          "landedPath" -> (if landedPath.isEmpty then Json.Null else landedPath.asJson),
          "renamed" -> renamed.asJson,
          "route" -> Json.obj(
            "legs" -> legs.asJson,
            "directOnly" -> directOnly.asJson,
            // fellBack = relay 腿被用到（与批级 route 同判——「直连没能承载」的事实）。
            "fellBack" -> legs.contains("relay").asJson
          )
        )
        .deepMerge(
          error match
            case Some(e) => Json.obj("error" -> Json.obj("code" -> e.code.asJson, "message" -> e.message.asJson))
            case None => Json.obj()
        )
  end ItemReceipt

  object ItemReceipt:

    def failed(
      op: String,
      sourcePath: String,
      remotePath: String,
      tid: String,
      peer: PeerInfo,
      bytes: Long,
      sha256: String,
      legs: List[String],
      directOnly: Boolean,
      code: String,
      message: String
    ): ItemReceipt =
      ItemReceipt(
        op,
        sourcePath,
        remotePath,
        "failed",
        tid,
        peer.deviceName,
        peer.deviceId,
        bytes,
        sha256,
        "",
        "",
        legs,
        directOnly,
        renamed = false,
        error = Some(ItemError(code, message))
      )

    def cancelled(
      op: String,
      sourcePath: String,
      remotePath: String,
      tid: String,
      peer: PeerInfo,
      bytes: Long,
      sha256: String,
      legs: List[String],
      directOnly: Boolean,
      message: String
    ): ItemReceipt =
      ItemReceipt(
        op,
        sourcePath,
        remotePath,
        "cancelled",
        tid,
        peer.deviceName,
        peer.deviceId,
        bytes,
        sha256,
        "",
        "",
        legs,
        directOnly,
        renamed = false,
        error = Some(ItemError(CodeCancelled, message))
      )
  end ItemReceipt

  /** push 逐块循环的三态载体（失败/取消/完成）。 */
  final case class PushStop(code: String, message: String, bytes: Long, cancelled: Boolean)
  final case class StepDone(bytes: Long, landedPath: String, renamed: Boolean)

  /** push 逐块循环对外形态；单块发送的内部形态（完成 = 接收端权威字节读数）。 */
  type StepResult = Either[PushStop, StepDone]
  type ChunkResult = Either[PushStop, Long]

  /** pull 循环的完成载体（cursor 随行——verifyWhole 与 totalBytes 都在它身上）。 */
  final case class PullDone(cursor: BrowseGetCursor, bytes: Long, total: Long, declaredWhole: String)

  /** 批量回执（逐件独立 outcome；route 汇总 = 各件腿序列的去重并集）。 */
  def batchReceipt(op: String, peer: PeerInfo, items: List[ItemReceipt], directOnly: Boolean): Json =
    val allLegs = items.flatMap(_.legs).distinct
    Json.obj(
      "op" -> op.asJson,
      "device" -> peer.deviceName.asJson,
      "deviceId" -> peer.deviceId.asJson,
      "directOnly" -> directOnly.asJson,
      "route" -> Json.obj(
        "legs" -> allLegs.asJson,
        "directOnly" -> directOnly.asJson,
        // fellBack = relay 腿被用到（纯 relay 与中途回落都算——「直连没能承载」的事实）。
        "fellBack" -> allLegs.contains("relay").asJson
      ),
      "items" -> items.map(_.toJson).asJson,
      "summary" -> Json.obj(
        "total" -> items.size.asJson,
        "completed" -> items.count(_.status == "completed").asJson,
        "failed" -> items.count(_.status == "failed").asJson,
        "cancelled" -> items.count(_.status == "cancelled").asJson
      )
    )

  // ============================================================
  // 在途流登记（status/cancel 的进程内权威）
  // ============================================================

  final class InFlight(val startedAt: Long, val directOnly: Boolean):
    val cancelled = new AtomicBoolean(false)
    val bytesVerified = new AtomicLong(0L)
    val totalBytes = new AtomicLong(0L)
    private val legsRef = new AtomicReference[List[String]](Nil)

    /** 实际用过的腿序列（首次出现的顺序；directOnly=true 时恒不出现 "relay"）。 */
    def noteLeg(leg: String): Unit =
      legsRef.updateAndGet(l => if l.contains(leg) then l else l :+ leg)
      ()

    def legs: List[String] = legsRef.get()
  end InFlight

  final case class TransferProgress(
    transferId: String,
    path: String,
    remotePath: String,
    state: String,
    bytesTransferred: Long,
    totalBytes: Long,
    percent: Double
  )

  /** 批级实时进度追踪器（供超时转后台时读取在途 transferId 与已传字节/百分比）。 */
  final class BatchTracker(service: DeviceXferService):
    private val entriesRef = new AtomicReference[List[Entry]](Nil)
    private val doneMap = new ConcurrentHashMap[String, ItemReceipt]()

    def setEntries(entries: List[Entry]): Unit = entriesRef.set(entries)

    def recordDone(rec: ItemReceipt): Unit =
      doneMap.put(rec.transferId, rec)
      ()

    def snapshot(): List[TransferProgress] =
      entriesRef.get().map { e =>
        Option(doneMap.get(e.tid)) match
          case Some(rec) =>
            TransferProgress(
              transferId = e.tid,
              path = rec.sourcePath,
              remotePath = rec.remotePath,
              state = rec.status,
              bytesTransferred = rec.bytes,
              totalBytes = rec.bytes,
              percent = if rec.status == "completed" then 100.0 else 0.0
            )
          case None =>
            service.flights.get(e.tid) match
              case Some(f) =>
                val bytes = f.bytesVerified.get()
                val total = f.totalBytes.get()
                val pct =
                  if total > 0L then math.min(100.0, math.round(bytes.toDouble * 1000.0 / total.toDouble) / 10.0)
                  else 0.0
                TransferProgress(
                  transferId = e.tid,
                  path = e.local.toString,
                  remotePath = e.remote,
                  state = if f.cancelled.get then "cancelling" else "running",
                  bytesTransferred = bytes,
                  totalBytes = total,
                  percent = pct
                )
              case None =>
                TransferProgress(
                  transferId = e.tid,
                  path = e.local.toString,
                  remotePath = e.remote,
                  state = "pending",
                  bytesTransferred = 0L,
                  totalBytes = 0L,
                  percent = 0.0
                )
      }
  end BatchTracker

  final class FlightRegistry:
    private val map = new ConcurrentHashMap[String, InFlight]()

    /** 同 transferId 再注册 = 替换（旧流已随其 fiber 终止）。 */
    def register(tid: String, directOnly: Boolean): InFlight =
      val f = new InFlight(System.currentTimeMillis(), directOnly)
      map.put(tid, f)
      f

    def get(tid: String): Option[InFlight] = Option(map.get(tid))

    def unregister(tid: String): Unit =
      map.remove(tid); ()
  end FlightRegistry

  /** 腿序列收集器（薄封装——权威在 flight，status 直读同一份）。 */
  final class LegCollector(flight: InFlight):
    def add(leg: String): Unit = flight.noteLeg(leg)
    def legs: List[String] = flight.legs
  end LegCollector

  // ============================================================
  // 发送端台账（JSONL 追加；跨进程 status / 续传依据）
  // ============================================================

  final case class LedgerRow(
    transferId: String,
    op: String,
    deviceId: String,
    deviceName: String,
    sourcePath: String,
    remotePath: String,
    totalBytes: Long,
    sha256: String,
    chunkSize: Int,
    state: String,
    startedAt: Long,
    updatedAt: Long,
    bytesVerified: Long,
    landedPath: String,
    legs: List[String],
    errorCode: Option[String]
  ):

    def toJson: Json =
      Json
        .obj(
          "transferId" -> transferId.asJson,
          "op" -> op.asJson,
          "deviceId" -> deviceId.asJson,
          "device" -> deviceName.asJson,
          "sourcePath" -> sourcePath.asJson,
          "remotePath" -> remotePath.asJson,
          "totalBytes" -> totalBytes.asJson,
          "sha256" -> sha256.asJson,
          "chunkSize" -> chunkSize.asJson,
          "state" -> state.asJson,
          "startedAt" -> startedAt.asJson,
          "updatedAt" -> updatedAt.asJson,
          "bytesVerified" -> bytesVerified.asJson,
          "landedPath" -> (if landedPath.isEmpty then Json.Null else landedPath.asJson),
          "legs" -> legs.asJson
        )
        .deepMerge(errorCode.map(c => Json.obj("errorCode" -> c.asJson)).getOrElse(Json.obj()))
  end LedgerRow

  object LedgerRow:

    /** 从台账行 JSON 解码（宽容：缺键行跳过——台账是证据不是协议）。 */
    def decode(json: Json): Option[LedgerRow] =
      val hc = json.hcursor
      for
        tid <- hc.downField("transferId").as[String].toOption
        op <- hc.downField("op").as[String].toOption
        deviceId <- hc.downField("deviceId").as[String].toOption
        deviceName <- hc.downField("device").as[String].toOption
        sourcePath <- hc.downField("sourcePath").as[String].toOption
        remotePath <- hc.downField("remotePath").as[String].toOption
        totalBytes <- hc.downField("totalBytes").as[Long].toOption
        sha256 <- hc.downField("sha256").as[String].toOption
        chunkSize <- hc.downField("chunkSize").as[Int].toOption
        state <- hc.downField("state").as[String].toOption
        startedAt <- hc.downField("startedAt").as[Long].toOption
        updatedAt <- hc.downField("updatedAt").as[Long].toOption
        bytesVerified <- hc.downField("bytesVerified").as[Long].toOption
        landedPath = hc.downField("landedPath").as[String].toOption.getOrElse("")
        legs = hc.downField("legs").as[List[String]].toOption.getOrElse(Nil)
        errorCode = hc.downField("errorCode").as[String].toOption
      yield LedgerRow(
        tid,
        op,
        deviceId,
        deviceName,
        sourcePath,
        remotePath,
        totalBytes,
        sha256,
        chunkSize,
        state,
        startedAt,
        updatedAt,
        bytesVerified,
        landedPath,
        legs,
        errorCode
      )
    end decode
  end LedgerRow

  /** JSONL 台账（进程内单写锁；追加语义——同一 transferId 多行，`find` 取最后一行）。 */
  final class XferLedger(path: os.Path):
    private val lock = new Object

    def append(row: LedgerRow): IO[Unit] =
      IO.blocking {
        lock.synchronized {
          os.makeDir.all(path / os.up)
          os.write.append(path, row.toJson.noSpaces + "\n")
        }
      }.handleErrorWith { e =>
        IO(
          logger.warnSync(s"[xfer] ledger append failed (${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)})")
        )
      }

    def find(transferId: String): IO[Option[LedgerRow]] =
      IO.blocking {
        lock.synchronized {
          if !os.exists(path) then None
          else
            os.read
              .lines(path)
              .iterator
              .flatMap(line => Try(io.circe.parser.parse(line)).toOption.flatMap(_.toOption).flatMap(LedgerRow.decode))
              .filter(_.transferId == transferId)
              .toList
              .lastOption
        }
      }
    end find
  end XferLedger

  // ============================================================
  // 纯函数判据（spec 直测面）
  // ============================================================

  /** 块长夹取（[1 KiB, AttachContract.MaxChunkSize]，与分块 get 接收端同判）。 */
  def clampChunk(chunkSize: Int): Int = math.max(1024, math.min(AttachContract.MaxChunkSize, chunkSize))

  /** 批量件数闸（≤9；超限回 `ATTACH_TOO_MANY` 结构化错误串）。 */
  def checkBatch(count: Int, label: String): IO[Either[String, Unit]] =
    if count < 1 then IO.pure(Left(s"$label must carry 1..$MaxBatch entries, got $count"))
    else if count > MaxBatch then
      IO.pure(
        Left(
          AttachContract
            .AttachError(
              AttachContract.Codes.AttachTooMany,
              s"$label: $count entries exceed the batch limit of $MaxBatch",
              actual = Some(count.toLong),
              limit = Some(MaxBatch.toLong)
            )
            .toJson
            .noSpaces
        )
      )
    else IO.pure(Right(()))

  /**
   * **本端闸**（发送端读闸 / pull 落点写闸，同一道）：路径必须在**本端**共享根白名单内
   * （判据先行：白名单外零 stat 零字节）。拒绝 = `XFER_SCOPE_DENIED` 结构化错误串。
   */
  def gateLocal(path: os.Path): IO[Either[String, os.Path]] =
    EgressWhitelist.checkXferAccess(path).map {
      case Some(reason) =>
        Left(
          AttachContract
            .AttachError(
              AttachContract.Codes.XferScopeDenied,
              reason,
              phase = "gate",
              path = Some(EgressWhitelist.normalize(path).toString)
            )
            .toJson
            .noSpaces
        )
      case None => Right(path)
    }

  /** 对端回执的 xfer 支持判据（单点）：`scopeApplied == "xfer"`。 */
  def appliedXfer(reply: Json): Boolean =
    reply.hcursor.downField("scopeApplied").as[String].toOption.contains("xfer")

  /** PEER_TOO_OLD 的统一文案（禁静默降级：旧引擎的 scope 键被忽略才可能缺判据）。 */
  def peerTooOldMessage: String =
    "the peer engine ignored the xfer scope key (its replies carry no scopeApplied=xfer marker) — that build " +
      "predates the xfer transfer scope; upgrade the engine on that device and retry"

  /** 接收端结构化错误体 → (code, message)（复用附件腿的解析单点）。 */
  def receiverError(raw: String): Option[(String, String)] = RemoteAttachments.receiverError(raw)

  /** 通道层失败文本 → (服务码, 人可读原因)：directOnly 拒绝 / 双腿不通 / 其余=中断。 */
  def classifyRoute(raw: String): (String, String) =
    val msg = Option(raw).getOrElse("")
    val lower = msg.toLowerCase
    receiverError(msg) match
      case Some((code, text)) => (code, text)
      case None =>
        if lower.contains(AttachContract.Codes.RouteDirectOnlyUnavailable.toLowerCase) then
          (AttachContract.Codes.RouteDirectOnlyUnavailable, msg)
        else if lower.contains("cannot reach") || lower.contains("not found among") || lower.contains("no peer") ||
          lower.contains("relay failed") || lower.contains("timed out") || lower.contains("timeout") ||
          lower.contains("connection refused") || lower.contains("econnrefused") || lower.contains("not initialized")
        then (AttachContract.Codes.PeerUnreachable, msg)
        else ("TRANSFER_INTERRUPTED", msg)

  /** 策略 → wire 值（`onConflict` 键的传输形态；FileTransferAction.parse 反向解析）。 */
  def wirePolicy(policy: FileTransferAction.XferConflictPolicy): String = policy match
    case FileTransferAction.XferConflictPolicy.Fail => "fail"
    case FileTransferAction.XferConflictPolicy.Overwrite => "overwrite"
    case FileTransferAction.XferConflictPolicy.AutoRename => "autorename"

  /**
   * 本端 commit（pull 落点；冲突三策略与接收端 commit 同纪律）：
   * `Left((code, message))` = 拒绝/失败（temp 保留）；`Right((landed, renamed))` = 落定。
   */
  def commitLocal(
    temp: os.Path,
    target: os.Path,
    policy: FileTransferAction.XferConflictPolicy
  ): Either[(String, String), (os.Path, Boolean)] =
    try
      val resolved: Either[(String, String), os.Path] = policy match
        case FileTransferAction.XferConflictPolicy.Fail =>
          if os.exists(target) then
            Left(
              (
                AttachContract.Codes.FileExists,
                s"target already exists: ${target.toString} and onConflict=fail (the default) — nothing written, " +
                  "nothing deleted; pass onConflict=overwrite or autoRename explicitly"
              )
            )
          else Right(target)
        case FileTransferAction.XferConflictPolicy.Overwrite => Right(target)
        case FileTransferAction.XferConflictPolicy.AutoRename =>
          if !os.exists(target) then Right(target)
          else
            DropboxUtilBridge.occupy(target) match
              case Some(fresh) => Right(fresh)
              case None =>
                Left((AttachContract.Codes.InvalidArgument, s"cannot reserve a unique name for ${target.toString}"))
      resolved.flatMap { dest =>
        // AutoRename 的 dest 是 occupy 刚占下的**本流占位空件**——move 必须替换它
        // （原件零损由新名唯一性保证）。
        os.move(temp, dest, replaceExisting = policy != FileTransferAction.XferConflictPolicy.Fail)
        Right((dest, dest.last != target.last))
      }
    catch
      case e: Exception =>
        Left(
          (
            AttachContract.Codes.InvalidArgument,
            s"commit failed for ${target.toString}: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)} " +
              "(the temp part is kept — a same-transferId pull resumes)"
          )
        )
  end commitLocal

  /** autoRename 的唯一算名桥（`DropboxUtil.occupyConflictFreeName` 单点；失败 = None）。 */
  private object DropboxUtilBridge:

    def occupy(target: os.Path): Option[os.Path] =
      nebflow.core.xfer.XferDigest
        .occupyConflictFreeName(target / os.up, target.last, java.time.ZonedDateTime.now())
        .toOption

  /** 读本地文件的一个字节窗（≤ 块长驻留，禁整件读入——分块契约 I4 同规）。 */
  def readRange(path: String, offset: Long, len: Int): Array[Byte] =
    if len <= 0 then Array.emptyByteArray
    else
      val buf = new Array[Byte](len)
      val raf = new java.io.RandomAccessFile(path, "r")
      try
        raf.seek(offset)
        var read = 0
        while read < len do
          val n = raf.read(buf, read, len - read)
          if n <= 0 then throw new java.io.EOFException(s"short read at offset $offset (+$read of $len)")
          read += n
        buf
      finally raf.close()

  /** 对端路径的最后一段（兼容 `/` 与 `\` 分隔；`project:<名>/<相对>` 形态同判）。 */
  def remoteNameOf(p: String): String =
    val i = math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'))
    if i < 0 then p else p.substring(i + 1)

  /** 对端路径的父目录（最后一段之前；无分隔 = 原串）。 */
  def remoteParentOf(p: String): String =
    val i = math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'))
    if i <= 0 then p else p.substring(0, i)

end DeviceXferService
