// msg-list-status-align.spec.mjs — 双端（桌面 1440×900 + 手机 390×844，暗/亮）E2E：
// 消息列表状态与会话内状态胶囊/语音气泡单源对齐（含 AskUser 等待确认、权限审批、错误、冻结、整理中、工作中、后台、空闲）

import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';

let checks = 0;
function ok(name, cond, detail) {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: true } };
const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];

const BOTS = [
  { id: 'spider', name: 'Spider', avatar: { color: '#ef4444', pattern: BOT_PATTERN }, intro: '主控调度', plugins: [], modelRef: null, sessionId: 'bot-sess-spider', createdAt: 1764620000000, updatedAt: 1764620000000 },
  { id: 'ask', name: 'DeployBot', avatar: { color: '#3b82f6', pattern: BOT_PATTERN }, intro: '发布助手', plugins: [], modelRef: null, sessionId: 'bot-sess-ask', createdAt: 1764619500000, updatedAt: 1764619500000 },
  { id: 'perm', name: 'OpsBot', avatar: { color: '#10b981', pattern: BOT_PATTERN }, intro: '运维审批', plugins: [], modelRef: null, sessionId: 'bot-sess-perm', createdAt: 1764619000000, updatedAt: 1764619000000 },
  { id: 'err', name: 'AuditBot', avatar: { color: '#f97316', pattern: BOT_PATTERN }, intro: '审计助手', plugins: [], modelRef: null, sessionId: 'bot-sess-err', createdAt: 1764618500000, updatedAt: 1764618500000 },
  { id: 'frozen', name: 'NightBot', avatar: { color: '#6366f1', pattern: BOT_PATTERN }, intro: '定时值守', plugins: [], modelRef: null, sessionId: 'bot-sess-frozen', createdAt: 1764618000000, updatedAt: 1764618000000 },
  { id: 'compact', name: 'MemoBot', avatar: { color: '#8b5cf6', pattern: BOT_PATTERN }, intro: '记忆整理', plugins: [], modelRef: null, sessionId: 'bot-sess-compact', createdAt: 1764617500000, updatedAt: 1764617500000 },
  { id: 'bg', name: 'CrawlBot', avatar: { color: '#06b6d4', pattern: BOT_PATTERN }, intro: '后台采集', plugins: [], modelRef: null, sessionId: 'bot-sess-bg', createdAt: 1764617000000, updatedAt: 1764617000000 },
];

const SESSIONS = [
  { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
  { id: 'bot-sess-ask', name: 'DeployBot', sessionKind: 'bot', botId: 'ask', lastPreview: '等待确认发布策略', lastMessageAt: 1764620500000 },
  { id: 'bot-sess-perm', name: 'OpsBot', sessionKind: 'bot', botId: 'perm', lastPreview: '申请执行磁盘清理命令', lastMessageAt: 1764620400000 },
  { id: 'bot-sess-spider', name: 'Spider', sessionKind: 'bot', botId: 'spider', lastPreview: '正在调度子任务', lastMessageAt: 1764620300000 },
  { id: 'bot-sess-err', name: 'AuditBot', sessionKind: 'bot', botId: 'err', lastPreview: '模型调用异常，等待重试', lastMessageAt: 1764620200000 },
  { id: 'bot-sess-frozen', name: 'NightBot', sessionKind: 'bot', botId: 'frozen', lastPreview: '处于冻结时段', lastMessageAt: 1764620100000 },
  { id: 'bot-sess-compact', name: 'MemoBot', sessionKind: 'bot', botId: 'compact', lastPreview: '正在整理上下文记忆', lastMessageAt: 1764620050000 },
  { id: 'bot-sess-bg', name: 'CrawlBot', sessionKind: 'bot', botId: 'bg', lastPreview: '后台 2 个子代理采集中', lastMessageAt: 1764620000000 },
  { id: 'temp-1', name: 'QuickChat', sessionKind: 'temp', lastPreview: '空闲待命', lastMessageAt: 1764619900000 },
];

const API_STUBS = {
  '/api/neblink/status': { body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: '本机', platform: 'windows' }, peers: [] } },
  '/api/conversations': { body: [] },
  '/api/friends': { body: { friends: [], incoming: [], outgoing: [] } },
  '/api/groups': { body: [] },
  '/api/groups/invites': { body: { incoming: [] } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
  '/api/models': { body: { models: [] } },
  '/api/bots': { body: { bots: BOTS } },
};

const EXPECTED_ROWS = [
  { sid: 'bot-sess-ask', state: 'waiting', bubble: 's-frozen', label: '等待确认' },
  { sid: 'bot-sess-perm', state: 'waiting', bubble: 's-frozen', label: '等待确认' },
  { sid: 'bot-sess-err', state: 'frozen-error', bubble: 's-frozenerr', label: '错误' },
  { sid: 'bot-sess-frozen', state: 'frozen', bubble: 's-frozen', label: '冻结中' },
  { sid: 'bot-sess-compact', state: 'compacting', bubble: 's-processing', label: '整理中' },
  { sid: 'bot-sess-spider', state: 'working', bubble: 's-nebula', label: '工作中' },
  { sid: 'bot-sess-bg', state: 'bgagents', bubble: 's-bg', label: '后台2个' },
  { sid: 'temp-1', state: 'idle', bubble: 's-idle', label: '空闲' },
];

