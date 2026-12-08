#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, launchBrowser } from '../scripts/lib/visual-harness.mjs';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, '..');
const TMP_BASE = path.resolve(REPO, '..', '..', 'tmp', 'fix-per-session-model-and-thinking-isolation-20261208');
const CP_FILE = path.join(TMP_BASE, 'cp.txt');
const HOME_DIR = path.join(TMP_BASE, 'e2e-home');
const EVIDENCE_DIR = path.join(TMP_BASE, 'evidence', 'pw-e2e');
const PORT = 16145;
const TOKEN = 'e2e-isolated-token-20261208';
const BASE_URL = `http://localhost:${PORT}`;

fs.rmSync(HOME_DIR, { recursive: true, force: true });
fs.mkdirSync(HOME_DIR, { recursive: true });
fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

// Prepare isolated config and auth token (never touches :6138 or user dataRoot)
fs.writeFileSync(
  path.join(HOME_DIR, 'auth.json'),
  JSON.stringify(TOKEN),
  'utf8'
);
fs.writeFileSync(
  path.join(HOME_DIR, 'nebflow.json'),
  JSON.stringify(
    {
      features: { neblink: true, friends: true, bot: true },
      thinking: { enabled: true, budgetTokens: 8192, effort: 'medium' },
      llm: {
        fallback: { preferred: 'provA/model-a' },
        providers: {
          provA: {
            baseUrl: 'http://127.0.0.1:19999',
            apiKey: 'dummy-a',
            protocol: 'anthropic',
            models: [
              { id: 'model-a', maxTokens: 4096, contextWindow: 32768, vision: false },
              { id: 'model-a2', maxTokens: 4096, contextWindow: 32768, vision: false },
            ],
          },
          provB: {
            baseUrl: 'http://127.0.0.1:19999',
            apiKey: 'dummy-b',
            protocol: 'anthropic',
            models: [
              { id: 'model-b', maxTokens: 4096, contextWindow: 32768, vision: false },
            ],
          },
        },
      },
    },
    null,
    2
  ),
  'utf8'
);

const cp = fs.readFileSync(CP_FILE, 'utf8').trim();
const logOut = fs.openSync(path.join(EVIDENCE_DIR, 'gateway.log'), 'w');

const child = spawn(
  'java',
  ['-cp', cp, 'nebflow.Main', '--home', HOME_DIR, '--port', String(PORT), 'start'],
  {
    cwd: REPO,
    env: {
      ...process.env,
      NEBFLOW_GATEWAY_PORT: String(PORT),
      NEBFLOW_HEADLESS: '1',
    },
    stdio: ['ignore', logOut, logOut],
  }
);

const results = [];
function ok(name, cond, detail = '') {
  results.push({ name, pass: !!cond, detail });
  if (!cond) {
    console.error(`FAIL ${name}${detail ? ' :: ' + detail : ''}`);
    throw new Error(`${name}: ${detail}`);
  }
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

async function waitForHealth() {
  const deadline = Date.now() + 45000;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(`${BASE_URL}/`);
      if (res.ok || res.status === 401) return;
    } catch { /* retry */ }
    await new Promise((r) => setTimeout(r, 300));
  }
  throw new Error('Isolated gateway did not become healthy within 45s');
}

