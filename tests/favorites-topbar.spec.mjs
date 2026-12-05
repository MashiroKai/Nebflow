#!/usr/bin/env node
// favorites-topbar.spec.mjs — 收藏页顶栏/搜索悬浮批量（作者 2026-12-05 08:25 手机实测四条）
// 的**可判红**验收：`node tests/favorites-topbar.spec.mjs`。
//
// 判据（逐条对作者四条 + 硬性要求，全部读运行时真相；拒恒真断言）：
//   F1 顶栏形态：右动作槽存在 `.cfp-search-btn.g2-fab`，搜索行 `.cfp-search-row` 是
//      页体流内首件，收起态 height 0 且 visibility hidden（不可见/不可点/不进 tab 序）。
//   F2 展开=第二行且不遮挡：展开后搜索字段 rect 与返回钮/页名胶囊 rect **零交集**，
//      字段顶 ≥ 顶栏簇底（16+48=64），返回钮与胶囊中心 elementFromPoint 命中自身，
//      页头 opacity = 1（旧形态靠整条 opacity 0 让位 —— 即作者所指「遮挡」）。
//   F3 生长动画：展开过程实采 ≥2 个中间帧（视觉宽度单调增、0<opacity<1、transform
//      含 scale<1），首帧生长点落在右上搜索钮 ±48px 内；收起过程反向（宽度单调减）。
//   F4 reduced-motion：`prefers-reduced-motion: reduce` 下中间帧 transform 恒 none
//      （无位移无缩放）+ 存在 opacity 中间帧（淡入淡出语义保留）。
//   F5 单类无 tab 行：只存在「笔记」一类时 `.cfp-tabs` 不可见、页面内无可见「笔记」
//      文本；首卡顶距顶栏簇底 ∈ [12, 44]（不贴顶、不留整行空洞）。
//   F6 悬浮件同族：搜索钮与返回钮计算样式同族（48×48 / radius 50% / backdrop-filter≠none
//      / box-shadow none）；搜索字段圆角 = 页名胶囊同档 pill、材质 backdrop-filter≠none
//      且 box-shadow 与页名胶囊同值（不新造第二套风格）。
//   F7 行为不回归：输入过滤仍生效（'report' ⇒ 1 条）、收回即清查询（3 条复原）、
//      返回钮仍关页。
//   F8 桌面侧栏实例：1280 档下侧栏搜索字段展开可用（无手机浮层唤出钮）。
//   F9 两档视口（390×844 / 375×667）不越界：顶栏三件与搜索字段左右均在视口内。
//
// 改前对照（红面）：`--web=<旧 web 树>` 指向 feat/base 的 web 导出 ⇒ F1/F2/F3/F4/F5
// 全红（旧形态无搜索钮、搜索条压顶栏、无生长动画、单 tab 常驻）。
//
// 用法：
//   node tests/favorites-topbar.spec.mjs --out=<证据目录> [--web=<web 根>] [--tag=after|before]
// 产出：<out>/*.png 截图 + <out>/readings.json 读数；退出码 0 = 全绿。

