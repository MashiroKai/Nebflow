// canvasNotes.js — Canvas 阅读面统一做笔记（PDF / Markdown / HTML 荧光高亮与批注）
// 侧车 JSON 独立持久化（/api/canvas/notes -> <dataRoot>/notes/<docKey>.json），零侵入原文档。

import { authHeaders } from './flowHelpers.js';
import { activeCanvasEntry } from './canvas.js';
import { showToast } from './modal.js';
import { copyToClipboard } from './clipboard.js';
import { createIconsIn } from './utils.js';
import { setCanvasBrExtraFab, syncBrFabGroup } from './askDock.js';
import { isMdHtmlFile, isPdfFile } from './mdHtmlGate.js';
import {
  setSelectionToolbarHandler,
  explainSelection,
  createTermFromSelection,
  canvasSafeBounds,
} from './canvasSelectionAsk.js';

const COLORS = [
  { id: 'yellow', label: '柔和暖黄' },
  { id: 'green', label: '薄荷绿' },
  { id: 'blue', label: '天空蓝' },
  { id: 'pink', label: '樱花粉' },
  { id: 'purple', label: '薰衣草紫' },
];

/** @type {Map<string, Array<any>>} */
const notesCache = new Map();

let inited = false;
let currentDocPath = '';
let currentPane = null;
let activeFilter = 'all';
let pendingSel = null;
let editingNoteId = null;

/** DOM elements */
let toolbarEl = null;
let composerEl = null;
let composerQuoteEl = null;
let composerInputEl = null;
let popoverEl = null;
let notesListEl = null;
let popCountEl = null;
let removeBtnEl = null;
let fabHostEl = null;
let fabHandle = null;
let fabBadgeEl = null;

function escHtml(s) {
  return String(s || '').replace(/[&<>"']/g, (c) => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
  ));
}

const NON_DOC_TYPES = new Set([
  'url',
  'browser-takeover',
  'browser-watch',
  'cu-watch',
  'projects',
  'flows',
  'teams',
  'filechanges',
  'flow-run',
  'terminals',
]);

function isNotesEligibleEntry(entry) {
  if (!entry) return false;
  if (NON_DOC_TYPES.has(entry.type)) return false;
  return Boolean(entry.absPath || entry.filePath);
}

function getActiveDocInfo() {
  const entry = activeCanvasEntry();
  if (!isNotesEligibleEntry(entry)) return { docPath: '', pane: null, title: '' };
  const docPath = entry.absPath || entry.filePath || '';
  const pane = entry.paneEl || document.querySelector('.canvas-tab-pane.active') || document.querySelector('.mf-canvas-page .canvas-tab-pane');
  const title = entry.title || docPath.split(/[\\/]/).pop() || 'document';
  return { docPath, pane, title };
}

// ── Sidecar REST API ──────────────────────────────────────────────────────────

async function fetchNotes(docPath) {
  if (!docPath) return [];
  try {
    const res = await fetch(`/api/canvas/notes?path=${encodeURIComponent(docPath)}`, {
      headers: { ...authHeaders() },
    });
    if (!res.ok) return notesCache.get(docPath) || [];
    const data = await res.json();
    const list = Array.isArray(data?.notes) ? data.notes : [];
    notesCache.set(docPath, list);
    return list;
  } catch {
    return notesCache.get(docPath) || [];
  }
}

async function apiCreateNote(docPath, payload) {
  const res = await fetch('/api/canvas/notes', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...authHeaders() },
    body: JSON.stringify({ path: docPath, ...payload }),
  });
  if (!res.ok) throw new Error('create failed');
  const data = await res.json();
  const list = Array.isArray(data?.notes) ? data.notes : [];
  notesCache.set(docPath, list);
  return { note: data.note, notes: list };
}

async function apiUpdateNote(docPath, payload) {
  const res = await fetch('/api/canvas/notes', {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', ...authHeaders() },
    body: JSON.stringify({ path: docPath, ...payload }),
  });
  if (!res.ok) throw new Error('update failed');
  const data = await res.json();
  const list = Array.isArray(data?.notes) ? data.notes : [];
  notesCache.set(docPath, list);
  return { note: data.note, notes: list };
}

