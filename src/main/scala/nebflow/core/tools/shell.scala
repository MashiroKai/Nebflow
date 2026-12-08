package nebflow.core.tools

import cats.effect.*
import cats.effect.std.Mutex
import cats.syntax.all.*
import nebflow.core.util.ProcessTree
import nebflow.shared.{Defaults, NebflowLogger}

import java.io.File
import java.lang.Process
import java.nio.ByteBuffer
import java.nio.charset.*
import java.util.concurrent.atomic.*

import scala.concurrent.TimeoutException
import scala.concurrent.duration.*
import scala.jdk.StreamConverters.*
import scala.util.Using

/**
 * T2（cwd 判据）：Bash cwd 不存在 / 非法
 * ⇒ **显式失败**，不做任何形式的静默回退——旧行为回退 `user.home`（或 `C:\\`
 * / `/tmp`）已删除，「回退到专用 scratch 根」同样禁止。接收端确认卡 D5-a 仍未决，
 * 本类不做任何接收端语义。
 *
 * 为什么必须显式：回退把「工作目录不可用」伪装成**命令执行成功**——命令在 home
 * 里静默跑、产物落错目录、事后 `pwd` 与日志都看不出差别，排障成本全甩给下游。
 * 失败信息自带诊断三件套：**原始入参路径 + 解析后绝对路径 + 判定触发点（符号名）**。
 *
 * 为什么继承 `IllegalArgumentException` 而非 `IOException`：`runProcess` 的
 * `catch case e: IOException` 会把一切 IOException 改写成「bash not found. Please
 * install bash…」文案，继承 IOException 会让本诊断信息被吞掉、退回误导性报错。
 */
final class InvalidCwdError(
  val rawCwd: String,
  val resolvedPath: String,
  val site: String,
  val reason: String
) extends IllegalArgumentException(InvalidCwdError.render(rawCwd, resolvedPath, site, reason))

object InvalidCwdError:

  /** 诊断文本装配单点（测试按片段断言；措辞变更即契约变更）。 */
  def render(rawCwd: String, resolvedPath: String, site: String, reason: String): String =
    val raw =
      if rawCwd == null then "<null>"
      else if rawCwd.isEmpty then "<empty>"
      else rawCwd
    s"""Bash cwd 不可用 —— 显式失败（不回退 user.home，也不回退任何 scratch 根）
       |  raw cwd（原始入参路径）: $raw
       |  resolved（解析后绝对路径，相对路径基准 = JVM user.dir）: $resolvedPath
       |  site（判定触发点）: $site
       |  reason（判定依据）: $reason
       |  fix: 传入已存在且是目录的 cwd（会话初 cwd 来源 = ShellSession.forSession 的
       |       initialDir / 沙箱根 SandboxPolicy.root），或先创建该目录后重试。""".stripMargin

end InvalidCwdError

/**
 * S1 侧信道「实测结束目录」探针（delegate 项目绑定 + S1 Shell cwd 批，2026-11-29）。
 *
 * 为什么是侧信道文件而不是再起一个 `pwd` 进程：改前的回读进程以**旧目录**为
 * `pb.directory`，读数恒等于旧值（「回写 = 原地赋值」）；要拿到**本条命令留下的**
 * 目录，观测必须发生在同一个 shell 进程里。又因为**绝不能污染 stdout/stderr**
 * （退出码与流语义是工具契约），观测值走一个临时文件，命令文本只在最前面追加一行
 * `trap`（EXIT 时写文件并以原退出码 `exit`）——命令本身的字节、退出码、两条流
 * 全部不变。
 *
 * 失败即「无观测」而非「猜一个」：文件空/不可读、EXIT trap 被命令自己覆盖、命令用了
 * `exec`（替换掉 shell，trap 不会跑）—— 一律返回 None，调用方据此**保持会话记账
 * 原值**（绝不把模型自报或命令 stdout 当权威 cwd）。
 */
private[tools] final class CwdProbe private (val target: java.nio.file.Path):

  /** 读实测值：非空 trim 后返回；读失败/空文件 = None（无观测）。 */
  def read: IO[Option[String]] =
    IO.blocking {
      try
        val raw = new String(java.nio.file.Files.readAllBytes(target), java.nio.charset.StandardCharsets.UTF_8)
        Option(raw.trim).filter(_.nonEmpty)
      catch case _: Throwable => None
    }

  /** 临时文件回收（幂等，失败不抛——观测面绝不拖垮命令执行）。 */
  def cleanup: IO[Unit] =
    IO.blocking { java.nio.file.Files.deleteIfExists(target); () }.handleErrorWith(_ => IO.unit)

end CwdProbe

private[tools] object CwdProbe:

  /**
   * 侧信道文件路径的传递变量名（只传路径，不传任何值——零密钥面）。
   * 前缀取品牌无关的 `STAND_`：与本仓交付品牌一致，且不与 gateway 端口围栏
   * （[[ShellEnvCordon]] 只管端口键）相撞。
   */
  val EnvName: String = "STAND_SHELL_CWD_PROBE"

  def create(): IO[CwdProbe] =
    IO.blocking(new CwdProbe(java.nio.file.Files.createTempFile("stand-shell-cwd-", ".probe")))

  /**
   * 观测值可用性判据（单一判据）：非空、**绝对路径**、存在、是目录。
   * 相对的/失效的读数一律不可用 ⇒ 不推进会话记账。
   */
  def isUsableDir(candidate: String): Boolean =
    val p = candidate.trim
    if p.isEmpty then false
    else
      try
        val f = new java.io.File(p)
        f.isAbsolute && f.exists() && f.isDirectory
      catch case _: RuntimeException => false

  /**
   * 命令文本包装：**只在最前面追加一行 trap**，绝不追加尾命令。
   *
   * 为什么不追加 `; pwd`：那会污染 stdout（模型面与用户面都读同一条字符串），
   * 且命令以 `exit N` 结尾时尾巴根本不执行。EXIT trap 两种情形都覆盖，并显式
   * `exit $?` 保留原退出码。
   *
   * `windows` 只决定回读命令（`pwd -W` 给 `C:/…` 形态，Java 文件 API 与
   * Read/Write/Edit 工具可用；MSYS 形态 `/c/…` 不可用）。
   */
  def script(command: String, probe: Option[java.nio.file.Path], windows: Boolean): String =
    probe match
      case None => command
      case Some(_) =>
        val pwdCmd = if windows then "pwd -W 2>/dev/null || pwd" else "pwd"
        val body =
          s"""__stand_cwd_rc=$$?; { $pwdCmd; } > "$$$EnvName" 2>/dev/null; exit $$__stand_cwd_rc"""
        s"trap '$body' EXIT\n$command"

end CwdProbe

/** Tracks process health for heartbeat / progress detection. Thread-safe via atomics. */
private[tools] class JobHealth(
  val processRef: AtomicReference[Process] = new AtomicReference[Process](null),
  val lastActivityMs: AtomicLong = new AtomicLong(System.currentTimeMillis()),
  val outputLineCount: AtomicInteger = new AtomicInteger(0),
  val startedAtMs: AtomicLong = new AtomicLong(System.currentTimeMillis()),
  /**
   * Whether a "process dead" notification has already been sent — prevents spam.
   * 🔴 只提醒改造后本旗**只剩 B2 消费**（B1 已降为只提醒腿）。
   */
  val deadNotified: AtomicBoolean = new AtomicBoolean(false),
  /**
   * B1「只提醒」腿的单发旗：提醒**不杀** ⇒ 不得再与 B2
   * 共用 [[deadNotified]]（那会把 B2 的单发预算提前烧掉）。CAS 单发，防 30s 节拍刷屏。
   */
  val slowNotified: AtomicBoolean = new AtomicBoolean(false),
  /**
   * 后台任务输出查看：逐行输出汇聚口——runProcess 的 stdout/
   * stderr 行回调调用。仅后台路径（executeBackground）注入 BgTaskOutputStore
   * 缓冲 sink；前台/默认 no-op（前台输出直接随 ProcessResult 返回，无需缓冲）。
   */
  val outputSink: String => Unit = _ => (),
  /**
   * main-agent-nonblocking 批（2026-10-21 作者裁定「主 agent 一点不能阻塞」）：
   * 本前台执行已被 adoptAsBackgroundJob 收编为后台任务的单向旗。
   *
   * 写点唯一 = `ShellSession.adoptAsBackgroundJob`（转后台瞬间置位）。读点 =
   * `foregroundNoProgressWatch`（前台 no-progress ceiling 的每窗采样头）：
   * 置位即**停止看护、永不杀**。为什么必须存在：ceiling fiber 在 runProcess
   * 内以 `isBackground=false` 起跑，转后台收编**不会**重启该 fiber——若无本旗，
   * 收编后的后台任务仍会被 ceiling 按「零输出零 CPU 满 600s」杀掉，违反裁定
   * 「转后台不杀进程、后台任务豁免停滞杀」。
   */
  val adoptedAsBackground: AtomicBoolean = new AtomicBoolean(false)
):
  /**
   * 后台任务 × 热重启生存边界批（作者令 2026-11-29）：OS 进程 id + 补记监听——
   * runProcess 的 bracket 获得点（processRef 同点）调 [[notePid]]；executeBackground
   * 装配 pidListener 把 pid 补进 BgTaskOutputDisk 的 running start-meta（引擎在
   * 任务运行中死亡时，后继 boot 崩溃对账据此判活）。前台路径无监听（默认 None，
   * 零行为变化）。
   */
  @volatile var pid: Option[Long] = None
  @volatile var pidListener: Option[Long => Unit] = None

  def notePid(p: Long): Unit =
    pid = Some(p)
    pidListener.foreach(f => f(p))

/** Snapshot of a running background job's health. */
case class BackgroundJobHealth(
  isAlive: Boolean,
  runningMs: Long,
  idleMs: Long,
  outputLineCount: Int,
  command: String
)

/** Background job managed by cats-effect Fiber + Deferred */
private case class BackgroundJob(
  // fiber 类型用存在类型 ?——cancel/join.void 对 ? 均可用。
  fiber: Fiber[IO, Throwable, ?],
  heartbeatFiber: Option[Fiber[IO, Throwable, Unit]],
  healthCheckFiber: Option[Fiber[IO, Throwable, Unit]],
  deferred: Deferred[IO, Either[Throwable, ProcessResult]],
  command: String,
  description: Option[String] = None,
  on_complete: Option[Either[Throwable, ProcessResult] => IO[Unit]] = None,
  startedAtMs: Long = System.currentTimeMillis(),
  health: JobHealth = new JobHealth()
):
  def isComplete: IO[Boolean] = deferred.tryGet.map(_.isDefined)

/**
 * bgguard 批（fixbgdup 第 2 阶段 · 裁定 2026-12-01 08:45）：同命令重复后台启动闸的
 * 命中读数——某条已在后台跑着的命令（jobId/命令原文/描述/启动时刻）。只读投影，
 * 不含任何控制面；拒绝文案由 [[BgDuplicateStartGuard.refusal]] 单点渲染。
 */
final case class RunningDuplicate(
  jobId: String,
  command: String,
  description: Option[String],
  startedAtMs: Long
)

