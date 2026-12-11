/* 从 WebSocketRoutes 迁出(行为保持重构,2026-09-24)。 */
package nebflow.gateway

import cats.effect.std.{Dispatcher, Queue}
import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import fs2.{Pipe, Stream}
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.{ActorSystem as RootActorSystem, *}
import nebflow.agent.*
import nebflow.core.*
import nebflow.core.entity.EntityLoader
import nebflow.core.mcp.McpManager
import nebflow.core.project.{CancelSource as ChainCancelSource, *}
import nebflow.core.schedule.FreezeSchedule.given
import nebflow.core.skill.SkillService
import nebflow.core.tools.{ToolContext, ToolRegistry}
import nebflow.gateway.NfFilePolicy.*
import nebflow.gateway.WsDispatch.{inboundEnvelope, parsedJson}
import nebflow.llm.*
import nebflow.neblink.core.*
import nebflow.neblink.sync.*
import nebflow.service.*
import nebflow.shared.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame

import scala.concurrent.duration.*
import scala.io.Source

/** 会话与聊天域(sessions/chat):会话 CRUD、输入/命令、智能体回合控制与历史。 */
private[gateway] object WsSessionChatHandlers:

  /**
   * 历史分页单页上限（**刀三·爆炸保护，不是流量控制**）。
   *
   * 理由（为何夹在 500）：单页历史远超一屏可视条数即无意义——`limit` 由客户端
   * 传入，一个形如 `100000` 的荒谬值只会让整段历史被一次性序列化进**单个 WS
   * 文本帧**（服务端读盘 + JSON 编码 + 帧传输 + 前端解析四处同时被拉爆）。500
   * = 可视区（约 20 条）的 25 倍，对「翻页定位」绰绰有余，对爆炸毫无让步。
   *
   * 口径边界：**默认值 50 不变**（常规前端行为逐字节不变），只夹**上界**；
   * `≤0` / 非数一律回落默认 50（客户端传坏值不惩罚，也不放大）。这是单帧
   * 载荷大小的硬上界，不涉及任何 TTL / 丢弃 / 常态限流。
   */
  private[gateway] val MaxHistoryPage = 500

  /** 历史分页默认单页条数（今日行为，未改动）。 */
  private[gateway] val DefaultHistoryPage = 50

  /**
   * Portal / 中继 WS 单帧上限保护（PortalTunnelBridge.MaxWsMessageBytes = 4 MiB）：
   * 1) `DefaultHistoryMaxBytes`：未传或超限的 `maxBytes` 夹在 2 MiB，避免多条消息合帧超 4 MiB；
   * 2) `MaxHistorySingleMessageBytes`：单条消息 JSON 超过 1 MiB 时仅对 WS 投影裁剪重字段
   *    （先剥离 `fileChanges.files[].diff/patch/content/before/after/hunks`，仍超则截断超长文本字段），
   *    磁盘 `.ui.json` 保持完整；
   * 3) `MaxHistoryPageFrameBytes`：整页 `historyPage` 消息数组总字节兜底 ≤ 3 MiB，确保经过
   *    `PortalWsMessageAssembler` 时绝不触发 `1009 message-too-large` 断连重连。
   */
  private[gateway] val DefaultHistoryMaxBytes: Int = 2 * 1024 * 1024
  private[gateway] val MaxHistorySingleMessageBytes: Int = 1024 * 1024
  private[gateway] val MaxHistoryPageFrameBytes: Int = 3 * 1024 * 1024

  private val TruncatableTextFields = List("output", "text", "thinking", "content", "result", "error", "input")
  private val WsTruncateSuffix = "\n… [truncated for WebSocket frame size]"

  private[gateway] def effectiveWsCaps(effectiveMaxBytes: Int): (Int, Int) =
    val singleCap = math.min(MaxHistorySingleMessageBytes, math.max(32 * 1024, effectiveMaxBytes))
    val frameCap = math.min(MaxHistoryPageFrameBytes, math.max(64 * 1024, effectiveMaxBytes + 32 * 1024))
    (singleCap, frameCap)

  private def jsonUtf8Bytes(j: Json): Int =
    j.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length

  private def compactFileChangesJson(fc: Json, maxBytes: Int): Json =
    val lightweight = FileChangesProjection.toLightweightSummary(fc)
    if jsonUtf8Bytes(lightweight) <= maxBytes then lightweight
    else
      lightweight.asObject match
        case None => lightweight
        case Some(obj) =>
          val fileCount = obj("files").flatMap(_.asArray).map(_.size).getOrElse(0)
          Json.obj(
            "truncated" -> Json.True,
            "diffOmitted" -> Json.True,
            "fileCount" -> fileCount.asJson
          )

  private def truncateUtf8Prefix(s: String, maxBytes: Int): String =
    if maxBytes <= 0 then ""
    else
      val bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8)
      if bytes.length <= maxBytes then s
      else
        var end = maxBytes
        // Avoid splitting a multi-byte UTF-8 sequence (continuation bytes 10xxxxxx)
        while end > 0 && (bytes(end) & 0xc0) == 0x80 do end -= 1
        new String(bytes, 0, end, java.nio.charset.StandardCharsets.UTF_8)

  private[gateway] def compactOversizedMessageJson(
    j: Json,
    maxBytes: Int = MaxHistorySingleMessageBytes
  ): Json =
    // Always strip heavy diff payloads from fileChanges on WS frames (loaded on demand via HTTP GET).
    val projected = j.asObject match
      case Some(obj) if obj.contains("fileChanges") =>
        val fc = obj("fileChanges").getOrElse(Json.Null)
        Json.fromJsonObject(obj.add("fileChanges", FileChangesProjection.toLightweightSummary(fc)))
      case _ => j
    if jsonUtf8Bytes(projected) <= maxBytes then projected
    else
      val afterFc = projected.asObject match
        case Some(obj) if obj.contains("fileChanges") =>
          val fc = obj("fileChanges").getOrElse(Json.Null)
          val compactedFc = compactFileChangesJson(fc, math.max(1024, maxBytes / 4))
          Json.fromJsonObject(obj.add("fileChanges", compactedFc))
        case _ => projected
      if jsonUtf8Bytes(afterFc) <= maxBytes then afterFc
      else
        afterFc.asObject match
          case None => afterFc
          case Some(initialObj) =>
            var cur = initialObj
            var curSize = jsonUtf8Bytes(Json.fromJsonObject(cur))
            for field <- TruncatableTextFields if curSize > maxBytes do
              cur(field).flatMap(_.asString).foreach { str =>
                val excess = curSize - maxBytes
                val strBytes = str.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                val suffixBytes = WsTruncateSuffix.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                val targetBytes = math.max(0, strBytes - excess - suffixBytes - 64)
                if targetBytes < strBytes then
                  val truncated = truncateUtf8Prefix(str, targetBytes) + WsTruncateSuffix
                  cur = cur.add(field, Json.fromString(truncated))
                  curSize = jsonUtf8Bytes(Json.fromJsonObject(cur))
              }
            Json.fromJsonObject(cur)

  private[gateway] def compactHistoryMessagesForWs(
    msgs: List[UiMessage],
    offset: Int,
    maxSingleMsgBytes: Int = MaxHistorySingleMessageBytes,
    maxFrameBytes: Int = MaxHistoryPageFrameBytes
  ): (List[Json], List[UiMessage], Int) =
    val compacted = msgs.map(m => compactOversizedMessageJson(m.asJson, maxSingleMsgBytes))
    val sizes = compacted.map(jsonUtf8Bytes)
    // Keep as many trailing (newest) messages as fit in maxFrameBytes, always keeping at least 1
    var totalBytes = 0
    var keepFrom = compacted.size
    var i = compacted.size - 1
    var stop = false
    while i >= 0 && !stop do
      val sz = sizes(i)
      if i == compacted.size - 1 || totalBytes + sz <= maxFrameBytes then
        totalBytes += sz
        keepFrom = i
        i -= 1
      else stop = true
    if keepFrom == 0 || compacted.isEmpty then (compacted, msgs, offset)
    else (compacted.drop(keepFrom), msgs.drop(keepFrom), offset + keepFrom)

  /**
   * `limit` 入参归一：`None`/坏值/`≤0` → [[DefaultHistoryPage]]；超上界 → [[MaxHistoryPage]]。
   * 纯函数（无 IO、无状态），入口级验红可直接钉 [[MaxHistoryPage]] 这条边。
   */
  private[gateway] def clampHistoryLimit(raw: Option[Int]): Int =
    raw match
      case None => DefaultHistoryPage
      case Some(n) if n <= 0 => DefaultHistoryPage
      case Some(n) => math.min(n, MaxHistoryPage)

  private[gateway] val handlers: Map[String, WsDispatch.WsHandler] = Map(
    "askUserAnswer" -> handleAskUserAnswer,
    "askUserCancel" -> handleAskUserCancel,
    "permissionAnswer" -> handlePermissionAnswer,
    "mcpCardAction" -> handleMcpCardAction,
    "interrupt" -> handleInterrupt,
    "restartAgent" -> handleRestartAgent,
    "cancelAgent" -> handleCancelAgent,
    "chainCancel" -> handleChainCancel,
    "parentRestart" -> handleParentRestart,
    // 错误冻结批（2026-11-01）：冻结 delegate 的显式唤醒动作（面板「唤醒」按钮 /
    // 详情卡入口）——同 id 续原上下文，绝不新建会话。
    "delegateWake" -> handleDelegateWake,
    // frozen-auto-wake 批（2026-12-01）：面板「唤醒全部（模型不可用）」批量钮——
    // 同一错峰队列（FrozenAutoWake），只动 model-unavailable 冻结，逐会话结果走既有帧。
    "delegateWakeAll" -> handleDelegateWakeAll,
    "immediateInput" -> handleImmediateInput,
    "userMessage" -> handleUserMessage,
    "command" -> handleCommand,
    "recallMessage" -> handleRecallMessage,
    "switchSession" -> handleSwitchSession,
    "createSession" -> handleCreateSession,
    "deleteSession" -> handleDeleteSession,
    "batchDeleteSessions" -> handleBatchDeleteSessions,
    "renameSession" -> handleRenameSession,
    "getActiveAgents" -> handleGetActiveAgents,
    "getSessionBusy" -> handleGetSessionBusy,
    "getHeldReceipts" -> handleGetHeldReceipts,
    "getHistory" -> handleGetHistory,
    "locateHistoryAnchor" -> handleLocateHistoryAnchor,
    "listAgents" -> handleListAgents,
    "listAgentSessions" -> handleListAgentSessions,
    "listSessions" -> handleListSessions,
    "createAgentSession" -> handleCreateAgentSession
  )

  private def handleAskUserAnswer(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val hc = json.hcursor
    // 未走信封助手:sessionId 与 answers 组成 Either 元组匹配(分支语义逐处保持),非单值空串回退同形,保持原样(2026-09-24)
    (hc.downField("answers").as[List[String]], hc.downField("sessionId").as[String]) match
      case (Right(answers), Right(askSessionId)) =>
        val requestId = hc.downField("requestId").as[String].toOption.getOrElse("")
        // askuser-dragdrop 实施批（2026-10-19，批 #551）：随作答回传的**已落盘附件**
        // （上传端点 `/api/askuser/attachments` 的响应记录，逐键解析向后兼容——缺键
        // 即旧行为逐字节不变）。
        val attachmentsJson = hc.downField("attachments").as[List[Json]].toOption.getOrElse(Nil)
        // askuser-secret 批（2026-10-08，规格 §2「唯一新闸口」）：先问 hub 该卡是否
        // 携 secret 型题——无（旧卡 / 无 requestId / hub 未装配 / 查询失败）⇒ 与
        // 改前**逐字节同路径**；有 ⇒ 秘密槽分流（值落 sink、.ui.json 落脱敏行、
        // hub 载荷带 stored 回执），见 [[handleSecretAwareAnswer]]。
        secretSlotsFor(sharedResources, requestId).flatMap {
          case specs if specs.nonEmpty && attachmentsJson.nonEmpty =>
            // 修正② fail-closed（纵深防御）：secret 卡的作答**永不**接受附件——
            // 前端对 secret 卡本就无附件入口，此闸只服务伪造/越权客户端。整帧
            // 拒收：不落盘、不进 hub（卡保留，可刷新后重新作答）。
            rejectAttachFrame(
              wsSend,
              askSessionId,
              requestId,
              "ASKUSER_ATTACH_SECRET_CARD",
              "secret questions never accept attachments"
            )
          case Nil =>
            validateAnswerAttachments(askSessionId, requestId, attachmentsJson).flatMap {
              case Some((code, detail)) => rejectAttachFrame(wsSend, askSessionId, requestId, code, detail)
              case None =>
                // 案 B（双开缺陷批 2026-09-21，chain-askuserdup）作答行单一构造点逐字
                // 保留：秘密题缺席的卡与改前同形（answers-only 载荷、原样行文本）；
                // 附件在场 ⇒ 行带附件清单（本批），载荷带 attachments 键。
                //
                // 作答落库归属批（2026-11-03）：落点不再恒为帧内 sessionId —— 子代理 /
                // 项目节点 / 内核提问（`AskOrigin.isSelfAsk=false`）的作答**全文只落
                // 提问会话**，根会话只留一条不含内容的代答痕迹行（用户报障：回答后台
                // 智能体的问题，全文变成根会话流里的一条「被记录的消息」）。裁决单点 =
                // [[AskAnswerPlacement]]；归属读数 = hub 只读查询（槽位已消费 ⇒ None ⇒
                // 回落改前路径，逐字不变）。
                val answerText = answers.mkString("\n")
                AskAnswerPlacement.originOf(sharedResources, requestId).flatMap { origin =>
                  val plan = AskAnswerPlacement.plan(
                    origin,
                    askSessionId,
                    answerText,
                    requestId,
                    System.currentTimeMillis(),
                    attachmentsJson
                  )
                  AskAnswerPlacement.persist(sessionStore, requestId, plan)
                } *>
                  markAnswered(askSessionId, requestId, attachmentsJson) *>
                  forwardInteractionAnswer(
                    requestId,
                    askSessionId,
                    io.circe.Json.obj("answers" -> answers.asJson) deepMerge
                      (if attachmentsJson.isEmpty then io.circe.Json.obj()
                       else io.circe.Json.obj("attachments" -> attachmentsJson.asJson))
                  )
            }
          case specs => handleSecretAwareAnswer(ctx, answers, hc, requestId, askSessionId, specs)
        }
      case _ => IO.unit
    end match
  end handleAskUserAnswer

  private def handleMcpCardAction(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val hc = json.hcursor
    (
      hc.downField("requestId").as[String],
      hc.downField("sessionId").as[String],
      hc.downField("decision").as[String]
    ) match
      case (Right(requestId), Right(cardSessionId), Right(decision)) =>
        // Never trust client-submitted diff; only read finalValues map.
        val submittedValues = hc.downField("finalValues").as[Map[String, Json]].getOrElse(Map.empty)
        sharedResources.mcpCardStore
          .submitUserAction(requestId.trim, cardSessionId.trim, decision.trim, submittedValues)
          .flatMap {
            case Left(err) =>
              wsSend(
                Json.obj(
                  "type" -> "mcpCardActionResult".asJson,
                  "ok" -> false.asJson,
                  "requestId" -> requestId.asJson,
                  "sessionId" -> cardSessionId.asJson,
                  "error" -> err.asJson
                )
              )
            case Right(outcome) =>
              // 作者裁定③（插件协议修复批 2026-12-03）：结果没有活的模型消费者时必须留
              // 一条系统记录让模型下一轮知情——引擎重启后确认（原 waiter 随进程消失），
              // 以及「回合已被中断、用户仍确认并执行」都在此收口。执行失败同样留痕
              // （②）：模型要能读到「人点了确认，但插件执行失败」。
              val unconsumedRecord =
                if outcome.unconsumed then
                  val verb = outcome.record.status match
                    case "failed" => "执行失败"
                    case "cancelled" => "取消"
                    case _ => "确认"
                  sessionStore.appendUiMessages(
                    outcome.record.sessionId,
                    List(
                      UiMessage.System(
                        s"卡片「${outcome.record.card.title}」已$verb：${outcome.resultText}"
                      )
                    )
                  ) *> sessionStore.flushPendingUiWrites
                else IO.unit
              unconsumedRecord *>
                wsSend(
                  Json.obj(
                    "type" -> "mcpCardActionResult".asJson,
                    "ok" -> true.asJson,
                    "requestId" -> requestId.asJson,
                    "sessionId" -> cardSessionId.asJson,
                    "status" -> outcome.record.status.asJson,
                    "resultSummary" -> outcome.resultText.asJson
                  )
                )
          }
      case _ =>
        wsSend(
          Json.obj(
            "type" -> "mcpCardActionResult".asJson,
            "ok" -> false.asJson,
            "error" -> "Missing required fields: requestId, sessionId, decision".asJson
          )
        )
    end match
  end handleMcpCardAction

  /**
   * askuser-dragdrop 实施批（2026-10-19，批 #551）：答案侧**提交时终验**（设计稿
   * §3.3，对齐出向面 `validateAttachments` 的反向）。逐条 fail-closed：
   *   ① 计数 ≤ `AttachContract.MaxAttachmentsPerMessage`；
   *   ② 每条 path 必须真实存在、是普通文件；
   *   ③ realpath 必须落在 `<dataRoot>/uploads/<askSessionId>/ask-<requestId>/` 前缀内
   *      （路径逃逸 = 拒收；端点是唯一落盘闸）；
   *   ④ 单件 ≤ `AskUserQuestionTool.MaxAttachmentBytes`（真实文件尺寸，非声明值）；
   *   ⑤ sha 与服务端受理台账一致（台账在 ⇒ 必须一致；进程重启后台账缺失 ⇒ 降级为
   *      ①–④ 把关，不作安全依赖）。
   * 返回 `None` = 全部通过；`Some((code, detail))` = 拒收（调用方整帧丢弃）。
   */
  private[gateway] def validateAnswerAttachments(
    askSessionId: String,
    requestId: String,
    attachments: List[Json]
  ): IO[Option[(String, String)]] =
    if attachments.isEmpty then IO.pure(None)
    else if requestId.trim.isEmpty then
      IO.pure(Some(("ASKUSER_BAD_REQUEST", "attachments require a requestId (card-scoped uploads)")))
    else if attachments.size > AttachContract.MaxAttachmentsPerMessage then
      IO.pure(
        Some(
          (
            "ASKUSER_ATTACH_TOO_MANY",
            s"${attachments.size} attachments — at most ${AttachContract.MaxAttachmentsPerMessage} per card"
          )
        )
      )
    else
      val baseDir = AskUserAttachmentRoutes.Store.dirOf(askSessionId, requestId).toString
      attachments.foldLeft[IO[Option[(String, String)]]](IO.pure(None)) { (acc, att) =>
        acc.flatMap {
          case some @ Some(_) => IO.pure(some)
          case None =>
            val c = att.hcursor
            val path = c.downField("path").as[String].toOption.getOrElse("").trim
            val claimedSha = c.downField("sha256").as[String].toOption.getOrElse("")
            if path.isEmpty then IO.pure(Some(("ASKUSER_BAD_REQUEST", "attachment entry without a path")))
            else
              IO.blocking {
                val p = os.Path(path, os.pwd)
                if !os.isFile(p) then Left(Some(("ASKUSER_ATTACH_NOT_FOUND", s"attachment file missing: $path")))
                else
                  val real = java.nio.file.Paths.get(p.toString).toRealPath().toString
                  val baseReal =
                    try java.nio.file.Paths.get(baseDir).toRealPath().toString
                    catch case _: Throwable => baseDir
                  if !real.startsWith(baseReal + java.io.File.separator) then
                    Left(Some(("ASKUSER_ATTACH_OUTSIDE_CARD", s"attachment path outside the card upload dir: $path")))
                  else
                    val size = os.size(p)
                    if size > nebflow.core.tools.AskUserQuestionTool.MaxAttachmentBytes then
                      Left(
                        Some(
                          (
                            "ASKUSER_ATTACH_TOO_LARGE",
                            s"$path is $size bytes — over the ${nebflow.core.tools.AskUserQuestionTool.MaxAttachmentBytes / (1024 * 1024)} MB per-file limit"
                          )
                        )
                      )
                    else Right(()) // 基础闸过；sha 比对在 blocking 块外（需查台账 IO）
                end if
              }.flatMap {
                case Left(reject) => IO.pure(reject)
                case Right(_) =>
                  // 台账 sha 比对（存在才比——重启后缺失，降级不拒）。
                  shaRecordFor(path).map {
                    case Some(recorded) if claimedSha.nonEmpty && recorded != claimedSha =>
                      Some(("ASKUSER_ATTACH_SHA_MISMATCH", s"attachment sha mismatch: $path"))
                    case _ => None
                  }
              }.handleErrorWith(e =>
                IO.pure(Some(("ASKUSER_ATTACH_UNREADABLE", s"attachment not readable: ${e.getMessage}")))
              )
            end if
        }
      }

  /** 服务端受理台账里该 path 的 sha（按 path 线性查——每卡 ≤9 条，代价可忽略）。 */
  private def shaRecordFor(path: String): IO[Option[String]] =
    AskUserAttachmentRoutes.Store.registry.get.map { m =>
      m.values.flatMap(_.files.values).find(_.path == path).map(_.sha256)
    }

  /** 拒收帧（前端 toast 面；与 hub `rejectAnswer` 广播同族同形状）。 */
  private def rejectAttachFrame(
    wsSend: io.circe.Json => IO[Unit],
    askSessionId: String,
    requestId: String,
    code: String,
    detail: String
  ): IO[Unit] =
    nebflow.shared.NebflowLogger
      .forName("nebflow.ws")
      .warn(
        s"askUserAnswer with attachments REJECTED requestId=$requestId root=$askSessionId code=$code detail=$detail"
      ) *>
      wsSend(
        io.circe.Json.obj(
          "type" -> "interactionAnswerRejected".asJson,
          "sessionId" -> askSessionId.asJson,
          "rootSessionId" -> askSessionId.asJson,
          "requestId" -> requestId.asJson,
          "reason" -> "attach-rejected".asJson,
          "detail" -> s"$code: $detail".asJson
        )
      )

  /**
   * 已作答卡的 `.answered` 标记（孤儿清扫的保留判据；只对带附件的作答落——
   * 无附件作答卡即便曾传过孤儿件也照扫）。best-effort。
   */
  private def markAnswered(askSessionId: String, requestId: String, attachments: List[Json]): IO[Unit] =
    if attachments.isEmpty then IO.unit
    else AskUserAttachmentRoutes.markAnswered(askSessionId, requestId)

  /**
   * askuser-secret 批（规格 §2 值通道图的本落点）：
   *
   *   ① 值分流：帧的 `secretSlots` 专用键（`[{idx, value}]`）逐槽调
   *      `AskUserSecretSink.store`（0600 F1 写序；ephemeral 题进 `.otp/`）。值
   *      **不进** `answers`、不进任何载荷字段、不进日志。
   *   ② `.ui.json` 脱敏行：秘密槽落「已安全存储 <keyRef>（<location>）」/
   *      「未存储：<reason>」；旧前端把值打在明文 `answers` 槽 ⇒ 落「拒收」行
   *      （值不落盘），随后 hub 守卫拒收整卡并保留（secret-slot-mismatch）。
   *   ③ hub 载荷：`{answers: <原样>, stored: [回执]}`——新前端线协议下秘密槽
   *      answers 位恒空串；回执由 hub `complete` 占位化进答复槽，auditAnswer 由
   *      hub 侧脱敏（只记 slot 数与 keyRef）。
   *
   * 失败面（sink 拒存）⇒ `stored:false` 回执（SecretsStore.Failure 词表，含类别
   * 与路径、无值）随载荷上行：卡照常完成、Agent 收到 `{stored:false, reason}`，
   * 可重问。ephemeral 题落库后顺手清扫一次过期验证码（惰性 + 活动触发，无独立
   * 守护进程）。
   */
  private def handleSecretAwareAnswer(
    ctx: WsDispatchCtx,
    answers: List[String],
    hc: io.circe.HCursor,
    requestId: String,
    askSessionId: String,
    specs: List[SecretSlotSpec]
  ): IO[Unit] =
    import ctx.*
    val slotValues: Map[Int, String] =
      hc.downField("secretSlots")
        .as[List[Json]]
        .toOption
        .getOrElse(Nil)
        .flatMap { s =>
          val idx = s.hcursor.downField("idx").as[Int].toOption
          val value = s.hcursor.downField("value").as[String].toOption.getOrElse("")
          idx.filter(i => !value.isBlank).map(i => i -> value)
        }
        .toMap
    val anyEphemeral = specs.exists(_.ephemeral)
    def storeOne(spec: SecretSlotSpec): IO[Option[Json]] =
      slotValues.get(spec.idx) match
        case None => IO.pure(None) // 未作答的秘密槽：无回执，占位由 hub 留空
        case Some(value) =>
          nebflow.core.secrets.AskUserSecretSink
            .store(
              nebflow.shared.PathUtil.dataRoot,
              nebflow.core.secrets.AskUserSecretSink.StoreRequest(
                requestId = requestId,
                questionIndex = spec.idx,
                value = value,
                nameHint = spec.secretName,
                ephemeral = spec.ephemeral,
                ttlSec = spec.ttlSec,
                // 可查询批（2026-11-18）：题卡随行的说明/标签随值一起落到元数据
                // 侧车——从诞生起就可被 `stand secrets show` / `--tag` 查到。
                description = spec.description,
                tags = spec.tags
              )
            )
            .map {
              case Right(r) =>
                Some(
                  Json.obj(
                    "idx" -> spec.idx.asJson,
                    "stored" -> true.asJson,
                    "keyRef" -> r.keyRef.asJson,
                    "location" -> r.location.asJson,
                    "variableName" -> r.variableName.asJson
                  )
                )
              case Left(f) =>
                Some(Json.obj("idx" -> spec.idx.asJson, "stored" -> false.asJson, "reason" -> failWord(f).asJson))
            }
    def failWord(f: nebflow.core.secrets.SecretsStore.Failure): String = f match
      case nebflow.core.secrets.SecretsStore.Failure.InvalidName(n, r) => s"invalid_name: $n ($r)"
      case nebflow.core.secrets.SecretsStore.Failure.InvalidValue(n, r) => s"invalid_value: $n ($r)"
      case nebflow.core.secrets.SecretsStore.Failure.SecretMode(n, r) => s"secret_mode: $n ($r)"
      case nebflow.core.secrets.SecretsStore.Failure.UnknownSecret(n) => s"unknown_secret: $n"
      case nebflow.core.secrets.SecretsStore.Failure.ManagedNamespace(n) => s"managed_namespace: $n"
      case nebflow.core.secrets.SecretsStore.Failure.AlreadyExists(n) => s"already_exists: $n"
      case nebflow.core.secrets.SecretsStore.Failure.Referenced(n, refs) => s"referenced: $n (${refs.mkString(",")})"
      case nebflow.core.secrets.SecretsStore.Failure.InvalidVariableName(n, v) => s"invalid_variable_name: $n ($v)"
      case nebflow.core.secrets.SecretsStore.Failure.Io(r) => s"io: $r"
    val secretIdxs = specs.map(_.idx).toSet
    // .ui.json 作答行（槽对齐，逐槽替换秘密槽；值永不落行）：秘密槽先置空，落库
    // 回执产出后回填 keyRef/location（下方 finalRow）。
    val rowLines: List[String] =
      answers.indices.map { i =>
        if !secretIdxs.contains(i) then answers.lift(i).getOrElse("")
        else if answers.lift(i).exists(!_.isBlank) then // 旧前端把值打进了明文槽
          "该题为安全输入题：明文作答未接收——请刷新页面后在桌面面板作答"
        else "" // 新前端：值在 secretSlots，行文本由回执回填
      }.toList
    for
      receipts <- specs.foldLeft(IO.pure(List.empty[Option[Json]])) { (acc, spec) =>
        acc.flatMap(rs => storeOne(spec).map(rs :+ _))
      }
      _ <-
        if anyEphemeral then
          IO.blocking(nebflow.core.secrets.AskUserSecretSink.sweepExpired(nebflow.shared.PathUtil.dataRoot))
            .handleErrorWith(_ => IO.unit)
        else IO.unit
      // 脱敏行内嵌 keyRef/location（storeOne 已产出回执——回填行文本）。
      finalRow =
        val byIdx = receipts.flatten
          .map(r => r.hcursor.downField("idx").as[Int].toOption -> r)
          .collect { case (Some(i), r) =>
            i -> r
          }
          .toMap
        rowLines.zipWithIndex
          .map { (line, i) =>
            byIdx.get(i) match
              case Some(r) if r.hcursor.downField("stored").as[Boolean].toOption.getOrElse(false) =>
                s"已安全存储 ${r.hcursor.downField("keyRef").as[String].getOrElse("?")}（${r.hcursor.downField("location").as[String].getOrElse("?")}）"
              case Some(r) =>
                s"未存储：${r.hcursor.downField("reason").as[String].getOrElse("unstorable")}"
              case None => line
          }
          .mkString("\n")
      _ <- logger.info(
        s"askUserAnswer (secret-aware) requestId=$requestId root=$askSessionId slots=${specs.size} " +
          s"stored=${receipts.flatten.count(r => r.hcursor.downField("stored").as[Boolean].toOption.getOrElse(false))} " +
          s"plainLeakRefused=${secretIdxs.count(i => answers.lift(i).exists(!_.isBlank))}"
      )
      // 作答落库归属批（2026-11-03）：与 legacy 腿同一裁决单点（脱敏行已算出 ⇒
      // 这里只搬运文本，秘密性的判定仍在上方 rowLines/finalRow）。子代理/节点提问
      // ⇒ 脱敏全文只落提问会话，根会话只留代答痕迹行（零值、零明文）。
      _ <- AskAnswerPlacement
        .originOf(sharedResources, requestId)
        .flatMap { origin =>
          val plan = AskAnswerPlacement.plan(
            origin,
            askSessionId,
            finalRow,
            requestId,
            System.currentTimeMillis()
          )
          AskAnswerPlacement.persist(sessionStore, requestId, plan)
        }
      payload = Json.obj(
        "answers" -> answers.asJson, // 原样上行：秘密槽明文值由 hub 守卫拒收（fail-closed）
        "stored" -> receipts.flatten.asJson
      )
      _ <- forwardInteractionAnswer(requestId, askSessionId, payload)
    yield ()
    end for
  end handleSecretAwareAnswer

  /**
   * hub 只读查询：该 requestId 的卡携带哪些 secret 槽（空 = 无秘密题 / 槽位不在 /
   * hub 未装配 / 查询失败——一律回落旧路径，hub 侧守卫兜底拒收明文回流）。
   */
  private def secretSlotsFor(sharedResources: SharedResources, requestId: String): IO[List[SecretSlotSpec]] =
    if requestId.trim.isEmpty then IO.pure(Nil)
    else
      sharedResources.interactionHubRef.get.flatMap {
        case None => IO.pure(Nil)
        case Some(hub) =>
          hub
            .?[Option[List[SecretSlotSpec]]](reply => InteractionHubCommand.SecretSlotsOf(requestId, reply))
            .map(_.getOrElse(Nil))
            .handleErrorWith { e =>
              nebflow.shared.NebflowLogger
                .forName("nebflow.ws")
                .warn(
                  s"secret-slot lookup failed for requestId=$requestId — proceeding on the legacy path: ${e.getMessage}"
                )
              IO.pure(Nil)
            }
      }

  /**
   * askucancel 批（2026-10-08）：**取消一个仍在等待作答的 AskUser 问题**。
   * 帧 = `{type:"askUserCancel", requestId, reason?, by?}`（requestId 必填——
   * askUser 帧 / 工具 ack 携带的 `asknb-…`/`panel-…` id；hub 是唯一权威，无需
   * sessionId）。执行走共享执行器 `AskUserCancelRoutes.cancelOnce`（hub
   * `CancelRequest`：kind 闸 + 发起方终结通知 + 幂等裁决；Cancelled 时在卡片
   * 所属会话追加 `__cancelled__` 落盘行）。结果帧（回本连接）：
   * `{type:"askUserCancelResult", ok, requestId, state, error?}`，state ∈
   * cancelled / unknown / not-ask-user / no-hub——重复取消与取消已答问题回
   * `unknown`（幂等终态，不是错误面）。前端「已取消」态的实时面由 hub 广播的
   * `askUserClosed{reason:"user-cancelled"}` 承载（既有消费点零改动；reason 文案
   * 映射是前端位扩展点）。
   */
  private def handleAskUserCancel(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val hc = json.hcursor
    val requestId = hc.downField("requestId").as[String].toOption.map(_.trim).filter(_.nonEmpty)
    val reason = hc.downField("reason").as[String].toOption.map(_.trim).filter(_.nonEmpty).getOrElse("user-cancelled")
    val by = hc.downField("by").as[String].toOption.map(_.trim).filter(_.nonEmpty).getOrElse("web")
    def resultFrame(ok: Boolean, v: AskUserCancelRoutes.Verdict): IO[Unit] =
      wsSend(
        v.json(requestId.getOrElse(""))
          .deepMerge(
            Json.obj("type" -> "askUserCancelResult".asJson, "ok" -> ok.asJson)
          )
      )
    requestId match
      case None =>
        wsSend(
          Json.obj(
            "type" -> "askUserCancelResult".asJson,
            "ok" -> false.asJson,
            "requestId" -> "".asJson,
            "state" -> "bad-request".asJson,
            "error" -> "askUserCancel requires requestId".asJson
          )
        )
      case Some(rid) =>
        AskUserCancelRoutes.cancelOnce(sharedResources, sessionStore, rid, reason, by).flatMap { v =>
          logger.info(s"askUserCancel requestId=$rid by=$by → ${v.state}") *>
            resultFrame(v.ok, v)
        }
    end match
  end handleAskUserCancel

  private def handlePermissionAnswer(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val permSessionId = json.hcursor.downField("sessionId").as[String].toOption.getOrElse("")
    val requestId = json.hcursor.downField("requestId").as[String].toOption.getOrElse("")
    val upgradeRaw = json.hcursor.downField("upgradeMode").as[String].toOption
    // #12: NEVER synthesize a deny from a malformed reply — the old
    // getOrElse(false) turned any missing/non-boolean `approved` into
    // a user-attributed denial the user never clicked.
    json.hcursor.downField("approved").as[Boolean] match
      case Right(approved) =>
        // 递进式放行链 (2026-08-30): an invalid upgrade request never
        // transforms the answer (rule #12 spirit) — log and proceed as
        // the plain allow/deny the user actually clicked.
        nebflow.core.PermissionUpgrade.parse(approved, upgradeRaw) match
          case Left(why) =>
            logger.warn(
              s"Permission answer upgradeMode IGNORED ($why) — proceeding as plain ${
                  if approved then "allow" else "deny"
                } (requestId=$requestId)"
            ) *>
              forwardInteractionAnswer(
                requestId,
                permSessionId,
                io.circe.Json.obj("approved" -> approved.asJson)
              )
          case Right(upgrade) =>
            val answerPayload = io.circe.Json.fromJsonObject(
              io.circe.JsonObject.fromIterable(
                Seq("approved" -> approved.asJson) ++
                  upgrade.map(m => "upgradeMode" -> io.circe.Json.fromString(nebflow.core.SafetyMode.toString(m)))
              )
            )
            val upgradeIo = upgrade.fold(IO.unit)(m =>
              applyPermissionUpgrade(permSessionId, m).handleErrorWith { e =>
                logger.warn(s"Permission upgrade FAILED (proceeding as plain allow): ${e.getMessage}")
              }
            )
            logger.info(
              s"Permission answer: ${if approved then "approved" else "denied"}${upgrade.map(m => s" + upgrade→${nebflow.core.SafetyMode.toString(m)}").getOrElse("")}"
            ) *> upgradeIo *> forwardInteractionAnswer(requestId, permSessionId, answerPayload)
      case Left(_) =>
        logger.warn(
          s"Permission answer DROPPED: 'approved' missing or not a boolean (requestId=$requestId, session=$permSessionId) — a malformed reply must not become a deny (#12)"
        )
    end match
  end handlePermissionAnswer

  private def handleInterrupt(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val intSessionId = inboundEnvelope(text).sessionId
    // Hard-recovery P4: an interrupt aimed at a wedged turn cannot be
    // consumed (P3 keeps the actor alive, but the parked read survives
    // fiber cancellation) — kick the transport so the turn actually dies.
    sharedResources.executionProtection(intSessionId).flatMap {
      case nebflow.shared.ExecutionProtection.Unprotected =>
        sharedResources.agentRegistry.get.flatMap { registry =>
          registry.get(intSessionId) match
            case Some(rec) =>
              nebflow.core.delegate.DelegateLiveness.isRefLive(sharedResources.actorSystem, rec.ref).flatMap {
                case true =>
                  maybeSessionKick(intSessionId, "interrupt") *>
                    logger.info("User interrupted") *> (rec.ref ! AgentCommand.Interrupt())
                case false =>
                  logger.warn(
                    s"User interrupted $intSessionId, but its actor handle is dead — clearing stale registry entry and emitting Interrupted"
                  ) *>
                    sharedResources.agentRegistry.update(_ - intSessionId) *>
                    nebflow.core.tools.AskHostLedger
                      .cancelWorker(intSessionId, "user interrupted")
                      .handleErrorWith(_ => IO.unit) *>
                    // ③ 无活 actor 也要收口：本会话名下 pending 的 MCP 卡片置「已失效」。
                    sharedResources.mcpCardStore
                      .invalidatePendingForSession(intSessionId, "turn-interrupted")
                      .handleErrorWith(_ => IO.pure(0))
                      .void *>
                    wsSend(
                      AgentStreamEvent.Interrupted.toJson(
                        intSessionId,
                        isSubagent = rec.kind != AgentKind.Root,
                        Some(intSessionId)
                      )
                    ).handleErrorWith(_ => IO.unit)
              }
            case None =>
              logger.info(s"User interrupted $intSessionId with no live actor — emitting Interrupted") *>
                nebflow.core.tools.AskHostLedger
                  .cancelWorker(intSessionId, "user interrupted")
                  .handleErrorWith(_ => IO.unit) *>
                sharedResources.mcpCardStore
                  .invalidatePendingForSession(intSessionId, "turn-interrupted")
                  .handleErrorWith(_ => IO.pure(0))
                  .void *>
                wsSend(
                  AgentStreamEvent.Interrupted.toJson(intSessionId, isSubagent = false, Some(intSessionId))
                ).handleErrorWith(_ => IO.unit)
        }
      case _ =>
        wsSend(
          Json.obj(
            "type" -> "error".asJson,
            "message" -> "Protected or unknown execution requires authority-routed interruption.".asJson
          )
        )
    }

  end handleInterrupt

  private def handleRestartAgent(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val rJson = parsedJson(text)
    val rSessionId = rJson.hcursor.downField("sessionId").as[String].toOption.getOrElse("")
    val rLevel = rJson.hcursor.downField("level").as[String].toOption.getOrElse("soft") match
      case "rollback" => nebflow.actor.RestartLevel.Rollback
      case "prune" => nebflow.actor.RestartLevel.Prune
      case "full" => nebflow.actor.RestartLevel.Full
      case _ => nebflow.actor.RestartLevel.Soft
    if rSessionId.nonEmpty then
      sharedResources.executionProtection(rSessionId).flatMap {
        case nebflow.shared.ExecutionProtection.Unprotected =>
          logger.info(s"Restart agent (level=$rLevel) for session $rSessionId") *>
            ensureAgent(rSessionId)(ref => ref ! nebflow.actor.AgentCommand.RestartAgent(rLevel))
        case _ =>
          wsSend(
            Json.obj(
              "type" -> "error".asJson,
              "message" -> "Protected or unknown execution requires exact-ref recovery.".asJson
            )
          )
      }
    else IO.unit
  end handleRestartAgent

  private def handleCancelAgent(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // 子 agent 管理面板（2026-08-22 缺口 1）：终止任务终态——复用
    // AgentControlTool.doCancel 同链路（supervisor Cancelled → barrier
    // 释放 + taskStore cancelled + Stop；无 supervisor 走降级兜底）。
    // 区别于 interrupt（只停当前 turn，任务可继续）。用户面板路径无
    // caller 概念（工具层的自杀/同桶守卫不适用），仅保留 kind 白名单。
    val cJson = parsedJson(text)
    val cSessionId = cJson.hcursor.downField("sessionId").as[String].toOption.getOrElse("")
    val cReason = cJson.hcursor.downField("reason").as[String].toOption.getOrElse("")
    def cancelReply(ok: Boolean, extra: (String, Json)*): IO[Unit] =
      wsSend(
        io.circe.Json.obj(
          Seq(
            ("type", "cancelAgentResult".asJson),
            ("ok", ok.asJson),
            ("sessionId", cSessionId.asJson)
          ) ++ extra*
        )
      )
    if cSessionId.isEmpty then cancelReply(ok = false, "error" -> "cancelAgent requires sessionId".asJson)
    else if cSessionId.startsWith(nebflow.core.executor.ExternalSessionRunner.SessionPrefix) then
      // 外部腿（external-executors 批 #1225）：外部 delegate 无 agentRegistry
      // 行——取消直达进程树 + 补发 agentDone 面板终态帧（行即时清理，与
      // node-* 会话取消同款刷新语义）。面板路径无 caller 概念（本 handler
      // 既有语义）：外部行管理面随面板放行（工具路径另有 root 桶守卫）。
      logger.info(s"cancelAgent (panel) for external delegate $cSessionId") *>
        nebflow.core.executor.ExternalSessionRunner
          .cancel(cSessionId, if cReason.nonEmpty then cReason else "cancelled from panel", by = "the user panel")
          .flatMap {
            case Left(err) => cancelReply(ok = false, "error" -> err.asJson)
            case Right(msg) =>
              nebflow.core.delegate.DelegateRegistry.find(cSessionId) match
                case None => cancelReply(ok = true, "message" -> msg.asJson)
                case Some(rec) =>
                  nebflow.core.node.NodeRunner
                    .emitSubagentPanelDone(wsSend, cSessionId, rec.parentSessionId)
                    .handleErrorWith(_ => IO.unit) *> cancelReply(ok = true, "message" -> msg.asJson)
          }
    else
      logger.info(s"cancelAgent (panel) for session $cSessionId") *>
        sharedResources.agentRegistry.get.flatMap { registry =>
          registry.get(cSessionId) match
            case None =>
              val reason = if cReason.nonEmpty then cReason else "cancelled from panel"
              nebflow.core.tools.AgentControlTool
                .cancelOrphanTask(sharedResources, cSessionId, reason, by = "the user panel", notifyWs = Some(wsSend))
                .flatMap {
                  case Right(msg) => cancelReply(ok = true, "message" -> msg.asJson)
                  case Left(err) => cancelReply(ok = false, "error" -> err.message.asJson)
                }
            case Some(rec) if !nebflow.core.tools.AgentControlTool.cancelable(rec) =>
              cancelReply(
                ok = false,
                "error" -> s"Kind ${rec.kind} is read-only (cancelable: Delegate / SubTask / Project node-dispatcher sessions)".asJson
              )
            case Some(rec) =>
              val reason = if cReason.nonEmpty then cReason else "cancelled from panel"
              // notifyWs = 本连接 wsSend：node-* 会话取消补发 agentDone
              // 面板帧（Sub-Agents 面板取消实时刷新修复；dispatcher-*
              // 由观察桥拆除点补发，不在此重发）。
              nebflow.core.tools.AgentControlTool
                .doCancel(sharedResources, rec, reason, notifyWs = Some(wsSend))
                .flatMap {
                  case Right(msg) => cancelReply(ok = true, "message" -> msg.asJson)
                  case Left(err) => cancelReply(ok = false, "error" -> err.message.asJson)
                }
        }
    end if
  end handleCancelAgent

  private def handleChainCancel(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // **链级取消（R2 面板入口）**，chaincancel 批 2026-09-17。
    // 帧 = `{type:'chainCancel', chainId, reason?}`——🔴 **前端只发 chainId**：
    // 成员集合 / 状态判定 / 级联闭包**全在后端**（"后端下发、零派生"硬纪律；
    // 链解析唯一单点 = `FlowMapStore.chainMembersOf`）。项目由注册表反查：
    // chainId 只作**查找键**（同一 chainId 同时在两个项目里 = 节点 id 碰撞，
    // 概率可忽略但**不静默**——报可行动歧义错误）。
    val chJson = parsedJson(text)
    val chChainId = chJson.hcursor.downField("chainId").as[String].toOption.getOrElse("").trim
    val chReason = chJson.hcursor.downField("reason").as[String].toOption.getOrElse("")
    def entryJson(e: ChainCancelEntry): Json =
      Json.obj(
        "id" -> e.nodeId.asJson,
        "name" -> e.name.asJson,
        "status" -> e.status.asJson,
        "why" -> e.why.asJson,
        "signalled" -> e.signalled.asJson
      )
    def chainCancelReply(ok: Boolean, report: Option[ChainCancelReport], err: Option[String]): IO[Unit] =
      val base = Seq(
        ("type", "chainCancelResult".asJson),
        ("ok", ok.asJson),
        ("chainId", chChainId.asJson),
        ("error", err.map(_.asJson).getOrElse(Json.Null))
      )
      val payload = report match
        case None => base
        case Some(r) =>
          base ++ Seq(
            ("chainTitle", r.chainTitle.asJson),
            ("cancelled", r.cancelled.map(entryJson).asJson),
            ("preserved", r.preserved.map(entryJson).asJson),
            ("skipped", r.skipped.map(entryJson).asJson),
            ("prunedReferrers", r.prunedReferrers.asJson),
            ("injected", r.injected.asJson),
            ("notified", r.notified.asJson)
          )
      wsSend(Json.obj(payload*))
    end chainCancelReply
    if chChainId.isEmpty then chainCancelReply(ok = false, None, Some("chainCancel requires chainId"))
    else
      def resolved(rt: ProjectRuntime): IO[Boolean] = rt.store.chainMembersOf(chChainId).map(_.isDefined)
      ProjectRuntimeRegistry.all.flatMap(_.traverse(rt => resolved(rt).map(rt -> _))).flatMap { pairs =>
        val hits = pairs.collect { case (rt, true) => rt }
        hits match
          case Nil =>
            chainCancelReply(
              ok = false,
              None,
              Some(
                s"CHAIN_NOT_FOUND: no mounted project owns chain '$chChainId' " +
                  "(chain ids come from the Flow Map chains[] payload)"
              )
            )
          case one :: Nil =>
            val reason = if chReason.nonEmpty then chReason else "cancelled from Flow Map panel (chain-level)"
            // 2026-10-01 (chainview r3, review finding R1): this leg used to call the plain
            // `engine.cancelChain`, so the cascade ran but the chain-control ledger was never
            // written -> `chainControlOf` / the REST payload kept reporting the chain as
            // `active` (or `paused`), and `resumeChain` answered the semantics-mismatched
            // CHAIN_SINGLE_MEMBER instead of the contract's CHAIN_CANCELLED (§5.2).
            //
            // `cancelChainAndRecord` is the same cascade plus the single ledger write; it keeps
            // the ledger (`ChainLedger`) as the one authoritative state projection regardless of
            // which live entry point issued the cancel. Both live entries (this WS leg and the
            // REST leg in ProjectsRoutes) therefore funnel into the exact same primitive.
            logger.info(s"chainCancel (panel) for chain $chChainId in project '${one.project.name}'") *>
              one.engine.cancelChainAndRecord(chChainId, ChainCancelSource.User, reason).flatMap {
                case Left(err) => chainCancelReply(ok = false, None, Some(err))
                case Right((rep, _)) => chainCancelReply(ok = true, Some(rep), None)
              }
          case many =>
            chainCancelReply(
              ok = false,
              None,
              Some(
                s"AMBIGUOUS_CHAIN_ID: chain '$chChainId' exists in ${many.size} mounted projects " +
                  s"(${many.map(_.project.name).mkString(", ")}) — refusing to guess which one to cancel"
              )
            )
        end match
      }
    end if
  end handleChainCancel

  private def handleParentRestart(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // v2 冻结式错误恢复升级链（§5.3.3）：用户/父干预卡片——重启冻结中的
    // 子 agent（断点续跑）。幂等守卫：sessionId 存在 + 处于错误族冻结
    // （status==Frozen && frozenReason != schedule——时间表冻结是正常调度，
    // 不可父重启）。按 kind 路由：有 supervisor（Delegate/SubTask）→ Stop →
    // BackoffSupervisor respawn；Team 成员 → Stop + Mail 激活（history 重建）；
    // Root → restartAgent soft（现有重启语义）。
    val prJson = parsedJson(text)
    val prSessionId = prJson.hcursor.downField("sessionId").as[String].toOption.getOrElse("")
    def prReply(ok: Boolean, extra: (String, Json)*): IO[Unit] =
      wsSend(
        io.circe.Json.obj(
          Seq(
            ("type", "parentRestartResult".asJson),
            ("ok", ok.asJson),
            ("sessionId", prSessionId.asJson)
          ) ++ extra*
        )
      )
    if prSessionId.isEmpty then prReply(ok = false, "error" -> "parentRestart requires sessionId".asJson)
    else
      sharedResources.executionProtection(prSessionId).flatMap {
        case nebflow.shared.ExecutionProtection.Unprotected =>
          logger.info(s"parentRestart (error-recovery) for session $prSessionId") *> sharedResources.agentRegistry.get
            .flatMap { registry =>
              registry.get(prSessionId) match
                case None =>
                  prReply(
                    ok = false,
                    "error" ->
                      s"No live agent with sessionId='$prSessionId' (registry is in-memory; stale ids vanish after restart)".asJson
                  )
                case Some(rec)
                    if rec.status != nebflow.actor.AgentStatus.Frozen ||
                      !rec.frozenReason.exists(_ != "schedule") =>
                  val notFrozenErr =
                    s"Session '$prSessionId' is not in error-frozen state (status=${rec.status}, " +
                      s"frozenReason=${rec.frozenReason.getOrElse("none")}) — parentRestart only applies to frozen-error agents"
                  prReply(ok = false, "error" -> notFrozenErr.asJson)
                case Some(rec) if rec.kind == nebflow.actor.AgentKind.Root =>
                  // Root agent：现有 restartAgent soft 语义（冻结中 RestartAgent
                  // 镜像 processing——cancelCurrentTurn + restartStateFor + 续跑）
                  // v2 反推送风暴批（2026-10-28，修复面①销账）：父裁定 restart 即关闭
                  // 其未决升级事件（registry escalation 快照清 None）——裁定后不再重投。
                  (rec.ref ! nebflow.actor.AgentCommand.RestartAgent(nebflow.actor.RestartLevel.Soft)) *>
                    nebflow.core.tools.AgentControlTool.clearRegistryEscalation(sharedResources, rec.sessionId) *>
                    prReply(
                      ok = true,
                      "message" -> "Root restart (soft) sent; frozen turn will resume from checkpoint".asJson
                    )
                case Some(rec) if rec.kind == nebflow.actor.AgentKind.Flow =>
                  // Project flow 会话（node-/dispatcher-）：单次会话，supervisor
                  // 是观察桥（不 respawn）——restart 语义不成立，且 raw Stop 会
                  // 杀 agent 而不发终态事件（node engine fiber 挂死）。拒绝并指路。
                  prReply(
                    ok = false,
                    "error" ->
                      "Project node/dispatcher sessions are single-shot — restart not supported. Cancel it and re-trigger the work.".asJson
                  )
                case Some(rec) if rec.supervisorRef.isDefined =>
                  // Delegate/SubTask：Stop → BackoffSupervisor respawn（断点续跑）；
                  // 若 child 或 supervisor 已死，走 AgentControlTool.doRestart 断点复活。
                  (
                    nebflow.core.delegate.DelegateLiveness.isRefLive(sharedResources.actorSystem, rec.ref),
                    nebflow.core.delegate.DelegateLiveness.isRefLive(sharedResources.actorSystem, rec.supervisorRef.get)
                  ).tupled.flatMap {
                    case (true, true) =>
                      (rec.ref ! nebflow.actor.AgentCommand.Stop(s"parent-restart")) *>
                        nebflow.core.tools.AgentControlTool.clearRegistryEscalation(sharedResources, rec.sessionId) *>
                        prReply(
                          ok = true,
                          "message" ->
                            "Restart sent: the supervisor will respawn from the last persisted checkpoint after a short backoff".asJson
                        )
                    case _ =>
                      val toolCtx = ToolContext(
                        projectRoot = "",
                        sessionId = None,
                        sharedResources = Some(sharedResources),
                        actorSystem = Some(sharedResources.actorSystem),
                        wsSend = Some(wsSend)
                      )
                      nebflow.core.tools.AgentControlTool
                        .doRestart(sharedResources, toolCtx, rec, "parent-restart (WS)")
                        .flatMap {
                          case Right(msg) => prReply(ok = true, "message" -> msg.asJson)
                          case Left(err) => prReply(ok = false, "error" -> err.message.asJson)
                        }
                  }
                case Some(rec) =>
                  // Team 成员：Stop + Mail 激活（history 重建）——复用 AgentControl 工具链路
                  val toolCtx = ToolContext(
                    projectRoot = "",
                    sessionId = None,
                    sharedResources = Some(sharedResources),
                    actorSystem = Some(sharedResources.actorSystem)
                  )
                  nebflow.core.tools.AgentControlTool
                    .doRestart(sharedResources, toolCtx, rec, "parent-restart (WS)")
                    .flatMap {
                      case Right(msg) => prReply(ok = true, "message" -> msg.asJson)
                      case Left(err) => prReply(ok = false, "error" -> err.message.asJson)
                    }
            }
        case _ => prReply(ok = false, "error" -> "Protected or unknown execution requires exact-ref recovery.".asJson)
      }
    end if
  end handleParentRestart

  /**
   * `delegateWake` WS 命令（错误冻结批 2026-11-01 · 任务书「面板/工具面提供显式
   * 唤醒动作（可带一句指令）」）。
   *
   * 载荷：`{type:"delegateWake", sessionId:"delegate-xxx", instruction?:string}`；
   * 回帧：`{type:"delegateWakeResult", ok, sessionId, mode, message|error}`。
   *
   * 两条腿（都**不新建会话**——作者令「别丢上下文」是硬要求）：
   *   - **live**（统一注册表里有活体 actor）：向**原 actor** 注入 UserInput，正文
   *     前缀 = [[nebflow.core.delegate.DelegateFreeze.wakeBanner]]（冻结点 + 原因 +
   *     「已完成的不重做」），随后清冻结槽/台账行翻 running/合并队列重排（onWoken）。
   *     actor 与历史同一份 ⇒ 从冻结点自然续跑。
   *   - **不 live**（监督者已自停或引擎重启过）：[[nebflow.agent.DelegateRevival.wakeFrozen]]
   *     同 id 复活（transcript checkpoint 续跑 + 唤醒横幅 + 唤醒者指令）。
   * 非冻结记录一律显式拒绝（时间表冻结 `schedule` 等他族冻结不归本动作管）。
   */
  private def handleDelegateWake(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val wj = parsedJson(text)
    val wid = wj.hcursor.downField("sessionId").as[String].toOption.getOrElse("")
    val instr = wj.hcursor.downField("instruction").as[String].toOption.getOrElse("")
    def wReply(ok: Boolean, mode: String, extra: (String, Json)*): IO[Unit] =
      wsSend(
        Json.obj(
          List[(String, Json)](
            "type" -> "delegateWakeResult".asJson,
            "ok" -> ok.asJson,
            "sessionId" -> wid.asJson,
            "mode" -> mode.asJson
          ) ++ extra.toList*
        )
      )
    if wid.isEmpty then wReply(ok = false, mode = "none", "error" -> "delegateWake requires sessionId".asJson)
    else
      // ═══ 冻结状态两套真相批（2026-11-05 10:42 报障）：准入闸只读 FreezeTruth ═══
      // 旧实现的闸 = `DelegateRegistry.Record.frozenReason` 单槽（面板那一侧读的是另一个
      // 写点 = `AgentRecord`），Mail 唤醒腿清槽而不发帧 ⇒ 面板挂着「需唤醒」、闸看到
      // `frozenReason=none`，同一时刻两个答案。本批：**判定与面板读同一份派生读数**，
      // 且每一次拒收都带回 `freeze` 块（实际状态 + 为什么 + 面板该显示什么），
      // 前端据此自纠——不再有「点了才知道自己不该点」。
      IO.blocking(nebflow.core.delegate.DelegateRegistry.find(wid))
        .flatMap { recordOpt =>
          sharedResources.agentRegistry.get.flatMap { reg =>
            val live = reg.get(wid)
            val slotReason = recordOpt.flatMap(_.frozenReason)
            val slotSince = recordOpt.flatMap(_.frozenSince)
            val truth = nebflow.actor.FreezeTruth.of(live, slotReason, slotSince)
            val parentSid = recordOpt.map(_.parentSessionId).getOrElse(live.map(_.rootSessionId).getOrElse(""))
            // 唤醒成功后的状态变更帧（任何腿都必须发；`onWoken` 也发同一款，供 Mail /
            // 自动恢复腿复用）。`freeze` 块 = 唤醒后的真相（非冻结）。
            def wokenFrame(status: String, via: String): IO[Unit] =
              wsSend(
                Json.obj(
                  "type" -> "delegateWoken".asJson,
                  "sessionId" -> wid.asJson,
                  "rootSessionId" -> parentSid.asJson,
                  "via" -> via.asJson,
                  "status" -> status.asJson,
                  "at" -> System.currentTimeMillis().asJson,
                  "freeze" -> nebflow.actor.FreezeTruth.running(status, System.currentTimeMillis()).json
                )
              ).handleErrorWith(e => logger.warn(s"delegateWoken frame failed for $wid: ${e.getMessage}"))
            // 拒收回执的统一载荷：**实际状态 + 权威冻结块 + 原话**（面板据此自纠）。
            def detail(status: String, err: String): List[(String, Json)] =
              List("actualStatus" -> status.asJson, "freeze" -> truth.json, "error" -> err.asJson)
            if live.isEmpty && recordOpt.isEmpty then
              wReply(
                ok = false,
                mode = "none",
                "actualStatus" -> "unknown".asJson,
                "error" -> s"no delegate record and no live agent for '$wid' (DELEGATE_NOT_FOUND)".asJson
              )
            else if !truth.frozen then
              // 面板与后端打架的唯一收口点：把**服务端此刻的真相**原样带回去。
              wReply(
                ok = false,
                mode = "not-frozen",
                detail(truth.status, s"'$wid' cannot be woken: ${truth.notWakableWhy}")*
              )
            else if !truth.wakeable then
              wReply(
                ok = false,
                mode = "auto-recovering",
                detail(
                  truth.status,
                  s"'$wid' does not need a wake: ${truth.labelEn} (reason=${truth.reasonWire}) — ${truth.notWakableWhy}. " +
                    "Cancel the task if you do not want it to continue."
                )*
              )
            else if slotReason.exists(nebflow.core.delegate.DelegateFreeze.isFreezeWire) then
              nebflow.agent.DelegateWakeLeg
                .wake(sharedResources, Some(wsSend), wid, instr, via = "panel-wake")
                .flatMap {
                  case Right(mode) =>
                    wokenFrame("waking", "panel-wake") *>
                      wReply(
                        ok = true,
                        mode = mode,
                        "actualStatus" -> "waking".asJson,
                        "freeze" -> nebflow.actor.FreezeTruth.running("waking", System.currentTimeMillis()).json,
                        "message" -> "Recovery accepted in the same session from saved context.".asJson
                      )
                  case Left(reason) =>
                    wReply(ok = false, mode = "recovery-rejected", detail(truth.status, reason)*)
                }
            else
              // Actor-level wake must not bypass protected recovery classification.
              sharedResources.executionProtection(wid).flatMap {
                case nebflow.shared.ExecutionProtection.Unprotected =>
                  live match
                    case Some(l) =>
                      (l.ref ! nebflow.actor.AgentCommand.RestartAgent(nebflow.actor.RestartLevel.Soft)) *>
                        nebflow.core.tools.AgentControlTool.clearRegistryEscalation(sharedResources, wid) *>
                        wokenFrame("restarting", "panel-restart") *>
                        wReply(
                          ok = true,
                          mode = "restart",
                          "actualStatus" -> "restarting".asJson,
                          "freeze" -> nebflow.actor.FreezeTruth.running("restarting", System.currentTimeMillis()).json,
                          "message" -> (
                            "Restart sent: the frozen turn is terminated now and the session resumes from the last " +
                              "persisted checkpoint in the SAME session (finished work is not redone)."
                          ).asJson
                        )
                    case None =>
                      wReply(
                        ok = false,
                        mode = "none",
                        detail(
                          "unknown",
                          s"'$wid' is frozen in the record but has no live agent to continue (status=unknown, " +
                            s"reason=${truth.reasonWire}) — re-delegate the work or cancel the task."
                        )*
                      )
                case _ =>
                  wReply(
                    ok = false,
                    mode = "recovery-rejected",
                    detail(truth.status, "Protected or unknown execution requires exact-ref recovery.")*
                  )
              }
            end if
          }
        }
        .handleErrorWith(error =>
          wReply(
            ok = false,
            mode = "recovery-rejected",
            "error" -> Option(error.getMessage).getOrElse("Recovery could not safely start").asJson
          )
        )
    end if
  end handleDelegateWake

  /**
   * `delegateWakeAll` WS 命令（frozen-auto-wake 批 2026-12-01 · 面板「唤醒全部（模型
   * 不可用）」批量钮的后端缝）。
   *
   * 载荷：`{type:"delegateWakeAll"}`（无必填字段）；回帧：
   * `{type:"delegateWakeAllResult", ok, queued, message}`。
   *
   * 语义：[[nebflow.agent.FrozenAutoWake.wakeAllNow]] ——对当前全部
   * `delegate-frozen:model-unavailable` 在冻记录直接入**同一错峰队列**（2s 间隔，
   * 与自动唤醒共用；免指纹闸与首观测锚——含部署前冻结的存量，人工清账必须清得干净）。
   * 排水在后台 fiber 上跑（不阻塞 WS 派发）；逐会话结果走既有
   * `delegateWoken` / `delegateWakeResult` 帧（[[DelegateWakeLeg]] onWoken 发）。
   * 其它冻结原因**一律不动**（本钮只管模型不可用族）。
   */
  private def handleDelegateWakeAll(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    nebflow.agent.FrozenAutoWake
      .wakeAllNow(sharedResources, Some(wsSend))
      .flatMap { queued =>
        wsSend(
          Json.obj(
            "type" -> "delegateWakeAllResult".asJson,
            "ok" -> true.asJson,
            "queued" -> queued.asJson,
            "message" -> (if queued > 0 then
                            s"Queued $queued frozen model-unavailable session(s) for staggered wake (2s apart)."
                          else "No frozen model-unavailable sessions to wake.").asJson
          )
        )
      }
      .handleErrorWith(e =>
        wsSend(
          Json.obj(
            "type" -> "delegateWakeAllResult".asJson,
            "ok" -> false.asJson,
            "queued" -> 0.asJson,
            "error" -> Option(e.getMessage).getOrElse("wake-all failed").asJson
          )
        )
      )
  end handleDelegateWakeAll

  private def handleImmediateInput(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val immJson = parsedJson(text)
    val immSessionId = immJson.hcursor.downField("sessionId").as[String].getOrElse("")
    val immContent = immJson.hcursor.downField("content").as[String].getOrElse("")
    // P3 磁盘邮箱批：客户端幂等键穿线（改前本帧的 cid 从不被读取 ⇒ 真人主腿零幂等面）
    val immCmid = immJson.hcursor.downField("clientMessageId").as[Option[String]].getOrElse(None)
    admitWorkOrRefuse(wsSend)(
      // 真人：用户在客户端点发送（队列条「立即发送」/输入框直投）
      // device-provenance 批：帧 `device` 键 → 来源设备读数（缺席 ⇒ None ⇒
      // 下方 handleUserText 全 face 逐字节现状）。
      deviceProvenance(immJson).flatMap(device =>
        handleUserText(
          immSessionId,
          immContent,
          source = "immediateInput",
          fromUser = true,
          device,
          immCmid,
          deviceZone = nebflow.core.eventtask.DeviceZone.deviceZoneFromFrame(immJson)
        )
      )
    )

  end handleImmediateInput

  private def handleUserMessage(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // Protocol alias for immediateInput, sent by the CLI (ChatSend).
    // Before this case existed the payload fell through to the silent
    // `case _ => IO.unit` below — the CLI received "status: ok" while
    // nothing was dispatched (the headless one-shot chain was broken).
    // NOTE: ScheduledTaskActor used to also emit a "userMessage" broadcast —
    // a server-to-client display event with zero frontend consumers (dead
    // frame). Since the schedcard batch (2026-10-29) that broadcast is a
    // `user` injected frame (source="schedule", rendered as the dedicated
    // schedule card) — it never enters handleMessage and is unaffected by
    // this case (the two legs share only the historical name).
    val umJson = parsedJson(text)
    val umSessionId = umJson.hcursor.downField("sessionId").as[String].getOrElse("")
    val umContent = umJson.hcursor.downField("content").as[String].getOrElse("")
    // P3 磁盘邮箱批：CLI/客户端幂等键穿线（缺席 ⇒ None ⇒ 逐字现状）
    val umCmid = umJson.hcursor.downField("clientMessageId").as[Option[String]].getOrElse(None)
    admitWorkOrRefuse(wsSend)(
      // 真人：CLI (ChatSend) 是人在终端里敲的字——实测本帧确实走
      // handleUserText → dispatchUserText（与 immediateInput 同一腿）。
      handleUserText(
        umSessionId,
        umContent,
        source = "userMessage",
        fromUser = true,
        clientMessageId = umCmid,
        deviceZone = nebflow.core.eventtask.DeviceZone.deviceZoneFromFrame(umJson)
      )
    )
  end handleUserMessage

  private def handleCommand(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val command = parse(text).flatMap(_.hcursor.downField("command").as[String]).getOrElse("")
    command match
      // "clear" / "compact" removed (user instruction 2026-10-09 23:12): the
      // /clear and /compact slash commands left the UI command face, so their
      // gateway handlers are gone too. Unknown names (these included) fall
      // through to `case _` — a silent no-op. Auto-compaction
      // (AgentCommand.TriggerCompaction) is engine-internal and unaffected.
      case "fork" =>
        val forkSessionId =
          inboundEnvelope(text).sessionId
        for
          sourceMetaOpt <- sessionStore.getSessionMeta(forkSessionId)
          sourceName = sourceMetaOpt.map(_.name).getOrElse("Session")
          _ <- logger.info(s"Forking session $forkSessionId ($sourceName)")
          newMeta <- sessionStore.forkSession(forkSessionId, s"Fork of $sourceName")
          // 出口 overlay（设计 §13 #9）：fork 帧同样输出有效档位。
          _ <- (sessionStore.listSessions, sessionStore.listAllFolders).flatMapN { (sessions, folders) =>
            val rulesFolderIds = folders.filter(f => nebflow.shared.RulesStore.exists(f.id)).map(_.id)
            sharedResources.overlaySessionList(sessions).flatMap { sessionsJson =>
              wsSend(
                io.circe.Json.obj(
                  "type" -> "sessionList".asJson,
                  "sessions" -> sessionsJson,
                  "folders" -> folders.asJson,
                  "activeId" -> forkSessionId.asJson,
                  "foldersWithRules" -> rulesFolderIds.asJson
                )
              )
            }
          }
          _ <- wsSend(
            io.circe.Json.obj(
              "type" -> "forkComplete".asJson,
              "sessionId" -> newMeta.id.asJson,
              "name" -> newMeta.name.asJson
            )
          )
        yield ()
        end for
      case _ => IO.unit
    end match
  end handleCommand

  private def handleRecallMessage(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val recallSessionId =
      inboundEnvelope(text).sessionId
    if recallSessionId.nonEmpty then
      for
        deleted <- sessionStore.deleteLastUserMessage(recallSessionId)
        _ <- wsSend(
          io.circe.Json.obj(
            "type" -> "messageRecalled".asJson,
            "sessionId" -> recallSessionId.asJson,
            "success" -> deleted.asJson
          )
        )
      yield ()
    else IO.unit
  end handleRecallMessage

  private def handleSwitchSession(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val sessionId = inboundEnvelope(text).sessionId
    if sessionId.nonEmpty then
      sessionService
        .switchSession(sessionId)
        .flatMap { _ =>
          sendAgentSessionList(wsSend, sessionId) *>
            sendMemoryStatus(wsSend, sessionId)
        }
        .handleErrorWith { e =>
          wsSend(io.circe.Json.obj("type" -> "error".asJson, "message" -> e.getMessage.asJson))
        }
    else IO.unit
    end if
  end handleSwitchSession

  private def handleCreateSession(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val name = json.hcursor.downField("name").as[String].getOrElse("New Session")
    val agentName = json.hcursor.downField("agentName").as[Option[String]].getOrElse(None)
    val folderId = json.hcursor.downField("folderId").as[Option[String]].getOrElse(None)
    val sessionKind = json.hcursor.downField("sessionKind").as[Option[String]].getOrElse(None)
    sessionService
      .createSession(name, agentName = agentName, folderId = folderId, sessionKind = sessionKind)
      .flatMap { meta =>
        // Send unified session list (all agents)
        val sendList = agentName match
          case Some(an) =>
            sendAgentSessionListByName(wsSend, an)
          case None =>
            sessionService.sendSessionList(wsSend, RootAgentIdentity.Name)
        sendList
      }
      .handleErrorWith { e =>
        wsSend(io.circe.Json.obj("type" -> "error".asJson, "message" -> e.getMessage.asJson))
      }
  end handleCreateSession

  private def handleDeleteSession(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val sessionId = inboundEnvelope(text).sessionId
    if sessionId.nonEmpty then
      // Get agent name before deleting so we can send filtered list
      sharedResources
        .executionProtection(sessionId)
        .flatMap {
          case nebflow.shared.ExecutionProtection.Unprotected => sessionStore.getSessionMeta(sessionId)
          case _ => IO.raiseError(new IllegalStateException("protected-or-unknown-session-requires-review"))
        }
        .flatMap { metaOpt =>
          val agentName = metaOpt.flatMap(_.agentName).getOrElse(RootAgentIdentity.Name)
          // Clean up text buffers for deleted session to prevent memory leak
          stopChildDelegateActors(sessionId) *>
            sessionTextBuffers.update(_ - sessionId) *>
            sessionThinkingBuffers.update(_ - sessionId) *>
            sessionTurnStarts.update(_ - sessionId) *>
            removeRootAgent(
              sessionId
            ) *> sessionService
              .deleteSession(sessionId)
              .flatMap { _ =>
                sendAgentSessionListByName(wsSend, agentName)
              }
        }
        .handleErrorWith { e =>
          wsSend(io.circe.Json.obj("type" -> "error".asJson, "message" -> e.getMessage.asJson))
        }
    else IO.unit
    end if
  end handleDeleteSession

  private def handleBatchDeleteSessions(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val sessionIds = parse(text).flatMap(_.hcursor.downField("sessionIds").as[List[String]]).getOrElse(Nil)
    if sessionIds.nonEmpty then
      sessionIds
        .traverse(sharedResources.executionProtection)
        .flatMap { protections =>
          if protections.forall(_ == nebflow.shared.ExecutionProtection.Unprotected) then
            sessionStore.getSessionMeta(sessionIds.head)
          else IO.raiseError(new IllegalStateException("protected-or-unknown-session-requires-review"))
        }
        .flatMap { metaOpt =>
          val agentName = metaOpt.flatMap(_.agentName).getOrElse(RootAgentIdentity.Name)
          sessionIds
            .traverse_ { sid =>
              stopChildDelegateActors(sid) *>
                sessionTextBuffers.update(_ - sid) *>
                sessionThinkingBuffers.update(_ - sid) *>
                sessionTurnStarts.update(_ - sid) *>
                removeRootAgent(sid) *>
                sessionService.deleteSession(sid)
            }
            .flatMap { _ =>
              sendAgentSessionListByName(wsSend, agentName)
            }
        }
        .handleErrorWith { e =>
          wsSend(io.circe.Json.obj("type" -> "error".asJson, "message" -> e.getMessage.asJson))
        }
    else IO.unit
    end if
  end handleBatchDeleteSessions

  private def handleRenameSession(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val sessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    val newName = json.hcursor.downField("name").as[String].getOrElse("")
    if sessionId.nonEmpty && newName.nonEmpty then
      sessionService
        .renameSession(sessionId, newName)
        .flatMap { _ =>
          sendAgentSessionList(wsSend, sessionId)
        }
        .handleErrorWith { e =>
          wsSend(io.circe.Json.obj("type" -> "error".asJson, "message" -> e.getMessage.asJson))
        }
    else IO.unit
  end handleRenameSession

  private def handleGetActiveAgents(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // Snapshot restore for the bg-agent indicator: the frontend builds
    // sessionBgAgents incrementally from realtime agentStart/agentDone
    // events, which are not replayed after a browser refresh. Read the
    // unified AgentRegistry (sessionId -> AgentRecord) and filter to
    // active sub-agents (root agents excluded). Team agents are
    // included only while BUSY — they are long-lived in the registry
    // (see filterActiveAgents), so registry presence alone would
    // report idle team agents as running ghosts.
    // agentId == sessionId (nodeSessionId) so restored entries match
    // subsequent realtime events (agentToolStart/agentDone key on it)
    // — pinned by ActiveAgentsEntrySpec, see activeAgentEntryJson.
    sharedResources.agentRegistry.get.flatMap { registry =>
      WebSocketRoutes.filterActiveAgents(registry).flatMap { active =>
        // taskbadge batch 2026-09-27: ledger titles read **once** (an
        // id->title map -- a single ledger-file read regardless of row
        // count); a read failure degrades to an empty map -- the snapshot
        // always frames, the badge degrades to bare #id (empty-state
        // contract; the snapshot must never fail because a title could
        // not be read).
        IO.blocking {
          val ids = active.flatMap(_.taskId).distinct
          ids.map(id => id -> nebflow.core.project.TaskLedgerStore.titleOfSync(Some(id)).getOrElse("")).toMap
        }.handleErrorWith(_ => IO.pure(Map.empty[String, String]))
          .flatMap { titles =>
            // #752 空闲细分：会话自有等待型后台任务一次全表扫描（waitingBySession
            // 分组 Map），逐行查表取自有集——快照「在等什么」字段单源。
            nebflow.core.BotStore.default.list
              .handleErrorWith(_ => IO.pure(Nil))
              .flatMap { bots =>
                nebflow.core.tools.BgTaskRegistry.waitingBySession
                  .flatMap { waitingBySession =>
                    active.traverse { rec =>
                      // retryCount 来自 taskStore（2026-08-22 缺口 2：快照自带三
                      // 字段之一；Ephemeral/无任务记录 → 0）
                      sharedResources.subAgentTaskStore.findByTaskId(rec.sessionId).flatMap { taskOpt =>
                        // 显示名契约批（2026-10-22 · 子智能体面板行显示名修复）：快照面
                        // 的 delegate/SubTask 行名**不再回落 sessionId**——权威主源 =
                        // DelegateRegistry.Record.title（spawn 落盘、跨重启存活）；任务
                        // 记录 description 为回填源（`delegateDisplayTitle` 单一解析缝，
                        // 纯函数可单测）。不命中 = None（既有三档链逐字不动）。
                        val delegateTitleIO: IO[Option[String]] =
                          IO
                            .blocking {
                              val registryTitle =
                                if rec.kind == AgentKind.Delegate then
                                  nebflow.core.delegate.DelegateRegistry
                                    .find(rec.sessionId)
                                    .map(rec0 => nebflow.core.delegate.SessionResumption.displayTitle(rec0))
                                    .filter(_.trim.nonEmpty)
                                else None
                              WebSocketRoutes.delegateDisplayTitle(
                                rec.kind,
                                registryTitle,
                                taskOpt
                                  .map(t =>
                                    nebflow.core.delegate.SessionResumption.stripContinuationPrefix(t.description)
                                  )
                                  .filter(_.trim.nonEmpty)
                              )
                            }
                            .handleErrorWith(_ => IO.pure(None))
                        // 面板命名批（2026-10-31 · 作者令②）：批次短名同缝解析——
                        // DelegateRegistry.Record.name（≤12 字）⇒ 快照 delegateName 键；
                        // 空/旧盘 = None（前端回落既有标题截断显示，零迁移）。
                        val delegateNameIO: IO[Option[String]] =
                          IO
                            .blocking {
                              if rec.kind == AgentKind.Delegate then
                                nebflow.core.delegate.DelegateRegistry
                                  .find(rec.sessionId)
                                  .flatMap(_.name)
                                  .map(_.trim)
                                  .filter(_.nonEmpty)
                              else None
                            }
                            .handleErrorWith(_ => IO.pure(None))
                        // 案A 待命批（2026-10-31 · 状态矩阵批收编）：快照行待命徽标——
                        // 与 delegateTitle 同款单次 lookup 带出（Delegate kind 才查；
                        // fail-soft None = 非待命）。
                        // 错误冻结批（2026-11-01）：同一次 lookup 顺带带出冻结三件
                        // （frozenSince / frozenReason / wakeAddress）——快照复原后的
                        // 「已冻结」徽标、原因 tooltip 与详情卡唤醒入口都靠它（缺省
                        // None ⇒ 前端零徽标，与 standby 同契约）。
                        val freezeSlotsIO: IO[(Option[Long], Option[Long], Option[String])] =
                          if rec.kind == AgentKind.Delegate then
                            IO
                              .blocking {
                                nebflow.core.delegate.DelegateRegistry.find(rec.sessionId) match
                                  case Some(r) =>
                                    (r.standbySince, r.frozenSince, r.frozenReason.filter(_.trim.nonEmpty))
                                  case None => (None, None, None)
                              }
                              .handleErrorWith(_ => IO.pure((None, None, None)))
                          else IO.pure((None, None, None))
                        // BU 按需围观入口批 · 支1（2026-12-02）：快照行 `browserWatch` 三态投影
                        // ——挂载读数（delegate 盘面 plugins 含 browser-use；其余 kind 无逐行挂载
                        // 记录 = false）+ 名下浏览器会话的 (在线, 接管中) 读数（归属登记 ∩ 在线
                        // 探测）。fail-soft：任何读数异常 = 未投影（三 false，前端零钮）——快照
                        // 绝不因投影读数失败而失败。全程纯读，零副作用。
                        val watchRowIO: IO[WebSocketRoutes.BrowserWatchRow] =
                          IO
                            .blocking {
                              val owned =
                                nebflow.core.browser.BrowserSessions.takeoverRegistry
                                  .sessionsOwnedBy(rec.sessionId)
                              val mounted =
                                (rec.kind == AgentKind.Delegate && nebflow.core.delegate.DelegateRegistry
                                  .find(rec.sessionId)
                                  .flatMap(_.plugins)
                                  .exists(_.contains("browser-use"))) ||
                                  owned.exists(nebflow.core.browser.BrowserSessions.isSessionLive)
                              val sessions = owned.map(n =>
                                (
                                  nebflow.core.browser.BrowserSessions.isSessionLive(n),
                                  nebflow.core.browser.BrowserSessions.takeoverRegistry.isTakingOver(n)
                                )
                              )
                              // BU 按需围观入口批 · 支3：在途接管请求关联号投影（名下会话
                              // 逐个问账本，首个命中即桥面读数；无 = None = 桥不渲染）。
                              val pendingRequest =
                                owned.iterator
                                  .flatMap(n => nebflow.core.tools.AskHostLedger.pendingTakeoverId(n))
                                  .nextOption()
                              val windows = owned.flatMap { n =>
                                val taking = nebflow.core.browser.BrowserSessions.takeoverRegistry.isTakingOver(n)
                                nebflow.core.browser.BrowserSessions.livePageTargets(n).map { t =>
                                  val winPending = nebflow.core.tools.AskHostLedger.pendingTakeoverId(n, Some(t.id))
                                  WebSocketRoutes.WindowSummary(
                                    session = n,
                                    tabId = t.id,
                                    title = t.title,
                                    url = nebflow.core.browser.BrowserPolicy.redactUrl(t.url),
                                    takingOver = taking,
                                    pendingRequest = winPending
                                  )
                                }
                              }
                              WebSocketRoutes.BrowserWatchRow.of(mounted, sessions, pendingRequest, windows)
                            }
                            .handleErrorWith(_ => IO.pure(WebSocketRoutes.BrowserWatchRow.None))
                        delegateTitleIO.flatMap { delegateTitle =>
                          delegateNameIO.flatMap { delegateName =>
                            freezeSlotsIO.flatMap { case (standbySince, frozenSince, frozenReason) =>
                              watchRowIO.flatMap { watchRow =>
                                nebflow.agent.BotIdentityResolver
                                  .resolveBotIdForHierarchy(
                                    sessionId = rec.sessionId,
                                    parentSessionId = rec.parentSessionId,
                                    rootSessionId = rec.rootSessionId,
                                    registry = registry,
                                    sessionStore = sessionStore,
                                    preloadedBots = Some(bots)
                                  )
                                  .flatMap { ownerBotIdOpt =>
                                    val ownerBotNameOpt =
                                      ownerBotIdOpt.flatMap(bid => bots.find(_.id == bid).map(_.name))
                                    sessionStore.getSessionMeta(rec.sessionId).map { meta =>
                                      WebSocketRoutes.activeAgentEntryJson(
                                        rec,
                                        meta,
                                        taskOpt.map(_.retryCount),
                                        taskTitle = rec.taskId.flatMap(titles.get),
                                        delegateTitle = delegateTitle,
                                        delegateName = delegateName,
                                        bgWaiting = waitingBySession
                                          .getOrElse(rec.sessionId, Nil)
                                          .map(t =>
                                            (
                                              t.jobId,
                                              t.description,
                                              t.startedAtMs,
                                              nebflow.core.tools.BgHealth.of(t),
                                              t.ownerName
                                            )
                                          ),
                                        standbySince = standbySince,
                                        frozenSince = frozenSince,
                                        frozenReason = frozenReason,
                                        wakeAddress = frozenSince.map(_ => s"delegate:${rec.sessionId}"),
                                        // name/address 批（2026-11-05）：Mail 续传地址随快照出帧
                                        // ——推导单点 = MailAddress（与 AgentControl list/status 同源，
                                        // 前端面板只读不算）。纯函数，零额外 IO。
                                        mailAddress = nebflow.core.delegate.MailAddress
                                          .of(rec.kind, rec.sessionId, rec.displayName),
                                        // 冻结状态两套真相批（2026-11-05）：**预算好的单一真相**随快照
                                        // 出帧——内存态（rec.status/frozenReason）与落盘槽（frozenSince/
                                        // frozenReason）在这一处合流，面板与唤醒闸此后读同一份读数。
                                        freezeTruth = Some(
                                          nebflow.actor.FreezeTruth.of(Some(rec), frozenReason, frozenSince)
                                        ),
                                        // 面板行活性位批（2026-11-18 · 方案 A）：重启中断标记随行入活性位
                                        // ——SubAgentTask.status（`pending-recovery` = 执行已停、等人工恢复）
                                        // 在落盘侧已经知道，快照行必须照抄这一事实（旧调用方缺省 None =
                                        // 逐字节兼容）。只加位，不筛行、不动恢复入口。
                                        // 陈旧后台代理面板批（2026-11-08）：**同一份** taskOpt 同时出终态
                                        // 硬事实（status + completedAt）——本拍已读一次，零额外 IO ⇒ 面板
                                        // 行能「显式结束 + 真实时长」，不再让滞留行的运行时长无上界走表。
                                        taskStatus = taskOpt.map(_.status),
                                        taskEndedAt = taskOpt.flatMap(_.completedAt),
                                        // BU 按需围观入口批 · 支1：三态块随行出帧（上方单点预算，fail-soft）。
                                        browserWatch = watchRow,
                                        ownerBotId = ownerBotIdOpt,
                                        ownerBotName = ownerBotNameOpt
                                      )
                                    }
                                  }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                  .flatMap { agents =>
                    wsSend(
                      io.circe.Json.obj(
                        "type" -> "activeAgents".asJson,
                        "agents" -> agents.asJson
                      )
                    ) *>
                      IO.blocking(nebflow.core.delegate.DelegateRegistry.list()).flatMap { records =>
                        wsSend(
                          nebflow.core.delegate.FreezeNotice
                            .digestJson(
                              nebflow.core.delegate.FreezeNotice.fullDigest(records, System.currentTimeMillis())
                            )
                        )
                      } *>
                      nebflow.neblink.sync.AgentSessionSync.pushRemoteRowsTo(wsSend)
                  }
              }
          }
      }
    }
  end handleGetActiveAgents

  /**
   * 重连后的主会话 busy 权威快照（composer-resync，2026-10-28）。
   *
   * `done` / `sessionBusy(false)` 是瞬时事件，WS 断连窗内不会重放；activeAgents
   * 又只列在飞子智能体，活跃主会话因此可能永远保留断线前的 busy 镜像。此查询按
   * 客户端请求会话逐个回 AgentRegistry 当前相位，未知会话也显式回 false：
   * 前端因此可以收敛（不是「查不到就继续猜忙」）。
   *
   * Processing 才是回复中/工具执行中的 composer busy。Idle（含后台任务等待期）与
   * WaitingForUser 均不占用停止钮；在飞后台 job 的可见语义由现有任务/子代理面板承担。
   */
  private def handleGetSessionBusy(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val sessionIds = json.hcursor.downField("sessionIds").as[List[String]].getOrElse(Nil).distinct
    if sessionIds.isEmpty then IO.unit
    else
      sharedResources.agentRegistry.get.flatMap { registry =>
        val states = WebSocketRoutes.sessionBusyStates(registry, sessionIds)
        val frozen = WebSocketRoutes.sessionFrozenStates(registry, sessionIds)
        val errors = WebSocketRoutes.sessionErrorStates(registry, sessionIds)
        wsSend(
          io.circe.Json.obj(
            "type" -> "sessionBusyStates".asJson,
            "states" -> states.asJson,
            "frozen" -> frozen.asJson,
            "errors" -> errors.asJson
          )
        )
      }
  end handleGetSessionBusy

  /**
   * ask-badge 批（2026-10-28「黄色问题胶囊无问题仍显示计数」排查面③）：单会话
   * 待投递回执法 —— `getHeldReceipts {sessionId}` → 本连接直回
   * `heldReceipts {sessionId, held, unread, snapshot:true}`（**复用**既有实时帧型
   * ——前端消费点零改动，幂等置位 + 重渲胶囊；`snapshot:true` 供测试/日志分辨）。
   *
   * WHY：`held-receipts-indicator` 与 `pending-asks-indicator` 同用琥珀 `.pa-*`
   * 材质、视觉上不可分辨，held 计数又**只**由 hold/drain/flush 实时帧驱动——
   * 帧丢失（WS 半开/断连）或跨会话切换后，前端 `state.sessionHeldReceipts` 的
   * 计数与引擎失步且**无任何权威对账路**（#1019 忙碌态失步的同源形态）：徽标
   * 对着一个早已收口的积压常显「1」。本帧 = 计数的权威重同步入口（前端在重连
   * / 会话切换时索取）。
   *
   * 权威链（两级）：registry 在册 → 记录行计数（pendingEventCount/unreadReceipt
   * Count，actor 每次变动随行刷新）；不在册（idle root / 已死会话）→
   * HeldReceiptStore 台账文件（hold/drain/flush 单点对账的持久投影，跨重启存续
   * ——死会话的残留行数如实上报：数字「还挂着」是真实的，收口归 held 批的
   * Stop 清理腿，本帧不撒谎也不越权清）。
   */
  private def handleGetHeldReceipts(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val sid = parsedJson(text).hcursor.downField("sessionId").as[String].getOrElse("")
    if sid.isEmpty then IO.unit
    else
      ctx.sharedResources.agentRegistry.get
        .flatMap { registry =>
          registry.get(sid) match
            case Some(rec) =>
              IO.pure((rec.pendingEventCount, rec.unreadReceiptCount))
            case None =>
              nebflow.core.processor.HeldReceiptStore
                .load(sid)
                .map(entries => (entries.size, entries.count(_.exhausted)))
        }
        .flatMap { (held, unread) =>
          wsSend(
            io.circe.Json.obj(
              "type" -> "heldReceipts".asJson,
              "sessionId" -> sid.asJson,
              "held" -> held.asJson,
              "unread" -> unread.asJson,
              "snapshot" -> true.asJson
            )
          )
        }

    end if

  end handleGetHeldReceipts

  private final case class CachedWsHistoryPage(
    storeRef: java.lang.ref.WeakReference[SessionStore],
    revision: Long,
    trimVersion: Long,
    total: Int,
    offset: Int,
    hasMore: Boolean,
    fingerprint: Json,
    frameJson: Json
  )

  private val MaxCachedWsHistoryPages = 64

  // Bounded LRU cache for compacted initial/tail historyPage frames.
  // Invalidated automatically when SessionStore.uiCacheRevision(sessionId) advances.
  private val wsHistoryPageCache: java.util.Map[(Int, String, Int, Int), CachedWsHistoryPage] =
    java.util.Collections.synchronizedMap(
      new java.util.LinkedHashMap[(Int, String, Int, Int), CachedWsHistoryPage](
        MaxCachedWsHistoryPages + 1,
        0.75f,
        true
      ):
        override def removeEldestEntry(
          eldest: java.util.Map.Entry[(Int, String, Int, Int), CachedWsHistoryPage]
        ): Boolean = size() > MaxCachedWsHistoryPages
    )

  private def withRequestEcho(
    frame: Json,
    requestId: Option[String],
    requestedBeforeIndex: Option[Int]
  ): Json =
    val extras = List(
      requestId.map(rid => "requestId" -> rid.asJson),
      requestedBeforeIndex.map(b => "requestedBeforeIndex" -> b.asJson)
    ).flatten
    if extras.isEmpty then frame
    else frame.deepMerge(Json.obj(extras*))

  private def unchangedHistoryFrame(
    sessionId: String,
    total: Int,
    offset: Int,
    hasMore: Boolean,
    fingerprint: Json,
    windowVersion: Long,
    trimVersion: Long
  ): Json =
    Json.obj(
      "type" -> "historyPage".asJson,
      "status" -> "ok".asJson,
      "sessionId" -> sessionId.asJson,
      "unchanged" -> true.asJson,
      "total" -> total.asJson,
      "offset" -> offset.asJson,
      "hasMore" -> hasMore.asJson,
      "windowVersion" -> windowVersion.asJson,
      "trimVersion" -> trimVersion.asJson,
      "pageFingerprint" -> fingerprint
    )

  private def historyPageErrorFrame(
    sessionId: String,
    errorCode: String,
    message: String,
    requestId: Option[String],
    requestedBeforeIndex: Option[Int],
    windowVersion: Option[Long],
    trimVersion: Option[Long],
    currentTotal: Option[Int]
  ): Json =
    val base = List(
      Some("type" -> "historyPageError".asJson),
      Some("status" -> "error".asJson),
      Some("sessionId" -> sessionId.asJson),
      Some("errorCode" -> errorCode.asJson),
      Some("retryable" -> true.asJson),
      Some("message" -> message.asJson),
      requestId.map(rid => "requestId" -> rid.asJson),
      requestedBeforeIndex.map(b => "requestedBeforeIndex" -> b.asJson),
      windowVersion.map(wv => "windowVersion" -> wv.asJson),
      trimVersion.map(tv => "trimVersion" -> tv.asJson),
      currentTotal.map(t => "currentTotal" -> t.asJson)
    ).flatten
    Json.obj(base*)

  /** P2 增量/未变帧协商：指纹全等返回 unchanged；若仅尾端追加 delta 条且前缀末条时间戳一致，仅返回新增 delta 条。 */
  private def negotiateHistoryFrame(
    sessionId: String,
    total: Int,
    offset: Int,
    hasMore: Boolean,
    fingerprint: Json,
    fullFrame: Json,
    limit: Int,
    knownFingerprint: Option[Json],
    windowVersion: Long,
    trimVersion: Long
  ): Json =
    knownFingerprint match
      case None => fullFrame
      case Some(kfp) if kfp == fingerprint =>
        unchangedHistoryFrame(sessionId, total, offset, hasMore, fingerprint, windowVersion, trimVersion)
      case Some(kfp) =>
        val kc = kfp.hcursor
        val knownTotal = kc.downField("total").as[Int].getOrElse(-1)
        val knownLastAt = kc.downField("lastAt").as[Long].getOrElse(-1L)
        val delta = total - knownTotal
        val msgsOpt = fullFrame.hcursor.downField("messages").as[List[Json]].toOption
        msgsOpt match
          case Some(msgs)
              if knownTotal > 0 && delta > 0 && delta < limit && msgs.size > delta && (offset + msgs.size == total) =>
            val prevTailTs =
              msgs.dropRight(delta).lastOption.flatMap(_.hcursor.downField("timestamp").as[Long].toOption).getOrElse(0L)
            if prevTailTs == knownLastAt then
              Json.obj(
                "type" -> "historyPage".asJson,
                "status" -> "ok".asJson,
                "sessionId" -> sessionId.asJson,
                "appendDelta" -> true.asJson,
                "messages" -> msgs.takeRight(delta).asJson,
                "total" -> total.asJson,
                "offset" -> (total - delta).asJson,
                "hasMore" -> hasMore.asJson,
                "windowVersion" -> windowVersion.asJson,
                "trimVersion" -> trimVersion.asJson,
                "pageFingerprint" -> fingerprint
              )
            else fullFrame
          case _ => fullFrame

  private[gateway] def fetchHistoryPageFrame(
    store: SessionStore,
    sessionId: String,
    limit: Int,
    beforeIndex: Option[Int],
    effectiveMaxBytes: Int,
    knownFingerprint: Option[Json],
    requestId: Option[String] = None,
    expectedTrimVersion: Option[Long] = None
  ): IO[Json] =
    val cacheKey = (System.identityHashCode(store), sessionId, limit, effectiveMaxBytes)
    if beforeIndex.isEmpty then
      store.uiHistoryVersions(sessionId).flatMap { case (revBefore, trimBefore) =>
        val cachedOpt =
          if revBefore > 0L then
            Option(wsHistoryPageCache.get(cacheKey)).filter { c =>
              c.revision == revBefore && (c.storeRef.get eq store)
            }
          else None
        cachedOpt match
          case Some(cached) =>
            val outFrame = negotiateHistoryFrame(
              sessionId,
              cached.total,
              cached.offset,
              cached.hasMore,
              cached.fingerprint,
              cached.frameJson,
              limit,
              knownFingerprint,
              cached.revision,
              cached.trimVersion
            )
            IO.pure(withRequestEcho(outFrame, requestId, None))
          case None =>
            store
              .getHistoryPage(sessionId, limit, None, Some(effectiveMaxBytes))
              .attempt
              .flatMap {
                case Right((msgs, total, offset, _)) =>
                  val (singleCap, frameCap) = effectiveWsCaps(effectiveMaxBytes)
                  val (msgsJson, keptMsgs, finalOffset) = compactHistoryMessagesForWs(msgs, offset, singleCap, frameCap)
                  val finalHasMore = finalOffset > 0
                  val fp = HistoryPageFingerprint.of(keptMsgs, total, finalOffset)
                  store.uiHistoryVersions(sessionId).map { case (revAfter, trimAfter) =>
                    val frameJson = io.circe.Json.obj(
                      "type" -> "historyPage".asJson,
                      "status" -> "ok".asJson,
                      "sessionId" -> sessionId.asJson,
                      "messages" -> msgsJson.asJson,
                      "total" -> total.asJson,
                      "offset" -> finalOffset.asJson,
                      "hasMore" -> finalHasMore.asJson,
                      "windowVersion" -> revAfter.asJson,
                      "trimVersion" -> trimAfter.asJson,
                      // M2 缓存语义小刀（v2 §3.1 ① · 历史页行）：页指纹（append-only 历史
                      // 的对账键；语义与「候作者裁」边界见 HistoryPageFingerprint 头注）。
                      "pageFingerprint" -> fp
                    )
                    val sameSnapshot = revAfter > 0L && (revAfter == revBefore || (revBefore == 0L && revAfter == 1L))
                    if sameSnapshot then
                      wsHistoryPageCache.put(
                        cacheKey,
                        CachedWsHistoryPage(
                          new java.lang.ref.WeakReference(store),
                          revAfter,
                          trimAfter,
                          total,
                          finalOffset,
                          finalHasMore,
                          fp,
                          frameJson
                        )
                      )
                    val outFrame = negotiateHistoryFrame(
                      sessionId,
                      total,
                      finalOffset,
                      finalHasMore,
                      fp,
                      frameJson,
                      limit,
                      knownFingerprint,
                      revAfter,
                      trimAfter
                    )
                    withRequestEcho(outFrame, requestId, None)
                  }
                case Left(err) =>
                  IO.pure(
                    historyPageErrorFrame(
                      sessionId,
                      "retryable",
                      Option(err.getMessage).getOrElse("history read failed"),
                      requestId,
                      None,
                      Some(revBefore),
                      Some(trimBefore),
                      None
                    )
                  )
              }
      }
    else
      store
        .getHistoryPage(sessionId, limit, beforeIndex, Some(effectiveMaxBytes))
        .attempt
        .flatMap {
          case Right((msgs, total, offset, _)) =>
            store.uiHistoryVersions(sessionId).map { case (revAfter, trimAfter) =>
              val staleTrim = expectedTrimVersion.exists(_ != trimAfter)
              val staleBounds = requestId.isDefined && beforeIndex.exists(_ > total)
              if staleTrim || staleBounds then
                historyPageErrorFrame(
                  sessionId,
                  "cursor_stale",
                  "history cursor is stale",
                  requestId,
                  beforeIndex,
                  Some(revAfter),
                  Some(trimAfter),
                  Some(total)
                )
              else
                val (singleCap, frameCap) = effectiveWsCaps(effectiveMaxBytes)
                val (msgsJson, keptMsgs, finalOffset) = compactHistoryMessagesForWs(msgs, offset, singleCap, frameCap)
                val finalHasMore = finalOffset > 0
                val fp = HistoryPageFingerprint.of(keptMsgs, total, finalOffset)
                val outFrame =
                  if knownFingerprint.contains(fp) then
                    unchangedHistoryFrame(sessionId, total, finalOffset, finalHasMore, fp, revAfter, trimAfter)
                  else
                    io.circe.Json.obj(
                      "type" -> "historyPage".asJson,
                      "status" -> "ok".asJson,
                      "sessionId" -> sessionId.asJson,
                      "messages" -> msgsJson.asJson,
                      "total" -> total.asJson,
                      "offset" -> finalOffset.asJson,
                      "hasMore" -> finalHasMore.asJson,
                      "windowVersion" -> revAfter.asJson,
                      "trimVersion" -> trimAfter.asJson,
                      "pageFingerprint" -> fp
                    )
                withRequestEcho(outFrame, requestId, beforeIndex)
            }
          case Left(err) =>
            IO.pure(
              historyPageErrorFrame(
                sessionId,
                "retryable",
                Option(err.getMessage).getOrElse("history read failed"),
                requestId,
                beforeIndex,
                None,
                None,
                None
              )
            )
        }

  private def handleGetHistory(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val sessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    // 刀三·爆炸保护（不是流量控制）：limit 只夹**上界** MaxHistoryPage；缺省/坏值/
    // ≤0 回落默认 50（今日行为逐字节不变），无 TTL、无丢弃、无常态限流。
    val limit = clampHistoryLimit(json.hcursor.downField("limit").as[Int].toOption)
    val beforeIndex = json.hcursor.downField("beforeIndex").as[Option[Int]].getOrElse(None)
    val maxBytes = json.hcursor.downField("maxBytes").as[Option[Int]].getOrElse(None).filter(_ > 0)
    val effectiveMaxBytes = maxBytes.map(m => math.min(m, DefaultHistoryMaxBytes)).getOrElse(DefaultHistoryMaxBytes)
    val knownFingerprint = json.hcursor.downField("knownFingerprint").focus.filter(!_.isNull)
    val requestId = json.hcursor.downField("requestId").as[Option[String]].getOrElse(None).filter(_.nonEmpty)
    val expectedTrimVersion = json.hcursor.downField("expectedTrimVersion").as[Option[Long]].getOrElse(None)
    if sessionId.nonEmpty then
      fetchHistoryPageFrame(
        sharedResources.sessionStore,
        sessionId,
        limit,
        beforeIndex,
        effectiveMaxBytes,
        knownFingerprint,
        requestId,
        expectedTrimVersion
      ).flatMap { frame =>
        NfFileRoutes.recordWsHistoryBytes(frame.noSpaces.getBytes("UTF-8").length.toLong)
        val isSuccessPage = frame.hcursor.downField("type").as[String].contains("historyPage")
        wsSend(frame) *> (
          if beforeIndex.isEmpty && isSuccessPage then replayPendingAsks(sessionId, wsSend)
          else IO.unit
        )
      }.handleErrorWith { e =>
        wsSend(
          io.circe.Json
            .obj("type" -> "error".asJson, "message" -> s"getHistory failed: ${e.getMessage}".asJson)
        )
      }
    else IO.unit
    end if
  end handleGetHistory

  private def handleLocateHistoryAnchor(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val c = json.hcursor
    val sessionId = c.downField("sessionId").as[String].getOrElse("")
    val requestId = c.downField("requestId").as[Option[String]].getOrElse(None).filter(_.nonEmpty)
    val ts = c.downField("ts").as[Option[Long]].getOrElse(None).filter(_ > 0L)
    val role = c.downField("role").as[Option[String]].getOrElse(None).filter(_.nonEmpty)
    val textPrefix = c.downField("textPrefix").as[Option[String]].getOrElse(None).filter(_.nonEmpty)
    val currentOffset = c.downField("currentOffset").as[Option[Int]].getOrElse(None)
    if sessionId.isEmpty then IO.unit
    else
      sharedResources.sessionStore
        .locateUiMessageIndex(sessionId, ts, role, textPrefix)
        .flatMap {
          case None =>
            wsSend(
              Json
                .obj(
                  "type" -> "historyAnchorResult".asJson,
                  "sessionId" -> sessionId.asJson,
                  "found" -> false.asJson
                )
                .deepMerge(requestId.fold(Json.obj())(rid => Json.obj("requestId" -> rid.asJson)))
            )
          case Some((idx, total)) =>
            val (targetBefore, targetLimit, replaceMode) = currentOffset match
              case Some(curOff) if idx < curOff && (curOff - math.max(0, idx - 10)) <= MaxHistoryPage =>
                val startIdx = math.max(0, idx - 10)
                (Some(curOff), curOff - startIdx, false)
              case _ =>
                val endIdx = math.min(total, math.max(idx + 25, 50))
                val startIdx = math.max(0, idx - 25)
                (Some(endIdx), math.min(MaxHistoryPage, math.max(50, endIdx - startIdx)), true)
            fetchHistoryPageFrame(
              sharedResources.sessionStore,
              sessionId,
              targetLimit,
              targetBefore,
              DefaultHistoryMaxBytes,
              None,
              requestId,
              None
            ).flatMap { pageFrame =>
              wsSend(
                Json
                  .obj(
                    "type" -> "historyAnchorResult".asJson,
                    "sessionId" -> sessionId.asJson,
                    "found" -> true.asJson,
                    "index" -> idx.asJson,
                    "total" -> total.asJson,
                    "replace" -> replaceMode.asJson,
                    "page" -> pageFrame
                  )
                  .deepMerge(requestId.fold(Json.obj())(rid => Json.obj("requestId" -> rid.asJson)))
              )
            }
        }
        .handleErrorWith { e =>
          wsSend(
            Json
              .obj(
                "type" -> "historyAnchorResult".asJson,
                "sessionId" -> sessionId.asJson,
                "found" -> false.asJson,
                "error" -> Option(e.getMessage).getOrElse("locate failed").asJson
              )
              .deepMerge(requestId.fold(Json.obj())(rid => Json.obj("requestId" -> rid.asJson)))
          )
        }
    end if
  end handleLocateHistoryAnchor

  private def handleListAgents(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    agentService.listAgents.flatMap { agents =>
      val agentsJson = agents.map { a =>
        io.circe.Json.obj(
          "name" -> a.name.asJson,
          "description" -> a.description.asJson,
          "displayName" -> a.displayName.getOrElse(a.name).asJson,
          "avatar" -> a.avatar.asJson,
          "tools" -> a.tools.asJson
        )
      }
      wsSend(
        io.circe.Json.obj(
          "type" -> "agentList".asJson,
          "agents" -> agentsJson.asJson
        )
      )
    }
  end handleListAgents

  private def handleListAgentSessions(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val agentName = parse(text).flatMap(_.hcursor.downField("name").as[String]).getOrElse("")
    if agentName.nonEmpty then sendAgentSessionListByName(wsSend, agentName)
    else IO.unit
    end if

  private def handleListSessions(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // Manual trigger for re-fetching the unified session list on WS
    // reconnect (sessions may have been created/removed while the
    // frontend was disconnected). Same payload as the initial push.
    sessionService.sendSessionList(wsSend, RootAgentIdentity.Name)

  private def handleCreateAgentSession(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val agentName = parse(text).flatMap(_.hcursor.downField("name").as[String]).getOrElse("")
    if agentName.nonEmpty then
      (for
        defnOpt <- sharedResources.agentLibrary.get(agentName)
        defn <- IO.fromOption(defnOpt)(new RuntimeException(s"Agent not found: $agentName"))
        meta <- sessionService.createSession(
          s"Agent: ${defn.displayName.getOrElse(defn.name)}",
          agentName = Some(agentName)
        )
        _ <- sessionService.switchSession(meta.id)
        _ <- sessionService.sendSessionList(wsSend, agentName)
      yield ()).handleErrorWith { e =>
        wsSend(io.circe.Json.obj("type" -> "error".asJson, "message" -> e.getMessage.asJson))
      }
    else IO.unit
  end handleCreateAgentSession

end WsSessionChatHandlers
