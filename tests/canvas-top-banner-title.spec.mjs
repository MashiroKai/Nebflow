#!/usr/bin/env node
import assert from 'node:assert/strict';
import { chromium } from 'playwright';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || join(ROOT, '..', '..', 'tmp', 'fix-canvas-top-banner-title-20261208', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const SID = 'canvas-top-banner-session';
const REMOTE_UUID = 'c8cb88f3-ba2a-56e1-82f8-c500f5000001';
const UNKNOWN_UUID = 'deadbeef-1234-5678-9abc-def012345678';
const REMOTE_DEVICE_NAME = 'DESKTOP-V7EUCHT';
const FILE_NAME = 'charged_leakage_breakdown_report_v2.md';
const REMOTE_PATH = 'D:\\stand\\reports\\2026-12\\charged_leakage_breakdown_report_v2.md';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json; charset=utf-8',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const MD_BODY = [
  '# Charged Leakage Breakdown Report',
  '',
  'Summary of cross-device diagnostic telemetry and power breakdown across active rails.',
  '',
  ...Array.from({ length: 18 }, (_, i) => (
    `## Section ${i + 1}\n\n` +
    `Detailed measurement row ${i + 1}: verifying mobile canvas scroll-under-glass behavior and top banner clearance without occluding the first lines of the markdown document.`
  )),
].join('\n\n');

