package nebflow.core

import munit.FunSuite
import io.circe.parser.parse

import scala.jdk.CollectionConverters.*

/**
 * 宿主保护第一期（方案稿 4.2/P1-4/P1-5）：守护任务渲染与「手动停不拉起」旗标的
 * 纯逻辑/文件面矩阵。钉死：
 *  - 任务 XML：非提权（显式 LeastPrivilege）、InteractiveToken、LogonTrigger +
 *    Repetition(节拍)、电池闸关断、IgnoreNew、执行限时；
 *  - 脚本参数串：-EngineHome/-Port/-Launcher 钉住；演练阈值只在偏离 v3 缺省时才出现；
 *  - v3 常量同值（120s/3/2每小时/6h/2h/600s/45min —— 语义照抄不另造曲线）；
 *  - 旗标状态流：touch → 存在（巡检跳过）；clear → 不存在（巡检恢复）；幂等；
 *  - guard.enabled 配置读：缺 true，显式 false 生效。
 */
class GuardPlanSpec extends FunSuite:

  test("renderWindowsTaskXml: 非提权 + LogonTrigger + Repetition(120s) 四件齐") {
    val xml = GuardPlan.renderWindowsTaskXml(
      "-NoProfile -File \"C:\\i\\nebflow-watchdog.win.ps1\" -EngineHome \"C:\\h\" -Port 6138 -Launcher \"C:\\i\\stand.cmd\""
    )
    assert(xml.contains("<RunLevel>LeastPrivilege</RunLevel>")) // 显式非提权——自检面照得出
    assert(xml.contains("<LogonType>InteractiveToken</LogonType>"))
    assert(xml.contains("<LogonTrigger>"))
    assert(xml.contains("<Interval>PT120S</Interval>"))
    assert(xml.contains("<DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>"))
    assert(xml.contains("<MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>"))
    assert(xml.contains("<ExecutionTimeLimit>PT10M</ExecutionTimeLimit>"))
    assert(xml.contains("nebflow-watchdog.win.ps1"))
    // XML 转义面：参数串里的引号原样进 Arguments（schtasks /xml 逐字面保存）
    assert(xml.contains("-EngineHome \"C:\\h\""))
  }

  test("scriptArgs: Home/Port/Launcher 钉住；演练阈值偏离时显式落参") {
    val prod = GuardPlan.scriptArgs("C:\\i\\nebflow-watchdog.win.ps1", "C:\\h", 6138, "C:\\i\\stand.cmd")
    assert(prod.contains("-EngineHome \"C:\\h\""))
    assert(prod.contains("-Port 6138"))
    assert(prod.contains("-Launcher \"C:\\i\\stand.cmd\""))
    assert(!prod.contains("-FailThreshold")) // 缺省 = v3 常量，不写冗余参
    val drill = GuardPlan.scriptArgs(
      "C:\\i\\nebflow-watchdog.win.ps1",
      "D:\\iso\\home",
      39152,
      "C:\\i\\stand.cmd",
      failThreshold = 2,
      probeTimeoutSec = 5,
      s1PerHour = 6,
      cooldownSec = 60,
      pauseTtlSec = 120,
      deafLogFreshSecs = 60
    )
    assert(drill.contains("-FailThreshold 2"))
    assert(drill.contains("-ProbeTimeoutSec 5"))
    assert(drill.contains("-S1PerHour 6"))
    assert(drill.contains("-CooldownSec 60"))
    assert(drill.contains("-PauseTtlSec 120"))
    assert(drill.contains("-DeafLogFreshSecs 60"))
  }

  test("v3 常量同值（发现窗≈6min、限速 2/h、冷却 6h、旗标 TTL 2h、日志新鲜窗 600s、锁 45min）") {
    assertEquals(GuardPlan.ScheduleIntervalSec, 120)
    assertEquals(GuardPlan.FailThreshold, 3)
    assertEquals(GuardPlan.S1PerHour, 2)
    assertEquals(GuardPlan.CooldownSec, 21600)
    assertEquals(GuardPlan.PauseTtlSec, 7200)
    assertEquals(GuardPlan.DeafLogFreshSecs, 600)
    assertEquals(GuardPlan.LockStaleSec, 2700)
  }

  // ── 旗标状态流（P1-5 全程断言的文件面半边；「巡检跳过」半边在实机验证）────

  test("pauseFlag 状态流: touch → 存在 → clear → 不存在 → 再 clear 幂等") {
    val home = os.temp.dir()
    val flag = GuardPlan.pauseFlagPath(home)
    assert(!os.exists(flag))
    GuardPlan.touchPauseFlag(home) // stand stop 成功路径 / apply 窗
    assert(os.exists(flag))
    GuardPlan.touchPauseFlag(home) // 重复落旗标幂等（mtime 刷新 = TTL 重置）
    assert(os.exists(flag))
    GuardPlan.clearPauseFlag(home) // stand start 成功路径
    assert(!os.exists(flag))
    GuardPlan.clearPauseFlag(home) // 幂等（旗标不存在 = 成功）
    assert(!os.exists(flag))
  }

  // ── 配置读 ─────────────────────────────────────────────────────────────

  test("guardEnabledFromConfig: 缺 true；显式 false 生效；坏 JSON 容错回落") {
    assertEquals(GuardPlan.guardEnabledFromConfig(None), true)
    assertEquals(GuardPlan.guardEnabledFromConfig(parse("{}").toOption), true)
    assertEquals(GuardPlan.guardEnabledFromConfig(parse("""{"guard":{"enabled":false}}""").toOption), false)
    assertEquals(GuardPlan.guardEnabledFromConfig(parse("""{"guard":{"enabled":true}}""").toOption), true)
    assertEquals(GuardPlan.guardEnabledFromConfig(parse("""{"guard":{"enabled":"yes"}}""").toOption), true)
  }

  test("guardScriptFromClasspath: 资源随包可读（本 spec 与主代码同 classpath）") {
    val res = GuardPlan.guardScriptFromClasspath()
    assert(res.isRight, s"resource missing: ${res.swap.toOption.getOrElse("")}")
    val content = res.getOrElse("")
    assert(content.contains("param("))
    assert(content.contains("-Launcher"))
    assert(content.contains("watchdog-paused"))
    assert(content.contains("DEAD"))
    // UTF-8 BOM 不变量：Windows PowerShell 5.1 对无 BOM 的 .ps1 按系统 ANSI（GBK）
    // 读——中文注释被解成乱码并破坏语法（ParserError「缺少关闭}」，实机踩过：
    // 计划任务每 60s 起一次脚本、静默死 4 分钟无一行日志）。资源头必须带
    // EF BB BF，写盘路径（UTF-8 字符串→字节）才保真传递。
    assert(content.startsWith("\uFEFF"), "guard script resource must start with UTF-8 BOM (EF BB BF)")
    // 参数名钉死：-Home 撞 PowerShell 只读自动变量 $Home（实机踩过：
    // 「无法覆盖变量 Home」），脚本形参必须是 -EngineHome。
    assert(content.contains("$EngineHome"), "param name must be EngineHome, never Home")
    assert(!content.contains("$Home"), "no bare $Home may remain")
  }
