// modal.js — Modal dialog management: new session, delete session
// (The agent editor modal was retired 2026-09-06 with the panel capability
// sections — per-agent editing lives in the Canvas detail tab, agentManager.js.)

import state from './state.js';
import { nfIconEl } from './iconButtons.js';
import { sendWs } from './ws.js';
import { t } from './i18n.js';
// ⑤ 中文输入收归（作者裁定 2026-09-12）：组字判定唯一来源 = imeGuard.js。
import { bindImeGuard, isImeComposing } from './imeGuard.js';
import { statusIcon } from './utils.js';
// 弹窗退场批（作者令 2026-10-31②）：手机层通用确认族铺满屏 + 左上返回——
// 返回语义 = 取消（与 Esc/遮罩点击同腿）。桌面零变化。
import { mobileSheetBack } from './mobile/popSheet.js';
// keyboard-first 一期（2026-11-01）：确认/删除/新建会话/冲突五种模态统一入层栈 ——
// 打开时落焦进模态、Tab 在模态内首尾相接、关闭后回焦到触发元素。接线点选在
// bindModalSheetBack()（六个打开路径的共同尾部，且都在 classList.add('on') 之后）
// 与 hideModals()（唯一关闭路径），因此**调用方零改动**。
import { pushLayer } from './focusTrap.js';
import {
  publish as publishCanvasNotify,
  dismiss as dismissCanvasNotify,
  ensureHost as ensureCanvasNotifyHost,
} from './canvasNotify.js';

// ---------- Session Modals ----------
// 控制台单实例批（2026-10-27）：接管模态（#takeover-box，takeoverModal.js 持渲染）
// 在场时，全局关闭钩子（Escape / 遮罩点击 / hideModals）必须绕行——强制二选一是
// 互斥权的裁决点，不可被全局钩子误收。DOM 在场判别 = 零模块耦合（modal.js ←
// takeoverModal.js 反向 import 会成环）。
function takeoverBlocking() {
  const box = document.getElementById('takeover-box');
  // 在场判别按 inline display 非空且非 none（形态无关）——卡片家族批（2026-11-01）
  // 起面板为 .nfc 家族卡（css/cards.css flex 列），显式值已 'block'→'flex'，
  // 本判别不再耦合具体形态字面量。
  const d = box && box.style.display;
  return !!box && d !== 'none' && d !== '';
}

export function showNewSessionModal() {
  const { modalBox, deleteBox, modalInput, modalOverlay } = state.dom;
  deleteBox.style.display = 'none';
  modalBox.style.display = 'block';
  modalInput.value = '';
  modalOverlay.classList.add('on');
  bindModalSheetBack(); // 弹窗退场批：跨档重排后补注左上返回（幂等）
  setTimeout(() => modalInput.focus(), 50);
}

/** @type {import('./focusTrap.js').Layer|null} */
let modalLayer = null;

export function hideModals() {
  if (takeoverBlocking()) return; // 接管模态在场：不让全局关闭路径摘它的面
  // 关闭≠执行（人工取消确认批 2026-11-28）：Esc / 返回 / 遮罩 / 左上关闭都只走本函数，
  // 它**绝不**执行待确认回调；因此这里必须把悬空账本一起清空——此前不清，
  // 一次「Esc 取消」之后 pendingConfirmCallback 仍挂着，随后任何**无关**弹窗
  // （删除会话 / 批量删除）点确认会先命中它，把上一个动作错发出去
  // （取消智能体的错杀族：确认钮杀的是别的目标或已关闭的那次请求）。
  pendingConfirmCallback = null;
  pendingAltCallback = null;
  const onDismiss = pendingConfirmDismiss;
  pendingConfirmDismiss = null;
  state.dom.modalOverlay.classList.remove('on');
  // keyboard-first 一期：出栈即回焦（触发元素还在文档里就原样还给它；
  // 已被重渲摘掉则按 id 在新树里找，见 focusTrap.popLayer）。
  const l = modalLayer;
  modalLayer = null;
  if (l) l.release();
  onDismiss?.();
}

