// scalafix:off DisableSyntax.return
package nebflow.core.mcp

import io.circe.*
import io.circe.syntax.*
import nebflow.shared.NebflowLogger

import java.nio.charset.StandardCharsets

/**
 * MCP Interactive Card Protocol (`stand.mcp.card/v1`).
 *
 * Pure protocol codec, schema validator, and authoritative diff engine.
 * Zero arbitrary script execution; normal MCP tools without `status == "pending_user_action"`
 * pass through as `McpCallOutcome.Normal` untouched.
 */
object McpCardProtocol:
  private val logger = NebflowLogger.forName("nebflow.mcp.cards")

  val ProtocolVersion = "1.0"
  val DefaultTimeoutSec = 86400L // 24 hours
  val MinTimeoutSec = 1L
  val MaxTimeoutSec = 604800L // 7 days
  val MaxFields = 50
  val MaxFieldValueBytes = 65536 // 64 KiB
  val MaxPayloadBytes = 262144 // 256 KiB

  /** 已实现渲染语义的卡片类型。未知类型**拒绝渲染**（插件协议修复批 2026-12-03 作者裁定①）。 */
  val SupportedCardTypes: Set[String] = Set("structured_confirm")

  val SupportedFieldTypes: Set[String] = Set("text", "textarea", "email_list", "number", "boolean", "select")
  val SupportedDecisions: Set[String] = Set("confirm", "cancel", "timeout")

  private val EmailRegex = """^[^\s@]+@[^\s@]+\.[^\s@]+$""".r

  case class McpCardFieldOption(value: String, label: String)

  object McpCardFieldOption:
    given Codec[McpCardFieldOption] = io.circe.generic.semiauto.deriveCodec

  case class McpCardField(
    key: String,
    label: String,
    `type`: String,
    editable: Boolean = true,
    required: Boolean = false,
    value: Json = Json.Null,
    options: Option[List[McpCardFieldOption]] = None,
    maxLength: Option[Int] = None,
    maxItems: Option[Int] = None,
    min: Option[Double] = None,
    max: Option[Double] = None
  )

  object McpCardField:

    given Encoder[McpCardField] = Encoder.instance { f =>
      val base = JsonObject(
        "key" -> f.key.asJson,
        "label" -> f.label.asJson,
        "type" -> f.`type`.asJson,
        "editable" -> f.editable.asJson,
        "required" -> f.required.asJson,
        "value" -> f.value
      )
      val withOpts = f.options.fold(base)(o => base.add("options", o.asJson))
      val withMaxLen = f.maxLength.fold(withOpts)(m => withOpts.add("maxLength", m.asJson))
      val withMaxItems = f.maxItems.fold(withMaxLen)(m => withMaxLen.add("maxItems", m.asJson))
      val withMin = f.min.fold(withMaxItems)(m => withMaxItems.add("min", m.asJson))
      val withMax = f.max.fold(withMin)(m => withMin.add("max", m.asJson))
      Json.fromJsonObject(withMax)
    }

    given Decoder[McpCardField] = Decoder.instance { c =>
      for
        key <- c.downField("key").as[String]
        label <- c.downField("label").as[String]
        ftype <- c.downField("type").as[String]
        editable <- c.downField("editable").as[Option[Boolean]].map(_.getOrElse(true))
        required <- c.downField("required").as[Option[Boolean]].map(_.getOrElse(false))
        value = c.downField("value").focus.getOrElse(Json.Null)
        options <- c.downField("options").as[Option[List[McpCardFieldOption]]]
        maxLength <- c.downField("maxLength").as[Option[Int]]
        maxItems <- c.downField("maxItems").as[Option[Int]]
        min <- c.downField("min").as[Option[Double]]
        max <- c.downField("max").as[Option[Double]]
      yield McpCardField(key, label, ftype, editable, required, value, options, maxLength, maxItems, min, max)
    }

  case class McpCardAction(
    id: String,
    label: String,
    style: String = "secondary"
  )

  object McpCardAction:
    given Codec[McpCardAction] = io.circe.generic.semiauto.deriveCodec

  case class McpCardPayload(
    protocolVersion: String = ProtocolVersion,
    cardId: String,
    cardType: String = "structured_confirm",
    title: String,
    revision: Int = 1,
    timeoutSec: Long = DefaultTimeoutSec,
    fields: List[McpCardField],
    actions: List[McpCardAction] = List(
      McpCardAction("confirm", "确认", "primary"),
      McpCardAction("cancel", "取消", "secondary")
    ),
    fallbackText: Option[String] = None
  ):
    def initialValues: Map[String, Json] = fields.map(f => f.key -> f.value).toMap

  object McpCardPayload:

    given Encoder[McpCardPayload] = Encoder.instance { p =>
      val obj = JsonObject(
        "protocolVersion" -> p.protocolVersion.asJson,
        "status" -> "pending_user_action".asJson,
        "cardId" -> p.cardId.asJson,
        "cardType" -> p.cardType.asJson,
        "title" -> p.title.asJson,
        "revision" -> p.revision.asJson,
        "timeoutSec" -> p.timeoutSec.asJson,
        "fields" -> p.fields.asJson,
        "actions" -> p.actions.asJson
      )
      Json.fromJsonObject(p.fallbackText.fold(obj)(ft => obj.add("fallbackText", ft.asJson)))
    }

    given Decoder[McpCardPayload] = Decoder.instance { c =>
      for
        pv <- c.downField("protocolVersion").as[Option[String]].map(_.getOrElse(ProtocolVersion))
        cardId <- c.downField("cardId").as[String]
        cardType <- c.downField("cardType").as[Option[String]].map(_.getOrElse("structured_confirm"))
        title <- c.downField("title").as[String]
        rev <- c.downField("revision").as[Option[Int]].map(_.getOrElse(1))
        tSec <- c.downField("timeoutSec").as[Option[Long]].map(_.getOrElse(DefaultTimeoutSec))
        fields <- c.downField("fields").as[List[McpCardField]]
        actions <- c
          .downField("actions")
          .as[Option[List[McpCardAction]]]
          .map(
            _.getOrElse(
              List(
                McpCardAction("confirm", "确认", "primary"),
                McpCardAction("cancel", "取消", "secondary")
              )
            )
          )
        fallbackText <- c.downField("fallbackText").as[Option[String]]
      yield McpCardPayload(pv, cardId, cardType, title, rev, tSec, fields, actions, fallbackText)
    }

  case class McpCardDiffEntry(
    op: String,
    before: Json,
    after: Json
  )

  object McpCardDiffEntry:
    given Codec[McpCardDiffEntry] = io.circe.generic.semiauto.deriveCodec

  case class McpCardDiff(
    changedCount: Int,
    fields: Map[String, McpCardDiffEntry]
  )

  object McpCardDiff:
    val empty: McpCardDiff = McpCardDiff(0, Map.empty)
    given Codec[McpCardDiff] = io.circe.generic.semiauto.deriveCodec

  enum McpCallOutcome:
    case Normal(text: String, isError: Boolean)
    case PendingCard(card: McpCardPayload, rawResult: Json)
    case MalformedCard(error: String)

    /**
     * 不带挂起语义的「未渲染卡片」：载荷声明了宿主不认识的 `cardType`。
     * 工具调用**不挂起**，结果以纯文本（插件给的 fallbackText，或一句可读说明）回模型。
     * 插件协议修复批 2026-12-03 作者裁定①：未知类型以前被静默当 `structured_confirm`
     * 渲染＝拼错类型/新类型误降级，宿主改判「拒渲染 + 纯文本回落 + 带 cardType 的日志」。
     */
    case UnsupportedCard(cardType: String, text: String)

  def extractContentText(result: Json): String =
    val content = result.hcursor.downField("content").as[List[Json]].getOrElse(Nil)
    content
      .flatMap { c =>
        c.hcursor
          .downField("text")
          .as[String]
          .toOption
          .orElse(c.hcursor.downField("data").as[String].toOption)
      }
      .mkString("\n")

  /**
   * Parse `tools/call` JSON-RPC result into `McpCallOutcome`.
   * Normal MCP tools are completely unaffected.
   */
  def parseCallToolResult(resultOpt: Option[Json], errorOpt: Option[JsonRpcError]): McpCallOutcome =
    resultOpt match
      case None =>
        errorOpt match
          case Some(err) => McpCallOutcome.Normal(s"[MCP Error ${err.code}] ${err.message}", isError = true)
          case None => McpCallOutcome.Normal("", isError = false)
      case Some(result) =>
        val isErr = result.hcursor.downField("isError").as[Boolean].getOrElse(false)
        val candidateJsonOpt: Option[Json] =
          result.hcursor
            .downField("structuredContent")
            .focus
            .filter(_.isObject)
            .orElse {
              if result.hcursor.downField("status").as[String].toOption.contains("pending_user_action") then
                Some(result)
              else None
            }
            .orElse {
              val firstText = result.hcursor
                .downField("content")
                .downArray
                .downField("text")
                .as[String]
                .toOption
              firstText.flatMap { t =>
                val trimmed = t.trim
                if trimmed.startsWith("{") && trimmed.contains("pending_user_action") then
                  io.circe.parser.parse(trimmed).toOption
                else None
              }
            }

        candidateJsonOpt match
          case Some(cand) if cand.hcursor.downField("status").as[String].toOption.contains("pending_user_action") =>
            val fallback = Option(extractContentText(result)).filter(_.nonEmpty)
            val cardType = cand.hcursor.downField("cardType").as[String].toOption.getOrElse("structured_confirm")
            if !SupportedCardTypes.contains(cardType) then
              // ① 未知 cardType：不渲染、不挂起，纯文本回落，日志带 cardType（可归因到具体插件类型）。
              val declaredFallback =
                cand.hcursor.downField("fallbackText").as[String].toOption.filter(_.trim.nonEmpty).orElse(fallback)
              val text = declaredFallback.getOrElse {
                val title = cand.hcursor.downField("title").as[String].toOption.getOrElse("")
                val titlePart = if title.trim.nonEmpty then s"「${title.trim}」" else ""
                s"[卡片未渲染] 宿主不支持的卡片类型 \"$cardType\"$titlePart" +
                  s"（支持：${SupportedCardTypes.toList.sorted.mkString(", ")}）"
              }
              logger.warn(
                s"MCP card NOT rendered: unsupported cardType='$cardType' " +
                  s"(supported: ${SupportedCardTypes.toList.sorted.mkString(", ")}) — tool result falls back to plain text"
              )
              McpCallOutcome.UnsupportedCard(cardType, text)
            else
              validateCardJson(cand, fallback) match
                case Right(card) => McpCallOutcome.PendingCard(card, result)
                case Left(err) => McpCallOutcome.MalformedCard(err)
          case _ =>
            McpCallOutcome.Normal(extractContentText(result), isError = isErr)

  def validateCardJson(json: Json, fallbackText: Option[String] = None): Either[String, McpCardPayload] =
    val byteLen = json.noSpaces.getBytes(StandardCharsets.UTF_8).length
    if byteLen > MaxPayloadBytes then return Left(s"Card payload exceeds max size ($byteLen > $MaxPayloadBytes bytes)")

    json.as[McpCardPayload] match
      case Left(err) => Left(s"Invalid card schema: ${err.message}")
      case Right(raw) =>
        val cardId = raw.cardId.trim
        val title = raw.title.trim
        if !SupportedCardTypes.contains(raw.cardType) then
          Left(
            s"Unsupported cardType '${raw.cardType}' (supported: ${SupportedCardTypes.toList.sorted.mkString(", ")})"
          )
        else if cardId.isEmpty || cardId.length > 128 then Left("cardId must be 1..128 non-empty characters")
        else if title.isEmpty || title.length > 200 then Left("title must be 1..200 non-empty characters")
        else if raw.fields.isEmpty || raw.fields.size > MaxFields then Left(s"fields must contain 1..$MaxFields items")
        else if raw.fields.map(_.key).distinct.size != raw.fields.size then Left("fields contain duplicate keys")
        else
          val fieldErrors = raw.fields.flatMap(validateFieldSpec)
          if fieldErrors.nonEmpty then Left(fieldErrors.head)
          else
            val clampedTimeout = math.max(MinTimeoutSec, math.min(MaxTimeoutSec, raw.timeoutSec))
            val cleanActions =
              if raw.actions.isEmpty then
                List(McpCardAction("confirm", "确认", "primary"), McpCardAction("cancel", "取消", "secondary"))
              else raw.actions.take(5)
            Right(
              raw.copy(
                cardId = cardId,
                title = title,
                timeoutSec = clampedTimeout,
                actions = cleanActions,
                fallbackText = raw.fallbackText.orElse(fallbackText)
              )
            )

  private def validateFieldSpec(f: McpCardField): Option[String] =
    if f.key.trim.isEmpty || f.key.length > 64 then Some(s"Invalid field key '${f.key}'")
    else if f.label.trim.isEmpty || f.label.length > 100 then Some(s"Invalid label for field '${f.key}'")
    else if !SupportedFieldTypes.contains(f.`type`) then Some(s"Unsupported field type '${f.`type`}' for '${f.key}'")
    else
      val valBytes = f.value.noSpaces.getBytes(StandardCharsets.UTF_8).length
      if valBytes > MaxFieldValueBytes then Some(s"Initial value for '${f.key}' exceeds $MaxFieldValueBytes bytes")
      else validateFieldValue(f, f.value).left.toOption

  /**
   * Validates submitted values against the card's field schema and
   * authoritatively recomputes diff (`initialData` vs validated `finalValues`).
   * Any client-submitted diff is completely ignored; non-editable fields retain initial values.
   */
  def validateAndComputeDiff(
    card: McpCardPayload,
    submittedValues: Map[String, Json],
    decision: String
  ): Either[String, (Map[String, Json], McpCardDiff)] =
    if !SupportedDecisions.contains(decision) then Left(s"Unsupported decision: $decision")
    else if decision != "confirm" then Right((card.initialValues, McpCardDiff.empty))
    else
      val initAcc: Either[String, (List[(String, Json)], Map[String, McpCardDiffEntry])] =
        Right((Nil, Map.empty))
      card.fields
        .foldLeft(initAcc) { (accEither, field) =>
          accEither.flatMap { case (pairs, diffEntries) =>
            val candidateVal =
              if !field.editable then field.value
              else submittedValues.getOrElse(field.key, field.value)
            validateFieldValue(field, candidateVal).map { normalizedVal =>
              val nextPairs = (field.key -> normalizedVal) :: pairs
              val nextDiff =
                if normalizedVal != field.value then
                  diffEntries + (field.key -> McpCardDiffEntry("modified", field.value, normalizedVal))
                else diffEntries
              (nextPairs, nextDiff)
            }
          }
        }
        .flatMap { case (revPairs, diffEntries) =>
          val finalMap = revPairs.reverse.toMap
          val diff = McpCardDiff(diffEntries.size, diffEntries)
          val totalBytes =
            Json.fromJsonObject(JsonObject.fromMap(finalMap)).noSpaces.getBytes(StandardCharsets.UTF_8).length +
              diff.asJson.noSpaces.getBytes(StandardCharsets.UTF_8).length
          if totalBytes > MaxPayloadBytes then
            Left(s"Final values and diff exceed max payload size ($totalBytes > $MaxPayloadBytes bytes)")
          else Right((finalMap, diff))
        }

  def validateFieldValue(field: McpCardField, value: Json): Either[String, Json] =
    val bytes = value.noSpaces.getBytes(StandardCharsets.UTF_8).length
    if bytes > MaxFieldValueBytes then return Left(s"字段「${field.label}」内容过大（超过 ${MaxFieldValueBytes / 1024} KiB）")

    field.`type` match
      case "text" | "textarea" =>
        value.as[String] match
          case Left(_) => Left(s"字段「${field.label}」必须是文本")
          case Right(s) =>
            val trimmed = if field.`type` == "text" then s.trim else s
            if field.required && trimmed.trim.isEmpty then Left(s"字段「${field.label}」不能为空")
            else if field.maxLength.exists(m => trimmed.length > m) then
              Left(s"字段「${field.label}」长度不能超过 ${field.maxLength.get} 字符")
            else Right(Json.fromString(trimmed))

      case "email_list" =>
        value.as[List[String]] match
          case Left(_) => Left(s"字段「${field.label}」必须是邮箱列表")
          case Right(rawList) =>
            val cleaned = rawList.map(_.trim).filter(_.nonEmpty).distinct
            if field.required && cleaned.isEmpty then Left(s"字段「${field.label}」至少需要一个邮箱")
            else if field.maxItems.exists(m => cleaned.size > m) then
              Left(s"字段「${field.label}」最多允许 ${field.maxItems.get} 个邮箱")
            else
              cleaned.find(e => EmailRegex.findFirstIn(e).isEmpty) match
                case Some(bad) => Left(s"字段「${field.label}」包含无效邮箱：$bad")
                case None => Right(cleaned.asJson)

      case "number" =>
        value.as[Double] match
          case Left(_) => Left(s"字段「${field.label}」必须是数字")
          case Right(n) =>
            if n.isNaN || n.isInfinite then Left(s"字段「${field.label}」必须是有限数字")
            else if field.min.exists(m => n < m) then Left(s"字段「${field.label}」不能小于 ${field.min.get}")
            else if field.max.exists(m => n > m) then Left(s"字段「${field.label}」不能大于 ${field.max.get}")
            else Right(value)

      case "boolean" =>
        value.as[Boolean] match
          case Left(_) => Left(s"字段「${field.label}」必须是布尔值")
          case Right(b) => Right(Json.fromBoolean(b))

      case "select" =>
        value.as[String] match
          case Left(_) => Left(s"字段「${field.label}」必须是字符串选项")
          case Right(s) =>
            if field.required && s.trim.isEmpty then Left(s"字段「${field.label}」必须选择一项")
            else if field.options.exists(opts => opts.nonEmpty && !opts.exists(_.value == s)) then
              Left(s"字段「${field.label}」选项不在允许范围内：$s")
            else Right(Json.fromString(s))

      case other =>
        Left(s"不支持的字段类型：$other")

  def buildCardActionParams(
    cardId: String,
    toolName: String,
    decision: String,
    finalValues: Map[String, Json],
    diff: McpCardDiff,
    originalArguments: JsonObject
  ): JsonObject =
    JsonObject(
      "protocolVersion" -> ProtocolVersion.asJson,
      "cardId" -> cardId.asJson,
      "toolName" -> toolName.asJson,
      "decision" -> decision.asJson,
      "finalValues" -> Json.fromJsonObject(JsonObject.fromMap(finalValues)),
      "diff" -> diff.asJson,
      "originalArguments" -> Json.fromJsonObject(originalArguments)
    )
end McpCardProtocol
