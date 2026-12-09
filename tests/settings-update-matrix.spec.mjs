// settings-update-matrix.spec.mjs — 控制台设置页最下方（关于/版本号区）自动检查更新 + 通道切换全链路回归矩阵。
// Run: npx playwright test tests/settings-update-matrix.spec.mjs

import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { mkdir, readFile } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB = resolve(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = 'D:/stand/stand/.stand/tmp/settings-update-matrix-20261209/evidence';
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

/**
 * @param {import('@playwright/test').Page} page
 * @param {{
 *   viewport?: {width:number,height:number},
 *   colorScheme?: 'light'|'dark',
 *   locale?: string,
 *   version?: string,
 *   channel?: 'stable'|'beta',
 *   stableLatest?: string|null,
 *   betaLatest?: string|null,
 *   failCheck?: boolean,
 *   failUpdate?: boolean,
 *   autoRespondCheck?: boolean,
 * }} opts
 */
async function bootPage(page, opts = {}) {
  const {
    viewport = DESK,
    colorScheme = 'light',
    locale = 'zh-CN',
    version = '2026.12.09-beta.3',
    channel = version.includes('-beta') ? 'beta' : 'stable',
    stableLatest = '2026.12.10',
    betaLatest = '2026.12.09-beta.4',
    failCheck = false,
    failUpdate = false,
    autoRespondCheck = true,
  } = opts;

  const stateCtrl = {
    failCheck,
    failUpdate,
    stableLatest,
    betaLatest,
    autoRespondCheck,
  };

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
      } else if (m.type === 'checkUpdate' && stateCtrl.autoRespondCheck) {
        const ch = m.channel === 'beta' || m.beta === true ? 'beta' : 'stable';
        if (stateCtrl.failCheck) {
          ws.send(JSON.stringify({
            type: 'updateCheckResult',
            channel: ch,
            beta: ch === 'beta',
            currentVersion: version.replace(/^v/i, ''),
            error: 'Failed to check for updates',
          }));
        } else {
          const latest = (ch === 'beta' ? stateCtrl.betaLatest : stateCtrl.stableLatest) || version;
          const cleanCur = version.replace(/^v/i, '');
          const cleanLat = latest.replace(/^v/i, '');
          ws.send(JSON.stringify({
            type: 'updateCheckResult',
            channel: ch,
            beta: ch === 'beta',
            currentVersion: cleanCur,
            latestVersion: cleanLat,
            hasUpdate: cleanLat !== cleanCur,
            releaseName: cleanLat,
          }));
        }
      } else if (m.type === 'doUpdate') {
        const ch = m.channel === 'beta' || m.beta === true ? 'beta' : 'stable';
        ws.send(JSON.stringify({ type: 'updateStarted' }));
        ws.send(JSON.stringify({
          type: 'updateProgress',
          phase: 'updating',
          channel: ch,
          detail: `installing ${ch}`,
        }));
        if (stateCtrl.failUpdate) {
          ws.send(JSON.stringify({
            type: 'updateCompleted',
            success: false,
            error: 'sha256 mismatch',
          }));
        } else {
          ws.send(JSON.stringify({ type: 'updateCompleted', success: true }));
        }
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'serverConfig', version, channel, streamTimeoutMs: 600000 }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [], activeId: null, folders: [] }));
  });

  await page.goto(`${base}/index.html`);
  await page.waitForFunction(async () => {
    try {
      const m = await import('/js/state.js');
      const s = m.default;
      return !!s && !!s.serverVersion && !!s.ws && s.ws.readyState === 1;
    } catch {
      return false;
    }
  }, null, { timeout: 15000 });
  return { frames, send: (obj) => wsSend(obj), ctrl: stateCtrl };
}

async function openSettings(page, mobile = false) {
  if (mobile) {
    await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      nav.activateNav();
      await new Promise((r) => setTimeout(r, 250));
      nav.pushPage('settings');
    });
  } else {
    await page.click('#settings-btn');
  }
  await page.waitForSelector('#settings-content [data-panel-group="about"]', { timeout: 10000 });
}

