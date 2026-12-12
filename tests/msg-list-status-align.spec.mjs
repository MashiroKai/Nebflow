// msg-list-status-align.spec.mjs — 双端（桌面 1440×900 + 手机 390×844，暗/亮）E2E：
// 消息列表状态与会话内状态胶囊/语音气泡单源对齐（含 AskUser 等待确认、权限审批、错误、冻结、整理中、工作中、后台、空闲）
//
// 方案 D（作者 2026-12-12 定稿）：状态读数三处 = 40px 头像右下的无边框角标、等待/
// 冻结/错误的呼吸环、摘要行状态词；色值单源 `--conv-state-color`（V3 iOS 语义色板）。
// 本件据此核对 8 种状态一屏可辨、浅色档状态词白底 AA 对比度，以及减动效开关的两向
// 读数（reduced ⇒ 无动画；no-preference ⇒ 自转/呼吸在跑）。离线态由 connected=false
// 单步复核（快照源是全局连接态）。实拍落盘目录可用 PLAN_D_EVIDENCE 覆盖。

import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';

let checks = 0;
function ok(name, cond, detail) {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: true } };
const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];

const BOTS = [
  { id: 'spider', name: 'Spider', avatar: { color: '#ef4444', pattern: BOT_PATTERN }, intro: '主控调度', plugins: [], modelRef: null, sessionId: 'bot-sess-spider', createdAt: 1764620000000, updatedAt: 1764620000000 },
  { id: 'ask', name: 'DeployBot', avatar: { color: '#3b82f6', pattern: BOT_PATTERN }, intro: '发布助手', plugins: [], modelRef: null, sessionId: 'bot-sess-ask', createdAt: 1764619500000, updatedAt: 1764619500000 },
  { id: 'perm', name: 'OpsBot', avatar: { color: '#10b981', pattern: BOT_PATTERN }, intro: '运维审批', plugins: [], modelRef: null, sessionId: 'bot-sess-perm', createdAt: 1764619000000, updatedAt: 1764619000000 },
  { id: 'err', name: 'AuditBot', avatar: { color: '#f97316', pattern: BOT_PATTERN }, intro: '审计助手', plugins: [], modelRef: null, sessionId: 'bot-sess-err', createdAt: 1764618500000, updatedAt: 1764618500000 },
  { id: 'frozen', name: 'NightBot', avatar: { color: '#6366f1', pattern: BOT_PATTERN }, intro: '定时值守', plugins: [], modelRef: null, sessionId: 'bot-sess-frozen', createdAt: 1764618000000, updatedAt: 1764618000000 },
  { id: 'compact', name: 'MemoBot', avatar: { color: '#8b5cf6', pattern: BOT_PATTERN }, intro: '记忆整理', plugins: [], modelRef: null, sessionId: 'bot-sess-compact', createdAt: 1764617500000, updatedAt: 1764617500000 },
  { id: 'bg', name: 'CrawlBot', avatar: { color: '#06b6d4', pattern: BOT_PATTERN }, intro: '后台采集', plugins: [], modelRef: null, sessionId: 'bot-sess-bg', createdAt: 1764617000000, updatedAt: 1764617000000 },
];

const SESSIONS = [
  { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
  { id: 'bot-sess-ask', name: 'DeployBot', sessionKind: 'bot', botId: 'ask', lastPreview: '等待确认发布策略', lastMessageAt: 1764620500000 },
  { id: 'bot-sess-perm', name: 'OpsBot', sessionKind: 'bot', botId: 'perm', lastPreview: '申请执行磁盘清理命令', lastMessageAt: 1764620400000 },
  { id: 'bot-sess-spider', name: 'Spider', sessionKind: 'bot', botId: 'spider', lastPreview: '正在调度子任务', lastMessageAt: 1764620300000 },
  { id: 'bot-sess-err', name: 'AuditBot', sessionKind: 'bot', botId: 'err', lastPreview: '模型调用异常，等待重试', lastMessageAt: 1764620200000 },
  { id: 'bot-sess-frozen', name: 'NightBot', sessionKind: 'bot', botId: 'frozen', lastPreview: '处于冻结时段', lastMessageAt: 1764620100000 },
  { id: 'bot-sess-compact', name: 'MemoBot', sessionKind: 'bot', botId: 'compact', lastPreview: '正在整理上下文记忆', lastMessageAt: 1764620050000 },
  { id: 'bot-sess-bg', name: 'CrawlBot', sessionKind: 'bot', botId: 'bg', lastPreview: '后台 2 个子代理采集中', lastMessageAt: 1764620000000 },
  { id: 'temp-1', name: 'QuickChat', sessionKind: 'temp', lastPreview: '空闲待命', lastMessageAt: 1764619900000 },
];

const API_STUBS = {
  '/api/neblink/status': { body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: '本机', platform: 'windows' }, peers: [] } },
  '/api/conversations': { body: [] },
  '/api/friends': { body: { friends: [], incoming: [], outgoing: [] } },
  '/api/groups': { body: [] },
  '/api/groups/invites': { body: { incoming: [] } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
  '/api/models': { body: { models: [] } },
  '/api/bots': { body: { bots: BOTS } },
};

// glyph：角标字形文本（'' = 无文本字形，靠 CSS 环）；ring：呼吸环；spin：自转缺口环。
const EXPECTED_ROWS = [
  { sid: 'bot-sess-ask', state: 'waiting', bubble: 's-frozen', label: '等待确认', glyph: '!', ring: true },
  { sid: 'bot-sess-perm', state: 'waiting', bubble: 's-frozen', label: '等待确认', glyph: '!', ring: true },
  { sid: 'bot-sess-err', state: 'frozen-error', bubble: 's-frozenerr', label: '错误', glyph: '!', ring: true },
  { sid: 'bot-sess-frozen', state: 'frozen', bubble: 's-frozen', label: '冻结中', glyph: '✕', ring: true },
  { sid: 'bot-sess-compact', state: 'compacting', bubble: 's-processing', label: '整理中', glyph: '', halfRing: true },
  { sid: 'bot-sess-spider', state: 'working', bubble: 's-nebula', label: '工作中', glyph: '', spin: true },
  { sid: 'bot-sess-bg', state: 'bgagents', bubble: 's-bg', label: '后台2个', glyph: '2' },
  { sid: 'temp-1', state: 'idle', bubble: 's-idle', label: '空闲', glyph: '', hidden: true },
];

