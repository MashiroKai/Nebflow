// delegateCard.js — Lightweight live status card for Delegate tool calls.
// Shares the Handoff card design language (AskUser card surface tokens) in a
// compact two-line form, synced live via WebSocket agent events and hydrated
// from GET /api/delegates/:id/card on refresh / history replay.

import { onMessage } from './ws.js';
import { authHeaders } from './flowHelpers.js';
import state from './state.js';

/**
 * @typedef {Object} DelegateCardState
 * @property {string} delegateId
 * @property {string} name
 * @property {string} project
 * @property {string} task
 * @property {string} executor
 * @property {string} status
 * @property {string} phase
 * @property {string} currentTool
 * @property {string} waitingMode
 * @property {string} freezeReason
 * @property {string} errorFirstLine
 * @property {string} resultSummary
 * @property {number} startedAt
 * @property {number} completedAt
 * @property {number} lastWsEventAt
 */

/** @type {Map<string, DelegateCardState>} */
const delegateStates = new Map();

/** @type {Map<string, Set<HTMLElement>>} */
const cardElements = new Map();

/** @type {Map<string, Promise<void>>} */
const inflightHydrations = new Map();

let wsSubscribed = false;
let elapsedTimerId = null;

const STATUS_LABELS = {
  running: '运行中',
  completed: '已完成',
  failed: '失败',
  cancelled: '已取消',
  frozen: '待恢复',
  interrupted: '已中断',
  restarting: '重启中',
  'ready-to-merge': '待合并',
  standby: '待命',
  blocked: '受阻',
  unknown: '未知',
};

const TERMINAL_STATUSES = new Set([
  'completed',
  'failed',
  'cancelled',
  'ready-to-merge',
]);

function firstLine(text) {
  if (typeof text !== 'string') return '';
  const line = text
    .split(/\r?\n/)
    .map((s) => s.trim())
    .find(Boolean);
  return line || '';
}

function formatDuration(ms) {
  if (!Number.isFinite(ms) || ms < 0) return '';
  const totalSec = Math.floor(ms / 1000);
  if (totalSec < 60) return `${totalSec}s`;
  const mins = Math.floor(totalSec / 60);
  const secs = totalSec % 60;
  if (mins < 60) return `${mins}m ${secs}s`;
  const hours = Math.floor(mins / 60);
  const remMins = mins % 60;
  return `${hours}h ${remMins}m`;
}

function parseTimestampMs(raw) {
  if (typeof raw === 'number' && Number.isFinite(raw)) return raw;
  if (typeof raw === 'string' && raw.trim()) {
    const n = Number(raw);
    if (Number.isFinite(n) && n > 0) return n;
    const parsed = Date.parse(raw);
    if (Number.isFinite(parsed)) return parsed;
  }
  return 0;
}

function mapWireStatus(wire) {
  switch (wire) {
    case 'running':
      return 'running';
    case 'completed':
      return 'completed';
    case 'failed':
      return 'failed';
    case 'cancelled':
      return 'cancelled';
    case 'ready-to-merge':
      return 'ready-to-merge';
    case 'interrupted':
      return 'interrupted';
    case 'restarting':
      return 'restarting';
    case 'standby':
      return 'standby';
    case 'blocked':
      return 'blocked';
    case 'frozen':
      return 'frozen';
    default:
      return 'unknown';
  }
}

function mapSnapshotStatus(rawStatus) {
  if (!rawStatus) return 'running';
  const s = String(rawStatus).toLowerCase();
  if (s === 'processing' || s === 'running') return 'running';
  if (s === 'frozen') return 'frozen';
  if (s === 'failed' || s === 'error') return 'failed';
  if (s === 'cancelled' || s === 'canceled') return 'cancelled';
  if (s === 'done' || s === 'completed') return 'completed';
  return 'running';
}

function isRunningLike(status) {
  return status === 'running' || status === 'restarting';
}