async function apiDeleteNote(docPath, id) {
  const res = await fetch(`/api/canvas/notes?path=${encodeURIComponent(docPath)}&id=${encodeURIComponent(id)}`, {
    method: 'DELETE',
    headers: { ...authHeaders() },
  });
  if (!res.ok) throw new Error('delete failed');
  const data = await res.json();
  const list = Array.isArray(data?.notes) ? data.notes : [];
  notesCache.set(docPath, list);
  return list;
}

// ── DOM Highlighting (Markdown / PDF / HTML iframe) ───────────────────────────

function unwrapHighlights(root) {
  if (!root) return;
  const marks = root.querySelectorAll('mark.nf-cn-hl');
  for (const m of marks) {
    const p = m.parentNode;
    if (!p) continue;
    while (m.firstChild) p.insertBefore(m.firstChild, m);
    p.removeChild(m);
    p.normalize();
  }
}

function applyNotesToRoot(root, notes) {
  if (!root || !Array.isArray(notes)) return;
  unwrapHighlights(root);
  if (!notes.length) return;

  for (const item of notes) {
    const exact = item?.quote?.exact;
    if (!exact) continue;

    const nodes = [];
    let full = '';
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    let n;
    while ((n = walker.nextNode())) {
      if (n.parentElement?.closest('script, style, mark.nf-cn-hl')) continue;
      const v = n.nodeValue || '';
      if (!v) continue;
      nodes.push({ node: n, start: full.length, len: v.length });
      full += v;
    }

    let idx = full.indexOf(exact);
    if (idx < 0) continue;
    const prefix = (item.quote.prefix || '').slice(-24);
    if (prefix) {
      let pos = 0;
      let best = -1;
      while ((pos = full.indexOf(exact, pos)) >= 0) {
        if (full.slice(Math.max(0, pos - prefix.length), pos) === prefix) {
          best = pos;
          break;
        }
        pos++;
      }
      if (best >= 0) idx = best;
    }

    const end = idx + exact.length;
    for (let j = nodes.length - 1; j >= 0; j--) {
      const seg = nodes[j];
      const segEnd = seg.start + seg.len;
      if (segEnd <= idx || seg.start >= end) continue;
      const sOff = Math.max(0, idx - seg.start);
      const eOff = Math.min(seg.len, end - seg.start);
      if (eOff <= sOff) continue;
      try {
        const r = document.createRange();
        r.setStart(seg.node, sOff);
        r.setEnd(seg.node, eOff);
        const mk = document.createElement('mark');
        mk.className = 'nf-cn-hl' + (item.note ? ' is-note' : '');
        mk.dataset.cnId = item.id;
        mk.dataset.cnColor = item.color || 'yellow';
        r.surroundContents(mk);
      } catch { /* cross-boundary partial wrap fallback */ }
    }
  }
}

function hydratePane(pane, notes) {
  if (!pane) return;
  ensureFabMounted();
  const md = pane.querySelector('.canvas-md-viewer, .md-viewer');
  if (md) applyNotesToRoot(md, notes);

  const textLayers = pane.querySelectorAll('.pdf-page-wrap[data-page] .textLayer');
  for (const tl of textLayers) {
    const pageNum = Number(tl.closest('.pdf-page-wrap')?.dataset.page || 0);
    const pageNotes = notes.filter((n) => !n.quote?.page || n.quote.page === pageNum);
    applyNotesToRoot(tl, pageNotes);
  }

  const iframe = pane.querySelector('iframe[data-nf-canvas-html]');
  if (iframe?.contentWindow) {
    try {
      iframe.contentWindow.postMessage({ _nfNotesSync: notes }, '*');
    } catch { /* noop */ }
  }
}

// ── Floating Selection Toolbar & Note Composer ────────────────────────────────

