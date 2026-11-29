# Design — cross-device Pop delivery

## Reference grammar

`filePath` parses to `List[PopRef]` where `PopRef = LocalRef(raw) | RemoteRef(device, path, rawObj)`. The declared schema is `oneOf(string, array{items: oneOf(string, object{required: [device, path]})})` — a BARE object at the top level is still refused by type (S5), because the array is the only container the model face documents. Malformed objects (missing/blank device or path) fail with an indexed, readable shape error. Mixed batches preserve document order; each item resolves independently so one bad ref degrades to a warning instead of poisoning the batch.

## Resolution lanes (reuse only)

`PopTool.fetchRemoteRef` resolves the device name through `RemoteExecutor.resolveBrowseDevice`: identity hit ⇒ `Right(None)` = self ⇒ serve through the local leg and disclose "names THIS device" in `notes`; peer hit ⇒ `RemotePickupFetch.fetch`; unresolvable ⇒ `Left` reason surfaced as a `remote-unavailable` warning (never a local read). With no executor initialized the warning says exactly that. `RemotePickupFetch.fetch` probes the source with a scoped transfer-list, fingerprints, consults `FileOpenCache.lookupRemote` ONLY after a successful probe, otherwise pulls `transferGetScopedChunked` and lands via `putRemote`. A probe failure bypasses the cache entirely — the persistent cache is a freshness optimization, never an authorization source (TTL is not revocation). Byte flow then reuses the existing pickup → ticket → `/api/nf-file` chain; `EgressWhitelist` and pickup receipts are untouched.

## Identity: pickup path is the tab key

The main checkout's #3430 candidate deletes the device dimension of `canvasPath` dedupe. This design therefore does NOT depend on it: a remote item's identity is always its pickup landing path (`PointerPickup.pointerHash(deviceId, path)`), which differs per (device, path) pair. Same-name files from two devices land at two pickup paths ⇒ two tabs, two contents. Under the device-aware build and after #3430 both behave identically.

## Front-end wiring

`popRemoteRead.js` wraps `pop.readFile` (WS, `requestFile` identity `{device}`, 8 s timeout). `popArtifacts.openPopArtifact(filePath, title, device?, srcPath?)` puts `path`/`device`/`optimisticDevice`/`optimisticSrcPath` into the optimistic detail with `absPath` pinned to the pickup landing; `popArtifactFromInput` lifts object elements from arrays. `hydrateMedia` takes the source leg FIRST on every render (fresh authorization), then the ticket leg with the returned `absPath`; failure ⇒ visible failure face, no pickup direct-read fallback. `canvas.js` threads `device`/`filePath` through optimistic open, file refresh, restore requests and serializable tabs; `explorer.js` keys error/success tabs by pickup identity; `chat/popArtifact.js` drops its drifted duplicate and re-exports the shared module; `chatSearch.js` routes `device`-bearing hits through `openPopArtifact`.

## Server WS seam

`WsFileOpsHandlers.handlePopReadFile` reads the `device` key (raw path, no tilde expansion, no local validation) and dispatches to the existing `readRemoteFile`; the local leg is extracted verbatim into `popReadLocal`. Remote error frames carry `absPath` = the pickup landing only when the failure happened AFTER the pull (pullAndStore), so the tab can exist and show an honest error without leaking anything beyond the landing path.

## Verification shape

Backend: munit specs pin grammar, order, warning honesty, self-disclosure, revocation honesty, transport honesty. Front-end: an isolated Chromium run against the real module chain with a synthetic WS responder standing in for the source device (probe/authorize/fresh-pickup answer) and the ticket route for pickup bytes — five stations: optimistic open, same-name no-cross, honest failure, per-render source re-verification, local regression. The synthetic responder is DECLARED as synthetic; the direct-connection transport stack is exercised by the existing M2 lane specs, which is why the success pull is only covered there.
