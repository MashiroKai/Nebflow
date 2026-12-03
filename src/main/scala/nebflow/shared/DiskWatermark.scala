package nebflow.shared

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*

import java.util.concurrent.atomic.AtomicReference

/**
 * 磁盘 A 档水位闸（宿主保护第二期 · 方案稿 4.4；作者裁定 12-02 01:58 逐字
 * 「对，按这个落地（推荐）」——含「磁盘档位 A 先行属第二期」。**B 档（硬配额与
 * 清理，会删用户数据）作者未裁，本闸零清理逻辑。**）
 *
 * == 定义（方案稿 4.4 A 行逐字） ==
 *
 * 启动与周期（60 秒）读数据根可用空间；低于水位（缺省 2 GiB 或 5%，取大者）
 * ⇒ WARN 日志 + health 面暴露 + 暂停非必要写入（新附件上传落盘）；已有写入不受
 * 影响；无清理逻辑。回滚 = 水位键调 0＝关闸。
 *
 * == 与第一期堆转储水位判断的同源（任务书「一个探测口径、一个配置键」） ==
 *
 *   - **一个探测口径**：可用空间探测单点 = [[DiskWatermark.freeBytes]]
 *     （`File.getUsableSpace`，读不到 = `None`）；第一期的
 *     `nebflow.cli.JvmHeapPlan.freeDiskBytes` 自本批起**委托本单点**（判据逐字节不变，
 *     只收口实现）。
 *   - **一个配置键**：`disk.watermarkGb`（0＝关闸；缺省 auto = max(2 GiB, 5% 总容量)），
 *     落数据根 stand.json `disk` 节（与 `jvm.*` 同风格）。
 *
 * == 边界（如实登记） ==
 *
 *   - OOM 堆转储的「暂停」由第一期的**拼装期水位闸**承担（`free > 2×heap`，探测失败
 *     fail-open）：拼装时盘已低 ⇒ 转储形参本就不落。运行期新转低的盘无法撤回已在飞
 *     进程的 `-XX:+HeapDumpOnOutOfMemoryError`（JVM 形参 spawn 时定死）——A 档对该窗
 *     的覆盖 = 60 秒 WARN + health 面可见，登记为已知边界。
 *   - 探测失败（`freeBytes = None`）⇒ **fail-open 放行**（与第一期转储闸同口径：
 *     缺数据不阻断写入，只在有读数且确低时拦）。
 *   - 写闸只拦**新**上传：`FriendService.uploadStreamChecked` 暂存之前整单拒（结构化
 *     可读拒因 `disk_watermark_low`），**绝不**把上传体攒在内存里等（任务书红线：
 *     不许把磁盘问题变成内存问题）。
 *
 * == 自愈 ==
 *
 * 写闸读面（[[uploadsAllowed]]）在状态过期（> [[StaleAfterMs]]）时**就地重探测**
 * ——60 秒循环腿若死，闸也不会拿陈旧态永拦/永放（防「永远在低水位态」的静默故障，
 * 与风暴总闸 health 可见性同一治理思路）。
 */
