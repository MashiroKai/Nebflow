// todoTilesPanel.js — 桌面端待办四色方块面板（今天 / 逾期 / 全部 / 已完成 + 我的列表 + 清单页 + 条目详情）

import { todoStore, TAG_COLOR_PRESETS, PRIORITY_COLORS } from './todoStore.js';
import { bindImeGuard, isImeComposing } from './imeGuard.js';
import { setHtmlTree } from './dom.js';

const DAY_MS = 86_400_000;

const ICON_CALENDAR = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="4" width="18" height="18" rx="2"/><path d="M16 2v4"/><path d="M8 2v4"/><path d="M3 10h18"/></svg>`;
const ICON_ALERT = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><line x1="12" y1="8" x2="12" y2="12"/><line x1="12" y1="16" x2="12.01" y2="16"/></svg>`;
const ICON_LIST = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="8" y1="6" x2="21" y2="6"/><line x1="8" y1="12" x2="21" y2="12"/><line x1="8" y1="18" x2="21" y2="18"/><line x1="3" y1="6" x2="3.01" y2="6"/><line x1="3" y1="12" x2="3.01" y2="12"/><line x1="3" y1="18" x2="3.01" y2="18"/></svg>`;
const ICON_CHECK_CIRCLE = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M22 11.08V12a10 10 0 1 1-5.93-9.14"/><polyline points="22 4 12 14.01 9 11.01"/></svg>`;
const ICON_FILTER = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polygon points="22 3 2 3 10 12.46 10 19 14 21 14 12.46 22 3"/></svg>`;
const ICON_CHEVRON_UP = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="m18 15-6-6-6 6"/></svg>`;
const ICON_CHEVRON_RIGHT = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m9 18 6-6-6-6"/></svg>`;
const ICON_BACK = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m15 18-6-6 6-6"/></svg>`;
const ICON_PLUS = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 5v14"/><path d="M5 12h14"/></svg>`;
const ICON_SEND = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m22 2-7 20-4-9-9-4Z"/><path d="M22 2 11 13"/></svg>`;
const ICON_TRASH = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18"/><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"/><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"/></svg>`;
const ICON_CHECK = `<svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"/></svg>`;
const ICON_CLOCK = `<svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/></svg>`;
const ICON_PLUS_CIRCLE = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><circle cx="12" cy="12" r="10"/><path d="M12 8v8M8 12h8"/></svg>`;
const ICON_DONE_CIRCLE = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><path d="m9 12 2 2 4-4"/></svg>`;

function dueInputValue(ms) {
  const d = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}T${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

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
  const diffDays = Math.round((targetStart - todayStart) / DAY_MS);
  const hhmm = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  if (diffDays === 0) return `今天 ${hhmm}`;
  if (diffDays === 1) return `明天 ${hhmm}`;
  if (diffDays === -1) return `昨天 ${hhmm}`;
  return `${d.getMonth() + 1}/${d.getDate()} ${hhmm}`;
}

/** @param {'today20'|'tomorrow'|'none'} preset */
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

function startOfTodayMs() {
  const d = new Date();
  return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
}

/**
 * 桌面端四色方块待办面板。
 * @param {HTMLElement} container
 * @param {{ onCollapse?: () => void }} [opts]
 */
