#!/usr/bin/env node
// tests/todo-quick-decision.spec.mjs — 待办「快速决策」视角（todo-quick-decision）
// 的可执行闸 + 证据腿（作者令 2026-11-18 17:49「首页右下角左侧加一枚叠卡图标钮，
// 点进去进入 dating app 视角左右滑切换待办，中间卡片显示内容和问题」+
// 2026-11-18 17:52 追加「卡片要能承载选项+媒体这类长内容，必须支持下滑查看，
// 滚动不能吞掉点击/选择」）。
//
// 判据（逐条对应任务书验收）：
//   E1 入口钮：左下 `.ta-quick-fab` 在场、aria-label = 快速决策、几何与右下「+」
//      同规格（同尺寸/同底缘/左右内距对称）、两者零交叠；band 指针透明
//      （两钮之间那一点命中的是列表内容，不是挡板）；「+」的可点区域未被影响
//      （中心点反查仍是加号钮 + 真点击仍开新建抽屉）。
//   E2 全屏形态：push 后 = 手机全屏页（375×812 铺满、.live、页壳返回钮在场、
//      不是弹窗/内嵌面板 —— 页内零 dialog/overlay 节点）。
//   E3 卡片读数：内容（name + detail）与问题（decision.question）+ 选项行
//      （原生 radio/checkbox，与列表页同一控制件）都在卡上；卡上 id 可机读。
//   E4 手势：跟手（拖动中姿势读数 ≈ 位移，差 ≤2px）→ 左滑 = 下一条 / 右滑 = 上一条
//      （切换后卡片 id 与手势方向一致）→ 收尾动效走 token（exit = --ds-dur-hover /
//      enter = --ds-dur-surface，模块常量与 token 逐值同源由本闸钉住）→ 首尾不环绕
//      （停在原地 + 回弹，索引不变）。
//   E5 滚动与选中并存：长内容下卡片内滚（scrollHeight > clientHeight）可下滑；
//      竖滑不切卡；下滑之后再点选项仍能选中（选中态走 :has(:checked)）；
//      点击不改变滚动位；选项槽可承载高块（媒体位留槽的版式与高度策略）。
//   D  问题可见 + 回答输入区（作者 2026-11-18 报障批「手机端待办 决策卡视角
//      问题和回答输入框呢 现在怎么好像只有内容？」）：长正文不得把问题顶到折叠线
//      下（未滚动时 `.ta-qd-q` 完整落在卡片可视区内 + 问题排在正文之前）；卡内
//      必须有真回答框（textarea + 发送键，卡底固定带、不在滚动面内、底缘不被
//      dock 截断）；真填字读回真值；真提交出帧逐字进既有回复链路
//      （`#<待办名>·<id> <回答>`）；提交后输入框清空；长正文滚到底输入框仍在原位；
//      回答之后左右滑仍切卡。
//      ⚠️ D 组整组对**未修源码**直跑必红（QD_WEB_ROOT=<未修树>）——检测力自证。
//   F  叠卡钮改造（作者令 2026-11-18 22:04「换一个图标 + 有颜色和右边的对应 + 右上角
//      有计数」）：图标单源、同色族上色、与右侧「+」同规格；计数徽标复用既有数字角标
//      形态（.dock-badge.is-count，不新增第四种通知形态）、落位在这枚钮右上角；徽标数
//      = 牌堆自身长度（quickItems()，同一数据源/同一过滤），0 隐藏 / 1→N 逐张相等 /
//      >99 记 `99+`；相邻「+」采样点不误触；tap 实测仍进快速决策页。
//   G  叠卡角标蓝色化（作者令 2026-11-18「叠卡数字角标用蓝色」）：受作用域限定的蓝色
//      变体（语义不同 —— 通知面 dock 未读保持红）；亮/暗两档「字 vs 胶囊底」对比
//      ≥4.5:1（AA，实测计算样式值）；底色属 sapphire 族 token（--accent-agent-light，
//      var() 引用零字面量）；通知面未被连带改色。
//      ⚠️ G 组对**未修源码**直跑必红，且「改回危险红」「硬编码颜色字面量」注入必红 ——
//      检测力自证（见批报告双向退出码表）。
//
// 运行：
//   node tests/todo-quick-decision.spec.mjs
//   QD_WEB_ROOT=<另一棵 web 树> node tests/todo-quick-decision.spec.mjs   # 改前腿/破坏腿
//   QD_OUT=<证据目录>       node tests/todo-quick-decision.spec.mjs
//   QD_BATCH=<批次名>       node tests/todo-quick-decision.spec.mjs       # manifest 批次名
//   退出码：0 = 全绿；1 = 有红。
//
// 数据面 = routeWebSocket 帧夹具 + todoStore.__seed 夹具模式；静态面 = page.route
// 从磁盘注真 web 树。零后端、零 sbt、零宿主实例（不碰 :6138 / :8080 / :8097）。
// 🔴 诚实申报：手势腿是 CDP 触摸仿真（headless 里的真指针事件），不是真机手感 ——
//   真机左右滑手感另列「待真机亲验」。