async function runCase(browser, { name, width, height, theme, mobile, shotPath }) {
  const s = await createSession(browser, {
    width,
    height,
    deviceScaleFactor: 1,
    colorScheme: theme,
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  try {
    await s.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
    await s.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
    await settle(s.page, 200);

    // 1. Cold-start / snapshot states for non-active sessions:
    //    - pendingAsksSnapshot covers AskUser (bot-sess-ask) & askPermission (bot-sess-perm)
    //    - sessionBusyStates covers busy (bot-sess-spider, bot-sess-ask), frozen (bot-sess-frozen), errors (bot-sess-err)
    await s.frame({
      type: 'pendingAsksSnapshot',
      covers: ['askUser', 'mcpPermission', 'askPermission'],
      asks: [
        {
          type: 'askUser',
          sessionId: 'bot-sess-ask',
          requestId: 'req-ask-1',
          replayed: true,
          items: [{ id: 'q1', header: '发布确认', question: '是否立即发布生产版本？', options: [{ label: '确认发布' }, { label: '暂缓' }] }],
        },
        {
          type: 'askPermission',
          sessionId: 'bot-sess-perm',
          requestId: 'req-perm-1',
          toolName: 'Bash',
          summary: '清理过期日志',
          replayed: true,
        },
      ],
    });
    await s.frame({
      type: 'sessionBusyStates',
      states: { 'bot-sess-spider': true, 'bot-sess-ask': true },
      frozen: { 'bot-sess-frozen': true },
      errors: { 'bot-sess-err': true },
    });
    await s.frame({ type: 'compactStart', sessionId: 'bot-sess-compact' });
    await s.frame({
      type: 'activeAgents',
      agents: [
        { rootSessionId: 'bot-sess-bg', sessionId: 'bg-1', agentId: 'bg-1', name: 'Worker-1', status: 'processing', active: true },
        { rootSessionId: 'bot-sess-bg', sessionId: 'bg-2', agentId: 'bg-2', name: 'Worker-2', status: 'processing', active: true },
      ],
    });

    await s.page.evaluate((th) => {
      document.documentElement.setAttribute('data-theme', th);
      try { localStorage.setItem('theme', th); } catch {}
    }, theme);
    await settle(s.page, 300);

    if (mobile) {
      await s.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('messages'));
    } else {
      await s.page.click('#messages-btn');
      await s.page.waitForFunction(() => !!document.querySelector('#panel-messages.active'), null, { timeout: 15000 });
    }
    await s.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .bot-conv-row').length >= 8, null, { timeout: 15000 });
    await settle(s.page, 400);

    // 2. Assert every status row, single-source bubble class, zero clipping, zero horizontal overflow
    const report = await s.page.evaluate(async (expected) => {
      const st = (await import('/js/state.js')).default;
      const docOverflow = document.documentElement.scrollWidth - document.documentElement.clientWidth;
      const list = document.querySelector('#fm-conversations');
      const listOverflow = list ? list.scrollWidth - list.clientWidth : 0;
      const rows = expected.map((exp) => {
        const row = document.querySelector(`#fm-conversations .bot-conv-row[data-session-id="${exp.sid}"]`);
        const chip = row?.querySelector('.bot-conv-status');
        const text = chip?.querySelector('.bot-status-text');
        const av = row?.querySelector('.bot-avatar-wrap');
        const chipR = chip ? chip.getBoundingClientRect() : null;
        const avR = av ? av.getBoundingClientRect() : null;
        const textR = text ? text.getBoundingClientRect() : null;
        return {
          sid: exp.sid,
          found: Boolean(row && chip),
          state: chip?.dataset.statusState || null,
          bubble: chip?.dataset.bubbleState || null,
          label: text?.textContent || '',
          scrollW: chip ? chip.scrollWidth : 0,
          clientW: chip ? chip.clientWidth : 0,
          chipH: chipR ? chipR.height : 0,
          textH: textR ? textR.height : 0,
          centerDiff: (chipR && avR) ? Math.abs((chipR.left + chipR.width / 2) - (avR.left + avR.width / 2)) : 999,
        };
      });
      return { docOverflow, listOverflow, rows, bgAgents: st.sessionBgAgents['bot-sess-bg'] || null };
    }, EXPECTED_ROWS);

    ok(`${name}: zero document horizontal overflow`, report.docOverflow <= 1, `overflow=${report.docOverflow}`);
    ok(`${name}: zero list horizontal overflow`, report.listOverflow <= 1, `overflow=${report.listOverflow}`);
    for (let i = 0; i < EXPECTED_ROWS.length; i++) {
      const exp = EXPECTED_ROWS[i];
      const act = report.rows[i];
      ok(`${name} [${exp.sid}]: row rendered`, act.found, '');
      ok(`${name} [${exp.sid}]: state=${exp.state}`, act.state === exp.state, `got=${act.state}`);
      ok(`${name} [${exp.sid}]: bubble=${exp.bubble}`, act.bubble === exp.bubble, `got=${act.bubble}`);
      ok(`${name} [${exp.sid}]: label=${exp.label}`, act.label === exp.label, `got=${act.label}`);
      ok(`${name} [${exp.sid}]: pill not clipped`, act.scrollW <= act.clientW, `scrollW=${act.scrollW} clientW=${act.clientW}`);
      ok(`${name} [${exp.sid}]: pill single-line`, act.chipH <= 22 && act.textH <= 18, `chipH=${act.chipH} textH=${act.textH}`);
      ok(`${name} [${exp.sid}]: pill centered under avatar`, act.centerDiff <= 1, `diff=${act.centerDiff}`);
    }

    if (shotPath) {
      await s.page.screenshot({ path: shotPath, fullPage: false, animations: 'disabled' });
    }

    // 3. Live transition: non-active askUserClosed clears 等待确认 on bot-sess-perm -> 空闲
    await s.frame({ type: 'askUserClosed', sessionId: 'bot-sess-perm', requestId: 'req-perm-1', reason: 'answered' });
    await settle(s.page, 150);
    const permAfter = await s.page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-perm"] .bot-conv-status').getAttribute('data-status-state');
    ok(`${name}: non-active askPermission closed -> idle`, permAfter === 'idle', `got=${permAfter}`);

    // 4. Switch to DeployBot (bot-sess-ask), verify composer status capsule matches 等待确认,
    //    then answer AskUserQuestion -> both composer capsule & message list fall back to 工作中 -> 空闲
    await s.page.click('#fm-conversations .bot-conv-row[data-session-id="bot-sess-ask"]');
    await settle(s.page, 200);
    const composerBefore = await s.page.evaluate(() => window.__composerCapsules?.()?.status?.state || null);
    ok(`${name}: composer capsule matches waiting`, composerBefore === 'waiting', `got=${composerBefore}`);

    // Answer via askUserClosed (or click card if replayed in view) and verify immediate fallback to working -> idle
    await s.frame({ type: 'askUserClosed', sessionId: 'bot-sess-ask', requestId: 'req-ask-1', reason: 'answered' });
    await settle(s.page, 150);
    const composerWorking = await s.page.evaluate(() => window.__composerCapsules?.()?.status?.state || null);
    ok(`${name}: composer falls back to working after answer`, composerWorking === 'working', `got=${composerWorking}`);

    if (!mobile) {
      const listWorking = await s.page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-ask"] .bot-conv-status').getAttribute('data-status-state');
      ok(`${name}: list falls back to working after answer`, listWorking === 'working', `got=${listWorking}`);
    }

    await s.frame({ type: 'sessionBusy', sessionId: 'bot-sess-ask', busy: false });
    await settle(s.page, 150);
    const composerIdle = await s.page.evaluate(() => window.__composerCapsules?.()?.status?.state || null);
    ok(`${name}: composer settles to idle`, composerIdle === 'idle', `got=${composerIdle}`);
    if (mobile) {
      await s.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('messages'));
      await settle(s.page, 200);
    }
    const listIdle = await s.page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-ask"] .bot-conv-status').getAttribute('data-status-state');
    ok(`${name}: list settles to idle`, listIdle === 'idle', `got=${listIdle}`);
  } finally {
    await s.close();
  }
}

