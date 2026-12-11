package nebflow.core.project

import io.circe.Codec
import io.circe.derivation.{Configuration, ConfiguredCodec}
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.AtomicJson
import nebflow.core.tools.ToolError
import nebflow.shared.{MemoryMergeConfig, NebflowLogger, PathUtil}

import java.time.Instant

import scala.collection.mutable

/**
 * A unified-ledger entry (wire schema, three states).
 *
 * 🔴 **No `note` field**: the note timeline is **not on the entry** -- it is a separate
 * engine-side data face (the `note`-class events of [[TaskLedgerHistory]]), whose only
 * write path is the automatic append on every Mail from Nebula to that task's dispatcher.
 * The `Task` tool has **no** note parameter (structurally it cannot write one).
 * `withDefaults`: missing fields fall back to defaults (zero migration); unknown keys are
 * tolerated.
 */
case class TaskEntry(
  id: String,
  title: String,
  status: String = TaskLedgerStore.Status.Open,
  assignee: Option[String] = None, // node id | "dispatcher" | "author"
  nodeId: Option[String] = None, // -> optional one-way link to a Flow Map node
  links: List[String] =
    Nil, // free-form anchors (doc paths / commits / cross-ledger refs), **not validated for reachability**
  blocks: List[String] = Nil, // ids this entry **depends on** (the dependency gate reads only this field)
  parentId: Option[String] = None, // containment (sub-task), orthogonal to blocks
  project: Option[String] = None, // **free-form tag** (not a storage location -- the ledger is one instance-wide file)
  createdAt: Option[String] = None,
  updatedAt: Option[String] = None,
  closedAt: Option[String] = None, // when `closed` was reached
  completedAt: Option[String] = None, // when `completed` was reached
  // 阶段一新增可选字段（全部可选，withDefaults 向后兼容）
  branch: Option[String] = None,
  worktree: Option[String] = None,
  commit: Option[String] = None,
  delegateAddress: Option[String] = None,
  phase: Option[String] = None,
  blocker: Option[String] = None,
  nextAction: Option[String] = None,
  dueTime: Option[Long] = None,
  importance: Option[Int] = None,
  nextCheckAt: Option[Long] = None,
  lastEvidenceAt: Option[Long] = None,
  staleAfter: Option[Long] = None
)

object TaskEntry:
  given Configuration = Configuration.default.withDefaults
  given Codec[TaskEntry] = ConfiguredCodec.derived

/**
 * The top-level shape of `tasks-v2.json`: version + tasks + nextId (**byte-for-byte
 * isomorphic** with the two legacy ledgers).
 *
 * `nextId` = the **monotonic id watermark** (the last id handed out; 0 = none ever). A
 * missing key falls back to 0 (zero-migration read-in); **the legacy ledgers' watermarks
 * are NOT inherited** (this ledger starts at 0 ⇒ the first create = 1).
 */
case class TaskLedgerData(version: Int = 1, tasks: List[TaskEntry] = Nil, nextId: Int = 0)

object TaskLedgerData:
  given Configuration = Configuration.default.withDefaults
  given Codec[TaskLedgerData] = ConfiguredCodec.derived

/**
 * TaskLedgerStore -- the unified-ledger store (taskunify batch, 2026-09-24).
 *
 * Role: the **single state machine and persistence layer** of the `Task` tool (Nebula's
 * exclusive write face) -- replacing the retired `TaskListStore`
 * (`~/.nebflow/tasks.json`, the orchestration face) and `TaskBoardStore`
 * (`<workspace>/.nebflow/task-board.json`, the board face). One file replaces two:
 * **one ledger, one id space, one change-history file**.
 *
 * -- Physical shape (ruling L) --
 * A **single global file** `~/.nebflow/tasks-v2.json` (derived from `PathUtil.dataRoot` ⇒
 * isolated instances re-root and are test-isolated the same way). The top-level
 * `{version, tasks, nextId}` is **byte-for-byte isomorphic** with the two legacy ledgers
 * (reusing the current read/write primitives and rendering face keeps the change surface
 * minimal); entries carry a `project` field (a free-form tag, **not** a storage location --
 * the ledger is one instance-wide file). Attribution of a single entry is **filtered at
 * read time**, **no materialized view**.
 *
 * 🔴 **Zero deletion of the two legacy ledgers**: `~/.nebflow/tasks.json` and
 * `<ws>/.nebflow/task-board.json` (including their history files) stay **untouched, no
 * deletion, no overwrite**, kept as a **read-only archive** for later inspection; this
 * module does **not** read or write them. Watermarks are **not inherited** (this ledger
 * starts at 0; the first create = `max(∅,0)+1 = 1`).
 *
 * -- Three-state machine (ruling a①, replacing two four-state machines) --
 * `{open, closed, completed}` replaces `{open, in_progress, done, blocked}`.
 * - `open` → `completed` (achieved) / `open` → `closed` (voided / withdrawn)
 * - `closed` → `completed` = **legal** (an entry voided earlier turns out to have been
 *   achieved ⇒ promote it with `complete`, **rather than** creating a duplicate entry)
 * - `completed` = **terminal, no out-edges** (any out-edge is rejected)
 * - same-state write = no-op success (idempotent, including `completed→completed` /
 *   `closed→closed`)
 * - **no `in_progress`, no `blocked`**: progress and waiting are expressed on the note
 *   timeline, not as states. ⇒ the state machine is **total**: every entry is either still
 *   open, voided, or achieved.
 * - `update`'s `status` parameter is **deleted entirely** (the single channel is enforced
 *   at the schema level by "the parameter does not exist")
 *
 * -- Dependency gate (ruling `dep-escape`) --
 * `blocks` = the ids this entry **depends on**. `complete` is rejected while any dependency
 * has **not reached a terminal state** (`closed` AND `completed` **both count as closed** --
 * counting only one would let tasks in the other terminal state block downstream forever);
 * **`close` is never gated** (withdrawal is always available -- that is the escape hatch
 * when dependencies are stuck). Cycle detection (including self-dependency) and unknown
 * dependency ids are rejected.
 *
 * -- Sub-tasks (parentId) and dependencies (blocks) --
 * `parentId` = containment (a sub-task of ...; depth ≤5, cycles and unknown ids rejected);
 * `blocks` = ordering. The two are **orthogonal** and may coexist. A parent's state is
 * **never derived**: all sub-tasks reaching terminal does **not** auto-complete the parent,
 * and completing the parent does **not** rewrite the sub-tasks.
 *
 * -- id and lifecycle --
 * Ids are **never reused**: the ledger holds a monotonic watermark `nextId` ⇒ after an entry
 * is pruned its id is not handed to another task (an id always maps to exactly one task's
 * timeline). A terminal entry is pruned lazily **30 days after it reached terminal**, on the
 * **next `create`**; its change history stays readable after the prune (`show <id>` renders
 * the timeline in "archive hit" degraded mode, marked `[gone]`).
 *
 * -- Corruption tolerance --
 * Read corruption → empty view + WARN (zero side effects); write corruption → quarantine
 * rename to `tasks-v2.json.corrupt-<millis>` (all old bytes preserved) + continue on an
 * empty store (**never a silent overwrite**).
 *
 * -- Locking --
 * One in-instance lock: held for the whole mutation+persist (serialization covers the disk
 * write completing). No cross-process locking (single-host premise, the same trade-off as
 * the two legacy ledgers).
 */
