import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const SHOTS_DIR = 'D:/stand/stand/.stand/tmp/task-light-office-20261211/evidence';
fs.mkdirSync(SHOTS_DIR, { recursive: true });

// ── Minimal Valid ZIP Builder (for real .docx / .xlsx / .pptx fixtures) ──────
const CRC_TABLE = new Uint32Array(256);
for (let i = 0; i < 256; i++) {
  let c = i;
  for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  CRC_TABLE[i] = c >>> 0;
}
function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}
function buildZip(entries) {
  const locals = [];
  const centrals = [];
  let offset = 0;
  for (const [name, content] of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const raw = Buffer.isBuffer(content) ? content : Buffer.from(content, 'utf8');
    const comp = zlib.deflateRawSync(raw);
    const crc = crc32(raw);

    const lh = Buffer.alloc(30 + nameBuf.length);
    lh.writeUInt32LE(0x04034b50, 0);
    lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(0, 6);
    lh.writeUInt16LE(8, 8);
    lh.writeUInt32LE(crc, 14);
    lh.writeUInt32LE(comp.length, 18);
    lh.writeUInt32LE(raw.length, 22);
    lh.writeUInt16LE(nameBuf.length, 26);
    nameBuf.copy(lh, 30);

    locals.push(lh, comp);

    const ch = Buffer.alloc(46 + nameBuf.length);
    ch.writeUInt32LE(0x02014b50, 0);
    ch.writeUInt16LE(20, 4);
    ch.writeUInt16LE(20, 6);
    ch.writeUInt16LE(8, 10);
    ch.writeUInt32LE(crc, 16);
    ch.writeUInt32LE(comp.length, 20);
    ch.writeUInt32LE(raw.length, 24);
    ch.writeUInt16LE(nameBuf.length, 28);
    ch.writeUInt32LE(offset, 42);
    nameBuf.copy(ch, 46);
    centrals.push(ch);

    offset += lh.length + comp.length;
  }
  const cdBuf = Buffer.concat(centrals);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, cdBuf, eocd]);
}

const DOCX_BYTES = buildZip([
  [
    '[Content_Types].xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'
  ],
  [
    '_rels/.rels',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
  ],
  [
    'word/document.xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>2026 Q4 轻量化文档协作方案</w:t></w:r></w:p><w:p><w:r><w:t>Stand 轻量文档视图专注于即时打开、清爽排版与原位微调。</w:t></w:r></w:p><w:sectPr/></w:body></w:document>'
  ]
]);

const XLSX_BYTES = buildZip([
  [
    '[Content_Types].xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>'
  ],
  [
    '_rels/.rels',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>'
  ],
  [
    'xl/workbook.xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="预算总览" sheetId="1" r:id="rId1"/><sheet name="人力明细" sheetId="2" r:id="rId2"/></sheets></workbook>'
  ],
  [
    'xl/_rels/workbook.xml.rels',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/></Relationships>'
  ],
  [
    'xl/worksheets/sheet1.xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>编号</t></is></c><c r="B1" t="inlineStr"><is><t>项目模块</t></is></c><c r="C1" t="inlineStr"><is><t>预算</t></is></c></row><row r="2"><c r="A2" t="inlineStr"><is><t>PRJ-01</t></is></c><c r="B2" t="inlineStr"><is><t>轻量文档引擎研发</t></is></c><c r="C2"><v>48000</v></c></row></sheetData></worksheet>'
  ],
  [
    'xl/worksheets/sheet2.xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>成员</t></is></c><c r="B1" t="inlineStr"><is><t>角色</t></is></c></row><row r="2"><c r="A2" t="inlineStr"><is><t>林舟</t></is></c><c r="B2" t="inlineStr"><is><t>前端架构</t></is></c></row></sheetData></worksheet>'
  ]
]);