async function runTheme(browser, colorScheme, shotName) {
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 1,
    hasTouch: true,
    colorScheme,
  });
  await ctx.addInitScript((scheme) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('stand_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', scheme);
    localStorage.setItem('stand_theme', scheme);
    localStorage.setItem('stand_sw', '0');
    Object.defineProperty(navigator, 'serviceWorker', {
      value: { register: () => new Promise(() => {}) },
      configurable: true,
    });
  }, colorScheme);

  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e)));

  await page.route('**/*', (route) => {
    const p0 = decodeURIComponent(new URL(route.request().url()).pathname);
    const p = p0 === '/' ? '/index.html' : p0;
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
        });
      }
      if (p === '/api/neblink/status') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            device: { id: 'local-device-id', name: 'DESKTOP-SPE3UDA' },
            peers: [{ deviceId: REMOTE_UUID, deviceName: REMOTE_DEVICE_NAME, online: true, directOnline: true }],
          }),
        });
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

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0, total: 0 }));
      else if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
    });
  });

  await page.goto('http://localhost:8899/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });
  await page.waitForSelector('body.mobile-layer', { timeout: 15000 });
  await page.evaluate((scheme) => {
    document.documentElement.dataset.theme = scheme;
  }, colorScheme);

  // Wait past navController's 3s boot suppression window
  await page.waitForTimeout(3400);

  await page.evaluate(({ title, content, device, remotePath }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: `remote:${device}:${remotePath}`,
        itemType: 'markdown',
        title,
        content,
        device,
        remotePath,
        readOnly: true,
        remoteSaveDisabled: true,
        size: content.length,
      },
    }));
  }, { title: FILE_NAME, content: MD_BODY, device: REMOTE_UUID, remotePath: REMOTE_PATH });

  await page.waitForSelector('.mobile-page[data-page="canvas"].live', { timeout: 12000 });
  await page.waitForSelector('.mobile-page[data-page="canvas"] .canvas-md-scroll .nf-remote-pointer-badge', { timeout: 12000 });
  await page.waitForFunction((expectedName) => {
    const dev = document.querySelector('.nf-remote-pointer-badge .nf-remote-pointer-device');
    return dev && dev.textContent.trim() === expectedName;
  }, REMOTE_DEVICE_NAME, { timeout: 5000 });
  await page.waitForTimeout(400);

  const metrics = await page.evaluate(() => {
    const badge = document.querySelector('.canvas-md-scroll .nf-remote-pointer-badge');
    const capsule = document.querySelector('.mf-strip-chip.on');
    const closeBtn = document.querySelector('.mf-cv-toolbar .mf-cv-close');
    const stackBtn = document.querySelector('.mf-cv-toolbar .mf-cv-stack');
    const scroller = document.querySelector('.mobile-page[data-page="canvas"] .canvas-md-scroll');
    const badgeRect = badge.getBoundingClientRect();
    const capsuleRect = capsule.getBoundingClientRect();
    const closeRect = closeBtn.getBoundingClientRect();
    const stackRect = stackBtn.getBoundingClientRect();
    const badgeStyle = getComputedStyle(badge);
    return {
      badgeInScroller: badge.parentElement === scroller,
      badgeText: badge.textContent,
      badgeTitle: badge.title,
      badgeRect: { top: badgeRect.top, bottom: badgeRect.bottom, left: badgeRect.left, right: badgeRect.right, height: badgeRect.height },
      capsuleRect: { top: capsuleRect.top, bottom: capsuleRect.bottom, height: capsuleRect.height },
      closeRect: { bottom: closeRect.bottom },
      stackRect: { bottom: stackRect.bottom },
      badgeFontSize: parseFloat(badgeStyle.fontSize),
      docOverflow: document.documentElement.scrollWidth > window.innerWidth,
      scrollerOverflow: scroller.scrollWidth > scroller.clientWidth,
      scrollTopBefore: scroller.scrollTop,
    };
  });

  assert.equal(metrics.badgeInScroller, true, `${colorScheme}: badge must be inside .canvas-md-scroll`);
  assert.ok(
    metrics.badgeRect.top > metrics.capsuleRect.bottom,
    `${colorScheme}: badge top (${metrics.badgeRect.top}) must be > capsule bottom (${metrics.capsuleRect.bottom})`,
  );
  assert.ok(
    metrics.badgeRect.top > metrics.closeRect.bottom && metrics.badgeRect.top > metrics.stackRect.bottom,
    `${colorScheme}: badge top (${metrics.badgeRect.top}) must clear floating side buttons (${metrics.closeRect.bottom}, ${metrics.stackRect.bottom})`,
  );
  assert.ok(!metrics.badgeText.includes(REMOTE_UUID), `${colorScheme}: must not expose raw 36-char UUID`);
  assert.ok(metrics.badgeText.includes(REMOTE_DEVICE_NAME), `${colorScheme}: must display human-readable device name`);
  assert.ok(metrics.badgeFontSize <= 13, `${colorScheme}: badge font-size (${metrics.badgeFontSize}) should be restrained (<=13px)`);
  assert.equal(metrics.docOverflow, false, `${colorScheme}: no document horizontal overflow`);
  assert.equal(metrics.scrollerOverflow, false, `${colorScheme}: no scroller horizontal overflow`);

  await page.screenshot({ path: join(EVIDENCE_DIR, shotName) });

  // Verify scroll-under-glass: scrolling up moves the badge upward naturally
  await page.evaluate(() => {
    const scroller = document.querySelector('.mobile-page[data-page="canvas"] .canvas-md-scroll');
    scroller.scrollTop = 120;
  });
  await page.waitForTimeout(150);
  const scrolledTop = await page.evaluate(() => {
    return document.querySelector('.canvas-md-scroll .nf-remote-pointer-badge').getBoundingClientRect().top;
  });
  assert.ok(scrolledTop < metrics.badgeRect.top - 80, `${colorScheme}: badge must scroll naturally with content`);

  // Verify unknown UUID falls back to 8-char prefix (never 36-char UUID)
  await page.evaluate(({ title, content, device, remotePath }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: `remote:${device}:${remotePath}`,
        itemType: 'markdown',
        title,
        content,
        device,
        remotePath,
        readOnly: true,
        remoteSaveDisabled: false,
        size: content.length,
      },
    }));
  }, { title: 'fallback_unknown_device.md', content: '# Fallback Test\n\nBody.', device: UNKNOWN_UUID, remotePath: '/tmp/fallback_unknown_device.md' });
  await page.waitForFunction(() => {
    const dev = document.querySelector('.canvas-tab-pane.active .nf-remote-pointer-badge .nf-remote-pointer-device');
    return dev && dev.textContent.trim() === 'deadbeef';
  }, null, { timeout: 5000 });
  const fallbackText = await page.evaluate(() => document.querySelector('.canvas-tab-pane.active .nf-remote-pointer-badge').textContent);
  assert.ok(!fallbackText.includes(UNKNOWN_UUID), `${colorScheme}: unknown UUID must be shortened to 8-char prefix`);

  assert.deepEqual(pageErrors, [], `${colorScheme}: unexpected page errors`);
  await ctx.close();
  return metrics;
}

const browser = await chromium.launch({ headless: true });
try {
  const light = await runTheme(browser, 'light', 'mobile-light-canvas-top.png');
  const dark = await runTheme(browser, 'dark', 'mobile-dark-canvas-top.png');
  console.log('PASS canvas-top-banner-title.spec.mjs', JSON.stringify({
    light: { badgeTop: light.badgeRect.top, capsuleBottom: light.capsuleRect.bottom, fontSize: light.badgeFontSize },
    dark: { badgeTop: dark.badgeRect.top, capsuleBottom: dark.capsuleRect.bottom, fontSize: dark.badgeFontSize },
  }));
} finally {
  await browser.close();
}
