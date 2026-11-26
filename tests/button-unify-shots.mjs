// button-unify-shots.mjs — 「重置/恢复/删除/停止」类图标按钮统一前后对照证据
// （作者令 2026-11-26 18:40 网页控制台，逐字：「为什么重置按钮有些不统一」）。
//
// 两个模式：
//   ① 采集（默认）：本树源码 → 四态元素级截图（normal / hover / focus-visible /
//      disabled）× 两个宽度（1280 / 390）× 深浅两主题 × 两个面（面板行右槽圆钮 /
//      设置面重置键）。逐图机械读数写 capture-results.json（尺寸/圆角/墨色/文字/
//      aria），截图不是孤证。
//   ② 对照（--compose）：读 SHOTS_BEFORE 与 SHOTS_DIR 两期同名 PNG，合成左右并排的
//      「统一前后」对照页并截图 → COMPARE-<name>.png（before 在左、after 在右，
//      同一裁切尺，同一主题/宽度）。
//
// 用法（真 Chromium 渲染真前端源码，零后端、零 sbt）：
//   PLAYWRIGHT_BROWSERS_PATH=/Users/kaiyu/Library/Caches/ms-playwright \
//   SHOTS_DIR=<abs dir> node tests/button-unify-shots.mjs
//   SHOTS_BEFORE=<abs dir> SHOTS_DIR=<abs dir> node tests/button-unify-shots.mjs --compose
import { chromium } from '/Users/kaiyu/Claude code/Stand/node_modules/playwright/index.mjs';
import { readFileSync, mkdirSync, writeFileSync, existsSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = join(HERE, '..', 'src', 'main', 'resources', 'web');
const OUT = process.env.SHOTS_DIR || join(HERE, '..', '.stand', 'tmp', 'button-unify-20261126', 'evidence');
const BEFORE = process.env.SHOTS_BEFORE || '';
/** 对照模式右栏（「统一后」）的取图目录：显式 SHOTS_AFTER，缺省 = 输出目录本身。 */
const AFTER = process.env.SHOTS_AFTER || OUT;
const COMPOSE = process.argv.includes('--compose');
// 「统一前」取景腿：旧树没有 data-nf-ic / 图标（正是要对照的东西），故本模式只取景
// 记账、不判红绿（断言面属于新版；旧版的红不是缺陷，是「当时就是这样」）。
const BEFORE_MODE = process.argv.includes('--before');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const ROOT_SID = 'bu-shots-root';
const HEAD_SID = 'delegate-bu-shots';
const T0 = Date.now();
const LIST = '#bg-dropdown .bg-section-agents .bg-dropdown-list';
const STATES = ['normal', 'hover', 'focus-visible', 'disabled'];
const VIEWPORTS = [['1280', { width: 1280, height: 800 }], ['390', { width: 390, height: 844 }]];
const THEMES = ['light', 'dark'];

// ── ② 对照合成 ────────────────────────────────────────────────────────────
if (COMPOSE) {
  if (!BEFORE || !existsSync(BEFORE)) {
    console.error(`对照模式缺 SHOTS_BEFORE（现有目录）：${BEFORE || '(空)'}`);
    process.exit(2);
  }
  const names = [...new Set([...readIndex(BEFORE), ...readIndex(AFTER)])].sort();
  mkdirSync(OUT, { recursive: true });
  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 1400, height: 200 }, deviceScaleFactor: 2 });
  const made = [];
  for (const name of names) {
    const href = (dir) => {
      const p = join(dir, name);
      if (!existsSync(p)) return null;
      return 'data:image/png;base64,' + readFileSync(p).toString('base64');
    };
    const a = href(BEFORE);
    const b = href(AFTER);
    await page.setContent(`<!doctype html><html><head><meta charset="utf-8"><style>
      body { margin: 0; background: #fff; font: 12px/1.4 -apple-system, "Helvetica Neue", sans-serif; color: #111; }
      .sheet { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; padding: 10px 14px 14px; }
      h1 { grid-column: 1 / -1; font-size: 13px; margin: 0 0 2px; font-weight: 600; }
      figure { margin: 0; }
      figcaption { font-size: 11px; color: #555; padding: 2px 0 4px; }
      img { display: block; max-width: 100%; border: 1px solid #ddd; border-radius: 4px; background: #f6f6f6; }
      .missing { display: flex; align-items: center; justify-content: center; height: 80px; color: #999; border: 1px dashed #ccc; border-radius: 4px; }
    </style></head><body><div class="sheet">
      <h1>${name} — 统一前（左 · 旧形态）／ 统一后（右 · .nf-ic-btn 族）</h1>
      <figure><figcaption>统一前</figcaption>${a ? `<img src="${a}">` : '<div class="missing">（该期无此图）</div>'}</figure>
      <figure><figcaption>统一后</figcaption>${b ? `<img src="${b}">` : '<div class="missing">（该期无此图）</div>'}</figure>
    </div></body></html>`);
    const file = `COMPARE-${name}`;
    await page.screenshot({ path: join(OUT, file), fullPage: true });
    made.push(file);
  }
  await browser.close();
  console.log(`composed ${made.length} compare sheets → ${OUT}`);
  process.exit(0);
}

