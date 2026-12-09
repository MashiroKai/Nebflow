/* sw.js — 应用级四级静态资源复用与落盘缓存 Service Worker (v2 + P3 扩展)
 *
 * 四级来源优先级：
 *   1. 浏览器落盘缓存 (CacheStorage nfsw-assets-v2, 按 (relPath, sha256) 建键)
 *   2. 本机 Stand 回环复用 (仅当浏览器 LNA 已授权且 sha256 一致, 200ms 熔断)
 *   3. 官网 CDN (仅当 cdnEnabled && cdnBase 且 sha256 校验通过)
 *   4. 隧道兜底 (同源 fetch, 校验 sha256 后落盘)
 *
 * P3 缓存扩展：
 *   · 首页 HTML（/ 与 /index.html）：SWR 缓存优先秒开 + 后台校验哈希增量更新；
 *   · /api/static-manifest：SWR 缓存 + 后台刷新（离线/弱网直接回落缓存）；
 *   · 未入清单的同源 JS 及允许前缀静态资产：SWR 缓存落盘与 LRU 管理。
 */

const CACHE_PREFIX = 'nfsw';
const CACHE_VER = 'v2';
const APP_CACHE = `${CACHE_PREFIX}-assets-${CACHE_VER}`;
const INDEX_CACHE = `${CACHE_PREFIX}-index-${CACHE_VER}`;
const INDEX_URL = '/';
const MANIFEST_URL = '/api/static-manifest';
const INDEX_HASH_KEY = '/__nfsw-index-hash';
const INDEX_DEVICE_KEY = '/__nfsw-index-device';
const CONFIG_KEY = '/__nfsw-asset-config';
const LRU_KEY = '/__nfsw-assets-lru';

const MAX_STATIC_BYTES = 128 * 1024 * 1024;
const MAX_STATIC_ENTRIES = 600;
const LOOPBACK_TIMEOUT_MS = 200;
const CDN_TIMEOUT_MS = 2500;
const LOOPBACK_BREAKER_MS = 30000;
const LOOPBACK_FAIL_THRESHOLD = 3;

let loopbackConsecutiveFails = 0;
let loopbackDisabledUntil = 0;

const ALLOW_PREFIXES = ['/js/', '/css/', '/vendor/', '/brand/', '/assets/'];
const ALLOW_ROOT_RE = /^\/favicon(\.ico|-16\.png|-32\.png|-180\.png|-192\.png|-512\.png|\.svg)$/;
const ALLOW_ROOT_JS_RE = /^\/(?!sw\.js$)[^/]+\.js$/;

/** @type {{ manifest?: any, cdnBase?: string, cdnEnabled?: boolean, loopbackBase?: string, loopbackFiles?: Record<string, string> } | null} */
let memConfig = null;

