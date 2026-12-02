# Tasks — bu-watch-entry-panel (支2)

## Front-end

- [x] `iconButtons.js`: register the `watch` semantic key (`NF_ICON.watch='globe'`, `NF_ICON_SHAPE.watch='key'`) + `check-icon-button-family.mjs` EXPECTED table entry (gate fails closed on unregistered keys)
- [x] `bgAgents.js`: tri-state button in `bgRowActionsHtml` (falsy `browserWatch` = no element; idle = disabled + `subagents.watchTipIdle`; session = enabled; `takingOver` = `.bg-watch-dot` + `subagents.watchTipTakingOver`), slotted before the restore button; both call sites pass `watch: info.browserWatch, agentName: info.name`
- [x] `bgAgents.js`: `[data-bg-watch]` delegated click → `sendWs({type:'browserWatchTicket', agentSessionId})`; module-level `onMessage('browserWatchTicketResult')` single point → resolve row name → `openWorkspaceItem({id:'browser-watch:<sid>', itemType:'browser-watch', ticket, agentSessionId, agentName})`; error → toast `subagents.watchTicketError`
- [x] `main.js`: `activeAgents` merge carries the `browserWatch` block (snapshot-authoritative, absent = local fallback) + A9 flip detection (prev ∧ !prev.takingOver ∧ block.takingOver → dynamic-import canvas `markTabUnread('browser-watch:<sid>')`)
- [x] `chat.css`: `[data-nf-ic="watch"]` ink inside the `.nf-ic-btn` family block (no size literals); `.bg-watch-dot` 7px beside the `.bg-dot` family block
- [x] locales zh-CN/en: `subagents.watchTip` / `watchTipIdle` / `watchTipTakingOver` / `watchTicketError`

## Tests

- [x] `tests/bu-watchpanel.spec.mjs` (Playwright, static web + dual routeWebSocket, main /ws tolerant of `?clientId=` reconnect legs): P1+P2 (A1/A2) unmounted zero buttons + disabled idle verbatim tooltip; P3 (A3) click → ticket with matching agentSessionId → tab + viewer, re-click idempotent; P4 (A8) takingOver dot + verbatim tooltip; P5 (A9) flip dots the non-active watch tab only, active tab keeps `.active`

## Not in this branch

支1 engine projection + read-only route · 支3 viewer face/bridge/zoom · 支4 Pop card · engine admission (#3204, untouched by design).
