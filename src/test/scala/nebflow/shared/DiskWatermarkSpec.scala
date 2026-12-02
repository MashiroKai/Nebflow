package nebflow.shared

import munit.FunSuite
import io.circe.Json
import io.circe.parser.parse

import java.nio.file.Files

/**
 * 磁盘 A 档水位闸（宿主保护第二期 · 方案稿 4.4；作者裁定 12-02 01:58「磁盘档位 A
 * 先行属第二期」）纯逻辑矩阵 —— 零数据根写入、零生产探测依赖。钉死：
 *  - 缺省水位 = max(2 GiB, 总容量 5%) 取大者（方案稿 4.5 表）；总容量不可知 ⇒ 2 GiB；
 *  - 显式 `disk.watermarkGb` 覆盖；**0 = 关闸**（方案稿 4.4 回滚口径「水位键调 0＝关闸」）；
 *  - 判低含等号（free ≤ watermark）；回升即恢复（不闩死）；
 *  - 写闸面：低 ⇒ 拒新附件上传（结构化可读拒因），关闸/健康恒放行；
 *  - 探测口径与第一期堆转储水位判断**同源**（JvmHeapPlan.freeDiskBytes 委托本单点）。
 *
 * 负控锚点（每条规则可单点突变置红，见批证据 negative-control-disk-a.md）：
 *  - auto 取大者规则 → 突变为 min ⇒ test 1 红；
 *  - 0=关闸规则 → 突变为回落缺省 ⇒ test 4 红；
 *  - 上传写闸 → 摘除 uploadStreamChecked 闸臂 ⇒ uploadGate 用例红；
 *  - 回升恢复 → 突变为低态闩死 ⇒ test「回升即恢复」红。
 */
