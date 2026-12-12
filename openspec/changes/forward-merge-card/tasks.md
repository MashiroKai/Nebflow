# Tasks

## Already landed in batch 1 (this change depends on them)

- [x] Declare the two send modes as data (`FORWARD_MODE_EACH` / `FORWARD_MODE_MERGE`, `FORWARD_MODES`) and expose a merge mode row in the C-2 confirm card with the phase-2 slot marked.
- [x] Make `planForward` the single mode switch, so the merge branch is one addressable replacement point (`merge-not-implemented` today, not a silent degrade).
- [x] Normalize N sources into one payload (`normalizeForwardSources`, `buildForwardPreviewSummary`, `buildSocialForwardPlan`).
- [x] Keep the Bot leg un-merged on purpose: one frame with N refs in order (`buildBotForwardPayload`).
- [x] Retire the D7 multi-select forward panel and route every action through the C-2 picker.

## Batch 2 — card wire (NOT implemented)

- [ ] Add `kind` and `mergeCard` to the friend and group send routes in `SocialRoutes.scala` and forward them unchanged upstream.
- [ ] Validate the card all-or-nothing (missing payload, empty or oversized `items`, blank item body, body over the 4000-character clamp, blank digest) and answer `400 MERGE_CARD_INVALID` with nothing stored.
- [ ] Return `kind` / `mergeCard` verbatim on the read path; existing rows keep neither key.
- [ ] Prove the no-kind request and response are byte-identical to the pre-change shape.

## Batch 2 — planner and picker (NOT implemented)

- [ ] Replace the `merge-not-implemented` branch in `planForward` with the card plan for friend and group targets (note as its own leading message, then one card).
- [ ] Refuse the mode before any send for `merge-unsupported-bot`, `merge-unsupported-device` and `merge-too-few`, each with its own localized reason.
- [ ] Keep the device leg on per-message and state the reason in the confirm card instead of degrading silently.
- [ ] Report skipped non-forwardable sources in the confirm card.

## Batch 2 — rendering (NOT implemented)

- [ ] Add the `card` slot to the row spec in `chat/messageRow.js` and build the card face in `messages.js` (`friendRowSpec`), keeping the row structure single-point.
- [ ] Render the thumbnail card with the localized title, the count badge and the leading digest lines.
- [ ] Render the detail layer (full-screen sheet on the mobile layer, dialog on desktop) listing every packed entry with sender, direction, body, time and source conversation label; unknown stays unknown.
- [ ] Add bilingual `forwardMergeCard.*` strings and register the surface in the design-language specs.

## Batch 2 — re-forward, quote, bridges (NOT implemented)

- [ ] Make a card re-forwardable at depth one (packed as one source carrying its digest and the previous conversation label), with no nested card object.
- [ ] Quote and multi-select a card through the pre-existing paths (message id + digest body), adding no quote type.
- [ ] Assert the outbound bridge text is byte-equal to the digest and change no bridge code.

## Acceptance work left visibly incomplete

- [ ] No automated test asserts the card wire yet (the existing tests assert the batch-1 behaviour this change builds on: merge reports itself unavailable, the Bot frame packs N refs in order, per-message forwarding issues 3 REST sends).
- [ ] No automated test renders the card face or the detail layer yet.
- [ ] No screenshot set exists yet for the card face, the detail layer, or a re-forwarded card at 390 / 1280 in both themes.
- [ ] Mutation check for the card wire (dropping `sourceConversationName`, or reordering `items`, must make a test fail) — NOT performed.
