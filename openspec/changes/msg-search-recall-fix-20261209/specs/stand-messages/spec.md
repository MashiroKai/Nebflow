## MODIFIED Requirements

### Requirement: [MSRF-REQ-003] Query tolerates corrupt window files and ui.json writes are durable
`tools/stand-messages` SHALL skip corrupt or non-array `.ui.json` files with a one-time warning on `stderr` and exit `0` when the query itself is valid, and `SessionStore.writeUiMessagesToDisk` SHALL persist `.ui.json` via durable atomic write (`tmp + fsync + ATOMIC_MOVE`).

#### Scenario: [MSRF-SCN-004] Corrupt ui.json file is skipped without failing query
- **WHEN** `sessions/` contains both valid `.ui.json` windows and a corrupt `.ui.json` file
- **THEN** `tools/stand-messages` returns results from the valid windows, emits a warning on `stderr`, and exits with code `0`
