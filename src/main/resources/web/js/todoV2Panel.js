// todoV2Panel.js — 自动任务（面向 Spider）独立面板组件

import { todoStore } from './todoStore.js';
import { toggleHTML } from './toggle.js';
import { setHtmlTree } from './dom.js';
import { createFab } from './components/createFab.js';
import { bindImeGuard, isImeComposing } from './imeGuard.js';

const ICON_TRASH = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18"/><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"/><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"/></svg>`;
const ICON_EDIT = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z"/></svg>`;
const ICON_ZAP = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/></svg>`;
const ICON_EMPTY = `<svg width="36" height="36" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><path d="m9 12 2 2 4-4"/></svg>`;

/**
 * @param {unknown} s
 * @returns {string}
 */
function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

/** @param {number} n */
function pad2(n) { return n < 10 ? `0${n}` : `${n}`; }

/** @param {number} ms */
function formatTimeShort(ms) {
  if (!Number.isFinite(ms)) return '';
  const d = new Date(ms);
  const now = new Date();
  const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const targetStart = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const diffDays = Math.round((targetStart - todayStart) / 86_400_000);
  const hhmm = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  if (diffDays === 0) return `今天 ${hhmm}`;
  if (diffDays === 1) return `明天 ${hhmm}`;
  if (diffDays === -1) return `昨天 ${hhmm}`;
  return `${d.getMonth() + 1}/${d.getDate()} ${hhmm}`;
}

/**
 * @param {'scheduled'|'conditional'} kind
 * @param {string} rawText
 * @param {'once'|'hourly'|'daily'|'weekly'} [repeatHint]
 */
function parseAutoSchedule(kind, rawText, repeatHint) {
  const txt = String(rawText || '').trim();
  const now = Date.now();
  if (kind === 'conditional') {
    return {
      kind: 'conditional',
      probeParam: txt || 'true',
      intervalMs: 15 * 60 * 1000,
    };
  }
  const inferRepeat = () => {
    if (txt.includes('每天')) return 'daily';
    if (txt.includes('每小时')) return 'hourly';
    if (txt.includes('每周')) return 'weekly';
    if (repeatHint && repeatHint !== 'once') return repeatHint;
    return null;
  };
  const secMatch = txt.match(/(\d+)\s*秒/);
  if (secMatch) {
    return { kind: 'scheduled', triggerAt: now + Math.max(1, Number(secMatch[1])) * 1000, repeat: inferRepeat() };
  }
  const minMatch = txt.match(/(\d+)\s*分/);
  if (minMatch) {
    return { kind: 'scheduled', triggerAt: now + Math.max(1, Number(minMatch[1])) * 60_000, repeat: inferRepeat() };
  }
  const hhmmMatch = txt.match(/(\d{1,2}):(\d{2})/);
  if (hhmmMatch) {
    const h = Math.min(23, Math.max(0, Number(hhmmMatch[1])));
    const m = Math.min(59, Math.max(0, Number(hhmmMatch[2])));
    const d = new Date();
    d.setHours(h, m, 0, 0);
    if (d.getTime() <= now) d.setDate(d.getDate() + 1);
    return { kind: 'scheduled', triggerAt: d.getTime(), repeat: inferRepeat() };
  }
  return { kind: 'scheduled', triggerAt: now + 3_600_000, repeat: inferRepeat() };
}

/** @param {any} task */
function formatAutoWhenInput(task) {
  if (!task) return '每天 09:00';
  if (task.kind === 'conditional') {
    return (task.triggerSpec && task.triggerSpec.probeParam) || 'git-tip:main';
  }
  const spec = task.triggerSpec || {};
  const at = Number.isFinite(task.nextTriggerAt) ? task.nextTriggerAt : spec.triggerAt;
  const prefix = spec.repeat === 'daily' ? '每天 ' : (spec.repeat === 'hourly' ? '每小时 ' : (spec.repeat === 'weekly' ? '每周 ' : ''));
  if (Number.isFinite(at)) {
    const d = new Date(at);
    return `${prefix}${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  }
  return '每天 09:00';
}

/** @param {string} txt */
function detectRepeatFromText(txt) {
  if (txt.includes('每天')) return 'daily';
  if (txt.includes('每小时')) return 'hourly';
  if (txt.includes('每周')) return 'weekly';
  return 'once';
}

