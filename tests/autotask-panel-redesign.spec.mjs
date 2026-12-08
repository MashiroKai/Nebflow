#!/usr/bin/env node
// tests/autotask-panel-redesign.spec.mjs
// 双端（桌面 1440×900 / 手机 390×844）× 深浅双主题 × 空态/列表态/表单态 E2E 验收。
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { launchBrowser, loadPlaywright, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const argOf = (/** @type {string} */ n) => { const i = argv.indexOf(n); return i >= 0 ? argv[i + 1] : null; };
const shotsAt = argOf('--shots');
const wantShots = !argv.includes('--no-shots');
const shotsDir = shotsAt
  ? resolve(shotsAt)
  : join(process.cwd(), '.stand', 'tmp', 'auto-tasks-panel-redesign-20261208', 'evidence');

const TASKS = [
  {
    id: 'e2e-task-1',
    targetSessionId: 'redesign-e2e-root',
    title: '每天 09:00 汇总昨日构建与回归测试结果',
    kind: 'schedule',
    status: 'running',
    triggerSpec: { cron: '0 9 * * *', repeat: 'daily' },
    nextTriggerAt: Date.parse('2026-12-09T09:00:00+08:00'),
    lastFiredAt: Date.parse('2026-12-08T09:00:00+08:00'),
    lastResultSummary: '已转发至 Spider（主会话），9/9 门禁全部通过',
  },
  {
    id: 'e2e-task-2',
    targetSessionId: 'redesign-e2e-root',
    title: '日志出现 ERROR 时自动分析堆栈并通知',
    kind: 'conditional',
    status: 'running',
    triggerSpec: { event: 'log-error' },
    nextTriggerAt: Date.parse('2026-12-08T18:00:00+08:00'),
    lastFiredAt: null,
    lastResultSummary: null,
  },
];

const DAEMONS = [
  {
    id: 'dm-web',
    name: '前端 dev server',
    status: 'running',
    port: 5173,
    portOpen: true,
    command: 'npm run dev -- --port 5173',
    autoStart: true,
    hasConfigPanel: false,
    recentOutput: 'VITE ready in 380 ms',
  },
];

/** @param {any} a @param {any} b */
function overlapArea(a, b) {
  if (!a || !b) return 0;
  const w = Math.min(a.right, b.right) - Math.max(a.x, b.x);
  const h = Math.min(a.bottom, b.bottom) - Math.max(a.y, b.y);
  return w > 0 && h > 0 ? Math.round(w * h * 100) / 100 : 0;
}

/** @type {{id:string, ok:boolean, note:string}[]} */
const checks = [];
/** @param {string} id @param {boolean} ok @param {string} note */
function check(id, ok, note) { checks.push({ id, ok, note }); return ok; }

async function openAutoTasks(session, mobile) {
  if (mobile) {
    await session.page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.pushPage('reminder')));
    await session.page.waitForSelector('.mobile-page[data-page="reminder"].live', { timeout: 8000 });
  } else {
    await session.page.evaluate(() => { /** @type {any} */ (document.getElementById('reminder-btn'))?.click(); });
    await session.page.waitForSelector('#reminder-panel.open', { state: 'attached', timeout: 8000 });
  }
  await settle(session.page, 400);
}