/**
 * 模态入层栈（幂等）：只在遮罩处于 on 态时生效，重复调用不叠层。
 * 落焦到遮罩容器本身而非首个控件 —— 确认类模态若默认落焦在确认钮上，
 * 一个 Enter 就会执行破坏性动作；容器承接焦点后第一次 Tab 才进第一个控件。
 * @returns {void}
 */
function armModalTrap() {
  const overlay = state.dom.modalOverlay;
  if (!overlay || !overlay.classList.contains('on')) return;
  if (modalLayer) return;
  modalLayer = pushLayer(overlay, { name: 'modal' });
}

export async function confirmNewSession() {
  const { modalInput } = state.dom;
  const name = modalInput.value.trim();
  hideModals();
  if (!name) return;
  const { getTargetAgent, getCurrentFolderId } = await import('./sidebar.js');
  const payload = {type: 'createSession', name, agentName: getTargetAgent()};
  const folderId = getCurrentFolderId();
  if (folderId) payload.folderId = folderId;
  sendWs(payload);
}

// ---------- Inline New Session ----------
export async function startInlineNewSession() {
  const sessionList = state.dom.sessionList;
  if (sessionList.querySelector('.new-session-input')) return;
  const { getTargetPath, getTargetAgent, getCurrentFolderId } = await import('./sidebar.js');
  if (sessionList.querySelector('.new-session-input')) return;
  const folderId = getCurrentFolderId();
  const targetPath = getTargetPath(folderId) || t('path.root');
  const wrapper = document.createElement('div');
  wrapper.className = 'session-item';
  wrapper.style.flexDirection = 'column';
  wrapper.style.alignItems = 'stretch';
  wrapper.style.gap = '2px';
  const pathLabel = document.createElement('div');
  pathLabel.className = 'creation-path';
  pathLabel.style.width = '100%';
  pathLabel.textContent = targetPath + ' >';
  wrapper.appendChild(pathLabel);
  const input = document.createElement('input');
  input.className = 'new-session-input';
  input.type = 'text';
  input.placeholder = t('session.namePlaceholder');
  input.style.cssText = 'width:100%;background:var(--color-frame-input-bg);border:1px solid var(--color-frame-input-border);border-radius:var(--ds-radius-chip);padding:var(--ds-space-1h) var(--ds-space-inline-x);color:var(--color-frame-input-text);font-size:var(--ds-fs-body);font-family:inherit;outline:none;';
  wrapper.appendChild(input);
  sessionList.prepend(wrapper);
  input.focus();
  const finish = () => {
    const name = input.value.trim();
    wrapper.remove();
    if (name) {
      const payload = { type: 'createSession', name, agentName: getTargetAgent() };
      if (folderId) payload.folderId = folderId;
      sendWs(payload);
    }
  };
  input.addEventListener('blur', finish);
  bindImeGuard(input);
  input.addEventListener('keydown', (e) => {
    if (isImeComposing(e, input)) return; // ⑤ 组字期间交还输入法
    if (e.key === 'Enter') {
      e.preventDefault(); input.blur();
    }
    if (e.key === 'Escape') { input.value = ''; input.blur(); }
  });
}

// --- Delete modal ---
let pendingBatchDelete = false;
let pendingFolderDelete = false;
let pendingFolderDeleteId = null;

export function showDeleteModal(sessionId, sessionName) {
  const { modalBox, deleteBox, deleteTitle, deleteMsg, deleteConfirmBtn, modalOverlay } = state.dom;
  modalBox.style.display = 'none';
  deleteBox.style.display = 'block';
  deleteTitle.textContent = t('delete.sessionTitle');
  deleteMsg.textContent = t('delete.sessionMsg', { name: sessionName });
  // Label reset on the sibling open path — see showConfirm's confirmLabel note
  // (a custom label from the social unbind flow must never leak into here).
  resetDeleteBoxLabels();
  state.pendingDeleteId = sessionId;
  pendingBatchDelete = false;
  pendingFolderDelete = false;
  modalOverlay.classList.add('on');
  bindModalSheetBack(); // 弹窗退场批：跨档重排后补注左上返回（幂等）
}

