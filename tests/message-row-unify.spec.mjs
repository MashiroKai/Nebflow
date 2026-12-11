// tests/message-row-unify.spec.mjs — 消息行统一批（作者令 2026-12-12）**行装配器同源**
// 与**两窗结构一致**的断言验收。
//
// 作者令（五批）判据里与本文件对应的三条：
//   · 好友窗 / bot 窗的消息行必须由**同一装配器**产出，调用方只提供数据；
//   · 行 DOM「除方向类与 author 槽外完全一致」；
//   · 代发消息行首 = `@bot` 头像 + 名字身份牌（复用 components/botIdentityPill.js）；
//     `senderBot` 键缺席 ⇒ **降级**为通用「Agent 代发」徽章（旧行为逐字保留）。
//
// 🔴 驱动面：真 web 树（真 index.html / 真模块图 / 真 CSS）+ WS 帧桩（tests/_chat-face-harness.mjs）
//   ⇒ 两个窗口的**真生产渲染器**（`js/chat.js` 的 renderUserBubble、`js/messages.js` 的
//   bubbleEl）与装配器本身（`js/chat/messageRow.js`）都在真浏览器里执行，断言面 = 真实
//   DOM，不手抄、不肉眼。零宿主实例依赖（不碰 :6138 / :8080 / :8097）。
//
// 判据（二值；任一 FAIL 退出码 1）：
//   P1 同夹具两窗结构一致 —— 同一份 spec 经 bot 窗词表与好友窗词表各装配一次，
//      去掉 author 槽、方向类与**登记在 ROW_VOCAB 里的窗口词汇**后，DOM 逐节点相等
//      （tag / 子序 / dataset / 文本）。窗口词汇不是手抄白名单：直接由生产词表
//      `ROW_VOCAB[variant]` 派生 ⇒ 词表改一处，断言自动跟着改。
//   P2 行级差异只有方向类 —— 两行根元素的类集合差 = {out/in} 或 {user/ai} 之一。
//   P3 author 槽是唯一结构差异 —— 好友窗代发行行首有身份牌，bot 窗无；移除后 P1 成立。
//   P4 附件夹具两窗同形 —— 都产出 `data-nf-attach-area="1"` 卡区、同卡数、恰好一枚 footer。
//   P5 引用摆放位是**登记差异** —— bot 窗 = 泡上方复合盒，好友窗 = 泡内首子节点；
//      两行内都恰好一个引用节点（摆放位属既有视觉契约，不是隐藏的第二份实现）。
//   P6 复用腿重组不丢 footer（批2 截图③ 真实根因钉）—— 附件行经 recomposeRow 变纯文本后
//      仍恰好一枚 footer；重跑一次仍为一枚（禁叠加）。
//   P7 `senderBot` 在场 ⇒ 行首 bot 身份牌（真 createBotIdentityPill），footer **无**通用徽章。
//   P8 `senderBot` 缺席 + agent 代发 ⇒ 无身份牌，footer **有**通用「Agent 代发」徽章（降级）。
//   P9 非代发普通行 ⇒ 无身份牌、无 agent 徽章（禁泛化）。
//
// Run: node tests/message-row-unify.spec.mjs            （退出码 0 = 全绿）
//      node tests/message-row-unify.spec.mjs --json     （机器可读读数）

import { chromium } from 'playwright';
import { bootChat } from './_chat-face-harness.mjs';

const JSON_OUT = process.argv.includes('--json');
let checks = 0;
let failures = 0;
const rows = [];
const ok = (name, cond, extra = '') => {
  checks++;
  if (!cond) failures++;
  rows.push({ name, pass: !!cond, extra });
  if (!JSON_OUT) console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
};

/** 窗口词汇登记（由生产词表派生，禁手抄）。 */
function vocabTokens(VOCAB, variant, side) {
  const t = (s) => String(s || '').split(/\s+/).filter(Boolean);
  const v = VOCAB[variant];
  const set = new Set();
  for (const s of [v.rowClass(side), v.bubble(side), v.bubbleExtra ? v.bubbleExtra(side) : '']) {
    t(s).forEach((x) => set.add(x));
  }
  if (v.footerExtra) set.add(v.footerExtra);
  if (v.footerTimeClass) set.add(v.footerTimeClass);
  if (v.footerDividerClass) set.add(v.footerDividerClass);
  if (v.attArea) set.add(v.attArea);
  return set;
}