async function main() {
  const evidenceDir = resolve('D:/stand/stand/.stand/tmp/msg-list-status-align-20261208/evidence');
  mkdirSync(evidenceDir, { recursive: true });
  const loaded = loadPlaywright();
  const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
  try {
    await runCase(browser, {
      name: 'desktop-dark-1440',
      width: 1440,
      height: 900,
      theme: 'dark',
      mobile: false,
      shotPath: resolve(evidenceDir, 'desktop-dark.png'),
    });
    await runCase(browser, {
      name: 'desktop-light-1440',
      width: 1440,
      height: 900,
      theme: 'light',
      mobile: false,
      shotPath: resolve(evidenceDir, 'desktop-light.png'),
    });
    await runCase(browser, {
      name: 'mobile-dark-390',
      width: 390,
      height: 844,
      theme: 'dark',
      mobile: true,
      shotPath: resolve(evidenceDir, 'mobile-dark.png'),
    });
    await runCase(browser, {
      name: 'mobile-light-390',
      width: 390,
      height: 844,
      theme: 'light',
      mobile: true,
      shotPath: resolve(evidenceDir, 'mobile-light.png'),
    });
    console.log(`ALL PASSED (${checks} checks)`);
  } finally {
    await browser.close();
  }
}

main().catch((e) => { console.error(e); process.exit(1); });
