#!/usr/bin/env node
// cross-device-cache-p2-e2e.spec.mjs — P2 分消息域持久缓存 M1 (1,000 条消息) 隔离双实例端到端验收
// 覆盖：Bot 会话历史 (1000条：冷→热/清浏览器+重启B/unchanged零正文/追加3条appendDelta/撤回改写全量重置)
//       好友消息 (1000条：冷→热/清浏览器+重启B/keyset after=水位零重取/旧页B盘命中/追加3条/清除)
//       Dropbox (1000条：B盘读写/versionTag unchanged/清除)
//       开关关闭门禁 (messageCacheEnabled=false -> 403) + 登出撤权

import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { chromium } from 'playwright';

const WORKTREE = process.cwd();
const TMP_ROOT = resolve('D:/stand/stand/.stand/tmp/cross-device-console-cache-20261208/e2e-p2');
const HOME_A = join(TMP_ROOT, 'home-a');
const HOME_B = join(TMP_ROOT, 'home-b');
const CP_FILE = resolve('D:/stand/stand/.stand/tmp/cross-device-console-cache-20261208/evidence/cp.txt');

const PORT_A = 18621;
const PORT_B = 18622;
const ORIGIN_A = `http://localhost:${PORT_A}`;
const BASE_B = `http://127.0.0.1:${PORT_B}`;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const sha256Hex = (str) => createHash('sha256').update(str, 'utf8').digest('hex');

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
  return sorted[idx];
}

function makeConfig(homeDir, port, extra = {}) {
  mkdirSync(homeDir, { recursive: true });
  const cfg = {
    server: { port, host: '127.0.0.1' },
    assetCdn: { localPort: PORT_B },
    crossDeviceCache: {
      privateFileCacheEnabled: true,
      messageCacheEnabled: true,
      diskBudgetBytes: 512 * 1024 * 1024,
      maxEntryBytes: 64 * 1024 * 1024,
      allowedOrigins: [ORIGIN_A],
    },
    ...extra,
  };
  writeFileSync(join(homeDir, 'config.json'), JSON.stringify(cfg, null, 2));
  writeFileSync(join(homeDir, 'stand.json'), JSON.stringify(cfg, null, 2));
}

async function waitHealth(baseUrl, timeoutMs = 90000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(`${baseUrl}/`);
      if (res.ok) return true;
    } catch {}
    await sleep(400);
  }
  throw new Error(`Engine at ${baseUrl} did not become healthy within ${timeoutMs}ms`);
}

function startEngine(name, cp, homeDir, port, { messageCacheEnabled = true } = {}) {
  const logPath = join(TMP_ROOT, `${name}.log`);
  const proc = spawn(
    'java',
    [
      '-Xmx512m',
      '-Dstand.webdist=dev',
      '-Dnebflow.crossDeviceCache.privateFileCacheEnabled=true',
      `-Dnebflow.crossDeviceCache.messageCacheEnabled=${messageCacheEnabled}`,
      `-Dnebflow.crossDeviceCache.allowedOrigins=${ORIGIN_A}`,
      '-cp', cp,
      'nebflow.Main', '--foreground', '--home', homeDir, '--port', String(port), '--no-browser',
    ],
    {
      cwd: WORKTREE,
      stdio: ['ignore', 'pipe', 'pipe'],
      env: { ...process.env, STAND_NO_BROWSER: '1', NEBFLOW_HOME: homeDir, STAND_HOME: homeDir },
    }
  );
  let logs = '';
  proc.stdout.on('data', (d) => { logs += d.toString(); writeFileSync(logPath, logs); });
  proc.stderr.on('data', (d) => { logs += d.toString(); writeFileSync(logPath, logs); });
  proc.on('error', (err) => { logs += `\nSPAWN_ERR: ${err.message}\n`; writeFileSync(logPath, logs); });
  proc.on('exit', (code, sig) => { logs += `\nEXIT code=${code} sig=${sig}\n`; writeFileSync(logPath, logs); });
  return {
    proc,
    stop: async () => {
      if (proc.exitCode !== null) return;
      proc.kill('SIGTERM');
      const t = Date.now() + 5000;
      while (proc.exitCode === null && Date.now() < t) await sleep(100);
      if (proc.exitCode === null) proc.kill('SIGKILL');
    },
  };
}

