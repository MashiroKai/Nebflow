import test from 'node:test';
import assert from 'node:assert/strict';

function createStorage() {
  const map = new Map();
  return {
    get length() { return map.size; },
    key(i) { return Array.from(map.keys())[i] ?? null; },
    getItem(k) { return map.has(k) ? map.get(k) : null; },
    setItem(k, v) { map.set(k, String(v)); },
    removeItem(k) { map.delete(k); },
    clear() { map.clear(); },
  };
}

function setupMockEnv({ href = 'https://link.mystand.space/?device=dev-1', sessionSeed = {}, localSeed = {} } = {}) {
  const localStorage = createStorage();
  const sessionStorage = createStorage();
  for (const [k, v] of Object.entries(localSeed)) localStorage.setItem(k, v);
  for (const [k, v] of Object.entries(sessionSeed)) sessionStorage.setItem(k, v);

  const fetchCalls = [];
  const rawFetch = async (input, init) => {
    fetchCalls.push({ input, init });
    return { ok: true, status: 200 };
  };

  const urlObj = new URL(href);
  const replacedUrls = [];
  const dispatchedEvents = [];

  const window = {
    __BRAND__: { lowerName: 'stand', displayName: 'Stand' },
    location: {
      href: urlObj.href,
      origin: urlObj.origin,
      protocol: urlObj.protocol,
      host: urlObj.host,
      hostname: urlObj.hostname,
      pathname: urlObj.pathname,
      search: urlObj.search,
      hash: urlObj.hash,
    },
    history: {
      state: null,
      replaceState(_state, _title, next) {
        const nextUrl = new URL(next, urlObj.origin);
        window.location.href = nextUrl.href;
        window.location.pathname = nextUrl.pathname;
        window.location.search = nextUrl.search;
        window.location.hash = nextUrl.hash;
        replacedUrls.push(next);
      },
    },
    fetch: rawFetch,
    dispatchEvent(ev) {
      dispatchedEvents.push(ev);
      return true;
    },
  };

  globalThis.window = window;
  globalThis.localStorage = localStorage;
  globalThis.sessionStorage = sessionStorage;
  globalThis.CustomEvent = class CustomEvent {
    constructor(type, init = {}) {
      this.type = type;
      this.detail = init.detail;
    }
  };

  return { window, localStorage, sessionStorage, fetchCalls, replacedUrls, dispatchedEvents };
}

test('tab device identity locks in sessionStorage, ignores cross-tab localStorage, and injects fetch headers/query', async () => {
  // Pre-seed localStorage with another tab's last_active_device_id = dev-other
  const env = setupMockEnv({
    href: 'https://link.mystand.space/?device=dev-alpha&foo=1#sec',
    localSeed: { stand_last_active_device_id: 'dev-other' },
  });

  const modUrl = new URL('../../src/main/resources/web/js/deviceScope.js?t=' + Date.now() + '_1', import.meta.url);
  const brandUrl = new URL('../../src/main/resources/web/js/branding.js', import.meta.url);
  const ds = await import(modUrl.href);
  const branding = await import(brandUrl.href);

  assert.equal(ds.getActiveDeviceId(), 'dev-alpha');
  assert.equal(branding.getDeviceScopeId(), 'dev-alpha');
  assert.equal(env.sessionStorage.getItem('stand_tab_device_id'), 'dev-alpha');

  // Calling setActiveDeviceId with the SAME device must NOT fire switch listeners even if localStorage had dev-other
  let switched = 0;
  ds.onDeviceSwitch(() => { switched++; });
  assert.equal(ds.setActiveDeviceId('dev-alpha'), false);
  assert.equal(switched, 0);

  // appendDeviceQuery & appendDeviceRouteQuery preserve hash and query params
  assert.equal(
    ds.appendDeviceQuery('/api/agents/Nebula/avatar?v=123#top'),
    '/api/agents/Nebula/avatar?v=123&d=dev-alpha&device=dev-alpha#top'
  );
  assert.equal(
    ds.appendDeviceRouteQuery('/api/nf-file?path=%2Fa.png&ticket=t1'),
    '/api/nf-file?path=%2Fa.png&ticket=t1&device=dev-alpha'
  );
  assert.equal(
    ds.appendDeviceRouteQuery('https://external.example.com/img.png'),
    'https://external.example.com/img.png'
  );
  assert.equal(
    ds.appendDeviceRouteQuery('data:image/png;base64,AAA'),
    'data:image/png;base64,AAA'
  );

  // Same-origin fetch gets X-Neblink-Device-Id; resource routes also get ?device=
  await env.window.fetch('/api/sessions');
  await env.window.fetch('/api/nf-file?path=%2Fx.txt&ticket=t2');
  await env.window.fetch('https://other-origin.example.com/api/health');

  assert.equal(env.fetchCalls.length, 3);
  assert.equal(env.fetchCalls[0].input, '/api/sessions');
  assert.equal(env.fetchCalls[0].init.headers.get('X-Neblink-Device-Id'), 'dev-alpha');

  assert.equal(env.fetchCalls[1].input, '/api/nf-file?path=%2Fx.txt&ticket=t2&device=dev-alpha');
  assert.equal(env.fetchCalls[1].init.headers.get('X-Neblink-Device-Id'), 'dev-alpha');

  assert.equal(env.fetchCalls[2].input, 'https://other-origin.example.com/api/health');
  assert.equal(env.fetchCalls[2].init, undefined);
});

test('fresh tab without URL param does NOT inherit another tab localStorage deviceId', async () => {
  const env = setupMockEnv({
    href: 'https://link.mystand.space/',
    localSeed: { stand_last_active_device_id: 'dev-other' },
  });

  const modUrl = new URL('../../src/main/resources/web/js/deviceScope.js?t=' + Date.now() + '_2', import.meta.url);
  const ds = await import(modUrl.href);

  assert.equal(ds.getActiveDeviceId(), '');

  // Once /api/health resolves deviceId, setActiveDeviceId locks sessionStorage + URL ?device=
  ds.setActiveDeviceId('dev-beta');
  assert.equal(ds.getActiveDeviceId(), 'dev-beta');
  assert.equal(env.sessionStorage.getItem('stand_tab_device_id'), 'dev-beta');
  assert.equal(env.window.location.search, '?device=dev-beta');
});
