package nebflow.cli

import cats.effect.IO
import nebflow.shared.PathUtil

/**
 * `stand recall` — 对话历史检索库原生子命令（工具 CLI 原生化批 2026-12-01，
 * 作者令：「tools/stand-recall … 我都是要做成 cli 的」）。
 *
 * 形态：标准 CliCommand（既有框架单点——注册于 CommandRegistry、离线归类于
 * CliRouter.OfflineCommands、旗标解析/帮助渲染走 CliParam 通用机制），引擎在
 * `nebflow.core.RecallEngine`（进程内 SQLite，零外部脚本、零 python 依赖）。
 * 后续 tools/ 工具迁入按同一模式（见 cli/module-doc.md「工具迁入模式」）。
 *
 * 指令面（与 python 孪生一致）：检索词位置参数；--readonly / --update /
 * --rebuild / --json（全局 --json 复用）/ -n / --context / --role / --since /
 * --until。脚本侧 --stats/--doctor/--session/--tau/--no-recency 留 python 面
 * 直至迁入。
 */
object RecallCommand extends CliCommand:

  def name = "recall"
  def description = "对话历史检索库（stand-recall 原生迁移）：检索 / --update 增量 / --rebuild 重建"
  def subcommands = List(Search)
  def examples = List(
    "stand recall --readonly \"关键词\"",
    "stand recall --update",
    "stand recall --json -n 5 --role user --since \"2026-11-01\" \"裁定\""
  )

  private object Search extends CliSubcommand:
    def name = "search"
    def description = "检索历史（默认动作；检索词为位置参数）"

    def params = List(
      CliParam("readonly", None, "只读打开现有索引（不建库、不写入）", isFlag = true),
      CliParam("update", None, "增量索引（幂等，秒级）", isFlag = true),
      CliParam("rebuild", None, "全量重建（drop 后重扫）", isFlag = true),
      CliParam("n", Some('n'), "最大命中数（默认10）", default = Some("10")),
      CliParam("context", None, "每命中邻句数（默认1）", default = Some("1")),
      CliParam("role", None, "角色过滤 user|assistant"),
      CliParam("since", None, "起始时间 YYYY-MM-DD[ HH:MM]"),
      CliParam("until", None, "截止时间 YYYY-MM-DD[ HH:MM]")
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val update = ctx.args.get("update").contains("true")
      val rebuild = ctx.args.get("rebuild").contains("true")
      val readonly = ctx.args.get("readonly").contains("true")
      val query = ctx.positionalArgs.mkString(" ").trim
      val dataRoot = PathUtil.dataRoot

      // 脚本孪生错误口径：--readonly 仅限纯检索；写操作与检索词二选一。
      if readonly && (update || rebuild) then
        CliResult.Error("--readonly is only valid for query-only searches", 2)
      else if !update && !rebuild && query.isEmpty then
        CliResult.Error("需要检索词，或 --update/--rebuild", 1)
      else
        try
          if update || rebuild then
            val st = nebflow.core.RecallEngine.update(dataRoot, source = "manual", rebuild = rebuild)
            val byKind = st.byKind.map { case (k, v) => s"$k -> $v" }.mkString("Map(", ", ", ")")
            CliResult.Text(
              List(
                s"indexed: +${st.messages} msgs (${st.totalMessages} total), ${st.sessions} sessions, " +
                  s"${st.totalAttachments} attachments, excluded ${st.excluded} sessions; by_kind=$byKind"
              )
            )
          else
            val opts = nebflow.core.RecallEngine.SearchOpts(
              n = ctx.args.get("n").flatMap(_.toIntOption).getOrElse(10).max(1),
              context = ctx.args.get("context").flatMap(_.toIntOption).getOrElse(1).max(0),
              role = ctx.args.get("role").filter(r => r == "user" || r == "assistant"),
              since = ctx.args.get("since").filter(_.nonEmpty),
              until = ctx.args.get("until").filter(_.nonEmpty),
              readonly = readonly
            )
            val hits = nebflow.core.RecallEngine.search(dataRoot, query, opts)
            if ctx.json then CliResult.Json(nebflow.core.RecallEngine.renderJson(hits))
            else CliResult.Text(nebflow.core.RecallEngine.renderText(hits, opts))
        catch
          case e: nebflow.core.RecallError => CliResult.Error(e.getMessage, 1)
      end if
    }
  end Search
end RecallCommand
