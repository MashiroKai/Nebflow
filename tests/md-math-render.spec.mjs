// md-math-render.spec.mjs — 彻查与回归：文档预览（Canvas / 看板 Markdown）
// 在生产 CSP（无 'unsafe-eval'）+ Monaco AMD（window.define.amd 在场）下，
// 完整渲染行内 $...$、块级 $$...$$、\(...\)、\[...\]，不误伤货币/代码，
// 且在浅色/深色、手机端/桌面端均清晰可读、零 .katex-error / .nf-math-error。
//
// 运行：node tests/md-math-render.spec.mjs
// 可选：SHOTS_DIR=<abs-dir>

import { chromium } from 'playwright';
import http from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import path from 'node:path';
import assert from 'node:assert/strict';

const ROOT = path.resolve('.');
const WEB = path.resolve(ROOT, 'src/main/resources/web');
const SHOTS_DIR = process.env.SHOTS_DIR ? path.resolve(process.env.SHOTS_DIR) : null;

const CSP_HEADER =
  "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; " +
  "connect-src 'self'; img-src 'self' data: blob:; font-src 'self' data:; media-src 'self' blob: data:; " +
  "worker-src 'self' blob:; frame-src 'self' blob: data:; object-src 'none';";

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json',
};

const SAMPLE_DOC = [
  '# PsCube 器件级 SiPM 信号模型与 PSD 性能',
  '',
  '2. Eljen (EJ) 系列中 EJ-276 双门脉冲形状甄别 (PSD) 彻底解决太阳高能粒子事件 (SEP) 强 $\\gamma$/电子背景污染：',
  '',
  '- 在银河宇宙线 (GCR) 场景下（Veto 光收集效率 LCE = 0.50%），EJ-200（纯拓扑）中子纯度为 **81.67%±0.92%**（基线）/ **81.13%±1.06%**（拓扑），$\\gamma$ 误判率 $0.053\\%\\text{--}0.067\\%$；改用 EJ-276（PSD + 拓扑）后，$\\gamma$ 误判被压制至 < 0.0002%，中子纯度提升至 **99.90%–100.00%**（$\\varepsilon_{\\text{gen}}(n)=0.158\\%\\text{--}0.188\\%$）。',
  '- 在 SEP 强辐射场景下，EJ-200 纯拓扑的中子纯度仅 **36.59%±0.32%**（基线）/ **34.60%±0.34%**（拓扑），受 $\\gamma$ 误判（$3.53\\%\\text{--}4.06\\%$）主导；EJ-276（PSD + 拓扑）将 SEP $\\gamma$ 误判压低约 180 倍（至 0.0214%）。',
  '',
  '### 块级与括号公式验证',
  '',
  '行内括号公式 \\( \\alpha + \\beta \\) 与 \\(x_i^2\\) 同一行共存。',
  '',
  '$$',
  'P(n \\mid \\lambda) = \\frac{\\lambda^n e^{-\\lambda}}{n!}, \\quad \\sum_{n=0}^{\\infty} P(n \\mid \\lambda) = 1',
  '$$',
  '',
  '\\[',
  'E = mc^2 + \\int_0^\\infty f(x)\\,dx',
  '\\]',
  '',
  '### 货币与代码保护验证',
  '',
  '预算说明：单价 $100，补贴区间为 $5 到 $10（不应被当作数学公式）。',
  '',
  '行内代码 `$x + y$` 与代码块内的 `$` 不得被渲染：',
  '',
  '```tex',
  '$\\gamma$',
  '$$a + b = c$$',
  '```',
].join('\n');

const HARNESS_HTML = `<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>MD Math Render Harness</title>
  <link rel="stylesheet" href="/css/base.css">
  <link rel="stylesheet" href="/css/split.css">
  <link rel="stylesheet" href="/css/chat.css">
  <link rel="stylesheet" href="/css/mermaid.css">
  <style>
    body {
      margin: 0;
      padding: 0;
      background: var(--color-bg);
      color: var(--color-text);
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Microsoft YaHei", sans-serif;
    }
    .test-shell {
      width: 100%;
      height: 100vh;
      display: flex;
      flex-direction: column;
    }
    .canvas-pane {
      position: relative;
      flex: 1;
      min-height: 0;
      display: flex;
      flex-direction: column;
      background: var(--color-bg);
    }
    .canvas-md-scroll {
      flex: 1;
      overflow: auto;
      padding: 16px 18px 32px;
    }
    .canvas-md-viewer {
      max-width: 780px;
      margin: 0 auto;
      line-height: 1.7;
      font-size: 15px;
    }
  </style>
  <script src="/vendor/marked.min.js"></script>
  <script src="/vendor/highlight.min.js"></script>
  <script>
    // 模拟 Monaco AMD loader 在场（与 katex UMD 冲突的真实诱因之一）
    window.define = function () {};
    window.define.amd = {};
  </script>
</head>
<body>
  <div class="test-shell">
    <div id="pane" class="canvas-pane"></div>
  </div>
</body>
</html>`;

