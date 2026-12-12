#!/usr/bin/env node
// check-message-item-unify.mjs — 消息条目统一门（2026-11-18 · 作者令「主会话与消息
// 联系人消息条目整套统一」）。
//
// 断言（**源码级**，非渲染几何；渲染几何/行为由 tests/message-item-unify.spec.mjs 覆盖）：
//   M1 基座唯一 —— footer 基座（chatFooter / chatFooterDivider / chatFooterTime 的
//      直接调用）只允许出现在 js/chatItem.js；消费面必须走 chatItem.messageFooter。
//   M2 气泡节点唯一 —— messageBubbleNode 只在 chatItem.js 定义，且 chat.js 与
//      messages.js 都从 chatItem 引入（两面同源）。
//   M3 附件区唯一 —— attachmentArea 只在 chatItem.js 定义；两个消费面
//      （messages.js 的 fm-att-list / popArtifacts.js 的 pop-group）经它构造，
//      源码内不得再有第二处以裸类名拼该容器。
//   M4 叠卡 footer 分态登记 —— popArtifacts.js 的叠卡组件必须登记
//      data-nf-stack-footer="group"（合起 = 属整组）与 "card"（展开 = 每卡独立），
//      且组件的 groupFooterFor / cardFooterFor 两个供给位被声明；
//      两个消费面都必须接上分态（主会话 = buildMediaRowFooterBadge 走 stackGroupFooter；
//      消息面 = buildMediaStackGroup 传 groupFooterFor + cardFooterFor）。
//   M5 四类样式单份 —— 叠卡 footer 基类字面量 `.pop-item-footer` / 整组 footer 类
//      `pop-stack-group-footer` / 时间档类 `duration-badge` 的**新增装配**只能出自
//      chatItem.js（消费面只传 spec）。
//
// 消息行统一批（作者令 2026-12-12，五批一次做完）新增判据：
//   M13 行装配器唯一 —— `messageRow` 只在 js/chat/messageRow.js 定义一次；好友窗
//       （messages.js）与 bot 窗（chat.js live 腿 / persistence.js 重放腿）都必须从
//       `js/chat/messageRow.js` 引入（R1：调用方不能改结构 ⇒ 行结构只许一处拼）。
//       同时钉死「行内七个单点」的归属：气泡/附件区容器/footer 归属/叠卡展开监听
//       都只许在 messageRow.js 出现（消费面零第二份）。
//   M14 文件卡无覆盖位 —— `buildFileCard` 的调用点里带 `trailing` / `onOpen` 的数量
//       必须 = 0（R2：打开是 item 的能力；卡尾恒为「在 Canvas 打开」、下载进行 footer）。

