// pdf-blob-csp-load.spec.mjs — Canvas PDF 加载与 CSP/blob 生命周期端到端回归测试
//
// 覆盖场景：
//   1. 真实 CSP 头（StaticRoutes.scala connect-src 'self' blob: ...）下通过
//      /api/nf-ticket + /api/nf-file 路径（含 Windows 反斜杠与下划线 uploads 路径）
//      打开真实有效 PDF，断言 canvas.pdf-page 实际渲染出非空白像素且零报错；
//   2. 切换到其他 Canvas 标签页后再切回 PDF 标签页，断言 PDF 仍正常渲染无 status 0；
//   3. 通过 objectUrl (blob:) 腿在真实 CSP 下打开 PDF，断言零 CSP 拦截与零 status 0；
//   4. 损坏/缺失 PDF 的 .canvas-error 提示在桌面端与手机端均避开顶栏胶囊/chrome（不被遮挡）；
//   5. 可选通过 EVIDENCE_DIR 环境变量输出桌面亮/暗（1440x900）与手机端（390x844）实拍截图。
//
// 运行：node tests/pdf-blob-csp-load.spec.mjs

import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8189);
const BASE = `http://127.0.0.1:${PORT}`;
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || '';
const TEST_PDF_PATH = 'D:\\stand-data\\uploads\\bot-sess-bot-a604e137\\311065560539000_Jiang-2025-Performance_of_a_SiPM_Readout_ASIC1.pdf';

const CSP_HEADER = [
  "default-src 'self'",
  "script-src 'self' 'unsafe-inline' http://127.0.0.1:* http://localhost:*",
  "style-src 'self' 'unsafe-inline' http://127.0.0.1:* http://localhost:*",
  "connect-src 'self' blob: http://127.0.0.1:* http://localhost:*",
  "img-src 'self' data: blob: http://127.0.0.1:* http://localhost:*",
  "font-src 'self' data: http://127.0.0.1:* http://localhost:*",
  "media-src 'self' blob: data: http://127.0.0.1:* http://localhost:*",
  "worker-src 'self' blob:",
  "frame-src 'self' blob: data:",
  "object-src 'none'",
].join('; ') + ';';

// 构造真实有效的多页 PDF 二进制字节流（含彩色色块与文字，确保可视觉验证渲染）
const enc = new TextEncoder();
function buildValidPdf(pageCount = 2) {
  const parts = [];
  let len = 0;
  const offsets = new Map();
  const w = (s) => { const b = typeof s === 'string' ? enc.encode(s) : s; parts.push(b); len += b.length; };
  const obj = (n, body) => { offsets.set(n, len); w(`${n} 0 obj\n`); body(); w('\nendobj\n'); };

  w('%PDF-1.4\n%\xE2\xE3\xCF\xD3\n');
  const fontObj = 3;
  const plan = [];
  let next = 4;
  for (let i = 0; i < pageCount; i++) {
    plan.push({ content: next, page: next + 1 });
    next += 2;
  }
  const count = next - 1;

  obj(1, () => w('<< /Type /Catalog /Pages 2 0 R >>'));
  obj(2, () => w(`<< /Type /Pages /Kids [${plan.map((p) => `${p.page} 0 R`).join(' ')}] /Count ${pageCount} >>`));
  obj(fontObj, () => w('<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>'));

  plan.forEach((o, idx) => {
    const stream = [
      '0.97 0.98 1.00 rg 0 0 612 792 re f',
      '0.18 0.36 0.78 rg 48 660 516 76 re f',
      '1 1 1 rg BT /F1 20 Tf 68 690 Td (Stand Canvas PDF Viewer - Page ' + (idx + 1) + ') Tj ET',
      '0.15 0.18 0.24 rg BT /F1 13 Tf 48 610 Td (Rendered cleanly via Uint8Array data + CSP blob: connect-src) Tj ET',
      '0.88 0.91 0.96 rg 48 480 516 100 re f',
    ].join('\n');
    obj(o.content, () => w(`<< /Length ${enc.encode(stream).length} >>\nstream\n${stream}\nendstream`));
    obj(o.page, () => w(`<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 ${fontObj} 0 R >> >> /Contents ${o.content} 0 R >>`));
  });

  const xrefPos = len;
  let x = `xref\n0 ${count + 1}\n0000000000 65535 f \n`;
  for (let i = 1; i <= count; i++) x += `${String(offsets.get(i)).padStart(10, '0')} 00000 n \n`;
  w(x);
  w(`trailer\n<< /Size ${count + 1} /Root 1 0 R >>\nstartxref\n${xrefPos}\n%%EOF`);
  return Buffer.concat(parts);
}

