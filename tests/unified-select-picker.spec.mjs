import assert from 'node:assert/strict';
import http from 'node:http';
import { readFileSync, existsSync, statSync, mkdirSync } from 'node:fs';
import { join, extname, normalize, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
import { WebSocketServer } from 'ws';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = join(ROOT, '..', '..', 'tmp', 'unified-select-picker-20261207', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
};

const MODELS = [
  { ref: 'anthropic/claude-sonnet-4-5', label: 'Claude Sonnet 4.5', description: 'Balanced reasoning' },
  { ref: 'openai/gpt-5.2', label: 'GPT-5.2', description: 'Fast coding model' },
  { ref: 'google/gemini-2.5-pro', label: 'Gemini 2.5 Pro', description: 'Long context' },
];

function startFixtureServer() {
  return new Promise((resolve) => {
    const server = http.createServer((req, res) => {
      const url = new URL(req.url || '/', 'http://127.0.0.1');
      const path = decodeURIComponent(url.pathname);

      if (path === '/api/models') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ models: MODELS }));
        return;
      }
      if (path === '/api/projects') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({
          projects: [
            { name: 'stand', workspace: 'D:/stand/stand' },
            { name: 'docs-vault', workspace: 'D:/stand/docs' },
          ],
        }));
        return;
      }
      if (path === '/api/plugins') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({
          plugins: [
            { name: 'bot-researcher', type: 'bot', description: '深度调研 Bot 专有插件' },
            { name: 'bot-reviewer', type: 'bot', description: '代码审查 Bot 专有插件' },
          ],
          rejected: [],
        }));
        return;
      }
      if (path === '/api/bots') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ bots: [] }));
        return;
      }
      if (path === '/api/neblink/status') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ loggedIn: false, peers: [] }));
        return;
      }
      if (path === '/api/config') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ config: {} }));
        return;
      }
      if (path.startsWith('/api/')) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end('{}');
        return;
      }

      const rel = path === '/' ? 'index.html' : path.replace(/^\/+/, '');
      const full = normalize(join(WEB, rel));
      if (!full.startsWith(WEB) || !existsSync(full) || statSync(full).isDirectory()) {
        res.writeHead(404);
        res.end('Not found');
        return;
      }
      res.writeHead(200, { 'Content-Type': MIME[extname(full)] || 'application/octet-stream' });
      res.end(readFileSync(full));
    });

    const wss = new WebSocketServer({ server, path: '/ws' });
    wss.on('connection', (ws) => {
      ws.on('message', (raw) => {
        let msg;
        try { msg = JSON.parse(raw.toString()); } catch { return; }
        if (msg.type === 'auth') {
          ws.send(JSON.stringify({ type: 'authOk', sessionId: 'sess-main' }));
          ws.send(JSON.stringify({
            type: 'serverConfig',
            language: 'zh-CN',
            thinking: { enabled: true, effort: 'medium', budgetTokens: 8192 },
            features: { bot: true },
            models: MODELS.map((m) => m.ref),
          }));
          ws.send(JSON.stringify({
            type: 'modelOptions',
            sessionId: 'sess-main',
            models: MODELS,
          }));
        } else if (msg.type === 'getModelOptions') {
          ws.send(JSON.stringify({
            type: 'modelOptions',
            sessionId: msg.sessionId || 'sess-main',
            models: MODELS,
          }));
        } else if (msg.type === 'setThinking') {
          ws.send(JSON.stringify({
            type: 'serverConfig',
            language: 'zh-CN',
            thinking: msg.thinking || { enabled: false, effort: 'off' },
          }));
        }
      });
    });

    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({
        url: `http://127.0.0.1:${addr.port}/`,
        close: () => new Promise((r) => { wss.close(); server.close(r); }),
      });
    });
  });
}

async function openContext(browser, url, { mobile = false, theme = 'light' }) {
  const ctx = await browser.newContext({
    viewport: mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 },
    deviceScaleFactor: 1,
  });
  const page = await ctx.newPage();
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
  }, theme);
  await page.goto(url, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#composer-think-chip', { timeout: 15000 });
  await page.evaluate((th) => {
    document.documentElement.setAttribute('data-theme', th);
  }, theme);
  await page.waitForTimeout(300);
  return { ctx, page };
}

