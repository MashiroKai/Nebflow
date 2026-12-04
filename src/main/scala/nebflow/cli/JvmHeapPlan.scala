package nebflow.cli

import io.circe.Json
import nebflow.shared.Branding

import java.lang.management.ManagementFactory

/**
 * 堆上限进发行面（宿主保护第一期 · 方案稿 4.1；作者裁定 12-01/12-02）：
 *
 * 「发行入口默认没有堆上限」的根治件 —— 堆上限是产品的发行默认，不是某台机器的
 * 手工配置；计算在产品内**单点**完成；作者可用配置键/设置面板覆盖。
 *
 * 作者裁定（12-02 01:58 答卡逐字「对，按这个落地（推荐）」）：
 *   - 堆上限做成设置里可调（本件的配置键 + 设置面板项）；
 *   - 这台开发机默认放开到约 90%（经 `stand config set jvm.heapPercent 90` 落到
 *     本机 stand.json —— 百分比形态不夹取，忠实「完全最大程度使用内存」）；
 *   - CPU 不限（本件不产出任何 CPU 形参数）。
 *
 * 解析链（与端口解析链同序）：`STAND_HEAP_MB`（env，Branding 双前缀）>
 * 配置 `jvm.heapMb`（显式 MB）> 配置 `jvm.heapPercent`（物理内存百分比，不夹取）>
 * 自动计算 `clamp(物理内存 × 12.5%, 1 GiB, 4 GiB)`（方案稿 4.1 推荐缺省；读不到
 * 物理内存回落 2 GiB 并标 fallback）。
 *
 * 单点消费方（本批接线两处，其余按方案稿 4.1 后续接）：
 *   ① [[DaemonSpawn.spawnAndAwait]] —— 守护子进程拼装（发行面主链）；
 *   ② `stand jvm-args` 只读 CLI（[[JvmArgsCommand]]）—— 脚本/安装器/看门狗的
 *      同源读数口。
 * 启动器脚本（stand-cli-lib.sh / stand.cmd）保持零参数现状 —— 脚本里抄一份计算
 * 就是第二个参数来源（方案稿 4.1 明文禁止）。
 *
 * 与既有约束的对齐：
 *   - `build.sbt` dev 面「不得与任何 -Xmx 并存」——本件只在**继承面没有任何堆
 *     参数**时补自动参数（[[hasHeapArg]]），显式 `-Xmx` 的隔离实例不受影响
 *     （DaemonSpawn 白名单继承语义不变）；本件产出的自动参数自身互斥地只用
 *     `-Xmx` 一种堆形态，绝不与 `MaxRAMPercentage` 并存。
 *   - `-XX:+ExitOnOutOfMemoryError` 默认开（`jvm.exitOnOom`，缺 true；配守护
 *     才有意义，守护即 feat/hostprotect-guard 的默认在岗巡检）。
 *   - `-XX:+HeapDumpOnOutOfMemoryError` 默认开（`jvm.heapDumpOnOom`，缺 true），
 *     受**磁盘水位闸**约束：转储目标盘可用空间 ≤ 2×堆时本拍不产出转储参数
 *     （方案稿裁定点 6 推荐「转储只在剩余空间 > 2×堆时落盘」；探测失败 fail-open
 *     保证据）。转储/GC 目录 `<home>/logs/jvm/` 由拼装方前置创建（JVM 不自建父
 *     目录，build.sbt 同款纪律）。
 *
 * 刻意不在本批产出 `-Xlog:gc*` 发行面参数：`-Xlog` 以 `:` 分隔输出段，Windows
 * 盘符路径（`D:\...`）的冒号形态未实测（dev 面用相对路径绕开；发行面子进程 cwd
 * 不定，相对路径不可用）——JVM 对非法 -Xlog 直接拒启，不可赌。登记为后续项。
 */
