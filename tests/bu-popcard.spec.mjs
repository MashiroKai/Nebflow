// bu-popcard.spec.mjs — BU 按需围观入口批 · 支4：AskHost 接管请求结构卡闸。
//
// 依据（设计稿 §五）：卡面从「注入行尾一枚裸钮」升级为结构卡——头行
// `接管请求 · <agent 短名>`、事实两行（url 单行省略号 / reason）、动作钮逐字
// 「在 Canvas 打开」（作者原话，i18n 键 takeover.openInCanvas）、状态行
// 等待中/已超时（timedOut 翻面，账本查询为唯一真相）。授权语义零改动：点击
// = 既有 browserTakeoverTicket 索票链，关联号一致。
//
// 断言面（P = popcard；每条都是机械读数）：
//   P1 结构卡五件齐：头行 `接管请求 · BU-agent`、url 行逐字（title 兜底同文）、
//      reason 行逐字、状态行=等待中（i18n 键渲染值）。
//   P2 动作钮文案 = i18n 键 takeover.openInCanvas 的渲染值（挂键不硬编码——
//      zh-CN 环境下逐字「在 Canvas 打开」）。
//   P3 点击钮 ⇒ 发出 WS {type:'browserTakeoverTicket', correlationId} 且关联号
//      = 注入体标记里的 id（索票链一致）。
//   P4 状态行翻面：askhostStateResult(state='timedOut') 到达 ⇒ 状态行 =
//      i18n 键 takeover.timedOut 渲染值（zh-CN 逐字「该请求已超时，agent 已恢复
//      运行」）；其余读数（pending/answered）不翻面。
//   P5 缺展示行不渲染：无 url/reason 行的四行体 ⇒ .nf-takeover-pop-url /
//      .nf-takeover-pop-reason 元素缺席（falsy 契约），卡面其余正常。
//   P6 非接管注入零卡：source=askhost 但无 [BU-TAKEOVER] 标记 ⇒ 无 .nf-takeover-pop。
//
// 数据面 = 静态 web 资产 + routeWebSocket 直种帧，零后端、零 sbt。
// Run: npx playwright test tests/bu-popcard.spec.mjs --workers=1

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
const ROOT_SID = 'bupc-root-session';
const REQ_ID = 'abcdef12-3456-7890-abcd-ef1234567890';
const REQ_ID_2 = 'ffffffff-1111-2222-3333-444444444444';

let sentFrames = [];

function takeoverBody({ withLines = true, id = REQ_ID, agent = 'BU-agent' } = {}) {
  // agent 留空 ⇒ 无短名注入（from 段整体缺席——头行回落请求 id 前 8 位的真实形状）。
  const head = agent
    ? `[AskHost request ${id} from ${agent} / worker-session-1]`
    : `[AskHost request ${id}]`;
  if (!withLines) return `${head}\n[BU-TAKEOVER]\nsession: bu-research`;
  return `${head}\n[BU-TAKEOVER]\nsession: bu-research\nurl: https://example.invalid/login\nreason: 站点要求登录`;
}

async function bootApp(page) {
  sentFrames = [];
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
      sentFrames.push(m);
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'askhostState') ws.send(JSON.stringify({ type: 'askhostStateResult', correlationId: m.correlationId, state: 'pending' }));
      else if (m.type === 'browserTakeoverTicket') ws.send(JSON.stringify({ type: 'browserTakeoverTicketResult', correlationId: m.correlationId, error: '测试环境不发票' }));
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

/** 注入一条 askhost 注入行（走与 live/历史同一条 builder 单点）。 */
async function injectAskhostRow(page, body) {
  return page.evaluate(async (text) => {
    const { renderInjectedBubble } = await import('/js/chat/injectedRows.js');
    renderInjectedBubble(text, 'askhost', Date.now(), '', '', '', undefined, undefined, undefined, undefined, undefined, undefined);
  }, body);
}

async function i18nValue(page, key) {
  return page.evaluate(async (k) => (await import('/js/i18n.js')).t(k), key);
}