/** @param {string} txt @param {'once'|'hourly'|'daily'|'weekly'} repeat */
function applyRepeatPrefix(txt, repeat) {
  const stripped = String(txt || '').replace(/^(每天|每小时|每周)\s*/, '').trim() || '09:00';
  if (repeat === 'daily') return `每天 ${stripped}`;
  if (repeat === 'hourly') return `每小时 ${stripped}`;
  if (repeat === 'weekly') return `每周 ${stripped}`;
  return stripped;
}

/**
 * 挂载独立「自动任务」面板（无待办页签，桌面与手机共用）。
 * @param {HTMLElement} container
 * @param {{ isMobile?: boolean, showHeader?: boolean, onCountChange?: (runningCount: number, totalCount: number) => void }} [opts]
 */
export function mountAutoTaskPanel(container, { isMobile = false, showHeader = true, onCountChange = undefined } = {}) {
  if (!container) return { destroy() {}, openCreate() {}, setMobile() {} };

  /** @type {{ mode: 'create'|'edit', id?: string, content: string, kind: 'scheduled'|'conditional', whenText: string, repeat: 'once'|'hourly'|'daily'|'weekly' } | null} */
  let autoForm = null;
  let mobileMode = !!isMobile;

  todoStore.init();

  function render() {
    const activeEl = document.activeElement;
    const activeId = activeEl && activeEl.id ? activeEl.id : null;
    const selStart = (activeEl instanceof HTMLInputElement || activeEl instanceof HTMLTextAreaElement) && typeof activeEl.selectionStart === 'number'
      ? activeEl.selectionStart
      : null;

    const eventTasks = todoStore.eventTasks();
    const runningCount = eventTasks.filter((t) => t.status === 'running').length;
    if (typeof onCountChange === 'function') onCountChange(runningCount, eventTasks.length);

    let bodyHtml = '';
    if (autoForm) {
      const isEdit = autoForm.mode === 'edit';
      const repeatChips = autoForm.kind === 'scheduled'
        ? `
          <div class="v2-chip-row v2-repeat-row">
            <button type="button" class="v2-chip ${autoForm.repeat === 'once' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="once">一次</button>
            <button type="button" class="v2-chip ${autoForm.repeat === 'hourly' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="hourly">每小时</button>
            <button type="button" class="v2-chip ${autoForm.repeat === 'daily' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="daily">每天</button>
            <button type="button" class="v2-chip ${autoForm.repeat === 'weekly' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="weekly">每周</button>
          </div>
        `
        : '';
      bodyHtml = `
        <div class="v2-inline-form" data-auto="form">
          <div class="v2-form-title">${isEdit ? '编辑自动任务' : '新建自动任务'}</div>
          <div>
            <div class="v2-field-label">要它做什么</div>
            <textarea id="v2-auto-content" class="v2-textarea" placeholder="例如：每天 09:00 检查昨晚测试报告，整理失败项摘要并转发给我">${esc(autoForm.content)}</textarea>
          </div>
          <div>
            <div class="v2-field-label">什么时候</div>
            <div class="v2-chip-row" style="margin-bottom:8px;">
              <button type="button" class="v2-chip ${autoForm.kind === 'scheduled' ? 'is-selected' : ''}" data-auto="kind" data-kind="scheduled">定时触发</button>
              <button type="button" class="v2-chip ${autoForm.kind === 'conditional' ? 'is-selected' : ''}" data-auto="kind" data-kind="conditional">事件触发</button>
            </div>
            ${repeatChips}
            <input id="v2-auto-when" class="v2-input" type="text" placeholder="${autoForm.kind === 'scheduled' ? '例如：每天 09:00 或 5秒后' : '例如：git-tip:main 或 shell 条件'}" value="${esc(autoForm.whenText)}" />
            <div class="v2-field-hint" style="margin-top:6px;">到点或事件满足时，自动转发给 Spider 执行并记录上次结果</div>
          </div>
          <div class="v2-form-foot">
            <button type="button" class="v2-btn-ghost" data-auto="cancel">取消</button>
            <button type="button" class="v2-btn-primary" data-auto="save">保存任务</button>
          </div>
        </div>
      `;
    } else if (eventTasks.length === 0) {
      bodyHtml = `
        <div class="v2-empty-card">
          ${ICON_EMPTY}
          <div class="v2-empty-title">暂无自动任务</div>
          <div class="v2-empty-sub">点击「+ 新建」创建定时或事件触发任务，到点将自动转发给 Spider</div>
        </div>
      `;
    } else {
      const renderAutoRow = (/** @type {any} */ t) => {
        const isRunning = t.status === 'running';
        const isEvent = t.kind === 'conditional' || t.kind === 'heartbeat';
        const pillCls = !isRunning ? 'v2-pill-paused' : (isEvent ? 'v2-pill-event' : 'v2-pill-sched');
        const pillLabel = !isRunning ? `${isEvent ? '事件' : '定时'} · 已暂停` : (isEvent ? '事件' : '定时');
        const repeatBadge = t.triggerSpec && t.triggerSpec.repeat === 'daily'
          ? '每天'
          : (t.triggerSpec && t.triggerSpec.repeat === 'hourly'
            ? '每小时'
            : (t.triggerSpec && t.triggerSpec.repeat === 'weekly' ? '每周' : ''));
        const nextText = !isRunning
          ? '暂停中'
          : (Number.isFinite(t.nextTriggerAt) ? formatTimeShort(t.nextTriggerAt) : '已完成');
        const lastAt = Number.isFinite(t.lastFiredAt) ? formatTimeShort(t.lastFiredAt) : '';
        const lastSummary = t.lastResultSummary || (t.lastFiredAt ? '已转发至 Spider（主会话）' : '尚未触发');
        const lastLine = lastAt ? `上次（${lastAt}）：${lastSummary}` : `上次：${lastSummary}`;
        return `
          <div class="v2-row" data-event-id="${esc(t.id)}">
            <div class="v2-main">
              <div class="v2-title">${esc(t.title || t.content)}</div>
              <div class="v2-meta">
                <span class="v2-pill ${pillCls}">${esc(pillLabel)}</span>
                ${repeatBadge ? `<span class="v2-pill v2-pill-paused">${esc(repeatBadge)}</span>` : ''}
                <span>下次：${esc(nextText)}</span>
              </div>
              <div class="v2-last-res">${esc(lastLine)}</div>
            </div>
            <div class="v2-actions">
              ${toggleHTML({ on: isRunning, label: '开关', attrs: `data-auto="toggle" data-id="${esc(t.id)}"` })}
              <button type="button" class="v2-ico-btn ${isRunning ? 'is-primary' : ''}" data-auto="fire" data-id="${esc(t.id)}" aria-label="立即转发一次">${ICON_ZAP}</button>
              <button type="button" class="v2-ico-btn" data-auto="edit" data-id="${esc(t.id)}" aria-label="编辑">${ICON_EDIT}</button>
              <button type="button" class="v2-ico-btn is-danger" data-auto="delete" data-id="${esc(t.id)}" aria-label="删除">${ICON_TRASH}</button>
            </div>
          </div>
        `;
      };
      bodyHtml = `
        <div>
          <div class="v2-sec-label"><span>全部自动任务</span><span>${eventTasks.length}</span></div>
          <div class="v2-card-group">${eventTasks.map(renderAutoRow).join('')}</div>
        </div>
      `;
    }

    const headerHtml = showHeader
      ? `
        <div class="v2-header v2-auto-header">
          <div class="v2-title-row">
            <div class="v2-title-left">
              <h2 class="v2-h2">自动任务</h2>
            </div>
          </div>
        </div>
      `
      : '';

    setHtmlTree(container, `
      <div class="v2-shell v2-auto-shell${mobileMode ? ' is-mobile' : ''}">
        ${headerHtml}
        <div class="v2-scroll v2-auto-scroll ${!showHeader ? 'has-fab' : ''}">
          ${bodyHtml}
        </div>
      </div>
    `);
    if (!autoForm) {
      container.querySelector('.v2-auto-scroll')?.appendChild(createFab({
        label: '新建自动任务',
        className: 'auto-task-fab',
        onClick: openCreate,
      }));
    }

    const contentInput = container.querySelector('#v2-auto-content');
    const whenInput = container.querySelector('#v2-auto-when');
    if (contentInput) bindImeGuard(contentInput);
    if (whenInput) bindImeGuard(whenInput);

    if (activeId) {
      const nextFocus = container.querySelector(`#${activeId}`);
      if (nextFocus instanceof HTMLElement) {
        nextFocus.focus();
        if (selStart != null && (nextFocus instanceof HTMLInputElement || nextFocus instanceof HTMLTextAreaElement)) {
          try { nextFocus.setSelectionRange(selStart, selStart); } catch {}
        }
      }
    }
  }

  /** @param {Event} e */
  function onInput(e) {
    const t = e.target;
    if (!(t instanceof HTMLInputElement || t instanceof HTMLTextAreaElement) || !autoForm) return;
    if (t.id === 'v2-auto-content') autoForm.content = t.value;
    else if (t.id === 'v2-auto-when') {
      autoForm.whenText = t.value;
      if (autoForm.kind === 'scheduled') {
        autoForm.repeat = detectRepeatFromText(t.value);
      }
    }
  }

  /** @param {KeyboardEvent} e */
  function onKeyDown(e) {
    const target = e.target instanceof Element ? e.target : null;
    if (target && isImeComposing(e, target)) return;
    if (e.key === 'Escape' && autoForm) {
      e.preventDefault();
      autoForm = null;
      render();
    }
  }

  function openCreate() {
    autoForm = { mode: 'create', content: '', kind: 'scheduled', whenText: '每天 09:00', repeat: 'daily' };
    render();
    const ta = container.querySelector('#v2-auto-content');
    if (ta instanceof HTMLElement) ta.focus();
  }

  /** @param {MouseEvent} e */
  function onClick(e) {
    const target = e.target instanceof Element ? e.target : null;
    const btn = target ? target.closest('[data-auto]') : null;
    if (!btn) return;
    const act = btn.getAttribute('data-auto');
    const id = btn.getAttribute('data-id');

    if (act === 'new') {
      openCreate();
      return;
    }
    if (act === 'kind' && autoForm) {
      autoForm.kind = btn.getAttribute('data-kind') === 'conditional' ? 'conditional' : 'scheduled';
      if (autoForm.kind === 'conditional' && (autoForm.whenText === '每天 09:00' || autoForm.whenText === '09:00')) {
        autoForm.whenText = 'git-tip:main';
      } else if (autoForm.kind === 'scheduled' && autoForm.whenText === 'git-tip:main') {
        autoForm.whenText = applyRepeatPrefix('09:00', autoForm.repeat);
      }
      render();
      return;
    }
    if (act === 'repeat' && autoForm) {
      const rep = btn.getAttribute('data-repeat');
      if (rep === 'once' || rep === 'hourly' || rep === 'daily' || rep === 'weekly') {
        autoForm.repeat = rep;
        autoForm.whenText = applyRepeatPrefix(autoForm.whenText, rep);
        render();
      }
      return;
    }
    if (act === 'cancel') {
      autoForm = null;
      render();
      return;
    }
    if (act === 'save' && autoForm) {
      const contentEl = container.querySelector('#v2-auto-content');
      const whenEl = container.querySelector('#v2-auto-when');
      const content = (contentEl instanceof HTMLTextAreaElement ? contentEl.value : autoForm.content).trim();
      const whenText = (whenEl instanceof HTMLInputElement ? whenEl.value : autoForm.whenText).trim();
      if (!content) return;
      const parsed = parseAutoSchedule(autoForm.kind, whenText, autoForm.repeat);
      if (autoForm.mode === 'edit' && autoForm.id) {
        todoStore.updateEventTask(autoForm.id, { content, title: content.split('\n')[0].slice(0, 48), ...parsed });
      } else {
        todoStore.createEventTask({ content, title: content.split('\n')[0].slice(0, 48), ...parsed });
      }
      autoForm = null;
      render();
      return;
    }
    if (act === 'toggle' && id) {
      todoStore.toggleEventTask(id);
      return;
    }
    if (act === 'fire' && id) {
      todoStore.fireEventTaskNow(id);
      return;
    }
    if (act === 'edit' && id) {
      const task = todoStore.eventTasks().find((x) => x.id === id);
      if (!task) return;
      const whenText = formatAutoWhenInput(task);
      autoForm = {
        mode: 'edit',
        id: task.id,
        content: task.content || task.title || '',
        kind: task.kind === 'conditional' ? 'conditional' : 'scheduled',
        whenText,
        repeat: detectRepeatFromText(whenText),
      };
      render();
      return;
    }
    if (act === 'delete' && id) {
      todoStore.deleteEventTask(id);
    }
  }

  container.addEventListener('click', onClick);
  container.addEventListener('input', onInput);
  container.addEventListener('keydown', onKeyDown);
  const unsub = todoStore.subscribe(() => render());
  render();

  return {
    openCreate,
    /** @param {boolean} val */
    setMobile(val) {
      if (mobileMode !== !!val) {
        mobileMode = !!val;
        render();
      }
    },
    destroy() {
      unsub();
      container.removeEventListener('click', onClick);
      container.removeEventListener('input', onInput);
      container.removeEventListener('keydown', onKeyDown);
    },
  };
}
