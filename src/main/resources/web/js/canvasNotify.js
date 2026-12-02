// canvasNotify.js — Canvas 通知体系统一 · 宿主层（样张批 · 阶段 1 原型）
//
// canvas-notify-unify 批 · 2026-12-02 · 作者原话（逐字）：
//   「优化一下canvas的通知规则 统一这些通知显示 需要跟按钮这些同层 并且有碰撞
//    体积 做到避免重叠 同时优化和统一通知的样式 使用相同的胶囊毛玻璃悬浮样式」
//
// 规范正文（盘点 / 层 / 槽位 / 碰撞 / 优先级 / 样式）=
// D:/stand-tmp/stand-canvas-notify-unify/Canvas通知体系统一设计__20261202_1100.md。
//
// ── 阶段 1 边界（样张先行，作者点头前不迁移）──────────────────────────────
//   · 本模块是**新增面**：宿主层只在 `?notifyDemo=1` 时挂载（样张/取证专用）；
//     既有通知面（progressPane 失败面、canvas-update-hint、nf-file-conflict、
//     toast、#canvas-persist-alert）零改动。阶段 2 才逐种迁移。
//   · 样张接线 = MutationObserver 把**真实发生**的旧面转译成统一胶囊：旧节点
//     只隐藏不拆除（重试/刷新句柄仍是真节点、真事件），成功后随真实生命周期
//     自然消失 ⇒ 通知随之撤除。转译不是迁移——它不改变任何旧面的行为。
//
// ── 结构（与 css/canvasNotify.css 成对）──────────────────────────────────
//   #canvas-notify-host（absolute inset:0, z:40, pointer-events:none）
//     ├─ .cnx-slot-top     顶槽：锚 = 顶带浮件实测底缘 + 呼吸缝，向下堆
//     └─ .cnx-slot-bottom  底槽：锚 = --canvas-bottom-clearance（单源复用），向上堆
//   通知胶囊 = .cnx-pill（材质 .nf-glass；tone 只换图标+描边）。
//
// 模块纪律：叶子 —— 只 import utils(statusIcon)；不 import canvas / todoStore
// （demo 的 seedTodo 用动态 import，esbuild 分包，零静态环）。

import { statusIcon } from './utils.js';

const HOST_ID = 'canvas-notify-host';

/** 呼吸缝一档（与 --cv-safe-gap 同源值；css 侧 --cnx-gap 同此）。 */
const BREATHE_PX = 8;

/** tone → 槽位与优先级（设计 §4 表）。数值小 = 高优先。 */
const TONE_SPEC = {
  error: { slot: 'top', rank: 0 },
  warn: { slot: 'top', rank: 1 },
  update: { slot: 'top', rank: 2 },
  status: { slot: 'bottom', rank: 3 },
  info: { slot: 'bottom', rank: 4 },
};
/** tone → 图标（lucide kebab 名，与 modal.js TOAST_ICONS 同族词汇）。 */
const TONE_ICONS = {
  error: 'circle-x',
  warn: 'triangle-alert',
  update: 'refresh-cw',
  status: 'circle-alert',
  info: 'circle-alert',
  success: 'circle-check',
};

/** @type {Map<string, {id:string, kind:string, tone:string, el:HTMLElement, count:number, timer:number|null, seq:number}>} */
const records = new Map();
/** 溢出排队（优先级弃低者；槽位空出时按序补位）。 */
const queue = [];
let seq = 0;
let host = null;
let slotTop = null;
let slotBottom = null;
/** 锚点观测面（panel + 顶带浮件；几何变 → 重量锚点）。 */
let anchorWatch = null;

/** 挂宿主层（幂等）。宿主面 = pane 的实际可视容器：桌面 #canvas-panel；
 *  手机层 #canvas-panel 永不显示（navController 收编批），pane 落在
 *  `.mf-cv-host`（position:relative，mobileLayer.css）⇒ 手机挂它——但页面上
 *  可能存在多个（含零尺寸的定心头），挑**装着活动 pane 或任一 pane 且有盒子**
 *  的那个。两个面都不在场 = 返回 null（记账不渲染，下次挂载补）。 */
