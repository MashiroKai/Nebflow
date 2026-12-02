## ADDED Requirements

### Requirement: [BEV-REQ-001] Screenshots land in the evidence namespace

`browser_screenshot` SHALL write the PNG into a self-contained stand-evidence batch (manifest.json present, no `.active` after completion ⇒ TTL-sweepable) and return its absolute path. If the evidence write fails, the verb SHALL fall back to the legacy `screenshots/<session>/` directory rather than failing the screenshot.

#### Scenario: [BEV-SCN-001] Evidence batch contract holds

- **WHEN** a screenshot is taken
- **THEN** the returned path sits under the browser-use evidence project with a session-prefixed filename
- **AND** a `manifest.json` exists beside it and no `.active` marker remains

### Requirement: [BEV-REQ-002] Downloads carry a reconciliation copy

`browser_download` and `browser_download_batch` SHALL register a copy of each downloaded (or invalid) file into a self-contained evidence batch and report its path (second `evidence` line in the single-verb reply; `evidence` field on batch item records, persisted through the resume state file). The durable original SHALL stay in the download folder; a failed evidence copy SHALL be noted honestly (`evidence copy failed` / detail note) and never reported as present.

#### Scenario: [BEV-SCN-002] Copy is faithful and the original stays put

- **WHEN** a file is downloaded and evidence-copied
- **THEN** the evidence copy has identical bytes, carries manifest.json and no `.active`
- **AND** the original file still exists at its durable path

### Requirement: [BEV-REQ-003] EvidenceTemp identity works without fileKey

On platforms where `fileKey()` is unavailable (Windows NTFS returns null), `EvidenceTemp.createBatch` SHALL derive the process-root identity from the real path and SHALL keep working; a cached process root that has vanished or changed identity SHALL be re-created on the next `createBatch` instead of poisoning all subsequent calls. POSIX fileKey identity semantics SHALL be unchanged.

#### Scenario: [BEV-SCN-003] Stale root cache self-heals

- **WHEN** the process evidence root directory is removed externally and another batch is created
- **THEN** a fresh root is created and the batch succeeds (no permanent "evidence root unavailable")
