// bu-multiwindow.spec.mjs — BU 查看器二期 F1：多窗口标签页、持久化过滤与同键原地升级。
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
const ROOT_SID = 'bumw-root-session';

async function bootApp(page) {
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
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'browserTakeoverTicket') {
        const isTab2 = m.correlationId === '11111111-2222-3333-4444-555555555555';
        ws.send(JSON.stringify({
          type: 'browserTakeoverTicketResult',
          correlationId: m.correlationId,
          ticket: isTab2 ? 'ttk-mw-2' : 'ttk-mw-1',
          agentSessionId: 'agent-a',
          session: 'sess-1',
          tabId: isTab2 ? 'tab-2' : 'tab-1',
          title: isTab2 ? 'Docs' : 'GitHub · Sign in',
          url: isTab2 ? 'https://docs.example.com/guide' : 'https://github.com/login',
        }));
      }
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

test('M1 多窗口与多智能体围观签 pinned 共存不互相顶替', async ({ page }) => {
  await bootApp(page);
  const baseCount = await page.locator('#canvas-tab-bar .canvas-tab').count();
  await page.evaluate(async () => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({
      id: 'browser-watch:agent-a:sess-1:tab-1',
      itemType: 'browser-watch',
      ticket: 'wtk-1',
      agentSessionId: 'agent-a',
      agentName: 'AgentA',
      session: 'sess-1',
      tabId: 'tab-1',
      title: 'AgentA · github.com',
    });
    await openWorkspaceItem({
      id: 'browser-watch:agent-a:sess-1:tab-2',
      itemType: 'browser-watch',
      ticket: 'wtk-2',
      agentSessionId: 'agent-a',
      agentName: 'AgentA',
      session: 'sess-1',
      tabId: 'tab-2',
      title: 'AgentA · docs.example.com',
    });
    await openWorkspaceItem({
      id: 'browser-watch:agent-b:sess-2:tab-1',
      itemType: 'browser-watch',
      ticket: 'wtk-3',
      agentSessionId: 'agent-b',
      agentName: 'AgentB',
      session: 'sess-2',
      tabId: 'tab-1',
      title: 'AgentB · console.example.com',
    });
  });
  await expect(page.locator('#canvas-tab-bar .canvas-tab')).toHaveCount(baseCount + 3);
  await expect(page.locator('.canvas-tab-pane[data-tab-id="browser-watch:agent-a:sess-1:tab-1"]')).toHaveCount(1);
  await expect(page.locator('.canvas-tab-pane[data-tab-id="browser-watch:agent-a:sess-1:tab-2"]')).toHaveCount(1);
  await expect(page.locator('.canvas-tab-pane[data-tab-id="browser-watch:agent-b:sess-2:tab-1"]')).toHaveCount(1);
});

test('M2 collectSerializableTabs 过滤 browser-watch（不持久化死签）', async ({ page }) => {
  await bootApp(page);
  await page.evaluate(async () => {
    const { openWorkspaceItem, collectSerializableTabs } = await import('/js/canvas.js');
    await openWorkspaceItem({
      id: 'browser-watch:agent-a:sess-1:tab-1',
      itemType: 'browser-watch',
      ticket: 'wtk-1',
      agentSessionId: 'agent-a',
      agentName: 'AgentA',
      session: 'sess-1',
      tabId: 'tab-1',
    });
    window.__serialized = collectSerializableTabs();
  });
  const serialized = await page.evaluate(() => window.__serialized);
  expect(serialized.some(t => t.type === 'browser-watch')).toBe(false);
});

test('M3 同键原地升级：围观签在同 tabId 原地升级为接管态，不新建重复签', async ({ page }) => {
  await bootApp(page);
  const baseCount = await page.locator('#canvas-tab-bar .canvas-tab').count();
  await page.evaluate(async () => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({
      id: 'browser-watch:agent-a:sess-1:tab-1',
      itemType: 'browser-watch',
      ticket: 'wtk-1',
      agentSessionId: 'agent-a',
      agentName: 'AgentA',
      session: 'sess-1',
      tabId: 'tab-1',
      title: 'AgentA · github.com',
    });
  });
  const pane = page.locator('.canvas-tab-pane[data-tab-id="browser-watch:agent-a:sess-1:tab-1"]');
  await expect(pane).toHaveAttribute('data-type', 'browser-watch');
  await expect(pane.locator('.takeover-finish')).toHaveCount(0);

  await page.evaluate(async () => {
    const { requestBrowserTakeover } = await import('/js/viewers/browserTakeover.js');
    requestBrowserTakeover('corr-mw-1', {
      agentSessionId: 'agent-a',
      session: 'sess-1',
      tabId: 'tab-1',
      title: 'GitHub · Sign in',
    });
  });
  await page.waitForTimeout(300);

  await expect(page.locator('#canvas-tab-bar .canvas-tab')).toHaveCount(baseCount + 1);
  await expect(page.locator('.canvas-tab-pane[data-tab-id="browser-watch:agent-a:sess-1:tab-1"]')).toHaveCount(1);
  await expect(pane).toHaveAttribute('data-type', 'browser-takeover');
  await expect(pane.locator('.takeover-finish')).toHaveCount(1);
  await expect(pane.locator('.takeover-select')).toHaveCount(1);
  await expect(pane.locator('.takeover-pan')).toHaveCount(1);
  await expect(pane.locator('.takeover-keyboard')).toHaveCount(1);
  await expect(pane.locator('.takeover-more')).toHaveCount(0);
  await expect(pane.locator('.takeover-menu')).toHaveCount(0);
  await expect(pane.locator('.nf-watch-bridge')).toHaveCount(0);
});

