package nebflow.core.tools

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.shared.PathUtil

/* ═══════════════════════════════════════════════════════════════════════════
 * Canvas ask mode 消息检索件（机制稿 §5，实施批 2026-10-28）
 *
 * 本文件原为 `AskTools.scala`（同批还装着 §7 的 ask 专属转交腿与同族限频）。
 * 转交通道统一批（作者 2026-12-12 裁定）把两条转交原语删净 ⇒ 只剩这一件只读
 * 检索器，故独立成文件（文件名 = 内容单点）。
 * ═══════════════════════════════════════════════════════════════════════════ */

/**
 * 消息检索 CLI 封装（机制稿 §5：`message_record_search`）——stand recall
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
                    "message_record_search: stand-recall CLI not found (stand recall) — memory search unavailable."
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
