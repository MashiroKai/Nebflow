package nebflow.core

import java.nio.charset.StandardCharsets
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId}

/**
 * Windows 启动脚本对账与自动刷新（windows-launcher-encoding 批 + 去 stand.ps1 批）：
 *   新 jar 落地或 CLI 启动时，对比安装目录中的 `stand.cmd` / `stand` 与包内
 *   权威模板（`/launcher/stand.cmd`、`/launcher/stand`）：
 *   - 仅刷新**已存在**的目标脚本（绝不在 `target/` 等构建目录凭空生成脚本）；
 *   - 字节一致则零写盘；
 *   - 不一致则先备份为 `<name>.bak-<yyyyMMdd-HHmmss>` 再写入新版模板；
 *   - 若安装目录存在历史遗留的 `stand.ps1`，直接删除（避免 PowerShell ExecutionPolicy=Restricted 拦截，由 `stand.exe` / `stand.cmd` 接管）。
 */
object LauncherRefresh:

  val CmdResource = "/launcher/stand.cmd"
  val ShResource = "/launcher/stand"

  private val Utf8Bom: Array[Byte] = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte)

  private val TsFmt: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())

  enum FileOutcome:
    case Absent
    case Unchanged
    case Created
    case Updated(backup: os.Path)
    case Removed

  final case class RefreshSummary(cmd: FileOutcome, ps1: FileOutcome, sh: FileOutcome = FileOutcome.Absent)

  def loadTemplateBytes(resource: String, withBom: Boolean, crlf: Boolean = true): Either[String, Array[Byte]] =
    try
      val stream = getClass.getResourceAsStream(resource)
      if stream == null then Left(s"launcher template missing: $resource")
      else
        val raw =
          try new String(stream.readAllBytes(), StandardCharsets.UTF_8)
          finally stream.close()
        val normalized = raw.replace("\r\n", "\n")
        val text = if crlf then normalized.replace("\n", "\r\n") else normalized
        val body = text.getBytes(StandardCharsets.UTF_8)
        Right(if withBom then Utf8Bom ++ body else body)
    catch case e: Throwable => Left(Option(e.getMessage).getOrElse(e.toString))

  private def uniqueBackupPath(target: os.Path, stamp: String): os.Path =
    val base = s"${target.last}.bak-$stamp"
    val first = target / os.up / base
    if !os.exists(first) then first
    else
      var idx = 2
      while os.exists(target / os.up / s"$base-$idx") do idx += 1
      target / os.up / s"$base-$idx"

  private def reconcileOne(
    target: os.Path,
    resource: String,
    withBom: Boolean,
    stamp: String,
    crlf: Boolean = true,
    createIfAbsent: Boolean = false
  ): Either[String, FileOutcome] =
    if !os.exists(target) || !os.isFile(target) then
      if !createIfAbsent then Right(FileOutcome.Absent)
      else
        loadTemplateBytes(resource, withBom, crlf).map { expected =>
          os.write.over(target, expected)
          FileOutcome.Created
        }
    else
      loadTemplateBytes(resource, withBom, crlf).map { expected =>
        val current = os.read.bytes(target)
        if java.util.Arrays.equals(current, expected) then FileOutcome.Unchanged
        else
          val bak = uniqueBackupPath(target, stamp)
          os.copy(target, bak, replaceExisting = false)
          os.write.over(target, expected)
          FileOutcome.Updated(bak)
      }

  private def removeLegacyFile(target: os.Path): FileOutcome =
    if os.exists(target) && os.isFile(target) then
      os.remove(target)
      FileOutcome.Removed
    else FileOutcome.Absent

  def reconcileInstallDir(
    installDir: os.Path,
    now: Instant = Instant.now()
  ): Either[String, RefreshSummary] =
    if !os.isDir(installDir) then Right(RefreshSummary(FileOutcome.Absent, FileOutcome.Absent, FileOutcome.Absent))
    else
      val stamp = TsFmt.format(now)
      val hasWinLauncher =
        os.isFile(installDir / "stand.cmd") || os.isFile(installDir / "stand.exe") || os.isFile(
          installDir / "stand.ps1"
        )
      for
        cmd <- reconcileOne(installDir / "stand.cmd", CmdResource, withBom = false, stamp)
        ps1 = removeLegacyFile(installDir / "stand.ps1")
        sh <- reconcileOne(
          installDir / "stand",
          ShResource,
          withBom = false,
          stamp,
          crlf = false,
          createIfAbsent = hasWinLauncher
        )
      yield RefreshSummary(cmd, ps1, sh)

  /** 仅在 Windows 且运行于已安装 jar 时尽力对账安装目录，不抛异常、不阻断启动。 */
  def reconcileRunningInstallDir(): Unit =
    val isWindows = sys.props.getOrElse("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("windows")
    if !isWindows then ()
    else
      try
        val candidates = scala.collection.mutable.LinkedHashSet.empty[os.Path]
        val codeLoc = Option(getClass.getProtectionDomain)
          .flatMap(pd => Option(pd.getCodeSource))
          .flatMap(cs => Option(cs.getLocation))
        codeLoc.foreach { url =>
          val p = os.Path(java.nio.file.Paths.get(url.toURI))
          if os.isFile(p) && p.last.endsWith(".jar") then
            val parent = p / os.up
            candidates += parent
            if parent / os.up != parent && (parent / os.up).last == "versions" then
              candidates += (parent / os.up / os.up)
        }
        candidates.foreach { dir =>
          if os.exists(dir / "stand.cmd") || os.exists(dir / "stand.ps1") || os.exists(dir / "stand") || os.exists(
              dir / "stand.exe"
            )
          then reconcileInstallDir(dir)
        }
      catch case _: Throwable => ()
end LauncherRefresh
