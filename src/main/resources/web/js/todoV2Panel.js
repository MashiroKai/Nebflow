// todoV2Panel.js — 待办（纯面向人，Apple 提醒事项风格）与自动任务（面向 Spider）共享面板组件

import { todoStore } from './todoStore.js';
import { toggleHTML } from './toggle.js';
import { setHtmlTree } from './dom.js';

const ICON_SEND = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m22 2-7 20-4-9-9-4Z"/><path d="M22 2 11 13"/></svg>`;
const ICON_TRASH = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18"/><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"/><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"/></svg>`;
const ICON_EDIT = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z"/></svg>`;
const ICON_ZAP = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/></svg>`;
const ICON_CHECK = `<svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"/></svg>`;
const ICON_CLOCK = `<svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/></svg>`;
const ICON_BACK = `<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m15 18-6-6 6-6"/></svg>`;
const ICON_EMPTY = `<svg width="36" height="36" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><path d="m9 12 2 2 4-4"/></svg>`;

function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function pad2(n) { return n < 10 ? `0${n}` : `${n}`; }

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

function computeDuePresetMs(preset) {
  const now = new Date();
  if (preset === 'today20') {
    const t = new Date(now.getFullYear(), now.getMonth(), now.getDate(), 20, 0, 0, 0).getTime();
    return t > Date.now() ? t : Date.now() + 2 * 3600_000;
  }
  if (preset === 'tomorrow') {
    return new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1, 10, 0, 0, 0).getTime();
  }
  return null;
}

function parseAutoSchedule(kind, rawText) {
  const txt = String(rawText || '').trim();
  const now = Date.now();
  if (kind === 'conditional') {
    return {
      kind: 'conditional',
      probeParam: txt || 'true',
      intervalMs: 15 * 60 * 1000,
    };
  }
  // 定时触发解析：支持 "N秒后" / "N分钟后" / "每天 HH:MM" / "HH:MM"
  const secMatch = txt.match(/(\d+)\s*秒/);
  if (secMatch) {
    return { kind: 'scheduled', triggerAt: now + Math.max(1, Number(secMatch[1])) * 1000, repeat: null };
  }
  const minMatch = txt.match(/(\d+)\s*分/);
  if (minMatch) {
    return { kind: 'scheduled', triggerAt: now + Math.max(1, Number(minMatch[1])) * 60_000, repeat: null };
  }
  const hhmmMatch = txt.match(/(\d{1,2}):(\d{2})/);
  if (hhmmMatch) {
    const h = Math.min(23, Math.max(0, Number(hhmmMatch[1])));
    const m = Math.min(59, Math.max(0, Number(hhmmMatch[2])));
    const d = new Date();
    d.setHours(h, m, 0, 0);
    if (d.getTime() <= now) d.setDate(d.getDate() + 1);
    const repeat = txt.includes('每天') ? 'daily' : (txt.includes('每小时') ? 'hourly' : (txt.includes('每周') ? 'weekly' : null));
    return { kind: 'scheduled', triggerAt: d.getTime(), repeat };
  }
  return { kind: 'scheduled', triggerAt: now + 3_600_000, repeat: txt.includes('每天') ? 'daily' : null };
}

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