export function showBatchDeleteModal() {
  const { modalBox, deleteBox, deleteTitle, deleteMsg, modalOverlay } = state.dom;
  modalBox.style.display = 'none';
  deleteBox.style.display = 'block';
  deleteTitle.textContent = t('delete.batchTitle');
  const count = state.selectedSessionIds.size;
  deleteMsg.textContent = t('delete.batchMsg', { count, s: count > 1 ? 's' : '' });
  state.pendingDeleteId = null;
  pendingBatchDelete = true;
  pendingFolderDelete = false;
  resetDeleteBoxLabels(); // 人工取消确认批：定制文案（confirmLabel / keepLabel）不残留
  modalOverlay.classList.add('on');
  bindModalSheetBack(); // 弹窗退场批：跨档重排后补注左上返回（幂等）
}

export function showDeleteFolderModal(folderId, folderName) {
  const { modalBox, deleteBox, deleteTitle, deleteMsg, modalOverlay } = state.dom;
  modalBox.style.display = 'none';
  deleteBox.style.display = 'block';
  deleteTitle.textContent = t('delete.folderTitle');
  deleteMsg.textContent = t('delete.folderMsg', { name: folderName });
  pendingFolderDelete = true;
  pendingFolderDeleteId = folderId;
  pendingBatchDelete = false;
  state.pendingDeleteId = null;
  resetDeleteBoxLabels(); // 人工取消确认批：定制文案（confirmLabel / keepLabel）不残留
  modalOverlay.classList.add('on');
  bindModalSheetBack(); // 弹窗退场批：跨档重排后补注左上返回（幂等）
}

// --- Generic confirm dialog ---
// Reuses #delete-box for any yes/no confirmation.
let pendingConfirmCallback = null;
let pendingConfirmDismiss = null;

/** Optional third-action callback for #delete-alt — reset on every open
 *  (same no-residue discipline as pendingConfirmCallback). */
let pendingAltCallback = null;

/**
 * 确认宿是否真的可以弹（人工取消闸的失败关闭判据，2026-11-28 续验）。
 * 只看引用不够：宿主被从文档里摘掉后 state.dom.deleteBox 仍是那个**游离**元素，
 * 往它身上写文案不会报错，但屏幕上什么都没有——「弹过」是假象。故要求已接入文档。
 */
export function canShowConfirm() {
  const box = state.dom?.deleteBox;
  return !!box && box.isConnected;
}

/**
 * 摘掉一枚**可能已挂上**的待确认账本（失败关闭用）。
 * 只摘自己那枚：别人的账本不动；不摘的话，一次「打开途中抛错」的确认会留在账上，
 * 下一个无关弹窗点确认时把它补发出去（跨目标误取消的同一族）。
 * @param {Function} cb 要摘的回调（与挂账时同一引用）
 * @returns {boolean} 是否确实摘掉
 */
export function disarmConfirm(cb) {
  if (!cb || pendingConfirmCallback !== cb) return false;
  pendingConfirmCallback = null;
  return true;
}

/**
 * #delete-box 两枚动作钮的文案复位——每个打开路径**先复位再定制**（与下方
 * confirmLabel 既有纪律同一把闸）：上一轮弹窗写下的自定义文案绝不留到下一次。
 * keepLabel（保留/返回键）为新入口，同款纪律；缺省回落到 i18n.js 的静态绑定
 * （delete-cancel → modal.cancel），即既有无定制弹窗的逐字形态。
 */
function resetDeleteBoxLabels() {
  const confirmBtn = state.dom?.deleteConfirmBtn;
  if (confirmBtn) confirmBtn.textContent = t('modal.deleteConfirm');
  const keepBtn = document.getElementById('delete-cancel');
  if (keepBtn) keepBtn.textContent = t('modal.cancel');
}