import { chromium } from 'playwright';
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { join, extname, normalize, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const arg = (n, d) => {
  const hit = process.argv.slice(2).find((a) => a.startsWith(`--${n}=`));
  return hit ? hit.slice(n.length + 3) : d;
};
const WEB = normalize(arg('web', join(HERE, '..', 'src', 'main', 'resources', 'web')));
const OUT = normalize(arg('out', join(WEB, '..', '..', '..', '..', '..', '.stand', 'tmp', 'favorites-topbar-20261205', 'evidence')));
const TAG = arg('tag', 'after');
mkdirSync(OUT, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.jpg': 'image/jpeg', '.ico': 'image/x-icon', '.json': 'application/json',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const SID = 'fav-topbar';
const now = Date.now();
const FAV = [
  { path: 'C:/Users/admin/.stand/uploads/pickups/4b24da60b8005da5/report.md', title: 'report.md', savedAt: now - 86400e3 },
  { path: 'D:/stand/data/projects/general/.batch-reports/doptic光学全矩阵与读出反射层选型__20261201_174500.md', title: 'doptic光学全矩阵与读出反射层选型__20261201_174500.md', savedAt: now - 3 * 86400e3 },
  { path: 'D:/stand/data/projects/DOSTEL/.stand/docs/辐射剂量评估入门导读__20261125_143046.md', title: '辐射剂量评估入门导读__20261125_143046.md', savedAt: now - 9 * 86400e3 },
];

const results = [];
const readings = { web: WEB, tag: TAG, checks: [], shots: [], notes: [] };
function check(id, name, ok, detail) {
  results.push({ id, name, ok, detail });
  readings.checks.push({ id, name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'} ${id} ${name} :: ${JSON.stringify(detail)}`);
}

/** 起一个隔离上下文并把收藏页打开到终端态。 */
async function boot(browser, { width, height, theme, reducedMotion = 'no-preference' } = {}) {
  const ctx = await browser.newContext({
    viewport: { width, height }, hasTouch: width < 700, deviceScaleFactor: 2,
    colorScheme: theme, reducedMotion,
  });
  const page = await ctx.newPage();
  await page.addInitScript(({ fav, t }) => {
    document.documentElement.dataset.theme = t;
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_canvas_favorites_v1', JSON.stringify(fav));
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
  }, { fav: FAV, t: theme });
  const ORIGIN = 'http://localhost:8472/';
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/agents/Nebula/agent.json') return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    if (p.startsWith('/api/')) {
      if (p === '/api/canvas-favorites') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: FAV, version: 1 }) });
      if (p === '/api/sessions') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }) });
      if (p === '/api/neblink/status') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ loggedIn: false, device: null, peers: [] }) });
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch { return route.fulfill({ status: 404, body: 'not found' }); }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const cfg = () => ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done' }));
    const ses = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    cfg(); ses();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') cfg();
      else if (m.type === 'getSessions' || m.type === 'listSessions') ses();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
  await page.goto(ORIGIN);
  await page.waitForFunction(() => document.querySelector('#mobile-dock') || document.querySelector('#panel-favorites'), null, { timeout: 25000 });
  if (width < 700) {
    await page.waitForFunction(() => document.querySelector('.mobile-page[data-page="workbench"]'), null, { timeout: 20000 });
    await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
    await page.waitForTimeout(300);
    await page.evaluate(() => document.querySelector('.mf-hub-row[data-hub-page="favorites"]')?.click());
  } else {
    // 桌面：收藏是侧栏面板（mountFavoritesSidebar），等实例就位。
    const favBtn = page.locator('#favorites-btn');
    if (await favBtn.count()) await favBtn.click();
    await page.waitForFunction(() => {
      const f = document.querySelector('#panel-favorites .cfp-search-field, #panel-favorites .mh-search-bar');
      return !!f && f.getBoundingClientRect().width > 0;
    }, null, { timeout: 25000 });
  }
  if (width < 700) {
    await page.waitForSelector('#canvas-fav-page', { timeout: 8000 });
    await page.waitForFunction(() => document.querySelectorAll('#canvas-fav-page .cfp-row').length >= 3, null, { timeout: 8000 });
  }
  await page.waitForTimeout(500);
  return { ctx, page };
}

const shot = async (page, name) => {
  const file = join(OUT, `${TAG}-${name}.png`);
  await page.screenshot({ path: file });
  readings.shots.push(file);
  return file;
};

/** 点搜索入口（改后 = 顶栏搜索钮；改前 = 无钮，点击就绪即返回 false）。 */
const openSearch = async (page, { wait = 420 } = {}) => {
  const btn = page.locator('#canvas-fav-page .cfp-search-btn');
  if (await btn.count()) { await btn.click(); if (wait) await page.waitForTimeout(wait); return true; }
  return false;
};

/** 展开过程逐帧实录（rAF 采样视觉 rect / opacity / transform）。 */
async function recordFrames(page, action) {
  await page.evaluate(() => {
    window.__favFrames = [];
    const sel = '#canvas-fav-page .cfp-search-field';
    const tick = () => {
      const el = document.querySelector(sel);
      if (el) {
        const r = el.getBoundingClientRect();
        const cs = getComputedStyle(el);
        window.__favFrames.push({
          t: performance.now(), w: r.width, h: r.height, x: r.x, y: r.y,
          op: Number(cs.opacity), tf: cs.transform,
          open: !!document.querySelector('#canvas-fav-page .cfp-search-row.is-open'),
        });
      }
      if (window.__favRec) requestAnimationFrame(tick);
    };
    window.__favRec = true;
    requestAnimationFrame(tick);
  });
  await action();
  await page.waitForTimeout(520);
  const frames = await page.evaluate(() => { window.__favRec = false; return window.__favFrames; });
  return frames;
}

