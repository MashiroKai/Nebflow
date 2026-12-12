package nebflow.core.tools

import nebflow.actor.RootAgentIdentity

class ToolExecutionIdentitySpec extends munit.FunSuite:

  /** 九动词是 2026-12-11 放行批显式 opt-in 全会话层面的工具面（下面两条隔离断言要排除它们）。 */
  private def isBrowserVerb(name: String): Boolean = BrowserVerbNames.All.contains(name)

  test("identity is absent by default and a minted root identity is recognized") {
    val plain = ToolContext(projectRoot = "/tmp")
    val rootDef = nebflow.actor.AgentDef(name = RootAgentIdentity.Name, description = "", tools = Nil)
    assert(!plain.hasTrustedExecutionIdentity)
    assert(!plain.isTrustedRootExecution)

    val identity = ToolExecutionIdentity.issue("Nebula", "root")
    val trusted = plain.copy(executionIdentity = Some(identity), agentDef = Some(rootDef))
    assert(trusted.hasTrustedExecutionIdentity)
    assert(trusted.isTrustedRootExecution)
    assert(!trusted.copy(depth = 1).isTrustedRootExecution)
  }

  test("Neblink-gated tool opts into trusted identity requirement") {
    assert(AskUserQuestionTool.requiresTrustedExecutionIdentity)
  }

  test("only the root issuer can mint a root identity; depth remains part of runtime validation") {
    val base = ToolContext(projectRoot = "/tmp")
    val rootDef = nebflow.actor.AgentDef(name = RootAgentIdentity.Name, description = "", tools = Nil)
    val root = base.copy(
      executionIdentity = Some(ToolExecutionIdentity.issue(RootAgentIdentity.Name, "root")),
      agentDef = Some(rootDef)
    )

    assert(AskUserQuestionTool.trustedIdentityError(root).isEmpty)
    assert(AskUserQuestionTool.trustedIdentityError(root.copy(depth = 1)).nonEmpty)
    assert(AskUserQuestionTool.trustedIdentityError(base).nonEmpty)
    intercept[IllegalArgumentException](ToolExecutionIdentity.issue("Nebula", "agent"))
    intercept[IllegalArgumentException](ToolExecutionIdentity.issue("worker", "root"))
  }

  test("temp session identity allows AskUserQuestion at depth 0 while staying isolated from root-only tools") {
    val base = ToolContext(projectRoot = "/tmp")
    val tempDef = nebflow.actor.AgentDef(name = "temp", description = "", tools = Nil)
    val temp = base.copy(
      executionIdentity = Some(ToolExecutionIdentity.issue("temp", "temp")),
      agentDef = Some(tempDef)
    )

    assert(temp.hasTrustedExecutionIdentity)
    assert(temp.isTrustedTempExecution)
    assert(!temp.isTrustedRootExecution)
    assert(!temp.copy(depth = 1).isTrustedTempExecution)
    assert(AskUserQuestionTool.allowsTempSessionIdentity)
    assert(AskUserQuestionTool.trustedIdentityError(temp).isEmpty)
    assert(AskUserQuestionTool.trustedIdentityError(temp.copy(depth = 1)).nonEmpty)
    ToolRegistry.TOOL_MAP.values
      .filter(t => t.requiresTrustedExecutionIdentity && t != AskUserQuestionTool && !isBrowserVerb(t.name))
      .foreach { tool =>
        assert(!tool.allowsTempSessionIdentity, s"${tool.name} must not allow temp session identity")
      }
    intercept[IllegalArgumentException](ToolExecutionIdentity.issue("temp", "root"))
    intercept[IllegalArgumentException](ToolExecutionIdentity.issue("Nebula", "temp"))
  }

  test("bot session identity allows AskUserQuestion at depth 0 while staying isolated from other privileged tools") {
    val base = ToolContext(projectRoot = "/tmp")
    val botDef = nebflow.actor.AgentDef(name = "custom-bot", description = "", tools = List("Read"))
    val bot = base.copy(
      executionIdentity = Some(ToolExecutionIdentity.issue("custom-bot", "bot")),
      agentDef = Some(botDef)
    )

    assert(bot.hasTrustedExecutionIdentity)
    assert(bot.isTrustedBotExecution)
    assert(!bot.isTrustedRootExecution)
    assert(!bot.isTrustedTempExecution)
    assert(!bot.copy(depth = 1).isTrustedBotExecution)
    assert(AskUserQuestionTool.allowsBotSessionIdentity)
    assert(AskUserQuestionTool.trustedIdentityError(bot).isEmpty)
    assert(AskUserQuestionTool.trustedIdentityError(bot.copy(depth = 1)).nonEmpty)
    ToolRegistry.TOOL_MAP.values
      .filter(t => t.requiresTrustedExecutionIdentity && t != AskUserQuestionTool && !isBrowserVerb(t.name))
      .foreach { tool =>
        assert(!tool.allowsBotSessionIdentity, s"${tool.name} must not allow bot session identity")
      }
  }

  test("subagent identity (depth > 0) admits only tools that opt in — bot/temp/root boundaries untouched") {
    val base = ToolContext(projectRoot = "/tmp")
    val workerDef = nebflow.actor.AgentDef(name = "subagent-worker", description = "", tools = Nil)
    val sub = base.copy(
      depth = 1,
      executionIdentity = Some(ToolExecutionIdentity.issue("subagent-worker", "subagent")),
      agentDef = Some(workerDef)
    )

    assert(sub.hasTrustedExecutionIdentity)
    assert(sub.isTrustedSubagentExecution)
    assert(!sub.isTrustedRootExecution)
    assert(!sub.isTrustedTempExecution)
    assert(!sub.isTrustedBotExecution)
    // depth 轴与名字轴都 fail-closed（与 root 腿同款纪律）。
    assert(!sub.copy(depth = 0).isTrustedSubagentExecution)
    assert(!sub.copy(agentDef = Some(workerDef.copy(name = "other"))).isTrustedSubagentExecution)
    // 身份 = subagent 不顶替上层 bot 授权：只认 bot 腿的工具对 subagent 仍拒。
    val botOnly = new Tool:
      def name = "bot-only-probe"
      def description = ""
      def inputSchema = io.circe.JsonObject.empty
      def call(input: io.circe.JsonObject, ctx: ToolContext) = cats.effect.IO.pure(Right("probe"))
      def summarize(input: io.circe.JsonObject) = "probe"
      def summarizeResult(input: io.circe.JsonObject, result: String) = result
      override def requiresTrustedExecutionIdentity: Boolean = true
      override def allowsBotSessionIdentity: Boolean = true
    assert(!botOnly.admitsExecutionIdentity(sub))
    // 未 opt-in subagent 的高危工具边界逐字不变。
    assert(!AskUserQuestionTool.allowsSubagentIdentity)
    assert(!AskUserQuestionTool.admitsExecutionIdentity(sub))
    assert(AskUserQuestionTool.trustedIdentityError(sub).nonEmpty)
    intercept[IllegalArgumentException](ToolExecutionIdentity.issue("", "subagent"))
  }

  test("browser verbs admit temp / bot / subagent layers while anonymous calls stay closed") {
    val base = ToolContext(projectRoot = "/tmp")
    val tempDef = nebflow.actor.AgentDef(name = "temp", description = "", tools = Nil)
    val botDef = nebflow.actor.AgentDef(name = "custom-bot", description = "", tools = Nil)
    val subDef = nebflow.actor.AgentDef(name = "subagent-worker", description = "", tools = Nil)
    val layers = List(
      "temp" -> base.copy(
        executionIdentity = Some(ToolExecutionIdentity.issue("temp", "temp")),
        agentDef = Some(tempDef)
      ),
      "bot" -> base.copy(
        executionIdentity = Some(ToolExecutionIdentity.issue("custom-bot", "bot")),
        agentDef = Some(botDef)
      ),
      "subagent" -> base.copy(
        depth = 1,
        executionIdentity = Some(ToolExecutionIdentity.issue("subagent-worker", "subagent")),
        agentDef = Some(subDef)
      )
    )
    val anonymous = base.copy(agentDef = Some(botDef)) // 无执行身份（REST 直调形态）

    BrowserVerbNames.All.foreach { n =>
      val tool = ToolRegistry.TOOL_MAP.getOrElse(n, fail(s"missing browser verb $n"))
      layers.foreach { case (layer, ctx) =>
        assert(tool.admitsExecutionIdentity(ctx), s"$n must admit $layer")
      }
      assert(!tool.admitsExecutionIdentity(anonymous), s"$n must stay closed without an execution identity")
      assert(tool.allowsTempSessionIdentity && tool.allowsBotSessionIdentity && tool.allowsSubagentIdentity)
    }
  }
end ToolExecutionIdentitySpec
