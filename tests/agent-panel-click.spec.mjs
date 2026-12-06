// agent-panel-click.spec.mjs — 后台智能体面板：行跳动导致点不进去 + 「浏览器围观」按钮仅 BU 在用才显示。
//
// 判据：
//   1. 连点命中：刷新进行中（pointerdown→刷新→pointerup）与刷新后连点各 N=20 次，成功率 100%；
//   2. 行几何稳定：采样期间同一行 rect（top/height/offsetTop）抖动 0px、scrollTop 不被刷新重置；
//   3. 围观按钮：BU 活动态存在→显示且可点；退出→不显示（不是灰态占位）；两态下行高相等；
//   4. 视口与主题覆盖：手机 390×844 与桌面 1440×900、深浅两档（dark / light）。
//
// Run: npx playwright test tests/agent-panel-click.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const ROOT_SID = 'apc-root-session';
const LIST = '#bg-dropdown .bg-section-agents .bg-dropdown-list';
const ROWS = LIST + ' .bg-task-row';
const EVIDENCE_DIR = process.env.APC_EVIDENCE_DIR || '';

let mainFrames = [];
let restoreCalls = [];

function makeAgents(count = 10, { buSession = true, takingOver = true, toolLabel = '', withTask = true } = {}) {
  const list = [];
  for (let i = 0; i < count; i++) {
    const sid = `apc-agent-${i}`;
    const isBu = i === 1;
    const isRecoverable = i === 2;
    list.push({
      sessionId: sid,
      agentId: sid,
      rootSessionId: ROOT_SID,
      agentName: `Agent-${i}-测试智能体长名称展示`,
      kind: 'Delegate',
      status: isRecoverable ? 'pending-recovery' : 'Processing',
      taskStatus: isRecoverable ? 'pending-recovery' : undefined,
      active: !isRecoverable,
      currentTool: i === 0 ? toolLabel : (withTask ? 'read_file' : ''),
      task: withTask ? `执行任务摘要内容第 ${i} 号，保持面板行结构稳定` : '',
      mailAddress: `node:apc-${i}`,
      browserWatch: isBu
        ? {
            available: true,
            session: buSession,
            takingOver: buSession && takingOver,
            pendingRequest: null,
            windows: buSession
              ? [{ session: 'bu-s1', tabId: 'tab-1', title: 'Example', url: 'https://example.com', takingOver }]
              : [],
          }
        : null,
    });
  }
  return list;
}

async function bootApp(page, { theme = 'light', mobile = false } = {}) {
  mainFrames = [];
  restoreCalls = [];
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.addInitScript(({ th }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('theme', th);
    document.documentElement.setAttribute('data-theme', th);
  }, { th: theme });

  page.on('dialog', (d) => { d.dismiss().catch(() => {}); });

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
    } catch {
      return route.fulfill({ status: 404, body: 'nf' });
    }
  });

  await page.route('**/api/delegates/restore', (route) => {
    let body = null;
    try { body = JSON.parse(route.request().postData() || '{}'); } catch { body = null; }
    restoreCalls.push(body);
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true }) });
  });

  await page.routeWebSocket(/\/ws(\?|$)/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      mainFrames.push(m);
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'browserWatchTicket') {
        ws.send(JSON.stringify({
          type: 'browserWatchTicketResult',
          agentSessionId: m.agentSessionId,
          session: m.session || '',
          tabId: m.tabId || '',
          ticket: `wtk-${m.agentSessionId}`,
        }));
      }
    });
  });

  await page.routeWebSocket(/browser-watch$/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'start') ws.send(JSON.stringify({ type: 'status', ready: true }));
    });
  });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });

  await page.evaluate((th) => {
    document.documentElement.setAttribute('data-theme', th);
  }, theme);
  if (mobile) {
    await page.evaluate(() => document.body.classList.add('mobile-layer'));
  }
  await page.waitForTimeout(200);
}

async function injectAgents(page, agents) {
  return page.evaluate(async (list) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'activeAgents', agents: list }) });
  }, agents);
}

async function openPanel(page, { mobile = false } = {}) {
  if (!mobile) {
    await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
  }
  await page.evaluate(() => document.getElementById('bgagent-indicator').click());
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
  await page.waitForTimeout(150);
}