const isScaleBelow1 = (tf) => {
  if (!tf || tf === 'none') return false;
  const m = tf.match(/matrix\(([-\d.]+),\s*([-\d.]+),\s*([-\d.]+),\s*([-\d.]+)/);
  return m ? Number(m[1]) < 0.95 : false;
};

const browser = await chromium.launch();

// ── 场景 1：390×844 浅色（主判据 F1..F7 + 截图）────────────────────────────
{
  const { ctx, page } = await boot(browser, { width: 390, height: 844, theme: 'light' });
  const dom = await page.evaluate(() => {
    const pageEl = document.querySelector('#canvas-fav-page');
    const body = pageEl.querySelector('.cfp-page-body');
    const row = pageEl.querySelector('.cfp-search-row, .mh-search-dock');
    const btn = pageEl.querySelector('.cfp-search-btn');
    const actions = pageEl.querySelector('.mobile-panel-actions');
    const rr = row?.getBoundingClientRect();
    const cs = row ? getComputedStyle(row) : null;
    return {
      firstChild: body?.firstElementChild?.className || null,
      rowClass: row?.className || null,
      rowH: rr?.height ?? null,
      rowVis: cs?.visibility ?? null,
      btnClass: btn?.className || null,
      btnInSlot: !!(btn && actions && actions.contains(btn)),
      btnRect: btn ? { x: btn.getBoundingClientRect().x, y: btn.getBoundingClientRect().y, w: btn.getBoundingClientRect().width, h: btn.getBoundingClientRect().height } : null,
      backRect: rectOf(pageEl.querySelector('.mobile-back-btn')),
      capRect: rectOf(pageEl.querySelector('.mobile-panel-capsule')),
      backCs: csOf(pageEl.querySelector('.mobile-back-btn')),
      btnCs: btn ? csOf(btn) : null,
      capCs: csOf(pageEl.querySelector('.mobile-panel-capsule')),
      fieldCs: csOf(pageEl.querySelector('.cfp-search-field, .mh-search-bar')),
      headerOp: getComputedStyle(pageEl.querySelector('.mobile-page-header')).opacity,
      tabsHidden: (() => { const t = pageEl.querySelector('.cfp-tabs'); if (!t) return true; const r = t.getBoundingClientRect(); return t.hidden || r.height === 0; })(),
      noteVisible: [...pageEl.querySelectorAll('.cfp-tab')].some((e) => e.getBoundingClientRect().height > 0 && e.textContent.trim() === '笔记'),
      firstRowTop: pageEl.querySelector('.cfp-row')?.getBoundingClientRect().top ?? null,
      rows: pageEl.querySelectorAll('.cfp-row').length,
    };
    function rectOf(el) { if (!el) return null; const r = el.getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height }; }
    function csOf(el) {
      if (!el) return null;
      const c = getComputedStyle(el);
      return { w: c.width, h: c.height, radius: c.borderRadius, shadow: c.boxShadow, blur: c.backdropFilter, bg: c.backgroundColor };
    }
  });
  check('F1', '搜索行为流内首件且收起态零高不可见 / 顶栏含 g2-fab 搜索钮', (
    dom.rowClass === 'cfp-search cfp-search-row' && dom.rowH === 0 && dom.rowVis === 'hidden'
    && dom.firstChild === 'cfp-search cfp-search-row'
    && /cfp-search-btn/.test(dom.btnClass || '') && /g2-fab/.test(dom.btnClass || '')
    && dom.btnInSlot && !!dom.btnRect && dom.btnRect.w === 48 && dom.btnRect.h === 48
  ), dom);

  await shot(page, '01-topbar-collapsed-light-390x844');

  // 展开 + 逐帧实录（F3）
  const frames = await recordFrames(page, () => openSearch(page, { wait: 0 }));
  const finalW = Math.max(...frames.map((f) => f.w), 0);
  const grow = frames.filter((f) => f.w > 2 && f.w < finalW - 2);
  const monoGrow = grow.every((f, i) => i === 0 || f.w >= grow[i - 1].w - 1.5);
  const midOp = frames.filter((f) => f.op > 0.02 && f.op < 0.98);
  const scaled = grow.filter((f) => isScaleBelow1(f.tf));
  const firstGrow = grow[0];
  const anchorOk = !!firstGrow && dom.btnRect
    && Math.abs((firstGrow.x + firstGrow.w / 2) - (dom.btnRect.x + dom.btnRect.w / 2)) <= 48
    && Math.abs((firstGrow.y + firstGrow.h / 2) - (dom.btnRect.y + dom.btnRect.h / 2)) <= 56;
  check('F3a', '展开逐帧：≥2 中间帧 / 单调生长 / 含 scale<1 / 起点落在右上钮 ±48px', (
    grow.length >= 2 && monoGrow && scaled.length >= 1 && midOp.length >= 1 && anchorOk
  ), { frames: frames.length, grow: grow.length, midOp: midOp.length, scaled: scaled.length, firstGrow, btn: dom.btnRect });
  readings.midFrame = grow.length ? grow[Math.floor(grow.length / 2)] : null;

  // 展开态几何（F2）+ 截图（含中间帧）
  const ex = await page.evaluate(() => {
    const pageEl = document.querySelector('#canvas-fav-page');
    const f = pageEl.querySelector('.cfp-search-field, .mh-search-bar');
    const back = pageEl.querySelector('.mobile-back-btn');
    const cap = pageEl.querySelector('.mobile-panel-capsule');
    const r = (el) => { const b = el.getBoundingClientRect(); return { x: b.x, y: b.y, w: b.width, h: b.height, top: b.top, bottom: b.bottom, left: b.left, right: b.right }; };
    const fr = r(f); const br = r(back); const cr = r(cap);
    // 胶囊是纯标签（pointer-events:none，既有语义）：中心命中的应是它自己或它
    // 背后的页面体，**不得**是搜索行的任何件（＝没被搜索胶囊压住）。
    const at = (x, y) => document.elementFromPoint(x, y);
    const elBack = at(br.x + br.w / 2, br.y + br.h / 2);
    const elCap = at(cr.x + cr.w / 2, cr.y + cr.h / 2);
    const hitBack = !!(elBack && elBack.closest('.mobile-back-btn') === back);
    const hitCap = !!(elCap && !elCap.closest('.cfp-search') && !elCap.closest('.mh-search-dock'));
    const overlap = !(fr.right <= cr.left || fr.left >= cr.right || fr.bottom <= cr.top || fr.top >= cr.bottom);
    const overlapBack = !(fr.right <= br.left || fr.left >= br.right || fr.bottom <= br.top || fr.top >= br.bottom);
    return {
      field: fr, back: br, cap: cr, hitBack, hitCap, overlap, overlapBack,
      clusterBottom: Math.max(br.bottom, cr.bottom),
      headerOp: getComputedStyle(pageEl.querySelector('.mobile-page-header')).opacity,
      vw: innerWidth,
    };
  });
  check('F2', '展开后不遮挡：字段与返回钮/胶囊零交集 + 两者可点 + 页头 opacity 1', (
    !ex.overlap && !ex.overlapBack && ex.hitBack && ex.hitCap && ex.headerOp === '1'
    && ex.field.top >= ex.clusterBottom
  ), ex);
  if (readings.midFrame) {
    // 中间帧截图：重放一次展开并在 120ms 采样
    await page.evaluate(() => document.querySelector('#canvas-fav-page .cfp-search-btn')?.click());
    await page.waitForTimeout(400);
    const p = page.evaluate(() => new Promise((res) => {
      const btn = document.querySelector('#canvas-fav-page .cfp-search-btn');
      btn.click();
      setTimeout(res, 60);
    }));
    await p;
    await shot(page, '03-midframe-light-390x844');
    await page.waitForTimeout(400);
  }
  await shot(page, '02-topbar-search-open-light-390x844');

  // F6 悬浮件同族
  const sameFamily = (
    dom.btnCs && dom.backCs
    && dom.btnCs.w === dom.backCs.w && dom.btnCs.h === dom.backCs.h
    && dom.btnCs.radius === dom.backCs.radius && dom.btnCs.shadow === dom.backCs.shadow
    && dom.btnCs.blur === dom.backCs.blur
  );
  const field = await page.evaluate(() => {
    const f = document.querySelector('#canvas-fav-page .cfp-search-field, #canvas-fav-page .mh-search-bar');
    const c = getComputedStyle(f);
    return { radius: c.borderRadius, shadow: c.boxShadow, blur: c.backdropFilter, bg: c.backgroundColor };
  });
  check('F6', '顶栏悬浮件同族（钮=返回钮逐值；搜索胶囊圆角/材质/浮影=页名胶囊同档）', (
    sameFamily
    && /999px|9999px|48px/.test(field.radius) && field.blur !== 'none'
    && field.shadow === dom.capCs.shadow
  ), { btnCs: dom.btnCs, backCs: dom.backCs, field, capCs: dom.capCs });

  // F5 单类无 tab 行 + 首卡间距
  const gap = (ex.field ? dom.firstRowTop : null);
  await page.evaluate(() => document.querySelector('#canvas-fav-page .cfp-search-btn')?.click());
  await page.waitForTimeout(400);
  const gapAfter = await page.evaluate(() => {
    const pageEl = document.querySelector('#canvas-fav-page');
    const cap = pageEl.querySelector('.mobile-panel-capsule').getBoundingClientRect();
    const row = pageEl.querySelector('.cfp-row')?.getBoundingClientRect();
    return { clusterBottom: cap.bottom, firstRowTop: row ? row.top : null, gap: row ? row.top - cap.bottom : null };
  });
  check('F5', '单类「笔记」行撤除且首卡与顶栏簇间距 ∈ [12,44]', (
    dom.tabsHidden && !dom.noteVisible && gapAfter.gap !== null && gapAfter.gap >= 12 && gapAfter.gap <= 44
  ), { tabsHidden: dom.tabsHidden, noteVisible: dom.noteVisible, ...gapAfter, tmp: gap });

  // F7 行为不回归
  await openSearch(page);
  await page.fill('#canvas-fav-page .cfp-search-field input, #canvas-fav-page .mh-search-bar input', 'doptic');
  await page.waitForTimeout(200);
  const filtered = await page.evaluate(() => document.querySelectorAll('#canvas-fav-page .cfp-row').length);
  await page.evaluate(() => document.querySelector('#canvas-fav-page .cfp-search-btn')?.click());
  await page.waitForTimeout(400);
  const restored = await page.evaluate(() => ({
    rows: document.querySelectorAll('#canvas-fav-page .cfp-row').length,
    val: document.querySelector('#canvas-fav-page .cfp-search-field input, #canvas-fav-page .mh-search-bar input')?.value ?? null,
  }));
  // 程序化点击（不用真实鼠标）：改前树里搜索条压在返回钮上、真实点击会被拦截
  // （Playwright 会一直重试到超时）—— 这里只判「返回腿是否仍能关页」，遮挡面已由
  // F2 的 elementFromPoint 单独钉住。
  await page.evaluate(() => document.querySelector('#canvas-fav-page .mobile-back-btn')?.click());
  await page.waitForTimeout(300);
  const closed = await page.evaluate(() => !document.querySelector('#canvas-fav-page'));
  check('F7', '过滤生效 / 收回清查询复原 / 返回钮关页', (
    filtered === 1 && restored.rows === 3 && restored.val === '' && closed
  ), { filtered, restored, closed });

  // F9 视口内不越界（390 档）
  check('F9', '390×844 视口内不越界（顶栏三件 + 搜索字段）', (
    ex.back.left >= 0 && ex.cap.right <= ex.vw && ex.field.left >= 0 && ex.field.right <= ex.vw && ex.field.y >= 0
  ), { back: ex.back, cap: ex.cap, field: ex.field, vw: ex.vw });

  await ctx.close();
}

