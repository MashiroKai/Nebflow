package nebflow.neblink.portal

import cats.effect.IO
import cats.syntax.all.*
import io.circe.*
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.AtomicJson
import nebflow.shared.{NebflowLogger, PathUtil}

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

/**
 * 台账 #949（2026-10-26 作者微信报，Mac 引擎 stand.log 近 2000 行刷屏）——
 * portal 上行背压的**纯机制件**，供 [[PortalTunnelBridge]] 的
 * `LocalWsListener.offerUp` / `teardown` / `PortalConnection.armLifecycle`
 * 装配：
 *
 *  - [[UplinkFullAlarm]]（面一·同因限频）：同一 requestId 的「inbox full」WARN
 *    只首条 + 每 N 拍（N=[[UplinkFullAlarm.EveryN]]=32 次事件计数）一条，状态
 *    变化（进入满态 / 恢复流动）即报——根治「一行×每秒」。事件驱动计数，零墙钟。
 *  - [[UplinkBackoff]]（面二·拍退避）：capacity-wait 的重试停等按**拍计数翻倍**
 *    （拍 = [[UplinkBackoff.BaseBeatMillis]] 毫秒的停等节拍，与
 *    `RelayFrameSender.PendingRetryMillis` 同拍长），封顶 [[UplinkBackoff.MaxBeats]]
 *    拍；**没有截止时刻、没有放弃时限**——退出只由两个事件驱动：拿到容量、或
 *    周期死亡（注册表摘除事件）。
 *  - [[PortalUplinkDeadLetter]]（面二·宁重勿丢的死信区，#944
 *    `DeviceResultOutbox` 同构）：capacity-wait 期间周期死亡 / 连接收尾时仍在
 *    uplink inbox 里排队的件**不再静默消失**——整帧原文（`PortalWireCodec.encode`
 *    产物，字节面 base64 已在帧内）落盘 `<dataRoot>/portal-uplink-deadletter/`，
 *    带来源（source）与 requestId；relay（重）连上第一刻按入队序补投
 *    （`PortalConnection.armLifecycle` fire-and-forget），成功出队、失败留盘，
 *    at-least-once。
 *
 * == 设计红线（作者 2026-10-26 令）==
 *
 *  - **零墙钟**：本文件没有任何 deadline / 超时判死；一切节奏都是「拍」（固定
 *    节拍的停等）与「事件」（入队成功 / 周期摘除 / 连接收尾）。
 *  - **落盘失败不阻断主路径**：死信写失败只 WARN（簿记面纪律，#944 同款），
 *    调用方的生命周期路径照常走完。
 *  - **有序**：文件名以 `enqueuedAt` 前缀 + id 序排序，drain 严格按入队序补投。
 */
private[neblink] object UplinkBackpressure:

  /** 面一限频 N：同因满态第 1 条报，之后每第 N 次事件报一条。 */
  val FullWarnEveryN: Int = 32

end UplinkBackpressure

/**
 * 同因限频报警器（面一）：一个 ws 周期（requestId）一个实例，单生产者
 * （该周期的本地 listener 回调串行）调用。
 *
 * 状态机：flowing --strike--> full（episode+1，第 1 条即报）
 *         full --strike--> full（每第 N 条报一条，其余 suppressed++）
 *         full --recovered--> flowing（状态变化即报，带 suppressed 读数）
 *
 * 所有计数纯事件驱动（strike / recovered 调用次数），零 wall-clock。
 */
