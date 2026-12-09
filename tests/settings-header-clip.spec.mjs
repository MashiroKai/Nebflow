import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'settings-header-clip-fix-20261209', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

async function bootApp(page, { mobile, theme }) {
  await page.emulateMedia({ colorScheme: theme });
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1280, height: 800 });
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
    localStorage.setItem('stand_theme', th);
  }, theme);

  const bot = {
    id: 'bot-default',
    name: 'Stand',
    intro: '默认智能体助手',
    sessionId: 'bot-sess-bot-default',
    avatar: { color: '#10b981', pattern: [] },
    avatarUrl: null,
    isDefault: true,
    projectIds: ['stand'],
    plugins: [],
    updatedAt: 1700000000000,
  };
  const onboarding = {
    state: 'pending',
    profileSaved: false,
    injectedSessionId: 'bot-sess-bot-default',
    botId: 'bot-default',
    botName: 'Stand',
    userName: '',
    configured: false,
  };

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    const method = route.request().method();

    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/projects') {
      return route.fulfill({ json: { projects: [{ name: 'stand', workspace: 'D:/stand/stand', botNames: ['Stand'] }] } });
    }
    if (p === '/api/plugins') {
      return route.fulfill({ json: { plugins: [], rejected: [] } });
    }
    if (p === '/api/models') {
      return route.fulfill({ json: { models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] } });
    }
    if (p === '/api/bots' && method === 'GET') {
      return route.fulfill({ json: { bots: [bot] } });
    }
    if (p === '/api/bots/bot-default' && method === 'GET') {
      return route.fulfill({ json: { bot } });
    }
    if (p === '/api/onboarding/v2' && method === 'GET') {
      return route.fulfill({ json: onboarding });
    }
    if (p === '/api/secrets' && method === 'GET') {
      return route.fulfill({ json: { secrets: [] } });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });

    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => {
      ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: false }));
    };
    ws.onMessage((raw) => {
      let msg;
      try {
        msg = JSON.parse(String(raw));
      } catch {
        return;
      }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getToolResultTtl') ws.send(JSON.stringify({ type: 'toolResultTtl', ttlDays: 7 }));
      else if (msg.type === 'getHistory') {
        const messages = [
          { type: 'ai', text: '你好！我是你的默认智能体助手。', timestamp: 1700000000001, isRoot: true },
          {
            type: 'ai',
            text: `___BOT_ONBOARDING_MODEL___${JSON.stringify({ botId: 'bot-default' })}`,
            timestamp: 1700000000003,
          },
        ];
        ws.send(
          JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId,
            messages,
            total: messages.length,
            offset: 0,
            hasMore: false,
          })
        );
      }
    });
    ws.send(JSON.stringify({ type: 'serverConfig', version: 'test', thinkMode: 'medium', thinking: 'medium' }));
    sendConfig();
    ws.send(
      JSON.stringify({
        type: 'sessionList',
        activeId: 'bot-sess-bot-default',
        sessions: [
          {
            id: 'bot-sess-bot-default',
            title: bot.name,
            sessionKind: 'bot',
            botId: 'bot-default',
            updatedAt: Date.now(),
          },
        ],
      })
    );
  });

  await page.goto('https://stand.test/');
  await page.evaluate((th) => {
    document.documentElement.setAttribute('data-theme', th);
  }, theme);
  if (mobile) {
    await page.waitForSelector('body.mobile-layer');
    await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      nav.pushPage('chat');
    });
  } else {
    await page.waitForFunction(() => !document.body.classList.contains('mobile-layer'));
  }
}

function assertInsideContainer(rect, containerRect, label) {
  expect(rect.width, `${label} width`).toBeGreaterThan(0);
  expect(rect.height, `${label} height`).toBeGreaterThan(0);
  expect(rect.top, `${label} top >= container.top + 8`).toBeGreaterThanOrEqual(containerRect.top + 8);
  expect(rect.bottom, `${label} bottom <= container.bottom`).toBeLessThanOrEqual(containerRect.bottom);
  expect(rect.left, `${label} left >= container.left`).toBeGreaterThanOrEqual(containerRect.left);
  expect(rect.right, `${label} right <= container.right`).toBeLessThanOrEqual(containerRect.right);
}

