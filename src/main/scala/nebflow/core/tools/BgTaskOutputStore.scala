package nebflow.core.tools

import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*

import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * 后台任务输出查看批（2026-09-09 作者需求「点进后台任务能看具体输出」）：
 * 每个后台 Bash 任务的 stdout/stderr 逐行累积缓冲 + 终态留存区。
 *
 * 分层（一处一个职责）：
 * - [[BgTaskOutputBuffer]] 纯同步线程安全缓冲——运行中逐行 append（stdout/stderr
 *   读取线程并发调用，非 IO 上下文，故是普通类而非 Ref 编排），字节游标切片
 *   读取；尾窗 cap ~256KB（丢头部留末尾），totalBytes/totalLines 全量计数供
 *   截断标注。
 * - [[BgTaskOutputStore]] 进程级注册表（cats-effect Ref，IO 侧读写）——jobId →
 *   缓冲 + 状态（running / completed / failed / cancelled）+ 终态留存。
 *   **独立于 ShellSession 生命周期**（会话销毁 / evictCompleted /
 *   getBackgroundResult 均不回收本区），终态条目 LRU cap 最近 [[MaxRetained]]
 *   条（选 cap 淘汰而非 TTL：回看集中在任务结束后数分钟内，cap 实现无扫描
 *   fiber、防堆积上界明确 ~20×256KB）。
 * - [[BgTaskOutputDisk]] 输出查看补全批（作者令 2026-10-25 需求④）落盘层——
 *   本地任务输出行同步落 `<dataRoot>/bg-task-logs/`（cap 32MB/件）+ 终态 meta
 *   json；留存区 miss（LRU 淘汰 / 引擎重启）时 [[read]] 兜底查盘，旧任务照样
 *   可回看。 [[enablePersistence]] 显式开启（BashTool / RemoteExecutor 首个
 *   任务面调用；测试不开启 = 纯内存，行为与批前一致）。
 *
 * 读取接口：REST `GET /api/bg-tasks/:jobId/output?offset=N`（RestApiRoutes）。
 * 游标 = 字节偏移（行粒度：返回所有起始偏移 ≥ offset 的行拼接），选 REST GET
 * 轮询而非 WS 帧——无状态、鉴权直接复用 withAuth 中间件、避免 256KB 级载荷
 * 经 WsHub 广播给所有客户端；先例 `/api/agents/:name/model`。
 *
 * 写入路径：BashTool（run_in_background）open（拿 buffer 句柄造 sink）→
 * ShellSession.executeBackground 把 sink 挂上 JobHealth → runProcess 的
 * stdout/stderr 行回调 append → 终态回调（makeNotifyCallback / WS
 * cancelBackgroundJob / reclaimSession）finalizeTask。kind=remote
 * （RemoteExecutor）本来无缓冲——输出查看补全批起，远程后台任务完成时本侧
 * fiber 把 HTTP 拿到的全量输出 [[fillRemote]] 灌进留存区（open + append +
 * finalize 同一时序，先落账再发 WS completed 帧 ⇒ 前端详情卡首拍即有终态
 * 输出）；运行中面板经 `/bg-tasks/:id/remote-output` 按需拉对端日志尾窗。
 */
