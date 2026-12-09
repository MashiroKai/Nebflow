package nebflow.cli

import cats.effect.{ExitCode, IO}
import nebflow.shared.PathUtil

import java.io.{IOException, InputStream, OutputStream}
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import scala.util.Try

enum ToolRuntime:
  case Python3, Node

/**
 * Thin forwarding helper for globalized `stand <subcmd>` CLI tools
 * (`terms`, `messages`, `plugins`, `profile`).
 *
 * Locates the underlying script independently of the caller's cwd (explicit
 * sysprop/env override -> dataRoot/tools -> machineRoot/tools -> env roots ->
 * cwd ancestors -> JAR/classpath ancestors -> ~/.stand/tools), spawns the
 * appropriate runtime with UTF-8 stdio, and forwards all arguments, stdin,
 * stdout, stderr, and the exact exit code.
 */
object ToolForwarder:

  private val isWindows: Boolean =
    System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")

  private lazy val pythonCmd: String =
    if !isWindows then "python3"
    else
      List("python", "py")
        .find { cmd =>
          Try {
            val pb = new ProcessBuilder(cmd, "--version")
            pb.redirectErrorStream(true)
            val p = pb.start()
            p.getInputStream.readAllBytes()
            p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
          }.getOrElse(false)
        }
        .getOrElse("python3")

  private def resolveInterpreter(runtime: ToolRuntime): String =
    runtime match
      case ToolRuntime.Python3 => pythonCmd
      case ToolRuntime.Node    => "node"

  private def ancestors(start: os.Path, maxDepth: Int): List[os.Path] =
    Iterator
      .iterate(Option(start))(_.flatMap(p => if p.segmentCount > 0 then Some(p / os.up) else None))
      .take(maxDepth + 1)
      .flatten
      .toList
      .distinct

  private def codeSourceAncestors: List[os.Path] =
    val locOpt = Try {
      Option(getClass.getProtectionDomain.getCodeSource).flatMap(cs => Option(cs.getLocation))
    }.toOption.flatten
    locOpt.toList.flatMap { url =>
      Try(os.Path(Paths.get(url.toURI).toAbsolutePath)).toOption.toList.flatMap { p =>
        val dir = if os.isDir(p) then p else p / os.up
        ancestors(dir, 6)
      }
    }

  def resolveScript(subcmd: String, scriptName: String): Option[os.Path] =
    val sysPropOverride =
      sys.props.get(s"nebflow.cli.$subcmd.toolPath").map(_.trim).filter(_.nonEmpty).map(os.Path(_, os.pwd)).toList
    val envKey = s"STAND_${subcmd.toUpperCase(java.util.Locale.ROOT)}_CLI"
    val envOverride =
      sys.env.get(envKey).map(_.trim).filter(_.nonEmpty).map(os.Path(_, os.pwd)).toList

    val cwd = Try(os.Path(sys.props.getOrElse("user.dir", "."), os.pwd)).getOrElse(os.pwd)
    val envRoots = List("STAND_HOME", "NEBFLOW_HOME", "STAND_PROJECT_ROOT", "STAND_REPO_ROOT")
      .flatMap(k => sys.env.get(k).map(_.trim).filter(_.nonEmpty))
      .flatMap(v => Try(os.Path(v, os.pwd)).toOption)

    val rootCandidates =
      List(PathUtil.dataRoot, PathUtil.machineRoot) ++
        envRoots ++
        ancestors(cwd, 8) ++
        codeSourceAncestors ++
        List(os.home / ".stand", os.home / ".nebflow")

    val scriptCandidates = sysPropOverride ++ envOverride ++ rootCandidates.distinct.map(_ / "tools" / scriptName)
    scriptCandidates.find(os.isFile)
  end resolveScript

  private def pumpStream(in: InputStream, out: OutputStream): Thread =
    val t = new Thread(
      () => {
        val buf = new Array[Byte](8192)
        try
          var n = in.read(buf)
          while n != -1 do
            out.write(buf, 0, n)
            out.flush()
            n = in.read(buf)
        catch case _: IOException => ()
        finally Try(in.close()): Unit
      },
      "stand-tool-forwarder-io"
    )
    t.setDaemon(true)
    t.start()
    t

  def forward(
    subcmd: String,
    scriptName: String,
    runtime: ToolRuntime,
    args: List[String]
  ): IO[ExitCode] =
    IO.blocking {
      resolveScript(subcmd, scriptName) match
        case None =>
          val envKey = s"STAND_${subcmd.toUpperCase(java.util.Locale.ROOT)}_CLI"
          System.err.println(
            s"Error: $scriptName not found (searched dataRoot, cwd ancestors, and install root). " +
              s"Set $envKey to override."
          )
          ExitCode.Error
        case Some(script) =>
          val interp = resolveInterpreter(runtime)
          val cmd = (interp :: script.toString :: args).toArray
          val pb = new ProcessBuilder(cmd*)
          pb.redirectInput(ProcessBuilder.Redirect.INHERIT)
          if runtime == ToolRuntime.Python3 then
            pb.environment().putIfAbsent("PYTHONIOENCODING", "utf-8")
            pb.environment().putIfAbsent("PYTHONUTF8", "1")
          try
            val proc = pb.start()
            val outThread = pumpStream(proc.getInputStream, System.out)
            val errThread = pumpStream(proc.getErrorStream, System.err)
            val code = proc.waitFor()
            outThread.join(5000)
            errThread.join(5000)
            ExitCode(code)
          catch
            case e: IOException =>
              System.err.println(s"Error: failed to execute $interp for $scriptName: ${e.getMessage}")
              ExitCode.Error
    }

end ToolForwarder
