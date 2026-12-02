// history-paged-injected-hide.spec.mjs — 上滑补页腿的「事件注入消息」隐藏验收钉
// （history-injected-event-filter 批，作者 2026-11-29 05:55 手机网页报障：「现在加载
//  消息会有bug … 把过程消息显示全部关了的 … 上滑加载历史消息的时候 蓝色气泡的事件注入
//  消息会显示出来」）
//
// 被测面 = 真 web 树（真模块图 + 真 CSS + 真 index.html）+ WS 帧桩（零后端、零 sbt、
// 不碰 :6138/:8080/:8097）。驱动路径全部是**产品真代码**：
//   · 初载：getHistory → historyPage(offset>0) → main.js replayHistoryPageInitialLoad
//   · 补页：chat 触顶 → _primScrollGate → getHistory(beforeIndex) → main.js 补页分支
//     → persistence.mountHistoryPageChunked → hooks.onBuilt（container.classList.add
//     ('history-page') + prepend）
//   · 设置：localStorage 两枚开关 = 关（与作者现场同档：过程消息显示全部关闭）
//   · 实时注入：WS `user` 注入帧 → main.js renderInjectedBubble
//
// 判据（同一夹具，改前红 / 改后绿）：
//   H1 补页块内 `.bubble.injected:not(.schedule-card)` 行**不可见**（红=可见）
//   H2 未被误吞：用户文本 / 助手正式报告 / 附件媒体行 / 定时任务卡 全部可见且计数齐
//   H3 无空行：每个 .history-page 容器内相邻可见行的间距不超常距（±30px 上限）
//   H4 游标：getHistory 的 beforeIndex 严格递减、无重复、hasMore=false 后不再请求
//   H5 锚定：补页前后阅读锚行相对视口位移 ≤2px（不跳顶、不循环）
//   H6 开关一致性：打开「事件注入消息」⇒ 同一批注入行立即显形；关回 ⇒ 复隐
//   H7 初载/实时/重载一致性：关闭档下均不可见
//
// Run: node tests/history-paged-injected-hide.spec.mjs [--json]
//   WEB_ROOT=<另一棵 web 树>  SHOT_DIR=<截图落盘目录>
// 退出码 0 = 全绿。

