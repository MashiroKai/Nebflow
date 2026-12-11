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
const evidenceDir = process.env.EVIDENCE_DIR
  || (process.env.CAPTURE_EVIDENCE === '1'
    ? 'D:/stand/stand/.stand/tmp/task-4502-bc32d19f/evidence'
    : null);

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
  test(`desktop settings footer shows Stand Logo next to version info linking to HOME_URL and removes header button (${dark ? 'dark' : 'light'})`, async ({ page }) => {
    await boot(page, { mobile: false, dark, locale: 'zh-CN', enrollIsolated: false });
    await page.locator('#settings-btn').click();
    await expect(page.locator('#settings-overlay')).toHaveClass(/on/);

    // Top-right header button must be removed
    await expect(page.locator('#settings-brand-home')).toHaveCount(0);

    // Bottom version info area must show clickable Stand Logo linking to HOME_URL
    const aboutLogo = page.locator('#settings-about-brand-home');
    await aboutLogo.scrollIntoViewIfNeeded();
    await expect(aboutLogo).toBeVisible();
    await expect(aboutLogo).toHaveAttribute('href', 'https://mystand.space');
    await expect(aboutLogo).toHaveAttribute('target', '_blank');
    await expect(aboutLogo).toHaveAttribute('rel', /noopener/);
    await expect(aboutLogo).toHaveAttribute('rel', /noreferrer/);

    const boxes = await page.evaluate(() => {
      const link = document.getElementById('settings-about-brand-home');
      const r = link?.getBoundingClientRect();
      const svg = link?.querySelector('svg.about-brand-logo-svg');
      const sr = svg?.getBoundingClientRect();
      const path = svg?.querySelector('path');
      return {
        link: r ? { width: r.width, height: r.height } : null,
        svg: sr ? { width: sr.width, height: sr.height } : null,
        hasPath: Boolean(path && path.getAttribute('d')),
      };
    });
    expect(boxes.link).toBeTruthy();
    expect(boxes.link.width).toBeGreaterThanOrEqual(20);
    expect(boxes.link.height).toBeGreaterThanOrEqual(20);
    expect(boxes.svg).toBeTruthy();
    expect(boxes.svg.width).toBeGreaterThanOrEqual(14);
    expect(boxes.svg.height).toBeGreaterThanOrEqual(14);
    expect(boxes.hasPath).toBe(true);

    await shot(page, `desktop-settings-brand-${dark ? 'dark' : 'light'}.png`);
  });

  test(`mobile 390x844 settings page has zero overflow and shows footer Stand Logo (${dark ? 'dark' : 'light'})`, async ({ page }) => {
    await boot(page, { mobile: true, dark, locale: 'zh-CN', enrollIsolated: false });
    await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
    await page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="settings"]').click();
    await expect(page.locator('#settings-content')).toBeVisible();
    await expect(page.locator('#settings-brand-home')).toHaveCount(0);
    await expect(page.locator('#settings-about-brand-home')).toBeVisible();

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
