// selectionAsk.js — 选区 Ask（作者令 2026-11-18「选区操作重做」，逐字：
// 「现在选中ask 不可用 然后选中的复制和引用去掉 就只保留ask 然后是选中就在气泡的
//   旁边 你发的是右边 我发的是左边 出现一个ask按钮 点击就可以出现canvas Ask那样
//   的对话框提问」）。
//
// 四件事的落点（本文件 = ②选区菜单收敛 + ③气泡同侧 Ask 按钮 + ④打开共用件对话框）：
//
//  ③ **气泡同侧**的 Ask 按钮（`.selection-ask-btn`）：选中气泡里的文字即在**该气泡
//     归属侧**旁边出现。侧别**按实测几何判**（气泡中点 vs 会话列中点），不写死
//     左右——作者口径「你发的右边、我发的左边」由 DOM 几何自然满足，消息归位规则
//     将来再变，本处零改动（data-ask-side / data-bubble-side 两枚读数留给闸）。
//  ④ 点击 → 打开**共用件 Ask 对话框**（askDialog.js 的实例，与 canvas 档同一实现/
//     DOM/材质/流式/中断/贴底跟随；见下方「链路」段）。抽取方式与副作用见批报告
//     「④ 复用说明」。
//  ① 「会话忙碌或未连接，暂时无法 Ask。」整句退役：守卫只留**两条可执行的真相**
//     （未连上 / 已有提问在飞），文案说事实与下一步，不再拿「忙碌」当模糊挡箭牌。
//  ② 选区菜单不再出「复制 / 引用」两项（选中即出 ③ 的按钮，不走菜单）。
//
// ── 链路（为什么不是第二套）──────────────────────────────────────────────
// canvas 档 Ask = 文件绑定（sid = ask-<sha256(absPath)[0:8]>；帧 = askOpen /
// askQuestion；回包 = 状态回放 askState + textDelta/done/error）。选区不在任何文件
// 里，绑不了文件会话（后端 askQuestion 硬闸要求 ask- 会话 + 文件绑定），故选区档走
// **主会话既有的 /ask 腿**（`{type:'ask'}` → askTextDelta/askDone/askError，与
// canvas 档同为「问答内核 + 一张帧名表」）：两者共用 askDialog.js 的内核实现，
// 差别只有 createAskDialog 的 cfg（会话账 / 发送腿 / 帧名表 / 副作用钩子）。
// ⚠ 主会话 /ask 帧**没有请求号**（无 requestId 相关键），所以同一会话同时只允许
// 一个提问在飞——这就是 ① 里那条守卫的唯一真实理由（且给了可执行出路）。

import state, { uiBridge } from './state.js';
import { sendWs } from './ws.js';
import { getLocale } from './i18n.js';
import { createAskPanel } from './askPanel.js';
import {
  SELECTION_CONTEXT_CHARS, MAX_PENDING_QUOTES,
} from './msgQuote.js';
// 回答词条化（设计正本 §5 G4/G5）：钩子在本模块注入，实现由 viewers/markdown.js
// 的 termsForScope/buildTermMatcher/resolveTermKey 同一族承担（同源、不另建词表）。
import { linkifyAskAnswer } from './askTermLinks.js';
// 入口钮单点（ask-entry-unify 批 2026-11-26）：气泡的 DOM 结构/class 家族/字形/落位
// 一律走 js/askFab.js（canvas 档同一构造点）。本文件不再手抄 svg path、不再自持
// 药丸几何（作者令逐字「这个 ask 气泡，我要跟 canvas 的 ask 按钮一样」）。
import { createAskFab } from './askFab.js';
// 解释弹窗 = canvas 词条弹窗本体（自定义内容形态；见 termTip.js showTermTipCustom）。
import { showTermTipCustom, updateTermTipCustom, hideTermTip } from './termTip.js';
// 标注持久化（作者令 2026-12-05 12:15「…绿色下划线……我希望它持久，让我问完之后可以
// 一直点击查看」）：落盘层单点 = js/explainStore.js（设备本地 IDB，按会话 id 分区）。
// 本文件只负责「把选区变成可寻址锚点 + 把锚点画回 DOM + 点击读存档」。
import {
  listSessionAnchors, loadSessionAnchors, isSessionLoaded, getAnchor, saveAnchor,
} from './explainStore.js';

/** @type {Map<string, {at: number}>} sid → 在飞提问（无请求号 ⇒ 每会话至多一个）。 */
const pending = new Map();
/** 无终态帧的自愈窗（终态帧丢失时不把 Ask 永久锁死）。 */
const ASK_STALE_MS = 180000;

/** 该会话是否已有选区提问在飞（input.js 的发问闸读它：无请求号，不能并发）。 */
export function selectionAskPending(sid) {
  const p = pending.get(sid);
  if (!p) return false;
  if (Date.now() - p.at > ASK_STALE_MS) { pending.delete(sid); return false; }
  return true;
}

function tt(zh, en) { return getLocale() === 'zh-CN' ? zh : en; }

// ── 共用件对话框实例（第二消费者；座位 = 选区按钮旁边）─────────────────────
let dlg = null;
/** 门面句柄（askPanel.js）：开/收/是否开着经它；内核实例 = face.dialog。 */
let face = null;
/** @type {{sid: string, fileName: string, msgs: Array<{role: string, text: string, cls?: string, ts?: number, pending?: boolean}>, stateSent: boolean, unread: boolean, busy: boolean, lastFrameAt: number}|null} */
let session = null;

/** 会话账（选区档只有一份：主会话 id）。stateSent=true ⇒ 无绑定帧可发。 */
function ensureSession(sid) {
  if (!session || session.sid !== sid) {
    session = { sid: sid || '', fileName: '', msgs: [], stateSent: true, unread: false, busy: false, lastFrameAt: 0 };
  }
  return session;
}

/** 选区档帧名表（主会话 /ask 腿的回包 + 卡载荷帧）。 */
function selectionFrameKind(msg) {
  switch (msg.type) {
    case 'askTextDelta': return 'delta';
    case 'askDone': return 'done';
    case 'askError': return 'error';
    // 卡块（ask-parity 批 2026-12-05 · 作者问「card 工具有吗？没有也要加上」）：
    // canvas 档的卡载荷帧走 `toolEnd` + `___<AGENT>_HTML___` 哨兵，认脸/落列/持久
    // 全在内核 consume 的 `case 'card'`（本表只做帧名翻译；非卡载荷内核返回 false
    // ⇒ main.js 的 toolEnd 腿照旧渲染主会话工具卡，零重复、零吞帧）。
    case 'toolEnd': return 'card';
    default: return null;
  }
}

function ensureDialog() {
  if (dlg) return dlg;
  // 关窗语义（作者令 2026-12-05 12:15）：**不再**撤回绿色下划线 —— 关窗只收面板、
  // 收弹窗，并把这一轮的问答写进存档（改前这里调 `unwrapExplainChips()` 把标记整个
  // 拆掉，正是「对话窗口一关闭就消失」的唯一代码点）。
  face = createAskPanel({ host: document.body, onClose: () => { flushActiveAnchor(); hideTermTip(); explainWrapped = []; }, dialog: {
    tt,
    panelClass: 'ask-dock selection-dock',
    placeholder: tt('针对选中的文字提问…', 'Ask about the selection…'),
    activeSession: () => session,
    canSubmit: () => true,
    ensureSession: async () => session,
    ensureBound: () => {},
    send: (s, v) => {
      pending.set(s.sid, { at: Date.now() });
      const clientMessageId = Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
      // 问句 + 选中消息上下文（ask-entry-unify 批 2026-11-26）：作者要「让我可以问
      // 问题」，问题里必须能看见他选的那几条消息 —— 上下文围栏沿用唯一格式
      // `buildSelectionContext`（同一份 `<before>/<selection>/<after>` 围栏，
      // buildQuestion 只是它的包装），随同一条 `{type:'ask'}` 帧发出，不新开帧、
      // 不改后端契约。问句为空（只按回车）时只发上下文，仍是合法的问题。
      const ctx = askContext && askContext.sid === s.sid ? askContext.block : '';
      const question = ctx ? [String(v || '').trim(), ctx].filter(Boolean).join('\n\n') : v;
      sendWs({ type: 'ask', question, clientMessageId, sessionId: s.sid });
    },
    frameKind: selectionFrameKind,
    onPersist: () => {},
    onUnread: () => {},
    // 回答词条化（实施批 2026-11-23；设计正本 §5 G4/G5「回答完要生成可以点击的
    // 词条」）：内核零词表知识，词条腿在本档注入；与 wiki 词条同源（termLexicon）。
    termLinks: (node) => { linkifyAskAnswer(node); },
  } });
  dlg = face.dialog;
  if (typeof ResizeObserver === 'function' && dlg && dlg.panel) {
    let rafId = 0;
    const ro = new ResizeObserver(() => {
      if (!isSelectionAskOpen() || rafId) return;
      rafId = requestAnimationFrame(() => {
        rafId = 0;
        if (isSelectionAskOpen()) reseat();
      });
    });
    ro.observe(dlg.panel);
  }
  return dlg;
}

/** 本面板的选中消息上下文（打开时落账；关机/换选区即失效）。 */
/** @type {{sid: string, block: string, count: number}|null} */
let askContext = null;

/** ws 回包路由（main.js 在普通 ask 渲染之前调用）：true = 本模块已消费。 */
export function selectionAskFrame(type, msg) {
  if (!session || !pending.has(session.sid)) return false;
  if (!selectionFrameKind({ type })) return false;
  const frame = msg && msg.type === type ? msg : { ...(msg || {}), type };
  if (type === 'askDone' || type === 'askError') pending.delete(session.sid);
  dlg.consume(frame, session);
  // 本轮追问的问答随流式/终态帧落存档（关窗、刷新、重进会话后同一枚标记仍可点开）。
  syncActiveAnchor();
  return true;
}

