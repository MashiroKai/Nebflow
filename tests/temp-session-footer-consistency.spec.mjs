// temp-session-footer-consistency.spec.mjs — 临时会话 (sessionKind='temp') 与常驻 Bot 同源及 footer 一致性回归
import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = join(HERE, '..', 'src', 'main', 'resources', 'web');

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

function startWebServer() {
  const server = createServer((req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1');
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/bots') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        bots: [{ id: 'bot-1', name: 'TestBot', sessionId: 'bot-session-1', intro: 'test bot' }],
      }));
      return;
    }
    if (p.startsWith('/api/')) {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end('{}');
      return;
    }
    const target = normalize(join(WEB, p.replace(/^\/+/, '')));
    if (!target.startsWith(WEB + sep) && target !== WEB) {
      res.writeHead(403); res.end(); return;
    }
    try {
      const body = readFileSync(target);
      res.writeHead(200, { 'Content-Type': MIME[extname(target)] || 'application/octet-stream' });
      res.end(body);
    } catch {
      res.writeHead(404); res.end('not found');
    }
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port }));
  });
}

function buildMixedHistory() {
  const now = Date.now();
  return [
    // 1. 普通用户消息
    { type: 'user', text: '第一轮：你好', timestamp: now - 60_000 },
    // 2. 无 <report> 块且带 legacy isRoot:true、无 durationMs 的 AI 消息（此前会被标 data-nf-zero-output 并隐藏 footer）
    { type: 'ai', text: '普通对话回复（无 report 块，无 durationMs）。', isRoot: true, timestamp: now - 55_000 },
    // 3. 带 <report> 块且 isRoot:true、带 durationMs 的 AI 消息（此前唯一显 footer 的形态）
    { type: 'ai', text: '<report>\n带 report 块的回复。\n</report>', terminal: true, durationMs: 820, model: 'stub-m', isRoot: true, timestamp: now - 50_000 },
    // 4. 第二轮用户消息
    { type: 'user', text: '第二轮：继续', timestamp: now - 40_000 },
    // 5. 无 <report> 块、isRoot:true、带 durationMs 的 AI 终态消息
    { type: 'ai', text: '第二轮普通对话回复（无 report 块，有 durationMs）。', terminal: true, durationMs: 540, model: 'stub-m', isRoot: true, timestamp: now - 35_000 },
  ];
}

async function bootSpecialSession(page, { sessionId, sessionKind, history }) {
  const { server, port } = await startWebServer();
  page.once('close', () => {
    server.closeAllConnections?.();
    server.close();
  });

  let wsHandle = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    wsHandle = ws;
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{"bot":true}}', configured: true, onboarding: 'done', models: [], defaults: {},
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{
        id: sessionId,
        name: sessionKind === 'temp' ? '新对话' : 'TestBot',
        agentName: sessionKind === 'temp' ? 'Nebula' : 'TestBot',
        sessionKind,
        botId: sessionKind === 'bot' ? 'bot-1' : undefined,
      }],
      folders: [],
      activeId: sessionId,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: m.sessionId,
          messages: history,
          hasMore: false,
          offset: 0,
          total: history.length,
        }));
      }
    });
  });

  await page.goto(`http://127.0.0.1:${port}/`);
  await page.waitForSelector(`#main[data-session-kind="${sessionKind}"]`, { timeout: 20000 });
  if (history.length > 0) {
    await page.waitForSelector('#chat .row', { timeout: 20000 });
  } else {
    await page.waitForSelector('#input', { state: 'visible', timeout: 20000 });
  }
  await page.waitForTimeout(500);
  return { getWs: () => wsHandle };
}

async function collectRowFooterStats(page) {
  return page.evaluate(() => {
    const mainKind = document.getElementById('main')?.dataset?.sessionKind || '';
    const msgRows = [...document.querySelectorAll('#chat > .row.user, #chat > .row.ai:not(.thinking-row)')];
    return {
      mainKind,
      rows: msgRows.map((row, idx) => {
        const rowStyle = getComputedStyle(row);
        const bubble = row.querySelector('.bubble');
        const badge = row.querySelector(':scope > .duration-badge');
        const badgeStyle = badge ? getComputedStyle(badge) : null;
        const badgeRect = badge ? badge.getBoundingClientRect() : null;
        const timeEl = badge ? badge.querySelector('.duration-badge-time') : null;
        const copyEl = badge ? badge.querySelector('.msg-copy') : null;
        return {
          idx,
          role: row.classList.contains('user') ? 'user' : 'ai',
          rowDisplay: rowStyle.display,
          hasZeroStamp: !!(bubble && bubble.hasAttribute('data-nf-zero-output')),
          hasEmptyStamp: !!(bubble && bubble.hasAttribute('data-nf-empty-output')),
          hasBadge: !!badge,
          badgeDisplay: badgeStyle ? badgeStyle.display : null,
          badgeHeight: badgeRect ? +badgeRect.height.toFixed(2) : 0,
          badgeWidth: badgeRect ? +badgeRect.width.toFixed(2) : 0,
          hasTime: !!(timeEl && timeEl.textContent.trim().length > 0),
          hasCopy: !!copyEl,
        };
      }),
    };
  });
}

