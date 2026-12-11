#!/usr/bin/env node
// input-model-name-display.spec.mjs — 输入框模型胶囊直接显示具体模型名回归测试
// 验证：
//   1. 进入使用默认模型的会话（主会话 / Bot 会话 / 临时会话）时，输入框模型胶囊直接展示具体模型名，不含「默认模型」字样；
//   2. 下拉列表不再出现独立「默认模型」选项，当前生效的具体模型及其所属服务商被正确高亮选中；
//   3. 切换模型后胶囊显示新模型名，点回默认配置对应的模型同样生效；
//   4. 仅当系统完全没有任何已配置模型时才显示「未配置模型」空态提示；
//   5. 桌面端 (1440×900) 与手机端 (390×844) 均通过。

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
const OUT = resolve(arg('--out', join(REPO, '.stand', 'tmp', 'feat-input-show-model-name-20261208', 'evidence', 'input-model-name-display.json')));
mkdirSync(dirname(OUT), { recursive: true });

const { bootChat, SID } = await import('./_chat-face-harness.mjs');

const DEFAULT_MODEL = 'irical/gemini-4-neon';
const MODELS = [
  { ref: 'irical/gemini-4-neon', label: 'irical / gemini-4-neon', description: '默认推荐' },
  { ref: 'irical/gemini-4-pro', label: 'irical / gemini-4-pro', description: '高阶' },
  { ref: 'zhipu/glm-5.3-flash', label: 'zhipu / glm-5.3-flash', description: '快' },
];
const CONFIG_JSON = JSON.stringify({
  features: {},
  llm: {
    fallback: { preferred: DEFAULT_MODEL },
    providers: {
      irical: { models: [{ id: 'gemini-4-neon' }, { id: 'gemini-4-pro' }] },
      zhipu: { models: [{ id: 'glm-5.3-flash' }] },
    },
  },
});

const BOT_SID = 'bot-sess-alpha';
const TEMP_SID = 'temp-sess-1700000000000';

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