async function sha256Hex(buf) {
  const digest = await crypto.subtle.digest('SHA-256', buf);
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

async function getConfig() {
  if (memConfig) return memConfig;
  try {
    const idxCache = await caches.open(INDEX_CACHE);
    const res = await idxCache.match(CONFIG_KEY);
    if (res) {
      memConfig = await res.json();
      return memConfig;
    }
  } catch (_) {}
  return {};
}

async function saveConfig(cfg) {
  memConfig = cfg;
  try {
    const idxCache = await caches.open(INDEX_CACHE);
    await idxCache.put(CONFIG_KEY, new Response(JSON.stringify(cfg), {
      headers: { 'Content-Type': 'application/json' },
    }));
  } catch (_) {}
}

function hashCacheKey(relPath, sha256) {
  return `https://nfsw-hash.local/${relPath}?sha256=${sha256}`;
}

async function readLru() {
  try {
    const idxCache = await caches.open(INDEX_CACHE);
    const res = await idxCache.match(LRU_KEY);
    if (res) return await res.json();
  } catch (_) {}
  return {};
}

async function writeLru(lru) {
  try {
    const idxCache = await caches.open(INDEX_CACHE);
    await idxCache.put(LRU_KEY, new Response(JSON.stringify(lru), {
      headers: { 'Content-Type': 'application/json' },
    }));
  } catch (_) {}
}

async function touchAndEnforceLru(key, size, activeHashes) {
  const lru = await readLru();
  lru[key] = { size: size || 0, at: Date.now() };
  const appCache = await caches.open(APP_CACHE);

  // 先清理非活跃哈希（如旧版本残留）
  if (activeHashes) {
    for (const k of Object.keys(lru)) {
      if (k.startsWith('https://nfsw-hash.local/') && !activeHashes.has(k)) {
        await appCache.delete(k).catch(() => {});
        delete lru[k];
      }
    }
  }

  let entries = Object.entries(lru);
  let totalBytes = entries.reduce((s, [, v]) => s + (v.size || 0), 0);
  if (entries.length > MAX_STATIC_ENTRIES || totalBytes > MAX_STATIC_BYTES) {
    entries.sort((a, b) => (a[1].at || 0) - (b[1].at || 0));
    while ((entries.length > MAX_STATIC_ENTRIES || totalBytes > MAX_STATIC_BYTES) && entries.length > 0) {
      const [evictKey, meta] = entries.shift();
      await appCache.delete(evictKey).catch(() => {});
      delete lru[evictKey];
      totalBytes -= meta.size || 0;
    }
  }
  await writeLru(lru);
}

async function clearUnhashedAssetCaches() {
  const appCache = await caches.open(APP_CACHE);
  const lru = await readLru();
  let lruChanged = false;
  for (const k of Object.keys(lru)) {
    if (!k.startsWith('https://nfsw-hash.local/')) {
      await appCache.delete(k).catch(() => {});
      delete lru[k];
      lruChanged = true;
    }
  }
  if (typeof appCache.keys === 'function') {
    const reqs = await appCache.keys().catch(() => []);
    for (const r of reqs) {
      const u = typeof r === 'string' ? r : (r && r.url) || '';
      if (u && !u.startsWith('https://nfsw-hash.local/')) {
        await appCache.delete(r).catch(() => {});
      }
    }
  }
  if (lruChanged) {
    await writeLru(lru);
  }
}

self.addEventListener('install', (event) => {
  event.waitUntil(
    (async () => {
      try {
        const cache = await caches.open(INDEX_CACHE);
        const [indexRes, manifestRes] = await Promise.all([
          fetch(INDEX_URL, { cache: 'no-cache', credentials: 'same-origin' }).catch(() => null),
          fetch(MANIFEST_URL, { cache: 'no-cache', credentials: 'same-origin' }).catch(() => null),
        ]);
        if (indexRes && indexRes.ok) {
          await cache.put(INDEX_URL, indexRes.clone());
          const hash = await sha256Hex(await indexRes.arrayBuffer());
          await cache.put(INDEX_HASH_KEY, new Response(hash));
        }
        if (manifestRes && manifestRes.ok) {
          await cache.put(MANIFEST_URL, manifestRes.clone());
        }
      } catch (_) {}
      await self.skipWaiting();
    })()
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    (async () => {
      const names = await caches.keys();
      await Promise.all(
        names
          .filter((n) => n.startsWith(CACHE_PREFIX) && n !== APP_CACHE && n !== INDEX_CACHE)
          .map((n) => caches.delete(n))
      );
      await self.clients.claim();
    })()
  );
});

self.addEventListener('message', (event) => {
  const data = event.data;
  if (!data || typeof data !== 'object') return;
  if (data.type === 'SKIP_WAITING') {
    // 假死座位批（2026-12-03）旧缓存自愈腿：恢复卡刷新前请求等待中的新版本
    // 立即启用（self.skipWaiting 已在 install 调，这里是兼容面——旧 SW 没有
    // install 即 skipWaiting 时由本消息触发）。controllerchange 面由 swReg.js 接管。
    self.skipWaiting();
    return;
  }
  if (data.type === 'CLEAR_DEVICE_CACHES') {
    memConfig = null;
    event.waitUntil((async () => {
      try {
        const idxCache = await caches.open(INDEX_CACHE);
        await Promise.all([
          idxCache.delete(INDEX_URL),
          idxCache.delete(INDEX_HASH_KEY),
          idxCache.delete(INDEX_DEVICE_KEY),
          idxCache.delete(MANIFEST_URL),
          idxCache.delete(CONFIG_KEY),
        ]);
      } catch (_) {}
    })());
    return;
  }
  if (data.type === 'SET_ASSET_CONFIG') {
    event.waitUntil((async () => {
      const prev = await getConfig();
      const next = {
        manifest: data.manifest || prev.manifest || null,
        cdnBase: typeof data.cdnBase === 'string' ? data.cdnBase : (prev.cdnBase || ''),
        cdnEnabled: typeof data.cdnEnabled === 'boolean' ? data.cdnEnabled : (prev.cdnEnabled !== false),
        loopbackBase: typeof data.loopbackBase === 'string' ? data.loopbackBase : (prev.loopbackBase || ''),
        loopbackFiles: data.loopbackFiles || prev.loopbackFiles || {},
      };
      await saveConfig(next);
      if (next.manifest && next.manifest.files) {
        const activeHashes = new Set(
          Object.entries(next.manifest.files).map(([rel, meta]) => hashCacheKey(rel, meta.sha256))
        );
        await touchAndEnforceLru('__sync__', 0, activeHashes);
      }
    })());
  }
});

function isAllowlisted(url) {
  if (url.origin !== self.location.origin) return false;
  if (url.searchParams.has('nfsw')) return false;
  const p = url.pathname;
  if (ALLOW_ROOT_RE.test(p)) return true;
  if (ALLOW_ROOT_JS_RE.test(p)) return true;
  return ALLOW_PREFIXES.some((pre) => p.startsWith(pre));
}

function hasValidAssetContentType(res, relPath) {
  if (!res || !relPath) return true;
  const ct = (res.headers && res.headers.get && res.headers.get('content-type')) || '';
  if (!ct) return true;
  const lowerCt = ct.toLowerCase();
  if (relPath.endsWith('.css')) return lowerCt.includes('text/css');
  if (relPath.endsWith('.js') || relPath.endsWith('.mjs')) {
    return lowerCt.includes('javascript') || lowerCt.includes('ecmascript');
  }
  return true;
}

async function verifyAndCloneResponse(res, expectedSha256, relPath) {
  if (!res || !res.ok || res.type === 'opaque') return null;
  if (!hasValidAssetContentType(res, relPath)) return null;
  const buf = await res.clone().arrayBuffer();
  if (expectedSha256) {
    const actual = await sha256Hex(buf);
    if (actual !== expectedSha256) return null;
  }
  const headers = new Headers(res.headers);
  return {
    buf,
    response: new Response(buf, { status: res.status, statusText: res.statusText, headers }),
  };
}

async function resolveFromFourTiers(event, url) {
  const req = event.request;
  const relPath = url.pathname.replace(/^\/+/, '');
  const cfg = await getConfig();
  const manifest = cfg.manifest;
  const fileMeta = manifest && manifest.files ? manifest.files[relPath] : null;
  const expectedSha256 = fileMeta && fileMeta.sha256 ? fileMeta.sha256 : null;

  const appCache = await caches.open(APP_CACHE);

  // 如果 manifest 中有此文件的 sha256，按 (relPath, sha256) 精确命中落盘缓存
  if (expectedSha256) {
    const hKey = hashCacheKey(relPath, expectedSha256);
    const cached = await appCache.match(hKey);
    if (cached) {
      event.waitUntil(touchAndEnforceLru(hKey, fileMeta.size || 0).catch(() => {}));
      return cached;
    }

    // 1. 本机 Stand 回环复用（仅当已验证同 sha256，且熔断器未跳闸）
    if (
      cfg.loopbackBase &&
      cfg.loopbackFiles &&
      cfg.loopbackFiles[relPath] === expectedSha256 &&
      Date.now() >= loopbackDisabledUntil
    ) {
      try {
        const ctrl = new AbortController();
        const timer = setTimeout(() => ctrl.abort(), LOOPBACK_TIMEOUT_MS);
        const lbRes = await fetch(`${cfg.loopbackBase}/${relPath}`, {
          mode: 'cors',
          credentials: 'omit',
          signal: ctrl.signal,
        });
        clearTimeout(timer);
        const verified = await verifyAndCloneResponse(lbRes, expectedSha256, relPath);
        if (verified) {
          loopbackConsecutiveFails = 0;
          event.waitUntil(
            appCache.put(hKey, verified.response.clone())
              .then(() => touchAndEnforceLru(hKey, verified.buf.byteLength))
              .catch(() => {})
          );
          return verified.response;
        }
      } catch (_) {}
      loopbackConsecutiveFails += 1;
      if (loopbackConsecutiveFails >= LOOPBACK_FAIL_THRESHOLD) {
        loopbackDisabledUntil = Date.now() + LOOPBACK_BREAKER_MS;
      }
    }

    // 2. 官网 CDN 回源（带 sha256 校验与超时熔断，失败或不一致自动降级）
    if (cfg.cdnEnabled && cfg.cdnBase && manifest.version) {
      try {
        const cdnUrl = `${cfg.cdnBase.replace(/\/+$/, '')}/${manifest.version}/${relPath}`;
        const ctrl = new AbortController();
        const timer = setTimeout(() => ctrl.abort(), CDN_TIMEOUT_MS);
        const cdnRes = await fetch(cdnUrl, {
          mode: 'cors',
          credentials: 'omit',
          cache: 'force-cache',
          signal: ctrl.signal,
        });
        clearTimeout(timer);
        const verified = await verifyAndCloneResponse(cdnRes, expectedSha256, relPath);
        if (verified) {
          event.waitUntil(
            appCache.put(hKey, verified.response.clone())
              .then(() => touchAndEnforceLru(hKey, verified.buf.byteLength))
              .catch(() => {})
          );
          return verified.response;
        }
      } catch (_) {}
    }

    // 3. 隧道兜底（同源 fetch）
    try {
      const originRes = await fetch(req, { credentials: 'same-origin' });
      const verified = await verifyAndCloneResponse(originRes, expectedSha256, relPath);
      if (verified) {
        event.waitUntil(
          appCache.put(hKey, verified.response.clone())
            .then(() => touchAndEnforceLru(hKey, verified.buf.byteLength))
            .catch(() => {})
        );
        return verified.response;
      }
      return originRes;
    } catch (_) {
      return Response.error();
    }
  }

  // P3: 未入清单的 js 与其它允许前缀静态资产，SWR 纳入缓存并登记 LRU
  const unkeyedUrl = url.origin + url.pathname + url.search;
  const cached = await appCache.match(unkeyedUrl);
  const reval = fetch(req, { cache: 'no-cache', credentials: 'same-origin' })
    .then(async (res) => {
      if (res && res.ok && res.type !== 'opaque' && hasValidAssetContentType(res, relPath)) {
        const buf = await res.clone().arrayBuffer();
        const headers = new Headers(res.headers);
        const toCache = new Response(buf, { status: res.status, statusText: res.statusText, headers });
        await appCache.put(unkeyedUrl, toCache.clone());
        await touchAndEnforceLru(unkeyedUrl, buf.byteLength).catch(() => {});
        return toCache;
      }
      return res;
    })
    .catch(() => null);
  event.waitUntil(reval.then(() => undefined));
  if (cached) return cached;
  const res = await reval;
  return res || Response.error();
}

async function resolveStaticManifest(event) {
  const req = event.request;
  const idxCache = await caches.open(INDEX_CACHE);
  const cached = await idxCache.match(MANIFEST_URL);

  const reval = fetch(req, { cache: 'no-cache', credentials: 'same-origin' })
    .then(async (res) => {
      if (res && res.ok) {
        const buf = await res.clone().arrayBuffer();
        const headers = new Headers(res.headers);
        const toCache = new Response(buf, { status: res.status, statusText: res.statusText, headers });
        await idxCache.put(MANIFEST_URL, toCache.clone());
        return toCache;
      }
      return res;
    })
    .catch(() => null);

  event.waitUntil(reval.then(() => undefined));
  if (cached) return cached;
  const res = await reval;
  return res || Response.error();
}

function isShellNavigation(url) {
  const p = url.pathname;
  return p === INDEX_URL || p === '/index.html';
}

function extractNavDeviceId(url) {
  return (url.searchParams.get('device') || url.searchParams.get('deviceId') || url.searchParams.get('d') || '').trim();
}

async function navigateResponse(event) {
  const req = event.request;
  const url = new URL(req.url);
  const shellNav = isShellNavigation(url);
  if (!shellNav) {
    try {
      return await fetch(req, { cache: 'no-cache' });
    } catch (_) {
      return Response.error();
    }
  }

  const idxCache = await caches.open(INDEX_CACHE);
  const cached = await idxCache.match(INDEX_URL);
  const reqDevice = extractNavDeviceId(url);
  const hasTicket = url.searchParams.has('ticket');
  let cachedDevice = '';
  if (reqDevice && cached) {
    try {
      const devRes = await idxCache.match(INDEX_DEVICE_KEY);
      cachedDevice = devRes ? (await devRes.text()).trim() : '';
    } catch (_) {}
  }
  const mustNetworkFirst = hasTicket || (!!reqDevice && !!cachedDevice && reqDevice !== cachedDevice);

  const reval = fetch(req, { cache: 'no-cache', credentials: 'same-origin' })
    .then(async (fresh) => {
      if (!fresh || !fresh.ok) return fresh;
      const buf = await fresh.clone().arrayBuffer();
      const hash = await sha256Hex(buf);
      const prevHashRes = await idxCache.match(INDEX_HASH_KEY);
      const prevHash = prevHashRes ? await prevHashRes.text() : null;
      await idxCache.put(INDEX_URL, fresh.clone());
      await idxCache.put(INDEX_HASH_KEY, new Response(hash));
      if (reqDevice) {
        await idxCache.put(INDEX_DEVICE_KEY, new Response(reqDevice));
      }
      if (prevHash && prevHash !== hash) {
        await clearUnhashedAssetCaches().catch(() => {});
        // 若本次导航是 network-first（新票据或跨设备），客户端拿到的是最新 HTML，不发 INDEX_UPDATED
        if (!mustNetworkFirst && self.clients && self.clients.matchAll) {
          const clients = await self.clients.matchAll({ type: 'window' }).catch(() => []);
          for (const c of clients) {
            c.postMessage({ type: 'INDEX_UPDATED', hash });
          }
        }
      }
      return fresh;
    })
    .catch(() => null);

  if (mustNetworkFirst) {
    const netRes = await reval;
    if (netRes) return netRes;
    return cached || Response.error();
  }

  event.waitUntil(reval.then(() => undefined));
  if (cached) return cached;
  const res = await reval;
  return res || Response.error();
}

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;
  let url;
  try {
    url = new URL(req.url);
  } catch (_) {
    return;
  }
  if (url.origin === self.location.origin && url.pathname === MANIFEST_URL && !url.searchParams.has('nfsw')) {
    event.respondWith(resolveStaticManifest(event));
    return;
  }
  if (url.pathname === '/api' || url.pathname.startsWith('/api/') || url.pathname.startsWith('/agents/')) return;
  if (req.mode === 'navigate') {
    if (url.searchParams.has('nfsw')) return;
    event.respondWith(navigateResponse(event));
    return;
  }
  if (!isAllowlisted(url)) return;
  if (req.headers.has('range')) return;
  event.respondWith(resolveFromFourTiers(event, url));
});
