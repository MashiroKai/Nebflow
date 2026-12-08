# Social Local History Store

## ADDED Requirements

### Requirement: [SLH-REQ-001] Local store is the sole history truth
The engine MUST persist every delivered friend, group, and device conversation message into a single local store at `<dataRoot>/social-db/social.db` before acknowledging delivery, with one append-only `messages` table keyed by `(conversation_id, message_id)` and server-issued ids making upserts idempotent. The store MUST be the only source used for history reads, search, deletion, and migration. Local deletion (clear conversation / delete history) MUST take effect in the store without any server round-trip and MUST NOT require tombstones.

#### Scenario: [SLH-SCN-001] Delivered message is durable before ack
- **WHEN** a message arrives via relay push or the delivery-window fetch
- **THEN** the row is committed to the local store before the delivery ack is sent

#### Scenario: [SLH-SCN-002] Redelivered message merges idempotently
- **WHEN** the same server-issued message id is delivered again (crash between write and ack)
- **THEN** the store contains exactly one row and no message is lost or duplicated

#### Scenario: [SLH-SCN-003] Local delete needs no server
- **WHEN** the user clears a conversation or deletes its history
- **THEN** the rows are removed from the local store with no network call

### Requirement: [SLH-REQ-002] Delivery over retention
Message ingress MUST be modeled as delivery, not retrieval: the server holds a message only until each recipient device acknowledges a durable local write, with a TTL backstop for offline devices. The client MUST reuse the existing ack infrastructure (`FriendService.ackProcessed`, relay `sendAckLive`, the `friend_pull`/`processed` pairing ledger) and MUST NOT treat server history paging as a readable archive after the transition harvest completes.

#### Scenario: [SLH-SCN-004] Offline messages arrive on reconnect
- **WHEN** the engine reconnects after being offline while messages were sent to this account
- **THEN** the un-acked delivery window is fetched, persisted locally, and acknowledged, advancing the server-side purge

#### Scenario: [SLH-SCN-005] Multi-device fan-out does not sync old history
- **WHEN** the same account is logged in on two devices
- **THEN** each device accrues only the messages delivered to it plus migrated pack data, and neither device pulls the other's history from the server

### Requirement: [SLH-REQ-003] Local-only reads and search
Console conversation history and the social leg of `ChatHistorySearch` MUST read the local store only, MUST work offline, and MUST NOT apply the retired live-scan caps (24 conversations, 10 pages, per-scan timeouts). A store read failure MUST surface an explicit structured error and MUST NOT degrade to a silent empty result or to a server history fallback. `SocialSearchScan` MUST survive only as the delivery-window fetcher, not as a history search path.

#### Scenario: [SLH-SCN-006] Offline conversation history is readable
- **WHEN** the engine is offline and the user opens a conversation with local rows
- **THEN** the history renders from the local store

#### Scenario: [SLH-SCN-007] Offline search covers friend and group history
- **WHEN** `ChatHistorySearch` runs with scope friend or group while offline
- **THEN** hits come from the local store with no truncation constants and no `SOCIAL_SEARCH_UNAVAILABLE`

#### Scenario: [SLH-SCN-008] Store failure is explicit
- **WHEN** the local store is corrupt or unreadable
- **THEN** reads and search report an explicit structured error instead of an empty result or a server fallback

### Requirement: [SLH-REQ-004] Transition harvest of server-resident history
While the server still retains history (rollout era 1), the client MUST ingest it once into the local store: bounded backward paging, resumable via a persisted watermark, with a completion marker that prevents re-runs. After the server purges (era 2+), the harvest MUST complete as a no-op and set its completion marker rather than erroring. The harvest MUST NOT block reads and MUST be rate-limited and cancellable.

#### Scenario: [SLH-SCN-009] Harvest ingests retained history
- **WHEN** the harvest runs against a server that still retains conversation rows
- **THEN** pages are persisted in order and the watermark advances monotonically

