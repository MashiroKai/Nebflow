# Forward merge card

## Scope

Batch 1 of message-forward generalization landed the multi-message payload, the shared
selection skeleton, the unified long-press entry and a `merge` mode slot in
`planForward` that reports `merge-not-implemented` instead of degrading silently
(`openspec/changes/forward-merge-card` is the named replacement point in that branch's
comment). This change fills that slot: it defines the packaged "chat history" message
type WeChat-style merging needs, the thumbnail card face, the detail layer, and the
re-forward/quote behaviour of a card.

The feature is author-ruled (2026-12-12): merging is required in phase 1, and the shape
is the WeChat one — several messages packed into ONE outbound card that shows a
thumbnail and opens a detail layer.

## Contract

A merged card is one additional social message kind on the two existing social send
routes (`POST /api/friends/{friendUserId}/messages`, `POST /api/groups/{groupId}/messages`):

```
{ "body":   "<plain-text digest of every packed message>",
  "kind":   "merge-card",
  "mergeCard": { "total": 7,
                 "items": [ { "body": "...", "senderName": "...", "direction": "in|out",
                              "createdAt": "<iso>", "sourceConversationId": "...",
                              "sourceConversationName": "..." } ] },
  "clientMsgId": "..." }
```

`kind` and `mergeCard` are additive optional fields. A request without `kind` — every
request the current client makes — MUST produce a byte-identical request and response, so
the change is invisible to every existing peer and to the retained tests.

`body` is not decoration: it is the digest the detail layer renders, and it is what the
externally-bound bridges (Feishu / WeChat) send as their own text, so a receiver that
knows nothing about `kind` still receives the content. Following the device-leg
reasoning below, this is also the deliberate degrade path — the card is a rendering of
content that is always present as text on the same message.

Server validation is all-or-nothing: a card with no items, more than 100 items, an item
without a body, or an item body beyond the existing 4000-character clamp is rejected
with `400 MERGE_CARD_INVALID` and nothing is stored. A partially stored card is worse
than a refused one because the detail layer has no way to say "this card is incomplete".

## Target classes

One picker, three target classes, one explicit decision each:

- **Friend / group conversation** — the card. This is the feature.
- **Bot conversation** — NOT merged. The Bot leg already carries the whole set in one
  frame through the existing `ref` mechanism (`buildBotForwardPayload` emits N refs), and
  a Bot is a reasoning surface that reads refs, not a chat partner that reads cards.
  Wrapping refs in a card would hide the per-message locators the Bot uses to jump back.
- **Device (dropbox)** — NOT merged. Degrades to per-message with the reason stated in
  the confirm card. Reasons are in the design doc; the short form is that the device
  data plane is text plus files (`{body}` on `POST /api/devices/{deviceId}/messages`,
  `dropbox-send-text` on the socket), it has no structured body slot, and the peer is a
  file dropbox with no card renderer — so carrying a card there would cost a cross-repo
  wire extension for a surface that cannot expand it.

## UI

Thumbnail card in the message bubble: the title 「聊天记录」, a count badge (`N 条`), and
the first digest lines as the face. Tapping/clicking the face opens the detail layer
(full-screen sheet on the mobile layer, dialog on desktop) listing every packed message
with sender, direction, body, time and its source conversation label. The card is a
normal message row for every other mechanism: it has an id, a body, a locator, a footer,
and is selectable, quotable and re-forwardable like any text message.

Re-forwarding a card packs the card AS a source — its digest body — at depth 1: the new
card lists the previous card as one line carrying the previous card's conversation
label. Unbounded nesting is refused because the digest already holds the content and a
recursive schema would need its own depth cap, size cap and cycle guard for no visible
gain.

## Non-goals

- No new endpoint, no new port, no new transport: the card rides the existing social
  send and read routes.
- No change to the Bot `ref` wire and no change to the device wire.
- No card in the social bridges' own UI: they receive the digest text.
- No edit/delete/recall of a card (the repository-level zero-delete rule is untouched).
- No reordering UI in the detail layer: the packed order is the selection order.
