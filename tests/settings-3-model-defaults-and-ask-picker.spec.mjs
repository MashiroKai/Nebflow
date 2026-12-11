#!/usr/bin/env node
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = process.argv[2]
  || resolve('D:/stand/stand/.stand/tmp/settings-3-model-defaults-and-ask-picker-20261210/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MOCK_CONFIG = {
  llm: {
    providers: {
      anthropic: {
        baseUrl: 'https://api.anthropic.com/v1/',
        protocol: 'anthropic',
        apiKey: '***',
        models: [
          { id: 'claude-sonnet-4', contextWindow: 200000 },
          { id: 'claude-haiku-4', contextWindow: 200000 },
        ],
        unavailableWindows: [{ from: '01:00', to: '02:00' }],
        maxConcurrentActors: 3,
      },
    },
    fallback: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
  },
  thinking: { enabled: true, effort: 'medium', budgetTokens: 8192 },
};

const MOCK_BOT = {
  id: 'bot-demo-1',
  name: 'Stand Helper',
  intro: 'Demo bot',
  plugins: [],
  modelRef: 'anthropic/claude-sonnet-4',
  subagentModelRef: '',
  sessionId: 'bot-sess-demo-1',
  projectIds: ['stand'],
  isDefault: false,
};

function buildApiStubs(captured) {
  return {
    '/api/config': { body: MOCK_CONFIG },
    '/api/config/imagegen': { body: { providers: {} } },
    '/api/models': {
      body: {
        models: [
          { ref: 'anthropic/claude-sonnet-4', provider: 'anthropic', label: 'claude-sonnet-4' },
          { ref: 'anthropic/claude-haiku-4', provider: 'anthropic', label: 'claude-haiku-4' },
        ],
      },
    },
    '/api/projects': {
      body: { projects: [{ name: 'stand', workspace: 'D:\\stand\\stand', mounted: true }], unmounted: [] },
    },
    '/api/plugins': { body: { plugins: [] } },
    '/api/bots': { body: { bots: [MOCK_BOT] } },
    '/api/agents/bot-default/model': {
      body: {
        mode: 'explicit',
        chain: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
        effectiveChain: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
        runningCount: 0,
        settable: true,
      },
    },
    '/api/agents/subagent/model': {
      body: {
        mode: 'explicit',
        chain: { preferred: 'anthropic/claude-haiku-4', fallbacks: [] },
        effectiveChain: { preferred: 'anthropic/claude-haiku-4', fallbacks: [] },
        runningCount: 0,
        settable: true,
      },
    },
    '/api/agents/small-llm/model': {
      body: {
        mode: 'follow',
        chain: null,
        effectiveChain: { preferred: 'anthropic/claude-sonnet-4', fallbacks: [] },
        runningCount: 0,
        settable: true,
      },
    },
  };
}

