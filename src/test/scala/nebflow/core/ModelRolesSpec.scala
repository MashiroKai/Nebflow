package nebflow.core

import munit.FunSuite
import nebflow.shared.AgentModelConfig

import scala.jdk.CollectionConverters.*

/**
 * 会话模型三类收敛 + Bot 默认模型槽（2026-12-11 拍板）：
 *   - Bot 默认模型（`bot-default`，含 `ask-` / `temp-`）——模型类与根 agent 身份解耦，
 *     槽目录 `agents/bot-default/`；`main` / `Nebula` 只是历史**别名**。
 *   - 子智能体默认模型（`subagent`，所有 `delegate-*` 无论 mode 为何或缺席/未知，
 *     以及 `subagent-` / `dispatcher-` / `dag-` / `node-` / `kernel-` 统一归此槽）
 *   - 通用小 LLM（`small-llm` 辅助调用槽）
 */
class ModelRolesSpec extends FunSuite:

  test("small LLM slot is settable and resolves its own chain before the Bot default slot") {
    assert(ModelRoles.isSlot("small-llm"))
    assert(ModelRoles.isVirtualSlot("small-llm"))
    assert(SchemePolicy.isSettable("small-llm"))
    val original = nebflow.shared.PathUtil.dataRoot
    val tmp = os.temp.dir(prefix = "nb-small-llm-")
    try
      nebflow.shared.PathUtil.setDataRoot(tmp)
      os.write.over(
        tmp / "agents" / "bot-default" / "agent.json",
        """{"model":{"preferred":"p/main"}}""",
        createFolders = true
      )
      assertEquals(SchemePolicy.smallLlmModel().preferred, Some("p/main"))
      os.write.over(
        tmp / "agents" / "small-llm" / "agent.json",
        """{"model":{"preferred":"p/small"}}""",
        createFolders = true
      )
      assertEquals(SchemePolicy.smallLlmModel().preferred, Some("p/small"))
      os.write.over(tmp / "agents" / "small-llm" / "agent.json", """{"model":{}}""")
      assertEquals(SchemePolicy.smallLlmModel().preferred, Some("p/main"))
    finally
      nebflow.shared.PathUtil.setDataRoot(original)
      os.remove.all(tmp)
    end try
  }

  test("small LLM fallback logs WARN while configured selection does not") {
    val original = nebflow.shared.PathUtil.dataRoot
    val tmp = os.temp.dir(prefix = "nb-small-llm-warn-")
    val logger = org.slf4j.LoggerFactory
      .getLogger("nebflow.model.small-llm")
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    logger.addAppender(appender)
    try
      nebflow.shared.PathUtil.setDataRoot(tmp)
      os.write.over(
        tmp / "agents" / "bot-default" / "agent.json",
        """{"model":{"preferred":"p/main"}}""",
        createFolders = true
      )
      assertEquals(SchemePolicy.smallLlmModel().preferred, Some("p/main"))
      val events = appender.list.asScala.toList
      assertEquals(
        events.count(e =>
          e.getLevel == ch.qos.logback.classic.Level.WARN &&
            e.getFormattedMessage.contains("falling back to the Bot default model")
        ),
        1
      )
      appender.list.clear()
      os.write.over(
        tmp / "agents" / "small-llm" / "agent.json",
        """{"model":{"preferred":"p/small"}}""",
        createFolders = true
      )
      assertEquals(SchemePolicy.smallLlmModel().preferred, Some("p/small"))
      assert(!appender.list.asScala.exists(_.getLevel == ch.qos.logback.classic.Level.WARN))
    finally
      logger.detachAppender(appender)
      appender.stop()
      nebflow.shared.PathUtil.setDataRoot(original)
      os.remove.all(tmp)
    end try
  }

  test("converged slots = bot-default/subagent/small-llm; legacy kernel/dispatcher/node retired") {
    assertEquals(
      ModelRoles.Slots.map(_._1),
      List("bot-default", "subagent", "small-llm")
    )
    val byWire = ModelRoles.Slots.map { case (w, _, slot) => w -> slot }.toMap
    assertEquals(byWire("bot-default"), ModelRoles.BotDefaultSlot)
    assertEquals(byWire("subagent"), "subagent")
    assertEquals(byWire("small-llm"), "small-llm")
    // 旧类别标识 `main` 不再在册（只剩别名语义）。
    assert(!ModelRoles.Slots.exists(_._1 == "main"))
    assert(!ModelRoles.Slots.exists(_._1 == "Nebula"))
  }

  test("virtual slots = bot-default/subagent/small-llm; isSlot rejects retired hidden slots") {
    assertEquals(ModelRoles.VirtualSlots, Set("bot-default", "subagent", "small-llm"))
    List("bot-default", "subagent", "small-llm").foreach(n => assert(ModelRoles.isVirtualSlot(n)))
    List("kernel", "node", "project-dispatcher", "nebflow").foreach(n => assert(!ModelRoles.isVirtualSlot(n)))
    List("bot-default", "subagent", "small-llm").foreach(n => assert(ModelRoles.isSlot(n)))
    List("kernel", "node", "dispatcher", "project-dispatcher", "nebflow", "kernel-agent", "").foreach { n =>
      assert(!ModelRoles.isSlot(n), s"retired/unknown '$n' must not be a slot")
    }
    // 历史别名归一到同一规范槽目录（REST 兼容面靠这条）。
    assertEquals(ModelRoles.canonicalSlotName("bot-default"), "bot-default")
    assertEquals(ModelRoles.canonicalSlotName("main"), "bot-default")
    assertEquals(ModelRoles.canonicalSlotName("Nebula"), "bot-default")
    assertEquals(ModelRoles.canonicalSlotName("subagent"), "subagent")
    assertEquals(ModelRoles.canonicalSlotName("small-llm"), "small-llm")
    assertEquals(ModelRoles.canonicalSlotName("Coder"), "Coder")
  }

  test("slotOfSessionId: all delegate-* (all 4 modes + absent + unknown) and background prefixes route to subagent") {
    // 4 modes
    assertEquals(ModelRoles.slotOfSessionId(Some("delegate-nebflow-05578bd2"), Some("kernel")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("delegate-nebflow-05578bd2"), Some("dispatcher")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("delegate-nebflow-05578bd2"), Some("node")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("delegate-abc123"), Some("subagent")), Some("subagent"))
    // mode absent / unknown
    assertEquals(ModelRoles.slotOfSessionId(Some("delegate-abc123")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("delegate-nebflow-9a8b7c6d"), Some("merger")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("delegate-kernel-9f8e7d6c")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("delegate-kernel-9f8e7d6c"), Some("dispatcher")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("DELEGATE-ABC"), Some("SUBAGENT")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("DELEGATE-KERNEL-ABC")), Some("subagent"))
    // other background prefixes
    assertEquals(ModelRoles.slotOfSessionId(Some("subagent-1a2b3c4d")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("dispatcher-1a2b3c4d")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("dag-node-1-2")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("node-proj-1")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("kernel-xyz")), Some("subagent"))
    // Bot default family
    assertEquals(ModelRoles.slotOfSessionId(Some("ask-a0d6ad6e")), Some("bot-default"))
    assertEquals(ModelRoles.slotOfSessionId(Some("temp-a0d6ad6e")), Some("bot-default"))
    // unclassified
    assertEquals(ModelRoles.slotOfSessionId(Some("sess-0001")), None)
    assertEquals(ModelRoles.slotOfSessionId(Some("")), None)
    assertEquals(ModelRoles.slotOfSessionId(Some("   ")), None)
    assertEquals(ModelRoles.slotOfSessionId(None), None)
  }

  test("slotChainOf ignores legacy hidden slot sidecars (kernel/node/project-dispatcher) and uses subagent") {
    val original = nebflow.shared.PathUtil.dataRoot
    val tmp = os.temp.dir(prefix = "nb-roles-order-")
    val pin = Some(AgentModelConfig(Some("pin/model"), List("pin/fallback")))
    val mainId = "d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"
    try
      nebflow.shared.PathUtil.setDataRoot(tmp)
      // Legacy hidden sidecars on disk must NOT hijack delegate/subagent resolution
      os.write.over(
        tmp / "agents" / "kernel" / "agent.json",
        """{"model":{"preferred":"legacy/kernel"}}""",
        createFolders = true
      )
      os.write.over(
        tmp / "agents" / "node" / "agent.json",
        """{"model":{"preferred":"legacy/node"}}""",
        createFolders = true
      )
      os.write.over(
        tmp / "agents" / "project-dispatcher" / "agent.json",
        """{"model":{"preferred":"legacy/dispatcher"}}""",
        createFolders = true
      )
      os.write.over(
        tmp / "agents" / "subagent" / "agent.json",
        """{"model":{"preferred":"slot/subagent"}}""",
        createFolders = true
      )
      val delegated = "delegate-nebflow-1a2b3c4d"
      List(None, Some("kernel"), Some("dispatcher"), Some("node"), Some("subagent"), Some("merger")).foreach { mode =>
        assertEquals(
          ModelRoles.slotChainOf(Some(delegated), mode).orElse(pin).flatMap(_.preferred),
          Some("slot/subagent"),
          s"delegate with mode=$mode must resolve to subagent slot"
        )
      }
      assertEquals(
        ModelRoles.slotChainOf(Some("dispatcher-1a2b3c4d")).flatMap(_.preferred),
        Some("slot/subagent")
      )
      assertEquals(
        ModelRoles.slotChainOf(Some("dag-node-1-2")).flatMap(_.preferred),
        Some("slot/subagent")
      )
      assertEquals(
        ModelRoles.slotChainOf(Some(mainId)).orElse(pin).flatMap(_.preferred),
        Some("pin/model")
      )
      assertEquals(ModelRoles.slotChainOf(Some("subtask-1a2b3c4d")).orElse(pin), pin)
    finally
      nebflow.shared.PathUtil.setDataRoot(original)
      os.remove.all(tmp)
    end try
  }

  test("pinOwnerSlot owns subagent/bot-default families, not slotless background families or blank ids") {
    assertEquals(ModelRoles.pinOwnerSlot("delegate-kernel-9f8e7d6c"), Some("subagent"))
    assertEquals(ModelRoles.pinOwnerSlot("delegate-abc123", Some("subagent")), Some("subagent"))
    assertEquals(ModelRoles.pinOwnerSlot("delegate-abc123"), Some("subagent"))
    assertEquals(ModelRoles.pinOwnerSlot("delegate-abc123", Some("merger")), Some("subagent"))
    assertEquals(ModelRoles.pinOwnerSlot("dispatcher-1a2b3c4d"), Some("subagent"))
    assertEquals(ModelRoles.pinOwnerSlot("dag-node-1-2"), Some("subagent"))
    assertEquals(ModelRoles.pinOwnerSlot("subagent-1a2b3c4d"), Some("subagent"))
    assertEquals(ModelRoles.pinOwnerSlot("ask-a0d6ad6e"), Some(ModelRoles.BotDefaultSlot))

    val mainId = "d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"
    assertEquals(ModelRoles.slotOfSessionId(Some(mainId)), None)
    assertEquals(ModelRoles.pinOwnerSlot(mainId), Some(ModelRoles.BotDefaultSlot))
    assertEquals(ModelRoles.pinOwnerSlot("  sess-0001 "), Some(ModelRoles.BotDefaultSlot))

    val unowned = List("subtask-1a2b3c4d", "workflow-1a2b3c4d", "external-codex-7cf3", "", "   ")
    unowned.foreach { id =>
      assertEquals(ModelRoles.pinOwnerSlot(id), None, s"'$id' must not be attributed to a category")
    }
    nebflow.shared.SessionScope.BackgroundAgentPrefixes.foreach { prefix =>
      assertNotEquals(
        ModelRoles.pinOwnerSlot(s"${prefix}1a2b3c4d"),
        Some(ModelRoles.BotDefaultSlot),
        s"background family '$prefix' must not be owned by the Bot default slot"
      )
    }
  }

  test("ask session reads the bot-default sidecar (not the root agent home)") {
    val original = nebflow.shared.PathUtil.dataRoot
    val tmp = os.temp.dir(prefix = "nb-ask-model-role-")
    try
      nebflow.shared.PathUtil.setDataRoot(tmp)
      os.write.over(
        tmp / "agents" / "bot-default" / "agent.json",
        """{"model":{"preferred":"zhipu/glm-5.3-flash"}}""",
        createFolders = true
      )
      val chain = ModelRoles.slotChainOf(Some("ask-a0d6ad6e"))
      assertEquals(chain.flatMap(_.preferred), Some("zhipu/glm-5.3-flash"))
      // 根 agent 家里的 model 字段已不是权威读面（迁移后它根本不存在）。
      os.write.over(
        tmp / "agents" / "Nebula" / "agent.json",
        """{"name":"Nebula"}""",
        createFolders = true
      )
      assertEquals(ModelRoles.slotChainOf(Some("ask-a0d6ad6e")).flatMap(_.preferred), Some("zhipu/glm-5.3-flash"))
    finally
      nebflow.shared.PathUtil.setDataRoot(original)
      os.remove.all(tmp)
    end try
  }

  test("effectiveModel passes base through when no slot matches") {
    val base = Some(AgentModelConfig(Some("a/m1"), Nil))
    assertEquals(ModelRoles.effectiveModel(base, Some("sess-0001")), base)
    assertEquals(ModelRoles.effectiveModel(None, Some("sess-0001")), None)
  }

  test("write gate: converged slots and their historical aliases are settable") {
    List("bot-default", "subagent", "small-llm", "main", "Nebula").foreach { n =>
      assert(SchemePolicy.isSettable(n), s"$n must be settable")
    }
    List("kernel", "dispatcher", "node", "project-dispatcher", "nebflow", "general").foreach { n =>
      assert(!SchemePolicy.isSettable(n), s"retired slot '$n' must not be settable")
    }
  }

end ModelRolesSpec
