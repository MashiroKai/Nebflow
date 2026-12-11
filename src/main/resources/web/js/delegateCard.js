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
 * @property {string} model
 * @property {{ additions: number, deletions: number, files?: number } | null} diffStats
 * @property {{ inputTokens: number, outputTokens: number, cacheReadTokens?: number, cacheWriteTokens?: number, totalTokens: number, rounds?: number } | null} tokenUsage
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

/** @type {Map<string, number>} */
const throttledRefreshTimers = new Map();

const STREAM_THROTTLE_MS = 1500;
const ELAPSED_TICK_MS = 5000;

let wsSubscribed = false;
let elapsedTimerId = null;

const STATUS_LABELS = {
  running: '运行中',
  waiting: '等待中',
  standby: '待命',
  frozen: '已暂停',
  restarting: '恢复中',
  'pending-recovery': '待恢复',
  interrupted: '已中断',
  blocked: '受阻',
  completed: '已完成',
  failed: '失败',
  cancelled: '已取消',
  'ready-to-merge': '待合并',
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

function formatModelName(raw) {
  if (typeof raw !== 'string') return '';
  const trimmed = raw.trim();
  if (!trimmed) return '';
  const slashIdx = trimmed.indexOf('/');
  return slashIdx > 0 ? trimmed.slice(slashIdx + 1).trim() : trimmed;
}

function formatCompactTokens(raw) {
  const n = Number(raw);
  if (!Number.isFinite(n) || n <= 0) return '';
  if (n < 1000) return `${Math.round(n)}`;
  if (n < 1_000_000) {
    const k = n / 1000;
    const str = k >= 100 ? Math.round(k).toString() : k.toFixed(1).replace(/\.0$/, '');
    return `${str}k`;
  }
  const m = n / 1_000_000;
  return `${m.toFixed(2).replace(/\.?0+$/, '')}M`;
}

function normalizeDiffStats(raw) {
  if (!raw || typeof raw !== 'object') return null;
  const additions = Number(raw.additions ?? raw.added ?? 0) || 0;
  const deletions = Number(raw.deletions ?? raw.removed ?? 0) || 0;
  const files = Number(raw.files ?? 0) || 0;
  if (additions <= 0 && deletions <= 0) return null;
  return { additions, deletions, files };
}

function normalizeTokenUsage(raw) {
  if (!raw || typeof raw !== 'object') return null;
  const inputTokens = Math.max(0, Number(raw.inputTokens ?? 0) || 0);
  const outputTokens = Math.max(0, Number(raw.outputTokens ?? 0) || 0);
  const cacheReadTokens = Math.max(0, Number(raw.cacheReadTokens ?? 0) || 0);
  const cacheWriteTokens = Math.max(0, Number(raw.cacheWriteTokens ?? 0) || 0);
  const totalTokens = Math.max(
    0,
    Number(raw.totalTokens ?? inputTokens + outputTokens) || 0
  );
  const hasNetTokens =
    raw.netTokens !== undefined &&
    raw.netTokens !== null &&
    Number.isFinite(Number(raw.netTokens));
  const netTokens = hasNetTokens
    ? Math.max(0, Number(raw.netTokens))
    : totalTokens;
  const displayTokens = hasNetTokens ? netTokens : totalTokens;
  const rounds = Math.max(0, Number(raw.rounds ?? 0) || 0);
  if (displayTokens <= 0 && totalTokens <= 0) return null;
  return {
    inputTokens,
    outputTokens,
    cacheReadTokens,
    cacheWriteTokens,
    totalTokens,
    netTokens,
    displayTokens,
    hasNetTokens,
    rounds,
  };
}

function getStatusLabel(st) {
  if (st.status === 'waiting') {
    if (st.waitingMode === 'bg-task') return '等待后台';
    if (st.waitingMode === 'subagent') return '等待子代理';
    if (st.waitingMode === 'ask-host') return '等待确认';
    return STATUS_LABELS.waiting;
  }
  return STATUS_LABELS[st.status] || STATUS_LABELS.unknown;
}

function mapWireStatus(wire) {
  switch (wire) {
    case 'running':
      return 'running';
    case 'waiting':
      return 'waiting';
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
    case 'pending-recovery':
      return 'pending-recovery';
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
  if (s === 'waiting' || s === 'waitingforuser' || s === 'waiting-input') return 'waiting';
  if (s === 'standby') return 'standby';
  if (s === 'frozen') return 'frozen';
  if (s === 'pending-recovery') return 'pending-recovery';
  if (s === 'interrupted') return 'interrupted';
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
    if (st.waitingMode === 'merge') return '等待合并';
    if (st.waitingMode === 'standby') return '等待指令中';
    if (st.currentTool) return `正在调用 ${st.currentTool}`;
    if (st.phase === 'thinking') return '思考中…';
    if (st.phase === 'responding') return '生成回复中…';
    if (st.phase && st.phase !== 'tool') return st.phase;
    return firstLine(st.task) || '后台执行中…';
  }
  if (st.status === 'waiting') {
    if (st.waitingMode === 'bg-task') return '正在等待后台任务完成';
    if (st.waitingMode === 'subagent') return '正在等待子代理完成';
    if (st.waitingMode === 'ask-host') return '等待人工确认中';
    if (st.waitingMode === 'standby') return '待命中，等待进一步指令';
    return '等待继续执行';
  }
  if (st.status === 'restarting') {
    return '正在恢复执行…';
  }
  if (st.status === 'frozen') {
    return st.freezeReason ? `已暂停：${st.freezeReason}` : '已暂停，等待继续';
  }
  if (st.status === 'pending-recovery') {
    return '进程重启中断，点击查看或恢复';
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
  if (
    TERMINAL_STATUSES.has(st.status) ||
    st.status === 'interrupted' ||
    st.status === 'pending-recovery'
  ) {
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
    }, ELAPSED_TICK_MS);
  } else if (!hasRunning && elapsedTimerId !== null) {
    window.clearInterval(elapsedTimerId);
    elapsedTimerId = null;
  }
}

