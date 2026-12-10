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
