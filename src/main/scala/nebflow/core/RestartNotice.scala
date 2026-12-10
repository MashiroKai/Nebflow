package nebflow.core

import cats.effect.IO
import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
import io.circe.parser.parse as parseJson
import io.circe.syntax.*
import io.circe.{Codec, Decoder, Encoder}
import nebflow.core.project.BootDispatcherWake
import nebflow.shared.NebflowLogger

import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId}
import java.util.concurrent.TimeUnit

/**
 * 重启通报与原因判定单点（restart-notice 批）：
 *   1. 采集上一实例最后活动时间（`instance-activity.json` + 磁盘证据兜底）；
 *   2. 消费优雅停机标记（`shutdown-marker.json` → 归档 `shutdown-marker.last.json`）与
 *      看门狗拉起通知（`watchdog-restart-notice.json` → 归档）；
 *   3. 读取系统本次启动时间（Windows/macOS/Linux），按优先级判定重启原因：
 *      优雅停机（升级/热重启/手动重启/手动停止） → 看门狗拉起 → 开机自启（OS 启动晚于上一实例最后活动） → 未知；
 *   4. 消费上一实例遗留的被杀后台任务快照（`bg-tasks-inflight.json`）。
 */
object RestartNotice:

  private val logger = NebflowLogger.forName("nebflow.core.RestartNotice")

  val ActivityFileName: String = "instance-activity.json"
  val ShutdownArchiveFileName: String = "shutdown-marker.last.json"
  val BgTasksInFlightFileName: String = "bg-tasks-inflight.json"

  private val TimeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault())

  def formatTs(epochMs: Long): String =
    if epochMs <= 0L then "未知"
    else TimeFormatter.format(Instant.ofEpochMilli(epochMs))

  final case class InstanceActivity(
    pid: Long,
    bootId: String,
    startedAtMs: Long,
    lastActiveAtMs: Long
  )

  object InstanceActivity:
    given Codec[InstanceActivity] = Codec.from(deriveDecoder, deriveEncoder)

  final case class BgTaskSnapshotEntry(
    jobId: String,
    sessionId: String,
    rootSessionId: String,
    description: String,
    kind: String,
    startedAtMs: Long,
    persistent: Boolean,
    originLabel: String = ""
  )

  object BgTaskSnapshotEntry:
    given Codec[BgTaskSnapshotEntry] = Codec.from(deriveDecoder, deriveEncoder)

  sealed trait RestartCause:
    def label: String
    def evidence: String

  object RestartCause:

    final case class Upgrade(detail: String) extends RestartCause:
      val label: String = "升级／热重启"
      val evidence: String = detail

    final case class ManualRestart(detail: String) extends RestartCause:
      val label: String = "手动重启"
      val evidence: String = detail

    final case class ManualStop(detail: String) extends RestartCause:
      val label: String = "手动停止后重启"
      val evidence: String = detail

    final case class Graceful(detail: String) extends RestartCause:
      val label: String = "优雅停机后重启"
      val evidence: String = detail

    final case class Watchdog(record: WatchdogRestartNotice.Record, actualNewPid: Long) extends RestartCause:
      val label: String = s"看门狗自动拉起（${record.stage}）"
      val evidence: String = WatchdogRestartNotice.formatSummaryLine(record, actualNewPid)

    final case class PostBoot(osBootTimeMs: Long, prevLastActiveAtMs: Long) extends RestartCause:
      val label: String = "非优雅停机后开机自启（疑似蓝屏／断电／整机重启）"

      val evidence: String =
        s"无优雅停机标记、无看门狗通知；系统开机时刻（${formatTs(osBootTimeMs)}）晚于上一实例最后活动时刻（${formatTs(prevLastActiveAtMs)}）"

    final case class Unknown(detail: String) extends RestartCause:
      val label: String = "未知（非优雅中断）"
      val evidence: String = detail
  end RestartCause

  def activityPath(dataRoot: os.Path): os.Path = dataRoot / ActivityFileName
  def shutdownArchivePath(dataRoot: os.Path): os.Path = dataRoot / ShutdownArchiveFileName
  def bgTasksInFlightPath(dataRoot: os.Path): os.Path = dataRoot / BgTasksInFlightFileName

  /**
   * 写入优雅停机标记（供 CLI stop/restart、HotRestart、GracefulInterruptHook 共用）。
   * 若 10 秒内已有更具体的标记且 `overwriteIfRecent = false`，则保留既有标记。
   */
  def writeShutdownMarker(
    dataRoot: os.Path,
    bootId: String,
    cause: String,
    at: Long = System.currentTimeMillis(),
    overwriteIfRecent: Boolean = true
  ): Unit =
    try
      val p = dataRoot / BootDispatcherWake.ShutdownMarkerFileName
      val skip =
        if overwriteIfRecent || !os.exists(p) then false
        else
          parseJson(os.read(p))
            .flatMap(_.as[BootDispatcherWake.ShutdownMarker])
            .toOption
            .exists(existing => (at - existing.at) < 10_000L && existing.cause.nonEmpty)
      if !skip then
        val m = BootDispatcherWake.ShutdownMarker(
          v = 1,
          kind = "graceful",
          at = at,
          bootId = bootId,
          cause = cause
        )
        os.makeDir.all(dataRoot)
        AtomicJson.writeSync(p, m.asJson.noSpaces)
    catch
      case e: Throwable =>
        logger.warn(s"writeShutdownMarker failed at $dataRoot: ${e.getMessage}")

  /** 读取并原子归档 `shutdown-marker.json`（排除本实例自己写的）。 */
  def consumeShutdownMarker(dataRoot: os.Path, currentBootId: String): IO[Option[BootDispatcherWake.ShutdownMarker]] =
    IO.blocking {
      val p = dataRoot / BootDispatcherWake.ShutdownMarkerFileName
      if !os.exists(p) then None
      else
        val parsed =
          try parseJson(os.read(p)).flatMap(_.as[BootDispatcherWake.ShutdownMarker]).toOption
          catch case _: Throwable => None
        val arch = shutdownArchivePath(dataRoot)
        try
          os.makeDir.all(arch / os.up)
          os.move.over(p, arch)
        catch
          case _: Throwable =>
            try os.remove(p)
            catch case _: Throwable => ()
        parsed.filter(_.bootId != currentBootId)
    }

  /** 读取并消费 `watchdog-restart-notice.json`（仅归档，不再单独向根会话发信）。 */
  def consumeWatchdogNotice(dataRoot: os.Path): IO[Option[WatchdogRestartNotice.Record]] =
    IO.blocking {
      val pending = WatchdogRestartNotice.noticeFile(dataRoot)
      if !os.exists(pending) then None
      else
        val raw =
          try os.read(pending)
          catch case _: Throwable => ""
        val parsed = WatchdogRestartNotice.parse(raw)
        val arch = WatchdogRestartNotice.archiveFile(dataRoot)
        try
          os.makeDir.all(arch / os.up)
          os.move.over(pending, arch)
        catch
          case _: Throwable =>
            try os.remove(pending)
            catch case _: Throwable => ()
        parsed match
          case Right(rec) => Some(rec)
          case Left(err) =>
            logger.warn(s"Ignoring malformed watchdog restart notice: $err")
            None
    }

  def readPreviousActivity(dataRoot: os.Path): IO[Option[InstanceActivity]] =
    IO.blocking {
      val p = activityPath(dataRoot)
      if !os.exists(p) then None
      else parseJson(os.read(p)).flatMap(_.as[InstanceActivity]).toOption
    }.handleErrorWith(e => logger.warn(s"readPreviousActivity failed: ${e.getMessage}").as(None))

  def writeInstanceActivity(dataRoot: os.Path, activity: InstanceActivity): IO[Unit] =
    IO.blocking {
      os.makeDir.all(dataRoot)
      AtomicJson.writeSync(activityPath(dataRoot), activity.asJson.noSpaces)
    }.handleErrorWith(e => logger.warn(s"writeInstanceActivity failed: ${e.getMessage}"))

  def writeBgTasksInFlight(dataRoot: os.Path, entries: List[BgTaskSnapshotEntry]): Unit =
    try
      val p = bgTasksInFlightPath(dataRoot)
      if entries.isEmpty then
        if os.exists(p) then os.remove(p)
      else
        os.makeDir.all(dataRoot)
        AtomicJson.writeSync(p, entries.asJson.noSpaces)
    catch
      case e: Throwable =>
        logger.warn(s"writeBgTasksInFlight failed: ${e.getMessage}")

  /** 读取并清空上一实例遗留的未完成后台任务快照（仅取 startedAtMs < currentStartedAtMs 的条目）。 */
  def consumeKilledBgTasks(dataRoot: os.Path, currentStartedAtMs: Long): IO[List[BgTaskSnapshotEntry]] =
    IO.blocking {
      val p = bgTasksInFlightPath(dataRoot)
      if !os.exists(p) then Nil
      else
        val parsed =
          try parseJson(os.read(p)).flatMap(_.as[List[BgTaskSnapshotEntry]]).getOrElse(Nil)
          catch case _: Throwable => Nil
        try os.remove(p)
        catch case _: Throwable => ()
        parsed.filter(_.startedAtMs < currentStartedAtMs)
    }

  /** 读取操作系统本次开机时间戳（epoch ms），支持 Windows / Linux / macOS，fail-soft 返回 None。 */
  def currentOsBootTimeMs: IO[Option[Long]] =
    IO.blocking {
      val osName = System.getProperty("os.name", "").toLowerCase
      if osName.contains("win") then queryWindowsBootTimeMs()
      else if osName.contains("mac") || osName.contains("darwin") then queryMacBootTimeMs()
      else queryLinuxBootTimeMs()
    }.handleError(_ => None)

  private def queryWindowsBootTimeMs(): Option[Long] =
    val pb = new ProcessBuilder(
      "powershell",
      "-NoProfile",
      "-Command",
      "[DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - [Environment]::TickCount64"
    )
    pb.redirectErrorStream(true)
    val proc = pb.start()
    val finished = proc.waitFor(3, TimeUnit.SECONDS)
    if !finished then
      proc.destroyForcibly()
      None
    else if proc.exitValue() != 0 then None
    else
      val out = new String(proc.getInputStream.readAllBytes(), "UTF-8").trim
      out.linesIterator.toList.lastOption.flatMap(_.trim.toLongOption).filter(_ > 0L)

  private def queryLinuxBootTimeMs(): Option[Long] =
    val p = os.Path("/proc/stat")
    if !os.exists(p) then None
    else
      os.read
        .lines(p)
        .collectFirst {
          case line if line.startsWith("btime ") =>
            line.stripPrefix("btime ").trim.toLongOption.map(_ * 1000L)
        }
        .flatten

  private def queryMacBootTimeMs(): Option[Long] =
    val pb = new ProcessBuilder("sysctl", "-n", "kern.boottime")
    pb.redirectErrorStream(true)
    val proc = pb.start()
    val finished = proc.waitFor(2, TimeUnit.SECONDS)
    if !finished then
      proc.destroyForcibly()
      None
    else if proc.exitValue() != 0 then None
    else
      val out = new String(proc.getInputStream.readAllBytes(), "UTF-8")
      val rx = """sec\s*=\s*(\d+)""".r
      rx.findFirstMatchIn(out).flatMap(_.group(1).toLongOption).map(_ * 1000L)

  /**
   * 重启原因判定单点（纯函数，严格按优先级）：
   *   1. 优雅停机标记（或当前正处于热重启交接 `hotRestartActive`）→ 升级/热重启、手动重启、手动停止、优雅停机；
   *   2. 看门狗拉起通知文件 → 看门狗自动拉起；
   *   3. 系统启动时间晚于上一实例最后活动时间 → 蓝屏/断电后开机自启；
   *   4. 否则 → 未知（非优雅中断）。
   */
  def determineCause(
    shutdownMarker: Option[BootDispatcherWake.ShutdownMarker],
    watchdogRecord: Option[WatchdogRestartNotice.Record],
    osBootTimeMs: Option[Long],
    prevLastActiveAtMs: Option[Long],
    actualNewPid: Long,
    hotRestartActive: Boolean = false
  ): RestartCause =
    if hotRestartActive then
      val markerNote = shutdownMarker.map(m => s"；停机标记 cause=${m.cause} at=${formatTs(m.at)}").getOrElse("")
      RestartCause.Upgrade(s"依据：热重启交接上下文（SuccessorContext）到位$markerNote")
    else
      shutdownMarker match
        case Some(m) =>
          val lower = m.cause.toLowerCase
          val baseDetail = s"依据：优雅停机标记（cause=${m.cause}, at=${formatTs(m.at)}, boot=${m.bootId}）"
          if lower.contains("upgrade") || lower.contains("hot-restart") then RestartCause.Upgrade(baseDetail)
          else if lower.contains("restart") then RestartCause.ManualRestart(baseDetail)
          else if lower.contains("stop") || lower.contains("sigint") || lower.contains("sigterm") then
            RestartCause.ManualStop(baseDetail)
          else RestartCause.Graceful(baseDetail)
        case None =>
          watchdogRecord match
            case Some(rec) => RestartCause.Watchdog(rec, actualNewPid)
            case None =>
              (osBootTimeMs, prevLastActiveAtMs) match
                case (Some(bootMs), Some(lastMs)) if bootMs > lastMs =>
                  RestartCause.PostBoot(bootMs, lastMs)
                case (Some(bootMs), Some(lastMs)) =>
                  RestartCause.Unknown(
                    s"无优雅停机标记、无看门狗通知；系统开机时刻（${formatTs(bootMs)}）不晚于上一实例最后活动（${formatTs(lastMs)}），可能为进程被强杀或 JVM 崩溃后拉起"
                  )
                case _ =>
                  RestartCause.Unknown("无优雅停机标记、无看门狗通知，且缺少系统开机时间或上一实例活动时间基线")

end RestartNotice
