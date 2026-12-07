package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import nebflow.actor.{ActorRef, AgentCommand, RootAgentIdentity}
import nebflow.core.{ResumeHandoff, SessionStore}
import nebflow.shared.{Defaults, Message, NebflowLogger, SessionMeta}

/**
 * RootSessionRevival —— root 会话 boot **续跑腿**（热重启恢复批 2026-12-01，作者令
 * 2026-11-30 22:57「回到 9.19 那套直接重启 + 断点续跑（传回最后一轮工具调用结果）」；
 * 23:19 口径＝原机制原样保留、只加开关决定由谁触发）。9.19 的复活/续跑机器只接在
 * delegate 轨（`DelegateRevival` / `BackoffSupervisor` / `DelegateWakeLeg`），root
 * 会话被打断就只是断了——引擎重启后要人叫一声才续。本件把 `ResumeHandoff` 的**同一
 * 载荷**接到 root 会话 boot 恢复上：模型看到的最后一条消息是**工具边界**（那次调用的
 * tool_result），不是一条系统提示——无感续跑。
 *
 * == root「在飞」定义（本批交付的定义面；机械可求值、零启发式）==
 *
 *   **会话转录末轮含未配对的工具调用** —— 转录最后一条 assistant 消息里的 `tool_use`
 *   没有任何 `tool_result` 配对（`[[ResumeHandoff.plan]]` 的 `atToolBoundary=true`
 *   形态，即悬挂调用恰在转录尾部）。
 *
 * 为什么这个判据**恰好**等于「引擎死在回合中途」：
 *  - 回合内的持久化发生在**工具批边界**（`persistIfSession`）——落盘形态永远是已配对
 *    的（assistant(tool_use) + user(tool_results) 同批写）；死在工具执行中途 = 该批
 *    未持久化，盘上是上一批边界（已配对）。
 *  - 唯一会把**未配对** tool_use 落盘的路径：AskHost 类阻塞调用阻塞期的显式落盘
 *    （`AgentSessionExecution` AskHost 持久化腿）与进程在批边界持久化前后瞬间死亡。
 *    ⇒ 盘上「末轮悬挂工具调用」⇔「进程死时该回合确实在飞」。
 *  - **不误伤手动中断**：用户手动 Interrupt 的取消点永远在批边界持久化之前 ⇒ 盘上
 *    状态是已配对的旧形态 ⇒ 判据天然不命中（无需中断墓碑）。
 *
 * 不在飞的形态（零触碰）：末轮是纯文本 assistant（回合已收尾）/ 末轮是 user（回合
 * 未开始——含「用户消息刚落、模型首响应前」的窄窗，本批不覆盖，见候选说明未做项）/
 * 悬挂在**中段**（旧格式会话已被文本提示续过——`ResumeHandoff` 的 mid-history 形态，
 * 不是本轮在飞）。
 *
 * == 动作（镜像 `DelegateRevival.reviveImpl` 的 root 版，同一注入单点）==
 * boot 期扫索引里的 Nebula root 会话（`SessionStore.listSessionsByAgent`——delegate
 * 会话不进索引，天然零重叠）→ 命中在飞判据 → 经调用方注入的 `ensureRootAgent`（WS
 * 路由的**唯一** root spawn 点，单飞、录屏 wsSend、InteractionHub 注册全复用）起活体
 * → 注入 `[[ResumeHandoff.userInput]]`（source="resume"；ActorIdle 对该形态有专门的
 * 「先落盘再开轮」腿）。资格闸与 delegate 腿同款：`recoverableAskHostOnly`（未知工具
 * 结局 ⇒ 不续，留人工）、年龄预算、单 boot 上限、kill-switch、手动闸联动。
 */
