#!/usr/bin/env node
// canvas-gesture-arbitration.spec.mjs — 手机 canvas 内容区「手势仲裁」机械断言集
// （作者报障 2026-12-06 09:17 逐字：「手机端canvas这种多选文字的左右拖动 目前会
// 和 canvas标签页的左右滑动冲突」；截图 = 正文里长按选中一段文字、拖左右手柄时
// 画布在切标签）。
//
// 判据来源 = 任务书第三步五条腿（改前必红 / 改后必绿），编号与代码里的仲裁
// 优先序同号（src/main/resources/web/js/mobile/navController.js §手势仲裁优先序
// A1–A4）：
//   G1  A1(a) 选区拖动 —— 非空选区在位 + 起手落在选区内，横拖 120px ⇒ 选区未塌陷、
//       标签索引不变、pane 零横移。
//   G1b A1 原生拖选 —— 起手在选区左缘外、横拖进选区 ⇒ 选区文本真的被延伸（原生
//       拖选生效）、标签索引不变、pane 零横移。
//   G2  A3 空白区横拖过阈 ⇒ 真的切签（修法不是「加大阈值 / 禁用滑动」）。
//   G3  A2 起点在横向可滚代码块内横拖 ⇒ 块内 scrollLeft 变化、标签不变。
//   G3b A2 新闸定向腿（非内容手势面的横滚容器）⇒ 容器 scrollLeft 变化、标签不变。
//   G4  A4 纵拖 ⇒ 页面纵向滚动量变化、标签不变。
//   N1  负对照：与 G1 **同一坐标、同一路径、同一 dx**，只差「该处无选区」⇒ 仍切签。
//   P1  保留能力：点按 + 拖选仍能选字，且不切签。
//
// 驱动腿说明（实测口径，不是选择偏好）：
//   · 横向腿走 page.mouse —— 与 bindDocSwipe 同一条 Pointer Events 管线（该函数
//     无 pointerType 分支；仓库既有 canvas-top-tabs-swipe 同款驱动）。
//   · 纵拖腿与「块内原生横滚」腿走 CDP Input.dispatchTouchEvent（真 touch 指针，
//     pointerType=touch）—— 原生滚动是这两条腿的被测机制。
//   · 实测限制：本机 Chromium(Playwright headless shell) 下，内容区的**触摸**横拖在
//     第 2 个 touchmove 后必被合成器 pointercancel（实测序列
//     pointerdown@104 → pointermove@116 → pointermove@128 → pointercancel@0），
//     故触摸横拖只能证明「认领/不认领」，不能证明「切签」；切签由鼠标腿证明。
//     真机（作者截图）触摸横拖能切签，本文件不靠触摸腿下切签结论。
// 改前树腿：--web-root <git archive 出来的改前 web 根> --phase before。
// 证据：--out <dir> 下 = 中间帧 PNG（选字拖动中标签未切 / 空白滑动切签）+ readings.json
//   （逐腿位移、标签索引、scrollLeft/scrollTop、pointer 事件序列、capture 认领点）。
// Run: node tests/canvas-gesture-arbitration.spec.mjs [--web-root P] [--phase before|after] [--out D]
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const argv = process.argv.slice(2);
const argOf = (name) => {
  const i = argv.indexOf(name);
  return i >= 0 && argv[i + 1] ? argv[i + 1] : null;
};
const WEB = resolve(argOf('--web-root') || process.env.ARB_WEB || resolve(REPO, 'src', 'main', 'resources', 'web'));
const PHASE = argOf('--phase') || process.env.ARB_PHASE || 'after';
const OUT = resolve(argOf('--out') || process.env.ARB_OUT
  || join(REPO, '.stand', 'tmp', 'gesture-arbitration-20261206', 'evidence', PHASE));
mkdirSync(OUT, { recursive: true });

const PORT = 8370;                       // 不与 6138 抢端口（任务书硬约束）
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8', '.json': 'application/json', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.ico': 'image/x-icon', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const SID = 'arb-root-session';
const VIEW = { width: 390, height: 844 };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const PARA = '手机端长按选中这一段中文正文之后，左右拖动选区手柄只应该改变选区范围，绝不允许把画布切到相邻的标签页。'
  + '这段文字写得够长，保证在 390 宽的屏幕上有多个行盒，拖动手柄有真实行程。';
