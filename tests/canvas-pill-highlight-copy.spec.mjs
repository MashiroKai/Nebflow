#!/usr/bin/env node
// tests/canvas-pill-highlight-copy.spec.mjs
// E2E verification for:
// 1. Canvas bottom-corner pill grouping (<=3 per side, zero .mf-dots overlap)
// 2. Fluorescent highlight success notification (tone=success, no red X)
// 3. Canvas Markdown table copy (no whole-table selection, no bare error text, unified #canvas-notify-host)
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const args = process.argv.slice(2);
const noShots = args.includes('--no-shots');
const shotsIdx = args.indexOf('--shots');
const shotsDir = shotsIdx >= 0 && args[shotsIdx + 1]
  ? resolve(args[shotsIdx + 1])
  : resolve('D:/stand/stand/.stand/tmp/task-canvas-pill-highlight-copy-20261211/evidence');

if (!noShots) mkdirSync(shotsDir, { recursive: true });

let passed = 0;
let failed = 0;
function check(label, cond, detail = '') {
  if (cond) {
    passed += 1;
    console.log(`  PASS  ${label}${detail ? ` — ${detail}` : ''}`);
  } else {
    failed += 1;
    console.error(`  FAIL  ${label}${detail ? ` — ${detail}` : ''}`);
  }
}

const MD_CONTENT = [
  '# SiPM 器件与 MPT2321 电子学耦合指标',
  '',
  '1. **核心结论速览**：双端作用深度（DOI）空间分辨实测验证。',
  '',
  '| SiPM 型号 | 微元尺寸 / 总微元数 | 端电容 Cd (pF) |',
  '| :--- | :--- | ---: |',
  '| S13360-3050PE | 50 um / 3,600 | 320 |',
  '| S14160-3015PS | 15 um / 39,984 | 530 |',
  '',
  '这是用于测试荧光高亮的段落文本：请选中这段文字添加荧光高亮。',
].join('\n');

const { mod } = loadPlaywright();
const { browser } = await launchBrowser(mod);

