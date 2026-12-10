// project-panel-dark-and-no-refresh.spec.mjs — 项目面板暗色主题适配 & 全局去刷新按钮 E2E 回归
import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { openHubPage } from './_mobile-dock-nav.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.STAND_SHOTS_DIR || '';

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'proj-dark-no-refresh';

function makeProjectsPayload() {
  return [
    {
      name: 'stand',
      description: 'Stand core agent & console workspace',
      workspace: 'D:/stand/stand',
      status: 'active',
      agents: ['Nebula', 'Builder'],
      activeNodes: 2,
    },
    {
      name: 'visual-report',
      description: 'Automated visual regression and wiki-docs toolkit',
      workspace: 'D:/stand/visual-report',
      status: 'idle',
      agents: ['Reviewer'],
      activeNodes: 0,
    },
  ];
}

function makePluginsPayload() {
  return {
    plugins: [
      {
        name: 'stand-dev',
        version: '1.4.0',
        author: 'Stand Team',
        description: 'Engineering workflow, verification gates and plugin development skills.',
        trusted: true,
        blocked: false,
        contentChanged: false,
        dispatchEnabled: true,
        skills: [{ name: 'stand-dev', description: 'Development workflow' }],
        mcpServers: [],
      },
    ],
    rejected: [],
  };
}

function parseRgbLuminance(rgbStr) {
  const m = rgbStr.match(/rgba?\((\d+),\s*(\d+),\s*(\d+)/i);
  if (!m) return -1;
  const [r, g, b] = [Number(m[1]), Number(m[2]), Number(m[3])].map((v) => {
    const c = v / 255;
    return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

async function bootApp(page, { theme = 'dark', colorScheme = 'dark', mobile = false } = {}) {
  await page.emulateMedia({ colorScheme });
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    if (th) localStorage.setItem('nebflow_theme', th);
    else localStorage.removeItem('nebflow_theme');
  }, theme);

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname === '/' ? '/index.html' : url.pathname);
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
        });
      }
      if (p === '/api/projects') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ projects: makeProjectsPayload() }) });
      }
      if (p === '/api/plugins') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(makePluginsPayload()) });
      }
      if (p === '/api/plugins/updates') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ updates: [] }) });
      }
      if (p === '/api/delivery/state' || p.startsWith('/api/change-queue')) {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            projectName: 'stand',
            projectNames: ['stand', 'visual-report'],
            baselineRef: 'feat/base',
            counts: { blocked: 0, pending: 1, landed: 3 },
            items: [
              { id: 'c1', title: 'feat: dark project panel', status: 'pending', branch: 'feat/project-panel-dark-and-remove-refresh-20261211', updatedAt: Date.now() },
            ],
            candidates: [],
          }),
        });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    try {
      const file = normalize(join(WEB, p));
      if (!file.startsWith(WEB)) return route.abort();
      const body = readFileSync(file);
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404, body: '' });
    }
  });

  await page.goto('http://127.0.0.1:1/', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector(mobile ? 'body.mobile-layer #mobile-dock' : '#projects-btn', { timeout: 10000 });
  if (theme) {
    await page.evaluate((th) => document.documentElement.setAttribute('data-theme', th), theme);
  }
}

async function shot(page, name) {
  if (!EVIDENCE_DIR) return;
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE_DIR, name) });
}

