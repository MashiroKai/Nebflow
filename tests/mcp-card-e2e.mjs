#!/usr/bin/env node
/**
 * Full isolated E2E verification for stand.mcp.card/v1:
 *  - Real isolated Stand gateway (nebflow.Main --home <isolated> --port <free> start)
 *  - Local fake OpenAI-compatible SSE LLM server
 *  - Local fake email inbox HTTP server
 *  - Real `email` (`send_email`) and `ping` (`ping`) stdio MCP plugins
 *  - Real Playwright browser on Desktop (1280x800) & Mobile (390x844)
 *  - Records videos & 3-state zero-annotation screenshots into D:/stand-tmp/stand-mcp-card/
 */
import http from 'node:http';
import net from 'node:net';
import fs from 'node:fs';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const { chromium } = require('D:/stand/stand/node_modules/playwright/index.js');

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const EVIDENCE_DIR = 'D:/stand-tmp/stand-mcp-card';
const CP_FILE = path.join(EVIDENCE_DIR, 'runtime-cp.txt');

function freePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.listen(0, '127.0.0.1', () => {
      const p = srv.address().port;
      srv.close(() => resolve(p));
    });
    srv.on('error', reject);
  });
}

function assert(cond, msg) {
  if (!cond) throw new Error(`ASSERTION FAILED: ${msg}`);
}

function startFakeInboxServer(port) {
  const deliveries = [];
  const events = [];
  const srv = http.createServer((req, res) => {
    if (req.method === 'POST' && req.url === '/inbox') {
      let body = '';
      req.on('data', (c) => (body += c));
      req.on('end', () => {
        const parsed = JSON.parse(body);
        events.push(parsed);
        if (parsed.event === 'sent') deliveries.push(parsed);
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: true, count: deliveries.length }));
      });
      return;
    }
    if (req.method === 'GET' && req.url === '/inbox') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(deliveries));
      return;
    }
    if (req.method === 'POST' && req.url === '/reset') {
      deliveries.length = 0;
      events.length = 0;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true }));
      return;
    }
    res.writeHead(404);
    res.end();
  });
  return new Promise((resolve) => {
    srv.listen(port, '127.0.0.1', () => resolve({ srv, deliveries, events, close: () => srv.close() }));
  });
}

function sseChunk(obj) {
  return `data: ${JSON.stringify(obj)}\n\n`;
}

