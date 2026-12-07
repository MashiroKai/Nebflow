import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'bot-unify-phase3-20261207', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8'
};

async function boot(page, mobile) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: []
        }
      });
    }
    if (p === '/api/bots') {
      return route.fulfill({
        json: {
          bots: [
            {
              id: 'bot-alpha',
              name: 'AlphaBot',
              intro: '代码与构建助手',
              sessionId: 'bot-sess-alpha',
              avatar: { color: '#10b981', pattern: [] },
              isDefault: true,
              projectIds: ['stand']
            },
            {
              id: 'bot-beta',
              name: 'BetaBot',
              intro: '文档与测试助手',
              sessionId: 'bot-sess-beta',
              avatar: { color: '#6366f1', pattern: [] },
              isDefault: false,
              projectIds: ['stand']
            }
          ]
        }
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
        body: readFileSync(file)
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 'bot-sess-alpha', name: 'AlphaBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-alpha' }],
      folders: [],
      activeId: 'bot-sess-alpha'
    }));
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
        if (msg.type === 'getMemory') {
          ws.send(JSON.stringify({
            type: 'memoryData',
            scope: msg.scope || 'user',
            content: msg.scope === 'memory'
              ? '# Memory Index\n- Prefers concise summaries'
              : '# User Profile\nName: Kai\nRole: Builder'
          }));
        }
      } catch {}
    });
  });
  await page.goto('http://localhost:1/');
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  }
}

test('Desktop: green badges, no Todo UI, centered-top-avatar Settings -> Personal Profile with User/Memory', async ({ page }) => {
  await boot(page, false);

  // 1. Todo UI removed from desktop
  await expect(page.locator('#task-list')).toBeHidden();
  await expect(page.locator('#todo-island')).toHaveCount(0);

  // 2. Activity badge uses --color-primary (green), not --color-danger (red)
  const badgeCheck = await page.evaluate(() => {
    const probe = document.createElement('div');
    probe.style.color = 'var(--color-primary)';
    document.body.appendChild(probe);
    const primaryRgb = getComputedStyle(probe).color;
    probe.remove();

    const actBadge = document.querySelector('.activity-badge');
    const actBg = actBadge ? getComputedStyle(actBadge).backgroundColor : null;
    return { primaryRgb, actBg };
  });
  expect(badgeCheck.actBg).toBe(badgeCheck.primaryRgb);

  // 3. Open Settings: flat personal group gone, centered-top-avatar card present
  await page.locator('#settings-btn').click();
  await expect(page.locator('#settings-content')).toBeVisible();
  await expect(page.locator('[data-panel-group="personal"]')).toHaveCount(0);
  await expect(page.locator('#settings-identity-card')).toBeVisible();
  await expect(page.locator('#settings-identity-capsule')).toBeVisible();

  await page.screenshot({ path: join(evidenceDir, 'desktop-settings-identity.png') });

  // 4. Click centered identity capsule -> Personal Profile modal opens with User.md / Memory.md
  await page.locator('#settings-identity-capsule').click();
  await expect(page.locator('#settings-profile-overlay')).toBeVisible();
  await expect(page.locator('#settings-profile-memory .shared-personal-memory')).toBeVisible();
  await expect(page.locator('#settings-profile-memory .spm-textarea')).toHaveValue(/User Profile/);

  await page.screenshot({ path: join(evidenceDir, 'desktop-personal-profile.png'), animations: 'disabled' });
});

test('Mobile (390x844): no Todo button, green dock-badge, polished Me profile page with zero overflow', async ({ page }) => {
  await boot(page, true);

  // 1. Mobile Todo button absent
  await expect(page.locator('button[data-chrome="tasks"]')).toHaveCount(0);

  // 2. Mobile dock-badge uses --color-primary (green)
  const dockColors = await page.evaluate(() => {
    const probe = document.createElement('div');
    probe.style.color = 'var(--color-primary)';
    document.body.appendChild(probe);
    const primaryRgb = getComputedStyle(probe).color;
    probe.remove();

    const badge = document.querySelector('#mobile-dock .dock-badge');
    if (badge) {
      badge.hidden = false;
      badge.classList.add('is-count');
      badge.textContent = '3';
    }
    const dockBg = badge ? getComputedStyle(badge).backgroundColor : null;
    return { primaryRgb, dockBg };
  });
  expect(dockColors.dockBg).toBe(dockColors.primaryRgb);

  // 3. Navigate to Workbench -> Me page
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await page.locator('.mobile-page[data-page="workbench"] .mf-me-entry').click();
  await expect(page.locator('.mobile-page[data-page="me"] .mf-me-card')).toBeVisible();
  await expect(page.locator('.mobile-page[data-page="me"] .shared-personal-memory')).toBeVisible();

  const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  expect(overflow).toBe(false);

  await page.screenshot({ path: join(evidenceDir, 'mobile-me-profile.png') });
});

