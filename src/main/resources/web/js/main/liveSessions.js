// CU M2 统一活动现场列表 + Windows 窗口选择器（只读观察入口，严禁暴露人工输入/接管按钮）。
import { sendWs, onMessage } from '../ws.js';
import { escapeHtml, createIconsIn } from '../utils.js';
import { nfIconHtml } from '../iconButtons.js';
import { cuWatchTabKey } from '../viewers/cuWatch.js';

let initialized = false;
let sheetEl = null;
let lastSessions = [];
let lastCapabilities = {
  bu: { observe: true, takeover: true },
  cu: { observe: false, takeover: false, platform: 'unknown', reason: '正在检测平台能力...' },
};
let lastWindows = [];
let cuListError = '';
let pendingCuSelectTitle = '';

function ensureSheet() {
  if (sheetEl && document.body.contains(sheetEl)) return sheetEl;
  const el = document.createElement('div');
  el.id = 'live-sessions-sheet';
  el.className = 'live-sessions-backdrop';
  el.setAttribute('role', 'dialog');
  el.setAttribute('aria-modal', 'true');
  el.setAttribute('aria-label', '活动现场与窗口观察');
  el.hidden = true;
  el.innerHTML =
    '<div class="live-sessions-dialog">'
    + '<div class="live-sessions-head">'
    + '<div class="live-sessions-title-wrap">'
    + '<span class="live-sessions-icon" aria-hidden="true">' + nfIconHtml('monitor', 16) + '</span>'
    + '<h3 class="live-sessions-title">活动现场（BU / CU 只读）</h3>'
    + '</div>'
    + '<button type="button" class="nf-ic-btn nf-ic-key live-sessions-close" data-nf-ic="delete" aria-label="关闭活动现场" title="关闭">' + nfIconHtml('delete') + '</button>'
    + '</div>'
    + '<div class="live-sessions-body">'
    + '<section class="live-sessions-section" aria-label="已登记活动现场">'
    + '<div class="live-sessions-sec-head">'
    + '<span>活动现场</span>'
    + '<button type="button" class="ui-btn ui-btn-secondary live-sessions-refresh-btn" data-live-refresh="1">刷新</button>'
    + '</div>'
    + '<div class="live-sessions-list" data-live-sessions-list="1"></div>'
    + '</section>'
    + '<section class="live-sessions-section" aria-label="Windows 窗口选择">'
    + '<div class="live-sessions-sec-head">'
    + '<span>桌面窗口（CU 只读）</span>'
    + '<button type="button" class="ui-btn ui-btn-secondary live-sessions-refresh-btn" data-cu-list-refresh="1">枚举窗口</button>'
    + '</div>'
    + '<div class="live-sessions-cu-area" data-cu-windows-area="1"></div>'
    + '</section>'
    + '</div>'
    + '</div>';
  el.addEventListener('click', e => {
    if (e.target === el || e.target.closest('.live-sessions-close')) {
      closeLiveSessionsPanel();
      return;
    }
    if (e.target.closest('[data-live-refresh]')) {
      sendWs({ type: 'liveSessions' });
      return;
    }
    if (e.target.closest('[data-cu-list-refresh]')) {
      sendWs({ type: 'cuListWindows', deviceId: 'local' });
      return;
    }
    const obsBtn = e.target.closest('[data-live-observe-idx]');
    if (obsBtn) {
      const idx = Number(obsBtn.getAttribute('data-live-observe-idx'));
      const item = lastSessions[idx];
      if (!item) return;
      if (item.kind === 'bu') {
        const parts = String(item.targetKey || '').split(':');
        const bSession = parts[0] || '';
        const tabId = parts.slice(1).join(':') || '';
        sendWs({ type: 'browserWatchTicket', agentSessionId: item.taskSessionId, session: bSession, tabId });
      } else if (item.kind === 'cu') {
        sendWs({
          type: 'cuWatchTicket',
          taskSessionId: item.taskSessionId,
          deviceId: item.deviceId || 'local',
          targetKey: item.targetKey,
          generation: item.generation,
        });
      }
      return;
    }
    const winBtn = e.target.closest('[data-cu-win-idx]');
    if (winBtn) {
      const idx = Number(winBtn.getAttribute('data-cu-win-idx'));
      const w = lastWindows[idx];
      if (!w) return;
      pendingCuSelectTitle = w.title || w.app || 'CU 窗口';
      sendWs({
        type: 'cuSelectTarget',
        taskSessionId: 'local',
        deviceId: 'local',
        app: w.app,
        title: w.title,
        hwnd: w.hwnd,
        pid: w.pid,
        processStartTimeMs: w.processStartTimeMs,
      });
    }
  });
  document.body.appendChild(el);
  createIconsIn(el);
  sheetEl = el;
  return el;
}

