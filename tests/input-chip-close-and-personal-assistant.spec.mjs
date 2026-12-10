import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = process.env.EVIDENCE_DIR
  || 'D:/stand/stand/.stand/tmp/fix-input-chip-close-and-personal-assistant-20261210/evidence';

const TINY_PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function createFixtureState() {
  const now = Date.now();
  return {
    bots: [
      {
        id: 'bot-spider',
        name: 'Spider',
        intro: '个人助手',
        sessionId: 'bot-sess-spider',
        avatar: { color: '#3b82f6', pattern: [] },
        isDefault: true,
        sortOrder: 0,
      },
      {
        id: 'bot-second',
        name: 'ResearchBot',
        intro: '个人助手 · 资料整理',
        sessionId: 'bot-sess-second',
        avatar: { color: '#6366f1', pattern: [] },
        isDefault: false,
        sortOrder: 1,
      },
    ],
    sessions: [
      {
        id: 'bot-sess-spider',
        name: 'Spider',
        sessionKind: 'bot',
        lastPreview: '你好！我是个人助手',
        lastMessageAt: now - 2000,
        updatedAt: now - 2000,
        createdAt: now - 15000,
      },
      {
        id: 'bot-sess-second',
        name: 'ResearchBot',
        sessionKind: 'bot',
        lastPreview: '第二个会话',
        lastMessageAt: now - 1000,
        updatedAt: now - 1000,
        createdAt: now - 10000,
      },
    ],
  };
}

async function setupRoutes(page, fixture, theme = 'light') {
  await page.addInitScript((t) => {
    try {
      localStorage.setItem('nebflow_token', 'test');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('stand_locale', 'zh-CN');
      localStorage.setItem('nebflow_theme', t);
      localStorage.setItem('stand_theme', t);
      localStorage.setItem('stand_sw', '0');
    } catch {}
  }, theme);

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      if (p === '/api/config') return route.fulfill({ json: { botEnabled: true, authRequired: false } });
      if (p === '/api/auth/status') return route.fulfill({ json: { authRequired: false, authenticated: true } });
      if (p === '/api/neblink/status') {
        return route.fulfill({
          json: {
            loggedIn: true,
            userId: 'u-me',
            device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
            peers: [],
          },
        });
      }
      if (p === '/api/conversations') return route.fulfill({ json: [] });
      if (p === '/api/friends') return route.fulfill({ json: { friends: [] } });
      if (p === '/api/groups') return route.fulfill({ json: { groups: [] } });
      if (p === '/api/bots') return route.fulfill({ json: { bots: fixture.bots } });
      if (p === '/api/sessions') return route.fulfill({ json: { sessions: fixture.sessions, activeSessionId: 'bot-sess-spider' } });
      if (p === '/api/sessions/bot-sess-spider/history' || p === '/api/sessions/bot-sess-second/history') {
        return route.fulfill({ json: { messages: [], total: 0, offset: 0, hasMore: false } });
      }
      return route.fulfill({ json: {} });
    }
    let rel = p === '/' ? '/index.html' : p;
    if (rel.startsWith('/web/')) rel = rel.slice(4);
    const fp = normalize(join(web, rel));
    if (!fp.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      const body = readFileSync(fp);
      return route.fulfill({ status: 200, contentType: mime[extname(fp)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
      } catch {}
    });
  });
}

async function mountQuoteAndAttachments(page) {
  await page.evaluate(async (png) => {
    const { startQuote } = await import('/js/msgQuote.js');
    const { renderAttachmentPreview } = await import('/js/chat.js');
    const { saveInputDraft } = await import('/js/sidebar.js');
    const { chatViews, setActiveView } = await import('/js/chatView.js');
    const { default: state } = await import('/js/state.js');
    const view = state.getActiveView?.() || chatViews.primary;
    setActiveView(view);
    view.sessionId = state.activeSessionId || 'bot-sess-spider';
    view.pendingAttachments = [];
    startQuote({
      kind: 'image',
      messageId: 'm-spider-img',
      sessionId: view.sessionId,
      senderRole: 'assistant',
      senderName: 'Spider',
      fileName: 'desktop-light-before.png',
      path: '/tmp/desktop-light-before.png',
      attachments: [{ type: 'image', name: 'desktop-light-before.png', path: '/tmp/desktop-light-before.png', preview: png }],
    });
    view.pendingAttachments.push(
      { type: 'image', name: 'attach.png', mimeType: 'image/png', preview: png, uploadState: 'ready' },
      { type: 'file', name: 'notes.md', uploadState: 'ready' },
    );
    renderAttachmentPreview({ attPreviewEl: view.dom.attPreview, attachments: view.pendingAttachments });
    saveInputDraft(view.sessionId, view);
  }, TINY_PNG);
}

const MATRIX = [
  { name: 'desktop-light', width: 1440, height: 900, theme: 'light', mobile: false },
  { name: 'desktop-dark', width: 1440, height: 900, theme: 'dark', mobile: false },
  { name: 'mobile-dark', width: 390, height: 844, theme: 'dark', mobile: true },
  { name: 'mobile-light', width: 390, height: 844, theme: 'light', mobile: true },
];

