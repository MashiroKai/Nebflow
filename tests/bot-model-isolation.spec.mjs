#!/usr/bin/env node
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, createSession, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const args = process.argv.slice(2);
const arg = (n, d) => {
  const i = args.indexOf(n);
  return i >= 0 && args[i + 1] ? args[i + 1] : d;
};
const SHOTS = resolve(arg('--shots', join(REPO, '.stand', 'tmp', 'bot-model-isolation-20261207', 'evidence', 'playwright')));
mkdirSync(SHOTS, { recursive: true });

let checks = 0;
const results = [];
function ok(name, cond, detail = '') {
  results.push({ name, pass: !!cond, detail });
  if (!cond) {
    console.error(`FAIL ${name}${detail ? ' :: ' + detail : ''}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];
const MODELS = [
  { ref: 'provA/model-x', label: 'Provider A / model-x', description: 'Model X' },
  { ref: 'provA/model-z', label: 'Provider A / model-z', description: 'Model Z' },
  { ref: 'provB/model-y', label: 'Provider B / model-y', description: 'Model Y' },
];
const OPEN_CONFIG = {
  features: { friends: true, bot: true },
  llm: {
    fallback: { preferred: 'provA/model-x' },
    providers: {
      provA: { models: [{ id: 'model-x' }, { id: 'model-z' }] },
      provB: { models: [{ id: 'model-y' }] },
    },
  },
};

// Persistent backend state across page reloads
const sessionModelStore = {};
const botStore = [
  {
    id: 'bot-a',
    name: 'Bot Alpha',
    avatar: { color: '#6366f1', pattern: BOT_PATTERN },
    intro: 'Alpha assistant',
    plugins: [],
    modelRef: null,
    sessionId: 'bot-sess-a',
    createdAt: 1764600000000,
    updatedAt: 1764600000000,
  },
  {
    id: 'bot-b',
    name: 'Bot Beta',
    avatar: { color: '#10b981', pattern: BOT_PATTERN },
    intro: 'Beta assistant',
    plugins: [],
    modelRef: null,
    sessionId: 'bot-sess-b',
    createdAt: 1764600001000,
    updatedAt: 1764600001000,
  },
];

const API_STUBS = {
  '/api/neblink/status': { body: { loggedIn: false, relay: { available: false }, device: null, peers: [] } },
  '/api/models': { body: { models: MODELS } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
};

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);

function findBotBySessionId(sid) {
  return botStore.find((b) => b.sessionId === sid) || null;
}

async function attachRoutesAndWs(s) {
  await s.page.exposeFunction('__testWsDispatch', (raw) => {
    let msg;
    try { msg = JSON.parse(raw); } catch { return null; }
    if (!msg || !msg.type) return null;
    if (msg.type === 'getModelOptions') {
      const bot = findBotBySessionId(msg.sessionId);
      const sessionOverride = sessionModelStore[msg.sessionId] || null;
      const botDefault = bot ? (bot.modelRef || null) : null;
      const defaultModel = 'provA/model-x';
      const current = sessionOverride || botDefault || defaultModel;
      return {
        type: 'modelOptions',
        sessionId: msg.sessionId,
        models: MODELS,
        defaultModel,
        botDefault,
        sessionOverride,
        current,
        source: sessionOverride ? 'override' : (botDefault ? 'bot' : 'default'),
      };
    }
    if (msg.type === 'setSessionModel') {
      const ref = msg.modelRef ? String(msg.modelRef).trim() : null;
      if (ref && ref !== 'default') {
        sessionModelStore[msg.sessionId] = ref;
      } else {
        delete sessionModelStore[msg.sessionId];
      }
      return {
        type: 'sessionModelSet',
        sessionId: msg.sessionId,
        modelRef: ref || 'default',
      };
    }
    return null;
  });

  await s.page.route('**/api/bots', async (route) => {
    if (route.request().method() === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bots: botStore }),
      });
      return;
    }
    await route.continue();
  });

  await s.page.route('**/api/bots/*', async (route) => {
    const req = route.request();
    const url = req.url();
    if (req.method() === 'PUT' && !url.endsWith('/profile')) {
      const id = url.split('/api/bots/')[1]?.split('?')[0];
      const body = req.postDataJSON();
      const idx = botStore.findIndex((b) => b.id === id);
      if (idx >= 0) {
        botStore[idx] = {
          ...botStore[idx],
          ...(body.name !== undefined ? { name: body.name } : {}),
          ...(body.avatar !== undefined ? { avatar: body.avatar } : {}),
          ...(body.intro !== undefined ? { intro: body.intro } : {}),
          ...(body.plugins !== undefined ? { plugins: body.plugins } : {}),
          ...(Object.prototype.hasOwnProperty.call(body, 'modelRef') ? { modelRef: body.modelRef || null } : {}),
          updatedAt: Date.now(),
        };
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ bot: botStore[idx] }),
        });
        return;
      }
    }
    await route.continue();
  });
}

function makeWsHandler() {
  return (msg, ws) => {
    if (!msg || !msg.type) return false;
    if (msg.type === 'getModelOptions') {
      const bot = findBotBySessionId(msg.sessionId);
      const sessionOverride = sessionModelStore[msg.sessionId] || null;
      const botDefault = bot ? (bot.modelRef || null) : null;
      const defaultModel = 'provA/model-x';
      const current = sessionOverride || botDefault || defaultModel;
      ws.send(JSON.stringify({
        type: 'modelOptions',
        sessionId: msg.sessionId,
        models: MODELS,
        defaultModel,
        botDefault,
        sessionOverride,
        current,
        source: sessionOverride ? 'override' : (botDefault ? 'bot' : 'default'),
      }));
      return true;
    }
    if (msg.type === 'setSessionModel') {
      const ref = msg.modelRef ? String(msg.modelRef).trim() : null;
      if (ref && ref !== 'default') {
        sessionModelStore[msg.sessionId] = ref;
      } else {
        delete sessionModelStore[msg.sessionId];
      }
      ws.send(JSON.stringify({
        type: 'sessionModelSet',
        sessionId: msg.sessionId,
        modelRef: ref || 'default',
      }));
      return true;
    }
    return false;
  };
}

async function hookWsMock(page) {
  await page.evaluate(() => {
    const origSend = window.__wsMock.send.bind(window.__wsMock);
    window.__wsMock.send = async (raw) => {
      origSend(raw);
      const reply = await window.__testWsDispatch(raw);
      if (reply && window.__wsMock.onmessage) {
        window.__wsMock.onmessage({ data: JSON.stringify(reply) });
      }
    };
  });
}

async function ensureContactsOpen(page) {
  const visible = await page.locator('.fm-bot-row').first().isVisible().catch(() => false);
  if (!visible) {
    await page.click('#contacts-btn');
    await page.waitForSelector('.fm-bot-row', { timeout: 8000 });
  }
}

async function openBotFromContacts(page, botId) {
  await ensureContactsOpen(page);
  await page.waitForSelector(`.fm-bot-row[data-bot-id="${botId}"]`, { timeout: 8000 });
  await page.click(`.fm-bot-row[data-bot-id="${botId}"]`);
  await settle(page, 250);
}

async function chooseModelInComposer(page, provider, modelName) {
  await page.click('#composer-model-chip');
  await page.waitForSelector('#composer-model-menu:not([hidden])', { timeout: 5000 });
  await page.locator('#composer-model-menu .composer-model-item', { hasText: provider }).click();
  await page.locator('#composer-model-menu .composer-model-item', { hasText: modelName }).click();
  await settle(page, 250);
}

async function chipText(page) {
  return (await page.locator('#composer-model-chip').textContent() || '').trim();
}

try {
  const s = await createSession(browser, {
    width: 1440,
    height: 900,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
    onWsMessage: makeWsHandler(),
  });
  await attachRoutesAndWs(s);

  const bootSessions = [
    { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
    { id: 'bot-sess-a', name: 'Bot Alpha', sessionKind: 'bot' },
    { id: 'bot-sess-b', name: 'Bot Beta', sessionKind: 'bot' },
  ];

  await s.boot({
    sessionId: 'main-1',
    sessions: bootSessions,
    config: OPEN_CONFIG,
    messages: [],
  });
  await hookWsMock(s.page);

  // 1. Open Bot A -> global default (model-x)
  await openBotFromContacts(s.page, 'bot-a');
  const a0 = await chipText(s.page);
  ok('B1 Bot A starts with default model chip (model-x)', a0 === 'model-x', a0);

  // 2. Select provB/model-y in Bot A composer
  await chooseModelInComposer(s.page, 'provB', 'model-y');
  const a1 = await chipText(s.page);
  ok('B2 Bot A composer chip updates to model-y', a1 === 'model-y', a1);
  ok('B3 Session override persisted & Bot profiles untouched', sessionModelStore['bot-sess-a'] === 'provB/model-y' && botStore[0].modelRef === null && botStore[1].modelRef === null);

  // 3. Open Bot A Edit Modal -> verify select is still '' (session override does not pollute Bot profile)
  await ensureContactsOpen(s.page);
  await s.page.waitForSelector('.fm-bot-row[data-bot-id="bot-a"] .fm-row-action-btn', { timeout: 5000 });
  await s.page.click('.fm-bot-row[data-bot-id="bot-a"] .fm-row-action-btn');
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 5000 });
  await s.page.locator('.bot-profile-modal button', { hasText: '项目与模型' }).click();
  await s.page.waitForSelector('.bot-edit-modal select.bot-select', { timeout: 5000 });
  const modalValA = await s.page.locator('.bot-edit-modal select.bot-select').inputValue();
  ok('B4 Bot A Edit Modal remains unpolluted ("")', modalValA === '', modalValA);
  await s.page.locator('.bot-edit-modal button', { hasText: '取消' }).click();

  // 4. Switch to Bot B -> shows global default model-x, NOT model-y
  await openBotFromContacts(s.page, 'bot-b');
  const b0 = await chipText(s.page);
  ok('B5 Bot B shows default model chip (no leak from Bot A)', b0 === 'model-x', b0);

  // 5. Select provA/model-z in Bot B composer
  await chooseModelInComposer(s.page, 'provA', 'model-z');
  const b1 = await chipText(s.page);
  ok('B6 Bot B composer chip updates to model-z', b1 === 'model-z', b1);
  ok('B7 Session B=provA/model-z while Session A remains provB/model-y', sessionModelStore['bot-sess-b'] === 'provA/model-z' && sessionModelStore['bot-sess-a'] === 'provB/model-y');

  // 6. Switch back to Bot A -> shows model-y
  await openBotFromContacts(s.page, 'bot-a');
  const a2 = await chipText(s.page);
  ok('B8 Switching back to Bot A immediately shows model-y', a2 === 'model-y', a2);

  // 7. Edit Bot A modal -> change model to provA/model-z -> save -> Bot A profile updated, session override still wins
  await ensureContactsOpen(s.page);
  await s.page.waitForSelector('.fm-bot-row[data-bot-id="bot-a"] .fm-row-action-btn', { timeout: 5000 });
  await s.page.click('.fm-bot-row[data-bot-id="bot-a"] .fm-row-action-btn');
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 5000 });
  await s.page.locator('.bot-profile-modal button', { hasText: '项目与模型' }).click();
  await s.page.waitForSelector('.bot-edit-modal select.bot-select', { timeout: 5000 });
  await s.page.locator('.bot-edit-modal select.bot-select').selectOption('provA/model-z');
  await s.page.locator('.bot-edit-modal button', { hasText: '保存修改' }).click();
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 5000 });
  await s.page.locator('.bot-profile-modal button', { hasText: '关闭' }).click();
  await settle(s.page, 250);
  const a3 = await chipText(s.page);
  ok('B9 Bot A session override (model-y) takes precedence over Bot profile (model-z)', a3 === 'model-y' && botStore[0].modelRef === 'provA/model-z', a3);

  // 8. Reload page -> Bot A still shows model-y, Bot B still shows model-z
  const s2 = await createSession(browser, {
    width: 1440,
    height: 900,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
    onWsMessage: makeWsHandler(),
  });
  await attachRoutesAndWs(s2);
  await s2.boot({
    sessionId: 'main-1',
    sessions: bootSessions.map((bs) => ({ ...bs, modelRef: sessionModelStore[bs.id] || null })),
    config: OPEN_CONFIG,
    messages: [],
  });
  await hookWsMock(s2.page);

  await openBotFromContacts(s2.page, 'bot-a');
  const aAfterReload = await chipText(s2.page);
  ok('B10 After reload, Bot A still shows model-y', aAfterReload === 'model-y', aAfterReload);

  await openBotFromContacts(s2.page, 'bot-b');
  const bAfterReload = await chipText(s2.page);
  ok('B11 After reload, Bot B still shows model-z', bAfterReload === 'model-z', bAfterReload);

  writeFileSync(join(SHOTS, 'readings.json'), JSON.stringify({ checks, results }, null, 2));
  console.log(`\nALL ${checks} CHECKS PASSED`);
} finally {
  await browser.close();
}