async function run() {
  const pwRes = loadPlaywright();
  const { browser } = await launchBrowser(pwRes.mod);
  const captured = { wsSent: [], botProfilePut: null, botPut: null };
  try {
    // ── 1. Desktop Light 1440x900: Settings 3 defaults + i popovers + Provider form + Bot profile ──
    const apiStubs = buildApiStubs(captured);
    const deskLight = await createSession(browser, {
      width: 1440,
      height: 900,
      colorScheme: 'light',
      apiStubs,
    });
    const { page: p1, boot: boot1 } = deskLight;
    p1.on('pageerror', (e) => console.error('p1 pageerror:', e));
    await p1.route('**/api/bots/**', (route) => {
      const req = route.request();
      const url = new URL(req.url());
      if (url.pathname === '/api/bots') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bots: [MOCK_BOT] }) });
      }
      if (url.pathname === '/api/bots/bot-demo-1/profile') {
        if (req.method() === 'PUT') {
          captured.botProfilePut = JSON.parse(req.postData() || '{}');
          return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bot: { ...MOCK_BOT, ...captured.botProfilePut }, soul: '' }) });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bot: MOCK_BOT, soul: '' }) });
      }
      if (url.pathname === '/api/bots/bot-demo-1') {
        if (req.method() === 'PUT' || req.method() === 'PATCH') {
          captured.botPut = JSON.parse(req.postData() || '{}');
          return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bot: { ...MOCK_BOT, ...captured.botPut } }) });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bot: MOCK_BOT }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true }) });
    });
    await p1.addInitScript(() => {
      localStorage.setItem('nebflow_locale', 'zh-CN');
    });
    await boot1({ config: MOCK_CONFIG });
    await settle(p1);

    // Open Settings via sidebar settings button
    await p1.click('#settings-btn');
    await p1.waitForSelector('#settings-modal', { state: 'visible' });
    await settle(p1);

    // Verify keepwarm is gone
    assert.equal(await p1.locator('#toggle-keep-warm').count(), 0, 'keepwarm toggle must be removed');
    assert.equal(await p1.locator('#keep-warm-status').count(), 0, 'keepwarm status must be removed');

    // Expand Providers and click Edit on anthropic -> verify unavailableWindows & maxConcurrentActors are gone
    await p1.click('[data-settings-disclosure="providers"]');
    await settle(p1);
    const editBtn = p1.locator('#provider-panel-disclosure button:has-text("编辑")').first();
    if (await editBtn.count()) {
      await editBtn.click();
      await settle(p1);
      assert.equal(await p1.locator('[data-field="unavailableWindows"]').count(), 0, 'unavailableWindows field must be removed');
      assert.equal(await p1.locator('input[data-field="maxConcurrentActors"]').count(), 0, 'maxConcurrentActors field must be removed');
      const closeModalBtn = p1.locator('.cfg-modal-close, .cfg-btn-cancel, button:has-text("取消")').first();
      if (await closeModalBtn.count()) await closeModalBtn.click();
      await settle(p1);
    }

    // Expand Default Models section
    await p1.click('[data-settings-disclosure="models"]');
    await p1.waitForSelector('#model-chain-section-body [data-role="bot-default"]', { state: 'visible' });
    await settle(p1);

    // Verify ONLY 3 default model cards, no 5-role or model-rules UI
    assert.equal(await p1.locator('#model-chain-modes').count(), 0, '3-way mode control must be removed');
    assert.equal(await p1.locator('#model-rules-section-body').count(), 0, 'model rules section must be removed');
    assert.equal(await p1.locator('#model-chain-section-body [data-role="kernel"]').count(), 0, 'kernel role must be removed');
    assert.equal(await p1.locator('#model-chain-section-body [data-role="project-dispatcher"]').count(), 0, 'dispatcher role must be removed');
    assert.equal(await p1.locator('#model-chain-section-body [data-role="node"]').count(), 0, 'node role must be removed');
    assert.equal(await p1.locator('#model-chain-section-body > .mp-settings-role-panel').count(), 3, 'exactly 3 default model cards');
    assert.equal(await p1.locator('#model-chain-section-body [data-role="bot-default"]').count(), 1, 'Bot default card present');
    assert.equal(await p1.locator('#model-chain-section-body [data-role="subagent"]').count(), 1, 'Subagent default card present');
    assert.equal(await p1.locator('#small-llm-settings-row').count(), 1, 'Small LLM default card present');

    // Click each of the 3 `i` buttons and verify popover content
    const infoBtns = p1.locator('#model-chain-section-body .mp-info-btn');
    assert.equal(await infoBtns.count(), 3, 'all 3 default model cards must have an i info button');
    for (let i = 0; i < 3; i++) {
      await infoBtns.nth(i).click();
      await p1.waitForSelector('.mp-info-popover', { state: 'visible' });
      const text = await p1.locator('.mp-info-popover').innerText();
      if (i === 0) assert.ok(text.includes('Temp'), 'Bot default info must mention Temp sessions');
      if (i === 1) assert.ok(text.includes('Delegate') || text.includes('Subagent'), 'Subagent default info must mention Delegate/Subagent');
      if (i === 2) assert.ok(text.includes('小 LLM') || text.includes('轻量'), 'Small LLM default info must explain purpose');
      const metrics = await p1.evaluate(() => {
        const pop = document.querySelector('.mp-info-popover');
        if (!pop) return null;
        const r = pop.getBoundingClientRect();
        return {
          left: r.left,
          right: r.right,
          scrollWidth: pop.scrollWidth,
          clientWidth: pop.clientWidth,
          viewportWidth: window.innerWidth,
        };
      });
      assert.ok(metrics, 'info popover metrics must exist');
      assert.ok(metrics.left >= 8 && metrics.right <= metrics.viewportWidth - 8, 'info popover must stay inside viewport with >=8px margin');
      assert.ok(metrics.scrollWidth <= metrics.clientWidth + 1, 'info popover text must not overflow horizontally');
      const centerDiff = Math.abs((metrics.left + metrics.right) / 2 - metrics.viewportWidth / 2);
      assert.ok(centerDiff <= 2, `info popover must be horizontally centered (diff=${centerDiff})`);
    }
    // Keep the first `i` popover open for the screenshot
    await infoBtns.nth(0).click();
    await p1.waitForSelector('.mp-info-popover', { state: 'visible' });
    await settle(p1);
    await p1.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-settings-3-defaults.png') });
    // Close popover & settings
    await p1.keyboard.press('Escape');
    await settle(p1);
    await p1.keyboard.press('Escape');
    await settle(p1);

    // Bot Profile Card: verify subagentModelPicker and save payload
    await p1.evaluate(async (bot) => {
      const { openBotProfileModal } = await import('/js/botMode.js');
      openBotProfileModal(bot);
    }, MOCK_BOT);
    await p1.waitForSelector('.bot-profile-subagent-model-picker', { state: 'visible' });
    await settle(p1);
    await p1.click('.bot-profile-subagent-model-picker .stand-select-trigger');
    await settle(p1);
    const anthropicOpt = p1.locator('.stand-select-menu button:has-text("anthropic")').first();
    if (await anthropicOpt.count()) {
      await anthropicOpt.click();
      await settle(p1);
    }
    const haikuOpt = p1.locator('.stand-select-menu button:has-text("claude-haiku-4")').first();
    if (await haikuOpt.count()) {
      await haikuOpt.click();
      await settle(p1);
    }
    await p1.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-bot-profile-subagent.png') });
    const saveProfileBtn = p1.locator('.bot-profile-save-btn');
    await saveProfileBtn.click();
    await settle(p1);
    assert.equal(captured.botProfilePut?.subagentModelRef, 'anthropic/claude-haiku-4', 'Bot profile save must include subagentModelRef');

    // ── 2. Desktop Dark 1440x900: Ask session model & thinking pickers ──
    const deskDark = await createSession(browser, {
      width: 1440,
      height: 900,
      colorScheme: 'dark',
      apiStubs,
    });
    const { page: p2, boot: boot2 } = deskDark;
    p2.on('pageerror', (e) => console.error('p2 pageerror:', e));
    await p2.addInitScript(() => {
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('nebflow_theme', 'dark');
      const OrigWS = window.WebSocket;
      if (OrigWS && OrigWS.prototype && OrigWS.prototype.send) {
        const origSend = OrigWS.prototype.send;
        OrigWS.prototype.send = function (data) {
          origSend.call(this, data);
          let f = null;
          try { f = JSON.parse(data); } catch { /* ignore */ }
          if (!f) return;
          if (f.type === 'askOpen') {
            const reply = {
              type: 'askState',
              sessionId: 'ask-readme01',
              file: f.file,
              device: f.device || '',
              bound: true,
              history: [],
              modelRef: null,
              thinking: null,
            };
            setTimeout(() => { try { this.onmessage && this.onmessage({ data: JSON.stringify(reply) }); } catch { /* ignore */ } }, 0);
          } else if (f.type === 'getModelOptions') {
            const reply = {
              type: 'modelOptions',
              sessionId: f.sessionId,
              options: [
                { ref: 'anthropic/claude-sonnet-4', description: 'Sonnet 4' },
                { ref: 'anthropic/claude-haiku-4', description: 'Haiku 4' },
              ],
            };
            setTimeout(() => { try { this.onmessage && this.onmessage({ data: JSON.stringify(reply) }); } catch { /* ignore */ } }, 0);
          }
        };
      }
    });
    await boot2({ config: MOCK_CONFIG });
    await settle(p2);

    // Hook sendWs to record outgoing WS frames
    await p2.evaluate(async () => {
      const { openTab, setActiveTab } = await import('/js/canvas.js');
      const entry = openTab('file:readme', 'README.md', {
        type: 'markdown',
        absPath: 'D:\\stand\\stand\\README.md',
        pinned: true,
      });
      if (entry) {
        setActiveTab(entry.id);
        if (entry.paneEl && !entry.paneEl.textContent?.trim()) {
          entry.paneEl.innerHTML = '<div class="md-preview" style="padding:24px;"><h1>Stand</h1><p>Ask session model &amp; thinking picker verification document.</p></div>';
        }
      }
    });
    await p2.waitForFunction(() => {
      const p = document.getElementById('canvas-panel');
      return p && p.getBoundingClientRect().width >= 350;
    });
    await settle(p2);

    // Open Ask dock in Canvas
    const askToggle = p2.locator('.ask-fab, [data-hook="ask-toggle"], button[aria-label*="Ask"], button:has-text("Ask")').first();
    if (await askToggle.count()) await askToggle.click();
    await p2.waitForSelector('.ask-dock:not(.closed) .ask-input.composer-has-chips .ask-composer-chips', { state: 'visible' });
    await p2.waitForFunction(() => {
      const bar = document.querySelector('.ask-dock:not(.closed) .ask-input');
      return bar && bar.getBoundingClientRect().width >= 250;
    });
    await settle(p2);

    const thinkChip = p2.locator('.ask-dock .ask-input .composer-think');
    // 安全档胶囊（.composer-safety）与思考胶囊同属 .composer-model 家族，选择器要排掉
    // 两者才只剩「模型」胶囊本体。
    const modelChip = p2.locator('.ask-dock .ask-input .composer-model:not(.composer-think):not(.composer-safety)');
    assert.equal(await thinkChip.count(), 1, 'Ask input must have thinking chip');
    assert.equal(await modelChip.count(), 1, 'Ask input must have model chip');

    // Change thinking effort in Ask session
    await thinkChip.click();
    await p2.waitForSelector('.composer-model-menu:not([hidden])', { state: 'visible' });
    await p2.locator('.composer-model-menu:not([hidden]) button[data-effort="high"]').click();
    await settle(p2);
    const thinkText = await thinkChip.innerText();
    const thinkInfo = await thinkChip.evaluate((el) => {
      const bar = el.closest('.ask-input');
      const chips = el.closest('.ask-composer-chips');
      const mc = chips?.querySelector('.composer-model:not(.composer-think):not(.composer-safety)');
      return {
        tc: el.textContent,
        effort: el.dataset.effort,
        w: el.getBoundingClientRect().width,
        mcW: mc?.getBoundingClientRect().width,
        chipsW: chips?.getBoundingClientRect().width,
        barW: bar?.getBoundingClientRect().width,
      };
    });
    assert.ok(thinkText.includes('高'), `Ask thinking chip must reflect selected effort (innerText="${thinkText}", info=${JSON.stringify(thinkInfo)})`);

    // Change model in Ask session
    await modelChip.click();
    await p2.waitForSelector('.composer-model-menu:not([hidden])', { state: 'visible' });
    await p2.locator('.composer-model-menu:not([hidden]) button:has-text("anthropic")').first().click();
    await settle(p2);
    await p2.locator('.composer-model-menu:not([hidden]) button:has-text("claude-haiku-4")').first().click();
    await settle(p2);
    assert.ok((await modelChip.innerText()).includes('claude-haiku-4'), 'Ask model chip must reflect selected model');

    // Re-open thinking menu briefly? No, keep clean Ask dock screenshot showing both chips
    await p2.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-ask-pickers.png') });

    // Submit a question and verify askQuestion carries modelRef & thinking
    const askTextarea = p2.locator('.ask-dock textarea').first();
    await askTextarea.fill('Explain this file');
    await p2.locator('.ask-dock .ask-send').click();
    await p2.waitForFunction(() => (window.__wsSent || []).some((f) => f.type === 'askQuestion'), { timeout: 5000 }).catch(() => {});
    await settle(p2);
    const askFrames = await p2.evaluate(() => (window.__wsSent || []).filter((f) => f.type === 'askQuestion'));
    assert.ok(askFrames.length >= 1, 'askQuestion WS frame must be sent');
    const lastAsk = askFrames[askFrames.length - 1];
    assert.equal(lastAsk.modelRef, 'anthropic/claude-haiku-4', 'askQuestion must carry selected modelRef');
    assert.equal(lastAsk.thinking?.effort, 'high', 'askQuestion must carry selected thinking effort');

    // ── 3. Mobile 390x844: Settings 3 defaults ──
    const mobSess = await createSession(browser, {
      width: 390,
      height: 844,
      colorScheme: 'light',
      isMobile: true,
      apiStubs,
    });
    const { page: p3, boot: boot3 } = mobSess;
    p3.on('pageerror', (e) => console.error('p3 pageerror:', e));
    await p3.addInitScript(() => {
      localStorage.setItem('nebflow_locale', 'zh-CN');
    });
    await boot3({ config: MOCK_CONFIG });
    await settle(p3);
    const mobSettingsBtn = p3.locator('#nav-settings-btn, [data-tab="settings"], #settings-btn').first();
    if (await mobSettingsBtn.isVisible().catch(() => false)) {
      await mobSettingsBtn.click();
    } else {
      await p3.evaluate(() => document.getElementById('settings-btn')?.click());
    }
    await p3.waitForSelector('#settings-modal', { state: 'visible' });
    await p3.click('[data-settings-disclosure="models"]');
    await p3.waitForSelector('#model-chain-section-body [data-role="bot-default"]', { state: 'visible' });
    await p3.locator('#model-chain-section-body .mp-info-btn').first().click();
    await p3.waitForSelector('.mp-info-popover', { state: 'visible' });
    const mobMetrics = await p3.evaluate(() => {
      const pop = document.querySelector('.mp-info-popover');
      if (!pop) return null;
      const r = pop.getBoundingClientRect();
      return {
        left: r.left,
        right: r.right,
        scrollWidth: pop.scrollWidth,
        clientWidth: pop.clientWidth,
        viewportWidth: window.innerWidth,
      };
    });
    assert.ok(mobMetrics, 'mobile info popover metrics must exist');
    assert.ok(mobMetrics.left >= 8 && mobMetrics.right <= mobMetrics.viewportWidth - 8, 'mobile info popover must stay inside 390px viewport with >=8px margin');
    assert.ok(mobMetrics.scrollWidth <= mobMetrics.clientWidth + 1, 'mobile info popover text must not overflow horizontally');
    const mobCenterDiff = Math.abs((mobMetrics.left + mobMetrics.right) / 2 - mobMetrics.viewportWidth / 2);
    assert.ok(mobCenterDiff <= 2, `mobile info popover must be horizontally centered (diff=${mobCenterDiff})`);
    await settle(p3);
    await p3.screenshot({ path: join(EVIDENCE_DIR, 'mobile-settings-3-defaults.png') });

    console.log('ALL E2E CHECKS PASSED');
  } finally {
    await browser.close();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