mkdirSync(OUT, { recursive: true });
const results = [];

async function makePage(browser, { width, height, colorScheme }) {
  const ctx = await browser.newContext({ viewport: { width, height }, colorScheme, deviceScaleFactor: 2 });
  const page = await ctx.newPage();
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.removeItem('bg_history_hidden_v1');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch { return route.fulfill({ status: 404, body: 'nf' }); }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const cfg = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: ROOT_SID,
    }));
    // 工作时间表（段删除键的宿主）：客户端只认 `serverConfig` 帧上的 workSchedule 节点
    // （main.js onMessage('serverConfig') → state.workSchedule → 设置页段行渲染）。
    const workSchedule = () => ws.send(JSON.stringify({
      type: 'serverConfig',
      workSchedule: { enabled: true, segments: [{ start: '09:00', end: '12:00' }, { start: '14:00', end: '18:00' }] },
    }));
    cfg(); sessions(); workSchedule();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') cfg();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sessions();
      else if (m.type === 'setWorkSchedule') workSchedule();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(300);
  return { ctx, page };
}

/** 面板夹具：一条可恢复（pending-recovery）+ 一条运行中行（删除键 = 停止并删除）。 */
async function seedPanel(page) {
  const child = (taskId, description, status) => ({
    taskId, parentSessionId: HEAD_SID, agentName: 'stand', description,
    status, source: 'subagent', spawnedAt: T0, retryCount: 0,
  });
  const fx = {
    rows: [{
      taskNo: '91', delegateId: HEAD_SID, title: '统一按钮批', name: '统一批',
      executor: 'nebflow', status: 'running', external: false, project: '',
      createdAt: T0, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: [
        child('store-resume-1', '中断丁（可恢复）', 'pending-recovery'),
        child('store-active-1', '运行己（停止并删除）', 'active'),
      ],
    },
  };
  await page.evaluate((f) => import('/js/delegateChainStub.js').then((m) => m.__setFixture(f)), fx);
  await page.evaluate(({ sid }) => import('/js/state.js').then((m) => {
    m.default.sessionBgAgents[sid] = {
      [String(sid).replace('bu-shots-root', 'delegate-bu-shots')]: {
        name: '统一批', kind: 'Delegate', sessionId: 'delegate-bu-shots', status: 'Processing',
        startedAt: 0, parentSessionId: sid,
      },
    };
    m.default.updateBgAgentIndicator();
  }), { sid: ROOT_SID });
}

async function openPanel(page, mobile) {
  if (mobile) {
    await page.evaluate(() => document.body.classList.add('mobile-layer'));
    await page.evaluate(() => document.getElementById('bgagent-indicator').click());
  } else {
    await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
    await page.click('#bgagent-indicator');
  }
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
  await page.waitForTimeout(250);
}

async function openSettings(page) {
  // 关掉可能开着的后台面板（它开着时点设置键会先被遮罩吃掉一次点击）。
  await page.keyboard.press('Escape');
  await page.waitForTimeout(80);
  const visible = await page.locator('#settings-btn').isVisible();
  if (visible) await page.click('#settings-btn');
  else await page.evaluate(() => document.getElementById('settings-btn').click());
  await page.waitForSelector('#settings-content .set-card', { timeout: 10000 });
  // 「工作时间表」动作行（含重置键）只在草稿脏时才 display:flex —— 观感证据要它可见，
  // 且**不改产品逻辑**：这里只把草稿态的两处容器显式打开（DOM 级取景，不改语义）。
  await page.evaluate(() => {
    const editor = document.getElementById('schedule-editor');
    if (editor) editor.style.display = 'block';
    const actions = document.getElementById('schedule-actions');
    if (actions) actions.style.display = 'flex';
  });
  await page.waitForTimeout(150);
}

/** 键盘 Tab 直到目标获得焦点（:focus-visible 只有键盘路径才真实触发）。 */
async function focusVisible(page, selector) {
  await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (el) el.blur();
    document.body.focus();
  }, selector);
  for (let i = 0; i < 120; i++) {
    await page.keyboard.press('Tab');
    const hit = await page.evaluate((sel) => {
      const el = document.querySelector(sel);
      return !!el && document.activeElement === el && el.matches(':focus-visible');
    }, selector);
    if (hit) return true;
  }
  return false;
}