const VALID_PDF_BYTES = buildValidPdf(2);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css',
  '.json': 'application/json',
  '.png': 'image/png',
  '.pdf': 'application/pdf',
  '.svg': 'image/svg+xml',
  '.woff2': 'font/woff2',
};

const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  if (p === '/sw.js') { res.writeHead(404); res.end('nf'); return; }

  if (p === '/api/nf-ticket' && req.method === 'POST') {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      let reqPath = TEST_PDF_PATH;
      try { const j = JSON.parse(body); if (j && j.path) reqPath = j.path; } catch {}
      const ticket = 'tk-test-123';
      const q = `path=${encodeURIComponent(reqPath)}&ticket=${ticket}`;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ url: `/api/nf-file?${q}`, ticket, cid: 'cid-test-pdf-v1' }));
    });
    return;
  }

  if (p === '/api/nf-file') {
    const reqPath = url.searchParams.get('path') || '';
    if (reqPath.includes('missing-or-corrupt')) {
      res.writeHead(200, { 'Content-Type': 'application/pdf', 'Content-Length': 12 });
      res.end(Buffer.from('NOT_A_PDF_!!'));
      return;
    }
    res.writeHead(200, {
      'Content-Type': 'application/pdf',
      'Content-Length': VALID_PDF_BYTES.length,
      'Cache-Control': 'private, max-age=300',
    });
    res.end(VALID_PDF_BYTES);
    return;
  }

  if (p.startsWith('/api/')) {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end('{}');
    return;
  }

  const file = resolve(WEB_DIR, '.' + p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    const ext = file.slice(file.lastIndexOf('.'));
    const headers = { 'Content-Type': MIME[ext] || 'application/octet-stream' };
    if (p === '/index.html') headers['Content-Security-Policy'] = CSP_HEADER;
    res.writeHead(200, headers);
    res.end(body);
  } catch {
    res.writeHead(404);
    res.end('nf');
  }
});

await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

