import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const web = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json' };

async function boot(page, mobile, theme, status) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 1000 });
  await page.addInitScript((t) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    document.documentElement.dataset.theme = t;
  }, theme);
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/config/keep-warm/status') return route.fulfill({ json: status });
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const file = normalize(join(web, p));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try { return route.fulfill({ status: 200, contentType: mime[extname(file)] || 'application/octet-stream', body: readFileSync(file) }); }
    catch { return route.fulfill({ status: 404 }); }
  });
  await page.routeWebSocket(/\/ws/, ws => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: JSON.stringify({ cacheGovernance: { pricingByModel: [], keepWarm: { mode: status.enabled ? 'active' : 'shadow' }, coldPreCompact: { enabled: false } } }), configured: true, onboarding: 'done' }));
    config();
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'root', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 'root' }));
    ws.onMessage(raw => { try { if (JSON.parse(raw).type === 'getConfig') config(); } catch {} });
  });
  await page.goto('http://localhost:1/');
  await page.evaluate((t) => { document.documentElement.dataset.theme = t; }, theme);
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
    await page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="settings"]').click();
  } else await page.locator('#settings-btn').click();
  await expect(page.locator('#settings-content')).toBeVisible();
}

for (const theme of ['light', 'dark']) for (const mobile of [false, true]) for (const kind of ['default-off', 'enabled', 'lockout']) {
  test(`${theme} ${mobile ? 'mobile' : 'desktop'} ${kind} real settings page`, async ({ page }) => {
    const locked = kind === 'lockout';
    await boot(page, mobile, theme, {
      enabled: kind === 'enabled', sessionLockouts: locked ? 1 : 0,
      sessionReason: locked ? 'provider-timeout' : null, globalReason: locked ? 'provider-timeout' : null,
      retryAtMs: locked ? Date.now() + 600000 : null, pricingCalibrated: false,
    });
    const toggle = page.locator('#toggle-keep-warm');
    await expect(toggle).toHaveAttribute('aria-checked', kind === 'enabled' ? 'true' : 'false');
    await expect(page.locator('#keep-warm-status')).toContainText(locked ? '全局闭锁' : kind === 'enabled' ? '运行中' : '关闭');
    await expect(page.locator('#keep-warm-status')).toContainText('未校准，收益无法估算');
    if (locked) await expect(page.locator('#keep-warm-status')).toContainText('provider-timeout');
    await page.screenshot({ path: `D:/stand-tmp/stand-keepwarm-switch/evidence/ui-${theme}-${mobile ? 'mobile' : 'desktop'}-${kind}.png`, fullPage: true });
  });
}