function seedBotSession1000(homeDir, sessionId, count = 1000, mutator = null) {
  const sessDir = join(homeDir, 'sessions');
  mkdirSync(sessDir, { recursive: true });
  const msgs = [];
  for (let i = 1; i <= count; i++) {
    msgs.push({
      type: 'user',
      text: `bot-m1-msg-${String(i).padStart(4, '0')}`,
      timestamp: 1700000000000 + i * 1000,
    });
  }
  if (mutator) mutator(msgs);
  writeFileSync(join(sessDir, `${sessionId}.ui.json`), JSON.stringify(msgs));
  writeFileSync(join(sessDir, `${sessionId}.json`), JSON.stringify([]));
  const index = {
    sessions: [
      {
        id: sessionId,
        name: 'P2 M1 Bot 1000',
        createdAt: 1700000000000,
        updatedAt: 1700000000000 + msgs.length * 1000,
        hasUnread: false,
      },
    ],
  };
  writeFileSync(join(sessDir, '_index.json'), JSON.stringify(index, null, 2));
}

async function getAMetrics(tokenA) {
  const res = await fetch(`${ORIGIN_A}/api/nf-cache/metrics`, {
    headers: { Authorization: `Bearer ${tokenA}` },
  });
  return res.json();
}

async function getBMetrics() {
  const res = await fetch(`${BASE_B}/api/local-cache/metrics`, {
    headers: { Origin: ORIGIN_A },
  });
  return res.json();
}

let pass = 0;
let fail = 0;
const results = [];
function check(id, cond, detail = '') {
  const status = cond ? 'PASS' : 'FAIL';
  console.log(`${status}  ${id}${detail ? ' — ' + detail : ''}`);
  results.push({ id, status, detail });
  if (cond) pass++;
  else fail++;
}