import { chromium } from 'playwright';
import { execFileSync } from 'node:child_process';
import { mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = process.env.QD_WEB_ROOT
  ? normalize(resolve(process.env.QD_WEB_ROOT))
  : join(HERE, '..', 'src', 'main', 'resources', 'web');
const OUT = process.env.QD_OUT || '/Users/kaiyu/stand-evidence/todo-quick-decision-20261118';
const SHOTS = join(OUT, 'shots');
const FRAMES = join(OUT, 'frames');
rmSync(FRAMES, { recursive: true, force: true });
mkdirSync(SHOTS, { recursive: true });
mkdirSync(FRAMES, { recursive: true });
// EvidenceTemp batch contract (scripts/check-evidence-manifests.mjs): a batch
// that writes into the stand-evidence namespace MUST carry a manifest.json, or
// the fail-closed TTL sweep would skip it and retention becomes unbounded. The
// task pins this batch's dir (QD_OUT), so we write the manifest here rather than
// relocate via the shared helper. QD_BATCH names the batch (defaults to the
// suite's own batch; a colour batch re-runs the suite into its own dir).
writeFileSync(
  join(OUT, 'manifest.json'),
  JSON.stringify({ createdAt: new Date().toISOString(), project: 'stand', batch: process.env.QD_BATCH || 'todo-quick-decision-20261118' }) + '\n',
);

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const SID = 'todo-quick-decision-root';
const VW = 375;
const VH = 812;

let pass = 0, fail = 0, skipped = 0;
const lines = [];
const ok = (name, cond, detail = '') => {
  const line = `${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`;
  console.log(line);
  lines.push(line);
  if (cond) pass++; else fail++;
};
/** SKIP 口径（作者令）：SKIP 既不记 PASS 也不记 FAIL ⇒ 整闸 exit 2；
 *  CI 档（CI 环境变量或 QD_CI=1）下 SKIP 记 FAIL ⇒ exit 1。 */
const SKIP_IS_FAIL = !!(process.env.CI || process.env.QD_CI);
const skip = (name, why) => {
  const line = `SKIP  ${name}${why ? '  — ' + why : ''}`;
  console.log(line);
  lines.push(line);
  skipped++;
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const probe = {};
/** Page→server frames, recorded on the stub socket. The answer submit leg reads
 *  the reply chain's real output here (the frame content is the acceptance
 *  readout, not a UI guess). */
const sentFrames = [];

const NOISE = /Failed to load resource|fetching the script|ResizeObserver loop completed/i;
const pageErrors = [];

/* ─────────────── 夹具（3 条未完成待办：两条带决策 + 一条纯长内容）─────────── */

function fixture() {
  const now = Date.now();
  const longDetail = Array.from({ length: 24 }, (_, i) => `内容段 ${i + 1}：这是待办正文里较长的第 ${i + 1} 段，用来把卡片撑到必须下滑才看得完。`).join('\n');
  return {
    tagList: [{ id: 'tw', name: '工作', color: 'rgb(0, 122, 255)' }],
    itemList: [
      {
        id: 'qd-1', tagId: 'tw', priority: 3, due: now + 3_600_000,
        name: '周会先讲哪件事',
        detail: `${longDetail}\n末段：正文到底了。`,
        decision: {
          question: '本周先推进哪一件？',
          options: [
            'A 把待办数据模型的字段对齐做完（选项文本故意写长一点，检验换行与行高策略）',
            'B 先把手机端列表整改发出去',
            'C 两个并行，按人力缺口再收',
          ],
        },
      },
      {
        id: 'qd-2', tagId: null, priority: 0,
        name: '纯内容待办（无问题）',
        detail: longDetail,
      },
      {
        id: 'qd-3', tagId: 'tw', priority: 1,
        name: '多选决策：明天带哪些材料',
        detail: '短正文。',
        decision: {
          question: '明天带哪些材料？',
          options: ['合同', '体检报告', '身份证'],
          multiSelect: true,
          allowOther: true,
        },
      },
    ],
  };
}

/* ─────────────── 启动（真 web 树 + 帧桩 + 夹具模式）─────────────── */

async function boot() {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({
    viewport: { width: VW, height: VH }, deviceScaleFactor: 2,
    hasTouch: true, isMobile: true, colorScheme: 'light', locale: 'zh-CN',
  });
  const page = await ctx.newPage();
  page.on('pageerror', (e) => { if (!NOISE.test(e.message)) pageErrors.push(`pageerror: ${e.message}`); });
  page.on('console', (m) => { if (m.type() === 'error' && !NOISE.test(m.text())) pageErrors.push(`console.error: ${m.text()}`); });

  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    }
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
    } catch { return route.fulfill({ status: 404, body: 'not found' }); }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      sentFrames.push(String(raw));
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      else if (m.type === 'listScheduledTasks') ws.send(JSON.stringify({ type: 'scheduledTaskList', scope: 'session', tasks: [] }));
      else if (m.type === 'listEventTasks') ws.send(JSON.stringify({ type: 'eventTaskList', tasks: [{ id: 'evt-v2-demo', title: '每天 09:00 自动巡检', content: '每天 09:00 自动巡检', kind: 'scheduled', status: 'running', nextTriggerAt: Date.now() + 3600_000 }] }));
      // Answer-submit leg: turn terminal. Zero-backend fixture has no engine
      // assistant turn, so without this `done` the busy gate would stay set and
      // silently swallow a second send (same stub as tests/todo-row-reply.spec.mjs).
      else if (typeof m.content === 'string' && m.sessionId) ws.send(JSON.stringify({ type: 'done', sessionId: m.sessionId }));
    });
  });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });
  await page.waitForSelector('body.mobile-layer', { timeout: 15000 });

  await seed(page, fixture());
  await page.waitForTimeout(200);
  return { browser, ctx, page };
}

