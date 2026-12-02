# Portal wire contract v1.4 (body enc + relay output compression additive re-freeze)

Version: v1.4, frozen 2026-12-02. Supersedes v1.3 (frozen 2026-10-27), which remains the
historical freeze record; this file is the single operative source of truth for the surface
below. v1.4 is an ADDITIVE re-freeze of v1.3: one optional field on an existing frame
(`body_frame.enc`, section 2.5), one extension of the capability negotiation (section 2.15),
and one new application-level section (2.16, the `relay_response` output compression face).
No existing frame changes shape, no existing field changes meaning, and the 50 frozen v1.3
vectors are preserved byte-for-byte at the head of the new companion vector file
`portal-wire-vectors-v1.4.json` (section 6).

Additions (v1.3 -> v1.4): the HTTP response body face previously streamed raw bytes only, so
large text/JSON bodies paid full wire cost on the billed relay leg. v1.4 gives `body_frame`
the same optional whole-message `enc` the `ws_data_frame` family already carries (section
2.5), gated on BOTH the tunnel negotiation (section 2.15 - the relay ingress is the reader
that must understand it) AND an end-consumer declaration carried on the `http_request`
headers; it additionally defines the `relay_response` output compression face (section 2.16),
where the requester declares the capability inside `relay_request.params` and the compressed
payload rides the `output` string under a self-describing marker - the exec HTTP aggregation
rebuilds `{output, error}` on the server, so a new FRAME field would be silently dropped
there, while the string payload passes verbatim (zero relay change). All three faces are
sender-gated with default-off semantics: an absent declaration or a non-negotiated tunnel
keeps the exact v1.3 bytes.

Errata history (v1.1 -> v1.2, kept for the record): the section 4 heartbeat bullet's
detection-line formula was written
"2 x interval + phase + close propagation", an arithmetic no margin-compliant
implementation realizes (proven during the liveness-retune batch: next-deadline evaluation
adds a third interval and measured over the 10 s line; at-threshold evaluation with
threshold 2 breaks the 2x margin). The landed shape evaluates eviction AT the tick the
miss counter reaches the threshold of 3, giving a silence window of (2 x interval, 3 x
interval] before eviction.

Compatibility with v1.4 additions: a reader that predates v1.4 accepts a `body_frame`
carrying `enc` and silently drops the field (unknown extra keys, section 1) - which is
exactly why senders gate `enc: gzip` on the negotiation (section 2.15): such a reader would
then misread gzip bytes as raw body bytes. Absent `enc` is precisely a v1.3 frame. The
section 2.16 marker face is invisible to every reader that did not declare the capability:
the requester that declares is the only decoder, and a responder never emits the marker
without the declaration.

Compatibility with v1: zero breakage. Every v1.1 addition is an optional field or a
clarification on an existing frame - a frame that omits the new fields is exactly a v1 frame
and stays valid in both directions. A v1 reader accepts v1.1 frames and silently drops the
new fields (unknown extra keys, section 1); a v1.1 reader accepts every v1 frame unchanged.
Senders gate the new fields on the peer's announced readiness (rollout notes in sections 2.4
and 2.6): freeze first, then send.

Compatibility with v1.3 additions: a reader that predates v1.3 does not know the
`ws_data_frame` type and rejects it with `unknown_type` (unknown types are not extra keys) -
an explicit, visible failure, never a silent truncation. Senders emit `ws_data_frame` only
on a tunnel whose upgrade negotiated section 2.15; a non-negotiated tunnel keeps the exact
v1 whole-frame face.

Scope: the wire surface sketched by the portal-first plan
(`~/.nebflow/docs/Nebflow/20261010_portal-first-v3.md`, section 2.7): 14 frames plus the
server endpoint faces of section 7. Where the section 2.7 skeleton and this contract
disagree, this contract wins.

Canonical copies (byte-identical pair, `shasum -a 256` equal at all times):

- Nebflow main repo: `src/test/resources/neblink/portal-wire-contract-v1.4.md`
- link-server repo (portal relay): `.nebflow/Spec/portal-wire-contract-v1.4.md`

Companion vector file (byte-identical pair, same discipline):

- Nebflow main repo: `src/test/resources/neblink/portal-wire-vectors-v1.4.json`
- link-server repo (portal relay): `.nebflow/Spec/portal-wire-vectors-v1.4.json`

Re-freeze discipline: any change to either file bumps the contract version (v1.2, ...), lands
in both repos within one change, and re-verifies byte-identity of both pairs. The main-repo
copy lives under `src/test/resources/neblink/` because the main-repo `.nebflow/` tree is
gitignored and cannot carry a committed truth source; this path choice is the operative one
for judgment criterion 1.

