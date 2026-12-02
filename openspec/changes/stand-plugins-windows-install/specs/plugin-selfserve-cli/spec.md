## ADDED Requirements

### Requirement: [PLUGIN-SELFSERVE-REQ-003] Windows availability with declared, auditable, safely-failing mutations
Every CLI command SHALL start on Windows. When replacing an existing destination the CLI SHALL use the platform's declared swap mechanism — an atomic directory exchange where the platform provides one (macOS/Linux), otherwise an explicitly named exclusive-window replacement (Windows) — and SHALL name that mechanism in the dry-run preview, the run output, and the audit record. The CLI SHALL serialize its own install/rollback writers per data root and SHALL record every real mutation attempt that passes pre-validation — success, refusal, or failure — as a JSON line under `plugins-backups/`. On failure the CLI SHALL either refuse before any visible change or restore the previous tree; if the restore also fails it SHALL preserve the previous tree and name its location. A dry run SHALL still write nothing, and pre-validation rejections SHALL still create no files.

#### Scenario: [PLUGIN-SELFSERVE-SCN-006] Every command starts on Windows
WHEN any CLI command is invoked on a Windows host THEN the CLI starts without an `fcntl` import error, read-only commands stay read-only, and the writer lock uses the Windows API.

#### Scenario: [PLUGIN-SELFSERVE-SCN-007] Name the swap mechanism before and during a replacement
WHEN an installation is previewed with dry-run or performed against an existing destination THEN the output names the platform mechanism — atomic directory exchange on macOS/Linux, exclusive-window rename dance on Windows.

#### Scenario: [PLUGIN-SELFSERVE-SCN-008] Refuse an occupied destination before any visible change
WHEN a file below the destination is open and a replacement is requested on Windows THEN the command exits nonzero, the destination keeps its previous content unchanged, and the audit records a refusal.

#### Scenario: [PLUGIN-SELFSERVE-SCN-009] Refuse a concurrent writer
WHEN another writer holds the per-root lock THEN the second writer exits nonzero with a lock-refusal error, leaves the installed tree unchanged, and the audit records a refusal.

#### Scenario: [PLUGIN-SELFSERVE-SCN-010] Restore the previous tree after a failed swap
WHEN the second rename of the exclusive-window replacement fails THEN the CLI renames the previous tree back into place and reports the failure with the destination intact.

#### Scenario: [PLUGIN-SELFSERVE-SCN-011] Preserve evidence when the restore also fails
WHEN both the swap and the in-place restore fail THEN the previous tree remains preserved under the stage directory, the error names that path and the absent destination, and the command exits nonzero without silently removing the evidence.
