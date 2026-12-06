// bu-watchpanel.spec.mjs — BU 按需围观入口批 · 支2：面板行围观钮三态闸。
//
// 依据（设计稿 §二）：行右槽动作区、恢复钮之前一枚 globe 圆钮——三态由引擎快照行
// `browserWatch` 投影单点决定（前端零推导）：未挂载 = 零钮；挂载无活跃会话 = 禁用态
// tooltip「暂无活跃浏览器会话」；有会话 = 可点（索票 → 建 `browser-watch:<id>` 签并
// 激活/幂等聚焦）；接管中 = 品牌绿状态点 + tooltip「接管中——围观画面照常可开」。
// 接管开始时在场非激活的围观签落未读点、不切签（A9，canvas markTabUnread 单点）。
//
// 断言面（P = panel；每条都是机械读数）：
//   P1 (A1) 未挂载行（browserWatch 缺席/available=false）零围观钮。
//   P2 (A2) 挂载无会话：钮 aria-disabled="true"（**不再用原生 disabled**——原生
//      disabled 会吞掉点击，触屏又不渲染 title，手机上就是一枚不会说话的死按钮；
//      作者令 2026-12-06「灰了必须给解释」）+ title = i18n subagents.watchTipIdle
//      （zh-CN 逐字「暂无活跃浏览器会话」）+ 点一下出**可见**带理由提示且不发索票帧。
//   P3 (A3) 挂载有会话：点钮 ⇒ 主 /ws 发出 {type:'browserWatchTicket', agentSessionId}
//      ⇒ 回执票到手 ⇒ canvas 出 `browser-watch:<sid>` 签（围观 viewer 面）；再点 ⇒
//      签数不变（幂等聚焦）。
//   P4 (A8) takingOver=true：钮带 .bg-watch-dot 状态点 + title = i18n
//      subagents.watchTipTakingOver（zh-CN 逐字「接管中——围观画面照常可开」）。
//   P5 (A9) 接管开始（takingOver false→true）时非激活的围观签落 .nf-unread，且
//      激活签不旁落（不发生切签）。
//
// 数据面 = 静态 web 资产 + routeWebSocket 双路由（主 /ws 容忍 ?clientId 重连腿 +
// /ws/browser-watch），零后端、零 sbt。
// Run: npx playwright test tests/bu-watchpanel.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const ROOT_SID = 'buwp-root-session';
const AGENT_IDLE = 'buwp-agent-idle';
const AGENT_LIVE = 'buwp-agent-live';
const AGENT_TAKING = 'buwp-agent-taking';
const AGENT_FLIP = 'buwp-agent-flip';
const AGENT_OFF = 'buwp-agent-off';

let mainFrames = [];

function agentRow(sessionId, watch, extras = {}) {
  // active/status = 引擎权威活性位（panelRowActivity 投影）——面板计数只认「真在跑」。
  return { sessionId, agentId: sessionId, rootSessionId: ROOT_SID, agentName: 'BU-agent', kind: 'Delegate', status: 'Processing', active: true, browserWatch: watch, ...extras };
}

async function bootApp(page) {
  mainFrames = [];
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  // 索票错误腿会弹 alert（现状错误面）；模态阻塞 click 收尾检查 ⇒ 挂自动关闭。
  page.on('dialog', d => { d.dismiss().catch(() => {}); });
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
  // 主 /ws 先注册（重连握手带 ?clientId= 查询串，模式必须容忍）；围观面后注册精确覆盖。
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
      // 索票：有会话即发票（行名 BU-agent 同回）。
      else if (m.type === 'browserWatchTicket') ws.send(JSON.stringify({ type: 'browserWatchTicketResult', agentSessionId: m.agentSessionId, session: m.session || '', tabId: m.tabId || '', ticket: `wtk-${m.agentSessionId}-${m.tabId || 'default'}` }));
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
  await page.waitForTimeout(300);
}

/** 注入快照行（走 main.js onMessage('activeAgents') 同一条合并单点）。 */
async function injectAgents(page, agents) {
  return page.evaluate(async (list) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'activeAgents', agents: list }) });
  }, agents);
}

async function openPanel(page) {
  // 徽标读口 = 子智能体徽标 #bgagent-indicator（sessionBgAgents/updateBgAgentIndicator
  // 单点驱动）——#bg-indicator 是后台任务徽标（backgroundTaskUpdate 帧），本批行集
  // 永远点不亮它（P1-P4 首跑 8s 超时的根因）。carrier 仍是共用的 #bg-dropdown。
  await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
  await page.click('#bgagent-indicator');
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
  await page.waitForTimeout(200);
}

const rowOf = (page, sid) => page.locator(`[data-bg-watch="${sid}"]`).locator('..');

async function i18nValue(page, key) {
  return page.evaluate(async (k) => (await import('/js/i18n.js')).t(k), key);
}