test('T1 连点命中：刷新进行中（down→刷新→up）与刷新后连点各 N=20 次，成功率 100%', async ({ page }) => {
  await bootApp(page, { theme: 'light', mobile: false });
  await injectAgents(page, makeAgents(6, { buSession: true, takingOver: true, toolLabel: 'read_file' }));
  await openPanel(page);

  if (EVIDENCE_DIR) {
    mkdirSync(EVIDENCE_DIR, { recursive: true });
    await page.locator('#bg-dropdown').screenshot({ path: join(EVIDENCE_DIR, `${process.env.APC_SHOT_PREFIX || 'shot'}-panel-desktop.png`) });
  }

  // 1) 刷新进行中连点 N=20 次：pointerdown → 触发刷新 → pointerup（测试地址 chip 复制，不会关闭面板）
  await page.evaluate((sel) => {
    window.__apcCopyHits = 0;
    const list = document.querySelector(sel);
    list?.addEventListener('click', (e) => {
      if (e.target && e.target.closest && e.target.closest('[data-bg-copy]')) {
        window.__apcCopyHits++;
      }
    });
  }, LIST);

  let duringRefreshHits = 0;
  for (let i = 0; i < 20; i++) {
    const beforeHits = await page.evaluate(() => window.__apcCopyHits);
    const chip = page.locator(`${ROWS}[data-node-session-id="apc-agent-1"] [data-bg-copy]`);
    const box = await chip.boundingBox();
    expect(box, `第 ${i} 次地址 chip 必须有可见几何`).toBeTruthy();
    const cx = box.x + box.width / 2;
    const cy = box.y + box.height / 2;

    await page.mouse.move(cx, cy);
    await page.mouse.down();
    // 恰好在按下与抬起之间触发快照刷新 + 镜像刷新事件
    await injectAgents(page, makeAgents(6, { buSession: true, takingOver: true, toolLabel: i % 2 === 0 ? 'grep' : 'read_file' }));
    await page.evaluate(() => window.dispatchEvent(new CustomEvent('delegate-chain-mirror-updated')));
    await page.mouse.up();
    await page.waitForTimeout(20);

    const afterHits = await page.evaluate(() => window.__apcCopyHits);
    if (afterHits > beforeHits) duringRefreshHits++;
  }

  // 2) 刷新后连点 N=20 次
  let afterRefreshHits = 0;
  for (let i = 0; i < 20; i++) {
    await injectAgents(page, makeAgents(6, { buSession: true, takingOver: true, toolLabel: i % 2 === 0 ? 'bash' : 'read_file' }));
    const beforeHits = await page.evaluate(() => window.__apcCopyHits);
    const chip = page.locator(`${ROWS}[data-node-session-id="apc-agent-1"] [data-bg-copy]`);
    await chip.click();
    await page.waitForTimeout(20);
    const afterHits = await page.evaluate(() => window.__apcCopyHits);
    if (afterHits > beforeHits) afterRefreshHits++;
  }

  console.log(`[APC_METRIC] duringRefreshHits=${duringRefreshHits}/20 (${(duringRefreshHits / 20 * 100).toFixed(0)}%) afterRefreshHits=${afterRefreshHits}/20 (${(afterRefreshHits / 20 * 100).toFixed(0)}%)`);
  expect(duringRefreshHits, '刷新进行中连点 20 次必须 100% 命中').toBe(20);
  expect(afterRefreshHits, '刷新后连点 20 次必须 100% 命中').toBe(20);
});

test('T2 行几何稳定：刷新采样期间同一行 rect 抖动 0px、scrollTop 不被刷新重置', async ({ page }) => {
  await bootApp(page, { theme: 'dark', mobile: false });
  // apc-agent-0 无 task 摘要，模拟 currentTool 从无到有再到无的真实刷新
  await injectAgents(page, makeAgents(12, { buSession: true, takingOver: false, toolLabel: '', withTask: false }));
  await openPanel(page);

  // 滚动容器是 #bg-dropdown（chat.css:351 overflow-y:auto）
  const scrollSetup = await page.evaluate(() => {
    const dd = document.getElementById('bg-dropdown');
    if (!dd) return { ok: false };
    dd.style.maxHeight = '280px';
    dd.scrollTop = 72;
    return { ok: true, scrollTop: dd.scrollTop, scrollHeight: dd.scrollHeight, clientHeight: dd.clientHeight };
  });
  expect(scrollSetup.ok).toBe(true);
  expect(scrollSetup.scrollTop).toBeGreaterThan(0);

  const samples = [];
  for (let i = 0; i < 30; i++) {
    const tool = i % 3 === 0 ? '' : (i % 3 === 1 ? 'read_file' : 'mcp_client_tools_very_long_tool_name_check');
    await injectAgents(page, makeAgents(12, { buSession: true, takingOver: i % 2 === 0, toolLabel: tool, withTask: false }));
    await page.waitForTimeout(40);

    const sample = await page.evaluate((sel) => {
      const dd = document.getElementById('bg-dropdown');
      const list = document.querySelector(sel);
      const row = list?.querySelector('[data-node-session-id="apc-agent-2"]');
      if (!dd || !row) return null;
      const r = row.getBoundingClientRect();
      return {
        top: Math.round(r.top * 100) / 100,
        height: Math.round(r.height * 100) / 100,
        offsetTop: row.offsetTop,
        scrollTop: dd.scrollTop,
      };
    }, LIST);
    expect(sample).toBeTruthy();
    samples.push(sample);
  }

  const tops = samples.map((s) => s.top);
  const heights = samples.map((s) => s.height);
  const offsetTops = samples.map((s) => s.offsetTop);
  const scrollTops = samples.map((s) => s.scrollTop);

  const topJitter = Math.max(...tops) - Math.min(...tops);
  const heightJitter = Math.max(...heights) - Math.min(...heights);
  const offsetJitter = Math.max(...offsetTops) - Math.min(...offsetTops);
  const scrollJitter = Math.max(...scrollTops) - Math.min(...scrollTops);

  console.log(`[APC_JITTER] topJitter=${topJitter}px heightJitter=${heightJitter}px offsetJitter=${offsetJitter}px scrollJitter=${scrollJitter}px scrollTops=[${Math.min(...scrollTops)}..${Math.max(...scrollTops)}]`);

  expect(topJitter, '同一行 top 抖动必须为 0px').toBe(0);
  expect(heightJitter, '同一行 height 抖动必须为 0px').toBe(0);
  expect(offsetJitter, '同一行 offsetTop 抖动必须为 0px').toBe(0);
  expect(scrollJitter, '列表 scrollTop 不得被刷新重置或抖动').toBe(0);
});

