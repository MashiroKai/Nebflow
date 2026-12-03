# Loop guard v2: detection-judgement separation, never freeze the main session

## Scope

Rework the loop guard so a suspected loop no longer directly freezes or terminates the observed session. Phase 1 fixes the 2026-12-03 incident defects: the cross-turn ghost-scan misfire, the root-session freeze exposure, blocked user-message wake channels, and the 365-day freeze TTL. Phase 2 moves the处置 step to a small-LLM judge: the guard only raises a suspicion; the judge decides pass / rewind-and-inject / escalate-human, with fail-open timeouts. Phase 3 routes the three highest-false-positive rule guards (AgentInstructionWriteGate, AskBashGuard, BashTool danger grey zone) through the same small-model judge with a fail-closed timeout contract.

## User problem

On 2026-12-03 01:09 the root session was frozen by a ghost cross-turn scan (an unrelated successful Pop/Mail batch escalated a warned fingerprint from a previous turn), and no inbound channel could wake it: Feishu user messages were queued silently, ImmediateInput user messages were queued silently, and the freeze TTL was 365 days. The author lost the main session for ~6 hours.

## Author rulings (2026-12-03, verbatim summary)

1. A confirmed true loop MAY auto-rewind the looping rounds (recommended, accepted).
2. When the small model times out or is unavailable, the session is released — never frozen (fail-open).
3. Loop freezes auto-expire after 30 minutes (configurable).
4. No separate hotfix merge: all three phases land together in one merge.
5. Rule-guard LLM assist covers only the three highest-misjudgement guards first.

## Non-goals

- No change to the deterministic detection signals themselves beyond the ghost-scan fix and the transient-pattern additions.
- No new provider or model slot: the judge uses the existing `small-llm` virtual slot via `LlmKernel` + `CandidateSource.SmallLlmModel`.
- No panel UI work in this change (WS frames only, existing surfaces).
- Rule guards outside the three named guards keep pure deterministic behaviour.
