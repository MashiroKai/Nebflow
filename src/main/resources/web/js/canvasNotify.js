// canvasNotify.js — Canvas 通知体系统一 · 宿主层（阶段 2 常态化）
//
// canvas-notify-unify 批 · 2026-12-02 · 作者原话（逐字）：
//   「优化一下canvas的通知规则 统一这些通知显示 需要跟按钮这些同层 并且有碰撞
//    体积 做到避免重叠 同时优化和统一通知的样式 使用相同的胶囊毛玻璃悬浮样式」
//
// 规范正文（盘点 / 层 / 槽位 / 碰撞 / 优先级 / 样式）=
// D:/stand-tmp/stand-canvas-notify-unify/Canvas通知体系统一设计__20261202_1100.md。
//
// ── 结构（与 css/canvasNotify.css 成对）──────────────────────────────────
//   #canvas-notify-host（absolute inset:0, z:40, pointer-events:none）
//     ├─ .cnx-slot-top     顶槽：锚 = 顶带浮件实测底缘 + 呼吸缝，向下堆
//     └─ .cnx-slot-bottom  底槽：锚 = --canvas-bottom-clearance（单源复用），向上堆
//   通知胶囊 = .cnx-pill（材质 .nf-glass；tone 只换图标+描边）。
//
// 模块纪律：叶子 —— 只 import utils(statusIcon)；不 import canvas / todoStore。

import { statusIcon } from './utils.js';
import { setHtmlTree } from './dom.js';
import { t } from './i18n.js';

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
  success: { slot: 'bottom', rank: 4 },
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

/** @type {Map<string, {id:string, kind:string, tone:string, paneEl:HTMLElement|null, el:HTMLElement, count:number, items:Array<{title:string, detail:string, actions:Array<any>}>, timer:number|null, seq:number}>} */
const records = new Map();
/** 溢出排队（优先级弃低者；槽位空出时按序补位）。 */
const queue = [];
/** 登记表变更订阅（几何消费面：diff 胶囊座位随提示条挂/撤让位）。 */
const changeListeners = new Set();
let seq = 0;
let host = null;
let slotTop = null;
let slotBottom = null;
/** 锚点观测面（panel + 顶带浮件；几何变 → 重量锚点）。 */
let anchorWatch = null;
/** 同 kind 合并展开浮层（全局单例，点击计数徽标切换）。 */
let mergePopover = null;
let mergePopoverRecId = null;

/** 挂宿主层（幂等）。宿主面 = pane 的实际可视容器：桌面 #canvas-panel；
 *  手机层 #canvas-panel 永不显示（navController 收编批），pane 落在
 *  `.mf-cv-host`（position:relative，mobileLayer.css）⇒ 手机挂它——但页面上
 *  可能存在多个（含零尺寸的定心头），挑**装着活动 pane 或任一 pane 且有盒子**
 *  的那个。两个面都不在场 = 返回 null（记账不渲染，下次挂载补）。 */
export function ensureHost() {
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
    syncPaneVisibility();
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
  // subtree childList + class：顶带浮件重建与页签 .active 切换都会触发重测与显隐同步。
  st.mo.observe(panel, { childList: true, subtree: true, attributes: true, attributeFilter: ['class'] });
  st.els = topChromeCandidates(panel);
  st.ro.observe(panel, { box: 'border-box' });
  for (const el of st.els) st.ro.observe(el, { box: 'border-box' });
  measureTopAnchor(panel);
  anchorWatch = st;
}

function closeMergePopover() {
  if (mergePopover) mergePopover.hidden = true;
  mergePopoverRecId = null;
}