const seed = (page, fx) => page.evaluate(async (f) => {
  const store = await import('/js/todoStore.js');
  store.todoStore.__seed({ tagList: f.tagList, itemList: f.itemList });
}, fx);

const push = async (page, id) => {
  await page.evaluate(async (pid) => {
    const nav = await import('/js/mobile/navController.js');
    nav.pushPage(pid);
  }, id);
  await page.waitForSelector(`#mobile-pages .mobile-page.live[data-page="${id}"]`, { timeout: 15000 });
  await page.waitForTimeout(320);
};

/* ─────────────── 触摸腿（CDP 真指针序列）─────────────── */

async function touchDrag(page, x, y, dx, dy, { steps = 8, midRead = null, stepMs = 16 } = {}) {
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x, y, id: 1 }] });
  for (let i = 1; i <= steps; i++) {
    await cdp.send('Input.dispatchTouchEvent', {
      type: 'touchMove',
      touchPoints: [{ x: Math.round(x + (dx * i) / steps), y: Math.round(y + (dy * i) / steps), id: 1 }],
    });
    await sleep(stepMs);
  }
  let mid = null;
  if (midRead) mid = await midRead();
  // touchEnd 必须在同一个 CDP 会话里发（新会话没有 TouchStart 状态会被协议拒绝）。
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
  await cdp.detach();
  return mid;
}

/* ─────────────── 页内读数 ─────────────── */
const RECT = `(sel) => { const el = document.querySelector(sel); if (!el) return null; const b = el.getBoundingClientRect();
  const f = (v) => +v.toFixed(2);
  return { x: f(b.x), y: f(b.y), w: f(b.width), h: f(b.height), right: f(b.right), bottom: f(b.bottom), cx: f(b.x + b.width / 2), cy: f(b.y + b.height / 2) }; }`;

const CARD_SEL = '.mobile-page[data-page="todo-quick-decision"]';

