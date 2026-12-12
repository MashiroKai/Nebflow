import state, { uiBridge } from './state.js';
import { deviceScopedKey } from './deviceScope.js';
import { EVENTS } from './events.js';
import { botEnabled } from './featureFlags.js';
import { authHeaders } from './flowHelpers.js';
import { toPreviewPlainText } from './chat/previewPlainText.js';

const STORAGE_KEY = 'session_unread_counts';
const DEDUP_LIMIT = 500;
const countedDedupKeys = new Set();
const countedDedupOrder = [];
const locallyIncrementedBotSids = new Set();
let visibilityHooked = false;

function markDedup(key) {
  if (!key) return true;
  if (countedDedupKeys.has(key)) return false;
  countedDedupKeys.add(key);
  countedDedupOrder.push(key);
  if (countedDedupOrder.length > DEDUP_LIMIT) {
    const oldest = countedDedupOrder.shift();
    if (oldest) countedDedupKeys.delete(oldest);
  }
  return true;
}

export function isBotSessionId(sid) {
  if (!sid || typeof sid !== 'string') return false;
  if (sid.startsWith('bot-sess-')) return true;
  if (Array.isArray(state.sessions)) {
    const s = state.sessions.find((item) => item && item.id === sid);
    if (s && s.sessionKind === 'bot') return true;
  }
  return false;
}

export function isBotSessionFocused(sid) {
  if (!sid || state.activeSessionId !== sid) return false;
  if (typeof document !== 'undefined') {
    if (document.visibilityState === 'hidden') return false;
    const mainEl = document.getElementById('main');
    if (mainEl && mainEl.classList.contains('fm-social-main')) return false;
    if (
      document.body.classList.contains('mobile-layer') &&
      typeof uiBridge.isMobileChatActive === 'function' &&
      !uiBridge.isMobileChatActive()
    ) {
      return false;
    }
  }
  return true;
}

export function getBotSessionUnreadCount(sid) {
  if (!sid) return 0;
  const raw = state.sessionUnreadCounts && state.sessionUnreadCounts[sid];
  return Math.max(0, Math.floor(Number(raw) || 0));
}

export function isBotOrTempSessionId(sid) {
  if (!sid || typeof sid !== 'string') return false;
  if (sid.startsWith('bot-sess-')) return true;
  if (Array.isArray(state.sessions)) {
    const s = state.sessions.find((item) => item && item.id === sid);
    if (s && (s.sessionKind === 'bot' || s.sessionKind === 'temp')) return true;
  }
  return false;
}

export function totalBotUnreadCount() {
  if (!botEnabled()) return 0;
  const counts = state.sessionUnreadCounts || {};
  let sum = 0;
  for (const [sid, raw] of Object.entries(counts)) {
    if (!isBotOrTempSessionId(sid)) continue;
    sum += Math.max(0, Math.floor(Number(raw) || 0));
  }
  return sum;
}

function setSessionHasUnreadInState(sid, hasUnread) {
  if (!sid || !Array.isArray(state.sessions)) return;
  const s = state.sessions.find((item) => item && item.id === sid);
  if (s) s.hasUnread = Boolean(hasUnread);
}

export async function persistSessionUnread(sid, unread) {
  if (!sid) return false;
  try {
    const action = unread ? 'unread' : 'read';
    const resp = await fetch(`/api/sessions/${encodeURIComponent(sid)}/${action}`, {
      method: 'POST',
      credentials: 'same-origin',
      headers: authHeaders(),
    });
    return Boolean(resp && resp.ok);
  } catch (_) {
    return false;
  }
}

export function setBotSessionUnreadCount(sid, count, { syncServer = true } = {}) {
  if (!sid) return false;
  const next = Math.max(0, Math.floor(Number(count) || 0));
  if (next === 0) return clearBotUnread(sid, { syncServer });
  if (!state.sessionUnreadCounts || typeof state.sessionUnreadCounts !== 'object') {
    state.sessionUnreadCounts = {};
  }
  state.sessionUnreadCounts[sid] = next;
  setSessionHasUnreadInState(sid, true);
  persistBotUnreadCounts();
  emitUnreadChanged(sid, next);
  if (syncServer) void persistSessionUnread(sid, true);
  return true;
}