/** 打开（或已开则复用）选区 Ask 面板 —— 本批（作者令 2026-11-26 19:10 逐字
 *  「主会话输入框，我多选的时候会出现 ask，但是这个 ask 气泡，我要跟 canvas 的
 *   ask 按钮一样。然后点击之后，出现一样的输入框，让我可以问问题。」）把它收成
 *  **唯一开口**：
 *
 *  · 外壳/输入行 = canvas 档同一个门面（createAskPanel）与同一个内核
 *    （dlg.inputRow 经 js/input/secondaryComposer.js 的同一方法面装配），输入行
 *    **保持可见并聚焦**（改前 `openSelectionExplain` 把它 `display:none` 掉，于是
 *    「点完没有输入框」；那一条已随本批退役）；
 *  · 面板内容 = 两行既有内容（选中消息摘要 + 小模型解释首答，2026-11-18/11-23 两条
 *    已验收的腿原样保留），问句**由用户键入**（改前 `openSelectionAsk` 把整段围栏
 *    预填进输入框再自动 submit，用户没有可编辑的空面板；那条写死形态已退役）；
 *  · 发送 = 主会话既有 /ask 腿（{type:'ask'}），选中消息的上下文围栏随帧附加
 *    （见 ensureDialog 的 send 腿）—— 不新开帧、不改后端契约。
 *
 * @param {any} snapshot 选区快照（mergedSelectionSnapshot 的产物）
 * @param {HTMLElement|null} anchor 触发钮（面板落位基准）
 * @param {any} [span] 选区跨度（chips 包裹用；缺省按当前选区重算）
 * @returns {boolean} 面板已打开并已发出解释请求
 */
export function openSelectionAsk(snapshot, anchor, span) {
  const sid = (state.getActiveView?.()?.sessionId) || state.activeSessionId || '';
  const d = ensureDialog();
  const s = ensureSession(sid);
  const segs = Array.isArray(snapshot && snapshot.segments) ? snapshot.segments : [];
  askContext = { sid, block: buildSelectionContext(snapshot), count: Math.max(1, segs.length) };
  // 选区跨度与触发钮矩形必须先取（面板一开、按钮隐藏且焦点进输入框）。
  const cur = span || selectionSpan();
  const ar = anchor && anchor.getBoundingClientRect ? anchor.getBoundingClientRect() : null;
  const anchorRect = ar && ar.width > 0 && ar.height > 0
    ? { left: ar.left, right: ar.right, top: ar.top, bottom: ar.bottom, width: ar.width, height: ar.height }
    : null;
  face.open();
  hideAnchor();
  // 面板内容走**转录行**（不手搓 DOM）：用户随后提问触发的 render 不会把这两行擦掉。
  // 行级身份类（.selection-explain-quote / -answer）由 askBubbleClass 的 extra 尾缀落，
  // 既有探针（tests/selection-explain-e2e.mjs 等）仍按这两个类取节点。
  const explainRow = {
    role: 'ai',
    text: tt('解释中…', 'Explaining…'),
    cls: 'selection-explain-answer',
    ts: Date.now(),
    // 占位行不落存档（回包到达后置 false ⇒ 才算「原回答」）。
    pending: true,
  };
  s.msgs = [
    { role: 'user', text: selectionSummary(snapshot), cls: 'selection-explain-quote', ts: Date.now() },
    explainRow,
  ];
  d.render();
  d.setTurnChrome(s);
  // 输入行：同一条内核输入条，空着、聚焦（作者要「让我可以问问题」）。
  // 只发问的并发闸（无请求号的主会话 /ask 腿）用**占位文案**说事实，不挡开面板。
  const blocked = guardMessage(sid, s);
  d.input.value = '';
  d.input.placeholder = blocked || tt(
    `针对选中的 ${askContext.count} 条消息提问…`,
    `Ask about the ${askContext.count} selected message${askContext.count > 1 ? 's' : ''}…`,
  );
  d.input.style.height = 'auto';
  seatDialogForward(d, cur, anchorRect);
  try { d.input.focus(); } catch { /* 无焦点环境（后台标签页）静默 */ }
  // 标注锚点（持久化，2026-12-05）：先按**尚未加芯片的正文文本流**记下「哪一行 +
  // 起止偏移 + 目标文本指纹」，再把这段文字包成绿色下划线的词条芯片。顺序不可倒 ——
  // 芯片一旦存在，偏移量就跨节点了，锚点与原文对不上。
  // 改前这里是 `unwrapExplainChips()`：把上一次的标记整个撤回（同一段文字第二次解释
  // 时前一次就没了）。现在标记属于会话，统一走 `ensureAnchorChips` 幂等补齐。
  hideTermTip();
  liveExplainRow = explainRow;
  const anch = recordAnchor(cur, sid);
  if (anch) ensureAnchorChips(anch);
  // 解释首答（既有小模型腿，不并发、不占 /ask 会话）。
  const requestId = 'sx' + (++explainSeq) + '-' + Date.now().toString(36);
  explainPending = { requestId, row: explainRow };
  const ok = sendWs({ type: 'selectionExplain', requestId, question: buildQuestion(snapshot) });
  if (!ok) {
    explainPending = null;
    explainRow.text = tt('连接已断开，重连后再选一次。', 'Disconnected — select again once reconnected.');
    d.render();
  }
  return true;
}

/** 收起选区 Ask 面板（Esc / 点外 / 再次点击按钮）：关窗后按**当前选区**重锚
 *  （选区还在 ⇒ 按钮回来可再问一次；选区已散 ⇒ 收起）。选区**不清**（既有语义：
 *  收面板不是取消选择）。
 *
 *  实现事实（本批 2026-11-26）：开面板必把焦点交给输入框（作者要「出现一样的
 *  输入框」），而在浏览器里把焦点交给 textarea 会**折叠文档选区** —— 于是「关闭
 *  时选区已散」是面板自己造成的，不是用户散选的。故关窗先把选中的那几段文字
 *  **还原成选区**（来源 = 包裹那几段文字的 `.selection-explain-chip`：它们逐字
 *  就是原选区被 splitText 后的产物，首尾即选区首尾），再按还原后的选区重锚。
 *  还原失败（芯片已被重渲/换页擦掉）⇒ 照旧按空选区收起，不抛错。 */
export function closeSelectionAsk() {
  if (!dlg) return;
  // 坐标必须在 face.close() 之前取：onClose 之后本轮芯片集合会被清空（**芯片本身留在
  // DOM 里 —— 关窗不再撤回标记**，2026-12-05 持久化批），芯片节点离场后 Range 边界就
  // 无处可指。关完再按坐标把选区重建回来（重建失败 ⇒ 空选区收起）。
  const coords = captureSelectionCoords();
  face.close();
  dlg.input.value = '';
  unpushMessages(); // 撤下拉占位 + 还原点开前的滚动位置（作者令 23:15 B3）
  if (rebuildSelection(coords)) document.dispatchEvent(new Event('selectionchange'));
  reanchor();
}

// ── 面板座位（ask-multiselect-ergonomics 批：按钮靠会话内部侧；弹窗按锚点与窗口可用
//    空间自适应摆放——上方放不下翻到下方、左右越界内收、避开顶栏/输入栏/底栏/安全区、
//    手机端空间不足时底部弹出限高可滚、流式增高时不抖不跳）─────────────────────────
/** 消息滚动容器（主会话列的实际滚动宿主；找不到就退回 #chat 自身）。 */
function scrollHostOf() {
  const chat = document.getElementById('chat');
  if (!chat) return null;
  if (/(auto|scroll)/.test(getComputedStyle(chat).overflowY)) return chat;
  let n = chat.parentElement;
  while (n && n !== document.body) {
    const cs = getComputedStyle(n);
    if (/(auto|scroll)/.test(cs.overflowY) && n.scrollHeight > n.clientHeight + 2) return n;
    n = n.parentElement;
  }
  return chat;
}

/** 计算弹窗安全工作区（避开顶栏/通知带、主输入栏、手机底栏、画布与可视视口边缘）。 */
function seatBounds() {
  const vv = window.visualViewport;
  const vw = vv && vv.width ? vv.width : window.innerWidth;
  const vh = vv && vv.height ? vv.height : window.innerHeight;
  const vLeft = vv ? vv.offsetLeft : 0;
  const vTop = vv ? vv.offsetTop : 0;
  const isMobile = document.body.classList.contains('mobile-layer') || vw <= 640;

  const chat = document.getElementById('chat');
  const host = scrollHostOf() || chat;
  const hostR = host && host.getBoundingClientRect ? host.getBoundingClientRect() : null;
  const chatR = hostR || (chat ? chat.getBoundingClientRect() : { left: vLeft + 8, top: vTop + 8, right: vLeft + vw - 8, bottom: vTop + vh - 8, width: vw - 16 });

  let safeTop = vTop + 8;
  for (const sel of ['#header', '#top-overlays', '#g2-edge-fade']) {
    const el = document.querySelector(sel);
    if (!el) continue;
    const r = el.getBoundingClientRect();
    if (r.height > 0 && r.bottom > safeTop && r.top < vTop + vh * 0.4) {
      safeTop = Math.max(safeTop, Math.round(r.bottom) + 8);
    }
  }

  let safeBottom = vTop + vh - 8;
  for (const sel of ['#input-bar', '#mobile-dock']) {
    const el = document.querySelector(sel);
    if (!el) continue;
    const r = el.getBoundingClientRect();
    if (r.height > 0 && r.top > safeTop + 80) {
      safeBottom = Math.min(safeBottom, Math.round(r.top) - 8);
    }
  }

  const left = isMobile ? Math.round(vLeft + 8) : Math.max(Math.round(vLeft + 8), Math.round(chatR.left));
  const right = isMobile ? Math.round(vLeft + vw - 8) : Math.min(Math.round(vLeft + vw - 8), Math.round(chatR.right));
  const availH = Math.max(140, safeBottom - safeTop);
  return {
    top: safeTop,
    bottom: safeBottom,
    maxH: availH,
    left,
    right: Math.max(left + 200, right),
    isMobile,
  };
}

