package nebflow.neblink.portal

/**
 * 中继通路分离 阶段 3（2026-12-05）——上行 WS 切片尺寸**自适应**（灰度、默认关）。
 *
 * ==它解决的是什么==
 * 今天 `WsShardBytes` 是固定 44 KiB（[[PortalTunnelBridge.WsShardBytes]]，v1.3
 * 契约 2.14 的实现常量）。固定值的两难是结构性的：
 *   - 片越大 ⇒ 单帧在飞写越久。`RelayFrameSender` 的单发位纪律下「一个在飞帧的
 *     写完」就是控制帧（pong/ping/ack）让位的**时间上界**（阶段 2 的
 *     `controlWaitBudgetMs` 只决定等多久、不缩短这段物理时间），慢上行上 44 KiB
 *     raw ≈ 60 K 字符帧可写 2-3s ⇒ 控制帧欠帧、relay 侧 3 拍无应答驱逐隧道
 *     （假死座位批 `2989f33ee` 修的就是这条链的**帧级**后果）。
 *   - 片越小 ⇒ 每消息帧数 ×N、每片一次车道获取 + 一次 JSON 信封，链路良好时纯亏。
 * 所以尺寸应随链路实况走：链路紧张（控制帧被拖、写停顿、上行堆积、死信上涨）
 * 就缩到 8 KiB 级，链路安静就逐步放回 60 KiB 级。
 *
 * ==为什么默认关、怎么灰度==
 * 关闭态（缺省）**逐字**走今天的 `PortalTunnelBridge.WsShardBytes`（44 KiB 及
 * `NEBLINK_WS_SHARD_BYTES` 覆写），本对象的所有信号读取、控制器实例、时间戳
 * 采集全部不发生（`shardAdaptive = None`，见 [[PortalTunnelBridge]] 的装配点）；
 * 打开（`NEBLINK_WS_SHARD_ADAPTIVE=1`）也只作用于 **v2 分片路径**
 * （`ws_data_frame` 的 `encodeWsUplink` 切片与死信重放的重切判定）；v1 整帧面
 * （`ws_frame`/`http_*`/`body_frame`）一个字节都不受影响——v1 面根本不读本值。
 *
 * ==信号与聚合（4 个输入，权重见常量表）==
 *  1. **控制帧欠帧/丢弃事件**（`RelayFrameSender.controlDeferredCount` /
 *     `controlDroppedCount` 的窗口增量）——最直接的因果信号：控制帧为发送位排队
 *     的次数就是「切片太大」的现场读数。权重最高（0.60，单项拉满即越过收缩线），
 *     丢弃按 4 倍事件计（一次丢弃即拉满）。
 *  2. **写停顿事件**（`PortalRelayMetrics.writeStallCount` 增量）——上行真实背压。
 *  3. **上行队列堆积深度比**（`WsCycle.uplink` + `uplinkControl` 当前件数 / 容量）
 *     ——瞬时状态信号，无增量。
 *  4. **死信入队速率**（`PortalRelayMetrics.deadLetterEnqueuedCount` 增量）——链路
 *     反复撕连的后果读数（低权重 0.10，只作尾部修正）。
 * 不做输入：隧道心跳 pong 的 RTT（`ConnectionEventLog` 只在 5 分钟桶里落一次，
 * 粒度远大于本控制器 2s 的决策周期，用它只会把噪声当信号；控制帧欠帧事件是同一
 * 物理量的**逐事件**读数，更稳更直接）。
 *
 * 压力分 = clamp01(0.60·min(1,控制事件/4) + 0.15·min(1,写停顿/2)
 *                 + 0.15·(堆积/容量) + 0.10·min(1,死信/2))，饱和点为零事件参考量。
 *
 * ==决策、步进与防抖==
 *  - 更新周期：观测窗口 [[WindowPeriodMs]]=2000ms（窗口内至少
 *    [[MinWindowBatches]]=8 个切片批次才允许决策，单条大消息不足以改参）。
 *  - 收缩：压力 ≥ [[ShrinkPressure]]=0.50 ⇒ 立刻下调**一步**
 *    [[StepBytes]]=8 KiB（一步一窗口，不跳级）。
 *  - 增长：压力 ≤ [[GrowPressure]]=0.125 且**连续** [[GrowCalmWindows]]=3 个窗口
 *    都安静 ⇒ 上调一步。中间 [0.125, 0.50) 是**死区**，什么都不做（滞回带，宽
 *    0.375）。
 *  - 抖动闸：任何一次真实变更后 [[DwellPeriods]]=2 个窗口（4s）内不再变更；压力
 *    一旦回到死区以上，连续安静计数清零。
 *  - 硬边界：[[LowerBoundBytes]]=8 KiB ≤ 尺寸 ≤ [[UpperBoundBytes]]=60 KiB
 *    （= 64 KiB − 4 KiB，**严格**小于控制车道 64 KiB 字符阈值的语义余量），钳位
 *    在步进函数内部实现，任何输入都出不了带。
 *
 * ==契约面==
 * 契约 2.14 明确「任意正切片尺寸均合规」，`WsShardBytes` 是实现常量非契约值；
 * 本对象产出的任何尺寸都在 [8 KiB, 60 KiB] 内，因此每次决策都落在契约允许集内，
 * 对端（重组槽按 seq/kind/enc 校验，尺寸无关）无需任何协商。
 *
 * 纯机制件：不读时钟（`nowMs` 由调用方给），不读 env（开关在 [[enabled]] 单点），
 * 不做 IO——spec 可确定性直测。
 */
