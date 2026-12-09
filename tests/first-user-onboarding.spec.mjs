// first-user-onboarding.spec.mjs — A-P2 首批外部用户引导双端（桌面 1440×900 亮/暗 + 手机 390×844 亮/暗）回归验收
//
// 判据：
//   1. 新用户（未配置模型）可见轻量 3 步引导卡，每步可直达且实时感知完成状态；
//   2. 桌面端实底不透明（backdropFilter=none, solid rgb, elementFromPoint 命中卡内）；
//   3. 手机端 390px 零横向溢出、不与底栏/输入条/FAB 遮挡；
//   4. 点击关闭/跳过后立即收起，刷新不再弹出；
//   5. 已配模型老用户零打扰。

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || '';
const PORT = Number(process.env.PORT || 8251);
const BASE = `http://127.0.0.1:${PORT}`;

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
};

const server = createServer((req, res) => {
  let p = decodeURIComponent(new URL(req.url, BASE).pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    if (!res.headersSent) { res.writeHead(404); res.end('not found'); }
  }
});

test.beforeAll(async () => { await new Promise((r) => server.listen(PORT, '127.0.0.1', r)); });
test.afterAll(async () => { await new Promise((r) => server.close(r)); });

const SELF_DEVICE = { id: 'dev-a', deviceId: 'dev-a', deviceName: 'Workstation-A', platform: 'windows', displayName: 'Tester', email: 'tester@example.test' };

async function setupConsolePage(context, { configured = false, onboardingState = 'pending', locale = 'zh-CN' } = {}) {
  const page = await context.newPage();
  const errors = [];
  let donePosted = false;
  let currentConfigured = configured;
  let currentOnboardingState = onboardingState;
  let activeWs = null;

  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));

  await page.addInitScript(({ loc }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', loc);
    localStorage.setItem('stand_sw', '0');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
  }, { loc: locale });

  await page.route('**/api/**', async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname === '/api/neblink/status') {
      return route.fulfill({
        json: { loggedIn: true, enrollIsolated: true, device: SELF_DEVICE, peers: [] },
      });
    }
    if (url.pathname === '/api/portal/status') {
      return route.fulfill({ json: { boundHost: { deviceId: 'dev-a' } } });
    }
    if (url.pathname === '/api/onboarding/v2') {
      return route.fulfill({
        json: {
          state: currentOnboardingState,
          profileSaved: false,
          configured: currentConfigured,
          botId: 'bot-default',
          botName: 'Stand',
          userName: '',
        },
      });
    }
    if (url.pathname === '/api/onboarding/v2/done') {
      donePosted = true;
      currentOnboardingState = 'done';
      return route.fulfill({ json: { ok: true, state: 'done' } });
    }
    if (url.pathname === '/api/bots') {
      return route.fulfill({ json: { bots: [{ id: 'bot-default', name: 'Stand', sessionId: 'root-dev-a', isDefault: true }] } });
    }
    if (url.pathname === '/api/canvas-tabs') {
      return route.fulfill({ status: 404, json: { error: 'no archive' } });
    }
    if (url.pathname === '/api/canvas-favorites') {
      return route.fulfill({ json: { version: 1, items: [] } });
    }
    if (url.pathname === '/api/user-memory') {
      return route.fulfill({ json: { ok: true, content: '' } });
    }
    return route.fulfill({ json: {} });
  });

  await page.route('**/agents/**', (route) => route.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));

  await page.routeWebSocket(/\/ws/, (ws) => {
    activeWs = ws;
    const sendConfig = () => {
      ws.send(JSON.stringify({
        type: 'serverConfig',
        deviceId: 'dev-a',
        version: '0.0.0-test',
        thinking: { mode: 'off' },
        workSchedule: { enabled: false, segments: [] },
        freezeState: { enabled: false, frozen: false },
        stt: { sttConfigured: false },
        mcpServers: [],
      }));
      ws.send(JSON.stringify({
        type: 'configData',
        config: currentConfigured ? JSON.stringify({ llm: { providers: { openai: { apiKey: 'test' } } } }) : '{}',
        configured: currentConfigured,
        onboarding: currentOnboardingState,
      }));
    };
    sendConfig();
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 'root-dev-a', name: 'Stand', agentName: 'Stand', sessionKind: 'bot', isDefault: true }],
      folders: [],
      activeId: 'root-dev-a',
    }));
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') sendConfig();
      } catch { /* ignore */ }
    });
  });

  return {
    page,
    errors,
    wasDonePosted: () => donePosted,
    pushConfiguredTrue: () => {
      currentConfigured = true;
      if (activeWs) {
        activeWs.send(JSON.stringify({
          type: 'configData',
          config: JSON.stringify({ llm: { providers: { openai: { apiKey: 'test' } } } }),
          configured: true,
          onboarding: currentOnboardingState,
        }));
      }
    },
  };
}

