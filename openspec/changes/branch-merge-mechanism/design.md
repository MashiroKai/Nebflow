# Design: Default Branch Merge Mechanism

## Overview
- Policy source of truth: `.nebflow/branch-policy.json` (defines `mergeOnComplete`, `integrationBranch`, and `protectedTargets`).
- Execution: on task completion, the merge executor synchronizes the integration line in an isolated temporary worktree, runs required gates, and performs `--no-ff` merge.
- Safety invariants: conflicts, newly introduced gate regressions, or protected targets (`main`, `release/*`) block merge and surface an explicit terminal state; automatic push is prohibited.
- Audit & UI: successful merge records merge commit SHA and gate evidence, cleans the temporary worktree while retaining the source branch, and updates project branch status views.
