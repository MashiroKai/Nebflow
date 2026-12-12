## ADDED Requirements

### Requirement: [SGS-REQ-001] Panel handoff never directly advances refs

Git visualization and branch-management ask handoffs (`GitVizHandoffTool`) SHALL route requests through `HandoffToBotPort` without executing direct `git` ref updates or bypassing the unified acceptance gate.

#### Scenario: [SGS-SCN-001] Route panel handoff without mutating refs

- **WHEN** `GitVizHandoffTool` delivers a branch-merge handoff request
- **THEN** it routes through `HandoffToBotPort.deliver` and leaves target Git refs untouched

### Requirement: [SGS-REQ-002] Strict all-green evaluator and baseline-red incident halt

`SpecRegressionGate` SHALL evaluate active required constraints in `strict` mode, halting immediately with `BASELINE_RED_INCIDENT` if baseline `B` is red rather than silently waiving failures, and passing only when all baseline and candidate constraints are green.

#### Scenario: [SGS-SCN-002] Halt on baseline red and pass only on strict all-green

- **WHEN** baseline `B` has a failing required constraint
- **THEN** the gate halts with `BASELINE_RED_INCIDENT` (`baseline_red_incident`) without merging
- **AND** when baseline `B` is clean and all candidate `M` constraints pass, the gate returns `STRICT_GATE_PASSED`

### Requirement: [SGS-REQ-003] Spec weakening guard

The unified gate SHALL block `SPEC_WEAKENED` (`spec_weakened`) whenever a candidate deletes a registered test, marks it skipped, or weakens assertions under the same constraint ID without an OpenSpec retirement.

#### Scenario: [SGS-SCN-003] Block deleted, skipped, or weakened constraints

- **WHEN** a candidate removes, skips, or weakens a registered constraint test
- **THEN** `SpecRegressionGate` rejects the candidate with `SPEC_WEAKENED`

### Requirement: [SGS-REQ-004] OpenSpec conflict mapping and two-way spec escalation

On text conflict, `SpecConflictMapper` SHALL map conflicted files to owning OpenSpec changes with scenario excerpts and `targetBaseSha`, and SHALL escalate two-way edits to the same OpenSpec spec without auto-picking sides.

#### Scenario: [SGS-SCN-004] Map conflicts to OpenSpec and escalate two-way spec edits

- **WHEN** a merge produces text conflicts on files traced by OpenSpec or two-way edits to the same `spec.md`
- **THEN** the bounce payload includes owning OpenSpec change excerpts and `targetBaseSha`, and marks two-way spec conflicts for `spec_change_workflow` escalation

### Requirement: [SGS-REQ-005] Mandatory behavior tests in branch policy acceptCheck

`DeliveryMergeCoordinator` SHALL route both `accept` and `tryAutoAcceptOnDelegateCompleted` through the same unified gate, rejecting missing or `--manifest-only`-only `acceptCheck` configurations.

#### Scenario: [SGS-SCN-005] Enforce unified behavior gate without manifest-only bypass

- **WHEN** `acceptCheck` is missing or `--manifest-only` without behavior tests
- **THEN** `DeliveryMergeCoordinator` fails closed (`gate_not_configured`)