const PPTX_BYTES = buildZip([
  [
    '[Content_Types].xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/><Override PartName="/ppt/slides/slide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/><Override PartName="/ppt/slides/slide2.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/><Override PartName="/ppt/notesSlides/notesSlide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"/></Types>'
  ],
  [
    '_rels/.rels',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/></Relationships>'
  ],
  [
    'ppt/presentation.xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><p:sldIdLst><p:sldId id="256" r:id="rId1"/><p:sldId id="257" r:id="rId2"/></p:sldIdLst></p:presentation>'
  ],
  [
    'ppt/_rels/presentation.xml.rels',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide2.xml"/></Relationships>'
  ],
  [
    'ppt/slides/slide1.xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><p:cSld><p:spTree><p:sp><p:nvSpPr><p:cNvPr id="2" name="Title"/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>轻量级文档体验：快、净、可移交</a:t></a:r></a:p></p:txBody></p:sp><p:sp><p:nvSpPr><p:cNvPr id="3" name="Body"/><p:nvPr><p:ph type="body"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>零容器冷启动，原生融入 Stand 毛玻璃设计</a:t></a:r></a:p><a:p><a:r><a:t>支持右上角一键移交本地 PowerPoint / WPS</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>'
  ],
  [
    'ppt/slides/_rels/slide1.xml.rels',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide1.xml"/></Relationships>'
  ],
  [
    'ppt/slides/slide2.xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><p:cSld><p:spTree><p:sp><p:nvSpPr><p:cNvPr id="2" name="Title"/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>三端一体的轻量查看与写回能力</a:t></a:r></a:p></p:txBody></p:sp><p:sp><p:nvSpPr><p:cNvPr id="3" name="Body"/><p:nvPr><p:ph type="body"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>Word / Excel / PPTX 全格式就地微调</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>'
  ],
  [
    'ppt/notesSlides/notesSlide1.xml',
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><p:cSld><p:spTree><p:sp><p:nvSpPr><p:cNvPr id="2" name="Notes"/><p:nvPr><p:ph type="body"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>开场强调轻量自研与本地专业软件的互补关系。</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:notes>'
  ]
]);

async function openInRealCanvas(page, detail, mobile) {
  await page.evaluate(async (d) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: d }));
    if (document.body.classList.contains('mobile-layer')) {
      const { dockTo } = await import('/js/mobile/navController.js');
      dockTo('canvas');
    }
  }, detail);
}

function rectsOverlap(a, b) {
  if (!a || !b || a.width === 0 || b.width === 0 || a.height === 0 || b.height === 0) return false;
  return !(a.right <= b.left || b.right <= a.left || a.bottom <= b.top || b.bottom <= a.top);
}

async function assertNoCanvasCollision(page, mobile) {
  const report = await page.evaluate((isMobile) => {
    const rectOf = (sel) => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const st = getComputedStyle(el);
      if (st.display === 'none' || st.visibility === 'hidden') return null;
      const r = el.getBoundingClientRect();
      return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height };
    };
    const paneSel = isMobile ? '.mf-cv-host > .canvas-tab-pane.active' : '#canvas-content > .canvas-tab-pane.active';
    const pane = document.querySelector(paneSel);
    const fabRow = rectOf(`${paneSel} .nf-office-fab-row`);
    const fabRowRight = rectOf(`${paneSel} .nf-office-fab-row-right`);
    const askFab = rectOf(isMobile ? '.mf-cv-page .ask-fab, .ask-fab' : '#canvas-panel .ask-fab');
    const mfDots = isMobile ? rectOf('.mf-dots') : null;
    const header = rectOf(isMobile ? '.mf-cv-toolbar' : '#canvas-header');
    const fmtBar = rectOf(`${paneSel} .word-format-bar`);
    const toast = rectOf(`${paneSel} .office-toast`);
    const dupTopbar = document.querySelectorAll(`${paneSel} .office-topbar, ${paneSel} .office-title-pill`).length;
    const leftCount = document.querySelectorAll(`${paneSel} .nf-office-pill-left > button`).length;
    const rightCount = document.querySelectorAll(`${paneSel} .nf-office-pill-right > button`).length;
    return {
      hasPane: !!pane,
      dupTopbar,
      fabRow,
      fabRowRight,
      leftCount,
      rightCount,
      askFab,
      mfDots,
      header,
      fmtBar,
      toast,
      docW: document.documentElement.scrollWidth,
      winW: window.innerWidth
    };
  }, mobile);

  assert.ok(report.hasPane, 'active Canvas pane must exist');
  assert.equal(report.dupTopbar, 0, 'must NOT render duplicate .office-topbar or .office-title-pill inside Canvas');
  assert.ok(report.leftCount >= 1 && report.rightCount >= 1, `both bottom corners must have buttons: left=${report.leftCount}, right=${report.rightCount}`);
  if (mobile) {
    assert.ok(report.leftCount <= 2 && report.rightCount <= 2, `mobile corner limit <= 2 per side violated: left=${report.leftCount}, right=${report.rightCount}`);
  }
  assert.ok(report.docW <= report.winW, `horizontal overflow: docW=${report.docW} > winW=${report.winW}`);
  assert.ok(!rectsOverlap(report.fabRow, report.fabRowRight), 'left and right corner rows overlap');
  assert.ok(!rectsOverlap(report.fabRow, report.askFab), `nf-office-fab-row overlaps ask-fab`);
  assert.ok(!rectsOverlap(report.fabRowRight, report.askFab), `nf-office-fab-row-right overlaps ask-fab`);
  assert.ok(!rectsOverlap(report.fabRow, report.mfDots), `nf-office-fab-row overlaps mf-dots`);
  assert.ok(!rectsOverlap(report.fabRowRight, report.mfDots), `nf-office-fab-row-right overlaps mf-dots`);
  assert.ok(!rectsOverlap(report.header, report.fmtBar), `canvas-header overlaps word-format-bar`);
  assert.ok(!rectsOverlap(report.toast, report.fmtBar), `toast overlaps word-format-bar`);
  assert.ok(!rectsOverlap(report.toast, report.fabRow), `toast overlaps fabRow`);
  assert.ok(!rectsOverlap(report.toast, report.fabRowRight), `toast overlaps fabRowRight`);
}

