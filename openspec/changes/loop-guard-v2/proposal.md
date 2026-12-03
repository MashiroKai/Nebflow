# Loop guard v2: detection-judgement separation, never freeze the main session

## Scope

Rework the loop guard so a suspected loop no longer directly freezes or terminates the observed session. Phase 1 fixes the 2026-12-03 incident defects: the cross-turn ghost-scan misfire, the root-session freeze exposure, blocked user-message wake channels, and the 365-day freeze TTL. Phase 2 moves the处置 step to a small-LLM judge: the guard only raises a suspicion; the judge decides pass / rewind-and-inject / escalate-human, with fail-open timeouts. Phase 3 routes the three highest-false-positive rule guards (AgentInstructionWriteGate, AskBashGuard, BashTool danger grey zone) through the same small-model judge with a fail-closed timeout contract.

## User problem

On 2026-12-03 01:09 the root session was frozen by a ghost cross-turn scan (an unrelated successful Pop/Mail batch escalated a warned fingerprint from a previous turn), and no inbound channel could wake it: Feishu user messages were queued silently, ImmediateInput user messages were queued silently, and the freeze TTL was 365 days. The author lost the main session for ~6 hours.

## Author rulings (2026-12-03 night; delegated decision under author authorization)

The following five defaults were decided by Spider on 2026-12-03 night under the author's authorization. **The author may overturn any of these decisions.**

1. **Q1 = A:** Root may automatically rewind looping rounds only when no irreversible side effect is crossed and the rewind remains within the current user-message boundary; otherwise escalate to a human.
2. **Q2 = A:** Small-model timeout/unavailability is fail-open for Root (release + strong reminder + cooldown; never freeze the main session); child sessions use deterministic hard thresholds and fail-closed termination.
3. **Q3 = B:** Loop freeze expires after a configurable 30 minutes by default; a user message from any channel can wake it at any time.
4. **Q4 = A:** Ship/merge Phase 1 stop-the-bleeding independently before Phases 2 and 3; do not make it wait for later phases.
5. **Q5 = B:** Phase 3 initially covers only the grey zones in `AgentInstructionWriteGate`, `AskBashGuard`, and `BashTool`.

## Implementation record (2026-12-03)

- **Deviation from Q4:** despite the ruling to merge Phase 1 independently before Phases 2 and 3, the complete three-phase change was merged into `feat/base` in commit `a301c6ceb` before the requested evidence-first phase split. The merge contains 22 files and 2,893 insertions (the phase-1 source/test commit is `4da62406d`; phase 2 and 3 were already stacked on the same branch). This was an execution deviation, not an author-approved change to the ruling.
- A later attempt to cherry-pick `4da62406d` to a separate phase-1 branch based on a newer `feat/base` conflicted in `LoopGuardFrozenWakeSpec.scala`; resolving the conflict produced only test-file delta because the base already contained the merged implementation. Therefore that branch is not a valid isolated implementation and must not be represented as a separate phase-1 merge.
- The shared primary checkout also showed concurrent commits around `a301c6ceb`; no reset/checkout/force operation was used. The complete merge remains in reachable `feat/base` history at the time of this record. Revert/restore must be coordinated against the current shared branch state, not performed by rewriting history.
- Verification evidence recorded so far: `sbt "testOnly nebflow.core.processor.LoopGuardSpec nebflow.agent.LoopGuardWiringSpec nebflow.agent.LoopGuardFrozenWakeSpec" scalafmtCheckAll` completed with exit 0; **66 tests passed, 0 failed/errors**, and `scalafmtCheckAll` exited 0. The phase-2/3 targeted suites and complete post-merge gate have not yet been verified against the latest `feat/base`.

## Non-goals

- No change to the deterministic detection signals themselves beyond the ghost-scan fix and the transient-pattern additions.
- No new provider or model slot: the judge uses the existing `small-llm` virtual slot via `LlmKernel` + `CandidateSource.SmallLlmModel`.
- No panel UI work in this change (WS frames only, existing surfaces).
- Rule guards outside the three named guards keep pure deterministic behaviour.