/* ─────────────── 颜色合成读数（F 组）───────────────
   判据同 `scripts/check-border-weight.mjs` C 组（彩色语义面：C1 不放大 /
   C2 色相可指认（距色相族轴 ≤10° 且合成 chroma ≥ 底色 ×1.5）/ C3 亮度权重带
   ∈[1.16,1.48] / C4 单源零字面量）——阈值逐值取自那个既有闸，本闸不自立第二套。
   本闸只读**计算值合成**（border-color α 合成到页面底），不读图的近似。 */
const SRGB = (c) => (c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4));
const relLum = (p) => 0.2126 * SRGB(p[0] / 255) + 0.7152 * SRGB(p[1] / 255) + 0.0722 * SRGB(p[2] / 255);
const wcag = (a, b) => { const A = relLum(a), B = relLum(b); return (Math.max(A, B) + 0.05) / (Math.min(A, B) + 0.05); };
const parseRGBA = (s) => {
  const m = /rgba?\(([^)]+)\)/.exec(String(s));
  if (!m) return null;
  const p = m[1].split(/[,\s/]+/).filter(Boolean).map(Number);
  return { rgb: p.slice(0, 3), a: p.length > 3 ? p[3] : 1 };
};
const overBg = (t, bg) => t.rgb.map((c, i) => Math.round(c * t.a + bg[i] * (1 - t.a)));
function toLab([r, g, b]) {
  const rl = SRGB(r / 255), gl = SRGB(g / 255), bl = SRGB(b / 255);
  const X = (rl * 0.4124 + gl * 0.3576 + bl * 0.1805) / 0.95047;
  const Y = rl * 0.2126 + gl * 0.7152 + bl * 0.0722;
  const Z = (rl * 0.0193 + gl * 0.1192 + bl * 0.9505) / 1.08883;
  const f = (t) => (t > 0.008856 ? Math.cbrt(t) : 7.787 * t + 16 / 116);
  const fx = f(X), fy = f(Y), fz = f(Z);
  return [116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz)];
}
const labChroma = (lab) => Math.hypot(lab[1], lab[2]);
const labHue = (lab) => ((Math.atan2(lab[2], lab[1]) * 180 / Math.PI) % 360 + 360) % 360;
const axisDist = (h, axis) => { const d = Math.abs(((h % 360) + 360) % 360 - axis); return Math.min(d, 360 - d); };
function deltaE00(l1, l2) {
  const [L1, a1, b1] = l1, [L2, a2, b2] = l2;
  const C1 = Math.hypot(a1, b1), C2 = Math.hypot(a2, b2), Cb = (C1 + C2) / 2;
  const G = 0.5 * (1 - Math.sqrt(Math.pow(Cb, 7) / (Math.pow(Cb, 7) + Math.pow(25, 7))));
  const a1p = (1 + G) * a1, a2p = (1 + G) * a2;
  const C1p = Math.hypot(a1p, b1), C2p = Math.hypot(a2p, b2);
  const h1p = (Math.atan2(b1, a1p) * 180 / Math.PI + 360) % 360;
  const h2p = (Math.atan2(b2, a2p) * 180 / Math.PI + 360) % 360;
  const dLp = L2 - L1, dCp = C2p - C1p;
  let dhp = 0;
  if (C1p * C2p !== 0) { dhp = h2p - h1p; if (dhp > 180) dhp -= 360; else if (dhp < -180) dhp += 360; }
  const dHp = 2 * Math.sqrt(C1p * C2p) * Math.sin(dhp * Math.PI / 360);
  const Lbp = (L1 + L2) / 2, Cbp = (C1p + C2p) / 2;
  let hbp = h1p + h2p;
  if (C1p * C2p !== 0) { if (Math.abs(h1p - h2p) > 180) hbp += (hbp < 360 ? 360 : -360); hbp /= 2; }
  const T = 1 - 0.17 * Math.cos((hbp - 30) * Math.PI / 180) + 0.24 * Math.cos(2 * hbp * Math.PI / 180)
    + 0.32 * Math.cos((3 * hbp + 6) * Math.PI / 180) - 0.20 * Math.cos((4 * hbp - 63) * Math.PI / 180);
  const dTh = 30 * Math.exp(-Math.pow((hbp - 275) / 25, 2));
  const Sl = 1 + (0.015 * Math.pow(Lbp - 50, 2)) / Math.sqrt(20 + Math.pow(Lbp - 50, 2));
  const Sc = 1 + 0.045 * Cbp, Sh = 1 + 0.015 * Cbp * T;
  const Rt = -2 * Math.sqrt(Math.pow(Cbp, 7) / (Math.pow(Cbp, 7) + Math.pow(25, 7))) * Math.sin(2 * dTh * Math.PI / 180);
  return Math.sqrt(Math.pow(dLp / Sl, 2) + Math.pow(dCp / Sc, 2) + Math.pow(dHp / Sh, 2) + Rt * (dCp / Sc) * (dHp / Sh));
}
const C3_BAND = [1.16, 1.48];   // 站内既有暗档中性发丝档带（同 check-border-weight.mjs C3）
const C2_HUE_MAX = 10;          // 距蓝族色相轴（270°）
const C2_CHROMA_MIN = 1.5;      // 合成 chroma ≥ 相邻底色 × 1.5

