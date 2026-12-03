# LoopGuard v2 + rule-guard small-model assist · capability deltas

## ADDED Requirements

### Requirement: [LGV-REQ-001] Cross-turn ghost scan containment

The loop detector SHALL only upgrade a cross-turn or recurrence counter into a处置 verdict when the fingerprint appears among the current round's failed events. Historical counters alone SHALL NOT escalate.

#### Scenario: [LGV-SCN-001] Warned fingerprint plus unrelated successful round does not freeze

- **WHEN** a fingerprint has failed in 3 distinct turns and consumed its warn grace
- **AND** the next round contains only unrelated successful calls (no failure of that fingerprint)
- **THEN** the verdict is not Freeze or Terminate (Pass or unrelated-warning only)

#### Scenario: [LGV-SCN-002] Current-round repeat failure still escalates

- **WHEN** the same fingerprint fails in a turn that also contains it as a current-round failure, with the warn grace already consumed
- **THEN** the verdict escalates as before (positive control unchanged)

### Requirement: [LGV-REQ-002] Root sessions are never frozen by the guard

With `supervision.loopGuard.rootFreezeExempt=true` (default), Freeze and Terminate verdicts on depth-0 sessions SHALL downgrade to warnings; depth>0 sessions keep the existing ladder. Bookkeeping counters SHALL be unchanged by the downgrade.

#### Scenario: [LGV-SCN-003] Root freeze downgraded to warning

- **WHEN** a depth-0 session earns a Freeze verdict and rootFreezeExempt is on
- **THEN** the verdict becomes a warning carrying the root-downgrade notice and no freeze is triggered

#### Scenario: [LGV-SCN-004] Sub-session ladder unchanged

- **WHEN** a depth>0 session earns a Freeze verdict
- **THEN** the verdict stays Freeze (negative control for the exemption)

#### Scenario: [LGV-SCN-005] Exemption switch off restores the old ladder

- **WHEN** `rootFreezeExempt=false`
- **THEN** a root Freeze verdict stays Freeze

### Requirement: [LGV-REQ-003] External-condition errors are transient-class

Device/channel-unreachable forms SHALL join the transient failure patterns, so retrying them receives threshold amplification instead of deterministic-loop treatment.

#### Scenario: [LGV-SCN-006] Channel-unreachable text is transient

- **WHEN** an error text contains `could not be reached on any channel` (or device-offline / peer-not-connected forms)
- **THEN** `isTransientError` classifies it as transient

#### Scenario: [LGV-SCN-007] Deterministic failures stay non-transient

- **WHEN** an error text is `File does not exist: /x`
- **THEN** `isTransientError` does not classify it as transient (no new false-negative hole)

### Requirement: [LGV-REQ-004] Bridge user messages wake a frozen session

A frozen session receiving `ExternalEvent(source="bridge", eventType="user-message")` SHALL unfreeze first and process the message: emit the freeze-wake transition, reset the cross-turn observation window, and dispatch the message into the resumed turn. Other external events keep queue-only semantics.

#### Scenario: [LGV-SCN-008] Feishu message wakes the frozen session

- **WHEN** a session frozen by the loop guard receives a bridge user message
- **THEN** the session resumes and the message text is present in the next LLM request

#### Scenario: [LGV-SCN-009] Non-user external events still queue

- **WHEN** a frozen session receives an ExternalEvent with a different eventType (e.g. a sub-agent result)
- **THEN** it is queued (`freeze-queue-event`) and the session stays frozen (negative control)

### Requirement: [LGV-REQ-005] Human immediate input wakes a frozen session

A frozen session receiving `ImmediateInput` with `fromUser=true` SHALL wake with the same semantics as a user input wake. `fromUser=false` injections SHALL keep queue semantics.

#### Scenario: [LGV-SCN-010] ImmediateInput user message wakes the session

- **WHEN** a frozen session receives `ImmediateInput(fromUser=true)`
- **THEN** the session resumes and the text reaches the next LLM request

#### Scenario: [LGV-SCN-011] System immediate input still queues

- **WHEN** a frozen session receives `ImmediateInput(fromUser=false)`
- **THEN** it is queued (`freeze-queue-immediate`) and the session stays frozen (negative control)

### Requirement: [LGV-REQ-006] Loop freezes auto-expire

The loop freeze resume offset SHALL be configurable via `supervision.loopGuard.freezeTtlMs` with a 30-minute default and a non-positive-value fallback to the default, replacing the 365-day constant.

#### Scenario: [LGV-SCN-012] Default TTL is 30 minutes

- **WHEN** no `freezeTtlMs` key is configured
- **THEN** the effective loop freeze resume offset is 1_800_000 ms

#### Scenario: [LGV-SCN-013] Configured TTL is honoured and invalid values fall back

