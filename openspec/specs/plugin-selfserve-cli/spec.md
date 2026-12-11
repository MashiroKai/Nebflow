## Purpose
Define the self-serve plugin CLI behavior for standref pointer replacement over immutable version trees, demote-only GC, purge, and legacy recovery.

## Requirements

### Requirement: [PLUGIN-SELFSERVE-REQ-004] Engine-negotiated pointer replacement over immutable version trees

With the engine protocol marker, the CLI SHALL install and roll back via immutable trees under `plugins-versions/<name>/` and atomic `plugins/<name>.standref` flips; without it, the legacy swap SHALL run. Migration SHALL keep a timestamped backup without failing on occupied leftovers. GC SHALL only trash-demote trees past the keep window and retirement grace period, never deleting them. Rollback SHALL pick the newest valid candidate or fail leaving the pointer untouched.

#### Scenario: [PLUGIN-SELFSERVE-SCN-012] Marker negotiation keeps old engines untouched
GIVEN a data root without the engine-written protocol marker WHEN the CLI installs a package THEN it uses the legacy platform swap, creates a real directory, and creates no sidecar and no version tree; GIVEN the marker present WHEN the CLI installs THEN it writes a version tree, atomically flips the sidecar, and never creates a real directory for a fresh install.

#### Scenario: [PLUGIN-SELFSERVE-SCN-013] Replacement flips the pointer and keeps both trees
GIVEN the marker present and a pointer-installed plugin WHEN the CLI installs a new version THEN the sidecar names the new version leaf, both version trees remain on disk, `list` reports the new version with `standref: true`, and the audit records the pointer mode.

#### Scenario: [PLUGIN-SELFSERVE-SCN-014] Occupation cannot refuse a pointer swap
GIVEN the marker present, a legacy real directory installed, and an external process holding the directory as its working directory WHEN the CLI installs a new version THEN the command succeeds, the sidecar names the new version leaf, the occupied real directory either moved aside or stays as a shadowed leftover, and `list` reports only the new version.

#### Scenario: [PLUGIN-SELFSERVE-SCN-015] Rollback flips back; failure is explicit
GIVEN a pointer-managed plugin with at least two version trees WHEN the CLI rolls back THEN the sidecar names the previous version leaf and `list` reports it; GIVEN every non-current candidate is invalid or no candidate exists WHEN the CLI rolls back THEN the command exits nonzero, names the skipped candidates and the missing source, and the sidecar still names the current leaf.

#### Scenario: [PLUGIN-SELFSERVE-SCN-016] GC demotes beyond keep, never deletes
GIVEN more version trees than the keep window with the oldest past the grace period WHEN the automatic GC runs THEN those trees are renamed under the trash prefix with their files intact, disappear from the resolution surfaces, and the pointer-named tree is untouched; GIVEN a tree whose retirement ledger entry is older than the grace period while its creation age is not WHEN the GC runs THEN the retirement clock governs and the tree is demoted; GIVEN the same tree with a fresh retirement entry and an old creation date WHEN the GC runs THEN it stays in place.

#### Scenario: [PLUGIN-SELFSERVE-SCN-017] Concurrent flips are atomic for readers
GIVEN readers continuously reading the sidecar and its named target WHEN the CLI replaces the pointer repeatedly THEN no reader observes an absent sidecar, a torn pointer, or a missing target, and the overwhelming majority of flips complete under bounded retry.

### Requirement: [PLUGIN-SELFSERVE-REQ-005] Deletion only via the exclusive-evidence maintenance path; supported legacy recovery in the rollback contract

`purge <name>` SHALL be the sole deletion path for demoted trees: it SHALL re-check the pointer under lock, probe before delete, skip occupied trees whole, support `--dry-run`, and audit outcomes. `recover-legacy <name>` SHALL restore a real directory before an old jar starts (from remnant, newest backup, or pointer target), validate first, unlink the sidecar last, and never delete evidence; pointer rollback SHALL print this recovery contract.

#### Scenario: [PLUGIN-SELFSERVE-SCN-018] Purge deletes only demoted trees with exclusive evidence
GIVEN demoted trees beyond the keep window and live trees within it WHEN the operator runs `purge` THEN the demoted trees are deleted, the live trees and the pointer target are untouched, and the audit records the purge; GIVEN no demoted trees WHEN `purge` runs again THEN it reports nothing to purge and exits zero; GIVEN `--dry-run` THEN it lists candidates and writes nothing.

#### Scenario: [PLUGIN-SELFSERVE-SCN-019] Purge skips an occupied demoted tree whole
GIVEN an external process holding a demoted tree (working directory inside it) on Windows WHEN the operator runs `purge` THEN the occupied tree is skipped by name with its files intact — never partially deleted — while other demoted trees are purged, and the command exits zero.

#### Scenario: [PLUGIN-SELFSERVE-SCN-020] Recover-legacy restores the pre-pointer view without deleting evidence
GIVEN a migrated plugin (pointer mode, migration backup present) WHEN the operator runs `recover-legacy` THEN the real directory is restored with the pre-pointer version, the sidecar is removed, `list` reports the legacy form, and version trees, backups and remnants are unchanged; GIVEN the migration's real-directory remnant still in place WHEN `recover-legacy` runs THEN the sidecar alone is removed and the remnant is untouched; GIVEN a fresh pointer install without a migration backup WHEN `recover-legacy` runs THEN the pointer target content is materialized as the real directory; GIVEN the plugin already legacy or absent from both views, or no valid source WHEN `recover-legacy` runs THEN it is an explicit idempotent no-op or an explicit refusal; GIVEN `--dry-run` THEN it prints the plan and writes nothing.

#### Scenario: [PLUGIN-SELFSERVE-SCN-021] Rollback contract names the pre-old-jar recovery step
GIVEN a successful pointer-mode rollback WHEN the command completes THEN its output states that the protocol marker is write-only without a freshness signal, does not prove the running engine supports pointer mode, and that `recover-legacy <name>` must run before starting an old jar.