/** @type {WeakMap<HTMLElement, { sig: string, addText: string, addNum: number, delText: string, delNum: number, tokText: string, tokNum: number }>} */
const prevMetaState = new WeakMap();

function renderFlipText(targetEl, nextText, prevText, dir) {
  targetEl.textContent = '';
  const shouldFlip = Boolean(prevText && prevText !== nextText);
  if (!shouldFlip) {
    targetEl.textContent = nextText;
    return;
  }
  const offset = nextText.length - prevText.length;
  for (let i = 0; i < nextText.length; i++) {
    const ch = nextText[i];
    if (ch === ' ') {
      targetEl.appendChild(document.createTextNode(' '));
      continue;
    }
    const span = document.createElement('span');
    span.className = 'nf-dc-flip-char';
    span.textContent = ch;
    const prevIdx = i - offset;
    const prevCh = prevIdx >= 0 && prevIdx < prevText.length ? prevText[prevIdx] : '';
    if (prevCh !== ch && /[0-9.]/.test(ch)) {
      span.dataset.prev = prevCh || ' ';
      span.classList.add(dir === 'down' ? 'is-flipping-down' : 'is-flipping-up');
    }
    targetEl.appendChild(span);
  }
}

function renderMetaRow(el, st) {
  const modelName = formatModelName(st.model);
  const diff = normalizeDiffStats(st.diffStats);
  const usage = normalizeTokenUsage(st.tokenUsage);

  const existing = /** @type {HTMLElement|null} */ (el.querySelector('.nf-dc-meta'));
  if (!modelName && !diff && !usage) {
    if (existing) existing.remove();
    prevMetaState.delete(el);
    return;
  }

  const addText = diff && diff.additions > 0 ? `+${diff.additions}` : '';
  const delText = diff && diff.deletions > 0 ? `-${diff.deletions}` : '';
  const tokText = usage ? `${formatCompactTokens(usage.displayTokens)} tok` : '';
  const sig = `${modelName}|${addText}|${delText}|${tokText}|${diff ? diff.files : 0}`;
  const prev = prevMetaState.get(el);
  if (prev && prev.sig === sig && existing) {
    return;
  }

  let metaEl = existing;
  if (!metaEl) {
    metaEl = document.createElement('div');
    metaEl.className = 'nf-dc-meta';
    el.appendChild(metaEl);
  }

  metaEl.textContent = '';

  if (modelName) {
    const modelEl = document.createElement('span');
    modelEl.className = 'nf-dc-model';
    modelEl.textContent = modelName;
    modelEl.title = st.model && st.model !== modelName ? `${st.model}` : modelName;
    metaEl.appendChild(modelEl);
  }

  if (diff || usage) {
    const rightEl = document.createElement('span');
    rightEl.className = 'nf-dc-meta-right';

    if (diff) {
      const diffEl = document.createElement('span');
      diffEl.className = 'nf-dc-diff';
      const filesPart = diff.files > 0 ? `变更 ${diff.files} 个文件 · ` : '';
      diffEl.title = `${filesPart}+${diff.additions} / -${diff.deletions}`;

      if (addText) {
        const addEl = document.createElement('span');
        addEl.className = 'nf-dc-diff-add';
        const dir = prev && diff.additions < prev.addNum ? 'down' : 'up';
        renderFlipText(addEl, addText, prev ? prev.addText : '', dir);
        diffEl.appendChild(addEl);
      }
      if (delText) {
        const delEl = document.createElement('span');
        delEl.className = 'nf-dc-diff-del';
        const dir = prev && diff.deletions < prev.delNum ? 'down' : 'up';
        renderFlipText(delEl, delText, prev ? prev.delText : '', dir);
        diffEl.appendChild(delEl);
      }
      rightEl.appendChild(diffEl);
    }

    if (usage) {
      const tokEl = document.createElement('span');
      tokEl.className = 'nf-dc-tokens';
      const dir = prev && usage.displayTokens < prev.tokNum ? 'down' : 'up';
      renderFlipText(tokEl, tokText, prev ? prev.tokText : '', dir);
      const parts =
        usage.hasNetTokens && usage.netTokens !== usage.totalTokens
          ? [
              `净消耗 ${usage.displayTokens.toLocaleString('en-US')}`,
              `输入 ${usage.inputTokens.toLocaleString('en-US')}`,
              `输出 ${usage.outputTokens.toLocaleString('en-US')}`,
              `累计请求 ${usage.totalTokens.toLocaleString('en-US')}`,
            ]
          : [
              `输入 ${usage.inputTokens.toLocaleString('en-US')}`,
              `输出 ${usage.outputTokens.toLocaleString('en-US')}`,
              `合计 ${usage.totalTokens.toLocaleString('en-US')} tokens`,
            ];
      if (usage.cacheReadTokens > 0) {
        parts.push(`缓存命中 ${usage.cacheReadTokens.toLocaleString('en-US')}`);
      }
      tokEl.title = parts.join(' · ');
      rightEl.appendChild(tokEl);
    }

    metaEl.appendChild(rightEl);
  }

  prevMetaState.set(el, {
    sig,
    addText,
    addNum: diff ? diff.additions : 0,
    delText,
    delNum: diff ? diff.deletions : 0,
    tokText,
    tokNum: usage ? usage.displayTokens : 0,
  });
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

  const statusLabel = getStatusLabel(st);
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

  renderMetaRow(el, st);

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

function scheduleThrottledRefresh(delegateId, delayMs = STREAM_THROTTLE_MS) {
  if (throttledRefreshTimers.has(delegateId)) return;
  const timerId = window.setTimeout(() => {
    throttledRefreshTimers.delete(delegateId);
    refreshCardsForId(delegateId);
  }, delayMs);
  throttledRefreshTimers.set(delegateId, timerId);
}

function flushImmediateRefresh(delegateId) {
  const pending = throttledRefreshTimers.get(delegateId);
  if (pending !== undefined) {
    window.clearTimeout(pending);
    throttledRefreshTimers.delete(delegateId);
  }
  refreshCardsForId(delegateId);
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
      model: formatModelName(seed.model || ''),
      diffStats: normalizeDiffStats(seed.diffStats),
      tokenUsage: normalizeTokenUsage(seed.tokenUsage),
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
    if (seed.model && !st.model) st.model = formatModelName(seed.model);
  }
  return st;
}

