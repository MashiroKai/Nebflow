package nebflow.llm

import cats.effect.IO
import cats.effect.kernel.{Deferred, Ref}
import cats.effect.std.Dispatcher
import cats.syntax.all.*
import nebflow.core.{LlmRuntime, LlmRuntimePort}
import nebflow.llm.kernel.{KernelCallSites, LlmKernel}
import nebflow.net.{HttpFaces, HttpProxyFace}
import nebflow.shared.{NebflowLogger, *}
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.StreamBackend

import scala.concurrent.duration.*

/** Raised when a JVM shutdown hook aborts an in-flight LLM request. */
final class ShutdownAbort extends RuntimeException(s"${Branding.productName} shutting down: LLM request aborted")

/**
 * Raised when TaskStuckWatcher hard-cancels an agent's in-flight LLM request
 * (gate-wedge P1-1, 2026-08-20): the agent ignored ≥2 Stop mailbox messages
 * because it was suspended on its LLM fiber, so the watcher escalates to
 * cancelling the fiber itself. Classified Fatal — the provider is NOT at
 * fault, no fallback/retry must re-send the full context; the agent's turn
 * fails and its own bounded retry loop (MaxTurnLlmCalls) takes over.
 */
final class StuckAbort(val sessionId: String)
    extends RuntimeException(
      s"TaskStuckWatcher hard-cancel: LLM request of session $sessionId aborted (agent unresponsive to Stop)"
    )

/**
 * Hard-recovery P6 (2026-09-07): raised when the transport of an in-flight LLM
 * request is force-aborted (per-request HttpClient shutdownNow — the only
 * primitive proven to unblock a parked body read, 取证 2026-09-07 §1.3) by
 * SessionKick (user message/interrupt on a wedged turn) or watcher L2. The
 * provider is NOT at fault — the stream-level classification is Fatal (no
 * provider fallback, same as StuckAbort: partial content must never be
 * stitched), but the AGENT layer treats it as retryable (re-send the whole
 * turn within the existing OverloadRetryMax/MaxTurnLlmCalls budget) or yields
 * to queued user input at the turn boundary — see AgentActor.llmFailureRetryable.
 */
final class RecoverableAbort(val sessionId: String)
    extends RuntimeException(
      s"transport abort: LLM request of session $sessionId force-aborted (recoverable — turn will be re-sent)"
    )