#### Scenario: [SLH-SCN-010] Harvest resumes after interruption
- **WHEN** the harvest is interrupted mid-run and restarted
- **THEN** it resumes from the persisted watermark without re-downloading completed pages

#### Scenario: [SLH-SCN-011] Harvest against a purged server is a no-op
- **WHEN** the server retains nothing beyond the delivery window
- **THEN** the harvest completes successfully, sets the completion marker, and stops probing

### Requirement: [SLH-REQ-005] Attachments mirror locally at receipt
Inbound social attachments MUST be downloaded into `<dataRoot>/social-media/` at delivery time, verified against their declared sha256, and referenced from the message row by local path. A missing or unverifiable binary MUST render a visible placeholder with the reason and MUST NOT be shown as message body or silently dropped.

#### Scenario: [SLH-SCN-012] Inbound attachment is mirrored and verified
- **WHEN** a message with an attachment is delivered
- **THEN** the binary is stored under `social-media/`, its sha256 matches, and the row records the local path

#### Scenario: [SLH-SCN-013] Expired or missing binary degrades visibly
- **WHEN** an attachment binary is absent (past the delivery TTL or not packed) but the row exists
- **THEN** the UI shows an explicit placeholder with the failure reason

### Requirement: [SLH-REQ-006] Migration bundle carries social data
`stand pack` MUST include the social history store as Tier A via a transactional SQLite snapshot (`VACUUM INTO`, `-wal`/`-shm` excluded, sha256 recorded in the manifest) and `profile-descriptions.json` in the config allowlist, alongside the already-packed `friend-remarks.json`. The mirrored media directory MUST be includable as Tier B data riding the "包含全部历史后台会话" switch. `stand apply` MUST restore these without server involvement, and the existing unknown-top-level-directory inventory test MUST stay green.

#### Scenario: [SLH-SCN-014] Pack contains a consistent snapshot
- **WHEN** `stand pack` runs with social history present
- **THEN** the bundle contains the `social-db` snapshot without wal/shm files and the manifest records its sha256

#### Scenario: [SLH-SCN-015] Apply restores readable, searchable history offline
- **WHEN** a pack is applied on a new machine and the user opens history without network
- **THEN** conversations read and search returns local hits from the restored store

#### Scenario: [SLH-SCN-016] Media rides the switch
- **WHEN** the all-history switch is off
- **THEN** the pack includes the store but not `social-media`, and restored history shows placeholders for missing binaries; with the switch on, binaries are included

### Requirement: [SLH-REQ-007] Capacity, isolation, and failure posture
The store MUST have a configurable byte budget with oldest-per-conversation eviction that never deletes below the un-acked delivery window, plus a maintenance VACUUM verb. The store MUST live inside the data root so per-account isolation follows the existing account-container model. Store open or write failure MUST NOT break boot or ingest: the engine degrades to live-only display, logs a structured error, quarantines the corrupt file, and rebuilds the store.

#### Scenario: [SLH-SCN-017] Budget eviction is bounded
- **WHEN** the store exceeds its configured budget
- **THEN** the oldest messages per conversation are evicted while un-acked messages are preserved

#### Scenario: [SLH-SCN-018] Corrupt store never breaks boot
- **WHEN** the store file is corrupt at boot
- **THEN** the engine starts with live delivery working, the corrupt file is quarantined, and the loss is surfaced honestly rather than hidden

### Requirement: [SLH-REQ-008] Roster snapshots are display fallback only
Friends, groups, and group members MUST be snapshotted into the store for offline display and resolution, and MUST be overwritten by server data on every logged-in refresh, preserving the existing contracts that the server is authoritative for identity and roster (including disbanded groups never appearing).

#### Scenario: [SLH-SCN-019] Offline roster display falls back to snapshot
- **WHEN** the engine is offline and the UI lists conversations
- **THEN** names and group titles render from the snapshot with local remarks applied

#### Scenario: [SLH-SCN-020] Server refresh wins on login
- **WHEN** the engine is logged in and refreshes the roster
- **THEN** the snapshot is overwritten with server data, including removal of disbanded groups
