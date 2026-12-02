// canvas-tab-no-auto.spec.mjs — Canvas 标签页免自动切换批验收（2026-12-01，
// 作者令「只有人主动操作才切换（改变当前激活标签），其它情况一律不自动切」）。
//
// 运行：node node_modules/@playwright/test/cli.js test tests/canvas-tab-no-auto.spec.mjs --workers=1
// 自足 mock：静态服务 web/ 真源 + WS mock（照抄 canvas-loading-stale.spec.mjs 跑法）。
//
// 被中和的自动路径（每条都有「触发自动事件 → 激活标签不变」断言，修前红修后绿）：
//   N1 askEditApplied（ask 回复中 ask_edit/ask_write 落盘回执 → 审阅页签）：
//      修前 openTab 必激活（= 作者报的「ask 回复完成后自动切换标签页」）；
//      修后后台落地（openTab background）+ 未读点，人点签（setActiveTab）才切。
//   N2 askState 回放（重载/换端播种审阅态）：同上，后台落地不抢激活。
//   N3 AskUserQuestion canvas 预览自动腿（backgroundOpen）：修前 probe(pop.readFile)
//      + 自动 openAskCanvas 双请求都经 explorer 全局腿建签+激活+开面板；修后唯一
//      WS 腿 = 后台占位签（未读点、不激活不开面板），应答按认领账静默重渲；
//      人点「查看对比」（无 background 的显式腿）才激活。
//   N3b 后台占位签 error 应答 → 呈现失败收签（不残留错误背景签，激活不动）。
//   N4 popFile 推送不建签（canvas-reg 批 2026-12-01 既有闸，本支不许回退——双向断言）。
//   N5 人主动照旧：点标签（真实 DOM click）→ 切换；setActiveTab → 切换 + 未读清。
import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock } from './nf-ticket-mock.mjs';

// 共享浏览器缓存只有完整 chromium-1255（无 headless-shell-1255）——本 spec 固定
// 走完整版（headless=new），不动 playwright.config.mjs（全量 spec 共用权威配置）。
test.use({ channel: 'chromium' });

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8291);
const BASE = `http://127.0.0.1:${PORT}`;

const MD_A = `# Alpha\n\n${Array.from({ length: 24 }, (_, i) => `A${i + 1}: body`).join('\n\n')}\n`;
const MD_CMP = `# Compare\n\n${Array.from({ length: 24 }, (_, i) => `C${i + 1}: body`).join('\n\n')}\n`;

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

/** boot: web 真源 + WS mock；files 控制 pop.readFile 应答（error 字段在帧上原样回）。 */
async function bootPage(browser, { files = {} } = {}) {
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
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      if (m.type === 'pop.readFile' && files[m.path] !== undefined) {
        const f = files[m.path];
        const frame = {
          type: 'fileContent', path: m.path, absPath: m.path,
          ...(f.error ? { error: f.error } : {}),
          ...(f.content !== undefined ? { content: f.content } : {}),
          itemType: f.itemType || 'code', fileName: m.path.split('/').pop(),
          size: f.size ?? (f.content ? f.content.length : 0),
        };
        ws.send(JSON.stringify(frame));
      }
      if (m.type === 'tabsData') ws.send(JSON.stringify({ type: 'tabsDataAck', ok: true }));
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { timeout: 20000 });
  return { ctx, page, errors };
}

const activeTabId = (page) => page.evaluate(() => document.querySelector('.canvas-tab.active')?.dataset?.tabId || null);
/** 开一个 md 签（带内容直接渲染，workspace-open-item 显式腿 = 人主动语义）。 */
async function openMdTab(page, absPath, content, title) {
  await page.evaluate(({ absPath, content, title }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + absPath, itemType: 'markdown', title, content, absPath, pinned: true },
    }));
  }, { absPath, content, title });
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${absPath}"] .canvas-md-viewer`, { timeout: 15000 });
}
const reviewHunks = () => [{ id: 'h1', oldStart: 1, oldCount: 1, newStart: 1, newCount: 1 }];