import { chromium } from 'playwright';
import { readFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = process.env.WEB_ROOT
  ? normalize(process.env.WEB_ROOT)
  : join(HERE, '..', 'src', 'main', 'resources', 'web');
const SHOT_DIR = process.env.SHOT_DIR || join(HERE, '..', 'reports', 'history-paged-injected-hide');
const JSON_OUT = process.argv.includes('--json');
const SID = 'hist-paged-fixture';
const PAGE_ROWS = 12;      // 每页行数（夹具口径）
const INITIAL_OFFSET = 48; // 首帧 = 最新页（offset>0 ⇒ 仍可前翻）
const TOTAL_PAGES = 5;     // 夹具总页数（足够让「上滑」自己驱动多页，不被预取一次抽干）

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const checks = [];
let failures = 0;
const ok = (name, cond, extra = '') => {
  checks.push({ name, pass: !!cond, extra });
  if (!cond) failures++;
  if (!JSON_OUT) console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
};

// ── 夹具（确定性：同 offset 恒同内容）────────────────────────────────────────
// 注入行覆盖三类真实来源：delegate 完工 / 后台任务完工 / 定时任务卡（后者常显）。
// 不带 sender（= 不等于本会话自有 agent 名）⇒ 不被 isOutgoingInjection 滤掉。
const T0 = 1_764_000_000_000;
const PIXEL_PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';

function buildPage(offset) {
  const rows = [];
  for (let i = 0; i < PAGE_ROWS; i++) {
    const idx = offset + i;
    const ts = T0 + idx * 60_000;
    switch (i % 6) {
      case 0:
        rows.push({ type: 'user', text: `用户消息 #${idx}`, timestamp: ts });
        break;
      case 1:
        rows.push({ type: 'user', injected: true, source: 'delegate', eventType: 'completed',
          text: `[delegate 完工] 第 ${idx} 条注入事件正文`, timestamp: ts });
        break;
      case 2:
        // 正式报告行（`<report>` 块在场 ⇒ 常显面），与「过程性文本」档区分开
        rows.push({ type: 'ai', text: `<report>助手报告 #${idx}：正式交付正文。</report>`, timestamp: ts });
        break;
      case 3:
        rows.push({ type: 'user', injected: true, source: 'background', eventType: 'completed',
          text: `[Background task completed] job ${idx}`, timestamp: ts });
        break;
      case 4:
        rows.push({ type: 'user', text: `看附件 #${idx}`, timestamp: ts,
          attachments: [{ type: 'image', name: `pic-${idx}.png`, preview: PIXEL_PNG, size: 68 }] });
        break;
      default:
        rows.push({ type: 'user', injected: true, source: 'schedule', eventType: 'trigger',
          schedule: { id: `s${idx}`, name: `定时任务 ${idx}`, triggerAt: ts },
          text: `定时任务正文 ${idx}`, timestamp: ts });
        break;
    }
  }
  return rows;
}

function expectedCounts(pages) {
  const acc = { userText: 0, aiReport: 0, media: 0, genericInjected: 0, schedule: 0, total: 0 };
  for (const off of pages) {
    for (let i = 0; i < PAGE_ROWS; i++) {
      acc.total++;
      const k = i % 6;
      if (k === 0) acc.userText++;
      else if (k === 1 || k === 3) acc.genericInjected++;
      else if (k === 2) acc.aiReport++;
      else if (k === 4) { acc.userText++; acc.media++; }   // 文本行 + 独立媒体行
      else acc.schedule++;
    }
  }
  return acc;
}

const sleep = (ms) => new Promise(r => setTimeout(r, ms));

async function main() {
  mkdirSync(SHOT_DIR, { recursive: true });
  const browser = await chromium.launch({ headless: true });
  const context = await browser.newContext({
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 2,
    isMobile: true,
    hasTouch: true,
    userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1',
  });
  const page = await context.newPage();

  const wsLog = { getHistory: [], historyPage: [] };
  let liveWs = null;

  await page.addInitScript(() => {
    // 作者现场同档：过程消息显示**全部关闭**（显式 '0'，见 sidebar.js mainDisplayOn）
    localStorage.setItem('stand_mainBlueMessages', '0');
    localStorage.setItem('stand_mainNonReport', '0');
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_input_history', '[]');
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    }
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({ status: 200, contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      const body = readFileSync(file);
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    liveWs = ws;
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{}}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getConfig') return sendConfig();
      if (m.type === 'getSessions' || m.type === 'listSessions') return sendSessions();
      if (m.type === 'getHistory') {
        // 初载请求不带 beforeIndex（main.js 初载腿）⇒ 最新页 + hasMore；
        // 补页请求带 beforeIndex = 当前 pagination.offset ⇒ 更旧一页。
        const isInitial = m.beforeIndex === undefined || m.beforeIndex === null;
        const before = isInitial ? INITIAL_OFFSET + PAGE_ROWS : Number(m.beforeIndex) || 0;
        wsLog.getHistory.push({ before, isInitial });
        const offset = isInitial ? INITIAL_OFFSET : Math.max(0, before - PAGE_ROWS);
        const hasMore = offset > 0;
        wsLog.historyPage.push({ offset, hasMore });
        // 150ms 回程延迟：给「补页前锚行标记」留出确定性窗口（真实网络同形）。
        setTimeout(() => {
          ws.send(JSON.stringify({
            type: 'historyPage', sessionId: SID, messages: buildPage(offset),
            hasMore, offset, total: TOTAL_PAGES * PAGE_ROWS,
          }));
        }, 150);
      }
    });
  });

  const loaderVisible = () => page.evaluate(() => {
    const l = document.querySelector('#chat > .history-loader');
    return !!l && getComputedStyle(l).display !== 'none';
  });
  const settleIdle = async (quietMs = 1000, budget = 15000) => {
    const t0 = Date.now();
    let last = -1, quiet = 0;
    while (Date.now() - t0 < budget) {
      const n = wsLog.getHistory.length + wsLog.historyPage.length;
      if (n === last && !(await loaderVisible())) {
        quiet += 130;
        if (quiet >= quietMs) return true;
      } else { last = n; quiet = 0; }
      await sleep(130);
    }
    return false;
  };

  await page.goto('http://stand-fixture.test/');
  await page.waitForSelector('#chat .row', { timeout: 20000 });
  await page.waitForSelector('#input-bar', { state: 'visible', timeout: 20000 });
  await settleIdle();

  const probe = () => page.evaluate(() => {
    const chat = document.getElementById('chat');
    const vis = (el) => {
      if (!el) return false;
      const s = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      return s.display !== 'none' && s.visibility !== 'hidden' && r.height > 0 && r.width > 0;
    };
    const rows = [...chat.querySelectorAll('.row')];
    const rowOf = (b) => b.closest('.row');
    const allInjected = [...chat.querySelectorAll('.bubble.injected')];
    const genericRows = [...new Set(allInjected.filter(b => !b.classList.contains('schedule-card')).map(rowOf).filter(Boolean))];
    const scheduleRows = [...new Set(allInjected.filter(b => b.classList.contains('schedule-card')).map(rowOf).filter(Boolean))];
    const uniq = (arr) => [...new Set(arr)];
    const userTextRows = uniq([...chat.querySelectorAll('.bubble.user:not(.injected)')].map(rowOf).filter(Boolean));
    // 助手正式报告行（`<report>` 块已过摘除面）与纯过程文本行分开计数。
    // 注意：report 面同一行内有两枚 .bubble.ai（nf-main-original / nf-main-filtered）
    // ⇒ 必须按行去重，否则重复计数。
    const aiAll = uniq([...chat.querySelectorAll('.bubble.ai')].map(rowOf).filter(Boolean));
    const aiReportRows = aiAll.filter(r => !r.classList.contains('nf-main-no-report'));
    const mediaRows = rows.filter(r => /user-media|pop-row|media-row/.test(r.className) || r.querySelector('.nf-media, .pop-grid, .att-card'));
    const pages = [...chat.querySelectorAll('.history-page')].map(c => {
      const kids = [...c.children];
      const visKids = kids.filter(vis);
      let maxGap = 0;
      for (let i = 1; i < visKids.length; i++) {
        const gap = visKids[i].getBoundingClientRect().top - visKids[i - 1].getBoundingClientRect().bottom;
        if (gap > maxGap) maxGap = gap;
      }
      return {
        children: kids.length,
        visibleChildren: visKids.length,
        hiddenChildren: kids.length - visKids.length,
        hiddenWithHeight: kids.filter(el => !vis(el) && el.getBoundingClientRect().height > 0).length,
        maxGap: +maxGap.toFixed(2),
        containerH: +c.getBoundingClientRect().height.toFixed(2),
      };
    });
    return {
      classes: document.documentElement.className,
      totalRows: rows.length,
      genericInjected: { total: genericRows.length, visible: genericRows.filter(vis).length },
      schedule: { total: scheduleRows.length, visible: scheduleRows.filter(vis).length },
      userText: { total: userTextRows.length, visible: userTextRows.filter(vis).length },
      aiReport: { total: aiReportRows.length, visible: aiReportRows.filter(vis).length },
      aiProcess: { total: aiAll.length - aiReportRows.length, visible: aiAll.filter(r => !aiReportRows.includes(r)).filter(vis).length },
      media: { total: mediaRows.length, visible: mediaRows.filter(vis).length },
      visibleInjectedTexts: genericRows.filter(vis).map(r => (r.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 42)),
      pages,
      pageCount: pages.length,
      chat: { top: chat.scrollTop, h: chat.scrollHeight, client: chat.clientHeight },
      dump: rows.map((r, i) => ({ i, cls: r.className, parent: r.parentElement?.className || r.parentElement?.id || '',
        vis: vis(r), text: (r.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 34) })),
    };
  });

  // 锚行标记：当前视口内最靠上的行（补页前后比较其相对位置）
  const markAndRecordAnchor = () => page.evaluate(() => {
    const chat = document.getElementById('chat');
    const b = chat.getBoundingClientRect();
    const row = [...chat.querySelectorAll('.row')].find(el => {
      const r = el.getBoundingClientRect();
      return r.bottom > b.top + 2 && r.top < b.bottom;
    });
    document.querySelectorAll('[data-probe-anchor]').forEach(el => el.removeAttribute('data-probe-anchor'));
    if (!row) return null;
    row.dataset.probeAnchor = '1';
    row.dataset.probeTop = String(row.getBoundingClientRect().top - b.top);
    // 补页指示器（.history-loader）位于 chat 顶部、锚行上方：它在补页过程中出现/消失
    // 本身会平移所有行，必须单独记账，否则量到的是指示器高度差而不是锚定失效。
    const l = document.querySelector('#chat > .history-loader');
    row.dataset.probeLoaderH = String(l ? l.getBoundingClientRect().height : 0);
    return row.textContent.replace(/\s+/g, ' ').trim().slice(0, 30);
  });
  const anchorDelta = () => page.evaluate(() => {
    const chat = document.getElementById('chat');
    const row = chat.querySelector('[data-probe-anchor]');
    if (!row) return null;
    const b = chat.getBoundingClientRect();
    const r = row.getBoundingClientRect();
    const l = document.querySelector('#chat > .history-loader');
    const loaderNow = l ? l.getBoundingClientRect().height : 0;
    const loaderMark = Number(row.dataset.probeLoaderH || 0);
    const raw = r.top - b.top - Number(row.dataset.probeTop || 0);
    // 指示器消失 ⇒ 上方内容变矮，行随之上移；扣掉这笔非锚定位移
    return { delta: +(raw + (loaderMark - loaderNow)).toFixed(2), raw: +raw.toFixed(2),
      loaderMark: +loaderMark.toFixed(2), loaderNow: +loaderNow.toFixed(2),
      top: +(r.top - b.top).toFixed(2), visible: r.height > 0 };
  });

  // ── 初载态 ────────────────────────────────────────────────────────────────
  const state0 = await probe();
  await page.screenshot({ path: join(SHOT_DIR, '01-initial-load.png') });
  ok('H7a 初载注入行不可见（关闭档）', state0.genericInjected.visible === 0,
    `total=${state0.genericInjected.total} visible=${state0.genericInjected.visible}`);
  ok('H2a 初载用户/助手/附件/定时卡齐且可见',
    state0.userText.visible === state0.userText.total &&
    state0.aiReport.visible === state0.aiReport.total &&
    state0.media.visible === state0.media.total &&
    state0.schedule.visible === state0.schedule.total &&
    state0.userText.total > 0,
    JSON.stringify({ u: state0.userText, a: state0.aiReport, m: state0.media, s: state0.schedule }));

  // ── 实时注入帧 ────────────────────────────────────────────────────────────
  liveWs.send(JSON.stringify({ type: 'user', sessionId: SID, injected: true, source: 'delegate',
    eventType: 'completed', text: '[delegate 完工] 实时注入帧（关闭档应隐）' }));
  await sleep(700);
  const stateLive = await probe();
  ok('H7b 实时注入帧不可见（关闭档）', stateLive.genericInjected.visible === 0,
    `visible=${stateLive.genericInjected.visible} total=${stateLive.genericInjected.total}`);

  // ── 上滑补页（连续多页）────────────────────────────────────────────────────
  const pageAnchors = [];
  const totalPages = TOTAL_PAGES;
  for (let guard = 0; guard < TOTAL_PAGES + 1; guard++) {
    const last = wsLog.historyPage[wsLog.historyPage.length - 1];
    if (last && last.hasMore === false) break;
    const pagesBefore = wsLog.historyPage.length;
    // 真实用户手势：滚到顶 + 上滑 wheel（产品侦听的是 chat 的 scroll 事件/滚轮手势）
    let asked = false;
    for (let attempt = 0; attempt < 5 && !asked; attempt++) {
      await page.evaluate(() => {
        const chat = document.getElementById('chat');
        chat.scrollTop = 0;
        chat.dispatchEvent(new Event('scroll'));
      });
      await page.mouse.move(195, 500);
      await page.mouse.wheel(0, -400);
      const tWait = Date.now();
      while (wsLog.historyPage.length === pagesBefore && Date.now() - tWait < 1200) await sleep(60);
      asked = wsLog.historyPage.length > pagesBefore;
      if (!JSON_OUT) console.log(`  [page-drive ${guard}.${attempt}] asked=${asked} logged=${wsLog.historyPage.length}`);
    }
    if (!asked) break;
    // 补页块一出现 = prepend + 产品自身锚定补偿已落地；此刻标行，跨异步升级批量位移。
    const wantPages = await page.evaluate(() => document.querySelectorAll('#chat .history-page').length);
    await page.waitForFunction((k) => document.querySelectorAll('#chat .history-page').length > k,
      wantPages, { timeout: 20000 }).catch(() => {});
    await markAndRecordAnchor();
    const scrollBefore = await page.evaluate(() => document.getElementById('chat').scrollTop);
    await settleIdle();
    const ad = await anchorDelta();
    if (ad) {
      ad.scrollBefore = scrollBefore;
      ad.scrollAfter = await page.evaluate(() => document.getElementById('chat').scrollTop);
      ad.blockH = await page.evaluate((k) => {
        const b = document.querySelectorAll('#chat .history-page')[k];
        return b ? +b.getBoundingClientRect().height.toFixed(2) : null;
      }, wantPages);
    }
    pageAnchors.push(ad);
    await page.screenshot({ path: join(SHOT_DIR, `0${guard + 2}-after-page-${guard + 1}-prepend.png`) });
  }

  const statePaginated = await probe();
  const expect = expectedCounts(Array.from({ length: TOTAL_PAGES }, (_, i) => (TOTAL_PAGES - 1 - i) * PAGE_ROWS));
  const loadedOffsets = wsLog.historyPage.map(p => p.offset);

  // H1：补页块内注入行必须不可见
  ok('H1 补页后注入行零可见（关闭档）', statePaginated.genericInjected.visible === 0,
    `total=${statePaginated.genericInjected.total} visible=${statePaginated.genericInjected.visible} shown=${JSON.stringify(statePaginated.visibleInjectedTexts.slice(0, 6))}`);
  // +1 = 上面那帧实时注入（也属通用注入行族）
  ok('H1b 注入行确实都在（不是被丢弃而"看起来隐藏"）',
    statePaginated.genericInjected.total === expect.genericInjected + 1,
    `total=${statePaginated.genericInjected.total} expect=${expect.genericInjected + 1}`);
  ok('H1c 上滑连续载入多页（≥2 个补页块）', statePaginated.pageCount >= 2,
    `history-page blocks=${statePaginated.pageCount} offsets=${JSON.stringify(loadedOffsets)}`);

  // H2：未误吞正常消息
  ok('H2b 用户文本齐且可见', statePaginated.userText.visible === expect.userText,
    `visible=${statePaginated.userText.visible} expect=${expect.userText}`);
  ok('H2c 助手正式报告行齐且可见', statePaginated.aiReport.visible === expect.aiReport,
    `visible=${statePaginated.aiReport.visible} expect=${expect.aiReport}`);
  ok('H2d 附件媒体行齐且可见', statePaginated.media.visible === expect.media,
    `visible=${statePaginated.media.visible} expect=${expect.media}`);
  ok('H2e 定时任务卡（常显操作性卡片）未被误吞', statePaginated.schedule.visible === expect.schedule,
    `visible=${statePaginated.schedule.visible} expect=${expect.schedule}`);

  // H3：无空行
  const gapBad = statePaginated.pages.filter(p => p.hiddenWithHeight > 0 || p.maxGap > 30);
  ok('H3 补页块无残留空白（隐藏行零高、可见行距 ≤30px）', gapBad.length === 0,
    JSON.stringify(statePaginated.pages));

  // H4：游标与单飞
  const befores = wsLog.getHistory.map(r => r.before);
  const strictlyDec = befores.every((v, i) => i === 0 || v < befores[i - 1]);
  const unique = new Set(befores).size === befores.length;
  ok('H4a 翻页游标严格递减', strictlyDec, `beforeIndex=${JSON.stringify(befores)}`);
  ok('H4b 无重复页请求（不循环）', unique, `beforeIndex=${JSON.stringify(befores)}`);
  const requestsAtEnd = wsLog.getHistory.length;
  await sleep(1200);
  ok('H4c hasMore=false 后不再请求', wsLog.getHistory.length === requestsAtEnd,
    `末轮后新增 ${wsLog.getHistory.length - requestsAtEnd} 次`);
  ok('H4d 末页 hasMore=false 且三页齐', wsLog.historyPage[wsLog.historyPage.length - 1]?.hasMore === false &&
    loadedOffsets.length === totalPages,
    JSON.stringify(wsLog.historyPage));

  // H5：滚动锚定
  ok('H5 补页锚定不跳（锚行位移 ≤2px）', pageAnchors.length >= 2 && pageAnchors.every(a => a && Math.abs(a.delta) <= 2),
    JSON.stringify(pageAnchors));

  // H6：开关一致性（打开 ⇒ 同一批注入行显形并留存截图；关回 ⇒ 复隐）
  const visRowsNow = () => page.evaluate(() => {
    const vis = (el) => { const st = getComputedStyle(el); const r = el.getBoundingClientRect(); return st.display !== 'none' && r.height > 0; };
    const set = [...new Set([...document.getElementById('chat').querySelectorAll('.bubble.injected')]
      .filter(b => !b.classList.contains('schedule-card')).map(b => b.closest('.row')).filter(Boolean))];
    return { total: set.length, visible: set.filter(vis).length };
  });
  const before = await visRowsNow();
  await page.evaluate(() => document.documentElement.classList.remove('nf-hide-main-blue'));
  await sleep(250);
  const on = await visRowsNow();
  await page.screenshot({ path: join(SHOT_DIR, '06-toggle-on-visible.png') });
  await page.evaluate(() => document.documentElement.classList.add('nf-hide-main-blue'));
  await sleep(250);
  const off = await visRowsNow();
  const toggleProbe = { total: before.total, onVisible: on.visible, offVisible: off.visible };
  ok('H6a 打开开关后注入行显形', toggleProbe.onVisible === toggleProbe.total && toggleProbe.total > 0,
    JSON.stringify(toggleProbe));
  ok('H6b 关回后注入行复隐', toggleProbe.offVisible === 0, JSON.stringify(toggleProbe));

  // H7c：重载一致性
  await page.reload();
  await page.waitForSelector('#chat .row', { timeout: 20000 });
  await settleIdle();
  const stateReload = await probe();
  ok('H7c 重载后初载注入行仍不可见（关闭档）', stateReload.genericInjected.visible === 0,
    `visible=${stateReload.genericInjected.visible}`);

  const summary = {
    web: WEB, viewport: '390x844 mobile', settings: 'mainBlueMessages=0 mainNonReport=0',
    ws: wsLog, checks,
    states: { initial: state0, live: stateLive, paginated: statePaginated, reload: stateReload },
    anchors: pageAnchors, toggle: toggleProbe, expected: expect,
  };
  writeFileSync(join(SHOT_DIR, 'result.json'), JSON.stringify(summary, null, 2), 'utf-8');

  await browser.close();
  if (JSON_OUT) console.log(JSON.stringify({ checks, failures }, null, 2));
  else console.log(`\n${checks.length - failures}/${checks.length} checks passed${failures ? ` — ${failures} FAILED` : ' — ALL GREEN'}`);
  process.exit(failures ? 1 : 0);
}

main().catch((e) => { console.error(e); process.exit(2); });
