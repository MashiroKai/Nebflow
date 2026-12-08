# Design: Spec Regression Gate (Slice 1)

## Components
1. `scripts/build-constraint-registry.py`: Scans `openspec/specs/*/spec.md`, `openspec/changes/*/trace.json` (excluding `archive/`), `CONTRIBUTING.zh-CN.md`, and `stand-dev` `merge-pipeline.md` to produce `openspec/constraint-registry.json`. Each constraint records `id`, `openSpecSource`, `testSelector`, `verificationMode` (`automated` vs `manual_acceptance`), and `verifiable` (`true` vs `false`). Entries without an executable test selector are marked `manual_acceptance` (`verifiable: false`) and never reported as green.
2. `nebflow.core.project.SpecRegressionGate`:
   - `evaluateStrict(...)`: Evaluates active required automated constraints on baseline `B` and candidate `M`. Blocks `SPEC_WEAKENED` if any required constraint is missing, deleted, or skipped; blocks `EVIDENCE_INCOMPLETE` on timeout/parse error/empty constraint set; halts with `BASELINE_RED_INCIDENT` if baseline `B` itself is red (never silently waiving); passes only when baseline `B` is clean and all candidate `M` constraints pass.
   - `detectSpecWeakening(...)`: Compares `openspec/constraint-registry.json` and test selectors between `baseSha` and candidate `M` to reject deleted/skipped tests or weakened assertions without an OpenSpec retirement.
3. `nebflow.core.project.SpecConflictMapper`:
   - Maps conflicted files from `git diff --name-only --diff-filter=U` to owning `openspec/changes/*/trace.json` entries, extracts scenario excerpts from `specs/*/spec.md` and `design.md`, and attaches `targetBaseSha`.
   - Detects two-way edits to the same `openspec/` spec/change between `targetBaseSha` and `sourceBranch`, setting `escalationRequired = true` (`spec_change_workflow`) without auto-picking ours/theirs.
4. `DeliveryMergeCoordinator`:
   - Routes both `accept` and `tryAutoAcceptOnDelegateCompleted` through the same unified gate.
   - Refuses `not-configured` or `--manifest-only`-only `acceptCheck` when behavior tests are absent.
   - Upgrades `.nebflow/branch-policy.json` `acceptCheck` to `python scripts/run-accept-gate.py` (manifest pre-check + mandatory behavior tests).
