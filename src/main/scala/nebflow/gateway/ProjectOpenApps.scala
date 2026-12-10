package nebflow.gateway

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit

import scala.util.Try

/** Host-local application discovery and shell-free project opening. */
private[gateway] object ProjectOpenApps:
  final case class App(id: String, label: String, command: List[String], icon: Option[String] = None)

  private val macIcons = Map(
    "finder" -> "/System/Library/CoreServices/Finder.app/Contents/Resources/Finder.icns",
    "vscode" -> "/Applications/Visual Studio Code.app/Contents/Resources/Code.icns",
    "terminal" -> "/Applications/Utilities/Terminal.app/Contents/Resources/Terminal.icns",
    "iterm" -> "/Applications/iTerm.app/Contents/Resources/iTerm2 App Icon for Release.icns"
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