class TaskLedgerStore private ():
  import TaskLedgerStore.*

  /** `def` not `val`: `PathUtil.dataRoot` can be re-rooted by tests (`setDataRoot`). */
  private def file: os.Path = PathUtil.dataRoot / FileName

  /**
   * Change history (a single global file; stateless, lock-free -- all appends happen
   * inside the fileLock section).
   */
  private val history = TaskLedgerHistory.open()

  /**
   * One in-instance lock (the same trade-off as the two legacy ledgers). The read path
   * takes no lock: AtomicJson swaps in atomically, so a reader only ever sees the old or
   * the new complete file.
   */
  private val fileLock = new Object

  // ------------------------------------------------------------------
  // Read / write primitives
  // ------------------------------------------------------------------

  private def readSync(): Either[String, Store] =
    if !os.exists(file) then Right(Store())
    else
      scala.util.Try(decode[Store](os.read(file))) match
        case scala.util.Success(Right(store)) => Right(store)
        case scala.util.Success(Left(err)) => Left(err.getMessage)
        case scala.util.Failure(e) => Left(e.getMessage)

  private def readViewSync(): Store =
    readSync() match
      case Right(store) => store
      case Left(reason) =>
        logger.warnSync(s"[taskledger] tasks-v2.json corrupted, read path degrades to empty view: $reason")
        Store()

  private def readForWriteSync(): (Store, Option[String]) =
    readSync() match
      case Right(store) => (store, None)
      case Left(reason) =>
        val quarantine = os.Path(s"${file}.corrupt-${System.currentTimeMillis()}")
        val renamed =
          try
            os.move(file, quarantine)
            Some(quarantine.last)
          catch case _: Exception => None
        logger.warnSync(
          s"[taskledger] tasks-v2.json corrupted ($reason) — quarantined to ${renamed.getOrElse("(rename failed, proceeding on empty store)")}, starting fresh store"
        )
        (Store(), renamed)

  private case class ActiveCacheSnapshot(key: String, block: String)
  @volatile private var activeSummaryCache: Option[ActiveCacheSnapshot] = None

  /** 使活跃任务列表快照缓存失效（成员或关键字段变更时调用）。 */
  def invalidateActiveCache(): Unit =
    activeSummaryCache = None

  private def writeSync(store: Store): Unit =
    AtomicJson.writeSync(file, store.asJson.noSpaces)
    invalidateActiveCache()

  private def notFound(store: Store, id: String): ToolError =
    val open = store.tasks.filter(_.status == Status.Open)
    val hint =
      if open.isEmpty then "(no open entries)"
      else open.map(e => s"#${e.id}[${e.status}] ${truncate(e.title, 40)}").mkString(", ")
    ToolError(s"""Task: no entry #$id. Open entries: $hint — pick an id from action=list. (${Codes.NotFound})""")

  // ------------------------------------------------------------------
  // Change-history writes
  // ------------------------------------------------------------------

  /**
   * Append one history event; success = "", failure = `" NOTE: history append failed
   * (<reason>)"`. The main operation does not fail because the history failed (the tool
   * call face is already recorded by ToolsLogWriter), but it **must be stated explicitly
   * on the result line** (never silently).
   */
  private def appendHistory(ev: TaskLedgerEvent): String =
    history.appendSync(ev).map(r => s" NOTE: history append failed ($r)").getOrElse("")

  /** Persist a delivery acceptance receipt in the unified task history under the task lock. */
  def recordDeliveryAcceptedSync(
    taskId: String,
    worktreeId: String,
    project: String,
    sourceSha: String,
    sourceBranch: String,
    integrationLine: String,
    acceptedBy: String,
    policyVersion: Int,
    gateTier: String,
    gateResult: String,
    targetBaseSha: String,
    mergeSha: Option[String],
    status: String,
    conflictFiles: List[String] = Nil
  ): Either[ToolError, String] = fileLock.synchronized {
    val now = nowStr
    val events = history.readFor(taskId, Int.MaxValue, _ => true).events
    val already = events.find(e => e.kind == TaskLedgerHistory.Kinds.DeliveryAccepted && e.worktreeId.contains(worktreeId) && e.sourceSha.contains(sourceSha))
    already match
      case Some(_) => Right(s"[OK] delivery-accepted already recorded for task #$taskId/worktree $worktreeId/source ${sourceSha.take(12)}.")
      case None =>
        val event = TaskLedgerEvent(
          at = now,
          kind = TaskLedgerHistory.Kinds.DeliveryAccepted,
          id = Some(taskId),
          actor = TaskLedgerHistory.Actors.System,
          detail = Some(s"status=$status; sourceBranch=$sourceBranch; integrationLine=$integrationLine; gateTier=$gateTier; gateResult=$gateResult; targetBaseSha=$targetBaseSha"),
          worktreeId = Some(worktreeId), project = Some(project), sourceSha = Some(sourceSha),
          sourceBranch = Some(sourceBranch), integrationLine = Some(integrationLine), acceptedBy = Some(acceptedBy),
          policyVersion = Some(policyVersion), gateTier = Some(gateTier), gateResult = Some(gateResult),
          targetBaseSha = Some(targetBaseSha), mergeSha = mergeSha, conflictFiles = conflictFiles
        )
        history.appendSync(event) match
          case None => Right(s"[OK] delivery-accepted recorded for task #$taskId/worktree $worktreeId.")
          case Some(reason) => Left(ToolError(s"Task: delivery-accepted ledger append failed: $reason (${Codes.Storage})"))
  }

  private def histNoteFor(id: String): String =
    s" History: ${history.file} (see it with action=show id=$id)."

  /** The existing result text for a prune. */
  private def pruneNoteOf(pruned: List[Entry], quarantined: Option[String]): String =
    (pruned.size, quarantined) match
      case (0, None) => ""
      case (n, None) => s" Pruned $n terminal entr${if n == 1 then "y" else "ies"} older than ${TerminalTtlDays}d."
      case (0, Some(q)) => s" NOTE: previous tasks-v2.json was corrupted — quarantined as $q; fresh ledger started."
      case (n, Some(q)) =>
        s" NOTE: previous tasks-v2.json was corrupted — quarantined as $q. Pruned $n stale terminal entries."

  private def pruneHistory(pruned: List[Entry]): String =
    pruned
      .map(e =>
        appendHistory(
          TaskLedgerEvent(
            at = nowStr,
            kind = TaskLedgerHistory.Kinds.Prune,
            id = Some(e.id),
            actor = TaskLedgerHistory.Actors.System,
            detail = Some(s"status=${e.status} title=${truncate(e.title, 80)}")
          )
        )
      )
      .mkString

  private def quarantineHistory(quarantined: Option[String]): String =
    quarantined
      .map(q =>
        appendHistory(
          TaskLedgerEvent(
            at = nowStr,
            kind = TaskLedgerHistory.Kinds.Quarantine,
            actor = TaskLedgerHistory.Actors.System,
            detail = Some(s"tasks-v2.json unreadable — quarantined as $q; fresh ledger started")
          )
        )
      )
      .getOrElse("")

  // ------------------------------------------------------------------
  // The six actions
  // ------------------------------------------------------------------

  /**
   * Shared create core (validation + write). Returns the created entry plus the banner
   * fragments (`depsNote + parentNote + extra`, in render order) that only the rendered
   * banner consumes. The pure id face for engine-side callers is `entry.id` -- read
   * straight off the entry, never parsed back out of the rendered banner (r2 P0 fix,
   * 2026-09-25: the banner string traveling as a task id poisoned slot keys, note
   * appends, receipt headers and session attachments -- the all-day TASK_NOT_FOUND of
   * that date).
   */
  private def createCore(
    title: String,
    assignee: Option[String] = None,
    nodeId: Option[String] = None,
    blocksRaw: Option[List[String]] = None,
    linksRaw: Option[List[String]] = None,
    parentId: Option[String] = None,
    project: Option[String] = None,
    actor: String = TaskLedgerHistory.Actors.Nebula,
    branch: Option[String] = None,
    worktree: Option[String] = None,
    commit: Option[String] = None,
    delegateAddress: Option[String] = None,
    phase: Option[String] = None,
    blocker: Option[String] = None,
    nextAction: Option[String] = None,
    dueTime: Option[Long] = None,
    importance: Option[Int] = None,
    nextCheckAt: Option[Long] = None,
    lastEvidenceAt: Option[Long] = None,
    staleAfter: Option[Long] = None
  ): Either[ToolError, (Entry, String)] = fileLock.synchronized {
    val links = linksRaw.map(normalizeLinks).getOrElse(Nil)
    val invalid =
      if title.trim.isEmpty then Some(ToolError(s"Task: create requires a non-empty `title`. (${Codes.Param})"))
      else
        checkTextLimit("title", Some(title), TitleWriteMaxChars, "Shorten the title (≤300 chars).")
          .orElse(checkLinks(links))
          .orElse(checkImportance(importance))
    invalid match
      case Some(err) => Left(err)
      case None =>
        val (base, quarantined) = readForWriteSync()
        val (store, pruned) = pruneTerminal(base)
        val blocks = blocksRaw.map(normalizeBlocks).getOrElse(Nil)
        val parent = parentId.map(_.trim).filter(_.nonEmpty)
        for
          _ <- checkBlockIds(store, blocks).toLeft(())
          _ <- checkParent(store, None, parent).toLeft(())
          nextId = nextNumId(store)
          now = nowStr
          nowMs = System.currentTimeMillis()
          entry = Entry(
            id = nextId.toString,
            title = title.trim,
            status = Status.Open,
            assignee = Some(assignee.map(_.trim).filter(_.nonEmpty).getOrElse(Assignee.Dispatcher)),
            nodeId = nodeId.map(_.trim).filter(_.nonEmpty),
            links = links,
            blocks = blocks,
            parentId = parent,
            project = project.map(_.trim).filter(_.nonEmpty),
            createdAt = Some(now),
            updatedAt = Some(now),
            branch = branch.map(_.trim).filter(_.nonEmpty),
            worktree = worktree.map(_.trim).filter(_.nonEmpty),
            commit = commit.map(_.trim).filter(_.nonEmpty),
            delegateAddress = delegateAddress.map(_.trim).filter(_.nonEmpty),
            phase = phase.map(_.trim).filter(_.nonEmpty),
            blocker = blocker.map(_.trim).filter(_.nonEmpty),
            nextAction = nextAction.map(_.trim).filter(_.nonEmpty),
            dueTime = dueTime,
            importance = importance,
            nextCheckAt = nextCheckAt,
            // 四刀·①（2026-12-10 作者令）：开账即记账——create 当刻就是第一份推进证据，
            // staleAfter 缺省 7 天（承诺的核验时限）；显式传参仍以传参为准。
            lastEvidenceAt = lastEvidenceAt.orElse(Some(nowMs)),
            staleAfter = staleAfter.orElse(Some(nowMs + StaleAfterDefaultMs))
          )
          _ <-
            writeSync(store.copy(tasks = store.tasks :+ entry, nextId = nextId))
            Right(())
        yield
          val depsNote = if blocks.nonEmpty then s" (deps: ${blocks.map("#" + _).mkString(", ")})" else ""
          val parentNote = parent.map(p => s" (parent: #$p)").getOrElse("")
          val extra = pruneNoteOf(pruned, quarantined) + quarantineHistory(quarantined) + pruneHistory(pruned) +
            appendHistory(
              TaskLedgerEvent(
                at = now,
                kind = TaskLedgerHistory.Kinds.Create,
                id = Some(entry.id),
                actor = actor,
                links = links,
                detail = Some(s"title=${truncate(entry.title, 120)}")
              )
            ) + histNoteFor(entry.id)
          (entry, depsNote + parentNote + extra)
        end for
    end match
  }

  /**
   * create: a new entry (status = `open`). Returns the RENDERED tool-face banner
   * (`[OK] Task created #N ...`) -- the human display string the `Task` tool hands its
   * caller, byte-identical to the pre-r2 form (author-approved face; changing it trips
   * the §16 gate). Engine-side callers that need the id use [[createSyncReturningId]].
   */
  def createSync(
    title: String,
    assignee: Option[String] = None,
    nodeId: Option[String] = None,
    blocksRaw: Option[List[String]] = None,
    linksRaw: Option[List[String]] = None,
    parentId: Option[String] = None,
    project: Option[String] = None,
    actor: String = TaskLedgerHistory.Actors.Nebula,
    branch: Option[String] = None,
    worktree: Option[String] = None,
    commit: Option[String] = None,
    delegateAddress: Option[String] = None,
    phase: Option[String] = None,
    blocker: Option[String] = None,
    nextAction: Option[String] = None,
    dueTime: Option[Long] = None,
    importance: Option[Int] = None,
    nextCheckAt: Option[Long] = None,
    lastEvidenceAt: Option[Long] = None,
    staleAfter: Option[Long] = None
  ): Either[ToolError, String] =
    createCore(
      title,
      assignee,
      nodeId,
      blocksRaw,
      linksRaw,
      parentId,
      project,
      actor,
      branch,
      worktree,
      commit,
      delegateAddress,
      phase,
      blocker,
      nextAction,
      dueTime,
      importance,
      nextCheckAt,
      lastEvidenceAt,
      staleAfter
    ).map {
      case (entry, bannerNotes) => renderedCreateBanner(entry, bannerNotes)
    }

  /**
   * create returning the PURE ledger id (engine face; r2 P0 fix, 2026-09-25). The
   * machine-facing counterpart of [[createSync]]: this id flows into dispatcher slot
   * bindings, note appends and receipt headers, so it must be `entry.id` alone -- never
   * the rendered banner (the banner stays the `Task` tool's display face only).
   */
  def createSyncReturningId(
    title: String,
    assignee: Option[String] = None,
    nodeId: Option[String] = None,
    blocksRaw: Option[List[String]] = None,
    linksRaw: Option[List[String]] = None,
    parentId: Option[String] = None,
    project: Option[String] = None,
    actor: String = TaskLedgerHistory.Actors.Nebula,
    branch: Option[String] = None,
    worktree: Option[String] = None,
    commit: Option[String] = None,
    delegateAddress: Option[String] = None,
    phase: Option[String] = None,
    blocker: Option[String] = None,
    nextAction: Option[String] = None,
    dueTime: Option[Long] = None,
    importance: Option[Int] = None,
    nextCheckAt: Option[Long] = None,
    lastEvidenceAt: Option[Long] = None,
    staleAfter: Option[Long] = None
  ): Either[ToolError, String] =
    createCore(
      title,
      assignee,
      nodeId,
      blocksRaw,
      linksRaw,
      parentId,
      project,
      actor,
      branch,
      worktree,
      commit,
      delegateAddress,
      phase,
      blocker,
      nextAction,
      dueTime,
      importance,
      nextCheckAt,
      lastEvidenceAt,
      staleAfter
    ).map(_._1.id)

  /**
   * The `[OK] Task created ...` banner, interpolation preserved verbatim from the
   * pre-r2 createSync body (`entry.id == nextId.toString`; `bannerNotes` is the
   * `depsNote + parentNote + extra` concatenation in the original render order, so the
   * rendered bytes are unchanged).
   */
  private def renderedCreateBanner(entry: Entry, bannerNotes: String): String =
    s"""[OK] Task created #${entry.id} [open @${entry.assignee.getOrElse("?")}] ${truncate(entry.title, 60)}$bannerNotes
       |Reach `completed` with action=complete; `closed` (voided) with action=close.""".stripMargin

  /**
   * update: **non-state fields only** (a state is reachable only through
   * `complete`/`close`; the `status` parameter was deleted entirely). An empty string =
   * clear (`assignee`/`nodeId`/`parentId`/`project`); `links`/`blocks` = **full
   * replacement** (`[]` clears).
   */
  def updateSync(
    id: String,
    title: Option[String] = None,
    assignee: Option[String] = None,
    nodeId: Option[String] = None,
    blocksRaw: Option[List[String]] = None,
    linksRaw: Option[List[String]] = None,
    parentId: Option[String] = None,
    project: Option[String] = None,
    actor: String = TaskLedgerHistory.Actors.Nebula,
    branch: Option[String] = None,
    worktree: Option[String] = None,
    commit: Option[String] = None,
    delegateAddress: Option[String] = None,
    phase: Option[String] = None,
    blocker: Option[String] = None,
    nextAction: Option[String] = None,
    dueTime: Option[Long] = None,
    importance: Option[Int] = None,
    nextCheckAt: Option[Long] = None,
    lastEvidenceAt: Option[Long] = None,
    staleAfter: Option[Long] = None
  ): Either[ToolError, String] = fileLock.synchronized {
    val (store, quarantined) = readForWriteSync()
    store.tasks.find(_.id == id) match
      case None => Left(notFound(store, id))
      case Some(existing) =>
        val newBlocks = blocksRaw.map(normalizeBlocks).getOrElse(existing.blocks)
        val newLinks = linksRaw.map(normalizeLinks).getOrElse(existing.links)
        val invalid =
          checkTextLimit("title", title, TitleWriteMaxChars, "Shorten the title (≤300 chars).")
            .orElse(checkLinks(newLinks))
            .orElse(checkImportance(importance.filter(_ != 0)))
        invalid match
          case Some(err) => Left(err)
          case None =>
            for
              _ <- checkBlockIds(store, newBlocks).toLeft(())
              _ <-
                // Cycle detection: run DFS over the "post-change" edge set (including self-dependency)
                val edgeSet = store.tasks.map(t => if t.id == existing.id then t.copy(blocks = newBlocks) else t)
                if hasCycle(edgeSet) then
                  Left(
                    ToolError(
                      s"Task: blocks update for #$id would create a dependency cycle (self-reference or loop). (${Codes.Cycle})"
                    )
                  )
                else Right(())
              newParent = parentId.map(_.trim).filter(_.nonEmpty).orElse(existing.parentId)
              _ <- checkParent(store, Some(existing), parentId.map(_.trim).filter(_.nonEmpty)).toLeft(())
              now = nowStr
              nowMs = System.currentTimeMillis()
              updated = existing.copy(
                title = title.map(_.trim).filter(_.nonEmpty).getOrElse(existing.title),
                assignee = assignee match
                  case Some(a) => Some(a.trim).filter(_.nonEmpty)
                  case None => existing.assignee,
                nodeId = nodeId match
                  case Some(n) => Some(n.trim).filter(_.nonEmpty)
                  case None => existing.nodeId,
                blocks = newBlocks,
                links = newLinks,
                parentId = parentId match
                  case Some(p) => Some(p.trim).filter(_.nonEmpty)
                  case None => existing.parentId,
                project = project match
                  case Some(p) => Some(p.trim).filter(_.nonEmpty)
                  case None => existing.project,
                branch = mergeOptStr(existing.branch, branch),
                worktree = mergeOptStr(existing.worktree, worktree),
                commit = mergeOptStr(existing.commit, commit),
                delegateAddress = mergeOptStr(existing.delegateAddress, delegateAddress),
                phase = mergeOptStr(existing.phase, phase),
                blocker = mergeOptStr(existing.blocker, blocker),
                nextAction = mergeOptStr(existing.nextAction, nextAction),
                dueTime = mergeOptLong(existing.dueTime, dueTime),
                importance = importance match
                  case Some(0) => None
                  case Some(v) => Some(v)
                  case None => existing.importance,
                nextCheckAt = mergeOptLong(existing.nextCheckAt, nextCheckAt),
                // 四刀·②（2026-12-10 作者令）：任何显式 update 都是「主人来过」的证据——
                // 缺省推进 lastEvidenceAt=now；显式传参仍以传参为准。引擎侧探针/心跳走
                // recordEvidenceSync，不经过此门，其「探针不得推进证据」纪律不变。
                lastEvidenceAt = lastEvidenceAt.orElse(Some(nowMs)),
                staleAfter = mergeOptLong(existing.staleAfter, staleAfter),
                updatedAt = Some(now)
              )
              _ <-
                writeSync(store.copy(tasks = store.tasks.map(t => if t.id == id then updated else t)))
                Right(())
            yield
              val qNote =
                quarantined.map(q => s" NOTE: previous tasks-v2.json was corrupted — quarantined as $q.").getOrElse("")
              val hist = appendHistory(
                TaskLedgerEvent(
                  at = now,
                  kind = TaskLedgerHistory.Kinds.Update,
                  id = Some(id),
                  actor = actor,
                  detail = Some(updateDetail(existing, updated))
                )
              )
              s"[OK] Task updated #$id$qNote$hist${histNoteFor(id)}"
        end match
    end match
  }

  /**
   * 引擎侧即时落盘（§1.3 裁定 a + 审核意见 #3）：仅接收结构化来源（delegate 终报结构化栏
   * 或主代理显式声明），解析不出留空、绝不猜测；`lastEvidenceAt` 默认 `None`，探针/心跳/派发
   * 不得推进它，仅显式核验时才更新。
   */
  def recordEvidenceSync(
    id: String,
    delegateAddress: Option[String] = None,
    branch: Option[String] = None,
    worktree: Option[String] = None,
    commit: Option[String] = None,
    phase: Option[String] = None,
    lastEvidenceAt: Option[Long] = None
  ): Either[ToolError, Unit] = fileLock.synchronized {
    val (store, _) = readForWriteSync()
    store.tasks.find(_.id == id) match
      case None => Left(notFound(store, id))
      case Some(existing) =>
        val now = nowStr
        val updated = existing.copy(
          delegateAddress = delegateAddress.map(_.trim).filter(_.nonEmpty).orElse(existing.delegateAddress),
          branch = branch.map(_.trim).filter(_.nonEmpty).orElse(existing.branch),
          worktree = worktree.map(_.trim).filter(_.nonEmpty).orElse(existing.worktree),
          commit = commit.map(_.trim).filter(_.nonEmpty).orElse(existing.commit),
          phase = phase.map(_.trim).filter(_.nonEmpty).orElse(existing.phase),
          lastEvidenceAt = lastEvidenceAt.orElse(existing.lastEvidenceAt),
          updatedAt = Some(now)
        )
        if updated == existing then Right(())
        else
          writeSync(store.copy(tasks = store.tasks.map(t => if t.id == id then updated else t)))
          Right(())
  }

  /**
   * 显式核验（审核意见 #3）：仅主代理显式完成核验时调用，推进 `lastEvidenceAt` 并可选更新状态字段。
   */
  def recordExplicitVerificationSync(
    id: String,
    phase: Option[String] = None,
    blocker: Option[String] = None,
    nextAction: Option[String] = None,
    verifiedAt: Long = System.currentTimeMillis()
  ): Either[ToolError, Unit] = fileLock.synchronized {
    val (store, _) = readForWriteSync()
    store.tasks.find(_.id == id) match
      case None => Left(notFound(store, id))
      case Some(existing) =>
        val now = nowStr
        val updated = existing.copy(
          phase = mergeOptStr(existing.phase, phase),
          blocker = mergeOptStr(existing.blocker, blocker),
          nextAction = mergeOptStr(existing.nextAction, nextAction),
          lastEvidenceAt = Some(verifiedAt),
          updatedAt = Some(now)
        )
        writeSync(store.copy(tasks = store.tasks.map(t => if t.id == id then updated else t)))
        Right(())
  }

  /**
   * complete: reach `completed` (achieved). **Legal from `open` and from `closed`**;
   * already `completed` = idempotent no-op success. Dependency gate: any dependency not
   * yet terminal ⇒ rejected.
   */
  def completeSync(
    id: String,
    actor: String = TaskLedgerHistory.Actors.Nebula
  ): Either[ToolError, String] = fileLock.synchronized {
    val (store, quarantined) = readForWriteSync()
    store.tasks.find(_.id == id) match
      case None => Left(notFound(store, id))
      case Some(existing) if existing.status == Status.Completed =>
        Right(s"[OK] Task #$id already completed at ${existing.completedAt.getOrElse("(unknown time)")} — no-op.")
      case Some(existing) =>
        checkDepsTerminal(store, existing.blocks, "complete", id) match
          case Some(err) => Left(err)
          case None =>
            val now = nowStr
            val updated = existing.copy(status = Status.Completed, completedAt = Some(now), updatedAt = Some(now))
            writeSync(store.copy(tasks = store.tasks.map(t => if t.id == id then updated else t)))
            val qNote =
              quarantined.map(q => s" NOTE: previous tasks-v2.json was corrupted — quarantined as $q.").getOrElse("")
            val hist = appendHistory(
              TaskLedgerEvent(
                at = now,
                kind = TaskLedgerHistory.Kinds.Complete,
                id = Some(id),
                actor = actor,
                detail = Some(s"${existing.status}→completed")
              )
            )
            Right(s"[OK] Task completed #$id ${existing.status}→completed$qNote$hist")
    end match
  }

  /**
   * close: reach `closed` (voided / withdrawn). Already `closed` = idempotent no-op
   * success; **rejected when `completed`** (terminal). 🔴 **The dependency gate never
   * applies to close** -- withdrawal is always available.
   */
  def closeSync(
    id: String,
    actor: String = TaskLedgerHistory.Actors.Nebula
  ): Either[ToolError, String] = fileLock.synchronized {
    val (store, quarantined) = readForWriteSync()
    store.tasks.find(_.id == id) match
      case None => Left(notFound(store, id))
      case Some(existing) if existing.status == Status.Completed =>
        Left(
          ToolError(
            s"Task: #$id is `completed` — the terminal state has no transitions out, so it cannot be closed. " +
              s"Achieved work is not withdrawable; create a new entry if you need one. (${Codes.Status})"
          )
        )
      case Some(existing) if existing.status == Status.Closed =>
        Right(s"[OK] Task #$id already closed at ${existing.closedAt.getOrElse("(unknown time)")} — no-op.")
      case Some(existing) =>
        val now = nowStr
        val updated = existing.copy(status = Status.Closed, closedAt = Some(now), updatedAt = Some(now))
        writeSync(store.copy(tasks = store.tasks.map(t => if t.id == id then updated else t)))
        val qNote =
          quarantined.map(q => s" NOTE: previous tasks-v2.json was corrupted — quarantined as $q.").getOrElse("")
        val hist = appendHistory(
          TaskLedgerEvent(
            at = now,
            kind = TaskLedgerHistory.Kinds.Close,
            id = Some(id),
            actor = actor,
            detail = Some(s"${existing.status}→closed")
          )
        )
        Right(s"[OK] Task closed #$id ${existing.status}→closed (voided/withdrawn)$qNote$hist")
    end match
  }

  /**
   * revive: a terminal entry (`completed` / `closed`) flips back to `open` (Mail
   * task-continuation batch, 2026-09-28 · the author's 10:49 order: a finished task is
   * CONTINUED through `Mail(task=N)` instead of refused).
   *
   * Semantics:
   *  - **legal from both terminal states** (`completed` and `closed` — a voided task the
   *    author re-orders is re-opened by the same primitive); the state flip clears
   *    `completedAt` / `closedAt` (the timestamps record "when a terminal state was
   *    reached"; a revived entry has reached none) and stamps `updatedAt`;
   *  - **audit face**: one `kind=revive` change-history event (never silent) + the
   *    author's verbatim note-timeline line [[ReviveNoteText]] — the fresh dispatcher
   *    session mounted by the revive reads it back as part of the inherited context
   *    (`from=engine`, engine-side system event class);
   *  - `already open` = no-op success (same-state idempotency, same family as
   *    `completeSync` / `closeSync`; the MailTool gate never routes an open entry here —
   *    a second continuation Mail takes the ordinary non-terminal path);
   *  - unknown id ⇒ `TASK_NOT_FOUND` (a pruned entry's object is gone — the
   *    non-continuable face stays an explicit error, unchanged);
   *  - a revived entry (`open`) is outside the terminal-prune predicate, so the lazy
   *    30-day cleanup cannot eat a task that came back.
   */
  def reviveSync(
    id: String,
    actor: String = TaskLedgerHistory.Actors.System
  ): Either[ToolError, String] = fileLock.synchronized {
    val (store, quarantined) = readForWriteSync()
    store.tasks.find(_.id == id) match
      case None => Left(notFound(store, id))
      case Some(existing) if existing.status == Status.Open =>
        Right(s"[OK] Task #$id is already open — nothing to revive, no-op.")
      case Some(existing) =>
        val prior = existing.status
        val now = nowStr
        val updated = existing.copy(status = Status.Open, closedAt = None, completedAt = None, updatedAt = Some(now))
        writeSync(store.copy(tasks = store.tasks.map(t => if t.id == id then updated else t)))
        val qNote =
          quarantined.map(q => s" NOTE: previous tasks-v2.json was corrupted — quarantined as $q.").getOrElse("")
        val hist = appendHistory(
          TaskLedgerEvent(
            at = now,
            kind = TaskLedgerHistory.Kinds.Revive,
            id = Some(id),
            actor = actor,
            detail = Some(s"$prior→open (Mail task continuation; context inherited)")
          )
        )
        // The note-timeline line (the author's verbatim body): appended in the same
        // critical section as the flip, so the revived entry never exists in a state
        // where the annotation is missing. A history-append failure does not roll the
        // flip back but it MUST be stated explicitly (never silently).
        val note = history
          .appendSync(
            TaskLedgerEvent(
              at = now,
              kind = TaskLedgerHistory.Kinds.Note,
              id = Some(id),
              actor = TaskLedgerHistory.Actors.System,
              from = Some(TaskLedgerHistory.Origins.Engine),
              text = Some(ReviveNoteText),
              detail = Some(s"chars=${ReviveNoteText.length} title=${truncate(existing.title, 60)}")
            )
          )
          .map(r => s" NOTE: revive note append failed ($r)")
          .getOrElse("")
        Right(s"[OK] Task revived #$id $prior→open (context inherited)$qNote$hist$note")
    end match
  }

  /**
   * list: render entries (state + dependencies). Optional exact filters
   * (status/assignee/project).
   *
   * project 过滤（面板退役台账泄漏微批 2026-10-18，#506）：过滤值 trim 后走
   * [[TaskLedgerStore.matchesProjectTag]] 单点——字段精确匹配 + **遗留编码回退**
   * （派发面 2026-10-18 前的条目把 tag 只写进标题前缀 `"stand — …"`、`project` 字段
   * 缺席，精确过滤因此返空——过滤字段错位修复）。空结果文案同样用 trim 后的值。
   */
  def listSync(
    status: Option[String] = None,
    assignee: Option[String] = None,
    project: Option[String] = None,
    nodeTerminal: Map[String, String] = Map.empty,
    limit: Int = 100,
    offset: Int = 0
  ): Either[ToolError, String] =
    val store = readViewSync()
    val projectTag = project.map(_.trim).filter(_.nonEmpty)
    val filtered = store.tasks
      .filter(t => status.forall(_ == t.status))
      .filter(t => assignee.forall(t.assignee.contains))
      .filter(t => projectTag.forall(matchesProjectTag(t, _)))
    if limit < 1 || limit > 500 then Left(ToolError(s"Task: list `limit` must be 1..500. (${Codes.Param})"))
    else if offset < 0 then Left(ToolError(s"Task: list `offset` must be ≥0. (${Codes.Param})"))
    else
      val scope = List(
        status.map(s => s"status=$s"),
        assignee.map(a => s"assignee=$a"),
        projectTag.map(p => s"project=$p")
      ).flatten.mkString(" ")
      val page = filtered.slice(offset, offset + limit)
      val lines = page.map(t => TaskLedgerRenderer.compactLine(t, store.tasks, nodeTerminal))
      val openCount = filtered.count(_.status == Status.Open)
      val scopeText = if scope.isEmpty then "all" else scope
      val header =
        s"Task ledger — total=${filtered.size} ($openCount open), offset=$offset, limit=$limit, returned=${page.size}"
      val tail =
        if offset + page.size < filtered.size then
          s"\nMore results: action=list offset=${offset + page.size} limit=$limit"
        else "\nEnd of results."
      Right(
        if page.isEmpty then s"$header; no entries on this page matching $scopeText.$tail"
        else s"$header matching $scopeText\n${lines.mkString("\n")}$tail"
      )
    end if

  end listSync

  /**
   * show: one entry's full fields + links + current dependency states + reverse
   * dependencies + parent chain / direct sub-entries + the note timeline. If the main
   * ledger no longer has the id but the history still does ⇒ "archive hit" degraded
   * rendering (**do not error out**).
   */
  def showSync(
    id: String,
    nodeTerminal: Map[String, String] = Map.empty
  ): Either[ToolError, String] =
    val store = readViewSync()
    val notes = history.readFor(id, TaskLedgerRenderer.TimelineNoteMaxVersions, TaskLedgerHistory.isNoteEvent)
    val states = history.readFor(id, TaskLedgerRenderer.TimelineStateMaxLines, ev => !TaskLedgerHistory.isNoteEvent(ev))
    store.tasks.find(_.id == id) match
      case Some(entry) =>
        Right(TaskLedgerRenderer.renderShow(entry, store.tasks, nodeTerminal, notes, states))
      case None =>
        if history.countLinesFor(id) > 0 then Right(TaskLedgerRenderer.renderArchived(id, store.tasks, notes, states))
        else Left(notFound(store, id))

  // ------------------------------------------------------------------
  // Note timeline (the engine-side only write path; the tool layer has no note parameter)
  // ------------------------------------------------------------------

  /**
   * The engine automatically appends one note-timeline record on **every Mail from
   * Nebula to that task's dispatcher**.
   *
   * Shape (ruling n ⓒ, structured) = `from` (origin domain) + timestamp (`at`) + body
   * excerpt. The per-item cap [[NoteCapChars]] = **16,000 characters** (taken from
   * `TaskBoardStore.scala:555`, abandoning the orchestration face's old 2,000 -- 🔴 a
   * **behaviour-visible change**). **Over-long bodies are chunked, never truncated**: the
   * body is split into several chunks at paragraph boundaries (the first carrying a
   * `(part k/n)` marker) and **the full text stays in the history** -- 🔴 "truncate and
   * drop" is forbidden (the legacy `TaskListStore`'s 2,000 cap rejected the write; here it
   * is accepted by chunking).
   *
   * Returns `Left` only when the entry does not exist or the history append failed (a
   * note's payload IS the history itself, so a silent success would lose the record).
   */
  def appendNoteSync(
    id: String,
    text: String,
    from: String = TaskLedgerHistory.Origins.Nebula,
    links: List[String] = Nil,
    actor: String = TaskLedgerHistory.Actors.Nebula
  ): Either[ToolError, String] = fileLock.synchronized {
    val body = text.trim
    if body.isEmpty then
      Left(ToolError(s"Task: note append requires a non-empty body (the Mail message). (${Codes.Param})"))
    else
      val store = readViewSync()
      store.tasks.find(_.id == id) match
        case None => Left(notFound(store, id))
        case Some(existing) =>
          val chunks = chunkNote(body, NoteCapChars)
          val now = nowStr
          var firstFailure: Option[String] = None
          chunks.zipWithIndex.foreach { case (chunk, i) =>
            val partMark = if chunks.size == 1 then "" else s" (part ${i + 1}/${chunks.size})"
            val ev = TaskLedgerEvent(
              at = now,
              kind = TaskLedgerHistory.Kinds.Note,
              id = Some(id),
              actor = actor,
              from = Some(from),
              text = Option(chunk + partMark),
              links = links,
              detail = Some(
                s"chars=${chunk.length}${if chunks.size == 1 then "" else s" of ${body.length}"} title=${truncate(existing.title, 60)}"
              )
            )
            history.appendSync(ev) match
              case Some(reason) if firstFailure.isEmpty => firstFailure = Some(reason)
              case _ => ()
          }
          firstFailure match
            case Some(reason) =>
              Left(
                ToolError(
                  s"Task: note for #$id could not be persisted — history append failed ($reason) at ${history.file}. " +
                    s"Nothing was recorded (the ledger is unchanged). Retry, or fix the path/permissions. (${Codes.History})"
                )
              )
            case None =>
              val segNote = if chunks.size == 1 then "" else s" (${chunks.size} segments)"
              Right(s"[OK] Task #$id note appended from=$from (${body.length} chars$segNote).${histNoteFor(id)}")
      end match
    end if
  }

  /**
   * A snapshot of all ledger entries (the read entry point; used for injection rendering
   * and attribution resolution).
   */
  def entriesSync(): List[TaskEntry] = readViewSync().tasks

  /** Fetch one entry by id (used for attribution resolution / TaskInfo). */
  def findSync(id: String): Option[TaskEntry] = readViewSync().tasks.find(_.id == id)

  /**
   * The one-line open summary injected globally (taskunify batch 2026-09-24, replacing
   * the data source of `TaskListStore.openSummaryLine`): the **Nebula face keeps an open
   * summary** (one of the read faces of ruling n) now pointing at the unified ledger. 🔴
   * The legacy `~/.nebflow/tasks.json` is **no longer read** by new code. No open entries
   * ⇒ "" (no resident noise line).
   */
  def openSummaryLine(): String =
    val store = readViewSync()
    val open = store.tasks.filter(_.status == Status.Open)
    if open.isEmpty then ""
    else
      val shown = open.take(5).map { t =>
        val proj = t.project.map(p => s"@$p").getOrElse("")
        s"#${t.id}[${t.status}] ${truncate(t.title, 40)}$proj"
      }
      val more = if open.size > 5 then s" (+${open.size - 5} more)" else ""
      val line =
        s"[Task] ${open.size} open task(s): ${shown.mkString(" | ")}$more — details: Task(action=list,status=open)"
      truncate(line, 600)

  /**
   * 压缩边界或成员变化时显式刷新活跃任务列表快照缓存。
   */
  def refreshActiveSummaryCache(cfg: MemoryMergeConfig = MemoryMergeConfig.current()): String =
    invalidateActiveCache()
    activeSummaryBlock(cfg)

  /**
   * 阶段一活跃任务列表注入（§1.2.1 + §5.2 + 审核意见 #1）：
   * - 确定性排序公式（默认不随每轮变化）：
   *   `score = wUrg * hasDue(1.0|0.0) + wImp * ((importance.getOrElse(3) - 1) / 4.0) + wRec * recency`
   *   其中 `wRec` 默认 `0.0`、`importance` 缺省 `3`、`dueTime` 缺省排在有 `dueTime` 之后；
   *   同分按 `dueTime` 升序（早到期优先），再按 `id` 数值升序 tie-break。
   * - 行内不放任何易变时间戳；
   * - 仅在成员/关键字段变更（`writeSync` 失效）或压缩边界（`refreshActiveSummaryCache`）时重排，
   *   其余轮次直接复用快照缓存，保证系统提示前缀逐字节稳定。
   */
  def activeSummaryBlock(
    cfg: MemoryMergeConfig = MemoryMergeConfig.Default,
    nowMs: Long = System.currentTimeMillis()
  ): String =
    val open = readViewSync().tasks.filter(_.status == Status.Open)
    if open.isEmpty then
      invalidateActiveCache()
      ""
    else
      val topN = cfg.resolvedActiveTopN
      val maxChars = cfg.resolvedActiveMaxChars
      val wUrg = cfg.resolvedUrgencyWeight
      val wImp = cfg.resolvedImportanceWeight
      val wRec = cfg.resolvedRecencyWeight
      val memberFp = open
        .map(t =>
          s"${t.id}:${t.title}:${t.phase.getOrElse("")}:${t.importance.getOrElse(3)}:${t.dueTime.getOrElse(0L)}:${t.project.getOrElse("")}:${t.delegateAddress.getOrElse("")}"
        )
        .mkString("|")
      val cacheKey = s"${PathUtil.dataRoot}|$topN|$maxChars|$wUrg|$wImp|$wRec|$memberFp"
      val cached = activeSummaryCache
      if wRec == 0.0 && cached.exists(_.key == cacheKey) then cached.get.block
      else
        def scoreOf(t: Entry): (Double, Long, Int) =
          val urg = if t.dueTime.isDefined then 1.0 else 0.0
          val imp = (t.importance.getOrElse(3).max(1).min(5) - 1) / 4.0
          val rec =
            if wRec <= 0.0 then 0.0
            else
              val lastTs = t.lastEvidenceAt
                .orElse(parseInstantMs(t.updatedAt))
                .orElse(parseInstantMs(t.createdAt))
                .getOrElse(0L)
              val ageMs = (nowMs - lastTs).max(0L)
              if ageMs <= 86400_000L then 1.0
              else if ageMs <= 7L * 86400_000L then 0.6
              else if ageMs <= 30L * 86400_000L then 0.3
              else 0.1
          val total = wUrg * urg + wImp * imp + wRec * rec
          // 降序排列：(total 越大越前, -dueTime 越大即 dueTime 越小越前, -id 越大即 id 越小越前)
          val dueKey = -t.dueTime.getOrElse(Long.MaxValue)
          val idKey = -t.id.toIntOption.getOrElse(Int.MaxValue)
          (total, dueKey, idKey)

        val ranked = open.sortBy(scoreOf)(using Ordering[(Double, Long, Int)].reverse).take(topN)
        // 🔴 行格式＝**既有注入契约**（TaskListReminderSpec / TaskListE2ESpec 钉住）：
        // `#{id}[{status}] {title≤40}`，阶段一的新字段一律**追加**在既有前缀之后，
        // 不改前缀形状——旧断言 `block.contains("#1[open] 写交付报告")` 逐字成立。
        val lines = ranked.map { t =>
          val phasePart = t.phase.map(p => s" [$p]").getOrElse("")
          val impPart = t.importance.map(i => s" P$i").getOrElse("")
          val projPart = t.project.map(p => s" @$p").getOrElse("")
          val delPart = t.delegateAddress.map(d => s" ($d)").getOrElse("")
          s"- #${t.id}[${t.status}] ${truncate(t.title, 40)}$phasePart$impPart$projPart$delPart"
        }

        // 指引尾串常驻（不因是否截断而消失）：既有契约要求记忆块始终给出
        // open 未完成查询入口；截断时另加 "+N more"。
        val listHint = "Task(action=list,status=open)"
        val headerPrefix = s"[Task] ${open.size} open task(s) — active top"
        val footerReserve = 128 + listHint.length
        var included = 0
        val body = new StringBuilder
        val iter = lines.iterator
        while iter.hasNext do
          val ln = iter.next()
          val candidateLen = headerPrefix.length + 40 + body.length + ln.length + 1 + footerReserve
          if candidateLen <= maxChars then
            if body.nonEmpty then body.append('\n')
            body.append(ln)
            included += 1
          else
            while iter.hasNext do iter.next()
        val remaining = open.size - included
        val morePart =
          if remaining > 0 then s"; +$remaining more — TaskSearch, or $listHint" else s" — details: $listHint"
        val header = s"$headerPrefix $included$morePart"
        val result = s"$header\n$body"
        val finalBlock = if result.length <= maxChars then result else result.take(maxChars - 1) + "…"
        if wRec == 0.0 then activeSummaryCache = Some(ActiveCacheSnapshot(cacheKey, finalBlock))
        finalBlock

  /** Read-only snapshot of all ledger tasks (for scheduler due-reminder evaluation). */
  def allTasksSync(): List[TaskEntry] = readViewSync().tasks

  /** Fresh, bounded reminder sourced directly from this ledger (never prompt snapshots). */
  def passiveReminderSummary(maxItems: Int = 5): String =
    val open = readViewSync().tasks.filter(_.status == Status.Open)
    if open.isEmpty then ""
    else
      val shown = open.take(maxItems).map { t =>
        val proj = t.project.map(p => s" [project:${truncate(p, 40)}]").getOrElse("")
        s"#${t.id} ${truncate(t.title, 80)}$proj"
      }
      s"${open.size} unfinished task(s) in the global Task ledger; showing ${shown.size}:\n" +
        shown.mkString("\n") + "\nQuery more with Task(action=list, status=\"open\", limit=100, offset=0)."

