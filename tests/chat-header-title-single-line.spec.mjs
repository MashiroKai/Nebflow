// chat-header-title-single-line.spec.mjs — 手机端对话顶栏标题胶囊严格单行省略回归门禁
//
// Run:
//   node node_modules/@playwright/test/cli.js test tests/chat-header-title-single-line.spec.mjs

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidDir = process.env.SINGLE_LINE_EVID_DIR
  || join(rootDir, '..', '..', 'tmp', 'fix-chat-header-title-single-line-20261208', 'evidence');

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

const SCENARIO_SESSIONS = [
  {
    id: 'temp-sess-scion',
    name: 'Anthropic的Scion是什么',
    sessionKind: 'temp',
    lastPreview: 'Scion 是 Anthropic 自研的版本控制系统',
    lastMessageAt: 1700000003000,
    updatedAt: 1700000003000,
  },
  {
    id: 'temp-sess-long',
    name: '超长临时会话标题测试绝对不允许折行到第二行',
    sessionKind: 'temp',
    lastPreview: '超长临时会话预览文本',
    lastMessageAt: 1700000002000,
    updatedAt: 1700000002000,
  },
  {
    id: 'bot-sess-long',
    name: '超长智能体Bot名称测试绝对不允许折行到第二行',
    sessionKind: 'bot',
    lastPreview: 'Bot 会话已就绪',
    lastMessageAt: 1700000001000,
    updatedAt: 1700000001000,
  },
];

const SCENARIO_BOTS = [
  {
    id: 'bot-long',
    name: '超长智能体Bot名称测试绝对不允许折行到第二行',
    intro: '长名称 Bot 测试',
    sessionId: 'bot-sess-long',
    avatar: { color: '#3b82f6', pattern: [] },
    isDefault: true,
    projectIds: [],
    plugins: [],
    updatedAt: 1700000001000,
  },
];

function rectsOverlap(a, b) {
  if (!a || !b || a.width === 0 || a.height === 0 || b.width === 0 || b.height === 0) return false;
  return !(a.right <= b.left || a.left >= b.right || a.bottom <= b.top || a.top >= b.bottom);
}

async function bootMobile(page, { width, height, scheme }) {
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
  }, scheme);

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    const method = route.request().method();

    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/projects') return route.fulfill({ json: { projects: [] } });
    if (p === '/api/plugins') return route.fulfill({ json: { plugins: [], rejected: [] } });
    if (p === '/api/models') return route.fulfill({ json: { models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] } });
    if (p === '/api/bots' && method === 'GET') return route.fulfill({ json: { bots: SCENARIO_BOTS } });
    if (p === '/api/onboarding/v2') return route.fulfill({ json: { state: 'done', configured: true, profileSaved: true } });
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });

    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"llm":{"providers":{"openai":{}}}}', configured: true,
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: SCENARIO_SESSIONS, folders: [], activeId: 'temp-sess-scion',
    }));

    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(String(raw)); } catch { return; }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
      else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: msg.sessionId,
          messages: [
            { type: 'user', text: 'anthropic的 scion是什么', timestamp: 1700000000001 },
            { type: 'ai', text: 'Scion 是 Anthropic 自研的版本控制系统，用来在内部 monorepo 上取代 git。', timestamp: 1700000000002 },
          ],
          total: 2,
          hasMore: false,
          offset: 0,
        }));
      } else if (msg.type === 'switchSession') {
        const s = SCENARIO_SESSIONS.find((x) => x.id === msg.sessionId) || SCENARIO_SESSIONS[0];
        ws.send(JSON.stringify({ type: 'sessionSwitched', sessionId: s.id, name: s.name, sessionKind: s.sessionKind }));
      } else if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
    });
    sendConfig();
    sendSessions();
  });

  await page.goto(`http://127.0.0.1/?v=${width}x${height}`);
  await page.waitForSelector('body.mobile-layer', { timeout: 15000 });
  await page.waitForSelector('#fm-conversations .bot-conv-row', { timeout: 15000 });
}

