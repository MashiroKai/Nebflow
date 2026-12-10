// office-blob-csp-load.spec.mjs — Canvas Office (PPTX / DOCX / XLSX) 真实 CSP + 二进制端到端回归测试
//
// 覆盖场景：
//   1. 真实 CSP 头（StaticRoutes.scala：connect-src 'self' blob: ..., script-src 无 unsafe-eval）下
//      通过 /api/nf-ticket + /api/nf-file 路径打开真实生成的 .pptx（多页文字与图形）、
//      .docx（标题/正文/表格）、.xlsx（多列多行数据）；
//   2. 断言 PPTX 真实渲染出幻灯片与切页，绝不出现「此环境无预览能力」或 `Load failed`；
//   3. 断言 DOCX 真实渲染出标题、正文与表格（验证 mammoth.min.js 在无 unsafe-eval CSP 下正常装载）；
//   4. 断言 XLSX 真实渲染出工作表单元格；
//   5. 断言损坏/CFB PPTX 降级页顶部图标/文案在桌面端与手机端均与顶栏胶囊零重叠；
//   6. 可选通过 EVIDENCE_DIR 环境变量输出桌面亮色（PPTX）、桌面暗色（DOCX/XLSX）与手机端（PPTX）实拍截图。
//
// 运行：node tests/office-blob-csp-load.spec.mjs

import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8192);
const BASE = `http://127.0.0.1:${PORT}`;
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || '';

const CSP_HEADER = [
  "default-src 'self'",
  "script-src 'self' 'unsafe-inline' blob: http://127.0.0.1:* http://localhost:*",
  "style-src 'self' 'unsafe-inline' http://127.0.0.1:* http://localhost:*",
  "connect-src 'self' blob: http://127.0.0.1:* http://localhost:*",
  "img-src 'self' data: blob: http://127.0.0.1:* http://localhost:*",
  "font-src 'self' data: http://127.0.0.1:* http://localhost:*",
  "media-src 'self' blob: data: http://127.0.0.1:* http://localhost:*",
  "worker-src 'self' blob:",
  "frame-src 'self' blob: data:",
  "object-src 'none'",
].join('; ') + ';';

// ── Stored ZIP builder (stdlib, zero deps) ──
const crcTable = new Int32Array(256).map((_, n) => {
  let c = n;
  for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  return c;
});
function crc32(buf) {
  let c = -1;
  for (const b of buf) c = crcTable[(c ^ b) & 0xff] ^ (c >>> 8);
  return (c ^ -1) >>> 0;
}
function buildStoredZip(entries) {
  const chunks = [];
  const central = [];
  let offset = 0;
  for (const [name, content] of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const data = Buffer.isBuffer(content) ? content : Buffer.from(content, 'utf8');
    const crc = crc32(data);
    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0); lh.writeUInt16LE(20, 4); lh.writeUInt16LE(0, 6);
    lh.writeUInt16LE(0, 8); lh.writeUInt16LE(0, 10); lh.writeUInt16LE(0, 12);
    lh.writeUInt32LE(crc, 14); lh.writeUInt32LE(data.length, 18); lh.writeUInt32LE(data.length, 22);
    lh.writeUInt16LE(nameBuf.length, 26); lh.writeUInt16LE(0, 28);
    chunks.push(lh, nameBuf, data);
    const ch = Buffer.alloc(46);
    ch.writeUInt32LE(0x02014b50, 0); ch.writeUInt16LE(20, 4); ch.writeUInt16LE(20, 6);
    ch.writeUInt16LE(0, 8); ch.writeUInt16LE(0, 10); ch.writeUInt16LE(0, 12); ch.writeUInt16LE(0, 14);
    ch.writeUInt32LE(crc, 16); ch.writeUInt32LE(data.length, 20); ch.writeUInt32LE(data.length, 24);
    ch.writeUInt16LE(nameBuf.length, 28); ch.writeUInt16LE(0, 30); ch.writeUInt16LE(0, 32);
    ch.writeUInt16LE(0, 34); ch.writeUInt16LE(0, 36); ch.writeUInt32LE(0, 38); ch.writeUInt32LE(offset, 42);
    central.push(Buffer.concat([ch, nameBuf]));
    offset += lh.length + nameBuf.length + data.length;
  }
  const cd = Buffer.concat(central);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0); eocd.writeUInt16LE(0, 4); eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8); eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cd.length, 12); eocd.writeUInt32LE(offset, 16); eocd.writeUInt16LE(0, 20);
  return Buffer.concat([...chunks, cd, eocd]);
}