function renderMergePopoverContent(rec) {
  if (!mergePopover) {
    mergePopover = document.createElement('div');
    mergePopover.className = 'cnx-merge-popover nf-glass';
    mergePopover.setAttribute('role', 'dialog');
    mergePopover.setAttribute('aria-label', 'Merged notifications');
    mergePopover.hidden = true;
    document.addEventListener('pointerdown', (e) => {
      if (!mergePopover || mergePopover.hidden) return;
      const target = /** @type {Node|null} */ (e.target);
      if (mergePopover.contains(target)) return;
      if (target instanceof Element && target.closest('.cnx-pill-count')) return;
      closeMergePopover();
    });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && mergePopover && !mergePopover.hidden) closeMergePopover();
    });
  }
  mergePopover.replaceChildren();
  for (const item of rec.items) {
    const row = document.createElement('div');
    row.className = 'cnx-merge-item';
    const text = document.createElement('div');
    text.className = 'cnx-merge-item-text';
    const tEl = document.createElement('span');
    tEl.className = 'cnx-merge-item-title';
    tEl.textContent = item.title;
    text.appendChild(tEl);
    if (item.detail) {
      const dEl = document.createElement('span');
      dEl.className = 'cnx-merge-item-detail';
      dEl.textContent = item.detail;
      text.appendChild(dEl);
    }
    row.appendChild(text);
    for (const act of item.actions || []) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'cnx-act';
      btn.textContent = act.label;
      btn.addEventListener('click', () => {
        closeMergePopover();
        act.onClick?.(rec.id);
      });
      row.appendChild(btn);
    }
    mergePopover.appendChild(row);
  }
}

function toggleMergePopover(rec, anchorEl) {
  if (mergePopover && !mergePopover.hidden && mergePopoverRecId === rec.id) {
    closeMergePopover();
    return;
  }
  renderMergePopoverContent(rec);
  const parent = host || document.body;
  if (mergePopover.parentElement !== parent) parent.appendChild(mergePopover);
  mergePopover.hidden = false;
  mergePopoverRecId = rec.id;
  const r = anchorEl.getBoundingClientRect();
  const slot = rec.slot || TONE_SPEC[rec.tone]?.slot || 'top';
  mergePopover.style.left = Math.max(12, Math.min(window.innerWidth - 240, r.left - 160)) + 'px';
  if (slot === 'bottom') {
    mergePopover.style.top = 'auto';
    mergePopover.style.bottom = Math.max(12, window.innerHeight - r.top + 8) + 'px';
  } else {
    mergePopover.style.bottom = 'auto';
    mergePopover.style.top = Math.min(window.innerHeight - 120, r.bottom + 8) + 'px';
  }
}

function applyAttrs(el, attrs) {
  if (!attrs) return;
  for (const [k, v] of Object.entries(attrs)) {
    if (v === undefined || v === null) continue;
    el.setAttribute(k, String(v));
  }
}

/** 组一枚胶囊（R5：构建器 + textContent；图标 = statusIcon 同族 SVG）。 */
function buildPill(rec, opts) {
  const pill = document.createElement('div');
  pill.className = 'cnx-pill nf-glass cnx-in' + (opts.extraClass ? ' ' + opts.extraClass : '');
  pill.dataset.tone = rec.tone;
  pill.dataset.cnxKind = rec.kind;
  pill.dataset.cnxId = rec.id;
  applyAttrs(pill, opts.attrs);
  const icon = document.createElement('span');
  icon.className = 'cnx-pill-icon';
  icon.setAttribute('aria-hidden', 'true');
  setHtmlTree(icon, statusIcon(TONE_ICONS[rec.tone] || TONE_ICONS.info, 15));
  const text = document.createElement('div');
  text.className = 'cnx-pill-text';
  const title = document.createElement('span');
  title.className = 'cnx-pill-title';
  title.textContent = rec.title;
  if (rec.detail) title.title = rec.title + ' — ' + rec.detail;
  text.appendChild(title);
  if (rec.detail) {
    const detail = document.createElement('span');
    detail.className = 'cnx-pill-detail';
    detail.textContent = rec.detail;
    text.appendChild(detail);
  }
  pill.append(icon, text);
  const count = document.createElement('button');
  count.type = 'button';
  count.className = 'cnx-pill-count';
  count.hidden = true;
  count.setAttribute('aria-label', 'Show merged notifications');
  count.addEventListener('click', () => { toggleMergePopover(rec, count); });
  pill.appendChild(count);
  for (const act of rec.actions || []) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'cnx-act' + (act.extraClass ? ' ' + act.extraClass : '');
    btn.textContent = act.label;
    if (act.ariaLabel) btn.setAttribute('aria-label', act.ariaLabel);
    applyAttrs(btn, act.attrs);
    btn.addEventListener('click', () => { act.onClick?.(rec.id); });
    pill.appendChild(btn);
  }
  return pill;
}

