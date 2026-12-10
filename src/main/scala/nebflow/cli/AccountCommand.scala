package nebflow.cli

import cats.effect.IO
import nebflow.core.root.AccountStatus
import nebflow.shared.PathUtil

/**
 * `stand account <subcommand>` — 本机账号管理与旧版平铺数据根迁移（离线编排）：
 *   - `stand account status [--json]`：显示当前账号、有效根与隔离自检（P1）
 *   - `stand account switch [account] [--force] [--json]`：显式切号（登出 A -> 停引擎 -> 未登录层网页登录 B -> 重启引擎）
 *   - `stand account migrate [--force] [--dry-run] [--keep] [--json]`：将旧版平铺数据根迁入隔离账号根（默认移动）
 */
object AccountCommand extends CliCommand:
  def name = "account"
  def description = "Show the active account, switch account or migrate a legacy flat data root"
  def subcommands = List(AccountStatusCmd, AccountSwitch, AccountMigrate)

  def examples = List(
    "stand account status",
    "stand account switch",
    "stand account switch b@example.com",
    "stand account switch --force",
    "stand account migrate --dry-run",
    "stand account migrate",
    "stand account migrate --keep",
    "stand account migrate --json"
  )

  /**
   * P1：`stand account status` —— 只读。必须显示**当前账号 + 有效根路径**，并给出隔离自检结论
   * （有效根是否存在、是否落在该档分区、设备层有没有该随账号却没随账号的残留）。
   * 自检不过 ⇒ 退出码 1（机器可判），不是一行警告了事。
   */
  private object AccountStatusCmd extends CliSubcommand:
    def name = "status"
    def description = "Show the active account, the effective data root and isolation checks"

    def params = List(CliParam("json", None, "Output result as JSON", isFlag = true))

    def run(ctx: CliContext): IO[CliResult] =
      IO.blocking {
        val report = AccountStatus.render(PathUtil.machineRoot)
        if ctx.json || ctx.args.get("json").contains("true") then CliResult.Json(report.toJson)
        else
          val who = report.accountSub match
            case Some(sub) => s"active account: $sub${report.email.filter(_.nonEmpty).map(e => s" <$e>").getOrElse("")}"
            case None => "active account: (none signed in)"
          val layerDisplay =
            if report.layer == "flat" then "flat (layout=flat; single-account legacy root)"
            else report.layer
          val lines = List(
            who,
            s"root layer: $layerDisplay",
            s"machine root (device layer): ${report.machineRoot}",
            s"effective data root: ${report.effectiveRoot} (exists=${report.effectiveRootExists})",
            s"in expected partition: ${report.inExpectedPartition}",
            s"engine pid (device-layer ledger ${report.pidLedgerPath}): " +
              report.enginePid.map(_.toString).getOrElse("(no instance)"),
            s"device-layer layout entries: ${report.machineLayerPresent.mkString(", ")}",
            s"device-layer leftovers (should be empty once migrated): " +
              (if report.machineLayerExtras.isEmpty then "(none)" else report.machineLayerExtras.mkString(", ")),
            if report.ok then "isolation checks: OK"
            else s"isolation checks: FAILED — ${report.problems.mkString("; ")}"
          )
          if report.ok then CliResult.Text(lines) else CliResult.Error(lines.mkString("\n"), 1)
      }
  end AccountStatusCmd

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

    def description =
      "Migrate a legacy flat data root into an isolated account root (moves by default; --keep keeps the originals)"

    def params = List(
      CliParam("force", None, "Stop running background tasks along with the engine before migrating", isFlag = true),
      CliParam("dry-run", None, "Preview what would move (entries/files/bytes/target) — writes nothing", isFlag = true),
      CliParam("keep", None, "Keep the original flat root (copy instead of the default move)", isFlag = true),
      CliParam("json", None, "Output result as JSON", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] =
      MigrateCommand.runMigrate(ctx)

end AccountCommand
