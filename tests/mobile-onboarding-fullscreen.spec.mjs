import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'mobile-onboarding-fullscreen-20261209', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

async function bootOnboarding(page, { mobile, theme }) {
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
        const introText =
          '你好！我是你的默认智能体助手。\n\n在开始之前，先花几分钟完成基础设置吧。';
        const messages = [
          { type: 'ai', text: introText, timestamp: 1700000000001, isRoot: true },
          {
            type: 'ai',
            text: `___BOT_ONBOARDING_PROFILE___${JSON.stringify({ botId: 'bot-default', botName: bot.name })}`,
            timestamp: 1700000000002,
          },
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

  const jumpBtn = page.locator('.nf-bot-ob-model-card .nf-bot-ob-primary-btn');
  await expect(jumpBtn).toBeVisible({ timeout: 10000 });
  await expect(jumpBtn).toHaveText('去配置模型');
  return jumpBtn;
}

for (const theme of ['light', 'dark']) {
  test(`mobile 390x844 onboarding -> settings fullscreen (${theme})`, async ({ page }) => {
    const jumpBtn = await bootOnboarding(page, { mobile: true, theme });
    await jumpBtn.click();

    const settingsPage = page.locator('.mobile-page[data-page="settings"].live');
    await expect(settingsPage).toBeVisible({ timeout: 5000 });
    // Wait for rAF scrollIntoView & layout settle
    await page.waitForTimeout(350);

    const metrics = await page.evaluate(() => {
      const pg = document.querySelector('.mobile-page[data-page="settings"].live');
      const body = pg?.querySelector('.mobile-page-body');
      const modal = document.getElementById('settings-modal');
      const overlay = document.getElementById('settings-overlay');
      const content = document.getElementById('settings-content');
      const backBtn = pg?.querySelector('.mobile-back-btn');
      const capsule = pg?.querySelector('.mobile-panel-capsule');
      const providersBtn = document.querySelector('#settings-content [data-settings-disclosure="providers"]');
      const providersBody = document.getElementById('provider-panel-disclosure');
      const modelsBody = document.getElementById('model-chain-disclosure');

      const pgRect = pg?.getBoundingClientRect();
      const modalRect = modal?.getBoundingClientRect();
      const backRect = backBtn?.getBoundingClientRect();
      const capRect = capsule?.getBoundingClientRect();
      const provRect = providersBtn?.getBoundingClientRect();

      const modalStyle = modal ? getComputedStyle(modal) : null;
      const overlayStyle = overlay ? getComputedStyle(overlay) : null;

      return {
        vw: window.innerWidth,
        vh: window.innerHeight,
        docScrollW: document.documentElement.scrollWidth,
        contentScrollW: content ? content.scrollWidth : 0,
        contentClientW: content ? content.clientWidth : 0,
        adopted: !!(body && modal && modal.parentElement === body),
        pgRect: pgRect ? { x: pgRect.x, y: pgRect.y, width: pgRect.width, height: pgRect.height } : null,
        modalRect: modalRect ? { x: modalRect.x, y: modalRect.y, width: modalRect.width, height: modalRect.height } : null,
        modalRadius: modalStyle?.borderRadius,
        modalShadow: modalStyle?.boxShadow,
        overlayBg: overlayStyle?.backgroundColor,
        overlayPointer: overlayStyle?.pointerEvents,
        backBottom: backRect?.bottom ?? 0,
        capBottom: capRect?.bottom ?? 0,
        capText: capsule?.textContent?.trim() ?? '',
        provTop: provRect?.top ?? 0,
        providersOpen: providersBody ? !providersBody.hidden && getComputedStyle(providersBody).display !== 'none' : false,
        modelsOpen: modelsBody ? !modelsBody.hidden && getComputedStyle(modelsBody).display !== 'none' : false,
      };
    });

    expect(metrics.adopted).toBe(true);
    expect(metrics.pgRect).toEqual({ x: 0, y: 0, width: 390, height: 844 });
    expect(metrics.modalRect.width).toBe(390);
    expect(metrics.modalRadius).toBe('0px');
    expect(metrics.modalShadow).toBe('none');
    expect(metrics.overlayBg).toBe('rgba(0, 0, 0, 0)');
    expect(metrics.overlayPointer).toBe('none');
    expect(metrics.capText).toBe('设置');
    expect(metrics.provTop).toBeGreaterThanOrEqual(metrics.backBottom);
    expect(metrics.provTop).toBeGreaterThanOrEqual(metrics.capBottom);
    expect(metrics.providersOpen).toBe(true);
    expect(metrics.modelsOpen).toBe(true);
    expect(metrics.docScrollW).toBeLessThanOrEqual(metrics.vw);
    expect(metrics.contentScrollW).toBeLessThanOrEqual(metrics.contentClientW);

    await page.screenshot({
      path: join(evidenceDir, `mobile-onboarding-settings-${theme}.png`),
      animations: 'disabled',
    });

    // Click top-left back button to return to onboarding
    await settingsPage.locator('.mobile-back-btn').click();
    await expect(settingsPage).toBeHidden({ timeout: 5000 });
    await expect(page.locator('#settings-overlay')).not.toHaveClass(/\bon\b/);
    await expect(jumpBtn).toBeVisible();
  });

  test(`desktop 1280x800 onboarding -> settings modal (${theme})`, async ({ page }) => {
    const jumpBtn = await bootOnboarding(page, { mobile: false, theme });
    await jumpBtn.click();

    const overlay = page.locator('#settings-overlay.on');
    await expect(overlay).toBeVisible({ timeout: 5000 });
    await page.waitForTimeout(350);

    const desktopMetrics = await page.evaluate(() => {
      const modal = document.getElementById('settings-modal');
      const overlay = document.getElementById('settings-overlay');
      const providersBody = document.getElementById('provider-panel-disclosure');
      const modelsBody = document.getElementById('model-chain-disclosure');
      return {
        isMobileLayer: document.body.classList.contains('mobile-layer'),
        inOverlay: !!(overlay && modal && overlay.contains(modal)),
        providersOpen: providersBody ? !providersBody.hidden && getComputedStyle(providersBody).display !== 'none' : false,
        modelsOpen: modelsBody ? !modelsBody.hidden && getComputedStyle(modelsBody).display !== 'none' : false,
        docScrollW: document.documentElement.scrollWidth,
        vw: window.innerWidth,
      };
    });

    expect(desktopMetrics.isMobileLayer).toBe(false);
    expect(desktopMetrics.inOverlay).toBe(true);
    expect(desktopMetrics.providersOpen).toBe(true);
    expect(desktopMetrics.modelsOpen).toBe(true);
    expect(desktopMetrics.docScrollW).toBeLessThanOrEqual(desktopMetrics.vw);

    await page.screenshot({
      path: join(evidenceDir, `desktop-onboarding-settings-${theme}.png`),
      animations: 'disabled',
    });

    await page.locator('#settings-modal-close').click();
    await expect(page.locator('#settings-overlay')).not.toHaveClass(/\bon\b/);
    await expect(jumpBtn).toBeVisible();
  });
}