function renderSheet() {
  if (!sheetEl || sheetEl.hidden) return;
  const listEl = sheetEl.querySelector('[data-live-sessions-list]');
  if (listEl) {
    if (!lastSessions.length) {
      listEl.innerHTML = '<div class="live-sessions-empty">暂无活动现场目标</div>';
    } else {
      listEl.innerHTML = lastSessions
        .map((s, idx) => {
          const kindBadge = s.kind === 'cu' ? 'CU' : 'BU';
          const title = escapeHtml(s.title || s.targetKey || '未命名目标');
          const sub = escapeHtml([s.agentName || s.taskSessionId, s.connection, s.controller].filter(Boolean).join(' · '));
          const watchBtn = s.canObserve
            ? '<button type="button" class="nf-ic-btn nf-ic-key bg-watch-btn live-session-watch-btn" data-nf-ic="monitor" data-live-observe-idx="'
              + idx
              + '" aria-label="只读观察 '
              + title
              + '" title="只读观察">'
              + nfIconHtml('monitor')
              + '</button>'
            : '';
          return (
            '<div class="live-session-row">'
            + '<div class="live-session-meta">'
            + '<span class="live-session-kind live-session-kind-' + escapeHtml(s.kind || 'bu') + '">' + kindBadge + '</span>'
            + '<div class="live-session-text">'
            + '<div class="live-session-title">' + title + '</div>'
            + '<div class="live-session-sub">' + sub + '</div>'
            + '</div>'
            + '</div>'
            + '<div class="live-session-actions">' + watchBtn + '</div>'
            + '</div>'
          );
        })
        .join('');
    }
  }

  const cuArea = sheetEl.querySelector('[data-cu-windows-area]');
  if (cuArea) {
    if (!lastCapabilities?.cu?.observe) {
      const reason = escapeHtml(lastCapabilities?.cu?.reason || '当前平台未验证 CU 实时窗口观察，默认不开放');
      cuArea.innerHTML = '<div class="live-sessions-unsupported">' + reason + '</div>';
    } else if (cuListError) {
      cuArea.innerHTML = '<div class="live-sessions-unsupported">' + escapeHtml(cuListError) + '</div>';
    } else if (!lastWindows.length) {
      cuArea.innerHTML = '<div class="live-sessions-empty">点击「枚举窗口」选择要只读观察的 Windows 窗口</div>';
    } else {
      cuArea.innerHTML = lastWindows
        .map((w, idx) => {
          const title = escapeHtml(w.title || w.app || '窗口');
          const app = escapeHtml(w.app || '');
          const dims = w.rect ? `${w.rect.w}×${w.rect.h}` : '';
          return (
            '<div class="live-session-row">'
            + '<div class="live-session-meta">'
            + '<span class="live-session-kind live-session-kind-cu">WIN</span>'
            + '<div class="live-session-text">'
            + '<div class="live-session-title">' + title + '</div>'
            + '<div class="live-session-sub">' + escapeHtml([app, dims].filter(Boolean).join(' · ')) + '</div>'
            + '</div>'
            + '</div>'
            + '<div class="live-session-actions">'
            + '<button type="button" class="nf-ic-btn nf-ic-key bg-watch-btn cu-win-watch-btn" data-nf-ic="monitor" data-cu-win-idx="'
            + idx
            + '" aria-label="只读观察窗口 '
            + title
            + '" title="只读观察此窗口">'
            + nfIconHtml('monitor')
            + '</button>'
            + '</div>'
            + '</div>'
          );
        })
        .join('');
    }
  }
  createIconsIn(sheetEl);
}

export function openLiveSessionsPanel(opts = {}) {
  const el = ensureSheet();
  el.hidden = false;
  renderSheet();
  sendWs({ type: 'liveSessions' });
  if (opts.preferCuPicker || lastCapabilities?.cu?.observe) {
    sendWs({ type: 'cuListWindows', deviceId: 'local' });
  }
}

export function closeLiveSessionsPanel() {
  if (sheetEl) sheetEl.hidden = true;
}

export function initLiveSessions() {
  if (initialized) return;
  initialized = true;

  window.addEventListener('stand:open-live-sessions', ev => {
    openLiveSessionsPanel(ev?.detail || {});
  });

  onMessage('liveSessionsResult', msg => {
    if (Array.isArray(msg.sessions)) lastSessions = msg.sessions;
    if (msg.capabilities) lastCapabilities = msg.capabilities;
    renderSheet();
    if (sheetEl && !sheetEl.hidden && lastCapabilities?.cu?.observe && !lastWindows.length && !cuListError) {
      sendWs({ type: 'cuListWindows', deviceId: 'local' });
    }
  });

  onMessage('cuListWindowsResult', msg => {
    if (msg.supported === false) {
      cuListError = msg.error || '当前平台未验证 CU 实时窗口观察，默认不开放';
      lastWindows = [];
    } else if (msg.error) {
      cuListError = msg.error;
      lastWindows = [];
    } else {
      cuListError = '';
      lastWindows = Array.isArray(msg.windows) ? msg.windows : [];
    }
    renderSheet();
  });

  onMessage('cuSelectTargetResult', msg => {
    if (msg.error || !msg.summary) {
      cuListError = msg.error || msg.errorCode || '选定窗口失败';
      renderSheet();
      return;
    }
    const s = msg.summary;
    pendingCuSelectTitle = s.title || pendingCuSelectTitle;
    sendWs({
      type: 'cuWatchTicket',
      taskSessionId: s.taskSessionId,
      deviceId: s.deviceId || 'local',
      targetKey: s.targetKey,
      generation: s.generation,
    });
  });

  onMessage('cuWatchTicketResult', msg => {
    if (msg.error || !msg.ticket) {
      cuListError = msg.error || msg.errorCode || '获取 CU 观察票失败';
      renderSheet();
      return;
    }
    closeLiveSessionsPanel();
    const tabId = cuWatchTabKey(msg.taskSessionId, msg.deviceId, msg.targetKey, msg.generation);
    import('../canvas.js').then(({ openWorkspaceItem }) => {
      openWorkspaceItem({
        id: tabId,
        itemType: 'cu-watch',
        ticket: msg.ticket,
        taskSessionId: msg.taskSessionId,
        deviceId: msg.deviceId || 'local',
        targetKey: msg.targetKey,
        generation: msg.generation,
        stableId: msg.stableId,
        title: pendingCuSelectTitle || msg.targetKey || 'CU 窗口只读观察',
      });
    });
  });
}