object BgTaskOutputStore:

  /** 尾窗容量：保留末尾 ~256KB（对齐任务规格），早期内容丢弃但计数保留。 */
  val CapBytes: Int = 256 * 1024

  /** 终态留存条数上限：最近 20 条（LRU 淘汰最旧终态条目，运行中条目不受限）。 */
  val MaxRetained: Int = 20

  /**
   * 任务来源元数据（输出查看补全批）：详情卡 subtitle / remote-output 路由 /
   * 落盘 meta 共用。local 任务 = BashTool startBg 时构造；remote 任务 =
   * RemoteExecutor executeRemoteBackground 时构造（outputPath 可能为空——命令
   * 无可解析的重定向 ⇒ 面板走「输出不可用 + 原因」降级）。
   */
  final case class Origin(
    kind: String, // "local" | "remote"
    deviceName: String = "",
    outputPath: String = "",
    description: String = "",
    startedAtMs: Long = 0L,
    /**
     * 后台任务 × 热重启生存边界批（作者令 2026-11-29）：开启本任务的会话 id——
     * 随 start-meta 落盘，引擎死亡后 boot 对账据此把孤儿条目落所属会话
     * BgTaskLedger（续会话手动恢复时拾取）。None = 调用方未传（旧行为零变化）。
     */
    sessionId: Option[String] = None
  )

  /** 单任务输出的只读快照（REST 响应载荷）。 */
  final case class BgTaskOutput(
    taskId: String,
    status: String,
    totalBytes: Long,
    totalLines: Long,
    /** 头部内容已被尾窗 cap 丢弃（totalBytes > 窗口内字节数）。 */
    truncated: Boolean,
    /** 切片输出：起始偏移 ≥ 请求 offset 的行按行序拼接（'\n' 分隔）。 */
    output: String,
    /** 下一次轮询应携带的游标（= 当前 totalBytes）。 */
    nextOffset: Long,
    finishedAtMs: Option[Long] = None,
    exitCode: Option[Int] = None,
    errorHint: Option[String] = None,
    // ── 输出查看补全批（2026-10-25）：来源/落盘面（缺省缺席，前端 falsy 不渲染）──
    kind: Option[String] = None,
    deviceName: Option[String] = None,
    /** 本地 = 引擎侧落盘 log 绝对路径；remote = 对端日志路径（拉尾目标）。 */
    outputPath: Option[String] = None,
    startedAtMs: Option[Long] = None,
    description: Option[String] = None
  )

  private final case class Entry(
    buffer: BgTaskOutputBuffer,
    status: String,
    finishedAtMs: Option[Long],
    exitCode: Option[Int],
    errorHint: Option[String],
    /** 终态留存淘汰序（单调递增；finalize 时取号，越大越新）。 */
    seq: Long,
    /** 来源元数据（输出查看补全批；旧路径缺省 None）。 */
    origin: Option[Origin] = None
  )

  private val entries: Ref[IO, Map[String, Entry]] = Ref.unsafe(Map.empty)

  /** 崩溃对账（生存边界批）的对账日志面（boot WARN 逐行）。 */
  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.bg-crash-accounting")

  // ── 落盘面（输出查看补全批）：sink 线程直连的 writer 表 + 惰性开启的目录 ──
  @volatile private var persistDir: Option[os.Path] = None
  private val writers = new ConcurrentHashMap[String, BgTaskOutputDisk.LogWriter]()
  private val finalizedWaiters: Ref[IO, Map[String, Deferred[IO, Unit]]] = Ref.unsafe(Map.empty)

  private def completeFinalizedWaiter(jobId: String): IO[Unit] =
    finalizedWaiters
      .modify(m => (m - jobId, m.get(jobId)))
      .flatMap(_.traverse_(_.complete(()).void))

  /** Event-driven wait until `jobId` is no longer in `"running"` status. */
  def awaitFinalized(jobId: String): IO[Unit] =
    Deferred[IO, Unit].flatMap { fresh =>
      entries.get.flatMap { current =>
        current.get(jobId) match
          case Some(e) if e.status == "running" =>
            finalizedWaiters
              .modify { m =>
                m.get(jobId) match
                  case Some(existing) => (m, existing)
                  case None => (m + (jobId -> fresh), fresh)
              }
              .flatMap { waiter =>
                entries.get.flatMap { after =>
                  if after.get(jobId).exists(_.status == "running") then waiter.get
                  else completeFinalizedWaiter(jobId)
                }
              }
          case _ => IO.unit
      }
    }

  /**
   * 开启落盘（进程生命周期内幂等）。BashTool / RemoteExecutor 任务面在首个任务
   * 开启时调用（传 [[nebflow.shared.PathUtil.dataRoot]]）；测试不调用 = 纯内存。
   */
  def enablePersistence(dataRoot: os.Path): Unit =
    if persistDir.isEmpty then persistDir = Some(BgTaskOutputDisk.dir(dataRoot))

  /** 落盘目录（None = 未开启——spec 观测面）。 */
  def persistenceDir: Option[os.Path] = persistDir

  /**
   * 终态通知的**可读全文指针**（bash overhaul T5 / A1，分发器裁定 2026-11-04）：
   * 该 jobId 输出留存文件的**绝对路径**，且**文件确实存在**才返回。
   *
   * 为什么需要它：旧标注只说「full output: background-tasks panel, job <id>」——
   * agent 在面板里翻不到，等于「全文在哪」这一格是空的（作者 T5 口径要求「溢出
   * 全文落文件并**回路径**」）。
   *
   * 判据：`open` 时登记的行 writer 路径（本地腿恒有）→ 回落 `persistDir` 推导的
   * 同值路径（`bg-task-logs/<jobId>.log`，两处同源）→ **存在性检查**（不回报不存在
   * 的路径，那会让 agent 去翻一个空地址）。落盘未开启 / 文件尚未落地 / 远端留存
   * 在对端 ⇒ None，调用方回落面板指针，**绝不编造路径**。
   *
   * 纯同步读（volatile + 文件系统探测），可在非 IO 上下文调用（负载组装面）。
   */
  def readableOutputPath(jobId: String): Option[String] =
    val fromWriter = Option(writers.get(jobId)).map(_.path.toString)
    val fromDir = persistDir.map(dir => BgTaskOutputDisk.logPath(dir, jobId).toString)
    fromWriter
      .orElse(fromDir)
      .filter(p => java.nio.file.Files.isRegularFile(java.nio.file.Paths.get(p)))

  /**
   * 任务开启时建缓冲（BashTool 发起后台任务时调用）。幂等：已存在的 jobId
   * 返回原缓冲（防重复 open 撕出两个缓冲）。返回句柄供调用方造 append sink
   * （sink 捕获 buffer 直连，append 无需查表）；条目被留存淘汰后 sink 若因
   * 竞态迟到 append，写入的是孤儿缓冲——无副作用，GC 兜底。
   *
   * 落盘（输出查看补全批）：persistDir 已开启时为该任务建 LogWriter（行写惰性
   * 落盘），[[lineSink]] 消费。
   */
  def open(jobId: String, origin: Option[Origin] = None): IO[BgTaskOutputBuffer] =
    IO {
      if persistDir.isDefined && writers.get(jobId) == null then
        persistDir.foreach(dir =>
          writers.putIfAbsent(jobId, new BgTaskOutputDisk.LogWriter(BgTaskOutputDisk.logPath(dir, jobId)))
        )
      ()
    } *> entries
      .modify { m =>
        m.get(jobId) match
          case Some(e) => (m, (e.buffer, false))
          case None =>
            val buf = new BgTaskOutputBuffer(CapBytes)
            (m + (jobId -> Entry(buf, "running", None, None, None, 0L, origin)), (buf, true))
      }
      .flatTap { case (_, isNew) =>
        // 后台任务 × 热重启生存边界批（作者令 2026-11-29）：**在册即落账**——新建
        // 条目原子写 running start-meta（temp+move）。此前 meta 只在终态写：引擎在
        // 任务运行中死亡（kill -9 / 断电 / 无门停机）= 盘上无账，后继无从对账。
        // best-effort：写失败静默（回看兜底是尽力面，不反噬任务发起）。
        IO.whenA(isNew)(IO {
          persistDir.foreach { dir =>
            origin.foreach { o =>
              BgTaskOutputDisk.writeMeta(
                dir,
                BgTaskOutputDisk.Meta(
                  jobId = jobId,
                  status = "running",
                  startedAtMs = Some(if o.startedAtMs > 0L then o.startedAtMs else System.currentTimeMillis()),
                  description = if o.description.nonEmpty then Some(o.description) else None,
                  kind = Some(o.kind),
                  deviceName = if o.deviceName.nonEmpty then Some(o.deviceName) else None,
                  outputPath = if o.outputPath.nonEmpty then Some(o.outputPath) else None,
                  sessionId = o.sessionId
                )
              )
            }
          }
        })
      }
      .map(_._1)

  /**
   * OS 进程 id 补记（生存边界批）：spawn 落地时由 JobHealth 的 pidListener 调用
   * （runProcess bracket 的 IO blocking 上下文——同步 best-effort）。仅当盘上
   * meta 仍为 running 时改写——终态 meta 永不被 pid 补记降级回 running（首个
   * 终态语义胜出，与 finalizeTask 幂等纪律同款）。
   */
  def recordPid(jobId: String, pid: Long): Unit =
    persistDir.foreach { dir =>
      BgTaskOutputDisk.readMeta(dir, jobId).foreach { m =>
        if m.status == "running" then BgTaskOutputDisk.writeMeta(dir, m.copy(pid = Some(pid)))
      }
    }

  /** spec 清扫面：关闭落盘（enablePersistence 进程级单发，测试间不互相泄漏）。 */
  private[tools] def disablePersistenceForTest(): Unit = persistDir = None

  /**
   * sink 同线程复合口：内存缓冲 append + 落盘行写（persistDir 未开启 = 纯内存）。
   * BashTool 的 outputSink 单点消费——读取线程每次回调 O(1)（ConcurrentHashMap get）。
   */
  def lineSink(jobId: String, buffer: BgTaskOutputBuffer): String => Unit = line =>
    buffer.append(line)
    val w = writers.get(jobId)
    if w != null then w.writeLine(line)

  /**
   * 远程后台任务终态输出灌账（输出查看补全批）：open（幂等）→ 全量行 append
   * （单 IO 块直写缓冲 + writer——万行级输出不再逐行撕 IO）→ finalize，同一
   * 时序内完成——RemoteExecutor 在 unregister + WS completed 帧**之前**调用，
   * 前端详情卡首拍 /output 即命中终态留存。空输出也照样落账（终态空输出 =
   * 卡内「暂无输出」，好过 404「不可用」）。
   */
  def fillRemote(
    jobId: String,
    output: String,
    status: String,
    exitCode: Option[Int],
    errorHint: Option[String],
    origin: Origin
  ): IO[Unit] =
    open(jobId, Some(origin)).flatMap { buf =>
      IO {
        if output.nonEmpty then
          val w = writers.get(jobId)
          output.split("\n", -1).foreach { line =>
            buf.append(line)
            if w != null then w.writeLine(line)
          }
      }
    } *> finalizeTask(jobId, status, exitCode, errorHint)

  /**
   * 读取切片：offset = 字节游标（行粒度，见模块注释）。任务未知 → 落盘兜底
   * （输出查看补全批：留存被淘汰 / 引擎重启后，meta+log 仍可回看）；兜底也
   * 无 → None（REST 404：前端详情卡按「不可用」降级）。
   */
  def read(jobId: String, offset: Long): IO[Option[BgTaskOutput]] =
    entries.get.map(_.get(jobId)).flatMap {
      case Some(e) =>
        IO.pure {
          Some {
            val snap = e.buffer.snapshot(offset)
            BgTaskOutput(
              taskId = jobId,
              status = e.status,
              totalBytes = snap.totalBytes,
              totalLines = snap.totalLines,
              truncated = snap.truncated,
              output = snap.output,
              nextOffset = snap.totalBytes,
              finishedAtMs = e.finishedAtMs,
              exitCode = e.exitCode,
              errorHint = e.errorHint,
              kind = e.origin.map(_.kind),
              deviceName = e.origin.map(_.deviceName).filter(_.nonEmpty),
              outputPath = e.origin.flatMap(o => outputPathOf(jobId, o)),
              startedAtMs = e.origin.map(_.startedAtMs).filter(_ > 0L),
              description = e.origin.map(_.description).filter(_.nonEmpty)
            )
          }
        }
      case None => readFromDisk(jobId, offset)
    }

  /**
   * 读面 outputPath 单点：local = 引擎侧落盘 log 绝对路径（记录落盘位置）；
   * remote = 对端日志路径（origin 携带，拉尾目标）。均缺席 = None。
   */
  private def outputPathOf(jobId: String, o: Origin): Option[String] =
    if o.kind == "local" then persistDir.map(dir => BgTaskOutputDisk.logPath(dir, jobId).toString)
    else if o.outputPath.nonEmpty then Some(o.outputPath)
    else None

  /** 落盘兜底读（留存 miss 时）：meta 必需，log 缺席 = 空输出（终态无输出合法）。 */
  private def readFromDisk(jobId: String, offset: Long): IO[Option[BgTaskOutput]] =
    persistDir match
      case None => IO.pure(None)
      case Some(dir) =>
        IO.blocking {
          BgTaskOutputDisk.readMeta(dir, jobId).map { meta =>
            val slice = BgTaskOutputDisk.readSlice(dir, jobId, offset)
            BgTaskOutput(
              taskId = jobId,
              status = meta.status,
              totalBytes = meta.totalBytes,
              totalLines = meta.totalLines,
              truncated = meta.headDropped || meta.persistTruncated,
              output = slice.map(_._1).getOrElse(""),
              nextOffset = slice.map(_._2).getOrElse(meta.totalBytes),
              finishedAtMs = meta.finishedAtMs,
              exitCode = meta.exitCode,
              errorHint = meta.errorHint,
              kind = meta.kind,
              deviceName = meta.deviceName,
              outputPath = meta.outputPath,
              startedAtMs = meta.startedAtMs,
              description = meta.description
            )
          }
        }

  /**
   * 终态化（completed / failed / cancelled）：状态翻转 + 留存淘汰 + 落盘收口
   * （输出查看补全批：meta json 原子写 + writer flush/close + 目录 sweep）。
   * 幂等——已终态条目二次 finalize no-op（首个终态语义胜出，防 WS cancel 与
   * 完成回调竞态双写），落盘面同样只在首个终态写一次。运行中条目永不淘汰。
   */
  def finalizeTask(
    jobId: String,
    status: String,
    exitCode: Option[Int] = None,
    errorHint: Option[String] = None
  ): IO[Unit] =
    entries
      .modify { m =>
        m.get(jobId) match
          case Some(e) if e.status == "running" =>
            val seq = 1L + m.values.map(_.seq).foldLeft(0L)(math.max)
            val updated = e.copy(
              status = status,
              finishedAtMs = Some(System.currentTimeMillis()),
              exitCode = exitCode,
              errorHint = errorHint.map(_.take(200)),
              seq = seq
            )
            // 留存淘汰：本条入册后终态条目超 MaxRetained → 淘汰 seq 最小（最旧）。
            val next0 = m + (jobId -> updated)
            val terminal = next0.collect { case (id, ent) if ent.status != "running" => id -> ent.seq }
            val next =
              if terminal.size > MaxRetained then next0 - terminal.minBy(_._2)._1
              else next0
            (next, Some(updated))
          case _ => (m, None)
      }
      .flatMap {
        case None => IO.unit
        case Some(e) =>
          IO {
            val w = writers.remove(jobId)
            if w != null then w.flushClose()
            val snap = e.buffer.snapshot(0L)
            persistDir.foreach { dir =>
              BgTaskOutputDisk.writeMeta(
                dir,
                BgTaskOutputDisk.Meta(
                  jobId = jobId,
                  status = e.status,
                  exitCode = e.exitCode,
                  errorHint = e.errorHint,
                  startedAtMs = e.origin.map(_.startedAtMs).filter(_ > 0L),
                  finishedAtMs = e.finishedAtMs,
                  description = e.origin.map(_.description).filter(_.nonEmpty),
                  totalBytes = snap.totalBytes,
                  totalLines = snap.totalLines,
                  headDropped = snap.truncated,
                  persistTruncated = (w != null && w.persistTruncated),
                  kind = e.origin.map(_.kind),
                  deviceName = e.origin.map(_.deviceName).filter(_.nonEmpty),
                  outputPath = e.origin.map(_.outputPath).filter(_.nonEmpty),
                  // 生存边界批：pid 从盘上 start-meta 带过来（recordPid 补记的判活
                  // 输入不许被终态改写抹掉）；sessionId 随 origin 落终态账。
                  pid = BgTaskOutputDisk.readMeta(dir, jobId).flatMap(_.pid),
                  sessionId = e.origin.flatMap(_.sessionId)
                )
              )
              BgTaskOutputDisk.sweep(dir)
            }
          }
      }
      .guarantee(completeFinalizedWaiter(jobId))

  /**
   * #753 快照行数面（批量）：jobId → 当前 totalLines——activeBgTasks 快照
   * （BgTaskRegistry.activeTasksJson）单次调用携带全部在册任务的已产出行数，
   * 页面刷新后前端行数 chip 不再依赖心跳帧的迟到。无缓冲（remote / 已淘汰）
   * 的任务不入 Map（消费方 getOrElse 0）。
   */
  def lineCounts: IO[Map[String, Long]] =
    entries.get.map { m =>
      m.view.map { case (id, e) => id -> e.buffer.snapshot(0L).totalLines }.toMap
    }

  /**
   * death-watch 误报修复批 ⑤ 观测面：jobId → 输出缓冲**最近一次 append 戳**（ms；
   * 0 = 从未 append / 条目不在册）。判死二次确认读它判「近 N 秒输出是否仍在增长」——
   * 真活着的任务（如正在吐编译日志的 sbt）缓冲 append 戳持续刷新，据此豁免一轮
   * 收割（实证 887c8244：行在、任务图无、进程活、输出增长）。
   */
  def lastOutputAt(jobId: String): IO[Option[Long]] =
    entries.get.map(_.get(jobId).map(_.buffer.lastAppendAt))

  // ── 崩溃对账（后台任务 × 热重启生存边界批 · 作者令 2026-11-29）────────────
  //
  // 语义：boot 时扫描落盘 meta 里 status=running 的残留行——上一引擎在任务运行中
  // 死亡（kill -9 / 断电 / 无门停机强退）留下的孤儿账。**只记账，零动作**：不杀
  // 进程、不注册回内存 registry、不触发任何重跑（#3341 裁定精神：agent 手动恢复、
  // 未决工具绝不重放——本对账同一精神：如实呈报，不代为决策）。
  //
  // 判类（ProcessHandle 跨平台活性探测；本地面 spawn 后 recordPid 补记 pid）：
  //   - orphan-alive     = pid 仍存活：进程还在（stdout 泵已随旧引擎死亡，盘上 log
  //     冻结；非子进程无等待原语/退出码，**不可接管**——重启门本应阻止这种越过，
  //     这是崩溃/强停路径的兜底账面）。
  //   - died-with-engine = pid 已死：随引擎一起终结（被关机钩子杀 / 管道断裂退出）。
  //   - unknown-pid      = 无 pid 记录（极早死亡，未及补记）。
  //
  // 记账出口：逐行 WARN + `<dir>/reconcile-latest.json` 汇总（固定名覆盖写，每次
  // boot 一份）+ 所属会话 BgTaskLedger.markOrphaned（续会话手动恢复时拾取——文本
  // 记账，非工具重放）。
  //
  // 边界（如实申报）：① PID 复用可能把已死任务误判 alive——本对账只写日志/汇总，
  // 不据此采取任何动作，误判影响面 = 一行日志口径；② 远端（kind=remote）任务进程
  // 跑在对端设备，本侧 pid 缺席 ⇒ 一律 unknown-pid 口径，进程本身不受本侧重启影响
  // （远端生存边界）；③ bootEpoch 前开启的行才入账（本 boot 新任务不误报）。
  def reconcileInterruptedAtBoot: IO[Unit] =
    val bootEpoch = System.currentTimeMillis()
    persistDir match
      case None => IO.unit
      case Some(dir) =>
        val scan = IO.blocking {
          val rows =
            if os.exists(dir) then
              os.list(dir)
                .filter(_.last.endsWith(".meta.json"))
                .flatMap(p => BgTaskOutputDisk.readMeta(dir, p.last.stripSuffix(".meta.json")))
                .filter(m => m.status == "running" && m.startedAtMs.forall(_ < bootEpoch))
                .toList
            else Nil
          rows.map { m =>
            val verdict = m.pid match
              case Some(p) =>
                val h = ProcessHandle.of(p)
                if h.isPresent && h.get().isAlive then "orphan-alive" else "died-with-engine"
              case None => "unknown-pid"
            (m, verdict)
          }
        }
        val account = (rows: List[(BgTaskOutputDisk.Meta, String)]) =>
          val ledgerLeg: IO[Unit] = rows.traverse_ { case (m, verdict) =>
            logger.warn(
              s"[bg-crash-accounting] task ${m.jobId} (${m.description.getOrElse("background task")}) was RUNNING " +
                s"when the previous engine died — verdict=$verdict pid=${m.pid.getOrElse(-1L)} " +
                s"session=${m.sessionId.getOrElse("?")} kind=${m.kind.getOrElse("?")} — " +
                "not re-attached, not re-run (manual revival only)"
            ) *> m.sessionId.traverse_ { sid =>
              BgTaskLedger.markOrphaned(
                sid,
                List((m.jobId, m.description.getOrElse("background task"), BgTaskOutputDisk.readTail(dir, m.jobId)))
              )
            }
          }
          val summaryLeg: IO[Unit] = IO {
            val summary = io.circe.Json.obj(
              "bootEpochMs" -> io.circe.Json.fromLong(bootEpoch),
              "count" -> io.circe.Json.fromInt(rows.size),
              "tasks" -> io.circe.Json.fromValues(rows.map { case (m, v) =>
                io.circe.Json.obj(
                  "jobId" -> io.circe.Json.fromString(m.jobId),
                  "verdict" -> io.circe.Json.fromString(v),
                  "pid" -> m.pid.map(p => io.circe.Json.fromLong(p)).getOrElse(io.circe.Json.Null),
                  "sessionId" -> m.sessionId.map(io.circe.Json.fromString(_)).getOrElse(io.circe.Json.Null),
                  "kind" -> m.kind.map(io.circe.Json.fromString(_)).getOrElse(io.circe.Json.Null),
                  "description" -> m.description.map(io.circe.Json.fromString(_)).getOrElse(io.circe.Json.Null),
                  "startedAtMs" -> m.startedAtMs.map(ms => io.circe.Json.fromLong(ms)).getOrElse(io.circe.Json.Null)
                )
              })
            )
            os.write.over(dir / "reconcile-latest.json", summary.noSpaces, createFolders = true)
            ()
          }
          ledgerLeg *> summaryLeg
        scan.flatMap(rows => if rows.isEmpty then IO.unit else account(rows))
    end match
  end reconcileInterruptedAtBoot
