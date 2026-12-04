# Design

## Phase 1 — stop the bleeding

1. **Ghost scan fix** (`LoopGuard.evaluate`): cross-turn (`crossTurn`) and recurrence (`recurrenceHit`) upgrades now require the fingerprint to appear **in the current round's failed events** (`currentFailedFps`). A historical counter alone can never escalate. This kills the 12-03 shape: warned `SendMessage` fp in turn N-1 + unrelated successful `Pop`/`Mail` in turn N ⇒ Freeze.
2. **Transient pattern additions**: device/channel-unreachable forms (`could not be reached on any channel`, `device ... offline`, `peer not connected`, waiting-for-reconnect) join `DefaultTransientPatterns`, so external-condition waits get the ×3 threshold amplification instead of deterministic-loop treatment.
3. **Root never frozen by the guard** (`LoopGuard.downgradeForRoot` + mount point in `AgentSessionExecution`): with `rootFreezeExempt=true` (default), `Freeze` and `Terminate` verdicts on `depth == 0` sessions are downgraded to L0 warnings; sub-sessions keep the existing ladder. Bookkeeping (counters) is unchanged so reminders still escalate.
4. **User messages always wake**: `AgentFrozen.frozen` gains two wake legs:
   - `ExternalEvent(source="bridge", eventType="user-message")` (Feishu / WeChat) — inject the bridge payload as a `source="bridge"` user message, reset the cross-turn window, resume immediately (same leg as `UserInput` wake: `freeze-wake` log, `Resumed` frame, mailbox sweep, `DispatchCause.UserWake`).
   - `ImmediateInput(fromUser=true)` (Web UI immediateInput / CLI) — same wake leg. System injections (`fromUser=false`) keep the queue-only semantics (zero-token iron rule D2).
   - All other `ExternalEvent` types keep queue semantics verbatim.
5. **30-minute auto-expiry**: `LoopFreezeResumeMs` (365 days) is replaced by `AgentActor.loopFreezeResumeMs`, reading `supervision.loopGuard.freezeTtlMs` (default 30 min, non-positive falls back to default). The existing `CheckFreezeGate` resume leg already handles `resumeAt` elapse; the resume path resets nothing extra because the wake paths reset the cross-turn window.

Config keys added: `supervision.loopGuard.rootFreezeExempt` (bool, default true), `supervision.loopGuard.freezeTtlMs` (ms, default 1_800_000).

## Phase 2 — small-model judgement

1. **Detection-judgement separation**: `LoopGuard` stays the pure detector but its `Freeze` verdict is renamed at the mount point into `SuspectLoop(evidence)`. The mount point no longer sends `ToolsComplete(freezeAfter=...)` directly; instead the session blocks (the tool pipeline returns a suspended state) while a judge leg runs.
2. **`LoopJudgeLeg`** (`nebflow.llm.decision`): one `LlmKernel.run` call with `CandidateSource.SmallLlmModel`, site `KernelCallSites.LoopJudge` (new `KernelCallSites` entry appended to `all`). Input = a compact evidence packet (session identity + task summary + last N condensed rounds + the repeated-focus fingerprint with full error text + side-effect markers). Output parsed as strict single-line JSON: `{"decision":"pass|rewind_and_inject|escalate_human", "reason": "...", "rewindToMessageIdx": N, "injectMessage": "..."}`.
3. **Fail-open**: timeout (default 15s, configurable `supervision.loopJudge.timeoutMs`) or any failure ⇒ release the session with a strong system-reminder warning; never freeze. A 429/rate-limit error is treated as a transient judge failure ⇒ no verdict recorded (the deterministic Warn ladder still applies next round).
4. **Rewind safety rails**: `rewindToMessageIdx` must be ≥ the current turn's start message boundary; max 20 messages of rewind; never across a user message; no rewind across an already-succeeded irreversible side effect (successful `SendMessage`/`Mail`/non-readonly Bash in the discarded range ⇒ refuse and fall back to pass-with-warning). Rewind reuses `durableSwapMessages` (same write path as compaction) and clears the loop counters for the discarded fingerprints; the inject message is appended as a user message and the turn resumes. Both actions log an audit line (`loop-judge` event).
5. **Config**: `supervision.loopJudge.timeoutMs` (default 15000), `supervision.loopJudge.enabled` (default true). Model = `small-llm` slot sidecar (existing `SchemePolicy.smallLlmModel()`; cheapest tier by existing config, no new key). Judge stub for tests = function field on the leg (LlmAllocator precedent).

## Phase 3 — rule-guard small-model assist

1. **`RuleJudgeLeg`**: same machine shape as LoopJudgeLeg with a reasoning-blind packet: current user instruction (raw) + tool name + bare arguments only — no assistant prose, no tool output. Output JSON `{"decision":"allow|deny","reason":"..."}`.
2. **Coverage**: exactly three gates, each only at its grey-zone branch:
   - `AgentInstructionWriteGate`: when a Bash command's heuristic target extraction is ambiguous (mixed redirect/heredoc/variable forms) and the structural decision is RequireCard, ask the judge; allow ⇒ proceed without card, deny ⇒ keep card.
   - `AskBashGuard`: when a command is rejected solely by the raw forbidden-characters scan (a read-only-looking command containing `>`/`$` inside quotes), ask the judge; allow ⇒ run through the existing argv validator with the offending form quoted-safe, deny ⇒ refuse (existing audit line kept).
   - `BashTool` danger grey zone: when `dangerVerdict` hits a Warning-level rule that is a known noise source (alias-based network rules), ask the judge; allow ⇒ downgrade to level 0 with an audit note, deny ⇒ keep level.
3. **Fail-closed**: judge timeout (default 5s) or unavailability ⇒ keep the deterministic decision (deny/card as before). Red lines (secrets, data-root wipe, git reset --hard, rm -rf /) never reach the judge: they are checked before the grey-zone branch.
4. **Fingerprint cache**: `(gate, intentHash, toolFp)` verdict cache, TTL 5 min, per-process.
5. **Config**: `supervision.ruleGuard.llmAssistEnabled` (default true), `supervision.ruleGuard.timeoutMs` (default 5000).

## Test strategy

Pure-function specs for every new decision core (ghost-scan fix, root downgrade, judge leg parsing, rewind boundary math, rule grey-zone branches). Wiring specs on real actors for the wake channels and the judge blocking path. Negative controls: judge stub pinned to always-loop / always-pass must flip the wiring spec outcomes red; rule-judge stub pinned allow/deny likewise. Injected clock for the 30-min expiry test.
