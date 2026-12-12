// convSwipeActions.js — WeChat-style horizontal swipe actions (mark unread/read,
// hide from list, delete with confirmation) + desktop right-click context menu.

import { showPopupMenu } from '../contextMenu.js';
import { getCacheAccount } from '../fmMessageCache.js';
import { key as brandKey } from '../branding.js';
import { resolveHorizontalPriorityAxis } from '../gesture/axisLock.js';
import { authHeaders } from '../flowHelpers.js';
import state from '../state.js';

const LS_MANUAL_UNREAD = brandKey('conv_manual_unread');
const LS_HIDDEN = brandKey('conv_hidden');
const LS_BOT_ARCHIVED = brandKey('bot_session_archived');
const LS_CLEARED_BEFORE = brandKey('conv_cleared_before');
const LS_PINNED = brandKey('conv_pinned');

function readScopedMap(storageKey) {
  const acct = getCacheAccount();
  try {
    const raw = JSON.parse(localStorage.getItem(storageKey) || 'null');
    if (raw && typeof raw === 'object' && raw[acct] && typeof raw[acct] === 'object') {
      return raw[acct];
    }
  } catch { /* ignore */ }
  return {};
}

function writeScopedMap(storageKey, map) {
  const acct = getCacheAccount();
  try {
    let root = {};
    try {
      const parsed = JSON.parse(localStorage.getItem(storageKey) || 'null');
      if (parsed && typeof parsed === 'object') root = parsed;
    } catch { /* ignore */ }
    root[acct] = map;
    localStorage.setItem(storageKey, JSON.stringify(root));
  } catch { /* ignore quota */ }
}

export function convItemKey(kind, id) {
  return `${kind}:${String(id || '')}`;
}

// ── Manual unread ("标为未读 / 标为已读") ─────────────────────────────

export function isManualUnread(itemKey) {
  if (!itemKey) return false;
  const map = readScopedMap(LS_MANUAL_UNREAD);
  return Boolean(map[itemKey]);
}

export function setManualUnread(itemKey, unread) {
  if (!itemKey) return;
  const map = readScopedMap(LS_MANUAL_UNREAD);
  if (unread) map[itemKey] = Date.now();
  else delete map[itemKey];
  writeScopedMap(LS_MANUAL_UNREAD, map);
}

export function clearManualUnread(itemKey) {
  if (!itemKey) return;
  const map = readScopedMap(LS_MANUAL_UNREAD);
  if (itemKey in map) {
    delete map[itemKey];
    writeScopedMap(LS_MANUAL_UNREAD, map);
  }
}

export function replaceManualUnreadLocal(conversationIds = []) {
  const next = {};
  const ts = Date.now();
  for (const cid of conversationIds) {
    if (!cid) continue;
    next[convItemKey('conv', cid)] = ts;
  }
  writeScopedMap(LS_MANUAL_UNREAD, next);
}

// ── Hidden conversations ("不显示") ───────────────────────────────────

export function isConvHidden(itemKey, lastMessageTs = 0) {
  if (!itemKey) return false;
  const map = readScopedMap(LS_HIDDEN);
  const hiddenAt = Number(map[itemKey]) || 0;
  if (!hiddenAt) return false;
  if (lastMessageTs > hiddenAt) {
    delete map[itemKey];
    writeScopedMap(LS_HIDDEN, map);
    return false;
  }
  return true;
}

export function hideConv(itemKey) {
  if (!itemKey) return;
  const map = readScopedMap(LS_HIDDEN);
  map[itemKey] = Date.now();
  writeScopedMap(LS_HIDDEN, map);
}

export function unhideConv(itemKey) {
  if (!itemKey) return;
  const map = readScopedMap(LS_HIDDEN);
  if (itemKey in map) {
    delete map[itemKey];
    writeScopedMap(LS_HIDDEN, map);
  }
}

// ── Archived bot/temp sessions ("归档") ─────────────────────────────────

