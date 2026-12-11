import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { deflateSync } from 'node:zlib';

const ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const WEB = path.resolve(ROOT, 'src/main/resources/web');
const EVIDENCE_DIR = process.env.IMAGE_QUOTE_EVIDENCE_DIR
  || path.resolve(ROOT, '../../tmp/task-image-quote-fix-20261211/evidence');

function makePng(w = 120, h = 90) {
  const crc32 = (buf) => {
    let c = 0xffffffff;
    for (let i = 0; i < buf.length; i++) {
      c ^= buf[i];
      for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (c & 1 ? 0xedb88320 : 0);
    }
    return (c ^ 0xffffffff) >>> 0;
  };
  const chunk = (type, data) => {
    const t = Buffer.from(type, 'ascii');
    const len = Buffer.alloc(4);
    len.writeUInt32BE(data.length, 0);
    const body = Buffer.concat([t, data]);
    const crc = Buffer.alloc(4);
    crc.writeUInt32BE(crc32(body), 0);
    return Buffer.concat([len, body, crc]);
  };
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0);
  ihdr.writeUInt32BE(h, 4);
  ihdr[8] = 8;
  ihdr[9] = 2;
  const raw = Buffer.alloc((w * 3 + 1) * h);
  for (let y = 0; y < h; y++) {
    const row = y * (w * 3 + 1);
    raw[row] = 0;
    for (let x = 0; x < w; x++) {
      raw[row + 1 + x * 3] = 72;
      raw[row + 1 + x * 3 + 1] = 132;
      raw[row + 1 + x * 3 + 2] = 224;
    }
  }
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    chunk('IHDR', ihdr),
    chunk('IDAT', deflateSync(raw)),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

const TINY_PNG = makePng(120, 90);
const TINY_PNG_URI = `data:image/png;base64,${TINY_PNG.toString('base64')}`;

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
};

let port;
let server;
const probeImg = '/tmp/nf-image-quote-dismiss-probe.png';

function freePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.listen(0, '127.0.0.1', () => {
      const p = srv.address().port;
      srv.close(() => {
        if ([6138, 8080, 8097].includes(p)) reject(new Error(`protected port: ${p}`));
        else resolve(p);
      });
    });
    srv.on('error', reject);
  });
}

test.beforeAll(async () => {
  writeFileSync(probeImg, TINY_PNG);
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  port = await freePort();
  server = createServer((req, res) => {
    const rel = decodeURIComponent((req.url || '/').split('?')[0]);
    const full = path.resolve(WEB, rel === '/' ? 'index.html' : rel.replace(/^\/+/, ''));
    if (!full.startsWith(WEB) || !existsSync(full) || statSync(full).isDirectory()) {
      res.writeHead(404);
      res.end();
      return;
    }
    res.writeHead(200, { 'Content-Type': MIME[path.extname(full)] || 'application/octet-stream' });
    res.end(readFileSync(full));
  });
  await new Promise((r) => server.listen(port, '127.0.0.1', r));
});

test.afterAll(async () => {
  if (server) {
    server.closeAllConnections?.();
    await new Promise((r) => server.close(r));
  }
});

