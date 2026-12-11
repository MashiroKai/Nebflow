// canvasSelectionAsk.js — Canvas 文档划词 / 多选 Ask + 解释后自动创建词条
// 1. 支持 Markdown / PDF / 纯文本 / 电子书（epub/mobi）选区及 HTML iframe（postMessage 桥）；
// 2. 沿用 f02b79a8f（pressingAnchor + pressedSelection）移动端触控保护；
// 3. 复用 createAskFab（askFab.js）与 termTip（showTermTipCustom / updateTermTipCustom）；
// 4. 选区 ≤ 100 字且文档归属某项目时，自动调 POST /api/wiki/terms 写入项目 GLOSSARY.md 并即时高亮。

import { sendWs } from './ws.js';
import { getLocale } from './i18n.js';
import { createAskFab } from './askFab.js';
import { showTermTipCustom, updateTermTipCustom, hideTermTip } from './termTip.js';
import { authHeaders } from './flowHelpers.js';
import { uiBridge } from './state.js';
import { activeCanvasEntry } from './canvas.js';
import { injectTermIntoGraphCache, refreshAutoTermsInPane } from './viewers/markdown.js';

const MAX_AUTO_TERM_LEN = 100;
const CONTEXT_CHARS = 400;

function tt(zh, en) {
  return getLocale() === 'zh-CN' ? zh : en;
}

// ── Project resolution cache (GET /api/projects) ─────────────────────────────
let projectsCache = null;
let projectsCacheAt = 0;
let projectsInflight = null;
const PROJECTS_TTL_MS = 60_000;

async function fetchProjectsList() {
  if (projectsCache && Date.now() - projectsCacheAt < PROJECTS_TTL_MS) return projectsCache;
  if (!projectsInflight) {
    projectsInflight = fetch('/api/projects', { headers: { ...authHeaders() } })
      .then((r) => (r.ok ? r.json() : null))
      .then((d) => {
        const list = d && Array.isArray(d.projects) ? d.projects : [];
        projectsCache = list;
        projectsCacheAt = Date.now();
        return list;
      })
      .catch(() => projectsCache || [])
      .finally(() => { projectsInflight = null; });
  }
  return projectsInflight;
}

function normPath(p) {
  return String(p || '').replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase();
}

function pathHasPrefix(filePath, dirPath) {
  const f = normPath(filePath);
  const d = normPath(dirPath);
  if (!f || !d) return false;
  return f === d || f.startsWith(d + '/');
}

/**
 * Resolve project name for any Canvas document path:
 * 1. Explicit `entry.project`;
 * 2. Registration vault path `.../projects/<name>/.stand/docs/...`;
 * 3. Workspace prefix match against `/api/projects` (longest workspace wins).
 */
async function resolveProjectForDoc(entry) {
  if (!entry) return null;
  if (entry.project) return String(entry.project);
  const absPath = String(entry.absPath || entry.filePath || '');
  if (!absPath) return null;

  const norm = absPath.replace(/\\/g, '/');
  const vaultMatch = norm.match(/\/projects\/([^/]+)\/\.stand\/docs(?:\/|$)/i);
  const projects = await fetchProjectsList();

  if (vaultMatch && vaultMatch[1]) {
    const candidate = vaultMatch[1];
    if (!projects.length || projects.some((p) => p && p.name === candidate)) {
      return candidate;
    }
  }

  let bestProj = null;
  let bestLen = -1;
  for (const p of projects) {
    if (!p || !p.name || !p.workspace) continue;
    if (pathHasPrefix(absPath, p.workspace)) {
      const len = normPath(p.workspace).length;
      if (len > bestLen) {
        bestLen = len;
        bestProj = p.name;
      }
    }
  }
  return bestProj;
}

// ── Concise definition & question helpers ────────────────────────────────────

function previewTitle(text) {
  const s = String(text || '').replace(/\s+/g, ' ').trim();
  return s.length > 28 ? s.slice(0, 27) + '…' : (s || tt('选区解释', 'Selection'));
}

