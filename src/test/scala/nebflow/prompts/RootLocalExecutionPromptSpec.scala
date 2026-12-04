package nebflow.prompts

import munit.FunSuite
import nebflow.core.device.FleetConfig

/**
 * 根会话零项目本机直做与诚实汇报护栏（#4008 C / D / B 提示词面）：
 *   1. NebulaPromptTemplate 不得再含无条件的 `"You do not execute project work yourself"`；
 *   2. 必须明确允许无项目本机一次性操作直做（显式 `device="local"`），禁止以「没有可用的项目执行环境」拒做；
 *   3. 必须包含 `ENGINE_VERIFICATION_WARNING` 禁转述「已处理」与 `[executed on device=` 禁含糊「无法核实」约束；
 *   4. FleetConfig.explicitDeviceRefusal 在无对端时首句即引导 `device="local"`。
 */
class RootLocalExecutionPromptSpec extends FunSuite:

  test("NebulaPromptTemplate allows simple one-off local execution and removes unconditional self-ban") {
    val tpl = PromptCatalog.Roles.NebulaPromptTemplate
    assert(!tpl.contains("You do not execute project work yourself"), "unconditional self-ban must be removed")
    assert(tpl.contains("device=\"local\""), "must name device=\"local\" for direct local execution")
    assert(
      tpl.contains("no available project execution environment"),
      "must explicitly forbid the 'no available project execution environment' excuse"
    )
  }

  test("NebulaPromptTemplate enforces ENGINE_VERIFICATION_WARNING and device error reporting") {
    val tpl = PromptCatalog.Roles.NebulaPromptTemplate
    assert(tpl.contains("ENGINE_VERIFICATION_WARNING"), "must enforce ENGINE_VERIFICATION_WARNING relay guard")
    assert(tpl.contains("executed on device="), "must require citing device/platform from tool errors")
  }

  test("FleetConfig.explicitDeviceRefusal leads with device=\"local\" when no peers are present") {
    val msg = FleetConfig.explicitDeviceRefusal("Bash", "DESKTOP-HOST", Nil, None)
    assert(msg.contains("device=\"local\""), msg)
    assert(msg.indexOf("device=\"local\"") < msg.indexOf("Available devices:"), msg)
  }

end RootLocalExecutionPromptSpec