const DIR_TOKENS = new Set(['out', 'in', 'user', 'ai', 'ours', 'theirs', 'peer']);
/** author 槽派生的行级标记（槽本身是允许的唯一结构差异 ⇒ 它的标记一并豁免）。 */
const AUTHOR_TOKENS = new Set(['agent-row']);
/** 允许两窗不同的 dataset 键：
 *  · `messageId` / `msgId` = 既有 QA 钩子（好友窗 / bot 窗各自的 id 键）；
 *  · `bubbleSide` = 词表 `bubbleExtra` 的落点（好友窗气泡归属方档），属窗口词汇不是结构。 */
const DATASET_DIFF = new Set(['messageId', 'msgId', 'bubbleSide']);

/** 规范化 DOM 树：丢窗口词汇/方向类/dataset 差异键，保留 tag/子序/其余类/dataset/文本。 */
function canon(node, drop) {
  const cls = String(node.c || '').split(/\s+/).filter(Boolean)
    .filter((t) => !drop.vocab.has(t) && !DIR_TOKENS.has(t) && !AUTHOR_TOKENS.has(t));
  const ds = Object.keys(node.ds || {}).filter((k) => !DATASET_DIFF.has(k)).sort();
  return {
    t: node.t,
    c: cls.sort(),
    d: ds,
    x: node.x || '',
    k: (node.k || []).map((c) => canon(c, drop)),
  };
}

/** 去掉 author 槽节点（好友窗代发身份牌 / 头像+名）后的树。 */
function stripAuthor(node) {
  const isAuthor = (n) => (n.c || '').split(/\s+/).some((t) => t === 'bot-identity-pill'
    || t === 'fm-msg-bot-author' || t === 'fm-msg-sender' || t === 'fm-msg-avatar'
    || t === 'fm-msg-av');
  return { ...node, k: (node.k || []).filter((c) => !isAuthor(c)).map(stripAuthor) };
}

const b = await chromium.launch();
const page = await b.newPage({ viewport: { width: 1280, height: 800 } });
const pageErrors = [];
page.on('pageerror', (e) => pageErrors.push(String(e)));

