#!/usr/bin/env node
// bot-fullwidth-ask-float.spec.mjs — Bot 消息铺满对话框（用户不变）+ 多选 Ask 悬浮定位重构
// 隔离：自包含（本机静态服务 + routeWebSocket mock），不碰宿主端口/进程/主检出。
// Run: node tests/bot-fullwidth-ask-float.spec.mjs
import { chromium } from 'playwright';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(join(HERE, '..', 'src', 'main', 'resources', 'web'));
const PROJECT = WEB.includes('/.stand/worktrees/') || WEB.includes('\\.stand\\worktrees\\')
  ? resolve(HERE, '..', '..', '..', '..')
  : resolve(HERE, '..');
const EVIDENCE = process.env.BOT_FULLWIDTH_EVIDENCE
  || join(PROJECT, '.stand', 'tmp', 'bot-fullwidth-ask-float-20261208', 'evidence');
mkdirSync(EVIDENCE, { recursive: true });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = normalize(join(WEB, p));
  if (!file.startsWith(normalize(WEB))) { res.writeHead(403); res.end(); return; }
  try {
    const b = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(b);
  } catch { res.writeHead(404); res.end('not found'); }
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

let pass = 0, fail = 0;
function ok(name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`;
  console.log(line);
  if (cond) pass++; else fail++;
}

const SELECT_SPAN = (firstId, lastId) => {
  const textOf = (id, first) => {
    const row = document.querySelector(`#chat .row[data-msg-id="${id}"]`);
    const bubble = row && [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').trim());
    if (!bubble) return null;
    const w = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
    let n, last = null;
    while ((n = w.nextNode())) {
      if (n.textContent.trim()) {
        if (first) return n;
        last = n;
      }
    }
    return last;
  };
  const a = textOf(firstId, true);
  const b = textOf(lastId, false);
  if (!a || !b) return false;
  const r = document.createRange();
  r.setStart(a, 0);
  r.setEnd(b, Math.min(24, b.textContent.length));
  const s = getSelection();
  s.removeAllRanges();
  s.addRange(r);
  document.dispatchEvent(new Event('selectionchange'));
  document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
  return true;
};

const CASES = [
  { tag: 'desktop-light', mobile: false, width: 1280, height: 800, theme: 'light' },
  { tag: 'desktop-dark', mobile: false, width: 1280, height: 800, theme: 'dark' },
  { tag: 'mobile-light', mobile: true, width: 390, height: 844, theme: 'light' },
  { tag: 'mobile-dark', mobile: true, width: 390, height: 844, theme: 'dark' },
];