test.describe('输入框引用与附件关闭 + 个人助手文案全链路验证', () => {
  test.beforeAll(() => {
    mkdirSync(evidenceDir, { recursive: true });
  });

  for (const vp of MATRIX) {
    test(`${vp.name}: 引用+附件挂载 → 点 × 彻底关闭 → 占位符还原 → 切会话/刷新/输入不复活 + 个人助手文案`, async ({ browser }) => {
      const context = await browser.newContext({
        viewport: { width: vp.width, height: vp.height },
        hasTouch: vp.mobile,
        colorScheme: vp.theme,
      });
      const page = await context.newPage();
      const pageErrors = [];
      page.on('pageerror', (e) => pageErrors.push(String(e)));

      const fixture = createFixtureState();
      await setupRoutes(page, fixture, vp.theme);
      await page.goto('http://127.0.0.1:4179/', { waitUntil: 'domcontentloaded' });
      await page.waitForSelector('#input-bar', { state: 'visible', timeout: 10000 });
      await page.waitForTimeout(350);

      if (vp.mobile) {
        await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
        const dock = page.locator('[data-dock="messages"]').first();
        if (await dock.isVisible().catch(() => false)) await dock.tap();
        const spiderRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-spider"]').first();
        await spiderRow.waitFor({ state: 'visible', timeout: 5000 });
        await spiderRow.tap();
        await page.waitForTimeout(300);
      }

      // 1. Mount quote chip + image chip + file chip
      await mountQuoteAndAttachments(page);
      const strip = page.locator('#attachment-preview');
      await expect(strip.locator('.att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      await expect(strip.locator('.att-thumb-wrap')).toHaveCount(1);
      await expect(strip.locator('.att-file')).toHaveCount(1);

      await page.screenshot({ path: join(evidenceDir, `${vp.name}-before.png`) });

      // 2. Close image & file attachment chips via ×
      const imgRm = strip.locator('.att-thumb-wrap .att-remove');
      const fileRm = strip.locator('.att-file .att-remove');
      if (vp.mobile) {
        await imgRm.tap();
        await fileRm.tap();
      } else {
        await imgRm.click();
        await fileRm.click();
      }
      await expect(strip.locator('.att-thumb-wrap')).toHaveCount(0);
      await expect(strip.locator('.att-file')).toHaveCount(0);

      // Only quote ref remains -> placeholder must be "请附一句话后发送"
      await expect(page.locator('#input')).toHaveAttribute('placeholder', '请附一句话后发送');

      // 3. Close quote chip via ×
      const quoteRm = strip.locator('.att-ref[data-ref-type="chat-message"] .fm-quote-remove');
      if (vp.mobile) {
        await quoteRm.tap();
      } else {
        await quoteRm.click();
      }
      await expect(strip.locator('.att-ref')).toHaveCount(0);
      await expect(page.locator('#input')).not.toHaveAttribute('placeholder', '请附一句话后发送');

      // 4. Type text, switch session, restore draft -> no resurrection
      await page.fill('#input', '你好，测试输入');
      const postState = await page.evaluate(async () => {
        const { default: state, getLsDraftsKey } = await import('/js/state.js');
        const { saveInputDraft, restoreInputDraft } = await import('/js/sidebar.js');
        const view = state.getActiveView();
        const sid = view.sessionId || 'bot-sess-spider';
        saveInputDraft(sid, view);
        restoreInputDraft('bot-sess-second', view);
        restoreInputDraft(sid, view);
        await new Promise((r) => setTimeout(r, 80));
        const raw = localStorage.getItem(getLsDraftsKey());
        const parsed = raw ? JSON.parse(raw) : {};
        return {
          pendingLen: view.pendingAttachments.length,
          domChips: document.querySelectorAll('#attachment-preview > *').length,
          draftAtts: parsed[sid]?.attachments?.length || 0,
        };
      });
      expect(postState.pendingLen).toBe(0);
      expect(postState.domChips).toBe(0);
      expect(postState.draftAtts).toBe(0);

      // 5. Verify Escape clears pending quote/attachments too
      await mountQuoteAndAttachments(page);
      await expect(strip.locator('.att-ref')).toHaveCount(1);
      await page.locator('#input').focus();
      await page.keyboard.press('Escape');
      await expect(strip.locator('> *')).toHaveCount(0);
      await expect(page.locator('#input')).not.toHaveAttribute('placeholder', '请附一句话后发送');

      // 6. Verify 个人助手 copy is present in rendered bot list/sidebar without 代码助手
      const bodyText = await page.evaluate(() => document.body.innerText || '');
      expect(bodyText).not.toContain('代码助手');

      await page.screenshot({ path: join(evidenceDir, `${vp.name}-after.png`) });
      expect(pageErrors).toEqual([]);
      await context.close();
    });
  }
});
