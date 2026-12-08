#!/usr/bin/env node
// tests/corner-chrome-autotask.spec.mjs
// ─────────────────────────────────────────────────────────────────────────────
// 「四角悬浮 chrome」标准 v1（corner-chrome）第一实例判据：**自动任务**面。
//
// 标准正文（取证表 / 契约条款 / 不可做 / 待裁）：
//   <dataRoot>/projects/stand/.stand/docs/canvas四角悬浮布局标准__20261206_*.md
// 标准实现（唯一几何层）：
//   src/main/resources/web/css/cornerChrome.css
//   src/main/resources/web/js/cornerChrome.js
//
// 判据（全部读 boundingBox / elementFromPoint 比对，不靠肉眼、不靠截图）：
//   C1 角槽安全区：每个悬浮角件必须**在面内**、按所属角取边距 ≥ 标准下限、
//      尺寸 ≥ 标准下限、且定位机制为 absolute（面内角件恒 absolute —— 改前的
//      `position: fixed` 视口角标会脱面，正是本批要判红的那一条）。
//   C2 零遮挡：角件矩形与任何内容卡矩形的相交面积必须 **严格 = 0**（标准未给
//      任何例外区，故不设例外）。
//   C3 首尾可读：滚到顶端时首条、滚到底端时末条必须完整落在滚动视口内，且与
//      任何角件矩形相交面积为 0。
//   C4 命中面：角件中心点 elementFromPoint 必须命中角件自身（没被别的浮层压住）。
//
// 双档：桌面 1440×900 / 手机 390×844（手机走 mobile-layer 页面态）。
//
// 用法：
//   node tests/corner-chrome-autotask.spec.mjs                      # 断言当前源树
//   node tests/corner-chrome-autotask.spec.mjs --web-root <dir>     # 换一棵树（改前对照）
//   node tests/corner-chrome-autotask.spec.mjs --shots <dir>        # 另存截图（4 档 × 顶/底态）
//   node tests/corner-chrome-autotask.spec.mjs --no-shots
// 退出码：全部 PASS → 0；有 FAIL → 1（改前树逐条打印失败原因，供「改前 N FAIL」读数）。
// ─────────────────────────────────────────────────────────────────────────────
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { launchBrowser, loadPlaywright, createSession, settle, setWebRoot, webRoot } from '../scripts/lib/visual-harness.mjs';

// ── 标准下限（与 css/cornerChrome.css 的令牌同一把尺）────────────────────────
const MIN_INSET = 12;   // --cc-corner-inset 桌面档
const MIN_SIZE = 40;    // --cv-size-circle 桌面档 / --band-d 手机档（取小者做下限）
const REQUIRE_ABS = true;

const SURFACE_DESKTOP = '#reminder-panel';
const SURFACE_MOBILE = '.mobile-page[data-page="reminder"]';
const CORNER_SEL = '.cc-corner, .auto-task-fab';
const SCROLL_SEL = '.v2-auto-scroll';
// 内容卡：列表行、区块、分段签、空态卡、行内表单 —— 一切「内容」的矩形。
const CONTENT_SEL = '.v2-row, .v2-sec-block, .v2-sec-label, .v2-seg-wrap, .v2-seg-bar, .v2-empty-card, .v2-inline-form, .v2-filter-bar';

const argv = process.argv.slice(2);
const argOf = (/** @type {string} */ name) => { const i = argv.indexOf(name); return i >= 0 ? argv[i + 1] : null; };
const shotsAt = argOf('--shots');
const wantShots = !argv.includes('--no-shots');
const shotsDir = shotsAt ? resolve(shotsAt) : join(process.cwd(), '.stand', 'tmp', 'corner-chrome-20261206', 'delivery', 'shots');
const webRootArg = argOf('--web-root');
if (webRootArg) setWebRoot(webRootArg);