function updateSessionArchiveInState(sessionId, archived, archivedAt = null) {
  if (!sessionId || !Array.isArray(state.sessions)) return false;
  const sid = String(sessionId);
  let changed = false;
  state.sessions = state.sessions.map((s) => {
    if (!s || s.id !== sid) return s;
    const wasArchived = s.archived === true;
    if (archived) {
      const nextAt = Number(archivedAt) || s.archivedAt || Date.now();
      if (!wasArchived || s.archivedAt !== nextAt) changed = true;
      return { ...s, archived: true, archivedAt: nextAt };
    }
    if (wasArchived || s.archivedAt != null) changed = true;
    return { ...s, archived: false, archivedAt: null };
  });
  return changed;
}

export function isBotSessionArchived(sessionId, sessionObj = null) {
  if (!sessionId) return false;
  const sid = String(sessionId);
  const obj = sessionObj && typeof sessionObj === 'object'
    ? sessionObj
    : (Array.isArray(state.sessions) ? state.sessions.find((s) => s && s.id === sid) : null);
  if (obj && typeof obj.archived === 'boolean') {
    return obj.archived;
  }
  const map = readScopedMap(LS_BOT_ARCHIVED);
  if (Number(map[sid]) > 0) return true;
  // Backward compatibility: migrate/honor legacy conv_hidden entries for sess:<id>
  const hiddenMap = readScopedMap(LS_HIDDEN);
  return Number(hiddenMap[convItemKey('sess', sid)]) > 0;
}

export function archiveBotSession(sessionId, archivedAt = null) {
  if (!sessionId) return;
  const sid = String(sessionId);
  const ts = Number(archivedAt) || Date.now();
  const map = readScopedMap(LS_BOT_ARCHIVED);
  map[sid] = ts;
  writeScopedMap(LS_BOT_ARCHIVED, map);
  unhideConv(convItemKey('sess', sid));
  updateSessionArchiveInState(sid, true, ts);
}

export function unarchiveBotSession(sessionId) {
  if (!sessionId) return false;
  const sid = String(sessionId);
  let changed = false;
  const map = readScopedMap(LS_BOT_ARCHIVED);
  if (sid in map) {
    delete map[sid];
    writeScopedMap(LS_BOT_ARCHIVED, map);
    changed = true;
  }
  const legacyKey = convItemKey('sess', sid);
  const hiddenMap = readScopedMap(LS_HIDDEN);
  if (legacyKey in hiddenMap) {
    delete hiddenMap[legacyKey];
    writeScopedMap(LS_HIDDEN, hiddenMap);
    changed = true;
  }
  if (updateSessionArchiveInState(sid, false, null)) {
    changed = true;
  }
  return changed;
}

export function syncBotArchivedFromSessions(sessions) {
  if (!Array.isArray(sessions)) return;
  const next = {};
  const unarchivedIds = new Set();
  for (const s of sessions) {
    if (!s || !s.id) continue;
    const sid = String(s.id);
    if (s.archived === true) {
      next[sid] = Number(s.archivedAt) || Date.now();
    } else {
      unarchivedIds.add(sid);
    }
  }
  writeScopedMap(LS_BOT_ARCHIVED, next);
  if (unarchivedIds.size > 0) {
    const hiddenMap = readScopedMap(LS_HIDDEN);
    let hiddenChanged = false;
    for (const sid of unarchivedIds) {
      const legacyKey = convItemKey('sess', sid);
      if (legacyKey in hiddenMap) {
        delete hiddenMap[legacyKey];
        hiddenChanged = true;
      }
    }
    if (hiddenChanged) writeScopedMap(LS_HIDDEN, hiddenMap);
  }
}

export async function persistBotSessionArchive(sessionId, archived) {
  if (!sessionId) return null;
  const sid = String(sessionId);
  const action = archived ? 'archive' : 'unarchive';
  try {
    const resp = await fetch(`/api/sessions/${encodeURIComponent(sid)}/${action}`, {
      method: 'POST',
      credentials: 'same-origin',
      headers: authHeaders(),
    });
    if (!resp.ok) return null;
    const data = await resp.json().catch(() => null);
    if (data && typeof data === 'object') {
      const serverArchived = data.archived === true;
      const serverArchivedAt = typeof data.archivedAt === 'number' ? data.archivedAt : null;
      if (serverArchived) archiveBotSession(sid, serverArchivedAt);
      else unarchiveBotSession(sid);
      return data;
    }
    return null;
  } catch {
    return null;
  }
}

