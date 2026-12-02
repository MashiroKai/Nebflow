# BU watch entry · engine subscription face (支1)

## Change

Read-only browser watch for the bg-agent panel: a **single-pump multi-subscriber** screencast core per browser session. The takeover connection and any number of watch connections share ONE `Page.screencast` subscription; frame Acks are settled once by the pump (never double-acked). Watch arrives as `GET /ws/browser-watch` (owner anchor + trusted Origin, identical gate to takeover) plus a one-shot 120 s in-memory ticket family (same shape as takeover tickets, disjoint instances). The route has NO input/elements branches — every input type is answered with an explicit error status; input stays takeover-only. Panel snapshot rows gain a `browserWatch {available, session, takingOver}` block projected by the engine (zero frontend derivation, address-chip precedent): `available` = browser-use plugin mount record (delegate registry `plugins`), `session` = live browser session owned by the row (`sessionsOwnedBy ∩ live probe`), `takingOver` = live session with a takeover lease.

## Identity and honesty

Authorization reuses the SHIPPED takeover gates verbatim (#3204 zero change): `BrowserTakeoverAuth.allowed` + `validOrigin` on handshake; the ticket consume predicate re-checks ownership (`isOwned`) so an owner-less session can never become a watchable bypass — and a failed predicate does NOT consume the ticket (re-open recasts). Ownership semantics are untouched: registration still happens only at browser open, engine restart clears registrations (row degrades to no-button until re-open — the accepted takeover-consistent behavior). Watch holds no lease and never blocks verbs (`isOwned` reads only the registration slot). The watch pump is a subscriber like takeover: pump failure is terminal for all subscribers (watch answers `画面流故障` once and unsubscribes; tail-detach reaps the pump so the next visit rebuilds a fresh one).

## Not done here

Panel button, viewer tab and Pop card are separate branches (支2–4). Real-content end-to-end stays the closing gate behind `bug/browser-tools-wire-grant` (merged to feat/base as 4352e87e3). No CU write verbs; no always-on streaming (watch is human-click only, tab close disconnects).
