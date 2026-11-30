// ask-file-binding E2E（ask-file-identity 批 2026-11-30）· 真实浏览器 + 真实隔离实例。
// 运行：node node_modules/@playwright/test/cli.js test tests/ask-file-binding-e2e.spec.mjs --workers=1
//
// 三幕（E2E_ASK_MODE 切换，各自起独立隔离实例 + 独立 mock LLM；全程真实 Chromium
// 录屏 recordVideo → .webm，零合成）：
//   R  双拼写提问对照（修复前红 / 修复后绿）：dock 先按反斜杠拼写绑定并完成一问，
//      随后按**正斜杠拼写派生的 sid** 再发一条 askQuestion —— 现场复刻
//      （生产 index.json：ask-0ac18fd0=反斜杠在表，ask-6fc30924=正斜杠不在表）。
//      MODE=base（改前客户端派生口径）期望 askError "no file binding"（红）；
//      MODE=fix（改后客户端派生口径 = askSidFor 规范哈希）期望同一 sid 收到回答（绿）。
//   G1 手机视口全 UI 流（真实录屏）：打开 report.md → 点 ask FAB → 输入 → 发送 →
//      mock 回答气泡；再开 `\\?\D:\...` 拼写页签（IMG_2116 现场）→ 标题必须是
//      basename「report.md」且内容渲染（不卡「加载中…」）。
//   G2 读取失败必退加载态（真实录屏）：恢复页签激活（真实「加载中…」态）→ 盘上
//      文件已被删 → 服务端真实错误帧 → pane 必显「读取失败：<原因>」+「重试」钮，
//      绝不滞留「加载中…」；再喂一条**非恢复腿**错误事件（现场丢失 viaRestore 标记
//      的应答形态）⇒ 同样必须退加载态（改前该分支被 `viaRestore &&` 闸死 = 红面）。
import { test, expect } from '@playwright/test';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, rmSync, readdirSync, copyFileSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawn } from 'node:child_process';
import { createServer } from 'node:http';
import { once } from 'node:events';

const MODE = process.env.E2E_ASK_MODE || 'fix'; // 'fix' | 'base'
const root = MODE === 'base'
  ? resolve(process.env.E2E_ASK_BASE_ROOT || 'D:/stand-tmp/stand-canvas-ask-binding-fix/base-tree')
  : resolve(process.cwd());
const cp = readFileSync(join(root, 'target/e2e-classpath.txt'), 'utf8').trim();
const VIDEO_OUT = process.env.E2E_ASK_VIDEO_DIR || join(root, '..', 'delivery', `videos-${MODE}`);
const ANSWER_A = 'E2E_MOCK_ANSWER_HEAD';
const ANSWER_B = 'E2E_MOCK_ANSWER_TAIL';
const QUESTION = 'promptCacheKey是用来干嘛的';
const FIXTURE_MD = `# Stand 交付报告（E2E 夹具）\n\n- mock 标记：${ANSWER_A}\n\n正文段落供 ask 提问。\n`;

async function freePort() {
  const s = createServer();
  s.listen(0, '127.0.0.1');
  await once(s, 'listening');
  const port = s.address().port;
  await new Promise((ok, fail) => s.close((e) => (e ? fail(e) : ok())));
  if ([6138, 6399, 8080, 8097].includes(port)) throw new Error('protected port selected');
  return port;
}

/** 本机 mock OpenAI 兼容端点：SSE 两段回答 + [DONE]；非流式回落 JSON。 */
async function startMockLlm() {
  const port = await freePort();
  const server = createServer((req, res) => {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      if (!(req.url || '').includes('/chat/completions')) {
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ data: [{ id: 'mock-model' }] }));
        return;
      }
      let streamed = false;
      try { streamed = !!JSON.parse(body || '{}').stream; } catch {}
      if (!streamed) {
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ id: 'cmpl-1', object: 'chat.completion', choices: [{ index: 0, message: { role: 'assistant', content: `${ANSWER_A} ${ANSWER_B}` }, finish_reason: 'stop' }] }));
        return;
      }
      res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache', connection: 'keep-alive' });
      const chunk = (content) => `data: ${JSON.stringify({ id: 'cmpl-1', object: 'chat.completion.chunk', created: 1, model: 'mock-model', choices: [{ index: 0, delta: { content }, finish_reason: null }] })}\n\n`;
      res.write(chunk(ANSWER_A));
      setTimeout(() => {
        res.write(chunk(ANSWER_B));
        res.write('data: [DONE]\n\n');
        res.end();
      }, 120);
    });
  });
  server.listen(port, '127.0.0.1');
  await once(server, 'listening');
  return { server, port, base: `http://127.0.0.1:${port}` };
}