object RootSessionRevival:

  private val logger = NebflowLogger.forName("nebflow.agent.root-resume")

  /** 注入面（GatewayMain 装配点传入；ensureRootAgent = WebSocketRoutes 的唯一 root spawn 点）。 */
  final case class Deps(
    sessionStore: SessionStore,
    /** 起活体（幂等单飞；返回的 ref 接收续跑注入）。 */
    ensureRootAgent: String => IO[ActorRef[AgentCommand]]
  )

  /**
   * **在飞判读**（纯函数；spec 直驱）。Some(plan) = 在飞（末轮悬挂工具调用，走无感
   * 注入）；None = 不在飞（零触碰）。用 [[ResumeHandoff.plan]] 单点判，不自写第二份
   * 悬挂判定。中段悬挂（`repairedMidHistory > 0`）不算在飞——那是旧格式会话已被文本
   * 续过的形态，本腿不重演注入。
   */
  def inFlightPlan(transcript: List[Message]): Option[ResumeHandoff.Plan] =
    if transcript.isEmpty then None
    else
      val p = ResumeHandoff.plan(transcript, ResumeHandoff.Cause.EngineRestart)
      if p.atToolBoundary && p.pending.nonEmpty && p.repairedMidHistory == 0 then Some(p)
      else None

  /**
   * 扫描：索引里的 Nebula root 会话 → 命中在飞判据 + 资格闸（AskHost 可恢复性、年龄
   * 预算、单 boot 上限）。返回 (sessionId, plan) 列表（新者优先，超上限截断）。
   */
  def candidates(deps: Deps, nowMs: Long): IO[List[(String, ResumeHandoff.Plan)]] =
    deps.sessionStore.listSessionsByAgent(RootAgentIdentity.Name).flatMap { sessions =>
      val fresh = sessions
        .filter(meta => nowMs - meta.updatedAt <= Defaults.RootResumeMaxAgeMs)
        .take(Defaults.RootResumeBootCap * 4) // 读盘上限（先按新到旧粗截，资格闸后再收口）
      fresh
        .traverse { meta =>
          deps.sessionStore.loadMessagesForSession(meta.id).flatMap { transcript =>
            inFlightPlan(transcript) match
              case None => IO.pure(None)
              case Some(plan) =>
                // 与 delegate 腿同款资格闸：未知工具结局（AskHost 等待者不在/不可恢复）
                // ⇒ 不自动续（留人工审），RECOVERY_UNVERIFIED 同语义。
                ResumeHandoff.recoverableAskHostOnly(meta.id, transcript).flatMap {
                  case true => IO.pure(Some((meta.id, plan, meta)))
                  case false =>
                    logger
                      .warn(
                        s"[root-resume] ${meta.id} has an unresolved tool outcome (RECOVERY_UNVERIFIED) — not auto-resumed; review manually"
                      )
                      .as(None: Option[(String, ResumeHandoff.Plan, SessionMeta)])
                }
          }
        }
        .map { hits =>
          hits.flatten
            .sortBy(-_._3.updatedAt)
            .take(Defaults.RootResumeBootCap)
            .map { case (id, plan, _) => (id, plan) }
        }
    }

  /**
   * boot 续跑主腿（GatewayMain 装配点调用；幂等性由调用方 once-guard 保证）。返回
   * 已续跑的会话 id 列表（boot 汇总行/验收读数）。fail-soft：单会话注入失败只 WARN，
   * 不拖垮其余（delegate `reviveAll` 同款纪律）。
   */
  def resumeAll(deps: Deps): IO[List[String]] =
    if !Defaults.RootResumeEnabled then IO.pure(Nil)
    else if Defaults.RestartRecoveryManual then
      logger
        .info(
          "[root-resume] manual recovery gate is on (nebflow.startup.recovery.manual=true) — root sessions are NOT auto-resumed; the user's next message resumes them"
        )
        .as(Nil)
    else
      candidates(deps, nowMs = System.currentTimeMillis()).flatMap { found =>
        if found.isEmpty then IO.pure(Nil)
        else
          logger
            .info(
              s"[root-resume] ${found.size} interrupted root session(s) detected: ${found.map(_._1).mkString(", ")} — resuming from the disk breakpoint (ResumeHandoff payload)"
            )
            *> found.traverse { case (sid, plan) =>
              deps
                .ensureRootAgent(sid)
                .flatMap { ref =>
                  // logPlan 是纯 Unit（fail-soft 审计行）——IO 化后串接
                  IO(ResumeHandoff.logPlan(sid, plan, ResumeHandoff.Cause.EngineRestart)) *>
                    (ref ! ResumeHandoff.userInput(plan)).as(sid)
                }
                .handleErrorWith(e =>
                  logger
                    .warn(s"[root-resume] resume failed for $sid (session left for manual continue): ${e.getMessage}")
                    .as(sid)
                )
            }
      }

  /** 汇总一行（boot 日志；机械可核）。 */
  def summary(resumed: List[String]): String =
    if resumed.isEmpty then "root resume: no interrupted root session"
    else s"root resume: ${resumed.size} session(s) auto-continued (${resumed.mkString(",")})"
end RootSessionRevival
