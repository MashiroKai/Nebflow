package nebflow.cli

import cats.effect.{ExitCode, IO}

private final class ForwardedSubcommand(
  val name: String,
  val description: String,
  val params: List[CliParam] = Nil
) extends CliSubcommand:
  def run(ctx: CliContext): IO[CliResult] =
    IO.pure(CliResult.Error("Direct subcommand dispatch unsupported; use RawCliCommand", 1))

/**
 * `stand terms` — 词条索引库 + 查询 CLI（stand-terms 全局子命令）。
 */
object TermsCommand extends RawCliCommand:
  def name = "terms"
  def description = "词条索引库 + 查询 CLI（rebuild / list / show / doc / refs / stats）"
  def subcommands: List[CliSubcommand] = List(
    ForwardedSubcommand("rebuild", "全量/增量重建词条索引库"),
    ForwardedSubcommand("list", "列出已索引词条"),
    ForwardedSubcommand("show", "查看单个词条定义与别名"),
    ForwardedSubcommand("doc", "查看文档元数据与词条汇总"),
    ForwardedSubcommand("refs", "查询词条被引用位置"),
    ForwardedSubcommand("stats", "索引库统计信息")
  )
  def examples: List[String] = List(
    "stand terms show <term>",
    "stand terms list --json",
    "stand terms rebuild"
  )
  def runRaw(args: List[String]): IO[ExitCode] =
    ToolForwarder.forward("terms", "stand-terms", ToolRuntime.Python3, args)
end TermsCommand

/**
 * `stand messages` — 保留消息窗口只读查询 CLI（stand-messages 全局子命令）。
 */
object MessagesCommand extends RawCliCommand:
  def name = "messages"
  def description = "查询保留的引擎消息窗口（只读，支持 --window / --channel / --sender / --keyword / --json）"
  def subcommands: List[CliSubcommand] = List(
    ForwardedSubcommand("query", "按窗口/通道/发送者/时间/关键词检索消息（默认动作）")
  )
  def examples: List[String] = List(
    "stand messages --window Nebula --keyword planning --json",
    "stand messages --channel feishu --sender user --limit 20"
  )
  def runRaw(args: List[String]): IO[ExitCode] =
    ToolForwarder.forward("messages", "stand-messages", ToolRuntime.Node, args)
end MessagesCommand

/**
 * `stand plugins` — 插件目录查询与本地包安装 CLI（stand-plugins 全局子命令）。
 */
object PluginsCommand extends RawCliCommand:
  def name = "plugins"
  def description = "插件目录查询与本地包安装（list / search / mounts / install / rollback / purge）"
  def subcommands: List[CliSubcommand] = List(
    ForwardedSubcommand("list", "列出已安装插件"),
    ForwardedSubcommand("search", "按关键词搜索插件"),
    ForwardedSubcommand("mounts", "查看项目挂载清单"),
    ForwardedSubcommand("install", "安装或预览本地插件包"),
    ForwardedSubcommand("rollback", "回滚插件到上一有效版本"),
    ForwardedSubcommand("recover-legacy", "恢复指针插件为传统目录形态"),
    ForwardedSubcommand("purge", "清理已退休的旧版本树")
  )
  def examples: List[String] = List(
    "stand plugins list",
    "stand plugins search <keyword>",
    "stand plugins mounts --project <name>",
    "stand plugins install <package-dir> --root <data-root> --dry-run"
  )
  def runRaw(args: List[String]): IO[ExitCode] =
    ToolForwarder.forward("plugins", "stand-plugins", ToolRuntime.Python3, args)
end PluginsCommand

/**
 * `stand profile` — 维度画像库检索与校准 CLI（stand-profile 全局子命令）。
 */
object ProfileCommand extends RawCliCommand:
  def name = "profile"
  def description = "维度画像库检索与校准 CLI（get / list / match / evidence / calibrate / decide / check）"
  def subcommands: List[CliSubcommand] = List(
    ForwardedSubcommand("get", "读取单维全量或单字段"),
    ForwardedSubcommand("list", "列出维度总目"),
    ForwardedSubcommand("match", "反查带指定编码或字段值的维度"),
    ForwardedSubcommand("evidence", "记录或查看证据指针"),
    ForwardedSubcommand("calibrate", "校准维度画像"),
    ForwardedSubcommand("decide", "记录维度裁定"),
    ForwardedSubcommand("check", "校验画像库完整性")
  )
  def examples: List[String] = List(
    "stand profile list",
    "stand profile get kai.K3",
    "stand profile match A1-01"
  )
  def runRaw(args: List[String]): IO[ExitCode] =
    ToolForwarder.forward("profile", "stand-profile", ToolRuntime.Python3, args)
end ProfileCommand
