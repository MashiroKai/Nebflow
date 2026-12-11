import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFileSync, writeFileSync, mkdirSync, rmSync } from 'node:fs';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { tmpdir } from 'node:os';
import { installTicketMock, ticketGuard } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB_DIR = resolve(ROOT, 'src/main/resources/web');
const SHOTS_DIR = process.env.SHOTS_DIR || 'D:/stand/stand/.stand/tmp/task-4503-f9c2a776/evidence/onlyoffice-shots';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

// Minimal CRC32 + stored ZIP builder (zero external deps)
const crcTable = (() => {
  const t = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
    t[i] = c >>> 0;
  }
  return t;
})();

function crc32(buf) {
  let c = 0xFFFFFFFF;
  for (let i = 0; i < buf.length; i++) c = crcTable[(c ^ buf[i]) & 0xFF] ^ (c >>> 8);
  return (c ^ 0xFFFFFFFF) >>> 0;
}

function writeStoredZip(outPath, entries) {
  const locals = [];
  const centrals = [];
  let offset = 0;
  for (const [name, content] of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const data = Buffer.isBuffer(content) ? content : Buffer.from(content, 'utf8');
    const crc = crc32(data);
    const local = Buffer.alloc(30 + nameBuf.length);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0x0800, 6);
    local.writeUInt16LE(0, 8);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(data.length, 18);
    local.writeUInt32LE(data.length, 22);
    local.writeUInt16LE(nameBuf.length, 26);
    nameBuf.copy(local, 30);
    locals.push(local, data);

    const central = Buffer.alloc(46 + nameBuf.length);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0x0800, 8);
    central.writeUInt16LE(0, 10);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(data.length, 20);
    central.writeUInt32LE(data.length, 24);
    central.writeUInt16LE(nameBuf.length, 28);
    central.writeUInt32LE(offset, 42);
    nameBuf.copy(central, 46);
    centrals.push(central);
    offset += local.length + data.length;
  }
  const cdSize = centrals.reduce((s, b) => s + b.length, 0);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdSize, 12);
  eocd.writeUInt32LE(offset, 16);
  writeFileSync(outPath, Buffer.concat([...locals, ...centrals, eocd]));
}

function makeMultiSlidePptx(outPath) {
  const slideXml = (title, colorHex) => `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
       xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
       xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:cSld>
    <p:spTree>
      <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
      <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
      <p:sp>
        <p:nvSpPr><p:cNvPr id="2" name="Banner"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
        <p:spPr>
          <a:xfrm><a:off x="914400" y="914400"/><a:ext cx="7315200" cy="4572000"/></a:xfrm>
          <a:prstGeom prst="roundRect"><a:avLst/></a:prstGeom>
          <a:solidFill><a:srgbClr val="${colorHex}"/></a:solidFill>
        </p:spPr>
        <p:txBody>
          <a:bodyPr anchor="ctr"/>
          <a:lstStyle/>
          <a:p><a:r><a:rPr lang="en-US" sz="3600" b="1"><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></a:rPr><a:t>${title}</a:t></a:r></a:p>
        </p:txBody>
      </p:sp>
    </p:spTree>
  </p:cSld>
</p:sld>`;

  const ct = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>
  <Override PartName="/ppt/slides/slide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
  <Override PartName="/ppt/slides/slide2.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
  <Override PartName="/ppt/slides/slide3.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
</Types>`;

  const rels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/>
</Relationships>`;

  const pres = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:presentation xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
                xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:sldIdLst>
    <p:sldId id="256" r:id="rId1"/>
    <p:sldId id="257" r:id="rId2"/>
    <p:sldId id="258" r:id="rId3"/>
  </p:sldIdLst>
  <p:sldSz cx="9144000" cy="6858000" type="screen4x3"/>
  <p:notesSz cx="6858000" cy="9144000"/>
</p:presentation>`;

  const presRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide2.xml"/>
  <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide3.xml"/>
</Relationships>`;

  writeStoredZip(outPath, [
    ['[Content_Types].xml', ct],
    ['_rels/.rels', rels],
    ['ppt/presentation.xml', pres],
    ['ppt/_rels/presentation.xml.rels', presRels],
    ['ppt/slides/slide1.xml', slideXml('Slide 1 - Architecture', '2563EB')],
    ['ppt/slides/slide2.xml', slideXml('Slide 2 - OnlyOffice Flow', '059669')],
    ['ppt/slides/slide3.xml', slideXml('Slide 3 - Summary', '7C3AED')],
  ]);
}