private[neblink] object WsShardAdaptive:

  /** 灰度开关 env：`1`/`true`/`on` 打开；缺省/其它值 = 关（关闭态逐字旧行为）。 */
  val EnabledEnvVar: String = "NEBLINK_WS_SHARD_ADAPTIVE"

  private def envOn(name: String): Boolean =
    sys.env.get(name).map(_.trim).filter(_.nonEmpty).exists { v =>
      v == "1" || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on")
    }

  /** def 而非 val：测试与运维在同一进程内可翻面（与 `portalV2OfferEnabled` 同口径）。 */
  def enabled: Boolean = envOn(EnabledEnvVar)

  /** 下界（8 KiB）：仍能让控制帧在片界插队，又不把帧数放大到信封开销吃满收益。 */
  val LowerBoundBytes: Int = 8 * 1024

  /**
   * 上界（60 KiB = 64 KiB − 4 KiB）：**严格**小于 64 KiB（作者裁定的语义余量，与
   * 控制车道 64 KiB 字符阈值同族口径）；低于 [[PortalTunnelBridge.MaxWsMessageBytes]]
   * 与重组帽一个量级以下。
   */
  val UpperBoundBytes: Int = 60 * 1024

  val WindowPeriodMs: Long = 2000L
  val MinWindowBatches: Int = 8
  val DwellPeriods: Int = 2
  val StepBytes: Int = 8 * 1024
  val ShrinkPressure: Double = 0.50
  val GrowPressure: Double = 0.125
  val GrowCalmWindows: Int = 3

  /** 饱和参考量（=「该信号已拉满」的事件数/窗口）。 */
  val ControlEventRef: Int = 4
  val WriteStallRef: Int = 2
  val DeadLetterRef: Int = 2

  /** 控制帧**丢弃**比欠帧严重（真丢拍 ⇒ relay 侧判死风险），按 4 倍事件计（1 次丢弃即拉满）。 */
  val ControlDropMultiplier: Int = 4

  /**
   * 权重：控制帧事件单项拉满即 0.60 ≥ [[ShrinkPressure]]（0.50）——「控制面被拖」是
   * 本控制器唯一的一等因，单凭它就必须能触发收缩；写停顿/堆积/死信是辅证，单项拉满
   * 都进不了收缩线（0.15/0.15/0.10），只能叠加。四项之和 = 1.0（全饱和 = 1.0）。
   */
  val WeightControl: Double = 0.60
  val WeightWriteStall: Double = 0.15
  val WeightBacklog: Double = 0.15
  val WeightDeadLetter: Double = 0.10

  def clampBytes(bytes: Int, lower: Int = LowerBoundBytes, upper: Int = UpperBoundBytes): Int =
    math.max(lower, math.min(bytes, upper))

  /**
   * 灰度前的初值：`NEBLINK_WS_SHARD_BYTES`（若设）或既有 44 KiB，再钳进自适应带。
   * 关闭态**不**读本值（[[PortalTunnelBridge.WsShardBytes]] 原样生效）。
   */
  def initialBytes: Int = clampBytes(PortalTunnelBridge.WsShardBytes)

  /** 一窗口的原始读数（累计量由对象内部做差，调用方只给当前计数）。 */
  final case class Signals(
    controlDeferredTotal: Long = 0L,
    controlDroppedTotal: Long = 0L,
    writeStallTotal: Long = 0L,
    deadLetterTotal: Long = 0L,
    backlogDepth: Int = 0,
    backlogCapacity: Int = 1
  )

  /** 一次真实变更的审计记录（供日志与 spec 断言；不含时间戳以外的元数据）。 */
  final case class Decision(
    atMs: Long,
    fromBytes: Int,
    toBytes: Int,
    pressure: Double,
    action: String,
    reason: String
  )

  /**
   * 压力分公式单点（spec 直测；控制器内部也只调它）。`controlEvents` 已含丢弃
   * 倍权。四项都按各自的饱和参考量归一化，加权和再 clamp01。
   */
  def pressureScore(
    controlEvents: Long,
    writeStalls: Long,
    backlogDepth: Int,
    backlogCapacity: Int,
    deadLetters: Long
  ): Double =
    val control = math.min(1.0, math.max(0L, controlEvents).toDouble / ControlEventRef.toDouble)
    val stall = math.min(1.0, math.max(0L, writeStalls).toDouble / WriteStallRef.toDouble)
    val backlog =
      if backlogCapacity <= 0 then 0.0
      else math.min(1.0, math.max(0, backlogDepth).toDouble / backlogCapacity.toDouble)
    val deadLetter = math.min(1.0, math.max(0L, deadLetters).toDouble / DeadLetterRef.toDouble)
    math.max(
      0.0,
      math.min(
        1.0,
        WeightControl * control + WeightWriteStall * stall + WeightBacklog * backlog +
          WeightDeadLetter * deadLetter
      )
    )

  /**
   * 自适应切片尺寸控制器（**每连接一个**；调用方 = 该连接上行 pump 的单纤维 +
   * 死信重放读取当前值，故内部状态用 `synchronized` 串行、当前值 `@volatile` 读）。
   *
   * 观测入口只有一个：每发出**一条**本地消息（= 一个切片批次）调
   * [[observeShard]]，窗口到点或批次足够时在调用线程内完成一次决策——
   * 无独立计时节拍、无后台纤维，决策开销为常数（几次算术 + 一次比较）。
   */
  final class Controller(
    initialValue: Int = WsShardAdaptive.initialBytes,
    val lowerBoundBytes: Int = LowerBoundBytes,
    val upperBoundBytes: Int = UpperBoundBytes,
    val windowPeriodMs: Long = WindowPeriodMs,
    val minWindowBatches: Int = MinWindowBatches,
    val dwellPeriods: Int = DwellPeriods,
    val stepBytes: Int = StepBytes,
    val shrinkPressure: Double = ShrinkPressure,
    val growPressure: Double = GrowPressure,
    val growCalmWindows: Int = GrowCalmWindows,
    onDecision: Decision => Unit = (_: Decision) => ()
  ):

    require(lowerBoundBytes > 0, "lower bound must be positive")

    require(
      upperBoundBytes < 64 * 1024,
      s"upper bound must stay strictly below the 64 KiB control-lane threshold (got $upperBoundBytes)"
    )
    require(lowerBoundBytes <= upperBoundBytes, "bounds must be ordered")
    require(stepBytes > 0, "step must be positive")
    require(windowPeriodMs > 0L, "window period must be positive")

    @volatile private var currentValue: Int =
      clampBytes(initialValue, lowerBoundBytes, upperBoundBytes)

    private var windowStartMs: Long = -1L
    private var windowBatches: Int = 0
    private var windowControlEvents: Long = 0L
    private var windowWriteStalls: Long = 0L
    private var windowDeadLetters: Long = 0L
    private var prevControlDeferred: Long = 0L
    private var prevControlDropped: Long = 0L
    private var prevWriteStalls: Long = 0L
    private var prevDeadLetters: Long = 0L
    private var lastDecisionMs: Long = Long.MinValue
    private var calmStreak: Int = 0
    private val decisions = scala.collection.mutable.ArrayBuffer.empty[Decision]

    /** 当前生效的切片尺寸（等步进/钳位后的值）。 */
    def currentBytes: Int = currentValue

    /** 已发生的变更（只读拷贝；审计/日志/spec 用）。 */
    def decisionLog: List[Decision] = synchronized(decisions.toList)

    /**
     * 一条消息（= 一个切片批次）的观测点。返回**本次调用后**的生效尺寸。
     *
     * 计数做差用上一拍快照：累计量只增（同连接同一 sender/metrics），若出现回退
     * （理论上不发生于单控制器生命周期内）则该信号本窗口增量记 0，绝不产生负压力。
     */
    def observeShard(nowMs: Long, signals: Signals): Int =
      synchronized {
        val dDeferred = nonNegativeDelta(prevControlDeferred, signals.controlDeferredTotal)
        val dDropped = nonNegativeDelta(prevControlDropped, signals.controlDroppedTotal)
        val dStalls = nonNegativeDelta(prevWriteStalls, signals.writeStallTotal)
        val dDeadLetters = nonNegativeDelta(prevDeadLetters, signals.deadLetterTotal)
        prevControlDeferred = signals.controlDeferredTotal
        prevControlDropped = signals.controlDroppedTotal
        prevWriteStalls = signals.writeStallTotal
        prevDeadLetters = signals.deadLetterTotal

        if windowStartMs < 0L then windowStartMs = nowMs
        windowBatches += 1
        windowControlEvents += dDeferred + ControlDropMultiplier.toLong * dDropped
        windowWriteStalls += dStalls
        windowDeadLetters += dDeadLetters

        if nowMs - windowStartMs >= windowPeriodMs then evaluate(nowMs, signals)
        currentValue
      }

    private def nonNegativeDelta(prev: Long, now: Long): Long =
      if now >= prev then now - prev else 0L

    private def evaluate(nowMs: Long, signals: Signals): Unit =
      val batches = windowBatches
      val controlEvents = windowControlEvents
      val writeStalls = windowWriteStalls
      val deadLetters = windowDeadLetters
      windowStartMs = nowMs
      windowBatches = 0
      windowControlEvents = 0L
      windowWriteStalls = 0L
      windowDeadLetters = 0L

      if batches >= minWindowBatches then
        val pressure = pressureScore(
          controlEvents,
          writeStalls,
          signals.backlogDepth,
          signals.backlogCapacity,
          deadLetters
        )
        val reason =
          s"control=$controlEvents stall=$writeStalls backlog=${signals.backlogDepth}/${signals.backlogCapacity} " +
            s"deadLetter=$deadLetters batches=$batches"
        val dwellOk =
          lastDecisionMs == Long.MinValue || (nowMs - lastDecisionMs) >= dwellPeriods.toLong * windowPeriodMs
        if pressure >= shrinkPressure then
          calmStreak = 0
          // 收缩不受「连续安静」约束：链路一紧张就立即下调一步（安全侧优先）。
          if dwellOk then change(-1, pressure, nowMs, reason)
        else if pressure <= growPressure then
          calmStreak += 1
          if calmStreak >= growCalmWindows && dwellOk then change(1, pressure, nowMs, reason)
        else calmStreak = 0

    private def change(direction: Int, pressure: Double, nowMs: Long, reason: String): Unit =
      val target = clampBytes(currentValue + direction * stepBytes, lowerBoundBytes, upperBoundBytes)
      if target != currentValue then
        val decision = Decision(
          atMs = nowMs,
          fromBytes = currentValue,
          toBytes = target,
          pressure = pressure,
          action = if direction < 0 then "shrink" else "grow",
          reason = reason
        )
        currentValue = target
        lastDecisionMs = nowMs
        calmStreak = 0
        decisions += decision
        onDecision(decision)
      else
        // 已在上/下界：不改值也不吃抖动闸（否则贴界期间会被无谓地冻结增长窗口）。
        calmStreak = 0
  end Controller

end WsShardAdaptive