function computePhaseText(st) {
  if (st.status === 'running') {
    if (st.currentTool) return `正在调用 ${st.currentTool}`;
    if (st.phase === 'thinking') return '思考中…';
    if (st.phase === 'responding') return '生成回复中…';
    if (st.waitingMode === 'merge') return '等待合并';
    if (st.waitingMode === 'standby') return '等待指令中';
    if (st.phase && st.phase !== 'tool') return st.phase;
    return firstLine(st.task) || '后台执行中…';
  }
  if (st.status === 'restarting') {
    return '正在恢复执行…';
  }
  if (st.status === 'frozen') {
    return st.freezeReason ? `已挂起：${st.freezeReason}` : '已挂起，等待恢复';
  }
  if (st.status === 'interrupted') {
    return '执行已中断，点击查看详情';
  }
  if (st.status === 'blocked') {
    return st.errorFirstLine || '等待前置条件';
  }
  if (st.status === 'standby') {
    return '待命中，等待进一步指令';
  }
  if (st.status === 'failed') {
    return st.errorFirstLine || '执行失败';
  }
  if (st.status === 'cancelled') {
    return '任务已取消';
  }
  if (st.status === 'ready-to-merge') {
    return firstLine(st.resultSummary) || '产出就绪，等待合并';
  }
  if (st.status === 'completed') {
    return firstLine(st.resultSummary) || '任务已完成';
  }
  return firstLine(st.task) || '点击查看详情';
}

function computeElapsedText(st, nowMs = Date.now()) {
  if (!st.startedAt) return '';
  if (TERMINAL_STATUSES.has(st.status) || st.status === 'interrupted') {
    if (st.completedAt && st.completedAt >= st.startedAt) {
      return formatDuration(st.completedAt - st.startedAt);
    }
    return '';
  }
  if (isRunningLike(st.status)) {
    return formatDuration(Math.max(0, nowMs - st.startedAt));
  }
  return '';
}

function pruneOrTrackConnected(els) {
  for (const el of els) {
    if (el.isConnected) {
      el.dataset.nfMounted = '1';
    } else if (el.dataset.nfMounted === '1') {
      els.delete(el);
    }
  }
}

function syncElapsedTimer() {
  let hasRunning = false;
  for (const [id, els] of cardElements.entries()) {
    pruneOrTrackConnected(els);
    if (els.size === 0) {
      cardElements.delete(id);
      continue;
    }
    const st = delegateStates.get(id);
    if (st && isRunningLike(st.status)) {
      hasRunning = true;
    }
  }

  if (hasRunning && elapsedTimerId === null) {
    elapsedTimerId = window.setInterval(() => {
      const now = Date.now();
      let stillRunning = false;
      for (const [id, els] of cardElements.entries()) {
        const st = delegateStates.get(id);
        if (!st) continue;
        if (isRunningLike(st.status)) {
          stillRunning = true;
          const text = computeElapsedText(st, now);
          for (const el of els) {
            if (el.isConnected) {
              el.dataset.nfMounted = '1';
            } else if (el.dataset.nfMounted === '1') {
              els.delete(el);
              continue;
            }
            const elapsedEl = el.querySelector('.nf-dc-elapsed');
            if (elapsedEl && elapsedEl.textContent !== text) {
              elapsedEl.textContent = text;
            }
          }
        }
      }
      if (!stillRunning && elapsedTimerId !== null) {
        window.clearInterval(elapsedTimerId);
        elapsedTimerId = null;
      }
    }, 1000);
  } else if (!hasRunning && elapsedTimerId !== null) {
    window.clearInterval(elapsedTimerId);
    elapsedTimerId = null;
  }
}

