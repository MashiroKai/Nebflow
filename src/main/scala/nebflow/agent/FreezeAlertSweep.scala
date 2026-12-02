package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.AgentRuntimePort
import nebflow.core.delegate.{DelegateFreeze, DelegateRegistry, FreezeNotice}
import nebflow.core.mail.SessionMailbox
import nebflow.shared.{Defaults, HealthState, NebflowLogger}

/**
 * FreezeAlertSweep —— 冻结的**面板面 + 引擎自愈面 + 聚合告警面**（冻结通知策略批
 * 2026-11-05，作者令两连：10:23「然后frozen这种可恢复的，不需要通知，」＋ 10:36
 * 「…由于provider 故障，都不需要向上通知，冻结等待恢复就行。然后在面板显示，这个
 * 是需要用户去处理的，我们引擎要做的就行检测恢复了能接着工作。所以不需要向上汇报。
 * 因为provider 故障上级也基本死了，汇报给上级没用。」）。
 *
 * 挂在 `FreezeScheduler` 的既有 30s 拍上（**零新增定时器**），四腿：
 *
 *   ① [[digestTick]] —— **面板显形**：读 registry 冻结记录 → `delegateFreezeDigest`
 *      帧（「N 条已冻结（可唤醒）」+ 原因码 + 自动续跑次数）。签名不变不重发。
 *   ② [[autoResumeTick]] —— **引擎自己检测恢复了能接着工作**：provider 故障族的冻结，
 *      按 `ProviderHealthPort` 的既有健康读数（后台探针链的结果，**零真实调用**，
 *      不靠反复真调用烧额度）判定「供应商又服务了」⇒ 走 [[DelegateWakeLeg]] 续跑
 *      同一会话（续在检查点、已完成的不重做）。次数上限
 *      `Defaults.DelegateFreezeAutoResumeMax`、间隔按
 *      `Defaults.DelegateFreezeAutoResumeBackoffMs` 递增（防「恢复一点→又冻→又续」
 *      抖动）。**不发任何通知**，只更新面板。
 *   ③ [[alertTick]] —— **只在需要人时发一条**：确定性缺陷（tool/engine）或 provider
 *      故障族的自动续跑次数**用尽** ⇒ 按父会话聚合成**一条**告警（去重键 = 父会话 +
 *      分类 + 冻结 id 集）。provider 故障族的正常冻结由 ④ 的回执面必达（见下），
 *      本腿不再额外逐条推（监督回执批 2026-11-29 收窄——「零向上投递」旧令被作者令
 *      「这种静默失败没通知你是不可接受的」显式推翻，但聚合合并窗与去重原样保留）。
 *   ④ [[receiptTick]] —— **监督回执补投**（持久投递义务扫描）：转移现场回执未入箱
 *      的在冻记录逐条补投（per-event 身份幂等；陈旧标记跳过）。
 *
 * 纪律：全链 fail-soft（扫描器必须活着）；唤醒腿不消耗 supervisor 重启预算
 * （走 `UserInput` / `wakeFrozen`，不发 `RestartAgent`）。
 */
