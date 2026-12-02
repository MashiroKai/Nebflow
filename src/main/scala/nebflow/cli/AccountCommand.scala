package nebflow.cli

import cats.effect.IO

/**
 * `stand account <subcommand>` — 本机账号管理与旧版平铺数据根迁移（离线编排）：
 *   - `stand account switch [account] [--force] [--json]`：显式切号（登出 A -> 停引擎 -> 未登录层网页登录 B -> 重启引擎）
 *   - `stand account migrate [--force] [--json]`：将旧版平铺数据根迁入隔离账号根（保留原件）
 */
object AccountCommand extends CliCommand:
  def name = "account"
  def description = "Switch local account or migrate legacy flat data root"
  def subcommands = List(AccountSwitch, AccountMigrate)

  def examples = List(
    "stand account switch",
    "stand account switch b@example.com",
    "stand account switch --force",
    "stand account migrate",
    "stand account migrate --force",
    "stand account migrate --json"
  )

  private object AccountSwitch extends CliSubcommand:
    def name = "switch"
    def description = "Switch this machine to another account (logout -> stop -> web sign-in -> restart)"

    def params = List(
      CliParam("force", None, "Stop running background tasks along with the engine", isFlag = true),
      CliParam("json", None, "Output result as JSON", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] =
      SwitchCommand.runSwitch(ctx)

  private object AccountMigrate extends CliSubcommand:
    def name = "migrate"
    def description = "Migrate a legacy flat data root into an isolated account root (originals preserved)"

    def params = List(
      CliParam("force", None, "Stop running background tasks along with the engine before migrating", isFlag = true),
      CliParam("json", None, "Output result as JSON", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] =
      MigrateCommand.runMigrate(ctx)

end AccountCommand