function ensureToolbar() {
  if (toolbarEl) return toolbarEl;
  const bar = document.createElement('div');
  bar.className = 'cn-sel-toolbar nf-glass';
  bar.hidden = true;
  bar.setAttribute('role', 'toolbar');
  bar.setAttribute('aria-label', '划词笔记工具条');

  const colorsHtml = COLORS.map((c) => (
    `<button type="button" class="cn-color-dot" data-color="${c.id}" title="${c.label}" aria-label="${c.label}"></button>`
  )).join('');

  bar.innerHTML = `
    <div class="cn-sel-colors" role="group" aria-label="高亮颜色">${colorsHtml}</div>
    <span class="cn-sel-sep"></span>
    <button type="button" class="cn-sel-btn" data-act="note" title="批注">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z"/></svg>
      <span class="cn-lbl-hide-sm">批注</span>
    </button>
    <button type="button" class="cn-sel-btn canvas-selection-ask-btn" data-act="ask" title="Ask">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M15 14c.2-1 .7-1.7 1.5-2.5 1-.9 1.5-2.2 1.5-3.5A6 6 0 0 0 6 8c0 1 .2 2.2 1.5 3.5.7.7 1.3 1.5 1.5 2.5"/><path d="M9 18h6"/><path d="M10 22h4"/></svg>
      <span class="cn-lbl-hide-sm">Ask</span>
    </button>
    <button type="button" class="cn-sel-btn" data-act="term" title="词条">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M4 19.5v-15A2.5 2.5 0 0 1 6.5 2H20v20H6.5a2.5 2.5 0 0 1 0-5H20"/></svg>
      <span class="cn-lbl-hide-sm">词条</span>
    </button>
    <button type="button" class="cn-sel-btn" data-act="copy" title="复制">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect width="14" height="14" x="8" y="8" rx="2"/><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/></svg>
    </button>
    <button type="button" class="cn-sel-btn is-danger" data-act="remove" title="移除" hidden>
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18"/><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"/><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"/></svg>
    </button>
  `;

  removeBtnEl = bar.querySelector('[data-act="remove"]');

  bar.addEventListener('mousedown', (e) => {
    if (e.cancelable) e.preventDefault();
  });

  bar.addEventListener('click', async (e) => {
    e.stopPropagation();
    const colorBtn = e.target.closest('.cn-color-dot');
    if (colorBtn) {
      await handleColorPick(colorBtn.dataset.color);
      return;
    }
    const actBtn = e.target.closest('[data-act]');
    if (!actBtn) return;
    const act = actBtn.dataset.act;
    if (act === 'note') openComposer();
    else if (act === 'ask') {
      const sel = pendingSel;
      hideToolbar();
      await explainSelection(sel);
    } else if (act === 'term') {
      const sel = pendingSel;
      hideToolbar();
      await createTermFromSelection(sel);
    } else if (act === 'copy') {
      if (pendingSel?.text) {
        const ok = await copyToClipboard(pendingSel.text);
        showToast(ok ? '已复制' : '复制失败', ok ? 'success' : 'error');
      }
      hideToolbar();
    } else if (act === 'remove') {
      await handleRemoveHighlight();
    }
  });

  document.body.appendChild(bar);
  toolbarEl = bar;
  return bar;
}

function ensureComposer() {
  if (composerEl) return composerEl;
  const card = document.createElement('div');
  card.className = 'cn-note-composer nf-glass';
  card.hidden = true;
  card.innerHTML = `
    <div class="cn-note-composer-quote"></div>
    <textarea class="cn-note-composer-input" placeholder="添加批注…"></textarea>
    <div class="cn-note-composer-foot">
      <div class="cn-note-composer-btns">
        <button type="button" class="cn-mini-btn cn-mini-btn-ghost" data-act="cancel">取消</button>
        <button type="button" class="cn-mini-btn cn-mini-btn-primary" data-act="save">保存</button>
      </div>
    </div>
  `;
  composerQuoteEl = card.querySelector('.cn-note-composer-quote');
  composerInputEl = card.querySelector('.cn-note-composer-input');

  card.querySelector('[data-act="cancel"]').addEventListener('click', (e) => {
    e.stopPropagation();
    hideComposer();
  });
  card.querySelector('[data-act="save"]').addEventListener('click', (e) => {
    e.stopPropagation();
    saveComposerNote();
  });
  composerInputEl.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      saveComposerNote();
    } else if (e.key === 'Escape') {
      hideComposer();
    }
  });

  document.body.appendChild(card);
  composerEl = card;
  return card;
}

