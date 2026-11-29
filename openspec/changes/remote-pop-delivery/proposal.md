# Cross-device Pop delivery ({device, path} references)

## Change

`Pop` `filePath` now accepts structured cross-device references: array elements may be either a plain path string (unchanged) or a `{"device": "...", "path": "..."}` object isomorphic to remote-delegate `artifactPointers`. The reference names a SOURCE device; bytes are fetched on demand through the EXISTING controlled lanes (remote executor probe → `PointerPickup` pickup landing → the same ticket-routed read the web already uses for pickup copies). No new transport protocol, no new credentials, no second cache. Local paths, arrays of strings, quoted-array strings and the URL refusal all keep their shipped behavior byte-for-byte.

## Identity and honesty

A remote item's tab/file identity is ALWAYS the pickup landing path (`PointerPickup.pointerHash(device, path)`), so same-name files from different devices can never collide or cross-contaminate, in both the device-aware dedupe build and the pure-`absPath` build. A reference that names THIS device is served by the local leg and disclosed in `notes`; a reference naming an unresolvable/offline device is an explicit `remote-unavailable` warning quoting the verbatim ref — never a silent local read of an incidental same-path file. `FileOpenCache` remote entries are revocation-checked: a failed source probe NEVER serves the persistent cache, because a TTL is not a substitute for a revocation check. Failures render as readable placeholder errors with zero fallback to local reads; error frames carry only the pickup landing path needed for tab identity, never tickets or credentials.

## Front-end consumption

File cards, media hydration (`hydrateMedia`), optimistic Canvas open and history/restore all carry provenance (`device` + remote path) and RE-VERIFY per render: every render of a remote item first requests `pop.readFile` with the `device` key and the REMOTE path (fresh authorization + freshness), then reads bytes through the returned pickup ticket leg. The bare pop card shape stays `{filePath, title}` for local items; `device` is optional. Chat-search routing and chat inline cards reuse the same entry points (the drifted second copy in `chat/popArtifact.js` is collapsed onto the shared module).

## Not done here

Synthetic-responder verification only (single JVM + isolated Chromium); no real dual-device run, no live credential or production surface. Remote text over the 2 MB `readRemoteFile` truncation keeps the existing truncation behavior (no stream descriptor in this batch). Media secondary faces (lightbox "open in tab", direct phone open) still consume the pickup copy for byte flow while hydration re-verifies source. The chat-stream `nfFileCache` ledger is not bypassed for remote items (hydration goes source-first each render; a ledger bypass is future optimization). Merge target is #3420; branch `feat/remote-pop-delivery`.