async function bootApp(browser, opts = {}) {
  const ctx = await browser.newContext({
    viewport: opts.viewport || { width: 1280, height: 800 },
    hasTouch: opts.hasTouch !== undefined ? opts.hasTouch : false,
    colorScheme: opts.colorScheme || 'light',
    locale: 'zh-CN',
  });
  await ctx.addInitScript(() => {
    for (const k of ['nebflow', 'neblink']) {
      localStorage.setItem(`${k}_token`, 't');
      localStorage.setItem(`${k}_locale`, 'zh-CN');
      localStorage.setItem(`${k}_canvas_tabs`, JSON.stringify({ v: 2, tabs: [] }));
    }
    localStorage.setItem('stand_sw', '0');
  });
  await ctx.route('**/api/**', (r) => {
    const u = r.request().url();
    if (u.includes('neblink/status')) {
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          loggedIn: true,
          configured: true,
          device: { id: 'dev-1', displayName: 'DESKTOP-TEST' },
          peers: [],
          user: { id: 'u1', username: 'kai', displayName: 'Kai' },
        }),
      });
    }
    if (u.includes('/api/bots')) {
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bots: [{ id: 'alpha', name: '会话甲', sessionId: 's1' }] }),
      });
    }
    if (u.includes('/api/conversations/pinned')) {
      return r.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ pinnedKeys: [] }) });
    }
    if (u.includes('/messages')) {
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify([{
          id: 101,
          conversationId: 'conv-1',
          senderId: 'peer-1',
          kind: 'message',
          body: '',
          createdAt: Date.now(),
          attachments: [{
            id: 'att-img-1',
            name: 'friend-photo.png',
            mime: 'image/png',
            mimeType: 'image/png',
            size: TINY_PNG.length,
            status: 'ready',
            state: 'ready',
          }],
        }]),
      });
    }
    if (u.includes('/conversations')) {
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify([{
          conversationId: 'conv-1',
          kind: 'friend',
          friend: { userId: 'peer-1', neblinkId: 'peer-1', name: '测试好友' },
          lastMessage: null,
          unreadCount: 0,
        }]),
      });
    }
    if (u.includes('/friends')) {
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ friends: [{ userId: 'peer-1', neblinkId: 'peer-1', name: '测试好友', online: true }], requests: [] }),
      });
    }
    if (u.includes('/attachments/att-img-1') || u.includes('/api/nf-file')) {
      return r.fulfill({ status: 200, contentType: 'image/png', body: TINY_PNG });
    }
    return r.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  await ctx.routeWebSocket(/\/ws/, (ws) => {
    const now = Date.now();
    ws.send(JSON.stringify({
      type: 'configData',
      config: JSON.stringify({ features: { friends: true, bot: true } }),
      configured: true,
      onboarding: 'done',
      models: [],
      defaults: {},
    }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 's1', name: '会话甲', agentName: 'Nebula', sessionKind: 'bot', lastMessageAt: now, lastPreview: 'hi', updatedAt: now }],
      activeId: 's1',
      folders: [],
    }));
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
  });

  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e)));
  await page.goto(`http://127.0.0.1:${port}/index.html`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector(opts.desktop ? '#activity-bar' : 'body.mobile-layer', { timeout: 20000 });
  await page.waitForTimeout(450);
  return { ctx, page, pageErrors };
}

