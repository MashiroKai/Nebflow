#!/usr/bin/env node
// e2e-bg-cancelled-visual.cjs — D1「取消/失败可读」回归钉（bg-lifecycle 批 2026-12-01）。
//
// 背景（bg-lifecycle 只读审计 §2.4，作者实证「取消长得很像完成」）：面板 store 子行
// 渲染把 cancelled 折成 done 图标（`bgStatusHtml(state === 'cancelled' ? 'done' : state)`
// 旧折法），行尾无结局词 ⇒ 4 条已取消根任务在面板显示 ✓，作者把取消读成完成。
//
// 本钉走 e2e-bgtask-panel-lifecycle.cjs 同款自包含打桩（page.route 从磁盘服务真实前端
// 文件 + MockWebSocket 走生产 ws.js → main.js 分发路径；台账行经 /api/subagent-tasks/<root>
// 注入，store 子行 = bgStoreChildHtml 渲染面，面板行 = 生产渲染路径）。**两步红法**：
//   · 默认模式（改后）：断言 cancelled 独立档——ban 图标 + 中性灰 tone + sr 词「已取消」
//     + 行尾结局词「已取消」；completed（circle-check + 已完成）/ failed（circle-x + 失败）
//     不回归；终态取消行不因时间流逝被 prune（prune 规则未动的负控）。
//   · `--old` 模式（改前）：断言 HEAD 折法成立——cancelled 行带 bg-status-done + ✓ 图标
//     （sr 词仍是「已取消」，图标却画成完成）且行尾无结局词。在 HEAD 树上应全绿；
//     默认模式在 HEAD 树上应红（反向负控，命令行单独跑）。
//
// Run（worktree 根，playwright 解析走 NODE_PATH 或脚本旁 node_modules）：
//   NEBFLOW_WEB_DIR=<web 树> node scripts/e2e-bg-cancelled-visual.cjs [--old]
//   BG_SHOT_DIR=<目录> 时把面板截图落盘（前后对照证据）。
// 不起任何端口、不碰生产实例；浏览器一律 browser.close() into finally。
const { chromium } = require('playwright');
const { readFileSync } = require('node:fs');
const { join, extname, normalize, resolve } = require('node:path');

const WEB = process.env.NEBFLOW_WEB_DIR
  ? resolve(process.env.NEBFLOW_WEB_DIR)
  : join(__dirname, '..', 'src', 'main', 'resources', 'web');