end BgTaskOutputStore

/**
 * 见 [[BgTaskOutputStore]]。行粒度字节游标缓冲：每行记账 (起始字节偏移, 文本)，
 * cap 超限时从头丢行（保末尾窗），totalBytes/totalLines 永远全量。
 */
final class BgTaskOutputBuffer(capBytes: Int):

  private val lock: Object = new Object()
  private val lines: ArrayDeque[(Long, String)] = new ArrayDeque[(Long, String)]()
  private var endOffset: Long = 0L // 下一行的起始偏移 = 已写入总字节
  private var totalLines: Long = 0L
  private var droppedHead: Boolean = false

  /** 最近一行 append 的墙钟戳（death-watch 误报修复批 ⑤ 的增长判据；0 = 从未 append）。 */
  private var lastAppendAtMs: Long = 0L

  /**
   * 追加一行（读取线程并发调用，锁内 O(1)；超限从头丢行，至少保一行——单行
   * 超限也保它，尾窗不空）。行字节记 UTF-8 长度 + 1（换行）——offset /
   * totalBytes / 切片三处同口径，自洽。
   */
  def append(line: String): Unit = lock.synchronized {
    lines.addLast((endOffset, line))
    endOffset += line.getBytes(StandardCharsets.UTF_8).length.toLong + 1L
    totalLines += 1L
    lastAppendAtMs = System.currentTimeMillis()
    while lines.size() > 1 && endOffset - lines.peekFirst()._1 > capBytes.toLong do
      lines.removeFirst()
      droppedHead = true
  }

  /** 最近一次 append 戳（ms；0 = 从未 append）——只读，供 death-watch 增长确认。 */
  def lastAppendAt: Long = lock.synchronized(lastAppendAtMs)

  /** 切片快照（独立 case class——项目 Scala 版本未开 named tuples）。 */
  final case class Snapshot(output: String, totalBytes: Long, totalLines: Long, truncated: Boolean)

  /**
   * 切片快照：返回窗口内起始偏移 ≥ offset 的行按行序拼接。
   * truncated = 头部曾被丢弃（缓冲级属性，与请求 offset 无关——客户端首拍
   * offset=0 即能据此标注「仅尾窗」）。
   */
  def snapshot(offset: Long): Snapshot =
    lock.synchronized {
      val sb = new StringBuilder
      val it = lines.iterator()
      while it.hasNext do
        val (startOff, text) = it.next()
        if startOff >= offset then
          if sb.nonEmpty then sb.append('\n')
          sb.append(text)
      Snapshot(sb.toString, endOffset, totalLines, droppedHead)
    }
end BgTaskOutputBuffer