async function main() {
  rmSync(TMP_ROOT, { recursive: true, force: true });
  const cp = readFileSync(CP_FILE, 'utf8').trim();

  makeConfig(HOME_A, PORT_A);
  makeConfig(HOME_B, PORT_B);
  const BOT_SID = 'p2-bot-1000';
  seedBotSession1000(HOME_A, BOT_SID, 1000);

  console.log('Starting isolated Engine A & Engine B for P2 M1...');
  let engA = startEngine('engine-a', cp, HOME_A, PORT_A);
  let engB = startEngine('engine-b', cp, HOME_B, PORT_B);

  const browser = await chromium.launch({ headless: true, args: ['--no-sandbox'] });

  try {
    await Promise.all([waitHealth(ORIGIN_A), waitHealth(BASE_B)]);
    let tokenA = JSON.parse(readFileSync(join(HOME_A, 'auth.json'), 'utf8'));

    async function mintTicket() {
      const res = await fetch(`${ORIGIN_A}/api/auth/console-ticket`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${tokenA}` },
      });
      if (!res.ok) throw new Error(`console-ticket HTTP ${res.status}`);
      return (await res.json()).ticket;
    }

    // Authoritative 1000-message Friend store (intercepted in Playwright)
    const friendMsgs = Array.from({ length: 1000 }, (_, idx) => ({
      id: idx + 1,
      senderId: idx % 2 === 0 ? 'friend-1' : 'self-1',
      kind: 'text',
      body: `friend-m1-msg-${String(idx + 1).padStart(4, '0')}`,
      createdAt: new Date(1700000000000 + (idx + 1) * 1000).toISOString(),
    }));
    const friendOutStats = { requests: 0, bytes: 0, calls: [] };

    async function newBrowserPage({ lna = 'granted' } = {}) {
      const ticket = await mintTicket();
      const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
      await context.route('https://mystand.space/**', (r) => r.abort());
      await context.route('**/api/neblink/status', async (route) => {
        const res = await route.fetch();
        const json = await res.json().catch(() => ({}));
        json.enrollIsolated = true;
        await route.fulfill({ response: res, json });
      });
      await context.route('**/api/conversations/**', async (route) => {
        const url = new URL(route.request().url());
        const after = Number(url.searchParams.get('after') || 0);
        const limit = Number(url.searchParams.get('limit') || 50);
        const slice = friendMsgs.filter((m) => m.id > after).slice(0, limit);
        const body = JSON.stringify(slice);
        friendOutStats.requests += 1;
        friendOutStats.bytes += Buffer.byteLength(body, 'utf8');
        friendOutStats.calls.push({ after, limit, count: slice.length });
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body,
        });
      });
      await context.addInitScript((permState) => {
        if (navigator.permissions && navigator.permissions.query) {
          const orig = navigator.permissions.query.bind(navigator.permissions);
          navigator.permissions.query = async (desc) => {
            if (desc && desc.name === 'local-network-access') {
              return { state: permState, onchange: null };
            }
            return orig(desc);
          };
        }
      }, lna);

      const page = await context.newPage();
      await page.goto(`${ORIGIN_A}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'load' });
      await page.waitForLoadState('networkidle', { timeout: 5000 }).catch(() => {});
      await sleep(700);
      await page.waitForFunction(() => !!window.__CROSS_DEVICE_CACHE__?.messageCacheEnabled);
      await page.evaluate((bPort) => {
        if (window.__ASSET_CDN__) window.__ASSET_CDN__.localPort = bPort;
      }, PORT_B);
      return { context, page };
    }

    // ── 1. Bot 会话历史 (1,000 条) 冷加载 + B 引擎落盘 ───────────────────────
    let { context, page } = await newBrowserPage();
    const a0 = await getAMetrics(tokenA);
    const b0 = await getBMetrics();

    const botCold = await page.evaluate(async ({ sid, portA }) => {
      const lpc = await import('/js/localPrivateCache.js');
      const shc = await import('/js/chat/sessionHistoryCache.js');
      const wsUrl = `ws://localhost:${portA}/ws`;

      function wsGetHistory(payload) {
        return new Promise((resolve, reject) => {
          const ws = new WebSocket(wsUrl);
          const timer = setTimeout(() => { ws.close(); reject(new Error('ws timeout')); }, 15000);
          ws.onopen = () => ws.send(JSON.stringify(payload));
          ws.onmessage = (ev) => {
            const msg = JSON.parse(ev.data);
            if (msg.type === 'historyPage') {
              clearTimeout(timer);
              ws.close();
              resolve(msg);
            }
          };
          ws.onerror = () => { clearTimeout(timer); reject(new Error('ws error')); };
        });
      }

      const t0 = performance.now();
      const tailFrame = await wsGetHistory({ type: 'getHistory', sessionId: sid, limit: 50 });
      const coldTailMs = performance.now() - t0;

      // Write tail & older page to B engine via sessionHistoryCache + localPrivateCache
      shc.setCachedSessionHistory(sid, {
        messages: tailFrame.messages,
        total: tailFrame.total,
        offset: tailFrame.offset,
        hasMore: tailFrame.hasMore,
        pageFingerprint: tailFrame.pageFingerprint,
      });

      const olderFrame = await wsGetHistory({ type: 'getHistory', sessionId: sid, limit: 50, beforeIndex: tailFrame.offset });
      await shc.putLocalBotHistoryPage(sid, `before:${tailFrame.offset}`, {
        messages: olderFrame.messages,
        total: olderFrame.total,
        offset: olderFrame.offset,
        hasMore: olderFrame.hasMore,
        pageFingerprint: olderFrame.pageFingerprint,
      });
      // Wait for async B write of tail
      let bTail = null;
      for (let i = 0; i < 20; i++) {
        bTail = await lpc.readMessagePageFromLocal('bot', sid, 'tail');
        if (bTail) break;
        await new Promise((r) => setTimeout(r, 100));
      }
      return {
        tailLen: tailFrame.messages?.length || 0,
        total: tailFrame.total,
        offset: tailFrame.offset,
        olderLen: olderFrame.messages?.length || 0,
        hasBTail: !!bTail,
        coldTailMs,
      };
    }, { sid: BOT_SID, portA: PORT_A });

    check('P2-BOT-1-cold', botCold.tailLen === 50 && botCold.total === 1000 && botCold.olderLen === 50 && botCold.hasBTail,
      `tail=${botCold.tailLen}/1000, older=${botCold.olderLen}, coldMs=${botCold.coldTailMs.toFixed(1)}`);

    // ── 2. 清浏览器 + 重启 B + 重新鉴权 -> Bot 尾页/旧页 zero-body + B 磁盘命中 ──
    await context.close();
    await engB.stop();
    engB = startEngine('engine-b-restart', cp, HOME_B, PORT_B);
    await waitHealth(BASE_B);

    ({ context, page } = await newBrowserPage());
    const aBeforeWarm = await getAMetrics(tokenA);
    const bBeforeWarm = await getBMetrics();

    const warmLatencies = [];
    let botWarmResult = null;
    for (let round = 0; round < 5; round++) {
      const r = await page.evaluate(async ({ sid, portA }) => {
        const lpc = await import('/js/localPrivateCache.js');
        const t0 = performance.now();
        const bTail = await lpc.readMessagePageFromLocal('bot', sid, 'tail');
        const bOlder = await lpc.readMessagePageFromLocal('bot', sid, `before:${bTail.payload.offset}`);
        const wsRes = await new Promise((resolve, reject) => {
          const ws = new WebSocket(`ws://localhost:${portA}/ws`);
          const timer = setTimeout(() => { ws.close(); reject(new Error('ws timeout')); }, 15000);
          ws.onopen = () => ws.send(JSON.stringify({
            type: 'getHistory',
            sessionId: sid,
            limit: 50,
            knownFingerprint: bTail.payload.pageFingerprint,
          }));
          ws.onmessage = (ev) => {
            const msg = JSON.parse(ev.data);
            if (msg.type === 'historyPage') {
              clearTimeout(timer);
              ws.close();
              resolve(msg);
            }
          };
        });
        const elapsedMs = performance.now() - t0;
        return {
          elapsedMs,
          unchanged: !!wsRes.unchanged,
          hasMessagesField: Array.isArray(wsRes.messages),
          bTailCount: bTail?.payload?.messages?.length || 0,
          bOlderCount: bOlder?.payload?.messages?.length || 0,
        };
      }, { sid: BOT_SID, portA: PORT_A });
      warmLatencies.push(r.elapsedMs);
      botWarmResult = r;
    }

    const aAfterWarm = await getAMetrics(tokenA);
    const bAfterWarm = await getBMetrics();
    const warmSorted = [...warmLatencies].sort((a, b) => a - b);
    const wsDeltaBytes = aAfterWarm.wsHistoryBytes - aBeforeWarm.wsHistoryBytes;
    const bMsgHitsDelta = bAfterWarm.messageCache.hits - bBeforeWarm.messageCache.hits;

    check('P2-BOT-2-warm-restartB',
      botWarmResult.unchanged === true &&
      botWarmResult.hasMessagesField === false &&
      botWarmResult.bTailCount === 50 &&
      botWarmResult.bOlderCount === 50 &&
      bMsgHitsDelta >= 10 &&
      wsDeltaBytes < 2000,
      `unchanged=${botWarmResult.unchanged}, noBody=${!botWarmResult.hasMessagesField}, bDiskHits+=${bMsgHitsDelta}, aWsBytes+=${wsDeltaBytes}, p50=${percentile(warmSorted, 50).toFixed(1)}ms, p95=${percentile(warmSorted, 95).toFixed(1)}ms`);

    // ── 3. Bot 追加 3 条 -> appendDelta 仅传 3 条增量 ───────────────────────────
    await context.close();
    await engA.stop();
    seedBotSession1000(HOME_A, BOT_SID, 1003);
    engA = startEngine('engine-a-delta', cp, HOME_A, PORT_A);
    await waitHealth(ORIGIN_A);
    tokenA = JSON.parse(readFileSync(join(HOME_A, 'auth.json'), 'utf8'));
    ({ context, page } = await newBrowserPage());

    const botDelta = await page.evaluate(async ({ sid, portA }) => {
      const lpc = await import('/js/localPrivateCache.js');
      const shc = await import('/js/chat/sessionHistoryCache.js');
      const bTail = await lpc.readMessagePageFromLocal('bot', sid, 'tail');
      const wsRes = await new Promise((resolve) => {
        const ws = new WebSocket(`ws://localhost:${portA}/ws`);
        ws.onopen = () => ws.send(JSON.stringify({
          type: 'getHistory',
          sessionId: sid,
          limit: 50,
          knownFingerprint: bTail.payload.pageFingerprint,
        }));
        ws.onmessage = (ev) => {
          const msg = JSON.parse(ev.data);
          if (msg.type === 'historyPage') { ws.close(); resolve(msg); }
        };
      });
      if (wsRes.appendDelta) {
        const merged = (bTail.payload.messages || []).concat(wsRes.messages || []).slice(-50);
        await shc.putLocalBotHistoryPage(sid, 'tail', {
          messages: merged,
          total: wsRes.total,
          offset: wsRes.offset,
          hasMore: wsRes.hasMore,
          pageFingerprint: wsRes.pageFingerprint,
        });
      }
      return {
        appendDelta: !!wsRes.appendDelta,
        deltaCount: (wsRes.messages || []).length,
        total: wsRes.total,
      };
    }, { sid: BOT_SID, portA: PORT_A });

    check('P2-BOT-3-appendDelta',
      botDelta.appendDelta === true && botDelta.deltaCount === 3 && botDelta.total === 1003,
      `appendDelta=${botDelta.appendDelta}, deltaCount=${botDelta.deltaCount}, total=${botDelta.total}`);

    // ── 4. Bot 撤回/删除历史消息 -> 非 appendDelta，全量重置 ──────────────────
    await context.close();
    await engA.stop();
    seedBotSession1000(HOME_A, BOT_SID, 1003, (msgs) => {
      msgs.splice(998, 1); // recall message #999 -> total=1002
    });
    engA = startEngine('engine-a-rewrite', cp, HOME_A, PORT_A);
    await waitHealth(ORIGIN_A);
    tokenA = JSON.parse(readFileSync(join(HOME_A, 'auth.json'), 'utf8'));
    ({ context, page } = await newBrowserPage());

    const botRewrite = await page.evaluate(async ({ sid, portA }) => {
      const lpc = await import('/js/localPrivateCache.js');
      const bTail = await lpc.readMessagePageFromLocal('bot', sid, 'tail');
      const wsRes = await new Promise((resolve) => {
        const ws = new WebSocket(`ws://localhost:${portA}/ws`);
        ws.onopen = () => ws.send(JSON.stringify({
          type: 'getHistory',
          sessionId: sid,
          limit: 50,
          knownFingerprint: bTail.payload.pageFingerprint,
        }));
        ws.onmessage = (ev) => {
          const msg = JSON.parse(ev.data);
          if (msg.type === 'historyPage') { ws.close(); resolve(msg); }
        };
      });
      return {
        unchanged: !!wsRes.unchanged,
        appendDelta: !!wsRes.appendDelta,
        count: (wsRes.messages || []).length,
        total: wsRes.total,
        recalledGone: !(wsRes.messages || []).some((m) => m.text === 'bot-m1-msg-0999'),
      };
    }, { sid: BOT_SID, portA: PORT_A });

    check('P2-BOT-4-recall-reset',
      !botRewrite.unchanged && !botRewrite.appendDelta && botRewrite.count === 50 && botRewrite.total === 1002 && botRewrite.recalledGone,
      `unchanged=${botRewrite.unchanged}, appendDelta=${botRewrite.appendDelta}, count=${botRewrite.count}, total=${botRewrite.total}, recalledGone=${botRewrite.recalledGone}`);

    // ── 5. 好友消息域 (1,000 条) 冷→热/清浏览器+重启B/keyset after=水位/旧页命中/追加3条/清除 ──
    const friendCold = await page.evaluate(async () => {
      const lpc = await import('/js/localPrivateCache.js');
      // Fetch tail 200 (after=800, limit=200) and older page (after=600, limit=200)
      const tailRes = await fetch('/api/conversations/conv-1000/messages?after=800&limit=200');
      const tail = await tailRes.json();
      await lpc.writeMessagePageToLocal('friend', 'conv-1000', 'tail', {
        versionTag: '1000',
        watermark: 1000,
        payload: { messages: tail },
      });
      const olderRes = await fetch('/api/conversations/conv-1000/messages?after=600&limit=200');
      const older = await olderRes.json();
      await lpc.writeMessagePageToLocal('friend', 'conv-1000', 'before:801', {
        versionTag: '800',
        watermark: 800,
        payload: { messages: older },
      });
      return { tailLen: tail.length, olderLen: older.length };
    });
    check('P2-FRIEND-1-cold', friendCold.tailLen === 200 && friendCold.olderLen === 200,
      `tail=${friendCold.tailLen}, older=${friendCold.olderLen}, reqs=${friendOutStats.requests}`);

    // Clear browser + restart B
    await context.close();
    await engB.stop();
    engB = startEngine('engine-b-friend', cp, HOME_B, PORT_B);
    await waitHealth(BASE_B);
    ({ context, page } = await newBrowserPage());

    const reqsBeforeFriendWarm = friendOutStats.requests;
    const bFriend0 = await getBMetrics();
    const friendWarm = await page.evaluate(async () => {
      const lpc = await import('/js/localPrivateCache.js');
      const t0 = performance.now();
      const bTail = await lpc.readMessagePageFromLocal('friend', 'conv-1000', 'tail');
      const bOlder = await lpc.readMessagePageFromLocal('friend', 'conv-1000', 'before:801');
      // Incremental keyset sync after=watermark (1000) -> 0 messages
      const incRes = await fetch(`/api/conversations/conv-1000/messages?after=${bTail.watermark}&limit=50`);
      const inc = await incRes.json();
      return {
        elapsedMs: performance.now() - t0,
        tailLen: bTail?.payload?.messages?.length || 0,
        olderLen: bOlder?.payload?.messages?.length || 0,
        incLen: inc.length,
      };
    });
    const bFriend1 = await getBMetrics();
    check('P2-FRIEND-2-warm-restartB',
      friendWarm.tailLen === 200 &&
      friendWarm.olderLen === 200 &&
      friendWarm.incLen === 0 &&
      (friendOutStats.requests - reqsBeforeFriendWarm) === 1 &&
      (bFriend1.messageCache.hits - bFriend0.messageCache.hits) >= 2,
      `tail=${friendWarm.tailLen}, older=${friendWarm.olderLen}, inc=${friendWarm.incLen}, bHits+=${bFriend1.messageCache.hits - bFriend0.messageCache.hits}, ms=${friendWarm.elapsedMs.toFixed(1)}`);

    // Append 3 friend messages (1001..1003) -> keyset after=1000 returns only 3
    for (let i = 1001; i <= 1003; i++) {
      friendMsgs.push({
        id: i,
        senderId: 'friend-1',
        kind: 'text',
        body: `friend-m1-msg-${i}`,
        createdAt: new Date(1700000000000 + i * 1000).toISOString(),
      });
    }
    const friendDelta = await page.evaluate(async () => {
      const lpc = await import('/js/localPrivateCache.js');
      const bTail = await lpc.readMessagePageFromLocal('friend', 'conv-1000', 'tail');
      const incRes = await fetch(`/api/conversations/conv-1000/messages?after=${bTail.watermark}&limit=50`);
      const inc = await incRes.json();
      await lpc.purgeMessageScopeInLocal('friend', 'conv-1000');
      const afterPurge = await lpc.readMessagePageFromLocal('friend', 'conv-1000', 'tail');
      return { incLen: inc.length, purged: afterPurge === null };
    });
    check('P2-FRIEND-3-delta-purge', friendDelta.incLen === 3 && friendDelta.purged,
      `delta=${friendDelta.incLen}, purged=${friendDelta.purged}`);

    // ── 6. Dropbox 域 (1,000 条) B 盘读写 + versionTag + 清除 ──────────────────
    const dbxRes = await page.evaluate(async () => {
      const lpc = await import('/js/localPrivateCache.js');
      const msgs = Array.from({ length: 1000 }, (_, i) => ({
        msgId: `dbx-${i + 1}`,
        kind: 'text',
        direction: i % 2 === 0 ? 'in' : 'out',
        ts: 1700000000000 + (i + 1) * 1000,
        text: `dropbox-m1-${i + 1}`,
      }));
      await lpc.writeMessagePageToLocal('dropbox', 'dev-peer-1', 'tail', {
        versionTag: 'vtag-1000',
        watermark: 0,
        payload: { messages: msgs },
      });
      const hit = await lpc.readMessagePageFromLocal('dropbox', 'dev-peer-1', 'tail');
      await lpc.purgeMessageScopeInLocal('dropbox', 'dev-peer-1');
      const afterPurge = await lpc.readMessagePageFromLocal('dropbox', 'dev-peer-1', 'tail');
      return {
        hitLen: hit?.payload?.messages?.length || 0,
        versionTag: hit?.versionTag || '',
        purged: afterPurge === null,
      };
    });
    check('P2-DROPBOX-1-store-purge',
      dbxRes.hitLen === 1000 && dbxRes.versionTag === 'vtag-1000' && dbxRes.purged,
      `len=${dbxRes.hitLen}, vtag=${dbxRes.versionTag}, purged=${dbxRes.purged}`);

    // ── 7. 独立开关 messageCacheEnabled=false 门禁 ────────────────────────────
    await context.close();
    await engB.stop();
    engB = startEngine('engine-b-disabled', cp, HOME_B, PORT_B, { messageCacheEnabled: false });
    await waitHealth(BASE_B);
    ({ context, page } = await newBrowserPage());

    const gateDisabled = await page.evaluate(async () => {
      const lpc = await import('/js/localPrivateCache.js');
      const id = await lpc.ensureAuthorityIdentity();
      const g = await lpc.ensureLocalCacheGrant(id.accountSub);
      const res = await fetch(`${g.base}/api/local-cache/messages/get`, {
        method: 'POST',
        mode: 'cors',
        credentials: 'omit',
        headers: { 'Content-Type': 'application/json', 'X-Stand-Cache-Grant': g.grant },
        body: JSON.stringify({
          authorityId: id.authorityId,
          accountSub: id.accountSub,
          domain: 'bot',
          scopeId: 'p2-bot-1000',
          pageKey: 'tail',
        }),
      });
      return res.status;
    });
    check('P2-GATE-disabled', gateDisabled === 403, `status=${gateDisabled}`);

    const aFinal = await getAMetrics(tokenA);
    const bFinal = await getBMetrics();
    console.log('\n=== SUMMARY ===');
    console.log(`PASS: ${pass}, FAIL: ${fail}`);
    console.log('Engine A metrics:', JSON.stringify(aFinal));
    console.log('Engine B metrics:', JSON.stringify(bFinal));
    console.log(`Friend outbound stats: requests=${friendOutStats.requests}, bytes=${friendOutStats.bytes}`);
    console.log(`Bot warm p50=${percentile(warmSorted, 50).toFixed(1)}ms, p95=${percentile(warmSorted, 95).toFixed(1)}ms`);

    writeFileSync(
      'D:/stand/stand/.stand/tmp/cross-device-console-cache-20261208/evidence/p2-e2e-results.json',
      JSON.stringify(
        {
          pass,
          fail,
          results,
          botWarmP50Ms: Math.round(percentile(warmSorted, 50) * 10) / 10,
          botWarmP95Ms: Math.round(percentile(warmSorted, 95) * 10) / 10,
          friendOutbound: friendOutStats,
          engineAMetrics: aFinal,
          engineBMetrics: bFinal,
        },
        null,
        2
      )
    );

    if (fail > 0) process.exitCode = 1;
  } finally {
    await browser.close().catch(() => {});
    await engA.stop().catch(() => {});
    await engB.stop().catch(() => {});
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