test('PW-1: beta build defaults to beta channel, auto-checks beta manifest, shows update without v prefix', async ({ page }) => {
  const h = await bootPage(page, {
    version: '2026.12.09-beta.3',
    channel: 'beta',
    betaLatest: '2026.12.09-beta.4',
    stableLatest: '2026.12.10',
  });
  await openSettings(page);
  await page.waitForFunction(() => {
    const el = document.getElementById('update-status');
    return el && el.textContent.includes('2026.12.09-beta.4');
  });

  const ui = await page.evaluate(() => ({
    aboutVersion: document.querySelector('.about-version')?.textContent?.trim() || '',
    selectedChannel: document.getElementById('update-channel-select')?.value || '',
    statusText: document.getElementById('update-status')?.textContent?.trim() || '',
    updateDisabled: document.getElementById('btn-do-update')?.disabled ?? true,
  }));
  expect(ui.aboutVersion).toContain('2026.12.09-beta.3');
  expect(ui.aboutVersion).not.toMatch(/\bv2026\b/);
  expect(ui.selectedChannel).toBe('beta');
  expect(ui.statusText).toContain('2026.12.09-beta.4');
  expect(ui.statusText).not.toMatch(/\bv2026\b/);
  expect(ui.updateDisabled).toBe(false);

  const checkFrames = h.frames.filter((m) => m.type === 'checkUpdate');
  expect(checkFrames.length).toBeGreaterThanOrEqual(1);
  expect(checkFrames[0].channel).toBe('beta');
  expect(checkFrames[0].beta).toBe(true);
});

test('PW-2: stable build defaults to stable channel, auto-checks stable manifest', async ({ page }) => {
  const h = await bootPage(page, {
    version: '2026.12.08',
    channel: 'stable',
    stableLatest: '2026.12.09',
    betaLatest: '2026.12.09-beta.4',
  });
  await openSettings(page);
  await page.waitForFunction(() => {
    const el = document.getElementById('update-status');
    return el && el.textContent.includes('2026.12.09');
  });

  const ui = await page.evaluate(() => ({
    aboutVersion: document.querySelector('.about-version')?.textContent?.trim() || '',
    selectedChannel: document.getElementById('update-channel-select')?.value || '',
    statusText: document.getElementById('update-status')?.textContent?.trim() || '',
    updateDisabled: document.getElementById('btn-do-update')?.disabled ?? true,
  }));
  expect(ui.aboutVersion).toContain('2026.12.08');
  expect(ui.selectedChannel).toBe('stable');
  expect(ui.statusText).toContain('2026.12.09');
  expect(ui.updateDisabled).toBe(false);

  const checkFrames = h.frames.filter((m) => m.type === 'checkUpdate');
  expect(checkFrames[0].channel).toBe('stable');
  expect(checkFrames[0].beta).toBe(false);
});

test('PW-3: dropdown switching beta <-> stable auto-rechecks target channel and refreshes button state', async ({ page }) => {
  const h = await bootPage(page, {
    version: '2026.12.09-beta.3',
    channel: 'beta',
    betaLatest: '2026.12.09-beta.3', // already latest on beta
    stableLatest: '2026.12.10',     // different version on stable
  });
  await openSettings(page);
  await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('已是最新'));
  expect(await page.isDisabled('#btn-do-update')).toBe(true);

  // Switch dropdown beta -> stable
  await page.selectOption('#update-channel-select', 'stable');
  await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('2026.12.10'));
  expect(await page.isDisabled('#btn-do-update')).toBe(false);

  // Switch dropdown stable -> beta
  await page.selectOption('#update-channel-select', 'beta');
  await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('已是最新'));
  expect(await page.isDisabled('#btn-do-update')).toBe(true);

  const channels = h.frames.filter((m) => m.type === 'checkUpdate').map((m) => m.channel);
  expect(channels).toEqual(['beta', 'stable', 'beta']);
});

test('PW-4: up-to-date vs available vs check-failed with retry recovery', async ({ page }) => {
  const h = await bootPage(page, {
    version: '2026.12.09-beta.3',
    channel: 'beta',
    failCheck: true,
    betaLatest: '2026.12.09-beta.4',
  });
  await openSettings(page);
  await page.waitForFunction(() => document.getElementById('update-status')?.classList.contains('is-error'));
  expect(await page.isDisabled('#btn-do-update')).toBe(true);
  expect(await page.textContent('#btn-check-update')).toContain('重试');

  // Recover and click retry
  h.ctrl.failCheck = false;
  await page.click('#btn-check-update');
  await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('2026.12.09-beta.4'));
  expect(await page.isDisabled('#btn-do-update')).toBe(false);
});