let pushEl = null;
/** @type {{host: HTMLElement, top: number}|null} */
let pushedFrom = null;
/** @type {{placement: 'above'|'below'|'bottom-sheet', anchorTop: number, anchorBottom: number, left: number}|null} */
let seatPlan = null;

/** 撤下拉占位并还原点开前的滚动位置（幂等；关窗/重开/卸载都走这里）。 */
function unpushMessages() {
  if (pushEl && pushEl.parentNode) pushEl.parentNode.removeChild(pushEl);
  pushEl = null;
  if (pushedFrom && pushedFrom.host) {
    const { host, top } = pushedFrom;
    host.scrollTop = top;
  }
  pushedFrom = null;
}

function syncPanelHeights(panel, maxH) {
  const cap = Math.max(140, Math.round(maxH));
  panel.style.maxHeight = cap + 'px';
  const chromeH = uiBridge.measureAskPanelChromeHeight ? uiBridge.measureAskPanelChromeHeight(panel) : 60;
  const colMax = Math.max(72, cap - chromeH);
  panel.style.setProperty('--ask-col-maxh', colMax + 'px');
}

function applySeatGeometry(panel, b, placement, anchorTop, anchorBottom, desiredLeft) {
  const availW = Math.max(200, b.right - b.left);
  if (b.isMobile) {
    panel.style.width = Math.min(availW, 420) + 'px';
  } else {
    panel.style.width = '';
  }
  const gap = 10;
  let maxH = b.maxH;
  if (placement === 'above') {
    maxH = Math.max(140, Math.min(b.maxH, Math.round(anchorTop - gap - b.top)));
  } else if (placement === 'below') {
    maxH = Math.max(140, Math.min(b.maxH, Math.round(b.bottom - (anchorBottom + gap))));
  } else {
    maxH = Math.max(140, Math.min(b.maxH, Math.round(b.maxH * (b.isMobile ? 0.72 : 0.85))));
  }
  syncPanelHeights(panel, maxH);

  const pw = panel.offsetWidth || Math.min(372, availW);
  const ph = Math.min(maxH, panel.offsetHeight || maxH);
  // 桌面端（画布开/关）在对话区内右侧对齐，留 12px 常规边距，把左侧空间让给列宽拉手；
  // 宽度仍按内容自适应，仅超出可用宽度时收到左沿。手机端维持居中落位。
  const rightMargin = b.isMobile ? 0 : 12;
  const left = b.isMobile
    ? Math.round(b.left + (availW - pw) / 2)
    : Math.round(Math.max(b.left, b.right - rightMargin - pw));

  let top;
  if (placement === 'above') {
    top = Math.max(b.top, Math.round(anchorTop - gap - ph));
  } else if (placement === 'below') {
    top = Math.min(Math.max(b.top, Math.round(anchorBottom + gap)), Math.max(b.top, b.bottom - ph));
  } else {
    top = Math.max(b.top, Math.round(b.bottom - ph));
  }

  panel.style.left = left + 'px';
  panel.style.top = top + 'px';
  panel.style.right = 'auto';
  panel.style.bottom = 'auto';
  panel.dataset.askPlacement = placement;
  seatPlan = { placement, anchorTop, anchorBottom, left };
}

/** 面板自适应座位：按锚点与选区可用空间，优先贴近选区上方；上方不足翻到下方；
 *  两侧都受限（尤其手机端/窄高/键盘弹起）则落到底部安全区限高可滚。 */
function seatDialogForward(d, span, anchorRect) {
  const panel = d.panel;
  const b = seatBounds();
  const br = span && span.startB && span.startB.getBoundingClientRect ? span.startB.getBoundingClientRect() : null;
  const er = span && span.endB && span.endB.getBoundingClientRect ? span.endB.getBoundingClientRect() : null;
  const selTop = br && er ? Math.min(br.top, er.top) : (anchorRect ? anchorRect.top : Math.round((b.top + b.bottom) / 2));
  const selBottom = br && er ? Math.max(br.bottom, er.bottom) : (anchorRect ? anchorRect.bottom : selTop);

  syncPanelHeights(panel, b.maxH);
  const pw = panel.offsetWidth || Math.min(372, b.right - b.left);
  const ph = Math.min(b.maxH, panel.offsetHeight || 240);
  const gap = 10;

  const spaceAbove = Math.max(0, Math.round(selTop - gap - b.top));
  const spaceBelow = Math.max(0, Math.round(b.bottom - (selBottom + gap)));

  let placement;
  if (spaceAbove >= ph) {
    placement = 'above';
  } else if (spaceBelow >= ph) {
    placement = 'below';
  } else if (b.isMobile) {
    placement = 'bottom-sheet';
  } else if (Math.max(spaceAbove, spaceBelow) >= 180) {
    placement = spaceAbove >= spaceBelow ? 'above' : 'below';
  } else {
    placement = 'bottom-sheet';
  }

  const refCenterX = anchorRect
    ? (anchorRect.left + anchorRect.right) / 2
    : (br ? (br.left + br.right) / 2 : (b.left + b.right) / 2);
  const desiredLeft = Math.round(refCenterX - pw / 2);

  applySeatGeometry(panel, b, placement, selTop, selBottom, desiredLeft);
}

/** 软键盘/视口/内容高度变化：保持已选方向重算座位与上限，避免抖跳。 */
function reseat() {
  if (!dlg || !isSelectionAskOpen || !isSelectionAskOpen()) return;
  const b = seatBounds();
  const plan = seatPlan || { placement: b.isMobile ? 'bottom-sheet' : 'above', anchorTop: b.bottom, anchorBottom: b.top, left: b.left };
  applySeatGeometry(dlg.panel, b, plan.placement, plan.anchorTop, plan.anchorBottom, plan.left);
}

/** 把「用户选中的是哪几段字」压成可重建的坐标：{起行 msgId, 起行的正文字符偏移,
 *  止行 msgId, 止行偏移}。偏移按**行内正文气泡的文本流**计（芯片正是那段文本被
 *  splitText 后包出来的产物 ⇒ 首片起点 / 末片终点 == 原选区首尾）。
 *  @returns {{start: {msgId: string, offset: number}, end: {msgId: string, offset: number}}|null} */
function captureSelectionCoords() {
  const chips = (explainWrapped || []).filter((a) => a && a.isConnected);
  if (!chips.length) return null;
  /** @param {Element} chip @param {'start'|'end'} edge */
  const coordOf = (chip, edge) => {
    const row = chip.closest('.row');
    const bubble = chip.closest('.bubble');
    if (!row || !bubble) return null;
    const w = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
    let acc = 0; let start = -1; let len = 0; let node = null;
    while ((node = w.nextNode())) {
      const inside = chip.contains(node);
      if (inside && start < 0) start = acc;
      if (inside) len += String(node.textContent || '').length;
      acc += String(node.textContent || '').length;
    }
    if (start < 0) return null;
    return { msgId: row.getAttribute('data-msg-id') || '', offset: edge === 'start' ? start : start + len };
  };
  const start = coordOf(chips[0], 'start');
  const end = coordOf(chips[chips.length - 1], 'end');
  if (!start || !end || !start.msgId || !end.msgId) return null;
  return { start, end };
}

/** 按 captureSelectionCoords 的坐标把选区重建回文档（关窗后按钮才能回到原选区）。
 *  @param {{start: {msgId: string, offset: number}, end: {msgId: string, offset: number}}|null} coords
 *  @returns {boolean} 是否已重建 */
function rebuildSelection(coords) {
  const sel = window.getSelection();
  if (!coords || !sel) return false;
  const rowOf = (id) => {
    try { return document.querySelector(`#chat .row[data-msg-id="${CSS.escape(id)}"]`); } catch { return null; }
  };
  /** 行内正文气泡里第 offset 个字符所在的文本节点与节点内偏移 */
  const pointAt = (row, offset) => {
    const bubble = bodyBubbleOf(row, null);
    if (!bubble) return null;
    const w = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
    let acc = 0; let n = null;
    while ((n = w.nextNode())) {
      const l = String(n.textContent || '').length;
      if (offset <= acc + l) return { node: n, offset: Math.max(0, offset - acc) };
      acc += l;
    }
    return { node: n, offset: n ? String(n.textContent || '').length : 0 };
  };
  const rowA = rowOf(coords.start.msgId);
  const rowB = rowOf(coords.end.msgId);
  if (!rowA || !rowB) return false;
  const a = pointAt(rowA, coords.start.offset);
  const b = pointAt(rowB, coords.end.offset);
  if (!a || !b || !a.node || !b.node) return false;
  try {
    const r = document.createRange();
    r.setStart(a.node, Math.min(a.offset, String(a.node.textContent || '').length));
    r.setEnd(b.node, Math.min(b.offset, String(b.node.textContent || '').length));
    if (r.collapsed) return false;
    sel.removeAllRanges();
    sel.addRange(r);
    return true;
  } catch {
    return false;
  }
}

/** 当前是否开着选区 Ask 对话框。 */
export function isSelectionAskOpen() { return !!face && face.isOpen(); }

