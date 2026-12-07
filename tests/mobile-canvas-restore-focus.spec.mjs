// mobile-canvas-restore-focus.spec.mjs — 手机端「恢复/加载不抢焦点」隔离夹具
// （作者令 09:18：手机只有一个窗口；首次恢复很多 Canvas 标签只懒加载当前显示的
//  第一个标签；恢复与内容加载完成都不得自动跳 Canvas；只有用户主动 Pop / 点收藏
//  这类明确打开行为可以跳）。
//
// 夹具性质 = **隔离手机浏览器**：静态文件直出 src/main/resources/web，/api 与 /ws
// 全部 mock（routeWebSocket），零后端、零真实实例、不影响运行中的宿主实例。
// 网络面（应答延迟 / 完成乱序 / 重连）由夹具自己控制 —— 这是本批要复现的变量。
//
// 判据（改前必红 / 改后必绿）：
//   A1 初载：存档里多张卡，只有**当前显示的那一张**被取内容（WS pop.readFile 只
//      一条），其余标签留在索引壳（不取数、不渲染）。
//   A2 恢复：存档晚到（服务端腿，慢网 4.2s，越过启动抑制窗）不跳 canvas 页。
//   A3 乱序：多张后台标签的内容乱序返回，活动卡始终 = 当前显示的第一张
//      （后台返回不得反复抢激活）。
//   A4 主动打开：用户点 Pop / 收藏（openWorkspaceItem 空内容 + absPath 腿）必须
//      **真的跳到** canvas 页。
//   A5 切回聊天：用户回聊天根之后，迟到的恢复帧不得再把页面抢回 canvas。
//   A6 重连：socket 断→自动重连→对端 canvasTabsChanged 帧（他端换签）不跳页。
//
// 运行（自足，不需要实例）：
//   node node_modules/@playwright/test/cli.js test tests/mobile-canvas-restore-focus.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'restore-focus-root';
const TEST_DEVICE_ID = 'test-mobile-dev';
// key('canvas_tabs')：branding.js deviceKey() = `${brand.lowerName}_${suffix}::${deviceId}`。
const TABS_KEY = `stand_canvas_tabs::${TEST_DEVICE_ID}`;

/** 存档中的卡：第一张 = 「当前显示的第一张」，其余 = 后台卡。
 *  itemType 故意混型（md / 图 / pdf / html / txt）：改前只有 md/txt 走懒加载，
 *  其余类型在恢复时整批取数 —— 正是 A1/A3 的失效面。 */
const DOCS = [
  { path: '/e2e/alpha.md', title: 'Alpha', itemType: 'markdown', body: '# Alpha\n\nalpha body' },
  { path: '/e2e/beta.md', title: 'Beta', itemType: 'markdown', body: '# Beta\n\nbeta body' },
  { path: '/e2e/gamma.png', title: 'Gamma', itemType: 'image', body: '' },
  { path: '/e2e/delta.pdf', title: 'Delta', itemType: 'pdf', body: '' },
  { path: '/e2e/epsilon.html', title: 'Epsilon', itemType: 'html', body: '<p>eps</p>' },
  { path: '/e2e/zeta.txt', title: 'Zeta', itemType: 'text', body: 'zeta body' },
];
const byPath = new Map(DOCS.map((d) => [d.path, d]));