export function extractConciseDefinition(explainText) {
  const cleaned = String(explainText || '')
    .replace(/```[\s\S]*?```/g, ' ')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\*\*([^*]+)\*\*/g, '$1')
    .replace(/\*([^*]+)\*/g, '$1')
    .replace(/^#+\s*/gm, '')
    .replace(/^\s*[-*•]\s+/gm, '')
    .replace(/\s+/g, ' ')
    .trim();
  if (!cleaned) return '';
  const sentences = cleaned.split(/(?<=[。！？.!?])\s*/).filter(Boolean);
  let out = sentences[0] || cleaned;
  if (out.length < 16 && sentences[1]) {
    out = `${out} ${sentences[1]}`.trim();
  }
  if (out.length > 180) {
    out = out.slice(0, 179).trimEnd() + '…';
  }
  return out;
}

function buildExplainQuestion(sel) {
  const parts = [];
  if (sel.fileName) parts.push(`Document: ${sel.fileName}`);
  if (sel.page) parts.push(`Page: ${sel.page}`);
  const header = parts.length ? `[${parts.join(' | ')}]\n` : '';
  const before = sel.before ? `<before>\n${sel.before}\n</before>\n` : '';
  const after = sel.after ? `\n<after>\n${sel.after}\n</after>` : '';
  return `${header}${before}<selection>\n${sel.text}\n</selection>${after}`;
}

// ── Floating Ask button & f02b79a8f touch protection ─────────────────────────

/** @type {HTMLButtonElement|null} */
let anchorEl = null;
let pressingAnchor = false;
let pressedSelection = null;
let pressReleaseTimer = 0;

/** Current active selection snapshot (DOM or iframe). */
let currentSelection = null;
/** Snapshot preserved for PDF textLayer unmount/scroll. */
let pdfSnapshot = null;

function ensureAnchor() {
  if (anchorEl) return anchorEl;
  const btn = createAskFab({
    className: 'canvas-selection-ask-btn',
    icon: 'explain',
    title: tt('解释选中的文字', 'Explain selection'),
    label: tt('解释选中的文字', 'Explain selection'),
  });
  btn.hidden = true;

  const beginPress = (e) => {
    if (e.type === 'mousedown' && e.cancelable) e.preventDefault();
    pressingAnchor = true;
    if (!pressedSelection) pressedSelection = currentSelection || readDomSelection();
    if (pressReleaseTimer) {
      clearTimeout(pressReleaseTimer);
      pressReleaseTimer = 0;
    }
  };
  const endPress = () => {
    if (!pressingAnchor) return;
    if (pressReleaseTimer) clearTimeout(pressReleaseTimer);
    pressReleaseTimer = setTimeout(() => {
      pressReleaseTimer = 0;
      pressingAnchor = false;
      pressedSelection = null;
    }, 320);
  };

  btn.addEventListener('pointerdown', beginPress);
  btn.addEventListener('mousedown', beginPress);
  btn.addEventListener('touchstart', beginPress, { passive: false });
  btn.addEventListener('pointerup', endPress);
  btn.addEventListener('pointercancel', endPress);
  btn.addEventListener('mouseup', endPress);
  btn.addEventListener('touchend', endPress, { passive: true });
  btn.addEventListener('touchcancel', endPress, { passive: true });

  btn.addEventListener('click', (e) => {
    e.preventDefault();
    e.stopPropagation();
    onAnchorClick();
  });

  document.body.appendChild(btn);
  anchorEl = btn;
  return btn;
}

/** Optional unified selection toolbar handler registered by canvasNotes.js. */
let externalToolbarHandler = null;
export function setSelectionToolbarHandler(handler) {
  externalToolbarHandler = handler || null;
}

function hideAnchor() {
  if (anchorEl) anchorEl.hidden = true;
  if (externalToolbarHandler && typeof externalToolbarHandler.hide === 'function') {
    externalToolbarHandler.hide();
  }
  currentSelection = null;
}

function isElVisible(el) {
  if (!el || !el.isConnected || el.hidden) return false;
  const st = getComputedStyle(el);
  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
  const r = el.getBoundingClientRect();
  return r.width > 0 && r.height > 0;
}

function resolveCanvasHost(paneEl) {
  if (paneEl && paneEl.isConnected) {
    const mobilePage = paneEl.closest('.mf-canvas-page');
    if (mobilePage && isElVisible(mobilePage)) return mobilePage;
  }
  const content = document.getElementById('canvas-content');
  if (content && isElVisible(content)) return content;
  const panel = document.getElementById('canvas-panel');
  if (panel && isElVisible(panel)) return panel;
  return paneEl || null;
}