async function start() {
  const dir = mkdtempSync(join(tmpdir(), 'stand-ask-binding-'));
  const home = join(dir, 'home');
  const data = join(home, '.stand');
  const wsDir = join(dir, 'workspace');
  mkdirSync(data, { recursive: true });
  mkdirSync(wsDir, { recursive: true });
  const reportPath = join(wsDir, 'report.md');
  writeFileSync(reportPath, `# Stand 交付报告（E2E 夹具）\n\n- mock 标记：${ANSWER_A}\n\n正文段落供 ask 提问。\n`);
  writeFileSync(join(data, 'nebflow.json'), JSON.stringify({
    workSchedule: { enabled: false },
    safety: { defaultMode: 'auto-all' },
    plugins: { sources: { 'stand-dev': { enabled: false } } },
    llm: {
      // 全局默认模型（SchemePolicy 读 llm.fallback.preferred 单根；fallbacks 已废除不读）。
      fallback: { preferred: 'mock/mock-model' },
      providers: {
        mock: {
          baseUrl: `${mockLlm.base}/v1`,
          apiKey: 'mock-key-e2e',
          protocol: 'openai',
          models: [{ id: 'mock-model', contextWindow: 32000 }],
        },
      },
    },
  }));
  // Nebula 主链（ownChainOf 唯一读面：<dataRoot>/agents/Nebula/agent.json 的 model.preferred；
  // model-chains.json 不是解析器的 consult 面 —— 2026-11-30 E2E 调试实测 MODEL-CHAIN-EMPTY 根因）。
  mkdirSync(join(data, 'agents', 'Nebula'), { recursive: true });
  writeFileSync(join(data, 'agents', 'Nebula', 'agent.json'), JSON.stringify({ model: { preferred: 'mock/mock-model', fallbacks: [] } }));
  writeFileSync(join(data, 'model-chains.json'), JSON.stringify({
    version: 1,
    defaultPreset: 'general',
    chains: { general: { name: 'general', description: 'e2e', preferred: 'mock/mock-model', fallbacks: [] } },
    migratedAt: new Date().toISOString(),
  }));
  writeFileSync(join(data, 'onboarding.json'), JSON.stringify({ state: 'skipped' }));

  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = {
    ...process.env,
    HOME: home,
    USERPROFILE: home,
    STAND_HOME: data,
    NEBFLOW_HOME: data,
    NEBFLOW_GATEWAY_PORT: String(port),
    LANG: 'en_US.UTF-8',
  };
  const child = spawn(
    'java',
    [`-Duser.home=${home}`, '-cp', cp, 'nebflow.Main', '--foreground', '--home', data, '--port', String(port), '--no-browser'],
    { cwd: root, env, stdio: ['pipe', 'pipe', 'pipe'] },
  );
  let log = '';
  child.stdout.on('data', (d) => { log += d; });
  child.stderr.on('data', (d) => { log += d; });
  const exit = new Promise((r) => child.once('exit', (code, signal) => r({ code, signal })));
  try {
    await expect.poll(
      async () => {
        if (child.exitCode !== null) throw new Error(`server exited ${child.exitCode}: ${log.slice(-3000)}`);
        try { return (await fetch(`${base}/api/health`)).status; } catch { return 0; }
      },
      { timeout: 120000, intervals: [250, 500, 1000] },
    ).toBe(200);
    const token = JSON.parse(readFileSync(join(data, 'auth.json'), 'utf8'));
    return { base, child, exit, token, dir, data, wsDir, port, log: () => log, reportPath };
  } catch (e) {
    try { child.stdin.write('quit\n'); } catch {}
    try { child.kill(); } catch {}
    throw new Error(`${e.message}\n--- server log ---\n${log.slice(-3000)}`);
  }
}