private[neblink] final class UplinkFullAlarm(val requestId: String, everyN: Int = UplinkBackpressure.FullWarnEveryN):

  private val inFull = new AtomicBoolean(false)
  private val strikes = new AtomicLong(0L)
  private val episodes = new AtomicLong(0L)
  private val suppressed = new AtomicLong(0L)

  /** 当前满态累计 strike 数（等容量期间经历的事件读数）。 */
  def strikeCount: Long = strikes.get()

  /**
   * 一次「inbox 满」事件。返回 Some(line) = 这一条必须上 WARN（首条 / 每 N 条 /
   * 状态变化进入满态），None = 被限频吞掉（只累计 suppressed）。
   *
   * @param depth     当前 inbox 深度读数（积压件数）
   * @param capacity  inbox 容量
   * @param itemBytes 触发本条的帧 payload 字节读数（0 = 非帧件）
   */
  def strike(depth: Int, capacity: Int, itemBytes: Long): Option[String] =
    val entered = !inFull.getAndSet(true) // flowing → full：状态变化，即报
    val n = strikes.incrementAndGet()
    if entered then
      episodes.incrementAndGet()
      Some(fullLine(n, depth, capacity, itemBytes))
    else if n % everyN == 0 then Some(fullLine(n, depth, capacity, itemBytes))
    else
      suppressed.incrementAndGet()
      None
  end strike

  private def fullLine(n: Long, depth: Int, capacity: Int, itemBytes: Long): String =
    s"portal uplink inbox full: requestId=$requestId — capacity-wait (item QUEUED, NOT dropped) " +
      s"strike=$n episode=${episodes.get()} depth=$depth/$capacity " +
      s"lastItemBytes=$itemBytes suppressed=${suppressed.get()} " +
      "(relay slower than the local peer; beat backoff active — ledger #949)"

  /**
   * 状态变化 full → flowing（拿到容量恢复流动）：每个满态回合恰一条恢复读数，
   * 然后清回合计数。
   */
  def recovered(): Option[String] =
    if inFull.getAndSet(false) then
      val n = strikes.getAndSet(0)
      val sup = suppressed.getAndSet(0)
      Some(
        s"portal uplink inbox full recovered: requestId=$requestId — episode=${episodes.get()} ended " +
          s"after $n full strikes (suppressed=$sup); uplink flowing again"
      )
    else None
  end recovered

end UplinkFullAlarm

/**
 * 面二·拍退避（纯函数 + 停等）：第 r 轮停等 `min(2^(r-1), MaxBeats)` 个拍
 * （1 拍 = [[BaseBeatMillis]] 毫秒，与 `RelayFrameSender.PendingRetryMillis`
 * 同拍长——同一 socket 面统一的节拍单位）。**纯拍计数，无截止时刻**：调用方
 * 退出循环只看「拿到容量 / 周期死亡」两个事件，不看时钟。
 */
private[neblink] object UplinkBackoff:

  /** 一拍的停等毫秒数（事件节拍单位，非超时——没有任何放弃语义）。 */
  val BaseBeatMillis: Long = 25L

  /** 拍数封顶：第 r 轮起不再翻倍（16 拍 = 400ms 顶，保住 selector 线程让位）。 */
  val MaxBeats: Int = 16

  /** 第 r 轮的停等拍数：1,2,4,8,16,16,16,…（翻倍 + 封顶）。 */
  def beatsFor(round: Int): Int =
    if round <= 1 then 1 else math.min(1 << (round - 1), MaxBeats)

  def parkMillisFor(round: Int): Long = beatsFor(round) * BaseBeatMillis

  /** 停等一拍（可中断；中断只恢复标志位，不抛——listener 线程纪律）。 */
  def park(round: Int): Unit =
    try Thread.sleep(parkMillisFor(round))
    catch case _: InterruptedException => Thread.currentThread().interrupt()

end UplinkBackoff

/**
 * portal 上行死信区（面二·「宁重勿丢」的持久半边，#944 `DeviceResultOutbox`
 * 同构）：**确需丢弃**的 uplink 件——capacity-wait 期间周期死亡、或连接收尾时
 * 仍在 inbox 排队——整帧原文落盘 `<dataRoot>/portal-uplink-deadletter/`，带
 * 来源（source）与 requestId，relay（重）连上第一刻按入队序补投，永不静默消失。
 *
 * 语义 = at-least-once：重投可能重复（对端会话已死则由 ingress 丢弃），但件
 * 绝不在本机无声蒸发；投递成功才删、失败/异常件留盘等下一轮（重连 / 下一次
 * boot）。
 *
 * 存储：`<dir>/<enqueuedAt>-<safeId(id)>.json`，一条一件，AtomicJson 整写。
 * **零墙钟**：无 TTL、不按时间判失败；条目只在补投成功后被删。
 */
