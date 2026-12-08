// Dual-platform (Mobile 390x844 + Desktop 1440x900, Light + Dark) horizontal overflow lock regression test.
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = process.env.OVERFLOW_LOCK_EVIDENCE
  || resolve('D:/stand/stand/.stand/tmp/mobile-horizontal-overflow-lock-20261208/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const WIDE_TABLE_MD = [
  '| Col1_Identifier | Col2_Endpoint | Col3_Method | Col4_PayloadSize | Col5_LatencyMs | Col6_Status | Col7_RegionZone | Col8_TraceChecksum |',
  '| --- | --- | --- | --- | --- | --- | --- | --- |',
  '| req-0001-alpha | /api/v2/sessions/stream/events | POST | 128492 bytes | 42.7 ms | 200 OK | cn-hangzhou-az1 | sha256:9f86d081884c7d659a2feaa0c55ad015 |',
  '| req-0002-beta | /api/v2/canvas/documents/render | GET | 892104 bytes | 118.4 ms | 200 OK | us-west-2b | sha256:4b227777d4dd1fc61c6f884f48641d02 |',
].join('\n');

const LONG_UNBROKEN_MD = [
  'URL: https://stand.internal.example.com/very/long/unbroken/path/segment_alpha_beta_gamma_delta_epsilon_zeta_eta_theta_iota_kappa_lambda_mu_nu/artifact_bundle_v20261208.tar.gz',
  '',
  'Path: `/Users/administrator/workspace/stand-monorepo/packages/subsystems/deep/nested/directory/without_any_spaces/horizontal_overflow_lock_verification_target.scala`',
].join('\n');

const WIDE_PRE_MD = [
  '```javascript',
  'const veryLongUnbrokenConfigurationPipeline = { endpoint: "https://api.example.com/v2/stream/events/dispatch/unbroken_identifier_string_for_horizontal_scroll_test", timeoutMs: 30000, retryBackoffFactor: 1.5 };',
  '```',
].join('\n');

const COMBINED_MD = `# Horizontal Overflow Lock\n\n${WIDE_TABLE_MD}\n\n${LONG_UNBROKEN_MD}\n\n${WIDE_PRE_MD}\n`;

const MATRIX = [
  { name: 'mobile-light', width: 390, height: 844, hasTouch: true, theme: 'light', mobileShot: 'canvas' },
  { name: 'mobile-dark', width: 390, height: 844, hasTouch: true, theme: 'dark', mobileShot: 'chat' },
  { name: 'desktop-light', width: 1440, height: 900, hasTouch: false, theme: 'light', mobileShot: null },
  { name: 'desktop-dark', width: 1440, height: 900, hasTouch: false, theme: 'dark', mobileShot: null },
];

