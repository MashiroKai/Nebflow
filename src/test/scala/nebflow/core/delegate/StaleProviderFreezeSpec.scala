package nebflow.core.delegate

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.CatsEffectSuite
import nebflow.actor.ActorSystem
import nebflow.agent.{SharedResources, SpecResources}
import nebflow.shared.{LlmHandle, LlmRequest, LlmResponse, PathUtil, ProviderFailureGroups, StreamChunk}

import scala.concurrent.duration.*

/**
 * 陈旧「服务商不可用」告警修复批（#3343，2026-11-29）。
 *
 * 已证缺陷（审计 `手机断连与陈旧服务商告警排查__20261129_063600`）：错误冻结 → 自动退避
 * 恢复（只清内存）→ 正常 completed，落盘 `frozenSince/frozenReason/frozenDetail/
 * frozenTrigger` 四槽无人清除，而 `FreezeNotice.itemsOf` 只认 frozenSince、保留期 14 天，
 * 于是四条已 completed 的记录被当成「在冻」并渲染成「后台 N 个任务服务商不可用」。
 *
 * 本 spec 是**先红后绿**的红面：只依赖修复前已存在的公开面（onTerminalCleanup /
 * fullDigest / ProviderFailureGroups.snapshot），断言**期望的**终态行为，在未修复的
 * tip 上运行即红。绿面见修复提交（含 `DelegateRegistry.clearFrozenSameRound` 护栏用例）。
 */
class StaleProviderFreezeSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 120.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-stale-provider-freeze"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)
  nebflow.ForceRemove.removeAll(tempRoot)
  os.makeDir.all(tempRoot)

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  override def beforeEach(context: munit.BeforeEach): Unit =
    // 强制台账走文件读面（不依赖进程内索引缓存），让 currentRound 读到本用例刚写的行。
    sys.props("nebflow.delegate.index.enabled") = "0"
    nebflow.ForceRemove.removeAll(tempRoot / "delegates")
    nebflow.ForceRemove.removeAll(tempRoot / "chains")
    nebflow.ForceRemove.removeAll(tempRoot / "subagent-tasks")

  override def afterEach(context: munit.AfterEach): Unit =
    sys.props.remove("nebflow.delegate.index.enabled")

  private class SilentLlm extends LlmHandle[IO]:
    def send(req: LlmRequest): IO[LlmResponse] = IO.raiseError(new RuntimeException("send not expected"))

    def sendStream(
      req: LlmRequest,
      onAttempt: Option[nebflow.shared.FallbackAttempt => IO[Unit]] = None
    ): fs2.Stream[IO, StreamChunk] =
      fs2.Stream(StreamChunk.TextDelta("ok"), StreamChunk.Done(None, None))

  private def mkResources(system: ActorSystem): IO[SharedResources] =
    SpecResources.mkResources(system, tempRoot, new SilentLlm)

  private def seedFrozen(
    id: String,
    roundId: Option[String],
    roundNo: Option[Int],
    since: Option[Long]
  ): Unit =
    DelegateRegistry.put(
      DelegateRegistry.Record(
        id = id,
        executor = "nebflow",
        cwd = tempRoot.toString,
        project = None,
        taskId = None,
        parentSessionId = "nebula-root",
        title = "seeded frozen",
        createdAt = 1L,
        roundNo = roundNo,
        roundId = roundId,
        frozenSince = since,
        frozenReason = since.map(_ => "delegate-frozen:llm-failure"),
        frozenDetail = since.map(_ => "LLM stream inactive for 120s"),
        frozenTrigger = since.map(_ => "error-freeze")
      )
    )

  // ── A: 终态写面 —— completed 结算必须清同轮冻结四槽（写面）──────────────────

  test("A: completed terminal cleanup clears the same-round frozen four slots (no stale provider-unavailable alert)") {
    val system = ActorSystem(s"spf-a-${scala.util.Random.nextInt(100000)}")
    for
      res <- mkResources(system)
      _ = seedFrozen("delegate-nebflow-stale", Some("R1"), Some(1), Some(System.currentTimeMillis() - 60_000))
      before = DelegateRegistry.isFrozen("delegate-nebflow-stale")
      _ <- DelegateTerminal.onTerminalCleanup(res, "delegate-nebflow-stale", "nebula-root", "completed", "completed")
      afterFrozen = DelegateRegistry.isFrozen("delegate-nebflow-stale")
      afterRec = DelegateRegistry.find("delegate-nebflow-stale")
      _ <- IO(system.stopAll.handleErrorWith(_ => IO.unit))
    yield
      assert(before, "fixture: the seeded record starts frozen")
      assertEquals(afterFrozen, false, "a completed terminal must clear the frozen marker (write path)")
      assertEquals(afterRec.flatMap(_.frozenReason), None, "frozenReason slot must be cleared too")
  }

  // ── B1: 读面 —— 当前轮已结算的陈旧冻结标记不得进入聚合（兼容已有脏记录，不篡改历史）──

  test(
    "B1: aggregation drops a frozen marker whose current round is settled (existing dirty records, no history rewrite)"
  ) {
    val now = System.currentTimeMillis()
    seedFrozen("delegate-nebflow-dirty", Some("R1"), Some(1), Some(now - 120_000))
    DelegateRoundLedger.openRound("delegate-nebflow-dirty", 1, "R1", DelegateRoundLedger.CauseSpawn, None, None)
    DelegateRoundLedger.settleRound("delegate-nebflow-dirty", 1, "R1", "completed", Nil, None)
    val recs = DelegateRegistry.list()
    val historyMarker = recs.find(_.id == "delegate-nebflow-dirty").flatMap(_.frozenSince)
    val digest = FreezeNotice.fullDigest(recs, now)
    val present = digest.items.exists(_.delegateId == "delegate-nebflow-dirty")
    val groups = ProviderFailureGroups.snapshot(
      digest.items.filter(_.infra).map(i => ProviderFailureGroups.Task(i.delegateId, i.detail))
    )
    assert(historyMarker.isDefined, "history untouched: the record still carries frozenSince on disk")
    assertEquals(present, false, "a settled-round frozen marker must not appear in the freeze digest")
    assertEquals(
      groups.exists(_.taskIds.contains("delegate-nebflow-dirty")),
      false,
      "and it must not appear in the provider-unavailable card"
    )
  }

  // ── B2: 读面 —— 真正持续故障（当前轮未结算）仍显示 ─────────────────────────

  test("B2: a genuinely ongoing freeze (current round unsettled) still appears") {
    DelegateRoundLedger.openRound("delegate-nebflow-live", 1, "R1", DelegateRoundLedger.CauseSpawn, None, None)
    val now = System.currentTimeMillis()
    seedFrozen("delegate-nebflow-live", Some("R1"), Some(1), Some(now)) // freeze at/after round start ⇒ live
    val digest = FreezeNotice.fullDigest(DelegateRegistry.list(), now)
    assert(digest.items.exists(_.delegateId == "delegate-nebflow-live"), "a live freeze must stay visible")
  }

  // ── C: 呈现面 —— 120s 无输出且无归因时不宣称「已证服务商宕机」──────────────

  test("C: an unattributed stream-inactivity failure is NOT presented as a proven provider outage") {
    val g = ProviderFailureGroups.snapshot(List(ProviderFailureGroups.Task("t", "LLM stream inactive for 120s"))).head
    assertEquals(g.family, "unknown")
    assertEquals(g.provider, "unknown")
    // provider-unknown-live-regression 批（2026-11-29 作者令「传输中断按可证类别区分」）：
    // 「LLM stream inactive」是**我们自己的看门狗**写出的可证传输证据 ⇒ 呈现升级为
    // transport（传输中断·等待恢复）。判据本意不变——绝不宣称「已证服务商宕机」，
    // 且比 unattributed 更精确（正文词面机器可证）。
    assertEquals(
      g.presentation,
      "transport",
      "stream-inactivity is a provable transport fact, never a provider-outage claim"
    )
  }

  // ── D: 边界 —— 旧回合无标记而盘面已被 openNewRound 推进到新标记时，不得误清 ──

  test("D: unmarked old round cleanup must not clear a new round's freeze opened by openNewRound") {
    seedFrozen("delegate-nebflow-legacy-race", None, None, None)
    val legacyRec = DelegateRegistry.find("delegate-nebflow-legacy-race").get
    val opened = DelegateRoundLedger.openNewRound(legacyRec)
    assert(opened.isRight, s"openNewRound should succeed: $opened")
    val parked = DelegateRegistry.parkFrozen(
      "delegate-nebflow-legacy-race",
      "delegate-frozen:llm-failure",
      "provider 503",
      "error-freeze"
    )
    assert(parked.isRight, s"parkFrozen should succeed: $parked")
    // Old unmarked round's onTerminalCleanup calls clearFrozenSameRound with ""
    assertEquals(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-legacy-race", ""), Right(()))
    assert(DelegateRegistry.isFrozen("delegate-nebflow-legacy-race"), "new round freeze must survive")
    val digest = FreezeNotice.fullDigest(DelegateRegistry.list(), System.currentTimeMillis())
    assert(
      digest.items.exists(_.delegateId == "delegate-nebflow-legacy-race"),
      "real ongoing freeze in new round must remain visible in digest"
    )
  }

end StaleProviderFreezeSpec