const SHOT_DIR = process.env.BG_SHOT_DIR || '';
const OLD_MODE = process.argv.includes('--old');
const ROOT_SID = 'e2e-bg-root';
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.ico': 'image/x-icon', '.json': 'application/json', '.woff2': 'font/woff2',
};
const results = [];
const ok = (name, cond, extra = '') => {
  results.push([name, !!cond]);
  console.log(`${cond ? 'PASS' : 'FAIL'}: ${name}${extra ? `  — ${extra}` : ''}`);
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const STATE = { reqs: 0 };

// 台账夹具（parentSessionId = ROOT_SID；字段形 = ChainsReadFace.taskVisibilityJson 投影集）。
const NOW = Date.now();
const TASKS = [
  { taskId: 'w-can0001', parentSessionId: ROOT_SID, rootSessionId: ROOT_SID, agentName: 'probe-cancel',
    description: '已取消探针（D1）', source: 'delegate', status: 'cancelled',
    spawnedAt: NOW - 7200000, completedAt: NOW - 3600000, retryCount: 0, runId: 'r1',
    executionStatus: 'cancelled', terminalReason: '作者要求改道' },
  { taskId: 'w-done0001', parentSessionId: ROOT_SID, rootSessionId: ROOT_SID, agentName: 'probe-done',
    description: '已完成探针（D1 回归）', source: 'delegate', status: 'completed',
    spawnedAt: NOW - 7200000, completedAt: NOW - 3600000, retryCount: 0, runId: 'r2',
    executionStatus: 'finished' },
  { taskId: 'w-fail0001', parentSessionId: ROOT_SID, rootSessionId: ROOT_SID, agentName: 'probe-fail',
    description: '失败探针（D1 回归）', source: 'delegate', status: 'failed',
    spawnedAt: NOW - 7200000, completedAt: NOW - 3600000, retryCount: 0, runId: 'r3',
    executionStatus: 'failed', terminalReason: 'spawn failed' },
];

async function newPanelPage(browser) {
  const p = await browser.newPage({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
  const errors = [];
  p.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  await p.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    window.__wsSent = [];
    class MockWS {
      static CONNECTING = 0; static OPEN = 1; static CLOSING = 2; static CLOSED = 3;
      constructor(u) { this.url = u; this.readyState = MockWS.CONNECTING; window.__wsMock = this; }
      send(d) { try { window.__wsSent.push(typeof d === 'string' ? JSON.parse(d) : d); } catch { window.__wsSent.push(d); } }
      close() {} onopen = null; onmessage = null; onclose = null;
    }
    Object.defineProperty(window, 'WebSocket', { value: MockWS });
  });
  await p.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let pth = decodeURIComponent(url.pathname);
    if (pth === '/') pth = '/index.html';
    if (pth === `/api/subagent-tasks/${ROOT_SID}`) {
      STATE.reqs += 1;
      return route.fulfill({ status: 200, contentType: 'application/json',
        body: JSON.stringify({ rootSessionId: ROOT_SID, tasks: TASKS }) });
    }
    if (pth.startsWith('/api/')) return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"not found"}' });
    const file = normalize(join(WEB, pth));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch { return route.fulfill({ status: 404, body: 'not found' }); }
  });
  await p.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
  await p.waitForFunction(() => window.__wsMock, null, { timeout: 15000 });
  await p.evaluate(() => { window.__wsMock.readyState = 1; window.__wsMock.onopen && window.__wsMock.onopen(); });
  await p.waitForTimeout(250);
  const df = (frame) => p.evaluate((f) => window.__wsMock.onmessage({ data: JSON.stringify(f) }), frame);
  await df({ type: 'sessionList', sessionId: ROOT_SID, activeId: ROOT_SID, sessions: [{ id: ROOT_SID, name: 'Nebula', agentName: 'Nebula' }], folders: [] });
  await df({ type: 'configData', config: '{}', configured: true, onboarding: 'done' });
  await df({ type: 'historyPage', sessionId: ROOT_SID, messages: [], hasMore: false, offset: 0 });
  return { p, errors };
}

/** 打开面板并等 store 子行进场（面板打开腿 fetchActiveAgentsOnOpen → refreshScopedTasks
 *  拉取 → 镜像事件触发重渲染）。开关手法 = 既有 readPanel 同款：先解除指示器 hidden
 *  （空桶时指示器藏起，直接点击无效），隔时点击至面板打开；其后**不再点击**（避免
 *  toggle 互锁），只轮询行进场。行锚双形：durable 合并行 = bgTaskRowHtml（data-bg-key），
 *  组下 store 子行 = bgStoreChildHtml（data-child-session）。 */
async function openAndAwait(p, sel, timeoutMs = 12000) {
  const opened = await p.evaluate(async () => {
    const ind = document.getElementById('bg-indicator');
    const d = document.getElementById('bg-dropdown');
    if (ind && ind.classList.contains('hidden')) ind.classList.remove('hidden');
    for (let i = 0; i < 3 && d && d.classList.contains('hidden'); i++) {
      ind?.click();
      await new Promise((r) => setTimeout(r, 150));
    }
    return d ? !d.classList.contains('hidden') : false;
  });
  if (!opened) return { opened, found: false };
  const t0 = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    const found = await p.evaluate((s) => {
      // 每轮补拍一次重渲：首拉落地时面板可能未开（渲染被跳过），再开面板时
      // ETag 命中早退、无人通知——派发镜像事件补一拍（幂等，只重渲不改状态）。
      window.dispatchEvent(new CustomEvent('delegate-chain-mirror-updated'));
      return !!document.querySelector(s);
    }, sel);
    if (found) return { opened, found: true };
    await sleep(500);
  }
  return { opened, found: false };
}