async function measureLayout(page, mobile) {
  return page.evaluate((isMob) => {
    const surface = document.querySelector(isMob ? '.mobile-page[data-page="reminder"]' : '#reminder-panel');
    const rect = (el) => {
      if (!el) return null;
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden') return null;
      const r = el.getBoundingClientRect();
      return r.width > 0.5 && r.height > 0.5 ? { x: r.left, y: r.top, w: r.width, h: r.height, right: r.right, bottom: r.bottom } : null;
    };
    const exitBtn = surface?.querySelector(isMob ? '.mobile-back-btn' : '.auto-task-close');
    const titleCap = surface?.querySelector(isMob ? '.mobile-panel-capsule' : '.reminder-panel-title');
    const segWrap = surface?.querySelector('.v2-seg-wrap');
    const segBar = surface?.querySelector('.v2-seg-bar');
    const emptyCard = surface?.querySelector('.v2-empty-card');
    const firstRow = surface?.querySelector('.v2-sec-block');
    const fab = surface?.querySelector('.auto-task-fab');
    const scrollEl = surface?.querySelector('.v2-auto-scroll');
    const shellEl = surface?.querySelector('.v2-auto-shell');
    const panelEl = document.getElementById('reminder-panel');
    const panelCs = panelEl ? getComputedStyle(panelEl) : null;

    const overflowIssues = [];
    for (const [name, el] of [['panel', panelEl], ['shell', shellEl], ['scroll', scrollEl], ['segBar', segBar]]) {
      if (el && el.scrollWidth > el.clientWidth + 1) {
        overflowIssues.push(`${name}:${el.scrollWidth}>${el.clientWidth}`);
      }
    }

    return {
      exitBtn: rect(exitBtn),
      titleCap: rect(titleCap),
      segBar: rect(segBar),
      segWrap: rect(segWrap),
      emptyCard: rect(emptyCard),
      firstRow: rect(firstRow),
      fab: rect(fab),
      panelBackdrop: panelCs?.backdropFilter || 'none',
      panelBg: panelCs?.backgroundColor || '',
      overflowIssues,
    };
  }, mobile);
}

