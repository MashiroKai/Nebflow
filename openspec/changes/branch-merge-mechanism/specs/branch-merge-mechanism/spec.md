## ADDED Requirements

### Requirement: [BMM-REQ-001] Isolated no-ff merge to integration branch with policy gates
When `mergeOnComplete` is enabled in `.nebflow/branch-policy.json`, completed tasks SHALL merge `--no-ff` into the configured integration branch inside an isolated temporary worktree after passing required gates, while blocking protected targets (`main`, `release`) and prohibiting automatic push.

#### Scenario: [BMM-SCN-001] Successful gated merge into integration branch
- **WHEN** a task completes on a feature branch with `mergeOnComplete` enabled and all gates pass
- **THEN** the executor merges `--no-ff` into the integration branch in an isolated worktree, records the merge SHA, and cleans up the temporary worktree without pushing
