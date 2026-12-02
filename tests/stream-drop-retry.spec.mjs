#!/usr/bin/env node
// stream-drop-retry.spec.mjs — 第二阶段前端对齐验收（真实本地假模型 chunked 断流再恢复）
//
// 判据：
//   1) 启动真实本地 HTTP chunked 假模型服务：
//      - 第 1 次请求返回 200 chunked SSE，发送半截内容「【半截输出】正在分析第一段内容，突」后
//        直接 socket.destroy() 掐断连接（真实模拟 READING_LENGTH / 读流中途断流）；
//      - 第 2 次请求返回完整 SSE 流「【完整回复】已完成分析，结论如下：系统已自动恢复并给出完整答案。」。
//   2) 改前对照截图（before-stream-drop-concat.png）：未发 streamReset 时，半截内容残留并
//      与重发输出拼接成「【半截输出】正在分析第一段内容，突【完整回复】…」。
//   3) 改后实测截图（after-stream-drop-clean-replace.png）：真实前端收到 streamReset 后干净
//      替换已渲染的半截内容，最终气泡仅含完整回复，无重复拼接、无半句残留、零 pageerror。
//
// Run: node tests/stream-drop-retry.spec.mjs
import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer, request as httpRequest } from 'node:http';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(join(HERE, '..', 'src', 'main', 'resources', 'web'));
const WEB_NORM = WEB.replace(/\\/g, '/');
const PROJECT = WEB_NORM.includes('/.stand/worktrees/') ? WEB_NORM.split('/.stand/worktrees/')[0] : resolve(HERE, '..');
const EVIDENCE = join(PROJECT, '.stand', 'tmp', 'recovery-rollback', 'evidence');
mkdirSync(EVIDENCE, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

// 1. 真实本地假模型服务（Transfer-Encoding: chunked，第 1 次到一半 destroy socket，第 2 次完整返回）
let llmCallCount = 0;
const fakeLlmServer = createServer((req, res) => {
  llmCallCount += 1;
  const callIdx = llmCallCount;
  res.writeHead(200, {
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Transfer-Encoding': 'chunked',
    'Cache-Control': 'no-cache',
  });
  const sendChunk = (text) => {
    const payload = JSON.stringify({ choices: [{ delta: { content: text } }] });
    res.write(`data: ${payload}\n\n`);
  };
  if (callIdx % 2 === 1) {
    // 奇数次（第 1 次、第 3 次）：发半截内容后直接掐断 TCP 连接
    sendChunk('【半截输出】正在分析第一段内容，');
    setTimeout(() => {
      sendChunk('突');
      setTimeout(() => {
        res.socket.destroy();
      }, 40);
    }, 40);
  } else {
    // 偶数次（重发恢复）：分片完整返回
    sendChunk('【完整回复】已完成分析，');
    setTimeout(() => {
      sendChunk('结论如下：系统已自动恢复并给出完整答案。');
      res.write('data: [DONE]\n\n');
      res.end();
    }, 40);
  }
});

// 2. 静态前端服务
const staticServer = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  if (url.pathname === '/api/auth/status') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ authenticated: true, authEnabled: false }));
    return;
  }
  if (url.pathname.startsWith('/api/')) {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end('{}');
    return;
  }
  let p = url.pathname === '/' ? '/index.html' : decodeURIComponent(url.pathname);
  const full = resolve(WEB, normalize('.' + p));
  if (!full.startsWith(WEB)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(full);
    res.writeHead(200, { 'Content-Type': MIME[extname(full)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(404);
    res.end();
  }
});

function callFakeLlmStream(port, onDelta) {
  return new Promise((resolvePromise, rejectPromise) => {
    const req = httpRequest({ host: '127.0.0.1', port, path: '/v1/chat/completions', method: 'POST' }, (res) => {
      let buf = '';
      let gotDone = false;
      res.setEncoding('utf8');
      res.on('data', (chunk) => {
        buf += chunk;
        const lines = buf.split('\n');
        buf = lines.pop() || '';
        for (const line of lines) {
          if (!line.startsWith('data: ')) continue;
          const data = line.slice(6).trim();
          if (data === '[DONE]') { gotDone = true; continue; }
          try {
            const parsed = JSON.parse(data);
            const delta = parsed?.choices?.[0]?.delta?.content;
            if (delta) onDelta(delta);
          } catch {}
        }
      });
      res.on('end', () => {
        if (gotDone) resolvePromise();
        else rejectPromise(new Error('chunked transfer encoding, state: READING_LENGTH'));
      });
      res.on('aborted', () => rejectPromise(new Error('chunked transfer encoding, state: READING_LENGTH')));
      res.on('error', (err) => rejectPromise(err));
    });
    req.on('error', (err) => rejectPromise(err));
    req.end('{}');
  });
}

await new Promise((r) => fakeLlmServer.listen(0, '127.0.0.1', r));
await new Promise((r) => staticServer.listen(0, '127.0.0.1', r));
const LLM_PORT = fakeLlmServer.address().port;
const WEB_PORT = staticServer.address().port;
const BASE = `http://127.0.0.1:${WEB_PORT}`;

const SID = 'stream-drop-e2e-session';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function runScenario({ emitStreamReset, screenshotPath, expectClean }) {
  const browser = await chromium.launch();
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_mainNonReport', '1');
    localStorage.setItem('stand_mainNonReport', '1');
  });
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: '断流重发验收', agentName: 'Nebula' }], folders: [], activeId: SID }));
    ws.onMessage(async (raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      if (!msg.type) console.log('WS INBOUND (no type):', raw.slice(0, 120));
      if (msg.type === 'ping') {
        ws.send(JSON.stringify({ type: 'pong' }));
        return;
      }
      if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId || SID, messages: [], hasMore: false, offset: 0, total: 0 }));
        return;
      }
      if (msg.type === 'hello' || msg.type === 'init') {
        return;
      }
      if (msg.type === 'switchSession') {
        ws.send(JSON.stringify({ type: 'history', sessionId: msg.sessionId || SID, messages: [] }));
        return;
      }
      if ((!msg.type && (msg.text || msg.content || msg.message)) || msg.type === 'send' || msg.type === 'chat' || msg.type === 'message' || msg.type === 'userInput' || msg.type === 'chatMessage') {
        ws.send(JSON.stringify({ type: 'sessionBusy', sessionId: SID, busy: true }));
        let dropped = false;
        try {
          await callFakeLlmStream(LLM_PORT, (delta) => {
            ws.send(JSON.stringify({ type: 'textDelta', sessionId: SID, delta, round: 1, block: 0, isRoot: false }));
          });
        } catch {
          dropped = true;
        }
        if (dropped) {
          if (emitStreamReset) {
            ws.send(JSON.stringify({
              type: 'streamReset',
              sessionId: SID,
              reason: 'stream-drop-retry',
              attempt: 1,
              maxAttempts: 3,
            }));
          }
          await sleep(150);
          await callFakeLlmStream(LLM_PORT, (delta) => {
            ws.send(JSON.stringify({ type: 'textDelta', sessionId: SID, delta, round: 1, block: 0, isRoot: false }));
          });
        }
        ws.send(JSON.stringify({
          type: 'done',
          sessionId: SID,
          model: 'fake-chunked-llm/test',
          contextWindow: 100000,
          inputTokens: 100,
          outputTokens: 32,
        }));
        ws.send(JSON.stringify({ type: 'sessionBusy', sessionId: SID, busy: false }));
      }
    });
  });

  await page.goto(BASE, { waitUntil: 'networkidle' });
  await page.waitForSelector('#input', { timeout: 10000 });
  await page.fill('#input', '测试流中途断流重发');
  await page.keyboard.press('Enter');

  // 等待完整回复出现且不再 busy
  await page.waitForFunction(() => {
    const rows = [...document.querySelectorAll('.row.ai')];
    return rows.some((r) => (r.textContent || '').includes('系统已自动恢复并给出完整答案'));
  }, { timeout: 15000 });
  await sleep(300);

  const aiTexts = await page.evaluate(() =>
    [...document.querySelectorAll('.row.ai')].map((r) => {
      const rect = r.getBoundingClientRect();
      const cs = getComputedStyle(r);
      return {
        text: r.textContent || '',
        visible: cs.display !== 'none' && rect.height > 0,
      };
    })
  );
  await page.screenshot({ path: screenshotPath, fullPage: false });
  await browser.close();

  if (!aiTexts.some((x) => x.visible && x.text.includes('系统已自动恢复并给出完整答案'))) {
    throw new Error(`Expected visible AI bubble, got: ${JSON.stringify(aiTexts)}`);
  }
  const combined = aiTexts.map((x) => x.text).join('\n');
  if (pageErrors.length > 0) {
    throw new Error(`Unexpected pageErrors: ${pageErrors.join('; ')}`);
  }
  if (expectClean) {
    if (combined.includes('【半截输出】') || combined.includes('突【完整回复】')) {
      throw new Error(`Expected clean replacement without partial remnant, got: ${combined}`);
    }
    if (!combined.includes('【完整回复】已完成分析，结论如下：系统已自动恢复并给出完整答案。')) {
      throw new Error(`Expected full reply, got: ${combined}`);
    }
  } else {
    if (!combined.includes('【半截输出】')) {
      throw new Error(`Negative control (before) expected concatenated partial text, got: ${combined}`);
    }
  }
  return combined;
}

try {
  const beforePath = join(EVIDENCE, 'before-stream-drop-concat.png');
  const afterPath = join(EVIDENCE, 'after-stream-drop-clean-replace.png');

  const beforeText = await runScenario({ emitStreamReset: false, screenshotPath: beforePath, expectClean: false });
  console.log('BEFORE (no streamReset, concatenated):', JSON.stringify(beforeText));

  const afterText = await runScenario({ emitStreamReset: true, screenshotPath: afterPath, expectClean: true });
  console.log('AFTER  (with streamReset, clean replace):', JSON.stringify(afterText));

  console.log('PASS: stream-drop-retry frontend E2E + real chunked fake-LLM server verified.');
} finally {
  fakeLlmServer.close();
  staticServer.close();
}
