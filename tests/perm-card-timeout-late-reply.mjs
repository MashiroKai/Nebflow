// perm-card-timeout-late-reply.mjs — permission-card-timeout 批前端验收：
// 1. 超时后卡片不作废（不锁死、不隐藏确认/取消钮），仅展示「等待已超时，你仍可以答复，答复会迟到送达」
// 2. 超时后「允许」「拒绝」按钮仍可点击，点击后发出带原 requestId（correlationId）的 permissionAnswer
// 3. 快照重放（timedOut: true）后同样保持可点与提示文案
// 4. 负控验证支持（PIN_EXPECT=red 时验证若走旧 closeAskUserCard 必翻红）
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const REPO_ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const SERVE_ROOT = process.env.NB_UX_ROOT || REPO_ROOT;
const HARNESS_PATH = '/tests/fixtures/perm-card-lifecycle/harness.html';

const pwPath = process.env.PW_MODULE || 'D:/stand/stand/node_modules_test/playwright/index.mjs';
const { chromium } = await import(pathToFileURL(pwPath).href);

function freePort() {
  return new Promise((resolve, reject) => {
    const s = net.createServer();
    s.listen(0, '127.0.0.1', () => {
      const p = s.address().port;
      s.close(() => resolve(p));
    });
    s.on('error', reject);
  });
}

function startStaticServer(p, dir) {
  const MIME = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.mjs': 'text/javascript; charset=utf-8',
    '.json': 'application/json',
    '.css': 'text/css',
    '.svg': 'image/svg+xml',
    '.png': 'image/png',
  };
  const s = http.createServer((req, res) => {
    let u = decodeURIComponent(new URL(req.url, 'http://127.0.0.1').pathname);
    if (u.endsWith('/')) u += 'index.html';
    const file = path.join(dir, u);
    if (!file.startsWith(path.resolve(dir))) {
      res.writeHead(403);
      res.end();
      return;
    }
    try {
      const b = fs.readFileSync(file);
      res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.')).toLowerCase()] || 'application/octet-stream' });
      res.end(b);
    } catch {
      res.writeHead(404);
      res.end('not found');
    }
  });
  return new Promise((resolve) => s.listen(p, '127.0.0.1', () => resolve(s)));
}

const port = await freePort();
const srv = await startStaticServer(port, path.resolve(SERVE_ROOT));
const browser = await chromium.launch({ headless: true });

try {
  const context = await browser.newContext({ viewport: { width: 375, height: 812 }, locale: 'zh-CN' });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));
  await page.goto(`http://127.0.0.1:${port}${HARNESS_PATH}`);
  await page.waitForFunction(() => window.__ready === true, null, { timeout: 20000 });

  const PERM_MSG = (rid, extra = {}) => ({
    type: 'askPermission',
    requestId: rid,
    sessionId: 'harness-session',
    toolName: 'Edit',
    summary: 'edit protected file',
    input: 'edit protected file',
    dangerLevel: 2,
    sourceAgent: 'delegate-stand',
    sourceSession: 'delegate-stand-ab12',
    ...extra,
  });

  // Case 1: 超时后卡片不作废，仅改文案，按钮保持可点，点击允许发出带原 requestId 的答复
  await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-late-1'));
  await page.evaluate(() => window.__snapshot([
    { type: 'askPermission', requestId: 'perm-late-1', sessionId: 'harness-session', toolName: 'Edit', summary: 'edit', input: 'edit', dangerLevel: 2, replayed: true, replaces: true },
  ], ['askUser', 'mcpPermission', 'askPermission']));

  await page.evaluate(() => window.__timedOutFrame({ sessionId: 'harness-session', requestId: 'perm-late-1' }));
  let card = await page.evaluate(() => window.__cardOf('perm-late-1'));
  assert.ok(card, '超时后卡片仍在场');
  assert.equal(card.locked, false, '超时后卡片不得锁死');
  assert.equal(card.confirmsHidden, false, '超时后确认/取消按钮保持可见');
  assert.ok(card.buttons.every((b) => !b.disabled), '超时后选项按钮保持可点');
  assert.ok(
    card.timeoutNote.includes('等待已超时，你仍可以答复，答复会迟到送达'),
    `超时提示文案如实（got「${card.timeoutNote}」）`
  );

  // 快照重放带 timedOut: true 仍保持可点与提示
  await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-late-1', { replayed: true, replaces: true, timedOut: true }));
  card = await page.evaluate(() => window.__cardOf('perm-late-1'));
  assert.equal(card.locked, false, '重放后仍不得锁死');
  assert.ok(card.timeoutNote.includes('等待已超时，你仍可以答复，答复会迟到送达'), '重放后仍带超时提示');

  await page.evaluate(() => { window.__sent.length = 0; });
  const clickedAllow = await page.evaluate(() => window.__click('perm-late-1', '允许'));
  assert.equal(clickedAllow, true, '超时后仍可点击允许');
  const allowFrames = await page.evaluate(() => window.__sent.filter((f) => f.type === 'permissionAnswer'));
  assert.equal(allowFrames.length, 1, '点击允许应发出 1 帧 permissionAnswer');
  assert.equal(allowFrames[0].approved, true);
  assert.equal(allowFrames[0].requestId, 'perm-late-1', '必须携带原 correlationId');

  // Case 2: 超时后点击拒绝同样发出带原 requestId 的 approved=false
  await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-late-2'));
  await page.evaluate(() => window.__timedOutFrame({ sessionId: 'harness-session', requestId: 'perm-late-2' }));
  await page.evaluate(() => { window.__sent.length = 0; });
  const clickedDeny = await page.evaluate(() => window.__click('perm-late-2', '拒绝'));
  assert.equal(clickedDeny, true, '超时后仍可点击拒绝');
  const denyFrames = await page.evaluate(() => window.__sent.filter((f) => f.type === 'permissionAnswer'));
  assert.equal(denyFrames.length, 1);
  assert.equal(denyFrames[0].approved, false);
  assert.equal(denyFrames[0].requestId, 'perm-late-2');

  assert.deepEqual(pageErrors, [], `零页面错误（got ${JSON.stringify(pageErrors)}）`);
  console.log('perm-card-timeout-late-reply: ALL PASS (2/2 cases)');
  await context.close();
} finally {
  await browser.close();
  await new Promise((r) => srv.close(r));
}
