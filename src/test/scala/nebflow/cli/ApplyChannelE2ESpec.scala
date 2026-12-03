package nebflow.cli

import cats.effect.unsafe.implicits.global

import nebflow.shared.PathUtil

import scala.sys.process.*

/**
 * apply 通道 Windows 实机端到端（apply 通道事故批 2026-12-02）。
 *
 * **只在 `STAND_HOST_SMOKE=1` 时运行**（真实 schtasks、真 powershell ParseFile、
 * 真进程信号），且全部作用在本 spec 自建的隔离 home / 隔离口（39241）/ 自建
 * 一次性计划任务（`applyfixes-apply-e2e*` 前缀）上——绝不触碰生产根、生产口、
 * 或任何受保护任务名（`\NebflowAutoStart` / `\StandApplyRestart` 等）。
 * 需要 `APPLY_E2E_JAR` 指向本分支构建的 assembly jar（缺省如实 SKIP）。
 *
 * 两个用例：
 *  A. 正常链：真 launcher（spec 自铸 stand.cmd 包装 jar）→ register（解析闸 =
 *     真 ParseFile）→ 计划任务触发 → stop 腿 → start 腿 → health → phase=done
 *     → 任务自删 → 新引擎在役。
 *  B. 兜底链：假 launcher（stop/start 都 no-op）→ stop 腿超时（注入 8s）→
 *     身份核对（监听 pid == Plan.oldPid）→ Stop-Process 强停 → 端口释放 ⇒
 *     在真实计划任务环境证明「launcher 失明」形状可被兜底纠偏。
 */