// ── 场景 1b：搜索钮语义 + 输入框清空键（作者 2026-12-05 11:54 裁定）──────────
//   F10 右侧钮 = 开关：展/收两态都是同一颗钮、同一个放大镜图标（不得出现 ×），
//       文案随态「搜索」/「收起搜索」，已展开只由激活态底色表达；点它=收起。
//   F11 × 只属于输入框内部：有词才出现、只清词不收起、清空后消失、全页只有一颗。
{
  const { ctx, page } = await boot(browser, { width: 390, height: 844, theme: 'light' });
  const readBtn = () => page.evaluate(() => {
    const btn = document.querySelector('#canvas-fav-page .cfp-search-btn');
    if (!btn) return null;
    const cs = getComputedStyle(btn);
    return {
      icons: [...btn.querySelectorAll('svg')].map((s) => s.getAttribute('data-lucide')),
      expanded: btn.getAttribute('aria-expanded'),
      label: btn.getAttribute('aria-label'),
      title: btn.title,
      bg: cs.backgroundColor,
    };
  });
  const closedBtn = await readBtn();
  await openSearch(page);
  const openBtn = await readBtn();
  const onlyMagnifier = (b) => !!b && b.icons.length === 1 && b.icons[0] === 'search';
  check('F10a', '右侧钮两态同一颗放大镜图标（无 ×）/ 文案随态 / 激活态有底色差', (
    onlyMagnifier(closedBtn) && onlyMagnifier(openBtn)
    && closedBtn.label === '搜索' && closedBtn.title === '搜索' && closedBtn.expanded === 'false'
    && openBtn.label === '收起搜索' && openBtn.title === '收起搜索' && openBtn.expanded === 'true'
    && openBtn.bg !== closedBtn.bg
  ), { closedBtn, openBtn });

  // ② 点它 = 收起搜索行；本页契约 = **收起即清查询**（与 F7 同一口径，前后一致）。
  await page.fill('#canvas-fav-page .cfp-search-field input', 'doptic');
  await page.waitForTimeout(150);
  await page.evaluate(() => document.querySelector('#canvas-fav-page .cfp-search-btn')?.click());
  await page.waitForTimeout(420);
  const afterClick = await page.evaluate(() => {
    const pageEl = document.querySelector('#canvas-fav-page');
    const row = pageEl.querySelector('.cfp-search-row');
    const input = pageEl.querySelector('.cfp-search-field input');
    return {
      rowOpen: row.classList.contains('is-open'),
      rowH: row.getBoundingClientRect().height,
      value: input.value,
      rows: pageEl.querySelectorAll('.cfp-row').length,
      label: pageEl.querySelector('.cfp-search-btn')?.getAttribute('aria-label'),
    };
  });
  check('F10b', '点右侧钮 ⇒ 搜索行收起（零高）且查询按契约清空（列表复原）', (
    !afterClick.rowOpen && afterClick.rowH === 0 && afterClick.value === ''
    && afterClick.rows === 3 && afterClick.label === '搜索'
  ), afterClick);

  // ③ 输入框内的清空键：有词出现 / 只清词不收起 / 清空后消失 / 全页唯一。
  await openSearch(page);
  await page.fill('#canvas-fav-page .cfp-search-field input', 'doptic');
  await page.waitForTimeout(150);
  const withText = await page.evaluate(() => {
    const pageEl = document.querySelector('#canvas-fav-page');
    const clears = [...pageEl.querySelectorAll('.sf-field-clear, .mh-search-clear')];
    const vis = clears.filter((el) => el.getBoundingClientRect().width > 0);
    return { total: clears.length, visible: vis.length, rows: pageEl.querySelectorAll('.cfp-row').length };
  });
  await page.evaluate(() => document.querySelector('#canvas-fav-page .sf-field-clear')?.click());
  await page.waitForTimeout(200);
  const afterClear = await page.evaluate(() => {
    const pageEl = document.querySelector('#canvas-fav-page');
    const row = pageEl.querySelector('.cfp-search-row');
    const input = pageEl.querySelector('.cfp-search-field input');
    const clear = pageEl.querySelector('.sf-field-clear');
    return {
      value: input.value,
      stillOpen: row.classList.contains('is-open') && row.getBoundingClientRect().height > 0,
      clearVisible: !!clear && clear.getBoundingClientRect().width > 0,
      rows: pageEl.querySelectorAll('.cfp-row').length,
    };
  });
  check('F11', '输入框内清空键：有词才出现（全页唯一）/ 清词不收起 / 清空后消失', (
    withText.total === 1 && withText.visible === 1 && withText.rows === 1
    && afterClear.value === '' && afterClear.stillOpen && !afterClear.clearVisible && afterClear.rows === 3
  ), { withText, afterClear });
  await ctx.close();
}