function ensureHost() {
  let panel = null;
  if (document.body.classList.contains('mobile-layer')) {
    const hosts = [...document.querySelectorAll('.mf-cv-host')];
    panel = hosts.find((el) => el.querySelector('.canvas-tab-pane.active'))
      || hosts.find((el) => el.querySelector('.canvas-tab-pane') && el.getBoundingClientRect().height > 10)
      || hosts[hosts.length - 1]
      || null;
  } else {
    panel = document.getElementById('canvas-panel');
  }
  if (!panel) return null;
  if (!host) {
    host = document.createElement('div');
    host.id = HOST_ID;
    host.setAttribute('role', 'log');
    host.setAttribute('aria-live', 'polite');
    host.setAttribute('aria-label', 'Canvas notifications');
    slotTop = document.createElement('div');
    slotTop.className = 'cnx-slot cnx-slot-top';
    slotBottom = document.createElement('div');
    slotBottom.className = 'cnx-slot cnx-slot-bottom';
    host.append(slotTop, slotBottom);
  }
  if (host.parentElement !== panel) panel.appendChild(host);   // 换宿主面 = 整层搬家（槽/胶囊原样带走）
  watchTopAnchor(panel);
  return host;
}

/** 顶带浮件候选（卡窗内胶囊 + body 级顶行圆钮；手机层 mf-strip 环带 + 悬浮工具条）。 */
function topChromeCandidates(panel) {
  const list = [];
  for (const el of panel.querySelectorAll('.canvas-header')) list.push(el);
  for (const id of ['canvas-head-close', 'deck-fab']) {
    const el = document.getElementById(id);
    if (el) list.push(el);
  }
  for (const el of document.querySelectorAll('.mf-strip, .mf-cv-toolbar')) list.push(el);
  return list;
}

/** 实测顶带底缘 → 写 --cnx-top-anchor（面板坐标系 + 呼吸缝）。 */
function measureTopAnchor(panel) {
  if (!host || !host.isConnected) return;
  const pr = panel.getBoundingClientRect();
  if (!pr.width || !pr.height) return;
  let maxBottom = 0;
  for (const el of topChromeCandidates(panel)) {
    const r = el.getBoundingClientRect();
    if (!r.width || !r.height) continue;
    // 只算与面板横向相交、且确实悬在面板顶部的浮件（body 级钮逐帧跟面板走）。
    const intersectsX = r.right > pr.left && r.left < pr.right;
    const inTopBand = r.top >= pr.top - 80 && r.top < pr.top + pr.height * 0.6;
    if (!intersectsX || !inTopBand) continue;
    maxBottom = Math.max(maxBottom, r.bottom - pr.top);
  }
  const anchor = Math.max(0, Math.round((maxBottom + BREATHE_PX) * 100) / 100);
  host.style.setProperty('--cnx-top-anchor', anchor + 'px');
}

/** 锚点观测：panel 与顶带浮件几何变（标题换行⇒胶囊变高）即重量。幂等。 */
function watchTopAnchor(panel) {
  if (anchorWatch) {
    anchorWatch.ro?.disconnect();
    anchorWatch.mo?.disconnect();
  }
  const st = { ro: null, mo: null, raf: 0, els: [] };
  const run = () => {
    st.raf = 0;
    if (!host || !host.isConnected || !panel.isConnected) { st.ro?.disconnect(); return; }
    measureTopAnchor(panel);
    // 候选集变了（换查看器/两行档钮出现）→ 重挂观测。
    const next = topChromeCandidates(panel);
    const same = next.length === st.els.length && next.every((el, i) => el === st.els[i]);
    if (!same) {
      st.ro.disconnect();
      st.ro.observe(panel, { box: 'border-box' });
      for (const el of next) st.ro.observe(el, { box: 'border-box' });
      st.els = next;
    }
  };
  const schedule = () => { if (!st.raf) st.raf = requestAnimationFrame(run); };
  st.ro = new ResizeObserver(schedule);
  st.mo = new MutationObserver(schedule);
  // subtree childList：顶带浮件可能被换查看器整枝重建（renderCanvasHeader）；
  // rAF 节流后每次只是一轮 getBoundingClientRect，开销有界。
  st.mo.observe(panel, { childList: true, subtree: true });
  st.els = topChromeCandidates(panel);
  st.ro.observe(panel, { box: 'border-box' });
  for (const el of st.els) st.ro.observe(el, { box: 'border-box' });
  measureTopAnchor(panel);
  anchorWatch = st;
}

