#!/usr/bin/env node
// Mobile favorites search collapse visual regression: real scroll thresholds, click expansion and captured transition frame.
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const SHOT_DIR = process.env.FAV_SEARCH_SHOT_DIR || 'D:/stand-tmp/stand-favorites-search-20261204';
mkdirSync(SHOT_DIR, { recursive: true });
const CHECKS = [];
const check = (name, ok, details = '') => { CHECKS.push({ name, ok }); console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${ok ? '' : ` — ${details}`}`); };
const SEED = Array.from({ length: 35 }, (_, i) => ({ path: `/w/docs/item-${i}.md`, title: `收藏条目 ${i + 1}`, savedAt: Date.now() - i * 60000 }));
const PNG_1PX = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=', 'base64');

async function setupRoutes(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });
  await page.route('**/api/nf-authcheck', route => route.fulfill({ status: 204 }));
  await page.route('**/api/canvas-favorites', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: [] }) }));
  await page.route('**/api/nf-ticket', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets: {} }) }));
  await page.route(/\/api\/nf-file/, route => {
    const p = new URL(route.request().url()).searchParams.get('path') || '';
    return /\.(png|jpe?g|webp)$/i.test(p)
      ? route.fulfill({ status: 200, contentType: 'image/png', body: PNG_1PX })
      : route.fulfill({ status: 200, contentType: 'text/markdown', body: '# fixture' });
  });
}

function diffRect(a, b) {
  return Math.max(
    Math.abs(a.x - b.x),
    Math.abs(a.y - b.y),
    Math.abs(a.width - b.width),
    Math.abs(a.height - b.height),
  );
}

async function main() {
  const { mod } = loadPlaywright();
  const pw = mod.playwright || mod;
  const { browser } = await launchBrowser(pw);
  const session = await createSession(browser, { width: 375, height: 812, hasTouch: true, colorScheme: 'light' });
  const page = session.page;
  page.setDefaultNavigationTimeout(120000);
  page.on('pageerror', error => console.error('[pageerror]', error.stack || error.message));

  const motionSession = await createSession(browser, { width: 375, height: 812, isMobile: true, hasTouch: true, colorScheme: 'light' });
  const motionPage = motionSession.page;
  motionPage.setDefaultNavigationTimeout(120000);
  await motionPage.emulateMedia({ reducedMotion: 'no-preference' });

  try {
    await setupRoutes(page);
    await session.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'fav-search-collapse', messages: [] });
    await page.evaluate(async entries => {
      const nav = await import('/js/mobile/navController.js');
      await nav.dockTo('workbench');
      const fav = await import('/js/canvasFavorites.js');
      for (const item of entries) fav.toggleFavoritePath(item);
      await import('/js/mobile/bootstrap.js');
      await new Promise(resolve => setTimeout(resolve, 400));
      (await import('/js/canvasFavoritesPage.js')).openFavoritesPage();
    }, SEED);
    await page.waitForSelector('#canvas-fav-page .cfp-row', { timeout: 15000 });
    await settle(page, 300);

    const bar = page.locator('#canvas-fav-page .mh-search-bar');
    const favExpandedRect = await bar.boundingBox();
    await page.screenshot({ path: join(SHOT_DIR, 'mobile-favorites-search-expanded.png') });
    check('initial expanded field visible', !!favExpandedRect && favExpandedRect.width > 200, JSON.stringify(favExpandedRect));

    const expandedBodyHeight = await page.locator('#canvas-fav-page .cfp-body').evaluate(el => el.getBoundingClientRect().height);
    await page.evaluate(() => document.querySelector('#canvas-fav-page .cfp-search-input').blur());
    await page.waitForFunction(() => {
      const e = document.querySelector('#canvas-fav-page .cfp-body');
      return e && e.scrollHeight > e.clientHeight + 200;
    });
    await page.locator('#canvas-fav-page .cfp-body').evaluate(el => {
      el.scrollTop = 40;
      el.dispatchEvent(new Event('scroll', { bubbles: false }));
    });
    await page.waitForFunction(() => {
      const dock = document.querySelector('#canvas-fav-page .mh-search-dock');
      const b = dock?.querySelector('.mh-search-bar');
      const r = b?.getBoundingClientRect();
      return dock?.classList.contains('mh-search-collapsed')
        && r && Math.abs(r.x - (innerWidth - 64)) <= 1
        && Math.abs(r.right - (innerWidth - 16)) <= 1
        && Math.abs(r.y - 16) <= 1
        && Math.abs(r.width - 48) <= 1
        && Math.abs(r.height - 48) <= 1;
    }, null, { timeout: 5000 });
    await settle(page, 100);

    const favCollapsedRect = await bar.boundingBox();
    const collapsedBodyHeight = await page.locator('#canvas-fav-page .cfp-body').evaluate(el => el.getBoundingClientRect().height);
    check('scroll host height unchanged collapsed/expanded', Math.abs(expandedBodyHeight - collapsedBodyHeight) <= 1, JSON.stringify({ expandedBodyHeight, collapsedBodyHeight }));
    check('collapsed top-right search button visible and clickable', !!favCollapsedRect && favCollapsedRect.width >= 44 && favCollapsedRect.height >= 44 && favCollapsedRect.x + favCollapsedRect.width <= 375 - 12, JSON.stringify(favCollapsedRect));
    await page.screenshot({ path: join(SHOT_DIR, 'mobile-favorites-search-collapsed.png') });

    // Reduce-motion check: click collapsed button expands & focuses without stuck layout
    await bar.click();
    await page.waitForFunction(() => document.activeElement?.classList.contains('cfp-search-input'));
    check('click collapsed capsule focuses input and expands', await page.locator('#canvas-fav-page .cfp-search').evaluate(el => !el.classList.contains('mh-search-collapsed')));
    await settle(page, 100);
    const expandedAfterClick = await bar.boundingBox();
    check('expanded search field returns to full width', !!expandedAfterClick && expandedAfterClick.width > 200 && Math.abs(expandedAfterClick.y - favExpandedRect.y) <= 0.5, JSON.stringify({ expandedAfterClick, favExpandedRect }));
    await page.screenshot({ path: join(SHOT_DIR, 'mobile-favorites-search-expanded-click.png') });

    // Scroll back to top also keeps expanded state
    await page.locator('#canvas-fav-page .cfp-search-input').evaluate(el => el.blur());
    await page.locator('#canvas-fav-page .cfp-body').evaluate(el => { el.scrollTop = 40; el.dispatchEvent(new Event('scroll')); });
    await page.waitForFunction(() => document.querySelector('#canvas-fav-page .mh-search-dock').classList.contains('mh-search-collapsed'));
    await page.locator('#canvas-fav-page .cfp-body').evaluate(el => { el.scrollTop = 0; el.dispatchEvent(new Event('scroll')); });
    await page.waitForFunction(() => !document.querySelector('#canvas-fav-page .mh-search-dock').classList.contains('mh-search-collapsed'));
    check('scrollTop <=4 expands', await page.locator('#canvas-fav-page .cfp-search').evaluate(el => !el.classList.contains('mh-search-collapsed')));

    const title = await page.locator('#canvas-fav-page .cfp-row-title').first().evaluate(el => ({
      text: el.textContent,
      scrollWidth: el.scrollWidth,
      clientWidth: el.clientWidth,
      overflow: getComputedStyle(el).textOverflow,
    }));
    check('title does not ellipsize', title.overflow !== 'ellipsis' || title.scrollWidth <= title.clientWidth, JSON.stringify(title));

    // Close favorites page and measure messages page in both expanded and collapsed states
    await page.evaluate(async () => {
      (await import('/js/canvasFavoritesPage.js')).closeFavoritesPage();
      (await import('/js/mobile/socialSearch.js')).activateSocialSearch();
      await (await import('/js/mobile/navController.js')).dockTo('messages');
    });
    const messageBar = page.locator('.mobile-page[data-page="messages"] .mh-search-bar');
    await messageBar.waitFor({ state: 'visible', timeout: 10000 });
    await settle(page, 200);
    const msgExpandedRect = await messageBar.boundingBox();
    check('expanded favorites bar matches message bar y and size', Math.abs(favExpandedRect.y - msgExpandedRect.y) <= 0.5 && Math.abs(favExpandedRect.height - msgExpandedRect.height) <= 0.5 && Math.abs(favExpandedRect.width - msgExpandedRect.width) <= 0.5, JSON.stringify({ favExpandedRect, msgExpandedRect }));

    await page.locator('#fm-conversations').evaluate(el => {
      el.innerHTML = '<div style="height:1200px"></div>';
      el.style.cssText += ';height:200px;max-height:200px;overflow-y:scroll;';
    });
    await page.waitForFunction(() => {
      const e = document.querySelector('#fm-conversations');
      return e && e.scrollHeight > e.clientHeight + 200;
    });
    await page.locator('.mobile-page[data-page="messages"] .mh-search-input').evaluate(el => el.blur());
    await page.locator('#fm-conversations').evaluate(el => {
      el.scrollTop = 40;
      el.dispatchEvent(new Event('scroll', { bubbles: false }));
    });
    await page.waitForFunction(() => {
      const dock = document.querySelector('.mobile-page[data-page="messages"] .mh-search-dock');
      const b = dock?.querySelector('.mh-search-bar');
      const r = b?.getBoundingClientRect();
      return dock?.classList.contains('mh-search-collapsed')
        && r && Math.abs(r.right - (innerWidth - 16)) <= 1
        && Math.abs(r.top - 16) <= 1
        && Math.abs(r.width - 48) <= 1
        && Math.abs(r.height - 48) <= 1;
    }, null, { timeout: 5000 });
    await settle(page, 100);
    const msgCollapsedRect = await messageBar.boundingBox();
    check('collapsed favorites FAB matches message FAB position and size', diffRect(favCollapsedRect, msgCollapsedRect) <= 0.5, JSON.stringify({ favCollapsedRect, msgCollapsedRect }));

    // Motion context (prefers-reduced-motion: no-preference): verify CSS transition runs on expand
    await setupRoutes(motionPage);
    await motionSession.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'fav-search-collapse-motion', messages: [] });
    await motionPage.evaluate(async entries => {
      const nav = await import('/js/mobile/navController.js');
      await nav.dockTo('workbench');
      const fav = await import('/js/canvasFavorites.js');
      for (const item of entries) fav.toggleFavoritePath(item);
      await import('/js/mobile/bootstrap.js');
      await new Promise(resolve => setTimeout(resolve, 400));
      (await import('/js/canvasFavoritesPage.js')).openFavoritesPage();
    }, SEED);
    await motionPage.waitForSelector('#canvas-fav-page .cfp-row', { timeout: 15000 });
    await motionPage.evaluate(() => document.querySelector('#canvas-fav-page .cfp-search-input').blur());
    await motionPage.waitForFunction(() => {
      const e = document.querySelector('#canvas-fav-page .cfp-body');
      return e && e.scrollHeight > e.clientHeight + 200;
    });
    await motionPage.locator('#canvas-fav-page .cfp-body').evaluate(el => {
      el.scrollTop = 40;
      el.dispatchEvent(new Event('scroll', { bubbles: false }));
    });
    await motionPage.waitForFunction(() => document.querySelector('#canvas-fav-page .mh-search-dock')?.classList.contains('mh-search-collapsed'));
    await settle(motionPage, 400);

    const motionBar = motionPage.locator('#canvas-fav-page .mh-search-bar');
    await motionBar.click();
    const animations = await motionPage.locator('#canvas-fav-page .mh-search-dock').evaluate(dock =>
      dock.getAnimations({ subtree: true }).map(a => ({
        prop: a.transitionProperty || a.animationName,
        duration: a.effect?.getComputedTiming?.().duration,
        state: a.playState,
      }))
    );
    check('search dock transition/animation registered in no-preference context', animations.some(a => Number(a.duration) >= 200), JSON.stringify(animations));
    await settle(motionPage, 350);
    const motionExpandedRect = await motionBar.boundingBox();
    check('expanded search field animates to end state', !!motionExpandedRect && motionExpandedRect.width > 200 && Math.abs(motionExpandedRect.y - favExpandedRect.y) <= 0.5, JSON.stringify(motionExpandedRect));
    await motionPage.screenshot({ path: join(SHOT_DIR, 'mobile-favorites-search-transition.png') });
  } finally {
    await session.close();
    await motionSession.close();
    await browser.close();
  }
  const failed = CHECKS.filter(row => !row.ok);
  console.log(`favorites-search-collapse: ${CHECKS.length - failed.length}/${CHECKS.length} checks passed`);
  if (failed.length) process.exitCode = 1;
}
main().catch(error => { console.error(error); process.exitCode = 1; });