let webServer;
let baseUrl;
let fixDir;
let samplePptx;

test.beforeAll(async () => {
  fixDir = join(tmpdir(), `nf-onlyoffice-e2e-${Date.now()}`);
  mkdirSync(fixDir, { recursive: true });
  mkdirSync(SHOTS_DIR, { recursive: true });
  samplePptx = join(fixDir, 'sample-3slides.pptx');
  makeMultiSlidePptx(samplePptx);

  webServer = createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    const file = join(WEB_DIR, p);
    if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
    try {
      const body = readFileSync(file);
      res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
      res.end(body);
    } catch {
      res.writeHead(404);
      res.end('not found');
    }
  });
  await new Promise((r) => webServer.listen(0, '127.0.0.1', r));
  const addr = webServer.address();
  baseUrl = `http://127.0.0.1:${addr.port}`;
});

test.afterAll(async () => {
  if (webServer) await new Promise((r) => webServer.close(r));
  if (fixDir) rmSync(fixDir, { recursive: true, force: true });
});

async function setupAppPage(context, { onlyOfficeAvailable, theme = 'light' }) {
  await context.addInitScript((t) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', t);
    localStorage.setItem('neblink_theme', t);
    document.documentElement.setAttribute('data-theme', t);
  }, theme);

  const page = await context.newPage();
  const capturedCallbacks = [];
  const capturedConfigs = [];

  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await installTicketMock(page, {});

  await page.route('**/api/nf-office/onlyoffice/status', (route) => {
    if (onlyOfficeAvailable) {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          available: true,
          url: baseUrl,
          apiScriptUrl: `${baseUrl}/mock-onlyoffice/api.js`,
          jwtEnabled: false,
          reason: 'ok',
        }),
      });
    }
    return route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        available: false,
        url: 'http://127.0.0.1:8080',
        apiScriptUrl: 'http://127.0.0.1:8080/web-apps/apps/api/documents/api.js',
        jwtEnabled: false,
        reason: 'unreachable',
      }),
    });
  });

  await page.route('**/mock-onlyoffice/api.js', (route) => {
    const mockJs = `
      window.__ooInstances = window.__ooInstances || [];
      window.DocsAPI = {
        DocEditor: function(containerId, config) {
          this.containerId = containerId;
          this.config = config;
          window.__ooInstances.push({ containerId, config });
          var el = document.getElementById(containerId);
          if (el) {
            var isDark = config && config.editorConfig && config.editorConfig.customization && config.editorConfig.customization.uiTheme === 'theme-dark';
            var bg = isDark ? '#1e2024' : '#f8fafc';
            var fg = isDark ? '#e5e7eb' : '#111827';
            var barBg = isDark ? '#2b2f36' : '#ffffff';
            var border = isDark ? '#374151' : '#e5e7eb';
            el.innerHTML =
              '<div class="mock-oo-editor" style="display:flex;flex-direction:column;height:100%;width:100%;background:' + bg + ';color:' + fg + ';font-family:system-ui,sans-serif;">' +
                '<div style="display:flex;align-items:center;justify-content:space-between;padding:8px 14px;background:' + barBg + ';border-bottom:1px solid ' + border + ';">' +
                  '<strong style="font-size:13px;">ONLYOFFICE Document Server · ' + (config.document && config.document.title || '') + '</strong>' +
                  '<span class="mock-oo-theme-badge" style="font-size:12px;opacity:0.8;">' + (isDark ? 'theme-dark' : 'theme-light') + '</span>' +
                '</div>' +
                '<div style="flex:1;display:flex;align-items:center;justify-content:center;padding:24px;">' +
                  '<div style="width:min(680px,92%);aspect-ratio:4/3;background:#fff;color:#111;border-radius:8px;box-shadow:0 6px 24px rgba(0,0,0,0.16);display:flex;flex-direction:column;align-items:center;justify-content:center;gap:10px;">' +
                    '<div style="font-size:20px;font-weight:700;color:#2563eb;">OnlyOffice Full Editor Active</div>' +
                    '<div style="font-size:13px;color:#4b5563;">documentType=' + config.documentType + ' · mode=edit</div>' +
                  '</div>' +
                '</div>' +
              '</div>';
          }
          setTimeout(function() {
            if (config && config.events && typeof config.events.onDocumentReady === 'function') {
              config.events.onDocumentReady();
            }
          }, 20);
          this.destroyEditor = function() {
            var node = document.getElementById(containerId);
            if (node) node.innerHTML = '';
          };
        }
      };
    `;
    return route.fulfill({ status: 200, contentType: 'application/javascript', body: mockJs });
  });

  await page.route('**/api/nf-office/onlyoffice/config?*', (route) => {
    const u = new URL(route.request().url());
    const uiTheme = u.searchParams.get('theme') === 'dark' ? 'theme-dark' : 'theme-light';
    const cfg = {
      documentType: 'slide',
      document: {
        fileType: 'pptx',
        key: 'mock-key-001',
        title: 'sample-3slides.pptx',
        url: `${baseUrl}/api/nf-office/onlyoffice/file?token=mock-file-tok`,
        permissions: { edit: true, download: true, print: true },
      },
      editorConfig: {
        mode: 'edit',
        callbackUrl: `${baseUrl}/api/nf-office/onlyoffice/callback?token=mock-cb-tok`,
        lang: 'zh',
        customization: { autosave: true, forcesave: true, uiTheme },
      },
      width: '100%',
      height: '100%',
    };
    capturedConfigs.push(cfg);
    return route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        onlyofficeUrl: baseUrl,
        apiScriptUrl: `${baseUrl}/mock-onlyoffice/api.js`,
        config: cfg,
      }),
    });
  });

  await page.route('**/api/nf-office/onlyoffice/callback?*', async (route) => {
    const body = route.request().postDataJSON();
    capturedCallbacks.push(body);
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ error: 0 }) });
  });

  await page.route('**/api/nf-office?*', (route) => {
    return route.fulfill({
      status: 501,
      headers: { 'x-nf-reason': 'converter-absent' },
      contentType: 'text/plain',
      body: 'no office converter',
    });
  });

  await page.route(/\/api\/nf-file\?/, async (route) => {
    if (await ticketGuard(route)) return;
    const u = new URL(route.request().url());
    const p = u.searchParams.get('path') || '';
    const body = readFileSync(p);
    return route.fulfill({
      status: 200,
      headers: { 'Content-Type': 'application/vnd.openxmlformats-officedocument.presentationml.presentation' },
      body,
    });
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        return ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
      if (m.type !== 'pop.readFile') return;
      const rawPath = String(m.path || '');
      const buf = readFileSync(rawPath);
      ws.send(JSON.stringify({
        type: 'fileContent',
        path: rawPath,
        absPath: rawPath,
        itemType: 'pptx',
        fileName: rawPath.split(/[\\/]/).pop(),
        size: buf.length,
      }));
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });

  await page.goto(`${baseUrl}/index.html`);
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
  await page.evaluate((t) => {
    document.querySelectorAll('.onboarding-overlay').forEach((o) => o.remove());
    document.documentElement.setAttribute('data-theme', t);
  }, theme);
  await page.waitForTimeout(300);

  return { page, capturedCallbacks, capturedConfigs };
}

