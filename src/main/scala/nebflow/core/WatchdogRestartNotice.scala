package nebflow.core

import cats.effect.IO
import io.circe.parser.parse as parseJson
import nebflow.shared.NebflowLogger

/**
 * 看门狗自动拉起通知（watchdog-restart-notice 批）：
 *   1. 看门狗脚本（nebflow-watchdog.win.ps1）在 Stage1 拉起时写出
 *      `<dataRoot>/logs/guard/watchdog-restart-notice.json`（含时间、旧 PID、
 *      退出线索、触发的连续失败次数、崩溃日志路径）。
 *   2. 新实例启动并在 `GatewayMain` 就绪后调用 `consumeAndNotify`：
 *      - 原子消费并归档为 `watchdog-restart-notice.last.json`（保证每轮只报一次）；
 *      - 通过既有根会话入口（Nebula `bootRoot`）向作者主动汇报一行事实。
 */
object WatchdogRestartNotice:

  private val logger = NebflowLogger.forName("nebflow.core.WatchdogRestartNotice")

  val NoticeFileName: String = "watchdog-restart-notice.json"
  val ArchiveFileName: String = "watchdog-restart-notice.last.json"

  final case class Record(
    schemaVersion: Int,
    triggeredAt: String,
    stage: String,
    failCount: Int,
    oldPid: Option[Long],
    newPid: Option[Long],
    exitClue: Option[String],
    crashLogPath: Option[String],
    engineHome: Option[String],
    port: Option[Int]
  )

  def noticeFile(dataRoot: os.Path): os.Path =
    dataRoot / "logs" / "guard" / NoticeFileName

  def archiveFile(dataRoot: os.Path): os.Path =
    dataRoot / "logs" / "guard" / ArchiveFileName

  def parse(raw: String): Either[String, Record] =
    val cleaned = raw.stripPrefix("\uFEFF").trim
    if cleaned.isEmpty then Left("watchdog restart notice is empty")
    else
      parseJson(cleaned).left
        .map(err => s"invalid JSON: ${err.message}")
        .flatMap { json =>
          val c = json.hcursor
          for
            triggeredAt <- c.get[String]("triggeredAt").left.map(_.message)
            stage <- c.get[String]("stage").left.map(_.message)
            failCount <- c.get[Int]("failCount").left.map(_.message)
          yield Record(
            schemaVersion = c.get[Int]("schemaVersion").getOrElse(1),
            triggeredAt = triggeredAt,
            stage = stage,
            failCount = failCount,
            oldPid = c.get[Long]("oldPid").toOption.filter(_ > 0),
            newPid = c.get[Long]("newPid").toOption.filter(_ > 0),
            exitClue = c.get[String]("exitClue").toOption.map(_.trim).filter(_.nonEmpty),
            crashLogPath = c.get[String]("crashLogPath").toOption.map(_.trim).filter(_.nonEmpty),
            engineHome = c.get[String]("engineHome").toOption.map(_.trim).filter(_.nonEmpty),
            port = c.get[Int]("port").toOption.filter(_ > 0)
          )
        }

  def formatSummaryLine(record: Record, actualNewPid: Long): String =
    val resolvedNewPid = record.newPid.getOrElse(actualNewPid)
    val oldPidStr = record.oldPid.map(_.toString).getOrElse("未知")
    val clueStr = record.exitClue.getOrElse("无")
    val crashStr = record.crashLogPath.getOrElse("未检测到 hs_err_pid 日志")
    s"[看门狗自动拉起通知] 时间=${record.triggeredAt} | 阶段=${record.stage} | 连续失败=${record.failCount}次 | 旧PID=$oldPidStr（退出线索：$clueStr） | 新PID=$resolvedNewPid | 崩溃日志=$crashStr"

  def formatRootPrompt(record: Record, actualNewPid: Long): String =
    val line = formatSummaryLine(record, actualNewPid)
    s"""[系统通知 · 看门狗自动拉起]
       |本实例刚由看门狗（${record.stage}）自动拉起。请直接向作者汇报以下一行事实（不要猜测原因，如实转述即可）：
       |$line""".stripMargin

  /**
   * 检查并消费 `<dataRoot>/logs/guard/watchdog-restart-notice.json`：
   * 仅当文件存在且解析成功时归档并触发 `notifyRoot(rootSessionId, prompt)`。
   */
  def consumeAndNotify(
    dataRoot: os.Path,
    rootSessionId: String,
    actualNewPid: Long = ProcessHandle.current().pid()
  )(
    notifyRoot: (String, String) => IO[Unit]
  ): IO[Option[Record]] =
    IO.blocking {
      val pending = noticeFile(dataRoot)
      if !os.exists(pending) then None
      else
        val raw =
          try os.read(pending)
          catch case e: Throwable => s""
        val parsed = parse(raw)
        val arch = archiveFile(dataRoot)
        try
          os.makeDir.all(arch / os.up)
          os.move.over(pending, arch)
        catch
          case _: Throwable =>
            try os.remove(pending)
            catch case _: Throwable => ()
        Some(parsed)
    }.flatMap {
      case None => IO.pure(None)
      case Some(Left(err)) =>
        logger.warn(s"Ignoring malformed watchdog restart notice: $err").as(None)
      case Some(Right(record)) =>
        val line = formatSummaryLine(record, actualNewPid)
        logger.info(line) *> {
          if rootSessionId.trim.isEmpty then
            logger
              .warn("Root session id is empty; watchdog restart notice logged only")
              .as(Some(record))
          else
            notifyRoot(rootSessionId, formatRootPrompt(record, actualNewPid))
              .handleErrorWith(e =>
                logger.warn(s"Failed to deliver watchdog restart notice to root session: ${e.getMessage}")
              )
              .as(Some(record))
        }
    }

end WatchdogRestartNotice