/** 组一枚胶囊（R5：构建器 + textContent；图标 = statusIcon 同族 SVG）。 */
function buildPill(rec, spec) {
  const pill = document.createElement('div');
  pill.className = 'cnx-pill nf-glass cnx-in';
  pill.dataset.tone = rec.tone;
  pill.dataset.cnxKind = rec.kind;
  pill.dataset.cnxId = rec.id;
  const icon = document.createElement('span');
  icon.className = 'cnx-pill-icon';
  icon.setAttribute('aria-hidden', 'true');
  icon.innerHTML = statusIcon(TONE_ICONS[rec.tone] || TONE_ICONS.info, 15);
  const text = document.createElement('div');
  text.className = 'cnx-pill-text';
  const title = document.createElement('span');
  title.className = 'cnx-pill-title';
  title.textContent = rec.title;
  if (rec.detail) title.title = rec.title + (rec.detail ? ' — ' + rec.detail : '');
  text.appendChild(title);
  if (rec.detail) {
    const detail = document.createElement('span');
    detail.className = 'cnx-pill-detail';
    detail.textContent = rec.detail;
    text.appendChild(detail);
  }
  pill.append(icon, text);
  const count = document.createElement('span');
  count.className = 'cnx-pill-count';
  count.hidden = true;
  pill.appendChild(count);
  for (const act of rec.actions || []) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'cnx-act';
    btn.textContent = act.label;
    if (act.ariaLabel) btn.setAttribute('aria-label', act.ariaLabel);
    btn.addEventListener('click', () => { act.onClick?.(rec.id); });
    pill.appendChild(btn);
  }
  return pill;
}

/** 溢出检查：两槽相遇 ⇒ 顶槽按优先级弃低（error 永不排队），弃低者入队。 */
function reconcileOverflow() {
  if (!host || !host.isConnected) return;
  const panel = host.parentElement;
  const pr = panel.getBoundingClientRect();
  const topPills = [...slotTop.querySelectorAll('.cnx-pill')];
  const bottomBox = slotBottom.getBoundingClientRect();
  // 可用总高 = 面板高 − 底槽占位（底槽空 = 只留呼吸缝）。
  const bottomUsed = bottomBox.height > 0 ? bottomBox.height + BREATHE_PX : BREATHE_PX * 2;
  const avail = Math.max(120, pr.height - bottomUsed);
  // 顶槽自上而下累计（含 gap），放不下的从队尾（最低优先）开始收进队列。
  let used = 0;
  const demote = [];
  for (let i = 0; i < topPills.length; i++) {
    const h = topPills[i].getBoundingClientRect().height;
    if (used + h > avail && i > 0 && topPills[i].dataset.tone !== 'error') demote.push(topPills[i]);
    else used += h + BREATHE_PX;
  }
  // 底槽自身超高（理论罕见）：同为 info/status，从旧到新弃。
  const bottomPills = [...slotBottom.querySelectorAll('.cnx-pill')];
  if (bottomBox.height > pr.height * 0.5) {
    for (let i = 0; i < bottomPills.length - 1; i++) {
      if (bottomBox.height - (demote.includes(bottomPills[i]) ? 0 : bottomPills[i].getBoundingClientRect().height) <= pr.height * 0.5) break;
      demote.push(bottomPills[i]);
    }
  }
  for (const pill of demote) {
    const rec = records.get(pill.dataset.cnxId);
    if (!rec || rec.el.classList.contains('cnx-queued')) continue;
    rec.el.classList.add('cnx-queued');
    queue.push(rec.id);
  }
}

/** 槽位插入序：顶槽 = 优先级升序（高在上）；底槽（column-reverse）= 优先级
 *  降序的 DOM 序（新者贴按钮条，低优先靠按钮带）。 */
function insertPill(rec) {
  const spec = TONE_SPEC[rec.tone] || TONE_SPEC.info;
  const slot = spec.slot === 'top' ? slotTop : slotBottom;
  const rank = spec.rank;
  const sib = [...slot.querySelectorAll('.cnx-pill:not(.cnx-queued)')];
  let before = null;
  for (const el of sib) {
    const other = records.get(el.dataset.cnxId);
    const otherRank = (TONE_SPEC[other?.tone] || TONE_SPEC.info).rank;
    const wins = spec.slot === 'top' ? (otherRank > rank) : (otherRank < rank);
    if (wins) { before = el; break; }
  }
  slot.insertBefore(rec.el, before);
}