## 1. General envelope

Every frame is a single UTF-8 JSON object per relay WebSocket message and carries two envelope
keys:

- `type` (string, required): frame discriminator. The value is the frame name exactly as listed
  in `## Frame inventory`.
- `proto` (int, required): wire protocol version. v1.1 frames carry `1`. A receiver must reject
  any frame whose `proto` exceeds its supported version (rejection code `proto_unsupported`);
  this rejection has no frame-family exception.

Directions: downlink = server to host; uplink = host to server; bidirectional = both;
host-to-host = between two hosts, relayed through the server.

Encoding baseline:

- Every `data` field is base64, RFC 4648 section 4 standard alphabet, padded.
- UUID fields are lowercase hyphenated 8-4-4-4-12 hex with RFC 4122 version/variant nibbles.
- Unknown `action` on `relay_request` keeps the existing semantics: the host answers with a
  `relay_response` whose `error` equals `"Unknown tool: " + action`.
- An unknown `type` is a contract-drift signal: drop the frame with a diagnostic
  (`unknown_type`). Diagnostics reuse the receiving side's existing redaction face; raw frame
  heads are never logged beyond it.
- A frame that fails validation is dropped with a diagnostic and never partially processed.
- Unknown extra keys are ignored (forward compatibility): a receiver that does not know a key
  decodes the frame without it, and the canonical re-encode emits schema fields only.

Rejection codes (conformance vocabulary): `unknown_type`, `unparseable_json`,
`proto_unsupported`, `missing_required_field`, `type_mismatch`, `invalid_enum`,
`invalid_format`, `invalid_base64`, `field_conflict`.

Freeze decisions on skeleton gaps (registered here so conformance has exactly one answer):

- D1 `projectRoot`: the skeleton preamble cites the existing relay_request `{requestId, action,
  params, projectRoot}` while its field list omits `projectRoot`. Frozen reading:
  `projectRoot` is an optional `relay_request` field, registering current wire behavior.
- D2 uniform envelope: the skeleton rows for the new frames are abbreviated (they omit `type`,
  which dispatch requires), so the envelope keys `type` + `proto` apply to all 13 frames alike.
- D3 `MigrationChunk.sha256` covers the plaintext chunk bytes; the receiving host verifies it
  after AES-GCM decryption.
- D4 the migration orchestration endpoint remains a placeholder (section 3.3).
- D5 the three transport constraint values were placeholders in v1 and are backfilled in v1.1
  from the T-1/T-2 transport measurements (section 4).

Freeze decisions added in v1.1 (each pins one staging-verified behavior so both repos conform
to a single reading):

- D6 uplink terminator (section 2.4): every `http_response` cycle ends with exactly one
  `more=false` `body_frame`, empty body included. Frozen from the phase 3b staging finding F1
  (an empty-body response with zero `body_frame`s hung the browser stream forever because the
  ingress closes only on `more=false`); the host bridge pins exactly one zero-byte terminator
  for a 204.
- D7 downlink bodyless face (section 2.3): a request without a body sends zero `body_frame`s
  and carries no terminator obligation (the defect-5 reading; the host backstops a stalled
  cycle with an implementation-side first-body-frame timeout). The two directions are
  deliberately different since the F1 fix; the v1 sentence they shared is split accordingly.
- D8 Set-Cookie carrier (section 2.4): `setCookie` rides an array of strings, one element per
  occurrence. The v1 `headers` object cannot host repeated `Set-Cookie` headers (unique JSON
  keys; the two repos also disagree on duplicate-key JSON), so the array is the only lossless
  carrier.
- D9 ws_open headers (section 2.6): the WS open face mirrors the HTTP header object so the
  browser session cookie can cross the bridge verbatim.
- D10 transport backfill (section 4): the values are the measured/contractized faces of
  constants both implementations already run, not new policy.

## 2. Frames

### 2.1 relay_request (downlink)

The existing authenticated relay envelope, carried over unchanged plus the `proto` key.

- `type`: literal `"relay_request"`
- `proto`: int, `1`
- `requestId`: uuid
- `action`: string
- `params`: object, action-specific payload
- `projectRoot`: string, optional (D1)

Behavior: the host performs the action and answers with `relay_response` carrying the same
`requestId`. Unknown action => `relay_response.error = "Unknown tool: " + action`. Legacy
parse-side fallbacks for absent fields (empty requestId/action/params, working-directory
projectRoot) are pre-v1 leniency, not contract behavior.

### 2.2 relay_response (uplink)

