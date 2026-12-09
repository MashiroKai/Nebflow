#!/usr/bin/env node
// canvas-all-types-safe-area.spec.mjs — Canvas 全文件类型顶部与底部防遮挡 E2E 回归验证
// 覆盖：html (light/dark, 含 position:fixed 顶/底栏)、markdown、code (Monaco)、image、url、yaml
// 视口：桌面 1440×900 + 手机 390×844
// 装置：scripts/lib/visual-harness.mjs（零端口零进程，不碰 :6138）

import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, launchBrowser, createSession, settle, shoot, webRoot } from '../scripts/lib/visual-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const OUT = process.argv[2] || join(ROOT, '.stand', 'tmp', 'canvas-all-types-safe-area-20261209', 'evidence');
mkdirSync(OUT, { recursive: true });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const r2 = (n) => Math.round(n * 100) / 100;

// 1x1 valid PNG (base64)
const TINY_PNG_BUF = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAYAAACp8Z5+AAAAEklEQVQImWP4z8Dw/z8DEwMDAwMjAyMA+8EC/wAAAABJRU5ErkJggg==',
  'base64',
);

const HTML_FIXTURE = (dark) => `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    font-family: system-ui, -apple-system, sans-serif;
    background: ${dark ? '#0f1318' : '#f7f9fc'};
    color: ${dark ? '#e8edf5' : '#161b22'};
  }
  .fixed-nav {
    position: fixed;
    top: 0;
    left: 0;
    right: 0;
    height: 48px;
    display: flex;
    align-items: center;
    padding: 0 16px;
    background: ${dark ? '#171d24' : '#ffffff'};
    border-bottom: 1px solid ${dark ? '#28313d' : '#dfe5ec'};
    font-weight: 600;
    z-index: 10;
  }
  .main {
    padding: 64px 16px 64px;
  }
  .section {
    margin-bottom: 16px;
    padding: 12px;
    border-radius: 8px;
    background: ${dark ? '#161b22' : '#ffffff'};
  }
  .fixed-foot {
    position: fixed;
    bottom: 0;
    left: 0;
    right: 0;
    height: 40px;
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 0 16px;
    background: ${dark ? '#171d24' : '#ffffff'};
    border-top: 1px solid ${dark ? '#28313d' : '#dfe5ec'};
    font-size: 12px;
    z-index: 10;
  }
</style>
</head>
<body>
  <header class="fixed-nav" id="html-fixed-nav">项目控制台 · index.html</header>
  <main class="main">
    <div class="section" id="html-first-section">01 / HOME — 首屏内容</div>
    ${Array.from({ length: 24 }, (_, i) => `<div class="section">Section ${i + 2} — 滚动验证内容</div>`).join('\n')}
    <div class="section" id="html-last-section">END OF HTML</div>
  </main>
  <footer class="fixed-foot" id="html-fixed-foot"><span>HTML Fixed Footer</span><span>v1.0</span></footer>
</body>
</html>`;

const MD_FIXTURE = [
  '# Canvas Safe Area Markdown',
  '',
  ...Array.from({ length: 36 }, (_, i) => `## Section ${i + 1}\n\nParagraph ${i + 1} for scroll & safe-area verification.\n`).join('\n').split('\n'),
  'MD-END-MARKER',
].join('\n');

const CODE_FIXTURE = Array.from({ length: 80 }, (_, i) => `const line_${i + 1} = "canvas safe area code line ${i + 1}";`).join('\n');

const YAML_FIXTURE = Array.from({ length: 60 }, (_, i) => `service_${i + 1}:\n  port: ${8000 + i}\n  enabled: true`).join('\n');

