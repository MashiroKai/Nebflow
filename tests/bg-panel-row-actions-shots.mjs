// bg-panel-row-actions-shots.mjs — 后台智能体面板「逐行删除／恢复圆钮」视觉证据
// （作者令 2026-11-26 17:09：「完成了的，就正常消失…在各条目右边用圆形按钮来删除或者
// 恢复」＋同日「这做的太丑了」）。
//
// 用法（真 Chromium 渲染真前端源码，零后端、零 sbt）：
//   PLAYWRIGHT_BROWSERS_PATH=/Users/kaiyu/Library/Caches/ms-playwright \
//   SHOTS_DIR=<abs evidence dir> node tests/bg-panel-row-actions-shots.mjs
//
// 产出：四态 × {390,1280} × {light,dark} 的 PNG + capture-results.json（逐图的机械读数：
// 圆钮数量/尺寸/文字/aria、完成行是否消失、横向溢出量）。
import { chromium } from '/Users/kaiyu/Claude code/Stand/node_modules/playwright/index.mjs';
import { readFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = join(HERE, '..', 'src', 'main', 'resources', 'web');
const OUT = process.env.SHOTS_DIR
  || join(HERE, '..', '.stand', 'tmp', 'bg-panel-row-actions', 'evidence');
mkdirSync(OUT, { recursive: true });
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const ROOT_SID = 'bgra-shots-root';
const HEAD_SID = 'delegate-bgra-shots';
const T0 = Date.now();
const LIST = '#bg-dropdown .bg-section-agents .bg-dropdown-list';

const results = [];

async function makePage(browser, { width, height, colorScheme }) {
  const ctx = await browser.newContext({
    viewport: { width, height }, colorScheme, deviceScaleFactor: 2,
  });
  const page = await ctx.newPage();
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.removeItem('bg_history_hidden_v1');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch { return route.fulfill({ status: 404, body: 'nf' }); }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const cfg = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: ROOT_SID,
    }));
    cfg(); sessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') cfg();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(300);
  return page;
}

function headInfo(name) {
  return { name, kind: 'Delegate', sessionId: HEAD_SID, status: 'Processing', startedAt: 0, parentSessionId: ROOT_SID };
}

/** 四态夹具：运行中组头 + 子行里含 completed（应消失）/ failed / cancelled / pending-recovery。 */
const STATES = {
  running: { title: '运行中', children: [
    { taskId: 'store-run-1', status: 'running', description: '在跑的子代理' },
    { taskId: 'store-run-2', status: 'running', description: '在跑的子代理（二）' },
  ] },
  completed: { title: '正常完成（已自动消失）', children: [
    { taskId: 'store-run-3', status: 'running', description: '在跑的子代理' },
    { taskId: 'store-done-1', status: 'completed', description: '正常完成——不应出现在列表' },
  ] },
  failed: { title: '异常（failed/cancelled）', children: [
    { taskId: 'store-fail-1', status: 'failed', description: '失败的子代理' },
    { taskId: 'store-cancel-1', status: 'cancelled', description: '被取消的子代理' },
  ] },
  interrupted: { title: '中断（待恢复）', children: [
    { taskId: 'store-resume-1', status: 'pending-recovery', description: '重启中断 · 待恢复' },
  ] },
};