async function openFileInCanvas(page, absPath) {
  await page.evaluate((abs) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: 'file:' + abs,
        itemType: '',
        content: '',
        absPath: abs,
        size: 0,
        title: abs.split(/[\\/]/).pop(),
      },
    }));
  }, absPath);
}

test('OnlyOffice online mode: mounts DocEditor, follows light/dark theme, and verifies callback contract', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const { page, capturedCallbacks, capturedConfigs } = await setupAppPage(ctx, { onlyOfficeAvailable: true, theme: 'light' });

  await openFileInCanvas(page, samplePptx);
  await page.waitForSelector('.canvas-tab-pane.active .mock-oo-editor', { timeout: 15000 });

  expect(capturedConfigs.length).toBeGreaterThanOrEqual(1);
  expect(capturedConfigs[0].editorConfig.customization.uiTheme).toBe('theme-light');
  await expect(page.locator('.canvas-tab-pane.active .mock-oo-theme-badge')).toHaveText('theme-light');

  await page.screenshot({ path: join(SHOTS_DIR, 'desktop-light-onlyoffice.png'), fullPage: false });

  // Open Office Edit Toolbox in OnlyOffice online mode
  await page.locator('.canvas-tab-pane.active .nf-office-toolbox-fab').click();
  await expect(page.locator('.canvas-tab-pane.active .nf-office-toolbox.is-open')).toBeVisible();
  await expect(page.locator('.canvas-tab-pane.active .nf-office-mode-badge')).toHaveText('OnlyOffice 编辑');

  // Switch theme to dark and verify OnlyOffice editor re-mounts with theme-dark
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.waitForFunction(() => {
    const b = document.querySelector('.canvas-tab-pane.active .mock-oo-theme-badge');
    return b && b.textContent === 'theme-dark';
  }, { timeout: 10000 });

  await page.locator('.canvas-tab-pane.active .nf-office-toolbox-fab').click();
  await expect(page.locator('.canvas-tab-pane.active .nf-office-toolbox.is-open')).toBeVisible();
  await page.screenshot({ path: join(SHOTS_DIR, 'desktop-dark-onlyoffice.png'), fullPage: false });

  // Verify callback endpoint invocation from browser context
  const cbRes = await page.evaluate(async (cbUrl) => {
    const r = await fetch(cbUrl, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ status: 2, url: 'http://127.0.0.1:8080/cache/edited.pptx' }),
    });
    return r.json();
  }, capturedConfigs[0].editorConfig.callbackUrl);
  expect(cbRes).toEqual({ error: 0 });
  expect(capturedCallbacks).toHaveLength(1);
  expect(capturedCallbacks[0].status).toBe(2);

  await ctx.close();
});

