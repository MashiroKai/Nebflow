// canvas-tab-tombstone-revive.spec.mjs — #910 追补批验收（作者报障 2026-10-27
// 11:27「现在标签页还是老是会加载我已经关闭的」）
//
// 根因（复现+归档取证 ~/.stand/canvas_tabs.json：43 墓碑全部 reopenedAt >
// closedAt，2026-10-27 11:19-11:21 每 4-5s 一发的自动重开把墓碑翻惰性）：
// 恢复/投影路径（localStorage 缓存腿 / readFile 恢复管线）能把带生效墓碑的
// id 送进 openTab，而 openTab 无差别落 reopened 账 —— 服务端 merge 以
// reopenedAt > closedAt 翻惰性墓碑，一次自动复活 = 永久复活。
//
// 本 spec 钉任务书三条（前端恢复腿半边；服务端持久层半边在
// nebflow.core.CanvasTabTombstoneSpec 追补两测）：
//   ① 关闭→重载不复活：缓存带墓碑账（新 persistTabs 形态）→ 恢复过滤，
//      页签不开、readFile 不发、reopened 账不落（墓碑绝不被翻惰性）；
//   ② 关闭→对端广播同页签不复活（前端面）：陈旧缓存（老形态无账）先恢复
//      → 服务端 GET 迟到墓碑清扫压掉；全程零 reopened 账、缓存收敛干净；
//   ③ 显式重开才清墓碑（作者裁定「找少的那个认吧」的另一半）：用户显式
//      打开照落 reopened 账 —— 原语义不回退，重开态跨重载不丢。
//
// 运行：npx playwright test tests/canvas-tab-tombstone-revive.spec.mjs
// （自足 mock：静态服务 web/ 真源 + WS mock + /api/canvas-tabs GET/PUT 捕获）

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8233);
const BASE = `http://127.0.0.1:${PORT}`;

const CLOSED = '/tmp/tomb/已关闭报告.md';
const KEEPER = '/tmp/tomb/保留.md';
const CLOSED_ID = `file:${CLOSED}`;
const KEEPER_ID = `file:${KEEPER}`;
const T0 = 1793045060000; // 关闭时刻（过去）
const TOMB = { id: CLOSED_ID, closedAt: T0, dev: 'Win32' };

const MD = (n) => `# doc\n\n${Array.from({ length: n }, (_, i) => `L${i}: body`).join('\n')}\n`;
const tabOf = (id, absPath) => ({ id, title: absPath.split('/').pop(), type: 'markdown', absPath, pinned: true, closable: true });

// ── 静态服务（serve 真实 web/ 前端源码树）──
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2',
};
const server = createServer((req, res) => {
  let p = decodeURIComponent(new URL(req.url, BASE).pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(body);
  } catch {
    if (!res.headersSent) { res.writeHead(404); res.end('not found'); }
  }
});
test.beforeAll(async () => { await new Promise((r) => server.listen(PORT, '127.0.0.1', r)); });
test.afterAll(async () => { await new Promise((r) => server.close(r)); });

/**
 * Boot: 真源 web 树 + WS mock（应答 pop.readFile）+ /api/canvas-tabs GET/PUT。
 * lsSeed = 开页前写入两个 flavor localStorage 的 v2 标签缓存（addInitScript
 * 播种——先于一切页面 JS，无首载异步流覆盖竞态）；serverArchive = GET 应答
 * （测内可变，模拟服务端 merge 演进）；getDelayMs 给 GET 加延迟（钉「先恢复、
 * 后到墓碑」的清扫时序）；putBodies 捕获全部 PUT 载荷。
 */
async function bootPage(browser, { serverArchive, getDelayMs = 0, files = {}, lsSeed = null, instrumentResize = false, viewport = { width: 1440, height: 960 }, readDelayMs = 0, controlledPath = null, flightTimeoutMs = null } = {}) {
  const ctx = await browser.newContext({ viewport });
  await ctx.addInitScript(({ seed }) => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    if (!sessionStorage.getItem('test-seeded')) {
      for (const k of ['nebflow_canvas_tabs', 'neblink_canvas_tabs']) {
        if (seed) localStorage.setItem(k, JSON.stringify(seed));
        else localStorage.removeItem(k);
      }
      sessionStorage.setItem('test-seeded', '1');
    }
  }, { seed: lsSeed });
  if (flightTimeoutMs !== null) await ctx.addInitScript(timeout => {
    const native = window.setTimeout;
    window.setTimeout = (fn, ms, ...args) => native(fn, ms === 30000 ? timeout : ms, ...args);
  }, flightTimeoutMs);
  if (instrumentResize) await ctx.addInitScript(() => {
    const Native = window.ResizeObserver;
    window.__scrollObservers = [];
    window.ResizeObserver = class extends Native {
      observe(el, options) {
        if (el.classList?.contains('canvas-md-scroll')) window.__scrollObservers.push(this);
        return super.observe(el, options);
      }
      disconnect() { this.disconnected = true; return super.disconnect(); }
    };
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  const putBodies = [];
  await page.route('**/api/**', (r) => {
    const url = new URL(r.request().url());
    if (url.pathname === '/api/canvas-tabs') {
      if (r.request().method() === 'GET') {
        setTimeout(() => r.fulfill({ json: serverArchive }), getDelayMs);
        return;
      }
      if (r.request().method() === 'PUT') {
        try { putBodies.push(r.request().postDataJSON()); } catch { /* ignore */ }
        r.fulfill({ json: { ok: true } });
        return;
      }
    }
    r.fulfill({ json: {} });
  });
  await installTicketMock(page);
  const wsFrames = [];
  const releases = [];
  let socket;
  await page.routeWebSocket(/\/ws/, (ws) => {
    socket = ws;
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      wsFrames.push(m);
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      if (m.type === 'listDir') ws.send(JSON.stringify({ type: 'dirListing', path: m.path, entries: [{ name: '/tmp/tomb/已关闭报告.md', type: 'file' }] }));
      if ((m.type === 'pop.readFile' || m.type === 'readFile') && files[m.path] !== undefined) {
        const f = files[m.path][m.type] || files[m.path];
        const respond = () => ws.send(JSON.stringify({
          type: 'fileContent', path: m.path, absPath: m.path, ...(m.requestId ? { requestId: m.requestId } : {}),
          ...(f.error ? { error: f.error } : {}),
          ...(f.content !== undefined ? { content: f.content } : {}),
          itemType: f.itemType || 'markdown', fileName: m.path.split('/').pop(),
          size: f.size ?? (f.content ? f.content.length : 0),
        }));
        if (m.path === controlledPath) releases.push(respond);
        else setTimeout(respond, readDelayMs);
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
  return { ctx, page, errors, wsFrames, putBodies, releases, sendFrame: frame => socket.send(JSON.stringify(frame)) };
}

const esc = (id) => String(id).replace(/\\/g, '\\\\').replace(/"/g, '\\"'); // Node 侧无 CSS.escape
const paneSel = (id) => `.canvas-tab-pane[data-tab-id="${esc(id)}"]`;
const reopenedFor = (putBodies, id) => (putBodies || []).some((b) => Array.isArray(b?.reopened) && b.reopened.some((r) => r?.id === id));
const putTabsContain = (putBodies, id) => (putBodies || []).some((b) => Array.isArray(b?.tabs) && b.tabs.some((t) => t?.id === id));

test('no saved archive keeps existing default without page errors', async ({ browser }) => {
  const { ctx, page, errors } = await bootPage(browser, { serverArchive: null });
  const restored = await page.evaluate(async () => (await import('/js/canvas.js')).restoreTabs());
  expect(restored).toBe(false);
  expect(errors).toEqual([]);
  await ctx.close();
});

test('archive without active selection defaults to first file', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)] };
  const { ctx, page, wsFrames } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files: { [KEEPER]: { content: MD(30) }, [CLOSED]: { content: MD(30) } } });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible({ timeout: 15000 });
  expect(wsFrames.filter(m => m.type === 'pop.readFile').map(m => m.path)).toEqual([KEEPER]);
  await ctx.close();
});