/**
 * Show a Stand-styled confirmation dialog.
 * @param {string} title — dialog title
 * @param {string} message — dialog body text
 * @param {Function} onConfirm — called when user clicks Confirm
 * @param {object} [opts] 可选项 { tone?: 'danger'|'neutral', confirmLabel?: string,
 *   alt?: { label: string, onAlt: Function } } —
 *   'neutral'（可逆动作，如项目归档）→ 确认钮走 glass-control 中性材质
 *   （#delete-box.confirm-neutral）；默认 'danger' 保留红色语义。
 *   confirmLabel（social-fix-confirm 2026-10-09，社交面板解绑流）：本次确认钮的
 *   文案（如「解除绑定」）。每个打开路径都会重设按钮文案——下方与 showDeleteModal
 *   各自回落到 modal.deleteConfirm，定制文案绝不残留到下一次弹窗。
 *   alt（卸载批 2026-10-29，插件面板卸载流「仅停用」腿）：可选**第三动作**钮
 *   （#delete-alt，中性材质、确认钮左侧）；缺省 = hidden 属性收起（既有两键形态
 *   逐字不变）。与 confirmLabel 同款纪律：每个打开路径都重设（显隐 + 文案 +
 *   回调），定制态绝不残留到下一次弹窗。
 *   keepLabel（人工取消确认批 2026-11-28）：本次「保留/返回」键（#delete-cancel）的
 *   文案——「取消」一词在「取消智能体」的语境里两义（取消动作 / 撤销对话框），
 *   所以该族入口把此键写明为「保留」。缺省 = 既有 modal.cancel 逐字不变。
 *   focus: 'keep' ⇒ 开窗焦点落在保留/返回键（作者令：「默认焦点为保留/返回」）。
 *   缺省仍是遮罩容器（既有确认类的防误触口径：首个 Enter 不执行破坏性动作）。
 */
export function showConfirm(title, message, onConfirm, opts = {}) {
  const { modalBox, deleteBox, deleteTitle, deleteMsg, deleteConfirmBtn, modalOverlay } = state.dom || {};
  if (!deleteBox) {
    // 既有口径（其它确认流）：没有弹窗就当场执行，动作绝不因为少一个宿主而丢失。
    // 失败关闭（opts.failClosed）：没问过用户 ⇒ **绝不**代执行，交由调用方给可见提示。
    if (!opts.failClosed) onConfirm?.();
    return false;
  }
  // 部分 DOM 缺失不该让「打开确认」整条抛出去（文案/容器逐个判在不在）。
  if (modalBox) modalBox.style.display = 'none';
  deleteBox.style.display = 'block';
  if (deleteTitle) deleteTitle.textContent = title;
  if (deleteMsg) deleteMsg.textContent = message;
  pendingConfirmCallback = onConfirm;
  pendingConfirmDismiss = opts.onDismiss || null;
  pendingBatchDelete = false;
  pendingFolderDelete = false;
  state.pendingDeleteId = null;
  deleteBox.classList.toggle('confirm-neutral', opts.tone === 'neutral');
  resetDeleteBoxLabels(); // 上一轮的定制文案先清（confirmLabel / keepLabel 同款纪律）
  if (deleteConfirmBtn) deleteConfirmBtn.textContent = opts.confirmLabel || t('modal.deleteConfirm');
  const keepBtn = document.getElementById('delete-cancel');
  if (keepBtn && opts.keepLabel) keepBtn.textContent = opts.keepLabel;
  const altBtn = document.getElementById('delete-alt');
  if (altBtn) {
    pendingAltCallback = opts.alt?.onAlt || null;
    altBtn.textContent = opts.alt?.label || '';
    altBtn.hidden = !opts.alt;
    altBtn.onclick = () => {
      const cb = pendingAltCallback;
      pendingAltCallback = null;
      pendingConfirmDismiss = null;
      hideModals();
      cb?.();
    };
  }
  if (modalOverlay) modalOverlay.classList.add('on');
  bindModalSheetBack(); // 弹窗退场批：跨档重排后补注左上返回（幂等）
  // 默认焦点 = 保留/返回（须在 armModalTrap 落焦之后覆盖；SDK 的 initial 通道只在
  // 首次入层生效，这里显式补一次即两种栈情形都成立）。Esc / 返回 / 遮罩仍走
  // hideModals —— 只关不发。
  if (opts.focus === 'keep' && keepBtn) keepBtn.focus({ preventScroll: true });
  return true; // 真的开出来了（失败关闭调用方据此判「问过用户没有」）
}

