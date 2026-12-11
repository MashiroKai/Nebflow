package nebflow.core.memory

import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.shared.NebflowLogger

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet}
import java.util.regex.Pattern

/**
 * 结构化记忆库（`<dataRoot>/structured-memory/structured-memory.db`）——账本双库与
 * Memory 合流片 1c：**真建库、单一写入口、最小只读面**。
 *
 * == 为什么不是 memory.db 的又一张表 ==
 * 设计件 `账本双库与Memory地图合流设计` §1.1 第三层要求结构化记忆与对话历史库**物
 * 理分离**：前者是可重算的派生层（提炼产物），后者是唯一事实源（原话）。混一库的
 * 后果是 `stand recall --rebuild` 的 DROP 段会连派生层一起丢，且两类写入争同一
 * 写锁。故本层独立建库、独立目录 `<dataRoot>/structured-memory/`（对齐
 * `search-index/`、`delegate-index/` 的「一服务一目录」先例），**不触碰 memory.db
 * 的任何字节**。
 *
 * == 单一写入路径（可审计单点）==
 * 写只有 [[apply]] 一个入口，签名 `(dataRoot, windowKey, entries)`：
 *   - 本对象内所有 SQL 写入都发生在 [[writeConn]] 包住的**一个事务**里，且只由
 *     [[apply]] 调用；读路径走 [[readConn]]（`SQLiteConfig.setReadOnly(true)`）——
 *     **读连接在物理上写不了**，所以「旁路写入」不是靠纪律，是靠连接能力没有。
 *   - 库文件地址只在本对象内拼装（[[dbPathOf]]），其它模块拿不到写句柄。
 *
 * == 幂等（重放 / 重试 / 多进程三条都成立的理由）==
 * 两级幂等键，都是库级约束而非应用侧记忆：
 *   1. **窗口级** `extraction_windows.window_key`（主键）：同一窗口重放 = 命中已提交
 *      行 ⇒ 返回 [[Outcome.Replayed]]，本次事务零写入。窗口行与条目写入在**同一事务**
 *      内提交/回滚（设计件审核意见 7「写入与水位线推进同一事务」），崩溃后重跑窗口
 *      要么整批在、要么整批不在，不存在「水位线前进但条目没进」的半态。
 *   2. **条目级** `facts.entry_idem`（唯一索引）：键 = sha256(逻辑键 · observedAt ·
 *      sourceMsgId · 脱敏后正文 · confidence · staleAfterDays · secretRef · 值指纹)。
 *      重放/重试产出的字节完全相同 ⇒ 键相同 ⇒ 唯一索引拦下，计为
 *      `skippedDuplicateEntries` 而不产生新版本。真实的再次观察（observedAt 或
 *      sourceMsgId 不同）键不同 ⇒ 是新版本（旧版本被标 superseded），这正是版本化
 *      语义要的行为。
 *   3. **多进程**：写事务以 `BEGIN IMMEDIATE` 开启（不是 DEFERRED），写锁在事务第一
 *      条语句前就取到；`busy_timeout=10000` 让第二个进程等待而不是报错，等到的第一
 *      眼就是已提交的窗口行 ⇒ 走 Replayed。即使竞态窗口被绕过，两条唯一索引会在
 *      COMMIT 时由 SQLite 自己拦下（约束是库级、跨进程生效），不会出现双写。
 *
 * == superseded 与「当前版本」的唯一判定规则 ==
 * 同逻辑键被更新时：旧行**不删**，改 `status='superseded'` + `superseded_at` +
 * `superseded_by=新行 version_id`；新行 `status='active'`。
 * **当前版本 = `status='active'` 的那一行**——该判定被库结构钉死，不是查询约定：
 * `CREATE UNIQUE INDEX ux_facts_active ON facts(logical_key) WHERE status='active'`
 * 是部分唯一索引，同一逻辑键**最多只能有一行 active**，两行 active 在物理上无法提交。
 * 因此「取当前版本」不需要排序、不需要时间戳比较、不存在并列。全部读接口默认只看
 * active（`includeSuperseded=false`），历史版本经 [[versionsOf]] 显式索取。
 *
 * == 事务原子性（整批回滚）==
 * 条目逐条校验并逐条落库：第 N 条校验不过时，前 N-1 条的插入**和它引起的旧版本
 * superseded 标记**全部随 `ROLLBACK` 回退。原子性由同一事务承担，不靠「先校验再写」
 * 的前置顺序——所以「中途失败」这件事本身可被注入证明（见 spec 失败注入用例）。
 *
 * == 脱敏（凭据值不进库）==
 * 入库文本前有两条关卡：[[Entry.credentialValue]] 给出的原始值**永远不写入**，正文
 * 中出现的每一处该值被替换成 `[REDACTED:credential:<指纹前12>]`，另存完整 sha256 到
 * `value_fp`；另外 [[Redaction.mask]] 对凭据形态做正则打码（`sk-…` / `Bearer …` /
 * `password=…` / 长 hex / 长 base64）。[[containsPlaintext]] 是自检口：直接扫库文件
 * （含 `-wal`）原始字节，证明某个值确实不在任何可读字符串里。
 *
 * == 本片不接线（零行为变化）==
 * 除自身 spec 与只读 CLI `stand memory-db stats` 外无人引用：`RecallEngine`、
 * `ConversationSearchTool` 的代码与读数一字未动；新目录不在任何目录 mtime 探针的
 * 监视范围内（`AskLiveSources.recallDbMtime` 看的是 `memory-db/`），故连缓存失效
 * 行为都不受影响。回填与检索接线留片 1d。
 */
final class StructuredMemoryError(message: String) extends RuntimeException(message)

