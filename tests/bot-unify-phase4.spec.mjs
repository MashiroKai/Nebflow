import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'bot-unify-phase4-20261207', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8'
};

// 1x1 valid PNG bytes for avatar upload test
const TINY_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==',
  'base64'
);

function createScenarioState({ botPlugins = [{ name: 'bot-researcher', type: 'bot', description: '专用于 Bot 的深度调研插件' }] } = {}) {
  return {
    bot: {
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
    },
    onboarding: {
      state: 'pending',
      profileSaved: false,
      injectedSessionId: 'bot-sess-bot-default',
      botId: 'bot-default',
      botName: 'Stand',
      userName: '',
      configured: false,
    },
    botPlugins,
    createdBotPayloads: [],
  };
}

async function boot(page, { mobile = false, theme = 'light', scenario }) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
  }, theme);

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
      return route.fulfill({
        json: {
          projects: [
            { name: 'stand', workspace: 'D:/stand/stand', botNames: ['Stand'] },
            { name: 'docs-vault', workspace: 'D:/stand/docs', botNames: [] },
          ],
        },
      });
    }
    if (p === '/api/plugins') {
      const qType = url.searchParams.get('type');
      if (qType === 'bot') {
        return route.fulfill({ json: { plugins: scenario.botPlugins, rejected: [] } });
      }
      return route.fulfill({
        json: {
          plugins: [
            ...scenario.botPlugins,
            { name: 'project-only-plugin', type: 'project', description: '普通项目插件，绝不该混入 Bot 面板' },
          ],
          rejected: [],
        },
      });
    }
    if (p === '/api/models') {
      return route.fulfill({ json: { models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] } });
    }
    if (p === '/api/bots' && method === 'GET') {
      return route.fulfill({ json: { bots: [scenario.bot] } });
    }
    if (p === '/api/bots' && method === 'POST') {
      const body = JSON.parse(route.request().postData() || '{}');
      scenario.createdBotPayloads.push(body);
      const newBot = {
        id: 'bot-new-1',
        name: body.name || 'NewBot',
        intro: body.intro || '',
        sessionId: 'bot-sess-new-1',
        avatar: body.avatar || { color: '#6366f1', pattern: [] },
        projectIds: body.projectIds || [],
        plugins: body.plugins || [],
        isDefault: false,
      };
      return route.fulfill({ json: { bot: newBot } });
    }
    if (p === '/api/bots/bot-default' && method === 'GET') {
      return route.fulfill({ json: { bot: scenario.bot } });
    }
    if (p === '/api/bots/bot-default/avatar' && method === 'PUT') {
      scenario.bot.avatarUrl = '/api/bots/bot-default/avatar';
      scenario.bot.updatedAt = Date.now();
      return route.fulfill({ json: { bot: scenario.bot } });
    }
    if (p === '/api/bots/bot-default/avatar' && method === 'GET') {
      return route.fulfill({ status: 200, contentType: 'image/png', body: TINY_PNG });
    }
    if (p === '/api/onboarding/v2' && method === 'GET') {
      return route.fulfill({ json: scenario.onboarding });
    }
    if (p === '/api/onboarding/v2/profile' && method === 'POST') {
      const body = JSON.parse(route.request().postData() || '{}');
      if (body.botName) {
        scenario.bot.name = body.botName;
        scenario.onboarding.botName = body.botName;
      }
      if (body.userName) {
        scenario.onboarding.userName = body.userName;
      }
      scenario.onboarding.profileSaved = true;
      scenario.onboarding.state = 'done';
      return route.fulfill({
        json: {
          ok: true,
          bot: scenario.bot,
          userName: scenario.onboarding.userName,
          profileSaved: true,
          state: 'done',
        },
      });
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
    const sendConfig = () =>
      ws.send(
        JSON.stringify({
          type: 'configData',
          config: scenario.onboarding.configured ? '{"llm":{"providers":{"openai":{}}}}' : '{}',
          configured: scenario.onboarding.configured,
        })
      );
    ws.onMessage((raw) => {
      let msg;
      try {
        msg = JSON.parse(String(raw));
      } catch {
        return;
      }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getHistory') {
        const introText =
          '你好！我是你的默认智能体助手。我可以帮你：\n\n• **管理项目**：绑定工作区后，我可以理解代码库、执行命令与协助开发\n• **调度任务**：拆解复杂需求、协调后台智能体并行推进\n• **联网搜索**：实时检索资料、阅读网页与整理调研结论\n• **记住偏好**：逐步了解你的工作习惯与称呼方式\n\n在开始之前，先花几秒钟完成基础设置吧。';
        const messages = [
          { type: 'ai', text: introText, timestamp: 1700000000001, isRoot: true },
          {
            type: 'ai',
            text: `___BOT_ONBOARDING_PROFILE___${JSON.stringify({ botId: 'bot-default', botName: scenario.bot.name })}`,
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
            title: scenario.bot.name,
            sessionKind: 'bot',
            botId: 'bot-default',
            updatedAt: Date.now(),
          },
        ],
      })
    );
  });

  await page.goto('http://127.0.0.1/');
  await page.waitForSelector('#chat');
}

