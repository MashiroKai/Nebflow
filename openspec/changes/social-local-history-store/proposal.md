# Proposal — social-local-history-store

## Problem

Friend, group, and device conversation history exists only on neblink-server. The engine never persists a message body to disk: reads go through live REST keyset pulls (`GET /api/conversations/{id}/messages`, `NeblinkClient.scala:873`), the inbound relay push (`friend_event`) only bumps an in-memory cursor and re-broadcasts to the browser (`GatewayMain.scala:2164-2175`), and `ConversationCursor` is documented "从不序列化/永不入 wire" (`NeblinkModel.scala:1337`). The only persistence near this data is a browser-side localStorage cache (30 conversations × 50 messages, friend-only, `fmMessageCache.js`) — groups have no cache at all.

Consequences today:

- Offline there is no readable history at all; group history is not even cached in the browser.
- `ChatHistorySearch`'s social leg (`SocialSearchScan`) scans the server live with hard caps — 24 conversations × 10 pages × 200 messages, 8s per-conversation and 15s global timeouts — so search is partial by construction and fails entirely offline.
- `stand pack` (the migration bundle) contains no conversation data. After moving to a new machine the user must re-login and rely on the server. This diverges from the WeChat model the product aligns with: chat history lives in a local database, migration copies that database, and the server is not an archive.

Author ruling (2026-12-09): the local store is the **only** source of truth for conversation history; **the server keeps no history** (delivery only). This makes the server-side retention model a coupled contract change, and attachment binaries must be mirrored locally at receipt (after the server purges, there is no second download).

## Behavior delta

- Engine-side local history store becomes the sole truth: a single SQLite database at `<dataRoot>/social-db/social.db` (same storage family as `memory-db`) with one append-only `messages` table for friend, group, and device conversations, roster/group display snapshots, and per-conversation delivery watermarks. Local delete (clear conversation / delete history) is authoritative and needs no server round-trip.
- Delivery-over-retention model (coupled neblink-server change): the server holds a message only until every recipient device acknowledges a durable local write, then purges it (TTL backstop). `GET /api/conversations/{id}/messages?after=` becomes the delivery-window fetch for un-acked messages; deep history paging is retired once the transition harvest completes. The existing ack infrastructure (`FriendService.ackProcessed`, `NeblinkRelayTunnel.sendAck`, device-mail ack contract v2 ④, the `friend_pull`/`processed` pairing ledger) is reused; the ack is sent only after the row is durably in SQLite.
- Transition harvest: before the server purges existing rows, the client ingests server-resident history once, resumably (`backfilled_upto` watermark), so current users keep their history. After the server enters delivery-only mode, harvest is a no-op; a fresh machine without a migrated pack starts with empty history — explicit WeChat parity, the migration pack is the history transfer path.
- Local-only reads and search: console conversation history and `ChatHistorySearch`'s social leg read the store only — offline-capable, no 24-conversation/page/timeout caps. `SocialSearchScan`'s live server scan is retired from history search (it remains only as the delivery-window catch-up fetcher). A store read failure surfaces an explicit error (three-state read discipline: corrupt ≠ empty), never a silent empty result.
- Attachments mirror local at receipt: inbound social attachments are downloaded into `<dataRoot>/social-media/`, sha256-verified (E4 received-receipt precedent), and referenced by local path from the message row; missing/unverifiable binaries render a visible placeholder, never a silent body.
- Roster and descriptions snapshots: friends, groups, group members, and `profile-descriptions.json` are cached for offline display/resolve; on any logged-in session the server stays authoritative for the roster (identity/friendship/membership are not history).
- Migration bundle (author ruling: Tier A mandatory): `DataRootInventory` gains Tier A `social-db` (snapshot via the existing SQLite `VACUUM INTO` path, `-wal`/`-shm` excluded, sha256 in manifest) and Tier B `social-media` (bulk binaries, rides the existing "包含全部历史后台会话" switch like `delegate-attachments`); `profile-descriptions.json` joins the config file allowlist next to the already-packed `friend-remarks.json`. `stand apply` restores them unchanged.
- Capacity governance: configurable byte budget, eviction of oldest messages per conversation (never below the un-acked delivery anchor), maintenance VACUUM verb, corrupt-file quarantine and store rebuild (history loss confined to the store, boot never breaks).

## Acceptance

- Scala suites cover: idempotent delivery upsert (replayed ids → one row), ack-after-durable-write ordering (crash between write and ack → redelivery is idempotent, no loss no dup), local-only read/search including offline friend and group legs with no truncation constants, harvest resume from `backfilled_upto` and no-op completion against a purged server, attachment mirror with sha256 verification and placeholder degradation, and pack/apply round-trip of the `social-db` snapshot (wal/shm absent, manifest sha256 present).
- `HostMigrationPack.DataRootInventory` registers `social-db` (Tier A) and `social-media` (Tier B); the existing `missingTopLevelDirs` unit test stays green with the new runtime directories present.
- A manual two-data-root drill: pack on machine A → apply on machine B → without network, open conversations and run `ChatHistorySearch` scope friend/group from restored local data; a local delete on B removes rows without any server call.
- Run focused Scala suites and `sbt scalafmtCheckAll`, both `scripts/run-checks.mjs` profiles; automated layer needs no live credentials.

## Scope

This change owns the client repository end state and names the coupled neblink-server contract change (delivery-window semantics, per-device ack purge, TTL backstop, retirement of deep history paging, attachment expiry, purge of existing rows) as a separate change in the server repo, with an explicit rollout order in design. The browser `fmMessageCache.js` layer is untouched this batch (the UI switches to engine-served history; the localStorage cache degrades to a first-paint accelerator and its removal is a later decision). Multi-device history stays per-device like WeChat: each device builds its own store from delivery; the server fans new messages out to all devices but never syncs old history between them. Recall/revoke semantics are out of scope (append-only today; tombstones are a future change when the server ships recall).