/** 存档（activePath = 激活签；null = 存档不带激活签 —— 旧存档/激活签已关的真实形态）。 */
function archive(activePath) {
  const data = {
    v: 2,
    tabs: DOCS.map((d) => ({
      id: `file:${d.path}`, title: d.title, type: d.itemType,
      absPath: d.path, pinned: true, closable: true,
    })),
  };
  if (activePath) data.activeTabId = `file:${activePath}`;
  return data;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** 一次 boot 的可观测面（夹具侧记录 = 证据本体）。 */
function newRecord() {
  return {
    readFiles: [],        // {path, at}
    sockets: 0,           // 建连次数（重连判据）
    frames: [],           // 夹具发出的帧 type
    pageErrors: [],
  };
}

/**
 * 起夹具。opts:
 *   localArchive        —— localStorage 存档（null = 无本地存档）
 *   serverArchive       —— /api/canvas-tabs GET 应答（null = 404）
 *   serverDelayMs       —— 该 GET 的应答延迟（模拟慢网；>3000 = 越过启动抑制窗）
 *   readFileDelay(path) —— pop.readFile 应答延迟（控制完成顺序）
 */
async function bootApp(page, opts = {}) {
  const rec = newRecord();
  const opt = {
    localArchive: null, serverArchive: null, serverDelayMs: 0,
    readFileDelay: () => 120,
    ...opts,
  };

  await page.addInitScript(({ key, local }) => {
    localStorage.setItem('stand_token', 'e2e-token');
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('stand_locale', 'zh-CN');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    if (local) localStorage.setItem(key, JSON.stringify(local));
    else localStorage.removeItem(key);
  }, { key: TABS_KEY, local: opt.localArchive });

  // 页面侧记录：导航事件（跳页判据的唯一读面 = 真实导航广播）。
  await page.addInitScript(() => {
    window.__nfNavLog = [];
    document.addEventListener('nf:mobile-nav', (e) => {
      const d = e.detail || {};
      window.__nfNavLog.push({ t: Date.now(), action: d.action || '', top: d.top || '', stack: d.stack || [] });
    });
  });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/canvas-tabs') {
      if (!opt.serverArchive) return route.fulfill({ status: 404, contentType: 'application/json', body: '{}' });
      const body = JSON.stringify(opt.serverArchive);
      if (opt.serverDelayMs > 0) {
        return setTimeout(() => { try { route.fulfill({ status: 200, contentType: 'application/json', body }); } catch { /* 已关 */ } }, opt.serverDelayMs);
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body });
    }
    if (p === '/agents/Nebula/agent.json') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    if (p.startsWith('/api/')) {
      if (p === '/api/neblink/status') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ loggedIn: true, enrollIsolated: true, device: { id: TEST_DEVICE_ID, name: 'TestMobile' } }) });
      }
      if (p === '/api/sessions') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  /** 已建连的 mock 服务端（重连后会有多枚；帧发送走最近一枚）。 */
  const servers = [];
  await page.routeWebSocket(/\/ws/, (ws) => {
    rec.sockets++;
    servers.push(ws);
    const sendConfig = () => {
      ws.send(JSON.stringify({
        type: 'serverConfig', deviceId: TEST_DEVICE_ID, version: '0.0.0-test',
        thinking: { mode: 'off' }, workSchedule: { enabled: false, segments: [] },
        freezeState: { enabled: false, frozen: false }, stt: { sttConfigured: false }, mcpServers: [],
      }));
      ws.send(JSON.stringify({
        type: 'configData', config: '{}', configured: true, onboarding: 'done',
      }));
    };
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      folders: [], activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
      else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], hasMore: false, offset: 0 }));
      } else if (msg.type === 'pop.readFile') {
        const path = msg.path;
        rec.readFiles.push({ path, at: Date.now() });
        const doc = byPath.get(path);
        const delay = opt.readFileDelay(path, rec.readFiles.length);
        setTimeout(() => {
          const frame = {
            type: 'fileContent',
            requestId: msg.requestId,
            path,
            absPath: doc ? doc.path : path,
            fileName: doc ? doc.title : String(path).split('/').pop(),
            itemType: doc ? doc.itemType : 'code',
            content: doc ? doc.body : '',
            size: doc ? doc.body.length : 0,
            mtimeMs: 1700000000000,
          };
          try { ws.send(JSON.stringify(frame)); } catch { /* 已断 */ }
        }, delay);
      }
    });
  });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });

  const api = {
    rec,
    /** 往最近一枚 socket 推一帧（他端同步 / 服务端存档变化）。 */
    pushFrame(obj) {
      const ws = servers[servers.length - 1];
      if (!ws) throw new Error('no mock socket');
      rec.frames.push(obj.type);
      ws.send(JSON.stringify(obj));
    },
    /** 断线（客户端自动重连；重连后 routeWebSocket 会再次收到连接）。 */
    dropSocket() {
      const ws = servers[servers.length - 1];
      if (ws) ws.close();
    },
    socketCount: () => rec.sockets,
  };
  return api;
}

/** 手机层在位 + 导航栈读数。 */
async function navSnapshot(page) {
  return page.evaluate(() => {
    const nav = window.__nfMobileNav ? window.__nfMobileNav : null;
    return {
      mobile: document.body.classList.contains('mobile-layer'),
      top: nav ? nav.top : null,
      stack: nav ? nav.stack : null,
      log: (window.__nfNavLog || []).slice(),
      layerEvents: (window.__nfMobileLayerEvents || []).slice(),
    };
  });
}