test.describe('Phase 4: Discrete Bot Onboarding & Bot-type Plugin Picker', () => {
  test('Desktop (light & dark): discrete 3-bubble onboarding, avatar/name/user save, reload idempotency, settings jump, and bot plugin picker', async ({ page }) => {
    const scenario = createScenarioState();
    await boot(page, { mobile: false, theme: 'light', scenario });

    // 1. Verify 3 discrete messages rendered (non-streaming)
    const profileCard = page.locator('[data-card-type="botOnboardingProfile"]');
    const modelCard = page.locator('[data-card-type="botOnboardingModel"]');
    await expect(profileCard).toBeVisible();
    await expect(modelCard).toBeVisible();
    await expect(page.locator('#chat .row.ai')).toHaveCount(3);
    await expect(page.locator('#chat')).toContainText('管理项目');

    // First-view discrete pop-in animation applied
    await expect(profileCard.locator('xpath=ancestor::div[contains(@class,"row ai")]')).toHaveClass(/ob-discrete-pop/);
    await page.waitForTimeout(900);
    await page.screenshot({ path: join(evidenceDir, 'desktop-onboarding-light.png'), fullPage: false });

    // 2. Upload avatar + set Bot name + User call-name
    const fileInput = profileCard.locator('input[type="file"]');
    await fileInput.setInputFiles({
      name: 'avatar.png',
      mimeType: 'image/png',
      buffer: TINY_PNG,
    });
    await expect(profileCard.locator('.nf-bot-ob-status-msg')).toContainText('头像已更新');

    const inputs = profileCard.locator('input.nf-bot-ob-input');
    await inputs.nth(0).fill('Jarvis');
    await inputs.nth(1).fill('Kai');
    await profileCard.locator('.nf-bot-ob-primary-btn').click();

    await expect(profileCard).toHaveClass(/is-saved/);
    await expect(profileCard.locator('.nf-bot-ob-receipt')).toContainText('Bot 名称：Jarvis');
    await expect(profileCard.locator('.nf-bot-ob-receipt')).toContainText('你的称呼：Kai');
    await page.screenshot({ path: join(evidenceDir, 'desktop-onboarding-profile-saved.png'), fullPage: false });

    // 3. Reload page -> idempotent, still 3 rows, receipt preserved, no re-pop animation
    await page.reload();
    await expect(page.locator('#chat .row.ai')).toHaveCount(3);
    const reloadedProfile = page.locator('[data-card-type="botOnboardingProfile"]');
    await expect(reloadedProfile).toHaveClass(/is-saved/);
    await expect(reloadedProfile.locator('xpath=ancestor::div[contains(@class,"row ai")]')).not.toHaveClass(/ob-discrete-pop/);

    // 4. Click model jump button -> opens Settings and expands Providers/Models
    const reloadedModel = page.locator('[data-card-type="botOnboardingModel"]');
    await expect(reloadedModel).toContainText('去配置模型');
    await reloadedModel.locator('.nf-bot-ob-primary-btn').click();
    await expect(page.locator('#settings-overlay')).toHaveClass(/on/);
    await expect(page.locator('#settings-content [data-settings-disclosure="providers"]')).toHaveAttribute('aria-expanded', 'true');
    await page.screenshot({ path: join(evidenceDir, 'desktop-onboarding-model-settings.png'), fullPage: false });
    await page.keyboard.press('Escape');

    // 5. Bot create modal: M:N projects + strictly ?type=bot plugins (no project plugins)
    await page.evaluate(async () => {
      const mod = await import('/js/botMode.js');
      mod.openCreateBotModal();
    });
    const botModal = page.locator('.bot-modal');
    await expect(botModal).toBeVisible();
    await botModal.locator('.bot-project-picker .stand-select-trigger').click();
    await expect(page.locator('.stand-select-menu')).toContainText('stand');
    await page.locator('.stand-select-menu .stand-select-item[data-value="stand"]').click();
    await page.keyboard.press('Escape');

    await botModal.locator('.bot-type-plugin-picker .stand-select-trigger').click();
    await expect(page.locator('.stand-select-menu')).toContainText('bot-researcher');
    await expect(page.locator('.stand-select-menu')).not.toContainText('project-only-plugin');
    await page.screenshot({ path: join(evidenceDir, 'desktop-bot-modal-plugins.png'), fullPage: false });

    // Submit creation with project + bot plugin
    await page.locator('.stand-select-menu .stand-select-item[data-value="bot-researcher"]').click();
    await page.keyboard.press('Escape');
    await botModal.locator('input[type="text"]').first().fill('ResearchBot');
    await botModal.locator('.bot-btn-primary').click();
    await expect(botModal).toBeHidden();
    expect(scenario.createdBotPayloads.length).toBe(1);
    expect(scenario.createdBotPayloads[0].projectIds).toContain('stand');
    expect(scenario.createdBotPayloads[0].plugins).toEqual(['bot-researcher']);

    // Dark theme check
    await boot(page, { mobile: false, theme: 'dark', scenario: createScenarioState() });
    await expect(page.locator('[data-card-type="botOnboardingProfile"]')).toBeVisible();
    await page.waitForTimeout(900);
    await page.screenshot({ path: join(evidenceDir, 'desktop-onboarding-dark.png'), fullPage: false });
  });

  test('Mobile (390x844): onboarding cards, settings jump, and bot modal empty-plugin state with zero horizontal overflow', async ({ page }) => {
    const scenario = createScenarioState({ botPlugins: [] });
    await boot(page, { mobile: true, theme: 'light', scenario });

    // Enter default Bot chat via Contacts tab on mobile
    await page.locator('#mobile-dock .dock-key[data-dock="contacts"]').click();
    const botContact = page.locator('.mobile-page[data-page="contacts"]').getByText('Stand').first();
    await expect(botContact).toBeVisible();
    await botContact.click();
    await expect(page.locator('#chat')).toBeVisible();

    const profileCard = page.locator('[data-card-type="botOnboardingProfile"]');
    const modelCard = page.locator('[data-card-type="botOnboardingModel"]');
    await expect(profileCard).toBeVisible();
    await expect(modelCard).toBeVisible();
    await page.waitForTimeout(900);

    const overflowChat = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflowChat).toBe(false);
    await page.screenshot({ path: join(evidenceDir, 'mobile-onboarding-light.png'), fullPage: false });

    // Jump to settings on mobile
    await modelCard.locator('.nf-bot-ob-primary-btn').click();
    await expect(page.locator('#settings-overlay')).toHaveClass(/on/);
    await expect(page.locator('#settings-content [data-settings-disclosure="providers"]')).toHaveAttribute('aria-expanded', 'true');
    await page.keyboard.press('Escape');

    // Open Bot create modal on mobile with empty Bot-type plugins
    await page.evaluate(async () => {
      const mod = await import('/js/botMode.js');
      mod.openCreateBotModal();
    });
    const botModal = page.locator('.bot-modal');
    await expect(botModal).toBeVisible();
    await expect(botModal.locator('.bot-type-plugin-picker')).toContainText('暂无可用 Bot 型插件');
    const overflowModal = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflowModal).toBe(false);
    await page.screenshot({ path: join(evidenceDir, 'mobile-bot-modal-plugins.png'), fullPage: false });
  });
});
