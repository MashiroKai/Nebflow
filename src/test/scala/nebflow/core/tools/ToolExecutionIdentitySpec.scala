package nebflow.core.tools

import nebflow.actor.RootAgentIdentity

class ToolExecutionIdentitySpec extends munit.FunSuite:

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
      .filter(t => t.requiresTrustedExecutionIdentity && t != AskUserQuestionTool)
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
      .filter(t => t.requiresTrustedExecutionIdentity && t != AskUserQuestionTool)
      .foreach { tool =>
        assert(!tool.allowsBotSessionIdentity, s"${tool.name} must not allow bot session identity")
      }
  }
end ToolExecutionIdentitySpec