// ── 像素级「内容居中」量具（作者 2026-12-12 二次打回：角标内容要相对外圆几何中心居中）──
// 量法取真实渲染色而不是 DOM 盒子：`place-items:center` 只能保证**行盒**居中，字体
// ascent/descent 与实墨的差会把墨迹整体压低（本批修前 `!`/数字 dy=+0.50、`–` dy=+1.00）。
// 步骤：截 17×17 角标原图（DPR=1 ⇒ 1px = 1 CSS px）→ 页内解码 → 以圆内环带中位色为
// 底色，取半径 6.9px 内与底色差 > 24 的像素为墨迹，算墨迹框几何中心与外圆中心之差。
// 缺口环/半环字形先把同圈同宽的描边补满再量（只改颜色、不改任何几何），否则半环的
// 墨迹框天然偏向有弧的那一侧。
// 量测期间把过度/动画整体冻掉：`animations:'disabled'` 只在截图那一刻生效，会在
// 截图前把过渡「快进到终态」——若量测前读的 rect 来自过渡中途，两处几何就差出一次
// 位移（手机档实测差 0.4~0.8px，假红）。故先上 `.badge-measure` 静态档再读 rect。
const MEASURE_PAD = 5;
const MEASURE_FILL_CSS = [
  '.badge-measure *, .badge-measure *::before, .badge-measure *::after { transition: none !important; animation: none !important; }',
  // 量测背板刷成纯黑并摘掉头像图形：角标落在头像/行底的折角上，周边底色一变，
  // 圆边抗锯齿的阈值轮廓就左右不对称（实测 disc 15×16、中心偏 0.5px）。纯黑背板
  // 让四向混合相同 ⇒ 圆的外接框天然对称，圆心的像素测量才可信。角标自身背景是
  // 不透明白色/彩色，背板不影响它的内部几何。
  '.badge-measure .bot-conv-row { background: #000 !important; }',
  '.badge-measure .bot-avatar-wrap { background: transparent !important; }',
  '.badge-measure .bot-avatar-wrap > svg, .badge-measure .bot-avatar-wrap > img { visibility: hidden !important; }',
  '.badge-measure-fill .bot-conv-status::before { border-color: var(--conv-state-glyph, #0b1018) !important; }',
].join('\n');

async function measureInkCenter(page, sid, { fillRing = false } = {}) {
  const sel = `#fm-conversations .bot-conv-row[data-session-id="${sid}"] .bot-conv-status`;
  await page.evaluate((fillRing) => {
    document.documentElement.classList.add('badge-measure');
    if (fillRing) document.documentElement.classList.add('badge-measure-fill');
  }, fillRing);
  // 等两帧：让冻结档与 rect 读数落在同一版布局上
  await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
  // 用**整数 clip** 截一段已知 CSS 原点的窗口，而不是元素截图 —— 元素截图在手机档会被
  // 外扩成 17×18（rect 半像素 + 取整），直接除以 2 会带进 0.5px 系统误差。整数 clip 的
  // 映射是精确的：图内 (0,0) 就是 CSS (X0,Y0)，于是角标几何中心在图内坐标可精确算出。
  const rect = await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    const r = el.getBoundingClientRect();
    return { x: r.x, y: r.y, w: r.width, h: r.height };
  }, sel);
  const pad = MEASURE_PAD;
  const X0 = Math.floor(rect.x) - pad;
  const Y0 = Math.floor(rect.y) - pad;
  const png = await page.screenshot({ clip: { x: X0, y: Y0, width: Math.ceil(rect.w) + pad * 2, height: Math.ceil(rect.h) + pad * 2 }, animations: 'disabled' });
  await page.evaluate(() => document.documentElement.classList.remove('badge-measure', 'badge-measure-fill'));
  return page.evaluate(async ({ b64, cx, cy }) => {
    const img = new Image();
    img.src = `data:image/png;base64,${b64}`;
    await img.decode();
    const cv = document.createElement('canvas');
    cv.width = img.width; cv.height = img.height;
    const ctx = cv.getContext('2d');
    ctx.drawImage(img, 0, 0);
    const { data, width: w, height: h } = ctx.getImageData(0, 0, img.width, img.height);
    const at = (x, y) => { const i = (y * w + x) * 4; return [data[i], data[i + 1], data[i + 2]]; };
    const dist = (a, b) => Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1]), Math.abs(a[2] - b[2]));
    // 参照原点 = 已绘制实心圆自身的像素外接框中心（背板已被刷黑 ⇒ 四向混合一致）。
    let bx0 = 1e9, by0 = 1e9, bx1 = -1e9, by1 = -1e9;
    for (let y = 0; y < h; y++) {
      for (let x = 0; x < w; x++) {
        if (Math.hypot(x + 0.5 - cx, y + 0.5 - cy) > 9.2) continue;
        if (dist(at(x, y), [0, 0, 0]) <= 60) continue;
        bx0 = Math.min(bx0, x); by0 = Math.min(by0, y); bx1 = Math.max(bx1, x); by1 = Math.max(by1, y);
      }
    }
    if (bx1 < bx0) return { w, h, ink: 0, dx: null, dy: null };
    const disc = [bx0, by0, bx1 + 1, by1 + 1];
    const dcx = (bx0 + bx1 + 1) / 2, dcy = (by0 + by1 + 1) / 2;
    // 角标底色（同一圆内的中位色，用于区分「字形墨迹」与「圆底」）
    const band = [];
    for (let y = 0; y < h; y++) {
      for (let x = 0; x < w; x++) {
        const d = Math.hypot(x + 0.5 - dcx, y + 0.5 - dcy);
        if (d >= 5.6 && d <= 6.6) band.push(at(x, y));
      }
    }
    band.sort((a, b) => (a[0] + a[1] + a[2]) - (b[0] + b[1] + b[2]));
    const fill = band[Math.floor(band.length / 2)];
    let x0 = 1e9, y0 = 1e9, x1 = -1e9, y1 = -1e9, ink = 0;
    for (let y = 0; y < h; y++) {
      for (let x = 0; x < w; x++) {
        if (Math.hypot(x + 0.5 - dcx, y + 0.5 - dcy) > 6.9) continue;
        if (dist(at(x, y), fill) <= 24) continue;
        ink++; x0 = Math.min(x0, x); y0 = Math.min(y0, y); x1 = Math.max(x1, x); y1 = Math.max(y1, y);
      }
    }
    if (!ink) return { w, h, disc, ink: 0, dx: null, dy: null };
    // 像素 (x,y) 覆盖 [x, x+1) × [y, y+1) ⇒ 边框右/下取 +1，中心即几何中心
    return {
      w, h, disc, ink,
      inkBox: [x0, y0, x1 + 1, y1 + 1],
      dx: +(((x0 + x1 + 1) / 2) - dcx).toFixed(2),
      dy: +(((y0 + y1 + 1) / 2) - dcy).toFixed(2),
    };
  }, {
    b64: png.toString('base64'),
    // 窗口内该位置的粗定位（只用于圈出 9.2px 的搜索半径，不作参照中心）
    cx: Math.floor(rect.x) - X0 + rect.w / 2,
    cy: Math.floor(rect.y) - Y0 + rect.h / 2,
  });
}

