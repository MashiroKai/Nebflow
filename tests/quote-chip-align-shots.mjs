// quote-chip-align-shots.mjs — quote-chip-align 批证据脚本（分支
// bug/quote-chip-align-hitarea；r2 批判据收紧）。真机 Chromium + 真实前端 harness，
// 两腿：
//
//   A. chip 垂直居中（tests/fixtures/msg-token-chip/harness.html，真实
//      renderMarkdownWithMath 管线）：行首/行中/行尾/独占一行/中英混排，
//      量测「chip 垂直中点 vs 同行相邻文字行盒中点」偏差 dy；小/中/大三档字号
//      （--ds-fs-hint × 气泡字号覆写模拟——应用层无聊天字号设置，见回执假设）；
//      窄屏 375×812 换行不破版。截图存证。
//      r2 判据：三档 |dy| ≤ 1px（目标 ≤0.5px）；独占一行 chip 高 ≤ 行距+2；
//      窄屏 overflowX = 0（省略号内层承接后不得横向溢出）。
//   B. 右键「引用」作用范围（tests/fixtures/quote-message/harness.html，真实
//      chat/persistence/msgQuote 模块）：真鼠标 contextmenu 四点位——
//      ① 气泡正文中心 ② 气泡内容盒内缘（padding 区）③ 气泡外行留白
//      ④ 用户行气泡外留白。r2：①② 菜单 = 复制＋引用（全菜单在内容盒内）；
//      ③④ **零菜单**（r2 整体门控：盒外整菜单一项不弹，非「仅去引用」）。
//      四点位截图全拍（③④ 无菜单也留证——空场帧即零菜单证据）。
//
// 运行：PLAYWRIGHT_BROWSERS_PATH=<cache> ENGINE=chromium SHOTS_DIR=<dir> \
//       PREFIX=after|before [ASSERT=1] node tests/quote-chip-align-shots.mjs
//   ASSERT=1 时执行通过性断言（修后跑 ASSERT=1；修前基线跑 ASSERT=0 只存证）。
//   PREFIX 进截图文件名，区分修前/修后。

import { chromium } from 'playwright';
import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { createServer } from 'node:http';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB = resolve(ROOT, 'src/main/resources/web');
const PORT = Number(process.env.PORT || 8391);
const BASE = `http://127.0.0.1:${PORT}`;
const SHOTS_DIR = process.env.SHOTS_DIR || join(ROOT, '.nebflow', 'evidence', 'quote-chip-align');
const PREFIX = process.env.PREFIX || 'run';
const ASSERT = process.env.ASSERT === '1';
const ENGINE = process.env.ENGINE || 'chromium';

const sid8 = (s) => createHash('sha256').update(s).digest('hex').slice(0, 8);
const SID = 'msgchip-harness-session';
const CORE = `${sid8(SID)}-000002`;
const NAMED = `{{msg:${CORE}|输入统一令}}`;
const NAMED_EN = `{{msg:${CORE}|migration-ruling}}`;

const fails = [];
const ok = (cond, msg) => {
  if (cond) console.log(`  PASS ${msg}`);
  else { console.log(`  FAIL ${msg}`); fails.push(msg); }
};

