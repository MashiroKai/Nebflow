// bu-restart-gap.spec.mjs — BU P2 接管尾巴 · 支4：跨重启空窗状态行（如实提示闸）。
//
// 依据（设计稿 §八失败路径「引擎重启」行 + 样张 D:/stand/stand/.stand/tmp/bu-p2/delivery/支4-跨重启空窗状态行样张.html）：
// 引擎重启杀掉网关 ⇒ 围观/接管 WS 必断；内存里的票、归属、围观订阅全失。现状缺陷 =
// 查看器 socket 无 onclose 处理 ⇒ 断连后状态行仍说「围观中/正在接管」（帧早已停更，谎言）。
// 断言面（每条都是机械读数）：
//   G1 (围观签) 异断（非 1000 关闭码）翻面：状态行 = i18n browserWatch.statusRestartGap
//      （zh-CN 逐字「画面断开：引擎重启，围观票与订阅已失效——请回面板重新打开围观」）；
//      「接入接管」桥一并隐藏（pendingRequest 随重启清空，桥读数已失真）。
//   G2 旗卫：空窗翻面后，activeAgents 快照行（takingOver:true）**不得**把状态行
//      覆写回「接管中」——重启空窗是终局事实，主 ws（独立连接）后到的快照不许说谎。
//   G3 (接管签) 正常关断（code 1000，引擎 settle 后流自然收尾）**不**翻空窗（无谎言）；
//      异断（1006）翻接管语态文案（与现役接管面硬编码中文同口径）。
//
// 运行：PLAYWRIGHT_BROWSERS_PATH=<chromium 缓存> npx playwright test tests/bu-restart-gap.spec.mjs --workers=1
// 退出码：0 = 全绿。

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const REPO = join(dirname(fileURLToPath(import.meta.url)), '..');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf', '.woff': 'font/woff',
};
const ROOT_SID = 'burg-root-session';
const AGENT_SID = 'burg-agent-session';
const TICKET = 'wtk-restart-1';