- `type`: literal `"relay_response"`
- `proto`: int, `1`
- `requestId`: uuid, echoes the relay_request
- `output`: string, JSON text of the action result; empty string when there is no result
- `error`: string, empty on success, failure message otherwise

Compatibility note: the pre-v1 legacy wire emits relay_request/relay_response without `proto`.
Rollout ordering belongs to the deployment batch; it does not license any deviation from this
contract.

### 2.3 http_request (downlink)

Asks the host to perform an HTTP request on its local face on behalf of the portal.

- `type`: literal `"http_request"`
- `proto`: int, `1`
- `requestId`: uuid
- `method`: string, uppercase HTTP method
- `path`: string, request path including the query string
- `headers`: object, lowercased header name -> string value; the cookie header value is carried
  verbatim

The request body, when the request carries one, follows as 1..n `body_frame` frames with the
same `requestId`, the last carrying `more=false`. A request without a body sends ZERO
`body_frame` frames: the downlink direction carries no terminator obligation, and the absence
of a body is expressed by the head frame alone (D7). The host-side first-body-frame timeout
that backstops a stalled downlink cycle is an implementation constant, not a contract value.

### 2.4 http_response (uplink)

- `type`: literal `"http_response"`
- `proto`: int, `1`
- `requestId`: uuid, echoes the http_request
- `status`: int, HTTP status code
- `headers`: object, lowercased header name -> string value; `set-cookie` MUST NOT appear here
  (see below)
- `setCookie`: array of string, optional; each element is one complete `Set-Cookie` header
  value exactly as the host emitted it, in first-seen order (D8). Absent is encoded by
  omission.

Range and partial-content semantics are carried as-is by status + headers (206 with
content-range).

Uplink terminator obligation (D6): the response body follows as 1..n `body_frame` frames with
the same `requestId`, and EVERY `http_response` cycle ends with exactly one terminating
`body_frame` whose `more` is false - including a response whose body is empty, whose
terminator is a single zero-payload frame (`seq` 0, `data` ""). The terminator frame is the
receiver's ONLY signal to close the browser-facing body stream; closing on any other event
(for example when the response head arrives) is a contract violation, not an optimization: it
double-terminates cycles that carry a body.

Set-Cookie relay obligations (D8):

- The host bridge relays `Set-Cookie` as one `setCookie` array element per occurrence;
  comma-joining `Set-Cookie` values into the `headers` object is prohibited.
- `set-cookie` MUST NOT appear in `headers` on a v1.1 sender's frames. A frame that carries
  `set-cookie` inside `headers` together with a `setCookie` array is rejected with
  `field_conflict`.
- The server ingress forwards each `setCookie` element as its own `Set-Cookie` response header,
  order preserved, no merging.
- Legacy tolerance: a v1-era frame carrying a single `set-cookie` entry inside `headers`
  remains acceptable to receivers (single-value semantics are loss-free); senders must not
  produce it.

No mid-cycle cancel: the wire defines no cancel frame for an in-flight HTTP cycle. When the
browser side disconnects, the cycle runs to completion on the host and its frames are dropped
at the ingress; a cancel frame would be a future versioned addition, not a v1.x field edit.

Rollout: a receiver that predates v1.1 accepts an `http_response` carrying `setCookie` but
silently drops the field (unknown extra keys, section 1), so relayed session cookies vanish.
Set-Cookie relay goes live only after both ends run v1.1 codecs (freeze first, then send).

### 2.5 body_frame (bidirectional)

Streams one HTTP body (request or response direction) for a requestId.

- `type`: literal `"body_frame"`
- `proto`: int, `1`
- `requestId`: uuid, links to the http_request / http_response cycle
- `seq`: int, 0-based, increments by 1 per direction per requestId
- `more`: bool, true means at least one further body_frame follows, false marks the last frame
- `enc`: enum `none` | `gzip`, optional (v1.4) - the encoding of the CYCLE's body byte stream
  (see below); absent is encoded by omission and means `none`, so an `enc`-absent frame is
  exactly a v1.3 frame. Schema order places it after `more`, before `data`.
- `data`: base64 payload slice

Ordering: `seq` is a 0-based in-cycle ordinal. A `body_frame` with a negative `seq` is
rejected per frame (`invalid_format`). A `body_frame` whose `seq` duplicates or regresses
within an in-flight direction is a stream-level violation: the receiver drops the whole cycle
with a diagnostic and never delivers a partial body.