// --- Drop conflict dialog (external file drag-in, VS Code parity) ---
// A 3-choice dialog (Replace / Keep Both / Cancel) reusing #modal-overlay and
// the shared glass-card + button families (modal.css groups #conflict-box with
// #delete-box). No new tokens; replace keeps the danger style, keep-both/cancel
// the neutral style. The stack never nests under showConfirm/showDeleteModal:
// each close resets its own callback and hides the overlay via hideModals().
let conflictCallbacks = null;

/**
 * Show the drag-in conflict dialog.
 * @param {string} title — dialog title (generic, e.g. 'Replace')
 * @param {string} message — body (carries the conflicting name)
 * @param {{ onReplace?: Function, onKeepBoth?: Function, onCancel?: Function }} [cbs]
 */
export function showConflict(title, message, cbs = {}) {
  const { modalBox, deleteBox, modalOverlay } = state.dom;
  const box = document.getElementById('conflict-box');
  if (!box) { cbs.onCancel?.(); return; }
  modalBox.style.display = 'none';
  deleteBox.style.display = 'none';
  document.getElementById('conflict-title').textContent = title;
  document.getElementById('conflict-msg').textContent = message;
  conflictCallbacks = cbs;
  box.style.display = 'block';
  modalOverlay.classList.add('on');
  bindModalSheetBack(); // 弹窗退场批：跨档重排后补注左上返回（幂等）
}

/** Reset the conflict dialog to a never-shown state (no overlay flash). */
function hideConflict() {
  const box = document.getElementById('conflict-box');
  if (box) box.style.display = 'none';
  conflictCallbacks = null;
}

/** Invoke a conflict action and close the overlay. */
function resolveConflict(action) {
  const cb = conflictCallbacks;
  hideConflict();
  hideModals();
  if (!cb) return;
  if (action === 'replace') cb.onReplace?.();
  else if (action === 'keepboth') cb.onKeepBoth?.();
  else cb.onCancel?.();
}

// --- Generic toast notification ---
// 2026-09-03 glass redesign (author ruling): type semantics moved from the
// color accent strip to a leading glyph icon (color-only distinction; glyph
// colors live in modal.css). Signature and lifecycle unchanged — callers
// keep passing (message, type).
// ui-status-redesign（盘点 #26 / D 组，S7 全站归一）：「✕/!/✓」文本字形 → lucide
// 真图标（circle-x / circle-alert / circle-check，currentColor——色仍由 modal.css
// 的类型档 token 给出，JS 串零硬编码色值）。
// ui-status-redesign（盘点 #26 / D 组，S7 全站归一）：「✕/!/✓」文本字形 → lucide
// 真图标（circle-x / circle-alert / circle-check，currentColor——色仍由 modal.css
// 的类型档 token 给出，JS 串零硬编码色值）。
// 图标不带语义色类——颜色由下方 modal.css 类型档（.nebflow-toast-*）经
// currentColor 继承给出，避免 st-err/st-ok 直涂覆盖类型档。
//
// notice-unify 批（2026-11-18，作者令「形成 lint 检查…统一到 2-3 种风格和类型的
// 通知」）：本函数 = **全站唯一的瞬时提示源**（通知族「toast」型；另两型 =
// notificationBanner 的常驻横幅、就地 inline 提示）。视觉配方只写在 css/modal.css
// 一处，调用方只声明**类型**（error/info/success）与**形状开关**（closable / hint /
// action），不再各自写样式。任何第二份 toast 类名（原 cfg-toast / fm-modal-toast /
// delegate-archive-toast）已并回本函数，由 scripts/check-notice-unify.mjs 钉死：
// 出现第四种风格或内联手写通知样式即红。类型档固定三种——形状开关不改类型数。
const TOAST_ICONS = { error: 'circle-x', info: 'circle-alert', success: 'circle-check' };
/** Toast 语义类型白名单（新增第四种 → check-notice-unify 报红）。 */
export const TOAST_TYPES = ['error', 'info', 'success'];
const MAX_TOASTS = 3;
/** @type {Map<string, { toast: HTMLElement, count: number, countEl: HTMLElement, timer: any, durationMs: number, dismiss: (immediate?: boolean) => void }>} */
const activeToasts = new Map();

