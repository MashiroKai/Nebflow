// localPrivateCache.js — B 引擎设备级持久缓存客户端（P1 私有文件 + P2 消息域）。
//
// 安全与降级纪律：
//   1. 仅在 privateFileCacheEnabled / messageCacheEnabled 开启、非手机视口、LNA !== 'denied'
//      且 B 回环端口有效时启用（尝试优先：'prompt'/'unsupported'/未知态允许尝试，'denied' 禁用）；
//      LNA 拒绝/不支持/B 停机/负缓存命中时零阻塞直接回落 A 原路径，不因未知态预写负缓存。
//   2. 私有对象每次打开必须先向 A 核权并核对强 SHA-256，再向 B 读取；A 拒绝/撤权/不可达时
//      绝不从 B 或浏览器旧缓存返回任何私有正文。
//   3. 跨标签页并发同对象使用 navigator.locks 合并取数，确保稳定网络下只向 A 取一份正文。

import { getConfiguredDefaultLocalPort, queryLocalNetworkPermissionState } from './localAssetReuse.js';

const NEG_KEY = 'stand_private_cache_neg';
const NEG_TTL_MS = 30000;
const PROBE_TIMEOUT_MS = 500;

/** @type {Map<string, { grant: string, expiresAt: number, bDeviceId: string, port: number }>} */
const grantCache = new Map();

/** @type {Map<number, string>} */
const bDeviceIdCache = new Map();

/** @type {Map<string, Promise<any>>} */
const grantInFlight = new Map();

/** @type {Map<string, Promise<any>>} */
const inTabLocks = new Map();

let lastActiveAccountSub = '';
/** @type {{ authorityId: string, accountSub: string } | null} */
let cachedIdentity = null;
/** @type {Promise<{ authorityId: string, accountSub: string } | null> | null} */
let identityPromise = null;

export function getLastActiveAccountSub() {
  return lastActiveAccountSub;
}

export async function ensureAuthorityIdentity() {
  if (cachedIdentity) return cachedIdentity;
  if (identityPromise) return identityPromise;
  identityPromise = describeAuthorityObjects([])
    .then((res) => {
      if (res && res.ok && res.authorityId && res.accountSub) {
        cachedIdentity = { authorityId: res.authorityId, accountSub: res.accountSub };
        lastActiveAccountSub = res.accountSub;
        return cachedIdentity;
      }
      return null;
    })
    .catch(() => null)
    .finally(() => { identityPromise = null; });
  return identityPromise;
}

export function getCrossDeviceCacheFlags() {
  try {
    // @ts-ignore
    const f = typeof window !== 'undefined' && window.__CROSS_DEVICE_CACHE__;
    return {
      privateFileCacheEnabled: !!(f && f.privateFileCacheEnabled),
      messageCacheEnabled: !!(f && f.messageCacheEnabled),
    };
  } catch {
    return { privateFileCacheEnabled: false, messageCacheEnabled: false };
  }
}

function isMobileViewport() {
  try {
    return typeof window !== 'undefined' && !!(window.matchMedia && window.matchMedia('(max-width: 768px)').matches);
  } catch {
    return false;
  }
}

function readNegCache() {
  try {
    const raw = sessionStorage.getItem(NEG_KEY);
    if (!raw) return false;
    const at = Number(raw);
    return Number.isFinite(at) && Date.now() - at < NEG_TTL_MS;
  } catch {
    return false;
  }
}

function writeNegCache() {
  try {
    sessionStorage.setItem(NEG_KEY, String(Date.now()));
  } catch {}
}

export function clearPrivateCacheNeg() {
  try {
    sessionStorage.removeItem(NEG_KEY);
  } catch {}
}

export function getTargetLoopbackPort() {
  const port = getConfiguredDefaultLocalPort();
  if (!port) return null;
  try {
    const h = typeof location !== 'undefined' ? location.hostname : '';
    const p = typeof location !== 'undefined' ? location.port : '';
    // 若当前页面本身就打开在同一个 port 的 localhost，无需跨实例回环
    if ((h === '127.0.0.1' || h === 'localhost' || h === '[::1]') && String(port) === String(p)) {
      return null;
    }
  } catch {}
  return port;
}

