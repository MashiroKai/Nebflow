import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { deflateSync } from 'node:zlib';

const ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const WEB = path.resolve(ROOT, 'src/main/resources/web');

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
    const len = Buffer.alloc(4); len.writeUInt32BE(data.length, 0);
    const body = Buffer.concat([t, data]);
    const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(body), 0);
    return Buffer.concat([len, body, crc]);
  };
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4);
  ihdr[8] = 8; ihdr[9] = 2; // 8-bit RGB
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
const EVIDENCE_DIR = process.env.MOBILE_QUOTE_EVIDENCE_DIR || '';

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
const probeImg = '/tmp/nf-mobile-quote-probe.png';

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
  if (EVIDENCE_DIR) mkdirSync(EVIDENCE_DIR, { recursive: true });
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

async function bootMobileApp(browser, opts = {}) {
  const ctx = await browser.newContext({
    viewport: opts.viewport || { width: 390, height: 844 },
    hasTouch: opts.hasTouch !== undefined ? opts.hasTouch : true,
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
          attachments: [{ id: 'att-img-1', name: 'friend-photo.png', mime: 'image/png', mimeType: 'image/png', size: TINY_PNG.length, status: 'ready', state: 'ready' }],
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
  const sentMessages = [];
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
      } else {
        sentMessages.push(m);
      }
    });
  });
  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e)));
  await page.goto(`http://127.0.0.1:${port}/index.html`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector(opts.desktop ? '#activity-bar' : 'body.mobile-layer', { timeout: 20000 });
  await page.waitForTimeout(450);
  return { ctx, page, pageErrors, sentMessages };
}

