# Tasks

## Decision surface (P1)

- [x] Replace the `cacheWritePerMTok` billing of a renewal with the read-priced prefix plus the
      probe input and the minimal output cap, and derive the per-scheme cold-read penalty
      (`P_write − P_read` for explicit ephemeral, `P_in − P_read` otherwise).
- [x] Collapse the duplicated break-even implementations into the single `k_max` / `Δt_max` /
      `T_min` pruning point and assert the tier table from `design.md` §2.4 row by row.
- [x] Make every economic input explicit: `PriceSource` (reference never drives a real send),
      `RenewalSupport`, TTL, guard window; missing evidence means shadow, and say why
      (`sendIneligibleReasons`).
- [x] Add `Role.PersistentBot` and the idle-bot zero-warm gate.
- [x] Make the budget gate forward-looking (refuse when the next ping would exceed the budget)
      instead of comparing already-spent amounts.
- [x] Record the three-way warm / natural-cold / cold-compaction comparison on **net cost**, and
      pin the boundary where a cold-compaction saving actually beats warming.
- [x] Introduce `cacheGovernance` as a JSON `stand.json` section with fail-safe decoding
      (`KeepWarmMode` default `shadow`, `ColdPreCompactConfig.enabled` default `false`).

## Cold-state pre-compaction (P2)

- [x] Assess cold state from idle time vs the provider TTL, then run the existing L0 and one
      small-model summary; no second compaction stack.
- [x] Gate on price evidence (`main-model-price-unknown`, `small-model-input-price-unknown`,
      `small-model-output-price-unknown`), `small-model-not-cheaper-than-main`, net-savings ratio
      and an absolute floor — an unproven saving is never reported as a saving.
- [x] Keep the newest human instruction and intact `tool_use` / `tool_result` pairing; fall back
      to the L0 result on timeout, error, empty reply, out-of-window summary or broken pairing.
- [x] Wire it at the same point and with the same write-back semantics as L0 so the request and
      the persisted history come from one source; skip compaction turns, ask turns and protected
      executions.
- [x] Skip when the small-model slot falls back to the main model (`small-model-same-as-main`).

## Scheduler (P3)

- [x] One entry per session, registration = renewal, generation + in-flight re-check before a
      send, cap on count / budget / `k_max`, drop the plan on send failure without retrying.
- [x] Register from the kernel metering point only, in memory, with no network on the business
      path; `mode = off` does not even register.
- [x] Start the ticker only in `active` mode; shadow/off consume no fiber and no request.
- [x] Register a persistent bot only when it is explicitly listed in `botAllowlist`.

## Verification

- [x] `CacheWarmingSpec`, `CacheWarmingGovernanceSpec` (G1–G7), `ModelPricingSpec` (P1–P5),
      `ColdPreCompactSpec` (K1–K6), `KeepWarmRuntimeSpec` (M1–M5), `LlmKernelContractSpec`
      green on the merged tree, with virtual clocks and fake senders (zero real requests).
- [x] Preexisting compaction and cache-attribution specs stay green (regression surface).
- [ ] Turn `keepWarm.mode` to `active` on a real instance with real price rows and compare the
      shadow ledger against the bill (author decision; the batch ships switched off).
- [ ] Give the wake probability `p` a measured value per role instead of the 0.5 policy default.
- [ ] Provider-level business yield (a low-priority admission tier, or a queue probe) is deferred;
      today only the session-level preemption exists.