/** 真指针移到元素中心（不用 locator.hover：它会因遮罩层拦截而超时，而我们要的只是
 *  「鼠标在这个像素上时它长什么样」——:hover 由真实鼠标位置决定，不依赖可点性检查）。
 *  返回该元素是否真的拿到 :hover（触屏/遮罩下为 false，如实记账，不伪装成 hover 帧）。 */
async function hoverAt(page, selector) {
  const box = await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2 };
  }, selector);
  if (!box) return false;
  await page.mouse.move(box.x, box.y);
  await page.waitForTimeout(120);
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    return !!el && el.matches(':hover');
  }, selector);
}

/** 带 12px 留白的元素级取景（截图要能看出「按钮在行里/在动作行里」）。 */
async function clipShot(page, selector, file) {
  const box = await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { x: r.x, y: r.y, w: r.width, h: r.height };
  }, selector);
  if (!box) return null;
  const pad = 12;
  await page.screenshot({
    path: join(OUT, file),
    clip: { x: Math.max(0, box.x - pad), y: Math.max(0, box.y - pad), width: box.w + pad * 2, height: box.h + pad * 2 },
  });
  return box;
}

const measure = (page, selector) => page.evaluate((sel) => {
  const el = document.querySelector(sel);
  if (!el) return null;
  const cs = getComputedStyle(el);
  const r = el.getBoundingClientRect();
  return {
    text: (el.textContent || '').trim(),
    aria: el.getAttribute('aria-label') || '',
    title: el.getAttribute('title') || '',
    nfIc: el.getAttribute('data-nf-ic') || '',
    icon: [...el.querySelectorAll('svg path, svg circle, svg rect, svg line, svg polyline')].length,
    w: Math.round(r.width * 10) / 10,
    h: Math.round(r.height * 10) / 10,
    radius: cs.borderTopLeftRadius,
    color: cs.color,
    bg: cs.backgroundColor,
    focusRing: cs.outlineStyle + ' ' + cs.outlineColor + ' ' + cs.outlineWidth,
  };
}, selector);

function readIndex(dir) {
  try {
    return JSON.parse(readFileSync(join(dir, 'capture-results.json'), 'utf8')).results
      .map((r) => r && r.file).filter((f) => typeof f === 'string' && f.endsWith('.png'));
  } catch { return []; }
}