/** 同步所有绑定了 paneEl 的胶囊显隐（关闭页签自动撤除，非当前页签隐藏）。 */
function syncPaneVisibility() {
  let changed = false;
  for (const rec of [...records.values()]) {
    if (!rec.paneEl) continue;
    if (!rec.paneEl.isConnected) {
      dismiss(rec.id);
      changed = true;
      continue;
    }
    const active = rec.paneEl.classList.contains('active');
    const wasInactive = rec.el.classList.contains('cnx-inactive');
    if (wasInactive === active) {
      rec.el.classList.toggle('cnx-inactive', !active);
      changed = true;
    }
  }
  if (changed) reconcileOverflow();
}

/** 页签切换时由 canvas.js 显式调用，立即同步并重算锚点。 */
export function syncActivePane(activePaneEl) {
  if (activePaneEl) ensureHost();
  syncPaneVisibility();
  if (host && host.parentElement) measureTopAnchor(host.parentElement);
}

/** 溢出检查：两槽相遇 ⇒ 顶槽按优先级弃低（error 永不排队），弃低者入队。 */
function reconcileOverflow() {
  if (!host || !host.isConnected) return;
  const panel = host.parentElement;
  const pr = panel.getBoundingClientRect();
  const topPills = [...slotTop.querySelectorAll('.cnx-pill:not(.cnx-inactive)')];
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
  const bottomPills = [...slotBottom.querySelectorAll('.cnx-pill:not(.cnx-inactive)')];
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
  const slotName = rec.slot || spec.slot;
  const slot = slotName === 'top' ? slotTop : slotBottom;
  const rank = spec.rank;
  const sib = [...slot.querySelectorAll('.cnx-pill:not(.cnx-queued)')];
  let before = null;
  for (const el of sib) {
    const other = records.get(el.dataset.cnxId);
    const otherRank = (TONE_SPEC[other?.tone] || TONE_SPEC.info).rank;
    const wins = slotName === 'top' ? (otherRank > rank) : (otherRank < rank);
    if (wins) { before = el; break; }
  }
  slot.insertBefore(rec.el, before);
}

/** 发布一条通知（同 kind + 同 paneEl 未撤 ⇒ 合并计数与浮层条目，标题保留首条）。 */
export function publish(opts) {
  const kind = String(opts.kind || opts.tone || 'info');
  const tone = TONE_SPEC[opts.tone] ? opts.tone : 'info';
  const slotName = (opts.slot === 'top' || opts.slot === 'bottom') ? opts.slot : (TONE_SPEC[tone]?.slot || 'top');
  const paneEl = opts.paneEl || null;
  const item = {
    title: String(opts.title || ''),
    detail: opts.detail ? String(opts.detail) : '',
    actions: Array.isArray(opts.actions) ? opts.actions : [],
  };
  // 同 kind 合并（设计 §3①）：计数 +N，不重复占槽，条目收进展开浮层。
  for (const rec of records.values()) {
    if (rec.kind === kind && rec.paneEl === paneEl && !rec.el.classList.contains('cnx-queued')) {
      rec.count += 1;
      rec.items.push(item);
      const badge = rec.el.querySelector('.cnx-pill-count');
      if (badge instanceof HTMLElement) { badge.textContent = '+' + (rec.count - 1); badge.hidden = rec.count <= 1; }
      if (mergePopover && !mergePopover.hidden && mergePopoverRecId === rec.id) {
        renderMergePopoverContent(rec);
      }
      if (opts.autoHideMs) rec.timer = resetAutoHide(rec, opts.autoHideMs);
      return rec.id;
    }
  }
  const id = opts.id || 'cnx-' + (++seq);
  const rec = {
    id, kind, tone, slot: slotName, paneEl,
    title: item.title,
    detail: item.detail,
    actions: item.actions,
    items: [item],
    count: 1,
    timer: null,
    seq: ++seq,
    el: null,
  };
  rec.el = buildPill(rec, opts);
  if (paneEl && (!paneEl.isConnected || !paneEl.classList.contains('active'))) {
    rec.el.classList.add('cnx-inactive');
  }
  records.set(id, rec);
  if (!ensureHost()) return id;   // canvas 面板未就绪：先记账，下次挂载时补渲染
  insertPill(rec);
  if (opts.autoHideMs) rec.timer = resetAutoHide(rec, opts.autoHideMs);
  reconcileOverflow();
  emitChange();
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
  if (mergePopoverRecId === id) closeMergePopover();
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
  emitChange();
}