const rows = [];
let pass = 0;
let fail = 0;
function record(id, name, ok, readout) {
  rows.push({ id, name, verdict: ok ? 'PASS' : 'FAIL', readout });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${id}  ${name}\n        ${readout}`);
  if (ok) pass++; else fail++;
}

async function openDoc(s, { id, title, itemType, content, absPath, url }) {
  await s.page.evaluate((item) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: { ...item, pinned: true } }));
  }, { id, title, itemType, content, absPath, url });
  await s.page.waitForSelector(`.canvas-tab-pane[data-tab-id="${id}"]`, { timeout: 20000, state: 'attached' });
  await settle(s.page, 700);
  const isMobile = await s.page.evaluate(() => document.body.classList.contains('mobile-layer'));
  const paneVisible = () => s.page.evaluate((tid) => {
    const p = document.querySelector(`.canvas-tab-pane[data-tab-id="${tid}"]`);
    if (!p) return false;
    const cs = getComputedStyle(p);
    return cs.visibility === 'visible' && p.getBoundingClientRect().height > 1;
  }, id);
  if (isMobile) {
    for (let i = 0; i < 3; i++) {
      if (await paneVisible()) break;
      await s.page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click().catch(() => {});
      await settle(s.page, 700);
    }
  }
  await settle(s.page, 350);
}

const GEOM_PROBE = `(() => {
  const R = (n) => Math.round(n * 100) / 100;
  const vis = (el) => {
    if (!el || !el.isConnected || el.hidden) return false;
    const cs = getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden') return false;
    const r = el.getBoundingClientRect();
    return r.width > 0.5 && r.height > 0.5;
  };
  const pane = document.querySelector('.mf-cv-host > .canvas-tab-pane.active')
            || document.querySelector('.canvas-tab-pane.active');
  if (!pane) return { ok: false, reason: 'no active pane' };
  const pr = pane.getBoundingClientRect();
  const isMobile = document.body.classList.contains('mobile-layer');

  let topChromeBottom = pr.top;
  if (isMobile) {
    for (const sel of ['.mf-strip-chip.on', '.mf-strip-close', '.mf-strip-deck']) {
      for (const el of document.querySelectorAll(sel)) {
        if (!vis(el)) continue;
        const r = el.getBoundingClientRect();
        if (r.bottom > topChromeBottom) topChromeBottom = r.bottom;
      }
    }
  } else {
    const hdr = document.querySelector('#canvas-panel .canvas-header');
    if (vis(hdr)) {
      topChromeBottom = Math.max(topChromeBottom, hdr.getBoundingClientRect().bottom);
    }
  }

  let bottomChromeTop = pr.bottom;
  const bottomSels = [
    '.canvas-source-toggle', '.canvas-ref-select', '.canvas-find-toggle', '.canvas-zoom-bar',
    '.ask-fab', '.note-fab', '.mf-dots', '#mobile-dock',
  ];
  for (const sel of bottomSels) {
    for (const el of document.querySelectorAll(sel)) {
      if (!vis(el)) continue;
      const r = el.getBoundingClientRect();
      if (r.right <= pr.left || r.left >= pr.right) continue;
      if (r.top < pr.top || r.top > pr.bottom + 2) continue;
      if (r.top < bottomChromeTop) bottomChromeTop = r.top;
    }
  }

  const overflowX = Math.max(0, Math.round(document.documentElement.scrollWidth - window.innerWidth));
  const type = pane.dataset.type || '';
  const result = {
    ok: true,
    type,
    isMobile,
    overflowX,
    pane: { top: R(pr.top), bottom: R(pr.bottom), h: R(pr.height), bg: getComputedStyle(pane).backgroundColor },
    topChromeBottom: R(topChromeBottom),
    bottomChromeTop: R(bottomChromeTop),
  };

  const iframe = pane.querySelector('iframe[data-nf-canvas-html]');
  if (iframe) {
    const ir = iframe.getBoundingClientRect();
    let inner = null;
    try {
      const doc = iframe.contentDocument;
      const nav = doc && doc.getElementById('html-fixed-nav');
      const foot = doc && doc.getElementById('html-fixed-foot');
      const bodyCs = doc && doc.body ? getComputedStyle(doc.body) : null;
      inner = {
        bodyPadTop: bodyCs ? bodyCs.paddingTop : null,
        bodyPadBottom: bodyCs ? bodyCs.paddingBottom : null,
        bodyBg: bodyCs ? bodyCs.backgroundColor : null,
        navScreenTop: nav ? R(ir.top + nav.getBoundingClientRect().top) : null,
        footScreenBottom: foot ? R(ir.top + foot.getBoundingClientRect().bottom) : null,
      };
    } catch (_) {}
    result.html = { iframeTop: R(ir.top), iframeBottom: R(ir.bottom), inner };
  }

  const mdScroll = pane.querySelector('.canvas-md-scroll');
  if (mdScroll) {
    const first = mdScroll.querySelector('.canvas-md-viewer > :first-child');
    const last = mdScroll.querySelector('.canvas-md-viewer > :last-child');
    result.md = {
      firstTop: first ? R(first.getBoundingClientRect().top) : null,
      lastBottom: last ? R(last.getBoundingClientRect().bottom) : null,
    };
  }

  const monaco = pane.querySelector('.canvas-monaco-container');
  if (monaco) {
    const firstLine = monaco.querySelector('.view-lines > .view-line');
    result.code = {
      containerTop: R(monaco.getBoundingClientRect().top),
      firstLineTop: firstLine ? R(firstLine.getBoundingClientRect().top) : null,
    };
  }

  const imgWrap = pane.querySelector('.canvas-image-viewer');
  if (imgWrap) {
    const vp = imgWrap.querySelector('.canvas-image-viewport');
    result.image = {
      vpTop: vp ? R(vp.getBoundingClientRect().top) : null,
      vpBottom: vp ? R(vp.getBoundingClientRect().bottom) : null,
    };
  }

  if (type === 'url') {
    const kids = [...pane.children];
    const bar = kids[0];
    const hint = kids[kids.length - 1];
    result.url = {
      barTop: bar ? R(bar.getBoundingClientRect().top) : null,
      hintBottom: hint ? R(hint.getBoundingClientRect().bottom) : null,
    };
  }

  if (type === 'yaml' || pane.classList.contains('scrollable')) {
    const first = pane.firstElementChild;
    const last = pane.lastElementChild;
    result.scrollable = {
      padTop: R(parseFloat(getComputedStyle(pane).paddingTop) || 0),
      padBottom: R(parseFloat(getComputedStyle(pane).paddingBottom) || 0),
      firstTop: first ? R(first.getBoundingClientRect().top) : null,
      lastBottom: last ? R(last.getBoundingClientRect().bottom) : null,
    };
  }

  return result;
})()`;

const { mod: pw } = loadPlaywright();
const { browser, label } = await launchBrowser(pw);
console.log(`canvas-all-types-safe-area: web=${webRoot()} browser=${label} out=${OUT}`);

const pageErrors = [];

async function runSuite(modeName, width, height, colorScheme) {
  const s = await createSession(browser, { width, height, colorScheme });
  s.page.on('pageerror', (e) => {
    const msg = String(e.message || e);
    if (msg.startsWith('Not Found')) return;
    pageErrors.push(`${modeName}: ${msg}`);
  });
  await s.page.route('https://example.com/**', (route) => route.fulfill({
    status: 200,
    contentType: 'text/html; charset=utf-8',
    body: '<!DOCTYPE html><html><body><p>Example URL</p></body></html>',
  }));
  await s.page.route('**/api/nf-file**', (route) => {
    const u = decodeURIComponent(route.request().url());
    if (u.includes('.png')) {
      return route.fulfill({ status: 200, contentType: 'image/png', body: TINY_PNG_BUF });
    }
    if (u.includes('.html')) {
      return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: HTML_FIXTURE(colorScheme === 'dark') });
    }
    if (u.includes('.yaml')) {
      return route.fulfill({ status: 200, contentType: 'text/yaml; charset=utf-8', body: YAML_FIXTURE });
    }
    if (u.includes('.js')) {
      return route.fulfill({ status: 200, contentType: 'text/javascript; charset=utf-8', body: CODE_FIXTURE });
    }
    return route.fulfill({ status: 200, contentType: 'text/markdown; charset=utf-8', body: MD_FIXTURE });
  });
  await s.boot();

  const tag = `${modeName}-${colorScheme}`;
  const isMobile = modeName === 'mobile';

  // 1. HTML
  await openDoc(s, {
    id: `file:/tmp/test-${tag}.html`,
    title: 'index.html',
    itemType: 'html',
    content: HTML_FIXTURE(colorScheme === 'dark'),
    absPath: `/tmp/test-${tag}.html`,
  });
  const htmlRes = await s.page.evaluate(GEOM_PROBE);
  writeFileSync(join(OUT, `${tag}-html.png`), await shoot(s.page, isMobile ? {} : { selector: '#canvas-panel' }));
  record(`${tag}-html-top`, `${tag} html 顶部防遮挡（含 fixed nav）`,
    htmlRes.ok && htmlRes.html && htmlRes.html.iframeTop >= htmlRes.topChromeBottom - 1 &&
    (htmlRes.html.inner?.navScreenTop ?? htmlRes.html.iframeTop) >= htmlRes.topChromeBottom - 1 &&
    htmlRes.html.inner?.bodyPadTop === '0px',
    `iframeTop=${htmlRes.html?.iframeTop} topChromeBottom=${htmlRes.topChromeBottom} navScreenTop=${htmlRes.html?.inner?.navScreenTop} bodyPadTop=${htmlRes.html?.inner?.bodyPadTop}`);
  record(`${tag}-html-bottom`, `${tag} html 底部防遮挡（含 fixed footer）`,
    htmlRes.ok && htmlRes.html && htmlRes.html.iframeBottom <= htmlRes.bottomChromeTop + 1 &&
    (htmlRes.html.inner?.footScreenBottom ?? htmlRes.html.iframeBottom) <= htmlRes.bottomChromeTop + 1 &&
    htmlRes.html.inner?.bodyPadBottom === '0px',
    `iframeBottom=${htmlRes.html?.iframeBottom} bottomChromeTop=${htmlRes.bottomChromeTop} footScreenBottom=${htmlRes.html?.inner?.footScreenBottom} bodyPadBottom=${htmlRes.html?.inner?.bodyPadBottom}`);
  record(`${tag}-html-bg`, `${tag} html 背景统一 & overflowX===0`,
    htmlRes.ok && htmlRes.overflowX === 0 && htmlRes.pane.bg === htmlRes.html?.inner?.bodyBg,
    `paneBg=${htmlRes.pane?.bg} bodyBg=${htmlRes.html?.inner?.bodyBg} overflowX=${htmlRes.overflowX}`);

  if (colorScheme === 'dark') {
    // 2. Markdown
    await openDoc(s, {
      id: `file:/tmp/test-${modeName}.md`,
      title: 'readme.md',
      itemType: 'markdown',
      content: MD_FIXTURE,
      absPath: `/tmp/test-${modeName}.md`,
    });
    const mdTop = await s.page.evaluate(GEOM_PROBE);
    await s.page.evaluate(() => {
      const sc = document.querySelector('.canvas-tab-pane.active .canvas-md-scroll');
      if (sc) sc.scrollTop = sc.scrollHeight;
    });
    await sleep(200);
    const mdBot = await s.page.evaluate(GEOM_PROBE);
    record(`${modeName}-md`, `${modeName} markdown 顶/底防遮挡 & overflowX===0`,
      mdTop.md?.firstTop >= mdTop.topChromeBottom - 1 && mdBot.md?.lastBottom <= mdBot.bottomChromeTop - 8 && mdBot.overflowX === 0,
      `firstTop=${mdTop.md?.firstTop} >= ${mdTop.topChromeBottom}; lastBottom=${mdBot.md?.lastBottom} <= ${mdBot.bottomChromeTop - 8}; overflowX=${mdBot.overflowX}`);

    // 3. Code (Monaco)
    await openDoc(s, {
      id: `file:/tmp/test-${modeName}.js`,
      title: 'app.js',
      itemType: 'code',
      content: CODE_FIXTURE,
      absPath: `/tmp/test-${modeName}.js`,
    });
    await settle(s.page, 600);
    const codeRes = await s.page.evaluate(GEOM_PROBE);
    record(`${modeName}-code`, `${modeName} code (Monaco) 顶防遮挡 & overflowX===0`,
      codeRes.code?.firstLineTop >= codeRes.topChromeBottom - 1 && codeRes.overflowX === 0,
      `firstLineTop=${codeRes.code?.firstLineTop} >= ${codeRes.topChromeBottom}; overflowX=${codeRes.overflowX}`);

    // 4. Image
    await openDoc(s, {
      id: `file:/tmp/test-${modeName}.png`,
      title: 'sample.png',
      itemType: 'image',
      content: '',
      absPath: `/tmp/test-${modeName}.png`,
    });
    const imgRes = await s.page.evaluate(GEOM_PROBE);
    record(`${modeName}-image`, `${modeName} image 顶/底防遮挡 & overflowX===0`,
      imgRes.image?.vpTop >= imgRes.topChromeBottom - 1 && imgRes.image?.vpBottom <= imgRes.bottomChromeTop + 1 && imgRes.overflowX === 0,
      `vpTop=${imgRes.image?.vpTop} >= ${imgRes.topChromeBottom}; vpBottom=${imgRes.image?.vpBottom} <= ${imgRes.bottomChromeTop}; overflowX=${imgRes.overflowX}`);

    // 5. URL
    await openDoc(s, {
      id: `url:https://example.com/${modeName}`,
      title: 'example.com',
      itemType: 'url',
      url: 'https://example.com/',
    });
    const urlRes = await s.page.evaluate(GEOM_PROBE);
    record(`${modeName}-url`, `${modeName} url 顶/底防遮挡 & overflowX===0`,
      urlRes.url?.barTop >= urlRes.topChromeBottom - 1 && urlRes.url?.hintBottom <= urlRes.bottomChromeTop + 1 && urlRes.overflowX === 0,
      `barTop=${urlRes.url?.barTop} >= ${urlRes.topChromeBottom}; hintBottom=${urlRes.url?.hintBottom} <= ${urlRes.bottomChromeTop}; overflowX=${urlRes.overflowX}`);

    // 6. YAML (scrollable pane family)
    await openDoc(s, {
      id: `file:/tmp/test-${modeName}.yaml`,
      title: 'config.yaml',
      itemType: 'yaml',
      content: YAML_FIXTURE,
      absPath: `/tmp/test-${modeName}.yaml`,
    });
    const yamlTop = await s.page.evaluate(GEOM_PROBE);
    await s.page.evaluate(() => {
      const p = document.querySelector('.canvas-tab-pane.active');
      if (p) p.scrollTop = p.scrollHeight;
    });
    await sleep(200);
    const yamlBot = await s.page.evaluate(GEOM_PROBE);
    const yamlLimit = yamlBot.bottomChromeTop < yamlBot.pane.bottom - 1 ? yamlBot.bottomChromeTop - 8 : yamlBot.bottomChromeTop + 1;
    record(`${modeName}-yaml`, `${modeName} yaml 顶/底防遮挡 & overflowX===0`,
      yamlTop.scrollable?.firstTop >= yamlTop.topChromeBottom - 1 && yamlBot.scrollable?.lastBottom <= yamlLimit && yamlBot.overflowX === 0,
      `firstTop=${yamlTop.scrollable?.firstTop} >= ${yamlTop.topChromeBottom}; lastBottom=${yamlBot.scrollable?.lastBottom} <= ${yamlLimit}; overflowX=${yamlBot.overflowX}`);
  }

  await s.close();
}

await runSuite('desktop', 1440, 900, 'light');
await runSuite('desktop', 1440, 900, 'dark');
await runSuite('mobile', 390, 844, 'light');
await runSuite('mobile', 390, 844, 'dark');

record('no-pageerror', '零未捕获 pageerror', pageErrors.length === 0, `errors=${pageErrors.length} ${pageErrors.join('; ')}`);

writeFileSync(join(OUT, 'summary.json'), JSON.stringify({ pass, fail, rows }, null, 2));
console.log(`\n=== ${pass} PASS / ${fail} FAIL ===`);
console.log(`evidence: ${OUT}`);

await browser.close();
process.exit(fail > 0 ? 1 : 0);