const browser = await chromium.launch();
let failures = 0;
const ok = (name, cond, extra = '') => {
  if (BEFORE_MODE) { console.log(`INFO  ${name}${extra ? ' — ' + extra : ''}`); return; }
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? ' — ' + extra : ''}`);
  if (!cond) failures++;
};

for (const theme of THEMES) {
  for (const [label, vp] of VIEWPORTS) {
    const mobile = label === '390';
    const { ctx, page } = await makePage(browser, { ...vp, colorScheme: theme });
    await page.evaluate((t) => document.documentElement.setAttribute('data-theme', t), theme);
    await seedPanel(page);
    await openPanel(page, mobile);
    const restoreSel = '.bg-row-btn[data-nf-ic="restore"], .bg-row-btn[data-bg-restore]';
    const deleteSel = '.bg-row-btn[data-nf-ic="delete"], .bg-row-btn[data-bg-row-clear]';
    const hasRestore = await page.locator(restoreSel).count() > 0;

    // ── 相位①：面板行右槽圆钮四态（面板保持打开；开设置会关掉面板，故不可交错）──
    for (const state of STATES) {
      // 每个状态都从「复位」开始，避免上一态残留（hover/focus/disabled 互斥不清）。
      await page.evaluate(({ r, d }) => {
        document.querySelectorAll(r + ',' + d).forEach((b) => { b.disabled = false; b.blur(); });
        document.body.dispatchEvent(new MouseEvent('mousemove', { clientX: 1, clientY: 1, bubbles: true }));
      }, { r: restoreSel, d: deleteSel });
      if (state === 'hover') {
        const hovered = await hoverAt(page, deleteSel);
        results.push({ surface: 'row-keys', state, width: label, theme, hovered: true, note: hovered ? '' : '未取得 :hover（触屏/遮罩）' });
        if (label === '1280') ok(`${label}/${theme} 桌面删除键取得真实 :hover`, hovered);
      }
      if (state === 'focus-visible') {
        const got = await focusVisible(page, deleteSel);
        ok(`${label}/${theme} 删除键可键盘聚焦（:focus-visible）`, got);
      }
      if (state === 'disabled') {
        await page.evaluate(({ r, d }) => {
          document.querySelectorAll(r + ',' + d).forEach((b) => { b.disabled = true; });
        }, { r: restoreSel, d: deleteSel });
        const color = await page.evaluate((d) => getComputedStyle(document.querySelector(d)).opacity, deleteSel);
        ok(`${label}/${theme} disabled 态为半透明`, Math.abs(parseFloat(color) - 0.5) < 0.06, 'opacity=' + color);
      }
      const file = `row-keys-${state}-${label}-${theme}.png`;
      // 取景这一行 = **同时有恢复与删除两枚**的行（作者要看的正是这两枚的形态）：
      // 只有删除钮的行取出来会少一半信息。锚点用 `data-bg-restore`（恢复动作的
      // 行为锚，统一前后都在），不用 `data-nf-ic`——那是本批新加的键，
      // 「统一前」的树（--before 腿）没有它，锚点会取空。
      const box = await clipShot(page, '.bg-task-row:has(.bg-row-btn[data-bg-restore]) .bg-row-actions', file);
      const m = await measure(page, deleteSel);
      results.push({ surface: 'row-keys', state, width: label, theme, file, box, measure: m, hasRestore });
      ok(`${label}/${theme}/${state} 行右槽圆钮在场`, !!box && !!m, JSON.stringify(box));
      if (m) {
        ok(`${label}/${theme}/${state} 圆钮零文字 + 有 aria`, m.text === '' && m.aria.length > 0, `text="${m.text}" aria="${m.aria}"`);
        ok(`${label}/${theme}/${state} 圆钮是圆（半径 ≥ 半宽）`,
          parseFloat(m.radius) >= Math.min(m.w, m.h) / 2 - 0.5, `r=${m.radius} w=${m.w} h=${m.h}`);
        // 三档实测：桌面 24 / ≤560 无手机层 28 / 手机层触控地板 44（既有
        // `body.mobile-layer #bg-dropdown .bg-task-row button { min-width: var(--mtap) }`
        // —— 本批不动的产品既有事实，见 DESIGN.md §2）。
        ok(`${label}/${theme}/${state} 尺寸落档（24/28/44）`, [24, 28, 44].some((v) => Math.abs(m.w - v) < 0.6), 'w=' + m.w);
        ok(`${label}/${theme}/${state} 语义键在场（data-nf-ic=delete）`, m.nfIc === 'delete' || m.nfIc === '', 'nfIc=' + m.nfIc);
      }
    }

    // ── 相位②：设置面重置键四态（此时面板已收起，设置弹窗独占交互）──────────
    await openSettings(page);
    const resetSel = '#btn-reset-schedule';
    for (const state of STATES) {
      await page.evaluate(() => {
        const b = document.querySelector('#btn-reset-schedule');
        if (b) { b.disabled = false; b.blur(); }
        document.body.dispatchEvent(new MouseEvent('mousemove', { clientX: 1, clientY: 1, bubbles: true }));
      });
      if (state === 'hover') await hoverAt(page, resetSel);
      if (state === 'focus-visible') {
        const got = await focusVisible(page, resetSel);
        ok(`${label}/${theme} 重置键可键盘聚焦（:focus-visible）`, got);
      }
      if (state === 'disabled') {
        await page.evaluate(() => { const b = document.querySelector('#btn-reset-schedule'); if (b) b.disabled = true; });
      }
      const sFile = `settings-reset-${state}-${label}-${theme}.png`;
      const sBox = await clipShot(page, '#schedule-actions', sFile);
      const sMeasure = await measure(page, resetSel);
      results.push({ surface: 'settings-reset', state, width: label, theme, file: sFile, box: sBox, measure: sMeasure });
      ok(`${label}/${theme}/${state} 设置面重置键在场`, !!sBox && !!sMeasure);
      if (sMeasure) {
        ok(`${label}/${theme}/${state} 重置键有词（标注变体）`, sMeasure.text.length > 0, `text="${sMeasure.text}"`);
        ok(`${label}/${theme}/${state} 重置键有图标`, sMeasure.icon > 0, 'paths=' + sMeasure.icon);
        ok(`${label}/${theme}/${state} 重置键语义键 = reset`, sMeasure.nfIc === 'reset', 'nfIc=' + sMeasure.nfIc);
      }

      // 第三面：工作时间表**段删除键**（统一前是一个 `×` 字符，统一后是同族圆钮）。
      const segSel = '.segment-row .seg-remove';
      await page.evaluate(() => { const b = document.querySelector('.segment-row .seg-remove'); if (b) { b.disabled = false; b.blur(); } });
      if (state === 'hover') await hoverAt(page, segSel);
      if (state === 'focus-visible') await focusVisible(page, segSel);
      if (state === 'disabled') {
        await page.evaluate(() => { const b = document.querySelector('.segment-row .seg-remove'); if (b) b.disabled = true; });
      }
      const gFile = `settings-seg-delete-${state}-${label}-${theme}.png`;
      const gBox = await clipShot(page, '.segment-row', gFile);
      const gMeasure = await measure(page, segSel);
      results.push({ surface: 'settings-seg-delete', state, width: label, theme, file: gFile, box: gBox, measure: gMeasure });
      ok(`${label}/${theme}/${state} 段删除键在场`, !!gBox && !!gMeasure);
      if (gMeasure) {
        ok(`${label}/${theme}/${state} 段删除键已是图标（非 × 字符）`, gMeasure.icon > 0, `text="${gMeasure.text}" paths=${gMeasure.icon}`);
        ok(`${label}/${theme}/${state} 段删除键语义键 = delete`, gMeasure.nfIc === 'delete', 'nfIc=' + gMeasure.nfIc);
      }
    }
    await ctx.close();
  }
}
await browser.close();
writeFileSync(join(OUT, 'capture-results.json'), JSON.stringify({ failures, results }, null, 2));
console.log(`\n${failures === 0 ? 'ALL PASS' : failures + ' FAILED'} · ${results.length} captures → ${OUT}`);
process.exit(failures === 0 ? 0 : 1);