class ApplyChannelE2ESpec extends munit.FunSuite:

  // 真链路（schtasks 登记→触发→引擎起停→健康）分钟级；munit 默认 30s 测级超时不够。
  override def munitTimeout: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(8, scala.concurrent.duration.MINUTES)

  private lazy val Port: Int =
    scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)
  private val Brand = "applyfixes"

  private def smokeEnabled: Boolean = sys.props.get("stand.host.smoke").contains("1")

  private def jarPath: Option[String] =
    sys.props.get("apply.e2e.jar").map(_.trim).filter(p => p.nonEmpty && os.exists(os.Path(p, os.pwd)))
  private def isWindows: Boolean = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")

  /** 端口监听者（netstat 反查；与本批 GetListenerPid 同口径）。 */
  private def listenerPid: Option[Long] =
    Seq("netstat", "-ano", "-p", "tcp").!!.linesIterator
      .flatMap { line =>
        val cols = line.trim.split("\\s+")
        if cols.length >= 5 && cols(0).equalsIgnoreCase("TCP") && cols(3) == "LISTENING" then
          val addr = cols(1)
          val idx = addr.lastIndexOf(':')
          if idx > 0 && addr.substring(idx + 1) == Port.toString then Some(cols.last.toLong) else None
        else None
      }
      .nextOption()

  private def healthOk: Boolean =
    try
      val conn = java.net.URI
        .create(s"http://127.0.0.1:$Port/api/health")
        .toURL
        .openConnection()
        .asInstanceOf[java.net.HttpURLConnection]
      conn.setConnectTimeout(1500)
      conn.setReadTimeout(1500)
      try conn.getInputStream.readAllBytes()
      finally conn.disconnect()
      true
    catch case _: Exception => false

  /** 有界轮询（秒级预算；每秒一探）。 */
  private def await(label: String, budgetSec: Int)(pred: => Boolean): Boolean =
    val dl = System.currentTimeMillis() + budgetSec * 1000L
    var hit = pred
    while !hit && System.currentTimeMillis() < dl do
      java.util.concurrent.locks.LockSupport.parkNanos(1_000_000_000L)
      hit = pred
    assert(hit, s"$label: budget ${budgetSec}s exceeded")
    hit

  private def writeLauncher(dir: os.Path, name: String, jar: String): os.Path =
    val l = dir / name
    os.write.over(
      l,
      s"@echo off\r\njava --add-opens java.base/java.lang=ALL-UNNAMED -jar \"$jar\" %*\r\n",
      createFolders = true
    )
    l

  /** 无条件清场：台账 stop --home root（真路径）→ 端口兜底强停（防断言/超时遗留引擎污染下跑）。 */
  private def stopHomeEngine(launcher: os.Path, root: os.Path): Unit =
    try
      val p = new java.lang.ProcessBuilder("cmd", "/c", launcher.toString, "stop", "--home", root.toString)
        .redirectErrorStream(true)
        .start()
      p.getInputStream.readAllBytes()
      p.waitFor()
    catch case _: Exception => ()
    if listenerPid.isDefined then listenerPid.foreach(pid => Seq("taskkill", "/F", "/PID", pid.toString).!)

  private def startEngine(launcher: os.Path, root: os.Path): Unit =
    val p = new java.lang.ProcessBuilder(
      "cmd",
      "/c",
      launcher.toString,
      "start",
      "--no-browser",
      "--port",
      Port.toString,
      "--home",
      root.toString
    )
      .redirectErrorStream(true)
      .start()
    val raw = p.getInputStream.readAllBytes() // 控制台输出可能非 UTF-8（中文 Windows 码页），走容错解码
    val out = nebflow.shared.ChildProcOutput.decodeChildOutput(raw)
    val code = p.waitFor()
    assertEquals(code, 0, s"launcher start failed: $out")
    await("engine health after start", 60)(healthOk)

  private def planFor(
    root: os.Path,
    launcher: os.Path,
    winTask: String,
    oldPid: Option[Long],
    stopSec: Int,
    healthSec: Int
  ): DetachedApply.Plan =
    DetachedApply.Plan(
      kind = DetachedApply.Kind.Restart,
      dataRoot = root,
      installDir = root / "bin",
      launcher = launcher.toString,
      port = Port,
      layout = DetachedApply.Layout.WinsortFlat,
      targetVersion = None,
      oldPid = oldPid,
      winTask = winTask,
      stopDeadlineSec = stopSec,
      healthDeadlineSec = healthSec
    )

  private def taskGone(name: String): Boolean = Seq("schtasks", "/Query", "/TN", name).! != 0

  private def deleteTask(name: String): Unit =
    try Seq("schtasks", "/Delete", "/F", "/TN", name).!
    catch case _: Exception => ()

  test(
    "apply channel e2e A: register→task→parse gate→stop→start→done (real schtasks+PS)".tag(
      munit.Tag("host-smoke")
    )
  ) {
    assume(smokeEnabled, "STAND_HOST_SMOKE=1 required (real Task Scheduler + powershell)")
    assume(isWindows, "Windows-only channel face")
    assume(jarPath.isDefined, "APPLY_E2E_JAR must point at the built assembly jar")

    val originalRoot = PathUtil.dataRoot
    val root = os.temp.dir(prefix = s"$Brand-e2e-home")
    val launcher = writeLauncher(root / "bin", "stand.cmd", jarPath.get)
    try
      PathUtil.setDataRoot(root)
      startEngine(launcher, root)
      val enginePid = listenerPid.getOrElse(fail("no listener on the isolated port after start"))
      val plan = planFor(root, launcher, s"$Brand-apply-e2e", Some(enginePid), stopSec = 30, healthSec = 60)

      val r = DetachedApply.register(plan).unsafeRunSync()
      assertEquals(r.isRight, true, s"register must succeed: $r")

      await("apply phase=done", 150) {
        os.exists(DetachedApply.statePath(root)) &&
        os.read(DetachedApply.statePath(root)).contains("\"phase\":\"done\"")
      }
      val log = os.read(DetachedApply.logPath(root))
      assert(log.contains("=== apply done ==="), log.take(2000))
      await("engine serving again after apply", 60)(healthOk)
      assert(listenerPid.exists(_ != enginePid), "a NEW engine pid must serve after the restart apply")
      // 任务自删（apply 成功路径删除自己注册的任务）
      await("apply task self-deleted", 20)(taskGone(s"$Brand-apply-e2e"))

      // 清场：停掉本 spec 的隔离引擎（自家 home 台账，正常 stop 面）
      val stop = new java.lang.ProcessBuilder("cmd", "/c", launcher.toString, "stop", "--home", root.toString)
        .redirectErrorStream(true)
        .start()
      stop.getInputStream.readAllBytes()
      stop.waitFor()
      await("isolated engine stopped", 30)(listenerPid.isEmpty)
    finally
      PathUtil.setDataRoot(originalRoot)
      deleteTask(s"$Brand-apply-e2e")
      stopHomeEngine(launcher, root) // 无条件兜底清场（防断言/超时遗留引擎）
    end try
  }

  test(
    "apply channel e2e B: fallback force-stop fires when launcher is blind (identity verified)".tag(
      munit.Tag("host-smoke")
    )
  ) {
    assume(smokeEnabled, "STAND_HOST_SMOKE=1 required (real Task Scheduler + powershell)")
    assume(isWindows, "Windows-only channel face")
    assume(jarPath.isDefined, "APPLY_E2E_JAR must point at the built assembly jar")

    val originalRoot = PathUtil.dataRoot
    val root = os.temp.dir(prefix = s"$Brand-e2e-home")
    val realLauncher = writeLauncher(root / "bin", "stand.cmd", jarPath.get)
    try
      PathUtil.setDataRoot(root)
      startEngine(realLauncher, root)
      val enginePid = listenerPid.getOrElse(fail("no listener on the isolated port after start"))

      // 假 launcher：stop/start 全部 no-op —— launcher 对引擎「失明」（事故形状）
      val fake = root / "bin" / "stand-fake.cmd"
      os.write.over(fake, "@echo off\r\nexit /b 0\r\n", createFolders = true)
      val plan = planFor(root, fake, s"$Brand-apply-e2e-fb", Some(enginePid), stopSec = 8, healthSec = 12)

      val r = DetachedApply.register(plan).unsafeRunSync()
      assertEquals(r.isRight, true, s"register must succeed: $r")

      await("fallback fired in the apply log", 60) {
        os.exists(DetachedApply.logPath(root)) &&
        os.read(DetachedApply.logPath(root)).contains("identity verified, force Stop-Process")
      }
      await("blind-held port freed by the fallback", 60)(listenerPid.isEmpty)
      assert(!healthOk, "force-stopped engine must not serve")
      await("apply task self-deleted (failure path)", 30)(taskGone(s"$Brand-apply-e2e-fb"))
      val log = os.read(DetachedApply.logPath(root))
      val fallbackLines = log.linesIterator.filter(_.contains("fallback")).mkString(" | ")
      assert(fallbackLines.contains(enginePid.toString), s"fallback must name the verified pid: $fallbackLines")
    finally
      PathUtil.setDataRoot(originalRoot)
      deleteTask(s"$Brand-apply-e2e-fb")
      stopHomeEngine(realLauncher, root) // 无条件兜底清场（防断言/超时遗留引擎）
    end try
  }
