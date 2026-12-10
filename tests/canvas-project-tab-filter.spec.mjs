#!/usr/bin/env node
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = process.argv[2]
  || resolve('D:/stand/stand/.stand/tmp/feat-canvas-project-tab-filter-20261210/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MOCK_PROJECTS = {
  projects: [
    { name: 'stand', workspace: 'D:\\stand\\stand', mounted: true },
    { name: 'alpha', workspace: '/Users/kai/alpha', mounted: true },
  ],
  unmounted: [],
};

async function assertPillChildrenNoInnerEdge(page, containerSel, label) {
  const styles = await page.evaluate((sel) => {
    const container = document.querySelector(sel);
    if (!container) return null;
    const btns = [...container.querySelectorAll('button')].filter(
      (b) => getComputedStyle(b).display !== 'none',
    );
    return btns.map((b) => {
      const cs = getComputedStyle(b);
      return {
        id: b.id || b.className,
        backgroundColor: cs.backgroundColor,
        borderTopWidth: cs.borderTopWidth,
        borderRightWidth: cs.borderRightWidth,
        borderBottomWidth: cs.borderBottomWidth,
        borderLeftWidth: cs.borderLeftWidth,
        boxShadow: cs.boxShadow,
        backdropFilter: cs.backdropFilter,
      };
    });
  }, containerSel);
  assert.ok(styles && styles.length >= 2, `${label}: expected >=2 visible buttons in ${containerSel}, got ${JSON.stringify(styles)}`);
  for (const s of styles) {
    assert.equal(s.backgroundColor, 'rgba(0, 0, 0, 0)', `${label} (${s.id}): default backgroundColor must be transparent, got ${s.backgroundColor}`);
    assert.equal(s.borderTopWidth, '0px', `${label} (${s.id}): default borderTopWidth must be 0px, got ${s.borderTopWidth}`);
    assert.equal(s.borderRightWidth, '0px', `${label} (${s.id}): default borderRightWidth must be 0px, got ${s.borderRightWidth}`);
    assert.equal(s.borderBottomWidth, '0px', `${label} (${s.id}): default borderBottomWidth must be 0px, got ${s.borderBottomWidth}`);
    assert.equal(s.borderLeftWidth, '0px', `${label} (${s.id}): default borderLeftWidth must be 0px, got ${s.borderLeftWidth}`);
    assert.equal(s.boxShadow, 'none', `${label} (${s.id}): default boxShadow must be none, got ${s.boxShadow}`);
    assert.equal(s.backdropFilter, 'none', `${label} (${s.id}): default backdropFilter must be none, got ${s.backdropFilter}`);
  }
}

async function installProjectsRoute(page) {
  await page.route('**/api/projects', (route) => {
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(MOCK_PROJECTS),
    });
  });
}

async function seedTabs(page) {
  await page.evaluate(async () => {
    const { openTab } = await import('/js/canvas.js');
    openTab('file:stand-plan', 'plan.md', {
      type: 'markdown',
      absPath: 'D:\\stand\\stand\\docs\\plan.md',
      pinned: true,
      noRevive: true,
    });
    openTab('file:stand-readme', 'README.md', {
      type: 'markdown',
      absPath: 'd:/stand/stand/README.md',
      pinned: true,
      noRevive: true,
    });
    openTab('file:alpha-app', 'app.ts', {
      type: 'code',
      absPath: '/Users/kai/alpha/src/app.ts',
      pinned: true,
      noRevive: true,
    });
    openTab('url:spec', 'External Spec', {
      type: 'url',
      pinned: true,
      noRevive: true,
    });
  });
}