// ── Cleared-before watermark ("删除" for friend / group / device) ───────

export function getClearedBeforeTs(itemKey) {
  if (!itemKey) return 0;
  const map = readScopedMap(LS_CLEARED_BEFORE);
  return Number(map[itemKey]) || 0;
}

export function setClearedBeforeTs(itemKey, ts = Date.now()) {
  if (!itemKey) return;
  const map = readScopedMap(LS_CLEARED_BEFORE);
  map[itemKey] = Math.max(Number(map[itemKey]) || 0, Number(ts) || Date.now());
  writeScopedMap(LS_CLEARED_BEFORE, map);
}

export function isClearedBefore(itemKey, msgTs) {
  const cut = getClearedBeforeTs(itemKey);
  if (!cut) return false;
  return (Number(msgTs) || 0) <= cut;
}

// ── Pinned conversations ("置顶 / 取消置顶") ───────────────────────────

export function isConvPinnedLocal(itemKey) {
  if (!itemKey) return false;
  const map = readScopedMap(LS_PINNED);
  return Boolean(map[itemKey]);
}

export function setConvPinnedLocal(itemKey, pinned) {
  if (!itemKey) return;
  const map = readScopedMap(LS_PINNED);
  if (pinned) map[itemKey] = true;
  else delete map[itemKey];
  writeScopedMap(LS_PINNED, map);
}

export function replaceConvPinnedLocal(keys) {
  const map = {};
  for (const k of Array.isArray(keys) ? keys : []) {
    if (k) map[String(k)] = true;
  }
  writeScopedMap(LS_PINNED, map);
}

export function swipeStateSignature() {
  const u = readScopedMap(LS_MANUAL_UNREAD);
  const h = readScopedMap(LS_HIDDEN);
  const a = readScopedMap(LS_BOT_ARCHIVED);
  const c = readScopedMap(LS_CLEARED_BEFORE);
  const p = readScopedMap(LS_PINNED);
  return `${Object.keys(u).sort().join(',')}|${Object.entries(h).map(([k, v]) => `${k}:${v}`).sort().join(',')}|${Object.entries(a).map(([k, v]) => `${k}:${v}`).sort().join(',')}|${Object.entries(c).map(([k, v]) => `${k}:${v}`).sort().join(',')}|${Object.keys(p).sort().join(',')}`;
}

// ── Global single-open swipe state ────────────────────────────────────

let activeOpenRow = null;
let docDismissBound = false;
const swipeIdleListeners = new Set();

export function isSwipeBusy() {
  return Boolean(activeOpenRow && activeOpenRow.isConnected)
    || Boolean(document.querySelector('.conv-swipe-item.is-swiping'));
}

export function onSwipeIdle(fn) {
  if (typeof fn !== 'function') return () => {};
  swipeIdleListeners.add(fn);
  return () => swipeIdleListeners.delete(fn);
}

function notifySwipeIdleIfReady() {
  if (isSwipeBusy()) return;
  for (const fn of [...swipeIdleListeners]) {
    try { fn(); } catch { /* ignore */ }
  }
}

export function closeActiveSwipe(exceptRow = null) {
  if (activeOpenRow && activeOpenRow !== exceptRow) {
    const fn = activeOpenRow.__closeSwipe;
    if (typeof fn === 'function') fn(true);
    activeOpenRow = null;
    notifySwipeIdleIfReady();
  }
}

function ensureDocDismissBound() {
  if (docDismissBound || typeof document === 'undefined') return;
  docDismissBound = true;
  document.addEventListener('pointerdown', (e) => {
    if (!activeOpenRow) return;
    const target = e.target;
    if (target instanceof Node && activeOpenRow.contains(target)) return;
    closeActiveSwipe();
  }, { capture: true, passive: true });
}