async function main() {
  const srv = await startFixtureServer();
  const browser = await chromium.launch({ headless: true });

  try {
    // 1. Desktop Light: Settings dropdowns + Composer style parity
    {
      const { ctx, page } = await openContext(browser, srv.url, { mobile: false, theme: 'light' });
      const composerStyle = await page.evaluate(() => {
        const chip = document.querySelector('#composer-think-chip');
        chip.click();
        const menu = document.querySelector('#composer-think-menu');
        const csChip = getComputedStyle(chip);
        const csMenu = getComputedStyle(menu);
        const out = {
          chipRadius: parseFloat(csChip.borderRadius),
          menuBackdrop: csMenu.backdropFilter || csMenu.webkitBackdropFilter,
          menuBg: csMenu.backgroundColor,
          menuBorder: csMenu.borderColor,
          menuRadius: parseFloat(csMenu.borderRadius),
        };
        chip.click();
        return out;
      });
      assert.ok(composerStyle.chipRadius > 0, 'composer chip should have rounded radius');
      assert.ok(composerStyle.menuRadius >= 8, 'composer menu should have rounded radius');
      assert.ok(composerStyle.menuBackdrop && composerStyle.menuBackdrop !== 'none', 'composer menu should have glass backdrop');

      // Open Settings
      await page.click('#settings-btn');
      await page.waitForSelector('#settings-overlay.on #cfg-language', { timeout: 10000 });
      await page.waitForTimeout(200);

      // Verify #cfg-language is enhanced with .stand-select-trigger
      const langTrigger = page.locator('#cfg-language').locator('xpath=preceding-sibling::button[contains(@class,"stand-select-trigger")]');
      await langTrigger.waitFor({ state: 'visible', timeout: 5000 });
      await langTrigger.click();
      await page.waitForSelector('.stand-select-menu', { state: 'visible', timeout: 5000 });

      const selectStyle = await page.evaluate(() => {
        const trigger = document.querySelector('#cfg-language').previousElementSibling;
        const menu = document.querySelector('.stand-select-menu');
        const csTrigger = getComputedStyle(trigger);
        const csMenu = getComputedStyle(menu);
        const r = menu.getBoundingClientRect();
        return {
          triggerRadius: parseFloat(csTrigger.borderRadius),
          menuBackdrop: csMenu.backdropFilter || csMenu.webkitBackdropFilter,
          menuBg: csMenu.backgroundColor,
          menuBorder: csMenu.borderColor,
          menuRadius: parseFloat(csMenu.borderRadius),
          inViewport: r.left >= 0 && r.top >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight,
          overflowX: document.documentElement.scrollWidth > window.innerWidth,
        };
      });
      assert.equal(selectStyle.menuBg, composerStyle.menuBg, 'settings menu bg matches composer menu bg');
      assert.equal(selectStyle.menuBorder, composerStyle.menuBorder, 'settings menu border matches composer menu border');
      assert.equal(selectStyle.menuRadius, composerStyle.menuRadius, 'settings menu radius matches composer menu radius');
      assert.equal(selectStyle.inViewport, true, 'settings menu not clipped');
      assert.equal(selectStyle.overflowX, false, 'no horizontal overflow');

      await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-select-light.png') });

      // Switch option in #cfg-thinking-effort
      await page.keyboard.press('Escape');
      const thinkTrigger = page.locator('#cfg-thinking-effort').locator('xpath=preceding-sibling::button[contains(@class,"stand-select-trigger")]');
      await thinkTrigger.click();
      await page.locator('.stand-select-menu .stand-select-item[data-value="high"]').click();
      const newThinkVal = await page.locator('#cfg-thinking-effort').inputValue();
      assert.equal(newThinkVal, 'high', 'thinking effort select updates underlying value');

      await ctx.close();
    }

    // 2. Desktop Dark: Settings dropdown expanded
    {
      const { ctx, page } = await openContext(browser, srv.url, { mobile: false, theme: 'dark' });
      await page.click('#settings-btn');
      await page.waitForSelector('#settings-overlay.on #cfg-language', { timeout: 10000 });
      await page.waitForTimeout(200);
      const thinkTrigger = page.locator('#cfg-thinking-effort').locator('xpath=preceding-sibling::button[contains(@class,"stand-select-trigger")]');
      await thinkTrigger.click();
      await page.waitForSelector('.stand-select-menu', { state: 'visible', timeout: 5000 });
      await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-select-dark.png') });
      await ctx.close();
    }

    // 3. Desktop: Bot modal model + multi-select plugin/project picker
    {
      const { ctx, page } = await openContext(browser, srv.url, { mobile: false, theme: 'light' });
      await page.evaluate(async () => {
        const mod = await import('/js/botMode.js');
        mod.openCreateBotModal();
      });
      await page.waitForSelector('.bot-modal .bot-type-plugin-picker .stand-select-trigger', { timeout: 10000 });
      await page.waitForTimeout(300);

      // Open bot-type-plugin multi-select
      await page.click('.bot-modal .bot-type-plugin-picker .stand-select-trigger');
      await page.waitForSelector('.stand-select-menu .stand-select-item[data-value="bot-researcher"]', { timeout: 5000 });
      await page.click('.stand-select-menu .stand-select-item[data-value="bot-researcher"]');
      const triggerText = await page.textContent('.bot-modal .bot-type-plugin-picker .stand-select-trigger');
      assert.ok(triggerText.includes('bot-researcher'), 'bot plugin picker shows selected plugin');
      await page.screenshot({ path: join(EVIDENCE_DIR, 'bot-modal-select.png') });
      await page.keyboard.press('Escape');

      // Also test bot model <select> enhanced trigger
      const botModelTrigger = page.locator('.bot-modal select.bot-select').locator('xpath=preceding-sibling::button[contains(@class,"stand-select-trigger")]');
      await botModelTrigger.click();
      await page.waitForSelector('.stand-select-menu .stand-select-item[data-value="anthropic/claude-sonnet-4-5"]', { timeout: 5000 });
      await page.click('.stand-select-menu .stand-select-item[data-value="anthropic/claude-sonnet-4-5"]');
      assert.equal(await page.locator('.bot-modal select.bot-select').inputValue(), 'anthropic/claude-sonnet-4-5');

      await ctx.close();
    }

    // 4. Desktop: Delegate popup #bgagent-model-switch
    {
      const { ctx, page } = await openContext(browser, srv.url, { mobile: false, theme: 'light' });
      await page.evaluate(async () => {
        const st = (await import('/js/state.js')).default;
        st.allModelRefs = ['anthropic/claude-sonnet-4-5', 'openai/gpt-5.2'];
        const pop = await import('/js/bgAgentPopup.js');
        pop.openStepPopup('node-1', 'worker', 'Implement unified select');
      });
      await page.waitForSelector('#bgagent-model-switch', { timeout: 10000 });
      await page.waitForTimeout(200);
      const delTrigger = page.locator('#bgagent-model-switch').locator('xpath=preceding-sibling::button[contains(@class,"stand-select-trigger")]');
      await delTrigger.waitFor({ state: 'visible', timeout: 5000 });
      await delTrigger.click();
      await page.waitForSelector('.stand-select-menu', { state: 'visible', timeout: 5000 });
      await page.screenshot({ path: join(EVIDENCE_DIR, 'delegate-model-select.png') });
      await ctx.close();
    }

    // 5. Mobile (390x844): Settings dropdown expanded, zero clipping / overflow
    {
      const { ctx, page } = await openContext(browser, srv.url, { mobile: true, theme: 'light' });
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.activateNav();
        await new Promise((r) => setTimeout(r, 300));
        nav.pushPage('settings');
      });
      await page.waitForSelector('#cfg-language', { timeout: 10000 });
      await page.waitForTimeout(300);
      const langTrigger = page.locator('#cfg-language').locator('xpath=preceding-sibling::button[contains(@class,"stand-select-trigger")]');
      await langTrigger.click();
      await page.waitForSelector('.stand-select-menu', { state: 'visible', timeout: 5000 });
      const mobileMetrics = await page.evaluate(() => {
        const menu = document.querySelector('.stand-select-menu');
        const r = menu.getBoundingClientRect();
        return {
          inViewport: r.left >= 0 && r.top >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight,
          overflowX: document.documentElement.scrollWidth > window.innerWidth,
        };
      });
      assert.equal(mobileMetrics.inViewport, true, 'mobile menu within viewport');
      assert.equal(mobileMetrics.overflowX, false, 'mobile no horizontal overflow');
      await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-settings-select.png') });
      await ctx.close();
    }

    console.log('PASS unified-select-picker.spec.mjs: all 5 scenarios passed');
  } finally {
    await browser.close();
    await srv.close();
  }
}

main().catch((err) => {
  console.error('FAIL unified-select-picker.spec.mjs:', err);
  process.exit(1);
});
