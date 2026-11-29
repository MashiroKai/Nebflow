package nebflow.core.delegate

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.shared.PathUtil

/**
 * 陈旧「服务商不可用」告警修复批（#3343，2026-11-29）的**同轮护栏**单测（绿面）。
 *
 * 权威生命周期：恢复或终态只清「同一轮」的冻结，避免迟到/旧回合清掉新回合刚落的冻结。
 * 本 spec 直接钉住两条新判据的边界：
 *   - [[DelegateRegistry.clearFrozenSameRound]]：记录当前轮 ≠ 指定轮 ⇒ 零写；相等 / 旧盘面
 *     无轮 ⇒ 清；幂等非冻结 ⇒ Right。
 *   - [[DelegateFreeze.frozenMarkerStale]]：结算轮 / 早于当前轮起跑 ⇒ 陈旧；未结算且冻结
 *     不早于起跑 ⇒ 未陈旧；台账缺失 ⇒ 不判陈旧。
 */
class ClearFrozenSameRoundSpec extends FunSuite:

  private val tempRoot: os.Path = os.pwd / "target" / "test-clear-frozen-same-round"
  private val originalRoot = PathUtil.dataRoot

  override def beforeAll(): Unit =
    PathUtil.setDataRoot(tempRoot)
    nebflow.ForceRemove.removeAll(tempRoot)
    os.makeDir.all(tempRoot)

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)
    try nebflow.ForceRemove.removeAll(tempRoot)
    catch case _: Throwable => ()

  private def seed(id: String, roundId: Option[String]): Unit =
    DelegateRegistry.put(
      DelegateRegistry.Record(
        id = id,
        executor = "nebflow",
        cwd = tempRoot.toString,
        project = None,
        taskId = None,
        parentSessionId = "root",
        title = "t",
        createdAt = 1L,
        roundNo = roundId.map(_ => 2),
        roundId = roundId,
        frozenSince = Some(System.currentTimeMillis()),
        frozenReason = Some("delegate-frozen:llm-failure"),
        frozenDetail = Some("LLM stream inactive for 120s"),
        frozenTrigger = Some("error-freeze")
      )
    )

  test("an OLD round must not clear a NEW round's freeze (same-round guard refuses)") {
    seed("delegate-nebflow-round2", Some("R2"))
    assertEquals(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-round2", "R1"), Right(()))
    assert(DelegateRegistry.isFrozen("delegate-nebflow-round2"), "a newer round's freeze is preserved")
  }

  test("an UNMARKED old round (empty want) must not clear a NEW round's freeze on disk") {
    seed("delegate-nebflow-unmarked-old", Some("R2"))
    assertEquals(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-unmarked-old", ""), Right(()))
    assert(
      DelegateRegistry.isFrozen("delegate-nebflow-unmarked-old"),
      "an unmarked old round must not clear a freeze already owned by R2"
    )
  }

  test("the SAME round clears the four slots") {
    seed("delegate-nebflow-round2b", Some("R2"))
    assertEquals(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-round2b", "R2"), Right(()))
    val rec = DelegateRegistry.find("delegate-nebflow-round2b")
    assertEquals(rec.flatMap(_.frozenSince), None)
    assertEquals(rec.flatMap(_.frozenReason), None)
    assertEquals(rec.flatMap(_.frozenDetail), None)
    assertEquals(rec.flatMap(_.frozenTrigger), None)
  }

  test("legacy record without a round pointer is still cleared (compat)") {
    seed("delegate-nebflow-legacy", None)
    assertEquals(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-legacy", "R1"), Right(()))
    assertEquals(DelegateRegistry.isFrozen("delegate-nebflow-legacy"), false)
  }

  test("legacy record without roundId and unmarked caller (both empty) is still cleared (compat)") {
    seed("delegate-nebflow-legacy-unmarked", None)
    assertEquals(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-legacy-unmarked", ""), Right(()))
    assertEquals(DelegateRegistry.isFrozen("delegate-nebflow-legacy-unmarked"), false)
  }

  test("live actor or frozen task row prevents openNewRound during un-tagged recovery") {
    seed("delegate-nebflow-live-gate", Some("R1"))
    val rec = DelegateRegistry.find("delegate-nebflow-live-gate").get
    assertEquals(
      DelegateRoundLedger.decideMailRound(rec, Some("frozen"), actorRegistered = true, identityClosed = false),
      DelegateRoundLedger.MailRoundDecision.InjectCurrentRound
    )
    assertEquals(
      DelegateRoundLedger.decideMailRound(rec, Some("frozen"), actorRegistered = false, identityClosed = true),
      DelegateRoundLedger.MailRoundDecision.InjectCurrentRound
    )
  }

  test("idempotent: clearing an unfrozen / absent record is Right (zero write) or Left (no record)") {
    seed("delegate-nebflow-idem", Some("R1"))
    assertEquals(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-idem", "R1"), Right(()))
    assertEquals(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-idem", "R1"), Right(()))
    assert(DelegateRegistry.clearFrozenSameRound("delegate-nebflow-missing", "R1").isLeft)
  }

  test("frozenMarkerStale: settled round / pre-round freeze are stale; live freeze and no-ledger are not") {
    val frozen = DelegateRegistry.Record(
      id = "x",
      executor = "nebflow",
      cwd = ".",
      project = None,
      taskId = None,
      parentSessionId = "root",
      title = "t",
      createdAt = 1L,
      roundNo = Some(1),
      roundId = Some("R1"),
      frozenSince = Some(1_000L)
    )
    def row(settledAt: Option[Long], startedAt: Long) =
      DelegateRoundLedger.RoundRow(
        DelegateRoundLedger.KindRound,
        1,
        "R1",
        startedAt,
        DelegateRoundLedger.CauseSpawn,
        settledAt = settledAt
      )

    assert(DelegateFreeze.frozenMarkerStale(frozen, Some(row(Some(2_000L), 500L))), "settled round ⇒ stale")
    assert(DelegateFreeze.frozenMarkerStale(frozen, Some(row(None, 1_500L))), "freeze predates round start ⇒ stale")
    assert(!DelegateFreeze.frozenMarkerStale(frozen, Some(row(None, 500L))), "live freeze in current round ⇒ not stale")
    assert(!DelegateFreeze.frozenMarkerStale(frozen, None), "no ledger ⇒ conservative: not stale")
  }

end ClearFrozenSameRoundSpec