const browser = await chromium.launch({ headless: true });
try {
  for (const c of CASES) {
    const ctx = await browser.newContext({
      viewport: { width: c.width, height: c.height },
      isMobile: c.mobile,
      hasTouch: c.mobile,
      colorScheme: c.theme,
    });
    const page = await ctx.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    await page.route('https://**/*', (r) => r.abort());
    await page.route('**/api/**', (route) => {
      const url = route.request().url();
      if (url.includes('/api/neblink/status')) {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ loggedIn: true, enrollIsolated: true }) });
      }
      if (url.includes('/api/auth/')) {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: true }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    });
    await page.routeWebSocket(/\/ws/, (ws) => {
      const send = (o) => { try { ws.send(JSON.stringify(o)); } catch {} };
      send({ type: 'sessionList', activeId: 's1', sessions: [{ id: 's1', name: 'fullwidth' }] });
      ws.onMessage((raw) => {
        let m; try { m = JSON.parse(String(raw)); } catch { return; }
        if (m.type === 'ping') send({ type: 'pong' });
        else if (m.type === 'getHistory') send({ type: 'historyPage', sessionId: m.sessionId || 's1', messages: [], hasMore: false, offset: 0, total: 0 });
        else if (m.type === 'selectionExplain') {
          setTimeout(() => send({
            type: 'selectionExplain',
            requestId: m.requestId,
            text: '直接解释结果：跨消息选区已直接完成解释（未弹出输入对话框），并保留可点击绿色下划线标注。',
          }), 80);
        }
      });
    });
    await page.addInitScript((theme) => {
      localStorage.setItem('theme', theme);
      localStorage.setItem('nebflow_theme', theme);
    }, c.theme);
    await page.goto(BASE + '/', { waitUntil: 'load' });
    await page.waitForSelector('#activity-bar', { timeout: 15000 }).catch(() => {});
    if (c.mobile) {
      await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 15000 });
      await page.evaluate(async () => { const m = await import('/js/mobile/navController.js'); m.navigateTo('chat'); });
      await sleep(350);
    } else {
      await page.evaluate(async () => {
        const cv = await import('/js/canvas.js');
        if (typeof cv.closeCanvas === 'function') cv.closeCanvas();
      });
    }
    await page.waitForFunction(async () => {
      const cv = await import('/js/chatView.js');
      return !!(cv.activeView && cv.activeView.dom && cv.activeView.dom.chat);
    }, null, { timeout: 15000 });
    await sleep(250);

    await page.evaluate(async (theme) => {
      document.documentElement.dataset.theme = theme;
      document.documentElement.classList.toggle('dark', theme === 'dark');
      const persist = await import('/js/persistence.js');
      persist.restoreFromBackendHistory([
        {
          type: 'user',
          text: '请帮我分析一下当前对话消息气泡的宽度策略，以及多选 Ask 悬浮按钮在桌面端和手机端的定位方式，要求保留用户消息的 80% 宽度上限。',
        },
        {
          type: 'ai',
          text: [
            '<report>',
            'Bot（assistant）消息回复已解除 `max-width: 80%` 上限，现在可以铺满整个对话框可用宽度，同时保持横向 `min-width: 0` 与 `overflow-x: clip` 保护：',
            '',
            '| 列名 A | 列名 B | 列名 C | 列名 D | 列名 E | 列名 F | 列名 G |',
            '| :--- | :--- | :--- | :--- | :--- | :--- | :--- |',
            '| 长单元格内容示例-01 | 长单元格内容示例-02 | 长单元格内容示例-03 | 长单元格内容示例-04 | 长单元格内容示例-05 | 长单元格内容示例-06 | 长单元格内容示例-07 |',
            '',
            '```js',
            'const veryLongCodeLine = "this_is_a_very_long_unbroken_identifier_for_horizontal_overflow_check_0123456789_abcdefghijklmnopqrstuvwxyz";',
            '```',
            '</report>',
          ].join('\n'),
        },
        {
          type: 'user',
          msgId: 'u-compare',
          text: '用户消息宽度保持不变（仍受 80% max-width 约束并右贴齐），方便与铺满全宽的 Bot 回复直观对比。',
        },
        {
          type: 'ai',
          msgId: 'ai-compare',
          text: '<report>第二条 Bot 回复：选中多条消息时，Ask 悬浮按钮不再固定在气泡旁上下居中，而是根据选区位置在靠近选中消息的上方或安全角落悬浮呈现。</report>',
        },
      ], { scrollToBottom: true, busyTail: false });
      const userRows = [...document.querySelectorAll('#chat .row.user')];
      const aiRows = [...document.querySelectorAll('#chat .row.ai')].filter((r) => r.getBoundingClientRect().height > 0);
      if (userRows.length) userRows[userRows.length - 1].dataset.msgId = 'u-compare';
      if (aiRows.length) aiRows[aiRows.length - 1].dataset.msgId = 'ai-compare';
    }, c.theme);
    await sleep(450);

    const widthCheck = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const cs = getComputedStyle(chat);
      const chatContentW = chat.clientWidth - parseFloat(cs.paddingLeft) - parseFloat(cs.paddingRight);
      const userBub = document.querySelector('#chat .row.user .bubble.user');
      const aiBubs = [...document.querySelectorAll('#chat .row.ai .bubble.ai')].filter((b) => b.getBoundingClientRect().width > 0);
      const wideAi = aiBubs[0];
      const tableWrap = wideAi ? wideAi.querySelector('.md-table-wrap') : null;
      const pre = wideAi ? wideAi.querySelector('pre') : null;
      const uRect = userBub ? userBub.getBoundingClientRect() : null;
      const aRect = wideAi ? wideAi.getBoundingClientRect() : null;
      const cRect = chat.getBoundingClientRect();
      return {
        docScrollW: document.documentElement.scrollWidth,
        vw: window.innerWidth,
        chatScrollW: chat.scrollWidth,
        chatClientW: chat.clientWidth,
        chatContentW: Math.round(chatContentW),
        userW: uRect ? Math.round(uRect.width) : 0,
        userMaxAllowed: Math.round(chatContentW * 0.805),
        aiW: aRect ? Math.round(aRect.width) : 0,
        aiRight: aRect ? Math.round(aRect.right) : 0,
        chatRight: Math.round(cRect.right),
        tableOverflowContained: tableWrap ? tableWrap.getBoundingClientRect().right <= aRect.right + 1 : true,
        preOverflowContained: pre ? pre.getBoundingClientRect().right <= aRect.right + 1 : true,
      };
    });

    ok(`[${c.tag}] Bot 消息铺满对话框可用宽度 (aiW >= 95% chatContentW)`,
      widthCheck.aiW >= widthCheck.chatContentW * 0.95 && widthCheck.aiRight <= widthCheck.chatRight + 1,
      JSON.stringify(widthCheck));
    ok(`[${c.tag}] 用户消息宽度保持 <= 80% 不变`,
      widthCheck.userW > 0 && widthCheck.userW <= widthCheck.userMaxAllowed,
      JSON.stringify({ userW: widthCheck.userW, userMaxAllowed: widthCheck.userMaxAllowed }));
    ok(`[${c.tag}] 零横向溢出（含宽表格与长代码块）`,
      widthCheck.docScrollW === widthCheck.vw && widthCheck.chatScrollW <= widthCheck.chatClientW + 1
      && widthCheck.tableOverflowContained && widthCheck.preOverflowContained,
      JSON.stringify(widthCheck));

    // Select across u-compare and ai-compare
    await page.evaluate(() => {
      document.querySelector('#chat .row[data-msg-id="ai-compare"]')?.scrollIntoView({ block: 'center' });
    });
    await sleep(150);
    await page.evaluate(([a, b, fn]) => new Function(`return (${fn})`)()(a, b), ['u-compare', 'ai-compare', SELECT_SPAN.toString()]);
    await page.waitForFunction(() => {
      const b = document.querySelector('.selection-ask-btn');
      return !!b && !b.hidden && b.getBoundingClientRect().width > 0;
    }, null, { timeout: 6000 });
    await sleep(250);

    const floatCheck = await page.evaluate(() => {
      const btn = document.querySelector('.selection-ask-btn');
      const nr = btn.getBoundingClientRect();
      const sel = getSelection();
      const rr = sel && sel.rangeCount ? sel.getRangeAt(0).getBoundingClientRect() : null;
      const header = document.getElementById('header')?.getBoundingClientRect();
      const overlays = document.getElementById('top-overlays')?.getBoundingClientRect();
      const inputBar = document.getElementById('input-bar')?.getBoundingClientRect();
      const mobileDock = document.getElementById('mobile-dock')?.getBoundingClientRect();
      const hit = (a, b) => !!a && !!b && b.height > 0 && !(a.right <= b.left || a.left >= b.right || a.bottom <= b.top || a.top >= b.bottom);
      return {
        askPos: btn.dataset.askPos,
        askIcon: btn.dataset.askIcon,
        hasExplainSvg: !!btn.querySelector('.ask-fab-ic-explain'),
        ariaLabel: btn.getAttribute('aria-label') || '',
        title: btn.getAttribute('title') || '',
        spanCount: btn.dataset.spanCount,
        zIndex: getComputedStyle(btn).zIndex,
        btn: { left: Math.round(nr.left), right: Math.round(nr.right), top: Math.round(nr.top), bottom: Math.round(nr.bottom) },
        sel: rr ? { left: Math.round(rr.left), right: Math.round(rr.right), top: Math.round(rr.top), bottom: Math.round(rr.bottom) } : null,
        inView: nr.left >= 0 && nr.right <= window.innerWidth && nr.top >= 0 && nr.bottom <= window.innerHeight,
        hitsChrome: hit(nr, header) || hit(nr, overlays) || hit(nr, inputBar) || hit(nr, mobileDock),
      };
    });

    ok(`[${c.tag}] 悬浮按钮为解释语义图标 (${floatCheck.askIcon})`,
      floatCheck.askIcon === 'explain' && floatCheck.hasExplainSvg
      && /解释|Explain/.test(floatCheck.ariaLabel) && /解释|Explain/.test(floatCheck.title),
      JSON.stringify({ askIcon: floatCheck.askIcon, ariaLabel: floatCheck.ariaLabel, title: floatCheck.title }));

    ok(`[${c.tag}] 多选 Ask 悬浮定位生效 (${floatCheck.askPos}) 且不遮挡顶栏/输入栏/底栏`,
      /^overlay-/.test(String(floatCheck.askPos || '')) && floatCheck.spanCount === '2'
      && floatCheck.inView && !floatCheck.hitsChrome && Number(floatCheck.zIndex) >= 20,
      JSON.stringify(floatCheck));

    await page.screenshot({ path: join(EVIDENCE, `${c.tag}-bot-fullwidth-ask-float.png`) });

    // Scroll test: scroll chat slightly and verify button stays in safe bounds
    await page.evaluate(() => {
      const chat = document.getElementById('chat');
      chat.scrollTop = Math.max(0, chat.scrollTop - 60);
    });
    await sleep(200);
    const afterScroll = await page.evaluate(() => {
      const btn = document.querySelector('.selection-ask-btn');
      if (!btn || btn.hidden) return { hidden: true };
      const nr = btn.getBoundingClientRect();
      return {
        hidden: false,
        inView: nr.left >= 0 && nr.right <= window.innerWidth && nr.top >= 0 && nr.bottom <= window.innerHeight,
      };
    });
    ok(`[${c.tag}] 滚动后 Ask 按钮位置保持在视口安全区内`, afterScroll.hidden || afterScroll.inView, JSON.stringify(afterScroll));

    // Direct explain test: click floating explain button -> no dialog opens, explanation card appears directly,
    // and clickable chips remain after closing the card
    await page.locator('.selection-ask-btn').click({ timeout: 6000 });
    await page.waitForFunction(() => {
      const card = document.querySelector('.document-term-card');
      return !!card && String(card.textContent || '').includes('直接解释结果');
    }, null, { timeout: 6000 });
    const directCheck = await page.evaluate(() => {
      const dock = document.querySelector('.ask-dock.selection-dock');
      const dockOpened = !!dock && !dock.classList.contains('closed');
      const card = document.querySelector('.document-term-card');
      const chips = [...document.querySelectorAll('#chat .selection-explain-chip')];
      return {
        dockOpened,
        cardText: card ? String(card.textContent || '') : '',
        chipCount: chips.length,
        inUserRow: !!document.querySelector('#chat .row[data-msg-id="u-compare"] .selection-explain-chip'),
        inAiRow: !!document.querySelector('#chat .row[data-msg-id="ai-compare"] .selection-explain-chip'),
      };
    });
    ok(`[${c.tag}] 点击直接触发解释、不弹出提问对话框`,
      !directCheck.dockOpened && directCheck.cardText.includes('直接解释结果') && directCheck.chipCount >= 2,
      JSON.stringify(directCheck));

    // Close card, verify clickable chips remain, click chip to reopen explanation
    await page.keyboard.press('Escape');
    await sleep(250);
    const chipRect = await page.evaluate(() => {
      const a = document.querySelector('#chat .row[data-msg-id="ai-compare"] .selection-explain-chip')
        || document.querySelector('#chat .selection-explain-chip');
      if (!a) return null;
      const r = (a.getClientRects && a.getClientRects()[0]) || a.getBoundingClientRect();
      return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) };
    });
    if (chipRect) {
      if (c.mobile) await page.touchscreen.tap(chipRect.x, chipRect.y);
      else await page.mouse.click(chipRect.x, chipRect.y);
    }
    await sleep(300);
    const reopenCheck = await page.evaluate(() => {
      const card = document.querySelector('.document-term-card');
      return {
        reopened: !!card && getComputedStyle(card).display !== 'none' && String(card.textContent || '').includes('直接解释结果'),
        chipsStillPresent: document.querySelectorAll('#chat .selection-explain-chip').length,
      };
    });
    ok(`[${c.tag}] 解释完成后保留可点击状态，再次点击可重开查看解释`,
      reopenCheck.reopened && reopenCheck.chipsStillPresent >= 2,
      JSON.stringify(reopenCheck));

    await page.screenshot({ path: join(EVIDENCE, `${c.tag}-explain-clickable-chip.png`) });

    ok(`[${c.tag}] 零 pageerror`, errors.length === 0, errors.join('; '));
    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(fail === 0 ? `\nALL PASS (${pass})` : `\n${fail} FAILED (${pass} passed)`);
process.exit(fail === 0 ? 0 : 1);
