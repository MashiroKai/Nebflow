import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'recovery-btn-inside-input-bar-20261208', 'evidence');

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
        id: 'bot-alpha',
        name: 'Bot Alpha',
        intro: '测试助手 A',
        sessionId: 'bot-sess-alpha',
        avatar: { color: '#3b82f6', pattern: [] },
        isDefault: true,
        sortOrder: 0,
      },
      {
        id: 'bot-beta',
        name: 'Bot Beta',
        intro: '测试助手 B',
        sessionId: 'bot-sess-beta',
        avatar: { color: '#10b981', pattern: [] },
        isDefault: false,
        sortOrder: 1,
      },
    ],
    sessions: [
      {
        id: 'main-sess',
        name: 'Main',
        sessionKind: 'main',
        createdAt: now - 20000,
        updatedAt: now - 20000,
      },
      {
        id: 'bot-sess-alpha',
        name: 'Bot Alpha',
        sessionKind: 'bot',
        lastPreview: '请帮我检查这个问题',
        lastMessageAt: now - 2000,
        updatedAt: now - 2000,
        createdAt: now - 15000,
      },
      {
        id: 'bot-sess-beta',
        name: 'Bot Beta',
        sessionKind: 'bot',
        lastPreview: '随时待命',
        lastMessageAt: now - 1000,
        updatedAt: now - 1000,
        createdAt: now - 10000,
      },
    ],
  };
}

async function setupApp(page, { theme = 'light', mobile = false } = {}) {
  const fixture = createFixtureState();
  const sentFrames = [];
  let activeWs = null;

  await page.emulateMedia({ colorScheme: theme });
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
    const req = route.request();
    const url = new URL(req.url());
    const p = decodeURIComponent(url.pathname);

    if (p === '/api/config') {
      return route.fulfill({ json: { botEnabled: true, authRequired: false } });
    }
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
    if (p === '/api/conversations') {
      return route.fulfill({ json: [] });
    }
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [] } });
    }
    if (p === '/api/groups') {
      return route.fulfill({ json: { groups: [] } });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: fixture.bots } });
    }
    if (p === '/api/sessions') {
      return route.fulfill({ json: { sessions: fixture.sessions } });
    }
    if (p === '/api/sessions/bot-sess-alpha/messages' || p === '/api/sessions/bot-sess-alpha/history') {
      return route.fulfill({
        json: {
          messages: [
            { role: 'user', content: '请帮我分析这个错误' },
            { role: 'assistant', content: '正在分析中…' },
          ],
        },
      });
    }
    if (p === '/api/sessions/bot-sess-beta/messages' || p === '/api/sessions/bot-sess-beta/history') {
      return route.fulfill({
        json: {
          messages: [
            { role: 'user', content: '你好 Beta' },
            { role: 'assistant', content: '你好，一切正常。' },
          ],
        },
      });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ json: {} });
    }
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
    activeWs = ws;
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData',
      config: '{}',
      configured: true,
      onboarding: 'done',
    }));
    sendConfig();
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        sentFrames.push(msg);
        if (msg.type === 'getConfig') sendConfig();
        if (msg.type === 'getModelOptions' && msg.sessionId) {
          ws.send(JSON.stringify({
            type: 'modelOptions',
            sessionId: msg.sessionId,
            models: [
              { ref: 'openai/gpt-5.4', label: 'gpt-5.4' },
              { ref: 'anthropic/claude-sonnet-4', label: 'claude-sonnet-4' },
            ],
          }));
        }
      } catch {}
    });
  });

  if (mobile) {
    await page.setViewportSize({ width: 390, height: 844 });
  } else {
    await page.setViewportSize({ width: 1280, height: 800 });
  }

  await page.goto('http://127.0.0.1:4173/');
  await page.waitForSelector('#input-bar');
  await page.waitForSelector('#composer-status-text');

  // Switch to Bot Alpha via UI
  if (!mobile) {
    const messagesBtn = page.locator('#messages-btn').first();
    await messagesBtn.click();
  } else {
    const dock = page.locator('[data-dock="messages"]').first();
    if (await dock.isVisible()) await dock.click();
  }
  const alphaRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]').first();
  await alphaRow.waitFor({ state: 'visible', timeout: 10000 });
  await alphaRow.click();

  // On desktop, close the messages drawer if it stays open over #main, or verify #input-bar is visible
  if (!mobile) {
    const backBtn = page.locator('#fm-drawer .fm-back-btn, #fm-close-btn').first();
    if (await backBtn.isVisible().catch(() => false)) {
      await backBtn.click().catch(() => {});
    }
  }
  await page.waitForSelector('#input-bar', { state: 'visible' });
  await page.waitForTimeout(300);

  // Ensure a user message exists in DOM for Bot Alpha so Retry is actionable
  await page.evaluate(() => {
    const chat = document.getElementById('chat');
    if (chat && !chat.querySelector('.row.user .bubble.user')) {
      const row = document.createElement('div');
      row.className = 'row user';
      const bub = document.createElement('div');
      bub.className = 'bubble user';
      const txt = document.createElement('div');
      txt.textContent = '请帮我分析这个错误';
      bub.appendChild(txt);
      row.appendChild(bub);
      chat.appendChild(row);
    }
  });

  return {
    pushWs: (frame) => activeWs.send(JSON.stringify(frame)),
    sentFrames,
  };
}