/** 撤某 kind 的全部（若传 paneEl 则只撤该页签下的该 kind）。 */
export function dismissKind(kind, paneEl = undefined) {
  for (const rec of [...records.values()]) {
    if (rec.kind !== kind) continue;
    if (paneEl !== undefined && rec.paneEl !== paneEl) continue;
    dismiss(rec.id);
  }
}

/** 查询某 kind 当前是否仍在场（若传 paneEl 则限定该页签）。 */
export function hasNotice(kind, paneEl = undefined) {
  for (const rec of records.values()) {
    if (rec.kind !== kind) continue;
    if (paneEl !== undefined && rec.paneEl !== paneEl) continue;
    return true;
  }
  return false;
}

/**
 * 某 kind 的在场胶囊**元素**（若传 paneEl 则限定该页签）；无 ⇒ `null`。
 *
 * 给几何消费面读真实 rect 用（缺陷 2，2026-12-11）：胶囊由 [[ensureHost]] 挂
 * `#canvas-notify-host`（桌面 `#canvas-panel` / 手机 `.mf-cv-host`），**永不是
 * `.canvas-tab-pane` 的子元素** —— 消费面按 DOM 结构（`pane.querySelector(':scope >
 * …')`）找它必然落空，只有本登记表知道「哪颗胶囊属于哪个页签」。判据单源留在本模块
 * （`records`），消费面不再自建第二套查找。
 * `kind` 支持传 `extraClass`（如 `'canvas-update-hint'`）：发布方把该串挂在胶囊
 * class 上，按它认领等价且不必让消费面知道 kind 字面。
 */
export function noticeElement(kind, paneEl = undefined) {
  for (const rec of records.values()) {
    if (paneEl !== undefined && rec.paneEl !== paneEl) continue;
    const isKind = rec.kind === kind;
    const hasClass = rec.el instanceof Element && rec.el.classList.contains(kind);
    if (!isKind && !hasClass) continue;
    return rec.el instanceof Element && rec.el.isConnected ? rec.el : null;
  }
  return null;
}

/**
 * 订阅「胶囊在场集合变更」（挂/撤/换宿主）。回调在 DOM 落地**之后**同步跑，
 * 消费面可立即读真实 rect。返回退订函数（组件拆除必须调用，防泄漏）。
 *
 * 存在理由（缺陷 2 同批）：胶囊不在 `.canvas-tab-pane` 内，页签级 MutationObserver
 * 观测不到它 ⇒ 座位重算失去触发源（原先靠「提示条是 pane 子元素」的假设）。
 * 判据单源仍在本模块（`records` 是唯一事实），消费面不自建第二套监听。
 */
export function onNoticeChange(cb) {
  if (typeof cb !== 'function') return () => {};
  changeListeners.add(cb);
  return () => { changeListeners.delete(cb); };
}

function emitChange() {
  for (const cb of [...changeListeners]) {
    try { cb(); } catch { /* 消费面异常不得反噬通知面 */ }
  }
}

/**
 * Canvas 渲染器 / 查看器统一错误与提示出口（单点收口）：
 *  - `.canvas-tab-pane` 页签内一律经 `#canvas-notify-host`（.cnx-pill.nf-glass）
 *    顶槽/底槽发布，自动避让顶栏浮标胶囊与底栏浮钮，禁止落文档流 `.canvas-error`；
 *  - 非 `.canvas-tab-pane` 容器（如独立探针页）复用同一 `buildPill` 形态并挂 `.cv-safe-pad`。
 * @param {HTMLElement|null|undefined} paneEl
 * @param {{ kind?: string, tone?: string, title?: string, detail?: string, actions?: Array<any>, attrs?: Record<string, string>, clearPane?: boolean }} [opts]
 * @returns {string|null}
 */
