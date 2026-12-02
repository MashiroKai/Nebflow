## ADDED Requirements

### Requirement: [LCG-REQ-001] A keep-alive request is default-off and evidence-gated

The engine SHALL treat an upstream prompt-cache renewal as a voluntary cost that is never paid
by default: with `keepWarm.mode = shadow` (the default) or `off`, the scheduler SHALL compute and
record the decision but send zero requests, and SHALL start no timer. A renewal request SHALL be
sent only when the mode is `active` **and** every piece of evidence is present: the price source
is `config` or `ledger` (a `reference` list price SHALL never drive a real send), the input,
cache-read and output prices are known, the TTL is known and positive, the cache scheme is not
absent, and the provider is known to renew a prefix on request. When any item is missing the
decision SHALL remain `shadow` and SHALL name the blockers.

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

The engine SHALL consider a small-model pre-compaction only when `coldPreCompact.enabled` is
explicitly true, the history is cold (idle beyond the provider TTL or the documented default),
and the history is still above the threshold after the zero-cost L0 pass. It SHALL NOT call the
small model when either side's price is unknown, when the small model is not cheaper than the
main model, when the net saving fails the ratio or absolute floor, or when the configured small
model resolves to the main model. Any failure — timeout, error, empty reply, out-of-window
summary, broken `tool_use`/`tool_result` pairing — SHALL fall back to the L0 result, never to a
half-written history; the newest human instruction and pairing SHALL be preserved, and the
summary SHALL be written to the same history the request is built from.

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

The engine SHALL apply a role-and-state gate before any economic reasoning: terminal,
blocked/frozen, an active tool round-trip, a fresh short leaf and an idle main/kernel session
SHALL never be warmed; an idle persistent bot SHALL never be warmed and SHALL only be registered
at all when it is explicitly listed in `botAllowlist`. When the static quantities imply that a
renewal can never pay for itself (`k_max = 0`, which includes high-discount read tiers) the
engine SHALL take the cold path rather than warm because the discount looks large.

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