for (const cfg of [
  { name: '桌面 1440×900 浅色', mobile: false, theme: 'light' },
  { name: '桌面 1440×900 深色', mobile: false, theme: 'dark' },
  { name: '手机 390×844 浅色', mobile: true, theme: 'light' },
  { name: '手机 390×844 深色', mobile: true, theme: 'dark' },
]) {
  test(`T3 围观按钮两态与行高一致性（${cfg.name}）`, async ({ page }) => {
    await bootApp(page, { theme: cfg.theme, mobile: cfg.mobile });

    // 状态 A：BU 活动态存在（available: true, session: true）
    await injectAgents(page, makeAgents(4, { buSession: true, takingOver: true }));
    await openPanel(page, { mobile: cfg.mobile });

    const activeWatch = page.locator(`${ROWS}[data-node-session-id="apc-agent-1"] [data-bg-watch="apc-agent-1"]`);
    await expect(activeWatch, 'BU 活动态存在时围观按钮必须显示').toBeVisible();
    await expect(activeWatch).not.toHaveAttribute('aria-disabled', 'true');

    const activeRowRect = await page.locator(`${ROWS}[data-node-session-id="apc-agent-1"]`).evaluate((el) => {
      const r = el.getBoundingClientRect();
      return { top: r.top, height: r.height, width: r.width };
    });

    // 点击围观按钮必须可点并发送 browserWatchTicket
    await activeWatch.click();
    await expect.poll(() => mainFrames.filter((f) => f.type === 'browserWatchTicket').length).toBeGreaterThan(0);

    if (EVIDENCE_DIR && !cfg.mobile && cfg.theme === 'light') {
      mkdirSync(EVIDENCE_DIR, { recursive: true });
      await page.locator(`${ROWS}[data-node-session-id="apc-agent-1"]`).screenshot({
        path: join(EVIDENCE_DIR, `${process.env.APC_SHOT_PREFIX || 'shot'}-watch-active.png`),
      });
    }

    // 状态 B：BU 退出（available: true, session: false）→ 按钮必须完全隐藏（不在 DOM 或不可见，不是灰态占位）
    await injectAgents(page, makeAgents(4, { buSession: false, takingOver: false }));
    await page.waitForTimeout(100);

    const idleWatchCount = await page.locator(`${ROWS}[data-node-session-id="apc-agent-1"] [data-bg-watch]`).count();
    const idleRowRect = await page.locator(`${ROWS}[data-node-session-id="apc-agent-1"]`).evaluate((el) => {
      const r = el.getBoundingClientRect();
      return { top: r.top, height: r.height, width: r.width };
    });

    if (EVIDENCE_DIR && !cfg.mobile && cfg.theme === 'light') {
      await page.locator(`${ROWS}[data-node-session-id="apc-agent-1"]`).screenshot({
        path: join(EVIDENCE_DIR, `${process.env.APC_SHOT_PREFIX || 'shot'}-watch-idle.png`),
      });
    }

    console.log(`[APC_WATCH ${cfg.name}] activeRect=${JSON.stringify(activeRowRect)} idleRect=${JSON.stringify(idleRowRect)} idleWatchCount=${idleWatchCount}`);

    expect(idleWatchCount, 'BU 不活跃时围观按钮必须隐藏（不得灰态占位）').toBe(0);
    expect(Math.abs(activeRowRect.height - idleRowRect.height), '围观按钮进出不得改变行高').toBeLessThanOrEqual(0.5);
  });
}
