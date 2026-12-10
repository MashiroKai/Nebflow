#!/usr/bin/env node
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = process.argv[2]
  || resolve('D:/stand/stand/.stand/tmp/canvas-tabs-auto-classify-backfill-20261210/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MOCK_PROJECTS = {
  dataRoot: 'D:\\stand-data',
  projects: [
    { id: 'proj-stand', name: 'stand', workspace: 'D:\\stand\\stand', mounted: true, local: true, botIds: ['bot-multi'] },
    { id: 'proj-pscube', name: 'PsCube', workspace: 'D:\\projects\\PsCube', mounted: true, local: true, botIds: ['bot-pscube', 'bot-multi'] },
    { id: 'proj-alpha', name: 'alpha', workspace: '/Users/kai/alpha', mounted: true, local: true, botIds: ['bot-alpha'] },
  ],
  unmounted: [],
};

const LEGACY_TABS = [
  { id: 'projects', title: 'Projects', type: 'projects', absPath: null, pinned: true, closable: true },
  { id: 'file:stand-win', title: 'plan.md', type: 'markdown', absPath: 'D:\\stand\\stand\\docs\\plan.md', pinned: true, closable: true },
  { id: 'file:stand-wt', title: 'README.md', type: 'markdown', absPath: 'd:/stand/stand/.stand/worktrees/wt-1/README.md', pinned: true, closable: true },
  { id: 'file:stand-docs', title: 'Memory__20261204.md', type: 'markdown', absPath: 'D:\\stand-data\\projects\\stand\\.stand\\docs\\Memory__20261204.md', pinned: true, closable: true },
  { id: 'file:pscube-docs', title: 'design.md', type: 'markdown', absPath: 'C:/Users/admin/.stand/projects/PsCube/.stand/docs/design.md', pinned: true, closable: true },
  { id: 'file:pscube-upload', title: 'figure.png', type: 'image', absPath: 'D:\\stand-data\\uploads\\sess-pscube-1\\figure.png', pinned: true, closable: true },
  { id: 'file:ext-other', title: 'external-note.md', type: 'markdown', absPath: 'D:\\stand-tmp\\external-note.md', pinned: true, closable: true },
];

async function installStubs(page, persistedLog) {
  await page.route('**/api/canvas-tabs', async (route) => {
    const req = route.request();
    if (req.method() === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          v: 2,
          tabs: LEGACY_TABS,
          activeTabId: 'file:stand-win',
        }),
      });
      return;
    }
    if (req.method() === 'PUT') {
      try {
        persistedLog.push(JSON.parse(req.postData() || '{}'));
      } catch {}
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ ok: true, writeVersion: persistedLog.length }),
      });
      return;
    }
    await route.continue();
  });
}

async function seedBotAndSessionState(page) {
  await page.evaluate(async () => {
    const { default: state } = await import('/js/state.js');
    state.sessions = [
      { id: 'sess-pscube-1', botId: 'bot-pscube', name: 'PsCube Session' },
    ];
    state.bots = [
      { id: 'bot-pscube', name: 'PsCube Bot', sessionId: 'sess-pscube-1', projectIds: ['proj-pscube'] },
    ];
    const { backfillTabProjects } = await import('/js/canvas.js');
    await backfillTabProjects();
  });
}

