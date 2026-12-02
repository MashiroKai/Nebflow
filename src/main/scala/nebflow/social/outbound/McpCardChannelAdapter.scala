package nebflow.social.outbound

import io.circe.Json
import nebflow.core.mcp.McpCardProtocol

/**
 * Channel degradation interface for MCP Interactive Cards (`stand.mcp.card/v1`).
 *
 * Scope (mcp-card-protocol round 1): interface & mapping contract only; concrete
 * Feishu/Weixin channel implementations are scheduled for the next round.
 *
 * Mapping contract:
 *  - **Feishu (`feishu`)**:
 *    - `card.title` -> Card header title (`template: blue` when pending, `green` when confirmed, `grey` when cancelled/expired)
 *    - `card.fields` -> Interactive form elements (`text`/`textarea`/`email_list` -> `input`, `select` -> `select_static`, `boolean` -> `checker`)
 *    - `card.actions` -> Action button row (`confirm` -> `primary`, `cancel` -> `default`), callback payload carries `requestId` + `decision`
 *  - **Weixin (`weixin`)**:
 *    - Passive numbered plain-text fallback (no interactive buttons):
 *      ```
 *      【<card.title>】
 *      1. <field.label>: <field.value>
 *      2. ...
 *      回复「确认」执行，回复「修改 <编号>=<新值>」调整，回复「取消」放弃。
 *      ```
 */
trait McpCardChannelAdapter:
  def channelId: String

  def renderPendingCard(
    requestId: String,
    card: McpCardProtocol.McpCardPayload
  ): ChannelCardView

  def renderTerminalCard(
    requestId: String,
    card: McpCardProtocol.McpCardPayload,
    status: String,
    diff: Option[McpCardProtocol.McpCardDiff],
    resultSummary: Option[String]
  ): ChannelCardView

  def parseReply(
    requestId: String,
    rawReply: String,
    card: McpCardProtocol.McpCardPayload
  ): Either[String, (String, Map[String, Json])]

enum ChannelCardView:
  case FeishuInteractiveJson(cardJson: Json)
  case PlainTextPrompt(text: String)
