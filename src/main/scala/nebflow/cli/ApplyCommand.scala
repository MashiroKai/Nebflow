package nebflow.cli

import cats.effect.IO
import io.circe.syntax.*
import nebflow.core.migration.HostMigrationApply
import nebflow.core.migration.HostMigrationApply.ConflictMode
import nebflow.neblink.core.DeviceIdentity
import nebflow.shared.PathUtil

/**
 * `stand apply` — 解包并原子落位迁移归档到目标数据根（S3 host-migration）。
 * 纯本机离线命令：先解到临时目录校验清单与 SHA-256、解密并校验 `secrets.enc`（最多 3 次交互）及
 * 收紧 ACL，再按冲突三模式（默认交互询问先备份再覆盖 / `--overwrite` / `--keep-existing`）落位；
 * 任何失败自动回滚；不覆盖本机 `device.json` 与 `neblink/`。
 */
object ApplyCommand extends CliCommand:

  def name = "apply"
  def description = "解包并原子落位迁移归档到当前数据根（校验口令与摘要、冲突先备份再覆盖、失败回滚）"
  def subcommands = List(RunApply)

  def examples = List(
    "stand apply D:/backup/stand-pack.tar.gz --dry-run",
    "stand apply D:/backup/stand-pack.tar.gz --passphrase-file /tmp/pass.txt",
    "stand apply --input D:/backup/stand-pack.tar.gz --rebind-self --overwrite",
    "stand apply D:/backup/stand-pack.tar.gz --keep-existing"
  )

  private object RunApply extends CliSubcommand:
    def name = "run"
    def description = "校验并落位迁移包（支持位置参数、拖包路径或 --input）"

    def params = List(
      CliParam("input", Some('i'), "迁移包路径（省略时在交互终端可拖包输入）"),
      CliParam("dry-run", None, "仅校验归档、口令与检测冲突，不写入目标数据根", isFlag = true),
      CliParam("overwrite", None, "不询问，冲突文件先备份到 <目标>.bak-<时间戳>/ 再覆盖", isFlag = true),
      CliParam("keep-existing", None, "严格模式：存在冲突时逐条报错并拒绝落位", isFlag = true),
      CliParam("passphrase-file", None, "从文件读取解密口令（非交互场景必传，只读一次）"),
      CliParam("rebind-self", None, "将来源主机本地项目重新登记为当前主机的真实 deviceId", isFlag = true),
      CliParam("no-recall", None, "跳过导入后的 memory-db 索引刷新", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val overwriteFlag = ctx.args.get("overwrite").contains("true")
      val keepExistingFlag = ctx.args.get("keep-existing").contains("true")
      if overwriteFlag && keepExistingFlag then
        CliResult.Error("--overwrite 与 --keep-existing 不能同时指定", 2)
      else
        val consoleOpt = Option(System.console())
        val rawBundleOpt = ctx.args
          .get("input")
          .filter(_.nonEmpty)
          .orElse(ctx.positionalArgs.headOption.filter(_.nonEmpty))
          .orElse(consoleOpt.flatMap(c => Option(c.readLine("请拖入迁移包文件并按回车: ")).filter(_.trim.nonEmpty)))

        rawBundleOpt match
          case None => CliResult.Error("需要指定迁移包路径：stand apply <bundle-path>", 2)
          case Some(rawPath) =>
            val normalizedRaw = normalizeDroppedPath(rawPath)
            val bundlePath = os.Path(java.nio.file.Path.of(normalizedRaw).toAbsolutePath.normalize())
            val dryRun = ctx.args.get("dry-run").contains("true")
            val rebindSelf = ctx.args.get("rebind-self").contains("true")
            val rebuildRecall = !ctx.args.get("no-recall").contains("true")
            val passFileOpt = ctx.args.get("passphrase-file").filter(_.nonEmpty)
            val targetDeviceId =
              if rebindSelf then DeviceIdentity.readDeviceIdOnly
              else None

            val conflictMode =
              if overwriteFlag then ConflictMode.Overwrite
              else if keepExistingFlag then ConflictMode.KeepExisting
              else ConflictMode.Prompt

            val passProvider: Option[Int => Either[String, Array[Char]]] =
              passFileOpt match
                case Some(pf) =>
                  // Non-interactive file read once; 1 attempt
                  Some(_ => PackCommand.readPassphraseFileOnce(pf))
                case None =>
                  consoleOpt.map { console => attempt =>
                    val chars = console.readPassword(s"请输入迁移包解密口令（第 $attempt/3 次，不回显）: ")
                    if chars == null || chars.isEmpty then Left("未输入口令")
                    else Right(chars)
                  }

            val maxAttempts = if passFileOpt.isDefined then 1 else 3

            val conflictConfirm: Option[(List[String], os.Path) => Boolean] =
              consoleOpt.map { console => (conflicts, backupDir) =>
                console.writer().println(s"检测到 ${conflicts.size} 个冲突文件：")
                conflicts.foreach(c => console.writer().println(s"  - $c"))
                console.writer().println(s"将先备份到 $backupDir/ 再覆盖。")
                val ans = Option(console.readLine("是否继续？[Y/n]: ")).map(_.trim.toLowerCase).getOrElse("")
                ans.isEmpty || ans == "y" || ans == "yes"
              }

            val opts = HostMigrationApply.ApplyOptions(
              bundlePath = bundlePath,
              dryRun = dryRun,
              conflictMode = conflictMode,
              rebindSelf = rebindSelf,
              targetDeviceId = targetDeviceId,
              rebuildRecallIndex = rebuildRecall,
              passphraseProvider = passProvider,
              maxPassphraseAttempts = maxAttempts,
              conflictPromptConfirm = conflictConfirm
            )

            HostMigrationApply.run(PathUtil.dataRoot, opts) match
              case Left(err) => CliResult.Error(err, 1)
              case Right(res) =>
                if ctx.json then
                  CliResult.Json(
                    io.circe.Json.obj(
                      "dryRun" -> res.dryRun.asJson,
                      "createdCount" -> res.createdCount.asJson,
                      "overwrittenCount" -> res.overwrittenCount.asJson,
                      "skippedIdempotentCount" -> res.skippedIdempotentCount.asJson,
                      "backupDir" -> res.backupDir.map(_.toString).asJson,
                      "reboundProjects" -> res.reboundProjects.asJson,
                      "secretsRestoredCount" -> res.secretsRestoredCount.asJson,
                      "recallUpdated" -> res.recallUpdated.asJson
                    )
                  )
                else
                  val header =
                    if res.dryRun then s"[dry-run] stand apply 校验通过（目标数据根：${PathUtil.dataRoot}）"
                    else s"stand apply 完成（目标数据根：${PathUtil.dataRoot}）"
                  val counts =
                    s"落位统计：新增 ${res.createdCount}，覆盖 ${res.overwrittenCount}，幂等跳过 ${res.skippedIdempotentCount}，凭据解密还原 ${res.secretsRestoredCount} 个文件，memory-db 刷新=${res.recallUpdated}"
                  val backupLine = res.backupDir.map(b => s"冲突原文件已备份至：$b").toList
                  val rebindLine =
                    if res.reboundProjects.isEmpty then Nil
                    else List(s"已认领到本机设备项目：${res.reboundProjects.mkString(", ")}")
                  CliResult.Text(List(header, counts) ++ backupLine ++ rebindLine)
    }

  private[cli] def normalizeDroppedPath(raw: String): String =
    val trimmed = raw.trim
    val unquoted =
      if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) || (trimmed.startsWith("'") && trimmed.endsWith("'")) then
        if trimmed.length >= 2 then trimmed.substring(1, trimmed.length - 1) else trimmed
      else trimmed
    // Unescape POSIX backslash-escaped spaces/parens if not a Windows backslash path
    val isWindowsDrive = unquoted.length >= 2 && unquoted(1) == ':'
    if !isWindowsDrive && unquoted.contains("\\") then
      unquoted.replace("\\ ", " ").replace("\\(", "(").replace("\\)", ")").replace("\\\\", "\\")
    else unquoted

end ApplyCommand