test('progressive restore reads only active file and indexes background', async ({ browser }) => {
  const tabs = [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)];
  const archive = { v: 2, tabs, activeTabId: KEEPER_ID };
  const { ctx, page, wsFrames } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files: { [KEEPER]: { content: MD(30) }, [CLOSED]: { content: MD(30) } } });
  await expect(page.locator(paneSel(KEEPER_ID))).toHaveClass(/\bactive\b/, { timeout: 15000 });
  await expect(page.locator(paneSel(CLOSED_ID))).toHaveCount(1);
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  expect(wsFrames.filter(m => m.type === 'pop.readFile').map(m => m.path)).toEqual([KEEPER]);
  expect(await page.locator(`${paneSel(CLOSED_ID)} .canvas-md-scroll`).count()).toBe(0);
  await ctx.close();
});

test('progressive switch loads previously indexed document exactly once', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID };
  const { ctx, page, wsFrames } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files: { [KEEPER]: { content: MD(30) }, [CLOSED]: { content: MD(30) } } });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  expect(wsFrames.filter(m => m.type === 'pop.readFile' && m.path === CLOSED)).toHaveLength(0);
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), CLOSED_ID);
  await expect(page.locator(`${paneSel(CLOSED_ID)} .canvas-md-scroll`)).toBeVisible();
  expect(wsFrames.filter(m => m.type === 'pop.readFile' && m.path === CLOSED)).toHaveLength(1);
  await ctx.close();
});

test('rapid switch retains each document position and ignores late response', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID };
  const { ctx, page, releases } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, controlledPath: CLOSED, files: { [KEEPER]: { content: '# A CONTENT\n\n' + MD(400) }, [CLOSED]: { content: '# B CONTENT\n\n' + MD(400) } } });
  const a = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
  await expect(a).toBeVisible();
  await a.evaluate(el => { el.dispatchEvent(new WheelEvent('wheel')); el.scrollTop = 600; el.dispatchEvent(new Event('scroll')); });
  await expect.poll(() => page.evaluate(id => JSON.parse(localStorage.getItem(`canvas_scroll:${location.origin}:${id}`) || 'null')?.top, KEEPER_ID)).toBe(600);
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), CLOSED_ID);
  await expect.poll(() => releases.length).toBe(1);
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), KEEPER_ID);
  releases[0]();
  await expect(a).toBeVisible();
  await expect(a).toContainText('A CONTENT');
  await expect(a).not.toContainText('B CONTENT');
  await expect.poll(() => a.evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), CLOSED_ID);
  const b = page.locator(`${paneSel(CLOSED_ID)} .canvas-md-scroll`);
  await expect(b).toBeVisible();
  await expect(b).toContainText('B CONTENT');
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), KEEPER_ID);
  await expect.poll(() => a.evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  await expect(a).not.toContainText('B CONTENT');
  await ctx.close();
});

test('closing and reopening the same file restores its reading position', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files: { [KEEPER]: { content: MD(400) } } });
  const scroll = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
  await expect(scroll).toBeVisible();
  await expect.poll(() => scroll.evaluate(el => el.scrollHeight - el.clientHeight)).toBeGreaterThan(600);
  await scroll.evaluate(el => { el.dispatchEvent(new WheelEvent('wheel')); el.scrollTop = 600; el.dispatchEvent(new Event('scroll')); });
  await expect.poll(() => page.evaluate(id => JSON.parse(localStorage.getItem(`canvas_scroll:${location.origin}:${id}`) || 'null')?.top, KEEPER_ID)).toBe(600);
  await page.evaluate(async ({ id, path }) => {
    const canvas = await import('/js/canvas.js');
    canvas.closeTab(id);
    await canvas.openWorkspaceItem({ id: 'alternate-tab', itemType: 'markdown', title: '保留.md', absPath: path, content: '# doc\n\n' + Array.from({length:400}, (_, i) => `L${i}: body`).join('\n'), pinned: true });
  }, { id: KEEPER_ID, path: KEEPER });
  const reopened = page.locator(`${paneSel('alternate-tab')} .canvas-md-scroll`);
  await expect(reopened).toBeVisible();
  await expect.poll(() => reopened.evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  await ctx.close();
});

