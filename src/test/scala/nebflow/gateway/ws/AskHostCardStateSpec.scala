package nebflow.gateway.ws

import munit.FunSuite
import nebflow.core.tools.AskHostLedger
import nebflow.gateway.WebSocketRoutes

/**
 * BU 按需围观入口批 · 支4（2026-12-02）：接管请求 Pop 卡状态词单点
 * （[[WebSocketRoutes.askhostCardState]]）——账本读数 → 卡面状态词的纯映射。
 * 设计稿 §五：卡面只区分「等待中/已超时」两态；timedOut 翻面，其余词前端保持
 * 等待中（不发明第三态词）。本 spec 钉住：账本五态 + 缺席的逐一映射与穷尽性。
 */
class AskHostCardStateSpec extends FunSuite:

  private val pending = Some(
    AskHostLedger.RequestState(
      pending = AskHostLedger.Pending("req-1", "worker-1", "root-1", "BU-agent", ""),
      question = "[BU-TAKEOVER]\nsession: bu-1\nurl: https://example.invalid\nreason: 登录墙",
      terminal = None,
      lateReplies = Nil
    )
  )

  private def withTerminal(t: AskHostLedger.Terminal) = pending.map(_.copy(terminal = Some(t)))

  test("missing: 无此请求（空账本读数）") {
    assertEquals(WebSocketRoutes.askhostCardState(None), "missing")
  }

  test("pending: 在途未终态 → 卡面保持等待中") {
    assertEquals(WebSocketRoutes.askhostCardState(pending), "pending")
  }

  test("timedOut: 等待窗耗尽 → 卡面翻超时文案的唯一触发态") {
    assertEquals(
      WebSocketRoutes.askhostCardState(
        withTerminal(AskHostLedger.Terminal.TimedOut("TIMEOUT/NO-DECISION", "wait window elapsed"))
      ),
      "timedOut"
    )
  }

  test("其余终态逐一映射（answered/unavailable/delivered），前端不据此翻面") {
    assertEquals(
      WebSocketRoutes.askhostCardState(withTerminal(AskHostLedger.Terminal.Answered("决策"))),
      "answered"
    )
    assertEquals(
      WebSocketRoutes.askhostCardState(withTerminal(AskHostLedger.Terminal.Unavailable("worker cancelled"))),
      "unavailable"
    )
    assertEquals(
      WebSocketRoutes.askhostCardState(withTerminal(AskHostLedger.Terminal.Delivered(Some("决策")))),
      "delivered"
    )
    assertEquals(
      WebSocketRoutes.askhostCardState(withTerminal(AskHostLedger.Terminal.Delivered(None))),
      "delivered"
    )
  }

end AskHostCardStateSpec