function renderCardElement(el, st) {
  el.dataset.status = st.status || 'unknown';

  const nameEl = el.querySelector('.nf-dc-name');
  if (nameEl) {
    nameEl.textContent = st.name || st.delegateId;
  }

  let projEl = /** @type {HTMLElement|null} */ (el.querySelector('.nf-dc-proj'));
  if (st.project) {
    if (!projEl) {
      projEl = document.createElement('span');
      projEl.className = 'nf-dc-proj';
      const statusEl = el.querySelector('.nf-dc-status');
      if (statusEl && statusEl.parentNode) {
        statusEl.parentNode.insertBefore(projEl, statusEl);
      }
    }
    projEl.textContent = st.project;
  } else if (projEl) {
    projEl.remove();
  }

  const statusLabel = STATUS_LABELS[st.status] || STATUS_LABELS.unknown;
  const statusEl = el.querySelector('.nf-dc-status');
  if (statusEl) {
    statusEl.textContent = statusLabel;
  }

  const phaseText = computePhaseText(st);
  const phaseEl = el.querySelector('.nf-dc-phase');
  if (phaseEl) {
    phaseEl.textContent = phaseText;
    phaseEl.title = phaseText;
  }

  const elapsedText = computeElapsedText(st);
  const elapsedEl = el.querySelector('.nf-dc-elapsed');
  if (elapsedEl) {
    elapsedEl.textContent = elapsedText;
  }

  el.setAttribute(
    'aria-label',
    `${st.name || st.delegateId} · ${statusLabel} · ${phaseText}`
  );
}

function refreshCardsForId(delegateId) {
  const st = delegateStates.get(delegateId);
  const els = cardElements.get(delegateId);
  if (!st || !els) return;
  for (const el of els) {
    if (el.isConnected) {
      el.dataset.nfMounted = '1';
    } else if (el.dataset.nfMounted === '1') {
      els.delete(el);
      continue;
    }
    renderCardElement(el, st);
  }
  syncElapsedTimer();
}

function ensureState(delegateId, seed = {}) {
  let st = delegateStates.get(delegateId);
  if (!st) {
    st = {
      delegateId,
      name: seed.name || delegateId,
      project: seed.project || '',
      task: seed.task || '',
      executor: seed.executor || '',
      status: seed.status || 'running',
      phase: seed.phase || '',
      currentTool: seed.currentTool || '',
      waitingMode: '',
      freezeReason: '',
      errorFirstLine: '',
      resultSummary: '',
      startedAt: seed.startedAt || Date.now(),
      completedAt: seed.completedAt || 0,
      lastWsEventAt: 0,
    };
    delegateStates.set(delegateId, st);
  } else {
    if (seed.name && (!st.name || st.name === st.delegateId)) st.name = seed.name;
    if (seed.project && !st.project) st.project = seed.project;
    if (seed.task && !st.task) st.task = seed.task;
    if (seed.executor && !st.executor) st.executor = seed.executor;
  }
  return st;
}

function seedFromSessionBgAgents(delegateId) {
  const byRootMap = state.sessionBgAgents || {};
  for (const byRoot of Object.values(byRootMap)) {
    if (!byRoot || typeof byRoot !== 'object') continue;
    const row = byRoot[delegateId];
    if (!row) continue;
    const st = ensureState(delegateId);
    if (row.delegateName || row.name) st.name = row.delegateName || row.name;
    if (row.project) st.project = row.project;
    if (row.task) st.task = row.task;
    if (row.startedAt) st.startedAt = parseTimestampMs(row.startedAt) || st.startedAt;
    if (row.currentTool) st.currentTool = row.currentTool;
    if (row.frozen) {
      st.status = 'frozen';
      st.freezeReason = row.freezeReason || '';
    } else if (row.done) {
      st.status = 'completed';
    } else if (row.status) {
      st.status = mapSnapshotStatus(row.status);
    }
    return true;
  }
  return false;
}

