package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.CatsEffectSuite
import nebflow.neblink.portal.*
import nebflow.neblink.portal.PortalWireCodec.*

import java.net.http.WebSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Arrays
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 中继通路分离 阶段 3（2026-12-05）——上行 WS 切片尺寸自适应 spec。判据面分层：
 *
 *  1. **常量与公式组**（纯函数）：边界（下界 8 KiB、上界严格 < 64 KiB）、步进、
 *     滞回死区、更新周期、权重与饱和参考量；压力分对四个信号单调且 clamp 在
 *     [0,1]。
 *  2. **决策组**（确定性状态机，注入 nowMs 与累计计数）：控制帧欠帧高压 ⇒ 逐窗口
 *     一步下调直至硬下界；安静 ⇒ 连续 N 个窗口后一步上调直至硬上界；死区不动；
 *     任意两次变更间隔 ≥ dwell；任何相邻两态差 ≤ 一步；构造期拒绝 ≥64 KiB 的上界。
 *  3. **切片与接收侧完整性组**：自适应尺寸下 `encodeWsUplink` 的 seq 必须 0..n-1
 *     单调连续、末片 more=false、每片 raw ≤ 当前尺寸；经 `WsReasmBuffer` 顺序喂入
 *     字节级还原；任一片缺失 ⇒ violation（证明「无缺口」是被强制的，不是巧合）。
 *  4. **关闭态逐字一致组**：缺省参数 = 既有 44 KiB 常量（`WsShardBytes`），帧数与
 *     显式传 44 KiB 完全一致；v1 面不受尺寸影响（永远单帧整帧）。
 *  5. **两态控制帧时延实测组**（作者令验收 a）：可控慢链路假 WS（帧占用单发位的
 *     时长 ∝ 帧字符数，模型见 [[SlowLinkWebSocket]]），分别在「固定 44 KiB」与
 *     「自适应收缩到 8 KiB」两态注入控制帧 pong，给出 p50/p95/max 读数与判据；
 *     判据 = 开态 p95 必须优于关态 p50。
 */
