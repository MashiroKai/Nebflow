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
  <link rel="stylesheet" href="/css/todo-face.css">
  <link rel="stylesheet" href="/css/glass.css">
  <link rel="stylesheet" href="/css/diffView.css">
</head>
<body>
  <div id="tab-pane" class="canvas-tab-pane" style="position:relative;width:420px;height:400px;"></div>
  <div id="ask-pane" style="width:420px;height:400px;"></div>
  <div id="band-host"></div>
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
        chromeButton('reject-all', DIFF_VIEW_CHROME.desktop.rejectAll.icon, '全部拒绝'),
        chromeButton('reject-all', DIFF_VIEW_CHROME.mobile.rejectAll.icon, '全部拒绝'),
      );
    });

    await page.waitForSelector('#tab-pane .nf-dv-subbar-counts');
    await page.waitForSelector('#ask-pane .nf-dv-title-counts');
    await page.waitForSelector('#ask-pane .nf-dv-chunkbtn-reject svg');

    const probe = async () => page.evaluate(() => {
      const probeCount = (sel) => {
        const el = document.querySelector(sel);
        if (!el) return null;
        const add = el.querySelector('.nf-dv-count-add');
        const del = el.querySelector('.nf-dv-count-del');
        const cs = (n) => n ? getComputedStyle(n) : null;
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

      const bandRejects = [...document.querySelectorAll('#band-host .canvas-diff-reject-all svg')].map(svgShape);
      const chunkReject = svgShape(document.querySelector('#ask-pane .nf-dv-chunkbtn-reject svg'));
      return {
        subbar: probeCount('#tab-pane .nf-dv-subbar-counts'),
        title: probeCount('#ask-pane .nf-dv-title-counts'),
        bandRejects,
        chunkReject,
      };
    });

    const p = await probe();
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

    record(`S1-count-subbar-${theme}`, `浮动胶囊计数红绿与符号并存 (${theme})`, checkCounts(p.subbar), JSON.stringify(p.subbar));
    record(`S2-count-title-${theme}`, `标题胶囊计数红绿与符号并存 (${theme})`, checkCounts(p.title), JSON.stringify(p.title));
    record(`S3-icon-parity-${theme}`, `全部拒绝(桌/手)与逐块拒绝同形单叉 (${theme})`, checkIcons(p), JSON.stringify({ band: p.bandRejects, chunk: p.chunkReject }));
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