/** Per-session shell executor using pure cats-effect IO */
final class ShellSession private (
  val sessionId: String,
  currentDir: Ref[IO, String],
  private[tools] val backgroundJobs: Ref[IO, Map[String, BackgroundJob]],
  /**
   * 机制 E：本 session 当前存活的 OS 进程（前台 + 后台 runProcess 启动时
   * 注册、bracket release 注销）。AgentControl restart/Stop 时 killSessionProcesses
   * 遍历此表杀进程树——修复「cancelCurrentTurn 只取消 fiber、IO.blocking 不中断、
   * bracket release 永不执行」的 B9 残留根因链。
   */
  private val activeProcesses: Ref[IO, Set[Process]],
  private val cleanupFiber: Fiber[IO, Throwable, Unit],
  private val lastAccessed: Ref[IO, Long],
  private val isAlive: Ref[IO, Boolean],
  private val lifecycleMutex: Mutex[IO],
  /**
   * 阶段 2a 沙箱（§A.4）：会话持有的策略——BashSeatbelt 包装 + 初 cwd 的依据。
   * None/off = 旧行为（初 cwd=user.dir，无包装）。会话内不可变（root 会话级
   * 不可变，§A.2）。
   */
  private val sandbox: Option[nebflow.core.sandbox.SandboxPolicy] = None,
  /**
   * Secrets-consumption batch (2026-10-01): the allowlisted secret values to
   * inject into every command this session spawns, as name -> value.
   *
   * The DEFAULT is the empty map, and an empty map is a no-op — it is what
   * every session gets when the `secrets.inject` allowlist is empty, which is
   * its default state. Session-scoped on purpose (resolved once, at session
   * creation): the value is read from disk once per session rather than once
   * per command, so rotation takes effect when the session is recreated — the
   * same lifetime the cwd and sandbox policy already have.
   *
   * 🔴 Values stored here are JAVA STRINGS on the heap. That is an accepted,
   * designed cost of this face, and it is exactly why the allowlist defaults
   * to empty: no allowlisted key means this map is empty and no value is ever
   * read into this process.
   */
  private val secretEnv: Map[String, String] = Map.empty
):

  private val SessionTTL = 30.minutes.toMillis

  /**
   * 会话**实例** id（death-watch 误报修复批 ④ 观测腿，作者令 2026-10-31「修」）：
   * 每次 `ShellSession.create` 实体生成时随机铸号——任务图 job 注册/移除的结构化
   * 日志携本号落盘，#1220 行↔图发散（`not owned by session`）的下一起实证即可
   * 按「注册在实例 A、移除在实例 B」对上官错装/重复注册路径（会话 replace 后同
   * sessionId 出现两个实例 id 即铁证）。会话 id（sessionId）不含实例区分——
   * TTL/replace 后新实体同号复用，唯有随机实例号可辨。
   */
  val instanceId: String = java.util.UUID.randomUUID().toString.take(8)

  def getCurrentDir: IO[String] = currentDir.get

  private[tools] def touch: IO[Unit] =
    Clock[IO].realTime.map(_.toMillis).flatMap(lastAccessed.set)

  private[tools] def isStale: IO[Boolean] =
    for
      now <- Clock[IO].realTime.map(_.toMillis)
      last <- lastAccessed.get
    yield now - last > SessionTTL

  /**
   * #1193（death-watch 归属缺陷批）在飞后台工作探针：任务图内存在**终态未落**
   * （deferred 未完成）的后台任务 ⇒ true。判据只看「终态腿是否结构性仍在」——
   * 与 death-watch 的存活判据同口径（行在 + 会话在 ⇒ 终态腿可达），不探进程
   * 活性（进程死活是 health-check/收割面的管辖）。
   *
   * 读面纪律同 [[probeJobLiveness]]：不 touch、不过 checkAlive、不取锁——
   * 调用方是会话工厂的 staleness 判定，探针失败绝不拖垮被测会话。
   */
  private[tools] def hasLiveBackgroundWork: IO[Boolean] =
    backgroundJobs.get.flatMap { jobs =>
      jobs.values.toList.existsM(job => job.deferred.tryGet.map(_.isEmpty))
    }

  /**
   * spec 缝（#1193 回归锚）：把 lastAccessed 回拨指定毫秒——模拟「回合 idle
   * 长跑、零 Bash 调用」的 TTL 超时形态，无需真等 30 分钟。生产无调用方。
   */
  private[tools] def backdateLastAccessedForSpec(millis: Long): IO[Unit] =
    lastAccessed.update(_ - millis)

  /** Cancel the cleanup fiber to prevent leaks when the session is evicted. */
  private[tools] def cancelCleanupFiber(): IO[Unit] =
    cleanupFiber.cancel.handleErrorWith(_ => IO.unit)

  private def checkAlive: IO[Unit] =
    isAlive.get.flatMap {
      case true => IO.unit
      case false => IO.raiseError(new IllegalStateException("Session has been destroyed"))
    }

  /**
   * Liveness probe for the registry self-heal path (doGetOrCreate): a killed
   * session left in the map must be replaced, not returned.
   */
  private[tools] def isDead: IO[Boolean] = isAlive.get.map(!_)

  /**
   * Execute a command synchronously.
   *
   * **S1（delegate 项目绑定 + S1 Shell cwd 批，2026-11-29）**：会话工作目录的推进改为
   * 「同一条 shell 内实测回读」——改前每次执行后用**旧目录**另起一个 `pwd` 进程回读
   * （`buildProcessBuilder` 的 `pb.directory` 就是那个旧值），结果恒等于旧值，`cd`
   * 跨调用永不生效（调研 §一 实测与源码两面一致）。
   *
   * 现行为（判据全部可观测、失败即保持原状，绝不假成功）：
   *   - **起步目录** = `oneShotCwd`（显式单次，必须存在且是目录，否则 `InvalidCwdError`
   *     显式失败）或缺省 = 会话记账目录；
   *   - **实测结束目录** = 同一条 shell 进程经 EXIT trap 落侧信道文件（[[CwdProbe]]），
   *     不读 stdout、不解析模型自报、不额外起进程；
   *   - **回写条件（全部满足才推进会话记账）**：前台（非 `isBackground`）、未被
   *     `adoptAsBackgroundJob` 收编为后台、本条调用**没有**显式 `oneShotCwd`、
   *     退出码 0、实测值非空且是存在的绝对目录。任一不满足 ⇒ 会话记账**保持原值**
   *     （后台/wait/cancel/失败/显式单次都不回写）；
   *   - **进程退出码与 stdout/stderr 逐字节不变**：trap 只写侧信道文件，不改任何流；
   *     环境变量照旧**不跨调用保留**（不做 env 记账）。
   */
  def execute(
    command: String,
    timeout: FiniteDuration,
    health: Option[JobHealth] = None,
    isBackground: Boolean = false,
    /**
     * 远端执行取消登记键（后台任务生命周 P2 批）：对端 remote-exec 前台 Bash
     * 经本键把 OS 进程登记进 [[RemoteExecCancelRegistry]]——host 侧单任务取消
     * （`bg-cancel` 动作）按 jobId 精确杀对端进程树（1/N 判据）。None = 本地
     * 常规调用，零行为变化（默认值兼容全部既有调用方）。
     */
    execKey: Option[String] = None,
    /**
     * **单次 cwd**（S1）：本调用在指定目录起步，**不**写回会话记账（显式单次不污染
     * 默认）。None = 会话记账目录（旧行为起步点）。路径不可用 ⇒ 显式失败（禁静默
     * 回退）。跨设备腿：设备侧会话的路径，绝不与会话记账混用。
     */
    oneShotCwd: Option[String] = None,
    /**
     * **宿主侧已接管的分离作业**（跨设备后台，S1 收口批）：本条 exec 是设备侧代宿主
     * 同步跑的一条后台命令（宿主已摘除 `run_in_background` 并自行等结果/通知）。置位 ⇒
     * 照常出读数（`(cwd:)` 仍是实测真实结束目录），但**不**推进会话记账（后台不回写）。
     * 本机轨恒 false（本机后台走 [[executeBackground]]，压根不进本方法）。
     */
    detached: Boolean = false
  ): IO[ProcessResult] =
    for
      _ <- checkAlive *> touch
      sessionDir <- currentDir.get
      startDir = oneShotCwd.map(_.trim).filter(_.nonEmpty).getOrElse(sessionDir)
      // 观测面只在前台开：后台（含显式 run_in_background）不回写，也就不需要侧信道文件。
      probe <- if isBackground then IO.pure(Option.empty[CwdProbe]) else CwdProbe.create().map(Some(_))
      out <- (for
        result <- runProcess(command, startDir, timeout, health, isBackground, execKey, probe.map(_.target))
        observed <- probe.fold(IO.pure(Option.empty[String]))(_.read)
        // 回写判据单点（见方法注释）：任一条不满足 ⇒ 记账保持原值。
        writable = !isBackground &&
          !detached &&
          !health.exists(_.adoptedAsBackground.get()) &&
          oneShotCwd.forall(_.trim.isEmpty) &&
          result.exitCode == 0
        _ <- if writable then observed.filter(CwdProbe.isUsableDir).fold(IO.unit)(currentDir.set) else IO.unit
      yield
        // 读数面：实测值优先（这条命令实际结束在哪），实测失败则回落到实际起步目录——
        // 绝不把旧记账值冒充成本次读数。
        result.copy(cwd = observed.filter(_.nonEmpty).getOrElse(startDir))).guarantee(probe.fold(IO.unit)(_.cleanup))
    yield out

  /** Start a background job and return its job ID */
  def executeBackground(
    command: String,
    description: Option[String] = None,
    on_complete: Option[Either[Throwable, ProcessResult] => IO[Unit]] = None,
    on_heartbeat: Option[(String, JobHealth) => IO[Unit]] = None,
    jobIdOverride: Option[String] = None,
    // 机制 B：后台硬超时 + 停滞窗口阈值（nebflow.json 可配，默认 Defaults）。
    hardTimeoutMs: Long = Defaults.BashBackgroundHardTimeoutMs,
    stuckWindowSec: Int = Defaults.BashStuckWindowSec,
    // 测试注入用：health check 采样间隔（生产默认 30s）。
    healthCheckIntervalSec: Int = Defaults.BgHealthCheckIntervalSec,
    // 节点完成闸：persistent=true = 服务型
    // （长驻 server）——豁免 B1 idle 杀与 B2 硬超时+停滞杀（idle server 零 CPU
    // 被 5min idle 杀、30min 被硬超时杀对 server 全是误杀）。用户自担：仍可
    // cancel_background_job 显式取消、killSessionProcesses/kill 照常清理、
    // WS 心跳指示器照常可见。心跳保持（可见性不受豁免影响）。
    persistent: Boolean = false,
    // 输出查看：逐行输出汇聚口（BgTaskOutputStore 缓冲 sink，
    // BashTool 后台路径注入）。None = 无缓冲（默认，兼容既有调用方/测试）。
    outputSink: Option[String => Unit] = None,
    /**
     * B1「只提醒」腿的审计出口（见 [[startJobHealthCheck]]
     * 同名参数）：None = 无项目上下文 / spec 直调 ⇒ 只留 `logger.warn`。
     */
    onSlowDetected: Option[String => IO[Unit]] = None,
    /**
     * S1 单次 cwd（Bash 显式 `cwd` 参数的后台面）：本命令在该目录起步；后台任务
     * **不**写回会话记账（见 [[execute]] 回写判据）。None = 会话记账目录。
     */
    oneShotCwd: Option[String] = None,
    /**
     * Merger write exclusion: when present, the job's execution fiber releases
     * the repository write hold at terminal state. `guarantee` runs on
     * completion, error AND cancellation, so every terminal path (normal
     * completion, idle/stall kill, explicit cancel, session reclaim) releases
     * exactly once — no leaked holds. The lock is held for the whole process
     * lifetime, never just the tool-call lifetime.
     */
    releaseAtTerminal: Option[IO[Unit]] = None
  ): IO[String] =
    lifecycleMutex.lock.surround {
      for
        _ <- checkAlive *> touch
        // 终态延迟销毁窗口的禁 spawn 守卫（节点终态后
        // 一律存活 30 分钟再销毁——窗口内允许读取取证、**禁止新 spawn**）。放这里 =
        // 进程真正 spawn 之前（`backgroundExecute`/`runProcess` 之下再无此点），窗口内的
        // 已注册任务照跑、输出照写，不受影响。抛错经 AgentCore.executeTool 的
        // `handleErrorWith` 渲染成 `Tool execution error: <文案>` 回给 LLM（可读、可纠）。
        _ <- BgTaskRegistry.denySpawnIfFinalized(sessionId)
        jobId <- jobIdOverride.fold(IO.randomUUID.map(_.toString.take(8)))(IO.pure)
        deferred <- Deferred[IO, Either[Throwable, ProcessResult]]
        health = new JobHealth(outputSink = outputSink.getOrElse(_ => ()))
        // 生存边界批：spawn 落地即把 pid 补进 running start-meta（崩溃对账判活输入）。
        _ = health.pidListener = Some(pid => BgTaskOutputStore.recordPid(jobId, pid))
        fiber <-
          val body = backgroundExecute(command, deferred, health, on_complete, oneShotCwd)
          releaseAtTerminal.fold(body)(release => body.guarantee(release.attempt.void)).start
        hbFiber <- on_heartbeat match
          case Some(cb) => startHeartbeat(jobId, deferred, health, cb)
          case None => IO.pure(None)
        hcFiber <-
          if persistent then IO.pure(None) // 服务型：不启 B1/B2 看护 fiber（豁免杀）
          else
            startJobHealthCheck(
              jobId,
              deferred,
              health,
              command = command,
              hardTimeoutMs = hardTimeoutMs,
              stuckWindowSec = stuckWindowSec,
              checkIntervalSec = healthCheckIntervalSec,
              onSlowDetected = onSlowDetected
            )
        job = BackgroundJob(
          fiber,
          hbFiber,
          hcFiber,
          deferred,
          command,
          description,
          on_complete,
          health.startedAtMs.get(),
          health
        )
        _ <- backgroundJobs.update(_ + (jobId -> job))
        // ④ 任务图注册观测腿（实例 id + 原因——#1220 行↔图发散定谳腿）。
        _ <- ShellSession.jobGraphLog.info(
          "[bg-job-graph] register",
          "jobId" -> jobId,
          "instance" -> instanceId,
          "session" -> sessionId,
          "cause" -> "executeBackground"
        )
      yield jobId
    }

  /** Query a background job. If complete, remove it and return the result. */
  def getBackgroundResult(jobId: String): IO[Option[Either[Throwable, ProcessResult]]] =
    lifecycleMutex.lock.surround {
      for
        _ <- checkAlive *> touch
        res <- backgroundJobs.get.map(_.get(jobId)).flatMap {
          case None => IO.pure(None)
          case Some(job) =>
            job.deferred.tryGet.flatMap {
              case None => IO.pure(None)
              case Some(result) =>
                // ④ 任务图移除观测腿：正常完成消费（getBackgroundResult 取走式）。
                ShellSession.jobGraphLog.info(
                  "[bg-job-graph] remove",
                  "jobId" -> jobId,
                  "instance" -> instanceId,
                  "session" -> sessionId,
                  "cause" -> "getBackgroundResult"
                ) *> backgroundJobs.update(_ - jobId).as(Some(result))
            }
        }
      yield res
    }

  /**
   * **有界等待原语**（bash overhaul T1，作者令 2026-11-04「用业界成熟做法完整实现，
   * 一步到位」）：等到所列后台任务**全部终态**或**期限到**（先到者），**绝不杀任务、
   * 绝不 cancel**。
   *
   * 业界依据（调研件 §0-1/§4）：DeepSeek Harness 的 `job_output(wait: true,
   * timeout_ms)`——有界等待，等超时不杀 job，直接回「仍在跑」，由完成通知接管。
   * 本方法即那条语义在会话任务图上的执行面（工具面 = `BashTool` wait mode）。
   *
   * 两条腿（id 的归属决定走哪条）：
   *  ① **本会话任务图内**（显式 run_in_background / 前台转后台收编）：逐任务
   *    `BackgroundJob.deferred.get` 与**同一个** `deadlineMs` race；只把**已终态**
   *    的条目放进返回 Map（未终态 = 该 id 缺席，调用方据此渲染 `[still running]`）。
   *    用 `deferred.get` 而不是 `getBackgroundResult`：等待是**观察**，不消费任务图
   *    条目（终态条目的回收仍归完成回调与 5min 清理 fiber，职责不重叠）。
   *  ② **不在本会话任务图里**（设备腿 / 别会话 / 已离开本图）：回落
   *    `BgTaskRegistry.find` 每 `RegistryProbeIntervalMs` 探一次，直到行消失或到期；
   *    行消失 = 终态已由别处记账（终态回调注销）⇒ 从 `BgTaskOutputStore` 取终态
   *    读数与尾段折算回报。
   *
   * 🔴 预算纪律：`deadlineMs` 由调用方（`BashTool` wait mode）按 `ctx.bashConfig
   * .foregroundWaitBudgetMs` 钳好传进来——**本方法不收第二个上限、也不自造**。
   * 🔴 读面纪律：不 `checkAlive`、不取 `lifecycleMutex`、不 `touch`——长等待绝不许
   * 攥住会话锁（否则 cancel/execute 被阻塞）；会话已销毁时任务图读面照常返回空。
   */
  def waitBackgroundResults(
    ids: Seq[String],
    deadlineMs: Long
  ): IO[Map[String, Either[Throwable, ProcessResult]]] =
    val waitMs = math.max(1L, deadlineMs)
    val wanted = ids.toList.map(_.trim).filter(_.nonEmpty).distinct
    if wanted.isEmpty then IO.pure(Map.empty[String, Either[Throwable, ProcessResult]])
    else
      backgroundJobs.get.flatMap { jobs =>
        val inGraph: List[(String, BackgroundJob)] = wanted.flatMap(id => jobs.get(id).map(id -> _))
        val graphIds = inGraph.map(_._1).toSet
        val others = wanted.filterNot(graphIds.contains)
        val graphRaces: List[IO[Option[(String, Either[Throwable, ProcessResult])]]] =
          inGraph.map { case (id, job) =>
            // IO.race 的两种结果同型（都 Option[...]）：fold 合流——Left/Right 都表示
            // 「这一路的结果」，只是赢家不同（deferred 已终态 / 期限先到）。
            IO.race(
              job.deferred.get.map(r => Option(id -> r)),
              IO.sleep(waitMs.millis).as(Option.empty[(String, Either[Throwable, ProcessResult])])
            ).map(_.fold(identity, identity))
          }
        val registryWaits: List[IO[Option[(String, Either[Throwable, ProcessResult])]]] =
          others.map(id => waitOneViaRegistry(id, waitMs))
        // 并行 race：总阻塞上限 = **一个** waitMs（不是每任务各一个）——语义 = 至多
        // 一次 LLM 往返；顺序等待会让 N 个任务叠加成 N×预算（越界即第二个上限）。
        (graphRaces ++ registryWaits).parSequence.map(_.flatten.toMap)
      }
    end if
  end waitBackgroundResults

  /**
   * 注册表腿（不在本会话任务图里的任务，如远端后台任务或跨会话任务）：
   * 事件驱动等待（BgTaskRegistry.awaitCompletion + BgTaskOutputStore.awaitFinalized）
   * 与总预算 race，零 500ms 轮询；到期仍未终态 ⇒ None，终态 ⇒ 从输出留存区取结果。
   */
  private def waitOneViaRegistry(
    jobId: String,
    budgetMs: Long
  ): IO[Option[(String, Either[Throwable, ProcessResult])]] =
    val waitDone = BgTaskRegistry.awaitCompletion(jobId) *> BgTaskOutputStore.awaitFinalized(jobId)
    IO.race(waitDone, IO.sleep(budgetMs.millis)).flatMap {
      case Right(_) => IO.pure(None)
      case Left(_) =>
        BgTaskOutputStore.read(jobId, 0L).map { entry =>
          entry.flatMap { o =>
            if o.status == "running" then None
            else if o.status == "completed" then
              Some(jobId -> Right(ProcessResult(o.output, "", o.exitCode.getOrElse(0), "")))
            else
              Some(
                jobId -> Left(
                  new RuntimeException(o.errorHint.getOrElse(s"job $jobId ended with status '${o.status}'"))
                )
              )
          }
        }
    }

  end waitOneViaRegistry

  /** Get health info for a running background job (does not remove the job). */
  def getBackgroundJobHealth(jobId: String): IO[Option[BackgroundJobHealth]] =
    lifecycleMutex.lock.surround {
      for
        _ <- checkAlive *> touch
        jobs <- backgroundJobs.get
      yield jobs.get(jobId).map { job =>
        val proc = job.health.processRef.get()
        val now = System.currentTimeMillis()
        BackgroundJobHealth(
          isAlive = proc != null && proc.isAlive,
          runningMs = now - job.health.startedAtMs.get(),
          idleMs = now - job.health.lastActivityMs.get(),
          outputLineCount = job.health.outputLineCount.get(),
          command = job.command
        )
      }
    }

  /**
   * death-watch 活性探针（P2 批）：读任务终态/进程活性**原始读数**——
   * 不 touch、不过 checkAlive、不建会话（探针失败绝不拖垮被测会话）。
   * None = 本会话名下无此任务；Some(complete, alive)：
   *   - complete = deferred 已落终态（完成回调可能已在飞）；
   *   - alive    = OS 进程可验证存活。
   * 判读纪律（BgTaskLiveness 单点）：alive=false ⇒ 可验证已死；complete 不构成
   * 进展信号（死亡判据只看内核进程事实，零墙钟）。
   */
  /**
   * 后台任务活性探针（death-watch P2 批）。返回：
   *   - None ⇒ 任务不在本会话任务图（行指向错会话——结构性绝路证据）；
   *   - Some(probe) ⇒ probe.done = deferred 已落终态；probe.handlePresent = OS
   *     进程句柄已落 [[JobHealth.processRef]]（spawn 在飞 = **false**——句柄缺席
   *     不是死证，executeBackground 先注册任务图/行、后落句柄，存在毫秒级窗口；
   *     误判 Dead 会把刚起的活任务收割掉）；probe.alive = 句柄在且内核存活。
   */
  final case class JobLivenessProbe(done: Boolean, handlePresent: Boolean, alive: Boolean)

  def probeJobLiveness(jobId: String): IO[Option[JobLivenessProbe]] =
    backgroundJobs.get.flatMap { jobs =>
      jobs.get(jobId) match
        case None => IO.pure(None)
        case Some(job) =>
          job.deferred.tryGet.flatMap { done =>
            val proc = job.health.processRef.get()
            IO.pure(Some(JobLivenessProbe(done.isDefined, proc != null, proc != null && proc.isAlive)))
          }
    }

  /**
   * bgguard 批（fixbgdup 第 2 阶段 · 裁定 2026-12-01 08:45）：本会话仍在运行的**同一条
   * 命令**（[[RunningDuplicate]]，取 startedAtMs 最早一条）。
   *
   *   - 「仍在运行」= `deferred.tryGet` 未落终态（[[BackgroundJob.isComplete]] 同源——
   *     已完成未消费的条目在任务图里但不算在跑；等待/取消路径另有消费面，不经此探针）；
   *   - 命令同一性 = 整条命令去首尾空白后**逐字相同**（不归一化、不比语义）；
   *   - 探针纪律与 [[probeJobLiveness]] 同款：不 touch、不过 checkAlive、不锁
   *     lifecycleMutex（纯只读，绝无副作用；终态延迟销毁窗口内同样可读）；
   *   - 会话私有任务图 ⇒ 天然跨会话隔离（跨会话同命令不命中）。
   */
  def findRunningSameCommand(command: String): IO[Option[RunningDuplicate]] =
    val wanted = command.trim
    if wanted.isEmpty then IO.pure(None)
    else
      backgroundJobs.get.flatMap { jobs =>
        jobs.toList
          .collect { case (id, job) if job.command.trim == wanted => id -> job }
          .traverse { case (id, job) => job.deferred.tryGet.map(terminal => (id, job, terminal.isEmpty)) }
          .map { candidates =>
            candidates
              .collect { case (id, job, true) =>
                RunningDuplicate(id, job.command, job.description, job.startedAtMs)
              }
              .minByOption(_.startedAtMs)
          }
      }

  /** List background jobs with completion status */
  def listBackgroundJobs(): IO[List[(String, Boolean, String)]] =
    lifecycleMutex.lock.surround {
      for
        _ <- checkAlive *> touch
        jobs <- backgroundJobs.get
        res <- jobs.toList.traverse { case (id, job) =>
          job.isComplete.map((id, _, job.command))
        }
      yield res
    }

  /**
   * Cancel a background job by its ID.
   * Kills the underlying process (if still alive), cancels all fibers, and removes the job.
   * Returns true if the job was found and cancelled, false if already gone/completed.
   */
  def cancelBackgroundJob(jobId: String): IO[Boolean] =
    lifecycleMutex.lock.surround {
      for
        _ <- checkAlive *> touch
        res <- backgroundJobs.get.map(_.get(jobId)).flatMap {
          case None => IO.pure(false)
          case Some(job) =>
            job.isComplete.flatMap {
              case true => IO.pure(false)
              case false =>
                // 1) Kill the underlying OS process directly (not relying on fiber cancellation)
                val killProcess =
                  val proc = job.health.processRef.get()
                  if proc != null && proc.isAlive then ProcessTree.killProcessTree(proc)
                  else IO.unit
                // 2) Complete the deferred so any waiters get the cancellation signal
                val completeDeferred =
                  job.deferred.complete(Left(new InterruptedException("Cancelled"))).attempt.void
                // 3) Cancel the cats-effect fibers (command + heartbeat + health check)
                val cancelFibers =
                  job.fiber.cancel *> job.heartbeatFiber.traverse(_.cancel) *> job.healthCheckFiber.traverse(_.cancel)
                // 4) Remove from map
                // ④ 任务图移除观测腿：显式取消（cancelBackgroundJob 取走式）。
                val remove =
                  ShellSession.jobGraphLog.info(
                    "[bg-job-graph] remove",
                    "jobId" -> jobId,
                    "instance" -> instanceId,
                    "session" -> sessionId,
                    "cause" -> "cancelBackgroundJob"
                  ) *> backgroundJobs.update(_ - jobId)

                killProcess *> completeDeferred *> cancelFibers *> remove.as(true)
            }
        }
      yield res
    }

  /**
   * 机制 E：杀本 session 全部存活 OS 进程树（前台 + 后台 runProcess 注册的
   * 进程）。幂等 no-op（无注册进程时）。与 kill() 的区别：kill() 只取消后台任务
   * fiber 并 complete deferred，不碰前台进程——而前台进程卡在 IO.blocking 上时
   * fiber 取消无效（B9 盲区 4），必须在此直接 killProcessTree。
   */
  def killActiveProcesses(): IO[Unit] =
    lifecycleMutex.lock.surround {
      activeProcesses.getAndSet(Set.empty).flatMap { procs =>
        procs.toList.traverse_(p => ProcessTree.killProcessTree(p))
      }
    }

  /**
   * Kill this session: cancel all background jobs and cleanup fiber.
   *  Serialised with lifecycleMutex to prevent executeBackground from adding
   *  jobs after we read the map.
   *
   * 机制 E：kill 现在也杀后台任务的 OS 进程树（原实现只 cancel fiber——
   * IO.blocking 取消不中断线程，后台命令进程残留）。前台进程由
   * killActiveProcesses 单独处理（killSessionProcesses 组合两者）。
   */
  def kill(): IO[Unit] =
    lifecycleMutex.lock.surround {
      for
        _ <- isAlive.set(false)
        jobs <- backgroundJobs.getAndSet(Map.empty)
        // ④ 任务图移除观测腿：会话 kill 清空（含未完成任务——结构性移除点）。
        _ <- jobs.toList.traverse_ { case (jobId, job) =>
          val proc = job.health.processRef.get()
          ShellSession.jobGraphLog.info(
            "[bg-job-graph] remove",
            "jobId" -> jobId,
            "instance" -> instanceId,
            "session" -> sessionId,
            "cause" -> "kill"
          ) *>
            (if proc != null && proc.isAlive then ProcessTree.killProcessTree(proc) else IO.unit) *>
            job.deferred.complete(Left(new InterruptedException("Session killed"))).attempt.void *>
            job.fiber.cancel *>
            job.heartbeatFiber.traverse(_.cancel) *>
            job.healthCheckFiber.traverse(_.cancel) *>
            job.fiber.join.void.timeout(5.seconds).attempt.void
        }
        _ <- cleanupFiber.cancel *> cleanupFiber.join.void.timeout(5.seconds).attempt.void
      yield ()
    }

  // ------------------------------------------------------------------
  // Internals
  // ------------------------------------------------------------------

  /**
   * 命令输出窗口（bash overhaul T5，作者令 2026-11-04「组织优化 bash」；取代
   * 2026-11-04 内存即时缓解批 M3 的「首 64KB + 尾 64KB」双窗）。
   *
   * 口径统一：构建/测试日志的价值集中在**尾部错误**——窗口只保**尾**段（最后
   * `Defaults.BashTailLines` 行、`Defaults.BashTailBytes` 字节，行粒度回退，取小），
   * 一旦累计输出越过保留预算，从该点起把**完整输出**（含已读头段）镜像溢写进
   * `<java.io.tmpdir>/stand-bash-<epochMs>-<rand>.log`，回执末行回路径。改前
   * M3 保「首+尾」会把 11MiB 流的头部约 2MB 也灌进上下文（构建日志头部通常是
   * 无害的启动横幅），T5 头部只进溢写文件、不进上下文。堆占用与输出总量解耦
   * 的目标不变（100MB 输出堆增长 ≤1MB，`ShellOutputSpillSpec` 红绿双侧实测）。
   */
  private val OutputTailKeepLines = Defaults.BashTailLines
  private val OutputTailKeepBytes = Defaults.BashTailBytes

  private val isWindows: Boolean =
    sys.props.getOrElse("os.name", "").toLowerCase.contains("win")

  // ── 字符集探测参数（2026-10-25 非阻塞化改造）──────────────────────────
  // 零超时纪律：预算窗是「等数据的轮询上限」，不是 wall-clock 判死——数据一到
  // 立即走（再等一个静默窗确认突发完整），零数据则按 UTF-8 放行兜底。
  private val ProbeSize = 4096
  private val ProbePollMs = 25L // 轮询节奏，与 readStream 主体同款
  private val ProbeQuietWindowMs = 50L // 首批字节后的静默窗：窗内无新字节即定案
  private val ProbeBudgetMs = 500L // 零数据等待上限；窗满 → UTF-8 兜底放行

  /**
   * 探测门（可注入）：companion 覆写优先（spec 在 Mac 上注入 `Some(true)` 跑
   * 真探测逻辑），否则跟随真实平台。生产路径两个取值行为不变。
   */
  private def charsetProbeEnabled: Boolean =
    ShellSession.charsetProbeGateOverride.get().getOrElse(isWindows)

  /**
   * Find Git Bash on Windows. Git for Windows is a declared dependency.
   * Resolution chain lives on the companion (ShellSession.resolvedBashPath)
   * so the boot-time dependency probe reads the same single source.
   */
  private lazy val windowsBashPath: String = ShellSession.resolvedBashPath

  private def buildProcessBuilder(
    command: String,
    cwd: String,
    cwdProbe: Option[java.nio.file.Path] = None
  ): ProcessBuilder =
    // On Mac/Linux: bash -c "command" — straightforward.
    // On Windows: bash -s — read commands from stdin. This avoids Java
    // ProcessBuilder's Windows argument quoting (which uses \" to escape
    // embedded double quotes) being misinterpreted by Cygwin/MSYS2 bash's
    // argument parser, causing commands with quotes, &&, ||, or newlines
    // to be mangled.
    val bashPath = if isWindows then windowsBashPath else "bash"
    val plain: ProcessBuilder =
      if isWindows then
        // Bundled MinGit bash (Team #11): MinGit has no bin/bash.exe wrapper
        // that would assemble the MSYS environment, so run it as a LOGIN
        // shell (-l) — /etc/profile then builds PATH from MSYSTEM=MINGW64
        // (mingw64/bin holds git.exe) and inherits the Windows PATH. System
        // Git installs keep the plain form (their bin/bash.exe wrapper
        // already does this setup).
        if ShellSession.isBundledBash then
          val bundled = new ProcessBuilder(bashPath, "-l", "-s")
          bundled.environment().put("MSYSTEM", "MINGW64")
          bundled
        else new ProcessBuilder(bashPath, "-s")
      else new ProcessBuilder(bashPath, "-c", command)
    // 执行环境 provider 接缝（design §1.1 F11：**接缝不是围栏，是接入点**）。
    // 缺省 provider=host ⇒ SandboxRuntime.current =
    // `SandboxBackend.Host`，wrap 恒 None ⇒ 走 plain（宿主路径**不再包裹**）；
    // provider=local-process ⇒ Seatbelt 后端，wrap 返回 sandbox-exec 包裹 argv
    // （§4.5 回退点，切 provider 即恢复）。**本调用点保留为唯一 wrap 接缝**：容器/VM
    // 执行面的 Bash 命令未来必须从同一处注入（「一处切换、全量生效」的机械支点）。
    // 非宿主 provider 若不可用，BashTool.call 已在入口显式失败（绝不静默回落宿主）。
    //
    // Windows 同缝（debt-scala-final 批 2026-12-03）：旧形态 `!isWindows && …` 把
    // wrap 接缝整个关在 Windows 之外 ⇒ 回退机制在 Windows 无机械支点（测试桩注入
    // 包裹后端也接不进来）。Windows 不具备直接 exec POSIX-argv 的能力（CreateProcess
    // 不认 `/bin/echo`）⇒ 包裹 argv 经**同一条 bash** 执行（MSYS 内 `/bin/echo` 等
    // POSIX 路径真实存在；逐 token 单引号拼接）。生产 provider 面在 Windows 仍恒为
    // host / fail-closed（Seatbelt probe 的 isMac 早退不变）⇒ 本臂对生产执行零影响，
    // 只是让「切 provider 即恢复包裹」的接缝在 Windows 可插拔。
    val pb: ProcessBuilder =
      if sandbox.exists(_.enabled) then
        nebflow.core.sandbox.SandboxRuntime.current.wrap(List("bash", "-c", command), sandbox.get) match
          case Some(wrapped) =>
            if isWindows then
              val quoted = wrapped.map(w => s"'$w'").mkString(" ")
              val throughBash =
                if ShellSession.isBundledBash then
                  val b = new ProcessBuilder(bashPath, "-l", "-c", quoted)
                  b.environment().put("MSYSTEM", "MINGW64")
                  b
                else new ProcessBuilder(bashPath, "-c", quoted)
              throughBash
            else new ProcessBuilder(wrapped*)
          case None => plain
      else plain
    // cwd 判定（T2）：不存在 / 非法 ⇒ **显式失败**。
    // 旧行为（`cwd == null || cwd.isEmpty || !exists` ⇒ 回退 user.home）已删除——
    // 它把工作目录不可用伪装成命令执行成功（命令在 home 里静默跑）。诊断三件套
    // （原始入参 / 解析后绝对路径 / 触发点）见 InvalidCwdError。
    val safeCwd = ShellSession.resolveCwdOrFail(cwd, ShellSession.CwdSiteBuildProcessBuilder)
    pb.directory(new File(safeCwd))
    if isWindows then
      pb.redirectInput(ProcessBuilder.Redirect.PIPE)
      // Force UTF-8 for Python's C runtime (Git Bash itself is already UTF-8).
      val env = pb.environment()
      env.put("PYTHONUTF8", "1")
      env.put("PYTHONIOENCODING", "utf-8")
    else pb.redirectInput(new File("/dev/null"))
    // Secrets-consumption batch (2026-10-01): the C-case allowlisted injection.
    // 🔴 The ONE spawn point for all agent Bash traffic (foreground, background
    // and the post-command `pwd` re-read all reach this method through
    // `runProcess`), so a credential enters a command environment here and
    // nowhere else. An empty `secretEnv` (the default) leaves the environment
    // exactly as it was — the inherited parent environment, unfiltered, as
    // before this batch.
    if secretEnv.nonEmpty then secretEnv.foreach { case (k, v) => pb.environment().put(k, v) }
    // 环境品牌围栏（缺陷五）：非 nebflow 品牌摘 NEBFLOW_GATEWAY_PORT、写本品牌
    // 专属名（stand 构建 = STAND_GATEWAY_PORT）。判据单点 = ShellEnvCordon。
    val cordon = ShellEnvCordon.decide(
      pb.environment().keySet().toArray.map(_.toString).toSet,
      nebflow.shared.Branding.envPrefix,
      ShellEnvCordon.port
    )
    cordon.removals.foreach(k => pb.environment().remove(k))
    cordon.additions.foreach { case (k, v) => pb.environment().put(k, v) }
    // S1 观测面（[[CwdProbe]]）：只把**路径**交给本进程的 shell（trap 里按变量名取），
    // 不传任何值。无观测面 = 环境逐字节不变（后台腿零痕迹）。
    cwdProbe.foreach(p => pb.environment().put(CwdProbe.EnvName, p.toString))
    pb.redirectErrorStream(false) // stdout/stderr separated
    pb

  end buildProcessBuilder

  private[tools] val SleepCommandRe = """\bsleep\s+\d+""".r

  /**
   * Foreground no-progress ceiling. A foreground command
   * that makes NO progress — no new output AND no CPU progress within a
   * single sample window (see Defaults.ForegroundCpuProgressNanos) — for this
   * long is killed with an informative error: it is almost certainly waiting
   * for interactive input or hung on something the agent cannot see. Commands
   * that keep producing output, or that burn real CPU every window (builds,
   * test suites), run on; sleep-like commands are excluded (#319: `sleep N`
   * foreground must complete).
   *
   * 验收项 3 修复：判据是**窗口增量**——每次比较的都是「本窗」烧掉的
   * CPU，基线在每个分支都推进，见 `foregroundNoProgressWatch`。
   *
   * 采样窗与判死窗口可经 system prop 缩短（kill-switch 先例），供下游真实形态复现 /
   * 验收把 10min 级单臂压到分钟级——见 Defaults.ForegroundSampleIntervalMs /
   * Defaults.ForegroundNoProgressTimeoutMs。
   */
  private def ForegroundSampleInterval: FiniteDuration = Defaults.ForegroundSampleIntervalMs.millis
  private def ForegroundNoProgressTimeout: FiniteDuration = Defaults.ForegroundNoProgressTimeoutMs.millis

  private val shellLogger = NebflowLogger.forName("nebflow.shell")

  /**
   * Minimum CPU delta (nanos) during sampling to consider a process "active".
   * 10ms of CPU work in 2s means the process is computing, not waiting for input.
   * private[tools]（机制 D）：BashTool 活动桥接的 hasProgress 与后台停滞
   * 探测（2s 采样窗）共用此常量。
   *
   * 卡死判据换轴（阈值解耦）：前台 no-progress ceiling **不再**用本
   * 常量——10ms/30s = 0.033% 单核，任何有偶发唤醒的进程都能越过（实测教训在案：
   * 真实前台长跑命令曾以数倍阈值的微动解除 10 分钟安全网）。ceiling 改用
   * Defaults.ForegroundCpuProgressNanos（1s/30s 窗 = 3.3% 单核，与采样窗同量纲）。
   *
   * I2（**T7**）：取值收敛到**唯一取数点**
   * `Defaults.CpuActiveThresholdNanos`（system prop `nebflow.shell.cpuActiveThresholdNanos`，
   * 默认 `10000000` ns = 10ms/采样窗 = **旧行为现行取值**，每次调用现读）——本名降为
   * delegating def，**零调用点改动**（本文件 B1/B2 判据 + `BashTool` 活动桥共三处消费点
   * 逐字不变）。设计提案值 `1e9`（与前台 `ForegroundCpuProgressNanos` 重新对齐）归 I5
   * 翻值。🔴 本处**禁再出现独立字面量**（阈值唯一取值点纪律，§1.3）。
   */
  private[tools] def CpuActiveThresholdNanos: Long = Defaults.CpuActiveThresholdNanos

  /** Sum total CPU duration (nanos) of a process and all its descendants. */
  private[tools] def sampleProcessCpuTime(proc: Process): Long =
    val handle = proc.toHandle
    def cpuNanos(ph: ProcessHandle): Long =
      val opt = ph.info().totalCpuDuration()
      if opt.isPresent then opt.get().toNanos else 0L
    // Method 1: ProcessHandle descendants API
    val viaHandle = cpuNanos(handle) + handle.descendants().toScala(List).map(cpuNanos).sum
    // Method 2: ps-based enumeration (more reliable for deep trees on macOS, e.g. sbt → sh → java)
    val viaPs = if !isWindows then sampleCpuTimeViaPs(proc.pid) else 0L
    math.max(viaHandle, viaPs)

  /**
   * Enumerate all descendant PIDs via `ps` and sum their CPU time through
   * the ProcessHandle API (nanosecond precision). More reliable than
   * `ProcessHandle.descendants()` which may miss deeply nested processes.
   */
  private def sampleCpuTimeViaPs(rootPid: Long): Long =
    try
      val pb = new ProcessBuilder("ps", "-A", "-o", "pid=,ppid=,time=")
      pb.redirectInput(new File("/dev/null"))
      pb.redirectOutput(ProcessBuilder.Redirect.PIPE)
      pb.redirectErrorStream(true)
      val psProc = pb.start()
      val ok = psProc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
      if !ok then
        psProc.destroyForcibly()
        0L
      else
        val output = new String(psProc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
        psProc.getInputStream.close()
        sumCpuTimeFromProcessTree(output, rootPid)
    catch case _: Exception => 0L

  /**
   * Parse `ps -A -o pid=,ppid=,time=` output, build process tree, and sum the
   * kernel-reported cumulative CPU of root + all descendants.
   *
   * Completion requirement: the `time` column is the ONLY CPU
   * source that covers GRANDCHILDREN on macOS — ProcessHandle
   * .totalCpuDuration() is only implemented for the current JVM process
   * there (empirically: 1 of allProcesses() reports it). Tree-blind sampling
   * false-killed redirected-output jobs whose work runs in a forked child
   * (sbt run, Maven exec) even after the tree-aware enumeration "fix".
   * `time` format: macOS `MM:SS.cc` (centisecond granularity — 10ms, equal
   * to CpuActiveThresholdNanos; a busy child accrues ~2s per 2s sample
   * window), Linux `[[dd-]hh:]mm:ss`.
   */
  private def sumCpuTimeFromProcessTree(psOutput: String, rootPid: Long): Long =
    case class ProcEntry(ppid: Long, cpuNanos: Long)
    val procs = scala.collection.mutable.Map.empty[Long, ProcEntry]
    for line <- psOutput.linesIterator do
      val parts = line.trim.split("\\s+")
      if parts.length >= 3 then
        parts(0).toLongOption.foreach { pid =>
          parts(1).toLongOption.foreach { ppid =>
            procs(pid) = ProcEntry(ppid, parsePsTimeToNanos(parts(2)))
          }
        }
    val childrenMap = scala.collection.mutable.Map.empty[Long, List[Long]]
    procs.foreach { case (pid, e) =>
      childrenMap(e.ppid) = pid :: childrenMap.getOrElse(e.ppid, Nil)
    }
    def collect(pid: Long): List[Long] =
      childrenMap.getOrElse(pid, Nil).flatMap(child => child :: collect(child))
    (rootPid :: collect(rootPid)).map(pid => procs.get(pid).map(_.cpuNanos).getOrElse(0L)).sum

  end sumCpuTimeFromProcessTree

  /**
   * `[[dd-]hh:]mm:ss[.cc]` → nanos. Returns 0 on unparseable input (ps format
   * drift degrades to "no signal seen", never crashes the detector).
   */
  private def parsePsTimeToNanos(t: String): Long =
    try
      val (days, rest) = t.split("-").toList match
        case d :: r if r.nonEmpty => (d.toLong, r.mkString("-"))
        case other => (0L, other.mkString)
      val units = rest.split(":").map(_.trim).filter(_.nonEmpty).map(_.toDouble)
      // rightmost = seconds, then minutes, hours
      var secs = 0.0
      var mult = 1.0
      units.reverse.foreach { u =>
        secs += u * mult
        mult *= 60.0
      }
      ((days * 86400.0 + secs) * 1e9).toLong
    catch case _: Exception => 0L

  private def runProcess(
    command: String,
    cwd: String,
    timeout: FiniteDuration,
    health: Option[JobHealth] = None,
    isBackground: Boolean = false,
    execKey: Option[String] = None,
    /**
     * S1 观测面（[[CwdProbe]]）：Some = 本条命令在最前面追加一行 EXIT trap，把
     * 真实结束目录写进该侧信道文件。None = 逐字节旧形态（后台腿）。
     */
    cwdProbe: Option[java.nio.file.Path] = None
  ): IO[ProcessResult] =
    // 命令文本只在这里包装一次：`-c` 腿与 `-s`（stdin）腿必须拿到**同一份**文本，
    // 否则 Windows 上 trap 会丢（观测面静默失效）。
    val script = CwdProbe.script(command, cwdProbe, isWindows)
    IO.blocking {
      try buildProcessBuilder(script, cwd, cwdProbe).start()
      catch
        case e: java.io.IOException =>
          throw new java.io.IOException(
            if isWindows then
              "bash.exe not found. The Bash tool requires Git for Windows.\n" +
                "Install it from https://git-scm.com/download/win or re-run the " +
                nebflow.shared.Branding.productName + " installer."
            else "bash not found in PATH. Please install bash (e.g. apt install bash).",
            e
          )
    }.bracket { proc =>
      val h = health.getOrElse(new JobHealth())
      // 生存边界批：processRef 落地同点补记 pid（pidListener 由 executeBackground
      // 装配 → BgTaskOutputStore.recordPid 写进 running start-meta；前台无监听
      // = no-op）。
      val storeProc = IO { h.processRef.set(proc); h.notePid(proc.pid()) }
      // 机制 E：进程启动即注册进 session 活动表（前台 + 后台），bracket
      // release 注销——restart/Stop 时 killSessionProcesses 靠它杀进程树。
      val registerActive = activeProcesses.update(_ + proc)
      // P2 bg-cancel 对端登记：execKey 非空（对端 remote-exec 且 host 下发了
      // bgJobId）时进程同时登记进 RemoteExecCancelRegistry——host 经 `bg-cancel`
      // 动作按 jobId 精确杀树（1/N 判据）；release 对称注销（bracket 保证）。
      val registerExec = execKey.fold(IO.unit)(RemoteExecCancelRegistry.register(_, proc))
      // On Windows, write the command to bash's stdin (bash -s mode), then
      // close stdin to signal EOF. This avoids Java ProcessBuilder's Windows
      // argument quoting which mangles double quotes and special characters.
      val writeStdin = IO {
        if isWindows then
          try
            val os = proc.getOutputStream()
            os.write(script.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            os.close()
          catch case _: java.io.IOException => ()
      }
      val stdoutIO = IO.blocking(
        readStream(
          proc.getInputStream,
          line =>
            // Health tracking uses the local health tracker (h), not the
            // outer health — ensures stuck detection works even when caller
            // passed health = None.
            h.lastActivityMs.set(System.currentTimeMillis())
            h.outputLineCount.incrementAndGet()
            // 输出查看：行序按读取到达序（stdout/stderr 两读线程并发，全局
            // 近似行序——简洁优先，不做流间严格排序）。
            h.outputSink(line)
          ,
          isProcessExited = () => !proc.isAlive
        )
      )
      val stderrIO = IO.blocking(
        readStream(
          proc.getErrorStream,
          line =>
            h.lastActivityMs.set(System.currentTimeMillis())
            h.outputLineCount.incrementAndGet()
            h.outputSink(line)
          ,
          isProcessExited = () => !proc.isAlive
        )
      )
      // #22: stream readers are poll-based (see readStream) — a process-exit
      // grace bounds them even when an orphaned grandchild keeps holding the
      // pipes. waitIO stays a plain blocking wait (proc death always ends it).
      val waitIO: IO[Int] = IO.blocking {
        proc.waitFor()
        proc.exitValue()
      }

      // ── Stuck process detection (REMOVED) ─────────────────────────────
      // 原 M3「后台 30 s 停滞探测杀」（grace 30s + 2s CPU 采样窗 → killProcessTree）
      // 已**整块删除**，零新增替代机制：挂死反馈时延 30s → 300s，由 B1
      // （`startJobHealthCheck` 的 idle 判据）承担；300s 兜为**现读既有行为**。
      //
      // 🔴 覆盖带代价（现读在案）：M3 删后存在两条**无自动接手者**
      // 的带——①「前 30s 零输出 ∧ CPU 率 ∈ (0.333, 5] ms/s」；② `persistent=true`
      // 服务型（B1/B2 整条跳过，M3 是其现读唯一杀器）。二者均为已知情接受项。
      //
      // Sleep-like commands are excluded — they legitimately produce no
      // output while their timer runs.
      val isSleepLike = SleepCommandRe.findFirstIn(command).isDefined

      // Set when WE killed the tree (vs. natural exit) so the result carries the
      // informative TimeoutException instead of a bare exit code.
      // （#3 删后唯一写点 = 前台 no-progress ceiling 下方 `stuckFlag.set(true)`。）
      val stuckFlag = Ref.unsafe[IO, Boolean](false)

      // ── Foreground no-progress ceiling ────────────────
      // A foreground command that produces no output and makes no CPU progress
      // *within a sample window* for ForegroundNoProgressTimeout is killed —
      // interactive prompts / hung waits would otherwise freeze the agent's
      // turn forever (default timeout is 365.days). Progress (output OR a
      // window CPU increment over Defaults.ForegroundCpuProgressNanos) resets
      // the window, so long builds and test suites run to completion
      // (#319 preserved).
      // main-agent-nonblocking 批（2026-10-21 作者裁定）语义收缩：默认前台预算
      // （ForegroundWaitBudgetMs = 300s）< 本 ceiling（600s）⇒ 缺省面本 ceiling
      // 结构性不可达（预算到点先转后台）；剩余管辖 = 前台阶段真挂死兜底（仅当
      // 作者把预算调大于 600s）+ 收编即退役（adoptedAsBackground 旗，见下）。
      def foregroundNoProgressWatch: IO[Unit] =
        def watch(lastLines: Int, lastCpu: Long, idleMs: Long): IO[Unit] =
          IO.sleep(ForegroundSampleInterval) *> IO {
            val alive = proc.isAlive()
            val lines = h.outputLineCount.get()
            val cpu = if alive then sampleProcessCpuTime(proc) else 0L
            (alive, lines, cpu)
          }.flatMap { (alive, lines, cpu) =>
            // main-agent-nonblocking 批（2026-10-21 作者裁定「主 agent 一点不能
            // 阻塞」）：本前台执行已被收编为后台任务 ⇒ ceiling **立即退役**（下一
            // 采样窗静默退出，不再杀树）。语义收缩后本 ceiling 的剩余管辖面 = 仅
            // 前台阶段（默认预算 300s < 本 ceiling 600s ⇒ 缺省面结构性不可达，
            // 自然消亡；作者把预算调大于 600s 时作为前台真挂死兜底保留）。后台
            // 任务的停滞面归 B1（只提醒）/ B2（已被 NoHardTimeout 哨兵豁免）。
            if h.adoptedAsBackground.get() then
              shellLogger.info(
                s"Foreground no-progress ceiling retired — command adopted as background job: ${command.take(80)}"
              )
            else if !alive then IO.unit
            // Strictly-greater: macOS `ps` time quantizes to centiseconds —
            // one quantum (10ms) EQUALS the bridge's threshold.
            // 换轴（阈值解耦）：本 ceiling 的「有 CPU 进展」判据改用
            // Defaults.ForegroundCpuProgressNanos（1s / 30s 采样窗 ≈ 3.3% 单核，
            // 与采样窗同量纲），**不再**共用 BashTool 活动桥接的 10ms 常量：后者
            // 10ms/30s = 0.033% 单核，进程一有偶发唤醒就解除窗口（事故实证：该
            // 前台命令凭 CPU 微动（5.4 倍阈值）绕过了本条 10 分钟安全网，跑了 2h50m）。
            // 真正在算的进程（构建/测试）一个 30s 窗烧掉远超 1s CPU → 照常续跑。
            //
            // 验收项 3 修复：`lastCpu`/`lastLines` 是**上一个采样窗**的
            // 基线，两条分支都推进 ⇒ 上面的差值是**本窗增量**，不是「自上次重置以来的
            // 累计量」。旧实现只在重置分支推进 `lastCpu`，于是每窗比较的是跨窗累加值：
            // 事故速率 1.786 ms/s 只需 19 窗就能累过 1s 门槛 ⇒ 每 ~19 窗重置一次，
            // 10 分钟安全网（20 窗）永不触发（有效门槛被压到 1.754 ms/s，声明值 33.3 ms/s）。
            else if lines > lastLines || (cpu - lastCpu) > Defaults.ForegroundCpuProgressNanos then
              watch(lines, cpu, 0L) // 有进展（输出 / 本窗 CPU 超门槛）→ 重置判死窗口
            else if idleMs + ForegroundSampleInterval.toMillis >= ForegroundNoProgressTimeout.toMillis then
              // 死日志修复：原为 `IO.delay(shellLogger.warn(...))`——warn 已返回
              // IO[Unit]，再包一层得到 IO[IO[Unit]]，内层日志永不执行（看护路径静默无日志）。
              shellLogger.warn(
                s"Foreground command idle for ${(idleMs + ForegroundSampleInterval.toMillis) / 1000}s " +
                  s"(no output, no CPU progress) — killing: ${command.take(80)}"
              ) *> stuckFlag.set(true) *> ProcessTree.killProcessTree(proc)
            // 无进展：仍要推进基线，否则下一窗比较的是累计值而非本窗增量（见上）。
            else watch(lines, cpu, idleMs + ForegroundSampleInterval.toMillis)
          }
        // lastCpu 基线自 0 起 = 进程出生时的 CPU（新进程出生时 CPU 为 0）——首窗
        // 比较的同样是「本窗增量」（出生 → 首次采样），与后续各窗口径一致。
        watch(h.outputLineCount.get(), 0L, 0L)
      end foregroundNoProgressWatch

      // ── Hard timeout watchdog ──────────
      // `.timeout` over the three IO.blocking reads below is SOFT: IO.blocking
      // cannot be interrupted, so the TimeoutException only surfaces after the
      // reads return — i.e. after every pipe-holding descendant exits. In the
      // incident the explicit 10-min timeout fired at 20:45 but the tool
      // returned at 21:12 because an orphaned sbt→java test JVM kept the pipe
      // open. The watchdog kills the whole tree AT the deadline: pipes hit
      // EOF, reads unblock, and the timeout surfaces within milliseconds.
      val timeoutWatchdog =
        IO.sleep(timeout) *>
          // 死日志修复：去掉外层 IO.delay（内层 IO 永不执行）。杀树顺序不变。
          shellLogger.warn(
            s"Command timeout (${timeout.toSeconds}s) reached — killing process tree: ${command.take(80)}"
          ) *>
          ProcessTree.killProcessTree(proc)

      for
        _ <- storeProc
        _ <- registerActive
        _ <- registerExec
        _ <- writeStdin

        // (#3 删) 原 M3 停滞探测 fiber 已整块移除——此处无 detector fiber。
        noProgressFiber <- (if !isBackground && !isSleepLike then foregroundNoProgressWatch else IO.unit).start
        watchdogFiber <- timeoutWatchdog.start

        // Main execution: read stdout/stderr and wait for process completion
        result <- (stdoutIO, stderrIO, waitIO)
          .parMapN { (out, err, code) =>
            ProcessResult(out, err, code, cwd)
          }
          .timeout(timeout)

        // Cleanup: cancel the watchdog / ceiling fibers
        _ <- watchdogFiber.cancel
        _ <- noProgressFiber.cancel

        // Check if the process was killed by the foreground no-progress ceiling
        // （#3 删后 `stuckFlag` 的唯一写点 = 前台 ceiling ⇒ `wasStuck` 恒为前台语义）。
        wasStuck <- stuckFlag.get
        finalResult <-
          if wasStuck then
            IO.raiseError(
              new TimeoutException(
                "Command produced no output and no CPU progress for " +
                  ForegroundNoProgressTimeout.toSeconds + " seconds (foreground no-progress ceiling)." +
                  " This command likely requires interactive terminal input (or is hung). " +
                  "Use a non-interactive alternative, pass an explicit timeout, or run it " +
                  "manually in your terminal."
              )
            )
          else IO.pure(result)
      yield finalResult
      end for
    } { proc =>
      // 先注销再 killProcessTree（进程已退出时是幂等 no-op）——避免
      // killSessionProcesses 在 release 中途并发读到已收尾的进程。
      activeProcesses.update(_ - proc) *>
        execKey.fold(IO.unit)(RemoteExecCancelRegistry.unregister(_)) *>
        ProcessTree.killProcessTree(proc)
    }

  private def backgroundExecute(
    command: String,
    deferred: Deferred[IO, Either[Throwable, ProcessResult]],
    health: JobHealth,
    on_complete: Option[Either[Throwable, ProcessResult] => IO[Unit]] = None,
    /** S1 单次 cwd（见 [[executeBackground]]）：后台不写回记账。 */
    oneShotCwd: Option[String] = None
  ): IO[Unit] =
    // Background jobs have no timeout — they run until completion or cancellation.
    // The idle-timeout health check may kill the process and complete the deferred
    // with a TimeoutException before execute() returns; in that case the on_complete
    // callback must receive the TimeoutException (not the raw exit-137 result) so
    // the agent gets a descriptive timeout message.
    execute(command, 365.days, Some(health), isBackground = true, oneShotCwd = oneShotCwd).attempt.flatMap { result =>
      deferred.tryGet.flatMap {
        case Some(existing) if existing.isLeft =>
          // Deferred already completed with an error (idle timeout, process death, etc.)
          // — use that error for the callback instead of the raw execute result.
          deferred.complete(result).void *>
            on_complete.fold(IO.unit) { cb =>
              IO.delay(cb(existing))
                .flatten
                .handleErrorWith(e =>
                  // 死日志修复：回调失败路径原为 IO.delay(warn(...)) —— 静默无日志。
                  NebflowLogger.forName("nebflow.shell").warn(s"Background job callback failed: ${e.getMessage}")
                )
            }
        case _ =>
          deferred.complete(result).void *>
            on_complete.fold(IO.unit) { cb =>
              IO.delay(cb(result))
                .flatten
                .handleErrorWith(e =>
                  // 死日志修复：同上（结果回调失败路径）。
                  NebflowLogger.forName("nebflow.shell").warn(s"Background job callback failed: ${e.getMessage}")
                )
            }
      }
    }

  /**
   * Start a heartbeat fiber that periodically reports job health.
   * Interval backoff: 30s → 60s → 120s as the job stays idle longer,
   * so long-running services don't flood the frontend with redundant updates.
   */
  private def startHeartbeat(
    jobId: String,
    deferred: Deferred[IO, Either[Throwable, ProcessResult]],
    health: JobHealth,
    onHeartbeat: (String, JobHealth) => IO[Unit]
  ): IO[Option[Fiber[IO, Throwable, Unit]]] =
    val baseSec = Defaults.BgHeartbeatIntervalSec
    def nextInterval: IO[FiniteDuration] =
      IO {
        val idleSec = (System.currentTimeMillis() - health.lastActivityMs.get()) / 1000
        if idleSec < 120 then baseSec.seconds // active: 30s
        else if idleSec < 600 then 60.seconds // idle 2-10min: 60s
        else 120.seconds // idle 10+min: 120s
      }
    def loop: IO[Unit] =
      for
        _ <- nextInterval.flatMap(IO.sleep)
        result <- deferred.tryGet
        _ <-
          if result.isDefined then IO.unit
          else onHeartbeat(jobId, health).handleErrorWith(_ => IO.unit) *> loop
      yield ()
    loop.start.map(Some(_))

  end startHeartbeat

  /**
   * Auto-background policy ("no hard cap; auto-background at the foreground
   * wait budget — main-agent-nonblocking 批：默认 300s，作者可调，见
   * Defaults.ForegroundWaitBudgetMs; backgrounded commands have no limit"):
   * adopt an ALREADY-RUNNING
   * foreground execution as a background job. Isomorphic to the registration
   * half of executeBackground (BackgroundJob entry + heartbeat + B1 sensor +
   * on_complete callback), with two differences:
   *   1. No spawn — the process is already running; its fiber (started by the
   *      caller via `start`) is passed in and wrapped by a watcher fiber that
   *      completes the deferred and fires on_complete, mirroring
   *      backgroundExecute (including its prefer-existing-error semantics).
   *   2. B2 hard timeout is exempted by construction — the production face
   *      passes `Defaults.BashBackgroundNoHardTimeoutMs`, so the B2 stall kill
   *      is unreachable and the job runs to completion (background has no time
   *      limit). B1 stays alert-only; persistent semantics are not applicable
   *      (an adopted job is always a waiting-type task).
   * The adopted process was registered into session activeProcesses by
   * runProcess's bracket from the start, so restart/Stop killSessionProcesses
   * coverage and cancelBackgroundJob / getBackgroundResult /
   * getBackgroundJobHealth work identically to native background jobs.
   */
  def adoptAsBackgroundJob(
    jobId: String,
    fiber: Fiber[IO, Throwable, Either[Throwable, ProcessResult]],
    health: JobHealth,
    command: String,
    description: Option[String] = None,
    on_complete: Option[Either[Throwable, ProcessResult] => IO[Unit]] = None,
    on_heartbeat: Option[(String, JobHealth) => IO[Unit]] = None,
    checkIntervalSec: Int = Defaults.BgHealthCheckIntervalSec,
    onSlowDetected: Option[String => IO[Unit]] = None
  ): IO[Unit] =
    lifecycleMutex.lock.surround {
      for
        _ <- checkAlive *> touch
        // main-agent-nonblocking（2026-10-21 作者裁定「转后台不杀」）：收编瞬间
        // 置位 ⇒ 前台 no-progress ceiling 下一采样窗静默退役（见 JobHealth.
        // adoptedAsBackground / foregroundNoProgressWatch）——收编后的任务与
        // 原生后台任务（isBackground=true，ceiling 从不起跑）同豁免面。
        _ <- IO(health.adoptedAsBackground.set(true))
        deferred <- Deferred[IO, Either[Throwable, ProcessResult]]
        watcher <- fiber.join
          .flatMap {
            // Pattern match on the join Outcome: Succeeded -> the attempted
            // result IO, Errored -> rethrow, Canceled -> render as a cancelled
            // job downstream (deferred completes Left(InterruptedException)).
            case cats.effect.kernel.Outcome.Succeeded(fa) => fa
            case cats.effect.kernel.Outcome.Errored(e) =>
              IO.raiseError[Either[Throwable, ProcessResult]](e)
            case cats.effect.kernel.Outcome.Canceled() =>
              IO.raiseError[Either[Throwable, ProcessResult]](new InterruptedException("Cancelled"))
          }
          .flatMap { result =>
            deferred.tryGet.flatMap {
              case Some(existing) if existing.isLeft =>
                // Deferred already completed with an error (explicit cancel etc.) —
                // same prefer-existing-error semantics as backgroundExecute.
                deferred.complete(result).attempt.void *>
                  on_complete.fold(IO.unit) { cb =>
                    IO.delay(cb(existing))
                      .flatten
                      .handleErrorWith(e =>
                        NebflowLogger.forName("nebflow.shell").warn(s"Background job callback failed: ${e.getMessage}")
                      )
                  }
              case _ =>
                deferred.complete(result).attempt.void *>
                  on_complete.fold(IO.unit) { cb =>
                    IO.delay(cb(result))
                      .flatten
                      .handleErrorWith(e =>
                        NebflowLogger.forName("nebflow.shell").warn(s"Background job callback failed: ${e.getMessage}")
                      )
                  }
            }
          }
          .start
        hbFiber <- on_heartbeat match
          case Some(cb) => startHeartbeat(jobId, deferred, health, cb)
          case None => IO.pure(None)
        hcFiber <- startJobHealthCheck(
          jobId,
          deferred,
          health,
          command = command,
          hardTimeoutMs = Defaults.BashBackgroundNoHardTimeoutMs,
          checkIntervalSec = checkIntervalSec,
          onSlowDetected = onSlowDetected
        )
        job = BackgroundJob(
          watcher,
          hbFiber,
          hcFiber,
          deferred,
          command,
          description,
          on_complete,
          health.startedAtMs.get(),
          health
        )
        _ <- backgroundJobs.update(_ + (jobId -> job))
        // ④ 任务图注册观测腿（实例 id + 原因——前台转后台收编路径同登记）。
        _ <- ShellSession.jobGraphLog.info(
          "[bg-job-graph] register",
          "jobId" -> jobId,
          "instance" -> instanceId,
          "session" -> sessionId,
          "cause" -> "adoptAsBackgroundJob"
        )
      yield ()
    }

  /**
   * Start a health check fiber that periodically verifies the OS process is alive.
   *
   * Normal background job (executeBackground): the backgroundExecute fiber manages
   * the process lifecycle and completes the deferred when the process exits.
   * If the process crashes, backgroundExecute unblocks naturally (proc.waitFor()
   * returns), so we just log and do nothing.
   *
   * Idle timeout: if the process has been alive but produced no output for
   * BgIdleTimeoutSec, it is forcibly killed and the deferred is completed with
   * a TimeoutException. The backgroundExecute fiber's on_complete callback then
   * notifies the agent, which can retry or continue — this is the primary
   * recovery path for delegate/subtask agents that would otherwise be blocked
   * forever by a stuck background command.
   *
   * 机制 B（「输出零增长且 CPU 零消耗才杀」；
   * 后经裁定保留——只服务显式 run_in_background 后台任务）：
   * - B1 idle CPU 豁免：idle 判定期间 CPU 有消耗（≥ CpuActiveThresholdNanos /
   *   采样窗口）→ 不算 idle，不杀（避免误杀 CPU 忙的合法任务，如无输出编译）。
   * - B2 硬超时兜底：运行 > hardTimeoutMs（默认 30min）后进入停滞观察——输出
   *   零增长且 CPU 增量 < 阈值 连续 ≥ stuckWindowSec（默认 120s）→ killProcessTree
   *   + TimeoutException。总时长不重置：硬超时后必须持续证明活着（有进展才重置
   *   停滞计数）。持续吐日志/烧 CPU 的卡死任务（盲区 5）由此兜底。
   *
   * persistent=true（节点完成闸）不进入本看护——executeBackground 直接跳过
   * 启动本 fiber（服务型豁免 B1/B2，见其参数注释）。
   */
  private def startJobHealthCheck(
    jobId: String,
    deferred: Deferred[IO, Either[Throwable, ProcessResult]],
    health: JobHealth,
    command: String = "",
    hardTimeoutMs: Long = Defaults.BashBackgroundHardTimeoutMs,
    stuckWindowSec: Int = Defaults.BashStuckWindowSec,
    checkIntervalSec: Int = Defaults.BgHealthCheckIntervalSec,
    /**
     * B1「只提醒」腿的审计出口（判据留作读数传感器、动作换只提醒）：命中 idle 判据时以 summary 回调一次，
     * 由挂载面（BashTool，持有 project/workspace/节点身份）写 `bg-slow` 事件。
     * `None`（无项目上下文 / spec 直调）⇒ 只留 `logger.warn`。
     * 🔴 与 #27 mount-stalled 同族：**只写事件、不终态化、不杀进程**。
     */
    onSlowDetected: Option[String => IO[Unit]] = None
  ): IO[Option[Fiber[IO, Throwable, Unit]]] =
    val intervalSec = checkIntervalSec
    val idleTimeoutMs = Defaults.BgIdleTimeoutSec.toLong * 1000L
    val stuckWindowMs = stuckWindowSec.toLong * 1000L

    /**
     * 停滞（统一口径，对齐前台 no-progress ceiling）：输出零增长且 CPU 增量
     * < CpuActiveThresholdNanos（10ms/采样窗口）——双条件。
     */
    def isStalled(lines: Int, cpu: Long, lastLines: Int, lastCpu: Long): Boolean =
      lines <= lastLines && (cpu - lastCpu) < CpuActiveThresholdNanos

    def killWith(message: String, loggerMsg: String): IO[Unit] =
      val logger = NebflowLogger.forName("nebflow.shell")
      logger.warn(loggerMsg) *>
        ProcessTree.killProcessTree(health.processRef.get()) *>
        deferred
          .complete(Left(new TimeoutException(message)))
          .attempt
          .void

    def loop(lastLines: Int, lastCpu: Long, stuckStartMs: Long): IO[Unit] =
      IO.sleep(intervalSec.seconds) *>
        deferred.tryGet.flatMap {
          case Some(_) => IO.unit // job already finished — stop checking
          case None =>
            val proc = health.processRef.get()
            if proc == null then loop(lastLines, lastCpu, stuckStartMs) // process not yet started
            else if !proc.isAlive() then
              // 进程意外死亡：backgroundExecute 经 proc.waitFor() 自然返回完成，
              // 此处无需处理（deferred 由 backgroundExecute 完成）。
              IO.unit
            else
              // Process still alive — B1/B2 checks
              val isSleepLike = SleepCommandRe.findFirstIn(command).isDefined
              val now = System.currentTimeMillis()
              val idleMs = now - health.lastActivityMs.get()
              val runningMs = now - health.startedAtMs.get()
              val lines = health.outputLineCount.get()
              val cpu = sampleProcessCpuTime(proc)
              val progress = !isStalled(lines, cpu, lastLines, lastCpu)
              val hardTimeoutHit = runningMs > hardTimeoutMs

              if !isSleepLike && idleMs > idleTimeoutMs && !progress then
                // B1：idle timeout（300s 无输出）——CPU 豁免已并入 progress 判断
                // （CPU 忙 → progress=true → 不进入此分支）。
                // 🔴 只提醒改造后：本支从
                // **杀**降为 **只提醒**——判据（上方 `if`，逐字未变）继续作为**读数
                // 传感器**；动作换为「写 `bg-slow` 审计事件（经 `onSlowDetected`，
                // 挂载面注入）+ `logger.warn`」，**不杀进程、不 complete deferred、
                // 不写失败台账**。⇒ 被掐进程改为**存活**（挂到 #17 的 2h 帽或人工）；
                // 节点由「后台腿被掐 ⇒ 必 failed」改为可**正常 completed**。
                // 单发旗 = `slowNotified`（B1 专用）——🔴 不再消费 `deadNotified`，
                // 该旗只剩 B2 消费（旧写法会提前烧掉 B2 的单发预算）。
                // `killWith` 函数体**保留**——B2（下方）仍调用它（死路径核：B2 仍经
                // `killWith` 产生 `Left(TimeoutException)`，见方案卡 §2.2）。
                if health.slowNotified.compareAndSet(false, true) then
                  val summary =
                    s"background job $jobId idle ${idleMs / 1000}s >= ${idleTimeoutMs / 1000}s " +
                      "(no output, no CPU progress) — sensor only, no kill, no node failure"
                  logger.warn(
                    s"Background job $jobId idle for ${idleMs / 1000}s (timeout ${Defaults.BgIdleTimeoutSec}s) — " +
                      "sensor only, NOT auto-cancelling"
                  ) *> onSlowDetected
                    .fold(IO.unit)(_(summary))
                    .handleErrorWith(e =>
                      logger.warn(s"bg-slow audit append failed for job $jobId: ${e.getMessage}")
                    ) *>
                    // 🔴 提醒腿**必须继续循环**（旧写法是杀 = 终止，故无递归）：不杀 ⇒
                    // 进程仍活着 ⇒ B2（硬超时后停滞观察）仍须有开火机会，且 `bg-slow`
                    // 之外再无其它出口守卫。（`slowNotified` 已置位 ⇒ 不再重复提醒。）
                    loop(lines, cpu, stuckStartMs)
                else loop(lines, cpu, stuckStartMs)
              else if hardTimeoutHit && !progress then
                // B2：硬超时后停滞观察——零输出零 CPU 连续 ≥ stuckWindowSec 才杀
                if stuckStartMs == 0L then loop(lines, cpu, now)
                else if now - stuckStartMs >= stuckWindowMs then
                  if health.deadNotified.compareAndSet(false, true) then
                    killWith(
                      s"Background command ran for ${runningMs / 1000}s (hard timeout ${hardTimeoutMs / 1000}s) " +
                        s"with no output and no CPU activity for ${(now - stuckStartMs) / 1000}s — killed by stuck guard.",
                      s"Background job $jobId stalled ${(now - stuckStartMs) / 1000}s after ${runningMs / 1000}s (no output, no CPU) — killing"
                    )
                  else IO.unit
                else loop(lines, cpu, stuckStartMs)
              else
                // 有进展 → 重置停滞观察（总时长不重置，硬超时仍是允许运行总时间）
                loop(lines, cpu, 0L)
              end if
            end if
        }
    loop(0, 0L, 0L).start.map(Some(_))

  end startJobHealthCheck

  /**
   * Poll-based line reader.
   *
   * A blocking `BufferedReader.readLine()` cannot be interrupted — IO.blocking
   * defers cancellation until the native read returns, and a pipe held open by
   * an orphaned grandchild (reparented to launchd, invisible to every tree
   * walk) never returns EOF. That is how a 10-minute explicit timeout ran for
   * 37 minutes in the 20:35 incident while the turn looked silently dead.
   *
   * This reader never blocks while the process is alive: it polls
   * `reader.ready()` on a 25ms cadence and reads only when data is available.
   * After the process exits it drains whatever is buffered for a short grace
   * window, then stops with the output it has — bounding every pipe-holder
   * class (orphaned grandchildren included) to exit + grace, with zero added
   * latency for normal commands.
   *
   * Known narrow corner (documented, accepted): a PARTIAL line (no newline
   * yet) read while the process is alive may block in readLine() until the
   * writer finishes the line or dies; if a surviving orphan then holds the
   * pipe open forever, so can this read — requires both a mid-line write at
   * exit AND an orphan holder, vs. the previous every-orphan hang.
   *
   * Windows charset probe (entry) is non-blocking too (2026-10-25): see
   * probeCharset — available()-driven polling with a data-wait budget, never
   * a bare blocking read. `private[tools]` (not `private`) so the probe spec
   * can drive this method directly with synthetic streams.
   */
  private[tools] def readStream(
    is: java.io.InputStream,
    onLine: String => Unit = _ => (),
    isProcessExited: () => Boolean = () => true,
    exitGraceMs: Long = 250L,
    spillDir: os.Path = OutputSpill.defaultDir
  ): String =
    // On Windows, detect whether the output is UTF-8 or system ANSI code page
    // (GBK on Chinese Windows). Git Bash and Python (with PYTHONUTF8=1) output
    // UTF-8, but native Windows programs (ipconfig, systeminfo, cmd, etc.) output
    // in the system ANSI code page. We probe the first chunk NON-BLOCKINGLY
    // (available()-driven poll; zero bytes within budget → UTF-8 fallback) to
    // pick the right charset, then read the entire stream with it. The probe
    // receives the same exit criteria as this loop so an exited process (incl.
    // the orphan-holding-pipe class) concludes the probe immediately instead of
    // waiting out the budget.
    val (stream, charset) =
      if charsetProbeEnabled then probeCharset(is, isProcessExited)
      else (is, StandardCharsets.UTF_8)

    Using.resource(new java.io.BufferedReader(new java.io.InputStreamReader(stream, charset))) { reader =>
      // T5（2026-11-04）: 攒输出的容器从「10MB StringBuilder」（M3 前的保头截断）
      // 换成「滚动尾窗（≤2000 行 ∧ ≤50KB）+ 全量溢写文件」——堆占用与输出总量
      // 解耦，且上下文里只有尾部（构建/测试的错误就在尾巴上）。
      val out = new OutputTailWindow(OutputTailKeepLines, OutputTailKeepBytes, spillDir)
      var line: String = null
      var exitedAtMs = -1L
      var done = false

      while !done do
        try
          if reader.ready() then
            exitedAtMs = -1L
            line = reader.readLine()
            if line == null then done = true // EOF
            else
              onLine(line)
              out.append(line)
          else if isProcessExited() then
            val now = System.currentTimeMillis()
            if exitedAtMs < 0 then exitedAtMs = now
            // Grace: buffered tail data surfaces as ready() within this window;
            // no data after it (writers dead or orphaned) → stop, EOF or not.
            if now - exitedAtMs >= exitGraceMs then done = true
            else Thread.sleep(25)
          else Thread.sleep(25)
        catch
          // expected when proc.destroyForcibly() closes the stream on timeout/cancel
          case _: java.io.IOException => done = true
      end while

      try out.result()
      finally out.close()
    }

  end readStream

  /**
   * Probe the first bytes of a stream to detect UTF-8 vs system ANSI code page,
   * WITHOUT blocking (2026-10-25 非阻塞化改造——Windows 全量 test5 挂死根因修复).
   * Returns the stream (rewound via PushbackInputStream) and the detected charset.
   *
   * 旧实现（已废）：第一行 `pushback.read(probe)` 是**裸阻塞读**——等满 4096 字节
   * 或管道 EOF 才返回。凡「输出总量 < 4096 ∧ 进程长活」的 Windows 会话（sbt 测试
   * 里 spawn 的引擎场景全是），stdout/stderr 两条读线程永久埋死在这一行，会话永不
   * 完成；Mac 因 `isWindows` 门跳过探测而四天零暴露（jstack 实锤：两线程同时停在
   * `PushbackInputStream.read → probeCharset(shell.scala:1230)`）。
   *
   * 新实现：与 readStream 主体同款的 **available() 驱动 + 25ms 轮询**，零超时纪律
   * ——预算窗是「等数据的轮询上限」，不是 wall-clock 判死：
   *   1. 有数据立即读（available()>0 保证 read 非阻塞），每个突发后重置静默时钟；
   *   2. 首批字节后再等 `ProbeQuietWindowMs`(50ms) 静默窗确认突发完整，即定案
   *      （正常命令首批字节毫秒级到达 ⇒ 总探测成本 ≈ 一个静默窗，零新增时延）；
   *   3. `isProcessExited()` 纳入判据——进程退了立即收尾定案，覆盖孤儿占管道类；
   *   4. 预算窗 `ProbeBudgetMs`(500ms) 内零字节 → 按 UTF-8 放行（Git Bash /
   *      PYTHONUTF8 场景本就是 UTF-8，静默长活进程不亏——读线程随后回到
   *      readStream 主循环继续轮询，数据来了照读）。
   *
   * UTF-8 has strict multi-byte structure — GBK output almost certainly contains
   * byte sequences that violate it, so strict UTF-8 decoding is a reliable
   * detector. The probe bytes are pushed back UNMODIFIED so the caller's
   * InputStreamReader sees the complete stream from the beginning（切片可能把
   * 多字节字符切一半——回推原始字节，解码器从头拼整，半字不丢）.
   *
   * 知情接受（informed acceptance，如实记录）：
   *   - 切片恰好全 ASCII 的 GBK 输出会被判为 UTF-8——ASCII ⊂ GBK，两种码页解码
   *     结果逐字节相同，无害；
   *   - 反向（切片尾部恰好拼成合法 UTF-8 的 GBK 序列）概率可忽略：GBK 双字节
   *     尾字节常落 0x40-0x7E（非 UTF-8 continuation 区间），严格解码即报错；
   *   - 极端流若 available() 谎报 0（进程管道不在此列，内核如实报告缓冲字节），
   *     预算窗后按 UTF-8 放行——GBK 输出会乱码，但读线程不再挂死（正确性换
   *     不挂死，挂死是全损）。
   */
  private[tools] def probeCharset(
    is: java.io.InputStream,
    isProcessExited: () => Boolean = () => false,
    probeBudgetMs: Long = ProbeBudgetMs,
    quietWindowMs: Long = ProbeQuietWindowMs,
    pollMs: Long = ProbePollMs
  ): (java.io.InputStream, Charset) =
    val pushback = new java.io.PushbackInputStream(is, ProbeSize)
    val probe = new Array[Byte](ProbeSize)
    val startMs = System.currentTimeMillis()
    var n = 0
    var lastDataMs = -1L // 最近一次读到字节的时刻（静默窗基准）
    var go = true
    while go do
      // available()/read 的 IOException（进程被 destroyForcibly 关流等）：
      // 与 readStream 主体同款处理——带着已攒字节定案，不让异常炸穿读线程
      val avail =
        try pushback.available()
        catch case _: java.io.IOException => 0
      if avail > 0 then
        try
          val k = pushback.read(probe, n, math.min(avail, ProbeSize - n))
          if k < 0 then go = false // EOF：以已攒字节定案
          else
            n += k
            lastDataMs = System.currentTimeMillis()
            if n >= ProbeSize then go = false // 探测片攒满
        catch case _: java.io.IOException => go = false
      else
        val now = System.currentTimeMillis()
        if n > 0 && now - lastDataMs >= quietWindowMs then go = false // 突发已静默，定案
        else if n >= ProbeSize then go = false
        else if isProcessExited() then go = false // 进程退了立即收尾（孤儿占管道类）
        else if now - startMs >= probeBudgetMs then go = false // 预算窗满 → UTF-8 兜底
        else Thread.sleep(pollMs)
      end if
    end while

    if n <= 0 then (pushback, StandardCharsets.UTF_8)
    else
      pushback.unread(probe, 0, n)
      (pushback, detectCharset(probe, n))
  end probeCharset

  /** Strict-UTF-8 通过即 UTF-8；否则 GBK（系统 ANSI 码页，失败再兜底 UTF-8）。 */
  private def detectCharset(bytes: Array[Byte], len: Int): Charset =
    if isStrictUtf8(bytes, len) then StandardCharsets.UTF_8
    else
      try Charset.forName("GBK")
      catch case _: Exception => StandardCharsets.UTF_8

  /**
   * 严格 UTF-8 判定，带**切半尾字容忍**：探测切片可能把多字节字符切一半
   * （4096 截断或管道分片边界），严格解码会在「尾部不完整序列」上报
   * MalformedInput——那不是坏字节，是半字。识别尾部不完整序列的长度并且回退
   * 重判；回退后仍报错才是真 GBK 形态（旧实现此处直接误判 GBK ⇒ 整流乱码）。
   */
  private def isStrictUtf8(bytes: Array[Byte], len: Int): Boolean =
    def decode(to: Int): Boolean =
      try
        StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes, 0, to))
        true
      catch case _: CharacterCodingException => false
    decode(len) || {
      val partial = trailingPartialLen(bytes, len)
      partial > 0 && decode(len - partial)
    }

  /**
   * 尾部不完整多字节序列的字节数（0 = 无）：在末 3 字节内找最后一个 lead byte
   * （非 10xxxxxx），若其声明序列长度超过实有字节数即为切半尾字。越界的
   * continuation 串（找不到 lead）或非法 lead 都不算切半——那是真坏字节。
   */
  private def trailingPartialLen(bytes: Array[Byte], len: Int): Int =
    val leadIdx =
      (math.max(0, len - 3) until len).reverse.find(i => (bytes(i) & 0xc0) != 0x80)
    leadIdx match
      case None => 0
      case Some(i) =>
        val b = bytes(i) & 0xff
        val seqLen =
          if (b & 0xe0) == 0xc0 then 2
          else if (b & 0xf0) == 0xe0 then 3
          else if (b & 0xf8) == 0xf0 then 4
          else 0 // 非法 lead（0x80-0xC1 / 0xF8+）：不是切半，是真坏字节
        if seqLen > 0 && len - i < seqLen then len - i else 0