function positionFixedNearRect(el, rect, bounds, preferBelow = false) {
  el.hidden = false;
  const w = el.offsetWidth || 290;
  const h = el.offsetHeight || 40;
  const gap = 8;
  const b = bounds || canvasSafeBounds(currentPane);
  const minLeft = b.left;
  const maxLeft = Math.max(minLeft, b.right - w);
  const left = Math.min(Math.max((rect.left + rect.right - w) / 2, minLeft), maxLeft);

  let top;
  if (!preferBelow && rect.top - h - gap >= b.top) {
    top = rect.top - h - gap;
  } else if (rect.bottom + gap + h <= b.bottom) {
    top = rect.bottom + gap;
  } else {
    top = Math.min(Math.max(rect.top + gap, b.top), Math.max(b.top, b.bottom - h));
  }
  el.style.left = `${Math.round(left)}px`;
  el.style.top = `${Math.round(top)}px`;
}

function showToolbar(sel, bounds, editId = null) {
  pendingSel = sel;
  editingNoteId = editId;
  const bar = ensureToolbar();
  removeBtnEl.hidden = !editId;

  const list = notesCache.get(currentDocPath) || [];
  const activeItem = editId ? list.find((x) => x.id === editId) : null;
  bar.querySelectorAll('.cn-color-dot').forEach((dot) => {
    dot.classList.toggle('is-active', Boolean(activeItem && activeItem.color === dot.dataset.color));
  });
  positionFixedNearRect(bar, sel.rect, bounds, false);
}

function hideToolbar() {
  if (toolbarEl) toolbarEl.hidden = true;
}

function hideComposer() {
  if (composerEl) composerEl.hidden = true;
}

function openComposer() {
  const docPath = pendingSel?.absPath || currentDocPath;
  const list = notesCache.get(docPath) || [];
  const existing = editingNoteId ? list.find((x) => x.id === editingNoteId) : null;
  const card = ensureComposer();
  composerQuoteEl.textContent = existing ? existing.quote?.exact || '' : (pendingSel?.text || '');
  composerInputEl.value = existing ? (existing.note || '') : '';
  const anchorRect = pendingSel?.rect || toolbarEl?.getBoundingClientRect() || { left: 100, top: 120, right: 200, bottom: 140, width: 100, height: 20 };
  hideToolbar();
  positionFixedNearRect(card, anchorRect, canvasSafeBounds(pendingSel?.paneEl || currentPane), true);
  composerInputEl.focus();
}

async function handleColorPick(color) {
  const docPath = pendingSel?.absPath || currentDocPath;
  if (!docPath) {
    showToast('无法保存', 'error');
    hideToolbar();
    return;
  }
  try {
    if (editingNoteId) {
      const { notes } = await apiUpdateNote(docPath, { id: editingNoteId, color });
      hydratePane(currentPane, notes);
      renderPopoverList();
      updateFabBadge(notes.length);
      showToast('已更新', 'success');
    } else if (pendingSel?.text) {
      const { notes } = await apiCreateNote(docPath, {
        color,
        quote: {
          exact: pendingSel.text,
          prefix: pendingSel.before || '',
          suffix: pendingSel.after || '',
          page: pendingSel.page || undefined,
        },
      });
      try { window.getSelection()?.removeAllRanges(); } catch { /* noop */ }
      if (pendingSel.kind === 'iframe' && pendingSel.iframeEl?.contentWindow) {
        try { pendingSel.iframeEl.contentWindow.postMessage({ _nfClearSelection: true }, '*'); } catch { /* noop */ }
      }
      hydratePane(currentPane, notes);
      renderPopoverList();
      updateFabBadge(notes.length);
      showToast('已高亮', 'success');
    }
  } catch {
    showToast('保存失败', 'error');
  }
  hideToolbar();
}

