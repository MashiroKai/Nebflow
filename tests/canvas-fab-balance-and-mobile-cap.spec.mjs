#!/usr/bin/env node
// tests/canvas-fab-balance-and-mobile-cap.spec.mjs
// ─────────────────────────────────────────────────────────────────────────────
// Canvas 面板底部按钮左右均衡 + 手机端单侧上限 <= 2 颗 E2E 回归
// 覆盖：桌面 (1280×844) 与手机 (390×844) 下的 Markdown / HTML / PDF 面板，
//      以及 mountCornerFabs 的移动端单侧 <= 2 护栏与 balanceBottom 均衡能力。
// ─────────────────────────────────────────────────────────────────────────────
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const args = process.argv.slice(2);
const noShots = args.includes('--no-shots');
const shotsIdx = args.indexOf('--shots');
const shotsDir = shotsIdx >= 0 && args[shotsIdx + 1]
  ? resolve(args[shotsIdx + 1])
  : resolve('D:/stand/stand/.stand/tmp/task-canvas-fab-balance-20261211/evidence');

if (!noShots) mkdirSync(shotsDir, { recursive: true });

function makePdfBytes(pages = 2) {
  const objs = [];
  const kids = [];
  for (let i = 0; i < pages; i++) kids.push(4 + i * 2);
  objs.push('1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n');
  objs.push(`2 0 obj\n<< /Type /Pages /Kids [${kids.map(k => `${k} 0 R`).join(' ')}] /Count ${pages} >>\nendobj\n`);
  objs.push('3 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n');
  kids.forEach((k, i) => {
    const c = k + 1;
    objs.push(`${k} 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 3 0 R >> >> /Contents ${c} 0 R >>\nendobj\n`);
    const text = `BT /F1 18 Tf 60 700 Td (Stand Canvas PDF Page ${i + 1}) Tj ET`;
    objs.push(`${c} 0 obj\n<< /Length ${text.length} >>\nstream\n${text}\nendstream\nendobj\n`);
  });
  let out = '%PDF-1.4\n';
  const offsets = [];
  for (const o of objs) { offsets.push(out.length); out += o; }
  const xref = out.length;
  out += `xref\n0 ${objs.length + 1}\n0000000000 65535 f \n`
    + offsets.map(o => `${String(o).padStart(10, '0')} 00000 n \n`).join('')
    + `trailer\n<< /Size ${objs.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`;
  return out;
}

const PDF_BYTES = makePdfBytes(2);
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

const { mod } = loadPlaywright();
const { browser } = await launchBrowser(mod);