async function api(method, urlPath, body) {
  const res = await fetch(`${BASE_URL}${urlPath}`, {
    method,
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${TOKEN}`,
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  return { status: res.status, json: text ? JSON.parse(text) : null };
}

async function chooseModel(page, provider, modelRef) {
  await page.click('#composer-model-chip');
  await page.waitForSelector(`#composer-model-menu:not([hidden]) button[data-ref="${provider}"]`, { timeout: 5000 });
  await page.click(`#composer-model-menu button[data-ref="${provider}"]`);
  await page.waitForSelector(`#composer-model-menu button[data-ref="${modelRef}"]`, { timeout: 5000 });
  await page.click(`#composer-model-menu button[data-ref="${modelRef}"]`);
}

async function chooseThink(page, effort) {
  await page.click('#composer-think-chip');
  await page.waitForSelector(`#composer-think-menu:not([hidden]) button[data-effort="${effort}"]`, { timeout: 5000 });
  await page.click(`#composer-think-menu button[data-effort="${effort}"]`);
}

async function switchToBot(page, botId) {
  const visible = await page.locator(`.fm-bot-row[data-bot-id="${botId}"]`).isVisible().catch(() => false);
  if (!visible) {
    const contactsBtn = page.locator('#contacts-btn');
    if (await contactsBtn.isVisible().catch(() => false)) {
      await contactsBtn.click();
    }
    await page.waitForSelector(`.fm-bot-row[data-bot-id="${botId}"]`, { timeout: 10000 });
  }
  await page.click(`.fm-bot-row[data-bot-id="${botId}"]`);
}

let browser = null;
try {
  await waitForHealth();
  console.log(`Isolated gateway up on ${BASE_URL} (pid=${child.pid})`);

  // Create Bot Alpha (Session A) and Bot Beta (Session B) via REST API with no bot-level modelRef
  const avatar = { color: '#6366f1', pattern: ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'] };
  const resA = await api('POST', '/api/bots', { name: 'Bot Alpha', avatar, intro: 'Alpha', plugins: [], modelRef: null });
  const resB = await api('POST', '/api/bots', { name: 'Bot Beta', avatar, intro: 'Beta', plugins: [], modelRef: null });
  const botA = resA.json?.bot || resA.json;
  const botB = resB.json?.bot || resB.json;
  const sidA = botA?.sessionId || `bot-sess-${botA?.id}`;
  const sidB = botB?.sessionId || `bot-sess-${botB?.id}`;
  ok('E0. Created Bot Alpha (A) and Bot Beta (B)', !!(botA?.id && botB?.id && sidA && sidB), `sidA=${sidA}, sidB=${sidB}`);

  const loaded = loadPlaywright();
  const launched = await launchBrowser(loaded.mod.playwright || loaded.mod);
  browser = launched.browser;
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await context.newPage();
  page.on('console', (msg) => {
    if (msg.type() === 'error') console.error('[browser console error]', msg.text());
  });
  page.on('pageerror', (err) => console.error('[browser pageerror]', err));
  await page.route('**/api/neblink/**', async (route) => {
    const url = route.request().url();
    if (url.includes('/api/neblink/status')) {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ loggedIn: true, relay: { available: true }, device: { id: 'e2e-dev' }, peers: [] }),
      });
      return;
    }
    if (url.includes('/api/neblink/conversations')) {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ conversations: [] }),
      });
      return;
    }
    if (url.includes('/api/neblink/friends')) {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ friends: [] }),
      });
      return;
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({}),
    });
  });
  await page.route('**/api/conversations*', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ conversations: [] }),
    });
  });
  await page.route('**/api/friends*', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ friends: [] }),
    });
  });
  await page.route('**/api/groups*', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ groups: [] }),
    });
  });

  // Issue one-time console ticket via /api/auth/console-ticket (same as LocalConsoleUrl.issue)
  const ticketRes = await api('POST', '/api/auth/console-ticket', {});
  const ticket = ticketRes.json?.ticket;
  if (!ticket) throw new Error(`Failed to issue console ticket: ${JSON.stringify(ticketRes)}`);
  await page.goto(`${BASE_URL}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#composer-model-chip', { timeout: 15000 });
  await page.waitForSelector('#composer-think-chip', { timeout: 15000 });

  // 1. Switch to Session A -> default model-a + medium
  await switchToBot(page, botA.id);
  await page.waitForFunction(
    () => window.__composerCapsules && window.__composerCapsules().model.text === 'model-a',
    null,
    { timeout: 8000 }
  );
  const snapA0 = await page.evaluate(() => window.__composerCapsules());
  ok('E1. Session A starts with global default (model-a, medium)', snapA0.model.text === 'model-a' && snapA0.think.effort === 'medium', JSON.stringify(snapA0));

  // 2. Modify Session A -> provB/model-b + high
  await chooseModel(page, 'provB', 'provB/model-b');
  await page.waitForFunction(
    () => window.__composerCapsules().model.text === 'model-b',
    null,
    { timeout: 5000 }
  );
  await chooseThink(page, 'high');
  await page.waitForFunction(
    () => window.__composerCapsules().think.effort === 'high',
    null,
    { timeout: 5000 }
  );
  const snapA1 = await page.evaluate(() => window.__composerCapsules());
  ok('E2. Session A updated to model-b + high', snapA1.model.text === 'model-b' && snapA1.think.effort === 'high', JSON.stringify(snapA1));

  // 3. Switch to Session B -> still global default (model-a, medium), NOT A's
  await switchToBot(page, botB.id);
  await page.waitForFunction(
    () => window.__composerCapsules().model.text === 'model-a' && window.__composerCapsules().think.effort === 'medium',
    null,
    { timeout: 8000 }
  );
  const snapB0 = await page.evaluate(() => window.__composerCapsules());
  ok('E3. Session B starts isolated at global default (model-a, medium)', snapB0.model.text === 'model-a' && snapB0.think.effort === 'medium', JSON.stringify(snapB0));

  // 4. Modify Session B -> provA/model-a2 + off
  await chooseModel(page, 'provA', 'provA/model-a2');
  await page.waitForFunction(
    () => window.__composerCapsules().model.text === 'model-a2',
    null,
    { timeout: 5000 }
  );
  await chooseThink(page, 'off');
  await page.waitForFunction(
    () => window.__composerCapsules().think.effort === 'off',
    null,
    { timeout: 5000 }
  );
  const snapB1 = await page.evaluate(() => window.__composerCapsules());
  ok('E4. Session B updated to model-a2 + off', snapB1.model.text === 'model-a2' && snapB1.think.effort === 'off', JSON.stringify(snapB1));

  // 5. Switch back to Session A -> retains model-b + high
  await switchToBot(page, botA.id);
  await page.waitForFunction(
    () => window.__composerCapsules().model.text === 'model-b' && window.__composerCapsules().think.effort === 'high',
    null,
    { timeout: 8000 }
  );
  const snapA2 = await page.evaluate(() => window.__composerCapsules());
  ok('E5. Switching back to Session A keeps model-b + high', snapA2.model.text === 'model-b' && snapA2.think.effort === 'high', JSON.stringify(snapA2));

  // 6. Reload page -> Session A & B both retain their choices
  await page.reload({ waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#composer-model-chip', { timeout: 15000 });
  await page.waitForSelector('#composer-think-chip', { timeout: 15000 });

  await switchToBot(page, botA.id);
  await page.waitForFunction(
    () => window.__composerCapsules().model.text === 'model-b' && window.__composerCapsules().think.effort === 'high',
    null,
    { timeout: 8000 }
  );
  const snapAReload = await page.evaluate(() => window.__composerCapsules());
  ok('E6a. After reload, Session A still has model-b + high', snapAReload.model.text === 'model-b' && snapAReload.think.effort === 'high', JSON.stringify(snapAReload));

  await switchToBot(page, botB.id);
  await page.waitForFunction(
    () => window.__composerCapsules().model.text === 'model-a2' && window.__composerCapsules().think.effort === 'off',
    null,
    { timeout: 8000 }
  );
  const snapBReload = await page.evaluate(() => window.__composerCapsules());
  ok('E6b. After reload, Session B still has model-a2 + off', snapBReload.model.text === 'model-a2' && snapBReload.think.effort === 'off', JSON.stringify(snapBReload));

  // Verify Bot profiles were NOT mutated by session overrides
  const botsCheck = await api('GET', '/api/bots');
  const botsList = botsCheck.json?.bots || [];
  const checkA = botsList.find((b) => b.id === botA.id);
  const checkB = botsList.find((b) => b.id === botB.id);
  ok('E6c. Bot profiles remain unpolluted (modelRef == null)', !checkA?.modelRef && !checkB?.modelRef, `botA.modelRef=${checkA?.modelRef}, botB.modelRef=${checkB?.modelRef}`);

  // 7. New temp session C inherits global default (model-a + medium)
  const tempFab = page.locator('[aria-label="发起临时会话"], [title="发起临时会话"]').first();
  if (!(await tempFab.isVisible().catch(() => false))) {
    await page.click('#messages-btn');
  }
  await tempFab.waitFor({ state: 'visible', timeout: 8000 });
  await tempFab.click();
  await page.waitForFunction(
    ([a, b]) => {
      const snap = window.__composerCapsules && window.__composerCapsules();
      return snap && snap.model.text === 'model-a' && snap.think.effort === 'medium';
    },
    [sidA, sidB],
    { timeout: 10000 }
  );
  const snapC = await page.evaluate(() => window.__composerCapsules());
  ok('E7. New temp session C inherits global default (model-a, medium)', snapC.model.text === 'model-a' && snapC.think.effort === 'medium', JSON.stringify(snapC));

  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'final-session-c.png') });
  fs.writeFileSync(path.join(EVIDENCE_DIR, 'readings.json'), JSON.stringify(results, null, 2), 'utf8');
  console.log(`\nALL ${results.length} E2E CHECKS PASSED`);
} catch (err) {
  console.error('E2E ERROR:', err);
  try {
    if (browser) {
      const pages = browser.contexts().flatMap((c) => c.pages());
      if (pages[0]) {
        const diag = await pages[0].evaluate(() => ({
          href: location.href,
          title: document.title,
          sessionItems: Array.from(document.querySelectorAll('.session-item, [data-session-id]')).map((el) => ({
            id: el.getAttribute('data-id') || el.getAttribute('data-session-id'),
            text: el.textContent?.trim(),
          })),
          fmConvHtml: document.getElementById('fm-conversations')?.innerHTML?.slice(0, 400) || null,
          sidebarHidden: document.getElementById('sidebar')?.className || null,
          loginVisible: !!document.querySelector('#login-screen:not([hidden]), .auth-modal'),
          capsules: window.__composerCapsules ? window.__composerCapsules() : null,
        }));
        console.error('PAGE DIAG:', JSON.stringify(diag, null, 2));
      }
    }
  } catch (e) { console.error('DIAG ERR:', e); }
  throw err;
} finally {
  if (browser) await browser.close().catch(() => {});
  if (child && child.exitCode === null) {
    child.kill('SIGTERM');
    await new Promise((r) => {
      const t = setTimeout(r, 2000);
      child.once('exit', () => { clearTimeout(t); r(); });
    });
    if (child.exitCode === null) child.kill('SIGKILL');
  }
  // Terminate the detached daemon process spawned by `nebflow.Main start`
  try {
    const { execFileSync } = await import('node:child_process');
    execFileSync(
      'powershell',
      ['-NoProfile', '-Command', "Get-CimInstance Win32_Process -Filter \"Name = 'java.exe'\" | Where-Object { $_.CommandLine -match 'e2e-home' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }"],
      { stdio: 'ignore' }
    );
  } catch {}
  await new Promise((r) => setTimeout(r, 800));
  fs.closeSync(logOut);
  try { fs.rmSync(HOME_DIR, { recursive: true, force: true }); } catch {}
}
