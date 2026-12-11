#!/usr/bin/env node
// canvas-diff-stage2.spec.mjs — stage2 定稿验收（图标单叉同形 + 增删计数红绿区分 + 定点负控）
// 运行：PLAYWRIGHT_BROWSERS_PATH=/tmp/canvasdiff-stage2-browsers node tests/canvas-diff-stage2.spec.mjs

import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const WEB_DIR = resolve(REPO, 'src/main/resources/web');

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
};

const HTML = `<!doctype html>
<html>
<head>
  <meta charset="utf-8">
  <link rel="stylesheet" href="/css/base.css">
  <link rel="stylesheet" href="/css/stand-tokens.css">
  <link rel="stylesheet" href="/css/sapphire.css">
  <link rel="stylesheet" href="/css/todo-face.css">
  <link rel="stylesheet" href="/css/glass.css">
  <link rel="stylesheet" href="/css/mobileLayer.css">
  <link rel="stylesheet" href="/css/diffView.css">
</head>
<body>
  <div id="tab-pane" class="canvas-tab-pane" style="position:relative;width:420px;height:400px;"></div>
  <div id="ask-pane" style="width:420px;height:400px;"></div>
  <div id="band-host" class="canvas-tab-pane"></div>
  <div id="canvas-panel" style="position:relative;width:420px;height:100px;"></div>
</body>
</html>`;

const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  const p = decodeURIComponent(url.pathname);
  if (p === '/' || p === '/harness.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    return res.end(HTML);
  }
  const fp = resolve(WEB_DIR, p.replace(/^\/+/, ''));
  if (!fp.startsWith(WEB_DIR)) { res.writeHead(403); return res.end(); }
  try {
    const buf = readFileSync(fp);
    res.writeHead(200, { 'Content-Type': MIME[extname(fp)] || 'application/octet-stream' });
    res.end(buf);
  } catch {
    res.writeHead(404);
    res.end('Not found');
  }
});

await new Promise((ok) => server.listen(0, '127.0.0.1', ok));
const { port } = server.address();
const BASE = `http://127.0.0.1:${port}`;

const rows = [];
let pass = 0;
let fail = 0;
function record(id, desc, ok, detail) {
  if (ok) pass++; else fail++;
  rows.push({ id, ok, desc, detail });
}