function ensureToastStack() {
  let stack = /** @type {HTMLElement|null} */ (document.querySelector('.nebflow-toast-stack'));
  if (!stack) {
    stack = document.createElement('div');
    stack.className = 'nebflow-toast-stack';
    stack.setAttribute('role', 'status');
    stack.setAttribute('aria-live', 'polite');
    stack.setAttribute('aria-atomic', 'false');
    document.body.appendChild(stack);
  }
  return stack;
}

/**
 * Show a brief Stand-styled toast notification — the single transient-notice source.
 * @param {string} message — text to display
 * @param {string} [type] severity class: 'error' (default) | 'info' | 'success'
 * @param {object} [opts] shape switches (do not change the type count):
 *   closable (boolean) — 延长停留至 8s（所有 toast 均自带紧凑关闭钮，可手动关闭）;
 *   hint (string) — 次级一行的**可执行下一步**（例如「请关闭其他控制台窗口后重试」）;
 *   closeLabel (string) — 关闭钮的 aria-label;
 *   action ({label, onClick}) — 正文列里的动作钮（如「撤销」）。
 */
export function showToast(message, type = 'error', opts = {}) {
  const kind = TOAST_TYPES.includes(type) ? type : 'info';
  const useCanvasNotify = document.body.classList.contains('canvas-open')
    && (!document.body.classList.contains('mobile-layer') || !!document.querySelector('.mobile-page[data-page="canvas"].live'))
    && ensureCanvasNotifyHost();
  if (useCanvasNotify) {
    const actions = [];
    if (opts.action && opts.action.label) {
      actions.push({
        label: opts.action.label,
        onClick: (id) => { dismissCanvasNotify(id); opts.action.onClick?.(); },
      });
    }
    if (opts.closable) {
      actions.push({
        label: '×',
        ariaLabel: opts.closeLabel || 'Dismiss',
        onClick: (id) => { dismissCanvasNotify(id); },
      });
    }
    publishCanvasNotify({
      kind: 'toast-' + kind,
      tone: kind,
      slot: 'bottom',
      title: message,
      detail: opts.hint || '',
      actions,
      autoHideMs: opts.closable ? 8000 : 4000,
    });
    return;
  }

  const stack = ensureToastStack();
  const msgText = String(message ?? '');
  const dedupKey = `${kind}::${msgText}::${opts.hint || ''}`;
  const durationMs = opts.closable ? 8000 : 4000;

  // Dedup/throttle: merge identical active toast, bump counter, reset timer.
  const existing = !opts.action ? activeToasts.get(dedupKey) : null;
  if (existing && existing.toast.isConnected) {
    existing.count += 1;
    existing.countEl.textContent = `×${existing.count}`;
    existing.countEl.hidden = false;
    if (existing.timer) clearTimeout(existing.timer);
    existing.timer = setTimeout(() => existing.dismiss(), existing.durationMs);
    stack.appendChild(existing.toast);
    return;
  }

  // Cap visible stack at MAX_TOASTS (evict oldest first).
  while (activeToasts.size >= MAX_TOASTS) {
    const oldest = activeToasts.values().next().value;
    if (!oldest) break;
    oldest.dismiss(true);
  }

  const rich = !!(opts.hint || opts.action);
  const toast = document.createElement('div');
  toast.className = 'nebflow-toast nebflow-toast-' + kind + (rich ? ' nebflow-toast-rich' : '');
  const icon = document.createElement('span');
  icon.className = 'nebflow-toast-icon';
  icon.setAttribute('aria-hidden', 'true');
  icon.innerHTML = statusIcon(TOAST_ICONS[kind], 15);
  const msg = document.createElement('span');
  msg.className = 'nebflow-toast-msg';
  msg.textContent = msgText;

  const countEl = document.createElement('span');
  countEl.className = 'nebflow-toast-count';
  countEl.hidden = true;

  /** 退场单点：定时器与亲手关闭共用。 */
  let timer = null;
  let dismissed = false;
  const dismiss = (immediate = false) => {
    if (dismissed) return;
    dismissed = true;
    if (timer) { clearTimeout(timer); timer = null; }
    if (activeToasts.get(dedupKey)?.toast === toast) {
      activeToasts.delete(dedupKey);
    }
    if (immediate) {
      toast.remove();
      return;
    }
    toast.classList.remove('show');
    setTimeout(() => toast.remove(), 220);
  };

  /** @type {Node[]} */
  const content = [icon];
  if (rich) {
    const body = document.createElement('div');
    body.className = 'nebflow-toast-body';
    body.append(msg);
    if (opts.hint) {
      const hint = document.createElement('span');
      hint.className = 'nebflow-toast-hint';
      hint.textContent = opts.hint;
      body.append(hint);
    }
    if (opts.action && opts.action.label) {
      const act = document.createElement('button');
      act.type = 'button';
      act.className = 'nebflow-toast-action';
      act.textContent = opts.action.label;
      act.onclick = () => { dismiss(); opts.action.onClick?.(); };
      body.append(act);
    }
    content.push(body);
  } else {
    content.push(msg);
  }
  content.push(countEl);

  const close = document.createElement('button');
  close.type = 'button';
  close.className = 'nebflow-toast-close ds-close-btn';
  close.setAttribute('aria-label', opts.closeLabel || 'Dismiss');
  const closeIc = nfIconEl('delete', 12);
  if (closeIc) close.replaceChildren(closeIc);
  close.onclick = () => dismiss();
  content.push(close);

  toast.append(...content);
  activeToasts.set(dedupKey, { toast, count: 1, countEl, timer: null, durationMs, dismiss });
  stack.appendChild(toast);
  requestAnimationFrame(() => toast.classList.add('show'));
  const entry = activeToasts.get(dedupKey);
  timer = setTimeout(() => dismiss(), durationMs);
  if (entry) entry.timer = timer;
}