function buildValidPptx() {
  const ct = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>
  <Override PartName="/ppt/slides/slide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
  <Override PartName="/ppt/slides/slide2.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
  <Override PartName="/ppt/slideLayouts/slideLayout1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/>
  <Override PartName="/ppt/slideMasters/slideMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/>
  <Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>
</Types>`;
  const rels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/>
</Relationships>`;
  const pres = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:presentation xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst>
  <p:sldIdLst><p:sldId id="256" r:id="rId2"/><p:sldId id="257" r:id="rId3"/></p:sldIdLst>
  <p:sldSz cx="9144000" cy="5143500" type="screen16x9"/>
  <p:notesSz cx="6858000" cy="9144000"/>
</p:presentation>`;
  const presRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="slideMasters/slideMaster1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
  <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide2.xml"/>
</Relationships>`;
  const slideRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
</Relationships>`;
  const layoutRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/>
</Relationships>`;
  const masterRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/>
</Relationships>`;
  const theme = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" name="Office Theme">
  <a:themeElements>
    <a:clrScheme name="Office">
      <a:dk1><a:sysClr val="windowText" lastClr="000000"/></a:dk1>
      <a:lt1><a:sysClr val="window" lastClr="FFFFFF"/></a:lt1>
      <a:dk2><a:srgbClr val="1F497D"/></a:dk2>
      <a:lt2><a:srgbClr val="EEECE1"/></a:lt2>
      <a:accent1><a:srgbClr val="4F81BD"/></a:accent1>
      <a:accent2><a:srgbClr val="C0504D"/></a:accent2>
      <a:accent3><a:srgbClr val="9BBB59"/></a:accent3>
      <a:accent4><a:srgbClr val="8064A2"/></a:accent4>
      <a:accent5><a:srgbClr val="4BACC6"/></a:accent5>
      <a:accent6><a:srgbClr val="F79646"/></a:accent6>
      <a:hlink><a:srgbClr val="0000FF"/></a:hlink>
      <a:folHlink><a:srgbClr val="800080"/></a:folHlink>
    </a:clrScheme>
    <a:fontScheme name="Office"><a:majorFont><a:latin typeface="Arial"/></a:majorFont><a:minorFont><a:latin typeface="Arial"/></a:minorFont></a:fontScheme>
    <a:fmtScheme name="Office"><a:fillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:fillStyleLst><a:lnStyleLst><a:ln w="9525"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln></a:lnStyleLst><a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst><a:bgFillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:bgFillStyleLst></a:fmtScheme>
  </a:themeElements>
</a:theme>`;
  const master = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sldMaster xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree></p:cSld>
  <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
  <p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst>
</p:sldMaster>`;
  const layout = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sldLayout xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" type="blank">
  <p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree></p:cSld>
</p:sldLayout>`;
  const makeSlide = (title, body, bgHex) => `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:cSld>
    <p:bg><p:bgPr><a:solidFill><a:srgbClr val="${bgHex}"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>
    <p:spTree>
      <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
      <p:grpSpPr/>
      <p:sp>
        <p:nvSpPr><p:cNvPr id="2" name="Banner"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
        <p:spPr>
          <a:xfrm><a:off x="457200" y="457200"/><a:ext cx="8229600" cy="1143000"/></a:xfrm>
          <a:prstGeom prst="roundRect"><a:avLst/></a:prstGeom>
          <a:solidFill><a:srgbClr val="1E40AF"/></a:solidFill>
        </p:spPr>
        <p:txBody><a:bodyPr/><a:lstStyle/>
          <a:p><a:r><a:rPr lang="en-US" sz="2800" b="1"><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></a:rPr><a:t>${title}</a:t></a:r></a:p>
        </p:txBody>
      </p:sp>
      <p:sp>
        <p:nvSpPr><p:cNvPr id="3" name="Content"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
        <p:spPr>
          <a:xfrm><a:off x="457200" y="1905000"/><a:ext cx="8229600" cy="2286000"/></a:xfrm>
          <a:prstGeom prst="rect"><a:avLst/></a:prstGeom>
          <a:solidFill><a:srgbClr val="E2E8F0"/></a:solidFill>
        </p:spPr>
        <p:txBody><a:bodyPr/><a:lstStyle/>
          <a:p><a:r><a:rPr lang="en-US" sz="1800"><a:solidFill><a:srgbClr val="0F172A"/></a:solidFill></a:rPr><a:t>${body}</a:t></a:r></a:p>
        </p:txBody>
      </p:sp>
    </p:spTree>
  </p:cSld>
</p:sld>`;
  return buildStoredZip([
    ['[Content_Types].xml', ct],
    ['_rels/.rels', rels],
    ['ppt/presentation.xml', pres],
    ['ppt/_rels/presentation.xml.rels', presRels],
    ['ppt/theme/theme1.xml', theme],
    ['ppt/slideMasters/slideMaster1.xml', master],
    ['ppt/slideMasters/_rels/slideMaster1.xml.rels', masterRels],
    ['ppt/slideLayouts/slideLayout1.xml', layout],
    ['ppt/slideLayouts/_rels/slideLayout1.xml.rels', layoutRels],
    ['ppt/slides/slide1.xml', makeSlide('PsCube Phase Report - Slide 1', 'Dual-probe calibration & full-pipeline simulation rendered via direct Blob ArrayBuffer.', 'F8FAFC')],
    ['ppt/slides/slide2.xml', makeSlide('PsCube Phase Report - Slide 2', 'CSP connect-src blob: & zero Load failed verification.', 'F1F5F9')],
    ['ppt/slides/_rels/slide1.xml.rels', slideRels],
    ['ppt/slides/_rels/slide2.xml.rels', slideRels],
  ]);
}