// 静态面：/js/* 与 /css/* 映射 web 资产；/src/main/resources/web/* 原样（harness 导入
// 路径形）；/tests/*（含 fixtures harness.html）映射仓库 tests/*。/sw.js 恒 404（SW
// 活体化会绕过 route——bu-watchviewer 同款纪律）。
async function serveStatic(route) {
  const url = new URL(route.request().url());
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  if (p === '/sw.js') return route.fulfill({ status: 404, body: 'nf' });
  if (p.startsWith('/api/') || p.startsWith('/agents/')) {
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  }
  const roots = p.startsWith('/tests/')
    ? [[join(REPO, p), REPO]]
    : [
        [join(WEB, p.replace(/^\/(js|css)\//, '/')), WEB],
        [join(WEB, p.replace(/^\/src\/main\/resources\/web\//, '/')), WEB],
        [join(REPO, p), REPO],
      ];
  for (const [file, base] of roots) {
    if (!file.startsWith(base)) continue;
    try {
      const body = readFileSync(file);
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body });
    } catch { /* try next root */ }
  }
  return route.fulfill({ status: 404, body: 'nf' });
}

async function bootApp(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/*', serveStatic);
  await page.routeWebSocket(/\/ws(\?|$)/, (ws) => {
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
      else if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'browserTakeoverTicket') ws.send(JSON.stringify({ type: 'browserTakeoverTicketResult', correlationId: m.correlationId, error: '测试环境不发票' }));
    });
  });
  await page.routeWebSocket(/browser-watch$/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'start') {
        ws.send(JSON.stringify({ type: 'status', ready: true }));
        ws.send(JSON.stringify({ type: 'frame', frame: { data: 'ZmFrZWpwZWc=', metadata: { deviceWidth: 390, deviceHeight: 844 } } }));
      }
    });
  });
  page.on('dialog', d => { d.dismiss().catch(() => {}); });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

async function openWatchTab(page) {
  return page.evaluate(async ({ id, ticket, agentSessionId, agentName }) => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({ id, itemType: 'browser-watch', ticket, agentSessionId, agentName });
  }, { id: `browser-watch:${AGENT_SID}`, ticket: TICKET, agentSessionId: AGENT_SID, agentName: 'BU-agent' });
}

const pane = page => page.locator('.takeover-viewer');
const statusLine = page => pane(page).locator('.nf-watch-status .takeover-status');

async function i18nValue(page, key) {
  return page.evaluate(async (k) => (await import('/js/i18n.js')).t(k), key);
}

test('G1+G2 (围观签) 异断翻空窗如实文案；后到快照不得覆写；桥隐藏', async ({ page }) => {
  await bootApp(page);
  // 延后包装（此刻的 window.WebSocket 已带 routeWebSocket 埋点）——此后新建的
  // viewer socket 进记录；测试用它对 socket 发非 1000 关闭码（真实引擎重启 =
  // 连接无 close 帧即断，浏览器给 1006；close(3000) 走同分支）。
  await page.evaluate(() => {
    window.__sockets = [];
    const RealWS = window.WebSocket;
    window.WebSocket = class extends RealWS {
      constructor(...a) { super(...a); window.__sockets.push(this); }
    };
  });
  await openWatchTab(page);
  await expect(pane(page)).toHaveCount(1);
  await expect(statusLine(page)).toHaveText(await i18nValue(page, 'browserWatch.statusWatching'));
  // 快照先到：桥可见（基线成立——「接入接管」桥挂在状态行旁）。
  await page.evaluate(async ({ agent }) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'activeAgents', agents: [{ sessionId: agent, agentId: agent, agentName: 'BU-agent', browserWatch: { available: true, session: true, takingOver: false, pendingRequest: 'req-888' } }] }) });
  }, { agent: AGENT_SID });
  const bridge = pane(page).locator('.nf-watch-bridge');
  await expect(bridge).toBeVisible();
  // 引擎重启 = 连接异断（无 close 帧的 abrupt close；此处以非 1000 关闭码走同分支）。
  await page.evaluate(() => {
    const sock = window.__sockets.filter(Boolean).find(s => String(s.url).includes('browser-watch'));
    if (!sock) throw new Error('viewer watch socket not recorded');
    sock.close(3000, 'engine-restart-gap');
  });
  await expect(statusLine(page)).toHaveText(await i18nValue(page, 'browserWatch.statusRestartGap'));
  expect(await i18nValue(page, 'browserWatch.statusRestartGap')).toBe('画面断开：引擎重启，围观票与订阅已失效——请回面板重新打开围观');
  await expect(bridge).toBeHidden();
  // G2 旗卫：重启后主 ws 仍在（应用级连接独立存活），快照行若带 takingOver:true
  // ——它不得把空窗状态行覆写回「接管中」。
  await page.evaluate(async ({ agent }) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'activeAgents', agents: [{ sessionId: agent, agentId: agent, agentName: 'BU-agent', browserWatch: { available: true, session: true, takingOver: true, pendingRequest: null } }] }) });
  }, { agent: AGENT_SID });
  await expect(statusLine(page)).toHaveText(await i18nValue(page, 'browserWatch.statusRestartGap'),
    { timeout: 2_000 });
});

test('G3 (接管签) 正常关断不翻空窗；异断翻接管语态文案', async ({ page }) => {
  await page.addInitScript(`
    window.__viewerSockets = [];
    window.__viewerFrames = [];
    window.WebSocket = class {
      static OPEN = 1;
      readyState = 1;
      constructor(url) {
        window.__viewerSockets.push(this);
        this.url = url;
        queueMicrotask(() => this.onopen?.());
      }
      send(s) { window.__viewerFrames.push(JSON.parse(s)); }
      close(code) { this.onclose?.({ code: code === undefined ? 1000 : code, wasClean: code === undefined || code === 1000 }); }
    };
  `);
  // 复用最小静态面：主应用不 boot（接管签挂载只需 viewer 模块 + css + i18n 字典）。
  await page.route('**/*', serveStatic);
  await page.goto('http://localhost:1/tests/fixtures/main-stream-render/harness.html');
  await page.waitForFunction(() => window.__ready, undefined, { timeout: 15000 });
  await page.evaluate(async () => {
    document.head.append(Object.assign(document.createElement('link'), { rel: 'stylesheet', href: '/css/split.css' }));
    const paneEl = document.createElement('div');
    paneEl.className = 'takeover-viewer';
    paneEl.style.cssText = 'position:fixed;inset:0;background:#111;z-index:9999';
    document.body.append(paneEl);
    const { mountBrowserTakeover } = await import('/src/main/resources/web/js/viewers/browserTakeover.js');
    mountBrowserTakeover(paneEl, 'temporary-ticket', 'req-gap-1');
    const sock = window.__viewerSockets.at(-1);
    sock.onmessage({ data: JSON.stringify({ type: 'status', ready: true }) });
  });
  const status = page.locator('.takeover-viewer .takeover-status');
  await expect(status).toHaveText('正在接管');
  // 引擎 settle 后流自然收尾 = 正常关断（1000）：状态行必须**不**翻空窗（不说谎也不惊扰）。
  await page.evaluate(() => window.__viewerSockets.at(-1).close());
  await expect(status).toHaveText('正在接管', { timeout: 2_000 });
  // 异断（1006）：接管语态文案翻面。
  await page.evaluate(() => window.__viewerSockets.at(-1).close(1006));
  await expect(status).toHaveText('画面断开：引擎重启，接管连接与归属已失效——请回面板重新发起接管', { timeout: 2_000 });
});