async function readDesktopHeaderGeometry(page) {
  return page.evaluate(() => {
    const modal = document.getElementById('settings-modal');
    const closeBtn = document.getElementById('settings-modal-close');
    const titlePill = document.getElementById('settings-modal-title');
    const content = document.getElementById('settings-content');
    const r = (el) => {
      const b = el.getBoundingClientRect();
      return { top: b.top, bottom: b.bottom, left: b.left, right: b.right, width: b.width, height: b.height };
    };
    return {
      container: r(modal),
      close: r(closeBtn),
      title: r(titlePill),
      modalScrollTop: modal.scrollTop,
      modalScrollHeight: modal.scrollHeight,
      modalClientHeight: modal.clientHeight,
      contentScrollTop: content.scrollTop,
      contentScrollHeight: content.scrollHeight,
      contentClientHeight: content.clientHeight,
      modalOverflow: getComputedStyle(modal).overflow,
    };
  });
}

async function readMobileHeaderGeometry(page) {
  return page.evaluate(() => {
    const pg = document.querySelector('.mobile-page[data-page="settings"].live');
    const modal = document.getElementById('settings-modal');
    const backBtn = pg.querySelector('.mobile-back-btn');
    const capsule = pg.querySelector('.mobile-panel-capsule');
    const content = document.getElementById('settings-content');
    const r = (el) => {
      const b = el.getBoundingClientRect();
      return { top: b.top, bottom: b.bottom, left: b.left, right: b.right, width: b.width, height: b.height };
    };
    return {
      container: r(pg),
      close: r(backBtn),
      title: r(capsule),
      modalScrollTop: modal.scrollTop,
      contentScrollTop: content.scrollTop,
      contentScrollHeight: content.scrollHeight,
      contentClientHeight: content.clientHeight,
    };
  });
}

for (const theme of ['light', 'dark']) {
  test(`desktop 1280x800 settings floating header never clips (${theme})`, async ({ page }) => {
    await bootApp(page, { mobile: false, theme });

    // ① 正常打开设置
    await page.locator('#settings-btn').click();
    await expect(page.locator('#settings-overlay.on')).toBeVisible({ timeout: 5000 });
    await page.waitForTimeout(250);

    const g1 = await readDesktopHeaderGeometry(page);
    expect(g1.modalOverflow).toBe('clip');
    expect(g1.modalScrollTop).toBe(0);
    expect(g1.modalScrollHeight).toBeLessThanOrEqual(g1.modalClientHeight);
    assertInsideContainer(g1.close, g1.container, `desktop-normal-${theme}-close`);
    assertInsideContainer(g1.title, g1.container, `desktop-normal-${theme}-title`);
    if (theme === 'light') {
      await page.screenshot({ path: join(evidenceDir, 'desktop-settings-normal-light.png'), animations: 'disabled' });
    }

    // ② 内容区大幅向下滚动
    await page.evaluate(() => {
      const content = document.getElementById('settings-content');
      content.scrollTop = content.scrollHeight;
    });
    await page.waitForTimeout(150);

    const g2 = await readDesktopHeaderGeometry(page);
    expect(g2.contentScrollTop).toBeGreaterThan(100);
    expect(g2.modalScrollTop).toBe(0);
    assertInsideContainer(g2.close, g2.container, `desktop-scrolled-${theme}-close`);
    assertInsideContainer(g2.title, g2.container, `desktop-scrolled-${theme}-title`);
    expect(Math.abs(g2.close.top - g1.close.top)).toBeLessThanOrEqual(0.5);
    expect(Math.abs(g2.title.top - g1.title.top)).toBeLessThanOrEqual(0.5);
    if (theme === 'light') {
      await page.screenshot({ path: join(evidenceDir, 'desktop-settings-scrolled-light.png'), animations: 'disabled' });
    }

    // 关闭后走 ③ onboarding「去配置模型」跳转
    await page.locator('#settings-modal-close').click();
    await expect(page.locator('#settings-overlay')).not.toHaveClass(/\bon\b/);

    const jumpBtn = page.locator('.nf-bot-ob-model-card .nf-bot-ob-primary-btn');
    await expect(jumpBtn).toBeVisible({ timeout: 5000 });
    await jumpBtn.click();
    await expect(page.locator('#settings-overlay.on')).toBeVisible({ timeout: 5000 });
    await page.waitForTimeout(500);

    const g3 = await readDesktopHeaderGeometry(page);
    expect(g3.contentScrollTop).toBeGreaterThan(100);
    expect(g3.modalScrollTop).toBe(0);
    expect(g3.modalScrollHeight).toBeLessThanOrEqual(g3.modalClientHeight);
    assertInsideContainer(g3.close, g3.container, `desktop-onboarding-${theme}-close`);
    assertInsideContainer(g3.title, g3.container, `desktop-onboarding-${theme}-title`);
    expect(Math.abs(g3.close.top - g1.close.top)).toBeLessThanOrEqual(0.5);
    expect(Math.abs(g3.title.top - g1.title.top)).toBeLessThanOrEqual(0.5);

    await page.screenshot({ path: join(evidenceDir, `desktop-onboarding-settings-${theme}.png`), animations: 'disabled' });
  });
}

