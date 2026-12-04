// canvas-md-card-render.spec.mjs — Canvas 打开 Markdown 文档卡片渲染回归 spec。
// 零端口静态服务 + mock WS，走真实入口：会话内 .md 文件卡点击 → Canvas 打开渲染。
// 覆盖：桌面（1440x960）+ 手机（390x844），纯 Markdown/代码块/表格/数学式 + 相对路径图片，
// 断言 .canvas-md-viewer 渲染成功、图片加载成功、无 .canvas-error、无 pageerror / console.error。
//
// 运行：
//   node node_modules/@playwright/test/cli.js test tests/canvas-md-card-render.spec.mjs --workers=1
// 截图：
//   SHOTS_DIR=D:/stand-tmp/stand-canvas-md-render-20261204 node node_modules/@playwright/test/cli.js test tests/canvas-md-card-render.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const SHOTS_DIR = process.env.SHOTS_DIR || '';

// 1x1 PNG 夹具字节
const PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const MD_CONTENT = [
  '# Canvas Markdown 回归验证',
  '',
  '这是一段正文，包含 **加粗** 与 `行内代码`。',
  '',
  '```js',
  'const sum = (a, b) => a + b;',
  '```',
  '',
  '| 列 A | 列 B |',
  '| --- | --- |',
  '| 1 | 2 |',
  '',
  '行内数学式：$E = mc^2$',
  '',
  '![示例图片](./pic.png)',
  '',
].join('\n');

let server;
let baseUrl = '';

test.beforeAll(async () => {
  server = createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.endsWith('/agent.json') || p === '/api/static-manifest') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end('{}');
      return;
    }
    const file = join(WEB_DIR, p);
    if (!file.startsWith(WEB_DIR)) {
      res.writeHead(403);
      res.end();
      return;
    }
    try {
      const body = readFileSync(file);
      res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
      res.end(body);
    } catch {
      res.writeHead(404);
      res.end('not found');
    }
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  baseUrl = `http://127.0.0.1:${server.address().port}`;
  if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });
});

test.afterAll(async () => {
  await new Promise((r) => server.close(r));
});

async function runScenario(browser, { name, width, height, theme }) {
  const ctx = await browser.newContext({ viewport: { width, height } });
  await ctx.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', th);
    localStorage.setItem('stand_theme', th);
    localStorage.setItem('stand_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  }, theme);

  const page = await ctx.newPage();
  const pageErrors = [];
  const consoleErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e.message || e)));
  page.on('console', (m) => {
    if (m.type() === 'error') consoleErrors.push(m.text());
  });

  await page.route('**/api/**', async (route) => {
    const u = new URL(route.request().url());
    if (u.pathname === '/api/nf-ticket') {
      let tickets = {};
      try {
        const post = route.request().postDataBuffer();
        const j = post ? JSON.parse(post.toString('utf8')) : {};
        for (const k of Object.keys(j.paths || {})) {
          tickets[k] = { t: 'e2e-ticket', exp: Date.now() + 1800000, size: PNG.length };
        }
      } catch {}
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets }) });
    }
    if (u.pathname === '/api/nf-file') {
      const reqPath = u.searchParams.get('path') || '';
      if (reqPath.endsWith('.png')) {
        return route.fulfill({ status: 200, contentType: 'image/png', body: PNG });
      }
      return route.fulfill({ status: 200, contentType: 'text/markdown; charset=utf-8', body: MD_CONTENT });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, hasMore: false, offset: 0, messages: [] }));
      }
      if (m.type === 'pop.readFile') {
        ws.send(JSON.stringify({
          type: 'fileContent',
          path: m.path,
          absPath: m.path,
          itemType: 'markdown',
          fileName: 'test.md',
          content: MD_CONTENT,
          size: MD_CONTENT.length,
        }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 's1', agentName: 'Nebula', title: 'MD Render Check', updatedAt: Date.now() }],
      activeId: 's1',
      folders: [],
    }));
  });

  await page.goto(`${baseUrl}/index.html`);
  await page.waitForFunction(() => !document.documentElement.classList.contains('nf-boot-gate'), null, { timeout: 15000 });
  if (theme === 'dark') {
    await page.evaluate(() => {
      document.documentElement.dataset.theme = 'dark';
      document.documentElement.classList.add('dark');
    });
  } else {
    await page.evaluate(() => {
      document.documentElement.dataset.theme = 'light';
      document.documentElement.classList.remove('dark');
    });
  }

  await page.evaluate(async () => {
    const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
    const row = buildPopArtifactRow({
      items: [{ kind: 'file', name: 'test.md', path: 'docs/test.md', size: 120 }],
    });
    row.dataset.testid = 'pop-md-row';
    document.getElementById('chat')?.appendChild(row);
  });

  const card = page.locator('[data-testid="pop-md-row"] .file-card').first();
  await expect(card).toBeVisible({ timeout: 5000 });
  await card.click();

  const viewer = page.locator('.canvas-md-viewer').first();
  await expect(viewer).toBeVisible({ timeout: 10000 });
  await expect(viewer).toContainText('Canvas Markdown 回归验证');
  await expect(viewer).toContainText('const sum = (a, b) => a + b;');
  await expect(viewer.locator('table')).toBeVisible();
  await expect(page.locator('.canvas-error')).toHaveCount(0);

  // 等待内嵌图片加载完成
  await page.waitForFunction(() => {
    const imgs = [...document.querySelectorAll('.canvas-md-viewer img')];
    return imgs.length > 0 && imgs.every((img) => img.complete && img.naturalWidth > 0);
  }, null, { timeout: 10000 });

  if (SHOTS_DIR) {
    await page.screenshot({ path: join(SHOTS_DIR, `${name}-${theme}.png`) });
  }

  expect(pageErrors, `${name}-${theme} pageErrors`).toEqual([]);
  expect(consoleErrors, `${name}-${theme} consoleErrors`).toEqual([]);

  await ctx.close();
}

test.describe('Canvas Markdown card render regression', () => {
  test('desktop light & dark render .md card without console error', async ({ browser }) => {
    await runScenario(browser, { name: 'desktop', width: 1440, height: 960, theme: 'light' });
    await runScenario(browser, { name: 'desktop', width: 1440, height: 960, theme: 'dark' });
  });

  test('mobile light & dark render .md card without console error', async ({ browser }) => {
    await runScenario(browser, { name: 'mobile', width: 390, height: 844, theme: 'light' });
    await runScenario(browser, { name: 'mobile', width: 390, height: 844, theme: 'dark' });
  });
});
