#!/usr/bin/env node
// _image-tail-probe.mjs — 带图片消息「末端让位」取证探针（bug/image-tail-reserve-20261206）。
//
// 目的：不看结论，只出时间序列——图片消息在手机 390×844 上滚到底后，媒体卡 footer
// （.row.user-media 里的 .duration-badge 信息条）落在哪、图片字节到达前后各是多少。
//
// 数据面构造 = **产品历史重放腿**（persistence.js buildUserAttachmentRows：附件无
// data: 预览 ⇒ 分辨率走 attachmentImageUrl → GET /uploads/<sid>/<file>）。这条腿是
// 真实图消息进手机的路径，且字节到达时刻可被探针按 --delay 控制 ⇒ 才能量出
// 「加载前 / 加载后」两个读数。
//
// 用法：
//   node tests/_image-tail-probe.mjs [--tag <name>] [--shots-dir <dir>] [--delay <ms>]
//      [--count <n>] [--media <1|2>] [--dark] [--view 390x844]
//   换树：NEB_BOTTOM_CHROME_WEB_ROOT=<web 树>（红腿 = 改前树）。
// 输出：JSON（stdout）+ <shots-dir>/<tag>.json 全量时间序列 + <tag>.png。

import { mkdirSync, writeFileSync } from 'node:fs';
import { join, normalize } from 'node:path';
import zlib from 'node:zlib';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const WEB = process.env.NEB_BOTTOM_CHROME_WEB_ROOT
  ? normalize(process.env.NEB_BOTTOM_CHROME_WEB_ROOT)
  : join(ROOT, 'src/main/resources/web');
setWebRoot(WEB);

const argv = process.argv.slice(2);
const arg = (name, dflt) => { const i = argv.indexOf(`--${name}`); return i >= 0 ? argv[i + 1] : dflt; };
const FLAG = (name) => argv.includes(`--${name}`);
const TAG = arg('tag', 'probe');
const SHOTS = arg('shots-dir', join(ROOT, 'tmp', 'image-tail-probe'));
mkdirSync(SHOTS, { recursive: true });
const DELAY = Number(arg('delay', 900));
const COUNT = Number(arg('count', 12));
const MEDIA = Number(arg('media', 1));
const DARK = FLAG('dark');
const [VW, VH] = String(arg('view', '390x844')).split('x').map(Number);
const SID = 'img-tail-root';
const CLOCK = 1793940000000;

// ── PNG 生成（900×1400 竖图：flat 面按真实比例出盒 ⇒ 与 CSS 4/3 兜底盒差异最大）──
const CRC_TABLE = (() => { const t = new Int32Array(256); for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c; } return t; })();
const crc32 = (buf) => { let c = -1; for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8); return (c ^ -1) >>> 0; };
const pngChunk = (type, data) => { const len = Buffer.alloc(4); len.writeUInt32BE(data.length, 0); const body = Buffer.concat([Buffer.from(type, 'ascii'), data]); const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(body), 0); return Buffer.concat([len, body, crc]); };
function png(w, h, [r, g, b]) {
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 2;
  const row = Buffer.alloc(1 + w * 3); for (let x = 0; x < w; x++) { row[1 + x * 3] = r; row[2 + x * 3] = g; row[3 + x * 3] = b; }
  const raw = Buffer.concat(Array.from({ length: h }, () => row));
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), pngChunk('IHDR', ihdr), pngChunk('IDAT', zlib.deflateSync(raw, { level: 9 })), pngChunk('IEND', Buffer.alloc(0))]);
}
const IMG = png(900, 1400, [58, 132, 176]);

const LONG = '这是一段较长的测试消息，用来把消息流撑出滚动并量末条的几何位置。'.repeat(3);
// 末条 = 带图片附件的用户消息；其上若干文本消息把流撑到溢出（滚到底才有意义）。
const HISTORY = [
  ...Array.from({ length: COUNT }, (_, i) => ({
    type: i % 2 ? 'ai' : 'user',
    text: `第 ${i + 1} 条：${LONG}`,
    timestamp: CLOCK - 3600000 + i * 60000,
  })),
  {
    type: 'user',
    text: '',
    attachments: Array.from({ length: MEDIA }, (_, i) => ({
      type: 'image',
      name: `shot-${i + 1}.png`,
      path: `/srv/uploads/${SID}/shot-${i + 1}.png`,
    })),
    timestamp: CLOCK - 10000,
  },
];

