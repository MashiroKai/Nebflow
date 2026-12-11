// chat/messageRow.js — 消息行**唯一装配器**（作者令 2026-12-12：好友窗 / bot 窗消息行
// 统一为同一组件；五批一次做完）。
//
// Why this module exists: 到本批之前两个面各持一份「消息行」装配代码 ——
//   · 好友/群/设备三面 = js/messages.js::bubbleEl（行壳 + 头像槽 + 发送者名 + 引用块 +
//     气泡 + 附件组 + footer 归属裁定 + 叠卡分态监听，全在一处手写）；
//   · bot 窗 = js/chat.js::renderUserBubble / appendAiText / appendAgentText（行壳与气泡
//     各自 createElement、footer 各自拼）与 js/persistence.js::buildHistoryRow（历史重放
//     腿再写一遍同形结构）。
// 两份实现已经漂移过（叠卡整组 footer 在消息面无出口、重放腿与 live 腿形状不同步），
// 所以本批把「行」的装配收口到这里**一处**，两个窗口只许提供**数据**。
//
// 🔴 三条铁律（作者令，验收硬判据）：
//   R1 调用方不能改结构 —— `trailing` / `onOpen` / 容器类名 / 行壳类名等覆盖位一概不在
//      本 API 上；窗口差异只由 `variant` 词表（行壳/气泡/引用摆放/附件容器名）与数据决定。
//   R2「打开」是 item 的能力 —— bot 窗 `item.open = openPopArtifact(path)`、好友窗
//      `item.open = previewAttachmentOf(...)`；卡组件按 `item.open` 走，不知道区别
//      （见 popArtifacts.buildFileCard）。
//   R3 范围只限消息行 —— 用户文本行 / bot 文本行 / agent 行 / 图片·文件交付行。工具卡、
//      思考行、系统提示行**不迁**。
//
// 行内**只保留一份**的七个单点（本模块 = 唯一家）：
//   ① 行壳（class / dataset 词汇表按 variant）② 作者槽（好友/成员头像+名 / 代发 bot 身份牌）
//   ③ 引用块（bot 窗 = 气泡上方复合盒；好友窗 = 泡内首子节点）④ 气泡（chatItem.messageBubbleNode）
//   ⑤ 附件区（chatItem.attachmentArea，容器名由 variant 词表给）⑥ footer 归属裁定
//   （chatItem.resolveLineFooterPlan + 组 footer 合流）⑦ 叠卡展开态监听（NF_POP_EXPANDED 单点）。
//
// 依赖方向（防环，硬约束）：本模块只 import chatItem / chatUi / bubbleSide /
// components/botIdentityPill / events —— **绝不** import popArtifacts（popArtifacts 反向上
// 消费本模块，见 buildUserMediaRow）与 messages.js（庞大且会回指）。附件卡的**内容**由
// 调用方给节点（卡组件在 popArtifacts / messages.js），本模块只管容器、顺序与 footer 归属。

import { messageBubbleNode, attachmentArea, messageFooter, resolveLineFooterPlan } from '../chatItem.js';
import { mainBubbleClass, fmBubbleRowClass } from '../chatUi.js';
import { bubbleClass, bubbleSideOfOutgoing } from '../bubbleSide.js';
import { createBotIdentityPill } from '../components/botIdentityPill.js';
import { EVENTS } from '../events.js';

