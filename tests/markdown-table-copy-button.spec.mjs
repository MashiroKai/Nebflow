// Regression test & 3-viewport visual evidence for Markdown table copy button.
// Covers:
//   1. Main chat (.bubble.ai) & Canvas Markdown (.canvas-md-viewer) both render .md-table-block > .code-copy-btn.
//   2. Capture-phase delegation works even inside stopPropagation containers (e.g. ask panel).
//   3. Clicking copies clean GFM Markdown (escaping `|`, normalizing `<br>`/whitespace, no button text)
//      + clean HTML table via ClipboardItem when supported, and falls back gracefully to writeText.
//   4. Triggers `.copied` feedback state and restores original label.
//   5. Wide table horizontal scroll keeps copy button pinned at outer top-right without drifting or covering <th>.
//   6. Desktop light (1440x900), Desktop dark (1440x900), Mobile (390x844) have zero horizontal overflow.

import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = process.env.TABLE_COPY_EVIDENCE
  || resolve('D:/stand/stand/.stand/tmp/markdown-table-copy-button-20261210/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const SAMPLE_MD = [
  '### 接口对比表',
  '',
  '| 字段 | 说明 | 对齐 | 示例 |',
  '| :--- | :--- | :---: | ---: |',
  '| `pipe` | 包含 \\| 竖线 | middle | 100 |',
  '| `multi` | 第一行<br>第二行 | center | 200 |',
  '',
  '### 宽表格横向滚动验证',
  '',
  '| Col1_Identifier | Col2_Endpoint | Col3_Method | Col4_PayloadSize | Col5_LatencyMs | Col6_Status | Col7_RegionZone | Col8_TraceChecksum |',
  '| --- | --- | --- | --- | --- | --- | --- | --- |',
  '| req-0001-alpha | /api/v2/sessions/stream/events | POST | 128492 bytes | 42.7 ms | 200 OK | cn-hangzhou-az1 | sha256:9f86d081884c7d659a2feaa0c55ad015 |',
  '| req-0002-beta | /api/v2/canvas/documents/render | GET | 892104 bytes | 118.4 ms | 200 OK | us-west-2b | sha256:4b227777d4dd1fc61c6f884f48641d02 |',
  '',
  '```js',
  'console.log("code block copy parity");',
  '```',
].join('\n');

const EXPECTED_GFM = [
  '| 字段 | 说明 | 对齐 | 示例 |',
  '| --- | --- | --- | --- |',
  '| pipe | 包含 \\| 竖线 | middle | 100 |',
  '| multi | 第一行 第二行 | center | 200 |',
].join('\n');

const MATRIX = [
  { name: 'desktop-light', width: 1440, height: 900, hasTouch: false, theme: 'light' },
  { name: 'desktop-dark', width: 1440, height: 900, hasTouch: false, theme: 'dark' },
  { name: 'mobile-light', width: 390, height: 844, hasTouch: true, theme: 'light' },
];

const browser = await loadPlaywright().mod.chromium.launch({ headless: true });

