// mobile-panels-unified-standard.spec.mjs — 全面收编手机端次级面板设计标准回归测试
// 验收：
//   1. 顶部无截断通顶通底滚动（.mobile-page-body 顶/底归零，真滚动区 padding-top ≥ --mchrome-clear）
//   2. 功能按钮四角悬浮化（mountCornerFabs 挂载 .g2-fab.stand-fab--tr 等，激活可见，离页销毁）
//   3. 浅色与深色模式零横向溢出与遮挡（390×844, deviceScaleFactor: 1）

import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { openHubPage } from './_mobile-dock-nav.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.STAND_SHOTS_DIR || '';

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'unified-panels-session';

test.use({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1, hasTouch: true });

function makeUsagePayload() {
  const now = Date.now();
  const days = [];
  for (let i = 0; i < 14; i++) {
    const d = new Date(now - i * 86400_000);
    const key = d.toISOString().slice(0, 10);
    days.push({
      key,
      inputTokens: 80_000 + i * 5000,
      outputTokens: 20_000 + i * 1200,
      cacheReadTokens: 60_000 + i * 3000,
      cacheWriteTokens: 4_000,
      count: 42 + i,
      costEquivalent: 0.35 + i * 0.04,
    });
  }
  return {
    buckets: days,
    totalInput: 1_200_000,
    totalOutput: 310_000,
    totalCacheRead: 900_000,
    totalCacheWrite: 56_000,
    count: 680,
    costEquivalent: 6.42,
  };
}

function makeProjectsPayload() {
  return Array.from({ length: 8 }, (_, i) => ({
    name: `stand-project-${i + 1}`,
    description: `Unified mobile panel verification project #${i + 1} with detailed summary text`,
    workspace: `D:/stand/workspace-${i + 1}`,
    status: i % 2 === 0 ? 'active' : 'idle',
    agents: ['Nebula', 'Builder'],
    activeNodes: i % 3,
  }));
}

function makePluginsPayload() {
  return {
    plugins: Array.from({ length: 8 }, (_, i) => ({
      name: `stand-plugin-${i + 1}`,
      version: `1.${i}.0`,
      author: 'Stand Team',
      description: `Plugin #${i + 1} providing specialized skills and MCP tools for mobile and desktop workflows.`,
      trusted: true,
      blocked: false,
      contentChanged: false,
      dispatchEnabled: i % 2 === 0,
      skills: [{ name: `skill-${i + 1}`, description: `Skill ${i + 1} helper` }],
      mcpServers: [{ name: `mcp-${i + 1}`, transport: 'stdio' }],
    })),
    rejected: [],
  };
}

async function bootApp(page, { theme = 'light' } = {}) {
  const counters = { usage: 0, projects: 0, plugins: 0 };

  await page.emulateMedia({ colorScheme: theme });
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', th);
  }, theme);

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname === '/' ? '/index.html' : url.pathname);
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
        });
      }
      if (p.startsWith('/api/usage/aggregate')) {
        counters.usage++;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(makeUsagePayload()) });
      }
      if (p === '/api/projects') {
        counters.projects++;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ projects: makeProjectsPayload() }) });
      }
      if (p === '/api/plugins') {
        counters.plugins++;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(makePluginsPayload()) });
      }
      if (p === '/api/plugins/updates') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ updates: [] }) });
      }
      if (p === '/api/secrets') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            secrets: Array.from({ length: 10 }, (_, i) => ({
              name: `secret-item-${i + 1}`,
              purpose: `Credential purpose description for secret #${i + 1}`,
              tags: ['prod', 'stand', i % 2 === 0 ? 'aliyun' : 'zhipu'],
              sizeBytes: 64 + i * 16,
              updatedAt: Date.now() - i * 3600_000,
            })),
          }),
        });
      }
      if (p === '/api/reminders') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            reminders: Array.from({ length: 6 }, (_, i) => ({
              id: `rem-${i + 1}`,
              title: `Auto task ${i + 1}`,
              cron: '0 9 * * *',
              enabled: true,
              nextRun: Date.now() + (i + 1) * 3600_000,
            })),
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
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{}', configured: true, onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      activeId: SID,
    }));
    ws.onMessage((msg) => {
      try {
        const d = JSON.parse(String(msg));
        if (d.type === 'init' || d.type === 'getConfig') sendConfig();
        if (d.type === 'listSessions') sendSessions();
      } catch { /* ignore */ }
    });
    sendConfig();
    sendSessions();
  });

  await page.goto('http://127.0.0.1:1/', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('body.mobile-layer #mobile-dock', { timeout: 10000 });
  await page.evaluate((th) => document.documentElement.setAttribute('data-theme', th), theme);
  return counters;
}