/** 单行读数：状态类/tone/sr 词/图标/行尾结局词（双行锚兼容）。
 *  读法纪律：sr 取 **.bg-task-status 内**的 .bg-row-sr（行首还有 bgDepthText 的
 *  层级 sr 同类名，不限定会读错）；图标 = 与 vendor lucide 同构重建的外层 HTML
 *  逐字比对（statusIcon 内联的 svg 只带 st-ic 类，机器名须这样还原）。 */
async function readRow(p, sid) {
  return p.evaluate((s) => {
    const row = document.querySelector(`#bg-dropdown .bg-task-row[data-child-session="${s}"]`)
      || document.querySelector(`#bg-dropdown .bg-task-row[data-bg-key="${s}"]`);
    if (!row) return null;
    const st = row.querySelector('.bg-task-status');
    const sr = st ? st.querySelector('.bg-row-sr') : null;
    const svg = st ? st.querySelector('svg') : null;
    const iFb = st ? st.querySelector('i[data-lucide]') : null;
    const upSvg = st ? st.querySelector('svg[data-lucide]') : null;
    let icon = '';
    if (upSvg) icon = upSvg.getAttribute('data-lucide');
    else if (iFb) icon = iFb.getAttribute('data-lucide');
    else if (svg && window.lucide && lucide.icons) {
      // statusIcon 内联的 svg 只带 st-ic 类（无 data-lucide）——剥壳比内容
      //（children markup 逐字比对）。候选名单 = kebab 词面（与 statusIcon 入参
      // 同形；pascal 变换对无分隔符的 Pascal 入参会贪婪吞并整词，必须喂 kebab）。
      const mk = (name) => {
        const pascal = name.replace(/(\w)(\w*)(_|-|\s*)/g, (m, c, pp) => c.toUpperCase() + pp.toLowerCase());
        const ic = lucide.icons[pascal];
        return ic ? String(lucide.createElement([ic[0], { ...ic[1], width: '13', height: '13', class: 'st-ic' }, ic[2]]).innerHTML || '') : '';
      };
      const inner = svg.innerHTML || '';
      for (const n of ['ban', 'circle-check', 'circle-x', 'clock', 'hourglass', 'snowflake', 'loader', 'timer-off']) {
        const probe = mk(n);
        if (probe && inner === probe) { icon = n; break; }
      }
    }
    const endedEl = row.querySelector('.bg-task-ended');
    let dbg = '';
    if (!icon && svg && window.lucide && lucide.icons) {
      const ic = lucide.icons['CircleCheck'];
      dbg = JSON.stringify({
        haveCircleCheck: !!ic,
        mkCircleCheck: ic ? String(lucide.createElement([ic[0], { ...ic[1], width: '13', height: '13', class: 'st-ic' }, ic[2]]).innerHTML || '').slice(0, 140) : '',
        rowSvgInner: String(svg.innerHTML).slice(0, 140),
        lucideVer: String(lucide.version || ''),
      });
    }
    return {
      statusCls: st ? st.className : '',
      tone: st ? st.getAttribute('data-tone') : null,
      sr: sr ? sr.textContent.trim() : '',
      icon: icon || (iFb ? iFb.getAttribute('data-lucide') : (svg ? 'svg(未识别)' : '')),
      dbg,
      ended: endedEl ? endedEl.textContent.trim() : null,
    };
  }, sid);
}

