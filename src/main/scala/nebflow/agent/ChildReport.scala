package nebflow.agent

import io.circe.JsonObject
import io.circe.syntax.*
import nebflow.actor.AgentCommand
import nebflow.social.outbound.OutputBlock

/**
 * Nonterminal child progress; final answers continue exclusively through the result channel.
 *
 * ==Identity discipline (write-ahead, 2026-11-20)==
 *
 * A progress event's correlation id is the identity **reserved in the durable
 * journal** ([[ChildReportJournal]]), never the turn id: a redispatch of the same
 * logical slot reuses the persisted identity, so the parent's existing
 * `DeliveredReceiptLedger` dedup folds the duplicate instead of the user seeing the
 * same progress twice. This object is the single construction point for BOTH legs —
 * live ([[AgentFinishTurn.routeChildProgress]]) and supervisor crash recovery
 * ([[BackoffSupervisor]]) — so there is no second shape in the repo.
 */
private[agent] object ChildReport:

  /**
   * The text → body step: `continues=false` (a final message) never produces a
   * progress event — the final text is delivered only by the result channel.
   *
   * 块纪律等级修复批（2026-12-11，作者裁定①移交修复 ③「delegate 过程全部显示」）：
   * 后台三处注入（delegate brief / 节点脚注 / subagent 首条消息）回收后，后台智能体
   * 产出**纯文本**——旧判据「无块 / 未闭合 / 空块一律不产出进度件」会让过程腿整段
   * 消失（等于把过程藏起来）。判据改为按提取判决分档：
   *   - 平衡块且块内非空 ⇒ 只投块内正文（自选包裹的后台仍按块语义呈现）；
   *   - 平衡块但块内为空 ⇒ 不投（块完整、确实没有正文——作者裁定「空块允许」）；
   *   - 无块（`NoBlocks`，后台默认产出形态）⇒ **全文**（过程腿全文显示，不吞不折）；
   *   - 未闭合 / 嵌套 / 游离标签（`Unbalanced`）⇒ 摘掉标记后的全文（下个 delta 才
   *     配平的中间态不该让整段过程消失，也绝不把裸标记送到用户面）。
   * 提取器仍是 [[nebflow.social.outbound.OutputBlock]] 单点（与渠道/控制台同源），
   * 本类不写第二套解析。
   */
  def body(text: String, continues: Boolean): Option[String] =
    if !continues then None
    else
      OutputBlock.extract(text) match
        case OutputBlock.Extracted(inner) if inner.nonEmpty => Some(inner)
        case OutputBlock.Extracted(_) => None
        case OutputBlock.NoBlocks => Option(text.trim).filter(_.nonEmpty)
        case OutputBlock.Unbalanced => Option(OutputBlock.stripMarkers(text).trim).filter(_.nonEmpty)

  /**
   * The one event construction point. `identity` is the durable reservation
   * (`ChildReportJournal.prepareReport` for the live leg, `pendingRecovery` for the
   * recovery leg) — a redispatched report therefore carries the ORIGINAL identity
   * and folds as a duplicate at the parent.
   */
  def event(identity: String, body: String, childName: String): AgentCommand.ExternalEvent =
    AgentCommand.ExternalEvent(
      "child-report",
      "progress",
      body,
      JsonObject("agentName" -> childName.asJson),
      correlationId = Some(identity)
    )
end ChildReport