// ── 词表（variant ⇒ 窗口词汇；**只换词不换结构**）─────────────────────────────
// 结构（子节点种类、顺序、footer 归属算法）全 variant 相同；差异仅下列类名/容器名与
// 「引用块放泡内还是泡上方」这类由既有视觉契约决定的摆放位。
const VOCAB = {
  /** bot 窗（主会话对话面）：气泡 = 主会话气泡族；附件容器 = .pop-group。 */
  bot: {
    rowClass: () => '',
    bubble: (side) => mainBubbleClass(side === 'user' ? 'user' : 'ai'),
    bubbleExtra: () => '',
    dropEmptyBubble: false,
    attArea: 'pop-group',
    quotePlacement: 'above', // 泡外复合盒（.msg-quote-composite）
    footerExtra: '',
    footerTimeClass: '',
    footerDividerClass: '',
    footerTimeFormat: 'day',
    alwaysTime: false,
    attachRowMarker: '',
  },
  /** bot 窗的用户媒体/文件交付行（live 媒体行与可分离卡区的既有宿主类）。 */
  'bot-media': {
    rowClass: () => 'pop-artifact user user-media',
    bubble: () => null, // 卡区就是消息面 —— 本变体无泡
    bubbleExtra: () => '',
    dropEmptyBubble: false,
    attArea: 'pop-group',
    quotePlacement: 'above',
    footerExtra: '',
    footerTimeClass: '',
    footerDividerClass: '',
    footerTimeFormat: 'day',
    alwaysTime: false,
    attachRowMarker: '',
  },
  /** 好友/群/设备三面：行壳 = .row + 既有 .fm-msg 钩子；气泡 = fm 外壳类族。 */
  friend: {
    rowClass: () => 'fm-msg',
    bubble: (side) => fmBubbleRowClass(bubbleClass(side === 'user' ? 'user' : 'peer')),
    bubbleExtra: (side) => bubbleSideOfOutgoing(side === 'user'),
    dropEmptyBubble: true, // 既有形态：无正文且无附件的空泡不上屏
    attArea: 'fm-att-list',
    quotePlacement: 'inside', // 泡内首子节点（好友窗既有形态）
    footerExtra: 'fm-msg-meta',
    footerTimeClass: 'fm-msg-time',
    footerDividerClass: 'fm-msg-divider',
    footerTimeFormat: 'clock',
    alwaysTime: true,
    attachRowMarker: 'fm-msg-atts',
  },
};

/** 词表对外只读导出：验收（tests/message-row-unify.spec.mjs）从**生产词表**派生
 *  「窗口词汇」白名单，禁在测试里手抄一遍类名。运行期无消费者。 */
export const ROW_VOCAB = VOCAB;

function el(tag, cls, text) {  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text !== undefined) n.textContent = text;
  return n;
}

function normalizeSide(side) {
  return side === 'user' ? 'user' : 'ai';
}

function vocabOf(spec) {
  const key = spec && spec.variant && VOCAB[spec.variant] ? spec.variant : 'bot';
  return { key, v: VOCAB[key] };
}

/** 附件项归一：调用方传**卡节点**（或 `{el: 节点}`）—— 本模块不构造卡内容（R2：卡组件
 *  按 `item.open` 自行决定打开动作，行不知道区别）。 */
function nodeOf(item) {
  if (!item) return null;
  if (item.nodeType === 1) return item;
  if (item.el && item.el.nodeType === 1) return item.el;
  if (item.node && item.node.nodeType === 1) return item.node;
  return null;
}

/**
 * 作者槽节点（单点）。
 *   · `null` ⇒ 无槽（bot 窗普通行）；
 *   · 节点 ⇒ 原样入槽（好友/群面既有头像节点，见 messages.buildInboundMessageAvatar）；
 *   · `{ bot: { id, name } }` / `{ botId, fallbackName }` ⇒ **全站唯一** bot 身份牌
 *     （createBotIdentityPill：实时从 bot store 解析头像与名字，禁另造胶囊）；
 *   · `{ avatar: 节点, name, senderId }` ⇒ 头像 + 发送者名（群窗既有双件形态）。
 * @returns {Node[]} 直接挂在行上的节点序列（不新增包裹层 —— 既有几何契约按直接子节点）。
 */
function authorNodes(author) {
  if (!author) return [];
  if (author.nodeType === 1) return [author];
  const botSrc = author.bot && (author.bot.id || author.bot.botId) ? author.bot : null;
  if (botSrc || author.botId) {
    const id = (botSrc && (botSrc.id || botSrc.botId)) || author.botId || '';
    const name = (botSrc && botSrc.name) || author.fallbackName || '';
    return [createBotIdentityPill({
      botId: id,
      fallbackName: name,
      className: author.className || 'fm-msg-bot-author',
      size: author.size || 18,
      titlePrefix: author.titlePrefix || '',
    })];
  }
  const out = [];
  if (author.avatar && author.avatar.nodeType === 1) out.push(author.avatar);
  if (author.name) {
    const n = el('div', 'fm-msg-sender', String(author.name));
    if (author.senderId) n.dataset.senderId = String(author.senderId);
    out.push(n);
  }
  return out;
}

