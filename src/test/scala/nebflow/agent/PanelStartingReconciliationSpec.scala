package nebflow.agent

import munit.FunSuite

class PanelStartingReconciliationSpec extends FunSuite:
  import PanelStartingReconciliation.*

  test("known absent starting execution becomes failed with a reason") {
    assertEquals(reconcile(Status.Starting, Observation.Absent), Status.Failed("启动未完成，确认执行体不存在"))
  }

  test("known live starting execution becomes running") {
    assertEquals(reconcile(Status.Starting, Observation.Present), Status.Running)
  }

  test("unknown execution remains starting") {
    assertEquals(reconcile(Status.Starting, Observation.Unknown), Status.Starting)
  }

  test("reconciliation leaves non-starting states unchanged") {
    val failed = Status.Failed("原原因")
    assertEquals(reconcile(failed, Observation.Present), failed)
    assertEquals(reconcile(Status.Running, Observation.Absent), Status.Running)
  }

  test("reconciliation is idempotent") {
    for observation <- List(Observation.Absent, Observation.Present, Observation.Unknown) do
      val once = reconcile(Status.Starting, observation)
      assertEquals(reconcile(once, observation), once)
  }
