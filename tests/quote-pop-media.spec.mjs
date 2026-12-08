import { test, expect } from '@playwright/test';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const REPO_ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const HARNESS_PATH = '/tests/fixtures/quote-message/harness.html';
const TINY_PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';

let port;
const servers = [];

function freePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.listen(0, '127.0.0.1', () => {
      const p = srv.address().port;
      srv.close(() => {
        if ([6138, 8080, 8097].includes(p)) reject(new Error(`protected port selected: ${p}`));
        else resolve(p);
      });
    });
    srv.on('error', reject);
  });
}

function startStaticServer(p, dir) {
  const script = `import functools, http.server, sys, threading\nhandler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=sys.argv[2])\nserver = http.server.ThreadingHTTPServer(('127.0.0.1', int(sys.argv[1])), handler)\nthread = threading.Thread(target=server.serve_forever)\nthread.start()\nprint('ready', flush=True)\nsys.stdin.readline()\nserver.shutdown()\nthread.join()\nserver.server_close()`;
  return spawn('python3', ['-u', '-c', script, String(p), dir], { stdio: ['pipe', 'pipe', 'ignore'] });
}

function serverReady(server) {
  return new Promise((resolve, reject) => {
    server.stdout.once('data', resolve);
    server.once('error', reject);
    server.once('exit', code => reject(new Error(`server exited before ready: ${code}`)));
  });
}

