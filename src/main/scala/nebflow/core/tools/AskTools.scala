package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.AskHandoffPort
import nebflow.core.ask.{AskGatewayServices, AskHandoffWire, AskSessions}
import nebflow.shared.PathUtil

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.DurationLong
import scala.util.control.NonFatal

/* ═══════════════════════════════════════════════════════════════════════════
 * Canvas ask mode 工具面（机制稿 §5/§7，实施批 2026-10-28；2026-10-31 换装批：
 * 上午批的 read_file_content 单件路线退役——只读五件 Read/Glob/Grep/WebSearch/
 * WebFetch 取代之（独立白名单，见 AskSessions.AllowedTools
 * 注），本文件不再承载任何只读文件工具）
 *
 * ask 专属两件（AskSessions.AskExclusiveTools 单点；通用只读五件在各自工具文件）：
 *   - message_record_search —— 消息检索 CLI 封装（tools/stand-recall，只读）；
 *   - send_message_to_main_chat: Ask's message channel to the main session,
 *     delivered through AskHandoffPort (gateway ensureAgent main session
 *     ! ExternalEvent(source="ask") ⇒ injected 气泡 + 来源行引擎呈现链）。
 *
 * 双保险（终态申报工具挂载先例，该通道已退役）：挂载面 = buildAllowedToolSet 早退集
 * （ask 会话专属）；工具内侧 = ctx.sessionId 同判据拒绝（AskSessions 单点）。
 * 非会话上下文（ctx.sessionId 空 / REST 直调）一律拒绝。
 * ═══════════════════════════════════════════════════════════════════════════ */

/**
 * §7 频控状态：每 ask 会话最近一次成功转交时刻（内存态，重启即清——频控是
 *  防刷屏软约束，不作持久语义）。
 */
object AskHandoffRateLimit:
  val WindowMs: Long = 60L * 1000L
  private val lastAt = new TrieMap[String, Long]()

  /** true = 允许（并记账）；false = 窗内已被本会话占用。 */
  def tryAcquire(askSessionId: String, now: Long): Boolean =
    synchronized {
      val last = lastAt.getOrElse(askSessionId, 0L)
      if now - last >= WindowMs then
        lastAt.update(askSessionId, now)
        true
      else false
    }

  /** spec 注入口：清空全部记账。 */
  def reset(): Unit = lastAt.clear()
end AskHandoffRateLimit

/** ask 面公共件（ask-scope 批 2026-11-18）：转交状态帧下发单点。 */
object AskTools:

  /**
   * 面板转交状态帧（`askHandoffAck`）下发：**工具腿与 dock 腿同帧**（前端一处消费）。
   * wsSend 缺席 = 无前端通道（转交本身已成立，帧静默丢弃，幂等）。
   */
  def pushHandoffFrame(
    sid: String,
    req: nebflow.core.AskHandoffPort.Request,
    ctx: ToolContext,
    ok: Boolean,
    error: String
  ): IO[Unit] =
    ctx.wsSend match
      case Some(send) =>
        send(AskHandoffWire.ackFrame(sid, ok, error, AskHandoffWire.of(req))).handleError(_ => ())
      case None => IO.unit

end AskTools

/**
 * 单向信使（机制稿 §7：`send_message_to_main_chat`；ask-scope 批 2026-11-18 改为
 * **结构化转交请求**——作者令「复杂任务转交主会话：做什么、涉及哪些路径、为什么
 * 需要主会话、期望产出」）。
 */
