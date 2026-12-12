#!/usr/bin/env node
// ask-dock-no-horizontal-overflow.spec.mjs — Ask 会话横轴锁定回归（2026-12-12 批）
//
// 作者令（2026-12-12 00:29，附手机端截图 IMG_2497）逐字：
//   「就是我们的 ask 会话会出现像这种可以横向滚动的问题。我们的 ask 会话也要做这种
//    横向滚动的限制，让它的尺寸只能根据窗口背景调整时而变化，要完全锁定横向滚动」
//
// 本 spec 钉的就是这条不变量（与 tests/main-chat-overflow-matrix.spec.mjs 对主会话
// 的同名判据同族、同口径）：
//   L1 外层 Ask 容器（.ask-dock / .ask-colwrap / .ask-col）scrollWidth ≤ clientWidth；
//   L2 把 scrollLeft 赋任意值后仍必须为 0（三容器逐条）；
//   L3 桌面 touchpad 横滑（mouse.wheel deltaX）不带偏消息列；
//   L4 手机 375 触屏横拖不带偏消息列，也不带动页面（documentElement 不横向溢出）；
//   L5 宽内容仍在**自己的**局部容器里可读：.md-table-wrap 可横滚（scrollWidth >
//      clientWidth 且 scrollLeft 真能 > 0）、代码块 pre 同理；
//   L6 敌对宽块（临时把一个**没进滚动壳的宽表**塞进气泡）：外层三容器判据全部照旧
//      成立 —— 锁的语义是「任何后来者塞进来的未知宽块都不得拖动会话」，不是「这批
//      内容刚好不宽」。
//
// 渲染腿 = 产品真实链路：workspace-open-item 开 md 卡 → .ask-fab 开窗 → 引擎帧
// askState（ws.js 真实分发 → askDialog.consume → render()）。不直写 DOM，除 L6 的
// 敌对块（那条本来就是要测「外部塞进来的未知块」）。
//
// 红/绿取证（本批实跑）：`NEBFLOW_WEB_ROOT=<改前 web 根>` 跑本件 ⇒ 4/4 红
// （.ask-col overflow-x = auto、列壳非 clip 层、敌对腿 .ask-col widened 913≫325 且
// scrollLeft 可拖到 300）；缺省根（本批）⇒ 4/4 绿。
//
// Run: node tests/ask-dock-no-horizontal-overflow.spec.mjs
// 可选 env：ASK_HLOCK_EVIDENCE（截图目录，缺省 worktree 内 .stand/tmp 交付位）。

import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { createSession, loadPlaywright, settle } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE = process.env.ASK_HLOCK_EVIDENCE
  || 'D:/stand/stand/.stand/tmp/task-4626-9246e7c1/evidence';
mkdirSync(EVIDENCE, { recursive: true });

const LONG_TOKEN = 'horizontal_overflow_lock_verification_target_without_any_spaces_alpha_beta_gamma_delta_epsilon';
const WIDE_TABLE = [
  '| Col1_Identifier | Col2_Endpoint | Col3_Method | Col4_PayloadSize | Col5_LatencyMs | Col6_Status | Col7_RegionZone | Col8_TraceChecksum |',
  '| --- | --- | --- | --- | --- | --- | --- | --- |',
  '| req-0001-alpha | /api/v2/sessions/stream/events | POST | 128492 bytes | 42.7 ms | 200 OK | cn-hangzhou-az1 | sha256:9f86d081884c7d659a2feaa0c55ad015 |',
  '| req-0002-beta | /api/v2/canvas/documents/render | GET | 892104 bytes | 118.4 ms | 200 OK | us-west-2b | sha256:4b227777d4dd1fc61c6f884f48641d02 |',
].join('\n');

const RICH_ANSWER = `## 结论

乐条实验研究指出，沉积时约 1.2 mm 的膜厚对系统性能有强烈依赖；对于两端电荷比法，充目标约为 10 mm 的影响可以忽略。当前这些数值没有台架实测保证。

${WIDE_TABLE}

路径：\`/Users/administrator/workspace/stand-monorepo/packages/subsystems/deep/nested/directory/without_any_spaces/${LONG_TOKEN}.scala\`

\`\`\`javascript
const veryLongUnbrokenConfigurationPipeline = { endpoint: "https://api.example.com/v2/stream/events/dispatch/${LONG_TOKEN}", timeoutMs: 30000, retryBackoffFactor: 1.5 };
\`\`\`

${LONG_TOKEN}
`;

