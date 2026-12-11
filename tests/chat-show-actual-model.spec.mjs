#!/usr/bin/env node
// chat-show-actual-model.spec.mjs — 「跟随类别（默认）」选项与实际生效模型展示 E2E 回归 + 四象限实拍
import { chromium } from '@playwright/test';
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const args = process.argv.slice(2);
const arg = (n, d) => {
  const i = args.indexOf(n);
  return i >= 0 && args[i + 1] ? args[i + 1] : d;
};
const EVIDENCE_DIR = resolve(arg('--evidence-dir', join(REPO, '.stand', 'tmp', 'task-chat-show-actual-model-20261211', 'evidence')));
const OUT = resolve(arg('--out', join(EVIDENCE_DIR, 'chat-show-actual-model.json')));
mkdirSync(EVIDENCE_DIR, { recursive: true });
mkdirSync(dirname(OUT), { recursive: true });

const { bootChat, SID } = await import('./_chat-face-harness.mjs');

const DEFAULT_MODEL = 'irical/gemini-4-neon';
const ALT_DEFAULT_MODEL = 'irical/gemini-4-pro';
const BOT_MODEL = 'anthropic/claude-sonnet-4-6';
const MODELS = [
  { ref: 'irical/gemini-4-neon', label: 'irical / gemini-4-neon', description: 'Default' },
  { ref: 'irical/gemini-4-pro', label: 'irical / gemini-4-pro', description: 'Pro' },
  { ref: 'anthropic/claude-sonnet-4-6', label: 'anthropic / claude-sonnet-4-6', description: 'Sonnet' },
  { ref: 'zhipu/glm-5.3-flash', label: 'zhipu / glm-5.3-flash', description: 'Fast' },
];
const CONFIG_JSON = (def = DEFAULT_MODEL) => JSON.stringify({
  features: {},
  llm: {
    fallback: { preferred: def },
    providers: {
      irical: { models: [{ id: 'gemini-4-neon' }, { id: 'gemini-4-pro' }] },
      anthropic: { models: [{ id: 'claude-sonnet-4-6' }] },
      zhipu: { models: [{ id: 'glm-5.3-flash' }] },
    },
  },
});