/** 文本节点归一：`{ html }` 走 innerHTML（调用方已渲染且无需挂事件）、`{ node }` 原样
 *  追加（需要事件绑定的腿，如好友窗 markdown 外链闸与引用芯片）。 */
function textNodeOf(text) {
  if (!text) return null;
  if (text.node && text.node.nodeType === 1) return text.node;
  if (text.html != null && text.html !== '') {
    const n = el('div', 'fm-msg-text');
    n.innerHTML = String(text.html);
    return n;
  }
  return null;
}

function quoteNodesOf(quote) {
  if (!Array.isArray(quote)) return [];
  return quote.filter((q) => q && q.nodeType === 1);
}

/** 附件区自带的整组 footer（叠卡合起态）：卡组件把节点交给宿主挂在卡区或叠卡区上。 */
function groupFooterOf(attArea) {
  if (!attArea) return null;
  const direct = /** @type {any} */ (attArea).nfStackGroupFooter || null;
  if (direct) return direct;
  for (const child of attArea.children) {
    const g = /** @type {any} */ (child).nfStackGroupFooter;
    if (g) return g;
  }
  return null;
}

// ── ⑥ footer 归属裁定 + ⑦ 叠卡展开态监听（单点）─────────────────────────────
/**
 * 把 footer 落到行上 —— **每个可见行恰好一枚 footer**（作者令 chatmeta 批 2026-12-01）：
 *   · 附件区自带整组 footer（叠卡合起态）⇒ 组 footer 即该行唯一 footer，时间/动作并入；
 *   · 无可见内容 ⇒ 零 footer（禁孤儿）；
 *   · 其余 ⇒ meta 是该行唯一 footer。
 * 叠卡展开态的分态驱动（NF_POP_EXPANDED）在此**单点**挂载：展开 ⇒ 组 footer 退场（每卡
 * 自己的 footer 承担），合起 ⇒ 复位。调用方只听不另判。
 * @param {HTMLElement} row @param {HTMLElement|null} attArea
 * @param {HTMLElement|null} meta 已装配好的 meta footer
 * @param {{bubbleVisible: boolean}} state
 * @returns {{footer: HTMLElement|null, plan: object}}
 */
function applyFooterAttribution(row, attArea, meta, state) {
  const gf = groupFooterOf(attArea);
  const plan = resolveLineFooterPlan({
    bubbleVisible: !!state.bubbleVisible,
    hasAttGroup: !!attArea,
    attGroupChildren: attArea ? attArea.childElementCount : 0,
    hasGroupFooter: !!gf,
  });
  let footer = null;
  if (gf && plan.appendGroupFooter) {
    row.appendChild(gf);
    attArea.addEventListener(EVENTS.NF_POP_EXPANDED, (e) => {
      const d = /** @type {CustomEvent} */ (e).detail;
      gf.style.display = d && d.expanded ? 'none' : '';
    });
    if (plan.mergeMetaIntoGroupFooter && meta) {
      const timeEl = meta.querySelector('.duration-badge-time');
      if (timeEl && !gf.querySelector('.duration-badge-time')) gf.appendChild(timeEl);
      const acts = meta.querySelector('[data-nf-row-actions]');
      if (acts) {
        gf.appendChild(el('span', 'duration-badge-divider fm-msg-divider'));
        gf.appendChild(acts);
      }
      // meta 本体退场（组 footer 已是唯一 footer）；未并入的散件不留孤儿。
    }
    footer = gf;
  } else if (plan.appendMeta && meta) {
    row.appendChild(meta);
    footer = meta;
  }
  return { footer, plan };
}

/** footer 字段装配（chatItem.messageFooter = 唯一基座；字段/排列由词表与 spec 给）。 */
function buildMeta(variantKey, V, spec, f) {
  if (!f) return null;
  if (f.actions) f.actions.dataset.nfRowActions = '1';
  return messageFooter({
    extraClass: V.footerExtra,
    dividerClass: V.footerDividerClass,
    timeClass: V.footerTimeClass,
    badges: f.badges,
    duration: f.duration,
    timestamp: spec && spec.ts ? spec.ts : undefined,
    timeText: f.timeText,
    timeFormat: f.timeFormat || V.footerTimeFormat,
    alwaysTime: f.alwaysTime === undefined ? V.alwaysTime : f.alwaysTime,
    copyText: f.copyText,
    actions: f.actions || null,
    bindToggle: f.bindToggle,
  });
}