const VIEWPORTS = [
  { tag: '390x844', width: 390, height: 844 },
  { tag: '375x812', width: 375, height: 812 },
];

test.describe('手机端对话顶栏标题胶囊严格单行省略', () => {
  for (const vp of VIEWPORTS) {
    for (const scheme of ['light', 'dark']) {
      test(`${vp.tag} ${scheme}: 临时会话名与 Bot 名严格单行且不重叠`, async ({ browser }) => {
        const context = await browser.newContext({
          viewport: { width: vp.width, height: vp.height },
          deviceScaleFactor: 1,
          colorScheme: scheme,
        });
        const page = await context.newPage();
        try {
          await bootMobile(page, { width: vp.width, height: vp.height, scheme });

          for (const s of SCENARIO_SESSIONS) {
            const row = page.locator(`#fm-conversations .bot-conv-row[data-session-id="${s.id}"]`);
            await expect(row).toBeVisible({ timeout: 10000 });
            await row.click();

            const titleLoc = page.locator('.g2-chat-head > #session-name');
            await expect(titleLoc).toHaveText(s.name, { timeout: 10000 });
            await expect(titleLoc).toBeVisible();

            const metrics = await page.evaluate(() => {
              const nameEl = document.querySelector('.g2-chat-head > #session-name');
              const rect = nameEl.getBoundingClientRect();
              const cs = getComputedStyle(nameEl);
              const lineHeight = parseFloat(cs.lineHeight) || parseFloat(cs.fontSize) * 1.2;
              const padY = (parseFloat(cs.paddingTop) || 0) + (parseFloat(cs.paddingBottom) || 0);

              const box = (sel) => {
                const el = document.querySelector(sel);
                if (!el) return null;
                const s = getComputedStyle(el);
                if (s.display === 'none' || s.visibility === 'hidden' || el.hidden) return null;
                const b = el.getBoundingClientRect();
                return { left: b.left, right: b.right, top: b.top, bottom: b.bottom, width: b.width, height: b.height };
              };

              return {
                rect: { left: rect.left, right: rect.right, top: rect.top, bottom: rect.bottom, width: rect.width, height: rect.height },
                contentHeight: +(rect.height - padY).toFixed(2),
                lineHeight: +lineHeight.toFixed(2),
                whiteSpace: cs.whiteSpace,
                textOverflow: cs.textOverflow,
                overflowX: cs.overflowX,
                leftBtn: box('#bot-mobile-return-btn'),
                rightBtn: box('#bot-mobile-topbar-pill') || box('.mh-chrome-btn[data-chrome="search"]'),
                viewportW: window.innerWidth,
              };
            });

            expect(metrics.whiteSpace, `${s.id} whiteSpace`).toBe('nowrap');
            expect(metrics.textOverflow, `${s.id} textOverflow`).toBe('ellipsis');
            expect(metrics.overflowX, `${s.id} overflowX`).toBe('hidden');
            expect(metrics.contentHeight, `${s.id} single line height`).toBeLessThanOrEqual(metrics.lineHeight * 1.4);

            const centerX = (metrics.rect.left + metrics.rect.right) / 2;
            expect(Math.abs(centerX - metrics.viewportW / 2), `${s.id} centered`).toBeLessThanOrEqual(2);
            expect(rectsOverlap(metrics.rect, metrics.leftBtn), `${s.id} overlap leftBtn`).toBe(false);
            expect(rectsOverlap(metrics.rect, metrics.rightBtn), `${s.id} overlap rightBtn`).toBe(false);

            if (vp.tag === '390x844' && scheme === 'light' && s.id === 'temp-sess-scion') {
              mkdirSync(evidDir, { recursive: true });
              await page.screenshot({ path: join(evidDir, 'mobile-light-single-line-title.png') });
            }

            // Return to messages list before next session
            await page.locator('#bot-mobile-return-btn').click();
            await expect(row).toBeVisible({ timeout: 10000 });
          }
        } finally {
          await context.close();
        }
      });
    }
  }
});