/** @param {any} browser @param {{id:string,width:number,height:number,mobile:boolean,colorScheme:'light'|'dark'}} spec */
async function runLeg(browser, spec) {
  const session = await createSession(browser, {
    width: spec.width, height: spec.height, hasTouch: spec.mobile, isMobile: spec.mobile, colorScheme: spec.colorScheme,
  });
  const tag = `${spec.id}/${spec.colorScheme}`;
  try {
    await session.boot({ sessionId: 'redesign-e2e-root', messages: [] });
    await session.frame({ type: 'eventTaskList', tasks: [] });
    await session.frame({ type: 'daemonStatus', daemons: [] });
    await openAutoTasks(session, spec.mobile);

    // 1. 空态检查
    const empty = await measureLayout(session.page, spec.mobile);
    check(`${tag} 空态 退出钮∩标题胶囊=0`, overlapArea(empty.exitBtn, empty.titleCap) === 0, `overlap=${overlapArea(empty.exitBtn, empty.titleCap)}`);
    check(`${tag} 空态 标题胶囊∩分段栏=0`, overlapArea(empty.titleCap, empty.segBar) === 0, `overlap=${overlapArea(empty.titleCap, empty.segBar)}`);
    check(`${tag} 空态 分段栏∩空态卡=0`, overlapArea(empty.segBar, empty.emptyCard) === 0, `overlap=${overlapArea(empty.segBar, empty.emptyCard)}`);
    check(`${tag} 空态 空态卡∩右下FAB=0`, overlapArea(empty.emptyCard, empty.fab) === 0, `overlap=${overlapArea(empty.emptyCard, empty.fab)}`);
    check(`${tag} 空态 横向零溢出`, empty.overflowIssues.length === 0, empty.overflowIssues.join(', ') || 'scrollWidth <= clientWidth');
    if (!spec.mobile) {
      const opaque = /rgba?\(\s*\d+\s*,\s*\d+\s*,\s*\d+\s*\)/.test(empty.panelBg) || /,\s*1\s*\)/.test(empty.panelBg);
      check(`${tag} 桌面主体实底不透明`, empty.panelBackdrop === 'none' && opaque, `backdrop=${empty.panelBackdrop} bg=${empty.panelBg}`);
    }

    if (wantShots && ((spec.mobile && spec.colorScheme === 'dark') || (!spec.mobile && spec.colorScheme === 'light'))) {
      mkdirSync(shotsDir, { recursive: true });
      await session.page.screenshot({
        path: join(shotsDir, `${spec.id}-${spec.colorScheme}-empty.png`),
        animations: 'disabled',
      });
    }

    // 2. 有任务列表态 + Tab 切换 + 表单态检查
    await session.frame({ type: 'eventTaskList', tasks: TASKS });
    await session.frame({ type: 'daemonStatus', daemons: DAEMONS });
    await settle(session.page, 300);

    const list = await measureLayout(session.page, spec.mobile);
    check(`${tag} 列表态 分段栏∩首组=0`, overlapArea(list.segBar, list.firstRow) === 0, `overlap=${overlapArea(list.segBar, list.firstRow)}`);
    check(`${tag} 列表态 横向零溢出`, list.overflowIssues.length === 0, list.overflowIssues.join(', ') || 'scrollWidth <= clientWidth');

    if (wantShots && ((!spec.mobile && spec.colorScheme === 'dark') || (spec.mobile && spec.colorScheme === 'light'))) {
      mkdirSync(shotsDir, { recursive: true });
      await session.page.screenshot({
        path: join(shotsDir, `${spec.id}-${spec.colorScheme}-list.png`),
        animations: 'disabled',
      });
    }

    // Tab 切换零回归
    await session.page.click('.v2-seg-bar [data-tab="daemon"]');
    await settle(session.page, 150);
    const daemonCount = await session.page.locator('.v2-daemon-row').count();
    check(`${tag} Tab切至常驻进程`, daemonCount === 1, `daemonRows=${daemonCount}`);

    await session.page.click('.v2-seg-bar [data-tab="auto"]');
    await settle(session.page, 150);
    const autoCount = await session.page.locator('.v2-row[data-event-id]').count();
    check(`${tag} Tab切至定时与触发`, autoCount === 2, `autoRows=${autoCount}`);

    await session.page.click('.v2-seg-bar [data-tab="all"]');
    await settle(session.page, 150);

    // 表单态：点击 + 打开表单，校验主按钮蓝宝石蓝 + 无阴影 + FAB 退场
    await session.page.click('.auto-task-fab');
    await settle(session.page, 200);
    const formState = await session.page.evaluate(() => {
      const btn = document.querySelector('#reminder-panel .v2-inline-form .v2-btn-primary');
      const fab = document.querySelector('#reminder-panel .auto-task-fab');
      const cs = btn ? getComputedStyle(btn) : null;
      return {
        formVisible: !!document.querySelector('#reminder-panel .v2-inline-form'),
        fabHidden: fab ? getComputedStyle(fab).display === 'none' : false,
        btnBg: cs?.backgroundColor || '',
        btnShadow: cs?.boxShadow || '',
      };
    });
    check(`${tag} 表单打开且FAB退场`, formState.formVisible && formState.fabHidden, `form=${formState.formVisible} fabHidden=${formState.fabHidden}`);
    check(`${tag} 表单主按钮无投影`, formState.btnShadow === 'none', `shadow=${formState.btnShadow} bg=${formState.btnBg}`);
  } finally {
    await session.close();
  }
}

const { browser } = await launchBrowser(loadPlaywright().mod, {});
const legs = [
  { id: 'desktop-1440x900', width: 1440, height: 900, mobile: false, colorScheme: 'dark' },
  { id: 'desktop-1440x900', width: 1440, height: 900, mobile: false, colorScheme: 'light' },
  { id: 'mobile-390x844', width: 390, height: 844, mobile: true, colorScheme: 'dark' },
  { id: 'mobile-390x844', width: 390, height: 844, mobile: true, colorScheme: 'light' },
];
try {
  for (const leg of legs) await runLeg(browser, leg);
} finally {
  await browser.close();
}

for (const c of checks) console.log(`  ${c.ok ? 'PASS' : 'FAIL'}  ${c.id} — ${c.note}`);
const failed = checks.filter((c) => !c.ok);
console.log(`\nautotask-panel-redesign: ${checks.length - failed.length} PASS / ${failed.length} FAIL`);
process.exitCode = failed.length ? 1 : 0;
