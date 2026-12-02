package nebflow.llm.decision

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.llm.kernel.KernelCallSites
import nebflow.shared.{Message, MessageRole}

class SessionAutoTitleSpec extends FunSuite:

  test("fallbackTitle truncates long message to 16 chars with ellipsis") {
    assertEquals(SessionAutoTitleLeg.fallbackTitle("   "), "新对话")
    assertEquals(SessionAutoTitleLeg.fallbackTitle("帮我查一下明天的天气"), "帮我查一下明天的天气")
    val longMsg = "这是一条非常长的用户第一条消息用来测试截断兜底逻辑是否正常工作"
    val out = SessionAutoTitleLeg.fallbackTitle(longMsg)
    assertEquals(out, longMsg.take(16) + "…")
  }

  test("sanitizeTitle strips quotes and falls back on blank") {
    assertEquals(SessionAutoTitleLeg.sanitizeTitle("  「天气查询」  \n忽略第二行", "兜底"), "天气查询")
    assertEquals(SessionAutoTitleLeg.sanitizeTitle("   \n  ", "兜底"), "兜底")
  }

  test("firstUserMessageText ignores non-user and injected messages") {
    val msgs = List(
      Message(MessageRole.User, Left("injected"), source = Some("mail")),
      Message(MessageRole.Assistant, Left("hello")),
      Message(MessageRole.User, Left("  真实的第一个问题  "))
    )
    assertEquals(SessionAutoTitleLeg.firstUserMessageText(msgs), Some("真实的第一个问题"))
  }

  test("generateTitle silently falls back when registry is unconfigured/null") {
    val title = SessionAutoTitleLeg.generateTitle(null, "帮我写一封请假邮件给王经理并抄送人事部门").unsafeRunSync()
    assertEquals(title, "帮我写一封请假邮件给王经理并抄送…")
  }

  test("KernelCallSites.all includes SessionAutoTitle") {
    assert(KernelCallSites.all.exists(_.id == KernelCallSites.SessionAutoTitle.id))
  }