function buildValidDocx() {
  const ct = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>`;
  const rels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>`;
  const doc = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>DOCX CSP Preview Report</w:t></w:r></w:p>
    <w:p><w:r><w:t>Paragraph rendered via mammoth.min.js without unsafe-eval.</w:t></w:r></w:p>
    <w:tbl>
      <w:tr><w:tc><w:p><w:r><w:t>Metric</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Status</w:t></w:r></w:p></w:tc></w:tr>
      <w:tr><w:tc><w:p><w:r><w:t>CSP Script Load</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>PASS</w:t></w:r></w:p></w:tc></w:tr>
    </w:tbl>
  </w:body>
</w:document>`;
  return buildStoredZip([
    ['[Content_Types].xml', ct],
    ['_rels/.rels', rels],
    ['word/document.xml', doc],
  ]);
}

function buildValidXlsx() {
  const ct = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>`;
  const rels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>`;
  const wb = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets><sheet name="Summary" sheetId="1" r:id="rId1"/></sheets>
</workbook>`;
  const wbRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
</Relationships>`;
  const rowXml = (cells, rowIdx) =>
    `<row r="${rowIdx}">${cells.map((v, i) => `<c r="${String.fromCharCode(65 + i)}${rowIdx}" t="inlineStr"><is><t>${v}</t></is></c>`).join('')}</row>`;
  const sheet1 = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>${
    rowXml(['Component', 'Channel', 'LatencyMs'], 1) +
    rowXml(['PPTX', 'DirectBlob', '14'], 2) +
    rowXml(['DOCX', 'ScriptTag', '9'], 3) +
    rowXml(['XLSX', 'DirectBlob', '11'], 4)
  }</sheetData></worksheet>`;
  return buildStoredZip([
    ['[Content_Types].xml', ct],
    ['_rels/.rels', rels],
    ['xl/workbook.xml', wb],
    ['xl/_rels/workbook.xml.rels', wbRels],
    ['xl/worksheets/sheet1.xml', sheet1],
  ]);
}

