# Tasks — bu-watch-entry-engine (支1)

## Engine

- [x] `BrowserScreencast`: `onFrame` fan-out seam (default no-op — legacy single-subscriber usage byte-compatible)
- [x] `BrowserFrameSource` trait (input/take/close, verbatim semantics of the former direct `BrowserScreencast` usage) + `PumpWire` decoupling seam (tests inject collected functions; `CdpConnection` is construct-private)
- [x] `BrowserWatchHub`: per-session pump (first subscribe creates + `Page.startScreencast`; tail detach stops + unsubscribes), fan-out to subscribers, Ack settled once by the pump, pump failure terminal (all subscribers marked failed, late handlers replayed, dead pump replaced on next subscribe)
- [x] `TakeoverSettler.Active._3` narrowed to `BrowserFrameSource`; takeover route subscribes via the hub (single pump, `setFailHandler` → settler, page-level unsubscribe owned by pump lifecycle)
- [x] `BrowserTakeoverRegistry.isOwned` / `sessionsOwnedBy` (registration-slot read; lease untouched)
- [x] `BrowserSessions.isSessionLive` / `watchableSessionsOf` / `watchPage` (ownership gate, no lease read)
- [x] `GET /ws/browser-watch`: takeover-identical handshake gate; `start` consumes a watch ticket (predicate = `isOwned`, no consumption on failure); `input`/`elements` answered with an explicit error status; 200 ms frame drain; terminal failure status + auto-unsubscribe; tab close disconnects
- [x] Watch ticket family: second `BrowserTakeoverTickets` instance (120 s, memory-only, disjoint from takeover tickets); issuance over the main `/ws` as `browserWatchTicket` (owner anchor + Origin + `watchableSessionsOf` non-empty), reply `browserWatchTicketResult`
- [x] Snapshot row `browserWatch` block: `BrowserWatchRow.of` pure aggregation + per-row fail-soft projection in `handleGetActiveAgents` (mount = delegate registry `plugins` ∋ browser-use)

## Tests

- [x] `BrowserWatchHubSpec`: 多订一泵 (one subscription, one start), Ack settled exactly once, tail-detach stops pump + rebuild, pump failure terminal + late-handler replay + close idempotence, cross-session pumps independent
- [x] `BrowserWatchTicketSpec`: one-shot, expiry, mismatched-ownership consume does NOT consume, owner-less session rejected, watch/takeover ticket families disjoint
- [x] `BrowserTakeoverRegistryWatchSpec`: `isOwned` ignores leases; `sessionsOwnedBy` filters by ownership only; `remove` zeroes both
- [x] `BrowserWatchGateSpec` (real HTTP upgrade + node ws): invalid ticket rejected; `input`/`elements` answered with error status (A4 server half; A7 no-ticket leg)
- [x] `ActiveAgentsEntrySpec`: default block all-false; full tri-state; aggregation independence (available / session / takingOver never derived from each other)
- [x] `TakeoverSettlerSpec` regression green under the narrowed `Active._3`

## Not in this branch

支2 panel button · 支3 viewer tab · 支4 Pop card · real-content end-to-end (behind merged wire-grant batch; closing gate with real browser sessions).