end ShellSession

object ShellSession:

  /**
   * 任务图观测腿 logger（[bg-job-graph] 结构化行统一出口）——death-watch 误报
   * 修复批 ④：companion 级（类体与清理 fiber 两腿共用）。
   */
  private val jobGraphLog = NebflowLogger.forName("nebflow.shell")

  /**
   * cwd 判定触发点符号（T2）：错误文本逐字引用，验红 / 日志排障按此串 grep。
   * 调用点只有一处——`buildProcessBuilder` 内 `safeCwd`（前台 execute、
   * 后台 executeBackground、命令后 `pwd` 复核三条路径都经 `runProcess` 到此）。
   */
  private[tools] val CwdSiteBuildProcessBuilder: String = "ShellSession.buildProcessBuilder/safeCwd"

  /**
   * 字符集探测门覆写（2026-10-25 Windows 探测阻塞修复，测试接缝）：
   * `None` = 跟随真实平台（`isWindows`，生产行为不变）；`Some(true/false)` =
   * 强制开/关探测门。`probeCharset` 的旧实现第一行是裸阻塞读（等满 4096 字节
   * 或管道 EOF），Windows 上「输出总量 < 4096 ∧ 进程长活」的会话把 stdout/stderr
   * 两条读线程永久埋死（Windows 全量 test5 挂死根因，jstack 实锤
   * `probeCharset(shell.scala:1230) → pushback.read(probe)`）——该路径被 `isWindows`
   * 门挡住，Mac 上四天零暴露，spec 无法在 Mac 复现。接缝的含义：spec 注入
   * `Some(true)` 即可在 Mac 上跑真探测逻辑（永不出字流 / 慢速出字流断言）。
   * 测试用完必须复位 `None`（afterEach），否则污染同 JVM 后续测试。
   */
  private[tools] val charsetProbeGateOverride: java.util.concurrent.atomic.AtomicReference[Option[Boolean]] =
    new java.util.concurrent.atomic.AtomicReference(None)

  /**
   * cwd 判定单点（T2）：返回可用 cwd，否则抛 [[InvalidCwdError]]。
   *
   * 判定面（全部只读文件系统元数据，不做任何「换成别的目录」的动作）：
   *   - `null` / 空串             → cwd 缺失
   *   - 路径不存在（exists=false） → 主体反例（旧行为在此静默回退 user.home）
   *   - 存在但不是目录             → 「非法」面（旧行为同样静默回退）
   *
   * `site` 由调用方传入符号名，保证错误文本里的触发点与实际判定点不漂移。
   */
  private[tools] def resolveCwdOrFail(cwd: String, site: String): String =
    // 解析后绝对路径：与判定用同一个 File，避免「报的路径」与「查的路径」不是同一个。
    val resolved: String =
      if cwd == null || cwd.isEmpty then "<n/a — 入参无路径可解析>"
      else
        try new File(cwd).getAbsolutePath
        catch case _: RuntimeException => s"<unresolvable — 无法解析该路径: $cwd>"
    def fail(reason: String): Nothing = throw new InvalidCwdError(cwd, resolved, site, reason)
    if cwd == null then fail("cwd 为 null（null cwd）")
    else if cwd.isEmpty then fail("cwd 为空串（empty cwd）")
    else
      val f = new File(cwd)
      if !f.exists() then fail("路径不存在（does not exist）")
      else if !f.isDirectory then fail("路径存在但不是目录（not a directory）")
      else resolved

  end resolveCwdOrFail

  private val sessions: Ref[IO, Map[String, ShellSession]] =
    Ref.unsafe[IO, Map[String, ShellSession]](Map.empty)

  def activeBackgroundJobsSummary: IO[List[(String, String, String)]] =
    sessions.get.flatMap { m =>
      m.toList.flatTraverse { case (sid, sess) =>
        sess.backgroundJobs.get.flatMap { jobs =>
          jobs.toList.traverseFilter { case (jid, job) =>
            job.isComplete.map(done => if done then None else Some((sid, jid, job.description.getOrElse(job.command))))
          }
        }
      }
    }
  // Guards concurrent get-or-create to prevent duplicate ShellSession + cleanupFiber leaks
  private val createMutex: IO[Mutex[IO]] = Mutex[IO].memoize.flatten

  /**
   * Find Git Bash on Windows. Git for Windows is a declared dependency.
   * Common installation paths are checked explicitly to avoid picking up
   * WSL's bash.exe (C:\Windows\System32\bash.exe), which uses a different
   * filesystem layout.
   *
   * The bundled MinGit copy (msi payload <install>\app\git, version pinned
   * by packaging/build-msi.sh) wins over system installs: deterministic,
   * tested with the release, and zero external dependency.
   */
  lazy val resolvedBashPath: String =
    val isWindows = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")
    if !isWindows then "bash"
    else
      val progFiles = sys.env.getOrElse("ProgramFiles", "C:\\Program Files")
      val progFilesX86 = sys.env.getOrElse("ProgramFiles(x86)", "C:\\Program Files (x86)")
      val localAppData = sys.env.getOrElse("LOCALAPPDATA", "")
      val candidates =
        nebflow.core.InstallLayout.bundledBash.toList ++
          List(
            s"$progFiles\\Git\\bin\\bash.exe",
            s"$progFilesX86\\Git\\bin\\bash.exe"
          ) ++ (if localAppData.nonEmpty then List(s"$localAppData\\Programs\\Git\\bin\\bash.exe") else Nil)
      candidates.find(p => new File(p).exists()).getOrElse("bash")

  /**
   * True when resolvedBashPath picked the bundled MinGit copy — that one is
   * invoked with -l + MSYSTEM=MINGW64 (see buildProcessBuilder).
   */
  lazy val isBundledBash: Boolean =
    nebflow.core.InstallLayout.bundledBash.contains(resolvedBashPath)

  // Best-effort cleanup of all sessions on JVM exit
  sys.addShutdownHook {
    import cats.effect.unsafe.implicits.global
    sessions.get.flatMap(s => s.values.toList.traverse_(_.kill())).unsafeRunAndForget()
  }

  def forSession(
    sessionId: String,
    initialDir: Option[String] = None,
    sandbox: Option[nebflow.core.sandbox.SandboxPolicy] = None,
    /**
     * Allowlisted secret values for this session's command environments
     * (secrets-consumption batch). Default empty = no injection; resolved by
     * the caller at session creation, so an existing session keeps the
     * environment it was created with.
     */
    secretEnv: Map[String, String] = Map.empty
  ): IO[ShellSession] =
    createMutex.flatMap(_.lock.surround(doGetOrCreate(sessionId, initialDir, sandbox, secretEnv)))

  private def doGetOrCreate(
    sessionId: String,
    initialDir: Option[String],
    sandbox: Option[nebflow.core.sandbox.SandboxPolicy],
    secretEnv: Map[String, String]
  ): IO[ShellSession] =
    def replace(old: ShellSession): IO[ShellSession] =
      NebflowLogger
        .forName("nebflow.shell")
        .info(s"[bg-ownership] replacing session '$sessionId' (stale or dead) — killing its process trees") *>
        old.cancelCleanupFiber() *> old.kill() *> sessions.update(_ - sessionId) *>
        ShellSession.create(sessionId, initialDir, sandbox, secretEnv).flatMap { newS =>
          sessions.update(_ + (sessionId -> newS)).as(newS)
        }
    sessions.get.flatMap { m =>
      m.get(sessionId) match
        case Some(s) =>
          s.isStale.flatMap {
            case true =>
              // #1193（death-watch 归属缺陷批）病灶收口：TTL 陈旧判定只看「Bash
              // 调用活动」——delegate 回合结束 idle 等结果期间零调用，超时后会话
              // 被判陈旧；下一回合首个 Bash 触发 replace：old.kill() 杀掉仍在跑
              // 的后台进程树 + 清空任务图，registry 行残留 → death-watch 下拍以
              // 「not owned by session」收割（10-31 实证：液态玻璃批全量回归
              // 83907ab5 跑到 816/914 被埋，一小时内连埋两个）。idle ≠ 死亡：
              // 名下有在飞后台工作 = 会话实体仍承担终态腿义务，**禁止回收**——
              // 续约复用；真无在飞工作才走既有 replace。终态收殓语义不变
              // （reclaimSession/destroySession 不经本判定，会话真死照杀照收）。
              s.hasLiveBackgroundWork.flatMap {
                case true =>
                  NebflowLogger
                    .forName("nebflow.shell")
                    .info(
                      s"[bg-ownership] session '$sessionId' hit the 30min idle TTL but owns live " +
                        "background work — renewed in place (idle != dead, #1193)"
                    ) *> s.touch.as(s)
                case false =>
                  // Cancel the old cleanup fiber before killing the session to prevent fiber leak
                  replace(s)
              }
            case false =>
              // restart 恢复修复：滞留注册表的死会话（isAlive=false，
              // 如 restart/Stop 杀进程后未出 map 的历史形态）不返回——自愈重建，
              // 否则恢复后的 member 首个 Bash 调用 checkAlive 永远抛
              // "Session has been destroyed"，无法自愈。
              s.isDead.flatMap { dead =>
                if dead then replace(s) else s.touch.as(s)
              }
          }
        case None =>
          ShellSession.create(sessionId, initialDir, sandbox, secretEnv).flatMap { newS =>
            sessions.update(_ + (sessionId -> newS)).as(newS)
          }
    }

  end doGetOrCreate

  def destroySession(sessionId: String): IO[Unit] =
    sessions.modify { m =>
      m.get(sessionId) match
        case Some(s) => (m - sessionId, s.kill())
        case None => (m, IO.unit)
    }.flatten

  /**
   * 活性探针读面（后台任务生命周 P2 death-watch 批）：**非创建式**读会话——
   * 不存在/已死 ⇒ None（调用方判「属主会话已殁」，与 forSession 的 get-or-create
   * 语义严格相反：探针绝不造会话）。滞留注册表的死会话（isDead）同判 None
   * （kill() 已杀其进程树，行内任务不可能再有终态腿）。
   */
  def peekSession(sessionId: String): IO[Option[ShellSession]] =
    if sessionId.trim.isEmpty then IO.pure(None)
    else
      sessions.get.flatMap { m =>
        m.get(sessionId) match
          case Some(s) => s.isDead.map(dead => if dead then None else Some(s))
          case None => IO.pure(None)
      }

  /**
   * 机制 E：restart/Stop 联动——杀该 session 全部 OS 进程树（前台进程 +
   * 后台任务进程）并取消后台任务 fiber。session 已销毁/不存在时幂等 no-op。
   * AgentControl restart 在 cancelCurrentTurn（只取消 fiber）之后调用本方法，
   * 修复 IO.blocking 取消不中断线程导致的 OS 进程树残留（B9 残留根因）。
   * 不碰：其他 session 的进程、JVM 自身（ProcessTree 只操作注册的 ProcessHandle）。
   */
  def killSessionProcesses(sessionId: Option[String]): IO[Unit] =
    sessionId.fold(IO.unit) { sid =>
      // restart 恢复修复：kill 的同时把会话移出注册表（与
      // destroySession 对称）。原实现只杀进程+置 isAlive=false，死会话滞留
      // sessions map → member restart 恢复后 forSession 命中 Some(死) →
      // touch 原样返回 → 首个 Bash 调用 checkAlive 抛 "Session has been
      // destroyed" 且永不自愈（slideblocks Frontend restart 后无法跑命令、
      // 收尾卡死的根因）。移出后恢复路径走 get-or-create 的 None 分支，
      // 惰性重建新会话。
      sessions.modify { m =>
        m.get(sid) match
          case Some(s) => (m - sid, s.killActiveProcesses() *> s.kill())
          case None => (m, IO.unit)
      }.flatten
    }

  private[tools] def create(
    sessionId: String,
    initialDir: Option[String] = None,
    sandbox: Option[nebflow.core.sandbox.SandboxPolicy] = None,
    secretEnv: Map[String, String] = Map.empty
  ): IO[ShellSession] =
    // 终态延迟销毁窗口的禁 spawn 守卫：**新会话
    // 一律拒绝**——节点终态后其会话已交还（窗口内实体仍在，走 doGetOrCreate 的
    // Some 分支复用；到点 reclaim 后表项仍留 = 死会话不可复活）。放这里而非
    // forSession 入口：forSession 的 Some 分支是**复用**（含面板 cancelBackgroundJob
    // 等读/操作面），创建才是「新 spawn」。
    for
      _ <- BgTaskRegistry.denySpawnIfFinalized(sessionId)
      s <- createUnchecked(sessionId, initialDir, sandbox, secretEnv)
    yield s

  private def createUnchecked(
    sessionId: String,
    initialDir: Option[String],
    sandbox: Option[nebflow.core.sandbox.SandboxPolicy],
    secretEnv: Map[String, String]
  ): IO[ShellSession] =
    for
      dirRef <- Ref.of[IO, String](
        initialDir.getOrElse {
          val userDir = System.getProperty("user.dir")
          if userDir == null || userDir.isEmpty then
            val isWin = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")
            sys.props.getOrElse("user.home", if isWin then "C:\\" else "/tmp")
          else userDir
        }
      )
      jobsRef <- Ref.of[IO, Map[String, BackgroundJob]](Map.empty)
      procsRef <- Ref.of[IO, Set[Process]](Set.empty)
      fiber <- startCleanupFiber(jobsRef)
      accessRef <- Clock[IO].realTime.map(_.toMillis).flatMap(Ref.of[IO, Long])
      aliveRef <- Ref.of[IO, Boolean](true)
      mutex <- Mutex[IO]
    yield new ShellSession(sessionId, dirRef, jobsRef, procsRef, fiber, accessRef, aliveRef, mutex, sandbox, secretEnv)

  private def startCleanupFiber(jobsRef: Ref[IO, Map[String, BackgroundJob]]): IO[Fiber[IO, Throwable, Unit]] =
    def loop: IO[Unit] =
      IO.sleep(5.minutes) *> evictCompleted(jobsRef).handleErrorWith { e =>
        IO.println(s"[ShellSession] Cleanup error: ${e.getMessage}")
      } *> IO.defer(loop)
    loop.start

  private def evictCompleted(jobsRef: Ref[IO, Map[String, BackgroundJob]]): IO[Unit] =
    jobsRef.get.flatMap {
      case jobs if jobs.isEmpty => IO.unit
      case jobs =>
        jobs.toList
          .traverse { case (id, job) =>
            job.isComplete.map(if _ then Some(id -> job) else None)
          }
          .map(_.flatten)
          .flatMap { completed =>
            // Cancel heartbeat fibers for completed jobs
            completed.traverse_ { case (_, job) =>
              job.heartbeatFiber.traverse(_.cancel) *> job.healthCheckFiber.traverse(_.cancel)
            } *>
              // ④ 任务图移除观测腿：5min 清理 fiber 淘汰已完成 job（静默移除点——
              // #1220 发散候选路径之一，注册/淘汰实例号对不上即铁证）。
              completed.traverse_ { case (id, _) =>
                ShellSession.jobGraphLog.info(
                  "[bg-job-graph] remove",
                  "jobId" -> id,
                  "instance" -> "unknown(evict-leg)",
                  "session" -> "unknown(evict-leg)",
                  "cause" -> "evictCompleted"
                )
              } *> jobsRef.update(_ -- completed.map(_._1))
          }
    }