// 代码块用无空格 ASCII：CJK 可在任意字间断行，会让「横向溢出」测不出来。
const CODE = `const arbLongLine = "${'x'.repeat(160)}";`;
const HSLONG = '横向可滚容器（非内容手势面，A2 定向腿）：甲乙丙丁戊己庚辛壬癸'.repeat(6);

/* ══ 静态服务（单引擎独占端口；监听失败 = 端口被占，直接报错不硬闯）════════ */
function serve(root, port) {
  const server = createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    const file = join(root, p);
    if (!file.startsWith(root)) { res.writeHead(403); res.end('forbidden'); return; }
    try {
      const body = readFileSync(file);
      res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
      res.end(body);
    } catch { res.writeHead(404); res.end('not found'); }
  });
  return new Promise((res, rej) => {
    server.once('error', (err) => rej(new Error(`静态服务 :${port} 起不来（端口占用？）: ${err.message}`)));
    server.listen(port, '127.0.0.1', () => res(server));
  });
}

/* ══ 判据面读数 ════════════════════════════════════════════════════════ */
/** 一次性读数：标签索引/活动签/pane 横移/选区/各滚动容器/仲裁探针。 */
function readState(page) {
  return page.evaluate(() => {
    const onChip = document.querySelector('.mf-strip-chip.on');
    const active = onChip ? onChip.dataset.tabId || null : null;
    const dotsEl = document.querySelector('.mf-dots');
    const pane = document.querySelector('.mf-cv-host > .canvas-tab-pane');
    const probe = (/** @type {any} */ (window)).__nfDocSwipe || null;
    const sel = window.getSelection();
    let paneTx = 0;
    if (pane) {
      const m = /matrix\(([^)]+)\)/.exec(getComputedStyle(pane).transform);
      if (m) paneTx = Math.round(parseFloat(m[1].split(',')[4] || '0') * 10) / 10;
    }
    const pre = document.querySelector('.mf-cv-host .canvas-md-viewer pre');
    const hs = document.querySelector('.mf-cv-host .arb-hscroll');
    const scr = document.querySelector('.mf-cv-host .canvas-md-scroll');
    const host = document.querySelector('.mf-cv-host');
    return {
      active,
      docCount: dotsEl ? Number(dotsEl.dataset.n) : 0,
      activeIndex: dotsEl ? Number(dotsEl.dataset.idx) : -1,
      paneId: pane ? pane.dataset.tabId || null : null,
      paneTx,
      selText: sel ? sel.toString() : '',
      selCollapsed: sel ? sel.isCollapsed : true,
      preScrollLeft: pre ? Math.round(pre.scrollLeft) : null,
      preOverflowX: pre ? getComputedStyle(pre).overflowX : null,
      preWhiteSpace: pre ? getComputedStyle(pre).whiteSpace : null,
      preMaxScroll: pre ? pre.scrollWidth - pre.clientWidth : null,
      preScrollWidth: pre ? pre.scrollWidth : null,
      preClientWidth: pre ? pre.clientWidth : null,
      preCodeWidth: pre && pre.firstElementChild ? Math.round(pre.firstElementChild.getBoundingClientRect().width) : null,
      preCodeHeight: pre && pre.firstElementChild ? Math.round(pre.firstElementChild.getBoundingClientRect().height) : null,
      preCodeWhiteSpace: pre && pre.firstElementChild ? getComputedStyle(pre.firstElementChild).whiteSpace : null,
      preCodeOverflowWrap: pre && pre.firstElementChild ? getComputedStyle(pre.firstElementChild).overflowWrap : null,
      preCount: document.querySelectorAll('.mf-cv-host .canvas-md-viewer pre').length,
      preTextLen: pre ? pre.textContent.length : null,
      preContain: pre ? getComputedStyle(pre).contain : null,
      preRectW: pre ? Math.round(pre.getBoundingClientRect().width) : null,
      preCodeScrollWidth: pre && pre.firstElementChild ? pre.firstElementChild.scrollWidth : null,
      codeScrollLeft: pre && pre.firstElementChild ? Math.round(pre.firstElementChild.scrollLeft) : null,
      codeMaxScroll: pre && pre.firstElementChild
        ? pre.firstElementChild.scrollWidth - pre.firstElementChild.clientWidth : null,
      preCodeOverflowX: pre && pre.firstElementChild ? getComputedStyle(pre.firstElementChild).overflowX : null,
      preCodeDisplay: pre && pre.firstElementChild ? getComputedStyle(pre.firstElementChild).display : null,
      preFontSize: pre ? getComputedStyle(pre).fontSize : null,
      preCodeTouch: pre && pre.firstElementChild ? getComputedStyle(pre.firstElementChild).touchAction : null,
      hsScrollLeft: hs ? Math.round(hs.scrollLeft) : null,
      hsMaxScroll: hs ? hs.scrollWidth - hs.clientWidth : null,
      scrollTop: scr ? Math.round(scr.scrollTop) : null,
      hostTouchAction: host ? getComputedStyle(host).touchAction : null,
      captureLog: (/** @type {any} */ (window)).__arbCapture || [],
      probe: probe
        ? {
          axis: probe.axis, claims: probe.claims, switches: probe.switches,
          bounces: probe.bounces, selBails: probe.selBails, scrollBails: probe.scrollBails,
          captureAt: probe.captureAt,
        }
        : null,
    };
  });
}