test('PW-5: clicking Update sends doUpdate with target channel and displays progress/completion & failure', async ({ page }) => {
  const h = await bootPage(page, {
    version: '2026.12.09-beta.3',
    channel: 'beta',
    betaLatest: '2026.12.09-beta.4',
    stableLatest: '2026.12.10',
  });
  await openSettings(page);
  await page.selectOption('#update-channel-select', 'stable');
  await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('2026.12.10'));

  await page.click('#btn-do-update');
  await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('更新已启动'));

  const doFrames = h.frames.filter((m) => m.type === 'doUpdate');
  expect(doFrames.length).toBe(1);
  expect(doFrames[0].channel).toBe('stable');
  expect(doFrames[0].beta).toBe(false);
  expect(doFrames[0].confirm).toBe(true);
  expect(typeof doFrames[0].idempotencyKey).toBe('string');

  // Failure feedback path
  const h2 = await bootPage(page, {
    version: '2026.12.09-beta.3',
    channel: 'beta',
    betaLatest: '2026.12.09-beta.4',
    failUpdate: true,
  });
  await openSettings(page);
  await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('2026.12.09-beta.4'));
  await page.click('#btn-do-update');
  await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('sha256 mismatch'));
  expect(await page.evaluate(() => document.getElementById('update-status')?.classList.contains('is-error'))).toBe(true);
  expect(h2.frames.filter((m) => m.type === 'doUpdate').length).toBe(1);
});

for (const [deviceName, viewport, isMobile] of [
  ['desktop', DESK, false],
  ['mobile', PHONE, true],
]) {
  for (const colorScheme of ['light', 'dark']) {
    test(`PW-6 [${deviceName} ${colorScheme}]: zero horizontal overflow, unclipped, screenshots saved`, async ({ page }) => {
      await bootPage(page, {
        viewport,
        colorScheme,
        version: '2026.12.09-beta.3',
        channel: 'beta',
        betaLatest: '2026.12.09-beta.4',
        stableLatest: '2026.12.10',
      });
      await openSettings(page, isMobile);
      await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('2026.12.09-beta.4'));

      // Scroll about section into view
      await page.evaluate(() => {
        const about = document.querySelector('#settings-content [data-panel-group="about"]');
        about?.scrollIntoView({ block: 'end' });
      });
      await page.waitForTimeout(250);

      const layout = await page.evaluate(() => {
        const content = document.getElementById('settings-content');
        const about = content?.querySelector('[data-panel-group="about"]');
        const sel = document.getElementById('update-channel-select');
        const btn = document.getElementById('btn-do-update');
        return {
          docOverflow: document.documentElement.scrollWidth > document.documentElement.clientWidth,
          contentOverflow: content ? content.scrollWidth > content.clientWidth + 1 : true,
          aboutBox: about ? about.getBoundingClientRect().toJSON() : null,
          selBox: sel ? sel.getBoundingClientRect().toJSON() : null,
          btnBox: btn ? btn.getBoundingClientRect().toJSON() : null,
        };
      });
      expect(layout.docOverflow, `${deviceName} ${colorScheme} document horizontal overflow`).toBe(false);
      expect(layout.contentOverflow, `${deviceName} ${colorScheme} settings-content horizontal overflow`).toBe(false);
      expect(layout.selBox.width).toBeGreaterThan(40);
      expect(layout.selBox.height).toBeGreaterThan(24);
      expect(layout.btnBox.width).toBeGreaterThan(40);
      expect(layout.btnBox.height).toBeGreaterThanOrEqual(40);

      if (colorScheme === 'light') {
        await page.screenshot({ path: `${EVIDENCE_DIR}/${deviceName}-light-available.png`, fullPage: false });
      } else {
        // Dark mode: also switch dropdown to stable and capture cross-channel state
        await page.selectOption('#update-channel-select', 'stable');
        await page.waitForFunction(() => document.getElementById('update-status')?.textContent?.includes('2026.12.10'));
        await page.waitForTimeout(200);
        await page.screenshot({ path: `${EVIDENCE_DIR}/${deviceName}-dark-channel-switch.png`, fullPage: false });
      }
    });
  }
}