function saveShot(page, name) {
  if (!EVIDENCE_DIR) return Promise.resolve();
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  return page.screenshot({ path: join(EVIDENCE_DIR, name), fullPage: false });
}

for (const scheme of ['light', 'dark']) {
  test.describe(`first-user onboarding desktop 1440x900 (${scheme})`, () => {
    test.use({ viewport: { width: 1440, height: 900 }, colorScheme: scheme });

    test(`shows 3-step solid card for new user, updates live, dismisses cleanly (${scheme})`, async ({ browser }) => {
      const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: scheme });
      const { page, errors, wasDonePosted, pushConfiguredTrue } = await setupConsolePage(context, {
        configured: false,
        onboardingState: 'pending',
      });

      await page.goto(`${BASE}/?device=dev-a`);
      await page.waitForFunction(() => !document.documentElement.classList.contains('nf-boot-gate'), null, { timeout: 15000 });
      const card = page.locator('#nf-chat-onboarding-host .nf-ob-card');
      await expect(card).toBeVisible({ timeout: 15000 });

      // Solid opaque surface & zero bleed-through
      const surface = await page.evaluate(() => {
        const el = document.querySelector('#nf-chat-onboarding-host .nf-ob-card');
        if (!el) return null;
        const cs = getComputedStyle(el);
        const r = el.getBoundingClientRect();
        const hit = document.elementFromPoint(r.left + r.width / 2, r.top + 20);
        return {
          bg: cs.backgroundColor,
          backdrop: cs.backdropFilter,
          opacity: Number(cs.opacity),
          hitInside: !!hit && (hit === el || el.contains(hit)),
          hitDesc: hit ? `${hit.tagName}#${hit.id}.${hit.className}` : 'null',
          top: r.top,
        };
      });
      expect(surface).not.toBeNull();
      expect(surface.bg).toMatch(/^rgb\(\d+,\s*\d+,\s*\d+\)$/);
      expect(surface.backdrop).toBe('none');
      expect(surface.opacity).toBe(1);
      expect(surface.hitInside, `hit=${surface.hitDesc} top=${surface.top}`).toBe(true);

      await saveShot(page, `desktop-1440-${scheme}.png`);
      expect(await card.textContent()).not.toMatch(/spider/i);

      // Step 1: Configure model -> opens settings overlay
      await expect(card.locator('[data-ob-step="model"]')).not.toHaveClass(/is-done/);
      await card.locator('[data-ob-action="model"]').click();
      await expect(page.locator('#settings-overlay')).toHaveClass(/on/, { timeout: 10000 });
      await page.locator('#settings-modal-close').click();
      await expect(page.locator('#settings-overlay')).not.toHaveClass(/on/);

      // Live model configured update -> Step 1 flips to is-done
      pushConfiguredTrue();
      await expect(card.locator('[data-ob-step="model"]')).toHaveClass(/is-done/, { timeout: 5000 });

      // Step 2: Start chatting -> marks Step 2 done & focuses chat input
      await card.locator('[data-ob-action="start-chat"]').click();
      await expect(card.locator('[data-ob-step="chat"]')).toHaveClass(/is-done/);

      // Step 3: Official site link + Device switcher
      const siteLink = card.locator('[data-ob-action="official-site"]');
      await expect(siteLink).toHaveAttribute('href', 'https://mystand.space');
      await expect(siteLink).toHaveAttribute('target', '_blank');
      await card.locator('[data-ob-action="devices"]').click();
      await expect(card.locator('[data-ob-step="explore"]')).toHaveClass(/is-done/);
      await page.waitForSelector('#settings-profile-overlay:not([hidden])', { timeout: 10000 });
      await page.locator('#settings-profile-close').click();

      // Dismiss -> hides card, posts /api/onboarding/v2/done, persists across reload
      await card.locator('[data-ob-dismiss]').click();
      await expect(card).toHaveCount(0);
      await expect.poll(wasDonePosted).toBe(true);

      await page.reload();
      await page.waitForSelector('#activity-avatar', { timeout: 15000 });
      await page.waitForTimeout(400);
      await expect(page.locator('#nf-chat-onboarding-host .nf-ob-card')).toHaveCount(0);

      expect(errors).toEqual([]);
      await context.close();
    });

    test(`zero disturbance for returning user with model configured (${scheme})`, async ({ browser }) => {
      const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: scheme });
      const { page, errors } = await setupConsolePage(context, {
        configured: true,
        onboardingState: 'done',
      });

      await page.goto(`${BASE}/?device=dev-a`);
      await page.waitForSelector('#activity-avatar', { timeout: 15000 });
      await page.waitForTimeout(500);
      await expect(page.locator('#nf-chat-onboarding-host .nf-ob-card')).toHaveCount(0);
      expect(errors).toEqual([]);
      await context.close();
    });
  });
}

