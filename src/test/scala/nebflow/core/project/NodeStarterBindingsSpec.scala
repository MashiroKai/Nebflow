package nebflow.core.project

import nebflow.agent.PromptSections
import nebflow.agent.PromptSections.PromptContext  // scalafix:ok
import nebflow.shared.project.DeviceSelfMark

/**
 * #4017 Slice 3 / 继承规则「异构重算」：项目链节点的绑定必须按节点自己的
 * 目标设备与项目根推导——同设备同项目继承父上下文，跨设备则重算，
 * 绝不把宿主路径或宿主平台带进设备会话（方案卡 §4.2 验收 3）。
 */
class NodeStarterBindingsSpec extends munit.FunSuite:

  test("local project node derives a self binding rooted at the node project root"):
    val root = os.temp.dir(prefix = "nodelocal").toString
    val binding = NodeStarterBindings
      .derive("stand", sessionDevice = None, sessionDeviceWorkspace = None, workspace = root, projectRoot = root)
      .getOrElse(fail("local node must derive a binding"))
    assert(binding.isLocal, binding.toString)
    assert(DeviceSelfMark.isSelfLiteral(binding.deviceId), binding.deviceId)
    assertEquals(binding.projectRoot, root)

  test("device project node recomputes the binding on its own device root (never the host path)"):
    val hostRoot = os.temp.dir(prefix = "hostws").toString
    val binding = NodeStarterBindings
      .derive(
        "ios-app",
        sessionDevice = Some("mac-1"),
        sessionDeviceWorkspace = Some("/Users/kai/ios-app"),
        workspace = hostRoot,
        projectRoot = hostRoot
      )
      .getOrElse(fail("device node must derive a binding"))
    assert(!binding.isLocal, binding.toString)
    assertEquals(binding.deviceId, "mac-1")
    assertEquals(binding.projectRoot, "/Users/kai/ios-app")

  test("derived device binding renders an unmeasured # Environment instead of host facts"):
    val hostRoot = os.temp.dir(prefix = "hostws").toString
    val binding = NodeStarterBindings
      .derive("ios-app", Some("mac-1"), Some("/Users/kai/ios-app"), hostRoot, hostRoot)
      .getOrElse(fail("device node must derive a binding"))
    val env = PromptSections.renderTargetEnvironment(PromptContext(projectBinding = Some(binding)))
    assert(env.contains("- Device: mac-1"), env)
    assert(env.contains(PromptSections.UnmeasuredEnvField), env)
    assert(!env.contains(hostRoot), s"host workspace must not leak into the device node env: $env")

  test("unusable local project root degrades to no binding (node still starts)"):
    val missing = (os.temp.dir(prefix = "gone") / "does-not-exist").toString
    val binding = NodeStarterBindings
      .derive("stand", sessionDevice = None, sessionDeviceWorkspace = None, workspace = missing, projectRoot = missing)
    assertEquals(binding, None)

  test("binding root check accepts target-OS absolute syntax on any host"):
    assertEquals(nebflow.shared.project.ProjectBinding.pathProblem("/Users/kai/ios-app"), None)
    assertEquals(nebflow.shared.project.ProjectBinding.pathProblem("D:\\stand\\stand"), None)
    assertEquals(nebflow.shared.project.ProjectBinding.pathProblem("D:/stand/stand"), None)
    assert(nebflow.shared.project.ProjectBinding.pathProblem("stand/stand").isDefined)
    assert(nebflow.shared.project.ProjectBinding.pathProblem("").isDefined)
