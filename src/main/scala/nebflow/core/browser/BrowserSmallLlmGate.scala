package nebflow.core.browser

import nebflow.core.{ModelRoles, SchemePolicy}

/**
 * **小 LLM 档门**（作者 2026-12-11 裁定 ④，方案 A：按已配置的 `small-llm` 槽比对）。
 *
 * 口径（作者原话：九动词对会话主模型为小 LLM 档不放行）：
 *   - 判据前提是 `agents/small-llm/agent.json` 里**显式配置**了有效 `model` 链；
 *     未配置 ⇒ 不拦（**绝不**走 `SchemePolicy.smallLlmModel()`——那条路在未配置时
 *     回落主模型链，会把主模型误判成小 LLM 档）；
 *   - 会话生效主模型 = `/model` 面板的会话级覆盖（`ToolContext.sessionModelOverride`）
 *     优先，否则按会话槽链解析（temp/ask → 主会话槽，delegate/subagent → subagent 槽）；
 *   - 生效模型 == 已配置的 small-llm 槽**首选**模型 ⇒ 浏览器九动词拒绝放行；
 *   - 其余情况（未配置 / 解析不出 / 不相等）⇒ 放行（fail-open，与本门的同向缺口一致）。
 *
 * 判据域：只有 [[nebflow.core.tools.BrowserVerbTool]] 消费本门——computer-use 六动词与
 * 其它工具零改动。纯判据与盘上读取分开（[[refusal]] / [[effectiveSessionModel]] 纯/
 * 半纯，[[refusalForSession]] 是生产口径单点），便于穷举单测。
 */
object BrowserSmallLlmGate:

  /** 拒绝码（工具回执里唯一可判据的串）。 */
  val Code: String = "BROWSER_SMALL_LLM"

  /**
   * `small-llm` 槽的**显式配置**（本判据的前提）。盘上 `agents/small-llm/agent.json`
   * 的 `model.preferred`；文件缺失 / 无有效链 / 无首选 ⇒ None。
   */
  def configuredSmallLlmModel(): Option[String] =
    SchemePolicy
      .ownChainOf(ModelRoles.SmallLlmWire)
      .filter(SchemePolicy.hasChain)
      .flatMap(_.preferred)
      .map(_.trim)
      .filter(_.nonEmpty)

  /**
   * 本会话的**生效主模型**引用：显式会话覆盖（`/model` 面板切过）优先，其次按会话槽链
   * 解析（`ModelRoles.slotChainOf`），最后回落会话 agentDef 自带的模型链（bot 等
   * `sessionId` 前缀不归槽的会话，其模型配置就在定义里）。
   * None = 三处都解析不出 ⇒ 判据不成立 ⇒ 放行。
   */
  def effectiveSessionModel(
    sessionId: Option[String],
    overrideModel: Option[String],
    agentDefModel: Option[String]
  ): Option[String] =
    def clean(v: Option[String]): Option[String] = v.map(_.trim).filter(_.nonEmpty)
    clean(overrideModel)
      .orElse(ModelRoles.slotChainOf(sessionId).flatMap(_.preferred).flatMap(v => clean(Some(v))))
      .orElse(clean(agentDefModel))

  /** 纯判据：生效模型 == 已配置的 small-llm 首选 ⇒ Some(命中模型)；否则 None。 */
  def refusal(effectiveModel: Option[String], smallLlmModel: Option[String]): Option[String] =
    for
      small <- smallLlmModel.map(_.trim).filter(_.nonEmpty)
      effective <- effectiveModel.map(_.trim).filter(_.nonEmpty)
      if effective == small
    yield small

  /**
   * 生产口径单点（含盘上读取）：本会话命中「小 LLM 档」时返回命中的模型引用。
   * 调用点须在阻塞上下文（`IO.blocking`）里跑——本函数读盘。
   */
  def refusalForSession(
    sessionId: Option[String],
    overrideModel: Option[String],
    agentDefModel: Option[String]
  ): Option[String] =
    refusal(effectiveSessionModel(sessionId, overrideModel, agentDefModel), configuredSmallLlmModel())

  /** 工具回执文案：只说明档位不开放与命中模型，不涉及页面内容。 */
  def refusalMessage(toolName: String, model: String): String =
    s"$toolName: 浏览器九动词不对小 LLM 档开放（$Code）——本会话生效模型 `$model` 与已配置的 small-llm 槽首选相同；换标准档模型（或留空 small-llm 槽）后重试。"

end BrowserSmallLlmGate