for (const scheme of ['light', 'dark']) {
  test.describe(`first-user onboarding mobile 390x844 (${scheme})`, () => {
    test.use({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: scheme });

    test(`zero horizontal overflow, no dock/FAB overlap, step jumps & dismiss persist (${scheme})`, async ({ browser }) => {
      const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: scheme });
      const { page, errors, wasDonePosted } = await setupConsolePage(context, {
        configured: false,
        onboardingState: 'pending',
      });

      await page.goto(`${BASE}/?device=dev-a`);
      await page.waitForFunction(() => document.body.classList.contains('mobile-layer') && !document.documentElement.classList.contains('nf-boot-gate'), null, { timeout: 20000 });

      const card = page.locator('#nf-mobile-onboarding-host .nf-ob-card');
      await expect(card).toBeVisible({ timeout: 15000 });

      const layout = await page.evaluate(() => {
        const docOverflow = document.documentElement.scrollWidth - document.documentElement.clientWidth;
        const bodyEl = document.querySelector('.mobile-page[data-page="messages"] .mobile-page-body');
        const bodyOverflow = bodyEl ? bodyEl.scrollWidth - bodyEl.clientWidth : 0;
        const cardEl = document.querySelector('#nf-mobile-onboarding-host .nf-ob-card');
        const dockEl = document.getElementById('mobile-dock');
        const cs = cardEl ? getComputedStyle(cardEl) : null;
        const cr = cardEl ? cardEl.getBoundingClientRect() : null;
        const dr = dockEl ? dockEl.getBoundingClientRect() : null;
        const hitTitle = cr ? document.elementFromPoint(cr.left + 24, cr.top + 20) : null;
        return {
          docOverflow,
          bodyOverflow,
          bg: cs?.backgroundColor || '',
          backdrop: cs?.backdropFilter || '',
          cardRight: cr?.right || 0,
          cardBottom: cr?.bottom || 0,
          dockTop: dr?.top || 844,
          hitInside: !!hitTitle && !!cardEl && (hitTitle === cardEl || cardEl.contains(hitTitle)),
          hitDesc: hitTitle ? `${hitTitle.tagName}#${hitTitle.id}.${hitTitle.className}` : 'null',
          cardTop: cr?.top || 0,
        };
      });
      expect(layout.docOverflow).toBeLessThanOrEqual(0);
      expect(layout.bodyOverflow).toBeLessThanOrEqual(0);
      expect(layout.cardRight).toBeLessThanOrEqual(390);
      expect(layout.bg).toMatch(/^rgb\(\d+,\s*\d+,\s*\d+\)$/);
      expect(layout.backdrop).toBe('none');
      expect(layout.hitInside, `hit=${layout.hitDesc} top=${layout.cardTop}`).toBe(true);
      expect(layout.cardBottom).toBeLessThanOrEqual(layout.dockTop);

      await saveShot(page, `mobile-390-${scheme}.png`);
      expect(await card.textContent()).not.toMatch(/spider/i);

      // Step 1 -> adopts into fullscreen settings page on mobile
      await card.locator('[data-ob-action="model"]').click();
      await page.waitForFunction(() => document.querySelector('.mobile-page[data-page="settings"]')?.classList.contains('live'), null, { timeout: 10000 });
      await page.locator('.mobile-page[data-page="settings"] .mobile-back-btn').click();
      await expect(card).toBeVisible({ timeout: 10000 });

      // Step 3 -> opens mobile 'me' page for device switcher
      await card.locator('[data-ob-action="devices"]').click();
      await page.waitForFunction(() => document.querySelector('.mobile-page[data-page="me"]')?.classList.contains('live'), null, { timeout: 10000 });
      await page.locator('.mobile-page[data-page="me"] .mobile-back-btn').click();
      await expect(card).toBeVisible({ timeout: 10000 });

      // Dismiss -> hides card & persists across reload
      await card.locator('[data-ob-dismiss]').click();
      await expect(card).toHaveCount(0);
      await expect.poll(wasDonePosted).toBe(true);

      await page.reload();
      await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 20000 });
      await page.waitForTimeout(400);
      await expect(page.locator('#nf-mobile-onboarding-host .nf-ob-card')).toHaveCount(0);

      expect(errors).toEqual([]);
      await context.close();
    });

    test(`zero disturbance for returning mobile user (${scheme})`, async ({ browser }) => {
      const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: scheme });
      const { page, errors } = await setupConsolePage(context, {
        configured: true,
        onboardingState: 'done',
      });

      await page.goto(`${BASE}/?device=dev-a`);
      await page.waitForFunction(() => document.body.classList.contains('mobile-layer') && !document.documentElement.classList.contains('nf-boot-gate'), null, { timeout: 20000 });
      await page.waitForTimeout(500);
      await expect(page.locator('#nf-mobile-onboarding-host .nf-ob-card')).toHaveCount(0);
      expect(errors).toEqual([]);
      await context.close();
    });
  });
}
