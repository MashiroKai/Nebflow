#!/usr/bin/env node
// local-no-reload-on-neblink-reconnect.test.mjs
// Verifies:
//   1. isLocalConsoleOrigin identifies http: and loopback hosts (localhost / 127.0.0.1 / [::1])
//      and excludes remote https NebLink relay origins;
//   2. In local console state, NebLink disconnect -> reconnect (peerListChanged + /api/neblink/status
//      relay.available true -> false -> true) updates NebLink state and presence subscribers
//      without calling location.reload() or location.assign().

import { test } from 'node:test';
import assert from 'node:assert/strict';

function setupEnv({ protocol = 'http:', hostname = '127.0.0.1', port = '6138' } = {}) {
  let reloadCalls = 0;
  let assignCalls = 0;
  const href = `${protocol}//${hostname}${port ? `:${port}` : ''}/`;

  globalThis.localStorage = {
    getItem: () => null,
    setItem: () => {},
    removeItem: () => {},
  };
  globalThis.sessionStorage = {
    getItem: () => null,
    setItem: () => {},
    removeItem: () => {},
  };
  globalThis.window = {
    __BRAND__: { lowerName: 'stand', name: 'Stand' },
    matchMedia: () => ({ matches: false, addEventListener: () => {} }),
    addEventListener: () => {},
    dispatchEvent: () => {},
    location: {
      protocol,
      hostname,
      port,
      href,
      pathname: '/',
      search: '',
      reload: () => { reloadCalls++; },
      assign: () => { assignCalls++; },
    },
  };
  globalThis.location = globalThis.window.location;
  Object.defineProperty(globalThis, 'navigator', {
    configurable: true,
    value: { onLine: true },
  });
  globalThis.HTMLElement = class {};
  globalThis.customElements = {
    get: () => undefined,
    define: () => {},
  };
  globalThis.document = {
    head: { appendChild: () => {} },
    body: { appendChild: () => {} },
    getElementById: () => null,
    querySelector: () => null,
    querySelectorAll: () => [],
    createElement: () => ({ style: {}, classList: { add: () => {}, remove: () => {} }, setAttribute: () => {}, appendChild: () => {} }),
    addEventListener: () => {},
    dispatchEvent: () => {},
    visibilityState: 'visible',
  };

  return {
    getReloadCalls: () => reloadCalls,
    getAssignCalls: () => assignCalls,
  };
}

test('isLocalConsoleOrigin distinguishes local direct origins from remote relay origins', async () => {
  setupEnv();
  const { isLocalConsoleOrigin } = await import('../../src/main/resources/web/js/ws.js');

  assert.equal(isLocalConsoleOrigin({ protocol: 'http:', hostname: 'localhost' }), true);
  assert.equal(isLocalConsoleOrigin({ protocol: 'http:', hostname: '127.0.0.1' }), true);
  assert.equal(isLocalConsoleOrigin({ protocol: 'http:', hostname: '192.168.1.20' }), true);
  assert.equal(isLocalConsoleOrigin({ protocol: 'https:', hostname: 'localhost' }), true);
  assert.equal(isLocalConsoleOrigin({ protocol: 'https:', hostname: '127.0.0.1' }), true);
  assert.equal(isLocalConsoleOrigin({ protocol: 'https:', hostname: '[::1]' }), true);
  assert.equal(isLocalConsoleOrigin({ protocol: 'https:', hostname: 'link.mystand.space' }), false);
  assert.equal(isLocalConsoleOrigin({ protocol: 'https:', hostname: 'console.example.com' }), false);
});

test('local state: NebLink disconnect -> reconnect updates status without reload or redirect', async () => {
  const env = setupEnv({ protocol: 'http:', hostname: 'localhost', port: '6138' });

  let relayAvailable = true;
  let peerOnline = true;
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    if (String(url).includes('/api/neblink/status')) {
      return {
        ok: true,
        status: 200,
        json: async () => ({
          loggedIn: true,
          enrollIsolated: false,
          relay: { available: relayAvailable, authRejected: false },
          device: { id: 'dev-local', name: 'LocalHost', platform: 'windows' },
          peers: [{ deviceId: 'dev-peer-1', deviceName: 'MacBook', online: peerOnline, directOnline: false, relayAvailable }],
        }),
      };
    }
    return { ok: true, status: 204, headers: { get: () => null }, json: async () => ({}) };
  };

  try {
    const neblink = await import('../../src/main/resources/web/js/neblink.js');
    const seen = [];
    const unsub = neblink.onNeblinkStatus((st) => {
      seen.push({
        relayAvailable: st.relay?.available,
        peerOnline: st.peers?.[0]?.online,
      });
    });

    await neblink.fetchNeblinkStatus();
    assert.equal(neblink.getNeblinkState().relay?.available, true);

    // Simulate NebLink disconnect
    relayAvailable = false;
    peerOnline = false;
    await neblink.fetchNeblinkStatus();
    assert.equal(neblink.getNeblinkState().relay?.available, false);
    assert.equal(neblink.getNeblinkState().peers?.[0]?.online, false);

    // Simulate NebLink reconnect
    relayAvailable = true;
    peerOnline = true;
    await neblink.fetchNeblinkStatus();
    assert.equal(neblink.getNeblinkState().relay?.available, true);
    assert.equal(neblink.getNeblinkState().peers?.[0]?.online, true);

    unsub();
    assert.equal(seen.length, 3);
    assert.equal(env.getReloadCalls(), 0);
    assert.equal(env.getAssignCalls(), 0);
  } finally {
    globalThis.fetch = origFetch;
  }
});