async function saveComposerNote() {
  const text = (composerInputEl?.value || '').trim();
  const docPath = pendingSel?.absPath || currentDocPath;
  if (!docPath) {
    hideComposer();
    return;
  }
  try {
    if (editingNoteId) {
      const { notes } = await apiUpdateNote(docPath, { id: editingNoteId, note: text });
      hydratePane(currentPane, notes);
      renderPopoverList();
      updateFabBadge(notes.length);
      showToast('已保存', 'success');
    } else if (pendingSel?.text) {
      const { notes } = await apiCreateNote(docPath, {
        color: 'yellow',
        quote: {
          exact: pendingSel.text,
          prefix: pendingSel.before || '',
          suffix: pendingSel.after || '',
          page: pendingSel.page || undefined,
        },
        note: text,
      });
      try { window.getSelection()?.removeAllRanges(); } catch { /* noop */ }
      if (pendingSel.kind === 'iframe' && pendingSel.iframeEl?.contentWindow) {
        try { pendingSel.iframeEl.contentWindow.postMessage({ _nfClearSelection: true }, '*'); } catch { /* noop */ }
      }
      hydratePane(currentPane, notes);
      renderPopoverList();
      updateFabBadge(notes.length);
      showToast(text ? '已保存' : '已高亮', 'success');
    }
  } catch {
    showToast('保存失败', 'error');
  }
  hideComposer();
}

async function handleRemoveHighlight() {
  const docPath = pendingSel?.absPath || currentDocPath;
  if (!docPath || !editingNoteId) {
    hideToolbar();
    return;
  }
  try {
    const notes = await apiDeleteNote(docPath, editingNoteId);
    hydratePane(currentPane, notes);
    renderPopoverList();
    updateFabBadge(notes.length);
    showToast('已移除', 'success');
  } catch {
    showToast('移除失败', 'error');
  }
  hideToolbar();
}

// ── Notes Light Popover (.nf-glass, NO top-left X) ────────────────────────────

function ensurePopover() {
  if (popoverEl) return popoverEl;
  const pop = document.createElement('aside');
  pop.className = 'cn-notes-popover nf-glass';
  pop.hidden = true;
  pop.setAttribute('aria-label', '文档笔记');

  const dotsHtml = COLORS.map((c) => (
    `<button type="button" class="cn-filter-dot" data-filter="${c.id}" data-color="${c.id}" title="${c.label}" aria-label="筛选${c.label}"></button>`
  )).join('');

  pop.innerHTML = `
    <div class="cn-notes-pop-head">
      <div class="cn-notes-pop-title">
        <span>文档笔记</span>
        <span class="cn-notes-pop-count">0</span>
      </div>
      <button type="button" class="cn-export-md-btn" data-act="export-md" title="导出">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" x2="12" y1="15" y2="3"/></svg>
        <span>导出</span>
      </button>
    </div>
    <div class="cn-notes-filter-row">
      <button type="button" class="cn-filter-chip is-active" data-filter="all">全部</button>
      ${dotsHtml}
    </div>
    <div class="cn-notes-list"></div>
  `;

  popCountEl = pop.querySelector('.cn-notes-pop-count');
  notesListEl = pop.querySelector('.cn-notes-list');

  pop.querySelector('.cn-notes-filter-row').addEventListener('click', (e) => {
    const btn = e.target.closest('[data-filter]');
    if (!btn) return;
    activeFilter = btn.dataset.filter;
    pop.querySelectorAll('[data-filter]').forEach((el) => {
      el.classList.toggle('is-active', el.dataset.filter === activeFilter);
    });
    renderPopoverList();
  });

  pop.querySelector('[data-act="export-md"]').addEventListener('click', (e) => {
    e.stopPropagation();
    exportAnnotatedMarkdown();
  });

  document.body.appendChild(pop);
  popoverEl = pop;
  return pop;
}