test('mobile 390x844 settings floating header never clips (normal, scrolled, onboarding)', async ({ page }) => {
  await bootApp(page, { mobile: true, theme: 'light' });

  // ① 正常打开设置（通过 openSettingsPanel 触发 mobile 收编）
  await page.evaluate(async () => {
    const sb = await import('/js/sidebar.js');
    sb.openSettingsPanel();
  });
  const settingsPage = page.locator('.mobile-page[data-page="settings"].live');
  await expect(settingsPage).toBeVisible({ timeout: 5000 });
  await page.waitForTimeout(250);

  const m1 = await readMobileHeaderGeometry(page);
  expect(m1.modalScrollTop).toBe(0);
  assertInsideContainer(m1.close, m1.container, 'mobile-normal-back');
  assertInsideContainer(m1.title, m1.container, 'mobile-normal-capsule');

  // ② 内容区大幅向下滚动
  await page.evaluate(() => {
    const content = document.getElementById('settings-content');
    content.scrollTop = content.scrollHeight;
  });
  await page.waitForTimeout(150);

  const m2 = await readMobileHeaderGeometry(page);
  expect(m2.contentScrollTop).toBeGreaterThan(100);
  expect(m2.modalScrollTop).toBe(0);
  assertInsideContainer(m2.close, m2.container, 'mobile-scrolled-back');
  assertInsideContainer(m2.title, m2.container, 'mobile-scrolled-capsule');
  expect(Math.abs(m2.close.top - m1.close.top)).toBeLessThanOrEqual(0.5);
  expect(Math.abs(m2.title.top - m1.title.top)).toBeLessThanOrEqual(0.5);
  await page.screenshot({ path: join(evidenceDir, 'mobile-settings-scrolled-light.png'), animations: 'disabled' });

  // 返回聊天，走 ③ onboarding「去配置模型」全屏跳转
  await settingsPage.locator('.mobile-back-btn').click();
  await expect(settingsPage).toBeHidden({ timeout: 5000 });

  const jumpBtn = page.locator('.nf-bot-ob-model-card .nf-bot-ob-primary-btn');
  await expect(jumpBtn).toBeVisible({ timeout: 5000 });
  await jumpBtn.click();
  await expect(settingsPage).toBeVisible({ timeout: 5000 });
  await page.waitForTimeout(500);

  const m3 = await readMobileHeaderGeometry(page);
  expect(m3.contentScrollTop).toBeGreaterThan(100);
  expect(m3.modalScrollTop).toBe(0);
  assertInsideContainer(m3.close, m3.container, 'mobile-onboarding-back');
  assertInsideContainer(m3.title, m3.container, 'mobile-onboarding-capsule');
  expect(Math.abs(m3.close.top - m1.close.top)).toBeLessThanOrEqual(0.5);
  expect(Math.abs(m3.title.top - m1.title.top)).toBeLessThanOrEqual(0.5);
  await page.screenshot({ path: join(evidenceDir, 'mobile-onboarding-settings-light.png'), animations: 'disabled' });
});