export function bindSwipeListContainer(box) {
  if (!box || box.__swipeScrollBound) return;
  box.__swipeScrollBound = true;
  box.addEventListener('scroll', () => {
    if (activeOpenRow) closeActiveSwipe();
  }, { passive: true });
}

// ── Delete confirmation copy & glass dialog ───────────────────────────

function deleteConfirmCopy(deleteKind, title) {
  const label = title ? `「${title}」` : '该会话';
  if (deleteKind === 'bot') {
    return {
      title: `清空 ${label} 的聊天记录？`,
      desc: '将清空该常驻 Bot 的全部聊天记录与对话上下文并从消息列表移除；常驻 Bot 本身（Soul、头像、项目绑定与插件）不会被删除，可随时从联系人重新发起对话。',
      confirmLabel: '确认清空',
    };
  }
  if (deleteKind === 'temp') {
    return {
      title: `删除临时会话 ${label}？`,
      desc: '将永久删除该临时会话及其全部聊天记录，无法恢复。',
      confirmLabel: '确认删除',
    };
  }
  if (deleteKind === 'group') {
    return {
      title: `删除群聊 ${label} 的聊天记录？`,
      desc: '将清空本地聊天记录并从消息列表移除，不会退出该群聊。',
      confirmLabel: '确认删除',
    };
  }
  if (deleteKind === 'device') {
    return {
      title: `删除设备 ${label} 的聊天记录？`,
      desc: '将清空本地消息记录并从消息列表移除，不会解绑该设备。',
      confirmLabel: '确认删除',
    };
  }
  return {
    title: `删除与 ${label} 的聊天记录？`,
    desc: '将清空该好友的聊天记录并从消息列表移除，不会删除好友关系。',
    confirmLabel: '确认删除',
  };
}

export function showDeleteConfirmModal(deleteKind, title, onConfirm) {
  const copy = deleteConfirmCopy(deleteKind, title);
  const overlay = document.createElement('div');
  overlay.className = 'conv-delete-confirm-overlay';
  overlay.setAttribute('role', 'dialog');
  overlay.setAttribute('aria-modal', 'true');

  const card = document.createElement('div');
  card.className = 'conv-delete-confirm-card';

  const h3 = document.createElement('h3');
  h3.className = 'conv-delete-confirm-title';
  h3.textContent = copy.title;

  const p = document.createElement('p');
  p.className = 'conv-delete-confirm-desc';
  p.textContent = copy.desc;

  const btns = document.createElement('div');
  btns.className = 'conv-delete-confirm-actions';

  const cancelBtn = document.createElement('button');
  cancelBtn.type = 'button';
  cancelBtn.className = 'conv-delete-confirm-btn conv-delete-confirm-btn-cancel';
  cancelBtn.textContent = '取消';

  const okBtn = document.createElement('button');
  okBtn.type = 'button';
  okBtn.className = 'conv-delete-confirm-btn conv-delete-confirm-btn-danger';
  okBtn.textContent = copy.confirmLabel;

  const cleanup = () => {
    document.removeEventListener('keydown', onKey);
    overlay.remove();
  };
  const onKey = (e) => {
    if (e.key === 'Escape') {
      e.preventDefault();
      cleanup();
    }
  };
  document.addEventListener('keydown', onKey);

  cancelBtn.addEventListener('click', cleanup);
  overlay.addEventListener('click', (e) => {
    if (e.target === overlay) cleanup();
  });
  okBtn.addEventListener('click', async () => {
    okBtn.disabled = true;
    try {
      await onConfirm?.();
    } finally {
      cleanup();
    }
  });

  btns.append(cancelBtn, okBtn);
  card.append(h3, p, btns);
  overlay.appendChild(card);
  document.body.appendChild(overlay);
  okBtn.focus();
}

// ── Row enhancer: swipe track + 3 action buttons + contextmenu ────────