function renderPopoverList() {
  if (!popoverEl || !notesListEl) return;
  const all = notesCache.get(currentDocPath) || [];
  if (popCountEl) popCountEl.textContent = String(all.length);

  const list = activeFilter === 'all' ? all : all.filter((x) => x.color === activeFilter);
  if (!list.length) {
    notesListEl.innerHTML = '<div class="cn-notes-empty"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M16 3H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V8Z"/><path d="M15 3v4a2 2 0 0 0 2 2h4"/></svg><span>暂无笔记</span></div>';
    return;
  }

  notesListEl.innerHTML = '';
  for (const item of list) {
    const card = document.createElement('div');
    card.className = 'cn-note-item';
    card.dataset.color = item.color || 'yellow';
    const loc = item.quote?.page ? `P. ${item.quote.page}` : (item.quote?.heading || '摘录');
    card.innerHTML = `
      <div class="cn-note-item-quote">“${escHtml(item.quote?.exact || '')}”</div>
      ${item.note ? `<div class="cn-note-item-body">${escHtml(item.note)}</div>` : ''}
      <div class="cn-note-item-meta">
        <span>${escHtml(loc)}</span>
        <span class="cn-note-item-actions">
          <button type="button" class="cn-note-item-act" data-act="edit">编辑</button>
          <button type="button" class="cn-note-item-act" data-act="del">删除</button>
        </span>
      </div>
    `;

    card.addEventListener('click', async (e) => {
      const actBtn = e.target.closest('[data-act]');
      if (actBtn) {
        e.stopPropagation();
        if (actBtn.dataset.act === 'del') {
          editingNoteId = item.id;
          pendingSel = { absPath: currentDocPath };
          await handleRemoveHighlight();
        } else {
          editingNoteId = item.id;
          pendingSel = { absPath: currentDocPath, text: item.quote?.exact || '', paneEl: currentPane };
          openComposer();
        }
        return;
      }
      scrollToHighlight(item.id);
    });
    notesListEl.appendChild(card);
  }
}