const BOT_SID = 'bot-sess-alpha';
const results = [];
const rec = (name, ok, detail) => {
  results.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name} :: ${JSON.stringify(detail)}`);
};

async function waitFor(page, fn, ms = 8000, label = 'condition') {
  const t0 = Date.now();
  for (;;) {
    if (await page.evaluate(fn)) return true;
    if (Date.now() - t0 > ms) throw new Error(`timeout waiting for ${label}`);
    await page.waitForTimeout(80);
  }
}

async function runQuadrant(browser, { name, width, height, theme, lang = 'zh-CN', captureShots = true }) {
  const engine = {
    current: /** @type {Record<string, string>} */ ({}),
    defaultModel: DEFAULT_MODEL,
  };

  function serve(ws, raw) {
    let m;
    try { m = JSON.parse(raw); } catch { return; }
    if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
    if (m.type === 'getConfig') {
      ws.send(JSON.stringify({
        type: 'configData',
        config: CONFIG_JSON(engine.defaultModel),
        configured: true,
        onboarding: 'done',
        models: [],
        defaults: {},
      }));
      return;
    }
    if (m.type === 'getSessions' || m.type === 'listSessions') {
      ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [
          { id: SID, name: 'root', agentName: 'Nebula' },
          { id: BOT_SID, name: 'Alpha Bot', sessionType: 'bot', botId: 'alpha' },
        ],
        folders: [],
        activeId: SID,
      }));
      return;
    }
    if (m.type === 'getHistory') {
      ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0, total: 0 }));
      return;
    }
    if (m.type === 'getModelOptions') {
      const cur = engine.current[m.sessionId] || null;
      const botDef = m.sessionId === BOT_SID ? BOT_MODEL : null;
      ws.send(JSON.stringify({
        type: 'modelOptions',
        sessionId: m.sessionId,
        models: MODELS,
        current: cur || botDef,
        sessionOverride: cur,
        botDefault: botDef,
        defaultModel: engine.defaultModel,
        source: cur ? 'override' : (botDef ? 'bot' : 'follow'),
      }));
      return;
    }
    if (m.type === 'setSessionModel') {
      const ref = m.modelRef || null;
      if (ref) engine.current[m.sessionId] = ref;
      else delete engine.current[m.sessionId];
      ws.send(JSON.stringify({
        type: 'sessionModelSet',
        sessionId: m.sessionId,
        modelRef: ref || 'default',
      }));
    }
  }

  const ctx = await browser.newContext({ viewport: { width, height }, hasTouch: width < 700 });
  await ctx.addInitScript(({ th, ln }) => {
    localStorage.setItem('nebflow:theme', th);
    localStorage.setItem('nebflow:lang', ln);
  }, { th: theme, ln: lang });

  const page = await ctx.newPage();
  /** @type {any} */ let ws = null;
  await bootChat(page, { onWsRoute: r => { ws = r; } });
  ws.onMessage(raw => serve(ws, raw));

  await page.evaluate(async ({ th, ln }) => {
    document.documentElement.setAttribute('data-theme', th);
    if (th === 'dark') document.documentElement.classList.add('dark');
    else document.documentElement.classList.remove('dark');
    const i18n = await import('/js/i18n.js');
    if (i18n.setLocale) await i18n.setLocale(ln);
    else if (i18n.setLang) await i18n.setLang(ln);
  }, { th: theme, ln: lang });

  ws.send(JSON.stringify({ type: 'configData', config: CONFIG_JSON(engine.defaultModel), configured: true, onboarding: 'done', models: [], defaults: {} }));

  await waitFor(page, () => !!document.getElementById('composer-model-chip'), 15000, 'capsule mount');
  if (width < 700) {
    await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      nav.navigateTo('chat');
    });
    await page.waitForTimeout(300);
  }
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'gemini-4-neon', 8000, 'actual model displayed');

  // 1. Collapsed state: button displays actual effective model name, never "跟随类别" / "Follow"
  const collapsedText = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] 收起态按钮显示实际模型名`,
    collapsedText === 'gemini-4-neon' && !collapsedText.includes('跟随类别') && !collapsedText.toLowerCase().includes('follow'),
    { collapsedText });

  if (captureShots) {
    await page.screenshot({ path: join(EVIDENCE_DIR, `${name}-collapsed.png`) });
  }

  // 2. Expanded state: dropdown contains Follow category (default) and is selected
  await page.click('#composer-model-chip');
  await waitFor(page, () => { const m = document.getElementById('composer-model-menu'); return !!m && !m.hidden; }, 5000, 'menu open');
  await page.waitForTimeout(120);

  const followCheck = await page.evaluate(() => {
    const items = [...document.querySelectorAll('#composer-model-menu .composer-model-item')];
    const follow = items.find(el => (el.getAttribute('data-ref') || '') === '');
    return {
      count: items.length,
      followExists: !!follow,
      followName: follow?.querySelector('.composer-model-item-name')?.textContent?.trim() || '',
      followSub: follow?.querySelector('.composer-model-item-sub')?.textContent?.trim() || '',
      followSelected: follow?.getAttribute('aria-selected') === 'true',
    };
  });
  const expectedFollowWord = lang === 'en' ? 'Follow' : '跟随类别';
  rec(`[${name}] 展开菜单包含「跟随类别（默认）」且处于选中态`,
    followCheck.followExists && followCheck.followName.includes(expectedFollowWord) && followCheck.followSelected && followCheck.followSub === 'gemini-4-neon',
    followCheck);

  if (captureShots) {
    await page.screenshot({ path: join(EVIDENCE_DIR, `${name}-expanded.png`) });
  }

  // 3. Switch to explicit model -> button updates; then switch back to Follow -> button immediately restores default model
  await page.evaluate(() => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => r.getAttribute('data-ref') === 'zhipu');
    if (row) /** @type {HTMLElement} */ (row).click();
  });
  await page.waitForTimeout(100);
  await page.evaluate(() => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => r.getAttribute('data-ref') === 'zhipu/glm-5.3-flash');
    if (row) /** @type {HTMLElement} */ (row).click();
  });
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'glm-5.3-flash', 6000, 'explicit model');

  await page.click('#composer-model-chip');
  await waitFor(page, () => { const m = document.getElementById('composer-model-menu'); return !!m && !m.hidden; }, 5000, 'reopen menu');
  await page.evaluate(() => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => (r.getAttribute('data-ref') || '') === '');
    if (row) /** @type {HTMLElement} */ (row).click();
  });
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'gemini-4-neon', 6000, 'restored default model');
  const restored = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] 切显式模型再切回「跟随类别（默认）」立即恢复实际默认模型`,
    restored === 'gemini-4-neon' && !engine.current[SID],
    { restored });

  // 4. Global default switch updates chip in real time
  engine.defaultModel = ALT_DEFAULT_MODEL;
  ws.send(JSON.stringify({
    type: 'modelOptions',
    sessionId: SID,
    models: MODELS,
    current: null,
    sessionOverride: null,
    defaultModel: ALT_DEFAULT_MODEL,
    source: 'follow',
  }));
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'gemini-4-pro', 6000, 'global default updated');
  const updatedGlobal = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] 全局默认模型切换后胶囊实时更新为 gemini-4-pro`,
    updatedGlobal === 'gemini-4-pro',
    { updatedGlobal });

  // 5. Bot session displays Bot's actual model when following Bot default
  await page.evaluate(async (botSid) => {
    const mod = await import('/js/state.js');
    mod.default.activeSessionId = botSid;
    window.dispatchEvent(new CustomEvent('nf:session-switched', { detail: { sessionId: botSid } }));
  }, BOT_SID);
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'claude-sonnet-4-6', 6000, 'bot default model');
  const botText = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] Bot 会话显示实际生效模型 claude-sonnet-4-6`,
    botText === 'claude-sonnet-4-6',
    { botText });

  // 6. bgAgentPopup: even if /api/agents/:name/model returns empty, chip displays actual model (never "跟随类别（默认）")
  await page.route('**/api/agents/**', route => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify({ agent: 'Nebula', current: '', preferred: '' }),
  }));
  await page.evaluate(async () => {
    const bg = await import('/js/bgAgentPopup.js');
    bg.openStepPopup('step-test-1', 'Nebula', 'Test Delegate');
  });
  await waitFor(page, () => !!document.getElementById('bgagent-model-chip'), 5000, 'bgagent model chip');
  await page.waitForTimeout(150);
  const bgChipText = await page.evaluate(() => document.getElementById('bgagent-model-chip')?.textContent || '');
  rec(`[${name}] 后台智能体弹窗模型胶囊显示实际模型而非「跟随类别（默认）」`,
    bgChipText === 'gemini-4-pro' && !bgChipText.includes('跟随类别') && !bgChipText.toLowerCase().includes('follow'),
    { bgChipText });
  await page.evaluate(async () => {
    const bg = await import('/js/bgAgentPopup.js');
    bg.closeStepPopup();
  });

  await ctx.close();
}

const browser = await chromium.launch({ headless: true });
try {
  await runQuadrant(browser, { name: 'desktop-light', width: 1440, height: 900, theme: 'light', lang: 'zh-CN', captureShots: true });
  await runQuadrant(browser, { name: 'desktop-dark', width: 1440, height: 900, theme: 'dark', lang: 'zh-CN', captureShots: true });
  await runQuadrant(browser, { name: 'mobile-light', width: 390, height: 844, theme: 'light', lang: 'zh-CN', captureShots: true });
  await runQuadrant(browser, { name: 'mobile-dark', width: 390, height: 844, theme: 'dark', lang: 'zh-CN', captureShots: true });
  await runQuadrant(browser, { name: 'desktop-en', width: 1440, height: 900, theme: 'light', lang: 'en', captureShots: false });
} finally {
  await browser.close();
}

const failed = results.filter(r => !r.ok);
writeFileSync(OUT, JSON.stringify({ total: results.length, passed: results.length - failed.length, failed: failed.length, results }, null, 2));
console.log(`\nSUMMARY: ${results.length - failed.length}/${results.length} PASS -> ${OUT}`);
process.exit(failed.length ? 1 : 0);
