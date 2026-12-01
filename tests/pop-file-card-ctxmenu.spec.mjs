#!/usr/bin/env node
// tests/pop-file-card-ctxmenu.spec.mjs — Pop 文件卡右键菜单门禁（pop-file-card-ctx
// 批 2026-12-01）。
//
// 作者令逐字：「首先，为什么我们pop的文件旁边多了一个引用的图标，这个样式需要回滚。
// 要去掉这个引用的图标。第二个就是我们需要对Pop的文件的右键的能力进行增强，比如可以
// 支持右键复制路径（这个我应该做了，但是没有合并），支持在所在设备的文件浏览器打开。」
//
// ── 门禁读数（全部打在真右键路径 + 真请求 body + 真文件系统判据上）─────────
//   P1 任务A回滚钉面：Pop 文件卡不得再带逐卡引用图标（.fc-quote-btn 撤下，
//      20b357f6b 来源），行 footer 引用钮仍在（引用语义零缩水）。
//   P2 右键菜单两项：桌面真右键 → .fm-context-menu 恰好两项 [复制路径, 在访达中
//      显示]（文案 = 引擎能力面 target 选键，非前端猜平台）。
//   P3 复制路径真写剪贴板：点项 → navigator.clipboard.readText() 逐字 = 卡片路径。
//   P4 本机定位真动作：受控目录**真实文件**；点项 ⇒ 恰好一条不带 dryRun 的
//      POST /api/reveal-path，body.path 逐字（含空格括号）；应答 ok ⇒ 零 toast。
//   P5 文件已不存在 ⇒ 不假装成功：夹具真删路径；点项 ⇒ 只有 dryRun 探测、零动作
//      请求 + 「文件已不存在」toast（不静默）。
//   P6 远端腿：跨机卡（device+remotePath）⇒ 菜单第二项 =「在所在设备的文件浏览器
//      中打开」，点项 POST body 带 device + path=remotePath；对端过旧应答
//      （code=peer-too-old）⇒「对端引擎版本较旧或不支持该操作…」toast（显式，禁静默）。
//   P7 手机层：长按/系统 contextmenu 同入口 → 全屏动作表（.fm-context-menu +
//      mobileSheetBack），两项齐。
//   P8 零 console error（资源 404 噪声过滤）。
//
// ── 装置 ─────────────────────────────────────────────────────────────────
// 零宿主接触：本地静态服务器（默认端口 18483）供仓内 web 树 + 本机 WS mock；
// 唯一后端接触面 = `page.route('**/api/reveal-path')` 的 mock，其「文件还在吗」
// 判据由**真实文件系统**回答（existsSync），结构性不可能碰到宿主 6138。
//
// 用法：node tests/pop-file-card-ctxmenu.spec.mjs [--shots=<dir>]
// 退出码：0 = 全绿；1 = 有 FAIL；2 = 装置错误。