export function mountTodoTilesPanel(container, { onCollapse = undefined } = {}) {
  if (!container) return { destroy() {} };

  /** @type {'home'|'list'|'item'} */
  let view = 'home';
  /** @type {{ mode: 'today'|'overdue'|'all'|'completed'|'tag', tagId: string|null }} */
  let listTarget = { mode: 'all', tagId: null };
  /** @type {string|null} */
  let selectedItemId = null;

  let searchOpen = false;
  let searchQuery = '';
  let newListName = '';

  let adding = false;
  let draftTitle = '';
  let draftNotes = '';
  let draftPriority = 0;
  let draftHasDue = false;
  let draftDueValue = '';
  /** @type {'today20'|'tomorrow'|'none'} */
  let draftDuePreset = 'today20';

  /** @type {{ id: string, title: string, notes: string, tagId: string|null, priority: number, due: number|null, duePreset: 'keep'|'today20'|'tomorrow'|'none' } | null} */
  let itemDraft = null;

  todoStore.init();

  function itemsForList() {
    const all = todoStore.surfacedItems();
    const now = Date.now();
    const from = startOfTodayMs();
    const to = from + DAY_MS;
    const picked = all.filter((it) => {
      switch (listTarget.mode) {
        case 'completed': return !!it.completed;
        case 'today': return !it.completed && it.due != null && it.due >= from && it.due < to;
        case 'overdue': return !it.completed && it.due != null && it.due < now;
        case 'tag': return !it.completed && it.tagId === listTarget.tagId;
        default: return !it.completed;
      }
    });
    return picked.sort((a, b) => {
      if ((b.priority || 0) !== (a.priority || 0)) return (b.priority || 0) - (a.priority || 0);
      if (a.due != null && b.due != null) return a.due - b.due;
      if (a.due == null && b.due == null) return (a.createdAt || 0) - (b.createdAt || 0);
      return a.due == null ? 1 : -1;
    });
  }

  function listTitleInfo() {
    switch (listTarget.mode) {
      case 'today': return { text: '今天', color: 'rgb(var(--sapphire))' };
      case 'overdue': return { text: '逾期', color: 'var(--color-error)' };
      case 'completed': return { text: '已完成', color: 'var(--color-text-muted)' };
      case 'tag': {
        const tg = listTarget.tagId ? todoStore.tagById(listTarget.tagId) : null;
        return { text: tg ? tg.name : '全部', color: tg ? tg.color : 'var(--color-text)' };
      }
      default: return { text: '全部', color: 'var(--color-text)' };
    }
  }

  /** @param {any} it */
  function openItemDetail(it) {
    selectedItemId = it.id;
    itemDraft = {
      id: it.id,
      title: it.name || it.title || '',
      notes: it.detail || it.notes || '',
      tagId: it.tagId || null,
      priority: Number(it.priority || 0),
      due: it.due != null ? Number(it.due) : null,
      duePreset: 'keep',
    };
    view = 'item';
    render();
  }

  function render() {
    const activeEl = document.activeElement;
    const activeId = activeEl && activeEl.id ? activeEl.id : null;
    const selStart = (activeEl instanceof HTMLInputElement || activeEl instanceof HTMLTextAreaElement) && typeof activeEl.selectionStart === 'number'
      ? activeEl.selectionStart
      : null;

    let headerHtml = '';
    let bodyHtml = '';

    if (view === 'home') {
      headerHtml = `
        <div class="td-header">
          <span class="td-header-title">待办</span>
          <div class="td-header-actions ui-pill-group ui-pill-group--compact" role="toolbar" aria-label="待办操作">
            <button type="button" class="td-hdr-btn ui-pill-btn ${searchOpen ? 'is-active' : ''}" data-td="toggle-search" aria-label="搜索与筛选" title="搜索与筛选">${ICON_FILTER}</button>
            <button type="button" class="td-hdr-btn ui-pill-btn" data-td="collapse" aria-label="收起待办" title="收起">${ICON_CHEVRON_UP}</button>
          </div>
        </div>
      `;

      const todayN = todoStore.dueTodayCount();
      const overdueN = todoStore.overdueCount();
      const allN = todoStore.openCount();
      const doneN = todoStore.completedCount();

      const tilesHtml = `
        <div class="td-grid">
          <button type="button" class="td-card td-card-today" data-td="open-list" data-mode="today">
            <span class="td-card-ico">${ICON_CALENDAR}</span>
            <span class="td-card-n">${todayN}</span>
            <span class="td-card-l">今天</span>
          </button>
          <button type="button" class="td-card td-card-overdue" data-td="open-list" data-mode="overdue">
            <span class="td-card-ico">${ICON_ALERT}</span>
            <span class="td-card-n">${overdueN}</span>
            <span class="td-card-l">逾期</span>
          </button>
          <button type="button" class="td-card td-card-all" data-td="open-list" data-mode="all">
            <span class="td-card-ico">${ICON_LIST}</span>
            <span class="td-card-n">${allN}</span>
            <span class="td-card-l">全部</span>
          </button>
          <button type="button" class="td-card td-card-completed" data-td="open-list" data-mode="completed">
            <span class="td-card-ico">${ICON_CHECK_CIRCLE}</span>
            <span class="td-card-n">${doneN}</span>
            <span class="td-card-l">已完成</span>
          </button>
        </div>
      `;

      const searchBarHtml = searchOpen
        ? `
          <div class="td-search-wrap">
            <input id="td-search-input" class="v2-input" type="search" placeholder="搜索待办标题或备注..." value="${esc(searchQuery)}" />
            <div class="td-newlist-row">
              <input id="td-newlist-input" class="v2-input" type="text" placeholder="新建列表名称（回车创建）..." value="${esc(newListName)}" />
              <button type="button" class="v2-btn-ghost" data-td="create-list">新建</button>
            </div>
          </div>
        `
        : '';

      const q = searchQuery.trim().toLowerCase();
      let listCardContent = '';
      let sectionLabel = '我的列表';

      if (searchOpen && q) {
        sectionLabel = '搜索结果';
        const hits = todoStore.allItems().filter((it) => !it.completed && (
          String(it.name || it.title || '').toLowerCase().includes(q)
          || String(it.detail || it.notes || '').toLowerCase().includes(q)
        ));
        if (hits.length === 0) {
          listCardContent = '<div class="td-empty-row">没有匹配的待办</div>';
        } else {
          listCardContent = hits.slice(0, 20).map((it) => {
            const tg = todoStore.tagById(it.tagId);
            return `
              <button type="button" class="td-list-row" data-td="open-item" data-id="${esc(it.id)}">
                <span class="td-dot" style="background:${esc(tg ? tg.color : 'var(--color-text-muted)')};"></span>
                <span class="td-list-name">${esc(it.name || it.title)}</span>
                ${tg ? `<span class="td-list-sub">${esc(tg.name)}</span>` : ''}
                <span class="td-chev">${ICON_CHEVRON_RIGHT}</span>
              </button>
            `;
          }).join('');
        }
      } else {
        const tags = todoStore.tags || [];
        const tagRows = tags.map((tg) => `
          <button type="button" class="td-list-row" data-td="open-list" data-mode="tag" data-tag-id="${esc(tg.id)}">
            <span class="td-dot" style="background:${esc(tg.color)};"></span>
            <span class="td-list-name">${esc(tg.name)}</span>
            <span class="td-list-count">${todoStore.openCountOf(tg.id)}</span>
            <span class="td-chev">${ICON_CHEVRON_RIGHT}</span>
          </button>
        `).join('');
        listCardContent = tagRows || `
          <button type="button" class="td-list-row" data-td="open-list" data-mode="all">
            <span class="td-dot td-dot-all"></span>
            <span class="td-list-name">全部待办</span>
            <span class="td-list-count">${allN}</span>
            <span class="td-chev">${ICON_CHEVRON_RIGHT}</span>
          </button>
        `;
      }

      bodyHtml = `
        ${tilesHtml}
        ${searchBarHtml}
        <div class="td-sec-label">${sectionLabel}</div>
        <div class="td-listcard">${listCardContent}</div>
      `;
    } else if (view === 'list') {
      const info = listTitleInfo();
      headerHtml = `
        <div class="td-header">
          <div class="td-header-left">
            <button type="button" class="td-hdr-btn" data-td="back-home" aria-label="返回待办首页">${ICON_BACK}</button>
            <span class="td-header-title" style="color:${esc(info.color)};">${esc(info.text)}</span>
          </div>
          <div class="td-header-actions ui-pill-group ui-pill-group--compact" role="toolbar" aria-label="待办操作">
            <button type="button" class="td-hdr-btn ui-pill-btn" data-td="collapse" aria-label="收起待办" title="收起">${ICON_CHEVRON_UP}</button>
          </div>
        </div>
      `;

      const inlineAddHtml = adding
        ? `
          <div class="tfl-create-row" data-td="inline-form">
            <div class="tfl-create-head">
              <span class="tfl-row-dot" style="background:${esc(PRIORITY_COLORS[draftPriority] || PRIORITY_COLORS[0])};"></span>
              <input id="td-inline-title" class="tfl-row-title-input" type="text" placeholder="标题" value="${esc(draftTitle)}" />
            </div>
            <div class="tfl-edit-wrap open">
              <div class="tfl-edit-panel tfl-create-panel">
                <input id="td-inline-notes" class="tfl-edit-notes" type="text" placeholder="备注（可选）" value="${esc(draftNotes)}" />
                <div class="tfl-edit-prio">
                  ${[0, 1, 2, 3].map((p) => {
                    const label = p === 0 ? '无' : p === 1 ? '低' : p === 2 ? '中' : '高';
                    return `<button type="button" class="tfl-edit-prio-btn ${draftPriority === p ? 'selected' : ''}" data-td="inline-prio" data-prio="${p}" style="--tag-color:${esc(PRIORITY_COLORS[p])};"><span class="tfl-chip-dot"></span><span class="tfl-edit-prio-name">${label}</span></button>`;
                  }).join('')}
                </div>
                <div class="tfl-edit-due">
                  <button type="button" class="tfl-switch ${draftHasDue ? 'on' : ''}" role="switch" aria-checked="${draftHasDue ? 'true' : 'false'}" data-td="inline-due-toggle">
                    <span class="tfl-switch-label">${draftHasDue ? '有截止时间' : '无截止时间'}</span>
                    <span class="tfl-switch-knob-wrap"><span class="tfl-switch-knob"></span></span>
                  </button>
                  <input id="td-inline-due" class="tfl-due-input" type="datetime-local" value="${esc(draftDueValue)}" ${draftHasDue ? '' : 'style="display:none;"'} />
                </div>
              </div>
            </div>
          </div>
        `
        : '';

      const items = itemsForList();
      const rowsHtml = items.length === 0
        ? (adding ? '' : `<div class="v2-empty-card" style="margin-top:8px;"><div class="v2-empty-title">${listTarget.mode === 'completed' ? '暂无已完成待办' : '暂无待办'}</div><div class="v2-empty-sub">点击下方「添加提醒」添加一条待办</div></div>`)
        : `<div class="v2-card-group">${items.map((it) => {
          const isDone = !!it.completed;
          const dueText = isDone
            ? (it.completedAt ? `已完成 · ${formatTimeShort(it.completedAt)}` : '已完成')
            : (Number.isFinite(it.due) ? formatTimeShort(it.due) : '无截止时间');
          const tg = listTarget.mode !== 'tag' ? todoStore.tagById(it.tagId) : null;
          const fwdPill = it.forwardedToSessionId
            ? `<span class="v2-pill v2-pill-forwarded">已转发 → ${esc(it.forwardedToLabel || 'Spider · 主会话')}</span>`
            : '';
          const fwdCls = it.forwardedToSessionId ? 'is-primary' : '';
          return `
            <div class="v2-row" data-todo-id="${esc(it.id)}">
              <button type="button" class="v2-check ${isDone ? 'is-done' : ''}" data-td="todo-toggle" data-id="${esc(it.id)}" aria-label="${isDone ? '撤销完成' : '完成'}">${isDone ? ICON_CHECK : ''}</button>
              <button type="button" class="v2-main td-row-open" data-td="open-item" data-id="${esc(it.id)}">
                <div class="v2-title ${isDone ? 'is-done' : ''}">${esc(it.name || it.title)}</div>
                <div class="v2-meta">
                  <span>${esc(dueText)}</span>
                  ${tg ? `<span class="td-tag-chip"><span class="td-tag-dot" style="background:${esc(tg.color)};"></span>${esc(tg.name)}</span>` : ''}
                  ${fwdPill}
                </div>
              </button>
              <div class="v2-actions">
                <button type="button" class="v2-ico-btn ${fwdCls}" data-td="todo-forward" data-id="${esc(it.id)}" aria-label="转发给 Spider" title="转发给 Spider">${ICON_SEND}</button>
                <button type="button" class="v2-ico-btn is-danger" data-td="todo-delete" data-id="${esc(it.id)}" aria-label="删除" title="删除">${ICON_TRASH}</button>
              </div>
            </div>
          `;
        }).join('')}</div>`;

      bodyHtml = `${rowsHtml}${inlineAddHtml}`;
    } else if (view === 'item') {
      const item = todoStore.allItems().find((x) => x.id === selectedItemId);
      if (!item || !itemDraft) {
        view = 'list';
        render();
        return;
      }
      headerHtml = `
        <div class="td-header">
          <div class="td-header-left">
            <button type="button" class="td-hdr-btn" data-td="back-list" aria-label="返回列表">${ICON_BACK}</button>
            <span class="td-header-title">待办详情</span>
          </div>
          <div class="td-header-actions ui-pill-group ui-pill-group--compact" role="toolbar" aria-label="待办操作">
            <button type="button" class="td-hdr-btn ui-pill-btn" data-td="collapse" aria-label="收起待办" title="收起">${ICON_CHEVRON_UP}</button>
          </div>
        </div>
      `;

      const tags = todoStore.tags || [];
      const tagChips = tags.map((tg) => `
        <button type="button" class="v2-chip ${itemDraft.tagId === tg.id ? 'is-selected' : ''}" data-td="detail-tag" data-tag-id="${esc(tg.id)}">
          <span class="td-tag-dot" style="background:${esc(tg.color)};"></span>${esc(tg.name)}
        </button>
      `).join('');

      const prioLabels = ['无', '低', '中', '高'];
      const prioChips = [0, 1, 2, 3].map((p) => `
        <button type="button" class="v2-chip ${itemDraft.priority === p ? 'is-selected' : ''}" data-td="detail-prio" data-prio="${p}">
          <span class="td-tag-dot" style="background:${esc(PRIORITY_COLORS[p] || PRIORITY_COLORS[0])};"></span>${prioLabels[p]}
        </button>
      `).join('');

      const fwdPill = item.forwardedToSessionId
        ? `<span class="v2-pill v2-pill-forwarded">已转发 → ${esc(item.forwardedToLabel || 'Spider · 主会话')}</span>`
        : '';

      bodyHtml = `
        <div class="td-detail-form">
          <div>
            <div class="v2-field-label">标题</div>
            <input id="td-detail-title" class="v2-input" type="text" value="${esc(itemDraft.title)}" placeholder="输入待办标题..." />
          </div>
          <div>
            <div class="v2-field-label">备注</div>
            <textarea id="td-detail-notes" class="v2-textarea" placeholder="补充说明...">${esc(itemDraft.notes)}</textarea>
          </div>
          <div>
            <div class="v2-field-label">截止时间（${itemDraft.due != null ? esc(formatTimeShort(itemDraft.due)) : '无截止时间'}）</div>
            <div class="v2-chip-row">
              <button type="button" class="v2-chip ${itemDraft.duePreset === 'today20' ? 'is-selected' : ''}" data-td="detail-due" data-preset="today20">今天 20:00</button>
              <button type="button" class="v2-chip ${itemDraft.duePreset === 'tomorrow' ? 'is-selected' : ''}" data-td="detail-due" data-preset="tomorrow">明天</button>
              <button type="button" class="v2-chip ${itemDraft.duePreset === 'none' ? 'is-selected' : ''}" data-td="detail-due" data-preset="none">清除时间</button>
            </div>
          </div>
          ${tags.length ? `<div><div class="v2-field-label">列表</div><div class="v2-chip-row">${tagChips}</div></div>` : ''}
          <div>
            <div class="v2-field-label">重要度</div>
            <div class="v2-chip-row">${prioChips}</div>
          </div>
          <div class="td-detail-actions">
            <button type="button" class="v2-btn-ghost" data-td="todo-forward" data-id="${esc(item.id)}">${ICON_SEND} 转发给 Spider</button>
            ${fwdPill}
          </div>
          <div class="v2-form-foot">
            <button type="button" class="v2-btn-ghost" data-td="detail-delete">${item.completed ? '删除' : '删除'}</button>
            <button type="button" class="v2-btn-ghost" data-td="todo-toggle" data-id="${esc(item.id)}">${item.completed ? '撤销完成' : '标记完成'}</button>
            <button type="button" class="v2-btn-primary" data-td="detail-save">保存</button>
          </div>
        </div>
      `;
    }

    const footerHtml = (view === 'list' && listTarget.mode !== 'completed')
      ? `
        <div class="tfl-footer">
          <button type="button" class="tfl-add-btn" data-td="${adding ? 'add-submit' : 'toggle-add'}">
            <span class="tfl-add-ic ${adding ? 'tfl-add-ic-done' : ''}">${adding ? ICON_DONE_CIRCLE : ICON_PLUS_CIRCLE}</span>
            <span>${adding ? '完成' : '添加提醒'}</span>
          </button>
        </div>
      `
      : '';

    setHtmlTree(container, `
      <div class="td-shell">
        ${headerHtml}
        <div class="td-scroll">${bodyHtml}</div>
        ${footerHtml}
      </div>
    `);

    ['#td-search-input', '#td-newlist-input', '#td-inline-title', '#td-inline-notes', '#td-detail-title', '#td-detail-notes'].forEach((sel) => {
      const el = container.querySelector(sel);
      if (el) bindImeGuard(el);
    });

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

  function submitInlineAdd() {
    const inp = container.querySelector('#td-inline-title');
    const title = (inp instanceof HTMLInputElement ? inp.value : draftTitle).trim();
    if (!title) {
      adding = false;
      draftTitle = '';
      draftNotes = '';
      draftPriority = 0;
      draftHasDue = false;
      render();
      return;
    }
    const notesEl = container.querySelector('#td-inline-notes');
    const notes = (notesEl instanceof HTMLInputElement ? notesEl.value : draftNotes).trim();
    const dueEl = container.querySelector('#td-inline-due');
    const rawDue = dueEl instanceof HTMLInputElement ? dueEl.value : draftDueValue;
    const parsedDue = draftHasDue && rawDue ? new Date(rawDue).getTime() : null;
    const dueAt = Number.isFinite(parsedDue) ? parsedDue : null;
    const tagId = listTarget.mode === 'tag' ? listTarget.tagId : null;
    todoStore.createItem({ title, notes, priority: draftPriority, dueAt, tagId });
    draftTitle = '';
    draftNotes = '';
    draftPriority = 0;
    draftHasDue = false;
    adding = false;
    render();
  }

  function submitNewList() {
    const inp = container.querySelector('#td-newlist-input');
    const name = (inp instanceof HTMLInputElement ? inp.value : newListName).trim();
    if (!name) return;
    const color = TAG_COLOR_PRESETS[todoStore.tags.length % TAG_COLOR_PRESETS.length];
    todoStore.createTag(name, color);
    newListName = '';
    render();
  }

  /** @param {Event} e */
  function onInput(e) {
    const t = e.target;
    if (!(t instanceof HTMLInputElement || t instanceof HTMLTextAreaElement)) return;
    if (t.id === 'td-search-input') { searchQuery = t.value; render(); }
    else if (t.id === 'td-newlist-input') { newListName = t.value; }
    else if (t.id === 'td-inline-title') { draftTitle = t.value; }
    else if (t.id === 'td-inline-notes') { draftNotes = t.value; }
    else if (t.id === 'td-inline-due') { draftDueValue = t.value; }
    else if (t.id === 'td-detail-title' && itemDraft) { itemDraft.title = t.value; }
    else if (t.id === 'td-detail-notes' && itemDraft) { itemDraft.notes = t.value; }
  }

  /** @param {KeyboardEvent} e */
  function onKeyDown(e) {
    const target = e.target instanceof Element ? e.target : null;
    if (target && isImeComposing(e, target)) return;
    if (e.key === 'Enter' && target && (target.id === 'td-inline-title' || target.id === 'td-inline-notes')) {
      e.preventDefault();
      submitInlineAdd();
    } else if (e.key === 'Enter' && target && target.id === 'td-newlist-input') {
      e.preventDefault();
      submitNewList();
    } else if (e.key === 'Escape') {
      if (adding) { adding = false; render(); }
      else if (view === 'item') { view = 'list'; render(); }
      else if (view === 'list') { view = 'home'; render(); }
    }
  }

  /** @param {MouseEvent} e */
  function onClick(e) {
    const target = e.target instanceof Element ? e.target : null;
    const btn = target ? target.closest('[data-td]') : null;
    if (!btn) return;
    const act = btn.getAttribute('data-td');
    const id = btn.getAttribute('data-id');

    if (act === 'collapse') {
      if (typeof onCollapse === 'function') onCollapse();
      return;
    }
    if (act === 'toggle-search') {
      searchOpen = !searchOpen;
      if (!searchOpen) searchQuery = '';
      render();
      if (searchOpen) {
        const inp = container.querySelector('#td-search-input');
        if (inp instanceof HTMLElement) inp.focus();
      }
      return;
    }
    if (act === 'create-list') {
      submitNewList();
      return;
    }
    if (act === 'open-list') {
      const mode = /** @type {'today'|'overdue'|'all'|'completed'|'tag'} */ (btn.getAttribute('data-mode') || 'all');
      const tagId = btn.getAttribute('data-tag-id') || null;
      listTarget = { mode, tagId };
      adding = false;
      view = 'list';
      render();
      return;
    }
    if (act === 'back-home') {
      adding = false;
      view = 'home';
      render();
      return;
    }
    if (act === 'back-list') {
      view = 'list';
      render();
      return;
    }
    if (act === 'fab-create' || act === 'toggle-add') {
      adding = true;
      draftTitle = '';
      draftNotes = '';
      draftPriority = 0;
      draftHasDue = false;
      draftDueValue = dueInputValue(Date.now() + 3600_000);
      render();
      const inp = container.querySelector('#td-inline-title');
      if (inp instanceof HTMLElement) inp.focus();
      return;
    }
    if (act === 'inline-prio') {
      const p = Number(btn.getAttribute('data-prio'));
      if (Number.isInteger(p) && p >= 0 && p <= 3) {
        draftPriority = p;
        render();
      }
      return;
    }
    if (act === 'inline-due-toggle') {
      draftHasDue = !draftHasDue;
      if (draftHasDue && !draftDueValue) draftDueValue = dueInputValue(Date.now() + 3600_000);
      render();
      return;
    }
    if (act === 'due-preset') {
      const p = btn.getAttribute('data-preset');
      if (p === 'today20' || p === 'tomorrow' || p === 'none') {
        draftDuePreset = p;
        render();
      }
      return;
    }
    if (act === 'add-cancel') {
      adding = false;
      draftTitle = '';
      render();
      return;
    }
    if (act === 'add-submit') {
      submitInlineAdd();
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
    if (act === 'open-item' && id) {
      const item = todoStore.allItems().find((x) => x.id === id);
      if (item) openItemDetail(item);
      return;
    }
    if (act === 'detail-tag' && itemDraft) {
      const tid = btn.getAttribute('data-tag-id') || null;
      itemDraft.tagId = itemDraft.tagId === tid ? null : tid;
      render();
      return;
    }
    if (act === 'detail-prio' && itemDraft) {
      itemDraft.priority = Number(btn.getAttribute('data-prio') || 0);
      render();
      return;
    }
    if (act === 'detail-due' && itemDraft) {
      const p = btn.getAttribute('data-preset');
      if (p === 'today20' || p === 'tomorrow' || p === 'none') {
        itemDraft.duePreset = p;
        itemDraft.due = computeDuePresetMs(p);
        render();
      }
      return;
    }
    if (act === 'detail-delete' && itemDraft) {
      todoStore.removeItem(itemDraft.id);
      itemDraft = null;
      view = 'list';
      render();
      return;
    }
    if (act === 'detail-save' && itemDraft) {
      const titleEl = container.querySelector('#td-detail-title');
      const notesEl = container.querySelector('#td-detail-notes');
      const name = (titleEl instanceof HTMLInputElement ? titleEl.value : itemDraft.title).trim();
      const detail = (notesEl instanceof HTMLTextAreaElement ? notesEl.value : itemDraft.notes).trim();
      if (!name) return;
      todoStore.updateItem(itemDraft.id, {
        name,
        detail,
        tagId: itemDraft.tagId,
        priority: itemDraft.priority,
        due: itemDraft.due,
      });
      view = 'list';
      render();
    }
  }

  container.addEventListener('click', onClick);
  container.addEventListener('input', onInput);
  container.addEventListener('keydown', onKeyDown);
  const unsub = todoStore.subscribe(() => render());
  render();

  return {
    destroy() {
      unsub();
      container.removeEventListener('click', onClick);
      container.removeEventListener('input', onInput);
      container.removeEventListener('keydown', onKeyDown);
    },
  };
}
