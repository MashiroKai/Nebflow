// chat-list-dynamic-sort.spec.mjs — 消息列表类微信动态排序（双端 E2E + 实拍）
// 验证：
//   1. 置顶会话始终排在最上方；
//   2. 联系人收到新消息后立刻跃升到置顶下方第一条（排在无新消息的 Bot 之前）；
//   3. Bot 收到新消息后同样跃升到置顶下方第一条；
//   4. 本地发送消息、未读角标、选中态、双端无横向溢出均正常。
import { createServer } from 'node:http';
import { readFileSync, existsSync, mkdirSync, statSync } from 'node:fs';
import { resolve, extname, normalize } from 'node:path';
import { loadPlaywright, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

let checks = 0;
function ok(name, cond, detail = '') {
  if (!cond) {
    console.error(`FAIL ${name}${detail ? ' :: ' + detail : ''}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const WEB_ROOT = resolve(process.cwd(), 'src/main/resources/web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR
  ? resolve(process.env.EVIDENCE_DIR)
  : resolve(process.cwd(), '../..', 'tmp/chat-list-dynamic-sort-20261209/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];

function createTestServer() {
  const friendPinned = new Map([['u-1', true]]);
  const friends = [
    { userId: 'u-1', neblinkId: 'f1', name: 'puerhile', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' },
    { userId: 'u-2', neblinkId: 'f2', name: 'RouRou', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' },
    { userId: 'u-3', neblinkId: 'f3', name: 'XiaoMing', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' },
  ];
  const nowMs = Date.now();
  const isoAgo = (ms) => new Date(nowMs - ms).toISOString();
  const bots = [
    {
      id: 'b1',
      name: 'Spider',
      avatar: { color: '#ef4444', pattern: BOT_PATTERN },
      intro: '多节点调度与巡检助手',
      plugins: [],
      modelRef: null,
      sessionId: 'bot-sess-b1',
      createdAt: nowMs - 2 * 3600_000,
      updatedAt: nowMs - 2 * 3600_000,
    },
  ];
  const sessionsState = [
    { id: 'main-1', name: 'Nebula', agentName: 'Nebula', updatedAt: nowMs - 6 * 3600_000 },
    {
      id: 'bot-sess-b1',
      botId: 'b1',
      name: 'Spider',
      sessionKind: 'bot',
      lastPreview: '巡检已完成，等待指令',
      lastMessageAt: nowMs - 2 * 3600_000,
      updatedAt: nowMs - 2 * 3600_000,
    },
  ];
  // 注意：刻意不给服务端 conv 加 lastMessageAt/updatedAt，真实还原 /api/conversations 契约（只有 lastMessage.createdAt）
  const baseConvs = [
    {
      conversationId: 'conv-u-1',
      kind: 'direct',
      friendUserId: 'u-1',
      unreadCount: 0,
      lastMessage: { id: 101, senderId: 'u-1', kind: 'text', body: '置顶会话历史消息', createdAt: isoAgo(48 * 3600_000) },
    },
    {
      conversationId: 'conv-u-2',
      kind: 'direct',
      friendUserId: 'u-2',
      unreadCount: 0,
      lastMessage: { id: 102, senderId: 'u-2', kind: 'text', body: '昨天沟通的事项', createdAt: isoAgo(3 * 3600_000) },
    },
    {
      conversationId: 'conv-u-3',
      kind: 'direct',
      friendUserId: 'u-3',
      unreadCount: 0,
      lastMessage: { id: 103, senderId: 'u-3', kind: 'text', body: '早些时候的消息', createdAt: isoAgo(5 * 3600_000) },
    },
  ];
  const convMessages = new Map(baseConvs.map((c) => [c.conversationId, [c.lastMessage]]));
  let nextMsgId = 200;

  const jsonRes = (res, status, obj) => {
    res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify(obj));
  };

  const readJson = (req) => new Promise((resolveBody) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      try { resolveBody(JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}')); }
      catch { resolveBody({}); }
    });
  });

  const server = createServer(async (req, res) => {
    const u = new URL(req.url || '/', 'http://127.0.0.1');
    const path = u.pathname;

    if (path === '/api/neblink/status') {
      return jsonRes(res, 200, {
        loggedIn: true,
        userId: 'self-1',
        relay: { available: true },
        device: { id: 'self-1', name: '本机', platform: 'windows' },
        peers: [],
      });
    }
    if (path === '/api/friends') {
      return jsonRes(res, 200, {
        friends: friends.map((f) => ({
          ...f,
          pinned: friendPinned.get(f.userId) ? true : null,
          muted: null,
        })),
        incoming: [],
        outgoing: [],
      });
    }
    if (path === '/api/conversations/pinned') {
      return jsonRes(res, 200, { pinnedKeys: [] });
    }
    if (path === '/api/conversations') {
      return jsonRes(res, 200, baseConvs.map((c) => {
        const f = friends.find((x) => x.userId === c.friendUserId);
        return {
          ...c,
          friend: { ...f, pinned: friendPinned.get(f.userId) ? true : null, muted: null },
        };
      }));
    }
    const sendFriendMsgMatch = path.match(/^\/api\/friends\/([^/]+)\/messages$/);
    if (sendFriendMsgMatch && req.method === 'POST') {
      const uid = decodeURIComponent(sendFriendMsgMatch[1]);
      const body = await readJson(req);
      const conv = baseConvs.find((c) => c.friendUserId === uid);
      const msg = {
        id: ++nextMsgId,
        senderId: 'self-1',
        kind: 'text',
        body: body.body || '',
        createdAt: new Date(Date.now() - 10_000).toISOString(),
      };
      if (conv) {
        conv.lastMessage = msg;
        convMessages.get(conv.conversationId)?.push(msg);
      }
      return jsonRes(res, 200, msg);
    }
    const msgsMatch = path.match(/^\/api\/conversations\/([^/]+)\/messages$/);
    if (msgsMatch) {
      const cid = decodeURIComponent(msgsMatch[1]);
      return jsonRes(res, 200, convMessages.get(cid) || []);
    }
    if (path === '/api/sessions') {
      return jsonRes(res, 200, { sessions: sessionsState });
    }
    if (path === '/api/groups') return jsonRes(res, 200, []);
    if (path === '/api/groups/invites') return jsonRes(res, 200, { incoming: [] });
    if (path === '/api/devices') return jsonRes(res, 200, { devices: [] });
    if (path === '/api/bots') return jsonRes(res, 200, { bots });
    if (path === '/api/models') return jsonRes(res, 200, { models: [] });
    if (path === '/api/projects') return jsonRes(res, 200, { projects: [] });
    if (path === '/api/plugins') return jsonRes(res, 200, { plugins: [] });
    if (path === '/api/profile/sync-status') return jsonRes(res, 200, { status: {} });
    if (path.startsWith('/api/')) return jsonRes(res, 200, { ok: true });

    const rel = path === '/' ? 'index.html' : path.replace(/^\/+/, '');
    const filePath = normalize(resolve(WEB_ROOT, rel));
    if (!filePath.startsWith(WEB_ROOT) || !existsSync(filePath) || statSync(filePath).isDirectory()) {
      res.writeHead(404);
      res.end('Not Found');
      return;
    }
    const ext = extname(filePath);
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    res.end(readFileSync(filePath));
  });

  return { server, sessionsState };
}

function buildWsInitScript() {
  return () => {
    window.__E2E_AUTH_USER = 'e2e-sort-user';
    const baseNow = Date.now();
    const SESSIONS = [
      { id: 'main-1', name: 'Nebula', agentName: 'Nebula', updatedAt: baseNow - 6 * 3600_000 },
      {
        id: 'bot-sess-b1',
        botId: 'b1',
        name: 'Spider',
        sessionKind: 'bot',
        lastPreview: '巡检已完成，等待指令',
        lastMessageAt: baseNow - 2 * 3600_000,
        updatedAt: baseNow - 2 * 3600_000,
      },
    ];
    class MockWS {
      static CONNECTING = 0;
      static OPEN = 1;
      static CLOSING = 2;
      static CLOSED = 3;
      constructor(url) {
        this.url = url;
        this.readyState = 0;
        window.__mockWs = this;
        setTimeout(() => {
          this.readyState = 1;
          this.onopen?.({ type: 'open' });
          this._emit({ type: 'serverConfig', version: '2026.12.09-e2e', deviceId: 'dev-e2e' });
          this._emit({
            type: 'configData',
            config: { llm: { providers: {} }, features: { friends: true, bot: true } },
          });
          this._emit({ type: 'sessionList', sessions: SESSIONS, activeId: 'main-1', folders: [] });
        }, 15);
      }
      _emit(msg) {
        this.onmessage?.({ data: JSON.stringify(msg) });
      }
      send(raw) {
        let msg = {};
        try { msg = JSON.parse(raw); } catch { return; }
        if (msg.type === 'listSessions') {
          this._emit({ type: 'sessionList', sessions: SESSIONS, activeId: 'main-1', folders: [] });
        } else if (msg.type === 'getHistory') {
          this._emit({
            type: 'historyPage',
            sessionId: msg.sessionId,
            messages: [{ role: 'assistant', content: `欢迎来到 ${msg.sessionId}`, timestamp: Date.parse('2026-12-08T10:00:00Z') }],
            offset: 0,
            total: 1,
          });
        } else if (msg.type === 'listAgents') {
          this._emit({ type: 'agentList', agents: [{ name: 'Nebula' }] });
        }
      }
      close() { this.readyState = 3; }
    }
    window.WebSocket = MockWS;
  };
}

async function listOrder(page) {
  return page.evaluate(() => {
    return Array.from(document.querySelectorAll('#fm-conversations .fm-conv-row')).map((r) => ({
      id: r.dataset.conversationId || r.dataset.sessionId || '',
      convId: r.dataset.conversationId || null,
      sessId: r.dataset.sessionId || null,
      pinned: r.dataset.pinned === '1',
      selected: r.getAttribute('aria-selected') === 'true',
      name: r.querySelector('.fm-row-name')?.textContent?.trim() || '',
      unread: r.querySelector('.fm-row-badge')?.textContent?.trim() || '0',
    }));
  });
}

async function main() {
  const { server } = createTestServer();
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}/`;

  const { mod: pw } = loadPlaywright();
  const { browser } = await launchBrowser(pw);
  try {
    // ── 1. Desktop (1280x800) ───────────────────────────────────────────
    const desktopCtx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await desktopCtx.newPage();
    await page.addInitScript(buildWsInitScript());
    await page.goto(baseUrl, { waitUntil: 'domcontentloaded' });
    await page.click('#messages-btn');
    await page.waitForSelector('#fm-conversations .fm-conv-row', { timeout: 10000 });
    await settle(page, 350);

    const order1 = await listOrder(page);
    ok('desktop initial count >= 4', order1.length === 4, JSON.stringify(order1.map((x) => x.id)));
    ok(
      'desktop initial: pinned friend 1st, then bot (10:00), then RouRou (09:00), then XiaoMing (07:00)',
      order1[0].id === 'conv-u-1' && order1[0].pinned
        && order1[1].id === 'bot-sess-b1'
        && order1[2].id === 'conv-u-2'
        && order1[3].id === 'conv-u-3',
      JSON.stringify(order1.map((x) => `${x.id}(pin=${x.pinned})`)),
    );
    await page.screenshot({ path: resolve(EVIDENCE_DIR, 'desktop-01-initial.png') });

    // Scenario 2: Friend RouRou receives new WS message -> jumps to 2nd (above Bot Spider, below pinned puerhile)
    await page.evaluate(() => {
      window.__mockWs._emit({
        type: 'friend_event',
        event: 'message_new',
        conversationId: 'conv-u-2',
        messageId: 901,
        senderId: 'u-2',
        kind: 'text',
        body: '我刚发了一条最新消息，应该排到置顶下面第一条',
        createdAt: new Date(Date.now() - 60_000).toISOString(),
      });
    });
    await settle(page, 300);

    const order2 = await listOrder(page);
    ok(
      'desktop friend new msg: pinned stays 1st, RouRou jumps to 2nd above Bot Spider',
      order2[0].id === 'conv-u-1' && order2[0].pinned
        && order2[1].id === 'conv-u-2' && order2[1].unread === '1'
        && order2[2].id === 'bot-sess-b1'
        && order2[3].id === 'conv-u-3',
      JSON.stringify(order2.map((x) => `${x.id}(u=${x.unread})`)),
    );
    await page.screenshot({ path: resolve(EVIDENCE_DIR, 'desktop-02-friend-promoted.png') });

    // Scenario 3: Bot Spider receives new WS message -> jumps to 2nd (above RouRou, below pinned puerhile)
    await page.evaluate(() => {
      window.__mockWs._emit({
        type: 'textDelta',
        sessionId: 'bot-sess-b1',
        delta: 'Spider 最新巡检结果已送达',
      });
      window.__mockWs._emit({
        type: 'done',
        sessionId: 'bot-sess-b1',
        durationMs: 120,
      });
    });
    await settle(page, 300);

    const order3 = await listOrder(page);
    ok(
      'desktop bot new msg: pinned stays 1st, Bot Spider jumps to 2nd above RouRou',
      order3[0].id === 'conv-u-1' && order3[0].pinned
        && order3[1].id === 'bot-sess-b1'
        && order3[2].id === 'conv-u-2'
        && order3[3].id === 'conv-u-3',
      JSON.stringify(order3.map((x) => x.id)),
    );
    await page.screenshot({ path: resolve(EVIDENCE_DIR, 'desktop-03-bot-promoted.png') });

    // Scenario 4: Open RouRou and send local message -> RouRou jumps back to 2nd & remains selected
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="conv-u-2"]');
    await page.waitForSelector('.fm-input-bar textarea', { timeout: 5000 });
    await settle(page, 200);
    await page.fill('.fm-input-bar textarea', '本地回复一条消息');
    await page.press('.fm-input-bar textarea', 'Enter');
    await settle(page, 400);

    const order4 = await listOrder(page);
    ok(
      'desktop local send: RouRou promotes to 2nd and keeps aria-selected=true',
      order4[0].id === 'conv-u-1'
        && order4[1].id === 'conv-u-2' && order4[1].selected
        && order4[2].id === 'bot-sess-b1',
      JSON.stringify(order4.map((x) => `${x.id}(sel=${x.selected})`)),
    );

    const desktopOverflow = await page.evaluate(() => {
      const box = document.getElementById('fm-conversations');
      return box ? box.scrollWidth - box.clientWidth : 0;
    });
    ok('desktop list no horizontal overflow', desktopOverflow <= 1, `overflow=${desktopOverflow}`);
    await desktopCtx.close();

    // ── 2. Mobile (390x844) ─────────────────────────────────────────────
    const mobileCtx = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
    const mPage = await mobileCtx.newPage();
    await mPage.addInitScript(buildWsInitScript());
    await mPage.goto(baseUrl, { waitUntil: 'domcontentloaded' });
    await mPage.waitForSelector('#fm-conversations .fm-conv-row', { timeout: 10000 });
    await settle(mPage, 350);

    // Mobile Scenario: XiaoMing receives new WS message -> jumps to 2nd above Bot Spider
    await mPage.evaluate(() => {
      window.__mockWs._emit({
        type: 'friend_event',
        event: 'message_new',
        conversationId: 'conv-u-3',
        messageId: 902,
        senderId: 'u-3',
        kind: 'text',
        body: '手机端测试：XiaoMing 最新来信',
        createdAt: new Date(Date.now() - 5_000).toISOString(),
      });
    });
    await settle(mPage, 300);

    const mOrder1 = await listOrder(mPage);
    ok(
      'mobile friend new msg: pinned stays 1st, XiaoMing jumps to 2nd above Bot Spider',
      mOrder1[0].id === 'conv-u-1' && mOrder1[0].pinned
        && mOrder1[1].id === 'conv-u-3' && mOrder1[1].unread === '1'
        && mOrder1.findIndex((x) => x.id === 'bot-sess-b1') > 1,
      JSON.stringify(mOrder1.map((x) => x.id)),
    );
    await mPage.screenshot({ path: resolve(EVIDENCE_DIR, 'mobile-01-friend-promoted.png') });

    // Mobile Scenario: Bot Spider receives new WS message -> jumps to 2nd above XiaoMing
    await mPage.evaluate(() => {
      window.__mockWs._emit({
        type: 'textDelta',
        sessionId: 'bot-sess-b1',
        delta: '手机端测试：Spider 最新回复',
      });
      window.__mockWs._emit({
        type: 'done',
        sessionId: 'bot-sess-b1',
        durationMs: 100,
      });
    });
    await settle(mPage, 300);

    const mOrder2 = await listOrder(mPage);
    ok(
      'mobile bot new msg: pinned stays 1st, Bot Spider jumps to 2nd above XiaoMing',
      mOrder2[0].id === 'conv-u-1' && mOrder2[0].pinned
        && mOrder2[1].id === 'bot-sess-b1'
        && mOrder2[2].id === 'conv-u-3',
      JSON.stringify(mOrder2.map((x) => x.id)),
    );
    await mPage.screenshot({ path: resolve(EVIDENCE_DIR, 'mobile-02-bot-promoted.png') });

    const mobileOverflow = await mPage.evaluate(() => {
      const box = document.getElementById('fm-conversations');
      return {
        docOverflow: document.documentElement.scrollWidth - window.innerWidth,
        boxOverflow: box ? box.scrollWidth - box.clientWidth : 0,
      };
    });
    ok(
      'mobile no horizontal overflow',
      mobileOverflow.docOverflow <= 1 && mobileOverflow.boxOverflow <= 1,
      JSON.stringify(mobileOverflow),
    );
    await mobileCtx.close();

    console.log(`ALL PASSED (${checks} checks)`);
  } finally {
    await browser.close();
    server.close();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
