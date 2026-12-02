// drop-graph-view.spec.mjs — 控制台图谱显示功能下线验收（桌面/手机导航、路由、i18n、负控）
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { extname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const ROOT = resolve(fileURLToPath(new URL('..', import.meta.url)));
const WEB = join(ROOT, 'src/main/resources/web');
const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

function startServer() {
  return new Promise((res) => {
    const srv = createServer(async (req, resp) => {
      const urlPath = (req.url || '/').split('?')[0];
      const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
      const full = join(WEB, rel);
      try {
        const data = await readFile(full);
        resp.writeHead(200, { 'Content-Type': MIME[extname(full)] || 'application/octet-stream' });
        resp.end(data);
      } catch {
        resp.writeHead(404);
        resp.end('Not found');
      }
    });
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      res({ srv, base: `http://127.0.0.1:${addr.port}` });
    });
  });
}

function assert(cond, msg) {
  if (!cond) throw new Error(`ASSERTION FAILED: ${msg}`);
}

const { srv, base } = await startServer();
const browser = await chromium.launch({ headless: true });

try {
  // 1. Desktop check (including features.wikiGraph: true in configData to prove seal/flag cannot revive it)
  {
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await ctx.newPage();
    await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
    await page.routeWebSocket(/\/ws/, (ws) => {
      ws.send(JSON.stringify({
        type: 'configData',
        config: JSON.stringify({ features: { wikiGraph: true } }),
        configured: true,
        onboarding: 'done',
        models: [],
        defaults: {},
      }));
      ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [{ id: 's1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }],
        activeId: 's1',
        folders: [],
      }));
      ws.onMessage((raw) => {
        let m; try { m = JSON.parse(raw); } catch { return; }
        if (m.type === 'getHistory') {
          ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
        }
      });
    });

    await page.goto(`${base}/index.html`);
    await page.waitForSelector('#activity-bar #projects-btn');
    await page.waitForTimeout(300);

    const ids = await page.$$eval('#activity-bar > *', (els) =>
      els.filter((e) => e.tagName !== 'SCRIPT').map((e) => e.id || e.className),
    );
    const expectedOrder = [
      'activity-avatar',
      'messages-btn',
      'contacts-btn',
      'social-btn',
      'favorites-btn',
      'activity-spacer',
      'files-btn',
      'projects-btn',
      'agents-btn',
      'usage-btn',
      'settings-btn',
    ];
    assert(
      JSON.stringify(ids) === JSON.stringify(expectedOrder),
      `Desktop activity-bar order mismatch: got ${JSON.stringify(ids)}`,
    );
    assert(
      (await page.locator('#wiki-btn').count()) === 0,
      'Desktop #wiki-btn must not exist in DOM',
    );
    const nextId = await page.$eval('#projects-btn', (el) => el.nextElementSibling?.id || '');
    assert(nextId === 'agents-btn', `No empty slot allowed between projects-btn and agents-btn (got next=${nextId})`);

    const wikiJsRes = await page.evaluate(async () => {
      const r = await fetch('/js/wikiGraph.js');
      return r.status;
    });
    assert(wikiJsRes === 404, `wikiGraph.js must be 404, got ${wikiJsRes}`);

    console.log('PASS desktop-nav-and-route: #wiki-btn absent, no gap, wikiGraph.js 404');
    await ctx.close();
  }

  // 2. Mobile check (workbench hub rows & PAGES)
  {
    const ctx = await browser.newContext({
      viewport: { width: 390, height: 844 },
      isMobile: true,
      hasTouch: true,
    });
    const page = await ctx.newPage();
    await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
    await page.routeWebSocket(/\/ws/, (ws) => {
      ws.send(JSON.stringify({
        type: 'configData',
        config: JSON.stringify({ features: { wikiGraph: true } }),
        configured: true,
        onboarding: 'done',
        models: [],
        defaults: {},
      }));
      ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [{ id: 's1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }],
        activeId: 's1',
        folders: [],
      }));
      ws.onMessage((raw) => {
        let m; try { m = JSON.parse(raw); } catch { return; }
        if (m.type === 'getHistory') {
          ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
        }
      });
    });

    await page.goto(`${base}/index.html`);
    await page.waitForSelector('#mobile-dock .dock-key[data-dock="workbench"]');
    await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
    await page.waitForTimeout(300);

    const hubRows = await page.evaluate(() =>
      [...document.querySelectorAll('.mf-hub-row')].map((r) => r.getAttribute('data-hub-page')),
    );
    const expectedRows = ['favorites', 'projects', 'plugins', 'usage', 'reminder', 'daemon', 'background', 'settings'];
    assert(
      JSON.stringify(hubRows) === JSON.stringify(expectedRows),
      `Mobile workbench hub rows mismatch: got ${JSON.stringify(hubRows)}`,
    );

    const hasGraphPage = await page.evaluate(async () => {
      const { PAGES } = await import('/js/mobile/navController.js');
      return PAGES.some((p) => p.id === 'graph' || p.tabId === 'wiki-graph');
    });
    assert(!hasGraphPage, 'Mobile PAGES must not contain graph or wiki-graph');
    assert((await page.locator('.mobile-page[data-page="graph"]').count()) === 0, '.mobile-page[data-page="graph"] must not exist');

    console.log('PASS mobile-nav-and-route: workbench hub rows & PAGES free of graph');
    await ctx.close();
  }

  // 3. i18n parity + retained data-layer keys
  {
    const { default: zh } = await import(pathToFileURL(join(WEB, 'js/locales/zh-CN.js')).href);
    const { default: en } = await import(pathToFileURL(join(WEB, 'js/locales/en.js')).href);
    const zhWikiKeys = Object.keys(zh).filter((k) => k.startsWith('wiki.')).sort();
    const enWikiKeys = Object.keys(en).filter((k) => k.startsWith('wiki.')).sort();
    assert(
      JSON.stringify(zhWikiKeys) === JSON.stringify(enWikiKeys),
      'zh-CN.js and en.js must have identical wiki.* key sets',
    );
    assert(!('wiki.tabTitle' in zh) && !('wiki.tabTitle' in en), 'wiki.tabTitle must be removed');
    assert(!('wiki.openGraphForDoc' in zh) && !('wiki.openGraphForDoc' in en), 'wiki.openGraphForDoc must be removed');
    assert('wiki.backlinks' in zh, 'wiki.backlinks must be retained');
    assert('wiki.unresolved' in zh, 'wiki.unresolved must be retained');
    assert('wiki.backToSource' in zh, 'wiki.backToSource must be retained');
    console.log('PASS i18n-parity: zh-CN and en keys match; graph-view keys dropped, data-layer keys kept');
  }
} finally {
  await browser.close();
  srv.close();
}