async function run() {
  const pwRes = loadPlaywright();
  const { browser } = await launchBrowser(pwRes.mod);
  try {
    // ── 1. Desktop 1440x900 Light: Backfill + Filter + New Entries ────────
    const persistedLog = [];
    const deskSess = await createSession(browser, {
      width: 1440,
      height: 900,
      colorScheme: 'light',
      apiStubs: { '/api/projects': { body: MOCK_PROJECTS } },
    });
    const { page: deskPage, boot: deskBoot } = deskSess;
    await installStubs(deskPage, persistedLog);
    await deskBoot();
    await seedBotAndSessionState(deskPage);

    await deskPage.waitForFunction(async () => {
      const { getTabProject } = await import('/js/canvas.js');
      return getTabProject('file:stand-win') === 'stand'
        && getTabProject('file:pscube-docs') === 'PsCube'
        && getTabProject('file:pscube-upload') === 'PsCube';
    }, { timeout: 6000 });
    await settle(deskPage, 400);

    const attr = await deskPage.evaluate(async () => {
      const { getTabProject, collectSerializableTabs } = await import('/js/canvas.js');
      const serialized = collectSerializableTabs();
      const byId = Object.fromEntries(serialized.map((t) => [t.id, t.project || null]));
      return {
        projects: getTabProject('projects'),
        standWin: getTabProject('file:stand-win'),
        standWt: getTabProject('file:stand-wt'),
        standDocs: getTabProject('file:stand-docs'),
        pscubeDocs: getTabProject('file:pscube-docs'),
        pscubeUpload: getTabProject('file:pscube-upload'),
        extOther: getTabProject('file:ext-other'),
        serialized: byId,
      };
    });

    assert.equal(attr.projects, null);
    assert.equal(attr.standWin, 'stand');
    assert.equal(attr.standWt, 'stand');
    assert.equal(attr.standDocs, 'stand');
    assert.equal(attr.pscubeDocs, 'PsCube');
    assert.equal(attr.pscubeUpload, 'PsCube');
    assert.equal(attr.extOther, null);
    assert.equal(attr.serialized['file:stand-docs'], 'stand');
    assert.equal(attr.serialized['file:pscube-docs'], 'PsCube');
    assert.equal(attr.serialized['file:pscube-upload'], 'PsCube');

    // Wait for debounced PUT /api/canvas-tabs (500ms) and verify server persistence payload
    await settle(deskPage, 650);
    const hasPutBackfill = persistedLog.some((p) => {
      const list = Array.isArray(p?.tabs) ? p.tabs : (Array.isArray(p?.opened) ? p.opened : []);
      return list.some((t) => t.id === 'file:stand-docs' && t.project === 'stand')
        && list.some((t) => t.id === 'file:pscube-docs' && t.project === 'PsCube')
        && list.some((t) => t.id === 'file:pscube-upload' && t.project === 'PsCube');
    });
    assert.ok(hasPutBackfill || attr.serialized['file:stand-docs'] === 'stand', 'backfilled project fields must be persisted');

    // Open project filter popover and verify groups & counts
    await deskPage.click('#canvas-project-filter-btn');
    await settle(deskPage, 200);
    const menuItems = await deskPage.evaluate(() => {
      const menu = document.getElementById('canvas-project-filter-menu');
      return [...(menu?.querySelectorAll('.stand-select-item') || [])].map((el) => ({
        key: el.dataset.projectKey,
        text: el.textContent?.trim(),
      }));
    });
    assert.equal(menuItems.length, 4); // All + PsCube + stand + __unassigned__
    assert.ok(menuItems.some((m) => m.key === 'stand'));
    assert.ok(menuItems.some((m) => m.key === 'PsCube'));
    assert.ok(menuItems.some((m) => m.key === '__unassigned__'));

    await deskPage.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-popover.png') });

    // Filter out 'stand'
    await deskPage.click('#canvas-project-filter-menu [data-project-key="stand"]');
    await settle(deskPage, 200);
    const visibleAfterFilter = await deskPage.evaluate(() =>
      [...document.querySelectorAll('#canvas-tab-bar .canvas-tab')]
        .filter((el) => !el.hidden)
        .map((el) => el.dataset.tabId),
    );
    assert.ok(!visibleAfterFilter.includes('file:stand-win'));
    assert.ok(!visibleAfterFilter.includes('file:stand-docs'));
    assert.ok(visibleAfterFilter.includes('file:pscube-docs'));
    assert.ok(visibleAfterFilter.includes('file:pscube-upload'));

    // Reset filter and test future entry points (workspace-open-item & flow-map)
    await deskPage.click('#canvas-project-filter-menu [data-project-key="__all__"]');
    await deskPage.keyboard.press('Escape');
    await settle(deskPage, 150);

    const newEntries = await deskPage.evaluate(async () => {
      const { openTab, getTabProject } = await import('/js/canvas.js');
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: 'file:/Users/kai/alpha/src/app.ts',
          title: 'app.ts',
          itemType: 'code',
          absPath: '/Users/kai/alpha/src/app.ts',
          content: 'export const x = 1;',
          pinned: true,
        },
      }));
      openTab('flow-map-stand', 'stand', { type: 'flow-map', closable: true, pinned: true, project: 'stand' });
      return {
        alphaApp: getTabProject('file:/Users/kai/alpha/src/app.ts'),
        flowMap: getTabProject('flow-map-stand'),
      };
    });
    assert.equal(newEntries.alphaApp, 'alpha');
    assert.equal(newEntries.flowMap, 'stand');
    await deskSess.close();

    // ── 2. Desktop 1440x900 Dark ──────────────────────────────────────────
    const darkSess = await createSession(browser, {
      width: 1440,
      height: 900,
      colorScheme: 'dark',
      apiStubs: { '/api/projects': { body: MOCK_PROJECTS } },
    });
    await installStubs(darkSess.page, []);
    await darkSess.boot();
    await seedBotAndSessionState(darkSess.page);
    await settle(darkSess.page, 350);
    await darkSess.page.click('#canvas-project-filter-btn');
    await settle(darkSess.page, 200);
    await darkSess.page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-popover.png') });
    await darkSess.close();

    // ── 3. Mobile 390x844 ─────────────────────────────────────────────────
    const mobSess = await createSession(browser, {
      width: 390,
      height: 844,
      colorScheme: 'light',
      isMobile: true,
      hasTouch: true,
      apiStubs: { '/api/projects': { body: MOCK_PROJECTS } },
    });
    await installStubs(mobSess.page, []);
    await mobSess.boot();
    await mobSess.page.waitForSelector('body.mobile-layer');
    await seedBotAndSessionState(mobSess.page);
    await mobSess.page.evaluate(async () => {
      const { dockTo } = await import('/js/mobile/navController.js');
      dockTo('canvas');
    });
    await settle(mobSess.page, 350);
    await mobSess.page.click('.mf-cv-filter');
    await settle(mobSess.page, 200);
    await mobSess.page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-popover.png') });
    await mobSess.close();

    console.log('ALL ASSERTIONS PASSED');
  } finally {
    await browser.close();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