// 每帧读数（不在探针里做任何滚动/贴底写入——量的就是应用自己停在哪）。
const SAMPLE = () => {
  const f = (n) => +n.toFixed(1);
  const R = (el) => (el ? el.getBoundingClientRect() : null);
  const chat = document.getElementById('chat');
  if (!chat) return { noChat: true };
  const layers = ['#input-area', '#mobile-dock']
    .map((sel) => ({ sel, el: document.querySelector(sel) }))
    .filter((l) => l.el && l.el.getBoundingClientRect().height > 0)
    .map((l) => ({ sel: l.sel, top: f(R(l.el).top), h: f(R(l.el).height) }));
  const chromeTop = layers.length ? Math.min(...layers.map((l) => l.top)) : null;
  const rows = [...chat.querySelectorAll('.row')].filter((e) => e.getClientRects().length);
  const mediaRow = [...chat.querySelectorAll('.row.user-media')].filter((e) => e.getClientRects().length).at(-1) || null;
  const footer = mediaRow ? (mediaRow.querySelector('.duration-badge') || null) : null;
  const img = mediaRow ? mediaRow.querySelector('img') : null;
  const box = mediaRow ? mediaRow.querySelector('.pop-media-flat') : null;
  const cs = getComputedStyle(chat);
  return {
    chromeTop,
    chatBottom: f(R(chat).bottom),
    clientH: chat.clientHeight,
    scrollH: chat.scrollHeight,
    scrollTop: f(chat.scrollTop),
    tail: f(chat.scrollHeight - chat.scrollTop - chat.clientHeight),
    pb: f(parseFloat(cs.paddingBottom) || 0),
    mediaRow: mediaRow ? { top: f(R(mediaRow).top), bottom: f(R(mediaRow).bottom), h: f(R(mediaRow).height) } : null,
    box: box ? { w: f(R(box).width), h: f(R(box).height), ar: getComputedStyle(box).aspectRatio } : null,
    footer: footer ? { top: f(R(footer).top), bottom: f(R(footer).bottom), h: f(R(footer).height) } : null,
    img: img ? { complete: img.complete, nw: img.naturalWidth, nh: img.naturalHeight, src: String(img.currentSrc || img.src).slice(0, 60) } : null,
    rows: rows.length,
    mobileLayer: document.body.classList.contains('mobile-layer'),
    /** 被遮 px：footer 底越过 chrome 上缘的部分（>0 = 压在输入条/dock 里）。 */
    hiddenPx: footer && chromeTop != null ? f(Math.max(0, R(footer).bottom - chromeTop)) : null,
    /** 视口外 px：footer 底越过视口底的部分（>0 = 根本没进画面）。 */
    offscreenPx: footer ? f(Math.max(0, R(footer).bottom - innerHeight)) : null,
    /** 空余 px：footer 底到 chrome 上缘的间距（>0 = 留白）。 */
    blankPx: footer && chromeTop != null ? f(Math.max(0, chromeTop - R(footer).bottom)) : null,
  };
};

const main = async () => {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  const s = await createSession(browser, {
    width: VW, height: VH, colorScheme: DARK ? 'dark' : 'light', clock: CLOCK,
    hasTouch: VW < 800, isMobile: VW < 800,
  });
  // 采样器注入（boot 会导航 ⇒ addInitScript 在此之前调用即生效）。
  await s.page.addInitScript(`window.__imgTailSample = ${SAMPLE.toString()};`);
  // /uploads/<sid>/<file>：按 DELAY 延迟应答（控制「图片字节到达」的时刻）。
  await s.page.route('**/uploads/**', async (route) => {
    await new Promise((r) => setTimeout(r, DELAY));
    await route.fulfill({ status: 200, contentType: 'image/png', body: IMG });
  });
  await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: SID, messages: HISTORY });
  await settle(s.page, 400);

  // 时间序列：从此刻起逐帧采样（不写 scrollTop）。
  const series = await s.page.evaluate(async (durMs) => {
    const out = [];
    const t0 = performance.now();
    while (performance.now() - t0 < durMs) {
      out.push({ t: Math.round(performance.now() - t0), ...window.__imgTailSample() });
      await new Promise((r) => requestAnimationFrame(r));
    }
    return out;
  }, DELAY + 2200);

  const final = await s.page.evaluate(() => window.__imgTailSample());
  await s.page.screenshot({ path: join(SHOTS, `${TAG}.png`), animations: 'disabled', scale: 'css' });
  const errors = s.errors;
  const netErrors = s.netErrors;
  await s.close();
  await browser.close();

  const first = series.find((x) => x.img && x.img.complete === false) || series[0];
  const loaded = series.find((x) => x.img && x.img.complete && x.img.nw > 0) || null;
  const result = {
    tag: TAG, browser: label, web: WEB, view: `${VW}x${VH}`, dark: DARK, delayMs: DELAY, count: COUNT, media: MEDIA,
    beforeLoad: first, afterLoad: loaded, final,
    errors, netErrors: netErrors.slice(0, 3),
    series,
  };
  const outFile = join(SHOTS, `${TAG}.json`);
  writeFileSync(outFile, JSON.stringify(result, null, 1));
  console.log(JSON.stringify({ ...result, series: series.filter((_, i) => i % 8 === 0) }, null, 1));
  console.log(`readings: ${outFile}`);
};

main().catch((e) => { console.error(`_image-tail-probe: ${e && e.message ? e.message.split('\n')[0] : e}`); process.exit(1); });
