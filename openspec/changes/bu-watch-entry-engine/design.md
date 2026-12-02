# Design — bu-watch-entry-engine (支1)

Authoritative design: vault `bu-watch-entry-design__20261202_005700.md` (§三 围观签信息结构 · §六 权限与安全 · §九 与既有裁定/#3204 关系 · §十一 实施拆批 · §十 可断言验收点)。This file records the branch-level deltas and the decisions taken under the "推荐项" caliber (design §十三, six confirmation points resolved to recommended items by the batch brief).

## Core decision: one pump per session, subscribers not pumps

The predecessor's audit found the double-pump hazard: a watch connection building its own `BrowserScreencast` + page subscription would double-Ack frames with unpredictable interleaving. 支1 lands the fan-out seam inside `BrowserScreencast` (`onFrame`, memory-only, CDP-listener thread) and routes EVERY connection — takeover first, watch later — through `BrowserWatchHub`, one pump per browser session:

- first subscribe → page subscription + `Page.startScreencast` (failure rethrows → route answers 画面流启动失败);
- fan-out: each subscriber holds an independent one-slot buffer (take-away-on-read, subscribers never consume each other);
- Ack stays in the pump (`BrowserFramePump` drain loop untouched — single settlement point);
- terminal pump failure marks all subscribers; late failure handlers replay; tail detach stops + unregisters; next subscribe rebuilds.

`TakeoverSettler.Active._3` narrows from the concrete `BrowserScreencast` to `BrowserFrameSource` — the takeover leg's observable behavior is byte-identical (settler spec regression green).

## Gates: shipped takeover gates, zero #3204 change

- Handshake: `BrowserTakeoverAuth.allowed` + `validOrigin` — identical code path to `/ws/browser-takeover`.
- Ticket: second `BrowserTakeoverTickets` instance (120 s, memory-only); watch and takeover ticket instances are disjoint so a ticket family can never validate the other. Consume predicate = `registry.isOwned(session)`; a failed predicate does NOT consume (failed-attempt-free recast per design §六).
- `watchPage` reads only the registration slot (never the lease): watch holds no lease and never blocks verbs (design §九 动词互斥口径). Owner-less sessions are refused at issuance (`watchableSessionsOf` empty) AND at consume (predicate).
- No input/elements branches exist in the route: both types answer an explicit error status (A4 server half).

## Projection: engine single point, zero frontend derivation

Snapshot rows carry `browserWatch {available, session, takingOver}` (`BrowserWatchRow.of` pure aggregation):

- `available` — browser-use mount record on the row. Reachable per-row source: delegate registry `plugins` (spawn-time mount). Kinds without a per-row mount record project `false` honestly (the engine does not invent a mount face it cannot see; noted limitation: project-node rows mounted via NodeEdit plugins do not light the button yet — the frontend renders buttons only from this block, so nothing unsafe shows).
- `session` — `sessionsOwnedBy ∩ live probe` (registration ≈ open; live probe covers the crash window; engine restart clears registrations → row degrades to no-button until re-open, the accepted takeover-consistent caliber, design §八).
- `takingOver` — live session with an active lease.

Fail-soft: any projection read error degrades the row to all-false; the snapshot never fails because a projection read did.

## Not decided here

Pop card face, panel button, viewer tab, real-content end-to-end — 支2–4 and the closing gate (behind the merged wire-grant batch).
