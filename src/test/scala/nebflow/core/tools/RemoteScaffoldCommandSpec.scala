package nebflow.core.tools

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

/**
 * 定向验证 DOSTEL 重挂解除批（#3303）的远端 scaffold 解释器选择。
 *
 * 被验对象是 [[RemoteScaffoldCommand.build]] 产出的 **shell 命令文本**：候选固定为
 * `python3` / `python` / `py -3`，逐个**真实执行**做「>= 3.6」探针，命中者用同一
 * argv 组执行一次 payload；全不可用只打印 `REMOTE_SCAFFOLD_PYTHON_UNAVAILABLE` 且
 * 不碰 payload。
 *
 * WHY 隔离桩：真解释器无法稳定复现「`python3` 存根可见但执行失败」（#3303 的现场），
 * 且不同开发机 PATH 不同。这里每个用例在临时目录里造**假解释器**（`#!/bin/sh` 脚本），
 * 用受限 PATH 跑命令——真实 scaffold（`remote_scaffold.py`）一次都不执行，探针与
 * payload 的全部效果只剩日志里的 argv 记录。
 */
class RemoteScaffoldCommandSpec extends munit.FunSuite:

  private val Marker = "REMOTE_SCAFFOLD_PYTHON_UNAVAILABLE"
  private val payloadScript = "print('scaffold-ran')\n"

  private val encoded =
    java.util.Base64.getEncoder.encodeToString(payloadScript.getBytes(StandardCharsets.UTF_8))
  private val payloadCode = s"import base64;exec(base64.b64decode('$encoded'))"

  private final case class Sandbox(root: Path, bin: Path, log: Path)

  private def posixPath(path: Path): String = path.toAbsolutePath.toString.replace("\\", "/")

  private def sandbox(): Sandbox =
    val root = Files.createTempDirectory("scaffold-command-")
    val bin = Files.createDirectories(root.resolve("bin"))
    Sandbox(root, bin, root.resolve("invocations.log"))

  private def drop(sb: Sandbox): Unit =
    Files.walk(sb.root).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))

  /**
   * 假解释器 = 存根模型：探针（`-c` 里含 `version_info`）按 `probeExit` 收场；
   * payload（`-c` 里含 `base64`）把自己的名字与**逐参边界**写进日志后退出 0。
   * `probeExit != 0` 即「找得到但执行失败/版本不够」——真解释器段一次都不跑。
   */
  private def stub(sb: Sandbox, name: String, probeExit: Int): Unit =
    val log = posixPath(sb.log)
    val script =
      s"""#!/bin/sh
         |is_payload=1
         |for arg in "$$@"; do case "$$arg" in *version_info*) is_payload=0;; esac; done
         |case "$$is_payload" in
         |  0) printf 'PROBE $name\\n' >> '$log'; exit $probeExit;;
         |esac
         |printf 'PAYLOAD $name\\n' >> '$log'
         |printf 'ARG[%s]\\n' "$$@" >> '$log'
         |exit 0
         |""".stripMargin
    val path = sb.bin.resolve(name)
    Files.writeString(path, script, StandardCharsets.UTF_8)
    path.toFile.setExecutable(true)

  private def invocations(sb: Sandbox): List[String] =
    if Files.exists(sb.log) then Files.readAllLines(sb.log, StandardCharsets.UTF_8).asScala.toList
    else Nil

  /**
   * C4 窄修（Gate F 批2 §五）· POSIX shell 能力门：本 spec 的桩解释器是 `#!/bin/sh`
   * 脚本、执行载体是 `sh -c`，而**被测对象**（`RemoteScaffoldCommand.build` 产出的
   * scaffold 命令文本）按契约就是发往远端 POSIX 宿主的 shell 文本 —— 本地执行是
   * 测试脚手架，POSIX 专属。无本地 `sh` 的宿主 ⇒ 记 Skipped（munit 假设语义，
   * 失败方向如实：记的是能力缺口不是引擎行为）；有 `sh` 的宿主（Linux/macOS/带
   * Git-Bash 的 Windows）逐字全跑、覆盖零缩减。进程级缓存（parallelExecution := false）。
   */
  private lazy val posixShellAvailable: Boolean =
    try
      val p = new ProcessBuilder("sh", "-c", "true").start()
      p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
      true // 进程起得来 = 载体在场（退出码无关）
    catch case _: Throwable => false

  private def assumePosixShell(): Unit =
    assume(
      posixShellAvailable,
      "POSIX shell scaffolding: `sh` not resolvable on this host's PATH (the scaffold command text under test is POSIX by contract)"
    )

  /**
   * PATH 只含桩目录：命令里除 shell 内建外不得依赖任何外部工具（真实对端也是
   * `sh` 内建 + 解释器即可）。WHY 用裸 `sh` 而不是 `/bin/sh`：Windows JVM 的
   * CreateProcess 认不出 POSIX 绝对路径（本机基线即 `CreateProcess error=2`），
   * 而 `sh` 走可执行搜索，Linux/macOS 同样命中——本仓既有 spec 同此写法。
   */
  private def run(command: String, sb: Sandbox): (Int, String) =
    val pb = new ProcessBuilder("sh", "-c", command)
    pb.environment().put("PATH", posixPath(sb.bin))
    val running = pb.redirectErrorStream(true).start()
    val out = new String(running.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    (running.waitFor(), out)

  private def build(workspace: String = "/remote/project", device: String = "test-device"): String =
    RemoteScaffoldCommand.build(encoded, workspace, device)

  private def assertPayloadOnly(log: List[String], interp: String): Unit =
    assertEquals(log.count(_.startsWith("PAYLOAD")), 1, s"payload 必须只执行一次: $log")
    assertEquals(log.find(_.startsWith("PAYLOAD")), Some(s"PAYLOAD $interp"), log.mkString("\n"))

  private def assertRefused(sb: Sandbox, code: Int, out: String): Unit =
    assertEquals(code, 0, out)
    assert(out.contains(Marker), out)
    assert(!invocations(sb).exists(_.startsWith("PAYLOAD")), s"payload 不得执行: ${invocations(sb)}")

  test("可用 python3 优先，payload 只执行一次") {
    assumePosixShell()
    val sb = sandbox()
    try
      stub(sb, "python3", 0); stub(sb, "python", 0); stub(sb, "py", 0)
      val (code, out) = run(build(workspace = "/remote/project", device = "test-device"), sb)
      val log = invocations(sb)
      assertEquals(code, 0, out)
      assert(!out.contains(Marker), out)
      assertPayloadOnly(log, "python3")
      assertEquals(log.take(2), List("PROBE python3", "PAYLOAD python3"), log.mkString("\n"))
      assertEquals(
        log.drop(2),
        List(s"ARG[-c]", s"ARG[$payloadCode]", "ARG[/remote/project]", "ARG[test-device]"),
        log.mkString("\n")
      )
      assert(!log.contains("PROBE python"), log.mkString("\n"))
      assert(!log.contains("PROBE py"), log.mkString("\n"))
    finally drop(sb)
  }

  test("#3303 现场：python3 是存根（找得到、执行失败）⇒ 回退 python") {
    assumePosixShell()
    val sb = sandbox()
    try
      stub(sb, "python3", 127); stub(sb, "python", 0); stub(sb, "py", 0)
      val (code, out) = run(build(), sb)
      val log = invocations(sb)
      assertEquals(code, 0, out)
      assert(!out.contains(Marker), out)
      assertPayloadOnly(log, "python")
      assertEquals(log.take(3), List("PROBE python3", "PROBE python", "PAYLOAD python"), log.mkString("\n"))
      assertEquals(
        log.drop(3),
        List("ARG[-c]", s"ARG[$payloadCode]", "ARG[/remote/project]", "ARG[test-device]"),
        log.mkString("\n")
      )
    finally drop(sb)
  }

  test("旧版 python3 不阻塞可用 python（版本闸门按候选独立判定）") {
    assumePosixShell()
    val sb = sandbox()
    try
      stub(sb, "python3", 1); stub(sb, "python", 0); stub(sb, "py", 0)
      val (code, out) = run(build(), sb)
      assertEquals(code, 0, out)
      assert(!out.contains(Marker), out)
      assertPayloadOnly(invocations(sb), "python")
    finally drop(sb)
  }

  test("python3 / python 均不可用 ⇒ py -3 回退，-3 与 -c 边界不被拆坏") {
    assumePosixShell()
    val sb = sandbox()
    try
      stub(sb, "python3", 127); stub(sb, "python", 1); stub(sb, "py", 0)
      val (code, out) = run(build(workspace = "/remote/project", device = "test-device"), sb)
      val log = invocations(sb)
      assertEquals(code, 0, out)
      assert(!out.contains(Marker), out)
      assertPayloadOnly(log, "py")
      assertEquals(
        log.take(4),
        List("PROBE python3", "PROBE python", "PROBE py", "PAYLOAD py"),
        log.mkString("\n")
      )
      assertEquals(
        log.drop(4),
        List("ARG[-3]", "ARG[-c]", s"ARG[$payloadCode]", "ARG[/remote/project]", "ARG[test-device]"),
        log.mkString("\n")
      )
    finally drop(sb)
  }

  test("全部候选版本不足 ⇒ 只落 marker，不执行 payload") {
    assumePosixShell()
    val sb = sandbox()
    try
      stub(sb, "python3", 1); stub(sb, "python", 1); stub(sb, "py", 1)
      val (code, out) = run(build(), sb)
      assertRefused(sb, code, out)
      assertEquals(
        invocations(sb).filter(_.startsWith("PROBE")).sorted,
        List("PROBE py", "PROBE python", "PROBE python3")
      )
    finally drop(sb)
  }

  test("一个解释器都没有 ⇒ 只落 marker，不执行 payload") {
    assumePosixShell()
    val sb = sandbox()
    try
      val (code, out) = run(build(), sb)
      assertRefused(sb, code, out)
      assertEquals(invocations(sb), Nil)
    finally drop(sb)
  }

  test("全部不可用 ⇒ marker 台账逐候选带 rc（tried: name:rc=N）") {
    assumePosixShell()
    val sb = sandbox()
    try
      // 现场模型（2026-12-01 复发）：python3/python 均为商店存根（rc=49）、py 缺失（rc=127）
      stub(sb, "python3", 49); stub(sb, "python", 49); stub(sb, "py", 127)
      val (code, out) = run(build(), sb)
      assertRefused(sb, code, out)
      val line = out.linesIterator.find(_.contains(Marker)).getOrElse("")
      assert(line.contains("python3:rc=49"), line)
      assert(line.contains("python:rc=49"), line)
      assert(line.contains("py-3:rc=127"), line)
    finally drop(sb)
  }

  test("JVM 侧拒绝文案透传 marker 原行；拿不到原行退回旧静态句") {
    val line =
      "REMOTE_SCAFFOLD_PYTHON_UNAVAILABLE: python3 >= 3.6 is required (tried: python3:rc=49 python:rc=49 py -3:rc=127)"
    val msg = RemoteScaffoldCommand.unavailableMessage("DESKTOP-V7EUCHT", """D:\dostel""", line)
    assertEquals(
      msg,
      s"device 'DESKTOP-V7EUCHT', path 'D:\\dostel': $line",
      msg
    )
    val fallback = RemoteScaffoldCommand.unavailableMessage("dev", "/p", "")
    assert(fallback.contains("python3 >= 3.6 is unavailable; remote scaffold not started"), fallback)
  }

  test("含空格与单引号的 workspace/device 逐字成为单个 argv（参数边界）") {
    assumePosixShell()
    val sb = sandbox()
    try
      stub(sb, "python3", 0)
      val workspace = "/remote/project dir/it's here"
      val device = "DESK TOP-V7EUCHT"
      val (code, out) = run(build(workspace = workspace, device = device), sb)
      val log = invocations(sb)
      assertEquals(code, 0, out)
      assert(!out.contains(Marker), out)
      assertEquals(
        log.drop(2),
        List("ARG[-c]", s"ARG[$payloadCode]", s"ARG[$workspace]", s"ARG[$device]"),
        log.mkString("\n")
      )
    finally drop(sb)
  }

  test("候选表固定有序，命令里没有 eval") {
    assertEquals(
      RemoteScaffoldCommand.Candidates,
      List(List("python3"), List("python"), List("py", "-3"))
    )
    val command = build()
    println(s"SCAFFOLD COMMAND: $command")
    assert(!command.contains("eval"), command)
    // py 组 argv 在条件与 payload 两处都逐字相邻（-3 不被拆坏）
    assert(command.contains(",py-3 py -3; then py -3 -c"), command)
    assertEquals(command.split("elif").length, 3, command)
  }
end RemoteScaffoldCommandSpec
