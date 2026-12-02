package nebflow.shared

import cats.effect.IO

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import java.util.concurrent.{ConcurrentHashMap, Executors, ScheduledExecutorService, TimeUnit}

import scala.jdk.CollectionConverters.*

/**
 * linkdiag 第 1 阶段（作者令 2026-12-01「首先我们本地要做好 log 记录」）：
 * **结构化、可 grep 的连接状态日志**——一行一次状态变化，覆盖三层：
 *
 *   - `relay`　　：引擎 ↔ link-server 主链路（A1 HTTP 心跳 + A2 relay WS 隧道）
 *   - `presence`：引擎 ↔ 各设备通道（直连 P2P + relay 兜底）
 *   - `console`　：控制台 / 网页端 ↔ 引擎网关会话（/api/ws）
 *   - `link-server`：link-server HTTP 客户端的传输面（条目 5：失败桶 → retry 行、
 *     失败后 60s 内有应答 → transport-recovered 行；风暴聚合承担去重）
 *
 * == 行形状 ==
 *
 * {{{
 * conn-event  layer=<relay|presence|console> dir=<out|in> peer=<host|device|ip> link=<id>
 *             attempt=<n|-> event=<up|down|retry|abort|gaveup|reject> reason=<close-N(phrase)|ping-timeout|<ErrorClass>>
 *             [detail=<短语|毫秒|短消息>] heldMs=<上一段存活|-> backoffMs=<本次退避|->
 * conn-event  … aggregate=true count=N spanMs=M      ← 风暴窗口聚合（不逐条刷屏）
 * conn-summary layer=… peer=… link=… state=… lastInboundAgoMs=<最近入向帧距今> rttMs=<往返时延|->
 *              reconnects=<重连次数|-> dropped=<全局丢弃计数>
 * }}}
 *
 * 设计要点：
 *   - **量有上限**：同一 `(layer,peer,event)` 键在一个 60s 风暴窗（[[StormWindowMs]]）内
 *     只落首行，其余**静默计数**；窗到期（下一条同键事件或 summary sweep）时冲一条
 *     `aggregate=true count=N` 聚合行。键数超 [[MaxTrackedKeys]] 即丢弃并计 `dropped`。
 *   - **可独立单测**：时钟注入；[[decide]] / [[summarySweep]] 返回行文本，不碰 logger。
 *   - **不泄密**：detail 只收短语/毫秒/异常类名级信息（与既有 RelayTunnelDiagnostics
 *     的脱敏口径一致——不收 URL、不收 body、不收凭据形状的串），入行前再过
 *     [[sanitize]]。
 *   - **汇总**：各层以 `noteHeartbeat` 低频推送快照（relay/presence 心跳拍内做 5min
 *     桶判），[[installSummarySweep]] 起一条 5min 守护线程输出 `conn-summary`；
 *     console 会话没有心跳面，其 `lastInboundAgoMs` = 距最近一次 conn-event 的年龄
 *     （up/down 事件即快照刷新——诚实降级，不伪造帧龄）。
 *
 * 注意：本类只做**观测面**，不改变任何重连/判死行为。
 */
