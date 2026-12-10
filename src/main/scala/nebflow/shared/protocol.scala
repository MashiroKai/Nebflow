package nebflow.shared

import io.circe.*
import io.circe.syntax.*

// ===== Content Blocks =====

sealed trait ContentBlock:
  def `type`: String

object ContentBlock:

  case class Text(text: String) extends ContentBlock:
    val `type` = "text"

  case class Image(data: String, mediaType: String) extends ContentBlock:
    val `type` = "image"

  case class ToolUse(id: String, name: String, input: JsonObject, delegatedTo: Option[Json] = None)
      extends ContentBlock:
    val `type` = "tool_use"

  case class ToolResult(toolUseId: String, content: String, isError: Option[Boolean] = None) extends ContentBlock:
    val `type` = "tool_result"

  case class Thinking(thinking: String, signature: Option[String] = None) extends ContentBlock:
    val `type` = "thinking"
end ContentBlock

// ===== Message =====

enum MessageRole:
  case System, User, Assistant

  def name: String = this match
    case System => "system"
    case User => "user"
    case Assistant => "assistant"

object MessageRole:

  def fromString(s: String): Option[MessageRole] = s match
    case "system" => Some(System)
    case "user" => Some(User)
    case "assistant" => Some(Assistant)
    case _ => None

case class Message(
  role: MessageRole,
  content: Either[String, List[ContentBlock]],
  timestamp: Long = System.currentTimeMillis(),
  /**
   * Injection source marker (任务 P): when a message was injected by a tool
   * rather than typed by the user, this records where it came from —
   * "mail" / "delegate" / "subtask" / "flow" / "skill" / "tool".
   * None = normal user-typed message (backward compatible: old persisted
   * messages decode with source=None).
   */
  source: Option[String] = None,
  messageId: Option[String] = None,
  runId: Option[String] = None
):

  def textContent: String = content match
    case Left(text) => text
    case Right(blocks) =>
      blocks.collect { case ContentBlock.Text(t) => t }.mkString("\n")
end Message

// ===== Tool Definition =====

case class ToolDefinition(
  name: String,
  description: String,
  inputSchema: JsonObject,
  /**
   * Provider-native deferred loading flag (dynload 批 2026-11-19). Set only by
   * [[nebflow.llm.DynamicToolLoad.plan]] for legs classified
   * [[nebflow.llm.ToolLoadMode.Deferred]]; adapters that know the marker emit
   * `defer_loading: true` (deferred entries stay OUT of the cached system prefix).
   * Default false ⇒ every existing construction is byte-identical on the wire.
   */
  deferLoading: Boolean = false
)

// ===== Tool Call =====

/**
 * Raw wire-format arguments string as received from the provider, kept
 * byte-faithful alongside the parsed JsonObject. Needed by provider-native
 * round-trip semantics (kimi $web_search: the caller must echo the model's
 * arguments back verbatim as the tool result — re-serializing the parsed
 * object would break byte-identity, and rescued/malformed inputs would
 * degrade to "{}").
 */
case class ToolCall(id: String, name: String, input: JsonObject, rawArguments: Option[String] = None)

// ===== LLM =====

case class FallbackStep(
  providerId: String,
  model: String,
  reason: Option[String],
  durationMs: Long
)

case class LlmRequest(
  messages: List[Message],
  sessionId: String,
  agentId: String,
  tools: Option[List[ToolDefinition]] = None,
  thinking: Option[io.circe.Json] = None,
  /** Stable system prompt (e.g. system.md) — can be cached by the provider. */
  systemStable: Option[String] = None,
  /** Ephemeral request context, appended after history on the wire to preserve cached prefixes. */
  systemDynamic: Option[String] = None,
  /**
   * Per-agent model configuration (preferred + fallbacks). When set, the
   * candidate chain is built from this instead of the global model chain.
   */
  agentModel: Option[AgentModelConfig] = None,
  /**
   * WebSearch P0: provider-native search injection is allowed for this
   * request. Housekeeping turns (compaction / save-turn) and
   * maintenance LLM calls set this to false so a server-side search tool
   * never leaks into summarization or memory-extraction requests.
   */
  searchAllowed: Boolean = true,
  /**
   * 派发时刻并发钉链剔除账本（缺陷批 2026-11-06，provider-concurrency 批移交）：
   * spawn 时因 provider 满载被链首扫描跳过的候选与原因（`PinnedChain.preExcluded`，
   * AgentSessionExecution 请求构造单点下发）。进候选账本的 seeded 层——没有它，
   * 这些候选既不在链上也没有原因 ⇒ `SILENTLY EXCLUDED`（现网实证：
   * `UTSC/glm-5.3-flash SILENTLY EXCLUDED` 反复出现）。缺省 Nil = 未钉/无剔除
   * （既有构造点逐字零改动）。
   */
  pinSkips: List[(String, CandidateSkipCause)] = Nil,
  /**
   * REQUEST-ONLY 装配段（cache-warmup 批 2026-11-06，作者补充令 §二）：
   * 请求级环境/分支/维护提醒（contextMsg/branchMsg/maintenanceMsg）。
   *
   * 为什么必须与 [[messages]] 分离：这些提醒**不持久化**——下一轮真实历史是
   * 「H + assistant/tool_result」，不含 R。若把它们拼进 messages，适配器的
   * 消息尾缓存断点就会落在 R 上 ⇒ 缓存写到「H+R」，而 H+R 不是任何新请求的
   * 前缀 ⇒ 保证性 miss（CachePrefixAssemblySpec 判据①②的红）。修复后两适配器
   * 都把本段排在**持久历史断点之后**再上线（Anthropic 面断点钉 H 尾；OpenAI 面
   * 拼在历史尾部保持前缀），语义与 [[systemDynamic]] 同族但保持提醒的
   * 消息边界（两发送面、两协议、流/非流一致）。缺省 Nil = 既有构造点逐字零改动。
   */
  requestOnlyContext: List[Message] = Nil,
  /** Internal observation id; provider adapters do not serialize this field. */
  requestId: Option[String] = None,
  /** Internal post-inheritance budget ceiling for derived sessions. */
  subagentThinkingBudgetCap: Option[Int] = None,
  ruleContext: Option[(String, Option[String], String)] = None,
  rulePinned: Boolean = false
)

case class TokenUsage(
  inputTokens: Int,
  outputTokens: Int,
  cacheReadTokens: Option[Int] = None,
  cacheWriteTokens: Option[Int] = None
)

case class LlmMeta(
  sessionId: String,
  agentId: String,
  providerId: String,
  model: String,
  durationMs: Long,
  fallbackChain: Option[List[FallbackStep]] = None,
  contextWindow: Option[Int] = None
)

case class LlmResponse(
  reply: String,
  toolCalls: List[ToolCall],
  usage: Option[TokenUsage],
  meta: LlmMeta,
  /**
   * WebSearch P0: structured search results from a provider-native search
   * (zhipu `web_search` response field / qwen `search_info`), when present.
   * None on providers/paths without structured search output.
   */
  searchInfo: Option[Json] = None
)