function hydrateDelegateCard(delegateId, opts = {}) {
  if (!delegateId) return;
  if (!opts.force && inflightHydrations.has(delegateId)) return;

  const p = (async () => {
    try {
      const res = await fetch(
        `/api/delegates/${encodeURIComponent(delegateId)}/card`,
        { headers: { ...authHeaders() } }
      );
      if (!res.ok) return;
      const data = await res.json().catch(() => null);
      if (!data || data.found === false) return;

      const st = ensureState(delegateId);
      if (data.name) st.name = data.name;
      if (data.project) st.project = data.project;
      if (data.brief && !st.task) st.task = data.brief;
      if (data.executor && !st.executor) st.executor = data.executor;
      if (data.errorFirstLine) st.errorFirstLine = data.errorFirstLine;
      if (data.resultSummary) st.resultSummary = data.resultSummary;

      const createdMs = parseTimestampMs(data.createdAt);
      if (createdMs > 0) st.startedAt = createdMs;
      const completedMs = parseTimestampMs(data.completedAt || data.statusAt);
      if (completedMs > 0) st.completedAt = completedMs;

      const nextStatus = mapWireStatus(data.status);
      // Do not clobber newer live WS state with an older non-terminal snapshot
      if (nextStatus !== 'unknown') {
        if (!st.lastWsEventAt || TERMINAL_STATUSES.has(nextStatus) || opts.force) {
          st.status = nextStatus;
        }
      }
      refreshCardsForId(delegateId);
    } catch {
      // Non-critical: offline/mock mode or transient network error
    } finally {
      inflightHydrations.delete(delegateId);
    }
  })();

  inflightHydrations.set(delegateId, p);
}

function matchMsgDelegateIds(msg) {
  const candidates = [];
  if (msg?.nodeSessionId) candidates.push(String(msg.nodeSessionId));
  if (msg?.agentId && String(msg.agentId) !== String(msg.nodeSessionId || '')) {
    candidates.push(String(msg.agentId));
  }
  if (msg?.sessionId && !candidates.includes(String(msg.sessionId))) {
    candidates.push(String(msg.sessionId));
  }
  return candidates.filter((id) => cardElements.has(id) || delegateStates.has(id));
}

