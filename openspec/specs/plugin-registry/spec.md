## Purpose
Define plugin registry scanning, standref pointer resolution, shadow rules, and explicit failure reporting.

## Requirements

### Requirement: [PLUGIN-REGISTRY-REQ-001] Standref pointer resolution with explicit failure

The plugin registry scan SHALL resolve `plugins/<stem>.standref` files to in-root version trees, shadow same-stem real directories without duplicate rejection, require stem-to-manifest-name equality, and surface dangling, unparseable, out-of-root, or mismatched pointers as named rejections. Scan signatures SHALL cover resolved target trees, `plugins.removed` tombstones SHALL filter by pointer name, and the protocol marker SHALL be maintained best-effort.

#### Scenario: [PLUGIN-REGISTRY-SCN-001] Pointer resolution and shadow rule
GIVEN a sidecar naming a complete version tree WHEN the registry scans THEN the plugin resolves with `dir` equal to the version leaf and `resolve(name)` reaches it; GIVEN additionally a same-stemmed real directory WHEN the registry scans THEN exactly one candidate survives (the pointer leaf) with no rejection; GIVEN the sidecar removed WHEN the registry rescans THEN the real directory is live again.

#### Scenario: [PLUGIN-REGISTRY-SCN-002] Dangling and mismatched pointers are named rejections
GIVEN a sidecar whose target directory is missing WHEN the registry scans THEN the plugin is listed as rejected with a dangling-pointer reason (not silently absent); GIVEN a pointer with unparseable JSON or a stem not matching the target manifest name WHEN the registry scans THEN the pointer is rejected by name with the corresponding reason.

#### Scenario: [PLUGIN-REGISTRY-SCN-003] Flip triggers rescan; damaged trees surface
GIVEN a pointer live at version one WHEN the sidecar is flipped to a second complete tree THEN the next scan serves the new leaf; GIVEN a live version tree damaged below loadability THEN the next scan rejects the plugin by name (the signature covers targets outside `plugins/`).

#### Scenario: [PLUGIN-REGISTRY-SCN-004] Protocol marker is engine-owned
GIVEN any scan on a data root without the protocol marker WHEN the scan completes THEN the marker exists declaring `standref: true`; GIVEN the marker deleted WHEN the next scan runs THEN it is rewritten; scan failures never result from marker write failures.