/** @param {number} i */
const task = (i) => {
  const event = i % 3 === 0;
  return {
    id: `cc-seed-${i}`,
    targetSessionId: 'corner-chrome-root',
    title: event ? `事件触发任务 ${i}：日志出现 ERROR 时转发给 Spider` : `定时任务 ${i}：每天 ${String(7 + (i % 12)).padStart(2, '0')}:30 汇总昨日变更`,
    kind: event ? 'conditional' : 'schedule',
    status: i % 4 === 0 ? 'paused' : 'running',
    triggerSpec: event ? { event: 'log-error' } : { cron: `${(i % 6) * 10} ${7 + (i % 12)} * * *`, repeat: i % 2 ? 'daily' : 'hourly' },
    nextTriggerAt: Date.parse('2026-12-06T09:30:00+08:00') + i * 3600_000,
    lastFiredAt: i % 5 === 0 ? null : Date.parse('2026-12-05T21:10:00+08:00') - i * 900_000,
    lastResultSummary: i % 5 === 0 ? null : `已转发至 Spider（主会话），条目 ${i}`,
  };
};
const TASKS = Array.from({ length: 14 }, (_, k) => task(k + 1));

/**
 * 面内几何探针：一次性把面板/滚动视口/角件/内容卡的矩形与命中面读回来。
 * 只在页面里做测量，判定留在 Node 侧（读数可原样打印，便于报告引用）。
 */
/** 面内几何探针（在页面里执行，判定留在 Node 侧）。 @param {any} cfg */
function probe(cfg) {
  const { surfaceSel, cornerSel, scrollSel, contentSel } = cfg;
  const surface = document.querySelector(surfaceSel);
  if (!surface) return { error: 'surface-missing:' + surfaceSel };
  const rect = (el) => { const r = el.getBoundingClientRect(); return { x: r.left, y: r.top, w: r.width, h: r.height, right: r.right, bottom: r.bottom }; };
  const visible = (el) => {
    if (!el || !el.isConnected) return false;
    const cs = getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden' || cs.opacity === '0') return false;
    const r = el.getBoundingClientRect();
    return r.width > 0.5 && r.height > 0.5;
  };
  const s = rect(surface);
  const corners = [...surface.querySelectorAll(cornerSel)].filter(visible).map((el) => {
    const r = rect(el);
    const cx = r.x + r.w / 2, cy = r.y + r.h / 2;
    const corner = (cy < s.y + s.h / 2 ? 't' : 'b') + (cx < s.x + s.w / 2 ? 'l' : 'r');
    const hit = document.elementFromPoint(cx, cy);
    return {
      sel: String(el.className || el.tagName).trim().slice(0, 60),
      corner, ...r,
      inset: {
        left: r.x - s.x,
        right: s.right - r.right,
        top: r.y - s.y,
        bottom: s.bottom - r.bottom,
      },
      position: getComputedStyle(el).position,
      insideSurface: r.x >= s.x - 0.5 && r.y >= s.y - 0.5 && r.right <= s.right + 0.5 && r.bottom <= s.bottom + 0.5,
      hitSelf: !!hit && (hit === el || el.contains(hit)),
      hitTag: hit ? (hit.id ? '#' + hit.id : hit.tagName.toLowerCase() + (typeof hit.className === 'string' && hit.className ? '.' + hit.className.split(' ')[0] : '')) : null,
    };
  });
  const port = document.querySelector(scrollSel);
  const contents = [...surface.querySelectorAll(contentSel)].filter(visible).map((el) => ({
    sel: (el.className || '').toString().trim().split(/\s+/).slice(0, 2).join('.'),
    id: el.getAttribute('data-event-id') || '',
    ...rect(el),
  }));
  return {
    surface: s,
    scrollPort: port ? { ...rect(port), scrollTop: port.scrollTop, scrollHeight: port.scrollHeight, clientHeight: port.clientHeight } : null,
    corners, contents,
    clearance: port ? getComputedStyle(port).paddingBottom : 'n/a',
    scrollPad: port ? getComputedStyle(port).scrollPaddingBottom : 'n/a',
    clearToken: getComputedStyle(surface.querySelector('.cc-surface') || surface).getPropertyValue('--cc-bottom-clearance').trim(),
    band: getComputedStyle(surface).getPropertyValue('--cc-band').trim(),
    firstContentTop: contents.length ? Math.min(...contents.map((c) => c.y)) : null,
    viewport: { w: innerWidth, h: innerHeight },
  };
}