function ensureWsSubscribed() {
  if (wsSubscribed) return;
  wsSubscribed = true;

  onMessage('agentStart', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.status = 'running';
      st.phase = '';
      st.currentTool = '';
      st.freezeReason = '';
      st.waitingMode = '';
      if (msg.delegateName || msg.name) st.name = msg.delegateName || msg.name;
      if (msg.project) st.project = msg.project;
      if (msg.taskDescription && !st.task) st.task = msg.taskDescription;
      st.startedAt = parseTimestampMs(msg.startedAt) || st.startedAt || Date.now();
      st.completedAt = 0;
      refreshCardsForId(id);
    }
  });

  onMessage('agentThinking', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      if (!TERMINAL_STATUSES.has(st.status)) {
        st.status = 'running';
        st.phase = 'thinking';
        st.currentTool = '';
        refreshCardsForId(id);
      }
    }
  });

  onMessage('agentTextDelta', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      if (!TERMINAL_STATUSES.has(st.status)) {
        st.status = 'running';
        st.phase = 'responding';
        st.currentTool = '';
        refreshCardsForId(id);
      }
    }
  });

  onMessage('agentToolStart', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      if (!TERMINAL_STATUSES.has(st.status)) {
        st.status = 'running';
        st.phase = 'tool';
        st.currentTool = msg.label ? String(msg.label).split('\n')[0].trim() : '';
        refreshCardsForId(id);
      }
    }
  });

  onMessage('agentToolEnd', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      if (!TERMINAL_STATUSES.has(st.status)) {
        st.currentTool = '';
        st.phase = 'thinking';
        refreshCardsForId(id);
      }
    }
  });

  const handleDone = (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.currentTool = '';
      st.completedAt = Date.now();
      if (msg.isError || msg.error || msg.status === 'failed') {
        st.status = 'failed';
        st.errorFirstLine = firstLine(msg.error || msg.summary || '');
      } else if (msg.status === 'cancelled' || msg.status === 'canceled') {
        st.status = 'cancelled';
      } else if (msg.status === 'ready-to-merge') {
        st.status = 'ready-to-merge';
        if (msg.summary) st.resultSummary = String(msg.summary);
      } else {
        st.status = 'completed';
        if (msg.summary) st.resultSummary = String(msg.summary);
      }
      refreshCardsForId(id);
      hydrateDelegateCard(id, { force: true });
    }
  };
  onMessage('agentDone', handleDone);
  onMessage('agentEnd', handleDone);

  onMessage('interrupted', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.currentTool = '';
      st.status = 'interrupted';
      st.completedAt = Date.now();
      refreshCardsForId(id);
    }
  });

  const handleFreeze = (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.currentTool = '';
      st.status = 'frozen';
      st.freezeReason =
        msg.frozenReasonLabel || msg.frozenReason || msg.reason || '';
      refreshCardsForId(id);
    }
  };
  onMessage('agentFrozen', handleFreeze);
  onMessage('delegateFrozen', handleFreeze);
  onMessage('delegateFrozenDormant', handleFreeze);

  const handleResume = (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.status = 'running';
      st.freezeReason = '';
      st.phase = 'thinking';
      st.completedAt = 0;
      refreshCardsForId(id);
    }
  };
  onMessage('agentResumed', handleResume);
  onMessage('delegateWoken', handleResume);

  onMessage('delegateWaiting', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.waitingMode = msg.mode || 'standby';
      if (msg.detail) st.phase = String(msg.detail);
      refreshCardsForId(id);
    }
  });

  onMessage('activeAgents', (msg) => {
    const agents = Array.isArray(msg?.agents) ? msg.agents : [];
    for (const a of agents) {
      const id = a?.sessionId || a?.agentId;
      if (!id || (!cardElements.has(id) && !delegateStates.has(id))) continue;
      const st = ensureState(id);
      if (a.delegateName || a.agentName) st.name = a.delegateName || a.agentName;
      if (a.project) st.project = a.project;
      if (a.task && !st.task) st.task = a.task;
      if (a.startedAt) st.startedAt = parseTimestampMs(a.startedAt) || st.startedAt;
      if (a.freeze) {
        st.status = 'frozen';
        st.freezeReason = a.freeze.reasonLabel || a.freeze.reason || '';
      } else if (a.status) {
        st.status = mapSnapshotStatus(a.status);
      }
      refreshCardsForId(id);
    }
  });
}

/**
 * Parse Delegate tool input & result to extract the spawned delegate identity.
 * @param {{ label?: string, inputJson?: any, content?: string, isError?: boolean }} opts
 */
export function parseDelegateToolInfo(opts) {
  if (!opts || opts.isError) return null;
  const toolName = String(opts.label || '')
    .split('(')[0]
    .split('\n')[0]
    .trim();
  if (toolName !== 'Delegate') return null;

  const content = typeof opts.content === 'string' ? opts.content : '';
  let delegateId = '';
  let quotableName = '';

  const tokenMatch = content.match(/\{\{delegate:([^\s|}]+)(?:\|([^}]+))?\}\}/);
  if (tokenMatch) {
    delegateId = tokenMatch[1].trim();
    quotableName = (tokenMatch[2] || '').trim();
  }
  if (!delegateId) {
    const sessMatch = content.match(
      /\bsession\s+((?:delegate|external|subtask)-[A-Za-z0-9_-]+)/i
    );
    if (sessMatch) delegateId = sessMatch[1].trim();
  }
  if (!delegateId) {
    const addrMatch = content.match(/\bdelegate:([A-Za-z0-9_-]+)/);
    if (addrMatch) delegateId = addrMatch[1].trim();
  }
  if (!delegateId) return null;

  let inp = null;
  if (opts.inputJson) {
    try {
      inp =
        typeof opts.inputJson === 'string'
          ? JSON.parse(opts.inputJson)
          : opts.inputJson;
    } catch {
      inp = null;
    }
  }

  let project = (inp && typeof inp.project === 'string' ? inp.project.trim() : '');
  if (!project) {
    const projMatch = content.match(/\(project\s+'([^']+)'\)/);
    if (projMatch) project = projMatch[1].trim();
  }

  const name =
    (inp && typeof inp.name === 'string' && inp.name.trim()) ||
    quotableName ||
    delegateId;

  const task =
    (inp && typeof inp.task === 'string' && inp.task.trim()) ||
    (inp && typeof inp.prompt === 'string' && inp.prompt.trim()) ||
    '';

  let executor =
    (inp && typeof inp.executor === 'string' && inp.executor.trim()) || '';
  if (!executor) {
    const execMatch = content.match(/^Executor:\s*([^;\n]+)/m);
    if (execMatch) executor = execMatch[1].trim();
  }

  return { delegateId, name, project, task, executor };
}

