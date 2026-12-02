# BU watch entry · Panel row button (支2)

## Change

The background sub-agents panel row gains an on-demand watch entry: a globe icon round button in the row action zone (before the restore button), rendered ONLY when the row is mounted with browser-use — the engine-projected `browserWatch` block (支1, BWE-REQ-005) is the single source and the frontend derives nothing. Three faces off one projection: no block / `available:false` = zero button (falsy contract); `available` without a live session = disabled button with the idle tooltip `subagents.watchTipIdle`; live session = enabled button (click = explicit intent); `takingOver` additionally paints the `.bg-watch-dot` status dot and swaps the tooltip to `subagents.watchTipTakingOver` (the watch face stays openable during a takeover). Clicking sends `browserWatchTicket {agentSessionId}` on the main connection; the `browserWatchTicketResult` receipt is consumed at ONE module-level subscription that hands `{ticket, agentSessionId, agentName}` to the existing canvas glue (`browser-watch:<agent会话id>` one tab per agent, idempotent focus); errors surface as a toast, never a partial tab. When a takeover STARTS (takingOver false→true in the `activeAgents` merge) and a watch tab for that agent is present but not active, the tab takes the unread dot via canvas `markTabUnread` — no tab switch, no popup; the active tab is never dotted (canvas self-guards).

## Gate registrations that ride along

The `watch` semantic icon key is registered in the icon-button family gate table (`watch: 'globe'`) — a new semantic key must appear in the family table or the gate fails closed; the button ink lands inside the existing `.nf-ic-btn` family block (no size literals), and `.bg-watch-dot` (7px, same tier as `.bg-dot`) lives beside the `.bg-dot` family block in `chat.css`.

## Not done here

The watch viewer face itself (read-only mode, bridge, zoom) is 支3; the engine projection and read-only route are 支1; the main-session Pop card is 支4. No engine change, no authorization-surface change (#3204 untouched), no new WS channel — the ticket request rides the main connection like every other panel action.