test('closing immediately flushes the reading position by file path', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files: { [KEEPER]: { content: MD(400) } } });
  const scroll = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
  await expect(scroll).toBeVisible();
  await expect.poll(() => scroll.evaluate(el => el.scrollHeight - el.clientHeight)).toBeGreaterThan(600);
  await page.evaluate(async ({ id }) => {
    const el = document.querySelector(`[data-tab-id="${id}"] .canvas-md-scroll`);
    el.dispatchEvent(new WheelEvent('wheel'));
    el.scrollTop = 600;
    el.dispatchEvent(new Event('scroll'));
    (await import('/js/canvas.js')).closeTab(id);
  }, { id: KEEPER_ID });
  expect(await page.evaluate(path => JSON.parse(localStorage.getItem(`canvas_scroll_path:${location.origin}:${path}`) || 'null')?.top, KEEPER)).toBe(600);
  await ctx.close();
});

// Gateway contract (static trace, not a device sample): WsFileOpsHandlers.scala
// returns the request path and trimmed request device. Changes to trim require
// updating these tests and the flight ownership rule together.
test('flight rejects mismatched identities and whitespace devices', async ({ browser }) => {
  const { ctx, page } = await bootPage(browser, { serverArchive: null });
  const result = await page.evaluate(async () => {
    const { requestFile, deliverFileRead } = await import('/js/fileReadFlight.js');
    const sent = [], seen = [], warnings = [];
    const warn = console.warn; console.warn = (...args) => warnings.push(args.join(' '));
    const ident = { sessionId: 's', rootPath: '/tmp', device: 'peer' };
    requestFile('readFile', ident, '/tmp/a', 'a', m => seen.push(m.content), id => sent.push(id));
    deliverFileRead({ requestId: sent[0], path: '/tmp/wrong', device: 'peer', content: 'WRONG' });
    deliverFileRead({ requestId: sent[0], path: '/tmp/a', device: 'other', content: 'WRONG' });
    deliverFileRead({ requestId: sent[0], path: '/tmp/a', device: 'peer', content: 'RIGHT' });
    const managed = requestFile('readFile', { ...ident, device: ' peer ' }, '/tmp/b', 'b', () => {}, id => sent.push(id));
    console.warn = warn;
    return { seen, managed, fallback: sent[1], warnings: warnings.length };
  });
  expect(result.seen).toEqual(['RIGHT']);
  expect(result.managed).toBe(false);
  expect(result.fallback).toBeNull();
  expect(result.warnings).toBeGreaterThanOrEqual(3);
  await ctx.close();
});

test('untagged legacy errors reach listeners but not a managed canvas', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page, releases, sendFrame } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, controlledPath: KEEPER, files: { [KEEPER]: { content: '# CURRENT' } } });
  await expect.poll(() => releases.length).toBe(1);
  await page.evaluate(async id => {
    const { requestFile } = await import('/js/fileReadFlight.js');
    requestFile('pop.readFile', {}, '/tmp/tomb/legacy-only.md', 'legacy', () => {}, () => {});
    window.__legacyFrames = [];
    (await import('/js/ws.js')).onMessage('fileContent', m => window.__legacyFrames.push(m));
  });
  sendFrame({ type: 'fileContent', path: '/tmp/tomb/legacy-only.md', error: 'OLD ERROR' });
  await expect(page.locator(paneSel('file:/tmp/tomb/legacy-only.md'))).toHaveCount(0);
  sendFrame({ type: 'fileContent', path: KEEPER, error: 'OLD ERROR' });
  await expect.poll(() => page.evaluate(() => window.__legacyFrames.length)).toBe(2);
  await expect(page.locator(paneSel(KEEPER_ID)).getByRole('button', { name: /重试/ })).toHaveCount(0);
  releases[0]();
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toContainText('CURRENT');
  await ctx.close();
});

test('unknown tokens preserve legacy canvas behavior when no flight exists', async ({ browser }) => {
  const { ctx, page, sendFrame } = await bootPage(browser, { serverArchive: null });
  const path = '/tmp/tomb/unmanaged.md';
  sendFrame({ type: 'fileContent', path, requestId: 'unknown', error: 'legacy failure' });
  await expect(page.locator(paneSel(`file:${path}`))).toContainText('legacy failure');
  await ctx.close();
});

test('wrong token for another flight cannot cross-deliver', async ({ browser }) => {
  const { ctx, page } = await bootPage(browser, { serverArchive: null });
  const seen = await page.evaluate(async () => {
    const { requestFile, deliverFileRead } = await import('/js/fileReadFlight.js');
    const ids = [], seen = [];
    for (const path of ['/tmp/a', '/tmp/b']) requestFile('pop.readFile', {}, path, path, m => seen.push(m.content), id => ids.push(id));
    deliverFileRead({ requestId: ids[1], path: '/tmp/a', content: 'WRONG' });
    deliverFileRead({ requestId: ids[0], path: '/tmp/a', content: 'A' });
    deliverFileRead({ requestId: ids[1], path: '/tmp/b', content: 'B' });
    return seen;
  });
  expect(seen).toEqual(['A', 'B']);
  await ctx.close();
});

test('late legacy error preserves new success during another flight', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page, sendFrame } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files: { [KEEPER]: { content: '# NEW SUCCESS' } } });
  const pane = page.locator(paneSel(KEEPER_ID));
  await expect(pane.locator('.canvas-md-scroll')).toContainText('NEW SUCCESS');
  await page.evaluate(async path => {
    window.__laterSeen = []; window.__laterFlight = [];
    (await import('/js/ws.js')).onMessage('fileContent', m => window.__laterSeen.push(m));
    (await import('/js/fileReadFlight.js')).requestFile('readFile', { sessionId: 's', rootPath: '/tmp' }, path, 'pending', m => window.__laterFlight.push(m), () => {});
  }, KEEPER);
  sendFrame({ type: 'fileContent', path: KEEPER, error: 'OLD ERROR' });
  await expect.poll(() => page.evaluate(() => window.__laterSeen.length)).toBe(1);
  expect(await page.evaluate(() => window.__laterFlight)).toEqual([]);
  await expect(pane.locator('.canvas-md-scroll')).toContainText('NEW SUCCESS');
  await expect(pane).not.toContainText('OLD ERROR');
  await expect(pane.getByRole('button', { name: /重试/ })).toHaveCount(0);
  await ctx.close();
});