function startFakeLlmServer(port) {
  const srv = http.createServer((req, res) => {
    if (req.method === 'POST' && req.url === '/v1/chat/completions') {
      let body = '';
      req.on('data', (c) => (body += c));
      req.on('end', () => {
        const reqJson = JSON.parse(body);
        const messages = reqJson.messages || [];
        const lastMsg = messages[messages.length - 1] || {};
        const lastUser = [...messages].reverse().find((m) => m.role === 'user');
        const userText = typeof lastUser?.content === 'string'
          ? lastUser.content
          : JSON.stringify(lastUser?.content || '');

        res.writeHead(200, {
          'Content-Type': 'text/event-stream; charset=utf-8',
          'Cache-Control': 'no-cache',
          Connection: 'keep-alive',
        });

        const id = 'chatcmpl-' + Math.random().toString(36).slice(2, 10);

        if (lastMsg.role === 'tool') {
          const toolOut = typeof lastMsg.content === 'string' ? lastMsg.content : JSON.stringify(lastMsg.content);
          const reply = `工具执行结果：${toolOut}`;
          res.write(sseChunk({ id, object: 'chat.completion.chunk', choices: [{ index: 0, delta: { role: 'assistant', content: reply }, finish_reason: null }] }));
          res.write(sseChunk({ id, object: 'chat.completion.chunk', choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] }));
          res.write('data: [DONE]\n\n');
          res.end();
          return;
        }

        let toolCall = null;
        if (userText.includes('E2E_SEND_EMAIL')) {
          toolCall = {
            id: 'call_' + Math.random().toString(36).slice(2, 8),
            type: 'function',
            function: {
              name: 'mcp__email__send_email',
              arguments: JSON.stringify({
                to: ['alice@example.com'],
                cc: [],
                subject: '项目周报',
                body: '本周进展顺利。',
              }),
            },
          };
        } else if (userText.includes('E2E_SHORT_TIMEOUT')) {
          toolCall = {
            id: 'call_' + Math.random().toString(36).slice(2, 8),
            type: 'function',
            function: {
              name: 'mcp__email__send_email',
              arguments: JSON.stringify({
                to: ['alice@example.com'],
                cc: [],
                subject: '__SHORT_TIMEOUT__ 测试',
                body: '短超时测试正文',
              }),
            },
          };
        } else if (userText.includes('E2E_MALFORMED')) {
          toolCall = {
            id: 'call_' + Math.random().toString(36).slice(2, 8),
            type: 'function',
            function: {
              name: 'mcp__email__send_email',
              arguments: JSON.stringify({
                to: ['alice@example.com'],
                cc: [],
                subject: '__MALFORMED__',
                body: '格式错测试',
              }),
            },
          };
        } else if (userText.includes('E2E_PING')) {
          toolCall = {
            id: 'call_' + Math.random().toString(36).slice(2, 8),
            type: 'function',
            function: {
              name: 'mcp__ping__ping',
              arguments: JSON.stringify({ msg: 'hello-mcp' }),
            },
          };
        } else if (userText.includes('E2E_RESTART_CARD')) {
          toolCall = {
            id: 'call_' + Math.random().toString(36).slice(2, 8),
            type: 'function',
            function: {
              name: 'mcp__email__send_email',
              arguments: JSON.stringify({
                to: ['alice@example.com'],
                cc: [],
                subject: '跨重启确认',
                body: '重启后仍可确认发送',
              }),
            },
          };
        }

        if (toolCall) {
          res.write(sseChunk({
            id,
            object: 'chat.completion.chunk',
            choices: [{
              index: 0,
              delta: {
                role: 'assistant',
                tool_calls: [{ index: 0, id: toolCall.id, type: 'function', function: toolCall.function }],
              },
              finish_reason: null,
            }],
          }));
          res.write(sseChunk({ id, object: 'chat.completion.chunk', choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }] }));
          res.write('data: [DONE]\n\n');
          res.end();
          return;
        }

        res.write(sseChunk({ id, object: 'chat.completion.chunk', choices: [{ index: 0, delta: { role: 'assistant', content: 'OK' }, finish_reason: null }] }));
        res.write(sseChunk({ id, object: 'chat.completion.chunk', choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] }));
        res.write('data: [DONE]\n\n');
        res.end();
      });
      return;
    }
    res.writeHead(404);
    res.end();
  });
  return new Promise((resolve) => {
    srv.listen(port, '127.0.0.1', () => resolve({ srv, close: () => srv.close() }));
  });
}

async function waitUntilUp(url, timeoutMs = 45000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    try {
      const r = await fetch(url);
      if (r.ok) return;
    } catch {}
    await new Promise((r) => setTimeout(r, 400));
  }
  throw new Error(`Engine did not come up at ${url} within ${timeoutMs}ms`);
}

function startEngine(cp, homeDir, gwPort) {
  const logPath = path.join(EVIDENCE_DIR, `engine-${gwPort}.log`);
  const logFd = fs.openSync(logPath, 'a');
  const child = spawn(
    'java',
    ['-Dnebflow.start.foreground=true', '-Dstand.webdist=dev', '-cp', cp, 'nebflow.Main', '--home', homeDir, '--port', String(gwPort), '--no-browser', 'start'],
    {
      cwd: REPO_ROOT,
      stdio: ['ignore', logFd, logFd],
      windowsHide: true,
    }
  );
  return {
    child,
    stop: () =>
      new Promise((resolve) => {
        if (child.killed || child.exitCode !== null) {
          fs.closeSync(logFd);
          return resolve();
        }
        child.once('exit', () => {
          try { fs.closeSync(logFd); } catch {}
          resolve();
        });
        child.kill('SIGTERM');
        setTimeout(() => {
          try { child.kill('SIGKILL'); } catch {}
          resolve();
        }, 5000);
      }),
  };
}

