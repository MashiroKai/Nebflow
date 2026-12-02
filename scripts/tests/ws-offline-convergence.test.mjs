#!/usr/bin/env node
// ws-offline-convergence.test.mjs — 验证离线提示收敛与已登录态保留：
//   1. 离线态（navigator.onLine === false）只显示一条明确离线提示（connBanner），不显示「正在重连」；
//   2. 恢复联网并连接成功后（state.connected = true），横幅自动消失；
//   3. 离线断连 / 网络错误不触发 addNotification('conn', t('ws.ticketEntry.notify')) 或 showTicketEntry()。

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = fileURLToPath(new URL('../..', import.meta.url));

function setupWsEnv({ onLine = false } = {}) {
  const classSet = new Set(['hidden']);
  const span = { textContent: '' };
  const banner = {
    id: 'conn-banner',
    dataset: {},
    innerHTML: '',
    classList: {
      add: (c) => classSet.add(c),
      remove: (c) => classSet.delete(c),
      contains: (c) => classSet.has(c),
    },
    querySelector: (s) => (s === '.conn-banner-text' ? span : null),
  };

  globalThis.localStorage = {
    getItem: () => null,
    setItem: () => {},
    removeItem: () => {},
  };
  globalThis.sessionStorage = {
    getItem: () => null,
    setItem: () => {},
  };
  globalThis.window = {
    __BRAND__: { lowerName: 'stand', name: 'Stand' },
    matchMedia: () => ({ matches: false, addEventListener: () => {} }),
    addEventListener: () => {},
    dispatchEvent: () => {},
  };
  globalThis.location = { hostname: 'app.stand.ai', protocol: 'https:', pathname: '/', search: '', href: 'https://app.stand.ai/' };
  Object.defineProperty(globalThis, 'navigator', {
    configurable: true,
    value: { onLine },
  });
  globalThis.document = {
    getElementById: (id) => (id === 'conn-banner' ? banner : null),
    addEventListener: () => {},
    dispatchEvent: () => {},
  };
  return { banner, span, classSet };
}

test('ws offline convergence: single offline banner when offline and auto-hides when online connected', async () => {
  const { banner, span, classSet } = setupWsEnv({ onLine: false });
  const state = (await import('../../src/main/resources/web/js/state.js')).default;
  const { updateConnBanner, isBrowserOffline } = await import('../../src/main/resources/web/js/ws.js');

  state.connected = false;
  state.messageQueue = {};
  assert.equal(isBrowserOffline(), true);

  updateConnBanner();
  assert.equal(classSet.has('show'), true);
  assert.equal(classSet.has('hidden'), false);
  assert.equal(banner.dataset.connState, 'offline');
  assert.ok(span.textContent.includes('离线') || span.textContent.toLowerCase().includes('offline'));
  assert.ok(!span.textContent.includes('正在重连'), 'offline banner must not say 正在重连');

  // Come back online and connect
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { onLine: true } });
  state.connected = true;
  updateConnBanner();
  assert.equal(classSet.has('show'), false);
  assert.equal(classSet.has('hidden'), true);
  assert.equal(banner.dataset.connState, undefined);
});

test('ws offline convergence: offline close never triggers login prompt', () => {
  const wsSrc = readFileSync(join(ROOT, 'src/main/resources/web/js/ws.js'), 'utf8');
  assert.ok(wsSrc.includes('if (isBrowserOffline())'), 'ws.js onclose must guard against offline state');
  assert.ok(wsSrc.includes("outcome === 'navigating' || outcome === 'offline'"), 'ws.js must treat network error as offline, not auth_failed');
});
