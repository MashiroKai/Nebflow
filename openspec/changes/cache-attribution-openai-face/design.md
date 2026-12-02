# Design — cache attribution correctness on the OpenAI-compatible face

## 1. What the current code gets wrong (root causes, file:line at base `673765950`)

- `CacheAttribution.scala:197-204` — `blocksOf` flat-maps only `content` **arrays**. The
  OpenAI face emits string `content` (`OpenAiAdapter.scala:147,169`, `content: null` plus
  `tool_calls` at `:172-190`), so those messages contribute zero blocks: invisible.
- `OpenAiAdapter` never writes `cache_control`, yet `CacheAttribution.scala:385-412` reported
  `persistent-breakpoint-missing` whenever `historyBlocks > 0 && breakpointIdx < 0`. On the
  implicit-cache face `breakpointIdx` is always `-1` ⇒ the report is unconditional noise.
- `CacheBreakpoints.StablePrefix` / `None_` legs deliberately pin no tail marker
  (`adapter.scala:13-25`), yet the same criterion fired for them.
- `observeUsage` treated `cacheReadTokens.getOrElse(0)` as a reading, so "not reported" and
  "reported zero" were indistinguishable in counts and in the log line.

## 2. Fingerprint: message-level, canonically serialized

The unit of the fingerprint becomes the **wire message**, not a flattened block list, and the
serialization is canonical before folding (`canonical` / `foldCanonical` in
`CacheAttribution.scala`):

- object keys are sorted — key order is assembly jitter, not prefix content;
- `cache_control` is dropped at any depth (metadata movement ≠ semantic change — the
  pre-existing C-OBS contract, kept);
- array order is preserved (message and block order are semantic);
- strings that parse as JSON (OpenAI `tool_calls[].function.arguments` is exactly this) are
  re-canonicalized and tagged, so an equal-length argument rewrite is **visible** while a
  pure key-order permutation is **not** claimed as a change; unparsable strings stay verbatim.

Trade-off: canonicalization can only ever make the tool claim *less* change, never more
(sorting merges two byte-different but semantically identical payloads into one fingerprint).
For a diagnostic that already reports `unknown` rather than asserting eviction, claiming less
is the safe direction. A real content change still changes the fold (pinned by a negative
control in `CacheAttributionOpenAiFaceSpec`).

Bounded as before: at most 2048 segments kept, the true count is retained, no message text is
ever stored (only hashes, lengths, counts, indices).

## 3. Marker criteria: scoped by face and by leg

`WireFingerprint` now carries `markerFace` (does this protocol face give `cache_control` any
meaning — true only for the anthropic face) and `expectsTailMarker`
(`markerFace && CacheBreakpoints.Conversation`). `PersistentBreakpointMissing` /
`Misplaced` / `EphemeralMarkerMisplaced` are gated on those. The criterion is **scoped, not
deleted**: an anthropic-face leg still reports a missing or misplaced tail marker
(negative control in the spec), while an implicit-cache face reports `unknown` instead of a
permanently-true defect.

## 4. Reading availability is three-way

`UsagePresence` = `Missing` (no usage object) / `Unreported` (usage present, no cache-read
field) / `Observed`. Only `Observed` may be classified as a hit or a miss. `Snapshot` exposes
`usageMissing` and `cacheReadUnreported` separately from `missCounts`; the attribution log
line carries `usage=missing|cache-read-unreported|observed`. Missing/unreported readings never
enter the token denominator, so a provider that does not report the field can no longer
masquerade as a 0 % hit rate.

## 5. `prompt_cache_key`: support it, ship it off

Decision: **explicit per-provider capability, absent ⇒ off** (`ProviderConfig.promptCacheKey`,
`OpenAiAdapter.promptCacheKey`, wired in `ProviderRegistry.createAdapter`). When on, the body
carries `prompt_cache_key = sessionId` on session-bound requests.

Why not infer it from the protocol: strict OpenAI-compatible gateways reject unknown fields
with 400 — the same lesson as `reasoning_effort` (protocol compatibility is not parameter
compatibility). Why not turn it on for `IricalGemini` now: it is a **relay**; whether it
forwards, honours or rejects `prompt_cache_key` is unmeasured. Evidence needed before enabling
(author's decision, no live config change in this batch):

1. one probe request on the relay with the field set, expecting 200 and no error body;
2. two consecutive same-session requests showing non-worse `cached_tokens`;
3. ideally a routing-variance comparison (same session, several replicas) — optional.

Until then the switch stays off: zero bytes change on the wire.

## 6. Hand-off to #3293 (keep-warm + cold compaction) — recommendations, not changes

This batch deliberately touches no shared state: no `AgentSessionExecution`, no compaction
entry point, no scheduler. Two written recommendations for #3293:

1. **Compaction-round tool stability.** The audit shows `config-changed` with
   `tools schema/order fingerprint changed` (8 events). A cold-compaction round must keep the
   tool list byte-identical (same set, same order, same schemas, same `deferLoading` flags): any
   reorder or re-render invalidates the cached prefix on the very leg that is trying to reuse
   it. If compaction needs fewer tools, it must pass a *stable* subset, not a re-ordered one.
   The engine rule that **no tool executes during a compaction round** stays untouched — a
   stable tool list is a wire-shape requirement, not an execution permission.
2. **Trust the attributed numbers, not the aggregate.** Any warm/cold economic gate should read
   `CacheAttribution.snapshot` (now three-way availability and a truthful
   `unknown`), and treat `usage-missing` / `cache-read-unreported` as *unknown* rather than as
   zero — otherwise a keep-warm decision can be made from absent readings.

## 7. Untested / open: the 90–95K token plateau (to be verified, **not** fixed here)

The audit (§4.1, §4.2) shows two long sessions whose `inputTokens` sit in a narrow band
(`90,102..90,173` for 270 consecutive turns; `94,910..94,963` on repeated `seq=2` requests)
with `cache_read = 0`, then a fall-back after compaction (`14,699 → 31,669`) that still reads
zero. Those numbers are consistent with an upstream cap/truncation or a relay-side request
rewrite, but nothing in this batch proves it. Recorded as a **to-be-verified upstream
anomaly**; the fix belongs to the vendor or the relay, and this batch does not promise it.
What this batch does guarantee: after the fix, such a session will be attributed as
`unknown` or `history-changed` on *evidence* instead of by an always-true rule.

## 8. Compatibility and risk

- No wire-byte change by default: `promptCacheKey` absent ⇒ body untouched (pinned).
- Fingerprint semantics changed (message index instead of block index, whole-message
  coverage) — that is the fix; `firstDiffIdx` is documented as a message index. Existing
  `CacheAttributionSpec` scenarios still hold unchanged (verified), including the
  `cache_control`-movement neutrality scenario.
- New `MissCategory` `cache-read-unreported` appears in counters/logs. Anyone aggregating by
  category must treat it as *unknown*, not as a miss — stated in the log line itself.
- Process-local state only (bounded rings, per-process salt); a restart resets it, as before.
