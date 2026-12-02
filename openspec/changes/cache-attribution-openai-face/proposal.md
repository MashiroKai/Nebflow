# Cache attribution on the OpenAI-compatible face

Fix the attribution tool that turned two of this engine's real cache problems into two false
answers, so the keep-warm / cold-compaction work (#3293) can read the same numbers honestly.

## User problem (evidence, 2026-11-28 read-only audit)

`D:/stand-tmp/audit-cache-hit-rate/progress.md` (§3, §4) over 1,670 usage records and 469
`cache-attribution` log lines:

- `unknown` = 402 of 469 lines. `unknown` means "the client observed no change, so the miss is
  provider-side". On the OpenAI-compatible face the fingerprint flattened only `content[]`
  arrays, so string `content`, `tool_calls`, `tool`-role messages and their `tool_call_id`
  pairing were **invisible**: a genuinely rewritten history looked unchanged.
- `persistent-breakpoint-missing` = 30 of 469 lines, **all** on the OpenAI-compatible relay leg
  (`d7c3cb54-…`). That face is an implicit prefix cache and never writes `cache_control`; the
  Anthropic explicit-breakpoint criterion was being applied to it. A defect report that is
  always true is noise, and it hid the real signal on that session.
- Zero-hit is currently `cacheReadTokens.getOrElse(0)`: "no cache reading reported" and
  "reported zero" are the same number, so "we do not know" is printed as "we missed".

## Intended behavior

1. The fingerprint covers the whole wire message as sent, via a stable canonical
   serialization: role, string or block `content`, `tool_calls` (id / name / arguments),
   `tool` role with `tool_call_id` pairing, `reasoning_content`, and any unknown field.
2. Marker criteria apply only where markers exist: explicit-breakpoint faces (anthropic) and
   only on legs that are supposed to pin a tail marker (`CacheBreakpoints.Conversation`).
3. Reading availability is three-way: missing (no usage), unreported (usage without a
   cache-read reading), observed (a real reading; zero is then a real zero hit). Only
   *observed* readings decide hit/miss, and the log line names which case it is.
4. `prompt_cache_key` is supported as an explicit per-provider capability, **default off**.
   "Protocol is openai" is not evidence that an endpoint accepts the parameter.

## Scope

`src/main/scala/nebflow/llm/CacheAttribution.scala`, the two adapter assembly points, the
provider capability field and its registry wiring, and their specs.

## Non-goals

- The 90–95K `inputTokens` plateau / fall-back seen in the audit is **not** fixed here: it is
  recorded as a to-be-verified upstream anomaly (see `design.md` §5). This batch does not
  promise to fix an external system.
- Keep-warm sending and cold compaction belong to #3293. This batch only produces the truth
  they must be judged by, plus one written hand-off recommendation (§6).
- No live config change, no restart, no push, no merge: the capability ships switched off.