/** canvas 区模型读数：活动卡 + 每张卡的内容加载态。 */
async function canvasSnapshot(page) {
  return page.evaluate(async () => {
    const nav = await import('/js/mobile/navController.js');
    const canvas = await import('/js/canvas.js');
    const docs = nav.docTabs().map((d) => d.id);
    const active = nav.activeDocId();
    const states = {};
    for (const id of docs) {
      const el = document.querySelector(`#canvas-tab-bar .canvas-tab[data-tab-id="${id}"]`);
      states[id] = el ? el.dataset.nfLazyState || (el.className || '') : 'no-dom';
    }
    // 内容面读法：容器里是否有渲染内容（不是索引壳的占位）。
    const panes = [...document.querySelectorAll('#canvas-content .canvas-tab-pane')].map((p) => ({
      id: p.dataset.tabId,
      hasContent: p.childElementCount > 0,
      text: (p.textContent || '').slice(0, 24),
    }));
    return { docs, active, states, panes, hasOpenClass: document.body.classList.contains('canvas-open'), isTab: (id) => canvas.hasTab(id) };
  });
}

/** 跳页判据：导航日志里是否出现过 canvas 页成为栈顶。 */
function canvasJumps(nav) {
  return nav.log.filter((e) => e.top === 'canvas');
}

test.use({ viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true, colorScheme: 'dark' });

// 每条用例自带夹具（独立 boot），不设 serial：红基线要一次读全六条读数。
test.describe.configure({ mode: 'default', timeout: 90000 });

test('A1 初载：多卡存档只取当前显示的第一张，且不跳 canvas 页', async ({ page }) => {
  const app = await bootApp(page, {
    localArchive: archive('/e2e/alpha.md'),
    serverArchive: null,
    readFileDelay: () => 200,
  });
  // 越过启动抑制窗（3000ms）—— 改前此后任何 setActiveTab 都会把页面拽到 canvas。
  await sleep(4200);

  const nav = await navSnapshot(page);
  const canvas = await canvasSnapshot(page);
  const readPaths = app.rec.readFiles.map((r) => r.path);

  // 证据（红时不吞读数）
  console.log('[A1] readFiles=', JSON.stringify(readPaths));
  console.log('[A1] nav.top=', nav.top, 'jumps=', JSON.stringify(canvasJumps(nav)));
  console.log('[A1] docs=', JSON.stringify(canvas.docs), 'active=', canvas.active);
  console.log('[A1] panes=', JSON.stringify(canvas.panes));

  // A1①：只有当前显示的那一张被取内容。
  expect(readPaths, '初载只应取当前显示标签的内容').toEqual(['/e2e/alpha.md']);
  // A1②：页面停在聊天根，恢复不得跳 canvas。
  expect(nav.top, '恢复不得自动跳 canvas 页').toBe('chat');
  expect(canvasJumps(nav), '恢复不得产生 canvas 跳页').toEqual([]);
  // A1③：活动卡 = 存档里的激活签（第一张），后台卡不得抢走它。
  expect(canvas.active, '活动卡应保持为当前显示的第一张').toBe('file:/e2e/alpha.md');
  // A1④：其余标签仍在索引壳（未取数 ⇒ 未进入渲染态）。
  expect(canvas.docs.length, '六张卡都应恢复为标签').toBe(DOCS.length);
});

test('A2 慢网恢复：服务端存档晚到（越过启动抑制窗）不跳页', async ({ page }) => {
  const app = await bootApp(page, {
    localArchive: null,
    serverArchive: archive('/e2e/alpha.md'),
    serverDelayMs: 4200,
    readFileDelay: () => 200,
  });
  await sleep(5600);

  const nav = await navSnapshot(page);
  const canvas = await canvasSnapshot(page);
  console.log('[A2] sockets=', app.socketCount(), 'readFiles=', JSON.stringify(app.rec.readFiles.map((r) => r.path)));
  console.log('[A2] nav.top=', nav.top, 'jumps=', JSON.stringify(canvasJumps(nav)));

  expect(canvasJumps(nav), '服务端恢复腿不得跳 canvas 页').toEqual([]);
  expect(nav.top, '慢网恢复后仍停在聊天根').toBe('chat');
  expect(canvas.docs.length, '服务端存档的卡都应恢复').toBe(DOCS.length);
});

