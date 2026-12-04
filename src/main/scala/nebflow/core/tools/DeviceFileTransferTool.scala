package nebflow.core.tools

import cats.effect.kernel.Outcome
import cats.effect.{Fiber, IO}
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.delegate.DelegateRegistry
import nebflow.core.xfer.FileTransferAction
import nebflow.shared.{Defaults, NebflowLogger, PathUtil, PeerInfo}

import scala.concurrent.duration.*

/**
 * DeviceFileTransfer —— agent 的跨设备工作区传输工具（agent 跨设备文件传输批 #3425，
 * 2026-11-29；设计：agent-cross-device-file-transfer-design__20261129_155541 §4.1/§4.3）。
 *
 * 四个操作：`push`（本端 → 对端）、`pull`（对端 → 本端）、`status`、`cancel`。字节走
 * 既有 NebLink 设备分块通道（`FileTransfer` 动作分块形态 + `scope="xfer"` 键——零新
 * 路由、零新传输协议），**永不经模型文本 / base64 shell / 好友附件通道**；对端 agent
 * **不被自动感知**（纯搬运——需要协作由调用方显式另行发消息，SendMessage 设备腿同语义）。
 *
 * == 授权面（三层，设计 §4.3；L0 ≠ L1） ==
 *
 *   - 调用方授权（本件）：**根会话专属**——`AgentCore.RootOrchestrationTools` 单点授能 +
 *     `RootExclusiveTools` 防声明逃逸 + 本件 `ctx.isRootAgent` 身份闸双保险
 *     （GenerateImage/Pop 同款纪律）。
 *   - 源端读闸：push 的源路径必须在**本端**共享根白名单内（`EgressWhitelist` 与 browse
 *     同源一张表）；pull 的对端源路径由**对端** scope=xfer 读闸裁定。
 *   - 目标端写闸：push 的落点由**对端** scope=xfer 写闸裁定（temp 落盘 + 整件摘要 +
 *     commit，默认不覆盖）；pull 的落点在本端过同一道写闸。
 *
 * == 回执 ==
 *
 * 结构化 JSON（有界元数据）：逐件 status、实际路由 legs（直连优先，如实标注；
 * `directOnly=true` 时拒绝经 relay——直连不通即 `ROUTE_DIRECT_ONLY_UNAVAILABLE`）、
 * 结果设备、**落盘端 canonical 实名 landedPath**、双侧 SHA-256、字节数、错误码。
 * 结果**不含文件字节**。本工具零传输实现——编排全在 [[DeviceXferService]]。
 */