/* ══ 单引擎全场景 ═════════════════════════════════════════════════════ */
async function run() {
  const rec = {};
  const lines = [];
  let fails = 0;
  const ok = (id, cond, detail) => {
    const line = `${cond ? 'PASS' : 'FAIL'}  ${id}  — ${detail}`;
    console.log(line);
    lines.push(line);
    if (!cond) fails += 1;
    rec[id] = { pass: !!cond, detail };
  };
  const shots = [];
  const server = await serve(WEB, PORT);
  const base = `http://127.0.0.1:${PORT}`;
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ viewport: VIEW, hasTouch: true, isMobile: true, colorScheme: 'dark' });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('neblink_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
  });
  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 300)));
  const cdp = await ctx.newCDPSession(page);
  const shot = async (label) => {
    const name = `arb-${PHASE}-${String(shots.length + 1).padStart(2, '0')}-${label}.png`;
    await page.screenshot({ path: join(OUT, name) });
    shots.push(name);
    return name;
  };

  try {
    await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
    await page.routeWebSocket(/\/ws/, (ws) => {
      const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
      const sendSessions = () => ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
        folders: [], activeId: SID,
      }));
      sendConfig();
      sendSessions();
      ws.onMessage((raw) => {
        let m;
        try { m = JSON.parse(raw); } catch { return; }
        if (m.type === 'getConfig') sendConfig();
        else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
        else if (m.type === 'getHistory') {
          ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
        }
      });
    });
    await page.goto(`${base}/index.html`);
    await page.waitForFunction(async (sid) => {
      const s = (await import('/js/state.js')).default;
      return s.activeSessionId === sid && s.ws && s.ws.readyState === 1;
    }, SID, { timeout: 20000 });
    await sleep(400);

    /* ── 夹具：三张文档卡 + dock 进 canvas 页 ── */
    await page.evaluate((list) => {
      import('/js/canvas.js').then((c) => {
        for (const [id, title, type] of list) c.openTab(id, title, { type });
      });
    }, [['arb-a', '甲', 'pg-a'], ['arb-b', '乙', 'pg-b'], ['arb-c', '丙', 'pg-c']]);
    await sleep(350);
    await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click();
    await page.waitForFunction(() => {
      const el = document.querySelector('.mobile-page[data-page="canvas"]');
      return !!el && el.classList.contains('live');
    }, null, { timeout: 8000 });
    await sleep(350);

    const setTab = async (id) => {
      await page.evaluate(async (tid) => {
        const c = await import('/js/canvas.js');
        c.setActiveTab(tid);
      }, id);
      await sleep(320);
    };
    /** 注入 md 阅读面（真结构 .canvas-md-scroll > .canvas-md-viewer > 段落/代码块）。 */
    const injectDoc = async () => {
      await page.evaluate(([para, code, hsLong]) => {
        const pane = document.querySelector('.mf-cv-host > .canvas-tab-pane');
        pane.innerHTML = '<div class="canvas-md-scroll canvas-viewer-safe-top"><div class="canvas-md-viewer">'
          + `<p id="arb-p">${para}</p>`
          + '<div class="arb-blank" style="height:240px">空白区（横滑切签的合法起手面）</div>'
          + `<pre><code class="hljs">${code}</code></pre>`
          + `<div class="arb-hscroll" style="overflow-x:auto;touch-action:pan-x pan-y;white-space:nowrap;width:100%">${hsLong}</div>`
          + '<div style="height:1400px">长内容（纵向滚动面）</div>'
          + '</div></div>';
      }, [PARA, CODE, HSLONG]);
      await sleep(160);
    };
    /** 事件序列探针 + setPointerCapture 认领点探针（取证：谁在哪一步收走指针流）。 */
    const armRecorder = async () => {
      await page.evaluate(() => {
        const w = /** @type {any} */ (window);
        w.__arbSeq = [];
        w.__arbCapture = [];
        const host = document.querySelector('.mf-cv-host');
        if (host && host.setPointerCapture && !host.__arbWrapped) {
          const orig = host.setPointerCapture.bind(host);
          host.setPointerCapture = function (id) {
            w.__arbCapture.push({ id, during: w.__arbLastEvent || 'unknown' });
            return orig(id);
          };
          host.__arbWrapped = true;
        }
        if (!w.__arbWired) {
          w.__arbWired = true;
          const rec = (e) => {
            const seq = w.__arbSeq;
            if (seq.length > 80) return;
            w.__arbLastEvent = e.type;
            const pane = document.querySelector('.mf-cv-host > .canvas-tab-pane');
            const m = /matrix\(([^)]+)\)/.exec(pane ? getComputedStyle(pane).transform : '');
            const on = document.querySelector('.mf-strip-chip.on');
            seq.push({
              t: e.type,
              pt: e.pointerType || '',
              x: Math.round(e.clientX || 0),
              captured: !!(host && host.hasPointerCapture && host.hasPointerCapture(e.pointerId)),
              paneTx: m ? Math.round(parseFloat(m[1].split(',')[4] || '0')) : 0,
              tab: on ? on.dataset.tabId : null,
            });
          };
          for (const t of ['pointerdown', 'pointermove', 'pointerup', 'pointercancel']) {
            document.addEventListener(t, rec, true);
          }
        }
      });
    };
    const readSeq = () => page.evaluate(() => {
      const w = /** @type {any} */ (window);
      return { seq: w.__arbSeq || [], capture: w.__arbCapture || [] };
    });
    /** 鼠标横拖（真实 Pointer Events 管线：逐步 move + 逐帧读数）。 */
    const dragMouse = async ({ x0, y0, x1, y1, steps = 10, stepMs = 16, shotAt = {} }) => {
      const samples = [];
      await page.mouse.move(x0, y0);
      await sleep(60);
      if (shotAt[0]) await shot(shotAt[0]);
      await page.mouse.down();
      for (let i = 1; i <= steps; i++) {
        await page.mouse.move(x0 + ((x1 - x0) * i) / steps, y0 + ((y1 - y0) * i) / steps);
        await sleep(stepMs);
        const st = await readState(page);
        samples.push({
          step: i, dx: Math.round(((x1 - x0) * i) / steps), dy: Math.round(((y1 - y0) * i) / steps),
          activeIndex: st.activeIndex, active: st.active, paneTx: st.paneTx,
          sel: st.selText.slice(0, 16), probe: st.probe,
        });
        if (shotAt[i]) await shot(shotAt[i]);
      }
      await page.mouse.up();
      await sleep(360);
      return samples;
    };
    /** 真触屏拖动（CDP Input.dispatchTouchEvent，pointerType=touch）：逐帧读数。 */
    const dragTouch = async ({ x0, y0, x1, y1, steps = 10, stepMs = 18, shotAt = {} }) => {
      const samples = [];
      const touch = (type, x, y) => cdp.send('Input.dispatchTouchEvent', {
        type,
        touchPoints: type === 'touchEnd' ? [] : [{ x, y, radiusX: 6, radiusY: 6, force: 1, id: 1 }],
      });
      if (shotAt[0]) await shot(shotAt[0]);
      await touch('touchStart', x0, y0);
      await sleep(40);
      for (let i = 1; i <= steps; i++) {
        const x = x0 + ((x1 - x0) * i) / steps;
        const y = y0 + ((y1 - y0) * i) / steps;
        await touch('touchMove', x, y);
        await sleep(stepMs);
        const st = await readState(page);
        samples.push({
          step: i, dx: Math.round(x - x0), dy: Math.round(y - y0),
          activeIndex: st.activeIndex, active: st.active, paneTx: st.paneTx,
          preScrollLeft: st.preScrollLeft, hsScrollLeft: st.hsScrollLeft, scrollTop: st.scrollTop,
          probe: st.probe,
        });
        if (shotAt[i]) await shot(shotAt[i]);
      }
      await touch('touchEnd', x1, y1);
      await sleep(420);
      return samples;
    };
    /** 几何：正文行盒 / 空白区 / 代码块 / 横滚容器（起手面坐标）。 */
    const geo = () => page.evaluate(() => {
      const box = (sel) => {
        const el = document.querySelector(sel);
        if (!el) return null;
        const r = el.getBoundingClientRect();
        return { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) };
      };
      const p = document.querySelector('.mf-cv-host #arb-p');
      let line = null;
      if (p) {
        const range = document.createRange();
        range.setStart(p.firstChild, 8);
        range.setEnd(p.firstChild, 22);
        // 选区跨行时 getBoundingClientRect() 是并集盒（x 落到行首 = 误判起点），
        // 取首个行盒 getClientRects()[0] = 起手所在的真实行。
        const r = range.getClientRects()[0] || range.getBoundingClientRect();
        line = { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) };
      }
      return {
        para: box('.mf-cv-host #arb-p'), line, blank: box('.mf-cv-host .arb-blank'),
        pre: box('.mf-cv-host .canvas-md-viewer pre'), hs: box('.mf-cv-host .arb-hscroll'),
        host: box('.mf-cv-host'),
      };
    });
    /** 建立「长按选词后」的真实选区（真机长按即此状态：非空 DOM Selection）。 */
    const selectRange = () => page.evaluate(() => {
      const p = document.querySelector('.mf-cv-host #arb-p');
      const range = document.createRange();
      range.setStart(p.firstChild, 8);
      range.setEnd(p.firstChild, 22);
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(range);
      return sel.toString();
    });
    const clearSel = () => page.evaluate(() => window.getSelection().removeAllRanges());

    /** 起手面命中面读数：命中的 DOM 是谁（防 chrome 悬浮钮罩住正文的假绿/假红）。 */
    const hitAt = (x, y) => page.evaluate(([hx0, hy0]) => {
      const el = document.elementFromPoint(hx0, hy0);
      if (!el) return 'none';
      return (el.id ? '#' + el.id : el.tagName.toLowerCase())
        + (typeof el.className === 'string' && el.className ? '.' + el.className.split(/\s+/)[0] : '');
    }, [x, y]);

    /* ── P0 形态前置 ── */
    await setTab('arb-b');
    await injectDoc();
    const p0 = await readState(page);
    const g0 = await geo();
    ok('P0 canvas 页在位 + 三签 + 活动签=乙 + md 阅读面注入 + host touch-action=pan-y',
      p0.docCount === 3 && p0.active === 'arb-b' && p0.activeIndex === 1 && p0.paneId === 'arb-b'
      && !!g0.para && !!g0.line && p0.hostTouchAction === 'pan-y',
    `文档签=${p0.docCount} active=${p0.active} idx=${p0.activeIndex} pane=${p0.paneId} `
    + `hostTouch=${p0.hostTouchAction} 选区行盒=${g0.line ? `${g0.line.w}x${g0.line.h}@${g0.line.x},${g0.line.y}` : 'null'}`);

    /* ── G1 / A1(a)：非空选区在位 + 起手落在选区内，鼠标横拖 120px ── */
    const selText = await selectRange();
    const s1a = await readState(page);
    await armRecorder();
    const startX = g0.line.x + 12;
    const startY = g0.line.y + Math.round(g0.line.h / 2);
    const hitG1 = await hitAt(startX, startY);
    const g1samples = await dragMouse({
      x0: startX, y0: startY, x1: startX + 120, y1: startY, steps: 10, stepMs: 18,
      shotAt: { 0: 'g1-selection-armed', 5: 'g1-dragging-selection-mid', 10: 'g1-dragging-selection-end' },
    });
    const g1ev = await readSeq();
    const s1b = await readState(page);
    const g1Tx = g1samples.map((s) => s.paneTx);
    const g1MaxTx = Math.max(...g1Tx.map(Math.abs));
    ok('G1 [A1(a) 选区拖动] 非空选区 + 起手在选区内 + 横拖 120px ⇒ 选区未塌陷 + 标签索引不变 + pane 零横移',
      !!selText && !s1b.selCollapsed && s1b.selText === selText && s1b.activeIndex === s1a.activeIndex
      && s1b.active === 'arb-b' && g1MaxTx === 0,
    `选区 ${selText.length} 字（拖动后 ${s1b.selText.length} 字，collapsed=${s1b.selCollapsed}）`
    + ` 标签索引 ${s1a.activeIndex}→${s1b.activeIndex}(${s1a.active}→${s1b.active})`
    + ` paneTx 逐步=[${g1Tx.join(',')}] 峰值=${g1MaxTx} 起手命中=${hitG1}`);
    rec['取证/G1 事件序列'] = {
      pass: true,
      detail: `seq=${g1ev.seq.map((e) => `${e.t}@${e.x}${e.captured ? '·captured' : ''}${e.paneTx ? '·tx' + e.paneTx : ''}`).join(' → ')}`
        + ` ｜ setPointerCapture 调用于=${g1ev.capture.map((c) => c.during).join(',') || 'none'}`,
    };

    /* ── G1b / A1：起手在选区左缘外、横拖进选区 ⇒ 原生拖选延伸生效 ── */
    await selectRange();
    const selBefore = await page.evaluate(() => window.getSelection().toString());
    const g1bSamples = await dragMouse({
      x0: g0.para.x + 10, y0: startY, x1: g0.para.x + 130, y1: startY, steps: 8, stepMs: 18,
    });
    const s1c = await readState(page);
    ok('G1b [A1 原生拖选] 起手在选区左缘外横拖进选区 ⇒ 选区文本真的变了 + 标签索引不变 + pane 零横移',
      !!selBefore && s1c.selText !== selBefore && s1c.selText.length > 0
      && s1c.activeIndex === 1 && Math.max(...g1bSamples.map((s) => Math.abs(s.paneTx))) === 0,
    `选区 "${selBefore.slice(0, 8)}…"(${selBefore.length}字) → "${s1c.selText.slice(0, 8)}…"(${s1c.selText.length}字)`
    + ` 标签索引 1→${s1c.activeIndex} paneTx 峰值=${Math.max(...g1bSamples.map((s) => Math.abs(s.paneTx)))}`);

    /* ── N1 负对照：与 G1 同坐标、同路径、同 dx，只差「该处无选区」⇒ 仍切签 ── */
    await setTab('arb-b');
    await page.evaluate(([para, h]) => {
      // 同几何、无文字：把正文换成与选区行盒同高的空白块（同一起手点，唯一差别 = 无选区）。
      const pane = document.querySelector('.mf-cv-host > .canvas-tab-pane');
      pane.innerHTML = '<div class="canvas-md-scroll canvas-viewer-safe-top"><div class="canvas-md-viewer">'
        + `<div class="arb-blank-n1" style="height:${h}px">空白（同起手点、无选区）</div>`
        + '</div></div>';
    }, [PARA, Math.round(Math.max(g0.line.y + g0.line.h - g0.para.y, 40))]);
    await clearSel();
    await sleep(160);
    const n0 = await readState(page);
    const n1samples = await dragMouse({ x0: startX, y0: startY, x1: startX + 120, y1: startY, steps: 10, stepMs: 18 });
    const n1 = await readState(page);
    const n1MaxTx = Math.max(...n1samples.map((s) => Math.abs(s.paneTx)));
    await shot('n1-negative-control-switched');
    ok('N1 [负对照] 与 G1 同坐标同路径、仅「无选区」⇒ 横滑切签仍生效（有区分度，未被禁掉）',
      n0.activeIndex === 1 && n1.activeIndex === 0 && n1.active === 'arb-a' && n1MaxTx > 40,
    `标签索引 ${n0.activeIndex}→${n1.activeIndex}(${n0.active}→${n1.active}) paneTx 峰值=${n1MaxTx} 起手=(${startX},${startY})`);

    /* ── G2 / A3：空白区横拖过阈 ⇒ 切签 ── */
    await setTab('arb-b');
    await injectDoc();
    await clearSel();
    const g2a = await readState(page);
    const g2g = await geo();
    const gx = g2g.blank.x + 300;
    const gy = g2g.blank.y + 60;
    const g2samples = await dragMouse({
      x0: gx, y0: gy, x1: gx - 120, y1: gy, steps: 10, stepMs: 18,
      shotAt: { 0: 'g2-blank-start', 6: 'g2-blank-dragging', 10: 'g2-blank-over-threshold' },
    });
    const g2b = await readState(page);
    await shot('g2-switched');
    ok('G2 [A3] 空白区横拖 120px（> 48px 提交阈）⇒ 标签真的切了（未加大阈值、未禁用滑动）',
      g2a.activeIndex === 1 && g2b.activeIndex === 2 && g2b.active === 'arb-c',
    `标签索引 ${g2a.activeIndex}→${g2b.activeIndex}(${g2a.active}→${g2b.active}) `
    + `paneTx 逐步=[${g2samples.map((s) => s.paneTx).join(',')}] 起手=(${gx},${gy})`);

    /* ── G3 / A2：代码块内触摸横拖 ⇒ 块内 scrollLeft 变化、标签不变 ── */
    await setTab('arb-b');
    await injectDoc();
    await clearSel();
    const g3a = await readState(page);
    const g3g = await geo();
    const cx = g3g.pre.x + g3g.pre.w - 30;
    const cy = g3g.pre.y + Math.round(g3g.pre.h / 2);
    const g3samples = await dragTouch({
      x0: cx, y0: cy, x1: cx - 120, y1: cy, steps: 10, stepMs: 20,
      shotAt: { 6: 'g3-code-block-hscroll' },
    });
    const g3b = await readState(page);
    ok('G3 [A2] 起点在横向可滚代码块内横拖 ⇒ 块内 scrollLeft 变化 + 标签索引不变',
      (g3b.codeScrollLeft || 0) > (g3a.codeScrollLeft || 0) && g3b.activeIndex === g3a.activeIndex,
    `代码块 overflowX=${g3a.preOverflowX} white-space=${g3a.preWhiteSpace} 行程=${g3a.preMaxScroll} `
    + `code.touchAction=${g3a.preCodeTouch} scrollWidth/clientWidth=${g3a.preScrollWidth}/${g3a.preClientWidth} `
    + `code=${g3a.preCodeWidth}x${g3a.preCodeHeight} codeWS=${g3a.preCodeWhiteSpace} codeOW=${g3a.preCodeOverflowWrap} `
    + `pre文本长=${g3a.preTextLen} preRectW=${g3a.preRectW} fontSize=${g3a.preFontSize} `
    + `code.ovX=${g3a.preCodeOverflowX} code.sw=${g3a.preCodeScrollWidth} code.disp=${g3a.preCodeDisplay} `
    + `块内(scrollLeft 真容器=code) ${g3a.codeScrollLeft}→${g3b.codeScrollLeft} 可滚行程=${g3a.codeMaxScroll} `
    + `标签索引 ${g3a.activeIndex}→${g3b.activeIndex} paneTx 峰值=${Math.max(...g3samples.map((s) => Math.abs(s.paneTx)))}`);

    /* ── G3b / A2 定向腿：非内容手势面的横滚容器（改前被切卡抢走 / 改后被 A2 让路） ── */
    await setTab('arb-b');
    await injectDoc();
    await clearSel();
    const g3c = await readState(page);
    const g3d = await geo();
    const hx = g3d.hs.x + g3d.hs.w - 40;
    const hy = g3d.hs.y + Math.round(g3d.hs.h / 2);
    const g3dsamples = await dragTouch({
      x0: hx, y0: hy, x1: hx - 120, y1: hy, steps: 10, stepMs: 20,
      shotAt: { 6: 'g3b-hscroll-container' },
    });
    const g3e = await readState(page);
    ok('G3b [A2 定向腿] 非内容手势面的横滚容器内横拖 ⇒ 容器 scrollLeft 变化 + 标签索引不变',
      (g3e.hsScrollLeft || 0) > (g3c.hsScrollLeft || 0) && g3e.activeIndex === g3c.activeIndex,
    `容器行程=${g3c.hsMaxScroll} scrollLeft ${g3c.hsScrollLeft}→${g3e.hsScrollLeft} `
    + `标签索引 ${g3c.activeIndex}→${g3e.activeIndex} paneTx 峰值=${Math.max(...g3dsamples.map((s) => Math.abs(s.paneTx)))}`);

    /* ── G4 / A4：纵向拖动 ⇒ 页面纵向滚动量变化、标签不变 ── */
    await setTab('arb-b');
    await injectDoc();
    await clearSel();
    await page.evaluate(() => { const s = document.querySelector('.mf-cv-host .canvas-md-scroll'); if (s) s.scrollTop = 0; });
    await sleep(140);
    const g4a = await readState(page);
    const g4g = await geo();
    const vx = g4g.blank.x + 150;
    const vy = g4g.blank.y + 80;
    const g4samples = await dragTouch({
      x0: vx, y0: vy, x1: vx, y1: vy - 220, steps: 10, stepMs: 20,
      shotAt: { 6: 'g4-vertical-drag' },
    });
    const g4b = await readState(page);
    ok('G4 [A4] 纵拖 220px ⇒ 页面纵向滚动量变化 + 标签索引不变',
      (g4b.scrollTop || 0) > (g4a.scrollTop || 0) && g4b.activeIndex === g4a.activeIndex,
    `scrollTop ${g4a.scrollTop}→${g4b.scrollTop} 标签索引 ${g4a.activeIndex}→${g4b.activeIndex} `
    + `paneTx 峰值=${Math.max(...g4samples.map((s) => Math.abs(s.paneTx)))}`);

    /* ── P1 保留能力：点按 + 拖选仍能选字，且不切签 ── */
    await setTab('arb-b');
    await injectDoc();
    await clearSel();
    const p1g = await geo();
    const tapX = p1g.para.x + 10;
    const tapY = p1g.line.y + Math.round(p1g.line.h / 2);
    await page.mouse.move(tapX, tapY);
    await page.mouse.down();
    for (let i = 1; i <= 6; i++) {
      await page.mouse.move(tapX + (72 * i) / 6, tapY);
      await sleep(16);
    }
    await page.mouse.up();
    await sleep(180);
    const p1 = await readState(page);
    ok('P1 保留能力：点按 + 拖选仍能选字（选区非空）且不切签',
      p1.selText.length > 0 && p1.activeIndex === 1,
    `选区="${p1.selText.slice(0, 12)}…"(${p1.selText.length}字) 标签索引=${p1.activeIndex}`);

    /* ── P2 零 pageerror ── */
    ok('P2 全程零 pageerror', pageErrors.length === 0, pageErrors.length ? pageErrors.join(' | ') : '0 error');
    rec['证据/帧'] = { pass: true, detail: shots.join(', ') };
  } catch (err) {
    fails += 1;
    const line = `FAIL  EXCEPTION  — ${err && err.stack ? String(err.stack).split('\n')[0] : String(err)}`;
    console.log(line);
    lines.push(line);
    rec.EXCEPTION = { pass: false, detail: String(err && err.message ? err.message : err) };
  } finally {
    await ctx.close().catch(() => {});
    await browser.close().catch(() => {});
    await new Promise((r) => server.close(r));
  }
  return { fails, lines, readings: rec, shots };
}