export function renderCanvasError(paneEl, opts = {}) {
  const kind = String(opts.kind || 'viewer-error');
  const tone = TONE_SPEC[opts.tone || 'error'] ? (opts.tone || 'error') : 'error';
  const title = String(opts.title || '');
  const detail = opts.detail ? String(opts.detail) : '';
  const actions = Array.isArray(opts.actions) ? opts.actions : [];
  const attrs = opts.attrs || { 'data-nf-error': '1' };
  const clearPane = opts.clearPane !== false;

  if (paneEl && !paneEl.isConnected) return null;
  if (paneEl && clearPane) {
    paneEl.replaceChildren();
  }
  if (paneEl && paneEl.classList?.contains('canvas-tab-pane')) {
    dismissKind(kind, paneEl);
    return publish({ kind, tone, title, detail, paneEl, attrs, actions });
  }
  if (paneEl) {
    const wrap = document.createElement('div');
    wrap.className = 'cv-safe-pad cnx-inline-wrap';
    const rec = {
      id: 'cnx-inline-' + (++seq),
      kind,
      tone,
      slot: 'top',
      paneEl,
      title,
      detail,
      actions,
      items: [{ title, detail, actions }],
      count: 1,
      timer: null,
      seq,
      el: null,
    };
    const pill = buildPill(rec, { attrs });
    wrap.appendChild(pill);
    paneEl.appendChild(wrap);
    return rec.id;
  }
  return publish({ kind, tone, title, detail, paneEl: null, attrs, actions });
}

// ── 逃逸哨兵（防泄露 · 2026-12-11 通知路径统一治理）──────────────────────────
const ESCAPE_NOTICE_TOKEN_RE = /(^|-)(toast|snackbar|banner|notif|notification|notice)(-|$)/;
const ESCAPE_WHITELIST_CLASSES = new Set([
  // 宿主自家
  'cnx-pill', 'cnx-inline-wrap', 'cnx-slot', 'cnx-slot-top', 'cnx-slot-bottom', 'cnx-merge-popover',
  // progressPane
  'nf-progress-pane', 'canvas-loading', 'canvas-loading-spinner', 'pdf-loading',
  // 内容型 UI / 状态带 / 屏幕阅读器隐形区（不算通知）
  'monaco-aria-container', 'monaco-save-blocked',
  'reader-chrome', 'reader-topbar', 'reader-status', 'reader-footer', 'reader-progress',
  'takeover-viewport', 'live-banner-strip', 'live-banner-watch', 'live-banner-human',
  'live-banner-left', 'live-banner-right', 'live-banner-dot', 'live-banner-meta',
  'live-banner-disconnected', 'cu-banner-text',
  'fcv-headpill', 'nf-dv-title',
]);

/** @type {WeakMap<HTMLElement, { observer: MutationObserver, counts: Map<string, number> }>} */
const escapeGuards = new WeakMap();

/** @param {Element} el */
function isWhitelistedEscapeNode(el) {
  if (el.id === HOST_ID || el.closest('#' + HOST_ID)) return true;
  if (el.hasAttribute('data-cv-hint') || el.hasAttribute('data-save-blocked')) return true;
  if (el.closest('.cnx-pill, .cnx-inline-wrap, .nf-progress-pane, .reader-chrome, .takeover-viewport')) return true;
  for (const cls of el.classList) {
    if (ESCAPE_WHITELIST_CLASSES.has(cls)) return true;
  }
  return false;
}

/**
 * @param {Element} el
 * @param {HTMLElement} paneEl
 * @returns {{ source: string, escapeType: string } | null}
 */
function classifyEscapedNotice(el, paneEl) {
  if (el.hasAttribute('data-cnx-escaped') || isWhitelistedEscapeNode(el)) return null;
  if (
    el.classList.contains('monaco-banner')
    || el.classList.contains('banner-widget')
    || (el.classList.contains('banner') && Boolean(el.closest('.monaco-editor')))
  ) {
    return { source: 'monaco', escapeType: 'banner' };
  }
  if (
    el.classList.contains('notifications-toasts')
    || el.classList.contains('notification-toast-container')
    || el.classList.contains('notification-toast')
    || el.classList.contains('notifications-center')
  ) {
    return { source: 'monaco', escapeType: 'toast' };
  }
  const viewerSource = paneEl.dataset?.type || 'viewer';
  if (el.classList.contains('notice-card') || el.classList.contains('nf-toast') || el.hasAttribute('data-nf-notice')) {
    return { source: viewerSource, escapeType: 'notice' };
  }
  for (const cls of el.classList) {
    if (ESCAPE_NOTICE_TOKEN_RE.test(cls)) {
      return { source: viewerSource, escapeType: 'notice' };
    }
  }
  return null;
}