export function syncBotUnreadFromSessions(sessions) {
  if (!Array.isArray(sessions)) return false;
  if (!state.sessionUnreadCounts || typeof state.sessionUnreadCounts !== 'object') {
    state.sessionUnreadCounts = {};
  }
  let changed = false;
  for (const s of sessions) {
    if (!s || !s.id || !isBotOrTempSessionId(s.id)) continue;
    if (s.hasUnread === true) {
      if (getBotSessionUnreadCount(s.id) === 0) {
        state.sessionUnreadCounts[s.id] = 1;
        changed = true;
      }
    } else if (s.hasUnread === false) {
      if (!locallyIncrementedBotSids.has(s.id) && s.id in state.sessionUnreadCounts) {
        delete state.sessionUnreadCounts[s.id];
        changed = true;
      }
    }
  }
  if (changed) {
    persistBotUnreadCounts();
    emitUnreadChanged(null, null);
  }
  return changed;
}

export function applyServerSessionUnread(sid, hasUnread) {
  if (!sid) return false;
  setSessionHasUnreadInState(sid, hasUnread);
  if (hasUnread) {
    return setBotSessionUnreadCount(sid, Math.max(1, getBotSessionUnreadCount(sid)), { syncServer: false });
  }
  locallyIncrementedBotSids.delete(sid);
  return clearBotUnread(sid, { syncServer: false });
}

function persistBotUnreadCounts() {
  try {
    localStorage.setItem(deviceScopedKey(STORAGE_KEY), JSON.stringify(state.sessionUnreadCounts || {}));
  } catch (_) {
    /* ignore storage quota errors */
  }
}

// ── 手动标未读（作者 2026-12-12 批 ②：三处口径对齐 + 同步服务端）──────────────
// 单一存储口径 = 未读计数（`sessionUnreadCounts`）+ 服务端会话未读位
// （POST /api/sessions/{sid}/unread|read），另有本地「手动标记」集
// （`state.markedUnreadSessions`，与侧栏右键同一持久键）作**撤回闸**：自动清未读
// 腿（列表重渲/关窗/回前台）遇到它就不动该会话。
const MARKED_STORAGE_KEY = 'marked_unread';

function persistMarkedUnreadSet() {
  try {
    localStorage.setItem(deviceScopedKey(MARKED_STORAGE_KEY), JSON.stringify([...(state.markedUnreadSessions || [])]));
  } catch (_) {
    /* ignore */
  }
}

/** 该会话是否被用户**手动标未读**（纯手动标记集；自动清未读腿的撤回闸判据）。 */
export function isManuallyMarkedUnread(sid) {
  return !!(sid && state.markedUnreadSessions && state.markedUnreadSessions.has(sid));
}

/** 「标为未读」唯一写口（侧栏会话右键 / 消息列表行开关同一实现）：本地手动集 +
 *  未读计数各 1 + 服务端同步。修前侧栏只写手动集 ⇒ 统一列表读不到（缺陷②-b）。 */
export function markSessionUnread(sid) {
  if (!sid) return false;
  if (!state.markedUnreadSessions) state.markedUnreadSessions = new Set();
  state.markedUnreadSessions.add(sid);
  persistMarkedUnreadSet();
  return setBotSessionUnreadCount(sid, Math.max(1, getBotSessionUnreadCount(sid)), { syncServer: true });
}

/** 「标为已读」唯一写口：清手动集 + 清计数 + 服务端同步（幂等）。 */
export function unmarkSessionUnread(sid) {
  if (!sid) return false;
  if (state.markedUnreadSessions && state.markedUnreadSessions.has(sid)) {
    state.markedUnreadSessions.delete(sid);
    persistMarkedUnreadSet();
  }
  return clearBotUnread(sid, { syncServer: true });
}

function persistLegacyUnreadSet() {
  try {
    localStorage.setItem(deviceScopedKey('unread'), JSON.stringify([...state.unreadSessions]));
  } catch (_) {
    /* ignore */
  }
}

function emitUnreadChanged(sid, count) {
  try {
    window.dispatchEvent(new CustomEvent(EVENTS.BOT_UNREAD_CHANGED, {
      detail: { sessionId: sid, count },
    }));
  } catch (_) {
    /* ignore in non-window test envs */
  }
}