- **WHEN** `freezeTtlMs` is 60000 or 0
- **THEN** the offset is 60000 in the first case and the 30-minute default in the second

#### Scenario: [LGV-SCN-014] Expired loop freeze auto-resumes

- **WHEN** a loop-frozen session's resumeAt elapses (injected clock)
- **THEN** CheckFreezeGate resumes the session without human interaction

## ADDED Requirements

### Requirement: [LGV-REQ-007] Guard hits ask a small-model judge instead of touching the session

When the detector raises a suspect-loop (former Freeze path) and the judge is enabled, the session SHALL block awaiting a small-model verdict instead of being frozen. Verdicts: pass (release, zero history change), rewind_and_inject (truncate looping rounds from a safe boundary and inject a continue message), escalate_human (the only remaining freeze path).

#### Scenario: [LGV-SCN-015] Judge pass releases with zero transcript change

- **WHEN** the judge stub returns pass
- **THEN** the session resumes, the transcript length is unchanged, and no rewind/inject happened

#### Scenario: [LGV-SCN-016] Judge rewind truncates to the boundary and injects

- **WHEN** the judge stub returns rewind_and_inject with a valid boundary
- **THEN** messages after the boundary are removed, the continue message is appended as a user message, and an audit line is written

#### Scenario: [LGV-SCN-017] Judge escalate freezes with the loop reason

- **WHEN** the judge stub returns escalate_human
- **THEN** the session enters the loop-frozen state (registry Frozen, loopDetected frame)

### Requirement: [LGV-REQ-008] Judge unavailability releases the session

On judge timeout or failure the session SHALL be released with a strong warning, never frozen. Transient provider errors (e.g. 429) SHALL NOT record a verdict.

#### Scenario: [LGV-SCN-018] Timeout releases without freeze

- **WHEN** the judge stub never answers within the timeout
- **THEN** the session resumes with a warning reminder and the transcript is unchanged

#### Scenario: [LGV-SCN-019] Negative control — stub flips change the outcome

- **WHEN** the stub is pinned always-loop vs always-pass on the same evidence
- **THEN** the wiring outcomes differ exactly in the rewind/inject observable (both directions red if inverted)

### Requirement: [LGV-REQ-009] Rewind safety rails

`rewindToMessageIdx` SHALL be ≥ the current turn's start message boundary, at most 20 messages of rewind, never cross a user message, and SHALL refuse when the discarded range contains an already-succeeded irreversible side effect.

#### Scenario: [LGV-SCN-020] Rewind across a user message is refused

- **WHEN** the requested boundary is before the current turn's first user message
- **THEN** the rewind is refused and the session resumes with a pass-style warning instead

#### Scenario: [LGV-SCN-021] Rewind across a succeeded side effect is refused

- **WHEN** the discarded range contains a successful SendMessage/Mail result
- **THEN** the rewind is refused and the session resumes with a pass-style warning

## ADDED Requirements

### Requirement: [LGV-REQ-010] Rule guards ask the judge only in their grey zone

The three covered gates (AgentInstructionWriteGate, AskBashGuard, BashTool warning grey zone) SHALL consult `RuleJudgeLeg` only at their designated ambiguous branch, with a reasoning-blind packet. Red-line decisions SHALL stay deterministic and never consult the judge. Judge unavailability SHALL keep the deterministic decision (fail-closed).

#### Scenario: [LGV-SCN-022] Write gate ambiguous Bash ask released by judge allow

- **WHEN** the gate's heuristic target extraction is ambiguous and the judge returns allow
- **THEN** no permission card is raised and the command proceeds

#### Scenario: [LGV-SCN-023] Write gate ambiguous ask kept on judge deny

- **WHEN** the judge returns deny for the same shape
- **THEN** the permission card is raised as before (negative control)

#### Scenario: [LGV-SCN-024] AskBashGuard quoted-special-char read-only command released by judge allow

- **WHEN** a read-only grep-style command is rejected only by the raw forbidden-character scan and the judge returns allow
- **THEN** the command executes through the existing argv validator

#### Scenario: [LGV-SCN-025] AskBashGuard denial kept on judge deny or timeout

- **WHEN** the judge returns deny or times out for the same shape
- **THEN** the command is refused with the existing audit record (fail-closed)

#### Scenario: [LGV-SCN-026] BashTool warning grey zone downgraded only on judge allow

- **WHEN** a warning-level danger rule hits and the judge returns allow
- **THEN** the effective level is downgraded with an audit note; on deny/timeout the level stays

#### Scenario: [LGV-SCN-027] Red lines never consult the judge

- **WHEN** a command hits a critical red-line rule (data-root wipe, secrets write)
- **THEN** the deterministic deny applies with no judge call