const browser = await chromium.launch({ headless: true });
try {
  for (const theme of ['light', 'dark']) {
    const ctx = await browser.newContext({ viewport: { width: 480, height: 900 }, colorScheme: theme });
    const page = await ctx.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e)));
    await page.goto(`${BASE}/harness.html`, { waitUntil: 'networkidle' });
    await page.evaluate((th) => {
      document.documentElement.setAttribute('data-theme', th);
    }, theme);

    await page.evaluate(async () => {
      const { mountDiff, DIFF_VIEW_CHROME, chromeButton } = await import('/js/diffView/index.js');
      const original = 'alpha\nbeta\ngamma\ndelta\n';
      const current = 'alpha\nBETA\nGAMMA\ndelta\n';
      const hunks = [{ id: 'h1', oldStart: 1, oldCount: 2, newStart: 1, newCount: 2 }];

      await mountDiff(document.getElementById('tab-pane'), {
        original, current, mode: 'review', hunks, chrome: 'tab',
        title: { file: 'notes.md', counts: '+4 −4', status: '1 块待审' },
      });
      await mountDiff(document.getElementById('ask-pane'), {
        original, current, mode: 'review', hunks, chrome: 'flow',
        title: { file: 'notes.md', counts: '+4 −4', status: '1 块待审' },
      });

      const band = document.getElementById('band-host');
      band.append(
        chromeButton('accept-all', DIFF_VIEW_CHROME.desktop.acceptAll.icon, '全部接受'),
        chromeButton('reject-all', DIFF_VIEW_CHROME.desktop.rejectAll.icon, '全部拒绝'),
        chromeButton('reject-all', DIFF_VIEW_CHROME.mobile.rejectAll.icon, '全部拒绝'),
      );
      document.getElementById('canvas-panel').append(
        chromeButton('exit', DIFF_VIEW_CHROME.desktop.exit.icon, '回原视角'),
      );
    });

    await page.waitForSelector('#tab-pane .nf-dv-subbar-counts');
    await page.waitForSelector('#ask-pane .nf-dv-subbar-counts');
    await page.waitForSelector('#ask-pane .nf-dv-chunkbtn-reject svg');

    const probe = async () => page.evaluate(() => {
      const ref = document.createElement('span');
      ref.style.display = 'none';
      document.body.append(ref);
      ref.style.color = 'var(--nf-dv-accept-fg)';
      const expectAdd = getComputedStyle(ref).color;
      ref.style.color = 'var(--nf-dv-reject-fg)';
      const expectDel = getComputedStyle(ref).color;
      ref.style.color = 'var(--ctl-neutral-ink)';
      const neutralInk = getComputedStyle(ref).color;
      ref.remove();

      const probeCount = (sel) => {
        const el = document.querySelector(sel);
        if (!el) return null;
        const add = el.querySelector('.nf-dv-count-add');
        const del = el.querySelector('.nf-dv-count-del');
        const cs = (n) => n ? getComputedStyle(n) : null;
        return {
          text: el.textContent,
          addText: add ? add.textContent : null,
          delText: del ? del.textContent : null,
          addColor: add ? cs(add).color : null,
          delColor: del ? cs(del).color : null,
          expectAdd,
          expectDel,
          neutralInk,
        };
      };

      const svgShape = (svg) => {
        if (!svg) return null;
        const kids = [...svg.children].map((c) => ({
          tag: c.tagName.toLowerCase(),
          x1: c.getAttribute('x1'), y1: c.getAttribute('y1'),
          x2: c.getAttribute('x2'), y2: c.getAttribute('y2'),
          d: c.getAttribute('d'),
        }));
        return {
          count: kids.length,
          hasCircle: kids.some((k) => k.tag === 'circle'),
          lines: kids.filter((k) => k.tag === 'line'),
          paths: kids.filter((k) => k.tag === 'path'),
          raw: svg.innerHTML.trim(),
        };
      };

      const btnMetrics = (sel) => {
        const el = document.querySelector(sel);
        if (!el) return null;
        const cs = getComputedStyle(el);
        const r = el.getBoundingClientRect();
        const svg = el.querySelector('svg');
        const scs = svg ? getComputedStyle(svg) : null;
        const sr = svg ? svg.getBoundingClientRect() : null;
        return {
          w: Math.round(r.width),
          h: Math.round(r.height),
          borderW: cs.borderTopWidth,
          color: cs.color,
          borderColor: cs.borderTopColor,
          svgW: sr ? Math.round(sr.width) : null,
          svgH: sr ? Math.round(sr.height) : null,
          svgCssW: scs ? scs.width : null,
        };
      };

      const bandRejects = [...document.querySelectorAll('#band-host .canvas-diff-reject-all svg')].map(svgShape);
      const chunkReject = svgShape(document.querySelector('#ask-pane .nf-dv-chunkbtn-reject svg'));
      return {
        mobile: document.body.classList.contains('mobile-layer'),
        expectAdd,
        expectDel,
        subbar: probeCount('#tab-pane .nf-dv-subbar-counts'),
        title: probeCount('#ask-pane .nf-dv-subbar-counts'),
        bandRejects,
        chunkReject,
        chunkAcceptBtn: btnMetrics('#ask-pane .nf-dv-chunkbtn-accept'),
        chunkRejectBtn: btnMetrics('#ask-pane .nf-dv-chunkbtn-reject'),
        bandAcceptBtn: btnMetrics('#band-host .canvas-diff-accept-all'),
        bandRejectBtn: btnMetrics('#band-host .canvas-diff-reject-all'),
        bandExitBtn: btnMetrics('#canvas-panel .canvas-diff-exit'),
      };
    });

    const p = await probe();
    await page.evaluate(() => document.body.classList.add('mobile-layer'));
    const pm = await probe();
    await page.evaluate(() => document.body.classList.remove('mobile-layer'));

    const checkCounts = (c) => !!c
      && c.text === '+4 −4'
      && c.addText === '+4'
      && c.delText === '−4'
      && c.addColor === c.expectAdd
      && c.delColor === c.expectDel
      && c.addColor !== c.delColor
      && c.addColor !== c.neutralInk
      && c.delColor !== c.neutralInk;

    const checkIcons = (res) => res.bandRejects.length === 2
      && !!res.chunkReject
      && res.bandRejects.every((b) => b.count === 2 && !b.hasCircle && b.paths.length === 0 && b.raw === res.chunkReject.raw);

    const checkChunkSize = (res, expectedPx) => !!res.chunkAcceptBtn && !!res.chunkRejectBtn && !!res.bandAcceptBtn
      && res.chunkAcceptBtn.w === expectedPx && res.chunkAcceptBtn.h === expectedPx
      && res.chunkRejectBtn.w === expectedPx && res.chunkRejectBtn.h === expectedPx
      && res.chunkAcceptBtn.w === res.bandAcceptBtn.w && res.chunkAcceptBtn.h === res.bandAcceptBtn.h
      && res.chunkAcceptBtn.svgW === res.bandAcceptBtn.svgW && res.chunkRejectBtn.svgW === res.bandAcceptBtn.svgW
      && res.chunkAcceptBtn.borderW === res.bandAcceptBtn.borderW
      && (!res.mobile ? (!!res.bandExitBtn && res.chunkAcceptBtn.w === res.bandExitBtn.w && res.chunkAcceptBtn.svgW === res.bandExitBtn.svgW) : true);

    const checkSemanticColors = (res) => !!res.chunkAcceptBtn && !!res.chunkRejectBtn
      && !!res.bandAcceptBtn && !!res.bandRejectBtn && !!res.bandExitBtn
      && res.chunkAcceptBtn.color === res.expectAdd
      && res.chunkAcceptBtn.borderColor === res.expectAdd
      && res.chunkRejectBtn.color === res.expectDel
      && res.chunkRejectBtn.borderColor === res.expectDel
      && res.chunkAcceptBtn.color !== res.chunkRejectBtn.color
      && res.bandAcceptBtn.color === res.bandExitBtn.color
      && res.bandAcceptBtn.borderColor === res.bandExitBtn.borderColor
      && res.bandRejectBtn.color === res.bandExitBtn.color
      && res.bandRejectBtn.borderColor === res.bandExitBtn.borderColor;

    record(`S1-count-subbar-${theme}`, `浮动胶囊计数红绿与符号并存 (${theme})`, checkCounts(p.subbar), JSON.stringify(p.subbar));
    record(`S2-count-title-${theme}`, `标题胶囊计数红绿与符号并存 (${theme})`, checkCounts(p.title), JSON.stringify(p.title));
    record(`S3-icon-parity-${theme}`, `全部拒绝(桌/手)与逐块拒绝同形单叉 (${theme})`, checkIcons(p), JSON.stringify({ band: p.bandRejects, chunk: p.chunkReject }));
    record(`S4-chunk-size-desktop-${theme}`, `桌面逐条圆钮与底栏圆钮同尺寸 40px / 图标 18px (${theme})`, checkChunkSize(p, 40),
      JSON.stringify({ accept: p.chunkAcceptBtn, reject: p.chunkRejectBtn, exit: p.bandExitBtn }));
    record(`S5-chunk-size-mobile-${theme}`, `手机逐条圆钮与底栏圆钮同尺寸 48px / 图标 18px (${theme})`, checkChunkSize(pm, 48),
      JSON.stringify({ accept: pm.chunkAcceptBtn, reject: pm.chunkRejectBtn, exit: pm.bandExitBtn }));
    record(`S6-semantic-color-${theme}`, `逐条接受绿/拒绝红同色，底栏回归规范 canvas 按钮样式 (${theme})`, checkSemanticColors(p),
      JSON.stringify({ chunkA: p.chunkAcceptBtn, chunkR: p.chunkRejectBtn, bandA: p.bandAcceptBtn, bandR: p.bandRejectBtn, exit: p.bandExitBtn }));
    record(`S0-health-${theme}`, `零 pageerror (${theme})`, errors.length === 0, JSON.stringify(errors));

    if (theme === 'dark') {
      // 定点负控 1：撤掉计数颜色规则 -> 仅计数颜色判据失败，图标与符号仍通过
      await page.addStyleTag({ content: '.nf-dv-count-add, .nf-dv-count-del { color: inherit !important; }' });
      const n1 = await probe();
      const n1SubbarFail = !checkCounts(n1.subbar) && n1.subbar.addText === '+4' && n1.subbar.delText === '−4';
      const n1TitleFail = !checkCounts(n1.title) && n1.title.addText === '+4' && n1.title.delText === '−4';
      const n1IconStillPass = checkIcons(n1);
      record('N1-neg-count-color', '负控1：撤掉计数配色 -> 仅计数颜色判据失败，图标/符号不误报', n1SubbarFail && n1TitleFail && n1IconStillPass,
        JSON.stringify({ subbarFail: n1SubbarFail, titleFail: n1TitleFail, iconPass: n1IconStillPass }));

      // 恢复样式后做负控 2：改回 4-path 双叉 -> 仅图标判据失败，计数颜色仍通过
      await page.evaluate(() => {
        document.querySelectorAll('style').forEach((s) => { if (s.textContent.includes('nf-dv-count-add')) s.remove(); });
        const svg = document.querySelector('#band-host .canvas-diff-reject-all svg');
        svg.innerHTML = '<path d="M4 4l11 11"/><path d="M15 4 4 15"/><path d="m17 13.5 4.5 4.5"/><path d="m21.5 13.5-4.5 4.5"/>';
      });
      const n2 = await probe();
      const n2IconFail = !checkIcons(n2);
      const n2CountsStillPass = checkCounts(n2.subbar) && checkCounts(n2.title);
      record('N2-neg-icon-glyph', '负控2：改回双叉 -> 仅图标同形判据失败，计数颜色不误报', n2IconFail && n2CountsStillPass,
        JSON.stringify({ iconFail: n2IconFail, countsPass: n2CountsStillPass }));

      // 恢复图标后做负控 3：把逐条圆钮改回 44px -> 仅尺寸判据失败，颜色与计数仍通过
      await page.evaluate(() => {
        const svg = document.querySelector('#band-host .canvas-diff-reject-all svg');
        svg.innerHTML = '<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/>';
      });
      await page.addStyleTag({ content: '.nf-dv .nf-dv-chunkbtn { width: 44px !important; height: 44px !important; }' });
      const n3 = await probe();
      const n3SizeFail = !checkChunkSize(n3, 40);
      const n3ColorsStillPass = checkSemanticColors(n3) && checkCounts(n3.subbar);
      record('N3-neg-chunk-size', '负控3：逐条圆钮改回 44px -> 仅尺寸判据失败，颜色/计数不误报', n3SizeFail && n3ColorsStillPass,
        JSON.stringify({ sizeFail: n3SizeFail, colorsPass: n3ColorsStillPass }));

      // 恢复尺寸后做负控 4：把逐条拒绝按钮复现成绿圈 -> 仅颜色判据失败，尺寸与计数仍通过
      await page.evaluate(() => {
        document.querySelectorAll('style').forEach((s) => { if (s.textContent.includes('nf-dv-chunkbtn')) s.remove(); });
      });
      await page.addStyleTag({ content: '.nf-dv .nf-dv-chunkbtn.nf-dv-chunkbtn-reject { color: var(--nf-dv-accept-fg) !important; border-color: var(--nf-dv-accept-fg) !important; }' });
      const n4 = await probe();
      const n4ColorFail = !checkSemanticColors(n4);
      const n4SizeStillPass = checkChunkSize(n4, 40) && checkCounts(n4.subbar);
      record('N4-neg-chunk-color', '负控4：逐条拒绝复现绿圈 -> 仅颜色判据失败，尺寸/计数不误报', n4ColorFail && n4SizeStillPass,
        JSON.stringify({ colorFail: n4ColorFail, sizePass: n4SizeStillPass }));
    }

    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(`canvas-diff-stage2: ${pass} pass / ${fail} fail`);
console.log(JSON.stringify(rows, null, 2));
process.exit(fail ? 1 : 0);