final class DiskWatermark(clockMs: () => Long, probeDir: Option[os.Path]):
  import DiskWatermark.*

  private val state = new AtomicReference[State](State.initial)

  /**
   * 一拍评估（纯状态转移；注入全部输入，spec 直测）：算水位 → 判低 → 维护
   * `lowSinceMs`（低态起点；低态持续保持、恢复清空）。探测失败（None）= 不判低
   * （fail-open，边界见类头）。
   */
  def evaluate(
    cfgGb: Option[Double],
    totalBytes: Option[Long],
    freeBytes: Option[Long],
    nowMs: Long = clockMs()
  ): State =
    val wm = DiskWatermark.watermarkBytes(cfgGb, totalBytes)
    val lowNow = wm.exists(w => freeBytes.exists(f => DiskWatermark.isLow(f, w)))
    val prev = state.get
    val next = State(
      low = lowNow,
      watermarkBytes = wm,
      freeBytes = freeBytes,
      totalBytes = totalBytes,
      checkedAtMs = nowMs,
      lowSinceMs = if lowNow then prev.lowSinceMs.orElse(Some(nowMs)) else None
    )
    state.set(next)
    next

  /** 当前态快照（health 面取数）。 */
  def stateSnapshot: State = state.get

  /** 是否处于低水位（60 秒拍与写闸共用同一读数）。 */
  def low: Boolean = refreshIfStale().low

  /**
   * 写闸读面：低水位 ⇒ false（拒**新**附件上传落盘）；健康 / 关闸 / 探测失败 ⇒ true。
   * 状态过期时就地重探测（自愈，见类头）。
   */
  def uploadsAllowed: Boolean = !refreshIfStale().low

  /** health 面载荷（`GET /api/health/disk`；新端点新键，不碰既有 /api/health 键族）。 */
  def snapshotJson: Json =
    val s = refreshIfStale()
    Json.obj(
      "gate" -> "disk-watermark".asJson,
      "enabled" -> s.watermarkBytes.isDefined.asJson,
      "watermarkBytes" -> s.watermarkBytes.asJson,
      "freeBytes" -> s.freeBytes.asJson,
      "totalBytes" -> s.totalBytes.asJson,
      "low" -> s.low.asJson,
      "lowSinceMs" -> s.lowSinceMs.asJson,
      "checkedAtMs" -> s.checkedAtMs.asJson,
      "uploadGate" -> (if s.low then "paused" else "open").asJson
    )

  /** 过期自愈：状态比 [[StaleAfterMs]] 旧且有探测目录 ⇒ 就地重评估后再答。 */
  private def refreshIfStale(): State =
    val s = state.get
    probeDir match
      case Some(dir) if clockMs() - s.checkedAtMs > StaleAfterMs =>
        val cfg = DiskWatermark.watermarkGbFromConfig(Config.readConfigJson())
        evaluate(cfg, DiskWatermark.totalBytes(dir), DiskWatermark.freeBytes(dir))
      case _ => s

end DiskWatermark

