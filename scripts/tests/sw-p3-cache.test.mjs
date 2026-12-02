#!/usr/bin/env node
// sw-p3-cache.test.mjs — 验证 P3 缓存扩展：
//   1. 首页 HTML（/ 与 /index.html）走 SWR 纳入缓存，离线仍可返回缓存 HTML，新哈希更新缓存并通知客户端；
//   2. /api/static-manifest 纳入 nfsw-index-v2 缓存，离线可命中缓存；
//   3. 未入清单的 JS（如 /js/unlisted.js、/extra.js）纳入 nfsw-assets-v2 缓存，离线可命中；
//   4. 负控：?nfsw=0、/sw.js 本身、其它 /api/* 路由不被缓存。

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';
import { webcrypto } from 'node:crypto';

const ROOT = fileURLToPath(new URL('../..', import.meta.url));
const SW_CODE = readFileSync(join(ROOT, 'src/main/resources/web/sw.js'), 'utf8');

function createSwHarness(fetchImpl) {
  const listeners = new Map();
  const cacheStores = new Map();
  const postedToClients = [];

  const getStore = (name) => {
    if (!cacheStores.has(name)) cacheStores.set(name, new Map());
    const map = cacheStores.get(name);
    return {
      match: async (reqOrKey) => {
        const k = typeof reqOrKey === 'string' ? reqOrKey : reqOrKey.url;
        const stored = map.get(k);
        return stored ? stored.clone() : undefined;
      },
      put: async (reqOrKey, res) => {
        const k = typeof reqOrKey === 'string' ? reqOrKey : reqOrKey.url;
        map.set(k, res.clone());
      },
      delete: async (k) => map.delete(k),
    };
  };

  const sandbox = {
    URL,
    Headers,
    Response,
    Request,
    AbortController,
    setTimeout,
    clearTimeout,
    crypto: webcrypto,
    caches: {
      open: async (name) => getStore(name),
      keys: async () => [...cacheStores.keys()],
      delete: async (name) => cacheStores.delete(name),
    },
    fetch: fetchImpl,
    self: null,
  };
  sandbox.self = {
    location: { origin: 'https://remote.stand.test' },
    addEventListener: (type, fn) => listeners.set(type, fn),
    skipWaiting: async () => {},
    clients: {
      claim: async () => {},
      matchAll: async () => [{ url: 'https://remote.stand.test/', postMessage: (m) => postedToClients.push(m) }],
    },
  };
  vm.runInNewContext(SW_CODE, sandbox);

  async function dispatchFetch({ url, mode = 'cors', method = 'GET' }) {
    let responsePromise = null;
    const waitPromises = [];
    const req = { url, mode, method, headers: new Headers() };
    const event = {
      request: req,
      respondWith: (p) => { responsePromise = Promise.resolve(p); },
      waitUntil: (p) => { waitPromises.push(Promise.resolve(p)); },
    };
    listeners.get('fetch')(event);
    const res = responsePromise ? await responsePromise : null;
    await Promise.allSettled(waitPromises);
    return res;
  }

  return { listeners, cacheStores, postedToClients, dispatchFetch };
}

test('P3: index HTML, /api/static-manifest, and unlisted JS are cached and served offline', async () => {
  let online = true;
  let indexBody = '<html>v1</html>';
  let manifestBody = JSON.stringify({ version: 'v1', files: {} });

  const h = createSwHarness(async (reqOrUrl) => {
    if (!online) throw new Error('offline');
    const u = typeof reqOrUrl === 'string' ? reqOrUrl : reqOrUrl.url;
    const pathName = new URL(u, 'https://remote.stand.test').pathname;
    if (pathName === '/' || pathName === '/index.html') {
      return new Response(indexBody, { status: 200, headers: { 'Content-Type': 'text/html' } });
    }
    if (pathName === '/api/static-manifest') {
      return new Response(manifestBody, { status: 200, headers: { 'Content-Type': 'application/json' } });
    }
    if (pathName === '/js/unlisted-plugin.js') {
      return new Response('console.log("unlisted");', { status: 200, headers: { 'Content-Type': 'application/javascript' } });
    }
    if (pathName === '/extra-root.js') {
      return new Response('console.log("root-js");', { status: 200, headers: { 'Content-Type': 'application/javascript' } });
    }
    return new Response('not found', { status: 404 });
  });

  // 1. Online warm-up
  const rIdx1 = await h.dispatchFetch({ url: 'https://remote.stand.test/', mode: 'navigate' });
  assert.equal(await rIdx1.text(), '<html>v1</html>');

  const rMan1 = await h.dispatchFetch({ url: 'https://remote.stand.test/api/static-manifest' });
  assert.equal((await rMan1.json()).version, 'v1');

  const rJs1 = await h.dispatchFetch({ url: 'https://remote.stand.test/js/unlisted-plugin.js' });
  assert.equal(await rJs1.text(), 'console.log("unlisted");');

  const rRootJs1 = await h.dispatchFetch({ url: 'https://remote.stand.test/extra-root.js' });
  assert.equal(await rRootJs1.text(), 'console.log("root-js");');

  // 2. Offline hit for all three
  online = false;
  const rIdx2 = await h.dispatchFetch({ url: 'https://remote.stand.test/index.html', mode: 'navigate' });
  assert.equal(rIdx2.status, 200);
  assert.equal(await rIdx2.text(), '<html>v1</html>');

  const rMan2 = await h.dispatchFetch({ url: 'https://remote.stand.test/api/static-manifest' });
  assert.equal(rMan2.status, 200);
  assert.equal((await rMan2.json()).version, 'v1');

  const rJs2 = await h.dispatchFetch({ url: 'https://remote.stand.test/js/unlisted-plugin.js' });
  assert.equal(rJs2.status, 200);
  assert.equal(await rJs2.text(), 'console.log("unlisted");');

  const rRootJs2 = await h.dispatchFetch({ url: 'https://remote.stand.test/extra-root.js' });
  assert.equal(rRootJs2.status, 200);
  assert.equal(await rRootJs2.text(), 'console.log("root-js");');

  // 3. Background revalidation picks up new index HTML hash & notifies clients
  online = true;
  indexBody = '<html>v2</html>';
  const rIdxSwr = await h.dispatchFetch({ url: 'https://remote.stand.test/', mode: 'navigate' });
  assert.equal(await rIdxSwr.text(), '<html>v1</html>'); // immediate cached
  assert.ok(h.postedToClients.some((m) => m.type === 'INDEX_UPDATED'), 'must notify client on index hash change');

  online = false;
  const rIdxV2 = await h.dispatchFetch({ url: 'https://remote.stand.test/', mode: 'navigate' });
  assert.equal(await rIdxV2.text(), '<html>v2</html>');
});

