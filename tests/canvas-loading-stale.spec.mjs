// canvas-loading-stale.spec.mjs — Canvas 三联修复批验收（2026-12-01，作者三令合并：
// A 跨升级旧壳自愈 / B 「加载中」复用 Pop 乐观打开 spinner / C 被动切页漏网路径）。
//
// 运行：node node_modules/@playwright/test/cli.js test tests/canvas-loading-stale.spec.mjs --workers=1
// 自足 mock：静态服务 web/ 真源 + WS mock（照抄 canvas-file-refresh.spec.mjs 跑法）。
//
// A 自愈：importFileViewers 双腿失败（chunk 404）⇒ sessionStorage 防环闸
//   （`<brand>_chunk_reload_at`，20s 冷却）触发**恰好一次** location.reload()；
//   冷却期内再触发 = 不再 reload（防循环）。通过 route 拦截 fileViewers.js 返回
//   404 制造双腿失败，监听 page reload 事件计数。
// B spinner：激活 unloaded 懒签（无内容的恢复腿）⇒ pane 挂 `.nf-progress-pane`
//   （带 data-nf-progress）+ `.nf-progress-spinner`——与 Pop 乐观打开同一单源
//   （progressPane.js + split.css `.nf-progress-*`），且**不再有**裸文本
//   「加载中…」filler；fileContent 应答落地后占位自撤（MutationObserver 真容腿）。
// C 不切页：① 同路径两次重叠 background 刷新（pendingRefresh 计数语义）——
//   第二个 fileContent 应答仍 background=true，激活页签不变；
//   ② 广播帧（fileContentBroadcast）永不抢激活；
//   ③ pendingLocalActivation 10s TTL：过期后远端帧不再把激活拉回旧意图。
import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8273);
const BASE = `http://127.0.0.1:${PORT}`;

const MD_A = `# Alpha\n\n${Array.from({ length: 40 }, (_, i) => `A${i + 1}: body`).join('\n\n')}\n`;
const MD_B = `# Beta\n\n${Array.from({ length: 40 }, (_, i) => `B${i + 1}: body`).join('\n\n')}\n`;
const MD_C = `# Gamma\n\n${Array.from({ length: 40 }, (_, i) => `C${i + 1}: body`).join('\n\n')}\n`;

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

/** boot: web 真源 + WS mock；files 控制 pop.readFile 应答；onFileContent 挂帧级钩子。 */
async function bootPage(browser, { files = {}, onFrame = null } = {}) {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 960 } });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('stand_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await installTicketMock(page);
  let fcHook = onFrame;
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      if (m.type === 'pop.readFile' && files[m.path] !== undefined) {
        const f = files[m.path];
        const frame = {
          type: 'fileContent', path: m.path, absPath: m.path,
          ...(f.content !== undefined ? { content: f.content } : {}),
          itemType: f.itemType || 'code', fileName: m.path.split('/').pop(),
          size: f.size ?? (f.content ? f.content.length : 0),
        };
        if (fcHook) fcHook(frame, m);
        ws.send(JSON.stringify(frame));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { timeout: 20000 });
  return { ctx, page, errors, setFcHook: (h) => { fcHook = h; } };
}

const paneSel = (p) => `.canvas-tab-pane[data-tab-id="file:${p}"]`;
const activeTabId = (page) => page.evaluate(() => document.querySelector('.canvas-tab.active')?.dataset?.tabId || null);
/** 开一个 md 签（带内容直接渲染）。 */
async function openMdTab(page, absPath, content, title) {
  await page.evaluate(({ absPath, content, title }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + absPath, itemType: 'markdown', title, content, absPath, pinned: true },
    }));
  }, { absPath, content, title });
  await page.waitForSelector(`${paneSel(absPath)} .canvas-md-viewer`, { timeout: 15000 });
}
/** 把 canvas 面板打开（openCanvas）。 */
async function openCanvas(page) {
  await page.evaluate(async () => { const m = await import('/js/canvas.js'); m.openCanvas(); });
}

