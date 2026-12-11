#!/usr/bin/env node
import { chromium } from '@playwright/test';
import { mkdirSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const args = process.argv.slice(2);
const arg = (n, d) => {
  const i = args.indexOf(n);
  return i >= 0 && args[i + 1] ? args[i + 1] : d;
};
const SHOTS = resolve(arg('--shots', join(REPO, '.stand', 'tmp', 'task-4506-6dc6badf', 'evidence')));
mkdirSync(SHOTS, { recursive: true });

const { bootChat, SID } = await import('./_chat-face-harness.mjs');
const SID_B = 'sess-perm-e2e-b';
const SID_ASK = 'ask-perm-e2e-1';

const results = [];
function record(name, ok, detail = '') {
  results.push({ name, ok, detail });
  if (!ok) console.error(`FAIL [${name}]: ${detail}`);
  else console.log(`PASS [${name}]${detail ? ': ' + detail : ''}`);
}

const serverState = {
  globalSafety: 'confirm-edits',
  sessionSafetyOverrides: {},
  botSafetyDefaults: {},
};

function effectiveSafety(sid) {
  return (
    serverState.sessionSafetyOverrides[sid] ||
    serverState.botSafetyDefaults[sid] ||
    serverState.globalSafety ||
    'confirm-edits'
  );
}

const CONFIG_JSON = JSON.stringify({
  features: {},
  safety: { defaultMode: 'confirm-edits' },
  llm: {
    providers: {
      irical: { models: [{ id: 'deepseek-flash' }, { id: 'deepseek-pro' }] },
    },
    fallback: { preferred: 'irical/deepseek-flash' },
  },
});

async function openSession(browser, { viewport, colorScheme }) {
  const context = await browser.newContext({ viewport, colorScheme });
  const page = await context.newPage();

  await page.route('**/api/**', async (route) => {
    const url = route.request().url();
    const method = route.request().method();
    if (url.endsWith('/api/safety') && method === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ defaultMode: serverState.globalSafety, configured: true, source: 'test' }),
      });
      return;
    }
    if (url.endsWith('/api/safety/mode') && method === 'PUT') {
      const body = JSON.parse(route.request().postData() || '{}');
      serverState.globalSafety = body.mode || 'confirm-edits';
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ ok: true, mode: serverState.globalSafety }),
      });
      return;
    }
    if (url.includes('/api/agents/') && url.endsWith('/model') && method === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          name: 'Nebula',
          mode: 'explicit',
          chain: { preferred: 'irical/deepseek-flash', fallbacks: [] },
          effectiveChain: { preferred: 'irical/deepseek-flash', fallbacks: [] },
          resolvedFrom: 'own-chain',
          settable: true,
          runningCount: 0,
          scheduleRestricted: [],
        }),
      });
      return;
    }
    if (url.endsWith('/api/ask/state') && method === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          bindings: [{ id: SID_ASK, file: 'README.md', name: 'README.md', createdAt: 1, messages: [] }],
          activeId: SID_ASK,
        }),
      });
      return;
    }
    if (url.endsWith('/api/sessions') && method === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          sessions: [
            { id: SID, name: 'Bot Session A', agentName: 'Nebula', sessionKind: 'bot', safetyMode: effectiveSafety(SID) },
            { id: SID_B, name: 'Session B', agentName: 'Nebula', safetyMode: effectiveSafety(SID_B) },
          ],
          activeId: SID,
        }),
      });
      return;
    }
    await route.continue();
  });

  let wsHandle = null;
  await bootChat(page, {
    onWsRoute: (ws) => {
      wsHandle = ws;
    },
  });

  if (wsHandle) {
    const push = (obj) => wsHandle.send(JSON.stringify(obj));
    // Push initial configData & sessionList with bot session kind
    push({ type: 'configData', config: CONFIG_JSON, parsed: JSON.parse(CONFIG_JSON), configured: true, onboarding: 'done', models: [], defaults: {} });
    push({
      type: 'sessionList',
      sessions: [
        { id: SID, name: 'Bot Session A', agentName: 'Nebula', sessionKind: 'bot', safetyMode: effectiveSafety(SID) },
        { id: SID_B, name: 'Session B', agentName: 'Nebula', safetyMode: effectiveSafety(SID_B) },
      ],
      folders: [],
      activeId: SID,
    });
    wsHandle.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'ping') { push({ type: 'pong' }); return; }
      if (msg.type === 'getConfig') {
        push({ type: 'configData', config: CONFIG_JSON, parsed: JSON.parse(CONFIG_JSON), configured: true, onboarding: 'done', models: [], defaults: {} });
      } else if (msg.type === 'getSessions' || msg.type === 'listSessions') {
        push({
          type: 'sessionList',
          sessions: [
            { id: SID, name: 'Bot Session A', agentName: 'Nebula', sessionKind: 'bot', safetyMode: effectiveSafety(SID) },
            { id: SID_B, name: 'Session B', agentName: 'Nebula', safetyMode: effectiveSafety(SID_B) },
          ],
          folders: [],
          activeId: SID,
        });
      } else if (msg.type === 'getModelOptions') {
        const sid = msg.sessionId || SID;
        const ov = serverState.sessionSafetyOverrides[sid] || null;
        const botDef = serverState.botSafetyDefaults[sid] || null;
        push({
          type: 'modelOptions',
          sessionId: sid,
          models: [{ ref: 'irical/deepseek-flash', label: 'deepseek-flash', description: '' }],
          current: 'irical/deepseek-flash',
          sessionOverride: null,
          botDefault: null,
          defaultModel: 'irical/deepseek-flash',
          source: 'follow',
          thinking: { enabled: true, budgetTokens: 8192, effort: 'medium' },
          thinkingOverride: null,
          defaultThinking: { enabled: true, budgetTokens: 8192, effort: 'medium' },
          thinkingSource: 'follow',
          safetyMode: effectiveSafety(sid),
          safetyModeOverride: ov,
          botSafetyDefault: botDef,
          defaultSafetyMode: serverState.globalSafety,
          safetySource: ov ? 'override' : (botDef ? 'bot' : 'follow'),
        });
      } else if (msg.type === 'setSessionSafetyMode') {
        const sid = msg.sessionId || SID;
        if (msg.safetyMode) serverState.sessionSafetyOverrides[sid] = msg.safetyMode;
        else delete serverState.sessionSafetyOverrides[sid];
        push({
          type: 'sessionSafetyModeSet',
          sessionId: sid,
          safetyMode: effectiveSafety(sid),
          safetyModeOverride: serverState.sessionSafetyOverrides[sid] || null,
          source: serverState.sessionSafetyOverrides[sid] ? 'override' : 'follow',
        });
      }
    });
  }

  return {
    page,
    close: async () => {
      await page.close();
      await context.close();
    },
  };
}