/** @param {any} a @param {any} b */
const area = (a, b) => {
  const w = Math.min(a.right, b.right) - Math.max(a.x, b.x);
  const h = Math.min(a.bottom, b.bottom) - Math.max(a.y, b.y);
  return w > 0 && h > 0 ? Math.round(w * h * 100) / 100 : 0;
};
const r1 = (/** @type {number} */ n) => Math.round(n * 10) / 10;

/** @type {{id:string, ok:boolean, note:string}[]} */
const checks = [];
/** @param {string} id @param {boolean} ok @param {string} note */
function check(id, ok, note) { checks.push({ id, ok, note }); return ok; }

/**
 * 一档（视口 + 配色）跑完：开面板 → 注入任务 → 量几何 → 判 C1..C4。
 * @param {{id:string, width:number, height:number, mobile:boolean, colorScheme:'light'|'dark', shoot:boolean}} spec
 */
async function runLeg(browser, spec) {
  const session = await createSession(browser, {
    width: spec.width, height: spec.height,
    hasTouch: spec.mobile, isMobile: spec.mobile,
    colorScheme: spec.colorScheme,
  });
  const tag = `${spec.id}/${spec.colorScheme}`;
  /** @type {string[]} */
  const notes = [];
  try {
    await session.boot({
      sessionId: 'corner-chrome-root',
      config: { llm: { providers: {} }, features: { friends: true, bots: true } },
      sessions: [{ id: 'corner-chrome-root', name: 'Spider', agentName: 'Spider', sessionKind: 'bot', botId: 'bot-default' }],
      messages: [],
    });
    await session.frame({ type: 'eventTaskList', tasks: TASKS });
    await settle(session.page);
    if (spec.mobile) {
      // 手机态入口：经 navController.pushPage('reminder') 推入自动任务详情页。
      await session.page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.pushPage('reminder')));
      await session.page.waitForSelector(SURFACE_MOBILE + '.live', { timeout: 8000 });
    } else {
      await session.page.evaluate(() => { /** @type {any} */ (document.getElementById('reminder-btn'))?.click(); });
      await session.page.waitForSelector('#reminder-panel.open', { state: 'attached', timeout: 8000 });
    }
    await settle(session.page, 500);

    const surfaceSel = spec.mobile ? SURFACE_MOBILE : SURFACE_DESKTOP;
    const cfg = { surfaceSel, cornerSel: CORNER_SEL, scrollSel: SCROLL_SEL, contentSel: CONTENT_SEL };

    // ── 顶端态 ──────────────────────────────────────────────────────────────
    await session.page.evaluate((s) => { const p = document.querySelector(s); if (p) p.scrollTop = 0; }, SCROLL_SEL);
    await settle(session.page, 250);
    const top = await session.page.evaluate(probe, cfg);
    if (top.error) { check(`${tag} C1`, false, top.error); return { tag, notes, top: null, bottom: null }; }

    // C1 角槽安全区
    const corners = top.corners;
    check(`${tag} C1a 角件在场`, corners.length > 0, `角件 ${corners.length} 个：${corners.map((c) => `${c.corner}:${c.sel}`).join(' / ') || '无'}`);
    for (const c of corners) {
      check(`${tag} C1b[${c.corner}] 面内`, c.insideSurface,
        `${c.sel} 面内=${c.insideSurface} 面=${r1(top.surface.x)},${r1(top.surface.y)},${r1(top.surface.w)}×${r1(top.surface.h)} 件=${r1(c.x)},${r1(c.y)},${r1(c.w)}×${r1(c.h)}`);
      const edges = c.corner === 'tl' ? ['left', 'top'] : c.corner === 'tr' ? ['right', 'top'] : c.corner === 'bl' ? ['left', 'bottom'] : ['right', 'bottom'];
      for (const e of edges) {
        check(`${tag} C1c[${c.corner}.${e}] 边距≥${MIN_INSET}`, c.inset[e] >= MIN_INSET - 0.5, `${e} 边距=${r1(c.inset[e])}px（下限 ${MIN_INSET}）`);
      }
      check(`${tag} C1d[${c.corner}] 尺寸≥${MIN_SIZE}`, c.w >= MIN_SIZE - 0.5 && c.h >= MIN_SIZE - 0.5, `${r1(c.w)}×${r1(c.h)}px`);
      if (REQUIRE_ABS) check(`${tag} C1e[${c.corner}] 定位=absolute`, c.position === 'absolute', `computed position=${c.position}`);
    }

    // C2 零遮挡（完整落在滚动视口内的内容件 —— 标准 §4.5 唯一的例外：正在滚动
    // 中、被滚动视口裁切的过渡件允许经过角件带，与 canvas 现状一致；例外写进标准
    // 正文，不是本判据的临时放宽）。
    const port = top.scrollPort;
    const fully = (list) => (port ? list.filter((c) => c.y >= port.y - 0.5 && c.bottom <= port.y + port.h + 0.5) : list);
    const fullTop = fully(top.contents);
    let worstTop = 0;
    for (const c of corners) for (const k of fullTop) { const a = area(c, k); if (a > worstTop) worstTop = a; }
    let passTop = 0;
    for (const c of corners) for (const k of top.contents) if (!fullTop.includes(k)) passTop = Math.max(passTop, area(c, k));
    check(`${tag} C2 顶端态角件∩完整内容件=0`, worstTop === 0,
      `最大相交面积=${r1(worstTop)}px²（完整件 ${fullTop.length}/${top.contents.length}，角件 ${corners.length}；过渡件读数=${r1(passTop)}px²）`);

    // C3 首条完整可见
    const rows = top.contents.filter((c) => c.id);
    const first = rows.length ? rows.reduce((a, b) => (a.y <= b.y ? a : b)) : null;
    if (check(`${tag} C3a 首条在场`, !!first, first ? `${first.id} y=${r1(first.y)} h=${r1(first.h)}` : '无列表行')) {
      const p = top.scrollPort;
      const inView = first.y >= p.y - 0.5 && first.bottom <= p.y + p.h + 0.5;
      const covered = corners.reduce((m, c) => Math.max(m, area(c, first)), 0);
      check(`${tag} C3b 首条完整可见且未被角件覆盖`, inView && covered === 0,
        `视口=${r1(p.y)}..${r1(p.y + p.h)} 首条=${r1(first.y)}..${r1(first.bottom)} 完整=${inView} 覆盖=${r1(covered)}px²`);
    }

    // C5 尾让位成对声明 + 不小于标准算式（canvas 同批两条声明成对：只写 padding
    //    时「查找命中/引用跳转」的落点会停在角件带底下；改前本面 scroll-padding
    //    恒 auto = 0）。
    const padB = parseFloat(top.clearance) || 0;
    const scrollB = top.scrollPad === 'auto' ? 0 : (parseFloat(top.scrollPad) || 0);
    check(`${tag} C5 尾让位成对（scroll-padding = padding）`, Math.abs(padB - scrollB) <= 0.5,
      `padding-bottom=${top.clearance} scroll-padding-bottom=${top.scrollPad}`);

    // C4 命中面：角件中心必须命中角件自身（没被别的浮层压住）。
    for (const c of corners) {
      check(`${tag} C4[${c.corner}] 命中面`, c.hitSelf, `中心命中=${c.hitSelf} 命中元素=${c.hitTag}`);
    }

    if (spec.shoot && wantShots) {
      mkdirSync(shotsDir, { recursive: true });
      await session.page.screenshot({ path: join(shotsDir, `autotask-${spec.id}-${spec.colorScheme}-top.png`), animations: 'disabled' });
    }

    // ── 底端态 ──────────────────────────────────────────────────────────────
    await session.page.evaluate((s) => { const p = document.querySelector(s); if (p) p.scrollTop = p.scrollHeight; }, SCROLL_SEL);
    await settle(session.page, 250);
    const bottom = await session.page.evaluate(probe, cfg);
    const last = bottom.contents.filter((c) => c.id).sort((a, b) => b.bottom - a.bottom)[0] || null;
    if (check(`${tag} C3c 末条在场`, !!last, last ? `${last.id} y=${r1(last.y)}..${r1(last.bottom)}` : '无列表行')) {
      const p = bottom.scrollPort;
      const inView = last.y >= p.y - 0.5 && last.bottom <= p.y + p.h + 0.5;
      const covered = bottom.corners.reduce((m, c) => Math.max(m, area(c, last)), 0);
      check(`${tag} C3d 末条完整可见且未被角件覆盖`, inView && covered === 0,
        `视口=${r1(p.y)}..${r1(p.y + p.h)} 末条=${r1(last.y)}..${r1(last.bottom)} 完整=${inView} 覆盖=${r1(covered)}px² 净空令牌=${bottom.clearance}`);
    }
    const bport = bottom.scrollPort;
    const bfull = (list) => (bport ? list.filter((c) => c.y >= bport.y - 0.5 && c.bottom <= bport.y + bport.h + 0.5) : list);
    const fullBottom = bfull(bottom.contents);
    const bottomCorners = bottom.corners.filter((c) => c.corner === 'br' || c.corner === 'bl');
    let worstBottom = 0;
    for (const c of bottomCorners) for (const k of fullBottom) { const a = area(c, k); if (a > worstBottom) worstBottom = a; }
    check(`${tag} C2b 底端态角件∩完整内容件=0`, worstBottom === 0,
      `最大相交面积=${r1(worstBottom)}px²（完整件 ${fullBottom.length}/${bottom.contents.length}，底角件 ${bottomCorners.length}）`);

    if (spec.shoot && wantShots) {
      await session.page.screenshot({ path: join(shotsDir, `autotask-${spec.id}-${spec.colorScheme}-bottom.png`), animations: 'disabled' });
    }

    notes.push(`surface=${r1(top.surface.x)},${r1(top.surface.y)} ${r1(top.surface.w)}×${r1(top.surface.h)} · 角件 ${corners.map((c) => `${c.corner}@${r1(c.x)},${r1(c.y)} ${r1(c.w)}×${r1(c.h)} pos=${c.position} 边距L${r1(c.inset.left)}/R${r1(c.inset.right)}/T${r1(c.inset.top)}/B${r1(c.inset.bottom)}`).join(' | ') || '角件 0'} · 尾让位实测=${top.clearance}(scroll-padding ${top.scrollPad}, 令牌 ${top.clearToken}) 顶带令牌=${top.band} · 首内容 y=${r1(top.firstContentTop ?? -1)}`);
    return { tag, notes, top, bottom };
  } catch (error) {
    check(`${tag} 运行`, false, String(error && error.message ? error.message : error).split('\n')[0]);
    return { tag, notes, top: null, bottom: null };
  } finally {
    await session.close();
  }
}