test('unknown token same key is broadcast but not delivered or consumed by canvas', async ({ browser }) => {
  const { ctx, page, sendFrame } = await bootPage(browser, { serverArchive: null });
  const path = '/tmp/tomb/unknown-managed.md';
  await page.evaluate(async path => {
    window.__unknownSeen = []; window.__unknownFlight = [];
    (await import('/js/ws.js')).onMessage('fileContent', m => window.__unknownSeen.push(m));
    (await import('/js/fileReadFlight.js')).requestFile('pop.readFile', {}, path, 'pending', m => window.__unknownFlight.push(m), () => {});
  }, path);
  sendFrame({ type: 'fileContent', path, requestId: 'unknown-token', error: 'UNKNOWN ERROR' });
  await expect.poll(() => page.evaluate(() => window.__unknownSeen.length)).toBe(1);
  expect(await page.evaluate(() => window.__unknownFlight)).toEqual([]);
  await expect(page.locator(paneSel(`file:${path}`))).toHaveCount(0);
  await ctx.close();
});

test('whitespace device uses legacy websocket read and canvas path', async ({ browser }) => {
  const { ctx, page, wsFrames, sendFrame } = await bootPage(browser, { serverArchive: null });
  const path = '/tmp/tomb/whitespace-device.md';
  const result = await page.evaluate(async path => {
    const { requestFile } = await import('/js/fileReadFlight.js');
    const { sendWs } = await import('/js/ws.js');
    const warnings = []; const warn = console.warn; console.warn = (...args) => warnings.push(args.join(' '));
    const managed = requestFile('readFile', { sessionId: 's', rootPath: '/tmp', device: ' peer ' }, path, 'x', () => {}, requestId => sendWs({ type: 'readFile', sessionId: 's', rootPath: '/tmp', path, device: ' peer ', ...(requestId ? { requestId } : {}) }));
    console.warn = warn;
    return { managed, warnings };
  }, path);
  expect(result.managed).toBe(false);
  expect(result.warnings.join(' ')).toContain('服务端会 trim');
  await expect.poll(() => wsFrames.some(m => m.path === path)).toBe(true);
  const sent = wsFrames.find(m => m.path === path);
  expect(sent.device).toBe(' peer ');
  expect(sent.requestId).toBeUndefined();
  sendFrame({ type: 'fileContent', path, device: 'peer', content: '# LEGACY REMOTE', itemType: 'markdown', absPath: path });
  const actual = page.locator(paneSel(`file:${path}`)).locator('.canvas-md-scroll');
  await expect(actual).toContainText('LEGACY REMOTE');
  const actualText = await actual.innerText();
  // Baseline legacy leg: the same untagged read sent directly, before managed flights.
  const baseline = '/tmp/tomb/baseline-device.md';
  await page.evaluate(async path => (await import('/js/ws.js')).sendWs({ type: 'readFile', sessionId: 's', rootPath: '/tmp', path, device: ' peer ' }), baseline);
  await expect.poll(() => wsFrames.some(m => m.path === baseline)).toBe(true);
  expect(wsFrames.find(m => m.path === baseline).requestId).toBeUndefined();
  sendFrame({ type: 'fileContent', path: baseline, device: 'peer', content: '# LEGACY REMOTE', itemType: 'markdown', absPath: baseline });
  const reference = page.locator(paneSel(`file:${baseline}`)).locator('.canvas-md-scroll');
  await expect(reference).toContainText('LEGACY REMOTE');
  expect(actualText).toBe(await reference.innerText());
  await ctx.close();
});

test('canvas timeout displays retry and a fresh request succeeds', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page, releases, wsFrames } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, flightTimeoutMs: 400, controlledPath: KEEPER, files: { [KEEPER]: { content: '# RECOVERED' } } });
  await expect.poll(() => releases.length).toBe(1);
  const pane = page.locator(paneSel(KEEPER_ID));
  const retry = pane.getByRole('button', { name: /重试/ });
  await expect(retry).toBeVisible();
  await expect(pane).toContainText('File read timed out');
  await retry.click();
  await expect.poll(() => releases.length).toBe(2);
  expect(wsFrames.filter(m => m.type === 'pop.readFile' && m.path === KEEPER)).toHaveLength(2);
  releases[1]();
  await expect(pane.locator('.canvas-md-scroll')).toContainText('RECOVERED');
  await ctx.close();
});

test('flight timeout releases key after untagged response', async ({ browser }) => {
  const { ctx, page } = await bootPage(browser, { serverArchive: null });
  const result = await page.evaluate(async () => {
    const native = window.setTimeout;
    window.setTimeout = (fn, ms, ...args) => native(fn, ms === 30000 ? 10 : ms, ...args);
    const { requestFile, deliverFileRead } = await import('/js/fileReadFlight.js');
    const sent = [], seen = [];
    const add = () => requestFile('pop.readFile', {}, '/tmp/timed', 'tab', m => seen.push(m.error || m.content), id => sent.push(id));
    add(); deliverFileRead({ path: '/tmp/timed', content: 'OLD' });
    await new Promise(resolve => native(resolve, 50));
    add(); deliverFileRead({ requestId: sent[1], path: '/tmp/timed', content: 'NEW' });
    window.setTimeout = native;
    return { sent: sent.length, seen };
  });
  expect(result.sent).toBe(2);
  expect(result.seen[0]).toBeTruthy();
  expect(result.seen[1]).toBe('NEW');
  await ctx.close();
});

test('file read flights merge, detach and route out-of-order identities', async ({ browser }) => {
  const { ctx, page } = await bootPage(browser, { serverArchive: null });
  const result = await page.evaluate(async () => {
    const { requestFile, closeFileReadTab, deliverFileRead } = await import('/js/fileReadFlight.js');
    const sent = [], received = [];
    const add = (root, tab) => requestFile('readFile', { sessionId: 's', rootPath: root }, '/tmp/a', tab,
      msg => received.push([tab, msg.content]), id => sent.push(id));
    add('/root-a', 'one'); add('/root-a', 'two'); add('/root-b', 'three');
    closeFileReadTab('one');
    deliverFileRead({ requestId: sent[1], path: '/tmp/a', content: 'B' });
    deliverFileRead({ requestId: sent[0], path: '/tmp/a', content: 'A' });
    return { sent: sent.length, received };
  });
  expect(result).toEqual({ sent: 2, received: [['three', 'B'], ['two', 'A']] });
  await ctx.close();
});

