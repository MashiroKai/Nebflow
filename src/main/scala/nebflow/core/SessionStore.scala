package nebflow.core

import cats.effect.std.Semaphore
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.parser.decode
import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json, parser}
import nebflow.actor.{AgentCommand, RootAgentIdentity}
import nebflow.core.flow.TurnStateStore
import nebflow.core.{AtomicJson, SessionStorePort}
import nebflow.db.format.SessionEnvelope
import nebflow.db.{DbHandle, DbHost, Quarantine, ReadResult}
import nebflow.shared.{*, given}

import java.util.UUID

import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

// 严格DAG第④步裁定(2026-09-26):export shim 随迁即删,SessionMeta 统一改指 nebflow.shared

// ===== Per-session bridge binding config =====
// Generic: each platform stores its config as a Json object.
// e.g. bridges = { "telegram": { "chatId": -123 } }

case class Folder(
  id: String,
  name: String,
  parentId: Option[String] = None,
  agentName: String = "",
  projectRoot: Option[String] = None,
  createdAt: Long,
  updatedAt: Long
)

object Folder:

  given Encoder[Folder] = Encoder.instance { f =>
    val base = Json.obj(
      "id" -> f.id.asJson,
      "name" -> f.name.asJson,
      "createdAt" -> f.createdAt.asJson,
      "updatedAt" -> f.updatedAt.asJson
    )
    val withParent = f.parentId.fold(base)(p => base.deepMerge(Json.obj("parentId" -> p.asJson)))
    val withAgent =
      if f.agentName.nonEmpty then withParent.deepMerge(Json.obj("agentName" -> f.agentName.asJson)) else withParent
    f.projectRoot.fold(withAgent)(pr => withAgent.deepMerge(Json.obj("projectRoot" -> pr.asJson)))
  }

  given Decoder[Folder] = Decoder.instance { c =>
    for
      id <- c.downField("id").as[String]
      name <- c.downField("name").as[String]
      parentId <- c.downField("parentId").as[Option[String]]
      agentName <- c.downField("agentName").as[Option[String]]
      projectRoot <- c.downField("projectRoot").as[Option[String]]
      createdAt <- c.downField("createdAt").as[Long]
      updatedAt <- c.downField("updatedAt").as[Long]
    yield Folder(id, name, parentId, agentName.getOrElse(""), projectRoot, createdAt, updatedAt)
  }
end Folder

object SessionStore:

  final case class HistoryReadUnconfirmedException(sessionId: String, reason: String)
      extends RuntimeException(s"History read unconfirmed for $sessionId: $reason")

  /**
   * Max chars of a tool's `content` field to persist in `.ui.json` (the frontend
   * rendering history). Aligned with `Defaults.DefaultMaxResultSizeChars`. Tool
   * content with a card marker (`___*_HTML___` / `___*_JSON___`) is NEVER
   * truncated — the frontend needs the full JSON payload to render the card.
   *
   * The LLM-facing copy has its own independent truncation via `ToolResultGuard`,
   * which persists the full output to `~/.nebflow/tool-results/`; this only
   * affects the UI replay history.
   */
  private val MaxStoredToolContentChars: Int = nebflow.shared.Defaults.DefaultMaxResultSizeChars

  /**
   * `.ui.json` files larger than this on startup are shrunk in-place (background
   * migration). Picked well above `MaxStoredToolContentChars` so a single large
   * tool output triggers a shrink but normal sessions don't.
   */
  private val ShrinkThresholdBytes: Long = 512L * 1024L

  /**
   * Boot-protect kill-switch for the [[shrinkOversizedUiFiles]] migration
   * (2026-10-25 night, remote repair at the author's direction; Nebula).
   * On this install the fiber's full-file `loadUiMessages` parse over ~300
   * oversized `.ui.json` (sessions/ ≈ 6.5GB) raced boot and OOM'd EVERY
   * startup 7/7 (17-26s in, ~900MB/s burst). Default stays `true`; flip via
   * `-Dnebflow.session.shrink.enabled=false` until the migration is made
   * streaming/bounded. Same system-prop kill-switch precedent as
   * `Defaults.DelegateRevivalEnabled`.
   */
  private def ShrinkMigrationEnabled: Boolean =
    sys.props.getOrElse("nebflow.session.shrink.enabled", "true").toBoolean

  /**
   * Cap on the number of UiMessages retained per session in `.ui.json`. Once a
   * session exceeds this, the oldest messages are dropped on append (only the
   * newest `MaxStoredUiMessages` are kept). This bounds file size — and therefore
   * the cold-read decode cost on session switch — without affecting the LLM
   * (whose full history lives in `<id>.json`).
   *
   * 🔴 检索全覆盖批 2026-11-07（作者报障「搜索为什么不是搜全部的内容」）：这个
   * 上限是「搜不全」的**第二个**机制——检索面（FTS 索引与旧全扫 history API）
   * 的唯一数据源就是 `.ui.json`，被裁掉的最早那批消息从盘上回放面消失，于是
   * 搜索与跳转都查不到（实测本机 30 个主会话已顶到 800）。默认 800 → 1600，
   * 并且开 sys-prop 逃生门 `-Dnebflow.session.maxStoredUiMessages=N`
   * （禁改代码即可调档；下限 200 防止误配把回放面削到不可用）。
   * 说明：本批之前已经裁掉的老消息不可恢复；压缩前的 LLM 侧老段由
   * [[nebflow.core.search.chat.ChatSearchAdapter]] 从 `compaction/<ts>-before.json`
   * 补检索（压缩前归档段）。
   *
   * Picked so the median session (~90 messages) is never trimmed, while the
   * largest sessions (~1600 messages) shrink ~2x, cutting their ~100ms cold
   * decode roughly in half. Users who scroll past the retained window see the
   * existing "history end" indicator.
   */
  private val MaxStoredUiMessages: Int =
    sys.props
      .get("nebflow.session.maxStoredUiMessages")
      .flatMap(v => scala.util.Try(v.trim.toInt).toOption)
      .map(n => math.max(200, n))
      .getOrElse(1600)

end SessionStore

