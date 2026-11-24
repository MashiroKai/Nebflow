package nebflow.core.plugin

import munit.FunSuite
import nebflow.core.tools.ToolRegistry

class SessionPluginGrantsSpec extends FunSuite:
  private def grant(session: String = "s1", digest: String = "sha256:one") =
    SessionPluginGrants.Grant(session, "plugin", digest, Set("tool:a", "permission:b"), "1.0")

  test("records bind session, digest, capabilities and plugin version"):
    val state = new SessionPluginGrants
    val g = grant()
    assertEquals(state.approve(g).version, 1L)
    assertEquals(state.snapshot("s1").grants, Set(g))
    assertEquals(state.snapshot("s2").grants, Set.empty[SessionPluginGrants.Grant])
    assertEquals(state.snapshot("s1").grants.head.capabilities, Set("tool:a", "permission:b"))
    assertEquals(state.snapshot("s1").grants.head.pluginVersion, "1.0")

  test("same approval is idempotent; changed digest is distinct"):
    val state = new SessionPluginGrants
    val first = state.approve(grant())
    assertEquals(state.approve(grant()), first)
    val second = state.approve(grant(digest = "sha256:two"))
    assertEquals(second.version, 2L)
    assertEquals(second.grants.size, 2)

  test("closing a session removes grants and prevents late approvals"):
    val state = new SessionPluginGrants
    state.approve(grant())
    state.close("s1")
    assertEquals(state.snapshot("s1").grants, Set.empty[SessionPluginGrants.Grant])
    intercept[IllegalStateException](state.approve(grant()))

  test("no model tool writes approvals"):
    assert(!ToolRegistry.registeredToolNames.contains("approve_plugin_mount"))