/* ══ 主流程 ═══════════════════════════════════════════════════════════ */
const report = { phase: PHASE, web: WEB, viewport: VIEW, startedAt: new Date().toISOString() };
console.log(`\n═══ canvas 手势仲裁（phase=${PHASE}，web=${WEB}，390×844 hasTouch）═══`);
let result;
try {
  result = await run();
} catch (err) {
  result = { fails: 1, lines: [`FAIL  BOOT — ${err && err.message ? err.message : err}`], readings: {}, shots: [] };
  console.log(result.lines[0]);
}
report.finishedAt = new Date().toISOString();
report.fails = result.fails;
report.readings = result.readings;
report.shots = result.shots;
writeFileSync(join(OUT, 'readings.json'), JSON.stringify(report, null, 2) + '\n');
const legs = Object.entries(result.readings).filter(([k]) => !k.includes('/'));
console.log(`\n═══ 汇总（phase=${PHASE}）═══`);
console.log(`  legs=${legs.length} PASS=${legs.filter(([, v]) => v.pass).length} FAIL=${result.fails}`);
console.log(`  证据目录 = ${OUT}`);
console.log(result.fails === 0 ? '\nRESULT: GREEN' : `\nRESULT: RED（${result.fails} FAIL）`);
process.exit(result.fails === 0 ? 0 : 1);
