// desktop-write-bar-shots.spec.mjs — 真实页面 Playwright E2E + 390/1280 深浅色开关两态截图。
// 直跑：node tests/desktop-write-bar-shots.spec.mjs
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const OUT_DIR = 'D:/stand-tmp/stand-cu-stage2/captures';
mkdirSync(OUT_DIR, { recursive: true });

const { mod } = loadPlaywright();
const { browser } = await launchBrowser(mod);
let failures = 0;

async function runCase({ name, width, height, colorScheme, targetState }) {
  let serverAllowAll = false;
  let postSeen = null;
  const session = await createSession(browser, {
    width,
    height,
    colorScheme,
    clock: 1793940000000,
    apiStubs: {
      '/api/nf-authcheck': { status: 204 },
      '/api/plugins': { body: { plugins: [], rejected: [] } },
      '/api/neblink/status': { body: { loggedIn: true, device: { name: 'fixture' }, peers: [] } },
    },
  });
  try {
    await session.page.route('**/api/desktop-write/**', async (route) => {
      const req = route.request();
      const pathname = new URL(req.url()).pathname;
      if (pathname === '/api/desktop-write/allow-all' && req.method() === 'POST') {
        const body = req.postDataJSON() || {};
        postSeen = body;
        if (body.scope === 'all') serverAllowAll = !!body.enabled;
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ ok: true, action: serverAllowAll ? 'allow-all' : 'disallow-all', scope: body.scope || 'all' }),
        });
      }
      if (pathname === '/api/desktop-write/status') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            enabled: true,
            killAll: false,
            allowAll: serverAllowAll,
            stoppedSessions: [],
            allowedSessions: ['sess-probe-01'],
            sessions: [],
          }),
        });
      }
      return route.fulfill({ status: 404, contentType: 'application/json', body: '{}' });
    });
    await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
    if (width <= 480) {
      await session.page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
        nav.pushPage('background');
      });
      await session.page.locator('.mobile-page[data-page="background"].live').waitFor({ state: 'visible', timeout: 10000 });
    } else {
      await session.page.locator('#bg-indicator').waitFor({ state: 'visible', timeout: 10000 });
      await session.page.locator('#bg-indicator').click();
      await session.page.locator('#bg-dropdown').waitFor({ state: 'visible', timeout: 10000 });
    }
    await session.page.locator('.bg-section-desktop-write .dw-allow-btn').waitFor({ state: 'visible', timeout: 10000 });
    await settle(session.page, 300);

    const offText = await session.page.locator('.bg-section-desktop-write .dw-allow-state').textContent();
    assert.match(offText || '', /逐条确认/, `${name}: initial state must be off`);

    if (targetState === 'on') {
      await session.page.locator('.bg-section-desktop-write .dw-allow-btn').click();
      await session.page.waitForFunction(
        () => /全部放行已打开/.test(document.querySelector('.bg-section-desktop-write .dw-allow-state')?.textContent || ''),
        { timeout: 5000 }
      );
      await settle(session.page, 250);
      assert.equal(postSeen?.scope, 'all', `${name}: POST scope must be all`);
      assert.equal(postSeen?.enabled, true, `${name}: POST enabled must be true`);
      const noteText = await session.page.locator('.bg-section-desktop-write .dw-note').textContent();
      assert.match(noteText || '', /全部放行已打开：免确认卡直行，急停／宿主／审计照常生效/);
    }

    // 390/1280 无横向溢出检查
    const overflow = await session.page.evaluate(() => {
      const dd = document.querySelector('#bg-dropdown');
      const bar = document.querySelector('.bg-section-desktop-write');
      return {
        ddOverflow: dd ? dd.scrollWidth > dd.clientWidth + 2 : false,
        barOverflow: bar ? bar.scrollWidth > bar.clientWidth + 2 : false,
      };
    });
    assert.equal(overflow.ddOverflow, false, `${name}: #bg-dropdown horizontal overflow`);
    assert.equal(overflow.barOverflow, false, `${name}: .bg-section-desktop-write horizontal overflow`);

    const out = join(OUT_DIR, `${name}.png`);
    await session.page.screenshot({ path: out, animations: 'disabled' });
    console.log(`PASS ${name} -> ${out}`);
  } catch (err) {
    failures++;
    console.error(`FAIL ${name}:`, err);
  } finally {
    await session.close();
  }
}

try {
  await runCase({ name: 'cu-allowall-desktop-light-off', width: 1280, height: 800, colorScheme: 'light', targetState: 'off' });
  await runCase({ name: 'cu-allowall-desktop-light-on', width: 1280, height: 800, colorScheme: 'light', targetState: 'on' });
  await runCase({ name: 'cu-allowall-desktop-dark-on', width: 1280, height: 800, colorScheme: 'dark', targetState: 'on' });
  await runCase({ name: 'cu-allowall-mobile-light-off', width: 390, height: 844, colorScheme: 'light', targetState: 'off' });
  await runCase({ name: 'cu-allowall-mobile-light-on', width: 390, height: 844, colorScheme: 'light', targetState: 'on' });
  await runCase({ name: 'cu-allowall-mobile-dark-on', width: 390, height: 844, colorScheme: 'dark', targetState: 'on' });
} finally {
  await browser.close();
}

if (failures > 0) process.exit(1);
