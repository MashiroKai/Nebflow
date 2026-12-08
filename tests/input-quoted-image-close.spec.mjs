import { test, expect } from '@playwright/test';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const REPO_ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const HARNESS_PATH = '/tests/fixtures/quote-message/harness.html';
const EVIDENCE_DIR = process.env.EVIDENCE_DIR
  || 'D:/stand/stand/.stand/tmp/input-quoted-image-close-20261208/evidence';

const TINY_PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';
const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

let port;
let server;

test.beforeAll(async () => {
  fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
  server = http.createServer((req, res) => {
    const p = decodeURIComponent((req.url || '/').split('?')[0]);
    const file = path.join(REPO_ROOT, p === '/' ? HARNESS_PATH : p);
    if (fs.existsSync(file) && fs.statSync(file).isFile()) {
      res.writeHead(200, { 'Content-Type': MIME[path.extname(file)] || 'application/octet-stream' });
      res.end(fs.readFileSync(file));
    } else {
      res.writeHead(404);
      res.end('not found');
    }
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  port = server.address().port;
  if ([6138, 8080, 8097].includes(port)) throw new Error(`protected port selected: ${port}`);
});

test.afterAll(async () => {
  if (server) await new Promise((resolve) => server.close(resolve));
});

async function openHarness(browser, { viewport, hasTouch = false, mobileLayer = false } = {}) {
  const context = await browser.newContext({ viewport, hasTouch, deviceScaleFactor: 1 });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e)));
  await page.goto(`http://127.0.0.1:${port}${HARNESS_PATH}`);
  await page.waitForFunction(() => window.__ready === true);
  if (mobileLayer) {
    await page.evaluate(() => document.body.classList.add('mobile-layer'));
  }
  return { context, page, pageErrors };
}