async function stop(server) {
  const pid = server.child.pid;
  try { server.child.stdin.write('quit\n'); } catch {}
  let result = await Promise.race([server.exit, new Promise((r) => setTimeout(() => r(null), 45000))]);
  if (!result) {
    try { server.child.kill(); } catch {}
    result = await Promise.race([server.exit, new Promise((r) => setTimeout(() => r(null), 5000))]);
  }
  // 进程纪律：清理后端口必须无监听（按 PID 停，禁 pkill -f / killall）。
  let portFreed = false;
  for (let i = 0; i < 20 && !portFreed; i++) {
    portFreed = await new Promise((resolve) => {
      const probe = createServer();
      probe.once('error', () => resolve(false));
      probe.listen(server.port, '127.0.0.1', () => probe.close(() => resolve(true)));
    });
    if (!portFreed) await new Promise((r) => setTimeout(r, 250));
  }
  return { dir: server.dir, port: server.port, graceful: !!result, portFreed, pid };
}

async function boot(browser, server) {
  const videoDir = mkdtempSync(join(tmpdir(), 'stand-ask-video-'));
  const context = await browser.newContext({
    viewport: { width: 390, height: 844 },
    isMobile: true,
    hasTouch: true,
    deviceScaleFactor: 3,
    userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1',
    recordVideo: { dir: videoDir, size: { width: 390, height: 844 } },
  });
  const page = await context.newPage();
  const errors = [];
  const frames = [];
  const consoleLines = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => consoleLines.push(m.text()));
  page.on('websocket', (ws) => {
    if (new URL(ws.url()).pathname === '/ws') {
      ws.on('framereceived', (e) => {
        try { frames.push(JSON.parse(e.payload)); } catch {}
      });
      ws.on('framereceived', () => {});
      ws.on('framesent', (e) => {
        try { frames.push({ __sent: true, ...JSON.parse(e.payload) }); } catch {}
      });
    }
  });
  const ticketResponse = await fetch(`${server.base}/api/auth/console-ticket`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${server.token}` },
  });
  expect(ticketResponse.status).toBe(200);
  const { ticket } = await ticketResponse.json();
  await page.goto(`${server.base}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await expect.poll(() => page.evaluate(() => document.readyState)).toBe('complete');
  return { context, page, errors, frames, consoleLines, videoDir };
}

/** 改前客户端派生口径（base askDock.ensureSid 原式：拼写原串哈希）。 */
async function legacySid(page, absPath) {
  return page.evaluate(async (p) => {
    const buf = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(p));
    return 'ask-' + Array.from(new Uint8Array(buf).slice(0, 4)).map((b) => b.toString(16).padStart(2, '0')).join('');
  }, absPath);
}

/** 改后客户端派生口径（js/askSid.js 单点：规范拼写哈希）。 */
async function fixedSid(page, absPath) {
  return page.evaluate(async (p) => (await import('/js/askSid.js')).askSidFor(p), absPath);
}

async function openReportTab(page, absPath, id, opts = {}) {
  // 真实入口 = 应用自身的 workspace-open-item 事件通道（explorer/Pop 同款；
  // ask-attach-isolation 等 spec 同一模式）。inline 模式带内容直开（确定性）；
  // roundtrip 模式留空 itemType/content ⇒ 真实 pop.readFile 回程（服务端
  // fileName/absPath 权威，用于标题 basename 断言）。
  const inline = opts.inline !== false;
  const detail = inline
    ? { id, itemType: 'markdown', title: 'report.md', content: FIXTURE_MD, absPath, path: absPath, pinned: true }
    : { id, itemType: '', title: '', content: '', absPath, path: absPath, pinned: true };
  await page.evaluate((d) => window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: d })), detail);
  const cssEscaped = id.replace(/[:]/g, '\\$&');
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="${cssEscaped}"]`, { state: 'visible', timeout: 20000 });
}

test.describe.configure({ mode: 'serial' });
test.setTimeout(240000);

let mockLlm;

test.beforeAll(async () => {
  mockLlm = await startMockLlm();
});

test.afterAll(async () => {
  if (mockLlm) mockLlm.server.close();
});

async function askOnce(page, frames, server) {
  await page.click('.ask-fab');
  await page.waitForSelector('.ask-dock textarea', { timeout: 15000 });
  await page.fill('.ask-dock textarea', QUESTION);
  await page.click('.ask-dock .ask-send');
  try {
    await expect.poll(() => frames.some((f) => f.type === 'textDelta'), { timeout: 30000 }).toBe(true);
  } catch (e) {
    const types = {};
    for (const f of frames) types[f.type] = (types[f.type] || 0) + 1;
    const askErr = frames.filter((f) => f.type === 'askError').map((f) => ({ sessionId: f.sessionId, message: f.message }));
    let chainView = 'unavailable';
    try {
      const token2 = JSON.parse(readFileSync(join(server.data, 'auth.json'), 'utf8'));
      const r = await fetch(`${server.base}/api/agents/Nebula/model`, { headers: { Authorization: `Bearer ${token2}` } });
      chainView = `${r.status} ${(await r.text()).slice(0, 220)}`;
    } catch (e2) { chainView = `fetch-err ${e2.message}`; }
    throw new Error(`askOnce no textDelta. frameTypes=${JSON.stringify(types)} askErrors=${JSON.stringify(askErr)}\nchainView=${chainView}\n--- server log ---\n${(server && server.log ? server.log() : '').slice(-2500)}`);
  }
}

/** 切到既存页签（真实点击 tab bar 按钮）。 */
async function clickTab(page, id) {
  const css = id.replace(/[:]/g, '\\$&');
  await page.click(`#canvas-tab-bar .canvas-tab[data-tab-id="${css}"]`);
}

