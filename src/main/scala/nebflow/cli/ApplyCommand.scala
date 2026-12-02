package nebflow.cli

import cats.effect.IO
import io.circe.syntax.*
import nebflow.core.migration.HostMigrationApply
import nebflow.core.migration.MigrationManifest.*
import nebflow.neblink.core.DeviceIdentity
import nebflow.shared.PathUtil

/**
 * `stand apply` — 解包并原子落位迁移归档到目标数据根（S3 host-migration）。
 * 纯本机离线命令：先解到临时目录校验清单与 SHA-256，再原子落位；冲突默认拒绝并逐条上报，
 * 仅传 `--overwrite` 时覆盖；任何失败自动回滚；不覆盖本机 `device.json` 与 `secrets/`。
 */
object ApplyCommand extends CliCommand:

  def name = "apply"
  def description = "解包并原子落位迁移归档到当前数据根（默认不覆盖冲突、支持 --dry-run / --overwrite / --rebind-self）"
  def subcommands = List(RunApply)

  def examples = List(
    "stand apply D:/backup/stand-pack.tar.gz --dry-run",
    "stand apply D:/backup/stand-pack.tar.gz",
    "stand apply --input D:/backup/stand-pack.tar.gz --rebind-self --overwrite"
  )

  private object RunApply extends CliSubcommand:
    def name = "run"
    def description = "校验并落位迁移包（支持位置参数或 --input）"

    def params = List(
      CliParam("input", Some('i'), "迁移包路径（也可直接作为位置参数传入）"),
      CliParam("dry-run", None, "仅校验归档与检测冲突，不写入目标数据根", isFlag = true),
      CliParam("overwrite", None, "允许覆盖目标数据根中的冲突文件（失败仍完整回滚）", isFlag = true),
      CliParam("rebind-self", None, "将来源主机本地项目重新登记为当前主机的真实 deviceId", isFlag = true),
      CliParam("no-recall", None, "跳过导入后的 memory-db 索引刷新", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val bundleArg = ctx.args.get("input").filter(_.nonEmpty).orElse(ctx.positionalArgs.headOption.filter(_.nonEmpty))
      bundleArg match
        case None => CliResult.Error("需要指定迁移包路径：stand apply <bundle-path>", 2)
        case Some(rawPath) =>
          val bundlePath = os.Path(java.nio.file.Path.of(rawPath).toAbsolutePath.normalize())
          val dryRun = ctx.args.get("dry-run").contains("true")
          val overwrite = ctx.args.get("overwrite").contains("true")
          val rebindSelf = ctx.args.get("rebind-self").contains("true")
          val rebuildRecall = !ctx.args.get("no-recall").contains("true")
          val targetDeviceId =
            if rebindSelf then DeviceIdentity.readDeviceIdOnly
            else None

          val opts = HostMigrationApply.ApplyOptions(
            bundlePath = bundlePath,
            dryRun = dryRun,
            overwrite = overwrite,
            rebindSelf = rebindSelf,
            targetDeviceId = targetDeviceId,
            rebuildRecallIndex = rebuildRecall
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
                    "reboundProjects" -> res.reboundProjects.asJson,
                    "secretsToReenter" -> res.secretsToReenter.asJson,
                    "recallUpdated" -> res.recallUpdated.asJson
                  )
                )
              else
                val header =
                  if res.dryRun then s"[dry-run] stand apply 校验通过（目标数据根：${PathUtil.dataRoot}）"
                  else s"stand apply 完成（目标数据根：${PathUtil.dataRoot}）"
                val counts =
                  s"落位统计：新增 ${res.createdCount}，覆盖 ${res.overwrittenCount}，幂等跳过 ${res.skippedIdempotentCount}，memory-db 刷新=${res.recallUpdated}"
                val rebindLine =
                  if res.reboundProjects.isEmpty then Nil
                  else List(s"已认领到本机设备项目：${res.reboundProjects.mkString(", ")}")
                val secretLines =
                  if res.secretsToReenter.isEmpty then Nil
                  else
                    "以下密钥仅含元数据，请在目标机重新录入：" ::
                      res.secretsToReenter.map(s => s"  - ${s.name} (${s.purpose})")
                CliResult.Text(List(header, counts) ++ rebindLine ++ secretLines)
    }

end ApplyCommand