test('same path stale response does not replace newer identity result', async ({ browser }) => {
  const { ctx, page } = await bootPage(browser, { serverArchive: null });
  const result = await page.evaluate(async () => {
    const { requestFile, closeFileReadTab, deliverFileRead } = await import('/js/fileReadFlight.js');
    const sent = [], seen = [];
    const send = id => sent.push(id);
    requestFile('pop.readFile', {}, '/tmp/a.md', 'old', m => seen.push(['old', m.content]), send);
    closeFileReadTab('old');
    requestFile('readFile', {sessionId:'s',rootPath:'/tmp'}, '/tmp/a.md', 'new', m => seen.push(['new', m.content]), send);
    deliverFileRead({requestId:sent[1],path:'/tmp/a.md',content:'NEW'});
    deliverFileRead({requestId:sent[0],path:'/tmp/a.md',content:'OLD'});
    return {count:sent.length,seen};
  });
  expect(result).toEqual({count:2,seen:[['new','NEW']]});
  await ctx.close();
});

test('closed lazy shell and explorer reopen use distinct flights', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID };
  const { ctx, page, wsFrames, releases } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, controlledPath: CLOSED, files: { [KEEPER]: { content: MD(100) }, [CLOSED]: { 'pop.readFile': { content: '# OLD POP\n\n' + MD(400) }, readFile: { content: '# NEW EXPLORER\n\n' + MD(400) } } } });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), CLOSED_ID);
  await expect.poll(() => releases.length).toBe(1);
  await page.evaluate(async ({id, path}) => {
    (await import('/js/canvas.js')).closeTab(id);
    localStorage.setItem(`canvas_scroll_path:${location.origin}:${path}`, JSON.stringify({top: 600}));
    (await import('/js/explorer.js')).openExplorerAt('/tmp/tomb');
  }, {id: CLOSED_ID, path: CLOSED});
  const row = page.locator(`.explorer-file[data-path="${CLOSED}"]`);
  await expect(row).toBeAttached();
  await row.dispatchEvent('click');
  await expect.poll(() => releases.length).toBe(2);
  expect(wsFrames.filter(m => m.type === 'pop.readFile' && m.path === CLOSED)).toHaveLength(1);
  expect(wsFrames.filter(m => m.type === 'readFile' && m.path === CLOSED)).toHaveLength(1);
  releases[0]();
  await page.waitForTimeout(200);
  await expect(page.locator(paneSel(CLOSED_ID))).toHaveCount(0);
  releases[1]();
  const scroll = page.locator(`${paneSel(CLOSED_ID)} .canvas-md-scroll`);
  await expect(scroll).toBeVisible();
  await expect(scroll).toContainText('NEW EXPLORER');
  await expect(scroll).not.toContainText('OLD POP');
  await expect.poll(() => scroll.evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  await expect(page.locator(paneSel(CLOSED_ID))).toHaveCount(1);
  await ctx.close();
});

test('controlled in-flight close reopen joins single request', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID };
  const { ctx, page, releases } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, controlledPath: CLOSED, files: { [KEEPER]: { content: MD(100) }, [CLOSED]: { content: MD(400) } } });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), CLOSED_ID);
  await expect.poll(() => releases.length).toBe(1);
  await page.evaluate(async id => (await import('/js/canvas.js')).closeTab(id), CLOSED_ID);
  await page.evaluate(async ({ id, path }) => {
    localStorage.setItem(`canvas_scroll_path:${location.origin}:${path}`, JSON.stringify({ top: 600 }));
    const canvas = await import('/js/canvas.js');
    canvas.openTab(id, 'reopened', { type: 'markdown', pinned: true, absPath: path });
  }, { id: CLOSED_ID, path: CLOSED });
  expect(releases).toHaveLength(1);
  releases[0]();
  const scroll = page.locator(`${paneSel(CLOSED_ID)} .canvas-md-scroll`);
  await expect(scroll).toBeVisible();
  await expect.poll(() => scroll.evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  await expect(page.locator(paneSel(CLOSED_ID))).toHaveCount(1);
  await ctx.close();
});

test('closing and immediately reopening an in-flight path converges without duplicate', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID };
  const files = { [KEEPER]: { content: MD(100) }, [CLOSED]: { content: MD(100) } };
  const { ctx, page, wsFrames } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files, readDelayMs: 1000 });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), CLOSED_ID);
  await expect.poll(() => wsFrames.filter(m => m.type === 'pop.readFile' && m.path === CLOSED).length).toBe(1);
  await page.evaluate(async ({ id, path }) => {
    const canvas = await import('/js/canvas.js');
    canvas.closeTab(id);
    await canvas.openWorkspaceItem({ id, itemType: 'markdown', title: '已关闭报告.md', absPath: path, content: '# new\n\n' + Array.from({length:100}, (_, i) => `L${i}: body`).join('\n'), pinned: true });
  }, { id: CLOSED_ID, path: CLOSED });
  const pane = page.locator(paneSel(CLOSED_ID));
  const scroll = pane.locator('.canvas-md-scroll');
  await expect(scroll).toBeVisible();
  await expect.poll(() => scroll.evaluate(el => el.scrollHeight - el.clientHeight)).toBeGreaterThan(300);
  await scroll.evaluate(el => { el.dispatchEvent(new WheelEvent('wheel')); el.scrollTop = 300; });
  const before = await scroll.evaluate(el => el.scrollTop);
  await page.waitForTimeout(1500);
  await expect(pane).toHaveCount(1);
  await expect(scroll).toBeVisible();
  expect(await scroll.evaluate(el => el.scrollTop)).toBe(before);
  await ctx.close();
});

test('late lazy response cannot reopen a closed tab', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID };
  const { ctx, page, wsFrames } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, readDelayMs: 1500, files: { [KEEPER]: { content: MD(30) }, [CLOSED]: { content: MD(30) } } });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), CLOSED_ID);
  await expect.poll(() => wsFrames.filter(m => m.type === 'pop.readFile' && m.path === CLOSED).length).toBe(1);
  await page.evaluate(async id => (await import('/js/canvas.js')).closeTab(id), CLOSED_ID);
  await page.waitForTimeout(2000);
  await expect(page.locator(paneSel(CLOSED_ID))).toHaveCount(0);
  await ctx.close();
});