// ════ N1：askEditApplied 落盘回执 → 审阅页签后台落地 ═══
test.describe('N1 ask edit applied', () => {
  test('N1 applied frame lands review tab in background: activation unchanged, unread dot; user click switches & clears', async ({ browser }) => {
    const { ctx, page, errors } = await bootPage(browser);
    await openMdTab(page, '/tmp/cta/a.md', MD_A, 'a.md');
    expect(await activeTabId(page)).toBe('file:/tmp/cta/a.md');

    // 自动事件：askEditApplied 帧消费（askDock → askEditReview.consumeApplied 同一入口）
    await page.evaluate(async () => {
      const m = await import('/js/askEditReview.js');
      m.consumeApplied({
        sessionId: 'ask-t1', path: '/tmp/cta/a.md', fileName: 'a.md',
        baseText: '# Alpha\nold line\n', currentText: '# Alpha\nnew line\n',
        hunks: [{ id: 'h1', oldStart: 1, oldCount: 1, newStart: 1, newCount: 1 }],
        count: 1, updatedAt: Date.now(),
      });
    });
    await page.waitForSelector('.canvas-tab[data-tab-id="askreview:ask-t1"]', { timeout: 10000, state: 'attached' });
    await page.waitForSelector('.canvas-tab-pane[data-tab-id="askreview:ask-t1"] .nf-ar-shell', { timeout: 10000, state: 'attached' });

    // 触发自动事件 → 激活标签不变
    expect(await activeTabId(page), 'N1: 落盘回执不得抢激活（作者报的「ask 回复完成后自动切换标签页」）')
      .toBe('file:/tmp/cta/a.md');
    // 后台呈现 = 未读标记
    const unread = await page.evaluate(() => document.querySelector('.canvas-tab[data-tab-id="askreview:ask-t1"]')?.classList.contains('nf-unread') || false);
    expect(unread, 'N1: 后台落地的审阅页签必须带未读标记').toBe(true);

    // 人主动（点签）→ 才切换；激活 = 已读，未读清除
    await page.evaluate(() => import('/js/canvas.js').then((m) => m.setActiveTab('askreview:ask-t1')));
    expect(await activeTabId(page), 'N1: 人主动点签必须切换（照旧）').toBe('askreview:ask-t1');
    const unreadAfter = await page.evaluate(() => document.querySelector('.canvas-tab[data-tab-id="askreview:ask-t1"]')?.classList.contains('nf-unread') || false);
    expect(unreadAfter, 'N1: 激活 = 已读，未读标记必须清除').toBe(false);
    expect(errors, `page errors: ${errors.join(' | ')}`).toEqual([]);
    await ctx.close();
  });
});

// ════ N2：askState 回放播种审阅态 → 后台落地 ═══
test.describe('N2 ask state replay', () => {
  test('N2 replayed review lands in background: activation unchanged, unread dot', async ({ browser }) => {
    const { ctx, page, errors } = await bootPage(browser);
    await openMdTab(page, '/tmp/cta/b.md', MD_A, 'b.md');
    expect(await activeTabId(page)).toBe('file:/tmp/cta/b.md');

    await page.evaluate(async () => {
      const m = await import('/js/askEditReview.js');
      m.consumeAskState({
        sessionId: 'ask-t2',
        review: {
          path: '/tmp/cta/b.md', fileName: 'b.md',
          baseText: '# B\nold\n', currentText: '# B\nnew\n',
          hunks: [{ id: 'h1', oldStart: 1, oldCount: 1, newStart: 1, newCount: 1 }],
          count: 1, updatedAt: Date.now(),
        },
      });
    });
    await page.waitForSelector('.canvas-tab[data-tab-id="askreview:ask-t2"]', { timeout: 10000, state: 'attached' });
    expect(await activeTabId(page), 'N2: askState 回放播种不得抢激活').toBe('file:/tmp/cta/b.md');
    const unread = await page.evaluate(() => document.querySelector('.canvas-tab[data-tab-id="askreview:ask-t2"]')?.classList.contains('nf-unread') || false);
    expect(unread, 'N2: 回放落地的审阅页签必须带未读标记').toBe(true);
    expect(errors).toEqual([]);
    await ctx.close();
  });
});

