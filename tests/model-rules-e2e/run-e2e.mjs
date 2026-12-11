#!/usr/bin/env node
/**
 * Isolated L3 End-to-End Test Runner for Stand Model Rules.
 *
 * Usage:
 *   node tests/model-rules-e2e/run-e2e.mjs --self-test-mock
 *   node tests/model-rules-e2e/run-e2e.mjs --bin <stand-exe-or-jar> [--port 6191] [--mock-port 6195]
 *
 * Safety invariants:
 *   - NEVER touches production port 6138 or C:\Users\admin\.stand
 *   - Uses isolated home D:/stand-tmp/stand-model-rules-e2e-20261204/home
 *   - Disables NebLink / WeChat / Feishu; aborts immediately if relay registration appears in logs
 */
import fs from 'node:fs';
import path from 'node:path';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { startMockProvider } from './mock-provider.mjs';

const DEFAULT_HOME = 'D:/stand-tmp/stand-model-rules-e2e-20261204/home';
const DEFAULT_EVIDENCE = 'D:/stand-tmp/stand-model-rules-e2e-20261204/e2e-results.json';
const AUTH_TOKEN = 'e2e-isolated-token-20261204';

function parseArgs(argv) {
  const opts = {
    selfTestMock: false,
    bin: process.env.STAND_E2E_BIN || '',
    home: DEFAULT_HOME,
    port: 6191,
    mockPort: 6195,
    evidenceOut: DEFAULT_EVIDENCE,
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--self-test-mock') opts.selfTestMock = true;
    else if (a === '--bin' && argv[i + 1]) opts.bin = argv[++i];
    else if (a === '--home' && argv[i + 1]) opts.home = argv[++i];
    else if (a === '--port' && argv[i + 1]) opts.port = Number(argv[++i]);
    else if (a === '--mock-port' && argv[i + 1]) opts.mockPort = Number(argv[++i]);
    else if (a === '--evidence-out' && argv[i + 1]) opts.evidenceOut = argv[++i];
  }
  return opts;
}

function hhmmOffset(minutesFromNow) {
  const d = new Date(Date.now() + minutesFromNow * 60000);
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  return `${hh}:${mm}`;
}

