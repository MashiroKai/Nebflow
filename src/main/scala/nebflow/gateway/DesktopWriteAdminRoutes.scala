package nebflow.gateway

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.desktop.DesktopWriteGate
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*

/* ═══════════════════════════════════════════════════════════════════════════
 * cu-stage2（2026-12-02）· CU 写类管理面（P2 长尾：急停钮／解锁／会话计数面板）
 *
 * 选型真源：设计稿 §四④「急停面＝作者侧一键……面板会话行提供写类急停钮」＋
 * 「超限会话写类全停，需作者在面板解锁」＋第一阶段报告 §八未做项 1/2/4。
 * 判定单点在 DesktopWriteGate.KillSwitch（卡之前、熔断之前；两处判定点接入：
 * DesktopWriteTools.guarded 与 AgentSessionExecution.desktopWritePreCardDecision）。
 *
 * 三臂（全部 withAuth——作者侧管理面，与设置页同门）：
 *   GET  /api/desktop-write/status  → 开关态＋急停态＋每会话熔断快照（计数面板数据源）
 *   POST /api/desktop-write/kill    → {scope:"all"} | {scope:"session",session:"<id>"}
 *   POST /api/desktop-write/unlock  → {scope:"all"}（解除全局冻结）|
 *                                     {scope:"session",session:"<id>"}（解除会话停手＋清熔断计数）
 * 每次动作落 nebflow.audit 一行（event=desktopWriteAdmin）。
 * 纯读/纯内存态：零数据根写盘（写类全局开关的解锁走既有 PATCH /api/config 面，
 * 前端面板翻转 desktop.write.enabled 复用设置页同一条已审计链，本面零新增写盘路径）。
 * ═══════════════════════════════════════════════════════════════════════════ */
private[gateway] object DesktopWriteAdminRoutes:

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.*
    HttpRoutes.of[IO] {

      // 会话计数面板/急停钮的数据源（只读；含开关态、全局/会话急停态、每会话熔断快照）。
      case req @ GET -> Root / "desktop-write" / "status" =>
        withAuth(req) {
          DesktopWriteGate.writeEnabled.flatMap(enabled => Ok(statusJson(enabled)))
        }

      // 作者侧急停：全局一键冻结 / 会话行停手。幂等（重复 kill 同档无副作用）。
      case req @ POST -> Root / "desktop-write" / "kill" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val scope = body.hcursor.downField("scope").as[String].getOrElse("")
            val session = body.hcursor.downField("session").as[String].getOrElse("").trim
            scope match
              case "all" =>
                DesktopWriteGate.KillSwitch.stopAll()
                audit("kill", "all", "")
                Ok(resultJson("kill", "all"))
              case "session" if session.nonEmpty =>
                DesktopWriteGate.KillSwitch.stopSession(session)
                audit("kill", "session", session)
                Ok(resultJson("kill", "session"))
              case _ =>
                BadRequest(Json.obj("error" -> "`scope` must be `all` or `session` (with `session` id)".asJson))
          }
        }

      // 作者侧解锁：解除全局冻结 / 解除会话停手（顺带清该会话熔断计数——「超限会话
      // 写类全停，需作者在面板解锁」语义）。幂等。
      case req @ POST -> Root / "desktop-write" / "unlock" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val scope = body.hcursor.downField("scope").as[String].getOrElse("")
            val session = body.hcursor.downField("session").as[String].getOrElse("").trim
            scope match
              case "all" =>
                DesktopWriteGate.KillSwitch.resumeAll()
                audit("unlock", "all", "")
                Ok(resultJson("unlock", "all"))
              case "session" if session.nonEmpty =>
                DesktopWriteGate.KillSwitch.resumeSession(session)
                DesktopWriteGate.DesktopWriteBreaker.clear(session)
                audit("unlock", "session", session)
                Ok(resultJson("unlock", "session"))
              case _ =>
                BadRequest(Json.obj("error" -> "`scope` must be `all` or `session` (with `session` id)".asJson))
          }
        }

      // 作者侧全部放行模式（默认关）：显式开启/关闭全局或会话级全部放行。幂等。
      case req @ POST -> Root / "desktop-write" / "allow-all" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val scope = body.hcursor.downField("scope").as[String].getOrElse("")
            val session = body.hcursor.downField("session").as[String].getOrElse("").trim
            val enabled = body.hcursor.downField("enabled").as[Boolean].getOrElse(true)
            val action = if enabled then "allow-all" else "disallow-all"
            scope match
              case "all" =>
                if enabled then DesktopWriteGate.AllowAll.enableAll() else DesktopWriteGate.AllowAll.disableAll()
                audit(action, "all", "")
                Ok(resultJson(action, "all"))
              case "session" if session.nonEmpty =>
                if enabled then DesktopWriteGate.AllowAll.enableSession(session)
                else DesktopWriteGate.AllowAll.disableSession(session)
                audit(action, "session", session)
                Ok(resultJson(action, "session"))
              case _ =>
                BadRequest(Json.obj("error" -> "`scope` must be `all` or `session` (with `session` id)".asJson))
          }
        }

    }
  end routes

  /** 状态载荷（纯函数，spec 直读）：含开关态、急停态、全部放行态、每会话熔断快照。 */
  private[gateway] def statusJson(enabled: Boolean): Json =
    val sessions = DesktopWriteGate.DesktopWriteBreaker.snapshotAll.map { (id, s) =>
      Json.obj(
        "session" -> id.asJson,
        "approved" -> s.approved.asJson,
        "limit" -> DesktopWriteGate.SessionLimit.asJson,
        "consecFail" -> s.consecFail.asJson,
        "consecFailLimit" -> DesktopWriteGate.ConsecutiveFailureLimit.asJson,
        "pausedForSec" -> DesktopWriteGate.DesktopWriteBreaker.pauseRemainingSec(id).asJson,
        "stopped" -> DesktopWriteGate.KillSwitch.isStopped(id).asJson,
        "allowAll" -> DesktopWriteGate.AllowAll.isSessionAllowed(id).asJson
      )
    }
    Json.obj(
      "enabled" -> enabled.asJson,
      "killAll" -> DesktopWriteGate.KillSwitch.isAll.asJson,
      "allowAll" -> DesktopWriteGate.AllowAll.isAll.asJson,
      "stoppedSessions" -> DesktopWriteGate.KillSwitch.stoppedSessions.asJson,
      "allowedSessions" -> DesktopWriteGate.AllowAll.allowedSessionIds.asJson,
      "sessions" -> sessions.asJson
    )

  private def resultJson(action: String, scope: String): Json =
    Json.obj("ok" -> true.asJson, "action" -> action.asJson, "scope" -> scope.asJson)

  /** 管理动作审计行（nebflow.audit 单点；作者动作也要留痕）。 */
  private def audit(action: String, scope: String, session: String): Unit =
    nebflow.shared.NebflowLogger
      .forName("nebflow.audit")
      .info(
        s"event=desktopWriteAdmin action=$action scope=$scope${if session.isEmpty then "" else s" session=$session"} " +
          s"killAll=${DesktopWriteGate.KillSwitch.isAll} stoppedCount=${DesktopWriteGate.KillSwitch.stoppedSessions.size} " +
          s"allowAll=${DesktopWriteGate.AllowAll.isAll} allowedCount=${DesktopWriteGate.AllowAll.allowedSessionIds.size}"
      )

end DesktopWriteAdminRoutes