/** 居中断言：墨迹框几何中心与外圆几何中心之差 ≤ 0.5px（作者给的验收口径）。 */
async function okCentered(page, label, sid, opts = {}) {
  const m = await measureInkCenter(page, sid, opts);
  const dw = m.disc ? m.disc[2] - m.disc[0] : 0;
  const dh = m.disc ? m.disc[3] - m.disc[1] : 0;
  // img 必须是 27×27（17 角标 + 两侧 5px 余量）：被视口裁掉则中心映射失效，宁可红；
  // 圆本身的像素外接框必须 ≈17×17，否则说明背板/圆边污染了参照原点。
  const expected = 2 * MEASURE_PAD + 17;
  ok(`${label}: glyph ink centred on the badge centre (|dx|,|dy| <= 0.5)`,
    m.ink > 0 && m.w === expected && m.h === expected
    && Math.abs(dw - 17) <= 1 && Math.abs(dh - 17) <= 1
    && Math.abs(m.dx) <= 0.5 && Math.abs(m.dy) <= 0.5,
    `img=${m.w}x${m.h} disc=${dw}x${dh} ink=${m.ink}px inkBox=${JSON.stringify(m.inkBox || null)} dx=${m.dx} dy=${m.dy}`);
  return m;
}

async function runCase(browser, { name, width, height, theme, mobile, shotPath, motion = 'reduce' }) {
  const s = await createSession(browser, {
    width,
    height,
    deviceScaleFactor: 1,
    colorScheme: theme,
    locale: 'zh-CN',
    reducedMotion: motion,
    apiStubs: API_STUBS,
  });
  try {
    await s.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
    await s.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
    await settle(s.page, 200);

    // 1. Cold-start / snapshot states for non-active sessions:
    //    - pendingAsksSnapshot covers AskUser (bot-sess-ask) & askPermission (bot-sess-perm)
    //    - sessionBusyStates covers busy (bot-sess-spider, bot-sess-ask), frozen (bot-sess-frozen), errors (bot-sess-err)
    await s.frame({
      type: 'pendingAsksSnapshot',
      covers: ['askUser', 'mcpPermission', 'askPermission'],
      asks: [
        {
          type: 'askUser',
          sessionId: 'bot-sess-ask',
          requestId: 'req-ask-1',
          replayed: true,
          items: [{ id: 'q1', header: '发布确认', question: '是否立即发布生产版本？', options: [{ label: '确认发布' }, { label: '暂缓' }] }],
        },
        {
          type: 'askPermission',
          sessionId: 'bot-sess-perm',
          requestId: 'req-perm-1',
          toolName: 'Bash',
          summary: '清理过期日志',
          replayed: true,
        },
      ],
    });
    await s.frame({
      type: 'sessionBusyStates',
      states: { 'bot-sess-spider': true, 'bot-sess-ask': true },
      frozen: { 'bot-sess-frozen': true },
      errors: { 'bot-sess-err': true },
    });
    await s.frame({ type: 'compactStart', sessionId: 'bot-sess-compact' });
    await s.frame({
      type: 'activeAgents',
      agents: [
        { rootSessionId: 'bot-sess-bg', sessionId: 'bg-1', agentId: 'bg-1', name: 'Worker-1', status: 'processing', active: true },
        { rootSessionId: 'bot-sess-bg', sessionId: 'bg-2', agentId: 'bg-2', name: 'Worker-2', status: 'processing', active: true },
      ],
    });

    await s.page.evaluate((th) => {
      document.documentElement.setAttribute('data-theme', th);
      try { localStorage.setItem('theme', th); } catch {}
    }, theme);
    await settle(s.page, 300);

    if (mobile) {
      await s.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('messages'));
    } else {
      await s.page.click('#messages-btn');
      await s.page.waitForFunction(() => !!document.querySelector('#panel-messages.active'), null, { timeout: 15000 });
    }
    await s.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .bot-conv-row').length >= 8, null, { timeout: 15000 });
    await settle(s.page, 400);

    // 2. Assert every status row, single-source bubble class, zero clipping, zero horizontal overflow,
    //    and the 方案 D read-outs: 40px avatar + borderless corner badge + breathing ring + summary word.
    const report = await s.page.evaluate(async (expected) => {
      const st = (await import('/js/state.js')).default;
      const docOverflow = document.documentElement.scrollWidth - document.documentElement.clientWidth;
      const list = document.querySelector('#fm-conversations');
      const listOverflow = list ? list.scrollWidth - list.clientWidth : 0;
      const nums = (v) => (String(v).match(/-?[\d.]+(?:e-?\d+)?/g) || []).map(Number);
      // CSS Color 4 计算值（`color(srgb r g b)`，0..1 浮点）与 rgb/rgba 都归一成 0..255 四元组
      const toRgba = (v) => {
        const s2 = String(v).trim();
        if (s2.startsWith('color(srgb')) { const n = nums(s2); return [n[0] * 255, n[1] * 255, n[2] * 255, n.length > 3 ? n[3] : 1]; }
        if (s2.startsWith('rgba')) { const n = nums(s2); return [n[0], n[1], n[2], n.length > 3 ? n[3] : 1]; }
        if (s2.startsWith('rgb')) { const n = nums(s2); return [n[0], n[1], n[2], 1]; }
        return null;
      };
      const over = (top, bottom) => {
        const a = top[3];
        return [top[0] * a + bottom[0] * (1 - a), top[1] * a + bottom[1] * (1 - a), top[2] * a + bottom[2] * (1 - a), 1];
      };
      // 状态词的真实可读底色：逐层 alpha 合成到文档底色（只测真实渲染，不测声明值）
      const effectiveBg = (el) => {
        const layers = [];
        for (let n = el; n && n.nodeType === 1; n = n.parentElement) {
          const rgba = toRgba(getComputedStyle(n).backgroundColor);
          if (rgba && rgba[3] > 0) layers.push(rgba);
        }
        let base = [255, 255, 255, 1];
        const bodyBg = toRgba(getComputedStyle(document.body).backgroundColor);
        const htmlBg = toRgba(getComputedStyle(document.documentElement).backgroundColor);
        if (bodyBg && bodyBg[3] > 0.99) base = bodyBg;
        if (htmlBg && htmlBg[3] > 0.99) base = htmlBg;
        let out = base;
        for (let i = layers.length - 1; i >= 0; i--) out = over(layers[i], out);
        return out;
      };
      const lum = (rgb) => {
        const ch = (c) => { c /= 255; return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4); };
        return 0.2126 * ch(rgb[0]) + 0.7152 * ch(rgb[1]) + 0.0722 * ch(rgb[2]);
      };
      const contrast = (a, b) => {
        const l1 = lum(a), l2 = lum(b);
        return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
      };
      const rows = expected.map((exp) => {
        const row = document.querySelector(`#fm-conversations .bot-conv-row[data-session-id="${exp.sid}"]`);
        const chip = row?.querySelector('.bot-conv-status');
        const text = chip?.querySelector('.bot-status-text');
        const glyph = chip?.querySelector('.bot-status-glyph');
        const av = row?.querySelector('.bot-avatar-wrap');
        const word = row?.querySelector('.bot-conv-state-word');
        const subRow = row?.querySelector('.bot-conv-sub-row');
        const cs = chip ? getComputedStyle(chip) : null;
        const after = chip ? getComputedStyle(chip, '::after') : null;
        const before = chip ? getComputedStyle(chip, '::before') : null;
        const chipR = chip ? chip.getBoundingClientRect() : null;
        const avR = av ? av.getBoundingClientRect() : null;
        const wordFg = word ? toRgba(getComputedStyle(word).color) : null;
        const wordBg = word ? effectiveBg(word) : null;
        const wordHsl = wordFg ? (() => {
          const [r0, g0, b0] = wordFg.slice(0, 3).map((v) => v / 255);
          const mx = Math.max(r0, g0, b0); const mn = Math.min(r0, g0, b0);
          const l = (mx + mn) / 2; const d = mx - mn;
          const s2 = d === 0 ? 0 : d / (1 - Math.abs(2 * l - 1));
          let h = 0;
          if (d !== 0) {
            h = mx === r0 ? ((g0 - b0) / d + (g0 < b0 ? 6 : 0)) : (mx === g0 ? ((b0 - r0) / d + 2) : ((r0 - g0) / d + 4));
            h *= 60;
          }
          return { h: Math.round(h), s: Math.round(s2 * 100), l: Math.round(l * 100) };
        })() : null;
        return {
          sid: exp.sid,
          found: Boolean(row && chip),
          state: chip?.dataset.statusState || null,
          rowState: row?.dataset.statusState || null,
          bubble: chip?.dataset.bubbleState || null,
          label: text?.textContent || '',
          glyph: glyph ? glyph.textContent : null,
          badgeDisplay: cs ? cs.display : null,
          badgeSize: chipR ? `${Math.round(chipR.width)}x${Math.round(chipR.height)}` : null,
          badgeW: chipR ? chipR.width : null,
          badgeH: chipR ? chipR.height : null,
          badgeFill: cs ? toRgba(cs.backgroundColor) : null,
          badgeBorder: cs ? cs.borderTopWidth : null,
          badgeZ: cs ? cs.zIndex : null,
          badgeShadow: cs ? cs.boxShadow : null,
          badgeRightCss: cs ? cs.right : null,
          badgeBottomCss: cs ? cs.bottom : null,
          anchorRight: (chipR && avR) ? +(chipR.right - avR.right).toFixed(2) : null,
          anchorBottom: (chipR && avR) ? +(chipR.bottom - avR.bottom).toFixed(2) : null,
          avatarSize: avR ? `${Math.round(avR.width)}x${Math.round(avR.height)}` : null,
          glyphColor: cs ? cs.color : null,
          ringBorder: after ? after.borderTopWidth : null,
          ringInset: after ? after.inset : null,
          ringAnim: after ? after.animationName : null,
          glyphAnim: glyph ? getComputedStyle(glyph).animationName : null,
          spinAnim: before ? before.animationName : null,
          spinW: before ? before.width : null,
          word: word?.textContent ?? null,
          wordFw: word ? getComputedStyle(word).fontWeight : null,
          // 方案 C「极淡微圆角标签」读数（作者 2026-12-12 拍板）：字号/圆角/内边/描边/淡底/高度
          wordFs: word ? getComputedStyle(word).fontSize : null,
          wordRadius: word ? getComputedStyle(word).borderRadius : null,
          wordPad: word ? getComputedStyle(word).padding : null,
          wordBorder: word ? getComputedStyle(word).borderTopWidth : null,
          wordFill: word ? toRgba(getComputedStyle(word).backgroundColor) : null,
          wordColor: word ? toRgba(getComputedStyle(word).color) : null,
          wordH: word ? word.getBoundingClientRect().height : null,
          wordLeftPad: word ? parseFloat(getComputedStyle(word).paddingLeft) : null,
          subRowH: subRow ? subRow.getBoundingClientRect().height : null,
          rowH: row ? row.getBoundingClientRect().height : null,
          previewLh: (() => { const pv = row?.querySelector('.bot-conv-sub'); return pv ? parseFloat(getComputedStyle(pv).lineHeight) : null; })(),
          rowOverflowX: subRow ? +(subRow.scrollWidth - subRow.clientWidth).toFixed(2) : null,
          wordFirst: Boolean(word && subRow && subRow.firstElementChild === word),
          sep: row?.querySelector('.bot-conv-state-sep')?.textContent ?? null,
          wordContrast: (wordFg && wordBg) ? +contrast(wordFg, wordBg).toFixed(2) : null,
          wordHsl,
          badgeScrollW: chip ? chip.scrollWidth : 0,
          badgeClientW: chip ? chip.clientWidth : 0,
        };
      });
      return { docOverflow, listOverflow, rows, bgAgents: st.sessionBgAgents['bot-sess-bg'] || null };
    }, EXPECTED_ROWS);

    ok(`${name}: zero document horizontal overflow`, report.docOverflow <= 1, `overflow=${report.docOverflow}`);
    ok(`${name}: zero list horizontal overflow`, report.listOverflow <= 1, `overflow=${report.listOverflow}`);
    for (let i = 0; i < EXPECTED_ROWS.length; i++) {
      const exp = EXPECTED_ROWS[i];
      const act = report.rows[i];
      ok(`${name} [${exp.sid}]: row rendered`, act.found, '');
      ok(`${name} [${exp.sid}]: state=${exp.state}`, act.state === exp.state, `got=${act.state}`);
      ok(`${name} [${exp.sid}]: row mirrors state for the token`, act.rowState === exp.state, `got=${act.rowState}`);
      ok(`${name} [${exp.sid}]: bubble=${exp.bubble}`, act.bubble === exp.bubble, `got=${act.bubble}`);
      ok(`${name} [${exp.sid}]: label=${exp.label} (sr-only 真文本)`, act.label === exp.label, `got=${act.label}`);
      ok(`${name} [${exp.sid}]: avatar 40px`, act.avatarSize === '40x40', `got=${act.avatarSize}`);
      // 空闲：不渲染角标、不显示状态词（读数面靠 data-status-state 与 sr-only 文本保留）
      if (exp.hidden) {
        ok(`${name} [${exp.sid}]: idle hides the corner badge`, act.badgeDisplay === 'none', `display=${act.badgeDisplay}`);
        ok(`${name} [${exp.sid}]: idle shows no state word`, act.word === null && act.sep === null, `word=${act.word} sep=${act.sep}`);
        continue;
      }
      ok(`${name} [${exp.sid}]: borderless 17px corner badge`, act.badgeDisplay === 'grid' && act.badgeSize === '17x17' && act.badgeBorder === '0px',
        `display=${act.badgeDisplay} size=${act.badgeSize} border=${act.badgeBorder}`);
      ok(`${name} [${exp.sid}]: badge z-index 2`, act.badgeZ === '2', `got=${act.badgeZ}`);
      ok(`${name} [${exp.sid}]: badge drop shadow`, /rgba\(0, 0, 0, .+\) 0px 1px 3px/.test(act.badgeShadow || ''), `got=${act.badgeShadow}`);
      ok(`${name} [${exp.sid}]: badge anchored right -3 / bottom -3 of the avatar`,
        act.badgeRightCss === '-3px' && act.badgeBottomCss === '-3px'
        && act.anchorRight >= 1 && act.anchorRight <= 3.5 && act.anchorBottom >= 1 && act.anchorBottom <= 3.5,
        `css=${act.badgeRightCss}/${act.badgeBottomCss} geo=${act.anchorRight}/${act.anchorBottom}`);
      ok(`${name} [${exp.sid}]: glyph=${exp.glyph || '(环)'}`, (act.glyph ?? '') === exp.glyph, `got=${act.glyph}`);
      // 环改为内环后七态都必须零溢出（字形也不许把盒子撑开）
      ok(`${name} [${exp.sid}]: badge box never grows`, act.badgeScrollW <= act.badgeClientW,
        `scrollW=${act.badgeScrollW} clientW=${act.badgeClientW}`);
      // 摘要行状态词：首个子节点 + 「 · 」分隔 + 600 字重，颜色 = 角标同一变量
      ok(`${name} [${exp.sid}]: state word=${exp.label} leads the summary row`,
        act.word === exp.label && act.wordFirst, `word=${act.word} first=${act.wordFirst}`);
      // 方案 C「极淡微圆角标签」（作者 2026-12-12 拍板）：小字不加粗 + 6% 同色淡底 + 5px 微圆角
      ok(`${name} [${exp.sid}]: state word is a C-variant pill (10.5px / 400 / 5px / 0 6px / no border)`,
        act.wordFs === '10.5px' && act.wordFw === '400' && act.wordRadius === '5px'
        && act.wordPad === '0px 6px' && act.wordBorder === '0px',
        `fs=${act.wordFs} fw=${act.wordFw} r=${act.wordRadius} pad=${act.wordPad} border=${act.wordBorder}`);
      ok(`${name} [${exp.sid}]: pill tint is 6% of the state colour (single source)`,
        Boolean(act.wordFill) && Math.abs(act.wordFill[3] - 0.06) <= 0.012
        && Boolean(act.badgeFill) && [0, 1, 2].every((i) => Math.abs(act.wordFill[i] - act.badgeFill[i]) <= 3),
        `fill=${JSON.stringify(act.wordFill)} badge=${JSON.stringify(act.badgeFill)}`);
      ok(`${name} [${exp.sid}]: pill text keeps the state colour`, Boolean(act.wordColor) && Boolean(act.badgeFill)
        && [0, 1, 2].every((i) => Math.abs(act.wordColor[i] - act.badgeFill[i]) <= 3),
        `fg=${JSON.stringify(act.wordColor)}`);
      // 不撑高行距：胶囊高度必须落在摘要行行高之内（行高本身是否被改变在循环外按整屏比对）
      ok(`${name} [${exp.sid}]: pill never grows the line box (h <= line-height)`,
        act.wordH !== null && act.previewLh !== null && act.wordH <= act.previewLh + 0.5,
        `pillH=${act.wordH} lh=${act.previewLh} rowH=${act.rowH} subRowH=${act.subRowH}`);
      ok(`${name} [${exp.sid}]: pill + '·' separator never overflow the row`, act.rowOverflowX <= 1,
        `subRowOverflow=${act.rowOverflowX}`);
      ok(`${name} [${exp.sid}]: '·' separator follows the pill`, act.sep === '·', `sep=${act.sep}`);
      // 呼吸环只在等待/冻结/错误三态；工作中自转缺口环；整理中静态半环
      // 呼吸环画在角标内侧（inset:0）：外径七态恒等，静止截图下不再「有的大一圈」
      // 无边框设计（作者 2026-12-12 二次打回「我要无边框设计」）：角标自身零描边，
      // 也不再有任何画成边框的环 —— 外环（inset:-2px）与内环（inset:0 的 2px）在静止
      // 截图里都会被读成「框」，故 `::after` 必须既无描边也无 inset。
      ok(`${name} [${exp.sid}]: no inner ring frame (::after has no border)`,
        act.ringBorder === '0px', `afterBorder=${act.ringBorder}`);
      if (exp.ring) {
        // 不稳定态只能由**字形内容**承载（圆本身保持干净实心、几何不动）：
        // 减动效档二者皆停，no-preference 档必须真的是字形在呼吸。
        if (motion === 'reduce') {
          ok(`${name} [${exp.sid}]: breathe lives on the glyph (stopped under reduced-motion)`,
            act.glyphAnim === 'none' && act.ringAnim === 'none', `glyphAnim=${act.glyphAnim} ringAnim=${act.ringAnim}`);
        } else {
          ok(`${name} [${exp.sid}]: unstable state breathes on the glyph, not on a frame`,
            act.glyphAnim === 'botStatusBreathe' && act.ringAnim === 'none',
            `glyphAnim=${act.glyphAnim} ringAnim=${act.ringAnim}`);
        }
      } else {
        // 环字形态没有 `.bot-status-glyph` 文本节点（glyphAnim=null），等价于「无动画」
        ok(`${name} [${exp.sid}]: no breathing animation`, (act.glyphAnim ?? 'none') === 'none' && act.ringAnim === 'none',
          `glyphAnim=${act.glyphAnim} ringAnim=${act.ringAnim}`);
      }
      if (exp.spin) ok(`${name} [${exp.sid}]: spinning gap ring glyph`, act.spinW === '11px', `w=${act.spinW}`);
      if (exp.halfRing) ok(`${name} [${exp.sid}]: static half ring glyph`, act.spinW === '11px', `w=${act.spinW}`);
      // 减动效反向读数：本用例 harness 统一 reduced ⇒ 两个伪元素都不得有动画；
      // motion='no-preference' 的对照用例则必须真的在跑（自转 / 呼吸）。
      if (motion === 'reduce') {
        ok(`${name} [${exp.sid}]: reduced-motion stops breathe/spin`,
          act.spinAnim === 'none' && act.ringAnim === 'none' && (exp.ring ? act.glyphAnim === 'none' : true),
          `glyph=${act.glyphAnim} ring=${act.ringAnim} spin=${act.spinAnim}`);
      } else {
        if (exp.spin) ok(`${name} [${exp.sid}]: working glyph spins (1.6s)`, act.spinAnim === 'botStatusSpin', `anim=${act.spinAnim}`);
        if (exp.halfRing) ok(`${name} [${exp.sid}]: half ring stays static`, act.spinAnim === 'none', `anim=${act.spinAnim}`);
      }
      // 浅色档状态词：作者 2026-12-12 令「干净通透优先」——不再为 12px 4.5:1 把色相压灰发褐，
      // 口径改为：真实渲染色 × 真实合成底色 ≥ 3:1（非文本/大字 AA 门槛）且色相干净不发灰
      // （HSL 饱和度 ≥ 60%；offline 是刻意中性灰，单独放宽）。实测值见批报告。
      if (theme === 'light') {
        ok(`${name} [${exp.sid}]: state word >= 3:1 on light`, act.wordContrast !== null && act.wordContrast >= 3,
          `contrast=${act.wordContrast}`);
        const sat = act.wordHsl ? act.wordHsl.s : 0;
        if (exp.state === 'offline') {
          ok(`${name} [${exp.sid}]: offline stays neutral grey`, sat <= 12, `sat=${sat}%`);
        } else {
          ok(`${name} [${exp.sid}]: light colour stays clean (chroma, not muddy)`, sat >= 60, `sat=${sat}%`);
        }
      }
    }

    // 2a'. 行高不受状态胶囊影响：8 行（含空闲）行高必须完全一致 —— 桌面 56px / 手机 44px
    //      是各自的既有行高，胶囊只在行内居中，绝不改变行距。
    const rowHeights = report.rows.map((r) => r.rowH).filter((h) => typeof h === 'number');
    ok(`${name}: the status pill changes no row height (all ${rowHeights.length} rows identical)`,
      rowHeights.length === report.rows.length && Math.max(...rowHeights) - Math.min(...rowHeights) <= 0.5,
      `spread=${(Math.max(...rowHeights) - Math.min(...rowHeights)).toFixed(2)} rows=${JSON.stringify(rowHeights)}`);

    // 七态角标尺寸样本（含后面离线态步骤补入）：作者 2026-12-12 硬令「每一个大小都不一样」必须修掉
    const sizeSamples = report.rows
      .filter((r) => r.badgeDisplay === 'grid')
      .map((r) => ({ state: r.state, w: r.badgeW, h: r.badgeH }));

    if (shotPath) {
      // 桌面端侧栏只占左侧窄列：裁到面板区才看得清 40px 头像 + 角标 + 状态词（本批验收面）。
      const clip = mobile ? undefined : { x: 0, y: 0, width: 360, height: Math.min(height, 620) };
      await s.page.screenshot({ path: shotPath, fullPage: false, animations: 'disabled', ...(clip ? { clip } : {}) });
    }

    // 2b. 离线（第 8 种状态）：快照源是全局连接态，断连后每行都必须收敛为 offline ——
    //     角标灰底实心「–」、无边框无环、状态词「离线」；随后恢复连接态继续后面的用例。
    await s.page.addStyleTag({ content: MEASURE_FILL_CSS });
    await s.page.evaluate(async () => { (await import('/js/state.js')).default.connected = false; });
    await s.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
    await settle(s.page, 250);
    const offReport = await s.page.evaluate((sids) => {
      const nums = (v) => (String(v).match(/-?[\d.]+(?:e-?\d+)?/g) || []).map(Number);
      const toRgba = (v) => {
        const s2 = String(v).trim();
        if (s2.startsWith('color(srgb')) { const n = nums(s2); return [n[0] * 255, n[1] * 255, n[2] * 255, n.length > 3 ? n[3] : 1]; }
        if (s2.startsWith('rgba')) { const n = nums(s2); return [n[0], n[1], n[2], n.length > 3 ? n[3] : 1]; }
        if (s2.startsWith('rgb')) { const n = nums(s2); return [n[0], n[1], n[2], 1]; }
        return null;
      };
      const over = (top, bottom) => {
        const a = top[3];
        return [top[0] * a + bottom[0] * (1 - a), top[1] * a + bottom[1] * (1 - a), top[2] * a + bottom[2] * (1 - a), 1];
      };
      const effectiveBg = (el) => {
        const layers = [];
        for (let n = el; n && n.nodeType === 1; n = n.parentElement) {
          const rgba = toRgba(getComputedStyle(n).backgroundColor);
          if (rgba && rgba[3] > 0) layers.push(rgba);
        }
        let base = [255, 255, 255, 1];
        const bodyBg = toRgba(getComputedStyle(document.body).backgroundColor);
        const htmlBg = toRgba(getComputedStyle(document.documentElement).backgroundColor);
        if (bodyBg && bodyBg[3] > 0.99) base = bodyBg;
        if (htmlBg && htmlBg[3] > 0.99) base = htmlBg;
        let out = base;
        for (let i = layers.length - 1; i >= 0; i--) out = over(layers[i], out);
        return out;
      };
      const lum = (rgb) => {
        const ch = (c) => { c /= 255; return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4); };
        return 0.2126 * ch(rgb[0]) + 0.7152 * ch(rgb[1]) + 0.0722 * ch(rgb[2]);
      };
      return sids.map((sid) => {
        const row = document.querySelector(`#fm-conversations .bot-conv-row[data-session-id="${sid}"]`);
        const chip = row?.querySelector('.bot-conv-status');
        const word = row?.querySelector('.bot-conv-state-word');
        const after = chip ? getComputedStyle(chip, '::after') : null;
        let contrast = null;
        if (word) {
          const fg = toRgba(getComputedStyle(word).color);
          const bg = effectiveBg(word);
          if (fg && bg) {
            const l1 = lum(fg), l2 = lum(bg);
            contrast = +(((Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05))).toFixed(2);
          }
        }
        return {
          sid,
          state: chip?.dataset.statusState || null,
          w: chip ? chip.getBoundingClientRect().width : null,
          h: chip ? chip.getBoundingClientRect().height : null,
          display: chip ? getComputedStyle(chip).display : null,
          glyph: chip?.querySelector('.bot-status-glyph')?.textContent ?? null,
          sr: chip?.querySelector('.bot-status-text')?.textContent ?? null,
          word: word?.textContent ?? null,
          ring: after?.borderTopWidth ?? null,
          bg: chip ? getComputedStyle(chip).backgroundColor : null,
          contrast,
        };
      });
    }, EXPECTED_ROWS.map((r) => r.sid));
    for (const r of offReport) {
      sizeSamples.push({ state: 'offline', w: r.w, h: r.h });
      ok(`${name} [${r.sid}]: offline state after disconnect`, r.state === 'offline', `got=${r.state}`);
      ok(`${name} [${r.sid}]: offline badge is the same 17x17 envelope`, r.display === 'grid' && Math.abs(r.w - 17) <= 0.5 && Math.abs(r.h - 17) <= 0.5,
        `display=${r.display} w=${r.w} h=${r.h}`);
      ok(`${name} [${r.sid}]: offline glyph '–' + word 离线`, r.glyph === '–' && r.word === '离线' && r.sr === '离线',
        `glyph=${r.glyph} word=${r.word} sr=${r.sr}`);
      ok(`${name} [${r.sid}]: offline badge has no frame (::after borderless)`, r.ring === '0px', `afterBorder=${r.ring}`);
      if (theme === 'light') {
        // 同 §2 新口径：干净通透优先 ⇒ ≥3:1（离线档是刻意中性灰，饱和度单独放宽）
        ok(`${name} [${r.sid}]: offline word >= 3:1 on light`, r.contrast !== null && r.contrast >= 3, `contrast=${r.contrast}`);
      }
    }
    // 离线档字形 `–` 的墨迹居中（作者 2026-12-12 二次打回；`–` 实墨只占 1px 高、天然
    // 偏低 1px，靠 `.bot-status-glyph` 的离线专用留白补偿，此处量真实像素复核）
    await okCentered(s.page, `${name} [offline –]`, 'bot-sess-ask');
    await s.page.evaluate(async () => { (await import('/js/state.js')).default.connected = true; });
    await s.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
    await settle(s.page, 250);
    // 2c. 七态角标尺寸严格统一（作者 2026-12-12 硬令）：逐态 |w-h| ≤ 0.5，且七态彼此的
    //     width / height 最大差值 ≤ 0.5px —— 呼吸环改内环、字形/数字都不得改变外径。
    const distinctStates = [...new Set(sizeSamples.map((x) => x.state))];
    ok(`${name}: all 7 non-idle states sampled for badge size`, distinctStates.length === 7,
      `states=${distinctStates.join(',')}`);
    for (const sample of sizeSamples) {
      ok(`${name} [${sample.state}]: badge is an exact square (|w-h| <= 0.5)`,
        Math.abs(sample.w - sample.h) <= 0.5, `w=${sample.w} h=${sample.h}`);
    }
    const widths = sizeSamples.map((x) => x.w);
    const heights = sizeSamples.map((x) => x.h);
    ok(`${name}: every non-idle badge shares one envelope (spread <= 0.5px)`,
      Math.max(...widths) - Math.min(...widths) <= 0.5 && Math.max(...heights) - Math.min(...heights) <= 0.5,
      `wSpread=${(Math.max(...widths) - Math.min(...widths)).toFixed(2)} hSpread=${(Math.max(...heights) - Math.min(...heights)).toFixed(2)}`);

    // 2c'. 各态角标内容相对外圆几何中心居中（作者 2026-12-12 二次打回第二项）：
    //      逐态量真实渲染墨迹框中心，缺口环/半环态先补满同宽度描边再量。
    const CENTRE_ROWS = [
      { sid: 'bot-sess-ask', label: 'waiting !', fill: false },
      { sid: 'bot-sess-err', label: 'frozen-error !', fill: false },
      { sid: 'bot-sess-frozen', label: 'frozen ✕', fill: false },
      { sid: 'bot-sess-compact', label: 'compacting half-ring', fill: true },
      { sid: 'bot-sess-spider', label: 'working spin-ring', fill: true },
      { sid: 'bot-sess-bg', label: 'bgagents 2', fill: false },
    ];
    const centreReadings = [];
    for (const c of CENTRE_ROWS) {
      const m = await okCentered(s.page, `${name} [${c.label}]`, c.sid, { fillRing: c.fill });
      centreReadings.push(`${c.label}:dx=${m.dx},dy=${m.dy}`);
    }
    ok(`${name}: every sampled state measured (6 states)`, centreReadings.length === CENTRE_ROWS.length,
      centreReadings.join(' | '));

    // 2d. 双字符数字 `9+`：缩字号走窄字档，17×17 外径不变（数字不许把圆撑宽）
    await s.frame({
      type: 'activeAgents',
      agents: Array.from({ length: 12 }, (_, i) => ({
        rootSessionId: 'bot-sess-bg', sessionId: `bg-x${i}`, agentId: `bg-x${i}`, name: `W${i}`, status: 'processing', active: true,
      })),
    });
    await settle(s.page, 250);
    const nine = await s.page.evaluate(() => {
      const chip = document.querySelector('#fm-conversations .bot-conv-row[data-session-id="bot-sess-bg"] .bot-conv-status');
      const glyph = chip?.querySelector('.bot-status-glyph');
      const r = chip ? chip.getBoundingClientRect() : null;
      return {
        text: glyph?.textContent ?? null,
        cls: glyph ? String(glyph.className) : '',
        w: r ? r.width : 0,
        h: r ? r.height : 0,
        state: chip?.dataset.statusState ?? null,
        word: document.querySelector('#fm-conversations .bot-conv-row[data-session-id="bot-sess-bg"] .bot-conv-state-word')?.textContent ?? null,
      };
    });
    ok(`${name}: >9 background agents collapse to '9+'`, nine.text === '9+' && nine.state === 'bgagents', `glyph=${nine.text} state=${nine.state}`);
    ok(`${name}: '9+' uses the narrow type scale`, /is-narrow/.test(nine.cls), `cls=${nine.cls}`);
    ok(`${name}: '9+' keeps the 17x17 envelope`, Math.abs(nine.w - 17) <= 0.5 && Math.abs(nine.h - 17) <= 0.5, `w=${nine.w} h=${nine.h}`);
    // `9+` 双字符墨迹居中（8px 窄字档：ascent/descent 与实墨接近，补偿量另算）
    await okCentered(s.page, `${name} [bgagents 9+]`, 'bot-sess-bg');
    // 状态词保留真实读数（harness 的 activeAgents 帧是累加的，数量以快照为准 ⇒ 断言口径为
    // 「仍是带数量的后台词且数量 > 9」，与角标的 `9+` 收敛同源）
    const bgCount = Number((nine.word || '').match(/^后台(\d+)个$/)?.[1] || 0);
    ok(`${name}: state word keeps the real count (>9)`, bgCount > 9, `word=${nine.word} count=${bgCount}`);

    // 3. Live transition: non-active askUserClosed clears 等待确认 on bot-sess-perm -> 空闲
    await s.frame({ type: 'askUserClosed', sessionId: 'bot-sess-perm', requestId: 'req-perm-1', reason: 'answered' });
    await settle(s.page, 150);
    const permAfter = await s.page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-perm"] .bot-conv-status').getAttribute('data-status-state');
    ok(`${name}: non-active askPermission closed -> idle`, permAfter === 'idle', `got=${permAfter}`);

    // 4. Switch to DeployBot (bot-sess-ask), verify composer status capsule matches 等待确认,
    //    then answer AskUserQuestion -> both composer capsule & message list fall back to 工作中 -> 空闲
    await s.page.click('#fm-conversations .bot-conv-row[data-session-id="bot-sess-ask"]');
    await settle(s.page, 200);
    const composerBefore = await s.page.evaluate(() => window.__composerCapsules?.()?.status?.state || null);
    ok(`${name}: composer capsule matches waiting`, composerBefore === 'waiting', `got=${composerBefore}`);

    // Answer via askUserClosed (or click card if replayed in view) and verify immediate fallback to working -> idle
    await s.frame({ type: 'askUserClosed', sessionId: 'bot-sess-ask', requestId: 'req-ask-1', reason: 'answered' });
    await settle(s.page, 150);
    const composerWorking = await s.page.evaluate(() => window.__composerCapsules?.()?.status?.state || null);
    ok(`${name}: composer falls back to working after answer`, composerWorking === 'working', `got=${composerWorking}`);

    if (!mobile) {
      const listWorking = await s.page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-ask"] .bot-conv-status').getAttribute('data-status-state');
      ok(`${name}: list falls back to working after answer`, listWorking === 'working', `got=${listWorking}`);
    }

    await s.frame({ type: 'sessionBusy', sessionId: 'bot-sess-ask', busy: false });
    await settle(s.page, 150);
    const composerIdle = await s.page.evaluate(() => window.__composerCapsules?.()?.status?.state || null);
    ok(`${name}: composer settles to idle`, composerIdle === 'idle', `got=${composerIdle}`);
    if (mobile) {
      await s.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('messages'));
      await settle(s.page, 200);
    }
    const listIdle = await s.page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-ask"] .bot-conv-status').getAttribute('data-status-state');
    ok(`${name}: list settles to idle`, listIdle === 'idle', `got=${listIdle}`);
  } finally {
    await s.close();
  }
}