const MATRIX = [
  { name: 'mobile-dark', width: 375, height: 812, touch: true, theme: 'dark', shot: true },
  { name: 'mobile-light', width: 375, height: 812, touch: true, theme: 'light', shot: true },
  { name: 'desktop-dark', width: 1440, height: 900, touch: false, theme: 'dark', shot: false },
  { name: 'desktop-light', width: 1440, height: 900, touch: false, theme: 'light', shot: false },
];

/** 三容器 + 页面级读数；顺带逐条试写 scrollLeft，值必须回 0。 */
const MEASURE = () => {
  const pick = (sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    const cs = getComputedStyle(el);
    const before = el.scrollLeft;
    el.scrollLeft = 240;
    const after = el.scrollLeft;
    el.scrollLeft = 0;
    return {
      sel,
      sw: el.scrollWidth,
      cw: el.clientWidth,
      scrollLeftBefore: before,
      scrollLeftAfterSet: after,
      overflowX: cs.overflowX,
      overflowY: cs.overflowY,
      touchAction: cs.touchAction,
    };
  };
  const col = document.querySelector('.ask-col');
  const colRect = col ? col.getBoundingClientRect() : null;
  const bubbles = [...document.querySelectorAll('.ask-dock .ask-bub')].map((b) => {
    const r = b.getBoundingClientRect();
    return { right: Math.round(r.right), left: Math.round(r.left), w: Math.round(r.width), sw: b.scrollWidth, cw: b.clientWidth };
  });
  return {
    bubbles: bubbles.length,
    doc: { sw: document.documentElement.scrollWidth, iw: window.innerWidth, sl: document.documentElement.scrollLeft },
    dock: pick('.ask-dock'),
    colwrap: pick('.ask-colwrap'),
    col: pick('.ask-col'),
    colRect: colRect ? { left: Math.round(colRect.left), right: Math.round(colRect.right) } : null,
    bubblesInfo: bubbles,
    tableWrap: (() => {
      const w = document.querySelector('.ask-dock .md-table-wrap');
      if (!w) return null;
      w.scrollLeft = 240;
      const sl = w.scrollLeft;
      w.scrollLeft = 0;
      return { sw: w.scrollWidth, cw: w.clientWidth, scrollLeftAfterSet: sl, overflowX: getComputedStyle(w).overflowX };
    })(),
    pre: (() => {
      const p = document.querySelector('.ask-dock .ask-bub.ai pre');
      if (!p) return null;
      p.scrollLeft = 240;
      const sl = p.scrollLeft;
      p.scrollLeft = 0;
      return { sw: p.scrollWidth, cw: p.clientWidth, scrollLeftAfterSet: sl, overflowX: getComputedStyle(p).overflowX };
    })(),
  };
};

const failures = [];
const record = (cfg, reason, extra) => failures.push({ case: cfg.name, reason, ...extra });

