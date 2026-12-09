import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { loadPlaywright, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const evidenceDir = resolve(
  process.env.CANVAS_BU_EVIDENCE ||
    resolve(import.meta.dirname, '..', '.stand', 'tmp', 'canvas-bu-browser-stream-20261209', 'evidence')
);
mkdirSync(evidenceDir, { recursive: true });

// Valid 1x1 JPEG base64 (or generated via OffscreenCanvas in browser; we use a real 1x1 JPEG)
// Better: valid 128x80 SVG-backed or real 1x1 JPEG so naturalWidth > 0 is guaranteed.
const SAMPLE_JPEG_B64 =
  '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA=';

async function installMocks(page, { failOpen = false } = {}) {
  const state = {
    openCalls: [],
    closeCalls: [],
    wsMessages: [],
  };

  await page.route('**/api/canvas/browser-open', async (route) => {
    const body = route.request().postDataJSON?.() || {};
    state.openCalls.push(body);
    if (failOpen) {
      await route.fulfill({
        status: 503,
        contentType: 'application/json',
        body: JSON.stringify({
          ok: false,
          code: 'browser-unavailable',
          error: '未找到本机 Chrome/Edge（设置 NEBFLOW_BROWSER_USE_CHROME 或安装 Chrome）',
        }),
      });
      return;
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        ok: true,
        session: 'canvas',
        tabId: 'tab-demo-1',
        ticket: 'mock-canvas-ticket-1',
        url: body.url || 'https://example.com/docs',
        title: 'Example Docs',
      }),
    });
  });

  await page.route('**/api/canvas/browser-close', async (route) => {
    const body = route.request().postDataJSON?.() || {};
    state.closeCalls.push(body);
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ ok: true, closed: true }),
    });
  });

  await page.routeWebSocket('**/ws/browser-takeover**', (ws) => {
    ws.onMessage((raw) => {
      let msg;
      try {
        msg = JSON.parse(String(raw));
      } catch {
        return;
      }
      state.wsMessages.push(msg);
      if (msg.type === 'start') {
        ws.send(JSON.stringify({ type: 'status', ready: true, timedOut: false }));
        ws.send(
          JSON.stringify({
            type: 'frame',
            frame: {
              data: SAMPLE_JPEG_B64,
              metadata: { deviceWidth: 1280, deviceHeight: 800 },
            },
          })
        );
      } else if (msg.type === 'nav') {
        ws.send(
          JSON.stringify({
            type: 'url',
            url: 'https://example.com/next-page',
            canGoBack: msg.action !== 'back',
            canGoForward: msg.action === 'back',
          })
        );
      }
    });
  });

  return state;
}

async function setTheme(page, theme) {
  await page.evaluate((th) => {
    document.documentElement.dataset.theme = th;
    document.documentElement.classList.toggle('dark', th === 'dark');
  }, theme);
  await settle(page);
}

async function openUrlTab(page, url = 'https://example.com/docs') {
  await page.evaluate(async (u) => {
    window.dispatchEvent(
      new CustomEvent('workspace-open-item', {
        detail: {
          id: `url:${u}`,
          itemType: 'url',
          url: u,
          title: 'Example Docs',
          pinned: true,
        },
      })
    );
  }, url);
  await page.waitForSelector('.canvas-tab-pane[data-type="url"] .takeover-image', { timeout: 10000 });
  await settle(page);
}

const { mod } = loadPlaywright();
const browser = await mod.chromium.launch({ headless: true });