object SendMessageToMainChatTool extends Tool:

  val Name: String = "send_message_to_main_chat"

  override def name: String = Name

  override def description: String =
    """Optionally send a structured task to the main session: task, paths, reason and expected output. The payload is tagged with this Ask source; report the handoff to the user."""

  override def inputSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> Json.obj(
      "task" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "What the main session must do (the handoff request in one or two sentences). Required.".asJson
      ),
      "paths" -> Json.obj(
        "type" -> "array".asJson,
        "description" -> "The files/paths the task involves (absolute paths when known). Empty when the task is not file-scoped.".asJson,
        "items" -> Json.obj("type" -> "string".asJson)
      ),
      "reason" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Why collaboration with the main session is useful.".asJson
      ),
      "expected" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "The output the user expects back (e.g. an edited file list, a report, a build result).".asJson
      ),
      "context_refs" -> Json.obj(
        "type" -> "array".asJson,
        "description" -> "Optional citation refs supporting the handoff ({source, loc} objects) — passed through to the main session verbatim.".asJson,
        "items" -> Json.obj("type" -> "object".asJson)
      ),
      "question" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Deprecated free-text form; use `task` instead. Accepted as a fallback when `task` is absent.".asJson
      )
    ),
    "required" -> Json.arr("task".asJson)
  )

  override def summarize(input: JsonObject): String =
    val q = input("task").flatMap(_.asString).orElse(input("question").flatMap(_.asString)).getOrElse("").take(60)
    s"send_message_to_main_chat($q)"

  override def summarizeResult(input: JsonObject, result: String): String =
    if result.length > 160 then result.take(157) + "..." else result

  override def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    val task = input("task")
      .flatMap(_.asString)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(input("question").flatMap(_.asString).map(_.trim).filter(_.nonEmpty))
      .getOrElse("")
    val paths = input("paths")
      .flatMap(_.asArray)
      .getOrElse(Vector.empty)
      .toList
      .flatMap(_.asString)
      .map(_.trim)
      .filter(_.nonEmpty)
    val reason = input("reason").flatMap(_.asString).map(_.trim).getOrElse("")
    val expected = input("expected").flatMap(_.asString).map(_.trim).getOrElse("")
    val refs = input("context_refs").flatMap(_.asArray).getOrElse(Vector.empty).toList
    val sid = ctx.sessionId.getOrElse("")

    // 身份双保险之工具内侧：非 ask 会话（含 REST 直调 / 其余一切身份）拒绝。
    if !AskSessions.isAskSession(sid) then
      IO.pure(
        Left(
          ToolError(
            "send_message_to_main_chat: permission denied — this tool is exclusive to file-ask sessions. (ASK_HANDOFF_FORBIDDEN)"
          )
        )
      )
    else if task.isEmpty then IO.pure(Left(ToolError("send_message_to_main_chat: `task` must be a non-empty string.")))
    else if ctx.agentDef.isEmpty then
      IO.pure(
        Left(ToolError("send_message_to_main_chat: no agent context — handoff unavailable. (ASK_HANDOFF_FORBIDDEN)"))
      )
    else
      // 绑定面回查：文件名 + 转交目标主会话（askOpen 时上报刷新；缺 = 未就绪）。
      val flow =
        for
          registry <- IO.pure(AskGatewayServices.instance.map(_.registry))
          bindingOpt <- registry match
            case Some(r) => r.byId(sid)
            case None => IO.pure(None)
          result <- bindingOpt match
            case None =>
              IO.pure(
                Left(
                  ToolError(
                    "send_message_to_main_chat: this ask session has no file binding — open the file card in canvas first. (ASK_HANDOFF_NO_BINDING)"
                  )
                )
              )
            case Some(binding) if binding.mainSessionId.trim.isEmpty =>
              IO.pure(
                Left(
                  ToolError(
                    "send_message_to_main_chat: main session not connected yet — reopen the ask dock, then try again. (ASK_HANDOFF_NO_TARGET)"
                  )
                )
              )
            case Some(binding) =>
              val now = System.currentTimeMillis()
              if !AskHandoffRateLimit.tryAcquire(sid, now) then
                IO.pure(Left(ToolError("稍后再转：转交频控为每文件每分钟 1 条（ASK_HANDOFF_RATE_LIMITED）。")))
              else
                val req = AskHandoffPort.Request(
                  askSessionId = sid,
                  file = binding.file,
                  fileName = binding.fileName,
                  question = AskHandoffPort.handoffSummary(task, paths, reason, expected),
                  leg = "ask-tool",
                  contextRefs = refs,
                  task = task,
                  paths = paths,
                  reason = reason,
                  expected = expected
                )
                AskHandoffPort
                  .deliver(req)
                  .flatMap {
                    case right @ Right(_) =>
                      // ask-scope 批：工具腿同样发 askHandoffAck——面板转交状态可见
                      // 面（作者令「转交必须机器可读 + UI 可见」）；前端缺席 = 无前端
                      // 通道，转交本身已成立（幂等静默）。
                      AskTools.pushHandoffFrame(sid, req, ctx, ok = true, error = "") *> IO.pure(right)
                    case left @ Left(err) =>
                      AskTools.pushHandoffFrame(sid, req, ctx, ok = false, error = err.message) *> IO.pure(left)
                  }
                  .map(
                    _.map(_ =>
                      s"已转交主会话（结构化请求）：${task
                          .take(80)}${if paths.isEmpty then "" else s"（涉及 ${paths.length} 个路径）"}（它可回问，你仍在本窗继续服务）"
                    )
                  )
              end if
        yield result
      flow.handleErrorWith(e => IO.pure(Left(ToolError(s"send_message_to_main_chat failed: ${e.getMessage}"))))
    end if
  end call
end SendMessageToMainChatTool

/**
 * 消息检索 CLI 封装（机制稿 §5：`message_record_search`）——tools/stand-recall
 * 的只读进程封装（关键词/时间窗/角色过滤/--json），数据源只读（CLI 自身纪律：
 * 绝不写 sessions 目录，只写 memory-db 目录）。
 */
