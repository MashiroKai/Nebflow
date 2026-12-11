package nebflow.core

import nebflow.shared.AgentModelConfig

/**
 * 会话模型三类收敛（2026-12-11 拍板）：主会话（main / Nebula）、Bot 模型（BotIdentityResolver）、
 * 子智能体默认模型（subagent）+ 辅助小模型（small-llm）。
 *
 * == 数据面 ==
 *   | 类（wire） | 槽目录 | 面 |
 *   |-----------|--------|----|
 *   | `main` | `agents/Nebula/` | 主会话默认模型（Nebula / ask- / temp-）|
 *   | `subagent` | `agents/subagent/`（虚拟槽）| 所有子智能体（delegate-* / subagent- / dispatcher- / dag- / node- / kernel-）|
 *   | `small-llm` | `agents/small-llm/`（虚拟槽）| 通用小 LLM（标题/摘要/记忆提取等辅助调用）|
 *
 * 原 6 槽中的 `kernel` / `project-dispatcher` / `node` 已从运行时定模型彻底退役：
 * 盘上若遗留旧 `agents/{kernel,node,project-dispatcher}/agent.json`，不报错、不删改，但运行时不再读取，
 * 避免旧隐藏槽静默劫持子智能体模型。
 */
object ModelRoles:

  val MainWire = "main"
  val SubagentWire = "subagent"
  val SmallLlmWire = "small-llm"

  /**
   * (wire, 中文标签, sidecar 槽名)。
   * `lazy val` 打破与 `SchemePolicy.SettableAgents` 的 `<clinit>` 初始化环。
   */
  lazy val Slots: List[(String, String, String)] = List(
    (MainWire, "主agent", nebflow.core.SchemePolicy.NebulaName),
    (SubagentWire, "subagent", SubagentWire),
    (SmallLlmWire, "通用小 LLM", SmallLlmWire)
  )

  /** 该名字是否为可配置的模型槽（REST GET/PUT /agents/:name/model 的合法面）。 */
  def isSlot(name: String): Boolean = Slots.exists(_._1 == name) || Slots.exists(_._3 == name)

  /** wire 名 → 槽目录名的规范形（非槽名原样返回）。 */
  def canonicalSlotName(name: String): String =
    Slots.find(_._1 == name).map(_._3).getOrElse(name)

  /** 虚拟槽集合（只有 model sidecar、没有完整 agent 实体——跳过 EntityLoader 存在性闸）。 */
  val VirtualSlots: Set[String] = Set(SubagentWire, SmallLlmWire)

  def isVirtualSlot(name: String): Boolean = VirtualSlots.contains(name)

  /**
   * 会话 id → 类别槽（sidecar 槽目录名；未命中 = None ⇒ 不覆写）。
   *
   * 2026-12-11 归槽裁定：所有 `delegate-` 前缀（无论 `delegateMode` 为 kernel / dispatcher /
   * node / subagent 或缺席/不识别）及 `subagent-` / `dispatcher-` / `dag-` / `node-` / `kernel-`
   * 统一归入 `subagent` 槽；`temp-` / `ask-` 归入 `Nebula` 槽。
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
        else if lower.startsWith("temp-") then MainWire
        else if lower.startsWith(nebflow.core.ask.AskSessions.Prefix) then MainWire
        else ""
      }
      .filter(_.nonEmpty)
    wire.flatMap(w => Slots.find(_._1 == w).map(_._3))
  end slotOfSessionId

  def pinOwnerSlot(sessionId: String, delegateMode: Option[String] = None): Option[String] =
    val id = sessionId.trim
    slotOfSessionId(Some(id), delegateMode).orElse(
      Option.when(nebflow.shared.SessionScope.isMainSession(id))(SchemePolicy.NebulaName)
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
          SchemePolicy.resolveModel(SchemePolicy.NebulaName, None)._1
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