test.describe('输入框引用图片关闭回归（双端同交付）', () => {
  test('桌面端：引用带图片消息 → 关闭前截图 → 点击 × 干净关闭 → 关闭后截图', async ({ browser }) => {
    const { context, page, pageErrors } = await openHarness(browser, {
      viewport: { width: 1280, height: 800 },
    });
    try {
      await page.evaluate((src) => window.__renderPopArtifact([
        { kind: 'image', name: 'chart.png', path: '/tmp/chart.png', src },
      ], 'desk-img'), TINY_PNG);
      await page.waitForSelector('.row.pop-artifact[data-test-pop="desk-img"] .msg-quote-btn');
      await page.click('.row.pop-artifact[data-test-pop="desk-img"] .msg-quote-btn');

      const chip = page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]');
      await expect(chip).toBeVisible();
      await page.waitForTimeout(250);
      await expect(chip.locator('.nf-qicon.is-thumb img')).toBeVisible();

      const beforeMetrics = await page.evaluate(() => {
        const rm = document.querySelector('#attachment-preview .att-ref .fm-quote-remove');
        const r = rm.getBoundingClientRect();
        const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
        return {
          width: r.width,
          height: r.height,
          hitIsRm: hit === rm || rm.contains(hit),
        };
      });
      expect(beforeMetrics.hitIsRm).toBe(true);

      await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-quoted-image-before.png') });

      await chip.locator('.fm-quote-remove').click();
      await expect(chip).toHaveCount(0);

      const remaining = await page.evaluate(async () => {
        const { default: state } = await import('/src/main/resources/web/js/state.js');
        return state.getActiveView().pendingAttachments.length;
      });
      expect(remaining).toBe(0);

      await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-quoted-image-after.png') });
      expect(pageErrors).toEqual([]);
    } finally {
      await context.close();
    }
  });

  test('手机端：引用带图片消息 → 44px 触控热区 → 关闭前截图 → 点击 × 干净关闭 → 关闭后截图', async ({ browser }) => {
    const { context, page, pageErrors } = await openHarness(browser, {
      viewport: { width: 390, height: 844 },
      hasTouch: true,
      mobileLayer: true,
    });
    try {
      await page.evaluate((src) => window.__renderPopArtifact([
        { kind: 'image', name: 'mobile-photo.png', path: '/tmp/mobile-photo.png', src },
      ], 'mob-img'), TINY_PNG);
      await page.waitForSelector('.row.pop-artifact[data-test-pop="mob-img"] .msg-quote-btn');
      await page.tap('.row.pop-artifact[data-test-pop="mob-img"] .msg-quote-btn');

      const chip = page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]');
      await expect(chip).toBeVisible();
      await page.waitForTimeout(250);

      const mobileMetrics = await page.evaluate(() => {
        const c = document.querySelector('#attachment-preview .att-ref[data-ref-type="chat-message"]');
        const rm = c.querySelector('.fm-quote-remove');
        const cr = c.getBoundingClientRect();
        const rr = rm.getBoundingClientRect();
        const afterStyle = getComputedStyle(rm, '::after');
        return {
          chipHeight: Math.round(cr.height),
          rmWidth: Math.round(rr.width),
          rmHeight: Math.round(rr.height),
          afterInset: afterStyle.inset,
        };
      });
      expect(mobileMetrics.chipHeight).toBe(44);
      expect(mobileMetrics.rmWidth).toBe(22);
      expect(mobileMetrics.rmHeight).toBe(22);

      await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-quoted-image-before.png') });

      await chip.locator('.fm-quote-remove').tap();
      await expect(chip).toHaveCount(0);

      await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-quoted-image-after.png') });
      expect(pageErrors).toEqual([]);
    } finally {
      await context.close();
    }
  });

  test('纯文本 / 单图 / 多图 / 图文混合引用均一次干净关闭，且草稿同步不复活', async ({ browser }) => {
    const { context, page, pageErrors } = await openHarness(browser, {
      viewport: { width: 1280, height: 800 },
    });
    try {
      await page.evaluate(async (src) => {
        const { startQuote } = await import('/src/main/resources/web/js/msgQuote.js');
        const { default: state } = await import('/src/main/resources/web/js/state.js');
        const view = state.getActiveView();
        view.sessionId = 'sess-close-test';

        // 1. 纯文本
        startQuote({ kind: 'text', messageId: 'm-txt', sessionId: 'sess-close-test', senderRole: 'assistant', senderName: 'Agent', text: '纯文本消息' });
        // 2. 单张图片
        startQuote({ kind: 'image', messageId: 'm-img1', sessionId: 'sess-close-test', senderRole: 'user', senderName: '我', fileName: 'one.png', path: '/tmp/one.png', attachments: [{ type: 'image', name: 'one.png', path: '/tmp/one.png', preview: src }] });
        // 3. 多图叠卡单张 + 图文混合
        startQuote({ kind: 'image', messageId: 'm-img2', sessionId: 'sess-close-test', senderRole: 'assistant', senderName: 'Agent', fileName: 'two.png', path: '/tmp/two.png', itemIndex: 0, itemTotal: 2, attachments: [{ type: 'image', name: 'two.png', path: '/tmp/two.png', preview: src }] });
        startQuote({ kind: 'text', messageId: 'm-mix', sessionId: 'sess-close-test', senderRole: 'user', senderName: '我', text: '带图说明', attachments: [{ type: 'image', name: 'mix.png', path: '/tmp/mix.png', preview: src }] });
      }, TINY_PNG);

      const chips = page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]');
      await expect(chips).toHaveCount(4);

      for (let expected = 3; expected >= 0; expected -= 1) {
        await chips.first().locator('.fm-quote-remove').click();
        await expect(chips).toHaveCount(expected);
      }

      // 校验草稿存储已同步清理，刷新/重恢复不复活
      const draftCheck = await page.evaluate(async () => {
        const { default: state } = await import('/src/main/resources/web/js/state.js');
        const { getLsDraftsKey } = await import('/src/main/resources/web/js/state.js');
        const { restoreInputDraft } = await import('/src/main/resources/web/js/sidebar.js');
        await new Promise((r) => setTimeout(r, 80));
        const raw = localStorage.getItem(getLsDraftsKey());
        const parsed = raw ? JSON.parse(raw) : {};
        const view = state.getActiveView();
        restoreInputDraft('sess-close-test', view);
        await new Promise((r) => setTimeout(r, 80));
        return {
          inMemoryDraft: state.sessionInputDrafts['sess-close-test'] || null,
          storedDraft: parsed['sess-close-test'] || null,
          pendingAfterRestore: view.pendingAttachments.length,
          domChipsAfterRestore: document.querySelectorAll('#attachment-preview .att-ref').length,
        };
      });

      expect(draftCheck.inMemoryDraft).toBeNull();
      expect(draftCheck.storedDraft).toBeNull();
      expect(draftCheck.pendingAfterRestore).toBe(0);
      expect(draftCheck.domChipsAfterRestore).toBe(0);
      expect(pageErrors).toEqual([]);
    } finally {
      await context.close();
    }
  });
});