function canvasSafeBounds(paneEl) {
  const vv = window.visualViewport;
  const vw = vv && vv.width ? vv.width : window.innerWidth;
  const vh = vv && vv.height ? vv.height : window.innerHeight;
  const vLeft = vv ? vv.offsetLeft : 0;
  const vTop = vv ? vv.offsetTop : 0;

  const host = resolveCanvasHost(paneEl || currentSelection?.paneEl);
  const cr = host ? host.getBoundingClientRect() : { left: vLeft, top: vTop, right: vLeft + vw, bottom: vTop + vh };

  let minTop = Math.max(vTop + 8, cr.top + 8);
  for (const sel of ['.canvas-header', '#canvas-tab-bar', '#canvas-head', '.canvas-tabs', '.canvas-toolbar', '.mf-canvas-ring', '.mf-canvas-bar']) {
    const el = document.querySelector(sel);
    if (!el || !isElVisible(el)) continue;
    const r = el.getBoundingClientRect();
    if (r.height > 0 && r.bottom > minTop && r.top < cr.bottom) {
      minTop = Math.max(minTop, r.bottom + 6);
    }
  }

  let maxBottom = Math.min(vTop + vh - 12, cr.bottom - 12);
  for (const sel of ['.reader-chrome-bar', '.reader-bar', '.ask-fab']) {
    const el = host ? host.querySelector(sel) : document.querySelector(sel);
    if (!el || !isElVisible(el)) continue;
    const r = el.getBoundingClientRect();
    if (r.height > 0 && r.top < maxBottom && r.bottom > cr.top) {
      maxBottom = Math.min(maxBottom, r.top - 8);
    }
  }
  if (maxBottom < minTop + 48) maxBottom = Math.min(vTop + vh - 12, cr.bottom - 12);

  return {
    left: Math.max(vLeft + 8, cr.left + 8),
    right: Math.min(vLeft + vw - 8, cr.right - 8),
    top: minTop,
    bottom: maxBottom,
  };
}

function placeAnchor(sel) {
  if (!sel || !sel.rect) { hideAnchor(); return; }
  if (externalToolbarHandler && typeof externalToolbarHandler.show === 'function') {
    if (anchorEl) anchorEl.hidden = true;
    externalToolbarHandler.show(sel, canvasSafeBounds(sel.paneEl));
    currentSelection = sel;
    return;
  }
  const btn = ensureAnchor();
  btn.hidden = false;
  const w = btn.offsetWidth || 40;
  const h = btn.offsetHeight || 40;
  const gap = 8;
  const b = canvasSafeBounds(sel.paneEl);
  const rr = sel.rect;

  const minLeft = b.left;
  const maxLeft = Math.max(minLeft, b.right - w);
  const desiredLeft = (rr.left + rr.right - w) / 2;
  const left = Math.min(Math.max(desiredLeft, minLeft), maxLeft);

  let top;
  if (rr.top - h - gap >= b.top) {
    top = rr.top - h - gap;
  } else if (rr.bottom + gap + h <= b.bottom) {
    top = rr.bottom + gap;
  } else {
    const visTop = Math.max(rr.top, b.top);
    top = Math.min(Math.max(visTop + gap, b.top), Math.max(b.top, b.bottom - h));
  }

  btn.style.left = `${Math.round(left)}px`;
  btn.style.top = `${Math.round(top)}px`;
  currentSelection = sel;
}

// ── DOM selection reader (Markdown / PDF / Text / Ebook) ─────────────────────

function isIgnoredTarget(node) {
  const el = node && node.nodeType === 1 ? /** @type {Element} */ (node) : node?.parentElement;
  if (!el) return true;
  if (el.closest('input, textarea, select, [contenteditable="true"], .ask-dock, .note-dock, .document-term-card, .canvas-selection-ask-btn, .cn-sel-toolbar, .cn-note-composer, .cn-notes-popover')) {
    return true;
  }
  return false;
}

function isPaneSelectionHost(pane) {
  if (!pane || !isElVisible(pane)) return false;
  if (pane.closest('.mf-canvas-page')) return true;
  const content = document.getElementById('canvas-content');
  const panel = document.getElementById('canvas-panel');
  if (panel && panel.classList.contains('is-filter-empty')) return false;
  if (content && content.contains(pane)) {
    if (!isElVisible(content)) return false;
    const anyActive = content.querySelector('.canvas-tab-pane.active');
    return anyActive ? pane.classList.contains('active') : true;
  }
  return Boolean(panel && panel.contains(pane) && isElVisible(panel));
}