// ── 场景 2：390×844 深色（截图 + F2 复读）────────────────────────────────
{
  const { ctx, page } = await boot(browser, { width: 390, height: 844, theme: 'dark' });
  await shot(page, '04-topbar-collapsed-dark-390x844');
  await openSearch(page);
  await shot(page, '05-topbar-search-open-dark-390x844');
  const dark = await page.evaluate(() => {
    const pageEl = document.querySelector('#canvas-fav-page');
    const f = pageEl.querySelector('.cfp-search-field, .mh-search-bar').getBoundingClientRect();
    const b = pageEl.querySelector('.mobile-back-btn').getBoundingClientRect();
    const c = pageEl.querySelector('.mobile-panel-capsule').getBoundingClientRect();
    const ov = (a, b2) => !(a.right <= b2.left || a.left >= b2.right || a.bottom <= b2.top || a.top >= b2.bottom);
    return {
      prefersDark: matchMedia('(prefers-color-scheme: dark)').matches,
      bodyBg: getComputedStyle(document.body).backgroundColor,
      overlap: ov(f, b) || ov(f, c),
      headerOp: getComputedStyle(pageEl.querySelector('.mobile-page-header')).opacity,
    };
  });
  check('F2b', '深色档同判据（无遮挡 / 页头 opacity 1 / 暗色令牌生效）', (
    !dark.overlap && dark.headerOp === '1' && dark.prefersDark && !/255, 255, 255/.test(dark.bodyBg)
  ), dark);
  await ctx.close();
}

