/* global window */
// portal-enc-decode.test.mjs — B4（压缩降流量方案 B 批 2026-12-02，契约 v1.4
// §2.5/§2.15/§4）面板解码侧闸：仓内 Playwright 喂**假隧道帧**给真实面板模块
// `src/main/resources/web/js/portalEnc.js`，断言解码/渲染与未压缩一致。
//
// 被测真实腿（前端零替身）：浏览器里 import 仓内 portalEnc.js 原文件（无 dist、
// 无构建），夹具帧用浏览器原生 CompressionStream('gzip') 现做（同时钉压缩面）。
//
// 判据：
//   D1 gzip 帧循环解码 == 原字节（seq 0..n-1、全帧同 enc 纪律）；
//   D2 enc 缺省/none 透传（旧端混版面：无标记即原样）；
//   D3 **渲染一致性核心**：gzip HTML 片与未压缩对照片的 innerHTML 逐字节一致；
//   D4 协议错面：seq 违规 / enc 混值 / enc 非法 ⇒ 抛错（绝不喂半截）；
//   D5 炸弹面：压缩面超 4MiB 帽抛错；解压输出超 4MiB 帽抛错（wire 小、输出大）；
//   D6 协商向下兼容：DecompressionStream 在 ⇒ 声明头在；不在 ⇒ 声明 null 且
//      none 帧照常解码（面板照常工作）。
//
// 🔴 CI 可用性纪律（同 social-md-shot-mermaid 先例）：缺 playwright/浏览器 ⇒
//    显式 t.skip('<原因>')，绝不静默 exit 0。
//
// 运行：node --test scripts/tests/portal-enc-decode.test.mjs
//      （PLAYWRIGHT_BROWSERS_PATH 由运行方注入——并行批互不置换共享缓存。）

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { existsSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = fileURLToPath(new URL('../..', import.meta.url));
const MODULE_REL = join('src', 'main', 'resources', 'web', 'js', 'portalEnc.js');
const MODULE_ABS = join(ROOT, MODULE_REL);

async function probeBrowser() {
  const pkgDir = join(ROOT, 'node_modules', 'playwright');
  if (!existsSync(pkgDir)) {
    return { ok: false, reason: `playwright 未安装（缺 ${pkgDir}；先 npm ci）` };
  }
  /** @type {any} */
  let chromium;
  try {
    chromium = createRequire(join(ROOT, 'package.json'))('playwright').chromium;
  } catch (e) {
    return { ok: false, reason: 'playwright 不可加载：' + (e && e.message) };
  }
  let exe = '';
  try {
    exe = chromium.executablePath();
  } catch (e) {
    return { ok: false, reason: 'chromium.executablePath() 失败：' + (e && e.message) };
  }
  if (!exe || !existsSync(exe)) {
    return {
      ok: false,
      reason: `chromium 未安装（期望 ${exe}；先设 PLAYWRIGHT_BROWSERS_PATH 再 npx playwright install chromium）`,
    };
  }
  try {
    const browser = await chromium.launch({ headless: true });
    await browser.close();
  } catch (e) {
    return { ok: false, reason: 'chromium 无法启动：' + (e && e.message) };
  }
  return { ok: true, exe };
}

// 夹具页：import 仓内真模块；暴露 driver（页内原生 gzip 压缩 + 帧组喂入 + 渲染面）。
const FIXTURE_HTML = `<!doctype html>
<html><head><meta charset="utf-8"><title>portalEnc fixture</title></head>
<body>
<div id="render-a"></div><div id="render-b"></div>
<script type="module">
import { decodeBodyFrames, bodyEncDeclaration, supportsGzipDecompression, BODY_ENC_HEADER, BODY_ENC_VALUE }
  from '/js/portalEnc.js';

async function gzipBytes(bytes) {
  const cs = new CompressionStream('gzip');
  const src = new Blob([bytes]).stream().pipeThrough(cs);
  const buf = await new Response(src).arrayBuffer();
  return new Uint8Array(buf);
}

function sliceFrames(bytes, enc, sliceSize) {
  const frames = [];
  const n = Math.max(1, Math.ceil(bytes.length / sliceSize));
  for (let i = 0; i < n; i += 1) {
    const from = i * sliceSize;
    const to = Math.min(from + sliceSize, bytes.length);
    frames.push({ seq: i, more: i < n - 1, enc, data: bytes.slice(from, to) });
  }
  return frames;
}

window.driver = {
  supports: supportsGzipDecompression,
  declaration: bodyEncDeclaration,
  HEADER: BODY_ENC_HEADER,
  VALUE: BODY_ENC_VALUE,
  gzipBytes, sliceFrames, decodeBodyFrames,

  // 喂假隧道帧：编码 → 切片 → 解码 → 与原文字节比对
  async roundTrip(text, enc, sliceSize) {
    const raw = new TextEncoder().encode(text);
    const payload = enc === 'gzip' ? await gzipBytes(raw) : raw;
    const frames = sliceFrames(payload, enc, sliceSize);
    const out = await decodeBodyFrames(frames);
    const back = new TextDecoder().decode(out);
    return { ok: back === text, len: out.length };
  },

  // 渲染一致性：gzip 片与对照片分别解码后注入 DOM，比对 innerHTML
  async renderMatch(html, sliceSize) {
    const raw = new TextEncoder().encode(html);
    const gz = await gzipBytes(raw);
    const a = await decodeBodyFrames(sliceFrames(gz, 'gzip', sliceSize));
    const b = await decodeBodyFrames(sliceFrames(raw, undefined, sliceSize)); // enc 缺省 = none
    const ea = document.getElementById('render-a');
    const eb = document.getElementById('render-b');
    ea.innerHTML = new TextDecoder().decode(a);
    eb.innerHTML = new TextDecoder().decode(b);
    return { equal: ea.innerHTML === eb.innerHTML, a: ea.innerHTML, b: eb.innerHTML };
  },

  // 协议错面：期望抛错
  async expectError(makeFrames, opts) {
    try {
      await decodeBodyFrames(makeFrames(), opts);
      return { threw: false };
    } catch (e) {
      return { threw: true, message: String(e && e.message) };
    }
  },

  // 无 DecompressionStream 面：抹掉全局再探测/解码
  async withoutDecompressionStream(frames) {
    const saved = window.DecompressionStream;
    try {
      window.DecompressionStream = undefined;
      const decl = bodyEncDeclaration();
      const out = await decodeBodyFrames(frames);
      return { declarationIsNull: decl === null, noneDecoded: new TextDecoder().decode(out) };
    } finally {
      window.DecompressionStream = saved;
    }
  },
};
</script>
</body></html>`;

const PAYLOAD_TEXT =
  '{"items":[' +
  Array.from({ length: 60 }, (_, i) => `{"name":"device-${i}","value":${i * 7919},"tags":["a","b"],"path":"/srv/x/y"}`).join(',') +
  ']}';

test('portalEnc.js 面板解码闸（Playwright，真 Chromium）', { skip: false }, async (t) => {
  const probe = await probeBrowser();
  if (!probe.ok) {
    t.skip(probe.reason);
    return;
  }

  const moduleJs = readFileSync(MODULE_ABS, 'utf8');
  const server = createServer((req, res) => {
    if (req.url === '/js/portalEnc.js') {
      res.writeHead(200, { 'content-type': 'text/javascript; charset=utf-8' });
      res.end(moduleJs);
      return;
    }
    res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
    res.end(FIXTURE_HTML);
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  // @ts-ignore - address() 在 listen 后必有值
  const port = /** @type {import('node:net').AddressInfo} */ (server.address()).port;
  const base = `http://127.0.0.1:${port}/`;

  const { chromium } = createRequire(join(ROOT, 'package.json'))('playwright');
  const browser = await chromium.launch({ headless: true });
  try {
    const page = await browser.newPage();
    page.on('pageerror', (e) => console.error('[fixture pageerror]', e && e.message));
    await page.goto(base, { waitUntil: 'load' });
    await page.waitForFunction(() => typeof window.driver === 'object' && !!window.driver);

    // 能力与声明（契约 §2.15 v1.4：真 Chromium 必有 DecompressionStream）
    const caps = await page.evaluate(() => ({
      supports: window.driver.supports(),
      declaration: window.driver.declaration(),
      header: window.driver.HEADER,
      value: window.driver.VALUE,
    }));
    assert.equal(caps.supports, true, 'chromium 必带 DecompressionStream');
    assert.deepEqual(
      caps.declaration,
      { name: 'x-neblink-body-enc', value: 'gzip' },
      '能力在 ⇒ 声明头在（契约 2.15 v1.4 字面）'
    );

    // D1 gzip 循环解码 == 原字节（多片切片；256KiB 与 97B 两种切片都钉）
    for (const slice of [256 * 1024, 97]) {
      const r = await page.evaluate(async ([text, s]) => window.driver.roundTrip(text, 'gzip', s), [PAYLOAD_TEXT, slice]);
      assert.equal(r.ok, true, `gzip 解码回原文（slice=${slice}）`);
    }
    // D2 enc 缺省 / none 透传（旧端混版面）
    for (const enc of [undefined, 'none']) {
      const r = await page.evaluate(async ([text, e]) => window.driver.roundTrip(text, e, 512), [PAYLOAD_TEXT, enc]);
      assert.equal(r.ok, true, `enc=${String(enc)} 原样透传`);
    }

    // D3 渲染一致性核心：gzip 片 vs 未压缩对照片 innerHTML 逐字节一致
    const html = '<ul class="files"><li><a href="/a">报告.md</a></li><li><b>1&nbsp;MiB</b></li></ul>';
    const render = await page.evaluate(async ([h, s]) => window.driver.renderMatch(h, s), [html, 64]);
    assert.equal(render.equal, true, 'gzip 帧渲染结果与未压缩一致');
    assert.equal(render.a, html, '渲染面逐字等于原文');

    // D4 协议错面（绝不喂半截）
    const bad = await page.evaluate(async () => {
      const mk = () => [
        { seq: 0, more: true, enc: 'gzip', data: new Uint8Array([1, 2, 3]) },
        { seq: 2, more: false, enc: 'gzip', data: new Uint8Array([4]) },
      ];
      const out = await window.driver.expectError(mk);
      const mk2 = () => [
        { seq: 0, more: true, enc: 'gzip', data: new Uint8Array([1]) },
        { seq: 1, more: false, enc: 'none', data: new Uint8Array([2]) },
      ];
      const out2 = await window.driver.expectError(mk2);
      const mk3 = () => [{ seq: 0, more: false, enc: 'zstd', data: new Uint8Array([1]) }];
      const out3 = await window.driver.expectError(mk3);
      const mk4 = () => [];
      const out4 = await window.driver.expectError(mk4);
      return [out, out2, out3, out4];
    });
    assert.deepEqual(bad.map((x) => x.threw), [true, true, true, true], 'seq 违规/enc 混值/enc 非法/空循环全部抛错');

    // D5 炸弹面：压缩面超帽（wire > 4MiB）抛错
    const overCompressed = await page.evaluate(async () => {
      const big = new Uint8Array(4 * 1024 * 1024 + 1024); // incompressible-ish zero-run 会被 gzip 压小
      const frames = window.driver.sliceFrames(big, 'none', 1024 * 1024);
      // 用 none 直接顶压缩帽面（gzip 会把零流压小绕帽）——帽面是「编码字节累计」
      return window.driver.expectError(() => frames, { maxCompressedBytes: 1024 * 1024 });
    });
    assert.equal(overCompressed.threw, true, '压缩面累计超帽抛错');
    const overDecompressed = await page.evaluate(async () => {
      const zero = new TextEncoder().encode('\\0'.repeat(4 * 1024 * 1024 + 1024));
      const gz = await window.driver.gzipBytes(zero); // wire 极小、输出 > 4MiB（真炸弹形态）
      const frames = window.driver.sliceFrames(gz, 'gzip', 256 * 1024);
      return window.driver.expectError(() => frames);
    });
    assert.equal(overDecompressed.threw, true, `解压输出超帽抛错：${overDecompressed.message}`);

    // D6 协商向下兼容：无 DecompressionStream ⇒ 声明 null，none 帧照常解码
    const noDs = await page.evaluate(async () => {
      const frames = window.driver.sliceFrames(new TextEncoder().encode('plain-old-frame'), undefined, 8);
      return window.driver.withoutDecompressionStream(frames);
    });
    assert.equal(noDs.declarationIsNull, true, '能力不在 ⇒ 不声明（向下兼容）');
    assert.equal(noDs.noneDecoded, 'plain-old-frame', 'none 帧照常解码（面板照常工作）');
  } finally {
    await browser.close();
    await new Promise((resolve) => server.close(resolve));
  }
});
