# Design — bu-watch-entry-popcard (支4)

Authoritative design: vault `bu-watch-entry-design__20261202_005700.md` §四（指针协议）· §五（Pop 卡与主会话动作）· §十一 支4（测试清单 A6 + 超时态卡面断言）。

## Face swap, not a new channel

The card lives in the SAME injection slot and event flow as today's bare button: the askhost injection with the `[BU-TAKEOVER]` marker. Everything the card shows parses from data already on the row — correlationId and agent name from the marker line (greedy ` / ` split so slash-bearing agent names keep parsing), url/reason from the pointer body's display lines. The engine's admission function (`AskHostTool.admitBrowserTakeover`) reads only the `session:` line — 支4 adds ZERO reading points to the takeover authorization surface (#3204 four gates untouched).

## Timeout truth and the flip mechanism

Design §五 wants the card to flip 如实 when the 30-minute wait window expires. The ledger is the only truth; the question is delivery. A core→gateway push on the release path would create a reverse layering edge (the scala-layers gate exists precisely to police this), so the engine gains a read-only WS query (`askhostState`) instead, and the card supplies the flip TIMING client-side: subscribe → immediate query → 60s poll while `document.visibilityState === 'visible'`. Hidden pages send nothing; the last unsubscribe stops the timer; a single connection-level `onMessage` dispatches per correlationId (listener stacking is structurally prevented — the listener registers once per page).

## Two states, verbatim keys

The design defines exactly two status states. Only `timedOut` flips the card (to the shipped sentence 「该请求已超时，agent 已恢复运行」); answered/unavailable/delivered keep 等待中 — a third state word would be an invented face the design never drew. Button/header/status copy all ride i18n keys (`takeover.openInCanvas` / `requestFrom` / `pending` / `timedOut`) — assertions key on the i18n value, never hardcoded strings (design §十 preamble). The zh-CN button value is the author's verbatim phrase 「在 Canvas 打开」.

## Not decided here

The inline `{{takeover:…}}` marker card (chat-text face) keeps its current wording — §五 upgrades the injected-row Pop card only; flagged in the batch report. Panel button / viewer tab are 支2/支3.

## Default-visibility exemption (found during gating, 2026-12-02)

The probe leg surfaced a shipped default that would have killed the entry: `nf-hide-main-blue` hides main-chat injection rows unless 「事件注入消息」 is opted in (sidebar.js缺省=关, 2026-11-29 batch) — the old bare button was equally invisible, so the entry never showed for default users. The Pop card row is exempted at the single-point CSS rule (`:has(.nf-takeover-pop)`, live/history/paged forms all covered): a pending, actionable request is not event chatter. Recorded as BWP-SCN-004; the P3 click assertion is its mechanical pin.

