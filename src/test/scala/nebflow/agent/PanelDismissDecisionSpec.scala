package nebflow.agent

import munit.FunSuite

class PanelDismissDecisionSpec extends FunSuite:
  import PanelDismissDecision.*

  private val stopped = Node("root", None, Activity.Stopped)
  private val child = Node("child", Some("root"), Activity.Stopped)
  private val grandchild = Node("grandchild", Some("child"), Activity.Stopped)

  test("recursively refuses an active grandchild") {
    val snapshot = Snapshot("v1", complete = true, List(stopped, child, grandchild.copy(activity = Activity.Active)))
    assertEquals(decide("root", "v1", snapshot), Left(Refusal.ActiveOrStarting))
  }

  test("a starting descendant prevents dismissal") {
    val snapshot = Snapshot("v2", complete = true, List(stopped, child.copy(activity = Activity.Starting)))
    assertEquals(decide("root", "v2", snapshot), Left(Refusal.ActiveOrStarting))
  }

  test("a changed version prevents dismissal") {
    val snapshot = Snapshot("v2", complete = true, List(stopped, child))
    assertEquals(decide("root", "v1", snapshot), Left(Refusal.VersionConflict))
  }

  test("incomplete or unknown evidence never permits dismissal") {
    val incomplete = Snapshot("v1", complete = false, List(stopped))
    val unknown = Snapshot("v1", complete = true, List(stopped, child.copy(activity = Activity.Unknown)))
    assertEquals(decide("root", "v1", incomplete), Left(Refusal.AuthorityUnavailable))
    assertEquals(decide("root", "v1", unknown), Left(Refusal.AuthorityUnavailable))
  }

  test("complete stopped subtree permits a conditional hide") {
    val snapshot = Snapshot("v1", complete = true, List(stopped, child, grandchild))
    assertEquals(decide("root", "v1", snapshot), Right(()))
  }