test('A3 完成乱序：后台标签内容乱序返回不抢活动卡', async ({ page }) => {
  // 故意不给激活签（旧存档/激活签已关的真实形态）：改前这条腿让每一份后台应答
  // 都走 openTab 的 else 分支 setActiveTab —— 后到的赢，反复抢焦点。
  const app = await bootApp(page, {
    localArchive: archive(null),
    serverArchive: null,
    // 乱序：gamma 后到，delta 先到，epsilon 居中。
    readFileDelay: (path) => ({ '/e2e/gamma.png': 900, '/e2e/delta.pdf': 150, '/e2e/epsilon.html': 500 }[path] || 120),
  });

  const samples = [];
  for (let i = 0; i < 18; i++) {
    const s = await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      return nav.activeDocId();
    });
    samples.push(s);
    await sleep(120);
  }
  const nav = await navSnapshot(page);
  const distinct = [...new Set(samples.filter(Boolean))];

  console.log('[A3] readFiles=', JSON.stringify(app.rec.readFiles.map((r) => r.path)));
  console.log('[A3] activeSamples(uniq)=', JSON.stringify(distinct));
  console.log('[A3] nav.top=', nav.top, 'jumps=', JSON.stringify(canvasJumps(nav)));

  // A3①：活动卡只在「当前显示的第一张」上 —— 后台应答一份都不许改它。
  expect(distinct, '后台标签内容返回不得改活动卡').toEqual(['file:/e2e/alpha.md']);
  // A3②：乱序完成也不跳页。
  expect(canvasJumps(nav), '后台完成不得跳 canvas 页').toEqual([]);
  expect(nav.top).toBe('chat');
});

test('A4 主动打开：Pop / 收藏（空内容 + absPath）必须跳到 canvas 页', async ({ page }) => {
  await bootApp(page, {
    localArchive: archive('/e2e/alpha.md'),
    serverArchive: null,
    readFileDelay: () => 150,
  });
  await sleep(600);
  // 用户主动点 Pop 卡 / 收藏条目 = openWorkspaceItem 的空内容 + absPath 腿。
  await page.evaluate(async () => {
    const canvas = await import('/js/canvas.js');
    await canvas.openWorkspaceItem({
      id: 'file:/e2e/pop.md', itemType: '', title: 'Pop', content: '', absPath: '/e2e/pop.md',
    });
  });
  await sleep(900);

  const nav = await navSnapshot(page);
  console.log('[A4] nav.top=', nav.top, 'stack=', JSON.stringify(nav.stack));
  expect(nav.top, '用户主动打开必须跳 canvas 页').toBe('canvas');
});

test('A5 切回聊天后，迟到的恢复不得把页面抢回 canvas', async ({ page }) => {
  const app = await bootApp(page, {
    localArchive: null,
    serverArchive: archive('/e2e/alpha.md'),
    serverDelayMs: 4200,
    readFileDelay: () => 150,
  });
  await page.waitForFunction(() => !!window.__nfMobileNav, null, { timeout: 15000 });
  // 用户主动开一张卡（允许跳页）→ 用户再回聊天根。
  await page.evaluate(async () => {
    const canvas = await import('/js/canvas.js');
    await canvas.openWorkspaceItem({
      id: 'file:/e2e/pop.md', itemType: '', title: 'Pop', content: '', absPath: '/e2e/pop.md',
    });
  });
  await sleep(700);
  await page.locator('#mobile-dock .dock-key[data-dock="chat"]').click();
  await sleep(300);
  const before = await navSnapshot(page);
  // 等服务端恢复腿（4200ms）落到页面上。
  await sleep(4200);
  const after = await navSnapshot(page);
  console.log('[A5] before.top=', before.top, 'after.top=', after.top, 'readFiles=', JSON.stringify(app.rec.readFiles.map((r) => r.path)));

  expect(before.top, '用户回聊天根应生效').toBe('chat');
  expect(after.top, '迟到的恢复不得抢回 canvas 页').toBe('chat');
});

test('A6 重连：socket 重连 + 他端换签帧不跳页', async ({ page }) => {
  const app = await bootApp(page, {
    localArchive: archive('/e2e/alpha.md'),
    serverArchive: null,
    readFileDelay: () => 150,
  });
  await sleep(800);
  const before = app.socketCount();
  app.dropSocket();
  // 客户端自动重连（指数退避首拍）—— 等第二枚 socket。
  await expect.poll(() => app.socketCount(), { timeout: 20000 }).toBeGreaterThan(before);
  await sleep(600);
  // 对端把激活签换成 beta（他端换签）—— 断线重连后服务端存档帧的真实形态。
  app.pushFrame({
    type: 'canvasTabsChanged',
    writeVersion: 7,
    v: 2,
    tabs: archive('/e2e/beta.md').tabs,
    activeTabId: 'file:/e2e/beta.md',
  });
  await sleep(900);

  const nav = await navSnapshot(page);
  const canvas = await canvasSnapshot(page);
  console.log('[A6] sockets=', app.socketCount(), 'nav.top=', nav.top, 'jumps=', JSON.stringify(canvasJumps(nav)), 'active=', canvas.active);

  expect(canvasJumps(nav), '重连帧不得跳 canvas 页').toEqual([]);
  expect(nav.top, '重连后仍停在聊天根').toBe('chat');
  // 跨端换签跟随是既有特性（本批不改语义）—— 只钉它不得顺带拽页。
  expect(['file:/e2e/alpha.md', 'file:/e2e/beta.md']).toContain(canvas.active);
});