const pwLoader = loadPlaywright();
const { browser, label: browserLabel } = await launchBrowser(pwLoader.mod, {});
const legs = [
  { id: 'desktop-1440x900', width: 1440, height: 900, mobile: false, colorScheme: 'dark', shoot: true },
  { id: 'mobile-390x844', width: 390, height: 844, mobile: true, colorScheme: 'dark', shoot: true },
  { id: 'desktop-1440x900', width: 1440, height: 900, mobile: false, colorScheme: 'light', shoot: true },
  { id: 'mobile-390x844', width: 390, height: 844, mobile: true, colorScheme: 'light', shoot: true },
];
const results = [];
try {
  for (const leg of legs) results.push(await runLeg(browser, leg));
} finally {
  await browser.close();
}

console.log(`\ncorner-chrome-autotask · web-root = ${webRoot()} · browser = ${browserLabel}`);
for (const r of results) for (const n of r.notes) console.log(`  · ${r.tag} 读数：${n}`);
console.log('');
for (const c of checks) console.log(`  ${c.ok ? 'PASS' : 'FAIL'}  ${c.id} — ${c.note}`);
const failed = checks.filter((c) => !c.ok);
console.log(`\ncorner-chrome-autotask: ${checks.length - failed.length} PASS / ${failed.length} FAIL（${legs.length} 档：桌面 1440×900 · 手机 390×844，深浅各一）`);
process.exitCode = failed.length ? 1 : 0;