// ── 静态服务：harness 资源别名（/js /css /vendor → web 树；/src /tests → 仓根）──
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.ico': 'image/x-icon', '.woff2': 'font/woff2', '.woff': 'font/woff',
};
const CHIP_HARNESS = join(HERE, 'fixtures', 'msg-token-chip', 'harness.html');
const QUOTE_HARNESS = join(HERE, 'fixtures', 'quote-message', 'harness.html');
const server = createServer((req, res) => {
  const u = new URL(req.url, BASE);
  let p = decodeURIComponent(u.pathname);
  const send = (code, body, type) => { res.writeHead(code, { 'Content-Type': type }); res.end(body); };
  if (p.startsWith('/api/sessions/msg-token/')) return send(404, '{"found":false}', MIME['.json']); // 居中腿不弹窗，404 即可
  if (p === '/' || p === '/harness.html') return send(200, readFileSync(CHIP_HARNESS), MIME['.html']);
  if (p === '/quote') return send(200, readFileSync(QUOTE_HARNESS), MIME['.html']);
  const alias = p.startsWith('/js/') ? join(WEB, 'js', p.slice(4))
    : p.startsWith('/css/') ? join(WEB, 'css', p.slice(5))
    : p.startsWith('/vendor/') ? join(WEB, 'vendor', p.slice(8))
    : p.startsWith('/src/') || p.startsWith('/tests/') ? join(ROOT, p)
    : null;
  if (alias && existsSync(alias) && !alias.endsWith('/')) {
    return send(200, readFileSync(alias), MIME[extname(alias)] || 'application/octet-stream');
  }
  send(404, 'not found', 'text/plain');
});

// 页内量测：每个 chip 的垂直中点 vs 同行相邻文字行盒垂直中点偏差 dy（px）。
const MEASURE = () => {
  const chips = Array.from(document.querySelectorAll('#chat .msg-token-chip'));
  const bubble = chips[0]?.closest('.bubble');
  const lineH = bubble ? parseFloat(getComputedStyle(bubble).lineHeight) : null;
  return {
    lineH,
    chips: chips.map((chip) => {
      const cr = chip.getBoundingClientRect();
      const chipMid = (cr.top + cr.bottom) / 2;
      const sibs = [chip.previousSibling, chip.nextSibling].filter((n) => n && n.nodeType === 3);
      let lineMid = null, lineHRect = null;
      for (const sib of sibs) {
        const range = document.createRange();
        range.selectNodeContents(sib);
        const sameLine = Array.from(range.getClientRects())
          .filter((r) => r.width > 1 && !(r.bottom < cr.top + 1 || r.top > cr.bottom - 1))
          .sort((a, b) => b.width - a.width)[0];
        if (sameLine) { lineHRect = sameLine; lineMid = (sameLine.top + sameLine.bottom) / 2; break; }
      }
      return {
        name: (chip.textContent || '').slice(0, 14),
        chipMid: +chipMid.toFixed(2), chipH: +cr.height.toFixed(2),
        lineMid: lineMid == null ? null : +lineMid.toFixed(2),
        lineHRect: lineHRect ? +lineHRect.height.toFixed(2) : null,
        dy: lineMid == null ? null : +Math.abs(chipMid - lineMid).toFixed(2),
      };
    }),
    overflowX: document.documentElement.scrollWidth - window.innerWidth,
  };
};

const TIER_CSS = {
  small: ':root { --ds-fs-hint: 11px; } #chat .bubble.ai { font-size: 12px !important; }',
  medium: ':root { --ds-fs-hint: 12px; } #chat .bubble.ai { font-size: 13px !important; }',
  large: ':root { --ds-fs-hint: 13px; } #chat .bubble.ai { font-size: 15px !important; }',
};
const AI_TEXT = [
  `行首${NAMED}开头；中段 ${NAMED} 居中；结尾文字 ${NAMED}`,
  NAMED,
  `中英混排 Mixed ${NAMED_EN} inline English tail，行尾英文 end ${NAMED}`,
].map((s) => s).join('\n\n');

