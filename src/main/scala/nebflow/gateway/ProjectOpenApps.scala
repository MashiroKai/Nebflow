package nebflow.gateway

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Host-local application discovery and shell-free project opening. */
private[gateway] object ProjectOpenApps:
  final case class App(id: String, label: String, command: List[String], icon: Option[String] = None)

  private val macIcons = Map(
    "finder" -> "/System/Library/CoreServices/Finder.app/Contents/Resources/Finder.icns",
    "vscode" -> "/Applications/Visual Studio Code.app/Contents/Resources/Code.icns",
    "terminal" -> "/Applications/Utilities/Terminal.app/Contents/Resources/Terminal.icns",
    "iterm" -> "/Applications/iTerm.app/Contents/Resources/iTerm2 App Icon for Release.icns",
    "ms-word" -> "/Applications/Microsoft Word.app/Contents/Resources/MSWD.icns",
    "ms-ppt" -> "/Applications/Microsoft PowerPoint.app/Contents/Resources/PPT3.icns",
    "ms-excel" -> "/Applications/Microsoft Excel.app/Contents/Resources/XCEL.icns",
    "wps-writer" -> "/Applications/wpsoffice.app/Contents/Resources/wpsoffice.icns",
    "wps-pres" -> "/Applications/wpsoffice.app/Contents/Resources/wpsoffice.icns",
    "wps-et" -> "/Applications/wpsoffice.app/Contents/Resources/wpsoffice.icns",
    "libre-writer" -> "/Applications/LibreOffice.app/Contents/Resources/writer.icns",
    "libre-impress" -> "/Applications/LibreOffice.app/Contents/Resources/impress.icns",
    "libre-calc" -> "/Applications/LibreOffice.app/Contents/Resources/calc.icns"
  )

  def iconPath(app: App): Option[Path] =
    macIcons.get(app.id).filter(exists).flatMap { source =>
      Try {
        val dir = nebflow.shared.PathUtil.dataRoot.toNIO.resolve("cache/app-icons")
        Files.createDirectories(dir)
        val target = dir.resolve(app.id + ".png")
        if !Files.exists(target) || Files
            .getLastModifiedTime(target)
            .compareTo(Files.getLastModifiedTime(Paths.get(source))) < 0
        then
          val temporary = Files.createTempFile(dir, app.id, ".png")
          try
            val process =
              new ProcessBuilder("/usr/bin/sips", "-s", "format", "png", source, "--out", temporary.toString)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            require(process.waitFor() == 0, "Icon conversion failed")
            Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
          finally Files.deleteIfExists(temporary)
        target
      }.toOption
    }

  private def executable(path: String): Boolean = Files.isExecutable(Paths.get(path))
  private def exists(path: String): Boolean = Files.exists(Paths.get(path))

  private def onPath(name: String): Option[String] =
    sys.env
      .getOrElse("PATH", "")
      .split(java.io.File.pathSeparator)
      .iterator
      .filter(_.nonEmpty)
      .map(p => Paths.get(p, name).toString)
      .find(executable)

  private def windowsCommand(execPath: String): List[String] =
    val lower = execPath.toLowerCase(java.util.Locale.ROOT)
    if lower.endsWith(".cmd") || lower.endsWith(".bat") then List("cmd.exe", "/c", execPath)
    else List(execPath)

  def normalizeOfficeExt(rawExt: String): String =
    Option(rawExt).map(_.trim.toLowerCase(java.util.Locale.ROOT).stripPrefix(".")).getOrElse("") match
      case "doc" | "docx" => "docx"
      case "ppt" | "pptx" => "pptx"
      case "xls" | "xlsx" | "xlsm" => "xlsx"
      case other => other

  private def firstExistingFile(candidates: Seq[String]): Option[String] =
    candidates.iterator.filter(p => p.nonEmpty && Files.isRegularFile(Paths.get(p))).toSeq.headOption

  private def windowsOfficeExe(exeName: String): Option[String] =
    val pf = sys.env.getOrElse("ProgramFiles", "C:\\Program Files")
    val pf86 = sys.env.getOrElse("ProgramFiles(x86)", "C:\\Program Files (x86)")
    val candidates = List(
      Paths.get(pf, "Microsoft Office", "root", "Office16", exeName).toString,
      Paths.get(pf86, "Microsoft Office", "root", "Office16", exeName).toString,
      Paths.get(pf, "Microsoft Office", "Office16", exeName).toString,
      Paths.get(pf86, "Microsoft Office", "Office16", exeName).toString,
      Paths.get(pf, "Microsoft Office", "Office15", exeName).toString,
      Paths.get(pf86, "Microsoft Office", "Office15", exeName).toString
    )
    firstExistingFile(candidates).orElse(onPath(exeName))

  private def windowsWpsExe(exeName: String): Option[String] =
    val localAppData = sys.env.getOrElse("LOCALAPPDATA", "")
    val pf = sys.env.getOrElse("ProgramFiles", "C:\\Program Files")
    val pf86 = sys.env.getOrElse("ProgramFiles(x86)", "C:\\Program Files (x86)")
    val baseDirs = List(
      if localAppData.nonEmpty then Paths.get(localAppData, "Kingsoft", "WPS Office") else null,
      Paths.get(pf, "Kingsoft", "WPS Office"),
      Paths.get(pf86, "Kingsoft", "WPS Office")
    ).filter(p => p != null && Files.isDirectory(p))

    val scanned = baseDirs.flatMap { base =>
      Try {
        val stream = Files.list(base)
        try
          stream
            .iterator()
            .asScala
            .flatMap { sub =>
              List(
                sub.resolve("office6").resolve(exeName).toString,
                sub.resolve(exeName).toString
              )
            }
            .toList
        finally stream.close()
      }.getOrElse(Nil)
    }
    firstExistingFile(scanned).orElse(onPath(exeName))

  private def windowsLibreOfficeExe(): Option[String] =
    val pf = sys.env.getOrElse("ProgramFiles", "C:\\Program Files")
    val pf86 = sys.env.getOrElse("ProgramFiles(x86)", "C:\\Program Files (x86)")
    val candidates = List(
      Paths.get(pf, "LibreOffice", "program", "soffice.exe").toString,
      Paths.get(pf86, "LibreOffice", "program", "soffice.exe").toString
    )
    firstExistingFile(candidates).orElse(onPath("soffice.exe"))

  def detectOfficeApps(rawExt: String): List[App] =
    val ext = normalizeOfficeExt(rawExt)
    val os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
    if os.contains("mac") && executable("/usr/bin/open") then
      val open = "/usr/bin/open"
      val specific = ext match
        case "docx" =>
          List(
            Option.when(exists("/Applications/Microsoft Word.app"))(
              App("ms-word", "Microsoft Word", List(open, "-a", "Microsoft Word"))
            ),
            Option.when(exists("/Applications/wpsoffice.app"))(
              App("wps-writer", "WPS 文字", List(open, "-a", "wpsoffice"))
            ),
            Option.when(exists("/Applications/LibreOffice.app"))(
              App("libre-writer", "LibreOffice Writer", List(open, "-a", "LibreOffice"))
            )
          ).flatten
        case "pptx" =>
          List(
            Option.when(exists("/Applications/Microsoft PowerPoint.app"))(
              App("ms-ppt", "Microsoft PowerPoint", List(open, "-a", "Microsoft PowerPoint"))
            ),
            Option.when(exists("/Applications/wpsoffice.app"))(
              App("wps-pres", "WPS 演示", List(open, "-a", "wpsoffice"))
            ),
            Option.when(exists("/Applications/LibreOffice.app"))(
              App("libre-impress", "LibreOffice Impress", List(open, "-a", "LibreOffice"))
            )
          ).flatten
        case "xlsx" =>
          List(
            Option.when(exists("/Applications/Microsoft Excel.app"))(
              App("ms-excel", "Microsoft Excel", List(open, "-a", "Microsoft Excel"))
            ),
            Option.when(exists("/Applications/wpsoffice.app"))(
              App("wps-et", "WPS 表格", List(open, "-a", "wpsoffice"))
            ),
            Option.when(exists("/Applications/LibreOffice.app"))(
              App("libre-calc", "LibreOffice Calc", List(open, "-a", "LibreOffice"))
            )
          ).flatten
        case _ => Nil
      specific :+ App("system", "系统默认应用", List(open))
    else if os.contains("windows") then
      val specific = ext match
        case "docx" =>
          List(
            windowsOfficeExe("WINWORD.EXE").map(p => App("ms-word", "Microsoft Word", List(p))),
            windowsWpsExe("wps.exe").map(p => App("wps-writer", "WPS 文字", List(p))),
            windowsLibreOfficeExe().map(p => App("libre-writer", "LibreOffice Writer", List(p, "--writer")))
          ).flatten
        case "pptx" =>
          List(
            windowsOfficeExe("POWERPNT.EXE").map(p => App("ms-ppt", "Microsoft PowerPoint", List(p))),
            windowsWpsExe("wpp.exe").map(p => App("wps-pres", "WPS 演示", List(p))),
            windowsLibreOfficeExe().map(p => App("libre-impress", "LibreOffice Impress", List(p, "--impress")))
          ).flatten
        case "xlsx" =>
          List(
            windowsOfficeExe("EXCEL.EXE").map(p => App("ms-excel", "Microsoft Excel", List(p))),
            windowsWpsExe("et.exe").map(p => App("wps-et", "WPS 表格", List(p))),
            windowsLibreOfficeExe().map(p => App("libre-calc", "LibreOffice Calc", List(p, "--calc")))
          ).flatten
        case _ => Nil
      specific :+ App("system", "系统默认应用", List("cmd.exe", "/c", "start", ""))
    else if os.contains("linux") then
      val loBin = onPath("libreoffice").orElse(onPath("soffice"))
      val specific = ext match
        case "docx" =>
          List(
            onPath("wps").map(p => App("wps-writer", "WPS 文字", List(p))),
            loBin.map(p => App("libre-writer", "LibreOffice Writer", List(p, "--writer")))
          ).flatten
        case "pptx" =>
          List(
            onPath("wpp").map(p => App("wps-pres", "WPS 演示", List(p))),
            loBin.map(p => App("libre-impress", "LibreOffice Impress", List(p, "--impress")))
          ).flatten
        case "xlsx" =>
          List(
            onPath("et").map(p => App("wps-et", "WPS 表格", List(p))),
            loBin.map(p => App("libre-calc", "LibreOffice Calc", List(p, "--calc")))
          ).flatten
        case _ => Nil
      specific ++ onPath("xdg-open").map(p => App("system", "系统默认应用", List(p))).toList
    else Nil

  def detect(): List[App] =
    val os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
    if os.contains("mac") && executable("/usr/bin/open") then
      val open = "/usr/bin/open"
      List(
        Option.when(exists("/System/Library/CoreServices/Finder.app"))(App("finder", "Finder", List(open))),
        Option.when(exists("/Applications/Visual Studio Code.app"))(
          App("vscode", "VS Code", List(open, "-a", "Visual Studio Code"))
        ),
        Option.when(exists("/System/Applications/Utilities/Terminal.app"))(
          App("terminal", "Terminal", List(open, "-a", "Terminal"))
        ),
        Option.when(exists("/Applications/iTerm.app"))(App("iterm", "iTerm", List(open, "-a", "iTerm")))
      ).flatten
    else if os.contains("linux") then
      List(
        onPath("xdg-open").map(p => App("file-manager", "File manager", List(p))),
        onPath("code").map(p => App("vscode", "VS Code", List(p))),
        onPath("cursor").map(p => App("cursor", "Cursor", List(p)))
      ).flatten
    else if os.contains("windows") then
      List(
        onPath("explorer.exe").map(p => App("file-manager", "File manager", List(p))),
        onPath("code.cmd").orElse(onPath("Code.exe")).map(p => App("vscode", "VS Code", windowsCommand(p))),
        onPath("cursor.cmd").orElse(onPath("Cursor.exe")).map(p => App("cursor", "Cursor", windowsCommand(p))),
        onPath("wt.exe").map(p => App("terminal", "Windows Terminal", List(p, "-d")))
      ).flatten
    else Nil

    end if

  end detect

  /** Validates a user-supplied custom editor executable (or macOS .app bundle) without shell expansion. */
  def validateCustomCommand(rawPath: String): Either[String, App] =
    val trimmed = Option(rawPath).map(_.trim).getOrElse("")
    if trimmed.isEmpty || trimmed.exists(ch => ch == '\u0000' || ch == '\n' || ch == '\r') then
      Left("Custom editor path is required")
    else
      Try {
        val candidate = Paths.get(trimmed)
        require(candidate.isAbsolute, "Custom editor path must be absolute")
        val real = candidate.toRealPath()
        val os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
        val fileName = Option(real.getFileName).map(_.toString).filter(_.nonEmpty).getOrElse("Custom editor")
        if os.contains("mac") && fileName.endsWith(".app") && Files.isDirectory(real) then
          App("custom", fileName.stripSuffix(".app"), List("/usr/bin/open", "-a", real.toString))
        else
          require(Files.isRegularFile(real), "Custom editor must be an existing executable file")
          val lower = fileName.toLowerCase(java.util.Locale.ROOT)
          val okWin =
            lower.endsWith(".exe") || lower.endsWith(".cmd") || lower.endsWith(".bat") || lower.endsWith(".com")
          if os.contains("windows") then require(okWin, "Custom editor must be an .exe, .cmd, .bat, or .com file")
          else require(Files.isExecutable(real), "Custom editor file is not executable")
          val cmd = if os.contains("windows") then windowsCommand(real.toString) else List(real.toString)
          App("custom", fileName, cmd)
      }.toEither.left.map(e => Option(e.getMessage).filter(_.nonEmpty).getOrElse("Invalid custom editor path"))

  /** Both paths must independently resolve to the same existing directory. */
  def registeredPath(requested: String, registered: String): Either[String, Path] =
    Try {
      val candidate = Paths.get(requested)
      val workspace = Paths.get(registered)
      require(candidate.isAbsolute && workspace.isAbsolute, "Workspace must be absolute")
      val real = candidate.toRealPath()
      require(real == workspace.toRealPath() && Files.isDirectory(real), "Path is not the registered project workspace")
      real
    }.toEither.left.map(_ => "Path is not the registered project workspace")

  def launch(app: App, path: Path): Int =
    val process = new ProcessBuilder((app.command :+ path.toString)*).start()
    if process.waitFor(3, TimeUnit.SECONDS) then process.exitValue()
    else 0
end ProjectOpenApps