end ShellSession

/**
 * 滚动尾窗 + 全量溢写（bash overhaul T5，作者令 2026-11-04「组织优化 bash」；
 * 取代 M3 的「首 64KB + 尾 64KB + dataRoot/shell-spill」三件套）。
 *
 * 语义（业界成熟做法，pi `truncateTail` 一格：保最后 N 行/字节 + 全文落盘回路径）：
 * 命令输出在内存里只保留**滚动尾窗**——最后 `Defaults.BashTailLines`(2000) 行且
 * `Defaults.BashTailBytes`(50KB) 以内（行粒度回退，取小）；一旦累计输出越过保留
 * 预算，从该点起把**完整输出**（从第一行起，含已读头段）镜像溢写进
 * `<java.io.tmpdir>/stand-bash-<epochMs>-<rand>.log`，回执末行回绝对路径。上下文
 * 只有尾部——构建/测试日志的错误就在尾巴上，头部横幅不值得灌进上下文。
 *
 * 与 BgTaskOutputStore 的关系（两条留存面各司其职，互不接管）：本溢写文件只服务
 * **进程读取面**（前台回执 / 后台 ProcessResult.stdout，单命令生命期）；后台任务的
 * 面板全文留存腿走 BgTaskOutputStore.lineSink（jobId 键控、详情卡回看）——溢写文件
 * **不**接入 store，避免同一输出双写双账。
 *
 * 目录取舍：溢写落 OS tmp 而非 dataRoot——文件是「本命令上下文的延伸」，进程级
 * 生命期，无跨命令价值。🔴 清理口径（修正）：OS tmp 对这些文件**没有任何保证的
 * TTL/自清**（macOS/Linux 的 tmp 清理策略随版本/配置/挂载而异，不可依赖）——文件
 * 由读取面单命令生命期覆盖；崩溃/中断残留**无引擎回收**，只受常规临时区卫生处
 * 置（这是已登记的边界，不是「OS 会自清」的假设）。
 */
