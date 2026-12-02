// panel-width-reset-instance.mjs — 面板宽度切换重置修复 · 隔离实例腿（真机截图 + 读数断言）。
//
// 对本批工作树 jar 起的隔离实例跑真实页面场景：开画布 → 拖 main|canvas resizer 到
// 非对半宽 → 切社交（mountInMain）→ 切回（unmountFromMain）→ 断言 --canvas-width
// 保持拖后宽度（真实渲染 DOM/computed 读数 + 全页截图取证）。
//
// 认证走仓内 session-rail（console-ticket 链：POST /api/auth/console-ticket（Bearer
// 文件 token）→ /?ticket= → HttpOnly session cookie），与 tests/smoke.spec.mjs 同款；
// token 从隔离实例自己的 home auth.json 读盘，绝不打印。
//
// 前置：隔离实例已就绪（java -jar <jar> --home <隔离home> --port <port>）。
// 运行：node tests/panel-width-reset-instance.mjs
// 可选 env：PWR_BASE（默认 http://127.0.0.1:8461）、PWR_HOME（隔离 home，读 auth.json）、
//           PWR_SHOTS_DIR（截图输出目录）。

import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { establishSession } from './helpers/session-rail.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const BASE = (process.env.PWR_BASE || 'http://127.0.0.1:8461').replace(/\/$/, '');
const HOME = process.env.PWR_HOME || 'D:/stand-tmp/stand-panel-width/home';
const SHOTS_DIR = process.env.PWR_SHOTS_DIR ||
  resolve(HERE, '../evidence/panel-width-reset/instance-shots');
mkdirSync(SHOTS_DIR, { recursive: true });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// 隔离实例自己的文件 token（只读盘、只进 Authorization 头，不打印）。
let TOKEN = '';
try { TOKEN = String(JSON.parse(readFileSync(join(HOME, 'auth.json'), 'utf8'))); }
catch (e) { console.error(`FAIL  读隔离实例 auth.json 失败：${e.message}`); process.exit(2); }

let pass = 0, fail = 0;
function ok(name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`;
  console.log(line);
  if (cond) pass++; else fail++;
}

const readState = (page) => page.evaluate(() => {
  const lsKey = Object.keys(localStorage).find((k) => k.endsWith('col_widths')) || null;
  let ls = null;
  if (lsKey) { try { ls = JSON.parse(localStorage.getItem(lsKey) || 'null'); } catch { ls = null; } }
  const panel = document.getElementById('canvas-panel');
  return {
    cw: parseFloat(document.documentElement.style.getPropertyValue('--canvas-width')) || null,
    panelW: panel ? Math.round(panel.getBoundingClientRect().width) : null,
    canvasOpen: document.body.classList.contains('canvas-open'),
    ls,
  };
});

async function dragHandle(page, sel, dx) {
  const box = await page.locator(sel).boundingBox();
  if (!box) throw new Error('resizer handle not visible: ' + sel);
  const cx = box.x + box.width / 2, cy = box.y + box.height / 2;
  await page.mouse.move(cx, cy);
  await page.mouse.down();
  await page.mouse.move(cx + dx, cy, { steps: 8 });
  await page.mouse.up();
  await sleep(500);
}

const browser = await chromium.launch();
try {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'dark', locale: 'zh-CN' });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 200)));

  await establishSession(BASE, TOKEN, page);
  await page.waitForFunction(async () => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId && s.ws && s.ws.readyState === 1;
  }, null, { timeout: 30000 });
  await sleep(800);

  // 开画布（真实 workspace-open-item 链路）
  await page.evaluate(() => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:/tmp/pwr-instance/report.html', itemType: 'html', title: '宽度验收.html', content: '<h1>宽度验收（隔离实例腿）</h1>', absPath: '/tmp/pwr-instance/report.html', pinned: true },
    }));
  });
  await page.waitForFunction(() => document.body.classList.contains('canvas-open'), null, { timeout: 15000 });
  await sleep(600);
  const s1 = await readState(page);
  ok('I1 隔离实例开画布（真实后端 + 真实渲染）', s1.canvasOpen && !!s1.cw && Math.abs(s1.cw - s1.panelW) <= 2,
    `cw=${s1.cw} panelW=${s1.panelW}`);
  await page.screenshot({ path: join(SHOTS_DIR, 'instance-open.png') }).catch(() => {});

  // 拖 main|canvas resizer 到非对半宽
  await dragHandle(page, '.col-resizer[data-left="main"]', -160);
  const s2 = await readState(page);
  const dragged = s2.cw;
  ok('I2 拖宽至非对半', !!dragged && Math.abs(dragged - s1.cw) > 50 && Math.abs(dragged - s2.panelW) <= 2,
    `before=${s1.cw} after=${dragged} panelW=${s2.panelW}`);

  // 切社交 → 切回（真实模块路径，两侧各触发一次合成 resize）
  await page.evaluate(async () => {
    const mod = await import('/js/messages/mainHost.js');
    mod.mountInMain({
      overlay: document.createElement('div'),
      modal: document.createElement('div'),
      head: document.createElement('div'),
      convId: 'e2e-social', convName: 'E2E 会话', onReturn: () => {},
    });
  });
  await sleep(450);
  await page.evaluate(async () => {
    const mod = await import('/js/messages/mainHost.js');
    mod.unmountFromMain();
  });
  await sleep(450);
  const s3 = await readState(page);
  ok('I3 切社交→切回：--canvas-width 保持拖后宽度（±1）',
    !!s3.cw && Math.abs(s3.cw - dragged) <= 1 && Math.abs(s3.panelW - dragged) <= 2,
    `dragged=${dragged} after-switch=${s3.cw} panelW=${s3.panelW}`);
  ok('I4 拖后 localStorage 记账（col_widths.canvas）',
    !!s3.ls && Number.isFinite(s3.ls.canvas) && Math.abs(s3.ls.canvas - dragged) <= 1,
    `ls=${JSON.stringify(s3.ls)}`);
  await page.screenshot({ path: join(SHOTS_DIR, 'instance-after-switch-back.png') }).catch(() => {});

  ok('I5 零 pageerror', errors.length === 0, errors.slice(0, 2).join(' | '));
  await ctx.close();
} finally {
  await browser.close();
}
console.log(`\n═══ panel-width-reset(instance): ${pass} PASS / ${fail} FAIL ═══`);
process.exit(fail ? 1 : 0);
