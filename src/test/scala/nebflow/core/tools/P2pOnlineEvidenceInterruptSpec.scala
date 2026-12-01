package nebflow.core.tools

import cats.effect.IO
import munit.CatsEffectSuite

import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * 在线证据打断的钉子（第 2 阶段条目 1，作者裁定 2026-12-01）。
 *
 * 病灶：负缓存窗口 60s→120s→…→900s 指数顶满后，即使对端**已经回来了**（presence
 * pong 在来、relay 命令在通、名册已翻转在线），工具腿仍要等满整个窗口才肯再付一次
 * 付费探测——「设备通道一掉十几分钟」的主要形态（掉线时间线报告 §负缓存族）。
 *
 * 判据：任何来自该对端的新鲜在线证据 ⇒ **立即清负缓存** ＋（仅当确有清账）触发一次
 * 付费探测；**门控不放宽**（离线判死的原阈值/窗口公式一字不动）。
 *
 * 🔴 负控（作者令逐字「拔掉打断腿，『证据到达后仍 dialed=0』必红」）：
 * `打断腿存在…` 那条就是那只红鸟——删掉 [[P2pReachability.interruptWithOnlineEvidence]]
 * 或任一接线点（relay 成功回包 / presence 入站帧 / 名册在线翻转）而不清账，
 * 该用例的 `shouldSkip 翻 false` 断言即红。
 */
class P2pOnlineEvidenceInterruptSpec extends CatsEffectSuite:

  private def newDeviceId: String = s"dev-${UUID.randomUUID()}"

  // ===== 账本语义 =====

  test("打断腿存在：负证据＋在线证据 ⇒ 立即清账，shouldSkip 翻 false（拔腿必红）") {
    val l = new P2pReachability
    val dev = newDeviceId
    assertEquals(l.noteFailure(dev, "key", nowMs = 1_000L), 1)
    assert(l.shouldSkip(dev, "key", 1_100L), "预置：窗口内确实在旁路（dialed=0 形态在场）")
    assert(l.interruptWithOnlineEvidence(dev), "确有负证据被清 ⇒ 返回 true（调用方据此触发付费探测）")
    assert(!l.shouldSkip(dev, "key", 1_200L), "在线证据到达 ⇒ 下一拍必须重新付费探测（dialed>0）")
    assertEquals(l.negativeRemainingMs(dev, "key", 1_200L), None, "清账后不留残余窗口")
  }

  test("门控不放宽：无在线证据时窗口照常旁路（60s 基窗与指数曲线原值不动）") {
    val l = new P2pReachability
    val dev = newDeviceId
    l.noteFailure(dev, "key", nowMs = 1_000L)
    assert(l.shouldSkip(dev, "key", 1_500L), "没有打断腿调用 ⇒ 窗口语义不变")
    assert(l.shouldSkip(dev, "key", 1_000L + 59_999L), "59_999ms 仍在窗内（60s 基窗原值）")
    assert(!l.shouldSkip(dev, "key", 1_000L + 60_001L), "60s 到期照常半开——打断腿不改变到期语义")
  }

  test("无负证据时的证据到达 ⇒ 返回 false，零清账零计数（常态零开销）") {
    val l = new P2pReachability
    val dev = newDeviceId
    assert(!l.interruptWithOnlineEvidence(dev), "没有可清的负证据 ⇒ 不是一次打断")
    assertEquals(l.interruptCount, 0L)
  }

  test("打断计数只数「确有清账」；清账对连续失败计数无残留") {
    val l = new P2pReachability
    val dev = newDeviceId
    assert(!l.interruptWithOnlineEvidence(dev), "空账本不计")
    l.noteFailure(dev, "k", 1_000L)
    l.noteFailure(dev, "k", 2_000L) // consecutive=2（同键续窗）
    assert(l.interruptWithOnlineEvidence(dev))
    assertEquals(l.interruptCount, 1L)
    assert(!l.shouldSkip(dev, "k", 2_100L), "连续失败 2 次的 120s 窗口被当场清掉")
  }

  // ===== 组合面：探测臂只在「确有清账」时触发（接线点共用此组合面） =====

  test("组合面：清账才触发探测臂；不清不触发（handler 注入记录桩）") {
    val dev = newDeviceId
    val fired = new AtomicInteger(0)
    P2pReachability.registerInterruptHandler(_ => IO(fired.incrementAndGet()).void)
    (for
      _ <- P2pReachability.onlineEvidenceInterrupt(dev) // 无负证据 ⇒ 组合面零触发
      _ <- IO(assertEquals(fired.get(), 0, "无清账 ⇒ 探测臂不触发（常态零开销）"))
      _ <- IO(P2pReachability.current.noteFailure(dev, "k", nowMs = System.currentTimeMillis()))
      _ <- P2pReachability.onlineEvidenceInterrupt(dev) // 有负证据 ⇒ 触发一次
      _ <- IO(assertEquals(fired.get(), 1, "确有清账 ⇒ 探测臂触发一次"))
    yield ()).guarantee(IO(P2pReachability.registerInterruptHandler(_ => IO.unit)))
  }

  test("缺省 handler 为 no-op：未装配（如测试/非网关装配）时打断只清账本，不外抛") {
    val dev = newDeviceId
    // 走全局 current（缺省 handler = _ => IO.unit）：确有清账也不得抛错
    P2pReachability.current.noteFailure(dev, "k", nowMs = System.currentTimeMillis())
    P2pReachability.onlineEvidenceInterrupt(dev).map { _ =>
      assert(!P2pReachability.current.shouldSkip(dev, "k", System.currentTimeMillis()), "账本已清")
    }
  }

end P2pOnlineEvidenceInterruptSpec
