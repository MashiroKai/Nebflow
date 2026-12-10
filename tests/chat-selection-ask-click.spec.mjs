#!/usr/bin/env node
// chat-selection-ask-click.spec.mjs — 对话区划词弹出灯泡 Ask 按钮点击回归测试
// 覆盖：桌面端（1440×900 亮/暗）真实鼠标划选 + 点击、手机端（390×844）触控点击（防 touchstart/selectionchange 提前清选区隐藏按钮）、
// 多气泡行（thinking + ai）、零控制台报错、零水平溢出、真实主壳双端前后对照截图。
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
const EVIDENCE = process.env.SELECTION_ASK_EVIDENCE
  || join(PROJECT, '.stand', 'tmp', 'fix-chat-selection-ask-click-20261210', 'evidence');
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
  } catch {
    if (p === '/favicon.ico') { res.writeHead(204); res.end(); return; }
    if (p.startsWith('/agents/') || p === '/api/static-manifest') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end('{}');
      return;
    }
    res.writeHead(404); res.end('not found');
  }
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

let pass = 0, fail = 0;
function ok(name, cond, detail = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`);
  if (cond) pass++; else fail++;
}

const CASES = [
  { tag: 'desktop-light', mobile: false, width: 1440, height: 900, theme: 'light' },
  { tag: 'desktop-dark', mobile: false, width: 1440, height: 900, theme: 'dark' },
  { tag: 'mobile-light', mobile: true, width: 390, height: 844, theme: 'light' },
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
    const pageErrors = [];
    const consoleErrors = [];
    const explainRequests = [];
    page.on('pageerror', (e) => pageErrors.push(e.message));
    page.on('console', (msg) => {
      if (msg.type() === 'error') consoleErrors.push(msg.text());
    });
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
      send({ type: 'sessionList', activeId: 's-ask-click', sessions: [{ id: 's-ask-click', name: 'ask-click-test' }] });
      ws.onMessage((raw) => {
        let m; try { m = JSON.parse(String(raw)); } catch { return; }
        if (m.type === 'ping') send({ type: 'pong' });
        else if (m.type === 'getHistory') send({ type: 'historyPage', sessionId: m.sessionId || 's-ask-click', messages: [], hasMore: false, offset: 0, total: 0 });
        else if (m.type === 'selectionExplain') {
          explainRequests.push(m);
          setTimeout(() => send({
            type: 'selectionExplain',
            requestId: m.requestId,
            text: '「逐箱解能谱」是指对每个能道/能量箱分别进行谱分解，以获取不同能量区间的成分贡献。',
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
      await sleep(300);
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
        { type: 'user', text: '请解释一下逐箱解能谱的含义和适用场景。' },
        {
          type: 'ai',
          msgId: 'ai-target',
          text: '<report>在探测器标定中，整体拟合往往会掩盖局部偏差；但逐箱解能谱的下限受限于单箱计数统计涨落，需要配合正则化约束。</report>',
        },
      ], { scrollToBottom: true, busyTail: false });
      const aiRows = [...document.querySelectorAll('#chat .row.ai')].filter((r) => r.getBoundingClientRect().height > 0);
      const targetRow = aiRows[aiRows.length - 1];
      if (targetRow) {
        targetRow.dataset.msgId = 'ai-target';
        // 模拟多气泡行（前置 thinking 气泡 + 正文 ai 气泡），验证 anchorCandidates 不会错配气泡
        const thinking = document.createElement('div');
        thinking.className = 'bubble thinking';
        thinking.textContent = '思考中：先检查能谱分箱与正则化条件。';
        const firstBubble = targetRow.querySelector('.bubble');
        if (firstBubble) targetRow.insertBefore(thinking, firstBubble);
      }
    }, c.theme);
    await sleep(400);

    // 获取目标文字 "逐箱解能谱" 的屏幕坐标（桌面用真实鼠标拖选，手机用 Range + selectionchange）
    const dragCoords = await page.evaluate(() => {
      const row = document.querySelector('#chat .row[data-msg-id="ai-target"]');
      const bubble = row && [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').includes('逐箱解能谱'));
      if (!bubble) return null;
      const w = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
      let n;
      while ((n = w.nextNode())) {
        const idx = String(n.textContent || '').indexOf('逐箱解能谱');
        if (idx >= 0) {
          const r = document.createRange();
          r.setStart(n, idx);
          r.setEnd(n, idx + 5);
          const rects = r.getClientRects();
          const rect = rects[0] || r.getBoundingClientRect();
          return {
            startX: Math.round(rect.left + 2),
            endX: Math.round(rect.right - 2),
            y: Math.round(rect.top + rect.height / 2),
          };
        }
      }
      return null;
    });
    ok(`[${c.tag}] 定位到目标文本坐标`, !!dragCoords, JSON.stringify(dragCoords));

    if (!c.mobile && dragCoords) {
      await page.mouse.move(dragCoords.startX, dragCoords.y);
      await page.mouse.down();
      await page.mouse.move(dragCoords.endX, dragCoords.y, { steps: 6 });
      await page.mouse.up();
    } else {
      await page.evaluate(() => {
        const row = document.querySelector('#chat .row[data-msg-id="ai-target"]');
        const bubble = row && [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').includes('逐箱解能谱'));
        const w = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
        let n;
        while ((n = w.nextNode())) {
          const idx = String(n.textContent || '').indexOf('逐箱解能谱');
          if (idx >= 0) {
            const r = document.createRange();
            r.setStart(n, idx);
            r.setEnd(n, idx + 5);
            const sel = getSelection();
            sel.removeAllRanges();
            sel.addRange(r);
            document.dispatchEvent(new Event('selectionchange'));
            document.dispatchEvent(new Event('touchend'));
            break;
          }
        }
      });
    }

    await page.waitForFunction(() => {
      const b = document.querySelector('.selection-ask-btn');
      return !!b && !b.hidden && b.getBoundingClientRect().width > 0;
    }, null, { timeout: 6000 });
    await sleep(200);

    const btnInfo = await page.evaluate(() => {
      const b = document.querySelector('.selection-ask-btn');
      const r = b.getBoundingClientRect();
      return {
        selected: String(getSelection()?.toString() || ''),
        icon: b.dataset.askIcon,
        cx: Math.round(r.left + r.width / 2),
        cy: Math.round(r.top + r.height / 2),
      };
    });
    ok(`[${c.tag}] 划选文字后弹出灯泡 Ask 按钮`, btnInfo.icon === 'explain' && btnInfo.selected.includes('逐箱解能谱'), JSON.stringify(btnInfo));
    await page.screenshot({ path: join(EVIDENCE, `${c.tag}-1-selection-ask-btn.png`) });

    // 真实点击 / 触控点击灯泡 Ask 按钮（手机端模拟 tap 前 selectionchange 清空选区的真实浏览器时序）
    if (c.mobile) {
      await page.evaluate(() => {
        const b = document.querySelector('.selection-ask-btn');
        b.dispatchEvent(new TouchEvent('touchstart', { bubbles: true, cancelable: true }));
        getSelection()?.removeAllRanges();
        document.dispatchEvent(new Event('selectionchange'));
      });
      await page.touchscreen.tap(btnInfo.cx, btnInfo.cy);
    } else {
      await page.mouse.click(btnInfo.cx, btnInfo.cy);
    }

    await page.waitForFunction(() => {
      const card = document.querySelector('.document-term-card');
      return !!card && getComputedStyle(card).display !== 'none' && String(card.textContent || '').includes('「逐箱解能谱」是指');
    }, null, { timeout: 6000 });
    await sleep(200);

    const afterClick = await page.evaluate(() => {
      const card = document.querySelector('.document-term-card');
      const chips = [...document.querySelectorAll('#chat .selection-explain-chip')];
      return {
        cardVisible: !!card && getComputedStyle(card).display !== 'none',
        cardText: card ? String(card.textContent || '') : '',
        chipText: chips.map((a) => a.textContent).join(''),
        overflowX: document.documentElement.scrollWidth > window.innerWidth,
      };
    });

    ok(`[${c.tag}] 点击灯泡 Ask 按钮打开解释卡片并携带划选文本`,
      afterClick.cardVisible
      && afterClick.cardText.includes('「逐箱解能谱」是指')
      && afterClick.chipText.includes('逐箱解能谱')
      && explainRequests.length === 1
      && String(explainRequests[0].question || '').includes('逐箱解能谱'),
      JSON.stringify({ reqCount: explainRequests.length, chipText: afterClick.chipText }));

    ok(`[${c.tag}] 零水平溢出`, !afterClick.overflowX, `scrollWidth=${c.width}`);
    await page.screenshot({ path: join(EVIDENCE, `${c.tag}-2-after-click-ask-open.png`) });

    // 验证点击空白处仍可正常关闭卡片
    await page.mouse.click(8, 8);
    await sleep(200);
    const closedAfterBlank = await page.evaluate(() => !document.querySelector('.document-term-card'));
    ok(`[${c.tag}] 点击空白处正常关闭解释卡片`, closedAfterBlank);

    ok(`[${c.tag}] 零 pageerror 与 console.error`, pageErrors.length === 0 && consoleErrors.length === 0,
      JSON.stringify({ pageErrors, consoleErrors }));

    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(fail === 0 ? `\nALL PASS (${pass})` : `\n${fail} FAILED (${pass} passed)`);
process.exit(fail === 0 ? 0 : 1);