import { readFileSync, mkdirSync, existsSync, writeFileSync, rmSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const argOf = (k, d) => {
  const a = process.argv.find((x) => x.startsWith(`--${k}=`));
  return a ? a.slice(k.length + 3) : d;
};
const WEB_DIR = resolve(argOf('web', process.env.NEBFLOW_WEB_ROOT || join(ROOT, 'src/main/resources/web')));
const PORT = Number(argOf('port', 18483));
const BASE = `http://127.0.0.1:${PORT}`;
const OUT = argOf('shots', join(ROOT, 'evidence', 'pop-file-card-ctxmenu'));
mkdirSync(OUT, { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ── 夹具：受控目录里两个真实文件（其一名字带空格括号）+ 一个真删除路径 ──
const FIX = join(ROOT, '.stand', 'tmp', 'popcard-ctx-fixture');
mkdirSync(FIX, { recursive: true });
const ALIVE = join(FIX, '把 报告 (终版).md');
const REMOTE_LOCAL_PICKUP = join(FIX, 'pickup-copy.md');
const GONE = join(FIX, '已经 删掉的稿.md');
writeFileSync(ALIVE, '# 活着的文件\n\nPop 文件卡右键门禁夹具。\n');
writeFileSync(REMOTE_LOCAL_PICKUP, '# pickup 副本身份\n');
if (existsSync(GONE)) rmSync(GONE); // 确保判据「不存在」由真实文件系统回答
const exists = (p) => existsSync(p);

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf', '.ico': 'image/x-icon',
};
if (!existsSync(join(WEB_DIR, 'index.html'))) {
  console.error(`装置错误：--web 指向的树里没有 index.html（${WEB_DIR}）`);
  process.exit(2);
}
const server = createServer((req, res) => {
  let p = decodeURIComponent(new URL(req.url, BASE).pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  let buf;
  try { buf = readFileSync(file); } catch { res.writeHead(404); res.end('not found'); return; }
  res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
  res.end(buf);
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

const rows = [];
let pass = 0, fail = 0;
function record(id, name, ok, readout) {
  rows.push({ id, name, verdict: ok ? 'PASS' : 'FAIL', readout });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${id}  ${name}\n        ${readout}`);
  if (ok) pass++; else fail++;
}

const pwRes = loadPlaywright();
const pw = pwRes.mod.playwright || pwRes.mod;
const { chromium } = pw;
const browser = await chromium.launch();

/** 注入一条 Pop 交付行（LLM Pop 交付 = buildPopArtifactRow，与生产同一渲染出口）。 */
async function seedPopRow(page, items, tag) {
  return page.evaluate(({ items, tag }) => import('/js/popArtifacts.js').then((pop) => {
    const row = pop.buildPopArtifactRow({ items }, { ts: Date.now() });
    row.dataset.testPopCard = tag;
    document.querySelector('#chat').appendChild(row);
    return row.dataset.msgId || '';
  }), { items, tag });
}

const cardOf = (page, tag) => page.locator(`#chat .row[data-test-pop-card="${tag}"] .file-card`).first();

/**
 * 起一档视口。`capability` = 引擎侧能力面应答；`peerMode` 控制远端腿 mock 行为
 * （ok / peer-too-old）。api.calls 记录 POST 面（dryRun 与动作分开记）。
 */
async function boot({ width = 1440, height = 900, mobile = false, colorScheme = 'dark',
  locale = 'zh-CN', clipboard = false,
  capability = { supported: true, platform: 'macos', target: 'finder' },
  peerMode = 'ok' } = {}) {
  const ctx = await browser.newContext({
    viewport: { width, height }, colorScheme, locale, hasTouch: !!mobile,
  });
  await ctx.addInitScript((loc) => {
    for (const k of ['nebflow', 'neblink']) {
      localStorage.setItem(k + '_token', 't');
      localStorage.setItem(k + '_locale', loc);
      localStorage.setItem(k + '_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    }
    localStorage.setItem('stand_sw', '0');
  }, locale);
  if (clipboard) await ctx.grantPermissions(['clipboard-read', 'clipboard-write'], { origin: BASE });
  const api = { calls: [], get: 0 };
  await ctx.route('**/api/**', (r) => r.fulfill({ status: 404, contentType: 'application/json', body: '{}' }));
  await ctx.route('**/api/reveal-path', async (route) => {
    const req = route.request();
    if (req.method() === 'GET') {
      api.get++;
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(capability) });
    }
    let body = {};
    try { body = JSON.parse(req.postData() || '{}'); } catch { body = {}; }
    api.calls.push({ path: body.path, device: body.device || '', dryRun: body.dryRun === true });
    // 远端腿：判据面由「对端」回答（mock 按场景定）。
    if (body.device) {
      if (peerMode === 'peer-too-old') {
        return route.fulfill({
          status: 501, contentType: 'application/json',
          body: JSON.stringify({ ok: false, code: 'peer-too-old', error: 'Unknown tool: RevealPath' }),
        });
      }
      if (peerMode === 'peer-gone') {
        return route.fulfill({
          status: 404, contentType: 'application/json',
          body: JSON.stringify({ ok: false, code: 'not-found', error: 'not-found: no such file on peer' }),
        });
      }
      return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({
          ok: true, revealed: !body.dryRun, device: body.device, platform: 'windows', target: 'explorer',
          path: body.path, ...(body.dryRun ? { exists: true, dryRun: true } : {}),
        }),
      });
    }
    // 本机腿：判据 = 真实文件系统（在/不在不是自说自话）。
    if (!body.path || !exists(body.path)) {
      return route.fulfill({
        status: 404, contentType: 'application/json',
        body: JSON.stringify({ ok: false, code: 'not-found', error: `no regular file at ${body.path}` }),
      });
    }
    return route.fulfill({
      status: 200, contentType: 'application/json',
      body: JSON.stringify({
        ok: true, platform: capability.platform || 'macos', target: capability.target || 'finder',
        path: body.path, command: ['/usr/bin/open', '-R', body.path],
        ...(body.dryRun ? { exists: true, regularFile: true, dryRun: true } : { revealed: true }),
      }),
    });
  });
  await ctx.routeWebSocket(/\/ws/, (ws) => {
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 's1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }],
      activeId: 's1', folders: [],
    }));
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
  });
  const page = await ctx.newPage();
  const jserr = [];
  page.on('pageerror', (e) => jserr.push(String(e.message || e).slice(0, 200)));
  await page.goto(`${BASE}/index.html`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector(mobile ? 'body.mobile-layer' : '#activity-bar', { timeout: 20000 });
  await sleep(900);
  return { ctx, page, api, jserr };
}

const MENU_PROBE = `(() => {
  const m = document.querySelector('.fm-context-menu');
  if (!m) return { open: false };
  const buttons = [...m.querySelectorAll('button')].filter((b) => !b.classList.contains('mfs-back'));
  return {
    open: true,
    isSheet: !!m.querySelector('.mfs-back'),
    labels: buttons.map((b) => (b.textContent || '').replace(/\\s+/g, ' ').trim()),
  };
})()`;
const menuOf = (page) => page.evaluate(MENU_PROBE);

const TOAST_PROBE = `(() => {
  const nodes = [...document.querySelectorAll('.nebflow-toast')]
    .filter((n) => n.getClientRects().length > 0);
  return { n: nodes.length, texts: nodes.map((n) => (n.textContent || '').replace(/\\s+/g, ' ').trim().slice(0, 120)) };
})()`;
const toastOf = (page) => page.evaluate(TOAST_PROBE);

async function dismissMenu(page) {
  await page.mouse.click(8, 8);
  await sleep(220);
}

// ═══ P1：任务A回滚钉面（卡上零引用图标；行 footer 引用钮仍在）═══
{
  const { ctx, page } = await boot({});
  await seedPopRow(page, [{ kind: 'file', name: 'DOSTEL现状与阻塞.md', path: ALIVE, ext: 'md' }], 'local');
  await sleep(300);
  const probe = await page.evaluate((tag) => {
    const row = document.querySelector(`#chat .row[data-test-pop-card="${tag}"]`);
    return {
      cards: row.querySelectorAll('.file-card').length,
      cardQuote: row.querySelectorAll('.file-card .fc-quote-btn, .file-card .msg-quote-item-btn').length,
      footerQuote: !!row.querySelector(':scope > .duration-badge .msg-quote-btn'),
      fwd: !!row.querySelector('.file-card .fwd-btn'),
      cardText: (row.querySelector('.file-card .fc-name') || {}).textContent || '',
    };
  }, 'local');
  record('P1', 'Pop 文件卡零逐卡引用图标（20b357f6b .fc-quote-btn 已回滚）+ 行 footer 引用钮仍在',
    probe.cards === 1 && probe.cardQuote === 0 && probe.footerQuote && probe.fwd
      && probe.cardText === 'DOSTEL现状与阻塞.md',
    JSON.stringify(probe));
  await ctx.close();
}

// ═══ P2 + P3：桌面右键两项 + 复制路径真写剪贴板 ═══
{
  const { ctx, page, api } = await boot({ clipboard: true });
  await seedPopRow(page, [{ kind: 'file', name: 'DOSTEL现状与阻塞.md', path: ALIVE, ext: 'md' }], 'copy');
  await sleep(300);
  await cardOf(page, 'copy').click({ button: 'right' });
  await sleep(350);
  const m = await menuOf(page);
  await page.screenshot({ path: join(OUT, 'p2-ctx-menu-dark.png') });
  record('P2', '桌面右键 → 菜单恰好两项 [复制路径, 在访达中显示]（文案 = 引擎 target 选键）',
    m.open && m.labels.length === 2 && m.labels[0] === '复制路径' && m.labels[1] === '在访达中显示',
    `open=${m.open} labels=${JSON.stringify(m.labels)}`);

  await page.locator('.fm-context-menu button', { hasText: '复制路径' }).first().click();
  await sleep(350);
  const clip = await page.evaluate(() => navigator.clipboard.readText());
  record('P3', '复制路径 ⇒ 剪贴板逐字 = 卡片 path（含空格括号）',
    clip === ALIVE, `clipboard=${JSON.stringify(clip)} expected=${JSON.stringify(ALIVE)}`);
  // 菜单打开时探测先发（同一份判据预热，探测腿设计如此）；点复制路径 ⇒ 零**新增**请求。
  record('P3b', '菜单开 = 恰一条 dryRun 探测；点复制路径零新增请求',
    api.calls.length === 1 && api.calls[0].dryRun === true && api.calls[0].path === ALIVE,
    `calls=${JSON.stringify(api.calls)}`);
  await dismissMenu(page);
  await ctx.close();
}

// ═══ P4：本机定位真动作（真实文件 → 恰一条不带 dryRun 的 POST，path 逐字）═══
{
  const { ctx, page, api } = await boot({});
  await seedPopRow(page, [{ kind: 'file', name: '把 报告 (终版).md', path: ALIVE, ext: 'md' }], 'reveal');
  await sleep(300);
  await cardOf(page, 'reveal').click({ button: 'right' });
  await sleep(350);
  const before = api.calls.length;
  await page.locator('.fm-context-menu button', { hasText: '在访达中显示' }).first().click();
  await sleep(600);
  const after = api.calls.slice(before);
  const live = after.filter((c) => !c.dryRun);
  const t = await toastOf(page);
  record('P4', '点「在访达中显示」⇒ 恰一条 POST{path} 逐字（真实文件判据），成功零 toast',
    live.length === 1 && live[0].path === ALIVE && live[0].device === '' && t.n === 0,
    `calls=${JSON.stringify(after)} toasts=${JSON.stringify(t)}`);
  await dismissMenu(page);
  await ctx.close();
}

// ═══ P5：文件已不存在 ⇒ 探测后点项只出提示、零动作请求（不静默）═══
{
  const { ctx, page, api } = await boot({});
  await seedPopRow(page, [{ kind: 'file', name: '已经 删掉的稿.md', path: GONE, ext: 'md' }], 'gone');
  await sleep(300);
  await cardOf(page, 'gone').click({ button: 'right' });
  await sleep(350);
  // 菜单打开时探测先发（真实文件系统判 not-found）；此后点项零新增请求。
  const sinceOpen = api.calls.slice();
  await page.locator('.fm-context-menu button', { hasText: '在访达中显示' }).first().click();
  await sleep(600);
  const afterClick = api.calls.slice();
  const t = await toastOf(page);
  record('P5', '文件已不存在 ⇒ 开菜单恰一条 dryRun 探测；点项零动作请求 + 「文件已不存在」toast',
    sinceOpen.length === 1 && sinceOpen[0].dryRun === true && sinceOpen[0].path === GONE
      && afterClick.length === 1 && t.n >= 1 && t.texts.some((x) => x.includes('文件已不存在')),
    `sinceOpen=${JSON.stringify(sinceOpen)} afterClick=${afterClick.length} toasts=${JSON.stringify(t)}`);
  await dismissMenu(page);
  await ctx.close();
}

// ═══ P6：远端腿（跨机卡）═══
{
  // 6a：正常对端 ⇒ POST 带 device + path=remotePath，成功零 toast。
  {
    const { ctx, page, api } = await boot({});
    await seedPopRow(page, [{
      kind: 'file', name: '远端报告.md', path: REMOTE_LOCAL_PICKUP,
      device: 'Mashiros-MacBook-Pro', remotePath: '/Users/kaiyu/notes/远端报告.md', ext: 'md',
    }], 'remote');
    await sleep(300);
    await cardOf(page, 'remote').click({ button: 'right' });
    await sleep(350);
    const m = await menuOf(page);
    await page.screenshot({ path: join(OUT, 'p6-remote-menu-dark.png') });
    record('P6a-1', '跨机卡第二项 =「在所在设备的文件浏览器中打开」（远端卡不问本机能力面）',
      m.open && m.labels.includes('在所在设备的文件浏览器中打开'), `labels=${JSON.stringify(m.labels)}`);
    const before = api.calls.length;
    await page.locator('.fm-context-menu button', { hasText: '在所在设备的文件浏览器中打开' }).first().click();
    await sleep(600);
    const after = api.calls.slice(before);
    const live = after.filter((c) => !c.dryRun);
    const t = await toastOf(page);
    record('P6a-2', '点项 ⇒ POST{path=remotePath, device}（远端路径逐字），成功零 toast',
      live.length === 1 && live[0].path === '/Users/kaiyu/notes/远端报告.md'
        && live[0].device === 'Mashiros-MacBook-Pro' && t.n === 0,
      `calls=${JSON.stringify(after)} toasts=${JSON.stringify(t)}`);
    await dismissMenu(page);
    await ctx.close();
  }
  // 6b：对端过旧 ⇒ 显式 toast（禁静默）。探测在开菜单时已落（peer 判据 mock 501），
  // 点项零新增请求、toast = 对端引擎过旧文案。
  {
    const { ctx, page, api } = await boot({ peerMode: 'peer-too-old' });
    await seedPopRow(page, [{
      kind: 'file', name: '远端报告.md', path: REMOTE_LOCAL_PICKUP,
      device: 'Mashiros-MacBook-Pro', remotePath: '/Users/kaiyu/notes/远端报告.md', ext: 'md',
    }], 'remote-old');
    await sleep(300);
    await cardOf(page, 'remote-old').click({ button: 'right' });
    await sleep(350);
    const sinceOpen = api.calls.slice();
    await page.locator('.fm-context-menu button', { hasText: '在所在设备的文件浏览器中打开' }).first().click();
    await sleep(600);
    const afterClick = api.calls.slice();
    const t = await toastOf(page);
    record('P6b', '对端引擎过旧（peer-too-old）⇒「对端引擎版本较旧或不支持该操作…」显式 toast',
      sinceOpen.length === 1 && sinceOpen[0].dryRun === true && sinceOpen[0].device === 'Mashiros-MacBook-Pro'
        && afterClick.length === 1 && t.n >= 1 && t.texts.some((x) => x.includes('对端引擎版本较旧')),
      `sinceOpen=${JSON.stringify(sinceOpen)} afterClick=${afterClick.length} toasts=${JSON.stringify(t)}`);
    await dismissMenu(page);
    await ctx.close();
  }
}

// ═══ P7：手机层（长按 + 系统 contextmenu 同入口 → 全屏动作表）═══
{
  const { ctx, page } = await boot({
    width: 375, height: 812, mobile: true,
    capability: { supported: true, platform: 'linux', target: 'file-manager' },
  });
  await seedPopRow(page, [{ kind: 'file', name: 'DOSTEL现状与阻塞.md', path: ALIVE, ext: 'md' }], 'mobile');
  await sleep(300);
  // 手机层页 deck（#mobile-pages）盖在 #chat 之上，真指针点击会被 deck 拦截
  // （Playwright actionability 实证）——本闸读数打在**事件路径**上：直接向卡片
  // dispatch contextmenu / TouchEvent（与真长按派发的事件流同形），不走命中测试。
  const cardBox = await cardOf(page, 'mobile').evaluate((el) => {
    const r = el.getBoundingClientRect();
    return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + Math.min(r.height / 2, 120)), found: !!el };
  });
  // 腿①：Android 长按原生补发的 contextmenu。
  await page.evaluate(({ tag, x, y }) => {
    const el = document.querySelector(`#chat .row[data-test-pop-card="${tag}"] .file-card`);
    el.dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, cancelable: true, clientX: x, clientY: y }));
  }, { tag: 'mobile', x: cardBox.x, y: cardBox.y });
  await sleep(400);
  const m1 = await menuOf(page);
  await page.screenshot({ path: join(OUT, 'p7-mobile-sheet-dark.png') });
  record('P7a', '手机层 contextmenu（Android 长按原生腿）→ 全屏动作表两项齐',
    cardBox.found && m1.open && m1.isSheet && m1.labels.length === 2
      && m1.labels.includes('复制路径') && m1.labels.includes('在文件管理器中打开'),
    `found=${cardBox.found} open=${m1.open} isSheet=${m1.isSheet} labels=${JSON.stringify(m1.labels)}`);
  await dismissMenu(page);
  // 腿②：iOS 无原生 contextmenu ⇒ 600ms 长按计时腿。
  const fired = await page.evaluate(({ tag, x, y }) => {
    const el = document.querySelector(`#chat .row[data-test-pop-card="${tag}"] .file-card`);
    if (!el || typeof Touch === 'undefined') return 'no-touch-api';
    const t = new Touch({ identifier: 1, target: el, clientX: x, clientY: y });
    el.dispatchEvent(new TouchEvent('touchstart', { touches: [t], bubbles: true, cancelable: true }));
    return 'dispatched';
  }, { tag: 'mobile', x: cardBox.x, y: cardBox.y });
  await sleep(900);
  const m2 = await menuOf(page);
  record('P7b', '手机层 600ms 长按计时腿 → 同一枚动作表（iOS 无原生 contextmenu 的补口）',
    fired === 'dispatched' && m2.open && m2.isSheet && m2.labels.length === 2,
    `fired=${fired} open=${m2.open} isSheet=${m2.isSheet} labels=${JSON.stringify(m2.labels)}`);
  await dismissMenu(page);
  await ctx.close();
}

// ═══ P8：零 console error ═══
{
  const { ctx, page, jserr } = await boot({});
  await seedPopRow(page, [{ kind: 'file', name: 'DOSTEL现状与阻塞.md', path: ALIVE, ext: 'md' }], 'errcheck');
  await sleep(300);
  await cardOf(page, 'errcheck').click({ button: 'right' });
  await sleep(300);
  await dismissMenu(page);
  record('P8', '零 pageerror（右键菜单全链路）', jserr.length === 0, `jserr=${JSON.stringify(jserr)}`);
  await ctx.close();
}

console.log(`\n=== pop-file-card-ctxmenu: ${pass} PASS / ${fail} FAIL ===`);
if (fail > 0) {
  console.log('\n"FAIL" 细目:');
  rows.filter((r) => r.verdict === 'FAIL').forEach((r) => console.log(`  ${r.id}  ${r.name}`));
}
server.close();
process.exit(fail > 0 ? 1 : 0);
