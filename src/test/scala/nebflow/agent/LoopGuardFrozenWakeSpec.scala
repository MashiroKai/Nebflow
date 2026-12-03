package nebflow.agent

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fs2.Stream
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentDef, AgentKind, AgentRecord, AgentStatus}
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.{LlmHandle, LlmRequest, LlmResponse, PathUtil, StreamChunk, ThinkingConfig, ToolCall}

import scala.concurrent.duration.*

/**
 * loop-guard v2 一期 · 冻结态三条用户唤醒通道的 WIRING 钉子（作者裁定
 * 2026-12-03「用户消息一定解冻」）：
 *
 *   - CH1 飞书/微信（`ExternalEvent(source="bridge", eventType="user-message")`）
 *     到达 loop 冻结会话 ⇒ 解冻（freeze-wake + Resumed + 计数器清理）并把消息
 *     送进下一轮 LLM 请求；
 *   - CH2 Web UI / CLI（`ImmediateInput(fromUser=true)`）同上；
 *   - 负控 ① 非 user-message 的 ExternalEvent 仍排队（会话保持 Frozen）；
 *   - 负控 ② `ImmediateInput(fromUser=false)` 仍排队（会话保持 Frozen）；
 *   - CH3 30 分钟自动过期：循环冻结的 resumeAt 到期 ⇒ CheckFreezeGate 自动续跑
 *     （无人值守可恢复；TTL 可配 `supervision.loopGuard.freezeTtlMs`）。
 *
 * 冻结的产生走真链路（LoopGuardWiringSpec 同形：`PathUtil.setDataRoot` 指向
 * fixture 配置 + 按请求序脚本化 LLM——r1 败 / r2 收尾 ‖ r3 败 ⇒ crossTurn=2
 * 命中 → Freeze；`supervision.loopJudge.enabled=false` 关掉二期小模型判官——
 * registry=null 装配下判官按作者裁定② fail-open 放行，冻结落不了地）。
 */
