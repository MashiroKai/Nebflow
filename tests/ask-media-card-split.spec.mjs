// ask-media-card-split.spec.mjs — Ask 叠卡「点标题选中 / 点缩略图查看大图 / 键盘选择 / 读屏聚焦」实测
// 覆盖：手机 390 与桌面 1280（深浅色）同款验证，含三处收敛（无提示字+无放大镜角标、无「点选此项」、不做滑层）。
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import crypto from 'node:crypto';
import { chromium } from 'playwright';

const ROOT = process.cwd();
const WEB_ROOT = path.join(ROOT, 'src', 'main', 'resources', 'web');
const SHOT_DIR = process.env.ASK_MEDIA_SHOT_DIR || '';
const SHOT_TS = process.env.ASK_MEDIA_SHOT_TS || (() => {
  const d = new Date();
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}_${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`;
})();

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json',
};

function makePng(w, h, [r, g, b]) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 2;
  const row = Buffer.alloc(1 + w * 3);
  for (let x = 0; x < w; x++) { row[1 + x * 3] = r; row[2 + x * 3] = g; row[3 + x * 3] = b; }
  const raw = Buffer.concat(Array.from({ length: h }, () => row));
  const crc = (buf) => {
    let c = -1;
    for (let i = 0; i < buf.length; i++) {
      c ^= buf[i];
      for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (c & 1 ? 0xedb88320 : 0);
    }
    return (c ^ -1) >>> 0;
  };
  const chunk = (t, d) => {
    const l = Buffer.alloc(4); l.writeUInt32BE(d.length, 0);
    const body = Buffer.concat([Buffer.from(t), d]);
    const cb = Buffer.alloc(4); cb.writeUInt32BE(crc(body), 0);
    return Buffer.concat([l, body, cb]);
  };
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', ihdr),
    chunk('IDAT', zlib.deflateSync(raw)),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

function shaCid(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex').slice(0, 16);
}

const files = new Map([
  ['/tmp/ask-a1.png', makePng(480, 320, [52, 168, 128])],
  ['/tmp/ask-a2.png', makePng(360, 480, [48, 118, 210])],
  ['/tmp/ask-a3.png', makePng(400, 300, [215, 130, 55])],
  ['/tmp/ask-b1.png', makePng(420, 280, [145, 95, 195])],
]);
const tickets = new Map();
const cidToPath = new Map();
let tSeq = 0;

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  const p = u.pathname;
  if (p === '/host.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(`<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
      <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
      <link rel="stylesheet" href="/css/base.css">
      <link rel="stylesheet" href="/css/design-system.css">
      <link rel="stylesheet" href="/css/chat.css">
      <link rel="stylesheet" href="/css/lightbox.css">
      <link rel="stylesheet" href="/css/mobileLayer.css">
    </head><body style="margin:0;background:var(--color-bg,#f6f7f9);">
      <div id="app" style="height:100vh;display:flex;flex-direction:column;">
        <div id="messages" class="messages" style="flex:1;overflow:auto;padding:16px;"></div>
      </div>
    </body></html>`);
    return;
  }
  if (p === '/api/nf-ticket' && req.method === 'POST') {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      const parsed = JSON.parse(body || '{}');
      const paths = Array.isArray(parsed.paths) ? parsed.paths : [];
      const out = {};
      for (const fp of paths) {
        const buf = files.get(fp);
        if (!buf) continue;
        const tok = `tok-${++tSeq}`;
        tickets.set(tok, fp);
        const cid = shaCid(buf);
        cidToPath.set(cid, fp);
        out[fp] = { t: tok, exp: Date.now() + 1800000, size: buf.length, cid };
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ tickets: out }));
    });
    return;
  }
  if (p === '/api/nf-file' || p.startsWith('/api/nf-obj/')) {
    const tok = u.searchParams.get('ticket') || '';
    const objMatch = p.match(/^\/api\/nf-obj\/([^/]+)/);
    const objCid = objMatch ? decodeURIComponent(objMatch[1]) : '';
    const fp = tickets.get(tok) || u.searchParams.get('path') || (objCid ? cidToPath.get(objCid) : '') || '';
    const buf = files.get(fp);
    if (!buf) { res.writeHead(404); res.end(); return; }
    res.writeHead(200, { 'Content-Type': 'image/png', 'Content-Length': buf.length });
    res.end(buf);
    return;
  }
  const rel = p === '/' ? 'index.html' : p.replace(/^\/+/, '');
  const full = path.join(WEB_ROOT, rel);
  if (!full.startsWith(WEB_ROOT) || !fs.existsSync(full) || fs.statSync(full).isDirectory()) {
    res.writeHead(404); res.end(); return;
  }
  res.writeHead(200, { 'Content-Type': MIME[path.extname(full)] || 'application/octet-stream' });
  fs.createReadStream(full).pipe(res);
});

async function setupAsk(page, { mobile, theme }) {
  await page.evaluate(async ({ mob, th }) => {
    if (mob) document.body.classList.add('mobile-layer');
    document.documentElement.setAttribute('data-theme', th);
    if (th === 'dark') document.body.style.background = '#111317';

    const { initLightbox } = await import('/js/lightbox.js');
    const { showOptions } = await import('/js/chat.js');
    initLightbox();

    const msgs = document.getElementById('messages');
    msgs.innerHTML = '';
    window.__pickedAnswer = null;
    showOptions(msgs, [{
      question: '请选择你偏好的封面方案：',
      header: '方案选择',
      options: [
        {
          label: '方案 A：渐变叠卡预览',
          description: '三张设计稿叠卡展示',
          preview: {
            type: 'media',
            items: [
              { kind: 'image', name: 'ask-a1.png', path: '/tmp/ask-a1.png' },
              { kind: 'image', name: 'ask-a2.png', path: '/tmp/ask-a2.png' },
              { kind: 'image', name: 'ask-a3.png', path: '/tmp/ask-a3.png' },
            ],
          },
        },
        {
          label: '方案 B：单图方案',
          description: '单张封面预览',
          preview: {
            type: 'media',
            items: [{ kind: 'image', name: 'ask-b1.png', path: '/tmp/ask-b1.png' }],
          },
        },
        { label: '方案 C：纯文字极简', description: '不带预览图' },
      ],
    }], (ans) => { window.__pickedAnswer = ans; }, '确认');
  }, { mob: mobile, th: theme });

  await page.waitForSelector('.option-media-card .pop-stack-view img.pop-img[src^="blob:"]', { timeout: 10000 });
  await page.waitForTimeout(200);
}

await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const { port } = server.address();
const baseUrl = `http://127.0.0.1:${port}/host.html`;
const browser = await chromium.launch({ headless: true });

try {
  if (SHOT_DIR) fs.mkdirSync(SHOT_DIR, { recursive: true });

  const profiles = [
    { name: 'mobile-390', viewport: { width: 390, height: 844 }, mobile: true },
    { name: 'desktop-1280', viewport: { width: 1280, height: 800 }, mobile: false },
  ];

  for (const prof of profiles) {
    for (const theme of ['light', 'dark']) {
      const ctx = await browser.newContext({
        viewport: prof.viewport,
        hasTouch: prof.mobile,
        isMobile: prof.mobile,
        colorScheme: theme,
      });
      const page = await ctx.newPage();
      await page.goto(baseUrl, { waitUntil: 'networkidle' });
      await setupAsk(page, { mobile: prof.mobile, theme });

      // ── 判据 1：无放大镜角标、无回落角标、无空占位、结构分离 ──
      const structure = await page.evaluate(() => {
        const box = document.querySelector('.option-box');
        const txt = box?.textContent || '';
        const titleBtn = document.querySelector('.option-media-card > .option-btn.option-media-select');
        const mediaZone = document.querySelector('.option-media-card > .option-media-zone');
        const zoomBtns = document.querySelectorAll('.option-media-card .ask-media-zoom-btn').length;
        const canvasBtns = document.querySelectorAll('.option-media-card .pop-media-canvas').length;
        const strayFocusables = Array.from(document.querySelectorAll('.option-preview-media button, .option-preview-media [tabindex]'))
          .filter((el) => !el.classList.contains('pop-stack-view')
            && !el.classList.contains('pop-media-flat')
            && !el.classList.contains('ds-media-stack__pill'))
          .map((el) => el.outerHTML);
        const stackRect = document.querySelector('.option-media-card .pop-stack-view')?.getBoundingClientRect();
        const flatRect = document.querySelector('.option-media-card .pop-media-flat')?.getBoundingClientRect();
        return {
          hasSelectHint: txt.includes('点选此项'),
          hasMediaHint: txt.includes('点击缩略图查看大图') || txt.includes('左右滑切层'),
          titleTag: titleBtn?.tagName,
          titleRole: titleBtn?.getAttribute('role'),
          titleChecked: titleBtn?.getAttribute('aria-checked'),
          nestedMediaInTitleBtn: Boolean(titleBtn?.querySelector('.option-preview-media, .ask-media-zoom-btn')),
          hasSiblingMediaZone: Boolean(mediaZone),
          zoomBtns,
          canvasBtns,
          strayFocusables,
          stackW: stackRect?.width || 0,
          stackH: stackRect?.height || 0,
          flatW: flatRect?.width || 0,
          flatH: flatRect?.height || 0,
        };
      });

      assert.equal(structure.hasSelectHint, false, `${prof.name}/${theme}: must NOT render 点选此项`);
      assert.equal(structure.hasMediaHint, false, `${prof.name}/${theme}: must NOT render media hint text`);
      assert.equal(structure.titleTag, 'BUTTON', `${prof.name}/${theme}: title select row must be a button`);
      assert.equal(structure.titleRole, 'radio', `${prof.name}/${theme}: title button role=radio`);
      assert.equal(structure.titleChecked, 'false', `${prof.name}/${theme}: initial aria-checked=false`);
      assert.equal(structure.nestedMediaInTitleBtn, false, `${prof.name}/${theme}: media must NOT be nested inside title button`);
      assert.equal(structure.hasSiblingMediaZone, true, `${prof.name}/${theme}: media zone must be sibling`);
      assert.equal(structure.zoomBtns, 0, `${prof.name}/${theme}: must NOT render .ask-media-zoom-btn`);
      assert.equal(structure.canvasBtns, 0, `${prof.name}/${theme}: must NOT fall back to .pop-media-canvas`);
      assert.deepEqual(structure.strayFocusables, [], `${prof.name}/${theme}: must NOT leave empty/stray focusable placeholders`);
      assert.ok(structure.stackW >= 120 && structure.stackH >= 120, `${prof.name}/${theme}: stack media layout intact`);
      assert.ok(structure.flatW >= 80 && structure.flatH >= 60, `${prof.name}/${theme}: flat media layout intact`);

      // 截图（零开发标注，未选中初始态，桌面+手机 × 深浅色全截）
      if (SHOT_DIR) {
        await page.screenshot({ path: path.join(SHOT_DIR, `ask-media-no-magnifier-${prof.name}-${theme}__${SHOT_TS}.png`) });
      }

      // ── 判据 2：点叠卡前卡 & 点单图宽图 → 开大图、不选中选项 ──
      await page.locator('.option-media-card .pop-stack-view').first().click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-img.loaded', { timeout: 10000 });
      const afterThumbClick = await page.evaluate(() => ({
        lbOpen: document.querySelector('.nf-lightbox')?.classList.contains('on'),
        picked: document.querySelector('.option-media-select')?.classList.contains('picked'),
        checked: document.querySelector('.option-media-select')?.getAttribute('aria-checked'),
      }));
      assert.equal(afterThumbClick.lbOpen, true, `${prof.name}/${theme}: stack click opens lightbox`);
      assert.equal(afterThumbClick.picked, false, `${prof.name}/${theme}: stack click must NOT pick option`);
      assert.equal(afterThumbClick.checked, 'false', `${prof.name}/${theme}: stack click keeps aria-checked=false`);
      await page.locator('.nf-lightbox-close').click();
      await page.waitForTimeout(150);

      await page.locator('.option-media-card .pop-media-flat').first().click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-img.loaded', { timeout: 10000 });
      const afterFlatClick = await page.evaluate(() => ({
        lbOpen: document.querySelector('.nf-lightbox')?.classList.contains('on'),
        picked: document.querySelector('.option-media-select')?.classList.contains('picked'),
      }));
      assert.equal(afterFlatClick.lbOpen, true, `${prof.name}/${theme}: flat click opens lightbox`);
      assert.equal(afterFlatClick.picked, false, `${prof.name}/${theme}: flat click must NOT pick option`);
      await page.locator('.nf-lightbox-close').click();
      await page.waitForTimeout(150);

      // ── 判据 3：不做滑层（横向拖拽叠卡不切换 front 层）──
      const stackBox = await page.locator('.option-media-card .pop-stack-view').first().boundingBox();
      assert.ok(stackBox);
      const getFrontIdx = () => page.evaluate(() => {
        const layers = Array.from(document.querySelectorAll('.option-media-card .pop-stack-view .media-layer'));
        return layers.findIndex((el) => el.classList.contains('layer-front'));
      });
      const frontBefore = await getFrontIdx();
      assert.equal(frontBefore, 0);
      await page.mouse.move(stackBox.x + stackBox.width * 0.7, stackBox.y + stackBox.height * 0.5);
      await page.mouse.down();
      await page.mouse.move(stackBox.x + stackBox.width * 0.1, stackBox.y + stackBox.height * 0.5, { steps: 6 });
      await page.mouse.up();
      await page.waitForTimeout(300);
      if (await page.locator('.nf-lightbox.on').count()) {
        await page.locator('.nf-lightbox-close').click();
        await page.waitForTimeout(150);
      }
      const frontAfter = await getFrontIdx();
      assert.equal(frontAfter, frontBefore, `${prof.name}/${theme}: swipe must NOT switch Ask stack layer`);

      // ── 判据 4：点标题 → 选中选项、不开大图 ──
      await page.locator('.option-media-card .option-media-select').first().click();
      await page.waitForTimeout(100);
      const afterTitleClick = await page.evaluate(() => ({
        lbOpen: document.querySelector('.nf-lightbox')?.classList.contains('on'),
        picked: document.querySelector('.option-media-select')?.classList.contains('picked'),
        checked: document.querySelector('.option-media-select')?.getAttribute('aria-checked'),
        confirmDisabled: document.querySelector('.option-confirm')?.disabled,
      }));
      assert.equal(afterTitleClick.lbOpen, false, `${prof.name}/${theme}: title click must NOT open lightbox`);
      assert.equal(afterTitleClick.picked, true, `${prof.name}/${theme}: title click picks option`);
      assert.equal(afterTitleClick.checked, 'true', `${prof.name}/${theme}: title click sets aria-checked=true`);
      assert.equal(afterTitleClick.confirmDisabled, false, `${prof.name}/${theme}: confirm button enabled`);

      // ── 判据 5：键盘选择 + 读屏聚焦（两个独立可聚焦控件互不干扰）──
      await setupAsk(page, { mobile: prof.mobile, theme });
      const titleSel = page.locator('.option-media-card .option-media-select').first();
      await titleSel.focus();
      const focusTitle = await page.evaluate(() => ({
        cls: document.activeElement?.className || '',
        role: document.activeElement?.getAttribute('role'),
        checked: document.activeElement?.getAttribute('aria-checked'),
      }));
      assert.ok(focusTitle.cls.includes('option-media-select'), `${prof.name}/${theme}: screen reader focus lands on title button`);
      assert.equal(focusTitle.role, 'radio');
      assert.equal(focusTitle.checked, 'false');

      await page.keyboard.press('Enter');
      await page.waitForTimeout(100);
      const afterKeyPick = await page.evaluate(() => ({
        lbOpen: document.querySelector('.nf-lightbox')?.classList.contains('on'),
        picked: document.querySelector('.option-media-select')?.classList.contains('picked'),
        checked: document.querySelector('.option-media-select')?.getAttribute('aria-checked'),
      }));
      assert.equal(afterKeyPick.lbOpen, false, `${prof.name}/${theme}: keyboard Enter on title must NOT open lightbox`);
      assert.equal(afterKeyPick.picked, true, `${prof.name}/${theme}: keyboard Enter on title selects option`);
      assert.equal(afterKeyPick.checked, 'true', `${prof.name}/${theme}: keyboard Enter updates aria-checked=true`);

      // 重置未选中状态，聚焦媒体面（叠卡 & 单图）并按 Space 开大图
      await setupAsk(page, { mobile: prof.mobile, theme });
      const stackView = page.locator('.option-media-card .pop-stack-view').first();
      await stackView.focus();
      const focusStack = await page.evaluate(() => ({
        cls: document.activeElement?.className || '',
        role: document.activeElement?.getAttribute('role'),
      }));
      assert.ok(focusStack.cls.includes('pop-stack-view'), `${prof.name}/${theme}: screen reader focus lands on pop-stack-view`);
      assert.equal(focusStack.role, 'button');

      await page.keyboard.press('Space');
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-img.loaded', { timeout: 10000 });
      const afterKeyStack = await page.evaluate(() => ({
        lbOpen: document.querySelector('.nf-lightbox')?.classList.contains('on'),
        picked: document.querySelector('.option-media-select')?.classList.contains('picked'),
      }));
      assert.equal(afterKeyStack.lbOpen, true, `${prof.name}/${theme}: keyboard Space on pop-stack-view opens lightbox`);
      assert.equal(afterKeyStack.picked, false, `${prof.name}/${theme}: keyboard Space on pop-stack-view must NOT pick option`);
      await page.locator('.nf-lightbox-close').click();
      await page.waitForTimeout(150);

      const flatFace = page.locator('.option-media-card .pop-media-flat').first();
      await flatFace.focus();
      const focusFlat = await page.evaluate(() => ({
        cls: document.activeElement?.className || '',
        role: document.activeElement?.getAttribute('role'),
      }));
      assert.ok(focusFlat.cls.includes('pop-media-flat'), `${prof.name}/${theme}: screen reader focus lands on pop-media-flat`);
      assert.equal(focusFlat.role, 'button');

      await page.keyboard.press('Space');
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-img.loaded', { timeout: 10000 });
      const afterKeyFlat = await page.evaluate(() => ({
        lbOpen: document.querySelector('.nf-lightbox')?.classList.contains('on'),
        picked: document.querySelector('.option-media-select')?.classList.contains('picked'),
      }));
      assert.equal(afterKeyFlat.lbOpen, true, `${prof.name}/${theme}: keyboard Space on pop-media-flat opens lightbox`);
      assert.equal(afterKeyFlat.picked, false, `${prof.name}/${theme}: keyboard Space on pop-media-flat must NOT pick option`);

      console.log(`PASS ${prof.name} (${theme}): 点标题 + 点叠卡/单图 + 键盘选择 + 读屏聚焦 + 无放大镜角标`);
      await ctx.close();
    }
  }

  console.log('\nALL ASK-MEDIA-CARD-SPLIT TESTS PASSED');
} finally {
  await browser.close();
  server.close();
}
