## Purpose
Define plugin registry scanning, standref pointer resolution, shadow rules, and explicit failure reporting.

## Requirements

### Requirement: [PLUGIN-REGISTRY-REQ-001] Standref pointer resolution with explicit failure

The plugin registry scan SHALL treat `plugins/<stem>.standref` regular files as pointer candidates resolving to a version tree inside the data root; SHALL shadow a real directory of the same stem while its pointer exists (it is not a second candidate and MUST NOT trigger duplicate-identity rejection); SHALL require the pointer stem to equal the target manifest name; and SHALL surface a dangling, unparseable, out-of-root, or identity-mismatched pointer as a named rejection — never a silent skip or an absent plugin without a reason. The scan cache signature SHALL include each resolvable pointer target's tree so damage to a live version tree resurfaces as an explicit rejection on the next read. `plugins.removed` tombstones SHALL filter pointer-managed plugins by pointer name. The scan SHALL maintain the engine-written protocol marker at the data root (write-if-missing, best-effort; scan is never blocked by marker failures).

#### Scenario: [PLUGIN-REGISTRY-SCN-001] Pointer resolution and shadow rule
GIVEN a sidecar naming a complete version tree WHEN the registry scans THEN the plugin resolves with `dir` equal to the version leaf and `resolve(name)` reaches it; GIVEN additionally a same-stemmed real directory WHEN the registry scans THEN exactly one candidate survives (the pointer leaf) with no rejection; GIVEN the sidecar removed WHEN the registry rescans THEN the real directory is live again.

#### Scenario: [PLUGIN-REGISTRY-SCN-002] Dangling and mismatched pointers are named rejections
GIVEN a sidecar whose target directory is missing WHEN the registry scans THEN the plugin is listed as rejected with a dangling-pointer reason (not silently absent); GIVEN a pointer with unparseable JSON or a stem not matching the target manifest name WHEN the registry scans THEN the pointer is rejected by name with the corresponding reason.

#### Scenario: [PLUGIN-REGISTRY-SCN-003] Flip triggers rescan; damaged trees surface
GIVEN a pointer live at version one WHEN the sidecar is flipped to a second complete tree THEN the next scan serves the new leaf; GIVEN a live version tree damaged below loadability THEN the next scan rejects the plugin by name (the signature covers targets outside `plugins/`).

#### Scenario: [PLUGIN-REGISTRY-SCN-004] Protocol marker is engine-owned
GIVEN any scan on a data root without the protocol marker WHEN the scan completes THEN the marker exists declaring `standref: true`; GIVEN the marker deleted WHEN the next scan runs THEN it is rewritten; scan failures never result from marker write failures.