function scrollToHighlight(id) {
  if (!currentPane || !id) return;
  const safeId = String(id).replace(/"/g, '');
  const mark = currentPane.querySelector(`mark.nf-cn-hl[data-cn-id="${safeId}"]`);
  if (mark) {
    mark.scrollIntoView({ behavior: 'smooth', block: 'center' });
    mark.classList.add('is-flash');
    setTimeout(() => mark.classList.remove('is-flash'), 1200);
    return;
  }
  const iframe = currentPane.querySelector('iframe[data-nf-canvas-html]');
  if (iframe?.contentWindow) {
    try { iframe.contentWindow.postMessage({ _nfNotesScrollTo: id }, '*'); } catch { /* noop */ }
  }
}

async function exportAnnotatedMarkdown() {
  const all = notesCache.get(currentDocPath) || [];
  if (!all.length) {
    showToast('暂无笔记', 'info');
    return;
  }
  const { title } = getActiveDocInfo();
  const colorMap = Object.fromEntries(COLORS.map((c) => [c.id, c.label]));
  const lines = [
    `# ${title} · 阅读批注导出`,
    '',
    `> 原文档：\`${currentDocPath}\``,
    '',
  ];
  all.forEach((item, i) => {
    const cLabel = colorMap[item.color] || item.color;
    const loc = item.quote?.page ? ` · P.${item.quote.page}` : '';
    lines.push(`## ${i + 1}. [${cLabel}${loc}]`);
    lines.push('');
    lines.push(`> ${String(item.quote?.exact || '').replace(/\n/g, '\n> ')}`);
    if (item.note) {
      lines.push('');
      lines.push(`**批注：** ${item.note}`);
    }
    lines.push('');
  });
  const mdText = lines.join('\n');
  await copyToClipboard(mdText);
  try {
    const blob = new Blob([mdText], { type: 'text/markdown;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${title.replace(/\.[^.]+$/, '')}-notes.md`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  } catch { /* noop */ }
  showToast('已导出并复制', 'success');
}

// ── Viewport FAB Mounting ─────────────────────────────────────────────────────

let notesFabBtn = null;

function updateFabBadge(count) {
  if (!fabBadgeEl) return;
  fabBadgeEl.textContent = String(count);
  fabBadgeEl.hidden = !count;
}

function unmountFab() {
  if (fabHandle) {
    try { fabHandle.destroy(); } catch { /* noop */ }
    fabHandle = null;
  }
  fabHostEl = null;
  fabBadgeEl = null;
  if (popoverEl) popoverEl.hidden = true;
}

function ensureFabMounted() {
  if (!notesFabBtn) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.id = 'canvas-notes-fab';
    btn.className = 'canvas-button g2-fab cn-notes-fab';
    btn.title = '文档笔记';
    btn.setAttribute('aria-label', '文档笔记');
    const ic = document.createElement('i');
    ic.setAttribute('data-lucide', 'sticky-note');
    ic.setAttribute('aria-hidden', 'true');
    btn.appendChild(ic);
    fabBadgeEl = document.createElement('span');
    fabBadgeEl.className = 'cn-fab-badge';
    fabBadgeEl.hidden = true;
    btn.appendChild(fabBadgeEl);
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      const pop = ensurePopover();
      const willOpen = pop.hidden;
      pop.hidden = !willOpen;
      if (willOpen) renderPopoverList();
    });
    if (typeof lucide !== 'undefined') createIconsIn(btn);
    notesFabBtn = btn;
  }
  setCanvasBrExtraFab(notesFabBtn);
}

let readerPanelOpen = false;

function isMobilePageOk() {
  if (!document.body.classList.contains('mobile-layer')) return true;
  const nav = /** @type {any} */ (window).__nfMobileNav;
  return !!(nav && nav.top === 'canvas');
}

function isNoteableEntry(entry, pane) {
  const docPath = entry && (entry.absPath || entry.filePath);
  if (!docPath) return false;
  if (!(isMdHtmlFile(docPath) || isPdfFile(docPath))) return false;
  if (pane && pane.dataset && pane.dataset.diffMode === '1') return false;
  return true;
}

function unmountFab() {
  if (notesFabBtn) notesFabBtn.hidden = true;
  setCanvasBrExtraFab(null);
  syncBrFabGroup();
  if (popoverEl) popoverEl.hidden = true;
}

async function syncActiveDocument() {
  const entry = activeCanvasEntry();
  const { docPath, pane } = getActiveDocInfo();
  if (!isNoteableEntry(entry, pane) || readerPanelOpen || !isMobilePageOk()) {
    currentDocPath = '';
    currentPane = null;
    updateFabBadge(0);
    unmountFab();
    return;
  }
  currentDocPath = docPath;
  currentPane = pane;
  if (!docPath) {
    unmountFab();
    return;
  }
  ensureFabMounted();
  if (notesFabBtn) notesFabBtn.hidden = false;
  syncBrFabGroup();
  const notes = await fetchNotes(docPath);
  if (currentDocPath !== docPath) return;
  updateFabBadge(notes.length);
  hydratePane(pane, notes);
  if (popoverEl && !popoverEl.hidden) renderPopoverList();
}

export function initCanvasNotes() {
  if (inited) return;
  inited = true;

  setSelectionToolbarHandler({
    show: (sel, bounds) => showToolbar(sel, bounds, null),
    hide: () => hideToolbar(),
  });

  // Click on existing highlight in Markdown or PDF
  document.addEventListener('click', (e) => {
    const mark = e.target.closest('mark.nf-cn-hl');
    if (!mark) return;
    const sel = window.getSelection();
    if (sel && !sel.isCollapsed && sel.toString().trim().length > 1) return;
    const pane = mark.closest('.canvas-tab-pane');
    if (!pane) return;
    e.stopPropagation();
    const id = mark.dataset.cnId;
    const rect = mark.getBoundingClientRect();
    showToolbar(
      {
        kind: 'dom',
        text: mark.textContent || '',
        rect,
        paneEl: pane,
        absPath: currentDocPath,
      },
      canvasSafeBounds(pane),
      id
    );
  });

  // HTML iframe highlight click
  window.addEventListener('message', (e) => {
    if (!e.data || !e.data._nfNoteClick) return;
    const iframes = document.querySelectorAll('.canvas-tab-pane iframe[data-nf-canvas-html]');
    let matched = null;
    for (const f of iframes) {
      if (f.contentWindow === e.source) { matched = f; break; }
    }
    if (!matched) return;
    const pane = matched.closest('.canvas-tab-pane');
    const ir = matched.getBoundingClientRect();
    const r = e.data._nfNoteClick.rect;
    const parentRect = {
      left: ir.left + r.left,
      top: ir.top + r.top,
      right: ir.left + r.right,
      bottom: ir.top + r.bottom,
      width: r.width,
      height: r.height,
    };
    showToolbar(
      {
        kind: 'iframe',
        text: '',
        rect: parentRect,
        iframeEl: matched,
        paneEl: pane,
        absPath: currentDocPath,
      },
      canvasSafeBounds(pane),
      e.data._nfNoteClick.id
    );
  });

  // Light dismiss (click outside / Escape)
  document.addEventListener('pointerdown', (e) => {
    if (popoverEl && !popoverEl.hidden && !popoverEl.contains(e.target) && !e.target.closest('#canvas-notes-fab')) {
      popoverEl.hidden = true;
    }
    if (toolbarEl && !toolbarEl.hidden && !toolbarEl.contains(e.target) && !e.target.closest('mark.nf-cn-hl')) {
      hideToolbar();
    }
    if (composerEl && !composerEl.hidden && !composerEl.contains(e.target)) {
      hideComposer();
    }
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      if (popoverEl) popoverEl.hidden = true;
      hideToolbar();
      hideComposer();
    }
  });

  // Re-hydrate on tab switch/close, mobile nav, reader panel toggle, PDF page render/zoom, Markdown render, HTML iframe ready
  const onTabOrViewChange = () => {
    hideToolbar();
    hideComposer();
    if (popoverEl) popoverEl.hidden = true;
    syncActiveDocument();
  };
  document.addEventListener('canvas-tab-switched', onTabOrViewChange);
  document.addEventListener('canvas-tab-closed', onTabOrViewChange);
  document.addEventListener('nf:mobile-nav', onTabOrViewChange);
  document.addEventListener('nf-reader-panel-toggle', (e) => {
    const d = (/** @type {CustomEvent<{open?: boolean}>} */ (e)).detail;
    readerPanelOpen = !!(d && d.open);
    syncActiveDocument();
  });
  document.addEventListener('nf:mobile-nav', (e) => {
    if (e.detail?.top === 'canvas') {
      ensureFabMounted();
    }
  });
  document.addEventListener('nf-pdf-textlayer-rendered', (e) => {
    const pane = e.detail?.pane;
    const tl = e.detail?.textLayer;
    const pageNum = Number(e.detail?.page || 0);
    if (!pane || !tl) return;
    const notes = notesCache.get(currentDocPath) || [];
    const pageNotes = notes.filter((n) => !n.quote?.page || n.quote.page === pageNum);
    applyNotesToRoot(tl, pageNotes);
  });
  document.addEventListener('nf-md-rendered', (e) => {
    const md = e.detail?.mdHost;
    if (!md) return;
    const notes = notesCache.get(currentDocPath) || [];
    applyNotesToRoot(md, notes);
  });
  document.addEventListener('nf-html-iframe-ready', (e) => {
    const iframe = e.detail?.iframe;
    if (!iframe?.contentWindow) return;
    const notes = notesCache.get(currentDocPath) || [];
    try { iframe.contentWindow.postMessage({ _nfNotesSync: notes }, '*'); } catch { /* noop */ }
  });

  syncActiveDocument();
}
