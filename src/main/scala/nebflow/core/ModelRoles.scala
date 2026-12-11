package nebflow.core

import nebflow.shared.AgentModelConfig

/**
 * 会话模型三类收敛 + Bot 默认模型槽（2026-12-11 拍板）：Bot 默认模型（`bot-default`）、
 * 子智能体默认模型（`subagent`）+ 辅助小模型（`small-llm`）。
 *
 * == 数据面 ==
 *   | 类（wire） | 槽目录 | 面 |
 *   |-----------|--------|----|
 *   | `bot-default` | `agents/bot-default/` | Bot 默认模型（Bot 自身会话 / ask- / temp- / 无 Bot 归属的主腿）|
 *   | `subagent` | `agents/subagent/`（虚拟槽）| 所有子智能体（delegate-* / subagent- / dispatcher- / dag- / node- / kernel-）|
 *   | `small-llm` | `agents/small-llm/`（虚拟槽）| 通用小 LLM（标题/摘要/记忆提取等辅助调用）|
 *
 * 🔴 模型类**不再是根 agent 的家**：`agents/bot-default/` 只存模型链，根 agent 的身份
 * 面（`agents/Nebula/agent.json` 的 `name`/`displayName`/`identityUpdatedAt`，以及
 * `system.md`/`memory.md`/`avatar`/`projects/`）与模型配置彻底解耦——本槽目录的模型
 * 链搬迁由 [[BotDefaultSlotMigration]] 在启动时一次性完成。`agents/Nebula/` 仍是根
 * agent 的家，`RootAgentIdentity.Name` / `BuiltinAgents.Names` 一字不动。
 *
 * 原 6 槽中的 `kernel` / `project-dispatcher` / `node` 已从运行时定模型彻底退役：
 * 盘上若遗留旧 `agents/{kernel,node,project-dispatcher}/agent.json`，不报错、不删改，但运行时不再读取，
 * 避免旧隐藏槽静默劫持子智能体模型。
 */
object ModelRoles:

  /** Bot 默认模型槽的 wire 名（= 槽目录名：`agents/bot-default/`）。 */
  val BotDefaultWire = "bot-default"
  val SubagentWire = "subagent"
  val SmallLlmWire = "small-llm"

  /** 槽目录名（与 wire 名同形：三类槽都按目录名寻址，无别名分裂）。 */
  val BotDefaultSlot: String = BotDefaultWire

  /**
   * 历史/wire 拼写别名 → 规范槽目录名。
   *
   * `main` 是三类收敛批（2026-12-11 之前）引入的类别标识；`Nebula` 是更早的写法
   * （模型类曾经住在根 agent 家里时以 agent 名当类别名）。两者都只是**别名**：
   * 规范槽目录只有一个 `agents/bot-default/`。REST 兼容别名（`/agents/Nebula/model`
   * 与 `/agents/main/model`）经本表归一到同一落盘点，旧客户端不会写进没人读的目录。
   */
  val LegacySlotAliases: Map[String, String] = Map(
    "main" -> BotDefaultSlot,
    "Nebula" -> BotDefaultSlot
  )

  /**
   * (wire, 中文标签, sidecar 槽名)。
   * `lazy val` 打破与 `SchemePolicy.SettableAgents` 的 `<clinit>` 初始化环。
   */
  lazy val Slots: List[(String, String, String)] = List(
    (BotDefaultWire, "Bot 默认模型", BotDefaultWire),
    (SubagentWire, "子智能体", SubagentWire),
    (SmallLlmWire, "小 LLM", SmallLlmWire)
  )

  /** 该名字是否为可配置的模型槽（REST GET/PUT /agents/:name/model 的合法面）。 */
  def isSlot(name: String): Boolean = Slots.exists(_._1 == name) || Slots.exists(_._3 == name)

  /** wire 名 / 历史别名 → 槽目录名的规范形（非槽名原样返回）。 */
  def canonicalSlotName(name: String): String =
    LegacySlotAliases.getOrElse(name, Slots.find(_._1 == name).map(_._3).getOrElse(name))

  /** 虚拟槽集合（只有 model sidecar、没有完整 agent 实体——跳过 EntityLoader 存在性闸）。 */
  val VirtualSlots: Set[String] = Set(BotDefaultWire, SubagentWire, SmallLlmWire)

  /** 兼容别名（`main` / `Nebula`）同样算虚拟槽：归一后同一落点。 */
  def isVirtualSlot(name: String): Boolean = VirtualSlots.contains(canonicalSlotName(name))

  /**
   * 会话 id → 类别槽（sidecar 槽目录名；未命中 = None ⇒ 不覆写）。
   *
   * 2026-12-11 归槽裁定：所有 `delegate-` 前缀（无论 `delegateMode` 为 kernel / dispatcher /
   * node / subagent 或缺席/不识别）及 `subagent-` / `dispatcher-` / `dag-` / `node-` / `kernel-`
   * 统一归入 `subagent` 槽；`temp-` / `ask-` 归入 `bot-default` 槽。
   */
  def slotOfSessionId(
    sessionId: Option[String],
    delegateMode: Option[String] = None
  ): Option[String] =
    val _ = delegateMode
    val wire = sessionId
      .map(_.trim)
      .filter(_.nonEmpty)
      .map { id =>
        val lower = id.toLowerCase
        if lower.startsWith("delegate-") then SubagentWire
        else if lower.startsWith("subagent-") then SubagentWire
        else if lower.startsWith("dispatcher-") then SubagentWire
        else if lower.startsWith("dag-") then SubagentWire
        else if lower.startsWith("node-") then SubagentWire
        else if lower.startsWith("kernel-") then SubagentWire
        else if lower.startsWith("temp-") then BotDefaultWire
        else if lower.startsWith(nebflow.core.ask.AskSessions.Prefix) then BotDefaultWire
        else ""
      }
      .filter(_.nonEmpty)
    wire.flatMap(w => Slots.find(_._1 == w).map(_._3))
  end slotOfSessionId

  def pinOwnerSlot(sessionId: String, delegateMode: Option[String] = None): Option[String] =
    val id = sessionId.trim
    slotOfSessionId(Some(id), delegateMode).orElse(
      Option.when(nebflow.shared.SessionScope.isMainSession(id))(BotDefaultSlot)
    )

  /** 类别槽自身的链（槽 sidecar 现读；空/未配置 = None ⇒ 回落）。 */
  def ownChainOfSlot(slot: String): Option[AgentModelConfig] =
    SchemePolicy.ownChainOf(slot).filter(SchemePolicy.hasChain)

  def slotChainOf(
    sessionId: Option[String],
    delegateMode: Option[String] = None
  ): Option[AgentModelConfig] =
    slotOfSessionId(sessionId, delegateMode).flatMap { slot =>
      ownChainOfSlot(slot).orElse {
        Option.when(nebflow.core.ask.AskSessions.isAskSession(sessionId))(
          SchemePolicy.resolveModel(SchemePolicy.BotDefaultName, None)._1
        )
      }
    }

  def effectiveModel(
    base: Option[AgentModelConfig],
    sessionId: Option[String],
    delegateMode: Option[String] = None
  ): Option[AgentModelConfig] =
    slotChainOf(sessionId, delegateMode).orElse(base)

end ModelRoles