object PortalUplinkDeadLetter:

  private val logger = NebflowLogger.forName("nebflow.neblink.relay")

  /** 件来源（审计读数）：capacity-wait 中周期死亡 / 连接收尾时仍有积压。 */
  val SourceWaitCycleDeath: String = "uplink-wait-cycle-death"
  val SourceTeardown: String = "teardown-connection-end"

  /** 一件死信。`id` = 幂等键（`<seq>-<requestId>`）。 */
  final case class Entry(
    id: String,
    requestId: String,
    source: String,
    /** open_result | ws_frame | ws_data_frame | relay_close（`PortalWireCodec` 族名）。 */
    kind: String,
    /** 整帧上行原文（`PortalWireCodec.encode` 产物）——重投直接 `send`。 */
    frameText: String,
    /** 帧 payload 字节读数（ws_frame = data 字节；控制件 = 0）。 */
    bytes: Long,
    /** 为什么进死信（人类可读，随件留档）。 */
    reason: String,
    enqueuedAt: Long,
    attempts: Int = 0,
    nextRetryAt: Long = 0L,
    /**
     * 周期实例标识（`WsCycle.uid`；空串 = 旧版本写下的件 / 调用方未提供）。
     * 去重键 = (cycleId, SHA-256(frameText))：跨周期的同帧是两个独立事件，各留一件；
     * 同周期内同帧仍去重（作者裁定 2026-12-05，plan §8.5）。
     */
    cycleId: String = ""
  )

  object Entry:

    given Encoder[Entry] = Encoder.instance { e =>
      Json.obj(
        "id" -> e.id.asJson,
        "requestId" -> e.requestId.asJson,
        "source" -> e.source.asJson,
        "kind" -> e.kind.asJson,
        "frameText" -> e.frameText.asJson,
        "bytes" -> e.bytes.asJson,
        "reason" -> e.reason.asJson,
        "enqueuedAt" -> e.enqueuedAt.asJson,
        "attempts" -> e.attempts.asJson,
        "nextRetryAt" -> e.nextRetryAt.asJson,
        "cycleId" -> e.cycleId.asJson
      )
    }

    given Decoder[Entry] = Decoder.instance { c =>
      for
        id <- c.downField("id").as[String]
        requestId <- c.downField("requestId").as[String]
        source <- c.downField("source").as[String]
        kind <- c.downField("kind").as[String]
        frameText <- c.downField("frameText").as[String]
        bytes <- c.downField("bytes").as[Long]
        reason <- c.downField("reason").as[String]
        enqueuedAt <- c.downField("enqueuedAt").as[Long]
        attempts <- c.downField("attempts").as[Option[Int]]
        nextRetryAt <- c.downField("nextRetryAt").as[Option[Long]]
        cycleId <- c.downField("cycleId").as[Option[String]]
      yield Entry(
        id,
        requestId,
        source,
        kind,
        frameText,
        bytes,
        reason,
        enqueuedAt,
        attempts.getOrElse(0),
        nextRetryAt.getOrElse(0L),
        cycleId.getOrElse("")
      )
    }
  end Entry

  /** 连续重放失败上限（默认 5 次，env `NEBLINK_DEADLETTER_MAX_ATTEMPTS` 可覆写，最小 1）。 */
  val DefaultMaxAttempts: Int =
    val raw = sys.env.get("NEBLINK_DEADLETTER_MAX_ATTEMPTS").map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)
    math.max(1, raw.getOrElse(5))

  /** 指数退避基数与封顶（默认 2s 起跳，2/4/8/16/32s，封顶 60s）。 */
  val DefaultRetryBaseMs: Long = 2000L
  val DefaultRetryCapMs: Long = 60000L

  private[neblink] def retryBackoffMs(attempt: Int, baseMs: Long, capMs: Long): Long =
    if baseMs <= 0L || capMs <= 0L || attempt <= 0 then 0L
    else
      val shift = math.min(attempt - 1, 20)
      val raw =
        if baseMs > (capMs >> shift) then capMs
        else baseMs << shift
      math.min(capMs, raw)

  private def dir: os.Path = PathUtil.dataRoot / "portal-uplink-deadletter"

  /** id 安全（作文件名尾）：非白名单字符一律替换，防路径穿越。 */
  private def safeId(id: String): String =
    val cleaned = id.map(c => if c.isLetterOrDigit || c == '-' || c == '.' || c == '_' then c else '_')
    if cleaned.nonEmpty then cleaned.take(120) else "anon"

  private def fileOf(e: Entry): os.Path = dir / s"${e.enqueuedAt}-${safeId(e.id)}.json"

  private val seq = new AtomicLong(0L)

  private val queuedFrameHashes = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()

  private def frameDedupKey(frameText: String): String =
    val md = java.security.MessageDigest.getInstance("SHA-256")
    md.digest(frameText.getBytes(java.nio.charset.StandardCharsets.UTF_8)).map("%02x".format(_)).mkString

  /**
   * 去重键 = (周期实例, 帧原文)。跨周期的同一条帧是两个独立事件，必须各留一件；
   * 同周期内同帧重复入队仍去重（防重复刷屏的原语义）。`cycleId` 为空（旧件 / 调用方
   * 未提供周期维度）时退化为只按帧原文去重，与改前行为一致。
   */
  private def deadLetterKey(cycleId: String, frameText: String): String =
    val h = frameDedupKey(frameText)
    if cycleId.isEmpty then h else s"$cycleId|$h"

  /**
   * 落盘一件（同步核心，listener / teardown 线程纪律）。写失败只 WARN 绝不抛
   * （簿记挂掉不拖垮生命周期路径）。**永不抛** = 死信语义的底线：件进不了盘
   * 也要给调用方一个如实的 WARN 读数。
   * 同帧去重：若相同 frameText 已在死信队列中，跳过双写。
   *
   * `cycleId` = **周期实例**标识（`WsCycle.uid`；空串 = 调用方未提供，退化到只按帧原文
   * 去重，兼容既有测试直调）。上行帧原文里带着 `requestId`，所以同一 requestId 的两个
   * 不同周期会产出**逐字节相同**的帧原文——`requestId` 不能代替周期实例维度。
   */
  def enqueueSync(
    requestId: String,
    source: String,
    kind: String,
    frameText: String,
    bytes: Long,
    reason: String,
    cycleId: String = ""
  ): Unit =
    val dedupKey = deadLetterKey(cycleId, frameText)
    if !queuedFrameHashes.add(dedupKey) then
      logger.debugSync(
        s"portal uplink dead-letter: duplicate frame skipped cycle=$cycleId requestId=$requestId kind=$kind " +
          s"bytes=$bytes source=$source"
      )
    else
      val e = Entry(
        // seq 零填充 20 位：文件名/id 的字典序 == 数值序 == 入队序（同毫秒批内
        // 也不因 9→10 进位翻序——补投按序是本区的文档化不变量）。
        id = f"${seq.incrementAndGet()}%020d-$requestId",
        requestId = requestId,
        source = source,
        kind = kind,
        frameText = frameText,
        bytes = bytes,
        reason = reason,
        enqueuedAt = System.currentTimeMillis(),
        cycleId = cycleId
      )
      try
        if !os.exists(dir) then os.makeDir.all(dir)
        AtomicJson.writeSync(fileOf(e), e.asJson.noSpaces)
        PortalRelayMetrics.recordDeadLetterEnqueued(bytes)
        logger.warnSync(
          s"portal uplink dead-letter: cycle=$cycleId requestId=$requestId kind=$kind bytes=$bytes source=$source " +
            s"file=${fileOf(e).last} — item preserved for in-order replay (ledger #949)"
        )
      catch
        case t: Throwable =>
          queuedFrameHashes.remove(dedupKey)
          logger.warnSync(
            s"portal uplink dead-letter WRITE FAILED: cycle=$cycleId requestId=$requestId kind=$kind bytes=$bytes " +
              s"source=$reason ${Option(t.getMessage).getOrElse(t.getClass.getSimpleName)} — item could not be preserved"
          )
    end if
  end enqueueSync

  /** 全量待补投件（按入队序；坏文件跳过并 WARN——簿记坏件不阻断其余补投）。 */
  def pending: IO[List[Entry]] = IO.blocking(pendingSync())

  private def pendingSync(): List[Entry] =
    try
      if !os.exists(dir) then Nil
      else
        os.list(dir)
          .filter(_.ext == "json")
          .toList
          .flatMap { p =>
            decode[Entry](os.read(p)) match
              case Right(e) => Some(e)
              case Left(err) =>
                logger.warnSync(s"PortalUplinkDeadLetter: unreadable entry ${p.last} skipped (${err.getMessage})")
                None
          }
          .sortBy(e => (e.enqueuedAt, e.id))
    catch
      case t: Throwable =>
        logger.warnSync(s"PortalUplinkDeadLetter: pending scan failed (${t.getMessage}) — treated as empty")
        Nil

  /** 补投成功 ⇒ 删除该件（幂等：不存在即 no-op）。 */
  def delivered(id: String): IO[Unit] =
    IO.blocking {
      pendingSync()
        .filter(_.id == id)
        .foreach { e =>
          queuedFrameHashes.remove(deadLetterKey(e.cycleId, e.frameText))
          if os.exists(fileOf(e)) then os.remove(fileOf(e))
        }
    }.void
      .handleErrorWith(e => logger.warn(s"PortalUplinkDeadLetter.delivered failed for id=$id: ${e.getMessage}").void)

  /** 记一次补投失败：达到上限则丢弃并 WARN 告知消费端；否则递增 attempts 并写指数退避时刻。 */
  private def recordFailureOrDrop(
    e: Entry,
    errMsg: String,
    nowMs: Long,
    maxAttempts: Int,
    retryBaseMs: Long,
    retryCapMs: Long
  ): IO[Boolean] =
    val nextAttempts = e.attempts + 1
    if nextAttempts >= math.max(1, maxAttempts) then
      IO.blocking {
        queuedFrameHashes.remove(deadLetterKey(e.cycleId, e.frameText))
        if os.exists(fileOf(e)) then os.remove(fileOf(e))
        PortalRelayMetrics.recordDeadLetterDroppedMaxAttempts()
        logger.warnSync(
          s"portal uplink dead-letter DROPPED after $nextAttempts failed attempts: " +
            s"id=${e.id} requestId=${e.requestId} kind=${e.kind} bytes=${e.bytes} " +
            s"lastErr=$errMsg — upper layer / consumer should re-fetch"
        )
        true
      }.handleErrorWith(err =>
        logger.warn(s"PortalUplinkDeadLetter: drop failed for ${e.id}: ${err.getMessage}").as(false)
      )
    else
      val delayMs = retryBackoffMs(nextAttempts, retryBaseMs, retryCapMs)
      val nextAt = nowMs + delayMs
      IO.blocking {
        val updated = e.copy(attempts = nextAttempts, nextRetryAt = nextAt)
        AtomicJson.writeSync(fileOf(updated), updated.asJson.noSpaces)
        PortalRelayMetrics.recordDeadLetterReplayFailed()
        false
      }.handleErrorWith(err =>
        logger.warn(s"PortalUplinkDeadLetter: attempt counter write failed for ${e.id}: ${err.getMessage}").as(false)
      )

  /** 补投结果读数。 */
  final case class DrainReport(
    replayed: List[String] = Nil,
    kept: List[(String, String)] = Nil,
    dropped: List[(String, String)] = Nil
  )

  /**
   * 按入队序补投全量死信。`send` = 实际上行腿（当前连接的
   * `RelayFrameSender.send(entry.frameText)` 注入，便于 spec 用纯桩驱动）。
   * **任一成功即出队**；失败的按指数退避留盘，连续失败达 `DefaultMaxAttempts` 次后丢弃。
   */
  def drain(send: Entry => IO[Unit]): IO[DrainReport] =
    drainBatched(batchSize = Int.MaxValue, batchPause = scala.concurrent.duration.Duration.Zero)(send)

  private def selectWithinQuota(entries: List[Entry], maxEntries: Int, maxBytes: Long): List[Entry] =
    val capEntries = math.max(1, maxEntries)
    val capBytes = math.max(1L, maxBytes)
    val out = scala.collection.mutable.ListBuffer.empty[Entry]
    var bytesAcc = 0L
    val it = entries.iterator
    var stop = false
    while it.hasNext && !stop do
      val e = it.next()
      val eb = math.max(0L, e.bytes)
      if out.size >= capEntries || (out.nonEmpty && bytesAcc + eb > capBytes) then stop = true
      else
        out += e
        bytesAcc += eb
    out.toList

  private def isStallFailure(t: Throwable): Boolean =
    t match
      case _: TimeoutException => true
      case other =>
        Option(other.getCause).exists {
          case _: TimeoutException => true
          case _ => false
        }

  /**
   * 按入队序分批节流补投死信（防重连首拍自激 + 退避 + 毒丸上限 + 停顿熔断）：
   *  - 跳过尚在指数退避窗（`nextRetryAt > nowMs()`）的条目，不阻塞后续健康件；
   *  - 单连接最多补投 `maxEntries` 条 / `maxBytes` 字节；
   *  - 遇到写停顿（`TimeoutException`）且 `stopOnStall=true` 时立即中止本轮重放，不再向拥堵链路继续塞帧；
   *  - 连续失败达 `maxAttempts` 次后自动丢弃并打 WARN，终结 22 秒死循环。
   */
  def drainBatched(
    batchSize: Int,
    batchPause: scala.concurrent.duration.FiniteDuration,
    maxEntries: Int = Int.MaxValue,
    maxBytes: Long = Long.MaxValue,
    maxAttempts: Int = DefaultMaxAttempts,
    retryBaseMs: Long = DefaultRetryBaseMs,
    retryCapMs: Long = DefaultRetryCapMs,
    nowMs: () => Long = () => System.currentTimeMillis(),
    stopOnStall: Boolean = true
  )(
    send: Entry => IO[Unit]
  ): IO[DrainReport] =
    pending.flatMap { entries =>
      val currentNow = nowMs()
      val seenFrames = scala.collection.mutable.HashSet.empty[String]
      val (unique, dups) = entries.partition(e => seenFrames.add(e.frameText))
      val cleanupDups =
        if dups.isEmpty then IO.unit
        else IO.blocking(dups.foreach(d => if os.exists(fileOf(d)) then os.remove(fileOf(d))))
      val ready = unique.filter(e => e.nextRetryAt <= currentNow)
      val eligible = selectWithinQuota(ready, maxEntries, maxBytes)
      val batches = eligible.grouped(math.max(1, batchSize)).toList

      def runBatches(rest: List[(List[Entry], Int)], report: DrainReport): IO[DrainReport] =
        rest match
          case Nil => IO.pure(report)
          case (batch, idx) :: tail =>
            val pause =
              if idx > 0 && batchPause > scala.concurrent.duration.Duration.Zero then IO.sleep(batchPause)
              else IO.unit
            pause *> runBatch(batch, report).flatMap { case (nextReport, stalled) =>
              if stalled && stopOnStall then IO.pure(nextReport)
              else runBatches(tail, nextReport)
            }

      def runBatch(rest: List[Entry], report: DrainReport): IO[(DrainReport, Boolean)] =
        rest match
          case Nil => IO.pure((report, false))
          case e :: tail =>
            send(e).attempt.flatMap {
              case Right(_) =>
                PortalRelayMetrics.recordDeadLetterReplayed()
                delivered(e.id) *> runBatch(tail, report.copy(replayed = report.replayed :+ e.id))
              case Left(t) =>
                val errMsg = Option(t.getMessage).getOrElse(t.getClass.getSimpleName)
                val stalled = isStallFailure(t)
                recordFailureOrDrop(e, errMsg, nowMs(), maxAttempts, retryBaseMs, retryCapMs).flatMap { droppedNow =>
                  val updated =
                    if droppedNow then report.copy(dropped = report.dropped :+ (e.id, errMsg))
                    else report.copy(kept = report.kept :+ (e.id, errMsg))
                  if stalled && stopOnStall then IO.pure((updated, true))
                  else runBatch(tail, updated)
                }
            }

      cleanupDups *> runBatches(batches.zipWithIndex, DrainReport())
    }

  /** 清空（运维/spec 用；正常路径绝不调用——零删除纪律）。 */
  def clear(): IO[Unit] =
    IO.blocking {
      queuedFrameHashes.clear()
      if os.exists(dir) then os.remove.all(dir)
    }.void
      .handleErrorWith(e => logger.warn(s"PortalUplinkDeadLetter.clear failed: ${e.getMessage}").void)

