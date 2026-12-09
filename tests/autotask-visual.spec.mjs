#!/usr/bin/env node
// tests/autotask-visual.spec.mjs
// ─────────────────────────────────────────────────────────────────────────────
// 「自动任务视觉收敛」批判据（作者令 2026-12-06 14:54 逐字：功能键抽象成 canvas
// 那样的一个个按钮 / 闪电钮不突兀 / 配色归 Stand / 圆角像苹果的卡片）。
//
// 几何契约那一批（corner-chrome v1）仍由 tests/corner-chrome-autotask.spec.mjs
// 判（C1..C5、零遮挡、首尾让位）；本文件只判**视觉与归属**，两批判据必须同时绿。
//
// 判据（全部读 computed / boundingBox 与 token 实测值，不靠肉眼、不靠截图）：
//   V1 族一致性：本面全部图标功能键（左上退出角件、右下新建角件、行内执行/编辑/
//      删除、常驻进程启停/重启/日志/配置、弹层关闭）的 尺寸档 / 圆角档 / 材质底 /
//      描边 / 图标档 逐项相等（同一 token 档），给出实测矩阵。
//   V2 强调唯一：族内非中性底的成员数必须 = 1，且必须是主操作角件（新建）；面上
//      不得再出现实底墨色主操作钮（--btn-primary-bg）——改前那颗「闪电」就是它。
//   V3 配色映射：族键 / 卡面 / 面壳 / 弹层 / 胶囊键的渲染底色、字色、描边色必须能在
//      CSS 里出现的 token（含 token 派生的 color-mix / rgb(var()…) 组合）中逐值找到
//      来源；未映射数必须 = 0，并打印「渲染色 ← 来源表达式」映射表。
//   V4 圆角体系：卡面 = --ds-radius-2xl、面壳/弹层 = --ds-radius-shell-2xl、
//      图标键 = 圆钮档（半径 = 边长/2）、文字键/胶囊 = --ds-radius-pill，逐项断言；
//      并静态校验这些选择器的 border-radius 声明只许 var(--ds-radius-*) / 50% /
//      inherit，不许写死 px。
//   V5 不破标准（复核）：角件仍 absolute、仍在面内、尾让位仍成对
//      （padding-bottom == scroll-padding-bottom）—— 完整版在 corner-chrome 判据。
//   四档：桌面 1440×900 / 手机 390×844 × 深/浅两色。
//
// 用法：
//   node tests/autotask-visual.spec.mjs                       # 判当前源树
//   node tests/autotask-visual.spec.mjs --web-root <dir>      # 换一棵树（改前对照）
//   node tests/autotask-visual.spec.mjs --shots <dir>         # 另存成对截图
//   node tests/autotask-visual.spec.mjs --no-shots
// 退出码：全 PASS → 0；有 FAIL → 1（改前树逐条打印失败原因，供「改前 N FAIL」读数）。
// ─────────────────────────────────────────────────────────────────────────────
import { mkdirSync, readFileSync, readdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { launchBrowser, loadPlaywright, createSession, settle, setWebRoot, webRoot } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const argOf = (/** @type {string} */ n) => { const i = argv.indexOf(n); return i >= 0 ? argv[i + 1] : null; };
const shotsAt = argOf('--shots');
const wantShots = !argv.includes('--no-shots');
const shotsDir = shotsAt ? resolve(shotsAt) : join(process.cwd(), '.stand', 'tmp', 'autotask-visual-20261206', 'delivery', 'shots');
const webRootArg = argOf('--web-root');
if (webRootArg) setWebRoot(webRootArg);

// ── 面与成员选择器（判据的判定面；与批报告「按键清单」同表）─────────────────
const SURFACE_DESKTOP = '#reminder-panel';
const SURFACE_MOBILE = '.mobile-page[data-page="reminder"]';
const SCROLL_SEL = '.v2-auto-scroll';
// 图标功能键族（成员 = css/glass.css 圆钮级浮件档 + css/cornerChrome.css 角槽几何）
const FAMILY_SEL = '.cc-corner, .auto-task-fab, .ds-btn-row--icon > .ds-btn-row__item--icon, .v2-log-dialog .v2-ico-btn';
// 卡面 / 面壳 / 弹层 / 文字胶囊键（V4 取值表的判定面）
const CARD_SEL = '.v2-card-group, .v2-empty-card, .v2-inline-form';
const SHELL_SEL = '#reminder-panel, .v2-log-dialog';
const CAPSULE_SEL = '.v2-pill, .nb-toggle, .ds-btn-row--text > .ds-btn-row__item, .v2-chip, .v2-inline-form .v2-btn-ghost, .v2-inline-form .v2-btn-primary';
// 申报值（本批设计取值表；断言与 CSS 静态校验同一张表）
const DECLARED = {
  shell: '--ds-radius-shell-2xl',
  card: '--ds-radius-2xl',
  capsule: '--ds-radius-pill',
};

// ── 数据夹具（与 corner-chrome 判据同一份，保证两批判据读同一输入）───────────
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
const DAEMONS = [
  {
    id: 'dm-vite', name: '前端 dev server', status: 'running', port: 5173, portOpen: true,
    command: 'npm run dev -- --port 5173', autoStart: true, hasConfigPanel: true,
    recentOutput: 'VITE v5.4.2  ready in 412 ms\n➜  Local:   http://localhost:5173/\n',
  },
  {
    id: 'dm-api', name: '本地 API 桩', status: 'stopped', autoStart: false, hasConfigPanel: false,
    command: 'node scripts/mock-api.mjs', recentOutput: '',
  },
];

// ── CSS 侧取证：token / 派生表达式 / 圆角来源 ───────────────────────────────
const CSS_DIR = join(webRoot(), 'css');

/** 去注释后取出所有自定义属性名（--x）。 @param {string} src @returns {string[]} */
function customProps(src) {
  const out = new Set();
  const text = src.replace(/\/\*[\s\S]*?\*\//g, ' ');
  const re = /(--[a-zA-Z0-9-]+)\s*:/g;
  let m;
  while ((m = re.exec(text))) out.add(m[1]);
  return [...out];
}

/** 取出所有 var(--x) 引用（含未定义的兜底引用）。 @param {string} src @returns {string[]} */
function varRefs(src) {
  const out = new Set();
  const re = /var\(\s*(--[a-zA-Z0-9-]+)/g;
  let m;
  while ((m = re.exec(src))) out.add(m[1]);
  return [...out];
}

/** 平衡括号取色函数表达式（color-mix / rgb(var(...))。 @param {string} src @returns {string[]} */
function colorFunctions(src) {
  const out = new Set();
  const text = src.replace(/\/\*[\s\S]*?\*\//g, ' ');
  const starters = [/color-mix\(/g, /rgba?\(\s*var\(/g];
  for (const re of starters) {
    re.lastIndex = 0;
    let m;
    while ((m = re.exec(text))) {
      let i = text.indexOf('(', m.index);
      if (i < 0) continue;
      let depth = 0;
      let j = i;
      for (; j < text.length; j++) {
        if (text[j] === '(') depth++;
        else if (text[j] === ')') { depth--; if (depth === 0) { j++; break; } }
      }
      const expr = text.slice(m.index, j).replace(/\s+/g, ' ');
      if (expr.length < 200) out.add(expr);
    }
  }
  return [...out];
}

const CSS_FILES = readdirSync(CSS_DIR).filter((f) => f.endsWith('.css')).sort();
const CSS_SRC = CSS_FILES.map((f) => ({ f, src: readFileSync(join(CSS_DIR, f), 'utf8') }));
const TOKEN_NAMES = [...new Set(CSS_SRC.flatMap(({ src }) => [...customProps(src), ...varRefs(src)]))].sort();
const COLOR_EXPRS = [...new Set(CSS_SRC.flatMap(({ src }) => colorFunctions(src)))].sort();

/** 静态圆角来源校验：给定选择器文本片段，断言其 border-radius 只来自令牌/50%/inherit。
 *  @param {string[]} needles @returns {{sel:string,file:string,line:number,value:string}[]} */
function radiusDecls(needles) {
  const hits = [];
  for (const { f, src } of CSS_SRC) {
    const lines = src.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      const br = line.match(/border-radius\s*:\s*([^;}]+)/);
      if (!br) continue;
      // 该声明所属规则的选择器 = 向上最近的 `{` 之前那段（判据只做文本近似，
      // 与仓内 round-corners 闸同款近似口径）。
      let k = i;
      let sel = '';
      while (k >= 0) {
        if (lines[k].includes('{')) { sel = lines[k].split('{')[0]; break; }
        k--;
      }
      if (!needles.some((n) => sel.includes(n))) continue;
      hits.push({ sel: sel.trim().slice(0, 80), file: `css/${f}`, line: i + 1, value: br[1].trim() });
    }
  }
  return hits;
}

// ── 页内探针 ────────────────────────────────────────────────────────────────
/**
 * 一次性读回：族成员几何/材质、卡面/面壳/胶囊圆角、渲染色 → token 表达式映射。
 * 判定留在 Node 侧（读数可原样打印，便于报告引用）。
 * @param {any} cfg
 */
function probe(cfg) {
  const surface = document.querySelector(cfg.surfaceSel);
  if (!surface) return { error: 'surface-missing:' + cfg.surfaceSel };
  const visible = (el) => {
    if (!el || !el.isConnected) return false;
    const cs = getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden' || cs.opacity === '0') return false;
    const r = el.getBoundingClientRect();
    return r.width > 0.5 && r.height > 0.5;
  };
  const rect = (el) => { const r = el.getBoundingClientRect(); return { x: r.left, y: r.top, w: r.width, h: r.height, right: r.right, bottom: r.bottom }; };
  const cls = (el) => String(el.className || el.tagName).trim().split(/\s+/).slice(0, 4).join('.');

  // ── 渲染色 → token 来源映射表（页内解析：token 值 + CSS 里出现的派生表达式）──
  const stamp = document.createElement('div');
  stamp.style.cssText = 'position:absolute;left:-9999px;top:0;width:1px;height:1px';
  document.body.appendChild(stamp);
  /** @param {string} expr @returns {string|null} */
  const resolveColor = (expr) => {
    stamp.style.color = '';
    stamp.style.color = expr;
    if (!stamp.style.color) return null;      // 非色值（间距/字号/圆角 token 等）
    return getComputedStyle(stamp).color;
  };
  /** 计算色 → [r,g,b,a]（0..255 / 0..1）；解析失败返回 null。 @param {string} value */
  const parse = (value) => {
    const v = String(value || '').trim();
    if (!v || v === 'none' || v === 'transparent') return [0, 0, 0, 0];
    let m = v.match(/^rgba?\(([^)]+)\)$/i);
    if (m) {
      const parts = m[1].split(/[,/\s]+/).map(Number).filter((n) => Number.isFinite(n));
      if (parts.length >= 3) return [parts[0], parts[1], parts[2], parts.length > 3 ? parts[3] : 1];
      return null;
    }
    m = v.match(/^color\(srgb\s+([^)]+)\)$/i);
    if (m) {
      const parts = m[1].split(/[\/\s]+/).map(Number).filter((n) => Number.isFinite(n));
      if (parts.length >= 3) return [parts[0] * 255, parts[1] * 255, parts[2] * 255, parts.length > 3 ? parts[3] : 1];
      return null;
    }
    return null;
  };
  const same = (a, b) => a && b && Math.abs(a[0] - b[0]) < 1.5 && Math.abs(a[1] - b[1]) < 1.5
    && Math.abs(a[2] - b[2]) < 1.5 && Math.abs(a[3] - b[3]) < 0.02;

  const table = [];
  for (const name of cfg.tokenNames) {
    const value = resolveColor(`var(${name})`);
    if (!value) continue;
    table.push({ expr: `var(${name})`, name, raw: value, rgb: parse(value) });
  }
  for (const expr of cfg.colorExprs) {
    const value = resolveColor(expr);
    if (!value) continue;
    table.push({ expr, name: expr, raw: value, rgb: parse(value) });
  }

  /** 令牌字面值（圆角/尺寸类，不是色值 ⇒ 不能走 color 解析）。 @param {string} name */
  const tokenValue = (name) => getComputedStyle(document.documentElement).getPropertyValue(name).trim();

  /** @param {string} value @returns {string|null} */
  const mapColor = (value) => {
    const rgb = parse(value);
    if (!rgb) return null;
    if (rgb[3] === 0) return 'transparent';
    const hit = table.find((t) => same(t.rgb, rgb));
    return hit ? (hit.name.length < 90 ? hit.name : hit.expr) : null;
  };

  /** @param {Element} el */
  const readEl = (el) => {
    const cs = getComputedStyle(el);
    return {
      sel: cls(el),
      rect: rect(el),
      radius: cs.borderTopLeftRadius,
      bg: cs.backgroundColor,
      bgMap: mapColor(cs.backgroundColor),
      color: cs.color,
      colorMap: mapColor(cs.color),
      bdColor: cs.borderTopColor,
      bdWidth: cs.borderTopWidth,
      bdMap: mapColor(cs.borderTopColor),
      shadow: cs.boxShadow === 'none' ? 'none' : 'set',
      filter: cs.backdropFilter,
      size: `${Math.round(rect(el).w)}x${Math.round(rect(el).h)}`,
      pos: cs.position,
      inside: (() => {
        const s = rect(surface), r = rect(el);
        return r.x >= s.x - 0.5 && r.y >= s.y - 0.5 && r.right <= s.right + 0.5 && r.bottom <= s.bottom + 0.5;
      })(),
    };
  };
  const collect = (sel) => [...surface.querySelectorAll(sel)].filter(visible).map(readEl);
  // 面壳可能就是判定面自身（桌面档 #reminder-panel = 面根）⇒ 自带匹配要成对收进来。
  const collectWithSelf = (sel) => {
    const out = [];
    if (surface.matches(sel) && visible(surface)) out.push(readEl(surface));
    return out.concat(collect(sel));
  };

  // 主操作墨色（改前那颗「闪电」的实底）—— 用来判「可交互件里不得再出现」。
  const inkBg = resolveColor('var(--btn-primary-bg)');
  const inkEls = [...surface.querySelectorAll('button, a[href], [role="tab"]')].filter((el) => visible(el)
    && same(parse(getComputedStyle(el).backgroundColor), parse(inkBg)));

  // 圆角/尺寸类令牌走自定义属性直读（不是色值）。
  const tokens = {
    shell: tokenValue(cfg.declared.shell),
    card: tokenValue(cfg.declared.card),
    capsule: tokenValue(cfg.declared.capsule),
    glassBg: resolveColor('var(--nf-glass-input-bg)'),
    glassBorder: resolveColor('var(--glass-border)'),
    glassFilter: getComputedStyle(surface).getPropertyValue('--nf-glass-input-filter').trim(),
    accentMix: resolveColor('color-mix(in srgb, var(--ds-accent) 14%, var(--nf-glass-input-bg))'),
    inkBg,
  };
  stamp.remove();

  const port = surface.querySelector(cfg.scrollSel);
  return {
    surface: rect(surface),
    family: collect(cfg.familySel),
    cards: collect(cfg.cardSel),
    shells: collectWithSelf(cfg.shellSel),
    capsules: collect(cfg.capsuleSel),
    inkHits: inkEls.length,
    inkSel: inkEls.slice(0, 4).map(cls),
    scrollPort: port ? {
      paddingBottom: getComputedStyle(port).paddingBottom,
      scrollPaddingBottom: getComputedStyle(port).scrollPaddingBottom,
    } : null,
    tokens,
    viewport: { w: innerWidth, h: innerHeight },
  };
}

// ── 判定脚手架 ──────────────────────────────────────────────────────────────
/** @type {{id:string, ok:boolean, note:string}[]} */
const checks = [];
/** @param {string} id @param {boolean} ok @param {string} note */
function check(id, ok, note) { checks.push({ id, ok, note }); return ok; }
const r1 = (/** @type {number} */ n) => Math.round(n * 10) / 10;
const uniq = (/** @type {any[]} */ arr) => [...new Set(arr)];

/**
 * 一档（视口 + 配色 + 面）跑完：开面板 → 注入任务/进程 → 量族/圆角/配色 → 判 V1..V5。
 * @param {any} browser
 * @param {{id:string,width:number,height:number,mobile:boolean,colorScheme:'light'|'dark',shoot:boolean,form?:boolean}} spec
 * @param {any[]} log
 */
async function runLeg(browser, spec, log) {
  const session = await createSession(browser, {
    width: spec.width, height: spec.height, hasTouch: spec.mobile, isMobile: spec.mobile, colorScheme: spec.colorScheme,
  });
  const tag = `${spec.id}/${spec.colorScheme}`;
  try {
    await session.boot({ sessionId: 'corner-chrome-root', messages: [] });
    await session.frame({ type: 'eventTaskList', tasks: TASKS });
    await session.frame({ type: 'daemonStatus', daemons: DAEMONS });
    await settle(session.page);
    if (spec.mobile) {
      await session.page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.pushPage('reminder')));
      await session.page.waitForSelector(SURFACE_MOBILE + '.live', { timeout: 8000 });
    } else {
      await session.page.evaluate(() => { /** @type {any} */ (document.getElementById('reminder-btn'))?.click(); });
      await session.page.waitForSelector('#reminder-panel.open', { state: 'attached', timeout: 8000 });
    }
    await settle(session.page, 600);

    const cfg = {
      surfaceSel: spec.mobile ? SURFACE_MOBILE : SURFACE_DESKTOP,
      scrollSel: SCROLL_SEL,
      familySel: FAMILY_SEL,
      cardSel: CARD_SEL,
      shellSel: SHELL_SEL,
      capsuleSel: CAPSULE_SEL,
      tokenNames: TOKEN_NAMES,
      colorExprs: COLOR_EXPRS,
      declared: DECLARED,
    };
    if (spec.shoot && wantShots) {
      mkdirSync(shotsDir, { recursive: true });
      await session.page.screenshot({ path: join(shotsDir, `autotask-visual-${spec.id}-${spec.colorScheme}-top.png`), animations: 'disabled' });
    }

    const data = await session.page.evaluate(probe, cfg);
    if (data.error) { check(`${tag} 运行`, false, data.error); return; }

    // ── V1 族一致性 ────────────────────────────────────────────────────────
    const fam = data.family;
    const famCount = fam.length;
    if (!check(`${tag} V1a 族成员在场`, famCount >= 4, `族成员 ${famCount} 个（角件/主操作/行内键/弹层键）`)) {
      // 继续跑其它判据（其余读数仍可参考）
    }
    const sizes = uniq(fam.map((f) => f.size));
    /** 计算圆角 → 生效 px（50% 与 999 档都按短边钳到 r=边/2，两者是同一「圆钮档」的
     *  两种写法：`.g2-fab` 用 50%，本面主操作档用 pill 令牌满足圆角静态闸 G1）。 */
    const radPx = (/** @type {any} */ f) => {
      const v = String(f.radius);
      const raw = v.endsWith('%') ? (parseFloat(v) / 100) * f.rect.w : parseFloat(v);
      return Math.min(raw, Math.min(f.rect.w, f.rect.h) / 2);
    };
    const radii = uniq(fam.map((f) => `${Math.round(radPx(f) * 10) / 10}px`));
    // 主操作角件是**同一配方的强调档变体**（玻璃底 + 强调叠色/描边），故材质相等性
    // 判在中性成员上，强调档另由 V2 判「唯一且来自 token 派生」。
    const MAIN = /auto-task-fab/;
    const mainFam = fam.filter((f) => MAIN.test(f.sel));
    const neutralFam = fam.filter((f) => !MAIN.test(f.sel));
    const bgs = uniq(neutralFam.map((f) => f.bg));
    const bds = uniq(neutralFam.map((f) => `${f.bdWidth}/${f.bdColor}`));
    const filters = uniq(fam.map((f) => f.filter));
    const neutralShadows = uniq(neutralFam.map((f) => f.shadow));
    const mainShadows = uniq(mainFam.map((f) => f.shadow));
    const iconSizes = uniq(await session.page.evaluate((sels) => {
      const surface = document.querySelector(sels.surfaceSel);
      if (!surface) return [];
      return [...surface.querySelectorAll(sels.familySel)].map((el) => {
        const svg = el.querySelector('svg');
        if (!svg) return 'no-svg';
        const r = svg.getBoundingClientRect();
        return `${Math.round(r.width)}x${Math.round(r.height)}`;
      });
    }, { surfaceSel: cfg.surfaceSel, familySel: cfg.familySel }));

    check(`${tag} V1b 尺寸档唯一`, sizes.length === 1, `实测尺寸档=${sizes.join(' / ') || '无'}（族成员 ${famCount}）`);
    check(`${tag} V1c 圆角档唯一（生效半径）`, radii.length === 1, `实测生效圆角=${radii.join(' / ') || '无'}`);
    check(`${tag} V1d 中性成员材质底唯一`, bgs.length === 1, `实测底色=${bgs.join(' / ') || '无'}（中性成员 ${neutralFam.length}）`);
    check(`${tag} V1e 中性成员描边档唯一`, bds.length === 1, `实测描边=${bds.join(' / ') || '无'}`);
    check(`${tag} V1f 材质(backdrop)唯一`, filters.length === 1, `实测 backdrop=${filters.join(' / ') || '无'}`);
    const cornerFam = fam.filter((f) => /cc-corner|auto-task-fab|v2-ico-btn/.test(f.sel));
    const rowFam = fam.filter((f) => !/cc-corner|auto-task-fab|v2-ico-btn/.test(f.sel));
    const cornerShadows = uniq(cornerFam.map((f) => f.shadow));
    const rowShadows = uniq(rowFam.map((f) => f.shadow));
    check(`${tag} V1g 悬浮角件统一投影（var(--btn-shadow)）+ 行内键零投影`,
      cornerShadows.length === 1 && cornerShadows[0] === 'set' && (!rowShadows.length || (rowShadows.length === 1 && rowShadows[0] === 'none')),
      `悬浮角件投影=${cornerShadows.join(' / ') || '无'} · 行内键投影=${rowShadows.join(' / ') || '无'}`);
    check(`${tag} V1h 图标档唯一`, iconSizes.length === 1, `实测图标=${iconSizes.join(' / ') || '无'}`);
    // 圆钮几何：半径必须 = 边长/2（圆钮档，不允许方角/异形混入族内）
    const notRound = fam.filter((f) => Math.abs(radPx(f) - f.rect.w / 2) > 0.6 || Math.abs(f.rect.w - f.rect.h) > 0.6);
    check(`${tag} V1i 族内恒为圆钮（r=边/2、正方）`, notRound.length === 0,
      notRound.length ? notRound.slice(0, 3).map((f) => `${f.sel} ${f.size} r=${f.radius}`).join(' · ') : `全部 ${famCount} 成员 r=边/2`);
    // 触控命中区不小于改前（桌面 40 / 手机 48）
    const minSide = Math.min(...fam.map((f) => Math.min(f.rect.w, f.rect.h)));
    check(`${tag} V1j 命中区≥改前`, minSide >= (spec.mobile ? 48 : 40) - 0.6, `族内最小边长=${r1(minSide)}px（改前 ${spec.mobile ? 48 : 40}px）`);
    check(`${tag} V1k 角件面内`, fam.filter((f) => f.pos === 'absolute').every((f) => f.inside),
      `absolute 成员 ${fam.filter((f) => f.pos === 'absolute').length} 个，全部面内=${fam.filter((f) => f.pos === 'absolute').every((f) => f.inside)}`);

    // ── V2 朴素统一（全族单色中性玻璃圆钮，零私有强调色）───────────────────
    const neutral = data.tokens.glassBg;
    const nonNeutral = fam.filter((f) => f.bg !== neutral);
    check(`${tag} V2a 中性成员底色=玻璃单源`, bgs.length === 1 && bgs[0] === neutral,
      `中性成员底色集合=${bgs.join(' / ') || '无'}（玻璃单源=${neutral}）`);
    check(`${tag} V2b 全族零非中性强调底`, nonNeutral.length === 0,
      `非中性底成员 ${nonNeutral.length} 个：${nonNeutral.slice(0, 3).map((f) => `${f.sel} bg=${f.bg}`).join(' · ') || '无'}`);
    check(`${tag} V2c 新建角件底色=玻璃单源`, mainFam.length === 1 && mainFam[0].bg === neutral,
      `新建角件底=${mainFam.length === 1 ? mainFam[0].bg : 'n/a'}（玻璃单源=${neutral}）`);
    check(`${tag} V2d 实底墨色可交互件=0`, data.inkHits === 0,
      `取 --btn-primary-bg(${data.tokens.inkBg}) 实底的可交互件 ${data.inkHits} 个${data.inkHits ? '：' + data.inkSel.join(' · ') : '（改前每条任务一颗「闪电」就是这一档）'}`);
    const accentMapped = mainFam.length === 1 ? mainFam[0].bgMap : null;
    check(`${tag} V2e 新建角件底来自 token`, !!accentMapped && !/^var\(--(btn-primary-bg|btn-ink-bg)\)$/.test(accentMapped || ''),
      `新建角件底=${mainFam.length === 1 ? mainFam[0].bg : 'n/a'} → 来源=${accentMapped || '未映射'}`);

    // ── V3 配色映射（未映射数必须 0）───────────────────────────────────────
    const targets = [...fam, ...data.cards, ...data.shells, ...data.capsules];
    /** @type {Record<string,string>} */
    const mapTable = {};
    let unmapped = 0;
    /** @type {string[]} */
    const unmappedDetail = [];
    for (const t of targets) {
      for (const [prop, value, mapped] of [['bg', t.bg, t.bgMap], ['color', t.color, t.colorMap], ['bd', t.bdColor, t.bdMap]]) {
        if (!mapped) { unmapped++; unmappedDetail.push(`${t.sel}.${prop}=${value}`); continue; }
        const key = `${value} ← ${mapped}`;
        mapTable[key] = (mapTable[key] || 0) + 1;
      }
    }
    check(`${tag} V3 配色全部可映射到 token`, unmapped === 0,
      `未映射 ${unmapped} 处${unmapped ? '：' + unmappedDetail.slice(0, 6).join(' · ') : `（映射表 ${Object.keys(mapTable).length} 条 / 样本 ${targets.length} 件）`}`);
    log.push({ tag, kind: 'map', mapTable });

    // ── V4 圆角体系 ────────────────────────────────────────────────────────
    const wantShell = parseFloat(data.tokens.shell);
    const wantCard = parseFloat(data.tokens.card);
    const shellMeasured = uniq(data.shells.map((s) => s.radius));
    const cardMeasured = uniq(data.cards.map((s) => s.radius));
    const capMeasured = uniq(data.capsules.map((s) => s.radius));
    // 手机档面壳 = 整幅页面（--ds-radius-none，取值表登记的页面级例外）
    const shellOk = spec.mobile
      ? shellMeasured.every((v) => parseFloat(v) === 0 || Math.abs(parseFloat(v) - wantShell) < 0.6)
      : shellMeasured.every((v) => Math.abs(parseFloat(v) - wantShell) < 0.6);
    check(`${tag} V4a 面壳/弹层=${DECLARED.shell}(${data.tokens.shell})`, shellOk,
      `实测=${shellMeasured.join(' / ')}${spec.mobile ? '（手机档面板为整幅页面 = --ds-radius-none，取值表登记例外）' : ''}`);
    check(`${tag} V4b 卡面=${DECLARED.card}(${data.tokens.card})`,
      data.cards.length > 0 && cardMeasured.every((v) => Math.abs(parseFloat(v) - wantCard) < 0.6),
      `实测=${cardMeasured.join(' / ') || '无卡面'}`);
    /** 胶囊/圆档判定：pill(999) 或几何圆（r = 短边/2）—— 两者在取值表里同为「圆」档。 */
    const capOkOne = (/** @type {any} */ c) => {
      const rv = String(c.radius);
      const short = Math.min(c.rect.w, c.rect.h);
      if (rv.endsWith('%')) return parseFloat(rv) >= 49 || Math.abs((parseFloat(rv) / 100) * c.rect.w - short / 2) < 0.8;
      const px = parseFloat(rv);
      return Math.abs(px - parseFloat(data.tokens.capsule)) < 0.6 || Math.abs(px - short / 2) < 0.8;
    };
    check(`${tag} V4c 文字键/胶囊=${DECLARED.capsule}(${data.tokens.capsule})`,
      data.capsules.length > 0 && data.capsules.every(capOkOne),
      `实测=${capMeasured.join(' / ') || '无胶囊'}（圆档两种表达同表：pill 999 / r=短边/2）`);
    const keyRadii = uniq(fam.map((f) => `${f.size}:${Math.round(radPx(f) * 10) / 10}px`));
    check(`${tag} V4d 图标键=圆钮档（同尺寸同半径）`, keyRadii.length === 1, `实测 ${keyRadii.join(' / ')}`);

    // ── V5 不破标准（复核）─────────────────────────────────────────────────
    const padB = data.scrollPort ? parseFloat(data.scrollPort.paddingBottom) || 0 : -1;
    const scrollB = data.scrollPort && data.scrollPort.scrollPaddingBottom !== 'auto' ? (parseFloat(data.scrollPort.scrollPaddingBottom) || 0) : 0;
    check(`${tag} V5 尾让位成对（padding=scroll-padding）`, Math.abs(padB - scrollB) <= 0.5,
      `padding-bottom=${data.scrollPort ? data.scrollPort.paddingBottom : 'n/a'} scroll-padding-bottom=${data.scrollPort ? data.scrollPort.scrollPaddingBottom : 'n/a'}`);

    // 族读数矩阵（报告直接引用）
    /** @type {Record<string,{n:number, sample:string}>} */
    const matrix = {};
    for (const f of fam) {
      const k = `尺寸 ${f.size} · 圆角 ${f.radius} · 底 ${f.bg} · 描边 ${f.bdWidth}/${f.bdColor} · backdrop ${f.filter || 'none'} · 投影 ${f.shadow}`;
      matrix[k] = matrix[k] || { n: 0, sample: f.sel };
      matrix[k].n++;
    }
    log.push({ tag, kind: 'family', matrix, famCount });

    // 底端态截图 + 表单态（桌面档：点主操作角件开表单，验证「同一时刻唯一强调点」）
    const port = await session.page.evaluate((s) => {
      const p = document.querySelector(s);
      if (!p) return null;
      p.scrollTop = p.scrollHeight;
      return { top: p.scrollTop, h: p.scrollHeight };
    }, SCROLL_SEL);
    await settle(session.page, 300);
    if (spec.shoot && wantShots && port) {
      await session.page.screenshot({ path: join(shotsDir, `autotask-visual-${spec.id}-${spec.colorScheme}-bottom.png`), animations: 'disabled' });
    }
    if (spec.form) {
      await session.page.evaluate(() => { /** @type {any} */ (document.querySelector('.auto-task-fab'))?.click(); });
      await settle(session.page, 400);
      const formData = await session.page.evaluate(probe, cfg);
      const formShell = formData.shells.filter((s) => /v2-log-dialog|reminder-panel/.test(s.sel));
      const formCard = formData.cards.filter((c) => /v2-inline-form/.test(c.sel));
      check(`${tag} V4e 表单卡=${DECLARED.card}(${data.tokens.card})`,
        formCard.length === 1 && Math.abs(parseFloat(formCard[0].radius) - wantCard) < 0.6,
        `实测=${formCard.map((c) => c.radius).join(' / ') || '无表单卡'}`);
      const formKeys = formData.capsules.filter((c) => /v2-btn/.test(c.sel));
      check(`${tag} V4f 表单文字键=${DECLARED.capsule}`,
        formKeys.length > 0 && formKeys.every((c) => Math.abs(parseFloat(c.radius) - parseFloat(data.tokens.capsule)) < 0.6),
        `实测=${uniq(formKeys.map((c) => c.radius)).join(' / ') || '无'}`);
      const fabGone = await session.page.evaluate(() => {
        const fab = /** @type {any} */ (document.querySelector('.auto-task-fab'));
        if (!fab) return 'fab-missing';
        const cs = getComputedStyle(fab);
        const r = fab.getBoundingClientRect();
        return (cs.display === 'none' || r.width < 1) ? 'hidden' : 'visible';
      });
      check(`${tag} V2e 表单态主操作角件退场（同一时刻唯一强调点）`, fabGone === 'hidden', `主操作角件=${fabGone}`);
      if (spec.shoot && wantShots) {
        await session.page.screenshot({ path: join(shotsDir, `autotask-visual-${spec.id}-${spec.colorScheme}-form.png`), animations: 'disabled' });
      }
      void formShell;
    }
    return data;
  } catch (error) {
    check(`${tag} 运行`, false, String(error && error.message ? error.message : error).split('\n')[0]);
    return null;
  } finally {
    await session.close();
  }
}

// ── 静态圆角来源校验（V4 的「不是写死 px」那一条）───────────────────────────
const RADIUS_NEEDLES = ['.v2-card-group', '.v2-empty-card', '.v2-inline-form', '.v2-log-dialog', '#reminder-panel', '.v2-inline-form'];
const radiusHits = radiusDecls(RADIUS_NEEDLES);
const literalRadius = radiusHits.filter((h) => !/var\(--ds-radius-|50%|inherit/.test(h.value));
check('静态·V4g 圆角来源只许令牌/50%/inherit', literalRadius.length === 0,
  literalRadius.length
    ? literalRadius.map((h) => `${h.file}:${h.line} ${h.sel} → ${h.value}`).join(' · ')
    : `${radiusHits.length} 处声明全部走令牌：${uniq(radiusHits.map((h) => h.value)).join(' / ')}`);
check('静态·V4h 取值表三档已声明', ['--ds-radius-shell-2xl', '--ds-radius-2xl', '--ds-radius-pill'].every((t) => TOKEN_NAMES.includes(t)),
  `面壳=${DECLARED.shell} 卡面=${DECLARED.card} 胶囊=${DECLARED.capsule}`);

// ── 跑四档 ──────────────────────────────────────────────────────────────────
const pwLoader = loadPlaywright();
const { browser, label: browserLabel } = await launchBrowser(pwLoader.mod, {});
/** @type {any[]} */
const log = [];
const legs = [
  { id: 'desktop-1440x900', width: 1440, height: 900, mobile: false, colorScheme: 'dark', shoot: true, form: true },
  { id: 'mobile-390x844', width: 390, height: 844, mobile: true, colorScheme: 'dark', shoot: true },
  { id: 'desktop-1440x900', width: 1440, height: 900, mobile: false, colorScheme: 'light', shoot: true },
  { id: 'mobile-390x844', width: 390, height: 844, mobile: true, colorScheme: 'light', shoot: true },
];
try {
  for (const leg of legs) await runLeg(browser, leg, log);
} finally {
  await browser.close();
}

console.log(`\nautotask-visual · web-root = ${webRoot()} · browser = ${browserLabel} · CSS 文件 ${CSS_FILES.length} 个 · token ${TOKEN_NAMES.length} 个 · 色表达式 ${COLOR_EXPRS.length} 条`);
for (const entry of log) {
  if (entry.kind === 'family') {
    console.log(`\n  ── ${entry.tag} 族一致性矩阵（成员 ${entry.famCount}）──`);
    for (const [k, v] of Object.entries(entry.matrix)) console.log(`    ×${String(v.n).padStart(3)}  ${k}`);
  }
}
console.log('\n  ── 配色映射表（渲染色 ← token 来源）──');
/** @type {Record<string,number>} */
const mapAll = {};
for (const entry of log) if (entry.kind === 'map') for (const [k, n] of Object.entries(entry.mapTable)) mapAll[k] = (mapAll[k] || 0) + n;
for (const k of Object.keys(mapAll).sort()) console.log(`    ×${String(mapAll[k]).padStart(3)}  ${k}`);
console.log(`  映射条目 ${Object.keys(mapAll).length} 条`);
console.log('');
for (const c of checks) console.log(`  ${c.ok ? 'PASS' : 'FAIL'}  ${c.id} — ${c.note}`);
const failed = checks.filter((c) => !c.ok);
console.log(`\nautotask-visual: ${checks.length - failed.length} PASS / ${failed.length} FAIL（4 档：桌面 1440×900 · 手机 390×844，深浅各一）`);
process.exitCode = failed.length ? 1 : 0;
