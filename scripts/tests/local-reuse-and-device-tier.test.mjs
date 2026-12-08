#!/usr/bin/env node
// local-reuse-and-device-tier.test.mjs — 验证：
//   1. 「本机资源加速」设置项、按钮与 stand_local_reuse_port 键已撤除且旧键自动清理；
//   2. 默认端口来自服务端 __ASSET_CDN__.localPort（不硬编码），本机来源不走回环复用；
//   3. 远程页面 LNA=prompt/denied 时不探测（零弹窗），LNA=granted 时自动命中回环；
//   4. P2 设备分级隐藏及聊天记录检索入口分级（本机显示、远程默认不显示、远程 LNA=granted 显示）。

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = fileURLToPath(new URL('../..', import.meta.url));

function makeStorage(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
    has: (k) => map.has(k),
  };
}

function setupBrowserEnv({
  hostname = 'remote.stand.example',
  protocol = 'https:',
  mobile = false,
  lnaState = 'prompt',
  localPort = 6138,
  initialStorage = {},
  fetchHandler,
}) {
  const ls = makeStorage(initialStorage);
  const ss = makeStorage();
  const swMessages = [];
  const classSet = new Set();
  const elMap = new Map();

  const makeEl = (id) => {
    const elClassSet = new Set();
    const attrs = new Map();
    const el = {
      id,
      hidden: false,
      className: '',
      innerHTML: '',
      children: [],
      dataset: {},
      classList: {
        add: (...cs) => cs.forEach((c) => elClassSet.add(c)),
        remove: (...cs) => cs.forEach((c) => elClassSet.delete(c)),
        contains: (c) => elClassSet.has(c),
      },
      setAttribute: (k, v) => attrs.set(k, String(v)),
      getAttribute: (k) => (attrs.has(k) ? attrs.get(k) : null),
      removeAttribute: (k) => attrs.delete(k),
      remove: () => elMap.delete(id),
      addEventListener: () => {},
      querySelector: () => null,
      insertBefore: (node) => { el.children.unshift(node); },
    };
    elMap.set(id, el);
    return el;
  };
  makeEl('panel-sessions').classList.add('active');
  makeEl('panel-messages');
  makeEl('explorer-section');
  makeEl('sidebar');
  makeEl('sidebar-toggle');
  makeEl('files-btn').classList.add('active');
  makeEl('messages-btn');
  makeEl('projects-btn');
  makeEl('agents-btn');
  makeEl('usage-btn');
  makeEl('search-btn');

  globalThis.localStorage = ls;
  globalThis.sessionStorage = ss;
  globalThis.location = { hostname, protocol };
  globalThis.window = {
    __BRAND__: { lowerName: 'stand', name: 'Stand' },
    __ASSET_CDN__: { enabled: false, base: '', localPort },
    matchMedia: (q) => ({
      matches: q.includes('768px') ? mobile : false,
      addEventListener: () => {},
    }),
    addEventListener: () => {},
    dispatchEvent: () => {},
  };
  Object.defineProperty(globalThis, 'navigator', {
    configurable: true,
    value: {
      permissions: {
        query: async () => ({ state: lnaState, addEventListener: () => {} }),
      },
      serviceWorker: {
        controller: { postMessage: (m) => swMessages.push(m) },
        addEventListener: () => {},
      },
    },
  });
  globalThis.document = {
    documentElement: {
      dataset: {},
      classList: {
        add: (...cs) => cs.forEach((c) => classSet.add(c)),
        remove: (...cs) => cs.forEach((c) => classSet.delete(c)),
        toggle: (c, force) => (force ? classSet.add(c) : classSet.delete(c)),
        contains: (c) => classSet.has(c),
      },
    },
    getElementById: (id) => elMap.get(id) || null,
    createElement: () => makeEl(`dyn-${elMap.size}`),
  };
  globalThis.CustomEvent = class CustomEvent {
    constructor(type, init = {}) {
      this.type = type;
      this.detail = init.detail;
    }
  };
  globalThis.fetch = fetchHandler;
  return { ls, ss, swMessages, classSet, elMap };
}

