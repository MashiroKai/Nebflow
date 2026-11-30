#!/usr/bin/env node
// _parity-side-by-side.mjs — 主会话 vs 社交对话：发出的文件卡 + 消息 footer 并排对照。
// 同一页面内把「主会话装配」与「社交装配」放进各自真实宿主（#chat / .fm-flow 真级联），
// 逐元素量测 + 截图叠放，产出可目检的差异清单证据。
// 用法：node tests/_parity-side-by-side.mjs --out D:/stand-tmp/stand-social-parity-fix
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const OUT = valOf('--out', 'D:/stand-tmp/stand-social-parity-fix');
const WIDTH = Number(valOf('--width', '1280'));
mkdirSync(OUT, { recursive: true });

const FIXED = new Date(2026, 10, 6, 9, 0, 0).getTime();
const iso = (ms) => new Date(ms).toISOString();
const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const MSGS_C1 = [
  { id: 100, senderId: 'u-1', kind: 'text', body: '收到，我看一下这份文件。', createdAt: iso(FIXED - 120000) },
  { id: 101, senderId: 'me', kind: 'text', body: '', attachments: [{ id: 'att-1', name: 'quarterly-report.pdf', size: 204800, state: 'ready', mime: 'application/pdf' }], createdAt: iso(FIXED - 60000) },
  { id: 102, senderId: 'me', kind: 'text', body: '这份是报告，请查收。', createdAt: iso(FIXED - 30000) },
];
const CONVS = [{ conversationId: 'c1', friend: FRIEND1, lastMessage: MSGS_C1[2], unreadCount: 0 }];
const API_STUBS = {
  '/api/conversations': { status: 200, body: CONVS },
  '/api/conversations/c1/messages': { status: 200, body: MSGS_C1 },
  '/api/friends': { status: 200, body: { friends: [FRIEND1], incoming: [], outgoing: [] } },
  '/api/groups': { status: 200, body: [] },
  '/api/groups/invites': { status: 200, body: { incoming: [] } },
  '/api/neblink/status': { status: 200, body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: 'Local PC', platform: 'windows' }, peers: [] } },
  '/api/dropbox/send': { status: 200, body: { ok: true, id: 'drop-1' } },
  '/api/dropbox/upload': { status: 200, body: { ok: true, id: 'drop-up-1' } },
};

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);
const session = await createSession(browser, { width: WIDTH, height: 800, clock: FIXED, apiStubs: API_STUBS });
await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
const { page } = session;
await page.waitForTimeout(400);

// ── 主会话侧实验台：真实 #chat 宿主内，用主会话的装配原语建一行文件消息 + footer ──
await page.evaluate(async (fixed) => {
  const { buildFileCard } = await import('/js/popArtifacts.js');
  const { attachmentArea } = await import('/js/chatItem.js');
  const { createMsgFooterBadge } = await import('/js/chat/durationBadges.js');

  const chat = document.getElementById('chat');
  const lab = document.createElement('div');
  lab.id = 'parity-lab-main';
  lab.style.cssText = 'position:relative;';

  // 正文行（用户文本 + 主会话 footer 装配 = durationBadges → chatItem.messageFooter）
  const rowText = document.createElement('div');
  rowText.className = 'row user';
  const bubble = document.createElement('div');
  bubble.className = 'bubble user';
  bubble.textContent = '这份是报告，请查收。';
  rowText.appendChild(bubble);
  rowText.appendChild(createMsgFooterBadge(fixed, '这份是报告，请查收。'));

  // 文件行（= buildUserMediaRow 对文件档的装配：.row.user-media > .pop-group > .file-card）
  const rowFile = document.createElement('div');
  rowFile.className = 'row pop-artifact user user-media';
  const group = attachmentArea('pop-group');
  group.appendChild(buildFileCard({ name: 'quarterly-report.pdf', ext: 'pdf', size: 204800 }, {}));
  rowFile.appendChild(group);

  lab.append(rowText, rowFile);
  chat.appendChild(lab);
}, FIXED);

// ── 打开社交对话（真实渲染：附件消息 + 文本消息 + 各自 footer）──────────────────
await page.click('#messages-btn');
await page.waitForTimeout(300);
await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
await page.waitForTimeout(700);
await page.waitForTimeout(500);

// ── 量测：两侧文件卡 / footer 的关键计算样式 ──
const metrics = await page.evaluate(() => {
  const csOf = (el) => {
    if (!el) return null;
    const cs = getComputedStyle(el);
    const b = el.getBoundingClientRect();
    return {
      fontSize: cs.fontSize, fontWeight: cs.fontWeight, color: cs.color,
      background: cs.backgroundColor, borderRadius: cs.borderRadius,
      padding: cs.padding, border: cs.border, width: +b.width.toFixed(1), height: +b.height.toFixed(1),
    };
  };
  const mainCard = document.querySelector('#parity-lab-main .file-card');
  const fmCard = document.querySelector('.fm-flow .fm-att .file-card, .fm-flow .file-card');
  const mainFooter = document.querySelector('#parity-lab-main .duration-badge');
  const fmFooter = document.querySelector('.fm-flow .fm-msg-meta');
  const mainBubble = document.querySelector('#parity-lab-main .bubble.user');
  const fmBubble = document.querySelector('.fm-flow .fm-msg.out .fm-msg-bubble .bubble, .fm-flow .fm-msg.out .bubble');
  return {
    mainCard: csOf(mainCard), fmCard: csOf(fmCard),
    mainFooter: csOf(mainFooter), fmFooter: csOf(fmFooter),
    mainBubble: csOf(mainBubble), fmBubble: csOf(fmBubble),
  };
});
writeFileSync(join(OUT, 'parity-metrics-1280.json'), JSON.stringify(metrics, null, 1));
console.log('card same face?', JSON.stringify(metrics.mainCard) === JSON.stringify(metrics.fmCard));
console.log('mainCard:', JSON.stringify(metrics.mainCard));
console.log('fmCard  :', JSON.stringify(metrics.fmCard));
console.log('mainFooter:', JSON.stringify(metrics.mainFooter));
console.log('fmFooter  :', JSON.stringify(metrics.fmFooter));
console.log('mainBubble:', JSON.stringify(metrics.mainBubble));
console.log('fmBubble  :', JSON.stringify(metrics.fmBubble));

// ── 截图：主实验台区 + 社交流区，纵向叠放 ──
await page.screenshot({ path: join(OUT, 'parity-main-lab.png'), clip: { x: 310, y: 60, width: 468, height: 380 } });
const fmBox = await page.evaluate(() => { const b = document.querySelector('.fm-flow').getBoundingClientRect(); return { x: b.x, y: b.y, w: b.width, h: b.height }; });
await page.screenshot({ path: join(OUT, 'parity-social-flow.png'), clip: { x: fmBox.x, y: fmBox.y, width: fmBox.w, height: Math.min(fmBox.h, 420) } });
console.log('WROTE parity-main-lab.png / parity-social-flow.png / parity-metrics-1280.json');
await browser.close();