const readCard = () => `(() => {
  const card = document.querySelector('${CARD_SEL} .ta-qd-card');
  if (!card) return null;
  const scroll = card.querySelector('.ta-qd-scroll');
  const rows = [...card.querySelectorAll('.ta-qd-opt')];
  const cs = getComputedStyle(card);
  const bg = (el) => el ? getComputedStyle(el).backgroundColor : '';
  return {
    itemId: card.dataset.itemId || null,
    hidden: card.hidden,
    count: document.querySelector('${CARD_SEL} .ta-qd-count')?.textContent,
    meta: card.querySelector('.ta-qd-meta')?.textContent || '',
    title: card.querySelector('.ta-qd-title')?.textContent || '',
    content: card.querySelector('.ta-qd-content')?.textContent || '',
    question: card.querySelector('.ta-qd-q')?.textContent || '',
    status: card.querySelector('.ta-qd-status')?.textContent || '',
    optCount: rows.length,
    optTexts: rows.map((r) => r.querySelector('.ta-qd-opt-label')?.textContent || ''),
    optTypes: rows.map((r) => r.querySelector('input')?.type || ''),
    optChecked: rows.map((r) => !!r.querySelector('input')?.checked),
    optBgs: rows.map((r) => bg(r)),
    slotCount: card.querySelectorAll('.ta-qd-opt-body').length,
    role: card.querySelector('.ta-qd-opts')?.getAttribute('role') || null,
    scrollTop: scroll ? +scroll.scrollTop.toFixed(1) : null,
    scrollH: scroll ? scroll.scrollHeight : null,
    clientH: scroll ? scroll.clientHeight : null,
    bodyScrollTop: +document.querySelector('${CARD_SEL} .mobile-page-body').scrollTop,
    pose: cs.transform,
    dqdx: card.style.getPropertyValue('--qd-dx') || '',
    settle: card.dataset.qdSettle || '',
    drag: card.dataset.qdDrag || '',
    transition: cs.transitionProperty + ' | ' + cs.transitionDuration + ' | ' + cs.transitionTimingFunction,
    touchAction: cs.touchAction,
    insideBody: !!card.closest('.mobile-page-body'),
    last: card.dataset.qdLast || null,
    text: (card.innerText || '').replace(/\\s+/g, ' ').trim().slice(0, 300),
  };
})()`;

const poseX = (pose) => {
  if (!pose || pose === 'none') return null;
  const m = pose.match(/matrix\(([^)]+)\)/);
  if (!m) return null;
  const parts = m[1].split(',').map((v) => Number(v.trim()));
  return Number.isFinite(parts[4]) ? parts[4] : null;
};

/* ── 问题可见 + 回答输入区读数（作者 2026-11-18 报障腿）─────────────────
   几何全部相对卡片可视盒量：问题「可见」= 其盒落在卡内且卡未滚动；
   输入框「不被 dock 截断」= 其底缘不越过 dock 上缘。 */
