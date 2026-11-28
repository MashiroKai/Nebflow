## ADDED Requirements

### Requirement: [CA-REQ-001] Message-level cache-attribution fingerprint

The engine SHALL fingerprint each outbound candidate request from the **whole wire message** in a
stable canonical serialization: role, string `content`, block-array `content`, `tool_calls`
(id, name, arguments), `tool` role messages together with their `tool_call_id` pairing
identity, `reasoning_content`, and any field the engine does not model explicitly. Key order
and JSON embedded in string fields SHALL be canonicalized so that a semantically identical
payload yields one fingerprint; array order and the string-vs-array distinction SHALL be
preserved. `cache_control` SHALL remain fingerprint-neutral at any depth. A change in any
covered field SHALL be attributable to the first differing message index; no message text and
no credential SHALL be retained or logged.

#### Scenario: [CA-SCN-001] String and tool content are visible to the fingerprint

- **WHEN** a persistent history sent on the OpenAI-compatible face changes a string `content`,
  a `tool_calls` argument string, a `tool_call_id` pairing identity, or a message role while
  its key material stays the same
- **THEN** the miss is attributed `history-changed` at the first changed message index instead
  of `unknown`.

#### Scenario: [CA-SCN-002] No change and pure append are never claimed as history changes

- **WHEN** the same history is re-sent, or a history is extended with an identical prefix
- **THEN** the attribution is `unknown` (provider-side, not claimed as eviction) and never
  `history-changed`.

#### Scenario: [CA-SCN-003] Canonicalization does not hide real content changes

- **WHEN** two histories differ only in JSON key order inside a tool-argument string
- **THEN** no history change is claimed; and **when** a value inside that same shape differs
- **THEN** `history-changed` is still reported.

### Requirement: [CA-REQ-002] Explicit-breakpoint criteria are scoped to faces and legs that emit markers

`persistent-breakpoint-missing`, `persistent-breakpoint-misplaced` and
`ephemeral-marker-misplaced` SHALL be evaluated only where `cache_control` markers carry
meaning (the anthropic protocol face) and only on legs that are supposed to pin a tail marker
(`CacheBreakpoints.Conversation`). They SHALL NOT be reported for an implicit prefix-cache
face or for `StablePrefix` / `None_` legs.

#### Scenario: [CA-SCN-004] Implicit cache face reports no marker defect

- **WHEN** a non-empty persistent history is sent on the OpenAI-compatible face, which never
  writes `cache_control`
- **THEN** no breakpoint category is reported and the miss is attributed on content evidence.

#### Scenario: [CA-SCN-005] Explicit-breakpoint face still reports real marker defects

- **WHEN** the same non-empty history without a marker is sent on the anthropic face with the
  `Conversation` policy
- **THEN** `persistent-breakpoint-missing` is still reported, and a marker that is not on the
  tail message is still reported as `persistent-breakpoint-misplaced`.

#### Scenario: [CA-SCN-006] Legs without a tail marker are not defects

- **WHEN** the anthropic face is sent with `StablePrefix` or `None_` breakpoint policy
- **THEN** an absent tail marker is not reported as missing.

### Requirement: [CA-REQ-003] Missing, unreported and observed cache readings are distinct

The engine SHALL distinguish three reading states and label them distinctly in records,
counters and the attribution log line: `Missing` (no usage object), `Unreported` (usage
present but no cache-read field) and `Observed` (a cache-read reading exists; zero is then a
real zero hit). Only `Observed` readings SHALL be classified as hit or miss; `Missing` and
`Unreported` SHALL NOT enter the token denominator and SHALL NOT be reported as zero hits.
`Snapshot` SHALL expose the missing and unreported counts separately from `missCounts`.

#### Scenario: [CA-SCN-007] Missing usage is not a zero hit

- **WHEN** a completed response carries no usage at all
- **THEN** the record is `usage-missing` with `usage=missing` in its log line, the business
  request count stays unchanged, and the missing counter increases by one.

#### Scenario: [CA-SCN-008] Unreported reading is not a zero hit

- **WHEN** a response carries usage but no cache-read reading
- **THEN** the record is `cache-read-unreported` with `usage=cache-read-unreported`, it counts
  in the unreported counter and not in the missing counter, and it is not classified as a miss
  category of the content/configuration families.

#### Scenario: [CA-SCN-009] An observed zero is attributed as a real miss

- **WHEN** a response reports a cache-read reading of zero
- **THEN** the record carries `usage=observed`, the miss is attributed normally, and neither
  the missing nor the unreported counter moves.

### Requirement: [CA-REQ-004] `prompt_cache_key` is an explicit provider capability, off by default

The OpenAI-compatible adapter SHALL send `prompt_cache_key` only when the provider explicitly
declares the capability; absence of the declaration SHALL leave the request body byte-identical
to the pre-change shape. When enabled and the request carries a session identity, the value
SHALL be that session identity; auxiliary faces without a session identity SHALL not carry the
key. The value SHALL contain no message text and no credential. Protocol compatibility alone
SHALL NOT enable it.

#### Scenario: [CA-SCN-010] Default-off is byte-identical

- **WHEN** a provider has no `promptCacheKey` declaration
- **THEN** both the streaming and the non-streaming request bodies carry no `prompt_cache_key`.

#### Scenario: [CA-SCN-011] Explicit opt-in attaches the session identity

- **WHEN** a provider declares `promptCacheKey: true` and the request carries a session identity
- **THEN** the outbound body carries `prompt_cache_key` equal to that session identity, and a
  request without a session identity carries none.

#### Scenario: [CA-SCN-012] Configuration stays backward compatible

- **WHEN** an existing provider configuration without the key is decoded
- **THEN** the capability reads as absent and therefore off; an explicit `true` reads as on.

### Requirement: [CA-REQ-005] Attribution logs stay free of message bodies and secrets

Every attribution log line SHALL contain only the category, the domain identity (session,
provider, model, request id), availability state, token counts, indices and a fixed detail
string. No message text, tool-argument text or credential SHALL appear in the line or in the
in-memory snapshot.

#### Scenario: [CA-SCN-013] Body and credential never reach the log

- **WHEN** an attribution line is emitted for a request whose history and tool arguments
  contain a marker string, and whose configuration carries an api key
- **THEN** the emitted line and the snapshot contain neither the marker string nor key-shaped
  text.