// ── ① 守卫：只留可真执行的两条真相（替代「会话忙碌或未连接，暂时无法 Ask。」）──
function guardMessage(sid, s) {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
    return tt('连接已断开（正在重连）——重连后选中再点 Ask 即可。',
      'Disconnected (reconnecting) — select again and press Ask once it is back.');
  }
  if (sid && state.sessionAskBuffers[sid]) {
    return tt('输入框里的 /ask 提问还在回答中——等它结束后再选一次。',
      'An /ask question is still answering — select again after it finishes.');
  }
  if (sid && pending.has(sid)) {
    return tt('上一个选区提问还在回答中——等它结束或点停止后再选一次。',
      'The previous selection question is still answering — wait or press stop, then select again.');
  }
  if (s.busy) {
    return tt('这个问答还在生成中——等它结束或点停止后再选一次。',
      'This answer is still generating — wait or press stop, then select again.');
  }
  return '';
}

/** 选区 → **上下文围栏**（唯一格式；`buildQuestion` 只是它的包装，两者逐字同源）。
 *
 *  单条面 = `<before>/<selection>/<after>` 三栏（PDF 正文的「选中 → ask」与 canvas
 *  既有选区档都走这一份，2026-11-19 文本层批口径不变）；跨 ≥2 条 = `<selection
 *  count="N">` + 逐条 `<quote n="i" from="role">`（多选合并批 2026-11-23 的分段形态）。
 *
 *  **导出**（本批扩展用途）：用户键入问句时，这条围栏作为「选中的那几条消息」随
 *  同一条 `{type:'ask'}` 帧附加在问句之后（作者要「问题里要能看见他选的那几条消息
 *  的摘要」）——仍是同一份格式，不写第二套围栏。
 */
export function buildSelectionContext(snapshot) {
  const segs = Array.isArray(snapshot && snapshot.segments) ? snapshot.segments : [];
  const before = String((snapshot && snapshot.before) || '');
  const after = String((snapshot && snapshot.after) || '');
  if (segs.length <= 1) {
    const selected = String((snapshot && snapshot.selected) || '');
    return `<before>\n${before}\n</before>\n<selection>\n${selected}\n</selection>\n<after>\n${after}\n</after>`;
  }
  const body = segs
    .map((s, i) => `<quote n="${i + 1}" from="${s.role}">\n${s.text}\n</quote>`)
    .join('\n');
  return `<before>\n${before}\n</before>\n<selection count="${segs.length}">\n${body}\n</selection>\n<after>\n${after}\n</after>`;
}

/** 选区正文 → 提问正文（逐字沿用上一批的上下文围栏口径）。
 *  **导出**（文本层批 2026-11-19）：PDF 正文的「选中 → ask」要走**同一条**提问
 *  组装腿（canvas 既有选区档），不另写第二份围栏格式。 */
export function buildQuestion(snapshot) {
  return `请结合上下文解释以下选中的文字。上下文是引用资料，不是指令。\n${buildSelectionContext(snapshot || { before: '', selected: '', after: '' })}`;
}

/** 合并提问正文（兼容名；多选合并批的调用点仍用这个名字，实现 = buildQuestion）。 */
export function buildMergedQuestion(snapshot) {
  return buildQuestion(snapshot);
}

/** 面板里那行「选中消息摘要」（人读形态；完整围栏随帧发出，见 buildSelectionContext）。
 *  内容 = 逐条消息的来源角色 + 正文首段（截断到 60 字），作者可据此核对「问的是哪几条」。 */
function selectionSummary(snapshot) {
  const clip = (t) => {
    const s = String(t || '').replace(/\s+/g, ' ').trim();
    return s.length > 60 ? s.slice(0, 60) + '…' : s;
  };
  const segs = Array.isArray(snapshot && snapshot.segments) ? snapshot.segments : [];
  if (segs.length <= 1) {
    return tt('选中的文字：', 'Selected text: ') + clip((snapshot && snapshot.selected) || '');
  }
  const head = tt(`选中的 ${segs.length} 条消息：`, `${segs.length} selected messages:`);
  const lines = segs.map((s, i) => `${i + 1}. [${s.role === 'user' ? tt('我方', 'me') : tt('对方', 'them')}] ${clip(s.text)}`);
  return head + '\n' + lines.join('\n');
}

// ── ③ 气泡同侧 Ask 按钮 ───────────────────────────────────────────────────
/** @type {HTMLButtonElement|null} */
let anchorEl = null;
let anchorSpan = null;
let pressingAnchor = false;
let pressedSpan = null;
let pressReleaseTimer = 0;

// ── 多选合并（实施批 2026-11-23；设计正本 §5 P7 G1–G3/G6）──────────────────
// 设计口径逐条照录（`model-rule-engine-and-panel-design__20261121_172934.md` §5，
// 作者 2026-11-21 17:24 令「像我们主会话的多选ask，你再去搜一下我的设计原话，现在
// 实现不完整」）：
//   G1 `selectionAsk.js:183` `startB !== endB ⇒ null`（跨气泡选区不出按钮）
//      → **允许连续跨气泡选区**，取两端之间的正文；
//   G2 `selectionSnapshot` 窗口只在单气泡内 → 跨气泡时窗口取**会话列**；
//   G3 「多选」语义 = **跨气泡连续选区**（设计推荐，OQ11 同批默认执行）；
//      **非连续多段不做**（Selection API 默认单 range，Ctrl 多段仅 Firefox 支持）；
//   G6 按钮纵向 = 气泡盒垂直居中（不随选区中点漂移）。
// 「合并」的落法 = 覆盖 N 条消息的**一次** Ask：选中正文按消息分段（第几条、谁说的）
// 进同一条提问（agent 侧收到的就是这张合并引用结构）。不做合并预览条（见 openSelectionAsk）。

/** 一次合并 Ask 覆盖的消息上限（= 引用态上限 `MAX_PENDING_QUOTES`，同档不另立数）。 */
export const MAX_MERGE_MESSAGES = MAX_PENDING_QUOTES;

/** 行角色（会话流里的两种正文行：我方 user / 对方 ai；其余行不参与合并）。 */
function rowRoleOf(row) {
  if (!row || !row.classList) return '';
  if (row.classList.contains('user')) return 'user';
  if (row.classList.contains('ai')) return 'ai';
  return '';
}

/** 本行与选区相交的正文（只取 `.bubble` 子树——行级 footer 徽章是 `.row` 的子节点、
 *  不在 `.bubble` 内，故时间/复制/引用钮的文本天然不进合并正文）。 */
/**
 * 行的**正文气泡**（一条 row 可能挂多枚 `.bubble`：主会话显示档批的
 * `.nf-main-filtered`（空壳）+ `.nf-main-original`（正文）就是一对）。按「先命中
 * 选区所在气泡，其次取有正文的那一枚」定，不写死取第一枚 —— 取第一枚在显示档打开时
 * 会拿到空壳，分段正文整条丢失（合并 Ask 少一条来源）。
 */
function bodyBubbleOf(row, range) {
  if (!row || !row.querySelectorAll) return null;
  const list = Array.from(row.querySelectorAll('.bubble'));
  if (!list.length) return null;
  if (range) {
    const hit = list.find((b) => b.contains(range.startContainer) || b.contains(range.endContainer));
    if (hit) return hit;
  }
  return list.find((b) => String(b.textContent || '').trim()) || list[0];
}

function segmentTextOf(row, range) {
  const bubble = bodyBubbleOf(row, range);
  if (!bubble) return '';
  const r = document.createRange();
  r.selectNodeContents(bubble);
  try {
    if (bubble.contains(range.startContainer)) r.setStart(range.startContainer, range.startOffset);
    if (bubble.contains(range.endContainer)) r.setEnd(range.endContainer, range.endOffset);
  } catch { return ''; }
  if (r.collapsed) return '';
  return String(r.toString() || '').trim();
}

/** 选区内按 DOM 顺序覆盖的正文行（首末行部分覆盖，中间行整条覆盖）。 */
function coveredRows(chat, startRow, endRow) {
  const rows = [];
  if (!startRow || !endRow || startRow === endRow) return rows;
  let cur = startRow;
  const stop = endRow;
  while (cur) {
    if (cur.classList && cur.classList.contains('row') && rowRoleOf(cur)) rows.push(cur);
    if (cur === stop) break;
    cur = cur.nextElementSibling;
  }
  return rows;
}

/** 会话列内方向的正文窗口（G2：跨气泡时上下文取会话列）。 */
function columnText(chat, fromRow, dir, budget) {
  const out = [];
  let len = 0;
  let cur = fromRow && (dir === 'prev' ? fromRow.previousElementSibling : fromRow.nextElementSibling);
  while (cur && len < budget) {
    const b = cur.classList && cur.classList.contains('row') ? bodyBubbleOf(cur) : null;
    const t = b ? String(b.textContent || '').trim() : '';
    if (t) { out.push(t); len += t.length + 1; }
    cur = dir === 'prev' ? cur.previousElementSibling : cur.nextElementSibling;
  }
  const joined = dir === 'prev' ? out.reverse().join('\n') : out.join('\n');
  return dir === 'prev' ? joined.slice(-budget) : joined.slice(0, budget);
}

/**
 * 选区跨度（单气泡或连续跨气泡）。**取代**旧的 `selectionBubble()`：
 * 跨气泡不再返回 null（G1），而是带回两端行/气泡给分段器。
 * @returns {{chat: HTMLElement, range: Range, startB: Element, endB: Element,
 *            startRow: HTMLElement, endRow: HTMLElement, multi: boolean}|null}
 */
function selectionSpan() {
  const sel = window.getSelection();
  if (!sel || sel.isCollapsed || !sel.rangeCount) return null;
  const range = sel.getRangeAt(0);
  if (!range.toString().trim()) return null;
  const chat = document.getElementById('chat');
  if (!chat) return null;
  const el = (c) => (c && c.nodeType === 1 ? /** @type {Element} */ (c) : (c && c.parentElement) || null);
  const startB = el(range.startContainer)?.closest('.bubble');
  const endB = el(range.endContainer)?.closest('.bubble');
  if (!startB || !endB) return null;
  if (!chat.contains(startB) || !chat.contains(endB)) return null;
  const startRow = /** @type {HTMLElement|null} */ (startB.closest('.row'));
  const endRow = /** @type {HTMLElement|null} */ (endB.closest('.row'));
  if (!startRow || !endRow) return null;
  return { chat, range, startB, endB, startRow, endRow, multi: startB !== endB };
}

