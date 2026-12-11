#!/usr/bin/env node
import assert from 'node:assert/strict';
import { existsSync, mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = process.argv[2]
  || resolve('D:/stand/stand/.stand/tmp/task-settings-mobile-info-perm-logo-20261211/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MOCK_CONFIG = {
  llm: {
    providers: {
      anthropic: {
        baseUrl: 'https://api.anthropic.com/v1/',
        protocol: 'anthropic',
        apiKey: '***',
        models: [
          { id: 'claude-sonnet-4', contextWindow: 200000 },
          { id: 'claude-haiku-4', contextWindow: 200000 },
        ],
      },
    },
    fallback: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
  },
  safety: { defaultMode: 'confirm-edits' },
  thinking: { enabled: true, effort: 'max', budgetTokens: 32768 },
};

function buildApiStubs() {
  return {
    '/api/config': { body: MOCK_CONFIG },
    '/api/config/imagegen': { body: { providers: {} } },
    '/api/models': {
      body: {
        models: [
          { ref: 'anthropic/claude-sonnet-4', provider: 'anthropic', label: 'claude-sonnet-4' },
          { ref: 'anthropic/claude-haiku-4', provider: 'anthropic', label: 'claude-haiku-4' },
        ],
      },
    },
    '/api/safety': { body: { defaultMode: 'confirm-edits' } },
    '/api/agents/bot-default/model': {
      body: {
        mode: 'explicit',
        chain: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
        effectiveChain: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
        runningCount: 0,
        settable: true,
      },
    },
    '/api/agents/subagent/model': {
      body: {
        mode: 'explicit',
        chain: { preferred: 'anthropic/claude-haiku-4', fallbacks: [] },
        effectiveChain: { preferred: 'anthropic/claude-haiku-4', fallbacks: [] },
        runningCount: 0,
        settable: true,
      },
    },
    '/api/agents/small-llm/model': {
      body: {
        mode: 'explicit',
        chain: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
        effectiveChain: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
        runningCount: 0,
        settable: true,
      },
    },
  };
}

async function assertSafetySingleRowAndNoDuplicate(page, label) {
  const info = await page.evaluate(() => {
    const sec = document.getElementById('safety-default-section');
    if (!sec) return null;
    const cardTitleCount = sec.querySelectorAll('.set-card-title').length;
    const row = sec.querySelector('.settings-safety-default-row');
    const titleEl = row?.querySelector('.set-row-title');
    const infoBtn = row?.querySelector('.mp-info-btn');
    const picker = row?.querySelector('.settings-safety-default-picker');
    const tr = titleEl?.getBoundingClientRect();
    const ir = infoBtn?.getBoundingClientRect();
    const pr = picker?.getBoundingClientRect();
    const rr = row?.getBoundingClientRect();
    return {
      cardTitleCount,
      titleText: titleEl?.textContent?.trim() || '',
      titleCenterY: tr ? tr.top + tr.height / 2 : null,
      infoCenterY: ir ? ir.top + ir.height / 2 : null,
      infoLeft: ir?.left ?? null,
      titleRight: tr?.right ?? null,
      pickerCenterY: pr ? pr.top + pr.height / 2 : null,
      pickerRight: pr?.right ?? null,
      pickerWidth: pr?.width ?? null,
      rowWidth: rr?.width ?? null,
    };
  });
  assert.ok(info, `${label}: #safety-default-section must exist`);
  assert.equal(info.cardTitleCount, 0, `${label}: #safety-default-section must not render duplicate .set-card-title`);
  assert.equal(info.titleText, '默认权限模式', `${label}: safety row title must be 默认权限模式`);
  assert.ok(Math.abs(info.titleCenterY - info.infoCenterY) <= 6, `${label}: i button must sit on same line as title`);
  assert.ok(info.infoLeft >= info.titleRight - 1, `${label}: i button must sit to the right of title`);
  assert.ok(Math.abs(info.titleCenterY - info.pickerCenterY) <= 8, `${label}: picker must sit on same row as title`);
  assert.ok(info.pickerWidth < info.rowWidth * 0.65, `${label}: picker must be compact right-side capsule, not full-width`);
}

async function assertInlineStandLogoVisible(page, label) {
  const logo = await page.evaluate(() => {
    const link = document.getElementById('settings-about-brand-home');
    const svg = link?.querySelector('svg.about-brand-logo-svg');
    const path = svg?.querySelector('path');
    if (!link || !svg || !path) return null;
    const sr = svg.getBoundingClientRect();
    const lr = link.getBoundingClientRect();
    const cs = getComputedStyle(svg);
    const lcs = getComputedStyle(link);
    return {
      linkW: lr.width,
      linkH: lr.height,
      svgW: sr.width,
      svgH: sr.height,
      svgDisplay: cs.display,
      svgVisibility: cs.visibility,
      color: lcs.color,
      hasPathD: Boolean(path.getAttribute('d') && path.getAttribute('d').length > 40),
      imgCount: link.querySelectorAll('img').length,
    };
  });
  assert.ok(logo, `${label}: #settings-about-brand-home svg.about-brand-logo-svg must exist`);
  assert.equal(logo.imgCount, 0, `${label}: must not rely on external <img> that can 404`);
  assert.ok(logo.linkW >= 20 && logo.linkH >= 20, `${label}: logo link box must be >= 20x20`);
  assert.ok(logo.svgW >= 14 && logo.svgH >= 14, `${label}: SVG logo must render >= 14x14 (got ${logo.svgW}x${logo.svgH})`);
  assert.equal(logo.svgDisplay, 'block', `${label}: SVG logo must be display:block`);
  assert.equal(logo.svgVisibility, 'visible', `${label}: SVG logo must be visible`);
  assert.ok(logo.hasPathD, `${label}: SVG logo path geometry must be present`);
}

async function run() {
  const pwRes = loadPlaywright();
  const { browser } = await launchBrowser(pwRes.mod);
  const apiStubs = buildApiStubs();
  try {
    // 1. Mobile 390x844 dark (hasTouch: true, isMobile: true) with /brand/** blocked (404)
    const mob = await createSession(browser, {
      width: 390,
      height: 844,
      colorScheme: 'dark',
      isMobile: true,
      hasTouch: true,
      apiStubs,
    });
    const { page: pMob, boot: bootMob } = mob;
    const pageErrors = [];
    pMob.on('pageerror', (e) => pageErrors.push(e.message));
    await pMob.route('**/brand/**', (route) => route.fulfill({ status: 404, body: 'Not Found' }));
    await pMob.addInitScript(() => localStorage.setItem('nebflow_locale', 'zh-CN'));
    await bootMob({ config: MOCK_CONFIG });
    await settle(pMob);

    await pMob.evaluate(() => document.getElementById('settings-btn')?.click());
    await pMob.waitForSelector('#settings-modal', { state: 'visible' });
    await settle(pMob, 250);

    // Open 3-model defaults disclosure via touch tap
    await pMob.locator('[data-settings-disclosure="models"]').tap();
    await pMob.waitForSelector('#model-chain-section-body [data-role="bot-default"]', { state: 'visible' });
    await settle(pMob, 250);

    // Verify redundant hint text removed
    assert.equal(await pMob.locator('#model-chain-hint').count(), 0, 'mobile: #model-chain-hint must be removed');

    // Verify every i button in 3-model defaults AND safety-default opens popover on mobile tap()
    const infoBtns = pMob.locator('#settings-content .mp-info-btn');
    const btnCount = await infoBtns.count();
    assert.ok(btnCount >= 3, `mobile: expected >=3 .mp-info-btn in settings, got ${btnCount}`);

    for (let i = 0; i < btnCount; i++) {
      const btn = infoBtns.nth(i);
      await btn.scrollIntoViewIfNeeded();
      await settle(pMob, 100);
      await btn.tap();
      await pMob.waitForSelector('.mp-info-popover', { state: 'visible', timeout: 3000 });
      const popMetrics = await pMob.evaluate(() => {
        const pop = document.querySelector('.mp-info-popover');
        if (!pop) return null;
        const r = pop.getBoundingClientRect();
        const cs = getComputedStyle(pop);
        return {
          left: r.left,
          right: r.right,
          width: r.width,
          scrollWidth: pop.scrollWidth,
          clientWidth: pop.clientWidth,
          vpW: window.innerWidth,
          bg: cs.backgroundColor,
          color: cs.color,
        };
      });
      assert.ok(popMetrics, `mobile: popover ${i} metrics must exist`);
      assert.ok(popMetrics.left >= 8 && popMetrics.right <= popMetrics.vpW - 8, `mobile: popover ${i} must stay inside 390px viewport`);
      assert.ok(popMetrics.scrollWidth <= popMetrics.clientWidth + 1, `mobile: popover ${i} must not overflow horizontally`);
      assert.notEqual(popMetrics.bg, 'rgb(255, 255, 255)', `mobile: dark mode popover ${i} must not have white background`);
      if (i === 0) {
        await pMob.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark-3-models-and-popover.png') });
      }
      // Tap outside to close
      await pMob.locator('body').tap({ position: { x: 8, y: 8 } });
      await settle(pMob, 150);
      assert.equal(await pMob.locator('.mp-info-popover').count(), 0, `mobile: popover ${i} must close on outside tap`);
    }

    // Verify safety-default single row & scroll to bottom Stand Logo
    await pMob.locator('#safety-default-section').scrollIntoViewIfNeeded();
    await settle(pMob, 150);
    await assertSafetySingleRowAndNoDuplicate(pMob, 'mobile');

    await pMob.locator('#settings-about-brand-home').scrollIntoViewIfNeeded();
    await settle(pMob, 150);
    await assertInlineStandLogoVisible(pMob, 'mobile');
    await pMob.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark-safety-and-logo.png') });
    assert.equal(pageErrors.length, 0, `mobile pageErrors: ${pageErrors.join('; ')}`);
    await mob.close();

    // 2. Desktop 1440x900 dark
    const desk = await createSession(browser, {
      width: 1440,
      height: 900,
      colorScheme: 'dark',
      apiStubs,
    });
    const { page: pDesk, boot: bootDesk } = desk;
    await pDesk.route('**/brand/**', (route) => route.fulfill({ status: 404, body: 'Not Found' }));
    await pDesk.addInitScript(() => localStorage.setItem('nebflow_locale', 'zh-CN'));
    await bootDesk({ config: MOCK_CONFIG });
    await settle(pDesk);

    await pDesk.click('#settings-btn');
    await pDesk.waitForSelector('#settings-modal', { state: 'visible' });
    await pDesk.click('[data-settings-disclosure="models"]');
    await pDesk.waitForSelector('#model-chain-section-body [data-role="bot-default"]', { state: 'visible' });
    assert.equal(await pDesk.locator('#model-chain-hint').count(), 0, 'desktop: #model-chain-hint must be removed');

    await assertSafetySingleRowAndNoDuplicate(pDesk, 'desktop');
    await pDesk.locator('#settings-about-brand-home').scrollIntoViewIfNeeded();
    await settle(pDesk, 150);
    await assertInlineStandLogoVisible(pDesk, 'desktop');
    await pDesk.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-settings-safety-logo.png') });
    await desk.close();

    // 3. Verify built web-dist index.html & bundle exist
    assert.ok(existsSync(resolve('build/web-dist/index.html')), 'build/web-dist/index.html must exist');
    console.log('PASS settings-mobile-info-perm-logo');
  } finally {
    await browser.close();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
