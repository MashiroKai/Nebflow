## ADDED Requirements

### Requirement: [UUP-REQ-001] One panel structure and identity alignment across secondary surfaces

Personal and contact identity views SHALL align on a shared centered column; secondary panels SHALL use Canvas control materials and dimensions. Settings SHALL group into general, models and services, runtime, advanced, and about, with no account group, account card, or device slot. Contact save/cancel SHALL appear only for pending changes while keeping per-field persistence, readback, and failure recovery. Static gates do not prove rendered geometry, focus, or occlusion.

#### Scenario: [UUP-SCN-001] Static panel contract

- **WHEN** the panel-uniform gate runs over the web sources
- **THEN** the two identity consumers, the contact bottom actions and close guard, and the five settings group identifiers are present in the contracted source markers, and the retired account group, account card and settings device slot are absent from the contracted sources

#### Scenario: [UUP-SCN-002] Pending-change-only contact actions

- **WHEN** a contact form has no pending change, and when it has one
- **THEN** the save and cancel actions are hidden while there is no pending change and shown once a field is edited