async function seed(page, children) {
  const fx = {
    rows: [{
      taskNo: '88', delegateId: HEAD_SID, title: '行级清理与恢复批', name: '行级批',
      executor: 'nebflow', status: 'running', external: false, project: '',
      createdAt: T0, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: children.map((c) => ({
        taskId: c.taskId, parentSessionId: HEAD_SID, agentName: 'stand',
        description: c.description, status: c.status, source: 'subagent', spawnedAt: T0, retryCount: 0,
      })),
    },
  };
  await page.evaluate((f) => import('/js/delegateChainStub.js').then((m) => m.__setFixture(f)), fx);
  await page.evaluate(({ sid, head }) => import('/js/state.js').then((m) => {
    m.default.sessionBgAgents[sid] = { [head.sessionId]: head };
    m.default.updateBgAgentIndicator();
  }), { sid: ROOT_SID, head: headInfo('行级批') });
}

async function openPanel(page, mobile) {
  if (mobile) {
    await page.evaluate(() => document.body.classList.add('mobile-layer'));
    await page.evaluate(() => document.getElementById('bgagent-indicator').click());
  } else {
    await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
    await page.click('#bgagent-indicator');
  }
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
  await page.waitForTimeout(250);
}

const measures = (page) => page.evaluate((sel) => {
  const list = document.querySelector(sel);
  const rows = [...(list ? list.children : [])].filter((el) => el.classList.contains('bg-task-row'));
  return {
    rowSids: rows.map((el) => el.getAttribute('data-node-session-id') || el.getAttribute('data-child-session') || ''),
    rowTotal: list ? list.getAttribute('data-bg-row-total') : null,
    overflowX: list ? list.scrollWidth - list.clientWidth : -1,
    buttons: rows.map((el) => [...el.querySelectorAll('.bg-row-btn')].map((b) => ({
      text: (b.textContent || '').trim(),
      aria: b.getAttribute('aria-label') || '',
      title: b.getAttribute('title') || '',
      clear: b.getAttribute('data-bg-row-clear') || '',
      restore: b.getAttribute('data-bg-restore') || '',
      w: Math.round(b.getBoundingClientRect().width),
      h: Math.round(b.getBoundingClientRect().height),
      round: getComputedStyle(b).borderTopLeftRadius,
    }))),
  };
}, LIST);

const browser = await chromium.launch();
let failures = 0;
const ok = (name, cond, extra = '') => {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? ' — ' + extra : ''}`);
  if (!cond) failures++;
};

for (const scheme of ['light', 'dark']) {
  for (const [key, def] of Object.entries(STATES)) {
    for (const [label, vp] of [['1280', { width: 1280, height: 800 }], ['390', { width: 390, height: 844 }]]) {
      const mobile = label === '390';
      const page = await makePage(browser, { ...vp, colorScheme: scheme });
      await seed(page, def.children);
      await openPanel(page, mobile);
      const m = await measures(page);
      const file = `row-actions-${key}-${label}-${scheme}.png`;
      const shot = page.locator('#bg-dropdown');
      await shot.screenshot({ path: join(OUT, file) });
      const rec = { state: key, stateTitle: def.title, width: label, theme: scheme, file, ...m };
      results.push(rec);
      // 机械读数（与 spec 同尺，截图不是孤证）
      ok(`${key}/${label}/${scheme} 行有圆钮`, m.buttons.flat().length > 0, JSON.stringify(m.rowSids));
      ok(`${key}/${label}/${scheme} 圆钮零文字+有 aria`,
        m.buttons.flat().every((b) => b.text === '' && b.aria.length > 0));
      ok(`${key}/${label}/${scheme} 无横向溢出`, m.overflowX <= 0, 'overflowX=' + m.overflowX);
      if (key === 'completed') {
        ok(`${key}/${label}/${scheme} completed 行已消失`, !m.rowSids.includes('store-done-1'), JSON.stringify(m.rowSids));
      }
      if (key === 'interrupted') {
        // 只看中断那一行：它必须有恢复＋删除两枚（其他行的删除钮不参与本断言）。
        const rowIdx = m.rowSids.indexOf('store-resume-1');
        const b = rowIdx >= 0 ? m.buttons[rowIdx] : [];
        ok(`${key}/${label}/${scheme} 中断行恢复+删除两枚圆钮`,
          b.length === 2 && b.some((x) => x.restore === 'store-resume-1') && b.some((x) => x.clear === 'store-resume-1'),
          JSON.stringify(b.map((x) => ({ r: x.restore, c: x.clear }))));
      }
      await page.context().close();
    }
  }
}
await browser.close();
writeFileSync(join(OUT, 'capture-results.json'), JSON.stringify({ failures, results }, null, 2));
console.log(`\n${failures === 0 ? 'ALL PASS' : failures + ' FAILED'} · ${results.length} shots → ${OUT}`);
process.exit(failures === 0 ? 0 : 1);
