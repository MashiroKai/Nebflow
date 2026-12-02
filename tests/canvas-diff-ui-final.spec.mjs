#!/usr/bin/env node
// canvas-diff-ui-final.spec.mjs — 定稿五条（§9.1）UI 终态验收（canvas-diff-p0-ui 批，
// 2026-12-02；设计定稿 = 作者选 B 并派的 §9.1，方案 §七清单逐项映射）。
//
//   ① 顶部去重：吸顶条无文件名/路径（手机+桌面；桌面前提 = .canvas-header 已显文件
//      名，canvas.js deckTitleNameEl），只留 +N/−M 与 ‹ i/N ›，hairline 细线 + 透明底。
//   ② 块尾幽灵行：merge 控件行改**块内尾行**（flex order 尾置；vendor 把 .cm-chunkButtons
//      建为 .cm-deletedChunk 首子件，CSS order 尾置近似块尾 —— 纯增块按钮行在增行上方，
//      报告已标注），上边 1px dashed 细线，✓/✗ 图标-only 圆钮（透明底+细线框，≥44×44）。
//   ③ 单勾=这一块 / 双勾=全部剩余块：底带（手机 band-left / 桌面 pane-left）与角落
//      钮换双勾 ✓✓ / 双叉 ✗✗ 图标-only，悬停 title「全部接受/全部拒绝」，协议不变
//      （accept 全量 = hunkId=null 帧；单勾带 hunkId）。
//   ④ 整屏唯一实心 = Ask：Diff 视角内 .ask-fab 实心（--btn-primary-*），.canvas-diff-fab
//      全幽灵（透明底）。
//   ⑤ 不动项：M6/M9/M12/M14/M15 照旧（由既有闸背书，本 spec 不重复）。
//
// 两条腿（装置分工）：
//   腿 A（fixture 单文件 http server，同 mobile-diff-baseline 装置）：语义/回调/桌面
//       computed（F 系）+ 1440×900 亮暗截图；
//   腿 B（真前端源码树 visual-harness，375×844 × 亮暗）：真链 Diff 视角的吸顶条内容 /
//       块尾行 / 底带双勾 / Ask 实心（U 系）+ 截图 + unfix 负控（撤修复必红）。
//
// 运行：node tests/canvas-diff-ui-final.spec.mjs [OUT_DIR]

import { chromium } from 'playwright';
import { existsSync, mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, launchBrowser, createSession, settle, webRoot } from '../scripts/lib/visual-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const WEB_DIR = webRoot() || resolve(REPO, 'src/main/resources/web');
const HARNESS_SRC = resolve(HERE, 'fixtures/canvas-diff-ui-final/harness.html');
const PORT = Number(process.env.PORT || 8319);
const BASE = `http://127.0.0.1:${PORT}`;
const OUT = process.argv[2] && !process.argv[2].startsWith('--')
  ? process.argv[2] : join(REPO, 'evidence', 'canvas-diff-ui-final');
mkdirSync(OUT, { recursive: true });

