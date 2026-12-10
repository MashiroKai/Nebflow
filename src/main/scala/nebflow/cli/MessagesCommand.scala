package nebflow.cli

import cats.effect.IO
import nebflow.core.MessagesEngine

/**
 * `stand messages` — 保留消息窗口只读检索（原生迁移自 `tools/stand-messages`）。
 * 形态：标准 CliCommand（注册于 CommandRegistry、离线归类于 CliRouter.OfflineCommands），
 * 引擎在 `nebflow.core.MessagesEngine`。
 */
object MessagesCommand extends CliCommand:

  def name = "messages"
  def description = "保留消息窗口只读检索（stand-messages 原生迁移）"
  def subcommands = List(Query)

  def examples = List(
    "stand messages --window Nebula --keyword planning --json",
    "stand messages --channel wechat --limit 20",
    "stand messages --since 2026-12-01T00:00:00Z --sender user"
  )

  private object Query extends CliSubcommand:
    def name = "query"
    def description = "只读检索保留消息窗口（默认动作）"

    def params = List(
      CliParam("window", None, "按会话 ID 或名称子串过滤（大小写不敏感）"),
      CliParam("channel", None, "按绑定渠道名精确过滤（大小写不敏感）"),
      CliParam("sender", None, "按发送者子串过滤（大小写不敏感）"),
      CliParam("since", None, "起始时间（epoch ms 或带时区 ISO-8601）"),
      CliParam("until", None, "截止时间（epoch ms 或带时区 ISO-8601）"),
      CliParam("keyword", None, "按消息正文子串过滤（大小写不敏感）"),
      CliParam("limit", None, "最大返回条数（正整数，默认 100）", default = Some("100")),
      CliParam("data-root", None, "覆盖数据根目录（默认当前数据根）")
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      try
        val dataRoot = ctx.args
          .get("data-root")
          .map(_.trim)
          .filter(_.nonEmpty)
          .map(os.Path(_, os.pwd))
          .getOrElse(ctx.configDir)

        val limitStr = ctx.args.getOrElse("limit", "100").trim
        val limit = limitStr.toIntOption.getOrElse(
          throw MessagesEngine.MessagesError(s"invalid --limit: $limitStr")
        )
        val since = ctx.args.get("since").map(_.trim).filter(_.nonEmpty).map(MessagesEngine.parseTime(_, "--since"))
        val until = ctx.args.get("until").map(_.trim).filter(_.nonEmpty).map(MessagesEngine.parseTime(_, "--until"))

        val opts = MessagesEngine.QueryOpts(
          window = ctx.args.get("window").map(_.trim).filter(_.nonEmpty),
          channel = ctx.args.get("channel").map(_.trim).filter(_.nonEmpty),
          sender = ctx.args.get("sender").map(_.trim).filter(_.nonEmpty),
          since = since,
          until = until,
          keyword = ctx.args.get("keyword").map(_.trim).filter(_.nonEmpty),
          limit = limit
        )

        val res = MessagesEngine.query(dataRoot, opts)
        if res.skippedWindows > 0 && !ctx.quiet && !ctx.json then
          System.err.println(s"stand messages: skipped ${res.skippedWindows} unreadable window(s)")

        if ctx.json then CliResult.Json(MessagesEngine.renderJson(res.rows))
        else CliResult.Text(MessagesEngine.renderText(res.rows))
      catch case e: MessagesEngine.MessagesError => CliResult.Error(e.getMessage, 1)
    }
  end Query
end MessagesCommand