function readDomSelection() {
  const sel = window.getSelection();
  if (!sel || sel.rangeCount === 0 || sel.isCollapsed) return null;
  const range = sel.getRangeAt(0);
  if (isIgnoredTarget(range.startContainer) || isIgnoredTarget(range.endContainer)) return null;

  const text = String(sel.toString() || '');
  if (!text.trim()) return null;

  const commonEl = /** @type {Element|null} */ (range.commonAncestorContainer.nodeType === 1
    ? range.commonAncestorContainer
    : range.commonAncestorContainer.parentElement);
  const activePane = commonEl?.closest('.canvas-tab-pane');
  if (!activePane || !isPaneSelectionHost(activePane) || !activePane.contains(range.commonAncestorContainer)) {
    return null;
  }

  let rect = range.getBoundingClientRect();
  if (!rect || (rect.width <= 0 && rect.height <= 0)) {
    const rects = range.getClientRects();
    if (rects && rects.length) rect = rects[0];
  }
  if (!rect || (rect.width <= 0 && rect.height <= 0)) return null;

  const scope = activePane.querySelector('.canvas-md-viewer, .md-viewer, .text-reader, .canvas-txt-scroll, .large-text, .pdf-pages, .epub-viewer, .mobi-viewer') || activePane;
  let before = '';
  let after = '';
  try {
    if (scope.contains(range.startContainer) && scope.contains(range.endContainer)) {
      const rb = document.createRange();
      rb.selectNodeContents(scope);
      rb.setEnd(range.startContainer, range.startOffset);
      before = rb.toString().slice(-CONTEXT_CHARS);
      const ra = document.createRange();
      ra.selectNodeContents(scope);
      ra.setStart(range.endContainer, range.endOffset);
      after = ra.toString().slice(0, CONTEXT_CHARS);
    }
  } catch { /* ignore cross-node range issues */ }

  const entry = activeCanvasEntry();
  const isPdf = !!(activePane.querySelector('.textLayer') || typeof (/** @type {any} */ (activePane))._nfPdfPage === 'function');
  let page = null;
  if (isPdf) {
    const startEl = range.startContainer.nodeType === 1 ? /** @type {Element} */ (range.startContainer) : range.startContainer.parentElement;
    const pageWrap = startEl?.closest('.pdf-page-wrap[data-page]');
    page = pageWrap ? Number(pageWrap.getAttribute('data-page')) : (typeof (/** @type {any} */ (activePane))._nfPdfPage === 'function' ? (/** @type {any} */ (activePane))._nfPdfPage() : null);
  }

  const snap = {
    kind: isPdf ? 'pdf' : 'dom',
    text,
    before,
    after,
    page,
    rect: { left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom, width: rect.width, height: rect.height },
    paneEl: /** @type {HTMLElement} */ (activePane),
    absPath: entry?.absPath || entry?.filePath || '',
    fileName: entry?.title || '',
    project: entry?.project || activePane.dataset?.project || null,
  };
  if (isPdf) pdfSnapshot = snap;
  return snap;
}

// ── Explain & Auto-Create Term flow ──────────────────────────────────────────

let explainSeq = 0;
/** @type {{ requestId: string, sel: any, virtualAnchor: any }|null} */
let pendingExplain = null;

function createVirtualAnchor(rect) {
  const r = rect || { left: 100, top: 100, right: 140, bottom: 124, width: 40, height: 24 };
  return {
    isConnected: false,
    getBoundingClientRect: () => ({
      left: r.left,
      top: r.top,
      right: r.right,
      bottom: r.bottom,
      width: r.width || Math.max(1, r.right - r.left),
      height: r.height || Math.max(1, r.bottom - r.top),
    }),
    contains: () => false,
    addEventListener: () => {},
    removeEventListener: () => {},
    focus: () => {},
  };
}

function openFollowUp(sel) {
  if (typeof uiBridge.openAskWithSelection === 'function') {
    uiBridge.openAskWithSelection(sel.text);
  }
}