private[tools] object OutputSpill:

  /**
   * 溢写目录单点（`java.io.tmpdir`）。无清理任务——文件为单命令生命期；崩溃残
   * 留无引擎回收、亦无 OS TTL 保证（见上方清理口径）。
   */
  def defaultDir: os.Path = os.Path(java.nio.file.Paths.get(sys.props.getOrElse("java.io.tmpdir", "/tmp")))

  /** 溢写文件名（含秒级时间戳 + 12 位随机段，同秒冲突靠随机段避让；随机段无 `-`）。 */
  def newFileName(nowMs: Long): String =
    val rand = java.util.UUID.randomUUID().toString.replace("-", "").take(12)
    s"stand-bash-$nowMs-$rand.log"

/**
 * 滚动尾窗 + 溢写文件的输出容器（`readStream` 单点消费；bash overhaul T5）。
 *
 * 线程模型：单读线程 append（stdout / stderr 各一条读线程、各持一个实例），
 * `result()` 在同一线程尾部调用；锁仅防御性（无并发读写场景）。
 *
 * 失败容忍：溢写不可写（磁盘满 / 权限）→ 标 `spillFailed`，退化为「尾窗 +
 * 明示丢弃注记」，**绝不向上抛异常**（命令本身的成败不能被输出采集拖垮）。
 */