test('P3 negative controls: ?nfsw=0, /sw.js, and other /api/* bypass SW cache', async () => {
  const h = createSwHarness(async () => new Response('ok', { status: 200 }));
  assert.equal(await h.dispatchFetch({ url: 'https://remote.stand.test/?nfsw=0', mode: 'navigate' }), null);
  assert.equal(await h.dispatchFetch({ url: 'https://remote.stand.test/sw.js' }), null);
  assert.equal(await h.dispatchFetch({ url: 'https://remote.stand.test/api/chat/search?q=1' }), null);
});

test('P3 version consistency: index hash change purges unhashed JS caches so next fetch hits network', async () => {
  let indexBody = '<html>v1</html>';
  let unlistedJsBody = 'console.log("unlisted-v1");';
  let rootJsBody = 'console.log("root-v1");';
  const networkHits = [];

  const h = createSwHarness(async (reqOrUrl) => {
    const u = typeof reqOrUrl === 'string' ? reqOrUrl : reqOrUrl.url;
    const pathName = new URL(u, 'https://remote.stand.test').pathname;
    networkHits.push(pathName);
    if (pathName === '/' || pathName === '/index.html') {
      return new Response(indexBody, { status: 200, headers: { 'Content-Type': 'text/html' } });
    }
    if (pathName === '/js/unlisted-plugin.js') {
      return new Response(unlistedJsBody, { status: 200, headers: { 'Content-Type': 'application/javascript' } });
    }
    if (pathName === '/extra-root.js') {
      return new Response(rootJsBody, { status: 200, headers: { 'Content-Type': 'application/javascript' } });
    }
    return new Response('not found', { status: 404 });
  });

  // 1. Warm up v1 index and unhashed JS
  await h.dispatchFetch({ url: 'https://remote.stand.test/', mode: 'navigate' });
  assert.equal(await (await h.dispatchFetch({ url: 'https://remote.stand.test/js/unlisted-plugin.js' })).text(), 'console.log("unlisted-v1");');
  assert.equal(await (await h.dispatchFetch({ url: 'https://remote.stand.test/extra-root.js' })).text(), 'console.log("root-v1");');

  // 2. Server deploys v2 index + v2 scripts; navigate triggers SWR and detects hash change
  indexBody = '<html>v2</html>';
  unlistedJsBody = 'console.log("unlisted-v2");';
  rootJsBody = 'console.log("root-v2");';
  networkHits.length = 0;

  await h.dispatchFetch({ url: 'https://remote.stand.test/', mode: 'navigate' });

  // 3. Unhashed JS caches must have been purged, so next fetch MUST go to network and return v2 immediately
  const resUnlisted = await h.dispatchFetch({ url: 'https://remote.stand.test/js/unlisted-plugin.js' });
  const resRoot = await h.dispatchFetch({ url: 'https://remote.stand.test/extra-root.js' });
  assert.equal(await resUnlisted.text(), 'console.log("unlisted-v2");');
  assert.equal(await resRoot.text(), 'console.log("root-v2");');
  assert.ok(networkHits.includes('/js/unlisted-plugin.js'), 'unlisted JS must be fetched from network after index change');
  assert.ok(networkHits.includes('/extra-root.js'), 'root JS must be fetched from network after index change');
});