Body encoding discipline (v1.4, mirrors section 2.14): with `enc=gzip` the concatenation of
one cycle's frame payloads, in `seq` order, is a complete gzip member stream (RFC 1952) and
decompression happens ONCE, at reassembly completion - never per frame. With `enc=none` (or
absent) the concatenation is the raw body bytes; slicing is raw-byte and unrelated to encoding
boundaries. Every frame of one cycle carries the same `enc`; an `enc` that differs from the
cycle's pinned value is a stream-level violation (whole-cycle drop). `zstd` is reserved as a
future value and arrives by a later minor re-freeze with capability gating; a v1.4 receiver
rejects it with `invalid_enum`.

Gating (v1.4): an `enc: gzip` body cycle is legal only on a tunnel whose upgrade negotiated
section 2.15 AND only when the request carried the end-consumer declaration (section 2.15
extension below). A body cycle with `enc: gzip` arriving on a face that does not satisfy both
is a contract-drift signal: the receiver drops the whole cycle with a diagnostic - never a
silent truncation, never a misread of gzip bytes as body bytes. A receiver without a gzip
decoder MUST reject `enc` values it cannot decode the same way (fail-closed); it never feeds
half-decoded bytes to the application face.

Protection caps (v1.4, implementation faces documented here for cross-repo alignment): the
DECOMPRESSED output of one cycle must not exceed the receiver's decompression cap - the
reference host and panel run 4 MiB, matching the section 2.14 reassembly cap. A receiver
refuses (whole-cycle drop, structured diagnostic) a stream whose decompressed output exceeds
the cap; the sender, symmetrically, compresses only bodies whose raw size is within the same
cap, so a legal stream can never fail a conforming receiver. Below the small-body threshold
(section 4) the sender emits `enc: none` (or omits the field) - small frames are never
compressed.

### 2.6 ws_open (downlink)

Asks the host to open a WebSocket connection to a local endpoint on behalf of the portal.

- `type`: literal `"ws_open"`
- `proto`: int, `1`
- `requestId`: uuid
- `path`: string, absolute path (leading `/`) of the host-side WS endpoint; the path may carry
  a query string, which the host appends to the local upgrade request verbatim; v1 faces:
  `/ws` and `/api`
- `subprotocol`: string, optional, WebSocket subprotocol to request
- `headers`: object, optional, lowercased header name -> string value; the cookie header value
  is carried verbatim (D9). Absent is encoded by omission; schema order places it after
  `subprotocol`.

Rollout: a receiver that predates v1.1 accepts a `ws_open` carrying `headers` but silently
drops the field (unknown extra keys, section 1), so the handshake proceeds without the bridge
headers and session-cookie crossing silently degrades. Tunnel WS sessionization goes live only
after both ends run v1.1 codecs (freeze first, then send).

### 2.7 ws_open_result (uplink)

- `type`: literal `"ws_open_result"`
- `proto`: int, `1`
- `requestId`: uuid, echoes the ws_open
- `accepted`: bool
- `status`: int, HTTP status of the upgrade attempt

### 2.8 ws_frame (bidirectional)

- `type`: literal `"ws_frame"`
- `proto`: int, `1`
- `requestId`: uuid, links to the ws_open cycle
- `kind`: enum, `text` | `binary`
- `data`: base64 frame payload
- `fin`: bool, RFC 6455 final-fragment bit

### 2.9 ws_close (bidirectional)

- `type`: literal `"ws_close"`
- `proto`: int, `1`
- `requestId`: uuid
- `code`: int, RFC 6455 close code
- `reason`: string

### 2.10 ConsoleTicketMint (downlink)

Sent over the existing authenticated relay channel after the server verified the caller's
Logto access token and the account-to-host binding (owner relation).

- `type`: literal `"ConsoleTicketMint"`
- `proto`: int, `1`
- `requestId`: uuid
- `mintId`: uuid, server-generated mint cycle id
- `accountSub`: string, Logto account subject the ticket binds to
- `reqOrigin`: enum, v1 single value `portal`

Behavior anchors: the ticket string is generated on the host (at least 128 random bits) and
stored in the host ticket store (scope console; bound host, accountSub, origin relay-mint);
one-time use, TTL at most 120 s (LAN fast leg at most 30 s), redeemed-then-destroyed. The
mint-round-trip timeout the server applies is an implementation constant, not a contract
value; the TTL ceiling above is the contract face.

### 2.11 ConsoleTicketResult (uplink)

- `type`: literal `"ConsoleTicketResult"`
- `proto`: int, `1`
- `requestId`: uuid, echoes the ConsoleTicketMint
- `mintId`: uuid, echoes the ConsoleTicketMint
- `ticket`: string, optional, present if and only if the mint succeeded
- `expiresInSec`: int, optional, present if and only if the mint succeeded, at most 120
- `error`: enum `rate_limited` | `quiesced` | `unbound`, optional, present if and only if the
  mint failed