test('M4 接管请求卡「打开接管」直接聚焦或新开对应窗口那一页', async ({ page }) => {
  await bootApp(page);
  await page.evaluate(async () => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({
      id: 'browser-watch:agent-a:sess-1:tab-1',
      itemType: 'browser-watch',
      ticket: 'wtk-1',
      agentSessionId: 'agent-a',
      agentName: 'AgentA',
      session: 'sess-1',
      tabId: 'tab-1',
      title: 'GitHub · github.com',
      buStatus: 'takingOver',
    });
    await openWorkspaceItem({
      id: 'browser-watch:agent-a:sess-1:tab-2',
      itemType: 'browser-watch',
      ticket: 'wtk-2',
      agentSessionId: 'agent-a',
      agentName: 'AgentA',
      session: 'sess-1',
      tabId: 'tab-2',
      title: 'Docs · docs.example.com',
      buStatus: 'pending',
      background: true,
    });
    const { renderInjectedBubble } = await import('/js/chat/injectedRows.js');
    const body = `[AskHost request 11111111-2222-3333-4444-555555555555 from AgentA / agent-a]\n[BU-TAKEOVER]\nsession: sess-1\ntab: tab-2\nurl: https://docs.example.com/guide\ntitle: Docs\nreason: 需要登录`;
    renderInjectedBubble(body, 'askhost', Date.now(), '', '', '', undefined, undefined, undefined, undefined, undefined, undefined);
  });
  // 当前在 tab-1，点请求卡「打开接管」应直接切到并升级 tab-2
  await expect(page.locator('#canvas-title-name')).toHaveText('GitHub · github.com');
  await page.locator('.takeover-card .takeover-open-btn').first().click();
  await page.waitForTimeout(300);
  await expect(page.locator('.canvas-tab-pane[data-tab-id="browser-watch:agent-a:sess-1:tab-2"]')).toHaveClass(/active/);
  await expect(page.locator('.canvas-tab-pane[data-tab-id="browser-watch:agent-a:sess-1:tab-2"]')).toHaveAttribute('data-type', 'browser-takeover');
  await expect(page.locator('#canvas-title-name')).toHaveText('Docs · docs.example.com');
});

test('M5 手机端 390px 页面栈：每窗口一页，返回回到上一页', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await bootApp(page);
  await page.waitForSelector('body.mobile-layer', { timeout: 5000 });
  await page.evaluate(async () => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({
      id: 'browser-watch:agent-m:sess-m:tab-1',
      itemType: 'browser-watch',
      ticket: 'wtk-m1',
      agentSessionId: 'agent-m',
      agentName: 'AgentM',
      session: 'sess-m',
      tabId: 'tab-1',
      title: 'GitHub · github.com',
      buStatus: 'takingOver',
    });
    await openWorkspaceItem({
      id: 'browser-watch:agent-m:sess-m:tab-2',
      itemType: 'browser-watch',
      ticket: 'wtk-m2',
      agentSessionId: 'agent-m',
      agentName: 'AgentM',
      session: 'sess-m',
      tabId: 'tab-2',
      title: 'Docs · docs.example.com',
      buStatus: 'pending',
      background: true,
    });
  });
  await page.waitForTimeout(300);
  await page.evaluate(async () => {
    const { dockTo } = await import('/js/mobile/navController.js');
    dockTo('canvas');
  });
  await expect(page.locator('.bu-window-bar')).toHaveCount(0);
  await expect(page.locator('.mf-strip-chip')).toContainText('GitHub · github.com');
  await expect(page.locator('.mf-strip-chip .bu-header-status')).toHaveText('接管中');
  await expect(page.locator('.mf-dots .mf-dot')).toHaveCount(2);

  // 返回键回到上一页（chat）
  await page.evaluate(async () => {
    const { goHome } = await import('/js/mobile/navController.js');
    goHome();
  });
  await page.waitForTimeout(200);
  await expect(page.locator('.mf-canvas-page')).toBeHidden();
});
