## ADDED Requirements

### Requirement: [BDB-REQ-001] Manifest-driven ref batch verb

The engine SHALL expose `browser_download_batch` (trusted identity, plugin engine-tools whitelist) to download manifest items `{id, ref, expect_min_bytes?, expect_prefix?}`. `ref` SHALL match the ref shape and MUST come from the session's latest `browser_snapshot`. Any entry carrying `url` or malformed fields (missing id/ref, bad id charset, duplicate ids, empty list) SHALL reject the entire manifest.

#### Scenario: [BDB-SCN-001] Manifest parse is fail-closed

- **WHEN** a manifest contains a duplicate id, a bad ref shape, a url entry, or is empty
- **THEN** the verb returns an error naming the violation, and no download is attempted

### Requirement: [BDB-REQ-002] Per-item verification and terminal states

Each item SHALL download by clicking its ref and waiting for a new file (size stable twice, excluding `.crdownload`). Zero bytes, size below `expect_min_bytes`, or prefix mismatching `expect_prefix` SHALL yield `INVALID_PDF`. On miss, a fresh page probe SHALL classify `NEEDS_LOGIN` (LOGIN), `BLOCKED_ANTIBOT` (ANTIBOT/CAPTCHA), or `DOWNLOAD_FAILED`; batches started on LOGIN/ANTIBOT/CAPTCHA pages SHALL assign those states without clicking. `NO_PDF` is NOT produced here.

#### Scenario: [BDB-SCN-002] Login wall fails fast and honest

- **WHEN** the batch pre-probe reports page state LOGIN
- **THEN** every not-yet-SUCCESS item is terminal `NEEDS_LOGIN` with detail `batch pre-probe`, and no ref is clicked

### Requirement: [BDB-REQ-003] Resume and bounded retry

Every attempt SHALL persist per-item state to `downloads/<session>/batch-<batchId>.state.json`; corrupted or missing state SHALL start clean. Re-running `batch_id` SHALL skip only `SUCCESS` items; others SHALL re-run continuing attempt counts. Retryable failures SHALL run at most `retries + 1` times (clamped 0–2); `NEEDS_LOGIN`, `BLOCKED_ANTIBOT`, `INVALID_PDF`, and `SUCCESS` SHALL never retry.

#### Scenario: [BDB-SCN-003] Resume skips only SUCCESS

- **WHEN** the state file holds one SUCCESS and one DOWNLOAD_FAILED item and the batch re-runs
- **THEN** only the failed item is executed, its attempts continue from the recorded count, and the SUCCESS record is carried through untouched

### Requirement: [BDB-REQ-004] Reconciliation report

The verb SHALL return a reconciliation JSON: `batch`, `session`, `startedAt`, `finishedAt`, `manifestItems`, `summary` (status → count), `complete` (true iff every item SUCCESS and the batch is non-empty), and `records` (one terminal record per item, in manifest order, each with index/id/status/attempts/file/size/detail).

#### Scenario: [BDB-SCN-004] Reconciliation aligns with the manifest

- **WHEN** a two-item batch ends with one SUCCESS and one BLOCKED_ANTIBOT
- **THEN** `records` lists both ids in manifest order with their terminal statuses, `summary` counts each once, and `complete` is false