function buildValidPptxViaPython() {
  try {
    const script = [
      'import io, sys',
      'from pptx import Presentation',
      'from pptx.util import Inches, Pt',
      'from pptx.dml.color import RGBColor',
      'prs = Presentation()',
      'prs.slide_width = Inches(13.333); prs.slide_height = Inches(7.5)',
      'def add_slide(title, body, accent):',
      '  s = prs.slides.add_slide(prs.slide_layouts[6])',
      '  hdr = s.shapes.add_shape(5, Inches(0.6), Inches(0.5), Inches(12.1), Inches(1.2))',
      '  hdr.fill.solid(); hdr.fill.fore_color.rgb = accent; hdr.line.fill.background()',
      '  p = hdr.text_frame.paragraphs[0]; p.text = title',
      '  p.font.size = Pt(28); p.font.bold = True; p.font.color.rgb = RGBColor(255,255,255)',
      '  card = s.shapes.add_shape(1, Inches(0.6), Inches(2.0), Inches(12.1), Inches(4.6))',
      '  card.fill.solid(); card.fill.fore_color.rgb = RGBColor(241,245,249); card.line.color.rgb = RGBColor(203,213,225)',
      '  p2 = card.text_frame.paragraphs[0]; p2.text = body',
      '  p2.font.size = Pt(20); p2.font.color.rgb = RGBColor(15,23,42)',
      'add_slide("PsCube Phase Report - Slide 1", "Dual-probe calibration & full-pipeline simulation rendered via direct Blob ArrayBuffer.", RGBColor(30,64,175))',
      'add_slide("PsCube Phase Report - Slide 2", "CSP connect-src blob: & zero Load failed verification.", RGBColor(15,118,110))',
      'buf = io.BytesIO(); prs.save(buf)',
      'sys.stdout.buffer.write(buf.getvalue())',
    ].join('\n');
    return execFileSync('python3', ['-c', script], { maxBuffer: 10 * 1024 * 1024 });
  } catch {
    return null;
  }
}

const VALID_PPTX = buildValidPptxViaPython() || buildValidPptx();
const VALID_DOCX = buildValidDocx();
const VALID_XLSX = buildValidXlsx();
const CORRUPT_CFB_PPTX = Buffer.concat([Buffer.from([0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1]), Buffer.alloc(128, 0x5A)]);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.png': 'image/png',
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
      let reqPath = 'D:\\stand-data\\uploads\\sample.pptx';
      try { const j = JSON.parse(body); if (j && j.path) reqPath = j.path; } catch {}
      const ticket = 'tk-office-123';
      const q = `path=${encodeURIComponent(reqPath)}&ticket=${ticket}`;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ url: `/api/nf-file?${q}`, ticket, cid: 'cid-' + encodeURIComponent(reqPath) }));
    });
    return;
  }

  if (p === '/api/nf-office') {
    res.writeHead(501, { 'Content-Type': 'text/plain', 'X-Nf-Reason': 'converter-absent' });
    res.end('converter-absent');
    return;
  }

  if (p === '/api/nf-file') {
    const reqPath = (url.searchParams.get('path') || '').toLowerCase();
    let buf = VALID_PPTX;
    let ct = 'application/vnd.openxmlformats-officedocument.presentationml.presentation';
    if (reqPath.includes('corrupt-cfb')) {
      buf = CORRUPT_CFB_PPTX;
    } else if (reqPath.endsWith('.docx')) {
      buf = VALID_DOCX;
      ct = 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
    } else if (reqPath.endsWith('.xlsx')) {
      buf = VALID_XLSX;
      ct = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';
    }
    res.writeHead(200, {
      'Content-Type': ct,
      'Content-Length': buf.length,
      'Cache-Control': 'private, max-age=300',
    });
    res.end(buf);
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
    try {
      localStorage.setItem('nebflow_token', 't');
      localStorage.setItem('neblink_token', 't');
      localStorage.setItem('stand_token', 't');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('neblink_locale', 'zh-CN');
      localStorage.setItem('nebflow_theme', th);
      localStorage.setItem('stand_theme', th);
    } catch {}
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
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'Office Preview Test', updatedAt: Date.now() }],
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

