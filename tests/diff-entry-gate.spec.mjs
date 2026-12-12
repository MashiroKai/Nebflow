// diff-entry-gate.spec.mjs — diff 入口**响应式门控**判据（diff 设计统一批 2026-12-11，
// 作者令 c/d：「一切 diff 入口仅在有未审变更时存在，无未审变更时自动隐藏/退场」）。
//
// 判据面（真渲染链，零伪造 state）：
//   E1 无未审变更（files 全 0/0、无 diffText、无 merge/aggregate 读数）⇒ delegate 完工卡
//      **零 diff 徽标**（`.nf-rcpt-note` 不在 DOM）——修前这类批次会挂一颗点了没东西的
//      `+0 −0`；完工卡其余部分（卡头/摘要）照常在。
//   E2 有未审变更（一条真实 diff 面）⇒ 徽标在场且可点（button 语义）——门控不是「一律
//      隐藏」的负控证明。
//   E3 真点开仍走老链路（左栏文件列表行 + canvas filechanges 页签）——门控与入口功效
//      一体两面的对照臂。
//   E4 同一把尺的静态单源：js/diffEntryGate.js 导出 hasUnreviewedChanges 且
//      chat/injectedRows.js 与 js/diffView/shell.js 都消费它（不许各写判据）。
//
// 装置同 tests/chat-diff-canvas.spec.mjs（route 伺服真身 web/ 树 + mock WS 握手，
// 无后端、无 sbt、不碰 8080）。自查力：把 E2 的载荷改成零变更 → E2/E3 红。
//
// 用法：node tests/diff-entry-gate.spec.mjs
// 退出码：0 全绿；1 有失败项；2 环境缺口（web 树缺失）。

import { chromium } from 'playwright';
import { existsSync, mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const WEB = resolve(process.env.WEB_DIR || join(REPO, 'src', 'main', 'resources', 'web'));
if (!existsSync(join(WEB, 'index.html'))) {
  console.error(`SKIP: web 树缺失（WEB=${WEB}）`);
  process.exit(2);
}
const PORT = Number(process.env.PORT || 8237);
// 实拍留证（作者令 c：完工卡徽标的有/无两态）——只写图，不参与判据。
const SHOTS = resolve(process.env.SHOTS_DIR || join(REPO, '.stand', 'tmp', 'task-4623-b2c639fe', 'evidence', 'entry-gate'));
mkdirSync(SHOTS, { recursive: true });
const SID = 'e2e-entry-gate';
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
};

let pass = 0; let fail = 0;
const ok = (name, cond, extra = '') => {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (cond) pass++; else fail++;
};

// ── 载荷：零变更（无未审变更）/ 有变更（未审在场）────────────────────────────
const ZERO_PAYLOAD = {
  nodeId: 'delegate-zero-change',
  generatedAt: 1791999000100,
  root: '/tmp/ws-e2e',
  files: [
    { path: 'docs/renamed-a.md', changeType: 'renamed', added: 0, removed: 0, source: 'git' },
    { path: 'assets/blob.bin', changeType: 'modified', added: 0, removed: 0, source: 'git', degradedReason: 'binary-file' },
  ],
};
const REAL_PAYLOAD = {
  nodeId: 'delegate-real-change',
  generatedAt: 1791999000200,
  root: '/tmp/ws-e2e',
  files: [
    { path: 'src/app.js', changeType: 'modified', added: 3, removed: 1, source: 'git', diffText: '@@ -1,2 +1,3 @@\n-a\n+b\n+c' },
  ],
};

async function boot(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'en');
    // 事件注入消息缺省关闭（sidebar.js mainDisplayOn）⇒ 夹具显式开蓝。
    localStorage.setItem('nebflow_mainBlueMessages', '1');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
    });
  });
  await page.goto(`http://localhost:${PORT}/`);
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });
  await page.waitForTimeout(250);
}

async function inject(page, payload, header) {
  await page.evaluate(({ payload, header }) => import('/js/state.js').then((mod) => {
    const s = mod.default;
    s.ws.onmessage({
      data: JSON.stringify({
        type: 'user', injected: true, sessionId: s.activeSessionId,
        source: 'delegate', eventType: 'completed', header,
        text: 'batch finished', timestamp: Date.now(), fileChanges: payload,
      }),
    });
  }), { payload, header });
  await page.waitForTimeout(350);
}