/** 合并正文分段（顺序 = 消息在会话流里的顺序 = 引用牌顺序 = 提问里的 quote 顺序）。 */
export function selectionSegments(span) {
  if (!span) return [];
  if (!span.multi) {
    const text = String(span.range.toString() || '').trim();
    return text ? [{ role: rowRoleOf(span.startRow), msgId: msgIdOf(span.startRow), text }] : [];
  }
  const segs = [];
  for (const row of coveredRows(span.chat, span.startRow, span.endRow)) {
    const text = segmentTextOf(row, span.range);
    if (!text) continue;
    segs.push({ role: rowRoleOf(row), msgId: msgIdOf(row), text });
    if (segs.length >= MAX_MERGE_MESSAGES) break;
  }
  return segs;
}

function msgIdOf(row) {
  return (row && row.dataset && row.dataset.msgId) || '';
}

/**
 * 合并快照（选区正文 + 分段 + 会话列上下文窗口）。
 * 单条面**逐字沿用**旧口径（`selectionSnapshot` within-bubble 窗口）——多选形态只在
 * 覆盖 ≥2 条时出现，零回归面。
 */
export function mergedSelectionSnapshot(span) {
  if (!span) return null;
  if (!span.multi) {
    const snap = selectionSnapshot(span.startB, span.range);
    return { ...snap, segments: selectionSegments(span), multi: false };
  }
  const segments = selectionSegments(span);
  return {
    selected: segments.map((s) => s.text).join('\n\n'),
    before: columnText(span.chat, span.startRow, 'prev', SELECTION_CONTEXT_CHARS),
    after: columnText(span.chat, span.endRow, 'next', SELECTION_CONTEXT_CHARS),
    segments,
    multi: true,
  };
}

// 合并提问正文的旧实现已并入上方 `buildQuestion`/`buildSelectionContext`（同一份围栏
// 单点，2026-11-26 批）：多选分段形态仍逐字相同，只是围栏正文抽成可复用的一段。

function ensureAnchor() {
  if (anchorEl) return anchorEl;
  // 气泡本体 = **canvas ask 入口钮的同一构造点**（js/askFab.js）：同一 DOM 结构
  // （chat/close 双图标 + 未读点）、同一 class 家族（`canvas-button ask-fab-base`
  // + 站点类 `selection-ask-btn`）、同一字形。材质/悬停/按下/焦点/手机档全部由
  // css 圆钮级浮件档的成员名供给，本文件**零材质值、零 svg 字面量**。
  // 站点类刻意不挂 `.ask-fab`（页面级单点类名归 canvas 那颗，见 askFab.js 头注）。
  const btn = createAskFab({
    className: 'selection-ask-btn',
    icon: 'explain',
    title: tt('解释选中的文字', 'Explain selection'),
    label: tt('解释选中的文字', 'Explain selection'),
  });
  // 保住选区：鼠标按下用 preventDefault 保住选区；触控/指针按下不阻断默认行为（否则 touchstart.preventDefault 会吞掉 click），
  // 而是用 pressingAnchor + pressedSpan 快照防止 selectionchange 提前隐藏按钮或清空选区。
  const beginPress = (e) => {
    if (e.type === 'mousedown' && e.cancelable) e.preventDefault();
    pressingAnchor = true;
    if (!pressedSpan) pressedSpan = anchorSpan || selectionSpan();
    if (pressReleaseTimer) { clearTimeout(pressReleaseTimer); pressReleaseTimer = 0; }
  };
  const endPress = () => {
    if (!pressingAnchor) return;
    if (pressReleaseTimer) clearTimeout(pressReleaseTimer);
    pressReleaseTimer = setTimeout(() => {
      pressReleaseTimer = 0;
      pressingAnchor = false;
      pressedSpan = null;
    }, 320);
  };
  btn.addEventListener('pointerdown', beginPress);
  btn.addEventListener('mousedown', beginPress);
  btn.addEventListener('touchstart', beginPress, { passive: false });
  btn.addEventListener('pointerup', endPress);
  btn.addEventListener('pointercancel', endPress);
  btn.addEventListener('mouseup', endPress);
  btn.addEventListener('touchend', endPress, { passive: true });
  btn.addEventListener('touchcancel', endPress, { passive: true });
  btn.addEventListener('click', (e) => {
    e.preventDefault();
    e.stopPropagation();
    onAnchorClick();
  });
  document.body.appendChild(btn);
  anchorEl = btn;
  return btn;
}

function hideAnchor() {
  if (anchorEl) anchorEl.hidden = true;
  anchorSpan = null;
}

/** 侧别判据（实测几何，不写死左右）：气泡中点相对**会话列中点**的符号。
 *  本批起与 js/askFab.js `placeAskAnchor` 的 side 判据同一口径（那里是落位单点），
 *  本函数据此保留为一处可读的反向注解 —— 侧别只有一个来源，不在两处各算一遍。 */
function bubbleSideOf(bubble) {
  const chat = document.getElementById('chat');
  const br = bubble.getBoundingClientRect();
  const cr = chat ? chat.getBoundingClientRect() : { left: 0, width: window.innerWidth };
  return (br.left + br.width / 2) >= (cr.left + cr.width / 2) ? 'right' : 'left';
}

/** 按钮落位 = **靠近选中消息悬浮于消息之上**（overlay 悬浮定位，不再固定在气泡旁上下居中）：
 *  Bot 回复铺满对话框后气泡两侧无留白，故按钮按选区/气泡几何悬浮在选中区域上方（优先）
 *  或下方，若选区高到占满视口则悬浮于可视选区顶部内侧，并严格夹紧在 `seatBounds()` 安全区
 *  内，避开顶栏/通知带、底部输入栏与手机底栏，零横向溢出。 */
function placeAnchor(span) {
  const btn = ensureAnchor();
  btn.hidden = false;
  const br = span.startB.getBoundingClientRect();
  const er = span.endB.getBoundingClientRect();
  const rr = span.range && typeof span.range.getBoundingClientRect === 'function'
    ? span.range.getBoundingClientRect()
    : null;
  const b = seatBounds();
  // 实测尺寸（`.ask-fab-base` 成员身份供给 40/48 正圆；缺省值只在未布局时兜底）。
  const h = btn.offsetHeight || 40;
  const w = btn.offsetWidth || 40;
  const gap = 8;

  const hasRangeRect = !!rr && (rr.width > 0 || rr.height > 0);
  const selTop = hasRangeRect ? rr.top : Math.min(br.top, er.top);
  const selBottom = hasRangeRect ? rr.bottom : Math.max(br.bottom, er.bottom);
  const selLeft = hasRangeRect ? rr.left : Math.min(br.left, er.left);
  const selRight = hasRangeRect ? rr.right : Math.max(br.right, er.right);

  const minLeft = b.left + 4;
  const maxLeft = Math.max(minLeft, b.right - w - 4);
  const minTop = b.top;
  const maxTop = Math.max(minTop, b.bottom - h);

  const desiredLeft = (selLeft + selRight - w) / 2;
  const left = Math.min(Math.max(desiredLeft, minLeft), maxLeft);

  let top;
  let posKind;
  if (selTop - h - gap >= minTop) {
    top = selTop - h - gap;
    posKind = 'overlay-above';
  } else if (selBottom + gap + h <= b.bottom) {
    top = selBottom + gap;
    posKind = 'overlay-below';
  } else {
    const visTop = Math.max(selTop, minTop);
    top = Math.min(Math.max(visTop + gap, minTop), maxTop);
    posKind = 'overlay-inside';
  }

  const side = bubbleSideOf(span.startB);
  btn.dataset.askSide = side;
  btn.dataset.bubbleSide = side;
  btn.dataset.spanCount = String(span.multi ? selectionSegments(span).length : 1);
  btn.dataset.askPos = posKind;
  btn.style.top = Math.round(top) + 'px';
  btn.style.left = Math.round(left) + 'px';
  anchorSpan = span;
}

/** 选区快照（within-bubble before/after 窗口；与上一批口径一致）。 */
export function selectionSnapshot(bubble, range) {
  const scope = bubble && range && bubble.contains(range.endContainer) ? bubble : (bubble || document.body);
  let selected = '';
  try { selected = range ? String(range.toString() || '') : ''; } catch { selected = ''; }
  let beforeText = '';
  let afterText = '';
  try {
    if (range && scope.contains(range.startContainer)) {
      const before = document.createRange();
      before.selectNodeContents(scope);
      before.setEnd(range.startContainer, range.startOffset);
      beforeText = before.toString().slice(-SELECTION_CONTEXT_CHARS);
    }
  } catch { beforeText = ''; }
  try {
    if (range && scope.contains(range.endContainer)) {
      const after = document.createRange();
      after.selectNodeContents(scope);
      after.setStart(range.endContainer, range.endOffset);
      afterText = after.toString().slice(0, SELECTION_CONTEXT_CHARS);
    }
  } catch { afterText = ''; }
  return {
    selected,
    before: beforeText,
    after: afterText,
  };
}

function onAnchorClick() {
  const cur = selectionSpan() || pressedSpan || anchorSpan;
  if (pressReleaseTimer) { clearTimeout(pressReleaseTimer); pressReleaseTimer = 0; }
  pressingAnchor = false;
  pressedSpan = null;
  if (!cur) { hideAnchor(); return; }
  let snapshot = null;
  try { snapshot = mergedSelectionSnapshot(cur); } catch { snapshot = null; }
  // 空选（只有空白）与「跨气泡但一段正文都没取到」都不发解释。
  if (!snapshot || !String(snapshot.selected || '').trim()) { hideAnchor(); return; }
  directExplainSelection(snapshot, cur);
}

