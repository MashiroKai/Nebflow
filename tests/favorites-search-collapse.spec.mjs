#!/usr/bin/env node
// Mobile favorites search collapse visual regression: real scroll thresholds, click expansion and captured transition frame.
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const SHOT_DIR = process.env.FAV_SEARCH_SHOT_DIR || 'D:/stand-tmp/stand-favorites-search-20261204';
mkdirSync(SHOT_DIR, { recursive: true });
const CHECKS = [];
const check = (name, ok, details = '') => { CHECKS.push({ name, ok }); console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${ok ? '' : ` — ${details}`}`); };
const SEED = Array.from({ length: 35 }, (_, i) => ({ path: `/w/docs/item-${i}.md`, title: `收藏条目 ${i + 1}`, savedAt: Date.now() - i * 60000 }));

async function main() {
  const { mod } = loadPlaywright();
  const pw = mod.playwright || mod;
  const { browser } = await launchBrowser(pw);
  const session = await createSession(browser, { width: 375, height: 812, hasTouch: true, colorScheme: 'light' });
  const page = session.page;
  try {
    await page.addInitScript(() => { localStorage.setItem('nebflow_token', 'e2e-token'); localStorage.setItem('nebflow_locale', 'zh-CN'); });
    await page.route('**/api/nf-authcheck', route => route.fulfill({ status: 204 }));
    await page.route('**/api/canvas-favorites', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: [] }) }));
    await page.route('**/api/nf-ticket', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets: {} }) }));
    await page.route('**/api/nf-file**', route => route.fulfill({ status: 200, contentType: 'text/plain', body: 'fixture' }));
    await session.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'fav-search-collapse', messages: [] });
    await page.evaluate(async entries => {
      const fav = await import('/js/canvasFavorites.js');
      for (const item of entries) fav.toggleFavoritePath(item);
      await (await import('/js/mobile/navController.js')).dockTo('workbench');
      (await import('/js/canvasFavoritesPage.js')).openFavoritesPage();
    }, SEED);
    await page.waitForSelector('#canvas-fav-page .cfp-row', { timeout: 15000 });
    await settle(page, 300);
    const bar = page.locator('#canvas-fav-page .cfp-search-bar');
    const input = page.locator('#canvas-fav-page .cfp-search-input');
    const pageBox = await bar.boundingBox();
    await page.screenshot({ path: join(SHOT_DIR, 'mobile-favorites-search-expanded.png') });
    check('initial expanded field visible', !!pageBox && pageBox.width > 200);
    await page.evaluate(() => { const input = document.querySelector('#canvas-fav-page .cfp-search-input'); input.blur(); document.querySelector('#canvas-fav-page .cfp-body').scrollTop = 40; });
    await page.locator('#canvas-fav-page .cfp-body').evaluate(el => el.dispatchEvent(new Event('scroll', { bubbles: false })));
    await page.waitForFunction(() => document.querySelector('#canvas-fav-page .cfp-search').classList.contains('is-collapsed'));
    const label = page.locator('#canvas-fav-page .cfp-search-label');
    const labelRead = await label.evaluate(el => ({ text: el.textContent, width: el.clientWidth, scrollWidth: el.scrollWidth, height: el.clientHeight }));
    check('scrollTop >24 collapses and label does not clip', labelRead.text === '搜索收藏' && labelRead.width > 0 && labelRead.scrollWidth <= labelRead.width, JSON.stringify(labelRead));
    await page.screenshot({ path: join(SHOT_DIR, 'mobile-favorites-search-collapsed.png') });
    await bar.click();
    await page.waitForFunction(() => document.activeElement?.classList.contains('cfp-search-input'));
    check('click collapsed capsule focuses input and expands', await page.locator('#canvas-fav-page .cfp-search').evaluate(el => !el.classList.contains('is-collapsed')));
    await page.screenshot({ path: join(SHOT_DIR, 'mobile-favorites-search-expanded-click.png') });
    const boxBefore = await bar.boundingBox();
    await page.locator('#canvas-fav-page .cfp-search-input').evaluate(el => el.blur());
    await page.locator('#canvas-fav-page .cfp-body').evaluate(el => { el.scrollTop = 40; el.dispatchEvent(new Event('scroll')); });
    const transitionFrame = await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => {
      const rect = document.querySelector('#canvas-fav-page .cfp-search-bar').getBoundingClientRect();
      resolve({ width: rect.width, label: document.querySelector('#canvas-fav-page .cfp-search-label').getBoundingClientRect().width });
    }))));
    await page.screenshot({ path: join(SHOT_DIR, 'mobile-favorites-search-transition.png') });
    check('transition intermediate frame captured', transitionFrame.width > 0 && transitionFrame.width < (boxBefore?.width ?? Infinity), JSON.stringify(transitionFrame));
    await page.locator('#canvas-fav-page .cfp-body').evaluate(el => { el.scrollTop = 0; el.dispatchEvent(new Event('scroll')); });
    await page.waitForFunction(() => !document.querySelector('#canvas-fav-page .cfp-search').classList.contains('is-collapsed'));
    check('scrollTop <=4 expands', await page.locator('#canvas-fav-page .cfp-search').evaluate(el => !el.classList.contains('is-collapsed')));
  } finally {
    await session.close();
    await browser.close();
  }
  const failed = CHECKS.filter(row => !row.ok);
  console.log(`favorites-search-collapse: ${CHECKS.length - failed.length}/${CHECKS.length} checks passed`);
  if (failed.length) process.exitCode = 1;
}
main().catch(error => { console.error(error); process.exitCode = 1; });
