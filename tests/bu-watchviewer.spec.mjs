// bu-watchviewer.spec.mjs — BU 按需围观入口批 · 支3：围观签只读模式闸。
//
// 依据（设计稿 §三）：围观与接管共用同一查看器两种模式——围观态砍掉一切输入
// 控件只留看（A4 前端半：元素选择/键盘/输入转发/完成钮**不渲染**，DOM 里无此
// 通道；保留 1–3x 缩放）；「接入接管」桥仅在途请求在场时出现（A5：快照行
// browserWatch.pendingRequest 是唯一读数；点击走既有 browserTakeoverTicket 索票
// 链、关联号一致）。连接走只读 /ws/browser-watch（start {ticket}）。
//
// 断言面（W = watch viewer；每条都是机械读数）：
//   W1 (A4) 围观签五件：画面台 + 状态行「围观中」(i18n) + 缩放对在场；
//      输入族全缺席（select/键盘/textarea/更多/完成/菜单）。
//   W2 帧腿：/ws/browser-watch 收 start{ticket} → 回 status{ready} → 回 frame ⇒
//      img.src = data:image/jpeg;base64,...（画面台吃帧）。
//   W3 (A5) 桥两态：快照无 pendingRequest ⇒ 桥隐藏；带 pendingRequest='req-777'
//      的快照到 ⇒ 桥可见、文案 = i18n browserWatch.bridge（zh-CN 逐字「接入接管」）。
//   W4 (A5) 点桥 ⇒ 主 /ws 发出 {type:'browserTakeoverTicket', correlationId:'req-777'}
//      （索票链一致）；再收无 pendingRequest 的快照 ⇒ 桥重新隐藏。
//
// 数据面 = 静态 web 资产 + routeWebSocket 双路由（主 /ws + /ws/browser-watch），
// 零后端、零 sbt。
// Run: npx playwright test tests/bu-watchviewer.spec.mjs --workers=1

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
const ROOT_SID = 'buwv-root-session';
const AGENT_SID = 'buwv-agent-session';
const TICKET = 'wtk-e2e-1';

let mainFrames = [];
let watchFrames = [];

async function bootApp(page) {
  mainFrames = [];
  watchFrames = [];
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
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
    } catch {
      return route.fulfill({ status: 404, body: 'nf' });
    }
  });
  // 主 /ws：先注册（routeWebSocket 后注册者优先）——重连握手带 ?clientId= 查询串
  // （ws.js wsUrl 拼接），模式必须容忍查询串；browser-watch 专门模式后注册精确覆盖。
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
      else if (m.type === 'browserWatchTicket') ws.send(JSON.stringify({ type: 'browserWatchTicketResult', agentSessionId: m.agentSessionId, session: m.session || 'bs-1', tabId: m.tabId || 'tab-2', ticket: `wtk-switch-${m.tabId || 'tab-2'}` }));
      else if (m.type === 'browserTakeoverTicket') ws.send(JSON.stringify({ type: 'browserTakeoverTicketResult', correlationId: m.correlationId, error: '测试环境不发票' }));
    });
  });
  // 只读围观面：精确锚定 browser-watch（无查询串），后注册覆盖主模式的通配。
  await page.routeWebSocket(/browser-watch$/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      watchFrames.push(m);
      if (m.type === 'start') {
        ws.send(JSON.stringify({ type: 'status', ready: true }));
        ws.send(JSON.stringify({ type: 'frame', frame: { data: 'ZmFrZWpwZWc=', metadata: { deviceWidth: 390, deviceHeight: 844 } } }));
      }
    });
  });
  // 索票链的测试腿回 error 结果 ⇒ requestBrowserTakeover 弹 alert（现状错误面）。
  // 挂自动关闭：模态 alert 会阻塞页面事件循环，click 的收尾检查因此永不返回。
  page.on('dialog', d => { d.dismiss().catch(() => {}); });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

/** 打开围观签（走 canvas openWorkspaceItem 单点——与面板钮/Pop 卡同一条入口链）。 */
async function openWatchTab(page) {
  return page.evaluate(async ({ id, ticket, agentSessionId, agentName }) => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({ id, itemType: 'browser-watch', ticket, agentSessionId, agentName });
  }, { id: `browser-watch:${AGENT_SID}`, ticket: TICKET, agentSessionId: AGENT_SID, agentName: 'BU-agent' });
}

const pane = page => page.locator('.takeover-viewer');

async function i18nValue(page, key) {
  return page.evaluate(async (k) => (await import('/js/i18n.js')).t(k), key);
}

