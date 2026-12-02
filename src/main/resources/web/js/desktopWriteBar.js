// desktopWriteBar.js — CU 写类管理条（桌面 #bg-dropdown 与手机 background 页共用单点）。
//
// 对接后端：
//   GET  /api/desktop-write/status    → enabled / killAll / allowAll / stoppedSessions / allowedSessions / sessions
//   POST /api/desktop-write/allow-all → { scope: "all" | "session", session?, enabled }
//   POST /api/desktop-write/kill      → { scope: "all" | "session", session? }
//   POST /api/desktop-write/unlock    → { scope: "all" | "session", session? }

const DEFAULT_STATUS = {
  enabled: false,
  killAll: false,
  allowAll: false,
  stoppedSessions: [],
  allowedSessions: [],
  sessions: [],
};

let statusState = { ...DEFAULT_STATUS };
let rootEl = null;
let onChangeCb = null;
let inFlight = false;

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

export function getDesktopWriteStatus() {
  return statusState;
}

export function isDesktopWriteActive() {
  return !!(
    statusState.enabled ||
    statusState.killAll ||
    statusState.allowAll ||
    (statusState.stoppedSessions && statusState.stoppedSessions.length > 0) ||
    (statusState.allowedSessions && statusState.allowedSessions.length > 0) ||
    (statusState.sessions && statusState.sessions.length > 0)
  );
}

export function setDesktopWriteStatusListener(cb) {
  onChangeCb = typeof cb === 'function' ? cb : null;
}

async function postAction(path, payload) {
  if (inFlight) return false;
  inFlight = true;
  try {
    const res = await fetch(path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
    if (res && res.ok) {
      await refreshDesktopWriteStatus();
      return true;
    }
    return false;
  } catch {
    return false;
  } finally {
    inFlight = false;
  }
}

export async function refreshDesktopWriteStatus() {
  try {
    const res = await fetch('/api/desktop-write/status');
    if (!res || !res.ok) return statusState;
    const data = await res.json();
    if (data && typeof data === 'object') {
      statusState = {
        enabled: !!data.enabled,
        killAll: !!data.killAll,
        allowAll: !!data.allowAll,
        stoppedSessions: Array.isArray(data.stoppedSessions) ? data.stoppedSessions : [],
        allowedSessions: Array.isArray(data.allowedSessions) ? data.allowedSessions : [],
        sessions: Array.isArray(data.sessions) ? data.sessions : [],
      };
      renderDesktopWriteBar();
      if (onChangeCb) onChangeCb(statusState);
    }
  } catch {
    // 静默兜底：保持上次状态
  }
  return statusState;
}

export function renderDesktopWriteBar() {
  if (!rootEl) return;
  rootEl.replaceChildren();

  const header = el('div', 'ds-section-label dw-section-label', '桌面写类（computer-use）');
  rootEl.appendChild(header);

  // 1. 写类总开关读数行
  const switchRow = el('div', 'dw-row');
  const switchLabel = el('span', 'dw-label', '写类开关');
  const switchKey = el('span', 'dw-meta', 'desktop.write.enabled');
  const spacer1 = el('span', 'dw-spacer');
  const switchPill = el(
    'span',
    `dw-switch-pill ${statusState.enabled ? 'is-on' : 'is-off'}`,
    statusState.enabled ? '已开启' : '未开启'
  );
  switchRow.appendChild(switchLabel);
  switchRow.appendChild(switchKey);
  switchRow.appendChild(spacer1);
  switchRow.appendChild(switchPill);
  rootEl.appendChild(switchRow);

  // 2. 全部放行 + 急停控制行
  const ctrlRow = el('div', 'dw-row dw-ctrl-row');
  const allowState = el(
    'span',
    `dw-allow-state ${statusState.allowAll ? 'is-on' : 'is-off'}`
  );
  allowState.appendChild(el('span', 'dw-dot'));
  allowState.appendChild(
    el('span', 'dw-allow-text', statusState.allowAll ? '全部放行已打开' : '逐条确认（未放行）')
  );
  ctrlRow.appendChild(allowState);

  if (statusState.killAll) {
    const killState = el('span', 'dw-kill-state is-frozen');
    killState.appendChild(el('span', 'dw-dot'));
    killState.appendChild(el('span', 'dw-kill-text', '已全部急停'));
    ctrlRow.appendChild(killState);
  }

  ctrlRow.appendChild(el('span', 'dw-spacer'));

  const allowBtn = el(
    'button',
    `ds-btn dw-allow-btn ${statusState.allowAll ? '' : 'ds-btn--primary'}`.trim(),
    statusState.allowAll ? '关闭全部放行' : '全部放行'
  );
  allowBtn.type = 'button';
  allowBtn.addEventListener('click', (e) => {
    if (e && e.stopPropagation) e.stopPropagation();
    void postAction('/api/desktop-write/allow-all', {
      scope: 'all',
      enabled: !statusState.allowAll,
    });
  });
  ctrlRow.appendChild(allowBtn);

  const killBtn = el(
    'button',
    `ds-btn dw-kill-btn ${statusState.killAll ? '' : 'ds-btn--danger'}`.trim(),
    statusState.killAll ? '恢复全部写类' : '急停全部写类'
  );
  killBtn.type = 'button';
  killBtn.addEventListener('click', (e) => {
    if (e && e.stopPropagation) e.stopPropagation();
    void postAction(
      statusState.killAll ? '/api/desktop-write/unlock' : '/api/desktop-write/kill',
      { scope: 'all' }
    );
  });
  ctrlRow.appendChild(killBtn);
  rootEl.appendChild(ctrlRow);

  // 3. 一行说明（随开关状态切换）
  const noteText = statusState.allowAll
    ? 'ⓘ 全部放行已打开：免确认卡直行，急停／宿主／审计照常生效'
    : 'ⓘ 全部放行已关闭：写类动作逐条弹出确认卡';
  rootEl.appendChild(el('div', 'dw-note', noteText));

  // 4. 会话档已放行列表（有会话档时逐行显示）
  const allowedList = statusState.allowedSessions || [];
  if (allowedList.length > 0) {
    const listWrap = el('div', 'dw-allowed-sessions');
    for (const sid of allowedList) {
      const sRow = el('div', 'dw-row dw-allowed-session-row');
      sRow.appendChild(el('span', 'dw-session-id', `会话 ${sid}`));
      sRow.appendChild(el('span', 'dw-session-tag', '已放行'));
      sRow.appendChild(el('span', 'dw-spacer'));
      const offBtn = el('button', 'ds-btn dw-session-off-btn', '关闭');
      offBtn.type = 'button';
      offBtn.addEventListener('click', (e) => {
        if (e && e.stopPropagation) e.stopPropagation();
        void postAction('/api/desktop-write/allow-all', {
          scope: 'session',
          session: sid,
          enabled: false,
        });
      });
      sRow.appendChild(offBtn);
      listWrap.appendChild(sRow);
    }
    rootEl.appendChild(listWrap);
  }
}

export function mountDesktopWriteBar(carrierEl) {
  const carrier = carrierEl || (typeof document !== 'undefined' ? document.getElementById('bg-dropdown') : null);
  if (!carrier) return null;
  const existing = carrier.querySelector('.bg-section-desktop-write');
  if (existing) {
    rootEl = existing;
    renderDesktopWriteBar();
    return rootEl;
  }
  const sec = el('div', 'bg-section bg-section-desktop-write');
  carrier.appendChild(sec);
  rootEl = sec;
  renderDesktopWriteBar();
  return rootEl;
}
