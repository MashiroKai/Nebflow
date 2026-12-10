package nebflow.core

import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.search.SearchIndexService
import nebflow.shared.SessionScope

import java.security.MessageDigest
import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet}
import java.time.format.DateTimeFormatter
import java.time.{Instant, LocalDate, LocalDateTime, ZoneId}

import scala.util.matching.Regex

/**
 * `stand recall` 原生引擎（工具 CLI 原生化批 2026-12-01，作者令：
 * 「stand recall 像这个里面的工具，我都是要做成 cli 的而不是现在这样的
 * python 脚本」）。
 *
 * == 迁移口径 ==
 *
 * python 孪生 `stand recall` 的检索库语义在本对象逐字段移植：
 *   - 库 schema / 写入路径 / FTS5 bigram 影子列 / bm25+近因衰减排序 / 输出
 *     （--json 键序、human 文本形态）与脚本完全兼容——同一 `memory.db` 双向
 *     可读（spec 以 python sqlite3 子进程读 JVM 写出的库为兼容证明）；
 *   - 引擎自身零 python 依赖（xerial sqlite-jdbc，仓库既有依赖与 FTS5 先例
 *     SearchIndexService、只读打开先例 TermDb）；
 *   - 语料分类规则（EXCLUDE_*、SKIP_*、INJECTED_SOURCES、渠道壳解包、派发工件
 *     判据）与脚本逐条同源；迁移完成前 python 脚本仍是开发仓对照实现，
 *     头部已注明被 `stand recall` 取代。
 *
 * == 消费面 ==
 *
 *   - `nebflow.cli.RecallCommand`（`stand recall` 子命令）；
 *   - MemoryRecallDaemon 自动入库（--source auto 同语义）；
 *   - MessageRecordSearchTool / ConversationSearchTool / AskLiveSources.recallHits
 *     进程内检索（外部脚本查找故障面整体退场，legacy systemprop 兼容一版）。
 *
 * == 与脚本的已记偏差（均不破库兼容）==
 *
 *   - rebuild 的 DROP 段落进同一事务（脚本 executescript 隐式 COMMIT）：崩溃
 *     时本实现回滚到重建前完整库，脚本会留下半空库——更安全的方向；
 *   - 非法时间串报 RecallError（脚本整段 traceback）；JSON 数值走 HALF_UP
 *     取整（python round 为银行家舍入，仅在浮点恰半时不同，消费面为 JSON 数值）。
 */
final class RecallError(message: String) extends RuntimeException(message)