test.describe('手机端与桌面端引用图片全链路回归', () => {
  test('手机端 (390x844)：灯箱图片引用 + Pop 叠卡引用 + 好友会话图片引用 + 发送', async ({ browser }) => {
    const { ctx, page, pageErrors, sentMessages } = await bootMobileApp(browser, {
      viewport: { width: 390, height: 844 },
      hasTouch: true,
      colorScheme: 'light',
    });
    try {
      // 进入主会话 chat
      await page.locator('.bot-conv-row').first().tap({ timeout: 4000 });
      await page.waitForTimeout(350);

      // 1. 注入 Pop 单图与 Pop 双图叠卡
      await page.evaluate(async (src) => {
        const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
        const chat = document.getElementById('messages') || document.getElementById('chat');
        const r1 = buildPopArtifactRow({
          items: [{ kind: 'image', name: 'single.png', path: '/tmp/nf-mobile-quote-probe.png', src }],
        }, { ts: Date.now() });
        const r2 = buildPopArtifactRow({
          items: [
            { kind: 'image', name: 'stack-1.png', path: '/tmp/nf-mobile-quote-probe.png', src },
            { kind: 'image', name: 'stack-2.png', path: '/tmp/nf-mobile-quote-probe.png', src },
          ],
        }, { ts: Date.now() });
        chat.append(r1, r2);
      }, TINY_PNG_URI);
      await page.waitForTimeout(250);

      // 点开 Pop 单图 → 进入手机端灯箱画廊 → 点击右上「引用」钮
      await page.locator('#chat .row.pop-artifact').nth(0).locator('.pop-media-flat').tap({ timeout: 4000 });
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });
      if (EVIDENCE_DIR) {
        await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-lightbox-quote-btn.png') });
      }
      await page.locator('.nf-lightbox.on .nf-lightbox-quote').tap({ timeout: 4000 });
      await page.waitForTimeout(300);

      // 断言灯箱关闭、输入框挂载图片引用芯片、零横向溢出
      await expect(page.locator('.nf-lightbox.on')).toHaveCount(0);
      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(0);
      if (EVIDENCE_DIR) {
        await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-chat-quoted-image-chip.png') });
      }

      // 填入文本并发送
      await page.locator('#input-bar textarea').fill('手机端引用图片发送验证');
      await page.locator('#send-btn').tap({ timeout: 4000 });
      await page.waitForTimeout(300);
      await expect(page.locator('#attachment-preview .att-ref')).toHaveCount(0);
      expect(sentMessages.some((m) => (m.references || m.refs || m.quotes || []).length === 1)).toBe(true);

      // 2. Pop 叠卡 footer 引用按钮
      await page.locator('#chat .row.pop-artifact').nth(1).locator('.msg-quote-btn').tap({ timeout: 4000 });
      await page.waitForTimeout(250);
      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      await page.evaluate(async () => { (await import('/js/msgQuote.js')).clearQuote(); });

      // 3. Canvas 图片页签引用
      await page.evaluate(() => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', {
          detail: { id: 'file:/tmp/nf-mobile-quote-probe.png', itemType: 'image', title: 'probe.png', absPath: '/tmp/nf-mobile-quote-probe.png', pinned: true },
        }));
      });
      await page.waitForTimeout(250);
      await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').tap({ timeout: 4000 });
      await page.waitForTimeout(450);
      await page.locator('.mf-strip-chip.on').tap({ timeout: 4000 });
      await page.waitForTimeout(250);
      await page.locator('.mf-strip-chip.is-expanded .mf-strip-quote').tap({ timeout: 4000 });
      await page.waitForTimeout(400);
      await expect(page.locator('#attachment-preview .att-ref')).toHaveCount(1);

      // 4. 好友/群消息图片引用（footer 引用钮 + 灯箱引用钮）
      await page.locator('#mobile-dock .dock-key[data-dock="messages"]').tap({ timeout: 4000 });
      await page.waitForTimeout(350);
      await page.evaluate(async () => {
        const { openChatWithFriend } = await import('/js/messages.js');
        await openChatWithFriend({ userId: 'peer-1', neblinkId: 'peer-1', name: '测试好友', conversationId: 'conv-1' });
      });
      await page.waitForSelector('.fm-msg-quote', { state: 'visible', timeout: 8000 });
      await page.locator('.fm-msg-quote').first().tap({ timeout: 4000 });
      await page.waitForTimeout(250);
      await expect(page.locator('.fm-quote-strip .att-ref[data-ref-type="friend-message"]')).toBeVisible();
      if (EVIDENCE_DIR) {
        await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-messages-quoted-image.png') });
      }
      // 清除后再从好友图片灯箱点引用
      await page.locator('.fm-quote-strip .fm-quote-remove').tap({ timeout: 4000 });
      await expect(page.locator('.fm-quote-strip .att-ref')).toHaveCount(0);
      await page.locator('[data-message-id="101"] .fm-att-media, [data-message-id="101"] .pop-media-flat, [data-message-id="101"] .fm-att').first().tap({ timeout: 4000 });
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });
      await page.locator('.nf-lightbox.on .nf-lightbox-quote').tap({ timeout: 4000 });
      await page.waitForTimeout(250);
      await expect(page.locator('.fm-quote-strip .att-ref[data-ref-type="friend-message"]')).toBeVisible();
      expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(0);
      expect(pageErrors).toEqual([]);
    } finally {
      await ctx.close();
    }
  });

  test('手机端暗色主题 (390x844 dark)：灯箱与好友引用按钮无重叠且零横向溢出', async ({ browser }) => {
    const { ctx, page, pageErrors } = await bootMobileApp(browser, {
      viewport: { width: 390, height: 844 },
      hasTouch: true,
      colorScheme: 'dark',
    });
    try {
      await page.locator('.bot-conv-row').first().tap({ timeout: 4000 });
      await page.waitForTimeout(350);
      await page.evaluate(async (src) => {
        const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
        (document.getElementById('messages') || document.getElementById('chat')).append(buildPopArtifactRow({
          items: [{ kind: 'image', name: 'dark.png', path: '/tmp/nf-mobile-quote-probe.png', src }],
        }, { ts: Date.now() }));
      }, TINY_PNG_URI);
      await page.locator('#chat .row.pop-artifact .pop-media-flat').first().tap({ timeout: 4000 });
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });

      const boxes = await page.evaluate(() => {
        const rectOf = (sel) => {
          const el = document.querySelector(sel);
          if (!el) return null;
          const r = el.getBoundingClientRect();
          return { left: r.left, right: r.right, top: r.top, bottom: r.bottom, w: r.width, h: r.height };
        };
        return {
          quote: rectOf('.nf-lightbox-quote'),
          fav: rectOf('.nf-lightbox-fav'),
          dl: rectOf('.nf-lightbox-opentab'),
          overflowX: document.documentElement.scrollWidth - window.innerWidth,
        };
      });
      expect(boxes.quote && boxes.quote.w >= 44 && boxes.quote.h >= 44).toBe(true);
      expect(boxes.quote.right).toBeLessThanOrEqual(boxes.fav.left);
      expect(boxes.fav.right).toBeLessThanOrEqual(boxes.dl.left);
      expect(boxes.overflowX).toBeLessThanOrEqual(0);
      if (EVIDENCE_DIR) {
        await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-lightbox-quote-dark.png') });
      }
      expect(pageErrors).toEqual([]);
    } finally {
      await ctx.close();
    }
  });

  test('桌面端 (1280x800)：点击图片进灯箱同样支持引用', async ({ browser }) => {
    const { ctx, page, pageErrors } = await bootMobileApp(browser, {
      viewport: { width: 1280, height: 800 },
      hasTouch: false,
      desktop: true,
      colorScheme: 'light',
    });
    try {
      await page.evaluate(async (src) => {
        const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
        (document.getElementById('messages') || document.getElementById('chat')).append(buildPopArtifactRow({
          items: [{ kind: 'image', name: 'desk.png', path: '/tmp/nf-mobile-quote-probe.png', src }],
        }, { ts: Date.now() }));
      }, TINY_PNG_URI);
      await page.locator('#chat .row.pop-artifact .pop-media-flat').first().click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-quote', { state: 'visible', timeout: 8000 });
      await page.locator('.nf-lightbox.on .nf-lightbox-quote').click();
      await page.waitForTimeout(250);
      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toHaveCount(1);
      expect(pageErrors).toEqual([]);
    } finally {
      await ctx.close();
    }
  });
});
