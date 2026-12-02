## ADDED Requirements

### Requirement: [RPD-REQ-001] Structured cross-device references in Pop

Pop `filePath` SHALL accept array elements that are either plain path strings or `{"device": "...", "path": "..."}` reference objects, isomorphic to remote-delegate artifact pointers. Plain strings, string arrays, quoted-array strings and the URL refusal SHALL keep their shipped behavior. A bare object at the top level SHALL remain refused by type.

#### Scenario: [RPD-SCN-001] Mixed batch keeps order and quarantines remote failure

- **WHEN** a batch mixes local path strings with a reference object naming an unreachable executor state
- **THEN** local items are produced in document order with zero WS messages
- **AND** the remote ref degrades to exactly one `remote-unavailable` warning quoting the verbatim compressed ref with the remote path as `resolvedPath`
- **AND** `fileRefs.failed` counts the dropped ref

#### Scenario: [RPD-SCN-002] Malformed reference objects are readable shape errors

- **WHEN** a reference object misses `device`, misses `path`, or carries blank values
- **THEN** the refusal names the index and the missing key, never a generic parse error

### Requirement: [RPD-REQ-002] Resolution rides existing lanes with honest failure semantics

Remote references SHALL resolve only through the existing remote-executor lanes (`resolveBrowseDevice` → `RemotePickupFetch`). A reference naming THIS device SHALL be served by the local leg with an explicit notes disclosure. A reference naming an unresolvable device SHALL degrade to a warning that names the device, never a local read. Warning details SHALL name devices and transport reasons, never tickets or credentials.

#### Scenario: [RPD-SCN-003] Unresolvable device never becomes a local item

- **WHEN** a reference names a device absent from the peer roster while the local filesystem happens to hold a same-path file
- **THEN** the payload contains no item for that ref
- **AND** the single warning's detail names the unresolvable device

#### Scenario: [RPD-SCN-004] Self-named reference is a disclosed local read

- **WHEN** a reference's device matches this device's identity
- **THEN** the item is produced by the local leg with no provenance keys
- **AND** `notes` disclose that the reference names THIS device

### Requirement: [RPD-REQ-003] Pickup bytes stay on the controlled chain; cache is not an authorization source

Remote byte flow SHALL reuse the existing probe → fingerprint → `FileOpenCache` (probe-gated) → scoped transfer → pickup landing → ticket route chain. A failed source probe SHALL NEVER serve the persistent cache. Cache TTL SHALL NOT be treated as a substitute for a revocation or freshness check.

#### Scenario: [RPD-SCN-005] Revoked source never serves stale cache

- **WHEN** a fingerprint-matching persistent cache entry exists but the source probe fails (source unavailable / revoked)
- **THEN** the fetch fails with a readable reason and no bytes are served from cache

#### Scenario: [RPD-SCN-006] Unreachable peer fails honestly without local fallback

- **WHEN** the source device cannot be reached at the transport layer
- **THEN** the fetch returns a readable transport reason and performs no local read

### Requirement: [RPD-REQ-004] Consumption faces carry provenance and re-verify per render

File cards, media hydration, optimistic Canvas open and history restore SHALL carry `device` + remote path for remote items and SHALL re-request the source (`pop.readFile` with the `device` key and the REMOTE path) on every render before reading bytes through the returned pickup landing. Tab/file identity for remote items SHALL be the pickup landing path, so same-path files from different devices SHALL occupy distinct tabs with their own contents. Source failures SHALL render readable placeholder errors with zero local-read fallback. Local items SHALL keep byte-identical behavior with no `device` key on the wire.

#### Scenario: [RPD-SCN-007] Optimistic open rides the source leg

- **WHEN** a remote file card is clicked
- **THEN** a placeholder tab keyed by the pickup landing opens immediately
- **AND** exactly one `pop.readFile` frame carries the `device` key and the remote path (never the pickup path as source)
- **AND** rendering reads bytes only through the pickup ticket route

#### Scenario: [RPD-SCN-008] Same-name cross-device files never cross contents

- **WHEN** same-remote-path files from two devices are opened
- **THEN** two distinct tabs exist and each renders its own device's content

#### Scenario: [RPD-SCN-009] Source failure is honest and refuses fallback

- **WHEN** the source leg answers with an error
- **THEN** the placeholder shows a readable offline error
- **AND** no `/api/nf-file` request is issued for that item

#### Scenario: [RPD-SCN-010] Every render re-verifies the source

- **WHEN** a remote media item is hydrated twice (replay/reopen)
- **THEN** each hydration issues a fresh `pop.readFile` source request before byte fetch
- **AND** byte fetches go only through pickup landing paths

#### Scenario: [RPD-SCN-011] Local regression stays byte-identical

- **WHEN** a local file card is opened with the two-argument call
- **THEN** any emitted `pop.readFile` frame carries no `device` key
- **AND** rendering rides the existing ticket route as before