object RecallEngine:

  val SchemaVersion: Int = 1

  /** 近因衰减 τ（天，python 孪生 --tau 默认值）。 */
  val DefaultTau: Double = 30.0

  private val PoolMin = 200
  private val PoolMax = 2000

  // ── 检索参数与命中形态 ──────────────────────────────────────────────────

  final case class SearchOpts(
    n: Int = 10,
    context: Int = 1,
    role: Option[String] = None,
    since: Option[String] = None,
    until: Option[String] = None,
    sessionIdPrefix: Option[String] = None,
    tau: Double = DefaultTau,
    noRecency: Boolean = false,
    readonly: Boolean = false
  )

  final case class Neighbor(delta: Int, role: String, ts: Long, text: String)
  final case class Attachment(kind: String, path: String)

  /** 富命中：bm25 原始分 + 近因注记 + 邻句/附件（脚本 print_hits 解出面）。 */
  final case class Hit(
    id: Long,
    sessionId: String,
    ts: Long,
    role: String,
    text: String,
    sessionName: String,
    kind: String,
    score: Double,
    rel: Double,
    ageDays: Double,
    scoreFinal: Double,
    neighbors: List[Neighbor] = Nil,
    attachments: List[Attachment] = Nil
  )

  final case class UpdateStats(
    sessions: Int,
    messages: Int,
    attachments: Int,
    excluded: Int,
    byKind: Map[String, Int],
    totalMessages: Long,
    totalAttachments: Long
  )

  def dbPathOf(dataRoot: os.Path): os.Path = dataRoot / "memory-db" / "memory.db"
  def manifestPathOf(dataRoot: os.Path): os.Path = dataRoot / "memory-db" / "index-manifest.json"

  // ── 语料分类规则（python 孪生逐条同源）────────────────────────────────

  private val ExcludeIdPrefixes: Seq[String] = Seq("external-")
  private val ExcludeNamePrefixes: Seq[String] = Seq("Recovered Session", "=== Flow", "📬 Mail from")

  private val SkipTextPrefixes: Seq[String] =
    Seq("<system-reminder>", "<context-compact", "[Request interrupted", "<context-compa")
  private val InjectedSources: Set[String] = Set("mail", "delegate", "subtask", "flow", "skill", "tool")

  /** python `re.match` 语义：串首锚定（无 MULTILINE 的 `^` 只命中串首）。 */
  private val TaskDispatchPattern = java.util.regex.Pattern.compile(
    "^(You are |You're |你是|## |\\[TASK\\]|\\[RESULT\\]|\\[INTERRUPT\\]|" +
      "\\[chain:|\\[Background task|Start working|Test run|Test:|Quick test|Consolidation|" +
      "Inventory the |Analyze the |Read these |Compare the |Create the file |Here is the |" +
      "EntityBuilder|代码分析完成|物理分析完成|请修复以下|请分析 Team|对 Nebflow 项目当前|" +
      "审查本次架构重构|【新 bug|B6-A9|请为 ~/|<task-board>|Fix the |用户要求|测试通信)"
  )

  private val AttachRe: Regex = "\\[(用户附加文件|用户附加图片):\\s*([^\\]]+)\\]".r

  /**
   * 引用附件行前缀（`ConsoleQuoteResolver.structured` 逐行产出，检索盲区批
   * 2026-12-05）：正文里形如
   * `[引用附件 · file · <name> · 本机可读绝对路径: <path>（客户端声明…） · 原始媒体未随引用注入]`，
   * 跨设备引用则是 `[引用附件 · image · <name> · 本机不可用或跨设备；请重新提供原图 · …]`。
   * 这两行此前**只落在正文文本里**、从不进 attachments 表 ⇒ 文件/媒体检索腿
   * （`queryChatAttachments`）与命中附挂（`attachmentsFor`）都看不见它们，
   * 作者「今天发的文件搜不到」即此。
   */
  private val QuoteAttachPrefix = "[引用附件"

  /** 引用行内的本机路径标记（客户端声明；缺省 = 跨设备/不可用，此时按 name 记账）。 */
  private val QuoteAttachPathMarker = "本机可读绝对路径"

  private def parseQuoteAttachBody(body: String): Option[(String, String, String)] =
    val fields = body.split("·").toList.map(_.trim).filter(_.nonEmpty)
    for kind <- fields.headOption; name <- fields.lift(1) if name.nonEmpty
    yield
      val declared = kind.toLowerCase
      val markerIdx = body.indexOf(QuoteAttachPathMarker)
      val pathOpt =
        if markerIdx < 0 then None
        else
          val rest = body
            .substring(markerIdx + QuoteAttachPathMarker.length)
            .dropWhile(c => c == ':' || c == '：' || c.isWhitespace)
          val cut = rest.indexWhere(c => c == '（' || c == '(')
          val p = (if cut >= 0 then rest.substring(0, cut) else rest).trim
          if p.nonEmpty then Some(p) else None
      val ref = pathOpt.getOrElse(name)
      (inferMediaKind(ref, declared), ref, baseNameOf(name))

  private def quoteAttachmentsOfText(t: String, ts: Long, source: String = "user"): List[AttachmentRow] =
    if !t.contains(QuoteAttachPrefix) then Nil
    else
      t.linesIterator.toList.flatMap { line =>
        val i = line.indexOf(QuoteAttachPrefix)
        if i < 0 then Nil
        else
          val seg = line.substring(i + QuoteAttachPrefix.length)
          val close = seg.indexOf(']')
          val body = if close >= 0 then seg.substring(0, close) else seg
          parseQuoteAttachBody(body).toList.map { case (kind, ref, name) =>
            AttachmentRow(ts, kind, ref, source, name)
          }
      }

  /** 渠道传输壳（作者微信/飞书/网页控制台原话的引擎包裹层）。 */
  private val ChannelShellTagRe: Regex = "</?system-reminder>".r
  private val ChannelMetaLineRe: Regex = "(?m)^[ \\t]*以下消息来自[^\\n]*\\n?".r
  private val ChannelEmptyBulletRe: Regex = "(?m)^[ \\t]*\\d+\\.[ \\t]*(?=\\n|$)".r

  /** 规则外人工裁定（id → (收录?, 理由)）；manifest 透明落盘。当前为空。 */
  private val Overrides: Map[String, (Boolean, String)] = Map.empty

  // ── 会话元数据与消息抽取 ────────────────────────────────────────────────

  private val writeLock = new Object

  /**
   * 记忆召回/`stand recall` 语料：主会话三态 + 人工裁定（画布问答/桥接会话**不**入，
   * 已由 [[nebflow.core.ChatSearchHistorySpec]] 钉死；聊天检索腿见 [[ChatSearchKindsSql]]）。
   */
  private val RecallKindsSql: String = "('main-current','main-compacted','main-legacy','override')"

  private val ChatSearchKindsSql: String =
    "('main-current','main-compacted','main-legacy','override','chat-bridge','canvas-ask','bot','temp')"

  final case class SessionMeta(
    id: String,
    name: String,
    agentName: Option[String],
    createdAt: Long,
    updatedAt: Long,
    hasBridges: Boolean = false,
    sessionKind: Option[String] = None
  )
  final case class Classified(meta: SessionMeta, kind: Option[String], reason: String)
  final case class MessageRow(role: String, ts: Long, text: String)

  final case class AttachmentRow(
    ts: Long,
    kind: String,
    path: String,
    source: String = "user",
    name: String = ""
  )

  private def loadIndex(dataRoot: os.Path): List[SessionMeta] =
    val p = dataRoot / "sessions" / "_index.json"
    if !os.exists(p) then throw RecallError(s"sessions/_index.json not found under $dataRoot")
    io.circe.parser.parse(os.read(p)) match
      case Left(e) => throw RecallError(s"sessions/_index.json unreadable: $e")
      case Right(json) =>
        json.hcursor.downField("sessions").as[List[Json]].getOrElse(Nil).map { s =>
          val bridges = s.hcursor.downField("bridges").as[Map[String, Json]].toOption.exists(_.nonEmpty)
          val skind = s.hcursor
            .downField("sessionKind")
            .as[Json]
            .toOption
            .flatMap(_.asString)
            .map(_.trim.toLowerCase)
            .filter(_.nonEmpty)
          SessionMeta(
            id = s.hcursor.downField("id").as[String].getOrElse(""),
            name = s.hcursor.downField("name").as[String].getOrElse(""),
            // python s.get("agentName")：缺/ null → None（team/子 agent 排除面）
            agentName = s.hcursor.downField("agentName").as[Json].toOption.flatMap(_.asString),
            createdAt = s.hcursor.downField("createdAt").as[Long].getOrElse(0L),
            updatedAt = s.hcursor.downField("updatedAt").as[Long].getOrElse(0L),
            hasBridges = bridges,
            sessionKind = skind
          )
        }

  def classifySessions(indexSessions: List[SessionMeta], dataRoot: os.Path): List[Classified] =
    indexSessions.map { s =>
      val sid = s.id
      val name = s.name
      Overrides.get(sid) match
        case Some((inc, why)) => Classified(s, if inc then Some("override") else None, why)
        case None =>
          if !SessionScope.isMainSession(sid) then Classified(s, None, s"后台/节点会话排除（$sid）")
          else if s.sessionKind.contains("bot") || sid.startsWith("bot-sess-") then Classified(s, Some("bot"), "Bot 会话")
          else if s.sessionKind.contains("temp") then Classified(s, Some("temp"), "临时会话")
          else if s.agentName.contains("Nebula") then Classified(s, Some("main-current"), "agentName=Nebula（当前根会话）")
          else if s.agentName.isDefined then Classified(s, None, s"agentName=${s.agentName.get}（team/子 agent 会话）")
          else if ExcludeIdPrefixes.exists(sid.startsWith) then Classified(s, None, "外部执行器会话")
          else if s.hasBridges then Classified(s, Some("chat-bridge"), "Bot 桥接会话")
          else
            ExcludeNamePrefixes.find(name.startsWith) match
              case Some(p) => Classified(s, None, s"排除名前缀「$p」")
              case None =>
                if name.startsWith("<context-compact") then
                  Classified(s, Some("main-compacted"), "主会话压缩续篇（采样验证为主 agent 对话）")
                else
                  firstRealUserText(sid, dataRoot) match
                    case None => Classified(s, None, "无真实用户文本（工具结果/思考碎片或空会话）")
                    case Some(first) =>
                      val m = TaskDispatchPattern.matcher(first.strip())
                      if m.find() then Classified(s, None, s"派发/节点/广播工件（首用户文本命中「${m.group(0).take(12)}…」）")
                      else Classified(s, Some("main-legacy"), "多会话时代用户↔主 agent 聊天")
    }

  /** 首条真实用户文本（跳 system-reminder / context-compact / 注入 / 纯工具结果；不剥壳，脚本同）。 */
  private def firstRealUserText(sid: String, dataRoot: os.Path): Option[String] =
    val path = dataRoot / "sessions" / s"$sid.json"
    if !os.exists(path) then None
    else
      readSessionFile(path)
        .collectFirst {
          // python 真值语义：source 空串不算注入
          case m if msgRole(m).contains("user") && !msgSource(m).exists(_.nonEmpty) =>
            textOf(msgContent(m))
        }
        .filter(t => t.nonEmpty && !SkipTextPrefixes.exists(t.startsWith))

  private def readSessionFile(path: os.Path): List[Json] =
    try
      io.circe.parser.parse(os.read(path)) match
        case Left(_) => Nil
        case Right(jsons) => jsons.asArray.fold(Nil)(_.toList)
    catch case _: Throwable => Nil

  private def msgRole(m: Json): Option[String] = m.hcursor.downField("role").as[Json].toOption.flatMap(_.asString)
  private def msgSource(m: Json): Option[String] = m.hcursor.downField("source").as[Json].toOption.flatMap(_.asString)
  private def msgContent(m: Json): Json = m.hcursor.downField("content").as[Json].toOption.getOrElse(Json.Null)

  /** python text_of：str 原样；list → type=="text" 块的 text 以 \n 连接；其余 ""。 */
  private def textOf(content: Json): String =
    if content.isString then content.asString.getOrElse("")
    else if content.isArray then
      content.asArray
        .fold(Nil)(_.toList)
        .filter(b => b.hcursor.downField("type").as[Json].toOption.flatMap(_.asString).contains("text"))
        .map(b => b.hcursor.downField("text").as[Json].toOption.flatMap(_.asString).getOrElse(""))
        .mkString("\n")
    else ""

  /**
   * 渠道壳解包（2026-10-27 盲区修复孪生）：仅当壳内含「以下消息来自」渠道帧才
   * 解包：剥壳标 → 去元数据行 → 去空编号残壳，保留作者正文；余文为空 → None
   * （排除）。非壳文本原样 Some。
   */
  private def unwrapChannelShell(t: String): Option[String] =
    if t.isEmpty || !t.stripLeading().startsWith("<system-reminder>") || !t.contains("以下消息来自") then Some(t)
    else
      var body = ChannelShellTagRe.replaceAllIn(t, "")
      body = ChannelMetaLineRe.replaceAllIn(body, "")
      body = ChannelEmptyBulletRe.replaceAllIn(body, "")
      val stripped = body.strip
      if stripped.isEmpty then None else Some(stripped)

  private def imageBlocks(content: Json): List[String] =
    if !content.isArray then Nil
    else
      content.asArray
        .fold(Nil)(_.toList)
        .filter(b => b.hcursor.downField("type").as[Json].toOption.flatMap(_.asString).contains("image"))
        .map(b => b.hcursor.downField("mediaType").as[Json].toOption.flatMap(_.asString).getOrElse("?"))

  private def baseNameOf(p: String): String =
    val norm = p.replace('\\', '/')
    val i = norm.lastIndexOf('/')
    if i >= 0 then norm.substring(i + 1) else norm

  private def extOf(name: String): String =
    val i = name.lastIndexOf('.')
    if i > 0 then name.substring(i + 1).toLowerCase else ""

  private def inferMediaKind(path: String, explicitKind: String = ""): String =
    val k = explicitKind.trim.toLowerCase
    if k == "image" || k == "video" || k == "link" then k
    else if k == "media" then
      val ext = extOf(path)
      if Set("mp4", "webm", "mov", "m4v", "ogv").contains(ext) then "video" else "image"
    else
      val ext = extOf(path)
      if Set("png", "jpg", "jpeg", "gif", "webp", "avif", "svg", "bmp", "heic").contains(ext) then "image"
      else if Set("mp4", "webm", "mov", "m4v", "ogv").contains(ext) then "video"
      else "file"

  private val LinkRe: Regex = """https?://[^\s<>"'\])`]+""".r

  private def linksOfText(t: String, ts: Long, source: String): List[AttachmentRow] =
    if t == null || (!t.contains("http://") && !t.contains("https://")) then Nil
    else
      LinkRe
        .findAllIn(t)
        .map(_.replaceAll("""[.,;:!?，。；：！？]+$""", ""))
        .filter(_.nonEmpty)
        .toList
        .distinct
        .map(u => AttachmentRow(ts = ts, kind = "link", path = u, source = source, name = u))

  private def attachmentsOfText(t: String, ts: Long, source: String = "user"): List[AttachmentRow] =
    AttachRe.findAllMatchIn(t).toList.map { m =>
      val p = m.group(2).strip
      AttachmentRow(
        ts = ts,
        kind = if m.group(1) == "用户附加文件" then "file" else "image",
        path = p,
        source = source,
        name = baseNameOf(p)
      )
    }

  private def extractPopItemsFromJsonStr(raw: String, ts: Long): List[AttachmentRow] =
    if raw == null || !raw.startsWith("___") || !raw.contains("_JSON___") then Nil
    else
      val idx = raw.indexWhere(c => c == '[' || c == '{')
      if idx < 0 then Nil
      else
        io.circe.parser.decode[List[Json]](raw.drop(idx)).getOrElse(Nil).flatMap { item =>
          val ic = item.hcursor
          val itemType = ic.downField("itemType").as[String].getOrElse("")
          val url = ic.downField("url").as[String].getOrElse("").trim
          val path = ic.downField("path").as[String].getOrElse("").trim
          val title = ic.downField("title").as[String].orElse(ic.downField("name").as[String]).getOrElse("").trim
          if itemType == "url" || url.nonEmpty then
            val ref = if url.nonEmpty then url else path
            if ref.nonEmpty then Some(AttachmentRow(ts, "link", ref, "agent", if title.nonEmpty then title else ref))
            else None
          else if path.nonEmpty then
            val k = ic.downField("kind").as[String].getOrElse("")
            val mk = inferMediaKind(path, k)
            Some(AttachmentRow(ts, mk, path, "agent", if title.nonEmpty then title else baseNameOf(path)))
          else None
        }

  private def extractPopToolUse(input: Json, ts: Long): List[AttachmentRow] =
    val c = input.hcursor
    val out = List.newBuilder[AttachmentRow]
    val title = c.downField("title").as[String].orElse(c.downField("name").as[String]).getOrElse("").trim
    val filePath = c.downField("filePath").as[String].orElse(c.downField("path").as[String]).getOrElse("").trim
    if filePath.nonEmpty then
      val k = c.downField("kind").as[String].getOrElse("")
      out += AttachmentRow(
        ts,
        inferMediaKind(filePath, k),
        filePath,
        "agent",
        if title.nonEmpty then title else baseNameOf(filePath)
      )
    val url = c.downField("url").as[String].getOrElse("").trim
    if url.nonEmpty then out += AttachmentRow(ts, "link", url, "agent", if title.nonEmpty then title else url)
    c.downField("items").as[List[Json]].getOrElse(Nil).foreach { item =>
      val ic = item.hcursor
      val it = ic.downField("itemType").as[String].getOrElse("")
      val u = ic.downField("url").as[String].getOrElse("").trim
      val p = ic.downField("path").as[String].orElse(ic.downField("filePath").as[String]).getOrElse("").trim
      val t = ic.downField("title").as[String].orElse(ic.downField("name").as[String]).getOrElse("").trim
      if it == "url" || u.nonEmpty then
        val ref = if u.nonEmpty then u else p
        if ref.nonEmpty then out += AttachmentRow(ts, "link", ref, "agent", if t.nonEmpty then t else ref)
      else if p.nonEmpty then
        val k = ic.downField("kind").as[String].getOrElse("")
        out += AttachmentRow(ts, inferMediaKind(p, k), p, "agent", if t.nonEmpty then t else baseNameOf(p))
    }
    out.result()

  /** 消息 → (rows, attachments)；工具结果/thinking/注入全排除（脚本孪生），但补采 Pop/Card 历史卡片。 */
  private def extractMessages(msgs: List[Json]): (List[MessageRow], List[AttachmentRow]) =
    val rows = List.newBuilder[MessageRow]
    val atts = List.newBuilder[AttachmentRow]
    msgs.foreach { m =>
      val role = msgRole(m).getOrElse("")
      val ts = m.hcursor.downField("timestamp").as[Long].getOrElse(0L)
      val content = msgContent(m)
      if role == "user" then
        val src = msgSource(m)
        if content.isArray then
          content.asArray.fold(Nil)(_.toList).foreach { b =>
            if b.hcursor.downField("type").as[String].toOption.contains("tool_result") then
              val rc = b.hcursor.downField("content").as[String].getOrElse("")
              atts ++= extractPopItemsFromJsonStr(rc, ts)
          }
        if !src.exists(InjectedSources.contains) then
          // 引用附件登记独立于文本收录（skip 前缀/壳剥不影响）：控制台引用行是
          // 文件/媒体检索腿唯一的落点（检索盲区批 2026-12-05）。
          val rawText = textOf(content)
          atts ++= quoteAttachmentsOfText(rawText, ts, "user")
          unwrapChannelShell(rawText) match
            case None =>
              imageBlocks(content).foreach(mt =>
                atts += AttachmentRow(ts, "image-inline", s"<inline $mt>", "user", s"<inline $mt>")
              )
            case Some(t) =>
              if t.isEmpty || SkipTextPrefixes.exists(t.startsWith) then
                // 纯附件/图片块消息也可能落在 skip 前缀外——附件登记独立于文本收录
                imageBlocks(content).foreach(mt =>
                  atts += AttachmentRow(ts, "image-inline", s"<inline $mt>", "user", s"<inline $mt>")
                )
              else
                atts ++= attachmentsOfText(t, ts, "user")
                atts ++= linksOfText(t, ts, "user")
                imageBlocks(content).foreach(mt =>
                  atts += AttachmentRow(ts, "image-inline", s"<inline $mt>", "user", s"<inline $mt>")
                )
                rows += MessageRow("user", ts, t)
      else if role == "assistant" then
        if content.isArray then
          content.asArray.fold(Nil)(_.toList).foreach { b =>
            val bt = b.hcursor.downField("type").as[String].getOrElse("")
            val bname = b.hcursor.downField("name").as[String].getOrElse("")
            if bt == "tool_use" && (bname == "Pop" || bname == "Card") then
              val inp = b.hcursor.downField("input").as[Json].getOrElse(Json.Null)
              atts ++= extractPopToolUse(inp, ts)
          }
        val t = textOf(content)
        if t.strip.nonEmpty then
          rows += MessageRow("assistant", ts, t)
          atts ++= attachmentsOfText(t, ts, "agent")
          atts ++= linksOfText(t, ts, "agent")
      // role == system / 其他：不收
    }
    (rows.result(), atts.result())

  /** 从 .ui.json 补采用户附件与 Tool Pop 卡片（保证当前实况卡片 100% 在库）。 */
  private def extractUiArtifacts(uiPath: os.Path): List[AttachmentRow] =
    if !os.isFile(uiPath) then Nil
    else
      val msgs = readSessionFile(uiPath)
      val out = List.newBuilder[AttachmentRow]
      var anchor = 0L
      msgs.foreach { m =>
        val c = m.hcursor
        val mtype = c.downField("type").as[String].getOrElse("")
        val ts = c.downField("timestamp").as[Long].getOrElse(0L)
        if ts > 0L then anchor = ts
        val effTs = if ts > 0L then ts else anchor
        if mtype == "user" then
          val src = if c.downField("injected").as[Boolean].getOrElse(false) then "agent" else "user"
          c.downField("attachments").as[List[Json]].getOrElse(Nil).foreach { att =>
            val ac = att.hcursor
            val at = ac.downField("type").as[String].getOrElse("")
            if at != "ref" && at != "taskRef" then
              val path = ac.downField("path").as[String].getOrElse("").trim
              val name = ac.downField("name").as[String].getOrElse("").trim
              val ref = if path.nonEmpty then path else name
              if ref.nonEmpty then
                val k = if at == "image" || at == "video" then at else "file"
                out += AttachmentRow(effTs, k, ref, src, if name.nonEmpty then name else baseNameOf(ref))
          }
        else if mtype == "tool" then
          val content = c.downField("content").as[String].getOrElse("")
          val popAtts = extractPopItemsFromJsonStr(content, effTs)
          if popAtts.nonEmpty then out ++= popAtts
          else
            val label = c.downField("label").as[String].getOrElse("")
            if label == "Pop" || label == "Card" then
              val inpStr = c.downField("input").as[String].getOrElse("")
              io.circe.parser.parse(inpStr).toOption.foreach(j => out ++= extractPopToolUse(j, effTs))
      }
      out.result()

  /** 会话的全部消息来源：主文件 + compaction 目录的 *-before.json（压缩掉的真历史）。 */
  private def iterSessionSources(sid: String, dataRoot: os.Path): List[os.Path] =
    val main = dataRoot / "sessions" / s"$sid.json"
    val comp = dataRoot / "sessions" / sid / "compaction"
    val compFiles =
      if os.isDir(comp) then os.list(comp).toList.map(_.last).filter(_.endsWith("-before.json")).sorted.map(comp / _)
      else Nil
    main :: compFiles

  // ── bigram 影子列与 FTS 查询构造（python cjk_bigram_text/fts_query 孪生）──

  private val CjkRanges: Seq[(Int, Int)] = Seq(
    (0x4e00, 0x9fff), // CJK 统一表意文字
    (0x3400, 0x4dbf), // 扩展 A
    (0x3040, 0x30ff), // 平假名/片假名
    (0xac00, 0xd7af), // 谚文
    (0xf900, 0xfaff) // 兼容表意文字
  )

  private def isCjk(ch: Char): Boolean =
    val o = ch.toInt
    CjkRanges.exists((lo, hi) => lo <= o && o <= hi)

  private def isAsciiAlnum(ch: Char): Boolean =
    (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')

  /**
   * xerj CJK bigram 分词仿真：CJK 连续串 → 交叠 bigram；其余逐字符交还
   * unicode61 二次切分。索引与查询两侧必须用同一变换（口径单点）。
   */
  private def cjkBigramText(text: String): String =
    val out = scala.collection.mutable.ArrayBuffer.empty[String]
    val run = new StringBuilder
    def flush(): Unit =
      if run.nonEmpty then
        if run.length == 1 then out += run.toString
        else for i <- 0 until run.length - 1 do out += (run.charAt(i).toString + run.charAt(i + 1).toString)
        run.clear()
    text.foreach { ch =>
      if isCjk(ch) then run += ch
      else
        flush()
        out += ch.toString
    }
    flush()
    out.mkString(" ")

  /** 查询侧切分：("cjk"|"ascii", payload)。 */
  private def cjkRuns(query: String): List[(String, String)] =
    val runs = List.newBuilder[(String, String)]
    val run = new StringBuilder
    val buf = new StringBuilder
    def flushAscii(): Unit = if buf.nonEmpty then
      runs += (("ascii", buf.toString)); buf.clear()
    def flushCjk(): Unit = if run.nonEmpty then
      runs += (("cjk", run.toString)); run.clear()
    query.foreach { ch =>
      if ch.isWhitespace then
        flushAscii(); flushCjk()
      else if isCjk(ch) then
        flushAscii(); run += ch
      else
        flushCjk(); buf += ch
    }
    flushAscii()
    flushCjk()
    runs.result()

  /**
   * FTS5 MATCH 表达式（渐进放宽 AND → OR；单字 CJK 无谓词 → LIKE 兜底）。
   * 返回 (andExpr, orExpr, likePattern)——python fts_query 孪生。
   */
  private def ftsQuery(query: String): (String, String, String) =
    val parts = List.newBuilder[String]
    val singleChars = List.newBuilder[String]
    cjkRuns(query).foreach {
      case ("cjk", payload) =>
        if payload.length == 1 then singleChars += payload
        else
          val toks = (0 until payload.length - 1).map(i => payload.substring(i, i + 2))
          parts += "\"" + toks.mkString(" ") + "\""
      case ("ascii", payload) =>
        // ASCII → 单字符 phrase（盲区修复 2026-10-27 孪生）：索引侧对非 CJK 逐
        // 字符交还；非 alnum 字符在 unicode61 下不成 token，两侧同弃。
        val tok = payload.filter(isAsciiAlnum)
        if tok.nonEmpty then parts += "\"" + tok.map(_.toString).mkString(" ") + "\""
      case _ => ()
    }
    val ps = parts.result()
    val andExpr = ps.mkString(" ")
    val orExpr = if ps.length > 1 then ps.mkString(" OR ") else ""
    val sc = singleChars.result()
    val likePattern = if sc.nonEmpty && ps.isEmpty then "%" + sc.mkString("%") + "%" else ""
    (andExpr, orExpr, likePattern)

  // ── JDBC 底座（xerial；TermDb 只读 / SearchIndexService FTS5 同款惯例）──

  private val DdlStatements: Seq[String] = Seq(
    "CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT)",
    "CREATE TABLE IF NOT EXISTS sessions(" +
      "session_id TEXT PRIMARY KEY, name TEXT, kind TEXT, reason TEXT, " +
      "agent_name TEXT, created_at INTEGER, updated_at INTEGER, " +
      "msg_count INTEGER DEFAULT 0, first_ts INTEGER, last_ts INTEGER)",
    "CREATE TABLE IF NOT EXISTS messages(" +
      "id INTEGER PRIMARY KEY, " +
      "session_id TEXT NOT NULL REFERENCES sessions(session_id), " +
      "ts INTEGER NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL, " +
      "idx_text TEXT NOT NULL, hash TEXT NOT NULL, " +
      "UNIQUE(session_id, ts, role, hash))",
    "CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, ts, id)",
    "CREATE TABLE IF NOT EXISTS attachments(" +
      "id INTEGER PRIMARY KEY, " +
      "session_id TEXT NOT NULL, message_id INTEGER, ts INTEGER, " +
      "kind TEXT NOT NULL, path TEXT NOT NULL, " +
      "source TEXT DEFAULT 'user', name TEXT DEFAULT '', " +
      "UNIQUE(session_id, ts, kind, path))",
    "CREATE INDEX IF NOT EXISTS idx_attachments_kind_ts ON attachments(kind, ts DESC, id DESC)",
    "CREATE INDEX IF NOT EXISTS idx_messages_ts ON messages(ts DESC, id DESC)",
    "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(" +
      "idx_text, content='messages', content_rowid='id', " +
      "tokenize='unicode61 remove_diacritics 2')"
  )

  private def runDdl(conn: Connection): Unit =
    val st = conn.createStatement()
    try
      DdlStatements.foreach(s => st.execute(s))
      val cols = scala.collection.mutable.Set.empty[String]
      val rs = st.executeQuery("PRAGMA table_info(attachments)")
      try while rs.next() do cols += rs.getString("name")
      finally rs.close()
      if !cols.contains("source") then st.execute("ALTER TABLE attachments ADD COLUMN source TEXT DEFAULT 'user'")
      if !cols.contains("name") then st.execute("ALTER TABLE attachments ADD COLUMN name TEXT DEFAULT ''")
    finally st.close()

  /** journal 模式 = WAL（python 孪生 DDL 首行；**必须在事务开启前**——xerial 探针实证：事务内报 "cannot change into wal mode"）。 */
  private def setJournalWal(conn: Connection): Unit =
    val st = conn.createStatement()
    try
      val rs = st.executeQuery("PRAGMA journal_mode=WAL")
      try rs.next()
      finally rs.close()
    finally st.close()

  private def openDb(dataRoot: os.Path, readonly: Boolean): Connection =
    val db = dbPathOf(dataRoot)
    if readonly then
      if !os.isFile(db) then throw RecallError(s"read-only history index does not exist: $db")
      val cfg = new org.sqlite.SQLiteConfig()
      cfg.setReadOnly(true)
      val conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString, cfg.toProperties)
      setBusyTimeout(conn)
      conn
    else
      os.makeDir.all(dataRoot / "memory-db")
      val conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString)
      setJournalWal(conn)
      conn.setAutoCommit(false)
      runDdl(conn)
      setBusyTimeout(conn)
      conn

  private def setBusyTimeout(conn: Connection): Unit =
    val st = conn.createStatement()
    try st.execute("PRAGMA busy_timeout=10000")
    finally st.close()

  private def setParam(ps: PreparedStatement, idx: Int, v: Any): Unit = v match
    case null => ps.setObject(idx, null)
    case s: String => ps.setString(idx, s)
    case l: Long => ps.setLong(idx, l)
    case i: Int => ps.setLong(idx, i.toLong)
    case d: Double => ps.setDouble(idx, d)
    case other => ps.setObject(idx, other)

  private def execUpdate(conn: Connection, sql: String, params: Seq[Any] = Nil): Int =
    val ps = conn.prepareStatement(sql)
    try
      params.zipWithIndex.foreach((p, i) => setParam(ps, i + 1, p))
      ps.executeUpdate()
    finally ps.close()

  private def queryOne[A](conn: Connection, sql: String, params: Seq[Any] = Nil)(f: ResultSet => A): Option[A] =
    val ps = conn.prepareStatement(sql)
    try
      params.zipWithIndex.foreach((p, i) => setParam(ps, i + 1, p))
      val rs = ps.executeQuery()
      try if rs.next() then Some(f(rs)) else None
      finally rs.close()
    finally ps.close()

  private def queryAll[A](conn: Connection, sql: String, params: Seq[Any] = Nil)(f: ResultSet => A): List[A] =
    val ps = conn.prepareStatement(sql)
    try
      params.zipWithIndex.foreach((p, i) => setParam(ps, i + 1, p))
      val rs = ps.executeQuery()
      val b = List.newBuilder[A]
      try while rs.next() do b += f(rs)
      finally rs.close()
      b.result()
    finally ps.close()

  private def execDdl(conn: Connection, sql: String): Unit =
    val st = conn.createStatement()
    try st.execute(sql)
    finally st.close()

  // ── 索引（--update / --rebuild 共用主体，脚本 reindex 孪生）────────────

  private def discoverCanvasAskSessions(knownIds: Set[String], dataRoot: os.Path): List[SessionMeta] =
    val sessionsDir = dataRoot / "sessions"
    if !os.isDir(sessionsDir) then Nil
    else
      os.list(sessionsDir)
        .toList
        .collect {
          case p if p.last.startsWith("ask-") && p.last.endsWith(".json") && !p.last.endsWith(".ui.json") =>
            p.last.stripSuffix(".json")
          case p if p.last.startsWith("ask-") && p.last.endsWith(".ui.json") =>
            p.last.stripSuffix(".ui.json")
        }
        .distinct
        .filterNot(knownIds.contains)
        .filter(SessionScope.isMainSession)
        .map { sid =>
          val p =
            if os.isFile(sessionsDir / s"$sid.json") then sessionsDir / s"$sid.json"
            else sessionsDir / s"$sid.ui.json"
          val mt = scala.util.Try(os.mtime(p)).getOrElse(0L)
          SessionMeta(sid, "画布问答", None, mt, mt)
        }

  private def upsertOneSession(
    conn: Connection,
    dataRoot: os.Path,
    s: SessionMeta,
    kind: String,
    reason: String,
    incrementalFts: Boolean
  ): (Int, Int) =
    val (rows, baseAtts) =
      iterSessionSources(s.id, dataRoot)
        .map { p => extractMessages(readSessionFile(p)) }
        .foldLeft((List.empty[MessageRow], List.empty[AttachmentRow])) { case ((r1, a1), (r2, a2)) =>
          (r1 ++ r2, a1 ++ a2)
        }
    val uiAtts = extractUiArtifacts(dataRoot / "sessions" / s"${s.id}.ui.json")
    val atts = (baseAtts ++ uiAtts).distinctBy(a => (a.ts, a.kind, a.path))
    if rows.isEmpty && atts.isEmpty then (0, 0)
    else
      val firstTs = if rows.nonEmpty then rows.map(_.ts).min else atts.map(_.ts).min
      val lastTs = if rows.nonEmpty then rows.map(_.ts).max else atts.map(_.ts).max
      val jsonPath = dataRoot / "sessions" / s"${s.id}.json"
      val uiPath = dataRoot / "sessions" / s"${s.id}.ui.json"
      val diskMtime = List(jsonPath, uiPath).filter(os.isFile).map(os.mtime).foldLeft(0L)(math.max)
      val effectiveUpdatedAt = math.max(s.updatedAt, diskMtime)
      execUpdate(
        conn,
        "INSERT INTO sessions VALUES(?,?,?,?,?,?,?,?,?,?) " +
          "ON CONFLICT(session_id) DO UPDATE SET name=excluded.name, kind=excluded.kind, " +
          "reason=excluded.reason, agent_name=excluded.agent_name, created_at=excluded.created_at, " +
          "updated_at=excluded.updated_at, first_ts=excluded.first_ts, last_ts=excluded.last_ts",
        Seq(
          s.id,
          s.name,
          kind,
          reason,
          s.agentName.orNull,
          java.lang.Long.valueOf(s.createdAt),
          java.lang.Long.valueOf(effectiveUpdatedAt),
          java.lang.Long.valueOf(rows.length.toLong),
          java.lang.Long.valueOf(firstTs),
          java.lang.Long.valueOf(lastTs)
        )
      )
      val existingMaxTs =
        queryOne(conn, "SELECT COALESCE(MAX(ts), -1) m FROM messages WHERE session_id=?", Seq(s.id))(_.getLong("m"))
          .getOrElse(-1L)
      val existingAttMaxTs =
        queryOne(conn, "SELECT COALESCE(MAX(ts), -1) m FROM attachments WHERE session_id=?", Seq(s.id))(_.getLong("m"))
          .getOrElse(-1L)
      val deltaRows = if existingMaxTs < 0L then rows else rows.filter(_.ts >= existingMaxTs)
      val deltaAtts = if existingAttMaxTs < 0L then atts else atts.filter(_.ts >= existingAttMaxTs)
      var nNew = 0
      deltaRows.foreach { case MessageRow(role, ts, text) =>
        val idxText = cjkBigramText(text)
        val hash = sha116(text)
        val ins = execUpdate(
          conn,
          "INSERT OR IGNORE INTO messages(session_id,ts,role,text,idx_text,hash) VALUES(?,?,?,?,?,?)",
          Seq(s.id, java.lang.Long.valueOf(ts), role, text, idxText, hash)
        )
        if ins > 0 then
          nNew += ins
          if incrementalFts then
            queryOne(
              conn,
              "SELECT id FROM messages WHERE session_id=? AND ts=? AND role=? AND hash=?",
              Seq(s.id, java.lang.Long.valueOf(ts), role, hash)
            )(_.getLong("id")).foreach { rowId =>
              execUpdate(
                conn,
                "INSERT INTO messages_fts(rowid, idx_text) VALUES(?, ?)",
                Seq(java.lang.Long.valueOf(rowId), idxText)
              )
            }
      }
      deltaAtts.foreach { case AttachmentRow(ts, akind, apath, asource, aname) =>
        val mid = queryOne(
          conn,
          "SELECT id FROM messages WHERE session_id=? AND ts=? AND role='user' ORDER BY id LIMIT 1",
          Seq(s.id, java.lang.Long.valueOf(ts))
        )(_.getLong("id"))
        execUpdate(
          conn,
          "INSERT OR IGNORE INTO attachments(session_id,message_id,ts,kind,path,source,name) VALUES(?,?,?,?,?,?,?)",
          Seq(s.id, mid.map(java.lang.Long.valueOf).orNull, java.lang.Long.valueOf(ts), akind, apath, asource, aname)
        )
      }
      if nNew > 0 || existingMaxTs < 0L then
        val cnt =
          queryOne(conn, "SELECT COUNT(*) c FROM messages WHERE session_id=?", Seq(s.id))(_.getLong("c")).getOrElse(0L)
        execUpdate(conn, "UPDATE sessions SET msg_count=? WHERE session_id=?", Seq(java.lang.Long.valueOf(cnt), s.id))
      (nNew, atts.length)

  def upsertSession(dataRoot: os.Path, sid: String): Unit =
    if !SessionScope.isMainSession(sid) || ExcludeIdPrefixes.exists(sid.startsWith) then ()
    else
      writeLock.synchronized {
        val db = dbPathOf(dataRoot)
        if os.isFile(db) then
          val conn = openDb(dataRoot, readonly = false)
          try
            val idxSessions = scala.util.Try(loadIndex(dataRoot)).getOrElse(Nil)
            idxSessions.find(_.id == sid) match
              case Some(meta) =>
                val c = classifySessions(List(meta), dataRoot).headOption
                c.flatMap(_.kind) match
                  case Some(k) => upsertOneSession(conn, dataRoot, meta, k, c.get.reason, incrementalFts = true)
                  case None => ()
              case None if sid.startsWith("ask-") =>
                val p = dataRoot / "sessions" / s"$sid.json"
                val mt = scala.util.Try(os.mtime(p)).getOrElse(System.currentTimeMillis())
                upsertOneSession(
                  conn,
                  dataRoot,
                  SessionMeta(sid, "画布问答", None, mt, mt),
                  "canvas-ask",
                  "画布问答会话",
                  incrementalFts = true
                )
              case None => ()
            conn.commit()
          catch
            case e: Throwable =>
              try conn.rollback()
              catch case _: Throwable => ()
              throw e
          finally conn.close()
      }

  def update(dataRoot: os.Path, source: String = "manual", rebuild: Boolean = false): UpdateStats =
    writeLock.synchronized {
      os.makeDir.all(dataRoot / "memory-db")
      val conn = DriverManager.getConnection("jdbc:sqlite:" + dbPathOf(dataRoot).toString)
      try
        setJournalWal(conn)
        conn.setAutoCommit(false)
        // 脚本 open_db 语义：每次打开即建表（幂等 IF NOT EXISTS）——--update 与
        // --rebuild 都走同一份 DDL。
        runDdl(conn)
        if rebuild then
          // 脚本同款 drop 全量面；本实现在同一事务内（脚本 executescript 隐式
          // COMMIT——崩溃面差异见文件头「已记偏差」）。
          execDdl(conn, "DROP TABLE IF EXISTS messages_fts")
          execDdl(conn, "DROP TABLE IF EXISTS attachments")
          execDdl(conn, "DROP TABLE IF EXISTS messages")
          execDdl(conn, "DROP TABLE IF EXISTS sessions")
          runDdl(conn)
        val classified = classifySessions(loadIndex(dataRoot), dataRoot)
        val knownIds = classified.map(_.meta.id).toSet
        val canvasAsks = discoverCanvasAskSessions(knownIds, dataRoot)
        var nSessions = 0
        var nMessages = 0
        var nAttachments = 0
        var nExcluded = 0
        val byKind = scala.collection.mutable.Map.empty[String, Int]
        val manifest = List.newBuilder[Json]
        classified.foreach { case Classified(s, kind, reason) =>
          val base = JsonObject(
            "id" -> Json.fromString(s.id),
            "name" -> Json.fromString(s.name.take(80)),
            "kind" -> kind.asJson,
            "reason" -> Json.fromString(reason)
          )
          kind match
            case None =>
              nExcluded += 1
              manifest += Json.fromJsonObject(base)
            case Some(k) =>
              val (nNew, nAtt) = upsertOneSession(conn, dataRoot, s, k, reason, incrementalFts = false)
              if nNew == 0 && nAtt == 0 && queryOne(
                  conn,
                  "SELECT COUNT(*) c FROM messages WHERE session_id=?",
                  Seq(s.id)
                )(_.getLong("c")).getOrElse(0L) == 0L
              then
                nExcluded += 1
                manifest += Json.fromJsonObject(base.add("note", Json.fromString("0 条可收录消息（空/纯工件）")))
              else
                nSessions += 1
                nMessages += nNew
                nAttachments += nAtt
                byKind(k) = byKind.getOrElse(k, 0) + 1
                manifest += Json.fromJsonObject(base.add("indexed_messages", Json.fromInt(nNew)))
          end match
        }
        canvasAsks.foreach { s =>
          val (nNew, nAtt) = upsertOneSession(conn, dataRoot, s, "canvas-ask", "画布问答会话", incrementalFts = false)
          if nNew > 0 || nAtt > 0 then byKind("canvas-ask") = byKind.getOrElse("canvas-ask", 0) + 1
        }
        val nowIso = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
        execUpdate(conn, "INSERT OR REPLACE INTO meta VALUES('schema_version',?)", Seq(String.valueOf(SchemaVersion)))
        execUpdate(conn, "INSERT OR REPLACE INTO meta VALUES('last_update',?)", Seq(nowIso))
        execUpdate(conn, "INSERT OR REPLACE INTO meta VALUES('last_update_source',?)", Seq(source))
        // external-content FTS5 同步：messages 为内容表，FTS 由 'rebuild' 命令全量重导
        execDdl(conn, "INSERT INTO messages_fts(messages_fts) VALUES('rebuild')")
        conn.commit()
        val totalMessages = queryOne(conn, "SELECT COUNT(*) c FROM messages")(_.getLong("c")).getOrElse(0L)
        val totalAttachments = queryOne(conn, "SELECT COUNT(*) c FROM attachments")(_.getLong("c")).getOrElse(0L)
        val stats = Json.obj(
          "sessions" -> Json.fromInt(nSessions),
          "messages" -> Json.fromInt(nMessages),
          "attachments" -> Json.fromInt(nAttachments),
          "excluded" -> Json.fromInt(nExcluded),
          "by_kind" -> Json.obj(byKind.toSeq.map { case (k, v) => k -> Json.fromInt(v) }*)
        )
        val mf = Json.obj(
          "schema_version" -> Json.fromInt(SchemaVersion),
          "last_update_source" -> Json.fromString(source),
          "stats" -> stats,
          "sessions" -> Json.fromValues(manifest.result())
        )
        os.write.over(manifestPathOf(dataRoot), mf.spaces2)
        UpdateStats(nSessions, nMessages, nAttachments, nExcluded, byKind.toMap, totalMessages, totalAttachments)
      catch
        case e: Throwable =>
          try conn.rollback()
          catch case _: Throwable => ()
          throw e
      finally conn.close()
    }

  // ── 检索（脚本 search/fts_search/like_search/neighbors/attachments_for 孪生）──

  private final case class PreHit(
    id: Long,
    sessionId: String,
    ts: Long,
    role: String,
    text: String,
    sessionName: String,
    kind: String,
    score: Double
  )

  private def recencyOn(opts: SearchOpts): Boolean =
    !opts.noRecency && opts.tau > 0 && opts.since.isEmpty && opts.until.isEmpty

  private def filtersSql(opts: SearchOpts): (String, Seq[Any]) =
    val sql = new StringBuilder
    val params = List.newBuilder[Any]
    opts.role.foreach { r =>
      sql.append(" AND m.role=?"); params += r
    }
    opts.sessionIdPrefix.foreach { s =>
      sql.append(" AND m.session_id LIKE ?"); params += (s + "%")
    }
    opts.since.foreach { s =>
      sql.append(" AND m.ts>=?"); params += java.lang.Long.valueOf(parseTimeMs(s))
    }
    opts.until.foreach { u =>
      sql.append(" AND m.ts<=?"); params += java.lang.Long.valueOf(parseTimeMs(u))
    }
    (sql.result(), params.result())

  private def ftsSearch(conn: Connection, opts: SearchOpts, matchExpr: String, limit: Int): List[PreHit] =
    val (extra, eparams) = filtersSql(opts)
    val sql =
      "SELECT m.id, m.session_id, m.ts, m.role, m.text, s.name sname, s.kind, bm25(messages_fts) score " +
        "FROM messages_fts JOIN messages m ON m.id=messages_fts.rowid " +
        s"JOIN sessions s ON s.session_id=m.session_id WHERE s.kind IN $RecallKindsSql AND messages_fts MATCH ?" +
        extra + " ORDER BY score, m.ts DESC LIMIT ?"
    queryAll(conn, sql, Seq(matchExpr) ++ eparams ++ Seq(java.lang.Long.valueOf(limit.toLong)))(preHitOf)

  private def likeSearch(conn: Connection, opts: SearchOpts, likePattern: String, limit: Int): List[PreHit] =
    val (extra, eparams) = filtersSql(opts)
    val sql =
      "SELECT m.id, m.session_id, m.ts, m.role, m.text, s.name sname, s.kind, 0.0 score " +
        s"FROM messages m JOIN sessions s ON s.session_id=m.session_id WHERE s.kind IN $RecallKindsSql AND m.text LIKE ?" +
        extra + " ORDER BY m.ts DESC LIMIT ?"
    queryAll(conn, sql, Seq(likePattern) ++ eparams ++ Seq(java.lang.Long.valueOf(limit.toLong)))(preHitOf)

  private def preHitOf(rs: ResultSet): PreHit = PreHit(
    id = rs.getLong("id"),
    sessionId = rs.getString("session_id"),
    ts = rs.getLong("ts"),
    role = rs.getString("role"),
    text = rs.getString("text"),
    sessionName = rs.getString("sname"),
    kind = rs.getString("kind"),
    score = rs.getDouble("score")
  )

  private def neighbors(conn: Connection, sessionId: String, hitId: Long, n: Int): List[Neighbor] =
    val seqOf =
      "WITH ord AS (SELECT id, ts, role, text, ROW_NUMBER() OVER " +
        "(PARTITION BY session_id ORDER BY ts, id) seq FROM messages WHERE session_id=?) " +
        "SELECT id, ts, role, text, seq FROM ord WHERE id=?"
    queryOne(conn, seqOf, Seq(sessionId, java.lang.Long.valueOf(hitId))) { rs =>
      (rs.getLong("seq"), rs.getString("role"), rs.getLong("ts"), rs.getString("text"))
    } match
      case None => Nil
      case Some((seq, _, _, _)) =>
        val bySeq = seqOf.replace("WHERE id=?", "WHERE seq=?")
        val out = List.newBuilder[(Int, Int, String, Long, String)]
        for d <- 1 to n; sign <- Seq(-1, 1) do
          queryOne(conn, bySeq, Seq(sessionId, java.lang.Long.valueOf(seq + sign * d))) { rs =>
            (rs.getString("role"), rs.getLong("ts"), rs.getString("text"))
          }.foreach { case (role, ts, text) => out += ((d, sign, role, ts, text)) }
        out
          .result()
          .sortBy { case (d, sign, _, _, _) => (d, sign) }
          .map { case (d, sign, role, ts, text) => Neighbor(d * sign, role, ts, text) }

  private def attachmentsFor(conn: Connection, sessionId: String, ts: Long, windowMs: Long = 1000): List[Attachment] =
    queryAll(
      conn,
      "SELECT kind, path FROM attachments WHERE session_id=? AND ts BETWEEN ? AND ?",
      Seq(sessionId, java.lang.Long.valueOf(ts - windowMs), java.lang.Long.valueOf(ts + windowMs))
    )(rs => Attachment(rs.getString("kind"), rs.getString("path")))

  def search(dataRoot: os.Path, query: String, opts: SearchOpts = SearchOpts()): List[Hit] =
    withConnection(dataRoot, opts) { conn =>
      val (andExpr, orExpr, likePattern) = ftsQuery(query)
      val pool = math.min(math.max(opts.n * 20, PoolMin), PoolMax)
      // 渐进放宽（AND 全词 → OR 放宽 → BM25 排序）；iterator 惰性，命中即止
      var hits: List[PreHit] =
        Seq(andExpr, orExpr).iterator
          .filter(_.nonEmpty)
          .map(ftsSearch(conn, opts, _, pool))
          .find(_.nonEmpty)
          .getOrElse(Nil)
      if hits.isEmpty && likePattern.nonEmpty then hits = likeSearch(conn, opts, likePattern, pool)
      val on = recencyOn(opts)
      val nowMs = System.currentTimeMillis()
      val annotated = hits.map { h =>
        val ageDays = math.max(0.0, (nowMs - h.ts) / 86400000.0)
        val rel = 0.0 - h.score // bm25 越负匹配越强 → 转正相关（0.0- 免 IEEE 负零）
        val fin = if on then rel * math.exp(-ageDays / opts.tau) else rel
        (h, rel, ageDays, fin)
      }
      // python annotate_hits：衰减开启才重排（-score_final, -ts——并列时新者优先），
      // 关闭时保持 SQL 序（时间窗本身即排序意图）
      val ordered =
        if on then annotated.sortBy { case (h, _, _, fin) => (-fin, -h.ts) } else annotated
      ordered.take(opts.n).map { case (h, rel, ageDays, fin) =>
        Hit(
          h.id,
          h.sessionId,
          h.ts,
          h.role,
          h.text,
          h.sessionName,
          h.kind,
          h.score,
          rel,
          ageDays,
          fin,
          neighbors(conn, h.sessionId, h.id, opts.context),
          attachmentsFor(conn, h.sessionId, h.ts)
        )
      }
    }
  end search

  // ── 聊天记录检索查询（复用 memory.db 全文与附件索引）────────────────────

  private def sha256Hex(s: String): String =
    val d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    d.map(b => f"${b & 0xff}%02x").mkString

  private def dbGeneration(conn: Connection): String =
    val lastUpd = queryOne(conn, "SELECT value FROM meta WHERE key='last_update'")(_.getString("value")).getOrElse("")
    val cnt = queryOne(conn, "SELECT COUNT(*) c FROM messages")(_.getLong("c")).getOrElse(0L)
    sha256Hex(s"memory-db:$lastUpd:$cnt").take(32)

  def queryChatSearch(
    dataRoot: os.Path,
    q: String,
    kinds: List[String] = Nil,
    sid: Option[String] = None,
    since: Option[Long] = None,
    until: Option[Long] = None,
    limit: Int = 50,
    cursor: Option[SearchIndexService.Cursor] = None
  ): Either[String, SearchIndexService.QueryResult] =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then Left("memory-db not initialized")
    else
      try
        var syncFailed = false
        sid.map(_.trim).filter(_.nonEmpty).foreach { targetSid =>
          if SessionScope.isMainSession(targetSid) && !ExcludeIdPrefixes.exists(targetSid.startsWith) then
            val jsonPath = dataRoot / "sessions" / s"$targetSid.json"
            val uiPath = dataRoot / "sessions" / s"$targetSid.ui.json"
            val diskMtime = List(jsonPath, uiPath).filter(os.isFile).map(os.mtime).foldLeft(0L)(math.max)
            if diskMtime > 0L then
              val needsSync = withConnection(dataRoot, SearchOpts(readonly = true)) { conn =>
                queryOne(
                  conn,
                  s"SELECT kind, updated_at FROM sessions WHERE session_id=? AND kind IN $ChatSearchKindsSql",
                  Seq(targetSid)
                )(rs => rs.getLong("updated_at")) match
                  case None => true
                  case Some(dbUpd) => diskMtime > dbUpd
              }
              if needsSync then
                scala.util.Try(upsertSession(dataRoot, targetSid)) match
                  case scala.util.Failure(_) => syncFailed = true
                  case scala.util.Success(_) => ()
        }
        withConnection(dataRoot, SearchOpts(readonly = true)) { conn =>
          // Ensure schema migration if opening older DB? Read-only won't alter, so handle missing source/name gracefully.
          val hasAttMeta =
            queryAll(conn, "PRAGMA table_info(attachments)")(_.getString("name")).toSet
          val hasSourceCol = hasAttMeta.contains("source")
          val hasNameCol = hasAttMeta.contains("name")
          val gen = dbGeneration(conn)
          val watermark = queryOne(
            conn,
            s"SELECT COALESCE(MAX(updated_at), 0) w FROM sessions WHERE kind IN $ChatSearchKindsSql",
            Nil
          )(_.getLong("w")).getOrElse(0L)
          val globalUncovered =
            if sid.exists(_.trim.nonEmpty) then false
            else
              val sessDir = dataRoot / "sessions"
              if !os.isDir(sessDir) then false
              else
                val dbCount = queryOne(
                  conn,
                  s"SELECT COUNT(*) c FROM sessions WHERE kind IN $ChatSearchKindsSql",
                  Nil
                )(_.getLong("c")).getOrElse(0L)
                dbCount == 0L && os.list(sessDir).exists { p =>
                  val name = p.last
                  (name.endsWith(".ui.json") || name.endsWith(".json")) &&
                  !name.startsWith("_") &&
                  !ExcludeIdPrefixes.exists(name.startsWith)
                }
          val isDegraded = syncFailed || globalUncovered
          val effLimit = math.max(1, math.min(200, limit))
          val trimmedQ = Option(q).map(_.trim).getOrElse("")
          val isMediaQuery = kinds.exists(k => k == "file" || k == "media" || k == "link")

          val (hits, total, nextCur) =
            if isMediaQuery then
              queryChatAttachments(
                conn,
                kinds,
                sid,
                since,
                until,
                trimmedQ,
                effLimit,
                cursor,
                gen,
                hasSourceCol,
                hasNameCol
              )
            else queryChatMessages(conn, sid, since, until, trimmedQ, effLimit, cursor, gen)

          val etagSeed =
            s"$gen|$watermark|$isDegraded|${trimmedQ}|${kinds.mkString(",")}|${sid.getOrElse("")}|${since.getOrElse(0L)}|${until.getOrElse(0L)}|${cursor.map(c => s"${c.stableId}:${c.rowId.getOrElse(-1L)}").getOrElse("")}|$effLimit"
          val etag = "\"" + sha256Hex(etagSeed).take(24) + "\""
          Right(
            SearchIndexService.QueryResult(
              hits = hits,
              total = total,
              etag = etag,
              degraded = isDegraded,
              indexGeneration = gen,
              nextCursor = nextCur,
              generationChanged = cursor.exists(_.generation != gen)
            )
          )
        }
      catch case e: Throwable => Left(s"memory-db query failed: ${e.getMessage}")

  private def queryChatMessages(
    conn: Connection,
    sid: Option[String],
    since: Option[Long],
    until: Option[Long],
    q: String,
    limit: Int,
    cursor: Option[SearchIndexService.Cursor],
    gen: String
  ): (List[SearchIndexService.Hit], Int, Option[SearchIndexService.Cursor]) =
    val where = new StringBuilder(s"s.kind IN $ChatSearchKindsSql")
    val params = List.newBuilder[Any]
    sid.filter(_.nonEmpty).foreach { s =>
      where.append(" AND m.session_id=?"); params += s
    }
    since.foreach { v =>
      where.append(" AND m.ts>=?"); params += java.lang.Long.valueOf(v)
    }
    until.foreach { v =>
      where.append(" AND m.ts<=?"); params += java.lang.Long.valueOf(v)
    }

    val useFts = q.nonEmpty
    val (andExpr, orExpr, likePat) = if useFts then ftsQuery(q) else ("", "", "")
    val matchExpr = if andExpr.nonEmpty then andExpr else orExpr

    val (fromSql, matchWhere, matchParams) =
      if !useFts then ("FROM messages m JOIN sessions s ON s.session_id=m.session_id", "", Nil)
      else if matchExpr.nonEmpty then
        (
          "FROM messages_fts JOIN messages m ON m.id=messages_fts.rowid JOIN sessions s ON s.session_id=m.session_id",
          " AND messages_fts MATCH ?",
          Seq(matchExpr)
        )
      else if likePat.nonEmpty then
        ("FROM messages m JOIN sessions s ON s.session_id=m.session_id", " AND m.text LIKE ?", Seq(likePat))
      else ("FROM messages m JOIN sessions s ON s.session_id=m.session_id", " AND 1=0", Nil)

    val activeCursor = cursor.filter(_.generation == gen)
    val (cursorWhere, cursorParams, hasExactRowCursor) = activeCursor match
      case Some(c) if c.rowId.isDefined =>
        val rid = c.rowId.get
        (
          " AND (m.ts < ? OR (m.ts = ? AND m.id < ?))",
          Seq(java.lang.Long.valueOf(c.ts), java.lang.Long.valueOf(c.ts), java.lang.Long.valueOf(rid)),
          true
        )
      case Some(c) =>
        (" AND m.ts <= ?", Seq(java.lang.Long.valueOf(c.ts)), false)
      case None => ("", Nil, false)

    val baseParams = params.result() ++ matchParams
    val countSql = s"SELECT COUNT(*) c $fromSql WHERE ${where.result()}$matchWhere"
    val total = queryOne(conn, countSql, baseParams)(_.getLong("c")).getOrElse(0L).toInt

    val fetchSql =
      s"SELECT m.id, m.session_id, m.ts, m.role, m.text, s.first_ts " +
        s"$fromSql WHERE ${where.result()}$matchWhere$cursorWhere " +
        "ORDER BY m.ts DESC, m.id DESC LIMIT ?"
    val fetchCap = limit + (if activeCursor.isDefined && !hasExactRowCursor then 50 else 1)
    val rawRows = queryAll(conn, fetchSql, baseParams ++ cursorParams ++ Seq(java.lang.Long.valueOf(fetchCap.toLong))) {
      rs =>
        val id = rs.getLong("id")
        val rSid = rs.getString("session_id")
        val ts = rs.getLong("ts")
        val role = rs.getString("role")
        val text = rs.getString("text")
        val stableId = sha256Hex(s"msg:$rSid:$id")
        val uiRole = if role == "assistant" then "ai" else role
        val extra = Json.obj("role" -> Json.fromString(uiRole), "origin" -> Json.fromString("memory-db")).noSpaces
        (
          SearchIndexService.Hit(
            sid = rSid,
            ord = (id % Int.MaxValue).toInt,
            kind = "message",
            ts = ts,
            snippet = trim(text, 100),
            extra = extra,
            stableId = stableId,
            occurrenceCount = 1
          ),
          id
        )
    }.filter { case (h, _) => SessionScope.isMainSession(h.sid) }

    val afterCursor =
      if hasExactRowCursor then rawRows
      else
        activeCursor match
          case None => rawRows
          case Some(c) =>
            rawRows.dropWhile { case (h, _) => h.ts > c.ts || (h.ts == c.ts && h.stableId >= c.stableId) }

    val pageWithIds = afterCursor.take(limit)
    val page = pageWithIds.map(_._1)
    val nextCur =
      if afterCursor.length > limit then
        pageWithIds.lastOption.map { case (h, rid) => SearchIndexService.Cursor(h.ts, h.stableId, gen, Some(rid)) }
      else None
    (page, total, nextCur)

  private def queryChatAttachments(
    conn: Connection,
    kinds: List[String],
    sid: Option[String],
    since: Option[Long],
    until: Option[Long],
    q: String,
    limit: Int,
    cursor: Option[SearchIndexService.Cursor],
    gen: String,
    hasSourceCol: Boolean,
    hasNameCol: Boolean
  ): (List[SearchIndexService.Hit], Int, Option[SearchIndexService.Cursor]) =
    val dbKinds = kinds.flatMap {
      case "file" => Seq("file")
      case "media" => Seq("image", "video", "image-inline")
      case "link" => Seq("link")
      case _ => Nil
    }.distinct
    if dbKinds.isEmpty then (Nil, 0, None)
    else
      val kindPlaceholders = dbKinds.map(_ => "?").mkString(",")
      val where = new StringBuilder(s"s.kind IN $ChatSearchKindsSql AND a.kind IN ($kindPlaceholders)")
      val params = List.newBuilder[Any]
      dbKinds.foreach(params += _)
      sid.filter(_.nonEmpty).foreach { s =>
        where.append(" AND a.session_id=?"); params += s
      }
      since.foreach { v =>
        where.append(" AND a.ts>=?"); params += java.lang.Long.valueOf(v)
      }
      until.foreach { v =>
        where.append(" AND a.ts<=?"); params += java.lang.Long.valueOf(v)
      }
      if q.nonEmpty then
        val pat = s"%${q.toLowerCase}%"
        if hasNameCol then
          where.append(" AND (LOWER(a.name) LIKE ? OR LOWER(a.path) LIKE ?)")
          params += pat; params += pat
        else
          where.append(" AND LOWER(a.path) LIKE ?")
          params += pat

      val baseParams = params.result()
      val countSql =
        s"SELECT COUNT(*) c FROM attachments a JOIN sessions s ON s.session_id=a.session_id WHERE ${where.result()}"
      val total = queryOne(conn, countSql, baseParams)(_.getLong("c")).getOrElse(0L).toInt

      val activeCursor = cursor.filter(_.generation == gen)
      val (cursorWhere, cursorParams, hasExactRowCursor) = activeCursor match
        case Some(c) if c.rowId.isDefined =>
          val rid = c.rowId.get
          (
            " AND (a.ts < ? OR (a.ts = ? AND a.id < ?))",
            Seq(java.lang.Long.valueOf(c.ts), java.lang.Long.valueOf(c.ts), java.lang.Long.valueOf(rid)),
            true
          )
        case Some(c) =>
          (" AND a.ts <= ?", Seq(java.lang.Long.valueOf(c.ts)), false)
        case None => ("", Nil, false)

      val srcSelect = if hasSourceCol then "a.source" else "'user' AS source"
      val nameSelect = if hasNameCol then "a.name" else "'' AS name"
      val fetchSql =
        s"SELECT a.id, a.session_id, a.ts, a.kind, a.path, $srcSelect, $nameSelect " +
          s"FROM attachments a JOIN sessions s ON s.session_id=a.session_id " +
          s"WHERE ${where.result()}$cursorWhere ORDER BY a.ts DESC, a.id DESC LIMIT ?"
      val fetchCap = limit + (if activeCursor.isDefined && !hasExactRowCursor then 50 else 1)
      val rawRows =
        queryAll(conn, fetchSql, baseParams ++ cursorParams ++ Seq(java.lang.Long.valueOf(fetchCap.toLong))) { rs =>
          val id = rs.getLong("id")
          val rSid = rs.getString("session_id")
          val ts = rs.getLong("ts")
          val akind = rs.getString("kind")
          val path = rs.getString("path")
          val src = Option(rs.getString("source")).filter(_.nonEmpty).getOrElse("user")
          val rawName = Option(rs.getString("name")).filter(_.nonEmpty).getOrElse(baseNameOf(path))
          val stableId = sha256Hex(s"att:$rSid:$id")
          val hitKind = akind match
            case "image" | "video" | "image-inline" => "media"
            case "link" => "link"
            case _ => "file"
          val itemType = akind match
            case "image-inline" => "image"
            case other => other
          val extra = Json
            .obj(
              "id" -> Json.fromString(stableId),
              "sessionId" -> Json.fromString(rSid),
              "msgOrd" -> Json.fromInt((id % Int.MaxValue).toInt),
              "ts" -> Json.fromLong(ts),
              "type" -> Json.fromString(itemType),
              "source" -> Json.fromString(src),
              "name" -> Json.fromString(rawName),
              "ext" -> Json.fromString(extOf(rawName)),
              "size" -> Json.fromLong(0L),
              "ref" -> Json.fromString(path),
              "thumbRef" -> Json.fromString("")
            )
            .noSpaces
          (
            SearchIndexService.Hit(
              sid = rSid,
              ord = (id % Int.MaxValue).toInt,
              kind = hitKind,
              ts = ts,
              snippet = rawName,
              extra = extra,
              stableId = stableId,
              occurrenceCount = 1
            ),
            id
          )
        }.filter { case (h, _) => SessionScope.isMainSession(h.sid) }

      val afterCursor =
        if hasExactRowCursor then rawRows
        else
          activeCursor match
            case None => rawRows
            case Some(c) =>
              rawRows.dropWhile { case (h, _) => h.ts > c.ts || (h.ts == c.ts && h.stableId >= c.stableId) }

      val pageWithIds = afterCursor.take(limit)
      val page = pageWithIds.map(_._1)
      val nextCur =
        if afterCursor.length > limit then
          pageWithIds.lastOption.map { case (h, rid) => SearchIndexService.Cursor(h.ts, h.stableId, gen, Some(rid)) }
        else None
      (page, total, nextCur)

  // ── 输出（--json 键序 / human 文本形态，python print_hits 孪生）────────

  /**
   * --json 形状（message_record_search 契约面）：数组元素键序 =
   * score, rel, age_days, score_final, ts, role, session_id, session_name,
   * kind, text, neighbors, attachments；邻句键 = delta, role, ts, text；
   * 附件键 = kind, path。
   */
  def renderJson(hits: List[Hit]): Json =
    Json.fromValues(hits.map { h =>
      Json.obj(
        "score" -> roundTo(h.score, 4),
        "rel" -> roundTo(h.rel, 4),
        "age_days" -> roundTo(h.ageDays, 2),
        "score_final" -> roundTo(h.scoreFinal, 4),
        "ts" -> Json.fromLong(h.ts),
        "role" -> Json.fromString(h.role),
        "session_id" -> Json.fromString(h.sessionId),
        "session_name" -> Json.fromString(h.sessionName),
        "kind" -> Json.fromString(h.kind),
        "text" -> Json.fromString(h.text),
        "neighbors" -> Json.fromValues(h.neighbors.map { nb =>
          Json.obj(
            "delta" -> Json.fromInt(nb.delta),
            "role" -> Json.fromString(nb.role),
            "ts" -> Json.fromLong(nb.ts),
            "text" -> Json.fromString(nb.text)
          )
        }),
        "attachments" -> Json.fromValues(h.attachments.map { a =>
          Json.obj("kind" -> Json.fromString(a.kind), "path" -> Json.fromString(a.path))
        })
      )
    })

  /** human 文本形态（python print_hits 孪生：命中行/邻句箭头/附件/近因汇总行）。 */
  def renderText(hits: List[Hit], opts: SearchOpts): List[String] =
    if hits.isEmpty then List("(no hits)")
    else
      val on = recencyOn(opts)
      val out = List.newBuilder[String]
      hits.zipWithIndex.foreach { case (h, i) =>
        val tag =
          if on then f"[${h.scoreFinal}%.3f · lex ${h.rel}%.3f · ${h.ageDays}%.1fd]"
          else f"[${h.rel}%.3f]"
        out += s"#${i + 1} $tag ${fmtTs(h.ts)} · ${h.role} · ${h.kind}「${trim(h.sessionName, 48)}」 (${h.sessionId.take(8)})"
        out += s"   ${h.role}: ${trim(h.text, 300)}"
        h.neighbors.foreach { nb =>
          val arrow = if nb.delta > 0 then "→" else "←"
          val d = math.abs(nb.delta)
          out += s"   $arrow${if d == 1 then "" else d.toString} ${nb.role}: ${trim(nb.text, 160)}"
        }
        h.attachments.foreach(a => out += s"   📎 [${a.kind}] ${a.path}")
        out += ""
      }
      val ages = hits.map(_.ageDays)
      val avg = ages.sum / ages.length
      val tauDisp = if on then opts.tau.toString else "off"
      out += f"— avg hit age: $avg%.1fd (median ${median(ages)}%.1fd, n=${ages.length}, tau=$tauDisp)"
      out.result()
  end renderText

  private def withConnection[A](dataRoot: os.Path, opts: SearchOpts)(f: Connection => A): A =
    val conn = openDb(dataRoot, opts.readonly)
    try f(conn)
    finally conn.close()

  // ── 内部工具 ────────────────────────────────────────────────────────────

  private[core] def parseTimeMs(s: String): Long =
    val t = s.trim
    try
      LocalDateTime
        .parse(t, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        .atZone(ZoneId.systemDefault())
        .toInstant
        .toEpochMilli
    catch
      case _: Throwable =>
        try
          LocalDate
            .parse(t, DateTimeFormatter.ofPattern("yyyy-MM-dd"))
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant
            .toEpochMilli
        catch
          case _: Throwable =>
            try java.lang.Long.parseLong(t)
            catch case _: Throwable => throw RecallError(s"invalid time: $s (use YYYY-MM-DD[ HH:MM] or epoch ms)")

  private def trim(t: String, width: Int): String =
    if t == null then ""
    else
      val flat = t.replaceAll("\\s+", " ").trim
      if flat.length <= width then flat else flat.take(width) + "…"

  private def fmtTs(ms: Long): String =
    if ms == 0 then "?"
    else
      LocalDateTime
        .ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

  private def sha116(text: String): String =
    val d = MessageDigest.getInstance("SHA-1").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    d.map(b => f"${b & 0xff}%02x").mkString.take(16)

  private def median(vals: Seq[Double]): Double =
    val s = vals.sorted
    val n = s.length
    if n == 0 then 0.0
    else if n % 2 == 1 then s(n / 2)
    else (s(n / 2 - 1) + s(n / 2)) / 2.0

  /** JSON 数值取整（HALF_UP + 去尾零；python round 为银行家舍入，差异仅在浮点恰半）。 */
  private def roundTo(x: Double, scale: Int): Json =
    val bd = java.math.BigDecimal.valueOf(x).setScale(scale, java.math.RoundingMode.HALF_UP).stripTrailingZeros
    Json.fromBigDecimal(BigDecimal(bd))

end RecallEngine