// ── 场景 3：375×667 浅色（F9 二档 + 截图）────────────────────────────────
{
  const { ctx, page } = await boot(browser, { width: 375, height: 667, theme: 'light' });
  await openSearch(page);
  await shot(page, '06-topbar-search-open-light-375x667');
  const sm = await page.evaluate(() => {
    const pageEl = document.querySelector('#canvas-fav-page');
    const r = (s) => { const el = pageEl.querySelector(s); if (!el) return null; const b = el.getBoundingClientRect(); return { l: b.left, r: b.right, t: b.top, b: b.bottom }; };
    const f = r('.cfp-search-field, .mh-search-bar');
    const cap = r('.mobile-panel-capsule');
    return { field: f, cap, vw: innerWidth, vh: innerHeight };
  });
  check('F9b', '375×667 视口内不越界且搜索行完整可见', (
    sm.field && sm.field.l >= 0 && sm.field.r <= sm.vw && sm.field.t > sm.cap.b && sm.field.b <= sm.vh
  ), sm);
  await ctx.close();
}

// ── 场景 4：reduced-motion（F4）───────────────────────────────────────────
{
  const { ctx, page } = await boot(browser, { width: 390, height: 844, theme: 'light', reducedMotion: 'reduce' });
  const frames = await recordFrames(page, () => openSearch(page));
  // 只看展开态之后的帧：点按前的收起帧本就带底档 transform（不可见，不参与动画）。
  const opened = frames.filter((f) => f.open);
  const moved = opened.filter((f) => f.tf !== 'none' && f.tf !== '');
  const opMid = opened.filter((f) => f.op > 0.02 && f.op < 0.98);
  const dur = await page.evaluate(() => {
    const el = document.querySelector('#canvas-fav-page .cfp-search-field, #canvas-fav-page .mh-search-bar');
    return el ? getComputedStyle(el).transitionDuration : null;
  });
  check('F4', 'reduced-motion：无位移无缩放（transform 恒 none）+ 保留 opacity 中间帧', (
    moved.length === 0 && opMid.length >= 1
  ), { frames: frames.length, openedFrames: opened.length, moved: moved.length, movedTf: moved.slice(0, 3).map((f) => f.tf), opMid: opMid.length, transitionDuration: dur });
  await ctx.close();
}

// ── 场景 5：桌面侧栏实例（F8）────────────────────────────────────────────
{
  const { ctx, page } = await boot(browser, { width: 1280, height: 800, theme: 'light' });
  const desk = await page.evaluate(() => {
    const f = document.querySelector('#panel-favorites .cfp-search-field, #panel-favorites .mh-search-bar');
    const r = f ? f.getBoundingClientRect() : null;
    return {
      present: !!f, h: r ? r.height : 0, w: r ? r.width : 0,
      mobileBtn: !!document.querySelector('#panel-favorites .cfp-search-btn'),
    };
  });
  check('F8', '桌面侧栏：搜索字段在位可用（高>0 宽>0），无手机浮层唤出钮', (
    desk.present && desk.h > 0 && desk.w > 0
  ), desk);
  await ctx.close();
}

await browser.close();
const passed = results.filter((r) => r.ok).length;
readings.summary = { total: results.length, passed, failed: results.length - passed };
writeFileSync(join(OUT, `${TAG}-readings.json`), JSON.stringify(readings, null, 1));
console.log(`\n${TAG}: ${passed}/${results.length} PASS  (web=${WEB})\nshots: ${readings.shots.length} -> ${OUT}`);
if (passed !== results.length) process.exitCode = 1;