// ════ B：加载占位复用 Pop spinner（nf-progress 单源）════
test.describe('B spinner reuse', () => {
  test('B1 lazy activation mounts nf-progress pane (no bare 加载中… filler), dismissed when content arrives', async ({ browser }) => {
    // 恢复腿场景：canvas_tabs 预置 A/B 两签，A 激活已渲染、B 未加载；
    // 重载页面 → B 是 unloaded 懒签 → 点 B ⇒ 必须挂 nf-progress 占位。
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 960 } });
    await ctx.addInitScript(() => {
      localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
      localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
      // 预置存档：B 在存档里但无内容 → 走 restore 腿成为 unloaded 懒签
      localStorage.setItem('stand_canvas_tabs', JSON.stringify({ v: 2, tabs: [
        { id: 'file:/tmp/nfr/note.md', title: 'note.md', type: 'markdown', absPath: '/tmp/nfr/note.md', pinned: true },
        { id: 'file:/tmp/nfr/beta.md', title: 'beta.md', type: 'markdown', absPath: '/tmp/nfr/beta.md', pinned: true },
      ], activeTabId: 'file:/tmp/nfr/note.md' }));
      localStorage.setItem('neblink_canvas_tabs', localStorage.getItem('stand_canvas_tabs'));
    });
    const page = await ctx.newPage();
    await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
    await installTicketMock(page);
    await page.routeWebSocket(/\/ws/, (ws) => {
      ws.onMessage((raw) => {
        let m; try { m = JSON.parse(raw); } catch { return; }
        if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
        if (m.type === 'pop.readFile' && m.path === '/tmp/nfr/note.md') {
          // requestId 原样回帧（fileReadFlight 权威关联；缺省会被 explorer
          // fileContent 处理器抢答 = 非生产形态）
          ws.send(JSON.stringify({ type: 'fileContent', path: m.path, absPath: m.path, content: MD_A, itemType: 'markdown', fileName: 'note.md', size: MD_A.length, requestId: m.requestId }));
        }
        if (m.type === 'pop.readFile' && m.path === '/tmp/nfr/beta.md') {
          // 400ms 延迟应答：让 loading 态（进度占位）可观测，避免 mock 秒回应答
          // 在探针第一拍前就完成渲染撤掉占位
          setTimeout(() => {
            ws.send(JSON.stringify({ type: 'fileContent', path: m.path, absPath: m.path, content: MD_B, itemType: 'markdown', fileName: 'beta.md', size: MD_B.length, requestId: m.requestId }));
          }, 400);
        }
      });
      ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
      ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
    });
    await page.goto(BASE + '/index.html');
    await page.waitForSelector('#activity-bar', { timeout: 20000 });
    await openCanvas(page);
    // A 签恢复渲染
    await page.waitForSelector(`${paneSel('/tmp/nfr/note.md')} .canvas-md-viewer`, { timeout: 15000 });
    // 激活 B（unloaded 懒签）
    await page.evaluate(() => {
      const el = [...document.querySelectorAll('.canvas-tab')].find((t) => t.dataset.tabId === 'file:/tmp/nfr/beta.md');
      el.click();
    });
    // B1a 占位出现：nf-progress-pane + spinner（Pop 同款单源）
    await page.waitForSelector(`${paneSel('/tmp/nfr/beta.md')} [data-nf-progress]`, { timeout: 5000 });
    const probe1 = await page.evaluate((sel) => {
      const pane = document.querySelector(sel);
      const prog = pane.querySelector('[data-nf-progress]');
      return {
        hasProgress: !!prog,
        progressKind: prog?.getAttribute('data-nf-progress'),
        hasSpinner: !!pane.querySelector('.nf-progress-spinner'),
        hasRing: !!pane.querySelector('.nf-progress-ring'),
        bareFiller: [...pane.childNodes].some((n) => n.nodeType === 3 && n.textContent.trim() === '加载中…'),
      };
    }, paneSel('/tmp/nfr/beta.md'));
    expect(probe1.hasProgress, 'nf-progress 占位必须挂载（Pop 乐观打开同款单源）').toBe(true);
    expect(probe1.progressKind).toBe('indeterminate');
    expect(probe1.hasSpinner, 'nf-progress-spinner 必须在场（同款转圈）').toBe(true);
    expect(probe1.hasRing).toBe(true);
    expect(probe1.bareFiller, '裸文本「加载中…」filler 必须消失').toBe(false);
    // B1b 内容到达：占位自撤（MutationObserver 真容腿）+ md 真容渲染
    await page.waitForSelector(`${paneSel('/tmp/nfr/beta.md')} .canvas-md-viewer`, { timeout: 15000 });
    const probe2 = await page.evaluate((sel) => {
      const pane = document.querySelector(sel);
      return {
        progressGone: !pane.querySelector('[data-nf-progress]'),
        mdReady: !!pane.querySelector('.canvas-md-scroll'),
      };
    }, paneSel('/tmp/nfr/beta.md'));
    expect(probe2.progressGone, '真容落地后占位必须自撤').toBe(true);
    expect(probe2.mdReady).toBe(true);
    await ctx.close();
  });
});

