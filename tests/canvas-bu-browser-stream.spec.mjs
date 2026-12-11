import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { loadPlaywright, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const evidenceDir = resolve(
  process.env.CANVAS_BU_EVIDENCE ||
    'D:/stand/stand/.stand/tmp/task-bu-cu-canvas-adapt-20261211/evidence'
);
mkdirSync(evidenceDir, { recursive: true });

// Fallback 1x1 JPEG; replaced at runtime with a crisp 640x400 (16:10) frame when canvas is available.
const FALLBACK_JPEG_B64 =
  '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA=';

async function makeMockFrameB64(page, label = 'Built-in Browser Stream') {
  return page.evaluate((text) => {
    try {
      const c = document.createElement('canvas');
      c.width = 640;
      c.height = 400;
      const ctx = c.getContext('2d');
      ctx.fillStyle = '#0f172a';
      ctx.fillRect(0, 0, 640, 400);
      ctx.fillStyle = '#1e293b';
      ctx.fillRect(24, 24, 592, 48);
      ctx.fillStyle = '#38bdf8';
      ctx.beginPath();
      ctx.arc(52, 48, 8, 0, Math.PI * 2);
      ctx.fill();
      ctx.fillStyle = '#e2e8f0';
      ctx.font = 'bold 20px sans-serif';
      ctx.fillText(text, 76, 55);
      ctx.fillStyle = '#334155';
      ctx.fillRect(24, 92, 592, 284);
      ctx.fillStyle = '#94a3b8';
      ctx.font = '15px sans-serif';
      ctx.fillText('16:10 Canvas Adapted Viewport', 48, 136);
      return c.toDataURL('image/jpeg', 0.85).split(',')[1];
    } catch {
      return null;
    }
  }, label);
}

async function installMocks(page, { failOpen = false, frames = { bu: FALLBACK_JPEG_B64, cu: FALLBACK_JPEG_B64 } } = {}) {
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
              data: frames.bu,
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

  await page.routeWebSocket('**/ws/cu-watch**', (ws) => {
    ws.onMessage((raw) => {
      let msg;
      try {
        msg = JSON.parse(String(raw));
      } catch {
        return;
      }
      if (msg.type === 'start') {
        ws.send(JSON.stringify({ type: 'status', ready: true }));
        ws.send(
          JSON.stringify({
            type: 'frame',
            frame: {
              data: frames.cu,
              metadata: { width: 1280, height: 800 },
            },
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

async function openCuTab(page) {
  await page.evaluate(async () => {
    window.dispatchEvent(
      new CustomEvent('workspace-open-item', {
        detail: {
          id: 'cu-watch:demo-win',
          itemType: 'cu-watch',
          ticket: 'mock-cu-ticket-1',
          title: 'Desktop Window (CU)',
          pinned: true,
        },
      })
    );
  });
  await page.waitForSelector('.canvas-tab-pane[data-type="cu-watch"] .takeover-image', { timeout: 10000 });
  await settle(page);
}

const { mod } = loadPlaywright();
const browser = await mod.chromium.launch({ headless: true });

try {
  // ── 1. BU Desktop (1280x800): Light + Dark + Capsules + No Legacy Bar/Hint + Nav + Input + Close ──
  for (const theme of ['light', 'dark']) {
    const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const { page, boot } = await createSession(
      { newPage: () => context.newPage() },
      { width: 1280, height: 800, baseURL: 'https://stand.test/' }
    );
    const frames = { bu: FALLBACK_JPEG_B64, cu: FALLBACK_JPEG_B64 };
    const mockState = await installMocks(page, { frames });
    await boot();
    frames.bu = (await makeMockFrameB64(page, 'BU Built-in Browser')) || FALLBACK_JPEG_B64;
    await setTheme(page, theme);

    // Open a markdown tab first to prove #canvas-notes-fab does NOT leak onto BU tab
    await page.evaluate(() => {
      window.dispatchEvent(
        new CustomEvent('workspace-open-item', {
          detail: {
            id: 'file:/tmp/sample.md',
            itemType: 'markdown',
            title: 'Sample.md',
            content: '# Sample',
            pinned: true,
            absPath: '/tmp/sample.md',
          },
        })
      );
    });
    await settle(page);
    await openUrlTab(page);

    const check = await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane[data-type="url"]');
      const vp = pane.querySelector('.takeover-viewport');
      const img = pane.querySelector('img.takeover-image');
      const leftPills = pane.querySelector('.live-viewer-pills-left');
      const rightPills = pane.querySelector('.live-viewer-pills');
      const reloadBtn = pane.querySelector('.canvas-url-nav-btn[data-nav="reload"]');
      const openLink = pane.querySelector('.canvas-url-open-btn');
      const zoomBtn = pane.querySelector('.takeover-zoom');
      const paneRect = pane.getBoundingClientRect();
      const vpRect = vp.getBoundingClientRect();
      const imgRect = img.getBoundingClientRect();
      const leftRect = leftPills.getBoundingClientRect();
      const rightRect = rightPills.getBoundingClientRect();
      const reloadRect = reloadBtn.getBoundingClientRect();
      const openRect = openLink.getBoundingClientRect();
      const zoomRect = zoomBtn.getBoundingClientRect();
      const hitReload = document.elementFromPoint(reloadRect.left + reloadRect.width / 2, reloadRect.top + reloadRect.height / 2);
      const hitOpen = document.elementFromPoint(openRect.left + openRect.width / 2, openRect.top + openRect.height / 2);
      const hitZoom = document.elementFromPoint(zoomRect.left + zoomRect.width / 2, zoomRect.top + zoomRect.height / 2);
      return {
        overflowX: document.documentElement.scrollWidth - window.innerWidth,
        hasLegacyBar: !!pane.querySelector('.canvas-url-bar'),
        hasLegacyHint: !!pane.querySelector('.canvas-url-hint'),
        hasLegacyText: pane.textContent.includes('内置浏览器实时流') || pane.textContent.includes('可点击、滚动与输入'),
        hasNotesFab: !!document.querySelector('#canvas-notes-fab'),
        imgWidth: img.naturalWidth,
        imgHeight: imgRect.height,
        vpHeight: vpRect.height,
        paneMidX: paneRect.left + paneRect.width / 2,
        leftRight: leftRect.right,
        rightLeft: rightRect.left,
        imgBottom: imgRect.bottom,
        pillsTop: Math.min(leftRect.top, rightRect.top),
        reloadHittable: hitReload === reloadBtn || reloadBtn.contains(hitReload),
        openHittable: hitOpen === openLink || openLink.contains(hitOpen),
        zoomHittable: hitZoom === zoomBtn || zoomBtn.contains(hitZoom),
        imgBox: imgRect.toJSON(),
      };
    });

    console.log(`BU desktop ${theme}:`, check);
    assert.equal(check.overflowX, 0, `BU desktop ${theme}: overflowX must be 0`);
    assert.equal(check.hasLegacyBar, false, `BU desktop ${theme}: no double top bar (.canvas-url-bar)`);
    assert.equal(check.hasLegacyHint, false, `BU desktop ${theme}: no .canvas-url-hint`);
    assert.equal(check.hasLegacyText, false, `BU desktop ${theme}: no explanatory copy`);
    assert.equal(check.hasNotesFab, false, `BU desktop ${theme}: #canvas-notes-fab must not leak`);
    assert.ok(check.imgWidth > 0 && check.imgHeight >= 180, `BU desktop ${theme}: stream image not collapsed (${check.imgHeight}px)`);
    assert.ok(check.vpHeight >= 300, `BU desktop ${theme}: viewport height normal (${check.vpHeight}px)`);
    assert.ok(check.leftRight <= check.paneMidX + 1, `BU desktop ${theme}: left capsule in left half`);
    assert.ok(check.rightLeft >= check.paneMidX - 1, `BU desktop ${theme}: right capsule in right half`);
    assert.ok(check.pillsTop >= check.imgBottom - 1, `BU desktop ${theme}: bottom capsules must not occlude stream image`);
    assert.ok(check.reloadHittable && check.openHittable && check.zoomHittable, `BU desktop ${theme}: capsule buttons hittable`);

    if (theme === 'light') {
      await page.click('.canvas-tab-pane[data-type="url"] .canvas-url-nav-btn[data-nav="reload"]');
      await settle(page);
      const afterNav = await page.evaluate(() => ({
        title: document.querySelector('#canvas-title-name')?.textContent || '',
        backDisabled: document.querySelector('.canvas-tab-pane[data-type="url"] .canvas-url-nav-btn[data-nav="back"]')?.disabled,
      }));
      assert.ok(afterNav.title.includes('next-page'), 'nav updates Canvas header title');
      assert.equal(afterNav.backDisabled, false, 'nav updates canGoBack');

      const imgBox = check.imgBox;
      await page.mouse.click(imgBox.left + imgBox.width / 2, imgBox.top + imgBox.height / 2);
      await settle(page);
      assert.ok(
        mockState.wsMessages.some((m) => m.type === 'input' && m.event?.type === 'mousePressed'),
        'mouse click forwarded to /ws/browser-takeover'
      );
    }

    await page.screenshot({ path: `${evidenceDir}/bu-desktop-1280-${theme}.png`, animations: 'disabled' });

    await page.evaluate(async () => {
      const { closeTab } = await import('/js/canvas.js');
      closeTab('url:https://example.com/docs');
    });
    await settle(page);
    assert.ok(
      mockState.closeCalls.some((c) => c.tabId === 'tab-demo-1'),
      `BU desktop ${theme}: closing url tab calls /api/canvas/browser-close`
    );

    await context.close();
  }

  // ── 2. BU Desktop Degradation (Chrome unavailable -> fallback card) ──
  {
    const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const { page, boot } = await createSession(
      { newPage: () => context.newPage() },
      { width: 1280, height: 800, baseURL: 'https://stand.test/' }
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

  // ── 3. BU Mobile (390x844): Light + Dark + <=3 Pills/Side + Zero mf-dots/dock Collision ──
  for (const theme of ['light', 'dark']) {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true });
    const { page, boot } = await createSession(
      { newPage: () => context.newPage() },
      { width: 390, height: 844, baseURL: 'https://stand.test/' }
    );
    const frames = { bu: FALLBACK_JPEG_B64, cu: FALLBACK_JPEG_B64 };
    await installMocks(page, { frames });
    await boot();
    await page.waitForSelector('body.mobile-layer');
    frames.bu = (await makeMockFrameB64(page, 'BU Built-in Browser')) || FALLBACK_JPEG_B64;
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
    await page.waitForSelector('.mf-cv-host > .canvas-tab-pane[data-type="url"].active .takeover-image', { timeout: 10000 });
    await settle(page);

    const mCheck = await page.evaluate(() => {
      const vis = (e) => {
        if (!e) return false;
        const s = getComputedStyle(e);
        return e.getClientRects().length > 0 && s.display !== 'none' && s.visibility === 'visible';
      };
      const pane = document.querySelector('.mf-cv-host > .canvas-tab-pane[data-type="url"].active');
      const vp = pane.querySelector('.takeover-viewport');
      const img = pane.querySelector('img.takeover-image');
      const leftPills = pane.querySelector('.live-viewer-pills-left');
      const rightPills = pane.querySelector('.live-viewer-pills');
      const dots = document.querySelector('.mf-dots');
      const dock = document.querySelector('#mobile-dock');
      const leftRect = leftPills.getBoundingClientRect();
      const rightRect = rightPills.getBoundingClientRect();
      const dotsRect = dots?.getBoundingClientRect();
      const dockRect = dock?.getBoundingClientRect();
      const imgRect = img.getBoundingClientRect();
      return {
        overflowX: document.documentElement.scrollWidth - window.innerWidth,
        hasLegacyBar: !!pane.querySelector('.canvas-url-bar'),
        hasLegacyHint: !!pane.querySelector('.canvas-url-hint'),
        hasLegacyText: pane.textContent.includes('内置浏览器实时流') || pane.textContent.includes('可点击、滚动与输入'),
        hasNotesFab: !!document.querySelector('#canvas-notes-fab'),
        imgWidth: img.naturalWidth,
        imgHeight: imgRect.height,
        vpHeight: vp.getBoundingClientRect().height,
        leftCount: [...leftPills.querySelectorAll('.ui-pill-btn')].filter(vis).length,
        rightCount: [...rightPills.querySelectorAll('.ui-pill-btn')].filter(vis).length,
        leftRight: leftRect.right,
        rightLeft: rightRect.left,
        dotsLeft: dotsRect ? dotsRect.left : 0,
        dotsRight: dotsRect ? dotsRect.right : 0,
        dotsVisible: !!dotsRect && dotsRect.height > 0,
        pillsBottom: Math.max(leftRect.bottom, rightRect.bottom),
        pillsTop: Math.min(leftRect.top, rightRect.top),
        imgBottom: imgRect.bottom,
        dockTop: dockRect && dockRect.height > 0 ? dockRect.top : window.innerHeight,
      };
    });

    assert.equal(mCheck.overflowX, 0, `BU mobile ${theme}: overflowX must be 0`);
    assert.equal(mCheck.hasLegacyBar, false, `BU mobile ${theme}: no double top bar`);
    assert.equal(mCheck.hasLegacyHint, false, `BU mobile ${theme}: no .canvas-url-hint`);
    assert.equal(mCheck.hasLegacyText, false, `BU mobile ${theme}: no explanatory copy`);
    assert.equal(mCheck.hasNotesFab, false, `BU mobile ${theme}: #canvas-notes-fab must not leak`);
    assert.ok(mCheck.imgWidth > 0 && mCheck.imgHeight >= 150, `BU mobile ${theme}: stream image not collapsed (${mCheck.imgHeight}px)`);
    assert.ok(mCheck.vpHeight >= 240, `BU mobile ${theme}: viewport height normal (${mCheck.vpHeight}px)`);
    assert.ok(mCheck.leftCount <= 3 && mCheck.rightCount <= 3, `BU mobile ${theme}: <=3 buttons per side (L=${mCheck.leftCount}, R=${mCheck.rightCount})`);
    if (mCheck.dotsVisible) {
      assert.ok(mCheck.leftRight <= mCheck.dotsLeft + 1 && mCheck.dotsRight <= mCheck.rightLeft + 1, `BU mobile ${theme}: zero .mf-dots collision`);
    }
    assert.ok(mCheck.pillsBottom <= mCheck.dockTop + 1, `BU mobile ${theme}: pills clear #mobile-dock`);
    assert.ok(mCheck.pillsTop >= mCheck.imgBottom - 1, `BU mobile ${theme}: pills must not occlude stream image`);

    await page.screenshot({ path: `${evidenceDir}/bu-mobile-390-${theme}.png`, animations: 'disabled' });
    await context.close();
  }

  // ── 4. CU Desktop (1280x800) & Mobile (390x844): Light + Dark ──
  for (const vp of [
    { tag: 'desktop-1280', width: 1280, height: 800, hasTouch: false },
    { tag: 'mobile-390', width: 390, height: 844, hasTouch: true },
  ]) {
    for (const theme of ['light', 'dark']) {
      const context = await browser.newContext({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.hasTouch });
      const { page, boot } = await createSession(
        { newPage: () => context.newPage() },
        { width: vp.width, height: vp.height, baseURL: 'https://stand.test/' }
      );
      const frames = { bu: FALLBACK_JPEG_B64, cu: FALLBACK_JPEG_B64 };
      await installMocks(page, { frames });
      await boot();
      if (vp.hasTouch) await page.waitForSelector('body.mobile-layer');
      frames.cu = (await makeMockFrameB64(page, 'CU Window Live Stream')) || FALLBACK_JPEG_B64;
      await setTheme(page, theme);

      if (vp.hasTouch) {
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
          (await import('/js/mobile/navController.js')).dockTo('canvas');
        });
        await settle(page);
      }
      await openCuTab(page);

      const cuCheck = await page.evaluate(() => {
        const vis = (e) => {
          if (!e) return false;
          const s = getComputedStyle(e);
          return e.getClientRects().length > 0 && s.display !== 'none' && s.visibility === 'visible';
        };
        const pane = document.querySelector('.canvas-tab-pane[data-type="cu-watch"]');
        const vpEl = pane.querySelector('.takeover-viewport');
        const img = pane.querySelector('img.takeover-image');
        const leftPills = pane.querySelector('.live-viewer-pills-left');
        const rightPills = pane.querySelector('.live-viewer-pills');
        const paneRect = pane.getBoundingClientRect();
        const leftRect = leftPills.getBoundingClientRect();
        const rightRect = rightPills.getBoundingClientRect();
        const imgRect = img.getBoundingClientRect();
        const dots = document.querySelector('.mf-dots');
        const dock = document.querySelector('#mobile-dock');
        const dotsRect = dots?.getBoundingClientRect();
        const dockRect = dock?.getBoundingClientRect();
        return {
          overflowX: document.documentElement.scrollWidth - window.innerWidth,
          hasNotesFab: !!document.querySelector('#canvas-notes-fab'),
          hasInputControls: pane.querySelectorAll('input, textarea, .takeover-finish, .takeover-keyboard, .takeover-pan, .takeover-select').length > 0,
          imgWidth: img.naturalWidth,
          imgHeight: imgRect.height,
          vpHeight: vpEl.getBoundingClientRect().height,
          paneMidX: paneRect.left + paneRect.width / 2,
          leftCount: [...leftPills.querySelectorAll('.ui-pill-btn')].filter(vis).length,
          rightCount: [...rightPills.querySelectorAll('.ui-pill-btn')].filter(vis).length,
          leftRight: leftRect.right,
          rightLeft: rightRect.left,
          dotsLeft: dotsRect ? dotsRect.left : 0,
          dotsRight: dotsRect ? dotsRect.right : 0,
          dotsVisible: !!dotsRect && dotsRect.height > 0,
          pillsBottom: Math.max(leftRect.bottom, rightRect.bottom),
          pillsTop: Math.min(leftRect.top, rightRect.top),
          imgBottom: imgRect.bottom,
          dockTop: dockRect && dockRect.height > 0 ? dockRect.top : window.innerHeight,
        };
      });

      assert.equal(cuCheck.overflowX, 0, `CU ${vp.tag} ${theme}: overflowX must be 0`);
      assert.equal(cuCheck.hasNotesFab, false, `CU ${vp.tag} ${theme}: #canvas-notes-fab must not leak`);
      assert.equal(cuCheck.hasInputControls, false, `CU ${vp.tag} ${theme}: strictly readonly`);
      assert.ok(cuCheck.imgWidth > 0 && cuCheck.imgHeight >= 150, `CU ${vp.tag} ${theme}: stream image not collapsed (${cuCheck.imgHeight}px)`);
      assert.ok(cuCheck.vpHeight >= 240, `CU ${vp.tag} ${theme}: viewport height normal (${cuCheck.vpHeight}px)`);
      assert.ok(cuCheck.leftRight <= cuCheck.paneMidX + 1, `CU ${vp.tag} ${theme}: left capsule in left half`);
      assert.ok(cuCheck.rightLeft >= cuCheck.paneMidX - 1, `CU ${vp.tag} ${theme}: right capsule in right half`);
      assert.ok(cuCheck.pillsTop >= cuCheck.imgBottom - 1, `CU ${vp.tag} ${theme}: bottom capsules must not occlude stream image`);
      if (vp.hasTouch) {
        assert.ok(cuCheck.leftCount <= 3 && cuCheck.rightCount <= 3, `CU mobile ${theme}: <=3 buttons per side`);
        if (cuCheck.dotsVisible) {
          assert.ok(cuCheck.leftRight <= cuCheck.dotsLeft + 1 && cuCheck.dotsRight <= cuCheck.rightLeft + 1, `CU mobile ${theme}: zero .mf-dots collision`);
        }
        assert.ok(cuCheck.pillsBottom <= cuCheck.dockTop + 1, `CU mobile ${theme}: pills clear #mobile-dock`);
      }

      await page.screenshot({ path: `${evidenceDir}/cu-${vp.tag}-${theme}.png`, animations: 'disabled' });
      await context.close();
    }
  }

  console.log('ALL BU + CU PLAYWRIGHT CHECKS PASSED. Screenshots saved to:', evidenceDir);
} finally {
  await browser.close();
}
