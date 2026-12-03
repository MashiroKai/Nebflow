package nebflow.core.hotupdate

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.FunSuite
import nebflow.core.RestartHelper
import nebflow.core.hotrestart.{HotRestart, RestartMode}

import java.util.UUID

class RemoteUpdateOsDispatchSpec extends FunSuite:

  private val isWin = System.getProperty("os.name", "").toLowerCase.contains("win")

  test("RemoteUpdateAction.buildShellInvocation: Windows 走 cmd.exe /c，Unix 维持 /bin/sh -c") {
    assertEquals(RemoteUpdateAction.buildShellInvocation("echo hi", isWindows = true), Seq("cmd.exe", "/c", "echo hi"))
    assertEquals(RemoteUpdateAction.buildShellInvocation("echo hi", isWindows = false), Seq("/bin/sh", "-c", "echo hi"))
  }

  test("RemoteUpdateAction.buildPsFileInvocation & psInstallScript: Windows PowerShell 无交互绕过策略参数") {
    val ps1 = """C:\测试 目录\stand install.ps1"""
    assertEquals(
      RemoteUpdateAction.buildPsFileInvocation(ps1),
      Seq("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", ps1)
    )
    assert(RemoteUpdateAction.psInstallScript(beta = false).contains("Invoke-WebRequest"))
    assert(RemoteUpdateAction.psInstallScript(beta = true).contains("$env:CHANNEL = 'beta'"))
  }

  test("Windows PowerShell -File 真实执行: 路径含空格与中文，成功返回 0，失败返回非零退出码（负控）") {
    if !isWin then ()
    else
      val baseDir = os.temp.dir(prefix = "stand-ps-space-")
      val nestedDir = baseDir / "测试 目录 with spaces"
      os.makeDir.all(nestedDir)
      try
        val okScript = nestedDir / "安装 脚本.ps1"
        val outFile = nestedDir / "输出 结果.txt"
        val bom = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte)
        val psBody =
          s"""Set-Content -Path '${outFile.toString.replace(
              "'",
              "''"
            )}' -Value "ok=$$env:NEBFLOW_STAGED_JAR" -Encoding UTF8
             |exit 0
             |""".stripMargin
        os.write.over(okScript, bom ++ psBody.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        import sys.process.*
        val okCode = Process(
          RemoteUpdateAction.buildPsFileInvocation(okScript.toString),
          None,
          RemoteUpdateAction.StagedJarEnv -> "staged-中文-space.jar"
        ).!
        assertEquals(okCode, 0)
        assert(os.read(outFile).contains("ok=staged-中文-space.jar"))

        // 负控：非零退出码
        val failScript = nestedDir / "失败 脚本.ps1"
        os.write.over(failScript, "exit 7\n")
        val failCode = Process(RemoteUpdateAction.buildPsFileInvocation(failScript.toString)).!
        assertEquals(failCode, 7)
      finally os.remove.all(baseDir)
  }

  test("RestartHelper.buildRestartCommand: 优先使用平台 launcher（含空格与中文），无 launcher 才回退 java -jar") {
    val winLauncher = """C:\测试 目录\stand app\stand.cmd"""
    val winCmd = RestartHelper.buildRestartCommand(
      delaySeconds = 3,
      isWindows = true,
      launcherOpt = Some(winLauncher),
      javaBin = """C:\Java\bin\java.exe""",
      jarPathOpt = Some("""C:\old\stand-assembly-1.0.0.jar""")
    )
    assert(winCmd.isDefined)
    val winLine = winCmd.get.mkString(" ")
    assert(
      winLine.contains(s"'$winLauncher' start --no-browser") && winLine.contains("-WindowStyle Hidden"),
      s"unexpected win cmd: $winLine"
    )
    assert(!winLine.contains("stand-assembly-1.0.0.jar"), "launcher present must not reuse old jar")

    val winFallback = RestartHelper.buildRestartCommand(
      delaySeconds = 2,
      isWindows = true,
      launcherOpt = None,
      javaBin = """C:\Program Files\Java\bin\java.exe""",
      jarPathOpt = Some("""C:\old dir\stand-assembly-1.0.0.jar""")
    )
    assert(winFallback.isDefined)
    val winFallbackLine = winFallback.get.mkString(" ")
    assert(
      winFallbackLine.contains(
        """'C:\Program Files\Java\bin\java.exe' --add-opens java.base/java.lang=ALL-UNNAMED -jar 'C:\old dir\stand-assembly-1.0.0.jar' start --no-browser"""
      ) && winFallbackLine.contains("-WindowStyle Hidden"),
      s"unexpected win fallback cmd: $winFallbackLine"
    )

    val unixLauncher = "/opt/stand 测试/bin/stand"
    val unixCmd = RestartHelper.buildRestartCommand(
      delaySeconds = 2,
      isWindows = false,
      launcherOpt = Some(unixLauncher),
      javaBin = "/usr/bin/java",
      jarPathOpt = Some("/opt/old/stand-assembly-1.0.0.jar")
    )
    assert(unixCmd.isDefined)
    val unixLine = unixCmd.get.mkString(" ")
    assert(unixLine.contains("exec '/opt/stand 测试/bin/stand' start --no-browser"), s"unexpected unix cmd: $unixLine")
    assert(!unixLine.contains("stand-assembly-1.0.0.jar"))

    val fallbackCmd = RestartHelper.buildRestartCommand(
      delaySeconds = 2,
      isWindows = false,
      launcherOpt = None,
      javaBin = "/usr/bin/java",
      jarPathOpt = Some("/opt/old/stand-assembly-1.0.0.jar")
    )
    assert(fallbackCmd.exists(_.mkString(" ").contains("-jar '/opt/old/stand-assembly-1.0.0.jar'")))
  }

  test("HotRestart.buildCommand: jar 形态有 stand.cmd 时走启动器且支持空格/中文路径，不复用旧 JAR") {
    val launcher = """C:\Program Files\stand 测试\stand.cmd"""
    val home = """C:\Users\测试 用户\.stand"""
    val intent = s"""$home\\hot-restart-intent.json"""
    val testPort = scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)
    val cmd = HotRestart.buildCommand(
      form = "jar",
      javaBin = """C:\Java\bin\java.exe""",
      jarPath = Some("""C:\old\stand-assembly-2026.1.1.jar"""),
      intentPath = intent,
      home = home,
      port = testPort,
      launcherOpt = Some(launcher)
    )
    assertEquals(
      cmd,
      Right(
        List(
          "cmd.exe",
          "/c",
          "call",
          launcher,
          "start",
          "--home",
          home,
          "--port",
          testPort.toString,
          "--succeed",
          intent,
          "--no-browser"
        )
      )
    )
    val fallback = HotRestart.buildCommand(
      form = "jar",
      javaBin = "java",
      jarPath = Some("old.jar"),
      intentPath = intent,
      home = home,
      port = testPort
    )
    assert(fallback.toOption.exists(_.head == "java"), s"without launcher must fall back to java: $fallback")
  }

  test("UpdateOrchestrator.request 负控: hotRestart 未装配 -> Aborted(freeze-busy) + onProgress 收到完整阶段帧") {
    val progressRef = Ref.unsafe[IO, List[Json]](Nil)
    val orch = new UpdateOrchestrator(
      hotRestart = None,
      broadcast = _ => IO.unit,
      currentVersion = () => "2026.12.1",
      latestVersion = () => IO.pure(Some("2026.12.2")),
      install = _ => IO.pure(Right("ok"))
    )
    val req = UpdateRequest(
      source = UpdateSource.Website,
      confirm = true,
      channel = UpdateChannel.Stable,
      mode = RestartMode.RejectIfBusy,
      idempotencyKey = Some(s"test-${UUID.randomUUID()}")
    )
    val program = for
      adm <- orch.request(req, onProgress = j => progressRef.update(_ :+ j))
      _ <- waitUntilIdle(orch)
      frames <- progressRef.get
    yield (adm, frames)

    val (adm, frames) = program.unsafeRunSync()
    assert(adm.isInstanceOf[UpdateAdmission.Accepted])
    val phases = frames.flatMap(_.hcursor.downField("phase").as[String].toOption)
    assertEquals(phases, List("checking", "preparing", "freezing", "aborted"))
    val last = frames.last.hcursor
    assertEquals(last.downField("reason").as[String].toOption, Some("freeze-busy"))
    assertEquals(last.downField("source").as[String].toOption, Some("website"))
  }

  test("RemoteUpdateAction.runInstallScript 负控: 注入命令返回非零退出码 -> Left") {
    val prop = "nebflow.hotupdate.installCommand"
    val manifestProp = "nebflow.hotupdate.manifestUrl"
    val prevCmd = sys.props.get(prop)
    val prevMan = sys.props.get(manifestProp)
    try
      sys.props.put(manifestProp, "http://127.0.0.1:1/nonexistent-manifest.json")
      sys.props.put(prop, "exit 7")
      val res = RemoteUpdateAction.runInstallScript(beta = false).unsafeRunSync()
      assert(res.isLeft, s"expected Left on exit 7, got: $res")
      assert(res.left.exists(_.contains("exit code: 7")), s"unexpected error: $res")
    finally
      prevCmd.fold(sys.props.remove(prop))(sys.props.put(prop, _))
      prevMan.fold(sys.props.remove(manifestProp))(sys.props.put(manifestProp, _))
  }

  private def waitUntilIdle(orch: UpdateOrchestrator, attempts: Int = 50): IO[Unit] =
    orch.status.flatMap {
      case Some(active) if active.phase == UpdatePhase.Aborted || active.phase == UpdatePhase.Completed => IO.unit
      case None => IO.unit
      case _ if attempts <= 0 => IO.raiseError(new AssertionError("orchestrator did not settle"))
      case _ => IO.sleep(scala.concurrent.duration.DurationInt(20).millis) *> waitUntilIdle(orch, attempts - 1)
    }
