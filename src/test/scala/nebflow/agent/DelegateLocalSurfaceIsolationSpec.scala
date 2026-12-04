package nebflow.agent

import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.tools.DelegateTool.WorkspaceResolution
import nebflow.core.tools.{DelegateTool, RemoteExecutor, ToolContext, ToolError}
import nebflow.shared.PathUtil

import java.nio.file.Files

/**
 * 回归与隔离测试（#4008 / #1889 / A2 / B）：
 *   1. #1889：无项目（general）派发必须保持本机面（sessionDevice=None, binding=None），
 *      不因全局存在远端 peer 而丢失 local 面；
 *   2. A2：Windows 盘符参数投往 macos/linux 设备时，引擎预检返回 `DEVICE_PATH_MISMATCH`，
 *      不向对端发包；投往 windows 设备或正常 POSIX/URL 路径时不误拦；
 *   3. B：Read/Edit/Write/Bash 等工具报错必须附带执行设备与 platform 标记。
 */
class DelegateLocalSurfaceIsolationSpec extends CatsEffectSuite:

  private var savedRoot: os.Path = null
  private var tmp: os.Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-local-iso"))
    PathUtil.setDataRoot(tmp)

  override def afterEach(context: munit.AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(tmp)

  test("#1889: no-project delegate resolves to local general workspace with sessionDevice=None and binding=None") {
    val ctx = ToolContext(projectRoot = "", defaultDevice = Some("KAI"))
    val res = DelegateTool.resolveWorkspace(None, ctx).unsafeRunSync()
    res match
      case Right(WorkspaceResolution.Local(_, project, sessionDevice, sessionDeviceWorkspace, binding)) =>
        assertEquals(project, None)
        assertEquals(sessionDevice, None)
        assertEquals(sessionDeviceWorkspace, None)
        assertEquals(binding, None)
      case other => fail(s"expected Local general resolution, got: $other")
  }

  test("A2: Windows drive path targeted at macos/linux device returns DEVICE_PATH_MISMATCH") {
    val readParams = JsonObject("file_path" -> "D:\\test\\a.txt".asJson)
    val errMac = RemoteExecutor.checkDevicePathMismatch("Read", readParams, "KAI", "macos")
    assert(errMac.isDefined, "expected mismatch for Read D:\\ on macos")
    assert(errMac.get.contains("DEVICE_PATH_MISMATCH"))
    assert(errMac.get.contains("KAI"))
    assert(errMac.get.contains("macos"))

    val bashCmdParams = JsonObject("command" -> "rm -f D:\\test\\a.txt".asJson)
    val errLinux = RemoteExecutor.checkDevicePathMismatch("Bash", bashCmdParams, "BuildBox", "linux")
    assert(errLinux.isDefined, "expected mismatch for Bash command D:\\ on linux")
    assert(errLinux.get.contains("DEVICE_PATH_MISMATCH"))

    val globParams = JsonObject("path" -> "C:/Users/admin/repo".asJson)
    val errDarwin = RemoteExecutor.checkDevicePathMismatch("Glob", globParams, "MacMini", "darwin")
    assert(errDarwin.isDefined, "expected mismatch for Glob C:/ on darwin")
    assert(errDarwin.get.contains("DEVICE_PATH_MISMATCH"))
  }

  test("A2: Windows target or non-drive POSIX/URL paths do not trigger DEVICE_PATH_MISMATCH") {
    val winParams = JsonObject("file_path" -> "D:\\test\\a.txt".asJson)
    assertEquals(RemoteExecutor.checkDevicePathMismatch("Read", winParams, "WinPeer", "windows"), None)
    assertEquals(RemoteExecutor.checkDevicePathMismatch("Read", winParams, "UnknownPeer", ""), None)

    val posixParams = JsonObject("file_path" -> "/Users/kai/repo/a.txt".asJson)
    assertEquals(RemoteExecutor.checkDevicePathMismatch("Read", posixParams, "KAI", "macos"), None)

    val urlBash = JsonObject("command" -> "curl -s https://example.com/api".asJson)
    assertEquals(RemoteExecutor.checkDevicePathMismatch("Bash", urlBash, "KAI", "macos"), None)
  }

  test("B: annotateDeviceError appends executing device and platform idempotently") {
    val err = ToolError("File does not exist: D:\\test\\a.txt")
    val annotated = RemoteExecutor.annotateDeviceError(err, "KAI", "macos")
    assert(annotated.message.startsWith("File does not exist: D:\\test\\a.txt"))
    assert(annotated.message.contains("[executed on device=KAI, platform=macos]"))
    // Idempotent
    val twice = RemoteExecutor.annotateDeviceError(annotated, "KAI", "macos")
    assertEquals(twice.message, annotated.message)
  }

end DelegateLocalSurfaceIsolationSpec