The success shape (ticket + expiresInSec, no error) and the failure shape (error only) are
mutually exclusive; a frame carrying both sides is rejected with `field_conflict`.

### 2.12 BindingControl (downlink)

- `type`: literal `"BindingControl"`
- `proto`: int, `1`
- `kind`: enum `revoked` | `stand-down` | `quiesce` | `quiesce-renew` | `quiesce-lift`
- `migrationId`: uuid, optional, present when the control belongs to a migration
- `ttlSec`: int, optional, quiesce TTL; applies to kind `quiesce` / `quiesce-renew`

Semantics anchors (policy, not wire): `revoked` invalidates all sessions and unspent tickets of
the binding; `stand-down` makes the daemon leave the host role while keeping its data
directory; `quiesce` defaults to a 3600 s TTL renewed by the orchestrator roughly every 300 s
over relay, and an expired unrenewed quiesce self-lifts with one audit line.
`quiesce-renew` extends the window of an existing quiesce with a fresh `ttlSec`; it is a
renewal, not a new quiesce, and carries no side effects beyond the extension.
`quiesce-lift` ends the quiesce window early; an explicit lift and a TTL expiry converge on the
same state, and both leave one audit line.

Rebinding propagation (what a guarded seat transfer does to the displaced host's sessions and
unspent tickets) is NOT defined in v1.1; it is deferred to a v1.x backfill tied to the
rebinding-guard ruling (section 8). Until backfilled, `revoked` semantics are frozen for
unbind only and must not be read as settling the rebinding case.

### 2.13 MigrationChunk (host-to-host, relayed via server)

- `type`: literal `"MigrationChunk"`
- `proto`: int, `1`
- `migrationId`: uuid
- `manifestPath`: string, migration manifest path both hosts agreed on
- `chunkIndex`: int, 0-based chunk ordinal
- `sha256`: string, 64 lowercase hex chars, digest of the plaintext chunk bytes (D3)
- `data`: base64, AES-GCM ciphertext of the chunk payload

Anchors: a migration session starts with an ECDH key exchange relayed through the server;
chunks are on the order of 64 MiB with per-chunk sha256 and a resumable sender-side cursor.
Policy values live with the migration orchestrator; only the field shapes above are frozen
here.

### 2.14 ws_data_frame (bidirectional, v1.3)

Streams ONE application WebSocket message of a `ws_open` cycle (section 2.6) as 1..n
contract frames, under the `body_frame` (section 2.5) seq/more discipline. Purpose: a single
large message must not hold the sender's write position for its entire serialization - the
receiver's discard unit stays the whole message (never a partial delivery).

- `type`: literal `"ws_data_frame"`
- `proto`: int, `1`
- `requestId`: uuid, links to the ws_open cycle
- `seq`: int, the cycle's per-direction ordinal: 0-based across the whole cycle and strictly
  +1 per frame in one direction of one requestId - it does NOT restart at a message boundary
  (the `more=false` frames are the message delimiters; the seq series continues across the
  messages of the same cycle, same discipline as section 2.5 read over the full cycle)
- `more`: bool, true means at least one further `ws_data_frame` of the SAME message follows;
  false marks the last frame of the message (its `data` may be empty - an empty application
  message is exactly one frame with `more=false` and `data` "")
- `kind`: enum `text` | `binary` - the delivery kind of the REASSEMBLED message on the
  browser-facing leg (not a property of this frame alone); every frame of one message
  carries the same `kind`
- `enc`: enum `none` | `gzip` - the encoding of the message's byte stream; every frame of
  one message carries the same `enc`
- `data`: base64 payload slice of the (encoded) message byte stream

Semantics anchors:

- Whole-message transform first, byte-slicing second: the concatenation of one message's
  frame payloads, in `seq` order from the message's first frame, is the encoded message byte
  stream; with `enc=gzip` that stream is a complete gzip member stream (RFC 1952) and
  decompression happens once, at reassembly completion - never per frame. With `enc=none`
  the concatenation is the raw message bytes. Slicing is raw-byte: shard boundaries are
  unrelated to encoding boundaries. The slice size is an implementation constant (both
  implementations run 256 KiB, the section 4 `body_frame` face); any positive size is
  conformant.
- Same-family substitution: on a tunnel whose upgrade negotiated section 2.15, a sender
  carries EVERY application message of a cycle as `ws_data_frame` (no small-message fallback
  to `ws_frame` - one decode path per cycle). The legacy `ws_frame` (section 2.8) stays the
  face of non-negotiated tunnels. A sender must not mix the two families within one cycle.
