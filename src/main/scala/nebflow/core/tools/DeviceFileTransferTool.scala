package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.xfer.FileTransferAction
import nebflow.shared.{PathUtil, PeerInfo}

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
        )
      ),
      "required" -> List("op").asJson
    )

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] = IO.defer {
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
        case "status" => runStatus(input)
        case "cancel" => runCancel(input)
        case "push" => runPush(input, ctx)
        case "pull" => runPull(input, ctx)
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

  private def runStatus(input: JsonObject): IO[Either[ToolError, String]] =
    val tid = input("transferId").flatMap(_.asString).getOrElse("")
    service.status(tid).map {
      case Right(json) => Right(json.noSpaces)
      case Left(err) => Left(ToolError(err))
    }

  private def runCancel(input: JsonObject): IO[Either[ToolError, String]] =
    val tid = input("transferId").flatMap(_.asString).getOrElse("")
    service.cancel(tid).map {
      case Right(json) => Right(json.noSpaces)
      case Left(err) => Left(ToolError(err))
    }

  // ---- push / pull 共用前置：策略解析 + 设备解析 ----

  private def withPeer(ctx: ToolContext, deviceQ: String)(
    run: PeerInfo => IO[Either[ToolError, String]]
  ): IO[Either[ToolError, String]] =
    def bad(msg: String): IO[Either[ToolError, String]] = IO.pure(Left(ToolError(msg)))
    if deviceQ.trim.isEmpty then bad("DeviceFileTransfer: 'device' is required for push/pull.")
    else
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

  private def runPush(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    val directOnly = input("directOnly").flatMap(_.asBoolean).getOrElse(false)
    val transferId = input("transferId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val policy = FileTransferAction.XferConflictPolicy.parse(input, overwrite = false)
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
            withPeer(ctx, input("device").flatMap(_.asString).getOrElse("")) { peer =>
              service.push(peer, locals, remotePath, pol, directOnly, transferId).map {
                case Right(json) => Right(json.noSpaces)
                case Left(err) =>
                  Left(ToolError(s"DeviceFileTransfer push to device '${peer.deviceName}' failed: $err"))
              }
            }

  private def runPull(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    val directOnly = input("directOnly").flatMap(_.asBoolean).getOrElse(false)
    val transferId = input("transferId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val policy = FileTransferAction.XferConflictPolicy.parse(input, overwrite = false)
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
            withPeer(ctx, input("device").flatMap(_.asString).getOrElse("")) { peer =>
              service.pull(peer, sources, localTarget, pol, directOnly, transferId).map {
                case Right(json) => Right(json.noSpaces)
                case Left(err) =>
                  Left(ToolError(s"DeviceFileTransfer pull from device '${peer.deviceName}' failed: $err"))
              }
            }

end DeviceFileTransferTool