/**
 * 消息行装配器（**两窗唯一**）。
 *
 * @param {{
 *   id?: string|number,                       // 消息 id（bot 窗落 data-msg-id，好友窗落 data-message-id）
 *   ts?: number,                              // 时间戳（footer 时间档 + data-ts 锚）
 *   side: 'user'|'ai',                        // 方向（user = 本机所发）
 *   variant?: 'bot'|'bot-media'|'friend',     // 词表选择（窗口词汇，不是结构覆盖位）
 *   author?: null|Node|{bot?:{id?:string,name?:string},botId?:string,fallbackName?:string,
 *                        avatar?:Node,name?:string,senderId?:string,className?:string,size?:number},
 *   quote?: Node[],                           // 引用块节点（按序；摆放位由 variant 词表定）
 *   text?: {html?:string}|{node?:Node}|null,  // 气泡正文（null ⇒ 无泡：媒体独占行）
 *   files?: Array<Node|{el:Node}|{node:Node}>,// 附件区卡节点（内容由调用方卡组件产出）
 *   groupFooter?: Node|null,                  // 附件区的**整组 footer**（叠卡合起态；数据）
 *   extra?: Node[],                           // 泡与附件区之间的附加行内容（ref 卡等数据节点）
 *   footer?: null|{                           // footer 字段（装配 = chatItem.messageFooter）
 *     badges?: Array<{className?:string,text:string}>,
 *     actions?: Node|null, copyText?: string,
 *     timeText?: string, timeFormat?: 'clock'|'day', alwaysTime?: boolean,
 *     duration?: {phrase?:string,model?:string},
 *   },
 *   dataset?: Record<string, string>,         // 行 dataset（QA 断言面，纯数据）
 * }} spec
 * @returns {HTMLElement} 行根（气泡节点带 `data-nf-bubble="1"` 供后续流式/重填定位）
 */
export function messageRow(spec = {}) {
  const row = el('div');
  fillRow(row, spec);
  return row;
}

/**
 * 就地重组既有行（**节点身份不换**）：keyedDiff 复用腿在附件签名变化后必须重算 footer
 * 归属（否则该行会带着上一个形态的 footer 决定 —— 缺 footer / 多了整组 footer）。
 * @param {HTMLElement} row @param {object} spec 同 messageRow
 * @returns {HTMLElement}
 */
export function recomposeRow(row, spec = {}) {
  if (!row) return row;
  row.replaceChildren();
  fillRow(row, spec);
  return row;
}