/** 发布一条通知（同 kind 未撤 ⇒ 合并计数，标题保留首条）。 */
export function publish(opts) {
  const kind = String(opts.kind || opts.tone || 'info');
  const tone = TONE_SPEC[opts.tone] ? opts.tone : 'info';
  // 同 kind 合并（设计 §3①）：计数 +N，不重复占槽。
  for (const rec of records.values()) {
    if (rec.kind === kind && !rec.el.classList.contains('cnx-queued')) {
      rec.count += 1;
      const badge = rec.el.querySelector('.cnx-pill-count');
      if (badge) { badge.textContent = '+' + (rec.count - 1); badge.hidden = rec.count <= 1; }
      if (opts.autoHideMs) rec.timer = resetAutoHide(rec, opts.autoHideMs);
      return rec.id;
    }
  }
  const id = opts.id || 'cnx-' + (++seq);
  const rec = {
    id, kind, tone,
    title: String(opts.title || ''),
    detail: opts.detail ? String(opts.detail) : '',
    actions: Array.isArray(opts.actions) ? opts.actions : [],
    count: 1,
    timer: null,
    seq: ++seq,
    el: null,
  };
  rec.el = buildPill(rec, TONE_SPEC[tone]);
  records.set(id, rec);
  if (!ensureHost()) return id;   // canvas 面板未就绪：先记账，下次挂载时补渲染
  insertPill(rec);
  if (opts.autoHideMs) rec.timer = resetAutoHide(rec, opts.autoHideMs);
  reconcileOverflow();
  return id;
}

function resetAutoHide(rec, ms) {
  if (rec.timer) clearTimeout(rec.timer);
  return setTimeout(() => dismiss(rec.id), ms);
}

/** 撤一条（幂等）；撤后从队列按序补位。 */
export function dismiss(id) {
  const rec = records.get(id);
  if (!rec) return;
  if (rec.timer) { clearTimeout(rec.timer); rec.timer = null; }
  rec.el.remove();
  records.delete(id);
  // 补位：队列 FIFO，放得下就回来。
  while (queue.length) {
    const nid = queue[0];
    const nrec = records.get(nid);
    if (!nrec) { queue.shift(); continue; }
    nrec.el.classList.remove('cnx-queued');
    queue.shift();
    reconcileOverflow();
    if (nrec.el.classList.contains('cnx-queued')) break;   // 仍放不下 ⇒ 停
  }
}

/** 撤某 kind 的全部（条件消除型通知的收口）。 */
export function dismissKind(kind) {
  for (const rec of [...records.values()]) if (rec.kind === kind) dismiss(rec.id);
}

/** 读数面（样张取证：包围盒零相交断言用）。 */
export function geometrySnapshot() {
  if (!host || !host.isConnected) return null;
  const grab = (el) => {
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) };
  };
  return {
    topAnchor: host.style.getPropertyValue('--cnx-top-anchor') || null,
    bottomClearance: getComputedStyle(document.documentElement).getPropertyValue('--canvas-bottom-clearance').trim() || null,
    host: grab(host),
    slotTop: grab(slotTop),
    slotBottom: grab(slotBottom),
    pills: [...document.querySelectorAll('.cnx-pill')].map((el) => ({
      id: el.dataset.cnxId, kind: el.dataset.cnxKind, tone: el.dataset.tone,
      queued: el.classList.contains('cnx-queued'), rect: grab(el),
    })),
  };
}

// ── 样张接线（阶段 1 专用；阶段 2 换成逐种迁移后整段退役）──────────────────
// `?notifyDemo=1` 才安装：MutationObserver 盯 #canvas-content 里真实出现的
// 旧通知面，转译成统一胶囊。旧节点只隐藏（display:none）不拆——动作句柄仍
// 指向真节点真事件；旧面被真实生命周期移除（replaceChildren/refreshFileTab）
// 时通知随之撤除。真实面行为零改动。

/** @type {Map<HTMLElement, string>} 旧面节点 → 通知 id */
const translated = new Map();

function hideSource(el) { el.style.setProperty('display', 'none'); }