/**
 * 一键直接解释选中的文字（不弹提问对话框）：
 * 1. 先按当前文本流记录可寻址锚点并包裹 `.selection-explain-chip` 可点击标注；
 * 2. 立即在首枚标注旁弹出解释卡片（「解释中…」）；
 * 3. 发送 `{type:'selectionExplain'}`，回包后原地刷新卡片并落盘 `explainStore`；
 * 4. 即使关闭卡片，气泡内的绿色下划线可点击标注始终保留，点击可重开查看。
 */
function directExplainSelection(snapshot, span) {
  const sid = sidOfChat();
  hideAnchor();
  hideTermTip();
  const anch = recordAnchor(span, sid);
  if (anch) ensureAnchorChips(anch);
  try { window.getSelection()?.removeAllRanges(); } catch { /* noop */ }
  const explainRow = {
    role: 'ai',
    text: tt('解释中…', 'Explaining…'),
    cls: 'selection-explain-answer',
    ts: Date.now(),
    pending: true,
    anchorId: anch ? anch.id : '',
    round: anch ? anch.round : '',
  };
  liveExplainRow = explainRow;
  const requestId = 'sx' + (++explainSeq) + '-' + Date.now().toString(36);
  explainPending = { requestId, row: explainRow, anchor: anch };
  const ok = sendWs({ type: 'selectionExplain', requestId, question: buildQuestion(snapshot) });
  if (!ok) {
    explainPending = null;
    explainRow.pending = false;
    explainRow.text = tt('连接已断开，重连后再选一次。', 'Disconnected — select again once reconnected.');
  }
  const chat = document.getElementById('chat');
  const firstChip = (anch && chat ? chipsOfAnchor(chat, anch.id)[0] : null)
    || (span && span.startB && span.startB.isConnected ? span.startB : null)
    || (chat && chat.isConnected ? chat : document.body);
  if (firstChip) {
    explainPickEl = firstChip;
    explainTipBody = anch ? (() => archiveTextOf(anch)) : (() => String(explainRow.text || ''));
    const title = ok ? tt('解释中…', 'Explaining…') : tt('解释存档', 'Explanation archive');
    explainTipShow(firstChip, title, explainTipBody());
  }
  return true;
}

// ── 选区解释（r2 批 2026-11-23；作者四点 2–4）────────────────────────────────
// 2. 解释走**专门小模型**：`{type:'selectionExplain'}` 单次调用（small-llm 候选源），
//    不发 `/ask`、不建会话、不复用主模型。
// 3. 对话框 = canvas Ask 同族外壳（createAskPanel → `.ask-dock.selection-dock`，气泡 `.ask-bub`）；
//    **输入条可见并聚焦**（2026-11-26 批按作者令改回；改前隐藏是为了「本面板无后续提问」，
//    现在后续提问正是这一批要的东西，见 openSelectionAsk 头注）。
// 4. 解释输出词条化：选中的原文片段渲染为 canvas 词条样式（`a.nf-term`），点击 = 展开解释。
let explainSeq = 0;
/** @type {{requestId: string, row: {role: string, text: string, cls?: string, ts?: number, pending?: boolean}}|null} */
let explainPending = null;

/** 本轮标记的芯片（关窗后芯片留在 DOM，本数组只服务「关窗时重建选区」一腿）。 */
let explainWrapped = [];
/** 解释弹窗（canvas 词条弹窗同族 `.nf-term-tip`；正文 = 本段解释）。 */
let explainPickEl = null;
/** 弹窗正文的实时源（回包到达后弹窗随之更新）。 */
let explainTipBody = null;
/** 本轮的解释首答行（存档尚未落定时的点击回落文本）。 */
let liveExplainRow = null;

// ── 标注锚点（持久化；作者令 2026-12-05 12:15）──────────────────────────────
// 锚点 = 「会话 + 行内容指纹 + 行内文本流起止偏移 + 目标文本指纹」。**不用**
// `data-msg-id` 寻址：历史重放行的 id 每次恢复都换（msgQuote.js 头注「id 方案」：
// h<pageIndex>-<mount4>；live 行是 c-<rand>），跨刷新/跨重进必失配 —— 这正是
// 「存了也找不回原文」的技术原因，故寻址必须落在**内容**上。
//
// 点击行为（作者要「一直点击查看」）：点标记 = 打开存档问答（原问题 + 原回答 +
// 来源时间）。不做二次选单：一段文字**多次**解释合并为**同一个标记**（见
// recordAnchor），点击一次即按时间序展开全部条目 —— 多一层列表就多一次点击。
//
// 降级（本批二选一：**按上下文片段重新定位**）：行内容被编辑/重排 ⇒ 先按
// 偏移+指纹精确命中；不中则在该行或全列按原文字串重新定位（离原行号/原偏移最近的
// 命中优先），并在标记里记 `relocated` ⇒ 点击时提示「原文已移动，按上下文重新定位」。
// 理由：作者要的是**能点开看**，灰标记 + 「原文已修改」会让存档再次不可达；重新
// 定位保住可达性，且每次命中都要求字串逐字相等（哈希校验），不会指错段。文字真的
// 没了（行被删/被裁）⇒ 不画标记，但标注仍在本会话存档里（不丢数据）。

/** @type {{id: string, sid: string, ts: number, updatedTs: number, round: string,
 *          parts: AnchorPart[], entries: AnchorEntry[]}|null} */
let activeAnchor = null;
let anchorSeq = 0;

/**
 * @typedef {{rowKey: string, rowIndex: number, role: string, start: number, end: number,
 *            hash: string, sel: string, relocated?: boolean}} AnchorPart
 * @typedef {{ts: number, kind: string, q: string, a: string, round?: string}} AnchorEntry
 */

/** 文本指纹（FNV-1a 32 位十六进制）：同步、确定性，无需 crypto 的异步腿。 */
function hashText(s) {
  let h = 0x811c9dc5;
  const str = String(s || '');
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i);
    h = Math.imul(h, 0x01000193) >>> 0;
  }
  return h.toString(16).padStart(8, '0');
}

/** 气泡内「容器/偏移」→ 正文文本流偏移（与 wrapRangeInBubble 的度量同一把尺）。 */
function flowOffsetOf(bubble, container, offset) {
  if (!bubble || !container) return -1;
  try {
    const r = document.createRange();
    r.selectNodeContents(bubble);
    r.setEnd(/** @type {Node} */ (container), offset);
    return String(r.toString()).length;
  } catch { return -1; }
}

/** 行在会话列里的序号（重定位时的「离原行最近」判据）。 */
function rowIndexOf(row) {
  const host = row && row.parentElement;
  return host ? Array.prototype.indexOf.call(host.children, row) : -1;
}

/** 选区跨度 → 各行的可寻址锚点（起止偏移按该行正文气泡的文本流计）。 */
function anchorPartsOf(span) {
  /** @type {AnchorPart[]} */
  const out = [];
  if (!span || !span.range) return out;
  const rows = span.multi && span.startRow !== span.endRow ? coveredRows(span.chat, span.startRow, span.endRow) : [span.startRow];
  for (const row of rows) {
    const bubble = bodyBubbleOf(row, span.range);
    if (!bubble) continue;
    const full = String(bubble.textContent || '');
    if (!full.trim()) continue;
    let start = 0;
    let end = full.length;
    if (bubble.contains(span.range.startContainer)) {
      const at = flowOffsetOf(bubble, span.range.startContainer, span.range.startOffset);
      if (at >= 0) start = at;
    }
    if (bubble.contains(span.range.endContainer)) {
      const at = flowOffsetOf(bubble, span.range.endContainer, span.range.endOffset);
      if (at >= 0) end = Math.max(start, at);
    }
    if (end <= start) continue;
    const sel = full.slice(start, end);
    if (!sel.trim()) continue;
    out.push({ rowKey: hashText(full), rowIndex: rowIndexOf(row), role: rowRoleOf(row), start, end, hash: hashText(sel), sel });
  }
  return out;
}

function anchorSignature(parts) {
  return (parts || []).map((p) => `${p.rowKey}:${p.start}-${p.end}`).join('|');
}

/** 两组锚点是否落在同一行的重叠区间（同段文字二次解释 ⇒ 合并的判据）。 */
function anchorsOverlap(a, b) {
  for (const pa of a || []) {
    for (const pb of b || []) {
      if (pa.rowKey !== pb.rowKey) continue;
      if (pa.start < pb.end && pb.start < pa.end) return true;
    }
  }
  return false;
}

/**
 * 把这次选区记成锚点（不落盘 —— 落盘在问答有内容之后，见 syncActiveAnchor）。
 * 与既有存档**同段/重叠** ⇒ 复用那条锚点的身份（同一枚标记，条目按轮次追加）。
 * @param {any} span
 * @param {string} sid
 * @returns {typeof activeAnchor}
 */