try {
  // ── 1. Desktop (1440x900): Light + Dark + Nav + Input + Close ──
  for (const theme of ['light', 'dark']) {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const { page, boot } = await createSession(
      { newPage: () => context.newPage() },
      { width: 1440, height: 900, baseURL: 'https://stand.test/' }
    );
    const mockState = await installMocks(page);
    await boot();
    await setTheme(page, theme);
    await openUrlTab(page);

    const check = await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane[data-type="url"]');
      const bar = pane.querySelector('.canvas-url-bar');
      const backBtn = pane.querySelector('.canvas-url-nav-btn[data-nav="back"]');
      const addr = pane.querySelector('.canvas-url-address');
      const openLink = pane.querySelector('.canvas-url-open');
      const hint = pane.querySelector('.canvas-url-hint');
      const img = pane.querySelector('img.takeover-image');

      const headerEls = [
        ...document.querySelectorAll('.canvas-header, .canvas-header button, .canvas-header [role="button"], .canvas-header .canvas-tab, .canvas-corner-close, #canvas-close-btn'),
      ].filter((el) => {
        const r = el.getBoundingClientRect();
        return r.width > 0 && r.height > 0 && getComputedStyle(el).display !== 'none';
      });
      const headerBottom = headerEls.length ? Math.max(...headerEls.map((el) => el.getBoundingClientRect().bottom)) : 0;

      const barRect = bar.getBoundingClientRect();
      const backRect = backBtn.getBoundingClientRect();
      const openRect = openLink.getBoundingClientRect();
      const hitBack = document.elementFromPoint(backRect.left + backRect.width / 2, backRect.top + backRect.height / 2);
      const hitOpen = document.elementFromPoint(openRect.left + openRect.width / 2, openRect.top + openRect.height / 2);

      return {
        overflowX: document.documentElement.scrollWidth - window.innerWidth,
        barVisible: !!bar && barRect.height > 0,
        barTop: barRect.top,
        headerBottom,
        backHittable: hitBack === backBtn || backBtn.contains(hitBack),
        openLinkHittable: hitOpen === openLink || openLink.contains(hitOpen),
        addrText: addr?.textContent || '',
        openLinkText: openLink?.textContent || '',
        hintVisible: !!hint && hint.getBoundingClientRect().height > 0,
        imgWidth: img?.naturalWidth || 0,
        imgBox: img?.getBoundingClientRect().toJSON(),
      };
    });

    console.log(`desktop ${theme} geometry:`, {
      barTop: check.barTop,
      headerBottom: check.headerBottom,
      backHittable: check.backHittable,
      openLinkHittable: check.openLinkHittable,
      overflowX: check.overflowX,
    });

    assert.equal(check.overflowX, 0, `desktop ${theme}: overflowX must be 0`);
    assert.ok(check.barVisible, `desktop ${theme}: url bar visible`);
    assert.ok(
      check.barTop >= check.headerBottom - 1,
      `desktop ${theme}: url bar (${check.barTop}) must clear desktop floating header (${check.headerBottom})`
    );
    assert.ok(check.backHittable, `desktop ${theme}: back button must be hittable (not occluded)`);
    assert.ok(check.openLinkHittable, `desktop ${theme}: "在新窗口打开" link must be hittable (not occluded)`);
    assert.ok(check.addrText.includes('example.com'), `desktop ${theme}: address shown`);
    assert.equal(check.openLinkText, '在新窗口打开');
    assert.ok(check.hintVisible, `desktop ${theme}: hint visible`);
    assert.ok(check.imgWidth > 0, `desktop ${theme}: stream frame rendered`);

    if (theme === 'light') {
      // Test reload/nav + mouse click forwarding + tab close cleanup
      await page.click('.canvas-tab-pane[data-type="url"] .canvas-url-nav-btn[data-nav="reload"]');
      await settle(page);
      const afterNav = await page.evaluate(() => ({
        addr: document.querySelector('.canvas-tab-pane[data-type="url"] .canvas-url-address')?.textContent,
        backDisabled: document.querySelector('.canvas-tab-pane[data-type="url"] .canvas-url-nav-btn[data-nav="back"]')?.disabled,
      }));
      assert.ok(afterNav.addr.includes('next-page'), 'nav updates address');
      assert.equal(afterNav.backDisabled, false, 'nav updates canGoBack');

      const imgBox = check.imgBox;
      await page.mouse.click(imgBox.left + imgBox.width / 2, imgBox.top + imgBox.height / 2);
      await settle(page);
      assert.ok(
        mockState.wsMessages.some((m) => m.type === 'input' && m.event?.type === 'mousePressed'),
        'mouse click forwarded to /ws/browser-takeover'
      );
    }

    await page.screenshot({ path: `${evidenceDir}/desktop-${theme}.png`, animations: 'disabled' });

    // Close tab and verify browser-close called
    await page.evaluate(async () => {
      const { closeTab } = await import('/js/canvas.js');
      closeTab('url:https://example.com/docs');
    });
    await settle(page);
    assert.ok(
      mockState.closeCalls.some((c) => c.tabId === 'tab-demo-1'),
      `desktop ${theme}: closing url tab calls /api/canvas/browser-close`
    );

    await context.close();
  }

  // ── 2. Desktop Degradation (Chrome unavailable -> fallback card, no black screen) ──
  {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const { page, boot } = await createSession(
      { newPage: () => context.newPage() },
      { width: 1440, height: 900, baseURL: 'https://stand.test/' }
    );
    await installMocks(page, { failOpen: true });
    await boot();
    await page.evaluate(() => {
      window.dispatchEvent(
        new CustomEvent('workspace-open-item', {
          detail: {
            id: 'url:https://example.com/blocked',
            itemType: 'url',
            url: 'https://example.com/blocked',
            title: 'Blocked Page',
            pinned: true,
          },
        })
      );
    });
    await page.waitForSelector('.canvas-tab-pane[data-type="url"] .canvas-url-fallback', { timeout: 10000 });
    await settle(page);

    const fb = await page.evaluate(() => ({
      title: document.querySelector('.canvas-url-fallback-title')?.textContent,
      reason: document.querySelector('.canvas-url-fallback-reason')?.textContent,
      primary: document.querySelector('.canvas-url-fallback-primary')?.textContent,
      retry: document.querySelector('.canvas-url-fallback-retry')?.textContent,
    }));
    assert.equal(fb.title, '无法通过内置浏览器打开该页面');
    assert.ok(fb.reason.includes('未找到本机 Chrome/Edge'));
    assert.equal(fb.primary, '在新窗口打开');
    assert.equal(fb.retry, '重试');
    await page.screenshot({ path: `${evidenceDir}/desktop-fallback.png`, animations: 'disabled' });
    await context.close();
  }

  // ── 3. Mobile (390x844): Light + Dark + Top/Bottom Capsule Clearance + overflowX === 0 ──
  for (const theme of ['light', 'dark']) {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true });
    const { page, boot } = await createSession(
      { newPage: () => context.newPage() },
      { width: 390, height: 844, baseURL: 'https://stand.test/' }
    );
    await installMocks(page);
    await boot();
    await page.waitForSelector('body.mobile-layer');
    await setTheme(page, theme);

    await page.evaluate(async () => {
      window.dispatchEvent(
        new CustomEvent('workspace-open-item', {
          detail: {
            id: 'file:/tmp/sample.md',
            itemType: 'markdown',
            title: 'Sample',
            content: '# Sample',
            pinned: true,
            absPath: '/tmp/sample.md',
          },
        })
      );
      window.dispatchEvent(
        new CustomEvent('workspace-open-item', {
          detail: {
            id: 'url:https://example.com/docs',
            itemType: 'url',
            url: 'https://example.com/docs',
            title: 'Example Docs',
            pinned: true,
          },
        })
      );
      (await import('/js/mobile/navController.js')).dockTo('canvas');
    });
    await page.waitForSelector('.mf-cv-host > .canvas-tab-pane[data-type="url"].active .takeover-image', {
      timeout: 10000,
    });
    await settle(page);

    const mCheck = await page.evaluate(() => {
      const pane = document.querySelector('.mf-cv-host > .canvas-tab-pane[data-type="url"].active');
      const bar = pane.querySelector('.canvas-url-bar');
      const openLink = pane.querySelector('.canvas-url-open');
      const hint = pane.querySelector('.canvas-url-hint');
      const img = pane.querySelector('img.takeover-image');
      const strip = document.querySelector('.mf-strip');
      const dots = document.querySelector('.mf-dots');
      const dock = document.querySelector('#mobile-dock');

      const barRect = bar.getBoundingClientRect();
      const openRect = openLink.getBoundingClientRect();
      const hintRect = hint.getBoundingClientRect();
      const stripRect = strip?.getBoundingClientRect();
      const dotsRect = dots?.getBoundingClientRect();
      const dockRect = dock?.getBoundingClientRect();

      const hitOpen = document.elementFromPoint(
        openRect.left + openRect.width / 2,
        openRect.top + openRect.height / 2
      );

      return {
        overflowX: document.documentElement.scrollWidth - window.innerWidth,
        imgWidth: img?.naturalWidth || 0,
        barTop: barRect.top,
        stripBottom: stripRect ? stripRect.bottom : 0,
        hintBottom: hintRect.bottom,
        dotsTop: dotsRect && dotsRect.height > 0 ? dotsRect.top : window.innerHeight,
        dockTop: dockRect && dockRect.height > 0 ? dockRect.top : window.innerHeight,
        openLinkHittable: hitOpen === openLink || openLink.contains(hitOpen),
      };
    });

    assert.equal(mCheck.overflowX, 0, `mobile ${theme}: overflowX must be 0`);
    assert.ok(mCheck.imgWidth > 0, `mobile ${theme}: stream frame rendered`);
    assert.ok(
      mCheck.barTop >= mCheck.stripBottom - 1,
      `mobile ${theme}: url bar (${mCheck.barTop}) must clear top .mf-strip (${mCheck.stripBottom})`
    );
    assert.ok(mCheck.openLinkHittable, `mobile ${theme}: "在新窗口打开" link must be hittable (not occluded)`);
    assert.ok(
      mCheck.hintBottom <= mCheck.dotsTop + 1,
      `mobile ${theme}: bottom hint (${mCheck.hintBottom}) must clear .mf-dots (${mCheck.dotsTop})`
    );
    assert.ok(
      mCheck.hintBottom <= mCheck.dockTop + 1,
      `mobile ${theme}: bottom hint (${mCheck.hintBottom}) must clear #mobile-dock (${mCheck.dockTop})`
    );

    await page.screenshot({ path: `${evidenceDir}/mobile-${theme}.png`, animations: 'disabled' });
    await context.close();
  }

  console.log('ALL PLAYWRIGHT CHECKS PASSED. Screenshots saved to:', evidenceDir);
} finally {
  await browser.close();
}
