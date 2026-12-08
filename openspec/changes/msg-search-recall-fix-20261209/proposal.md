# Fix message history search across social, bot/recall, and stand-messages

## Why
1. **Social search (`SocialSearchScan` / `FriendService.searchSocialByScope`)**:
   - `scan(id, after=0L)` scanned ascending from oldest messages (`PageSize=200 * MaxPagesPerConversation=10`), and stopped on the first hit (`hits.nonEmpty`), leaving recent messages beyond 2000 invisible.
   - `MaxConversations=24` truncated `listConversations` / `listGroups` in raw order rather than sorting by recent activity first.
2. **Bot / Recall search (`RecallEngine` / `MemoryRecallDaemon`)**:
   - `queryChatSearch` with `sid` synchronously invoked `upsertSession`, which re-indexed all 17k+ messages in `upsertOneSession` whenever `diskMtime > updated_at`.
   - `MemoryRecallDaemon.notifySessionChanged(sid)` spawned an un-debounced `upsertSession` on every persisted message, causing lock contention on `writeLock`.
3. **`tools/stand-messages` and `.ui.json` durability**:
   - `tools/stand-messages` threw and exited non-zero on a single corrupt `.ui.json` file, aborting the entire query.
   - `SessionStore.writeUiMessagesToDisk` used non-fsynced `AtomicJson.write` instead of durable `tmp + fsync + ATOMIC_MOVE`, risking zero-filled files on crash/power loss.

## What Changes
- **Social leg**: Probe tail message ID with small `limit=1` probes, scan the latest ~2000-ID window, collect all hits in the window (remove early stop), sort conversations by recent activity before truncating to 24, and report `truncated` accurately. Preserve 30s result cache semantics.
- **Bot/Recall leg**: Make `upsertOneSession` watermark-incremental by querying existing `MAX(ts)` for `messages` and `attachments` (no schema changes), add short-window per-`sid` coalescing/debouncing in `MemoryRecallDaemon.notifySessionChanged`, and keep `writeLock` scope unchanged.
- **`tools/stand-messages` & `.ui.json`**: Skip corrupt/non-array `.ui.json` files in `tools/stand-messages` with a one-time warning on `stderr` and exit 0; upgrade `AtomicJson.writeDurable` / `writeSyncDurable` (with stripe lock + Windows `AccessDeniedException` retry) and use it in `SessionStore.writeUiMessagesToDisk`.
