package nebflow.neblink.misc

import cats.effect.IO
import io.circe.{Json, JsonObject}
import nebflow.core.project.GitGraph
import nebflow.core.xfer.EgressWhitelist
import nebflow.shared.PathUtil

/**
 * Handler for the "GitGraph" action — 远端设备只读 git 图数据采集（fix/remote-git-graph-20261206）。
 *
 * 由两条通道同表分发（与 FileTransfer / BgCancel / RevealPath 同型）：
 *   - P2P 腿：`NeblinkRoutes` /neblink/remote-exec 的 `case "GitGraph"`；
 *   - relay 腿：`NeblinkRelayTunnel.handleRelayRequestLive` 的 `case "GitGraph"`。
 *
 * == 安全面（复用既有闸，不引入任意命令执行面）==
 *   1. 已鉴权 remote-exec 通道（P2P = verifyPeerAccess；relay = 隧道会话鉴权）；
 *   2. `workspace` 必须非空且为绝对路径；
 *   3. 共享白名单闸（`EgressWhitelist.checkBrowseAccess`）：仅放行本机已注册项目根或
 *      `deviceShare.extraPaths` 内的路径，越界零执行；
 *   4. 只调用 `GitGraph.build`（只读 git 子命令白名单：rev-parse / for-each-ref / log /
 *      rev-list / merge-base）。
 */
object GitGraphAction:

  def handle(params: JsonObject): IO[Either[String, Json]] =
    val project = params("project").flatMap(_.asString).getOrElse("").trim
    val wsRaw = params("workspace").flatMap(_.asString).getOrElse("").trim
    val limit = params("limit").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(1200)
    val lanes = params("lanes").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(8)
    val heatDays = params("heatDays").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(371)

    if wsRaw.isEmpty then IO.pure(Left("GitGraph requires a non-empty 'workspace' parameter"))
    else
      val expanded = PathUtil.expandTilde(wsRaw)
      if !PathUtil.isAbsolute(expanded) then
        IO.pure(Left("GitGraph requires an absolute 'workspace' parameter"))
      else
        val wsPath = os.Path(expanded)
        EgressWhitelist.checkBrowseAccess(wsPath).flatMap {
          case Some(reason) => IO.pure(Left(reason))
          case None =>
            IO.blocking {
              Right(GitGraph.build(project, expanded, limit, lanes, heatDays))
            }
        }
  end handle
end GitGraphAction
