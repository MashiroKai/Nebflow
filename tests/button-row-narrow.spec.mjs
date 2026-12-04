import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { readFileSync, existsSync } from 'node:fs';
import { join, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const ROOT = fileURLToPath(new URL('..', import.meta.url));
const WEB_ROOT = join(ROOT, 'src', 'main', 'resources', 'web');
const require = createRequire(import.meta.url);

function loadPlaywright() {
  for (const cand of [
    join(ROOT, 'node_modules', 'playwright', 'index.mjs'),
    'D:/stand/stand/node_modules/playwright/index.mjs',
  ]) {
    if (existsSync(cand)) return cand;
  }
  return null;
}

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

const savedText = 'version: 1\nrules:\n  - id: r1\n    match: { role: worker }\n    use: claude-sonnet-4\n';

test('model rules footer keeps source, pill row, and ask FAB on one non-overlapping row at >=360px', async (t) => {
  const pwEntry = loadPlaywright();
  if (!pwEntry) {
    t.skip('playwright not installed');
    return;
  }
  const { chromium } = await import(`file:///${pwEntry.replace(/\\/g, '/')}`);

  const server = http.createServer((req, res) => {
    const url = (req.url || '/').split('?')[0];
    if (url === '/__harness.html') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(`<!doctype html>
<html data-theme="light">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <link rel="stylesheet" href="/css/base.css" />
  <link rel="stylesheet" href="/css/sapphire.css" />
  <link rel="stylesheet" href="/css/stand-tokens.css" />
  <link rel="stylesheet" href="/css/design-system.css" />
  <link rel="stylesheet" href="/css/sidebar.css" />
  <link rel="stylesheet" href="/css/settingsRows.css" />
  <link rel="stylesheet" href="/css/ask.css" />
  <link rel="stylesheet" href="/css/mobileLayer.css" />
  <link rel="stylesheet" href="/css/glass.css" />
  <link rel="stylesheet" href="/css/flatButtons.css" />
  <style>
    body { margin: 0; padding: 12px; background: var(--color-bg); color: var(--color-text); font-family: var(--ds-font-ui); }
    #settings-modal { position: relative; max-width: 820px; margin: 0 auto; background: var(--color-surface); border-radius: var(--ds-radius-shell); padding: 16px; border: 1px solid var(--ds-border-hairline); }
    #settings-content { display: flex; flex-direction: column; min-height: 360px; }
    #mr-host { flex: 1 1 auto; }
  </style>
</head>
<body class="mobile-layer">
  <div id="settings-modal">
    <div id="settings-content">
      <div id="mr-host"></div>
      <div class="mp-mode-footer">
        <div class="mp-mode-footer-left"></div>
        <div class="mp-mode-footer-center"></div>
        <div class="mp-mode-footer-right"></div>
      </div>
    </div>
  </div>
  <script type="module">
    window.__STAND_LOCALE = 'zh-CN';
    import { mountModelRulesSection } from '/js/sidebar/modelRulesPanel.js';
    const host = document.getElementById('mr-host');
    const footer = document.querySelector('.mp-mode-footer');
    await mountModelRulesSection(host, footer);
    window.__MOUNTED = true;
  </script>
</body>
</html>`);
      return;
    }
    if (url === '/api/model-rules') {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ mode: 'rules', saved: savedText, text: savedText, staged: null, errors: [] }));
      return;
    }
    const filePath = join(WEB_ROOT, url.replace(/^\/+/, ''));
    if (existsSync(filePath)) {
      const ext = extname(filePath);
      res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
      res.end(readFileSync(filePath));
      return;
    }
    res.writeHead(404);
    res.end('Not found');
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;
  const browser = await chromium.launch({ headless: true });

  try {
    for (const vp of [{ width: 360, height: 800 }, { width: 375, height: 812 }]) {
      const ctx = await browser.newContext({ viewport: vp, colorScheme: 'light' });
      const page = await ctx.newPage();
      await page.goto(`${baseUrl}/__harness.html`, { waitUntil: 'networkidle' });
      await page.waitForFunction(() => window.__MOUNTED === true, { timeout: 10000 });
      const geom = await page.evaluate(() => {
        const box = (s) => {
          const r = document.querySelector(s).getBoundingClientRect();
          return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, w: r.width, h: r.height };
        };
        const items = [...document.querySelectorAll('.mr-actions .ds-btn-row__item')].map((el) => {
          const r = el.getBoundingClientRect();
          return { top: Math.round(r.top), left: r.left, right: r.right, w: r.width, h: r.height };
        });
        return {
          vw: window.innerWidth,
          source: box('.rules-footer-source'),
          actions: box('.mp-mode-footer-center .mr-actions'),
          ask: box('.rules-footer-ask'),
          items,
        };
      });

      assert.ok(geom.source.left >= 0 && geom.ask.right <= geom.vw, `${vp.width}px: footer clipped by viewport`);
      assert.ok(geom.source.right < geom.actions.left, `${vp.width}px: source overlaps actions`);
      assert.ok(geom.actions.right < geom.ask.left, `${vp.width}px: actions overlap ask`);
      assert.equal(Math.round(geom.source.w), 48, `${vp.width}px: source FAB must stay 48px`);
      assert.equal(Math.round(geom.ask.w), 48, `${vp.width}px: ask FAB must stay 48px`);
      assert.equal(geom.items.length, 3);
      for (const it of geom.items) {
        assert.equal(it.top, geom.items[0].top, `${vp.width}px: pill row items wrapped onto second line`);
      }
      await ctx.close();
    }
  } finally {
    await browser.close();
    server.close();
  }
});