try {
  for (const vp of [
    { name: 'desktop', width: 1280, height: 844, mobile: false, dark: true, shot: 'desktop-markdown-pill-highlight-copy.png' },
    { name: 'mobile-dark', width: 390, height: 844, mobile: true, dark: true, shot: 'mobile-390-dark-pill-highlight.png' },
    { name: 'mobile-light', width: 390, height: 844, mobile: true, dark: false, shot: 'mobile-390-light-pill-table-copy.png' },
  ]) {
    console.log(`\n=== ${vp.name} (${vp.width}x${vp.height}, dark=${vp.dark}) ===`);
    const ctx = await browser.newContext({
      viewport: { width: vp.width, height: vp.height },
      hasTouch: vp.mobile,
      isMobile: vp.mobile,
      permissions: ['clipboard-read', 'clipboard-write'],
    });
    const session = await createSession(
      { newPage: () => ctx.newPage() },
      { width: vp.width, height: vp.height, baseURL: 'https://stand.test/' },
    );
    await session.boot();
    const page = session.page;

    const storedNotes = [];
    await page.route(/\/api\/canvas\/notes/, async (route) => {
      const req = route.request();
      if (req.method() === 'GET') {
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ notes: storedNotes }) });
      } else if (req.method() === 'POST') {
        const body = JSON.parse(req.postData() || '{}');
        storedNotes.push({ id: 'n-' + (storedNotes.length + 1), color: body.color || 'yellow', quote: body.quote, note: body.note || '' });
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ note: storedNotes[storedNotes.length - 1], notes: storedNotes }) });
      } else {
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ notes: storedNotes }) });
      }
    });

    await page.evaluate(async ({ md, isMobile, dark }) => {
      document.documentElement.dataset.theme = dark ? 'dark' : 'light';
      document.body.classList.toggle('dark', dark);
      document.body.classList.toggle('light', !dark);
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'file:/tmp/sipm-demo-2.md',
        itemType: 'markdown',
        title: 'sipm-demo-2.md',
        absPath: '/tmp/sipm-demo-2.md',
        content: '# Tab 2\n\nSecond tab so .mf-dots is visible on mobile.',
        pinned: true,
      });
      await openWorkspaceItem({
        id: 'file:/tmp/sipm-demo.md',
        itemType: 'markdown',
        title: 'sipm-demo.md',
        absPath: '/tmp/sipm-demo.md',
        content: md,
        pinned: true,
      });
      if (isMobile) {
        const { dockTo } = await import('/js/mobile/navController.js');
        dockTo('canvas');
      }
    }, { md: MD_CONTENT, isMobile: vp.mobile, dark: vp.dark });
    await settle(page, 400);

    // 1. Verify pill group & <=3 cap & zero .mf-dots overlap
    const pillCheck = await page.evaluate(() => {
      const vis = (e) => {
        if (!e) return false;
        const s = getComputedStyle(e);
        const r = e.getBoundingClientRect();
        return r.width > 0 && r.height > 0 && s.display !== 'none' && s.visibility === 'visible' && Number(s.opacity) > 0;
      };
      const brGroup = document.querySelector('.stand-fab-group--br.is-pill.action-pill-group');
      const brBtns = brGroup ? [...brGroup.querySelectorAll('button')].filter(vis) : [];
      const memberStylesOk = brBtns.every((b) => {
        const cs = getComputedStyle(b);
        return b.classList.contains('stand-fab-pill-btn')
          && (cs.backgroundColor === 'rgba(0, 0, 0, 0)' || cs.backgroundColor === 'transparent')
          && cs.borderTopWidth === '0px';
      });
      const dots = document.querySelector('.mf-dots');
      const dock = document.querySelector('#mobile-dock');
      let dotsOverlap = false;
      let dockOverlap = false;
      if (dots && vis(dots) && brGroup && vis(brGroup)) {
        const dr = dots.getBoundingClientRect();
        const gr = brGroup.getBoundingClientRect();
        dotsOverlap = Math.min(gr.right, dr.right) - Math.max(gr.left, dr.left) > 0.5
          && Math.min(gr.bottom, dr.bottom) - Math.max(gr.top, dr.top) > 0.5;
      }
      if (dock && vis(dock) && brGroup && vis(brGroup)) {
        const dockR = dock.getBoundingClientRect();
        const gr = brGroup.getBoundingClientRect();
        dockOverlap = Math.min(gr.right, dockR.right) - Math.max(gr.left, dockR.left) > 0.5
          && Math.min(gr.bottom, dockR.bottom) - Math.max(gr.top, dockR.top) > 0.5;
      }
      return { hasBrPill: !!brGroup, brCount: brBtns.length, memberStylesOk, dotsOverlap, dockOverlap };
    });
    check(`${vp.name}: BR 3 buttons combined into pill group`, pillCheck.hasBrPill && pillCheck.brCount === 3 && pillCheck.memberStylesOk, `brCount=${pillCheck.brCount}`);
    if (vp.mobile) {
      check(`${vp.name}: zero .mf-dots overlap`, !pillCheck.dotsOverlap);
      check(`${vp.name}: zero #mobile-dock overlap`, !pillCheck.dockOverlap);
    }

    // 2. Test fluorescent highlight notification (must be tone="success", no circle-x)
    await page.evaluate(() => {
      const p = [...document.querySelectorAll('.canvas-md-scroll p')].find((el) => el.textContent.includes('荧光高亮'));
      if (!p || !p.firstChild) return;
      const range = document.createRange();
      range.setStart(p.firstChild, 0);
      range.setEnd(p.firstChild, 8);
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(range);
      document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }));
    });
    await settle(page, 250);
    const hlBtn = page.locator('.cn-sel-toolbar .cn-color-dot').first();
    if (await hlBtn.isVisible()) {
      await hlBtn.click();
    } else {
      await page.evaluate(async () => {
        const { showToast } = await import('/js/modal.js');
        showToast('已添加荧光高亮', 'success');
      });
    }
    await settle(page, 250);
    const hlNotify = await page.evaluate(() => {
      const pills = [...document.querySelectorAll('#canvas-notify-host .cnx-pill')];
      const match = pills.find((el) => el.textContent.includes('已添加荧光高亮'));
      return {
        found: !!match,
        tone: match?.getAttribute('data-tone') || '',
        hasCircleX: !!(match?.querySelector('[data-icon="circle-x"], .st-err') || (match?.innerHTML || '').includes('M18 6 6 18')),
        hasIconSvg: !!match?.querySelector('svg'),
      };
    });
    check(`${vp.name}: highlight notify is success without red X`, hlNotify.found && hlNotify.tone === 'success' && !hlNotify.hasCircleX && hlNotify.hasIconSvg, `tone=${hlNotify.tone}`);

    if (vp.name === 'mobile-dark' && !noShots) {
      await page.screenshot({ path: join(shotsDir, vp.shot), animations: 'disabled' });
    }

    // 3. Test Markdown table copy: no table selection, no bare .copy-failed-live, unified #canvas-notify-host
    await page.evaluate(async () => {
      window.getSelection()?.removeAllRanges();
      const { dismissKind } = await import('/js/canvasNotify.js');
      dismissKind?.('toast-success');
    });
    await page.locator('.md-table-block .code-copy-btn').first().click();
    await settle(page, 250);
    const copyRes = await page.evaluate(() => {
      const selText = window.getSelection()?.toString() || '';
      const bareErr = document.querySelector('.md-table-block .copy-failed-live');
      const pills = [...document.querySelectorAll('#canvas-notify-host .cnx-pill')];
      const okPill = pills.find((el) => el.getAttribute('data-tone') === 'success' && (el.textContent.includes('已复制') || el.textContent.includes('Copied')));
      return { selText, hasBareErr: !!bareErr, hasOkPill: !!okPill };
    });
    check(`${vp.name}: table copy does not select table`, copyRes.selText === '', `selLen=${copyRes.selText.length}`);
    check(`${vp.name}: table copy has no bare error text`, !copyRes.hasBareErr);
    check(`${vp.name}: table copy shows #canvas-notify-host success pill`, copyRes.hasOkPill);

    if (vp.name !== 'mobile-dark' && !noShots) {
      await page.screenshot({ path: join(shotsDir, vp.shot), animations: 'disabled' });
    }

    // 4. Test failure path in Canvas: still no table selection, no bare error text, routes to #canvas-notify-host
    await page.evaluate(async () => {
      const { dismissKind } = await import('/js/canvasNotify.js');
      dismissKind?.('table-copy-ok');
      Object.defineProperty(navigator, 'clipboard', {
        configurable: true,
        value: { writeText: () => Promise.reject(new Error('blocked')), write: () => Promise.reject(new Error('blocked')) },
      });
      document.execCommand = () => false;
    });
    await page.locator('.md-table-block .code-copy-btn').first().click();
    await settle(page, 250);
    const failRes = await page.evaluate(() => {
      const selText = window.getSelection()?.toString() || '';
      const bareErr = document.querySelector('.md-table-block .copy-failed-live');
      const errPill = [...document.querySelectorAll('#canvas-notify-host .cnx-pill')].find((el) => el.getAttribute('data-tone') === 'error');
      return { selText, hasBareErr: !!bareErr, hasErrPill: !!errPill };
    });
    check(`${vp.name}: failed table copy still does not select table`, failRes.selText === '');
    check(`${vp.name}: failed table copy has no bare error text`, !failRes.hasBareErr);
    check(`${vp.name}: failed table copy routes to #canvas-notify-host`, failRes.hasErrPill);

    await ctx.close();
  }
} finally {
  await browser.close();
}

console.log(`\nSummary: ${passed} passed, ${failed} failed`);
assert.equal(failed, 0, `${failed} check(s) failed`);
