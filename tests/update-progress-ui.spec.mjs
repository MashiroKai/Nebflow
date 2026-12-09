// update-progress-ui.spec.mjs — 本地控制台更新过程可视反馈（进度条、分步清单、失败卡点+重试、stable/beta 频道）双端亮暗回归测试。
// Run: npx playwright test tests/update-progress-ui.spec.mjs

import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { mkdir, readFile } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB = resolve(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = 'D:/stand/stand/.stand/tmp/update-progress-ui-20261209/evidence';
const PHONE = { width: 390, height: 844 };
const DESK = { width: 1280, height: 800 };

const MIME = {
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.html': 'text/html',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

function startServer() {
  return new Promise((resolveDone) => {
    const server = createServer(async (req, res) => {
      try {
        let p = decodeURIComponent(new URL(req.url, 'http://x').pathname);
        if (p === '/') p = '/index.html';
        const file = resolve(join(WEB, p));
        if (!file.startsWith(WEB)) { res.writeHead(403); res.end(); return; }
        const data = await readFile(file);
        res.writeHead(200, { 'content-type': MIME[extname(file)] || 'application/octet-stream' });
        res.end(data);
      } catch {
        res.writeHead(404);
        res.end('not found');
      }
    });
    server.listen(0, '127.0.0.1', () => resolveDone(server));
  });
}

let server;
let base = '';
test.beforeAll(async () => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  server = await startServer();
  base = `http://127.0.0.1:${server.address().port}`;
});
test.afterAll(async () => { server?.close(); });

async function bootPage(page, { viewport = DESK, colorScheme = 'light', locale = 'zh-CN' } = {}) {
  const version = '2026.12.09-beta.3';
  await page.setViewportSize(viewport);
  await page.emulateMedia({ colorScheme });
  await page.addInitScript((l) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', l);
    localStorage.setItem('neblink_locale', l);
  }, locale);

  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route('**/api/neblink/status', (r) => r.fulfill({ json: { loggedIn: false, device: null, peers: [] } }));

  const frames = [];
  let wsSend = () => {};
  await page.routeWebSocket(/\/ws/, (ws) => {
    wsSend = (obj) => ws.send(JSON.stringify(obj));
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      frames.push(m);
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      } else if (m.type === 'checkUpdate') {
        const ch = m.channel === 'beta' || m.beta === true ? 'beta' : 'stable';
        const latest = ch === 'beta' ? '2026.12.09-beta.4' : '2026.12.10';
        ws.send(JSON.stringify({
          type: 'updateCheckResult',
          channel: ch,
          beta: ch === 'beta',
          currentVersion: version,
          latestVersion: latest,
          hasUpdate: true,
          releaseName: latest,
        }));
      }
    });
    ws.send(JSON.stringify({
      type: 'serverConfig',
      version,
      channel: 'beta',
      features: { neblink: false },
    }));
  });

  await page.goto(base, { waitUntil: 'networkidle' });
  return { frames, wsSend: (obj) => wsSend(obj) };
}

async function openAboutSettings(page, viewport) {
  if (viewport.width <= 768) {
    await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      nav.activateNav();
      await new Promise((r) => setTimeout(r, 250));
      nav.pushPage('settings');
    });
  } else {
    await page.locator('#settings-btn').click();
  }
  await page.waitForSelector('#settings-content [data-panel-group="about"]', { timeout: 10000 });
  const aboutHeader = page.locator('#settings-content .about-version');
  await aboutHeader.scrollIntoViewIfNeeded();
  await expect(page.locator('#about-update-block')).toBeVisible();
  await expect(page.locator('#btn-do-update')).toBeEnabled();
}