async function openInCanvas(page, itemType, absPath, fileName) {
  await page.evaluate(async ({ it, p, fn }) => {
    const canvas = await import('/js/canvas.js');
    const { renderFile } = await import('/js/fileViewers.js');
    const entry = canvas.openTab('file:' + p, fn, { type: it, absPath: p });
    await renderFile(entry.paneEl, { itemType: it, absPath: p, fileName: fn, content: '' });
  }, { it: itemType, p: absPath, fn: fileName });
}

const browser = await chromium.launch();
try {
  // 1. 桌面亮色 1440x900：PPTX 真实 CSP 渲染 + 切页 + 降级页顶栏零重叠
  {
    const { ctx, page, pageErrors, consoleErrors } = await openAppPage(browser, {
      viewport: { width: 1440, height: 900 },
      theme: 'light',
    });
    const pptxPath = 'D:\\stand-data\\uploads\\d7c3cb54\\PsCube_阶段汇报_v2双探头定型与全流程仿真__20261210.pptx';
    await openInCanvas(page, 'pptx', pptxPath, 'PsCube_阶段汇报_v2双探头定型与全流程仿真__20261210.pptx');
    await page.waitForFunction(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      return pane && pane._pptxDiag && pane._pptxDiag.gateDecision !== 'pending';
    }, undefined, { timeout: 25000 });

    const pptxInfo = await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      const frame = pane && pane.querySelector('iframe[sandbox=""]');
      const text = pane ? pane.textContent || '' : '';
      return {
        gate: pane?._pptxDiag?.gateDecision || '',
        reason: pane?._pptxDiag?.reason || '',
        text,
        hasFrame: !!frame,
        slideCount: frame ? (frame.srcdoc.match(/class="slidebox"/g) || []).length : 0,
        hasSlide1Text: frame ? frame.srcdoc.includes('PsCube Phase Report - Slide 1') : false,
        hasSlide2Text: frame ? frame.srcdoc.includes('PsCube Phase Report - Slide 2') : false,
        srcdocSnippet: frame ? frame.srcdoc.slice(0, 2500) : '',
      };
    });
    assert('1a 桌面亮色真实 CSP 下 PPTX 渲染成功（非 Load failed / 此环境无预览能力）',
      pptxInfo.gate === 'render' && pptxInfo.hasFrame && !pptxInfo.text.includes('此环境无预览能力') && !pptxInfo.text.includes('Load failed'),
      JSON.stringify({ gate: pptxInfo.gate, reason: pptxInfo.reason, slideCount: pptxInfo.slideCount }));
    assert('1b PPTX 渲染出多页幻灯片及真实内容',
      pptxInfo.slideCount === 2 && pptxInfo.hasSlide1Text && pptxInfo.hasSlide2Text,
      JSON.stringify({ slideCount: pptxInfo.slideCount, s1: pptxInfo.hasSlide1Text, s2: pptxInfo.hasSlide2Text, snippet: pptxInfo.srcdocSnippet }));

    if (EVIDENCE_DIR) {
      mkdirSync(EVIDENCE_DIR, { recursive: true });
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-pptx-1440x900.png') });
    }

    // 损坏/CFB PPTX 降级页顶部不与顶栏胶囊重叠
    await openInCanvas(page, 'pptx', 'D:\\stand-data\\uploads\\corrupt-cfb.pptx', 'corrupt-cfb.pptx');
    await page.waitForSelector('.canvas-tab-pane.active a.nf-pptx-download', { timeout: 15000 });
    const fallbackGeom = await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      const svg = pane.querySelector('svg');
      const hdr = document.querySelector('.canvas-header');
      const sr = svg.getBoundingClientRect();
      const hr = hdr ? hdr.getBoundingClientRect() : { bottom: 46 };
      return { svgTop: Math.round(sr.top), hdrBottom: Math.round(hr.bottom) };
    });
    assert('1c 桌面端 PPTX 降级页顶部图标与顶栏胶囊零重叠',
      fallbackGeom.svgTop >= fallbackGeom.hdrBottom,
      JSON.stringify(fallbackGeom));
    if (EVIDENCE_DIR) {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-fallback-1440x900.png') });
    }

    assert('1d 桌面亮色零 pageerror / console.error', pageErrors.length === 0 && consoleErrors.length === 0, JSON.stringify({ pageErrors, consoleErrors }));
    await ctx.close();
  }

  // 2. 桌面暗色 1440x900：DOCX + XLSX 真实 CSP 渲染
  {
    const { ctx, page, pageErrors, consoleErrors } = await openAppPage(browser, {
      viewport: { width: 1440, height: 900 },
      theme: 'dark',
    });

    await openInCanvas(page, 'docx', 'D:\\stand-data\\uploads\\report.docx', 'report.docx');
    let docxTimedOut = false;
    try {
      await page.waitForFunction(() => {
        const t = document.querySelector('.canvas-tab-pane.active')?.textContent || '';
        return t.includes('DOCX CSP Preview Report');
      }, undefined, { timeout: 10000 });
    } catch { docxTimedOut = true; }
    const docxInfo = await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      const t = pane?.textContent || '';
      const hasTable = !!pane?.querySelector('table td');
      return { ok: t.includes('DOCX CSP Preview Report') && t.includes('without unsafe-eval') && hasTable, text: t.slice(0, 200) };
    });
    assert('2a 桌面暗色真实 CSP 下 DOCX 渲染出标题、正文与表格', !docxTimedOut && docxInfo.ok, docxInfo.text);
    if (EVIDENCE_DIR) {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-docx-1440x900.png') });
    }

    await openInCanvas(page, 'xlsx', 'D:\\stand-data\\uploads\\metrics.xlsx', 'metrics.xlsx');
    await page.waitForSelector('.canvas-tab-pane.active .canvas-xlsx-viewer table', { timeout: 15000 });
    const xlsxOk = await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      const t = pane?.textContent || '';
      return t.includes('Component') && t.includes('DirectBlob') && t.includes('ScriptTag');
    });
    assert('2b 桌面暗色真实 CSP 下 XLSX 渲染出工作表单元格', xlsxOk);
    if (EVIDENCE_DIR) {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-xlsx-1440x900.png') });
    }

    assert('2c 桌面暗色零 pageerror / console.error', pageErrors.length === 0 && consoleErrors.length === 0, JSON.stringify({ pageErrors, consoleErrors }));
    await ctx.close();
  }

  // 3. 手机端 390x844：PPTX 真实渲染 + 降级页顶部让位
  {
    const { ctx, page, pageErrors, consoleErrors } = await openAppPage(browser, {
      viewport: { width: 390, height: 844 },
      theme: 'light',
      mobile: true,
    });
    await openInCanvas(page, 'pptx', 'D:\\stand-data\\uploads\\mobile.pptx', 'PsCube_阶段汇报.pptx');
    await page.waitForFunction(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      return pane && pane._pptxDiag && pane._pptxDiag.gateDecision === 'render';
    }, undefined, { timeout: 25000 });
    if (EVIDENCE_DIR) {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-pptx-390x844.png') });
    }

    await openInCanvas(page, 'pptx', 'D:\\stand-data\\uploads\\corrupt-cfb.pptx', 'corrupt-cfb.pptx');
    await page.waitForSelector('.canvas-tab-pane.active a.nf-pptx-download', { timeout: 15000 });
    const mFallback = await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      const svg = pane.querySelector('svg');
      const pt = parseFloat(getComputedStyle(pane).paddingTop);
      return { pt, svgTop: Math.round(svg.getBoundingClientRect().top) };
    });
    assert('3a 手机端 PPTX 正常渲染且零报错', pageErrors.length === 0 && consoleErrors.length === 0, JSON.stringify({ pageErrors, consoleErrors }));
    assert('3b 手机端 PPTX 降级页顶部图标让位 >= 72px', mFallback.pt >= 72 && mFallback.svgTop >= 72, JSON.stringify(mFallback));
    if (EVIDENCE_DIR) {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-fallback-390x844.png') });
    }
    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(`\noffice-blob-csp-load: ${pass} PASS / ${fail} FAIL`);
process.exit(fail === 0 ? 0 : 1);