/**
 * @param {Element} root
 * @param {HTMLElement} paneEl
 * @param {{ observer: MutationObserver, counts: Map<string, number> }} guard
 */
function handleEscapedSubtree(root, paneEl, guard) {
  const hit = classifyEscapedNotice(root, paneEl);
  if (hit) {
    const htmlEl = /** @type {HTMLElement} */ (root);
    htmlEl.style.setProperty('display', 'none', 'important');
    htmlEl.setAttribute('data-cnx-escaped', '1');
    htmlEl.setAttribute('aria-hidden', 'true');
    const key = `${hit.source}:${hit.escapeType}`;
    const count = (guard.counts.get(key) || 0) + 1;
    guard.counts.set(key, count);
    // 审计仅记录来源/类型/计数等元数据，严禁读取或转发任何文档正文内容。
    console.warn('[canvasNotify:escape-guard]', {
      source: hit.source,
      escapeType: hit.escapeType,
      count,
      tag: root.tagName.toLowerCase(),
      classes: [...root.classList].slice(0, 6),
    });
    const kind = `escape-guard-${hit.source}-${hit.escapeType}`;
    dismissKind(kind, paneEl);
    publish({
      kind,
      tone: 'info',
      slot: 'top',
      title: t('canvas.escapeGuardNotice', { source: hit.source, count: String(count) }),
      paneEl,
      autoHideMs: 6000,
    });
    return;
  }
  if (!isWhitelistedEscapeNode(root) && root.children && root.children.length > 0) {
    for (const child of root.children) {
      handleEscapedSubtree(child, paneEl, guard);
    }
  }
}

/**
 * 为 `.canvas-tab-pane` 挂载轻量逃逸哨兵（MutationObserver），拦截白名单外的
 * 通知型注入：隐藏原面 + console 审计 + 经统一宿主仅以元数据补发。
 * 幂等；tab 销毁时必须调用 `unwatchPaneNotifyEscape(paneEl)` 断开防内存泄漏。
 * @param {HTMLElement|null|undefined} paneEl
 * @returns {boolean}
 */
export function watchPaneNotifyEscape(paneEl) {
  if (!(paneEl instanceof HTMLElement)) return false;
  if (escapeGuards.has(paneEl)) return true;
  /** @type {{ observer: MutationObserver, counts: Map<string, number> }} */
  const guard = {
    observer: null,
    counts: new Map(),
  };
  const observer = new MutationObserver((mutations) => {
    if (!paneEl.isConnected) {
      unwatchPaneNotifyEscape(paneEl);
      return;
    }
    for (const m of mutations) {
      for (const node of m.addedNodes) {
        if (node instanceof Element) {
          handleEscapedSubtree(node, paneEl, guard);
        }
      }
    }
  });
  guard.observer = observer;
  escapeGuards.set(paneEl, guard);
  observer.observe(paneEl, { childList: true, subtree: true });
  for (const child of paneEl.children) {
    handleEscapedSubtree(child, paneEl, guard);
  }
  return true;
}

/**
 * 断开 `.canvas-tab-pane` 的逃逸哨兵 MutationObserver（防内存泄漏）。
 * @param {HTMLElement|null|undefined} paneEl
 */
export function unwatchPaneNotifyEscape(paneEl) {
  if (!(paneEl instanceof HTMLElement)) return;
  const guard = escapeGuards.get(paneEl);
  if (!guard) return;
  guard.observer.disconnect();
  escapeGuards.delete(paneEl);
}

/** 读数面（回归 spec：包围盒零相交断言用）。 */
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
    pills: /** @type {HTMLElement[]} */ ([...document.querySelectorAll('.cnx-pill')]).map((el) => ({
      id: el.dataset.cnxId, kind: el.dataset.cnxKind, tone: el.dataset.tone,
      queued: el.classList.contains('cnx-queued'),
      inactive: el.classList.contains('cnx-inactive'),
      rect: grab(el),
    })),
  };
}

/** 初始化 Canvas 通知宿主层（canvas.js initCanvas 顶部常态调用）。 */
export function initCanvasNotify() {
  const api = {
    publish, dismiss, dismissKind, hasNotice, renderCanvasError,
    syncActivePane, geometrySnapshot, ensureHost,
    watchPaneNotifyEscape, unwatchPaneNotifyEscape,
  };
  /** @type {any} */ (window).__canvasNotify = api;
  ensureHost();
}
