#!/usr/bin/env node
/**
 * tests/no-hover-radius-morph.spec.mjs
 *
 * Playwright E2E 回归：验证常态 vs :hover 态下 `getComputedStyle(el).borderRadius` 严格相等，
 * 彻底杜绝「hover 后由圆变方 / 由胶囊变矩形」的几何变形。
 *
 * 重点覆盖：
 *   1. Canvas 通知胶囊（.cnx-pill.nf-glass）及内部操作钮（.cnx-act「重试」）
 *   2. Canvas 工具栏圆钮（.canvas-zoom-btn）、非激活标签（.canvas-tab:not(.active)）
 *   3. 发送按钮（#send-btn 常态与 .disconnected 掉线态）及顶栏圆钮（#canvas-head-close）
 *
 * 用法：node tests/no-hover-radius-morph.spec.mjs [outDir]
 */

import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, launchBrowser, createSession, settle, webRoot } from '../scripts/lib/visual-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const OUT = process.argv[2] || join(ROOT, '.stand', 'tmp', 'task-no-hover-radius-morph-20261211', 'evidence');
mkdirSync(OUT, { recursive: true });

const results = [];
let pass = 0;
let fail = 0;

function record(id, name, ok, detail) {
  results.push({ id, name, verdict: ok ? 'PASS' : 'FAIL', detail });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${id}  ${name}\n        ${detail}`);
  if (ok) pass++;
  else fail++;
}

async function readRadius(locator) {
  return locator.evaluate((el) => {
    const cs = getComputedStyle(el);
    return {
      borderRadius: cs.borderRadius,
      tl: cs.borderTopLeftRadius,
      tr: cs.borderTopRightRadius,
      br: cs.borderBottomRightRadius,
      bl: cs.borderBottomLeftRadius,
      cls: String(el.className || ''),
    };
  });
}

function sameRadius(a, b) {
  return a.borderRadius === b.borderRadius
    && a.tl === b.tl
    && a.tr === b.tr
    && a.br === b.br
    && a.bl === b.bl;
}

async function main() {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);

  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const session = await createSession({ newPage: () => ctx.newPage() }, {
    width: 1280,
    height: 800,
    baseURL: 'https://stand.test/',
  });

  await session.boot();
  const { page } = session;

  const IMG_URI = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(
    '<svg xmlns="http://www.w3.org/2000/svg" width="640" height="400"><rect width="640" height="400" fill="#22304a"/></svg>',
  );
  await page.evaluate((uri) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: 'file:/tmp/tab-one.svg',
        itemType: 'image',
        title: 'tab-one.svg',
        pinned: true,
        content: '',
        absPath: '/tmp/tab-one.svg',
        size: 0,
        mtimeMs: 1757000000000,
        objectUrl: uri,
      },
    }));
  }, IMG_URI);

  await page.waitForSelector('.canvas-tab-pane.active .canvas-zoom-btn', { state: 'visible', timeout: 15000 });
  await page.evaluate((uri) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: 'file:/tmp/STAND_BP_Word_Skeleton_v0.2.docx',
        itemType: 'image',
        title: 'STAND_BP_Word_Skeleton_v0.2.docx',
        pinned: true,
        content: '',
        absPath: '/tmp/STAND_BP_Word_Skeleton_v0.2.docx',
        size: 0,
        mtimeMs: 1757000001000,
        objectUrl: uri,
      },
    }));
  }, IMG_URI);

  await page.waitForSelector('.canvas-tab-pane.active .canvas-zoom-bar', { state: 'visible', timeout: 15000 });
  await page.waitForSelector('.canvas-tab-pane.active .canvas-zoom-btn', { state: 'visible', timeout: 15000 });
  await settle(page, 250);

  // Test Canvas controls that live inside the active viewer pane before renderCanvasError clears it
  const preErrorControls = [
    { id: 'H3', name: 'Canvas 缩放胶囊钮 (.canvas-zoom-btn)', sel: '.canvas-tab-pane.active .canvas-zoom-btn' },
    { id: 'H4', name: 'Canvas 缩放毛玻璃胶囊条 (.canvas-zoom-bar.nf-glass)', sel: '.canvas-tab-pane.active .canvas-zoom-bar' },
  ];
  for (const c of preErrorControls) {
    await page.mouse.move(10, 10);
    await settle(page, 80);
    const loc = page.locator(c.sel).first();
    const visible = await loc.isVisible().catch(() => false);
    if (!visible) {
      record(c.id, c.name, false, `selector ${c.sel} not visible`);
      continue;
    }
    const rRest = await readRadius(loc);
    await loc.hover();
    await settle(page, 120);
    const rHover = await readRadius(loc);
    record(
      c.id,
      c.name,
      sameRadius(rRest, rHover),
      `rest=${rRest.borderRadius} hover=${rHover.borderRadius}`,
    );
  }

  // Trigger real Canvas error notice via canvasNotify.js
  await page.evaluate(async () => {
    const { renderCanvasError } = await import('/js/canvasNotify.js');
    const pane = document.querySelector('.canvas-tab-pane.active');
    renderCanvasError(pane, {
      kind: 'viewer-error',
      tone: 'error',
      title: "Failed to render: null is not an object (evaluating 'l.arrayBuffer')",
      detail: 'STAND_BP_Word_Skeleton_v0.2.docx',
      attrs: { 'data-nf-error': '1' },
      actions: [{ label: '重试', attrs: { 'data-nf-retry': '1' }, onClick: () => {} }],
    });
  });

  const pill = page.locator('#canvas-notify-host .cnx-pill[data-cnx-kind="viewer-error"]').first();
  await pill.waitFor({ state: 'visible', timeout: 10000 });
  await settle(page, 250);

  // Move mouse to neutral corner before rest measurements
  await page.mouse.move(10, 10);
  await settle(page, 100);

  const slot = page.locator('#canvas-notify-host .cnx-slot-top').first();
  const pillRest = await readRadius(pill);
  await pill.screenshot({ path: join(OUT, 'canvas-notice-rest.png') });

  await pill.hover();
  await settle(page, 150);
  const pillHover = await readRadius(pill);
  await pill.screenshot({ path: join(OUT, 'canvas-notice-hover.png') });

  record(
    'H1',
    'Canvas 通知胶囊 (.cnx-pill.nf-glass) 常态 vs :hover borderRadius 严格相等且保持胶囊态',
    sameRadius(pillRest, pillHover) && pillRest.borderRadius === '999px',
    `rest=${pillRest.borderRadius} hover=${pillHover.borderRadius}`,
  );

  // Test retry button inside notice
  await page.mouse.move(10, 10);
  await settle(page, 100);
  const retryBtn = pill.locator('.cnx-act[data-nf-retry="1"]').first();
  const retryRest = await readRadius(retryBtn);
  await retryBtn.hover();
  await settle(page, 150);
  const retryHover = await readRadius(retryBtn);
  await pill.screenshot({ path: join(OUT, 'canvas-notice-action-hover.png') });

  record(
    'H2',
    'Canvas 通知重试胶囊钮 (.cnx-act) 常态 vs :hover borderRadius 严格相等',
    sameRadius(retryRest, retryHover) && retryRest.borderRadius === '999px',
    `rest=${retryRest.borderRadius} hover=${retryHover.borderRadius}`,
  );

  // Test other rounded/pill controls
  const controls = [
    { id: 'H5', name: 'Canvas 关闭按钮 (#canvas-head-close)', sel: '#canvas-head-close' },
    { id: 'H6', name: '主输入发送按钮 (#send-btn 常态)', sel: '#send-btn' },
  ];

  for (const c of controls) {
    await page.mouse.move(10, 10);
    await settle(page, 80);
    const loc = page.locator(c.sel).first();
    const visible = await loc.isVisible().catch(() => false);
    if (!visible) {
      record(c.id, c.name, false, `selector ${c.sel} not visible`);
      continue;
    }
    const rRest = await readRadius(loc);
    await loc.hover();
    await settle(page, 120);
    const rHover = await readRadius(loc);
    record(
      c.id,
      c.name,
      sameRadius(rRest, rHover),
      `rest=${rRest.borderRadius} hover=${rHover.borderRadius}`,
    );
  }

  // Test #send-btn.disconnected (previously morphed to --ds-radius-chip on :hover!)
  const sendBtn = page.locator('#send-btn').first();
  await page.evaluate(() => {
    const el = document.querySelector('#send-btn');
    if (el) el.classList.add('disconnected');
  });
  await page.mouse.move(10, 10);
  await settle(page, 100);
  const sendDiscRest = await readRadius(sendBtn);
  await sendBtn.screenshot({ path: join(OUT, 'send-btn-disconnected-rest.png') });
  await sendBtn.hover();
  await settle(page, 150);
  const sendDiscHover = await readRadius(sendBtn);
  await sendBtn.screenshot({ path: join(OUT, 'send-btn-disconnected-hover.png') });

  record(
    'H7',
    '主输入发送按钮掉线态 (#send-btn.disconnected) 常态 vs :hover borderRadius 严格相等',
    sameRadius(sendDiscRest, sendDiscHover),
    `rest=${sendDiscRest.borderRadius} hover=${sendDiscHover.borderRadius}`,
  );

  await ctx.close();
  await browser.close();

  writeFileSync(
    join(OUT, 'no-hover-radius-morph-results.json'),
    JSON.stringify({ webRoot: webRoot(), browser: label, pass, fail, results }, null, 2),
  );

  console.log(`\nSummary: ${pass} passed, ${fail} failed`);
  process.exit(fail === 0 ? 0 : 1);
}

main().catch((err) => {
  console.error(err);
  process.exit(2);
});