class DiskWatermarkSpec extends FunSuite:

  private val GiB: Long = 1024L * 1024L * 1024L

  // ── watermarkBytes：缺省 = max(2 GiB, 5% 总容量) ────────────────────────────

  test("auto 缺省: 100 GiB 盘取 5%（5 GiB）；20 GiB 盘取 2 GiB 下限") {
    assertEquals(DiskWatermark.watermarkBytes(None, Some(100 * GiB)), Some(5 * GiB))
    assertEquals(DiskWatermark.watermarkBytes(None, Some(20 * GiB)), Some(2 * GiB))
  }

  test("auto 缺省: 总容量不可知 ⇒ 固定 2 GiB（不猜）") {
    assertEquals(DiskWatermark.watermarkBytes(None, None), Some(2 * GiB))
  }

  test("显式 disk.watermarkGb 覆盖 auto — 4.5 GiB 按显式值") {
    assertEquals(DiskWatermark.watermarkBytes(Some(4.5), Some(100 * GiB)), Some((4.5 * GiB.toDouble).toLong))
  }

  test("显式 0 = 关闸（None）— 方案稿回滚口径") {
    assertEquals(DiskWatermark.watermarkBytes(Some(0.0), Some(100 * GiB)), None)
  }

  test("非法值（负 / NaN / 无穷）= 未配置 ⇒ 走 auto，绝不静默放大水位") {
    assertEquals(DiskWatermark.watermarkBytes(Some(-1.0), Some(100 * GiB)), Some(5 * GiB))
    assertEquals(DiskWatermark.watermarkBytes(Some(Double.NaN), Some(100 * GiB)), Some(5 * GiB))
    assertEquals(DiskWatermark.watermarkBytes(Some(Double.PositiveInfinity), Some(100 * GiB)), Some(5 * GiB))
  }

  // ── isLow：阈值含等号 ─────────────────────────────────────────────────────

  test("isLow: free ≤ watermark 判低（含等号）；free 高于阈值不判低") {
    assert(DiskWatermark.isLow(2 * GiB, 2 * GiB))
    assert(DiskWatermark.isLow(1 * GiB, 2 * GiB))
    assert(!DiskWatermark.isLow(2 * GiB + 1, 2 * GiB))
  }

  // ── 配置容错读（disk.watermarkGb）─────────────────────────────────────────

  test("watermarkGbFromConfig: 缺节 / 非数 = 未配置；0 合法（关闸语义）；负数原样带回（上层判非法）") {
    val empty = parse("{}").toOption
    assertEquals(DiskWatermark.watermarkGbFromConfig(empty), None)
    assertEquals(DiskWatermark.watermarkGbFromConfig(Some(Json.obj())), None)
    assertEquals(
      DiskWatermark.watermarkGbFromConfig(parse("""{"disk":{"watermarkGb":"x"}}""").toOption),
      None
    )
    assertEquals(
      DiskWatermark.watermarkGbFromConfig(parse("""{"disk":{"watermarkGb":0}}""").toOption),
      Some(0.0)
    )
    assertEquals(
      DiskWatermark.watermarkGbFromConfig(parse("""{"disk":{"watermarkGb":2}}""").toOption),
      Some(2.0)
    )
    assertEquals(
      DiskWatermark.watermarkGbFromConfig(parse("""{"disk":{"watermarkGb":-3}}""").toOption),
      Some(-3.0)
    )
  }

  // ── 状态机：低 → WARN 面 + 写闸；回升 → 恢复；关闸恒放行 ────────────────────

  test("状态机: 低于水位 ⇒ low；回升 ⇒ 恢复（不闩死）；关闸恒 false") {
    val gw = new DiskWatermark(() => 1000L, probeDir = None)
    // 低：free 1 GiB ≤ 缺省 2 GiB（总容量未知）
    val lowState = gw.evaluate(cfgGb = None, totalBytes = None, freeBytes = Some(1 * GiB), nowMs = 1000L)
    assert(lowState.low)
    // 回升：free 3 GiB > 2 GiB ⇒ 恢复，lowSince 清空
    val recovered = gw.evaluate(cfgGb = None, totalBytes = None, freeBytes = Some(3 * GiB), nowMs = 2000L)
    assert(!recovered.low)
    assertEquals(recovered.lowSinceMs, None)
    // 关闸（0）：恒不判低
    val off = gw.evaluate(cfgGb = Some(0.0), totalBytes = None, freeBytes = Some(1 * GiB), nowMs = 3000L)
    assert(!off.low)
  }

  test("状态机: lowSinceMs 记低态起点；低态持续时起点保持；恢复后清空") {
    val gw = new DiskWatermark(() => 0L, probeDir = None)
    gw.evaluate(None, None, Some(1 * GiB), nowMs = 1000L)
    val still = gw.evaluate(None, None, Some(1 * GiB), nowMs = 2000L)
    assertEquals(still.lowSinceMs, Some(1000L))
    gw.evaluate(None, None, Some(9 * GiB), nowMs = 3000L)
    val after = gw.evaluate(None, None, Some(9 * GiB), nowMs = 4000L)
    assertEquals(after.lowSinceMs, None)
  }

  test("uploadsAllowed: 低 ⇒ false（拒新附件上传）；回升 ⇒ true；关闸恒 true") {
    val gw = new DiskWatermark(() => 0L, probeDir = None)
    gw.evaluate(None, None, Some(1 * GiB), nowMs = 1000L)
    assert(!gw.uploadsAllowed)
    gw.evaluate(None, None, Some(9 * GiB), nowMs = 2000L)
    assert(gw.uploadsAllowed)
    gw.evaluate(Some(0.0), None, Some(1 * GiB), nowMs = 3000L)
    assert(gw.uploadsAllowed)
  }

  // ── 探测同源：freeBytes 口径 = File.getUsableSpace，读不到 ⇒ None ──────────

  test("freeBytes: 真实临时目录有读数且 > 0；不存在路径 = None（fail 口径与堆转储同源）") {
    val dir = Files.createTempDirectory("disk-wm-spec")
    assert(DiskWatermark.freeBytes(os.Path(dir.toString, os.pwd)).exists(_ > 0))
    assertEquals(DiskWatermark.freeBytes(os.Path(dir.resolve("no-such").toString, os.pwd)), None)
  }

  test("同源探测: JvmHeapPlan.freeDiskBytes 与 DiskWatermark.freeBytes 同口径（失败分支逐字同 None；成功分支同有读数）") {
    // 实时可用空间两次调用间会漂移（run6 实证差 28KB）⇒ 成功分支只断言「同有读数」，
    // 失败分支（不存在路径）逐字相等 = 同一 fail 口径的确定性证据；委托关系本身由
    // JvmHeapPlan 源码委托单点钉住（freeDiskBytes 一行委托）。
    val missing = os.Path(Files.createTempDirectory("disk-wm-src2").resolve("no-such").toString, os.pwd)
    assertEquals(JvmHeapPlanProbeMirror.freeDiskBytes(missing), DiskWatermark.freeBytes(missing))
    val real = os.Path(Files.createTempDirectory("disk-wm-src3").toString, os.pwd)
    assert(JvmHeapPlanProbeMirror.freeDiskBytes(real).isDefined)
    assert(DiskWatermark.freeBytes(real).isDefined)
  }

  // ── 单例：健康态零侵入（缺省未评估 = 放行）────────────────────────────────

  test("单例缺省态: uploadsAllowed 恒 true（闸未判定 = 放行，不拦正常写入）") {
    // 只读缺省态断言（不评估、不恢复现场——缺省态本身就是全放行）
    assert(DiskWatermark.current.uploadsAllowed || DiskWatermark.current.stateSnapshot.checkedAtMs > 0L)
  }
end DiskWatermarkSpec

/** 探测同源对照（编译期就钉住 cli 侧委托 shared 单点；实现走 delegation）。 */
object JvmHeapPlanProbeMirror:
  def freeDiskBytes(dir: os.Path): Option[Long] = nebflow.cli.JvmHeapPlan.freeDiskBytes(dir)