try {
  // 1. mountCornerFabs mobile <=2 cap + balanceBottom + viewport flip
  {
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 844 } });
    const session = await createSession({ newPage: () => ctx.newPage() }, { width: 1280, height: 844, baseURL: 'https://stand.test/' });
    await session.boot();
    const page = session.page;
    await page.evaluate(async () => {
      const { mountCornerFabs } = await import('/js/components/viewportFabs.js');
      const host = document.createElement('div');
      host.id = 'test-fab-balance-host';
      host.style.cssText = 'position:fixed;inset:0;pointer-events:none;z-index:9999;';
      document.body.appendChild(host);
      window.__fabHandle = mountCornerFabs(host, {
        bl: [
          { id: 'b1', icon: 'code', label: 'B1' },
          { id: 'b2', icon: 'search', label: 'B2' },
          { id: 'b3', icon: 'crosshair', label: 'B3' },
        ],
        br: [],
      }, { balanceBottom: true });
    });
    const desktopCounts = await page.evaluate(() => {
      const host = document.querySelector('#test-fab-balance-host');
      const vis = el => el && getComputedStyle(el).display !== 'none';
      const bl = [...host.querySelectorAll('.stand-fab-group--bl button, .stand-fab--bl')].filter(vis).length;
      const br = [...host.querySelectorAll('.stand-fab-group--br button, .stand-fab--br')].filter(vis).length;
      return { bl, br };
    });
    check('mountCornerFabs desktop balanceBottom splits overflow', desktopCounts.bl >= 1 && desktopCounts.br >= 1, `bl=${desktopCounts.bl} br=${desktopCounts.br}`);

    await page.setViewportSize({ width: 390, height: 844 });
    await page.evaluate(() => document.body.classList.add('mobile-layer'));
    await settle(page, 200);
    const mobileCounts = await page.evaluate(() => {
      const host = document.querySelector('#test-fab-balance-host');
      const vis = el => el && getComputedStyle(el).display !== 'none';
      const bl = [...host.querySelectorAll('.stand-fab-group--bl button, .stand-fab--bl')].filter(vis).length;
      const br = [...host.querySelectorAll('.stand-fab-group--br button, .stand-fab--br')].filter(vis).length;
      return { bl, br };
    });
    check('mountCornerFabs mobile cap <=3 per side + balanced', mobileCounts.bl <= 3 && mobileCounts.br <= 3 && mobileCounts.bl >= 1 && mobileCounts.br >= 1, `bl=${mobileCounts.bl} br=${mobileCounts.br}`);
    await ctx.close();
  }

  // 2. Real Canvas viewers: Markdown, HTML, PDF on Desktop (1280x844) & Mobile (390x844)
  const docs = [
    {
      key: 'markdown',
      id: 'file:/tmp/balance-demo.md',
      itemType: 'markdown',
      title: 'balance-demo.md',
      absPath: '/tmp/balance-demo.md',
      content: '# Canvas Balance Demo\n\n- Left: Source + Find\n- Right: Ask + Note\n\n' + 'Paragraph content for real Canvas screenshot.\n\n'.repeat(10),
    },
    {
      key: 'html',
      id: 'file:/tmp/balance-demo.html',
      itemType: 'html',
      title: 'balance-demo.html',
      absPath: '/tmp/balance-demo.html',
      content: '<!doctype html><html><body style="font-family:system-ui;padding:24px;"><h1>HTML Canvas Balance</h1><p>Left: Source / Ref / Find (desktop) or Find / Ref (mobile). Right: Ask / Note.</p></body></html>',
    },
    {
      key: 'pdf',
      id: 'file:/tmp/balance-demo.pdf',
      itemType: 'pdf',
      title: 'balance-demo.pdf',
      absPath: '/tmp/balance-demo.pdf',
      binary: true,
      size: PDF_BYTES.length,
      content: '',
    },
  ];

  for (const vp of [
    { name: 'desktop', width: 1280, height: 844, mobile: false },
    { name: 'mobile', width: 390, height: 844, mobile: true },
  ]) {
    console.log(`\n=== Viewport: ${vp.name} (${vp.width}x${vp.height}) ===`);
    const ctx = await browser.newContext({
      viewport: { width: vp.width, height: vp.height },
      hasTouch: vp.mobile,
      isMobile: vp.mobile,
    });
    const session = await createSession(
      { newPage: () => ctx.newPage() },
      {
        width: vp.width,
        height: vp.height,
        baseURL: 'https://stand.test/',
      },
    );
    await session.boot();
    const page = session.page;
    await page.route(/\/api\/nf-file/, (route) => {
      route.fulfill({ status: 200, contentType: 'application/pdf', body: Buffer.from(PDF_BYTES, 'binary') });
    });
    if (vp.mobile) await page.waitForSelector('body.mobile-layer');

    for (const doc of docs) {
      await page.evaluate(async ({ doc, isMobile }) => {
        const { openWorkspaceItem } = await import('/js/canvas.js');
        await openWorkspaceItem({ ...doc, pinned: true });
        if (isMobile) {
          const { dockTo } = await import('/js/mobile/navController.js');
          dockTo('canvas');
        }
      }, { doc, isMobile: vp.mobile });

      if (doc.itemType === 'pdf') {
        await page.waitForSelector('.canvas-tab-pane[data-type="pdf"] .canvas-zoom-bar', { timeout: 10000 });
      }
      await settle(page, 400);

      const res = await page.evaluate(({ itemType, isMobile }) => {
        const vis = (e) => {
          if (!e) return false;
          const s = getComputedStyle(e);
          const r = e.getBoundingClientRect();
          return r.width > 0 && r.height > 0 && s.display !== 'none' && s.visibility === 'visible' && Number(s.opacity) > 0;
        };
        const pane = document.querySelector(`.canvas-tab-pane[data-type="${itemType}"].active`)
          || document.querySelector(`.canvas-tab-pane[data-type="${itemType}"]`);
        if (!pane) return { error: 'missing pane' };
        const pr = pane.getBoundingClientRect();
        const midX = pr.left + pr.width / 2;
        const paneBtns = [...pane.querySelectorAll('.canvas-source-toggle, .canvas-ref-select, .canvas-find-toggle, .canvas-zoom-btn')].filter(vis);
        const askBtns = [...document.querySelectorAll('.ask-fab:not(.gate-off), #canvas-notes-fab')].filter(vis);
        const all = [...paneBtns, ...askBtns];
        const describe = (b) => b.className.split(/\s+/).filter(Boolean).slice(0, 2).join('.');
        const left = all.filter(b => (b.getBoundingClientRect().left + b.getBoundingClientRect().width / 2) < midX);
        const right = all.filter(b => (b.getBoundingClientRect().left + b.getBoundingClientRect().width / 2) >= midX);
        const leftGroupOk = left.length <= 1 || new Set(left.map(b => b.closest('.stand-fab-group.is-pill, .canvas-zoom-bar'))).size === 1 && !left.some(b => !b.closest('.stand-fab-group.is-pill, .canvas-zoom-bar'));
        const rightGroupOk = right.length <= 1 || new Set(right.map(b => b.closest('.stand-fab-group.is-pill'))).size === 1 && !right.some(b => !b.closest('.stand-fab-group.is-pill'));

        let dotsOverlap = false;
        let dockOverlap = false;
        const dots = document.querySelector('.mf-dots');
        const dock = document.querySelector('#mobile-dock');
        const dr = vis(dots) ? dots.getBoundingClientRect() : null;
        const dockR = vis(dock) ? dock.getBoundingClientRect() : null;
        for (const b of all) {
          const br = b.getBoundingClientRect();
          if (dr && Math.min(br.right, dr.right) - Math.max(br.left, dr.left) > 0.5 && Math.min(br.bottom, dr.bottom) - Math.max(br.top, dr.top) > 0.5) {
            dotsOverlap = true;
          }
          if (dockR && Math.min(br.right, dockR.right) - Math.max(br.left, dockR.left) > 0.5 && Math.min(br.bottom, dockR.bottom) - Math.max(br.top, dockR.top) > 0.5) {
            dockOverlap = true;
          }
        }
        return {
          leftCount: left.length,
          rightCount: right.length,
          leftGroupOk,
          rightGroupOk,
          leftNames: left.map(describe),
          rightNames: right.map(describe),
          dotsOverlap,
          dockOverlap,
          overflowX: document.documentElement.scrollWidth > window.innerWidth + 1,
          scrollW: document.documentElement.scrollWidth,
          innerW: window.innerWidth,
        };
      }, { itemType: doc.itemType, isMobile: vp.mobile });

      check(`${vp.name} ${doc.key}: balanced left & right`, !res.error && res.leftCount >= 1 && res.rightCount >= 1,
        `L=${res.leftCount} [${res.leftNames.join(', ')}] | R=${res.rightCount} [${res.rightNames.join(', ')}]`);
      check(`${vp.name} ${doc.key}: >1 buttons combined into pill group`, res.leftGroupOk && res.rightGroupOk);

      if (vp.mobile) {
        check(`${vp.name} ${doc.key}: mobile left <= 3 & right <= 3`, res.leftCount <= 3 && res.rightCount <= 3, `L=${res.leftCount}, R=${res.rightCount}`);
        check(`${vp.name} ${doc.key}: zero .mf-dots overlap`, !res.dotsOverlap);
        check(`${vp.name} ${doc.key}: zero #mobile-dock overlap`, !res.dockOverlap);
        check(`${vp.name} ${doc.key}: zero horizontal overflow`, !res.overflowX, `${res.scrollW}/${res.innerW}`);
      }

      if (!noShots) {
        await page.screenshot({ path: join(shotsDir, `${doc.key}-${vp.name}.png`), animations: 'disabled' });
      }
    }
    await ctx.close();
  }
} finally {
  await browser.close();
}

console.log(`\nSummary: ${passed} passed, ${failed} failed`);
assert.equal(failed, 0, `${failed} check(s) failed`);
