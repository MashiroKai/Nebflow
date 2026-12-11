package nebflow.agent

import munit.FunSuite

/**
 * 执行身份角色抉择单点（2026-12-11 作者令 ①②）：`toolExecutionIdentityRole` 是发放点
 * （`AgentSessionExecution` 的 ToolContext 构造）与本源测试共用的唯一判据——会话层面 →
 * 身份角色。它只做**分类**，授权仍在工具侧逐角色 opt-in
 * （`Tool.allowsTempSessionIdentity` / `allowsBotSessionIdentity` / `allowsSubagentIdentity`）。
 */
class ToolExecutionIdentityRoleSpec extends FunSuite:

  private object Probe extends AgentCore:

    def role(
      agentName: String,
      depth: Int,
      temp: Boolean = false,
      botRecord: Boolean = false,
      dispatcher: Boolean = false,
      userFacingBot: Boolean = false,
      ask: Boolean = false,
      gitviz: Boolean = false,
      delegate: Boolean = false
    ): Option[String] =
      toolExecutionIdentityRole(agentName, depth, temp, botRecord, dispatcher, userFacingBot, ask, gitviz, delegate)

  private val RootName = nebflow.actor.RootAgentIdentity.Name

  test("root：Nebula 主会话 depth 0 得 root；node 形态（depth > 0）不再吃 root") {
    assertEquals(Probe.role(RootName, 0), Some("root"))
    // depth > 0 的 Nebula 之名（项目节点 agent="Nebula"）是子会话：subagent 腿。
    assertEquals(Probe.role(RootName, 1, userFacingBot = false), Some("subagent"))
  }

  test("temp：临时会话（名字 temp 或 sessionKind=temp）在 depth 0 得 temp") {
    assertEquals(Probe.role("temp", 0), Some("temp"))
    assertEquals(Probe.role("custom-bot", 0, temp = true), Some("temp"))
  }

  test("bot 层面：bot 账号 / 分发器 / 用户可见 bot / ask / gitviz / depth-0 delegate 会话都得 bot") {
    assertEquals(Probe.role("custom-bot", 0, botRecord = true), Some("bot"))
    assertEquals(Probe.role("dispatcher", 0, dispatcher = true), Some("bot"))
    assertEquals(Probe.role("custom-bot", 0, userFacingBot = true), Some("bot"))
    assertEquals(Probe.role("Executor", 0, ask = true), Some("bot"))
    assertEquals(Probe.role("gitviz", 0, gitviz = true), Some("bot"))
    assertEquals(Probe.role("delegate-agent", 0, delegate = true), Some("bot"))
  }

  test("subagent：depth > 0 的会话（delegate 链 / 子智能体 / blocking subagent）恒得 subagent") {
    List(1, 2, 7).foreach { d =>
      assertEquals(Probe.role("subagent-worker", d), Some("subagent"), s"depth=$d")
      assertEquals(Probe.role("delegate-agent", d, userFacingBot = true), Some("subagent"), s"depth=$d")
    }
  }

  test("无层面命中 ⇒ None（fail-closed：非 agent 会话拿不到执行身份）") {
    assertEquals(Probe.role("general", 0), None)
  }

  test("抉择出的角色都是 issue 的合法域（发放点不会在运行期抛异常）") {
    val roles = List(
      Probe.role(RootName, 0),
      Probe.role("temp", 0),
      Probe.role("custom-bot", 0, botRecord = true),
      Probe.role("subagent-worker", 1)
    ).flatten
    assertEquals(roles, List("root", "temp", "bot", "subagent"))
    val defs = List(RootName -> "root", "temp" -> "temp", "custom-bot" -> "bot", "subagent-worker" -> "subagent")
    defs.foreach { case (name, role) =>
      val identity = nebflow.core.tools.ToolExecutionIdentity.issue(name, role)
      assertEquals(identity.role, role)
      assertEquals(identity.agentName, name)
    }
  }
end ToolExecutionIdentityRoleSpec
