// notificationBanner.js — Persistent notification banner (survives session switches)
// Notifications live outside #chat in #notification-banner, so resetChatForActiveSession
// (which does state.dom.chat.innerHTML = '') does NOT clear them.

import state from './state.js';
import { nfIconHtml } from './iconButtons.js';
import { statusIcon } from './utils.js';

let notificationIdCounter = 0;
const notificationTimers = new Map();
/** @type {Map<string, () => void>} 逐条「已读」回调（onDismiss；客户端版本握手批新增）。 */
const notificationDismissHooks = new Map();

/** Add a notification to the persistent banner.
 *  @param {string} type  family tag — 'skill' | 'reminder' | 'task' | 'conn' | 'device-mail' | 'client' (styling + dedup key, values are open)
 *  @param {string} text  Notification message text
 *  @param {{ dismissAfter?: number, onDismiss?: () => void, sessionId?: string }} [opts]  auto-dismiss delay in ms (0 = never);
 *         onDismiss = the user closed THIS row (caller-owned "已读" side effect, e.g. a device-local tier);
 *         sessionId = optional owning sessionId (banner only renders while that session is active)
 */
export function addNotification(type, text, opts = {}) {
  const id = 'notif-' + (++notificationIdCounter);
  const sessionId = typeof opts.sessionId === 'string' && opts.sessionId ? opts.sessionId : '';

  // Deduplicate: if same type+text+sessionId already exists, just bump its timestamp
  const existingIdx = state.notifications.findIndex(
    n => n.type === type && n.text === text && (n.sessionId || '') === sessionId
  );
  if (existingIdx >= 0) {
    state.notifications[existingIdx].time = Date.now();
    renderNotifications();
    return;
  }

  state.notifications.push({
    id,
    type,
    text,
    sessionId: sessionId || undefined,
    time: Date.now(),
    dismissAfter: opts.dismissAfter || 0
  });
  if (typeof opts.onDismiss === 'function') notificationDismissHooks.set(id, opts.onDismiss);
  renderNotifications();

  if (opts.dismissAfter > 0) {
    const timer = setTimeout(() => {
      notificationTimers.delete(id);
      dismissNotification(id);
    }, opts.dismissAfter);
    notificationTimers.set(id, timer);
  }
}

export function syncNotificationsForSession() {
  renderNotifications();
}

export function dismissNotification(id) {
  const timer = notificationTimers.get(id);
  if (timer !== undefined) {
    clearTimeout(timer);
    notificationTimers.delete(id);
  }
  const hook = notificationDismissHooks.get(id);
  if (hook !== undefined) {
    notificationDismissHooks.delete(id);
    try {
      hook();
    } catch (_) {
      /* 调用方的「已读」副作用不许打断关闭动作 */
    }
  }
  const el = document.querySelector(`.notif-item[data-id="${id}"]`);
  if (el) {
    el.classList.add('dismissing');
    setTimeout(() => {
      state.notifications = state.notifications.filter(n => n.id !== id);
      renderNotifications();
    }, 250);
  } else {
    state.notifications = state.notifications.filter(n => n.id !== id);
    renderNotifications();
  }
}

function renderNotifications() {
  // Notifications are global unless scoped to a specific sessionId.
  const banner = document.getElementById('notification-banner');
  if (!banner) return;

  const activeSid = state.activeSessionId || '';
  const visible = state.notifications.filter(n => !n.sessionId || n.sessionId === activeSid);
  if (visible.length === 0) {
    banner.innerHTML = '';
    return;
  }

  // Show the latest 3 visible notifications (newest first)
  const toShow = visible.slice(-3).reverse();

  let html = '';
  toShow.forEach(n => {
    // ui-status-redesign（盘点 #7 / D 组）：conn 型「红方块＋白字符 !」→ wifi-off
    // 真图标（红 = 图标载体 token），skill/reminder 首字母方块照旧；正文行不动。
    const iconHtml = n.type === 'conn'
      ? statusIcon('wifi-off', 13, 'st-err')
      : (n.type === 'skill' ? 'S' : (n.type === 'reminder' ? 'R' : (n.type === 'bot-msg' ? 'B' : 'N')));
    const escapedText = escapeHtml(n.text);
    html += `
      <div class="notif-item" data-id="${escapeHtml(n.id)}">
        <span class="notif-icon ${escapeHtml(n.type)}">${iconHtml}</span>
        <span class="notif-text">${escapedText}</span>
        <button class="notif-close ds-close-btn" data-id="${escapeHtml(n.id)}" aria-label="Close">${nfIconHtml('delete', 12)}</button>
      </div>`;
  });

  banner.innerHTML = html;

  // Bind close buttons
  banner.querySelectorAll('.notif-close').forEach(btn => {
      btn.addEventListener('click', (e) => {
        e.stopPropagation();
        dismissNotification((/** @type {HTMLElement} */ (btn)).dataset.id);
      });
    });
}

function escapeHtml(text) {
  const div = document.createElement('div');
  div.textContent = text;
  return div.innerHTML;
}
