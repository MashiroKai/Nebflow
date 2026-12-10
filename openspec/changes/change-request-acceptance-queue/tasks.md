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

## Backlog（显式登记 · 未排期，待前置依赖满足后立项）
- [ ] **构建缓存复用（规范 P5 后半）** — 前置依赖：单写者落地开关上线（P3）、分支验收队列候选构建与门禁路径稳定运行且隔离工作树回收机制就绪（P2/P5 前半）。
- [ ] **外部仓 PR / squash 渠道** — 前置依赖：目标仓交付策略支持外部分支推送与 squash/PR 映射（P1/P3）、单写者落地契约与 `DeliveryReceipt` 溯源字段定型。
- [ ] **插件打包与挂载验证** — 前置依赖：`plugin-seed-parity` 与 `tools/stand-plugins` 安装/挂载校验链路就绪、验收队列门禁接入插件打包产物的自动化回归测试。
