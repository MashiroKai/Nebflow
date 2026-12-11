package nebflow.prompts

import munit.FunSuite

/**
 * `@<name>` 设备提及与路由规则护栏（feat/at-mention-device）：
 *   1. NebulaPromptTemplate 的 `#-mentions & @-mentions` 必须涵盖 NebLink Device；
 *   2. 区分：给设备发消息/文件走 `SendMessage(to=..."device:<name>"...)`，在目标设备执行命令/读写文件走 `device="<name>"`；
 *   3. 含空格设备名按最长匹配完整解析，且排除邮箱 `@` 误判。
 */
class AtMentionDevicePromptSpec extends FunSuite:

  test("NebulaPromptTemplate @-mentions includes NebLink Device routing") {
    val tpl = PromptCatalog.Roles.NebulaPromptTemplate
    assert(tpl.contains("NebLink Device"), "must include NebLink Device in @-mentions")
    assert(tpl.contains("\"device:<name>\""), "must include device:<name> for SendMessage")
    assert(tpl.contains("device=\"<name>\""), "must include device=\"<name>\" for device-targeted tools")
    assert(tpl.contains("NebLink device names"), "must include device names in longest-match rule")
    assert(tpl.contains("email address"), "must exclude email @ from @-mentions")
  }

end AtMentionDevicePromptSpec