try {
  for (const cfg of MATRIX) {
    const context = await browser.newContext({
      viewport: { width: cfg.width, height: cfg.height },
      hasTouch: cfg.hasTouch,
      colorScheme: cfg.theme,
      reducedMotion: 'reduce',
    });

    try {
      const s = await createSession(
        { newPage: () => context.newPage() },
        { width: cfg.width, height: cfg.height, baseURL: 'https://stand.test/' },
      );
      const { page } = s;

      // Stub navigator.clipboard before boot so both write() and writeText() are observable
      await page.addInitScript(() => {
        window.__clipCalls = [];
        window.__clipMode = 'rich';
        const stubClipboard = {
          async write(items) {
            if (window.__clipMode === 'throw-write') {
              throw new Error('simulated write error');
            }
            const record = { kind: 'write', types: {} };
            for (const item of items) {
              for (const t of item.types) {
                const blob = await item.getType(t);
                record.types[t] = await blob.text();
              }
            }
            window.__clipCalls.push(record);
          },
          async writeText(text) {
            window.__clipCalls.push({ kind: 'writeText', text });
          },
        };
        Object.defineProperty(navigator, 'clipboard', {
          value: stubClipboard,
          configurable: true,
        });
      });

      await s.boot({ messages: [] });
      await page.evaluate((theme) => {
        document.documentElement.setAttribute('data-theme', theme);
      }, cfg.theme);

      if (cfg.hasTouch) {
        await page.evaluate(async () => {
          const { focusMobileChatDock } = await import('/js/mobile/navController.js');
          focusMobileChatDock();
        });
        await page.waitForTimeout(200);
      }

      // 1. Render in main chat (#chat) + also include a plain non-Markdown layout table
      await page.evaluate(async (md) => {
        const chat = document.querySelector('#chat');
        chat.replaceChildren();
        const { renderMarkdownWithMath } = await import('/js/utils.js');
        const row = document.createElement('div');
        row.className = 'row ai';
        const bubble = document.createElement('div');
        bubble.className = 'bubble ai';
        bubble.innerHTML = renderMarkdownWithMath(md, false);
        row.append(bubble);
        chat.append(row);

        // Plain non-markdown table should NOT get a copy button
        const layoutTable = document.createElement('table');
        layoutTable.id = 'plain-layout-table';
        layoutTable.innerHTML = '<tr><td>layout</td></tr>';
        chat.append(layoutTable);
      }, SAMPLE_MD);

      // Verify structure in chat
      const chatCheck = await page.evaluate(() => {
        const blocks = document.querySelectorAll('#chat .md-table-block');
        const buttons = document.querySelectorAll('#chat .md-table-block > .code-copy-btn.md-table-copy-btn');
        const plainBtn = document.querySelector('#plain-layout-table .code-copy-btn');
        return {
          blockCount: blocks.length,
          btnCount: buttons.length,
          hasPlainBtn: !!plainBtn,
          docScroll: document.documentElement.scrollWidth,
          winInner: window.innerWidth,
        };
      });
      assert.equal(chatCheck.blockCount, 2, `${cfg.name}: expected 2 table blocks in chat`);
      assert.equal(chatCheck.btnCount, 2, `${cfg.name}: expected 2 table copy buttons in chat`);
      assert.equal(chatCheck.hasPlainBtn, false, `${cfg.name}: plain layout table must not have copy button`);
      assert.ok(
        chatCheck.docScroll <= chatCheck.winInner,
        `${cfg.name} chat overflow: ${chatCheck.docScroll} > ${chatCheck.winInner}`,
      );

      // Verify button stays pinned during horizontal scroll & does not overlap <th>
      const scrollGeom = await page.evaluate(() => {
        const block = document.querySelectorAll('#chat .md-table-block')[1];
        const wrap = block.querySelector('.md-table-wrap');
        const btn = block.querySelector('.code-copy-btn');
        const th = block.querySelector('th');
        const beforeBtn = btn.getBoundingClientRect();
        const thRect = th.getBoundingClientRect();
        const maxScroll = wrap.scrollWidth - wrap.clientWidth;
        wrap.scrollLeft = Math.min(180, maxScroll);
        const afterBtn = btn.getBoundingClientRect();
        const afterScrollLeft = wrap.scrollLeft;
        wrap.scrollLeft = 0;
        return {
          scrollable: maxScroll > 10,
          afterScrollLeft,
          beforeRight: beforeBtn.right,
          afterRight: afterBtn.right,
          beforeTop: beforeBtn.top,
          afterTop: afterBtn.top,
          btnBottom: beforeBtn.bottom,
          thTop: thRect.top,
        };
      });
      assert.ok(scrollGeom.scrollable, `${cfg.name}: wide table should be horizontally scrollable`);
      assert.ok(scrollGeom.afterScrollLeft > 0, `${cfg.name}: scrollLeft should advance`);
      assert.ok(
        Math.abs(scrollGeom.afterRight - scrollGeom.beforeRight) < 1,
        `${cfg.name}: button right drifted on scroll (${scrollGeom.beforeRight} -> ${scrollGeom.afterRight})`,
      );
      assert.ok(
        Math.abs(scrollGeom.afterTop - scrollGeom.beforeTop) < 1,
        `${cfg.name}: button top drifted on scroll (${scrollGeom.beforeTop} -> ${scrollGeom.afterTop})`,
      );
      assert.ok(
        scrollGeom.btnBottom <= scrollGeom.thTop + 1,
        `${cfg.name}: button overlaps header (${scrollGeom.btnBottom} > ${scrollGeom.thTop})`,
      );

      // Test rich clipboard copy on first table in chat
      const firstChatBtn = page.locator('#chat .md-table-block .code-copy-btn').first();
      if (!cfg.hasTouch) {
        await page.locator('#chat .md-table-block').first().hover();
      }
      await firstChatBtn.click();
      await page.waitForFunction(() => {
        const btn = document.querySelector('#chat .md-table-block .code-copy-btn');
        return btn && btn.classList.contains('copied');
      }, { timeout: 3000 });

      const richResult = await page.evaluate(() => {
        const btn = document.querySelector('#chat .md-table-block .code-copy-btn');
        return {
          calls: window.__clipCalls,
          hasCopiedClass: btn.classList.contains('copied'),
          label: btn.querySelector('span')?.textContent,
        };
      });
      assert.equal(richResult.calls.length, 1, `${cfg.name}: expected 1 clipboard call`);
      assert.equal(richResult.calls[0].kind, 'write', `${cfg.name}: expected ClipboardItem write`);
      assert.equal(richResult.calls[0].types['text/plain'], EXPECTED_GFM, `${cfg.name}: GFM mismatch`);
      assert.ok(
        richResult.calls[0].types['text/html'].includes('<table><thead><tr><th>字段</th>'),
        `${cfg.name}: clean HTML table missing`,
      );
      assert.ok(
        !richResult.calls[0].types['text/html'].includes('code-copy-btn'),
        `${cfg.name}: HTML table leaked copy button`,
      );
      assert.equal(richResult.hasCopiedClass, true, `${cfg.name}: missing .copied class`);

      // Test graceful fallback to writeText when clipboard.write throws
      await page.evaluate(() => {
        window.__clipCalls = [];
        window.__clipMode = 'throw-write';
      });
      await firstChatBtn.click();
      await page.waitForFunction(() => window.__clipCalls.length > 0, { timeout: 3000 });
      const fallbackResult = await page.evaluate(() => window.__clipCalls);
      assert.equal(fallbackResult.length, 1, `${cfg.name}: fallback writeText not called`);
      assert.equal(fallbackResult[0].kind, 'writeText');
      assert.equal(fallbackResult[0].text, EXPECTED_GFM);

      // Test capture-phase delegation inside a stopPropagation panel (Ask panel contract)
      await page.evaluate(async (md) => {
        window.__clipCalls = [];
        window.__clipMode = 'rich';
        const { renderMarkdownWithMath } = await import('/js/utils.js');
        const trap = document.createElement('div');
        trap.id = 'ask-stop-prop-trap';
        trap.addEventListener('click', (e) => e.stopPropagation());
        trap.innerHTML = renderMarkdownWithMath(md, false);
        document.body.append(trap);
      }, '| A | B |\n| --- | --- |\n| 1 | 2 |');
      await page.locator('#ask-stop-prop-trap .md-table-copy-btn').click({ force: true });
      await page.waitForFunction(() => window.__clipCalls.length > 0, { timeout: 3000 });
      const trapCalls = await page.evaluate(() => {
        const len = window.__clipCalls.length;
        const plain = window.__clipCalls[0]?.types?.['text/plain'] || '';
        document.querySelector('#ask-stop-prop-trap')?.remove();
        return { len, plain };
      });
      assert.equal(trapCalls.len, 1, `${cfg.name}: capture-phase delegation failed inside stopPropagation trap`);
      assert.equal(trapCalls.plain, '| A | B |\n| --- | --- |\n| 1 | 2 |');

      // 2. Open Canvas Markdown document and verify table copy button there too
      await page.evaluate((md) => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', {
          detail: {
            id: 'file:/tmp/table-copy-test.md',
            itemType: 'markdown',
            title: 'table-copy-test.md',
            content: md,
            absPath: '/tmp/table-copy-test.md',
            pinned: true,
            size: md.length,
          },
        }));
      }, SAMPLE_MD);

      await page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer .md-table-block .code-copy-btn', {
        state: 'attached',
        timeout: 10000,
      });

      const canvasCheck = await page.evaluate(() => {
        const viewer = document.querySelector('.canvas-tab-pane.active .canvas-md-viewer');
        const blocks = viewer.querySelectorAll('.md-table-block');
        const btns = viewer.querySelectorAll('.md-table-block > .code-copy-btn.md-table-copy-btn');
        return {
          blockCount: blocks.length,
          btnCount: btns.length,
          docScroll: document.documentElement.scrollWidth,
          winInner: window.innerWidth,
        };
      });
      assert.equal(canvasCheck.blockCount, 2, `${cfg.name}: expected 2 table blocks in canvas`);
      assert.equal(canvasCheck.btnCount, 2, `${cfg.name}: expected 2 table copy buttons in canvas`);
      assert.ok(
        canvasCheck.docScroll <= canvasCheck.winInner,
        `${cfg.name} canvas overflow: ${canvasCheck.docScroll} > ${canvasCheck.winInner}`,
      );

      // Capture visual evidence screenshot:
      // On desktop, show main chat + canvas side-by-side with hovered table button visible;
      // On mobile, switch to main chat dock so the table + always-visible button are in view.
      if (cfg.hasTouch) {
        await page.evaluate(async () => {
          const { focusMobileChatDock } = await import('/js/mobile/navController.js');
          focusMobileChatDock();
        });
        await page.waitForTimeout(200);
        const mobVis = await page.evaluate(() => {
          const btn = document.querySelector('#chat .md-table-block .code-copy-btn');
          return btn ? getComputedStyle(btn).opacity : '0';
        });
        assert.equal(mobVis, '1', `${cfg.name}: mobile table copy button must be visible without hover`);
      } else {
        await page.locator('#chat .md-table-block').first().hover();
        await page.waitForTimeout(200);
      }

      await page.screenshot({ path: join(EVIDENCE_DIR, `${cfg.name}.png`) });
      console.log(`PASS ${cfg.name} -> ${join(EVIDENCE_DIR, `${cfg.name}.png`)}`);
    } finally {
      await context.close();
    }
  }
} finally {
  await browser.close();
}