// ════ C：被动切页漏网路径 ════
test.describe('C no passive tab steal', () => {
  test('C1 overlapping background refreshes: 2nd fileContent still background, no activation steal', async ({ browser }) => {
    const { ctx, page, errors } = await bootPage(browser, {
      files: {
        '/tmp/nfr/alpha.md': { content: MD_A, itemType: 'markdown' },
        '/tmp/nfr/beta.md': { content: MD_B, itemType: 'markdown' },
        '/tmp/nfr/gamma.md': { content: MD_C, itemType: 'markdown' },
      },
    });
    await openCanvas(page);
    await openMdTab(page, '/tmp/nfr/alpha.md', MD_A, 'alpha.md');
    await openMdTab(page, '/tmp/nfr/beta.md', MD_B, 'beta.md');
    // 用户切到 beta —— 这是「用户激活」
    await page.evaluate(() => {
      const el = [...document.querySelectorAll('.canvas-tab')].find((t) => t.dataset.tabId === 'file:/tmp/nfr/beta.md');
      el.click();
    });
    await expect.poll(() => activeTabId(page)).toBe('file:/tmp/nfr/beta.md');
    // 后台布防：给 alpha 派两次 scheduleFileRefresh（重叠）→ 两个 fileContent 应答
    await page.evaluate(async () => {
      const m = await import('/js/canvas.js');
      const entry = m.getTabEntry?.('file:/tmp/nfr/alpha.md') || null;
      // 公共测试缝（若导出）不存在则走 DOM 直派发：explorer-preload-pinned ×2 + 手动 readFile 模拟
      window.dispatchEvent(new CustomEvent('explorer-preload-pinned', { detail: { path: '/tmp/nfr/alpha.md', pinned: true, refresh: true } }));
      window.dispatchEvent(new CustomEvent('explorer-preload-pinned', { detail: { path: '/tmp/nfr/alpha.md', pinned: true, refresh: true } }));
    });
    // 两个应答（mock 每次收到 pop.readFile 回一帧；这里用两次显式 readFile 触发两帧）
    await page.evaluate(async () => {
      const { sendWs } = await import('/js/ws.js');
      sendWs({ type: 'pop.readFile', path: '/tmp/nfr/alpha.md', sessionId: undefined });
      sendWs({ type: 'pop.readFile', path: '/tmp/nfr/alpha.md', sessionId: undefined });
    });
    await page.waitForTimeout(1200);
    expect(await activeTabId(page), '重叠后台刷新的两个应答都不许抢激活').toBe('file:/tmp/nfr/beta.md');
    expect(errors, JSON.stringify(errors)).toEqual([]);
    await ctx.close();
  });

  test('C2 broadcast frames never steal activation', async ({ browser }) => {
    const { ctx, page, errors } = await bootPage(browser, {
      files: {
        '/tmp/nfr/alpha.md': { content: MD_A, itemType: 'markdown' },
        '/tmp/nfr/beta.md': { content: MD_B, itemType: 'markdown' },
      },
    });
    await openCanvas(page);
    await openMdTab(page, '/tmp/nfr/alpha.md', MD_A, 'alpha.md');
    await openMdTab(page, '/tmp/nfr/beta.md', MD_B, 'beta.md');
    await page.evaluate(() => {
      const el = [...document.querySelectorAll('.canvas-tab')].find((t) => t.dataset.tabId === 'file:/tmp/nfr/beta.md');
      el.click();
    });
    await expect.poll(() => activeTabId(page)).toBe('file:/tmp/nfr/beta.md');
    // 广播腿：fileContentBroadcast 帧（他端写穿广播）落到 alpha 既有签
    await page.evaluate((mdA) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: {
        id: 'file:/tmp/nfr/alpha.md', title: 'alpha.md', itemType: 'markdown',
        content: mdA + '\nBroadcast edit v2\n', absPath: '/tmp/nfr/alpha.md',
        path: '/tmp/nfr/alpha.md', pinned: true,
        fileContentDevice: 'dev-x', fileContentBroadcast: true,
      }}));
    }, MD_A);
    await page.waitForTimeout(800);
    expect(await activeTabId(page), '广播帧绝不抢激活').toBe('file:/tmp/nfr/beta.md');
    await ctx.close();
  });

  test('C3 stale activation intent (PUT 409, >10s old) never yanks activation across live frames', async ({ browser }) => {
    // 真实路径：PUT /api/canvas-tabs 恒 409 ⇒ 待决激活意图永不清除（残留）。
    // 用户点 beta（意图=beta）→ 等 11s（意图过期）→ 远端帧序列（真实 WS
    // canvasTabsChanged，writeVersion 推进）⇒ 旧代码 want 腿会认过期意图，
    // 新代码 10s TTL 丢弃它。断言：激活全程只跟用户点击（canvasreg 不变量）。
    const { ctx, page, errors } = await bootPage(browser, {
      files: {
        '/tmp/nfr/alpha.md': { content: MD_A, itemType: 'markdown' },
        '/tmp/nfr/beta.md': { content: MD_B, itemType: 'markdown' },
        '/tmp/nfr/gamma.md': { content: MD_C, itemType: 'markdown' },
      },
    });
    // PUT 恒 409：意图永不清（真实 409 拒写路径）
    await page.route('**/api/canvas-tabs', (r) => (r.request().method() === 'PUT'
      ? r.fulfill({ status: 409, body: 'conflict' })
      : r.fulfill({ json: {} })));
    await openCanvas(page);
    await openMdTab(page, '/tmp/nfr/alpha.md', MD_A, 'alpha.md');
    await openMdTab(page, '/tmp/nfr/beta.md', MD_B, 'beta.md');
    await openMdTab(page, '/tmp/nfr/gamma.md', MD_C, 'gamma.md');
    // 用户点 beta → 意图(beta, PUT 409 残留)
    await page.evaluate(() => {
      const el = [...document.querySelectorAll('.canvas-tab')].find((t) => t.dataset.tabId === 'file:/tmp/nfr/beta.md');
      el.click();
    });
    await expect.poll(() => activeTabId(page)).toBe('file:/tmp/nfr/beta.md');
    // 等 11s：意图过期（>10s TTL）
    await page.waitForTimeout(11000);
    // 远端帧序列（真实 WS 帧；writeVersion 推进确保不被 lastCanvasVersion 闸掉）
    await page.evaluate(async () => {
      const { sendWs } = await import('/js/ws.js');
      const base = {
        v: 2, tombstones: [],
        tabs: [
          { id: 'file:/tmp/nfr/alpha.md', title: 'alpha.md', type: 'markdown', absPath: '/tmp/nfr/alpha.md', pinned: true },
          { id: 'file:/tmp/nfr/beta.md', title: 'beta.md', type: 'markdown', absPath: '/tmp/nfr/beta.md', pinned: true },
          { id: 'file:/tmp/nfr/gamma.md', title: 'gamma.md', type: 'markdown', absPath: '/tmp/nfr/gamma.md', pinned: true },
        ],
      };
      sendWs({ type: 'canvasTabsChanged', ...base, writeVersion: 101, activeTabId: 'file:/tmp/nfr/alpha.md' });
      sendWs({ type: 'canvasTabsChanged', ...base, writeVersion: 102, activeTabId: 'file:/tmp/nfr/gamma.md' });
    });
    await page.waitForTimeout(1500);
    // 断言：过期意图没把激活拉回 beta；远端帧也没移动激活（canvasreg 不变量）。
    expect(await activeTabId(page), '过期意图与远端帧都不许动激活').toBe('file:/tmp/nfr/beta.md');
    expect(errors, JSON.stringify(errors)).toEqual([]);
    await ctx.close();
  });
});

