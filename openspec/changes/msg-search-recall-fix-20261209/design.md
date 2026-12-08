# Design: Message History Search & UI Durability Fix

## 1. Social Search (`SocialSearchScan.scala`, `FriendService.scala`)
- **Initial page & tail probe**:
  - Fetch `(id, 0L, PageSize=200)`. If `msgs.size < PageSize`, the entire conversation is covered in 1 round-trip (`truncated = false`).
  - Otherwise (`msgs.size == PageSize`), `firstId = msgs.head.id`, `lo = msgs.last.id`. Probe with `limit = 1` exponentially (`step` starting at `WindowSize = 2000`, multiplying by 4) until `fetch(id, cur, 1)` returns `Right(Nil)` to bracket `[lo, hi]`, then binary search with `limit = 1` until `hi - lo <= PageSize` (capped at `MaxProbeSteps = 32`).
  - Compute `startAfter = math.max(0L, hi - WindowSize)` where `WindowSize = PageSize * MaxPagesPerConversation` (2000).
  - Scan up to `MaxPagesPerConversation` pages starting from `startAfter` (or reuse page 1 if `startAfter <= lo`), collecting all hits across all pages in the window (no early stop on `hits.nonEmpty`).
  - `truncated = (firstId <= startAfter)` or hitting `MaxPagesPerConversation` or `ids.distinct.size > MaxConversations` or failure/timeout.
- **Activity sorting**:
  - In `FriendService.searchSocialByScope`, sort candidate friend/group entries descending by recent activity (`lastMessage.createdAt` / `lastMessage.id` for friends, `createdAt` / `lastMessageId` for groups when `lastMessageId > 0`) before passing `ids` to `searchSocial` (which caches by `(sessionKey, query, ids.distinct.take(24))` for 30s).

## 2. Bot / Recall Search (`RecallEngine.scala`, `MemoryRecallDaemon.scala`)
- **Watermark-incremental `upsertOneSession`**:
  - No schema changes (`sessions`, `messages`, `attachments`, `messages_fts` remain identical, preserving Python twin compatibility).
  - Query `existingMaxTs = COALESCE(MAX(ts), -1)` from `messages WHERE session_id=?` (uses `idx_messages_session`) and `existingAttMaxTs = COALESCE(MAX(ts), -1)` from `attachments WHERE session_id=?`.
  - Filter `deltaRows = if existingMaxTs < 0L then rows else rows.filter(_.ts >= existingMaxTs)` and `deltaAtts = if existingAttMaxTs < 0L then atts else atts.filter(_.ts >= existingAttMaxTs)`.
  - Update `sessions.updated_at = effectiveUpdatedAt` (`math.max(s.updatedAt, diskMtime)`), then only compute `cjkBigramText` / `sha116` and `INSERT OR IGNORE` for `deltaRows` and `deltaAtts`.
  - Skip `SELECT COUNT(*) FROM messages` / `UPDATE sessions SET msg_count` when `nNew == 0` and session already exists.
- **Debounced `MemoryRecallDaemon.notifySessionChanged`**:
  - Coalesce per-`sid` notifications with a short `500ms` debounce window using `ConcurrentHashMap.newKeySet[String]()` so rapid message bursts trigger a single `RecallEngine.upsertSession` without expanding `writeLock` contention.

## 3. `tools/stand-messages` & `.ui.json` Atomic Write
- **`tools/stand-messages`**:
  - Catch `readJson` errors or non-array payloads per `.ui.json` file, skip the corrupt file, record its name, and emit a single warning to `stderr` after scanning while exiting `0` if arguments/index are valid.
- **`.ui.json` durability**:
  - Add `AtomicJson.writeDurable(path, content)` wrapping `writeSyncDurable` (which writes to `<name>.tmp.<uuid>`, calls `FileChannel.force(true)`, then `Files.move(..., ATOMIC_MOVE)`), and add `lockFor(path)` + Windows `AccessDeniedException` retry ladder to `writeSyncDurable` (and `REPLACE_EXISTING` with `ATOMIC_MOVE`).
  - Switch `SessionStore.writeUiMessagesToDisk` to `AtomicJson.writeDurable`.