async function assertInputBarClean(page) {
  const info = await page.evaluate(() => {
    const bar = document.getElementById('input-bar');
    const strip = bar?.querySelector('.error-recovery-strip');
    const skipBtn = document.getElementById('skip-freeze-btn');
    const input = document.getElementById('input');
    const modelChip = document.getElementById('composer-model-chip');
    return {
      hasStrip: !!strip,
      skipVisible: skipBtn ? getComputedStyle(skipBtn).display !== 'none' : false,
      placeholder: input ? input.getAttribute('placeholder') || '' : '',
      modelDisabled: modelChip ? modelChip.disabled : true,
    };
  });
  expect(info.hasStrip).toBe(false);
  expect(info.skipVisible).toBe(false);
  expect(info.placeholder).not.toContain('错误恢复中');
  expect(info.placeholder).not.toContain('已冻结');
  expect(info.modelDisabled).toBe(false);
}

async function assertRecoveryButtonInsideInputBar(page, expectedMode, expectedText) {
  const geom = await page.evaluate(() => {
    const legacy = document.getElementById('chat-recovery-overlay');
    const bar = document.getElementById('input-bar');
    const wrap = document.getElementById('input-wrap');
    const slot = document.getElementById('input-recovery-slot');
    const btn = slot ? slot.querySelector('.input-recovery-btn') : null;
    const allBtns = slot ? Array.from(slot.querySelectorAll('button')) : [];
    const orb = document.getElementById('mic-orb-wrap');
    const attach = document.getElementById('attach-btn');
    const send = document.getElementById('send-btn');
    const stop = document.getElementById('stop-btn');
    const chips = bar ? bar.querySelector('.composer-chips') : null;

    const r = (el) => {
      if (!el) return null;
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden') return null;
      const b = el.getBoundingClientRect();
      return b.width > 0 && b.height > 0 ? { left: b.left, right: b.right, top: b.top, bottom: b.bottom, width: b.width, height: b.height } : null;
    };
    const overlaps = (a, b) => !!(a && b && a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top);

    const br = r(bar);
    const wr = r(wrap);
    const btnR = r(btn);
    const orbR = r(orb);
    const attachR = r(attach);
    const sendR = r(send);
    const stopR = r(stop);
    const chipsR = r(chips);

    return {
      hasLegacyOverlay: !!legacy,
      slotInInputBar: !!(bar && slot && bar.contains(slot)),
      slotMode: slot ? slot.dataset.mode : null,
      btnCount: allBtns.length,
      btnText: btn ? btn.textContent.trim() : '',
      barRect: br,
      wrapRect: wr,
      btnRect: btnR,
      insideBar: !!(br && btnR && btnR.left >= br.left && btnR.right <= br.right && btnR.top >= br.top && btnR.bottom <= br.bottom),
      wrapCenterDeltaX: (wr && btnR) ? Math.abs((wr.left + wr.width / 2) - (btnR.left + btnR.width / 2)) : 999,
      overlapOrb: overlaps(btnR, orbR),
      overlapAttach: overlaps(btnR, attachR),
      overlapSend: overlaps(btnR, sendR),
      overlapStop: overlaps(btnR, stopR),
      overlapChips: overlaps(btnR, chipsR),
    };
  });

  expect(geom.hasLegacyOverlay).toBe(false);
  expect(geom.slotInInputBar).toBe(true);
  expect(geom.slotMode).toBe(expectedMode);
  expect(geom.btnCount).toBe(1);
  expect(geom.btnText).toBe(expectedText);
  expect(geom.insideBar).toBe(true);
  expect(geom.wrapCenterDeltaX).toBeLessThan(4);
  expect(geom.overlapOrb).toBe(false);
  expect(geom.overlapAttach).toBe(false);
  expect(geom.overlapSend).toBe(false);
  expect(geom.overlapStop).toBe(false);
  expect(geom.overlapChips).toBe(false);
  return geom;
}

