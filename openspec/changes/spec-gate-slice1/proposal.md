# Proposal: Spec Regression Gate (Slice 1)

## Summary
Deliver the minimum mandatory Spec Regression Gate on `feat/base` ahead of the full change-acceptance queue (Slice 2):
1. Build the initial effective constraint registry (`openspec/constraint-registry.json`) from `openspec/`, `CONTRIBUTING.zh-CN.md`, and `stand-dev/references/engine/merge-pipeline.md`, including `GIT-HANDOFF-01`.
2. Wire the strict all-green evaluator, baseline-red incident halt, and spec-weakening guard (`SpecRegressionGate`) into `DeliveryMergeCoordinator` so both `accept` and `tryAutoAcceptOnDelegateCompleted` share one unified gate with zero bypasses.
3. Map merge text conflicts to owning OpenSpec changes (`SpecConflictMapper`) with scenario excerpts and target SHA, escalating two-way spec edits without auto-picking sides.
4. Upgrade `.nebflow/branch-policy.json` `acceptCheck` from `--manifest-only` to mandatory behavior tests with manifest check as a pre-check.