test('W1 (A4 前端半) 围观签只读解剖：无围观中文字/共享缩放胶囊/安全区/输入族全缺席', async ({ page }) => {
  await bootApp(page);
  await openWatchTab(page);
  await expect(pane(page)).toHaveCount(1);
  // 常态零「围观中」文字与 .nf-watch-status；按需提示条隐藏；手写缩放双钮已退役，复用 .canvas-zoom-bar；安全区就位。
  await expect(pane(page).locator('.nf-watch-status')).toHaveCount(0);
  await expect(pane(page).locator('.nf-watch-notice')).toBeHidden();
  await expect(pane(page).locator('.takeover-zoom-in')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-zoom-out')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-zoom')).toHaveCount(1);
  await expect(pane(page).locator('.takeover-viewport.canvas-safe-top')).toHaveCount(1);
  await expect(pane(page).locator('img.takeover-image')).toHaveCount(1);
  // 输入族不渲染（DOM 里无此通道——不是藏起来）：元素选择/键盘/文字输入/平移/
  // 更多菜单/完成钮全部缺席。
  await expect(pane(page).locator('.takeover-select')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-keyboard')).toHaveCount(0);
  await expect(pane(page).locator('textarea')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-finish')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-more')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-menu')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-elements')).toHaveCount(0);
  // 桥（A5）默认缺席（无快照读数 = 不渲染）。
  await expect(pane(page).locator('.nf-watch-bridge')).toBeHidden();
});

test('W2 帧腿：start{ticket} 上行 → ready + frame 下行 → 画面台吃帧', async ({ page }) => {
  await bootApp(page);
  await openWatchTab(page);
  await page.waitForTimeout(300);
  // 上行：只读面只该发出 start（无 input/elements）。
  expect(watchFrames.length).toBeGreaterThanOrEqual(1);
  expect(watchFrames[0]).toEqual({ type: 'start', ticket: TICKET });
  expect(watchFrames.filter((m) => m.type === 'input' || m.type === 'elements')).toHaveLength(0);
  // 下行：帧落画面台。
  const src = await pane(page).locator('img.takeover-image').getAttribute('src');
  expect(String(src || '')).toMatch(/^data:image\/jpeg;base64,/);
});

test('W3+W4 (A5) 桥两态（手形圆钮 + aria/title）与索票链一致', async ({ page }) => {
  await bootApp(page);
  await openWatchTab(page);
  // 快照：该 agent 行带在途请求 ⇒ 桥可见，使用 .canvas-button 手形图标圆钮，无正文文字，aria-label/title = i18n「接入接管」。
  await page.evaluate(async ({ sid, agent }) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'activeAgents', agents: [{ sessionId: agent, agentId: agent, agentName: 'BU-agent', browserWatch: { available: true, session: true, takingOver: false, pendingRequest: 'req-777' } }] }) });
  }, { sid: ROOT_SID, agent: AGENT_SID });
  const bridge = pane(page).locator('.nf-watch-bridge');
  await expect(bridge).toBeVisible();
  await expect(bridge).toHaveClass(/canvas-button/);
  const expectedLabel = await i18nValue(page, 'browserWatch.bridge');
  expect(expectedLabel).toBe('接入接管');
  expect(await bridge.getAttribute('aria-label')).toBe(expectedLabel);
  expect(await bridge.getAttribute('title')).toBe(expectedLabel);
  expect((await bridge.textContent() || '').trim()).toBe('');
  // 点桥 ⇒ 既有索票链，关联号 = 快照行的 pendingRequest。
  await bridge.click();
  await page.waitForTimeout(200);
  const tickets = mainFrames.filter((m) => m.type === 'browserTakeoverTicket');
  expect(tickets.length).toBeGreaterThanOrEqual(1);
  expect(tickets.at(-1).correlationId).toBe('req-777');
  // 请求离场（快照无 pendingRequest）⇒ 桥重新缺席。
  await page.evaluate(async ({ agent }) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'activeAgents', agents: [{ sessionId: agent, agentId: agent, agentName: 'BU-agent', browserWatch: { available: true, session: true, takingOver: false, pendingRequest: null } }] }) });
  }, { agent: AGENT_SID });
  await expect(bridge).toBeHidden();
});