class LoopGuardFrozenWakeSpec extends CatsEffectSuite:

  override val munitIOTimeout = 120.seconds

  private val badPath = "/nonexistent/loop-frozen-wake-test.md"

  private sealed trait Step

  private object Step:
    /** 同参恒败 Read（推 crossTurn 记账）。 */
    case object Fail extends Step

    /** 文本收尾（结束本轮；回显请求全文，供唤醒面断言注入）。 */
    case object Echo extends Step

  /** 按请求序脚本化的 LLM；脚本耗尽后恒 Echo（唤醒/续跑轮都有确定性回声）。 */
  private class ScriptedLlm(requests: Ref[IO, List[LlmRequest]], steps: Seq[Step]) extends LlmHandle[IO]:

    def send(req: LlmRequest): IO[LlmResponse] =
      IO.raiseError(new RuntimeException("send not expected in this test"))

    def sendStream(
      req: LlmRequest,
      onAttempt: Option[nebflow.shared.FallbackAttempt => IO[Unit]] = None
    ): Stream[IO, StreamChunk] =
      Stream.eval(requests.update(_ :+ req)).drain ++
        Stream.eval(requests.get.map(_.size)).flatMap { n =>
          steps.lift(n - 1).getOrElse(Step.Echo) match
            case Step.Fail =>
              Stream(
                StreamChunk.ToolCallChunk(ToolCall(s"tu-$n", "Read", JsonObject("file_path" -> badPath.asJson))),
                StreamChunk.Done(None, None)
              )
            case Step.Echo =>
              Stream(
                StreamChunk.TextDelta("WOKE:" + req.messages.map(_.textContent).mkString("|").take(4000)),
                StreamChunk.Done(None, None)
              )
        }

  private def mkResources(system: ActorSystem, tmp: os.Path, llm: LlmHandle[IO]): IO[SharedResources] =
    for
      dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- nebflow.core.FileChangeTracker.create(os.pwd.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- IO.ref(ThinkingConfig())
      modelOverrides <- IO.ref(Map.empty[String, ModelCandidate])
      voiceMuted <- IO.ref(false)
    yield SharedResources(
      llm = llm,
      dispatcher = dispatcher,
      sessionStore = SessionStore(tmp / "sessions", tmp / "tasks"),
      projectRoot = os.pwd,
      thinkingConfigRef = thinkingRef,
      rateLimiter = rateLimiter,
      fileChangeTracker = tracker,
      contextWindow = 100_000,
      agentLibrary = new AgentLibrary(tmp / "agents"),
      taskStore = FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(tmp / "archives"),
      fileLockManager = fileLocks,
      sessionModelOverrides = modelOverrides,
      providerRegistry = null,
      healthMonitor = ProviderHealthMonitor(null),
      actorSystem = system,
      subAgentTaskStore = new SubAgentTaskStore(tmp / "subagent-tasks"),
      voiceMutedRef = voiceMuted
    )

  /**
   * 收紧 crossTurn=2、关掉 warn 阶梯（首触阈即动手）+ 可配 freeze TTL。
   * `supervision.loopJudge.enabled=false`：本 spec 钉的是**确定性冻结阶梯 +
   * 唤醒通道**的接线；二期小模型判官在 registry=null 装配下按作者裁定②
   * fail-open 放行（判词 Unavailable ⇒ Freeze 降级 Warn），冻结永远落不了
   * 地——fixture 必须关掉判官。fail-open 语义本身由 LoopJudgeLegSpec 的
   * 超时/链耗尽用例钉住。
   */
  private def seedLoopConfig(tmp: os.Path, freezeTtlMs: Long): Unit =
    os.makeDir.all(tmp / "data")
    os.write.over(
      tmp / "data" / nebflow.shared.Branding.configFileName,
      s"""{"supervision":{"loopGuard":{"enabled":true,"identicalFailureSoft":99,
         |"identicalFailureHard":99,"identicalCallHard":99,"identicalTextHard":99,
         |"crossTurnFailureTurns":2,"requireWarnBeforeTerminate":false,
         |"rootFreezeExempt":false,"freezeTtlMs":$freezeTtlMs,"exemptTools":[]},
         |"loopJudge":{"enabled":false}}}""".stripMargin
        .replaceAll("\n", "")
    )

  private def waitFor[A](ref: Ref[IO, A], pred: A => Boolean, msg: String, timeoutMs: Long): IO[Unit] =
    def go(deadline: Long): IO[Unit] =
      ref.get.map(pred).flatMap {
        case true => IO.unit
        case false =>
          if System.currentTimeMillis() >= deadline then IO.raiseError(new AssertionError(s"$msg in time"))
          else IO.sleep(100.millis) >> go(deadline)
      }
    go(System.currentTimeMillis() + timeoutMs)

  private def waitUntilFrozen(
    registry: Ref[IO, Map[String, AgentRecord]],
    sid: String,
    timeoutMs: Long = 30000
  ): IO[Unit] =
    waitFor(
      registry,
      _.get(sid).exists(_.status == AgentStatus.Frozen),
      "did not freeze in time",
      timeoutMs
    )

  private def resumedCount(evs: List[io.circe.Json]): Int =
    // 子会话帧型是 agentResumed（AgentEvent.toJson isSubagent 分支）——不区分大小写匹配
    evs.count(j => (j \\ "type").exists(_.asString.exists(_.toLowerCase.contains("resumed"))))

  /**
   * 冻结驱动：turn-1（r1 败 / r2 收尾）→ turn-2（r3 败 ⇒ crossTurn=2 命中 →
   * Freeze）。返回（actor, registry, wsEvents, requests, system, tmp, prevRoot）
   * 供唤醒腿续用；prevRoot 供清理腿还原全局数据根。
   */
  private def frozenSession(
    name: String,
    freezeTtlMs: Long,
    steps: Seq[Step]
  ): IO[
    (
      nebflow.actor.ActorRef[AgentCommand],
      Ref[IO, Map[String, AgentRecord]],
      Ref[IO, List[io.circe.Json]],
      Ref[IO, List[LlmRequest]],
      ActorSystem,
      os.Path,
      os.Path
    )
  ] =
    for
      requests <- IO.ref(List.empty[LlmRequest])
      wsEvents <- IO.ref(List.empty[io.circe.Json])
      system = ActorSystem(s"loop-wake-$name")
      tmp = os.temp.dir(prefix = s"loop-wake-$name-")
      prevRoot = PathUtil.dataRoot
      _ = PathUtil.setDataRoot(tmp / "data") // LoopGuard.loadConfig 热读落点 = fixture 配置
      _ <- IO(seedLoopConfig(tmp, freezeTtlMs))
      resources <- mkResources(system, tmp, new ScriptedLlm(requests, steps))
      def_ = AgentDef(name = "Worker", description = "loop wake fixture", tools = List("Read"), systemPrompt = "")
      sid = s"loop-wake-$name"
      actor <- system.spawn(
        AgentActor(
          agentDef = def_,
          resources = resources,
          wsSend = j => wsEvents.update(_ :+ j),
          depth = 1, // 子会话走完整阶梯（root 豁免在 LoopGuardSpec 纯函数面钉）
          parentRef = None,
          sessionId = Some(sid),
          sessionName = Some(name),
          safetyMode = "auto-all"
        ),
        sid
      )
      _ <- resources.agentRegistry.update(_ + (sid -> AgentRecord(sid, actor, AgentKind.Delegate, sid, None)))
      _ <- actor ! AgentCommand.UserInput("turn-1", None, Some("cmid-1"))
      _ <- actor ! AgentCommand.UserInput("turn-2", None, Some("cmid-2"))
      _ <- waitUntilFrozen(resources.agentRegistry, sid)
    yield (actor, resources.agentRegistry, wsEvents, requests, system, tmp, prevRoot)

  private def cleanup(
    system: ActorSystem,
    tmp: os.Path,
    prevRoot: os.Path
  ): IO[Unit] =
    system.stopAll.attempt.void.guarantee(
      IO.delay {
        PathUtil.setDataRoot(prevRoot)
        os.remove.all(tmp)
      }
    )

  // ── CH1 飞书（bridge user-message）────────────────────────────────

  test("CH1 bridge user message wakes a loop-frozen session (freeze-wake + resumed dispatch)") {
    (for
      requests <- IO.ref(List.empty[LlmRequest])
      (actor, registry, wsEvents, reqs, system, tmp, prevRoot) <-
        frozenSession("bridge-wake", 30L * 60 * 1000, Seq(Step.Fail, Step.Echo, Step.Fail, Step.Echo))
      _ <- actor ! AgentCommand.ExternalEvent(
        source = "bridge",
        eventType = "user-message",
        payload = "[via bridge:feishu] author says: resume the task",
        metadata = JsonObject.empty,
        correlationId = None
      )
      // 唤醒轮的请求必须带住桥消息文本
      _ <- waitFor(
        reqs,
        (rs: List[LlmRequest]) => rs.exists(_.messages.map(_.textContent).mkString.contains("author says: resume")),
        "bridge wake text did not reach the LLM request",
        30000
      )
      // registry 必须已离开 Frozen
      _ <- waitFor(
        registry,
        (reg: Map[String, AgentRecord]) => !reg.get("loop-wake-bridge-wake").exists(_.status == AgentStatus.Frozen),
        "session did not leave Frozen",
        30000
      )
      evs <- wsEvents.get
      _ = assert(resumedCount(evs) >= 1, s"expected a Resumed frame, got: ${evs.take(20)}")
    yield (system, tmp, prevRoot)).flatMap(cleanup)
  }

  // ── CH2 CLI/WebUI ImmediateInput（fromUser=true）─────────────────

  test("CH2 ImmediateInput fromUser=true wakes a loop-frozen session") {
    (for
      requests <- IO.ref(List.empty[LlmRequest])
      (actor, registry, wsEvents, reqs, system, tmp, prevRoot) <-
        frozenSession("immediate-wake", 30L * 60 * 1000, Seq(Step.Fail, Step.Echo, Step.Fail, Step.Echo))
      _ <- actor ! AgentCommand.ImmediateInput(
        text = "console user: continue with the other approach",
        fromUser = true,
        clientMessageId = Some("cmid-9")
      )
      _ <- waitFor(
        reqs,
        (rs: List[LlmRequest]) =>
          rs.exists(_.messages.map(_.textContent).mkString.contains("continue with the other approach")),
        "immediate-input wake text did not reach the LLM request",
        30000
      )
      _ <- waitFor(
        registry,
        (reg: Map[String, AgentRecord]) => !reg.get("loop-wake-immediate-wake").exists(_.status == AgentStatus.Frozen),
        "session did not leave Frozen",
        30000
      )
      evs <- wsEvents.get
      _ = assert(resumedCount(evs) >= 1, s"expected a Resumed frame, got: ${evs.take(20)}")
    yield (system, tmp, prevRoot)).flatMap(cleanup)
  }

  // ── 负控 ①：非 user-message 的 ExternalEvent 仍排队 ──────────────

  test("negative control: a sub-agent-result ExternalEvent still queues while frozen") {
    (for
      requests <- IO.ref(List.empty[LlmRequest])
      (actor, registry, wsEvents, reqs, system, tmp, prevRoot) <-
        frozenSession("queue-nc", 30L * 60 * 1000, Seq(Step.Fail, Step.Echo, Step.Fail))
      frozenBefore <- registry.get.map(_.get("loop-wake-queue-nc").exists(_.status == AgentStatus.Frozen))
      _ = assert(frozenBefore, "fixture must be frozen before the negative control fires")
      preCount <- reqs.get.map(_.size)
      _ <- actor ! AgentCommand.ExternalEvent(
        source = "delegate",
        eventType = "completed",
        payload = "sub-agent finished",
        metadata = JsonObject.empty,
        correlationId = None
      )
      _ <- IO.sleep(1500.millis) // 若被错误唤醒，会有新请求派出
      postCount <- reqs.get.map(_.size)
      stillFrozen <- registry.get.map(_.get("loop-wake-queue-nc").exists(_.status == AgentStatus.Frozen))
      _ = assertEquals(postCount, preCount, "a queued event must NOT wake the session")
      _ = assert(stillFrozen, "the session must stay frozen (queue-only semantics)")
    yield (system, tmp, prevRoot)).flatMap(cleanup)
  }

  // ── 负控 ②：系统注入 ImmediateInput（fromUser=false）仍排队 ──────

  test("negative control: ImmediateInput fromUser=false still queues while frozen") {
    (for
      requests <- IO.ref(List.empty[LlmRequest])
      (actor, registry, wsEvents, reqs, system, tmp, prevRoot) <-
        frozenSession("queue-nc2", 30L * 60 * 1000, Seq(Step.Fail, Step.Echo, Step.Fail))
      preCount <- reqs.get.map(_.size)
      _ <- actor ! AgentCommand.ImmediateInput(
        text = "system injection: mail delivery",
        fromUser = false,
        clientMessageId = None
      )
      _ <- IO.sleep(1500.millis)
      postCount <- reqs.get.map(_.size)
      stillFrozen <- registry.get.map(_.get("loop-wake-queue-nc2").exists(_.status == AgentStatus.Frozen))
      _ = assertEquals(postCount, preCount, "a system injection must NOT wake the session (zero-token rule D2)")
      _ = assert(stillFrozen, "the session must stay frozen")
    yield (system, tmp, prevRoot)).flatMap(cleanup)
  }

  // ── CH3 30 分钟自动过期（注入时钟：短 TTL 配置 = 同一判定路径）────

  test("CH3 loop freeze auto-expires after the configured TTL (resumeAt elapse)") {
    // TTL=3s：同一 resumeAt 判定路径（CheckFreezeGate 的 now >= resumeAt 腿），
    // 注入时钟以配置值代替——30 分钟缺省的纯函数面在 LoopGuardSpec 钉。
    // CheckFreezeGate 的生产驱动是 GatewayMain 的 FreezeScheduler（30s 扫描
    // fiber）——fixture 没有 gateway，由测试以 500ms 周期代发同一命令。
    (for
      requests <- IO.ref(List.empty[LlmRequest])
      (actor, registry, wsEvents, reqs, system, tmp, prevRoot) <-
        frozenSession("ttl-expiry", 3000L, Seq(Step.Fail, Step.Echo, Step.Fail))
      gateDriver = Stream
        .awakeEvery[IO](500.millis)
        .evalMap(_ => actor ! AgentCommand.CheckFreezeGate)
        .compile
        .drain
      _ <- gateDriver.start.flatMap { driver =>
        waitFor(
          registry,
          (reg: Map[String, AgentRecord]) => !reg.get("loop-wake-ttl-expiry").exists(_.status == AgentStatus.Frozen),
          "loop freeze did not auto-expire (CheckFreezeGate resumeAt leg)",
          30000
        ).guarantee(driver.cancel)
      }
    yield (system, tmp, prevRoot)).flatMap(cleanup)
  }

end LoopGuardFrozenWakeSpec