export function mountTodoV2Panel(container, { isMobile = false, onBack = null } = {}) {
  if (!container) return { destroy() {}, setTab() {} };

  let activeTab = 'todo';
  let todoAdding = false;
  let todoDraftTitle = '';
  let todoDuePreset = 'today20';
  let autoForm = null; // { mode: 'create'|'edit', id?: string, content: string, kind: 'scheduled'|'conditional', whenText: string }

  todoStore.init();

  function render() {
    const activeEl = document.activeElement;
    const activeId = activeEl && activeEl.id ? activeEl.id : null;
    const selStart = (activeEl instanceof HTMLInputElement || activeEl instanceof HTMLTextAreaElement) && typeof activeEl.selectionStart === 'number' ? activeEl.selectionStart : null;

    const allTodos = todoStore.allItems();
    const openTodos = allTodos.filter((it) => !it.completed);
    const doneTodos = allTodos.filter((it) => it.completed);
    const eventTasks = todoStore.eventTasks();

    const title = activeTab === 'todo' ? '待办' : '自动任务';
    const backBtn = isMobile
      ? `<button type="button" class="v2-back-btn" data-v2="back" aria-label="返回">${ICON_BACK}</button>`
      : '';
    const topRightBtn = activeTab === 'auto' && !autoForm
      ? `<button type="button" class="v2-top-create-btn" data-v2="auto-new">+ 新建</button>`
      : '';

    let bodyHtml = '';

    if (activeTab === 'todo') {
      const inlineFormHtml = todoAdding
        ? `
          <div class="v2-inline-form" data-v2="todo-inline-form">
            <input id="v2-todo-title-input" class="v2-input" type="text" placeholder="输入待办标题..." value="${esc(todoDraftTitle)}" />
            <div class="v2-chip-row">
              <button type="button" class="v2-chip ${todoDuePreset === 'today20' ? 'is-selected' : ''}" data-v2="due-preset" data-preset="today20">${ICON_CLOCK} 今天 20:00</button>
              <button type="button" class="v2-chip ${todoDuePreset === 'tomorrow' ? 'is-selected' : ''}" data-v2="due-preset" data-preset="tomorrow">明天</button>
              <button type="button" class="v2-chip ${todoDuePreset === 'none' ? 'is-selected' : ''}" data-v2="due-preset" data-preset="none">不设时间</button>
            </div>
            <div class="v2-form-foot">
              <button type="button" class="v2-btn-ghost" data-v2="todo-add-cancel">取消</button>
              <button type="button" class="v2-btn-primary" data-v2="todo-add-submit">添加</button>
            </div>
          </div>
        `
        : '';

      if (openTodos.length === 0 && doneTodos.length === 0 && !todoAdding) {
        bodyHtml = `
          <div class="v2-empty-card">
            ${ICON_EMPTY}
            <div class="v2-empty-title">暂无待办</div>
            <div class="v2-empty-sub">点击右下角 + 添加一条待办事项，需要时可一键转发给 Spider</div>
          </div>
        `;
      } else {
        const renderTodoRow = (it) => {
          const isDone = !!it.completed;
          const dueText = isDone
            ? (it.completedAt ? `已完成 · ${formatTimeShort(it.completedAt)}` : '已完成')
            : (Number.isFinite(it.due) ? formatTimeShort(it.due) : '无截止时间');
          const fwdPill = it.forwardedToSessionId
            ? `<span class="v2-pill v2-pill-forwarded">已转发 → ${esc(it.forwardedToLabel || 'Spider · 主会话')}</span>`
            : '';
          const fwdCls = it.forwardedToSessionId ? 'is-primary' : '';
          return `
            <div class="v2-row" data-todo-id="${esc(it.id)}">
              <button type="button" class="v2-check ${isDone ? 'is-done' : ''}" data-v2="todo-toggle" data-id="${esc(it.id)}" aria-label="${isDone ? '撤销完成' : '完成'}">${isDone ? ICON_CHECK : ''}</button>
              <div class="v2-main">
                <div class="v2-title ${isDone ? 'is-done' : ''}">${esc(it.name)}</div>
                <div class="v2-meta">
                  <span>${esc(dueText)}</span>
                  ${fwdPill}
                </div>
              </div>
              <div class="v2-actions">
                <button type="button" class="v2-ico-btn ${fwdCls}" data-v2="todo-forward" data-id="${esc(it.id)}" aria-label="转发给 Spider">${ICON_SEND}</button>
                <button type="button" class="v2-ico-btn is-danger" data-v2="todo-delete" data-id="${esc(it.id)}" aria-label="删除">${ICON_TRASH}</button>
              </div>
            </div>
          `;
        };

        const openSection = openTodos.length
          ? `<div><div class="v2-sec-label"><span>进行中</span><span>${openTodos.length}</span></div><div class="v2-card-group">${openTodos.map(renderTodoRow).join('')}</div></div>`
          : '';
        const doneSection = doneTodos.length
          ? `<div><div class="v2-sec-label"><span>已完成</span><span>${doneTodos.length}</span></div><div class="v2-card-group">${doneTodos.map(renderTodoRow).join('')}</div></div>`
          : '';
        bodyHtml = `${inlineFormHtml}${openSection}${doneSection}`;
      }
    } else {
      if (autoForm) {
        const isEdit = autoForm.mode === 'edit';
        bodyHtml = `
          <div class="v2-inline-form" data-v2="auto-form">
            <div style="font-size:15px;font-weight:700;color:var(--color-text);">${isEdit ? '编辑自动任务' : '新建自动任务'}</div>
            <div>
              <div class="v2-field-label">要它做什么</div>
              <textarea id="v2-auto-content" class="v2-textarea" placeholder="例如：每天 09:00 检查昨晚测试报告，整理失败项摘要并转发给我">${esc(autoForm.content)}</textarea>
            </div>
            <div>
              <div class="v2-field-label">什么时候</div>
              <div class="v2-chip-row" style="margin-bottom:8px;">
                <button type="button" class="v2-chip ${autoForm.kind === 'scheduled' ? 'is-selected' : ''}" data-v2="auto-kind" data-kind="scheduled">定时触发</button>
                <button type="button" class="v2-chip ${autoForm.kind === 'conditional' ? 'is-selected' : ''}" data-v2="auto-kind" data-kind="conditional">事件触发</button>
              </div>
              <input id="v2-auto-when" class="v2-input" type="text" placeholder="${autoForm.kind === 'scheduled' ? '例如：每天 09:00 或 5秒后' : '例如：git-tip:main 或 shell 条件'}" value="${esc(autoForm.whenText)}" />
              <div class="v2-field-hint" style="margin-top:6px;">到点或事件满足时，自动转发给 Spider 执行并记录上次结果</div>
            </div>
            <div class="v2-form-foot">
              <button type="button" class="v2-btn-ghost" data-v2="auto-cancel">取消</button>
              <button type="button" class="v2-btn-primary" data-v2="auto-save">保存任务</button>
            </div>
          </div>
        `;
      } else if (eventTasks.length === 0) {
        bodyHtml = `
          <div class="v2-empty-card">
            ${ICON_EMPTY}
            <div class="v2-empty-title">暂无自动任务</div>
            <div class="v2-empty-sub">点击右上角「+ 新建」创建定时或事件触发任务，到点将自动转发给 Spider</div>
          </div>
        `;
      } else {
        const renderAutoRow = (t) => {
          const isRunning = t.status === 'running';
          const isEvent = t.kind === 'conditional' || t.kind === 'heartbeat';
          const pillCls = !isRunning ? 'v2-pill-paused' : (isEvent ? 'v2-pill-event' : 'v2-pill-sched');
          const pillLabel = !isRunning ? `${isEvent ? '事件' : '定时'} · 已暂停` : (isEvent ? '事件' : '定时');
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
                  <span>下次：${esc(nextText)}</span>
                </div>
                <div class="v2-last-res">${esc(lastLine)}</div>
              </div>
              <div class="v2-actions">
                ${toggleHTML({ on: isRunning, label: '开关', attrs: `data-v2="auto-toggle" data-id="${esc(t.id)}"` })}
                <button type="button" class="v2-ico-btn ${isRunning ? 'is-primary' : ''}" data-v2="auto-fire" data-id="${esc(t.id)}" aria-label="立即转发一次">${ICON_ZAP}</button>
                <button type="button" class="v2-ico-btn" data-v2="auto-edit" data-id="${esc(t.id)}" aria-label="编辑">${ICON_EDIT}</button>
                <button type="button" class="v2-ico-btn is-danger" data-v2="auto-delete" data-id="${esc(t.id)}" aria-label="删除">${ICON_TRASH}</button>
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
    }

    const fabHtml = activeTab === 'todo' && !todoAdding
      ? `<button type="button" class="v2-fab" data-v2="todo-fab" aria-label="新建待办">+</button>`
      : '';

    setHtmlTree(container, `
      <div class="v2-shell">
        <div class="v2-header">
          <div class="v2-title-row">
            <div class="v2-title-left">
              ${backBtn}
              <h1 class="v2-h1">${title}</h1>
            </div>
            ${topRightBtn}
          </div>
          <div class="v2-seg" role="tablist">
            <button type="button" class="v2-seg-item ${activeTab === 'todo' ? 'is-active' : ''}" data-v2="tab" data-tab="todo" role="tab" aria-selected="${activeTab === 'todo'}">待办</button>
            <button type="button" class="v2-seg-item ${activeTab === 'auto' ? 'is-active' : ''}" data-v2="tab" data-tab="auto" role="tab" aria-selected="${activeTab === 'auto'}">自动任务</button>
          </div>
        </div>
        <div class="v2-scroll">
          ${bodyHtml}
        </div>
        ${fabHtml}
      </div>
    `);

    if (activeId) {
      const nextFocus = container.querySelector(`#${activeId}`);
      if (nextFocus) {
        nextFocus.focus();
        if (selStart != null && typeof nextFocus.setSelectionRange === 'function') {
          try { nextFocus.setSelectionRange(selStart, selStart); } catch {}
        }
      }
    }
  }

  function onInput(e) {
    const t = e.target;
    if (!t) return;
    if (t.id === 'v2-todo-title-input') todoDraftTitle = t.value;
    else if (t.id === 'v2-auto-content' && autoForm) autoForm.content = t.value;
    else if (t.id === 'v2-auto-when' && autoForm) autoForm.whenText = t.value;
  }

  function onKeyDown(e) {
    if (e.key === 'Enter' && e.target && e.target.id === 'v2-todo-title-input') {
      e.preventDefault();
      submitTodoAdd();
    } else if (e.key === 'Escape') {
      if (todoAdding) { todoAdding = false; render(); }
      else if (autoForm) { autoForm = null; render(); }
    }
  }

  function submitTodoAdd() {
    const input = container.querySelector('#v2-todo-title-input');
    const title = (input ? input.value : todoDraftTitle).trim();
    if (!title) return;
    const dueAt = computeDuePresetMs(todoDuePreset);
    todoStore.createItem({ title, dueAt });
    todoDraftTitle = '';
    todoAdding = false;
    render();
  }

  function onClick(e) {
    const btn = e.target && e.target.closest ? e.target.closest('[data-v2]') : null;
    if (!btn) return;
    const act = btn.getAttribute('data-v2');
    const id = btn.getAttribute('data-id');

    if (act === 'back') {
      if (typeof onBack === 'function') onBack();
      return;
    }
    if (act === 'tab') {
      const nextTab = btn.getAttribute('data-tab') || 'todo';
      if (nextTab !== activeTab) {
        activeTab = nextTab;
        todoAdding = false;
        autoForm = null;
        if (activeTab === 'auto') todoStore.refreshEventTasks();
        render();
      }
      return;
    }
    if (act === 'todo-fab') {
      todoAdding = true;
      todoDraftTitle = '';
      render();
      const inp = container.querySelector('#v2-todo-title-input');
      if (inp) inp.focus();
      return;
    }
    if (act === 'due-preset') {
      todoDuePreset = btn.getAttribute('data-preset') || 'today20';
      render();
      return;
    }
    if (act === 'todo-add-cancel') {
      todoAdding = false;
      todoDraftTitle = '';
      render();
      return;
    }
    if (act === 'todo-add-submit') {
      submitTodoAdd();
      return;
    }
    if (act === 'todo-toggle' && id) {
      const item = todoStore.allItems().find((x) => x.id === id);
      if (item && item.completed) todoStore.uncompleteItem(id);
      else todoStore.completeItem(id);
      return;
    }
    if (act === 'todo-forward' && id) {
      todoStore.forwardItem(id);
      return;
    }
    if (act === 'todo-delete' && id) {
      todoStore.removeItem(id);
      return;
    }
    if (act === 'auto-new') {
      autoForm = { mode: 'create', content: '', kind: 'scheduled', whenText: '每天 09:00' };
      render();
      const ta = container.querySelector('#v2-auto-content');
      if (ta) ta.focus();
      return;
    }
    if (act === 'auto-kind' && autoForm) {
      autoForm.kind = btn.getAttribute('data-kind') === 'conditional' ? 'conditional' : 'scheduled';
      if (autoForm.kind === 'conditional' && autoForm.whenText === '每天 09:00') {
        autoForm.whenText = 'git-tip:main';
      } else if (autoForm.kind === 'scheduled' && autoForm.whenText === 'git-tip:main') {
        autoForm.whenText = '每天 09:00';
      }
      render();
      return;
    }
    if (act === 'auto-cancel') {
      autoForm = null;
      render();
      return;
    }
    if (act === 'auto-save' && autoForm) {
      const contentEl = container.querySelector('#v2-auto-content');
      const whenEl = container.querySelector('#v2-auto-when');
      const content = (contentEl ? contentEl.value : autoForm.content).trim();
      const whenText = (whenEl ? whenEl.value : autoForm.whenText).trim();
      if (!content) return;
      const parsed = parseAutoSchedule(autoForm.kind, whenText);
      if (autoForm.mode === 'edit' && autoForm.id) {
        todoStore.updateEventTask(autoForm.id, { content, title: content.split('\n')[0].slice(0, 48), ...parsed });
      } else {
        todoStore.createEventTask({ content, title: content.split('\n')[0].slice(0, 48), ...parsed });
      }
      autoForm = null;
      render();
      return;
    }
    if (act === 'auto-toggle' && id) {
      todoStore.toggleEventTask(id);
      return;
    }
    if (act === 'auto-fire' && id) {
      todoStore.fireEventTaskNow(id);
      return;
    }
    if (act === 'auto-edit' && id) {
      const task = todoStore.eventTasks().find((x) => x.id === id);
      if (!task) return;
      autoForm = {
        mode: 'edit',
        id: task.id,
        content: task.content || task.title || '',
        kind: task.kind === 'conditional' ? 'conditional' : 'scheduled',
        whenText: formatAutoWhenInput(task),
      };
      render();
      return;
    }
    if (act === 'auto-delete' && id) {
      todoStore.deleteEventTask(id);
    }
  }

  container.addEventListener('click', onClick);
  container.addEventListener('input', onInput);
  container.addEventListener('keydown', onKeyDown);
  const unsub = todoStore.subscribe(() => render());
  render();

  return {
    setTab(tab) {
      if (tab === 'todo' || tab === 'auto') {
        activeTab = tab;
        todoAdding = false;
        autoForm = null;
        if (activeTab === 'auto') todoStore.refreshEventTasks();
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