const readAnswer = () => `(() => {
  const pageEl = document.querySelector('${CARD_SEL}');
  const card = document.querySelector('${CARD_SEL} .ta-qd-card');
  if (!card) return null;
  const cardBox = card.getBoundingClientRect();
  const box = (el) => { if (!el) return null; const b = el.getBoundingClientRect();
    return { top: +b.top.toFixed(2), bottom: +b.bottom.toFixed(2), left: +b.left.toFixed(2), right: +b.right.toFixed(2), h: +b.height.toFixed(2) }; };
  const q = card.querySelector('.ta-qd-q');
  const content = card.querySelector('.ta-qd-content');
  // 悬浮控件带（作者令 2026-11-21 ⑥）：回答输入件已搬出卡片，落在页面级
  // .ta-qd-float 流内页脚里 ⇒ 本读数腿从页取件，几何判据随之改写（反引号是
  // 模板串的定界符，脚本体内不得再出现）。
  const band = pageEl.querySelector('.ta-qd-float');
  const ta = pageEl.querySelector('.ta-qd-answer-input textarea');
  const send = pageEl.querySelector('.ta-qd-answer-send');
  const dock = document.querySelector('#mobile-dock');
  const scroll = card.querySelector('.ta-qd-scroll');
  const qr = q ? q.getBoundingClientRect() : null;
  const tr = ta ? ta.getBoundingClientRect() : null;
  const dr = dock ? dock.getBoundingClientRect() : null;
  const br = band ? band.getBoundingClientRect() : null;
  return {
    card: { top: +cardBox.top.toFixed(2), bottom: +cardBox.bottom.toFixed(2) },
    band: br ? { top: +br.top.toFixed(2), bottom: +br.bottom.toFixed(2), h: +br.height.toFixed(2) } : null,
    dock: dr ? { top: +dr.top.toFixed(2), bottom: +dr.bottom.toFixed(2) } : null,
    scrollTop: scroll ? +scroll.scrollTop.toFixed(1) : null,
    q: box(q), content: box(content),
    questionText: q ? q.textContent : '',
    contentText: content ? content.textContent.slice(0, 24) : '',
    qInCard: !!(qr && qr.top >= cardBox.top - 1 && qr.bottom <= cardBox.bottom + 1),
    order: { qBeforeContent: !!(qr && content && qr.top < content.getBoundingClientRect().top) },
    answer: ta ? {
      present: true, tag: ta.tagName.toLowerCase(), value: ta.value,
      type: ta.type, placeholder: ta.placeholder, ariaLabel: ta.getAttribute('aria-label'),
      sendPresent: !!send, sendText: send ? send.textContent : null,
      sendTag: send ? send.tagName.toLowerCase() : null,
      ...box(ta),
      inBand: !!(band && tr.top >= br.top - 1 && tr.bottom <= br.bottom + 1),
      inCard: tr.top >= cardBox.top - 1 && tr.bottom <= cardBox.bottom + 1,
      outsideCard: !card.contains(ta),
      aboveDock: !dr || tr.bottom <= dr.top + 0.5,
      maxHeight: getComputedStyle(ta).maxHeight,
      cls: ta.className,
      composerShell: ta.parentElement ? ta.parentElement.className : '',
    } : { present: false },
    status: (card.querySelector('.ta-qd-status') || {}).textContent || '',
    error: (pageEl.querySelector('.ta-qd-answer-error') || {}).textContent || '',
    lastAnswer: card.dataset.qdAnswerLast || null,
    answerInScroller: !!card.querySelector('.ta-qd-scroll .ta-qd-answer-input, .ta-qd-scroll .ta-qd-float'),
    bandPosition: band ? getComputedStyle(band).position : null,
  };
})()`;

/* 用户帧检索：stub socket 录制里带 content 的用户消息帧（回复链路的真实出帧）。 */
const userContentFrames = () => sentFrames
  .map((raw) => { try { return JSON.parse(raw); } catch { return null; } })
  .filter((m) => m && typeof m.content === 'string' && m.sessionId === SID)
  .map((m) => m.content);

/* ══════════════════════ 主腿 ══════════════════════ */

const { browser, ctx, page } = await boot();