const browser = await chromium.launch({ headless: true });

try {
  const { page, close } = await openSession(browser, {
    viewport: { width: 1440, height: 900 },
    colorScheme: 'dark',
  });

  // 1. Verify topbar shield is removed & composer safety chip is present with safe default
  const topbarShield = await page.locator('#bypass-toggle').count();
  record('topbar-shield-removed', topbarShield === 0, `count=${topbarShield}`);

  const chip = page.locator('#composer-safety-chip');
  await chip.waitFor({ state: 'visible', timeout: 5000 });
  const initialMode = await chip.getAttribute('data-mode');
  record('composer-safety-default', initialMode === 'confirm-edits', `mode=${initialMode}`);

  // 2. Open composer shield dropdown & verify solid surface + switch to auto-all
  await chip.click();
  const menu = page.locator('#composer-safety-menu');
  await menu.waitFor({ state: 'visible', timeout: 3000 });
  const menuBg = await menu.evaluate((el) => getComputedStyle(el).backgroundColor);
  record('composer-safety-menu-opaque', menuBg !== 'rgba(0, 0, 0, 0)' && menuBg !== 'transparent', `bg=${menuBg}`);

  // Capture Desktop Dark screenshot with shield menu open
  await page.screenshot({ path: join(SHOTS, 'desktop-dark-composer-shield.png') });

  await menu.locator('button[data-mode="auto-all"]').click();
  await page.waitForFunction(() => document.getElementById('composer-safety-chip')?.getAttribute('data-mode') === 'auto-all');
  record('composer-safety-switch', serverState.sessionSafetyOverrides[SID] === 'auto-all', `override=${serverState.sessionSafetyOverrides[SID]}`);

  // 3. Session isolation: Session B must remain confirm-edits
  const sessBMode = effectiveSafety(SID_B);
  record('session-isolation', sessBMode === 'confirm-edits', `sessA=${effectiveSafety(SID)} sessB=${sessBMode}`);

  // 4. Settings page: global default permission mode + centered info popover
  await page.locator('#settings-btn').click();
  const safetySection = page.locator('#safety-default-section');
  await safetySection.waitFor({ state: 'visible', timeout: 5000 });
  const infoBtn = safetySection.locator('.mp-info-btn');
  await infoBtn.click();
  const infoPop = page.locator('.mp-info-popover');
  await infoPop.waitFor({ state: 'visible', timeout: 3000 });

  // Switch to light theme for desktop-light shot
  await page.evaluate(() => {
    document.documentElement.dataset.theme = 'light';
    document.documentElement.classList.add('light');
  });
  await page.waitForTimeout(200);
  await page.screenshot({ path: join(SHOTS, 'desktop-light-settings-safety.png') });

  // Change global default via Settings picker
  await safetySection.locator('.stand-select-trigger').click();
  await page.locator('.stand-select-menu .stand-select-item', { hasText: /自动编辑|Auto edits/ }).click();
  await page.waitForTimeout(300);
  record('settings-global-default-put', serverState.globalSafety === 'auto-edits', `global=${serverState.globalSafety}`);
  await page.keyboard.press('Escape');
  await page.locator('#settings-close-btn, .settings-close, #modal-close-btn').first().click().catch(() => {});

  // 5. Ask dialog composer shield picker
  await page.evaluate(async () => {
    const mod = await import('/js/composerCapsules.js');
    const host = document.createElement('div');
    host.id = 'ask-e2e-host';
    host.className = 'ask-input';
    host.style.cssText = 'position:fixed;left:24px;bottom:24px;width:460px;z-index:9999;background:var(--ds-surface);padding:12px;border-radius:16px;';
    document.body.appendChild(host);
    mod.mountAskComposerChips(host, () => 'ask-perm-e2e-1');
  });
  const askChip = page.locator('#ask-e2e-host .ask-safety-chip');
  await askChip.waitFor({ state: 'visible', timeout: 3000 });
  await askChip.click();
  const askMenu = page.locator('.composer-safety-menu:visible').last();
  await askMenu.waitFor({ state: 'visible', timeout: 3000 });
  await page.screenshot({ path: join(SHOTS, 'desktop-light-ask-shield.png') });
  await askMenu.locator('button[data-mode="confirm-edits"]').click();
  await page.waitForTimeout(150);
  record('ask-composer-safety-switch', serverState.sessionSafetyOverrides[SID_ASK] === 'confirm-edits', `ask=${serverState.sessionSafetyOverrides[SID_ASK]}`);

  await close();

  // 6. Mobile 390x844 dark mode check + screenshot
  serverState.globalSafety = 'confirm-edits';
  delete serverState.sessionSafetyOverrides[SID];
  const mobile = await openSession(browser, {
    viewport: { width: 390, height: 844 },
    colorScheme: 'dark',
  });
  const mPage = mobile.page;
  await mPage.waitForFunction(() => {
    const g = document.getElementById('nf-boot-gate');
    return !g || getComputedStyle(g).pointerEvents === 'none' || getComputedStyle(g).display === 'none';
  }, { timeout: 10000 }).catch(() => {});
  const firstConv = mPage.locator('#fm-conversations .fm-conv-row').first();
  if (await firstConv.isVisible().catch(() => false)) {
    await firstConv.click();
    await mPage.waitForTimeout(400);
  } else {
    // Fallback: close mobile-page overlay if no conv row rendered yet
    await mPage.evaluate(() => {
      document.querySelectorAll('#mobile-pages .mobile-page.live').forEach((el) => el.classList.remove('live'));
    });
  }
  const mChip = mPage.locator('#composer-safety-chip');
  await mChip.waitFor({ state: 'visible', timeout: 5000 });
  const overflow = await mPage.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  record('mobile-no-overflow', !overflow, `overflow=${overflow}`);
  await mChip.click();
  await mPage.locator('#composer-safety-menu').waitFor({ state: 'visible', timeout: 3000 });
  await mPage.screenshot({ path: join(SHOTS, 'mobile-dark-composer-shield.png') });
  await mobile.close();
} finally {
  await browser.close();
}

const failed = results.filter((r) => !r.ok);
console.log(`\nE2E Summary: ${results.length - failed.length}/${results.length} passed.`);
if (failed.length > 0) process.exit(1);
