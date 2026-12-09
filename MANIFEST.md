# Worktree Manifest — cross-device-console-cache-20261208

- Branch: `feat/cross-device-console-cache-20261208`
- Base: `409bb1dfb` (`feat/base`)
- Spec: `D:\stand\stand\Stand跨设备控制台缓存实施规格__20261208_154645.md`
- Stage: P0 (Entry Matrix & Baseline) + P1 (Private File Cross-Device Persistent Cache: Image & PDF) + P2 (Per-Domain Message Persistent Cache: Bot / Friend / Dropbox)

## Modified / Added Files

### Backend (Scala)
- `src/main/scala/nebflow/shared/CrossDeviceCacheConfig.scala` (new): feature flags (`privateFileCacheEnabled=false`, `messageCacheEnabled=false`), disk budget (512 MiB, independent from `FileOpenCache` 512 MiB, combined cap 1024 MiB), `maxEntryBytes` (64 MiB), `allowedOrigins`
- `src/main/scala/nebflow/shared/config.scala`: `crossDeviceCache` field
- `src/main/scala/nebflow/gateway/StaticRoutes.scala`: inject `window.__CROSS_DEVICE_CACHE__`
- `src/main/scala/nebflow/gateway/NfObjStore.scala`: store full 64-hex `fullSha256`, `registerWithHash(..., forceRehash)`
- `src/main/scala/nebflow/gateway/NfFileRoutes.scala`: `POST /api/nf-cache/describe`, `GET /api/nf-cache/metrics`, `sha256` / `authorityId` / `accountSub` / `resourceId` on `nf-ticket`, outbound body byte counters
- `src/main/scala/nebflow/gateway/LocalPrivateCacheStore.scala` (new): `<dataRoot>/cache/cross-device/v1/` 5-tuple keyed persistent store, streaming write + SHA-256 verification + `ATOMIC_MOVE`, `Deferred` write coalescing, LRU eviction, 0600 perms, orphan cleanup, `purgeAccount` / `purgeAll`
- `src/main/scala/nebflow/gateway/LocalMessageCacheStore.scala` (new): P2 message-domain persistent store (`bot`/`friend`/`dropbox`)
- `src/main/scala/nebflow/gateway/LocalPrivateCacheRoutes.scala` (new): `/api/local-cache/{grant,check,object,purge,metrics}` + `/api/local-cache/messages/{get,put,purge}` with loopback + Host + Origin + PNA + HMAC-SHA256 scoped grant + epoch revocation
- `src/main/scala/nebflow/gateway/WebSocketRoutes.scala`: mount `LocalPrivateCacheRoutes` & `NfFileRoutes.nfCacheDescribeRoutes` / `nfCacheMetricsRoutes`

### Frontend (Web JS)
- `src/main/resources/web/js/localPrivateCache.js` (new): LNA gate, scoped grant cache, logout/purge helpers, `describeAuthorityObjects`, `readObjectFromLocalEngine`, `writeObjectToLocalEngine`, `withCrossTabObjectLock` (`navigator.locks`)
- `src/main/resources/web/js/nfFileCache.js`: P1 authoritative describe -> browser cache (`cid` match) -> `withCrossTabObjectLock` B-engine disk lookup -> A fetch + B stream write; `nfCacheReset` purges B-engine account partition
- `src/main/resources/web/js/sessionGate.js`: notify B-engine logout revocation on auth rejection

### Tests & Evidence
- `src/test/scala/nebflow/gateway/nf/LocalPrivateCacheSpec.scala` (updated): 6/6 PASS (`sbt "testOnly nebflow.gateway.nf.LocalPrivateCacheSpec"`) — covers store/routes/describe/message-store/config-gate + A-endorsed capability mint/verify, replay guard, binding check & authority-unreachable degradation
- `tests/cross-device-cache-p1-e2e.spec.mjs` (updated): isolated dual-engine + Playwright E2E (15/15 PASS: 12 P1 checks + S1 spoofed-Origin no-capability / S2 capability replay / S3 A-unreachable degradation; rerun: `node tests/cross-device-cache-p1-e2e.spec.mjs`)
- `tests/cross-device-cache-p2-e2e.spec.mjs`: isolated dual-engine + Playwright E2E (9/9 PASS: Bot / Friend / Dropbox domains & `messageCacheEnabled=false` gate; rerun: `node tests/cross-device-cache-p2-e2e.spec.mjs`)
- `D:\stand\stand\.stand\tmp\cross-device-console-cache-20261208\evidence\P0-entry-matrix-and-baseline.md`
- `D:\stand\stand\.stand\tmp\cross-device-console-cache-20261208\evidence\p1-e2e-results.json`
- `D:\stand\stand\.stand\tmp\cross-device-console-cache-20261208\evidence\p2-e2e-results.json`
