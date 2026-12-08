# Tasks: Spec Regression Gate (Slice 1)

- [x] Author `openspec/changes/spec-gate-slice1/` (`proposal.md`, `design.md`, `specs/change-acceptance/spec.md`, `tasks.md`, `trace.json`)
- [x] Build `scripts/build-constraint-registry.py` and generate `openspec/constraint-registry.json` from `openspec/`, `CONTRIBUTING.zh-CN.md`, and `stand-dev/references/engine/merge-pipeline.md`
- [x] Implement `SpecRegressionGate.scala` and `SpecConflictMapper.scala`
- [x] Wire `DeliveryMergeCoordinator.scala` unified strict gate and OpenSpec conflict bounce payload
- [x] Upgrade `.nebflow/branch-policy.json` `acceptCheck` via `scripts/run-accept-gate.py`
- [x] Add `SpecRegressionGateSpec.scala` and update `DeliveryMergeCoordinatorSpec.scala`
- [x] Run Scala + static SDD tests and record evidence