function startServer() {
  const server = http.createServer(async (req, res) => {
    try {
      const url = new URL(req.url || '/', 'http://127.0.0.1');
      if (url.pathname === '/harness.html') {
        res.writeHead(200, {
          'Content-Type': 'text/html; charset=utf-8',
          'Content-Security-Policy': CSP_HEADER,
        });
        res.end(HARNESS_HTML);
        return;
      }
      const rel = decodeURIComponent(url.pathname).replace(/^\/+/, '');
      const file = path.resolve(WEB, rel);
      if (!file.startsWith(WEB + path.sep)) {
        res.writeHead(403);
        res.end('Forbidden');
        return;
      }
      const body = await readFile(file);
      const ext = path.extname(file).toLowerCase();
      res.writeHead(200, {
        'Content-Type': MIME[ext] || 'application/octet-stream',
        'Content-Security-Policy': CSP_HEADER,
      });
      res.end(body);
    } catch {
      res.writeHead(404);
      res.end('Not Found');
    }
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, port: typeof addr === 'object' && addr ? addr.port : 0 });
    });
  });
}

async function runScenario(browser, baseUrl, opts) {
  const context = await browser.newContext({
    viewport: opts.viewport,
    deviceScaleFactor: 1,
    colorScheme: opts.colorScheme,
  });
  const page = await context.newPage();
  const pageErrors = [];
  const consoleErrors = [];
  page.on('pageerror', (err) => pageErrors.push(String(err)));
  page.on('console', (msg) => {
    if (msg.type() === 'error') consoleErrors.push(msg.text());
  });

  await page.goto(`${baseUrl}/harness.html`, { waitUntil: 'networkidle' });

  await page.evaluate(async (doc) => {
    const { armMathHydrate } = await import('/js/mathRender.js');
    const { default: mdViewerPlugin } = await import('/js/viewers/markdown.js');
    armMathHydrate();
    const pane = document.getElementById('pane');
    await mdViewerPlugin.render(pane, { content: doc, fileName: 'PsCube器件级SiPM信号模型.md', readOnly: true });
  }, SAMPLE_DOC);

  // Scroll through once so lazy IntersectionObserver hydrates all math nodes in the document
  await page.evaluate(async () => {
    const scroller = document.querySelector('.canvas-md-scroll');
    if (scroller) {
      scroller.scrollTop = scroller.scrollHeight;
      await new Promise((r) => setTimeout(r, 150));
      scroller.scrollTop = 0;
    }
  });

  try {
    await page.waitForFunction(() => {
      const els = [...document.querySelectorAll('.nf-math')];
      return els.length >= 12 && els.every((el) => el.getAttribute('data-math-state') === 'done');
    }, { timeout: 6000 });
  } catch (e) {
    const diag = await page.evaluate(() => ({
      mathCount: document.querySelectorAll('.nf-math').length,
      paneRect: document.getElementById('pane')?.getBoundingClientRect(),
      scrollerRect: document.querySelector('.canvas-md-scroll')?.getBoundingClientRect(),
      firstMathRect: document.querySelector('.nf-math')?.getBoundingClientRect(),
      states: [...document.querySelectorAll('.nf-math')].map((el) => ({
        state: el.getAttribute('data-math-state'),
        err: el.getAttribute('data-math-error'),
        src: el.getAttribute('data-math-src'),
      })),
      viewerHtmlLen: document.querySelector('.canvas-md-viewer')?.innerHTML.length || 0,
    }));
    console.error('DIAG:', JSON.stringify({ pageErrors, consoleErrors, diag }, null, 2));
    throw e;
  }

  // Wait for katex.min.css stylesheet and fonts to settle
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(150);

  const report = await page.evaluate(() => {
    const viewer = document.querySelector('.canvas-md-viewer');
    const mathEls = [...document.querySelectorAll('.nf-math')];
    const done = mathEls.filter((el) => el.getAttribute('data-math-state') === 'done');
    const errs = mathEls.filter((el) => el.getAttribute('data-math-state') === 'error' || el.classList.contains('nf-math-error'));
    const katexErrors = [...document.querySelectorAll('.katex-error')];
    const katexNodes = [...document.querySelectorAll('.nf-math .katex')];
    const katexDisplay = [...document.querySelectorAll('.nf-math .katex-display')];

    // Check prose outside code/pre/katex annotations for leaked raw LaTeX delimiters
    const clone = viewer.cloneNode(true);
    clone.querySelectorAll('pre, code, .katex').forEach((n) => n.remove());
    const proseText = clone.textContent || '';

    const codeTexts = [...viewer.querySelectorAll('pre, code')].map((n) => n.textContent || '');
    const katexLink = document.querySelector('link[data-nf-katex]');
    const scroller = document.querySelector('.canvas-md-scroll');

    return {
      totalMath: mathEls.length,
      doneCount: done.length,
      errorCount: errs.length,
      katexErrorCount: katexErrors.length,
      katexCount: katexNodes.length,
      katexDisplayCount: katexDisplay.length,
      katexCssLoaded: !!katexLink,
      proseText,
      codeTexts,
      scrollWidth: scroller ? scroller.scrollWidth : 0,
      clientWidth: scroller ? scroller.clientWidth : 0,
      bg: getComputedStyle(document.body).backgroundColor,
      fg: getComputedStyle(viewer).color,
    };
  });

  assert.equal(pageErrors.length, 0, `${opts.name}: unexpected pageerrors: ${pageErrors.join('; ')}`);
  assert.equal(consoleErrors.length, 0, `${opts.name}: unexpected console errors: ${consoleErrors.join('; ')}`);
  assert.equal(report.totalMath, 12, `${opts.name}: expected 12 math spans (10 inline + 2 display), got ${report.totalMath}`);
  assert.equal(report.doneCount, 12, `${opts.name}: all 12 math spans must be done`);
  assert.equal(report.errorCount, 0, `${opts.name}: zero .nf-math-error allowed`);
  assert.equal(report.katexErrorCount, 0, `${opts.name}: zero .katex-error allowed`);
  assert.equal(report.katexCount, 12, `${opts.name}: all 12 math spans must contain .katex DOM`);
  assert.equal(report.katexDisplayCount, 2, `${opts.name}: expected 2 display .katex-display blocks`);
  assert.equal(report.katexCssLoaded, true, `${opts.name}: katex.min.css must be injected`);

  // Verify no leaked raw LaTeX in prose
  for (const leaked of ['$\\gamma$', '$0.053', '$\\varepsilon', '$3.53', '\\alpha + \\beta', 'x_i^2', '\\frac{\\lambda^n']) {
    assert(!report.proseText.includes(leaked), `${opts.name}: leaked raw formula "${leaked}" in prose`);
  }

  // Verify currency prose is intact
  assert(report.proseText.includes('$100'), `${opts.name}: currency $100 must remain intact`);
  assert(report.proseText.includes('$5 到 $10'), `${opts.name}: currency range $5 到 $10 must remain intact`);

  // Verify code blocks / inline code kept literal $
  const joinedCode = report.codeTexts.join('\n');
  assert(joinedCode.includes('$x + y$'), `${opts.name}: inline code $x + y$ must stay literal`);
  assert(joinedCode.includes('$\\gamma$'), `${opts.name}: fenced code $\\gamma$ must stay literal`);

  // Verify no horizontal overflow on mobile or desktop
  assert(
    report.scrollWidth <= report.clientWidth + 1,
    `${opts.name}: horizontal overflow (${report.scrollWidth} > ${report.clientWidth})`
  );

  if (SHOTS_DIR) {
    await mkdir(SHOTS_DIR, { recursive: true });
    const shotPath = path.join(SHOTS_DIR, `${opts.name}.png`);
    await page.screenshot({ path: shotPath, fullPage: false });
    console.log(`SHOT ${opts.name} -> ${shotPath}`);
  }

  console.log(
    `PASS ${opts.name}: total=${report.totalMath} done=${report.doneCount} katex=${report.katexCount} display=${report.katexDisplayCount} err=${report.errorCount} bg=${report.bg} fg=${report.fg}`
  );
  await context.close();
}

const { server, port } = await startServer();
const baseUrl = `http://127.0.0.1:${port}`;
const browser = await chromium.launch({ headless: true });

try {
  const scenarios = [
    { name: 'mobile-light', viewport: { width: 390, height: 844 }, colorScheme: 'light' },
    { name: 'mobile-dark', viewport: { width: 390, height: 844 }, colorScheme: 'dark' },
    { name: 'desktop-light', viewport: { width: 1280, height: 800 }, colorScheme: 'light' },
    { name: 'desktop-dark', viewport: { width: 1280, height: 800 }, colorScheme: 'dark' },
  ];
  for (const s of scenarios) {
    await runScenario(browser, baseUrl, s);
  }
} finally {
  await browser.close();
  server.close();
}