export function confirmDeleteSession() {
  // Generic confirm callback takes priority
  if (pendingConfirmCallback) {
    const cb = pendingConfirmCallback;
    pendingConfirmCallback = null;
    pendingConfirmDismiss = null;
    hideModals();
    cb();
    return;
  }
  if (pendingBatchDelete) {
    pendingBatchDelete = false;
    hideModals();
    import('./sidebar.js').then(({ batchDeleteSelected }) => batchDeleteSelected());
    return;
  }
  if (pendingFolderDelete) {
    pendingFolderDelete = false;
    const fid = pendingFolderDeleteId;
    pendingFolderDeleteId = null;
    hideModals();
    if (fid) import('./sidebar.js').then(({ deleteFolder }) => deleteFolder(fid));
    return;
  }
  const id = state.pendingDeleteId;
  state.pendingDeleteId = null;
  hideModals();
  if (id) deleteSession(id);
}

function deleteSession(sessionId) {
  sendWs({type: 'deleteSession', sessionId});
}

// ---------- Agent Modal ----------
// Retired 2026-09-06 (tool-face retirement batch): #agent-modal DOM, the
// showAgentModal/hideAgentModal flow and the updateAgentTools write-back are
// gone. System-prompt editing for agents happens in the Canvas detail tab
// (agentManager.js) via the same updateAgentSystemPrompt WS command.

