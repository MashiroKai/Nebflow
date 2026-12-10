package nebflow.cli

import cats.effect.IO
import io.circe.syntax.*
import nebflow.core.migration.MigrationManifest.*
import nebflow.core.migration.{HostMigrationPack, SessionRetentionPolicy}
import nebflow.shared.PathUtil

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId}
import java.util.Arrays

/**
 * `stand pack` — 打包当前数据根的迁移归档（S2 host-migration）。
 * 纯本机离线命令，对源数据根严格只读；会话过滤共用 `SessionRetentionPolicy.classifySessionRetention`；
 * 凭据（`secrets/` + `.askuser/` + `secrets-meta.json` + `secrets-catalog.md`）强制设口令加密成 `secrets.enc` 随包。
 */
object PackCommand extends CliCommand:

  def name = "pack"
  def description = "打包当前数据根用于主机迁移（常驻全量 + 非常驻 7 天，凭据加密随包）"
  def subcommands = List(RunPack)

  def examples = List(
    "stand pack --dry-run",
    "stand pack -o D:/backup/stand-migration.tar.gz",
    "stand pack --all-sessions --passphrase-file /tmp/pass.txt -o stand-full.tar.gz"
  )

  private object RunPack extends CliSubcommand:
    def name = "run"
    def description = "执行打包或 --dry-run 预览"

    def params = List(
      CliParam("output", Some('o'), "输出迁移包路径（默认当前目录下 stand-pack-<时间>.tar.gz）"),
      CliParam("dry-run", None, "仅预览将打包的类别、文件数与体积，不写磁盘", isFlag = true),
      CliParam("all-sessions", None, "逃生开关：包含已超期非常驻会话", isFlag = true),
      CliParam("retention-days", None, "非常驻会话保留天数（默认 7）", default = Some("7")),
      CliParam("passphrase-file", None, "从文件读取加密口令（非交互场景必传，只读一次）")
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val dryRun = ctx.args.get("dry-run").contains("true")
      val allSessions = ctx.args.get("all-sessions").contains("true")
      val retentionDays = ctx.args
        .get("retention-days")
        .flatMap(_.toIntOption)
        .getOrElse(SessionRetentionPolicy.DefaultRetentionDays)
        .max(1)
      val passFileOpt = ctx.args.get("passphrase-file").filter(_.nonEmpty)
      val outArg = ctx.args.get("output").filter(_.nonEmpty).orElse(ctx.positionalArgs.headOption.filter(_.nonEmpty))
      val outputPath = outArg match
        case Some(raw) => os.Path(java.nio.file.Path.of(raw).toAbsolutePath.normalize())
        case None =>
          val ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now())
          os.pwd / s"stand-pack-$ts.tar.gz"

      val passProvider: Option[() => Either[String, Array[Char]]] =
        if dryRun then None
        else
          passFileOpt match
            case Some(pf) => Some(() => readPassphraseFileOnce(pf))
            case None =>
              Option(System.console()) match
                case Some(console) => Some(() => readInteractivePassphraseTwice(console))
                case None => None // Non-interactive without --passphrase-file will fail-closed in HostMigrationPack

      val opts = HostMigrationPack.PackOptions(
        outputPath = outputPath,
        dryRun = dryRun,
        allSessions = allSessions,
        retentionDays = retentionDays,
        passphraseProvider = passProvider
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
                "encryptedSecrets" -> res.manifest.encryption.exists(_.secretsEncrypted).asJson,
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
              else
                s"stand pack 完成：${res.outputPath.map(_.toString).getOrElse("")}（归档体积 ${formatBytes(res.archiveBytes)}）"
            val catLines =
              res.categories.map(c => s"  - ${c.category}: ${c.fileCount} files (${formatBytes(c.totalBytes)})")
            val sessionLine =
              s"会话统计：常驻 ${st.residentCount}，非常驻纳入 ${st.ephemeralIncludedCount}，非常驻超期排除 ${st.ephemeralExcludedCount}（省 ${formatBytes(st.excludedSessionBytes)}），孤儿保留 ${st.orphanCount}"
            val secretLine =
              if res.dryRun then s"凭据：${res.manifest.secretsMetadata.size} 项（打包时将加密为 secrets.enc）"
              else s"凭据：已使用 PBKDF2WithHmacSHA256 + AES-256-GCM 加密随包（${res.manifest.secretsMetadata.size} 项）"
            CliResult.Text(
              List(
                header,
                s"总文件数：${res.manifest.items.size}（原始 ${formatBytes(totalBytes)}）",
                sessionLine,
                secretLine
              ) ++ catLines
            )
    }

  private[cli] def readPassphraseFileOnce(pathStr: String): Either[String, Array[Char]] =
    val p = java.nio.file.Path.of(pathStr).toAbsolutePath.normalize()
    if !Files.isRegularFile(p) then Left(s"Passphrase file not found: $p")
    else
      val raw = Files.readAllBytes(p)
      try
        val text = new String(raw, StandardCharsets.UTF_8).stripSuffix("\n").stripSuffix("\r")
        if text.isEmpty then Left(s"Passphrase file is empty: $p")
        else Right(text.toCharArray)
      finally Arrays.fill(raw, 0.toByte)

  private def readInteractivePassphraseTwice(console: java.io.Console): Either[String, Array[Char]] =
    val p1 = console.readPassword("请设置迁移包凭据加密口令（不回显）: ")
    if p1 == null || p1.isEmpty then Left("口令不能为空")
    else
      val p2 = console.readPassword("请再次输入口令确认: ")
      if p2 == null || !Arrays.equals(p1, p2) then
        Arrays.fill(p1, '\u0000')
        if p2 != null then Arrays.fill(p2, '\u0000')
        Left("两次输入的口令不一致")
      else
        Arrays.fill(p2, '\u0000')
        Right(p1)

  private def formatBytes(b: Long): String =
    if b < 1024 then s"${b} B"
    else if b < 1024 * 1024 then f"${b / 1024.0}%.1f KB"
    else if b < 1024L * 1024 * 1024 then f"${b / (1024.0 * 1024.0)}%.1f MB"
    else f"${b / (1024.0 * 1024.0 * 1024.0)}%.2f GB"

end PackCommand