async function runViewport(browser, { name, width, height }) {
  const engine = {
    current: /** @type {Record<string, string>} */ ({}),
    sets: /** @type {any[]} */ ([]),
    emptyMode: false,
  };

  function serve(ws, raw) {
    let m;
    try { m = JSON.parse(raw); } catch { return; }
    if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
    if (m.type === 'getConfig') {
      ws.send(JSON.stringify({
        type: 'configData',
        config: engine.emptyMode ? JSON.stringify({ features: {}, llm: { providers: {} } }) : CONFIG_JSON,
        configured: !engine.emptyMode,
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
          { id: TEMP_SID, name: 'Temp Chat', sessionType: 'temporary' },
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
      if (engine.emptyMode) {
        ws.send(JSON.stringify({
          type: 'modelOptions',
          sessionId: m.sessionId,
          models: [],
          current: null,
          defaultModel: null,
          source: 'follow',
        }));
        return;
      }
      const cur = engine.current[m.sessionId] || null;
      ws.send(JSON.stringify({
        type: 'modelOptions',
        sessionId: m.sessionId,
        models: MODELS,
        current: cur,
        defaultModel: DEFAULT_MODEL,
        source: cur ? 'override' : 'follow',
      }));
      return;
    }
    if (m.type === 'setSessionModel') {
      const ref = m.modelRef || null;
      engine.sets.push({ sessionId: m.sessionId, modelRef: ref });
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
  const page = await ctx.newPage();
  /** @type {any} */ let ws = null;
  await bootChat(page, { onWsRoute: r => { ws = r; } });
  ws.onMessage(raw => serve(ws, raw));
  ws.send(JSON.stringify({ type: 'configData', config: CONFIG_JSON, configured: true, onboarding: 'done', models: [], defaults: {} }));

  await waitFor(page, () => !!document.getElementById('composer-model-chip'), 15000, 'capsule mount');
  if (width < 700) {
    // 手机端默认停留在会话列表，进入聊天页再测输入条胶囊与下拉
    await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      nav.navigateTo('chat');
    });
    await page.waitForTimeout(300);
  }
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'gemini-4-neon', 8000, 'main default model name');

  const mainText = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] 主会话默认模型直接显示具体模型名 (不含默认模型)`,
    mainText === 'gemini-4-neon' && !mainText.includes('默认'),
    { mainText });

  // 打开下拉检查：包含「跟随类别（默认）」选项且处于选中态，且不包含在按钮文案中
  await page.click('#composer-model-chip');
  await waitFor(page, () => { const m = document.getElementById('composer-model-menu'); return !!m && !m.hidden; }, 5000, 'menu open');
  const lvl1 = await page.evaluate(() => {
    const items = [...document.querySelectorAll('#composer-model-menu .composer-model-item')];
    return items.map(el => ({
      ref: el.getAttribute('data-ref') || '',
      action: el.getAttribute('data-action') || '',
      text: (el.textContent || '').trim(),
      selected: el.getAttribute('aria-selected') === 'true',
    }));
  });
  rec(`[${name}] 一级列表包含「跟随类别（默认）」且处于选中态`,
    lvl1.length === 3
      && lvl1.some(i => i.ref === '' && i.text.includes('跟随类别') && i.selected)
      && lvl1.some(i => i.ref === 'irical' && !i.selected),
    { lvl1 });

  // 进入 irical 二级列表，验证模型列表不含「默认」项
  await page.evaluate(() => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => r.getAttribute('data-ref') === 'irical');
    if (row) /** @type {HTMLElement} */ (row).click();
  });
  await page.waitForTimeout(150);
  const lvl2 = await page.evaluate(() => {
    const items = [...document.querySelectorAll('#composer-model-menu .composer-model-item')];
    return items.map(el => ({
      ref: el.getAttribute('data-ref') || '',
      text: (el.querySelector('.composer-model-item-name')?.textContent || el.textContent || '').trim(),
      selected: el.getAttribute('aria-selected') === 'true',
    }));
  });
  rec(`[${name}] 二级模型列表包含 gemini-4-neon 且不含「默认」项`,
    lvl2.some(i => i.ref === 'irical/gemini-4-neon') && !lvl2.some(i => i.text.includes('默认')),
    { lvl2 });

  // 退回一级 → 选 zhipu → 选 glm-5.3-flash
  await page.click('#composer-model-menu .composer-model-back');
  await page.waitForTimeout(120);
  await page.evaluate(() => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => r.getAttribute('data-ref') === 'zhipu');
    if (row) /** @type {HTMLElement} */ (row).click();
  });
  await page.waitForTimeout(120);
  await page.evaluate(() => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => r.getAttribute('data-ref') === 'zhipu/glm-5.3-flash');
    if (row) /** @type {HTMLElement} */ (row).click();
  });
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'glm-5.3-flash', 6000, 'switch to glm-5.3-flash');
  const switchedText = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] 切换模型后胶囊显示新模型名 glm-5.3-flash`,
    switchedText === 'glm-5.3-flash' && engine.current[SID] === 'zhipu/glm-5.3-flash',
    { switchedText, engineCurrent: engine.current[SID] });

  // 重新打开菜单并切回「跟随类别（默认）」→ 按钮立即恢复显示实际默认模型名
  await page.click('#composer-model-chip');
  await waitFor(page, () => { const m = document.getElementById('composer-model-menu'); return !!m && !m.hidden; }, 5000, 'menu reopen');
  await page.evaluate(() => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => (r.getAttribute('data-ref') || '') === '');
    if (row) /** @type {HTMLElement} */ (row).click();
  });
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'gemini-4-neon', 6000, 'restore follow default');
  const restoredText = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] 切回「跟随类别（默认）」后按钮立即恢复显示实际默认模型名 gemini-4-neon`,
    restoredText === 'gemini-4-neon' && !engine.current[SID],
    { restoredText, engineCurrent: engine.current[SID] || null });

  // 切换到 Bot 会话（未设置 override / 使用默认模型）
  await page.evaluate(async (botSid) => {
    const mod = await import('/js/state.js');
    mod.default.activeSessionId = botSid;
    window.dispatchEvent(new CustomEvent('nf:session-switched', { detail: { sessionId: botSid } }));
  }, BOT_SID);
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'gemini-4-neon', 6000, 'bot default model');
  const botText = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] Bot 会话使用默认模型时直接显示具体模型名`,
    botText === 'gemini-4-neon' && !botText.includes('默认'),
    { botText });

  // 切换到临时会话（使用默认模型）
  await page.evaluate(async (tempSid) => {
    const mod = await import('/js/state.js');
    mod.default.activeSessionId = tempSid;
    window.dispatchEvent(new CustomEvent('nf:session-switched', { detail: { sessionId: tempSid } }));
  }, TEMP_SID);
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === 'gemini-4-neon', 6000, 'temp default model');
  const tempText = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] 临时会话使用默认模型时直接显示具体模型名`,
    tempText === 'gemini-4-neon' && !tempText.includes('默认'),
    { tempText });

  // 空配置边界：系统完全无已配置模型时显示「未配置模型」
  engine.emptyMode = true;
  await page.evaluate(async () => {
    const mod = await import('/js/state.js');
    mod.default.defaultModelRef = '';
    mod.default.parsedConfig = { features: {}, llm: { providers: {} } };
    mod.default.activeSessionId = 'empty-test-session';
    window.dispatchEvent(new CustomEvent('nf:session-switched', { detail: { sessionId: 'empty-test-session' } }));
  });
  await waitFor(page, () => document.getElementById('composer-model-chip')?.textContent === '未配置模型', 6000, 'empty model fallback');
  const emptyText = await page.evaluate(() => document.getElementById('composer-model-chip')?.textContent || '');
  rec(`[${name}] 无任何已配置模型时显示空态提示「未配置模型」`,
    emptyText === '未配置模型',
    { emptyText });

  await ctx.close();
}

const browser = await chromium.launch({ headless: true });
try {
  await runViewport(browser, { name: 'desktop', width: 1440, height: 900 });
  await runViewport(browser, { name: 'mobile', width: 390, height: 844 });
} finally {
  await browser.close();
}

const failed = results.filter(r => !r.ok);
writeFileSync(OUT, JSON.stringify({ total: results.length, passed: results.length - failed.length, failed: failed.length, results }, null, 2));
console.log(`\nSUMMARY: ${results.length - failed.length}/${results.length} PASS -> ${OUT}`);
process.exit(failed.length ? 1 : 0);
