# Specification: Change Request & Branch Acceptance Queue

## ADDED Requirements

### Requirement: [CRAQ-REQ-001] Panel and Handoff Requests Enqueue Without Mutating Refs
Every change request initiated from Git/Project panels, Ask handoffs, CLI, or delegate completion MUST enter the serialized change-acceptance queue and MUST NOT directly mutate any authoritative Git ref.

#### Scenario: [CRAQ-SCN-001] Submit change request from panel or handoff
- **WHEN** a change request is submitted for a registered worktree and target ref
- **THEN** a durable `ChangeRequest` (`status = queued`) is persisted before returning ACK
- **AND** no authoritative target ref is updated during submission.

### Requirement: [CRAQ-REQ-002] Invariants & Fault Matrix (F01-F13)
The acceptance queue SHALL enforce checked-out target blocking, target drift invalidation, stale round rejection, crash recovery via durable `LandIntent`, spec-weakening guards, orthogonal cleanup, and per-worktree cache isolation.

#### Scenario: [CRAQ-SCN-002] Checked-out target blocks live landing
- **WHEN** the target ref (e.g., `refs/heads/feat/base`) is checked out in the primary checkout or any worktree, or the tree is dirty / mid-rebase / mid-merge
- **THEN** live landing is blocked with `reasonCode = TARGET_CHECKED_OUT` (or `TARGET_OCCUPIED`)
- **AND** the primary checkout and its uncommitted changes remain untouched.

#### Scenario: [CRAQ-SCN-003] Target drift or post-approval revision invalidates candidate
- **WHEN** the target ref moves after candidate `M` was validated, or policy version changes, or source branch `S` changes after approval
- **THEN** the prior approval and candidate `M` are invalidated (`reasonCode = TARGET_DRIFT` or `APPROVAL_STALE`)
- **AND** the old candidate never overwrites the moved target ref.

#### Scenario: [CRAQ-SCN-004] Stale round and late worker results are ignored
- **WHEN** a queue round expires or is superseded by a new revision, and a late result arrives for the old round/revision
- **THEN** the late result is recorded as non-authoritative evidence and MUST NOT advance the target ref or overwrite current revision state.

#### Scenario: [CRAQ-SCN-005] Crash recovery via durable LandIntent
- **WHEN** the engine restarts after a crash before `update-ref`, after `update-ref` before receipt write, or after receipt write before cleanup
- **THEN** `reconcilePendingIntents` runs before dequeuing any new head, reconciles at-most-once landing, and preserves recovery evidence.

#### Scenario: [CRAQ-SCN-006] Spec weakening guard blocks reduced or skipped assertions
- **WHEN** a candidate removes a baseline-required constraint/test ID, marks it skipped, or lacks valid gate provenance in `strict` or `no-new-red` mode
- **THEN** acceptance fails closed with `reasonCode = SPEC_WEAKENED` or `EVIDENCE_INCOMPLETE`.

#### Scenario: [CRAQ-SCN-007] Landed-but-unreclaimed orthogonal CleanupJob
- **WHEN** a change is `landed` and worktree removal succeeds while branch deletion fails (or path is later reused for a different branch/SHA)
- **THEN** `landed` remains intact, `CleanupJob` retries idempotently without re-merging, and path reuse rejects deletion (`REJECTED_PATH_REUSE`).

#### Scenario: [CRAQ-SCN-008] Per-worktree cache isolation
- **WHEN** multiple worktrees execute build/test gates concurrently using isolated workspace cache directories
- **THEN** cleaning one worktree's temporary cache does not corrupt or delete another worktree's cache or artifacts.