import { readFileSync, existsSync, readdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { auditMessageItemCss } from './lib/message-item-css-audit.mjs';

const ROOT = fileURLToPath(new URL('..', import.meta.url));
const WEB = `${ROOT}src/main/resources/web/js/`;
const read = (rel) => readFileSync(`${WEB}${rel}`, 'utf8');

const errors = [];
const need = (cond, msg) => { if (!cond) errors.push(msg); };

const CHAT_ITEM = 'chatItem.js';
const POP = 'popArtifacts.js';
const MSGS = 'messages.js';
const CHAT = 'chat.js';
const DUR = 'chat/durationBadges.js';
const ROW = 'chat/messageRow.js';
const PERSIST = 'persistence.js';

for (const f of [CHAT_ITEM, POP, MSGS, CHAT, DUR, ROW, PERSIST]) {
  if (!existsSync(`${WEB}${f}`)) errors.push(`M0 缺文件: src/main/resources/web/js/${f}`);
}
if (errors.length) { console.error(errors.join('\n')); process.exit(1); }

const chatItem = read(CHAT_ITEM);
const pop = read(POP);
const msgs = read(MSGS);
const chat = read(CHAT);
const dur = read(DUR);

// ── M1 基座唯一 ────────────────────────────────────────────────────────────
const files = ['chat.js', 'messages.js', 'popArtifacts.js', DUR, 'chatUi.js'];
const baseCall = /chatFooter(?:Divider|Time)?\s*\(/;
for (const f of files) {
  const src = f === 'chatUi.js' ? '' : read(f); // chatUi.js = 定义处，不作消费面
  if (f === CHAT_ITEM) continue;
  need(!baseCall.test(src), `M1 footer 基座直调出现在 js/${f}（应只走 chatItem.messageFooter）`);
}
need(/export function messageFooter\s*\(/.test(chatItem), 'M1 chatItem.js 缺 messageFooter 基座导出');
need(/from '\.\.\/chatItem\.js'/.test(dur) && /messageFooter/.test(dur), 'M1 chat/durationBadges.js 未消费 chatItem.messageFooter');
need(/from '\.\/chatItem\.js'/.test(msgs) && /messageFooter/.test(msgs), 'M1 messages.js 未消费 chatItem.messageFooter');

// ── M2 气泡节点唯一（消息行统一批后：装配点 = messageRow 单点）────────────────
need(/export function messageBubbleNode\s*\(/.test(chatItem), 'M2 chatItem.js 缺 messageBubbleNode');
{
  const rowSrc = read(ROW);
  need(/messageBubbleNode/.test(rowSrc), 'M2 js/chat/messageRow.js 未消费 chatItem.messageBubbleNode（气泡节点未同源）');
  // 消费面（两窗）不得再自己造气泡节点：只许经 messageRow。
  for (const f of [CHAT, MSGS, PERSIST]) {
    need(!/messageBubbleNode\s*\(/.test(read(f)) || /\bmessageRow\b/.test(read(f)),
      `M2 js/${f} 直接构造气泡节点却未经 messageRow`);
  }
}

// ── M3 附件区唯一（容器名 = 行词表；装配点 = messageRow 单点）──────────────────
need(/export function attachmentArea\s*\(/.test(chatItem), 'M3 chatItem.js 缺 attachmentArea');
{
  const rowSrc = read(ROW);
  need(/attachmentArea\s*\(\s*V\.attArea\s*\)/.test(rowSrc), 'M3 messageRow.js 未经 attachmentArea(V.attArea) 构造附件区');
  need(/'fm-att-list'/.test(rowSrc) && /'pop-group'/.test(rowSrc),
    'M3 messageRow.js 词表缺 fm-att-list / pop-group 两个容器名（两窗附件区词表单源）');
}
// 裸拼容器（第二处样式源）：
need(!/el\(\s*'div'\s*,\s*'fm-att-list'\s*\)/.test(msgs), 'M3 messages.js 仍有裸 fm-att-list 构造（第二处）');
need(!/className\s*=\s*'pop-group'/.test(pop), 'M3 popArtifacts.js 仍有裸 pop-group 构造（第二处）');
need(!/attachmentArea\(/.test(msgs), 'M3 messages.js 仍自行构造附件区（应只由 messageRow 建）');

// ── M4 叠卡 footer 分态登记 ────────────────────────────────────────────────
need(/nfStackFooter\s*=\s*'group'/.test(chatItem) && /nfStackFooter\s*=\s*'card'/.test(chatItem), 'M4 chatItem.js 叠卡 footer 基座未登记 group/card 两态');
need(/cardFooterFor/.test(pop), 'M4 popArtifacts.js 叠卡组件缺 cardFooterFor 供给位（展开态每卡 footer 的下载键）');
// 合起态整组 footer：两消费面都必须接 NF_POP_EXPANDED 分态 + 用共享基座装配。
// 叠卡展开态监听的**装配单点** = messageRow（消息面不再各挂一枚 —— 第二份分态判断即缺陷源）。
need(/NF_POP_EXPANDED/.test(read(ROW)), 'M4 messageRow.js 未接 NF_POP_EXPANDED 整组 footer 分态监听（单点失效）');
need(/stackGroupFooter/.test(pop), 'M4 popArtifacts.js 叠卡组件未用 chatItem.stackGroupFooter 装配整组 footer');
need(/nfStackGroupFooter/.test(msgs) || /groupFooter:/.test(read(pop)),
  'M4 消息面整组 footer 未交行装配器（nfStackGroupFooter 交接位缺失）');

// ── M5 四类样式单份 ────────────────────────────────────────────────────────
need(/export function stackGroupFooter\s*\(/.test(chatItem), 'M5 chatItem.js 缺 stackGroupFooter');
need(/export function stackCardFooter\s*\(/.test(chatItem), 'M5 chatItem.js 缺 stackCardFooter');
// 消费面不得再手拼这两类 footer 节点：
need(!/className\s*=\s*'[^']*pop-item-footer/.test(pop), 'M5 popArtifacts.js 手拼 .pop-item-footer（应走 stackCardFooter）');
need(!/className\s*=\s*'[^']*pop-stack-group-footer/.test(pop), 'M5 popArtifacts.js 手拼 .pop-stack-group-footer（应走 stackGroupFooter）');

// ── M6–M11 CSS 单定义（2026-11-18 复核**重写**：归一化 CSS AST 全声明审计）────
// 判定核心 = scripts/lib/message-item-css-audit.mjs（纯函数，可喂合成样本 ⇒ 盲区
// 反证见 scripts/tests/message-item-css-audit.test.mjs：每条盲区都有「造出来能红」
// 的真实源码样本，证明闸**会红**而不只是会绿）。判据（a）基座第二份/（a2）两侧面
// 共享几何单一定义块/（b）变体属性白名单/（c）降级块不参战，主语解析纪律
// （深度感知切分 + 整 token 命中 + `:is()` 主语展开）全文见该模块头注。
const CSS_ROOT = `${ROOT}src/main/resources/web/css/`;
const cssEntries = readdirSync(CSS_ROOT).filter(f => f.endsWith('.css'))
  .map(f => ({ file: f, text: readFileSync(`${CSS_ROOT}${f}`, 'utf8') }));
for (const e of auditMessageItemCss(cssEntries)) need(false, `M6–M11(AST) ${e}`);

// ── M12 上下文占位文案单源（composer 统一批 2026-11-18）────────────────────
// 判据：`composerPlaceholder` 只许在 js/input/composer.js 定义一次；两个消费面
// （主会话 js/input.js、消息面 js/messages/fmComposer.js）都必须经它取文案，
// 且两面都不得再持有「直接写 input.placeholder = t(...)」的分支副本。
const JS_ROOT = `${ROOT}src/main/resources/web/js/`;
/** @param {string} dir @param {string[]} acc */
function walkJs(dir, acc = []) {
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = `${dir}${e.name}`;
    if (e.isDirectory()) walkJs(`${p}/`, acc);
    else if (e.name.endsWith('.js')) acc.push(p.slice(JS_ROOT.length));
  }
  return acc;
}
const jsFiles = walkJs(JS_ROOT);
const phDefs = jsFiles.filter(f => /export function composerPlaceholder\s*\(/.test(readFileSync(`${JS_ROOT}${f}`, 'utf8')));
need(phDefs.length === 1 && phDefs[0] === 'input/composer.js',
  `M12 composerPlaceholder 定义 ${phDefs.length} 处（应只在 js/input/composer.js 一处）：${phDefs.join(', ')}`);
const composerSrc = read('input/composer.js');
for (const tok of ['input.ph.drag', 'input.ph.listening', 'input.refOnlyHint', 'input.ph.attachments']) {
  need(composerSrc.includes(tok), `M12 input/composer.js 的 composerPlaceholder 缺 ${tok} 分支（判据未收全）`);
}
const inputSrc = read('input.js');
need(/composerPlaceholder\s*\(/.test(inputSrc), 'M12 js/input.js 未经 composerPlaceholder 取文案');
need(!/input\.placeholder\s*=\s*t\(/.test(inputSrc), 'M12 js/input.js 仍有直写 input.placeholder = t(...)（第二份判据）');
const fmSrc = read('messages/fmComposer.js');
need(/composerPlaceholder\s*\(/.test(fmSrc), 'M12 js/messages/fmComposer.js 未经 composerPlaceholder 取文案');
need(/'messages\.inputPlaceholder'/.test(fmSrc), 'M12 js/messages/fmComposer.js 未声明自己的 baseToken');
need(!/input\.placeholder\s*=\s*t\(/.test(fmSrc), 'M12 js/messages/fmComposer.js 仍有直写 input.placeholder = t(...)（第二份判据）');
need(/input\.placeholder = opts\.placeholder/.test(read('chatUi.js')), 'M12 js/chatUi.js 工厂未从调用方接收 placeholder（注入面应单点）');

// ── M13 行装配器唯一（消息行统一批 2026-12-12）────────────────────────────────
// ① 定义唯一：`export function messageRow` 只许一处，且必须在 js/chat/messageRow.js。
{
  const defs = jsFiles.filter(f => /export function messageRow\s*\(/.test(readFileSync(`${JS_ROOT}${f}`, 'utf8')));
  need(defs.length === 1 && defs[0] === ROW,
    `M13 messageRow 定义 ${defs.length} 处（应只在 js/${ROW} 一处）：${defs.join(', ')}`);
}
// ② 两窗同源：好友窗（messages.js）与 bot 窗（chat.js live 腿 + persistence.js 重放腿）
//    都必须从 js/chat/messageRow.js 引入（禁任一窗自拼行壳）。
for (const f of [MSGS, CHAT, PERSIST]) {
  const src = readFileSync(`${JS_ROOT}${f}`, 'utf8');
  need(/from '\.\/chat\/messageRow\.js'/.test(src),
    `M13 js/${f} 未从 js/chat/messageRow.js 引入（两窗行装配未同源）`);
}
// ③ 行内七单点零第二份：气泡类拼装 / footer 归属裁定 / 附件区构造不得在消费面重现。
need(/resolveLineFooterPlan\s*\(/.test(read(ROW)), 'M13 messageRow.js 未消费 chatItem.resolveLineFooterPlan（footer 归属单点缺失）');
for (const f of [MSGS, CHAT, PERSIST]) {
  const src = readFileSync(`${JS_ROOT}${f}`, 'utf8');
  need(!/resolveLineFooterPlan\s*\(/.test(src), `M13 js/${f} 仍有第二份 footer 归属裁定（应只在 messageRow）`);
}

// ── M14 文件卡无覆盖位（R2：打开是 item 的能力）──────────────────────────────
// 判据：所有 buildFileCard(...) 调用点的第二个实参里不得出现 `trailing` / `onOpen`。
{
  const offenders = [];
  for (const f of jsFiles) {
    const src = readFileSync(`${JS_ROOT}${f}`, 'utf8');
    const re = /buildFileCard\s*\(/g;
    let m;
    while ((m = re.exec(src))) {
      // 取到该调用右括号为止（括号配平；字符串内的括号不参与判据 —— 本仓调用点均为字面量）。
      let depth = 0;
      let i = m.index + m[0].length - 1;
      for (; i < src.length; i++) {
        if (src[i] === '(') depth++;
        else if (src[i] === ')') { depth--; if (depth === 0) break; }
      }
      const call = src.slice(m.index, i + 1);
      if (/\bonOpen\s*:|\btrailing\s*:/.test(call)) offenders.push(`js/${f}: ${call.slice(0, 60).replace(/\s+/g, ' ')}…`);
    }
  }
  need(offenders.length === 0,
    `M14 buildFileCard 仍被 trailing/onOpen 覆盖 ${offenders.length} 处（应=0）：${offenders.join(' | ')}`);
  // 卡尾恒为「在 Canvas 打开」：默认圆键与 item.open 能力必须在本文件内。
  // 判据收窄到 `buildFileCard` **函数体切片** —— 同文件其它构造函数（buildMediaFlat /
  // buildMediaStack 等）仍合法吃 `opts.onOpen`，整文件判会假红。
  const popSrc = read(POP);
  const fcStart = popSrc.search(/function buildFileCard\s*\(/);
  need(fcStart >= 0, 'M14 popArtifacts 缺 function buildFileCard');
  let fcEnd = popSrc.length;
  let braceDepth = 0;
  let braceSeen = false;
  for (let i = fcStart; i < popSrc.length; i++) {
    if (popSrc[i] === '{') { braceDepth++; braceSeen = true; }
    else if (popSrc[i] === '}') { braceDepth--; if (braceSeen && braceDepth === 0) { fcEnd = i + 1; break; } }
  }
  const fcBody = popSrc.slice(fcStart, fcEnd);
  need(/item\.open/.test(fcBody), 'M14 buildFileCard 未读 item.open（R2：打开是 item 的能力）');
  need(!/\bopts\.trailing\b|'trailing'\s+in\s+opts/.test(fcBody), 'M14 buildFileCard 仍保留 trailing 覆盖位');
  need(!/'onOpen'\s+in\s+opts|\bopts\.onOpen\b/.test(fcBody), 'M14 buildFileCard 仍保留 onOpen 覆盖位');
}

if (errors.length) {
  console.error(`check-message-item-unify FAILED (${errors.length}):`);
  errors.forEach(e => console.error('  ✗ ' + e));
  process.exit(1);
}
console.log('check-message-item-unify OK (M1–M5 JS 四类单份 + M6–M11 CSS 单定义 + M12 上下文占位文案单源 + M13 消息行装配器唯一/两窗同源 + M14 文件卡无覆盖位：气泡/附件区/叠卡与通用 footer/行装配/打开能力单源)');