const browser = await loadPlaywright().mod.chromium.launch({ headless: true });
try {
  for (const cfg of MATRIX) {
    const s = await createSession(browser, {
      width: cfg.width, height: cfg.height, isMobile: cfg.touch, hasTouch: cfg.touch, colorScheme: cfg.theme,
    });
    try {
      await s.boot({ messages: [] });
      await s.page.evaluate((theme) => document.documentElement.setAttribute('data-theme', theme), cfg.theme);
      await s.page.evaluate((md) => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', {
          detail: {
            id: 'file:/tmp/ask-hlock.md', itemType: 'markdown', title: 'ask-hlock.md',
            content: md, absPath: '/tmp/ask-hlock.md', pinned: true, size: md.length,
          },
        }));
      }, '# 文档\n\n正文。');
      await s.page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer', { state: 'visible', timeout: 15000 });
      await settle(s.page, 200);

      await s.page.click('.ask-fab');
      await settle(s.page, 350);
      const opened = await s.page.evaluate(() => {
        const d = document.querySelector('.ask-dock');
        return !!d && !d.classList.contains('closed');
      });
      if (!opened) record(cfg, 'ask dock did not open');

      // 真实帧链路：askState（file 对齐 ⇒ 绑定到该文件的 ask 会话账）
      await s.frame({
        type: 'askState', sessionId: 'ask-hlock01', file: '/tmp/ask-hlock.md',
        messages: [
          { role: 'user', text: '这份文件的结论是什么？', timestamp: Date.now() - 120000 },
          { role: 'ai', text: RICH_ANSWER, timestamp: Date.now() - 60000 },
        ],
      });
      await settle(s.page, 400);

      // ── L1/L2/L5：真实宽内容 ────────────────────────────────────────────
      const m = await s.page.evaluate(MEASURE);
      if (m.bubbles < 2) record(cfg, 'expected ≥2 bubbles (user + ai)', { bubbles: m.bubbles });
      for (const key of ['dock', 'colwrap', 'col']) {
        const r = m[key];
        if (!r) { record(cfg, `missing ${key}`); continue; }
        if (r.sw > r.cw + 1) record(cfg, `${key} scrollWidth > clientWidth`, { read: r });
        if (r.scrollLeftAfterSet !== 0) record(cfg, `${key} scrollLeft stayed non-zero`, { read: r });
        if (r.scrollLeftBefore !== 0) record(cfg, `${key} scrollLeft drifted`, { read: r });
      }
      if (m.doc.sw > m.doc.iw) record(cfg, 'documentElement overflows horizontally', { doc: m.doc });
      if (m.col && m.col.overflowX !== 'clip' && m.col.overflowX !== 'hidden') {
        record(cfg, '.ask-col overflow-x not locked', { overflowX: m.col.overflowX });
      }
      if (m.colwrap && m.colwrap.overflowX !== 'clip') {
        record(cfg, '.ask-colwrap not the clip layer', { overflowX: m.colwrap.overflowX, overflowY: m.colwrap.overflowY });
      }
      if (m.colwrap && m.colwrap.overflowY !== 'visible') {
        record(cfg, '.ask-colwrap lost overflow-y:visible (pass-under geometry)', { overflowY: m.colwrap.overflowY });
      }
      // 气泡不得越过列右缘 / 不得把宽度传给祖先（scrollLeft 不可被外部设定：
      // `overflow-x: clip` 的元素不进滚动容器集合，scrollWidth 仍如实报内容宽，
      // 那是读数不是溢出——判据落在外层三容器上，见上）。
      for (const b of m.bubblesInfo) {
        if (m.colRect && b.right > m.colRect.right + 1) record(cfg, 'bubble past column right edge', { bubble: b, col: m.colRect });
        if (b.w > (m.colRect ? m.colRect.right - m.colRect.left + 1 : 0)) record(cfg, 'bubble wider than column', { bubble: b, col: m.colRect });
      }
      // L5 局部可读（宽内容在自己家里滚，不靠外层）
      if (!m.tableWrap) record(cfg, 'no .md-table-wrap rendered');
      else {
        if (!(m.tableWrap.sw > m.tableWrap.cw)) record(cfg, 'wide table has no local scroll', { read: m.tableWrap });
        if (!(m.tableWrap.scrollLeftAfterSet > 0)) record(cfg, 'wide table local scroll not usable', { read: m.tableWrap });
      }
      if (m.pre && !(m.pre.sw > m.pre.cw)) record(cfg, 'wide code block has no local scroll', { read: m.pre });

      // ── L3/L4：交互口径 —— 手势落点 = 宽表本体（宽内容自己的滚动口）──────
      // 语义：横手势只带动**局部**滚动口，外层三容器与页面一律不动。
      const tableBox = await s.page.locator('.ask-dock .md-table-wrap').first().boundingBox();
      const colBox = await s.page.locator('.ask-col').boundingBox();
      const box = tableBox && colBox
        ? {
          x: Math.max(tableBox.x, colBox.x),
          y: Math.max(tableBox.y, colBox.y),
          width: Math.min(tableBox.x + tableBox.width, colBox.x + colBox.width) - Math.max(tableBox.x, colBox.x),
          height: Math.min(tableBox.y + tableBox.height, colBox.y + colBox.height) - Math.max(tableBox.y, colBox.y),
        }
        : colBox;
      if (box) {
        const cx = box.x + Math.min(box.width / 2, 120);
        const cy = box.y + Math.min(Math.max(box.height / 2, 4), 20);
        if (cfg.touch) {
          const cdp = await s.page.context().newCDPSession(s.page);
          await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x: cx, y: cy }] });
          for (let i = 1; i <= 6; i += 1) {
            await cdp.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [{ x: cx - i * 26, y: cy }] });
          }
          await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
          await s.page.waitForTimeout(150);
        } else {
          await s.page.mouse.move(cx, cy);
          await s.page.mouse.wheel(320, 0); // 横向滚轮（touchpad 横滑同一通道）
          await s.page.waitForTimeout(180);
        }
        const after = await s.page.evaluate(() => ({
          col: document.querySelector('.ask-col').scrollLeft,
          colwrap: document.querySelector('.ask-colwrap').scrollLeft,
          dock: document.querySelector('.ask-dock').scrollLeft,
          table: (() => { const w = document.querySelector('.ask-dock .md-table-wrap'); return w ? w.scrollLeft : null; })(),
          doc: document.documentElement.scrollLeft,
        }));
        if (after.col !== 0) record(cfg, 'gesture drove .ask-col horizontally', after);
        if (after.colwrap !== 0) record(cfg, 'gesture drove .ask-colwrap horizontally', after);
        if (after.dock !== 0) record(cfg, 'gesture drove .ask-dock horizontally', after);
        if (after.doc !== 0) record(cfg, 'gesture drove the page horizontally', after);
        if (after.table === 0) record(cfg, 'gesture did not scroll the wide table locally', after);
      } else record(cfg, 'no .ask-col box to gesture on');

      // ── L6：敌对宽块（未知宽块不得拖动会话）──────────────────────────
      // 载体刻意选「**没进滚动壳的宽表**」= 这条不变量在现实里唯一会遇到的形态
      // （任何绕过 .md-table-wrap 直接落进气泡的表格/定宽块；nowrap 单元格让它天然
      // 超过列宽）。改前这就是作者 IMG_2497 的现场：列被撑成横滚容器，手指一划整块
      // 消息流左偏、右缘露空白；改后列壳是 clip 层，内容不传递宽度、也就无从拖动。
      const hostile = await s.page.evaluate(() => {
        const bub = document.querySelector('.ask-dock .ask-bub.ai');
        if (!bub) return null;
        const tb = document.createElement('table');
        tb.id = 'ask-hlock-hostile';
        const head = tb.createTHead().insertRow(-1);
        const body = tb.createTBody().insertRow(-1);
        for (let i = 1; i <= 8; i += 1) {
          const th = document.createElement('th');
          th.textContent = `Col${i}_Identifier`;
          head.appendChild(th);
          const td = document.createElement('td');
          td.textContent = `/api/v2/segments/${i}/stream/events`;
          body.appendChild(td);
        }
        bub.appendChild(tb);
        const el = (sel) => document.querySelector(sel);
        const read = (sel) => {
          const n = el(sel);
          if (!n) return null;
          n.scrollLeft = 300;
          const after = n.scrollLeft;
          n.scrollLeft = 0;
          return { sw: n.scrollWidth, cw: n.clientWidth, after };
        };
        return {
          dock: read('.ask-dock'),
          colwrap: read('.ask-colwrap'),
          col: read('.ask-col'),
          bubble: read('.ask-bub.ai'),
          doc: [document.documentElement.scrollWidth, window.innerWidth],
        };
      });
      if (!hostile) record(cfg, 'hostile leg: no ai bubble');
      else {
        // 消息列本体：改前这是唯一的真受害者（列 = 横滚容器 ⇒ scrollWidth 913、
        // scrollLeft 可被拖到 300 = 作者截图里「整块消息流横移」的机制）。
        if (hostile.col.sw > hostile.col.cw + 1) record(cfg, 'hostile: .ask-col widened', hostile.col);
        if (hostile.col.after !== 0) record(cfg, 'hostile: .ask-col scrollable', hostile.col);
        for (const key of ['colwrap', 'dock']) {
          if (hostile[key].sw > hostile[key].cw + 1) record(cfg, `hostile: ${key} widened`, hostile[key]);
          if (hostile[key].after !== 0) record(cfg, `hostile: ${key} scrolled`, hostile[key]);
        }
        // 气泡本体：宽度不随内容长（clip 层 ⇒ 内容宽不传递），scrollLeft 不可被设定。
        if (hostile.bubble.after !== 0) record(cfg, 'hostile: bubble scrolled', hostile.bubble);
        if (hostile.bubble.cw > (m.colRect ? m.colRect.right - m.colRect.left + 1 : hostile.bubble.cw)) {
          record(cfg, 'hostile: bubble widened', hostile.bubble);
        }
        if (hostile.doc[0] > hostile.doc[1]) record(cfg, 'hostile: page overflow', { doc: hostile.doc });
      }
      await settle(s.page, 120);

      // ── L7：尺寸只跟窗口走（作者令「让它的尺寸只能根据窗口背景调整时而变化」）──
      // 视口收窄后，列宽必须跟着窗口重新落定（而不是被内容宽度钉住），且横轴判据照旧。
      const narrow = cfg.width - (cfg.touch ? 55 : 416);
      await s.page.setViewportSize({ width: narrow, height: cfg.height });
      await settle(s.page, 250);
      const resized = await s.page.evaluate(() => {
        const col = document.querySelector('.ask-col');
        const colwrap = document.querySelector('.ask-colwrap');
        if (!col || !colwrap) return null;
        col.scrollLeft = 220;
        const colAfter = col.scrollLeft;
        col.scrollLeft = 0;
        const r = col.getBoundingClientRect();
        return {
          iw: window.innerWidth,
          colW: Math.round(r.width), colCw: col.clientWidth, colSw: col.scrollWidth, colAfter,
          wrapCw: colwrap.clientWidth, wrapSw: colwrap.scrollWidth,
          docSw: document.documentElement.scrollWidth,
        };
      });
      if (!resized) record(cfg, 'resize leg: no column');
      else {
        // 窗口变窄 ⇒ 列宽同步变窄（内容宽度不得成为下限）
        if (!(resized.colCw < m.col.cw - 10)) record(cfg, 'column did not follow the narrower viewport', resized);
        if (resized.colSw > resized.colCw + 1) record(cfg, 'resized: column overflows horizontally', resized);
        if (resized.colAfter !== 0) record(cfg, 'resized: column scrollable', resized);
        if (resized.wrapSw > resized.wrapCw + 1) record(cfg, 'resized: column shell overflow', resized);
        if (resized.docSw > resized.iw) record(cfg, 'resized: page overflow', resized);
      }
      await s.page.setViewportSize({ width: cfg.width, height: cfg.height });
      await settle(s.page, 200);

      if (cfg.shot) {
        // 「用户横拖之后」的实拍：把列 reset 到 0 再赋值 300（= 手指划出去那一下），
        // 改前列会真的停在 300（内容左偏、右缘露出空白 = 作者 IMG_2497 的现场），
        // 改后列不是滚动容器 ⇒ 退回 0，画面与横拖前逐像素相同。这一对照就是交付给
        // 作者的实拍对比图（before = 改前 web 根，after = 本批）。
        await s.page.evaluate(() => {
          const col = document.querySelector('.ask-col');
          const wrap = document.querySelector('.ask-dock .md-table-wrap');
          if (wrap) wrap.scrollLeft = 0;
          if (col) { col.scrollTop = col.scrollHeight; col.scrollLeft = 0; col.scrollLeft = 300; }
        });
        await settle(s.page, 150);
        await s.page.locator('.ask-dock').screenshot({ path: join(EVIDENCE, `${cfg.name}-1-ask.png`), animations: 'disabled' });
        await s.page.screenshot({ path: join(EVIDENCE, `${cfg.name}-2-page.png`), animations: 'disabled' });
        // 局部可读性取证：宽表在自己的滚动口里滚到 240（外层不动）。
        await s.page.evaluate(() => {
          const wrap = document.querySelector('.ask-dock .md-table-wrap');
          if (wrap) wrap.scrollLeft = 240;
        });
        await settle(s.page, 150);
        await s.page.locator('.ask-dock').screenshot({ path: join(EVIDENCE, `${cfg.name}-3-table-scrolled.png`), animations: 'disabled' });
      }
      await s.page.evaluate(() => document.querySelector('#ask-hlock-hostile')?.remove());
      console.log(JSON.stringify({ case: cfg.name, ok: true, dock: m.dock, colwrap: m.colwrap, col: m.col, tableWrap: m.tableWrap }));
    } finally {
      await s.close();
    }
  }
} finally {
  await browser.close();
}

assert.deepEqual(failures, [], JSON.stringify(failures, null, 2));
console.log(`PASS ask-dock-no-horizontal-overflow: ${MATRIX.length} matrix cases (mobile 375 / desktop 1440 × light/dark) × (rich content + gesture + hostile wide block)`);