test('P1+P2 结构卡五件齐：头行/url/reason/状态行 + 动作钮文案挂 i18n 键', async ({ page }) => {
  await bootApp(page);
  await injectAskhostRow(page, takeoverBody());
  const card = page.locator('.nf-takeover-pop').last();
  await expect(card).toHaveCount(1);
  await expect(card.locator('.nf-takeover-pop-head')).toHaveText('接管请求 · BU-agent');
  const urlLine = card.locator('.nf-takeover-pop-url');
  await expect(urlLine).toHaveText('https://example.invalid/login');
  await expect(urlLine).toHaveAttribute('title', 'https://example.invalid/login');
  await expect(card.locator('.nf-takeover-pop-reason')).toHaveText('站点要求登录');
  await expect(card.locator('.nf-takeover-pop-status')).toHaveText(await i18nValue(page, 'takeover.pending'));
  const open = card.locator('.nf-takeover-pop-open');
  // 挂键不硬编码：按钮渲染值 === i18n 键渲染值（zh-CN 下该键逐字「在 Canvas 打开」）。
  expect(await open.textContent()).toBe(await i18nValue(page, 'takeover.openInCanvas'));
  expect(await i18nValue(page, 'takeover.openInCanvas')).toBe('在 Canvas 打开');
});

test('P3 点击动作钮 ⇒ 索票帧发出且关联号一致', async ({ page }) => {
  await bootApp(page);
  await injectAskhostRow(page, takeoverBody());
  // 真实用户路径：卡面在缺省设置下可见（nf-hide-main-blue 豁免腿，P3 的 click
  // 断言可见性——这是一条机械读数：入口不能因降噪开关缺省而不可点）。
  await page.locator('.nf-takeover-pop .nf-takeover-pop-open').last().click();
  await page.waitForTimeout(200);
  const ticketFrames = sentFrames.filter((m) => m.type === 'browserTakeoverTicket');
  expect(ticketFrames.length).toBeGreaterThanOrEqual(1);
  expect(ticketFrames.at(-1).correlationId).toBe(REQ_ID);
});

test('P4 状态行翻面：timedOut 翻超时文案；其余读数不翻', async ({ page }) => {
  await bootApp(page);
  await injectAskhostRow(page, takeoverBody({ id: REQ_ID }));
  await injectAskhostRow(page, takeoverBody({ id: REQ_ID_2 }));
  const statusA = page.locator('.nf-takeover-pop').nth(0).locator('.nf-takeover-pop-status');
  const statusB = page.locator('.nf-takeover-pop').nth(1).locator('.nf-takeover-pop-status');
  // 订阅腿：模块发出 askhostState 查询，宿主回 pending —— 两卡都保持等待中。
  await page.waitForTimeout(200);
  expect(sentFrames.filter((m) => m.type === 'askhostState' && m.correlationId === REQ_ID).length).toBeGreaterThanOrEqual(1);
  expect(await statusA.textContent()).toBe(await i18nValue(page, 'takeover.pending'));
  // A 卡翻面。
  await page.evaluate(async ({ sid, id }) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'askhostStateResult', correlationId: id, state: 'timedOut' }) });
  }, { sid: ROOT_SID, id: REQ_ID });
  await expect(statusA).toHaveText(await i18nValue(page, 'takeover.timedOut'));
  expect(await i18nValue(page, 'takeover.timedOut')).toBe('该请求已超时，agent 已恢复运行');
  // B 卡（answered 读数）不翻面。
  await page.evaluate(async ({ sid, id }) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'askhostStateResult', correlationId: id, state: 'answered' }) });
  }, { sid: ROOT_SID, id: REQ_ID_2 });
  await expect(statusB).toHaveText(await i18nValue(page, 'takeover.pending'));
});

test('P5 缺展示行不渲染（falsy 契约）；P6 非接管注入零卡', async ({ page }) => {
  await bootApp(page);
  // agent 留空 ⇒ 短名缺席，头行回落请求 id 前 8 位（同一 marker 形状的缺名腿）。
  await injectAskhostRow(page, takeoverBody({ withLines: false, agent: '' }));
  const card = page.locator('.nf-takeover-pop').last();
  await expect(card).toHaveCount(1);
  await expect(card.locator('.nf-takeover-pop-url')).toHaveCount(0);
  await expect(card.locator('.nf-takeover-pop-reason')).toHaveCount(0);
  // 头行无短名回落请求 id 前 8 位。
  await expect(card.locator('.nf-takeover-pop-head')).toHaveText(`接管请求 · ${REQ_ID.slice(0, 8)}`);
  await injectAskhostRow(page, '[AskHost request 11111111-1111-1111-1111-111111111111 from plain-agent / w-1]\n普通问询正文，无接管标记。');
  await expect(page.locator('.nf-takeover-pop')).toHaveCount(1);
});
