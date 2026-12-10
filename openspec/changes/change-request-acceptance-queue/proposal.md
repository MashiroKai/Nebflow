# Proposal: Stand Change Request, Branch Acceptance Queue, and Recoverable Reclamation

## Summary
Replace ad-hoc ref-writing entrypoints with a single, serialized, idempotent, crash-recoverable change-acceptance and reclamation pipeline for Stand projects, starting with `D:/stand/stand` as the first real integration target.

## User Problem
Currently, multiple paths can mutate Git refs or delete worktrees without unified serialization, durable intent logging, candidate-SHA approval binding, spec-weakening checks, or recoverable cleanup:
1. `DeliveryMergeCoordinator.accept` (`src/main/scala/nebflow/core/project/DeliveryMergeCoordinator.scala:150-308`) executes immediate `git update-ref` and `git worktree remove` without a per-target queue, round lease, OS-level single-writer lock, durable `LandIntent`, or checked-out target occupancy guard.
2. `DelegateTerminal.onTerminalCleanup` (`src/main/scala/nebflow/core/delegate/DelegateTerminal.scala:254-260`) triggers `tryAutoAcceptOnDelegateCompleted` (`DeliveryMergeCoordinator.scala:339-398`) directly on delegate completion.
3. `ProjectsRoutes` (`src/main/scala/nebflow/gateway/ProjectsRoutes.scala:340-467`) exposes `POST /projects/:name/branch-merges`, calling `DeliveryMergeCoordinator.accept` directly.
4. `scripts/stand-wt.py` (`cmd_land:675-805`, `cmd_gc:492-672`) performs direct `git update-ref`, `git worktree remove`, and `git branch -d`.
5. `BlockingSubagent` (`src/main/scala/nebflow/core/tools/BlockingSubagent.scala:310-311`) runs `git worktree remove --force` and `git branch -D` for unchanged subagent worktrees.
6. `NodeEditTool.reclaimAbandonedWorktree` (`src/main/scala/nebflow/core/tools/NodeEditTool.scala:1764-1809`) runs `git worktree remove` and `git branch -d`.
7. `PluginSourceInstall` (`src/main/scala/nebflow/core/plugin/PluginSourceInstall.scala:545`) and `PluginSourceSync` (`src/main/scala/nebflow/core/plugin/PluginSourceSync.scala:561`) run `git checkout` on plugin clones (non-project-ref).
8. `GitVizHandoffTool` (`src/main/scala/nebflow/core/tools/GitVizHandoffTool.scala:150-181`) and `WsAskHandlers` (`src/main/scala/nebflow/gateway/WsAskHandlers.scala:515-591`) produce handoff requests without direct git writes; these must route into the unified change-request queue.

## Intended Behavior
- **P0**: Complete bypass/permission matrix, plugin contract matrix, and formal OpenSpec (`proposal.md`, `design.md`, `tasks.md`, `specs/change-acceptance/spec.md`, `trace.json`).
- **P1**: Unified `TaskBinding`, `ChangeRequest`/`ChangeRevision` with idempotency keys, shadow queue keyed by `(repoId, fullTargetRef)`, and `OpenSpec <-> Test <-> Evidence` mapping (`GIT-HANDOFF-01`).
- **P2**: Single-writer OS lock, checked-out target occupancy guard (blocking whenever any worktree holds `feat/base`; primary checkout switched to `dev/main`), `strict` vs `no-new-red` with spec-weakening guard, durable `LandIntent` + crash recovery, and orthogonal recoverable `CleanupJob` with dry-run `cleanup plan`.
- **P3–P5**: Gated on user confirmation of the two-panel HTML preview (`20261208_181323_Stand.html`) and explicit authorization before switching any live integration ref or deleting any historical worktree.

## Non-Goals
- Forking Git, rewriting the merge engine, introducing a VFS in v1, or auto-deleting historical worktrees.
- Modifying `main`, `release/*`, or `feat/base` directly in the primary checkout (`D:/stand/stand`, now on `dev/main`).
- Implementing frontend panel UI changes before user visual confirmation.
