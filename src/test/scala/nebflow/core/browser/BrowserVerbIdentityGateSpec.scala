package nebflow.core.browser

import munit.FunSuite
import nebflow.actor.AgentDef
import nebflow.core.tools.*

/**
 * 会话层面身份闸单点（2026-12-11 作者令 ①②③）：九动词对 temp / bot（delegate / ask /
 * gitviz 层面）/ subagent（depth > 0）全部放行，且**不**把其它高危工具的身份边界带松。
 *
 * 判据面 = `Tool.admitsExecutionIdentity`（引擎执行门与工具单测共用的唯一实现）+
 * `BrowserPolicy.callerAllowed`（九动词内侧的身份基本校验，本批已去掉「是否 Nebula 根」
 * 特权腿）。
 */
class BrowserVerbIdentityGateSpec extends FunSuite:

  private val TempName = nebflow.agent.BotIdentityResolver.TempSessionAgentName

  private def defn(name: String): AgentDef = AgentDef(name = name, description = "", tools = Nil)

  private def ctx(
    agentName: String,
    sessionId: Option[String],
    depth: Int,
    identity: Option[ToolExecutionIdentity]
  ): ToolContext =
    ToolContext(
      projectRoot = "/tmp",
      sessionId = sessionId,
      depth = depth,
      agentDef = Some(defn(agentName)),
      executionIdentity = identity
    )

  private def layer(agentName: String, sessionId: String, role: String): ToolContext =
    ctx(agentName, Some(sessionId), depth = 0, Some(ToolExecutionIdentity.issue(agentName, role)))

  private def subagent(agentName: String, sessionId: String, depth: Int): ToolContext =
    ctx(agentName, Some(sessionId), depth, Some(ToolExecutionIdentity.issue(agentName, "subagent")))

  private def verb(name: String): Tool =
    ToolRegistry.TOOL_MAP.getOrElse(name, fail(s"browser verb $name is not registered"))

  private val anonymous = ctx("custom-bot", None, depth = 0, None)

  test("temp 会话：九动词身份闸全放行（delegate 之后的第二个被拒现场）") {
    val temp = layer(TempName, "temp-live-1a2b", "temp")
    assert(temp.isTrustedTempExecution)
    BrowserVerbNames.All.foreach { n =>
      assert(verb(n).admitsExecutionIdentity(temp), s"$n must admit a temp session")
      assert(BrowserPolicy.callerAllowed(temp.sessionId), s"$n inner guard must admit a temp session")
    }
  }

  test("bot 层面（bot 账号 / delegate / ask / gitviz 会话）：九动词身份闸全放行") {
    val layers = List(
      layer("custom-bot", "bot-session-1", "bot"),
      layer("delegate-agent", "delegate-abc12345", "bot"),
      layer("Executor", "ask-1a2b3c4d", "bot"),
      layer("gitviz", "ask-gitviz-77", "bot")
    )
    layers.foreach { c =>
      assert(c.isTrustedBotExecution, s"${c.agentDef.map(_.name)} must be a trusted bot layer")
      BrowserVerbNames.All.foreach { n =>
        assert(verb(n).admitsExecutionIdentity(c), s"$n must admit ${c.agentDef.map(_.name).getOrElse("?")}")
        assert(BrowserPolicy.callerAllowed(c.sessionId))
      }
    }
  }

  test("subagent（depth > 0，含 delegate 深度链）：九动词身份闸全放行") {
    val subs = List(
      subagent("subagent-worker", "delegate-abc12345", depth = 1),
      subagent("subagent-worker", "subagent-9f2", depth = 3)
    )
    subs.foreach { c =>
      assert(c.isTrustedSubagentExecution)
      assert(!c.isTrustedBotExecution, "subagent must not borrow the bot layer")
      BrowserVerbNames.All.foreach { n =>
        assert(verb(n).admitsExecutionIdentity(c), s"$n must admit a subagent session")
        assert(BrowserPolicy.callerAllowed(c.sessionId))
      }
    }
  }

  test("会话身份基本校验：无会话 id 一律拒（Nebula 根特权腿已移除，③）") {
    BrowserVerbNames.All.foreach { n =>
      assert(!BrowserPolicy.callerAllowed(None), s"$n inner guard must fail closed without a session id")
      assert(!verb(n).admitsExecutionIdentity(anonymous), s"$n must fail closed without an execution identity")
    }
  }

  test("身份角色与会话形态不一致 ⇒ fail-closed（不靠名字猜身份）") {
    // a) subagent 身份长在 depth 0 的会话上：depth 轴不满足。
    val depthMismatch = ctx(
      "subagent-worker",
      Some("bot-session-1"),
      depth = 0,
      Some(ToolExecutionIdentity.issue("subagent-worker", "subagent"))
    )
    // b) temp 身份长在别名的会话上：名字轴不满足（身份名 ≠ 会话 def 名）。
    val nameMismatch = ctx(
      "custom-bot",
      Some("temp-1a2b"),
      depth = 0,
      Some(ToolExecutionIdentity.issue("temp", "temp"))
    )
    assert(depthMismatch.hasTrustedExecutionIdentity)
    assert(!depthMismatch.isTrustedSubagentExecution)
    assert(!nameMismatch.isTrustedTempExecution)
    assert(!nameMismatch.isTrustedBotExecution)
    List(depthMismatch, nameMismatch).foreach { c =>
      BrowserVerbNames.All.foreach { n =>
        assert(!verb(n).admitsExecutionIdentity(c), s"$n must fail closed on a mismatched identity")
      }
    }
  }

  test("回归：computer-use 六动词身份边界不变——temp / bot / subagent 仍只认 root 腿（⑤ 不动）") {
    val rootDef = defn(nebflow.actor.RootAgentIdentity.Name)
    val root = ToolContext(
      projectRoot = "/tmp",
      sessionId = Some("root-session-1"),
      agentDef = Some(rootDef),
      executionIdentity = Some(ToolExecutionIdentity.issue(rootDef.name, "root"))
    )
    val closed = List(
      layer(TempName, "temp-live-1a2b", "temp"),
      layer("custom-bot", "bot-session-1", "bot"),
      subagent("subagent-worker", "delegate-abc12345", depth = 1)
    )
    (DesktopVerbNames.All ++ DesktopRecordVerbNames.All ++ DesktopWriteVerbNames.All).foreach { n =>
      val tool = ToolRegistry.TOOL_MAP.getOrElse(n, fail(s"desktop verb $n is not registered"))
      assert(tool.requiresTrustedExecutionIdentity, s"$n keeps the trusted-identity requirement")
      assert(tool.admitsExecutionIdentity(root), s"$n must still admit the root session")
      closed.foreach { c =>
        assert(!tool.admitsExecutionIdentity(c), s"$n must keep refusing ${c.agentDef.map(_.name).getOrElse("?")}")
      }
      assert(!tool.allowsSubagentIdentity, s"$n must not opt into the subagent layer")
    }
  }

  test("回归：AskUserQuestion 保持 bot/temp 面，未 opt-in subagent") {
    assert(AskUserQuestionTool.admitsExecutionIdentity(layer(TempName, "temp-1", "temp")))
    assert(AskUserQuestionTool.admitsExecutionIdentity(layer("custom-bot", "bot-1", "bot")))
    assert(!AskUserQuestionTool.admitsExecutionIdentity(subagent("subagent-worker", "delegate-x", depth = 1)))
  }
end BrowserVerbIdentityGateSpec
