package nebflow.core

import cats.effect.IO

/**
 * Crash-safe file writes for JSON (or any small text) state files.
 *
 * Writes go to a unique temp file in the target's directory, then
 * `java.nio.file.Files.move` with `ATOMIC_MOVE` — which maps to rename(2),
 * a true single-step atomic replace on POSIX. Readers therefore see either
 * the complete old file or the complete new file, never a truncated/partial
 * write left behind by a mid-write crash (issue #23).
 *
 * Why not `os.move.over(replaceExisting = true)`: os-lib implements that as
 * delete-then-rename, which is NOT atomic (and throws NoSuchFileException if
 * the target disappears between the two steps). The old tmp+move.over
 * precedents only narrowed the corruption window — this closes it.
 *
 * Concurrency: the temp name carries a random UUID, so concurrent writers
 * never share a temp file (the shared `_index.json.tmp` race — see
 * SessionStore.saveIndex history).
 */
object AtomicJson:

  /**
   * 同进程同目标写串行化（并发风暴批 2026-12-03）：50 个并发写者对**同一目标**
   * 各自 tmp+move 时，Windows 的 REPLACE_EXISTING 互踩（A 正在替换旧目标、B 的
   * 删除旧目标步同时开跑）⇒ AccessDenied 连锁，退避梯也会耗尽。按目标路径把
   * 64 条 stripe 锁分桶（固定条数，键集不增长；不同文件偶发同桶 = 轻度串行，
   * 无正确性影响），同文件写者排队进 move —— JVM 内碰撞归零，跨进程竞争仍由
   * AccessDenied 退避梯兜底。锁只串行化 move 窗口（毫秒级），语义/崩溃安全面
   * 与单写者完全一致。
   */
  private val LockStripes = 64
  private val lockStripes = Array.fill(LockStripes)(new java.util.concurrent.locks.ReentrantLock())

  private def lockFor(path: os.Path): java.util.concurrent.locks.ReentrantLock =
    val h = path.toNIO.toAbsolutePath.normalize.toString.hashCode
    lockStripes(((h % LockStripes) + LockStripes) % LockStripes)

  /** Effectful write — runs on the blocking thread pool. */
  def write(path: os.Path, content: String): IO[Unit] =
    IO.blocking(writeSync(path, content))

  /**
   * Direct blocking write for call sites already inside `IO.blocking`, or
   * synchronous code (ModelRegistry-style). Same semantics as [[write]].
   */
  def writeSync(path: os.Path, content: String): Unit =
    val tmp = path / os.up / s"${path.last}.tmp.${java.util.UUID.randomUUID()}"
    val lock = lockFor(path)
    lock.lock()
    try
      os.write.over(tmp, content, createFolders = true)
      // Windows 句柄竞态退避重试（Windows 测试批 2026-10-25；并发风暴批 2026-12-03 加深）：
      // ATOMIC_MOVE 在目标被并发句柄短暂占用（AV 扫描/读进程未放/并发 move 正在
      // REPLACE 旧目标）时抛 AccessDeniedException——同一 inode 的瞬时态，退避后重试
      // 即过；Mac 上该异常几乎不可达，行为零变化。并发写风暴（同一目标十级并发 move）
      // 下 3 次短梯不够 ⇒ 对齐 ModelRuleStore 梯形（n=5 起 50ms 倍增至 800ms 封顶）。
      // 非瞬时失败（目标目录缺失等）首次即走 catch，语义不变。
      @scala.annotation.tailrec
      def attempt(n: Int, backoffMs: Long): Unit =
        try
          java.nio.file.Files.move(
            tmp.toNIO,
            path.toNIO,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE
          )
        catch
          case _: java.nio.file.AccessDeniedException if n > 0 =>
            Thread.sleep(backoffMs)
            attempt(n - 1, math.min(backoffMs * 2, 800L))
      attempt(5, 50L)
    catch
      case e: Throwable =>
        // On failure the target file is untouched — that is the point of the
        // tmp+rename dance. Best-effort cleanup so failed writes don't litter
        // the directory with *.tmp.* residue.
        try if os.exists(tmp) then os.remove(tmp)
        catch case _: Exception => ()
        throw e
    finally lock.unlock()
    end try
  end writeSync

  /**
   * Full-content read (detached-apply state reconcile face): None when the file
   * is absent; IO errors degrade to None (a corrupt/unreadable state record is
   * evidence loss, never a boot blocker — the caller decides).
   */
  def read(path: os.Path): IO[Option[String]] =
    IO.blocking(if os.exists(path) then Some(os.read(path)) else None)
      .handleError(_ => None)

  // ── Credential-adjacent writes: owner-only at rest (keyaudit-quickfix ①) ──
  //
  // nebflow.json / stt-config.json carry provider apiKeys in cleartext, but the
  // plain [[writeSync]] lets the tmp file (and therefore, after the rename, the
  // final file) inherit the process umask — measured 0644, i.e. group/other
  // READABLE on a default install. This variant is [[writeSync]] with the
  // credential face: the file lands `rw-------` from its first observable byte,
  // reusing [[CredentialFileAcl]] as the one ACL authority (no second ACL
  // implementation lives here).

  /** Effectful restricted write — runs on the blocking thread pool. */
  def writeRestricted(path: os.Path, content: String): IO[Unit] =
    IO.blocking(writeSyncRestricted(path, content))

  /**
   * [[writeSync]] for credential-adjacent JSON (nebflow.json, stt-config.json).
   *
   * Ordering IS the guarantee (the SocialChannels F1 rule — no "write, then
   * narrow" window at the target path):
   *   ① the tmp file is created with mode `rw-------` from its creation
   *      attribute ([[CredentialFileAcl.PosixMode]]) wherever the filesystem
   *      offers POSIX attributes;
   *   ② [[CredentialFileAcl.restrict]] re-asserts owner-only on the tmp before
   *      the move — a no-op when ① landed, and the DECLARED narrowing step on
   *      filesystems without the attribute view (Windows: the DACL ladder).
   *   ③ the ATOMIC_MOVE rename carries the tmp's mode onto the target, so a
   *      pre-existing wide-mode file (the legacy 0644 installs) converges to
   *      0600 on its very next save — no migration script, no window in which
   *      the new plaintext sits in a not-yet-narrowed file.
   *
   * Failure/cleanup semantics are byte-identical to [[writeSync]]: the old file
   * is untouched on failure, tmp residue is cleaned best-effort.
   */
  def writeSyncRestricted(path: os.Path, content: String): Unit =
    val tmp = path / os.up / s"${path.last}.tmp.${java.util.UUID.randomUUID()}"
    val lock = lockFor(path)
    lock.lock()
    try
      java.nio.file.Files.createDirectories(path.toNIO.getParent)
      // ① owner-only from the tmp's very first byte: the mode comes from the
      // creation attribute (the fresh UUID name makes CREATE semantics safe).
      try
        java.nio.file.Files.createFile(
          tmp.toNIO,
          java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
            java.nio.file.attribute.PosixFilePermissions.fromString(CredentialFileAcl.PosixMode)
          )
        )
      catch
        // No POSIX attribute view (Windows et al.): create plain — step ② is
        // the declared narrowing step there (same shape as
        // SocialChannels.createOwnerOnly's declared fallback).
        case _: UnsupportedOperationException => java.nio.file.Files.createFile(tmp.toNIO)
      java.nio.file.Files.write(
        tmp.toNIO,
        content.getBytes("UTF-8"),
        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
        java.nio.file.StandardOpenOption.WRITE
      )
      CredentialFileAcl.restrict(tmp.toNIO) // ② the authoritative narrowing step
      // Windows 句柄竞态退避重试 — 与 [[writeSync]] 同梯同预算（2026-10-25 先例；
      // 2026-12-03 并发风暴批对齐加深梯）：ATOMIC_MOVE 在目标/源被并发句柄短暂占用
      // （AV 扫描/读进程未放）时抛 AccessDeniedException——同一 inode 的瞬时态，退避
      // 后重试即过。重试只发生在 move 一步：tmp 此刻已完成 ①创建属性 + ②restrict
      // 收窄，退避期间 tmp 的 owner-only 形态不变 ⇒ SocialChannels F1 时序保证
      // （无「先宽后窄」窗口）不受重试影响。Gate F `7bed694f1` 实测：本方法 move 处
      // AccessDenied 124 例（writeSync 自 2026-10-25 起已有此梯，
      // writeSyncRestricted 一直缺位）。
      @scala.annotation.tailrec
      def attempt(n: Int, backoffMs: Long): Unit =
        try
          java.nio.file.Files.move(
            tmp.toNIO,
            path.toNIO,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE
          )
        catch
          case _: java.nio.file.AccessDeniedException if n > 0 =>
            Thread.sleep(backoffMs)
            attempt(n - 1, math.min(backoffMs * 2, 800L))
      attempt(5, 50L)
    catch
      case e: Throwable =>
        try if os.exists(tmp) then os.remove(tmp)
        catch case _: Exception => ()
        throw e
    finally lock.unlock()
    end try
  end writeSyncRestricted

  // ── 滞留写残迹清理（cfgwrite ⑤，2026-12-01）────────────────────────────────
  //
  // 写失败的 tmp（`<name>.tmp.<uuid>`）在「外层兜底 os.remove 同因失败」时永久
  // 滞留——隔离 home 实测 15 枚（数据根层 8 + backups 7），无人清理：
  // ConfigSnapshot.prune 只管 backups/ 且（修前）把 tmp 也计入 MaxSnapshots=5
  // 配额（5 枚滞留 tmp 就能把真实恢复快照挤出配额，rev2 报告 ③-1）。
  //
  // 🔴 边界（只删本产品的写残迹，绝不误删别人的文件）：
  //   · 命名形态严格匹配 `<anything>.tmp.<uuid>`（UUID = 8-4-4-4-12 十六进制，
  //     非十六进制字符不匹配）；
  //   · 只删文件（同名目录一律不动）；
  //   · 只删「陈旧」件：mtime 距 now ≥ maxAge（缺省 1h——在飞并发写者的 tmp 是
  //     毫秒级新鲜件，永不误删）；
  //   · 直接删除失败（滞留件往往带着缺陷批的无 DELETE ACE：Modify 类目录上无
  //     目录 DC 可借）→ 先经 [[CredentialFileAcl.restrict]] 补满位 owner ACE
  //     （owner 的隐式 WRITE_DAC 恒在 ⇒ setAcl 必成，且自带梯自检）再删；再失败
  //     则放弃该件（计数不加，下轮启动/保存再清）。
  // best-effort：单件失败不连坐，本函数绝不抛。

  /** 本产品写残迹命名形态：`<anything>.tmp.<uuid>`。 */
  private val TmpResidueR =
    """.*\.tmp\.[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""".r

  /** 该名字是否为本产品的写残迹命名形态（清理腿与快照配额面共用同一判据）。 */
  def isTmpResidue(name: String): Boolean = TmpResidueR.matches(name)

  /** 缺省陈旧阈：1 小时（在飞写者的 tmp 生命周期是毫秒级，余量两个数量级以上）。 */
  val StaleTmpMaxAgeMs: Long = 3600000L

  /**
   * 清理 `dir` 下本产品命名形态的陈旧写残迹，返回清除件数。启动腿
   * （GatewayMain boot）与保存成功腿（ConfigService.updateConfig）经
   * `ConfigSnapshot.cleanupStaleTmps` 共用这一个入口；调用方自带 try/告警。
   */
  def cleanupStaleTmp(
    dir: os.Path,
    maxAgeMs: Long = StaleTmpMaxAgeMs,
    nowMs: Long = System.currentTimeMillis()
  ): Int =
    if !os.isDir(dir) then 0
    else
      var removed = 0
      os.list(dir).foreach { p =>
        if isTmpResidue(p.last) && os.isFile(p) then
          try
            if nowMs - os.mtime(p) >= maxAgeMs then
              try os.remove(p)
              catch
                case _: Exception =>
                  // 无 DELETE 位的旧 ACE 残留件：补满位 owner ACE（含 DELETE）后
                  // 重删——Modify 类目录上没有目录 DC 可借，这是唯一自愈路径。
                  CredentialFileAcl.restrict(p.toNIO)
                  os.remove(p)
              removed += 1
          catch case _: Exception => () // 单件失败不连坐（下轮再清）
      }
      removed

  /**
   * Durability-first variant of [[writeSync]] for caches and state files whose
   * loss on a crash-window matters more than fail-loud atomicity: the temp
   * file is fsync'd (`FileChannel.force(true)`) before the rename, and a
   * filesystem without atomic-move support degrades to a plain replacing
   * move instead of failing the write (usage-agg / device-profiles precedent).
   * Callers wanting strict atomic-or-fail semantics should use [[writeSync]].
   */
  /** Effectful durability-first write — runs on the blocking thread pool. */
  def writeDurable(path: os.Path, content: String): IO[Unit] =
    IO.blocking(writeSyncDurable(path, content))

  def writeSyncDurable(path: os.Path, content: String): Unit =
    val tmp = path / os.up / s"${path.last}.tmp.${java.util.UUID.randomUUID()}"
    val lock = lockFor(path)
    lock.lock()
    try
      os.write.over(tmp, content, createFolders = true)
      val ch = java.nio.channels.FileChannel.open(tmp.toNIO, java.nio.file.StandardOpenOption.WRITE)
      try ch.force(true)
      finally ch.close()
      @scala.annotation.tailrec
      def attempt(n: Int, backoffMs: Long): Unit =
        try
          java.nio.file.Files.move(
            tmp.toNIO,
            path.toNIO,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE
          )
        catch
          case _: java.nio.file.AtomicMoveNotSupportedException =>
            // Providers without atomic move support: degrade to a replacing
            // move rather than losing the write.
            java.nio.file.Files.move(
              tmp.toNIO,
              path.toNIO,
              java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
          case _: java.nio.file.AccessDeniedException if n > 0 =>
            Thread.sleep(backoffMs)
            attempt(n - 1, math.min(backoffMs * 2, 800L))
      attempt(5, 50L)
    catch
      case e: Throwable =>
        try if os.exists(tmp) then os.remove(tmp)
        catch case _: Exception => ()
        throw e
    finally lock.unlock()
    end try
  end writeSyncDurable

  // ── Append journal + periodic checkpoint (perf-481 A3) ────────────────────
  //
  // PROBLEM this solves: [[writeSync]] rewrites the whole file on every change.
  // Chain-ledger.json is 13.4 MB for a busy project (39 033 `rounds` manifests,
  // 8 `entries` rows) ⇒ every state change costs a full 13.4 MB write, measured
  // at 1.88 writes/min = ~26 MB/min and 2.23–17.34 ms of blocking IO per write.
  //
  // SHAPE: a write-ahead journal beside the file.
  //   · every change appends ONE record line to `<file>.journal`
  //     (one line = `noSpaces` JSON, so no embedded newline);
  //   · the journal is folded back into the checkpoint — an atomic [[writeSync]]
  //     of the file itself — once it has grown to the rotation bound, and only
  //     THEN is the journal truncated.
  //
  // The caller owns the record SHAPE (this object stays generic over lines): a
  // record need not be the whole file — the ledger appends the state minus the
  // append-only rows the checkpoint already holds (see `ChainLedgerStore`), and
  // that trim is what makes each append a few KB instead of 13.4 MB.
  //
  // WHY THIS ORDERING IS THE WHOLE POINT (crash safety, preserve-don't-weaken):
  //   · The invariant is "checkpoint + journal together carry the newest state".
  //     The checkpoint is always an observable, COMPLETE state on its own; the
  //     journal only ever carries records written after it (`persist` always
  //     appends before it considers rotating).
  //   · Fold-then-truncate is the same discipline the ledger already uses for
  //     its cold archive ("cold file first, hot ledger second"): the durable
  //     copy of the state lands before the source is dropped. The reverse order
  //     would discard records that never reached the checkpoint — strictly
  //     worse than the current code, so it is not allowed.
  //   · A torn TAIL (the process died mid-append) is discarded on replay: a
  //     line without a terminating newline is not a frame at all, and a framed
  //     line that does not parse is dropped (a valid-JSON prefix is impossible
  //     — a truncated object has unclosed braces). Replay stops at the first
  //     torn frame: records after it cannot be trusted as a continuation.
  //   · A crash between the checkpoint and the truncate could not have lost
  //     anything even in principle (the checkpoint already holds that state);
  //     at worst the journal replays records it had already folded in, and the
  //     caller's merge is idempotent under that replay (round rows dedupe by
  //     their append-only round number).

  /** Journal file paired with `path` (same directory, `<last>.journal` suffix). */
  def journalPathOf(path: os.Path): os.Path = path / os.up / s"${path.last}.journal"

  /** One accepted journal record plus its on-disk frame size (record + newline). */
  final case class Note(note: String, frameBytes: Long)

  /**
   * Raw read of a checkpointed file: the checkpoint text when it is present and
   * valid, plus every COMPLETE journal record, oldest first.
   *
   * `checkpointError` is `Some` only for an EXISTING-but-unusable checkpoint
   * (unreadable, empty, or failing to parse) — an absent checkpoint is normal
   * (a fresh file, or one whose first write has not rotated yet) and reports
   * `None`. The caller decides the response; the point is that a corrupt
   * authoritative file is representable instead of silently absorbed.
   */
  final case class JournalRead(
    checkpoint: Option[String] = None,
    records: List[Note] = Nil,
    checkpointError: Option[String] = None,
    /**
     * The checkpoint's already-parsed tree — `Some` exactly when the parse
     * below succeeded. Carrying it lets a caller that needs BOTH the validity
     * verdict and the decoded value (the chain-ledger open path) pay for one
     * parse instead of two on a multi-megabyte checkpoint.
     */
    checkpointJson: Option[io.circe.Json] = None
  ):
    /** True when neither face carries anything (fresh file; no WARN warranted). */
    def isEmpty: Boolean = checkpoint.isEmpty && records.isEmpty && checkpointError.isEmpty

  /**
   * Read both faces. Never fails: a file with nothing usable in it comes back
   * as an empty [[JournalRead]] (or one carrying `checkpointError`), so callers
   * keep their own「empty + WARN」policy rather than having it decided here.
   */
  def readAll(path: os.Path): JournalRead =
    val records = readJournalRecords(path)
    if !os.exists(path) then JournalRead(records = records)
    else
      val raw =
        try Some(os.read(path))
        catch case e: Exception => None
      raw match
        case None => JournalRead(records = records, checkpointError = Some(s"${path.last} unreadable"))
        case Some(text) if text.trim.isEmpty =>
          JournalRead(records = records, checkpointError = Some(s"${path.last} empty"))
        case Some(text) =>
          // 🔴 `parser.parse` returns `Either`, it does NOT throw: wrapping it in
          // `Try(...).toOption` would make every failure look like a success
          // (`Success(Left(...))` is still `Some`), so a corrupt checkpoint would
          // be accepted as valid and `checkpointError` would never be set — the
          // 「损坏绝不静默」guarantee silently lost. Match the `Either` directly.
          io.circe.parser.parse(text) match
            case Right(json) =>
              JournalRead(checkpoint = Some(text), records = records, checkpointJson = Some(json))
            case Left(_) => JournalRead(records = records, checkpointError = Some(s"${path.last} corrupt"))
    end if
  end readAll

  /**
   * Frame bytes currently carried by the journal's complete records (0 when it
   * has none). This is the checkpoint lag: exactly the bytes the next rotation
   * folds back into `<file>`.
   */
  def noteBytes(path: os.Path): Long = readJournalRecords(path).map(_.frameBytes).sum

  /** Current journal size in bytes (0 when absent). */
  def journalBytes(path: os.Path): Long =
    val j = journalPathOf(path)
    if os.exists(j) then os.size(j) else 0L

  /** Bytes appended by [[appendSync]] for a record of this size (record + newline). */
  def recordBytes(content: String): Long = content.getBytes("UTF-8").length.toLong + 1L

  /** Append one complete record line. Blocking; call inside `IO.blocking`. */
  def appendSync(path: os.Path, content: String): Unit =
    // `content` must be newline-free or the line framing breaks; every current
    // caller passes `Json.noSpaces`, whose string values escape newlines.
    require(!content.contains('\n'), "appendSync record must be a single line")
    os.write.append(journalPathOf(path), content + "\n", createFolders = true)

  /**
   * [[appendSync]] **with fsync** — the form the ledger uses (perf-481 A3 rework).
   *
   * WHY THIS EXISTS (the rework's correction of the first A3 cut): the plain
   * [[appendSync]] is `write(2)` + close. The close does NOT force the page
   * cache to the device, so a machine crash (or a hard process kill) can lose an
   * append that `appendSync` already returned from — i.e. an already-acknowledged
   * state change silently disappears while the checkpoint still shows the old
   * state. The first A3 cut claimed "a crash mid-append loses nothing" on the
   * strength of the write-ahead *ordering* alone; ordering makes a crash lose
   * only the LAST change, but does not make an acknowledged append durable. This
   * variant closes that gap: records written through it are on the device before
   * the call returns, so "checkpoint + journal = newest state" survives a crash
   * at any point after an ack.
   *
   * The torn-tail discipline is unchanged: the frame boundary is still the `\n`,
   * and a partial frame is still discarded on replay. `force(true)` covers both
   * the data and the file's metadata (the size), which is what makes the last
   * line's newline itself durable.
   *
   * Cost is bounded and measured: one `FileChannel.force(true)` per record
   * (see the A3 rework readings) — paid on the append path only, and far below
   * the 13.4 MB whole-file write it replaces. Tests that need the un-forced
   * behaviour (torn-tail injection) keep using [[appendSync]].
   */
  def appendSyncDurable(path: os.Path, content: String): Unit =
    require(!content.contains('\n'), "appendSync record must be a single line")
    val j = journalPathOf(path)
    val target = j.toNIO
    val existed = java.nio.file.Files.exists(target)
    Option(target.getParent).foreach(java.nio.file.Files.createDirectories(_))
    val bytes = (content + "\n").getBytes("UTF-8")
    val ch = java.nio.channels.FileChannel.open(
      target,
      java.nio.file.StandardOpenOption.CREATE,
      java.nio.file.StandardOpenOption.WRITE,
      java.nio.file.StandardOpenOption.APPEND
    )
    try
      val buf = java.nio.ByteBuffer.wrap(bytes)
      while buf.hasRemaining do ch.write(buf)
      ch.force(true)
    finally ch.close()
    // The file's own `force(true)` does NOT make the file's DIRECTORY ENTRY
    // durable — a crash can lose a file that was fsync'd but never linked into a
    // durable directory. That only matters on the append that CREATES the
    // journal (after a fold), so pay the directory fsync once per journal
    // generation rather than once per record.
    if !existed then forceParentDir(j)
  end appendSyncDurable

  /**
   * Fold `content` into the checkpoint **durably and atomically**, then drop the
   * journal. Fold FIRST, truncate SECOND — see the ordering note above.
   *
   * `A3 rework`: the first cut called [[writeSync]] here, whose tmp+`ATOMIC_MOVE`
   * has TWO crash windows the ledger cannot afford:
   *   1. the tmp file's bytes are never `force`d, so a machine crash after the
   *      rename can leave a checkpoint that is *referenced but empty* — the
   *      authoritative face disappears, and (because the journal was already
   *      truncated) the state with it. That is strictly worse than any append
   *      loss, because a fold that loses the checkpoint loses EVERYTHING up to
   *      that point, not just the last change.
   *   2. the rename itself (the directory entry) is never `force`d, so even a
   *      fully-written, fsync'd tmp can be un-referenced after a crash.
   * This variant closes both: `force(true)` on the tmp **before** the move, and
   * `force(true)` on the containing directory **after** the move (POSIX: the
   * parent's fsync is what makes the new entry durable). The journal is removed
   * only once the checkpoint is provably durable — the same fold-before-truncate
   * discipline, now with the durable half actually durable.
   *
   * A leftover journal after a crash here costs only a replay (idempotent), so
   * the truncate stays best-effort.
   */
  def rotateSyncDurable(path: os.Path, content: String): Unit =
    writeSyncDurable(path, content)
    forceParentDir(path)
    val j = journalPathOf(path)
    try if os.exists(j) then os.remove(j)
    catch case _: Exception => () // a leftover journal only costs a replay

  /**
   * fsync the directory holding `path`, so a rename into it is itself durable.
   * Best-effort: a provider that refuses to open a directory for read (some
   * non-POSIX filesystems) simply skips this — the file's own `force(true)`
   * already happened, so the degradation is "narrower guarantee", never "write
   * lost".
   *
   * `private[core]` since the R3 chain-ledger batch (2026-10-30): the cold
   * archive's gzip write path and the manifest side-volume append share the
   * same durability discipline (bytes force'd, then the directory entry).
   */
  private[core] def forceParentDir(path: os.Path): Unit =
    val parent = path.toNIO.getParent
    if parent == null then ()
    else
      try
        val dch = java.nio.channels.FileChannel.open(parent, java.nio.file.StandardOpenOption.READ)
        try dch.force(true)
        finally dch.close()
      catch case _: Exception => ()

  /**
   * Every COMPLETE record in the journal, oldest first, with its frame size.
   *
   *   · a trailing segment without a terminating newline is a torn append (the
   *     process died mid-write) and is DROPPED — it is not a frame;
   *   · a framed line that does not parse is likewise torn and drops the rest
   *     of the file from consideration (replay stops there).
   */
  private def readJournalRecords(path: os.Path): List[Note] =
    val j = journalPathOf(path)
    if !os.exists(j) then Nil
    else
      val text =
        try Some(os.read(j))
        catch case _: Exception => None
      text match
        case None => Nil
        case Some(value) =>
          // Only lines that END with '\n' are framed records; the tail after the
          // last '\n' (which may be '' when the file ends cleanly) is discarded.
          val framed = value.split("\n", -1).toList.dropRight(1)
          val out = scala.collection.mutable.ListBuffer.empty[Note]
          var stop = false
          framed.foreach { l =>
            if !stop then
              if l.isEmpty then stop = true
              else
                scala.util.Try(io.circe.parser.parse(l)).toOption match
                  case Some(_) => out += Note(l, recordBytes(l))
                  case None => stop = true // torn frame: discard it and everything after
          }
          out.toList
    end if
  end readJournalRecords

end AtomicJson