export async function isPrivateCacheReady() {
  const flags = getCrossDeviceCacheFlags();
  if (!flags.privateFileCacheEnabled && !flags.messageCacheEnabled) return null;
  if (isMobileViewport() || readNegCache()) return null;
  const port = getTargetLoopbackPort();
  if (!port) return null;
  const lna = await queryLocalNetworkPermissionState();
  if (lna === 'denied') return null;
  return { port, base: `http://127.0.0.1:${port}`, flags };
}

async function discoverBDeviceId(ready) {
  const cachedId = bDeviceIdCache.get(ready.port);
  if (cachedId) return cachedId;
  const infoRes = await fetch(`${ready.base}/api/local-cache/info`, {
    method: 'GET',
    mode: 'cors',
    credentials: 'omit',
    cache: 'no-store',
    signal: AbortSignal.timeout(PROBE_TIMEOUT_MS),
  });
  if (!infoRes.ok) {
    if (infoRes.status >= 500 || infoRes.status === 403) writeNegCache();
    return null;
  }
  const info = await infoRes.json();
  if (!info || !info.bDeviceId) return null;
  bDeviceIdCache.set(ready.port, info.bDeviceId);
  return info.bDeviceId;
}

/** 获取绑定到 (bDeviceId, origin, accountSub) 的短效限权令牌（经 A 同源鉴权铸造 capability 实时背书，绝不暴露任何管理员凭据）。 */
export async function ensureLocalCacheGrant(accountSub) {
  if (!accountSub) return null;
  lastActiveAccountSub = accountSub;
  const ready = await isPrivateCacheReady();
  if (!ready) return null;

  const cached = grantCache.get(accountSub);
  if (cached && cached.port === ready.port && Date.now() < cached.expiresAt - 30000) {
    return { ...cached, base: ready.base, flags: ready.flags };
  }

  const inflight = grantInFlight.get(accountSub);
  if (inflight) return inflight;

  const task = (async () => {
    try {
      const bDeviceId = await discoverBDeviceId(ready);
      if (!bDeviceId) return null;

      const capRes = await fetch('/api/nf-cache/grant-capability', {
        method: 'POST',
        credentials: 'same-origin',
        cache: 'no-store',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ bDeviceId }),
      });
      if (!capRes.ok) {
        if (capRes.status === 401 || capRes.status === 403) {
          void notifyLocalCacheLogout(accountSub);
        }
        return null;
      }
      const capData = await capRes.json();
      if (!capData || !capData.capability) return null;

      const res = await fetch(`${ready.base}/api/local-cache/grant`, {
        method: 'POST',
        mode: 'cors',
        credentials: 'omit',
        cache: 'no-store',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          accountSub: capData.accountSub || accountSub,
          capability: capData.capability,
          authorityId: capData.authorityId || '',
        }),
        signal: AbortSignal.timeout(1500),
      });
      if (!res.ok) {
        if (res.status >= 500) writeNegCache();
        return null;
      }
      const data = await res.json();
      if (!data || !data.grant) return null;
      const entry = {
        grant: data.grant,
        expiresAt: Number(data.expiresAt) || (Date.now() + 240000),
        bDeviceId: data.bDeviceId || bDeviceId,
        port: ready.port,
      };
      grantCache.set(accountSub, entry);
      return { ...entry, base: ready.base, flags: ready.flags };
    } catch {
      writeNegCache();
      return null;
    } finally {
      if (grantInFlight.get(accountSub) === task) grantInFlight.delete(accountSub);
    }
  })();
  grantInFlight.set(accountSub, task);
  return task;
}

export async function notifyLocalCacheLogout(accountSub) {
  grantCache.delete(accountSub);
  if (cachedIdentity && cachedIdentity.accountSub === accountSub) cachedIdentity = null;
  const port = getTargetLoopbackPort();
  if (!port || !accountSub) return;
  try {
    await fetch(`http://127.0.0.1:${port}/api/local-cache/grant`, {
      method: 'POST',
      mode: 'cors',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ accountSub, action: 'logout' }),
      signal: AbortSignal.timeout(PROBE_TIMEOUT_MS),
    });
  } catch {}
}

export async function notifyAllLocalCacheLogout() {
  const subs = new Set(grantCache.keys());
  if (lastActiveAccountSub) subs.add(lastActiveAccountSub);
  lastActiveAccountSub = '';
  for (const sub of subs) {
    await notifyLocalCacheLogout(sub);
  }
}