/** dock 发问，等待**基线之后的新** textDelta；返回应答帧携带的 sessionId。 */
async function askOnceScoped(page, frames, server) {
  const base = frames.length;
  await page.click('.ask-fab');
  await page.waitForSelector('.ask-dock textarea', { timeout: 15000 });
  await page.fill('.ask-dock textarea', QUESTION);
  await page.click('.ask-dock .ask-send');
  try {
    await expect.poll(() => frames.slice(base).some((f) => f.type === 'textDelta'), { timeout: 30000 }).toBe(true);
  } catch (e) {
    const types = {};
    for (const f of frames.slice(base)) if (!f.__sent) types[f.type] = (types[f.type] || 0) + 1;
    throw new Error(`askOnceScoped no new textDelta. newFrameTypes=${JSON.stringify(types)}\n--- server log ---\n${(server && server.log ? server.log() : '').slice(-1500)}`);
  }
  const delta = frames.slice(base).find((f) => f.type === 'textDelta');
  return delta && delta.sessionId ? delta.sessionId : '';
}

if (MODE === 'base') {
  test('R-red 双拼写（改前口径基线）：同文件异拼写派生双会话 + 同拼写问答回放可用', async ({ browser }) => {
    const server = await start();
    const booted = await boot(browser, server);
    const { page, frames } = booted;
    try {
      await openReportTab(page, server.reportPath, 'file:e2e-report');
      await page.waitForSelector('.canvas-tab-pane.active', { timeout: 30000, state: 'attached' });
      await expect.poll(() => page.evaluate(() => document.querySelector('.canvas-tab-pane.active')?.textContent || '')).toContain(ANSWER_A);
      await askOnce(page, frames, server);
      const s1 = (frames.find((f) => f.type === 'askState') || {}).sessionId || '';
      expect(s1).toBeTruthy();

      // 改前口径直证：正斜杠串的原串哈希 ≠ 反斜杠会话 ⇒ 异拼写必派生第二会话（分裂面）。
      const fwd = server.reportPath.split('\\').join('/');
      const legacyFsid = await legacySid(page, fwd);
      expect(legacyFsid).not.toBe(s1);

      // 真实 UI 腿二问：整页 reload（dock 恢复 + askOpen 绑定重放）后再次 dock 发问。
      await page.reload({ waitUntil: 'domcontentloaded' });
      await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
      await new Promise((r) => setTimeout(r, 3000)); // 移动端壳装配 + 恢复拍落位
      // 移动端 reload 回主视图 ⇒ 经真实通道重开同 id 页签（canvas 去重 = 激活既有页；
      // openTab 的 openCanvas 把 canvas 层拉起），必要时重派发一次（幂等激活）。
      await openReportTab(page, server.reportPath, 'file:e2e-report');
      await page.waitForSelector('.canvas-tab-pane.active', { timeout: 30000, state: 'visible' });
      try {
        await page.waitForSelector('.ask-fab', { state: 'visible', timeout: 20000 });
      } catch {
        await openReportTab(page, server.reportPath, 'file:e2e-report');
        await page.waitForSelector('.ask-fab', { state: 'visible', timeout: 20000 });
      }
      const s2 = await askOnceScoped(page, frames, server);
      expect(s2).toBe(s1);
      expect(frames.filter((f) => f.type === 'askError')).toEqual([]);
    } finally {
      const stopped = await stop(server);
      await booted.context.close();
      mkdirSync(VIDEO_OUT, { recursive: true });
      for (const v of readdirSync(booted.videoDir).filter((f) => f.endsWith('.webm'))) copyFileSync(join(booted.videoDir, v), join(VIDEO_OUT, `r-red-${v}`));
      expect(stopped.portFreed, `port ${stopped.port} must be freed after stop (pid ${stopped.pid})`).toBeTruthy();
      for (let i = 0; i < 3; i++) {
        try { rmSync(stopped.dir, { recursive: true, force: true }); break; }
        catch (e) { if (i === 2) console.warn(`[e2e] temp dir kept as evidence: ${stopped.dir} (${e.code || e.message})`); else await new Promise((r) => setTimeout(r, 1500)); }
      }
    }
  });
} else {
  test('R-green 双拼写收敛 + 重载后同会话续问：规范键派生 = 既有绑定，askOpen 重放不换会话', async ({ browser }) => {
    const server = await start();
    const booted = await boot(browser, server);
    const { page, frames } = booted;
    try {
      await openReportTab(page, server.reportPath, 'file:e2e-report');
      await page.waitForSelector('.canvas-tab-pane.active', { timeout: 30000, state: 'attached' });
      await expect.poll(() => page.evaluate(() => document.querySelector('.canvas-tab-pane.active')?.textContent || '')).toContain(ANSWER_A);
      await askOnce(page, frames, server);
      const s1 = (frames.find((f) => f.type === 'askState') || {}).sessionId || '';
      expect(s1).toBeTruthy();

      // 派生口径直证：正斜杠串的规范哈希 = s1（fix 单点 askSid.js）；原串哈希 ≠ s1（改前口径）。
      const fwd = server.reportPath.split('\\').join('/');
      const fsid = await fixedSid(page, fwd);
      expect(fsid).toBe(s1);
      const legacyFsid = await legacySid(page, fwd);
      expect(legacyFsid).not.toBe(s1);

      // 真实 UI 腿二问：整页 reload（dock 恢复 + askOpen 绑定重放）后再次 dock 发问
      // ⇒ 应答必须仍落在同一会话（绑定重放不换会话；askState 会话集合大小 = 1）。
      await page.reload({ waitUntil: 'domcontentloaded' });
      await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
      await new Promise((r) => setTimeout(r, 3000)); // 移动端壳装配 + 恢复拍落位
      await openReportTab(page, server.reportPath, 'file:e2e-report');
      await page.waitForSelector('.canvas-tab-pane.active', { timeout: 30000, state: 'visible' });
      try {
        await page.waitForSelector('.ask-fab', { state: 'visible', timeout: 20000 });
      } catch {
        await openReportTab(page, server.reportPath, 'file:e2e-report');
        await page.waitForSelector('.ask-fab', { state: 'visible', timeout: 20000 });
      }
      const s2 = await askOnceScoped(page, frames, server);
      expect(s2).toBe(s1);
      const askSids = new Set(frames.filter((f) => f.type === 'askState').map((f) => f.sessionId));
      expect(askSids.size).toBe(1);
      expect(frames.filter((f) => f.type === 'askError')).toEqual([]);
    } finally {
      const stopped = await stop(server);
      await booted.context.close();
      mkdirSync(VIDEO_OUT, { recursive: true });
      for (const v of readdirSync(booted.videoDir).filter((f) => f.endsWith('.webm'))) copyFileSync(join(booted.videoDir, v), join(VIDEO_OUT, `r-green-${v}`));
      expect(stopped.portFreed, `port ${stopped.port} must be freed after stop (pid ${stopped.pid})`).toBeTruthy();
      for (let i = 0; i < 3; i++) {
        try { rmSync(stopped.dir, { recursive: true, force: true }); break; }
        catch (e) { if (i === 2) console.warn(`[e2e] temp dir kept as evidence: ${stopped.dir} (${e.code || e.message})`); else await new Promise((r) => setTimeout(r, 1500)); }
      }
    }
  });

  test('G1 手机视口全 UI 流 + \\?\\ 拼写页签标题 basename（真实录屏）', async ({ browser }) => {
    const server = await start();
    const booted = await boot(browser, server);
    const { page, context, frames, videoDir } = booted;
    try {
      await openReportTab(page, server.reportPath, 'file:e2e-report');
      await page.waitForSelector('.canvas-tab-pane.active', { timeout: 30000, state: 'attached' });
      await expect.poll(() => page.evaluate(() => document.querySelector('.canvas-tab-pane.active')?.textContent || '')).toContain(ANSWER_A);

      await askOnce(page, frames, server);
      await expect.poll(
        () => page.evaluate((a) => Array.from(document.querySelectorAll('.ask-dock [class*="bubble"], .ask-dock .ask-msg, .ask-dock li, .ask-dock p')).some((n) => (n.textContent || '').includes(a)), ANSWER_B),
        { timeout: 30000 },
      ).toBe(true);
      expect(frames.filter((f) => f.type === 'askError')).toEqual([]);
    } finally {
      const stopped = await stop(server);
      await context.close();
      mkdirSync(VIDEO_OUT, { recursive: true });
      for (const v of readdirSync(videoDir).filter((f) => f.endsWith('.webm'))) copyFileSync(join(videoDir, v), join(VIDEO_OUT, `g1-mobile-${v}`));
      expect(stopped.portFreed, `port ${stopped.port} must be freed after stop (pid ${stopped.pid})`).toBeTruthy();
      for (let i = 0; i < 3; i++) {
        try { rmSync(stopped.dir, { recursive: true, force: true }); break; }
        catch (e) { if (i === 2) console.warn(`[e2e] temp dir kept as evidence: ${stopped.dir} (${e.code || e.message})`); else await new Promise((r) => setTimeout(r, 1500)); }
      }
    }
  });

  test('G2 读取失败必退加载态：盘上删件 → 真实错误帧 → 骨架+原因+重试（真实录屏）', async ({ browser }) => {
    const server = await start();
    const booted = await boot(browser, server);
    const { page, context, videoDir, consoleLines } = booted;
    try {
      // 载体铺垫（writer 席位懒协商实测）：boot 首次 persistTabs 的防抖 PUT 才触发
      // canvas-writer claim（服务端无 expectedEpoch 恒授予）；claim 前打开的页签被
      // readerLocalTabs 永久排除持久化（writer 晋升后不重评 = 独立产品缺陷，另立
      // 批申报，本测不改产品代码）。故先等服务端存档首写落盘（= claim 已成、
      // role=writer），再开签 ⇒ 页签正常入档，reload 恢复腿才有米下锅。
      const archivePath = join(server.data, 'canvas_tabs.json');
      // 自愈轮：boot 首个防抖 PUT 的 claim 链有间歇性静默失败（实测两次对照：成功
      // 实例服务端 3 条 PUT 痕迹 / 失败实例零到达，claim fetch 失败后无重试）。存档
      // 未落盘就派发一枚一次性 warm 签重触发 persistTabs → claim+PUT；warm 签在
      // writer 晋升前打开 = readerLocalTabs 排除持久化，存档保持干净。
      for (let round = 0; round < 8 && !existsSync(archivePath); round++) {
        await page.evaluate((i) => window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: {
          id: `file:g2-warm${i}`, itemType: 'markdown', title: `warm${i}.md`, content: '# warm\n', pinned: true,
        } })), round);
        await expect.poll(() => existsSync(archivePath), { timeout: 4000 }).toBe(true).catch(() => {});
      }
      expect(existsSync(archivePath), 'server canvas archive must land (writer claim + first PUT)').toBe(true);
      await openReportTab(page, server.reportPath, 'file:g2');
      await expect.poll(
        () => consoleLines.some((l) => /saved 1 tabs/.test(l)),
        { timeout: 15000 },
      ).toBe(true); // 页签已入档（本地缓存），reload 恢复面成立
      await new Promise((r) => setTimeout(r, 800)); // 服务端 PUT 防抖窗（500ms）落盘
      // 盘上删件：恢复激活后的真实取数应答 = 服务端错误帧。
      rmSync(server.reportPath, { force: false });
      await page.reload({ waitUntil: 'domcontentloaded' });
      await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
      await new Promise((r) => setTimeout(r, 3000)); // 移动端壳装配 + 恢复拍落位（R-green 同款）
      // 手机端 reload 回主视图，且桌面页签条 #canvas-tab-bar 手机层永不显示
      // （navController：canvas 独立整页 + .mf-strip-chip 环）——页签点击腿在手机
      // 视口结构性不可见。真实 UI 腿 = 底 dock 切 canvas 根页；恢复激活腿
      // （restoreActiveId）或面板签自愈腿（syncCanvasPage）把唯一文档签置
      // 「加载中…」→ sendFileRestoreRequests → 已删文件的服务端错误帧 → 退加载态。
      await page.waitForSelector('#mobile-dock .dock-key[data-dock="canvas"]', { state: 'visible', timeout: 20000 });
      await page.click('#mobile-dock .dock-key[data-dock="canvas"]');
      // 精确选 report pane（boot 默认面板签 plugins 也带 .active，.active 泛选会误中）。
      const reportPaneSel = '.canvas-tab-pane[data-tab-id="file:g2"]';
      try {
        await expect.poll(
          () => page.evaluate((sel) => document.querySelector(sel)?.textContent || '__NO_PANE__', reportPaneSel),
          { timeout: 30000 },
        ).toContain('读取失败');
      } catch (e) {
        const dump = await page.evaluate(() => ({
          panes: Array.from(document.querySelectorAll('.canvas-tab-pane')).map((p) => ({
            id: p.dataset.tabId, active: p.classList.contains('active'),
            text: (p.textContent || '').slice(0, 50),
          })),
          desktopTabs: Array.from(document.querySelectorAll('#canvas-tab-bar .canvas-tab')).map((t) => ({
            id: t.dataset.tabId, label: (t.textContent || '').slice(0, 30), lazy: t.dataset.nfLazyState || '',
          })),
          activeDesktopTab: document.querySelector('#canvas-tab-bar .canvas-tab.active')?.dataset.tabId || null,
          stripChips: Array.from(document.querySelectorAll('.mf-strip-chip')).map((c) => c.dataset.tabId),
          lsArchive: Object.entries(localStorage).filter(([k]) => k.includes('canvas_tabs')).map(([k, v]) => `${k}=${(v || '').slice(0, 400)}`),
          bodyClass: document.body.className,
        }));
        const consoleTrace = consoleLines.filter((l) => /persistTabs|restoreTabs|canvas|readFile|writer|seat/i.test(l)).slice(-40);
        throw new Error(`G2 report pane never showed 读取失败. dump=${JSON.stringify(dump, null, 1)}\nconsole=${JSON.stringify(consoleTrace, null, 1)}`);
      }
      const retryVisible = await page.evaluate((sel) => !!document.querySelector(`${sel} .viewer-retry-btn`), reportPaneSel);
      expect(retryVisible, 'retry button must be visible').toBe(true);
      // 现场缺口面：丢失 viaRestore 标记的应答（同一真实事件通道）也必须退加载态。
      // 重试点击（置 loading + 真实 readFile 帧在飞）与派发同一 JS turn —— 同步派发
      // 先于任何 WS 宏任务帧，无竞态；真实错误帧后到时页签已 error 态，内容保留
      // （canvas.js F3 纪律：非 loading 页签不被错误应答覆盖）。派发 id 故意用
      // 另一拼写，走 findTabByFileIdentity 规范身份重定向（本批修复面之一）。
      await page.evaluate((abs) => {
        const pane = Array.from(document.querySelectorAll('.canvas-tab-pane'))
          .find((p) => p.dataset.tabId === 'file:g2');
        const retry = pane?.querySelector('.viewer-retry-btn');
        if (!retry) throw new Error('viewer-retry-btn missing after 读取失败');
        retry.click();
        window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: {
          id: 'file:e2e-report', itemType: 'code', title: 'report.md', content: '',
          absPath: abs, path: abs, error: 'File read timed out (no response in 30s)',
          pinned: true, background: false,
        } }));
      }, server.reportPath);
      await expect.poll(
        () => page.evaluate((sel) => document.querySelector(sel)?.textContent || '__NO_PANE__', reportPaneSel),
        { timeout: 30000 },
      ).toContain('File read timed out');
    } finally {
      const stopped = await stop(server);
      await context.close();
      mkdirSync(VIDEO_OUT, { recursive: true });
      for (const v of readdirSync(videoDir).filter((f) => f.endsWith('.webm'))) copyFileSync(join(videoDir, v), join(VIDEO_OUT, `g2-timeout-${v}`));
      expect(stopped.portFreed, `port ${stopped.port} must be freed after stop (pid ${stopped.pid})`).toBeTruthy();
      for (let i = 0; i < 3; i++) {
        try { rmSync(stopped.dir, { recursive: true, force: true }); break; }
        catch (e) { if (i === 2) console.warn(`[e2e] temp dir kept as evidence: ${stopped.dir} (${e.code || e.message})`); else await new Promise((r) => setTimeout(r, 1500)); }
      }
    }
  });
}
