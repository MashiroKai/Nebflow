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
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const EVIDENCE_DIR = 'D:/stand/stand/.stand/tmp/canvas-cu-bu-live-session-20261208/evidence';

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
let takeoverFrames = [];
let takeoverSockets = [];

async function bootApp(page, { theme = 'dark' } = {}) {
  mainFrames = [];
  watchFrames = [];
  takeoverFrames = [];
  takeoverSockets = [];
  await page.addInitScript((t) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', t);
  }, theme);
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
      else if (m.type === 'browserTakeoverTicket') ws.send(JSON.stringify({ type: 'browserTakeoverTicketResult', correlationId: m.correlationId, ticket: `tk-reconnected-${m.correlationId}`, agentSessionId: AGENT_SID, agentName: 'BU-agent', session: 'bs-1', tabId: 'tab-1' }));
    });
  });
  // 只读围观面：精确锚定 browser-watch（无查询串），后注册覆盖主模式的通配。
  await page.routeWebSocket(/browser-watch$/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      watchFrames.push(m);
      if (m.type === 'start') {
        ws.send(JSON.stringify({ type: 'status', ready: true }));
        ws.send(JSON.stringify({ type: 'frame', frame: { data: '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA=', metadata: { deviceWidth: 390, deviceHeight: 844 } } }));
      }
    });
  });
  // 人工接管面：精确锚定 browser-takeover（无查询串）。
  await page.routeWebSocket(/browser-takeover$/, (ws) => {
    takeoverSockets.push(ws);
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      takeoverFrames.push(m);
      if (m.type === 'start') {
        ws.send(JSON.stringify({ type: 'status', ready: true }));
        ws.send(JSON.stringify({ type: 'frame', frame: { data: '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA=', metadata: { deviceWidth: 1280, deviceHeight: 800 } } }));
      } else if (m.type === 'finish') {
        ws.send(JSON.stringify({ type: 'finished' }));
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

test('W1 (M1 只读观察态) 顶部横幅+右下仅缩放/适配胶囊；无接入桥、无主动接管钮、输入族全缺席', async ({ page }) => {
  await bootApp(page);
  await openWatchTab(page);
  await expect(pane(page)).toHaveCount(1);
  // 顶部只读观察横幅在场；按需提示条隐藏；安全区与画面台就位。
  await expect(pane(page).locator('.live-banner-watch')).toBeVisible();
  await expect(pane(page).locator('.nf-watch-notice')).toBeHidden();
  await expect(pane(page).locator('.live-viewer-pills')).toBeVisible();
  await expect(pane(page).locator('.takeover-zoom')).toHaveCount(1);
  await expect(pane(page).locator('.takeover-viewport.canvas-safe-top')).toHaveCount(1);
  await expect(pane(page).locator('img.takeover-image')).toHaveCount(1);
  // 输入族、主动申请接管、旧接入桥全部缺席（DOM 里无此通道）。
  await expect(pane(page).locator('.takeover-select')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-keyboard')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-pan')).toHaveCount(0);
  await expect(pane(page).locator('textarea')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-finish')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-more')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-menu')).toHaveCount(0);
  await expect(pane(page).locator('.takeover-elements')).toHaveCount(0);
  await expect(pane(page).locator('.nf-watch-bridge')).toHaveCount(0);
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

test('W3+W4 (M1 接管态、断开最后一帧保护与交还闭环) 断开立即撤销输入/遮罩可见；交还控制权先撤输入再发 finish', async ({ page }) => {
  await bootApp(page);
  await page.evaluate(async () => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({
      id: 'browser-takeover:tk-m1-1',
      itemType: 'browser-takeover',
      ticket: 'tk-m1-1',
      correlationId: 'corr-m1-1',
      agentSessionId: 'buwv-agent-session',
      agentName: 'BU-agent',
      title: 'GitHub · github.com',
    });
  });
  await expect(pane(page).locator('.live-banner-human')).toBeVisible();
  const finishBtn = pane(page).locator('.takeover-finish');
  await expect(finishBtn).toBeVisible();
  await expect(finishBtn).toHaveText('交还控制权');
  await expect(pane(page).locator('.live-disconnect-overlay')).toBeHidden();

  // 模拟接管通道断开：顶部切为断开态、显示最后一帧恢复遮罩（重连 / 显式交还），输入立即撤销。
  expect(takeoverSockets.length).toBeGreaterThanOrEqual(1);
  await takeoverSockets[0].close();
  await expect(pane(page).locator('.live-banner-disconnected')).toBeVisible();
  await expect(pane(page).locator('.live-disconnect-overlay')).toBeVisible();
  await expect(pane(page).locator('.live-reconnect-btn')).toBeVisible();
  await expect(pane(page).locator('.live-explicit-handback-btn')).toBeVisible();
  // 断开态下点选按钮被撤销，不会向已断通道发 elements。
  const beforeCount = takeoverFrames.length;
  await pane(page).locator('.takeover-select').click({ force: true });
  expect(takeoverFrames.length).toBe(beforeCount);

  // 重开接管连接并点「交还控制权」：先撤销人工输入，再发送 finish 通知后台恢复。
  await pane(page).locator('.live-reconnect-btn').click();
  const activePane = page.locator('.canvas-tab-pane.active.takeover-viewer');
  await expect(activePane.locator('.live-banner-human')).toBeVisible();
  await expect(activePane.locator('.live-disconnect-overlay')).toBeHidden();
  await activePane.locator('.takeover-finish').click();
  await page.waitForTimeout(150);
  expect(takeoverFrames.some((m) => m.type === 'finish')).toBe(true);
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

  // 当前页（tab-1）：标题脱敏、头部显示「接管中」、无旧接入桥（M1 已移除）
  await expect(page.locator('#canvas-title-name')).toHaveText('GitHub · github.com');
  expect(await page.locator('#canvas-title-name').textContent()).not.toContain('token=');
  await expect(page.locator('#canvas-bu-status')).toHaveText('接管中');
  const pane1 = page.locator(`.canvas-tab-pane[data-tab-id="browser-watch:${AGENT_SID}:bs-1:tab-1"]`);
  const pane2 = page.locator(`.canvas-tab-pane[data-tab-id="browser-watch:${AGENT_SID}:bs-1:tab-2"]`);
  await expect(pane1.locator('.nf-watch-bridge')).toHaveCount(0);

  // 切到 tab-2：标题脱敏、头部显示「待接管」、依然无旧接入桥
  await page.evaluate(async (id) => {
    const { setActiveTab } = await import('/js/canvas.js');
    setActiveTab(id);
  }, `browser-watch:${AGENT_SID}:bs-1:tab-2`);
  await expect(pane2.locator('.nf-watch-bridge')).toHaveCount(0);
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

for (const cfg of [
  { tag: 'desktop-dark', width: 1440, height: 900, theme: 'dark' },
  { tag: 'desktop-light', width: 1440, height: 900, theme: 'light' },
  { tag: 'mobile-dark', width: 390, height: 844, theme: 'dark' },
  { tag: 'mobile-light', width: 390, height: 844, theme: 'light' },
]) {
  test(`M1 双端×亮暗实拍与零溢出 [${cfg.tag}]`, async ({ page }) => {
    mkdirSync(EVIDENCE_DIR, { recursive: true });
    await page.setViewportSize({ width: cfg.width, height: cfg.height });
    await bootApp(page, { theme: cfg.theme });
    await page.evaluate((t) => {
      document.documentElement.dataset.theme = t;
    }, cfg.theme);

    // 1. 后台智能体面板：「已发 AskHost」+「观察」按钮
    await page.evaluate(async ({ rootSid, agentSid }) => {
      const s = (await import('/js/state.js')).default;
      s.ws.onmessage({
        data: JSON.stringify({
          type: 'activeAgents',
          agents: [{
            sessionId: agentSid,
            agentId: agentSid,
            rootSessionId: rootSid,
            agentName: 'BU-agent',
            kind: 'Delegate',
            status: 'Processing',
            active: true,
            browserWatch: { available: true, session: true, takingOver: false, pendingRequest: 'req-m1' },
          }],
        }),
      });
    }, { rootSid: ROOT_SID, agentSid: AGENT_SID });
    if (cfg.width <= 768) {
      await page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.pushPage('background')));
    } else {
      await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
      await page.click('#bgagent-indicator');
    }
    await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
    await expect(page.locator('.bg-askhost-chip')).toBeVisible();
    await expect(page.locator('.bg-watch-btn')).toBeVisible();
    await page.waitForTimeout(200);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.screenshot({ path: `${EVIDENCE_DIR}/m1-${cfg.tag}-bgpanel.png` });
    if (cfg.width <= 768) {
      await page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.popPage?.() || document.getElementById('bg-dropdown')?.classList.add('hidden')));
    }

    // 2. 只读观察态
    await openWatchTab(page);
    await expect(pane(page).locator('.live-banner-watch')).toBeVisible();
    await expect(pane(page).locator('.live-viewer-pills')).toBeVisible();
    await page.waitForTimeout(150);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.screenshot({ path: `${EVIDENCE_DIR}/m1-${cfg.tag}-watch.png` });

    // 3. 人工接管态
    await page.evaluate(async () => {
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'browser-takeover:tk-m1-visual',
        itemType: 'browser-takeover',
        ticket: 'tk-m1-visual',
        correlationId: 'corr-m1-visual',
        agentSessionId: 'buwv-agent-session',
        agentName: 'BU-agent',
        title: 'GitHub · github.com',
      });
    });
    await expect(pane(page).locator('.live-banner-human')).toBeVisible();
    await expect(pane(page).locator('.takeover-finish')).toBeVisible();
    await page.waitForTimeout(150);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.screenshot({ path: `${EVIDENCE_DIR}/m1-${cfg.tag}-takeover.png` });

    // 4. 断开/最后一帧保护态
    await takeoverSockets.at(-1).close();
    await expect(pane(page).locator('.live-disconnect-overlay')).toBeVisible();
    await page.waitForTimeout(150);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.screenshot({ path: `${EVIDENCE_DIR}/m1-${cfg.tag}-disconnect.png` });
  });
}
