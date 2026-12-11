// todoStore.js — 自动任务（EventTask）前端状态仓
import state from './state.js';
import { sendWs, onMessage, onReconnect } from './ws.js';

const FRAME = {
  listEvent: 'listEventTasks',
  createEvent: 'createEventTask',
  updateEvent: 'updateEventTask',
  toggleEvent: 'toggleEventTask',
  deleteEvent: 'deleteEventTask',
  fireEventNow: 'fireEventTaskNow',
  previewEvent: 'previewEventTask',
};

/** @type {Array<any>} */
let eventTasks = [];
let pullStarted = false;
let wired = false;

const listeners = new Set();
const previewListeners = new Set();
function emit() {
  for (const fn of listeners) {
    try { fn(); } catch { /* listener 断链不传染 */ }
  }
}
function emitPreview(msg) {
  for (const fn of previewListeners) {
    try { fn(msg); } catch { /* listener 断链不传染 */ }
  }
}

function currentSessionId() { return (state && state.activeSessionId) || ''; }
function currentBotId() { return (state && state.activeBotId) || ''; }

function matchesCurrentBotScope(task) {
  if (!task) return false;
  const bid = currentBotId();
  const sid = currentSessionId();
  if (!bid && !sid) return true;
  const tBid = String(task.botId || '').trim();
  const tSid = String(task.targetSessionId || task.sessionId || '').trim();
  if (bid) {
    if (tBid) return tBid === bid;
    return bid === 'bot-default' || (sid && tSid === sid);
  }
  return !sid || tSid === sid;
}

function refreshEventTasks() {
  sendWs({ type: FRAME.listEvent });
}

function eventTaskListHandler(msg) {
  eventTasks = Array.isArray(msg?.tasks) ? msg.tasks.slice() : [];
  emit();
}

function eventTaskUpsertHandler(msg) {
  const t = msg && msg.task;
  if (!t || !t.id) return;
  const i = eventTasks.findIndex((x) => x.id === t.id);
  if (i >= 0) eventTasks[i] = t;
  else eventTasks.unshift(t);
  emit();
}

function eventTaskDeletedHandler(msg) {
  const id = msg && msg.id;
  if (!id) return;
  eventTasks = eventTasks.filter((x) => x.id !== id);
  emit();
}

function wire() {
  if (wired) return;
  wired = true;
  onMessage('eventTaskList', eventTaskListHandler);
  onMessage('eventTaskCreated', eventTaskUpsertHandler);
  onMessage('eventTaskUpdated', eventTaskUpsertHandler);
  onMessage('eventTaskDeleted', eventTaskDeletedHandler);
  onMessage('eventTasksUpdated', () => refreshEventTasks());
  onMessage('eventTaskPreview', (msg) => emitPreview({ ok: true, ...msg }));
  onMessage('eventTaskFormFallback', (msg) => emitPreview({ ok: false, ...msg }));
  onReconnect(() => refreshEventTasks());
}

function subscribePreview(fn) {
  init();
  previewListeners.add(fn);
  return () => previewListeners.delete(fn);
}

function previewEventTask({ originalInput, cron, timeZone } = {}) {
  const frame = {
    type: FRAME.previewEvent,
    originalInput: String(originalInput || cron || '').trim(),
  };
  if (cron) frame.cron = String(cron).trim();
  if (timeZone) frame.timeZone = timeZone;
  sendWs(frame);
}

function init() {
  wire();
  if (!pullStarted) {
    pullStarted = true;
    refreshEventTasks();
  }
}

function subscribe(fn) {
  init();
  listeners.add(fn);
  return () => listeners.delete(fn);
}

/** @param {{ title?: string, content?: string, kind?: string, triggerAt?: number|null, repeat?: string|null, cron?: string|null, probeParam?: string|null, intervalMs?: number|null, targetSessionId?: string|null, botId?: string|null }} [opts] */
function createEventTask({ title, content, kind = 'scheduled', triggerAt, repeat, cron, probeParam, intervalMs, targetSessionId, botId } = {}) {
  const cleanContent = String(content || title || '').trim();
  if (!cleanContent) return false;
  const cleanTitle = String(title || '').trim() || cleanContent.split('\n')[0].slice(0, 48);
  const frame = {
    type: FRAME.createEvent,
    title: cleanTitle,
    content: cleanContent,
    kind,
  };
  if (Number.isFinite(triggerAt)) frame.triggerAt = triggerAt;
  if (repeat) frame.repeat = repeat;
  if (cron) frame.cron = String(cron).trim();
  if (probeParam) frame.probeParam = probeParam;
  if (Number.isFinite(intervalMs)) frame.intervalMs = intervalMs;
  const sid = targetSessionId || currentSessionId();
  if (sid) frame.targetSessionId = sid;
  const bid = botId || currentBotId();
  if (bid) frame.botId = bid;
  sendWs(frame);
  return true;
}

function updateEventTask(id, patch = {}) {
  if (!id) return;
  const frame = { type: FRAME.updateEvent, id };
  if (typeof patch.title === 'string' && patch.title.trim()) frame.title = patch.title.trim();
  if (typeof patch.content === 'string' && patch.content.trim()) frame.content = patch.content.trim();
  if (typeof patch.kind === 'string') frame.kind = patch.kind;
  if (Number.isFinite(patch.triggerAt)) frame.triggerAt = patch.triggerAt;
  if ('repeat' in patch) frame.repeat = patch.repeat || null;
  if ('cron' in patch) frame.cron = patch.cron ? String(patch.cron).trim() : null;
  if (typeof patch.probeParam === 'string' && patch.probeParam.trim()) frame.probeParam = patch.probeParam.trim();
  if (Number.isFinite(patch.intervalMs)) frame.intervalMs = patch.intervalMs;
  sendWs(frame);
}

function toggleEventTask(id) {
  if (!id) return;
  const t = eventTasks.find((x) => x.id === id);
  if (t) {
    t.status = t.status === 'running' ? 'paused' : 'running';
    emit();
  }
  sendWs({ type: FRAME.toggleEvent, id });
}

function deleteEventTask(id) {
  if (!id) return;
  eventTasks = eventTasks.filter((x) => x.id !== id);
  emit();
  sendWs({ type: FRAME.deleteEvent, id });
}

function fireEventTaskNow(id) {
  if (!id) return;
  const t = eventTasks.find((x) => x.id === id);
  if (t) {
    t.lastFiredAt = Date.now();
    t.lastResultSummary = '已立即转发至 Bot 会话';
    emit();
  }
  sendWs({ type: FRAME.fireEventNow, id });
}

export const todoStore = {
  init,
  subscribe,
  subscribePreview,
  items: () => [],
  openItems: () => [],
  eventTasks: () => eventTasks.filter(matchesCurrentBotScope),
  refreshEventTasks,
  previewEventTask,
  createEventTask,
  updateEventTask,
  toggleEventTask,
  deleteEventTask,
  fireEventTaskNow,
};
