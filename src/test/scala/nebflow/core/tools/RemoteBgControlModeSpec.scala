package nebflow.core.tools

import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.FunSuite
import nebflow.shared.PathUtil

import scala.concurrent.duration.*

/**
 * 缺陷 **#3296** 回归（作者令：安排修复 #3296 审查发现的远端 Bash 后台取消错误）。
 *
 * 事故形态（修复前，逐字可复现）：模型发起一次**完全合法**的后台取消
 *
 * {{{
 * Bash(background_job_id: "<id>", cancel_background_job: true, device: "<peer>")
 * }}}
 *
 * 旧远端腿把它当命令调用对待，[[RemoteExecutor]] 侧无条件经 ensureRemoteTimeout 往对端
 * 参数里塞了一个执行 `timeout`；对端 `BashTool` 的模式互斥判据因此看到
 * `background_job_id` + `cancel_background_job` + `timeout` 三者同场 ⇒ 判非法，一次
 * 合法取消被拒（且文案不指名冲突字段，根因只能靠猜）。
 *
 * 覆盖面（**全部隔离**：零网络、零真实任务、零生产影响）：
 *   1. 合法取消经对端面构造后**不带 timeout**，接收端判它合法（正控）；
 *   2. 旧注入形态被判非法且**点名冲突字段**（负控——证明修复针对的正是这条路径）；
 *   3. wait 的显式等待预算原样过线、缺省时不注入 1h；命令腿/后台腿仍带执行 timeout
 *      （不退化）；控制腿传输上限有界；
 *   4. 归属裁决四态：宿主行在册 / 显式点名对端 / 无可靠归属（显式报错，零投递）/
 *      设备不匹配（归属压过模型说法）；接收端非法组合校验一处未松；
 *   5. 设备 schema 两态：开关关 = 原 schema 逐字不动；开 = `required` 含 `device`
 *      且既有必填项逐项保留。
 */