export async function purgeLocalCacheAccount(accountSub) {
  const g = await ensureLocalCacheGrant(accountSub);
  grantCache.delete(accountSub);
  if (!g) return false;
  try {
    const res = await fetch(`${g.base}/api/local-cache/purge`, {
      method: 'POST',
      mode: 'cors',
      credentials: 'omit',
      headers: { 'X-Stand-Cache-Grant': g.grant },
    });
    return res.ok;
  } catch {
    return false;
  }
}

export async function purgeActiveLocalCache() {
  const subs = new Set(grantCache.keys());
  if (lastActiveAccountSub) subs.add(lastActiveAccountSub);
  let any = false;
  for (const sub of subs) {
    if (await purgeLocalCacheAccount(sub)) any = true;
  }
  lastActiveAccountSub = '';
  return any;
}

/** 向 A 端核权并取得强版本描述（允许批量，绝不传回正文）。 */
export async function describeAuthorityObjects(items) {
  try {
    const res = await fetch('/api/nf-cache/describe', {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ items }),
    });
    if (!res.ok) {
      if ((res.status === 401 || res.status === 403) && lastActiveAccountSub) {
        void notifyLocalCacheLogout(lastActiveAccountSub);
      }
      return { ok: false, status: res.status, items: [] };
    }
    const data = await res.json();
    if (data && data.accountSub) lastActiveAccountSub = data.accountSub;
    return { ok: true, status: res.status, authorityId: data.authorityId, accountSub: data.accountSub, items: data.items || [] };
  } catch {
    return { ok: false, status: 0, items: [] };
  }
}

/** 从 B 引擎持久层读取已授权且版本匹配的私有对象。 */
export async function readObjectFromLocalEngine(meta) {
  if (!meta || !meta.authorityId || !meta.accountSub || !meta.resourceId || !meta.sha256) return null;
  const flags = getCrossDeviceCacheFlags();
  if (!flags.privateFileCacheEnabled) return null;
  const g = await ensureLocalCacheGrant(meta.accountSub);
  if (!g) return null;

  const qs = new URLSearchParams({
    authorityId: meta.authorityId,
    accountSub: meta.accountSub,
    resourceId: meta.resourceId,
    representation: meta.representation || 'full',
    sha256: meta.sha256,
  });
  try {
    const res = await fetch(`${g.base}/api/local-cache/object?${qs.toString()}`, {
      method: 'GET',
      mode: 'cors',
      credentials: 'omit',
      cache: 'no-store',
      headers: { 'X-Stand-Cache-Grant': g.grant },
    });
    if (!res.ok) return null;
    const blob = await res.blob();
    if (!blob || (meta.size && blob.size !== meta.size)) return null;
    return { blob, fromBEngine: true };
  } catch {
    return null;
  }
}

/** 将从 A 校验取得的完整字节流式写入 B 引擎持久层（B 端校验 SHA-256 与长度后原子发布）。 */
export async function writeObjectToLocalEngine(meta, blob) {
  if (!meta || !meta.authorityId || !meta.accountSub || !meta.resourceId || !meta.sha256 || !blob || blob.size <= 0) {
    return false;
  }
  const flags = getCrossDeviceCacheFlags();
  if (!flags.privateFileCacheEnabled) return false;
  const g = await ensureLocalCacheGrant(meta.accountSub);
  if (!g) return false;

  const qs = new URLSearchParams({
    authorityId: meta.authorityId,
    accountSub: meta.accountSub,
    resourceId: meta.resourceId,
    representation: meta.representation || 'full',
    sha256: meta.sha256,
    size: String(blob.size),
    mime: blob.type || 'application/octet-stream',
  });
  try {
    const res = await fetch(`${g.base}/api/local-cache/object?${qs.toString()}`, {
      method: 'POST',
      mode: 'cors',
      credentials: 'omit',
      headers: { 'X-Stand-Cache-Grant': g.grant },
      body: blob,
    });
    return res.ok;
  } catch {
    return false;
  }
}

