package nebflow.core.delegate

import munit.FunSuite

/**
 * DelegateStalenessSpec —— 「已失效（重启前会话）」判据单点验收（面板残行清理批
 * 2026-12-05 · 作者报障「有一条 delegate 一直卡在后台智能体面板，我即使清理了也不好使」）。
 *
 * 验收面（S = staleness）：
 *   S1 无终态事件 + 会话不在活会话注册表 ⇒ **已失效**（作者报障那一行的全部事实）。
 *   S2 活着的会话不受影响（在册 Processing ⇒ 不失效）——「在跑的行照旧显示运行中」。
 *   S3 有待办动作的行不失效：在飞 / 正在拉起 / **pending-recovery**（待人工恢复）。
 *   S4 有终态事实的行不失效：任务行 completed/failed/cancelled ∨ 交付报告槽在场。
 *   S5 store 行形态与记录形态同判据（两条投影面共用一个实现）。
 *
 * 反例（红）：旧实现没有本判据——同一份事实（status=frozen、会话不在册）被读面折成
 * `taskStatus=frozen` + `live.status=interrupted`，前端于是画出「已冻结」的僵尸行，
 * 且点 × 走「停止并删除」路径（等一个永远不存在的活会话）。
 */
class DelegateStalenessSpec extends FunSuite:

  test("S1: no terminal event + session absent from the live registry ⇒ stale") {
    assert(
      DelegateStaleness.of(liveRunning = false, terminal = false, actionable = false),
      "the reported row's facts (no complete/fail/cancel, session gone) must read stale"
    )
    assert(
      DelegateStaleness.ofRecord(
        liveRunning = false,
        ownTaskStatus = Some("frozen"), // 重启前那一刻的冻结相位：不是终态、不是待办
        reportStatus = None
      ),
      "a frozen task row without a live session is exactly the zombie the author reported"
    )
  }

  test("S2: a live session is never stale — running rows keep their reading") {
    assert(!DelegateStaleness.of(liveRunning = true, terminal = false, actionable = false))
    assert(!DelegateStaleness.ofRecord(liveRunning = true, ownTaskStatus = Some("running"), reportStatus = None))
    assert(!DelegateStaleness.ofRecord(liveRunning = true, ownTaskStatus = None, reportStatus = None))
  }

  test("S3: rows that still have an owner are never stale (running / restarting / pending-recovery)") {
    Seq("running", "restarting", "pending-recovery").foreach { status =>
      assert(
        !DelegateStaleness.ofRecord(liveRunning = false, ownTaskStatus = Some(status), reportStatus = None),
        s"'$status' is an actionable face — judging it stale would hide a live/awaiting row"
      )
      assert(!DelegateStaleness.ofStoreRow(liveRunning = false, status = status, executionStatus = None))
    }
    assert(
      !DelegateStaleness.ofStoreRow(liveRunning = false, status = "frozen", executionStatus = Some("running")),
      "an in-flight execution phase keeps the row owned even if the status word lags"
    )
  }

  test("S4: terminal facts keep a row out of the stale family") {
    Seq("completed", "failed", "cancelled").foreach { status =>
      assert(!DelegateStaleness.ofRecord(liveRunning = false, ownTaskStatus = Some(status), reportStatus = None))
      assert(!DelegateStaleness.ofStoreRow(liveRunning = false, status = status, executionStatus = None))
    }
    assert(
      !DelegateStaleness.ofRecord(liveRunning = false, ownTaskStatus = Some("frozen"), reportStatus = Some("finish")),
      "a delivered report is a terminal fact even before the task row is rewritten"
    )
  }

  test("S5: the store-row form and the record form share one judgement") {
    val cases = Seq(
      (Some("frozen"), false),
      (Some("running"), false),
      (Some("pending-recovery"), false),
      (Some("completed"), false),
      (Some("frozen"), true),
      (None, false)
    )
    cases.foreach { case (ownTask, live) =>
      assertEquals(
        DelegateStaleness.ofRecord(live, ownTask, None),
        DelegateStaleness.ofStoreRow(live, ownTask.getOrElse(""), None),
        s"two projection faces must agree for status=$ownTask live=$live"
      )
    }
  }

end DelegateStalenessSpec