const browser = await loadPlaywright().mod.chromium.launch({ headless: true });
const failures = [];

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
      await s.boot({ messages: [] });
      await page.evaluate((theme) => {
        document.documentElement.setAttribute('data-theme', theme);
      }, cfg.theme);

      // 1. Inject rich markdown into main chat (#chat)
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
      }, COMBINED_MD);

      // Verify Chat metrics
      const chatMetrics = await page.evaluate(() => {
        const docScroll = document.documentElement.scrollWidth;
        const winInner = window.innerWidth;
        const chat = document.querySelector('#chat');
        const bubble = chat.querySelector('.bubble.ai');
        const wrap = bubble.querySelector('.md-table-wrap');
        const pre = bubble.querySelector('pre');
        const wrapBefore = wrap ? wrap.scrollLeft : -1;
        if (wrap) wrap.scrollLeft = 40;
        const wrapAfter = wrap ? wrap.scrollLeft : -1;
        if (wrap) wrap.scrollLeft = 0;
        const preBefore = pre ? pre.scrollLeft : -1;
        if (pre) pre.scrollLeft = 40;
        const preAfter = pre ? pre.scrollLeft : -1;
        if (pre) pre.scrollLeft = 0;
        return {
          docScroll,
          winInner,
          chatScrollW: chat.scrollWidth,
          chatClientW: chat.clientWidth,
          bubbleScrollW: bubble.scrollWidth,
          bubbleClientW: bubble.clientWidth,
          bubbleRight: bubble.getBoundingClientRect().right,
          chatRight: chat.getBoundingClientRect().right,
          hasTableWrap: Boolean(wrap),
          wrapScrollW: wrap ? wrap.scrollWidth : 0,
          wrapClientW: wrap ? wrap.clientWidth : 0,
          wrapScrolled: wrapAfter > wrapBefore && wrapAfter > 0,
          hasPre: Boolean(pre),
          preScrollW: pre ? pre.scrollWidth : 0,
          preClientW: pre ? pre.clientWidth : 0,
          preScrolled: preAfter > preBefore && preAfter > 0,
        };
      });

      if (chatMetrics.docScroll > chatMetrics.winInner) {
        failures.push({ case: cfg.name, surface: 'chat', reason: 'documentElement overflow', chatMetrics });
      }
      if (chatMetrics.chatScrollW > chatMetrics.chatClientW + 1) {
        failures.push({ case: cfg.name, surface: 'chat', reason: '#chat overflow', chatMetrics });
      }
      if (chatMetrics.bubbleScrollW > chatMetrics.bubbleClientW + 1 || chatMetrics.bubbleRight > chatMetrics.chatRight + 1) {
        failures.push({ case: cfg.name, surface: 'chat', reason: '.bubble.ai overflow', chatMetrics });
      }
      if (!chatMetrics.hasTableWrap || chatMetrics.wrapScrollW <= chatMetrics.wrapClientW || !chatMetrics.wrapScrolled) {
        failures.push({ case: cfg.name, surface: 'chat', reason: '.md-table-wrap not scrollable', chatMetrics });
      }
      if (!chatMetrics.hasPre || chatMetrics.preScrollW <= chatMetrics.preClientW || !chatMetrics.preScrolled) {
        failures.push({ case: cfg.name, surface: 'chat', reason: 'pre not scrollable', chatMetrics });
      }

      if (cfg.mobileShot === 'chat') {
        await page.evaluate(async () => {
          const { focusMobileChatDock } = await import('/js/mobile/navController.js');
          focusMobileChatDock();
        });
        await page.waitForTimeout(200);
        await page.screenshot({ path: join(EVIDENCE_DIR, `${cfg.name}.png`) });
      }

      // 2. Open Canvas with the same Markdown document
      await page.evaluate((md) => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', {
          detail: {
            id: 'file:/tmp/horizontal-overflow-lock.md',
            itemType: 'markdown',
            title: 'horizontal-overflow-lock.md',
            content: md,
            absPath: '/tmp/horizontal-overflow-lock.md',
            pinned: true,
            size: md.length,
          },
        }));
      }, COMBINED_MD);

      await page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer .md-table-wrap', {
        state: 'visible',
        timeout: 10000,
      });

      const canvasMetrics = await page.evaluate((isMobile) => {
        const docScroll = document.documentElement.scrollWidth;
        const winInner = window.innerWidth;
        const shell = isMobile
          ? (document.querySelector('.mf-canvas-page') || document.querySelector('#canvas-content'))
          : document.querySelector('#canvas-content');
        const mdScroll = document.querySelector('.canvas-tab-pane.active .canvas-md-scroll');
        const viewer = document.querySelector('.canvas-tab-pane.active .canvas-md-viewer');
        const wrap = viewer.querySelector('.md-table-wrap');
        const pre = viewer.querySelector('pre');
        const wrapBefore = wrap ? wrap.scrollLeft : -1;
        if (wrap) wrap.scrollLeft = 40;
        const wrapAfter = wrap ? wrap.scrollLeft : -1;
        if (wrap) wrap.scrollLeft = 0;
        const preBefore = pre ? pre.scrollLeft : -1;
        if (pre) pre.scrollLeft = 40;
        const preAfter = pre ? pre.scrollLeft : -1;
        if (pre) pre.scrollLeft = 0;
        return {
          docScroll,
          winInner,
          shellScrollW: shell ? shell.scrollWidth : -1,
          shellClientW: shell ? shell.clientWidth : -1,
          mdScrollW: mdScroll ? mdScroll.scrollWidth : -1,
          mdClientW: mdScroll ? mdScroll.clientWidth : -1,
          viewerScrollW: viewer.scrollWidth,
          viewerClientW: viewer.clientWidth,
          hasTableWrap: Boolean(wrap),
          wrapScrollW: wrap ? wrap.scrollWidth : 0,
          wrapClientW: wrap ? wrap.clientWidth : 0,
          wrapScrolled: wrapAfter > wrapBefore && wrapAfter > 0,
          hasPre: Boolean(pre),
          preScrollW: pre ? pre.scrollWidth : 0,
          preClientW: pre ? pre.clientWidth : 0,
          preScrolled: preAfter > preBefore && preAfter > 0,
        };
      }, cfg.width <= 768);

      if (canvasMetrics.docScroll > canvasMetrics.winInner) {
        failures.push({ case: cfg.name, surface: 'canvas', reason: 'documentElement overflow', canvasMetrics });
      }
      if (canvasMetrics.shellScrollW > canvasMetrics.shellClientW + 1) {
        failures.push({ case: cfg.name, surface: 'canvas', reason: 'canvas shell overflow', canvasMetrics });
      }
      if (canvasMetrics.mdScrollW > canvasMetrics.mdClientW + 1 || canvasMetrics.viewerScrollW > canvasMetrics.viewerClientW + 1) {
        failures.push({ case: cfg.name, surface: 'canvas', reason: 'canvas md-viewer overflow', canvasMetrics });
      }
      if (!canvasMetrics.hasTableWrap || canvasMetrics.wrapScrollW <= canvasMetrics.wrapClientW || !canvasMetrics.wrapScrolled) {
        failures.push({ case: cfg.name, surface: 'canvas', reason: '.md-table-wrap not scrollable', canvasMetrics });
      }
      if (!canvasMetrics.hasPre || canvasMetrics.preScrollW <= canvasMetrics.preClientW || !canvasMetrics.preScrolled) {
        failures.push({ case: cfg.name, surface: 'canvas', reason: 'pre not scrollable', canvasMetrics });
      }

      if (cfg.mobileShot === 'canvas' || cfg.mobileShot === null) {
        await page.screenshot({ path: join(EVIDENCE_DIR, `${cfg.name}.png`) });
      }

      console.log(JSON.stringify({ case: cfg.name, chatMetrics, canvasMetrics }));
    } finally {
      await context.close();
    }
  }
} finally {
  await browser.close();
}

assert.deepEqual(failures, [], JSON.stringify(failures, null, 2));
console.log('PASS horizontal-overflow-lock: 4 matrix cases (mobile/desktop x light/dark) x (chat + canvas)');