async function onAnchorClick() {
  const sel = currentSelection || pressedSelection || readDomSelection() || pdfSnapshot;
  if (pressReleaseTimer) {
    clearTimeout(pressReleaseTimer);
    pressReleaseTimer = 0;
  }
  pressingAnchor = false;
  pressedSelection = null;

  if (!sel || !String(sel.text || '').trim()) {
    hideAnchor();
    return;
  }

  const savedSel = { ...sel };
  hideAnchor();
  hideTermTip();

  try { window.getSelection()?.removeAllRanges(); } catch { /* noop */ }
  if (savedSel.kind === 'iframe' && savedSel.iframeEl?.contentWindow) {
    try { savedSel.iframeEl.contentWindow.postMessage({ _nfClearSelection: true }, '*'); } catch { /* noop */ }
  }
  pdfSnapshot = null;

  const virtualAnchor = createVirtualAnchor(savedSel.rect);
  const title = previewTitle(savedSel.text);
  const followUp = () => openFollowUp(savedSel);
  const followUpLabel = tt('追问', 'Ask follow-up');

  const requestId = 'csx' + (++explainSeq) + '-' + Date.now().toString(36);
  pendingExplain = { requestId, sel: savedSel, virtualAnchor, title, followUp, followUpLabel };

  await showTermTipCustom(virtualAnchor, {
    title,
    content: tt('解释中…', 'Explaining…'),
    followUp,
    followUpLabel,
  });

  if (!pendingExplain || pendingExplain.requestId !== requestId) return;

  const ok = sendWs({
    type: 'selectionExplain',
    requestId,
    question: buildExplainQuestion(savedSel),
  });
  if (!ok) {
    pendingExplain = null;
    updateTermTipCustom(virtualAnchor, {
      title,
      content: tt('连接已断开，重连后再试。', 'Disconnected — please try again once reconnected.'),
      followUp,
      followUpLabel,
    });
  }
}

async function autoCreateTermIfEligible(pending, explainText) {
  const { sel, virtualAnchor, title, followUp, followUpLabel } = pending;
  const trimmed = String(sel.text || '').trim();
  if (!trimmed || trimmed.length > MAX_AUTO_TERM_LEN) return;

  const project = await resolveProjectForDoc(sel);
  if (!project) return;

  const definition = extractConciseDefinition(explainText);
  if (!definition) return;

  try {
    const res = await fetch('/api/wiki/terms', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...authHeaders() },
      body: JSON.stringify({
        project,
        term: trimmed,
        definition,
        sourcePath: sel.absPath || '',
      }),
    });
    if (!res.ok) return;
    const data = await res.json();
    if (data && data.created && data.term) {
      updateTermTipCustom(virtualAnchor, {
        title,
        content: explainText,
        badge: tt('已收录词条', 'Added to glossary'),
        badgeVariant: 'created',
        followUp,
        followUpLabel,
      });
      injectTermIntoGraphCache(data.term, project);
      if (sel.paneEl) {
        await refreshAutoTermsInPane(sel.paneEl, project, sel.absPath);
      }
    } else if (data && data.existed) {
      updateTermTipCustom(virtualAnchor, {
        title,
        content: explainText,
        badge: tt('词条库已有', 'In glossary'),
        badgeVariant: 'existed',
        followUp,
        followUpLabel,
      });
    }
  } catch { /* silent degradation — explanation remains visible */ }
}

export function canvasSelectionExplainFrame(type, msg) {
  if (!pendingExplain || !msg || msg.requestId !== pendingExplain.requestId) return false;
  const pending = pendingExplain;
  pendingExplain = null;

  if (type === 'selectionExplain') {
    const text = String(msg.text || '').trim() || tt('暂无解释结果。', 'No explanation available.');
    updateTermTipCustom(pending.virtualAnchor, {
      title: pending.title,
      content: text,
      followUp: pending.followUp,
      followUpLabel: pending.followUpLabel,
    });
    void autoCreateTermIfEligible(pending, text);
    return true;
  }

  if (type === 'selectionExplainError') {
    updateTermTipCustom(pending.virtualAnchor, {
      title: pending.title,
      content: String(msg.message || tt('解释失败，请稍后重试。', 'Explanation failed, please retry.')),
      followUp: pending.followUp,
      followUpLabel: pending.followUpLabel,
    });
    return true;
  }
  return false;
}

