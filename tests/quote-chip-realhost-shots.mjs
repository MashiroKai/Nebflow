// quote-chip-realhost-shots.mjs — 引用chip居中r2批·应用本体真机存证（引用chip居中r2批）。
// 真实渲染面 = msg-token-chip fixture harness（真 chat.js/renderMarkdownWithMath 管线 +
// 真 base/design-system/sapphire/chat.css 家族——harness 已补 tokens link），真 Chromium，
// deviceScaleFactor:1（应用本体 100% 缩放），明/暗 × 桌面 1440×900 / 手机 375×812 四象限。
// 每象限一张含引用 chip 的主会话画面（行首/行中/独占一行/长名省略号/降级牌/用户行对照）。
//
// 运行：SHOTS_DIR=<dir> node tests/quote-chip-realhost-shots.mjs
// 注：browser_* 与 desktop_* 均不可用（macOS 专用面，本机 Windows）——本脚本即真机截图腿。

import { chromium } from 'playwright';
import { readFileSync, existsSync, mkdirSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { createServer } from 'node:http';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB = resolve(ROOT, 'src/main/resources/web');
const CHIP_HARNESS = join(HERE, 'fixtures', 'msg-token-chip', 'harness.html');
const PORT = Number(process.env.PORT || 8397);
const BASE = `http://127.0.0.1:${PORT}`;
const SHOTS_DIR = process.env.SHOTS_DIR || join(ROOT, '.nebflow', 'evidence', 'quote-chip-realhost');

const sid8 = (s) => createHash('sha256').update(s).digest('hex').slice(0, 8);
const SID = 'msgchip-harness-session';
const CORE = `${sid8(SID)}-000002`;
const NAMED = `{{msg:${CORE}|输入统一令}}`;
const NAMED_EN = `{{msg:${CORE}|migration-ruling}}`;
// 30 字合法长名（窄屏 ellipsis 收口场景；40 字为畸形上限内）
const NAMED_LONG = `{{msg:${CORE}|三十五字长名场景验证省略号在窄屏气泡内收口不破版}}`;

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.ico': 'image/x-icon', '.woff2': 'font/woff2', '.woff': 'font/woff',
};
const server = createServer((req, res) => {
  const u = new URL(req.url, BASE);
  const p = decodeURIComponent(u.pathname);
  const send = (code, body, type) => { res.writeHead(code, { 'Content-Type': type }); res.end(body); };
  if (p.startsWith('/api/')) return send(404, '{"found":false}', MIME['.json']);
  if (p === '/' || p === '/harness.html') return send(200, readFileSync(CHIP_HARNESS), MIME['.html']);
  const alias = p.startsWith('/js/') ? join(WEB, 'js', p.slice(4))
    : p.startsWith('/css/') ? join(WEB, 'css', p.slice(5))
    : p.startsWith('/vendor/') ? join(WEB, 'vendor', p.slice(8))
    : p.startsWith('/src/') || p.startsWith('/tests/') ? join(ROOT, p) : null;
  if (alias && existsSync(alias) && !alias.endsWith('/')) {
    return send(200, readFileSync(alias), MIME[extname(alias)] || 'application/octet-stream');
  }
  send(404, 'not found', 'text/plain');
});

const AI_TEXT = [
  `行首${NAMED}开头；中段 ${NAMED} 居中；结尾文字 ${NAMED}`,
  NAMED,
  `长名收口场景 ${NAMED_LONG} —— 中英混排 Mixed ${NAMED_EN} inline tail`,
  `降级牌对照 {{msg:未知|模型比较}} 与旧裸牌 {{msg:${CORE}}}（应保持字面）。`,
].join('\n\n');

const run = async () => {
  mkdirSync(SHOTS_DIR, { recursive: true });
  await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
  const browser = await chromium.launch();
  const shots = [];
  try {
    for (const vp of [{ name: 'desktop', width: 1440, height: 900 }, { name: 'mobile', width: 375, height: 812 }]) {
      for (const scheme of ['light', 'dark']) {
        const ctx = await browser.newContext({
          viewport: { width: vp.width, height: vp.height },
          colorScheme: scheme,
          deviceScaleFactor: 1, // 应用本体 100% 缩放
        });
        const page = await ctx.newPage();
        await page.goto(BASE, { waitUntil: 'domcontentloaded' });
        await page.waitForFunction(() => typeof window.__renderAI === 'function');
        await page.evaluate((t) => window.__renderAI(t), AI_TEXT);
        await page.evaluate(() => window.__renderUserRow('我发的一条用户消息（对照行）。', Date.now()));
        await page.waitForSelector('#chat .msg-token-chip');
        await page.waitForTimeout(180);
        const file = join(SHOTS_DIR, `realhost-${vp.name}-${scheme}.png`);
        await page.screenshot({ path: file, fullPage: true });
        shots.push(file);
        await ctx.close();
      }
    }
  } finally {
    await browser.close();
    server.close();
  }
  console.log(shots.map((s) => `${s} (${existsSync(s) ? 'ok' : 'MISSING'})`).join('\n'));
  console.log('结果：ALL SHOTS DONE');
};
run().catch((e) => { console.error(e); process.exit(1); });
