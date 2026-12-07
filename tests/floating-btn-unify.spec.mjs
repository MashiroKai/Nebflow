#!/usr/bin/env node
// tests/floating-btn-unify.spec.mjs
// ─────────────────────────────────────────────────────────────────────────────
// 悬浮按钮视觉统一（2026-12-07 作者令）：
// 以 Canvas 底部悬浮按钮（含 --btn-shadow 阴影）为唯一基准，统一：
//   1. Canvas 底部悬浮按钮（基准：.ask-fab / .canvas-source-toggle / .canvas-find-toggle）
//   2. Canvas 顶部悬浮按钮（桌面 #canvas-head-close / #deck-fab；手机 .mf-cv-close / .mf-cv-stack）
//   3. 主会话顶部两侧按钮（手机 .mh-chrome-btn[data-chrome="tasks"|"search"]）
//   4. 消息面板悬浮按钮（#panel-messages / [data-page="messages"] .bot-fab-btn）
//   5. 联系人面板悬浮按钮（#panel-contacts / [data-page="contacts"] .bot-fab-btn）
//
// 覆盖：桌面 1440×900 & 手机 390×844 × 深/浅两档。
// 用法：node tests/floating-btn-unify.spec.mjs [--shots <dir>] [--no-shots]
// ─────────────────────────────────────────────────────────────────────────────
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { launchBrowser, loadPlaywright, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const argOf = (name) => { const i = argv.indexOf(name); return i >= 0 ? argv[i + 1] : null; };
const shotsAt = argOf('--shots');
const wantShots = !argv.includes('--no-shots');
const shotsDir = shotsAt ? resolve(shotsAt) : null;
if (wantShots && shotsDir) mkdirSync(shotsDir, { recursive: true });

function probeButtons(sels) {
  const out = {};
  for (const s of sels) {
    const el = document.querySelector(s);
    if (!el) continue;
    const r = el.getBoundingClientRect();
    const cs = getComputedStyle(el);
    if (r.width < 1 || cs.display === 'none' || cs.visibility === 'hidden' || cs.opacity === '0') continue;
    out[s] = {
      cls: String(el.className || '').trim(),
      w: Math.round(r.width),
      h: Math.round(r.height),
      bg: cs.backgroundColor,
      backdrop: cs.backdropFilter || cs.webkitBackdropFilter,
      border: `${cs.borderTopWidth} ${cs.borderTopStyle} ${cs.borderTopColor}`,
      boxShadow: cs.boxShadow,
      borderRadius: cs.borderRadius,
    };
  }
  return out;
}

const { mod: pw } = loadPlaywright();
const { browser } = await launchBrowser(pw);

let pass = 0;
let fail = 0;
const failures = [];
const matrix = {};

function check(label, cond, detail) {
  if (cond) {
    pass++;
  } else {
    fail++;
    failures.push(`${label}: ${detail}`);
    console.log(`FAIL  ${label} — ${detail}`);
  }
}

try {
  for (const theme of ['dark', 'light']) {
    for (const vp of [
      { name: 'desktop', width: 1440, height: 900, mobile: false },
      { name: 'mobile', width: 390, height: 844, mobile: true },
    ]) {
      const key = `${vp.name}-${theme}`;
      const sess = await createSession(browser, {
        width: vp.width,
        height: vp.height,
        isMobile: vp.mobile,
        hasTouch: vp.mobile,
        colorScheme: theme,
        apiStubs: {
          '/api/bots': { body: { bots: [] } },
          '/api/friends': { body: { friends: [], groups: [] } },
        },
      });

      const { page, boot, frame } = sess;
      await boot({
        config: { llm: { providers: {} }, features: { friends: true, bot: true } },
      });
      await page.evaluate((t) => {
        document.documentElement.setAttribute('data-theme', t);
        localStorage.setItem('nebflow_theme', t);
      }, theme);
      await settle(page);

      const entry = {};

      // 1. Main session top floating buttons (mobile)
      if (vp.mobile) {
        entry.mainTop = await page.evaluate(probeButtons, [
          '.mh-chrome-btn[data-chrome="tasks"]',
          '.mh-chrome-btn[data-chrome="search"]',
        ]);
      } else {
        entry.mainTop = {};
      }
      if (wantShots && shotsDir) {
        await page.screenshot({ path: join(shotsDir, `${key}-main.png`), animations: 'disabled' });
      }

      // 2. Messages panel floating button
      if (!vp.mobile) {
        await page.click('#activity-bar [data-panel-btn="messages"]');
      } else {
        await page.evaluate(async () => {
          const nav = await import('/js/mobile/navController.js');
          nav.pushPage('messages');
        });
        await page.waitForSelector('.mobile-page[data-page="messages"].live', { timeout: 10000 });
      }
      await settle(page, 200);
      entry.messagesFab = await page.evaluate(probeButtons, [
        vp.mobile ? '.mobile-page[data-page="messages"] .bot-fab-btn' : '#panel-messages .bot-fab-btn',
      ]);
      if (wantShots && shotsDir) {
        await page.screenshot({ path: join(shotsDir, `${key}-messages.png`), animations: 'disabled' });
      }

      // 3. Contacts panel floating button
      if (!vp.mobile) {
        await page.click('#activity-bar [data-panel-btn="contacts"]');
      } else {
        await page.evaluate(async () => {
          const nav = await import('/js/mobile/navController.js');
          nav.pushPage('contacts');
        });
        await page.waitForSelector('.mobile-page[data-page="contacts"].live', { timeout: 10000 });
      }
      await settle(page, 200);
      entry.contactsFab = await page.evaluate(probeButtons, [
        vp.mobile ? '.mobile-page[data-page="contacts"] .bot-fab-btn' : '#panel-contacts .bot-fab-btn',
      ]);
      if (wantShots && shotsDir) {
        await page.screenshot({ path: join(shotsDir, `${key}-contacts.png`), animations: 'disabled' });
      }

      // 4. Open Canvas (markdown) -> Canvas bottom (baseline) + Canvas top
      if (vp.mobile) {
        await page.evaluate(async () => {
          const nav = await import('/js/mobile/navController.js');
          if (nav.popToRoot) nav.popToRoot();
        });
        await settle(page, 150);
      } else {
        await page.click('#activity-bar [data-panel-btn="files"]');
        await settle(page, 150);
      }

      await frame({
        type: 'fileContent',
        path: 'README.md',
        absPath: 'README.md',
        fileName: 'README.md',
        itemType: 'markdown',
        content: '# README\n\nCanvas floating button unify spec.\n\n' + 'Line\n\n'.repeat(20),
        size: 200,
      });
      await page.evaluate(() => {
        if (window.__canvasApi && window.__canvasApi.openFile) {
          window.__canvasApi.openFile('README.md', 'README.md', 'markdown');
        }
      });
      await settle(page, 250);

      entry.canvasBottom = await page.evaluate(probeButtons, [
        '.ask-fab:not(.note-fab)',
        '.ask-fab.note-fab',
        '.canvas-source-toggle',
        '.canvas-find-toggle',
      ]);
      entry.canvasTop = await page.evaluate(probeButtons, [
        '#canvas-head-close',
        '#deck-fab',
        '.mf-cv-close',
        '.mf-cv-stack',
      ]);
      if (wantShots && shotsDir) {
        await page.screenshot({ path: join(shotsDir, `${key}-canvas.png`), animations: 'disabled' });
      }

      matrix[key] = entry;

      // Assertions against Canvas bottom baseline (.ask-fab:not(.note-fab))
      const base = entry.canvasBottom['.ask-fab:not(.note-fab)'];
      check(`[${key}] baseline .ask-fab present`, Boolean(base), 'missing .ask-fab');
      if (base) {
        check(`[${key}] baseline boxShadow !== none`, base.boxShadow && base.boxShadow !== 'none', `got ${base.boxShadow}`);
        const groups = [
          ['canvasBottom', entry.canvasBottom],
          ['canvasTop', entry.canvasTop],
          ['mainTop', entry.mainTop],
          ['messagesFab', entry.messagesFab],
          ['contactsFab', entry.contactsFab],
        ];
        if (vp.mobile) {
          check(`[${key}] mainTop buttons present`, Object.keys(entry.mainTop).length >= 2, `found ${Object.keys(entry.mainTop).length}`);
        }
        check(`[${key}] canvasTop buttons present`, Object.keys(entry.canvasTop).length >= 2, `found ${Object.keys(entry.canvasTop).length}`);
        check(`[${key}] messagesFab present`, Object.keys(entry.messagesFab).length >= 1, `found ${Object.keys(entry.messagesFab).length}`);
        check(`[${key}] contactsFab present`, Object.keys(entry.contactsFab).length >= 1, `found ${Object.keys(entry.contactsFab).length}`);

        for (const [gname, map] of groups) {
          for (const [sel, m] of Object.entries(map)) {
            const id = `[${key}] ${gname} ${sel}`;
            check(`${id} boxShadow === baseline`, m.boxShadow === base.boxShadow, `${m.boxShadow} !== ${base.boxShadow}`);
            check(`${id} bg === baseline`, m.bg === base.bg, `${m.bg} !== ${base.bg}`);
            check(`${id} backdrop === baseline`, m.backdrop === base.backdrop, `${m.backdrop} !== ${base.backdrop}`);
            check(`${id} border === baseline`, m.border === base.border, `${m.border} !== ${base.border}`);
            check(`${id} borderRadius === baseline`, m.borderRadius === base.borderRadius, `${m.borderRadius} !== ${base.borderRadius}`);
          }
        }
      }

      await sess.close();
    }
  }
} finally {
  await browser.close();
}

console.log(`\nfloating-btn-unify: ${pass} PASS / ${fail} FAIL`);
if (fail > 0) process.exit(1);
