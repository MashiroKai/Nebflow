package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.ModelRoles
import nebflow.core.delegate.{ChainStore, DelegateFreeze, DelegateRegistry}
import nebflow.core.AgentRuntimePort
import nebflow.shared.{Defaults, NebflowLogger, PathUtil}

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * FrozenAutoWake —— **配置变更自动唤醒**（frozen-auto-wake 批 2026-12-01）。
 *
 * == 缺口（作者报障的原话事实）==
 * 引擎对 `model-unavailable`（配置失效）冻结**不自动重试**——这是 model-404-freeze
 * 批的正确设计（重试不会自己好；`FreezeAlertSweep.automaticRecoveryAllowed` 只放行
 * Upstream5xx / ConnectTimeout / RateLimited 三个临时族）。但配置**真正修好之后**
 * 也没人唤醒它：作者两次改槽位 `agents/<槽>/agent.json` 的 `model.preferred`，冻结批
 * 一个都没自动恢复，全靠派发席手动 Mail 逐个唤醒（15+）。「冻结即停，唤醒才是重试」
 * ——本件把「唤醒」的触发从人手里接到配置变更上：**配置一变，因配置失效冻结的会话
 * 就地自动唤醒一次**。
 *
 * == 触发源（一个配置指纹的三张脸）==
 *   ① 任一槽位 `agents/<槽>/agent.json` 内容变化（含 model.preferred / provider 切换）
 *      ——槽集合 = [[ModelRoles.Slots]] 的槽目录名全集；
 *   ② 提供方条目增删改 / 启用停用；
 *   ③ 提供方凭据更新（apiKey 与 ② 同在 nebflow.json 的 `llm` 段）。
 * 三者合成**一个** sha256 指纹（[[computeFingerprint]]）：任一字节变化 ⇒ 指纹必变。
 * 指纹只落 hash，绝不落原文（`llm` 段内含 apiKey）。
 *
 * == 防循环语义（作者令「每个会话对同一次配置变更只叫一次」）==
 * 会话**冻结时（首观测）**记录当时的配置指纹（锚）；只有「当前指纹 ≠ 锚」才唤醒，
 * 且唤醒尝试（无论成败）把锚翻到当前指纹——同一指纹下再冻结不重复唤醒。首次观测
 * 只记锚不唤醒（部署/重启后首见不追溯引爆存量；存量由面板「唤醒全部（模型不可用）」
 * 人工一键清账）。附加闸：同会话两次唤醒尝试最短间隔（[[Defaults.FrozenAutoWakeSameSessionGapMs]]）、
 * 单事件唤醒上限（[[Defaults.FrozenAutoWakeMaxPerEvent]]）、配置防抖
 * （[[Defaults.FrozenAutoWakeDebounceMs]]）、唤醒队列错峰
 * （[[Defaults.FrozenAutoWakeMinIntervalMs]]，中转并发差，>4 易失败）。
 *
 * == 只动 model-unavailable ==
 * 候选判据 = [[DelegateFreeze.parse]] == `Some(Reason.ModelUnavailable)`（单源，与
 * 冻结落盘同一张表）。其它原因（llm-failure / tool-failure / engine-fault /
 * cancelled-by-quota / 非 delegate 冻结族）一律不动。
 *
 * == 模型真源（补充点②的机制依据）==
 * 唤醒**不携带任何模型信息**：`SchemePolicy.ownChainOf` 每次调用现读槽位 agent.json，
 * `ModelRoles.slotChainOf` 是每 turn 现读的请求面单点——「跟随类别（默认）」（无自链）
 * 的会话唤醒后的下一回合自然解析槽位**当前**模型。自动唤醒不可能拿失效旧模型再撞
 * 一次；唤醒横幅照常由 [[DelegateWakeLeg]] 注入。
 *
 * == 挂载与可观测 ==
 * 挂 `FreezeAlertSweep.run` 的第⑤腿（FreezeScheduler 既有 30s 拍，零新增定时器；
 * 手改 agent.json 没有进程内事件，磁盘指纹轮询是唯一可靠检测面）。每次自动唤醒：
 * logger.info（sessionId / 触发源 / 前后指纹 / 结果）＋ 任务台账 note 一行
 * （`subAgentTaskStore.setDiagnostic`）＋ ChainStore `delegate-auto-wake` 审计行。
 *
 * == 分层 ==
 * agent 层：只用 `AgentRuntimePort`、core.delegate 单例与 shared——与
 * FreezeAlertSweep 同纪律。唤醒复用 [[DelegateWakeLeg]]（不花 supervisor 重启预算，
 * live=幂等 UserInput 注入 / 不 live=同 id 复活），杜绝「恢复路径两套」。
 */
