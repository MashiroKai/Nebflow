## ADDED Requirements

### Requirement: [PLUGIN-SELFSERVE-REQ-003] Windows availability with declared, auditable, safely-failing mutations
Every CLI command SHALL start on Windows. Replacing a destination SHALL use the declared swap (atomic dir exchange on macOS/Linux; exclusive-window replacement on Windows) named in dry-run, output, and audit logs. Writers SHALL serialize per data root and log post-validation attempts under `plugins-backups/`. Failures SHALL refuse cleanly or restore the prior tree (naming it if restore fails); dry-runs and pre-validation rejections write nothing.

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