object JvmHeapPlan:

  /** 方案稿 4.1 自动缺省：12.5% 比例 + [1, 4] GiB 夹取。 */
  val AutoPercent: Double = 12.5d
  val AutoFloorMb: Long = 1024L
  val AutoCeilMb: Long = 4096L

  /** 物理内存读不到（容器/异常环境）时的固定回落（方案稿 4.1 失败模式）。 */
  val FallbackHeapMb: Long = 2048L

  /** OOM 转储磁盘水位闸：可用空间须 > 2×堆（方案稿裁定点 6 推荐）。 */
  val HeapDumpFreeSpaceFactor: Long = 2L

  /** 堆设置下限护栏（设置面/CLI 校验用）：低于 256 MiB 的堆连 web 面都跑不开。 */
  val MinHeapMb: Long = 256L

  /** 堆设置上限护栏：64 GiB 机器 ×95% 已到极限，防止手滑写 999999。 */
  val MaxHeapMb: Long = 131072L

  /** 百分比形态合法域（1..100，>100 物理内存无意义）。 */
  val MinHeapPercent: Double = 1.0d
  val MaxHeapPercent: Double = 100.0d

  /** 配置键（方案稿 4.5 表：`jvm.heapMb` / `jvm.exitOnOom` / `jvm.heapDumpOnOom`）。 */
  val ConfigSection = "jvm"
  val KeyHeapMb = "heapMb"
  val KeyHeapPercent = "heapPercent"
  val KeyExitOnOom = "exitOnOom"
  val KeyHeapDumpOnOom = "heapDumpOnOom"

  /** env 键裸后缀（经 [[Branding.env]] 双前缀读取 = `STAND_HEAP_MB` / `NEBFLOW_HEAP_MB`）。 */
  val EnvHeapMbSuffix = "HEAP_MB"

  /**
   * 一份解析完成的堆计划。`source` 是人类可读的取值来源（`env` / `config:heapMb` /
   * `config:heapPercent` / `auto` / `fallback`），进 `stand jvm-args` 输出与设置面板。
   */
  final case class Plan(
    heapMb: Long,
    source: String,
    exitOnOom: Boolean,
    heapDumpOnOom: Boolean,
    /** 转储水位闸裁定说明（`allowed: free 47.2G > 2×heap` / `blocked: free 1.1G ≤ 2×heap` / `open: free-space probe failed`）。 */
    heapDumpGate: String,
    /** 本计划对应的完整 JVM 参数（不含继承面；空堆参数场景恒非空）。 */
    args: List[String]
  )

  // ── 纯计算核心（spec 直测）────────────────────────────────────────────

  /** 自动档：`clamp(物理 × 12.5%, 1, 4) GiB`；physicalMb 不可知 ⇒ 固定 2 GiB。 */
  def autoHeapMb(physicalMb: Option[Long]): Long =
    physicalMb match
      case None => FallbackHeapMb
      case Some(mb) =>
        val raw = math.round(mb.toDouble * AutoPercent / 100.0d)
        math.max(AutoFloorMb, math.min(AutoCeilMb, raw))

  /** 百分比档：物理内存 × p/100，**不夹取**（作者 90% 裁定 = 最大程度使用）。 */
  def percentHeapMb(physicalMb: Option[Long], percent: Double): Option[Long] =
    physicalMb.map(mb => math.max(1L, math.round(mb.toDouble * percent / 100.0d)))

  /** 百分比键合法性（设置面/解析链共用）。 */
  def validPercent(p: Double): Boolean = p >= MinHeapPercent && p <= MaxHeapPercent

  /** source 行的百分比渲染（trim 掉尾零：90.0 → 90）。 */
  private def formatPercent(p: Double): String =
    val v = BigDecimal(p).setScale(2, BigDecimal.RoundingMode.HALF_UP).toDouble
    if v == v.toLong then s"${v.toLong}%" else f"$v%.2f%%"

  /**
   * 继承面是否已带堆设置（`-Xmx` / `-Xms` / `-Xss` 不算堆上限但属 -X 域 ——
   * 判据收紧到堆上限四形态：`-Xmx`、`-Xms`、`MaxRAMPercentage`、`MinRAMPercentage`）。
   * 任一在场 ⇒ 自动计算**整体让位**（「不得与任何 -Xmx 并存」约束的发行面镜像）。
   */
  def hasHeapArg(inherited: List[String]): Boolean =
    inherited.exists(a =>
      a.startsWith("-Xmx") || a.startsWith("-Xms") ||
        a.startsWith("-XX:MaxRAMPercentage") || a.startsWith("-XX:MinRAMPercentage")
    )

  /**
   * OOM 转储水位闸纯判定。`freeBytes = None`（探测失败）⇒ fail-open 放行
   * （保第一次 OOM 现场；方案稿 4.1 失败模式口径）；有读数 ⇒ 须 > 2×堆字节。
   */
  def heapDumpAllowed(freeBytes: Option[Long], heapMb: Long): Boolean =
    freeBytes match
      case None => true
      case Some(free) => free > heapMb * 1024 * 1024 * HeapDumpFreeSpaceFactor

  /** 水位闸的人类可读说明（进 Plan.heapDumpGate / 日志行）。 */
  def heapDumpGateNote(freeBytes: Option[Long], heapMb: Long): String =
    freeBytes match
      case None => "open: free-space probe failed"
      case Some(free) =>
        val freeG = free / (1024.0 * 1024 * 1024)
        val needG = heapMb * HeapDumpFreeSpaceFactor / 1024.0
        if free > heapMb * 1024 * 1024 * HeapDumpFreeSpaceFactor then
          f"allowed: free ${freeG}%.1fG > 2×heap(${needG}%.1fG)"
        else f"blocked: free ${freeG}%.1fG ≤ 2×heap(${needG}%.1fG)"

  // ── 配置/环境解析（纯，读注入）────────────────────────────────────────

  /** 配置 `jvm` 节的容错读：缺节/非法 ⇒ 各键独立回落（与 configFilePort 同纪律）。 */
  def heapMbFromConfig(json: Option[Json]): Option[Long] =
    for
      root <- json
      v <- root.hcursor.downField(ConfigSection).downField(KeyHeapMb).focus.flatMap(_.asNumber)
      mb <- v.toLong
      if mb >= MinHeapMb && mb <= MaxHeapMb
    yield mb

  /** 配置 `jvm.heapPercent` 容错读（合法域外 = 未配置）。 */
  def heapPercentFromConfig(json: Option[Json]): Option[Double] =
    for
      root <- json
      v <- root.hcursor.downField(ConfigSection).downField(KeyHeapPercent).focus.flatMap(_.asNumber)
      p = v.toDouble
      if validPercent(p)
    yield p

  /** `jvm.exitOnOom`（缺 true）。 */
  def exitOnOomFromConfig(json: Option[Json]): Boolean =
    json.flatMap(_.hcursor.downField(ConfigSection).downField(KeyExitOnOom).as[Boolean].toOption).getOrElse(true)

  /** `jvm.heapDumpOnOom`（缺 true）。 */
  def heapDumpOnOomFromConfig(json: Option[Json]): Boolean =
    json.flatMap(_.hcursor.downField(ConfigSection).downField(KeyHeapDumpOnOom).as[Boolean].toOption).getOrElse(true)

  /** env `STAND_HEAP_MB` 容错读（Branding 双前缀；非法/越界 = 未配置）。 */
  def heapMbFromEnv(env: Map[String, String]): Option[Long] =
    // 双前缀读（品牌前缀 > NEBFLOW_* 兼容腿）与 Branding.env/dualEnv 同一契约；
    // Branding.dualEnv 是 private[shared]（注入面只给 shared 自己的 spec），
    // cli 侧按同两行语义就地实现 —— 改双前缀规则须两处同步。
    dualEnvRead(env, Branding.envPrefix, EnvHeapMbSuffix)
      .flatMap(_.trim.toLongOption)
      .filter(mb => mb >= MinHeapMb && mb <= MaxHeapMb)

  /** 双前缀 env 读（`<PREFIX>_HEAP_MB` > `NEBFLOW_HEAP_MB`；Branding.dualEnv 同契约）。 */
  private def dualEnvRead(env: Map[String, String], prefix: String, name: String): Option[String] =
    env.get(s"${prefix}_$name").orElse(env.get(s"NEBFLOW_$name"))

  /**
   * 解析链主入口（纯，全部输入注入）：env > config.heapMb > config.heapPercent >
   * auto。`physicalMb = None`（读不到）在 auto 档落 FallbackHeapMb，在 percent 档
   * 让位下一腿（百分比没有物理内存就无从算起）。
   */
  def resolvePlan(
    env: Map[String, String],
    config: Option[Json],
    physicalMb: Option[Long],
    freeBytesAtDumpDir: Option[Long]
  ): Plan =
    val (heapMb, source) = heapMbFromEnv(env) match
      case Some(mb) => (mb, "env")
      case None =>
        heapMbFromConfig(config) match
          case Some(mb) => (mb, s"config:$KeyHeapMb")
          case None =>
            heapPercentFromConfig(config) match
              case Some(p) =>
                percentHeapMb(physicalMb, p) match
                  case Some(mb) => (mb, s"config:$KeyHeapPercent(${formatPercent(p)})")
                  case None => (FallbackHeapMb, "fallback")
              case None =>
                physicalMb match
                  case Some(_) => (autoHeapMb(physicalMb), "auto")
                  case None => (FallbackHeapMb, "fallback")
    end val
    val exitOnOom = exitOnOomFromConfig(config)
    val dumpEnabled = heapDumpOnOomFromConfig(config)
    val dumpAllowed = heapDumpAllowed(freeBytesAtDumpDir, heapMb)
    val gate = heapDumpGateNote(freeBytesAtDumpDir, heapMb)
    val args = scala.collection.mutable.ListBuffer.empty[String]
    args += s"-Xmx${heapMb}m"
    if exitOnOom then args += "-XX:+ExitOnOutOfMemoryError"
    if dumpEnabled && dumpAllowed then
      // HeapDumpPath 由拼装方（DaemonSpawn / jvm-args 面）追加 —— 路径依赖 home，
      // 不在本纯函数内（args 只承载与路径无关的堆/开关形参；路径形参见 dumpArgs）。
      args += "-XX:+HeapDumpOnOutOfMemoryError"
    Plan(
      heapMb = heapMb,
      source = source,
      exitOnOom = exitOnOom,
      heapDumpOnOom = dumpEnabled && dumpAllowed,
      heapDumpGate = gate,
      args = args.toList
    )
  end resolvePlan

  /** 转储路径形参（拼装方按 home 追加在 Plan.args 之后）。 */
  def dumpArgs(dumpDir: String): List[String] = List(s"-XX:HeapDumpPath=$dumpDir")

  /** JVM 原生崩溃日志路径形参（与 HeapDumpPath 同落 `<home>/logs/jvm/`）。 */
  def errorFileArgs(dumpDir: String): List[String] =
    val sep = if dumpDir.endsWith("/") || dumpDir.endsWith("\\") then "" else java.io.File.separator
    List(s"-XX:ErrorFile=${dumpDir}${sep}hs_err_pid%p.log")

  /** 检查继承参数中是否已显式指定 `-XX:ErrorFile=`。 */
  def hasErrorFileArg(args: List[String]): Boolean =
    args.exists(_.startsWith("-XX:ErrorFile="))

  // ── 发行面拼装（阻塞面，DaemonSpawn 消费）────────────────────────────

  /**
   * 发行面拼装口（[[DaemonSpawn.spawnAndAwait]] 消费）：继承面已带堆参数 ⇒ 仅补
   * `-XX:ErrorFile=`（若未显式指定）；否则按解析链出参，落位转储目录并按水位闸裁转储
   * 路径形参，同时补 `-XX:ErrorFile=`。任何异常由调用方兜底（catch ⇒ Nil ⇒ 维持改前行为）。
   */
  def spawnArgs(inherited: List[String], home: os.Path): List[String] =
    val dumpDir = home / "logs" / "jvm"
    try os.makeDir.all(dumpDir)
    catch case _: Throwable => () // 前置创建尽力；失败不挡启动（崩溃/转储时才写）
    val dumpDirWithSep = dumpDir.toString + java.io.File.separator
    val errArgs = if hasErrorFileArg(inherited) then Nil else errorFileArgs(dumpDirWithSep)
    if hasHeapArg(inherited) then errArgs
    else
      val free = freeDiskBytes(dumpDir)
      val plan = resolvePlan(sys.env, nebflow.shared.Config.readConfigJson(), physicalMemoryMb, free)
      val pathArgs =
        if plan.heapDumpOnOom then dumpArgs(dumpDirWithSep)
        else Nil
      plan.args ++ pathArgs ++ errArgs

  /** 本进程物理内存 MB（OperatingSystemMXBean；读不到 ⇒ None）。 */
  def physicalMemoryMb: Option[Long] =
    try
      import scala.jdk.OptionConverters.*
      val bean = ManagementFactory.getPlatformMXBean(classOf[com.sun.management.OperatingSystemMXBean])
      Option(bean).map(_.getTotalMemorySize / (1024L * 1024)).filter(_ > 0)
    catch case _: Throwable => None

  /**
   * 目录所在盘可用字节（读不到 ⇒ None）。
   * 磁盘 A 档（第二期）起**委托 shared 单点** `DiskWatermark.freeBytes` —— 探测口径
   * 与磁盘水位闸同源（一个探测口径；任务书口径）。判据逐字节不变
   * （`File.getUsableSpace`，非正/读不到 = None，fail-open 语义同前）。
   */
  def freeDiskBytes(dir: os.Path): Option[Long] = nebflow.shared.DiskWatermark.freeBytes(dir)
end JvmHeapPlan
