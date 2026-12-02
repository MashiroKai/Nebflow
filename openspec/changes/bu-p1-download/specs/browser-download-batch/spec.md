## ADDED Requirements

### Requirement: [BDB-REQ-001] Manifest-driven ref batch verb

The engine SHALL expose `browser_download_batch` (trusted execution identity, plugin engine-tools whitelist) that downloads files listed in a manifest. Manifest items SHALL be `{id, ref, expect_min_bytes?, expect_prefix?}`; `ref` SHALL be validated against the ref shape and MUST originate from the session's latest `browser_snapshot`. A manifest entry carrying `url` SHALL be rejected wholesale (navigation invalidates refs). Malformed entries (missing id/ref, bad id charset, duplicate ids, empty list) SHALL reject the entire manifest.

#### Scenario: [BDB-SCN-001] Manifest parse is fail-closed

- **WHEN** a manifest contains a duplicate id, a bad ref shape, a url entry, or is empty
- **THEN** the verb returns an error naming the violation, and no download is attempted

### Requirement: [BDB-REQ-002] Per-item verification and terminal states

Each item SHALL be downloaded by clicking its ref and waiting for the completed new file (size sampled stable twice, `.crdownload` excluded). A 0-byte file, a size below `expect_min_bytes`, or a head mismatching `expect_prefix` SHALL yield `INVALID_PDF`. After a miss, a fresh page-state probe SHALL classify the item as `NEEDS_LOGIN` (LOGIN), `BLOCKED_ANTIBOT` (ANTIBOT/CAPTCHA) or `DOWNLOAD_FAILED`. A batch started on a LOGIN/ANTIBOT/CAPTCHA page SHALL assign those terminal states without clicking. `NO_PDF` is NOT produced by this verb (seed page-crawl path only).

#### Scenario: [BDB-SCN-002] Login wall fails fast and honest

- **WHEN** the batch pre-probe reports page state LOGIN
- **THEN** every not-yet-SUCCESS item is terminal `NEEDS_LOGIN` with detail `batch pre-probe`, and no ref is clicked

### Requirement: [BDB-REQ-003] Resume and bounded retry

Every attempt SHALL persist per-item records to `downloads/<session>/batch-<batchId>.state.json`; a corrupted or missing state file SHALL start clean (never silently swallow progress errors). Re-running the same `batch_id` SHALL skip only items whose resumed status is SUCCESS; other resumed items SHALL re-run with attempts continuing from the state file. Retryable failures SHALL be attempted at most `retries + 1` times (retries clamped 0–2); NEEDS_LOGIN / BLOCKED_ANTIBOT / INVALID_PDF / SUCCESS SHALL never be retried.

#### Scenario: [BDB-SCN-003] Resume skips only SUCCESS

- **WHEN** the state file holds one SUCCESS and one DOWNLOAD_FAILED item and the batch re-runs
- **THEN** only the failed item is executed, its attempts continue from the recorded count, and the SUCCESS record is carried through untouched

### Requirement: [BDB-REQ-004] Reconciliation report

The verb SHALL return a reconciliation JSON: `batch`, `session`, `startedAt`, `finishedAt`, `manifestItems`, `summary` (status → count), `complete` (true iff every item SUCCESS and the batch is non-empty), and `records` (one terminal record per item, in manifest order, each with index/id/status/attempts/file/size/detail).

#### Scenario: [BDB-SCN-004] Reconciliation aligns with the manifest

- **WHEN** a two-item batch ends with one SUCCESS and one BLOCKED_ANTIBOT
- **THEN** `records` lists both ids in manifest order with their terminal statuses, `summary` counts each once, and `complete` is false