test('HandoffToBot receipt card & Bot selection card render cleanly', async ({ page }) => {
  await boot(page, false);

  await page.evaluate(async () => {
    const { renderHandoffReceiptCard, renderBotSelectionCard } = await import('/js/handoffCards.js');
    const chat = document.getElementById('chat');
    if (!chat) return;
    const host1 = document.createElement('div');
    host1.style.maxWidth = '520px';
    host1.style.margin = '16px';
    chat.appendChild(host1);
    renderHandoffReceiptCard(host1, {
      botId: 'bot-alpha',
      botName: 'AlphaBot',
      botSessionId: 'bot-sess-alpha',
      avatar: { color: '#10b981', pattern: [] },
      taskTitle: '修复构建并运行全量测试',
      taskDetail: '请检查 sbt compile 与 Playwright 回归测试结果。',
      deliveredAt: Date.now()
    });

    const host2 = document.createElement('div');
    host2.style.maxWidth = '520px';
    host2.style.margin = '16px';
    chat.appendChild(host2);
    renderBotSelectionCard(host2, {
      status: 'selection_required',
      taskTitle: '代码审查与重构',
      availableBots: [
        { id: 'bot-alpha', name: 'AlphaBot', intro: '代码与构建助手', avatar: { color: '#10b981', pattern: [] } },
        { id: 'bot-beta', name: 'BetaBot', intro: '文档与测试助手', avatar: { color: '#6366f1', pattern: [] } }
      ]
    });
  });

  await expect(page.locator('.nf-handoff-receipt-card')).toBeVisible();
  await expect(page.locator('.nf-hr-bot-name')).toHaveText('AlphaBot');
  await expect(page.locator('.nf-hr-jump-btn')).toBeVisible();
  await expect(page.locator('.nf-bot-select-card')).toBeVisible();
  await expect(page.locator('.nf-bs-item')).toHaveCount(2);

  await page.screenshot({ path: join(evidenceDir, 'handoff-receipt-and-selection.png') });
});

test('persistence.js history replay renders ___HANDOFF_RECEIPT_JSON___ and selection_required cards', async ({ page }) => {
  await boot(page, false);

  await page.evaluate(async () => {
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    const receiptPayload = '___HANDOFF_RECEIPT_JSON___' + JSON.stringify({
      handoffReceipt: {
        botId: 'bot-alpha',
        botName: 'AlphaBot',
        botSessionId: 'bot-sess-alpha',
        avatar: { color: '#10b981', pattern: [] },
        taskTitle: '历史回放转发任务',
        taskDetail: '验证历史消息回放中的转发回执卡片。',
        deliveredAt: Date.now()
      }
    });
    const selectionPayload = JSON.stringify({
      status: 'selection_required',
      taskTitle: '历史回放选择 Bot',
      availableBots: [
        { id: 'bot-alpha', name: 'AlphaBot', intro: '代码与构建助手', avatar: { color: '#10b981', pattern: [] } },
        { id: 'bot-beta', name: 'BetaBot', intro: '文档与测试助手', avatar: { color: '#6366f1', pattern: [] } }
      ]
    });
    restoreFromBackendHistory([
      { type: 'user', text: '帮我把这个任务转交给合适的 Bot' },
      { type: 'tool', label: 'HandoffToBot(选择 Bot)', summary: '需要选择 Bot', content: selectionPayload, isError: false },
      { type: 'tool', label: 'HandoffToBot(AlphaBot)', summary: '已转发', content: receiptPayload, isError: false }
    ], { sessionId: 'temp-sess-1' });
  });

  await expect(page.locator('#chat .nf-bot-select-card')).toBeVisible();
  await expect(page.locator('#chat .nf-bs-item')).toHaveCount(2);
  await expect(page.locator('#chat .nf-handoff-receipt-card')).toBeVisible();
  await expect(page.locator('#chat .nf-hr-bot-name')).toHaveText('AlphaBot');
});