final class ConnectionEventLog(clockMs: () => Long, sink: String => Unit = ConnectionEventLog.defaultSink):
  import ConnectionEventLog.*

  private val windows = new ConcurrentHashMap[String, Window]()
  private val snapshots = new ConcurrentHashMap[String, LinkSnapshot]()
  private val dropped = new AtomicLong(0L)
  private val sweepInstalled = new AtomicBoolean(false)
  /** 最近事件环（阶段 0b 诊断查询取数面）：最近**渲染**的 conn-event 行，有界。 */
  private val recent = new java.util.concurrent.ConcurrentLinkedDeque[String]()

  private final class Window(val startMs: Long, val count: Int, val firstMs: Long, val lastMs: Long)
  private final case class LinkSnapshot(
    layer: String,
    peer: String,
    linkId: String,
    state: String,
    lastInboundAgoMs: Long,
    rttMs: Option[Long],
    reconnects: Long,
    atMs: Long
  )

  /**
   * 一次状态变化 → 0..2 行（首行 / 聚合行）。测试面：返回行文本；生产走 [[logEvent]]。
   * get-then-put 的良性竞态在风暴聚合语义下无害（多记一行计数而已）。
   */
  private[shared] def decide(e: ConnectionEvent): Seq[String] =
    val now = clockMs()
    val key = s"${e.layer}|${e.peer}|${e.event}"
    val lines = List.newBuilder[String]
    val prev = windows.get(key)
    if prev == null then
      if windows.size() >= MaxTrackedKeys then dropped.incrementAndGet()
      else
        windows.put(key, new Window(now, 1, now, now))
        lines += render(e)
        rememberSnapshot(e, now)
    else if now - prev.startMs >= StormWindowMs then
      if prev.count > 1 then lines += renderAggregate(e, prev)
      windows.put(key, new Window(now, 1, now, now))
      lines += render(e)
      rememberSnapshot(e, now)
    else windows.put(key, new Window(prev.startMs, prev.count + 1, prev.firstMs, now))
    val out = lines.result()
    out.foreach(rememberRecent) // 阶段 0b：渲染过的行进最近环（静默计数行不进——与日志流一一对应）
    out

  /** 最近环入环（有界：超 [[ConnectionEventLog.RecentMax]] 淘汰最旧）。 */
  private def rememberRecent(line: String): Unit =
    recent.addLast(line)
    while recent.size() > RecentMax do recent.pollFirst()
    ()

  /** 诊断查询面（阶段 0b）：最近 N 条 conn-event 行（旧→新；N 截断尾部）。 */
  def recentLines(max: Int): List[String] =
    val take = math.max(0, max)
    val acc = scala.collection.mutable.ListBuffer.empty[String]
    val it = recent.descendingIterator()
    while it.hasNext && acc.size < take do acc += it.next()
    acc.reverse.toList

  /** 生产入口：decide 后逐行落日志。 */
  def logEvent(e: ConnectionEvent): Unit = decide(e).foreach(sink)

  /** 低频心跳快照（relay/presence 心跳拍 5min 桶判后调用；console 不用）。 */
  def noteHeartbeat(
    layer: String,
    peer: String,
    linkId: String,
    state: String,
    lastInboundAgoMs: Long,
    rttMs: Option[Long],
    reconnects: Long
  ): Unit =
    snapshots.put(
      s"$layer|$peer",
      LinkSnapshot(layer, peer, linkId, state, math.max(0L, lastInboundAgoMs), rttMs, reconnects, clockMs())
    )

  /**
   * 汇总扫一遍：所有已注册链路一行 `conn-summary` + 过期风暴窗的聚合冲刷。
   * 纯读 + 行构造，测试面直接返回行。
   */
  private[shared] def summarySweep(): Seq[String] =
    val now = clockMs()
    val lines = List.newBuilder[String]
    // 过期风暴窗先冲（否则窗口静默积累直到下一条同键事件）
    windows.asScala.foreach { case (key, w) =>
      if now - w.startMs >= StormWindowMs && w.count > 1 then
        val Array(layer, peer, event) = key.split("\\|", 3)
        lines += renderAggregate(
          ConnectionEvent(layer, "-", peer, "-", -1, event, "-", "", -1L, -1L),
          w
        )
        windows.remove(key, w)
    }
    snapshots.values().asScala.foreach { s =>
      val rtt = s.rttMs.filter(_ >= 0L).map(v => s"rttMs=$v").getOrElse("rttMs=-")
      lines += s"conn-summary layer=${s.layer} peer=${s.peer} link=${s.linkId} state=${s.state} " +
        s"lastInboundAgoMs=${now - s.atMs + s.lastInboundAgoMs} $rtt reconnects=${ConnectionEvent.dash(s.reconnects)} " +
        s"dropped=${dropped.get()}"
    }
    lines.result()

  /** 幂等安装 5min 汇总守护线程（多处装配点可安全重复调用）。 */
  def installSummarySweep(dispatcher: cats.effect.std.Dispatcher[IO], intervalSec: Int = SummaryIntervalSec): Unit =
    if sweepInstalled.compareAndSet(false, true) then
      val hb: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r =>
        val t = new Thread(r, "conn-event-summary")
        t.setDaemon(true)
        t
      }
      hb.scheduleAtFixedRate(
        { () =>
          try dispatcher.unsafeRunAndForget(IO(summarySweep().foreach(sink)))
          catch case _: Exception => ()
        },
        intervalSec.toLong,
        intervalSec.toLong,
        TimeUnit.SECONDS
      )

  /** 测试复位（仅 spec 用）。 */
  private[shared] def reset(): Unit =
    windows.clear(); snapshots.clear(); dropped.set(0L); recent.clear()

  private def droppedNow: Long = dropped.get()
  private[shared] def droppedCount: Long = droppedNow

  private def rememberSnapshot(e: ConnectionEvent, now: Long): Unit =
    val key = s"${e.layer}|${e.peer}"
    val prev = snapshots.get(key)
    // 事件对快照的语义：up/down/abort/gaveup 是**状态迁移**（覆盖 state）；retry/reject
    // 是过渡态（不改 state）。rtt/reconnects 只由心跳推送（事件不带测量），保留旧值。
    val stateFlip = e.event == "up" || e.event == "down" || e.event == "abort" || e.event == "gaveup"
    val next =
      if prev == null then
        LinkSnapshot(e.layer, e.peer, e.linkId, if stateFlip then e.event else "unknown", 0L, None, -1L, now)
      else
        prev.copy(linkId = e.linkId, state = if stateFlip then e.event else prev.state, atMs = now)
    snapshots.put(key, next)

  private def render(e: ConnectionEvent): String =
    val base =
      s"conn-event layer=${e.layer} dir=${e.dir} peer=${e.peer} link=${e.linkId} " +
        s"attempt=${ConnectionEvent.dash(e.attempt.toLong)} event=${e.event} reason=${e.reason}"
    val detail = if e.reasonDetail.isEmpty then "" else s" detail=${sanitize(e.reasonDetail)}"
    base + detail +
      s" heldMs=${ConnectionEvent.dash(e.heldMs)} backoffMs=${ConnectionEvent.dash(e.backoffMs)}"

  private def renderAggregate(e: ConnectionEvent, w: Window): String =
    s"conn-event layer=${e.layer} dir=${e.dir} peer=${e.peer} link=${e.linkId} " +
      s"attempt=${ConnectionEvent.dash(e.attempt.toLong)} event=${e.event} reason=${e.reason} " +
      s"aggregate=true count=${w.count} spanMs=${w.lastMs - w.firstMs} " +
      s"heldMs=${ConnectionEvent.dash(e.heldMs)} backoffMs=${ConnectionEvent.dash(e.backoffMs)}"

  private def sanitize(s: String): String =
    val flat = s.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {2,}", " ").trim
    if flat.length > 160 then flat.take(160) + "…" else flat