test('Desktop dark mode (explicit & system): project panel uses dark tokens and has no refresh buttons', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await bootApp(page, { theme: 'dark', colorScheme: 'dark' });

  await page.click('#projects-btn');
  await page.waitForSelector('.canvas-tab-pane[data-type="projects"] .team-card.project-card', { timeout: 8000 });
  await page.waitForTimeout(200);

  const colors = await page.evaluate(() => {
    const card = document.querySelector('.canvas-tab-pane[data-type="projects"] .team-card.project-card');
    const cq = document.querySelector('.canvas-tab-pane[data-type="projects"] .cq-view');
    const cardStyle = card ? getComputedStyle(card) : null;
    const cqStyle = cq ? getComputedStyle(cq) : null;
    return {
      cardBg: cardStyle?.backgroundColor || '',
      cardFg: cardStyle?.color || '',
      cqBg: cqStyle?.backgroundColor || '',
      cqFg: cqStyle?.color || '',
      refreshCount: document.querySelectorAll('[data-cq-refresh], .cq-icon-btn').length,
    };
  });

  expect(parseRgbLuminance(colors.cardBg)).toBeLessThan(0.15);
  expect(parseRgbLuminance(colors.cardFg)).toBeGreaterThan(0.5);
  if (colors.cqBg) {
    expect(parseRgbLuminance(colors.cqBg)).toBeLessThan(0.15);
  }
  expect(colors.refreshCount).toBe(0);

  await shot(page, 'desktop-dark-projects.png');

  // Also check system dark mode without explicit data-theme
  await page.evaluate(() => {
    document.documentElement.removeAttribute('data-theme');
  });
  await page.waitForTimeout(100);
  const sysCardBg = await page.evaluate(() => {
    const card = document.querySelector('.canvas-tab-pane[data-type="projects"] .team-card.project-card');
    return card ? getComputedStyle(card).backgroundColor : '';
  });
  expect(parseRgbLuminance(sysCardBg)).toBeLessThan(0.15);

  // Open Plugins panel and verify no refresh button
  await page.click('#agents-btn');
  await page.waitForSelector('#plugins-content .plugins-card', { timeout: 8000 });
  await page.waitForTimeout(200);
  const plugRefresh = await page.locator('#plugins-content [title*="刷新"], #plugins-content [aria-label*="刷新"]').count();
  expect(plugRefresh).toBe(0);
  await shot(page, 'desktop-dark-plugins.png');
});

test('Desktop light mode: project panel retains light theme with zero regression', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await bootApp(page, { theme: 'light', colorScheme: 'light' });

  await page.click('#projects-btn');
  await page.waitForSelector('.canvas-tab-pane[data-type="projects"] .team-card.project-card', { timeout: 8000 });
  await page.waitForTimeout(200);

  const colors = await page.evaluate(() => {
    const card = document.querySelector('.canvas-tab-pane[data-type="projects"] .team-card.project-card');
    return {
      cardBg: card ? getComputedStyle(card).backgroundColor : '',
      refreshCount: document.querySelectorAll('[data-cq-refresh], .cq-icon-btn').length,
    };
  });
  expect(parseRgbLuminance(colors.cardBg)).toBeGreaterThan(0.8);
  expect(colors.refreshCount).toBe(0);

  await shot(page, 'desktop-light-projects.png');
});

test('Mobile dark mode: projects and plugins pages have dark surfaces and zero refresh FABs', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await bootApp(page, { theme: 'dark', colorScheme: 'dark', mobile: true });

  await openHubPage(page, 'projects');
  await page.waitForSelector('.mobile-page[data-page="projects"] .team-card.project-card', { timeout: 8000 });
  await page.waitForTimeout(200);

  const projCheck = await page.evaluate(() => {
    const card = document.querySelector('.mobile-page[data-page="projects"] .team-card.project-card');
    return {
      cardBg: card ? getComputedStyle(card).backgroundColor : '',
      refreshFabCount: document.querySelectorAll('#mobile-projects-refresh-fab, [data-cq-refresh]').length,
    };
  });
  expect(parseRgbLuminance(projCheck.cardBg)).toBeLessThan(0.15);
  expect(projCheck.refreshFabCount).toBe(0);
  await shot(page, 'mobile-dark-projects.png');

  await page.click('.mobile-page[data-page="projects"] .mobile-back-btn');
  await page.waitForTimeout(150);

  await openHubPage(page, 'plugins');
  await page.waitForSelector('#plugins-content .plugins-card', { timeout: 8000 });
  await page.waitForTimeout(200);

  const plugCheck = await page.evaluate(() => ({
    refreshFabCount: document.querySelectorAll('#mobile-plugins-refresh-fab').length,
  }));
  expect(plugCheck.refreshFabCount).toBe(0);
  await shot(page, 'mobile-dark-plugins.png');
});
