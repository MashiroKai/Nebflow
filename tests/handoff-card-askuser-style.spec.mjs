#!/usr/bin/env node
// handoff-card-askuser-style.spec.mjs — Verify Handoff/Bot-Select & Plugin HTML card containers
// match AskUser (.option-box) rounded card tokens, zero green buttons, light/dark + mobile/desktop.
// Run: node tests/handoff-card-askuser-style.spec.mjs
import { chromium } from 'playwright';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB = resolve(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = resolve(
  process.env.EVIDENCE_DIR ||
    join(ROOT, '..', '..', 'tmp', 'feat-card-style-unify-mail-bot-plugin-20261208', 'evidence')
);
mkdirSync(EVIDENCE_DIR, { recursive: true });

const PORT = Number(process.env.PORT || 8399);
const BASE = `http://127.0.0.1:${PORT}`;

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = normalize(join(WEB, p));
  if (!file.startsWith(normalize(WEB))) {
    res.writeHead(403);
    res.end();
    return;
  }
  try {
    const b = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(b);
  } catch {
    res.writeHead(404);
    res.end('not found');
  }
});

await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

let pass = 0;
let fail = 0;
const failures = [];

function ok(scope, name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  [${scope}]  ${name}${detail ? '  — ' + detail : ''}`;
  console.log(line);
  if (cond) pass++;
  else {
    fail++;
    failures.push(line);
  }
}

async function runCase({ name, theme, mobile, viewport, screenshotName }) {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({
    viewport,
    colorScheme: theme,
    hasTouch: mobile,
    deviceScaleFactor: 1,
    locale: 'zh-CN',
  });
  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err.message));

  await page.route('**/api/**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({}),
    });
  });
  await page.routeWebSocket('**/ws**', (ws) => {
    ws.onMessage(() => {});
  });

  await page.goto(`${BASE}/index.html`, { waitUntil: 'domcontentloaded' });
  await page.evaluate((t) => {
    document.documentElement.setAttribute('data-theme', t);
  }, theme);

  await page.waitForSelector('#chat', { state: 'attached' });

  await page.evaluate(async () => {
    const { renderBotSelectionCard, renderHandoffReceiptCard } = await import('/js/handoffCards.js');
    const { renderWithRegistry } = await import('/js/cardRegistry.js');

    // Dismiss boot/sync splash overlay if present so #chat cards are visible
    document.body.classList.remove('booting', 'loading');
    document.querySelectorAll('#boot-splash, .boot-splash, #splash, .splash-overlay, #sync-overlay').forEach((el) => {
      el.remove();
    });
    for (const el of document.querySelectorAll('body > div')) {
      const cs = getComputedStyle(el);
      if (cs.position === 'fixed' && Number(cs.zIndex) >= 100 && !el.querySelector('#chat')) {
        el.style.display = 'none';
      }
    }

    const chat = document.getElementById('chat');
    chat.innerHTML = '';
    chat.style.display = 'flex';
    chat.style.flexDirection = 'column';
    chat.style.gap = '14px';
    chat.style.padding = '16px';
    chat.style.overflowY = 'auto';
    chat.style.visibility = 'visible';
    chat.style.opacity = '1';

    // 1. Reference AskUser card (.option-box)
    const askRow = document.createElement('div');
    askRow.className = 'row ai';
    askRow.innerHTML = `
      <div class="bubble ai ob-ghost-seat">
        <div class="option-box" id="ref-ask-card">
          <div class="option-q">选择处理方式<div class="option-desc">AskUser 圆角卡片基准样式</div></div>
          <div class="option-opts">
            <button type="button" class="option-btn picked">自动转发给对应 Bot</button>
            <button type="button" class="option-btn">手动选择目标 Bot</button>
          </div>
        </div>
      </div>
    `;
    chat.appendChild(askRow);

    // 2. Bot selection card (.nf-bot-select-card)
    const selRow = document.createElement('div');
    selRow.className = 'row card-content';
    const selContainer = document.createElement('div');
    selRow.appendChild(selContainer);
    chat.appendChild(selRow);
    renderBotSelectionCard(selContainer, {
      status: 'selection_required',
      taskTitle: '转发能力连通性测试',
      availableBots: [
        { id: 'bot-a604e137', name: 'PsCube', intro: '点击转交此任务', avatar: { color: '#ec4899' } },
        { id: 'bot-default', name: 'Spider', intro: '点击转交此任务', avatar: { color: '#6366f1' } },
        { id: 'bot-dc392bcd', name: '邮件助手', intro: '你来帮我处理我的邮件', avatar: { color: '#8b5cf6' } },
      ],
    });

    // 3. Handoff receipt card (.nf-handoff-receipt-card)
    const recRow = document.createElement('div');
    recRow.className = 'row card-content';
    const recContainer = document.createElement('div');
    recRow.appendChild(recContainer);
    chat.appendChild(recRow);
    renderHandoffReceiptCard(recContainer, {
      botId: 'bot-dc392bcd',
      botName: '邮件助手',
      botSessionId: 'bot-sess-bot-dc392bcd',
      taskTitle: '整理今日未读邮件摘要',
      taskDetail: '已将任务转交至邮件助手 Bot 会话处理。',
      deliveredAt: Date.now(),
      avatar: { color: '#8b5cf6' },
    });

    // 4. Plugin HTML card (.html-card-wrap)
    const htmlRow = document.createElement('div');
    htmlRow.className = 'row card-content';
    const htmlContainer = document.createElement('div');
    htmlRow.appendChild(htmlContainer);
    chat.appendChild(htmlRow);
    renderWithRegistry(htmlContainer, {
      title: '插件卡片容器',
      html: `<div style="padding:12px 16px;font-family:system-ui,sans-serif;color:var(--color-text)">
        <div style="font-size:15px;font-weight:600;margin-bottom:4px">邮件插件输出卡片</div>
        <div style="font-size:12px;color:var(--color-text-muted)">容器与内部令牌已对齐 AskUser 圆角卡片规范</div>
      </div>`,
    });
  });

  await page.waitForTimeout(300);

  const metrics = await page.evaluate(() => {
    const readCard = (sel) => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const cs = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      return {
        borderRadius: cs.borderTopLeftRadius,
        borderColor: cs.borderTopColor,
        backgroundImage: cs.backgroundImage,
        boxShadow: cs.boxShadow,
        width: r.width,
        height: r.height,
      };
    };
    const readBtn = (sel) => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const cs = getComputedStyle(el);
      return {
        backgroundColor: cs.backgroundColor,
        color: cs.color,
        borderRadius: cs.borderTopLeftRadius,
      };
    };
    return {
      ask: readCard('#ref-ask-card'),
      botSelect: readCard('.nf-bot-select-card'),
      handoffReceipt: readCard('.nf-handoff-receipt-card'),
      htmlWrap: readCard('.html-card-wrap'),
      selectGoBtn: readBtn('.nf-bs-go'),
      receiptJumpBtn: readBtn('.nf-hr-jump-btn'),
      overflowX: document.documentElement.scrollWidth > document.documentElement.clientWidth,
    };
  });

  ok(name, 'ask card rendered', !!metrics.ask);
  ok(name, 'bot-select card matches AskUser radius', metrics.botSelect?.borderRadius === metrics.ask?.borderRadius, `${metrics.botSelect?.borderRadius} vs ${metrics.ask?.borderRadius}`);
  ok(name, 'bot-select card matches AskUser shadow', metrics.botSelect?.boxShadow === metrics.ask?.boxShadow);
  ok(name, 'bot-select card matches AskUser background', metrics.botSelect?.backgroundImage === metrics.ask?.backgroundImage);
  ok(name, 'bot-select card matches AskUser borderColor', metrics.botSelect?.borderColor === metrics.ask?.borderColor);

  ok(name, 'handoff-receipt card matches AskUser radius', metrics.handoffReceipt?.borderRadius === metrics.ask?.borderRadius);
  ok(name, 'handoff-receipt card matches AskUser shadow', metrics.handoffReceipt?.boxShadow === metrics.ask?.boxShadow);
  ok(name, 'handoff-receipt card matches AskUser background', metrics.handoffReceipt?.backgroundImage === metrics.ask?.backgroundImage);

  ok(name, 'html-card-wrap matches AskUser radius', metrics.htmlWrap?.borderRadius === metrics.ask?.borderRadius);
  ok(name, 'html-card-wrap matches AskUser shadow', metrics.htmlWrap?.boxShadow === metrics.ask?.boxShadow);
  ok(name, 'html-card-wrap matches AskUser background', metrics.htmlWrap?.backgroundImage === metrics.ask?.backgroundImage);

  ok(name, '选择 button is sapphire capsule (zero green)', metrics.selectGoBtn?.backgroundColor === 'rgb(91, 127, 191)' && metrics.selectGoBtn?.borderRadius === '999px' && metrics.selectGoBtn?.color === 'rgb(255, 255, 255)', JSON.stringify(metrics.selectGoBtn));
  ok(name, '前往会话 button is sapphire capsule (zero green)', metrics.receiptJumpBtn?.backgroundColor === 'rgb(91, 127, 191)' && metrics.receiptJumpBtn?.borderRadius === '999px' && metrics.receiptJumpBtn?.color === 'rgb(255, 255, 255)', JSON.stringify(metrics.receiptJumpBtn));

  ok(name, 'zero horizontal overflow', !metrics.overflowX);
  ok(name, 'zero pageerror', pageErrors.length === 0, pageErrors.join('; '));

  if (screenshotName) {
    const outPath = join(EVIDENCE_DIR, screenshotName);
    await page.screenshot({ path: outPath, fullPage: false });
    console.log(`SCREENSHOT  ${outPath}`);
  }

  await browser.close();
}

try {
  await runCase({
    name: 'mobile-light',
    theme: 'light',
    mobile: true,
    viewport: { width: 390, height: 844 },
    screenshotName: 'mobile-light-handoff-card.png',
  });
  await runCase({
    name: 'mobile-dark',
    theme: 'dark',
    mobile: true,
    viewport: { width: 390, height: 844 },
    screenshotName: 'mobile-dark-handoff-card.png',
  });
  await runCase({
    name: 'desktop-light',
    theme: 'light',
    mobile: false,
    viewport: { width: 1280, height: 800 },
    screenshotName: 'desktop-light-handoff-card.png',
  });
} finally {
  server.close();
}

console.log(`\nSummary: ${pass} passed, ${fail} failed`);
if (fail > 0) {
  console.error('Failures:\n' + failures.join('\n'));
  process.exit(1);
}