/**
 * Build a `.row.card-content.nf-delegate-card-row` element for a Delegate tool call,
 * or return `null` if the tool call is not a successful Delegate launch.
 * @param {{ label?: string, inputJson?: any, content?: string, isError?: boolean, sessionId?: string }} opts
 * @returns {HTMLElement|null}
 */
export function delegateCardRowForTool(opts) {
  const info = parseDelegateToolInfo(opts);
  if (!info) return null;

  ensureWsSubscribed();

  const st = ensureState(info.delegateId, {
    name: info.name,
    project: info.project,
    task: info.task,
    executor: info.executor,
    status: 'running',
  });
  seedFromSessionBgAgents(info.delegateId);

  const row = document.createElement('div');
  row.className = 'row card-content nf-delegate-card-row';
  row.dataset.delegateCardId = info.delegateId;

  const host = document.createElement('div');
  const card = document.createElement('div');
  card.className = 'nf-delegate-card';
  card.setAttribute('role', 'button');
  card.tabIndex = 0;
  card.dataset.delegateId = info.delegateId;

  const top = document.createElement('div');
  top.className = 'nf-dc-top';

  const dot = document.createElement('span');
  dot.className = 'nf-dc-dot';
  dot.setAttribute('aria-hidden', 'true');

  const nameEl = document.createElement('span');
  nameEl.className = 'nf-dc-name';

  const statusEl = document.createElement('span');
  statusEl.className = 'nf-dc-status';

  const chevron = document.createElement('span');
  chevron.className = 'nf-dc-chevron';
  chevron.setAttribute('aria-hidden', 'true');
  chevron.textContent = '›';

  top.append(dot, nameEl, statusEl, chevron);

  const sub = document.createElement('div');
  sub.className = 'nf-dc-sub';

  const phaseEl = document.createElement('span');
  phaseEl.className = 'nf-dc-phase';

  const elapsedEl = document.createElement('span');
  elapsedEl.className = 'nf-dc-elapsed';

  sub.append(phaseEl, elapsedEl);
  card.append(top, sub);
  host.appendChild(card);
  row.appendChild(host);

  let els = cardElements.get(info.delegateId);
  if (!els) {
    els = new Set();
    cardElements.set(info.delegateId, els);
  }
  els.add(card);

  const openDetails = (e) => {
    e.stopPropagation();
    const latest = delegateStates.get(info.delegateId) || st;
    void import('./bgAgentPopup.js').then(({ openStepPopup }) => {
      openStepPopup(
        info.delegateId,
        latest.name || info.name,
        latest.task || info.task
      );
    });
  };
  card.addEventListener('click', openDetails);
  card.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      openDetails(e);
    }
  });

  renderCardElement(card, st);
  syncElapsedTimer();
  hydrateDelegateCard(info.delegateId);

  return row;
}