object FrozenAutoWake:

  private val logger = NebflowLogger.forName("nebflow.agent.frozen-auto-wake")

  /** 面板批量钮 / 自动唤醒的 via 标记（审计行与唤醒横幅来源）。 */
  val ViaAuto: String = "auto-config-wake"
  val ViaWakeAll: String = "panel-wake-all"

  // ════════════════════════════════════════════════════════════════════════
  // 纯函数判据面（FrozenAutoWakeSpec 判红锚；零 IO、零进程态）
  // ════════════════════════════════════════════════════════════════════════

  private def sha256Hex(bytes: Array[Byte]): String =
    val d = MessageDigest.getInstance("SHA-256")
    d.update(bytes)
    d.digest().map(b => f"${b & 0xff}%02x").mkString

  private val AbsentMarker: Array[Byte] = Array[Byte]('<', 'a', 'b', 's', 'e', 'n', 't', '>')

  /**
   * 配置指纹（纯函数）：条目 = (名字, 文件字节或 None=缺席) + llm 段 canonical JSON。
   * 名字序不敏感（内部排序）；缺席 ≠ 空内容（缺席用独立标记字节）；同输入恒同 hash。
   */
  def computeFingerprint(entries: List[(String, Option[Array[Byte]])], llmSectionJson: Option[String]): String =
    val canonical = new StringBuilder("frozen-auto-wake-fp:v1")
    entries.sortBy(_._1).foreach { case (name, content) =>
      val digest = sha256Hex(content.getOrElse(AbsentMarker))
      val flag = if content.isEmpty then ";absent=1" else ""
      canonical.append(s"|slot=$name;sha256=$digest$flag")
    }
    llmSectionJson match
      case Some(section) => canonical.append(s"|llm=sha256:${sha256Hex(section.getBytes(StandardCharsets.UTF_8))}")
      case None => canonical.append("|llm=absent")
    sha256Hex(canonical.toString.getBytes(StandardCharsets.UTF_8))

  /**
   * 从 nebflow.json 原文提取 `llm` 段并 **canonical 化**（键递归排序、无空白）——
   * 键序/空白不敏感，内容敏感（provider 增删改 / enabled / apiKey 变化都变 hash）。
   * 解析失败 / 无 llm 段 = None（fail-soft：指纹退化为只看槽位文件）。
   */
  def llmSectionOf(raw: String): Option[String] =
    Option(raw)
      .flatMap(r => io.circe.parser.parse(r).toOption)
      .flatMap(json => json.hcursor.downField("llm").focus)
      .map(sortKeys)
      .map(_.noSpaces)

  private def sortKeys(json: Json): Json =
    json.arrayOrObject(
      json,
      arr => Json.fromValues(arr.map(sortKeys)),
      obj =>
        Json.fromJsonObject(
          io.circe.JsonObject.fromIterable(
            obj.toVector.map { case (k, v) => k -> sortKeys(v) }.sortBy(_._1)
          )
        )
    )

  /** 候选判据（单源 = [[DelegateFreeze.parse]]）：只有 model-unavailable 入列。 */
  def isWakeCandidate(frozenReasonWire: String): Boolean =
    DelegateFreeze.parse(Option(frozenReasonWire).getOrElse("")) == Some(DelegateFreeze.Reason.ModelUnavailable)

  /** 防抖判据（纯函数）：指纹首变起算，窗满才算事件。 */
  def debounceDue(firstChangeAt: Long, now: Long, debounceMs: Long): Boolean =
    firstChangeAt > 0L && now - firstChangeAt >= debounceMs

  /** 单候选的计划判词。 */
  sealed trait Verdict
  case object RecordOnly extends Verdict // 首观测：只记锚，不唤醒（不追溯引爆存量）
  case object SkipSameFp extends Verdict // 同指纹：防循环，绝不重复唤醒
  case object SkipGap extends Verdict // 同会话最短间隔内：本轮跳过，锚不动
  final case class WakeOnce(fpBefore: String) extends Verdict

  /**
   * 一次配置变更事件的**唤醒计划**（纯函数）。输入 = 在冻记录（sid, 冻结原因线值,
   * 调用方读到的锚（可缺席——以 `recordedFp` 图为权威，缺席时回落行内值））、当前
   * 指纹、上次尝试时刻、闸参数。输出 = 唤醒计划（有序、cap 截断）+ 锚更新表
   * （只有被计划唤醒与首观测的会话翻锚；跳过者锚原样——间隔闸过后的下一拍仍可
   * 为同一指纹唤醒）。
   */
  def planEvent(
    candidates: List[(String, String, Option[String])],
    recordedFp: Map[String, String],
    currentFp: String,
    lastAttemptAtMs: Map[String, Long],
    now: Long,
    sameSessionGapMs: Long,
    maxPerEvent: Int
  ): (List[WakePlan], Map[String, String]) =
    val updates = scala.collection.mutable.LinkedHashMap.empty[String, String]
    val plans = scala.collection.mutable.ListBuffer.empty[WakePlan]
    candidates.foreach { case (sid, wire, fromRecord) =>
      if isWakeCandidate(wire) then
        val recorded = recordedFp.get(sid).orElse(fromRecord)
        recorded match
          case None => updates(sid) = currentFp // RecordOnly：首观测只记锚
          case Some(fp) if fp == currentFp => () // SkipSameFp：同指纹防循环
          case Some(_) if now - lastAttemptAtMs.getOrElse(sid, 0L) < sameSessionGapMs => () // SkipGap：锚不动
          case Some(fpBefore) =>
            if plans.size < math.max(0, maxPerEvent) then
              plans += WakePlan(sid, fpBefore, currentFp)
              updates(sid) = currentFp // WakeOnce：唤醒并翻锚（同一次配置变更只叫一次）
            // 超 cap：既不计划也不翻锚（留给下一次配置变更或人工批量钮）
    // 非 model-unavailable：一律不动（负控①）
    }
    (plans.toList, updates.toMap)

  /** 一条唤醒计划（fpBefore→fpAfter 进日志与审计行；_sid 为主键）。 */
  final case class WakePlan(sessionId: String, fpBefore: String, fpAfter: String):
    def sid: String = sessionId

  // ════════════════════════════════════════════════════════════════════════
  // IO 面（磁盘指纹 + 扫描 + 错峰排水；全链 fail-soft）
  // ════════════════════════════════════════════════════════════════════════

  /** 进程内状态（锚 / 尝试时刻 / 防抖锚 / 待唤醒队列）。重启即失 ⇒ 首观测重建锚。 */
  private val frozenAtFp = new java.util.concurrent.ConcurrentHashMap[String, String]()
  private val lastAttemptAt = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()
  private val confirmedFp = new java.util.concurrent.atomic.AtomicReference[String]("")

  private val firstChangeAt = new java.util.concurrent.atomic.AtomicLong(0L)
  private val pendingPlans = new java.util.concurrent.ConcurrentLinkedQueue[WakePlan]()
  private val draining = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** 配置指纹的 IO 面（槽位 agent.json 全集 ∪ nebflow.json `llm` 段；只落 hash）。 */
  def fingerprintIO(): IO[String] =
    IO.blocking {
      val slots = ModelRoles.Slots.map(_._3).distinct.sorted
      val entries = slots.map { slot =>
        val p = PathUtil.dataRoot / "agents" / slot / "agent.json"
        slot -> (if os.exists(p) then Some(os.read.bytes(p)) else None)
      }
      val cfg = PathUtil.dataRoot / "nebflow.json"
      val llmSection = if os.exists(cfg) then llmSectionOf(os.read(cfg)) else None
      computeFingerprint(entries, llmSection)
    }

  /** 在冻记录读数（blocking；失败 = 空表，本拍跳过）。 */
  private def frozenRecords(): IO[List[DelegateRegistry.Record]] =
    IO
      .blocking(DelegateRegistry.list())
      .map(_.filter(_.frozenSince.isDefined))
      .handleErrorWith { e =>
        logger.warn(s"[frozen-auto-wake] registry read failed: ${e.getMessage}").as(Nil)
      }

  /**
   * 一拍（挂 [[FreezeAlertSweep.run]] 第⑤腿，FreezeScheduler 既有 30s 拍）：
   * 算指纹 → 防抖成事件 → 计划 → 入队 → 排水。fp 未变时清防抖锚。
   */
  def tickAndDrain(resources: AgentRuntimePort, wsSend: Option[Json => IO[Unit]]): IO[Unit] =
    if !Defaults.FrozenAutoWakeEnabled then IO.unit
    else
      fingerprintIO()
        .flatMap { fp =>
          val prev = confirmedFp.get
          if fp == prev then
            firstChangeAt.set(0L) // 指纹回落/稳定：防抖窗作废
            drain(resources, wsSend)
          else
            val now = System.currentTimeMillis()
            val first = firstChangeAt.get
            if first == 0L then
              firstChangeAt.set(now) // 防抖窗开窗：本拍不成事件（连续保存算一次）
              drain(resources, wsSend)
            else if debounceDue(first, now, Defaults.FrozenAutoWakeDebounceMs) then
              confirmedFp.set(fp)
              firstChangeAt.set(0L)
              planAndEnqueue(currentFp = fp, now = now).flatMap(_ => drain(resources, wsSend))
            else IO.unit
          end if
        }
        .handleErrorWith(e => logger.warn(s"[frozen-auto-wake] tick failed: ${e.getMessage}"))

  /** 扫在冻记录 → [[planEvent]] → 锚更新 + 入队（供排水腿错峰执行）。 */
  private def planAndEnqueue(currentFp: String, now: Long): IO[Int] =
    frozenRecords().flatMap { recs =>
      val snapshot = frozenAtFp.asScala.toMap
      val attempts = lastAttemptAt.asScala.toMap.map { case (k, v) => k -> v.longValue() }
      val candidates = recs.map(r => (r.id, r.frozenReason.getOrElse(""), snapshot.get(r.id)))
      val (plans, updates) = planEvent(
        candidates,
        snapshot,
        currentFp,
        attempts,
        now,
        Defaults.FrozenAutoWakeSameSessionGapMs,
        Defaults.FrozenAutoWakeMaxPerEvent
      )
      updates.foreach { case (sid, fp) => frozenAtFp.put(sid, fp) }
      plans.foreach(p => pendingPlans.add(p))
      logger
        .info(
          s"[frozen-auto-wake] config-change event (fp=${shortFp(currentFp)}): ${plans.size} frozen model-unavailable session(s) queued for wake"
        )
        .whenA(plans.nonEmpty)
        .as(plans.size)
    }

  /** 错峰排水（单飞）：逐个走 [[DelegateWakeLeg]]，间隔 [[Defaults.FrozenAutoWakeMinIntervalMs]]。 */
  private def drain(resources: AgentRuntimePort, wsSend: Option[Json => IO[Unit]]): IO[Unit] =
    IO(draining.compareAndSet(false, true)).bracket { acquired =>
      if !acquired then IO.unit
      else
        def loop(): IO[Unit] =
          Option(pendingPlans.poll()) match
            case None => IO.unit
            case Some(plan) =>
              val now = System.currentTimeMillis()
              lastAttemptAt.put(plan.sid, now)
              wakeOne(resources, wsSend, plan).flatMap { outcome =>
                logger.info(
                  s"[frozen-auto-wake] wake ${plan.sid} (trigger=config-change, fp ${shortFp(plan.fpBefore)}→${shortFp(plan.fpAfter)}): $outcome"
                )
                // 错峰：中转并发差（>4 易失败），相邻两个唤醒至少隔 minIntervalMs。
                IO.sleep(math.max(0L, Defaults.FrozenAutoWakeMinIntervalMs).millis) *> loop()
              }
        loop()
    } { acquired => if acquired then IO(draining.set(false)) else IO.unit }

  /**
   * 单个自动唤醒：[[DelegateWakeLeg.wake]] + 结果落任务台账 note 一行 + ChainStore
   * 审计行。note 走 port 面双路（runId 行走 `updateRun` 的 diagnostic 槽、无 runId 行走
   * `transitionObserved` 原状态注记——**不改行状态**，翻 running 归 onWoken），挪到
   * 唤醒**之后**写，note 里带唤醒结果（诚实留痕：拒了也写拒因）。
   */
  private def wakeOne(resources: AgentRuntimePort, wsSend: Option[Json => IO[Unit]], plan: WakePlan): IO[String] =
    DelegateWakeLeg
      .wake(resources, wsSend, plan.sid, instruction = "", via = ViaAuto)
      .flatMap { result =>
        val outcome = result.fold(r => s"refused ($r)", m => s"resumed ($m)")
        val note =
          s"[auto-wake:config-change] config fingerprint ${shortFp(plan.fpBefore)}→${shortFp(plan.fpAfter)} — waking the " +
            "model-unavailable freeze (auto, one attempt per config change): " + outcome
        val noteWrite = resources.subAgentTaskStore.findByTaskId(plan.sid).flatMap {
          case Some(task) =>
            val parent = task.parentSessionId
            (task.runId match
              case Some(run) if parent.trim.nonEmpty =>
                resources.subAgentTaskStore.updateRun(parent, plan.sid, run, diagnostic = Some(note)).void
              case _ =>
                resources.subAgentTaskStore.transitionObserved(task, task.status, Some(note))
            ).handleErrorWith(e =>
              logger.warn(s"[frozen-auto-wake] ledger note failed for ${plan.sid}: ${e.getMessage}")
            )
          case None => IO.unit
        }
        noteWrite *>
          IO.blocking(
            ChainStore.appendSync(
              ChainStore.keyFor(None, plan.sid),
              "delegate-auto-wake",
              Json.obj(
                "action" -> "autoWake".asJson,
                "delegateId" -> plan.sid.asJson,
                "trigger" -> "config-change".asJson,
                "fpBefore" -> plan.fpBefore.asJson,
                "fpAfter" -> plan.fpAfter.asJson,
                "via" -> ViaAuto.asJson,
                "ok" -> result.isRight.asJson,
                "result" -> outcome.asJson
              )
            )
          ).handleErrorWith(e => logger.warn(s"[frozen-auto-wake] audit row failed for ${plan.sid}: ${e.getMessage}"))
            .as(outcome)
      }
      .handleErrorWith(e => IO.pure(s"error (${Option(e.getMessage).getOrElse(e.toString)})"))

  /**
   * 面板「唤醒全部（模型不可用）」的后端入口（**人工显式动作**）：对当前全部
   * model-unavailable 在冻记录直接入错峰队列——**免指纹闸与首观测锚**（含本批部署前
   * 就冻结、自动面从未见过的存量：人工清账必须能清干净），也免同会话间隔闸（人已
   * 明示）；保留错峰与 DelegateWakeLeg 的幂等/exclusive 闸。逐会话结果走既有
   * `delegateWoken` / `delegateWakeResult` 帧；返回入队数供回帧。显式唤醒同样翻锚
   * （同指纹下再冻结不自动重叫——与自动路径同一防循环语义）。
   */
  def wakeAllNow(resources: AgentRuntimePort, wsSend: Option[Json => IO[Unit]]): IO[Int] =
    if !Defaults.FrozenAutoWakeEnabled then IO.pure(0)
    else
      for
        fp <- fingerprintIO().handleError(_ => "unknown")
        recs <- frozenRecords()
        plans = recs
          .filter(r => isWakeCandidate(r.frozenReason.getOrElse("")))
          .map(r => WakePlan(r.id, frozenAtFp.asScala.getOrElse(r.id, "(none)"), fp))
        _ = plans.foreach(p => pendingPlans.add(p))
        _ = plans.foreach(p => frozenAtFp.put(p.sid, fp))
        _ <- drain(resources, wsSend).start.void
        _ <- logger
          .info(
            s"[frozen-auto-wake] panel wake-all (model-unavailable): ${plans.size} session(s) queued (fp=${shortFp(fp)})"
          )
          .whenA(plans.nonEmpty)
      yield plans.size

  /** 指纹缩略（日志/审计可读；sha256 前 12 位）。 */
  private def shortFp(fp: String): String =
    if fp == null || fp.isEmpty then "(none)" else if fp.length <= 12 then fp else fp.take(12)

end FrozenAutoWake