object MessageRecordSearchTool extends Tool:

  val Name: String = "message_record_search"

  /** CLI 超时（检索是秒级 SQLite FTS5 查询；挂死即报错，不拖死问答轮）。 */
  val CliTimeoutSec: Long = 30

  override def name: String = Name

  override def description: String =
    """Search the indexed conversation history (the main session's memory corpus) with the stand-recall CLI — read-only. Use it to recall how something was discussed/decided before. Supports keyword query, role/time filters; returns JSON hits with ±1 neighbor sentences. Same index the CLI reads directly, so results match a manual `stand-recall` run."""

  override def inputSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> Json.obj(
      "query" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Search keywords (CJK bigram aware). Required.".asJson
      ),
      "limit" -> Json.obj(
        "type" -> "integer".asJson,
        "description" -> "Max hits (default 5, cap 20).".asJson
      ),
      "role" -> Json.obj(
        "type" -> "string".asJson,
        "enum" -> Json.arr("user".asJson, "assistant".asJson),
        "description" -> "Optional role filter.".asJson
      ),
      "since" -> Json
        .obj("type" -> "string".asJson, "description" -> "Optional lower time bound \"YYYY-MM-DD[ HH:MM]\".".asJson),
      "until" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional upper time bound \"YYYY-MM-DD[ HH:MM]\".".asJson
      )
    ),
    "required" -> Json.arr("query".asJson)
  )

  override def summarize(input: JsonObject): String =
    val q = input("query").flatMap(_.asString).getOrElse("").take(60)
    s"message_record_search($q)"

  override def summarizeResult(input: JsonObject, result: String): String =
    if result.length > 200 then result.take(197) + "..." else result

  /** CLI 定位（legacy 面：systemprop 在场时的旧脚本路径；进程内模式不再依赖）。 */
  def resolveCli(): Option[os.Path] = nebflow.core.MemoryRecallDaemon.resolveToolPath(PathUtil.dataRoot)

  override def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    val query = input("query").flatMap(_.asString).map(_.trim).getOrElse("")
    val limit = input("limit").flatMap(_.asNumber.flatMap(_.toInt)).map(_.min(20)).getOrElse(5)
    val role = input("role").flatMap(_.asString).filter(r => r == "user" || r == "assistant")
    val since = input("since").flatMap(_.asString)
    val until = input("until").flatMap(_.asString)

    if query.isEmpty then IO.pure(Left(ToolError("message_record_search: `query` must be a non-empty string.")))
    else
      IO.blocking {
        // 工具 CLI 原生化批（作者令 2026-12-01）：默认**进程内** RecallEngine——
        // 「找不到脚本」这一类故障整体退场；systemprop 在场 = 旧脚本路径，兼容一版。
        sys.props.get("nebflow.memoryRecall.toolPath") match
          case Some(_) =>
            resolveCli() match
              case None =>
                Left(
                  ToolError(
                    "message_record_search: stand-recall CLI not found (tools/stand-recall) — memory search unavailable."
                  )
                )
              case Some(cli) =>
                val args = scala.collection.mutable.ListBuffer[String](
                  "python3",
                  cli.toString,
                  "--json",
                  "-n",
                  limit.toString,
                  "--context",
                  "1",
                  query
                )
                role.foreach(r => args ++= List("--role", r))
                since.foreach(s => args ++= List("--since", s))
                until.foreach(u => args ++= List("--until", u))
                val res = os
                  .proc(args.toList)
                  .call(
                    cwd = os.pwd,
                    timeout = CliTimeoutSec * 1000,
                    check = false,
                    mergeErrIntoOut = true
                  )
                val out = res.out.text().trim
                if res.exitCode == 0 && out.nonEmpty then Right(out)
                else Left(ToolError(s"message_record_search: CLI exit ${res.exitCode} — ${out.take(300)}"))
          case None =>
            val db = PathUtil.dataRoot / "memory-db" / "memory.db"
            if !os.isFile(db) then
              // 缺库 = 显式错误（负控基点：绝不静默空结果），修法直达 `stand recall --update`。
              Left(
                ToolError(
                  s"message_record_search: history index not found ($db) — run `stand recall --update` to build it."
                )
              )
            else
              val hits = nebflow.core.RecallEngine.search(
                PathUtil.dataRoot,
                query,
                nebflow.core.RecallEngine.SearchOpts(n = limit, context = 1, role = role, since = since, until = until)
              )
              Right(nebflow.core.RecallEngine.renderJson(hits).spaces2)
      }.handleErrorWith(e => IO.pure(Left(ToolError(s"message_record_search failed: ${e.getMessage}"))))
    end if
  end call
end MessageRecordSearchTool