function applySnapshotRowToState(st, row) {
  if (!row || typeof row !== 'object') return;
  if (row.delegateName || row.agentName || row.name) {
    st.name = row.delegateName || row.agentName || row.name;
  }
  if (row.project) st.project = row.project;
  if (row.task && !st.task) st.task = row.task;
  if (row.startedAt) st.startedAt = parseTimestampMs(row.startedAt) || st.startedAt;
  if (row.currentTool) st.currentTool = row.currentTool;
  if (row.model) st.model = formatModelName(row.model);

  const isFrozen =
    (row.freeze && typeof row.freeze === 'object' ? Boolean(row.freeze.frozen) : false) ||
    Boolean(row.frozen);
  const bgWaitingCount = Number(row.bgWaitingCount || 0) || 0;
  const outstandingSubagents = Number(row.outstandingSubagents || 0) || 0;

  if (row.ended && row.taskStatus) {
    st.status = mapWireStatus(row.taskStatus);
    st.waitingMode = '';
    st.freezeReason = '';
  } else if (row.done) {
    st.status = 'completed';
    st.waitingMode = '';
    st.freezeReason = '';
  } else if (bgWaitingCount > 0) {
    st.status = 'waiting';
    st.waitingMode = 'bg-task';
    st.freezeReason = '';
  } else if (outstandingSubagents > 0) {
    st.status = 'waiting';
    st.waitingMode = 'subagent';
    st.freezeReason = '';
  } else if (row.standbySince) {
    st.status = 'standby';
    st.waitingMode = 'standby';
    st.freezeReason = '';
  } else if (isFrozen) {
    const autoRecoverable = Boolean(row.freeze?.autoRecoverable || row.autoRecoverable);
    const reason = row.freeze?.reasonLabel || row.freeze?.reason || row.freezeReason || '';
    if (autoRecoverable) {
      st.status = 'waiting';
      st.waitingMode = '';
      st.freezeReason = '';
    } else {
      st.status = 'frozen';
      st.waitingMode = '';
      st.freezeReason = reason;
    }
  } else if (row.activeState === 'pending-recovery' || row.taskStatus === 'pending-recovery') {
    st.status = 'pending-recovery';
    st.waitingMode = '';
  } else if (row.status) {
    st.status = mapSnapshotStatus(row.status);
    if (st.status !== 'waiting' && st.status !== 'standby') {
      st.waitingMode = '';
    }
  }
}