test('noncanonical lazy tab can show failure and retry', async ({ browser }) => {
  const alternate = 'custom-document-id';
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(alternate, CLOSED)], activeTabId: KEEPER_ID };
  const files = { [KEEPER]: { content: MD(30) }, [CLOSED]: { error: 'missing' } };
  const { ctx, page } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), alternate);
  const pane = page.locator(paneSel(alternate));
  await expect(pane.getByRole('button', { name: /重试/ })).toBeVisible();
  files[CLOSED] = { content: MD(30) };
  await pane.getByRole('button', { name: /重试/ }).click();
  await expect(pane.locator('.canvas-md-scroll')).toBeVisible();
  await ctx.close();
});

test('failed lazy read shows retry and can recover', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID };
  const files = { [KEEPER]: { content: MD(30) }, [CLOSED]: { error: 'missing' } };
  const { ctx, page } = await bootPage(browser, { lsSeed: archive, serverArchive: archive, files });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), CLOSED_ID);
  const pane = page.locator(paneSel(CLOSED_ID));
  await expect(pane.getByRole('button', { name: /重试/ })).toBeVisible();
  files[CLOSED] = { content: MD(30) };
  await pane.getByRole('button', { name: /重试/ }).click();
  await expect(pane.locator('.canvas-md-scroll')).toBeVisible();
  await ctx.close();
});

test('local async file restore selects archived active tab, not last response', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { lsSeed: archive, serverArchive: null, files: { [KEEPER]: { content: MD(5) }, [CLOSED]: { content: MD(5) } } });
  await expect(page.locator(paneSel(CLOSED_ID))).toHaveCount(1, { timeout: 15000 });
  await expect(page.locator(paneSel(KEEPER_ID))).toHaveClass(/\bactive\b/);
  await ctx.close();
});

test('initial server archive selects server active tab over local active', async ({ browser }) => {
  const tabs = [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)];
  const { ctx, page } = await bootPage(browser, {
    lsSeed: { v: 2, tabs, activeTabId: CLOSED_ID },
    serverArchive: { v: 2, tabs, activeTabId: KEEPER_ID }, getDelayMs: 1500,
    files: { [KEEPER]: { content: MD(5) }, [CLOSED]: { content: MD(5) } },
  });
  await expect(page.locator(paneSel(CLOSED_ID))).toHaveCount(1, { timeout: 15000 });
  await expect(page.locator(paneSel(KEEPER_ID))).toHaveClass(/\bactive\b/, { timeout: 6000 });
  await ctx.close();
});

test('reading position persists locally and restores after reload', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, files: { [KEEPER]: { content: MD(400) } } });
  const scroller = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
  await expect(scroller).toBeVisible({ timeout: 15000 });
  await scroller.evaluate(el => { el.scrollTop = 600; el.dispatchEvent(new Event('scroll')); });
  await expect.poll(() => page.evaluate(id => Object.entries(localStorage).some(([k, v]) => k.includes('canvas_scroll') && k.includes(id) && v.includes('600')), KEEPER_ID)).toBe(true);
  await page.reload();
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible({ timeout: 15000 });
  await expect.poll(() => page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`).evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  await ctx.close();
});

test('text reading position restores after reload', async ({ browser }) => {
  const path = '/tmp/tomb/reading.txt';
  const id = `file:${path}`;
  const archive = { v: 2, tabs: [tabOf(id, path)], activeTabId: id };
  const { ctx, page } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, files: { [path]: { content: MD(400), itemType: 'code' } } });
  const scroller = page.locator(`${paneSel(id)} .canvas-txt-scroll`);
  await expect(scroller).toBeVisible({ timeout: 15000 });
  await scroller.evaluate(el => { el.scrollTop = 600; el.dispatchEvent(new Event('scroll')); });
  await expect.poll(() => page.evaluate(id => JSON.parse(localStorage.getItem(`canvas_scroll:${location.origin}:${id}`) || 'null')?.top, id)).toBe(600);
  await page.reload();
  await expect(scroller).toBeVisible({ timeout: 15000 });
  await expect.poll(() => scroller.evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  await ctx.close();
});

test('hidden restored tab receives its position upon activation', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: CLOSED_ID };
  const { ctx, page, wsFrames } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, files: { [KEEPER]: { content: MD(400) }, [CLOSED]: { content: MD(400) } } });
  await page.evaluate(id => localStorage.setItem(`canvas_scroll:${location.origin}:${id}`, JSON.stringify({ top: 600 })), KEEPER_ID);
  await page.reload();
  await expect(page.locator(paneSel(CLOSED_ID))).toHaveClass(/\bactive\b/, { timeout: 15000 });
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toHaveCount(0);
  const previousReads = wsFrames.filter(m => m.type === 'pop.readFile' && m.path === KEEPER).length;
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), KEEPER_ID);
  await expect(page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`)).toBeVisible();
  await expect.poll(() => page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`).evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  expect(wsFrames.filter(m => m.type === 'pop.readFile' && m.path === KEEPER)).toHaveLength(previousReads + 1);
  await ctx.close();
});

test('user scroll intent cancels pending layout restore', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, instrumentResize: true, files: { [KEEPER]: { content: MD(400) } } });
  await page.evaluate(id => localStorage.setItem(`canvas_scroll:${location.origin}:${id}`, JSON.stringify({ top: 600 })), KEEPER_ID);
  await page.reload();
  const scroller = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
  await expect(scroller).toBeVisible({ timeout: 15000 });
  await scroller.evaluate(el => {
    el.dispatchEvent(new WheelEvent('wheel', { deltaY: 10 }));
    el.scrollTop = 200;
    el.firstElementChild.style.paddingBottom = '200px';
  });
  await expect.poll(() => page.evaluate(() => window.__scrollObservers.some(o => o.disconnected === true)), { timeout: 3000 }).toBe(true);
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  await expect.poll(() => scroller.evaluate(el => el.scrollTop)).toBe(200);
  await ctx.close();
});

for (const input of ['keyboard', 'touch']) {
  test(`${input} input cancels reading restore`, async ({ browser }) => {
    const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
    const { ctx, page } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, instrumentResize: true, files: { [KEEPER]: { content: MD(400) } } });
    await page.evaluate(id => localStorage.setItem(`canvas_scroll:${location.origin}:${id}`, JSON.stringify({ top: 600 })), KEEPER_ID);
    await page.reload();
    const scroller = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
    await expect(scroller).toBeVisible({ timeout: 15000 });
    if (input === 'keyboard') await page.keyboard.press('PageDown');
    else await scroller.evaluate(el => el.dispatchEvent(new Event('touchmove', { bubbles: true })));
    await expect.poll(() => page.evaluate(() => window.__scrollObservers.some(o => o.disconnected === true)), { timeout: 1500 }).toBe(true);
    await scroller.evaluate(el => { el.scrollTop = 200; el.firstElementChild.style.paddingBottom = '200px'; });
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    expect(await scroller.evaluate(el => el.scrollTop)).toBe(200);
    await ctx.close();
  });
}

test('reading-position observer disconnects after timeout', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, instrumentResize: true, files: { [KEEPER]: { content: MD(400) } } });
  await page.evaluate(id => localStorage.setItem(`canvas_scroll:${location.origin}:${id}`, JSON.stringify({ top: 600 })), KEEPER_ID);
  await page.reload();
  const scroller = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
  await expect(scroller).toBeVisible({ timeout: 15000 });
  await expect.poll(() => scroller.evaluate(el => el.scrollTop)).toBeGreaterThan(500);
  await expect.poll(() => page.evaluate(() => window.__scrollObservers.some(o => o.disconnected === true)), { timeout: 5000 }).toBe(true);
  await scroller.evaluate(el => { el.scrollTop = 200; el.firstElementChild.style.paddingBottom = '200px'; });
  await expect.poll(() => scroller.evaluate(el => el.scrollTop)).toBe(200);
  await ctx.close();
});

test('different origins isolate reading position stores', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, files: { [KEEPER]: { content: MD(400) } } });
  const scroll = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
  await expect(scroll).toBeVisible({ timeout: 15000 });
  await scroll.evaluate(el => { el.scrollTop = 600; el.dispatchEvent(new Event('scroll')); });
  await expect.poll(() => page.evaluate(id => localStorage.getItem(`canvas_scroll:${location.origin}:${id}`), KEEPER_ID)).not.toBeNull();
  const other = await ctx.newPage();
  await other.goto(`http://localhost:${PORT}/index.html`);
  expect(await other.evaluate(id => localStorage.getItem(`canvas_scroll:${location.origin}:${id}`), KEEPER_ID)).toBeNull();
  await ctx.close();
});