try {
  await bootChat(page);

  const data = await page.evaluate(async () => {
    const out = { errors: [] };
    const rowMod = await import('/js/chat/messageRow.js');
    const msg = await import('/js/messages.js');
    const chat = await import('/js/chat.js');
    const VOCAB = rowMod.ROW_VOCAB;

    const dump = (el) => {
      const walk = (n) => ({
        t: n.tagName.toLowerCase(),
        c: typeof n.className === 'string' ? n.className : '',
        ds: { ...(n.dataset || {}) },
        x: n.childElementCount === 0 ? (n.textContent || '').trim().slice(0, 40) : '',
        k: [...n.children].map(walk),
      });
      return walk(el);
    };
    const card = () => {
      const c = document.createElement('div');
      c.className = 'file-card';
      c.textContent = '夹具文件';
      return c;
    };
    const quote = () => {
      const q = document.createElement('div');
      q.className = 'msg-quote-ref';
      q.textContent = '夹具引用';
      return q;
    };
    const actions = () => {
      const a = document.createElement('span');
      a.className = 'fm-msg-actions';
      const btn = document.createElement('button');
      btn.className = 'fm-msg-act msg-copy';
      btn.textContent = 'C';
      a.appendChild(btn);
      return a;
    };
    // 同一份夹具数据：只有「谁发」和「窗口词汇」不同。
    const spec = (variant, author) => ({
      variant,
      id: 'fx-1',
      ts: 1731900000000,
      side: 'user',
      author,
      text: { html: '同一夹具正文' },
      footer: {
        badges: [{ className: 'fm-msg-forwarded-badge', text: 'FWD' }],
        actions: actions(),
        timeText: '12:00',
        timeFormat: 'clock',
        alwaysTime: true,
      },
      dataset: { body: '同一夹具正文', createdAt: '1731900000000' },
    });
    const botAuthor = { bot: { id: 'bot-fx', name: '助手甲' }, className: 'fm-msg-bot-author' };

    out.vocab = {
      bot: [...(function () { const s = new Set(); const v = VOCAB.bot; const add = (x) => String(x || '').split(/\s+/).filter(Boolean).forEach((y) => s.add(y)); add(v.rowClass('user')); add(v.bubble('user')); if (v.footerExtra) s.add(v.footerExtra); if (v.footerTimeClass) s.add(v.footerTimeClass); if (v.footerDividerClass) s.add(v.footerDividerClass); if (v.attArea) s.add(v.attArea); return s; })()],
      friend: [...(function () { const s = new Set(); const v = VOCAB.friend; const add = (x) => String(x || '').split(/\s+/).filter(Boolean).forEach((y) => s.add(y)); add(v.rowClass('user')); add(v.bubble('user')); add(v.bubbleExtra('user')); if (v.footerExtra) s.add(v.footerExtra); if (v.footerTimeClass) s.add(v.footerTimeClass); if (v.footerDividerClass) s.add(v.footerDividerClass); if (v.attArea) s.add(v.attArea); return s; })()],
    };

    // P1/P2/P3 文本夹具
    out.textBot = dump(rowMod.messageRow(spec('bot', null)));
    out.textFriend = dump(rowMod.messageRow(spec('friend', botAuthor)));

    // P4 附件夹具
    const fs = (variant, author) => ({
      ...spec(variant, author),
      text: null,
      files: [card()],
    });
    out.fileBot = dump(rowMod.messageRow(fs('bot', null)));
    out.fileFriend = dump(rowMod.messageRow(fs('friend', botAuthor)));

    // P5 引用夹具（摆放位登记差异）
    out.quoteBot = dump(rowMod.messageRow({ ...spec('bot', null), quote: [quote()] }));
    out.quoteFriend = dump(rowMod.messageRow({ ...spec('friend', botAuthor), quote: [quote()] }));

    // P6 复用腿：附件行 → 纯文本（③ 根因）
    const row = rowMod.messageRow(fs('friend', null));
    rowMod.recomposeRow(row, { ...spec('friend', null), text: { html: '改为纯文本' } });
    const footers1 = row.querySelectorAll(':scope > .duration-badge').length;
    const attLeft1 = row.querySelectorAll(':scope > [data-nf-attach-area]').length;
    rowMod.recomposeRow(row, { ...spec('friend', null), text: { html: '再改一次' } });
    out.recompose = {
      footers1,
      attLeft1,
      footers2: row.querySelectorAll(':scope > .duration-badge').length,
      dump: dump(row),
    };

    // P7/P8/P9 真渲染器（好友窗）：senderBot 两态 + 降级
    const conv = { id: 'c-direct', kind: 'direct', friend: { userId: 'friend-1', name: '好友甲' } };
    const base = { senderId: 'me', ours: true, createdAt: Date.now(), body: '代发正文' };
    const d = (m) => {
      const r = msg.bubbleEl({ ...base, ...m }, conv);
      return {
        rowClass: r.className,
        pillCount: r.querySelectorAll(':scope > .bot-identity-pill').length,
        pillText: (r.querySelector(':scope > .bot-identity-pill') || {}).textContent || '',
        badge: (r.querySelector('.fm-msg-agent-badge') || {}).textContent || '',
        footerCount: r.querySelectorAll(':scope > .duration-badge').length,
        dump: dump(r),
      };
    };
    out.agentWithBot = d({ id: 'a1', origin: 'agent', senderBot: { id: 'bot-fx', name: '助手甲' } });
    out.agentNoBot = d({ id: 'a2', origin: 'agent' });
    out.plain = d({ id: 'a3' });

    // 真渲染器两窗冒烟（同文本）：确认两条腿都在跑装配器（结构口径见 P1）
    const cc = document.getElementById('chat');
    const before = cc.children.length;
    chat.renderUserBubble('同一夹具正文');
    out.botLive = dump(cc.children[before]);
    out.friendLive = dump(msg.bubbleEl({ id: 'live-1', body: '同一夹具正文', senderId: 'me', ours: true, createdAt: Date.now() }, conv));
    return out;
  });

  const V = {
    bot: new Set(data.vocab.bot),
    friend: new Set(data.vocab.friend),
  };
  const allVocab = new Set([...V.bot, ...V.friend]);

  // ── P1 同夹具两窗结构一致（去掉 author 槽）────────────────────────────────
  const cBot = canon(stripAuthor(data.textBot), { vocab: allVocab });
  const cFriend = canon(stripAuthor(data.textFriend), { vocab: allVocab });
  ok('P1 同夹具两窗结构一致（去 author 槽/方向类/窗口词汇后逐节点相等）',
    JSON.stringify(cBot) === JSON.stringify(cFriend),
    JSON.stringify(cBot) === JSON.stringify(cFriend) ? '' : `bot=${JSON.stringify(cBot)} friend=${JSON.stringify(cFriend)}`);

  // ── P2 行级差异只有方向类 ─────────────────────────────────────────────────
  const rowCls = (n) => new Set(String(n.c || '').split(/\s+/).filter(Boolean));
  const bRowCls = rowCls(data.textBot);
  const fRowCls = rowCls(data.textFriend);
  const onlyB = [...bRowCls].filter((t) => !fRowCls.has(t));
  const onlyF = [...fRowCls].filter((t) => !bRowCls.has(t));
  // 允许的行级差异 = 方向类 ∪ 窗口词汇 ∪ author 槽派生标记（agent-row 随身份牌出现）。
  const dirOnly = (arr) => arr.every((t) => DIR_TOKENS.has(t) || allVocab.has(t) || AUTHOR_TOKENS.has(t));
  ok('P2 两窗行根类差 ∈ {方向类} ∪ 窗口词汇', dirOnly(onlyB) && dirOnly(onlyF),
    `bot独有=${onlyB.join(',')} friend独有=${onlyF.join(',')}`);
  ok('P2b 方向类只在各自词表内取值',
    (bRowCls.has('user') || bRowCls.has('ai')) && (fRowCls.has('out') || fRowCls.has('in')),
    `bot=${[...bRowCls].join(',')} friend=${[...fRowCls].join(',')}`);

  // ── P3 author 槽是唯一结构差异 ───────────────────────────────────────────
  ok('P3 好友窗代发行行首 = bot 身份牌；bot 窗普通行无 author 槽',
    data.textFriend.k[0] && /bot-identity-pill/.test(data.textFriend.k[0].c)
      && !data.textBot.k.some((n) => /bot-identity-pill/.test(n.c)),
    `friend首节点=${data.textFriend.k[0] && data.textFriend.k[0].c}`);
  ok('P3b 身份牌是行**直接子节点**且带 botId（槽位由装配器落，不是调用方拼壳）',
    data.textFriend.ds && data.textFriend.k.some((n) => n.ds && n.ds.botId === 'bot-fx'),
    JSON.stringify(data.textFriend.k.filter((n) => n.ds && n.ds.botId).map((n) => n.ds)));

  // ── P4 附件夹具两窗同形 ───────────────────────────────────────────────────
  const areaOf = (n) => n.k.find((c) => c.ds && c.ds.nfAttachArea === '1');
  const footersOf = (n) => n.k.filter((c) => String(c.c).split(/\s+/).includes('duration-badge'));
  const aB = areaOf(data.fileBot);
  const aF = areaOf(data.fileFriend);
  ok('P4 附件夹具：两窗都产出 data-nf-attach-area 卡区，同卡数',
    !!aB && !!aF && aB.k.length === aF.k.length && aB.k.length === 1,
    `botArea=${!!aB} friendArea=${!!aF} cards=${aB ? aB.k.length : '-'}/${aF ? aF.k.length : '-'}`);
  ok('P4b 附件夹具：每行恰好一枚 footer（禁零 footer / 禁双 footer）',
    footersOf(data.fileBot).length === 1 && footersOf(data.fileFriend).length === 1,
    `bot=${footersOf(data.fileBot).length} friend=${footersOf(data.fileFriend).length}`);

  // ── P5 引用摆放位（登记差异，两行各恰好一个引用节点）──────────────────────
  const countQuote = (n) => (JSON.stringify(n).match(/msg-quote-ref/g) || []).length;
  ok('P5 引用节点两窗各恰好一个（摆放位 = 既有视觉契约）',
    countQuote(data.quoteBot) === 1 && countQuote(data.quoteFriend) === 1,
    `bot=${countQuote(data.quoteBot)} friend=${countQuote(data.quoteFriend)}`);
  const bubbleOf = (n) => n.k.find((c) => c.ds && c.ds.nfBubble);
  const hasQuote = (n) => JSON.stringify(n).includes('msg-quote-ref');
  ok('P5b bot 窗引用在泡上方复合盒（.msg-quote-composite），好友窗在泡内',
    data.quoteBot.k.some((c) => String(c.c).includes('msg-quote-composite'))
      && !!bubbleOf(data.quoteFriend) && hasQuote(bubbleOf(data.quoteFriend)),
    `botDirect=${data.quoteBot.k.map((c) => c.c).join('|')} friendBubbleHasQuote=${hasQuote(bubbleOf(data.quoteFriend) || {})}`);

  // ── P6 复用腿重组不丢 footer ─────────────────────────────────────────────
  ok('P6 附件行重组为纯文本后恰一枚 footer（③ 根因钉）', data.recompose.footers1 === 1,
    `footers=${data.recompose.footers1} attLeft=${data.recompose.attLeft1}`);
  ok('P6b 再重组一次仍为一枚（禁叠加/禁孤儿）', data.recompose.footers2 === 1,
    `footers=${data.recompose.footers2}`);
  ok('P6c 重组后卡区已退场（旧形态不残留）', data.recompose.attLeft1 === 0,
    `attLeft=${data.recompose.attLeft1}`);

  // ── P7/P8/P9 senderBot 两态 + 降级 ───────────────────────────────────────
  ok('P7 senderBot 在场 ⇒ 行首 bot 身份牌（真 createBotIdentityPill）',
    data.agentWithBot.pillCount === 1 && data.agentWithBot.pillText.includes('助手甲')
      && /agent-row/.test(data.agentWithBot.rowClass),
    `pill=${data.agentWithBot.pillCount} text=${data.agentWithBot.pillText} row=${data.agentWithBot.rowClass}`);
  ok('P7b senderBot 在场 ⇒ footer 无通用「Agent 代发」徽章（身份由身份牌承担）',
    data.agentWithBot.badge === '', `badge=${JSON.stringify(data.agentWithBot.badge)}`);
  ok('P7c senderBot 在场 ⇒ footer 仍恰一枚', data.agentWithBot.footerCount === 1,
    `footer=${data.agentWithBot.footerCount}`);
  ok('P8 senderBot 缺席 + agent 代发 ⇒ 降级为通用「Agent 代发」徽章',
    data.agentNoBot.pillCount === 0 && data.agentNoBot.badge.length > 0,
    `pill=${data.agentNoBot.pillCount} badge=${JSON.stringify(data.agentNoBot.badge)}`);
  ok('P9 非代发普通行 ⇒ 无身份牌也无 agent 徽章',
    data.plain.pillCount === 0 && data.plain.badge === '',
    `pill=${data.plain.pillCount} badge=${JSON.stringify(data.plain.badge)}`);

  // ── P10 真渲染器两窗冒烟（两条腿都在跑同一装配器）──────────────────────────
  ok('P10 真渲染器：bot 窗 live 行与好友窗行都是 .row 词表行（同源装配）',
    /(^|\s)row(\s|$)/.test(data.botLive.c) && /(^|\s)row(\s|$)/.test(data.friendLive.c),
    `bot=${data.botLive.c} friend=${data.friendLive.c}`);
  ok('P10b 真渲染器：两窗行都恰好一枚 footer', footersOf(data.botLive).length === 1
    && footersOf(data.friendLive).length === 1,
  `bot=${footersOf(data.botLive).length} friend=${footersOf(data.friendLive).length}`);
  ok('页面零 pageerror', pageErrors.length === 0, pageErrors.join(' | '));
} finally {
  await b.close();
}

if (JSON_OUT) console.log(JSON.stringify({ checks, failures, rows }, null, 1));
else console.log(`\n${checks - failures}/${checks} PASS${failures ? ` — ${failures} FAIL` : ''}`);
process.exit(failures ? 1 : 0);
