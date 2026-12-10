## MODIFIED Requirements

### Requirement: [MSRF-REQ-001] Incremental session sync uses watermark without full re-upsert
`RecallEngine.upsertOneSession` SHALL use the existing `MAX(ts)` watermark in SQLite (`messages` and `attachments`) to index only new rows (`ts >= existingMaxTs`) without modifying the database schema, and `MemoryRecallDaemon.notifySessionChanged` SHALL coalesce rapid per-session notifications over a short debounce window.

#### Scenario: [MSRF-SCN-001] Appended messages are immediately searchable without full rewrite
- **WHEN** a large session (e.g. 17k messages) is already indexed and a new message is appended on disk
- **THEN** the first `queryChatSearch` with `sid` incrementally indexes only the new delta, returns the new hit, and a subsequent `queryChatSearch` with `sid` performs zero re-indexing