object LlmInterface extends LlmRuntime:
  // 严格DAG第⑥步第一批裁定(2026-09-26):core 的在飞查询/取消面改经 core.LlmRuntimePort
  // 注册器取本对象。注册点 = 对象初始化:生产 boot(GatewayMain 经 createLlm)与测试
  // (registerInflight 直接触发本初始化,不经 createLlm/GatewayMain/SharedResources——
  // 三个候选点位都盖不住这类 spec)共用的必经最早一点;未注册时注册器按空注册表语义
  // 零回归兜底(见 core/LlmRuntimePort.scala)。
  LlmRuntimePort.set(this)

  private val logger = NebflowLogger.forName("nebflow.llm")

  /**
   * Test hook (issue #31 Fix B spec): overrides the whole-stream no-progress
   * window (Defaults.LlmStreamNoProgressTimeoutSec) so the outer watchdog can
   * be exercised in tests without waiting 600s. Global var — specs MUST reset
   * it to None in a finally.
   */
  private[llm] var noProgressTimeoutOverride: Option[FiniteDuration] = None

  /**
   * Test hook (fallback seam spec): overrides the per-provider two-phase
   * watchdog windows (Defaults.LlmFirstTokenTimeoutSec /
   * LlmStreamInactivitySec) — (firstToken, subsequent). Global var — specs
   * MUST reset it to None in a finally.
   */
  private[llm] var streamInactivityOverride: Option[(FiniteDuration, FiniteDuration)] = None

  /**
   * 直连路由选择器（direct-connect 批 2026-11-19，作者令「把我配置的llm 都改直连」）。
   *
   * 由 [[createLlm]] 在 boot 期按 `llm.providers.*.baseUrl` 的 host 集装配
   * （[[LlmProxyRouting.fromConfig]]）并安装于此；两处 LLM `HttpClient`
   * （[[makeAttemptTransport]] per-attempt + [[createLlm]] shared）在构建时读取：
   * 命中直连 host 走 NO_PROXY，其余回落系统代理。
   *
   * `None` = 未启用/未装配（含所有测试路径）⇒ 两处都不设 `.proxy(...)`，
   * **零行为变化**（沿用默认选择器 = 本批前现状）。
   *
   * 生效条件：**重启后生效**（boot 期装配 + per-attempt 请求期读取）；回滚 =
   * `-Dnebflow.llm.directConnect=false`（[[nebflow.shared.Defaults.LlmDirectConnect]]）
   * 或回退本批 commit。
   */
  @volatile private[llm] var providerProxySelector: Option[java.net.ProxySelector] = None

  private[llm] val llmProxyFallback = new nebflow.shared.DirectProxyFallback(
    channel = "llm",
    enabledFn = () => Defaults.LlmProxyFallback
  )

  /**
   * `thinking budget clamped` 去重账（irical-stability 批 2026-12-01）：同一
   * `(provider, model, requested, effective)` 组合只 WARN 一次——现场一条
   * thinking 链路会在每个候选/每轮反复触发同一组 clamp，旧实现每次失败重投都
   * 刷一条 warn（日志噪音面）。键空间 = provider×model×requested×effective，
   * 有界且极小（≤ 配置组合数），无需淘汰。
   */
  private val thinkingClampLogSeen = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Boolean]()

  private[llm] def emitLlmCooldownExpiryIfAny(): Unit =
    if llmProxyFallback.consumeCooldownExpiry() then
      ConnectionEventLog.current.logEvent(
        ConnectionEvent("llm", "out", "-", "-", -1, "up", "direct-restored", "cooldown-elapsed", -1L, -1L)
      )

  private[llm] def recordLlmConnectSuccess(): IO[Unit] =
    IO(emitLlmCooldownExpiryIfAny()) *> {
      if llmProxyFallback.recordSuccess() then
        IO {
          ConnectionEventLog.current.logEvent(
            ConnectionEvent("llm", "out", "-", "-", -1, "up", "direct-restored", "direct-success", -1L, -1L)
          )
        } *> logger.info("[proxy-fallback] channel=llm restored direct connect")
      else IO.unit
    }

  private[llm] def recordLlmConnectFailure(err: Throwable): IO[Unit] =
    val hasProxy = LlmProxyRouting.hasFallbackProxy(providerProxySelector)
    IO(emitLlmCooldownExpiryIfAny()) *> {
      llmProxyFallback.recordFailure(err, hasProxy) match
        case Some(ev) =>
          IO {
            ConnectionEventLog.current.logEvent(
              ConnectionEvent(
                "llm",
                "out",
                "-",
                "-",
                -1,
                "down",
                "proxy-failover",
                s"streak=${ev.streak} reason=${ev.reason} cooldownSec=${ev.cooldownSec}",
                -1L,
                -1L
              )
            )
          } *> logger.warn(
            s"[proxy-fallback] channel=${ev.channel} switched to system proxy after ${ev.streak} consecutive connect failures (reason=${ev.reason}, cooldownSec=${ev.cooldownSec})"
          )
        case None => IO.unit
    }

  /**
   * 阶段 2 收编（构造面进层，2026-12-02）：装配期读数 → 层内代理面映射。每次构造
   * 期读取一次 [[providerProxySelector]]（per-attempt 每请求读、shared boot 期读——
   * 与改前 `withProviderProxy` 的构造期读取逐字节一致）：选择器在场 ⇒ [[Selector]]
   * 挂装；缺席 ⇒ [[JdkDefault]]（不调 `.proxy`，builder 缺省选择器，零行为变化）。
   * 替代已退役的 `withProviderProxy`（旧出口随构造点一并退役，阶段 1 样式）。
   */
  private[llm] def providerProxyFace: HttpProxyFace =
    providerProxySelector match
      case Some(sel) => HttpProxyFace.Selector(sel)
      case None => HttpProxyFace.JdkDefault

  /**
   * 模型不可用时段闸（model-schedule-unavailable 批，2026-10-29 作者令 17:44）：
   * 请求级**补滤单点**——输入 = 合并后的候选列表（会话 override ++ 链候选）。
   * 链候选已在 ProviderRegistry 链出口滤过（此处幂等）；override 候选只有这里
   * 能拦住——否则 13:50 选中的 session 模型会在 14:00 后继续打受限 provider。
   *
   * 语义（作者令倾向，采纳）：仍按链序尝试未受限模型（过滤保序）；受限候选
   * 单行 WARN（不静默）；**全受限才显式报错**——[[ModelScheduleRestrictedError]]
   * 携带原因与窗口。流面在本闸快失败，不进 120s 全灭闸等待：时间闸等不来
   * （同配额类「等不如换」逻辑；全受限时换无可换才报）。
   */
  private def applyScheduleGate(
    candidates: List[ModelCandidate],
    registry: ProviderRegistry
  ): IO[List[ModelCandidate]] =
    applyScheduleGateDetailed(candidates, registry).map(_._1)

  /**
   * [[applyScheduleGate]] 的**带原因**版本（缺陷批 2026-11-05）：时段窗挡掉的候选
   * 连同窗口描述一起返回，进候选账本（终局错误 + 日志里显形），不再静默消失。
   */
  private def applyScheduleGateDetailed(
    candidates: List[ModelCandidate],
    registry: ProviderRegistry
  ): IO[(List[ModelCandidate], List[(String, CandidateSkipCause)])] =
    if candidates.isEmpty then IO.pure((Nil, Nil))
    else
      registry.filterScheduleRestricted(candidates).flatMap { case (available, restricted) =>
        val skips = restricted.map { case (c, w) =>
          s"${c.providerId}/${c.model}" -> CandidateSkipCause.ScheduleWindow(w)
        }
        val skipLog =
          if restricted.isEmpty then IO.unit
          else
            logger.warn(
              s"schedule-restricted skipped: " +
                restricted.map { case (c, w) => s"${c.providerId}/${c.model} ($w)" }.mkString(", ")
            )
        skipLog *>
          IO.raiseWhen(available.isEmpty)(
            ModelScheduleRestrictedError(
              restricted.map { case (c, _) => s"${c.providerId}/${c.model}" },
              restricted.map { case (_, w) => w }.distinct.mkString(" / ")
            )
          ).as((available, skips))
      }

  /**
   * Flow-node supervision P3 (2026-08-26): apply llm.streamTimeouts config
   * overrides (boot-time, from GatewayMain). Each window is independently
   * optional — unspecified windows keep the Defaults value. Not a test hook:
   * this is the production config entry point (tests keep using the raw vars).
   */
  def applyStreamTimeouts(
    firstTokenSec: Option[Int],
    inactivitySec: Option[Int],
    noProgressSec: Option[Int]
  ): Unit =
    if firstTokenSec.isDefined || inactivitySec.isDefined then
      streamInactivityOverride = Some(
        (
          firstTokenSec.map(_.seconds).getOrElse(Defaults.LlmFirstTokenTimeoutSec.seconds),
          inactivitySec.map(_.seconds).getOrElse(Defaults.LlmStreamInactivitySec.seconds)
        )
      )
    noProgressTimeoutOverride = noProgressSec.map(_.seconds)

  // ── In-flight LLM request registry (shutdown abort, Task 2 2026-08-19) ──
  // Every active sendStream registers an abort signal here; a JVM shutdown
  // hook (Main.startGateway) and the GatewayMain graceful-cleanup guarantee
  // complete all signals so in-flight FS2/sttp HTTP requests abort instead of
  // burning tokens while the JVM drains after Ctrl+C. Registry is a global
  // singleton because the hook has no handle
  // reference — it must reach every stream regardless of which LlmHandle ran
  // it. Completing a Deferred from another runtime (IORuntime.global in the
  // hook thread) is safe: it only wakes the waiters, which continue on their
  // own runtime.
  private final case class InflightEntry(
    sessionId: Option[String],
    halt: Deferred[IO, Either[Throwable, Unit]],
    // Hard-recovery P1 (2026-09-07): per-attempt transport abort thunk. None
    // until (and unless) the attempt's per-request HttpClient is created and
    // attached — see attachTransportAbort / makeAttemptTransport.
    abortRef: Ref[IO, Option[IO[Unit]]]
  )

  private val inflight: Ref[IO, Map[String, InflightEntry]] =
    Ref.unsafe(Map.empty)

  def registerInflight(
    sessionId: Option[String] = None
  ): IO[(String, Deferred[IO, Either[Throwable, Unit]])] =
    for
      key <- IO(java.util.UUID.randomUUID().toString)
      halt <- IO.deferred[Either[Throwable, Unit]]
      abortRef <- IO.ref(Option.empty[IO[Unit]])
      _ <- inflight.update(_ + (key -> InflightEntry(sessionId, halt, abortRef)))
    yield (key, halt)

  /**
   * Hard-recovery P1: attach (or replace) the transport abort action for an
   * in-flight request. Called by sendStream's per-attempt transport setup.
   */
  private[llm] def attachTransportAbort(key: String, abort: IO[Unit]): IO[Unit] =
    setAbort(key, abort)

  private def setAbort(key: String, abort: IO[Unit]): IO[Unit] =
    inflight.get.flatMap { m =>
      m.get(key) match
        case Some(e) => e.abortRef.set(Some(abort))
        case None => IO.unit
    }

  private[llm] def unregisterInflight(key: String): IO[Unit] =
    inflight.update(_ - key)

  /**
   * gate-wedge P1-1: hard-cancel every in-flight LLM request belonging to a
   * session — wakes queued and streaming requests
   * alike (the interrupt wraps the whole candidate stream, not just the HTTP
   * layer). Returns how many requests were aborted. Used by TaskStuckWatcher
   * after repeated Stop mailbox messages went unconsumed.
   */
  def cancelInflightFor(sessionId: String): IO[Int] =
    inflight.get.flatMap { m =>
      val matching = m.toList.collect { case (k, e) if e.sessionId.contains(sessionId) => (k, e) }
      matching.traverse_ { case (_, e) =>
        e.halt.complete(Left(new StuckAbort(sessionId))).void.handleErrorWith(_ => IO.unit)
      } *> IO.pure(matching.size)
    }

  /**
   * Hard-recovery P1/P4 (2026-09-07): L2 transport abort — force-abort every
   * in-flight LLM request belonging to a session at the TRANSPORT level
   * (per-request HttpClient shutdownNow). This is the only primitive proven
   * to unblock a fiber parked on the JDK HttpClient body read (半开连接 —
   * fs2 cancellation and the halt Deferred can only act at step boundaries,
   * which a parked read never crosses; 取证 2026-09-07 §1.3). Also completes
   * the halt with RecoverableAbort (belt: whichever surfaces first wins; the
   * per-attempt abortedRef mapping in sendStream makes the surfaced error
   * deterministically RecoverableAbort). No-op (0 aborted) when
   * PerRequestTransport is disabled — callers verify and escalate (设计 P2).
   */
  def transportAbortFor(sessionId: String): IO[Int] =
    inflight.get.flatMap { m =>
      val matching = m.toList.collect { case (k, e) if e.sessionId.contains(sessionId) => (k, e) }
      matching.traverse_ { case (_, e) =>
        e.abortRef.get.flatMap {
          case Some(abort) => abort.attempt.void
          case None => IO.unit
        } *>
          // Belt: if the transport kill raced the stream past a step boundary,
          // interruptWhen surfaces this instead of the raw IOException.
          e.halt.complete(Left(new RecoverableAbort(sessionId))).void.handleErrorWith(_ => IO.unit)
      } *> IO.pure(matching.size)
    }

  /**
   * stuck 自动恢复批 P1（2026-09-11）：**只读** per-session 在飞 LLM 请求数。
   *
   * 与 [[cancelInflightFor]] / [[transportAbortFor]] 的关键差异：本方法是**纯读**
   * ——不完成任何 halt、不触发任何 abort、不改 registry，可在「判定前分流」这类
   * 只观测不动作的位置安全使用（此前判据序要判「本会话是否有在飞 LLM」只能靠
   * 破坏性的 cancel 调用反推，设计 §6.1 未证项 6 即此）。
   *
   * 消费点（唯一）：`TaskStuckWatcher.classify` 的**判据序第一档**——`> 0` ⇒ 归
   * 类④ provider hang（LLM 层三档看护自管），watcher 本拍零动作（设计 §2.1）。
   */
  def inflightFor(sessionId: String): IO[Int] =
    inflight.get.map(_.count { case (_, e) => e.sessionId.contains(sessionId) })

  /** Abort all in-flight LLM requests — streams fail with [[ShutdownAbort]]. */
  def cancelAllInflight(): IO[Unit] =
    inflight.get.flatMap { m =>
      m.values.toList.traverse_(_.halt.complete(Left(new ShutdownAbort))) *> inflight.set(Map.empty)
    }

  /** Hot-restart quiesce (F4 域，hot-restart 批)：在飞 LLM 请求数。空闲判定 = 0。 */
  def inflightCount: IO[Int] = inflight.get.map(_.size)

  /** Synchronous variant for JVM shutdown hooks (runs on IORuntime.global). */
  def cancelAllInflightSync(): Unit =
    try cancelAllInflight().unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    catch case _: Throwable => ()

  /**
   * Best-effort abort of a JDK HttpClient: calls `shutdownNow()` (JDK 21+),
   * falling back to `close()` (also JDK 21+ — HttpClient became AutoCloseable
   * in 21). Both are 21+ APIs and are reached **reflectively** because this
   * source tree compiles with `-release:17` (see build.sbt): the jar must load
   * on a 17 JVM so the "requires Java 21" banner can print and
   * `update`/`doctor`/`version` stay usable, which means no 21+ API may appear
   * in the compile-time surface. On a ≤20 JVM both calls are best-effort
   * no-ops; the abort path only has real work to do on the supported 21+
   * runtime. Without the reflective indirection, `httpClient.shutdownNow()`
   * compiles fine on a 21 build but throws `NoSuchMethodError` at runtime below
   * 21 (real Windows machine, CI packaging), and that error is swallowed by
   * the shutdown hook's `catch case _: Throwable => ()` → Ctrl+C inflight-abort
   * silently no-ops.
   */
  private[llm] def abortHttpClient(client: java.net.http.HttpClient): Unit =
    val _ = if !invokeNoArg(client, "shutdownNow") then invokeNoArg(client, "close")

  /**
   * `HttpClient#close()` is JDK 21+ (AutoCloseable) — routed through reflection
   * so the call site compiles under `-release:17`. No-op on ≤20 (method absent).
   */
  private[llm] def closeHttpClient(client: java.net.http.HttpClient): Unit =
    invokeNoArg(client, "close")

  /**
   * Invoke a no-arg method on a JDK HttpClient by name; `false` = the method is
   * absent on this JVM (older release) or the invocation itself threw. The
   * caller decides whether to fall back to another primitive.
   */
  private def invokeNoArg(target: java.net.http.HttpClient, method: String): Boolean =
    try
      classOf[java.net.http.HttpClient].getMethod(method).invoke(target)
      true
    catch
      case _: NoSuchMethodException => false
      case _: java.lang.reflect.InvocationTargetException => false
      case scala.util.control.NonFatal(_) => false

  // ── Hard-recovery P1: per-attempt transport (设计 D-1 方案 A, 2026-09-07) ──

  private[llm] final case class AttemptTransport(
    backend: StreamBackend[IO, Fs2Streams[IO]],
    release: IO[Unit]
  )

  /**
   * A dedicated HttpClient + fs2 backend + dispatcher per streaming attempt.
   * shutdownNow() on this client aborts exactly ONE request — the only
   * primitive that provably unblocks a fiber parked on the JDK body read
   * (半开连接; 取证 2026-09-07: 22min hang, all fiber-level cancellation
   * deferred at step boundaries, only the shutdown hook's shutdownNow
   * unwedged it). The abort thunk is registered on the inflight entry so
   * [[transportAbortFor]] can reach it (L2 / SessionKick); it flips
   * abortedRef FIRST so whatever error the kill surfaces re-raises
   * deterministically as RecoverableAbort. None when
   * Defaults.PerRequestTransport is disabled (legacy shared client, L2
   * degrades to no-op → callers escalate). Cost: one TLS handshake + one
   * selector thread per request (~100-300ms, negligible next to LLM
   * latency — 设计 §2.2).
   *
   * D1 — the HTTP/1.1 pin on the per-attempt client below, and what would
   * flip it: this peer is the LLM gateway, a DIFFERENT reverse proxy from
   * neblink's Caddy and the closest one to the original 2026-08-11 upstream
   * (nginx/one-api) incident ⇒ the neblink 2026-09-12 probe (14/14 HTTP_2
   * 200, 0 TLS alerts) does not transfer here. What is measured on this peer
   * since the incident: nothing — the original alert text and frequency were
   * never retained ⇒ the pin is UNPROVEN, not refuted. Judge-red: a
   * reproduced bad_record_mac / TLS alert on this path, or a GOAWAY /
   * closed-reset bucket in the outbound-failure counters.
   * This client stays per-attempt by design (its shutdownNow() is the abort
   * primitive described above), so it is NOT a D5 convergence candidate.
   */
  private[llm] def makeAttemptTransport(
    key: String,
    sessionId: String,
    abortedRef: Ref[IO, Boolean]
  ): IO[Option[AttemptTransport]] =
    if !Defaults.PerRequestTransport then IO.pure(None)
    else
      Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, releaseDispatcher) =>
        // 阶段 2 收编（2026-12-02）：per-attempt client＋fs2 流 backend 的构造点进层
        // （HttpFaces.sttpStream 每调用新建——独立 shutdownNow abort 原语的形态不变）；
        // 代理选择器挂装经 providerProxyFace（装配期读数，同改前 withProviderProxy
        // 的构造期读取）。abort/close 释放纪律留在腿（grant.client）。
        val grant = HttpFaces.sttpStream(
          HttpFaces.SttpStreamRequest(
            name = "llm-attempt",
            connectTimeout = Defaults.LlmConnectTimeoutSec.seconds,
            proxyFace = providerProxyFace,
            dispatcher = dispatcher
          )
        )
        val client = grant.client
        // irical-gzip-retry 批（2026-12-02，A2）：per-attempt 后端同样套 host 级重试档案——
        // 生产流式路径走 attemptBackend（见 OpenAiAdapter/AnthropicAdapter），不包则白名单
        // host 的流式请求漏挂重试面。
        val backend = PreFirstByteRetryBackend.retryingBackend(grant.backend)
        val abort = abortedRef.set(true) *> IO(abortHttpClient(client)).attempt.void
        val release =
          IO(abortHttpClient(client)).attempt.void *>
            IO(closeHttpClient(client)).attempt.void *>
            releaseDispatcher
        setAbort(key, abort).as(Some(AttemptTransport(backend, release)))
      }

  // ── Vision observability helper ────────────────────────

  /**
   * True when the request payload carries at least one `ContentBlock.Image`.
   *
   * visionfix (甲): this REPLACES the former `hasImage` + `stripImages`
   * ("Vision PreCheck helpers") pair. Both were deleted with the batch: the
   * strip mechanism sent a text placeholder instead of the image, and its only
   * reason to exist was the keyword-heuristic demotion chain, also deleted.
   *
   * What survives is the OBSERVABILITY half — a structured marker on the
   * existing LLM log line so "this turn really carried an image" stays
   * machine-assertable (author ruling: log-side marker only, zero new
   * user-facing text). This is a pure predicate; nothing is rewritten.
   *
   * Public (not `private[llm]`) because the send-point callers that must report
   * it live in `nebflow.agent` and `nebflow.gateway`; the former
   * `private[llm] hasImage` was cross-package invisible (plan card ③-2 (ii)).
   */
  /**
   * True when the CURRENT turn's user message(s) carry at least one `ContentBlock.Image`.
   *
   * #3565 修复：只检查本回合（最后一个 Assistant 回复之后）新发的用户消息，
   * 不再扫描整段会话历史，避免历史上发过图导致后续纯文本回合被误判为带图请求。
   */
  def hadImageIn(messages: List[Message]): Boolean =
    messages.reverse
      .takeWhile(_.role != MessageRole.Assistant)
      .exists(m =>
        m.role == MessageRole.User && (m.content match
          case Right(blocks) => blocks.exists(_.isInstanceOf[ContentBlock.Image])
          case Left(_) => false)
      )

  /**
   * Two-phase stream watchdog:
   *   Phase 1 (firstToken): no chunks received yet — if no chunk arrives within
   *     `firstToken`, the stream is considered hung (connection dead / provider down).
   *   Phase 2 (subsequent): chunks received — if no chunk for `subsequent` duration,
   *     the stream stalled mid-generation.
   *
   * Resets the timer on each element. Uses System.currentTimeMillis() (not nanoTime)
   * because nanoTime freezes during Mac sleep/wake.
   */
  private[llm] def inactivityTimeout[O](
    firstToken: FiniteDuration,
    subsequent: FiniteDuration,
    transientPhase2: Boolean = false,
    // 时间基修正缝（hostresume 批 2026-09-22，设计卡 §4 #5，D-6 首批消费点之一）：
    // 默认恒等（裸差值 = 现状逐字节）；仅整流 no-progress 守卫调用点注入
    // `PowerStateTracker.effectiveElapsed` 扣减宿主睡眠冻结秒。每供应商 120s Transient
    // 看门狗调用点零改动（卡「明确不改」：跨睡眠快速失败 + 重试正是软着陆本体）。
    effectiveElapsed: (Long, Long) => Long = (startMs, nowMs) => nowMs - startMs
  ): fs2.Pipe[IO, O, O] =
    val firstEx = new java.util.concurrent.TimeoutException(
      s"LLM stream: no response within ${firstToken.toSeconds}s"
    )
    // Phase-2 exception shape depends on the caller (flow-node supervision P1):
    //  - per-provider stream watchdog (transientPhase2=true): StreamInactivityTimeout
    //    → Transient. A mid-stream stall is upstream jitter, not a dead provider.
    //  - whole-stream 600s no-progress guard (default): plain TimeoutException
    //    → Permanent. A system-level hang must keep the strict fail-fast path.
    val phase2Ex: Long => Throwable =
      if transientPhase2 then age => StreamInactivityTimeout(age, s"LLM stream inactive for ${subsequent.toSeconds}s")
      else _ => new java.util.concurrent.TimeoutException(s"LLM stream inactive for ${subsequent.toSeconds}s")
    in =>
      fs2.Stream.eval(IO.ref(System.currentTimeMillis())).flatMap { lastActivity =>
        fs2.Stream.eval(IO.ref(false)).flatMap { gotFirst =>
          val main = in.evalTap(_ => lastActivity.set(System.currentTimeMillis()) *> gotFirst.set(true))
          // Check interval: use the shorter timeout / 5 (min 2s, max 30s)
          val shorterMs = math.min(firstToken.toMillis, subsequent.toMillis)
          val checkInterval = math.max(math.min(shorterMs / 5, 30000L), 500L).millis
          val watchdog = fs2.Stream
            .awakeEvery[IO](checkInterval)
            .evalMap { _ =>
              IO(System.currentTimeMillis()).flatMap { now =>
                lastActivity.get.flatMap { last =>
                  gotFirst.get.flatMap { first =>
                    val now2 = now
                    if first then
                      val age = effectiveElapsed(last, now2)
                      if age > subsequent.toMillis then IO.raiseError(phase2Ex(age))
                      else IO.unit
                    else if effectiveElapsed(last, now2) > firstToken.toMillis then IO.raiseError(firstEx)
                    else IO.unit
                  }
                }
              }
            }
            .drain
          main.concurrently(watchdog)
        }
      }

  end inactivityTimeout

  def createLlm(
    sessionOverrides: Ref[IO, Map[String, ModelCandidate]],
    options: Option[LlmOptions] = None,
    configRef: Option[Ref[IO, NebflowServiceConfig]] = None,
    sessionThinkingOverrides: Ref[IO, Map[String, nebflow.shared.ThinkingConfig]] = Ref.unsafe(Map.empty)
  ): IO[(LlmHandle[IO], ProviderRegistry, ProviderHealthMonitor, IO[Unit])] =
    // HTTP/1.1 pin (D1) — evidence, then judge-red:
    //   · Evidence: the 2026-08-11 upstream gateway incident (commit 3773699b —
    //     bad_record_mac TLS alerts on reused multiplexed connections; curl
    //     with a fresh connection per request never triggered it). That is an
    //     incident report, not a reproduction: the alert text and its
    //     frequency were never retained, and this peer (nginx/one-api style API
    //     gateway) has not been re-probed since ⇒ 未证. Do not read the
    //     neblink/Caddy probe (2026-09-12: 14/14 HTTP_2 200, 0 TLS alerts) as
    //     evidence here — different reverse proxy, and one green local window
    //     is not evidence a trap is absent.
    //   · Judge-red: a reproduced bad_record_mac / TLS alert on this path, or a
    //     GOAWAY / closed-reset bucket in the outbound-failure counters, or
    //     same-window h2 p95 > h1 p95 × 1.2 (n ≥ 100/arm). Only then revisit
    //     the pin; the documented next diagnostic step is disabling TLS 1.3
    //     session resumption (a switch for diagnosing, not a speed-up: it
    //     costs ~222 ms per cold request).
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, releaseDispatcher) =>
      // direct-connect 批（2026-11-19，作者令「把我配置的llm 都改直连」）：在
      // 装配本 client 前加载一次配置（**惰性：与原 config 读点同处 flatMap 内，
      // 仍在 IO 求值期执行，不改原时序**），按 `llm.providers.*.baseUrl` 的 host
      // 集构造直连选择器（命中 host 走 NO_PROXY，其余回落系统代理；未启用/无 host
      // ⇒ None 零行为变化），并安装到 providerProxySelector 供 per-attempt client
      // （makeAttemptTransport，请求期构建）读取。**重启后生效。**
      val config = Config.loadServiceConfig(options.flatMap(_.configPath))
      providerProxySelector = LlmProxyRouting.fromConfig(
        config,
        Defaults.LlmDirectConnect,
        () => llmProxyFallback.isFallbackActive
      )
      // 阶段 2 收编（2026-12-02）：shared client＋fs2 流 backend 的构造点进层
      // （HttpFaces.sttpStream，boot 期一次；version 钉 h1＝D1、connectTimeout 现读
      // Defaults.LlmConnectTimeoutSec——Hard-recovery §2.2 配套小修：half-open dial
      // 在 VPN 切换后必须 30s 内失败而不是无限挂起（JDK 缺省连接超时无限）、代理选择器
      // 挂装经 providerProxyFace——三者的构造期读数语义与改前逐字节一致）。
      // abort/close 释放纪律留在腿（grant.client）。
      val grant = HttpFaces.sttpStream(
        HttpFaces.SttpStreamRequest(
          name = "llm-shared",
          connectTimeout = Defaults.LlmConnectTimeoutSec.seconds,
          proxyFace = providerProxyFace,
          dispatcher = dispatcher
        )
      )
      val httpClient = grant.client
      // irical-gzip-retry 批（2026-12-02，A2）：host 级首字节前短退避重试档案——同 host
      // 全部 provider 条目共享（缺省 sub.lrical.com），send 抛错（首字节前）且 err ∈
      // {对端断连族, 建连超时} 才重试（1s/3s ≤2 次）；send 返回后绝不重试。非白名单 host
      // 逐字节直达底层后端（零行为变化）。详见 PreFirstByteRetryBackend。
      val backend = PreFirstByteRetryBackend.retryingBackend(grant.backend)
      // Release is idempotent: both the graceful `.guarantee` path (server
      // stopped normally) and the JVM shutdown hook (Ctrl+C / SIGTERM) call
      // it, and either may win the race. The guard makes the second call a
      // no-op. Order matters — abort in-flight HTTP FIRST:
      //   1. httpClient.shutdownNow() — JDK 21+ API. Aborts non-completed
      //      requests at the TCP level (closes the selector + channels), so
      //      the provider stops generating/billing the response for a request
      //      whose turn is already gone. Before this, Ctrl+C ran only the
      //      daemon hook: the sttp backend never closed the client
      //      (usingClient sets closeClient=false → backend.close() is a no-op)
      //      and in-flight FS2/sttp exchanges kept running until the JVM
      //      halted on its own — token spend continued.
      //      Below 21 the method doesn't exist — reflection probe degrades to
      //      close() (also JDK 21+, so a no-op there). close() waits for
      //      in-flight exchanges to complete rather than aborting them, but at
      //      least releases resources. Both calls go through reflection (see
      //      abortHttpClient / closeHttpClient) because this tree compiles with
      //      -release:17 so the jar stays loadable on a 17 JVM — without it the
      //      raw call compiles on a 21 build but throws NoSuchMethodError / is
      //      an API-surface violation.
      //   2. closeHttpClient(httpClient) — best-effort close of cached/open connections.
      //   3. backend.close() — no-op for a user-provided client, kept for
      //      symmetry in case a backend-owned client is introduced later.
      //   4. releaseDispatcher — cancels dispatcher fibers.
      val doRelease: IO[Unit] =
        IO(abortHttpClient(httpClient)) *>
          IO(closeHttpClient(httpClient)) *>
          IO(backend.close()) *>
          releaseDispatcher
      val releasedRef: Ref[IO, Boolean] = Ref.unsafe(false)
      val release: IO[Unit] =
        releasedRef.modify {
          case false => (true, doRelease)
          case true => (true, IO.unit)
        }.flatten
      IO.pure(backend).flatMap { backend =>
        // config 已在上面（装配直连选择器时）加载 —— 同一值复用，不重复读盘。
        val cfgRef: Ref[IO, NebflowServiceConfig] = configRef.getOrElse(Ref.unsafe(config))
        val registry = ProviderRegistry(cfgRef, backend)
        val healthMonitor = ProviderHealthMonitor(registry)
        // visionfix (甲): `EmptyCompletionTracker` was removed with the batch
        // (keyword heuristic + runtime demotion + models.json write-back).
        val result =

          /**
           * WebSearch P0: provider-native search injection for one candidate
           * — resolved per-candidate so a fallback switch drops the previous
           * provider's injection. The gate semantics (searchAllowed /
           * tools.isDefined / OpenAI-only) live in the pure resolver and
           * are unit-tested there (SearchProviderResolver.searchInjectionFor).
           */
          def searchInjectionFor(
            req: LlmRequest,
            candidate: ModelCandidate
          ): Option[ProviderSearchKind] =
            SearchProviderResolver.searchInjectionFor(
              req.searchAllowed,
              req.tools,
              candidate.provider.protocol,
              candidate.providerId,
              candidate.provider.baseUrl
            )

          /**
           * thinking-config 批（2026-10-28，设计 §4.1/§4.2）：按候选把思考语义
           * 解析成 [[ResolvedThinking]]（adapter wire 翻译表的单点输入）。
           *
           *  - 三层继承：model 层 > provider 层 > 全局（`ThinkingMode
           *    .resolveEffective` 逐字段就近）；全局基座从 req.thinking 语义
           *    载体恢复（worker 帽 / MaxThinkingBudget 钳已在其上游应用，此处
           *    不重复钳）。
           *  - 能力类：model `thinkingKind` > provider `thinkingKind` > 模型族
           *    启发——显式配置永远赢。
           *  - 层级 `enabled=false` 只能降不能升：全局 master off 不可被 layer
           *    复活（AnthropicAdapter.wireThinkingOn 的保守语义），这里解析出的
           *    enabled 只用于「layer 显式关」这条腿。
           *
           * req.thinking 缺省（辅助面不走此处；LlmRequest 面恒 Some）→ None =
           * adapter 族启发兜底。
           * 载体读数面：type/budget_tokens 之外，2026-10-31 起可读回请求构造点
           * deepMerge 的 per-request `effort` 档（ask 会话思考低档腿）——键缺席 =
           * 无低档诉求，三层继承语义不变。
           */
          def prepareThinkingFor(
            req: LlmRequest,
            candidate: ModelCandidate,
            sessionThinkingOverride: Option[nebflow.shared.ThinkingConfig] = None
          ): (Option[io.circe.Json], Option[ResolvedThinking]) =
            val prepared = req.thinking.map { t =>
              val global = nebflow.shared.ThinkingConfig(
                enabled = t.hcursor.get[String]("type").toOption.contains("enabled"),
                budgetTokens = t.hcursor
                  .get[Int]("budget_tokens")
                  .toOption
                  .getOrElse(Defaults.SubagentThinkingBudgetCap),
                // ask 思考低档腿（2026-10-31 换装批）：请求构造点（AgentSessionExecution
                // askThinkingJson）为 ask 会话 deepMerge 的 per-request effort 档——
                // 键缺席（一切非 ask 会话）⇒ None，原三层继承语义逐字节不变。
                effort = t.hcursor.get[nebflow.shared.ThinkingEffort]("effort").toOption,
                clearThinking = t.hcursor.get[Boolean]("clearThinking").toOption
              )
              val resolved = sessionThinkingOverride match
                case Some(sessionTc) =>
                  val effectiveEffort =
                    if !sessionTc.enabled then None
                    else t.hcursor.get[nebflow.shared.ThinkingEffort]("effort").toOption.orElse(sessionTc.effort)
                  nebflow.shared.ThinkingMode.resolveEffective(None, None, sessionTc.copy(effort = effectiveEffort))
                case None =>
                  nebflow.shared.ThinkingMode.resolveEffective(
                    candidate.thinking,
                    candidate.provider.thinking,
                    global
                  )
              val kind = candidate.thinkingKind
                .orElse(candidate.provider.thinkingKind)
                .getOrElse(nebflow.shared.ThinkingFamily.forModel(candidate.model))
              val cap =
                req.subagentThinkingBudgetCap.fold(Defaults.MaxThinkingBudget)(math.min(_, Defaults.MaxThinkingBudget))
              val capped = math.min(resolved.budgetTokens, cap)
              if capped != resolved.budgetTokens then
                // irical-stability 批（2026-12-01）：按 (provider, model, requested, effective)
                // 去重——同组 clamp 只 WARN 一次（失败重投/多候选反复触发同一组合时不再刷屏）。
                val clampKey = s"${candidate.providerId}|${candidate.model}|${resolved.budgetTokens}|$capped"
                if thinkingClampLogSeen.putIfAbsent(clampKey, java.lang.Boolean.TRUE) == null then
                  NebflowLogger
                    .forName("nebflow.llm.thinking")
                    .warnSync(
                      s"thinking budget clamped: provider=${candidate.providerId} model=${candidate.model} requested=${resolved.budgetTokens} effective=$capped"
                    )
              val carrier =
                if t.isNull then t else t.deepMerge(io.circe.Json.obj("budget_tokens" -> io.circe.Json.fromInt(capped)))
              (carrier, ResolvedThinking(kind, resolved.enabled, resolved.effort, resolved.clearThinking))
            }
            (prepared.map(_._1), prepared.map(_._2))
          end prepareThinkingFor

          /**
           * 候选账本（缺陷批 2026-11-05，作者报障「fallback 队列里明明有可用模型，
           * 却报所有模型不可用」）：把「被跳过的候选 + 原因」并进一本账，同 ref
           * 只留第一条原因（顺序 = 配置层级 → 时段 → 健康面）。
           */
          def mergeSkips(
            base: List[(String, CandidateSkipCause)],
            more: List[(String, CandidateSkipCause)]
          ): List[(String, CandidateSkipCause)] =
            (base ++ more).foldLeft(List.empty[(String, CandidateSkipCause)]) { (acc, cur) =>
              if acc.exists(_._1 == cur._1) then acc else acc :+ cur
            }

          /**
           * 请求入口账本落盘：每个被跳候选一行原因；**静默排除**（配置可见、未
           * disabled、却既不在链上也没有原因）单独 ERROR 报警——这一行出现即证明
           * 「有人偷偷把候选扔了」，是作者报障的机器可判形态。
           */
          def logCandidateLedger(
            req: LlmRequest,
            expected: List[String],
            chain: List[String],
            skipped: List[(String, CandidateSkipCause)]
          ): IO[Unit] =
            val d = CandidateDisposition(chain, Nil, skipped, expected)
            val silent = d.silentExclusions
            val alarm =
              if silent.isEmpty then IO.unit
              else
                logger.error(
                  s"SILENT-EXCLUSION session=${req.sessionId} agent=${req.agentId}: " +
                    s"${silent.size} configured candidate(s) dropped with NO recorded reason — " +
                    silent.sorted.mkString(", ") +
                    s" (chain=${chain.size}, skipped=${skipped.size})"
                )
            val skipsLine =
              logger.info(s"candidate ledger session=${req.sessionId} selected=${chain.mkString(",")} — ${d.summary}")
            alarm *> skipsLine
          end logCandidateLedger

          val handle = new LlmHandle[IO]:

            /**
             * 请求入口候选账本的 **seeded 层单点**（模型路由记账批 2026-11-18）——
             * 流面 `sendStream` 与非流面 `send` 共用同一实现。
             *
             * 为什么必须是单点（作者令：UI / 报告面与实际解析不一致或误导必须修）：
             * 两面此前各自拼这张账本，非流面带 `allowlistExclusionsFor` 一腿、流面
             * 漏掉 ⇒ 流面账本里「配置可见、未 disabled、但不在本请求生效链上」的模型
             * **一条原因都没有** ⇒ `expected - chain - skipped` 恒非空
             * （[[nebflow.shared.CandidateDisposition.silentExclusions]]）⇒ 每个流式
             * 请求都打一行 `SILENT-EXCLUSION … dropped with NO recorded reason` 的
             * ERROR 假报（现网实测 4036 行/日；非流面同形请求零告警），链穷尽时
             * 终局处置表还对作者谎称 `M SILENTLY EXCLUDED (… this is a bug, not
             * provider failure)` —— 说的却是从未进过路由的配置模型。
             *
             * 账本口径 = **实际生效路由**（`llm.fallback.preferred`，fallback 废除批
             * 后链深恒 1）与「配置可见全集」[[ProviderRegistry.expectedCandidateRefs]]
             * 的逐条差额，每条都带原因：配置级剔除（disabled / 不在配置）+
             * `not in selected chain` + 派发钉链剔除（`req.pinSkips` = spawn 时因
             * provider 满载被链首扫描剔出的候选，`PinnedChain.preExcluded`，本就是
             * 请求前的事实）。没有它，这些候选既不在链上也没有原因 ⇒ 假 SILENTLY
             * EXCLUDED（现网实证 UTSC/glm-5.3-flash）。缺省 Nil = 既有行为零变化。
             */
            def seededSkipLedger(
              req: LlmRequest,
              candidates: List[ModelCandidate],
              droppedKnown: List[(String, CandidateSkipCause)],
              schedSkips: List[(String, CandidateSkipCause)]
            ): IO[List[(String, CandidateSkipCause)]] =
              for
                configSkips <- registry.configLevelExclusions()
                // Use the pre-gate effective chain: a session override replaces the role chain.
                chainRefs = candidates.map(c => s"${c.providerId}/${c.model}")
                globalAllowlistSkips <- registry.allowlistExclusionsFor(chainRefs, None)
              yield droppedKnown ++ schedSkips ++ configSkips ++ globalAllowlistSkips ++ req.pinSkips

            def send(req: LlmRequest): IO[LlmResponse] =
              val start = System.currentTimeMillis()
              // worker-executor-only 批（作者令 2026-11-29 20:38：从机禁 LLM）：
              // 引擎层角色门在**任何供应商接触之前**拒绝——不靠 prompt/UI/无 key，
              // 从机即使配好了 providers 也在此被拒。Uninstalled（spec 树）放行。
              nebflow.core.ExecutorRoleGate.check(s"llm.runtime.send:${req.sessionId}").flatMap { _ =>
                (for
                  overrides <- sessionOverrides.get
                  sessionThinkingOverride <- sessionThinkingOverrides.get.map(_.get(req.sessionId))
                  // 🔴 请求路径取**未滤**链（model-schedule-unavailable 批）：全受限
                  // 终局判定需要完整受限清单——链出口先滤会把受限信息丢成「空链」，
                  // 流面就会落进 120s 全灭闸等待而非带原因快失败。
                  baseCandidates <- registry.getCandidatesForAgentUnfiltered(req.agentModel)
                  regCandidates <- nebflow.llm.ModelDecision.requestRules(registry, req, baseCandidates)
                  // An explicit session choice is the entire chain, not a suggestion
                  // to prepend to the role model. Failure must not switch models.
                  candidates = overrides.get(req.sessionId).fold(regCandidates)(List(_))
                  // #33: drop stale session overrides whose provider was removed
                  // by a config hot-reload — graceful skip, never "Unknown provider".
                  // 缺陷批 2026-11-05：带原因版本——被剔候选进账本（不静默消失）。
                  knownRes <- registry.filterKnownProvidersDetailed(candidates)
                  (filtered, droppedKnown) = knownRes
                  // 时段闸补滤（model-schedule-unavailable 批）：override 候选只有
                  // 这里能拦住；全受限在此显式报错（带原因）。
                  schedRes <- applyScheduleGateDetailed(filtered, registry)
                  (schedAvailable, schedSkips) = schedRes
                  // 请求入口账本 seeded 层 = 流面/非流面**单一实现**（[[seededSkipLedger]]）：
                  // 配置级剔除 + 「不在本请求生效链上」(`not in selected chain`) +
                  // 派发钉链剔除，逐条带原因。
                  seededSkips <- seededSkipLedger(req, candidates, droppedKnown, schedSkips)
                  // 审计基准 = 配置可见全集（model-eligibility 批）：未授权 ref 由
                  // seededSkipLedger 逐条带原因进账本，因此「配置里有、本请求没试」
                  // 不再沉默——不需要把基准收窄成已解析候选集（收窄反而看不见真丢件）。
                  expected <- registry.expectedCandidateRefs()
                  healthSkipped <- healthMonitor.filterCandidatesDetailed(schedAvailable)
                  (up, healthSkips) = healthSkipped
                  allSkips = mergeSkips(
                    seededSkips,
                    healthSkips.map { case (c, cause) => s"${c.providerId}/${c.model}" -> cause }
                  )
                  _ <- logCandidateLedger(req, expected, candidates.map(c => s"${c.providerId}/${c.model}"), allSkips)
                  // Empty/unresolvable per-session chains must be visible as a distinct
                  // configuration failure, not merely as an exhausted-provider symptom.
                  _ <-
                    if candidates.isEmpty then
                      logger.error(
                        s"MODEL-CHAIN-EMPTY session=${req.sessionId} agent=${req.agentId} " +
                          s"layer=${nebflow.core.ModelRoles.slotOfSessionId(Some(req.sessionId), nebflow.core.delegate.DelegateRegistry.rawModeOf(Some(req.sessionId))).getOrElse(req.agentId)}: " +
                          s"no explicit model; old behavior would select ${nebflow.core.SchemePolicy.legacySeedCandidate().getOrElse("none")}; " +
                          "dispatch rejected; configure a model explicitly"
                      )
                    else IO.unit
                  _ <- IO.raiseWhen(up.isEmpty)(
                    new FallbackExhaustedError(
                      Nil,
                      hadImage = hadImageIn(req.messages),
                      disposition = Some(CandidateDisposition(Nil, Nil, allSkips, expected))
                    )
                  )
                  result <- Fallback
                    .tryProviderWithFallback[AdapterResponse](
                      up,
                      candidate =>
                        val (cappedThinking, resolvedThinking) =
                          prepareThinkingFor(req, candidate, sessionThinkingOverride)
                        // visionfix (甲): no pre-send rewriting. Images are sent
                        // verbatim on every candidate — whether the endpoint accepts
                        // them is decided by the provider, not by a local heuristic.
                        //
                        // kernel-spec 批（2026-11-19）：wire 参数不再就地构造——
                        // 统一内核的 `LlmKernel.assemble` 是**全仓唯一**的
                        // `SendMessageParams` 构造点（K1）；断点策略显式声明 =
                        // `Conversation`（稳定 system + 末工具 + 持久历史尾，C1–C4
                        // 逐字原状）。
                        val kernelCall = LlmKernel.KernelCall(
                          site = KernelCallSites.MainAgent,
                          systemPrefix = LlmKernel.declaredPrefix(req.systemStable),
                          messages = req.messages,
                          source = LlmKernel.CandidateSource.Slot(req.agentModel),
                          requestOnlyContext = req.requestOnlyContext,
                          systemDynamic = req.systemDynamic,
                          tools = req.tools,
                          thinking = cappedThinking,
                          thinkingResolved = resolvedThinking,
                          providerSearch = searchInjectionFor(req, candidate),
                          contextWindow = Some(candidate.contextWindow),
                          sessionId = Some(req.sessionId),
                          agentId = Some(req.agentId)
                        )
                        for
                          adapter <- registry.getAdapter(candidate.providerId)
                          resp <- adapter.sendMessage(LlmKernel.assemble(kernelCall, candidate))
                        yield resp
                        end for
                      ,
                      // 429 反应式并发闸批（作者令 2026-10-29 21:32）：非流面同流面喂入——
                      // onAttempt 每次失败分类恰好调用一次（成功通知 reason=Unknown 在
                      // 限流器内部自判为 no-op；总闸关 / 配额体 / 非账户级响应体同判
                      // no-op）。账户键 = providerId 现读当前配置的 baseUrl（热读）。
                      onAttempt = Some(attempt =>
                        registry.baseUrlOf(attempt.providerId).flatMap {
                          case Some(baseUrl) =>
                            registry.throttle.onRateLimitSignal(
                              baseUrl,
                              attempt.reason.getOrElse(FailoverReason.Unknown),
                              attempt.message.getOrElse("")
                            )
                          case None => IO.unit
                        }
                      ),
                      // 5xx 归批（2026-11-05）：非流面同流面口径——上游暂时不可用
                      // （500/502/503/504/550）走**冷却窗 + 指数退避**，不 markDown
                      // （探测空历史必成功 ⇒ 秒回 UP ⇒ 下一发再 5xx 的 flap 风暴）。
                      // 其余分类（Auth/404/EmptyStream 等确证死亡）维持 markDown。
                      onProviderExhausted = Some((c, cls) =>
                        if cls.reason == FailoverReason.ServerError then
                          healthMonitor.coolDown(c.providerId, c.model, "upstream 5xx (non-stream)")
                        // irical-stability 批（2026-12-01）：非流面同流面分流——确证死亡
                        // （Auth/404）立即 markDown；瞬时断链连续 3 次才 DOWN（markUp 清零）。
                        else if cls.reason == FailoverReason.Auth || cls.reason == FailoverReason.ModelNotFound then
                          healthMonitor.markDown(
                            c.providerId,
                            c.model,
                            nebflow.core.LlmLogWriter.redactSecrets(
                              s"provider exhausted (${cls.reason})" +
                                cls.message.map(m => s": ${m.take(300)}").getOrElse("")
                            )
                          )
                        else
                          healthMonitor.recordConsecutiveFailure(
                            c.providerId,
                            c.model,
                            nebflow.core.LlmLogWriter.redactSecrets(
                              s"provider exhausted (${cls.reason})" +
                                cls.message.map(m => s": ${m.take(300)}").getOrElse("")
                            )
                          )
                      )
                    )
                    // 缺陷批 2026-11-05：非流面终局错误同样带账本——否则这条腿又变成
                    // 「只说试过谁、不说漏了谁」的老形态。chain 取**健康面过滤前**的
                    // 候选（schedAvailable）：账本要的是「进链的全体」，不是「最后能试的」，
                    // 否则被健康面跳过的候选会既不在 chain 也不在 tried 里，形态被判成
                    // all-providers-failed（今天报障的误导源头）。
                    .adaptError { case e: FallbackExhaustedError =>
                      e.withDisposition(
                        CandidateDisposition(
                          chain = schedAvailable.map(c => s"${c.providerId}/${c.model}"),
                          tried = e.attempts.map(a => s"${a.providerId}/${a.model}").distinct,
                          skipped = allSkips,
                          expected = expected
                        )
                      )
                    }
                  // 修 2026-10-21 「恢复不回绿」腿②（非流面）：调用成功即清除——
                  // 与流面 winner 同一事件语义：并发请求中途写入的 Down 标记在
                  // 本请求成功时点清除；本就 Up 时为 no-op。
                  _ <- healthMonitor.markUp(result.usedCandidate.providerId, result.usedCandidate.model)
                yield result).flatMap { result =>
                  val durationMs = System.currentTimeMillis() - start
                  val failedAttempts = result.attempts.filter(_.reason.isDefined)
                  val fallbackChain =
                    if failedAttempts.nonEmpty then
                      Some(
                        result.attempts
                          .map(a => FallbackStep(a.providerId, a.model, a.reason.map(_.toString), a.durationMs))
                      )
                    else None

                  // cache-hit 批（2026-11-06）：非流腿命中率聚合读数（面板同口径）。
                  CacheStats.record(result.usedCandidate.providerId, result.usedCandidate.model, result.data.usage)
                  // cache-warmup 批（2026-11-06）：同点位归因落账（miss 归因/账目分列，
                  // 见 [[CacheAttribution]]——与 CacheStats 同数据源，双记但不双算）。
                  CacheAttribution.observeUsage(
                    req.sessionId,
                    result.usedCandidate.providerId,
                    result.usedCandidate.model,
                    result.data.usage,
                    requestId = req.requestId
                  )

                  IO.pure(
                    LlmResponse(
                      reply = result.data.reply,
                      toolCalls = result.data.toolCalls,
                      usage = result.data.usage,
                      meta = LlmMeta(
                        sessionId = req.sessionId,
                        agentId = req.agentId,
                        providerId = result.usedCandidate.providerId,
                        model = result.usedCandidate.model,
                        durationMs = durationMs,
                        fallbackChain = fallbackChain,
                        contextWindow = Some(result.usedCandidate.contextWindow)
                      ),
                      searchInfo = result.data.searchInfo
                    )
                  )
                }
              }
            end send

            def sendStream(
              req: LlmRequest,
              onAttempt: Option[nebflow.shared.FallbackAttempt => IO[Unit]] = None
            ): fs2.Stream[IO, StreamChunk] =
              // worker-executor-only 批（作者令 2026-11-29 20:38：从机禁 LLM）：
              // 流式腿同一门——拒绝发生在 registerInflight/供应商装配之前，
              // 从机上没有任何模型流量出网。Uninstalled（spec 树）放行。
              fs2.Stream
                .eval(nebflow.core.ExecutorRoleGate.check(s"llm.runtime.sendStream:${req.sessionId}"))
                .flatMap { _ =>
                  // Shutdown-abort wiring (Task 2): register an abort signal for
                  // this request; a JVM shutdown hook / graceful-cleanup guarantee
                  // completes it, interrupting the stream (and the underlying
                  // sttp/FS2 HTTP request) with ShutdownAbort. Unregistered on
                  // finalize whether the stream completes, fails or is aborted.
                  fs2.Stream
                    .eval(
                      registerInflight(Some(req.sessionId)).flatTap { case (key, _) =>
                        // Intake trace — makes "request accepted but never fired"
                        // visible in the sse logs.
                        nebflow.core.LlmLogWriter.logIntake(key, req.sessionId, req.agentId)
                      }
                    )
                    .flatMap { case (key, halt) =>
                      fs2.Stream
                        .eval(
                          for
                            overrides <- sessionOverrides.get
                            sessionThinkingOverride <- sessionThinkingOverrides.get.map(_.get(req.sessionId))
                            // 🔴 请求路径取**未滤**链（model-schedule-unavailable 批）：
                            // 全受限终局判定需要完整受限清单——链出口先滤会把受限信息
                            // 丢成「空链」，流面就会落进 120s 全灭闸等待而非带原因快失败。
                            baseCandidates <- registry.getCandidatesForAgentUnfiltered(req.agentModel)
                            regCandidates <- nebflow.llm.ModelDecision.requestRules(registry, req, baseCandidates)
                            // A manual session choice replaces the role chain entirely.
                            candidates = overrides.get(req.sessionId).fold(regCandidates)(List(_))
                            // #33: same graceful skip as the non-streaming path.
                            // 缺陷批 2026-11-05：带原因版本（进候选账本）。
                            knownRes <- registry.filterKnownProvidersDetailed(candidates)
                            (filtered, droppedKnown) = knownRes
                            // 时段闸补滤（model-schedule-unavailable 批）：同非流面——
                            // override 候选在此拦住；全受限在健康检查**之前**快失败
                            // （带原因），不进 120s 全灭闸等待。
                            schedRes <- applyScheduleGateDetailed(filtered, registry)
                            (schedAvailable, schedSkips) = schedRes
                            // 请求入口账本 seeded 层 = 流面/非流面**单一实现**（[[seededSkipLedger]]）：
                            // 本面此前漏掉配置级 authorization 腿（`allowlistExclusionsFor`），
                            // 「配置可见、未 disabled、却不在本请求生效链上」的模型因此一条原因
                            // 都没有 ⇒ `silentExclusions` 恒非空 ⇒ 每个流式请求一行
                            // SILENT-EXCLUSION ERROR 假报，链穷尽时终局处置表还对作者谎称
                            // 「SILENTLY EXCLUDED … this is a bug」（说的却是从未进过路由的
                            // 配置模型）。改由单点出账，两面结构上不可再分叉。
                            seededSkips <- seededSkipLedger(req, candidates, droppedKnown, schedSkips)
                            // 审计基准同非流面 = 配置可见全集（model-eligibility 批；
                            // fallback 废除批不改该基准——未授权/未配置 ref 各有带原因记账）。
                            expected <- registry.expectedCandidateRefs()
                            _ <- logCandidateLedger(
                              req,
                              expected,
                              candidates.map(c => s"${c.providerId}/${c.model}"),
                              seededSkips
                            )
                            _ <-
                              if candidates.isEmpty then
                                logger.error(
                                  s"MODEL-CHAIN-EMPTY session=${req.sessionId} agent=${req.agentId} " +
                                    s"layer=${nebflow.core.ModelRoles.slotOfSessionId(Some(req.sessionId), nebflow.core.delegate.DelegateRegistry.rawModeOf(Some(req.sessionId))).getOrElse(req.agentId)}: " +
                                    s"no explicit model; old behavior would select ${nebflow.core.SchemePolicy.legacySeedCandidate().getOrElse("none")}; " +
                                    "dispatch rejected; configure a model explicitly"
                                )
                              else IO.unit
                          yield (schedAvailable, seededSkips, expected, sessionThinkingOverride)
                        )
                        .flatMap { case (candidates, seededSkips, expectedRefs, sessionThinkingOverride) =>

                          // irical-stability 批（2026-12-01）：流面单候选瞬时重试预算从
                          // Fallback.MaxRetries(1) 提到可配默认 4（`Defaults.LlmTransientMaxRetries`，
                          // sysprop `nebflow.llm.transientMaxRetries` 覆盖）——中转直连实测
                          // 偶发 ConnectionReset/ReadException（~5s/~19s SSLEOF 窗），一次失败
                          // 即换链把可用候选过早烧掉；退避阶梯
                          // 500ms→1s→2s→4s（`LlmTransientInitialBackoffMs` × 2，封顶
                          // `LlmTransientMaxBackoffMs`）。
                          val maxRetries = Defaults.LlmTransientMaxRetries

                          fs2.Stream.eval(IO.ref(false)).flatMap { lockedRef =>
                            fs2.Stream.eval(IO.ref(List.empty[FallbackAttempt])).flatMap { failureRef =>
                              fs2.Stream.eval(IO.ref(Option.empty[ModelCandidate])).flatMap { winnerRef =>
                                // 候选账本（缺陷批 2026-11-05）：被跳过的候选与原因，
                                // 每进一次健康检查就追加（同 ref 只留首条）。
                                fs2.Stream.eval(IO.ref(seededSkips)).flatMap { skippedRef =>
                                  // visionfix (甲): the `messagesRef` / `imageStrippedRef`
                                  // wrappers that used to sit here existed only for the
                                  // PreSendChecker strip and the PostEmptyRecovery retry.
                                  // Both are gone, so `req.messages` is authoritative and
                                  // constant for the whole attempt chain — no Ref needed.

                                  /**
                                   * 案① A1：候选身份键（`providerId/model`）——「本轮已尝试候选集合」
                                   * 的元素形态，只用于事实面（日志/终局错误）与空集护栏。
                                   */
                                  def candidateKey(c: ModelCandidate): String = s"${c.providerId}/${c.model}"

                                  // Health-check wrapper: filters candidates by health state.
                                  // If all are Down, notifies the frontend and blocks until
                                  // at least one provider recovers, then re-filters.
                                  //
                                  // 案① A2 (chain-llmstall-fix, 2026-09-21 作者绿灯)：本 wrapper 携带
                                  // **全链失败轮次** `round`（1-based）。它现在只从 tryCandidate 的
                                  // 「本轮全部候选都已被试过」出口被再次进入，且该出口带轮次上限
                                  // （见 tryCandidate `case Nil`）⇒ 入口调用点（下方 `attemptWithHealthCheck`）
                                  // 用默认轮次 1 起跑。
                                  def attemptWithHealthCheck(round: Int = 1): fs2.Stream[IO, StreamChunk] =
                                    // 缺陷批 2026-11-05（作者令第 5 条）：**空链**是配置问题，
                                    // 不是供应商问题——不许落进 120s 全灭闸等待，直接终态
                                    // （no-eligible-providers / all-skipped + 处置表）。
                                    if candidates.isEmpty then
                                      fs2.Stream.eval(skippedRef.get).flatMap { skips =>
                                        val disposition = CandidateDisposition(Nil, Nil, skips, expectedRefs)
                                        fs2.Stream.eval(
                                          logger.warn(s"Stream: empty candidate chain — ${disposition.summary}")
                                        ) *> fs2.Stream.raiseError[IO](
                                          new FallbackExhaustedError(
                                            Nil,
                                            hadImage = hadImageIn(req.messages),
                                            disposition = Some(disposition)
                                          )
                                        )
                                      }
                                    else
                                      fs2.Stream.eval(healthMonitor.filterCandidatesDetailed(candidates)).flatMap {
                                        case (Nil, skippedNow) =>
                                          // 健康面/软回避窗挡掉的候选全部记账（带原因），
                                          // 再进全灭等待（探测恢复语义不变）。
                                          val down = skippedNow.collect { case (c, CandidateSkipCause.HealthDown(_)) =>
                                            c
                                          }
                                          val record = skippedRef.update(prev =>
                                            mergeSkips(
                                              prev,
                                              skippedNow.map { case (c, cause) =>
                                                s"${c.providerId}/${c.model}" -> cause
                                              }
                                            )
                                          )
                                          val notifyDown = onAttempt.traverse_(
                                            _.apply(
                                              FallbackAttempt(
                                                providerId = "",
                                                model = "",
                                                reason = None,
                                                permanence = None,
                                                durationMs = 0,
                                                retriesUsed = 0,
                                                timestamp = java.time.Instant.now().toString,
                                                message = Some("所有模型不可用，等待恢复中...")
                                              )
                                            )
                                          )
                                          // Probe Down candidates immediately instead of waiting for the
                                          // next background cycle — cuts worst-case recovery from ~2min to ~15s.
                                          fs2.Stream
                                            .eval(
                                              record *> notifyDown *> healthMonitor.probeNow(down) *> {
                                                healthMonitor
                                                  .waitForAnyUp(candidates)
                                                  // All candidates Down and none recovered within one probe
                                                  // cycle — surface the failure instead of blocking forever.
                                                  // Re-mapped to AllProvidersDownTimeout (Transient) so the
                                                  // agent-level llm-fail retry fires; a raw TimeoutException
                                                  // is classified Permanent and would kill the turn.
                                                  .timeout(ProviderHealthMonitor.ProbeIntervalSec.seconds)
                                                  .recoverWith { case _: java.util.concurrent.TimeoutException =>
                                                    // 缺陷批 2026-11-06（作者令「全 skip 给逐候选原因汇总」）：
                                                    // 超时表用**累计账本**（skippedRef = seeded 配置/时段/钉链层
                                                    // + 各轮健康面跳过），不再只用本轮 skippedNow——否则
                                                    // 派发钉链剔除（provider-full）这类 seeded 层会被踢出表外，
                                                    // 冻结通知又变黑箱（2026-11-06 现网形态）。
                                                    skippedRef.get.flatMap { skips =>
                                                      // 作者令 2026-12-05 08:48（「不是应该报实际在用然后
                                                      // 无法使用的那个模型吗」）：账本必须随错误一起带出——
                                                      // 失败卡据此判定「本次到底有没有发起过请求」，不再拿
                                                      // agent.json 的 preferred 顶替（现网形态 = 20 候选全
                                                      // skip，卡头却挂 IricalClaude/claude-haiku-5-5）。
                                                      val disposition =
                                                        CandidateDisposition(Nil, Nil, skips, expectedRefs)
                                                      IO.raiseError(
                                                        new AllProvidersDownTimeout(
                                                          ProviderHealthMonitor.ProbeIntervalSec * 1000L,
                                                          Some(
                                                            s"no candidate could be tried — every candidate on the chain was skipped:\n${disposition.render()}"
                                                          ),
                                                          disposition = Some(disposition)
                                                        )
                                                      )
                                                    }
                                                  }
                                              }
                                            )
                                            .flatMap { _ =>
                                              val notifyUp = onAttempt.traverse_(
                                                _.apply(
                                                  FallbackAttempt(
                                                    providerId = "",
                                                    model = "",
                                                    reason = Some(FailoverReason.Unknown),
                                                    permanence = None,
                                                    durationMs = 0,
                                                    retriesUsed = 0,
                                                    timestamp = java.time.Instant.now().toString,
                                                    message = Some("模型已恢复，继续处理...")
                                                  )
                                                )
                                              )
                                              fs2.Stream.eval(notifyUp).drain ++ attemptWithHealthCheck(round)
                                            }
                                        case (up, skippedNow) =>
                                          // 新一轮：已尝试集合清空（`remaining = up` 是本链的**全量**候选），
                                          // 轮次原样传入——轮次只在「一轮全部候选试完」时递增。
                                          // 健康面挡掉的候选记账后再起跑（不静默）。
                                          fs2.Stream
                                            .eval(
                                              skippedRef.update(prev =>
                                                mergeSkips(
                                                  prev,
                                                  skippedNow.map { case (c, cause) =>
                                                    s"${c.providerId}/${c.model}" -> cause
                                                  }
                                                )
                                              )
                                            )
                                            .flatMap(_ =>
                                              tryCandidate(
                                                up,
                                                maxRetries,
                                                Defaults.LlmTransientInitialBackoffMs,
                                                Set.empty,
                                                round
                                              )
                                            )
                                      }

                                  def tryCandidate(
                                    remaining: List[ModelCandidate],
                                    retriesLeft: Int = maxRetries,
                                    backoffMs: Long = Defaults.LlmTransientInitialBackoffMs,
                                    // 案① A1（chain-llmstall-fix）：本轮**已尝试候选集合**（`provider/model`）。
                                    // 只增不减、只在换轮时清空；用途 = ① 终局判定「这轮到底试没试过东西」
                                    // （空集 = 一次都没试 ⇒ 不得再进健康检查环，直接终态）② 终局日志/错误的
                                    // 事实面（「试过谁」可读）。
                                    attempted: Set[String] = Set.empty,
                                    // 案① A1/A2：全链失败轮次（1-based）。与 attemptWithHealthCheck 的
                                    // `round` 同源——见其 `case Nil` 出口。
                                    round: Int = 1
                                  ): fs2.Stream[IO, StreamChunk] =
                                    remaining match
                                      case Nil =>
                                        // 本轮所有候选都已试过（或本轮起始候选集为空）。
                                        //
                                        // 病（2026-09-21 硬杀波定谳）：全链 provider 永久错误（400 Format ⇒
                                        // fallback.scala `formatClassification` 恒 `evict=false`）时无人被 markDown ⇒
                                        // `attemptWithHealthCheck` 的 filterCandidates 返回**同一全链** ⇒
                                        // `tryCandidate(up)` 重投全链 ⇒ 无计数 / 无退避 / 无终态的闭环：
                                        // 不产 chunk、不抛错 ⇒ AgentActor.lastActivityMs 冻结 ⇒
                                        // TaskStuckWatcher 在 600s 判 agent-stale ⇒ L1 hard-cancel（StuckAbort）
                                        // ⇒ 节点 failed。现场读数：单日 11,102 条 `permanent error (Format)`、
                                        // 13 个节点同型被杀。
                                        //
                                        // 停药（A1+A2）：轮次上限 + 「本轮一枚都没试过」的 fail-closed 护栏。
                                        // 上限 = Fallback.MaxChainRounds（≥2 ⇒ 既有 FormatErrorNoEvictSpec T1
                                        // 「A 命中恰好 1 次 + B 成功」的**轮内**语义逐字不变）。
                                        if round >= Fallback.MaxChainRounds || attempted.isEmpty then
                                          fs2.Stream.eval(failureRef.get).flatMap { failures =>
                                            // 缺陷批 2026-11-05（作者令第 2/4/5 条）：终局判词必须
                                            // 分形态——只有「链上每一个候选都被真实试过且全败」才
                                            // 允许说 All providers failed；被跳过（健康面/软回避窗/
                                            // 时段窗/配置）的候选连同原因进同一张账本表，随错误送到
                                            // 作者的通知面（delegate 冻结文案 = err.getMessage）。
                                            fs2.Stream.eval(skippedRef.get).flatMap { skips =>
                                              val disposition = CandidateDisposition(
                                                chain = candidates.map(candidateKey),
                                                tried = failures
                                                  .map(a => s"${a.providerId}/${a.model}")
                                                  .filter(_.nonEmpty)
                                                  .distinct,
                                                skipped = skips,
                                                expected = expectedRefs
                                              )
                                              fs2.Stream.eval(
                                                logger.warn(
                                                  s"Stream: candidate chain exhausted after $round round(s) " +
                                                    s"(cap ${Fallback.MaxChainRounds}) — failing fast instead of " +
                                                    s"re-entering the health-check loop " +
                                                    s"[providers attempted: ${failures.size} attempt(s), " +
                                                    s"reason=${disposition.reasonCode}, ${disposition.summary}]\n" +
                                                    disposition.render()
                                                )
                                              ) *> fs2.Stream.raiseError[IO](
                                                new FallbackExhaustedError(
                                                  failures,
                                                  hadImage = hadImageIn(req.messages),
                                                  disposition = Some(disposition)
                                                )
                                              )
                                            }
                                          }
                                        else
                                          // 尚有余轮：进健康检查（全员 Down 时阻塞等待恢复），换轮重试。
                                          attemptWithHealthCheck(round + 1)
                                      case candidate :: rest =>
                                        // Clamp the thinking budget at the internal ceiling (maxcfg batch
                                        // 2026-09-16). The budget no longer follows the removed
                                        // per-model `maxTokens` config: the old `maxTokens / 2` clamp
                                        // (8192 with the old default) silently downgraded "high"
                                        // thinking (32768) to the "medium" effort class via
                                        // OpenAiAdapter.budgetToEffort, and left the Anthropic face with
                                        // a budget that no longer matched its output cap.
                                        // Defaults.MaxThinkingBudget = the highest budget the product can
                                        // produce ⇒ no reachable configuration is clamped; the clamp
                                        // still bounds legacy / hand-edited values (its original
                                        // purpose: providers such as zhipu/glm crash when budget_tokens
                                        // exceeds their limit).
                                        val (cappedThinking, resolvedThinking) =
                                          prepareThinkingFor(req, candidate, sessionThinkingOverride)
                                        // irical-stability 批（2026-12-01）：本 attempt 的计时锚 +
                                        // 请求体近似字节数——失败日志三面（sessionId/attemptMs/reqBytes）
                                        // 的事实源。锚在流被 pull 时写入（force 内首个 IO 步）；
                                        // 0 = 流尚未起跑就失败（装配/健康面阶段）。近似字节数：文本块按
                                        // UTF-8 实长，非文本块（图片等）按 4KiB 保守常数计——日志口径
                                        // 是「量级判断」，不是 wire 精确值（wire 由 LlmKernel.assemble 定）。
                                        val attemptStartRef = new java.util.concurrent.atomic.AtomicLong(0L)
                                        def approxReqBytes: Int =
                                          req.messages.foldLeft(0) { (acc, m) =>
                                            acc + (m.content match
                                              case Left(s) => s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                                              case Right(blocks) => 4096 * math.max(1, blocks.size))
                                          }
                                        // Hard-recovery P1/P6 (2026-09-07): per-attempt transport
                                        // (per-request HttpClient, 设计 D-1 方案 A) + deterministic
                                        // RecoverableAbort mapping. abortedRef flips BEFORE the client
                                        // is killed, so whichever error the transport kill surfaces
                                        // (read IOException racing interruptWhen) re-raises as
                                        // RecoverableAbort instead of relying on IOException message
                                        // matching.
                                        fs2.Stream.eval(IO.ref(false)).flatMap { abortedRef =>
                                          val stream = fs2.Stream
                                            .force(
                                              (for
                                                // visionfix (甲): the pre-send strip gate is gone —
                                                // `req.messages` goes out verbatim, so the model
                                                // really receives the image blocks.
                                                //
                                                // §6 visible marker (author ruling: log-side only,
                                                // zero new user-facing text): record that this
                                                // attempt carried an image, computed from the SAME
                                                // value handed to the adapter. Placed BEFORE the
                                                // adapter call and fed `req.messages`, so a strip
                                                // step reintroduced at the send point would make the
                                                // marker report hadImage=false (mutation-2 red).
                                                _ <- nebflow.core.LlmLogWriter.logVisionIntent(
                                                  requestId = key,
                                                  sessionId = req.sessionId,
                                                  agentId = req.agentId,
                                                  providerId = candidate.providerId,
                                                  model = candidate.model,
                                                  hadImage = hadImageIn(req.messages)
                                                )
                                                _ <- IO(attemptStartRef.set(System.currentTimeMillis()))
                                                adapter <- registry.getAdapter(candidate.providerId)
                                                transportOpt <- makeAttemptTransport(key, req.sessionId, abortedRef)
                                              yield
                                                // kernel-spec 批（2026-11-19）：同非流面——
                                                // wire 参数唯一构造点 = `LlmKernel.assemble`（K1），
                                                // 断点策略显式声明 = `Conversation`（C1–C4 原状）。
                                                val kernelCall = LlmKernel.KernelCall(
                                                  site = KernelCallSites.MainAgent,
                                                  systemPrefix = LlmKernel.declaredPrefix(req.systemStable),
                                                  messages = req.messages,
                                                  source = LlmKernel.CandidateSource.Slot(req.agentModel),
                                                  requestOnlyContext = req.requestOnlyContext,
                                                  systemDynamic = req.systemDynamic,
                                                  tools = req.tools,
                                                  thinking = cappedThinking,
                                                  thinkingResolved = resolvedThinking,
                                                  providerSearch = searchInjectionFor(req, candidate),
                                                  contextWindow = Some(candidate.contextWindow),
                                                  sessionId = Some(req.sessionId),
                                                  agentId = Some(req.agentId),
                                                  attemptBackend = transportOpt.map(_.backend)
                                                )
                                                adapter
                                                  .sendMessageStream(LlmKernel.assemble(kernelCall, candidate))
                                                  .onComplete(fs2.Stream.exec(recordLlmConnectSuccess()))
                                                  .onFinalize(transportOpt.fold(IO.unit)(_.release))
                                              )
                                            )
                                            .handleErrorWith { err =>
                                              fs2.Stream.eval(abortedRef.get).flatMap { aborted =>
                                                val record =
                                                  if aborted then IO.unit
                                                  else recordLlmConnectFailure(err)
                                                fs2.Stream.exec(record) ++ fs2.Stream.raiseError[IO](
                                                  if aborted then new RecoverableAbort(req.sessionId) else err
                                                )
                                              }
                                            }
                                          CacheAttribution
                                            .accountStream(
                                              (stream
                                                // Per-provider two-phase watchdog: detects both
                                                // dead connections (no first token) and mid-stream stalls.
                                                // Applied per-provider so a timeout on one allows fallback.
                                                // transientPhase2=true: a mid-stream stall (phase 2) raises
                                                // StreamInactivityTimeout → Transient (upstream jitter, the
                                                // turn can be retried from a clean checkpoint).
                                                .through(
                                                  inactivityTimeout(
                                                    streamInactivityOverride
                                                      .map(_._1)
                                                      .getOrElse(Defaults.LlmFirstTokenTimeoutSec.seconds),
                                                    streamInactivityOverride
                                                      .map(_._2)
                                                      .getOrElse(Defaults.LlmStreamInactivitySec.seconds),
                                                    transientPhase2 = true
                                                  )
                                                )
                                                .evalTap { chunk =>
                                                  chunk match
                                                    // Preserve blank fragments without letting a blank OpenAI response win.
                                                    case StreamChunk.TextDelta(delta)
                                                        if candidate.provider.protocol == LlmProtocol.OpenAI && delta.trim.isEmpty =>
                                                      IO.unit
                                                    case StreamChunk.ThinkingDelta(delta)
                                                        if candidate.provider.protocol == LlmProtocol.OpenAI && delta.trim.isEmpty =>
                                                      IO.unit
                                                    case StreamChunk.TextDelta(_) | StreamChunk.ToolCallChunk(_) |
                                                        StreamChunk.ThinkingDelta(_) =>
                                                      // 修 2026-10-21 「恢复不回绿」腿②：调用成功即清除。
                                                      // A real win IS a serving signal: our health filter
                                                      // snapshot was taken at request entry, so a concurrent
                                                      // request's failure verdict may have marked this provider
                                                      // Down mid-flight — clear it at success time (event-driven,
                                                      // no probe dependency). No-op when it was never Down.
                                                      // (变异验红 CallSuccessRecoverySpec T1：去掉本 markUp → T1 红。)
                                                      lockedRef.set(true) *> winnerRef
                                                        .set(Some(candidate)) *> healthMonitor
                                                        .markUp(candidate.providerId, candidate.model)
                                                    case _ => IO.unit
                                                }
                                                .evalMap {
                                                  case done: StreamChunk.Done =>
                                                    lockedRef.get.flatMap { locked =>
                                                      if locked then
                                                        // Fix the meta's providerId — adapters hardcode it (e.g., "openai"
                                                        // for any OpenAI-compatible provider). Use the actual providerId
                                                        // from the candidate so the frontend shows correct provider name.
                                                        val fixedMeta =
                                                          done.meta.map(_.copy(providerId = candidate.providerId))
                                                        // visionfix (甲): the oscillation-fix bookkeeping
                                                        // (`resetOnSuccess` with `hadImage`) is gone with the
                                                        // tracker — there is no demotion state left to lift.
                                                        IO.pure(
                                                          done
                                                            .copy(
                                                              meta = fixedMeta,
                                                              contextWindow = Some(candidate.contextWindow)
                                                            )
                                                        )
                                                      else
                                                        IO.raiseError(
                                                          new RuntimeException(
                                                            s"Stream completed with no content (${candidate.providerId}/${candidate.model})"
                                                          )
                                                        )
                                                    }
                                                  case other => IO.pure(other)
                                                }
                                              // Guard: if the stream completes but never emitted any content
                                              // (no Done chunk, no text/thinking/tool chunks), some providers
                                              // close the SSE connection without a terminal event. Without this
                                              // check, the empty response slips past sendStream's fallback and
                                              // only reaches AgentActor's retry — which lacks provider fallback.
                                                ++ fs2.Stream
                                                  .eval(
                                                    lockedRef.get.flatMap { locked =>
                                                      if !locked then
                                                        IO.raiseError(
                                                          new RuntimeException(
                                                            s"Stream completed with no content (${candidate.providerId}/${candidate.model})"
                                                          )
                                                        )
                                                      else IO.unit
                                                    }
                                                  )
                                                  .drain),
                                              req.sessionId,
                                              candidate.providerId,
                                              candidate.model,
                                              req.requestId
                                            )
                                            // visionfix (甲): the former PostEmptyRecovery branch lived
                                            // here. It detected "empty completion with an image on a model
                                            // believed non-vision" and answered by stripping the image and
                                            // retrying the SAME candidate — silently re-sending an
                                            // image-free request whose result could never be attributed back
                                            // to the image. With the demotion chain gone there is nothing to
                                            // recover from and no state to consult: an empty completion is a
                                            // plain empty completion, handled by the classification block
                                            // below exactly like any other error.
                                            .handleErrorWith { err =>
                                              val rawClassification = Fallback.classifyError(err)
                                              // irical-stability 批（2026-12-01）：本次 attempt 耗时
                                              // （失败日志三面之二；锚 0 = 流未起跑即失败）。
                                              val attemptMs = System.currentTimeMillis() - attemptStartRef.get
                                              // visionfix (甲): the capability-mismatch re-classification
                                              // lived here — an empty completion on a model whose `vision`
                                              // said false was re-labelled `CapabilityMismatch` (Permanent,
                                              // skip this provider). Both the belief and the reason value are
                                              // gone, so the provider's own classification is used as-is.
                                              val classification = rawClassification
                                              // Seam guard: content chunks that enter the final
                                              // aggregation (TextDelta / ThinkingDelta /
                                              // ToolCallChunk) were already pulled downstream
                                              // (compile.toList) — they CANNOT be recalled.
                                              // Continuing the fallback chain would stitch the
                                              // next provider's output after our partial content
                                              // into the same aggregation — user-visible
                                              // duplication (production evidence 2026-08-20: one
                                              // stream mixing qwen tool_use fragments with kimi
                                              // end_turn/usage). The old timeout carve-out
                                              // (reset lock + fall through) was exactly this
                                              // seam. Timeout-with-partial-content now behaves
                                              // like every other error-with-partial-content:
                                              // the whole stream fails; the agent's llm-fail
                                              // path surfaces it (per the 2026-08-18 token-
                                              // incident ruling, non-overload transients do not
                                              // auto-retry at the agent level).
                                              val isTimeout = classification.reason == FailoverReason.Timeout
                                              fs2.Stream.eval(lockedRef.get).flatMap { locked =>
                                                if locked then
                                                  val seamWarn =
                                                    if isTimeout then
                                                      logger.warn(
                                                        s"Stream aborted after partial content " +
                                                          s"(${candidate.providerId}/${candidate.model}): " +
                                                          "inactivity timeout — provider switch suppressed " +
                                                          "(emitted chunks cannot be recalled; stitched-output guard)"
                                                      )
                                                    else IO.unit
                                                  fs2.Stream.eval(seamWarn) *> fs2.Stream
                                                    .eval(IO.raiseError(err))
                                                else
                                                  val attempt = FallbackAttempt(
                                                    candidate.providerId,
                                                    candidate.model,
                                                    Some(classification.reason),
                                                    Some(classification.permanence),
                                                    0,
                                                    maxRetries - retriesLeft,
                                                    java.time.Instant.now().toString,
                                                    classification.message.orElse(Option(err.getMessage))
                                                  )
                                                  // 429 反应式并发闸批（作者令 2026-10-29 21:32）：账户级
                                                  // 429 → 限流器降档信号。挂在 notify（四条分支共用、每次
                                                  // 失败分类恰好过一次）上；内部自判——总闸关 / 非
                                                  // RateLimit / 配额体（1308 计划性额度 = 换链腿）/ 非账户级
                                                  // 响应体（单请求类，走既有 retry）⇒ no-op，零行为变化。
                                                  // 5xx 归批（2026-11-05）：上游暂时不可用 ⇒
                                                  // **provider 级冷却 + 指数退避**（15s→30s→60s→
                                                  // 120s→300s 封顶，窗到期自动半开试探），不走
                                                  // markDown（进探测集只会造 flap：空历史探测秒成功
                                                  // ⇒ 秒回 UP ⇒ 下一发再 500/550）。挂在 notify 上
                                                  // = 每条失败分支恰好执行一次，三条分支零重复。
                                                  val cooldown5xx =
                                                    if classification.reason == FailoverReason.ServerError then
                                                      healthMonitor.coolDown(
                                                        candidate.providerId,
                                                        candidate.model,
                                                        s"upstream 5xx (${classification.statusCode.map(_.toString).getOrElse("n/a")})"
                                                      )
                                                    else IO.unit
                                                  val notify = onAttempt.traverse_(_.apply(attempt)) *> cooldown5xx *>
                                                    registry.throttle.onRateLimitSignal(
                                                      candidate.provider.baseUrl,
                                                      classification.reason,
                                                      classification.message
                                                        .orElse(Option(err.getMessage))
                                                        .getOrElse("")
                                                    )
                                                  // 假 DOWN 批（2026-11-05）：健康表里存的原因必须是
                                                  // **可归类的失败链**，不能是 sttp 的包装句
                                                  // `Exception when sending request: POST <url>`（那一句
                                                  // 对 connect 失败/握手被掐/连接重置/读超时全都一模一样，
                                                  // cause 链里才是真因）。裸 message 会把它永久写进表，
                                                  // 于是「为什么它一直 DOWN」在现场无从判断——本批实测正是
                                                  // 如此。redactSecrets：provider 可能把凭据回显在错误体里。
                                                  val downReason = nebflow.core.LlmLogWriter.redactSecrets(
                                                    FailureChain.reasonFor(classification.message, err)
                                                  )

                                                  // 案① A5（作者令「随案① 落地带上」）：4xx 的 provider
                                                  // 响应体**不受 llmLog `enabled` 开关门控**，常驻落盘
                                                  // （`logs/router/{date}_httperror.jsonl`）。动因：事故当日
                                                  // 11,102 条 `permanent error (Format)` 的**响应体原文缺失**
                                                  // （默认关 ⇒ 一行不写），三条候选成因无法区分。只落状态码 +
                                                  // 响应体 + 关联 id；LlmLogWriter 侧结构性不接受任何请求头 /
                                                  // 凭据参数，且对响应体做一次防御性凭据抹除（见
                                                  // [[nebflow.core.LlmLogWriter.logHttpError]]）。
                                                  def retain4xx: IO[Unit] =
                                                    classification.statusCode
                                                      .filter(c => c >= 400 && c < 500)
                                                      .traverse_(code =>
                                                        nebflow.core.LlmLogWriter.logHttpError(
                                                          statusCode = code,
                                                          body = classification.message
                                                            .orElse(Option(err.getMessage))
                                                            .getOrElse(""),
                                                          requestId = key,
                                                          sessionId = req.sessionId,
                                                          agentId = req.agentId,
                                                          providerId = candidate.providerId,
                                                          model = candidate.model
                                                        )
                                                      )

                                                  classification.permanence match
                                                    case ErrorPermanence.Fatal =>
                                                      // Error affects all providers — abort entire stream
                                                      fs2.Stream.eval(
                                                        logger.warn(
                                                          s"Stream fatal: ${candidate.providerId}/${candidate.model} ${classification.reason} — aborting" +
                                                            s" [session=${req.sessionId}, attemptMs=$attemptMs, reqBytes=$approxReqBytes]"
                                                        )
                                                          *> failureRef.update(_ :+ attempt)
                                                          *> notify
                                                          *> retain4xx
                                                      ) *> fs2.Stream.raiseError[IO](
                                                        new FallbackExhaustedError(
                                                          List(attempt),
                                                          hadImage = hadImageIn(req.messages)
                                                        )
                                                      )
                                                    case ErrorPermanence.Permanent =>
                                                      // 审计 20260903 子项②③——eviction 分流：
                                                      //  - evict=false（400 Format/重放形状类）：provider 秒回
                                                      //    400 恰恰证明它活着（解析并拒绝了我们的请求），失败根源
                                                      //    是重放形状 vs 契约——不驱逐，只跳本次请求。markDown 在此
                                                      //    只会制造 flap：探测空历史永远成功 → 秒回 UP → 下一个
                                                      //    fallback 再 400（实锤：deepseek 7min 35 次 DOWN）。
                                                      //  - reason=Timeout（首 token 看门狗 TimeoutException 走
                                                      //    Permanent 分类）：软下线回避窗——「慢 ≠ 死」，窗口后自然
                                                      //    回链，无需探测恢复。
                                                      //  - quota=true（配额分层，令 2026-09-21 19:16 腿 b）：
                                                      //    **计划性额度耗尽**（403 / 429-1308）⇒ 换链 + 配额软回避窗
                                                      //    （QuotaAvoidWindowMs ≫ 瞬时窗）。阻塞等待无意义：短窗内
                                                      //    不会自愈，探测也不会把它救回来 ⇒ 不用 markDown 进探测集。
                                                      //  - 其余（Auth/404/EmptyStream 等确证死亡）：维持 markDown。
                                                      val eviction =
                                                        if !classification.evict then IO.unit
                                                        else if classification.quota then
                                                          healthMonitor.softAvoid(
                                                            candidate.providerId,
                                                            candidate.model,
                                                            Defaults.QuotaAvoidWindowMs,
                                                            label = "quota exhausted"
                                                          )
                                                        else if classification.reason == FailoverReason.Timeout then
                                                          healthMonitor.softAvoid(
                                                            candidate.providerId,
                                                            candidate.model,
                                                            Defaults.TimeoutAvoidWindowMs
                                                          )
                                                        // irical-stability 批（2026-12-01）：驱逐分流——
                                                        // Auth / ModelNotFound（确证死亡：401 无订阅 / 404
                                                        // 模型不在分组）立即 markDown（原行为不变）；其余
                                                        // （ConnectionReset / EmptyStream 等瞬时断链）走
                                                        // [[ProviderHealthMonitor.recordConsecutiveFailure]]：
                                                        // 单次失败只计数，连续 Defaults.LlmDownConsecutiveThreshold(3)
                                                        // 次才真正 DOWN，期间任何成功（重试成功 / 并发请求
                                                        // 赢家）经 markUp 清零——直连中转的偶发 ~5s/~19s
                                                        // SSLEOF 不再把健康候选一击出链。
                                                        else if classification.reason == FailoverReason.Auth || classification.reason == FailoverReason.ModelNotFound
                                                        then
                                                          healthMonitor
                                                            .markDown(candidate.providerId, candidate.model, downReason)
                                                        else
                                                          healthMonitor.recordConsecutiveFailure(
                                                            candidate.providerId,
                                                            candidate.model,
                                                            downReason
                                                          )
                                                      fs2.Stream.eval(
                                                        logger.warn(
                                                          s"Stream: ${candidate.providerId}/${candidate.model} permanent error (${classification.reason})" +
                                                            s" [session=${req.sessionId}, attemptMs=$attemptMs, reqBytes=$approxReqBytes]"
                                                            // 案① A3：补回被丢弃的 provider 响应体（原 warn 只报
                                                            // reason 串 —— 这正是事故当日「无法定因」的直接原因）。
                                                            // 前缀 `permanent error (Format)` 逐字保留（现场 grep 锚点）。
                                                            //
                                                            // 🔴 隐私面（与 A5 同口径）：provider 可能把收到的凭据
                                                            // 回显在错误体里 ⇒ 落盘前先走 `redactSecrets`。不抹除的话
                                                            // 本行会在事故形态下（秒级重投 × 每候选每轮一条）把密钥
                                                            // 写进 stand.log，而同一份响应体在 httperror.jsonl 里
                                                            // 反而是抹除过的——两条腿不一致。截断 + 抹除都不影响
                                                            // 「响应体可读」这个 A3 目的。
                                                            + classification.message
                                                              .map(m =>
                                                                s" — provider response: ${nebflow.core.LlmLogWriter.redactSecrets(m.take(2048))}"
                                                              )
                                                              .getOrElse("")
                                                            + s" [status=${classification.statusCode.map(_.toString).getOrElse("n/a")}, " +
                                                            s"evict=${classification.evict}, round=$round/${Fallback.MaxChainRounds}]"
                                                            // flysin 收口批（2026-11-04）：能力不匹配单独打一个
                                                            // `capability=` 标记（带 provider/model）——否则这类 400
                                                            // 在日志里与「请求形状写错」长得一模一样，只能靠人读上游
                                                            // 原话分辨。判据 = 上游明说「该模型不收图」（不是关键词猜测）。
                                                            + nebflow.shared.ImageCapabilityRejection.logNote(
                                                              candidate.providerId,
                                                              candidate.model,
                                                              classification.message
                                                                .orElse(Option(err.getMessage))
                                                                .getOrElse("")
                                                            )
                                                        )
                                                          *> failureRef.update(_ :+ attempt)
                                                          *> notify
                                                          *> retain4xx
                                                          *> eviction
                                                      ) *> tryCandidate(
                                                        rest,
                                                        maxRetries,
                                                        Fallback.InitialBackoffMs,
                                                        attempted + candidateKey(candidate),
                                                        round
                                                      )
                                                    case ErrorPermanence.Transient =>
                                                      if retriesLeft > 0 && !isTimeout then
                                                        // Only retry same provider for non-timeout errors.
                                                        // Timeout means the provider is unresponsive — skip to next.
                                                        val jitter =
                                                          java.util.concurrent.ThreadLocalRandom
                                                            .current()
                                                            .nextLong(0, 2000)
                                                        // gate-wedge 止损: route through retryDelayMs so
                                                        // overload-class (429/529) waits >= the rate window
                                                        // (OverloadBackoffMinMs) — the old inline
                                                        // min(backoff+jitter, max) had no overload floor on
                                                        // the stream path.
                                                        val delay = Fallback.retryDelayMs(
                                                          backoffMs,
                                                          classification.reason,
                                                          jitter
                                                        )
                                                        fs2.Stream.eval(
                                                          notify *> logger.warn(
                                                            // irical-stability 批（2026-12-01）：补 sessionId / 本次
                                                            // attempt 耗时 / 请求体近似字节数——现场判定
                                                            // 「重试烧在哪一档」需要这三面，旧日志只有 reason+delay。
                                                            s"Stream retry ${candidate.providerId}/${candidate.model}: " +
                                                              s"${classification.reason} (${retriesLeft} left, ${delay}ms) " +
                                                              s"[session=${req.sessionId}, attemptMs=$attemptMs, reqBytes=$approxReqBytes]"
                                                          ) *> IO.sleep(delay.millis)
                                                        ) *> tryCandidate(
                                                          remaining,
                                                          retriesLeft - 1,
                                                          math.min(backoffMs * 2, Defaults.LlmTransientMaxBackoffMs),
                                                          attempted,
                                                          round
                                                        )
                                                      else
                                                        // Timeout / retries exhausted — try next provider
                                                        val skipMsg =
                                                          if isTimeout then
                                                            "inactivity timeout, skipping to next provider"
                                                          else "retries exhausted"
                                                        // Branch reachable only with locked=false (the seam guard
                                                        // above propagates every error once partial content was
                                                        // streamed), so the lock needs no reset.
                                                        // 审计 20260903 子项③：Timeout 类降级软下线——超时 = 慢，
                                                        // 不是死。跳过本次请求 + 软回避窗（TimeoutAvoidWindowMs），
                                                        // 不 markDown 不进探测集，窗口到期自然回链；markDown
                                                        // 保留给 Auth/404 等确证死亡。非超时 Transient 耗尽
                                                        // （如 429 重试耗尽）维持原 markDown 行为。
                                                        // 配额分层（令 2026-09-21 19:16 腿 b）：配额类恒为
                                                        // Permanent（不可自愈），正常不到达本分支；此处仍置于
                                                        // 最前作为防御一致性——任何路径的配额类都走配额窗 + 换链，
                                                        // 绝不落进 markDown/阻塞等待。
                                                        val eviction =
                                                          if classification.quota then
                                                            healthMonitor.softAvoid(
                                                              candidate.providerId,
                                                              candidate.model,
                                                              Defaults.QuotaAvoidWindowMs,
                                                              label = "quota exhausted"
                                                            )
                                                          // 5xx 归批（2026-11-05）：上游暂时不可用**绝不
                                                          // markDown**（进探测集 ⇒ 空历史探测秒成功 ⇒ 秒回
                                                          // 恢复 ⇒ 下一发再 5xx 的 flap 风暴）。冷却已在
                                                          // `notify` 里执行过（cooldown5xx），此处只需不驱逐。
                                                          else if classification.reason == FailoverReason.ServerError
                                                          then IO.unit
                                                          else if isTimeout then
                                                            healthMonitor.softAvoid(
                                                              candidate.providerId,
                                                              candidate.model,
                                                              Defaults.TimeoutAvoidWindowMs
                                                            )
                                                          // irical-stability 批（2026-12-01）：瞬时重试耗尽的
                                                          // 驱逐同 permanent 腿分流——Auth/ModelNotFound 立即
                                                          // DOWN；其余（ConnectionReset/EmptyStream/Unknown/
                                                          // RateLimit 耗尽）连续 3 次才 DOWN。
                                                          else if classification.reason == FailoverReason.Auth || classification.reason == FailoverReason.ModelNotFound
                                                          then
                                                            healthMonitor
                                                              .markDown(
                                                                candidate.providerId,
                                                                candidate.model,
                                                                downReason
                                                              )
                                                          else
                                                            healthMonitor.recordConsecutiveFailure(
                                                              candidate.providerId,
                                                              candidate.model,
                                                              downReason
                                                            )
                                                        fs2.Stream.eval(
                                                          logger.warn(
                                                            s"Stream fallback: ${candidate.providerId}/${candidate.model} $skipMsg" +
                                                              s" [session=${req.sessionId}, attemptMs=$attemptMs, reqBytes=$approxReqBytes]"
                                                          )
                                                            *> failureRef.update(_ :+ attempt)
                                                            *> notify
                                                            *> eviction
                                                        ) *> tryCandidate(
                                                          rest,
                                                          maxRetries,
                                                          Fallback.InitialBackoffMs,
                                                          attempted + candidateKey(candidate),
                                                          round
                                                        )
                                                      end if
                                                  end match
                                                end if
                                              }
                                            }
                                        } // end per-attempt abortedRef flatMap (hard-recovery P1/P6)

                                  // 入口：轮次从 1 起跑（案① A2 —— wrapper 现在带轮次参数）。
                                  attemptWithHealthCheck()
                                } // end skippedRef ledger
                              }
                            }
                          }
                        }
                        // issue #31 Fix B (2026-08-20): whole-stream no-progress watchdog.
                        // The per-provider inactivityTimeout (inside tryCandidate) only
                        // arms AFTER sendMessageStream starts producing — the
                        // intake→first-chunk evaluation chain (candidates resolve /
                        // health check / adapter fetch / HTTP setup /
                        // consumer-side processing) had NO coverage: a fiber parked
                        // there hangs forever with the barrier slot held (incident:
                        // intake at 22:48:41, then 40min zero traces, Stop + hard-cancel
                        // both ineffective). This outer guard bounds the blind window:
                        // no chunk within Defaults.LlmStreamNoProgressTimeoutSec →
                        // TimeoutException, which propagates OUTSIDE tryCandidate's
                        // per-provider handleErrorWith (those wrap the inner stream
                        // only) — the whole sendStream fails, the agent's llm-fail
                        // path takes over. Reuses the same two-phase pipe with equal
                        // windows: legal fallback silences (backoff +
                        // first-token per hop) are bounded well below 600s.
                        .through(
                          inactivityTimeout(
                            noProgressTimeoutOverride.getOrElse(Defaults.LlmStreamNoProgressTimeoutSec.seconds),
                            noProgressTimeoutOverride.getOrElse(Defaults.LlmStreamNoProgressTimeoutSec.seconds),
                            // llm-silent-recovery（作者设计令 2026-12-02 00:43）：流停摆/超时
                            // 属「静默重试」族 —— 外层守卫升格为 typed StreamInactivityTimeout
                            // （transientPhase2=true），与内层看门狗同一异常类型，走到 agent 层
                            // 的 retryable/冻结退避链（退避封顶 5min，无放弃轮），不再 Permanent
                            // fail-fast 停摆等外部事件（2026-12-01 夜两次 600s 停摆实证）。
                            transientPhase2 = true,
                            // 时间基修正（hostresume 批 2026-09-22，设计卡 §4 #5，D-3 裁定「扣睡眠
                            // 后仍 Permanent」）：宿主睡眠冻结秒经 PowerStateTracker 扣减，跨睡眠
                            // 不再误触整流硬超时。空窗集 / kill-switch ⇒ 逐字节现状。
                            effectiveElapsed = nebflow.shared.PowerStateTracker.effectiveElapsed
                          )
                        )
                        .interruptWhen(halt.get)
                        .onFinalize(unregisterInflight(key))
                    }
                }
            end sendStream

          (handle, registry, healthMonitor, release)
        end result
        IO(result).onError(_ => release)
      }
    }
  end createLlm
end LlmInterface