test('A7 多标签并发乱序：连续切卡触发多张懒加载，后到者不抢活动卡、回聊天后完成不抢页', async ({ page }) => {
  const app = await bootApp(page, {
    localArchive: archive('/e2e/alpha.md'),
    serverArchive: null,
    readFileDelay: (path) => ({
      '/e2e/alpha.md': 80,
      '/e2e/gamma.png': 1100,
      '/e2e/delta.pdf': 600,
      '/e2e/beta.md': 150,
      '/e2e/epsilon.html': 900,
    }[path] || 120),
  });
  await sleep(400);

  // 连续切换三个未加载标签：gamma(1100ms) → delta(600ms) → beta(150ms)，形成并发乱序完成
  await page.evaluate(async () => {
    const canvas = await import('/js/canvas.js');
    canvas.setActiveTab('file:/e2e/gamma.png');
    canvas.setActiveTab('file:/e2e/delta.pdf');
    canvas.setActiveTab('file:/e2e/beta.md');
  });

  // 采样 1.5s，确认 beta 完成后，delta(600ms) 与 gamma(1100ms) 晚到都不会抢走焦点
  const samples = [];
  for (let i = 0; i < 12; i++) {
    const cur = await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      return nav.activeDocId();
    });
    samples.push(cur);
    await sleep(130);
  }
  const uniq = [...new Set(samples.filter(Boolean))];
  expect(uniq, '后到的 delta/gamma 不得抢走 beta 焦点').toEqual(['file:/e2e/beta.md']);

  // 再触发 epsilon(900ms) 后立刻切回 chat，等其加载完成也不得把页面抢回 canvas
  await page.evaluate(async () => {
    const canvas = await import('/js/canvas.js');
    canvas.setActiveTab('file:/e2e/epsilon.html');
  });
  await sleep(100);
  await page.locator('#mobile-dock .dock-key[data-dock="chat"]').click();
  await sleep(1100);

  const nav = await navSnapshot(page);
  const canvas = await canvasSnapshot(page);
  console.log('[A7] readFiles=', JSON.stringify(app.rec.readFiles.map((r) => r.path)), 'nav.top=', nav.top, 'active=', canvas.active);
  expect(nav.top, '切回聊天后后台加载完成不得抢回 canvas').toBe('chat');
  expect(canvas.active, '当前选中标签应保持在 epsilon').toBe('file:/e2e/epsilon.html');
});

test('A8 写席失权草稿 + 服务端权威快照：不触发 pending-replay 跳页、仅读服务端第一签、不丢草稿正文', async ({ page }) => {
  const draftSlot = 'stand_canvas_seat_draft::${TEST_DEVICE_ID}:tab-draft-a8';
  const draftRecord = {
    v: 2,
    at: Date.now(),
    tabs: archive('/e2e/beta.md').tabs,
    activeTabId: 'file:/e2e/beta.md',
    buffers: [
      { id: 'file:/e2e/beta.md', absPath: '/e2e/beta.md', text: '# Beta\n\nunsaved-mobile-draft', truncated: false },
    ],
  };
  await page.addInitScript(({ slot, rec }) => {
    sessionStorage.setItem('stand_canvas_draft_tab', 'tab-draft-a8');
    localStorage.setItem(slot, JSON.stringify(rec));
  }, { slot: draftSlot, rec: draftRecord });

  const app = await bootApp(page, {
    localArchive: archive('/e2e/beta.md'),
    serverArchive: archive('/e2e/epsilon.html'),
    readFileDelay: () => 120,
  });
  await sleep(1200);

  const nav = await navSnapshot(page);
  const canvas = await canvasSnapshot(page);
  const readPaths = app.rec.readFiles.map((r) => r.path);
  const keptDraft = await page.evaluate((slot) => localStorage.getItem(slot), draftSlot);

  console.log('[A8] readFiles=', JSON.stringify(readPaths), 'nav.top=', nav.top, 'active=', canvas.active, 'keptDraft=', Boolean(keptDraft));
  expect(nav.top, '草稿恢复不得抢跳 canvas').toBe('chat');
  expect(canvasJumps(nav), '不得产生 pending-replay canvas 跳页').toEqual([]);
  expect(readPaths, '恢复期仅应读取最终应显示的第一签 epsilon.html').toEqual(['/e2e/epsilon.html']);
  expect(canvas.active, '活动签应收敛到服务端权威 epsilon.html').toBe('file:/e2e/epsilon.html');
  expect(keptDraft, '未落回编辑器的脏草稿不得被静默清空').toBeTruthy();
  expect(JSON.parse(keptDraft).buffers[0].text).toContain('unsaved-mobile-draft');
});