const run = async () => {
  mkdirSync(SHOTS_DIR, { recursive: true });
  await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
  console.log(`quote-chip-align shots port=${PORT} prefix=${PREFIX} assert=${ASSERT}`);
  const browser = await chromium.launch();
  const metrics = {};
  try {
    // ── A 腿：chip 垂直居中 ──────────────────────────────────────────────
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    const page = await ctx.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e)));
    await page.goto(BASE, { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => typeof window.__renderAI === 'function');
    await page.evaluate((t) => window.__renderAI(t), AI_TEXT);
    await page.waitForSelector('#chat .msg-token-chip');
    await page.waitForTimeout(120);

    for (const tier of ['medium', 'small', 'large']) {
      if (tier !== 'medium') await page.addStyleTag({ content: TIER_CSS[tier] });
      await page.waitForTimeout(60);
      const m = await page.evaluate(MEASURE);
      metrics[`tier-${tier}`] = m;
      await page.screenshot({ path: join(SHOTS_DIR, `${PREFIX}-chips-${tier}.png`) });
      const withLine = m.chips.filter((c) => c.dy != null);
      const lone = m.chips.filter((c) => c.dy == null);
      console.log(`[tier ${tier}] lineH=${m.lineH} chips=${m.chips.length} withLine=${withLine.length} lone=${lone.length} maxDy=${Math.max(...withLine.map((c) => c.dy))}`);
      console.log(JSON.stringify(m.chips));
      if (ASSERT) {
        const maxDy = Math.max(...withLine.map((c) => c.dy));
        ok(withLine.length >= 4, `[${tier}] ≥4 枚 chip 与同行文字可比（got ${withLine.length}）`);
        ok(maxDy <= 1, `[${tier}] 全部同行 chip 垂直偏差 ≤1px（r2 收紧；目标 ≤0.5px，got ${maxDy}）`);
        for (const c of lone) ok(c.chipH <= m.lineH + 2, `[${tier}] 独占一行 chip 高 ${c.chipH}px ≤ 行距 ${m.lineH}px+2（不撑高行距）`);
        ok(m.overflowX <= 1, `[${tier}] 桌面无横向溢出（got ${m.overflowX}px）`);
      }
    }

    // 窄屏 375×812 换行不破版
    await page.setViewportSize({ width: 375, height: 812 });
    await page.waitForTimeout(120);
    const mNarrow = await page.evaluate(MEASURE);
    metrics['narrow-375'] = mNarrow;
    await page.screenshot({ path: join(SHOTS_DIR, `${PREFIX}-chips-narrow-375.png`) });
    console.log(`[narrow 375] overflowX=${mNarrow.overflowX}px chips=${mNarrow.chips.length}`);
    if (ASSERT) ok(mNarrow.overflowX === 0, `[narrow] 375 视口零横向溢出（r2 收紧：省略号由内层承接；got ${mNarrow.overflowX}px）`);
    ok(errors.length === 0, `A 腿零 page error（got ${errors.length}）`);
    await ctx.close();

    // ── B 腿：右键「引用」作用范围三点位 ──────────────────────────────────
    const ctx2 = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    const page2 = await ctx2.newPage();
    const errors2 = [];
    page2.on('pageerror', (e) => errors2.push(String(e)));
    await page2.goto(`${BASE}/quote`, { waitUntil: 'domcontentloaded' });
    await page2.waitForFunction(() => typeof window.__renderUserRow === 'function');
    await page2.evaluate(() => {
      window.__renderUserRow('用户消息正文，验证右键范围。');
      return window.__renderHistory([{ type: 'ai', text: '助手回复正文，验证右键范围三点位。' }]);
    });
    // 🔴 .row.ai 内有隐藏腿 .bubble.ai.nf-main-filtered（高度 0）——必须定位可见腿
    // .nf-main-original，否则 waitForSelector(:visible) 与几何读取都命中隐藏盒。
    await page2.waitForSelector('#chat .row.ai .bubble.ai.nf-main-original');
    await page2.waitForTimeout(150);

    const geom = await page2.evaluate(() => {
      const pick = (sel) => {
        const el = document.querySelector(sel);
        const r = el.getBoundingClientRect();
        return { sel, left: r.left, right: r.right, top: r.top, bottom: r.bottom, cx: (r.left + r.right) / 2, cy: (r.top + r.bottom) / 2 };
      };
      return {
        aiBubble: pick('#chat .row.ai .bubble.ai.nf-main-original'),
        userBubble: pick('#chat .row.user .bubble.user:not(.att-bubble)'),
        chat: pick('#chat'),
      };
    });
    console.log('[geom]', JSON.stringify(geom));

    const rightClick = async (x, y, shot) => {
      await page2.mouse.click(x, y, { button: 'right' });
      let labels = null;
      try {
        await page2.waitForSelector('.fm-context-menu', { state: 'visible', timeout: 1500 });
        labels = (await page2.evaluate(() => {
          const menu = document.querySelector('.fm-context-menu');
          return menu ? Array.from(menu.children).map((el) => (el.textContent || '').trim()).filter(Boolean) : [];
        }));
      } catch { /* 无菜单（r2：盒外整菜单不弹——③④ 走此分支） */ }
      // r2：四点位截图全拍——③④ 无菜单也留证（空场帧即「零菜单」证据，非跳拍）。
      await page2.screenshot({ path: join(SHOTS_DIR, `${PREFIX}-${shot}.png`) });
      await page2.mouse.click(8, 620).catch(() => {});
      await page2.keyboard.press('Escape');
      await page2.waitForSelector('.fm-context-menu', { state: 'hidden', timeout: 1500 }).catch(() => {});
      await page2.waitForTimeout(80);
      return labels;
    };

    // ① 气泡正文中心；② 气泡内容盒内缘（右上 padding 区，仍在内容盒内）；③ 气泡外行留白
    const onText = await rightClick(geom.aiBubble.cx, geom.aiBubble.cy, 'ctx-1-on-text');
    console.log('[ctx ①正文中心]', JSON.stringify(onText));
    const inPadding = await rightClick(geom.aiBubble.right - 7, geom.aiBubble.top + 7, 'ctx-2-in-bubble-padding');
    console.log('[ctx ②盒内缘]', JSON.stringify(inPadding));
    const outside = await rightClick(geom.chat.right - 30, geom.aiBubble.cy, 'ctx-3-outside-content');
    console.log('[ctx ③气泡外留白]', JSON.stringify(outside));
    const userOutside = await rightClick(geom.chat.left + 30, geom.userBubble.cy, 'ctx-4-user-row-outside');
    console.log('[ctx ④用户行气泡外留白]', JSON.stringify(userOutside));

    if (ASSERT) {
      ok(Array.isArray(onText) && onText.some((l) => l.includes('引用')), `① 正文中心菜单含「引用」（got ${JSON.stringify(onText)}）`);
      ok(Array.isArray(onText) && onText.some((l) => l.includes('复制')), `① 正文中心菜单含「复制」（r2：全菜单在内容盒内）`);
      ok(Array.isArray(inPadding) && inPadding.some((l) => l.includes('引用')), `② 盒内缘菜单含「引用」（got ${JSON.stringify(inPadding)}）`);
      ok(Array.isArray(inPadding) && inPadding.some((l) => l.includes('复制')), `② 盒内缘菜单含「复制」`);
      // r2 整体门控：盒外 ⇒ 整菜单一项不弹（labels=null = waitForSelector 超时），
      // 非 r1 的「仅去引用、复制仍在」。
      ok(outside === null, `③ 气泡外留白零菜单（r2 整体门控；got ${JSON.stringify(outside)}）`);
      ok(userOutside === null, `④ 用户行气泡外留白零菜单（r2 整体门控；got ${JSON.stringify(userOutside)}）`);
      ok(errors2.length === 0, `B 腿零 page error（got ${errors2.length}）`);
    }

    metrics.ctx = { onText, inPadding, outside, userOutside };
    await ctx2.close();
  } finally {
    await browser.close();
    server.close();
  }
  writeFileSync(join(SHOTS_DIR, `${PREFIX}-metrics.json`), JSON.stringify(metrics, null, 2));
  console.log(`SHOTS -> ${SHOTS_DIR} (${PREFIX})`);
  if (fails.length) { console.log(`结果：${fails.length} FAIL`); process.exit(1); }
  console.log('结果：ALL PASS');
};

run().catch((e) => { console.error(e); process.exit(1); });