/** 行装配实现（messageRow / recomposeRow 唯一共用体）。 */
function fillRow(row, spec) {
  const side = normalizeSide(spec && spec.side);
  const { key: variantKey, v: V } = vocabOf(spec);
  const out = side === 'user';

  // ① 行壳（.row 词表 + variant 既有钩子类；旧 .fm-msg* 保留为 QA/dataset 钩子）
  // 方向类词表：bot 窗 = `user`/`ai`（既有 .row.user/.row.ai 左右档）；好友三面 =
  // `out`/`in`（既有 .fm-msg.out/.fm-msg.in 档，批4 并入 .row 词表）。
  const extraRow = V.rowClass(side);
  const dirClass = variantKey === 'friend' ? (out ? 'out' : 'in') : (out ? 'user' : 'ai');
  row.className = [...new Set(['row', dirClass, ...String(extraRow || '').split(/\s+/)]
    .filter(Boolean))].join(' ');
  if (spec && spec.id !== undefined && spec.id !== null && spec.id !== '') {
    if (variantKey === 'friend') row.dataset.messageId = String(spec.id);
    else row.dataset.msgId = String(spec.id);
  }
  if (spec && spec.dataset) {
    for (const [k, val] of Object.entries(spec.dataset)) {
      if (val !== undefined && val !== null) row.dataset[k] = String(val);
    }
  }

  // ② 作者槽（行首；好友/群 = 头像+名，代发 = 唯一 bot 身份牌）
  const authors = authorNodes(spec && spec.author);
  for (const a of authors) row.appendChild(a);
  if (variantKey === 'friend' && spec && spec.author && spec.author.avatar) row.classList.add('fm-msg-has-avatar');
  if (spec && spec.author && (spec.author.bot || spec.author.botId)) row.classList.add('agent-row');

  // ④ 气泡 + ③ 引用块（摆放位由词表定）
  const bubbleCls = V.bubble(side);
  let bubble = null;
  if (bubbleCls) {
    bubble = messageBubbleNode(bubbleCls);
    bubble.dataset.nfBubble = '1';
    const bs = V.bubbleExtra(side);
    if (bs) bubble.dataset.bubbleSide = bs;
    const quotes = quoteNodesOf(spec && spec.quote);
    const textNode = textNodeOf(spec && spec.text);
    if (V.quotePlacement === 'above') {
      if (quotes.length && textNode) {
        const composite = el('div', 'msg-quote-composite');
        row.appendChild(composite);
        quotes.forEach((q) => composite.appendChild(q));
      } else {
        quotes.forEach((q) => row.appendChild(q));
      }
    } else {
      quotes.forEach((q) => bubble.appendChild(q));
    }
    if (textNode) bubble.appendChild(textNode);
  }

  // ⑤ 附件区（容器名 = 词表；卡内容 = 调用方节点）
  const cards = (Array.isArray(spec && spec.files) ? spec.files : []).map(nodeOf).filter(Boolean);
  const extras = (Array.isArray(spec && spec.extra) ? spec.extra : []).filter((n) => n && n.nodeType === 1);
  if (extras.length) extras.forEach((n) => row.appendChild(n));
  let attArea = null;
  if (cards.length) {
    attArea = attachmentArea(V.attArea);
    cards.forEach((c) => attArea.appendChild(c));
    // 整组 footer（叠卡合起态）= 卡组件交接的节点：挂到卡区上供归属裁定读取（单点）。
    if (spec && spec.groupFooter) /** @type {any} */ (attArea).nfStackGroupFooter = spec.groupFooter;
  }

  const bubbleVisible = bubble ? (bubble.childElementCount > 0 || !attArea) : false;
  if (bubble && (bubble.childElementCount > 0 || !V.dropEmptyBubble)) row.appendChild(bubble);
  if (attArea) {
    row.appendChild(attArea);
    if (V.attachRowMarker) row.classList.add(V.attachRowMarker);
  }

  // ⑥+⑦ footer 归属与叠卡分态
  const meta = buildMeta(variantKey, V, spec || {}, (spec && spec.footer) || null);
  if (meta || attArea) applyFooterAttribution(row, attArea, meta, { bubbleVisible });
  return row;
}

/**
 * 给既有行补/换 footer（流式行终态收口的唯一入口：bot 窗 appendAiText → finishAi、
 * 好友窗 keyedDiff 复用腿的 footer 重算）。与 messageRow 是**同一份** footer 归属实现。
 * @param {HTMLElement} row
 * @param {object} spec 同 messageRow（只用 ts / footer / variant）
 * @returns {HTMLElement|null} 落位后的 footer（零 footer 时为 null）
 */
export function applyRowFooter(row, spec = {}) {
  if (!row) return null;
  row.querySelectorAll(':scope > .duration-badge').forEach((n) => n.remove());
  const { v: V } = vocabOf(spec);
  const f = spec.footer || null;
  if (!f) return null;
  const meta = buildMeta('', V, spec, f);
  const attArea = /** @type {HTMLElement|null} */ (row.querySelector(':scope > [data-nf-attach-area]'));
  const bubble = /** @type {HTMLElement|null} */ (row.querySelector(':scope > [data-nf-bubble]'));
  const res = applyFooterAttribution(row, attArea, meta, {
    bubbleVisible: bubble ? bubble.childElementCount > 0 : true,
  });
  return res.footer;
}

/** 行内气泡节点（流式/重填腿定位用；禁调用方自拼选择器）。 */
export function bubbleOfRow(row) {
  return row ? /** @type {HTMLElement|null} */ (row.querySelector(':scope > [data-nf-bubble]')) : null;
}