test.describe('图片引用与关闭(×)全链路 E2E', () => {
  test('桌面端 (1280x800)：主/Bot 会话与 fm 会话图片引用 -> 点×彻底关闭 -> 再次引用', async ({ browser }) => {
    const { ctx, page, pageErrors } = await bootApp(browser, {
      viewport: { width: 1280, height: 800 },
      hasTouch: false,
      desktop: true,
    });
    try {
      // 1. 主/Bot 会话注入 Pop 单图、Pop 双图叠卡、以及带 .nf-zoom-img 的气泡行
      await page.evaluate(async (src) => {
        const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
        const { attachQuoteMenu, mountQuoteFooterButton } = await import('/js/msgQuote.js');
        const chat = document.getElementById('messages') || document.getElementById('chat');
        const r1 = buildPopArtifactRow({
          items: [{ kind: 'image', name: 'single.png', path: '/tmp/nf-image-quote-dismiss-probe.png', src }],
        }, { ts: Date.now() });
        const r2 = buildPopArtifactRow({
          items: [
            { kind: 'image', name: 'stack-1.png', path: '/tmp/nf-image-quote-dismiss-probe.png', src },
            { kind: 'image', name: 'stack-2.png', path: '/tmp/nf-image-quote-dismiss-probe.png', src },
          ],
        }, { ts: Date.now() });
        const r3 = document.createElement('div');
        r3.className = 'row ai';
        r3.dataset.msgId = 'md-img-row-1';
        const bubble = document.createElement('div');
        bubble.className = 'bubble';
        const img = document.createElement('img');
        img.className = 'nf-zoom-img';
        img.src = src;
        img.alt = 'md-bubble.png';
        bubble.appendChild(img);
        r3.appendChild(bubble);
        attachQuoteMenu(r3, { kind: 'text', text: 'Markdown image bubble', senderRole: 'ai', senderName: 'Nebula', ts: Date.now() });
        mountQuoteFooterButton(r3);
        chat.append(r1, r2, r3);
      }, TINY_PNG_URI);
      await page.waitForTimeout(250);

      // 1a. 点开 Pop 单图 → 灯箱点引用 → 预览条可见 → 点 × 关闭 → 底层 state 清空
      await page.locator('#chat .row.pop-artifact').nth(0).locator('.pop-media-flat').click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });
      await page.locator('.nf-lightbox.on .nf-lightbox-quote').click();
      await page.waitForTimeout(250);
      await expect(page.locator('.nf-lightbox.on')).toHaveCount(0);
      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-main-quoted-chip.png') });

      await page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"] .fm-quote-remove').click();
      await page.waitForTimeout(200);
      await expect(page.locator('#attachment-preview .att-ref')).toHaveCount(0);
      const pendingAfterClear1 = await page.evaluate(async () => {
        const state = (await import('/js/state.js')).default;
        const view = state.getActiveView();
        return (view?.pendingAttachments || []).filter(a => a?.type === 'ref' && a?.refType === 'chat-message').length;
      });
      expect(pendingAfterClear1).toBe(0);

      // 1b. 再次引用（气泡内 markdown .nf-zoom-img）→ 点 × 关闭
      await page.locator('#chat .row[data-msg-id="md-img-row-1"] img.nf-zoom-img').click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });
      await page.locator('.nf-lightbox.on .nf-lightbox-quote').click();
      await page.waitForTimeout(250);
      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      await page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"] .fm-quote-remove').click();
      await page.waitForTimeout(200);
      await expect(page.locator('#attachment-preview .att-ref')).toHaveCount(0);

      // 1c. 叠卡切换到第 2 张后点 footer 引用，验证引用的是第 2 张（stack-2.png）而非第 1 张，然后点 × 关闭
      const stackView = page.locator('#chat .row.pop-artifact').nth(1).locator('.pop-stack-view');
      await stackView.scrollIntoViewIfNeeded();
      const stackBox = await stackView.boundingBox();
      await page.mouse.move(stackBox.x + stackBox.width / 2, stackBox.y + stackBox.height / 2);
      await page.mouse.down();
      await page.mouse.move(stackBox.x + stackBox.width / 2 - 80, stackBox.y + stackBox.height / 2, { steps: 6 });
      await page.mouse.up();
      await page.waitForFunction(() => {
        const s = document.querySelectorAll('#chat .row.pop-artifact')[1]?.querySelector('.pop-stack-area');
        return s?.popQuoteState?.().index === 1;
      }, null, { timeout: 3000 });
      await page.locator('#chat .row.pop-artifact').nth(1).locator('.msg-quote-btn').click();
      await page.waitForTimeout(250);
      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      const stackQuotedText = await page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"] .att-ref-label').textContent();
      expect(stackQuotedText || '').toContain('stack-2.png');
      await page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"] .fm-quote-remove').click();
      await page.waitForTimeout(200);
      await expect(page.locator('#attachment-preview .att-ref')).toHaveCount(0);

      // 2. fm 好友会话：图片灯箱引用 -> .fm-quote-strip 可见 -> 点 × 彻底隐藏清空 -> 再次引用与关闭
      await page.evaluate(async () => {
        const { openChatWithFriend } = await import('/js/messages.js');
        await openChatWithFriend({ userId: 'peer-1', neblinkId: 'peer-1', name: '测试好友', conversationId: 'conv-1' });
      });
      await page.waitForSelector('[data-message-id="101"]', { state: 'visible', timeout: 8000 });
      await page.locator('[data-message-id="101"] .fm-att-media, [data-message-id="101"] .pop-media-flat, [data-message-id="101"] .fm-att').first().click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });
      await page.locator('.nf-lightbox.on .nf-lightbox-quote').click();
      await page.waitForTimeout(250);
      await expect(page.locator('.fm-quote-strip .att-ref[data-ref-type="friend-message"]')).toBeVisible();
      await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-fm-quoted-strip.png') });

      await page.locator('.fm-quote-strip .fm-quote-remove').click();
      await page.waitForTimeout(200);
      await expect(page.locator('.fm-quote-strip')).toBeHidden();
      await expect(page.locator('.fm-quote-strip .att-ref')).toHaveCount(0);

      // 再次点击引用并再次点 × 关闭
      await page.locator('.fm-msg-quote').first().click();
      await page.waitForTimeout(200);
      await expect(page.locator('.fm-quote-strip .att-ref[data-ref-type="friend-message"]')).toBeVisible();
      await page.locator('.fm-quote-strip .fm-quote-remove').click();
      await page.waitForTimeout(200);
      await expect(page.locator('.fm-quote-strip')).toBeHidden();
      await expect(page.locator('.fm-quote-strip .att-ref')).toHaveCount(0);

      expect(pageErrors).toEqual([]);
    } finally {
      await ctx.close();
    }
  });

  test('手机端 (390x844)：主/Bot 会话与 fm 会话图片引用 -> 点×彻底关闭 -> 再次引用', async ({ browser }) => {
    const { ctx, page, pageErrors } = await bootApp(browser, {
      viewport: { width: 390, height: 844 },
      hasTouch: true,
      desktop: false,
    });
    try {
      await page.locator('.bot-conv-row').first().tap({ timeout: 4000 });
      await page.waitForTimeout(350);

      await page.evaluate(async (src) => {
        const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
        const chat = document.getElementById('messages') || document.getElementById('chat');
        const r1 = buildPopArtifactRow({
          items: [{ kind: 'image', name: 'mobile-single.png', path: '/tmp/nf-image-quote-dismiss-probe.png', src }],
        }, { ts: Date.now() });
        chat.append(r1);
      }, TINY_PNG_URI);
      await page.waitForTimeout(250);

      // 主会话：点图片 -> 灯箱点引用 -> 预览可见 -> 点 × 彻底清除 -> 再次引用与关闭
      await page.locator('#chat .row.pop-artifact').first().locator('.pop-media-flat').tap({ timeout: 4000 });
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });
      await page.locator('.nf-lightbox.on .nf-lightbox-quote').tap({ timeout: 4000 });
      await page.waitForTimeout(250);
      await expect(page.locator('.nf-lightbox.on')).toHaveCount(0);
      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-main-quoted-chip.png') });

      await page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"] .fm-quote-remove').tap({ timeout: 4000 });
      await page.waitForTimeout(200);
      await expect(page.locator('#attachment-preview .att-ref')).toHaveCount(0);
      const pendingAfterMobileClear = await page.evaluate(async () => {
        const state = (await import('/js/state.js')).default;
        const view = state.getActiveView();
        return (view?.pendingAttachments || []).filter(a => a?.type === 'ref' && a?.refType === 'chat-message').length;
      });
      expect(pendingAfterMobileClear).toBe(0);

      // 再次引用与关闭
      await page.locator('#chat .row.pop-artifact').first().locator('.msg-quote-btn').tap({ timeout: 4000 });
      await page.waitForTimeout(250);
      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      await page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"] .fm-quote-remove').tap({ timeout: 4000 });
      await page.waitForTimeout(200);
      await expect(page.locator('#attachment-preview .att-ref')).toHaveCount(0);

      // fm 好友会话：图片灯箱引用 -> .fm-quote-strip 可见 -> 核验 44px 触控热区 -> 点 × 彻底关闭 -> 再次引用与关闭
      await page.locator('#mobile-dock .dock-key[data-dock="messages"]').tap({ timeout: 4000 });
      await page.waitForTimeout(350);
      await page.evaluate(async () => {
        const { openChatWithFriend } = await import('/js/messages.js');
        await openChatWithFriend({ userId: 'peer-1', neblinkId: 'peer-1', name: '测试好友', conversationId: 'conv-1' });
      });
      await page.waitForSelector('[data-message-id="101"]', { state: 'visible', timeout: 8000 });
      await page.locator('[data-message-id="101"] .fm-att-media, [data-message-id="101"] .pop-media-flat, [data-message-id="101"] .fm-att').first().tap({ timeout: 4000 });
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });
      await page.locator('.nf-lightbox.on .nf-lightbox-quote').tap({ timeout: 4000 });
      await page.waitForTimeout(250);
      await expect(page.locator('.fm-quote-strip .att-ref[data-ref-type="friend-message"]')).toBeVisible();
      await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-fm-quoted-strip.png') });

      const fmHitArea = await page.evaluate(() => {
        const btn = document.querySelector('.fm-quote-strip .fm-quote-remove');
        if (!btn) return null;
        const r = btn.getBoundingClientRect();
        const after = getComputedStyle(btn, '::after');
        const insetTop = parseFloat(after.top) || 0;
        const insetBottom = parseFloat(after.bottom) || 0;
        return {
          w: r.width - (parseFloat(after.left) || 0) - (parseFloat(after.right) || 0),
          h: r.height - insetTop - insetBottom,
        };
      });
      expect(fmHitArea && fmHitArea.w >= 44 && fmHitArea.h >= 44).toBe(true);

      await page.locator('.fm-quote-strip .fm-quote-remove').tap({ timeout: 4000 });
      await page.waitForTimeout(200);
      await expect(page.locator('.fm-quote-strip')).toBeHidden();
      await expect(page.locator('.fm-quote-strip .att-ref')).toHaveCount(0);

      // 再次引用与关闭
      await page.locator('.fm-msg-quote').first().tap({ timeout: 4000 });
      await page.waitForTimeout(250);
      await expect(page.locator('.fm-quote-strip .att-ref[data-ref-type="friend-message"]')).toBeVisible();
      await page.locator('.fm-quote-strip .fm-quote-remove').tap({ timeout: 4000 });
      await page.waitForTimeout(200);
      await expect(page.locator('.fm-quote-strip')).toBeHidden();
      await expect(page.locator('.fm-quote-strip .att-ref')).toHaveCount(0);

      expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(0);
      expect(pageErrors).toEqual([]);
    } finally {
      await ctx.close();
    }
  });
});
