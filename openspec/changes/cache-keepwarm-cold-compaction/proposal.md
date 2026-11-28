# Cache keep-warm and cold-state pre-compaction

Give the engine an explicit, evidence-gated way to spend (or not spend) money on an upstream
prompt cache, and to shrink a cold history with a small model before it is re-sent.

## User problem

Read-only observation of this engine's own traffic (`D:/stand-tmp/audit-cache-hit-rate/progress.md`,
2026-11-28) established three facts the engine could not act on:

- A session with a large reusable prefix (90–95K input tokens) that goes idle past the provider's
  cache TTL is re-sent at full price on the next turn. Nothing in the engine ever renews that
  prefix, and nothing ever decided **whether** renewing would be cheaper than letting it go cold.
- The existing `CacheWarming` cost model billed the whole prefix at `cacheWritePerMTok`, which
  overstates an Anthropic renewal by 12.5× (`1.25/0.10`) and therefore cannot answer "is this
  worth it". Role policy was also incomplete (no idle-bot case).
- A cold history that is re-sent is re-sent *whole*: the existing L0 (zero-cost tool-result
  stripping) only fires on hot turns, and the existing L2 (main-model inline compaction) needs a
  hot turn to trigger. A session that woke up after hours pays for the whole cold prefix.

Sending a keep-alive request is a **voluntary new cost**. The danger is not doing too little, it
is doing something on a guess: a relay channel has no real price, a TTL may be unknown, a
provider may not renew a prefix on request at all.

## Intended behavior

1. **Default off.** `keepWarm.mode` defaults to `shadow` (compute and record the decision, send
   nothing) and `coldPreCompact.enabled` defaults to `false`. No timer, no probe request, no
   small-model call unless a human turns it on.
2. **Fail closed on missing evidence.** A keep-alive is only *sent* when the price source is
   `config` or `ledger` (never `reference` — list price is not what the relay charges), and the
   input / cache-read / output prices, the TTL and the renewal capability are all known.
3. **Profitability is computed, not assumed.** The renewal cost is
   `T·P_read + Δ_probe·P_in + O_probe·P_out`; the avoidable cost is per cache scheme
   (`P_write − P_read` for explicit ephemeral, `P_in − P_read` otherwise); the static pruning
   quantities `k_max`, `Δt_max` and `T_min` follow from those two numbers, and the budget gate is
   forward-looking (stop when the **next** ping is unaffordable).
4. **One plan per session, revoked by the next business event.** A registration replaces the
   previous entry (wake, route change, prefix change, or a real business turn all cancel it), a
   send re-checks generation and in-flight state, and any send failure drops the plan instead of
   retrying.
5. **Cold pre-compaction is lossless or nothing.** It reuses the existing compaction stack (L0
   then one small-model summary), refuses when either side's price is unknown or the small model
   is not cheaper, and falls back to the L0 result — never to a half-written history — on timeout,
   error, empty reply, out-of-window summary or broken `tool_use`/`tool_result` pairing. It runs
   only on a cold history, and the summary is written to the same history the request is built
   from, so the request and the persisted state cannot diverge.

## Scope

`src/main/scala/nebflow/llm/CacheWarming.scala`, `src/main/scala/nebflow/llm/ModelPricing.scala`,
`src/main/scala/nebflow/llm/CacheGovernanceConfig.scala`,
`src/main/scala/nebflow/llm/CacheGovernanceMetrics.scala`,
`src/main/scala/nebflow/llm/KeepWarmRuntime.scala`,
`src/main/scala/nebflow/core/compact/ColdPreCompact.scala`,
`src/main/scala/nebflow/agent/ColdPreCompaction.scala`,
`src/main/scala/nebflow/core/compact/FastMicroCompact.scala`,
`src/main/scala/nebflow/agent/AgentSessionExecution.scala`,
`src/main/scala/nebflow/llm/kernel/{LlmKernel,KernelCallSites}.scala`,
`src/main/scala/nebflow/gateway/{GatewayMain,ConfigRoutes,WsConfigHandlers}.scala`,
`src/main/scala/nebflow/shared/config.scala`, `src/main/scala/nebflow/agent/SharedResources.scala`,
and their specs.

## Non-goals

- **No adapter change.** No low-priority admission tier is added; a keep-alive goes through the
  normal gate and may contend with business traffic (`design.md` §4.3, remaining risk).
- **No production switch, no live config change, no restart.** The batch lands switched off;
  turning `active` on is an author decision that needs real price rows and a real TTL first.
- **No claim about the 90–95K plateau.** The observed prefix freeze is recorded as a suspected
  upstream regression, not as TTL behaviour, and it drives no decision here.
- **No change to L2** (hot-turn main-model compaction) and no second compaction stack.