async function runScenario({ browser, width, height, theme, mobile }) {
  const calls = { openInApp: [], docxSave: [], xlsxSave: [], pptxSave: [] };
  let metaMtime = 1700000000000;

  const context = await browser.newContext({
    viewport: { width, height },
    colorScheme: theme,
    hasTouch: mobile
  });
  const s = await createSession({ newPage: () => context.newPage() }, {
    width,
    height,
    colorScheme: theme,
    baseURL: 'https://stand.test/',
    apiStubs: {
      '/api/canvas-writer': { body: { role: 'writer', epoch: 1 } },
      '/api/canvas-tabs': { body: { v: 2, tabs: [] } },
      '/api/nf-ticket': { body: { tickets: { 'D:/docs/sample.docx': 't-docx', 'D:/docs/budget.xlsx': 't-xlsx', 'D:/docs/deck.pptx': 't-pptx' } } }
    }
  });

  const { page } = s;

  await page.route('**/api/nf-file*', async (route) => {
    const u = new URL(route.request().url());
    const p = u.searchParams.get('path') || '';
    if (p.endsWith('.docx')) {
      await route.fulfill({ status: 200, contentType: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document', body: DOCX_BYTES });
    } else if (p.endsWith('.xlsx')) {
      await route.fulfill({ status: 200, contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', body: XLSX_BYTES });
    } else {
      await route.fulfill({ status: 200, contentType: 'application/vnd.openxmlformats-officedocument.presentationml.presentation', body: PPTX_BYTES });
    }
  });

  await page.route('**/api/office-open-apps*', async (route) => {
    const u = new URL(route.request().url());
    const ext = u.searchParams.get('ext') || 'docx';
    const map = {
      docx: [
        { id: 'ms-word', label: 'Microsoft Word', icon: null },
        { id: 'wps-writer', label: 'WPS 文字', icon: null },
        { id: 'system', label: '系统默认应用', icon: null }
      ],
      pptx: [
        { id: 'ms-ppt', label: 'Microsoft PowerPoint', icon: null },
        { id: 'wps-pres', label: 'WPS 演示', icon: null },
        { id: 'system', label: '系统默认应用', icon: null }
      ],
      xlsx: [
        { id: 'ms-excel', label: 'Microsoft Excel', icon: null },
        { id: 'wps-et', label: 'WPS 表格', icon: null },
        { id: 'system', label: '系统默认应用', icon: null }
      ]
    };
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ext, apps: map[ext] || map.docx }) });
  });

  await page.route('**/api/office/open-in-app', async (route) => {
    const body = JSON.parse(route.request().postData() || '{}');
    calls.openInApp.push(body);
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ opened: true, label: body.app, id: body.app }) });
  });

  await page.route('**/api/office/meta*', async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ path: 'D:/docs/sample.docx', mtimeMs: metaMtime, size: 1024 }) });
  });

  await page.route('**/api/office/docx/save', async (route) => {
    const body = JSON.parse(route.request().postData() || '{}');
    calls.docxSave.push(body);
    metaMtime += 1000;
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ saved: true, mtimeMs: metaMtime }) });
  });

  await page.route('**/api/office/xlsx/save', async (route) => {
    const body = JSON.parse(route.request().postData() || '{}');
    calls.xlsxSave.push(body);
    metaMtime += 1000;
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ saved: true, mtimeMs: metaMtime }) });
  });

  await page.route('**/api/office/pptx/save-notes', async (route) => {
    const body = JSON.parse(route.request().postData() || '{}');
    calls.pptxSave.push(body);
    metaMtime += 1000;
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ saved: true, mtimeMs: metaMtime }) });
  });

  await s.boot();
  if (mobile) {
    await page.waitForSelector('body.mobile-layer');
  }
  await page.evaluate((t) => { document.documentElement.dataset.theme = t; }, theme);

  const tag = `${mobile ? 'mobile-390' : 'desktop'}-${theme}`;
  const paneSel = mobile ? '.mf-cv-host > .canvas-tab-pane.active' : '#canvas-content > .canvas-tab-pane.active';

  // ── 1. Word (.docx) inside real Canvas ──
  await openInRealCanvas(page, {
    id: 'file:D:/docs/sample.docx',
    itemType: 'docx',
    title: '季度产品规划.docx',
    absPath: 'D:/docs/sample.docx',
    pinned: true
  }, mobile);
  await page.locator(`${paneSel} .word-paper`).waitFor({ state: 'visible' });
  await page.waitForTimeout(250);
  assert.ok((await page.locator(`${paneSel} .word-paper`).innerText()).includes('2026 Q4'), 'docx content rendered in real Canvas');
  assert.equal(await page.locator(`${paneSel} .word-format-bar`).isVisible(), false, 'format bar hidden initially');
  assert.equal(await page.locator(`${paneSel} .word-format-bar .ui-close-btn`).count(), 0, 'no top-left X on format bar');

  if (!mobile) {
    const headTitle = await page.locator('#canvas-title-name').innerText();
    assert.ok(headTitle.includes('季度产品规划'), `real Canvas header must show filename, got: ${headTitle}`);
  }

  // Click paper -> format bar appears + edit -> Canvas header dirty dot + sapphire save icon
  await page.locator(`${paneSel} .word-paper`).click();
  await page.locator(`${paneSel} .word-format-bar`).waitFor({ state: 'visible' });
  await page.locator(`${paneSel} .word-paper`).type(' ');
  assert.equal(await page.locator(`${paneSel} .nf-office-pill-group .ui-pill-btn-primary`).count(), 1, 'save icon turns sapphire primary when dirty');
  await assertNoCanvasCollision(page, mobile);
  await page.screenshot({ path: path.join(SHOTS_DIR, `docx-${tag}.png`) });

  // Save docx via Canvas corner pill icon
  await page.locator(`${paneSel} .nf-office-pill-group button[title="保存修改"]`).click();
  await page.waitForFunction((sel) => document.querySelector(`${sel} .office-toast`)?.textContent?.includes('已保存'), paneSel);
  assert.equal(calls.docxSave.length, 1, 'docx save API called');

  // Test Open-With dropdown inside real Canvas on Desktop Light
  if (!mobile && theme === 'light') {
    await page.locator(`${paneSel} .nf-office-fab-row .project-open-caret`).click();
    const menu = page.locator('.project-open-menu');
    await menu.waitFor({ state: 'visible' });
    const menuBlur = await menu.evaluate((el) => getComputedStyle(el).backdropFilter);
    assert.equal(menuBlur, 'none', 'open-with menu must be solid opaque');
    await page.screenshot({ path: path.join(SHOTS_DIR, 'open-with-menu-light.png') });
    await menu.getByText('WPS 文字').click();
    assert.equal(calls.openInApp.length, 1);
    assert.equal(calls.openInApp[0].app, 'wps-writer');
  }

  // ── 2. PPT (.pptx) inside real Canvas ──
  await openInRealCanvas(page, {
    id: 'file:D:/docs/deck.pptx',
    itemType: 'pptx',
    title: 'Stand_架构评审.pptx',
    absPath: 'D:/docs/deck.pptx',
    pinned: true
  }, mobile);
  await page.locator(`${paneSel} .ppt-slide-frame`).waitFor({ state: 'visible' });
  await page.waitForTimeout(250);
  assert.equal(await page.locator(`${paneSel} .ppt-thumbs-drawer .ui-close-btn`).count(), 0, 'no top-left X on ppt thumbs drawer');
  assert.ok((await page.locator(`${paneSel} .ppt-slide-title`).innerText()).includes('轻量级文档体验'), 'slide 1 title rendered');
  assert.ok((await page.locator(`${paneSel} .ppt-notes-input`).inputValue()).includes('开场强调'), 'slide 1 notes rendered');

  // Switch to Slide 2 via thumbnail
  await page.locator(`${paneSel} .ppt-thumb-item`).nth(1).click();
  assert.ok((await page.locator(`${paneSel} .ppt-slide-title`).innerText()).includes('三端一体'), 'switched to slide 2');

  // Edit speaker notes and save via Canvas corner pill icon
  await page.locator(`${paneSel} .ppt-notes-input`).fill('第二页备注实测保存');
  await page.locator(`${paneSel} .nf-office-pill-group button[title="保存演讲备注"]`).click();
  await page.waitForFunction((sel) => document.querySelector(`${sel} .office-toast`)?.textContent?.includes('已保存演讲备注'), paneSel);
  assert.equal(calls.pptxSave.length, 1);
  assert.equal(calls.pptxSave[0].notes['2'], '第二页备注实测保存');

  await assertNoCanvasCollision(page, mobile);
  await page.screenshot({ path: path.join(SHOTS_DIR, `pptx-${tag}.png`) });

  // ── 3. Excel (.xlsx) inside real Canvas ──
  await openInRealCanvas(page, {
    id: 'file:D:/docs/budget.xlsx',
    itemType: 'xlsx',
    title: '2026_Q4_研发预算.xlsx',
    absPath: 'D:/docs/budget.xlsx',
    pinned: true
  }, mobile);
  await page.locator(`${paneSel} .excel-table`).waitFor({ state: 'visible' });
  await page.waitForTimeout(250);
  assert.ok((await page.locator(`${paneSel} .excel-table`).innerText()).includes('轻量文档引擎研发'), 'xlsx cell rendered');

  // Switch sheet tab
  await page.locator(`${paneSel} .excel-sheet-tab`, { hasText: '人力明细' }).click();
  assert.ok((await page.locator(`${paneSel} .excel-table`).innerText()).includes('林舟'), 'sheet 2 rendered');
  await page.locator(`${paneSel} .excel-sheet-tab`, { hasText: '预算总览' }).click();

  // Double-click cell B2 and edit
  const cellB2 = page.locator(`${paneSel} .excel-table td[data-r="1"][data-c="1"]`);
  await cellB2.dblclick();
  const editor = page.locator(`${paneSel} .excel-cell-editor`);
  await editor.waitFor({ state: 'visible' });
  await editor.fill('轻量文档引擎V2');
  await editor.press('Enter');
  assert.ok((await cellB2.innerText()).includes('轻量文档引擎V2'), 'inline edit committed');

  // Save xlsx via Canvas corner pill icon
  await page.locator(`${paneSel} .nf-office-pill-group button[title="保存表格修改"]`).click();
  await page.waitForFunction((sel) => document.querySelector(`${sel} .office-toast`)?.textContent?.includes('已保存表格修改'), paneSel);
  assert.equal(calls.xlsxSave.length, 1);

  await assertNoCanvasCollision(page, mobile);
  await page.screenshot({ path: path.join(SHOTS_DIR, `xlsx-${tag}.png`) });

  await s.close();
  await context.close();
  console.log(`PASS light-office real-Canvas E2E [${tag}]`);
}

const { mod } = loadPlaywright();
const browser = await mod.chromium.launch({ headless: true });
try {
  await runScenario({ browser, width: 1280, height: 844, theme: 'light', mobile: false });
  await runScenario({ browser, width: 1280, height: 844, theme: 'dark', mobile: false });
  await runScenario({ browser, width: 390, height: 844, theme: 'light', mobile: true });
} finally {
  await browser.close();
}