let pass = 0;
let fail = 0;
const assert = (name, cond, detail = '') => {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`);
  if (cond) pass++; else fail++;
};

async function openAppPage(browser, { viewport, theme = 'light', mobile = false }) {
  const ctx = await browser.newContext({
    viewport,
    isMobile: mobile,
    hasTouch: mobile,
    colorScheme: theme,
  });
  await ctx.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('stand_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', th);
    localStorage.setItem('stand_theme', th);
  }, theme);
  const page = await ctx.newPage();
  const pageErrors = [];
  const consoleErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e && e.message || e)));
  page.on('console', (msg) => {
    if (msg.type() !== 'error') return;
    const text = msg.text();
    const loc = msg.location()?.url || '';
    if (loc.endsWith('/sw.js') || text.includes('fetching the script') || loc.endsWith('/favicon.ico')) return;
    if (text.includes('status of 404')) return;
    consoleErrors.push(text);
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', config: JSON.stringify({ features: {} }) }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'PDF Test', updatedAt: Date.now() }],
      activeId: 'sess-1',
      folders: [],
    }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#canvas-panel', { state: 'attached', timeout: 20000 });
  await page.evaluate((th) => {
    document.documentElement.setAttribute('data-theme', th);
  }, theme);
  return { ctx, page, pageErrors, consoleErrors };
}

async function openPdfInCanvas(page, absPath, fileName) {
  await page.evaluate(async ({ p, fn }) => {
    const canvas = await import('/js/canvas.js');
    const { renderFile } = await import('/js/fileViewers.js');
    const entry = canvas.openTab('file:' + p, fn, { type: 'pdf', absPath: p });
    await renderFile(entry.paneEl, { itemType: 'pdf', absPath: p, fileName: fn, content: '' });
  }, { p: absPath, fn: fileName });
}

async function waitPdfRendered(page) {
  await page.waitForFunction(() => {
    const c = document.querySelector('.canvas-pdf-viewer canvas.pdf-page[data-page="1"]');
    return c && c.hasAttribute('width') && Number(c.width) > 0 && c.dataset.renderedScale !== undefined;
  }, undefined, { timeout: 20000 });
}

const browser = await chromium.launch();
try {
  // 1. 桌面亮色 1440x900：完整 Canvas + CSP + /api/nf-file + 切 tab 切回 + 像素实测
  {
    const { ctx, page, pageErrors, consoleErrors } = await openAppPage(browser, {
      viewport: { width: 1440, height: 900 },
      theme: 'light',
    });
    await openPdfInCanvas(page, TEST_PDF_PATH, '311065560539000_Jiang-2025-Performance_of_a_SiPM_Readout_ASIC1.pdf');
    await waitPdfRendered(page);

    const errText = await page.evaluate(() => document.querySelector('.canvas-pdf-viewer .canvas-error')?.textContent || '');
    const pixel = await page.evaluate(() => {
      const c = document.querySelector('.canvas-pdf-viewer canvas.pdf-page[data-page="1"]');
      const g = c.getContext('2d');
      // 采样顶部蓝色横幅区域 (约 x=120, y=80 在 scale 下) 或中心背景
      const px = g.getImageData(Math.floor(c.width / 2), Math.floor(c.height / 2), 1, 1).data;
      return { w: c.width, h: c.height, r: px[0], g: px[1], b: px[2], a: px[3] };
    });
    assert('1a 桌面亮色 CSP 下正常渲染 PDF 无 .canvas-error', !errText, errText || 'ok');
    assert('1b PDF canvas 实际渲染出非空像素', pixel.w > 0 && pixel.h > 0 && pixel.a === 255 && (pixel.r > 200 || pixel.b > 200), JSON.stringify(pixel));

    if (EVIDENCE_DIR) {
      mkdirSync(EVIDENCE_DIR, { recursive: true });
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-1440x900.png') });
    }

    // 切 tab 到普通文本 tab 再切回 PDF tab
    await page.evaluate(async () => {
      const canvas = await import('/js/canvas.js');
      const { renderFile } = await import('/js/fileViewers.js');
      const other = canvas.openTab('file:other.md', 'other.md', { type: 'markdown' });
      await renderFile(other.paneEl, { itemType: 'markdown', absPath: null, fileName: 'other.md', content: '# Other Tab\nSwitching away from PDF.' });
      canvas.setActiveTab('file:' + 'D:\\stand-data\\uploads\\bot-sess-bot-a604e137\\311065560539000_Jiang-2025-Performance_of_a_SiPM_Readout_ASIC1.pdf');
    });
    await waitPdfRendered(page);
    const errAfterSwitch = await page.evaluate(() => document.querySelector('.canvas-pdf-viewer .canvas-error')?.textContent || '');
    assert('1c 切 tab 后切回 PDF 仍正常渲染且无 status 0', !errAfterSwitch, errAfterSwitch || 'ok');

    // objectUrl (blob:) 腿在真实 CSP 下打开 PDF（验证 connect-src blob: 放行）
    const blobOk = await page.evaluate(async (bytesArr) => {
      const { renderFile } = await import('/js/fileViewers.js');
      const blob = new Blob([new Uint8Array(bytesArr)], { type: 'application/pdf' });
      const blobUrl = URL.createObjectURL(blob);
      const pane = document.createElement('div');
      pane.className = 'canvas-tab-pane active';
      pane.style.cssText = 'position:fixed;left:0;top:0;width:600px;height:600px;z-index:9999;';
      document.body.appendChild(pane);
      await renderFile(pane, { itemType: 'pdf', absPath: null, objectUrl: blobUrl, fileName: 'blob-leg.pdf', content: '' });
      const start = Date.now();
      while (Date.now() - start < 10000) {
        const c = pane.querySelector('canvas.pdf-page[data-page="1"]');
        if (c && c.hasAttribute('width') && c.dataset.renderedScale !== undefined) {
          pane.remove();
          return { ok: true };
        }
        const e = pane.querySelector('.canvas-error');
        if (e) { const t = e.textContent; pane.remove(); return { ok: false, err: t }; }
        await new Promise((r) => setTimeout(r, 50));
      }
      pane.remove();
      return { ok: false, err: 'timeout' };
    }, [...VALID_PDF_BYTES]);
    assert('1d objectUrl (blob:) 腿在真实 CSP 下正常渲染', blobOk.ok, blobOk.err || 'ok');

    // 损坏 PDF 错误展示避开顶栏胶囊（>= 56px）
    await openPdfInCanvas(page, 'D:\\stand-data\\uploads\\missing-or-corrupt.pdf', 'missing-or-corrupt.pdf');
    await page.waitForSelector('.canvas-tab-pane .canvas-error', { timeout: 10000 });
    const errBox = await page.evaluate(() => {
      const el = document.querySelector('.canvas-tab-pane .canvas-error');
      const hdr = document.querySelector('.canvas-header');
      const pt = parseFloat(getComputedStyle(el).paddingTop);
      const er = el.getBoundingClientRect();
      const hr = hdr ? hdr.getBoundingClientRect() : { bottom: 46 };
      return { pt, textTop: er.top + pt, hdrBottom: hr.bottom };
    });
    assert('1e 桌面端 PDF 错误展示不被顶栏胶囊遮挡', errBox.pt >= 56 && errBox.textTop >= errBox.hdrBottom, JSON.stringify(errBox));
    assert('1f 桌面亮色零 pageerror / console.error', pageErrors.length === 0 && consoleErrors.length === 0, JSON.stringify({ pageErrors, consoleErrors }));
    await ctx.close();
  }

  // 2. 桌面暗色 1440x900 截图与渲染验证
  {
    const { ctx, page, pageErrors, consoleErrors } = await openAppPage(browser, {
      viewport: { width: 1440, height: 900 },
      theme: 'dark',
    });
    await openPdfInCanvas(page, TEST_PDF_PATH, '311065560539000_Jiang-2025-Performance_of_a_SiPM_Readout_ASIC1.pdf');
    await waitPdfRendered(page);
    if (EVIDENCE_DIR) {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-1440x900.png') });
    }
    assert('2 桌面暗色 PDF 正常渲染且零报错', pageErrors.length === 0 && consoleErrors.length === 0);
    await ctx.close();
  }

  // 3. 手机端 390x844 截图与错误让位验证
  {
    const { ctx, page, pageErrors, consoleErrors } = await openAppPage(browser, {
      viewport: { width: 390, height: 844 },
      theme: 'light',
      mobile: true,
    });
    await openPdfInCanvas(page, TEST_PDF_PATH, '311065560539000_Jiang-2025-Performance_of_a_SiPM_Readout_ASIC1.pdf');
    await waitPdfRendered(page);
    if (EVIDENCE_DIR) {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390x844.png') });
    }
    await openPdfInCanvas(page, 'D:\\stand-data\\uploads\\missing-or-corrupt.pdf', 'missing-or-corrupt.pdf');
    await page.waitForSelector('.canvas-tab-pane .canvas-error', { timeout: 10000 });
    const mPt = await page.evaluate(() => parseFloat(getComputedStyle(document.querySelector('.canvas-tab-pane .canvas-error')).paddingTop));
    assert('3a 手机端 PDF 正常渲染且零报错', pageErrors.length === 0 && consoleErrors.length === 0);
    assert('3b 手机端 PDF 错误展示让位 >= 72px（避开顶栏胶囊）', mPt >= 72, `paddingTop=${mPt}`);
    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(`\npdf-blob-csp-load: ${pass} PASS / ${fail} FAIL`);
process.exit(fail === 0 ? 0 : 1);