// ════ N3：askUser canvas 预览自动腿 → 后台占位签 ═══
test.describe('N3 askuser canvas preview', () => {
  test('N3 backgroundOpen lands placeholder silently; explicit click activates', async ({ browser }) => {
    const CMP = '/tmp/cta/cmp.md';
    const { ctx, page, errors } = await bootPage(browser, {
      files: { [CMP]: { content: MD_CMP, itemType: 'markdown' } },
    });
    await openMdTab(page, '/tmp/cta/a.md', MD_A, 'a.md');
    expect(await activeTabId(page)).toBe('file:/tmp/cta/a.md');

    // 自动事件：卡渲染时的后台预览腿（chat.js → openAskCanvas background → canvas.js backgroundOpen）
    await page.evaluate(({ absPath }) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: { id: 'askcanvas:' + absPath, itemType: '', title: 'cmp.md', content: '', absPath, backgroundOpen: true },
      }));
    }, { absPath: CMP });

    // 占位签后台落地 + 应答静默重渲
    await page.waitForSelector(`.canvas-tab[data-tab-id="askcanvas:${CMP}"]`, { timeout: 10000, state: 'attached' });
    await page.waitForSelector(`.canvas-tab-pane[data-tab-id="askcanvas:${CMP}"] .canvas-md-viewer`, { timeout: 15000, state: 'attached' });
    expect(await activeTabId(page), 'N3: 自动预览腿不得抢激活').toBe('file:/tmp/cta/a.md');
    const unread = await page.evaluate((sel) => document.querySelector(sel)?.classList.contains('nf-unread') || false, `.canvas-tab[data-tab-id="askcanvas:${CMP}"]`);
    expect(unread, 'N3: 后台预览占位签必须带未读标记').toBe(true);

    // 人主动（点「查看对比」= 无 background 的显式腿，应答腿激活）→ 才切换
    await page.evaluate(({ absPath }) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: { id: 'askcanvas:' + absPath, itemType: '', title: 'cmp.md', content: '', absPath },
      }));
    }, { absPath: CMP });
    await page.waitForFunction((tid) => document.querySelector('.canvas-tab.active')?.dataset?.tabId === tid, `askcanvas:${CMP}`, { timeout: 10000 });
    expect(await activeTabId(page), 'N3: 人点「查看对比」必须切换（照旧）').toBe(`askcanvas:${CMP}`);
    expect(errors).toEqual([]);
    await ctx.close();
  });

  test('N3b error answer collects never-rendered background placeholder; activation unchanged', async ({ browser }) => {
    const BAD = '/tmp/cta/missing.md';
    const { ctx, page, errors } = await bootPage(browser, {
      files: { [BAD]: { error: 'no such file' } },
    });
    await openMdTab(page, '/tmp/cta/a.md', MD_A, 'a.md');
    expect(await activeTabId(page)).toBe('file:/tmp/cta/a.md');

    await page.evaluate(({ absPath }) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: { id: 'askcanvas:' + absPath, itemType: '', title: 'missing.md', content: '', absPath, backgroundOpen: true },
      }));
    }, { absPath: BAD });
    // 占位签短暂出现后，error 应答把它收走（呈现失败不残留背景签）
    await page.waitForSelector(`.canvas-tab[data-tab-id="askcanvas:${BAD}"]`, { timeout: 10000, state: 'attached' });
    await page.waitForFunction((sel) => !document.querySelector(sel), `.canvas-tab[data-tab-id="askcanvas:${BAD}"]`, { timeout: 10000 });
    expect(await activeTabId(page), 'N3b: 失败的自动预览不得抢激活').toBe('file:/tmp/cta/a.md');
    expect(errors).toEqual([]);
    await ctx.close();
  });
});

// ════ N4：popFile 推送不建签（canvas-reg 既有闸，不许回退）════
test.describe('N4 pop push stays passive', () => {
  test('N4 popFile frame opens no tab and steals nothing', async ({ browser }) => {
    const { ctx, page, errors } = await bootPage(browser);
    await openMdTab(page, '/tmp/cta/a.md', MD_A, 'a.md');
    expect(await activeTabId(page)).toBe('file:/tmp/cta/a.md');
    // 直派 openWorkspaceItem（background=true = popFile 推送腿 :6080 的形态）
    await page.evaluate(async () => {
      const m = await import('/js/canvas.js');
      await m.openWorkspaceItem({
        id: 'file:/tmp/cta/pop.md', itemType: 'markdown', title: 'pop.md',
        content: '# Pop\n\nbody\n', absPath: '/tmp/cta/pop.md', background: true,
      });
    });
    await page.waitForTimeout(400);
    const popTab = await page.evaluate(() => !!document.querySelector('.canvas-tab[data-tab-id="file:/tmp/cta/pop.md"]'));
    expect(popTab, 'N4: popFile 推送腿不得建签（canvas-reg 裁定：用户点卡才开）').toBe(false);
    expect(await activeTabId(page), 'N4: popFile 推送不得抢激活').toBe('file:/tmp/cta/a.md');
    expect(errors).toEqual([]);
    await ctx.close();
  });
});

// ════ N5：人主动照旧 ═══
test.describe('N5 user actions unchanged', () => {
  test('N5 real tab-bar click switches; module open switches', async ({ browser }) => {
    const { ctx, page, errors } = await bootPage(browser);
    await openMdTab(page, '/tmp/cta/a.md', MD_A, 'a.md');
    await openMdTab(page, '/tmp/cta/b.md', MD_A, 'b.md');
    expect(await activeTabId(page)).toBe('file:/tmp/cta/b.md');
    // 真实 DOM 点击（标签条委托监听 = 人主动路径）
    await page.evaluate(() => {
      const el = [...document.querySelectorAll('.canvas-tab')].find((t) => t.dataset.tabId === 'file:/tmp/cta/a.md');
      el.click();
    });
    expect(await activeTabId(page), 'N5: 点标签必须切换（人主动照旧）').toBe('file:/tmp/cta/a.md');
    expect(errors).toEqual([]);
    await ctx.close();
  });
});