private[tools] final class OutputTailWindow(
  tailKeepLines: Int,
  tailKeepBytes: Long,
  spillDir: os.Path
) extends AutoCloseable:

  private val lock = new Object
  private val tail = new java.util.ArrayDeque[String]() // 有界结构：尾窗即全部驻留内存
  private var tailBytes: Long = 0L
  private var tailLines: Int = 0
  private var totalBytes: Long = 0L
  private var totalLines: Long = 0L
  private var writer: java.io.BufferedWriter = null
  private var spillPath: os.Path = null
  private var spillFailed: Boolean = false

  /** 全量字节数 / 行数（含未驻留内存的部分）。 */
  def bytes: Long = lock.synchronized(totalBytes)
  def lines: Long = lock.synchronized(totalLines)

  /** 溢写文件路径（未溢出 / 写失败时为 None）。 */
  def overflowPath: Option[String] = lock.synchronized(Option(spillPath).map(_.toString))

  /** 已溢出（= 需要回执标注；含溢写失败——同样要标注「全文拿不到」）。 */
  def overflowed: Boolean = lock.synchronized(spillPath != null)

  def append(line: String): Unit = lock.synchronized {
    val len = line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1 // +\n
    totalBytes += len
    totalLines += 1
    // 溢出判据：累计输出已越过尾窗预算 ⇒ 从此行起整流镜像（含头段——writer 落
    // 地时先回放已读的尾窗行，保证盘上是**完整**输出、从第一行起）。
    if totalBytes > tailKeepBytes || totalLines > tailKeepLines then spill(line)
    tail.addLast(line)
    tailLines += 1
    tailBytes += len
    // 尾窗裁剪：行数与字节双上限，行粒度回退（至少留一行——单行超限也保它）
    while tail.size() > 1 && (tailLines > tailKeepLines || tailBytes > tailKeepBytes) do
      val dropped = tail.removeFirst()
      val dl = dropped.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1
      tailBytes -= dl
      tailLines -= 1
  }

  /** 首次触发时建文件并**回放已读尾窗全部历史行**（盘上 = 从第一行起的完整输出）。 */
  private def spill(line: String): Unit =
    if spillFailed then ()
    else
      try
        if writer == null then
          val dir = spillDir
          if !os.exists(dir) then os.makeDir.all(dir)
          val p = dir / OutputSpill.newFileName(System.currentTimeMillis())
          spillPath = p
          writer = java.nio.file.Files.newBufferedWriter(
            p.toNIO,
            java.nio.charset.StandardCharsets.UTF_8
          )
          // 回放：此刻驻留内存的行 = 这条流已读过的全部行（本容器单读线程持有）
          val it = tail.iterator()
          while it.hasNext do
            writer.write(it.next())
            writer.write("\n")
        writer.write(line)
        writer.write("\n")
      catch
        case e: java.io.IOException =>
          spillFailed = true
          try if writer != null then writer.close()
          catch case _: java.io.IOException => ()
          writer = null
        case e: RuntimeException =>
          spillFailed = true
          writer = null

  /**
   * 收口结果：未溢出 ⇒ 原文（逐字节同改前）；溢出 ⇒ 尾窗 + 末行标注
   * `[Output truncated: showing last N of M lines — full output: <绝对路径>]`
   * （溢写写失败时路径段换成明示丢弃，标注保留 `Output truncated` 前缀供消费方识别）。
   */
  def result(): String = lock.synchronized {
    if spillPath == null then
      // 未溢出：原文**逐字节不变**（每行 + `\n`，末尾换行照旧；空白输出为 ""）——
      // 与改前 10MB 保头版本、M3 首尾窗口版本的短输出回执完全一致，不加任何标记。
      val s =
        if tail.isEmpty then ""
        else
          val sb = new java.lang.StringBuilder(tailBytes.toInt + 16)
          val it = tail.iterator()
          while it.hasNext do
            sb.append(it.next())
            sb.append('\n')
          sb.toString
      if s.trim.isEmpty then "" else s
    else
      val pathPart =
        if spillFailed then "full output unavailable — spill file write failed"
        else s"full output: ${spillPath.toString}"
      val sb = new java.lang.StringBuilder(tailBytes.toInt + 256)
      val it = tail.iterator()
      while it.hasNext do
        sb.append(it.next())
        sb.append('\n')
      sb.append(s"[Output truncated: showing last $tailLines of $totalLines lines — $pathPart]")
      sb.append('\n')
      sb.toString
  }

  override def close(): Unit = lock.synchronized {
    try
      if writer != null then
        writer.flush(); writer.close()
    catch case _: java.io.IOException => ()
    writer = null
  }
end OutputTailWindow
