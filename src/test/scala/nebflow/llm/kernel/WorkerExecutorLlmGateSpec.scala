package nebflow.llm.kernel

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.ExecutorRoleGate
import nebflow.llm.ProviderRegistry

import java.nio.file.Files

/**
 * worker-executor-only 批：内核漏斗（run/stream）在门关闭时**先于候选解析**拒绝。
 *
 * 注册器=null 存根：一旦门漏掉、执行触到注册器立即 NPE——测试以此反证「拒绝发生
 * 在任何供应商接触之前」。门未安装（spec 树零回归面）时放行到既有语义：
 * Explicit(空链) ⇒ stream 报内核自己的 no-candidate 错、run 走空链返回 None，
 * 两者都不触注册器（ModelDecision.resolveSource 的 Explicit 臂 = IO.pure(list)）。
 */
class WorkerExecutorLlmGateSpec extends CatsEffectSuite:

  private def tmpRoot(): os.Path = os.Path(Files.createTempDirectory("nb-exec-llm-gate-"))

  /** null 存根：门若漏拦，任何注册器接触 = NPE = 测试红（比假绿更响）。 */
  private val neverRegistry: ProviderRegistry = null.asInstanceOf[ProviderRegistry]

  override def afterEach(context: munit.AfterEach): Unit =
    ExecutorRoleGate.resetForSpec()

  private def call() = LlmKernel.KernelCall(
    site = KernelCallSites.HealthProbe,
    systemPrefix = LlmKernel.SystemPrefix.Absent(KernelCallSites.HealthProbeAbsence),
    messages = List(nebflow.shared.Message(nebflow.shared.MessageRole.User, Left("hi"))),
    source = LlmKernel.CandidateSource.Explicit(Nil),
    sessionId = Some("synthetic-gate-spec"),
    agentId = Some("synthetic-gate-spec"),
    gating = LlmKernel.Gating.Ungated,
    meterKind = LlmKernel.MeterKind.Probe,
    cacheBreakpoints = nebflow.llm.CacheBreakpoints.None_
  )

  private def interceptAttempt[A](io: IO[A]): IO[Option[Throwable]] =
    io.attempt.map {
      case Left(e) => Some(e)
      case Right(_) => None
    }

  test("closed gate: LlmKernel.run refuses BEFORE candidate resolution / registry touch"):
    ExecutorRoleGate.install(ExecutorRoleGate.Closed("follower", "pure executor", 1L), tmpRoot())
    for err <- interceptAttempt(LlmKernel.run(neverRegistry, call()))
    yield assert(
      err.exists(_.isInstanceOf[ExecutorRoleGate.ExecutorRoleDenied]),
      s"expected denial, got ${err.map(e => e.getClass.getName)}"
    )

  test("closed gate: LlmKernel.stream refuses BEFORE candidate resolution / registry touch"):
    ExecutorRoleGate.install(ExecutorRoleGate.Closed("device_mismatch", "fingerprint mismatch", 2L), tmpRoot())
    for err <- interceptAttempt(LlmKernel.stream(neverRegistry, call()))
    yield assert(
      err.exists(_.isInstanceOf[ExecutorRoleGate.ExecutorRoleDenied]),
      s"expected denial, got ${err.map(e => e.getClass.getName)}"
    )

  test("uninstalled gate (spec trees): kernel legs pass the gate into existing semantics"):
    for
      streamErr <- interceptAttempt(LlmKernel.stream(neverRegistry, call()))
      runOutcome <- LlmKernel.run(neverRegistry, call()).attempt
      _ <- IO {
        assert(
          streamErr.forall(!_.isInstanceOf[ExecutorRoleGate.ExecutorRoleDenied]),
          "gate must not deny when uninstalled"
        )
        streamErr.foreach(e =>
          assert(e.getMessage.contains("no candidate"), s"unexpected kernel error: ${e.getMessage}")
        )
        // runOutcome：Right(None)=空显式链的正常语义；Left 则可能意味着门误拦或内核错——
        // 由 isRight 断言统一排除（门拒绝必为 Left[ExecutorRoleDenied]）。
        assertEquals(
          runOutcome.isRight,
          true,
          "run on an empty explicit chain resolves to None without touching the registry"
        )
      }
    yield ()

  test("open gate (promoted standalone): kernel legs behave as uninstalled"):
    ExecutorRoleGate.install(ExecutorRoleGate.Open("standalone", 3L), tmpRoot())
    for runOutcome <- LlmKernel.run(neverRegistry, call()).attempt
    yield assertEquals(runOutcome.isRight, true, "open gate must not deny")

end WorkerExecutorLlmGateSpec
