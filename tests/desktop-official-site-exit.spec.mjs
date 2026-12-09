// Desktop official-site exit regression (Package A · A-P0):
//   1. Desktop logged-in #activity-avatar opens popup menu with Profile + Open website
//      (reusing officialSite.js single-source jumpOfficialProfile).
//   2. Desktop settings modal header displays Brand Logo (#settings-brand-home)
//      linking to brand.js HOME_URL / getHomeUrl(), adapting to light/dark themes.
//   3. Mobile 390x844 settings page stays intact with zero horizontal overflow
//      and meFace.js official-site entry untouched.
import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const web = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json' };
const evidenceDir = process.env.CAPTURE_EVIDENCE === '1'
  ? 'D:/stand/stand/.stand/tmp/desktop-official-site-exit-20261209/evidence'
  : null;

async function boot(page, { mobile = false, dark = false, locale = 'zh-CN', enrollIsolated = false } = {}) {
  await page.emulateMedia({ colorScheme: dark ? 'dark' : 'light' });
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.addInitScript(({ loc }) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', loc);
    localStorage.setItem('stand_sw', '0');
  }, { loc: locale });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          enrollIsolated,
          device: { id: 'fixture', displayName: 'Fixture User', email: 'fixture@example.test' },
          peers: [],
        },
      });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const file = normalize(join(web, p));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({ status: 200, contentType: mime[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'root', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 'root' }));
    ws.onMessage((raw) => {
      try { if (JSON.parse(raw).type === 'getConfig') config(); } catch {}
    });
  });
  await page.goto('http://localhost:1/');
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  } else {
    await expect(page.locator('#activity-avatar')).toBeVisible();
  }
}

async function shot(page, name) {
  if (!evidenceDir) return;
  mkdirSync(evidenceDir, { recursive: true });
  await page.screenshot({ path: join(evidenceDir, name) });
}

test('desktop logged-in avatar menu offers Open website via officialSite single source', async ({ page }) => {
  await boot(page, { mobile: false, dark: false, locale: 'zh-CN', enrollIsolated: false });
  await page.evaluate(async () => {
    const os = await import('/js/officialSite.js');
    window.__officialJumps = [];
    os._officialSiteTestHooks.assign = (url) => window.__officialJumps.push(url);
  });

  const avatar = page.locator('#activity-avatar');
  await avatar.click();

  const menu = page.locator('.fm-context-menu[role="menu"]');
  await expect(menu).toBeVisible();
  const profileItem = menu.getByRole('menuitem', { name: '个人主页' });
  const siteItem = menu.getByRole('menuitem', { name: '打开官网' });
  await expect(profileItem).toBeVisible();
  await expect(siteItem).toBeVisible();

  await shot(page, 'desktop-avatar-menu-light.png');

  await siteItem.click();
  await expect(menu).toHaveCount(0);
  const jumps = await page.evaluate(() => window.__officialJumps);
  expect(jumps).toEqual(['https://mystand.space/profile?from=client']);
});

for (const dark of [false, true]) {
  test(`desktop settings header shows Brand Logo linking to HOME_URL (${dark ? 'dark' : 'light'})`, async ({ page }) => {
    await boot(page, { mobile: false, dark, locale: 'zh-CN', enrollIsolated: false });
    await page.locator('#settings-btn').click();
    await expect(page.locator('#settings-overlay')).toHaveClass(/on/);

    const brandHome = page.locator('#settings-brand-home');
    await expect(brandHome).toBeVisible();
    await expect(brandHome).toHaveAttribute('href', 'https://mystand.space');
    await expect(brandHome).toHaveAttribute('target', '_blank');

    // Verify no overlap between close button, centered title pill, and right brand logo
    const boxes = await page.evaluate(() => {
      const close = document.getElementById('settings-modal-close')?.getBoundingClientRect();
      const title = document.getElementById('settings-modal-title')?.getBoundingClientRect();
      const brand = document.getElementById('settings-brand-home')?.getBoundingClientRect();
      const light = document.querySelector('#settings-brand-home .settings-brand-logo-light');
      const darkImg = document.querySelector('#settings-brand-home .settings-brand-logo-dark');
      return {
        close: close ? { left: close.left, right: close.right } : null,
        title: title ? { left: title.left, right: title.right } : null,
        brand: brand ? { left: brand.left, right: brand.right, width: brand.width, height: brand.height } : null,
        lightVisible: light ? getComputedStyle(light).display !== 'none' : false,
        darkVisible: darkImg ? getComputedStyle(darkImg).display !== 'none' : false,
      };
    });
    expect(boxes.close && boxes.title && boxes.brand).toBeTruthy();
    expect(boxes.close.right).toBeLessThanOrEqual(boxes.title.left);
    expect(boxes.title.right).toBeLessThanOrEqual(boxes.brand.left);
    expect(boxes.brand.width).toBeGreaterThanOrEqual(36);
    expect(boxes.brand.height).toBeGreaterThanOrEqual(36);
    expect(boxes.lightVisible).toBe(!dark);
    expect(boxes.darkVisible).toBe(dark);

    await shot(page, `desktop-settings-brand-${dark ? 'dark' : 'light'}.png`);
  });

  test(`mobile 390x844 settings page has zero overflow and preserves meFace website exit (${dark ? 'dark' : 'light'})`, async ({ page }) => {
    await boot(page, { mobile: true, dark, locale: 'zh-CN', enrollIsolated: false });
    await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
    await page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="settings"]').click();
    await expect(page.locator('#settings-content')).toBeVisible();
    await expect(page.locator('#settings-brand-home')).toBeHidden();

    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
    expect(overflow).toBeLessThanOrEqual(0);
    await shot(page, `mobile-settings-${dark ? 'dark' : 'light'}.png`);

    await page.locator('.mobile-page[data-page="settings"] .mobile-back-btn').click();
    await page.locator('.mobile-page[data-page="workbench"] .mf-me-entry').click();
    const meFrame = page.locator('.mobile-page[data-page="me"] a.mf-me-avatar-frame');
    await expect(meFrame).toBeVisible();
    await expect(meFrame).toHaveAttribute('href', 'https://mystand.space');
  });
}