- Stream-level discipline (receiver): a `seq` regression or duplication within a direction,
  an `enc` that differs from the message's pinned `enc`, a `kind` that differs from the
  message's pinned `kind`, or an accumulated message exceeding the receiver's reassembly cap
  drops the WHOLE cycle with a diagnostic (never a partial message). A negative `seq` is
  rejected per frame (`invalid_format`), same as section 2.5. Reassembly sets no independent
  deadline: frames of one message arrive contiguous in the wire order of their direction,
  and a message whose terminator never arrives is discarded with its cycle (teardown face,
  below).
- Reassembly cap: an implementation constant, not a contract value (the host runs its
  loopback message cap; the server runs `PORTAL_WS_REASM_MAX_BYTES`; both default 4 MiB and
  stay aligned so one message cannot pass one cap and fail the other). Over-cap is a cycle
  drop, not a size negotiation.
- Terminator absence (sender died mid-message): covered by the existing cycle teardown
  (tunnel reconnect / link-down propagation). No half-message timeout-reclaim mechanism
  exists.
- Compression scope: the `enc` transform exists ONLY inside this frame family; every other
  frame (including `ws_frame`) carries raw bytes exactly as before. `zstd` is reserved as a
  future `enc` value and arrives by a later minor re-freeze with capability gating; it is
  not part of v1.3 (a v1.3 receiver rejects it with `invalid_enum`).

### 2.15 Capability negotiation: the `neblink.portal.v2` subprotocol (v1.3)

The tunnel upgrade (host to server relay WebSocket) MAY offer the WebSocket subprotocol
token `neblink.portal.v2` (`Sec-WebSocket-Protocol`). The server selects and echoes the
token only when its rollout gates pass (an environment switch and a per-device allowlist are
the reference implementation faces); otherwise it selects none.

- A client whose offer is not echoed falls back to the v1 whole-frame face (section 2.8)
  with zero behavioral drift: negotiation failure never breaks the tunnel.
- `ws_data_frame` flows are legal only on a tunnel whose upgrade echoed the token. A
  `ws_data_frame` arriving on a non-negotiated tunnel is a contract-drift signal: the
  receiver drops it with a diagnostic (a v1 reader rejects the unknown type - fail-closed,
  never a silent truncation).
- The browser-facing leg (browser to server) negotiates nothing at the subprotocol layer:
  the server terminates reassembly and any `enc` decoding and delivers whole uncompressed
  messages to the browser, so browser clients are zero-change and zero-aware on the v1.3 face.
- v1.4 extension (end-consumer declaration): because `body_frame` (section 2.5) can now carry
  `enc: gzip`, the ultimate consumer of an HTTP response body declares its decoding capability
  on the REQUEST it originates: an `http_request` whose `headers` carry `x-neblink-body-enc:
  gzip` declares that the end consumer of the response body can decode a `body_frame` gzip
  cycle. The host bridge consumes (and strips - section 2.3 headers would otherwise reach the
  local call verbatim) this declaration; absent declaration means "never compress this
  response". A server ingress that forwards browser headers verbatim passes the declaration
  through with zero relay change; a browser client that cannot decode gzip (no
  `DecompressionStream`) simply never declares, which keeps the whole chain on the v1.3 face.
  The two gates compose: the tunnel subprotocol covers the relay ingress reader, the request
  declaration covers the end consumer; a sender compresses only when BOTH hold.
- v1.4 relay duty: a server that echoes the section 2.15 token on a tunnel where it serves
  `body_frame` reassembly therefore signs up to handle `enc`-bearing body cycles per section
  2.5 (decode at ingress, or pass the encoding through to the declaring consumer). The echo
  gate is the rollout switch: while it stays closed, no compressed body frame is ever sent and
  the wire is byte-identical to v1.3.

### 2.16 relay_response output compression face (uplink, v1.4)

The legacy relay-exec output (`relay_response`, section 2.2) gains an APPLICATION-level
compression channel that does NOT change the frame shape: the server-side exec aggregation
rebuilds the HTTP answer as `{output, error}` from the frame, so any NEW frame field would be
dropped there; the `output` string, in contrast, crosses device -> server -> HTTP caller
verbatim. v1.4 therefore defines the compressed payload as a self-describing form of the
`output` string itself:

- Declaration: the requester MAY add `"respEnc": "gzip"` to the `relay_request.params` object
  (the params object is replayed by the relay verbatim, so this is zero relay change). The
  declaration means: this requester decodes the section 2.16 marker form. The responder strips
  the key before the action sees the params (tool params stay untouched).