test.describe('临时会话与常驻 Bot 对话窗同源及 footer 一致性', () => {
  test('历史回放：temp 与 bot 会话所有用户与助手消息均稳定渲染可见 footer（即使含 legacy isRoot:true）', async ({ page }) => {
    const history = buildMixedHistory();

    await bootSpecialSession(page, { sessionId: 'temp-session-1', sessionKind: 'temp', history });
    const tempStats = await collectRowFooterStats(page);
    expect(tempStats.mainKind).toBe('temp');
    expect(tempStats.rows).toHaveLength(5);
    for (const r of tempStats.rows) {
      expect(r.rowDisplay, `row[${r.idx}] (${r.role}) should be visible`).not.toBe('none');
      expect(r.hasZeroStamp, `row[${r.idx}] should not carry data-nf-zero-output`).toBe(false);
      expect(r.hasEmptyStamp, `row[${r.idx}] should not carry data-nf-empty-output`).toBe(false);
      expect(r.hasBadge, `row[${r.idx}] should have .duration-badge`).toBe(true);
      expect(r.badgeDisplay, `row[${r.idx}] footer must not be display:none`).not.toBe('none');
      expect(r.badgeHeight, `row[${r.idx}] footer height > 0`).toBeGreaterThan(0);
      expect(r.badgeWidth, `row[${r.idx}] footer width > 0`).toBeGreaterThan(0);
      expect(r.hasTime, `row[${r.idx}] footer has timestamp`).toBe(true);
      expect(r.hasCopy, `row[${r.idx}] footer has copy button`).toBe(true);
    }

    // 对照常驻 Bot 会话：行为 100% 一致
    await bootSpecialSession(page, { sessionId: 'bot-session-1', sessionKind: 'bot', history });
    const botStats = await collectRowFooterStats(page);
    expect(botStats.mainKind).toBe('bot');
    expect(botStats.rows).toHaveLength(5);
    expect(tempStats.rows.map(r => ({ role: r.role, hasBadge: r.hasBadge, hasTime: r.hasTime, hasCopy: r.hasCopy })))
      .toEqual(botStats.rows.map(r => ({ role: r.role, hasBadge: r.hasBadge, hasTime: r.hasTime, hasCopy: r.hasCopy })));
  });

  test('实时流：temp 会话发送消息并接收无 <report> 与有 <report> 的实时回复，全部挂有可见 footer', async ({ page }) => {
    const { getWs } = await bootSpecialSession(page, {
      sessionId: 'temp-session-live',
      sessionKind: 'temp',
      history: [],
    });

    // 通过 WS 桩模拟实时两轮对话（含 isRoot:true + 无/有 <report>）
    const ws = getWs();
    expect(ws).toBeTruthy();

    await page.fill('#input', '实时问题一');
    await page.keyboard.press('Enter');
    await page.waitForTimeout(150);

    ws.send(JSON.stringify({ type: 'status', status: 'Processing', sessionId: 'temp-session-live' }));
    ws.send(JSON.stringify({ type: 'textDelta', text: '实时普通文本回复（无 report）。', sessionId: 'temp-session-live', isRoot: true }));
    ws.send(JSON.stringify({ type: 'done', sessionId: 'temp-session-live', durationMs: 320, model: 'stub-m', isRoot: true }));
    ws.send(JSON.stringify({ type: 'status', status: 'Idle', sessionId: 'temp-session-live' }));
    await page.waitForTimeout(300);

    await page.fill('#input', '实时问题二');
    await page.keyboard.press('Enter');
    await page.waitForTimeout(150);

    ws.send(JSON.stringify({ type: 'status', status: 'Processing', sessionId: 'temp-session-live' }));
    ws.send(JSON.stringify({ type: 'textDelta', text: '<report>\n实时带 report 块回复。\n</report>', sessionId: 'temp-session-live', isRoot: true }));
    ws.send(JSON.stringify({ type: 'done', sessionId: 'temp-session-live', isRoot: true }));
    ws.send(JSON.stringify({ type: 'status', status: 'Idle', sessionId: 'temp-session-live' }));
    await page.waitForTimeout(300);

    const liveStats = await collectRowFooterStats(page);
    expect(liveStats.mainKind).toBe('temp');
    expect(liveStats.rows).toHaveLength(4);
    for (const r of liveStats.rows) {
      expect(r.rowDisplay, `live row[${r.idx}] visible`).not.toBe('none');
      expect(r.hasZeroStamp, `live row[${r.idx}] no zero-output stamp`).toBe(false);
      expect(r.hasBadge, `live row[${r.idx}] has footer`).toBe(true);
      expect(r.badgeDisplay, `live row[${r.idx}] footer visible`).not.toBe('none');
      expect(r.badgeHeight, `live row[${r.idx}] footer height > 0`).toBeGreaterThan(0);
      expect(r.hasTime, `live row[${r.idx}] footer has time`).toBe(true);
      expect(r.hasCopy, `live row[${r.idx}] footer has copy`).toBe(true);
    }
  });
});
