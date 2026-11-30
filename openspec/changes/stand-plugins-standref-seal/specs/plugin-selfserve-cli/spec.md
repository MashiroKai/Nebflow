## ADDED Requirements

### Requirement: [PLUGIN-SELFSERVE-REQ-004] Engine-negotiated pointer replacement over immutable version trees

When the data root carries the engine-written protocol marker (`.stand-plugins-protocol.json` with `standref: true`) the CLI SHALL perform install and pointer-managed rollback by writing the new package wholly into a version tree under `plugins-versions/<name>/`, validating the copy, then atomically replacing the sidecar pointer `plugins/<name>.standref`; it SHALL NOT rename or otherwise mutate the live destination tree during a pointer-mode swap, SHALL keep the previous version trees for rollback, and SHALL record the swap in the mutation audit like every other real write. The CLI SHALL NOT write the protocol marker. Without a present and parseable marker the CLI SHALL behave exactly as before (legacy platform swap). Rollback SHALL select the newest non-current version leaf, fall back to the newest legacy backup when no version tree exists, and SHALL fail explicitly — leaving the pointer untouched — when no source exists. Migrating an existing real directory SHALL preserve it as a timestamped backup before the flip; moving it away afterwards SHALL be best-effort, and an occupied leftover SHALL stay harmless without failing the swap. Garbage collection SHALL keep the newest three version trees, SHALL additionally never delete a version tree younger than a grace period long enough to exceed any in-flight registry scan (default 120 seconds — the scan digests every live package and can outlast a rapid-swap sequence), SHALL never delete the tree the pointer names, and SHALL treat failures as lossless skips.

#### Scenario: [PLUGIN-SELFSERVE-SCN-012] Marker negotiation keeps old engines untouched
GIVEN a data root without the engine-written protocol marker WHEN the CLI installs a package THEN it uses the legacy platform swap, creates a real directory, and creates no sidecar and no version tree; GIVEN the marker present WHEN the CLI installs THEN it writes a version tree, atomically flips the sidecar, and never creates a real directory for a fresh install.

#### Scenario: [PLUGIN-SELFSERVE-SCN-013] Replacement flips the pointer and keeps both trees
GIVEN the marker present and a pointer-installed plugin WHEN the CLI installs a new version THEN the sidecar names the new version leaf, both version trees remain on disk, `list` reports the new version with `standref: true`, and the audit records the pointer mode.

#### Scenario: [PLUGIN-SELFSERVE-SCN-014] Occupation cannot refuse a pointer swap
GIVEN the marker present, a legacy real directory installed, and an external process holding the directory as its working directory WHEN the CLI installs a new version THEN the command succeeds, the sidecar names the new version leaf, the occupied real directory either moved aside or stays as a shadowed leftover, and `list` reports only the new version.

#### Scenario: [PLUGIN-SELFSERVE-SCN-015] Rollback flips back; failure is explicit
GIVEN a pointer-managed plugin with at least two version trees WHEN the CLI rolls back THEN the sidecar names the previous version leaf and `list` reports it; GIVEN only the current version tree and no backup WHEN the CLI rolls back THEN the command exits nonzero, names the missing source, and the sidecar still names the current leaf.

#### Scenario: [PLUGIN-SELFSERVE-SCN-016] Writer crash leaves a complete tree
GIVEN the marker present WHEN an install is killed at an arbitrary point THEN the registry afterwards resolves the plugin to either the previous or the new complete version (never absent, never dangling), the audit either records the completed install or nothing, and a subsequent real install succeeds and reclaims orphaned version trees.

#### Scenario: [PLUGIN-SELFSERVE-SCN-017] Concurrent flips are atomic for readers
GIVEN readers continuously reading the sidecar and its named target WHILE the CLI replaces the pointer repeatedly THEN no reader observes an absent sidecar, a torn pointer, or a missing target, and the overwhelming majority of flips complete under bounded retry.
