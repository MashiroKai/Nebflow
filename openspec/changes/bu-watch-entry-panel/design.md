# Design — bu-watch-entry-panel (支2)

Authoritative design: vault `bu-watch-entry-design__20261202_005700.md` §二（面板行围观钮三态）· §三（围观签身份与未读点语义）· §十一 支2（测试清单 A1/A2/A3/A8/A9）。

## One projection, three faces, zero derivation

The button's entire decision input is the row's `browserWatch` block from the engine snapshot (支1 BWE-REQ-005): falsy/`available:false` → the button is never created (作者口径「有调研浏览器工具的就可以出现这个按钮」— unmounted rows stay untouched, verified as a zero-`[data-bg-watch]` assertion, not an invisible one); `available && !session` → disabled (no click dispatch exists on a disabled button, so the idle state needs no guard branch); `session` → enabled; `takingOver` → dot + takeover tooltip on TOP of enabled (the watch face stays openable during a takeover — the dot is additive, never an inhibitors). The frontend computes no state from session ids, statuses or heuristics.

## Data flow = the panel's existing rails, no new channel

Click → `sendWs({type:'browserWatchTicket', agentSessionId})` on the main connection (the same rail as `delegateWake`/`cancelAgent`). The result is consumed at ONE module-level `onMessage('browserWatchTicketResult')` — per-row listeners would stack on every dropdown re-render, so the subscription lives at module scope and resolves the row by `state.sessionBgAgents` for the `agentName` — then drives the 支3 canvas glue `openWorkspaceItem({id:'browser-watch:<sid>', itemType:'browser-watch', ticket, agentSessionId, agentName})`, which owns tab identity, idempotent focus and activation. Error receipts toast `subagents.watchTicketError`; a missing row falls back to the raw session id for the tab title.

## A9 flip rides the merge single-point

The `activeAgents` handler merges snapshot blocks into existing rows; the takeover-start flip (prevWatch present ∧ !prevWatch.takingOver ∧ block.takingOver) is detected in that same merge, then calls canvas `markTabUnread('browser-watch:<sid>')` via dynamic import (no canvas dependency at module load; popup/step views without a canvas face fail soft). `markTabUnread` self-guards the active tab (canvas 2188: activeTabId === id → already read, no dot) — so "the active tab is never dotted" is enforced by the single point rather than re-implemented here.

## Watch slot is one preview tab (product fact, found in testing)

Canvas preview semantics group tabs by type (`previewKeyOf` = type): two browser-watch tabs share one preview slot — opening agent B's watch REPLACES agent A's (tab + pane removed). The A9 premise "present but non-active watch tab" therefore arises through cross-group tab switches (the user clicked some other tab), which is exactly the production path; the test pins it that way. Idempotent focus (same agent, repeat click) is untouched — `tabs.has(id) → setActiveTab`.

## Gate registrations (骑缝)

- `watch` is a NEW semantic key in the icon family: `iconButtons.js` gains `NF_ICON.watch='globe'` + `NF_ICON_SHAPE.watch='key'`, and the family gate table (`check-icon-button-family.mjs` EXPECTED) gains the same key — the gate fails closed on unregistered keys, so the registration is part of the feature, not a gate waiver.
- `.bg-watch-dot` is 7px (same size tier as `.bg-dot`) and lives beside the `.bg-dot` family block in `chat.css`; the button ink reuses the `.nf-ic-btn[data-nf-ic="watch"]` family block (sapphire, token-only — no literals).

## Not decided here

Button slot (row action zone, before the restore button) and tooltip copy come verbatim from design §二's table; the watch viewer face, its status row and the bridge are 支3; the Pop card is 支4; the engine projection/route are 支1.
