## ADDED Requirements

### Requirement: [QG-REQ-007] Explicit-base SDD archive transitions and tooling test coverage

`scripts/check-sdd.mjs` SHALL validate archive transitions, sequential archive superseding, parked single-file proposal drafts, and active change artifacts under `openspec/`, while `scripts/tests/` changes SHALL remain mapped to trace scenarios.

#### Scenario: [QG-SCN-008] Archive transitions and parked drafts validate against base
- **WHEN** `node scripts/run-checks.mjs --profile sdd-changed --base <oid>` runs across archived changes, parked drafts, and active changes
- **THEN** sequential archived deltas, legacy ID normalizations, and parked drafts validate without false rejections while unmapped changes still fail

#### Scenario: [QG-SCN-009] Tooling test suite changes remain traced
- **WHEN** files under `scripts/tests/` are added, modified, or deleted relative to `<oid>`
- **THEN** each path is covered by a valid `trace.json` mapping and passes `node --test scripts/tests/check-sdd.test.mjs`
