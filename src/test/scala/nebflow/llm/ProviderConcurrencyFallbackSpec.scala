package nebflow.llm

import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fs2.Stream
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.{
  ActorContext,
  ActorPath,
  ActorSystem,
  AgentCommand,
  AgentDef,
  AgentKind,
  AgentRecord,
  Behavior,
  Behaviors,
  LocalActorSystem
}
import nebflow.agent.{AgentActor, AgentLibrary, SharedResources, SubAgentTaskStore}
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.shared.*
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.StreamBackend

import scala.concurrent.duration.*

/**
 * provider 并发上限 + 派发时刻 fallback 链快照 —— T1–T4（provider-concurrency 批）。
 *
 * 对齐 01-recon.md §3 实现契约，签名逐字：
 *   · `nebflow.llm.ProviderConcurrency`：`assign(counts, config, actorId, orderedChain):
 *     IO[Option[PinnedChain]]` / `release(counts, actorId)` / `reconcile(counts, liveIds)` /
 *     `snapshot(counts, config): IO[Json]`；`PinnedChain(headRef, orderedRefs, refs,
 *     pinnedProviderId)`；`Counts(byProvider: Map[String, Set[String]])` + `empty`；
 *   · `ProviderConfig.maxConcurrentActors: Option[Int]`（None=不限；≤0 非法 ⇒ 当 None）；
 *   · `AgentActor(providerChainPin: Option[PinnedChain])`（派发时刻快照的唯一载体）；
 *   · `LocalActorSystem.providerSlotRelease: String => IO[Unit]`（private[nebflow]，默认
 *     no-op，`loop.guarantee` 唯一收尸点）。
 *
 * 🔴 改前红状态（两腿取证）：
 *   · 本文件引用上述新符号 ⇒ 改前 `Test/compile` 失败（红-不编译；证据 =
 *     `reports-evidence/provider-concurrency-20261106/02-red-before.txt` §三）；
 *   · 可编译的行为红（现存公共缝复现缺陷）在同目录
 *     `ProviderConcurrencyBehaviorRedSpec.scala`（BR-1/BR-2，改前断言失败）。
 *
 * 夹具纪律：
 *   · 配置全部在 spec 内构造，不读/不写真实 HOME（非空 `llm.fallback` 钉住 config
 *     腿——先例 `FallbackChainCandidateSpec`）；
 *   · actor 计数注入 = 测试自建 `Ref[IO, ProviderConcurrency.Counts]`（缝 1）；
 *     release 钩子由测试显式赋给 `providerSlotRelease`（缝 4，镜像 GatewayMain 装配）；
 *   · turn 面 = `SharedResources` + `CaptureLlm extends LlmHandle`（先例
 *     `ToolResultTtlSpec` wiring 测），`providerRegistry = null` 是既有先例形态
 *     （`ToolResultTtlSpec.scala:316`）——T2 的链源用独立 registry（缝 2）解析。
 *
 * 语义对齐申报：契约 §3f 裁定「正常完成回 Idle **不释放**、Frozen 不释放」（并发按
 * actor 计、不按 turn）——因此 T3 的减计数路径 = **销毁型终态**（stop / 崩溃 / 自停 /
 * TTL / stopAll）；「正常完成不释放」由 T2 的 5-turn 保留断言承接；Frozen 保留属装配
 * 面（actor 不死 ⇒ 钩子不触发），不另设夹具。任务简报 T3 行内「正常完成/冻结各自减
 * 计数」按契约裁定修正为上述形态。
 *
 * **fallback 废除批改写（作者令 2026-11-06 20:36「不再支持模型fallback」，逐条申报）**：
 *   - 链源恒 1 = preferred 单候选（`reserveTier` 已从 ProviderRegistry 退役）；
 *   - T1 **重写**：占满 ⇒ assign = None（原「第 11 个 actor 链首落第二档 b/m1」的
 *     多档面随 fallback 退役）；「存活者不迁移、释放后新 actor 回第一档」面保留；
 *   - PE1 / PE2 / PE3 **整条删除**：剔除账（preExcluded / pinExclusions）只在
 *     「链深 > 1 且链首被剔」时产生——链深恒 1 后**结构性不可达**（满 ⇒ None 无账、
 *     闲 ⇒ 钉无剔）；引擎侧账本机制保留但为死面（本批不扩大删除面）；原断言逐字见
 *     git 历史；
 *   - PE4 **重写**为单候选耗尽语义：链未引用的 provider 不得被暗中回补；
 *   - T1b / T1c / T1d / T2 / T3a–f / T4a–c 断言原样保留（判据在新语义下依然成立；
 *     T2 的链深随 capCfg 变 1，逐字快照断言不受影响）。
 */
