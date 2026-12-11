// scheduled-task.js — 自动任务面板 (#reminder-panel) 宿主壳（由 todoV2Panel.js 渲染 EventTask + Daemon）
import state from './state.js';
import { key } from './branding.js';
import { createIconsIn } from './utils.js';
import { mountAutoTaskPanel } from './todoV2Panel.js';
import { todoStore } from './todoStore.js';

/** @type {ReturnType<typeof mountAutoTaskPanel> | null} */
let autoTaskMount = null;
let panelOpen = false;

const PANEL_OPEN_KEY = key('reminder_panel_open');

function $(sel) { return document.querySelector(sel); }

function mobileLayerOn() {
  return document.body.classList.contains('mobile-layer');
}

function loadPanelOpen() {
  try { return localStorage.getItem(PANEL_OPEN_KEY) === 'true'; }
  catch (_) { return false; }
}

function savePanelOpen(open) {
  try { localStorage.setItem(PANEL_OPEN_KEY, open ? 'true' : 'false'); }
  catch (_) {}
}

function updateBadge() {
  const activeCount = todoStore.eventTasks().filter((t) => t.status === 'running').length;
  const label = activeCount > 99 ? '99+' : String(activeCount);

  const btn = $('#reminder-btn');
  if (btn) {
    let badge = btn.querySelector('.reminder-badge');
    if (activeCount > 0) {
      if (!badge) {
        badge = document.createElement('span');
        badge.className = 'reminder-badge';
        btn.appendChild(badge);
      }
      badge.textContent = label;
      badge.classList.remove('overdue');
    } else if (badge) {
      badge.remove();
    }
  }

  const pillBadges = document.querySelectorAll('button[data-bot-action="auto-tasks"] .bot-pill-badge');
  for (const el of pillBadges) {
    if (!(el instanceof HTMLElement)) continue;
    if (activeCount > 0) {
      el.hidden = false;
      el.textContent = label;
    } else {
      el.hidden = true;
      el.textContent = '0';
    }
  }
}

/** 自动任务面（顶栏时钟浮层 & 手机工作台「自动任务」页）：独立挂载 mountAutoTaskPanel。 */
function renderReminderPanel() {
  const body = /** @type {HTMLElement|null} */ ($('#reminder-panel .reminder-panel-body'));
  if (!body) return;
  if (!autoTaskMount || !body.querySelector('.v2-auto-shell')) {
    if (autoTaskMount) autoTaskMount.destroy();
    autoTaskMount = mountAutoTaskPanel(body, {
      isMobile: mobileLayerOn(),
      showHeader: false,
      onClose: () => closePanel(),
      onCountChange: (running) => {
        const countEl = $('#reminder-panel .reminder-panel-count');
        if (countEl) countEl.textContent = running > 0 ? String(running) : '';
      },
    });
  } else {
    autoTaskMount.setMobile(mobileLayerOn());
  }
}

function openPanel() {
  const panel = $('#reminder-panel');
  if (!panel) return;
  panelOpen = true;
  panel.classList.add('open');
  savePanelOpen(true);

  renderReminderPanel();
  todoStore.refreshEventTasks();

  if (typeof lucide !== 'undefined') createIconsIn(panel);
}

function closePanel() {
  const panel = $('#reminder-panel');
  if (!panel) return;
  panelOpen = false;
  panel.classList.remove('open');
  savePanelOpen(false);
}

function togglePanel() {
  if (panelOpen) closePanel();
  else openPanel();
}

export function initScheduledTask() {
  const reminderBtn = $('#reminder-btn');
  if (reminderBtn) {
    reminderBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      togglePanel();
    });
  }

  const createBtn = $('#reminder-create-btn');
  if (createBtn) {
    createBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      renderReminderPanel();
      if (autoTaskMount) autoTaskMount.openCreate();
    });
  }

  todoStore.init();
  todoStore.subscribe(() => updateBadge());
  renderReminderPanel();
  todoStore.refreshEventTasks();
  updateBadge();

  document.addEventListener('click', (e) => {
    const panel = $('#reminder-panel');
    if (!(e.target instanceof Node) || !e.target.isConnected) return;
    const hit = /** @type {Element} */ (e.target);
    if (panel && panelOpen && !panel.contains(hit) && !hit.closest('#reminder-btn')
        && !hit.closest('.mf-drawer')) {
      closePanel();
    }
  });

  if (loadPanelOpen()) {
    const panel = $('#reminder-panel');
    if (panel) {
      panelOpen = true;
      panel.classList.add('open');
    }
  }
}

export function refreshScheduledTasks(_sessionId) {
  if (state.activeSessionId) {
    todoStore.refreshEventTasks();
  }
  updateBadge();
}
