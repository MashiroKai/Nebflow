# Tasks

## Phase 1 — stop the bleeding

- [x] Fix cross-turn ghost scan (current-round fingerprint requirement) with unit pins.
- [x] Add device/channel unreachable transient patterns with unit pins.
- [x] Root sessions exempt from Freeze and Terminate (downgrade to warning) with unit pins.
- [x] Feishu bridge user messages wake a frozen session (wiring spec).
- [x] ImmediateInput fromUser=true wakes a frozen session (wiring spec); system injections still queue (negative control).
- [x] Loop freeze auto-expires after 30 minutes (configurable, injected clock wiring spec).
- [x] Config keys `rootFreezeExempt` / `freezeTtlMs` hot-read with per-key fallback pins.

## Phase 2 — small-model judgement

- [x] `LoopJudgeLeg` with evidence packet, strict JSON verdict parsing, stub seam, timeout fail-open (unit pins).
- [x] Mount point blocks the session on SuspectLoop and consumes pass / rewind_and_inject verdicts.
- [x] Rewind boundary + side-effect rails with unit pins; audit lines for rewind and inject.
- [x] Timeout/unavailable fail-open wiring pin; 429-style transient judge errors do not record a verdict.
- [x] Negative controls: stub pinned always-loop and always-pass flip outcomes red.

## Phase 3 — rule-guard small-model assist

- [x] `RuleJudgeLeg` (reasoning-blind packet, allow/deny JSON, stub seam, cache, fail-closed timeout).
- [x] `AgentInstructionWriteGate` grey-zone branch wired to the judge (allow/deny pins).
- [x] `AskBashGuard` forbidden-chars grey-zone branch wired to the judge (allow/deny pins).
- [x] `BashTool` warning-level grey-zone branch wired to the judge (allow/deny pins).
- [x] Red lines never reach the judge (deterministic deny pins); timeout keeps deterministic decision.

## Verification gates

- [x] `sbt test` green on the merge tip (no waivers, no relaxed assertions).
- [x] `sbt scalafmtCheckAll` green.
- [x] `node scripts/run-checks.mjs` static + frontend profiles green.