end PortalUplinkDeadLetter

/**
 * Portal 上行与中继隧道可观测指标（2026-12-04 大帧写停顿诊断与回归监控）：
 * 全部采用无锁原子计数，供断连摘要日志与诊断端点直接读取，一眼识别是否进入
 * 「大帧写停顿 → 死信重放 → 短命断连」循环。
 */
private[neblink] object PortalRelayMetrics:

  private val deadLetterEnqueued = new AtomicLong(0L)
  private val deadLetterReplayed = new AtomicLong(0L)
  private val deadLetterReplayFailed = new AtomicLong(0L)
  private val deadLetterDroppedMaxAttempts = new AtomicLong(0L)
  private val writeStallEvents = new AtomicLong(0L)
  private val lastWriteStallAtMs = new AtomicLong(0L)
  private val uplinkBackpressureEvents = new AtomicLong(0L)
  private val uplinkCoalescedFrames = new AtomicLong(0L)
  private val shortDisconnects = new AtomicLong(0L)
  private val lastTunnelLifetimeMs = new AtomicLong(0L)

  // 帧大小分布桶：<1KB / 1-16KB / 16-64KB / 64-256KB / >256KB
  private val frameBucketLt1K = new AtomicLong(0L)
  private val frameBucket1KTo16K = new AtomicLong(0L)
  private val frameBucket16KTo64K = new AtomicLong(0L)
  private val frameBucket64KTo256K = new AtomicLong(0L)
  private val frameBucketGt256K = new AtomicLong(0L)

  def recordFrameChars(chars: Int): Unit =
    if chars < 1024 then frameBucketLt1K.incrementAndGet()
    else if chars <= 16 * 1024 then frameBucket1KTo16K.incrementAndGet()
    else if chars <= 64 * 1024 then frameBucket16KTo64K.incrementAndGet()
    else if chars <= 256 * 1024 then frameBucket64KTo256K.incrementAndGet()
    else frameBucketGt256K.incrementAndGet()
    ()

  def recordWriteStall(nowMs: Long = System.currentTimeMillis()): Unit =
    writeStallEvents.incrementAndGet()
    lastWriteStallAtMs.set(nowMs)

  def lastWriteStallAt: Long = lastWriteStallAtMs.get()
  def writeStallCount: Long = writeStallEvents.get()

  def recordDeadLetterEnqueued(bytes: Long): Unit =
    deadLetterEnqueued.incrementAndGet()
    ()

  def recordDeadLetterReplayed(): Unit =
    deadLetterReplayed.incrementAndGet()
    ()

  def recordDeadLetterReplayFailed(): Unit =
    deadLetterReplayFailed.incrementAndGet()
    ()

  def recordDeadLetterDroppedMaxAttempts(): Unit =
    deadLetterDroppedMaxAttempts.incrementAndGet()
    ()

  def recordUplinkBackpressure(): Unit =
    uplinkBackpressureEvents.incrementAndGet()
    ()

  def recordUplinkCoalesced(): Unit =
    uplinkCoalescedFrames.incrementAndGet()
    ()

  def recordTunnelDisconnect(lifetimeMs: Long): Unit =
    lastTunnelLifetimeMs.set(lifetimeMs)
    if lifetimeMs <= 30000L then shortDisconnects.incrementAndGet()
    ()

  def deadLetterDroppedCount: Long = deadLetterDroppedMaxAttempts.get()

  /**
   * 阶段 3（切片尺寸自适应，2026-12-05）：死信**入队**累计量——自适应控制器的
   * 「链路反复撕连」尾部信号（[[nebflow.neblink.portal.WsShardAdaptive]] 只读）。
   */
  def deadLetterEnqueuedCount: Long = deadLetterEnqueued.get()

  def deadLetterReplayedCount: Long = deadLetterReplayed.get()
  def deadLetterReplayFailedCount: Long = deadLetterReplayFailed.get()
  def uplinkCoalescedCount: Long = uplinkCoalescedFrames.get()
  def shortDisconnectCount: Long = shortDisconnects.get()

  def snapshotSummary(pendingDeadLetters: Int = -1): String =
    val pendingPart = if pendingDeadLetters >= 0 then s"dlPending=$pendingDeadLetters " else ""
    s"${pendingPart}dlEnqueued=${deadLetterEnqueued.get()} dlReplayed=${deadLetterReplayed.get()} " +
      s"dlFailed=${deadLetterReplayFailed.get()} dlDropped=${deadLetterDroppedMaxAttempts.get()} " +
      s"writeStalls=${writeStallEvents.get()} shortDisc=${shortDisconnects.get()} " +
      s"lastLifeMs=${lastTunnelLifetimeMs.get()} bp=${uplinkBackpressureEvents.get()} " +
      s"coalesced=${uplinkCoalescedFrames.get()} " +
      s"frameBuckets=[<1K:${frameBucketLt1K.get()},1-16K:${frameBucket1KTo16K.get()}," +
      s"16-64K:${frameBucket16KTo64K.get()},64-256K:${frameBucket64KTo256K.get()},>256K:${frameBucketGt256K.get()}]"

end PortalRelayMetrics