function translateErrorBox(box) {
  if (translated.has(box)) return;
  hideSource(box);
  // 面板结构（progressPane.renderProgressFailure）：box = .canvas-error[data-nf-error]
  //   > [首 div = 分型原因一句, .nf-error-subject = 文件名, button[data-nf-retry]]。
  const msg = (box.children[0] || box).textContent?.trim() || '';
  const subject = box.querySelector('.nf-error-subject')?.textContent?.trim() || '';
  const retryBtn = box.querySelector('[data-nf-retry]');
  const id = publish({
    kind: 'load-error', tone: 'error',
    title: msg, detail: subject,
    actions: retryBtn ? [{ label: retryBtn.textContent || '重试', ariaLabel: retryBtn.getAttribute('aria-label') || undefined, onClick: () => retryBtn.click() }] : [],
  });
  translated.set(box, id);
}

function translateUpdateHint(chip) {
  if (translated.has(chip)) return;
  hideSource(chip);
  const text = chip.querySelector('.canvas-update-hint-text')?.textContent?.trim() || chip.textContent?.trim() || '';
  const nowBtn = chip.querySelector('.canvas-update-hint-refresh');
  const id = publish({
    kind: 'file-update', tone: 'update',
    title: text,
    actions: nowBtn ? [{ label: nowBtn.textContent || '', onClick: () => nowBtn.click() }] : [],
  });
  translated.set(chip, id);
}

function translateConflictBar(bar) {
  if (translated.has(bar)) return;
  hideSource(bar);
  const text = bar.querySelector('.nf-file-conflict-text')?.textContent?.trim() || bar.textContent?.trim() || '';
  const keepBtn = bar.querySelector('.nf-file-conflict-keep');
  const reloadBtn = bar.querySelector('.nf-file-conflict-reload');
  const actions = [];
  if (keepBtn) actions.push({ label: keepBtn.textContent || '', onClick: () => keepBtn.click() });
  if (reloadBtn) actions.push({ label: reloadBtn.textContent || '', onClick: () => reloadBtn.click() });
  const id = publish({ kind: 'file-conflict', tone: 'warn', title: text, actions });
  translated.set(bar, id);
}

function watchTranslatedPane() {
  // 观察面 = pane 的实际容器：桌面 #canvas-content；手机层 pane 被收编进
  // .mf-cv-host（navController），#canvas-content 不再是它们的父 ⇒ 盯实际在场者。
  // 样张批简化：2s 幂等重绑兜容器换宿主（手机↔桌面收编回流）；阶段 2 正式化时
  // 换成宿主收口事件驱动。
  const pick = () => document.querySelector('.mf-cv-host') || document.getElementById('canvas-content');
  let obs = null;
  let watching = null;
  const scan = () => {
    for (const [node, id] of [...translated]) {
      if (!node.isConnected) { translated.delete(node); dismiss(id); }
    }
    if (!watching) return;
    for (const box of watching.querySelectorAll('.canvas-error[data-nf-error]')) translateErrorBox(box);
    for (const chip of watching.querySelectorAll('.canvas-update-hint')) translateUpdateHint(chip);
    for (const bar of watching.querySelectorAll('.nf-file-conflict')) translateConflictBar(bar);
  };
  const bind = () => {
    const root = pick();
    if (!root || (obs && watching === root)) return;
    obs?.disconnect();
    obs = new MutationObserver(scan);
    obs.observe(root, { childList: true, subtree: true });
    watching = root;
    scan();
  };
  bind();
  setInterval(bind, 2000);
}

/** 样张场景 (e)：夹具待办 1 条（todoStore.__seed，既有夹具口，零真源写）。 */
async function seedTodoDemo() {
  const m = await import('./todoStore.js');
  m.todoStore.__seed({
    itemList: [{ id: 'cnx-demo-1', tagId: null, name: '样张待办：核对通知样张', detail: '', priority: 0, completed: false }],
  });
}

/** 安装样张接线（canvas.js initCanvas 顶部调用；无 ?notifyDemo=1 时零动作）。 */
export function initCanvasNotifyDemo() {
  const flagged = /(?:^|[?&])notifyDemo=1(?:&|$)/.test(location.search);
  const api = { publish, dismiss, dismissKind, geometrySnapshot, seedTodo: seedTodoDemo, ensureHost };
  /** @type {any} */ (window).__canvasNotify = api;
  if (!flagged) return;
  ensureHost();
  watchTranslatedPane();
}