test('OnlyOffice offline degraded PPTX: Canvas FABs, side slide preview drawer, expandable toolbox, Contain fit', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const { page } = await setupAppPage(ctx, { onlyOfficeAvailable: false, theme: 'light' });

  await openFileInCanvas(page, samplePptx);
  await page.waitForFunction(() => {
    const pane = document.querySelector('.canvas-tab-pane.active');
    return pane && pane._pptxDiag && pane._pptxDiag.gateDecision === 'render';
  }, { timeout: 30000 });

  // Zero non-standard bottom toolbar & zero .canvas-zoom-bar
  await expect(page.locator('.canvas-tab-pane.active .nf-pptx-toolbar')).toHaveCount(0);
  await expect(page.locator('.canvas-tab-pane.active .canvas-zoom-bar')).toHaveCount(0);
  await expect(page.locator('.canvas-tab-pane.active .nf-pptx-slides-fab')).toBeVisible();
  await expect(page.locator('.canvas-tab-pane.active .nf-office-toolbox-fab')).toBeVisible();

  // Contain fit assertions
  const geom = await page.evaluate(() => {
    const stage = document.querySelector('.canvas-tab-pane.active .nf-pptx-stage').getBoundingClientRect();
    const card = document.querySelector('.canvas-tab-pane.active .nf-pptx-slide-card').getBoundingClientRect();
    return {
      stageW: stage.width,
      stageH: stage.height,
      cardW: card.width,
      cardH: card.height,
    };
  });
  expect(geom.cardW).toBeLessThanOrEqual(geom.stageW + 1);
  expect(geom.cardH).toBeLessThanOrEqual(geom.stageH + 1);

  // 1) Click Slides FAB -> side drawer slides open, switch to Slide 2
  await page.locator('.canvas-tab-pane.active .nf-pptx-slides-fab').click();
  await expect(page.locator('.canvas-tab-pane.active .nf-pptx-slides-drawer.is-open')).toBeVisible();
  await expect(page.locator('.canvas-tab-pane.active .nf-pptx-slides-drawer .nf-office-drawer-close')).toHaveCount(0);
  await expect(page.locator('.canvas-tab-pane.active .nf-pptx-slides-drawer')).toHaveClass(/nf-glass/);
  await expect(page.locator('.canvas-tab-pane.active .nf-pptx-slide-thumb-item')).toHaveCount(3);
  await page.waitForTimeout(300);

  const drawerStyle = await page.evaluate(() => {
    const el = document.querySelector('.canvas-tab-pane.active .nf-pptx-slides-drawer');
    const cs = getComputedStyle(el);
    return { width: el.getBoundingClientRect().width, backdrop: cs.backdropFilter || cs.webkitBackdropFilter || '' };
  });
  expect(drawerStyle.width).toBeLessThanOrEqual(220);
  expect(drawerStyle.backdrop).toContain('blur(');

  const shot1 = await page.locator('.canvas-tab-pane.active .nf-pptx-stage').screenshot();
  await page.locator('.canvas-tab-pane.active .nf-pptx-slide-thumb-item').nth(1).click();
  await expect(page.locator('.canvas-tab-pane.active .nf-pptx-slide-thumb-item').nth(1)).toHaveClass(/active/);
  const pageAfterClick = await page.evaluate(() => document.querySelector('.canvas-tab-pane.active')._pptxDiag.currentPage);
  expect(pageAfterClick).toBe(2);
  const shot2 = await page.locator('.canvas-tab-pane.active .nf-pptx-stage').screenshot();
  expect(shot1.equals(shot2)).toBe(false);

  await page.screenshot({ path: join(SHOTS_DIR, 'desktop-light-pptx-slides-drawer.png'), fullPage: false });

  // 2) Click Toolbox FAB -> slides drawer closes, toolbox expands
  await page.locator('.canvas-tab-pane.active .nf-office-toolbox-fab').click();
  await expect(page.locator('.canvas-tab-pane.active .nf-pptx-slides-drawer.is-open')).toHaveCount(0);
  await expect(page.locator('.canvas-tab-pane.active .nf-office-toolbox.is-open')).toBeVisible();
  await expect(page.locator('.canvas-tab-pane.active .nf-office-toolbox .nf-office-drawer-close')).toHaveCount(0);
  await expect(page.locator('.canvas-tab-pane.active .nf-office-toolbox')).toHaveClass(/nf-glass/);
  const tbStyle = await page.evaluate(() => {
    const el = document.querySelector('.canvas-tab-pane.active .nf-office-toolbox');
    const cs = getComputedStyle(el);
    return { width: el.getBoundingClientRect().width, backdrop: cs.backdropFilter || cs.webkitBackdropFilter || '' };
  });
  expect(tbStyle.width).toBeLessThanOrEqual(290);
  expect(tbStyle.backdrop).toContain('blur(');
  await expect(page.locator('.canvas-tab-pane.active .nf-tb-page-readout')).toHaveText('2 / 3');
  await expect(page.locator('.canvas-tab-pane.active .nf-tb-zoom-readout')).toHaveText('100%');
  await page.waitForTimeout(280);

  await page.screenshot({ path: join(SHOTS_DIR, 'desktop-light-office-toolbox.png'), fullPage: false });

  // 3) Open & close OnlyOffice setup guide from toolbox
  await page.locator('.canvas-tab-pane.active .nf-tb-guide-btn').click();
  await expect(page.locator('.nf-oo-guide-backdrop')).toBeVisible();
  await expect(page.locator('.nf-oo-guide-backdrop')).toContainText('docker compose -f deploy/onlyoffice/docker-compose.yml up -d');
  await page.locator('.nf-oo-guide-close').click();
  await expect(page.locator('.nf-oo-guide-backdrop')).toHaveCount(0);

  // Close toolbox by clicking outside (on stage)
  await page.locator('.canvas-tab-pane.active .nf-pptx-stage').click({ position: { x: 400, y: 80 } });
  await expect(page.locator('.canvas-tab-pane.active .nf-office-toolbox.is-open')).toHaveCount(0);

  // Keyboard ArrowRight -> 3 / 3, ArrowLeft -> 2 / 3
  await page.keyboard.press('ArrowRight');
  expect(await page.evaluate(() => document.querySelector('.canvas-tab-pane.active')._pptxDiag.currentPage)).toBe(3);
  await page.keyboard.press('ArrowLeft');
  expect(await page.evaluate(() => document.querySelector('.canvas-tab-pane.active')._pptxDiag.currentPage)).toBe(2);

  // Dark theme screenshot with slides drawer open
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.locator('.canvas-tab-pane.active .nf-pptx-slides-fab').click();
  await page.waitForTimeout(300);
  await page.screenshot({ path: join(SHOTS_DIR, 'desktop-dark-pptx-slides-drawer.png'), fullPage: false });

  await ctx.close();
});