test.beforeAll(async () => {
  expect(fs.existsSync(path.join(REPO_ROOT, HARNESS_PATH.replace(/^\//, '')))).toBe(true);
  port = await freePort();
  const server = startStaticServer(port, REPO_ROOT);
  servers.push(server);
  await serverReady(server);
});

test.afterAll(async () => {
  for (const server of servers) {
    const exited = new Promise(resolve => server.once('exit', resolve));
    server.stdin.end('quit\n');
    await exited;
    expect(() => process.kill(server.pid, 0)).toThrow();
    const probe = net.createServer();
    await new Promise((resolve, reject) => {
      probe.once('error', reject);
      probe.listen(port, '127.0.0.1', () => probe.close(resolve));
    });
  }
});

async function newPage(browser, opts = {}) {
  const context = await browser.newContext({
    viewport: opts.viewport || { width: 1200, height: 900 },
    hasTouch: Boolean(opts.hasTouch),
  });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', e => pageErrors.push(String(e)));
  await page.goto(`http://127.0.0.1:${port}${HARNESS_PATH}`);
  await page.waitForFunction(() => window.__ready === true);
  if (opts.mobileLayer) {
    await page.evaluate(() => document.body.classList.add('mobile-layer'));
  }
  return { context, page, pageErrors };
}

test.describe('Pop 媒体与文件卡引用回归', () => {
  test('实时 Pop 单图（含 remotePath/src 兜底）：右键菜单与 footer 引用钮均可用并完整发送', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    try {
      const popId = await page.evaluate((src) => window.__renderPopArtifact([
        { kind: 'image', name: 'chart.png', path: '/tmp/chart.png', src },
      ], 'single-img'), TINY_PNG);
      expect(popId).toBeTruthy();

      await page.waitForSelector('.row.pop-artifact[data-test-pop="single-img"] .msg-quote-btn');

      // 桌面右键单图面 → 出「引用」菜单 → 挂入 #attachment-preview
      await page.locator('.row.pop-artifact[data-test-pop="single-img"] .pop-media-flat').click({ button: 'right' });
      const quoteMenuBtn = page.locator('.fm-context-menu button', { hasText: /引用|Quote/i });
      await expect(quoteMenuBtn).toBeVisible();
      await quoteMenuBtn.click();

      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toBeVisible();
      const strip = await page.evaluate(() => window.__quoteStripState());
      expect(strip.hidden).toBe(false);
      expect(strip.chipText).toContain('chart.png');

      const pending = await page.evaluate(async () => {
        const { default: state } = await import('/src/main/resources/web/js/state.js');
        const { quoteAttsOf } = await import('/src/main/resources/web/js/msgQuote.js');
        return quoteAttsOf(state.getActiveView().pendingAttachments);
      });
      expect(pending).toHaveLength(1);
      expect(pending[0].source.messageId).toBe(popId);
      expect(pending[0].content.attachments[0]).toMatchObject({
        type: 'image',
        name: 'chart.png',
        path: '/tmp/chart.png',
      });

      // 发送后气泡上方渲染引用块且可跳转高亮
      const sentId = await page.evaluate(() => window.__sendPendingQuoted('看这张 Pop 图', 'cm-pop-single'));
      const blocks = await page.evaluate((id) => window.__quoteBlocksOn(id), sentId);
      expect(blocks).toHaveLength(1);
      expect(blocks[0].refMessageId).toBe(popId);
      expect(blocks[0].jump).toBe('ready');

      await page.locator(`.row[data-msg-id="${sentId}"] .msg-quote-block`).click();
      await expect(page.locator(`.row[data-msg-id="${popId}"]`)).toHaveClass(/quote-target-flash/);

      // remotePath/src 兜底（无本地 path）同样可建行并引用
      const remotePopId = await page.evaluate((src) => window.__renderPopArtifact([
        { kind: 'image', name: 'remote.png', remotePath: 'D:\\remote\\remote.png', src },
      ], 'remote-img'), TINY_PNG);
      expect(remotePopId).toBeTruthy();
      await page.locator('.row.pop-artifact[data-test-pop="remote-img"] .msg-quote-btn').click();
      const order = await page.evaluate(() => window.__pendingQuoteOrder());
      expect(order.some(x => x.messageId === remotePopId && x.excerpt.includes('remote.png'))).toBe(true);

      expect(pageErrors).toEqual([]);
    } finally {
      await context.close();
    }
  });

  test('实时 Pop 多图叠卡：收起态整组引用 + 展开态右键/按钮单张引用', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    try {
      const stackId = await page.evaluate((src) => window.__renderPopArtifact([
        { kind: 'image', name: 'img1.png', path: '/tmp/img1.png', src },
        { kind: 'image', name: 'img2.png', path: '/tmp/img2.png', src },
        { kind: 'image', name: 'img3.png', path: '/tmp/img3.png', src },
      ], 'stack-img'), TINY_PNG);
      expect(stackId).toBeTruthy();

      const rowLoc = page.locator('.row.pop-artifact[data-test-pop="stack-img"]');
      await expect(rowLoc.locator('.msg-quote-btn')).toBeVisible();

      // ① 收起态右键叠卡 → 引用整组
      await rowLoc.locator('.pop-stack-view').click({ button: 'right' });
      await page.locator('.fm-context-menu button', { hasText: /引用|Quote/i }).click();
      let pending = await page.evaluate(async () => {
        const { default: state } = await import('/src/main/resources/web/js/state.js');
        const { quoteAttsOf } = await import('/src/main/resources/web/js/msgQuote.js');
        return quoteAttsOf(state.getActiveView().pendingAttachments);
      });
      expect(pending).toHaveLength(1);
      expect(pending[0].content.attachments).toHaveLength(3);

      // 清除后再测展开态单张引用
      await page.evaluate(async () => {
        const { clearQuote } = await import('/src/main/resources/web/js/msgQuote.js');
        clearQuote();
      });

      // ② 展开叠卡
      await rowLoc.locator('.pop-stack-area > .pill').click();
      await expect(rowLoc.locator('.pop-expand-view')).toHaveClass(/show/);

      // 右键第 2 张展开卡（index 1）
      await rowLoc.locator('.pop-expanded-card').nth(1).locator('.media-layer').click({ button: 'right' });
      await page.locator('.fm-context-menu button', { hasText: /引用|Quote/i }).click();

      // 点击第 3 张展开卡 footer 引用按钮（index 2）
      await rowLoc.locator('.pop-expanded-card').nth(2).locator('.msg-quote-item-btn').click();

      pending = await page.evaluate(async () => {
        const { default: state } = await import('/src/main/resources/web/js/state.js');
        const { quoteAttsOf } = await import('/src/main/resources/web/js/msgQuote.js');
        return quoteAttsOf(state.getActiveView().pendingAttachments);
      });
      expect(pending).toHaveLength(2);
      expect(pending[0].content.itemIndex).toBe(1);
      expect(pending[0].content.itemTotal).toBe(3);
      expect(pending[0].content.attachments).toHaveLength(1);
      expect(pending[0].content.attachments[0].name).toBe('img2.png');
      expect(pending[1].content.itemIndex).toBe(2);
      expect(pending[1].content.itemTotal).toBe(3);
      expect(pending[1].content.attachments[0].name).toBe('img3.png');

      // 发送后两条单张引用牌均落入气泡上方并可跳转
      const sentId = await page.evaluate(() => window.__sendPendingQuoted('对比第2和第3张', 'cm-pop-stack'));
      const blocks = await page.evaluate((id) => window.__quoteBlocksOn(id), sentId);
      expect(blocks).toHaveLength(2);
      expect(blocks.every(b => b.refMessageId === stackId && b.jump === 'ready')).toBe(true);

      expect(pageErrors).toEqual([]);
    } finally {
      await context.close();
    }
  });

  test('实时 Pop 文件卡右键菜单含引用项 + nf-hide-main-non-report 下不误杀非文本行', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    try {
      await page.evaluate(() => document.documentElement.classList.add('nf-hide-main-non-report'));
      const filePopId = await page.evaluate(() => window.__renderPopArtifact([
        { kind: 'file', name: 'audit.pdf', path: '/tmp/audit.pdf', ext: 'pdf', size: 2048 },
      ], 'pop-file'));
      expect(filePopId).toBeTruthy();

      const fileCard = page.locator('.row.pop-artifact[data-test-pop="pop-file"] .file-card');
      await fileCard.click({ button: 'right' });

      const quoteMenuBtn = page.locator('.fm-context-menu button', { hasText: /引用|Quote/i });
      await expect(quoteMenuBtn).toBeVisible();
      await quoteMenuBtn.click();

      const order = await page.evaluate(() => window.__pendingQuoteOrder());
      expect(order).toHaveLength(1);
      expect(order[0].messageId).toBe(filePopId);
      expect(order[0].excerpt).toContain('audit.pdf');

      expect(pageErrors).toEqual([]);
    } finally {
      await context.close();
    }
  });

  test('手机端（390×844 mobile-layer）：Pop 单图与文件卡 footer 引用按钮可用', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser, {
      viewport: { width: 390, height: 844 },
      hasTouch: true,
      mobileLayer: true,
    });
    try {
      const popId = await page.evaluate((src) => window.__renderPopArtifact([
        { kind: 'image', name: 'mobile-shot.png', path: '/tmp/mobile-shot.png', src },
      ], 'mobile-img'), TINY_PNG);

      const quoteBtn = page.locator(`.row[data-msg-id="${popId}"] .msg-quote-btn`);
      await expect(quoteBtn).toBeVisible();
      await quoteBtn.click();

      await expect(page.locator('#attachment-preview .att-ref[data-ref-type="chat-message"]')).toBeVisible();
      const strip = await page.evaluate(() => window.__quoteStripState());
      expect(strip.hidden).toBe(false);
      expect(strip.chipText).toContain('mobile-shot.png');

      expect(pageErrors).toEqual([]);
    } finally {
      await context.close();
    }
  });

  test('历史重放态：Pop 工具消息重放后带 -pop 行可右键/按钮引用且可跳转', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    try {
      const popJson = JSON.stringify({
        items: [
          { kind: 'image', name: 'hist-a.png', path: '/tmp/hist-a.png', src: TINY_PNG },
          { kind: 'image', name: 'hist-b.png', path: '/tmp/hist-b.png', src: TINY_PNG },
        ],
      });
      const ids = await page.evaluate((payload) => window.__renderHistory([
        { type: 'tool', label: 'Pop', summary: '2 images', content: '___POP_JSON___' + payload, isError: false, timestamp: 1700000000000 },
      ]), popJson);

      const popRowId = ids.find(id => typeof id === 'string' && id.endsWith('-pop'));
      expect(popRowId).toBeTruthy();

      const popRow = page.locator(`.row.pop-artifact[data-msg-id="${popRowId}"]`);
      await expect(popRow.locator('.msg-quote-btn')).toBeVisible();

      // 重放态右键触发引用
      await popRow.locator('.pop-stack-view').click({ button: 'right' });
      await page.locator('.fm-context-menu button', { hasText: /引用|Quote/i }).click();

      const order = await page.evaluate(() => window.__pendingQuoteOrder());
      expect(order).toHaveLength(1);
      expect(order[0].messageId).toBe(popRowId);

      expect(pageErrors).toEqual([]);
    } finally {
      await context.close();
    }
  });
});