object DiskWatermark:

  /** 一拍评估的完整态（health 面载荷 + 低态起点）。 */
  final case class State(
    low: Boolean,
    watermarkBytes: Option[Long],
    freeBytes: Option[Long],
    totalBytes: Option[Long],
    checkedAtMs: Long,
    lowSinceMs: Option[Long]
  )

  object State:
    /** 初始态 = 未评估：不判低、全放行（闸缺席语义，绝不拦正常写入）。 */
    val initial: State = State(low = false, None, None, None, checkedAtMs = 0L, lowSinceMs = None)

  /** 缺省水位下限（方案稿 4.5 表：`disk.watermarkGb` 缺省 `2`）。 */
  val DefaultWatermarkGb: Double = 2.0

  /** 缺省的另一腿：总容量的 5%（取大者）。 */
  val AutoTotalFraction: Double = 0.05

  /** 配置节与键（stand.json `disk.watermarkGb`；与 `jvm.*` 同风格）。 */
  val ConfigSection = "disk"
  val KeyWatermarkGb = "watermarkGb"

  /** 60 秒周期拍的过期自愈阈值（拍间隔的 2 倍：拍腿死了闸也不拿陈旧态作答）。 */
  val StaleAfterMs: Long = 120_000L

  /**
   * 水位字节算式（纯）：显式值 > auto（max(2 GiB, 5% 总容量)）；总容量不可知时
   * auto 回落 2 GiB。**0 = 关闸**（方案稿回滚口径）；负 / NaN / 无穷 = 未配置
   * （走 auto——非法值绝不静默放大或关闭闸）。
   */
  def watermarkBytes(cfgGb: Option[Double], totalBytes: Option[Long]): Option[Long] =
    cfgGb match
      case Some(gb) if gb == 0.0 => None
      case Some(gb) if gb.isFinite && gb > 0.0 => Some(math.max(1L, math.round(gb * GiB.toDouble)))
      case _ =>
        val floor = math.round(DefaultWatermarkGb * GiB.toDouble)
        val fivePct = totalBytes.map(t => math.round(t.toDouble * AutoTotalFraction))
        Some(fivePct.map(v => math.max(floor, v)).getOrElse(floor))

  /** 判低（含等号：free ≤ watermark）。 */
  def isLow(free: Long, watermark: Long): Boolean = free <= watermark

  /** 配置 `disk.watermarkGb` 容错读：缺节 / 非数 = None；0 与负数**原样带回**（语义在上层）。 */
  def watermarkGbFromConfig(json: Option[Json]): Option[Double] =
    for
      root <- json
      v <- root.hcursor.downField(ConfigSection).downField(KeyWatermarkGb).focus.flatMap(_.asNumber)
      d <- v.toBigDecimal.map(_.toDouble)
    yield d

  /**
   * 可用空间探测**单点**（第一期堆转储水位判断同源口径）：`File.getUsableSpace`，
   * 读不到 / 非正 = `None`。`nebflow.cli.JvmHeapPlan.freeDiskBytes` 自第二期起委托本点。
   */
  def freeBytes(dir: os.Path): Option[Long] =
    try Option(new java.io.File(dir.toString).getUsableSpace).filter(_ > 0)
    catch case _: Throwable => None

  /** 总容量探测（auto 档 5% 腿的输入；读不到 = None ⇒ auto 回落 2 GiB）。 */
  def totalBytes(dir: os.Path): Option[Long] =
    try Option(new java.io.File(dir.toString).getTotalSpace).filter(_ > 0)
    catch case _: Throwable => None

  private val GiB: Long = 1024L * 1024L * 1024L

  /** 进程级单例（60 秒拍装配点 / 写闸读面共用；探测目录 = 数据根）。 */
  lazy val current: DiskWatermark = new DiskWatermark(() => System.currentTimeMillis(), Some(PathUtil.dataRoot))

  // ── 60 秒周期拍（方案稿 4.4 A 行「启动与周期（60 秒）读数据根可用空间」）────────

  private val logger = NebflowLogger.forName("nebflow.shared.disk-watermark")

  /**
   * 一拍探测 + 迁移日志：进入低态 WARN（点名写闸后果 + 关闸回滚键）、恢复 INFO、
   * 持续低态每 10 分钟重申一行（可见性不断流，又不逐拍刷屏）。探测失败 = fail-open
   * 不判低，但**保留一行** INFO（防「探测腿死了闸就静默」）。
   */
  @volatile private var beatCount: Long = 0L

  def beat(): IO[Unit] =
    IO {
      val dir = PathUtil.dataRoot
      val cfg = watermarkGbFromConfig(Config.readConfigJson())
      val prev = current.stateSnapshot
      val next = current.evaluate(cfg, totalBytes(dir), freeBytes(dir))
      beatCount += 1L
      def fmtGb(b: Option[Long]): String = b.map(v => f"${v / (1024.0 * 1024 * 1024)}%.1fG").getOrElse("?")
      (prev.low, next.low) match
        case (false, true) =>
          logger.warn(
            s"[disk-watermark] data root BELOW watermark: free=${fmtGb(next.freeBytes)} ≤ " +
              s"watermark=${fmtGb(next.watermarkBytes)} — new attachment uploads paused (existing writes unaffected); " +
              s"rollback key: disk.watermarkGb=0"
          )
        case (true, false) =>
          logger.info(
            s"[disk-watermark] data root recovered: free=${fmtGb(next.freeBytes)} > watermark=${fmtGb(next.watermarkBytes)} — upload gate open"
          )
        case (true, true) if beatCount % 10L == 0L =>
          logger.warn(
            s"[disk-watermark] still below watermark (low since ${next.lowSinceMs.getOrElse(0L)}): " +
              s"free=${fmtGb(next.freeBytes)} — upload gate stays paused"
          )
        case (_, _) if next.freeBytes.isEmpty && beatCount % 10L == 0L =>
          logger.info("[disk-watermark] free-space probe failed (fail-open: gate open) — probe unavailable")
        case (_, _) => ()
    }

  /** 周期腿（EvidenceTempSweep 同形：首拍后一个 interval；调用方 `.start`）。 */
  def launch(interval: scala.concurrent.duration.FiniteDuration): IO[Unit] =
    def loop: IO[Unit] =
      IO.sleep(interval) *> beat().handleErrorWith(e =>
        logger.warn(s"[disk-watermark] periodic beat failed: ${e.getMessage}")
      ) *> IO.defer(loop)
    loop

end DiskWatermark
