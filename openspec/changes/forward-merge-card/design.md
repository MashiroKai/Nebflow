# Design

## Why the card is a message kind, not a client-side grouping

The picker already has a mode switch and the confirm card is one outbound "send"
(`forwardPicker.js` executes `planForward`'s plan verbatim). The only question is what
travels on the wire. Three shapes were considered:

1. **Client-side grouping** (send N messages, render them as one card). Refused: the
   receiver's client groups them only if it also has a grouping rule, so every other
   client — including the social bridges and any second device — renders N loose
   messages. A forward is a durable act; its shape must survive the sender's session.
2. **A new endpoint** (`POST …/merge-card`). Refused: the validation, idempotency,
   `selfUserId` and `replyToMessageId` behaviour that `SocialRoutes` already implements
   for `…/messages` would have to be duplicated, and the read path would need a second
   row type.
3. **One existing route, one additive `kind` plus a structured payload** — chosen.

The chosen shape keeps the read path single: the row that comes back is a normal message
row with two extra keys. `SocialRoutes.scala` friend route (`case req @ POST -> Root /
"friends" / friendUserId / "messages"`) already reads `{body, attachments, clientMsgId,
replyToMessageId}` and passes the body through; the change adds `kind` and `mergeCard` to
that read, validates them, and forwards them unchanged.

## Device leg (dropbox): per-message, not a card

Decision: **the device leg degrades to per-message forwarding, and says so.** It does not
carry the card. The reasoning, in the order it decides the outcome:

- **The device data plane has no structured body slot.** `friendsApi.sendDeviceMessage`
  posts `{body, clientMsgId}` to `/api/devices/{deviceId}/messages`; the socket leg posts
  `{type: 'dropbox-send-text', deviceId, text}`. Files travel as a separate list. There is
  nowhere to put a card payload that the receiver would not read as text. Carrying one
  means extending the device message model — which lives in `neblink-server`, a different
  repository, for a surface whose peer has no card renderer.
- **The peer cannot expand it.** A device conversation is a file dropbox, not a chat
  client with a message renderer: the card's chief affordance (open the detail layer) has
  no home there, and the card's secondary affordances (re-forward, cite) belong to the
  conversation surface, not to the dropbox.
- **A text digest is already the honest degrade.** Because the card's `body` is the
  digest of exactly the packed lines, per-message forwarding on the device is not a loss
  of content — it is the same lines sent as separate messages, in order.

Consistent with the batch-1 discipline ("merge reports itself unavailable instead of
degrading silently"), the picker keeps the merge switch visible and, for a device target,
refuses the mode with a localized reason (`forwardPicker.errorMergeUnsupportedDevice`)
rather than quietly sending per-message under a label that says "merged". The planner
owns the verdict: `planForward` returns `{ok: false, reason: 'merge-unsupported-device'}`,
and the picker renders that reason. A user who wants the device transfer just picks
「逐条」, which is what would have happened anyway.

## Bot leg: refs, not a card

`buildBotForwardPayload` already emits one frame with N `ref`s, each carrying a
`nfmsg://` locator. A Bot reads refs to quote, cite and jump; a card would collapse those
locators into one opaque blob. The merge switch is therefore refused for a Bot target
(`merge-unsupported-bot`) with its own reason, not silently downgraded.

## Validation and failure

`SocialRoutes` validates the card before the upstream call and returns
`400 {"error":"MERGE_CARD_INVALID","message":…}` for: `kind: "merge-card"` with no
`mergeCard`, a non-array or empty `items`, more than 100 items, an item with a blank
`body`, or an item `body` longer than the existing 4000-character clamp
(`content.fullText` slicing discipline already used by the forward core). `body` must be
non-blank on a card — it is the digest and the fallback rendering, so an empty digest is a
contract violation rather than a cosmetic defect. Nothing is stored on refusal, so the
read path never sees a half card.

Client side, `planForward` refuses before any send for the same conditions it can see
locally (fewer than two forwardable sources ⇒ `merge-too-few`, since a one-message card is
a card nobody wants) and reports the skipped sources in the confirm card. The confirm
card's count, skip list and reason strings are the batch-1 components — this change adds
no new confirmation surface.

## Rendering seam

The message row is composed by exactly one function (`messageRow` in
`src/main/resources/web/js/chat/messageRow.js`) from a spec built by `friendRowSpec` in
`src/main/resources/web/js/messages.js`. A card is one additive spec field (`card: Node`)
alongside the existing `text` / `files` / `quote` slots; when present the bubble host
renders the card node instead of `.fm-msg-text`. That keeps the row structure single-point
(the repository's R1 rule) and makes the card a face of a normal row rather than a second
row type: footer actions, selection check, quote dataset, long-press menu and the
`fm-msg` selector all keep working unchanged.

The detail layer is one node reused by both platforms: a full-screen sheet on the mobile
layer (`body.mobile-layer`) and a dialog on desktop, following the existing C-2 picker
precedent (`forwardPicker.css`), so the layer sizing, the glass/backdrop rule and the
`--mtap` 44px touch discipline are the established ones rather than new ones.

Strings are bilingual (`zh-CN` / `en`) under `forwardMergeCard.*`, and the surface is
registered in the design-language specs (panel-spec for the card face, mobile-chrome-spec
for the sheet) so the spec-sync gate has an entry to compare against.

## Re-forward and quote

A card message is a message: it has an id, a `body` (the digest) and a locator built by
`buildSourceLocator` (`nfmsg://friend/…?m=…`). Quoting and multi-selecting it therefore
use the pre-existing paths with zero new mechanism. Re-forwarding it goes through the same
`planForward`; the card source's `body` is its digest, so the new card lists the previous
card as one entry labelled with the previous card's conversation name. Depth is capped at
one by construction (the digest is text, not a nested structure), which also means a cycle
is impossible.

## Known boundary (unexecuted acceptance work)

This change is planned, not implemented: the wire contract, the planner verdicts, the card
face and the detail layer are specified here and the batch-1 core already declares the
slots they need (`FORWARD_MODE_MERGE`, `planForward`'s merge branch, the confirm card's
mode row). The existing tests assert the batch-1 behaviour that this change relies on
(`merge reports itself unavailable`, `buildBotForwardPayload packs a message SET into one
frame with N refs in order`, `each mode: note + 2 messages = 3 outbound REST sends`); the
card-specific acceptance in `tasks.md` is left unchecked on purpose.