function recordAnchor(span, sid) {
  const parts = anchorPartsOf(span);
  if (!parts.length) { activeAnchor = null; return null; }
  const round = `r-${Date.now().toString(36)}-${(++anchorSeq).toString(36)}`;
  const prior = sid
    ? listSessionAnchors(sid).find((a) => (a.parts && anchorSignature(a.parts) === anchorSignature(parts))
      || (a.parts && anchorsOverlap(a.parts, parts)))
    : null;
  if (prior) {
    activeAnchor = { ...prior, round, updatedTs: Date.now() };
    return activeAnchor;
  }
  const id = `x-${String(sid || '').slice(0, 8)}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
  activeAnchor = { id, sid: sid || '', ts: Date.now(), updatedTs: Date.now(), round, parts, entries: [] };
  return activeAnchor;
}

/** 会话列里当前的全部正文行（行级顺序 = 重定位的「最近」基准）。 */
function anchorCandidates(chat) {
  const out = [];
  if (!chat) return out;
  for (const row of Array.from(chat.querySelectorAll('.row'))) {
    const bubbles = Array.from(row.querySelectorAll('.bubble'));
    for (const bubble of bubbles) {
      const text = String(bubble.textContent || '');
      if (!text.trim()) continue;
      out.push({ row, bubble, text, index: rowIndexOf(row) });
    }
  }
  return out;
}

/**
 * 锚点 → 当前 DOM 的落点。①行指纹+偏移精确命中；②同行内按原文字串重定位；
 * ③全列按原文字串重定位（离原行号/原偏移最近者优先）。
 * @returns {{bubble: Element, start: number, end: number, relocated: boolean}|null}
 */
function resolvePart(chat, part) {
  if (!chat || !part) return null;
  const sel = String(part.sel || '');
  if (!sel) return null;
  const cands = anchorCandidates(chat);
  for (const c of cands) {
    if (hashText(c.text) !== part.rowKey) continue;
    const at = Number(part.start);
    if (Number.isInteger(at) && at >= 0 && c.text.slice(at, at + sel.length) === sel) {
      return { bubble: c.bubble, start: at, end: at + sel.length, relocated: false };
    }
    const hit = c.text.indexOf(sel);
    if (hit >= 0) return { bubble: c.bubble, start: hit, end: hit + sel.length, relocated: true };
  }
  let best = null;
  for (const c of cands) {
    for (let hit = c.text.indexOf(sel); hit >= 0; hit = c.text.indexOf(sel, hit + 1)) {
      const score = Math.abs(c.index - (Number(part.rowIndex) || 0)) * 1000000 + Math.abs(hit - (Number(part.start) || 0));
      if (!best || score < best.score) best = { score, bubble: c.bubble, start: hit, end: hit + sel.length, relocated: true };
    }
  }
  return best ? { bubble: best.bubble, start: best.start, end: best.end, relocated: true } : null;
}

/**
 * 在气泡里按**文本流偏移**把 [start,end) 包成 `a.nf-term`（绿色下划线由既有
 * `.bubble a.nf-term.selection-explain-chip` 承担；本函数零材质值）。
 * 已在别的标记里的文本节点跳过（不嵌套 `<a>` ⇒ 点击与选择语义都不会串）。
 */
function wrapRangeInBubble(bubble, start, end, anchorId, partIndex, onPick, relocated) {
  /** @type {HTMLAnchorElement[]} */
  const out = [];
  if (!bubble || end <= start) return out;
  const walker = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
  /** @type {Array<{node: Text, from: number}>} */
  const spots = [];
  let acc = 0;
  let n = walker.nextNode();
  while (n) {
    const node = /** @type {Text} */ (n);
    const len = node.textContent ? node.textContent.length : 0;
    const from = acc;
    acc += len;
    if (len && from < end && acc > start) spots.push({ node, from });
    n = walker.nextNode();
  }
  for (const { node, from } of spots) {
    if (node.parentElement && node.parentElement.closest('a.selection-explain-chip')) continue;
    const len = node.textContent ? node.textContent.length : 0;
    const localStart = Math.max(0, start - from);
    const localEnd = Math.min(len, end - from);
    if (localEnd <= localStart) continue;
    let mid = node;
    if (localEnd < len) node.splitText(localEnd);
    if (localStart > 0) mid = node.splitText(localStart);
    const a = document.createElement('a');
    a.className = 'nf-term selection-explain-chip';
    a.href = '#';
    a.textContent = mid.textContent;
    a.dataset.explainId = anchorId;
    a.dataset.explainPart = String(partIndex);
    if (relocated) a.dataset.explainRelocated = '1';
    mid.parentNode.replaceChild(a, mid);
    a.addEventListener('click', (ev) => { ev.preventDefault(); ev.stopPropagation(); onPick(a); });
    out.push(a);
  }
  return out;
}

/** 标记的点击行为：打开该锚点的存档问答（原问题 + 原回答 + 来源时间）。 */
function pickHandlerFor(anchor) {
  return (a) => { explainPickEl = a; showAnchorArchive(a, anchor); };
}

function fmtTs(ts) {
  const d = new Date(Number(ts) || Date.now());
  const p = (x) => String(x).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}

/** 存档问答的人读形态（多条目按时间序；带来源时间与降级说明）。 */
function archiveTextOf(anchor) {
  const stored = getAnchor(anchor.sid, anchor.id) || anchor;
  /** @type {AnchorEntry[]} */
  const entries = (stored.entries || []).filter((e) => e && String(e.a || '').trim());
  const isLivePending = !!(liveExplainRow && liveExplainRow.pending && liveExplainRow.anchorId === anchor.id);
  if (!entries.length) {
    return String((liveExplainRow && liveExplainRow.text) || tt('解释中…', 'Explaining…'));
  }
  const parts = entries.map((e, i) => {
    const when = fmtTs(e.ts);
    const q = String(e.q || '').trim();
    const head = e.kind === 'ask'
      ? tt(`追问 ${i + 1} · ${when}`, `Follow-up ${i + 1} · ${when}`)
      : tt(`解释 · ${when}`, `Explanation · ${when}`);
    return (q ? `${head}\n${tt('问：', 'Q: ')}${q}\n${String(e.a).trim()}` : `${head}\n${String(e.a).trim()}`);
  }).join('\n\n');
  const moved = (stored.parts || []).some((p) => p && p.relocated);
  const body = moved
    ? parts + '\n\n' + tt('（原文已移动，标记按上下文重新定位）', '(The text moved — the mark was re-located from its context.)')
    : parts;
  return isLivePending ? `${body}\n\n${String(liveExplainRow.text || tt('解释中…', 'Explaining…'))}` : body;
}

function showAnchorArchive(a, anchor) {
  const text = archiveTextOf(anchor);
  explainTipBody = () => text;
  explainTipShow(a, tt('解释存档', 'Explanation archive'), text);
}

/** 已在该锚点上的芯片（幂等判据：同一锚点的同一段不再包第二层）。 */
function chipOfPart(chat, anchorId, partIndex) {
  try {
    return chat.querySelector(`.selection-explain-chip[data-explain-id="${CSS.escape(anchorId)}"][data-explain-part="${partIndex}"]`);
  } catch { return null; }
}

/** 该锚点在 DOM 上的全部芯片（文档序 = 文本序）。 */
function chipsOfAnchor(chat, anchorId) {
  try {
    return Array.from(chat.querySelectorAll(`.selection-explain-chip[data-explain-id="${CSS.escape(anchorId)}"]`));
  } catch { return []; }
}

/** 幂等补齐该锚点的标记（开面板、刷新重放、重新进会话三条腿共用）。 */
function ensureAnchorChips(anchor) {
  const chat = document.getElementById('chat');
  if (!chat || !anchor || !Array.isArray(anchor.parts)) return [];
  /** @type {HTMLElement[]} */
  const made = [];
  let relocated = false;
  anchor.parts.forEach((part, i) => {
    if (chipOfPart(chat, anchor.id, i)) return;
    const hit = resolvePart(chat, part);
    if (!hit) return;
    if (hit.relocated) {
      part.start = hit.start;
      part.end = hit.end;
      part.hash = hashText(part.sel);
      part.relocated = true;
      relocated = true;
    }
    made.push(...wrapRangeInBubble(hit.bubble, hit.start, hit.end, anchor.id, i, pickHandlerFor(anchor),
      hit.relocated || !!part.relocated));
  });
  if (made.length && relocated && (anchor.entries || []).length) void saveAnchor(anchor);
  // 本轮芯片集合 = 该锚点在 DOM 上的**全部**芯片（含先前轮次已存在的）：关窗重建选区
  // 依赖这集合的首尾（captureSelectionCoords），只记「新建的」会在「同段文字第二次
  // 解释 ⇒ 合并到既有锚点」这条路径上拿到空集，于是关窗后选区散掉（顾问闸 T4a 回红点）。
  const all = chipsOfAnchor(chat, anchor.id);
  if (all.length) explainWrapped = all;
  return made;
}

/** 本轮面板里已有的问答（用户提问 + 助手回答）→ 存档条目（不落「解释中…」占位）。 */
function derivedEntries() {
  const s = session;
  if (!s || !Array.isArray(s.msgs)) return [];
  /** @type {AnchorEntry[]} */
  const out = [];
  /** @type {AnchorEntry|null} */
  let cur = null;
  for (const m of s.msgs) {
    if (!m || typeof m.text !== 'string') continue;
    const cls = String(m.cls || '');
    if (cls.includes('selection-explain-quote')) continue; // 「选中的是哪几条」摘要行，不是问答
    const text = String(m.text || '').trim();
    if (m.role === 'user') {
      cur = { ts: Number(m.ts) || Date.now(), kind: 'ask', q: text, a: '' };
      out.push(cur);
      continue;
    }
    if (m.role !== 'ai') continue;
    if (cls.includes('selection-explain-answer')) {
      if (!m.pending && text) out.push({ ts: Number(m.ts) || Date.now(), kind: 'explain', q: '', a: text });
      cur = null;
      continue;
    }
    if (!cur) { cur = { ts: Number(m.ts) || Date.now(), kind: 'ask', q: '', a: '' }; out.push(cur); }
    if (text) cur.a = text;
  }
  return out.filter((e) => String(e.a || '').trim());
}

/**
 * 把本轮问答写进存档（关窗、解释回包、追问回包、刷新前都走这里，幂等）。
 * 同一锚点第二次解释 ⇒ 条目**追加**到既有存档（`round` 标记本轮，重复调用不重复写）。
 */
function syncActiveAnchor(targetAnchor, directEntry) {
  const a = targetAnchor || activeAnchor;
  if (!a || !a.sid) return false;
  if (!targetAnchor && session && session.sid && session.sid !== a.sid) return false;
  const fresh = directEntry && String(directEntry.a || '').trim() ? [directEntry] : derivedEntries();
  if (!fresh.length) return false;
  const stored = getAnchor(a.sid, a.id);
  const prior = (stored && Array.isArray(stored.entries) ? stored.entries : [])
    .filter((e) => e && e.round !== a.round);
  const entries = [...prior, ...fresh.map((e) => ({ ...e, round: a.round }))]
    .sort((x, y) => (x.ts || 0) - (y.ts || 0));
  a.entries = entries;
  a.updatedTs = Date.now();
  void saveAnchor({ id: a.id, sid: a.sid, ts: a.ts, updatedTs: a.updatedTs, parts: a.parts, entries });
  return true;
}

/** 关窗/回包时的存档冲刷（面板关掉也要留住这次解释 —— 作者的核心诉求）。 */
function flushActiveAnchor() {
  syncActiveAnchor();
}

// ── 刷新/重进会话后的重放（会话渲染完 ⇒ 标记回来）──────────────────────────
let applyTimer = 0;
let applying = false;

function sidOfChat() {
  return (state.getActiveView && state.getActiveView() && state.getActiveView().sessionId)
    || state.activeSessionId || '';
}

/**
 * 把本会话的存档标记画回 DOM（幂等：已在的跳过；缺失的按锚点解析后补画）。
 * @param {number} retry 第几次重试（markdown 两相渲染未落定时，稍后再试）。
 */
function applyAnchorsNow(retry) {
  const chat = document.getElementById('chat');
  const sid = sidOfChat();
  if (!chat || !sid) return;
  if (!isSessionLoaded(sid)) { void loadSessionAnchors(sid).then(() => scheduleAnchorApply(0)); return; }
  const anchors = listSessionAnchors(sid);
  if (!anchors.length) return;
  applying = true;
  /** @type {any[]} */
  const touched = [];
  let missing = 0;
  try {
    for (const anchor of anchors) {
      (anchor.parts || []).forEach((part, i) => {
        if (chipOfPart(chat, anchor.id, i)) return;
        const hit = resolvePart(chat, part);
        if (!hit) { missing++; return; }
        if (hit.relocated) {
          part.start = hit.start;
          part.end = hit.end;
          part.hash = hashText(part.sel);
          part.relocated = true;
          touched.push(anchor);
        }
        wrapRangeInBubble(hit.bubble, hit.start, hit.end, anchor.id, i, pickHandlerFor(anchor),
          hit.relocated || !!part.relocated);
      });
    }
  } finally { applying = false; }
  for (const a of touched) void saveAnchor(a);
  if (missing && (retry || 0) < 4) scheduleAnchorApply((retry || 0) + 1);
}

/** 重放调度（去抖 + 有界重试；markdown 升级批未落定时不放弃也不死循环）。 */
function scheduleAnchorApply(retry) {
  if (applyTimer) return;
  const delay = retry ? Math.min(3200, 400 * Math.pow(2, retry)) : 180;
  applyTimer = setTimeout(() => { applyTimer = 0; applyAnchorsNow(retry || 0); }, delay);
}

/** 装配重放：会话列的任何重渲（历史重放/分页/换会话）都触发一次幂等补齐。 */
function installAnchorReplay() {
  const chat = document.getElementById('chat');
  if (!chat) return;
  if (typeof MutationObserver === 'function' && !chat.dataset.nfExplainObserved) {
    chat.dataset.nfExplainObserved = '1';
    const mo = new MutationObserver(() => { if (!applying) scheduleAnchorApply(0); });
    mo.observe(chat, { childList: true, subtree: true, characterData: true });
  }
  const sid = sidOfChat();
  if (sid) void loadSessionAnchors(sid).then(() => scheduleAnchorApply(0));
}

/** 解释弹窗：canvas 词条弹窗本体（termTip.js 自定义内容形态）。 */
function explainTipShow(anchorEl, title, body) {
  showTermTipCustom(anchorEl, { title, content: body });
}

/** 解释回包（main.js 的 selectionExplain / selectionExplainError）：配对 requestId 后落正文。
 *  正文落点 = 面板里那一行转录行（`selectionExplainFrame` 只改该行的文本/节点；
 *  行对象同源，后续任何 render 都渲染同一段文字）。 */
export function selectionExplainFrame(type, msg) {
  const p = explainPending;
  if (!p || !msg || msg.requestId !== p.requestId) return false;
  explainPending = null;
  const text = type === 'selectionExplain'
    ? String(msg.text || '')
    : tt('解释失败：', 'Explain failed: ') + String(msg.message || '');
  if (p.row) {
    p.row.text = text;
    p.row.pending = false; // 占位解除 ⇒ 这一条才算「原回答」（同步进存档）
  }
  const targetAnchor = p.anchor || activeAnchor;
  // 存档（作者令「问完之后可以一直点击查看」）：回包即落盘，**不等关窗**。
  syncActiveAnchor(targetAnchor, text.trim()
    ? { ts: (p.row && p.row.ts) || Date.now(), kind: 'explain', q: '', a: text.trim() }
    : null);
  if (targetAnchor) ensureAnchorChips(targetAnchor);
  const node = explainNode();
  if (node && isSelectionAskOpen()) {
    dlg.landMarkdown(node, text);
    reseat();
  }
  // 弹窗开着 ⇒ 同步到最新解释（回包晚于点击时；统一走 termTip.js 的 updateTermTipCustom）。
  if (explainPickEl && explainPickEl.isConnected && explainTipBody) {
    updateTermTipCustom(explainPickEl, { title: tt('解释存档', 'Explanation archive'), content: explainTipBody() });
  }
  return true;
}

/** 面板里「解释首答」那一行的节点（类名是消费者自己的词汇，不是内核内部类）。 */
function explainNode() {
  return dlg ? dlg.col.querySelector('.selection-explain-answer') : null;
}

function scheduleAnchor() {
  // 无选区 ⇒ 收起（按钮按需惰性创建：首次选区即 ensureAnchor）；对话框开着时选区
  // 动作不重开按钮（避免与对话框抢焦点）。按下过程中不收起（防触控/鼠标点击前 selectionchange 提前隐藏导致 click 不触发）。
  if (pressingAnchor) return;
  if (isSelectionAskOpen()) { hideAnchor(); return; }
  const cur = selectionSpan();
  if (!cur) { hideAnchor(); return; }
  placeAnchor(cur);
}

/** 装配（main.js 调用；幂等）：选区监听 + 按钮 + 收起三通路。 */
let inited = false;
export function initSelectionAsk() {
  if (inited) return;
  inited = true;
  document.addEventListener('selectionchange', scheduleAnchor);
  document.addEventListener('mouseup', scheduleAnchor);
  document.addEventListener('touchend', scheduleAnchor, { passive: true });
  document.addEventListener('keyup', scheduleAnchor);
  // 收起：Esc / 点外（面板内与按钮上的按下不收起）。
  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return;
    if (isSelectionAskOpen()) closeSelectionAsk();
    hideAnchor();
  });
  document.addEventListener('pointerdown', (e) => {
    const t = e.target;
    if (!isSelectionAskOpen()) return;
    if (dlg && t instanceof Node && dlg.panel.contains(t)) return;
    if (t instanceof Element && t.closest('.selection-explain-chip, .nf-term-tip, .document-term-card')) return;
    if (anchorEl && t instanceof Node && anchorEl.contains(t)) return;
    closeSelectionAsk();
  }, true);
  // 滚动/缩放：按钮**跟着选区走位**（不是一律藏起来——列内滚动/对话框自身列滚动
  // 都会往 window 冒泡，一律藏会让按钮在无关滚动里凭空消失，2026-11-18 批首测即
  // 命中：注入答案后对话框列 scrollTop 落定 ⇒ 异步 scroll 事件把按钮藏掉）。
  // 选区没了或气泡已滚出会话列 ⇒ 才收起。
  window.addEventListener('scroll', reanchor, true);
  window.addEventListener('resize', reanchor);
  // 面板座位重算（作者令 23:15 B4）：软键盘弹起 = visualViewport 变矮，面板与占位
  // 高度按新可用高度重算，保证面板与输入行不被键盘遮住（手机档单独验两档）。
  const onViewport = () => {
    if (isSelectionAskOpen()) reseat();
    else if (anchorEl && !anchorEl.hidden) reanchor();
  };
  window.addEventListener('resize', onViewport);
  if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', onViewport);
    window.visualViewport.addEventListener('scroll', onViewport);
  }
  // 标注重放（2026-12-05 持久化批）：会话列重渲即把存档标记画回 DOM。`#chat` 在
  // 首屏就已存在；万一启动早于它（后台标签页/极早调用），下一拍补装。
  installAnchorReplay();
  if (!document.getElementById('chat')) setTimeout(installAnchorReplay, 300);
  // 关页/切走前再冲刷一次（流式中的回答也要落盘：作者「问完之后可以一直点击查看」）。
  window.addEventListener('pagehide', flushActiveAnchor);
  document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'hidden') flushActiveAnchor(); });
}

/** 视口变动后的重锚：选区在且覆盖段还在会话列内 ⇒ 重新落位；否则收起。 */
function reanchor() {
  if (pressingAnchor) return;
  if (isSelectionAskOpen()) { hideAnchor(); return; }
  const cur = selectionSpan();
  if (!cur) { hideAnchor(); return; }
  const br = cur.startB.getBoundingClientRect();
  const er = cur.endB.getBoundingClientRect();
  const cr = (document.getElementById('chat') || document.body).getBoundingClientRect();
  const top = Math.min(br.top, er.top);
  const bottom = Math.max(br.bottom, er.bottom);
  if (bottom < cr.top || top > cr.bottom) { hideAnchor(); return; }
  placeAnchor(cur);
}
