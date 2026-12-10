## ADDED Requirements

### Requirement: [LCG-REQ-001] A keep-alive request is default-off and evidence-gated

With `keepWarm.mode = shadow` (default) or `off`, the scheduler SHALL record the decision but send zero requests and start no timer. A renewal SHALL send only when mode is `active` **and** all evidence holds: price source is `config` or `ledger` (never `reference`), input/cache-read/output prices known, TTL known and positive, cache scheme present, and provider renews on request. Missing items SHALL keep `shadow` and name blockers.

#### Scenario: [LCG-SCN-001] Default mode never sends

- **WHEN** the keep-warm mode is the default `shadow` and a session is registered with a due ping
- **THEN** the scheduler emits a `shadow` decision, sends no request, and keeps the entry for
  continued observation; the same holds for `active = false` in the decision surface even when
  every economic input is known.

#### Scenario: [LCG-SCN-002] Missing or untrusted evidence blocks the send

- **WHEN** the price source is `reference`, or a price row is absent, or the TTL is unknown, or
  the renewal capability is `Unknown`
- **THEN** the decision stays `shadow` with the specific blocker named (for example
  `send-blocked:price-reference-not-trusted`, `unknown-price-or-ttl`, `renewal-unknown`) and no
  request is sent.

### Requirement: [LCG-REQ-002] Renewal cost, avoidable cost and budget are computed on one scale

The engine SHALL compute the cost of one renewal as the prefix at the cache-read price plus the
probe input at the input price plus the minimal output at the output price, and the avoidable
cost as the prefix at the per-scheme cold penalty (`P_write − P_read` for explicit ephemeral,
`P_in − P_read` otherwise). It SHALL refuse to spend when the budget cannot cover the **next**
renewal (forward-looking), and SHALL never report a saving that is not derivable from known
prices.

#### Scenario: [LCG-SCN-003] Renewal is billed as a cache read, not as a cache write

- **WHEN** a 200K-token prefix is renewed on a row priced at `$3 / $3.75 / $0.30 / $15` per
  million tokens
- **THEN** the computed cost equals `0.2M × $0.30/M + 15t × $3/M + 64t × $15/M`, strictly below
  the old cache-write billing; and with no prices the cost is reported as unknown, never as zero.

#### Scenario: [LCG-SCN-004] A budget stops the plan before it is exceeded

- **WHEN** the session budget is smaller than two renewals
- **THEN** exactly one ping is sent, the plan is dropped, and the spent amount never exceeds the
  budget.

### Requirement: [LCG-REQ-003] One plan per session, revoked by the next business event, never retried on failure

The scheduler SHALL hold at most one plan per session. A new business registration SHALL replace
the previous plan; a send SHALL re-check the plan's generation and in-flight state so that
concurrent ticks and concurrent business traffic can never double-send; an explicit cancel
(terminal, frozen, owner gone) SHALL remove the plan; and a send that fails, errors or is
rejected SHALL drop the plan instead of retrying.

#### Scenario: [LCG-SCN-005] Concurrent ticks and re-registrations never double-send

- **WHEN** two ticks run concurrently for one due session, or a business request registers while
  a ping is due
- **THEN** at most one request is in flight for that session, and the refreshed registration
  starts a new generation with a fresh counter.

#### Scenario: [LCG-SCN-006] Cancellation and caps remove the plan

- **WHEN** the session is cancelled, reaches `maxWarmsPerSession`, reaches `k_max`, or the wait
  exceeds `Δt_max`
- **THEN** the plan is removed and no further request is sent for it.

#### Scenario: [LCG-SCN-007] A failed send is not retried

- **WHEN** the probe request returns an error or raises
- **THEN** the plan is dropped with the reason recorded and no retry is scheduled.

### Requirement: [LCG-REQ-004] Cold-state pre-compaction is controlled-off, price-gated and lossless

The engine SHALL run small-model pre-compaction only when `coldPreCompact.enabled` is true, history is cold, and history exceeds the threshold after L0. It SHALL NOT call the small model if either price is unknown, it is not cheaper than the main model, savings fail the ratio/absolute floor, or it resolves to the main model. Any failure (timeout, error, empty/oversized summary, broken `tool_use`/`tool_result`) SHALL fall back to L0; newest human instruction and pairing SHALL stay intact.

#### Scenario: [LCG-SCN-008] Disabled by default: no assessment cost, no small-model call

- **WHEN** `coldPreCompact.enabled` is false
- **THEN** the assessment reports `disabled`, the small model is called zero times, and the
  history is returned untouched.

#### Scenario: [LCG-SCN-009] Unproven savings keep compaction switched off

- **WHEN** the main or small price is unknown, or the small model is not cheaper than the main
  model, or the computed net saving is below the ratio threshold or the absolute floor
- **THEN** no small-model call is made and the skip reason is recorded.

#### Scenario: [LCG-SCN-010] Failures and fidelity checks fall back losslessly

- **WHEN** the small model times out, raises, returns nothing, returns a summary outside the
  length window, or the merged history would break `tool_use`/`tool_result` pairing
- **THEN** the outcome is the L0 result (or the untouched input), byte-identical to the L0
  baseline, with the fallback reason recorded.

#### Scenario: [LCG-SCN-011] A profitable compaction keeps the newest instruction and intact pairing

- **WHEN** the history is cold, above threshold, profitable by both gates and the summary is
  in-window
- **THEN** the compacted history starts with the summary marker, still contains the newest human
  instruction, keeps `tool_use`/`tool_result` pairing intact, and reports the token saving.

### Requirement: [LCG-REQ-005] Role gating and static pruning quantities decide eligibility

The engine SHALL gate on role and state before economic checks: terminal, blocked/frozen, active tool round-trips, fresh short leaves, and idle main/kernel sessions SHALL never be warmed; idle persistent bots SHALL never be warmed and register only when in `botAllowlist`. When static quantities imply `k_max = 0` (including high-discount read tiers), the engine SHALL take the cold path rather than warm.

#### Scenario: [LCG-SCN-012] Idle bots and zero-margin tiers are never warmed

- **WHEN** an idle persistent bot is evaluated, or a session is evaluated on a tier whose
  `k_max` is zero
- **THEN** the decision is `no-warm` (`idle-bot-default-zero`, or `negative-expected-value` /
  `k-max-zero`) and, for a bot, nothing is even registered unless it is allowlisted.

#### Scenario: [LCG-SCN-013] The pruning quantities are the break-even boundary they claim to be

- **WHEN** `T_min`, `k_max` and `Δt_max` are computed for a tier
- **THEN** `T_min` is the context size at which one renewal exactly breaks even, one token below
  it is refused while `T_min` itself may be warmed, `k_max` renewals are allowed and the next is
  refused, and a wait beyond `Δt_max` gives up instead of pinging.