object StructuredMemoryStore:

  private val logger = NebflowLogger.forName("nebflow.core.memory.structured")

  /** 库 schema 版本（`meta.schema_version`；对齐 search-index / delegate-index 纪律）。 */
  val SchemaVersion: Int = 2

  val DirName: String = "structured-memory"
  val DbName: String = "structured-memory.db"

  def dirOf(dataRoot: os.Path): os.Path = dataRoot / DirName
  def dbPathOf(dataRoot: os.Path): os.Path = dirOf(dataRoot) / DbName

  /** 条目族（设计件 §2.6 的四类写法规范；`unlinked` 队列属提炼器侧，不在本片）。 */
  enum Family(val wire: String):
    case Task extends Family("task")
    case Decision extends Family("decision")
    case Preference extends Family("preference")
    case Project extends Family("project")

  object Family:
    def parse(wire: String): Option[Family] = values.find(_.wire == wire)

  /**
   * 一条待写入的事实条目。
   *
   *   - `entityId` / `aspect`：构成逻辑键的「实体 + 方面」（设计件 §2.6「一个实体 +
   *     一个方面」），两者都不得含 `:`（分隔符）或换行。
   *   - `observedAt` / `sourceMsgId`：由写入器依据输入信封回填（设计件 §2.2 第 4
   *     条「标识与信封字段不经小 LLM 之手」），本层只做校验不推算。
   *   - `credentialValue`：凭据**原始值**——只用于生成指纹与打码，绝不写入库。
   *   - `secretRef`：凭据**引用名**（如 `aliyun-oss`），可安全入库。
   */
  final case class Entry(
    family: Family,
    entityId: String,
    aspect: String,
    claim: String,
    observedAt: Long,
    sourceMsgId: String,
    confidence: Double,
    staleAfterDays: Int,
    sessionId: Option[String] = None,
    secretRef: Option[String] = None,
    credentialValue: Option[String] = None
  )

  enum Outcome(val wire: String):
    case Applied extends Outcome("applied")
    case Replayed extends Outcome("replayed")

  final case class ApplyReport(
    windowKey: String,
    outcome: Outcome,
    inserted: Int,
    superseded: Int,
    skippedDuplicateEntries: Int,
    appliedAt: Long
  )

  /** 读面条目（当前版本或历史版本；只读值对象，无任何写方法）。 */
  final case class Fact(
    versionId: Long,
    logicalKey: String,
    family: Family,
    entityId: String,
    aspect: String,
    claim: String,
    observedAt: Long,
    sourceMsgId: String,
    sessionId: Option[String],
    confidence: Double,
    staleAfterDays: Int,
    secretRef: Option[String],
    valueFingerprint: Option[String],
    status: String,
    supersededBy: Option[Long],
    supersededAt: Option[Long],
    versionNo: Int,
    windowKey: String,
    appliedAt: Long
  )

  final case class FamilyCount(family: String, current: Int, superseded: Int, versions: Int)

  /** 阶段二：先翻后写关系（§2.5）。 */
  enum Relation(val wire: String):
    case New extends Relation("new")
    case Confirms extends Relation("confirms")
    case Supersedes extends Relation("supersedes")
    case Refines extends Relation("refines")

  object Relation:
    def parse(wire: String): Option[Relation] = values.find(_.wire == wire)

  /** 阶段二：任务/决策演化事件类型（§2.2）。 */
  enum EventType(val wire: String):
    case PhaseChange extends EventType("phase_change")
    case DecisionMade extends EventType("decision_made")
    case BlockerCleared extends EventType("blocker_cleared")

  object EventType:
    def parse(wire: String): Option[EventType] = values.find(_.wire == wire)

  final case class CommitFact(
    entry: Entry,
    relation: Relation = Relation.New,
    targetFactId: Option[Long] = None
  )

  final case class EvolutionEventEntry(
    targetId: String,
    eventType: EventType,
    summary: String,
    ts: Long,
    sourceMsgId: String,
    sessionId: Option[String] = None
  )

  final case class EvolutionEvent(
    eventId: Long,
    targetId: String,
    eventType: EventType,
    summary: String,
    ts: Long,
    sourceMsgId: String,
    sessionId: Option[String],
    windowKey: String,
    appliedAt: Long
  )

  final case class UnlinkedMentionEntry(
    mentionText: String,
    ts: Long,
    sourceMsgId: String,
    reason: String,
    sessionId: Option[String] = None
  )

  final case class UnlinkedMention(
    mentionId: Long,
    mentionText: String,
    ts: Long,
    sourceMsgId: String,
    sessionId: Option[String],
    reason: String,
    status: String,
    windowKey: String,
    appliedAt: Long
  )

  final case class ProposedCaseEntry(
    trigger: String,
    source: String,
    reason: String
  )

  final case class ProposedCase(
    caseId: Long,
    trigger: String,
    source: String,
    reason: String,
    status: String,
    windowKey: String,
    appliedAt: Long
  )

  final case class CommitBatch(
    facts: List[CommitFact] = Nil,
    evolutionEvents: List[EvolutionEventEntry] = Nil,
    unlinkedMentions: List[UnlinkedMentionEntry] = Nil,
    proposedCases: List[ProposedCaseEntry] = Nil,
    lastExtractedTs: Option[Long] = None,
    lastMsgId: Option[String] = None
  )

  final case class CommitReport(
    windowKey: String,
    outcome: Outcome,
    insertedFacts: Int,
    confirmedFacts: Int,
    supersededFacts: Int,
    insertedEvents: Int,
    insertedUnlinked: Int,
    insertedProposed: Int,
    skippedDuplicateEntries: Int,
    appliedAt: Long
  )

  final case class SearchHit(fact: Fact, stale: Boolean)

  final case class Volume(
    dbPath: String,
    dbBytes: Long,
    walBytes: Long,
    shmBytes: Long,
    schemaVersion: Int,
    windows: Int,
    versionsTotal: Int,
    currentTotal: Int,
    supersededTotal: Int,
    families: List[FamilyCount],
    growth24hVersions: Int,
    growth24hCurrent: Int,
    nowMs: Long,
    heartbeat: Heartbeat = Heartbeat()
  )

  // ── 提炼心跳（四缺口·③，2026-12-10 作者令）──────────────────────────────
  //
  // 「上线 ≠ 在跑」的可观测面。提炼管线的失败路径本有 extraction-failures.jsonl
  // 留痕，但「从未被触发」与「健康空转」在读数上无法区分（生产根曾出现 0 字节库 +
  // 零失败文件 = 入口从未点火的实况）。此后每次真实提炼尝试（无论成败）都落一行
  // 心跳；`stand memory-db stats` 读出最近一次尝试/成功/失败——**零心跳 = 管线从未
  // 触发**，一眼可断。
  //
  // 写面 best-effort：Try 包裹、绝不向提炼主流程抛异常。跨进程（gateway 与 CLI
  // 回填）并发为 last-writer-wins：心跳不是账本，计数允许少记，不允许静默丟文件。

  final case class Heartbeat(
    lastAttemptAt: Option[Long] = None,
    lastSuccessAt: Option[Long] = None,
    lastFailureAt: Option[Long] = None,
    lastFailureKind: Option[String] = None,
    attempts: Long = 0L,
    successes: Long = 0L,
    failures: Long = 0L
  )

  private val heartbeatLock = new Object

  def heartbeatPath(dataRoot: os.Path): os.Path = dirOf(dataRoot) / "extraction-heartbeat.json"

  /** 记一次提炼心跳（kind = "attempt" | "success" | "failure"）。best-effort，吞异常。 */
  def recordHeartbeat(
    dataRoot: os.Path,
    kind: String,
    failureKind: Option[String] = None,
    nowMs: Long = System.currentTimeMillis()
  ): Unit = heartbeatLock.synchronized {
    scala.util
      .Try {
        val prev = readHeartbeat(dataRoot)
        val next = kind match
          case "attempt" => prev.copy(lastAttemptAt = Some(nowMs), attempts = prev.attempts + 1L)
          case "success" => prev.copy(lastSuccessAt = Some(nowMs), successes = prev.successes + 1L)
          case "failure" =>
            prev.copy(
              lastFailureAt = Some(nowMs),
              lastFailureKind = failureKind.orElse(prev.lastFailureKind),
              failures = prev.failures + 1L
            )
          case other =>
            logger.warn(s"[structured-memory] unknown heartbeat kind '$other' ignored")
            prev
        if next != prev then
          os.makeDir.all(dirOf(dataRoot))
          val tmp = dirOf(dataRoot) / s".extraction-heartbeat.$nowMs.tmp"
          os.write.over(tmp, heartbeatJson(next).noSpaces)
          os.move(tmp, heartbeatPath(dataRoot), replaceExisting = true, createFolders = true)
      }
      .failed
      .foreach(e => logger.warn(s"[structured-memory] heartbeat write failed: ${e.getMessage}"))
  }

  def readHeartbeat(dataRoot: os.Path): Heartbeat =
    val p = heartbeatPath(dataRoot)
    if !os.isFile(p) then Heartbeat()
    else
      scala.util
        .Try(os.read(p))
        .toOption
        .flatMap(raw => io.circe.parser.parse(raw).toOption)
        .flatMap(decodeHeartbeat)
        .getOrElse(Heartbeat())

  private def heartbeatJson(h: Heartbeat): Json = JsonObject(
    "lastAttemptAt" -> h.lastAttemptAt.asJson,
    "lastSuccessAt" -> h.lastSuccessAt.asJson,
    "lastFailureAt" -> h.lastFailureAt.asJson,
    "lastFailureKind" -> h.lastFailureKind.asJson,
    "attempts" -> h.attempts.asJson,
    "successes" -> h.successes.asJson,
    "failures" -> h.failures.asJson
  ).asJson

  private def decodeHeartbeat(j: Json): Option[Heartbeat] =
    val c = j.hcursor
    def optL(key: String): Option[Long] = c.get[Option[Long]](key).getOrElse(None)
    def optS(key: String): Option[String] = c.get[Option[String]](key).getOrElse(None)
    def num(key: String): Long = optL(key).getOrElse(0L)
    Some(
      Heartbeat(
        lastAttemptAt = optL("lastAttemptAt"),
        lastSuccessAt = optL("lastSuccessAt"),
        lastFailureAt = optL("lastFailureAt"),
        lastFailureKind = optS("lastFailureKind"),
        attempts = num("attempts"),
        successes = num("successes"),
        failures = num("failures")
      )
    )

  // ── 单一写入口 ─────────────────────────────────────────────────────────

  /**
   * **唯一的写路径**。整批 entries 在一个 `BEGIN IMMEDIATE` 事务里落库；任何一条
   * 校验/写入失败 ⇒ 整批 `ROLLBACK`（前面已处理的条目与它们造成的 superseded 标记
   * 一并回退）。
   *
   * @param windowKey 提炼窗口键（`<sessionId>:<fromTs>-<toTs>:<vN>` 形态由提炼器给出，
   *                  本层只要求非空且不含空白）；同键重放返回
   *                  [[Outcome.Replayed]] 且零写入；同键不同内容抛
   *                  [[StructuredMemoryError]]（窗口身份与内容必须自洽）。
   */
  def apply(dataRoot: os.Path, windowKey: String, entries: List[Entry]): ApplyReport =
    val key = checkedWindowKey(windowKey)
    val now = System.currentTimeMillis()
    val incomingHash = batchHashOf(entries)
    writeConn(dataRoot) { conn =>
      beginImmediate(conn)
      try
        val report = writeBatch(conn, key, incomingHash, entries, now)
        exec(conn, "COMMIT")
        report
      catch
        case t: Throwable =>
          try exec(conn, "ROLLBACK")
          catch case _: Throwable => ()
          throw t
    }
  end apply

  private def writeBatch(
    conn: Connection,
    windowKey: String,
    incomingHash: String,
    entries: List[Entry],
    now: Long
  ): ApplyReport =
    readWindow(conn, windowKey) match
      case Some(w) =>
        if w._1 != incomingHash then
          logger.warnSync(
            s"[structured-memory] window conflict: $windowKey (stored=${w._1.take(12)} incoming=${incomingHash.take(12)})"
          )
          throw StructuredMemoryError(
            s"window '$windowKey' already applied with a different batch (stored=${w._1.take(12)}, incoming=${incomingHash.take(12)})"
          )
        ApplyReport(windowKey, Outcome.Replayed, 0, 0, 0, w._2)
      case None =>
        // 窗口行先落（写锁在事务第一条语句前取到；batch_hash 在末尾回填）。
        execUpdate(
          conn,
          "INSERT INTO extraction_windows(window_key, batch_hash, entry_count, applied_at) VALUES(?,?,?,?)",
          Seq(windowKey, "", 0L, now)
        )
        var inserted = 0
        var superseded = 0
        var skipped = 0
        entries.zipWithIndex.foreach { (entry, idx) =>
          val normalized = normalize(idx, entry)
          val idem = idempotencyKeyOf(normalized)
          if findVersionByIdem(conn, idem).isDefined then skipped += 1
          else
            val logicalKey = logicalKeyOf(normalized)
            val prevActive =
              queryOne(conn, "SELECT version_id FROM facts WHERE logical_key=? AND status='active'", Seq(logicalKey))(
                rs => rs.getLong(1)
              )
            val nextVersion = maxVersionNo(conn, logicalKey) + 1
            prevActive.foreach { prevId =>
              execUpdate(
                conn,
                "UPDATE facts SET status='superseded', superseded_at=? WHERE version_id=?",
                Seq(now, prevId)
              )
              superseded += 1
            }
            val newId = insertVersion(conn, normalized, logicalKey, idem, windowKey, nextVersion, now)
            prevActive.foreach(prevId =>
              execUpdate(conn, "UPDATE facts SET superseded_by=? WHERE version_id=?", Seq(newId, prevId))
            )
            inserted += 1
        }
        execUpdate(
          conn,
          "UPDATE extraction_windows SET batch_hash=?, entry_count=? WHERE window_key=?",
          Seq(incomingHash, inserted.toLong, windowKey)
        )
        ApplyReport(windowKey, Outcome.Applied, inserted, superseded, skipped, now)

  private def readWindow(conn: Connection, windowKey: String): Option[(String, Long)] =
    queryOne(conn, "SELECT batch_hash, applied_at FROM extraction_windows WHERE window_key=?", Seq(windowKey))(rs =>
      (rs.getString(1), rs.getLong(2))
    )

  private def findVersionByIdem(conn: Connection, idem: String): Option[Long] =
    queryOne(conn, "SELECT version_id FROM facts WHERE entry_idem=?", Seq(idem))(rs => rs.getLong(1))

  private def maxVersionNo(conn: Connection, logicalKey: String): Int =
    queryOne(conn, "SELECT COALESCE(MAX(version_no),0) FROM facts WHERE logical_key=?", Seq(logicalKey))(rs =>
      rs.getInt(1)
    )
      .getOrElse(0)

  private def insertVersion(
    conn: Connection,
    e: Entry,
    logicalKey: String,
    idem: String,
    windowKey: String,
    versionNo: Int,
    now: Long
  ): Long =
    val (claimStored, fp) = redactedClaim(e)
    execUpdate(
      conn,
      "INSERT INTO facts(logical_key, family, entity_id, aspect, claim, observed_at, source_msg_id, session_id, " +
        "confidence, stale_after_days, secret_ref, value_fp, status, superseded_by, superseded_at, entry_idem, " +
        "window_key, version_no, applied_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'active',NULL,NULL,?,?,?,?)",
      Seq(
        logicalKey,
        e.family.wire,
        e.entityId.trim,
        e.aspect.trim,
        claimStored,
        e.observedAt,
        e.sourceMsgId.trim,
        e.sessionId.map(_.trim).orNull,
        e.confidence,
        e.staleAfterDays.toLong,
        e.secretRef.map(_.trim).orNull,
        fp,
        idem,
        windowKey,
        versionNo.toLong,
        now
      )
    )
    queryOne(conn, "SELECT last_insert_rowid()")(rs => rs.getLong(1)).getOrElse(0L)

  // ── 只读面（预批 API：只有读，写仍只经 apply）──────────────────────────

  /** 当前版本（`status='active'` 的唯一条目；规则见对象注释与部分唯一索引）。 */
  def current(dataRoot: os.Path, logicalKey: String): Option[Fact] =
    readAll(
      dataRoot,
      "SELECT " + FactColumns + " FROM facts WHERE logical_key=? AND status='active'",
      Seq(logicalKey)
    ).headOption

  /** 按逻辑键取全部历史版本（新→旧）；用于核对 superseded 链没有被删除。 */
  def versionsOf(dataRoot: os.Path, logicalKey: String): List[Fact] =
    readAll(
      dataRoot,
      "SELECT " + FactColumns + " FROM facts WHERE logical_key=? ORDER BY version_no DESC",
      Seq(logicalKey)
    )

  /** 按窗口键取条目；默认只返回该窗口写入后仍然有效的当前版本。 */
  def byWindow(dataRoot: os.Path, windowKey: String, includeSuperseded: Boolean = false): List[Fact] =
    val cond = if includeSuperseded then "" else " AND status='active'"
    readAll(
      dataRoot,
      "SELECT " + FactColumns + " FROM facts WHERE window_key=?" + cond + " ORDER BY version_id ASC",
      Seq(windowKey)
    )

  /** 按族取当前版本（新→旧），`limit` 为硬上限。 */
  def byFamily(dataRoot: os.Path, family: Family, limit: Int = 200, includeSuperseded: Boolean = false): List[Fact] =
    val cond = if includeSuperseded then "" else " AND status='active'"
    readAll(
      dataRoot,
      "SELECT " + FactColumns + " FROM facts WHERE family=?" + cond + " ORDER BY observed_at DESC, version_id DESC LIMIT ?",
      Seq(family.wire, limit.max(1).toLong)
    )

  /** 按 `observedAt` 时间范围取当前版本（左闭右开）。 */
  def byObservedRange(
    dataRoot: os.Path,
    fromMs: Long,
    toMs: Long,
    includeSuperseded: Boolean = false,
    limit: Int = 500
  ): List[Fact] =
    val cond = if includeSuperseded then "" else " AND status='active'"
    readAll(
      dataRoot,
      "SELECT " + FactColumns + " FROM facts WHERE observed_at>=? AND observed_at<? " + cond +
        " ORDER BY observed_at ASC, version_id ASC LIMIT ?",
      Seq(fromMs, toMs, limit.max(1).toLong)
    )

  /** 阶段二单一写入口：在同一事务中提交事实（含 new/confirms/supersedes/refines）、演化事件、unlinked 提及、case 提议与水位线。 */
  def commitBatch(dataRoot: os.Path, windowKey: String, batch: CommitBatch): CommitReport =
    val key = checkedWindowKey(windowKey)
    val now = System.currentTimeMillis()
    val incomingHash = batchHashOfCommitBatch(batch)
    writeConn(dataRoot) { conn =>
      beginImmediate(conn)
      try
        val report = writeCommitBatch(conn, key, incomingHash, batch, now)
        exec(conn, "COMMIT")
        report
      catch
        case t: Throwable =>
          try exec(conn, "ROLLBACK")
          catch case _: Throwable => ()
          throw t
    }
  end commitBatch

  private def writeCommitBatch(
    conn: Connection,
    windowKey: String,
    incomingHash: String,
    batch: CommitBatch,
    now: Long
  ): CommitReport =
    readWindow(conn, windowKey) match
      case Some(w) =>
        if w._1 != incomingHash then
          logger.warnSync(
            s"[structured-memory] window conflict: $windowKey (stored=${w._1.take(12)} incoming=${incomingHash.take(12)})"
          )
          throw StructuredMemoryError(
            s"window '$windowKey' already applied with a different batch (stored=${w._1.take(12)}, incoming=${incomingHash.take(12)})"
          )
        CommitReport(windowKey, Outcome.Replayed, 0, 0, 0, 0, 0, 0, 0, w._2)
      case None =>
        execUpdate(
          conn,
          "INSERT INTO extraction_windows(window_key, batch_hash, entry_count, applied_at) VALUES(?,?,?,?)",
          Seq(windowKey, "", 0L, now)
        )
        var insertedFacts = 0
        var confirmedFacts = 0
        var supersededFacts = 0
        var skipped = 0

        batch.facts.zipWithIndex.foreach { (cf, idx) =>
          val normalized = normalize(idx, cf.entry)
          cf.relation match
            case Relation.Confirms =>
              val tid = cf.targetFactId.getOrElse(
                throw StructuredMemoryError(s"entry[$idx]: confirms requires targetFactId")
              )
              val updated = execUpdate(
                conn,
                "UPDATE facts SET observed_at=MAX(observed_at, ?), confidence=? WHERE version_id=? AND status='active'",
                Seq(normalized.observedAt, normalized.confidence, tid)
              )
              if updated == 0 then
                throw StructuredMemoryError(s"entry[$idx]: targetFactId=$tid not found or not active")
              confirmedFacts += 1

            case Relation.Supersedes | Relation.Refines =>
              val tid = cf.targetFactId.getOrElse(
                throw StructuredMemoryError(s"entry[$idx]: ${cf.relation.wire} requires targetFactId")
              )
              val idem = idempotencyKeyOf(normalized)
              if findVersionByIdem(conn, idem).isDefined then skipped += 1
              else
                val targetExists =
                  queryOne(conn, "SELECT version_id FROM facts WHERE version_id=?", Seq(tid))(rs => rs.getLong(1))
                if targetExists.isEmpty then
                  throw StructuredMemoryError(s"entry[$idx]: targetFactId=$tid does not exist")
                val logicalKey = logicalKeyOf(normalized)
                val prevActive =
                  queryOne(
                    conn,
                    "SELECT version_id FROM facts WHERE logical_key=? AND status='active'",
                    Seq(logicalKey)
                  )(rs => rs.getLong(1))
                val nextVersion = maxVersionNo(conn, logicalKey) + 1
                val idsToSupersede = (prevActive.toList :+ tid).distinct
                idsToSupersede.foreach { sid =>
                  val u = execUpdate(
                    conn,
                    "UPDATE facts SET status='superseded', superseded_at=? WHERE version_id=? AND status='active'",
                    Seq(now, sid)
                  )
                  if u > 0 then supersededFacts += 1
                }
                val newId = insertVersion(conn, normalized, logicalKey, idem, windowKey, nextVersion, now)
                idsToSupersede.foreach { sid =>
                  execUpdate(
                    conn,
                    "UPDATE facts SET superseded_by=? WHERE version_id=? AND superseded_by IS NULL",
                    Seq(newId, sid)
                  )
                }
                insertedFacts += 1

            case Relation.New =>
              val idem = idempotencyKeyOf(normalized)
              if findVersionByIdem(conn, idem).isDefined then skipped += 1
              else
                val logicalKey = logicalKeyOf(normalized)
                val prevActive =
                  queryOne(
                    conn,
                    "SELECT version_id FROM facts WHERE logical_key=? AND status='active'",
                    Seq(logicalKey)
                  )(rs => rs.getLong(1))
                val nextVersion = maxVersionNo(conn, logicalKey) + 1
                prevActive.foreach { prevId =>
                  execUpdate(
                    conn,
                    "UPDATE facts SET status='superseded', superseded_at=? WHERE version_id=?",
                    Seq(now, prevId)
                  )
                  supersededFacts += 1
                }
                val newId = insertVersion(conn, normalized, logicalKey, idem, windowKey, nextVersion, now)
                prevActive.foreach(prevId =>
                  execUpdate(conn, "UPDATE facts SET superseded_by=? WHERE version_id=?", Seq(newId, prevId))
                )
                insertedFacts += 1
        }

        var insertedEvents = 0
        batch.evolutionEvents.foreach { ev =>
          execUpdate(
            conn,
            "INSERT INTO evolution_events(target_id, event_type, summary, ts, source_msg_id, session_id, window_key, applied_at) " +
              "VALUES(?,?,?,?,?,?,?,?)",
            Seq(
              ev.targetId.trim,
              ev.eventType.wire,
              Redaction.mask(ev.summary.trim),
              ev.ts,
              ev.sourceMsgId.trim,
              ev.sessionId.map(_.trim).filter(_.nonEmpty),
              windowKey,
              now
            )
          )
          insertedEvents += 1
        }

        var insertedUnlinked = 0
        batch.unlinkedMentions.foreach { u =>
          execUpdate(
            conn,
            "INSERT INTO unlinked_mentions(mention_text, ts, source_msg_id, session_id, reason, status, window_key, applied_at) " +
              "VALUES(?,?,?,?,?,'pending',?,?)",
            Seq(
              Redaction.mask(u.mentionText.trim),
              u.ts,
              u.sourceMsgId.trim,
              u.sessionId.map(_.trim).filter(_.nonEmpty),
              u.reason.trim,
              windowKey,
              now
            )
          )
          insertedUnlinked += 1
        }

        var insertedProposed = 0
        batch.proposedCases.foreach { p =>
          execUpdate(
            conn,
            "INSERT INTO proposed_cases(trigger_text, source_text, reason, status, window_key, applied_at) " +
              "VALUES(?,?,?,'pending',?,?)",
            Seq(p.trigger.trim, p.source.trim, p.reason.trim, windowKey, now)
          )
          insertedProposed += 1
        }

        batch.lastExtractedTs.foreach { wmTs =>
          val prevTs = queryOne(conn, "SELECT value FROM meta WHERE key='last_extracted_ts'")(rs =>
            rs.getString(1).toLongOption
          ).flatten.getOrElse(0L)
          if wmTs >= prevTs then
            execUpdate(
              conn,
              "INSERT OR REPLACE INTO meta(key, value) VALUES('last_extracted_ts', ?)",
              Seq(wmTs.toString)
            )
            batch.lastMsgId.foreach { mid =>
              execUpdate(conn, "INSERT OR REPLACE INTO meta(key, value) VALUES('last_extracted_msg_id', ?)", Seq(mid))
            }
        }

        val totalEntries = insertedFacts + confirmedFacts + insertedEvents + insertedUnlinked + insertedProposed
        execUpdate(
          conn,
          "UPDATE extraction_windows SET batch_hash=?, entry_count=? WHERE window_key=?",
          Seq(incomingHash, totalEntries.toLong, windowKey)
        )
        CommitReport(
          windowKey = windowKey,
          outcome = Outcome.Applied,
          insertedFacts = insertedFacts,
          confirmedFacts = confirmedFacts,
          supersededFacts = supersededFacts,
          insertedEvents = insertedEvents,
          insertedUnlinked = insertedUnlinked,
          insertedProposed = insertedProposed,
          skippedDuplicateEntries = skipped,
          appliedAt = now
        )

  private def batchHashOfCommitBatch(batch: CommitBatch): String =
    val factsJson = batch.facts.map { cf =>
      val (claimStored, fp) = redactedClaim(cf.entry)
      JsonObject(
        "relation" -> cf.relation.wire.asJson,
        "targetFactId" -> cf.targetFactId.asJson,
        "logicalKey" -> (if cf.entry.family == null then "" else logicalKeyOf(cf.entry)).asJson,
        "claim" -> claimStored.asJson,
        "observedAt" -> cf.entry.observedAt.asJson,
        "sourceMsgId" -> nullToEmpty(cf.entry.sourceMsgId).trim.asJson,
        "confidence" -> cf.entry.confidence.asJson,
        "staleAfterDays" -> cf.entry.staleAfterDays.asJson,
        "valueFp" -> fp.getOrElse("").asJson
      ).asJson
    }
    val eventsJson = batch.evolutionEvents.map { ev =>
      JsonObject(
        "targetId" -> ev.targetId.trim.asJson,
        "eventType" -> ev.eventType.wire.asJson,
        "summary" -> Redaction.mask(ev.summary.trim).asJson,
        "ts" -> ev.ts.asJson,
        "sourceMsgId" -> ev.sourceMsgId.trim.asJson
      ).asJson
    }
    val unlinkedJson = batch.unlinkedMentions.map { u =>
      JsonObject(
        "mentionText" -> Redaction.mask(u.mentionText.trim).asJson,
        "ts" -> u.ts.asJson,
        "sourceMsgId" -> u.sourceMsgId.trim.asJson,
        "reason" -> u.reason.trim.asJson
      ).asJson
    }
    val proposedJson = batch.proposedCases.map { p =>
      JsonObject(
        "trigger" -> p.trigger.trim.asJson,
        "source" -> p.source.trim.asJson,
        "reason" -> p.reason.trim.asJson
      ).asJson
    }
    sha256Hex(
      JsonObject(
        "facts" -> Json.fromValues(factsJson),
        "events" -> Json.fromValues(eventsJson),
        "unlinked" -> Json.fromValues(unlinkedJson),
        "proposed" -> Json.fromValues(proposedJson)
      ).asJson.noSpaces
    )

  /** 查询窗口是否已提交（重启自愈与幂等跳过用）。 */
  def windowExists(dataRoot: os.Path, windowKey: String): Boolean =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then false
    else readConn(db)(conn => readWindow(conn, windowKey).isDefined)

  /** 读取上次提炼水位线 `(lastExtractedTs, lastMsgId)`。 */
  def lastWatermark(dataRoot: os.Path): Option[(Long, Option[String])] =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then None
    else
      readConn(db) { conn =>
        val tsOpt = scala.util
          .Try(
            queryOne(conn, "SELECT value FROM meta WHERE key='last_extracted_ts'")(rs => rs.getString(1).toLongOption)
          )
          .toOption
          .flatten
          .flatten
        val msgOpt = scala.util
          .Try(
            queryOne(conn, "SELECT value FROM meta WHERE key='last_extracted_msg_id'")(rs => rs.getString(1))
          )
          .toOption
          .flatten
        tsOpt.map(ts => (ts, msgOpt))
      }

  /**
   * 阶段二主代理只读检索（§1.2 / §2.3 / 审核意见 6）：
   *   - 按 `family` / `entityId` / `query` 检索；
   *   - 自动计算 `stale = (nowMs - observedAt) > staleAfterDays * 86400000L`；
   *   - 当 `includeStale = false` 时优先返回新鲜条目；若**仅命中**超期条目，仍返回并显式标记 `stale = true`。
   */
  def searchFacts(
    dataRoot: os.Path,
    query: Option[String] = None,
    family: Option[Family] = None,
    entityId: Option[String] = None,
    includeStale: Boolean = false,
    includeSuperseded: Boolean = false,
    limit: Int = 10,
    nowMs: Long = System.currentTimeMillis()
  ): List[SearchHit] =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then Nil
    else
      val conds = scala.collection.mutable.ListBuffer.empty[String]
      val params = scala.collection.mutable.ListBuffer.empty[Any]
      if !includeSuperseded then conds += "status='active'"
      family.foreach { f =>
        conds += "family=?"
        params += f.wire
      }
      entityId.map(_.trim).filter(_.nonEmpty).foreach { eid =>
        conds += "entity_id=?"
        params += eid
      }
      query.map(_.trim).filter(_.nonEmpty).foreach { q =>
        val tokens = q.split("\\s+").toList.filter(_.nonEmpty).take(6)
        if tokens.nonEmpty then
          val orClause = tokens.map(_ => "(claim LIKE ? OR aspect LIKE ? OR entity_id LIKE ?)").mkString(" OR ")
          conds += s"($orClause)"
          tokens.foreach { tok =>
            val pat = s"%$tok%"
            params += pat
            params += pat
            params += pat
          }
      }
      val whereSql = if conds.isEmpty then "" else " WHERE " + conds.mkString(" AND ")
      val fetchLimit = (limit.max(1) * 4).min(500).toLong
      params += fetchLimit
      val rows = readConn(db)(conn =>
        queryAll(
          conn,
          "SELECT " + FactColumns + " FROM facts" + whereSql + " ORDER BY observed_at DESC, confidence DESC, version_id DESC LIMIT ?",
          params.toSeq
        )(factOf)
      )
      val hits = rows.map { f =>
        val ageMs = nowMs - f.observedAt
        val ttlMs = f.staleAfterDays.toLong * 86400000L
        SearchHit(f, stale = ageMs > ttlMs)
      }
      val fresh = hits.filterNot(_.stale)
      val selected =
        if includeStale then hits.sortBy(h => (h.stale, -h.fact.observedAt, -h.fact.confidence))
        else if fresh.nonEmpty then fresh
        else hits // 仅命中超期条目：返回并显式标 stale = true（§2.3）
      selected.take(limit.max(1))

  /** 按 `targetId` 查询演化事件流（新→旧）。 */
  def eventsOf(dataRoot: os.Path, targetId: String, limit: Int = 50): List[EvolutionEvent] =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then Nil
    else
      readConn(db)(conn =>
        queryAll(
          conn,
          "SELECT event_id, target_id, event_type, summary, ts, source_msg_id, session_id, window_key, applied_at " +
            "FROM evolution_events WHERE target_id=? ORDER BY ts DESC, event_id DESC LIMIT ?",
          Seq(targetId.trim, limit.max(1).toLong)
        )(eventOf)
      )

  /** 小 LLM `MemoryLookup` 专用多路检索：实体精确匹配 + 关键词匹配 + 演化事件链。 */
  def lookupForSmallLlm(
    dataRoot: os.Path,
    taskIds: List[String] = Nil,
    keywords: List[String] = Nil,
    entityType: Option[Family] = None,
    limit: Int = 15,
    nowMs: Long = System.currentTimeMillis()
  ): (List[SearchHit], List[EvolutionEvent]) =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then (Nil, Nil)
    else
      val byEntity = taskIds.flatMap(tid =>
        searchFacts(
          dataRoot,
          entityId = Some(tid),
          family = entityType,
          includeStale = true,
          limit = limit,
          nowMs = nowMs
        )
      )
      val kwQuery = Option(keywords.map(_.trim).filter(_.nonEmpty).mkString(" ")).filter(_.nonEmpty)
      val byKw = kwQuery match
        case Some(q) =>
          searchFacts(dataRoot, query = Some(q), family = entityType, includeStale = true, limit = limit, nowMs = nowMs)
        case None => Nil
      val dedupHits = (byEntity ++ byKw)
        .foldLeft(Map.empty[Long, SearchHit])((acc, h) => acc.updated(h.fact.versionId, h))
        .values
        .toList
        .sortBy(h => (h.stale, -h.fact.observedAt))
        .take(limit.max(1))
      val entityIds = (taskIds ++ dedupHits.map(_.fact.entityId)).map(_.trim).filter(_.nonEmpty).distinct.take(10)
      val events = entityIds.flatMap(eid => eventsOf(dataRoot, eid, limit = 5))
      (dedupHits, events)

  /** 读取待认领 `unlinked` 提及队列（审核意见 10）。 */
  def pendingUnlinked(dataRoot: os.Path, limit: Int = 50): List[UnlinkedMention] =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then Nil
    else
      readConn(db)(conn =>
        queryAll(
          conn,
          "SELECT mention_id, mention_text, ts, source_msg_id, session_id, reason, status, window_key, applied_at " +
            "FROM unlinked_mentions WHERE status='pending' ORDER BY ts DESC, mention_id DESC LIMIT ?",
          Seq(limit.max(1).toLong)
        )(unlinkedOf)
      )

  /** 将超过 `olderThanMs` 未认领的 `unlinked` 条目归档为 `archived-unlinked`（审核意见 10）。 */
  def archiveStaleUnlinked(dataRoot: os.Path, olderThanMs: Long, nowMs: Long = System.currentTimeMillis()): Int =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then 0
    else
      val cutoff = nowMs - olderThanMs
      writeConn(dataRoot) { conn =>
        beginImmediate(conn)
        try
          val n = execUpdate(
            conn,
            "UPDATE unlinked_mentions SET status='archived-unlinked' WHERE status='pending' AND applied_at < ?",
            Seq(cutoff)
          )
          exec(conn, "COMMIT")
          n
        catch
          case t: Throwable =>
            try exec(conn, "ROLLBACK")
            catch case _: Throwable => ()
            throw t
      }

  /** 读取待审阅 `proposedCases` 队列（审核意见 10）。 */
  def pendingProposedCases(dataRoot: os.Path, limit: Int = 50): List[ProposedCase] =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then Nil
    else
      readConn(db)(conn =>
        queryAll(
          conn,
          "SELECT case_id, trigger_text, source_text, reason, status, window_key, applied_at " +
            "FROM proposed_cases WHERE status='pending' ORDER BY applied_at DESC, case_id DESC LIMIT ?",
          Seq(limit.max(1).toLong)
        )(proposedCaseOf)
      )

  /** 更新 `proposedCases` 状态（仅 `approved` / `rejected`）。 */
  def updateProposedCaseStatus(dataRoot: os.Path, caseId: Long, status: String): Boolean =
    if status != "approved" && status != "rejected" then
      throw StructuredMemoryError(s"invalid proposed_cases status: $status")
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then false
    else
      writeConn(dataRoot) { conn =>
        beginImmediate(conn)
        try
          val n = execUpdate(conn, "UPDATE proposed_cases SET status=? WHERE case_id=?", Seq(status, caseId))
          exec(conn, "COMMIT")
          n > 0
        catch
          case t: Throwable =>
            try exec(conn, "ROLLBACK")
            catch case _: Throwable => ()
            throw t
      }

  private def eventOf(rs: ResultSet): EvolutionEvent =
    EvolutionEvent(
      eventId = rs.getLong("event_id"),
      targetId = rs.getString("target_id"),
      eventType = EventType.parse(rs.getString("event_type")).getOrElse(EventType.DecisionMade),
      summary = rs.getString("summary"),
      ts = rs.getLong("ts"),
      sourceMsgId = rs.getString("source_msg_id"),
      sessionId = Option(rs.getString("session_id")),
      windowKey = rs.getString("window_key"),
      appliedAt = rs.getLong("applied_at")
    )

  private def unlinkedOf(rs: ResultSet): UnlinkedMention =
    UnlinkedMention(
      mentionId = rs.getLong("mention_id"),
      mentionText = rs.getString("mention_text"),
      ts = rs.getLong("ts"),
      sourceMsgId = rs.getString("source_msg_id"),
      sessionId = Option(rs.getString("session_id")),
      reason = rs.getString("reason"),
      status = rs.getString("status"),
      windowKey = rs.getString("window_key"),
      appliedAt = rs.getLong("applied_at")
    )

  private def proposedCaseOf(rs: ResultSet): ProposedCase =
    ProposedCase(
      caseId = rs.getLong("case_id"),
      trigger = rs.getString("trigger_text"),
      source = rs.getString("source_text"),
      reason = rs.getString("reason"),
      status = rs.getString("status"),
      windowKey = rs.getString("window_key"),
      appliedAt = rs.getLong("applied_at")
    )

  /** 体积/条目读数（库文件字节数、条目数、每族条目数、最近 24h 增量）。 */
  def volume(dataRoot: os.Path): Volume =
    val db = dbPathOf(dataRoot)
    val now = System.currentTimeMillis()
    def sizeOf(p: os.Path): Long = if os.isFile(p) then os.size(p) else 0L
    // 心跳独立于库文件：库不存在也可能有心跳（提炼尝试失败于建库前），照读。
    val hb = readHeartbeat(dataRoot)
    val base = Volume(
      dbPath = db.toString,
      dbBytes = sizeOf(db),
      walBytes = sizeOf(os.Path(db.toString + "-wal")),
      shmBytes = sizeOf(os.Path(db.toString + "-shm")),
      schemaVersion = SchemaVersion,
      windows = 0,
      versionsTotal = 0,
      currentTotal = 0,
      supersededTotal = 0,
      families = Nil,
      growth24hVersions = 0,
      growth24hCurrent = 0,
      nowMs = now,
      heartbeat = hb
    )
    if !os.isFile(db) then base
    else
      val since = now - 24L * 3600L * 1000L
      readConn(db) { conn =>
        base.copy(
          schemaVersion = queryOne(conn, "SELECT value FROM meta WHERE key='schema_version'")(rs =>
            rs.getString(1).toIntOption.getOrElse(SchemaVersion)
          ).getOrElse(SchemaVersion),
          windows = queryOne(conn, "SELECT COUNT(*) FROM extraction_windows")(rs => rs.getInt(1)).getOrElse(0),
          versionsTotal = queryOne(conn, "SELECT COUNT(*) FROM facts")(rs => rs.getInt(1)).getOrElse(0),
          currentTotal =
            queryOne(conn, "SELECT COUNT(*) FROM facts WHERE status='active'")(rs => rs.getInt(1)).getOrElse(0),
          supersededTotal =
            queryOne(conn, "SELECT COUNT(*) FROM facts WHERE status='superseded'")(rs => rs.getInt(1)).getOrElse(0),
          families = familyCounts(conn),
          growth24hVersions = queryOne(conn, "SELECT COUNT(*) FROM facts WHERE applied_at>=?", Seq(since))(rs =>
            rs.getInt(1)
          ).getOrElse(0),
          growth24hCurrent =
            queryOne(conn, "SELECT COUNT(*) FROM facts WHERE status='active' AND applied_at>=?", Seq(since))(rs =>
              rs.getInt(1)
            ).getOrElse(0)
        )
      }

  private def familyCounts(conn: Connection): List[FamilyCount] =
    val rows = queryAll(
      conn,
      "SELECT family, SUM(CASE WHEN status='active' THEN 1 ELSE 0 END), " +
        "SUM(CASE WHEN status='superseded' THEN 1 ELSE 0 END), COUNT(*) FROM facts GROUP BY family ORDER BY family"
    )(rs => FamilyCount(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)))
    val present = rows.map(_.family).toSet
    rows ++ Family.values.filterNot(f => present.contains(f.wire)).map(f => FamilyCount(f.wire, 0, 0, 0))

  /** 人读形态（`stand memory-db stats` 的文本面；读数口径与 [[volume]] 同源）。 */
  def renderVolume(v: Volume): String =
    val fam =
      if v.families.isEmpty then "- (empty)"
      else
        v.families.sortBy(_.family).map(f => s"${f.family}=${f.current}/${f.superseded}/${f.versions}").mkString(", ")
    val hb = v.heartbeat
    val extractionLine =
      if hb.attempts == 0L then "extraction heartbeat: NEVER ATTEMPTED (pipeline never fired)"
      else
        val iso = (ms: Option[Long]) => ms.map(m => java.time.Instant.ofEpochMilli(m).toString).getOrElse("-")
        s"extraction heartbeat: attempts=${hb.attempts} successes=${hb.successes} failures=${hb.failures}" +
          s" lastAttempt=${iso(hb.lastAttemptAt)} lastSuccess=${iso(hb.lastSuccessAt)}" +
          s" lastFailure=${iso(hb.lastFailureAt)}${hb.lastFailureKind.map(k => s" ($k)").getOrElse("")}"
    List(
      s"db: ${v.dbPath}",
      s"bytes: main=${v.dbBytes} wal=${v.walBytes} shm=${v.shmBytes}",
      s"schema: version=${v.schemaVersion}",
      s"windows: ${v.windows}",
      s"entries: current=${v.currentTotal} superseded=${v.supersededTotal} versions=${v.versionsTotal}",
      s"families(current/superseded/versions): $fam",
      s"growth24h(current/versions): ${v.growth24hCurrent}/${v.growth24hVersions} (now=${v.nowMs})",
      extractionLine
    ).mkString("\n")

  def volumeJson(v: Volume): Json =
    JsonObject(
      "dbPath" -> v.dbPath.asJson,
      "dbBytes" -> v.dbBytes.asJson,
      "walBytes" -> v.walBytes.asJson,
      "shmBytes" -> v.shmBytes.asJson,
      "schemaVersion" -> v.schemaVersion.asJson,
      "windows" -> v.windows.asJson,
      "entries" -> JsonObject(
        "current" -> v.currentTotal.asJson,
        "superseded" -> v.supersededTotal.asJson,
        "versions" -> v.versionsTotal.asJson
      ).asJson,
      "families" -> v.families
        .sortBy(_.family)
        .map(f =>
          JsonObject(
            "family" -> f.family.asJson,
            "current" -> f.current.asJson,
            "superseded" -> f.superseded.asJson,
            "versions" -> f.versions.asJson
          ).asJson
        )
        .asJson,
      "growth24h" -> JsonObject(
        "current" -> v.growth24hCurrent.asJson,
        "versions" -> v.growth24hVersions.asJson
      ).asJson,
      "heartbeat" -> JsonObject(
        "attempts" -> v.heartbeat.attempts.asJson,
        "successes" -> v.heartbeat.successes.asJson,
        "failures" -> v.heartbeat.failures.asJson,
        "lastAttemptAt" -> v.heartbeat.lastAttemptAt.asJson,
        "lastSuccessAt" -> v.heartbeat.lastSuccessAt.asJson,
        "lastFailureAt" -> v.heartbeat.lastFailureAt.asJson,
        "lastFailureKind" -> v.heartbeat.lastFailureKind.asJson
      ).asJson,
      "nowMs" -> v.nowMs.asJson
    ).asJson

  // ── 脱敏自检（只读）────────────────────────────────────────────────────

  /**
   * 自检口：库文件（含 `-wal` / `-shm`）的**原始字节**里是否还出现 `needle`。
   *
   * 口径说明：SQLite 的文本按 UTF-8 原样存放在记录里，故按字节查子串等于「值是否
   * 出现在任何可读字符串里」。边界：单条文本 > 阈值时会跨溢出页，字节被页头隔开
   * 而搜不到——凭据值远小于该阈值（1 KiB 内单页可容），故对本层是安全的。
   */
  def containsPlaintext(dataRoot: os.Path, needle: String): Boolean =
    if needle == null || needle.isEmpty then false
    else
      val db = dbPathOf(dataRoot)
      val targets = List(db, os.Path(db.toString + "-wal"), os.Path(db.toString + "-shm"))
      val bytes = needle.getBytes(StandardCharsets.UTF_8)
      targets.exists { p =>
        os.isFile(p) && containsBytes(os.read.bytes(p), bytes)
      }

  private def containsBytes(haystack: Array[Byte], needle: Array[Byte]): Boolean =
    if needle.isEmpty || needle.length > haystack.length then false
    else
      val h = new String(haystack, StandardCharsets.ISO_8859_1)
      val n = new String(needle, StandardCharsets.ISO_8859_1)
      h.contains(n)

  // ── 键与校验（纯函数；公开的两条键推导供审计与片 1d 复用）────────────────

  /** 逻辑键 = `族:实体:方面`（分隔符 `:` 在两侧均被禁止，故映射是可逆的单射）。 */
  def logicalKeyOf(e: Entry): String =
    val fam = if e.family == null then "" else e.family.wire
    s"$fam:${nullToEmpty(e.entityId).trim}:${nullToEmpty(e.aspect).trim}"

  /** 条目级幂等键。**不含 windowKey**：同一条目从另一个窗口重来也仍然只生效一次。 */
  def idempotencyKeyOf(e: Entry): String =
    val (claimStored, fp) = redactedClaim(e)
    val material = List(
      logicalKeyOf(e),
      nullToEmpty(e.observedAt.toString),
      nullToEmpty(e.sourceMsgId).trim,
      claimStored,
      f"${e.confidence}%.6f",
      nullToEmpty(e.staleAfterDays.toString),
      optToEmpty(e.secretRef).trim,
      fp.getOrElse("")
    ).mkString("\u0000")
    sha256Hex(material)

  private def checkedWindowKey(raw: String): String =
    val k = nullToEmpty(raw).trim
    if k.isEmpty then throw StructuredMemoryError("windowKey must be non-empty")
    if k.length > 200 then throw StructuredMemoryError("windowKey must be at most 200 chars")
    if k.exists(_.isWhitespace) then throw StructuredMemoryError("windowKey must not contain whitespace")
    k

  /** 逐条校验；`entry[N]` 前缀是失败注入用例的判据（N 为 0 基序号）。 */
  private def normalize(idx: Int, e: Entry): Entry =
    def fail(m: String): Nothing = throw StructuredMemoryError(s"entry[$idx]: $m")
    if e == null then fail("entry is null")
    val entityId = nullToEmpty(e.entityId).trim
    val aspect = nullToEmpty(e.aspect).trim
    val claim = nullToEmpty(e.claim)
    val sourceMsgId = nullToEmpty(e.sourceMsgId).trim
    if e.family == null then fail("family is required")
    if entityId.isEmpty then fail("entityId must be non-empty")
    if entityId.contains(':') || entityId.contains('\n') then fail("entityId must not contain ':' or a newline")
    if aspect.isEmpty then fail("aspect must be non-empty")
    if aspect.contains(':') || aspect.contains('\n') then fail("aspect must not contain ':' or a newline")
    if claim.isEmpty then fail("claim must be non-empty")
    if claim.length > 4000 then fail("claim must be at most 4000 chars")
    if e.observedAt <= 0L then fail("observedAt must be a positive epoch-ms")
    if sourceMsgId.isEmpty then fail("sourceMsgId must be non-empty (every entry must trace back to a message)")
    if sourceMsgId.length > 200 then fail("sourceMsgId must be at most 200 chars")
    if e.confidence.isNaN || e.confidence < 0.0 || e.confidence > 1.0 then fail("confidence must be within [0,1]")
    if e.staleAfterDays < 1 || e.staleAfterDays > 3650 then fail("staleAfterDays must be within [1,3650]")
    e.copy(
      entityId = entityId,
      aspect = aspect,
      claim = claim,
      sourceMsgId = sourceMsgId,
      sessionId = e.sessionId.map(_.trim).filter(_.nonEmpty),
      secretRef = e.secretRef.map(_.trim).filter(_.nonEmpty)
    )

  /** 入库正文：先按调用方声明的凭据原值逐处打码，再做凭据形态正则打码。 */
  private def redactedClaim(e: Entry): (String, Option[String]) =
    val rawClaim = nullToEmpty(e.claim)
    e.credentialValue.map(_.trim).filter(_.nonEmpty) match
      case None => (Redaction.mask(rawClaim), None)
      case Some(secret) =>
        val marker = s"[REDACTED:credential:${Redaction.fingerprint(secret).take(12)}]"
        (Redaction.mask(rawClaim.replace(secret, marker)), Some(Redaction.fingerprint(secret)))

  private def batchHashOf(entries: List[Entry]): String =
    val material = entries
      .map { e =>
        if e == null then "null"
        else
          val (claimStored, fp) = redactedClaim(e)
          JsonObject(
            "logicalKey" -> (if e.family == null then "" else logicalKeyOf(e)).asJson,
            "claim" -> claimStored.asJson,
            "observedAt" -> e.observedAt.asJson,
            "sourceMsgId" -> nullToEmpty(e.sourceMsgId).trim.asJson,
            "confidence" -> e.confidence.asJson,
            "staleAfterDays" -> e.staleAfterDays.asJson,
            "sessionId" -> optToEmpty(e.sessionId).trim.asJson,
            "secretRef" -> optToEmpty(e.secretRef).trim.asJson,
            "valueFp" -> fp.getOrElse("").asJson
          ).asJson.noSpaces
      }
      .mkString("\n")
    sha256Hex(material)

  // ── 库与连接 ───────────────────────────────────────────────────────────

  private val FactColumns: String =
    "version_id, logical_key, family, entity_id, aspect, claim, observed_at, source_msg_id, session_id, " +
      "confidence, stale_after_days, secret_ref, value_fp, status, superseded_by, superseded_at, version_no, " +
      "window_key, applied_at"

  private val DdlStatements: List[String] = List(
    "CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    "CREATE TABLE IF NOT EXISTS extraction_windows(" +
      "window_key TEXT PRIMARY KEY, batch_hash TEXT NOT NULL, entry_count INTEGER NOT NULL, applied_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS facts(" +
      "version_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
      "logical_key TEXT NOT NULL, family TEXT NOT NULL, entity_id TEXT NOT NULL, aspect TEXT NOT NULL, " +
      "claim TEXT NOT NULL, observed_at INTEGER NOT NULL, source_msg_id TEXT NOT NULL, session_id TEXT, " +
      "confidence REAL NOT NULL, stale_after_days INTEGER NOT NULL, secret_ref TEXT, value_fp TEXT, " +
      "status TEXT NOT NULL CHECK(status IN ('active','superseded')), " +
      "superseded_by INTEGER, superseded_at INTEGER, " +
      "entry_idem TEXT NOT NULL, window_key TEXT NOT NULL REFERENCES extraction_windows(window_key), " +
      "version_no INTEGER NOT NULL, applied_at INTEGER NOT NULL)",
    // 「当前版本唯一」由库结构钉死（部分唯一索引），不靠查询约定。
    "CREATE UNIQUE INDEX IF NOT EXISTS ux_facts_active ON facts(logical_key) WHERE status='active'",
    "CREATE UNIQUE INDEX IF NOT EXISTS ux_facts_idem ON facts(entry_idem)",
    "CREATE UNIQUE INDEX IF NOT EXISTS ux_facts_key_version ON facts(logical_key, version_no)",
    "CREATE INDEX IF NOT EXISTS ix_facts_window ON facts(window_key, status)",
    "CREATE INDEX IF NOT EXISTS ix_facts_family ON facts(family, status, observed_at)",
    "CREATE INDEX IF NOT EXISTS ix_facts_observed ON facts(observed_at, status)",
    "CREATE INDEX IF NOT EXISTS ix_facts_source ON facts(source_msg_id)",
    "CREATE TABLE IF NOT EXISTS evolution_events(" +
      "event_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
      "target_id TEXT NOT NULL, " +
      "event_type TEXT NOT NULL CHECK(event_type IN ('phase_change','decision_made','blocker_cleared')), " +
      "summary TEXT NOT NULL, ts INTEGER NOT NULL, source_msg_id TEXT NOT NULL, session_id TEXT, " +
      "window_key TEXT NOT NULL REFERENCES extraction_windows(window_key), applied_at INTEGER NOT NULL)",
    "CREATE INDEX IF NOT EXISTS ix_events_target ON evolution_events(target_id, ts DESC)",
    "CREATE INDEX IF NOT EXISTS ix_events_window ON evolution_events(window_key)",
    "CREATE TABLE IF NOT EXISTS unlinked_mentions(" +
      "mention_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
      "mention_text TEXT NOT NULL, ts INTEGER NOT NULL, source_msg_id TEXT NOT NULL, session_id TEXT, " +
      "reason TEXT NOT NULL, " +
      "status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','claimed','archived-unlinked')), " +
      "window_key TEXT NOT NULL REFERENCES extraction_windows(window_key), applied_at INTEGER NOT NULL)",
    "CREATE INDEX IF NOT EXISTS ix_unlinked_status ON unlinked_mentions(status, ts DESC)",
    "CREATE TABLE IF NOT EXISTS proposed_cases(" +
      "case_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
      "trigger_text TEXT NOT NULL, source_text TEXT NOT NULL, reason TEXT NOT NULL, " +
      "status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','approved','rejected')), " +
      "window_key TEXT NOT NULL REFERENCES extraction_windows(window_key), applied_at INTEGER NOT NULL)",
    "CREATE INDEX IF NOT EXISTS ix_proposed_status ON proposed_cases(status, applied_at DESC)"
  )

  private val writeLocks =
    new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.locks.ReentrantLock]()

  private def ensureDriver(): Unit =
    Class.forName("org.sqlite.JDBC")
    ()

  private def writeLockFor(db: os.Path): java.util.concurrent.locks.ReentrantLock =
    val key = scala.util.Try(db.toIO.getCanonicalPath).getOrElse(db.toString)
    writeLocks.computeIfAbsent(key, _ => new java.util.concurrent.locks.ReentrantLock())

  private def writeConn[A](dataRoot: os.Path)(f: Connection => A): A =
    ensureDriver()
    val db = dbPathOf(dataRoot)
    os.makeDir.all(dirOf(dataRoot))
    val lock = writeLockFor(db)
    lock.lock()
    try
      val conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString)
      try
        // busy_timeout 必须先设：journal_mode 切换在别的连接持锁时会等这个超时。
        pragma(conn, "busy_timeout=10000")
        if pragma(conn, "journal_mode").toLowerCase != "wal" then pragma(conn, "journal_mode=WAL")
        pragma(conn, "synchronous=FULL")
        pragma(conn, "foreign_keys=ON")
        ensureSchema(conn)
        f(conn)
      finally conn.close()
    finally lock.unlock()

  /** schema 已就位时只读一条 `meta`（每次写不重跑 DDL，减少写锁争用）。 */
  private def ensureSchema(conn: Connection): Unit =
    val current = scala.util
      .Try(
        queryOne(conn, "SELECT value FROM meta WHERE key='schema_version'")(rs => rs.getInt(1))
      )
      .toOption
      .flatten
    if !current.contains(SchemaVersion) then initSchema(conn)

  private def readConn[A](db: os.Path)(f: Connection => A): A =
    ensureDriver()
    val cfg = new org.sqlite.SQLiteConfig()
    cfg.setReadOnly(true)
    val conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString, cfg.toProperties)
    try
      pragma(conn, "busy_timeout=10000")
      f(conn)
    finally conn.close()

  private def readAll(dataRoot: os.Path, sql: String, params: Seq[Any]): List[Fact] =
    val db = dbPathOf(dataRoot)
    if !os.isFile(db) then Nil
    else readConn(db)(conn => queryAll(conn, sql, params)(factOf))

  private def factOf(rs: ResultSet): Fact =
    Fact(
      versionId = rs.getLong("version_id"),
      logicalKey = rs.getString("logical_key"),
      family = Family.parse(rs.getString("family")).getOrElse(Family.Task),
      entityId = rs.getString("entity_id"),
      aspect = rs.getString("aspect"),
      claim = rs.getString("claim"),
      observedAt = rs.getLong("observed_at"),
      sourceMsgId = rs.getString("source_msg_id"),
      sessionId = Option(rs.getString("session_id")),
      confidence = rs.getDouble("confidence"),
      staleAfterDays = rs.getInt("stale_after_days"),
      secretRef = Option(rs.getString("secret_ref")),
      valueFingerprint = Option(rs.getString("value_fp")),
      status = rs.getString("status"),
      supersededBy = Option(rs.getObject("superseded_by")).map(_ => rs.getLong("superseded_by")),
      supersededAt = Option(rs.getObject("superseded_at")).map(_ => rs.getLong("superseded_at")),
      versionNo = rs.getInt("version_no"),
      windowKey = rs.getString("window_key"),
      appliedAt = rs.getLong("applied_at")
    )

  private def initSchema(conn: Connection): Unit =
    DdlStatements.foreach(s => exec(conn, s))
    execUpdate(conn, "INSERT OR REPLACE INTO meta(key, value) VALUES('schema_version', ?)", Seq(SchemaVersion.toString))

  /** 写事务以 IMMEDIATE 开启：写锁在事务第一条语句前就取到（多进程幂等的机制前提）。 */
  private def beginImmediate(conn: Connection): Unit = exec(conn, "BEGIN IMMEDIATE")

  private def pragma(conn: Connection, sql: String): String =
    val st = conn.createStatement()
    try
      // PRAGMA 的设置形态（`busy_timeout=…`）不返回结果集，取值形态（`journal_mode`）返回，
      // 故必须走 execute + getResultSet，不能假定 executeQuery。
      if st.execute("PRAGMA " + sql) then
        val rs = st.getResultSet
        if rs == null then ""
        else
          try if rs.next() then Option(rs.getString(1)).getOrElse("") else ""
          finally rs.close()
      else ""
    finally st.close()

  private def exec(conn: Connection, sql: String): Unit =
    val st = conn.createStatement()
    try st.execute(sql)
    finally st.close()

  private def execUpdate(conn: Connection, sql: String, params: Seq[Any] = Nil): Int =
    val ps = conn.prepareStatement(sql)
    try
      bind(ps, params)
      ps.executeUpdate()
    finally ps.close()

  private def queryOne[A](conn: Connection, sql: String, params: Seq[Any] = Nil)(f: ResultSet => A): Option[A] =
    val ps = conn.prepareStatement(sql)
    try
      bind(ps, params)
      val rs = ps.executeQuery()
      try if rs.next() then Some(f(rs)) else None
      finally rs.close()
    finally ps.close()

  private def queryAll[A](conn: Connection, sql: String, params: Seq[Any] = Nil)(f: ResultSet => A): List[A] =
    val ps = conn.prepareStatement(sql)
    try
      bind(ps, params)
      val rs = ps.executeQuery()
      val b = List.newBuilder[A]
      try while rs.next() do b += f(rs)
      finally rs.close()
      b.result()
    finally ps.close()

  private def bind(ps: PreparedStatement, params: Seq[Any]): Unit =
    params.zipWithIndex.foreach { (p, i) =>
      p match
        case null => ps.setObject(i + 1, null)
        case o: Option[?] => ps.setObject(i + 1, o.getOrElse(null))
        case s: String => ps.setString(i + 1, s)
        case l: Long => ps.setLong(i + 1, l)
        case i: Int => ps.setInt(i + 1, i)
        case d: Double => ps.setDouble(i + 1, d)
        case other => ps.setObject(i + 1, other)
    }

  private def nullToEmpty(s: String): String = if s == null then "" else s

  private def optToEmpty(s: Option[String]): String = if s == null then "" else s.getOrElse("")

  private def sha256Hex(s: String): String =
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(s.getBytes(StandardCharsets.UTF_8)).map(b => f"$b%02x").mkString

end StructuredMemoryStore