test('oversized reading position clamps to end', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, files: { [KEEPER]: { content: MD(100) } } });
  const scroller = page.locator(`${paneSel(KEEPER_ID)} .canvas-md-scroll`);
  await expect(scroller).toBeVisible({ timeout: 15000 });
  await page.evaluate(id => localStorage.setItem(`canvas_scroll:${location.origin}:${id}`, JSON.stringify({ top: 999999 })), KEEPER_ID);
  await page.reload();
  await expect(scroller).toBeVisible({ timeout: 15000 });
  await expect.poll(() => scroller.evaluate(el => Math.abs(el.scrollTop - (el.scrollHeight - el.clientHeight)) < 2)).toBe(true);
  await ctx.close();
});

test('closed tab reading position is removed', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], activeTabId: KEEPER_ID };
  const { ctx, page } = await bootPage(browser, { serverArchive: archive, lsSeed: archive, files: { [KEEPER]: { content: MD(5) } } });
  await page.evaluate(id => localStorage.setItem(`canvas_scroll:${location.origin}:${id}`, JSON.stringify({ top: 20 })), CLOSED_ID);
  await page.reload();
  await expect.poll(() => page.evaluate(id => localStorage.getItem(`canvas_scroll:${location.origin}:${id}`), CLOSED_ID)).toBeNull();
  await ctx.close();
});

test('switching active tab survives reload', async ({ browser }) => {
  const archive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: CLOSED_ID };
  const { ctx, page } = await bootPage(browser, { serverArchive: null, lsSeed: archive, files: { [KEEPER]: { content: MD(5) }, [CLOSED]: { content: MD(5) } } });
  await expect(page.locator(paneSel(KEEPER_ID))).toHaveCount(1, { timeout: 15000 });
  await page.evaluate(async id => (await import('/js/canvas.js')).setActiveTab(id), KEEPER_ID);
  await page.evaluate(() => sessionStorage.setItem('test-preserve-tabs', '1'));
  await page.reload();
  await expect(page.locator(paneSel(KEEPER_ID))).toHaveClass(/\bactive\b/, { timeout: 15000 });
  await ctx.close();
});

// ════ ① 关闭→重载不复活（缓存带墓碑账）════
test.describe('close → reload never revives', () => {
  test('B1 stale cache WITH tombstone ledger: closed tab not restored, no readFile, no reopen journal', async ({ browser }) => {
    // 服务端存档 = 已被服务端过滤的形态（已关页签不在 tabs，墓碑在场）——
    // 正常服务端行为；复活源只剩本地缓存（陈旧窗口回写会把已关页签带回来）
    const serverArchive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], tombstones: [TOMB] };
    const { ctx, page, errors, wsFrames, putBodies } = await bootPage(browser, {
      serverArchive,
      files: { [KEEPER]: { content: MD(5) } },
      lsSeed: { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: null, tombstones: [TOMB] },
    });
    // 控制组：未关闭的页签正常恢复（过滤不误伤）
    await expect(page.locator(paneSel(KEEPER_ID)), 'keeper tab restored as control').toBeVisible({ timeout: 15000 });
    // 已关页签：不开页签、不自动加载（无 readFile）、不落重开账
    await page.waitForTimeout(1200); // 恢复管线 + 防抖 PUT 窗口全走完
    expect(await page.locator(paneSel(CLOSED_ID)).count()).toBe(0);
    expect(await page.locator(`#canvas-tab-bar .canvas-tab[data-tab-id="${esc(CLOSED_ID)}"]`).count()).toBe(0);
    expect(wsFrames.filter((m) => m.type === 'pop.readFile' && m.path === CLOSED), 'closed file never auto-loads').toEqual([]);
    expect(reopenedFor(putBodies, CLOSED_ID), 'no reopened journal → server tombstone never deactivated').toBe(false);
    // 任何 PUT 都绝不把已关页签放回开放集（双保险：服务端另有闸）
    expect(putTabsContain(putBodies, CLOSED_ID), 'no PUT ever re-adds the closed tab').toBe(false);
    expect(errors, 'zero pageerrors').toEqual([]);
    await ctx.close();
  });
});