test('W5+W6 (F1) 每窗口独立画布页：独立流、头部脱敏标题+状态、关闭窗口原地提示不自动跳页（含负控）', async ({ page }) => {
  await bootApp(page);
  await page.evaluate(async ({ agent }) => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({
      id: `browser-watch:${agent}:bs-1:tab-1`,
      itemType: 'browser-watch',
      ticket: 'wtk-e2e-1',
      agentSessionId: agent,
      agentName: 'BU-agent',
      session: 'bs-1',
      tabId: 'tab-1',
      title: 'GitHub · github.com',
      buStatus: 'takingOver',
      background: false,
    });
    await openWorkspaceItem({
      id: `browser-watch:${agent}:bs-1:tab-2`,
      itemType: 'browser-watch',
      ticket: 'wtk-switch-tab-2',
      agentSessionId: agent,
      agentName: 'BU-agent',
      session: 'bs-1',
      tabId: 'tab-2',
      title: 'Docs · docs.example.com',
      buStatus: 'pending',
      background: true,
    });
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({
      type: 'activeAgents',
      agents: [{
        sessionId: agent,
        agentId: agent,
        agentName: 'BU-agent',
        browserWatch: {
          available: true,
          session: true,
          takingOver: true,
          pendingRequest: 'req-tab-2',
          windows: [
            { session: 'bs-1', tabId: 'tab-1', title: 'GitHub', url: 'https://www.github.com/org/repo?token=secret123', takingOver: true, pendingRequest: null },
            { session: 'bs-1', tabId: 'tab-2', title: 'Docs', url: 'https://docs.example.com/guide?auth=xyz', takingOver: false, pendingRequest: 'req-tab-2' },
          ],
        },
      }],
    }) });
  }, { agent: AGENT_SID });

  // 无内嵌窗口切换条
  await expect(page.locator('.bu-window-bar')).toHaveCount(0);
  await expect(page.locator('#canvas-tab-bar .canvas-tab[data-tab-id^="browser-watch:"]')).toHaveCount(2);

  // 两页各自独立发起自己的观看流（互不依赖）
  expect(watchFrames.some((m) => m.type === 'start' && m.ticket === 'wtk-e2e-1')).toBe(true);
  expect(watchFrames.some((m) => m.type === 'start' && m.ticket === 'wtk-switch-tab-2')).toBe(true);

  // 当前页（tab-1）：标题脱敏、头部显示「接管中」、无接入桥（pendingRequest=null）
  await expect(page.locator('#canvas-title-name')).toHaveText('GitHub · github.com');
  expect(await page.locator('#canvas-title-name').textContent()).not.toContain('token=');
  await expect(page.locator('#canvas-bu-status')).toHaveText('接管中');
  const pane1 = page.locator(`.canvas-tab-pane[data-tab-id="browser-watch:${AGENT_SID}:bs-1:tab-1"]`);
  const pane2 = page.locator(`.canvas-tab-pane[data-tab-id="browser-watch:${AGENT_SID}:bs-1:tab-2"]`);
  await expect(pane1.locator('.nf-watch-bridge')).toBeHidden();

  // 切到 tab-2：标题脱敏、头部显示「待接管」、接入接管桥可见
  await page.evaluate(async (id) => {
    const { setActiveTab } = await import('/js/canvas.js');
    setActiveTab(id);
  }, `browser-watch:${AGENT_SID}:bs-1:tab-2`);
  await expect(pane2.locator('.nf-watch-bridge')).toBeVisible();
  await expect(page.locator('#canvas-title-name')).toHaveText('Docs · docs.example.com');
  expect(await page.locator('#canvas-title-name').textContent()).not.toContain('auth=');
  await expect(page.locator('#canvas-bu-status')).toHaveText('待接管');

  // 窗口 tab-2 被关掉：当前页原地显示「该窗口已关闭」+「关闭本页」按钮，不自动跳回 tab-1
  await page.evaluate(async ({ agent }) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({
      type: 'activeAgents',
      agents: [{
        sessionId: agent,
        agentId: agent,
        agentName: 'BU-agent',
        browserWatch: {
          available: true,
          session: true,
          takingOver: true,
          windows: [
            { session: 'bs-1', tabId: 'tab-1', title: 'GitHub', url: 'https://www.github.com/org/repo', takingOver: true, pendingRequest: null },
          ],
        },
      }],
    }) });
  }, { agent: AGENT_SID });

  await expect(pane2).toHaveClass(/active/);
  await expect(pane2.locator('.bu-window-closed')).toBeVisible();
  await expect(pane2.locator('.bu-window-closed-text')).toHaveText('该窗口已关闭');
  await expect(pane2.locator('.bu-window-closed-btn')).toHaveText('关闭本页');
  await expect(pane1.locator('.bu-window-closed')).toBeHidden();

  // 点「关闭本页」才关掉 tab-2
  await pane2.locator('.bu-window-closed-btn').click();
  await expect(page.locator('#canvas-tab-bar .canvas-tab[data-tab-id^="browser-watch:"]')).toHaveCount(1);
  await expect(pane1).toHaveClass(/active/);
});
