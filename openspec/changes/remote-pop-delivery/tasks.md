# Tasks — cross-device Pop delivery

## Backend

- [x] Schema: `filePath` items become `oneOf(string, object{device, path})`; description carries the cross-device section with examples (`PopTool.scala`)
- [x] Parser: `List[PopRef]` (`LocalRef` / `RemoteRef`), indexed readable shape errors, bare-object still refused (S5), quoted-array §16 guard intact
- [x] `doCall`: per-item IO sequence in budget order — local items via `buildItem` (IO.blocking), remote refs via `fetchRemoteRef`
- [x] `RemoteExecutor.resolveBrowseDevice` (identity ⇒ self; peer ⇒ `Some(peer)`; unresolvable ⇒ readable `Left`)
- [x] `RemotePickupFetch`: scoped probe → fingerprint → `FileOpenCache.lookupRemote` (probe-gated) → `transferGetScopedChunked` → `putRemote`; probe failure never serves cache
- [x] Payload provenance: `device` / `deviceName` / `remotePath` on remote items; `summarize` label aware of objects
- [x] `FileRefs.FileRefFailure.RemoteUnavailable` enum entry; `WsFileOpsHandlers.handlePopReadFile` device dispatch + `popReadLocal` extraction + pull-leg `absPath` on error frames

## Front-end

- [x] `popRemoteRead.js`: `popReadRemote(remotePath, device, tabId)` (WS, 8 s timeout, reject on error frame)
- [x] `popArtifacts.js`: object-element lifting in `popArtifactFromInput`; `openPopArtifact(filePath, title, device?, srcPath?)` optimistic detail; `hydrateMedia` source-first per render, honest failure, no pickup direct-read fallback
- [x] `canvas.js`: optimistic open, tab refresh/reread, restore requests, serializable tabs all carry `device`/`filePath`; identity stays pickup `absPath` (no dependency on #3430's device dedupe)
- [x] `explorer.js` pickup-identity tabs; `mediaOpenRoute.js` routes `device` hits; `chatSearch.js` routes provenance hits; `chat/popArtifact.js` collapsed to re-export (drifted duplicate removed)

## Tests

- [x] `PopToolSpec`: schema isomorphism, mixed batch + remote-unavailable warning + verbatim ref, unresolvable device, self-named local leg + notes disclosure, malformed objects, number element text, URL+ref refusal, quoted-array §16
- [x] `RemotePickupFetchSpec`: probe-failure NEVER serves persistent cache (revocation honesty); unreachable peer ⇒ readable Left, no silent fallback
- [x] `tests/remote-pop-delivery.spec.mjs` (Chromium, 5 stations): optimistic open via source leg; same-name cross-device no-cross; honest failure + zero local fallback; per-render source re-verification; local regression (no `device` key)
- [x] Drive-by test fix (Windows environment): three pre-existing separator-sensitive assertions in `PopToolSpec` normalized to the codebase's documented forward-slash display convention

## Docs / delivery

- [x] openspec change (proposal / design / tasks / spec delta / trace.json)
- [ ] Regression run: Pop family specs + `tests/pop-optimistic-canvas.spec.mjs` + `tests/canvas-path-dedup.test.mjs`
- [ ] Commit on `feat/remote-pop-delivery` (no push; merge lands via #3420)
- [ ] Report + SHAs to `D:/stand-tmp/remote-pop-delivery-implementation/`; wiki-docs check; manifest check before delivery

## Explicit non-goals

Real dual-device run (no isolated pair available — synthetic responder only, declared as such); remote text >2 MB streaming (stays on the existing truncation); media secondary faces byte flow (still pickup copy; hydration re-verifies); `nfFileCache` chat-stream ledger bypass for remote items.
