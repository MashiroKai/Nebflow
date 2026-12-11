package nebflow.agent

import munit.FunSuite

/**
 * Behaviour-level spec for [[ChildReport]]'s single event construction point
 * (report 块可见性批，作者令 2026-11-20).
 *
 * 判据 = 用户面看得到的路由事实，不是内部形状：
 *   ① 中间进度产出**一件非终态**事件，正文只含块内拼接（块外叙述不投）；
 *   ② 终态消息（`continues=false`）**结构上不产出**进度事件——最终正文只走既有
 *      result channel，一条消息绝不两路都投；
 *   ③ 无块 / 未闭合 / 空块 ⇒ 无事件（进度通道只承载用户可见正文）；
 *   ④ 身份来自持久账本，不由轮次决定（见 [[ChildReportWriteAheadSpec]]）。
 */
class ChildReportSpec extends FunSuite:

  test("intermediate report produces exactly one nonterminal event") {
    val body = ChildReport.body("detail <report>progress</report>", continues = true)
    assertEquals(body, Some("progress"))
    val event = ChildReport.event("child-report:session:1", body.get, "child")
    assertEquals(event.payload, "progress")
    assertEquals(event.source, "child-report")
    assertEquals(event.eventType, "progress")
    assertEquals(event.correlationId, Some("child-report:session:1"))
    assertEquals(event.metadata("agentName").flatMap(_.asString), Some("child"))
    assert(!TurnBoundaryDrains.isSubagentResult(event))
  }

  test("multiple blocks join in order and outside text never ships") {
    val body = ChildReport.body("前置叙述\n<report>A</report>\n中间叙述\n<report> B </report>\n尾述", continues = true)
    assertEquals(body, Some("A\n\nB"))
  }

  test("final message is structurally excluded from the progress channel") {
    assertEquals(ChildReport.body("<report>final</report>", continues = false), None)
  }

  test("text without a report block ships its FULL text (background output is plain text, 2026-12-11)"):
    // 等级泄露修复批（作者裁定③「delegate 过程全部显示」）：后台三处注入回收后后台
    // 产出纯文本——过程腿必须全文显示，不得因为「没有 report 块」整段消失。
    assertEquals(ChildReport.body("process only", continues = true), Some("process only"))
    assertEquals(
      ChildReport.body("# 计划\n1. 读代码\n2. 改一行", continues = true),
      Some("# 计划\n1. 读代码\n2. 改一行"),
      "the whole intermediate message is the progress body"
    )
    // 未闭合（下个 delta 才配平）：摘掉标记后的全文，既不让整段消失，也不送裸标记。
    assertEquals(
      ChildReport.body("streaming <report>half closed", continues = true),
      Some("streaming half closed")
    )
    // 空块（块完整、确实无正文）：仍不投——作者裁定「空块允许」。
    assertEquals(ChildReport.body("<report>   </report>", continues = true), None)
    // 空白文本：无正文可投。
    assertEquals(ChildReport.body("   \n  ", continues = true), None)

  test("a balanced block still wins over the surrounding narration (self-wrapped background keeps block semantics)"):
    assertEquals(ChildReport.body("过程叙述 <report>结论</report> 尾述", continues = true), Some("结论"))
end ChildReportSpec