function seedFromSessionBgAgents(delegateId) {
  const byRootMap = state.sessionBgAgents || {};
  for (const byRoot of Object.values(byRootMap)) {
    if (!byRoot || typeof byRoot !== 'object') continue;
    const row = byRoot[delegateId];
    if (!row) continue;
    const st = ensureState(delegateId);
    applySnapshotRowToState(st, row);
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
      if (data.model) st.model = formatModelName(data.model);
      const nextDiff = normalizeDiffStats(data.diffStats);
      if (nextDiff) st.diffStats = nextDiff;
      const nextUsage = normalizeTokenUsage(data.tokenUsage);
      if (nextUsage) st.tokenUsage = nextUsage;
      if (typeof data.waitingReason === 'string') {
        st.waitingMode = data.waitingReason;
      }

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
      flushImmediateRefresh(delegateId);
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
      if (msg.model) st.model = formatModelName(msg.model);
      st.startedAt = parseTimestampMs(msg.startedAt) || st.startedAt || Date.now();
      st.completedAt = 0;
      flushImmediateRefresh(id);
    }
  });

  onMessage('agentThinking', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      if (!TERMINAL_STATUSES.has(st.status)) {
        const unchanged =
          st.status === 'running' && st.phase === 'thinking' && !st.currentTool;
        st.status = 'running';
        st.phase = 'thinking';
        st.currentTool = '';
        st.waitingMode = '';
        if (!unchanged) scheduleThrottledRefresh(id);
      }
    }
  });

  onMessage('agentTextDelta', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      if (!TERMINAL_STATUSES.has(st.status)) {
        const unchanged =
          st.status === 'running' && st.phase === 'responding' && !st.currentTool;
        st.status = 'running';
        st.phase = 'responding';
        st.currentTool = '';
        st.waitingMode = '';
        if (!unchanged) scheduleThrottledRefresh(id);
      }
    }
  });

  onMessage('agentToolStart', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      if (!TERMINAL_STATUSES.has(st.status)) {
        const nextTool = msg.label ? String(msg.label).split('\n')[0].trim() : '';
        const unchanged =
          st.status === 'running' && st.phase === 'tool' && st.currentTool === nextTool;
        st.status = 'running';
        st.phase = 'tool';
        st.currentTool = nextTool;
        st.waitingMode = '';
        if (!unchanged) scheduleThrottledRefresh(id);
      }
    }
  });

  onMessage('agentToolEnd', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      if (!TERMINAL_STATUSES.has(st.status)) {
        const unchanged = st.phase === 'thinking' && !st.currentTool;
        st.currentTool = '';
        st.phase = 'thinking';
        if (!unchanged) scheduleThrottledRefresh(id);
      }
    }
  });

  onMessage('usageUpdate', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      let changed = false;
      if (msg.model) {
        const nextModel = formatModelName(msg.model);
        if (nextModel && nextModel !== st.model) {
          st.model = nextModel;
          changed = true;
        }
      }
      if (msg.tokenUsage !== undefined) {
        st.tokenUsage = normalizeTokenUsage(msg.tokenUsage);
        changed = true;
      }
      if (changed) scheduleThrottledRefresh(id);
    }
  });

  onMessage('delegateStatsUpdate', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      let changed = false;
      if (msg.diffStats !== undefined) {
        st.diffStats = normalizeDiffStats(msg.diffStats);
        changed = true;
      }
      if (msg.tokenUsage !== undefined) {
        st.tokenUsage = normalizeTokenUsage(msg.tokenUsage);
        if (msg.tokenUsage?.model) {
          const nextModel = formatModelName(msg.tokenUsage.model);
          if (nextModel && nextModel !== st.model) {
            st.model = nextModel;
          }
        }
        changed = true;
      }
      if (changed) scheduleThrottledRefresh(id);
    }
  });

  const handleDone = (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.currentTool = '';
      st.waitingMode = '';
      st.completedAt = Date.now();
      if (msg.model) st.model = formatModelName(msg.model);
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
      flushImmediateRefresh(id);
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
      st.waitingMode = '';
      st.status = 'interrupted';
      st.completedAt = Date.now();
      flushImmediateRefresh(id);
    }
  });

  const handleFreeze = (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.currentTool = '';
      const reason = msg.frozenReasonLabel || msg.frozenReason || msg.reason || '';
      const autoRecoverable = Boolean(msg.autoRecoverable);
      if (autoRecoverable) {
        st.status = 'waiting';
        st.waitingMode = '';
        st.freezeReason = '';
      } else {
        st.status = 'frozen';
        st.waitingMode = '';
        st.freezeReason = reason;
      }
      flushImmediateRefresh(id);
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
      st.waitingMode = '';
      st.phase = 'thinking';
      st.completedAt = 0;
      flushImmediateRefresh(id);
    }
  };
  onMessage('agentResumed', handleResume);
  onMessage('delegateWoken', handleResume);

  onMessage('delegateWaiting', (msg) => {
    for (const id of matchMsgDelegateIds(msg)) {
      const st = ensureState(id);
      st.lastWsEventAt = Date.now();
      st.status = 'waiting';
      st.waitingMode = msg.mode || 'standby';
      if (msg.detail) st.phase = String(msg.detail);
      flushImmediateRefresh(id);
    }
  });

  onMessage('activeAgents', (msg) => {
    const agents = Array.isArray(msg?.agents) ? msg.agents : [];
    for (const a of agents) {
      const id = a?.sessionId || a?.agentId;
      if (!id || (!cardElements.has(id) && !delegateStates.has(id))) continue;
      const st = ensureState(id);
      if (TERMINAL_STATUSES.has(st.status) && !a.ended) continue;
      const prevKey = `${st.status}|${st.waitingMode}|${st.freezeReason}|${st.name}|${st.project}|${st.model}`;
      applySnapshotRowToState(st, a);
      const nextKey = `${st.status}|${st.waitingMode}|${st.freezeReason}|${st.name}|${st.project}|${st.model}`;
      if (prevKey !== nextKey) {
        flushImmediateRefresh(id);
      }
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