(async () => {
  const browser = await chromium.launch({ headless: true });
  let hadError = false;
  try {
    const { p, errors } = await newPanelPage(browser);
    const sel = '#bg-dropdown .bg-task-row[data-child-session="w-can0001"], #bg-dropdown .bg-task-row[data-bg-key="w-can0001"]';
    const { opened, found: appeared } = await openAndAwait(p, sel);
    ok('S0 store 子行经 /api/subagent-tasks 进面板（生产渲染路径）', appeared,
      appeared ? '' : `opened=${opened} apiReqs=${STATE.reqs} pageErrors=${JSON.stringify(errors).slice(0, 300)}`);
    if (!appeared) { hadError = true; }
    else {
      const can = await readRow(p, 'w-can0001');
      const done = await readRow(p, 'w-done0001');
      const fail = await readRow(p, 'w-fail0001');
      if (OLD_MODE) {
        // ── 红腿：HEAD 折法（cancelled → done ✓；词面已对但图标画成完成——审计 §2.4 形态）──
        const CAN_W = ['已取消', 'Cancelled'];
        ok('O1 cancelled 行画成 done 档（bg-status-done，即作者读成完成的形态）',
          can && /bg-status-done/.test(can.statusCls) && !/bg-status-cancelled/.test(can.statusCls),
          JSON.stringify(can));
        ok('O2 cancelled 行图标 = circle-check（与完成同款 ✓）', can && can.icon === 'circle-check', String(can && can.icon) + ' dbg=' + String(can && can.dbg));
        ok('O3 cancelled 行 sr 词 = 已取消而图标档=done（两态不可辨的根源形态）',
          can && CAN_W.includes(can.sr) && /bg-status-done/.test(can.statusCls),
          `sr=${can && can.sr}`);
        ok('O4 cancelled 行行尾无结局词（旧形态无 .bg-task-ended）', can && can.ended == null, String(can && can.ended));
      } else {
        // ── 绿腿：改后形态（词面断言双语通吃——locale 随引擎配置走）──
        const CAN_W = ['已取消', 'Cancelled'];
        const DONE_W = ['已完成', 'Completed'];
        const FAIL_W = ['失败', 'Failed'];
        ok('N1 cancelled 行独立档（bg-status-cancelled + data-tone=cancelled，不再 bg-status-done）',
          can && /bg-status-cancelled/.test(can.statusCls) && can.tone === 'cancelled' && !/bg-status-done/.test(can.statusCls),
          JSON.stringify(can));
        ok('N2 cancelled 行图标 = ban（独立于完成 ✓ 与失败 ✗）', can && can.icon === 'ban', String(can && can.icon));
        ok('N3 cancelled 行 sr 词 = 已取消（读屏与悬停同词）', can && CAN_W.includes(can.sr), String(can && can.sr));
        ok('N4 cancelled 行行尾结局词 = 已取消（.bg-task-ended）', can && CAN_W.includes(can.ended), String(can && can.ended));
        ok('N5 completed 行按既有「完成即消失」prune 摘除（契约不受本批影响；完成视觉由模块级单表钉住）',
          done == null, String(done && done.statusCls));
        ok('N6 failed 不回归（bg-status-error + circle-x + 结局词 失败）',
          fail && /bg-status-error/.test(fail.statusCls) && fail.icon === 'circle-x' && FAIL_W.includes(fail.ended),
          JSON.stringify(fail));
        // 负控：prune 规则未动——终态取消行不因时间流逝消失（两轮渲染周期后仍在）。
        await sleep(2500);
        const still = await readRow(p, 'w-can0001');
        ok('N7 负控：cancelled 行不被 prune（渲染周期后仍在面板）', !!still, String(!!still));
      }
      if (SHOT_DIR) {
        // 截图 = 整页视口（面板开着的全景，含取消行：图标 + 行尾结局词）。
        // 不做元素级截图（面板容器有激活/非激活两块，行元素截图又因稳定性
        // 检查在 overlay 里超时——视口截图零检查、必成）。
        await p.screenshot({ path: join(SHOT_DIR, `page-${OLD_MODE ? 'before' : 'after'}.png`) });
      }
    }
  } catch (e) {
    hadError = true;
    console.log(`FAIL: harness error — ${e.message.split('\n')[0]}`);
    results.push(['harness', false]);
  } finally {
    await browser.close();
  }
  const fails = results.filter(([, c]) => !c).length;
  console.log(`SUMMARY(${OLD_MODE ? 'old' : 'new'}): total=${results.length} fail=${fails} web=${WEB}`);
  process.exit(fails > 0 || hadError ? 1 : 0);
})();