object DeviceFileTransferTool extends Tool:

  val name = "DeviceFileTransfer"

  private val logger = NebflowLogger(getClass)

  /** 共享服务单例（生产传输缝 + 默认台账路径；spec 自建实例注入桩）。 */
  private val service = new DeviceXferService()

  val description: String =
    """Move files between this machine and another of the user's devices over the NebLink device channel. Four operations: `push` (this machine → device), `pull` (device → this machine), `status`, `cancel`.

## Scope and authorization
Root-session only. Transfers are authorized PER ENDPOINT, not by remote-execution rights: the source path must sit inside the SOURCE machine's share whitelist, and the landing path must sit inside the TARGET machine's share whitelist (registered project workspaces, the captures/ landing roots — `<dataRoot>/captures` and `<dataRoot>/neblink/captures` —, uploads/, plus `deviceShare.extraPaths`; either alias spelling of the data root judges identically). Paths outside those roots are refused with `XFER_SCOPE_DENIED` before any byte or metadata moves. A device being reachable is NOT a license to read or write arbitrary paths on it. Paths may be absolute, or `project:<name>/<relative>` — resolved by the registry of the machine the path lives on (a project bound to another device is not addressable from here).

## Semantics
- Files travel chunked with per-chunk checksums; the RECEIVER self-computes chunk and whole-file SHA-256 and only commits after the whole-file digest matches (a `.part` temp file during flight). Default NO overwrite: an existing target refuses with `FILE_EXISTS` (nothing written, nothing deleted); `onConflict=overwrite` replaces explicitly; `onConflict=autoRename` lands under a fresh unique name.
- Routing is direct-first (P2P), falling back to the relay only when the direct leg is unreachable; the receipt's `route.legs` reports the legs ACTUALLY used. `directOnly=true` forbids the relay leg outright — direct unreachable means the transfer fails with `ROUTE_DIRECT_ONLY_UNAVAILABLE` and zero relay bytes.
- The receipt always carries `landedPath`: the canonical final path ON the landing machine. The peer's agent is NOT notified (pure transport) — message it explicitly yourself if collaboration is needed. Never through friend attachments; bytes never pass through the model.
- Interrupted transfers resume by `transferId` (probe-driven; the authoritative offset is the bytes already on disk). `status` reads progress; `cancel` stops between chunks; already-transferred bytes are reported honestly.
- Foreground wait budget & auto-background: `push` and `pull` wait up to `timeout` (ms) if provided, otherwise the configured foreground wait budget (`bashForegroundWaitBudgetMs`, default 300s). If a transfer is still running when the budget elapses, it automatically moves to the background (NOT cancelled) and immediately returns a background receipt with `jobId`, `transferId`, `bytesTransferred`, `totalBytes`, `percent`, and `status`/`cancel` usage; the transfer continues and sends a background task notification upon completion or failure. `status` and `cancel` never auto-background.

## Parameters
- op (string, required): `push` | `pull` | `status` | `cancel`.
- device (string, required for push/pull): the peer device (`<deviceName|deviceId>`; exact resolution — ambiguous names fail with the candidate list, no silent first match).
- paths (array of string, required for push): ABSOLUTE paths of files on THIS machine (1..9; each up to 1024 MB = 1 GiB), inside this machine's share whitelist; `project:<name>/<relative>` accepted.
- remotePath (string, required for push): the target on the DEVICE — the exact target FILE path when pushing one file, or the target DIRECTORY when pushing several; absolute or `project:<name>/<relative>` on the PEER.
- targetPath (string, required for pull): the target on THIS machine — the exact target FILE path when pulling one file, or the target DIRECTORY when pulling several; absolute or `project:<name>/<relative>` here.
- remotePaths (array of string, optional for pull): several source files on the device (1..9); omit for a single-file pull via `remotePath`.
- onConflict (string, optional): `fail` (default) | `overwrite` | `autoRename` — decided at the landing endpoint's commit point.
- directOnly (boolean, optional, default false): forbid the relay leg.
- transferId (string, optional, single-file ops): resume/status anchor of a previous interrupted transfer. Ledger rows are the resume authority; a lost row means a new transferId starts from zero (no fake resume).
- timeout (integer, optional, push/pull): foreground wait budget in milliseconds before auto-backgrounding (defaults to the configured foreground wait budget, 300000 ms).

status/cancel take `transferId` only. Wait for the tool result — the JSON receipt is the only truth about what landed where."""

  def inputSchema: JsonObject =
    JsonObject(
      "type" -> "object".asJson,
      "properties" -> Json.obj(
        "op" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "push | pull | status | cancel".asJson
        ),
        "device" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "Peer device name or deviceId (push/pull). Exact resolution; ambiguous input fails with the candidate list.".asJson
        ),
        "paths" -> Json.obj(
          "type" -> "array".asJson,
          "items" -> Json.obj("type" -> "string".asJson),
          "description" -> "push: ABSOLUTE paths of local source files (1..9, each ≤1024 MB = 1 GiB), inside this machine's share whitelist; `project:<name>/<relative>` accepted.".asJson
        ),
        "remotePath" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "push: the target on the DEVICE — exact target file path (1 source) or target directory (several sources); absolute or `project:<name>/<relative>` on the peer.".asJson
        ),
        "targetPath" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "pull: the target on THIS machine — exact target file path (1 source) or target directory (several sources); absolute or `project:<name>/<relative>` here.".asJson
        ),
        "remotePaths" -> Json.obj(
          "type" -> "array".asJson,
          "items" -> Json.obj("type" -> "string".asJson),
          "description" -> "pull: several source files on the device (1..9); omit for a single-file pull via remotePath.".asJson
        ),
        "onConflict" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "fail (default: refuse FILE_EXISTS, nothing written/deleted) | overwrite | autoRename (unique fresh name).".asJson
        ),
        "directOnly" -> Json.obj(
          "type" -> "boolean".asJson,
          "description" -> "Forbid the relay leg: direct unreachable means ROUTE_DIRECT_ONLY_UNAVAILABLE and zero relay bytes. Default false.".asJson
        ),
        "transferId" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "Resume/status anchor of a single-file transfer (optional).".asJson
        ),
        "timeout" -> Json.obj(
          "type" -> "integer".asJson,
          "description" -> "Optional foreground wait timeout in milliseconds before auto-backgrounding (push/pull only; defaults to the configured foregroundWaitBudgetMs, 300000 ms).".asJson
        )
      ),
      "required" -> List("op").asJson
    )

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    callWith(input, ctx, service, None)

  private[tools] def callWith(
    input: JsonObject,
    ctx: ToolContext,
    svc: DeviceXferService,
    peerOverride: Option[PeerInfo] = None
  ): IO[Either[ToolError, String]] = IO.defer {
    if !ctx.isRootAgent then
      IO.pure(
        Left(
          ToolError(
            "DeviceFileTransfer is Nebula-root-only (XFER_ROOT_ONLY) — workspace transfers are a root-session capability."
          )
        )
      )
    else
      val op = input("op").flatMap(_.asString).map(_.trim.toLowerCase).getOrElse("")
      op match
        case "status" => runStatus(input, svc)
        case "cancel" => runCancel(input, svc)
        case "push" => runPush(input, ctx, svc, peerOverride)
        case "pull" => runPull(input, ctx, svc, peerOverride)
        case other =>
          IO.pure(Left(ToolError(s"Unknown op '$other' — one of: push, pull, status, cancel.")))
  }

  // ---- status / cancel ----

  /** 会话流摘要（模型不可见元数据面，GenerateImage 同纪律：截断、零文件内容）。 */
  def summarize(input: JsonObject): String =
    val op = input("op").flatMap(_.asString).map(_.trim.toLowerCase).getOrElse("")
    val dev = input("device").flatMap(_.asString).getOrElse("")
    val tid = input("transferId").flatMap(_.asString).getOrElse("")
    val anchor = if tid.isEmpty then "" else s", tid=$tid"
    op match
      case "push" =>
        val n = input("paths").flatMap(_.asArray).map(_.size).getOrElse(0)
        s"""DeviceFileTransfer(push → $dev, $n file(s)$anchor)"""
      case "pull" =>
        val n = input("remotePaths").flatMap(_.asArray).map(_.size).getOrElse(0)
        s"""DeviceFileTransfer(pull ← $dev, $n file(s)$anchor)"""
      case other =>
        s"""DeviceFileTransfer($other$anchor)"""

  def summarizeResult(input: JsonObject, result: String): String =
    result.split("\n").headOption.getOrElse(result)

  private def runStatus(input: JsonObject, svc: DeviceXferService): IO[Either[ToolError, String]] =
    val tid = input("transferId").flatMap(_.asString).getOrElse("")
    svc.status(tid).map {
      case Right(json) => Right(json.noSpaces)
      case Left(err) => Left(ToolError(err))
    }

  private def runCancel(input: JsonObject, svc: DeviceXferService): IO[Either[ToolError, String]] =
    val tid = input("transferId").flatMap(_.asString).getOrElse("")
    svc.cancel(tid).map {
      case Right(json) => Right(json.noSpaces)
      case Left(err) => Left(ToolError(err))
    }

  // ---- push / pull 共用前置：策略解析 + 设备解析 + 超时预算 ----

  private def resolveWaitBudgetMs(input: JsonObject, ctx: ToolContext): Long =
    val explicitTimeoutMs: Option[Long] = input("timeout")
      .flatMap(_.asNumber)
      .flatMap(_.toLong)
      .map(t => t.max(1L).min(Defaults.BashMaxTimeoutMs))
    val budgetMs = math.max(1L, ctx.bashConfig.foregroundWaitBudgetMs)
    explicitTimeoutMs.getOrElse(budgetMs)

  private def withPeer(ctx: ToolContext, deviceQ: String, peerOverride: Option[PeerInfo])(
    run: PeerInfo => IO[Either[ToolError, String]]
  ): IO[Either[ToolError, String]] =
    def bad(msg: String): IO[Either[ToolError, String]] = IO.pure(Left(ToolError(msg)))
    if deviceQ.trim.isEmpty then bad("DeviceFileTransfer: 'device' is required for push/pull.")
    else
      peerOverride match
        case Some(peer) => run(peer)
        case None =>
          ctx.sharedResources.flatMap(_.neblinkService) match
            case None =>
              bad("DeviceFileTransfer is unavailable: the NebLink service is not initialized (is NebLink enabled?).")
            case Some(ns) =>
              ns.peers.flatMap { peers =>
                FriendMessageTool.resolveDevice(deviceQ.trim, peers) match
                  case Left(err) =>
                    val available =
                      if peers.isEmpty then "Available devices: none (no NebLink peer discovered)."
                      else
                        s"Available devices: ${peers.map(p => s"${p.deviceName} [deviceId ${p.deviceId}]").mkString(", ")}."
                    bad(s"${err.message}\n$available")
                  case Right(peer) => run(peer)
              }

  private def runPush(
    input: JsonObject,
    ctx: ToolContext,
    svc: DeviceXferService,
    peerOverride: Option[PeerInfo]
  ): IO[Either[ToolError, String]] =
    val directOnly = input("directOnly").flatMap(_.asBoolean).getOrElse(false)
    val transferId = input("transferId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val policy = FileTransferAction.XferConflictPolicy.parse(input, overwrite = false)
    val waitBudgetMs = resolveWaitBudgetMs(input, ctx)
    def bad(msg: String): IO[Either[ToolError, String]] = IO.pure(Left(ToolError(msg)))

    policy match
      case Left(reason) => bad(s"DeviceFileTransfer: $reason")
      case Right(pol) =>
        val rawPaths = input("paths").flatMap(_.asArray).getOrElse(Vector.empty).flatMap(_.asString).toList
        if rawPaths.isEmpty then bad("DeviceFileTransfer: push requires 'paths' (1..9 absolute local file paths).")
        else if rawPaths.exists(p => !java.nio.file.Paths.get(p.trim).isAbsolute && !p.trim.startsWith("project:")) then
          bad(
            "DeviceFileTransfer: source paths must be ABSOLUTE (or `project:<name>/<relative>`), got: " +
              rawPaths
                .filter(p => !java.nio.file.Paths.get(p.trim).isAbsolute && !p.trim.startsWith("project:"))
                .map(p => s"'$p'")
                .mkString(", ")
          )
        else
          val remotePath = input("remotePath").flatMap(_.asString).map(_.trim).getOrElse("")
          if remotePath.isEmpty then
            bad("DeviceFileTransfer: push requires 'remotePath' (the target file or directory on the device).")
          else
            val locals = rawPaths.map(p => os.Path(PathUtil.expandTilde(p.trim), PathUtil.dataRoot))
            withPeer(ctx, input("device").flatMap(_.asString).getOrElse(""), peerOverride) { peer =>
              val tracker = new DeviceXferService.BatchTracker(svc)
              executeWithBudget(
                op = "push",
                peer = peer,
                directOnly = directOnly,
                waitBudgetMs = waitBudgetMs,
                ctx = ctx,
                tracker = tracker,
                transferIo = svc.push(peer, locals, remotePath, pol, directOnly, transferId, tracker = Some(tracker))
              )
            }

  private def runPull(
    input: JsonObject,
    ctx: ToolContext,
    svc: DeviceXferService,
    peerOverride: Option[PeerInfo]
  ): IO[Either[ToolError, String]] =
    val directOnly = input("directOnly").flatMap(_.asBoolean).getOrElse(false)
    val transferId = input("transferId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val policy = FileTransferAction.XferConflictPolicy.parse(input, overwrite = false)
    val waitBudgetMs = resolveWaitBudgetMs(input, ctx)
    def bad(msg: String): IO[Either[ToolError, String]] = IO.pure(Left(ToolError(msg)))

    policy match
      case Left(reason) => bad(s"DeviceFileTransfer: $reason")
      case Right(pol) =>
        val sources =
          (input("remotePaths").flatMap(_.asArray).getOrElse(Vector.empty).flatMap(_.asString).toList match
            case Nil => input("remotePath").flatMap(_.asString).map(_.trim).filter(_.nonEmpty).toList
            case many => many.map(_.trim).filter(_.nonEmpty)
          )
        if sources.isEmpty then
          bad(
            "DeviceFileTransfer: pull requires 'remotePath' (one source file on the device) or 'remotePaths' (several)."
          )
        else
          val localTarget = input("targetPath").flatMap(_.asString).map(_.trim).getOrElse("")
          if localTarget.isEmpty then
            bad(
              "DeviceFileTransfer: pull requires 'targetPath' (the exact local target file path for one source, " +
                "or a local target directory for several sources)."
            )
          else
            withPeer(ctx, input("device").flatMap(_.asString).getOrElse(""), peerOverride) { peer =>
              val tracker = new DeviceXferService.BatchTracker(svc)
              executeWithBudget(
                op = "pull",
                peer = peer,
                directOnly = directOnly,
                waitBudgetMs = waitBudgetMs,
                ctx = ctx,
                tracker = tracker,
                transferIo = svc.pull(peer, sources, localTarget, pol, directOnly, transferId, tracker = Some(tracker))
              )
            }

  // ---- 前台预算竞速 & 自动转后台 ----

  private def unwrapOutcome[A](oc: Outcome[IO, Throwable, A]): IO[A] =
    oc match
      case Outcome.Succeeded(fa) => fa
      case Outcome.Errored(e) => IO.raiseError[A](e)
      case Outcome.Canceled() =>
        IO.raiseError[A](new InterruptedException("foreground transfer fiber cancelled"))

  private def joinResult[A](fiber: Fiber[IO, Throwable, A]): IO[A] =
    fiber.join.flatMap(unwrapOutcome)

  private def executeWithBudget(
    op: String,
    peer: PeerInfo,
    directOnly: Boolean,
    waitBudgetMs: Long,
    ctx: ToolContext,
    tracker: DeviceXferService.BatchTracker,
    transferIo: IO[Either[String, Json]]
  ): IO[Either[ToolError, String]] =
    for
      execFiber <- transferIo.attempt.start
      raced <- IO.racePair(joinResult(execFiber), IO.sleep(waitBudgetMs.millis))
      result <- raced match
        case Left((winOutcome, budgetFiber)) =>
          budgetFiber.cancel *> unwrapOutcome(winOutcome).map {
            case Right(Right(json)) => Right(json.noSpaces)
            case Right(Left(err)) =>
              val dir = if op == "push" then "to" else "from"
              Left(ToolError(s"DeviceFileTransfer $op $dir device '${peer.deviceName}' failed: $err"))
            case Left(ex) =>
              val dir = if op == "push" then "to" else "from"
              Left(
                ToolError(
                  s"DeviceFileTransfer $op $dir device '${peer.deviceName}' failed: " +
                    Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)
                )
              )
          }
        case Right(_) =>
          autoBackgroundTransfer(op, peer, directOnly, waitBudgetMs, ctx, tracker, execFiber)
    yield result

  private def autoBackgroundTransfer(
    op: String,
    peer: PeerInfo,
    directOnly: Boolean,
    waitedMs: Long,
    ctx: ToolContext,
    tracker: DeviceXferService.BatchTracker,
    execFiber: Fiber[IO, Throwable, Either[Throwable, Either[String, Json]]]
  ): IO[Either[ToolError, String]] =
    for
      jobId <- IO.randomUUID.map(_.toString.take(8))
      progress = tracker.snapshot()
      totalBytes = progress.map(_.totalBytes).sum
      bytesTransferred = progress.map(_.bytesTransferred).sum
      percent =
        if totalBytes > 0L then
          math.min(100.0, math.round(bytesTransferred.toDouble * 1000.0 / totalBytes.toDouble) / 10.0)
        else 0.0
      primaryTid = progress
        .find(p => p.state == "running" || p.state == "pending")
        .orElse(progress.headOption)
        .map(_.transferId)
        .getOrElse("")
      tidLabel = if primaryTid.nonEmpty then primaryTid else jobId
      bgDescription = s"DeviceFileTransfer $op ${peer.deviceName} ($tidLabel)"
      sessionId = ctx.sessionId.getOrElse("")
      rootSessionId = ctx.rootSessionId.orElse(ctx.sessionId).getOrElse("")
      startedAtMs = System.currentTimeMillis()
      (origin, originLabel) = BgTaskRegistry.originFor(sessionId, ctx.sessionName)
      ownerMode = DelegateRegistry.modeFaceOf(ctx.sessionId).getOrElse("")
      ownerName = DelegateRegistry.ownerNameOf(ctx.sessionId).getOrElse("")
      _ <- IO(BgTaskLiveness.activeXferJobs.put(jobId, java.lang.Boolean.TRUE))
      outBuf <- BgTaskOutputStore.open(
        jobId,
        Some(
          BgTaskOutputStore.Origin(
            "xfer",
            deviceName = peer.deviceName,
            description = bgDescription,
            startedAtMs = startedAtMs,
            sessionId = ctx.sessionId
          )
        )
      )
      _ <- BgTaskRegistry.register(
        jobId,
        sessionId,
        bgDescription,
        "xfer",
        rootSessionId,
        persistent = false,
        origin,
        originLabel,
        ownerMode = ownerMode,
        ownerName = ownerName
      )
      _ <- ctx.wsSend.fold(IO.unit) { send =>
        send(
          Json.obj(
            "type" -> "backgroundTaskUpdate".asJson,
            "sessionId" -> ctx.sessionId.asJson,
            "rootSessionId" -> ctx.rootSessionId.orElse(ctx.sessionId).asJson,
            "taskId" -> jobId.asJson,
            "description" -> bgDescription.asJson,
            "status" -> "running".asJson,
            "startedAt" -> startedAtMs.asJson,
            "kind" -> "xfer".asJson,
            "origin" -> origin.asJson,
            "originLabel" -> originLabel.asJson,
            "ownerMode" -> ownerMode.asJson,
            "persistent" -> false.asJson,
            "ownerName" -> ownerName.asJson
          )
        ).handleErrorWith(e => logger.warn(s"WS send failed for xfer job $jobId: ${e.getMessage}"))
      }
      _ <- BgTaskRegistry.gateCreation(sessionId).void
      _ <- joinResult(execFiber).attempt
        .flatMap {
          case Left(ex) => notifyOnComplete(Left(ex), op, peer, bgDescription, jobId, ctx, outBuf)
          case Right(res) => notifyOnComplete(res, op, peer, bgDescription, jobId, ctx, outBuf)
        }
        .guarantee(IO(BgTaskLiveness.activeXferJobs.remove(jobId)).void)
        .start
        .void
    yield Right(
      autoBackgroundReceipt(
        op = op,
        peer = peer,
        directOnly = directOnly,
        jobId = jobId,
        waitedMs = waitedMs,
        primaryTid = primaryTid,
        bytesTransferred = bytesTransferred,
        totalBytes = totalBytes,
        percent = percent,
        progress = progress
      ).noSpaces
    )

  private def autoBackgroundReceipt(
    op: String,
    peer: PeerInfo,
    directOnly: Boolean,
    jobId: String,
    waitedMs: Long,
    primaryTid: String,
    bytesTransferred: Long,
    totalBytes: Long,
    percent: Double,
    progress: List[DeviceXferService.TransferProgress]
  ): Json =
    val tidHint = if primaryTid.nonEmpty then primaryTid else jobId
    val pctStr = f"$percent%.1f%%"
    val progressLine =
      if totalBytes > 0L then s"$bytesTransferred/$totalBytes bytes ($pctStr)"
      else s"$bytesTransferred bytes"
    val receiptText =
      s"[Background job started] Job ID: $jobId\n" +
        s"Transfer ID: $tidHint ($progressLine)\n" +
        s"Auto-backgrounded after ${waitedMs / 1000}s in the foreground (wait budget reached — the transfer was NOT cancelled). " +
        "It keeps running in the background and you will be automatically notified when it finishes — continue with other work or finish your turn. " +
        s"""Query progress with DeviceFileTransfer(op: "status", transferId: "$tidHint"), or cancel with DeviceFileTransfer(op: "cancel", transferId: "$tidHint")."""
    Json.obj(
      "op" -> op.asJson,
      "status" -> "backgrounded".asJson,
      "jobId" -> jobId.asJson,
      "waitedMs" -> waitedMs.asJson,
      "device" -> peer.deviceName.asJson,
      "deviceId" -> peer.deviceId.asJson,
      "directOnly" -> directOnly.asJson,
      "transferId" -> (if primaryTid.nonEmpty then primaryTid.asJson else Json.Null),
      "bytesTransferred" -> bytesTransferred.asJson,
      "totalBytes" -> totalBytes.asJson,
      "percent" -> percent.asJson,
      "transfers" -> progress.map { p =>
        Json.obj(
          "transferId" -> p.transferId.asJson,
          "path" -> p.path.asJson,
          "remotePath" -> p.remotePath.asJson,
          "state" -> p.state.asJson,
          "bytesTransferred" -> p.bytesTransferred.asJson,
          "totalBytes" -> p.totalBytes.asJson,
          "percent" -> p.percent.asJson
        )
      }.asJson,
      "query" -> s"""DeviceFileTransfer(op: "status", transferId: "$tidHint")""".asJson,
      "cancel" -> s"""DeviceFileTransfer(op: "cancel", transferId: "$tidHint")""".asJson,
      "receipt" -> receiptText.asJson
    )

  private def notifyOnComplete(
    outcome: Either[Throwable, Either[String, Json]],
    op: String,
    peer: PeerInfo,
    description: String,
    jobId: String,
    ctx: ToolContext,
    outBuf: BgTaskOutputBuffer
  ): IO[Unit] =
    val finishedAtMs = System.currentTimeMillis()
    BgTaskRegistry.unregisterReturning(jobId).flatMap { registered =>
      val durationMs = registered.map(st => (finishedAtMs - st.startedAtMs).max(0L))
      val (eventType, built, exitCodeOpt, errHintOpt, storeStatus, outLine) = outcome match
        case Right(Right(json)) =>
          val hc = json.hcursor.downField("summary")
          val completed = hc.downField("completed").as[Int].getOrElse(0)
          val failed = hc.downField("failed").as[Int].getOrElse(0)
          val cancelled = hc.downField("cancelled").as[Int].getOrElse(0)
          val bodyText = json.noSpaces
          if failed == 0 && cancelled == 0 then
            val b = BgNotifyPayload.completed(description, Some(0), durationMs, bodyText, "", jobId)
            ("completed", b, Some(0), None, "completed", bodyText)
          else
            val sStatus = if cancelled > 0 && failed == 0 && completed == 0 then "cancelled" else "failed"
            val b = BgNotifyPayload.failed(description, bodyText, durationMs, jobId)
            ("failed", b, None, Some(bodyText), sStatus, bodyText)
        case Right(Left(err)) =>
          val dir = if op == "push" then "to" else "from"
          val msg = s"DeviceFileTransfer $op $dir device '${peer.deviceName}' failed: $err"
          val b = BgNotifyPayload.failed(description, msg, durationMs, jobId)
          ("failed", b, None, Some(msg), "failed", msg)
        case Left(ex) =>
          val errInfo = Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)
          val sStatus = ex match
            case _: InterruptedException => "cancelled"
            case _ => "failed"
          val b = BgNotifyPayload.failed(description, errInfo, durationMs, jobId)
          ("failed", b, None, Some(errInfo), sStatus, errInfo)

      val notifyFrontend = ctx.wsSend.fold(IO.unit) { send =>
        send(
          Json.obj(
            "type" -> "backgroundTaskUpdate".asJson,
            "sessionId" -> ctx.sessionId.asJson,
            "rootSessionId" -> ctx.rootSessionId.orElse(ctx.sessionId).asJson,
            "taskId" -> jobId.asJson,
            "description" -> description.asJson,
            "status" -> eventType.asJson,
            "exitCode" -> exitCodeOpt.asJson,
            "durationMs" -> durationMs.asJson,
            "finishedAt" -> finishedAtMs.asJson
          )
        ).handleErrorWith(e => logger.warn(s"WS send failed for background xfer job $jobId: ${e.getMessage}"))
      }

      val notifyAgent = BgNotifyDelivery.deliverAgentEvent(
        targetRef = ctx.agentActorRef,
        targetSessionId = ctx.sessionId,
        system = ctx.actorSystem,
        registry = ctx.sharedResources.map(_.agentRegistry),
        projectName = ctx.projectName,
        flowNodeId = ctx.flowNodeId,
        jobId = jobId,
        source = "background-task",
        eventType = eventType,
        payload = built.payload,
        metadata = built.metadata
      )

      IO(outBuf.append(outLine)) *>
        BgTaskOutputStore
          .finalizeTask(jobId, storeStatus, exitCodeOpt, errHintOpt)
          .handleErrorWith(e2 => logger.warn(s"bg-output finalize failed for xfer job $jobId: ${e2.getMessage}")) *>
        BgTaskLedger
          .recordCompletion(ctx.sessionId.getOrElse(""), jobId, description, eventType, built.payload)
          .handleErrorWith(e2 => logger.warn(s"bg-ledger record failed for xfer job $jobId: ${e2.getMessage}")) *>
        notifyFrontend.void *>
        notifyAgent
    }

end DeviceFileTransferTool
