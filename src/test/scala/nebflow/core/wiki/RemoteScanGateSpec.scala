package nebflow.core.wiki

import munit.FunSuite

/**
 * 离线设备 wiki 扫描退避的钉子（第 2 阶段条目 4，作者裁定 2026-12-01）。
 *
 * 病灶（掉线时间线报告 RX 行）：wiki 面板 ~40s 一拍拉图，每拍都对**离线**设备的
 * 远程项目付一次拨号并落一条 `wiki: remote vault scan … failed: peer not found`——
 * 11-30 晚到 12-01 早共 123 条。修复 = 扫描层的在线门控＋指数退避（判定在哪一层：
 * [[WikiService.scanRemoteRootProject]] 入口，判据 = 名册在线新鲜度
 * （`PeerInfo.lastSeen` + `syncIntervalSec`，与 /neblink/status badge 同源）＋
 * 每（设备,工作区）的退避窗；不碰 transfer 层语义）。
 *
 * 决策面为纯函数（[[WikiService.gateDecide]] / [[WikiService.backoffWindowMs]]），
 * spec 直测；接线面（退避账本的读写点）由编译与 grep 保证。
 */
class RemoteScanGateSpec extends FunSuite:

  private val T0 = 1_000_000L

  // ===== 退避曲线 =====

  test("退避曲线：60s 起每次翻倍，封顶 15min（0 ⇒ 0）") {
    assertEquals(WikiService.backoffWindowMs(0), 0L)
    assertEquals(WikiService.backoffWindowMs(1), 60_000L)
    assertEquals(WikiService.backoffWindowMs(2), 120_000L)
    assertEquals(WikiService.backoffWindowMs(4), 480_000L)
    assertEquals(WikiService.backoffWindowMs(5), WikiService.RemoteScanBackoffMaxMs, "第 5 次起顶格")
    assertEquals(WikiService.backoffWindowMs(50), WikiService.RemoteScanBackoffMaxMs, "永不溢出")
  }

  // ===== 决策 =====

  test("无退避条目 ⇒ 放行（首次拨号不受限）") {
    assertEquals(WikiService.gateDecide(None, peerFresh = false, T0), WikiService.Attempt(resetCounter = false))
    assertEquals(WikiService.gateDecide(None, peerFresh = true, T0), WikiService.Attempt(resetCounter = false))
  }

  test("离线且退避窗未过 ⇒ 静默跳过（剩余秒数进 reason；这就是 40s 风暴的静音开关）") {
    val e = WikiService.ScanGateEntry(untilMs = T0 + 54_500L, consecutive = 2, wasFresh = false)
    WikiService.gateDecide(Some(e), peerFresh = false, nowMs = T0 + 10_000L) match
      case WikiService.QuietSkip(reason) =>
        assert(reason.contains("backoff") && reason.contains("44"), s"剩余秒数应在 reason 里：$reason")
      case other => fail(s"应为 QuietSkip：$other")
  }

  test("离线但退避窗已过 ⇒ 放行（离线期也有界试探，不是永不拨号）") {
    val e = WikiService.ScanGateEntry(untilMs = T0 + 60_000L, consecutive = 3, wasFresh = false)
    assertEquals(
      WikiService.gateDecide(Some(e), peerFresh = false, nowMs = T0 + 61_000L),
      WikiService.Attempt(resetCounter = false)
    )
  }

  test("在线且窗未过 ⇒ 静默跳过（在线抖动同样吃退避，避免换形状的风暴）") {
    val e = WikiService.ScanGateEntry(untilMs = T0 + 60_000L, consecutive = 1, wasFresh = true)
    WikiService.gateDecide(Some(e), peerFresh = true, nowMs = T0 + 5_000L) match
      case WikiService.QuietSkip(_) => ()
      case other                    => fail(s"应为 QuietSkip：$other")
  }

  test("一直在线、窗已过 ⇒ 放行且不重置计数（在线抖动继续按梯子走）") {
    val e = WikiService.ScanGateEntry(untilMs = T0 + 60_000L, consecutive = 2, wasFresh = true)
    assertEquals(
      WikiService.gateDecide(Some(e), peerFresh = true, nowMs = T0 + 61_000L),
      WikiService.Attempt(resetCounter = false)
    )
  }

  test("败于离线后设备转在线 ⇒ 立即恢复（resetCounter=true，作者令「设备重新上线即恢复」）") {
    val e = WikiService.ScanGateEntry(untilMs = T0 + 900_000L, consecutive = 7, wasFresh = false)
    assertEquals(
      WikiService.gateDecide(Some(e), peerFresh = true, nowMs = T0 + 5_000L),
      WikiService.Attempt(resetCounter = true),
      "10 分钟退避窗也压不住「重新上线」"
    )
  }

  test("一直离线、即使上次也标了离线 ⇒ 不误判为恢复") {
    val e = WikiService.ScanGateEntry(untilMs = T0 + 900_000L, consecutive = 7, wasFresh = false)
    assert(
      WikiService.gateDecide(Some(e), peerFresh = false, nowMs = T0 + 5_000L).isInstanceOf[WikiService.QuietSkip]
    )
  }

end RemoteScanGateSpec