let browser = null;
try {
  // ── E4 静态单源（先跑，纯源码断言）────────────────────────────────────────
  const gateSrc = readFileSync(join(WEB, 'js', 'diffEntryGate.js'), 'utf8');
  const rowsSrc = readFileSync(join(WEB, 'js', 'chat', 'injectedRows.js'), 'utf8');
  const shellSrc = readFileSync(join(WEB, 'js', 'diffView', 'shell.js'), 'utf8');
  ok('E4 入口门控单源：diffEntryGate 导出 hasUnreviewedChanges/ledgerVisible，且 rows+shell 消费它',
    /export function hasUnreviewedChanges/.test(gateSrc)
      && /export function ledgerVisible/.test(gateSrc)
      && /hasUnreviewedChanges/.test(rowsSrc)
      && /ledgerVisible/.test(shellSrc));

  browser = await chromium.launch();
  const page = await (await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'dark' })).newPage();
  /** @type {string[]} */ const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message)));
  await boot(page);

  // ── E1 无未审变更 ⇒ 零徽标 ───────────────────────────────────────────────
  await inject(page, ZERO_PAYLOAD, 'DELEGATE · stand · zero · COMPLETED');
  const zeroRead = await page.evaluate(() => {
    const bubble = document.querySelector('.bubble.injected');
    return {
      bubble: !!bubble,
      note: document.querySelectorAll('.bubble.injected .nf-rcpt-note').length,
      name: (document.querySelector('.bubble.injected .nf-rcpt-name') || {}).textContent || '',
    };
  });
  ok('E1 无未审变更 ⇒ 完工卡零 diff 徽标（入口不存在，卡头仍在）',
    zeroRead.bubble && zeroRead.note === 0 && /zero/.test(zeroRead.name), JSON.stringify(zeroRead));

  await page.locator('.bubble.injected').last().screenshot({ path: join(SHOTS, 'rcpt-badge-absent.png') }).catch(() => {});

  // ── E2 有未审变更 ⇒ 徽标在场且可点 ────────────────────────────────────────
  await inject(page, REAL_PAYLOAD, 'DELEGATE · stand · real · COMPLETED');
  const realRead = await page.evaluate(() => {
    const notes = [...document.querySelectorAll('.bubble.injected .nf-rcpt-note')];
    const last = notes[notes.length - 1];
    return {
      total: notes.length,
      text: last ? (last.textContent || '').replace(/\s+/g, ' ').trim() : '',
      tag: last ? last.tagName.toLowerCase() : '',
      pressed: last ? last.getAttribute('aria-pressed') : null,
    };
  });
  ok('E2 有未审变更 ⇒ 徽标在场（唯一一颗，button 语义 + 计数）',
    realRead.total === 1 && realRead.tag === 'button' && /\+3/.test(realRead.text) && /−1/.test(realRead.text)
      && realRead.pressed === 'false', JSON.stringify(realRead));

  await page.locator('.bubble.injected').last().screenshot({ path: join(SHOTS, 'rcpt-badge-present.png') }).catch(() => {});
  await page.locator('.bubble.injected .nf-rcpt-note').last().screenshot({ path: join(SHOTS, 'rcpt-badge-closeup.png') }).catch(() => {});

  // ── E3 真点开仍有效（左栏文件列表 + canvas filechanges 页签）───────────────
  await page.locator('.bubble.injected .nf-rcpt-note').click();
  await page.waitForSelector('#panel-filechanges .nfp-list .nf-fc', { state: 'visible', timeout: 10000 });
  const opened = await page.evaluate(() => ({
    rows: document.querySelectorAll('#panel-filechanges .nfp-list .nf-fc').length,
    tabs: [...document.querySelectorAll('.canvas-tab-pane')].map((t) => t.dataset.type).filter(Boolean),
    pressed: (document.querySelector('.bubble.injected .nf-rcpt-note') || {}).getAttribute
      ? document.querySelector('.bubble.injected .nf-rcpt-note').getAttribute('aria-pressed') : null,
  }));
  ok('E3 点徽标仍走真链路（面板 1 行 + filechanges 页签 + 激活态随批）',
    opened.rows === 1 && opened.tabs.includes('filechanges') && opened.pressed === 'true', JSON.stringify(opened));

  ok('E0 装置零 pageerror', errors.length === 0, errors.slice(0, 3).join(' | '));
} catch (e) {
  ok('SPEC 驱动中断（红面：入口门控关键元素缺失）', false, String((e && e.message) || e).slice(0, 240));
} finally {
  if (browser) await browser.close();
}

console.log(`\n${fail === 0 ? '✅' : '❌'} diff-entry-gate: ${pass} passed, ${fail} failed`);
process.exit(fail === 0 ? 0 : 1);