async function shot(page, name) {
  if (!EVIDENCE_DIR) return;
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE_DIR, name), fullPage: false });
}

async function assertFloatingHeader(page, pageId) {
  const info = await page.evaluate((id) => {
    const sec = document.querySelector(`.mobile-page[data-page="${id}"]`);
    const head = sec?.querySelector('.mobile-page-header');
    const back = head?.querySelector('.mobile-back-btn');
    const cap = head?.querySelector('.mobile-panel-capsule');
    return {
      headBg: head ? getComputedStyle(head).backgroundColor : null,
      headHeight: head ? head.getBoundingClientRect().height : null,
      backVisible: !!back && back.getBoundingClientRect().width >= 44,
      capVisible: !!cap && cap.getBoundingClientRect().height >= 36,
    };
  }, pageId);
  expect(info.headBg).toBe('rgba(0, 0, 0, 0)');
  expect(info.headHeight).toBe(0);
  expect(info.backVisible).toBe(true);
  expect(info.capVisible).toBe(true);
}

test('Light mode: usage, projects, plugins, background, reminder, search meet unified mobile panel standard', async ({ page }) => {
  const counters = await bootApp(page, { theme: 'light' });

  // ── 1. Token Usage ─────────────────────────────────────────────────
  await openHubPage(page, 'usage');
  await page.waitForSelector('#usage-dashboard .ud-card', { timeout: 8000 });
  await page.waitForTimeout(150);

  await assertFloatingHeader(page, 'usage');
  const usageLayout = await page.evaluate(() => {
    const body = document.querySelector('.mobile-page[data-page="usage"] .mobile-page-body');
    const dash = document.getElementById('usage-dashboard');
    const fab = document.getElementById('mobile-usage-refresh-fab');
    return {
      bodyPadTop: parseFloat(getComputedStyle(body).paddingTop),
      dashTop: dash.getBoundingClientRect().top,
      dashPadTop: parseFloat(getComputedStyle(dash).paddingTop),
      dashPadBottom: parseFloat(getComputedStyle(dash).paddingBottom),
      overflowX: dash.scrollWidth > dash.clientWidth,
      fabRect: fab ? fab.getBoundingClientRect() : null,
      scrollMax: dash.scrollHeight - dash.clientHeight,
    };
  });
  expect(usageLayout.bodyPadTop).toBe(0);
  expect(usageLayout.dashTop).toBe(0);
  expect(usageLayout.dashPadTop).toBeGreaterThanOrEqual(70);
  expect(usageLayout.dashPadBottom).toBeGreaterThanOrEqual(70);
  expect(usageLayout.overflowX).toBe(false);
  expect(usageLayout.fabRect).not.toBeNull();
  expect(usageLayout.fabRect.right).toBeGreaterThan(350);
  expect(usageLayout.fabRect.top).toBeLessThan(32);

  await shot(page, 'mobile-light-usage-top.png');

  const beforeUsageRefresh = counters.usage;
  await page.click('#mobile-usage-refresh-fab');
  await page.waitForTimeout(150);
  expect(counters.usage).toBeGreaterThan(beforeUsageRefresh);

  if (usageLayout.scrollMax > 20) {
    await page.evaluate(() => {
      const dash = document.getElementById('usage-dashboard');
      dash.scrollTop = Math.min(180, dash.scrollHeight - dash.clientHeight);
    });
    await page.waitForTimeout(100);
    const scrolledTop = await page.evaluate(() => document.getElementById('usage-dashboard').scrollTop);
    expect(scrolledTop).toBeGreaterThan(0);
  }
  await shot(page, 'mobile-light-usage-scrolled.png');

  // Leave usage -> corner FAB cleanly destroyed
  await page.click('.mobile-page[data-page="usage"] .mobile-back-btn');
  await page.waitForTimeout(100);
  await expect(page.locator('#mobile-usage-refresh-fab')).toHaveCount(0);

  // ── 2. Projects ────────────────────────────────────────────────────
  await openHubPage(page, 'projects');
  await page.waitForSelector('.mobile-page[data-page="projects"] .team-card', { timeout: 8000 });
  await page.waitForTimeout(150);

  await assertFloatingHeader(page, 'projects');
  const projLayout = await page.evaluate(() => {
    const body = document.querySelector('.mobile-page[data-page="projects"] .mobile-page-body');
    const scroll = document.querySelector('.mobile-page[data-page="projects"] .team-scroll');
    const refreshFab = document.getElementById('mobile-projects-refresh-fab');
    const createFab = document.querySelector('.mobile-page[data-page="projects"] .proj-create-fab');
    return {
      bodyPadTop: parseFloat(getComputedStyle(body).paddingTop),
      scrollTopRect: scroll.getBoundingClientRect().top,
      scrollPadTop: parseFloat(getComputedStyle(scroll).paddingTop),
      scrollPadBottom: parseFloat(getComputedStyle(scroll).paddingBottom),
      overflowX: scroll.scrollWidth > scroll.clientWidth,
      refreshRect: refreshFab ? refreshFab.getBoundingClientRect() : null,
      createRect: createFab ? createFab.getBoundingClientRect() : null,
      scrollMax: scroll.scrollHeight - scroll.clientHeight,
    };
  });
  expect(projLayout.bodyPadTop).toBe(0);
  expect(projLayout.scrollTopRect).toBe(0);
  expect(projLayout.scrollPadTop).toBeGreaterThanOrEqual(70);
  expect(projLayout.scrollPadBottom).toBeGreaterThanOrEqual(110);
  expect(projLayout.overflowX).toBe(false);
  expect(projLayout.refreshRect).not.toBeNull();
  expect(projLayout.createRect).not.toBeNull();
  expect(projLayout.createRect.bottom).toBeLessThan(790);

  await shot(page, 'mobile-light-projects-top.png');

  const beforeProjRefresh = counters.projects;
  await page.click('#mobile-projects-refresh-fab');
  await page.waitForTimeout(280);
  expect(counters.projects).toBeGreaterThan(beforeProjRefresh);

  if (projLayout.scrollMax > 20) {
    await page.evaluate(() => {
      const s = document.querySelector('.mobile-page[data-page="projects"] .team-scroll');
      s.scrollTop = Math.min(200, s.scrollHeight - s.clientHeight);
    });
    await page.waitForTimeout(100);
    const scrolledTop = await page.evaluate(() => document.querySelector('.mobile-page[data-page="projects"] .team-scroll').scrollTop);
    expect(scrolledTop).toBeGreaterThan(0);
  }
  await shot(page, 'mobile-light-projects-scrolled.png');

  await page.click('.mobile-page[data-page="projects"] .mobile-back-btn');
  await page.waitForTimeout(100);
  await expect(page.locator('#mobile-projects-refresh-fab')).toHaveCount(0);

  // ── 3. Plugins ─────────────────────────────────────────────────────
  await openHubPage(page, 'plugins');
  await page.waitForSelector('#plugins-content .plugins-card', { timeout: 8000 });
  await page.waitForTimeout(150);

  await assertFloatingHeader(page, 'plugins');
  const plugLayout = await page.evaluate(() => {
    const body = document.querySelector('.mobile-page[data-page="plugins"] .mobile-page-body');
    const content = document.getElementById('plugins-content');
    const dupTitle = content.querySelector('.plugins-title');
    const refreshFab = document.getElementById('mobile-plugins-refresh-fab');
    const addFab = content.querySelector('[data-plugins-add]');
    return {
      bodyPadTop: parseFloat(getComputedStyle(body).paddingTop),
      contentTop: content.getBoundingClientRect().top,
      contentPadTop: parseFloat(getComputedStyle(content).paddingTop),
      contentPadBottom: parseFloat(getComputedStyle(content).paddingBottom),
      dupTitleDisplay: dupTitle ? getComputedStyle(dupTitle).display : 'none',
      overflowX: content.scrollWidth > content.clientWidth,
      refreshRect: refreshFab ? refreshFab.getBoundingClientRect() : null,
      addRect: addFab ? addFab.getBoundingClientRect() : null,
      scrollMax: content.scrollHeight - content.clientHeight,
    };
  });
  expect(plugLayout.bodyPadTop).toBe(0);
  expect(plugLayout.contentTop).toBe(0);
  expect(plugLayout.contentPadTop).toBeGreaterThanOrEqual(70);
  expect(plugLayout.contentPadBottom).toBeGreaterThanOrEqual(110);
  expect(plugLayout.dupTitleDisplay).toBe('none');
  expect(plugLayout.overflowX).toBe(false);
  expect(plugLayout.refreshRect).not.toBeNull();
  expect(plugLayout.addRect).not.toBeNull();

  await shot(page, 'mobile-light-plugins-top.png');

  const beforePlugRefresh = counters.plugins;
  await page.click('#mobile-plugins-refresh-fab');
  await page.waitForTimeout(150);
  expect(counters.plugins).toBeGreaterThan(beforePlugRefresh);

  if (plugLayout.scrollMax > 20) {
    await page.evaluate(() => {
      const c = document.getElementById('plugins-content');
      c.scrollTop = Math.min(200, c.scrollHeight - c.clientHeight);
    });
    await page.waitForTimeout(100);
    const scrolledTop = await page.evaluate(() => document.getElementById('plugins-content').scrollTop);
    expect(scrolledTop).toBeGreaterThan(0);
  }
  await shot(page, 'mobile-light-plugins-scrolled.png');

  await page.click('.mobile-page[data-page="plugins"] .mobile-back-btn');
  await page.waitForTimeout(100);
  await expect(page.locator('#mobile-plugins-refresh-fab')).toHaveCount(0);

  // ── 4. Background / Reminder / Search audit verification ───────────
  for (const [pageId, scrollSel, fabId] of [
    ['background', '#bg-dropdown', null],
    ['reminder', '#reminder-panel', null],
    ['search', '#search-modal', null],
  ]) {
    await page.evaluate((id) => import('/js/mobile/navController.js').then((m) => m.pushPage(id)), pageId);
    await page.waitForTimeout(150);
    await assertFloatingHeader(page, pageId);
    if (pageId === 'background') {
      await expect(page.locator('#mobile-bg-refresh-fab')).toHaveCount(0);
    }
    const audit = await page.evaluate(({ id, sel, fid }) => {
      const body = document.querySelector(`.mobile-page[data-page="${id}"] .mobile-page-body`);
      const inner = document.querySelector(sel);
      const fab = fid ? document.getElementById(fid) : null;
      return {
        bodyPadTop: parseFloat(getComputedStyle(body).paddingTop),
        innerTop: inner ? inner.getBoundingClientRect().top : -1,
        overflowX: inner ? inner.scrollWidth > inner.clientWidth : false,
        hasFab: !!fab,
      };
    }, { id: pageId, sel: scrollSel, fid: fabId });
    expect(audit.bodyPadTop).toBe(0);
    expect(audit.innerTop).toBe(0);
    expect(audit.overflowX).toBe(false);
    if (fabId) expect(audit.hasFab).toBe(true);
    await page.click(`.mobile-page[data-page="${pageId}"] .mobile-back-btn`);
    await page.waitForTimeout(100);
    if (fabId) await expect(page.locator(`#${fabId}`)).toHaveCount(0);
  }

  // ── 5. Secrets modal (popSheet) ────────────────────────────────────
  await page.evaluate(() => import('/js/secretsPanel.js').then((m) => m.openSecretsPanel()));
  await page.waitForSelector('#secrets-overlay.on .secrets-row', { timeout: 8000 });
  await page.waitForTimeout(150);

  const secLayout = await page.evaluate(() => {
    const modal = document.getElementById('secrets-modal');
    const body = modal?.querySelector('.secrets-modal-body');
    const cap = document.querySelector('#secrets-overlay > .mobile-panel-capsule');
    const refreshFab = document.getElementById('mobile-secrets-refresh-fab');
    const addFab = document.getElementById('mobile-secrets-add-fab');
    return {
      modalPadTop: parseFloat(getComputedStyle(modal).paddingTop),
      bodyTop: body ? body.getBoundingClientRect().top : -1,
      bodyPadTop: body ? parseFloat(getComputedStyle(body).paddingTop) : 0,
      capHeight: cap ? cap.getBoundingClientRect().height : 0,
      capWhiteSpace: cap ? getComputedStyle(cap).whiteSpace : '',
      hasRefreshFab: !!refreshFab,
      hasAddFab: !!addFab,
      scrollMax: body ? body.scrollHeight - body.clientHeight : 0,
    };
  });
  expect(secLayout.modalPadTop).toBe(0);
  expect(secLayout.bodyTop).toBe(0);
  expect(secLayout.bodyPadTop).toBeGreaterThanOrEqual(70);
  expect(secLayout.capHeight).toBeLessThanOrEqual(50);
  expect(secLayout.capWhiteSpace).toBe('nowrap');
  expect(secLayout.hasRefreshFab).toBe(true);
  expect(secLayout.hasAddFab).toBe(true);
  await shot(page, 'mobile-light-secrets-top.png');

  if (secLayout.scrollMax > 20) {
    await page.evaluate(() => {
      const body = document.querySelector('#secrets-modal .secrets-modal-body');
      body.scrollTop = Math.min(180, body.scrollHeight - body.clientHeight);
    });
    await page.waitForTimeout(100);
  }
  await shot(page, 'mobile-light-secrets-scrolled.png');

  await page.click('#secrets-overlay .mfs-back');
  await page.waitForTimeout(100);
  await expect(page.locator('#mobile-secrets-refresh-fab')).toHaveCount(0);
  await expect(page.locator('#mobile-secrets-add-fab')).toHaveCount(0);

  // ── 6. Provider Add/Edit & Web Search Edit modals (popSheet + single-line capsule + corner FABs) ──
  await page.evaluate(() => import('/js/sidebar/providersUi.js').then((m) => {
    m.showProviderModal('IricalGpt', {
      baseUrl: 'https://api.example.com/v1',
      format: 'messages',
      models: [{ id: 'gpt-4o', contextWindow: 128000 }],
    });
  }));
  await page.waitForSelector('#cfg-modal .cfg-modal-body', { timeout: 5000 });
  await page.waitForTimeout(120);
  const provModal = await page.evaluate(() => {
    const ov = document.getElementById('cfg-modal');
    const modal = ov?.querySelector('.cfg-modal');
    const body = ov?.querySelector('.cfg-modal-body');
    const actions = ov?.querySelector('.cfg-modal-actions');
    const cap = ov?.querySelector(':scope > .mobile-panel-capsule');
    const saveFab = document.getElementById('cfg-mobile-save-fab');
    return {
      modalPadTop: parseFloat(getComputedStyle(modal).paddingTop),
      bodyTop: body.getBoundingClientRect().top,
      bodyPadTop: parseFloat(getComputedStyle(body).paddingTop),
      actionsDisplay: getComputedStyle(actions).display,
      capHeight: cap.getBoundingClientRect().height,
      capWhiteSpace: getComputedStyle(cap).whiteSpace,
      hasSaveFab: !!saveFab,
    };
  });
  expect(provModal.modalPadTop).toBe(0);
  expect(provModal.bodyTop).toBe(0);
  expect(provModal.bodyPadTop).toBeGreaterThanOrEqual(70);
  expect(provModal.actionsDisplay).toBe('none');
  expect(provModal.capHeight).toBeLessThanOrEqual(50);
  expect(provModal.capWhiteSpace).toBe('nowrap');
  expect(provModal.hasSaveFab).toBe(true);
  await shot(page, 'mobile-light-provider-edit.png');
  await page.click('#cfg-modal .mfs-back');
  await page.waitForTimeout(100);
  await expect(page.locator('#cfg-modal')).toHaveCount(0);

  await page.evaluate(() => import('/js/sidebar/providersUi.js').then((m) => {
    m.showProviderForm({
      title: '编辑联网服务商：zhipu-long-provider-name',
      fields: [
        { key: 'type', label: '服务商', type: 'select', value: 'zhipu', options: [{ value: 'zhipu', label: '智谱 (BigModel)（搜索 + 抓取）' }] },
        { key: 'plan', label: '接入方案', type: 'select', value: 'mcp', options: [{ value: 'mcp', label: 'Coding Plan 套餐 (MCP)' }] },
        { key: 'apiKey', label: 'API Key', type: 'password', value: '' },
        { key: 'name', label: '备注名称（可选）', type: 'text', value: 'zhipu' },
      ],
      extraActionsHTML: '<button type="button" class="cfg-btn" id="btn-test-web-search">测试连通</button>',
      onConfirm: async () => true,
    });
  }));
  await page.waitForSelector('#cfg-modal .cfg-modal-body', { timeout: 5000 });
  await page.waitForTimeout(120);
  const wsModal = await page.evaluate(() => {
    const ov = document.getElementById('cfg-modal');
    const cap = ov?.querySelector(':scope > .mobile-panel-capsule');
    return {
      capHeight: cap.getBoundingClientRect().height,
      capWhiteSpace: getComputedStyle(cap).whiteSpace,
      capTextOverflow: getComputedStyle(cap).textOverflow,
      hasSaveFab: !!document.getElementById('cfg-mobile-save-fab'),
      hasExtraFab: !!document.getElementById('cfg-mobile-extra-fab'),
    };
  });
  expect(wsModal.capHeight).toBeLessThanOrEqual(50);
  expect(wsModal.capWhiteSpace).toBe('nowrap');
  expect(wsModal.capTextOverflow).toBe('ellipsis');
  expect(wsModal.hasSaveFab).toBe(true);
  expect(wsModal.hasExtraFab).toBe(true);
  await shot(page, 'mobile-light-websearch-edit.png');
  await page.click('#cfg-modal .mfs-back');
  await page.waitForTimeout(100);
  await expect(page.locator('#cfg-modal')).toHaveCount(0);
});

test('Dark mode: plugins panel renders cleanly with zero overflow and corner FABs', async ({ page }) => {
  await bootApp(page, { theme: 'dark' });
  await openHubPage(page, 'plugins');
  await page.waitForSelector('#plugins-content .plugins-card', { timeout: 8000 });
  await page.waitForTimeout(150);

  await assertFloatingHeader(page, 'plugins');
  const darkCheck = await page.evaluate(() => {
    const content = document.getElementById('plugins-content');
    const refreshFab = document.getElementById('mobile-plugins-refresh-fab');
    return {
      theme: document.documentElement.getAttribute('data-theme'),
      contentTop: content.getBoundingClientRect().top,
      overflowX: content.scrollWidth > content.clientWidth,
      fabVisible: !!refreshFab && refreshFab.getBoundingClientRect().width >= 44,
    };
  });
  expect(darkCheck.theme).toBe('dark');
  expect(darkCheck.contentTop).toBe(0);
  expect(darkCheck.overflowX).toBe(false);
  expect(darkCheck.fabVisible).toBe(true);

  await shot(page, 'mobile-dark-plugins-top.png');
});
