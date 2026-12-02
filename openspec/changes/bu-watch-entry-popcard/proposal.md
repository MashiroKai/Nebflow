# BU watch entry · Pop card (支4)

## Change

The main-session takeover-request injection upgrades from a bare trailing button to a structured card (same injection slot, same event flow, face only): header `接管请求 · <agent short name>` (request-id-prefix fallback), two fact rows — page URL (single-line ellipsis, full text on title) and blocking reason (row omitted when the line is absent, falsy contract) — an action button rendered verbatim 「在 Canvas 打开」 (author's words, i18n key `takeover.openInCanvas`, never hardcoded) which drives the EXISTING `browserTakeoverTicket` ticket chain with the correlationId from the injection marker, and a status row that reads 等待中 until the engine ledger reports the request timed out, then flips to the shipped timeout sentence 「该请求已超时，agent 已恢复运行」. The card is the ONLY new consumer of the pointer's display lines: the engine admission function still reads ONLY the `session:` line — `url:`/`reason:` are display-only, so the takeover authorization surface (#3204) gains zero reading points.

## Identity and honesty

Timeout truth is the engine ledger, read through a new read-only WS query `askhostState` → `askhostStateResult {correlationId, state}` (`askhostCardState` pure mapping: missing/pending/timedOut/answered/unavailable/delivered). The engine does NOT push on timeout (a core→gateway push would create a reverse layering edge); the card flips via subscribe-then-query plus a 60s light poll while the page is VISIBLE (hidden pages send nothing; the last subscriber stops the timer). Only `timedOut` flips the card — the design defines exactly two states, so answered/unavailable/delivered keep 等待中 rather than inventing a third word. The query reply carries a state word only — no body, no ticket, no credential. Old cards never rewrite: a re-blocked agent produces a NEW card.

## Not done here

The inline `{{takeover:…}}` marker card in chat text keeps its current 「打开浏览器接管」 wording (design §五 upgrades the injected-row Pop card face only); panel button is 支2, viewer tab is 支3. No engine admission change; no ticket-family change.