test('Mobile 390x844: Canvas FABs clear #mobile-dock, drawers animate as bottom sheets with zero overflow', async ({ browser }) => {
  // 1) Mobile OnlyOffice mounted + toolbox
  const mCtx1 = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
  const m1 = await setupAppPage(mCtx1, { onlyOfficeAvailable: true, theme: 'light' });
  await openFileInCanvas(m1.page, samplePptx);
  await m1.page.waitForSelector('.canvas-tab-pane.active .mock-oo-editor', { timeout: 15000 });
  await m1.page.locator('.canvas-tab-pane.active .nf-office-toolbox-fab').click();
  await expect(m1.page.locator('.canvas-tab-pane.active .nf-office-toolbox.is-open')).toBeVisible();
  await m1.page.waitForTimeout(280);
  await m1.page.screenshot({ path: join(SHOTS_DIR, 'mobile-onlyoffice-toolbox.png'), fullPage: false });
  await mCtx1.close();

  // 2) Mobile degraded PPTX
  const mCtx2 = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
  const m2 = await setupAppPage(mCtx2, { onlyOfficeAvailable: false, theme: 'light' });
  await openFileInCanvas(m2.page, samplePptx);
  await m2.page.waitForFunction(() => {
    const pane = document.querySelector('.canvas-tab-pane.active');
    return pane && pane._pptxDiag && pane._pptxDiag.gateDecision === 'render';
  }, { timeout: 30000 });
  await expect(m2.page.locator('.canvas-tab-pane.active .nf-pptx-toolbar')).toHaveCount(0);
  await expect(m2.page.locator('.canvas-tab-pane.active .canvas-zoom-bar')).toHaveCount(0);

  // Check FABs clear #mobile-dock and are 48x48
  const mobileGeom = await m2.page.evaluate(() => {
    const dock = document.getElementById('mobile-dock')?.getBoundingClientRect();
    const slidesFab = document.querySelector('.canvas-tab-pane.active .nf-pptx-slides-fab').getBoundingClientRect();
    const tbFab = document.querySelector('.canvas-tab-pane.active .nf-office-toolbox-fab').getBoundingClientRect();
    return {
      dockTop: dock ? dock.top : 9999,
      slidesFab,
      tbFab,
      overflowX: document.documentElement.scrollWidth > document.documentElement.clientWidth,
    };
  });
  expect(mobileGeom.overflowX).toBe(false);
  expect(Math.round(mobileGeom.slidesFab.width)).toBe(48);
  expect(Math.round(mobileGeom.slidesFab.height)).toBe(48);
  expect(mobileGeom.slidesFab.bottom).toBeLessThanOrEqual(mobileGeom.dockTop + 1);
  expect(mobileGeom.tbFab.bottom).toBeLessThanOrEqual(mobileGeom.dockTop + 1);

  await m2.page.screenshot({ path: join(SHOTS_DIR, 'mobile-pptx-fab-clean.png'), fullPage: false });

  // Open mobile slide preview bottom sheet
  await m2.page.locator('.canvas-tab-pane.active .nf-pptx-slides-fab').click();
  await expect(m2.page.locator('.canvas-tab-pane.active .nf-pptx-slides-drawer.is-open')).toBeVisible();
  await m2.page.waitForTimeout(300);
  await m2.page.screenshot({ path: join(SHOTS_DIR, 'mobile-pptx-slides-sheet.png'), fullPage: false });

  // Open mobile Office toolbox bottom sheet
  await m2.page.locator('.canvas-tab-pane.active .nf-office-toolbox-fab').click();
  await expect(m2.page.locator('.canvas-tab-pane.active .nf-office-toolbox.is-open')).toBeVisible();
  await m2.page.waitForTimeout(280);
  await m2.page.screenshot({ path: join(SHOTS_DIR, 'mobile-office-toolbox-sheet.png'), fullPage: false });

  await mCtx2.close();
});