async function run() {
  const pwRes = loadPlaywright();
  const { browser } = await launchBrowser(pwRes.mod);
  try {
    // ── 1. Desktop 1440×900 (Light + Dark) ────────────────────────────────
    const deskSess = await createSession(browser, {
      width: 1440,
      height: 900,
      colorScheme: 'light',
      apiStubs: { '/api/projects': { body: MOCK_PROJECTS } },
    });
    const { page: deskPage, boot: deskBoot } = deskSess;
    await deskBoot();
    await seedTabs(deskPage);
    await deskPage.waitForFunction(async () => {
      const { getTabProject } = await import('/js/canvas.js');
      return getTabProject('file:stand-plan') === 'stand';
    }, { timeout: 5000 }).catch(() => {});
    await settle(deskPage, 350);

    // Verify project attribution
    const attr = await deskPage.evaluate(async () => {
      const { getTabProject, collectSerializableTabs } = await import('/js/canvas.js');
      const serialized = collectSerializableTabs();
      return {
        plan: getTabProject('file:stand-plan'),
        readme: getTabProject('file:stand-readme'),
        alpha: getTabProject('file:alpha-app'),
        url: getTabProject('url:spec'),
        serializedStand: serialized.find((t) => t.id === 'file:stand-plan')?.project || null,
      };
    });
    assert.equal(attr.plan, 'stand');
    assert.equal(attr.readme, 'stand');
    assert.equal(attr.alpha, 'alpha');
    assert.equal(attr.url, null);
    assert.equal(attr.serializedStand, 'stand');

    // Verify desktop top-right capsule group geometry & zero overflow
    const pillGeom = await deskPage.evaluate(() => {
      const pill = document.getElementById('canvas-tr-pill');
      const filterBtn = document.getElementById('canvas-project-filter-btn');
      const deckFab = document.getElementById('deck-fab');
      const panel = document.getElementById('canvas-panel');
      if (!pill || !filterBtn || !deckFab || !panel) return null;
      const pr = pill.getBoundingClientRect();
      const fr = filterBtn.getBoundingClientRect();
      const dr = deckFab.getBoundingClientRect();
      const panR = panel.getBoundingClientRect();
      const cs = getComputedStyle(pill);
      return {
        contained: pill.contains(filterBtn) && pill.contains(deckFab),
        radius: parseFloat(cs.borderRadius),
        height: Math.round(pr.height),
        insidePanelRight: pr.right <= panR.right + 1 && pr.left >= panR.left,
        filterOnRight: dr.right <= fr.left + 1,
        noOverflow: document.documentElement.scrollWidth <= window.innerWidth,
      };
    });
    assert.ok(pillGeom && pillGeom.contained, 'filterBtn and deckFab must be inside #canvas-tr-pill');
    assert.ok(pillGeom.radius >= 20, `pill borderRadius should be >= 20, got ${pillGeom.radius}`);
    assert.ok(pillGeom.insidePanelRight, 'pill must be inside canvas panel top-right');
    assert.ok(pillGeom.filterOnRight, 'filterBtn must sit on the right of deckFab inside pill');
    assert.ok(pillGeom.noOverflow, 'desktop should have no horizontal overflow');

    await assertPillChildrenNoInnerEdge(deskPage, '#canvas-tr-pill', 'desktop-light #canvas-tr-pill');
    await deskPage.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-default.png') });
    await deskPage.locator('#canvas-tr-pill').screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-pill-closeup.png') });

    // Open popover
    await deskPage.click('#canvas-project-filter-btn');
    await settle(deskPage, 150);

    const menuState = await deskPage.evaluate(() => {
      const menu = document.getElementById('canvas-project-filter-menu');
      const pill = document.getElementById('canvas-tr-pill');
      if (!menu || menu.hidden || !pill) return null;
      const r = menu.getBoundingClientRect();
      const pr = pill.getBoundingClientRect();
      const items = [...menu.querySelectorAll('.stand-select-item')].map((el) => ({
        key: el.dataset.projectKey,
        checked: el.getAttribute('aria-selected'),
        text: el.textContent?.trim(),
      }));
      return {
        inViewport: r.left >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight,
        rightAligned: Math.abs(r.right - pr.right) <= 2,
        usesStandSelect: menu.classList.contains('stand-select-menu') && !menu.querySelector('.canvas-filter-check'),
        items,
      };
    });
    assert.ok(menuState && menuState.inViewport, 'popover must fit within desktop viewport');
    assert.ok(menuState.rightAligned, 'desktop popover right edge must align with #canvas-tr-pill right edge');
    assert.ok(menuState.usesStandSelect, 'popover must use standard stand-select-menu style');
    assert.equal(menuState.items.length, 4); // All + alpha + stand + unassigned

    await deskPage.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-popover.png') });

    const initialTabCount = await deskPage.evaluate(() =>
      [...document.querySelectorAll('#canvas-tab-bar .canvas-tab')].filter((el) => !el.hidden).length,
    );

    // Uncheck 'stand' -> active tab switches smoothly to a visible tab
    await deskPage.evaluate(async () => {
      const { setActiveTab } = await import('/js/canvas.js');
      setActiveTab('file:stand-plan');
    });
    await settle(deskPage, 100);
    await deskPage.click('#canvas-project-filter-menu [data-project-key="stand"]');
    await settle(deskPage, 200);

    const afterFilter = await deskPage.evaluate(() => {
      const activeTab = document.querySelector('#canvas-tab-bar .canvas-tab.active');
      const visibleTabs = [...document.querySelectorAll('#canvas-tab-bar .canvas-tab')]
        .filter((el) => !el.hidden)
        .map((el) => el.dataset.tabId);
      const badge = document.querySelector('#canvas-project-filter-btn .canvas-filter-badge');
      return {
        activeId: activeTab?.dataset.tabId,
        visibleTabs,
        badgeText: badge && !badge.hidden ? badge.textContent : '',
      };
    });
    assert.ok(!afterFilter.visibleTabs.includes('file:stand-plan'));
    assert.ok(!afterFilter.visibleTabs.includes('file:stand-readme'));
    assert.equal(afterFilter.visibleTabs.length, initialTabCount - 2);
    assert.ok(afterFilter.visibleTabs.includes(afterFilter.activeId), 'active tab must switch to a visible tab');
    assert.equal(afterFilter.badgeText, '2');

    // Close popover with Escape and capture filtered state
    await deskPage.keyboard.press('Escape');
    await settle(deskPage, 150);
    assert.equal(await deskPage.locator('#canvas-project-filter-menu').isVisible(), false);
    await deskPage.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-filtered.png') });

    // Uncheck all remaining -> empty state + reset button
    await deskPage.click('#canvas-project-filter-btn');
    await settle(deskPage, 100);
    await deskPage.click('#canvas-project-filter-menu [data-project-key="alpha"]');
    await deskPage.click('#canvas-project-filter-menu [data-project-key="__unassigned__"]');
    await settle(deskPage, 150);
    assert.equal(await deskPage.locator('#canvas-filter-empty').isVisible(), true);
    await deskPage.click('#canvas-filter-empty .canvas-filter-reset-btn');
    await settle(deskPage, 150);
    assert.equal(await deskPage.locator('#canvas-filter-empty').isVisible(), false);
    const allCountAfterReset = await deskPage.evaluate(() =>
      [...document.querySelectorAll('#canvas-tab-bar .canvas-tab')].filter((el) => !el.hidden).length,
    );
    assert.equal(allCountAfterReset, initialTabCount);

    // Dark theme check + screenshot
    await deskPage.evaluate(() => {
      document.documentElement.dataset.theme = 'dark';
    });
    await settle(deskPage, 150);
    await assertPillChildrenNoInnerEdge(deskPage, '#canvas-tr-pill', 'desktop-dark #canvas-tr-pill');
    await deskPage.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-default.png') });
    await deskPage.locator('#canvas-tr-pill').screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-pill-closeup.png') });
    await deskPage.click('#canvas-project-filter-btn');
    await settle(deskPage, 150);
    await deskPage.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-popover.png') });
    await deskSess.close();

    // ── 2. Mobile 390×844 ───────────────────────────────────────────────────
    const mobSess = await createSession(browser, {
      width: 390,
      height: 844,
      hasTouch: true,
      isMobile: true,
      colorScheme: 'light',
      apiStubs: { '/api/projects': { body: MOCK_PROJECTS } },
    });
    const { page: mobPage, boot: mobBoot } = mobSess;
    await mobBoot();
    await mobPage.waitForSelector('body.mobile-layer');
    await seedTabs(mobPage);
    await mobPage.waitForFunction(async () => {
      const { getTabProject } = await import('/js/canvas.js');
      return getTabProject('file:stand-plan') === 'stand';
    }, { timeout: 5000 }).catch(() => {});
    await mobPage.evaluate(async () => {
      const { dockTo } = await import('/js/mobile/navController.js');
      dockTo('canvas');
    });
    await settle(mobPage, 350);

    const mobGeom = await mobPage.evaluate(() => {
      const pill = document.querySelector('.mf-cv-tr-pill');
      const filterBtn = document.querySelector('.mf-cv-filter');
      const stackBtn = document.querySelector('.mf-cv-stack');
      const closeBtn = document.querySelector('.mf-cv-close');
      if (!pill || !filterBtn || !stackBtn || !closeBtn) return null;
      const pr = pill.getBoundingClientRect();
      const fr = filterBtn.getBoundingClientRect();
      const sr = stackBtn.getBoundingClientRect();
      const cr = closeBtn.getBoundingClientRect();
      const activeChip = document.querySelector('.mf-strip-chip.on');
      const activeLabel = activeChip?.querySelector('.mf-strip-label');
      const ar = activeChip ? activeChip.getBoundingClientRect() : null;
      const lcs = activeLabel ? getComputedStyle(activeLabel) : null;
      const lineH = lcs ? (parseFloat(lcs.lineHeight) || 18) : 18;
      return {
        contained: pill.contains(filterBtn) && pill.contains(stackBtn),
        filterOnRight: sr.right <= fr.left + 1,
        noOverlapWithClose: cr.right < pr.left - 8,
        inViewport: pr.right <= 390 && pr.left >= 0,
        noOverflow: document.documentElement.scrollWidth <= window.innerWidth,
        chipLeftGap: ar ? Math.round(ar.left - cr.right) : 0,
        chipRightGap: ar ? Math.round(pr.left - ar.right) : 0,
        singleLineTitle: activeLabel ? (lcs.whiteSpace === 'nowrap' && activeLabel.clientHeight <= lineH * 1.6) : false,
      };
    });
    assert.ok(mobGeom && mobGeom.contained, 'mobile top-right buttons must sit inside .mf-cv-tr-pill');
    assert.ok(mobGeom.filterOnRight, 'mobile filterBtn must sit on the right of stackBtn inside .mf-cv-tr-pill');
    assert.ok(mobGeom.noOverlapWithClose, 'mobile tr-pill must not overlap close button');
    assert.ok(mobGeom.inViewport && mobGeom.noOverflow, 'mobile canvas must have zero horizontal overflow');
    assert.ok(mobGeom.singleLineTitle, 'mobile active title label must stay single-line without wrapping');
    assert.ok(mobGeom.chipLeftGap >= 8, `mobile title chip left gap must be >= 8px, got ${mobGeom.chipLeftGap}`);
    assert.ok(mobGeom.chipRightGap >= 8, `mobile title chip right gap must be >= 8px, got ${mobGeom.chipRightGap}`);

    await assertPillChildrenNoInnerEdge(mobPage, '.mf-cv-tr-pill', 'mobile-light .mf-cv-tr-pill');
    await mobPage.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390-default.png') });
    await mobPage.locator('.mf-cv-tr-pill').screenshot({ path: join(EVIDENCE_DIR, 'mobile-390-pill-closeup.png') });

    await mobPage.click('.mf-cv-filter');
    await settle(mobPage, 150);
    const mobMenuRect = await mobPage.evaluate(() => {
      const menu = document.getElementById('canvas-project-filter-menu');
      const pill = document.querySelector('.mf-cv-tr-pill');
      if (!menu || menu.hidden || !pill) return null;
      const r = menu.getBoundingClientRect();
      const pr = pill.getBoundingClientRect();
      return {
        left: r.left,
        right: r.right,
        top: r.top,
        bottom: r.bottom,
        pillRight: pr.right,
        rightAligned: Math.abs(r.right - pr.right) <= 2,
      };
    });
    assert.ok(mobMenuRect && mobMenuRect.left >= 0 && mobMenuRect.right <= 390 && mobMenuRect.bottom <= 844,
      `mobile popover must fit 390x844, got ${JSON.stringify(mobMenuRect)}`);
    assert.ok(mobMenuRect.rightAligned, `mobile popover right edge must align with .mf-cv-tr-pill right edge, got ${JSON.stringify(mobMenuRect)}`);

    await mobPage.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390-popover.png') });

    // Filter out 'stand' on mobile and verify strip updates
    await mobPage.click('#canvas-project-filter-menu [data-project-key="stand"]');
    await settle(mobPage, 200);
    const mobChipCount = await mobPage.locator('.mf-strip .mf-strip-chip').count();
    assert.equal(mobChipCount, 1); // only alpha-app (url:spec is not a doc tab)
    await mobPage.keyboard.press('Escape');
    await settle(mobPage, 150);
    await mobPage.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390-filtered.png') });

    await mobSess.close();
    console.log('PASS canvas-project-tab-filter E2E (desktop light/dark + mobile 390x844)');
  } finally {
    await browser.close();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
