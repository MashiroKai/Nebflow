package nebflow.cli

import munit.FunSuite
import io.circe.Json
import io.circe.parser.parse

/**
 * 宿主保护第一期（方案稿 4.1）：堆上限计算单点的**纯逻辑**矩阵 —— 零 IO、零
 * 磁盘、零进程。钉死：
 *  - 自动档 clamp(12.5%, 1, 4) GiB 在 8/16/64 GiB 三档的取值（方案稿图 1）；
 *  - 百分比档不夹取（作者 90% 裁定 = 忠实最大程度使用）；
 *  - 解析链 env > config.heapMb > config.heapPercent > auto（与端口链同序）；
 *  - 「继承面已带堆参数 ⇒ 自动计算整体让位」（build.sbt 不得与 -Xmx 并存的发行面镜像）；
 *  - OOM 转储磁盘水位闸（> 2×堆；探测失败 fail-open）；
 *  - 各配置键独立容错回落（缺节/越界/非法 = 未配置；布尔键缺 true）。
 */
class JvmHeapPlanSpec extends FunSuite:

  private val GiB: Long = 1024L

  // ── 自动档 ─────────────────────────────────────────────────────────────

  test("autoHeapMb: 方案稿三档取值 8/16/64 GiB → 1/2/4 GiB") {
    assertEquals(JvmHeapPlan.autoHeapMb(Some(8 * GiB)), 1 * GiB)
    assertEquals(JvmHeapPlan.autoHeapMb(Some(16 * GiB)), 2 * GiB)
    assertEquals(JvmHeapPlan.autoHeapMb(Some(64 * GiB)), 4 * GiB)
  }

  test("autoHeapMb: 夹取边界 — 5 GiB 机器落 1 GiB 下限，32 GiB 落 4 GiB 上限") {
    assertEquals(JvmHeapPlan.autoHeapMb(Some(5 * GiB)), 1 * GiB) // 640 MB → floor
    assertEquals(JvmHeapPlan.autoHeapMb(Some(32 * GiB)), 4 * GiB) // 4096 恰在上限
    assertEquals(JvmHeapPlan.autoHeapMb(Some(100 * GiB)), 4 * GiB) // 不随物理内存放大
  }

  test("autoHeapMb: 物理内存不可知 ⇒ 固定 2 GiB 回落") {
    assertEquals(JvmHeapPlan.autoHeapMb(None), JvmHeapPlan.FallbackHeapMb)
  }

  // ── 百分比档（作者 90% 裁定）────────────────────────────────────────────

  test("percentHeapMb: 90% 不夹取 — 64 GiB ⇒ 58982 MB（忠实放开）") {
    // 65536 MiB × 0.9 = 58982.4 → round 58982
    assertEquals(JvmHeapPlan.percentHeapMb(Some(64 * GiB), 90.0), Some(58982L))
  }

  test("percentHeapMb: 物理内存不可知 ⇒ None（让位下一腿，绝不猜）") {
    assertEquals(JvmHeapPlan.percentHeapMb(None, 90.0), None)
  }

  test("validPercent: 合法域 [1,100]；0.5 / 0 / 100.5 / 负数越界") {
    assert(JvmHeapPlan.validPercent(1.0))
    assert(JvmHeapPlan.validPercent(90.0))
    assert(JvmHeapPlan.validPercent(100.0))
    assert(!JvmHeapPlan.validPercent(0.5))
    assert(!JvmHeapPlan.validPercent(0.0))
    assert(!JvmHeapPlan.validPercent(100.5))
    assert(!JvmHeapPlan.validPercent(-90.0))
  }

  // ── 继承面让位 ─────────────────────────────────────────────────────────

  test("hasHeapArg: 四形态 -Xmx/-Xms/MaxRAMPercentage/MinRAMPercentage 在场即让位") {
    assert(JvmHeapPlan.hasHeapArg(List("-Xmx4g")))
    assert(JvmHeapPlan.hasHeapArg(List("-Xms512m")))
    assert(JvmHeapPlan.hasHeapArg(List("-XX:MaxRAMPercentage=12.5")))
    assert(JvmHeapPlan.hasHeapArg(List("-XX:MinRAMPercentage=50")))
    assert(JvmHeapPlan.hasHeapArg(List("--add-opens", "java.base/java.lang=ALL-UNNAMED", "-Xmx2g")))
  }

  test("hasHeapArg: 非堆形参不让位 — -Xss/--add-opens/-D 与空继承面") {
    assert(!JvmHeapPlan.hasHeapArg(Nil))
    assert(!JvmHeapPlan.hasHeapArg(List("-Xss1m")))
    assert(!JvmHeapPlan.hasHeapArg(List("--add-opens", "java.base/java.lang=ALL-UNNAMED")))
    assert(!JvmHeapPlan.hasHeapArg(List("-Duser.home=/tmp/h")))
    // -XX 在场但非 RAMPercentage 形态（如 ZGC 开关）不算堆设置
    assert(!JvmHeapPlan.hasHeapArg(List("-XX:+UseZGC")))
  }

  // ── OOM 转储磁盘水位闸 ──────────────────────────────────────────────────

  test("heapDumpAllowed: free > 2×堆 放行；恰等/不足挡下") {
    val heap = 4096L
    assert(JvmHeapPlan.heapDumpAllowed(Some(heap * 1024 * 1024 * 2 + 1), heap))
    assert(!JvmHeapPlan.heapDumpAllowed(Some(heap * 1024 * 1024 * 2), heap)) // 恰等 ⇒ 不放行
    assert(!JvmHeapPlan.heapDumpAllowed(Some(1024L * 1024 * 1024), heap))
  }

  test("heapDumpAllowed: 探测失败 ⇒ fail-open 放行（保第一次 OOM 现场）") {
    assert(JvmHeapPlan.heapDumpAllowed(None, 4096L))
  }

  test("heapDumpGateNote: 三态说明文案（allowed/blocked/open）") {
    assert(JvmHeapPlan.heapDumpGateNote(None, 2048L).startsWith("open:"))
    assert(JvmHeapPlan.heapDumpGateNote(Some(100L * 1024 * 1024 * 1024), 2048L).startsWith("allowed:"))
    assert(JvmHeapPlan.heapDumpGateNote(Some(512L * 1024 * 1024), 2048L).startsWith("blocked:"))
  }

  // ── 配置/env 键容错回落 ─────────────────────────────────────────────────

  private def cfg(s: String): Option[Json] = parse(s).toOption

  test("heapMbFromConfig: 合法读数；越界/缺节/非数字 = None（独立回落）") {
    assertEquals(JvmHeapPlan.heapMbFromConfig(cfg("""{"jvm":{"heapMb":8192}}""")), Some(8192L))
    assertEquals(JvmHeapPlan.heapMbFromConfig(cfg("""{"jvm":{"heapMb":100}}""")), None) // < 256 下限
    assertEquals(JvmHeapPlan.heapMbFromConfig(cfg("""{"jvm":{"heapMb":999999}}""")), None) // > 128 GiB 上限
    assertEquals(JvmHeapPlan.heapMbFromConfig(cfg("""{"port":6138}""")), None)
    assertEquals(JvmHeapPlan.heapMbFromConfig(cfg("""{"jvm":{"heapMb":"big"}}""")), None)
    assertEquals(JvmHeapPlan.heapMbFromConfig(None), None)
  }

  test("heapPercentFromConfig: 合法域外 = 未配置") {
    assertEquals(JvmHeapPlan.heapPercentFromConfig(cfg("""{"jvm":{"heapPercent":90}}""")), Some(90.0))
    assertEquals(JvmHeapPlan.heapPercentFromConfig(cfg("""{"jvm":{"heapPercent":0}}""")), None)
    assertEquals(JvmHeapPlan.heapPercentFromConfig(cfg("""{"jvm":{"heapPercent":150}}""")), None)
  }

  test("exitOnOom / heapDumpOnOom: 缺省 true；显式 false 生效") {
    assertEquals(JvmHeapPlan.exitOnOomFromConfig(None), true)
    assertEquals(JvmHeapPlan.exitOnOomFromConfig(cfg("""{}""")), true)
    assertEquals(JvmHeapPlan.exitOnOomFromConfig(cfg("""{"jvm":{"exitOnOom":false}}""")), false)
    assertEquals(JvmHeapPlan.heapDumpOnOomFromConfig(cfg("""{"jvm":{"heapDumpOnOom":false}}""")), false)
  }

  test("heapMbFromEnv: 双前缀 STAND_HEAP_MB > NEBFLOW_HEAP_MB；越界/非法 = None") {
    assertEquals(JvmHeapPlan.heapMbFromEnv(Map("STAND_HEAP_MB" -> "8192")), Some(8192L))
    assertEquals(JvmHeapPlan.heapMbFromEnv(Map("NEBFLOW_HEAP_MB" -> "4096")), Some(4096L))
    // 品牌前缀优先
    assertEquals(
      JvmHeapPlan.heapMbFromEnv(Map("STAND_HEAP_MB" -> "8192", "NEBFLOW_HEAP_MB" -> "4096")),
      Some(8192L)
    )
    assertEquals(JvmHeapPlan.heapMbFromEnv(Map("STAND_HEAP_MB" -> "abc")), None)
    assertEquals(JvmHeapPlan.heapMbFromEnv(Map("STAND_HEAP_MB" -> "1")), None) // < 256 下限
    assertEquals(JvmHeapPlan.heapMbFromEnv(Map.empty), None)
  }

  // ── 解析链主入口 ───────────────────────────────────────────────────────

  test("resolvePlan 链序: env > config.heapMb > config.heapPercent > auto > fallback") {
    val phys = Some(16 * GiB)
    val both = cfg("""{"jvm":{"heapMb":8192,"heapPercent":90}}""")
    assertEquals(
      JvmHeapPlan.resolvePlan(Map("STAND_HEAP_MB" -> "2048"), both, phys, None).source,
      "env"
    )
    assertEquals(JvmHeapPlan.resolvePlan(Map.empty, both, phys, None).source, "config:heapMb")
    assertEquals(
      JvmHeapPlan.resolvePlan(Map.empty, cfg("""{"jvm":{"heapPercent":90}}"""), phys, None).heapMb,
      14746L // 16384 MiB × 0.9 = 14745.6 → 14746
    )
    assertEquals(
      JvmHeapPlan.resolvePlan(Map.empty, None, phys, None).source,
      "auto"
    )
    // auto 档但物理内存不可读 ⇒ fallback 2 GiB
    val fb = JvmHeapPlan.resolvePlan(Map.empty, None, None, None)
    assertEquals(fb.source, "fallback")
    assertEquals(fb.heapMb, JvmHeapPlan.FallbackHeapMb)
    // percent 档但物理内存不可读 ⇒ 同落 fallback（百分比没有物理内存无从算起）
    assertEquals(
      JvmHeapPlan.resolvePlan(Map.empty, cfg("""{"jvm":{"heapPercent":90}}"""), None, None).source,
      "fallback"
    )
  }

  test("resolvePlan 参数拼装: Xmx + ExitOnOOM + HeapDump 随闸裁定；转储路径不在纯函数内") {
    val plan = JvmHeapPlan.resolvePlan(Map.empty, None, Some(16 * GiB), Some(100L * 1024 * 1024 * 1024))
    assertEquals(plan.args, List("-Xmx2048m", "-XX:+ExitOnOutOfMemoryError", "-XX:+HeapDumpOnOutOfMemoryError"))
    assertEquals(plan.heapDumpOnOom, true)

    // 水位闸挡下：无 HeapDump 形参、无路径形参
    val blocked = JvmHeapPlan.resolvePlan(Map.empty, None, Some(16 * GiB), Some(512L * 1024 * 1024))
    assert(!blocked.args.exists(_.contains("HeapDump")))
    assertEquals(blocked.heapDumpOnOom, false)

    // 显式关闸：jvm.heapDumpOnOom=false ⇒ 不产出转储形参
    val noDump =
      JvmHeapPlan.resolvePlan(Map.empty, cfg("""{"jvm":{"heapDumpOnOom":false}}"""), Some(16 * GiB), None)
    assert(!noDump.args.exists(_.contains("HeapDump")))
    // 显式关硬退出：jvm.exitOnOom=false ⇒ 只剩 Xmx（freeBytes 给小值让水位闸挡下转储）
    assertEquals(
      JvmHeapPlan
        .resolvePlan(
          Map.empty,
          cfg("""{"jvm":{"exitOnOom":false}}"""),
          Some(16 * GiB),
          Some(512L * 1024 * 1024)
        )
        .args,
      List("-Xmx2048m")
    )
    // 路径形参由拼装方追加（依赖 home，不进纯函数）
    assertEquals(JvmHeapPlan.dumpArgs("D:\\h\\logs\\jvm\\"), List("-XX:HeapDumpPath=D:\\h\\logs\\jvm\\"))
  }

  test("resolvePlan: env 显式值同样吃 ExitOnOOM/转储默认（来源只改 Xmx 数字）") {
    val plan = JvmHeapPlan.resolvePlan(Map("STAND_HEAP_MB" -> "1024"), None, Some(16 * GiB), None)
    assertEquals(plan.heapMb, 1024L)
    assertEquals(plan.args.take(1), List("-Xmx1024m"))
    assertEquals(plan.exitOnOom, true)
  }

  test("errorFileArgs / spawnArgs: -XX:ErrorFile 随 HeapDumpPath 目录落 <home>/logs/jvm/hs_err_pid%p.log") {
    assertEquals(
      JvmHeapPlan.errorFileArgs("D:\\h\\logs\\jvm\\"),
      List("-XX:ErrorFile=D:\\h\\logs\\jvm\\hs_err_pid%p.log")
    )
    assert(JvmHeapPlan.hasErrorFileArg(List("-XX:ErrorFile=D:\\tmp\\err.log")))
    assert(!JvmHeapPlan.hasErrorFileArg(List("-XX:HeapDumpPath=D:\\h\\logs\\jvm\\")))

    val tmpHome = os.temp.dir()
    try
      val args = JvmHeapPlan.spawnArgs(Nil, tmpHome)
      val expectedErr = s"-XX:ErrorFile=${(tmpHome / "logs" / "jvm").toString}${java.io.File.separator}hs_err_pid%p.log"
      assert(args.contains(expectedErr), s"expected $expectedErr in $args")
      assert(args.exists(_.startsWith("-Xmx")), s"expected -Xmx in $args")
      assert(args.contains("-XX:+ExitOnOutOfMemoryError"), s"expected ExitOnOutOfMemoryError in $args")

      // 显式传了 -Xmx 时仍补 -XX:ErrorFile；显式传了 -XX:ErrorFile 时不重复追加
      val withHeap = JvmHeapPlan.spawnArgs(List("-Xmx2g"), tmpHome)
      assertEquals(withHeap, List(expectedErr))
      val withBoth = JvmHeapPlan.spawnArgs(List("-Xmx2g", "-XX:ErrorFile=/custom/err.log"), tmpHome)
      assertEquals(withBoth, Nil)
    finally os.remove.all(tmpHome)
  }