- Marker: when the responder holds the declaration AND the response qualifies (below), it
  emits `output = "NEBGZ1:" + base64(gzip(output_utf8))` - the marker prefix names the
  encoding and version in one atom. The `error` field is NEVER compressed (it stays readable
  and small); a response with a non-empty `error` is never marker-encoded.
- Qualification (all required): declaration present; `error` empty; the raw UTF-8 output is at
  least the small-payload threshold (512 bytes, section 4) and within the decompression cap
  (16 MiB, section 4 - larger outputs are never marker-encoded); the gzip stream is STRICTLY
  smaller than the raw bytes (worth gate - incompressible payloads keep the exact raw string).
- Decode (requester): an `output` that starts with the marker MUST be marker-decoded (strict
  base64, strict gzip member, output within the cap); any decode failure is a protocol error
  for that single request - the requester fails the request with a diagnostic and never
  delivers half-decoded bytes. An `output` without the marker is the raw string, whatever the
  declaration said (the responder decides per response; absence of the marker is always legal).
- Mixed versions: a legacy responder ignores the unknown `params` key and answers raw (the
  declaring requester reads raw - no marker, no decode); a legacy requester never declares, so
  an upgraded responder never emits the marker; both legacy directions are byte-identical to
  v1.3.

## 3. Server endpoints

### 3.1 POST /api/portal/console-ticket

Authentication: `Authorization: Bearer <Logto access token>`. The server verifies the token
(JWKS verification face) and that the token's account holds the target host (binding owner
relation) before minting.

Request body (JSON):

```json
{
  "deviceId": "<host device id string>"
}
```

200 response (JSON):

```json
{
  "ticket": "<one-time console ticket string>",
  "expiresInSec": 30,
  "consoleUrl": "<console entry URL string>"
}
```

4xx response (JSON), `error` is one of:

- `not_bound`: the account does not hold the target host
- `host_offline`: the target host is not connected to the relay
- `link_unstable`: the relay link to the host is degraded
- `rate_limited`: the mint rate budget is exhausted

### 3.2 GET /api/portal/status (incremental fields)

Fields added to the existing status endpoint response:

- `hostPresence`: enum `alive` | `stale` | `gone`
- `heartbeatAgeSec`: int, seconds since the last host heartbeat
- `lanCandidates`: array of objects `{ "ip": string, "uiPort": int }`

Consumed by the direct-LAN probing face (plan section 5.4); these fields carry no credentials.

### 3.3 Migration orchestration endpoint - PLACEHOLDER (backfill pending)

NOT DEFINED in v1.1. The path, method, and request/response shapes - including the
confirmation-code submission face of the out-of-band confirmation chain - are deferred to the
phase 5 contract freeze.

Backfill discipline:

- This section must be backfilled by a contract re-freeze (v1.x) before phase 5 implementation
  task books open.
- The backfill lands in both repo copies within one change and re-verifies byte-identity
  (`shasum -a 256` equal).
- Until backfilled, this placeholder must not be read as an implicit definition; nothing here
  may be treated as settled.

## 4. Transport constraints (backfilled from T-1/T-2 in v1.1)

- Max frame size: 256 KiB. A sender slices an HTTP body into `body_frame` payloads of at most
  256 KiB; this is the contract face of the chunking constants both implementations already run
  (the server ingress `DEFAULT_PORTAL_BODY_CHUNK_BYTES` and the host bridge `BodyChunkBytes`,
  both 256 x 1024 bytes). The host-side reassembly guards (an 8 MiB frame cap and a 30 s
  reassembly deadline) remain implementation constants, not contract values.
- Heartbeat interval: 3 s. This is the relay-link liveness ping interval; it is landed together
  with the liveness-retuning batch, which moves the server ping interval, the missed-pong
  threshold, and the client heartbeat as one set - the miss window must keep a 2x margin over
  the client heartbeat interval (one delayed heartbeat must not flip a live link offline), and
  the silent-partition detection line ((2~3) x interval + phase + close propagation,
  eviction evaluated at the tick the miss counter reaches the threshold of 3) must stay
  within the 10 s close-propagation budget. Until that batch lands, the code-side values remain
  the previous implementation constants; this section is the contract target they converge on.
- Backpressure policy: per-cycle queues are bounded; when a queue overflows, the receiver drops
  that request/response cycle with a diagnostic and the browser gets a readable 4xx/5xx; the
  relay read loop never blocks.

