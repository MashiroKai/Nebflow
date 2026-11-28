# Tasks

- [x] Rewrite the fingerprint to cover the whole wire message with a stable canonical
      serialization (string content, `tool_calls`, `tool` role + pairing, roles, unknown
      fields; `cache_control` stays neutral) and bound it as before.
- [x] Scope the explicit-breakpoint criteria to the face and leg that emit markers
      (`markerFace` / `expectsTailMarker`), keeping the anthropic-face report intact.
- [x] Separate missing / unreported / observed readings in records, counters, snapshot and the
      attribution log line; only observed readings decide hit or miss.
- [x] Add the `promptCacheKey` provider capability (default off), wire it through the registry,
      and attach `prompt_cache_key = sessionId` on session-bound requests only.
- [x] Add `CacheAttributionOpenAiFaceSpec` (C-OBS-7…11 with negative controls) and
      `OpenAiPromptCacheKeySpec` (C-OBS-12…14) — in-memory fake backends only, zero production
      requests.
- [x] Keep the pre-existing `CacheAttributionSpec` scenarios green unchanged (regression).
- [ ] Hand the two written recommendations (compaction-round tool stability; read unknown
      readings as unknown) to the keep-warm / cold-compaction change #3293.
- [ ] Verify the 90–95K `inputTokens` plateau as an upstream anomaly (out of scope to fix here).
- [ ] Decide, on evidence, whether any relay provider (`IricalGemini`) may enable
      `promptCacheKey` (author decision; the switch ships off).
