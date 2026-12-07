package nebflow.llm.memory

import cats.effect.IO
import io.circe.generic.semiauto.*
import io.circe.parser.decode
import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json}
import nebflow.core.memory.{StructuredMemoryStore, VisibleMessageFilter}
import nebflow.core.memory.VisibleMessageFilter.MessageEnvelope
import nebflow.core.tools.{MemoryCommitTool, MemoryLookupTool}
import org.sqlite.SQLiteConfig

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, StandardCopyOption}
import java.sql.DriverManager
import java.util.UUID
import scala.concurrent.duration.*

/**
 * 阶段三：历史消息批量回填运行器（安全、可幂等、支持断点水位线续跑与错误降级统计）。
 *
 * 纪律（对齐合流设计 §5.1 & 工程安全铁律）：
 * - 默认 `dryRun = true`；只读取显式传入的 `recallDb` 副本并写入显式传入的 `dataRoot`；
 * - 窗口级 `windowKey` 幂等去重（`StructuredMemoryStore.windowExists`）+ `backfill-cursor.json` 断点续跑；
 * - 支持 `--limit`、批大小、`batchIntervalMs` 节流与单批失败降级统计（单批失败不中断整批）。
 */
object MemoryBackfillRunner:

  final case class BackfillConfig(
    recallDb: os.Path,
    dataRoot: os.Path,
    dryRun: Boolean = true,
    limit: Int = 500,
    batchSize: Int = 40,
    batchIntervalMs: Long = 0L,
    reverseChronological: Boolean = true,
    sessionFilter: Option[String] = None,
    resetCursor: Boolean = false,
    timeout: FiniteDuration = SmallLlmMemoryExtractor.DefaultTimeout
  )

  final case class BackfillStats(
    dryRun: Boolean,
    reverseChronological: Boolean,
    scannedMessages: Int,
    filteredEnvelopes: Int,
    windowsTotal: Int,
    windowsProcessed: Int,
    windowsSkippedExisting: Int,
    windowsFailed: Int,
    cursorTs: Option[Long],
    cursorId: Option[Long],
    errors: List[String]
  ):
    def toJson: Json = Json.obj(
      "dryRun" -> dryRun.asJson,
      "reverseChronological" -> reverseChronological.asJson,
      "scannedMessages" -> scannedMessages.asJson,
      "filteredEnvelopes" -> filteredEnvelopes.asJson,
      "windowsTotal" -> windowsTotal.asJson,
      "windowsProcessed" -> windowsProcessed.asJson,
      "windowsSkippedExisting" -> windowsSkippedExisting.asJson,
      "windowsFailed" -> windowsFailed.asJson,
      "cursorTs" -> cursorTs.asJson,
      "cursorId" -> cursorId.asJson,
      "errors" -> errors.asJson
    )

    def renderText: List[String] = List(
      s"Memory Backfill (${if dryRun then "DRY-RUN" else "APPLY"}, order=${if reverseChronological then "DESC" else "ASC"})",
      s"  scannedMessages:        $scannedMessages",
      s"  filteredEnvelopes:      $filteredEnvelopes",
      s"  windowsTotal:           $windowsTotal",
      s"  windowsProcessed:       $windowsProcessed",
      s"  windowsSkippedExisting: $windowsSkippedExisting",
      s"  windowsFailed:          $windowsFailed",
      s"  cursor:                 ${cursorTs.map(t => s"ts=$t,id=${cursorId.getOrElse(0L)}").getOrElse("none")}"
    ) ++ (if errors.isEmpty then Nil else List("  errors:") ++ errors.map(e => s"    - $e"))

  private final case class CursorPoint(ts: Long, id: Long)
  private final case class CursorState(
    reverseCursor: Option[CursorPoint] = None,
    forwardCursor: Option[CursorPoint] = None
  )

  private given Encoder[CursorPoint] = deriveEncoder
  private given Decoder[CursorPoint] = deriveDecoder
  private given Encoder[CursorState] = deriveEncoder
  private given Decoder[CursorState] = deriveDecoder

  def cursorFileOf(dataRoot: os.Path): os.Path =
    dataRoot / "structured-memory" / "backfill-cursor.json"

  def run(
    config: BackfillConfig,
    llmTurn: SmallLlmMemoryExtractor.SmallLlmTurn,
    taskExists: String => Boolean = MemoryCommitTool.defaultTaskExists,
    ledgerLookup: String => Option[MemoryLookupTool.TaskSnapshot] = MemoryLookupTool.defaultLedgerLookup
  ): IO[BackfillStats] =
    if !os.isFile(config.recallDb) then
      IO.pure(
        BackfillStats(
          dryRun = config.dryRun,
          reverseChronological = config.reverseChronological,
          scannedMessages = 0,
          filteredEnvelopes = 0,
          windowsTotal = 0,
          windowsProcessed = 0,
          windowsSkippedExisting = 0,
          windowsFailed = 0,
          cursorTs = None,
          cursorId = None,
          errors = List(s"recall db not found: ${config.recallDb}")
        )
      )
    else
      IO.defer {
        val cFile = cursorFileOf(config.dataRoot)
        val prevCursorState =
          if config.resetCursor then CursorState()
          else readCursor(cFile)
        val activeCursor =
          if config.reverseChronological then prevCursorState.reverseCursor
          else prevCursorState.forwardCursor

        val rows = readRecallRows(
          recallDb = config.recallDb,
          cursor = activeCursor,
          reverse = config.reverseChronological,
          limit = config.limit.max(1),
          sessionFilter = config.sessionFilter
        )

        if rows.isEmpty then
          IO.pure(
            BackfillStats(
              dryRun = config.dryRun,
              reverseChronological = config.reverseChronological,
              scannedMessages = 0,
              filteredEnvelopes = 0,
              windowsTotal = 0,
              windowsProcessed = 0,
              windowsSkippedExisting = 0,
              windowsFailed = 0,
              cursorTs = activeCursor.map(_.ts),
              cursorId = activeCursor.map(_.id),
              errors = Nil
            )
          )
        else
          val bySession = rows.groupBy(_._2).toList.sortBy(_._1)
          val windows = bySession.flatMap { (sid, sRows) =>
            // 按时间升序整理单会话切片，保证 windowKey 跨正/倒序扫描稳定一致
            val ascRows = sRows.sortBy(r => (r._3, r._1))
            ascRows.grouped(config.batchSize.max(1)).toList.flatMap { chunk =>
              val envelopes = VisibleMessageFilter.filterFromRecallRows(chunk)
              if envelopes.isEmpty then None
              else
                val wk = VisibleMessageFilter.computeWindowKey(Some(sid), envelopes)
                Some((sid, wk, envelopes))
            }
          }

          val totalEnvelopes = windows.map(_._3.size).sum
          var processed = 0
          var skippedExisting = 0
          var failed = 0
          val errBuf = List.newBuilder[String]

          def stepWindows(remaining: List[(String, String, List[MessageEnvelope])], isFirst: Boolean): IO[Unit] =
            remaining match
              case Nil => IO.unit
              case (sid, wk, envs) :: tail =>
                val exists = scala.util.Try(StructuredMemoryStore.windowExists(config.dataRoot, wk)).getOrElse(false)
                if exists then
                  skippedExisting += 1
                  stepWindows(tail, isFirst)
                else if config.dryRun then
                  stepWindows(tail, isFirst)
                else
                  val pause =
                    if !isFirst && config.batchIntervalMs > 0 then IO.sleep(config.batchIntervalMs.millis)
                    else IO.unit
                  pause *>
                    SmallLlmMemoryExtractor
                      .extractEnvelopes(
                        dataRoot = config.dataRoot,
                        envelopes = envs,
                        sessionId = Some(sid),
                        llmTurn = llmTurn,
                        taskExists = taskExists,
                        ledgerLookup = ledgerLookup,
                        timeout = config.timeout
                      )
                      .attempt
                      .flatMap {
                        case Right(_) =>
                          processed += 1
                          stepWindows(tail, isFirst = false)
                        case Left(e) =>
                          failed += 1
                          errBuf += s"window=$wk: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}"
                          stepWindows(tail, isFirst = false)
                      }

          stepWindows(windows, isFirst = true).map { _ =>
            val lastRow = rows.last
            val nextCursor = CursorPoint(lastRow._3, lastRow._1)
            if !config.dryRun then
              val updatedState =
                if config.reverseChronological then prevCursorState.copy(reverseCursor = Some(nextCursor))
                else prevCursorState.copy(forwardCursor = Some(nextCursor))
              writeCursor(cFile, updatedState)

            BackfillStats(
              dryRun = config.dryRun,
              reverseChronological = config.reverseChronological,
              scannedMessages = rows.size,
              filteredEnvelopes = totalEnvelopes,
              windowsTotal = windows.size,
              windowsProcessed = processed,
              windowsSkippedExisting = skippedExisting,
              windowsFailed = failed,
              cursorTs = if config.dryRun then activeCursor.map(_.ts) else Some(nextCursor.ts),
              cursorId = if config.dryRun then activeCursor.map(_.id) else Some(nextCursor.id),
              errors = errBuf.result()
            )
          }
      }

  private def readRecallRows(
    recallDb: os.Path,
    cursor: Option[CursorPoint],
    reverse: Boolean,
    limit: Int,
    sessionFilter: Option[String]
  ): List[(Long, String, Long, String, String)] =
    val cfg = new SQLiteConfig()
    cfg.setReadOnly(true)
    val conn = DriverManager.getConnection("jdbc:sqlite:" + recallDb.toString, cfg.toProperties)
    try
      val conds = List.newBuilder[String]
      cursor.foreach { _ =>
        if reverse then conds += "(ts < ? OR (ts = ? AND id < ?))"
        else conds += "(ts > ? OR (ts = ? AND id > ?))"
      }
      sessionFilter.foreach(_ => conds += "session_id = ?")
      val whereClause =
        val c = conds.result()
        if c.isEmpty then "" else " WHERE " + c.mkString(" AND ")
      val orderClause = if reverse then " ORDER BY ts DESC, id DESC" else " ORDER BY ts ASC, id ASC"
      val sql = s"SELECT id, session_id, ts, role, text FROM messages$whereClause$orderClause LIMIT ?"
      val ps = conn.prepareStatement(sql)
      try
        var idx = 1
        cursor.foreach { cp =>
          ps.setLong(idx, cp.ts); idx += 1
          ps.setLong(idx, cp.ts); idx += 1
          ps.setLong(idx, cp.id); idx += 1
        }
        sessionFilter.foreach { sid =>
          ps.setString(idx, sid); idx += 1
        }
        ps.setInt(idx, limit)
        val rs = ps.executeQuery()
        val buf = List.newBuilder[(Long, String, Long, String, String)]
        try
          while rs.next() do
            buf += ((rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getString(5)))
        finally rs.close()
        buf.result()
      finally ps.close()
    finally conn.close()

  private def readCursor(file: os.Path): CursorState =
    if !os.isFile(file) then CursorState()
    else scala.util.Try(os.read(file)).toOption.flatMap(decode[CursorState](_).toOption).getOrElse(CursorState())

  private def writeCursor(file: os.Path, state: CursorState): Unit =
    val parent = file / os.up
    Files.createDirectories(parent.toNIO)
    val tmp = parent / s".${file.last}.tmp-${UUID.randomUUID()}.tmp"
    try
      Files.writeString(tmp.toNIO, state.asJson.noSpaces, StandardCharsets.UTF_8)
      Files.move(tmp.toNIO, file.toNIO, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(tmp.toNIO)

end MemoryBackfillRunner