test('sidebar.js no longer contains manual local-reuse-port UI or helpers', () => {
  const sidebarSrc = readFileSync(join(ROOT, 'src/main/resources/web/js/sidebar.js'), 'utf8');
  assert.ok(!sidebarSrc.includes('本机资源加速'), 'sidebar.js must not render 本机资源加速');
  assert.ok(!sidebarSrc.includes('local-reuse-port-input'), 'sidebar.js must not render port input');
  assert.ok(!sidebarSrc.includes('local-reuse-port-save'), 'sidebar.js must not render save button');
  assert.ok(!sidebarSrc.includes('local-reuse-port-clear'), 'sidebar.js must not render clear button');
  assert.ok(!sidebarSrc.includes('getLocalReusePort'), 'sidebar.js must not import getLocalReusePort');
  assert.ok(!sidebarSrc.includes('setLocalReusePort'), 'sidebar.js must not import setLocalReusePort');
});

test('localAssetReuse: clears legacy stand_local_reuse_port and never probes when LNA is prompt', async () => {
  const probedUrls = [];
  const { ls, swMessages } = setupBrowserEnv({
    hostname: 'app.stand.ai',
    protocol: 'https:',
    lnaState: 'prompt',
    localPort: 6138,
    initialStorage: { stand_local_reuse_port: '6138' },
    fetchHandler: async (url) => {
      probedUrls.push(String(url));
      if (String(url) === '/api/static-manifest') {
        return {
          ok: true,
          json: async () => ({ files: { 'assets/app.js': { sha256: 'abc' } } }),
        };
      }
      throw new Error(`Unexpected probe URL: ${url}`);
    },
  });

  const mod = await import(`../../src/main/resources/web/js/localAssetReuse.js?t=${Date.now()}-1`);
  await mod.syncAssetConfigToSw();

  assert.equal(ls.getItem('stand_local_reuse_port'), null, 'legacy stand_local_reuse_port must be cleared');
  assert.deepEqual(probedUrls, ['/api/static-manifest'], 'must not probe 127.0.0.1 when LNA is prompt');
  assert.equal(swMessages.length, 1);
  assert.equal(swMessages[0].loopbackBase, '');
  assert.equal(globalThis.window.__LOCAL_REUSE_STATE__.probed, false);
  assert.equal(globalThis.window.__LOCAL_REUSE_STATE__.hit, false);
});

test('localAssetReuse: local origin (127.0.0.1) skips loopback reuse probing', async () => {
  const probedUrls = [];
  setupBrowserEnv({
    hostname: '127.0.0.1',
    protocol: 'http:',
    lnaState: 'granted',
    localPort: 6138,
    fetchHandler: async (url) => {
      probedUrls.push(String(url));
      return {
        ok: true,
        json: async () => ({ files: { 'assets/app.js': { sha256: 'abc' } } }),
      };
    },
  });

  const mod = await import(`../../src/main/resources/web/js/localAssetReuse.js?t=${Date.now()}-2`);
  await mod.syncAssetConfigToSw();

  assert.deepEqual(probedUrls, ['/api/static-manifest'], 'local origin must not run loopback reuse');
  assert.equal(globalThis.window.__LOCAL_REUSE_STATE__.originMode, 'local');
  assert.equal(globalThis.window.__LOCAL_REUSE_STATE__.probed, false);
});

test('localAssetReuse: remote origin with LNA granted probes configured localPort and reuses matching sha256', async () => {
  const probedUrls = [];
  const { swMessages } = setupBrowserEnv({
    hostname: 'app.stand.ai',
    protocol: 'https:',
    lnaState: 'granted',
    localPort: 6140,
    fetchHandler: async (url) => {
      const u = String(url);
      probedUrls.push(u);
      if (u === '/api/static-manifest') {
        return { ok: true, json: async () => ({ files: { 'assets/app.js': { sha256: 'same-sha' } } }) };
      }
      if (u === 'http://127.0.0.1:6140/api/nf-reach') {
        return { ok: true, status: 204, headers: new Map([['x-stand-gateway', '1']]) };
      }
      if (u === 'http://127.0.0.1:6140/api/static-manifest') {
        return { ok: true, json: async () => ({ files: { 'assets/app.js': { sha256: 'same-sha' } } }) };
      }
      throw new Error(`Unexpected URL: ${u}`);
    },
  });

  const mod = await import(`../../src/main/resources/web/js/localAssetReuse.js?t=${Date.now()}-3`);
  await mod.syncAssetConfigToSw();

  assert.equal(probedUrls.includes('http://127.0.0.1:6140/api/nf-reach'), true);
  assert.equal(swMessages[0].loopbackBase, 'http://127.0.0.1:6140');
  assert.deepEqual(swMessages[0].loopbackFiles, { 'assets/app.js': 'same-sha' });
  assert.equal(globalThis.window.__LOCAL_REUSE_STATE__.hit, true);
});

