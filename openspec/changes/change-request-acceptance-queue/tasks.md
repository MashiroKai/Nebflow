# Tasks: Change Request, Branch Acceptance Queue, and Recoverable Reclamation

## P0: Baseline, Bypass Inventory, Plugin Verification & Formal OpenSpec
- [x] Survey all ref-writing & handoff entrypoints (`DeliveryMergeCoordinator`, `DelegateTerminal`, `ProjectsRoutes`, `scripts/stand-wt.py`, `BlockingSubagent`, `NodeEditTool`, `PluginSourceInstall`/`Sync`, `GitVizHandoffTool`)
- [x] Verify plugin manifest, permissions, mount points, and `plugin-seed-parity`
- [x] Create isolated worktree `change-queue-20261208` (`feat/change-queue-20261208` from `feat/base`)
- [x] Author formal OpenSpec (`proposal.md`, `design.md`, `tasks.md`, `specs/change-acceptance/spec.md`, `trace.json`)

## P1: Change Request, TaskBinding, Idempotent Queue & Constraint Mapping
- [x] Implement `ChangeQueueModels.scala` (TaskBinding, ChangeRequest, ChangeRevision, TargetQueue, Attempt, LandIntent, DeliveryReceipt, CleanupJob, ConstraintMapping)
- [x] Implement `ChangeQueueStore.scala` (durable persistence, atomic writes, OS-level `FileChannel.tryLock()` single-writer lock)
- [x] Implement submission, idempotency, revision monotonicity, shadow queue, and `GIT-HANDOFF-01` constraint mapping in `ChangeAcceptanceEngine.scala`
- [x] Wire `DeliveryMergeCoordinator` and `ProjectsRoutes` change-queue endpoints (`/api/projects/:name/changes`, `/api/projects/:name/cleanup-plan`)

## P2: Validation, Single-Writer Landing, Crash Recovery & Recoverable Reclamation
- [x] Implement checked-out target occupancy guard (`feat/base` primary checkout blocked without `--shadow` / dedicated integration repo)
- [x] Implement target drift & post-approval revision invalidation (`F04`)
- [x] Implement stale round lease & late worker rejection (`F02`, `F03`)
- [x] Implement durable `LandIntent` & startup `reconcilePendingIntents` crash recovery (`F07`)
- [x] Implement `strict` vs `no-new-red` evaluator with spec-weakening guard (`F06`)
- [x] Implement orthogonal `CleanupJob` dry-run `planCleanup` & idempotent `executeCleanup` with path-reuse guard (`SI-08`, `F10`)
- [x] Implement automated tests covering all 7 hard scenarios & `F01`–`F13` in `ChangeAcceptanceEngineSpec.scala`
- [x] Run Stand self-reclamation dry-run preview (`cleanup plan`) without deleting any historical worktree

## P3–P5: Live Switch, Two-Panel UI & Historical Cleanup (Gated)
- [ ] **GATE (User Confirmation Required)**: Confirm two-panel HTML preview (`20261208_181323_Stand.html`) before any frontend UI implementation (P4)
- [x] **GATE (Authorization Required)**: Authorize dedicated un-checked-out integration target or primary checkout switch before enabling live single-writer landing on `feat/base` (P3) — primary checkout `D:/stand/stand` switched to `dev/main` (2026-12-10)
- [ ] **GATE (Authorization Required)**: Authorize batch deletion list from dry-run `cleanup plan` before removing any historical worktree (P5)
