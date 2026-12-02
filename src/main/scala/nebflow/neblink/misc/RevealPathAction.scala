package nebflow.neblink.misc

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.xfer.EgressWhitelist
import nebflow.shared.PathUtil

/**
 * Handler for the "RevealPath" action — 对端「在所在设备的文件浏览器中定位一个文件」
 * 的远端腿接收端（pop-file-card-ctx 批 2026-12-01；作者令逐字「支持在所在设备的
 * 文件浏览器打开」）。
 *
 * 由两条通道同表分发（与 FileTransfer/BgCancel/Notify 同型）：
 *   - relay 腿：`NeblinkRelayTunnel.handleRelayRequestLive` 的 `case "RevealPath"`；
 *   - P2P 腿：`NeblinkRoutes` /neblink/remote-exec 的 `case "RevealPath"`。
 *
 * == 安全面（逐条对齐既有闸，零新口子）==
 *
 * 本动作走**已鉴权 remote-exec 通道**（P2P = verifyPeerAccess 设备鉴权；relay =
 * 隧道会话鉴权）——与下发远端 Bash 同一道门。收端在执行前各过两道既有闸：
 *
 *   ① **共享白名单闸**（Pop 跨设备引用那一套，`EgressWhitelist.checkBrowseAccess`
 *      ——与 scope=browse 的文件浏览/取件同源一张表）：白名单根之外零执行、零
 *      元数据回报；
 *   ② **路径判据闸**（`RevealPath.resolvePath` —— `/api/nf-file` 同一份阶梯：
 *      词法归一 → 存在 ∧ 常规文件 → toRealPath → 凭据 inode 拒绝），realpath 之后
 *      才构造 argv（全 argv 零 shell，路径恒为单独 token）。
 *
 * == 语义 ==
 *
 *   - `dryRun = true` ⇒ 只跑两道闸与 argv 解析、**不执行任何进程**（前端右键菜单
 *     「文件还在吗」的置灰探测腿，与本地 /api/reveal-path dryRun 同语义）；
 *   - 放行 ⇒ 平台打开器定位该文件（win `explorer /select,`、mac `open -R`、
 *     linux 打开父目录），回执 `{ok:true, revealed:true, platform, target, path}`；
 *   - 本机没有打开器 ⇒ `Left("unsupported-platform: …")`——**前缀稳定**，发送侧
 *     据此给「对端不支持」的显式文案（禁静默失败）；
 *   - 旧引擎（无本 action）在分发层落 `Unknown tool: RevealPath`——发送侧的
 *     「对端引擎过旧」判据（见 [[nebflow.core.tools.RemoteExecutor.revealPathOnPeer]]）。
 */
object RevealPathAction:

  /** 结构化拒绝的稳定前缀：发送侧/前端据此挑「对端不支持」文案。 */
  val UnsupportedPrefix: String = "unsupported-platform"

  /** 把本机打开器缺失换算成带稳定前缀的 Left（分发层原样透传）。 */
  private def unsupported(reason: String): String = s"$UnsupportedPrefix: $reason"

  def handle(params: JsonObject): IO[Either[String, Json]] =
    val pathStr = params("path").flatMap(_.asString).getOrElse("").trim
    val dryRun = params("dryRun").flatMap(_.asBoolean).getOrElse(false)
    if pathStr.isEmpty then IO.pure(Left("RevealPath requires a non-empty 'path' parameter"))
    else if !PathUtil.isAbsolute(PathUtil.expandTilde(pathStr)) then
      IO.pure(Left("RevealPath requires an absolute 'path' parameter"))
    else
      val expanded = PathUtil.expandTilde(pathStr)
      val path = os.Path(expanded)
      // ① 共享白名单闸（Pop 跨设备引用同一张表；Some(reason) = 拒绝原因）。
      EgressWhitelist.checkBrowseAccess(path).flatMap {
        case Some(reason) => IO.pure(Left(reason))
        case None =>
          // ② 路径判据闸（nf-file 同一份阶梯：realpath + 常规文件 + 凭据拒绝）。
          nebflow.gateway.RevealPath.resolvePath(expanded).flatMap {
            case Left(refusal) => IO.pure(Left(s"${refusal.code}: ${refusal.message}"))
            case Right(real) =>
              nebflow.gateway.RevealPath.platform() match
                case None => IO.pure(Left(unsupported(s"unrecognised host OS: ${sys.props.getOrElse("os.name", "")}")))
                case Some(p) =>
                  val descriptor = Json.obj(
                    "platform" -> p.id.asJson,
                    "target" -> p.target.asJson,
                    "path" -> real.toString.asJson
                  )
                  nebflow.gateway.RevealPath.argvFor(p, real) match
                    case None =>
                      IO.pure(Left(unsupported(s"no file-manager opener on this host (${p.id})")))
                    case Some(argv) =>
                      if dryRun then
                        IO.pure(
                          Right(
                            descriptor.deepMerge(
                              Json.obj("ok" -> true.asJson, "exists" -> true.asJson, "dryRun" -> true.asJson)
                            )
                          )
                        )
                      else
                        nebflow.gateway.RevealPath.launch(argv).map {
                          case 0 =>
                            Right(descriptor.deepMerge(Json.obj("ok" -> true.asJson, "revealed" -> true.asJson)))
                          case code =>
                            Left(s"opener-failed: file-manager opener exited with code $code (${argv.mkString(" ")})")
                        }
          }
      }

  end handle
end RevealPathAction