class PortalWsShardAdaptiveSpec extends CatsEffectSuite:

  private val Rid = "0a1b2c3d-4e5f-4678-9abc-def012345678"

  private def randomBytes(n: Int, seed: Long = 42): Array[Byte] =
    val rnd = new java.util.Random(seed)
    val out = new Array[Byte](n)
    rnd.nextBytes(out)
    out

  /** 确定性随机小写字母文本（合法 UTF-8；gzip 可压 ⇒ 用于「压缩后仍按当前尺寸切」面）。 */
  private def randomLetters(n: Int, seed: Long = 7): Array[Byte] =
    val rnd = new java.util.Random(seed)
    val out = new Array[Byte](n)
    var i = 0
    while i < n do
      out(i) = ('a' + rnd.nextInt(26)).toByte
      i += 1
    out

  private def decodeDataFrame(text: String): WsDataFrame =
    PortalWireCodec.decode(text) match
      case Right(f: WsDataFrame) => f
      case other => fail(s"expected a ws_data_frame, got: $other")

  // ────────────────────── 1. 常量与压力公式（纯函数） ──────────────────────

  test("常量表：下界 8 KiB、上界严格 < 64 KiB、步进 8 KiB、更新周期 2s、滞回死区存在"):
    assertEquals(WsShardAdaptive.LowerBoundBytes, 8 * 1024)
    assertEquals(WsShardAdaptive.UpperBoundBytes, 60 * 1024)
    assert(WsShardAdaptive.UpperBoundBytes < 64 * 1024, "上界必须严格小于控制车道 64 KiB 阈值")
    assert(WsShardAdaptive.UpperBoundBytes < PortalTunnelBridge.MaxWsMessageBytes, "上界必须远低于重组帽")
    assertEquals(WsShardAdaptive.StepBytes, 8 * 1024)
    assertEquals(WsShardAdaptive.WindowPeriodMs, 2000L)
    assert(
      WsShardAdaptive.GrowPressure < WsShardAdaptive.ShrinkPressure,
      "增长阈值必须低于收缩阈值（否则无死区，必抖）"
    )
    assert(WsShardAdaptive.DwellPeriods >= 1, "必须有抖动闸")
    assert(WsShardAdaptive.GrowCalmWindows >= 2, "增长必须要求连续多个安静窗口")
    assert(WsShardAdaptive.MinWindowBatches >= 1, "窗口样本下限")

  test("压力分：四信号单调、按饱和参考量归一、clamp 在 [0,1]，单信号可各自触顶"):
    val calm = WsShardAdaptive.pressureScore(0L, 0L, 0, 64, 0L)
    assertEquals(calm, 0.0)
    val saturated = WsShardAdaptive.pressureScore(64L, 16L, 64, 64, 16L)
    assertEquals(saturated, 1.0)
    val controlOnly = WsShardAdaptive.pressureScore(WsShardAdaptive.ControlEventRef.toLong, 0L, 0, 64, 0L)
    assertEqualsDouble(controlOnly, WsShardAdaptive.WeightControl, 1e-9)
    val backlogFull = WsShardAdaptive.pressureScore(0L, 0L, 64, 64, 0L)
    assertEqualsDouble(backlogFull, WsShardAdaptive.WeightBacklog, 1e-9)
    // 单调：任一信号增大压力分不减。
    val low = WsShardAdaptive.pressureScore(1L, 0L, 4, 64, 0L)
    val high = WsShardAdaptive.pressureScore(4L, 1L, 32, 64, 1L)
    assert(high > low, s"压力分应对信号单调：$low -> $high")
    // 单信号即可越过收缩线（控制帧事件是主信号）。
    assert(controlOnly >= WsShardAdaptive.ShrinkPressure, "控制帧事件拉满必须能触发收缩")
    assert(backlogFull < WsShardAdaptive.ShrinkPressure, "单纯堆积拉满不应独自触发收缩（需叠加证据）")

  test("初值：NEBLINK_WS_SHARD_BYTES 缺省时 = 既有 44 KiB，并钳进自适应带"):
    if sys.env.get("NEBLINK_WS_SHARD_BYTES").forall(_.trim.isEmpty) then
      assertEquals(PortalTunnelBridge.WsShardBytes, 44 * 1024)
    assert(WsShardAdaptive.initialBytes >= WsShardAdaptive.LowerBoundBytes)
    assert(WsShardAdaptive.initialBytes <= WsShardAdaptive.UpperBoundBytes)
    assertEquals(WsShardAdaptive.clampBytes(1), WsShardAdaptive.LowerBoundBytes)
    assertEquals(WsShardAdaptive.clampBytes(4 * 1024 * 1024), WsShardAdaptive.UpperBoundBytes)
    assertEquals(WsShardAdaptive.clampBytes(32 * 1024), 32 * 1024)

  test("控制器构造期拒收 ≥64 KiB 的上界（语义余量是构造不变式，不是口头约定）"):
    val tight =
      intercept[IllegalArgumentException](
        new WsShardAdaptive.Controller(initialValue = 8 * 1024, upperBoundBytes = 64 * 1024)
      )
    assert(tight.getMessage.contains("64 KiB"), s"异常应指明边界语义：${tight.getMessage}")

  // ────────────────────── 2. 决策状态机（确定性） ──────────────────────

  /** 一窗口（≥MinWindowBatches 批次）的观测：controlEvents/写停顿/死信/堆积按参数给。 */
  private def feedWindow(
    ctl: WsShardAdaptive.Controller,
    startMs: Long,
    batches: Int,
    deferred: Long,
    dropped: Long,
    stalls: Long,
    deadLetters: Long,
    depth: Int,
    capacity: Int = 64
  ): Int =
    var size = ctl.currentBytes
    var i = 0
    while i < batches do
      val done = i + 1
      // 增量在窗口内均摊到批次上（控制器做差，累计量保持单调）。
      val signals = WsShardAdaptive.Signals(
        controlDeferredTotal = deferred * done / batches,
        controlDroppedTotal = dropped * done / batches,
        writeStallTotal = stalls * done / batches,
        deadLetterTotal = deadLetters * done / batches,
        backlogDepth = depth,
        backlogCapacity = capacity
      )
      // 墙钟在本窗口内均匀铺开，最后一批正落在窗口周期边界上 ⇒ 本调用内触发一次决策。
      val nowMs = startMs + (WsShardAdaptive.WindowPeriodMs * (done - 1) / (batches - 1))
      size = ctl.observeShard(nowMs, signals)
      i += 1
    size

  test("高压（控制帧欠帧）⇒ 逐窗口一步下调，8 KiB 硬下界，绝不越界"):
    val decisions = scala.collection.mutable.ArrayBuffer.empty[WsShardAdaptive.Decision]
    val ctl = new WsShardAdaptive.Controller(
      initialValue = 44 * 1024,
      onDecision = d =>
        decisions += d; ()
    )
    var t = 1_000L
    var observed = ctl.currentBytes
    var round = 0
    while round < 12 do
      observed = feedWindow(
        ctl,
        t,
        WsShardAdaptive.MinWindowBatches,
        deferred = WsShardAdaptive.ControlEventRef.toLong,
        dropped = 0L,
        stalls = 0L,
        deadLetters = 0L,
        depth = 0
      )
      assert(observed >= WsShardAdaptive.LowerBoundBytes, s"越过下界：$observed")
      assert(observed <= WsShardAdaptive.UpperBoundBytes, s"越过上界：$observed")
      t += WsShardAdaptive.WindowPeriodMs
      round += 1

    assertEquals(ctl.currentBytes, WsShardAdaptive.LowerBoundBytes, "高压持续 12 窗口必须压到底")
    assert(decisions.nonEmpty, "必须留下变更审计")
    assertEquals(
      decisions.count(_.action == "shrink"),
      (44 * 1024 - WsShardAdaptive.LowerBoundBytes + WsShardAdaptive.StepBytes - 1) / WsShardAdaptive.StepBytes,
      "收缩步数 = 带内层数（44→36→28→20→12→8，末步钳到下界）"
    )
    // 步进上限与连续链：任何相邻两态差 ≤ 一步、链上前后态首尾相接。
    decisions.toList.sliding(2).foreach {
      case List(a, b) =>
        assertEquals(a.toBytes, b.fromBytes, "变更链必须连续（不得跳级）")
        assert(math.abs(a.toBytes - a.fromBytes) <= WsShardAdaptive.StepBytes, "单次变更 ≤ 一步")
      case _ => ()
    }
    decisions.foreach(d => assert(math.abs(d.toBytes - d.fromBytes) <= WsShardAdaptive.StepBytes, "单次变更 ≤ 一步"))
    // 抖动闸：任何两次变更不得近于 dwell（2 个窗口 = 4s）。
    decisions.toList.sliding(2).foreach {
      case List(a, b) =>
        assert(
          b.atMs - a.atMs >= WsShardAdaptive.DwellPeriods * WsShardAdaptive.WindowPeriodMs,
          s"两次变更间隔 ${b.atMs - a.atMs}ms 小于抖动闸"
        )
      case _ => ()
    }

  test("链路安静 ⇒ 连续 3 个安静窗口后一步上调，60 KiB 硬上界，越界即停"):
    val ctl = new WsShardAdaptive.Controller(initialValue = 44 * 1024)
    var t = 1_000L
    var round = 0
    while round < 12 do
      feedWindow(
        ctl,
        t,
        WsShardAdaptive.MinWindowBatches,
        deferred = 0L,
        dropped = 0L,
        stalls = 0L,
        deadLetters = 0L,
        depth = 0
      )
      t += WsShardAdaptive.WindowPeriodMs
      round += 1

    assertEquals(ctl.currentBytes, WsShardAdaptive.UpperBoundBytes, "安静 12 窗口必须放到上界")
    assert(ctl.decisionLog.forall(_.action == "grow"), "安静态只应增长")
    ctl.decisionLog.sliding(2).foreach {
      case List(a, b) =>
        assert(
          b.atMs - a.atMs >= WsShardAdaptive.DwellPeriods * WsShardAdaptive.WindowPeriodMs,
          "增长同样受抖动闸约束"
        )
      case _ => ()
    }

  test("死区内（GrowPressure < 压力 < ShrinkPressure）尺寸完全不动 —— 滞回带防抖"):
    val p = WsShardAdaptive.pressureScore(0L, 1L, 32, 64, 0L)
    assert(p > WsShardAdaptive.GrowPressure && p < WsShardAdaptive.ShrinkPressure, s"构造的压力应落死区：$p")
    val ctl = new WsShardAdaptive.Controller(initialValue = 24 * 1024)
    var t = 1_000L
    var round = 0
    var stalls = 0L
    while round < 20 do
      stalls += 1
      feedWindow(ctl, t, WsShardAdaptive.MinWindowBatches, 0L, 0L, stalls, 0L, depth = 32)
      t += WsShardAdaptive.WindowPeriodMs
      round += 1
    assertEquals(ctl.currentBytes, 24 * 1024, "死区内不得变更")
    assertEquals(ctl.decisionLog, Nil)

  test("窗口样本不足（< MinWindowBatches 批次）不决策 —— 单条大消息不足以改参"):
    val ctl = new WsShardAdaptive.Controller(initialValue = 44 * 1024)
    var t = 1_000L
    var round = 0
    while round < 8 do
      // 每拍只有 1 个批次，且墙钟已越过窗口周期 ⇒ 控制器会尝试决策但样本不足。
      ctl.observeShard(t, WsShardAdaptive.Signals(controlDeferredTotal = 100L * (round + 1), backlogDepth = 64))
      t += WsShardAdaptive.WindowPeriodMs
      round += 1
    assertEquals(ctl.currentBytes, 44 * 1024)
    assertEquals(ctl.decisionLog, Nil)

  test("控制帧丢弃比欠帧更重（乘子生效）：少量丢弃即可触发收缩"):
    val deferOnly = new WsShardAdaptive.Controller(initialValue = 44 * 1024)
    val withDrops = new WsShardAdaptive.Controller(initialValue = 44 * 1024)
    val t = 1_000L
    feedWindow(deferOnly, t, WsShardAdaptive.MinWindowBatches, 1L, 0L, 0L, 0L, depth = 0)
    feedWindow(withDrops, t, WsShardAdaptive.MinWindowBatches, 1L, 2L, 0L, 0L, depth = 0)
    assertEquals(deferOnly.currentBytes, 44 * 1024, "单次欠帧不足以收缩（死区噪声容忍）")
    assertEquals(withDrops.currentBytes, 36 * 1024, "欠帧 + 2 次丢弃（乘子 4 ⇒ 9 事件）应越过收缩线")

  // ────────────────────── 3. 切片与接收侧完整性 ──────────────────────

  /** 自适应带内的四个代表尺寸（下界/两档中间/既有 44 KiB/上界）。 */
  private val AdaptiveSizes = List(8 * 1024, 16 * 1024, 44 * 1024, 60 * 1024)

  test("自适应尺寸切片：seq 0..n-1 严格单调连续、末片 more=false、每片 ≤ 当前尺寸、字节级还原"):
    AdaptiveSizes.foreach { size =>
      val payload = randomBytes(size * 2 + 17, seed = size.toLong) // 不可压 ⇒ enc=none 原字节切片
      val texts = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "binary", payload, size)
      assert(texts.length >= 3, s"size=$size 应产生多片：${texts.length}")
      val frames = texts.map(decodeDataFrame)
      assertEquals(frames.map(_.seq).toList, (0 until frames.size).toList, s"size=$size 的 seq 必须连续无缺口")
      assertEquals(frames.last.more, false)
      assertEquals(frames.dropRight(1).map(_.more).toList, List.fill(frames.size - 1)(true))
      frames.foreach { f =>
        assert(f.data.length <= size, s"size=$size：单片 raw ${f.data.length} 超过当前尺寸")
        assertEquals(f.kind, "binary")
        assertEquals(f.enc, "none")
      }
      // 接收侧：顺序喂入重组槽必须完成且字节级还原。
      val buf = new PortalTunnelBridge.WsReasmBuffer(PortalTunnelBridge.MaxWsMessageBytes)
      var completed: Option[Array[Byte]] = None
      frames.foreach { f =>
        buf.feed(f) match
          case Right(Some((kind, bytes))) =>
            assertEquals(kind, "binary")
            completed = Some(bytes)
          case Right(None) => ()
          case Left(err) => fail(s"size=$size 重组被误判违规：$err")
      }
      assert(completed.isDefined, "末片必须完成整消息")
      assert(Arrays.equals(completed.get, payload), "重组件必须与原载荷字节级一致")
    }

  test("接收侧强制的连续性：抽掉任意一片 ⇒ violation（证明无缺口不是巧合）"):
    val size = 8 * 1024
    val payload = randomBytes(size * 3, seed = 5)
    val frames = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "binary", payload, size).map(decodeDataFrame)
    val buf = new PortalTunnelBridge.WsReasmBuffer(PortalTunnelBridge.MaxWsMessageBytes)
    assertEquals(buf.feed(frames.head), Right(None))
    assert(buf.feed(frames.apply(2)).isLeft, "跳片必须在接收侧被判违规（seq 单调连续是被强制的）")

  test("压缩面同尺寸口径：gzip 消息按当前尺寸切、片 raw ≤ 尺寸、一次解压字节级还原"):
    AdaptiveSizes.foreach { size =>
      val payload = randomLetters(size * 2, seed = 11) // 可压 ⇒ enc=gzip
      val frames = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "text", payload, size).map(decodeDataFrame)
      assert(frames.head.enc == "gzip", s"size=$size 下该载荷应命中 gzip 判定")
      frames.foreach(f => assert(f.data.length <= size, "gzip 流同样按当前尺寸切"))
      assertEquals(frames.map(_.seq).toList, (0 until frames.size).toList)
      val buf = new PortalTunnelBridge.WsReasmBuffer(PortalTunnelBridge.MaxWsMessageBytes)
      var completed: Option[Array[Byte]] = None
      frames.foreach { f =>
        buf.feed(f) match
          case Right(Some((_, bytes))) => completed = Some(bytes)
          case Right(None) => ()
          case Left(err) => fail(s"size=$size gzip 重组被误判违规：$err")
      }
      assert(Arrays.equals(completed.getOrElse(Array.emptyByteArray), payload), "解压后必须字节级还原")
    }

  test("关闭态逐字一致：缺省参数 = WsShardBytes（既有 44 KiB）；v1 面无视尺寸永远单帧整帧"):
    val payload = randomBytes(120 * 1024, seed = 3)
    val byDefault = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "binary", payload)
    val explicit =
      PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "binary", payload, PortalTunnelBridge.WsShardBytes)
    assertEquals(byDefault, explicit, "缺省切片尺寸必须逐字等于既有常量路径")
    assertEquals(
      byDefault.length,
      (payload.length + PortalTunnelBridge.WsShardBytes - 1) / PortalTunnelBridge.WsShardBytes
    )
    // v1 面：任意尺寸参数都不改变线上字节（单条 ws_frame，fin=true）。
    AdaptiveSizes.foreach { size =>
      val v1Default = PortalTunnelBridge.encodeWsUplink(portalV2 = false, Rid, "text", payload)
      val v1Sized = PortalTunnelBridge.encodeWsUplink(portalV2 = false, Rid, "text", payload, size)
      assertEquals(v1Sized, v1Default, "v1 面不受切片尺寸影响")
      assertEquals(v1Sized.length, 1)
    }

  // ────────────────────── 4. 两态控制帧时延实测（验收 a） ──────────────────────

  /**
   * 可控慢链路假 WS：严格照 JDK `WebSocket` 的单发位语义建模——
   *   - 同一时刻只允许一帧在飞（第二帧撞上来 ⇒ `IllegalStateException("Send pending")`
   *     失败 future，与真 JDK 一致，走 `RelayFrameSender` 的延期重试环）；
   *   - 一帧占用发送位的时长 ∝ 该帧字符数（`charsPerMs` = 链路字符率），即把「上行带宽」
   *     折算成「在飞写完时长」——这正是切片尺寸唯一能改变的物理量（两态总字节数相同）。
   * `writtenAtMs` 记录每帧真正**出线**的时刻（= `sendText` 被接受的那一刻）。
   */
  private final class SlowLinkWebSocket(charsPerMs: Double) extends WebSocket:
    val writtenAtMs = new ConcurrentLinkedQueue[(String, Long)]()
    private val inFlight = new AtomicBoolean(false)

    private val timer = Executors.newSingleThreadScheduledExecutor { r =>
      val t = new Thread(r, "slow-link-fake-ws")
      t.setDaemon(true)
      t
    }

    def shutdown(): Unit = timer.shutdownNow()

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      val text = data.toString
      if !inFlight.compareAndSet(false, true) then
        CompletableFuture.failedFuture(new IllegalStateException("Send pending"))
      else
        writtenAtMs.add((text, System.currentTimeMillis()))
        val fut = new CompletableFuture[WebSocket]()
        val delayMs = math.max(0L, math.round(text.length / charsPerMs))
        if delayMs <= 0L then
          inFlight.set(false)
          fut.complete(this)
        else
          timer.schedule(
            new Runnable:
              override def run(): Unit =
                inFlight.set(false)
                fut.complete(SlowLinkWebSocket.this)
            ,
            delayMs,
            TimeUnit.MILLISECONDS
          )
        fut

    override def sendBinary(data: java.nio.ByteBuffer, last: Boolean): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendClose(code: Int, reason: String): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)
    override def request(n: Long): Unit = ()

    override def sendPing(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPong(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)
    override def getSubprotocol: String = ""
    override def isInputClosed: Boolean = false
    override def isOutputClosed: Boolean = false
    override def abort(): Unit = timer.shutdownNow()
  end SlowLinkWebSocket

  private def percentile(samples: List[Long], p: Double): Long =
    val sorted = samples.sorted
    if sorted.isEmpty then 0L
    else
      val idx = math.min(sorted.size - 1, math.max(0, math.ceil(p * sorted.size).toInt - 1))
      sorted(idx)

  /**
   * 一次两态实测：`shardBytes` = 该态的切片尺寸（关态 = 固定 44 KiB；开态 = 自适应
   * 控制器被高压信号驱动到的实测值），`charsPerMs` = 模拟链路字符率。返回控制帧
   * pong 的「提交 → 出线」时延样本（ms）。
   */
  private def measureControlLatency(
    shardBytes: Int,
    rnds: Int,
    samplesPerRound: Int,
    charsPerMs: Double
  ): IO[List[Long]] =
    IO.blocking {
      val ws = new SlowLinkWebSocket(charsPerMs)
      try
        val sender = new RelayFrameSender(ws, sendTimeoutSec = 10, pendingRetryMillis = 5)
        val latencies = scala.collection.mutable.ListBuffer.empty[Long]
        val payload = randomBytes(160 * 1024, seed = 99) // 不可压 ⇒ 帧数 = ceil(160K/shard)
        val frames = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "binary", payload, shardBytes)
        assert(frames.length >= samplesPerRound, s"帧数 ${frames.length} 不足以采样")
        var round = 0
        while round < rnds do
          val bulkFib = new Thread(
            () =>
              frames.foreach { f =>
                sender.send(f).unsafeRunSync()
                ()
              },
            "slow-link-bulk"
          )
          bulkFib.setDaemon(true)
          bulkFib.start()
          var s = 0
          while s < samplesPerRound do
            Thread.sleep(12) // 让 bulk 帧先占住发送位（pong 到达时必须排队）
            val before = System.currentTimeMillis()
            sender.sendControlBlocking("""{"type":"pong"}""")
            latencies += (System.currentTimeMillis() - before)
            s += 1
          bulkFib.join(30000)
          round += 1
        latencies.toList
      finally ws.shutdown()
    }

  test("两态控制帧时延实测：自适应收缩到 8 KiB 后 p95 优于固定 44 KiB 的 p50（验收 a）"):
    // 开态：喂高压信号让控制器真正走到自适应下界（信号 → 决策 → 尺寸，闭环）。
    val sizer = new WsShardAdaptive.Controller(initialValue = 44 * 1024)
    var t = 1_000L
    var round = 0
    while round < 10 && sizer.currentBytes > WsShardAdaptive.LowerBoundBytes do
      feedWindow(
        sizer,
        t,
        WsShardAdaptive.MinWindowBatches,
        deferred = WsShardAdaptive.ControlEventRef.toLong,
        dropped = 1L,
        stalls = 2L,
        deadLetters = 1L,
        depth = 48
      )
      t += WsShardAdaptive.WindowPeriodMs
      round += 1
    assertEquals(sizer.currentBytes, WsShardAdaptive.LowerBoundBytes, "高压下尺寸必须到自适应下界")

    val charsPerMs = 400.0 // 模拟约 400 K 字符/秒的上行（慢链路）
    val rounds = 3
    val samplesPerRound = 4
    for
      offSamples <- measureControlLatency(PortalTunnelBridge.WsShardBytes, rounds, samplesPerRound, charsPerMs)
      onSamples <- measureControlLatency(sizer.currentBytes, rounds, samplesPerRound, charsPerMs)
    yield
      def table(xs: List[Long]): String =
        s"n=${xs.size} p50=${percentile(xs, 0.50)}ms p95=${percentile(xs, 0.95)}ms max=${xs.max}ms"
      val off = table(offSamples)
      val on = table(onSamples)
      println(s"[shard-adaptive][latency] off(44KiB fixed): $off")
      println(s"[shard-adaptive][latency] on(8KiB adaptive):  $on")
      println(
        s"[shard-adaptive][latency] 关态单帧在飞时长≈" +
          s"${math.round((PortalTunnelBridge.WsShardBytes * 4 / 3).toDouble / charsPerMs)}ms " +
          s"开态≈${math.round((sizer.currentBytes * 4 / 3).toDouble / charsPerMs)}ms"
      )
      // 判据 1：链路确实是慢的（否则两态都没压力，比较无意义）。
      assert(percentile(offSamples, 0.50) >= 20L, s"关态 p50 过低，慢链路未生效：$off")
      // 判据 2（作者令：开关两态控制帧时延不劣化）：开态 p95 必须优于关态 p50。
      assert(
        percentile(onSamples, 0.95) < percentile(offSamples, 0.50),
        s"开态 p95 (${percentile(onSamples, 0.95)}ms) 须优于关态 p50 (${percentile(offSamples, 0.50)}ms)；off=$off on=$on"
      )
      // 判据 3：开态 p95 不得超过其解析上界（单帧写完时长 + 50ms 调度余量）。
      val onBound = math.round((sizer.currentBytes * 4 / 3).toDouble / charsPerMs) + 50L
      assert(percentile(onSamples, 0.95) <= onBound, s"开态 p95 超出解析上界 ${onBound}ms：$on")

end PortalWsShardAdaptiveSpec
