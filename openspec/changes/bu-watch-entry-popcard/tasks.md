# Tasks — bu-watch-entry-popcard (支4)

## Engine

- [x] `WebSocketRoutes.askhostCardState`: pure ledger→state-word mapping (missing/pending/timedOut/answered/unavailable/delivered), unit-tested exhaustive over the Terminal enum
- [x] `askhostState` WS query on the main connection: read-only `AskHostLedger.requestState` lookup, reply carries correlationId + state word only

## Front-end

- [x] `injectedRows.js`: structured card replaces the bare button — header (`接管请求 · <agent>`, greedy " / " split so slash-bearing agent names keep parsing), url/reason display rows parsed from the pointer body (omitted when absent), action button `takeover.openInCanvas` driving the existing `requestBrowserTakeover` chain, status row wired to `watchTakeoverState`
- [x] `browserTakeover.js`: `watchTakeoverState` module single-point — one connection-level `onMessage` dispatching to per-correlationId callbacks, subscribe-then-query, 60s visible-only poll, timer stops at zero subscribers
- [x] `chat.css`: `.nf-takeover-pop` family — existing tokens only (--ds-space/-fs/-radius/-border-hairline, sapphire tints), no new color values
- [x] locales zh-CN/en: `takeover.openInCanvas` / `takeover.requestFrom` / `takeover.pending` / `takeover.timedOut`

## Tests

- [x] `AskHostCardStateSpec`: missing/pending/timedOut + all three remaining terminals mapped (exhaustive, pure)
- [x] `tests/bu-popcard.spec.mjs` (Playwright, static web + seeded WS): P1 card anatomy; P2 button text === i18n key value (zh-CN verbatim 「在 Canvas 打开」); P3 click → browserTakeoverTicket with matching correlationId; P4 timedOut flips (zh-CN verbatim shipped sentence), answered keeps pending; P5 absent url/reason rows render nothing + id-prefix header fallback; P6 non-takeover askhost injection renders no card

## Not in this branch

支2 panel button · 支3 viewer tab · inline {{takeover:}} marker card wording (unchanged) · engine admission (unchanged by design: display lines are not read).