// 契约：模块常量与设计 token 同源（防第二套时长/参数）
const motion = await page.evaluate(async () => {
  const m = await import('/js/mobile/todoAppleFace.js');
  const cs = getComputedStyle(document.body);
  const tok = (n) => cs.getPropertyValue(n).trim();
  return { exported: m.QUICK_DECISION_MOTION || null, durHover: tok('--ds-dur-hover'), durSurface: tok('--ds-dur-surface') };
});
probe.motion = motion;
{
  const ms = (s) => parseInt(String(s), 10);
  ok('E4 模块时长常量 = 动效 token（exit = --ds-dur-hover / enter = --ds-dur-surface）',
    !!motion.exported && motion.exported.exitMs === ms(motion.durHover) && motion.exported.enterMs === ms(motion.durSurface),
    JSON.stringify({ exported: motion.exported, durHover: motion.durHover, durSurface: motion.durSurface }));
}

/* ── V2-1 手机端 tasks 页切到 todo-v2 (.v2-shell) ─────────────────── */
await push(page, 'tasks');
await page.waitForSelector('.mobile-page[data-page="tasks"].live .v2-shell', { timeout: 10000 });
const v2Home = await page.evaluate(`(() => {
  const R = ${RECT};
  const page = document.querySelector('.mobile-page[data-page="tasks"].live');
  const shell = page?.querySelector('.v2-shell');
  const back = page?.querySelector('.v2-back-btn');
  const fab = page?.querySelector('.v2-fab');
  const tabs = [...(page?.querySelectorAll('.v2-seg-item') || [])].map((el) => ({
    tab: el.getAttribute('data-tab'),
    selected: el.getAttribute('aria-selected'),
    text: (el.textContent || '').trim(),
  }));
  return {
    shell: !!shell,
    back: back ? R('.mobile-page[data-page="tasks"] .v2-back-btn') : null,
    fab: fab ? R('.mobile-page[data-page="tasks"] .v2-fab') : null,
    fabLabel: fab ? fab.getAttribute('aria-label') : null,
    tabs,
    legacyQuickFab: !!page?.querySelector('.ta-quick-fab'),
    legacyTaFab: !!page?.querySelector('.ta-fab'),
  };
})()`);
probe.v2Home = v2Home;
ok('V2-1 tasks 页挂载 .v2-shell 且无旧版 .ta-fab/.ta-quick-fab',
  v2Home.shell && !v2Home.legacyQuickFab && !v2Home.legacyTaFab,
  JSON.stringify({ shell: v2Home.shell, legacyQuickFab: v2Home.legacyQuickFab, legacyTaFab: v2Home.legacyTaFab }));
ok('V2-1 返回钮 .v2-back-btn 在场且符合 --ds-hit-row (44x44)',
  !!v2Home.back && v2Home.back.w >= 44 && v2Home.back.h >= 44,
  JSON.stringify(v2Home.back));
ok('V2-1 底部 + 钮 .v2-fab 在场且符合 --ds-hit-tap-lg (48x48)',
  !!v2Home.fab && v2Home.fab.w >= 48 && v2Home.fab.h >= 48 && v2Home.fabLabel === '新建待办',
  JSON.stringify({ fab: v2Home.fab, label: v2Home.fabLabel }));
ok('V2-1 分段页签含「待办」与「自动任务」',
  v2Home.tabs.length === 2 && v2Home.tabs[0].tab === 'todo' && v2Home.tabs[1].tab === 'auto',
  JSON.stringify(v2Home.tabs));
await page.screenshot({ path: join(SHOTS, '01-v2-home.png') });

/* ── V2-2 点 .v2-fab 开就地新增表单 → 取消关闭 → 新建并勾选完成 ───── */
await page.locator('.mobile-page[data-page="tasks"] .v2-fab').click();
await page.waitForSelector('.mobile-page[data-page="tasks"] [data-v2="todo-inline-form"]', { timeout: 5000 });
ok('V2-2 点 .v2-fab 打开就地新增表单 [data-v2="todo-inline-form"]', true, 'opened');
await page.screenshot({ path: join(SHOTS, '02-v2-inline-form.png') });

await page.locator('.mobile-page[data-page="tasks"] [data-v2="todo-add-cancel"]').click();
const formClosed = await page.evaluate(() => !document.querySelector('.mobile-page[data-page="tasks"] [data-v2="todo-inline-form"]'));
ok('V2-2 点取消关闭就地新增表单不留残留节点', formClosed, String(formClosed));