test('deviceTier: hidden heavy features have 0 visible buttons/entries on remote-lite and mobile + negative control', async () => {
  const hiddenIds = ['files-btn', 'projects-btn', 'agents-btn', 'usage-btn'];
  const countVisible = (elMap) => hiddenIds.filter((id) => elMap.get(id) && elMap.get(id).hidden === false).length;

  // 1. Remote + prompt -> remote-lite: ALL hidden feature buttons count = 0, no card, but search-btn stays visible
  const env1 = setupBrowserEnv({
    hostname: 'app.stand.ai',
    protocol: 'https:',
    mobile: false,
    lnaState: 'prompt',
    fetchHandler: async () => ({ ok: true, json: async () => ({}) }),
  });
  const dt1 = await import(`../../src/main/resources/web/js/deviceTier.js?t=${Date.now()}-dt1`);
  dt1.initDeviceTier();
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(dt1.getDeviceTier(), 'remote-lite');
  assert.equal(dt1.canUseChatSearch(), true);
  assert.equal(env1.elMap.get('search-btn').hidden, false, 'remote-lite must keep #search-btn visible');
  assert.equal(env1.elMap.get('files-btn').hidden, true, 'remote-lite desktop must hide #files-btn');
  assert.equal(env1.elMap.get('projects-btn').hidden, false, 'remote-lite desktop must keep #projects-btn visible');
  assert.equal(env1.elMap.get('agents-btn').hidden, false, 'remote-lite desktop must keep #agents-btn visible');
  assert.equal(env1.elMap.get('usage-btn').hidden, false, 'remote-lite desktop must keep #usage-btn visible');
  assert.equal(countVisible(env1.elMap), 3, 'remote-lite desktop keeps projects/agents/usage visible');
  assert.equal(env1.elMap.get('nf-remote-explorer-card'), undefined, 'must not render collapsed card');
  assert.equal(env1.elMap.get('panel-sessions').hidden, true);
  assert.equal(env1.elMap.get('sidebar').hidden, false, 'remote-lite desktop keeps #sidebar available');
  assert.equal(env1.elMap.get('sidebar-toggle').hidden, false, 'remote-lite desktop keeps #sidebar-toggle available');
  assert.equal(env1.classSet.has('nf-tier-remote-lite'), true);

  // 2. Remote + granted -> remote-with-stand, all buttons & sidebar restored
  const env2 = setupBrowserEnv({
    hostname: 'app.stand.ai',
    protocol: 'https:',
    mobile: false,
    lnaState: 'granted',
    fetchHandler: async () => ({ ok: true, json: async () => ({}) }),
  });
  const dt2 = await import(`../../src/main/resources/web/js/deviceTier.js?t=${Date.now()}-dt2`);
  dt2.initDeviceTier();
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(dt2.getDeviceTier(), 'remote-with-stand');
  assert.equal(dt2.canUseChatSearch(), true);
  assert.equal(countVisible(env2.elMap), hiddenIds.length);
  assert.equal(env2.elMap.get('sidebar').hidden, false, 'remote-with-stand must restore #sidebar');
  assert.equal(env2.elMap.get('sidebar-toggle').hidden, false, 'remote-with-stand must restore #sidebar-toggle');

  // 3. Mobile + remote prompt -> mobile: ALL hidden feature buttons count = 0, search-btn visible, #sidebar unaffected by deviceTier
  const env3 = setupBrowserEnv({
    hostname: 'app.stand.ai',
    protocol: 'https:',
    mobile: true,
    lnaState: 'prompt',
    fetchHandler: async () => ({ ok: true, json: async () => ({}) }),
  });
  const dt3 = await import(`../../src/main/resources/web/js/deviceTier.js?t=${Date.now()}-dt3`);
  dt3.initDeviceTier();
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(dt3.getDeviceTier(), 'mobile');
  assert.equal(dt3.canUseChatSearch(), true);
  assert.equal(env3.elMap.get('search-btn').hidden, false, 'mobile must keep #search-btn visible');
  assert.equal(countVisible(env3.elMap), 0, 'mobile must have 0 visible hidden-feature buttons');
  assert.equal(env3.elMap.get('sidebar').hidden, false, 'mobile #sidebar must remain unaffected by deviceTier');
  assert.equal(env3.classSet.has('nf-tier-mobile'), true);

  // 4. Local origin -> local, all buttons & sidebar visible
  const env4 = setupBrowserEnv({
    hostname: '127.0.0.1',
    protocol: 'http:',
    mobile: false,
    lnaState: 'prompt',
    fetchHandler: async () => ({ ok: true, json: async () => ({}) }),
  });
  const dt4 = await import(`../../src/main/resources/web/js/deviceTier.js?t=${Date.now()}-dt4`);
  dt4.initDeviceTier();
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(dt4.getDeviceTier(), 'local');
  assert.equal(dt4.canUseChatSearch(), true);
  assert.equal(countVisible(env4.elMap), hiddenIds.length);
  assert.equal(env4.elMap.get('sidebar').hidden, false, 'local must restore #sidebar');
  assert.equal(env4.elMap.get('sidebar-toggle').hidden, false, 'local must restore #sidebar-toggle');

  // 5. Negative control: must NOT regress to "收起 + 展开完整功能" card or nf-explorer-expanded,
  //    and remote-lite must hide #sidebar & sidebar col-resizer without hiding them in full tiers
  const deviceTierSrc = readFileSync(join(ROOT, 'src/main/resources/web/js/deviceTier.js'), 'utf8');
  const splitCssSrc = readFileSync(join(ROOT, 'src/main/resources/web/css/split.css'), 'utf8');
  assert.ok(!deviceTierSrc.includes('nf-remote-explorer-card'), 'must not contain nf-remote-explorer-card');
  assert.ok(!deviceTierSrc.includes('展开完整功能'), 'must not contain 展开完整功能');
  assert.ok(!deviceTierSrc.includes('manualExplorerExpanded'), 'must not contain manualExplorerExpanded');
  assert.ok(!splitCssSrc.includes('nf-explorer-expanded'), 'split.css must not use nf-explorer-expanded');
  assert.ok(!splitCssSrc.includes('nf-remote-explorer-card'), 'split.css must not style nf-remote-explorer-card');
  assert.ok(!splitCssSrc.includes('html.nf-tier-remote-lite #sidebar'), 'split.css must not hide #sidebar in remote-lite');
  assert.ok(!splitCssSrc.includes('html.nf-tier-remote-lite .col-resizer[data-left="sidebar"]'), 'split.css must not hide sidebar resizer in remote-lite');
  assert.ok(splitCssSrc.includes('html.nf-tier-remote-lite #files-btn'), 'split.css must hide #files-btn in remote-lite');
  assert.ok(!splitCssSrc.includes('html.nf-tier-local #sidebar'), 'negative control: must not hide #sidebar in local tier');
  assert.ok(!splitCssSrc.includes('html.nf-tier-remote-stand #sidebar'), 'negative control: must not hide #sidebar in remote-with-stand tier');

  // 6. Desktop panel toggle buttons hidden via CSS, col-resizer dblclick toggle, and no avatar flip
  const baseCssSrc = readFileSync(join(ROOT, 'src/main/resources/web/css/base.css'), 'utf8');
  const friendsCssSrc = readFileSync(join(ROOT, 'src/main/resources/web/css/friends.css'), 'utf8');
  assert.ok(baseCssSrc.includes('body:not(.mobile-layer) #sidebar-toggle'), 'base.css must hide #sidebar-toggle on desktop');
  assert.ok(baseCssSrc.includes('body:not(.mobile-layer) #canvas-toggle-btn'), 'base.css must hide #canvas-toggle-btn on desktop');
  assert.ok(friendsCssSrc.includes('#main.fm-social-main .header-right #bot-topbar-pill'), 'friends.css must isolate #bot-topbar-pill');
  assert.ok(!friendsCssSrc.includes('nf-avatar-flip'), 'friends.css must not contain nf-avatar-flip animation');
});