export function enhanceConvRowSwipe(row, opts) {
  const {
    mode = 'conversation',
    unreadCount = 0,
    pinned = false,
    deleteKind = 'direct',
    deleteLabel = '删除',
    hideLabel = '不显示',
    restoreLabel = '恢复',
    title = '',
    confirmViaModal = mode === 'contact',
    bindContextMenu = mode !== 'contact',
    onTogglePin,
    onToggleRead,
    onPopout,
    onHide,
    onRestore,
    onDelete,
  } = opts || {};
  const isContact = mode === 'contact';
  const isArchive = mode === 'archive';

  ensureDocDismissBound();

  row.classList.add('conv-swipe-item');
  if (isContact) row.classList.add('conv-swipe-item--contact');

  const content = document.createElement('div');
  content.className = 'conv-swipe-content';
  while (row.firstChild) {
    content.appendChild(row.firstChild);
  }

  const actions = document.createElement('div');
  actions.className = 'conv-swipe-actions';
  actions.setAttribute('aria-hidden', 'true');

  const readBtn = document.createElement('button');
  readBtn.type = 'button';
  readBtn.className = 'conv-swipe-btn conv-swipe-btn-read';
  readBtn.dataset.swipeAction = 'toggle-read';
  readBtn.textContent = unreadCount > 0 ? '标为已读' : '标为未读';

  const hideBtn = document.createElement('button');
  hideBtn.type = 'button';
  hideBtn.className = 'conv-swipe-btn conv-swipe-btn-hide';
  hideBtn.dataset.swipeAction = 'hide';
  hideBtn.textContent = hideLabel;

  const restoreBtn = document.createElement('button');
  restoreBtn.type = 'button';
  restoreBtn.className = 'conv-swipe-btn conv-swipe-btn-restore';
  restoreBtn.dataset.swipeAction = 'restore';
  restoreBtn.textContent = restoreLabel;

  const delBtn = document.createElement('button');
  delBtn.type = 'button';
  delBtn.className = 'conv-swipe-btn conv-swipe-btn-delete';
  delBtn.dataset.swipeAction = 'delete';
  delBtn.textContent = deleteLabel;

  const cancelDelBtn = document.createElement('button');
  cancelDelBtn.type = 'button';
  cancelDelBtn.className = 'conv-swipe-btn conv-swipe-btn-cancel';
  cancelDelBtn.dataset.swipeAction = 'cancel-delete';
  cancelDelBtn.textContent = '取消';
  cancelDelBtn.hidden = true;

  const confirmDelBtn = document.createElement('button');
  confirmDelBtn.type = 'button';
  confirmDelBtn.className = 'conv-swipe-btn conv-swipe-btn-confirm-del';
  confirmDelBtn.dataset.swipeAction = 'confirm-delete';
  confirmDelBtn.textContent = deleteKind === 'bot' ? '确认清空' : '确认删除';
  confirmDelBtn.hidden = true;

  if (isContact) {
    actions.append(delBtn);
  } else if (isArchive) {
    actions.append(restoreBtn, delBtn, cancelDelBtn, confirmDelBtn);
  } else {
    actions.append(readBtn, hideBtn, delBtn, cancelDelBtn, confirmDelBtn);
  }
  row.append(content, actions);

  let currentOffset = 0;
  let suppressClickUntil = 0;

  function measureActionsWidth() {
    const w = actions.getBoundingClientRect().width;
    if (w > 0) return Math.floor(w);
    return isContact ? 68 : (isArchive ? 140 : 222);
  }

  function setConfirmMode(on) {
    readBtn.hidden = on;
    hideBtn.hidden = on;
    restoreBtn.hidden = on;
    delBtn.hidden = on;
    cancelDelBtn.hidden = !on;
    confirmDelBtn.hidden = !on;
    row.classList.toggle('is-confirm-delete', on);
  }

  function applyOffset(px, animate) {
    currentOffset = px;
    row.classList.toggle('is-animating', Boolean(animate));
    content.style.transform = `translate3d(${px}px, 0, 0)`;
    const open = px < 0;
    row.classList.toggle('is-open', open);
    actions.setAttribute('aria-hidden', open ? 'false' : 'true');
  }

  function openSwipe() {
    closeActiveSwipe(row);
    activeOpenRow = row;
    const w = measureActionsWidth();
    row.classList.remove('is-swiping');
    applyOffset(-w, true);
  }

  let curUnreadCount = unreadCount;
  let curPinned = pinned;
  let curTitle = title;

  function closeSwipe(animate = true) {
    setConfirmMode(false);
    row.classList.remove('is-swiping');
    applyOffset(0, animate);
    if (activeOpenRow === row) activeOpenRow = null;
    notifySwipeIdleIfReady();
  }

  row.__closeSwipe = closeSwipe;
  row.__openSwipe = openSwipe;
  row.__updateSwipeMeta = (next) => {
    if (!next || typeof next !== 'object') return;
    if ('unreadCount' in next) {
      curUnreadCount = next.unreadCount || 0;
      readBtn.textContent = curUnreadCount > 0 ? '标为已读' : '标为未读';
    }
    if ('pinned' in next) curPinned = Boolean(next.pinned);
    if ('title' in next && typeof next.title === 'string') curTitle = next.title;
  };

  // Button handlers
  readBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    closeSwipe(true);
    onToggleRead?.();
  });

  hideBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    closeSwipe(false);
    onHide?.();
  });

  restoreBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    closeSwipe(false);
    onRestore?.();
  });

  delBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    if (confirmViaModal) {
      closeSwipe(true);
      onDelete?.();
      return;
    }
    setConfirmMode(true);
    const w = measureActionsWidth();
    applyOffset(-w, true);
  });

  cancelDelBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    setConfirmMode(false);
    const w = measureActionsWidth();
    applyOffset(-w, true);
  });

  confirmDelBtn.addEventListener('click', async (e) => {
    e.stopPropagation();
    confirmDelBtn.disabled = true;
    try {
      await onDelete?.();
    } finally {
      closeSwipe(false);
    }
  });

  // Clicking row content while open closes swipe instead of opening conversation
  row.addEventListener('click', (e) => {
    const target = e.target;
    if (target instanceof Node && actions.contains(target)) return;
    if (Date.now() < suppressClickUntil) {
      e.preventDefault();
      e.stopPropagation();
      return;
    }
    if (row.classList.contains('is-open')) {
      e.preventDefault();
      e.stopPropagation();
      closeSwipe(true);
    }
  }, true);

  // Horizontal swipe gesture (Pointer Events + passive:false touchmove lock)
  let pointerId = null;
  let startX = 0;
  let startY = 0;
  let startTime = 0;
  let baseOffset = 0;
  let lock = null; // null | 'horizontal' | 'vertical'
  let captured = false;
  let gesturePointerType = ''; // 手势指针类型（'mouse' ⇒ 走旁路判据，见 axisLock 批注）

  function lockHorizontal(pid) {
    lock = 'horizontal';
    closeActiveSwipe(row);
    row.classList.add('is-swiping');
    row.classList.remove('is-animating');
    if (pid !== null && pid !== undefined && !captured) {
      captured = true;
      try { row.setPointerCapture(pid); } catch { /* ignore */ }
    }
  }

  row.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 && e.pointerType === 'mouse') return;
    if (typeof e.clientX === 'number' && e.clientX <= 24) return;
    const target = e.target;
    if (target instanceof Node && actions.contains(target)) return;
    pointerId = e.pointerId;
    // 指针类型随手势记录（作者 2026-12-12 批 ⑤）：鼠标走 24px/2 倍判据旁路，
    // 6px 手抖不再把点击判成横滑并吞掉。
    gesturePointerType = e.pointerType || '';
    startX = e.clientX;
    startY = e.clientY;
    startTime = Date.now();
    baseOffset = currentOffset;
    lock = null;
    captured = false;
  });

  // 触屏必须通过 non-passive touchmove 抢在浏览器启动原生纵向滚动之前锁定横向
  // 并 preventDefault()，否则 pan-y 容器会发 pointercancel 杀掉横滑。
  row.addEventListener('touchmove', (e) => {
    if (pointerId === null) return;
    if (e.touches && e.touches.length > 1) {
      if (lock === 'horizontal') closeSwipe(true);
      pointerId = null;
      lock = null;
      return;
    }
    if (lock === 'vertical') return;
    const t = e.changedTouches && e.changedTouches[0];
    if (!t) return;
    if (lock === null) {
      const axis = resolveHorizontalPriorityAxis(t.clientX - startX, t.clientY - startY);
      if (axis === 'y') {
        lock = 'vertical';
        pointerId = null;
        return;
      }
      if (axis === 'x') {
        lockHorizontal(null);
      } else {
        return;
      }
    }
    if (lock === 'horizontal' && e.cancelable) {
      e.preventDefault();
    }
  }, { passive: false });

  row.addEventListener('pointermove', (e) => {
    if (pointerId === null || e.pointerId !== pointerId) return;
    const dx = e.clientX - startX;
    const dy = e.clientY - startY;

    if (lock === null) {
      const axis = resolveHorizontalPriorityAxis(dx, dy, { pointerType: gesturePointerType });
      if (axis === 'y') {
        lock = 'vertical';
        pointerId = null;
        return;
      }
      if (axis === 'x') {
        lockHorizontal(e.pointerId);
      } else {
        return;
      }
    }

    if (lock === 'horizontal') {
      if (!captured) {
        captured = true;
        try { row.setPointerCapture(e.pointerId); } catch { /* ignore */ }
      }
      e.preventDefault();
      const maxW = measureActionsWidth();
      let next = baseOffset + dx;
      if (next > 0) next = next * 0.2;
      if (next < -maxW) next = -maxW + (next + maxW) * 0.2;
      currentOffset = next;
      content.style.transform = `translate3d(${next}px, 0, 0)`;
      actions.setAttribute('aria-hidden', next < 0 ? 'false' : 'true');
    }
  });

  function finishPointer(e) {
    if (pointerId === null || e.pointerId !== pointerId) return;
    const wasHorizontal = lock === 'horizontal';
    const dx = e.clientX - startX;
    const dt = Date.now() - startTime;
    pointerId = null;
    lock = null;
    captured = false;
    try {
      if (row.hasPointerCapture(e.pointerId)) row.releasePointerCapture(e.pointerId);
    } catch { /* ignore */ }

    if (!wasHorizontal) return;
    suppressClickUntil = Date.now() + 250;
    const maxW = measureActionsWidth();
    if (e.type === 'pointercancel') {
      if (currentOffset < -maxW * 0.38) {
        openSwipe();
      } else {
        closeSwipe(true);
      }
      return;
    }
    const fastLeft = dx < -28 && dt < 240;
    const fastRight = dx > 28 && dt < 240;
    if (fastRight) {
      closeSwipe(true);
    } else if (fastLeft || currentOffset < -maxW * 0.38) {
      openSwipe();
    } else {
      closeSwipe(true);
    }
  }

  row.addEventListener('pointerup', finishPointer);
  row.addEventListener('pointercancel', finishPointer);

  if (bindContextMenu) {
    // Desktop right-click context menu
    row.addEventListener('contextmenu', (e) => {
      e.preventDefault();
      e.stopPropagation();
      closeActiveSwipe();
      const items = [];
      if (isArchive) {
        items.push({
          label: restoreLabel,
          onClick: () => onRestore?.(),
        });
        items.push({ divider: true });
        items.push({
          label: deleteLabel,
          danger: true,
          onClick: () => showDeleteConfirmModal(deleteKind, curTitle, onDelete),
        });
        showPopupMenu(e.clientX, e.clientY, items);
        return;
      }
      if (onTogglePin) {
        items.push({
          label: curPinned ? '取消置顶' : '置顶',
          onClick: () => onTogglePin(),
        });
      }
      items.push({
        label: curUnreadCount > 0 ? '标为已读' : '标为未读',
        onClick: () => onToggleRead?.(),
      });
      if (onPopout) {
        items.push({ divider: true });
        items.push({
          label: '独立窗口打开',
          onClick: () => onPopout(),
        });
      }
      items.push({
        label: hideLabel,
        onClick: () => onHide?.(),
      });
      items.push({ divider: true });
      items.push({
        label: deleteLabel,
        danger: true,
        onClick: () => showDeleteConfirmModal(deleteKind, curTitle, onDelete),
      });
      showPopupMenu(e.clientX, e.clientY, items);
    });
  }

  return row;
}