class ProviderConcurrencyFallbackSpec extends CatsEffectSuite:

  override val munitIOTimeout = 120.seconds

  private def assertRuleInvariants(c: ProviderConcurrency.Counts): Unit =
    val owners = c.ruleReferences.collect { case (actor, refs) if refs.pin.nonEmpty => actor }.toSet
    val occupied = c.byProvider.values.toList.flatten
    val queued = c.waiters.map(_.actorId)
    assertEquals(occupied.size, owners.size)
    assertEquals(occupied.toSet, owners)
    assertEquals(queued.distinct.size, queued.size)
    assert(
      queued.forall(actor => c.ruleReferences.get(actor).exists(refs => refs.pin.isEmpty && refs.references.nonEmpty))
    )
    assert(queued.forall(actor => !owners.contains(actor)))
    assertEquals(occupied.distinct.size, occupied.size)

  private def productionSpawnFixture(
    system: ActorSystem,
    ledgerFactory: IO[ProviderConcurrency] = ProviderConcurrency.create(),
    beforeTicketedSpawn: IO[Unit] = IO.unit,
    beforeTicketRelease: IO[Unit] = IO.unit
  )(check: (SharedResources, nebflow.core.node.NodeRunner.SpawnParams, ProviderConcurrency) => IO[Unit]): Unit =
    val root = os.temp.dir(prefix = "rule-spawn-")
    val previous = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    os.write(root / "model-rules.mode", "rules\n")
    os.write(root / "model-rules.dsl", "rule limited { model a/m1 queue-seconds 0 }")
    val program = Dispatcher.parallel[IO].use { dispatcher =>
      for
        configRef <- IO.ref(capCfg)
        ledger <- ledgerFactory
        rateLimiter <- RateLimiter.create()
        tracker <- nebflow.core.FileChangeTracker.create(os.pwd.toString)
        locks <- nebflow.core.tools.FileLockManager.create
        thinking <- IO.ref(ThinkingConfig())
        overrides <- IO.ref(Map.empty[String, ModelCandidate])
        muted <- IO.ref(false)
        resources = SharedResources(
          llm = null,
          dispatcher = dispatcher,
          sessionStore = SessionStore(root / "sessions", root / "tasks"),
          projectRoot = os.pwd,
          thinkingConfigRef = thinking,
          rateLimiter = rateLimiter,
          fileChangeTracker = tracker,
          contextWindow = 100000,
          agentLibrary = new AgentLibrary(root / "agents"),
          taskStore = nebflow.core.task.FileTaskStore,
          historyArchiver = nebflow.core.compact.HistoryArchiver.fileSystem(root / "archives"),
          fileLockManager = locks,
          sessionModelOverrides = overrides,
          providerRegistry = new ProviderRegistry(configRef, NullBackend),
          providerConcurrency = ledger,
          healthMonitor = nebflow.llm.ProviderHealthMonitor(null),
          actorSystem = system,
          subAgentTaskStore = new SubAgentTaskStore(root / "subagent-tasks"),
          voiceMutedRef = muted,
          beforeTicketedSpawn = beforeTicketedSpawn,
          beforeTicketRelease = beforeTicketRelease
        )
        params = nebflow.core.node.NodeRunner.SpawnParams(
          agentDef = AgentDef(
            name = "rule-spawn",
            description = "test",
            tools = Nil,
            model = Some(AgentModelConfig(Some("a/m1"), Nil))
          ),
          resources = resources,
          sessionId = "rule-spawn",
          sessionName = "rule-spawn",
          depth = 0,
          parentRef = None,
          wsSend = _ => IO.unit,
          admissionGuard = false,
          ruleKind = AgentKind.Root
        )
        _ <- check(resources, params, ledger)
      yield ()
    }
    try program.guarantee(system.stopAll).unsafeRunSync()
    finally PathUtil.setDataRoot(previous)

  test("real ticketed spawn rejects an independent request in the reserved window") {
    val entered = cats.effect.Deferred.unsafe[IO, Unit]
    val gate = cats.effect.Deferred.unsafe[IO, Unit]
    val calls = Ref.unsafe[IO, Int](0)
    val system = ActorSystem("reserved-window")
    val hook = calls.update(_ + 1) *> entered.complete(()).void *> gate.get
    productionSpawnFixture(system, beforeTicketedSpawn = hook) { (resources, params, ledger) =>
      resources.spawnAgentActor(system, params).start.flatMap { first =>
        (for
          _ <- entered.get.timeout(10.seconds)
          duplicate <- resources.spawnAgentActor(system, params).attempt.timeout(10.seconds)
          count <- calls.get
          reserved <- ledger.ruleSnapshot
          _ <- gate.complete(())
          ref <- first.joinWithNever
          _ <- system.stop(ref)
          done <- ledger.ruleSnapshot
        yield
          assert(
            duplicate.swap.toOption.exists(_.getMessage.contains("spawn-already-reserved")),
            "independent duplicate must be rejected while reserved"
          )
          assertEquals(count, 1, "duplicate must not reach actor creation")
          assert(
            reserved._1.ruleReferences
              .get("rule-spawn")
              .flatMap(_.spawnState)
              .exists(_.isInstanceOf[ProviderConcurrency.Reserved])
          )
          assert(
            done._1.byProvider.isEmpty && done._1.ruleReferences.isEmpty,
            "terminal release must clear the reservation"
          )
        ).guarantee(gate.complete(()).void *> first.cancel)
      }
    }
  }

  test("real ticketed spawn failure before actor creation releases quota for retry") {
    val attempts = Ref.unsafe[IO, Int](0)
    val settlements = Ref.unsafe[IO, Int](0)
    val system = ActorSystem("failure-window")
    val hook = attempts
      .getAndUpdate(_ + 1)
      .flatMap(n => if n == 0 then IO.raiseError(new RuntimeException("injected-before-create")) else IO.unit)
    val factory = ProviderConcurrency.createWithClock(
      ProviderConcurrency.empty,
      IO.monotonic,
      afterLock = name => if name == "spawn-settled" then settlements.update(_ + 1) else IO.unit
    )
    productionSpawnFixture(system, factory, hook) { (resources, params, ledger) =>
      for
        failed <- resources.spawnAgentActor(system, params).attempt
        released <- ledger.ruleSnapshot
        settled <- settlements.get
        retried <- resources.spawnAgentActor(system, params).attempt
        _ <- retried.toOption.traverse_(system.stop)
        done <- ledger.ruleSnapshot
      yield
        assert(failed.swap.toOption.exists(_.getMessage == "injected-before-create"))
        assertEquals(settled, 1, "failed reservation settles exactly once")
        assert(
          released._1.byProvider.isEmpty && released._1.ruleReferences.isEmpty,
          "failure must clear the reservation"
        )
        assert(retried.isRight, s"same-key retry must succeed: $retried")
        assert(done._1.byProvider.isEmpty && done._1.ruleReferences.isEmpty, "retry termination must clear the ledger")
    }
  }

  test("real ticketed spawn cancellation before actor creation releases quota for retry") {
    val entered = cats.effect.Deferred.unsafe[IO, Unit]
    val gate = cats.effect.Deferred.unsafe[IO, Unit]
    val attempts = Ref.unsafe[IO, Int](0)
    val settlements = Ref.unsafe[IO, Int](0)
    val system = ActorSystem("cancel-window")
    val hook =
      attempts.getAndUpdate(_ + 1).flatMap(n => if n == 0 then entered.complete(()).void *> gate.get else IO.unit)
    val factory = ProviderConcurrency.createWithClock(
      ProviderConcurrency.empty,
      IO.monotonic,
      afterLock = name => if name == "spawn-settled" then settlements.update(_ + 1) else IO.unit
    )
    productionSpawnFixture(system, factory, hook) { (resources, params, ledger) =>
      resources.spawnAgentActor(system, params).start.flatMap { first =>
        (for
          _ <- entered.get.timeout(10.seconds)
          _ <- first.cancel
          outcome <- first.join
          released <- ledger.ruleSnapshot
          settled <- settlements.get
          retried <- resources.spawnAgentActor(system, params).attempt
          _ <- retried.toOption.traverse_(system.stop)
          done <- ledger.ruleSnapshot
        yield
          assert(outcome.isInstanceOf[cats.effect.kernel.Outcome.Canceled[?, ?, ?]])
          assertEquals(settled, 1, "canceled reservation settles exactly once")
          assert(
            released._1.byProvider.isEmpty && released._1.ruleReferences.isEmpty,
            "cancellation must clear the reservation"
          )
          assert(retried.isRight, s"same-key retry must succeed: $retried")
          assert(
            done._1.byProvider.isEmpty && done._1.ruleReferences.isEmpty,
            "retry termination must clear the ledger"
          )
        ).guarantee(gate.complete(()).void *> first.cancel)
      }
    }
  }

  test("supervisor stop-path restart waits for the old ticket release") {
    val system = ActorSystem("supervised-window")
    val entered = cats.effect.Deferred.unsafe[IO, Unit]
    val gate = cats.effect.Deferred.unsafe[IO, Unit]
    val restartResult = cats.effect.Deferred.unsafe[IO, Either[Throwable, nebflow.actor.ActorRef[AgentCommand]]]
    val settlements = Ref.unsafe[IO, Int](0)
    val releaseHook = entered.complete(()).void *> gate.get
    val factory = ProviderConcurrency.createWithClock(
      ProviderConcurrency.empty,
      IO.monotonic,
      afterLock = name => if name == "spawn-settled" then settlements.update(_ + 1) else IO.unit
    )
    productionSpawnFixture(system, factory, beforeTicketRelease = releaseHook) { (resources, original, ledger) =>
      val params = original.copy(ruleKind = AgentKind.Delegate)
      val parent = "supervised-parent"
      val child = params.sessionId
      (for
        _ <- resources.subAgentTaskStore.recordTask(
          SubAgentTask(
            taskId = child,
            parentSessionId = parent,
            agentName = "rule-spawn",
            prompt = "test",
            description = "test",
            status = "running",
            retryCount = 0,
            spawnedAt = System.currentTimeMillis(),
            completedAt = None,
            lastError = None,
            source = "subtask"
          )
        )
        first <- resources.spawnAgentActor(system, params)
        supervisor <- system.spawn(
          nebflow.agent.BackoffSupervisor(
            childRef = first,
            childSpawnFn = (sys, messages) =>
              resources
                .spawnAgentActor(sys, params.copy(initialMessages = messages, withTracking = false))
                .attempt
                .flatTap(r => restartResult.complete(r).void)
                .rethrow,
            childName = child,
            parentRef = None,
            description = "test",
            agentName = "rule-spawn",
            subagentId = child,
            parentSessionId = parent,
            resources = resources,
            initialPrompt = "test",
            source = "subtask",
            minBackoff = 1.millis,
            maxBackoff = 1.millis
          ),
          "supervised-window-parent"
        )
        _ <- first ! AgentCommand.Stop("test-stop")
        _ <- entered.get.timeout(10.seconds)
        held <- ledger.ruleSnapshot
        _ <- gate.complete(())
        result <- restartResult.get.timeout(15.seconds)
        settled <- settlements.get
        _ = assert(
          held._1.ruleReferences.get(child).flatMap(_.spawnState).exists(_.isInstanceOf[ProviderConcurrency.Live]),
          "old ticket remains live until release gate opens"
        )
        _ = assert(result.isRight, s"supervised restart must not fail while old ticket releases: $result")
        _ = assertEquals(settled, 1, "the old ticket must settle exactly once before restart")
        _ <- system.stop(supervisor)
      yield ()).guarantee(gate.complete(()).void)
    }
  }

  test("production spawn promotes the rule reservation and releases it on actor stop") {
    val system = ActorSystem("rule-spawn")
    productionSpawnFixture(system) { (resources, params, ledger) =>
      for
        ref <- resources.spawnAgentActor(system, params)
        live <- ledger.ruleSnapshot
        _ = assert(
          live._1.ruleReferences
            .get("rule-spawn")
            .flatMap(_.spawnState)
            .exists(_.isInstanceOf[ProviderConcurrency.Live]),
          "production spawn must promote rule reservation to Live"
        )
        _ <- system.stop(ref)
        done <- ledger.ruleSnapshot
        _ = assert(
          done._1.byProvider.isEmpty && done._1.ruleReferences.isEmpty,
          "actor termination must release rule quota"
        )
      yield ()
    }
  }

  test("production spawn failure releases the reservation") {
    val system = new ActorSystem:
      private val delegate = ActorSystem("failure")
      def localDevice = delegate.localDevice
      def spawn[Msg](
        behavior: Behavior[Msg],
        name: String,
        ttl: Option[FiniteDuration],
        onTerminate: IO[Unit]
      ): IO[nebflow.actor.ActorRef[Msg]] =
        IO.raiseError(new RuntimeException("expected spawn failure"))
      def resolve[Msg](path: String): IO[nebflow.actor.ActorRef[Msg]] = delegate.resolve(path)
      def stop(ref: nebflow.actor.ActorRef[?]) = delegate.stop(ref)
      def stopAll = delegate.stopAll
      def isAlive(path: ActorPath) = delegate.isAlive(path)
      def watch(watcher: ActorPath, target: ActorPath) = delegate.watch(watcher, target)
      def unwatch(watcher: ActorPath, target: ActorPath) = delegate.unwatch(watcher, target)
      def deadLetterCount = delegate.deadLetterCount
      def replayWatches = delegate.replayWatches
    productionSpawnFixture(system) { (resources, params, ledger) =>
      for
        result <- resources.spawnAgentActor(system, params).attempt
        state <- ledger.ruleSnapshot
      yield
        assert(result.swap.toOption.exists(_.getMessage == "expected spawn failure"))
        assert(
          state._1.byProvider.isEmpty && state._1.ruleReferences.isEmpty,
          "failed spawn must release reserved quota"
        )
    }
  }

  test("production spawn cancellation releases the reservation") {
    val entered = cats.effect.Deferred.unsafe[IO, Unit]
    val system = new ActorSystem:
      private val delegate = ActorSystem("cancel-spawn")
      def localDevice = delegate.localDevice
      def spawn[Msg](
        behavior: Behavior[Msg],
        name: String,
        ttl: Option[FiniteDuration],
        onTerminate: IO[Unit]
      ): IO[nebflow.actor.ActorRef[Msg]] =
        entered.complete(()).void *> IO.never
      def resolve[Msg](path: String): IO[nebflow.actor.ActorRef[Msg]] = delegate.resolve(path)
      def stop(ref: nebflow.actor.ActorRef[?]) = delegate.stop(ref)
      def stopAll = delegate.stopAll
      def isAlive(path: ActorPath) = delegate.isAlive(path)
      def watch(watcher: ActorPath, target: ActorPath) = delegate.watch(watcher, target)
      def unwatch(watcher: ActorPath, target: ActorPath) = delegate.unwatch(watcher, target)
      def deadLetterCount = delegate.deadLetterCount
      def replayWatches = delegate.replayWatches
    productionSpawnFixture(system) { (resources, params, ledger) =>
      for
        fiber <- resources.spawnAgentActor(system, params).start
        _ <- entered.get.timeout(10.seconds)
        reserved <- ledger.ruleSnapshot
        _ = assert(
          reserved._1.ruleReferences
            .get("rule-spawn")
            .flatMap(_.spawnState)
            .exists(_.isInstanceOf[ProviderConcurrency.Reserved]),
          "spawn must have reserved before cancellation"
        )
        _ <- fiber.cancel
        outcome <- fiber.join
        state <- ledger.ruleSnapshot
      yield
        assert(outcome.isInstanceOf[cats.effect.kernel.Outcome.Canceled[?, ?, ?]], "spawn must actually be canceled")
        assert(
          state._1.byProvider.isEmpty && state._1.ruleReferences.isEmpty,
          "canceled spawn must release reserved quota"
        )
    }
  }

  test("production actor terminates before spawn returns without resurrecting its reservation") {
    val observed = Ref.unsafe[IO, Int](0)
    val settled = Ref.unsafe[IO, Int](0)
    val system = new ActorSystem:
      private val delegate = ActorSystem("early-spawn")
      def localDevice = delegate.localDevice
      def spawn[Msg](
        behavior: Behavior[Msg],
        name: String,
        ttl: Option[FiniteDuration],
        onTerminate: IO[Unit]
      ): IO[nebflow.actor.ActorRef[Msg]] =
        cats.effect.Deferred[IO, Unit].flatMap { terminated =>
          delegate
            .spawn(behavior, name, ttl, observed.update(_ + 1) *> onTerminate *> terminated.complete(()).void)
            .flatMap(ref =>
              IO.sleep(20.millis) *> delegate.stop(ref) *> terminated.get.timeout(10.seconds) *> onTerminate.as(ref)
            )
        }
      def resolve[Msg](path: String): IO[nebflow.actor.ActorRef[Msg]] = delegate.resolve(path)
      def stop(ref: nebflow.actor.ActorRef[?]) = delegate.stop(ref)
      def stopAll = delegate.stopAll
      def isAlive(path: ActorPath) = delegate.isAlive(path)
      def watch(watcher: ActorPath, target: ActorPath) = delegate.watch(watcher, target)
      def unwatch(watcher: ActorPath, target: ActorPath) = delegate.unwatch(watcher, target)
      def deadLetterCount = delegate.deadLetterCount
      def replayWatches = delegate.replayWatches
    val factory = ProviderConcurrency.createWithClock(
      ProviderConcurrency.empty,
      IO.monotonic,
      afterLock = name => if name == "spawn-settled" then settled.update(_ + 1) else IO.unit
    )
    productionSpawnFixture(system, factory) { (resources, params, ledger) =>
      for
        _ <- resources.spawnAgentActor(system, params)
        count <- observed.get
        settlements <- settled.get
        state <- ledger.ruleSnapshot
      yield
        assertEquals(count, 1, "actor terminal effect must execute once before spawn returns")
        assertEquals(settlements, 1, "duplicate terminal release and late promotion must settle quota exactly once")
        assert(
          state._1.byProvider.isEmpty && state._1.ruleReferences.isEmpty,
          "late promotion must not resurrect a terminated actor reservation"
        )
    }
  }

  test("boot reconcile reclaims reserved and absent live while preserving live owners") {
    cats.effect.testkit.TestControl.executeEmbed(for
      settlements <- Ref.of[IO, Int](0)
      ledger <- ProviderConcurrency.createWithClock(
        ProviderConcurrency.empty,
        IO.monotonic,
        afterLock = name => if name == "spawn-settled" then settlements.update(_ + 1) else IO.unit
      )
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", None))
      reserved <- ledger.acquireRule("reserved", "g", "r", candidates, 10.seconds)
      reservedTicket <- ledger.reserveSpawn(reserved.token)
      absent <- ledger.acquireRule("absent", "g", "r", candidates, 10.seconds)
      absentTicket <- ledger.reserveSpawn(absent.token)
      kept <- ledger.acquireRule("kept", "g", "r", candidates, 10.seconds)
      keptTicket <- ledger.reserveSpawn(kept.token)
      system = ActorSystem("reconcile-test")
      absentRef <- system.spawn(Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)), "absent")
      keptRef <- system.spawn(Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)), "kept")
      _ <- ledger.promoteSpawn(absentTicket, absentRef) *> ledger.promoteSpawn(keptTicket, keptRef)
      _ <- ledger.reconcileBoot(Set("reserved", "kept"))
      state <- ledger.ruleSnapshot
      _ = assert(!state._1.ruleReferences.contains("reserved"), "boot must reclaim Reserved even if name is live")
      _ = assert(!state._1.ruleReferences.contains("absent"), "boot must reclaim absent Live")
      _ = assert(state._1.ruleReferences.contains("kept"), "boot must preserve Live in live set")
      before <- settlements.get
      _ <- ledger.releaseSpawn(reservedTicket) *> ledger.releaseSpawn(absentTicket)
      after <- settlements.get
      _ = assertEquals(after, before, "late terminal effects must not settle reclaimed tickets")
      _ <- ledger.releaseSpawn(keptTicket) *> system.stopAll
    yield ())
  }

  test("duplicate spawn reservation rejects without replacing reserved or live state") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      acquired <- ledger.acquireRule(
        "duplicate",
        "g",
        "r",
        List(ProviderConcurrency.RuleCandidate("a", "m", Some(1))),
        10.seconds
      )
      ticket <- ledger.reserveSpawn(acquired.token)
      before <- ledger.ruleSnapshot
      other <- ledger.acquireRule(
        "duplicate",
        "g",
        "r",
        List(ProviderConcurrency.RuleCandidate("a", "m", Some(1))),
        10.seconds
      )
      beforeOther <- ledger.ruleSnapshot
      reservedAgain <- ledger.reserveSpawn(other.token).attempt
      after <- ledger.ruleSnapshot
      system = ActorSystem("duplicate-test")
      ref <- system.spawn(Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)), "duplicate")
      promoted <- ledger.promoteSpawn(ticket, ref)
      liveBefore <- ledger.ruleSnapshot
      liveAgain <- ledger.reserveSpawn(other.token).attempt
      liveAfter <- ledger.ruleSnapshot
      _ <- ledger.release(other.token) *> ledger.release(acquired.token) *> system.stopAll
    yield
      assert(
        reservedAgain.swap.toOption.exists(_.getMessage.contains("spawn-already-reserved")),
        "duplicate Reserved must name its state"
      )
      assertEquals(after._1, beforeOther._1)
      assert(promoted)
      assert(
        liveAgain.swap.toOption.exists(_.getMessage.contains("spawn-already-live")),
        "duplicate Live must name its state"
      )
      assertEquals(liveAfter._1, liveBefore._1))
  }

  test("terminal generation release removes all same-generation references but not a successor") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      first <- ledger.acquireRule("actor", "g1", "r", candidates, 10.seconds)
      second <- ledger.acquireRule("actor", "g1", "r", candidates, 10.seconds)
      firstTicket <- ledger.reserveSpawn(first.token)
      _ <- ledger.releaseSpawn(firstTicket)
      empty <- ledger.ruleSnapshot
      _ = assert(
        empty._1.byProvider.isEmpty && empty._1.ruleReferences.isEmpty,
        "terminal release must settle every same-generation reference"
      )
      successor <- ledger.acquireRule("actor", "g2", "r", candidates, 10.seconds)
      successorTicket <- ledger.reserveSpawn(successor.token)
      _ <- ledger.releaseSpawn(firstTicket)
      held <- ledger.ruleSnapshot
      _ <- ledger.releaseSpawn(successorTicket)
      done <- ledger.ruleSnapshot
    yield
      assert(
        empty._1.byProvider.isEmpty && empty._1.ruleReferences.isEmpty,
        "terminal release must settle every same-generation reference"
      )
      assertEquals(held._1.byProvider, Map("a" -> Set("actor")))
      assertEquals(held._1.ruleReferences("actor").generation, "g2")
      assert(done._1.byProvider.isEmpty))
  }

  test("late terminal release cannot release a successor in the same generation") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      first <- ledger.acquireRule("same-generation", "g", "r", candidates, 10.seconds)
      firstTicket <- ledger.reserveSpawn(first.token)
      _ <- ledger.releaseSpawn(firstTicket)
      successor <- ledger.acquireRule("same-generation", "g", "r", candidates, 10.seconds)
      successorTicket <- ledger.reserveSpawn(successor.token)
      _ <- ledger.releaseSpawn(firstTicket)
      held <- ledger.ruleSnapshot
      _ = assertEquals(
        held._1.byProvider,
        Map("a" -> Set("same-generation")),
        "late old terminal release must not release the successor"
      )
      _ <- ledger.releaseSpawn(successorTicket)
    yield ())
  }

  test("terminal release before promotion cannot resurrect a reserved token") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      token <- ledger.acquireRule(
        "early",
        "g",
        "r",
        List(ProviderConcurrency.RuleCandidate("a", "m", Some(1))),
        10.seconds
      )
      ticket <- ledger.reserveSpawn(token.token)
      _ <- ledger.release(token.token)
      system = ActorSystem("promotion-test")
      ref <- system.spawn(Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)), "early")
      promoted <- ledger.promoteSpawn(ticket, ref)
      state <- ledger.ruleSnapshot
      _ <- system.stopAll
    yield
      assert(!promoted, "late promotion must not resurrect an already released reservation")
      assert(state._1.byProvider.isEmpty))
  }

  test("admission samples deadline after acquiring the ledger lock") {
    cats.effect.testkit.TestControl.executeEmbed(for
      calls <- Ref.of[IO, Int](0)
      locked <- cats.effect.Deferred[IO, Unit]
      unlock <- cats.effect.Deferred[IO, Unit]
      sampling <- cats.effect.Deferred[IO, Unit]
      clock = calls.updateAndGet(_ + 1).flatMap {
        case 2 => locked.complete(()).void *> unlock.get *> IO.monotonic
        case 3 => sampling.complete(()).void *> IO.monotonic
        case _ => IO.monotonic
      }
      ledger <- ProviderConcurrency.createWithClock(ProviderConcurrency.empty, clock)
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
      releasing <- ledger.release(owner.token).start
      _ <- locked.get
      ready <- cats.effect.Deferred[IO, Unit]
      acquiring <- ledger.acquireRule("next", "g1", "r", candidates, 10.seconds, ready.complete(()).void).start
      _ <- IO.cede *> IO.sleep(3.seconds) *> unlock.complete(()) *> releasing.joinWithNever *> ready.get
      state <- ledger.ruleSnapshot
      next <- acquiring.joinWithNever
      _ <- ledger.release(next.token)
    yield assertEquals(state._1.ruleReferences("next").references.values.toList, List(13.seconds)))
  }

  test("zero timeout succeeds immediately with an empty slot and expires when queued") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      direct <- ledger.acquireRule("direct", "g0", "r", candidates, Duration.Zero).attempt
      state <- ledger.ruleSnapshot
      queued <- ledger.acquireRule("queued", "g1", "r", candidates, Duration.Zero).attempt
      after <- ledger.ruleSnapshot
      _ <- direct.fold(_ => IO.unit, result => ledger.release(result.token))
      finalState <- ledger.ruleSnapshot
    yield
      assert(direct.isRight)
      assert(queued.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]))
      List(state, after, finalState).foreach(s => assertRuleInvariants(s._1))
      assertEquals(after._2, Nil)
      assertEquals(finalState._1.byProvider, Map.empty[String, Set[String]]))
  }

  test("same generation reenters an occupied pin without consuming another slot") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      first <- ledger.acquireRule("actor", "g1", "r", candidates, 10.seconds)
      before <- ledger.ruleSnapshot
      second <- ledger.acquireRule("actor", "g1", "r", candidates, Duration.Zero)
      reentered <- ledger.ruleSnapshot
      _ <- ledger.release(first.token)
      held <- ledger.ruleSnapshot
      _ <- ledger.release(second.token)
      done <- ledger.ruleSnapshot
    yield
      List(before, reentered, held, done).foreach(s => assertRuleInvariants(s._1))
      assertEquals(first.pin, second.pin)
      assertNotEquals(first.token.referenceId, second.token.referenceId)
      assertEquals(reentered._1.byProvider, Map("a" -> Set("actor")))
      assertEquals(reentered._1.ruleReferences("actor").references.size, 2)
      assertEquals(held._1.byProvider, Map("a" -> Set("actor")))
      assertEquals(done._1.byProvider, Map.empty[String, Set[String]]))
  }

  test("early timer wake rechecks clock and sleeps only remaining duration") {
    cats.effect.testkit.TestControl.executeEmbed(for
      recorded <- cats.effect.Ref.of[IO, Vector[scala.concurrent.duration.FiniteDuration]](Vector.empty)
      awake <- cats.effect.Deferred[IO, Unit]
      early <- cats.effect.Deferred[IO, Unit]
      secondSleep <- cats.effect.Deferred[IO, Unit]
      timer = (duration: scala.concurrent.duration.FiniteDuration) =>
        recorded.modify(xs => (xs :+ duration, xs.isEmpty)).flatMap {
          case true => awake.complete(()).void *> early.get
          case false => secondSleep.complete(()).void *> IO.sleep(duration)
        }
      ledger <- ProviderConcurrency.createWithClock(ProviderConcurrency.empty, IO.monotonic, timer)
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      waiter <- ledger.acquireRule("waiter", "g1", "r", candidates, 10.seconds, ready.complete(()).void).attempt.start
      _ <- ready.get *> awake.get *> IO.sleep(3.seconds) *> early.complete(())
      event <- IO.race(secondSleep.get, waiter.joinWithNever)
      waits <- recorded.get
      state <- ledger.ruleSnapshot
      _ <- ledger.release(owner.token)
      result <- waiter.joinWithNever
    yield
      assert(event.isLeft, "early timer wake must not time out before the deadline")
      assertEquals(waits, Vector(10.seconds, 7.seconds))
      assertEquals(state._2, List("waiter"))
      assert(result.isRight))
  }

  test("mutex contention black-box witness") {
    for
      entered <- cats.effect.Deferred[IO, Unit]
      release <- cats.effect.Deferred[IO, Unit]
      started <- cats.effect.Deferred[IO, Unit]
      probeStarted <- cats.effect.Deferred[IO, Unit]
      waiterDone <- cats.effect.Deferred[IO, Unit]
      probeDone <- cats.effect.Deferred[IO, Unit]
      control <- cats.effect.testkit.TestControl.execute(for
        mutex <- cats.effect.std.Mutex[IO]
        holder <- mutex.lock.surround(entered.complete(()).void *> release.get).start
        _ <- entered.get
        // After the start signal the only possible suspension is this mutex lock.
        waiter <- (started.complete(()).void *> mutex.lock.surround(IO.unit))
          .guarantee(waiterDone.complete(()).void)
          .start
        probe <- (probeStarted.complete(()).void *> mutex.lock.surround(IO.unit))
          .guarantee(probeDone.complete(()).void)
          .start
        _ <- holder.joinWithNever *> waiter.joinWithNever *> probe.joinWithNever
      yield ())
      _ <- control.tick
      holderEntered <- entered.tryGet
      waiterStarted <- started.tryGet
      probeHasStarted <- probeStarted.tryGet
      waiterBefore <- waiterDone.tryGet
      probeBefore <- probeDone.tryGet
      _ <- IO {
        assert(holderEntered.nonEmpty)
        assert(waiterStarted.nonEmpty)
        assert(probeHasStarted.nonEmpty)
        assertEquals(waiterBefore, None)
        assertEquals(probeBefore, None)
      }
      _ <- release.complete(()) *> control.tick
      waiterAfter <- waiterDone.tryGet
      probeAfter <- probeDone.tryGet
      outcome <- control.results
    yield
      assert(waiterAfter.nonEmpty)
      assert(probeAfter.nonEmpty)
      assert(outcome.nonEmpty)
  }

  test("reconcile waits on the admission lock and retains in-flight pin") {
    for
      locked <- cats.effect.Deferred[IO, Unit]
      gate <- cats.effect.Deferred[IO, Unit]
      started <- cats.effect.Deferred[IO, Unit]
      finished <- cats.effect.Deferred[IO, Unit]
      result <- cats.effect.Deferred[IO, ProviderConcurrency.Counts]
      calls <- Ref.of[IO, Int](0)
      clock = calls.getAndUpdate(_ + 1).flatMap {
        case 0 => locked.complete(()).void *> gate.get *> IO.monotonic
        case _ => IO.monotonic
      }
      // Signals just before the real mutex request; it does not prove lock registration.
      before = (operation: String) => if operation == "reconcile" then started.complete(()).void else IO.unit
      control <- cats.effect.testkit.TestControl.execute(for
        ledger <- ProviderConcurrency.createWithClock(ProviderConcurrency.empty, clock, IO.sleep, before)
        candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
        holder <- ledger.acquireRule("inflight", "g", "r", candidates, 10.seconds).start
        _ <- locked.get
        waiter <- ledger.reconcile(Set.empty).guarantee(finished.complete(()).void).start
        _ <- holder.joinWithNever *> waiter.joinWithNever
        snapshot <- ledger.ruleSnapshot
        _ <- result.complete(snapshot._1)
      yield ())
      _ <- control.tick
      seen <- started.tryGet
      pending <- finished.tryGet
      gateBefore <- gate.tryGet
      _ <- IO {
        assert(seen.nonEmpty)
        assertEquals(pending, None)
        assertEquals(gateBefore, None)
      }
      _ <- gate.complete(()) *> control.tick
      done <- finished.tryGet
      state <- result.tryGet
    yield
      assert(done.nonEmpty)
      assertEquals(state.map(_.byProvider), Some(Map("a" -> Set("inflight"))))
  }

  test("handoff at exact deadline expires while release waits on admission lock") {
    for
      armed <- Ref.of[IO, Boolean](false)
      locked <- cats.effect.Deferred[IO, Unit]
      gate <- cats.effect.Deferred[IO, Unit]
      started <- cats.effect.Deferred[IO, Unit]
      released <- cats.effect.Deferred[IO, Unit]
      outcome <- cats.effect.Deferred[IO, Either[Throwable, ProviderConcurrency.RuleAcquired]]
      clock = armed.getAndSet(false).flatMap {
        case true => locked.complete(()).void *> gate.get *> IO.monotonic
        case false => IO.monotonic
      }
      // This signal precedes the real release mutex request; it does not assert registration.
      before = (operation: String) => if operation == "release" then started.complete(()).void else IO.unit
      control <- cats.effect.testkit.TestControl.execute(for
        ledger <- ProviderConcurrency.createWithClock(ProviderConcurrency.empty, clock, _ => IO.never, before)
        candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
        owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
        ready <- cats.effect.Deferred[IO, Unit]
        waiter <- ledger.acquireRule("waiter", "g1", "r", candidates, 1.second, ready.complete(()).void).attempt.start
        _ <- ready.get *> armed.set(true)
        holder <- ledger.acquireRule("holder", "g2", "r", candidates, 20.seconds).start
        _ <- locked.get
        releasing <- ledger.release(owner.token).guarantee(released.complete(()).void).start
        _ <- releasing.joinWithNever
        result <- waiter.joinWithNever
        _ <- outcome.complete(result) *> holder.cancel
      yield ())
      _ <- control.tick
      seen <- started.tryGet
      pending <- released.tryGet
      closed <- gate.tryGet
      _ <- IO { assert(seen.nonEmpty); assertEquals(pending, None); assertEquals(closed, None) }
      _ <- control.advanceAndTick(1.second) *> gate.complete(()) *> control.tick
      done <- released.tryGet
      result <- outcome.tryGet
    yield
      assert(done.nonEmpty)
      assert(result.exists(_.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException])))
  }

  test("deadline timeout waits on admission lock and expires before release") {
    for
      armed <- Ref.of[IO, Boolean](false)
      locked <- cats.effect.Deferred[IO, Unit]
      gate <- cats.effect.Deferred[IO, Unit]
      started <- cats.effect.Deferred[IO, Unit]
      entered <- cats.effect.Deferred[IO, Unit]
      finished <- cats.effect.Deferred[IO, Unit]
      result <- cats.effect.Deferred[IO, Either[Throwable, ProviderConcurrency.RuleAcquired]]
      clock = armed.getAndSet(false).flatMap {
        case true => locked.complete(()).void *> gate.get *> IO.monotonic
        case false => IO.monotonic
      }
      // The signal precedes the actual timeout mutex request; it is not lock registration.
      before = (operation: String) => if operation == "timeout" then started.complete(()).void else IO.unit
      after = (operation: String) => if operation == "timeout" then entered.complete(()).void else IO.unit
      control <- cats.effect.testkit.TestControl.execute(for
        ledger <- ProviderConcurrency.createWithClock(ProviderConcurrency.empty, clock, IO.sleep, before, after)
        candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
        owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
        ready <- cats.effect.Deferred[IO, Unit]
        waiter <- ledger
          .acquireRule("waiter", "g1", "r", candidates, 1.second, ready.complete(()).void)
          .attempt
          .guarantee(finished.complete(()).void)
          .start
        _ <- ready.get *> armed.set(true)
        holder <- ledger.acquireRule("holder", "g2", "r", candidates, 20.seconds).start
        _ <- locked.get
        outcome <- IO.race(waiter.joinWithNever, IO.sleep(5.seconds))
        _ <- outcome.fold(x => result.complete(x).void, _ => IO.unit)
        _ <- ledger.release(owner.token) *> holder.cancel
      yield ())
      _ <- control.tick *> control.advanceAndTick(1.second)
      seen <- started.tryGet
      inside <- entered.tryGet
      pending <- finished.tryGet
      closed <- gate.tryGet
      _ <- IO {
        assert(seen.nonEmpty); assertEquals(inside, None); assertEquals(pending, None); assertEquals(closed, None)
      }
      _ <- gate.complete(()) *> control.tick
      insideAfter <- entered.tryGet
      done <- finished.tryGet
      outcome <- result.tryGet
    yield
      assert(insideAfter.nonEmpty, "timeout path did not enter lock")
      assert(done.nonEmpty, "timeout path did not complete after lock release")
      assert(outcome.exists(_.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException])))
  }

  test("same deadline release and timeout lock orders both expire") {
    import cats.effect.Deferred
    def run(releaseFirst: Boolean): IO[List[Boolean]] =
      for
        releaseArrived <- Deferred[IO, Unit]
        releaseEntered <- Deferred[IO, Unit]
        gate <- Deferred[IO, Unit]
        ready <- Deferred[IO, Unit]
        startRelease <- Deferred[IO, Unit]
        output <- Deferred[IO, List[Boolean]]
        done1 <- Deferred[IO, Boolean]
        done2 <- Deferred[IO, Boolean]
        arrivals <- Ref.of[IO, Int](0)
        entries <- Ref.of[IO, Int](0)
        firstRelease <- Ref.of[IO, Boolean](true)
        before = (op: String) =>
          op match
            case "release" => releaseArrived.complete(()).void
            case "timeout" => arrivals.update(_ + 1)
            case _ => IO.unit
        after = (op: String) =>
          op match
            case "release" =>
              releaseEntered.complete(()).void *> firstRelease
                .getAndSet(false)
                .flatMap(first => if first && releaseFirst then gate.get else IO.unit)
            case "timeout" =>
              entries.updateAndGet(_ + 1).flatMap(n => if !releaseFirst && n == 1 then gate.get else IO.unit)
            case _ => IO.unit
        control <- cats.effect.testkit.TestControl.execute(for
          ledger <- ProviderConcurrency.createWithClock(
            ProviderConcurrency.empty,
            IO.monotonic,
            IO.sleep,
            before,
            after
          )
          candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
          owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
          admitted1 <- Deferred[IO, Unit]
          admitted2 <- Deferred[IO, Unit]
          w1 <- ledger
            .acquireRule("w1", "g1", "r", candidates, 1.second, admitted1.complete(()).void)
            .attempt
            .flatTap(_ => done1.complete(true).flatMap(first => IO(assert(first))))
            .start
          _ <- admitted1.get
          w2 <- ledger
            .acquireRule("w2", "g2", "r", candidates, 1.second, admitted2.complete(()).void)
            .attempt
            .flatTap(_ => done2.complete(true).flatMap(first => IO(assert(first))))
            .start
          _ <- admitted2.get
          queued <- ledger.ruleSnapshot
          _ <- IO(assertEquals(queued._2, List("w1", "w2"))) *> ready.complete(())
          _ <- startRelease.get
          _ <- ledger.release(owner.token)
          result1 <- w1.joinWithNever
          result2 <- w2.joinWithNever
          state <- ledger.ruleSnapshot
          _ <- ledger.release(owner.token)
          repeated <- ledger.ruleSnapshot
          fresh <- ledger.acquireRule("fresh", "g3", "r", candidates, 1.second)
          _ <- ledger.release(fresh.token)
          finalState <- ledger.ruleSnapshot
          expired = List(result1, result2).map(
            _.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException])
          )
          clean =
            state._1.byProvider.isEmpty && state._2.isEmpty && state._1.ruleReferences.isEmpty && repeated == state && finalState._1.byProvider.isEmpty && finalState._1.ruleReferences.isEmpty && fresh.pin.pinnedProviderId == "a"
          _ <- output.complete(expired.map(_ && clean))
        yield ())
        _ <- control.tick
        isReady <- ready.tryGet
        _ <- IO(assert(isReady.nonEmpty, "both waiters must queue"))
        _ <- (if releaseFirst then startRelease.complete(()).void *> control.tick else IO.unit)
        inRelease <- releaseEntered.tryGet
        _ <- IO(if releaseFirst then assert(inRelease.nonEmpty, "owner release must hold lock"))
        _ <- control.advanceAndTick(1.second)
        arrived <- arrivals.get
        entered <- entries.get
        pending1 <- done1.tryGet
        pending2 <- done2.tryGet
        _ <- IO {
          assertEquals(arrived, 2, "both timeout paths must reach lock");
          assertEquals(entered, if releaseFirst then 0 else 1, "timeout lock entries before owner release");
          assertEquals(pending1, None); assertEquals(pending2, None)
        }
        _ <- gate.complete(()) *> control.tick
        _ <- (if releaseFirst then IO.unit else startRelease.complete(()).void *> control.tick)
        left <- entries.get
        released <- releaseArrived.tryGet
        _ <- control.advanceAndTick(2.seconds)
        result <- output.tryGet
        finished1 <- done1.tryGet
        finished2 <- done2.tryGet
      yield
        assertEquals(finished1, Some(true))
        assertEquals(finished2, Some(true))
        assertEquals(left, 2, "both timeout paths must enter after lock release")
        assert(released.nonEmpty, "owner release must arrive")
        assert(result.nonEmpty, "scenario did not finish within virtual bound")
        result.getOrElse(Nil)
    for
      first <- run(true)
      second <- run(false)
    yield
      assertEquals(first, List(true, true), "release-first must expire both and clean up")
      assertEquals(second, first, "both lock orders must expire and clean up")
  }

  test("deadline handoff first expires queued reference and advances next") {
    cats.effect.testkit.TestControl.executeEmbed(for
      timerGate <- cats.effect.Deferred[IO, Unit]
      ledger <- ProviderConcurrency.createWithClock(
        ProviderConcurrency.empty,
        IO.monotonic,
        d => IO.sleep(d) *> timerGate.get
      )
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("first", "g1", "r", candidates, 1.second, ready.complete(()).void).attempt.start
      _ <- ready.get
      ready2 <- cats.effect.Deferred[IO, Unit]
      next <- ledger.acquireRule("next", "g2", "r", candidates, 10.seconds, ready2.complete(()).void).start
      _ <- ready2.get *> IO.sleep(1.second) *> ledger.release(owner.token)
      state <- ledger.ruleSnapshot
      result <- first.joinWithNever
      acquired <- IO.race(next.joinWithNever, IO.sleep(1.second))
      _ <- timerGate.complete(()) *> acquired.fold(x => ledger.release(x.token), _ => next.cancel)
    yield
      assert(acquired.isLeft, "到截止等时仍未过期／未推进")
      assert(result.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]))
      assertEquals(state._1.byProvider, Map("a" -> Set("next")))
      assertRuleInvariants(state._1))
  }

  test("deadline timeout first expires queued reference and advances next") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("first", "g1", "r", candidates, 1.second, ready.complete(()).void).attempt.start
      _ <- ready.get
      ready2 <- cats.effect.Deferred[IO, Unit]
      next <- ledger.acquireRule("next", "g2", "r", candidates, 10.seconds, ready2.complete(()).void).start
      _ <- ready2.get
      result <- first.joinWithNever
      before <- ledger.ruleSnapshot
      _ <- ledger.release(owner.token)
      acquired <- next.joinWithNever
      state <- ledger.ruleSnapshot
      _ <- ledger.release(acquired.token)
    yield
      assert(result.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]))
      assertEquals(before._2, List("next"))
      assertEquals(state._1.byProvider, Map("a" -> Set("next")))
      List(before, state).foreach(s => assertRuleInvariants(s._1)))
  }

  test("handoff before deadline remains owned after deadline and drain") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      gate <- cats.effect.Deferred[IO, Unit]
      waiter <- ledger
        .acquireRule("waiter", "g1", "r", candidates, 2.seconds, ready.complete(()).void *> gate.get)
        .attempt
        .start
      _ <- ready.get *> IO.sleep(1.second) *> ledger.release(owner.token)
      handed <- ledger.ruleSnapshot
      _ <- IO.sleep(2.seconds) *> ledger.reconcile(Set.empty)
      after <- ledger.ruleSnapshot
      _ <- gate.complete(())
      result <- waiter.joinWithNever
      _ <- result.fold(_ => IO.unit, x => ledger.release(x.token))
    yield
      assertEquals(handed._1.ruleReferences("waiter").handedAt, Some(1.second))
      assertEquals(after._1.byProvider, Map("a" -> Set("waiter")))
      assert(result.isRight)
      List(handed, after).foreach(s => assertRuleInvariants(s._1)))
  }

  test("shared reference equality and later result use the locked handoff time") {
    import cats.effect.Deferred
    for
      armed <- Ref.of[IO, Boolean](false)
      locked <- Deferred[IO, Unit]
      unlock <- Deferred[IO, Unit]
      arrived <- Deferred[IO, Unit]
      entered <- Deferred[IO, Unit]
      ready <- Deferred[IO, Unit]
      results <- Deferred[IO, (Boolean, Boolean, Boolean)]
      returnGate <- Deferred[IO, Unit]
      clock = armed
        .getAndSet(false)
        .flatMap(x => if x then locked.complete(()).void *> unlock.get *> IO.monotonic else IO.monotonic)
      before = (op: String) => if op == "release" then arrived.complete(()).void else IO.unit
      after = (op: String) => if op == "release" then entered.complete(()).void else IO.unit
      control <- cats.effect.testkit.TestControl.execute(for
        ledger <- ProviderConcurrency.createWithClock(ProviderConcurrency.empty, clock, IO.sleep, before, after)
        candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
        owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
        a <- Deferred[IO, Unit]
        b <- Deferred[IO, Unit]
        first <- ledger
          .acquireRule("waiter", "g1", "r", candidates, 1.second, a.complete(()).void *> returnGate.get)
          .attempt
          .start
        _ <- a.get
        second <- ledger
          .acquireRule("waiter", "g1", "r", candidates, 3.seconds, b.complete(()).void *> returnGate.get)
          .attempt
          .start
        _ <- b.get *> armed.set(true)
        holder <- ledger.acquireRule("holder", "g2", "r", candidates, 20.seconds).start
        _ <- locked.get
        release <- ledger.release(owner.token).start
        _ <- ready.complete(()) *> release.joinWithNever
        state <- ledger.ruleSnapshot
        _ <- returnGate.get
        r1 <- first.joinWithNever
        r2 <- second.joinWithNever
        _ <- r2.fold(_ => IO.unit, x => ledger.release(x.token)) *> holder.cancel
        end <- ledger.ruleSnapshot
        _ <- results.complete(
          (
            r1.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]),
            r2.isRight,
            state._1.ruleReferences
              .get("waiter")
              .exists(r =>
                r.handedAt.contains(1.second) && r.references.values.toList == List(3.seconds)
              ) && end._1.byProvider.isEmpty && end._1.ruleReferences.isEmpty
          )
        )
      yield ())
      _ <- control.tick
      wasReady <- ready.tryGet
      seen <- arrived.tryGet
      inside <- entered.tryGet
      _ <- IO { assert(wasReady.nonEmpty); assert(seen.nonEmpty); assertEquals(inside, None) }
      _ <- control.advanceAndTick(1.second) *> unlock.complete(()) *> control.tick
      gotLock <- entered.tryGet
      _ <- control.advanceAndTick(3.seconds) *> returnGate.complete(()) *> control.tick *> control.advanceAndTick(
        2.seconds
      )
      result <- results.tryGet
    yield
      assert(gotLock.nonEmpty, "release did not enter ledger lock")
      assertEquals(result, Some((true, true, true)), "per-reference deadlines and handoff time")
  }

  test("shared references use each deadline against recorded handoff") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
      ready1 <- cats.effect.Deferred[IO, Unit]
      ready2 <- cats.effect.Deferred[IO, Unit]
      gate <- cats.effect.Deferred[IO, Unit]
      first <- ledger
        .acquireRule("waiter", "g1", "r", candidates, 1.second, ready1.complete(()).void *> gate.get)
        .attempt
        .start
      _ <- ready1.get
      second <- ledger
        .acquireRule("waiter", "g1", "r", candidates, 3.seconds, ready2.complete(()).void *> gate.get)
        .attempt
        .start
      _ <- ready2.get *> IO.sleep(2.seconds) *> ledger.release(owner.token)
      handed <- ledger.ruleSnapshot
      _ <- IO.sleep(2.seconds) *> gate.complete(())
      expired <- first.joinWithNever
      acquired <- second.joinWithNever
      _ <- acquired.fold(_ => IO.unit, x => ledger.release(x.token))
    yield
      assertEquals(handed._1.ruleReferences("waiter").handedAt, Some(2.seconds))
      assertEquals(handed._1.ruleReferences("waiter").references.values.toList, List(3.seconds))
      assert(expired.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]))
      assert(acquired.isRight)
      assertRuleInvariants(handed._1))
  }

  test("queued cancellation precedes handoff with invariant checks") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      initial <- ledger.ruleSnapshot
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 10.seconds)
      occupied <- ledger.ruleSnapshot
      firstReady <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("first", "g1", "r", candidates, 10.seconds, firstReady.complete(()).void).start
      _ <- firstReady.get
      firstQueued <- ledger.ruleSnapshot
      secondReady <- cats.effect.Deferred[IO, Unit]
      second <- ledger.acquireRule("second", "g2", "r", candidates, 10.seconds, secondReady.complete(()).void).start
      _ <- secondReady.get
      bothQueued <- ledger.ruleSnapshot
      _ <- first.cancel
      cancelled <- ledger.ruleSnapshot
      _ <- ledger.release(owner.token)
      handed <- ledger.ruleSnapshot
      acquired <- second.joinWithNever
      _ <- ledger.release(acquired.token)
      finished <- ledger.ruleSnapshot
    yield
      List(initial, occupied, firstQueued, bothQueued, cancelled, handed, finished).foreach(s =>
        assertRuleInvariants(s._1)
      )
      assertEquals(bothQueued._2, List("first", "second"))
      assertEquals(cancelled._2, List("second"))
      assertEquals(handed._1.byProvider, Map("a" -> Set("second")))
      assertEquals(finished._1.byProvider, Map.empty[String, Set[String]]))
  }

  test("handed off waiter cancellation passes its pin to next waiter") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      initial <- ledger.ruleSnapshot
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 10.seconds)
      occupied <- ledger.ruleSnapshot
      firstReady <- cats.effect.Deferred[IO, Unit]
      handedOff <- cats.effect.Deferred[IO, Unit]
      hold <- cats.effect.Deferred[IO, Unit]
      first <- ledger
        .acquireRule(
          "first",
          "g1",
          "r",
          candidates,
          10.seconds,
          firstReady.complete(()).void,
          handedOff.complete(()).void *> hold.get
        )
        .start
      _ <- firstReady.get
      firstQueued <- ledger.ruleSnapshot
      secondReady <- cats.effect.Deferred[IO, Unit]
      second <- ledger.acquireRule("second", "g2", "r", candidates, 10.seconds, secondReady.complete(()).void).start
      _ <- secondReady.get
      bothQueued <- ledger.ruleSnapshot
      _ <- ledger.release(owner.token) *> handedOff.get
      handed <- ledger.ruleSnapshot
      _ <- first.cancel
      afterCancel <- ledger.ruleSnapshot
      acquired <- second.joinWithNever
      _ <- ledger.release(acquired.token)
      finished <- ledger.ruleSnapshot
    yield
      List(initial, occupied, firstQueued, bothQueued, handed, afterCancel, finished).foreach(s =>
        assertRuleInvariants(s._1)
      )
      assertEquals(handed._1.byProvider, Map("a" -> Set("first")))
      assertEquals(handed._2, List("second"))
      assertEquals(afterCancel._1.byProvider, Map("a" -> Set("second")))
      assertEquals(finished._1.byProvider, Map.empty[String, Set[String]]))
  }

  test("rule release hands the occupied slot directly to the FIFO head") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidate = List(ProviderConcurrency.RuleCandidate("a", "m1", Some(1)))
      owner <- ledger.acquireRule("owner", "gen-owner", "rule", candidate, 10.seconds)
      entered <- cats.effect.Deferred[IO, Unit]
      waiter <- ledger
        .acquireRule("waiter", "gen-waiter", "rule", candidate, 10.seconds, entered.complete(()).void)
        .start
      _ <- entered.get
      before <- ledger.ruleSnapshot
      _ <- ledger.release(owner.token)
      pin <- waiter.joinWithNever
      after <- ledger.ruleSnapshot
    yield
      assertEquals(owner.pin.headRef, "a/m1")
      assertEquals(before._1.byProvider, Map("a" -> Set("owner")))
      assertEquals(before._2, List("waiter"))
      assertEquals(pin.pin.headRef, "a/m1")
      assertEquals(pin.pin.pinnedProviderId, "a")
      assertEquals(after._1.byProvider, Map("a" -> Set("waiter")))
      assertEquals(after._2, Nil))
  }

  test("removing FIFO head and cancelling a handed-off owner advances the queue") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidate = List(ProviderConcurrency.RuleCandidate("a", "m1", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidate, 10.seconds)
      firstReady <- cats.effect.Deferred[IO, Unit]
      nextReady <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("first", "g1", "r", candidate, 10.seconds, firstReady.complete(()).void).start
      _ <- firstReady.get
      next <- ledger.acquireRule("next", "g2", "r", candidate, 10.seconds, nextReady.complete(()).void).start
      _ <- nextReady.get *> first.cancel *> ledger.release(owner.token)
      pin <- next.joinWithNever
      held <- ledger.ruleSnapshot
      _ <- ledger.release(pin.token.copy(generation = "wrong"))
      unchanged <- ledger.ruleSnapshot
      _ <- ledger.release(pin.token)
      done <- ledger.ruleSnapshot
    yield
      assertEquals(pin.pin.headRef, "a/m1")
      assertEquals(held._1.byProvider, Map("a" -> Set("next")))
      assertEquals(held._2, Nil)
      assertEquals(unchanged._1.byProvider, held._1.byProvider)
      assertEquals(done._1.byProvider, Map.empty[String, Set[String]])
      assertEquals(done._2, Nil))
  }

  test("real fiber cancellation removes the waiter") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidate = List(ProviderConcurrency.RuleCandidate("a", "m1", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidate, 10.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      fiber <- ledger.acquireRule("waiter", "g1", "r", candidate, 10.seconds, ready.complete(()).void).start
      _ <- ready.get *> fiber.cancel
      snapshot <- ledger.ruleSnapshot
    yield
      assertEquals(snapshot._1.byProvider, Map("a" -> Set("owner")))
      assertEquals(snapshot._2, Nil))
  }

  test("frozen deadline removes expired head and hands off to next") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidate = List(ProviderConcurrency.RuleCandidate("a", "m1", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidate, 10.seconds)
      firstReady <- cats.effect.Deferred[IO, Unit]
      nextReady <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("first", "g1", "r", candidate, 1.second, firstReady.complete(()).void).attempt.start
      _ <- firstReady.get
      next <- ledger.acquireRule("next", "g2", "r", candidate, 10.seconds, nextReady.complete(()).void).start
      _ <- nextReady.get *> IO.sleep(2.seconds) *> ledger.release(owner.token)
      expired <- first.joinWithNever
      pin <- next.joinWithNever
      snapshot <- ledger.ruleSnapshot
    yield
      assert(expired.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]))
      assertEquals(pin.pin.headRef, "a/m1")
      assertEquals(snapshot._1.byProvider, Map("a" -> Set("next")))
      assertEquals(snapshot._2, Nil))
  }

  test("cancellation after handoff before await returns transfers to next") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidate = List(ProviderConcurrency.RuleCandidate("a", "m1", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidate, 10.seconds)
      entered <- cats.effect.Deferred[IO, Unit]
      gate <- cats.effect.Deferred[IO, Unit]
      first <- ledger
        .acquireRule("first", "g1", "r", candidate, 10.seconds, entered.complete(()).void *> gate.get)
        .start
      _ <- entered.get
      ready <- cats.effect.Deferred[IO, Unit]
      second <- ledger.acquireRule("second", "g2", "r", candidate, 10.seconds, ready.complete(()).void).start
      _ <- ready.get *> ledger.release(owner.token)
      handed <- ledger.ruleSnapshot
      canceler <- first.cancel.start
      _ <- IO.sleep(1.millis) *> gate.complete(()) *> canceler.joinWithNever
      pin <- second.joinWithNever
      finalState <- ledger.ruleSnapshot
    yield
      assertRuleInvariants(handed._1)
      assertRuleInvariants(finalState._1)
      assertEquals(handed._1.byProvider, Map("a" -> Set("first")))
      assertEquals(handed._2, List("second"))
      assertEquals(pin.pin.headRef, "a/m1")
      assertEquals(finalState._1.byProvider, Map("a" -> Set("second")))
      assertEquals(finalState._2, Nil))
  }

  test("duplicate actor cannot queue or occupy twice") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidate = List(ProviderConcurrency.RuleCandidate("a", "m1", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidate, 10.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("first", "g1", "r", candidate, 10.seconds, ready.complete(()).void).start
      _ <- ready.get
      duplicate <- ledger.acquireRule("first", "g2", "r", candidate, 10.seconds).attempt
      state <- ledger.ruleSnapshot
      _ <- first.cancel
    yield
      assert(
        duplicate.swap.toOption.exists(e =>
          e.isInstanceOf[IllegalStateException] && e.getMessage.contains("superseded-by-active-generation")
        )
      )
      assertEquals(state._1.byProvider, Map("a" -> Set("owner")))
      assertEquals(state._2, List("first")))
  }

  test("handoff at deadline never duplicates or leaks the slot") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidate = List(ProviderConcurrency.RuleCandidate("a", "m1", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidate, 10.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("first", "g1", "r", candidate, 1.second, ready.complete(()).void).attempt.start
      _ <- ready.get
      secondReady <- cats.effect.Deferred[IO, Unit]
      second <- ledger.acquireRule("second", "g2", "r", candidate, 10.seconds, secondReady.complete(()).void).start
      _ <- secondReady.get
      release <- (IO.sleep(1.second) *> ledger.release(owner.token)).start
      result <- first.joinWithNever
      _ <- release.joinWithNever
      middle <- ledger.ruleSnapshot
      _ <- result match
        case Right(pin) => IO(assertEquals(pin.pin.headRef, "a/m1")) *> ledger.release(pin.token)
        case Left(error) => IO(assert(error.isInstanceOf[java.util.concurrent.TimeoutException]))
      secondPin <- second.joinWithNever
      finalState <- ledger.ruleSnapshot
    yield
      assert(middle._1.byProvider.getOrElse("a", Set.empty).size <= 1)
      assertEquals(secondPin.pin.headRef, "a/m1")
      assertEquals(finalState._1.byProvider, Map("a" -> Set("second")))
      assertEquals(finalState._2, Nil))
  }

  test("cancellation after enqueue before waiting clears the queued slot") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m1", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 10.seconds)
      entered <- cats.effect.Deferred[IO, Unit]
      proceed <- cats.effect.Deferred[IO, Unit]
      waiter <- ledger
        .acquireRule("waiter", "g1", "r", candidates, 10.seconds, entered.complete(()).void *> proceed.get)
        .start
      _ <- entered.get
      canceler <- waiter.cancel.start
      _ <- IO.sleep(1.millis) *> proceed.complete(()) *> canceler.joinWithNever
      outcome <- waiter.join
      snapshot <- ledger.ruleSnapshot
      _ <- IO(assertEquals(snapshot._2, Nil))
      _ <- ledger.release(owner.token)
      next <- ledger.acquireRule("next", "g2", "r", candidates, 10.seconds)
    yield
      assert(outcome.isInstanceOf[cats.effect.kernel.Outcome.Canceled[?, ?, ?]])
      assertEquals(snapshot._1.byProvider, Map("a" -> Set("owner")))
      assertEquals(snapshot._2, Nil)
      assertEquals(next.pin.headRef, "a/m1"))
  }

  test("same generation references survive one cancellation and release idempotently") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 10.seconds)
      ready1 <- cats.effect.Deferred[IO, Unit]
      ready2 <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("waiter", "g1", "r", candidates, 10.seconds, ready1.complete(()).void).start
      _ <- ready1.get
      second <- ledger.acquireRule("waiter", "g1", "r", candidates, 10.seconds, ready2.complete(()).void).start
      _ <- ready2.get *> first.cancel
      queued <- ledger.ruleSnapshot
      _ <- ledger.release(owner.token)
      acquired <- second.joinWithNever
      reentrant <- ledger.acquireRule("waiter", "g1", "r", candidates, 10.seconds)
      _ <- ledger.release(acquired.token) *> ledger.release(acquired.token)
      held <- ledger.ruleSnapshot
      _ <- ledger.release(reentrant.token) *> ledger.release(reentrant.token)
      done <- ledger.ruleSnapshot
    yield
      assertRuleInvariants(queued._1)
      assertRuleInvariants(held._1)
      assertRuleInvariants(done._1)
      assertEquals(queued._2, List("waiter"))
      assertEquals(queued._1.ruleReferences("waiter").references.size, 1)
      assertEquals(held._1.byProvider, Map("a" -> Set("waiter")))
      assertEquals(held._1.ruleReferences("waiter").references.size, 1)
      assertEquals(done._1.byProvider, Map.empty[String, Set[String]]))
  }

  test("two held references release once and hand off to the next waiter") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      first <- ledger.acquireRule("owner", "g", "r", candidates, 10.seconds)
      second <- ledger.acquireRule("owner", "g", "r", candidates, 10.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      next <- ledger.acquireRule("next", "g2", "r", candidates, 10.seconds, ready.complete(()).void).start
      _ <- ready.get *> ledger.release(first.token) *> ledger.release(first.token)
      held <- ledger.ruleSnapshot
      _ <- ledger.release(second.token) *> ledger.release(second.token)
      handed <- next.joinWithNever
      state <- ledger.ruleSnapshot
    yield
      assertEquals(held._1.byProvider, Map("a" -> Set("owner")))
      assertEquals(held._1.ruleReferences("owner").references.size, 1)
      assertEquals(handed.pin.headRef, "a/m")
      assertEquals(state._1.byProvider, Map("a" -> Set("next"))))
  }

  test("one reference timeout waits for ledger lock and preserves the other reference") {
    import cats.effect.Deferred
    for
      armed <- Ref.of[IO, Boolean](false)
      locked <- Deferred[IO, Unit]
      gate <- Deferred[IO, Unit]
      arrived <- Deferred[IO, Unit]
      entered <- Deferred[IO, Unit]
      finished <- Deferred[IO, Boolean]
      clock = armed
        .getAndSet(false)
        .flatMap(x => if x then locked.complete(()).void *> gate.get *> IO.monotonic else IO.monotonic)
      before = (op: String) => if op == "timeout" then arrived.complete(()).void else IO.unit
      after = (op: String) => if op == "timeout" then entered.complete(()).void else IO.unit
      control <- cats.effect.testkit.TestControl.execute(for
        ledger <- ProviderConcurrency.createWithClock(ProviderConcurrency.empty, clock, IO.sleep, before, after)
        candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
        owner <- ledger.acquireRule("owner", "g0", "r", candidates, 20.seconds)
        a <- Deferred[IO, Unit]
        b <- Deferred[IO, Unit]
        first <- ledger.acquireRule("waiter", "g1", "r", candidates, 1.second, a.complete(()).void).attempt.start
        _ <- a.get
        second <- ledger.acquireRule("waiter", "g1", "r", candidates, 10.seconds, b.complete(()).void).attempt.start
        _ <- b.get
        initial <- ledger.ruleSnapshot
        _ <- armed.set(true)
        holder <- ledger.acquireRule("holder", "g2", "r", candidates, 20.seconds).start
        _ <- locked.get
        expired <- first.joinWithNever
        remaining <- ledger.ruleSnapshot
        _ <- ledger.release(owner.token)
        acquired <- second.joinWithNever
        _ <- acquired.fold(_ => IO.unit, x => ledger.release(x.token)) *> holder.cancel
        finalState <- ledger.ruleSnapshot
        old = initial._1.ruleReferences("waiter").references
        now = remaining._1.ruleReferences("waiter").references
        _ <- finished.complete(
          expired.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]) && now == old.filter(
            _._2 == 10.seconds
          ) && remaining._2.contains(
            "waiter"
          ) && acquired.isRight && finalState._1.byProvider.isEmpty && finalState._1.ruleReferences.isEmpty && finalState._2.isEmpty
        )
      yield ())
      _ <- control.tick *> control.advanceAndTick(1.second)
      seen <- arrived.tryGet
      in <- entered.tryGet
      done <- finished.tryGet
      _ <- IO { assert(seen.nonEmpty); assertEquals(in, None); assertEquals(done, None) }
      _ <- gate.complete(()) *> control.tick *> control.advanceAndTick(2.seconds)
      inAfter <- entered.tryGet
      result <- finished.tryGet
    yield
      assert(inAfter.nonEmpty, "timeout did not enter ledger lock")
      assertEquals(result, Some(true), "one reference must expire without changing the other")
  }

  test("one shared waiter reference times out while the other remains queued") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 10.seconds)
      firstReady <- cats.effect.Deferred[IO, Unit]
      secondReady <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("waiter", "g1", "r", candidates, 1.second, firstReady.complete(()).void).attempt.start
      _ <- firstReady.get
      second <- ledger
        .acquireRule("waiter", "g1", "r", candidates, 10.seconds, secondReady.complete(()).void)
        .attempt
        .start
      _ <- secondReady.get
      expired <- first.joinWithNever
      state <- ledger.ruleSnapshot
      _ <- ledger.release(owner.token)
      acquired <- second.joinWithNever
    yield
      assert(expired.swap.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]))
      assertEquals(state._2, List("waiter"))
      assertEquals(state._1.ruleReferences("waiter").references.size, 1)
      assertEquals(acquired.map(_.pin.headRef), Right("a/m")))
  }

  test("reconcile cannot reclaim a handed-off pin before spawn registers") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 10.seconds)
      ready <- cats.effect.Deferred[IO, Unit]
      gate <- cats.effect.Deferred[IO, Unit]
      spawning <- ledger
        .acquireRule("spawning", "g1", "r", candidates, 10.seconds, ready.complete(()).void *> gate.get)
        .start
      _ <- ready.get *> ledger.release(owner.token)
      handed <- ledger.ruleSnapshot
      _ <- ledger.reconcile(Set.empty)
      reconciled <- ledger.ruleSnapshot
      _ <- gate.complete(())
      acquired <- spawning.joinWithNever
    yield
      assertRuleInvariants(handed._1)
      assertRuleInvariants(reconciled._1)
      assertEquals(handed._1.byProvider, Map("a" -> Set("spawning")))
      assertEquals(reconciled._1.byProvider, Map("a" -> Set("spawning")))
      assertEquals(acquired.pin.headRef, "a/m"))
  }

  test("in-flight pin survives reconcile and registers before handoff") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      first <- ledger.acquireRule("session", "g1", "r", candidates, 10.seconds)
      initial <- ledger.ruleSnapshot
      ready <- cats.effect.Deferred[IO, Unit]
      next <- ledger.acquireRule("next", "g2", "r", candidates, 10.seconds, ready.complete(()).void).start
      _ <- ready.get
      queued <- ledger.ruleSnapshot
      _ <- ledger.reconcile(Set.empty)
      afterReconcile <- ledger.ruleSnapshot
      invalid <- ledger.registerRule(first.token.copy(referenceId = java.util.UUID.randomUUID()), "actor-name").attempt
      _ <- ledger.registerRule(first.token, "actor-name")
      registered <- ledger.ruleSnapshot
      _ <- ledger.reconcile(Set("actor-name"))
      live <- ledger.ruleSnapshot
      _ <- ledger.release(first.token)
      acquired <- next.joinWithNever
      finalState <- ledger.ruleSnapshot
    yield
      List(initial, queued, afterReconcile, registered, live, finalState).foreach(s => assertRuleInvariants(s._1))
      assert(invalid.isLeft)
      assertEquals(afterReconcile._1.byProvider, Map("a" -> Set("session")))
      assertEquals(afterReconcile._2, List("next"))
      assertEquals(registered._1.ruleReferences("session").registeredActor, Some("actor-name"))
      assertEquals(live._1.byProvider, Map("a" -> Set("session")))
      assertEquals(acquired.pin.headRef, "a/m")
      assertEquals(finalState._1.byProvider, Map("a" -> Set("next"))))
  }

  test("failed spawn releases in-flight pin and hands off") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      first <- ledger.acquireRule("spawning", "g1", "r", candidates, 10.seconds)
      initial <- ledger.ruleSnapshot
      ready <- cats.effect.Deferred[IO, Unit]
      next <- ledger.acquireRule("next", "g2", "r", candidates, 10.seconds, ready.complete(()).void).start
      _ <- ready.get
      queued <- ledger.ruleSnapshot
      failure <- (IO
        .raiseError[Unit](new RuntimeException("spawn rejected")))
        .guarantee(ledger.release(first.token))
        .attempt
      acquired <- next.joinWithNever
      finalState <- ledger.ruleSnapshot
    yield
      List(initial, queued, finalState).foreach(s => assertRuleInvariants(s._1))
      assert(failure.isLeft)
      assertEquals(finalState._1.byProvider, Map("a" -> Set("next")))
      assertEquals(acquired.pin.headRef, "a/m"))
  }

  test("reconcile drops dead owners but preserves queued requests and hands off") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("dead", "g0", "r", candidates, 10.seconds)
      _ <- ledger.registerRule(owner.token, "dead")
      ready <- cats.effect.Deferred[IO, Unit]
      next <- ledger.acquireRule("waiting", "g1", "r", candidates, 10.seconds, ready.complete(()).void).start
      _ <- ready.get *> ledger.reconcile(Set.empty)
      acquired <- next.joinWithNever
      state <- ledger.ruleSnapshot
      _ <- ledger.release(owner.token)
      unchanged <- ledger.ruleSnapshot
    yield
      assertEquals(acquired.pin.headRef, "a/m")
      assertEquals(state._1.byProvider, Map("a" -> Set("waiting")))
      assertEquals(state._1.ruleOwners, Map("waiting" -> "g1"))
      assertEquals(state._1.ruleReferences.keySet, Set("waiting"))
      assertEquals(state._1.ruleReferences("waiting").references.size, 1)
      assertEquals(state._2, Nil)
      assertEquals(unchanged._1.byProvider, state._1.byProvider))
  }

  test("both queued references cancel before handoff") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      owner <- ledger.acquireRule("owner", "g0", "r", candidates, 10.seconds)
      r1 <- cats.effect.Deferred[IO, Unit]
      r2 <- cats.effect.Deferred[IO, Unit]
      r3 <- cats.effect.Deferred[IO, Unit]
      first <- ledger.acquireRule("waiter", "g1", "r", candidates, 10.seconds, r1.complete(()).void).start
      _ <- r1.get
      second <- ledger.acquireRule("waiter", "g1", "r", candidates, 10.seconds, r2.complete(()).void).start
      _ <- r2.get
      next <- ledger.acquireRule("next", "g2", "r", candidates, 10.seconds, r3.complete(()).void).start
      _ <- r3.get *> first.cancel *> second.cancel *> ledger.release(owner.token)
      acquired <- next.joinWithNever
      state <- ledger.ruleSnapshot
    yield
      assertEquals(acquired.pin.headRef, "a/m")
      assertEquals(state._1.byProvider, Map("a" -> Set("next")))
      assertEquals(state._2, Nil))
  }

  test("new generation is rejected while occupied then admitted after release") {
    cats.effect.testkit.TestControl.executeEmbed(for
      ledger <- ProviderConcurrency.create()
      candidates = List(ProviderConcurrency.RuleCandidate("a", "m", Some(1)))
      old <- ledger.acquireRule("actor", "old", "r", candidates, 10.seconds)
      rejected <- ledger.acquireRule("actor", "new", "r", candidates, 10.seconds).attempt
      _ <- ledger.release(old.token)
      fresh <- ledger.acquireRule("actor", "new", "r", candidates, 10.seconds)
    yield
      assert(rejected.swap.toOption.exists(_.getMessage.contains("superseded-by-active-generation")))
      assertEquals(fresh.pin.headRef, "a/m"))
  }

  private val NullBackend = null.asInstanceOf[StreamBackend[IO, Fs2Streams[IO]]]

  private def provider(models: String*): ProviderConfig =
    ProviderConfig(
      baseUrl = "http://127.0.0.1:1/",
      apiKey = "fake-key-not-a-secret",
      protocol = LlmProtocol.OpenAI,
      models = models.toList.map(m => ModelConfig(m, contextWindow = 1000))
    )

  private def withCap(p: ProviderConfig, cap: Option[Int]): ProviderConfig = p.copy(maxConcurrentActors = cap)

  /** T1/T2 主配置：a cap=10；b/c 在 providers 里但链未引用（fallback 废除 ⇒ 不回补）。 */
  private val capCfg: NebflowServiceConfig =
    NebflowServiceConfig(
      llm = ServiceLlmConfig(
        providers = Map(
          "a" -> withCap(provider("m1"), Some(10)),
          "b" -> provider("m1"),
          "c" -> provider("m2")
        ),
        fallback = Some(AgentModelConfig(Some("a/m1"), Nil))
      )
    )

  private val agentChain: Option[AgentModelConfig] = Some(AgentModelConfig(Some("a/m1"), Nil))

  /** T1b 的 z-配置链源（cfg0/cfgNeg 里没有 provider a——链必须与配置同源，镜像真实 spawn 路径）。 */
  private val zChain: Option[AgentModelConfig] = Some(AgentModelConfig(Some("z/m1"), Nil))

  private def mkRegistry(c: NebflowServiceConfig): IO[ProviderRegistry] =
    Ref.of[IO, NebflowServiceConfig](c).map(ref => new ProviderRegistry(ref, NullBackend))

  /** 链源单点：与请求路径 / 壳方法（assignFallbackChain）同一个解析函数（契约 §3b）。 */
  private def orderedChainOf(
    reg: ProviderRegistry,
    ch: Option[AgentModelConfig] = agentChain
  ): IO[List[(String, String)]] =
    reg.getCandidatesForAgentUnfiltered(ch).map(cs => cs.map(c => c.providerId -> c.model))

  private def countsRef: IO[ProviderConcurrency] =
    ProviderConcurrency.create()

  /** 有界轮询（条件成立即返回；超时显式失败——无固定 sleep 竞态）。 */
  private def waitUntil(desc: String, timeoutMs: Long = 30000L, stepMs: Long = 100L)(
    cond: IO[Boolean]
  ): IO[Unit] =
    IO.monotonic.flatMap { t0 =>
      def loop(deadline: Long): IO[Unit] =
        cond.flatMap {
          case true => IO.unit
          case false =>
            IO.monotonic.flatMap { now =>
              if now.toMillis >= deadline then IO.raiseError(new RuntimeException(s"[timeout] $desc"))
              else IO.sleep(stepMs.millis) *> loop(deadline)
            }
        }
      loop(t0.toMillis + timeoutMs)
    }

  /** 缝 4：真 ActorSystem + 显式装配 release 钩子（镜像 GatewayMain 的赋值点）。 */
  private def wiredSystem(counts: ProviderConcurrency, label: String): IO[LocalActorSystem] =
    IO {
      val s = ActorSystem(label).asInstanceOf[LocalActorSystem]
      s.providerSlotRelease = (name: String) => counts.release(name)
      s
    }

  /** 请求捕获 LLM（先例 ToolResultTtlSpec:278-284）：记录每个 LlmRequest 后立即回一段文本。 */
  private class CaptureLlm(requests: Ref[IO, List[LlmRequest]]) extends LlmHandle[IO]:
    def send(req: LlmRequest): IO[LlmResponse] = IO.raiseError(new RuntimeException("send not expected"))

    def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None): Stream[IO, StreamChunk] =
      Stream.eval(requests.update(_ :+ req)).drain ++
        Stream(StreamChunk.TextDelta("ok"), StreamChunk.Done(None, None))

  test("legacy assign matches baseline in empty full available and reassign scenarios") {
    // Baseline oracle: feat/base ProviderConcurrency.assign, projected onto the
    // legacy result and ledger fields; rule-only fields must remain empty.
    def baseline(
      initial: ProviderConcurrency.Counts,
      actor: String,
      chain: List[(String, String)]
    ): (Option[PinnedChain], ProviderConcurrency.Counts) =
      initial.byProvider.collectFirst { case (pid, ids) if ids.contains(actor) => pid } match
        case Some(pid) =>
          val idx = chain.indexWhere(_._1 == pid)
          (
            Option.when(idx >= 0)(
              ProviderConcurrency.pinAt(chain, idx).copy(preExcluded = initial.pinExclusions.getOrElse(actor, Nil))
            ),
            initial
          )
        case None =>
          val scan = chain.zipWithIndex.map { case ((pid, _), idx) =>
            (
              pid,
              idx,
              capCfg.llm.providers.get(pid).flatMap(ProviderConcurrency.capOf),
              initial.byProvider.getOrElse(pid, Set.empty).size
            )
          }
          val (before, rest) = scan.span(x => !x._3.forall(x._4 < _))
          rest.headOption match
            case None => (None, initial.copy(pinExclusions = initial.pinExclusions - actor))
            case Some((pid, idx, _, _)) =>
              val excluded = before.collect { case (p, i, Some(cap), used) =>
                s"$p/${chain(i)._2}" -> CandidateSkipCause.ProviderFull(used, cap)
              }
              val pin = ProviderConcurrency.pinAt(chain, idx).copy(preExcluded = excluded)
              (
                Some(pin),
                initial.copy(
                  byProvider = initial.byProvider.updated(pid, initial.byProvider.getOrElse(pid, Set.empty) + actor),
                  pinExclusions = initial.pinExclusions.updated(actor, excluded)
                )
              )
    val full = ProviderConcurrency.empty.copy(byProvider = Map("a" -> (1 to 10).map(i => s"owner-$i").toSet))
    val occupied = ProviderConcurrency.empty.copy(byProvider = Map("a" -> Set("existing")))
    val chain = List("a" -> "m1")
    val cases = List(
      ("empty", ProviderConcurrency.empty, "new", Nil),
      ("full", full, "new", chain),
      ("available", ProviderConcurrency.empty, "new", chain),
      ("reassign", occupied, "existing", chain)
    )
    cases.traverse_ { case (label, initial, actor, candidates) =>
      for
        ledger <- ProviderConcurrency.create(initial)
        result <- ledger.assign(capCfg, actor, candidates)
        state <- ledger.get
        expected = baseline(initial, actor, candidates)
        _ <- IO { assertEquals(result, expected._1, label); assertEquals(state, expected._2, label) }
      yield ()
    }
  }

  // ── T1 ────────────────────────────────────────────────────────────────────

  test("T1(重写): cap=10 占满 ⇒ 第 11 个 actor assign = None（链上无第二档可落）；A 释放到 3 ⇒ 新 actor 回第一档；存活 actor 链首不变"):
    for
      reg <- mkRegistry(capCfg)
      chain <- orderedChainOf(reg)
      counts <- countsRef
      // 10 个 actor 依次占坑 ⇒ 全部钉在链首（唯一档）
      first10 <- (1 to 10).toList.traverse(i => counts.assign(capCfg, s"actor-$i", chain))
      p11 <- counts.assign(capCfg, "actor-11", chain)
      countsAtFull <- counts.get
      // 占用释放：a1..a7 退出 ⇒ a 只剩 {actor-8, actor-9, actor-10} = 3
      _ <- (1 to 7).toList.traverse_(i => counts.release(s"actor-$i"))
      // 已派发 actor 重复询问（幂等面）：链首必须原样（不重算 / 不迁移 / 不加计数）
      survivors <- (8 to 10).toList.traverse(i => counts.assign(capCfg, s"actor-$i", chain))
      countsMid <- counts.get
      // 上限恢复面：释放后新派发的 actor 回第一档
      p12 <- counts.assign(capCfg, "actor-12", chain)
      countsEnd <- counts.get
    yield
      // 链源先验：fallback 废除 ⇒ 链深恒 1 = preferred 单候选（b/c 未引用，不追加）
      assertEquals(chain, List(("a", "m1")), "orderedChain 先验：链深恒 1 = a/m1 单候选")
      first10.zipWithIndex.foreach { case (p, i) =>
        assertEquals(p.map(_.headRef), Some("a/m1"), s"actor-${i + 1} 必须钉在链首 a/m1")
        assertEquals(p.map(_.pinnedProviderId), Some("a"), s"actor-${i + 1} 的占坑 provider = a")
      }
      // 第 11 个：10/10 全满 ⇒ assign = None（原「链首落第二档 b/m1」随 fallback 废除退役——
      // 耗尽语义 = None，静默等待由上层承接，改前行为红镜像 = BR-1）
      assertEquals(p11, None, "第 11 个 actor：占满且链上无第二档 ⇒ None（不钉，零新失败模式）")
      assertEquals(
        countsAtFull.byProvider.get("a"),
        Some((1 to 10).map(i => s"actor-$i").toSet),
        "失败的 assign 不得加计数"
      )
      // 存活 actor 链首不变（幂等 re-assign 不加计数）
      survivors.zipWithIndex.foreach { case (p, i) =>
        assertEquals(p.map(_.headRef), Some("a/m1"), s"存活 actor-${i + 8} 重复 assign 链首必须仍是 a/m1")
      }
      assertEquals(countsMid.byProvider.get("a"), Some(Set("actor-8", "actor-9", "actor-10")), "a 恰 = 存活 3 个")
      // 上限恢复：新派发回链首
      assertEquals(p12.map(_.headRef), Some("a/m1"), "A 回到 3/10 后新派发的 actor-12 必须能用回链首")
      assertEquals(
        countsEnd.byProvider.get("a"),
        Some(Set("actor-8", "actor-9", "actor-10", "actor-12")),
        "a 最终占坑 = 存活 3 + actor-12"
      )

  test("T1b: cap ≤ 0 非法 ⇒ 当不限（不得静默当 0 全拒——否则链首永远落二档）"):
    val cfg0 = NebflowServiceConfig(
      llm = ServiceLlmConfig(
        providers = Map("z" -> withCap(provider("m1"), Some(0)), "b" -> provider("m1")),
        fallback = Some(AgentModelConfig(Some("z/m1"), List("b/m1")))
      )
    )
    val cfgNeg = cfg0.copy(
      llm = cfg0.llm.copy(providers = Map("z" -> withCap(provider("m1"), Some(-7)), "b" -> provider("m1")))
    )
    for
      reg0 <- mkRegistry(cfg0)
      chain0 <- orderedChainOf(reg0, zChain)
      counts0 <- countsRef
      ps0 <- (1 to 3).toList.traverse(i => counts0.assign(cfg0, s"zc-$i", chain0))
      c0 <- counts0.get
      regNeg <- mkRegistry(cfgNeg)
      chainNeg <- orderedChainOf(regNeg, zChain)
      countsNeg <- countsRef
      psNeg <- (1 to 3).toList.traverse(i => countsNeg.assign(cfgNeg, s"zn-$i", chainNeg))
      cNeg <- countsNeg.get
    yield
      ps0.foreach(p => assertEquals(p.map(_.headRef), Some("z/m1"), "cap=0 必须视为不限，链首照常落 z"))
      assertEquals(c0.byProvider.get("z"), Some(Set("zc-1", "zc-2", "zc-3")), "cap=0 ⇒ 3 个 actor 全部占上 z")
      psNeg.foreach(p => assertEquals(p.map(_.headRef), Some("z/m1"), "cap=-7 同法（非法 ⇒ 不限）"))
      assertEquals(cNeg.byProvider.get("z"), Some(Set("zn-1", "zn-2", "zn-3")), "cap=-7 ⇒ 同不限")

    end for

  test("T1c: 全部 provider 满载 ⇒ assign = None（不钉、回落既有全局行为）；释放后坑可复用"):
    val cfgFull = NebflowServiceConfig(
      llm = ServiceLlmConfig(
        providers = Map("a" -> withCap(provider("m1"), Some(2))),
        fallback = Some(AgentModelConfig(Some("a/m1"), List("b/m1"))) // b 不在 providers ⇒ 解析为空
      )
    )
    for
      reg <- mkRegistry(cfgFull)
      chain <- orderedChainOf(reg)
      counts <- countsRef
      p1 <- counts.assign(cfgFull, "x1", chain)
      p2 <- counts.assign(cfgFull, "x2", chain)
      p3 <- counts.assign(cfgFull, "x3", chain)
      countsAtFull <- counts.get
      _ <- counts.release("x1")
      p3retry <- counts.assign(cfgFull, "x3", chain)
    yield
      assertEquals(chain, List(("a", "m1")), "先验：b/m1 解析不出 ⇒ 链只剩 a/m1")
      assertEquals(p1.map(_.headRef), Some("a/m1"), "第 1 个占 a/m1")
      assertEquals(p2.map(_.headRef), Some("a/m1"), "第 2 个占满 a/m1")
      assertEquals(p3, None, "第 3 个：全满 ⇒ None（无可用 provider ⇒ 不钉，回落既有行为）")
      assertEquals(countsAtFull.byProvider.get("a"), Some(Set("x1", "x2")), "失败的 assign 不得加计数")
      assertEquals(p3retry.map(_.headRef), Some("a/m1"), "释放 x1 后 x3 必须能复用坑位")

    end for

  test("T1d: 空链 ⇒ assign = None（空链/全灭由既有全局链兜底，分配器不编造）"):
    for
      counts <- countsRef
      p <- counts.assign(capCfg, "solo", Nil)
      c <- counts.get
    yield
      assertEquals(p, None, "空 orderedChain ⇒ None")
      assertEquals(c.byProvider, Map.empty[String, Set[String]], "None 分配不得产生计数")

  // ── T2 ────────────────────────────────────────────────────────────────────

  test("T2: 同一 actor 连续 5 turn —— 每请求 agentModel 逐字 = 派发时刻快照，命中 provider 序列全同；正常完成不释放；stop 才释放"):
    val tmp = os.temp.dir()
    var system: ActorSystem = null
    try
      val program =
        for
          configRef <- Ref.of[IO, NebflowServiceConfig](capCfg)
          reg = new ProviderRegistry(configRef, NullBackend)
          chain <- orderedChainOf(reg)
          counts <- countsRef
          sys0 = ActorSystem("pconc-t2")
          sys = sys0.asInstanceOf[LocalActorSystem]
          _ = system = sys0
          _ = sys.providerSlotRelease = (name: String) => counts.release(name)
          dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
          rateLimiter <- RateLimiter.create()
          tracker <- nebflow.core.FileChangeTracker.create(os.pwd.toString)
          fileLocks <- nebflow.core.tools.FileLockManager.create
          thinkingRef <- IO.ref(nebflow.shared.ThinkingConfig())
          modelOverrides <- IO.ref(Map.empty[String, nebflow.llm.ModelCandidate])
          voiceMuted <- IO.ref(false)
          sessionStore = SessionStore(tmp / "sessions", tmp / "tasks-ui")
          sessionMeta <- sessionStore.createSession("pconc-t2")
          sid = sessionMeta.id
          requests <- IO.ref(List.empty[LlmRequest])
          resources = SharedResources(
            llm = null,
            dispatcher = dispatcher,
            sessionStore = sessionStore,
            projectRoot = os.pwd,
            thinkingConfigRef = thinkingRef,
            rateLimiter = rateLimiter,
            fileChangeTracker = tracker,
            contextWindow = 100_000,
            agentLibrary = new AgentLibrary(tmp / "agents"),
            taskStore = nebflow.core.task.FileTaskStore,
            historyArchiver = nebflow.core.compact.HistoryArchiver.fileSystem(tmp / "archives"),
            fileLockManager = fileLocks,
            sessionModelOverrides = modelOverrides,
            providerRegistry = null,
            healthMonitor = nebflow.llm.ProviderHealthMonitor(null),
            actorSystem = sys0,
            subAgentTaskStore = new SubAgentTaskStore(tmp / "subagent-tasks"),
            voiceMutedRef = voiceMuted
          )
          // 派发时刻分配（缝 1：与生产 spawnAgentActor 将来调用的同一纯函数机）
          pin <- counts.assign(capCfg, sid, chain)
          expectedModel = pin.map(p => AgentModelConfig(preferred = Some(p.headRef), fallbacks = p.orderedRefs))
          resourcesWithLlm = resources.copy(llm = new CaptureLlm(requests))
          // startup def 的 model 与快照不同（z/zzz 是不存在的 ref）⇒ pin 一旦被忽略或
          // 每 turn 重导出，捕获到的 agentModel 就不可能逐字等于快照
          agentDef = AgentDef(
            name = "pconc-pin-agent",
            description = "provider-concurrency T2 fixture",
            tools = Nil,
            systemPrompt = "answer briefly",
            model = Some(AgentModelConfig(Some("z/zzz"), Nil))
          )
          behavior = AgentActor(
            agentDef = agentDef,
            resources = resourcesWithLlm,
            wsSend = _ => IO.unit,
            depth = 0,
            sessionId = Some(sid),
            sessionName = Some("pconc-t2"),
            providerChainPin = pin
          )
          ref <- sys0.spawn(behavior, sid)
          _ <- resourcesWithLlm.agentRegistry.update(_ + (sid -> AgentRecord(sid, ref, AgentKind.Root, sid, None)))
          // 连续 5 个 turn，逐个等请求数推进（有界轮询，无 sleep 竞态）
          _ <- (1 to 5).toList.traverse { k =>
            (ref ! AgentCommand.UserInput(s"turn $k", None, Some(s"cmid-$k"))) *>
              waitUntil(s"turn $k 的请求未在期限内到达", 60000L)(requests.get.map(_.size >= k))
          }
          reqs <- requests.get
          midCounts <- counts.get
          // 命中 provider 序列：经同一条公共缝解析每个捕获请求的链首
          seq <- reqs.traverse(r =>
            reg.getCandidatesForAgentUnfiltered(r.agentModel).map(cs => cs.headOption.map(_.providerId))
          )
          _ <- sys0.stop(ref)
          _ <- waitUntil("stop 后占坑未释放", 30000L)(counts.get.map(_.byProvider.isEmpty))
          endCounts <- counts.get
        yield
          assert(pin.isDefined, "派发时刻必须拿到钉定快照（a 空闲 ⇒ 链首 a/m1）")
          assertEquals(pin.map(_.headRef), Some("a/m1"), "a 空闲时快照链首 = a/m1")
          assert(reqs.size >= 5, s"至少 5 次 LLM 请求，实际 ${reqs.size}")
          reqs.zipWithIndex.foreach { case (r, i) =>
            assertEquals(
              r.agentModel,
              expectedModel,
              s"第 ${i + 1} 个请求的 agentModel 必须逐字 = 派发时刻快照（preferred=${pin.map(_.headRef)}, " +
                s"fallbacks=${pin.map(_.orderedRefs)}）；startup def 的 z/zzz 不得漏出 ⇒ pin 被忽略/每 turn 重导出都在此变红"
            )
          }
          assertEquals(seq.distinct, List(Some("a")), s"实际命中 provider 序列必须全同 = a，实际 = $seq")
          assertEquals(
            midCounts.byProvider.get("a"),
            Some(Set(sid)),
            "5 个 turn 正常完成（Idle）后占坑必须原样保留：并发按 actor 计、不按 turn（契约 §3f）"
          )
          assertEquals(
            endCounts.byProvider,
            Map.empty[String, Set[String]],
            "actor stop 后必须经 providerSlotRelease 钩子释放占坑（loop.guarantee 唯一收尸点）"
          )
      program.unsafeRunSync()
    finally
      if system != null then system.stopAll.attempt.void.unsafeRunSync()
      os.remove.all(tmp)
    end try

  // ── T3 ────────────────────────────────────────────────────────────────────

  test("T3a: 终态·外部停止（system.stop ⇒ loop.guarantee）⇒ 占坑释放、计数归零"):
    for
      reg <- mkRegistry(capCfg)
      chain <- orderedChainOf(reg)
      counts <- countsRef
      sys <- wiredSystem(counts, "pconc-t3a")
      ready <- cats.effect.Deferred[IO, Unit]
      ref <- sys.spawn(
        Behaviors.receiveMessage[String](_ => ready.complete(()).void.as(Behaviors.ignore[String])),
        "t3-stop-actor"
      )
      pin <- counts.assign(capCfg, "t3-stop-actor", chain)
      before <- counts.get
      _ <- ref ! "ready"
      _ <- ready.get.timeout(10.seconds)
      _ <- sys.stop(ref)
      _ <- waitUntil("T3a stop 后占坑未释放")(counts.get.map(_.byProvider.isEmpty))
      after <- counts.get
    yield
      assertEquals(pin.map(_.headRef), Some("a/m1"), "前置：链首钉在 a/m1")
      assertEquals(before.byProvider.get("a"), Some(Set("t3-stop-actor")), "停止前必须占坑")
      assertEquals(after.byProvider, Map.empty[String, Set[String]], "system.stop 必须经钩子释放占坑（loop.guarantee 收尸）")

  test("T3b: 终态·异常退出（receive 抛错且 onError 逃逸 ⇒ fiber 崩溃）⇒ 占坑释放"):
    for
      reg <- mkRegistry(capCfg)
      chain <- orderedChainOf(reg)
      counts <- countsRef
      sys <- wiredSystem(counts, "pconc-t3b")
      crashing: Behavior[String] = new Behavior[String]:
        def receive(ctx: ActorContext[String], msg: String): IO[Behavior[String]] =
          IO.raiseError(new RuntimeException(s"boom: $msg"))
        override def onError(ctx: ActorContext[String], err: Throwable): IO[Behavior[String]] =
          IO.raiseError(err) // 默认 onError 是 resume；逃逸 ⇒ fiber 异常退出 ⇒ guarantee 收尸
      ref <- sys.spawn(crashing, "t3-crash-actor")
      _ <- counts.assign(capCfg, "t3-crash-actor", chain)
      _ <- ref ! "boom"
      _ <- waitUntil("T3b 崩溃后 actor 未退出")(sys.isAlive(ActorPath(sys.localDevice, "t3-crash-actor")).map(!_))
      _ <- waitUntil("T3b 崩溃后占坑未释放")(counts.get.map(_.byProvider.isEmpty))
      after <- counts.get
    yield assertEquals(after.byProvider, Map.empty[String, Set[String]], "崩溃路径必须释放占坑（异常退出 ≠ 漏收尸）")

  test("T3c: 终态·自行停止（behavior 回 Behaviors.stopped ⇒ loop 正常退出）⇒ 占坑释放"):
    for
      reg <- mkRegistry(capCfg)
      chain <- orderedChainOf(reg)
      counts <- countsRef
      sys <- wiredSystem(counts, "pconc-t3c")
      stopping: Behavior[String] =
        Behaviors.receiveMessage[String](msg =>
          if msg == "stop" then IO.pure(Behaviors.stopped) else IO.pure(Behaviors.ignore[String])
        )
      ref <- sys.spawn(stopping, "t3-selfstop-actor")
      _ <- counts.assign(capCfg, "t3-selfstop-actor", chain)
      _ <- ref ! "stop"
      _ <- waitUntil("T3c 自停后 actor 未退出")(sys.isAlive(ActorPath(sys.localDevice, "t3-selfstop-actor")).map(!_))
      _ <- waitUntil("T3c 自停后占坑未释放")(counts.get.map(_.byProvider.isEmpty))
      after <- counts.get
    yield assertEquals(after.byProvider, Map.empty[String, Set[String]], "AgentCommand.Stop 同型的自停路径必须释放占坑")

  test("T3d: 终态·TTL 到期 ⇒ 占坑释放"):
    for
      reg <- mkRegistry(capCfg)
      chain <- orderedChainOf(reg)
      counts <- countsRef
      sys <- wiredSystem(counts, "pconc-t3d")
      ref <- sys.spawn(Behaviors.ignore[String], "t3-ttl-actor", ttl = Some(300.millis))
      _ <- counts.assign(capCfg, "t3-ttl-actor", chain)
      _ <- waitUntil("T3d TTL 后 actor 未退出")(sys.isAlive(ActorPath(sys.localDevice, "t3-ttl-actor")).map(!_))
      _ <- waitUntil("T3d TTL 后占坑未释放")(counts.get.map(_.byProvider.isEmpty))
      after <- counts.get
    yield assertEquals(after.byProvider, Map.empty[String, Set[String]], "TTL 路径必须释放占坑")

  test("T3e: 终态·stopAll ⇒ 全部占坑释放"):
    for
      reg <- mkRegistry(capCfg)
      chain <- orderedChainOf(reg)
      counts <- countsRef
      sys <- wiredSystem(counts, "pconc-t3e")
      names = List("t3-all-x", "t3-all-y")
      ready <- names.traverse(_ => cats.effect.Deferred[IO, Unit])
      refs <- names.zip(ready).traverse { case (n, signal) =>
        sys.spawn(Behaviors.receiveMessage[String](_ => signal.complete(()).void.as(Behaviors.ignore[String])), n)
      }
      _ <- names.traverse(n => counts.assign(capCfg, n, chain))
      before <- counts.get
      _ <- refs.traverse_(_ ! "ready")
      _ <- ready.traverse_(_.get.timeout(10.seconds))
      _ <- sys.stopAll
      _ <- waitUntil("T3e stopAll 后占坑未释放")(counts.get.map(_.byProvider.isEmpty))
      after <- counts.get
    yield
      assertEquals(before.byProvider.get("a"), Some(Set("t3-all-x", "t3-all-y")), "stopAll 前两个 actor 各占一坑")
      assertEquals(after.byProvider, Map.empty[String, Set[String]], "stopAll ⇒ 每个 fiber 各自走 guarantee ⇒ 全释放")

  test("T3f: 跑 N 轮释放后计数回 0；重复 release / 未占坑 id release 幂等（无负数、无双减）"):
    for
      reg <- mkRegistry(capCfg)
      chain <- orderedChainOf(reg)
      counts <- countsRef
      _ <- (1 to 5).toList.traverse { r =>
        counts
          .assign(capCfg, s"round-$r", chain)
          .flatMap(p =>
            counts.release(s"round-$r") *> IO {
              assert(p.isDefined, s"第 $r 轮 assign 必须成功")
            }
          )
      }
      mid <- counts.get
      _ <- counts.release("round-1") // 已释放 ⇒ no-op
      _ <- counts.release("round-1") // 再重复 ⇒ 仍 no-op
      _ <- counts.release("ghost-never-assigned") // 从未占坑 ⇒ no-op
      end <- counts.get
    yield
      assertEquals(mid.byProvider, Map.empty[String, Set[String]], "每轮 assign→release 后计数必须回 0")
      assertEquals(end.byProvider, Map.empty[String, Set[String]], "重复 release 必须 no-op：计数不为负、不双减")

  // ── T4 ────────────────────────────────────────────────────────────────────

  test("T4: 重启自愈 —— reconcile 以存活 actor 集重建计数（原表 ∩ 活集），新 actor 能用回第一档（无永久占坑）"):
    for
      reg <- mkRegistry(capCfg)
      chain <- orderedChainOf(reg)
      // 直造重启残留：上一进程留下 a 满 10 + b 2 个占坑
      counts <- ProviderConcurrency.create(
        ProviderConcurrency.Counts(
          Map(
            "a" -> (1 to 10).map(i => s"actor-$i").toSet,
            "b" -> Set("actor-11", "actor-13")
          )
        )
      )
      // 重启后只有这些 actor 还活着
      _ <- counts.reconcile(Set("actor-1", "actor-2", "actor-11"))
      after <- counts.get
      pNew <- counts.assign(capCfg, "actor-new", chain)
    yield
      assertEquals(
        after.byProvider,
        Map("a" -> Set("actor-1", "actor-2"), "b" -> Set("actor-11")),
        "reconcile 必须把计数表剪到 原表 ∩ 活集（死 actor 的坑不得跨重启存活）"
      )
      assertEquals(pNew.map(_.headRef), Some("a/m1"), "剪残后（a=2/10）新派发必须能用回第一档 —— 无永久占坑")

  test("T4b: 活集为空（全新进程 boot）⇒ reconcile 清空整表"):
    for
      counts <- ProviderConcurrency.create(ProviderConcurrency.Counts(Map("a" -> Set("a1", "a2"), "b" -> Set("b1"))))
      _ <- counts.reconcile(Set.empty[String])
      after <- counts.get
    yield assertEquals(after.byProvider, Map.empty[String, Set[String]], "boot 空表起点：活集为空 ⇒ 表清空")

  test("T4c: snapshot 可观测面 —— assignable/inUse/cap/full/totalActors 形状（契约 §3h；cap 不限 = 显式 null）"):
    for
      counts <- ProviderConcurrency.create(
        ProviderConcurrency.Counts(
          Map(
            "a" -> (1 to 10).map(i => s"actor-$i").toSet,
            "b" -> Set("actor-11")
          )
        )
      )
      json <- counts.snapshot(capCfg)
    yield
      val a = entryOf(json, "a")
      val b = entryOf(json, "b")
      assert(a.isDefined, "assignable 必须列出 provider a")
      assert(b.isDefined, "assignable 必须列出 provider b")
      assertEquals(numAt(a, "inUse"), Some(10L), "a.inUse = 10")
      assertEquals(capAt(a), Some(Some(10L)), "a.cap 必须显式存在 = 10")
      assertEquals(boolAt(a, "full"), Some(true), "a 10/10 ⇒ full = true")
      assertEquals(numAt(b, "inUse"), Some(1L), "b.inUse = 1")
      assertEquals(capAt(b), Some(None), "cap 不限必须编码为显式 null（键存在、值 null，不得缺键）")
      assertEquals(boolAt(b, "full"), Some(false), "cap null ⇒ full 恒 false")
      assertEquals(
        json.hcursor.downField("totalActors").as[Long].toOption,
        Some(11L),
        "totalActors = 占坑 actor 数（跨 provider 去重）"
      )

  // ── snapshot JSON 读数助手（§3h 形状） ────────────────────────────────────

  private def entryOf(json: Json, pid: String): Option[Json] =
    json.hcursor.downField("assignable").as[List[Json]].toOption.getOrElse(Nil).find { e =>
      e.hcursor.downField("providerId").as[String].toOption.contains(pid)
    }

  private def numAt(e: Option[Json], f: String): Option[Long] =
    e.flatMap(_.hcursor.downField(f).as[Long].toOption)

  private def capAt(e: Option[Json]): Option[Option[Long]] =
    e.flatMap(_.hcursor.downField("cap").as[Option[Long]].toOption)

  private def boolAt(e: Option[Json], f: String): Option[Boolean] =
    e.flatMap(_.hcursor.downField(f).as[Boolean].toOption)

  // ── 派发钉链剔除账本（缺陷批 2026-11-06，provider-concurrency 批移交）─────────
  // **fallback 废除批申报（2026-11-06）**：PE1 / PE2 / PE3 整条删除——剔除账
  // （preExcluded / pinExclusions）只在「链深 > 1 且链首被剔」时产生，链深恒 1 后
  // 结构性不可达（满 ⇒ None 无账、闲 ⇒ 钉无剔）；引擎侧账本机制保留但为死面，
  // 本批不扩大删除面。原三条断言逐字内容见 git 历史。PE4 按单候选耗尽语义重写。

  test("PE4(重写): 单候选满 ⇒ assign = None——链未引用的 provider 不得被暗中回补（无 fallback），无 pin 就无账"):
    val cfgFull = NebflowServiceConfig(
      llm = ServiceLlmConfig(
        providers = Map(
          "a" -> withCap(provider("m1"), Some(1)),
          "b" -> withCap(provider("m1"), Some(1))
        ),
        fallback = Some(AgentModelConfig(Some("a/m1"), Nil))
      )
    )
    for
      reg <- mkRegistry(cfgFull)
      chain <- orderedChainOf(reg, Some(AgentModelConfig(Some("a/m1"), Nil)))
      counts <- countsRef
      p1 <- counts.assign(cfgFull, "actor-1", chain)
      p2 <- counts.assign(cfgFull, "actor-2", chain)
      p3 <- counts.assign(cfgFull, "actor-3", chain)
      c <- counts.get
    yield
      assertEquals(chain, List(("a", "m1")), "先验：链深恒 1 = a/m1 单候选")
      assertEquals(p1.map(_.headRef), Some("a/m1"), "actor-1 钉链首 a/m1")
      assertEquals(p1.map(_.preExcluded), Some(Nil), "链首无剔除")
      assertEquals(p2, None, "a 满 ⇒ None——b 虽空闲但链未引用，fallback 废除后不得暗中回补")
      assertEquals(p3, None, "actor-3 同法（None 不做记忆化，重复询问按现读现判）")
      assertEquals(c.byProvider.get("a"), Some(Set("actor-1")), "a 占坑 = actor-1")
      assertEquals(c.byProvider.get("b"), None, "b 全程无占坑（未回补的直接证据）")
      assertEquals(c.pinExclusions.get("actor-2"), None, "不钉的 actor 不得留剔除账")
      assertEquals(c.pinExclusions.get("actor-3"), None, "同上")

    end for

end ProviderConcurrencyFallbackSpec
