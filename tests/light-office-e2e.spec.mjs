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

async function runScenario({ browser, width, height, theme, mobile }) {
  const calls = { openInApp: [], docxSave: [], xlsxSave: [], pptxSave: [] };
  let metaMtime = 1700000000000;

  const s = await createSession(browser, {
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
  await page.evaluate((t) => { document.documentElement.dataset.theme = t; }, theme);

  // Create a full-viewport host pane to mount real fileViewers.js renderFile
  await page.evaluate(() => {
    const host = document.createElement('div');
    host.id = 'e2e-office-host';
    host.style.cssText = 'position:fixed;inset:0;z-index:5000;background:var(--color-bg);display:flex;flex-direction:column;';
    document.body.appendChild(host);
  });

  const tag = `${mobile ? 'mobile-390' : 'desktop'}-${theme}`;

  // ── 1. Word (.docx) ──
  await page.evaluate(async () => {
    const { renderFile } = await import('/js/fileViewers.js');
    const host = document.getElementById('e2e-office-host');
    await renderFile(host, { itemType: 'docx', absPath: 'D:/docs/sample.docx', fileName: '季度产品规划.docx', size: 1024 });
  });
  await page.locator('.word-paper').waitFor({ state: 'visible' });
  assert.ok((await page.locator('.word-paper').innerText()).includes('2026 Q4'), 'docx content rendered');
  assert.equal(await page.locator('.word-format-bar').isVisible(), false, 'format bar hidden initially');
  assert.equal(await page.locator('.word-format-bar .ui-close-btn').count(), 0, 'no top-left X on format bar');

  // Click paper -> format bar appears
  await page.locator('.word-paper').click();
  await page.locator('.word-format-bar').waitFor({ state: 'visible' });
  await page.screenshot({ path: path.join(SHOTS_DIR, `docx-${tag}.png`) });

  // Verify zero horizontal overflow
  const docxOverflow = await page.evaluate(() => {
    const shell = document.querySelector('.office-shell');
    return { docW: document.documentElement.scrollWidth, winW: window.innerWidth, shellScroll: shell.scrollWidth, shellClient: shell.clientWidth };
  });
  assert.ok(docxOverflow.docW <= docxOverflow.winW && docxOverflow.shellScroll <= docxOverflow.shellClient, `docx overflow: ${JSON.stringify(docxOverflow)}`);

  // Save docx
  await page.locator('.word-format-bar [data-action="save"]').click();
  await page.waitForFunction(() => document.querySelector('.office-toast')?.textContent?.includes('已保存'));
  assert.equal(calls.docxSave.length, 1, 'docx save API called');

  // Test Open-With dropdown on Desktop Light
  if (!mobile && theme === 'light') {
    await page.locator('.office-open-wrap .project-open-caret').click();
    const menu = page.locator('.project-open-menu');
    await menu.waitFor({ state: 'visible' });
    const menuBlur = await menu.evaluate((el) => getComputedStyle(el).backdropFilter);
    assert.equal(menuBlur, 'none', 'open-with menu must be solid opaque');
    await page.screenshot({ path: path.join(SHOTS_DIR, 'open-with-menu-light.png') });
    await menu.getByText('WPS 文字').click();
    assert.equal(calls.openInApp.length, 1);
    assert.equal(calls.openInApp[0].app, 'wps-writer');
  }

  // ── 2. PPT (.pptx) ──
  await page.evaluate(async () => {
    const { renderFile } = await import('/js/fileViewers.js');
    const host = document.getElementById('e2e-office-host');
    await renderFile(host, { itemType: 'pptx', absPath: 'D:/docs/deck.pptx', fileName: 'Stand_架构评审.pptx', size: 2048 });
  });
  await page.locator('.ppt-slide-frame').waitFor({ state: 'visible' });
  assert.equal(await page.locator('.ppt-thumbs-drawer .ui-close-btn').count(), 0, 'no top-left X on ppt thumbs drawer');
  assert.ok((await page.locator('.ppt-slide-title').innerText()).includes('轻量级文档体验'), 'slide 1 title rendered');
  assert.ok((await page.locator('.ppt-notes-input').inputValue()).includes('开场强调'), 'slide 1 notes rendered');

  // Verify FAB pill buttons have zero inner rounded edges
  const fabRadii = await page.evaluate(() =>
    Array.from(document.querySelectorAll('#e2e-office-host .ui-pill-group .ui-pill-btn')).map((b) => getComputedStyle(b).borderRadius)
  );
  assert.ok(fabRadii.every((r) => r === '0px'), `FAB inner buttons must have 0px radius: ${JSON.stringify(fabRadii)}`);

  // Switch to Slide 2 via thumbnail
  await page.locator('.ppt-thumb-item').nth(1).click();
  assert.ok((await page.locator('.ppt-slide-title').innerText()).includes('三端一体'), 'switched to slide 2');

  // Edit speaker notes and save
  await page.locator('.ppt-notes-input').fill('第二页备注实测保存');
  await page.locator('.ui-pill-group .ui-pill-btn', { hasText: '保存备注' }).click();
  await page.waitForFunction(() => document.querySelector('.office-toast')?.textContent?.includes('已保存演讲备注'));
  assert.equal(calls.pptxSave.length, 1);
  assert.equal(calls.pptxSave[0].notes['2'], '第二页备注实测保存');

  const pptOverflow = await page.evaluate(() => {
    const shell = document.querySelector('.office-shell');
    return { docW: document.documentElement.scrollWidth, winW: window.innerWidth, shellScroll: shell.scrollWidth, shellClient: shell.clientWidth };
  });
  assert.ok(pptOverflow.docW <= pptOverflow.winW && pptOverflow.shellScroll <= pptOverflow.shellClient, `pptx overflow: ${JSON.stringify(pptOverflow)}`);
  await page.screenshot({ path: path.join(SHOTS_DIR, `pptx-${tag}.png`) });

  // ── 3. Excel (.xlsx) ──
  await page.evaluate(async () => {
    const { renderFile } = await import('/js/fileViewers.js');
    const host = document.getElementById('e2e-office-host');
    await renderFile(host, { itemType: 'xlsx', absPath: 'D:/docs/budget.xlsx', fileName: '2026_Q4_研发预算.xlsx', size: 1536 });
  });
  await page.locator('.excel-table').waitFor({ state: 'visible' });
  assert.ok((await page.locator('.excel-table').innerText()).includes('轻量文档引擎研发'), 'xlsx cell rendered');

  // Switch sheet tab
  await page.locator('.excel-sheet-tab', { hasText: '人力明细' }).click();
  assert.ok((await page.locator('.excel-table').innerText()).includes('林舟'), 'sheet 2 rendered');
  await page.locator('.excel-sheet-tab', { hasText: '预算总览' }).click();

  // Double-click cell B2 and edit
  const cellB2 = page.locator('.excel-table td[data-r="1"][data-c="1"]');
  await cellB2.dblclick();
  const editor = page.locator('.excel-cell-editor');
  await editor.waitFor({ state: 'visible' });
  await editor.fill('轻量文档引擎V2');
  await editor.press('Enter');
  assert.ok((await cellB2.innerText()).includes('轻量文档引擎V2'), 'inline edit committed');

  // Save xlsx
  await page.locator('.ui-pill-group .ui-pill-btn', { hasText: '保存' }).click();
  await page.waitForFunction(() => document.querySelector('.office-toast')?.textContent?.includes('已保存表格修改'));
  assert.equal(calls.xlsxSave.length, 1);

  const xlsxOverflow = await page.evaluate(() => {
    const shell = document.querySelector('.office-shell');
    return { docW: document.documentElement.scrollWidth, winW: window.innerWidth, shellScroll: shell.scrollWidth, shellClient: shell.clientWidth };
  });
  assert.ok(xlsxOverflow.docW <= xlsxOverflow.winW && xlsxOverflow.shellScroll <= xlsxOverflow.shellClient, `xlsx overflow: ${JSON.stringify(xlsxOverflow)}`);
  await page.screenshot({ path: path.join(SHOTS_DIR, `xlsx-${tag}.png`) });

  await s.close();
  console.log(`PASS light-office E2E [${tag}]`);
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