case class LlmOptions(configPath: Option[String] = None)

// ===== Stream Chunk =====

sealed trait StreamChunk

object StreamChunk:
  case class TextDelta(delta: String) extends StreamChunk
  case class ThinkingDelta(delta: String) extends StreamChunk
  case class ThinkingSignature(signature: String) extends StreamChunk

  /** Emitted as soon as the LLM starts streaming a tool_use block (name known, input still streaming). */
  case class ToolCallStart(name: String) extends StreamChunk

  /** Emitted for each partial argument fragment while the LLM is still generating tool call input. */
  case class ToolArgDelta(toolName: String, delta: String) extends StreamChunk
  case class ToolCallChunk(toolCall: ToolCall) extends StreamChunk

  case class Done(
    stopReason: Option[String],
    usage: Option[TokenUsage],
    meta: Option[LlmMeta] = None,
    contextWindow: Option[Int] = None
  ) extends StreamChunk
end StreamChunk

// ===== LLM Handle =====

trait LlmHandle[F[_]]:
  def send(req: LlmRequest): F[LlmResponse]

  def sendStream(
    req: LlmRequest,
    onAttempt: Option[FallbackAttempt => cats.effect.IO[Unit]] = None
  ): fs2.Stream[F, StreamChunk]

// ===== Circe Codecs =====

given Encoder[MessageRole] = Encoder.encodeString.contramap(_.name)
given Decoder[MessageRole] = Decoder.decodeString.emap(s => MessageRole.fromString(s).toRight(s"Unknown role: $s"))

given Encoder[ContentBlock] = Encoder.instance {
  case ContentBlock.Text(text) => Json.obj("type" -> "text".asJson, "text" -> text.asJson)
  case ContentBlock.Image(data, mediaType) =>
    Json.obj("type" -> "image".asJson, "data" -> data.asJson, "mediaType" -> mediaType.asJson)
  case ContentBlock.ToolUse(id, name, input, delegatedTo) =>
    val base = Json.obj(
      "type" -> "tool_use".asJson,
      "id" -> id.asJson,
      "name" -> name.asJson,
      "input" -> Json.fromJsonObject(input)
    )
    delegatedTo.fold(base)(d => base.deepMerge(Json.obj("delegatedTo" -> d)))
  case ContentBlock.ToolResult(toolUseId, content, isError) =>
    val base = Json.obj("type" -> "tool_result".asJson, "toolUseId" -> toolUseId.asJson, "content" -> content.asJson)
    isError.fold(base)(e => base.deepMerge(Json.obj("isError" -> e.asJson)))
  case ContentBlock.Thinking(thinking, signature) =>
    val base = Json.obj("type" -> "thinking".asJson, "thinking" -> thinking.asJson)
    signature.fold(base)(s => base.deepMerge(Json.obj("signature" -> s.asJson)))
}

given Decoder[ContentBlock] = Decoder.instance { cursor =>
  cursor.downField("type").as[String].flatMap {
    case "text" => cursor.downField("text").as[String].map(ContentBlock.Text(_))
    case "image" =>
      for data <- cursor.downField("data").as[String]; mt <- cursor.downField("mediaType").as[String]
      yield ContentBlock.Image(data, mt)
    case "tool_use" =>
      for
        id <- cursor.downField("id").as[String]; name <- cursor.downField("name").as[String];
        input <- cursor.downField("input").as[JsonObject]
        delegatedTo <- cursor.downField("delegatedTo").as[Option[Json]]
      yield ContentBlock.ToolUse(id, name, input, delegatedTo)
    case "tool_result" =>
      for
        id <- cursor.downField("toolUseId").as[String]; content <- cursor.downField("content").as[String];
        isError <- cursor.downField("isError").as[Option[Boolean]]
      yield ContentBlock.ToolResult(id, content, isError)
    case "thinking" =>
      for
        thinking <- cursor.downField("thinking").as[String]
        signature <- cursor.downField("signature").as[Option[String]]
      yield ContentBlock.Thinking(thinking, signature)
    case other => Left(DecodingFailure(s"Unknown content block type: $other", cursor.history))
  }
}

given Encoder[Message] = Encoder.instance { msg =>
  val base = msg.content match
    case Left(text) => Json.obj("role" -> msg.role.name.asJson, "content" -> text.asJson)
    case Right(blocks) => Json.obj("role" -> msg.role.name.asJson, "content" -> blocks.asJson, "blocks" -> true.asJson)
  val withTs = if msg.timestamp > 0 then base.deepMerge(Json.obj("timestamp" -> msg.timestamp.asJson)) else base
  val withSource = msg.source.fold(withTs)(s => withTs.deepMerge(Json.obj("source" -> s.asJson)))
  val withMessageId = msg.messageId.fold(withSource)(id => withSource.deepMerge(Json.obj("messageId" -> id.asJson)))
  msg.runId.fold(withMessageId)(id => withMessageId.deepMerge(Json.obj("runId" -> id.asJson)))
}

given Decoder[Message] = Decoder.instance { cursor =>
  for
    role <- cursor
      .downField("role")
      .as[String]
      .flatMap(s => MessageRole.fromString(s).toRight(DecodingFailure(s"Unknown role: $s", cursor.history)))
    isBlocks <- cursor.downField("blocks").as[Option[Boolean]]
    content <- isBlocks match
      case Some(true) => cursor.downField("content").as[List[ContentBlock]].map(Right(_))
      case _ => cursor.downField("content").as[String].map(Left(_))
    ts <- cursor.downField("timestamp").as[Option[Long]]
    source <- cursor.downField("source").as[Option[String]]
    messageId <- cursor.downField("messageId").as[Option[String]]
    runId <- cursor.downField("runId").as[Option[String]]
  yield Message(role, content, ts.getOrElse(0L), source, messageId, runId)
}

// ===== UI Messages (for frontend rendering) =====

sealed trait UiMessage:
  def typeName: String

