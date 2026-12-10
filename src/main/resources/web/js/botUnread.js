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

export function clearBotUnread(sid, { silent = false, syncServer = true } = {}) {
  if (!sid) return false;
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
    clearBotUnread(sid);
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