test('P1+P2 (A1/A2) 未挂载零钮；挂载无会话 = aria 禁用态 + 逐字 tooltip + 点击出带理由提示', async ({ page }) => {
  await bootApp(page);
  await injectAgents(page, [
    agentRow(AGENT_IDLE, { available: true, session: false, takingOver: false, pendingRequest: null }),
    agentRow(AGENT_OFF, null),
  ]);
  await openPanel(page);
  // 未挂载行：零钮（falsy 契约）。
  await expect(page.locator(`[data-bg-watch="${AGENT_OFF}"]`)).toHaveCount(0);
  // 挂载无会话：灰态 = aria-disabled（不是原生 disabled：原生 disabled 吞点击，
  // 触屏不渲染 title ⇒ 死按钮；作者令 2026-12-06「灰了必须给解释」）+ tooltip 逐字。
  const idle = page.locator(`[data-bg-watch="${AGENT_IDLE}"]`);
  await expect(idle).toHaveCount(1);
  expect(await idle.getAttribute('aria-disabled')).toBe('true');
  expect(await idle.getAttribute('disabled')).toBeNull();
  // 原生 DOM 属性仍然是「可用」（真·disabled 才是 true）——这正是 aria-disabled 的
  // 用途：语义上说不可用，指针/键盘事件照常到达处理器。注：Playwright 的
  // toBeDisabled() 会把 aria-disabled 也算成 disabled（ARIA 口径），所以这里断言
  // DOM 属性而不是那个 helper。
  expect(await idle.evaluate((el) => el.disabled)).toBe(false);
  expect(await idle.evaluate((el) => el.tabIndex)).toBeGreaterThanOrEqual(0);
  expect(await idle.getAttribute('title')).toBe(await i18nValue(page, 'subagents.watchTipIdle'));
  expect(await i18nValue(page, 'subagents.watchTipIdle')).toBe('暂无活跃浏览器会话');
  // 视觉灰保留族内 0.5 档（与原生 disabled 逐值同档）。
  expect(await idle.evaluate((el) => getComputedStyle(el).opacity)).toBe('0.5');
  // 状态点缺席（非接管中）。
  await expect(idle.locator('.bg-watch-dot')).toHaveCount(0);
  // 灰态点击 = 可见带理由提示（『围观未开启：暂无活跃浏览器会话』），且**不发索票帧**。
  // 注：force 是因为 Playwright 的 actionability 闸把 `aria-disabled` 也算「未启用」而
  // 拒绝点（浏览器本身不拦——aria-disabled 只是语义，真机/触屏点击照常派发，这正是它
  // 相对原生 disabled 的全部价值）。force 仍发送真实指针事件到元素坐标，故处理器确实
  // 被打到：下面的 toast 就是它跑过的证据。
  const ticketsBefore = mainFrames.filter((m) => m.type === 'browserWatchTicket').length;
  await idle.click({ force: true });
  // 提示面按在场画布选面（showToast 单点：canvas 在场 → #canvas-notify-host 的
  // .cnx-pill[data-tone=error]；否则 .nebflow-toast）——断言取并集，不靠截图。
  const toast = page.locator('.nebflow-toast-error .nebflow-toast-msg, .cnx-pill[data-tone="error"]')
    .filter({ hasText: '暂无活跃浏览器会话' });
  await expect(toast.first()).toBeVisible({ timeout: 4000 });
  await expect(toast.first()).toContainText('围观未开启');
  expect(mainFrames.filter((m) => m.type === 'browserWatchTicket').length).toBe(ticketsBefore);
});

test('P3 (A3) 点钮索票 → 建签激活；再点幂等聚焦（签数不变）', async ({ page }) => {
  await bootApp(page);
  await injectAgents(page, [agentRow(AGENT_LIVE, { available: true, session: true, takingOver: false, pendingRequest: null })]);
  await openPanel(page);
  const live = page.locator(`[data-bg-watch="${AGENT_LIVE}"]`);
  await expect(live).toHaveCount(1);
  await expect(live).toBeEnabled();
  await live.click();
  await page.waitForTimeout(400);
  // 索票帧：关联 agentSessionId 一致。
  const tickets = mainFrames.filter((m) => m.type === 'browserWatchTicket');
  expect(tickets.length).toBeGreaterThanOrEqual(1);
  expect(tickets.at(-1).agentSessionId).toBe(AGENT_LIVE);
  // 建签：canvas 出 browser-watch 签 + 围观 viewer 面。
  await expect(page.locator('.canvas-tab', { hasText: '浏览器围观 · BU-agent' })).toHaveCount(1);
  await expect(page.locator('.takeover-viewer')).toHaveCount(1);
  // 再点（幂等聚焦）：签数不变。
  await page.locator(`[data-bg-watch="${AGENT_LIVE}"]`).click();
  await page.waitForTimeout(300);
  await expect(page.locator('.canvas-tab', { hasText: '浏览器围观 · BU-agent' })).toHaveCount(1);
});