object UiMessage:

  case class User(
    text: String,
    attachments: List[Json] = Nil,
    injected: Boolean = false,
    timestamp: Long = 0L,
    source: Option[String] = None,
    eventType: Option[String] = None,
    sender: Option[String] = None,
    senderTeam: Option[String] = None,
    delivery: Option[String] = None,
    /**
     * 收件通道判别（mailbadge 批 2026-09-13，选项 C）：与
     * [[nebflow.agent.InjectionAttribution.intake]] 同一批名字（帧 ↔ 落盘同源）。
     * 前端历史恢复路径靠它重建注入气泡标签（缺席 ⇒ 回落 `source` 表，
     * 旧历史行渲染逐字节不变）。
     */
    intake: Option[String] = None,
    /**
     * **已渲染的四段式 header**（「气泡四段式统一」批 2026-09-15，作者 12:33 令）：
     * 引擎侧唯一格式化函数 `nebflow.core.project.NotificationHeader` 在唯一发射点
     * （`AgentActor#emitInjectedUserEvent`）产出的整串 `KIND · PROJECT · SUBJECT ·
     * STATE` 随注入帧与 .ui.json **同源落盘** ⇒ live 渲染与历史恢复逐字节一致。
     * 缺席（旧历史行 / 词表外 source）⇒ 前端回落 `injectedSourceLabel`（逐字节不变）。
     */
    header: Option[String] = None,
    /**
     * **作答行的显式来源标记**（双开缺陷批「案 B」2026-09-21，chain-askuserdup）：
     * 值 = 本条 user 行所**作答的那个 requestId** —— 即「这是一次卡片作答」的**数据**
     * 证据（不再靠「askUser 条目后面第一条 user 行」的邻接启发式）。
     *
     * WHY：卡片作答落盘原本是一条无标记的裸 `User(answerText)`，前端重建历史时必须
     * 用 run 启发式猜（`persistence.js askUserAnswerText`：遇第一个非 user 行即
     * break）。非阻塞提问（pending 期间 agent 仍产出 ai/tool 行 ⇒ run 被截断 ⇒ 取样
     * null）与「作答后继续打字」两种形态下取样会偏 —— 取样 null 又被
     * `renderAskUserHistory` 渲染成「已作答」（无条件补 `.option-answer`）⇒ 重放腿
     * 的去重判据被击穿 ⇒ 同 id 双卡（首卡死）。同一处缺口也是 uiclean 批登记项
     * 「#272 残余边界」的可见后果 ⇒ 本条字段一次关掉三件事：双开、#272 取值、
     * 「历史卡不可按 id 关闭」。
     *
     * 缺席即不落键（`.ui.json` 旧行字节形态与旧读法**逐字不变**）：旧行无标记 ⇒
     * 前端**必须回落「未作答」**（禁把历史一律读成「已作答」，方向见
     * `persistence.js askUserAnswerText`）。单一构造点 = [[UiMessage.askUserAnswer]]。
     */
    answerOf: Option[String] = None,
    /**
     * **消息引用快照**（quote-message 一期 2026-10-09，spec §3.3）：本条 user 行
     * 所携带的「引用被引消息」快照 —— **只有 User 行带 quote**（引用附着在回复行
     * 上，微信语义；ai/tool/ask 行永不是载体）。Json 形状（引擎不解释内部字段，
     * 原样落盘原样下发）：
     *   { "refMessageId": String, "excerpt": String ≤80, "senderRole": String,
     *     "senderName": String?, "ts": Long? }
     *
     * 写入点唯一 = `WebSocketRoutes` typeless user 帧处理（从帧 `refs` 里取
     * `refType==='chat-message'` 首条转成 quote，与 attJson 组装同段）。缺席即不
     * 落键 ⇒ 无引用行与旧 `.ui.json` 行字节形态**逐字相同**（intake/header/
     * answerOf 三先例同款条件编码）；旧前端读新行时 cursor 只读已知字段，多出的
     * quote 键无感（§3.7 兼容矩阵）。
     */
    quote: Option[Json] = None,
    /**
     * **委托批改动文件 diff 载荷**（file-diff → 委托结果行，bug #58 修
     * 2026-10-09）：delegate 终态注入行专属 —— `AgentActor#emitInjectedUserEvent`
     * 的唯一写点从 ExternalEvent metadata `fileChanges` 同源取（形状 =
     * `FileChangeReport` REST 面 {nodeId, generatedAt, root, files:[{path,
     * changeType, added, removed, source, diffText?, degradedReason?}]}，引擎不
     * 解释内部字段，原样落盘原样下发）。前端在注入行展开体里渲染「Changes」段
     * （+/− 高亮）。缺席即不落键 ⇒ 非 delegate 行与旧 `.ui.json` 行字节形态
     * **逐字相同**（intake/header/answerOf/quote 先例同款条件编码）。
     */
    fileChanges: Option[Json] = None,
    /**
     * **随卡回传的答复附件清单**（askuser-dragdrop 实施批 2026-10-19，批 #551）：
     * 仅作答行（`answerOf` 在场）携带——用户在 AskUser 卡上拖入/粘贴/点选并经
     * `POST /api/askuser/attachments` 落盘的文件引用。形状 = 上传端点响应记录
     * `{id, seq, name, path, sha256, size, mime, kind}`，引擎不解释内部字段，原样
     * 落盘原样下发；前端历史恢复腿（`renderAskUserHistory` 第 6 参）读它渲染
     * 「已回答 · 附 N 个文件」徽标 + 只读 chips。
     *
     * 🔴 刻意**不复用** [[User.attachments]]：那个键被用户消息媒体面
     * （`buildUserAttachmentRows`）消费——作答行若落同键会在历史恢复时对同一批
     * 文件**双渲染**（气泡媒体行 + 卡片 chips）。缺席即不落键（既有行字节形态与
     * 旧读法逐字不变；intake/header/answerOf/quote/fileChanges 先例同款条件编码）。
     */
    answerAttachments: Option[Json] = None,
    /**
     * **定时任务触发行的专属卡片载荷**（schedcard 批 2026-10-29，作者令「定时任务
     * 卡片防退化 + stand 配色」）：仅 schedule 触发注入行（`injected=true` +
     * `source="schedule"`，唯一写点 = `ScheduledTaskService.triggerTask`）携带。
     * Json 形状（引擎不解释内部字段，原样落盘原样下发）：
     *   { "id": String, "name": String?, "triggerAt": Long, "repeat": String?,
     *     "referencePath": String? }
     * 前端据它把该行渲染为**定时任务专属卡片**（「定时任务」chip + 任务名 + 预定
     * 时间 + 重复小标），而不是通用绿气泡/通用注入泡。缺席即不落键 ⇒ 旧 `.ui.json`
     * 行字节形态与旧读法逐字不变（intake/header/answerOf/quote/fileChanges/
     * answerAttachments 先例同款条件编码）；旧历史行（无标记）按现状渲染不追溯。
     */
    schedule: Option[Json] = None,
    /**
     * **回合内插话行的显式标记**（tool-card-leak-on-reload 批 2026-11-02）：
     * 本行是用户在**引擎回合仍在进行中**送来的输入（作者现象：「我在回复中…
     * 刷新页面 ⇒ 完整工具执行过程摊平」）。
     *
     * WHY（数据面）：`WebSocketRoutes` 的两个普通用户帧落盘点（`dispatchUserText`
     * 与 typeless 用户帧腿）与引擎回合状态无关地无条件落一条 `User` 行；而前端
     * 回放折叠的**段边界判据**（`turnGroup.js isNonInjectedUserRow`）把「任何非注入
     * user 行」当轮起点。二者联合 ⇒ 回合中插话把同一个引擎回合劈成两段，前段
     * **零 terminal 载体** ⇒ `summarizeSegment` 平铺 ⇒ 整段工具卡裸奔。写入方在
     * 落盘时判定「此刻该会话是否 Processing」即把这条歧义一次消掉。
     *
     * 缺席即不落键（intake/header/answerOf/quote/fileChanges/answerAttachments/
     * schedule 先例同款条件编码 ⇒ 旧 `.ui.json` 行字节形态与旧读法逐字不变；
     * 解码宽松回落 None）。旧行降级策略 = 纯前端时间戳蕴含推断，见
     * `turnGroup.js midTurnInferred`（零迁移、不崩、不劣化）。
     */
    midTurn: Option[Boolean] = None,
    /**
     * **ask 会话的 Mail 续聊地址**（ask-mail 批 2026-11-16，作者令「给 ASK ·
     * INJECTED 加上地址，使编排方可通过 Mail 续聊」）：`ask:<会话id>` 形态
     * （单源 = `nebflow.core.delegate.MailAddress.AskPrefix` + 会话 id）。
     *
     * 写点 = ask handoff 注入行（`WebSocketRoutes` installAskHandoffFace 的
     * ExternalEvent metadata `askMailAddress` → `AgentActor#emitInjectedUserEvent`
     * 唯一发射点随行）；前端在该注入泡（ASK · INJECTED）的标签行渲染**可复制**
     * 地址 chip（后台代理面板 bg-task-addr 先例：面板零推导，引擎字段是唯一
     * 真源）。缺席即不落键（先例同款条件编码 ⇒ 非 ask 行与旧 `.ui.json` 行
     * 字节形态逐字不变；解码宽松回落 None）。
     */
    askAddress: Option[String] = None,
    /**
     * **多选引用快照（有序数组）**（多选引用批 2026-11-22，作者令逐字「还有支持
     * 多选引用 现在引用两个还做不到」）：与本行 `quote` 同源同形，但携带**全部**
     * 被引消息快照，顺序 = 用户选择顺序 = 前端 refs 数组顺序 = 引擎逐条注入顺序
     * （`ConsoleQuoteResolver.structured` 经 `processRefs` 的 `refs.traverse_`
     * 本来就是逐条注入，投递端零改动）。
     *
     * WHY 与 `quote` 并存而不是替换它：`quote` 是 2026-10-09 起落盘的**单条**快照
     * 键，旧前端（任意历史版本）读它渲染一块引用牌；直接把它改成数组会让旧读法
     * 整块塌成「无引用」。故：`quote` 保持「首条、原形状」逐字可用，`quotes`
     * 只在**条数 ≥ 2** 时落键（新前端优先读它、逐条渲染；旧前端忽略它、照旧渲染
     * 首条 ⇒ 降级但不丢面）。单条引用行的字节形态与旧行**逐字相同**（先例同款
     * 条件编码：absence ⇒ 不落键；编码器只在 Some 时 deepMerge 该键）。
     */
    quotes: Option[Json] = None,
    /**
     * **根收件镜像来源标记**（Mail 根收件串显修复批 2026-12-01，裁定 A）：本行是
     * `InjectedInboxMirror.mirror`（唯一写者）投递后追加写入**非收件（子代理族）**
     * 会话流的显示侧镜像副本时，携带的镜像来源 = 发射者（root）会话 id。缺席
     * （root 自身那份行 / 全部旧行）= 非镜像。前端据它与 [[User.mirror]] 渲染
     * 「根收件镜像」次级标签（引擎字段唯一真源，显示层零推导）。
     *
     * 缺席即不落键（intake/header/answerOf/quote/fileChanges/answerAttachments/
     * schedule/midTurn/askAddress/quotes 先例同款条件编码 ⇒ 旧 `.ui.json` 行字节
     * 形态与旧读法逐字不变；解码宽松回落 None）。
     */
    mirrorOf: Option[String] = None,
    /**
     * **根收件镜像种类**（与 [[User.mirrorOf]] 同批）：值 = `"root-inbox"`
     * （唯一常量源 = `InjectedInboxMirror.Marker`）。缺席 = 非镜像 ⇒ 前端无感
     * （旧行逐字节不变）；在场 = 镜像行 ⇒ 前端加「根收件镜像」标签。缺席即不落键
     * （同款条件编码先例）。
     */
    mirror: Option[String] = None
  ) extends UiMessage:
    val typeName = "user"

  end User

  case class Ai(
    text: String,
    durationMs: Option[Long] = None,
    model: Option[String] = None,
    thinking: Option[String] = None,
    timestamp: Long = 0L,
    /**
     * **轮终态显式标记**（replay-terminal 批 2026-10-28，案一「A 根治」实施，
     * 依据 `reports/20261028_113024_console-replay-compaction-audit` 案一）：本行
     * 是该轮（上一 user 行 → 下一 user 行）的**终态 ai 行**——`WebSocketRoutes`
     * 的 `done`/`agentDone` 轮终态落盘点随 durationMs 同批写入（append 直写或
     * `SessionStore.updateLastAiMeta(markTerminal=true)` 回填）。回放折叠的
     * done 判据由渲染期徽章启发式（E4：「段内存在带 `data-nf-phrase` 的时长
     * 徽章」，推导不出即整段平铺 → 裸工具卡）升级为**数据驱动**：前端
     * `turnGroup.js summarizeSegment` 改读「段内存在 terminal 行」优先；旧转录
     * 无本键 ⇒ 回落现启发式（渐进兼容，不一次性改写历史）。失败轮（error 帧
     * 不走 done 落盘点）与进行中轮（busyTail）不写本标记 ⇒ 回放维持平铺/展开
     * （09-05 排障裁定 + 瞬态语义不变）。
     *
     * 缺席即不落键（intake/header/answerOf/quote/fileChanges/answerAttachments
     * 先例同款条件编码 ⇒ 旧 `.ui.json` 行字节形态与旧读法逐字不变；解码宽松
     * 回落 None，新增可选键绝不改变任何既有行的可解析性）。
     */
    terminal: Option[Boolean] = None,
    isRoot: Option[Boolean] = None
  ) extends UiMessage:
    val typeName = "ai"

  end Ai

  case class Tool(
    label: String,
    summary: String,
    content: String = "",
    isError: Boolean = false,
    input: String = "",
    /**
     * **轮终态显式标记·工具行等价面**（卫生批 2026-10-28，回放批 §5 残余①根治）：
     * 退化全工具轮（段内零 ai 行——如 Mail 单卡委托轮）在 `done`/`agentDone` 时无
     * Ai 载体可盖 `terminal`，回填落到上一轮末条 Ai 行 ⇒ 本段无标记、回放维持平
     * 铺（裸工具卡）。本标记由 `SessionStore.markRoundTerminal` 在「段内无 Ai 行」
     * 分支盖到**段内最后一行工具行**上——折叠判据与 `Ai.terminal` 等价（前端
     * `findTerminalRow`/`exchangeComplete` 同读 data-nf-turn-terminal）。
     *
     * 失败轮（error 帧不走 done 落盘点）与进行中轮（busyTail）不写本标记 ⇒ 两
     * 形态红线不回归。缺席即不落键（Ai.terminal 先例同款条件编码 ⇒ 旧 `.ui.json`
     * 行字节形态与旧读法逐字不变；解码宽松回落 None）。
     */
    terminal: Option[Boolean] = None
  ) extends UiMessage:
    val typeName = "tool"

  end Tool

  case class Agent(
    agentId: String,
    text: String,
    /**
     * R1 数据面（2026-09-14 作者七答「footer 统一 · R1 = 带时间」）：历史行的
     * footer 时间需要**落盘的真实时间戳**（live 行传 `Date.now()`、历史行原先传 `0`
     * ⇒ 刷新后时间消失）。缺省 0 = 不落键（`.ui.json` 旧行字节形态与旧读法逐字不变）。
     */
    timestamp: Long = 0L
  ) extends UiMessage:
    val typeName = "agent"

  /**
   * 落盘的 AskUser 提问行。
   *
   * `requestId`（双开缺陷批「案 B」2026-09-21，chain-askuserdup）：提问卡在 hub 里的
   * 唯一身份，随行落盘 ⇒ 历史恢复出的卡**可 id 寻址**（重放腿按 id 替换、`askUserClosed`
   * 关卡可达、#272 取值由数据决定）。
   *
   * 改前只落 `{type, items}` ⇒ 历史卡永远无 `data-request-id`：前端既无法按 id 去重
   * （只能看「卡上有没有作答行」的 DOM 启发式，被伪造的作答行击穿），引擎也关不掉它
   * （`chat.js closeAskUserCard` 只认 `[data-request-id]`）。
   *
   * 缺席即不落键（旧 `.ui.json` 行字节形态与旧读法逐字不变；旧行 ⇒ 前端回落
   * 「按形态兜底」的去重腿，见 `chat.js sameAskCards`）。
   */
  case class AskUser(
    items: List[Json],
    requestId: Option[String] = None,
    /**
     * 附件引用（本批：AskUser 顶层可选参数 `attachments`）：仅作**人的可点击入口**，
     * 内容不进模型上下文（与 `AskItem.canvas` 同族，但挂在整次提问上）。路径已在
     * 工具调用期经 `FilePolicyPort` 校验通过，本层只搬运。
     *
     * 缺省 `None` ⇒ 旧 `.ui.json` 行解析（本文件 `case "askUser"`）与缺键载荷
     * **逐字节不变**。
     */
    attachments: Option[List[String]] = None,
    /**
     * 来源归属字段（问者/Bot 显示名、项目、节点名、delegate 批次名）：仅在场发，
     * 缺省 `None` ⇒ 旧 `.ui.json` 行字节形态不变；刷新历史重放与已回答态可保留真实 Bot/来源名称。
     */
    agentName: Option[String] = None,
    project: Option[String] = None,
    nodeName: Option[String] = None,
    ownerName: Option[String] = None
  ) extends UiMessage:
    val typeName = "askUser"

  case class Ask(
    question: String,
    answer: String,
    durationMs: Option[Long] = None,
    model: Option[String] = None,
    /**
     * R1 数据面：同 [[Agent.timestamp]] —— ask 行（问句 + 答案）历史 footer 的
     * 时间取自此字段；缺省 0 = 不落键（旧行读法不变）。
     */
    timestamp: Long = 0L
  ) extends UiMessage:
    val typeName = "ask"

  case class AskPermission(
    toolName: String,
    summary: String,
    input: String,
    sourceAgent: Option[String] = None,
    sourceSession: Option[String] = None,
    /**
     * 卡片三要素载荷（报障批 2026-11-19）：命令正文 / 为什么危险 / 作用域。
     * 缺席 = 旧行（解码回落 None，编码不落键 ⇒ 旧 `.ui.json` 行逐字节不变）；
     * 旧前端不认识本键 ⇒ 忽略（纯加法，缺省即改前形态）。
     */
    permDetail: Option[Json] = None,
    /**
     * permcard 批（2026-12-01，#3619）：随行落盘的审批请求 id —— 历史恢复出的权限卡
     * 由此可 id 寻址（重放腿按 id 替换、超时对账/点击闸按 rid 判活），与 askUser 行
     * 案 B（chain-askuserdup）同一形态。缺席 = 旧行（解码回落 None、编码不落键 ⇒
     * 旧 `.ui.json` 行逐字节不变；旧前端不认识本键 ⇒ 忽略，纯加法）。
     */
    requestId: Option[String] = None
  ) extends UiMessage:
    val typeName = "askPermission"

  case class System(content: String, i18nKey: Option[String] = None, params: Option[Json] = None) extends UiMessage:
    val typeName = "system"

  case class McpCard(
    requestId: String,
    serverId: String,
    toolName: String,
    card: Json,
    status: String = "pending",
    decision: Option[String] = None,
    finalValues: Option[Json] = None,
    diff: Option[Json] = None,
    resultSummary: Option[String] = None,
    isError: Boolean = false,
    createdAtMs: Long = 0L,
    expiresAtMs: Long = 0L,
    resolvedAtMs: Option[Long] = None
  ) extends UiMessage:
    val typeName = "mcpCard"

  /**
   * 卡片作答的**落盘行构造单点**（双开缺陷批「案 B」2026-09-21，chain-askuserdup）。
   *
   * 唯一消费者 = `WebSocketRoutes` 的 `askUserAnswer` 帧处理（落盘 + 转发 hub）。
   * 收敛成一处的理由：行的形状（text = 各 answer 槽用 '\n' join + `answerOf` 标记 +
   * timestamp）与「这是本 requestId 的作答」这一语义必须**同源**——散在调用点手写
   * 就会再次漂移出无标记的行（正是本缺陷的成因面）。
   *
   * `requestId` 为空/空白 ⇒ `answerOf = None`（缺席即不落键）：无从标记来源时宁可
   * 不标记，让前端回落邻接启发式，而不是落一个空串把「有标记」的语义也污染掉。
   *
   * `answerAttachments`（askuser-dragdrop 实施批 2026-10-19，批 #551）：随卡回传的
   * 已落盘附件清单。非空 ⇒ 行文本尾部追加「（附 N 个文件）」（行内带计数利于检索；
   * 清单本体在结构字段 `answerAttachments`，渲染层读结构不解析文本——设计稿 §3.3
   * 原口径）。空 ⇒ 与改前逐字节同形（无尾行、不落键）。
   */
  def askUserAnswer(answerText: String, requestId: String, timestamp: Long, answerAttachments: List[Json] = Nil): User =
    val rid = requestId.trim
    val text =
      if answerAttachments.isEmpty then answerText
      else answerText + "\n（附 " + answerAttachments.size + " 个文件）"
    User(
      text,
      timestamp = timestamp,
      answerOf = if rid.isEmpty then None else Some(rid),
      answerAttachments = if answerAttachments.isEmpty then None else Some(Json.fromValues(answerAttachments))
    )

  given Encoder[UiMessage] = Encoder.instance {
    case m: User =>
      val base = Json.obj("type" -> "user".asJson, "text" -> m.text.asJson, "attachments" -> m.attachments.asJson)
      val withTs = if m.timestamp > 0 then base.deepMerge(Json.obj("timestamp" -> m.timestamp.asJson)) else base
      val withInj = if m.injected then withTs.deepMerge(Json.obj("injected" -> true.asJson)) else withTs
      val withSrc = m.source.fold(withInj)(s => withInj.deepMerge(Json.obj("source" -> s.asJson)))
      val withEt = m.eventType.fold(withSrc)(et => withSrc.deepMerge(Json.obj("eventType" -> et.asJson)))
      val withSender = m.sender.fold(withEt)(s => withEt.deepMerge(Json.obj("sender" -> s.asJson)))
      val withTeam = m.senderTeam.fold(withSender)(t => withSender.deepMerge(Json.obj("senderTeam" -> t.asJson)))
      val withDelivery = m.delivery.fold(withTeam)(d => withTeam.deepMerge(Json.obj("delivery" -> d.asJson)))
      // mailbadge 批（2026-09-13，选项 C）：可选判别字段——缺席即不落键
      // （旧 .ui.json 行的字节形态与旧读法逐字不变）。
      val withIntake = m.intake.fold(withDelivery)(i => withDelivery.deepMerge(Json.obj("intake" -> i.asJson)))
      // 气泡四段式统一批（2026-09-15）：**已渲染**的四段式 header（引擎单一来源，
      // `NotificationHeader`）随行落盘 ⇒ 历史恢复路径与 live 帧逐字渲染同一串，
      // 前端不再二次拼接。缺席即不落键（旧 .ui.json 行字节形态逐字不变；
      // 旧行由前端 `injectedSourceLabel` 回落渲染）。
      val withHeader = m.header.fold(withIntake)(h => withIntake.deepMerge(Json.obj("header" -> h.asJson)))
      // 双开缺陷批「案 B」（2026-09-21，chain-askuserdup）：作答行的显式来源标记 ——
      // 本行是某个 requestId 卡的作答记录。缺席即不落键（旧 .ui.json 行的字节形态与
      // 旧读法逐字不变；旧行 ⇒ 前端回落「未作答」）。
      val withAnswerOf = m.answerOf.fold(withHeader)(r => withHeader.deepMerge(Json.obj("answerOf" -> r.asJson)))
      // quote-message 一期（2026-10-09，spec §3.3）：消息引用快照 —— 缺席即不落键
      // ⇒ 无引用行与旧字节形态逐字相同。
      val withQuote = m.quote.fold(withAnswerOf)(q => withAnswerOf.deepMerge(Json.obj("quote" -> q)))
      // 多选引用批（2026-11-22）：全量有序快照数组 —— 缺席即不落键（单条引用行 /
      // 旧行字节形态逐字不变）。
      val withQuotes = m.quotes.fold(withQuote)(qs => withQuote.deepMerge(Json.obj("quotes" -> qs)))
      // file-diff → 委托结果行（bug #58 修 2026-10-09）：diff 载荷缺席即不落键
      // ⇒ 非 delegate 行与旧字节形态逐字相同。
      val withFileChanges = m.fileChanges.fold(withQuotes)(fc => withQuotes.deepMerge(Json.obj("fileChanges" -> fc)))
      // askuser-dragdrop 实施批（2026-10-19，批 #551）：随卡回传的答复附件清单——
      // 缺席即不落键（既有行字节形态逐字不变）。
      val withAnswerAtts =
        m.answerAttachments.fold(withFileChanges)(a => withFileChanges.deepMerge(Json.obj("answerAttachments" -> a)))
      // schedcard 批（2026-10-29）：定时任务卡片载荷——缺席即不落键
      // ⇒ 非 schedule 行与旧字节形态逐字相同。
      val withSchedule = m.schedule.fold(withAnswerAtts)(s => withAnswerAtts.deepMerge(Json.obj("schedule" -> s)))
      // tool-card-leak-on-reload 批（2026-11-02）：回合内插话标记——只在 Some(true)
      // 落键（缺席即不落键 ⇒ 普通用户行与旧字节形态逐字相同）。
      val withMidTurn =
        if m.midTurn.contains(true) then withSchedule.deepMerge(Json.obj("midTurn" -> true.asJson)) else withSchedule
      // ask-mail 批（2026-11-16）：ask 会话的 Mail 续聊地址——缺席即不落键
      // ⇒ 非 ask 行与旧字节形态逐字相同。
      val withAskAddress =
        m.askAddress.fold(withMidTurn)(a => withMidTurn.deepMerge(Json.obj("askAddress" -> a.asJson)))
      // Mail 根收件串显修复批（2026-12-01，裁定 A）：根收件镜像标记——唯一写者 =
      // InjectedInboxMirror 镜像腿（非收件会话流的显示侧副本）。缺席即不落键
      // ⇒ root 自身行与全部旧行字节形态逐字不变。
      val withMirrorOf =
        m.mirrorOf.fold(withAskAddress)(o => withAskAddress.deepMerge(Json.obj("mirrorOf" -> o.asJson)))
      m.mirror.fold(withMirrorOf)(k => withMirrorOf.deepMerge(Json.obj("mirror" -> k.asJson)))
    case m: Ai =>
      val base = Json.obj("type" -> "ai".asJson, "text" -> m.text.asJson)
      val withDur = m.durationMs.fold(base)(d => base.deepMerge(Json.obj("durationMs" -> d.asJson)))
      val withModel = m.model.fold(withDur)(mod => withDur.deepMerge(Json.obj("model" -> mod.asJson)))
      val withThinking = m.thinking.fold(withModel)(th => withModel.deepMerge(Json.obj("thinking" -> th.asJson)))
      val withTs =
        if m.timestamp > 0 then withThinking.deepMerge(Json.obj("timestamp" -> m.timestamp.asJson)) else withThinking
      // replay-terminal 批（2026-10-28）：轮终态标记——只在 Some(true) 落键
      // （缺席即不落键 ⇒ 无标记行与旧字节形态逐字相同）。
      val withTerminal =
        if m.terminal.contains(true) then withTs.deepMerge(Json.obj("terminal" -> true.asJson)) else withTs
      m.isRoot.fold(withTerminal)(root => withTerminal.deepMerge(Json.obj("isRoot" -> root.asJson)))
    case m: Tool =>
      val base = Json.obj(
        "type" -> "tool".asJson,
        "label" -> m.label.asJson,
        "summary" -> m.summary.asJson,
        "content" -> m.content.asJson,
        "isError" -> m.isError.asJson,
        "input" -> m.input.asJson
      )
      // 卫生批（2026-10-28）：工具行等价终态标记——只在 Some(true) 落键
      // （缺席即不落键 ⇒ 无标记行与旧字节形态逐字相同）。
      if m.terminal.contains(true) then base.deepMerge(Json.obj("terminal" -> true.asJson)) else base
    case m: Agent =>
      val base = Json.obj("type" -> "agent".asJson, "agentId" -> m.agentId.asJson, "text" -> m.text.asJson)
      // R1：timestamp 缺席即不落键（与 User/Ai 同款条件编码 ⇒ 旧 .ui.json 行不变）。
      if m.timestamp > 0 then base.deepMerge(Json.obj("timestamp" -> m.timestamp.asJson)) else base
    case m: AskUser =>
      // 案 B：requestId 随行落盘（历史卡可 id 寻址）。缺席即不落键 ⇒ 旧行形态逐字不变。
      val base = Json.obj("type" -> "askUser".asJson, "items" -> m.items.asJson)
      val withRid = m.requestId.filter(_.nonEmpty).fold(base)(r => base.deepMerge(Json.obj("requestId" -> r.asJson)))
      // 附件「仅在场发」：缺席即不落键 ⇒ 无附件载荷与既有形态逐字节相等。
      val withAtts =
        m.attachments.filter(_.nonEmpty).fold(withRid)(a => withRid.deepMerge(Json.obj("attachments" -> a.asJson)))
      val withAgent = m.agentName
        .map(_.trim)
        .filter(_.nonEmpty)
        .fold(withAtts)(n => withAtts.deepMerge(Json.obj("agentName" -> n.asJson)))
      val withProj = m.project
        .map(_.trim)
        .filter(_.nonEmpty)
        .fold(withAgent)(p => withAgent.deepMerge(Json.obj("project" -> p.asJson)))
      val withNode = m.nodeName
        .map(_.trim)
        .filter(_.nonEmpty)
        .fold(withProj)(nn => withProj.deepMerge(Json.obj("nodeName" -> nn.asJson)))
      m.ownerName
        .map(_.trim)
        .filter(_.nonEmpty)
        .fold(withNode)(on => withNode.deepMerge(Json.obj("ownerName" -> on.asJson)))
    case m: Ask =>
      val base = Json.obj("type" -> "ask".asJson, "question" -> m.question.asJson, "answer" -> m.answer.asJson)
      val withDur = m.durationMs.fold(base)(d => base.deepMerge(Json.obj("durationMs" -> d.asJson)))
      val withModel = m.model.fold(withDur)(mod => withDur.deepMerge(Json.obj("model" -> mod.asJson)))
      if m.timestamp > 0 then withModel.deepMerge(Json.obj("timestamp" -> m.timestamp.asJson)) else withModel
    case m: AskPermission =>
      val base = Json.obj(
        "type" -> "askPermission".asJson,
        "toolName" -> m.toolName.asJson,
        "summary" -> m.summary.asJson,
        "input" -> m.input.asJson
      )
      val withSource = m.sourceAgent.fold(base)(sa => base.deepMerge(Json.obj("sourceAgent" -> sa.asJson)))
      val withSession =
        m.sourceSession.fold(withSource)(ss => withSource.deepMerge(Json.obj("sourceSession" -> ss.asJson)))
      // permDetail：缺席即不落键（与 answerOf/quote 同款兼容纪律 ⇒ 旧行形态零变化）。
      val withDetail = m.permDetail.fold(withSession)(d => withSession.deepMerge(Json.obj("permDetail" -> d)))
      // requestId（permcard 批 2026-12-01，#3619）：缺席即不落键 ⇒ 旧行形态零变化。
      m.requestId.fold(withDetail)(r => withDetail.deepMerge(Json.obj("requestId" -> r.asJson)))
    case m: System =>
      val base = Json.obj("type" -> "system".asJson, "content" -> m.content.asJson)
      val withKey = m.i18nKey.fold(base)(k => base.deepMerge(Json.obj("i18nKey" -> k.asJson)))
      m.params.fold(withKey)(p => withKey.deepMerge(Json.obj("params" -> p)))
    case m: McpCard =>
      val base = JsonObject(
        "type" -> "mcpCard".asJson,
        "requestId" -> m.requestId.asJson,
        "serverId" -> m.serverId.asJson,
        "toolName" -> m.toolName.asJson,
        "card" -> m.card,
        "status" -> m.status.asJson,
        "isError" -> m.isError.asJson,
        "createdAtMs" -> m.createdAtMs.asJson,
        "expiresAtMs" -> m.expiresAtMs.asJson
      )
      val withDec = m.decision.fold(base)(d => base.add("decision", d.asJson))
      val withFv = m.finalValues.fold(withDec)(fv => withDec.add("finalValues", fv))
      val withDiff = m.diff.fold(withFv)(df => withFv.add("diff", df))
      val withRes = m.resultSummary.fold(withDiff)(r => withDiff.add("resultSummary", r.asJson))
      val withResolved = m.resolvedAtMs.fold(withRes)(t => withRes.add("resolvedAtMs", t.asJson))
      Json.fromJsonObject(withResolved)
  }

  given Decoder[UiMessage] = Decoder.instance { cursor =>
    cursor.downField("type").as[String].flatMap {
      case "user" =>
        for
          text <- cursor.downField("text").as[String]
          atts <- cursor.downField("attachments").as[Option[List[Json]]]
          injected <- cursor.downField("injected").as[Option[Boolean]]
          timestamp <- cursor.downField("timestamp").as[Option[Long]]
          source <- cursor.downField("source").as[Option[String]]
          eventType <- cursor.downField("eventType").as[Option[String]]
          sender <- cursor.downField("sender").as[Option[String]]
          senderTeam <- cursor.downField("senderTeam").as[Option[String]]
          delivery <- cursor.downField("delivery").as[Option[String]]
          intake <- cursor.downField("intake").as[Option[String]]
          header <- cursor.downField("header").as[Option[String]]
          // 案 B：作答行来源标记（旧行缺席 ⇒ None ⇒ 前端回落「未作答」）
          answerOf <- cursor.downField("answerOf").as[Option[String]]
          // quote-message 一期：消息引用快照（旧行无本键 ⇒ None；形态不合同样回落
          // None —— 新增可选键绝不改变任何既有行的可解析性）
          quote <- cursor.downField("quote").as[Option[Json]]
          // 多选引用批（2026-11-22）：全量有序快照数组（旧行无本键 ⇒ None，同上
          // 兼容纪律 —— 新增可选键绝不改变任何既有行的可解析性）
          quotes <- cursor.downField("quotes").as[Option[Json]]
          // file-diff → 委托结果行：diff 载荷（旧行无本键 ⇒ None，同上兼容纪律）
          fileChanges <- cursor.downField("fileChanges").as[Option[Json]]
          // askuser-dragdrop 实施批（2026-10-19，批 #551）：随卡回传的答复附件清单
          // （旧行无本键 ⇒ None，同上兼容纪律）
          answerAttachments <- cursor.downField("answerAttachments").as[Option[Json]]
          // schedcard 批（2026-10-29）：定时任务卡片载荷（旧行无本键 ⇒ None，
          // 同上兼容纪律——宽松透传，新增可选键绝不改变任何既有行的可解析性）
          schedule <- cursor.downField("schedule").as[Option[Json]]
          // tool-card-leak-on-reload 批（2026-11-02）：回合内插话标记（旧行无本键
          // ⇒ None；形态不合同样回落 None —— 宽松透传，新增可选键绝不改变任何
          // 既有行的可解析性）
          midTurn <- cursor.downField("midTurn").as[Option[Boolean]]
          // ask-mail 批（2026-11-16）：ask 会话的 Mail 续聊地址（旧行无本键 ⇒ None，
          // 同上兼容纪律）
          askAddress <- cursor.downField("askAddress").as[Option[String]]
          // Mail 根收件串显修复批（2026-12-01，裁定 A）：根收件镜像标记（旧行无本键
          // ⇒ None；形态不合同样回落 None —— 宽松透传，新增可选键绝不改变任何既有行
          // 的可解析性）
          mirrorOf <- cursor.downField("mirrorOf").as[Option[String]]
          mirror <- cursor.downField("mirror").as[Option[String]]
        yield User(
          text,
          atts.getOrElse(Nil),
          injected.getOrElse(false),
          timestamp.getOrElse(0L),
          source,
          eventType,
          sender,
          senderTeam,
          delivery,
          intake,
          header,
          answerOf.filter(_.nonEmpty),
          quote,
          fileChanges,
          answerAttachments,
          schedule,
          midTurn,
          askAddress.filter(_.nonEmpty),
          quotes,
          mirrorOf.filter(_.nonEmpty),
          mirror
        )
      case "ai" =>
        for
          text <- cursor.downField("text").as[String]
          durationMs <- cursor.downField("durationMs").as[Option[Long]]
          model <- cursor.downField("model").as[Option[String]]
          thinking <- cursor.downField("thinking").as[Option[String]]
          timestamp <- cursor.downField("timestamp").as[Option[Long]]
          // replay-terminal 批：轮终态标记（旧行无本键 ⇒ None；形态不合同样回落
          // None —— 宽松透传，新增可选键绝不改变任何既有行的可解析性）
          terminal <- cursor.downField("terminal").as[Option[Boolean]]
          isRoot <- cursor.downField("isRoot").as[Option[Boolean]]
        yield Ai(text, durationMs, model, thinking, timestamp.getOrElse(0L), terminal, isRoot)
      case "tool" =>
        for
          label <- cursor.downField("label").as[String]
          summary <- cursor.downField("summary").as[String]
          content <- cursor.downField("content").as[Option[String]]
          isError <- cursor.downField("isError").as[Option[Boolean]]
          input <- cursor.downField("input").as[Option[String]]
          // 卫生批：工具行等价终态标记（旧行无本键 ⇒ None；形态不合同样回落
          // None —— 宽松透传，新增可选键绝不改变任何既有行的可解析性）
          terminal <- cursor.downField("terminal").as[Option[Boolean]]
        yield Tool(
          label,
          summary,
          content.getOrElse(""),
          isError.getOrElse(false),
          input.getOrElse(""),
          terminal
        )
      case "agent" =>
        for
          agentId <- cursor.downField("agentId").as[String]
          text <- cursor.downField("text").as[String]
          timestamp <- cursor.downField("timestamp").as[Option[Long]] // R1：旧行缺席 ⇒ 0
        yield Agent(agentId, text, timestamp.getOrElse(0L))
      case "askUser" =>
        for
          items <- cursor.downField("items").as[List[Json]]
          // 案 B：旧行无 requestId ⇒ None（前端回落形态兜底，不强求 id）
          requestId <- cursor.downField("requestId").as[Option[String]]
        yield AskUser(
          items,
          requestId.filter(_.nonEmpty),
          // 附件：旧行无本键 ⇒ None；形态不合（非字符串数组）同样回落 None —— 宽松
          // 透传：新增可选键绝不改变任何既有行的可解析性（R8 缓解）。
          cursor.downField("attachments").as[Option[List[String]]].toOption.flatten.filter(_.nonEmpty),
          cursor.downField("agentName").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty),
          cursor.downField("project").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty),
          cursor.downField("nodeName").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty),
          cursor.downField("ownerName").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
        )
      case "ask" =>
        for
          question <- cursor.downField("question").as[String]
          answer <- cursor.downField("answer").as[String]
          durationMs <- cursor.downField("durationMs").as[Option[Long]]
          model <- cursor.downField("model").as[Option[String]]
          timestamp <- cursor.downField("timestamp").as[Option[Long]] // R1：旧行缺席 ⇒ 0
        yield Ask(question, answer, durationMs, model, timestamp.getOrElse(0L))
      case "askPermission" =>
        for
          toolName <- cursor.downField("toolName").as[String]
          summary <- cursor.downField("summary").as[String]
          input <- cursor.downField("input").as[String]
          sourceAgent <- cursor.downField("sourceAgent").as[Option[String]]
          sourceSession <- cursor.downField("sourceSession").as[Option[String]]
          // 三要素载荷：旧行无本键 ⇒ None；形态不合同样回落 None（宽松透传）
          permDetail <- cursor.downField("permDetail").as[Option[Json]]
          // requestId（permcard 批 2026-12-01，#3619）：旧行无本键 ⇒ None。
          requestId <- cursor.downField("requestId").as[Option[String]]
        yield AskPermission(toolName, summary, input, sourceAgent, sourceSession, permDetail, requestId)
      case "system" =>
        for
          content <- cursor.downField("content").as[String]
          i18nKey <- cursor.downField("i18nKey").as[Option[String]]
          params <- cursor.downField("params").as[Option[Json]]
        yield System(content, i18nKey, params)
      case "mcpCard" =>
        for
          requestId <- cursor.downField("requestId").as[String]
          serverId <- cursor.downField("serverId").as[String]
          toolName <- cursor.downField("toolName").as[String]
          card <- cursor.downField("card").as[Json]
          status <- cursor.downField("status").as[Option[String]]
          decision <- cursor.downField("decision").as[Option[String]]
          finalValues <- cursor.downField("finalValues").as[Option[Json]]
          diff <- cursor.downField("diff").as[Option[Json]]
          resultSummary <- cursor.downField("resultSummary").as[Option[String]]
          isError <- cursor.downField("isError").as[Option[Boolean]]
          createdAtMs <- cursor.downField("createdAtMs").as[Option[Long]]
          expiresAtMs <- cursor.downField("expiresAtMs").as[Option[Long]]
          resolvedAtMs <- cursor.downField("resolvedAtMs").as[Option[Long]]
        yield McpCard(
          requestId = requestId,
          serverId = serverId,
          toolName = toolName,
          card = card,
          status = status.getOrElse("pending"),
          decision = decision,
          finalValues = finalValues,
          diff = diff,
          resultSummary = resultSummary,
          isError = isError.getOrElse(false),
          createdAtMs = createdAtMs.getOrElse(0L),
          expiresAtMs = expiresAtMs.getOrElse(0L),
          resolvedAtMs = resolvedAtMs
        )
      case other => Left(DecodingFailure(s"Unknown UiMessage type: $other", cursor.history))
    }
  }
end UiMessage