async function mintAuthedUrl(gwPort, authToken) {
  const r = await fetch(`http://127.0.0.1:${gwPort}/api/auth/console-ticket`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${authToken}` },
  });
  if (!r.ok) throw new Error(`console-ticket HTTP ${r.status}`);
  const j = await r.json();
  return `http://127.0.0.1:${gwPort}/?ticket=${encodeURIComponent(j.ticket)}`;
}

async function attachIsolatedStatusRoute(ctx) {
  await ctx.route('**/api/neblink/status', async (route) => {
    try {
      const resp = await route.fetch();
      const json = await resp.json();
      json.enrollIsolated = true;
      await route.fulfill({ response: resp, json });
    } catch {
      await route.abort().catch(() => {});
    }
  });
}

async function createAndSelectBotSession(page, gwPort, authToken, name = 'Email Bot') {
  const r = await fetch(`http://127.0.0.1:${gwPort}/api/sessions`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${authToken}`,
    },
    body: JSON.stringify({ name, agentName: 'e2e-bot' }),
  });
  if (!r.ok) throw new Error(`createSession HTTP ${r.status}`);
  const meta = await r.json();
  page.on('pageerror', (err) => console.error('PAGEERROR:', err.message));
  page.on('console', (msg) => {
    if (msg.type() === 'error') console.error('CONSOLE_ERR:', msg.text());
  });
  page.on('websocket', (ws) => {
    ws.on('framereceived', (f) => {
      const s = String(f.payload || '');
      if (s.includes('mcpCard')) console.log('WS_IN:', s.slice(0, 200));
    });
  });
  await page.goto(await mintAuthedUrl(gwPort, authToken), { waitUntil: 'domcontentloaded' });
  await page.locator('#input').waitFor({ state: 'visible', timeout: 20000 });
  await page.evaluate(async (sid) => {
    const { switchToSession } = await import('/js/sidebar.js');
    switchToSession(sid);
  }, meta.id);
  await page.waitForTimeout(400);
  return meta.id;
}

async function sendPrompt(page, text) {
  const input = page.locator('#input');
  await input.waitFor({ state: 'visible', timeout: 15000 });
  await input.fill(text);
  await input.press('Enter');
}

async function checkCardButtonGeometry(page, cardSelector, viewportWidth) {
  const metrics = await page.evaluate(({ sel, vw }) => {
    const card = document.querySelector(sel);
    if (!card) return { error: 'card not found' };
    const cardRect = card.getBoundingClientRect();
    const btns = [...card.querySelectorAll('.mcp-card__btn')].map((b) => {
      const r = b.getBoundingClientRect();
      return {
        text: b.textContent.trim(),
        height: r.height,
        width: r.width,
        scrollWidth: b.scrollWidth,
        clientWidth: b.clientWidth,
        truncated: b.scrollWidth > b.clientWidth + 1,
      };
    });
    return {
      cardWidth: cardRect.width,
      cardScrollWidth: card.scrollWidth,
      overflowX: cardRect.right > vw + 1,
      btns,
    };
  }, { sel: cardSelector, vw: viewportWidth });
  assert(!metrics.error, metrics.error);
  assert(!metrics.overflowX, `Card overflows viewport ${viewportWidth}: width=${metrics.cardWidth}`);
  assert(metrics.btns.length >= 2, `Expected >=2 buttons, got ${metrics.btns.length}`);
  for (const b of metrics.btns) {
    assert(b.height >= 44, `Button "${b.text}" height ${b.height} < 44px`);
    assert(!b.truncated, `Button "${b.text}" truncated: scrollWidth=${b.scrollWidth} > clientWidth=${b.clientWidth}`);
    assert(b.text.length > 0, 'Button text is empty');
  }
  return metrics;
}

async function run() {
  fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
  const cp = fs.readFileSync(CP_FILE, 'utf8').trim();
  const inboxPort = await freePort();
  const llmPort = await freePort();
  const gwPort = await freePort();
  const homeDir = path.join(EVIDENCE_DIR, `e2e-home-${Date.now()}`);
  fs.mkdirSync(homeDir, { recursive: true });

  const nebflowJson = {
    llm: {
      providers: {
        fake: {
          baseUrl: `http://127.0.0.1:${llmPort}/v1`,
          apiKey: 'fake-key',
          protocol: 'openai',
          models: [{ id: 'fake-model', name: 'Fake Model', contextWindow: 128000 }],
        },
      },
      fallback: { preferred: 'fake/fake-model' },
    },
    mcpServers: {
      email: {
        command: 'python',
        args: [path.join(REPO_ROOT, 'tests/fixtures/mcp-email-plugin/email_mcp_server.py')],
        env: {
          EMAIL_FAKE_INBOX_URL: `http://127.0.0.1:${inboxPort}/inbox`,
          EMAIL_CARD_TIMEOUT_SEC: '600',
        },
      },
      ping: {
        command: 'python',
        args: [path.join(REPO_ROOT, 'tests/fixtures/mcp-email-plugin/ping_mcp_server.py')],
      },
    },
  };
  fs.writeFileSync(path.join(homeDir, 'stand.json'), JSON.stringify(nebflowJson, null, 2));
  fs.writeFileSync(path.join(homeDir, 'onboarding.json'), JSON.stringify({ state: 'skipped' }) + '\n');

  const botDir = path.join(homeDir, 'agents', 'e2e-bot');
  fs.mkdirSync(botDir, { recursive: true });
  fs.writeFileSync(
    path.join(botDir, 'agent.json'),
    JSON.stringify({
      name: 'e2e-bot',
      displayName: 'Email Bot',
      description: 'E2E test bot with email and ping MCP servers',
      tools: ['*'],
      mcpServers: ['email', 'ping'],
    }, null, 2)
  );
  fs.writeFileSync(path.join(botDir, 'system.md'), 'You are an E2E test bot.\n');

  const inbox = await startFakeInboxServer(inboxPort);
  const llm = await startFakeLlmServer(llmPort);
  let engine = startEngine(cp, homeDir, gwPort);
  const probeUrl = `http://127.0.0.1:${gwPort}/`;
  const report = { tests: [], screenshots: [], videos: [] };

  let browser;
  try {
    console.log(`Waiting for isolated engine on ${probeUrl}...`);
    await waitUntilUp(probeUrl, 90000);
    const authToken = JSON.parse(fs.readFileSync(path.join(homeDir, 'auth.json'), 'utf8'));
    console.log('Engine is up (auth token loaded)!');

    browser = await chromium.launch({ headless: true });

    // -------------------------------------------------------------------------
    // 1. Desktop 1280x800: Happy path + 3-state screenshots + video + geometry
    // -------------------------------------------------------------------------
    {
      const videoTmpDir = path.join(EVIDENCE_DIR, 'video-tmp-desktop');
      fs.mkdirSync(videoTmpDir, { recursive: true });
      const ctx = await browser.newContext({
        viewport: { width: 1280, height: 800 },
        recordVideo: { dir: videoTmpDir, size: { width: 1280, height: 800 } },
      });
      await attachIsolatedStatusRoute(ctx);
      const page = await ctx.newPage();
      const activeSid = await createAndSelectBotSession(page, gwPort, authToken, 'E2E Bot');
      await sendPrompt(page, 'E2E_SEND_EMAIL');

      const card = page.locator('.mcp-card[data-status="pending"]').last();
      await card.waitFor({ state: 'visible', timeout: 25000 });
      await card.scrollIntoViewIfNeeded();
      await page.waitForTimeout(300);

      // State 1 screenshot
      const s1 = path.join(EVIDENCE_DIR, 'desktop-state1-pending.png');
      await card.screenshot({ path: s1 });
      report.screenshots.push(s1);
      const geomDesktop = await checkCardButtonGeometry(page, '.mcp-card[data-status="pending"]', 1280);

      // Edit subject & add recipient -> State 2
      const subjInput = card.locator('[data-field-key="subject"] input');
      await subjInput.fill('项目周报（已修订）');
      const emailInput = card.locator('[data-field-key="to"] .mcp-card__email-input');
      await emailInput.fill('bob@example.com');
      await emailInput.press('Enter');
      await page.waitForTimeout(200);

      const state2 = await card.getAttribute('data-state');
      assert(state2 === 'modified', `Expected data-state=modified, got ${state2}`);
      const bannerText = await card.locator('.mcp-card__diff-summary').textContent();
      assert(bannerText.includes('已修改 2 项'), `Expected diff banner '已修改 2 项', got ${bannerText}`);

      const s2 = path.join(EVIDENCE_DIR, 'desktop-state2-modified.png');
      await card.screenshot({ path: s2 });
      report.screenshots.push(s2);

      // Confirm -> State 3
      await card.locator('button[data-action-id="confirm"]').click();
      await page.locator('.mcp-card[data-status="confirmed"]').last().waitFor({ state: 'visible', timeout: 15000 });
      await page.waitForTimeout(400);

      const s3 = path.join(EVIDENCE_DIR, 'desktop-state3-confirmed.png');
      await page.locator('.mcp-card[data-status="confirmed"]').last().screenshot({ path: s3 });
      report.screenshots.push(s3);

      assert(inbox.deliveries.length === 1, `Expected 1 email delivered, got ${inbox.deliveries.length}`);
      const d0 = inbox.deliveries[0];
      assert(d0.finalValues.subject === '项目周报（已修订）', `Unexpected subject: ${d0.finalValues.subject}`);
      assert(d0.finalValues.to.includes('bob@example.com'), 'Missing bob@example.com');
      assert(d0.diff.changedCount === 2, `Expected changedCount=2, got ${d0.diff.changedCount}`);

      // Reload & verify history re-rendering
      await page.reload({ waitUntil: 'domcontentloaded' });
      await page.locator('#input').waitFor({ state: 'visible', timeout: 20000 });
      await page.evaluate(async (sid) => {
        const { switchToSession } = await import('/js/sidebar.js');
        switchToSession(sid);
      }, activeSid);
      await page.locator('.mcp-card[data-status="confirmed"]').last().waitFor({ state: 'visible', timeout: 15000 });
      const reloadedText = await page.locator('.mcp-card[data-status="confirmed"]').last().textContent();
      assert(reloadedText.includes('项目周报（已修订）'), 'Reloaded card missing edited subject');

      const vPath = await page.video().path();
      await ctx.close();
      const desktopVid = path.join(EVIDENCE_DIR, 'desktop-happy-path.webm');
      fs.renameSync(vPath, desktopVid);
      fs.rmSync(videoTmpDir, { recursive: true, force: true });
      report.videos.push(desktopVid);
      report.tests.push({ name: 'desktop_happy_path_and_history_reload', ok: true, geomDesktop });
      console.log('PASS: Desktop happy path + 3-state screenshots + video + history reload');
    }

    // -------------------------------------------------------------------------
    // 2. Mobile 390x844: Happy path + 3-state screenshots + video + geometry
    // -------------------------------------------------------------------------
    {
      inbox.deliveries.length = 0;
      const videoTmpDir = path.join(EVIDENCE_DIR, 'video-tmp-mobile');
      fs.mkdirSync(videoTmpDir, { recursive: true });
      const ctx = await browser.newContext({
        viewport: { width: 390, height: 844 },
        recordVideo: { dir: videoTmpDir, size: { width: 390, height: 844 } },
      });
      await attachIsolatedStatusRoute(ctx);
      const page = await ctx.newPage();
      const activeSid = await createAndSelectBotSession(page, gwPort, authToken, 'E2E Bot');
      await sendPrompt(page, 'E2E_SEND_EMAIL');

      const card = page.locator('.mcp-card[data-status="pending"]').last();
      await card.waitFor({ state: 'visible', timeout: 25000 });
      await card.scrollIntoViewIfNeeded();
      await page.waitForTimeout(300);

      const ms1 = path.join(EVIDENCE_DIR, 'mobile-state1-pending.png');
      await card.screenshot({ path: ms1 });
      report.screenshots.push(ms1);
      const geomMobile = await checkCardButtonGeometry(page, '.mcp-card[data-status="pending"]', 390);

      await card.locator('[data-field-key="subject"] input').fill('移动端修订主题');
      await page.waitForTimeout(200);
      await page.evaluate(() => {
        const chat = document.getElementById('chat');
        if (chat) chat.scrollTop = chat.scrollHeight;
      });
      await page.waitForTimeout(250);
      const mobileBottomCheck = await page.evaluate(() => {
        const cards = document.querySelectorAll('.mcp-card[data-status="pending"]');
        const c = cards[cards.length - 1];
        const inputArea = document.getElementById('input-area');
        const inputTop = inputArea ? inputArea.getBoundingClientRect().top : window.innerHeight;
        const btns = Array.from(c.querySelectorAll('.mcp-card__btn'));
        const btnBoxes = btns.map((b) => {
          const r = b.getBoundingClientRect();
          return { text: b.textContent.trim(), top: r.top, bottom: r.bottom, height: r.height };
        });
        return { inputTop, btnBoxes };
      });
      for (const b of mobileBottomCheck.btnBoxes) {
        assert(b.height >= 44, `Mobile modified button "${b.text}" height ${b.height} < 44`);
        assert(b.bottom <= mobileBottomCheck.inputTop, `Mobile modified button "${b.text}" bottom ${b.bottom} overlaps input bar top ${mobileBottomCheck.inputTop}`);
      }
      const ms2 = path.join(EVIDENCE_DIR, 'mobile-state2-modified.png');
      await card.screenshot({ path: ms2 });
      report.screenshots.push(ms2);

      await card.locator('button[data-action-id="confirm"]').click();
      await page.locator('.mcp-card[data-status="confirmed"]').last().waitFor({ state: 'visible', timeout: 15000 });
      await page.waitForTimeout(400);

      const ms3 = path.join(EVIDENCE_DIR, 'mobile-state3-confirmed.png');
      await page.locator('.mcp-card[data-status="confirmed"]').last().screenshot({ path: ms3 });
      report.screenshots.push(ms3);

      assert(inbox.deliveries.length === 1, 'Mobile confirm did not deliver email');
      const vPath = await page.video().path();
      await ctx.close();
      const mobileVid = path.join(EVIDENCE_DIR, 'mobile-happy-path.webm');
      fs.renameSync(vPath, mobileVid);
      fs.rmSync(videoTmpDir, { recursive: true, force: true });
      report.videos.push(mobileVid);
      report.tests.push({ name: 'mobile_390_happy_path', ok: true, geomMobile });
      console.log('PASS: Mobile 390x844 happy path + 3-state screenshots + video');
    }

    // -------------------------------------------------------------------------
    // 3. Cancel + Validation Error + Short Timeout + Malformed + Normal Ping
    // -------------------------------------------------------------------------
    {
      const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
      await attachIsolatedStatusRoute(ctx);
      const page = await ctx.newPage();
      const activeSid = await createAndSelectBotSession(page, gwPort, authToken, 'E2E Bot');

      // Cancel + negative control (0 deliveries)
      inbox.deliveries.length = 0;
      await sendPrompt(page, 'E2E_SEND_EMAIL');
      const cardCancel = page.locator('.mcp-card[data-status="pending"]').last();
      await cardCancel.waitFor({ state: 'visible', timeout: 25000 });
      await cardCancel.locator('button[data-action-id="cancel"]').click();
      await page.locator('.mcp-card[data-status="cancelled"]').last().waitFor({ state: 'visible', timeout: 15000 });
      await page.locator('text=用户已取消发送邮件').last().waitFor({ state: 'visible', timeout: 15000 });
      await page.waitForTimeout(300);
      assert(inbox.deliveries.length === 0, 'Negative control failed: cancel delivered email');
      report.tests.push({ name: 'cancel_and_negative_control', ok: true });
      console.log('PASS: Cancel + negative control');

      // Invalid submission (empty required subject)
      await sendPrompt(page, 'E2E_SEND_EMAIL');
      const cardErr = page.locator('.mcp-card[data-status="pending"]').last();
      await cardErr.waitFor({ state: 'visible', timeout: 25000 });
      await cardErr.locator('[data-field-key="subject"] input').fill('   ');
      await cardErr.locator('button[data-action-id="confirm"]').click();
      await cardErr.locator('.mcp-card__error.is-visible').waitFor({ state: 'visible', timeout: 10000 });
      assert((await cardErr.getAttribute('data-status')) === 'pending', 'Invalid submit should keep card pending');
      assert(inbox.deliveries.length === 0, 'Negative control failed: invalid submit delivered email');
      // Cancel to conclude the suspended turn before the next prompt
      await cardErr.locator('button[data-action-id="cancel"]').click();
      await page.locator('.mcp-card[data-status="cancelled"]').last().waitFor({ state: 'visible', timeout: 15000 });
      await page.locator('text=用户已取消发送邮件').last().waitFor({ state: 'visible', timeout: 15000 });
      await page.waitForTimeout(300);
      report.tests.push({ name: 'invalid_submit_error_and_negative_control', ok: true });
      console.log('PASS: Invalid submit validation error + negative control');

      // Short timeout (2s)
      await sendPrompt(page, 'E2E_SHORT_TIMEOUT');
      const cardTimeout = page.locator('.mcp-card[data-status="pending"]').last();
      await cardTimeout.waitFor({ state: 'visible', timeout: 25000 });
      await page.locator('.mcp-card[data-status="expired"]').last().waitFor({ state: 'visible', timeout: 10000 });
      await page.waitForTimeout(800);
      assert(inbox.deliveries.length === 0, 'Negative control failed: expired card delivered email');
      report.tests.push({ name: 'short_timeout_and_negative_control', ok: true });
      console.log('PASS: Short timeout + negative control');

      // Malformed card
      const cardCountBeforeMalformed = await page.locator('.mcp-card').count();
      await sendPrompt(page, 'E2E_MALFORMED');
      await page.waitForTimeout(2000);
      const cardCountAfterMalformed = await page.locator('.mcp-card').count();
      assert(cardCountAfterMalformed === cardCountBeforeMalformed, 'Malformed card should not render .mcp-card');
      report.tests.push({ name: 'malformed_card_rejected', ok: true });
      console.log('PASS: Malformed card rejected cleanly');

      // Normal MCP tool (ping)
      const cardCountBeforePing = await page.locator('.mcp-card').count();
      await sendPrompt(page, 'E2E_PING');
      await page.locator('text=hello-mcp').last().waitFor({ state: 'attached', timeout: 15000 });
      await page.waitForTimeout(300);
      const cardCountAfterPing = await page.locator('.mcp-card').count();
      assert(cardCountAfterPing === cardCountBeforePing, 'Normal MCP tool should not render .mcp-card');
      report.tests.push({ name: 'normal_mcp_tool_compat', ok: true });
      console.log('PASS: Normal MCP tool compatibility');

      // Forged diff from frontend must be ignored; host recomputes authoritative diff
      inbox.deliveries.length = 0;
      await sendPrompt(page, 'E2E_SEND_EMAIL');
      const cardTamper = page.locator('.mcp-card[data-status="pending"]').last();
      await cardTamper.waitFor({ state: 'visible', timeout: 25000 });
      const tamperReqId = await cardTamper.getAttribute('data-mcp-card-id');
      const origBody = await cardTamper.locator('[data-field-key="body"] textarea').inputValue();
      const origChips = await cardTamper.locator('[data-field-key="to"] .mcp-card__email-chip span:first-child').allTextContents();
      await page.evaluate(async ({ reqId, sid, toList, bodyVal }) => {
        const { sendWs } = await import('/js/ws.js');
        sendWs({
          type: 'mcpCardAction',
          requestId: reqId,
          sessionId: sid,
          decision: 'confirm',
          finalValues: {
            to: toList,
            cc: [],
            subject: '权威重算主题',
            body: bodyVal,
          },
          diff: {
            changedCount: 99,
            fields: [{ key: 'body', before: 'fake', after: 'tampered' }],
          },
        });
      }, { reqId: tamperReqId, sid: activeSid, toList: origChips, bodyVal: origBody });
      await page.locator(`.mcp-card[data-mcp-card-id="${tamperReqId}"][data-status="confirmed"]`).waitFor({ state: 'visible', timeout: 15000 });
      assert(inbox.deliveries.length === 1, `Expected 1 email on tampered diff submit, got ${inbox.deliveries.length}`);
      const dTamper = inbox.deliveries[0];
      assert(dTamper.diff.changedCount === 1, `Expected host-recomputed changedCount=1, got ${dTamper.diff.changedCount}`);
      const diffKeys = Object.keys(dTamper.diff.fields || {});
      assert(diffKeys.length === 1 && diffKeys[0] === 'subject', `Expected only subject diff, got ${JSON.stringify(dTamper.diff)}`);
      assert(dTamper.diff.fields.subject.after === '权威重算主题', `Expected diff after=权威重算主题, got ${dTamper.diff.fields.subject.after}`);
      report.tests.push({ name: 'forged_diff_authoritative_recompute', ok: true });
      console.log('PASS: Forged diff ignored; host recomputed authoritative diff');

      await ctx.close();
    }

    // -------------------------------------------------------------------------
    // 4. Post-restart persistence & confirmation
    // -------------------------------------------------------------------------
    {
      inbox.deliveries.length = 0;
      const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
      await attachIsolatedStatusRoute(ctx);
      const page = await ctx.newPage();
      const activeSid = await createAndSelectBotSession(page, gwPort, authToken, 'E2E Bot');
      await sendPrompt(page, 'E2E_RESTART_CARD');
      const card = page.locator('.mcp-card[data-status="pending"]').last();
      await card.waitFor({ state: 'visible', timeout: 25000 });
      const reqId = await card.getAttribute('data-mcp-card-id');

      console.log(`Restarting isolated engine with pending card ${reqId}...`);
      await engine.stop();
      engine = startEngine(cp, homeDir, gwPort);
      await waitUntilUp(probeUrl, 60000);
      console.log('Engine restarted!');

      await page.goto(await mintAuthedUrl(gwPort, authToken), { waitUntil: 'domcontentloaded' });
      await page.locator('#input').waitFor({ state: 'visible', timeout: 20000 });
      await page.evaluate(async (sid) => {
        const { switchToSession } = await import('/js/sidebar.js');
        switchToSession(sid);
      }, activeSid);
      const restoredCard = page.locator(`.mcp-card[data-mcp-card-id="${reqId}"]`);
      await restoredCard.waitFor({ state: 'visible', timeout: 20000 });
      assert((await restoredCard.getAttribute('data-status')) === 'pending', 'Restored card should remain pending');

      await restoredCard.locator('[data-field-key="subject"] input').fill('重启后已确认');
      await restoredCard.locator('button[data-action-id="confirm"]').click();
      await page.locator(`.mcp-card[data-mcp-card-id="${reqId}"][data-status="confirmed"]`).waitFor({ state: 'visible', timeout: 15000 });
      assert(inbox.deliveries.length === 1, 'Post-restart confirm did not deliver email');
      assert(inbox.deliveries[0].finalValues.subject === '重启后已确认', 'Post-restart edited subject mismatch');
      report.tests.push({ name: 'post_restart_confirm', ok: true, reqId });
      console.log('PASS: Post-restart persistence & confirm');
      await ctx.close();
    }

    fs.writeFileSync(path.join(EVIDENCE_DIR, 'e2e-report.json'), JSON.stringify(report, null, 2));
    console.log('\nALL E2E CHECKS PASSED! Report saved to D:/stand-tmp/stand-mcp-card/e2e-report.json');
  } finally {
    if (browser) await browser.close();
    await engine.stop();
    inbox.close();
    llm.close();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