test('A9 到达顺序反转 + 慢服务端回调：草稿早到不抢先读签、服务端晚到后仍只读一签', async ({ page }) => {
  const draftSlot = 'stand_canvas_seat_draft::${TEST_DEVICE_ID}:tab-draft-a9';
  const draftRecord = {
    v: 2,
    at: Date.now(),
    tabs: archive('/e2e/beta.md').tabs,
    activeTabId: 'file:/e2e/beta.md',
  };
  await page.addInitScript(({ slot, rec }) => {
    sessionStorage.setItem('stand_canvas_draft_tab', 'tab-draft-a9');
    localStorage.setItem(slot, JSON.stringify(rec));
  }, { slot: draftSlot, rec: draftRecord });

  const app = await bootApp(page, {
    localArchive: archive('/e2e/alpha.md'),
    serverArchive: archive('/e2e/epsilon.html'),
    serverDelayMs: 1600,
    readFileDelay: () => 100,
  });
  // 在慢服务端返回前主动触发一次 restoreOwnSeatDraft（模拟草稿先到）
  await page.evaluate(async () => {
    const canvas = await import('/js/canvas.js');
    void canvas.restoreOwnSeatDraft();
  });
  await sleep(2200);

  const nav = await navSnapshot(page);
  const canvas = await canvasSnapshot(page);
  const readPaths = app.rec.readFiles.map((r) => r.path);

  console.log('[A9] readFiles=', JSON.stringify(readPaths), 'nav.top=', nav.top, 'active=', canvas.active);
  expect(nav.top).toBe('chat');
  expect(canvasJumps(nav)).toEqual([]);
  expect(readPaths, '慢回调与草稿早到均不得各读一签').toEqual(['/e2e/epsilon.html']);
  expect(canvas.active).toBe('file:/e2e/epsilon.html');
});

test('A10 无服务端快照时本地+草稿兜底恢复不跳页、仅读一签，且后续主动 Pop 仍正常跳 Canvas', async ({ page }) => {
  const draftSlot = 'stand_canvas_seat_draft::${TEST_DEVICE_ID}:tab-draft-a10';
  const draftRecord = {
    v: 2,
    at: Date.now(),
    tabs: archive('/e2e/beta.md').tabs,
    activeTabId: 'file:/e2e/beta.md',
  };
  await page.addInitScript(({ slot, rec }) => {
    sessionStorage.setItem('stand_canvas_draft_tab', 'tab-draft-a10');
    localStorage.setItem(slot, JSON.stringify(rec));
  }, { slot: draftSlot, rec: draftRecord });

  const app = await bootApp(page, {
    localArchive: archive('/e2e/alpha.md'),
    serverArchive: null,
    readFileDelay: () => 100,
  });
  await sleep(900);

  const navBefore = await navSnapshot(page);
  const canvasBefore = await canvasSnapshot(page);
  const readPaths = app.rec.readFiles.map((r) => r.path);
  expect(navBefore.top).toBe('chat');
  expect(canvasJumps(navBefore)).toEqual([]);
  expect(readPaths).toEqual(['/e2e/alpha.md']);
  expect(canvasBefore.active).toBe('file:/e2e/alpha.md');

  // 恢复后主动 Pop 仍必须能跳 canvas（未全局禁用用户意图）
  await page.evaluate(async () => {
    const canvas = await import('/js/canvas.js');
    await canvas.openWorkspaceItem({
      id: 'file:/e2e/pop.md', itemType: '', title: 'Pop', content: '', absPath: '/e2e/pop.md',
    });
  });
  await sleep(600);
  const navAfter = await navSnapshot(page);
  expect(navAfter.top).toBe('canvas');
});