// ---------- Init all modal handlers ----------
export function initModals() {
  const {
    modalCancel, modalConfirm, modalInput,
    deleteCancelBtn, deleteConfirmBtn, modalOverlay
  } = state.dom;

  // New session — inline input instead of modal (button removed in single-session
  // architecture; guarded in case it reappears).
  const newSessionBtn = document.getElementById('new-session-btn');
  if (newSessionBtn) newSessionBtn.onclick = startInlineNewSession;
  modalCancel.onclick = hideModals;
  document.getElementById('modal-close')?.addEventListener('click', () => modalCancel.click());
  modalConfirm.onclick = confirmNewSession;
  bindImeGuard(modalInput); // ⑤ 元素级组字登记（判定见下方 keydown）
  modalInput.onkeydown = (e) => {
    if (isImeComposing(e, modalInput)) return;
    if (e.key === 'Enter') {
      e.preventDefault(); confirmNewSession();
    }
    if (e.key === 'Escape') hideModals();
  };

  // Delete session
  deleteCancelBtn.onclick = hideModals;
  document.getElementById('delete-close')?.addEventListener('click', () => deleteCancelBtn.click());
  deleteConfirmBtn.onclick = confirmDeleteSession;

  // Drop conflict dialog — a conflict box open is always dismissed as Cancel
  // (never as Replace) when the user clicks the overlay or presses Escape.
  const conflictBox = document.getElementById('conflict-box');
  if (conflictBox) {
    const bindConflictBtn = (sel, action) => {
      const b = conflictBox.querySelector(sel);
      if (b) b.onclick = () => resolveConflict(action);
    };
    bindConflictBtn('#conflict-cancel', 'cancel');
    document.getElementById('conflict-close')?.addEventListener('click', () => document.getElementById('conflict-cancel')?.click());
    bindConflictBtn('#conflict-keep-both', 'keepboth');
    bindConflictBtn('#conflict-replace', 'replace');
  }

  // Modal overlay click-to-close. If the conflict box is visible, clicking the
  // overlay closes it as Cancel (must not strand a pending import).
  modalOverlay.onclick = (e) => {
    if (e.target !== modalOverlay) return;
    if (takeoverBlocking()) return; // 接管模态：遮罩点击不关闭（强制二选一）
    if (conflictCallbacks) resolveConflict('cancel');
    else hideModals();
  };

  // Escape: conflict open → Cancel; otherwise close whichever modal is up.
  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return;
    if (takeoverBlocking()) return; // 接管模态：Escape 不关闭（强制二选一）
    if (conflictCallbacks) resolveConflict('cancel');
    else hideModals();
  });

  // Expose session modal helpers for sidebar cross-module usage
  window.__showDeleteModal = showDeleteModal;
  window.__showConfirm = showConfirm;
  window.__showToast = showToast;
  /** @type {any} */ (window).__showConflict = showConflict;
  bindModalSheetBack();
}

// 弹窗退场批：#modal-overlay 左上返回（取消语义；接管模态在场 = 无返回语义，
// 强制二选一不被全局关闭路径误收——与 Esc/遮罩守卫同一判据）。show 路径
// 重复调用补注：跨档重排（桌面→手机层）后 initModals 那次注入不在场
// （mobileSheetBack 非手机层直接不注入，桌面 DOM 零变化）。
function bindModalSheetBack() {
  armModalTrap(); // keyboard-first 一期：六个打开路径的共同尾部 = 模态层入口
  mobileSheetBack(state.dom.modalOverlay, () => {
    if (takeoverBlocking()) return;
    if (conflictCallbacks) resolveConflict('cancel');
    else hideModals();
  });
}