async function main() {
  // 验收实拍落点：默认沿用既有 evidence 目录；需要落到本批工作树目录时传 PLAN_D_EVIDENCE。
  const evidenceDir = process.env.PLAN_D_EVIDENCE
    ? resolve(process.env.PLAN_D_EVIDENCE)
    : resolve('D:/stand/stand/.stand/tmp/msg-list-status-align-20261208/evidence');
  mkdirSync(evidenceDir, { recursive: true });
  const loaded = loadPlaywright();
  const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
  try {
    await runCase(browser, {
      name: 'desktop-dark-1440',
      width: 1440,
      height: 900,
      theme: 'dark',
      mobile: false,
      shotPath: resolve(evidenceDir, 'desktop-dark.png'),
    });
    await runCase(browser, {
      name: 'desktop-light-1440',
      width: 1440,
      height: 900,
      theme: 'light',
      mobile: false,
      shotPath: resolve(evidenceDir, 'desktop-light.png'),
    });
    await runCase(browser, {
      name: 'mobile-dark-390',
      width: 390,
      height: 844,
      theme: 'dark',
      mobile: true,
      shotPath: resolve(evidenceDir, 'mobile-dark.png'),
    });
    await runCase(browser, {
      name: 'mobile-light-390',
      width: 390,
      height: 844,
      theme: 'light',
      mobile: true,
      shotPath: resolve(evidenceDir, 'mobile-light.png'),
    });
    // 减动效反向对照：no-preference 下自转/呼吸必须真的在跑（无实拍，纯断言）。
    await runCase(browser, {
      name: 'desktop-dark-1440-motion-on',
      width: 1440,
      height: 900,
      theme: 'dark',
      mobile: false,
      motion: 'no-preference',
    });
    await runCase(browser, {
      name: 'mobile-light-390-motion-on',
      width: 390,
      height: 844,
      theme: 'light',
      mobile: true,
      motion: 'no-preference',
    });
    console.log(`ALL PASSED (${checks} checks)`);
  } finally {
    await browser.close();
  }
}

main().catch((e) => { console.error(e); process.exit(1); });