// ── Event wiring ─────────────────────────────────────────────────────────────

let inited = false;
let scheduleTimer = 0;

function scheduleSync(delay = 40) {
  if (pressingAnchor) return;
  if (scheduleTimer) clearTimeout(scheduleTimer);
  scheduleTimer = setTimeout(() => {
    scheduleTimer = 0;
    if (pressingAnchor) return;
    const sel = readDomSelection();
    if (sel) {
      placeAnchor(sel);
    } else if (!currentSelection || currentSelection.kind !== 'iframe') {
      hideAnchor();
    }
  }, delay);
}

function handleIframeMessage(e) {
  if (!e.data || !Object.prototype.hasOwnProperty.call(e.data, '_nfCanvasSelection')) return;
  if (pressingAnchor) return;

  const iframes = document.querySelectorAll('.canvas-tab-pane iframe[data-nf-canvas-html]');
  let matchedIframe = null;
  for (const f of iframes) {
    if (f.contentWindow === e.source) {
      matchedIframe = /** @type {HTMLIFrameElement} */ (f);
      break;
    }
  }
  if (!matchedIframe) return;

  const paneEl = /** @type {HTMLElement|null} */ (matchedIframe.closest('.canvas-tab-pane'));
  if (!paneEl || !isPaneSelectionHost(paneEl)) return;

  const payload = e.data._nfCanvasSelection;
  if (!payload || !String(payload.text || '').trim() || !payload.rect) {
    if (currentSelection && currentSelection.kind === 'iframe') hideAnchor();
    return;
  }

  const ir = matchedIframe.getBoundingClientRect();
  if (ir.width <= 0 || ir.height <= 0) return;
  const baseW = matchedIframe.offsetWidth || ir.width || 1;
  const baseH = matchedIframe.offsetHeight || ir.height || 1;
  const sx = ir.width / baseW;
  const sy = ir.height / baseH;
  const r = payload.rect;
  const parentRect = {
    left: ir.left + r.left * sx,
    top: ir.top + r.top * sy,
    right: ir.left + r.right * sx,
    bottom: ir.top + r.bottom * sy,
    width: r.width * sx,
    height: r.height * sy,
  };

  const entry = activeCanvasEntry();
  placeAnchor({
    kind: 'iframe',
    text: String(payload.text),
    before: String(payload.before || ''),
    after: String(payload.after || ''),
    page: null,
    rect: parentRect,
    iframeEl: matchedIframe,
    paneEl,
    absPath: entry?.absPath || entry?.filePath || '',
    fileName: entry?.title || '',
    project: entry?.project || paneEl.dataset?.project || null,
  });
}

export function initCanvasSelectionAsk() {
  if (inited) return;
  inited = true;
  document.addEventListener('selectionchange', () => scheduleSync(45));
  document.addEventListener('mouseup', () => scheduleSync(0));
  document.addEventListener('touchend', () => scheduleSync(20), { passive: true });
  window.addEventListener('scroll', () => {
    if (currentSelection && !pressingAnchor) scheduleSync(30);
  }, { passive: true, capture: true });
  window.addEventListener('resize', () => {
    if (currentSelection && !pressingAnchor) scheduleSync(30);
  });
  document.addEventListener('canvas-tab-switched', () => {
    pdfSnapshot = null;
    hideAnchor();
  });
  window.addEventListener('message', handleIframeMessage);
}

export { canvasSafeBounds };

export async function explainSelection(sel) {
  if (sel && sel.text) currentSelection = sel;
  await onAnchorClick();
}

export async function createTermFromSelection(sel) {
  const target = sel || currentSelection || readDomSelection() || pdfSnapshot;
  if (!target || !String(target.text || '').trim()) return false;
  const virtualAnchor = createVirtualAnchor(target.rect || { left: 120, top: 120, right: 200, bottom: 140, width: 80, height: 20 });
  const title = previewTitle(target.text);
  const followUp = () => openFollowUp(target);
  const followUpLabel = tt('追问', 'Ask follow-up');
  await showTermTipCustom(virtualAnchor, {
    title,
    content: tt('正在收录词条…', 'Adding glossary term…'),
    followUp,
    followUpLabel,
  });
  await autoCreateTermIfEligible(
    { sel: target, virtualAnchor, title, followUp, followUpLabel },
    ''
  );
  return true;
}