Compression thresholds (v1.4, reference values - sender policy, not negotiation): the
small-payload threshold below which compression is never attempted is 512 bytes (control and
heartbeat-sized frames would inflate, section 2.14's rationale verbatim); the body_frame
decompression cap is 4 MiB (matching the section 2.14 reassembly cap and the loopback message
cap); the relay_response decompression cap is 16 MiB (exec outputs are the largest text
payload on this wire and get a wider ceiling). Both implementations document their overrides
as environment knobs (`NEBLINK_WS_COMPRESS_MIN_BYTES` precedent, section 2.14); the type
policy for HTTP response bodies: compressible = `application/json`, `text/*`,
`application/javascript`, `image/svg+xml`, and any `+json`/`+xml` structured suffix; never
compressed = responses already carrying a non-identity `Content-Encoding`, `image/*` (other
than svg), `video/*`, `audio/*`, `font/*`, `application/zip`, `application/gzip`,
`application/octet-stream`, `application/pdf`.

Discipline: terminal/timeout status codes and the head/body/WS-idle timeout constants are
implementation constants, not contract values. These three fields were backfilled from the
T-1/T-2 staging measurements (phase 3c batch 4); any later change lands as a v1.x re-freeze
with both repo copies byte-identical.

## 5. Coexisting frames (outside this freeze)

The relay channel also carries existing frames that stay outside this contract and unchanged:
`ping`, `pong`, `ack` (shape `{"type":"ack","eventId":...}`, frozen byte-for-byte against the
neblink-server relay face), `disconnect`, `device_status_update`, `friend_event`. New frame
names must not collide with these. `agent_mail` is a retired tombstone (drop with a diagnostic;
it must not be revived).

## 6. Conformance vector encoding

The companion file `portal-wire-vectors-v1.4.json` carries, for every frame in the inventory,
at least one positive and one negative vector:

- positive: `json` = the field-level frame object; `wire` = the expected canonical
  serialization (keys in schema order as documented above, compact separators, base64 per
  section 1).
- negative: `json` (or `raw` for wire-level garbage) plus `expect`, naming the rejection code
  and the offending field.

The 28 frozen v1 vectors are preserved byte-for-byte in v1.1; v1.1 appends vectors for the new
optional fields (ws_open `headers`, http_response `setCookie`, each with a positive, a
negative, and a field-absent compatibility vector) and for the newly pinned clarifications
(proto above supported, ws_open path with query string, negative seq, unknown-extra-keys
tolerance) - 40 vectors total. v1.3 preserves those 40 byte-for-byte, in order, and appends
the `ws_data_frame` vectors (4 positive, 6 negative) - 50 vectors total. v1.4 preserves those
50 byte-for-byte, in order, and appends the body_frame `enc` vectors (2 positive: explicit
`none` and `gzip`; 2 negative: `zstd` -> `invalid_enum`, non-string -> `type_mismatch`;
enc-absent compatibility is already pinned by body_frame-pos-1) - 54 vectors total.
The section 2.16 marker face is application-level (the `output` string is opaque to the
codec), so it is pinned by each repo's unit suite, not by wire vectors.

Both repos must run their conformance suites against the same vector file (the byte-identical
copies above) and agree byte-for-byte on the verdicts.

## 7. Endpoint inventory

endpoint: POST /api/portal/console-ticket
endpoint: GET /api/portal/status
endpoint: GET /api/portal/console-ws (browser console WS ingress over the relay bridge)
endpoint: GET /ws (console-source bridge alias; same gate and pump as console-ws)
endpoint: PLACEHOLDER migration-orchestration (backfill pending, section 3.3)

## 8. Deferred items (registered for later re-freezes)

- v2 binary carriage (a binary framing mode for high-volume tunnel faces) is out of v1.1
  scope; it would be a versioned addition, not a v1.x field edit.
- Rebinding propagation semantics (section 2.12) are deferred to a v1.x backfill tied to the
  rebinding-guard ruling; nothing in this contract settles them.
- Per-message-deflate (RFC 7692) is REJECTED for this link, not deferred: neither end's WS
  stack negotiates extensions (the server's axum extractor has no compression capability and
  the host's JDK client exposes no extension API), so the application-level `enc` of
  section 2.14 is the only compression carriage on this wire. A future `enc` value (zstd) is
  a minor re-freeze with capability gating, never a silent enum extension.

## Frame inventory

frame: relay_request
frame: relay_response
frame: http_request
frame: http_response
frame: body_frame
frame: ws_open
frame: ws_open_result
frame: ws_frame
frame: ws_data_frame
frame: ws_close
frame: ConsoleTicketMint
frame: ConsoleTicketResult
frame: BindingControl
frame: MigrationChunk