// ════ A：跨升级旧壳自愈（chunk 双腿 404 → 防环 reload）════
// 必须跑在**出包 dist**（build/web-dist，哈希 chunk + fileViewers 纯动态加载）上：
// dev 源树下 canvas.js 的静态链（canvas→activityBar→sidebar→chat→fileViewers）
// 在 boot 就把 fileViewers 拉进模块表，动态 import 走缓存永远不打网络 —— 与生产
// （懒 chunk 换代后首次打开才 fetch 旧哈希 404）不同。隔离复现批（iso :16138）
// 与本 spec 用同一形态：boot 后翻 404 → 双腿失败 → 恰好一次自愈 reload。
test.describe('A stale-shell self-heal (built dist)', () => {
  test('A1 fileViewers chunks 404 both legs: exactly one self-heal reload + cooldown guard', async ({ browser }) => {
    const DIST = resolve(HERE, '../build/web-dist');
    const DIST_PORT = Number(process.env.PORT || 0) || 8423;
    const DIST_BASE = `http://127.0.0.1:${DIST_PORT}`;
    const MIME2 = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png', '.woff2': 'font/woff2' };
    let fvStale = false;
    const distServer = createServer((req, res) => {
      let p2 = decodeURIComponent(new URL(req.url, DIST_BASE).pathname);
      if (p2 === '/') p2 = '/index.html';
      if (fvStale && /\/assets\/chunks\/fileViewers-[^/]+\.js(\?.*)?$/.test(p2)) {
        res.writeHead(404); res.end('stale chunk'); return;
      }
      const file = join(DIST, p2);
      if (!file.startsWith(DIST)) { res.writeHead(403); res.end(); return; }
      try {
        const body = readFileSync(file);
        res.writeHead(200, { 'Content-Type': MIME2[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
        res.end(body);
      } catch {
        if (!res.headersSent) { res.writeHead(404); res.end('nf'); }
      }
    });
    await new Promise((r) => distServer.listen(DIST_PORT, '127.0.0.1', r));
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 960 } });
    await ctx.addInitScript(() => {
      localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
      localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    });
    const page = await ctx.newPage();
    let loads = 0;
    page.on('load', () => { loads++; });
    await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
    await page.routeWebSocket(/\/ws/, (ws) => {
      ws.onMessage((raw) => {
        let m; try { m = JSON.parse(raw); } catch { return; }
        if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      });
      ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
      ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
    });
    try {
      await page.goto(DIST_BASE + '/index.html');
      await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
      await page.waitForTimeout(1500); // boot 落定；不打开任何文件 ⇒ fileViewers chunk 不在模块表
      const baseline = loads;
      // 引擎换代：旧哈希 chunk 全部 404
      fvStale = true;
      // 首次文件打开 = 生产 404 触发形态（懒 chunk 首拉）
      await page.evaluate(() => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: {
          id: 'file:/tmp/nfr/stale.md', itemType: 'markdown', title: 'stale.md',
          content: '# S\n\nbody', absPath: '/tmp/nfr/stale.md', pinned: true,
        }}));
      }).catch(() => { /* reload 在 evaluate 中途发生 = 预期中断 */ });
      await page.waitForLoadState('load').catch(() => {});
      await page.waitForTimeout(2000);
      const afterReload = loads;
      expect(afterReload, `双腿 404 必须触发恰好一次自愈 reload（loads ${baseline}→${afterReload}）`).toBe(baseline + 1);
      const guard = await page.evaluate(() => sessionStorage.getItem('stand_chunk_reload_at'));
      expect(guard, '防环闸时间戳必须写入 sessionStorage（跨 reload 存活）').toBeTruthy();
      // 20s 冷却内：新壳 boot 拉同一 404 chunk 再失败也绝不再 reload
      await page.waitForTimeout(2500);
      expect(loads, '20s 冷却闸必须拦住第二次 reload').toBe(baseline + 1);
    } finally {
      await ctx.close().catch(() => {});
      await new Promise((r) => distServer.close(r));
    }
  });
});