test('P4 (A8) takingOver：状态点 + 逐字 tooltip', async ({ page }) => {
  await bootApp(page);
  await injectAgents(page, [agentRow(AGENT_TAKING, { available: true, session: true, takingOver: true, pendingRequest: null })]);
  await openPanel(page);
  const taking = page.locator(`[data-bg-watch="${AGENT_TAKING}"]`);
  await expect(taking).toHaveCount(1);
  await expect(taking).toBeEnabled();
  await expect(taking.locator('.bg-watch-dot')).toHaveCount(1);
  expect(await taking.getAttribute('title')).toBe(await i18nValue(page, 'subagents.watchTipTakingOver'));
  expect(await i18nValue(page, 'subagents.watchTipTakingOver')).toBe('接管中——围观画面照常可开');
});

test('P5 (A9) 接管开始翻转：非激活围观签落 .nf-unread，激活签不旁落', async ({ page }) => {
  await bootApp(page);
  await injectAgents(page, [
    agentRow(AGENT_FLIP, { available: true, session: true, takingOver: false, pendingRequest: null }),
  ]);
  await openPanel(page);
  // 先开 AGENT_FLIP 的围观签（激活）。
  await page.locator(`[data-bg-watch="${AGENT_FLIP}"]`).click();
  await expect(page.locator('.takeover-viewer')).toHaveCount(1);
  // 制造「非激活围观签」：开一枚异预览组签（generic ≠ browser-watch 组）并激活它
  // ——围观签在场但非激活。产品事实（canvas.js openTab 预览替换语义）：同组再开
  // 另一 agent 的围观 = 替换（browser-watch 一个槽位，旧签连面移除），所以「非激活
  // 围观签」只能经跨组换签产生——这正是 A9 的生产场景（人点了别的签）。
  await page.evaluate(() => import('/js/canvas.js').then((c) => c.openTab('buwp-other-tab', '其他签', { type: 'generic' })));
  // 翻转：AGENT_FLIP takingOver false→true ⇒ 其签落未读点；激活签不旁落、不切签。
  await injectAgents(page, [
    agentRow(AGENT_FLIP, { available: true, session: true, takingOver: true, pendingRequest: null }),
  ]);
  const flipTab = page.locator('.canvas-tab[data-tab-id="browser-watch:buwp-agent-flip"]');
  await expect(flipTab).toHaveClass(/nf-unread/);
  // 精确读数：未读点只此一枚；激活位仍在异组签上（markTabUnread 单点自闸 active）。
  await expect(page.locator('.canvas-tab.nf-unread')).toHaveCount(1);
  const otherTab = page.locator('.canvas-tab[data-tab-id="buwp-other-tab"]');
  await expect(otherTab).toHaveClass(/active/);
  await expect(flipTab).not.toHaveClass(/active/);
});

test('P6 多窗口按每窗口一画布页打开（默认聚焦接管中/待接管页、无窗口条、负控单窗）', async ({ page }) => {
  await bootApp(page);
  await injectAgents(page, [
    agentRow(AGENT_LIVE, {
      available: true,
      session: true,
      takingOver: true,
      pendingRequest: 'req-p6',
      windows: [
        { session: 'bs-1', tabId: 'tab-2', title: 'Docs', url: 'https://docs.example.com/guide', takingOver: false, pendingRequest: 'req-p6' },
        { session: 'bs-1', tabId: 'tab-1', title: 'GitHub', url: 'https://github.com/org/repo?token=secret', takingOver: true, pendingRequest: null },
      ],
    }),
  ]);
  await openPanel(page);
  await page.locator(`[data-bg-watch="${AGENT_LIVE}"]`).click();

  // 无 .bu-window-bar，且为 2 个窗口各开 1 个画布标签页
  await expect(page.locator('.bu-window-bar')).toHaveCount(0);
  const tabs = page.locator('#canvas-tab-bar .canvas-tab[data-tab-id^="browser-watch:"]');
  await expect(tabs).toHaveCount(2);

  // 默认聚焦正在接管中的那一页（tab-1: GitHub · github.com），标题脱敏且头部带「接管中」
  await expect(page.locator('#canvas-title-name')).toHaveText('GitHub · github.com');
  await expect(page.locator('#canvas-bu-status')).toBeVisible();
  await expect(page.locator('#canvas-bu-status')).toHaveText('接管中');
  expect(await page.locator('#canvas-title-name').textContent()).not.toContain('secret');

  // 切到另一页（tab-2: Docs · docs.example.com），头部更新为「待接管」
  await page.evaluate(async (id) => {
    const { setActiveTab } = await import('/js/canvas.js');
    setActiveTab(id);
  }, `browser-watch:${AGENT_LIVE}:bs-1:tab-2`);
  await expect(page.locator('#canvas-title-name')).toHaveText('Docs · docs.example.com');
  await expect(page.locator('#canvas-bu-status')).toHaveText('待接管');
});