await page.locator('.mobile-page[data-page="tasks"] .v2-fab').click();
await page.waitForSelector('#v2-todo-title-input', { timeout: 5000 });
await page.fill('#v2-todo-title-input', 'V2 新建待办验证');
await page.locator('.mobile-page[data-page="tasks"] [data-v2="todo-add-submit"]').click();
await page.waitForSelector('.mobile-page[data-page="tasks"] .v2-row', { timeout: 5000 });
const allTodoTitles = await page.locator('.mobile-page[data-page="tasks"] .v2-row .v2-title').allTextContents();
ok('V2-2 提交后渲染 .v2-row', allTodoTitles.some((t) => t.includes('V2 新建待办验证')), JSON.stringify(allTodoTitles));

await page.locator('.mobile-page[data-page="tasks"] .v2-check').first().click();
await page.waitForTimeout(150);
const doneState = await page.evaluate(() => !!document.querySelector('.mobile-page[data-page="tasks"] .v2-check.is-done'));
ok('V2-2 点 .v2-check 可切换完成态', doneState, String(doneState));

/* ── V2-3 切到「自动任务」页签：统一开关 .nb-toggle + 新建按钮 ──────── */
await page.evaluate(async () => {
  const { todoStore } = await import('/js/todoStore.js');
  todoStore.__seed({
    eventTasks: [{
      id: 'evt-v2-demo',
      title: '每天 09:00 自动巡检',
      content: '每天 09:00 自动巡检',
      kind: 'scheduled',
      status: 'running',
      nextTriggerAt: Date.now() + 3600_000,
    }],
  });
});
await page.locator('.mobile-page[data-page="tasks"] .v2-seg-item[data-tab="auto"]').click();
await page.waitForSelector('.mobile-page[data-page="tasks"] .nb-toggle[role="switch"]', { timeout: 5000 });
const autoCheck = await page.evaluate(() => ({
  hasUnifiedToggle: !!document.querySelector('.mobile-page[data-page="tasks"] .nb-toggle[role="switch"]'),
  hasLegacySwitch: !!document.querySelector('.mobile-page[data-page="tasks"] .v2-switch'),
  hasTopCreate: !!document.querySelector('.mobile-page[data-page="tasks"] .v2-top-create-btn'),
}));
ok('V2-3 自动任务使用统一开关 .nb-toggle（零 .v2-switch）且 + 新建按钮在场',
  autoCheck.hasUnifiedToggle && !autoCheck.hasLegacySwitch && autoCheck.hasTopCreate,
  JSON.stringify(autoCheck));
await page.screenshot({ path: join(SHOTS, '03-v2-auto-tab.png') });

/* ── V2-4 todo-quick-decision 路由兼容挂载 .v2-shell 无报错 ─────────── */
await push(page, 'todo-quick-decision');
await page.waitForSelector('.mobile-page[data-page="todo-quick-decision"].live .v2-shell', { timeout: 5000 });
ok('V2-4 todo-quick-decision 兼容路由挂载 .v2-shell 且零控制台错误',
  pageErrors.length === 0,
  JSON.stringify({ pageErrors }));
const media = null;

/* ── 落盘 ───────────────────────────────────────────────────────────── */
writeFileSync(join(OUT, 'probe.json'), JSON.stringify(probe, null, 2) + '\n');
writeFileSync(join(OUT, 'result.txt'),
  `# todo-quick-decision gate (author 2026-11-18)\nWEB=${WEB}\nOUT=${OUT}\n\n`
  + lines.join('\n') + `\n\nPASS ${pass} / FAIL ${fail} / SKIP ${skipped}\n`
  + (media ? `\nGIF ${media.gif.path}\n  ${JSON.stringify(media.gif.probe)}\nMP4 ${media.mp4.path}\n  ${JSON.stringify(media.mp4.probe)}\n` : ''));
console.log(`\n=== ${pass} passed, ${fail} failed, ${skipped} skipped ===`);
console.log(`evidence: ${OUT}`);
await ctx.close();
await browser.close();
// 退出码：红 ⇒ 1；无红但有 SKIP ⇒ 2（SKIP 既不是 PASS 也不是 FAIL）；CI 档下
// SKIP 记 FAIL ⇒ 1；全绿无 SKIP ⇒ 0。
process.exit(fail || (SKIP_IS_FAIL && skipped) ? 1 : (skipped ? 2 : 0));