end TaskLedgerStore

// ---------------------------------------------------------------------------
// companion: constants / pure validators / singleton
// ---------------------------------------------------------------------------

object TaskLedgerStore:

  private[project] val logger = NebflowLogger.forName("nebflow.taskledger")

  /**
   * The unified ledger's physical path (the value fixed by ruling L; 🔴 **never
   * overwrite** `~/.nebflow/tasks.json`).
   */
  val FileName: String = "tasks-v2.json"

  /**
   * 派发面标题前缀的遗留项目 tag 定界符（`"<project> — <brief>"`；DelegateTool
   * createLedgerEntry / DeviceDelegate spawnLocalDelegate 2026-10-18 前的编码形态，
   * 字面含两侧空格 + U+2014）。**匹配单点 [[matchesProjectTag]] 专用**——改派发面
   * 前缀措辞时必须同步这里。
   */
  val LegacyTitleTagDelimiter: String = " — "

  /**
   * list 的 project 过滤判据单点（面板退役台账泄漏微批 2026-10-18，#506——
   * 「过滤字段错位」修复）：
   *   1. `project` 字段缺席（None / 空串）⇒ 回退匹配**遗留编码**：标题以
   *      `"<tag>" + [[LegacyTitleTagDelimiter]]` 开头。定界符带两侧空格 ⇒
   *      `stand` 不吃 `stand-website — …`（前缀名串扰封死）。
   *   2. 字段在场 ⇒ 精确相等（trim 后），**不再回退标题**——字段是权威，写坏了
   *      该改数据而不是让读面猜。
   * 大小写敏感：挂载名值域存在仅大小写异形的真实对（CZT / czt-project 同仓实证），
   * 折叠会串组。
   */
  private[project] def matchesProjectTag(entry: Entry, tag: String): Boolean =
    val wanted = tag.trim
    entry.project.map(_.trim).filter(_.nonEmpty) match
      case Some(p) => p == wanted
      case None => entry.title.startsWith(wanted + LegacyTitleTagDelimiter)
  end matchesProjectTag

  /** The three-state constants (the single source of the wire format, ruling a①). */
  object Status:
    val Open = "open"
    val Closed = "closed"
    val Completed = "completed"
    val all: Set[String] = Set(Open, Closed, Completed)

    /**
     * Terminal test (the single point of the dependency-gate criterion): **both terminal
     * states count as closed** -- `completed` (achieved) and `closed` (voided). Counting
     * only one would let tasks in the other terminal state block downstream forever.
     */
    def isTerminal(s: String): Boolean = s != Open
  end Status

  /** Reserved special values for assignee (a node id is used as the raw `NodeDef.id`). */
  object Assignee:
    val Dispatcher = "dispatcher"
    val Author = "author"

  /**
   * The `TASK_*` error-code family (centralized here; the tool layer and this file quote
   * the same source).
   */
  object Codes:
    val Param = "TASK_PARAM"
    val Status = "TASK_STATUS"
    val Blocked = "TASK_BLOCKED"
    val BlockUnknown = "TASK_BLOCK_UNKNOWN"
    val Cycle = "TASK_CYCLE"
    val ParentCycle = "TASK_PARENT_CYCLE"
    val ParentUnknown = "TASK_PARENT_UNKNOWN"
    val ParentDepth = "TASK_PARENT_DEPTH"
    val Forbidden = "TASK_FORBIDDEN"
    val NotFound = "TASK_NOT_FOUND"
    val History = "TASK_HISTORY"
    val Storage = "TASK_STORAGE"
    val NoAttachment = "TASKINFO_NO_ATTACHMENT"

  /** Terminal-entry retention (cleaned up lazily on `create`). */
  val TerminalTtlDays: Long = 30L

  /** 四刀·①（2026-12-10 作者令）：create 未显式设 staleAfter 时的缺省核验时限（7 天）。 */
  val StaleAfterDefaultMs: Long = 7L * 86_400_000L

  /**
   * The note-timeline line the Mail revive path appends on a revived task (Mail
   * task-continuation batch, 2026-09-28 · the author's 10:49 order, verbatim body).
   * The fresh dispatcher session reads it back as part of the inherited context.
   */
  val ReviveNoteText: String = "revived by Mail: context inherited, prior session torn down"

  /**
   * The per-note cap = **16,000 characters** (the value fixed by ruling n; taken from the
   * board face's current code at `TaskBoardStore.scala:555`, abandoning the orchestration
   * face's old 2,000). 🔴 **Behaviour-visible change**: the orchestration face's old 2,000
   * cap **rejected** an over-long note; this ledger instead **accepts it by chunking**
   * (the full text stays in the history) rather than rejecting the write.
   */
  val NoteCapChars: Int = 16_000

  /** The `title` cap for a single write (same value as both legacy faces: 300). */
  val TitleWriteMaxChars: Int = 300

  /** The `links` count cap (20 items × 300 chars each = 6 KB worst case). */
  val LinksWriteMax: Int = 20
  val LinkWriteMaxChars: Int = 300

  /** Maximum sub-task chain depth. */
  val ParentMaxDepth: Int = 5

  type Entry = TaskEntry
  val Entry = TaskEntry

  type Store = TaskLedgerData
  val Store = TaskLedgerData

  /** Singleton (a single global file ⇒ not per-workspace). */
  val instance: TaskLedgerStore = new TaskLedgerStore()

  def open(): TaskLedgerStore = instance

  /**
   * Task-title lookup for the panel task badge (taskbadge batch 2026-09-27).
   * **Failure-degrading by design**: attribution is display-only metadata, so any
   * read fault (corrupt ledger / IO error) degrades to `None` instead of failing
   * the caller (a session spawn / a session-list exit must never fail because a
   * badge title could not be read -- the no-attribution empty state is the
   * contract). Blocking file read: callers wrap in `IO.blocking`.
   */
  def titleOfSync(taskId: Option[String]): Option[String] =
    taskId.flatMap(id => scala.util.Try(open().findSync(id).map(_.title)).toOption.flatten)

  /**
   * Pure function: chunk a note body (**never truncate** -- an over-long body is split
   * into several chunks and the full text enters the history). The cut point prefers a
   * newline / whitespace boundary (to avoid cutting a word in half); if none is found it
   * hard-cuts at the cap.
   */
  private[project] def chunkNote(body: String, cap: Int): List[String] =
    if body.length <= cap then List(body)
    else
      val out = scala.collection.mutable.ListBuffer[String]()
      var rest = body
      while rest.length > cap do
        val window = rest.take(cap)
        val cut =
          val nl = window.lastIndexOf('\n')
          val sp = window.lastIndexOf(' ')
          if nl > cap / 2 then nl + 1 else if sp > cap / 2 then sp + 1 else cap
        out += rest.take(cut)
        rest = rest.drop(cut)
      if rest.nonEmpty then out += rest
      out.toList

  // ------------------------------------------------------------------
  // Pure validators
  // ------------------------------------------------------------------

  /**
   * The state-transition matrix (ruling a①). Same state = allowed as a no-op
   * (idempotent). `completed` has no out-edges; `closed → completed` is **legal**.
   */
  private[project] def isValidTransition(from: String, to: String): Boolean =
    (from, to) match
      case (f, t) if f == t => true // no-op (including the completed→completed idempotent case)
      case (Status.Open, Status.Completed) => true
      case (Status.Open, Status.Closed) => true
      case (Status.Closed, Status.Completed) =>
        true // ruling a①: an entry voided earlier turns out achieved ⇒ promote it
      case _ => false // completed→anything (terminal has no out-edges), etc.

  /**
   * Dependency-graph cycle detection (id → blocks edges; including self-dependency).
   * DFS + a recursion stack.
   */
  private[project] def hasCycle(tasks: List[Entry]): Boolean =
    val adj = tasks.map(t => t.id -> t.blocks.filter(_.nonEmpty)).toMap
    val visited = mutable.Set[String]()
    val recStack = mutable.Set[String]()

    def dfs(id: String): Boolean =
      visited += id
      recStack += id
      val found = adj.getOrElse(id, Nil).exists { n =>
        if !visited.contains(n) then dfs(n)
        else if recStack.contains(n) then true
        else false
      }
      recStack -= id
      found

    adj.keys.exists(id => !visited.contains(id) && dfs(id))
  end hasCycle

  /**
   * parentId chain cycle detection (including self-dependency): walking up the parent
   * edges, hitting yourself again is a cycle.
   */
  private[project] def hasParentCycle(tasks: List[Entry]): Boolean =
    val parentOf = tasks.map(t => t.id -> t.parentId.filter(_.nonEmpty)).toMap
    parentOf.keys.exists { start =>
      var cur = parentOf.getOrElse(start, None)
      var steps = 0
      var cyc = false
      val seen = mutable.Set[String](start)
      while cur.isDefined && !cyc && steps <= tasks.size + 1 do
        val c = cur.get
        if seen.contains(c) then cyc = true
        else
          seen += c
          cur = parentOf.getOrElse(c, None)
        steps += 1
      cyc
    }

  end hasParentCycle

  /**
   * parent chain depth (counting while walking up the parent edges; cycle prevention is
   * handled separately by [[hasParentCycle]]).
   */
  private[project] def parentDepth(tasks: List[Entry], id: String): Int =
    val parentOf = tasks.map(t => t.id -> t.parentId.filter(_.nonEmpty)).toMap
    var cur = parentOf.getOrElse(id, None)
    var d = 0
    val seen = mutable.Set[String](id)
    while cur.isDefined && d <= tasks.size + 1 do
      val c = cur.get
      if seen.contains(c) then cur = None
      else
        seen += c
        d += 1
        cur = parentOf.getOrElse(c, None)
    d

  /** Normalize the blocks list: trim whitespace, deduplicate. */
  private[project] def normalizeBlocks(raw: List[String]): List[String] =
    raw.map(_.trim).filter(_.nonEmpty).distinct

  /** Normalize the links list: trim whitespace, deduplicate (**no reachability check**). */
  private[project] def normalizeLinks(raw: List[String]): List[String] =
    raw.map(_.trim).filter(_.nonEmpty).distinct

  /** Write-side text-length validation. */
  private[project] def checkTextLimit(field: String, value: Option[String], max: Int, fix: String): Option[ToolError] =
    value.map(_.trim).filter(_.nonEmpty).filter(_.length > max).map { v =>
      ToolError(s"Task: `$field` is ${v.length} chars — the write-side limit is $max chars. $fix (${Codes.Param})")
    }

  /**
   * links capacity validation (item count + per-item length). Existence is not
   * validated.
   */
  private[project] def checkLinks(links: List[String]): Option[ToolError] =
    if links.size > LinksWriteMax then
      Some(
        ToolError(
          s"Task: too many `links` (${links.size}) — max $LinksWriteMax per entry. " +
            s"Keep the most relevant anchors (paths/commits/ids) and drop the rest. (${Codes.Param})"
        )
      )
    else
      links.find(_.length > LinkWriteMaxChars).map { l =>
        ToolError(
          s"Task: link '${truncate(l, 60)}' is ${l.length} chars — max $LinkWriteMaxChars per link. " +
            s"Use a path / commit hash / id, not free-form prose. (${Codes.Param})"
        )
      }

  /** Dependency id existence validation. */
  private[project] def checkBlockIds(store: Store, blocks: List[String]): Option[ToolError] =
    val known = store.tasks.map(_.id).toSet
    blocks.find(!known.contains(_)).map { unknown =>
      val knownList = if known.isEmpty then "(none — ledger is empty)" else known.map("#" + _).mkString(", ")
      ToolError(
        s"Task: dependency id '#$unknown' does not exist. Known ids: $knownList. " +
          s"Fix the id or drop it. (${Codes.BlockUnknown})"
      )
    }

  /**
   * Dependency gate (ruling `dep-escape`): on `complete`, everything in `blocks` must have
   * **reached either terminal state** (`closed` AND `completed` both count as closed).
   * **`close` never passes through this gate** (always available).
   */
  private[project] def checkDepsTerminal(
    store: Store,
    blocks: List[String],
    action: String,
    id: String
  ): Option[ToolError] =
    val open = blocks.flatMap(dep => store.tasks.find(_.id == dep)).filterNot(e => Status.isTerminal(e.status))
    if open.isEmpty then None
    else
      val listing = open.map(e => s"#${e.id}[${e.status}] ${truncate(e.title, 40)}").mkString(", ")
      Some(
        ToolError(
          s"Task: cannot $action #$id — dependency(ies) not terminal yet: $listing. " +
            s"Complete or close them first. (Withdrawing is the escape hatch: `close` is NEVER gated.) (${Codes.Blocked})"
        )
      )

  end checkDepsTerminal

  /**
   * parentId validation (on create / update): existence + cycle + depth ≤
   * `ParentMaxDepth`. `self` = the entry itself in an update scenario (to prevent setting
   * parent to itself or a descendant, which would form a cycle); in a `create` scenario
   * `None` is passed (the candidate entry is not registered yet, so a sentinel id takes
   * part in the depth computation).
   */
  private[project] def checkParent(store: Store, self: Option[Entry], parent: Option[String]): Option[ToolError] =
    parent match
      case None => None
      case Some(p) =>
        if !store.tasks.exists(_.id == p) then
          Some(ToolError(s"Task: parent id '#$p' does not exist. (${Codes.ParentUnknown})"))
        else if self.exists(_.id == p) then
          Some(ToolError(s"Task: parent cannot be the entry itself (#$p). (${Codes.ParentCycle})"))
        else if self.exists(e => isDescendant(store, p, e.id)) then
          // parent is a descendant of itself ⇒ a cycle (self → ... → p → self)
          Some(
            ToolError(
              s"Task: setting parent=#$p on #${self.get.id} would create a parent cycle (it is a descendant of this entry). (${Codes.ParentCycle})"
            )
          )
        else
          val candidate = self match
            case Some(e) => store.tasks.map(t => if t.id == e.id then t.copy(parentId = Some(p)) else t)
            case None => store.tasks :+ Entry(id = NewEntrySentinel, title = "(new)", parentId = Some(p))
          val focus = self.map(_.id).getOrElse(NewEntrySentinel)
          if hasParentCycle(candidate) then
            Some(ToolError(s"Task: setting parent=#$p would create a parent cycle. (${Codes.ParentCycle})"))
          else
            val d = parentDepth(candidate, focus)
            if d > ParentMaxDepth then
              Some(ToolError(s"Task: parent chain depth $d exceeds the max of $ParentMaxDepth. (${Codes.ParentDepth})"))
            else None

  /**
   * The sentinel id for a new entry (only participates in the parent-depth candidate
   * set; never persisted).
   */
  private[project] val NewEntrySentinel: String = "(new)"

  /**
   * Whether `candidate` is a descendant of `ancestor` (the test walks up the parent
   * edges).
   */
  private[project] def isDescendant(store: Store, candidate: String, ancestor: String): Boolean =
    val parentOf = store.tasks.map(t => t.id -> t.parentId.filter(_.nonEmpty)).toMap
    var cur = parentOf.getOrElse(candidate, None)
    var found = false
    var steps = 0
    while cur.isDefined && !found && steps <= store.tasks.size + 1 do
      if cur.get == ancestor then found = true
      else cur = parentOf.getOrElse(cur.get, None)
      steps += 1
    found

  private[project] def truncate(s: String, max: Int): String =
    if s.length <= max then s else s.take(max) + "…"

  private[project] def nowStr: String = Instant.now().toString

  private[project] def parseInstantMs(isoOpt: Option[String]): Option[Long] =
    isoOpt.flatMap(s => scala.util.Try(Instant.parse(s).toEpochMilli).toOption)

  private[project] def formatUtcDate(epochMs: Long): String =
    java.time.Instant.ofEpochMilli(epochMs).toString.take(10)

  private[project] def checkImportance(imp: Option[Int]): Option[ToolError] =
    imp.flatMap { v =>
      if v >= 1 && v <= 5 then None
      else Some(ToolError(s"Task: importance must be between 1 and 5 (got $v). (${Codes.Param})"))
    }

  private[project] def mergeOptStr(existing: Option[String], incoming: Option[String]): Option[String] =
    incoming match
      case Some(v) => Some(v.trim).filter(_.nonEmpty)
      case None => existing

  private[project] def mergeOptLong(existing: Option[Long], incoming: Option[Long]): Option[Long] =
    incoming match
      case Some(v) if v <= 0L => None
      case Some(v) => Some(v)
      case None => existing

  /**
   * The change summary for an update (non-state fields only; a state is reachable only
   * through complete/close ⇒ no state is recorded here).
   */
  private[project] def updateDetail(before: Entry, after: Entry): String =
    val fields = scala.collection.mutable.ListBuffer[String]()
    if after.title != before.title then fields += "title"
    if after.assignee != before.assignee then fields += "assignee"
    if after.nodeId != before.nodeId then fields += "nodeId"
    if after.blocks != before.blocks then fields += "blocks"
    if after.links != before.links then fields += "links"
    if after.parentId != before.parentId then fields += "parentId"
    if after.project != before.project then fields += "project"
    if after.branch != before.branch then fields += "branch"
    if after.worktree != before.worktree then fields += "worktree"
    if after.commit != before.commit then fields += "commit"
    if after.delegateAddress != before.delegateAddress then fields += "delegateAddress"
    if after.phase != before.phase then fields += "phase"
    if after.blocker != before.blocker then fields += "blocker"
    if after.nextAction != before.nextAction then fields += "nextAction"
    if after.dueTime != before.dueTime then fields += "dueTime"
    if after.importance != before.importance then fields += "importance"
    if after.nextCheckAt != before.nextCheckAt then fields += "nextCheckAt"
    if after.lastEvidenceAt != before.lastEvidenceAt then fields += "lastEvidenceAt"
    if after.staleAfter != before.staleAfter then fields += "staleAfter"
    if fields.isEmpty then "no-op (nothing changed)" else s"changed: ${fields.mkString(", ")}"

  /**
   * The next id (**monotonic watermark**, ids never reused): `max(max of the existing
   * numeric ids, the persisted watermark nextId) + 1`. Legacy watermarks are **not
   * inherited** (this ledger starts at 0 ⇒ the first create = 1).
   */
  private[project] def nextNumId(store: Store): Int =
    math.max(store.tasks.flatMap(_.id.toIntOption).maxOption.getOrElse(0), store.nextId) + 1

  /**
   * Lazy cleanup of terminal entries (more than 30 days since reaching terminal; kept
   * conservatively if parsing fails). Returns (after cleanup, the pruned entries) -- "an
   * entry dying" is itself traced, and the history file is never touched.
   */
  private[project] def pruneTerminal(store: Store): (Store, List[Entry]) =
    val cutoff = Instant.now().minusSeconds(TerminalTtlDays * 24 * 3600)
    def terminalAt(t: Entry): Option[Instant] =
      val raw =
        if t.status == Status.Completed then t.completedAt.orElse(t.closedAt) else t.closedAt.orElse(t.completedAt)
      raw.flatMap(s => scala.util.Try(Instant.parse(s)).toOption)
    val (expired, kept) = store.tasks.partition { t =>
      Status.isTerminal(t.status) && terminalAt(t).exists(_.isBefore(cutoff))
    }
    (store.copy(tasks = kept), expired)
end TaskLedgerStore