/** 跨标签页并发合并锁：同一对象同一版本在多标签同时冷开时只走一次上游取数。 */
export async function withCrossTabObjectLock(lockKey, fn) {
  if (typeof navigator !== 'undefined' && navigator.locks && typeof navigator.locks.request === 'function') {
    return navigator.locks.request(`nf-obj:${lockKey}`, fn);
  }
  const existing = inTabLocks.get(lockKey);
  if (existing) return existing;
  const p = Promise.resolve().then(fn).finally(() => {
    if (inTabLocks.get(lockKey) === p) inTabLocks.delete(lockKey);
  });
  inTabLocks.set(lockKey, p);
  return p;
}

// ── P2：分消息域 B 引擎持久读写 ──────────────────────────────────────────────

export async function getLocalMessagePage({ authorityId, accountSub, domain, scopeId, pageKey }) {
  const flags = getCrossDeviceCacheFlags();
  if (!flags.messageCacheEnabled) return null;
  const g = await ensureLocalCacheGrant(accountSub);
  if (!g) return null;
  try {
    const res = await fetch(`${g.base}/api/local-cache/messages/get`, {
      method: 'POST',
      mode: 'cors',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'X-Stand-Cache-Grant': g.grant },
      body: JSON.stringify({ authorityId, accountSub, domain, scopeId, pageKey }),
    });
    if (!res.ok) return null;
    const data = await res.json();
    return data && data.hit ? data.entry : null;
  } catch {
    return null;
  }
}

export async function putLocalMessagePage({ authorityId, accountSub, domain, scopeId, pageKey, versionTag, watermark, payload }) {
  const flags = getCrossDeviceCacheFlags();
  if (!flags.messageCacheEnabled) return false;
  const g = await ensureLocalCacheGrant(accountSub);
  if (!g) return false;
  try {
    const res = await fetch(`${g.base}/api/local-cache/messages/put`, {
      method: 'POST',
      mode: 'cors',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'X-Stand-Cache-Grant': g.grant },
      body: JSON.stringify({ authorityId, accountSub, domain, scopeId, pageKey, versionTag, watermark, payload }),
    });
    return res.ok;
  } catch {
    return false;
  }
}

export async function purgeLocalMessageScope({ authorityId, accountSub, domain, scopeId }) {
  const flags = getCrossDeviceCacheFlags();
  if (!flags.messageCacheEnabled) return false;
  const g = await ensureLocalCacheGrant(accountSub);
  if (!g) return false;
  try {
    const res = await fetch(`${g.base}/api/local-cache/messages/purge`, {
      method: 'POST',
      mode: 'cors',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'X-Stand-Cache-Grant': g.grant },
      body: JSON.stringify({ authorityId, accountSub, domain, scopeId }),
    });
    return res.ok;
  } catch {
    return false;
  }
}

export async function readMessagePageFromLocal(domain, scopeId, pageKey) {
  if (!domain || !scopeId || !pageKey) return null;
  const flags = getCrossDeviceCacheFlags();
  if (!flags.messageCacheEnabled) return null;
  const id = await ensureAuthorityIdentity();
  if (!id) return null;
  return getLocalMessagePage({ authorityId: id.authorityId, accountSub: id.accountSub, domain, scopeId: String(scopeId), pageKey: String(pageKey) });
}

export async function writeMessagePageToLocal(domain, scopeId, pageKey, { versionTag = '', watermark = 0, payload }) {
  if (!domain || !scopeId || !pageKey || payload === undefined) return false;
  const flags = getCrossDeviceCacheFlags();
  if (!flags.messageCacheEnabled) return false;
  const id = await ensureAuthorityIdentity();
  if (!id) return false;
  return putLocalMessagePage({
    authorityId: id.authorityId,
    accountSub: id.accountSub,
    domain,
    scopeId: String(scopeId),
    pageKey: String(pageKey),
    versionTag: String(versionTag || ''),
    watermark: Number(watermark) || 0,
    payload,
  });
}

export async function purgeMessageScopeInLocal(domain, scopeId) {
  if (!domain || !scopeId) return false;
  const flags = getCrossDeviceCacheFlags();
  if (!flags.messageCacheEnabled) return false;
  const id = await ensureAuthorityIdentity();
  if (!id) return false;
  return purgeLocalMessageScope({ authorityId: id.authorityId, accountSub: id.accountSub, domain, scopeId: String(scopeId) });
}