class RemoteBgControlModeSpec extends FunSuite:

  // ── 接收端判据读数（与 BashTool.call 的解析同形：直接喂**下发到对端的参数**）──
  private def conflictFieldsOf(p: JsonObject): List[String] =
    BashTool.modeConflictFields(
      command = p("command").flatMap(_.asString).getOrElse(""),
      bgJobId = p("background_job_id").flatMap(_.asString),
      cancelBg = p("cancel_background_job").flatMap(_.asBoolean).getOrElse(false),
      background = p("run_in_background").flatMap(_.asBoolean).getOrElse(false),
      persistent = p("persistent").flatMap(_.asBoolean).getOrElse(false),
      explicitTimeout = p("timeout").flatMap(_.asNumber).flatMap(_.toLong).isDefined
    )

  /** agent 面真实形态：`device` 在投递前已被摘除，其余原样。 */
  private val legalCancelCall: JsonObject =
    JsonObject("background_job_id" -> "a1b2c3d4".asJson, "cancel_background_job" -> true.asJson)

  // ══════════ 1. 控制面判读 ══════════

  test("#3296 控制面判读：background_job_id 在场 = 控制调用（cancel / wait），命令调用 = None"):
    assertEquals(RemoteExecutor.bgControlFace(legalCancelCall), Some(RemoteExecutor.BgControlFace.Cancel))
    assertEquals(
      RemoteExecutor.bgControlFace(JsonObject("background_job_id" -> "x1".asJson)),
      Some(RemoteExecutor.BgControlFace.Wait)
    )
    assertEquals(
      RemoteExecutor.bgControlFace(JsonObject("background_job_id" -> "   ".asJson)),
      None,
      "空白 id 不是控制调用（与 BashTool 的 trim 判读同轴）"
    )
    assertEquals(RemoteExecutor.bgControlFace(JsonObject("command" -> "ls".asJson)), None)

  // ══════════ 2. 复现 + 负控（合法取消不再被注入 timeout）══════════

  test("#3296 复现：合法取消经对端面构造后不带 timeout / 不挂 bgJobId，接收端判合法（正控）"):
    val sent = RemoteExecutor.peerParamsFor(legalCancelCall, "hostjob1", RemoteExecutor.BgTimeout)
    assert(!sent.contains("timeout"), s"控制调用不得携带执行 timeout（#3296 根因）：$sent")
    assert(!sent.contains("bgJobId"), s"控制调用不在对端起进程，不该挂 execKey：$sent")
    assertEquals(sent("background_job_id").flatMap(_.asString), Some("a1b2c3d4"))
    assertEquals(sent("cancel_background_job").flatMap(_.asBoolean), Some(true))
    assertEquals(conflictFieldsOf(sent), Nil, "接收端对合法取消必须判合法（修复前这条会红）")

  test("#3296 负控：旧注入形态（控制参数 + 执行 timeout）被接收端判非法，且点名三个冲突字段"):
    val legacy = legalCancelCall.add("timeout", RemoteExecutor.BgTimeout.toMillis.asJson)
    val fields = conflictFieldsOf(legacy)
    assertEquals(fields, List("background_job_id", "cancel_background_job", "timeout"))
    val msg = BashTool.modeConflictMessage(fields)
    assert(
      msg.startsWith("Bash modes are exclusive: command (optional timeout), background_job_id"),
      s"首句与改前逐字相同（既有断言不破）：$msg"
    )
    assert(
      msg.contains("Conflicting fields: background_job_id + cancel_background_job + timeout"),
      s"报错必须指名冲突字段，不再只说『互斥』：$msg"
    )

  // ══════════ 3. wait / 命令腿不退化 ══════════

  test("#3296 wait 面：显式等待预算原样过线（不被 1h 网络兜底顶掉、不被本侧预算钳掉）"):
    val wait = JsonObject("background_job_id" -> "w1".asJson, "timeout" -> 600000.asJson)
    val sent = RemoteExecutor.peerParamsFor(wait, "hostjob2", RemoteExecutor.BgTimeout)
    assertEquals(sent("timeout").flatMap(_.asNumber).flatMap(_.toLong), Some(600000L), s"显式等待预算被改写：$sent")
    assertEquals(conflictFieldsOf(sent), Nil, "wait + timeout 是合法组合（不得被当成 cancel）")

  test("#3296 wait 面：缺省不给对端塞任何 timeout（对端按它自己的等待缺省档作答）"):
    val wait = JsonObject("background_job_id" -> "w2".asJson)
    val sent = RemoteExecutor.peerParamsFor(wait, "hostjob3", RemoteExecutor.BgTimeout)
    assert(!sent.contains("timeout"), s"缺省等待预算不注水成 1h 网络兜底：$sent")
    assertEquals(conflictFieldsOf(sent), Nil)

  test("#3296 命令腿不退化：仍注入执行 timeout、仍挂 bgJobId、仍摘本侧生命周期旗标"):
    val cmd = JsonObject(
      "command" -> "sleep 5".asJson,
      "run_in_background" -> true.asJson,
      "persistent" -> true.asJson
    )
    val sent = RemoteExecutor.peerParamsFor(cmd, "jobcmd1", RemoteExecutor.bgHttpWaitTimeout(persistent = false))
    assertEquals(
      sent("timeout").flatMap(_.asNumber).flatMap(_.toLong),
      Some(RemoteExecutor.BgTimeout.toMillis),
      s"命令腿必须保留执行 timeout（否则对端 30s 缺省档先杀）：$sent"
    )
    assertEquals(sent("bgJobId").flatMap(_.asString), Some("jobcmd1"))
    assert(!sent.contains("run_in_background"), s"本侧生命周期旗标不过线：$sent")
    assert(!sent.contains("persistent"), s"本侧生命周期旗标不过线：$sent")

  test("#3296 命令腿：调用方已给 timeout 时原样保留（不被覆盖）"):
    val cmd = JsonObject("command" -> "make".asJson, "timeout" -> 5000.asJson)
    val sent = RemoteExecutor.peerParamsFor(cmd, "jobcmd2", RemoteExecutor.BgTimeout)
    assertEquals(sent("timeout").flatMap(_.asNumber).flatMap(_.toLong), Some(5000L))

  test("#3296 控制腿传输上限有界：显式预算原值 + 余量，封顶 1h 网络兜底 + 余量"):
    val slack = RemoteExecutor.ControlCallSlackMs
    assertEquals(RemoteExecutor.controlCallNetworkCap(None, 300000L), (300000L + slack).millis)
    assertEquals(
      RemoteExecutor.controlCallNetworkCap(Some(600000L), 300000L),
      (600000L + slack).millis,
      "显式等待预算不并入命令腿的 min(显式, 本侧前台预算) 钳法"
    )
    assertEquals(
      RemoteExecutor.controlCallNetworkCap(Some(99999999L), 300000L),
      (RemoteExecutor.BgTimeout.toMillis + slack).millis,
      "不注入执行 timeout ≠ 允许无界等待"
    )

  // ══════════ 4. 归属裁决（不放松任务所有权 / 不盲发远端取消）══════════

  test("#3296 归属裁决：宿主行在册 ⇒ 本机权威；设备不匹配时归属压过模型说法"):
    assertEquals(
      RemoteExecutor.routeBgControl("j1", hostKnown = true, explicitPeer = None),
      RemoteExecutor.BgControlRoute.HostLocal
    )
    assertEquals(
      RemoteExecutor.routeBgControl("j1", hostKnown = true, explicitPeer = Some("Mac")),
      RemoteExecutor.BgControlRoute.HostLocal,
      "在册行的设备是归属事实：模型点名别的设备不得改写它（取消由行里的设备转发）"
    )

  test("#3296 归属裁决：宿主无行 + 显式点名对端 ⇒ 投该对端（对端先行收编的 job）"):
    assertEquals(
      RemoteExecutor.routeBgControl("j2", hostKnown = false, explicitPeer = Some("Mac")),
      RemoteExecutor.BgControlRoute.Peer("Mac")
    )

  test("#3296 归属裁决：宿主无行 + 无显式对端（缺省 / 空白）⇒ 明确拒绝，绝不瞎猜"):
    assertEquals(
      RemoteExecutor.routeBgControl("j3", hostKnown = false, explicitPeer = None),
      RemoteExecutor.BgControlRoute.Refuse("j3")
    )
    assertEquals(
      RemoteExecutor.routeBgControl("j3", hostKnown = false, explicitPeer = Some("   ")),
      RemoteExecutor.BgControlRoute.Refuse("j3")
    )

  test("#3296 拒绝文案：点名 job id、声明零投递、给出两条出路"):
    val msg = RemoteExecutor.unattributedBgControlError("deadbeef")
    assert(msg.contains("\"deadbeef\""), msg)
    assert(msg.contains("NOT dispatched"), s"必须明说零投递（不假装已处理）：$msg")
    assert(msg.contains("device: \"<device-name>\""), s"出路一：显式点名设备：$msg")
    assert(msg.contains("drop background_job_id"), s"出路二：丢掉 background_job_id：$msg")

  test("#3296 接收端非法组合校验一处未松（不为兼容转发错误而放松）"):
    // ① command 与 job-id 模式同场
    assertEquals(
      conflictFieldsOf(JsonObject("command" -> "ls".asJson, "background_job_id" -> "x".asJson)),
      List("command", "background_job_id")
    )
    // ② job-id 模式 + run_in_background —— 控制腿**原样转发**，所以接收端看得见它
    val bgPlusJob = JsonObject("background_job_id" -> "x".asJson, "run_in_background" -> true.asJson)
    val forwarded = RemoteExecutor.peerParamsFor(bgPlusJob, "j", RemoteExecutor.BgTimeout)
    assert(forwarded.contains("run_in_background"), s"控制腿不得替接收端摘掉它：$forwarded")
    assertEquals(conflictFieldsOf(forwarded), List("background_job_id", "run_in_background"))
    // ③ job-id 模式 + persistent
    assertEquals(
      conflictFieldsOf(JsonObject("background_job_id" -> "x".asJson, "persistent" -> true.asJson)),
      List("background_job_id", "persistent")
    )
    // ④ 取消不点名 job（同时也没有 command ⇒ 两条都点名）
    assertEquals(
      conflictFieldsOf(JsonObject("cancel_background_job" -> true.asJson)),
      List("cancel_background_job", "command")
    )
    // ⑤ persistent 无 run_in_background
    assertEquals(
      conflictFieldsOf(JsonObject("persistent" -> true.asJson)),
      List("persistent", "command")
    )
    // ⑥ 空调用
    assertEquals(conflictFieldsOf(JsonObject.empty), List("command"))

  // ══════════ 5. 设备 schema 两态（开关关闭时原 schema 不动）══════════

  private val tempRoot: os.Path = os.pwd / "target" / "test-remote-bgcontrol-mode"
  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot)

  private def writeConfig(json: String): Unit =
    os.write.over(tempRoot / nebflow.shared.Branding.configFileName, json, createFolders = true)

  test("#3296 schema 两态：开关关 = required 逐字不动；开 = required 含 device 且既有必填项保留"):
    // 关（越过 2s memo 窗，取确定的关态）
    writeConfig("""{"fleet":{"enforceExplicitDevice":false}}""")
    java.util.concurrent.locks.LockSupport.parkNanos(2_100_000_000L)
    val off = RemoteExecutor.augmentSchema("Bash", BashTool.inputSchema)
    assertEquals(
      off("required").flatMap(_.asArray).map(_.flatMap(_.asString)),
      Some(Vector.empty[String]),
      s"开关关：required 不得被改写（原为空数组即空数组）：$off"
    )
    assert(
      off("properties").flatMap(_.asObject).exists(_.contains("device")),
      "开关关：device 仍在 properties（既有可选语义不变）"
    )
    // 非 remoteable 工具恒不动
    assertEquals(RemoteExecutor.augmentSchema("Mail", BashTool.inputSchema), BashTool.inputSchema)

    // 开
    writeConfig("""{"fleet":{"enforceExplicitDevice":true}}""")
    java.util.concurrent.locks.LockSupport.parkNanos(2_100_000_000L)
    val on = RemoteExecutor.augmentSchema("Bash", BashTool.inputSchema)
    assertEquals(
      on("required").flatMap(_.asArray).map(_.flatMap(_.asString)),
      Some(Vector("device")),
      s"开关开：device 必须进 required（模型在协议层就看到必填）：$on"
    )
    // 既有必填项逐项保留、顺序不变、不重复
    val withExisting = Json
      .obj(
        "type" -> "object".asJson,
        "properties" -> Json.obj("command" -> Json.obj("type" -> "string".asJson)),
        "required" -> Json.arr("command".asJson, "cwd".asJson)
      )
      .asObject
      .get
    assertEquals(
      RemoteExecutor.requireDevice(withExisting)("required").flatMap(_.asArray).map(_.flatMap(_.asString)),
      Some(Vector("command", "cwd", "device"))
    )
    assertEquals(
      RemoteExecutor
        .requireDevice(RemoteExecutor.requireDevice(withExisting))("required")
        .flatMap(_.asArray)
        .map(_.flatMap(_.asString)),
      Some(Vector("command", "cwd", "device")),
      "幂等：重复合并不产生重复项"
    )

    // 恢复缺省（不留全局态污染其他 suite）
    writeConfig("""{}""")
    java.util.concurrent.locks.LockSupport.parkNanos(2_100_000_000L)

end RemoteBgControlModeSpec