end ConnectionEventLog

object ConnectionEventLog:

  /** 风暴聚合窗（同一键在此窗内只落首行，其余计数）。 */
  val StormWindowMs: Long = 60_000L

  /** 在册窗口键数上限（超过即丢弃新键并计 dropped）。 */
  val MaxTrackedKeys: Int = 512

  /** 最近事件环容量（阶段 0b 诊断查询取数面；有界内存）。 */
  val RecentMax: Int = 128

  /** 汇总拍间隔（system prop 可覆盖，下限 30s）。 */
  val SummaryIntervalSec: Int = sys.props.getOrElse("nebflow.conn.summaryIntervalSec", "300").toInt.max(30)

  private val defaultSink: String => Unit =
    val logger = nebflow.shared.NebflowLogger.forName("nebflow.conn")
    s => logger.infoSync(s)

  /** 进程级单例（各层接线共用；spec 可 new 独立实例直测）。 */
  private val singleton = new ConnectionEventLog(() => System.currentTimeMillis())
  def current: ConnectionEventLog = singleton

  def stateChange(e: ConnectionEvent): IO[Unit] = IO(singleton.logEvent(e))

  def noteHeartbeat(
    layer: String,
    peer: String,
    linkId: String,
    state: String,
    lastInboundAgoMs: Long,
    rttMs: Option[Long],
    reconnects: Long
  ): IO[Unit] = IO(singleton.noteHeartbeat(layer, peer, linkId, state, lastInboundAgoMs, rttMs, reconnects))

  def installSummarySweep(dispatcher: cats.effect.std.Dispatcher[IO]): IO[Unit] =
    IO(singleton.installSummarySweep(dispatcher))

end ConnectionEventLog

/** conn-event 的一个状态变化（不可变值对象；字段语义见 [[ConnectionEventLog]] scaladoc）。 */
final case class ConnectionEvent(
  layer: String,          // relay | presence | console
  dir: String,            // out | in（本机视角的连接方向）
  peer: String,           // 对端：link-server host / 设备名 / 客户端 ip
  linkId: String,         // 链路/会话 id（设备 id 前缀、connId、隧道 id）
  attempt: Int,           // 重连梯第几次尝试；-1 = 不适用
  event: String,          // up | down | retry | abort | gaveup | reject
  reason: String,         // close-N(短语) | ping-timeout | <ErrorClass> | 决策码
  reasonDetail: String,   // 可空：短语补注 / ping 超时毫秒 / 脱敏短消息
  heldMs: Long,           // 上一段连接存活时长；-1 = 不适用
  backoffMs: Long         // 本次重连退避；-1 = 不适用
)

object ConnectionEvent:
  /** RFC 6455 常见关闭码短语（数值码 → 短语；未知码只落数值）。 */
  val ClosePhrases: Map[Int, String] = Map(
    1000 -> "normal",
    1001 -> "going-away",
    1002 -> "protocol-error",
    1003 -> "unsupported-data",
    1005 -> "no-status",
    1006 -> "abnormal",
    1007 -> "bad-payload",
    1008 -> "policy-violation",
    1009 -> "too-big",
    1010 -> "no-extension",
    1011 -> "server-error",
    1012 -> "service-restart",
    1013 -> "try-again",
    1014 -> "bad-gateway",
    1015 -> "tls-failed"
  )

  def closeReason(code: Int): String =
    ClosePhrases.get(code).map(p => s"close-$code($p)").getOrElse(s"close-$code")

  /** -1（不适用）渲染为 "-"，与既有引擎日志的占位口径一致。 */
  private[shared] def dash(v: Long): String = if v < 0L then "-" else v.toString