// Phase 5 解耦:混入 core 窄端口(实现原地不搬;四个成员签名与既有定义逐字一致,
// core 的 ScheduledTaskActor / ToolContext 面向端口编程)。
class SessionStore(
  sessionsDir: os.Path,
  tasksDir: os.Path,
  uiCacheMaxEntries: Int = Defaults.UiCacheMaxEntries,
  uiCacheMaxBytes: Long = Defaults.UiCacheMaxBytes,
  /**
   * db 接线第一阶（C8/D-11）：影子面注入缝（测试/隔离实例显式传句柄；缺省按
   *  生产默认根判别自开——临时根测试构造 ⇒ 永不开生产根）。
   */
  dbOverride: Option[DbHandle] = None
) extends SessionStorePort:

  /**
   * 与 ExecutionCommitStore 挂载根同型 canonical 化（macOS /var → /private/var），
   * 否则 resultRef 与期望路径的字符串对账跨形态落空。
   */
  def executionAuthorityRoot: java.nio.file.Path =
    val p = sessionsDir.toNIO.toAbsolutePath.normalize()
    if java.nio.file.Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) then p.toRealPath() else p

  @volatile private var executionAuthority: Option[ExecutionCommitPort] = None
  @volatile private var executionAuthorityRetired = false

  private[nebflow] def installExecutionAuthority(port: ExecutionCommitPort): Unit =
    executionAuthority = Some(port)
    executionAuthorityRetired = false

  private[nebflow] def releaseExecutionAuthority(port: ExecutionCommitPort): Unit =
    if executionAuthority.contains(port) then
      executionAuthority = None
      executionAuthorityRetired = true

  private[nebflow] def installedExecutionAuthority: Option[ExecutionCommitPort] = executionAuthority

  private def withLegacyWrite[A](sessionId: String)(effect: IO[A]): IO[A] =
    executionAuthority match
      case Some(port) => port.withUnprotectedSession(sessionId)(effect)
      case None if executionAuthorityRetired =>
        IO.raiseError(new IllegalStateException("execution-authority-unavailable"))
      case None =>
        IO.blocking {
          require(
            sessionId.nonEmpty && sessionId != "." && sessionId != ".." &&
              !sessionId.contains('/') && !sessionId.contains('\\'),
            "Invalid session id"
          )
          val root = sessionsDir.toNIO
          val session = root.resolve(sessionId)
          val marker = session.resolve("executions")
          def attributes(path: java.nio.file.Path) =
            try
              Some(
                java.nio.file.Files.readAttributes(
                  path,
                  classOf[java.nio.file.attribute.BasicFileAttributes],
                  java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
              )
            catch case _: java.nio.file.NoSuchFileException => None
          val rootAttrs = attributes(root)
          val sessionAttrs = attributes(session)
          if rootAttrs.exists(a => !a.isDirectory || a.isSymbolicLink) ||
            sessionAttrs.exists(a => !a.isDirectory || a.isSymbolicLink) || attributes(marker).nonEmpty
          then throw new IllegalStateException("protected-or-unknown-execution")
        } *> effect

  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.session")

  // ── db 接线第一阶（C4 九静默面收编 / D-5；C8 UI 面影子双读 / D-11）───────────
  //
  // 三态读（[[nebflow.db.ReadResult]]：Absent / Corrupt / Present）收编「坏==无」
  // 折叠形：Corrupt ⇒ ① Quarantine 就地隔离（.corrupt-<ts> 全字节保留）+ ② WARN
  // （不再静默）+ ③ 按三标签处置：
  //   - 取证面②（消息史/ui 史）：隔离后 UI 面先走 db 影子恢复读，无影子按缺席；
  //   - 派生面③（_index.json 整档族）：隔离后按空索引起步——孤儿恢复腿
  //     （recoverOrphans）从盘重建，索引本就是可重建派生件；
  //   - 旧隔离形 `.corrupted.<ts>`（loadSessionMessages）收编为同一 helper（R31
  //     三先例归一，本仓第 1 处）。
  /** 默认生产 sessions 根（GatewayMain:509 装配值——构造期求值，换根后不复用）。 */
  private val isProductionRoot: Boolean =
    sessionsDir == nebflow.shared.PathUtil.dataRoot / "sessions"

  /** db 句柄（C8 影子面用）：注入 > 默认根自开（best-effort）> None。 */
  private val dbHandle: Option[DbHandle] =
    dbOverride.orElse(
      if isProductionRoot then DbHost.openBestEffort(nebflow.shared.PathUtil.dataRoot.toNIO) else None
    )

  /** 坏档处置单点：隔离（.corrupt-<ts>）+ WARN；返回隔离副本路径（缺=未能动）。 */
  private def quarantineEvidence(f: os.Path, face: String, why: String): Option[os.Path] =
    try
      Quarantine
        .quarantine(f.toNIO, System.currentTimeMillis())
        .map { p =>
          logger.warnSync(
            s"db-wiring(D-5): $face corrupted ($why) — quarantined to ${p.getFileName}, bytes preserved (坏≠无，处置见各面标签)"
          )
          os.Path(p)
        }
    catch
      case e: Throwable =>
        logger.warnSync(
          s"db-wiring(D-5): $face corrupted ($why) AND quarantine FAILED (${e.getMessage}) — file left in place, treated as absent"
        )
        None

  /** 整档 JSON 三态读：坏 ⇒ 隔离+WARN ⇒ 调用方缺省值（派生面③起步形）。 */
  private def readJsonDocThreeState(f: os.Path, face: String, default: => Json = Json.obj()): Json =
    if !os.exists(f) then default
    else
      Try(parser.parse(os.read(f))) match
        case Success(Right(j)) => j
        case Success(Left(err)) =>
          quarantineEvidence(f, face, s"parse: ${err.getMessage}")
          default
        case Failure(e) =>
          quarantineEvidence(f, face, s"read: ${e.getMessage}")
          default

  /** JSONL 消息列表三态读：坏 ⇒ 隔离+WARN ⇒ Nil（取证面②起步形——字节已保全）。 */
  private def readMessagesDocThreeState[A](f: os.Path, face: String)(using Decoder[A]): List[A] =
    if !os.exists(f) then Nil
    else
      Try(os.read(f)) match
        case Success(raw) =>
          decode[List[A]](raw) match
            case Right(xs) => xs
            case Left(err) =>
              quarantineEvidence(f, face, s"decode: ${err.getMessage}")
              Nil
        case Failure(e) =>
          // 不可读（权限/IO）同样坏≠无：隔离动作可能也失败——helper 内已 WARN。
          quarantineEvidence(f, face, s"read: ${e.getMessage}")
          Nil

  /** 旧档 ui.json 的 db 影子恢复读（C8）：区分已恢复 / 影子坏或读失败 / 无影子。 */
  private def uiShadowStrict(sessionId: String): IO[Either[Throwable, Option[List[UiMessage]]]] =
    dbHandle match
      case Some(h) =>
        h.readSession(sessionId, SessionEnvelope.StreamUi)
          .map {
            case ReadResult.Present(sr) =>
              val frames = sr.records.flatMap(_.payload.as[UiMessage].toOption)
              val collapsed = frames.foldLeft(List.empty[UiMessage]) { (acc, m) =>
                if acc.lastOption.contains(m) then acc else acc :+ m
              }
              val windowed = trimUiMessages(collapsed)
              if frames.nonEmpty then
                logger.warnSync(
                  s"db-wiring(D-11): ui history for $sessionId recovered from db shadow " +
                    s"(${windowed.size} frame(s) retained of ${collapsed.size}, ${frames.size - collapsed.size} re-append artifact(s) folded)"
                )
              Right(Some(windowed))
            case ReadResult.Corrupt(kind, ev) =>
              logger.warnSync(
                s"db-wiring(D-5): db ui shadow itself corrupt ($kind @ ${ev.getFileName}) — proceeding without shadow"
              )
              Left(
                SessionStore
                  .HistoryReadUnconfirmedException(sessionId, s"corrupt ui.json and corrupt db shadow ($kind)")
              )
            case ReadResult.Absent() => Right(None)
          }
          .handleErrorWith(e =>
            logger.warn(s"db-wiring: ui shadow read failed for $sessionId: ${e.getMessage}").as(Left(e))
          )
      case None => IO.pure(Right(None))

  /** 旧档 ui.json 的 db 影子恢复读（C8）：影子面 Present ⇒ 按卷序拼接后取最新窗口（MaxStoredUiMessages）。 */
  private def uiShadow(sessionId: String): IO[List[UiMessage]] =
    uiShadowStrict(sessionId).map {
      case Right(Some(windowed)) => windowed
      case _ => Nil
    }

  /** UI 帧写穿（C8）：把裁剪前入队的增量帧追加进影子流（真正 append-only）；best-effort。 */
  private def shadowUiAppend(sessionId: String): IO[Unit] =
    dbHandle match
      case Some(h) =>
        pendingUiShadow
          .modify(m => (m - sessionId, m.getOrElse(sessionId, Nil)))
          .flatMap { fresh =>
            if fresh.isEmpty then IO.unit
            else
              fresh
                .traverse_(m => h.appendMessage(sessionId, SessionEnvelope.StreamUi, m.asJson))
                .void
                .handleErrorWith(e =>
                  logger.warn(s"db-wiring(C8): ui shadow append failed for $sessionId: ${e.getMessage}")
                )
          }
      case None => IO.unit

  /** 待写穿影子的增量帧队列（sessionId → 裁剪前新追加的 UiMessage 列表）。 */
  private val pendingUiShadow: Ref[IO, Map[String, List[UiMessage]]] = Ref.unsafe(Map.empty)

  // (activeId, metas sorted by updatedAt desc, folders)
  private val indexRef: Ref[IO, (String, List[SessionMeta], List[Folder])] =
    Ref.unsafe[IO, (String, List[SessionMeta], List[Folder])]("", Nil, Nil)

  // Only active session's messages in memory
  private val activeMessagesRef: Ref[IO, List[Message]] =
    Ref.unsafe[IO, List[Message]](Nil)

  // UI message cache: sessionId -> messages. Avoids re-reading .ui.json on every getHistory.
  // Invalidated on save/append/delete and populated on first load.
  //
  // BOUNDED (chain-uicache-lru, 2026-09-25): this used to be an unbounded Map
  // with zero runtime eviction — every session ever viewed stayed resident
  // (~10-15MB each) and long uptimes OOM'd. Now it is a bounded LRU cache with
  // a dual gate (`uiCacheMaxEntries` count / `uiCacheMaxBytes` estimated
  // bytes); eviction runs inside the SAME atomic modify as each insert — there
  // is no separate sweep pass competing with the migration/write paths.
  //
  // The dirty set lives in the SAME Ref as the entries so the eviction pin is
  // atomic: an insert stores the entry and marks it dirty in one modify, and
  // eviction candidates are filtered by that flag inside the same pure step —
  // a session whose cache diverged from disk (the flush writes FROM the cache)
  // can never slip through the gap between two separate ref updates and get
  // silently evicted before its debounced flush lands. The flag clears in the
  // same modify that captures the value for the disk write.
  private val uiCacheState: Ref[IO, UiCacheState] =
    Ref.unsafe[IO, UiCacheState](UiCacheState(0L, Map.empty, Set.empty, Map.empty))

  // Per-session singleflight for cold .ui.json reads so concurrent getHistory
  // requests for the same uncached session share one disk read + JSON decode.
  private val inFlightUiLoads: Ref[IO, Map[String, cats.effect.Deferred[IO, Either[Throwable, List[UiMessage]]]]] =
    Ref.unsafe[IO, Map[String, cats.effect.Deferred[IO, Either[Throwable, List[UiMessage]]]]](Map.empty)

  /**
   * One cached session's UI messages.
   *
   * @param bytes bounded in-memory residency estimate (see
   *   `estimateUiCacheBytes` — deterministic, no serialization at put time)
   * @param tick logical-clock reading; higher = more recently used
   */
  private case class UiCacheEntry(msgs: List[UiMessage], vec: Vector[UiMessage], bytes: Long, tick: Long)

  /** Observability payload of one cache put — feeds the eviction log line. */
  private case class UiCacheEviction(
    evictedIds: List[String],
    entryGate: Boolean,
    byteGate: Boolean,
    remainingEntries: Int,
    remainingBytes: Long
  ):

    def gateLabel: String = (entryGate, byteGate) match
      case (true, true) => "entries+bytes"
      case (true, false) => "entries"
      case (false, true) => "bytes"
      case (false, false) => "none"

  private case class UiCacheState(
    tick: Long, // logical clock, bumped on every touch/put
    entries: Map[String, UiCacheEntry],
    dirty: Set[String], // sessions whose cache diverged from disk (pinned against eviction)
    revisions: Map[String, Long] = Map.empty, // monotonic per-session revision for downstream WS page cache
    trimVersions: Map[String, Long] = Map.empty, // bumped on head-trim / recall / replacement
    unconfirmedCorruptUi: Set[String] = Set.empty // sessions whose .ui.json was quarantined without shadow recovery
  ):
    def size: Int = entries.size
    def totalBytes: Long = entries.values.foldLeft(0L)(_ + _.bytes)
    def get(id: String): Option[List[UiMessage]] = entries.get(id).map(_.msgs)
    def getVec(id: String): Option[Vector[UiMessage]] = entries.get(id).map(_.vec)
    def revisionOf(id: String): Long = revisions.getOrElse(id, 0L)
    def trimVersionOf(id: String): Long = trimVersions.getOrElse(id, 0L)

    def bumpTrimVersion(id: String): UiCacheState =
      copy(trimVersions = trimVersions.updated(id, trimVersions.getOrElse(id, 0L) + 1L))
    def markUnconfirmedCorrupt(id: String): UiCacheState = copy(unconfirmedCorruptUi = unconfirmedCorruptUi + id)
    def clearUnconfirmedCorrupt(id: String): UiCacheState = copy(unconfirmedCorruptUi = unconfirmedCorruptUi - id)
    def isUnconfirmedCorrupt(id: String): Boolean = unconfirmedCorruptUi.contains(id)

    private def bumpRev(revs: Map[String, Long], id: String): Map[String, Long] =
      revs.updated(id, revs.getOrElse(id, 0L) + 1L)

    /** Read-hit touch: bump the id's tick (LRU reorder). Missing id = no-op. */
    def touch(id: String): UiCacheState =
      entries.get(id).fold(this)(e => copy(tick = tick + 1, entries = entries.updated(id, e.copy(tick = tick + 1))))

    def markDirty(id: String): UiCacheState = copy(dirty = dirty + id)
    def clearDirty(id: String): UiCacheState = copy(dirty = dirty - id)

    def ensureRevision(id: String): UiCacheState =
      if revisions.getOrElse(id, 0L) > 0L then this
      else copy(revisions = revisions.updated(id, 1L))

    /**
     * Remove the entry only. Boot-migration parity: the dirty flag survives,
     * exactly as the old two-ref form left `dirtyUiSessions` untouched. A
     * missing id is a no-op, and the LRU order simply heals around the gap.
     */
    def removeEntry(id: String): UiCacheState =
      copy(entries = entries - id, revisions = bumpRev(revisions, id))

    /**
     * Remove entry AND dirty flag (deleteUiMessages — now one atomic step
     * instead of two separate ref updates). Missing id = no-op.
     */
    def removeAll(id: String): UiCacheState =
      copy(entries = entries - id, dirty = dirty - id, revisions = bumpRev(revisions, id))

    /**
     * Insert + evict to within both gates, in ONE pure step (the caller runs
     * it inside a single Ref.modify, so eviction is atomic with the insert).
     *
     * Pinned, never evictable here: the just-put id and every dirty session
     * (its cache is the flush's write source — evicting it would silently
     * drop the pending append). Candidates = clean, non-just-put entries,
     * oldest tick first; eviction stops when both gates are satisfied or no
     * candidate remains, so a single entry larger than the whole byte budget
     * (possible: card tool content is never truncated) stays resident — total
     * is then bounded by `maxBytes + one entry`.
     */
    def put(
      id: String,
      msgs: List[UiMessage],
      isDirty: Boolean,
      maxEntries: Int,
      maxBytes: Long
    ): (UiCacheState, UiCacheEviction) =
      val nextTick = tick + 1
      val entry = UiCacheEntry(msgs, msgs.toVector, estimateUiCacheBytes(msgs), nextTick)
      val afterPut = copy(
        tick = nextTick,
        entries = entries.updated(id, entry),
        dirty = if isDirty then dirty + id else dirty,
        revisions = bumpRev(revisions, id)
      )
      val entryGate = afterPut.size > maxEntries
      val byteGate = afterPut.totalBytes > maxBytes
      if !entryGate && !byteGate then (afterPut, UiCacheEviction(Nil, false, false, afterPut.size, afterPut.totalBytes))
      else
        val candidates = afterPut.entries.iterator
          .collect { case (eid, e) if eid != id && !afterPut.dirty(eid) => eid -> e }
          .toList
          .sortBy(_._2.tick)
        var st = afterPut
        var bytes = afterPut.totalBytes
        var count = afterPut.size
        val evicted = List.newBuilder[String]
        val it = candidates.iterator
        while (count > maxEntries || bytes > maxBytes) && it.hasNext do
          val (eid, e) = it.next()
          evicted += eid
          st = st.copy(entries = st.entries - eid, revisions = bumpRev(st.revisions, eid))
          count -= 1
          bytes -= e.bytes
        val res = st
        (res, UiCacheEviction(evicted.result(), entryGate, byteGate, res.size, res.totalBytes))
      end if
    end put
  end UiCacheState

  /**
   * Bounded estimate of one cached entry's in-memory residency, charged
   * against `uiCacheMaxBytes`. Deliberately NOT the serialized JSON length:
   * the gate protects JVM heap, and this estimate is an UPPER bound on the
   * char data actually resident (UTF-16 = 2 bytes per char, surrogate pairs
   * included) while staying cheap — no string materialization at put time,
   * which runs on every streaming append. Systematic slack is bounded and
   * small: fixed 96B per message + 64B header ≈ 5MB at full occupancy
   * (32 entries × 800 messages, the per-entry `MaxStoredUiMessages` cap),
   * ~2% of the 256MB budget. Json-typed fields (attachments / items) are
   * charged a flat 512B per element — cheap and comfortably above the median
   * card payload.
   */
  private def estimateUiCacheBytes(msgs: List[UiMessage]): Long =
    64L + msgs.foldLeft(0L) { (acc, m) =>
      acc + 96L + (m match
        case u: UiMessage.User => 2L * u.text.length + 512L * u.attachments.size
        case a: UiMessage.Ai => 2L * (a.text.length + a.thinking.fold(0)(_.length))
        case t: UiMessage.Tool => 2L * (t.label.length + t.summary.length + t.content.length + t.input.length)
        case g: UiMessage.Agent => 2L * (g.agentId.length + g.text.length)
        case k: UiMessage.AskUser => 512L * k.items.size
        case q: UiMessage.Ask => 2L * (q.question.length + q.answer.length)
        case p: UiMessage.AskPermission => 2L * (p.toolName.length + p.summary.length + p.input.length)
        case s: UiMessage.System => 2L * s.content.length
        case c: UiMessage.McpCard => 2L * (c.card.noSpaces.length + c.resultSummary.fold(0)(_.length)))
    }
  private val flushDelayMs: Long = 500L

  // Debounced LLM message write tracking. Same pattern as the UI flush's dirty
  // set, but for saveMessagesForSession — coalesces rapid tool-complete persists into a
  // single disk write per session per 2-second window.
  private val dirtyMsgSessions: Ref[IO, Set[String]] =
    Ref.unsafe[IO, Set[String]](Set.empty)

  private val pendingMsgs: Ref[IO, Map[String, List[Message]]] =
    Ref.unsafe[IO, Map[String, List[Message]]](Map.empty)
  private val msgFlushDelayMs: Long = 2000L
  private val messageWriteGateRef: Ref[IO, Option[Semaphore[IO]]] = Ref.unsafe(None)

  private def messageWriteGate: IO[Semaphore[IO]] =
    messageWriteGateRef.get.flatMap {
      case Some(gate) => IO.pure(gate)
      case None =>
        Semaphore[IO](1).flatMap(fresh =>
          messageWriteGateRef.modify {
            case Some(existing) => (Some(existing), existing)
            case None => (Some(fresh), fresh)
          }
        )
    }

  // Test-only scheduling seam, invoked while the message-write gate is held.
  private[core] var beforeDirtyMessageWrite: String => IO[Unit] = _ => IO.unit

  private val msgFlushFiber: Ref[IO, Option[cats.effect.kernel.Fiber[IO, Throwable, Unit]]] =
    Ref.unsafe[IO, Option[cats.effect.kernel.Fiber[IO, Throwable, Unit]]](None)

  /** Optional hook — called with sessionId after any session data change. */
  private var sessionChangedHook: Option[String => IO[Unit]] = None

  /**
   * Optional hook — called with sessionId when a session is deleted
   * (datalayer-spec 批 2026-10-30：索引层删片锚点——§4.3 三处写路径之一；
   * 与 sessionChangedHook 同为既有单缝机制，不新增写面)。
   */
  private var sessionDeletedHook: Option[String => IO[Unit]] = None

  /** Register a callback invoked after session data changes (messages saved, session created/deleted). */
  def setSessionChangedHook(hook: String => IO[Unit]): Unit =
    sessionChangedHook = Some(hook)

  /** Register a callback invoked when a session is deleted (index-layer prune anchor). */
  def setSessionDeletedHook(hook: String => IO[Unit]): Unit =
    sessionDeletedHook = Some(hook)

  private def notifySessionChanged(sessionId: String): IO[Unit] =
    sessionChangedHook match
      case Some(hook) => hook(sessionId).handleErrorWith(_ => IO.unit)
      case None => IO.unit

  private def notifySessionDeleted(sessionId: String): IO[Unit] =
    sessionDeletedHook match
      case Some(hook) => hook(sessionId).handleErrorWith(_ => IO.unit)
      case None => IO.unit

  private val indexFile = sessionsDir / "_index.json"
  private val indexTempFile = sessionsDir / "_index.json.tmp"

  def load: IO[Unit] =
    IO.blocking {
      if !os.exists(sessionsDir) then os.makeDir.all(sessionsDir)
    } *> (
      if os.exists(indexFile) then loadFromIndex
      else migrateFromLegacy
    ) <* (
      // Fire-and-forget: don't block startup on the migration. The fiber runs
      // once, shrinks bloated .ui.json files in-place, then exits. Subsequent
      // startups no-op once files are under the threshold. Errors are logged
      // inside the fiber so they never surface to the load caller.
      //
      // Gated by ShrinkMigrationEnabled (boot-protect kill-switch, 2026-10-25):
      // see the companion doc. Re-enable during the day after the migration is
      // streaming/bounded — run it one file at a time with heap headroom.
      IO.whenA(SessionStore.ShrinkMigrationEnabled) {
        shrinkOversizedUiFiles
          .handleErrorWith(e => logger.warn(s"UI file shrink failed: ${e.getMessage}"))
          .start
          .void
      }
    )

  /**
   * One-time startup migration: walk every `.ui.json` larger than
   * `ShrinkThresholdBytes` and rewrite it with oversized tool content capped
   * by `sanitizeForStorage` AND trimmed to `MaxStoredUiMessages`. Card content
   * is preserved. Safe to run anytime — it's idempotent (a sanitized+trimmed
   * file stays small).
   *
   * Runs in the background after load. Logs a single summary line at INFO
   * (total files shrunk + bytes saved); per-file detail only at DEBUG.
   */
  private def shrinkOversizedUiFiles: IO[Unit] =
    IO.blocking {
      os.list(sessionsDir).filter(p => p.last.endsWith(".ui.json")).toList
    }.flatMap { files =>
      files
        .flatTraverse { f =>
          IO.blocking(os.size(f)).flatMap { size =>
            if size > SessionStore.ShrinkThresholdBytes then
              val id = f.last.stripSuffix(".ui.json")
              loadUiMessages(id)
                .flatMap(msgs =>
                  val reduced = trimUiMessages(sanitizeForStorage(msgs))
                  saveUiMessages(id, reduced) *>
                    // Boot-migration hygiene: sessions touched only by this pass are
                    // (by definition) not being viewed — evict so the migration leaves
                    // no long-lived copies behind (cache repopulates on real access).
                    // Missing id = no-op; LRU order heals around the gap.
                    uiCacheState.modify(st => (st.removeEntry(id), ())) *>
                    IO.blocking(os.size(f)).map(newSize => List((f.last, size, newSize, msgs.length, reduced.length)))
                )
                .handleErrorWith(e => logger.warn(s"Failed to shrink ${f.last}: ${e.getMessage}").as(Nil))
            else IO.pure(Nil)
          }
        }
        .flatMap { results =>
          val saved = results.filter { case (_, oldSz, newSz, _, _) => newSz < oldSz }
          val bytesSaved = results.foldLeft(0L)((acc, r) => acc + math.max(0, r._2 - r._3))
          if saved.nonEmpty then
            logger.info(
              s"Shrunk ${saved.size} oversized UI file(s), saved ${bytesSaved / 1024}KB total"
            )
          else IO.unit
        }
    }

  private def loadFromIndex: IO[Unit] =
    IO.blocking {
      // db 接线收编（D-5 三连面，实测行号 395/397/398）：旧形 `decode[Json](raw)
      // .getOrElse(Json.obj())` + 字段级 getOrElse(Nil) 把「坏档」折叠成「空索引」
      // ——整档族坏==无 ⇒ 列表静默缩水。三态化后：坏档整档隔离（派生面③——索引
      // 可由孤儿恢复腿从盘重建），字段级缺省只在 Present 档内生效（部分字段缺失
      // 属形状容错，非坏==无折叠）。
      val json: Json =
        if !os.exists(indexFile) then Json.obj()
        else
          parser.parse(os.read(indexFile)) match
            case Right(j) => j
            case Left(err) =>
              quarantineEvidence(indexFile, "sessions/_index.json", s"parse: ${err.getMessage}")
              Json.obj()
      val activeId = json.hcursor.downField("activeId").as[String].getOrElse("")
      val sessions = json.hcursor.downField("sessions").as[List[SessionMeta]].getOrElse(Nil)
      val folders = json.hcursor.downField("folders").as[List[Folder]].getOrElse(Nil)
      (activeId, sessions, folders)
    }.flatMap { case (activeId, sessions, folders) =>
      // Recover folders from disk if index lost them
      val recoveredFolders = recoverFoldersFromDisk(folders)
      recoverOrphans(sessions).flatMap { recovered =>
        val allSessions = sessions ++ recovered
        if recovered.nonEmpty then
          logger.info(
            s"Recovered ${recovered.size} orphan session(s): ${recovered.map(s => s"${s.name}(${s.id.take(8)})").mkString(", ")}"
          )
        if activeId.nonEmpty && allSessions.exists(_.id == activeId) then
          loadSessionMessages(activeId).flatMap { msgs =>
            indexRef.set((activeId, allSessions, recoveredFolders)) *> activeMessagesRef.set(msgs)
          }
        else if allSessions.nonEmpty then
          allSessions.maxByOption(_.updatedAt) match
            case Some(first) =>
              loadSessionMessages(first.id).flatMap { msgs =>
                indexRef.set((first.id, allSessions, recoveredFolders)) *> activeMessagesRef.set(msgs)
              }
            case None => createDefaultSession
        else createDefaultSession
      }
    }

  /**
   * If index has 0 folders but ~/.nebflow/folders/ has memory/rules files,
   * reconstruct folder entries from disk. Prevents permanent folder loss
   * when the index is accidentally cleared.
   */
  private def recoverFoldersFromDisk(indexedFolders: List[Folder]): List[Folder] =
    if indexedFolders.nonEmpty then indexedFolders
    else
      val foldersDir = os.Path(sessionsDir.wrapped.getParent.toString) / "folders"
      if !os.exists(foldersDir) then indexedFolders
      else
        val diskIds = os
          .list(foldersDir)
          .filter(p => p.last.endsWith(".memory.md") || p.last.endsWith(".rules.md"))
          .map(_.last.split("\\.").head)
          .distinct
          .toList
        if diskIds.isEmpty then indexedFolders
        else
          val now = System.currentTimeMillis()
          val recovered = diskIds.map { id =>
            val name = recoverFolderName(foldersDir, id)
            Folder(id, name, createdAt = now, updatedAt = now)
          }
          logger.info(s"Recovered ${recovered.size} folder(s) from disk (index had 0)")
          recovered

      end if

  /**
   * Extract a human-readable folder name from the memory file.
   *  Priority: "文件夹名称：xxx" → first `## Heading` → "Folder XXXXXXXX".
   */
  private def recoverFolderName(foldersDir: os.Path, id: String): String =
    val memFile = foldersDir / s"$id.memory.md"
    if !os.exists(memFile) then s"Folder ${id.take(8)}"
    else
      val content = os.read(memFile)
      // 1. Explicit folder name marker
      content.linesIterator
        .find(_.contains("文件夹名称"))
        .flatMap(_.split("：").lastOption.map(_.trim).filter(_.nonEmpty))
        .orElse {
          // 2. First ## heading (skip the "# Memory" title)
          content.linesIterator
            .map(_.trim)
            .filter(l => l.startsWith("## ") && l != "## Memory")
            .map(_.stripPrefix("## ").trim)
            .find(_.nonEmpty)
        }
        .getOrElse(s"Folder ${id.take(8)}")
    end if

  end recoverFolderName

  /**
   * Scan disk for session files not in the index and recover them.
   *
   * ⚠ T-2/R1 = C（2026-09-12 作者裁定）：恢复出的会话档位**显式**取全局权威源
   * （`GlobalSafety.defaultMode`），不再落到 `SessionMeta` 的构造缺省（字面量
   * "auto-all"）。回归钉 = `SessionStoreRecoverAuthoritySpec`（把全局设为
   * confirm-edits ⇒ 恢复出的 meta 必须是 confirm-edits，硬编码缺省会变红）。
   */
  private def recoverOrphans(indexed: List[SessionMeta]): IO[List[SessionMeta]] =
    nebflow.core.GlobalSafety.defaultMode.flatMap { authorityMode =>
      recoverOrphansWith(indexed, authorityMode)
    }

  private def recoverOrphansWith(
    indexed: List[SessionMeta],
    authorityMode: nebflow.core.SafetyMode
  ): IO[List[SessionMeta]] =
    IO.blocking {
      val indexedIds = indexed.map(_.id).toSet
      os.list(sessionsDir)
        .filter(p => p.last.endsWith(".json") && !p.last.startsWith("_") && !p.last.endsWith(".ui.json"))
        .filter(p => !indexedIds.contains(p.last.stripSuffix(".json")))
        .toList
    }.flatMap { files =>
      files
        .flatTraverse { f =>
          val id = f.last.stripSuffix(".json")
          // Skip non-UUID names (legacy files like "web.json", "last.json", etc.)
          if id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}") then
            IO.blocking {
              val mtime = os.mtime(f)
              // Try to extract name from first user message
              // db 接线收编（D-5 实测 :513 形）：坏档不再静默取 Nil——三态读
              // （取证面②：隔离后按缺席 ⇒ "Recovered Session" 命名，字节已保全）。
              val name = readMessagesDocThreeState[Message](f, s"orphan-recovery ${f.last}")
                .find(_.role == MessageRole.User)
                .map(_.textContent.take(50))
                .getOrElse("Recovered Session")
              // Restore folderId from sidecar (if it exists)
              val folderId = readMetaSidecar(id)
              // T-2/R1 = C（2026-09-12 作者裁定 + 设计 §10 #13 / A-10）：恢复路径
              // **不得静默 fail-open** —— 此前这里靠 `SessionMeta` 的构造缺省
              // （字面量 "auto-all"）落盘，"恢复出的会话 = 顶档"由此而生（读盘口径
              // 与全局值无关）。现在**显式取全局权威源**（`GlobalSafety.defaultMode`，
              // 由外层线程下来）写入 meta：盘上值即权威源当时的值，不再是硬编码缺省。
              //
              // 注意：meta 本轮已降级为非权威字段（有效档位 = 覆盖 ?? 全局），因此
              // 本改动**不改变**任何会话的有效档位；它消除的是"恢复路径写顶档"这一
              // **可观测的 fail-open 痕迹**与"硬编码缺省冒充权威"的耦合。
              List(
                SessionMeta(
                  id,
                  name,
                  mtime,
                  mtime,
                  hasUnread = false,
                  folderId = folderId,
                  safetyMode = nebflow.core.SafetyMode.toString(authorityMode)
                )
              )
            }
          else IO.pure(Nil)
          end if
        }
        .map { candidates =>
          val indexedIds = indexed.map(_.id).toSet
          candidates.filterNot(m => indexedIds.contains(m.id))
        }
    }

  private def migrateFromLegacy: IO[Unit] =
    val legacyPath = sessionsDir / "web.json"
    IO.blocking {
      if os.exists(legacyPath) then Some(os.read(legacyPath))
      else None
    }.flatMap {
      case Some(raw) =>
        // db 接线收编（D-5 实测 :556 形）：坏==无 ⇒ legacy 整档坏则迁移出空会话
        // （旧历史实质销毁）。三态读：坏档隔离+WARN，旁档可查后再迁。
        val msgs = readMessagesDocThreeState[Message](legacyPath, "legacy web.json")
        val id = UUID.randomUUID().toString
        val now = System.currentTimeMillis()
        val meta = SessionMeta(id, "Default Session", now, now, hasUnread = false)
        AtomicJson.write(sessionFile(id), msgs.asJson.spaces2) *>
          indexRef.set((id, List(meta), Nil)) *> activeMessagesRef.set(msgs) *> saveIndex
      case None =>
        createDefaultSession
    }

  end migrateFromLegacy

  private def createDefaultSession: IO[Unit] =
    // The single-session architecture reserves the default/active session for the
    // primary agent Nebula. Tagging it here ensures the Main window always shows a
    // Nebula-owned session on first run (and as a fallback during recovery).
    val id = UUID.randomUUID().toString
    val now = System.currentTimeMillis()
    val meta =
      SessionMeta(id, RootAgentIdentity.Name, now, now, hasUnread = false, agentName = Some(RootAgentIdentity.Name))
    indexRef.set((id, List(meta), Nil)) *> activeMessagesRef.set(Nil) *>
      AtomicJson.write(sessionFile(id), "[]") *> saveIndex

  private def sessionFile(id: String): os.Path = sessionsDir / s"$id.json"

  /**
   * Sidecar file that stores folderId independently from _index.json,
   *  so orphan recovery can restore the session→folder mapping.
   */
  private def metaSidecarFile(id: String): os.Path = sessionsDir / s"$id.meta.json"

  /** Sidecar 保留 folderId，同时承载可选的运行 pin；空对象时移除文件。 */
  private def writeMetaSidecar(id: String, folderId: Option[String], pin: Option[SlotModelPin] = None): IO[Unit] =
    IO.blocking {
      val f = metaSidecarFile(id)
      val old = readMetaSidecarJson(id)
      val fields = old.asObject.toList.flatMap(_.toList).filterNot { case (key, _) =>
        key == "folderId" || key == "slotModelPin"
      } ++
        folderId.map(v => "folderId" -> v.asJson).toList ++ pin.map(v => "slotModelPin" -> v.asJson).toList
      if fields.nonEmpty then AtomicJson.writeSync(f, Json.obj(fields*).noSpaces)
      else if os.exists(f) then os.remove(f)
    }

  /** Read folderId from sidecar file (if it exists). Used by orphan recovery. */
  private def readMetaSidecar(id: String): Option[String] =
    readMetaSidecarJson(id).hcursor.downField("folderId").as[String].toOption

  private def readMetaSidecarJson(id: String): Json =
    readJsonDocThreeState(metaSidecarFile(id), s"meta-sidecar $id")

  def readSlotModelPin(id: String): IO[Option[SlotModelPin]] = IO.blocking {
    readMetaSidecarJson(id).hcursor.downField("slotModelPin").as[SlotModelPin].toOption
  }

  def writeSlotModelPin(id: String, pin: Option[SlotModelPin]): IO[Unit] =
    IO.blocking(readMetaSidecarJson(id).hcursor.downField("folderId").as[String].toOption).flatMap { folder =>
      writeMetaSidecar(id, folder, pin.map(_.copy(running = true)))
    }

  def endSlotModelRun(id: String, runId: String): IO[Unit] =
    readSlotModelPin(id).flatMap {
      case Some(pin) if pin.runId == runId =>
        IO.blocking(readMetaSidecarJson(id).hcursor.downField("folderId").as[String].toOption)
          .flatMap(folder => writeMetaSidecar(id, folder, Some(pin.copy(running = false))))
      case _ => IO.unit
    }

  private def loadSessionMessages(id: String): IO[List[Message]] =
    // Check pending (debounced, most recent) writes first — mirrors the UI
    // message cache pattern. Falls back to disk read if nothing is pending.
    pendingMsgs.get.flatMap { pending =>
      pending.get(id) match
        case Some(msgs) => IO.pure(msgs)
        case None =>
          IO.blocking {
            val f = sessionFile(id)
            if !os.exists(f) then Nil
            else
              decode[List[Message]](os.read(f)) match
                case Right(msgs) => msgs
                case Left(err) =>
                  // Corruption detected (e.g. power loss mid-write). Back up the
                  // corrupt file rather than silently returning Nil, so history is
                  // recoverable and the problem is visible.
                  // db 接线收编（R31 三先例归一，本仓第 1 处）：旧形 `.corrupted.<ts>`
                  // 手搬 + `os.move.over`（可覆盖既有隔离档 = 二次销毁风险）改为共用
                  // [[Quarantine]] helper（`.corrupt-<ts>`、绝不覆盖绝不删除）。
                  // 取证面②：隔离后按缺席续跑（原字节全保全于旁档）。
                  quarantineEvidence(f, s"session-messages $id", s"decode: ${err.getMessage}")
                  Nil
          }
    }

  /**
   * Load messages for a specific session directly from disk (bypasses activeMessagesRef).
   * Used to load history when creating a root agent for a non-active session.
   */
  def loadMessagesForSession(id: String): IO[List[Message]] = loadSessionMessages(id)

  /** Check if a session has any saved messages on disk (without reading them). */
  def hasMessages(id: String): IO[Boolean] =
    IO.blocking {
      val f = sessionFile(id)
      os.exists(f) && os.read(f).trim != "[]"
    }

  private def saveSessionMessages(id: String, msgs: List[Message]): IO[Unit] =
    messageWriteGate.flatMap(_.permit.use(_ => withLegacyWrite(id)(saveSessionMessagesLocked(id, msgs))))

  private def saveSessionMessagesLocked(id: String, msgs: List[Message]): IO[Unit] =
    // Invalidate pending debounce entry so loadSessionMessages reads the fresh disk state.
    IO.delay(msgs.asJson.noSpaces).flatMap(jsonStr => AtomicJson.write(sessionFile(id), jsonStr)) *>
      dirtyMsgSessions.update(_ - id) *> pendingMsgs.update(_ - id)

  /**
   * (feishu-guard 批, #4023) 「桥接绑定被谁写掉了」的**观测点**：每次 `saveIndex`
   * 落盘前，把「会话 → 已绑定平台键集合」与上一次落盘的快照对比，少了哪个平台就
   * WARN 一次（只报会话 id 前 8 位与平台键名，不带任何凭据/chat id 值）。
   *
   * 为什么需要它：2026-12-04 18:04–18:06，`d7c3cb54` 的 `bridges.feishu` 从
   * `_index.json` 消失、而日志里没有任何一条写绑定的记录 —— 索引是整档写的，
   * 事后无法分辨是哪一次写把它丢了（孤儿恢复腿已排除：无 `Recovered N orphan
   * session(s)` 行）。落一条 WARN 就把「下一次再发生」变成可定位的事件：时间点、
   * 会话、丢掉的平台都在一行里。会话被删除不算丢失（该 id 已不在本次快照中）。
   */
  private val lastSavedBridgeKeys =
    new java.util.concurrent.atomic.AtomicReference[Map[String, Set[String]]](Map.empty)

  private def droppedBridgeWarnings(sessions: List[SessionMeta]): Option[String] =
    val current = sessions.map(s => s.id -> s.bridges.keySet.toSet).toMap
    val previous = lastSavedBridgeKeys.getAndSet(current)
    val dropped = previous.toList.flatMap { case (sid, keys) =>
      current.get(sid) match
        case Some(still) =>
          val gone = keys -- still
          if gone.nonEmpty then Some(s"${sid.take(8)}:${gone.toList.sorted.mkString(",")}") else None
        case None => None // session deleted / not in this snapshot — not a loss
    }
    if dropped.isEmpty then None
    else Some(dropped.sorted.mkString(" "))

  private def saveIndex: IO[Unit] =
    indexRef.get.flatMap { case (activeId, sessions, folders) =>
      val dropped = droppedBridgeWarnings(sessions)
      val warnDropped =
        dropped.fold(IO.unit)(d =>
          logger.warn(
            s"session index: bridge binding(s) dropped — $d (a write lost a binding; this line exists so the next occurrence is locatable)"
          )
        )
      warnDropped *> IO
        .blocking {
          val json = Json.obj(
            "activeId" -> activeId.asJson,
            "sessions" -> sessions.asJson,
            "folders" -> folders.asJson
          )
          // Atomic rename(2) via AtomicJson — the unique temp file per call also
          // avoids the old shared-temp race when multiple flow agents call
          // createSession → saveIndex simultaneously.
          AtomicJson.writeSync(indexFile, json.spaces2)
        }
        .handleErrorWith(e =>
          // If even the atomic write fails (extremely unlikely), log and
          // continue — the in-memory Ref is the source of truth.
          logger.warn(s"saveIndex failed (non-fatal): ${e.getMessage}")
        )
    }

  def getActiveMessages: IO[List[Message]] = activeMessagesRef.get

  def setActiveMessages(msgs: List[Message]): IO[Unit] =
    indexRef.get.flatMap { case (activeId, sessions, folders) =>
      val now = System.currentTimeMillis()
      val updated = sessions.map(s => if s.id == activeId then s.copy(updatedAt = now) else s)
      messageWriteGate.flatMap(_.permit.use { _ =>
        withLegacyWrite(activeId)(
          saveSessionMessagesLocked(activeId, msgs) *>
            activeMessagesRef.set(msgs) *> indexRef.set((activeId, updated, folders))
        )
      }) *> notifySessionChanged(activeId)
    // Don't save index on every message to reduce disk writes — save periodically or on switch
    }

  /**
   * Save messages to a specific session (not necessarily the active one).
   *  Updates the active ref only if the target is still the active session.
   *
   * Disk write is debounced (2s window): rapid calls within the window coalesce
   * into a single write. The in-memory index and activeMessagesRef are updated
   * immediately so reads stay coherent. Call `flushPendingMessages` at durability
   * points (session switch, shutdown) to force any buffered writes.
   */
  def saveMessagesForSession(targetId: String, msgs: List[Message]): IO[Unit] =
    val now = System.currentTimeMillis()
    messageWriteGate.flatMap(_.permit.use { _ =>
      withLegacyWrite(targetId)(
        indexRef
          .modify { case (activeId, sessions, folders) =>
            val updated = sessions.map(s => if s.id == targetId then s.copy(updatedAt = now) else s)
            ((activeId, updated, folders), activeId)
          }
          .flatMap { activeId =>
            val updateRef = if targetId == activeId then activeMessagesRef.set(msgs) else IO.unit
            updateRef *>
              pendingMsgs.update(_.updated(targetId, msgs)) *>
              dirtyMsgSessions.update(_ + targetId)
          }
      )
    }) *> notifySessionChanged(targetId) *> scheduleMsgFlush
  end saveMessagesForSession

  /**
   * 乒乓换入专用持久化（主会话无感上下文压缩一期，2026-10-09 spec §D3 ②）。
   *
   * 与 [[saveMessagesForSession]] 的三点差异：
   *   1. **durable 直写**：`AtomicJson.writeSyncDurable`（tmp fsync + ATOMIC_MOVE，
   *      AtomicJson.scala durable 变体）——主会话上下文属「丢失即重压」的高价值
   *      状态，不走 2s debounce；
   *   2. **撤销本会话在队的 debounce 项**：换入写若与在队旧列表并存，迟到的
   *      flush 会用换入前的列表覆盖换入结果——换入写取代在队写（读者经
   *      activeMessagesRef / 磁盘两路都只见换入后的列表，绝无半态）；
   *   3. 写点仍走本 store 单点（sessionFile / indexRef / activeMessagesRef /
   *      notifySessionChanged 同一套），乒乓不引入第二写者（spec §R8）。
   *
   * 唯一调用方 = AgentPingpong.executeSwap 的三步原子序第 ② 步；其余全部会话
   * 零调用（行为零漂移）。崩溃语义见 spec §D3 崩溃窗口分析：读者见旧或见新。
   */
  def durableSwapMessages(targetId: String, msgs: List[Message]): IO[Unit] =
    messageWriteGate.flatMap(_.permit.use(_ => withLegacyWrite(targetId)(durableSwapMessagesLocked(targetId, msgs)))) *>
      notifySessionChanged(targetId)

  private def durableSwapMessagesLocked(targetId: String, msgs: List[Message]): IO[Unit] =
    val now = System.currentTimeMillis()
    indexRef.get.flatMap { case (activeId, sessions, folders) =>
      val updated = sessions.map(s => if s.id == targetId then s.copy(updatedAt = now) else s)
      val updateRef = if targetId == activeId then activeMessagesRef.set(msgs) else IO.unit
      IO.delay(msgs.asJson.noSpaces).flatMap { jsonStr =>
        // Do not discard the last queued snapshot until the durable replacement
        // succeeds; a failed write must not erase the recovery source in memory.
        IO.blocking {
          AtomicJson.writeSyncDurable(sessionFile(targetId), jsonStr)
          AtomicJson.forceParentDir(sessionFile(targetId))
        } *>
          updateRef *>
          dirtyMsgSessions.update(_ - targetId) *>
          pendingMsgs.update(_ - targetId) *>
          indexRef.set((activeId, updated, folders))
      }
    }
  end durableSwapMessagesLocked

  /**
   * Durably append a message, deduplicating only a supplied messageId within its
   * optional runId and target session. Returns false when that identity exists.
   * Read/write failures propagate without publishing an unpersisted snapshot.
   */
  def appendDurableMessage(targetId: String, message: Message): IO[Boolean] =
    messageWriteGate
      .flatMap(_.permit.use { _ =>
        withLegacyWrite(targetId)(IO.uncancelable { _ =>
          pendingMsgs.get.flatMap { pending =>
            val current = pending.get(targetId) match
              case Some(msgs) => IO.pure(msgs)
              case None =>
                IO.blocking {
                  val file = sessionFile(targetId)
                  if !os.exists(file) then Nil
                  else decode[List[Message]](os.read(file)).fold(throw _, identity)
                }
            current.flatMap { msgs =>
              val duplicate = message.messageId.exists { id =>
                msgs.exists(m => m.messageId.contains(id) && m.runId == message.runId)
              }
              if duplicate then
                // A pending duplicate must reach disk before acknowledging it.
                if pending.contains(targetId) then durableSwapMessagesLocked(targetId, msgs).as((false, true))
                else IO.pure((false, false))
              else durableSwapMessagesLocked(targetId, msgs :+ message).as((true, true))
            }
          }
        })
      })
      .flatMap { case (added, changed) =>
        (if changed then notifySessionChanged(targetId) else IO.unit).as(added)
      }
  end appendDurableMessage

  private def terminalEnvelopeFile(sessionId: String, runId: String): os.Path =
    require(
      sessionId.nonEmpty && sessionId != "." && sessionId != ".." &&
        !sessionId.contains('/') && !sessionId.contains('\\'),
      "Invalid terminal envelope session id"
    )
    require(runId.nonEmpty, "Terminal envelope run id must not be empty")
    val safeRun = java.util.Base64.getUrlEncoder
      .withoutPadding()
      .encodeToString(runId.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    sessionsDir / sessionId / s"terminal-$safeRun.json"

  /** Persist the exact terminal event separately from model-visible message history. */
  def saveTerminalEnvelope(sessionId: String, runId: String, event: AgentCommand.ExternalEvent): IO[String] =
    messageWriteGate.flatMap(_.permit.use { _ =>
      withLegacyWrite(sessionId)(IO.blocking {
        val file = terminalEnvelopeFile(sessionId, runId)
        val json = Json.obj(
          "source" -> event.source.asJson,
          "eventType" -> event.eventType.asJson,
          "payload" -> event.payload.asJson,
          "metadata" -> Json.fromJsonObject(event.metadata),
          "correlationId" -> event.correlationId.asJson,
          "blocks" -> event.blocks.asJson
        )
        if os.exists(file) then
          val existing = parser.parse(os.read(file)).fold(throw _, identity)
          if existing != json then
            throw new IllegalStateException(s"Conflicting terminal envelope for session $sessionId, run $runId")
        else
          AtomicJson.writeSyncDurable(file, json.noSpaces)
          AtomicJson.forceParentDir(file)
        file.toString
      })
    })

  /** Missing envelopes return None; unreadable or malformed envelopes fail explicitly. */
  def loadTerminalEnvelope(sessionId: String, runId: String): IO[Option[AgentCommand.ExternalEvent]] =
    IO.blocking {
      val file = terminalEnvelopeFile(sessionId, runId)
      if !os.exists(file) then None
      else
        val decoded = for
          json <- parser.parse(os.read(file))
          cursor = json.hcursor
          source <- cursor.get[String]("source")
          eventType <- cursor.get[String]("eventType")
          payload <- cursor.get[String]("payload")
          metadata <- cursor.get[io.circe.JsonObject]("metadata")
          correlationId <- cursor.get[Option[String]]("correlationId")
          blocks <- cursor.get[Option[List[ContentBlock]]]("blocks")
        yield AgentCommand.ExternalEvent(source, eventType, payload, metadata, correlationId, blocks)
        Some(decoded.fold(throw _, identity))
    }

  def flushIndex: IO[Unit] = saveIndex

  def listSessions: IO[List[SessionMeta]] =
    indexRef.get.map { case (_, sessions, _) => sessions.sortBy(-_.updatedAt) }

  /**
   * **会话记录是否还在**（存活判据的**数据面单点**；OWNER-GONE 误判修复批
   * 2026-11-06）。
   *
   * 与 [[listSessions]] 的关键差异：`listSessions` 只读**索引**（`_index.json`），
   * 而后台 agent 会话（`delegate-*` / `subtask-*` / `subagent-*` / `workflow-*` /
   * `node-*` / `dispatcher-*` / `external-*` / `dag-*`）**从不登记进索引**——它们
   * 只把 `<id>.json` / `<id>.ui.json` 直接写到盘上（见
   * [[listSessionsIncludeUnindexed]] 的「盘上独有」分支与 `shared.SessionScope`
   * 头注）。所以拿 `listSessions.exists(_.id == x)` 当「会话还在吗」判据，对任一
   * delegate 会话**恒假**——这正是今早「活着的 delegate 被判父会话已消失、
   * 合并槽被关掉」的机理（`agent.SessionLiveness` 是本判据的消费单点）。
   *
   * 判据 = **索引行 ∪ 盘上会话记录**（转录 `<id>.json` / UI `<id>.ui.json` /
   * 侧车 `<id>.meta.json` / 会话目录 `<id>/`）。删除会话（[[deleteSession]]）会
   * 把这四处一并清掉 ⇒ 真删仍然判死（真 OWNER-GONE 不被这条放宽掩盖）。
   *
   * 只读、无副作用；读盘故障 = false（调用方按 fail-open 处置，见 SessionLiveness）。
   */
  def sessionRecordExists(id: String): IO[Boolean] =
    val target = Option(id).map(_.trim).getOrElse("")
    // 会话 id 恒为单段文件名；带路径分隔符的 id 不是合法会话（也绝不落盘探测）。
    if target.isEmpty || target.contains('/') || target.contains('\\') then IO.pure(false)
    else
      indexRef.get.map { case (_, sessions, _) => sessions.exists(_.id == target) }.flatMap {
        case true => IO.pure(true)
        case false =>
          IO.blocking {
            os.exists(sessionFile(target)) ||
            os.exists(uiFile(target)) ||
            os.exists(metaSidecarFile(target)) ||
            os.exists(sessionsDir / target)
          }.handleErrorWith(_ => IO.pure(false))
      }
  end sessionRecordExists

  // Patterns mirror the generators: DelegateTool.scala `delegate-<agent>-<uuid8>`,
  // SubTaskTool.scala `subtask-<uuid8>`, FlowDagExecutor.scala
  // `dag-<flow[:10]>-<nodeId>-<ts6>`. Greedy middles + anchored suffixes keep
  // the parse deterministic when agent/flow/node names contain hyphens.
  private val DelegateId = "^delegate-(.+)-[0-9a-f]{8}$".r
  private val DagId = "^dag-(.+)-([0-9]{6})$".r
  private val SubtaskId = "^subtask-[0-9a-f]{8}$".r

  /** Derive (name, agentName) for an on-disk-only session from its file id. */
  private def unindexedNameAndAgent(id: String): (String, String) =
    id match
      case DelegateId(agent) => (s"$agent (delegate)", agent)
      case SubtaskId() => (s"Subtask ${id.drop("subtask-".length)}", "")
      case DagId(middle, _) =>
        // The flow/node boundary is ambiguous once both contain hyphens; taking
        // the last segment matches the common single-segment nodeId case.
        (s"$middle (flow)", middle.split('-').last)
      case _ => (id, "")

  /**
   * Search-scope session list: indexed sessions ∪ on-disk `.ui.json` files
   * whose id is NOT in the index.
   *
   * Delegate / SubTask / DAG-flow sub-agent sessions write their `.ui.json`
   * directly but never enter the index (recoverOrphans only recovers
   * UUID-named `<id>.json` files, and their ids never match that regex), so
   * `listSessions` — and therefore GET /api/sessions and scope=all search —
   * could not see them even though getUiMessages reads their history fine.
   * This per-request disk scan fills that gap for the search endpoint only:
   * synthesized entries are never added to the index, and `listSessions`
   * (the sidebar path) stays untouched. ~550 files make the scan cheap.
   */
  def listSessionsIncludeUnindexed: IO[List[SessionMeta]] =
    listSessions.flatMap { indexed =>
      IO.blocking {
        val indexedIds = indexed.map(_.id).toSet
        if !os.exists(sessionsDir) then Nil
        else
          os.list(sessionsDir)
            .filter(p => os.isFile(p) && p.last.endsWith(".ui.json"))
            .toList
            .flatMap { f =>
              val id = f.last.stripSuffix(".ui.json")
              if id.nonEmpty && !indexedIds.contains(id) then
                val mtime = os.mtime(f)
                val (name, agent) = unindexedNameAndAgent(id)
                List(SessionMeta(id, name, mtime, mtime, hasUnread = false, agentName = Some(agent)))
              else Nil
            }
      }.map(unindexed => (indexed ++ unindexed).sortBy(-_.updatedAt))
    }

  /**
   * **搜索范围会话清单**（会话搜索范围收窄批 2026-11-01，作者 17:29 令「主 agent
   * 的聊天记录搜索只搜主会话，后台 agent 产生的消息一条不出」）。
   *
   * = [[listSessionsIncludeUnindexed]] 再按 [[nebflow.shared.SessionScope]] 收窄到
   * 主会话。收益双向：
   *   - **正确性**：旧全扫引擎（前端 `GET /api/sessions?includeUnindexed=1` + 逐会话
   *     history 扫描）拿到的清单里没有 delegate-/subtask-/subagent-/workflow-/
   *     node-/dispatcher-/external-/dag- 任何一族 ⇒ 后台 agent 消息一个不出（与
   *     索引引擎 / 查询层同一判据，见 SessionScope 头注三个收口点）；
   *   - **成本**：清单从「盘上全部 .ui.json」（开发机实测 6896 个会话，其中 95% 是
   *     后台族）收窄到主会话（实测 347 个 uuid 主会话 + 索引登记项）⇒ 旧全扫不再
   *     逐会话拉 6800 次 history。
   *
   * 兄弟入口不受影响：侧边栏仍读 [[listSessions]]（索引全量，含 index 登记的
   * external-* 会话）；bg-agent / flow 弹窗读 [[listSessionsIncludeUnindexed]]
   * （`includeBgAgents=1` 显式取全量）。
   */
  def listSearchScopeSessions: IO[List[SessionMeta]] =
    listSessionsIncludeUnindexed.map(_.filter(m => nebflow.shared.SessionScope.isMainSession(m.id)))

  /** List folders for a given agent. Old folders (agentName == "") are visible to Nebula only. */
  def listFolders(agentName: String): IO[List[Folder]] =
    indexRef.get.map { case (_, _, folders) =>
      folders.filter { f =>
        f.agentName == agentName || (f.agentName.isEmpty && agentName == RootAgentIdentity.Name)
      }
    }

  /** Get folder name by ID. Synchronous lookup from in-memory index. */
  def getFolderName(folderId: String): Option[String] =
    import cats.effect.unsafe.implicits.global
    indexRef.get.map { case (_, _, folders) => folders.find(_.id == folderId).map(_.name) }.unsafeRunSync()

  /** Get parentId for a folder — returns None if folder not found, Some(None) if top-level. */
  def getFolderParentId(folderId: String): Option[Option[String]] =
    import cats.effect.unsafe.implicits.global
    indexRef.get.map { case (_, _, folders) => folders.find(_.id == folderId).map(_.parentId) }.unsafeRunSync()

  /** Get a folder's agent name by ID. Returns None if folder not found. */
  def getFolderAgentName(folderId: String): IO[Option[String]] =
    indexRef.get.map { case (_, _, folders) =>
      folders.find(_.id == folderId).map(_.agentName).filter(_.nonEmpty)
    }

  /** List sessions filtered by agentName. Sessions without agentName match "Nebula". */
  def listSessionsByAgent(agentName: String): IO[List[SessionMeta]] =
    indexRef.get.map { case (_, sessions, _) =>
      sessions
        .filter { s =>
          val effective = s.agentName.getOrElse(RootAgentIdentity.Name)
          effective == agentName
        }
        .sortBy(-_.updatedAt)
    }

  def getActiveId: IO[String] = indexRef.get.map(_._1)

  def getActiveMeta: IO[Option[SessionMeta]] =
    indexRef.get.map { case (activeId, sessions, _) => sessions.find(_.id == activeId) }

  def getSessionMeta(id: String): IO[Option[SessionMeta]] =
    indexRef.get.map { case (_, sessions, _) => sessions.find(_.id == id) }

  /**
   * Find an existing session by name and flowName. Used to reuse flow agent
   *  sessions across server restarts instead of creating new (empty) ones.
   *  Prefers sessions with actual message content (non-empty .json file).
   */
  def findSessionByName(name: String, flowName: String): IO[Option[SessionMeta]] =
    indexRef.get.flatMap { case (_, sessions, _) =>
      val matching = sessions.filter(s => s.name == name && s.flowName.contains(flowName))
      matching match
        case Nil => IO.pure(None)
        case one :: Nil => IO.pure(Some(one))
        case multiple =>
          // Sort by updatedAt descending, prefer sessions with messages on disk
          val sorted = multiple.sortBy(_.updatedAt)(Ordering[Long].reverse)
          sorted
            .foldLeft(IO.pure(None: Option[SessionMeta])) { (acc, meta) =>
              for
                prev <- acc
                result <-
                  if prev.isDefined then IO.pure(prev)
                  else hasMessagesOnDisk(meta.id).map(if _ then Some(meta) else None)
              yield result
            }
            .map(_.orElse(sorted.headOption))
      end match
    }

  /** Check if a session has non-empty messages on disk. */
  private def hasMessagesOnDisk(id: String): IO[Boolean] =
    IO.blocking {
      val f = sessionFile(id).toIO.toPath
      java.nio.file.Files.exists(f) && java.nio.file.Files.size(f) > 5
    }.handleErrorWith(_ => IO.pure(false))

  def switchSession(id: String): IO[List[Message]] =
    // Flush before taking the message gate: flushPendingMessages takes it itself.
    flushPendingUiWrites *> flushPendingMessages *> messageWriteGate.flatMap(_.permit.use { _ =>
      indexRef.get.flatMap { case (currentId, sessions, _) =>
        if id == currentId then activeMessagesRef.get
        else if !sessions.exists(_.id == id) then IO.raiseError(new RuntimeException(s"Session $id not found"))
        else
          for
            currentMsgs <- activeMessagesRef.get
            _ <-
              if currentId.isEmpty then IO.unit
              else withLegacyWrite(currentId)(saveSessionMessagesLocked(currentId, currentMsgs))
            newMsgs <- loadSessionMessages(id)
            result <- IO.uncancelable { _ =>
              indexRef
                .modify { case (active, currentSessions, folders) =>
                  if active != currentId || !currentSessions.exists(_.id == id) then
                    ((active, currentSessions, folders), false)
                  else
                    val updated = currentSessions.map(s => if s.id == id then s.copy(hasUnread = false) else s)
                    ((id, updated, folders), true)
                }
                .flatMap {
                  case false => IO.raiseError(new IllegalStateException("Session changed during switch"))
                  case true => activeMessagesRef.set(newMsgs) *> saveIndex.as(newMsgs)
                }
            }
          yield result
      }
    })

  def createSession(
    name: String,
    initialMsgs: List[Message] = Nil,
    agentName: Option[String] = None,
    folderId: Option[String] = None,
    flowName: Option[String] = None,
    safetyMode: String = "confirm-edits",
    sessionKind: Option[String] = None
  ): IO[SessionMeta] =
    val id = UUID.randomUUID().toString
    val now = System.currentTimeMillis()
    val meta = SessionMeta(
      id,
      name,
      now,
      now,
      hasUnread = false,
      agentName = agentName,
      folderId = folderId,
      safetyMode = safetyMode,
      flowName = flowName,
      sessionKind = sessionKind
    )
    val writeInitialMsgs =
      if initialMsgs.isEmpty then IO.unit
      else saveSessionMessages(id, initialMsgs)
    val writeSidecar =
      if folderId.isEmpty then IO.unit
      else writeMetaSidecar(id, folderId)
    writeInitialMsgs *>
      writeSidecar *>
      indexRef.update { case (activeId, sessions, folders) =>
        (activeId, meta :: sessions, folders)
      } *>
      saveIndex *>
      meta.pure[IO]

  end createSession

  /**
   * Get an existing session by ID, or create one with that exact ID.
   * Used to maintain persistent sessions across restarts.
   * Returns (meta, wasCreated).
   */
  def getOrCreateSession(
    id: String,
    name: String,
    agentName: Option[String] = None,
    sessionKind: Option[String] = None
  ): IO[(SessionMeta, Boolean)] =
    indexRef.get.flatMap { case (_, sessions, _) =>
      sessions.find(_.id == id) match
        case Some(meta) => IO.pure((meta, false))
        case None =>
          val now = System.currentTimeMillis()
          val meta =
            SessionMeta(id, name, now, now, hasUnread = false, agentName = agentName, sessionKind = sessionKind)
          indexRef.get.flatMap { case (activeId, sessions, folders) =>
            saveSessionMessages(id, Nil) *>
              indexRef.set((activeId, meta :: sessions, folders)) *> saveIndex *> IO.pure((meta, true))
          }
    }

  /**
   * Fork (branch) a session: create a new session that inherits the full
   * conversation history (LLM messages + UI messages) from the source.
   * Like a git branch — the fork can diverge independently from here.
   */
  def forkSession(sourceId: String, newName: String): IO[SessionMeta] =
    for
      sourceMetaOpt <- getSessionMeta(sourceId)
      sourceMeta <- sourceMetaOpt match
        case Some(m) => IO.pure(m)
        case None => IO.raiseError(new RuntimeException(s"Session not found: $sourceId"))
      sourceMsgs <- loadMessagesForSession(sourceId)
      sourceUi <- loadUiMessages(sourceId)
      newMeta <- createSession(
        newName,
        initialMsgs = sourceMsgs,
        agentName = sourceMeta.agentName,
        folderId = sourceMeta.folderId
      )
      _ <- saveUiMessages(newMeta.id, sourceUi, shadowDelta = sourceUi)
      // Copy modelRef and bridges so the fork inherits the same configuration
      _ <- indexRef.update { case (activeId, sessions, folders) =>
        val updated = sessions.map(s =>
          if s.id == newMeta.id then s.copy(modelRef = sourceMeta.modelRef, bridges = sourceMeta.bridges)
          else s
        )
        (activeId, updated, folders)
      } *> saveIndex
    yield newMeta.copy(modelRef = sourceMeta.modelRef, bridges = sourceMeta.bridges)

  /**
   * Atomically ensure a singleton session exists for the given agentName.
   *
   * Unlike createSession (which always appends), this guarantees at most one session
   * per agentName even under concurrent calls — the existence check and the index
   * mutation happen in a single `indexRef.modify`, so two concurrent invocations can
   * never both observe "missing" and both create.
   *
   * Used to guarantee a singleton agent has exactly one persistent session. Returns (meta, wasCreated).
   */
  def ensureAgentSession(agentName: String): IO[(SessionMeta, Boolean)] =
    // modify is an atomic read-modify-write: the decide-to-create and the state
    // update happen in one step, closing the TOCTOU window that listSessions + createSession had.
    // Multiple sessions per agent are the NORMAL shape of the main-window conversation
    // list (every frontend "New Session" is tagged with the root agent — modal.js
    // getTargetAgent), so the multiple-match leg SELECTS the newest as this agent's
    // representative and NEVER prunes siblings from the index. The old prune
    // (boot-coldstart batch 2026-10-30, author report "history disappeared after
    // chatting one round") erased every conversation but the newest from the
    // sidebar on EVERY boot while the message files survived on disk.
    // Returns (meta, action) where action is "created" | "claimed" | "exists".
    indexRef
      .modify { case (activeId, sessions, folders) =>
        val matching = sessions.filter(_.agentName.contains(agentName))
        matching match
          case Nil =>
            // No session for this agent yet. Before creating a brand-new one, try
            // to adopt a legacy session that has no agentName (e.g. an old "Default
            // Session" from the multi-session era) so the user keeps their history.
            // The persisted ACTIVE session is tried first: claiming a different
            // agentless session and then re-homing activeId (ensureActiveAgentSession)
            // used to silently strand the user on another conversation at boot.
            sessions
              .find(s => s.id == activeId && s.agentName.isEmpty)
              .orElse(sessions.find(_.agentName.isEmpty)) match
              case Some(legacy) =>
                val claimed = legacy.copy(agentName = Some(agentName), name = agentName)
                val claimedSessions = sessions.map(s => if s.id == legacy.id then claimed else s)
                ((activeId, claimedSessions, folders), (claimed, "claimed"))
              case None =>
                val id = UUID.randomUUID().toString
                val now = System.currentTimeMillis()
                val meta = SessionMeta(id, agentName, now, now, hasUnread = false, agentName = Some(agentName))
                ((activeId, meta :: sessions, folders), (meta, "created"))
          case one :: Nil =>
            ((activeId, sessions, folders), (one, "exists"))
          case multiple =>
            // SELECT-only dedup (boot-coldstart batch 2026-10-30): multiples are
            // normal (each main-window conversation is tagged with the root agent),
            // so pruning them from the index hid every conversation but the newest
            // from the sidebar on every boot. Return the newest as this agent's
            // representative; the index stays untouched (action "exists" ⇒ no flush).
            val keeper = multiple.maxBy(_.updatedAt)
            ((activeId, sessions, folders), (keeper, "exists"))
        end match
      }
      .flatMap { case (meta, action) =>
        // Persist: always save the index when we created/claimed sessions.
        val persist =
          if action == "exists" then IO.unit
          else
            // Only initialize an empty message file for truly new sessions. The
            // "claimed" action adopts a legacy session — its .json already exists
            // and must NOT be overwritten (that would erase the user's history).
            val init = if action == "created" then saveSessionMessages(meta.id, Nil) else IO.unit
            init *>
              saveIndex *>
              logger.info(s"ensureAgentSession($agentName): $action, session=${meta.id}, flushed index") *>
              notifySessionChanged(meta.id)
        persist.as((meta, action != "exists"))
      }

  /**
   * Ensure a session exists for `agentName` AND that it is the active session.
   *
   * Boot no longer HIJACKS a valid active session (boot-coldstart batch
   * 2026-10-30, author report "history disappeared after chatting one round —
   * like an accidental new session"): the previous unconditional
   * `switchSession(keeper)` re-homed the active conversation to the agent's
   * newest session on EVERY restart, so the frontend (which applies the pushed
   * activeId silently with a full chat wipe) showed a different/empty
   * conversation. Now the switch happens only when the persisted activeId is
   * empty or no longer names an indexed session (orphaned/invalid); a live
   * user session — agentless, root-agent, or sub-agent — keeps its place.
   * Sub-agent sessions are created separately by the flow runtime and never
   * made active here.
   *
   * Reuses `ensureAgentSession` (existence + selection + legacy adoption) and
   * `switchSession` (flush outgoing writes, load incoming messages, persist
   * index) rather than reimplementing those steps.
   */
  def ensureActiveAgentSession(agentName: String): IO[SessionMeta] =
    for
      (meta, _) <- ensureAgentSession(agentName)
      activeId <- getActiveId
      sessions <- listSessions
      // Only switch when the persisted active session is gone (invalid/orphaned).
      // switchSession no-ops on the same id, but we short-circuit to avoid the
      // disk flush round-trip in the common case (already active at startup).
      activeValid = activeId.nonEmpty && sessions.exists(_.id == activeId)
      _ <- if activeValid then IO.unit else switchSession(meta.id).void
    yield meta

  def deleteSession(id: String): IO[Unit] =
    withLegacyWrite(id)(deleteSessionData(id)) *> notifySessionDeleted(id)

  private def deleteSessionData(id: String): IO[Unit] =
    indexRef
      .modify { case (activeId, sessions, folders) =>
        // Get the agent name of the session being deleted
        val deletedAgent = sessions.find(_.id == id).flatMap(_.agentName)
        val updated = sessions.filterNot(_.id == id)
        val newActiveId =
          if id == activeId then
            // Pick the most recently updated session from the SAME agent only,
            // to prevent cross-agent activeId contamination
            updated
              .filter { s =>
                val effectiveAgent = s.agentName
                effectiveAgent == deletedAgent
              }
              .maxByOption(_.updatedAt)
              .map(_.id)
              .getOrElse("")
          else activeId
        ((newActiveId, updated, folders), (id == activeId, newActiveId))
      }
      .flatMap { case (wasActive, newActiveId) =>
        // Cancel any pending debounced writes for this session (no point writing then deleting)
        dirtyMsgSessions.update(_ - id) *> pendingMsgs.update(_ - id) *>
          IO.blocking {
            // Remove session data files
            val f = sessionFile(id)
            if os.exists(f) then os.remove(f)
            // Remove meta sidecar
            val mf = metaSidecarFile(id)
            if os.exists(mf) then os.remove(mf)
            // Remove task directory
            val td = tasksDir / id
            if os.exists(td) then os.remove.all(td)
            // Remove uploaded attachments directory
            val ud = PathUtil.dataRoot / "uploads" / id
            if os.exists(ud) then os.remove.all(ud)
            // #38 Layer C (2026-09-01): tool-results 目录（M3 落盘的超大结果
            // 全文）随会话删除——此前残留，重启后 recoverOrphans 无从知道，
            // 但磁盘上永久占着空间；一并删除保证「删干净」。
            val trd = PathUtil.dataRoot / "tool-results" / id
            if os.exists(trd) then os.remove.all(trd)
            // 消息身份牌映射（msgtokens 批 2026-10-31）：<sid>/msg-tokens.jsonl 随会话
            // 删除——映射以会话为权威载体，会话没了映射即孤儿（boot 对账兜底清，
            // 此处删除面一次收净）。
            val mt = sessionsDir / id / "msg-tokens.jsonl"
            if os.exists(mt) then os.remove(mt)
          } *> deleteUiMessages(id) *> (if wasActive && newActiveId.nonEmpty then
                                          loadSessionMessages(newActiveId).flatMap(msgs => activeMessagesRef.set(msgs))
                                        else IO.unit) *> TurnStateStore.clear(id) *> saveIndex
      }

  /**
   * Clear a session's messages, UI history, turn state, and conversation context
   *  while preserving the SessionMeta entry (used by resident Bot clear-history).
   */
  def clearSessionHistory(id: String): IO[Unit] =
    withLegacyWrite(id)(clearSessionHistoryData(id))

  private def clearSessionHistoryData(id: String): IO[Unit] =
    indexRef
      .modify { case (activeId, sessions, folders) =>
        val updated = sessions.map(s => if s.id == id then s.copy(hasUnread = false) else s)
        ((activeId, updated, folders), id == activeId)
      }
      .flatMap { isActive =>
        dirtyMsgSessions.update(_ - id) *> pendingMsgs.update(_ - id) *>
          IO.blocking {
            val f = sessionFile(id)
            if os.exists(f) then os.remove(f)
            val td = tasksDir / id
            if os.exists(td) then os.remove.all(td)
            val ud = PathUtil.dataRoot / "uploads" / id
            if os.exists(ud) then os.remove.all(ud)
            val trd = PathUtil.dataRoot / "tool-results" / id
            if os.exists(trd) then os.remove.all(trd)
            val mt = sessionsDir / id / "msg-tokens.jsonl"
            if os.exists(mt) then os.remove(mt)
          } *> deleteUiMessages(id) *>
          (if isActive then activeMessagesRef.set(Nil) else IO.unit) *>
          TurnStateStore.clear(id) *>
          saveIndex
      }

  def setSessionUnread(id: String, unread: Boolean): IO[Option[SessionMeta]] =
    indexRef
      .modify { case (activeId, sessions, folders) =>
        var matched: Option[SessionMeta] = None
        val updated = sessions.map { s =>
          if s.id == id then
            val next = s.copy(hasUnread = unread)
            matched = Some(next)
            next
          else s
        }
        ((activeId, updated, folders), matched)
      }
      .flatTap {
        case Some(_) => saveIndex
        case None => IO.unit
      }

  def markUnread(id: String): IO[Unit] =
    setSessionUnread(id, unread = true).void

  def renameSession(id: String, newName: String): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map(s => if s.id == id then s.copy(name = newName) else s)
      (activeId, updated, folders)
    } *> saveIndex

  /**
   * Persist session archive state (`archived` / `archivedAt`) to `sessions/_index.json`.
   * Preserves existing `archivedAt` when re-archiving an already-archived session,
   * and clears both fields when unarchiving.
   */
  def setSessionArchived(
    id: String,
    archived: Boolean,
    nowMs: Long = System.currentTimeMillis()
  ): IO[Option[SessionMeta]] =
    indexRef
      .modify { case (activeId, sessions, folders) =>
        var matched: Option[SessionMeta] = None
        val updated = sessions.map { s =>
          if s.id == id then
            val next =
              if archived then
                s.copy(
                  archived = Some(true),
                  archivedAt = s.archivedAt.filter(_ => s.archived.contains(true)).orElse(Some(nowMs))
                )
              else s.copy(archived = None, archivedAt = None)
            matched = Some(next)
            next
          else s
        }
        ((activeId, updated, folders), matched)
      }
      .flatTap {
        case Some(_) => saveIndex
        case None => IO.unit
      }

  def updateSessionModel(id: String, modelRef: Option[String]): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map(s => if s.id == id then s.copy(modelRef = modelRef) else s)
      (activeId, updated, folders)
    } *> saveIndex

  def updateSessionThinking(id: String, thinking: Option[nebflow.shared.ThinkingConfig]): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map(s => if s.id == id then s.copy(thinking = thinking) else s)
      (activeId, updated, folders)
    } *> saveIndex

  def updateSessionSafetyMode(id: String, mode: Option[SafetyMode]): IO[Unit] =
    val modeStr = mode.map(SafetyMode.toString)
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map(s => if s.id == id then s.copy(safetyModeOverride = modeStr) else s)
      (activeId, updated, folders)
    } *> saveIndex

  /**
   * ctxthresh 批（2026-09-15 方案 A）：会话级压缩阈值比例覆盖的**持久态**写入——
   * `SessionMeta.compactThresholdRatio` → `<dataRoot>/sessions/_index.json`，与
   * [[updateSessionModel]] 同形同列（同一「会话级覆盖」形态）。
   *
   * 🔴 **不参与启动清零**：与 `modelRef` 不同，本键**没有**镜像
   * [[clearAllSessionModels]] 的路径（作者卡答采纳设计 §9-O4(a)：比例是纯标量，
   * 无「旧配置快照」陈旧风险）⇒ 跨重启保留、用户显式设定不失效。
   *
   * `None` = 清除覆盖（恢复默认 = 回现值函数）。
   */
  def updateSessionCompactThreshold(id: String, ratio: Option[Double]): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map(s => if s.id == id then s.copy(compactThresholdRatio = ratio) else s)
      (activeId, updated, folders)
    } *> saveIndex

  /**
   * Clear all per-session model overrides. Called at startup so every session
   * follows the global fallback order after a restart.
   */
  def clearAllSessionModels(): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map(_.copy(modelRef = None))
      (activeId, updated, folders)
    } *> saveIndex

  def updateSessionBridge(id: String, platform: String, config: Option[Json]): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map { s =>
        if s.id == id then
          val newBridges = config match
            case Some(c) => s.bridges.updated(platform, c)
            case None => s.bridges - platform
          s.copy(bridges = newBridges)
        else s
      }
      (activeId, updated, folders)
    } *> saveIndex

  // ── 2026-09-13（permshield S1）已删除：`setSafetyMode` / `getSafetyMode` ─────────
  //
  // 这两个方法写/读 `sessions/_index.json` 的逐会话 `safetyMode` 键。2026-09-12 起
  // 它们已被标 `@deprecated（非权威）`+「新代码不得调用」（调用点 = 0）；作者
  // 2026-09-13 重裁「候选 B」后档位只有 **应用级持久** 一个来源
  // （`nebflow.json` → `safety.defaultMode`，见 `core/permissions.scala`），
  // 故一并删除，使"会话持有权威档位"在类型上不可能（零悬空引用）。
  //
  // 🔴 数据面无副作用：删除的只是**写入/读取方法**，`SessionMeta.safetyMode` 字段与
  // 其 Encoder/Decoder 原样保留 ⇒ `_index.json` 的存量字节仍逐字不动（读时忽略）。

  /** Persist git branch change so it survives restarts. */
  def updateGitBranch(id: String, branch: Option[String]): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map(s => if s.id == id then s.copy(gitBranch = branch) else s)
      (activeId, updated, folders)
    } *> saveIndex

  /**
   * Bot unify Phase 1: promote an existing (or newly created) session to a Bot session
   * in-place without touching message history files.
   */
  def promoteToBotSession(id: String, botId: String, name: Option[String] = None): IO[Option[SessionMeta]] =
    indexRef
      .modify { case (activeId, sessions, folders) =>
        var matched: Option[SessionMeta] = None
        val updated = sessions.map { s =>
          if s.id == id then
            val next = s.copy(
              sessionKind = Some("bot"),
              botId = Some(botId),
              name = name.map(_.trim).filter(_.nonEmpty).getOrElse(s.name),
              updatedAt = System.currentTimeMillis()
            )
            matched = Some(next)
            next
          else s
        }
        ((activeId, updated, folders), matched)
      }
      .flatTap(res => if res.isDefined then saveIndex else IO.unit)

  /**
   * Find the legacy Nebula main session (non-background, `sessionKind` unset, agentName empty or Nebula),
   * preferring `preferredId` / active session when it matches.
   */
  def findLegacyRootSession(preferredId: Option[String] = None): IO[Option[SessionMeta]] =
    indexRef.get.map { case (activeId, sessions, _) =>
      def isLegacyMain(s: SessionMeta): Boolean =
        s.sessionKind.isEmpty &&
          nebflow.shared.SessionScope.isMainSession(s.id) &&
          s.agentName.forall(_ == nebflow.actor.RootAgentIdentity.Name)

      val byPreferred = preferredId.flatMap(pid => sessions.find(s => s.id == pid && isLegacyMain(s)))
      val byActive = Option(activeId)
        .map(_.trim)
        .filter(_.nonEmpty)
        .flatMap(aid => sessions.find(s => s.id == aid && isLegacyMain(s)))
      byPreferred.orElse(byActive).orElse(sessions.find(isLegacyMain))
    }

  // ===== Folder Management =====

  def createFolder(name: String, parentId: Option[String] = None, agentName: String = ""): IO[Folder] =
    val id = UUID.randomUUID().toString
    val now = System.currentTimeMillis()
    val folder = Folder(id, name, parentId, agentName, projectRoot = None, now, now)
    indexRef.update { case (activeId, sessions, folders) =>
      (activeId, sessions, folder :: folders)
    } *> saveIndex *> IO.pure(folder)

  /** Set projectRoot on any folder. Nearest ancestor's projectRoot takes precedence. */
  def setFolderProjectRoot(folderId: String, projectRoot: Option[String]): IO[Either[String, Unit]] =
    indexRef
      .modify { case (activeId, sessions, folders) =>
        folders.find(_.id == folderId) match
          case None => ((activeId, sessions, folders), Left(s"Folder $folderId not found"))
          case Some(_) =>
            val updated = folders.map(f =>
              if f.id == folderId then f.copy(projectRoot = projectRoot, updatedAt = System.currentTimeMillis()) else f
            )
            ((activeId, sessions, updated), Right(()))
      }
      .flatMap {
        case Right(_) => saveIndex.as(Right(()))
        case err => IO.pure(err)
      }

  /**
   * Resolve effective projectRoot: walk from the session's folder up to the root,
   * returning the first (nearest) non-empty projectRoot.
   */
  def resolveProjectRoot(folderId: Option[String]): IO[Option[String]] =
    folderId match
      case None => IO.pure(None)
      case Some(fid) =>
        indexRef.get.map { case (_, _, folders) =>
          // Walk up: nearest folder with a projectRoot wins
          def findNearest(id: String): Option[String] =
            folders.find(_.id == id) match
              case None => None
              case Some(f) =>
                f.projectRoot.filter(_.nonEmpty) match
                  case Some(pr) => Some(pr)
                  case None =>
                    f.parentId match
                      case Some(pid) => findNearest(pid)
                      case None => None
          findNearest(fid)
        }

  def renameFolder(id: String, newName: String): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated =
        folders.map(f => if f.id == id then f.copy(name = newName, updatedAt = System.currentTimeMillis()) else f)
      (activeId, sessions, updated)
    } *> saveIndex

  def deleteFolder(id: String): IO[Unit] =
    indexRef.modify { case (activeId, sessions, folders) =>
      // Collect all descendant folder IDs (children, grandchildren, etc.)
      def descendantIds(folderId: String, all: List[Folder]): Set[String] =
        val children = all.filter(_.parentId == Some(folderId)).map(_.id).toSet
        children ++ children.flatMap(c => descendantIds(c, all))

      val idsToRemove = Set(id) ++ descendantIds(id, folders)

      // Remove folders
      val updatedFolders = folders.filterNot(f => idsToRemove.contains(f.id))
      // Move sessions in deleted folders to root
      val updatedSessions = sessions.map { s =>
        if s.folderId.exists(idsToRemove.contains) then s.copy(folderId = None, updatedAt = System.currentTimeMillis())
        else s
      }
      ((activeId, updatedSessions, updatedFolders), ())
    } *> saveIndex

  // NOTE: moving to a folder is reorganization — must not touch updatedAt (interaction timestamp)
  def moveSessionToFolder(sessionId: String, folderId: Option[String]): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      val updated = sessions.map(s => if s.id == sessionId then s.copy(folderId = folderId) else s)
      (activeId, updated, folders)
    } *> saveIndex *> writeMetaSidecar(sessionId, folderId)

  def moveFolder(folderId: String, parentId: Option[String]): IO[Unit] =
    indexRef.update { case (activeId, sessions, folders) =>
      // Prevent circular: cannot move a folder into itself or one of its descendants
      def descendantIds(id: String, all: List[Folder]): Set[String] =
        val children = all.filter(_.parentId == Some(id)).map(_.id).toSet
        children ++ children.flatMap(c => descendantIds(c, all))
      val invalidParents = Set(folderId) ++ descendantIds(folderId, folders)
      if parentId.exists(invalidParents.contains) then (activeId, sessions, folders) // no-op on circular
      else
        val updated = folders.map(f =>
          if f.id == folderId then f.copy(parentId = parentId, updatedAt = System.currentTimeMillis()) else f
        )
        (activeId, sessions, updated)
    } *> saveIndex

  // ============================================================
  // Cloud Sync Integration
  // ============================================================

  /** List all folders (for cloud sync — includes all agents' folders). */
  def listAllFolders: IO[List[Folder]] =
    indexRef.get.map { case (_, _, folders) => folders }

  /**
   * Merge cloud session index into local. Sessions and folders are deduplicated by ID;
   * the copy with the newer `updatedAt` wins. New sessions from cloud are added locally.
   */
  def mergeCloudIndex(cloudSessions: List[SessionMeta], cloudFolders: List[Folder]): IO[Unit] =
    indexRef
      .modify { case (activeId, localSessions, localFolders) =>
        val sessionMap = scala.collection.mutable.LinkedHashMap.empty[String, SessionMeta]
        for s <- localSessions do sessionMap(s.id) = s
        for cs <- cloudSessions do
          sessionMap.get(cs.id) match
            case Some(existing) if existing.updatedAt >= cs.updatedAt => // keep local
            case _ => sessionMap(cs.id) = cs
        val mergedSessions = sessionMap.values.toList

        val folderMap = scala.collection.mutable.LinkedHashMap.empty[String, Folder]
        for f <- localFolders do folderMap(f.id) = f
        for cf <- cloudFolders do
          folderMap.get(cf.id) match
            case Some(existing) if existing.updatedAt >= cf.updatedAt => // keep local
            case _ => folderMap(cf.id) = cf
        val mergedFolders = folderMap.values.toList

        val changed = mergedSessions.length != localSessions.length ||
          mergedFolders.length != localFolders.length ||
          mergedSessions.exists(ms => localSessions.find(_.id == ms.id).exists(_.updatedAt != ms.updatedAt))

        ((activeId, mergedSessions, mergedFolders), changed)
      }
      .flatMap { changed =>
        if changed then saveIndex else IO.unit
      }

  /**
   * Overwrite local session data with data pulled from cloud.
   * Updates messages, UI messages, and bumps updatedAt in the index.
   * Does NOT trigger the sessionChanged hook (this is a pull, not a local edit).
   */
  def setSessionFromCloud(sessionId: String, messages: List[Message], uiMessages: List[UiMessage]): IO[Unit] =
    for
      _ <- saveSessionMessages(sessionId, messages)
      _ <- saveUiMessages(sessionId, uiMessages, shadowDelta = uiMessages)
      _ <- indexRef.update { case (activeId, sessions, folders) =>
        val now = System.currentTimeMillis()
        val updated = sessions.map(s => if s.id == sessionId then s.copy(updatedAt = now) else s)
        (activeId, updated, folders)
      }
      activeId <- getActiveId
      _ <- if activeId == sessionId then activeMessagesRef.set(messages) else IO.unit
    yield ()

  // ============================================================
  // Session Merge — WeChat-like sync with conflict resolution
  // ============================================================

  /** Compute a content fingerprint for a Message (role + serialized content). */
  private def messageFingerprint(m: Message): String =
    val contentJson = m.content match
      case Left(text) => text
      case Right(blocks) => blocks.asJson.noSpaces
    s"${m.role.name}:$contentJson"

  /**
   * Merge local and cloud messages into a single deduplicated list.
   * Strategy: union by content fingerprint (role + content), sort by timestamp.
   * When two messages have the same fingerprint, keep the one with the earlier timestamp
   * (they contain the same content; earlier timestamp is the original creation time).
   */
  private[core] def mergeMessages(local: List[Message], cloud: List[Message]): List[Message] =
    if cloud.isEmpty then local
    else if local.isEmpty then cloud
    else
      val seen = scala.collection.mutable.LinkedHashMap.empty[String, Message]
      for m <- local ++ cloud do
        val fp = messageFingerprint(m)
        seen.get(fp) match
          case Some(existing) =>
            // Keep the one with earlier timestamp (original creation)
            if m.timestamp < existing.timestamp then seen(fp) = m
          case None => seen(fp) = m
      seen.values.toList.sortBy(_.timestamp)

  /**
   * Merge local and cloud UiMessages.
   * Strategy: take whichever side has more entries (the more complete rendering history).
   * If equal length, prefer local (avoids unnecessary UI changes).
   */
  private[core] def mergeUiMessages(local: List[UiMessage], cloud: List[UiMessage]): List[UiMessage] =
    if cloud.length > local.length then cloud else local

  /**
   * Result of a session merge: the merged data plus a flag indicating whether
   * anything actually changed (i.e. cloud contributed new content).
   */
  case class MergeResult(messages: List[Message], uiMessages: List[UiMessage], changed: Boolean)

  /**
   * Merge cloud session data into local. Unlike setSessionFromCloud (which replaces),
   * this unions messages from both sides, deduplicating by content fingerprint.
   * Handles the "first connection" scenario where both devices accumulated
   * different records independently.
   *
   * Returns MergeResult so the caller can decide whether to push back.
   * Does NOT trigger the sessionChanged hook.
   */
  def mergeSessionFromCloud(
    sessionId: String,
    cloudMessages: List[Message],
    cloudUiMessages: List[UiMessage]
  ): IO[MergeResult] =
    for
      localMsgs <- loadSessionMessages(sessionId)
      mergedMsgs = mergeMessages(localMsgs, cloudMessages)
      uiResult <- getAppendSemaphore(sessionId).flatMap(_.permit.use { _ =>
        loadUiMessages(sessionId).flatMap { localUi =>
          val mergedUi = mergeUiMessages(localUi, cloudUiMessages)
          val uiChanged = mergedUi.length != localUi.length
          (if uiChanged then saveUiMessagesUnlocked(sessionId, mergedUi, shadowDelta = mergedUi.drop(localUi.length))
           else IO.unit).as((mergedUi, uiChanged))
        }
      })
      (mergedUi, uiChanged) = uiResult
      changed = mergedMsgs.length != localMsgs.length || uiChanged
      _ <-
        if changed then
          for
            _ <- saveSessionMessages(sessionId, mergedMsgs)
            _ <- indexRef.update { case (activeId, sessions, folders) =>
              val now = System.currentTimeMillis()
              val updated = sessions.map(s => if s.id == sessionId then s.copy(updatedAt = now) else s)
              (activeId, updated, folders)
            }
            aid <- getActiveId
            _ <- if aid == sessionId then activeMessagesRef.set(mergedMsgs) else IO.unit
          yield ()
        else IO.unit
    yield MergeResult(mergedMsgs, mergedUi, changed)

  // ============================================================
  // UI Messages (frontend rendering history)
  // ============================================================

  private def uiFile(id: String): os.Path = sessionsDir / s"$id.ui.json"
  private def uiIdxFile(id: String): os.Path = sessionsDir / s"$id.ui.idx"

  /** Current monotonic cache revision for `sessionId` (0 if never cached/mutated). */
  def uiCacheRevision(sessionId: String): IO[Long] =
    uiCacheState.get.map(_.revisionOf(sessionId))

  /** Current (windowVersion, trimVersion) for `sessionId`. */
  def uiHistoryVersions(sessionId: String): IO[(Long, Long)] =
    uiCacheState.get.map(st => (st.revisionOf(sessionId), st.trimVersionOf(sessionId)))

  private def hasQuarantinedUiFile(id: String): Boolean =
    val prefix = s"$id.ui.json.corrupt-"
    os.exists(sessionsDir) && scala.util.Try(os.list(sessionsDir).exists(_.last.startsWith(prefix))).getOrElse(false)

  private def loadUiMessages(id: String): IO[List[UiMessage]] =
    loadUiMessagesInternal(id, strict = false)

  private def loadUiMessagesStrict(id: String): IO[List[UiMessage]] =
    loadUiMessagesInternal(id, strict = true)

  private def loadUiMessagesInternal(id: String, strict: Boolean): IO[List[UiMessage]] =
    // Read-hit touch runs inside the same atomic modify (LRU reorder); a miss
    // leaves the order untouched.
    uiCacheState
      .modify { st =>
        val touched = st.touch(id)
        (touched, (touched.get(id), touched.isUnconfirmedCorrupt(id)))
      }
      .flatMap {
        case (Some(cached), _) => IO.pure(cached)
        case (None, true) if strict =>
          IO.raiseError(
            SessionStore.HistoryReadUnconfirmedException(id, "corrupt ui.json quarantined without shadow recovery")
          )
        case (None, _) =>
          cats.effect.Deferred[IO, Either[Throwable, List[UiMessage]]].flatMap { fresh =>
            inFlightUiLoads
              .modify { m =>
                m.get(id) match
                  case Some(existing) => (m, Left(existing))
                  case None => (m.updated(id, fresh), Right(fresh))
              }
              .flatMap {
                case Left(existing) =>
                  existing.get.rethrow.flatMap { msgs =>
                    if strict && msgs.isEmpty then
                      uiCacheState.get.flatMap { st =>
                        if st.isUnconfirmedCorrupt(id) then
                          IO.raiseError(
                            SessionStore.HistoryReadUnconfirmedException(
                              id,
                              "corrupt ui.json quarantined without shadow recovery"
                            )
                          )
                        else IO.pure(msgs)
                      }
                    else IO.pure(msgs)
                  }
                case Right(leader) =>
                  loadUiMessagesFromDisk(id, strict).attempt
                    .flatTap(res => leader.complete(res).void)
                    .guarantee(inFlightUiLoads.update(_ - id))
                    .rethrow
              }
          }
      }

  private def loadUiMessagesFromDisk(id: String, strict: Boolean): IO[List[UiMessage]] =
    // db 接线收编（D-5 R1 病灶本体，实测 :1480 形）：旧形
    // `decode.getOrElse(Nil)` ⇒ 坏档折空 → 回填缓存 → debounce 整档覆盖
    // = 渲染史永久销毁。三态化：坏档先隔离（字节保全，坏≠无）；隔离后
    // 若有 db 影子面（C8）⇒ 从影子恢复（销毁改判为可恢复）；无影子/读失败 ⇒
    // 对历史分页严禁伪装成真空，必须显式报错。
    IO.blocking {
      val f = uiFile(id)
      if !os.exists(f) then
        if strict && hasQuarantinedUiFile(id) then
          Left(
            Some(SessionStore.HistoryReadUnconfirmedException(id, "ui.json missing with quarantined corrupt evidence"))
          )
        else Right((Nil, true))
      else
        scala.util.Try(os.read(f)) match
          case scala.util.Failure(readErr) =>
            if strict then
              Left(Some(SessionStore.HistoryReadUnconfirmedException(id, s"read failed: ${readErr.getMessage}")))
            else
              quarantineEvidence(f, s"ui-messages $id", s"read: ${readErr.getMessage}")
              Left(None)
          case scala.util.Success(raw) =>
            decode[List[UiMessage]](raw) match
              case Right(msgs) => Right((msgs, true))
              case Left(err) =>
                quarantineEvidence(f, s"ui-messages $id", s"decode: ${err.getMessage}")
                Left(None) // Corrupt（已隔离）：走影子恢复腿
    }.flatMap {
      case Right((msgs, cacheable)) =>
        (if cacheable then uiCacheState.update(_.clearUnconfirmedCorrupt(id)) *> updateUiCache(id, msgs, dirty = false)
         else IO.unit).as(msgs)
      case Left(Some(readErr)) =>
        uiCacheState.update(_.markUnconfirmedCorrupt(id)) *> IO.raiseError(readErr)
      case Left(None) =>
        uiShadowStrict(id).flatMap {
          case Right(Some(recovered)) =>
            uiCacheState.update(_.clearUnconfirmedCorrupt(id)) *>
              updateUiCache(id, recovered, dirty = false).as(recovered)
          case Right(None) =>
            uiCacheState.update(_.markUnconfirmedCorrupt(id)) *>
              (if strict then
                 IO.raiseError(
                   SessionStore
                     .HistoryReadUnconfirmedException(id, "corrupt ui.json quarantined and no db shadow available")
                 )
               else IO.pure(Nil))
          case Left(shadowErr) =>
            uiCacheState.update(_.markUnconfirmedCorrupt(id)) *>
              (if strict then
                 IO.raiseError(
                   SessionStore.HistoryReadUnconfirmedException(
                     id,
                     s"corrupt ui.json and shadow recovery failed: ${shadowErr.getMessage}"
                   )
                 )
               else IO.pure(Nil))
        }
    }

  /**
   * Update the in-memory cache only (no disk write). Insert + LRU eviction run
   * in ONE atomic modify. `dirty = true` (append-flavored callers) pins the
   * entry against eviction until the debounced flush captures its value;
   * `dirty = false` (disk-fresh values: load backfill, saveUiMessages) leaves
   * the entry evictable immediately.
   */
  private def updateUiCache(id: String, msgs: List[UiMessage], dirty: Boolean): IO[Unit] =
    uiCacheState
      .modify(_.put(id, msgs, dirty, uiCacheMaxEntries, uiCacheMaxBytes))
      .flatMap { ev =>
        if ev.evictedIds.isEmpty then IO.unit
        else
          logger.info(
            s"UI cache eviction: dropped ${ev.evictedIds.size} " +
              s"${if ev.evictedIds.size == 1 then "entry" else "entries"} " +
              s"(gate: ${ev.gateLabel}; evicted: ${ev.evictedIds.take(8).mkString(", ")}" +
              s"${if ev.evictedIds.size > 8 then ", ..." else ""}; " +
              s"remaining: ${ev.remainingEntries} entries, ~${ev.remainingBytes / (1024L * 1024L)}MB estimated)"
          )
      }

  /**
   * Write messages to disk only (no cache change). Reads current cache via the
   * provided list so callers control what gets persisted.
   */
  private def removeUiIdxQuietly(id: String): IO[Unit] =
    IO.blocking {
      val idx = uiIdxFile(id)
      if os.exists(idx) then os.remove(idx)
    }.handleErrorWith(_ => IO.unit)

  private def writeUiMessagesToDisk(id: String, msgs: List[UiMessage]): IO[Unit] =
    // db 接线第一阶（C8）：单点写穿影子（saveUiMessages 直写路与 scheduleFlush
    // debounce 路都过这里）。消费裁剪前入队的增量帧 ⇒ 真正 append-only；db 故障 WARN 不拦主写。
    AtomicJson.writeDurable(uiFile(id), msgs.asJson.noSpaces) *> removeUiIdxQuietly(id) *> shadowUiAppend(id)

  /**
   * Eager cache update + immediate disk write. Used by paths that need the
   * write durable right away (fork, cloud sync, startup migration). The
   * debounced append path uses `updateUiCache` + `scheduleFlush` instead.
   */
  private def saveUiMessagesUnlocked(
    id: String,
    msgs: List[UiMessage],
    shadowDelta: List[UiMessage] = Nil
  ): IO[Unit] =
    val enqueueShadow =
      if dbHandle.isDefined && shadowDelta.nonEmpty then
        pendingUiShadow.update(m => m.updated(id, m.getOrElse(id, Nil) ++ shadowDelta))
      else IO.unit
    (enqueueShadow *> writeUiMessagesToDisk(id, msgs) *> updateUiCache(id, msgs, dirty = false) *>
      uiCacheState.update(_.clearDirty(id))).uncancelable

  private def saveUiMessages(id: String, msgs: List[UiMessage], shadowDelta: List[UiMessage] = Nil): IO[Unit] =
    getAppendSemaphore(id).flatMap(_.permit.use(_ => saveUiMessagesUnlocked(id, msgs, shadowDelta)))

  // Per-session semaphore to serialize appendUiMessages (prevents TOCTOU race)
  private val appendSemaphores: Ref[IO, Map[String, Semaphore[IO]]] =
    Ref.unsafe[IO, Map[String, Semaphore[IO]]](Map.empty)

  private[core] var beforeUiLockInstall: String => IO[Unit] = _ => IO.unit
  private[core] var beforeUiFlushWrite: String => IO[Unit] = _ => IO.unit

  private def getAppendSemaphore(sessionId: String): IO[Semaphore[IO]] =
    appendSemaphores.get.flatMap(_.get(sessionId) match
      case Some(sem) => IO.pure(sem)
      case None =>
        Semaphore[IO](1).flatMap { fresh =>
          beforeUiLockInstall(sessionId) *> appendSemaphores.modify { all =>
            all.get(sessionId) match
              case Some(existing) => (all, existing)
              case None => (all.updated(sessionId, fresh), fresh)
          }
        })

  /**
   * Cap oversized tool `content` before persisting to `.ui.json`.
   *
   * Card tool output (prefixed with `___*_HTML___` / `___*_JSON___`) is returned
   * untouched — the frontend parses the trailing JSON as a whole and would render
   * raw marker text if it were cut. All other tool content above
   * `MaxStoredToolContentChars` is truncated to a preview with a tail marker so
   * the user can see the output was shortened. Non-Tool messages pass through.
   *
   * The full output remains available to the LLM via `ToolResultGuard`'s own
   * persistence (`~/.nebflow/tool-results/`); this only bounds the UI replay file.
   */
  private def sanitizeForStorage(msgs: List[UiMessage]): List[UiMessage] =
    msgs.map {
      case t: UiMessage.Tool =>
        if isCardContent(t.content) || t.content.length <= SessionStore.MaxStoredToolContentChars then t
        else
          t.copy(content =
            t.content.take(SessionStore.MaxStoredToolContentChars) +
              s"\n\n[...truncated, original output ${t.content.length} chars]"
          )
      case other => other
    }

  /**
   * A tool content string is "card content" if it begins with a card marker.
   * Matches both the current `___CARD_HTML___` and the legacy `___*_JSON___`
   * forms, mirroring the frontend detection in `cardRegistry.js`.
   */
  private def isCardContent(content: String): Boolean =
    content.startsWith("___") && (content.contains("_HTML___") || content.contains("_JSON___"))

  /**
   * Append UI messages to a session. Creates the file if it doesn't exist.
   *
   * The cache is updated eagerly so `getHistoryPage` sees the new messages
   * immediately (frontend reads go through the cache). The disk write is
   * debounced via `scheduleFlush` so a burst of streaming events (toolEnd,
   * done, system, ...) coalesces into a single full-file rewrite instead of
   * one rewrite per event. Call `flushPendingUiWrites` at durability points
   * (session switch, delete, shutdown) to force any buffered writes.
   */
  def appendUiMessages(sessionId: String, msgs: List[UiMessage]): IO[Unit] =
    if msgs.isEmpty then IO.unit
    else
      val sanitized = sanitizeForStorage(msgs)
      getAppendSemaphore(sessionId).flatMap { sem =>
        sem.permit.use { _ =>
          // Eager cache update (keeps getHistoryPage coherent), then mark dirty
          // for a debounced disk flush. Trim to the retention cap so the file
          // (and thus the cold-read decode cost) stays bounded as a session
          // grows long.
          loadUiMessages(sessionId).flatMap { existing =>
            val totalBeforeTrim = existing.size + sanitized.size
            val combined = trimUiMessages(existing ++ sanitized)
            val trimmed = combined.size < totalBeforeTrim
            val enqueueShadow =
              if dbHandle.isDefined then
                pendingUiShadow.update(m => m.updated(sessionId, m.getOrElse(sessionId, Nil) ++ sanitized))
              else IO.unit
            // Eager cache update (keeps getHistoryPage coherent) marks the entry
            // dirty in the SAME atomic modify — that flag is also the eviction
            // pin, so the unflushed value can't be dropped before it lands on
            // disk. Then arm the debounced flush.
            enqueueShadow *>
              uiCacheState.update(st =>
                val cleared = st.clearUnconfirmedCorrupt(sessionId)
                if trimmed then cleared.bumpTrimVersion(sessionId) else cleared
              ) *>
              updateUiCache(sessionId, combined, dirty = true)
          }
        }
      } *> scheduleFlush

  override def updateMcpCardUiMessage(
    sessionId: String,
    requestId: String,
    updater: UiMessage.McpCard => UiMessage.McpCard
  ): IO[Boolean] =
    getAppendSemaphore(sessionId)
      .flatMap { sem =>
        sem.permit.use { _ =>
          loadUiMessages(sessionId).flatMap { existing =>
            val idx = existing.lastIndexWhere {
              case c: UiMessage.McpCard => c.requestId == requestId
              case _ => false
            }
            if idx < 0 then IO.pure(false)
            else
              existing(idx) match
                case cardMsg: UiMessage.McpCard =>
                  val updated = existing.updated(idx, updater(cardMsg))
                  updateUiCache(sessionId, updated, dirty = true).as(true)
                case _ => IO.pure(false)
          }
        }
      }
      .flatTap(changed => if changed then flushPendingUiWrites else IO.unit)

  override def updateToolUiMessage(
    sessionId: String,
    matcher: UiMessage.Tool => Boolean,
    updater: UiMessage.Tool => UiMessage.Tool
  ): IO[Boolean] =
    getAppendSemaphore(sessionId)
      .flatMap { sem =>
        sem.permit.use { _ =>
          loadUiMessages(sessionId).flatMap { existing =>
            val idx = existing.lastIndexWhere {
              case t: UiMessage.Tool => matcher(t)
              case _ => false
            }
            if idx < 0 then IO.pure(false)
            else
              existing(idx) match
                case toolMsg: UiMessage.Tool =>
                  val updated = existing.updated(idx, updater(toolMsg))
                  updateUiCache(sessionId, updated, dirty = true).as(true)
                case _ => IO.pure(false)
          }
        }
      }
      .flatTap(changed => if changed then flushPendingUiWrites else IO.unit)

  /**
   * Backfill `durationMs`, `model`, and `timestamp` onto the last saved Ai message.
   *
   * In multi-round tool conversations, intermediate text segments are flushed
   * by `flushText()` (which saves Ai without meta). When `done` fires with an
   * empty text buffer, the computed duration has nowhere to go. This method
   * finds the last Ai message in the cache and updates its meta fields.
   *
   * replay-terminal 批（2026-10-28，案一「A 根治」）：`markTerminal=true` 时同一
   * 回填批把 `terminal=Some(true)` 盖到该行（绝不**清除**既有标记——二次回填只
   * 加不减）。调用面纪律：唯一传 true 的是 `WebSocketRoutes` 的 `done`/`agentDone`
   * 轮终态落盘点；其余（无）调用保持缺省 false ⇒ 形态不变。
   */
  def updateLastAiMeta(
    sessionId: String,
    durationMs: Option[Long],
    model: Option[String],
    timestamp: Long,
    markTerminal: Boolean = false
  ): IO[Unit] =
    getAppendSemaphore(sessionId).flatMap { sem =>
      sem.permit.use { _ =>
        loadUiMessages(sessionId).flatMap { existing =>
          existing.lastIndexWhere {
            case _: UiMessage.Ai => true
            case _ => false
          } match
            case -1 => IO.unit
            case idx =>
              val (before, rest) = existing.splitAt(idx)
              rest.headOption match
                case Some(ai: UiMessage.Ai) =>
                  val updatedAi = ai.copy(
                    durationMs = durationMs,
                    model = model,
                    timestamp = timestamp,
                    terminal = if markTerminal then Some(true) else ai.terminal
                  )
                  val updated = before ++ (updatedAi :: rest.tail)
                  updateUiCache(sessionId, updated, dirty = true)
                case _ => IO.unit
        }
      }
    } *> scheduleFlush

  /**
   * 轮终态落点·段感知版（卫生批 2026-10-28，回放批 §5 残余①根治）：在「done/agentDone
   * 时 text/thinking 缓冲皆空」的回填分支取代全局 `updateLastAiMeta` ——
   *
   *  ① **段内有 ai 行**（中间 text 已被 roundComplete/toolStart flush）→ 回填
   *     durationMs/model/timestamp + terminal=true（与旧全局版同语义，但只认
   *     「最后一条 user 行之后」的行——不再碰上一轮的行）；
   *  ② **段内零 ai 行**（退化全工具轮，如 Mail 单卡委托轮）→ 把 terminal=true 盖到
   *     段内最后一行 **Tool** 行（等价终态面——回放折叠判据读同一
   *     data-nf-turn-terminal；durationMs/model 无载体，徽章段缺省照样成立）；
   *  ③ 段内既无 ai 行也无 tool 行（空轮）→ 不动任何行。旧全局版此处会把新时值
   *     盖到**上一轮**末条 Ai 行（越段改写——正是要消灭的行为）。
   *
   * 段边界 = 最后一条 `UiMessage.User` 行之后（与前端 turnGroup 的分段口径一致）；
   * 无任何 user 行时整份历史视为一段（首个会话轮）。terminal 只加不减（二次回填
   * 不清除既有标记，`updateLastAiMeta` 同纪律）。调用面 = `WebSocketRoutes` 的
   * `done`/`agentDone` 空缓冲分支（唯二）。
   */
  def markRoundTerminal(sessionId: String, durationMs: Option[Long], model: Option[String], timestamp: Long): IO[Unit] =
    getAppendSemaphore(sessionId).flatMap { sem =>
      sem.permit.use { _ =>
        loadUiMessages(sessionId).flatMap { existing =>
          val segStart = existing.lastIndexWhere {
            case _: UiMessage.User => true
            case _ => false
          } + 1
          val seg = existing.drop(segStart)
          val aiIdx = seg.lastIndexWhere {
            case _: UiMessage.Ai => true
            case _ => false
          }
          val toolIdx = seg.lastIndexWhere {
            case _: UiMessage.Tool => true
            case _ => false
          }
          val targetIdx = if aiIdx >= 0 then aiIdx else toolIdx
          if targetIdx < 0 then IO.unit
          else
            val absIdx = segStart + targetIdx
            val updated = existing.updated(
              absIdx,
              existing(absIdx) match
                case ai: UiMessage.Ai =>
                  ai.copy(durationMs = durationMs, model = model, timestamp = timestamp, terminal = Some(true))
                case t: UiMessage.Tool => t.copy(terminal = Some(true))
                case other => other
            )
            updateUiCache(sessionId, updated, dirty = true)
        }
      }
    } *> scheduleFlush

  /**
   * Keep only the newest `MaxStoredUiMessages`. The LLM's full history is
   * unaffected (it lives in `<id>.json`); this only bounds the UI replay file.
   * Returning the same list when under the cap avoids an allocation.
   */
  private def trimUiMessages(msgs: List[UiMessage]): List[UiMessage] =
    if msgs.length <= SessionStore.MaxStoredUiMessages then msgs
    else msgs.takeRight(SessionStore.MaxStoredUiMessages)

  /**
   * Scheduled flush fiber ref. Holds the single pending debounce timer so a
   * burst of appends resets the timer instead of stacking many writes.
   */
  private val flushFiber: Ref[IO, Option[cats.effect.kernel.Fiber[IO, Throwable, Unit]]] =
    Ref.unsafe[IO, Option[cats.effect.kernel.Fiber[IO, Throwable, Unit]]](None)

  /**
   * Schedule a debounced flush `flushDelayMs` from now. Each call cancels any
   * pending timer and starts a fresh one, so a steady stream of appends keeps
   * deferring the write until activity settles. The flush re-checks the dirty
   * set when it fires and reschedules if more landed during the window — this
   * closes the race between an append marking a session dirty and the timer
   * draining it.
   */
  private def scheduleFlush: IO[Unit] =
    flushFiber.get.flatMap {
      case Some(prev) => prev.cancel *> startTimer
      case None => startTimer
    }

  private def startTimer: IO[Unit] =
    (IO.sleep(flushDelayMs.millis) *> runFlush()).start.flatMap(fiber => flushFiber.set(Some(fiber)))

  /**
   * Flush one dirty session to disk, then clear its dirty flag (which is also
   * the LRU eviction pin). The pop and the cache read happen in ONE atomic
   * modify, so the flushed value is captured at pop time — an eviction racing
   * between "unpinned" and "read" can never strand the write. Returns the
   * sessionId flushed (or empty if none).
   */
  private def flushOneDirty: IO[Option[String]] =
    uiCacheState.get.flatMap(_.dirty.headOption match
      case None => IO.pure(None)
      case Some(sid) =>
        getAppendSemaphore(sid)
          .flatMap(_.permit.use { _ =>
            uiCacheState
              .modify { st =>
                if st.dirty.contains(sid) then (st, st.get(sid)) else (st, None)
              }
              .flatMap {
                case Some(msgs) =>
                  (beforeUiFlushWrite(sid) *> writeUiMessagesToDisk(sid, msgs)).uncancelable *>
                    uiCacheState.update(_.clearDirty(sid))
                case None => IO.unit
              }
          })
          .as(Some(sid)))

  /**
   * Recursively drain every dirty session to disk. Errors are logged and the
   * drain continues so one bad session can't strand the others.
   */
  private def drainDirty: IO[Unit] =
    flushOneDirty
      .flatMap {
        case Some(_) => drainDirty // keep draining until empty
        case None => IO.unit
      }
      .handleErrorWith(e => logger.warn(s"UI flush failed: ${e.getMessage}"))

  /**
   * Drain, clear the pending-fiber slot, then re-check: if new appends marked
   * sessions dirty during the drain, schedule another flush rather than
   * leaving them stranded.
   */
  private def runFlush(): IO[Unit] =
    flushFiber.set(None) *> drainDirty *> uiCacheState.get.flatMap { st =>
      if st.dirty.nonEmpty then scheduleFlush else IO.unit
    }

  /**
   * Drain all dirty sessions to disk. Call at durability points (session
   * switch, delete, shutdown). Synchronous: returns after disk write.
   */
  def flushPendingUiWrites: IO[Unit] = drainDirty

  // ============================================================
  // Debounced LLM message flush (mirrors the UI flush pattern)
  // ============================================================

  private def scheduleMsgFlush: IO[Unit] =
    msgFlushFiber.get.flatMap {
      case Some(prev) => prev.cancel *> startMsgTimer
      case None => startMsgTimer
    }

  private def startMsgTimer: IO[Unit] =
    (IO.sleep(msgFlushDelayMs.millis) *> runMsgFlush()).start.flatMap(fiber => msgFlushFiber.set(Some(fiber)))

  private def flushOneDirtyMsg: IO[Option[String]] =
    messageWriteGate.flatMap(_.permit.use { _ =>
      dirtyMsgSessions
        .modify { set =>
          set.headOption match
            case Some(sid) => (set - sid, Some(sid))
            case None => (set, None)
        }
        .flatMap {
          case Some(sid) =>
            pendingMsgs.get.flatMap { msgs =>
              (beforeDirtyMessageWrite(sid) *>
                withLegacyWrite(sid)(saveSessionMessagesLocked(sid, msgs.getOrElse(sid, Nil))).as(Some(sid)))
                .handleErrorWith(e => dirtyMsgSessions.update(_ + sid) *> IO.raiseError(e))
            }
          case None => IO.pure(None)
        }
    })

  private def drainDirtyMsgs: IO[Unit] =
    flushOneDirtyMsg
      .flatMap {
        case Some(_) => drainDirtyMsgs
        case None => IO.unit
      }

  private def runMsgFlush(): IO[Unit] =
    msgFlushFiber.set(None) *>
      drainDirtyMsgs.handleErrorWith(e => logger.warn(s"Message flush failed: ${e.getMessage}")) *>
      dirtyMsgSessions.get.flatMap { remaining =>
        if remaining.nonEmpty then scheduleMsgFlush else IO.unit
      }

  /** Flush all pending message writes to disk. Call at durability points (session switch, shutdown). */
  def flushPendingMessages: IO[Unit] = drainDirtyMsgs

  /** External UI history is a read-only projection of the authoritative transcript. */
  private def loadHistoryMessages(sessionId: String): IO[List[UiMessage]] =
    loadHistoryMessagesInternal(sessionId, strict = false)

  private def loadHistoryMessagesStrict(sessionId: String): IO[List[UiMessage]] =
    loadHistoryMessagesInternal(sessionId, strict = true)

  private def loadHistoryMessagesInternal(sessionId: String, strict: Boolean): IO[List[UiMessage]] =
    if sessionId.startsWith(nebflow.core.executor.ExternalSessionRunner.SessionPrefix) then
      loadMessagesForSession(sessionId).map(_.map { message =>
        message.role match
          case MessageRole.User =>
            UiMessage.User(
              message.textContent,
              injected = message.source.isDefined,
              timestamp = message.timestamp,
              source = message.source
            )
          case MessageRole.Assistant => UiMessage.Ai(message.textContent, timestamp = message.timestamp)
          case MessageRole.System => UiMessage.System(message.textContent)
      })
    else if strict then loadUiMessagesStrict(sessionId)
    else loadUiMessages(sessionId)

  /**
   * Get a page of UI messages for a session.
   * Returns (messages_in_order, totalCount).
   * Use offset/limit for forward pagination from oldest.
   * For "load latest", pass offset = max(0, total - limit).
   */
  def getUiMessages(sessionId: String, offset: Int, limit: Int): IO[(List[UiMessage], Int)] =
    loadHistoryMessages(sessionId).map { all =>
      val total = all.size
      val start = if offset < 0 then math.max(0, total - limit) else Math.min(offset, total)
      // limit <= 0 means "no limit" — return everything from the offset.
      val end = if limit <= 0 then total else Math.min(start + limit, total)
      (all.slice(start, end), total)
    }

  /**
   * Fast byte-level JSON array scanner: counts total top-level elements and
   * extracts the byte ranges of the last `limit` elements without building a
   * full Circe AST or decoding older messages. Returns `None` on malformed JSON
   * so callers fall back to full `loadUiMessages` (with quarantine + shadow).
   */
  private[nebflow] def scanJsonArrayTailRanges(bytes: Array[Byte], limit: Int): Option[(Array[(Int, Int)], Int)] =
    val len = bytes.length
    var i = 0
    inline def isWs(b: Byte): Boolean = b == ' ' || b == '\n' || b == '\r' || b == '\t'
    while i < len && isWs(bytes(i)) do i += 1
    if i >= len || bytes(i) != '[' then None
    else
      i += 1
      while i < len && isWs(bytes(i)) do i += 1
      if i >= len then None
      else if bytes(i) == ']' then
        i += 1
        while i < len && isWs(bytes(i)) do i += 1
        if i == len then Some((Array.empty[(Int, Int)], 0)) else None
      else
        val cap = math.max(0, limit)
        val ringStart = if cap > 0 then new Array[Int](cap) else Array.emptyIntArray
        val ringEnd = if cap > 0 then new Array[Int](cap) else Array.emptyIntArray
        var total = 0
        var invalid = false
        var done = false
        while !done && !invalid do
          while i < len && isWs(bytes(i)) do i += 1
          if i >= len then invalid = true
          else
            val elemStart = i
            var depth = 0
            var inString = false
            var escaped = false
            var elemDone = false
            while i < len && !elemDone && !invalid do
              val b = bytes(i)
              if inString then
                if escaped then escaped = false
                else if b == '\\' then escaped = true
                else if b == '"' then inString = false
                i += 1
              else if b == '"' then
                inString = true
                i += 1
              else if b == '{' || b == '[' then
                depth += 1
                i += 1
              else if b == '}' || b == ']' then
                if depth == 0 then
                  if b == ']' then elemDone = true
                  else invalid = true
                else
                  depth -= 1
                  i += 1
              else if b == ',' && depth == 0 then elemDone = true
              else i += 1
            if !elemDone then invalid = true
            else
              var elemEnd = i
              while elemEnd > elemStart && isWs(bytes(elemEnd - 1)) do elemEnd -= 1
              if elemEnd <= elemStart then invalid = true
              else
                if cap > 0 then
                  val slot = total % cap
                  ringStart(slot) = elemStart
                  ringEnd(slot) = elemEnd
                total += 1
                if i >= len then invalid = true
                else if bytes(i) == ',' then i += 1
                else if bytes(i) == ']' then
                  i += 1
                  while i < len && isWs(bytes(i)) do i += 1
                  if i == len then done = true
                  else invalid = true
                else invalid = true
        if invalid then None
        else if cap == 0 then Some((Array.empty[(Int, Int)], total))
        else
          val count = math.min(total, cap)
          val out = new Array[(Int, Int)](count)
          val startSlot = if total > cap then total % cap else 0
          var k = 0
          while k < count do
            val idx = (startSlot + k) % cap
            out(k) = (ringStart(idx), ringEnd(idx))
            k += 1
          Some((out, total))

  private val UiSidecarMagic: Int = 0x4e464958
  private val UiSidecarVersion: Int = 1

  /**
   * Streaming JSON array element-offset scanner: reads `path` in 64KB chunks
   * without loading the entire file into a single byte array.
   */
  private[nebflow] def scanJsonArrayAllRangesStream(
    path: java.nio.file.Path
  ): Option[(Array[Long], Array[Long], Int)] =
    val in = new java.io.BufferedInputStream(java.nio.file.Files.newInputStream(path), 65536)
    try
      val buf = new Array[Byte](65536)
      var bufLen = 0
      var bufPos = 0
      var fileOffset = 0L

      def refill(): Boolean =
        bufLen = in.read(buf)
        bufPos = 0
        bufLen > 0

      def nextByte(): Int =
        if bufPos >= bufLen && !refill() then -1
        else
          val b = buf(bufPos) & 0xff
          bufPos += 1
          fileOffset += 1L
          b

      inline def isWs(b: Int): Boolean = b == ' ' || b == '\n' || b == '\r' || b == '\t'

      var cap = 256
      var starts = new Array[Long](cap)
      var ends = new Array[Long](cap)
      var total = 0

      def appendRange(s: Long, e: Long): Unit =
        if total == cap then
          cap *= 2
          starts = java.util.Arrays.copyOf(starts, cap)
          ends = java.util.Arrays.copyOf(ends, cap)
        starts(total) = s
        ends(total) = e
        total += 1

      var b = nextByte()
      while b >= 0 && isWs(b) do b = nextByte()
      if b != '[' then None
      else
        b = nextByte()
        while b >= 0 && isWs(b) do b = nextByte()
        if b < 0 then None
        else if b == ']' then
          b = nextByte()
          while b >= 0 && isWs(b) do b = nextByte()
          if b < 0 then Some((starts, ends, 0)) else None
        else
          var invalid = false
          var done = false
          while !done && !invalid do
            while b >= 0 && isWs(b) do b = nextByte()
            if b < 0 then invalid = true
            else
              val elemStart = fileOffset - 1L
              var depth = 0
              var inString = false
              var escaped = false
              var elemDone = false
              var lastNonWs = elemStart
              if !isWs(b) then lastNonWs = fileOffset
              while b >= 0 && !elemDone && !invalid do
                if inString then
                  if escaped then escaped = false
                  else if b == '\\' then escaped = true
                  else if b == '"' then inString = false
                  lastNonWs = fileOffset
                  b = nextByte()
                else if b == '"' then
                  inString = true
                  lastNonWs = fileOffset
                  b = nextByte()
                else if b == '{' || b == '[' then
                  depth += 1
                  lastNonWs = fileOffset
                  b = nextByte()
                else if b == '}' || b == ']' then
                  if depth == 0 then
                    if b == ']' then elemDone = true
                    else invalid = true
                  else
                    depth -= 1
                    lastNonWs = fileOffset
                    b = nextByte()
                else if b == ',' && depth == 0 then elemDone = true
                else
                  if !isWs(b) then lastNonWs = fileOffset
                  b = nextByte()
              if !elemDone then invalid = true
              else
                val elemEnd = lastNonWs
                if elemEnd <= elemStart then invalid = true
                else
                  appendRange(elemStart, elemEnd)
                  if b == ',' then b = nextByte()
                  else if b == ']' then
                    b = nextByte()
                    while b >= 0 && isWs(b) do b = nextByte()
                    if b < 0 then done = true
                    else invalid = true
                  else invalid = true
          if invalid then None else Some((starts, ends, total))
    finally in.close()

  private def readValidUiSidecar(
    idxPath: java.nio.file.Path,
    expectedSize: Long,
    expectedMtime: Long
  ): Option[(Array[Long], Array[Long], Int)] =
    if !java.nio.file.Files.isRegularFile(idxPath) then None
    else
      scala.util
        .Try {
          val raw = java.nio.file.Files.readAllBytes(idxPath)
          if raw.length < 28 then None
          else
            val bb = java.nio.ByteBuffer.wrap(raw)
            val magic = bb.getInt()
            val ver = bb.getInt()
            val fSize = bb.getLong()
            val fMtime = bb.getLong()
            val count = bb.getInt()
            if magic != UiSidecarMagic || ver != UiSidecarVersion ||
              fSize != expectedSize || fMtime != expectedMtime ||
              count < 0 || raw.length != 28 + count * 16
            then None
            else
              val starts = new Array[Long](count)
              val ends = new Array[Long](count)
              var i = 0
              while i < count do
                starts(i) = bb.getLong()
                ends(i) = bb.getLong()
                i += 1
              Some((starts, ends, count))
        }
        .toOption
        .flatten

  private def writeUiSidecarBestEffort(
    idxPath: java.nio.file.Path,
    fileSize: Long,
    fileMtime: Long,
    starts: Array[Long],
    ends: Array[Long],
    count: Int
  ): Unit =
    scala.util
      .Try {
        val bb = java.nio.ByteBuffer.allocate(28 + count * 16)
        bb.putInt(UiSidecarMagic)
        bb.putInt(UiSidecarVersion)
        bb.putLong(fileSize)
        bb.putLong(fileMtime)
        bb.putInt(count)
        var i = 0
        while i < count do
          bb.putLong(starts(i))
          bb.putLong(ends(i))
          i += 1
        val tmp =
          idxPath.resolveSibling(idxPath.getFileName.toString + s".tmp-${java.util.UUID.randomUUID().toString.take(8)}")
        java.nio.file.Files.write(tmp, bb.array())
        java.nio.file.Files.move(
          tmp,
          idxPath,
          java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE
        )
      }
      .recover { case _ => () }

  private def loadUiPageFromSidecar(
    id: String,
    limit: Int,
    beforeIndex: Option[Int],
    maxBytes: Option[Int]
  ): IO[(List[UiMessage], Int, Int, Boolean)] =
    uiCacheState.get.flatMap { st =>
      if st.isUnconfirmedCorrupt(id) then
        IO.raiseError(
          SessionStore.HistoryReadUnconfirmedException(id, "corrupt ui.json quarantined without shadow recovery")
        )
      else
        IO.blocking {
          val f = uiFile(id)
          if !os.exists(f) then
            if hasQuarantinedUiFile(id) then
              Left(
                SessionStore.HistoryReadUnconfirmedException(id, "ui.json missing with quarantined corrupt evidence")
              )
            else Right(Some((Nil, 0, 0, false)))
          else
            scala.util.Try {
              val nioPath = f.toNIO
              val attrs =
                java.nio.file.Files.readAttributes(nioPath, classOf[java.nio.file.attribute.BasicFileAttributes])
              val fSize = attrs.size()
              val fMtime = attrs.lastModifiedTime().toMillis
              val idxPath = uiIdxFile(id).toNIO
              val rangesOpt = readValidUiSidecar(idxPath, fSize, fMtime).orElse {
                scanJsonArrayAllRangesStream(nioPath).map { case (starts, ends, count) =>
                  writeUiSidecarBestEffort(idxPath, fSize, fMtime, starts, ends, count)
                  (starts, ends, count)
                }
              }
              rangesOpt.flatMap { case (starts, ends, total) =>
                val safeLimit = Math.max(0, limit)
                val (rawOffset, rawEnd) = beforeIndex match
                  case None =>
                    val off = Math.max(0, total - safeLimit)
                    (off, total)
                  case Some(before) =>
                    val clamped = Math.max(0, Math.min(before, total))
                    val off = Math.max(0, clamped - safeLimit)
                    (off, clamped)
                if rawEnd <= rawOffset then Some((Nil, total, rawOffset, rawOffset > 0))
                else
                  val ch = java.nio.channels.FileChannel.open(nioPath, java.nio.file.StandardOpenOption.READ)
                  try
                    import io.circe.syntax.*
                    val cap = maxBytes.filter(_ > 0)
                    var bytes = 0
                    var i = rawEnd - 1
                    var keepFrom = rawEnd
                    var stop = false
                    var ok = true
                    var acc = List.empty[UiMessage]
                    while i >= rawOffset && !stop && ok do
                      val len = (ends(i) - starts(i)).toInt
                      if len <= 0 then ok = false
                      else
                        val rawBuf = new Array[Byte](len)
                        val bb = java.nio.ByteBuffer.wrap(rawBuf)
                        var pos = starts(i)
                        while bb.hasRemaining do
                          val n = ch.read(bb, pos)
                          if n < 0 then throw new java.io.EOFException("unexpected EOF reading ui.json slice")
                          pos += n
                        val sliceStr = new String(rawBuf, java.nio.charset.StandardCharsets.UTF_8)
                        decode[UiMessage](sliceStr) match
                          case Right(msg) =>
                            cap match
                              case Some(c) if (rawEnd - rawOffset) > 1 =>
                                val projected = msg match
                                  case u: UiMessage.User if u.fileChanges.isDefined =>
                                    u.copy(fileChanges =
                                      u.fileChanges.map(nebflow.shared.FileChangesProjection.toLightweightSummary)
                                    )
                                  case other => other
                                val sz =
                                  projected.asJson.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                                if i == rawEnd - 1 || bytes + sz <= c then
                                  bytes += sz
                                  acc = msg :: acc
                                  keepFrom = i
                                  i -= 1
                                else stop = true
                              case _ =>
                                acc = msg :: acc
                                keepFrom = i
                                i -= 1
                          case Left(_) => ok = false
                    if ok then Some((acc, total, keepFrom, keepFrom > 0)) else None
                  finally ch.close()
              }
            } match
              case scala.util.Failure(readErr) =>
                Left(SessionStore.HistoryReadUnconfirmedException(id, s"read failed: ${readErr.getMessage}"))
              case scala.util.Success(res) => Right(res)
        }.flatMap {
          case Left(err) => IO.raiseError(err)
          case Right(Some(page)) =>
            (if beforeIndex.isEmpty && page._2 > 0 then uiCacheState.update(_.ensureRevision(id)) else IO.unit).as(page)
          case Right(None) =>
            loadUiMessagesStrict(id).map { all =>
              val total = all.size
              val safeLimit = Math.max(0, limit)
              val (rawOffset, rawSlice, rawHasMore) = beforeIndex match
                case None =>
                  val offset = Math.max(0, total - safeLimit)
                  (offset, all.slice(offset, total), offset > 0)
                case Some(before) =>
                  val clampedBefore = Math.max(0, Math.min(before, total))
                  val offset = Math.max(0, clampedBefore - safeLimit)
                  val actualLimit = Math.min(safeLimit, clampedBefore)
                  (offset, all.slice(offset, offset + actualLimit), offset > 0)
              trimHistoryPageByBytes(rawSlice, rawOffset, total, rawHasMore, maxBytes)
            }
        }
    }

  private def trimHistoryPageByBytes(
    rawSlice: List[UiMessage],
    rawOffset: Int,
    total: Int,
    rawHasMore: Boolean,
    maxBytes: Option[Int]
  ): (List[UiMessage], Int, Int, Boolean) =
    maxBytes match
      case Some(cap) if cap > 0 && rawSlice.size > 1 =>
        import io.circe.syntax.*
        var bytes = 0
        var keepFrom = rawSlice.size - 1
        var i = rawSlice.size - 1
        var stop = false
        while i >= 0 && !stop do
          val projected = rawSlice(i) match
            case u: UiMessage.User if u.fileChanges.isDefined =>
              u.copy(fileChanges = u.fileChanges.map(nebflow.shared.FileChangesProjection.toLightweightSummary))
            case other => other
          val sz = projected.asJson.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
          if i == rawSlice.size - 1 || bytes + sz <= cap then
            bytes += sz
            keepFrom = i
            i -= 1
          else stop = true
        val finalOffset = rawOffset + keepFrom
        (rawSlice.drop(keepFrom), total, finalOffset, finalOffset > 0)
      case _ =>
        (rawSlice, total, rawOffset, rawHasMore)

  /**
   * Single-read history page: loads UI messages once and computes slice in memory.
   * For uncached initial loads (`beforeIndex = None`), uses fast byte-level tail
   * scanning so large `.ui.json` files do not decode older messages.
   * Returns (messages, total, offset, hasMore).
   * - beforeIndex = None: return the latest `limit` messages (for initial load / session switch).
   * - beforeIndex = Some(n): return up to `limit` messages before index n (for scroll-up pagination).
   */
  def getHistoryPage(
    sessionId: String,
    limit: Int,
    beforeIndex: Option[Int],
    maxBytes: Option[Int] = None
  ): IO[(List[UiMessage], Int, Int, Boolean)] =
    if !sessionId.startsWith(nebflow.core.executor.ExternalSessionRunner.SessionPrefix) then
      uiCacheState
        .modify { st =>
          val touched = st.touch(sessionId)
          (touched, touched.getVec(sessionId))
        }
        .flatMap {
          case Some(vec) =>
            val total = vec.size
            val safeLimit = Math.max(0, limit)
            val (rawOffset, rawSlice, rawHasMore) = beforeIndex match
              case None =>
                val offset = Math.max(0, total - safeLimit)
                (offset, vec.slice(offset, total).toList, offset > 0)
              case Some(before) =>
                val clampedBefore = Math.max(0, Math.min(before, total))
                val offset = Math.max(0, clampedBefore - safeLimit)
                val actualLimit = Math.min(safeLimit, clampedBefore)
                (offset, vec.slice(offset, offset + actualLimit).toList, offset > 0)
            IO.pure(trimHistoryPageByBytes(rawSlice, rawOffset, total, rawHasMore, maxBytes))
          case None =>
            loadUiPageFromSidecar(sessionId, Math.max(0, limit), beforeIndex, maxBytes)
        }
    else
      loadHistoryMessagesStrict(sessionId).map { all =>
        val total = all.size
        val safeLimit = Math.max(0, limit)
        val (rawOffset, rawSlice, rawHasMore) = beforeIndex match
          case None =>
            val offset = Math.max(0, total - safeLimit)
            (offset, all.slice(offset, total), offset > 0)
          case Some(before) =>
            val clampedBefore = Math.max(0, Math.min(before, total))
            val offset = Math.max(0, clampedBefore - safeLimit)
            val actualLimit = Math.min(safeLimit, clampedBefore)
            (offset, all.slice(offset, offset + actualLimit), offset > 0)
        trimHistoryPageByBytes(rawSlice, rawOffset, total, rawHasMore, maxBytes)
      }

  /**
   * Locate the 0-based UI message index matching an anchor (ts / role / textPrefix)
   * so search-hit jumps can fetch a single context page instead of serial 40-page walks.
   */
  def locateUiMessageIndex(
    sessionId: String,
    ts: Option[Long],
    role: Option[String],
    textPrefix: Option[String]
  ): IO[Option[(Int, Int)]] =
    val normPrefix = textPrefix.map(_.trim.take(80)).filter(_.nonEmpty)
    def msgMatches(m: UiMessage, requireTs: Boolean): Boolean =
      val (mRole, mText, mTs) = m match
        case u: UiMessage.User => ("user", u.text, u.timestamp)
        case a: UiMessage.Ai => ("ai", a.text, a.timestamp)
        case s: UiMessage.System => ("system", s.content, 0L)
        case t: UiMessage.Tool => ("tool", s"${t.label} ${t.summary} ${t.content}", 0L)
        case ag: UiMessage.Agent => ("agent", ag.text, ag.timestamp)
        case ask: UiMessage.Ask => ("ask", s"${ask.question} ${ask.answer}", ask.timestamp)
        case ask: UiMessage.AskUser => ("askUser", ask.items.map(_.noSpaces).mkString(" "), 0L)
        case perm: UiMessage.AskPermission => ("askPermission", perm.toolName, 0L)
        case card: UiMessage.McpCard =>
          ("mcpCard", s"${card.toolName} ${card.resultSummary.getOrElse("")}", card.createdAtMs)
      val roleOk = role.forall(r => r == mRole || (r == "assistant" && mRole == "ai"))
      val tsOk = !requireTs || ts.exists(t => t > 0L && mTs == t)
      val textOk = normPrefix.forall(p => mText.contains(p))
      roleOk && tsOk && textOk

    loadHistoryMessagesStrict(sessionId)
      .map { all =>
        val total = all.size
        val idxByTs =
          if ts.exists(_ > 0L) then
            val i = all.lastIndexWhere(m => msgMatches(m, requireTs = true))
            if i >= 0 then Some(i) else None
          else None
        val idx = idxByTs.orElse {
          if normPrefix.isDefined then
            val i = all.lastIndexWhere(m => msgMatches(m, requireTs = false))
            if i >= 0 then Some(i) else None
          else None
        }
        idx.map(i => (i, total))
      }
      .handleErrorWith(_ => IO.pure(None))

  /**
   * Look up a full `fileChanges` payload from disk/cache `.ui.json` for on-demand
   * diff loading (WS frames strip `diffText` by default).
   */
  def findFileChanges(
    sessionId: String,
    nodeId: Option[String] = None,
    generatedAt: Option[Long] = None,
    timestamp: Option[Long] = None
  ): IO[Option[io.circe.Json]] =
    loadHistoryMessages(sessionId).map { all =>
      val candidates = all.reverseIterator.collect {
        case u: UiMessage.User if u.fileChanges.isDefined => (u.timestamp, u.fileChanges.get)
      }.toList
      candidates
        .find { case (ts, fc) =>
          val tsOk = timestamp.forall(_ == ts)
          val nodeOk = nodeId.forall(nid => fc.hcursor.get[String]("nodeId").toOption.contains(nid))
          val genOk = generatedAt.forall(ga => fc.hcursor.get[Long]("generatedAt").toOption.contains(ga))
          tsOk && nodeOk && genOk
        }
        .map(_._2)
    }

  /** Delete UI messages file when session is deleted. Already called from deleteSession. */
  def deleteUiMessages(sessionId: String): IO[Unit] =
    getAppendSemaphore(sessionId).flatMap(_.permit.use { _ =>
      (IO.blocking {
        val f = uiFile(sessionId)
        if os.exists(f) then os.remove(f)
        val idx = uiIdxFile(sessionId)
        if os.exists(idx) then os.remove(idx)
      } *> uiCacheState.modify(st => (st.removeAll(sessionId), ())) *> pendingUiShadow.update(
        _ - sessionId
      )).uncancelable
    })

  /**
   * Remove the last user message from UI history.
   *
   * Called when the user recalls a message: the message is removed from .ui.json
   * so it doesn't reappear on refresh. If the last message is NOT a user message
   * (e.g. AI already replied), does nothing and returns false.
   *
   * Returns true if a message was deleted, false otherwise.
   */
  def deleteLastUserMessage(sessionId: String): IO[Boolean] =
    getAppendSemaphore(sessionId)
      .flatMap { sem =>
        sem.permit.use { _ =>
          loadUiMessages(sessionId).flatMap { msgs =>
            if msgs.isEmpty then IO.pure(false)
            else
              // Find the last User message (skip trailing system/tool messages)
              val lastUserIdx = msgs.lastIndexWhere {
                case _: UiMessage.User => true
                case _ => false
              }
              if lastUserIdx < 0 then IO.pure(false)
              else
                // Only allow recall if there's no AI message AFTER the user message
                // (i.e. the AI hasn't responded yet)
                val hasAiAfter = msgs.indexWhere(
                  {
                    case _: UiMessage.Ai => true
                    case _ => false
                  },
                  lastUserIdx + 1
                ) >= 0
                if hasAiAfter then IO.pure(false)
                else
                  val trimmed = msgs.take(lastUserIdx) ++ msgs.drop(lastUserIdx + 1)
                  uiCacheState.update(_.bumpTrimVersion(sessionId)) *>
                    updateUiCache(sessionId, trimmed, dirty = true).as(true)
              end if
          }
        }
      }
      .flatTap(changed => if changed then scheduleFlush else IO.unit)

end SessionStore