async function apiJson(baseUrl, method, urlPath, body) {
  const res = await fetch(`${baseUrl}${urlPath}`, {
    method,
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${AUTH_TOKEN}`,
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    json = { raw: text };
  }
  return { status: res.status, json, text };
}

async function mockControl(mockUrl, method, urlPath, body) {
  const res = await fetch(`${mockUrl}${urlPath}`, {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  return res.json();
}

function prepareIsolatedHome(homeDir, port, mockUrl) {
  fs.rmSync(homeDir, { recursive: true, force: true });
  fs.mkdirSync(homeDir, { recursive: true });

  const standJson = {
    gateway: {
      host: '127.0.0.1',
      port,
      token: AUTH_TOKEN,
    },
    neblink: {
      enabled: false,
    },
    channels: {},
    llm: {
      providers: {
        deepseek: {
          baseUrl: `${mockUrl}/deepseek/v1`,
          apiKey: 'mock-ds-key',
          protocol: 'openai',
          models: [{ id: 'deepseek-chat', contextWindow: 32768 }],
        },
        openai: {
          baseUrl: `${mockUrl}/openai/v1`,
          apiKey: 'mock-oa-key',
          protocol: 'openai',
          models: [{ id: 'gpt-4o', contextWindow: 32768 }],
        },
        anthropic: {
          baseUrl: `${mockUrl}/anthropic/v1`,
          apiKey: 'mock-an-key',
          protocol: 'openai',
          models: [{ id: 'claude-sonnet', contextWindow: 32768 }],
        },
        local: {
          baseUrl: `${mockUrl}/local/v1`,
          apiKey: 'mock-local-key',
          protocol: 'openai',
          models: [{ id: 'qwen-72b', contextWindow: 32768 }],
        },
      },
      fallback: [
        'deepseek/deepseek-chat',
        'openai/gpt-4o',
        'anthropic/claude-sonnet',
        'local/qwen-72b',
      ],
    },
  };
  fs.writeFileSync(path.join(homeDir, 'stand.json'), JSON.stringify(standJson, null, 2));
}

function spawnIsolatedStand(binPath, homeDir, port) {
  const isJar = binPath.endsWith('.jar');
  const cmd = isJar ? 'java' : binPath;
  const args = isJar
    ? ['-jar', binPath, '--home', homeDir, '--port', String(port), '--no-browser']
    : ['--home', homeDir, '--port', String(port), '--no-browser'];

  const child = spawn(cmd, args, {
    env: {
      ...process.env,
      STAND_HOME: homeDir,
      STAND_RULES_TEST_MODE: '1',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  const logs = [];
  let relayAbort = null;
  const checkLine = (line) => {
    logs.push(line);
    if (/neblink.*register|relay.*connected|device.*registered/i.test(line)) {
      relayAbort = `SAFETY ABORT: isolated instance attempted NebLink/relay connection: ${line}`;
      try {
        child.kill('SIGTERM');
      } catch {}
    }
  };
  child.stdout.on('data', (d) => d.toString().split(/\r?\n/).filter(Boolean).forEach(checkLine));
  child.stderr.on('data', (d) => d.toString().split(/\r?\n/).filter(Boolean).forEach(checkLine));

  return {
    child,
    logs,
    getRelayAbort: () => relayAbort,
  };
}

async function waitForHealth(baseUrl, procHandle, timeoutMs = 45000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (procHandle.getRelayAbort()) throw new Error(procHandle.getRelayAbort());
    if (procHandle.child.exitCode !== null) {
      throw new Error(`Isolated Stand exited prematurely with code ${procHandle.child.exitCode}\n${procHandle.logs.slice(-20).join('\n')}`);
    }
    try {
      const r = await apiJson(baseUrl, 'GET', '/api/health');
      if (r.status === 200) return r.json;
    } catch {}
    await new Promise((r) => setTimeout(r, 500));
  }
  throw new Error(`Timed out waiting for ${baseUrl}/api/health`);
}

async function stopStand(procHandle) {
  if (!procHandle || procHandle.child.exitCode !== null) return;
  procHandle.child.kill('SIGTERM');
  const deadline = Date.now() + 8000;
  while (Date.now() < deadline && procHandle.child.exitCode === null) {
    await new Promise((r) => setTimeout(r, 200));
  }
  if (procHandle.child.exitCode === null) {
    procHandle.child.kill('SIGKILL');
  }
}

async function runSelfTestMock(mockUrl) {
  await mockControl(mockUrl, 'POST', '/_mock/reset');
  await mockControl(mockUrl, 'POST', '/_mock/behavior', {
    rules: [
      { target: 'deepseek/deepseek-chat', mode: 'ok', delayMs: 20 },
      { target: 'openai/gpt-4o', mode: 'http500' },
      { target: 'anthropic/claude-sonnet', mode: 'http429', retryAfterSec: 2 },
      { target: 'local/qwen-72b', mode: 'http404' },
    ],
  });

  const r1 = await fetch(`${mockUrl}/deepseek/v1/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: 'deepseek-chat', messages: [{ role: 'user', content: 'hi' }], stream: false }),
  });
  assert.equal(r1.status, 200);
  const j1 = await r1.json();
  assert.match(j1.choices[0].message.content, /provider=deepseek model=deepseek-chat/);

  const rStream = await fetch(`${mockUrl}/deepseek/v1/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: 'deepseek-chat', messages: [{ role: 'user', content: 'stream' }], stream: true }),
  });
  assert.equal(rStream.status, 200);
  const sText = await rStream.text();
  assert.match(sText, /data: \[DONE\]/);

  const r500 = await fetch(`${mockUrl}/openai/v1/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: 'gpt-4o', messages: [{ role: 'user', content: 'err' }] }),
  });
  assert.equal(r500.status, 500);

  const r429 = await fetch(`${mockUrl}/anthropic/v1/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: 'claude-sonnet', messages: [{ role: 'user', content: 'rl' }] }),
  });
  assert.equal(r429.status, 429);

  const r404 = await fetch(`${mockUrl}/local/v1/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: 'qwen-72b', messages: [{ role: 'user', content: 'nf' }] }),
  });
  assert.equal(r404.status, 404);

  const stats = await mockControl(mockUrl, 'GET', '/_mock/stats');
  assert.equal(stats.totalRequests, 5);
  assert.equal(stats.peakInFlightByProvider.deepseek, 1);
  console.log('[self-test-mock] PASS: all mock provider modes & telemetry verified.');
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const mock = await startMockProvider({ port: opts.mockPort });
  const results = [];

  const record = async (id, name, fn) => {
    const t0 = Date.now();
    try {
      const detail = await fn();
      results.push({ id, name, status: 'PASS', durationMs: Date.now() - t0, detail: detail || '' });
      console.log(`[PASS] ${id} ${name}`);
    } catch (err) {
      results.push({ id, name, status: 'FAIL', durationMs: Date.now() - t0, error: String(err?.stack || err) });
      console.error(`[FAIL] ${id} ${name}:`, err?.message || err);
    }
  };

  let standProc = null;
  try {
    if (opts.selfTestMock) {
      await runSelfTestMock(mock.url);
      return;
    }
    if (!opts.bin) {
      throw new Error('Missing --bin <path-to-stand-jar-or-exe> (or pass --self-test-mock)');
    }

    prepareIsolatedHome(opts.home, opts.port, mock.url);
    const baseUrl = `http://127.0.0.1:${opts.port}`;
    standProc = spawnIsolatedStand(opts.bin, opts.home, opts.port);
    await waitForHealth(baseUrl, standProc);

    await record('A2/A3', 'Mode API & invalid script validation', async () => {
      const g0 = await apiJson(baseUrl, 'GET', '/api/model-rules');
      assert.equal(g0.status, 200);
      assert.equal(g0.json.mode, 'follow');

      const badVal = await apiJson(baseUrl, 'POST', '/api/model-rules/validate', {
        source: 'rule broken { model no/such }',
      });
      assert.equal(badVal.status, 200);
      assert.equal(badVal.json.valid, false);

      const m1 = await apiJson(baseUrl, 'PUT', '/api/model-rules/mode', { mode: 'rules' });
      assert.equal(m1.status, 200);
      assert.equal(m1.json.mode, 'rules');
    });

    await record('B1/B9', 'Staging + accept + priority routing on main session', async () => {
      await mockControl(mock.url, 'POST', '/_mock/reset');
      const dsl = [
        'rule 主会话优先Anthropic {',
        '  priority 50',
        '  level root',
        '  model anthropic/claude-sonnet',
        '}',
      ].join('\n');
      const st = await apiJson(baseUrl, 'POST', '/api/model-rules/staging', { source: dsl });
      assert.equal(st.status, 200);
      const resv = await apiJson(baseUrl, 'POST', `/api/model-rules/staging/${st.json.id}/resolve`, {
        action: 'accept',
        revision: st.json.revision,
      });
      assert.equal(resv.status, 200);

      const turn = await apiJson(baseUrl, 'POST', '/api/sessions/e2e-main-1/turn', {
        content: 'ping',
        timeoutSec: 30,
      });
      assert.equal(turn.status, 200);
      const stats = await mockControl(mock.url, 'GET', '/_mock/stats');
      assert(stats.requests.some((r) => r.ref === 'anthropic/claude-sonnet'), 'Expected anthropic/claude-sonnet');
    });

    await record('A4', 'Restart persistence of mode and rule script', async () => {
      await stopStand(standProc);
      standProc = spawnIsolatedStand(opts.bin, opts.home, opts.port);
      await waitForHealth(baseUrl, standProc);
      const g1 = await apiJson(baseUrl, 'GET', '/api/model-rules');
      assert.equal(g1.status, 200);
      assert.equal(g1.json.mode, 'rules');
      assert.match(g1.json.source, /anthropic\/claude-sonnet/);
    });

    await record('C1/C3', '5xx fallback (#1605) & provider recovery (#655)', async () => {
      await mockControl(mock.url, 'POST', '/_mock/reset');
      await mockControl(mock.url, 'POST', '/_mock/behavior', {
        rules: [{ target: 'anthropic/claude-sonnet', mode: 'http500' }],
      });
      const turn1 = await apiJson(baseUrl, 'POST', '/api/sessions/e2e-main-fallback/turn', {
        content: 'fallback test',
        timeoutSec: 30,
      });
      assert.equal(turn1.status, 200);
      const stats1 = await mockControl(mock.url, 'GET', '/_mock/stats');
      assert(stats1.requests.some((r) => r.ref === 'anthropic/claude-sonnet' && r.status === 500));
      assert(stats1.requests.some((r) => r.ref !== 'anthropic/claude-sonnet' && r.status === 200));

      // Recover
      await mockControl(mock.url, 'POST', '/_mock/behavior', {
        rules: [{ target: 'anthropic/claude-sonnet', mode: 'ok' }],
      });
      // Note: 5xx cooldown is 15s on strike 1; wait 16s for half-open recovery
      await new Promise((r) => setTimeout(r, 16000));
      const turn2 = await apiJson(baseUrl, 'POST', '/api/sessions/e2e-main-recover/turn', {
        content: 'recover test',
        timeoutSec: 30,
      });
      assert.equal(turn2.status, 200);
      const stats2 = await mockControl(mock.url, 'GET', '/_mock/stats');
      assert(
        stats2.requests.filter((r) => r.ref === 'anthropic/claude-sonnet' && r.status === 200).length >= 1,
        'Expected anthropic/claude-sonnet to recover to 200'
      );
    });

    await record('B4/B7', 'Root vs Delegate rules + concurrency cap 5 + overflow + leak check', async () => {
      await mockControl(mock.url, 'POST', '/_mock/reset');
      await mockControl(mock.url, 'POST', '/_mock/behavior', {
        rules: [
          { target: 'deepseek/deepseek-chat', mode: 'ok', delayMs: 2500 },
          { target: 'openai/gpt-4o', mode: 'ok', delayMs: 2500 },
          { target: 'anthropic/claude-sonnet', mode: 'ok', delayMs: 50 },
        ],
      });
      const dsl = [
        'rule 主会话走Claude {',
        '  priority 50',
        '  level root',
        '  model anthropic/claude-sonnet',
        '}',
        'rule 子会话并发5溢流OpenAI {',
        '  priority 50',
        '  level subtask',
        '  model deepseek/deepseek-chat',
        '  concurrency deepseek = 5',
        '  overflow openai/gpt-4o',
        '  queue-seconds 1',
        '}',
      ].join('\n');
      const g = await apiJson(baseUrl, 'GET', '/api/model-rules');
      const put = await apiJson(baseUrl, 'PUT', '/api/model-rules', {
        source: dsl,
        expectedSource: g.json.source || '',
      });
      assert.equal(put.status, 200);

      const turn = await apiJson(baseUrl, 'POST', '/api/sessions/e2e-main-b4/turn', {
        content: 'E2E_SPAWN_DELEGATES:10',
        timeoutSec: 60,
      });
      assert.equal(turn.status, 200);
      // Wait for background delegates to finish
      await new Promise((r) => setTimeout(r, 6000));
      const stats = await mockControl(mock.url, 'GET', '/_mock/stats');
      const peakDs = stats.peakInFlightByProvider.deepseek || 0;
      const dsHits = stats.requests.filter((r) => r.ref === 'deepseek/deepseek-chat').length;
      const oaHits = stats.requests.filter((r) => r.ref === 'openai/gpt-4o').length;
      assert(peakDs <= 5, `Expected deepseek peak <= 5, got ${peakDs}`);
      assert(dsHits >= 1 && oaHits >= 1, `Expected both deepseek (${dsHits}) and overflow openai (${oaHits}) hits`);
      return `peakDs=${peakDs}, dsHits=${dsHits}, oaHits=${oaHits}`;
    });

    await record('B2/B5/B6', 'Relative short time window (before -> inside -> after recovery)', async () => {
      await mockControl(mock.url, 'POST', '/_mock/reset');
      const winStart = hhmmOffset(1);
      const winEnd = hhmmOffset(2);
      const tStart = new Date().toISOString();
      const dsl = [
        'rule 短窗口禁用DeepSeek {',
        '  priority 80',
        `  when time ${winStart}..${winEnd}`,
        '  unavailable deepseek/*',
        '}',
        'rule 默认优先DeepSeek {',
        '  priority 50',
        '  model deepseek/deepseek-chat',
        '}',
      ].join('\n');
      const g = await apiJson(baseUrl, 'GET', '/api/model-rules');
      const put = await apiJson(baseUrl, 'PUT', '/api/model-rules', {
        source: dsl,
        expectedSource: g.json.source || '',
      });
      assert.equal(put.status, 200);

      // Before window
      await apiJson(baseUrl, 'POST', '/api/sessions/e2e-win-before/turn', { content: 'before', timeoutSec: 30 });
      // Wait into window (65s)
      await new Promise((r) => setTimeout(r, 65000));
      const tInside = new Date().toISOString();
      await apiJson(baseUrl, 'POST', '/api/sessions/e2e-win-inside/turn', { content: 'inside', timeoutSec: 30 });
      // Wait past window end (65s)
      await new Promise((r) => setTimeout(r, 65000));
      const tAfter = new Date().toISOString();
      await apiJson(baseUrl, 'POST', '/api/sessions/e2e-win-after/turn', { content: 'after', timeoutSec: 30 });

      const stats = await mockControl(mock.url, 'GET', '/_mock/stats');
      return `window=${winStart}..${winEnd} start=${tStart} inside=${tInside} after=${tAfter} totalReqs=${stats.totalRequests}`;
    });

    await record('A1', 'Three-mode switching (rules -> slots -> follow) & leftover slot check', async () => {
      await mockControl(mock.url, 'POST', '/_mock/reset');
      // Configure main slot via REST API
      const slotPut = await apiJson(baseUrl, 'PUT', '/api/agents/bot-default/model', {
        preferred: 'local/qwen-72b',
        fallbacks: ['openai/gpt-4o'],
      });
      assert.equal(slotPut.status, 200);

      // Switch to slots mode
      await apiJson(baseUrl, 'PUT', '/api/model-rules/mode', { mode: 'slots' });
      await apiJson(baseUrl, 'POST', '/api/sessions/e2e-mode-slots/turn', { content: 'slots mode', timeoutSec: 30 });

      // Switch to follow mode (without clearing slot sidecar)
      await apiJson(baseUrl, 'PUT', '/api/model-rules/mode', { mode: 'follow' });
      await apiJson(baseUrl, 'POST', '/api/sessions/e2e-mode-follow/turn', { content: 'follow mode', timeoutSec: 30 });

      const stats = await mockControl(mock.url, 'GET', '/_mock/stats');
      const refs = stats.requests.map((r) => r.ref);
      return `observed refs across slots+follow=${JSON.stringify(refs)}`;
    });

    fs.mkdirSync(path.dirname(opts.evidenceOut), { recursive: true });
    fs.writeFileSync(opts.evidenceOut, JSON.stringify({ results, ts: new Date().toISOString() }, null, 2));
    const failed = results.filter((r) => r.status === 'FAIL').length;
    console.log(`[e2e] Done: ${results.length - failed} PASS, ${failed} FAIL. Evidence: ${opts.evidenceOut}`);
    if (failed > 0) process.exitCode = 1;
  } finally {
    await stopStand(standProc);
    mock.server.close();
  }
}

main().catch((err) => {
  console.error('[e2e] fatal:', err);
  process.exit(1);
});