object FreezeAlertSweep:

  private val logger = NebflowLogger.forName("nebflow.agent.freeze-alert-sweep")

  /** 上一次广播的统计签名（不变则不重发，避免 30s 拍刷屏）。 */
  @volatile private var lastDigestSig: String = ""

  /** 冻结记录读数（blocking 读盘；失败保留上一摘要并上报日志）。 */
  private def records(): IO[List[DelegateRegistry.Record]] =
    IO.blocking(DelegateRegistry.list()).handleErrorWith { e =>
      logger.warn(s"[freeze-alert-sweep] registry read failed: ${e.getMessage}") *> IO.raiseError(e)
    }

  /** 统计签名（用于「只在变化时广播」）。 */
  private def signature(d: FreezeNotice.Digest): String =
    d.items
      .map(i =>
        s"${i.delegateId}:${i.reason}:${i.tier}:${i.frozenSince}:${i.autoResumes}:${i.parentSessionId}:${i.title}:${i.detail}"
      )
      .sorted
      .mkString("|")

  // ── ① 面板显形 ──────────────────────────────────────────────────────────

  /** 算一波 digest，变化则推 `delegateFreezeDigest` 帧（冻结发生点也调本方法）。 */
  private val digestInFlight = new java.util.concurrent.atomic.AtomicBoolean(false)

  def digestTick(resources: AgentRuntimePort, wsSend: Option[Json => IO[Unit]]): IO[Unit] =
    if !Defaults.DelegateFreezeEnabled || wsSend.isEmpty then IO.unit
    else
      IO(digestInFlight.compareAndSet(false, true)).bracket { acquired =>
        if !acquired then IO.unit
        else
          records()
            .flatMap { recs =>
              val d = FreezeNotice.fullDigest(recs, System.currentTimeMillis())
              val sig = signature(d)
              if sig == lastDigestSig then IO.unit
              else wsSend.get(FreezeNotice.digestJson(d)).flatTap(_ => IO { lastDigestSig = sig })
            }
            .handleErrorWith(e => logger.warn(s"[freeze-alert-sweep] digest frame failed: ${e.getMessage}"))
      } { acquired => if acquired then IO(digestInFlight.set(false)) else IO.unit }

  // ── ② 引擎自愈：探测到 provider 恢复 ⇒ 自动续跑 ─────────────────────────

  /**
   * provider 是否**又服务了**（轻量读健康快照——后台探针链每 `ProbeIntervalSec` 探测
   * Down 候选并 markUp，本判据零真实调用、零额度消耗）。
   *
   * 判据（provider 故障降噪批 2026-11-05 修正，**这就是 fallback 那条旧缺陷的根因**）：
   * **只要链上还有一个候选不是 Down，就算「有 provider 在服务」**——空表（引擎从未
   * 判过谁死）= 可用；表里**存在**至少一个非 Down 项 = 可用。旧判据是「表里一条
   * Down 都不许有」，于是一个**无关模型**的 Down（例如 kimi 403 无订阅）会把
   * **全部**冻结批永久压住：cmdcode 明明可用，被冻结的批却永远等不到自动续跑 ——
   * 作者面看到的正是「fallback 队列里明明有可用模型，却报所有模型不可用并冻结」。
   *
   * 语义边界：不保证 D**这个 delegate 自己那条链**的首选模型可用——唤醒后若首选仍不
   * 服务，`Fallback` 会自己换链（这是既有能力），真全灭时它会再冻一次，被
   * [[FreezeNotice.episodeOf]] 归进**同一轮**冻结（退避继续、时限继续累计），不会
   * 变成无限快速重试。
   */
  def providerServing(resources: AgentRuntimePort): IO[Boolean] =
    resources.healthMonitor.getStates
      .map { states =>
        states.isEmpty || states.values.exists {
          case _: HealthState.Down => false
          case _ => true
        }
      }
      .handleErrorWith { e =>
        logger
          .warn(s"[freeze-alert-sweep] health read failed, assuming serving: ${e.getMessage}")
          .as(true)
      }

  /** 健康读数摘要（日志用：down / up 各几，方便复盘「为什么续跑了/为什么没续」）。 */
  private def healthSummary(resources: AgentRuntimePort): IO[String] =
    resources.healthMonitor.getStates
      .map { states =>
        val down = states.count { case (_, _: HealthState.Down) => true; case _ => false }
        s"down=$down up=${states.size - down}"
      }
      .handleErrorWith(_ => IO.pure("down=? up=?"))

  /**
   * 「这一拍该不该为这条冻结去尝试续跑」（纯函数，判据单点）：健康表说服务了 ⇒ 可以；
   * 健康表说还没恢复但**本轮冻结已超过健康表容忍窗**（
   * [[Defaults.DelegateFreezeAutoResumeForceAfterMs]]，缺省 10 分钟）⇒ **也可以**
   * ——健康表只许延迟续跑，不许无限期压住（见该参数的动因注释：健康表根本不知道
   * 「从未被探过的健康候选」，旧判据因此把有可用模型的冻结批永久压死）。
   */
  def shouldAttemptResume(serving: Boolean, episodeAgeMs: Long): Boolean =
    serving || episodeAgeMs >= Defaults.DelegateFreezeAutoResumeForceAfterMs

  /**
   * Only known temporary failures may consume the bounded automatic budget.
   * Unknown and configuration failures remain available for manual recovery.
   * The family is matched on the detail **with the diagnostic prefix stripped**
   * (`errorType=Timeout` carries the literal "timeout" — it must never nominate
   * the family on the message's behalf, or an engine-fault freeze would be
   * auto-resumed as if it were a transient connect timeout).
   */
  private[agent] def automaticRecoveryAllowed(detail: String, attempts: Int): Boolean =
    import nebflow.core.delegate.ProviderFault
    val temporary = Set(
      ProviderFault.Family.Upstream5xx,
      ProviderFault.Family.ConnectTimeout,
      ProviderFault.Family.RateLimited
    )
    attempts < Defaults.DelegateFreezeAutoResumeMax &&
    ProviderFault.familyOf(DelegateFreeze.stripTriggerDiagnosis(detail)).exists(temporary.contains)

  def autoResumeTick(resources: AgentRuntimePort, wsSend: Option[Json => IO[Unit]]): IO[Unit] =
    if !Defaults.DelegateFreezeEnabled || !Defaults.DelegateFreezeAutoResume then IO.unit
    else
      providerServing(resources).flatMap { serving =>
        records().flatMap { recs =>
          val now = System.currentTimeMillis()
          FreezeNotice
            .itemsOf(recs, now, windowMs = 0L)
            .filter(_.infra)
            .filter(i => automaticRecoveryAllowed(i.detail, i.autoResumes))
            .filter(i => FreezeNotice.autoResumeDue(i.frozenSince, now, i.autoResumes))
            .filter { i =>
              val age = FreezeNotice.episodeAgeMs(i.delegateId, i.frozenSince, now)
              shouldAttemptResume(serving, age) || {
                logger.debug(
                  s"[freeze-alert-sweep] auto-resume deferred for ${i.delegateId}: " +
                    s"health table still has a Down entry and the episode is only ${age / 1000}s old"
                )
                false
              }
            }
            .traverse_ { item =>
              val attempt = FreezeNotice.recordAutoResume(item.delegateId, item.frozenSince, now)
              healthSummary(resources).flatMap { h =>
                logger.info(
                  s"[freeze-alert-sweep] auto-resume #$attempt for ${item.delegateId} " +
                    s"(reason=${item.reason}, frozen ${item.ageMs / 1000}s, episode " +
                    s"${FreezeNotice.episodeAgeMs(item.delegateId, item.frozenSince, now) / 1000}s, $h) " +
                    "— no notification, panel only"
                )
              } *>
                DelegateWakeLeg
                  .wake(resources, wsSend, item.delegateId, "", via = "self-heal")
                  .flatMap { res =>
                    wsSend.fold(IO.unit) { send =>
                      send(
                        Json.obj(
                          "type" -> "delegateWakeResult".asJson,
                          "ok" -> res.isRight.asJson,
                          "sessionId" -> item.delegateId.asJson,
                          "mode" -> "self-heal".asJson,
                          "autoResumeAttempt" -> attempt.asJson,
                          "message" -> res
                            .fold(
                              r => s"auto-resume attempt $attempt did not land: $r (record + transcript kept)",
                              m => s"auto-resume attempt $attempt: resumed ($m)"
                            )
                            .asJson
                        )
                      ).handleErrorWith(_ => IO.unit)
                    } *>
                      res.fold(
                        r =>
                          logger.warn(
                            s"[freeze-alert-sweep] auto-resume #$attempt failed for ${item.delegateId}: $r" +
                              (if FreezeNotice.escalateDue(item.delegateId, item.frozenSince, now) then
                                 " — past the escalation horizon, one aggregated alert will follow"
                               else " — still inside the horizon, retrying at the capped gap")
                          ),
                        m => logger.info(s"[freeze-alert-sweep] auto-resume #$attempt woke ${item.delegateId} ($m)")
                      )
                  }
                  .handleErrorWith(e =>
                    logger.warn(s"[freeze-alert-sweep] auto-resume error for ${item.delegateId}: ${e.getMessage}")
                  )
            }
        }
      }

  // ── ③ 聚合告警（只在需要人时）────────────────────────────────────────────

  /**
   * 告警一拍（provider 冻结告警合并窗批 2026-11-05 19:08）：
   *
   *   ① **读全量在冻集**（[[FreezeNotice.fullDigest]]，窗口 0）——旧实现读面板波窗
   *      （10 分钟），导致「冻过 10 分钟」的条目从候选里消失，而升级判据是「≥30 分钟」
   *      ⇒ 时限永远触发不了；
   *   ② 每拍先把「本轮类型台账」累积一次（[[FreezeNotice.trackWave]]：谁在冻、谁已自动
   *      恢复、首次—末次时间跨度），汇报才能一眼读出「影响几个会话 / 已恢复几个 / 还
   *      需要人工吗」；
   *   ③ 计划（[[FreezeNotice.planAlerts]]）按**错误类型**归并：provider 族一类型一条，
   *      确定性缺陷按父会话一批一条且即时；
   *   ④ 认领（[[FreezeNotice.claimAlert]]）的冷却 = 该条告警自己的窗口：provider 族 =
   *      30 分钟合并窗（tumbling 滚动，同类每窗最多一条；窗内新增同类只并入，不另发），
   *      缺陷族 = 同批去重（新缺陷 id 变了立刻发）。
   *
   * 静默总闸关（回滚）时本腿旁路。
   */
  def alertTick(resources: AgentRuntimePort): IO[Unit] =
    if !Defaults.DelegateFreezeEnabled || !Defaults.DelegateFreezeSilence then IO.unit
    else
      records().flatMap { recs =>
        val now = System.currentTimeMillis()
        val digest = FreezeNotice.fullDigest(recs, now)
        IO(FreezeNotice.trackWave(digest.items, now)) *>
          // 必须 `IO(planAlerts(...))`：`planAlerts` 是纯函数，直接写在 `*>` 右侧会在**构造**
          // IO 时就求值（那一刻 trackWave 还没跑），汇报会读到上一拍的窗口读数。
          IO(FreezeNotice.planAlerts(digest)).flatMap(_.traverse_ { alert =>
            if !FreezeNotice.claimAlert(alert.key, now, alert.rearmMs) then IO.unit
            else
              // provider 族：发出即滚动窗口（tumbling 重锚在「此刻」，下一窗重新计数）。
              (if alert.deterministic then IO.unit
               else IO(FreezeNotice.rollWindow(alert.family, now, alert.items))) *>
                MailboxProducer
                  .deliver(
                    resources,
                    alert.parentSessionId,
                    FreezeNotice.alertEvent(alert),
                    identity = alert.identity,
                    kind = "delegate-freeze-alert",
                    coalesce = false,
                    producer = "freeze-alert-sweep"
                  )
                  .flatMap { r =>
                    logger.info(
                      s"[freeze-alert-sweep] ONE `$alert.family` digest for ${alert.items.size} frozen delegate(s) " +
                        s"(affected ${alert.window.affected}, still frozen ${alert.window.stillFrozen}, " +
                        s"auto-recovered ${alert.window.recoveredCount}, span ${alert.window.spanMs / 1000}s) " +
                        s"→ parent ${alert.parentSessionId} (${alert.ids.mkString(", ")}) result=$r"
                    )
                  }
                  .handleErrorWith(e =>
                    logger.warn(
                      s"[freeze-alert-sweep] alert delivery failed for ${alert.parentSessionId}: ${e.getMessage}"
                    )
                  )
          })
      }

  // ── ④ 监督回执补投（持久投递义务扫描；监督回执批 2026-11-29）────────────
  //
  // 作者令「三个会话都已冻结。 这种静默失败 没通知你的是不可接受的，不满足我们的
  // actor设计思想」：冻结回执若在转移现场没能入箱（父暂不可达 / 监督者投递腿崩溃）
  // ——registry 四槽（frozenSince/frozenReason/frozenDetail/frozenTrigger）= **持久
  // 投递义务台账**：本腿每拍扫在冻记录，凡缺回执的逐条补投。与转移现场同一 per-event
  // 身份（`frozen-<id>-<frozenAt>`）⇒ 邮箱幂等 + 墓碑为凭（同事件重试不刷屏）；
  // 新冻结 = 新 frozenAt = 新身份 = 独立回执（不并入旧告警、不吞新事件）。
  //
  // 与 #3444（候选 254dba34b）同门：**陈旧冻结标记**（[[DelegateFreeze.frozenMarkerStale]]
  // ——当前轮已结算 / 标记属更早一轮）一律跳过——绝不对已结算旧轮补通知刷屏（13 条
  // 现场里 9 条已结算旧轮的历史教训），也绝不抑制真实新冻结（标记新鲜才补）。
  //
  // 静默总闸**不**旁路本腿：转移必达是硬门，总闸只关聚合告警腿（见 Defaults 文档）。
  def receiptTick(resources: AgentRuntimePort): IO[Unit] =
    if !Defaults.DelegateFreezeEnabled then IO.unit
    else
      records().flatMap { recs =>
        val frozen = recs.filter(_.frozenSince.isDefined)
        frozen.traverse_ { rec =>
          val at = rec.frozenSince.getOrElse(0L)
          val parent = rec.parentSessionId
          if at <= 0L || parent.trim.isEmpty then IO.unit
          else
            IO(nebflow.core.delegate.DelegateRoundLedger.currentRound(rec.id))
              .handleError(_ => None)
              .flatMap { round =>
                if DelegateFreeze.frozenMarkerStale(rec, round) then IO.unit
                else
                  val identity = DelegateFreeze.receiptIdentity(rec.id, at)
                  val onDisk = SessionMailbox
                    .deliveredContains(parent, Set(identity))
                    .map(_.nonEmpty)
                    .handleError(_ => false)
                  val inFlight = IO {
                    SessionMailbox.scanPendingSync(parent).exists(_.identity == identity) ||
                    SessionMailbox.scanTakenSync(parent).exists(_.identity == identity)
                  }.handleError(_ => false)
                  onDisk.flatMap { delivered =>
                    if delivered then IO.unit
                    else
                      inFlight.flatMap { queued =>
                        if queued then IO.unit
                        else
                          // #3455 时点验收：补投件带 backlog 横幅 + deliveryMode=backlog
                          // ——旧事件欠账绝不能读成当前批次的新故障（事件时刻以
                          // frozenAt 锚明示）。
                          val ev0 = DelegateFreeze.receiptEvent(
                            delegateId = rec.id,
                            description = Option(rec.title).getOrElse(""),
                            reason = DelegateFreeze.parse(rec.frozenReason.getOrElse("")),
                            detail = rec.frozenDetail.getOrElse(""),
                            workspace = rec.worktree.getOrElse(rec.cwd),
                            frozenAt = at,
                            parentSessionId = parent,
                            tense = "frozen"
                          )
                          val ev = ev0.copy(
                            payload = s"${DelegateFreeze.backlogBanner(rec.id, at)}\n\n${ev0.payload}",
                            metadata = ev0.metadata.add("deliveryMode", io.circe.Json.fromString("backlog"))
                          )
                          // llm-silent-recovery 批（2026-12-02 作者设计令 00:43 · 设计差距表
                          // #4 收口第二刀）：静默族（llm-failure / cancelled-by-quota）欠账
                          // **不补投**（零向上，与转移腿同口径）；台账不清 = 冻结窗真态
                          // （静默自恢复仍在途），恢复腿清槽后本腿自然停拍——不计失败、
                          // 不 WARN 刷屏，只留 debug 计数。
                          val silentRec = DelegateFreeze
                            .parse(rec.frozenReason.getOrElse(""))
                            .exists(r =>
                              FreezeNotice.tierOfReason(r, rec.frozenDetail.getOrElse("")) ==
                                FreezeNotice.Tier.Silent
                            )
                          if silentRec then
                            logger.debug(
                              s"[freeze-alert-sweep] silent-family receipt ${rec.id} stays off the parent session (suppressed; silent auto-recovery in flight keeps the obligation)"
                            )
                          else
                            // 走生产者单点（在场判定 + mailOnce 幂等 + 就地重试 + 门铃）：
                            // 父暂不可达 ⇒ Failed = 义务仍挂（registry 台账不清），下拍再来。
                            MailboxProducer
                              .deliver(
                                resources,
                                parent,
                                ev,
                                identity = identity,
                                kind = "delegate-frozen",
                                coalesce = false,
                                producer = "freeze-alert-sweep"
                              )
                              .flatMap {
                                case SessionMailbox.MailResult.Enqueued(_) =>
                                  logger.info(
                                    s"[freeze-alert-sweep] supervision receipt back-delivered for ${rec.id} " +
                                      s"(frozenAt=$at; missed at transition) → $parent"
                                  )
                                case SessionMailbox.MailResult.AlreadyPresent => IO.unit
                                case SessionMailbox.MailResult.Failed(why) =>
                                  logger.warn(
                                    s"[freeze-alert-sweep] supervision receipt back-delivery still pending for ${rec.id}: $why (delivery obligation stays)"
                                  )
                                case _ => IO.unit
                              }
                      }
                  }
              }
              .handleErrorWith(e =>
                logger.warn(s"[freeze-alert-sweep] receipt tick leg failed for ${rec.id}: ${e.getMessage}")
              )
        }
      }

  /** 一拍五腿（挂 `FreezeScheduler` 的既有 30s 拍；⑤ = frozen-auto-wake 批 2026-12-01）。 */
  def run(resources: AgentRuntimePort, wsSend: Option[Json => IO[Unit]] = None): IO[Unit] =
    episodeTick(resources)
      .handleErrorWith(e => logger.warn(s"[freeze-alert-sweep] episode tick failed: ${e.getMessage}"))
      .flatMap(_ => digestTick(resources, wsSend))
      .handleErrorWith(e => logger.warn(s"[freeze-alert-sweep] digest tick failed: ${e.getMessage}"))
      .flatMap(_ => autoResumeTick(resources, wsSend))
      .handleErrorWith(e => logger.warn(s"[freeze-alert-sweep] auto-resume tick failed: ${e.getMessage}"))
      .flatMap(_ => alertTick(resources))
      .handleErrorWith(e => logger.warn(s"[freeze-alert-sweep] alert tick failed: ${e.getMessage}"))
      .flatMap(_ => receiptTick(resources))
      .handleErrorWith(e => logger.warn(s"[freeze-alert-sweep] receipt tick failed: ${e.getMessage}"))
      // frozen-auto-wake 批：配置指纹轮询 + model-unavailable 冻结的错峰自动唤醒
      // （手改 agent.json 无进程内事件，磁盘指纹是唯一可靠检测面；30s 拍即可，
      // 对比改前「永不唤醒」）。全链 fail-soft 在 FrozenAutoWake.tickAndDrain 内。
      .flatMap(_ => FrozenAutoWake.tickAndDrain(resources, wsSend))
      .handleErrorWith(e => logger.warn(s"[freeze-alert-sweep] auto-wake tick failed: ${e.getMessage}"))

  /**
   * 冻结轮次收口：退出冻结态的 delegate 从轮次台账清账（provider 故障降噪批）。
   * 只在**连续冻结**期间累计退避次数与升级时限；唤醒成功后又因同一波故障再冻 =
   * 同一轮（时限继续），真恢复了才是新的一轮。
   */
  def episodeTick(resources: AgentRuntimePort): IO[Unit] =
    if !Defaults.DelegateFreezeEnabled then IO.unit
    else
      records().map { recs =>
        val active = recs.filter(_.frozenSince.isDefined).map(_.id).toSet
        FreezeNotice.endEpisodes(active)
      }

  /** 测试复位（进程内签名）。 */
  def resetForTest(): Unit =
    lastDigestSig = ""

end FreezeAlertSweep
