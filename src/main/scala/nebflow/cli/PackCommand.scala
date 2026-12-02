package nebflow.cli

import cats.effect.IO
import io.circe.syntax.*
import nebflow.core.migration.{HostMigrationPack, SessionRetentionPolicy}
import nebflow.core.migration.MigrationManifest.*
import nebflow.shared.PathUtil
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * `stand pack` — 打包当前数据根的迁移归档（S2 host-migration）。
 * 纯本机离线命令，对源数据根严格只读；会话过滤共用 `SessionRetentionPolicy.classifySessionRetention`；
 * 密钥值不进包，仅写入名称与用途元数据。
 */
object PackCommand extends CliCommand:

  def name = "pack"
  def description = "打包当前数据根用于主机迁移（默认常驻会话全部 + 非常驻最近 7 天，密钥值不进包）"
  def subcommands = List(RunPack)

  def examples = List(
    "stand pack --dry-run",
    "stand pack -o D:/backup/stand-migration.tar.gz",
    "stand pack --all-sessions -o stand-full.tar.gz"
  )

  private object RunPack extends CliSubcommand:
    def name = "run"
    def description = "执行打包或 --dry-run 预览"

    def params = List(
      CliParam("output", Some('o'), "输出迁移包路径（默认当前目录下 stand-pack-<时间>.tar.gz）"),
      CliParam("dry-run", None, "仅预览将打包的类别、文件数与体积，不写磁盘", isFlag = true),
      CliParam("all-sessions", None, "逃生开关：包含已超期非常驻会话", isFlag = true),
      CliParam("retention-days", None, "非常驻会话保留天数（默认 7）", default = Some("7"))
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val dryRun = ctx.args.get("dry-run").contains("true")
      val allSessions = ctx.args.get("all-sessions").contains("true")
      val retentionDays = ctx.args.get("retention-days").flatMap(_.toIntOption).getOrElse(SessionRetentionPolicy.DefaultRetentionDays).max(1)
      val outArg = ctx.args.get("output").filter(_.nonEmpty).orElse(ctx.positionalArgs.headOption.filter(_.nonEmpty))
      val outputPath = outArg match
        case Some(raw) => os.Path(java.nio.file.Path.of(raw).toAbsolutePath.normalize())
        case None =>
          val ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now())
          os.pwd / s"stand-pack-$ts.tar.gz"

      val opts = HostMigrationPack.PackOptions(
        outputPath = outputPath,
        dryRun = dryRun,
        allSessions = allSessions,
        retentionDays = retentionDays
      )

      HostMigrationPack.run(PathUtil.dataRoot, opts) match
        case Left(err) => CliResult.Error(err, 1)
        case Right(res) =>
          if ctx.json then
            CliResult.Json(
              io.circe.Json.obj(
                "dryRun" -> res.dryRun.asJson,
                "outputPath" -> res.outputPath.map(_.toString).asJson,
                "archiveBytes" -> res.archiveBytes.asJson,
                "fileCount" -> res.manifest.items.size.asJson,
                "totalBytes" -> res.manifest.items.map(_.sizeBytes).sum.asJson,
                "sessionStats" -> res.manifest.sessionStats.asJson,
                "secretsMetadataCount" -> res.manifest.secretsMetadata.size.asJson,
                "categories" -> res.categories.map { c =>
                  io.circe.Json.obj(
                    "category" -> c.category.asJson,
                    "fileCount" -> c.fileCount.asJson,
                    "totalBytes" -> c.totalBytes.asJson
                  )
                }.asJson
              )
            )
          else
            val totalBytes = res.manifest.items.map(_.sizeBytes).sum
            val st = res.manifest.sessionStats
            val header =
              if res.dryRun then s"[dry-run] stand pack 预览（源数据根：${PathUtil.dataRoot}）"
              else s"stand pack 完成：${res.outputPath.map(_.toString).getOrElse("")}（归档体积 ${formatBytes(res.archiveBytes)}）"
            val catLines = res.categories.map(c => s"  - ${c.category}: ${c.fileCount} files (${formatBytes(c.totalBytes)})")
            val sessionLine =
              s"会话统计：常驻 ${st.residentCount}，非常驻纳入 ${st.ephemeralIncludedCount}，非常驻超期排除 ${st.ephemeralExcludedCount}（省 ${formatBytes(st.excludedSessionBytes)}），孤儿保留 ${st.orphanCount}"
            val secretLine =
              if res.manifest.secretsMetadata.isEmpty then "密钥：无（值永不进包）"
              else s"密钥：${res.manifest.secretsMetadata.size} 项仅导元数据（值不进包，目标机需重新录入）"
            CliResult.Text(
              List(header, s"总文件数：${res.manifest.items.size}（原始 ${formatBytes(totalBytes)}）", sessionLine, secretLine) ++ catLines
            )
    }

  private def formatBytes(b: Long): String =
    if b < 1024 then s"${b} B"
    else if b < 1024 * 1024 then f"${b / 1024.0}%.1f KB"
    else if b < 1024L * 1024 * 1024 then f"${b / (1024.0 * 1024.0)}%.1f MB"
    else f"${b / (1024.0 * 1024.0 * 1024.0)}%.2f GB"

end PackCommand