// ════ ② 陈旧缓存无账 → 迟到墓碑清扫（先恢复、后压掉）════
test.describe('late tombstone sweep', () => {
  test('B2 pre-fix cache (no ledger): tab restores transiently, swept on server GET, cache converges clean, zero reopen journal', async ({ browser }) => {
    const serverArchive = { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER)], tombstones: [TOMB] };
    // GET 延迟 800ms：本地恢复先走完（无账可滤 → 页签短暂复活），墓碑后到
    const { ctx, page, errors, putBodies, wsFrames } = await bootPage(browser, {
      serverArchive, getDelayMs: 1500,
      files: { [KEEPER]: { content: MD(5) } },
      lsSeed: { v: 2, tabs: [tabOf(KEEPER_ID, KEEPER), tabOf(CLOSED_ID, CLOSED)], activeTabId: KEEPER_ID },
    });
    // 陈旧后台只建索引，不读取、不抢前台；权威墓碑到达后清扫。
    await expect(page.locator(paneSel(CLOSED_ID))).toHaveCount(1, { timeout: 15000 });
    await expect(page.locator(paneSel(CLOSED_ID))).toBeHidden();
    await expect(page.locator(paneSel(KEEPER_ID))).toHaveClass(/\bactive\b/);
    expect(wsFrames.filter(m => m.type === 'pop.readFile' && m.path === CLOSED)).toHaveLength(0);
    // 迟到墓碑把它压掉
    await expect(page.locator(paneSel(CLOSED_ID)), 'late tombstone sweeps the revived tab').toHaveCount(0, { timeout: 15000 });
    // 控制组：keeper 不被误扫（pane 在场即可——被扫的 CLOSED 曾是活动签，
    // 幸存签处于非活动态时 pane 隐藏属正常 UI 行为，不拿可见性当判据）
    await expect(page.locator(paneSel(KEEPER_ID)), 'keeper tab survives the sweep').toHaveCount(1, { timeout: 15000 });
    await expect(page.locator(paneSel(KEEPER_ID))).toHaveClass(/\bactive\b/);
    expect(wsFrames.filter(m => m.type === 'pop.readFile' && m.path === CLOSED)).toHaveLength(0);
    // 墓碑绝未被翻惰性（本 bug 的根因断言；B1 另钉「从不重加开放集」——
    // 本场景（老缓存无账）允许墓碑已知前的瞬时恢复 PUT 带 tabs[CLOSED]，
    // 由服务端墓碑闸滤除，见 CanvasTabTombstoneSpec「陈旧全量 PUT」两测）
    expect(reopenedFor(putBodies, CLOSED_ID), 'restore leg never journals reopened').toBe(false);
    // 缓存收敛：清扫后的持久化把已关页签从 localStorage 清出去。
    // 键 = 品牌命名空间（静态服务的 fallback brand='stand'；init 种子走
    // nebflow_*/neblink_* 是 legacy 迁移源），经应用的 key() 读真键。
    await expect.poll(async () => {
      const ls = await page.evaluate(async () => {
        const { key } = await import('/js/branding.js');
        return JSON.parse(localStorage.getItem(key('canvas_tabs')) || 'null');
      });
      return ls?.tabs?.some((t) => t.id === CLOSED_ID) === false;
    }, { timeout: 8000 }).toBe(true);
    expect(errors, 'zero pageerrors').toEqual([]);
    await ctx.close();
  });
});

// ════ ③ 显式重开仍清墓碑（作者语义不回退）════
test.describe('explicit reopen still clears the tombstone', () => {
  test('B3 explicit open journals reopened; reopened state survives reload (tombstone stays inert)', async ({ browser }) => {
    // serverArchive 由测内随 PUT 演进（模拟真实服务端 merge 行为）：
    //   初始 = 关闭态（墓碑生效、开放集不含）→ 显式重开 PUT 后 = 重开态
    //   （墓碑惰性 reopenedAt、开放集含该页签）。
    const serverArchive = { v: 2, tabs: [], tombstones: [{ ...TOMB }] };
    const { ctx, page, errors, putBodies } = await bootPage(browser, { serverArchive, files: { [CLOSED]: { content: MD(5) } } });
    // 用户显式打开（explorer 双击同链路：workspace-open-item → openTab，无恢复标记）
    await page.evaluate(({ id, absPath }) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: { id, itemType: 'markdown', title: '已关闭报告.md', content: '# back\n', absPath, pinned: true },
      }));
    }, { id: CLOSED_ID, absPath: CLOSED });
    await expect(page.locator(paneSel(CLOSED_ID)), 'explicit open creates the tab despite active tombstone').toBeVisible({ timeout: 15000 });
    // 防抖 PUT 到达：reopened 账在 payloads（服务端据此翻惰性墓碑）
    await expect.poll(() => reopenedFor(putBodies, CLOSED_ID), { timeout: 8000 }).toBe(true);
    const rTs = putBodies.flatMap((b) => b?.reopened || []).find((r) => r?.id === CLOSED_ID)?.reopenedAt;
    expect(rTs, 'reopen journal carries a timestamp').toBeGreaterThan(TOMB.closedAt);
    // 服务端 merge 后的形态：墓碑转惰性、开放集含该页签
    serverArchive.tabs = [tabOf(CLOSED_ID, CLOSED)];
    serverArchive.tombstones = [{ id: CLOSED_ID, closedAt: TOMB.closedAt, reopenedAt: rTs }];
    // 重载：重开态不丢（服务端惰性墓碑 + 本地缓存账一致）
    await page.reload();
    await page.waitForSelector('#activity-bar', { timeout: 20000 });
    await expect(page.locator(paneSel(CLOSED_ID)), 'reopened tab survives reload').toBeVisible({ timeout: 15000 });
    expect(errors, 'zero pageerrors').toEqual([]);
    await ctx.close();
  });
});