function notifyBotMessage(sid, botName, preview) {
  // Cross-bot new messages only update the message-list unread badge (never
  // pop a top-bar #notification-banner into another active bot's chat window).
  if (typeof document !== 'undefined' && document.visibilityState !== 'hidden') return;
  const session = Array.isArray(state.sessions) ? state.sessions.find((s) => s && s.id === sid) : null;
  const title = (botName || session?.name || 'Bot').trim() || 'Bot';
  const body = String(preview || '').trim().replace(/\s+/g, ' ').slice(0, 120) || '收到新消息';

  if (typeof Notification !== 'undefined' && Notification.permission === 'granted') {
    try {
      new Notification(title, { body, tag: `bot-msg-${sid}` });
    } catch (_) {
      /* ignore browser Notification restrictions */
    }
  }
}

export function incrementBotUnread(sid, { count = 1, preview = '', botName = '', dedupKey = '' } = {}) {
  if (!sid || !isBotOrTempSessionId(sid)) return false;
  if (isBotSessionFocused(sid)) {
    clearBotUnread(sid);
    return false;
  }
  const delta = Math.max(1, Math.floor(Number(count) || 1));
  if (dedupKey && !markDedup(dedupKey)) return false;

  if (!state.sessionUnreadCounts || typeof state.sessionUnreadCounts !== 'object') {
    state.sessionUnreadCounts = {};
  }
  const next = getBotSessionUnreadCount(sid) + delta;
  state.sessionUnreadCounts[sid] = next;
  locallyIncrementedBotSids.add(sid);
  setSessionHasUnreadInState(sid, true);
  persistBotUnreadCounts();

  if (Array.isArray(state.sessions)) {
    const s = state.sessions.find((item) => item && item.id === sid);
    if (s) {
      s.lastMessageAt = Date.now();
      s.updatedAt = s.lastMessageAt;
      const cleanPreview = preview ? toPreviewPlainText(preview) : '';
      if (cleanPreview) s.lastPreview = cleanPreview.slice(0, 120);
    }
  }

  notifyBotMessage(sid, botName, preview);
  emitUnreadChanged(sid, next);
  return true;
}

export function clearBotUnread(sid, { silent = false, syncServer = true, respectManual = false } = {}) {
  if (!sid) return false;
  const markedManual = !!(state.markedUnreadSessions && state.markedUnreadSessions.has(sid));
  // 撤未读闸（作者 2026-12-12 批 ②）：**自动**清未读腿（列表重渲 / 关窗 / 回前台）
  // 不得撤回用户刚手动标上的未读 —— 显式打开会话的腿（respectManual=false）才清。
  if (respectManual && markedManual) return false;
  if (markedManual) {
    state.markedUnreadSessions.delete(sid);
    persistMarkedUnreadSet();
  }
  const hadCount = getBotSessionUnreadCount(sid) > 0;
  const hadFlag = state.unreadSessions && state.unreadSessions.has(sid);
  const sessionObj = Array.isArray(state.sessions) ? state.sessions.find((item) => item && item.id === sid) : null;
  const hadServerUnread = Boolean(sessionObj && sessionObj.hasUnread === true);

  locallyIncrementedBotSids.delete(sid);
  setSessionHasUnreadInState(sid, false);

  if (state.sessionUnreadCounts && sid in state.sessionUnreadCounts) {
    delete state.sessionUnreadCounts[sid];
    persistBotUnreadCounts();
  }
  if (hadFlag) {
    state.unreadSessions.delete(sid);
    persistLegacyUnreadSet();
  }
  if (syncServer && (hadCount || hadFlag || hadServerUnread)) {
    void persistSessionUnread(sid, false);
  }
  if (hadCount || hadFlag) {
    if (!silent) emitUnreadChanged(sid, 0);
    return true;
  }
  return false;
}

function clearFocusedActiveBotUnread() {
  const sid = state.activeSessionId;
  if (sid && isBotOrTempSessionId(sid) && isBotSessionFocused(sid)) {
    // 回前台/聚焦是**自动**清未读腿 ⇒ 不撤回手动标未读（作者 2026-12-12 批 ②）。
    clearBotUnread(sid, { respectManual: true });
  }
}

export function initBotUnread() {
  if (visibilityHooked || typeof document === 'undefined') return;
  visibilityHooked = true;
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState !== 'visible') return;
    clearFocusedActiveBotUnread();
  });
  if (typeof window !== 'undefined') {
    window.addEventListener('focus', clearFocusedActiveBotUnread);
  }
}