const rows = [];
let pass = 0, fail = 0;
const record = (id, name, ok, readout) => {
  rows.push({ id, name, verdict: ok ? 'PASS' : 'FAIL', readout });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${id}  ${name}\n        ${readout}`);
  if (ok) pass += 1; else fail += 1;
};

// ── 腿 A 装置：fixture 静态服务 ──────────────────────────────────────────────
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/__harness.html') {
    res.writeHead(200, { 'Content-Type': MIME['.html'] });
    res.end(readFileSync(HARNESS_SRC));
    return;
  }
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR) || !existsSync(file)) { res.writeHead(404); res.end('not found'); return; }
  res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
  res.end(readFileSync(file));
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

/** 页内材质/几何探针（腿 A；review=flow 面块尾行，desk=tab 形态吸顶条+实心面）。 */
const PROBE_A = `(() => {
  const R = (el) => { const r = el.getBoundingClientRect(); return { x:+r.x.toFixed(2), y:+r.y.toFixed(2), w:+r.width.toFixed(2), h:+r.height.toFixed(2) }; };
  const cs = (el) => getComputedStyle(el);
  const alpha0 = (c) => /rgba?\\(\\s*0(?:,\\s*0){2}(?:,\\s*0)?\\s*\\)/.test(c) || c === 'transparent';
  const chunkBtns = [...document.querySelectorAll('#review .nf-dv-chunkbtn')].map((b) => {
    const row = b.closest('.cm-chunkButtons');
    const chunk = b.closest('.cm-deletedChunk');
    const del = chunk ? chunk.querySelector('.cm-deletedLine') : null;
    const dels = chunk ? [...chunk.querySelectorAll('.cm-deletedLine')] : [];
    const lastDel = dels.length ? dels[dels.length - 1] : null;
    const s = cs(b);
    return {
      text: (b.textContent || '').trim(),
      hasSvg: !!b.querySelector('svg'),
      box: R(b),
      bg: s.backgroundColor, bgTransparent: alpha0(s.backgroundColor),
      border: s.borderTopWidth + ' ' + s.borderTopStyle,
      svgPolylines: b.querySelectorAll('svg polyline').length,
      svgLines: b.querySelectorAll('svg line').length,
      scope: b.getAttribute('data-scope'),
      rowPosition: row ? cs(row).position : null,
      rowBorderTop: row ? cs(row).borderTopStyle + ' ' + cs(row).borderTopWidth : null,
      rowTop: row ? Math.round(row.getBoundingClientRect().top) : null,
      firstDelTop: del ? Math.round(del.getBoundingClientRect().top) : null,
      lastDelBottom: lastDel ? Math.round(lastDel.getBoundingClientRect().bottom) : null,
      rowOrder: row ? cs(row).order : null,
    };
  });
  const subbar = document.querySelector('#desk-root .nf-dv-subbar');
  const s = subbar ? cs(subbar) : null;
  const ask = document.querySelector('#desk-ask');
  const fabBtns = [...document.querySelectorAll('#desk-pane .canvas-diff-fab')].map((b) => {
    const c = cs(b);
    return { cls: b.className.replace(/canvas-button g2-fab /, ''), bg: c.backgroundColor,
      bgTransparent: alpha0(c.backgroundColor), backdrop: c.backdropFilter || c.webkitBackdropFilter || 'none' };
  });
  return {
    chunkBtns,
    subbar: subbar ? {
      file: !!subbar.querySelector('.nf-dv-subbar-file'),
      counts: (subbar.querySelector('.nf-dv-subbar-counts') || {}).textContent || null,
      navpos: (subbar.querySelector('.nf-dv-navpos') || {}).textContent || null,
      navbtns: subbar.querySelectorAll('.nf-dv-navbtn').length,
      borderBottom: s.borderBottomWidth + ' ' + s.borderBottomStyle,
      bg: s.backgroundColor, bgTransparent: alpha0(s.backgroundColor),
    } : null,
    askFab: ask ? { bg: cs(ask).backgroundColor, bgTransparent: alpha0(cs(ask).backgroundColor) } : null,
    fabBtns,
  };
})()`;

const browser = await chromium.launch();
try {
  // ══ 腿 A：fixture（1440×900 桌面档；亮暗两档）═════════════════════════════
  for (const theme of ['dark', 'light']) {
    const ctx = await browser.newContext({
      viewport: { width: 1440, height: 900 }, colorScheme: theme, deviceScaleFactor: 1,
    });
    const page = await ctx.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
    await page.goto(BASE + '/__harness.html');
    await page.waitForFunction('window.__nfFinalReady === true', null, { timeout: 20000 });
    await page.waitForTimeout(250);
    const p = await page.evaluate(PROBE_A);

    const tag = `A-${theme}`;

    // F1 ②块尾钮：图标-only（零文本 + svg 在场）、≥44×44、透明底、1px 细线框
    const cb = p.chunkBtns;
    record(`F1-${tag}`, '②块尾钮：图标-only（零可见文本 + svg 在场）+ ≥44×44 + 透明底 + 1px 细线框',
      cb.length === 4 && cb.every((b) => !b.text && b.hasSvg && b.box.w >= 43.5 && b.box.h >= 43.5
        && b.bgTransparent && b.border === '1px solid'),
      cb.map((b) => `text="${b.text}" svg=${b.hasSvg} box=${b.box.w}x${b.box.h} bg=${b.bg} border=${b.border}`).join(' | '));

    // F2 ②块尾行：static 尾行序（行底 ≥ 末删行底；纯增块无删行 lastDel=null，行序
    // 跳过 —— vendor 把控件行建为块首子件、无删行可尾置，报告已标注该近似落位）、
    // 上边 dashed、order 尾置
    record(`F2-${tag}`, '②块尾行：控件行 static + order 尾置 + 上边 1px dashed + 有删行块行位在删行之后',
      cb.length === 4 && cb.every((b) => b.rowPosition === 'static' && b.rowOrder === '99'
        && String(b.rowBorderTop).startsWith('dashed')
        && (b.lastDelBottom === null || (b.rowTop !== null && b.rowTop >= b.lastDelBottom))),
      cb.map((b) => `pos=${b.rowPosition} order=${b.rowOrder} borderTop=${b.rowBorderTop} row@${b.rowTop} lastDel@${b.lastDelBottom}`).join(' | '));

    // F3 ③单勾 = 这一块：块 1 接受 → 只本块落状态 + 回调带对 hunkId
    const f3 = await page.evaluate(async () => {
      window.__resetChunkActions();
      const btns = [...document.querySelectorAll('#review .nf-dv-chunkbtn-accept')];
      btns[0].dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
      await new Promise((r) => setTimeout(r, 120));
      const chunks = [...document.querySelectorAll('#review .cm-deletedChunk')];
      return {
        actions: window.__chunkActions(),
        states: chunks.map((c) => c.getAttribute('data-chunk-state')),
      };
    });
    record(`F3-${tag}`, '③单勾只作用本块：块 1 接受 ⇒ 回调 {h0,accept} + 仅块 1 落 accepted',
      f3.actions.length === 1 && f3.actions[0].hunkId === 'h0' && f3.actions[0].action === 'accept'
        && f3.states[0] === 'accepted' && !f3.states[1],
      `actions=${JSON.stringify(f3.actions)} states=${JSON.stringify(f3.states)}`);

    // F4 ③双勾协议 = 全量（hunkId=null 帧）：点全部接受 → 两块全落 accepted
    const f4 = await page.evaluate(async () => {
      window.__resetChunkActions();
      const btn = document.querySelector('#review .nf-dv-actionbtn[data-chunk-action="accept"]');
      btn.click();
      await new Promise((r) => setTimeout(r, 120));
      const chunks = [...document.querySelectorAll('#review .cm-deletedChunk')];
      return { actions: window.__chunkActions(), states: chunks.map((c) => c.getAttribute('data-chunk-state')) };
    });
    record(`F4-${tag}`, '③双勾=全部剩余块（协议不变）：全量动作 ⇒ 回调 {null,accept} + 全部落 accepted',
      f4.actions.length === 1 && f4.actions[0].hunkId === null && f4.actions[0].action === 'accept'
        && f4.states.every((s) => s === 'accepted'),
      `actions=${JSON.stringify(f4.actions)} states=${JSON.stringify(f4.states)}`);

    // F5 ①吸顶条去重：无文件名段 + counts 原文 + ‹ i/N › + hairline + 透明底
    record(`F5-${tag}`, '①吸顶条去重：无文件名段、只留 +N/−M 与 ‹ i/N ›、hairline 1px、透明底',
      p.subbar && !p.subbar.file && p.subbar.counts === '+2 −1' && p.subbar.navpos === '1/2'
        && p.subbar.navbtns === 2 && p.subbar.borderBottom === '1px solid' && p.subbar.bgTransparent,
      JSON.stringify(p.subbar));

    // F6 ④整屏唯一实心 = Ask：ask-fab 实心（非透明非 glass）、chrome 圆钮全幽灵
    record(`F6-${tag}`, '④整屏唯一实心 = Ask：ask-fab 实心底、chrome 圆钮透明幽灵底',
      p.askFab && !p.askFab.bgTransparent && p.fabBtns.length >= 1 && p.fabBtns.every((b) => b.bgTransparent),
      `ask=${JSON.stringify(p.askFab)} fabs=${JSON.stringify(p.fabBtns)}`);

    record(`F0-${tag}`, '装置健康：零 pageerror', errors.length === 0, errors.slice(0, 2).join(' | '));

    // 1440 截图（桌面 Diff 视角形态；亮暗各一张）
    await page.screenshot({ path: join(OUT, `canvas-diffview-desk-1440-${theme}.png`), fullPage: false });
    await ctx.close();
  }

  // ══ 腿 B：真前端源码树（375×844 × 亮暗；Diff 视角真链）════════════════════
  // 场景 = band 闸同装置：html+md 两签 → 停靠 → 真链 consumeApplied → 入口闸亮 →
  // 进 Diff 视角。探针取吸顶条 / 块尾行 / 底带双勾 / Ask 实心。
  const { mod } = loadPlaywright();
  const { browser: pwBrowser } = await launchBrowser(mod, { label: 'final-ui' });

  const OPEN_DIFF = `(async () => {
    const ar = await import('/js/askEditReview.js');
    try { ar.initAskEditReview(); } catch { /* 幂等 */ }
    const nav = await import('/js/mobile/navController.js');
    const canvas = await import('/js/canvas.js');
    const html = '<!doctype html><html><body><h1>final gate doc</h1>' + '<p>final gate readable line</p>'.repeat(60) + '</body></html>';
    const md = '# final gate doc\\n\\n' + 'final gate readable line\\n\\n'.repeat(60);
    window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: { id: 'file:/tmp/final-gate.html', itemType: 'html', title: 'final-gate-h', content: html, absPath: '/tmp/final-gate.html', pinned: true, size: html.length } }));
    window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: { id: 'file:/tmp/final-gate.md', itemType: 'markdown', title: 'final-gate', content: md, absPath: '/tmp/final-gate.md', pinned: true, size: md.length } }));
    nav.dockTo('canvas');
    await new Promise((r) => setTimeout(r, 200));
    const mdTab = () => nav.docTabs().map((d) => d.id).find((x) => x.includes('final-gate.md'));
    canvas.setActiveTab(mdTab());
    const base = 'alpha\\nbeta\\n' + 'gap\\n'.repeat(30) + 'omega\\n';
    const cur = base.replace('alpha', 'ALPHA');
    ar.consumeApplied({ sessionId: 'ask-final-gate', path: '/tmp/final-gate.md', fileName: 'final-gate.md',
      baseText: base, currentText: cur, count: 1, updatedAt: Date.now(),
      hunks: [{ id: 'h0', oldStart: 0, oldCount: 1, newStart: 0, newCount: 1, added: 1, removed: 1 }] });
    await new Promise((r) => setTimeout(r, 300));
    canvas.setActiveTab(mdTab());
    await new Promise((r) => setTimeout(r, 100));
    return nav.docTabs().length;
  })()`;

  const PROBE_B = `(() => {
    const R = (el) => { const r = el.getBoundingClientRect(); return { w:+r.width.toFixed(2), h:+r.height.toFixed(2) }; };
    const cs = (el) => getComputedStyle(el);
    const alpha0 = (c) => /rgba?\\(\\s*0(?:,\\s*0){2}(?:,\\s*0)?\\s*\\)/.test(c) || c === 'transparent';
    const subbar = document.querySelector('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-subbar');
    const s = subbar ? cs(subbar) : null;
    const btns = [...document.querySelectorAll('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-chunkbtn')].map((b) => {
      const row = b.closest('.cm-chunkButtons');
      const chunk = b.closest('.cm-deletedChunk');
      const dels = chunk ? [...chunk.querySelectorAll('.cm-deletedLine')] : [];
      const lastDel = dels.length ? dels[dels.length - 1] : null;
      const st = cs(b);
      return { text: (b.textContent || '').trim(), hasSvg: !!b.querySelector('svg'), box: R(b),
        bgTransparent: alpha0(st.backgroundColor), border: st.borderTopWidth + ' ' + st.borderTopStyle,
        rowPosition: row ? cs(row).position : null,
        rowBorderTop: row ? cs(row).borderTopStyle + ' ' + cs(row).borderTopWidth : null,
        rowTop: row ? Math.round(row.getBoundingClientRect().top) : null,
        lastDelBottom: lastDel ? Math.round(lastDel.getBoundingClientRect().bottom) : null };
    });
    const band = ['.canvas-diff-accept-all', '.canvas-diff-reject-all'].map((sel) => {
      const b = document.querySelector(sel);
      if (!b) return { sel, present: false };
      return { sel, present: true, text: (b.textContent || '').trim(), hasSvg: !!b.querySelector('svg'),
        svgPaths: b.querySelectorAll('svg path').length,
        box: R(b), title: b.title || b.getAttribute('aria-label') || '',
        bgTransparent: alpha0(cs(b).backgroundColor) };
    });
    const ask = document.querySelector('.ask-fab:not(.note-fab)');
    const exit = document.querySelector('.canvas-diff-exit');
    const entry = document.querySelector('.canvas-diff-entry');
    return {
      subbar: subbar ? { file: !!subbar.querySelector('.nf-dv-subbar-file'),
        counts: (subbar.querySelector('.nf-dv-subbar-counts') || {}).textContent || null,
        navpos: (subbar.querySelector('.nf-dv-navpos') || {}).textContent || null,
        borderBottom: s.borderBottomWidth + ' ' + s.borderBottomStyle,
        bgTransparent: alpha0(s.backgroundColor) } : null,
      chunkBtns: btns, band,
      askFab: ask ? { bg: cs(ask).backgroundColor, bgTransparent: alpha0(cs(ask).backgroundColor) } : null,
      exitFab: exit ? { bgTransparent: alpha0(cs(exit).backgroundColor) } : null,
      entryVisible: !!(entry && entry.getClientRects().length),
    };
  })()`;

  const bootMobile = async (theme, unfixCss) => {
    const ctx = await pwBrowser.newContext({ viewport: { width: 375, height: 844 }, hasTouch: true });
    const session = await createSession({ newPage: (o) => ctx.newPage(o) },
      { width: 375, height: 844, colorScheme: theme, baseURL: 'https://stand.test/' });
    const { page } = session;
    await page.setViewportSize({ width: 375, height: 844 });
    await page.emulateMedia({ colorScheme: theme, reducedMotion: 'reduce' });
    if (unfixCss) {
      const cssFile = join(webRoot(), 'css', 'diffView.css');
      await page.route('**/css/diffView.css', (route) => {
        const base = readFileSync(cssFile, 'utf8');
        route.fulfill({ status: 200, contentType: 'text/css', body: base + '\n' + unfixCss + '\n' });
      });
    }
    await session.boot();
    await page.waitForSelector('body.mobile-layer');
    return { ctx, page, session };
  };

  const runDiffScene = async (page) => {
    await page.evaluate(OPEN_DIFF);
    await page.waitForSelector('.canvas-diff-entry', { timeout: 20000 });
    await page.waitForFunction(() => {
      const b = document.querySelector('.canvas-diff-entry');
      return b && !b.classList.contains('gate-off');
    }, null, { timeout: 10000 });
    await page.evaluate(() => document.querySelector('.canvas-diff-entry').click());
    await page.waitForSelector('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-subbar', { state: 'attached', timeout: 20000 });
    await settle(page, 300);
    return page.evaluate(PROBE_B);
  };

  for (const theme of ['dark', 'light']) {
    const { ctx, page, session } = await bootMobile(theme);
    const p = await runDiffScene(page);
    const tag = `U-${theme}`;

    record(`U1-${tag}`, '①真链吸顶条去重：无文件名段、+N/−M 与 ‹ i/N › 在场、hairline、透明底',
      p.subbar && !p.subbar.file && /^\+\d+\s*−\d+$/.test(p.subbar.counts || '')
        && /^\d+\s*\/\s*\d+$/.test(p.subbar.navpos || '')
        && p.subbar.borderBottom === '1px solid' && p.subbar.bgTransparent,
      JSON.stringify(p.subbar));

    record(`U2-${tag}`, '②真链块尾幽灵行：图标-only 钮 ≥44×44 透明底细线框 + 控件行 static 尾置上边 dashed',
      p.chunkBtns.length >= 1 && p.chunkBtns.every((b) => !b.text && b.hasSvg
        && b.box.w >= 43.5 && b.box.h >= 43.5 && b.bgTransparent && b.border === '1px solid'
        && b.rowPosition === 'static' && String(b.rowBorderTop).startsWith('dashed')
        && b.rowTop !== null && b.lastDelBottom !== null && b.rowTop >= b.lastDelBottom),
      p.chunkBtns.map((b) => `text="${b.text}" box=${b.box.w}x${b.box.h} row=${b.rowPosition}/${b.rowBorderTop} row@${b.rowTop} lastDel@${b.lastDelBottom}`).join(' | '));

    record(`U4-${tag}`, '③底带双勾/双叉：icon-only、svg 双笔画（勾 2 笔 / 叉 4 笔）、≥48、悬停 title',
      p.band.length === 2 && p.band.every((b) => b.present && !b.text && b.hasSvg && b.box.w >= 47.5 && b.box.h >= 47.5
        && (b.sel.endsWith('accept-all') ? b.svgPaths === 2 : b.svgPaths === 4)
        && /全部接受|全部拒绝/.test(b.title)),
      p.band.map((b) => `${b.sel} text="${b.text}" paths=${b.svgPaths} box=${b.box.w}x${b.box.h} title="${b.title}"`).join(' | '));

    record(`U6-${tag}`, '④整屏唯一实心 = Ask：ask-fab 实心底、exit/底带钮透明幽灵底',
      p.askFab && !p.askFab.bgTransparent && p.exitFab && p.exitFab.bgTransparent
        && p.band.every((b) => b.bgTransparent),
      `ask=${JSON.stringify(p.askFab)} exit=${JSON.stringify(p.exitFab)}`);

    record(`U0-${tag}`, '真链健康：零 pageerror', session.errors.length === 0,
      JSON.stringify(session.errors.slice(0, 2)));

    await page.screenshot({ path: join(OUT, `canvas-diffview-mobile-375-${theme}.png`), fullPage: false });
    await ctx.close();
  }

  // ── U7 负控（dark 一档）：中和实心规则 + 块尾 dashed ⇒ 判据必红（不瞎）──────
  const NEG = 'body:has(.canvas-tab-pane[data-diff-mode="1"]) .ask-fab{background:transparent !important;border-color:transparent !important}'
    + '\n.cm-deletedChunk .cm-chunkButtons{border-top-style:solid !important}';
  const { ctx: nctx, page: npage, session: nsession } = await bootMobile('dark', NEG);
  const np = await runDiffScene(npage);
  const negRed = (np.askFab ? np.askFab.bgTransparent : true)
    || (np.chunkBtns.length ? !String(np.chunkBtns[0].rowBorderTop).startsWith('dashed') : true);
  record('U7-neg', '负控：中和实心与 dashed ⇒ 同一判据必红（判据对缺陷不瞎）', negRed,
    `ask=${JSON.stringify(np.askFab)} rowBorderTop=${np.chunkBtns[0] ? np.chunkBtns[0].rowBorderTop : 'none'} errors=${JSON.stringify(nsession.errors.slice(0, 1))}`);
  await nctx.close();

  await pwBrowser.close();
} finally {
  server.close();
  await browser.close();
}

console.log(`\ncanvas-diff-ui-final: ${pass} pass / ${fail} fail → ${OUT}`);
console.log(JSON.stringify(rows, null, 1));
process.exit(fail ? 1 : 0);