test('desktop light: downloading progress bar + step list + completion', async ({ page }) => {
  const { frames, wsSend } = await bootPage(page, { viewport: DESK, colorScheme: 'light' });
  await openAboutSettings(page, DESK);

  await page.locator('#update-channel-select').selectOption('stable');
  await expect(page.locator('#update-status')).toContainText('2026.12.10');

  await page.locator('#btn-do-update').click();
  await expect.poll(() => frames.some((f) => f.type === 'doUpdate' && f.channel === 'stable')).toBe(true);

  wsSend({
    type: 'updateProgress',
    phase: 'updating',
    step: 'downloading',
    stepIndex: 2,
    totalSteps: 6,
    downloadedBytes: 19412992,
    totalBytes: 42949672,
    percent: 45.2,
    speedBps: 4291584,
    elapsedMs: 4500,
    channel: 'stable',
    detail: 'downloading stand-assembly-2026.12.10.jar (45.2%)',
  });

  const panel = page.locator('#update-progress-panel');
  await expect(panel).toBeVisible();
  await expect(panel.locator('.update-progress-metrics')).toContainText('45%');
  await expect(panel.locator('.update-progress-metrics')).toContainText('18.5 MB / 41.0 MB');
  await expect(panel.locator('.update-progress-metrics')).toContainText('4.1 MB/s');
  await expect(panel.locator('[data-update-step="checking"]')).toHaveClass(/is-done/);
  await expect(panel.locator('[data-update-step="downloading"]')).toHaveClass(/is-active/);

  await panel.scrollIntoViewIfNeeded();
  await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-downloading.png') });

  wsSend({
    type: 'updateProgress',
    phase: 'completed',
    step: 'done',
    stepIndex: 6,
    totalSteps: 6,
    percent: 100,
    elapsedMs: 12300,
    channel: 'stable',
  });
  await expect(panel).toHaveClass(/is-done/);
  await expect(panel.locator('[data-update-step="verifying_health"]')).toHaveClass(/is-done/);
});

test('desktop dark: failure highlights failedStep and retry re-triggers doUpdate', async ({ page }) => {
  const { frames, wsSend } = await bootPage(page, { viewport: DESK, colorScheme: 'dark' });
  await openAboutSettings(page, DESK);

  await page.locator('#btn-do-update').click();
  wsSend({
    type: 'updateProgress',
    phase: 'aborted',
    step: 'failed',
    failedStep: 'verifying',
    error: 'sha256 mismatch for stand-assembly-2026.12.09-beta.4.jar',
    elapsedMs: 8200,
    channel: 'beta',
  });

  const panel = page.locator('#update-progress-panel');
  await expect(panel).toHaveClass(/is-failed/);
  await expect(panel.locator('[data-update-step="verifying"]')).toHaveClass(/is-failed/);
  await expect(page.locator('#update-error-box')).toContainText('sha256 mismatch');

  await panel.scrollIntoViewIfNeeded();
  await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-failed.png') });

  const beforeCount = frames.filter((f) => f.type === 'doUpdate').length;
  await page.locator('#btn-retry-update').click();
  await expect.poll(() => frames.filter((f) => f.type === 'doUpdate').length).toBe(beforeCount + 1);
});

test('mobile 390px light & dark: zero horizontal overflow and clear layout', async ({ page }) => {
  const light = await bootPage(page, { viewport: PHONE, colorScheme: 'light' });
  await openAboutSettings(page, PHONE);

  await page.locator('#btn-do-update').click();
  light.wsSend({
    type: 'updateProgress',
    phase: 'updating',
    step: 'downloading',
    stepIndex: 2,
    totalSteps: 6,
    downloadedBytes: 25165824,
    totalBytes: 41943040,
    percent: 60,
    speedBps: 5242880,
    elapsedMs: 5000,
    channel: 'beta',
  });

  const panel = page.locator('#update-progress-panel');
  await expect(panel).toBeVisible();
  await panel.scrollIntoViewIfNeeded();
  const overflowLight = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  expect(overflowLight).toBe(false);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-light-downloading.png') });

  // Dark mobile failure state
  await page.emulateMedia({ colorScheme: 'dark' });
  light.wsSend({
    type: 'updateProgress',
    phase: 'aborted',
    step: 'failed',
    failedStep: 'staging',
    error: 'permission denied writing staged jar',
    elapsedMs: 9100,
    channel: 'beta',
  });
  await expect(page.locator('#update-error-box')).toBeVisible();
  await panel.scrollIntoViewIfNeeded();
  const overflowDark = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  expect(overflowDark).toBe(false);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark-failed.png') });
});