test.describe('Simplified error & freeze UI', () => {
  test.beforeAll(() => {
    mkdirSync(evidenceDir, { recursive: true });
  });

  test('01 Desktop Light - LLM error state + Retry + Bot isolation', async ({ page }) => {
    const { pushWs, sentFrames } = await setupApp(page, { theme: 'light', mobile: false });

    pushWs({
      type: 'frozen',
      sessionId: 'bot-sess-alpha',
      reason: 'llm-transient',
      retryCount: 1,
    });
    await page.waitForTimeout(800);

    await assertInputBarClean(page);
    await expect(page.locator('#mic-orb-wrap')).toHaveClass(/s-frozenerr/);
    await expect(page.locator('#composer-status-chip')).toHaveClass(/s-frozenerr/);
    await expect(page.locator('#composer-status-text')).toHaveText('错误');

    const slot = page.locator('#input-recovery-slot');
    await expect(slot).toBeVisible();
    const geom = await assertRecoveryButtonInsideInputBar(page, 'error', '重试');
    console.log('01-desktop-error-light geom:', JSON.stringify(geom));

    await page.screenshot({ path: join(evidenceDir, '01-desktop-error-light.png') });

    // Verify input remains editable and button docks right while typing
    const input = page.locator('#input');
    await input.click({ position: { x: 16, y: 16 } });
    await input.fill('测试输入不遮挡');
    await expect(slot).toHaveClass(/is-typing/);
    await input.fill('');
    await input.evaluate(el => el.blur());
    await expect(slot).not.toHaveClass(/is-typing/);

    // Click Retry -> verify WS user message frame sent
    await slot.locator('.input-recovery-retry').click();
    await page.waitForTimeout(100);
    const sent = sentFrames.filter(f => f.content && f.clientMessageId);
    expect(sent.length).toBeGreaterThan(0);
    expect(sent[sent.length - 1].sessionId).toBe('bot-sess-alpha');

    // Switch to Bot Beta -> verify zero leakage (slot hidden, orb idle, status 空闲)
    const betaRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-beta"]').first();
    if (!(await betaRow.isVisible())) {
      await page.locator('#messages-btn').first().click();
    }
    await betaRow.waitFor({ state: 'visible', timeout: 10000 });
    await betaRow.click();
    await page.waitForTimeout(300);
    await expect(slot).toBeHidden();
    await expect(page.locator('#mic-orb-wrap')).toHaveClass(/s-idle/);
    await expect(page.locator('#composer-status-text')).toHaveText('空闲');
  });

  test('02 Desktop Dark - Schedule freeze state + Unfreeze', async ({ page }) => {
    const { pushWs, sentFrames } = await setupApp(page, { theme: 'dark', mobile: false });

    pushWs({
      type: 'frozen',
      sessionId: 'bot-sess-alpha',
      reason: 'schedule',
      resumeAt: Date.now() + 3600_000,
    });
    await page.waitForTimeout(800);

    await assertInputBarClean(page);
    await expect(page.locator('#mic-orb-wrap')).toHaveClass(/s-frozen/);
    await expect(page.locator('#composer-status-chip')).toHaveClass(/s-frozen/);
    await expect(page.locator('#composer-status-text')).toHaveText('冻结中');

    const slot = page.locator('#input-recovery-slot');
    await expect(slot).toBeVisible();
    const geom = await assertRecoveryButtonInsideInputBar(page, 'frozen', '解除');
    console.log('02-desktop-frozen-dark geom:', JSON.stringify(geom));

    await page.screenshot({ path: join(evidenceDir, '02-desktop-frozen-dark.png') });

    // Click Unfreeze -> verify skipFreeze sent and UI returns to idle
    await slot.locator('.input-recovery-unfreeze').click();
    await page.waitForTimeout(300);
    const skips = sentFrames.filter(f => f.type === 'skipFreeze');
    expect(skips.length).toBeGreaterThan(0);
    await expect(slot).toBeHidden();
    await expect(page.locator('#mic-orb-wrap')).toHaveClass(/s-idle/);
    await expect(page.locator('#composer-status-text')).toHaveText('空闲');
  });

  test('03 Mobile Light - LLM error state', async ({ page }) => {
    const { pushWs } = await setupApp(page, { theme: 'light', mobile: true });

    pushWs({
      type: 'frozen',
      sessionId: 'bot-sess-alpha',
      reason: 'llm-transient',
      retryCount: 1,
    });
    await page.waitForTimeout(800);

    await assertInputBarClean(page);
    await expect(page.locator('#mic-orb-wrap')).toHaveClass(/s-frozenerr/);
    await expect(page.locator('#composer-status-text')).toHaveText('错误');
    await expect(page.locator('#input-recovery-slot')).toBeVisible();
    const geom = await assertRecoveryButtonInsideInputBar(page, 'error', '重试');
    console.log('03-mobile-error-light geom:', JSON.stringify(geom));

    await page.screenshot({ path: join(evidenceDir, '03-mobile-error-light.png') });
  });

  test('04 Mobile Dark - Schedule freeze state', async ({ page }) => {
    const { pushWs } = await setupApp(page, { theme: 'dark', mobile: true });

    pushWs({
      type: 'frozen',
      sessionId: 'bot-sess-alpha',
      reason: 'schedule',
      resumeAt: Date.now() + 3600_000,
    });
    await page.waitForTimeout(800);

    await assertInputBarClean(page);
    await expect(page.locator('#mic-orb-wrap')).toHaveClass(/s-frozen/);
    await expect(page.locator('#composer-status-text')).toHaveText('冻结中');
    await expect(page.locator('#input-recovery-slot')).toBeVisible();
    const geom = await assertRecoveryButtonInsideInputBar(page, 'frozen', '解除');
    console.log('04-mobile-frozen-dark geom:', JSON.stringify(geom));

    await page.screenshot({ path: join(evidenceDir, '04-mobile-frozen-dark.png') });
  });
});
