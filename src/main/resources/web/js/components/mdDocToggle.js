// components/mdDocToggle.js — Shared Markdown rendered-preview / source-edit toggle.
// Aligns with Canvas Markdown rendering (renderMarkdownWithMath + .canvas-md-viewer)
// and Canvas source-toggle iconography (CODE_ICON_SVG / EYE_ICON_SVG).

import { renderMarkdownWithMath } from '../utils.js';
import { setHtmlTree } from '../dom.js';

const CODE_ICON_SVG = '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><polyline points="16 18 22 12 16 6"/><polyline points="8 6 2 12 8 18"/></svg>';
const EYE_ICON_SVG = '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/></svg>';

/**
 * Creates a reusable Markdown document viewer/editor with rendered preview (default)
 * and one-click toggle to monospace source `<textarea>`.
 *
 * @param {Object} [opts]
 * @param {string} [opts.value='']
 * @param {string} [opts.placeholder='']
 * @param {string} [opts.emptyText='暂无内容']
 * @param {boolean} [opts.disabled=false]
 * @param {number} [opts.rows=8]
 * @param {string} [opts.textareaClass='']
 * @param {string} [opts.ariaLabel='Markdown 文档']
 * @param {boolean} [opts.hideToolbar=false]
 * @param {boolean} [opts.unclipped=false]
 * @param {(val: string) => void} [opts.onInput]
 * @param {(mode: 'preview' | 'source') => void} [opts.onModeChange]
 * @returns {{
 *   root: HTMLElement,
 *   textarea: HTMLTextAreaElement,
 *   preview: HTMLElement,
 *   toggleBtn: HTMLButtonElement,
 *   getValue: () => string,
 *   setValue: (nextVal: string, nextOpts?: { placeholder?: string, disabled?: boolean, emptyText?: string }) => void,
 *   getMode: () => 'preview' | 'source',
 *   setMode: (nextMode: 'preview' | 'source') => void,
 * }}
 */
export function createMdDocToggle(opts = {}) {
  let value = typeof opts.value === 'string' ? opts.value : '';
  let mode = 'preview';
  let emptyText = opts.emptyText || '暂无内容';
  let placeholder = opts.placeholder || '';
  let disabled = opts.disabled === true;

  const hideToolbar = opts.hideToolbar === true;
  const unclipped = opts.unclipped === true;

  const root = document.createElement('div');
  root.className = unclipped ? 'md-doc-box md-doc-box--unclipped' : 'md-doc-box';
  root.dataset.mdMode = 'preview';

  const toolbar = document.createElement('div');
  toolbar.className = 'md-doc-toolbar';

  const modeHint = document.createElement('span');
  modeHint.className = 'md-doc-mode-hint';
  modeHint.textContent = 'Markdown 预览';

  const toggleBtn = document.createElement('button');
  toggleBtn.type = 'button';
  toggleBtn.className = 'md-doc-toggle-btn';
  toggleBtn.dataset.mdToggle = '1';
  toggleBtn.setAttribute('aria-pressed', 'false');

  const iconSlot = document.createElement('span');
  iconSlot.className = 'md-doc-toggle-icon';
  setHtmlTree(iconSlot, CODE_ICON_SVG);

  const labelSlot = document.createElement('span');
  labelSlot.className = 'md-doc-toggle-label';
  labelSlot.textContent = '源码';

  toggleBtn.append(iconSlot, labelSlot);
  toggleBtn.title = '切换为源码编辑';
  toggleBtn.setAttribute('aria-label', '切换为源码编辑');

  toolbar.append(modeHint, toggleBtn);

  const previewWrap = document.createElement('div');
  previewWrap.className = 'md-doc-preview-wrap';

  const preview = document.createElement('div');
  preview.className = 'canvas-md-viewer md-doc-viewer';
  previewWrap.appendChild(preview);

  const sourceWrap = document.createElement('div');
  sourceWrap.className = 'md-doc-source-wrap';
  sourceWrap.hidden = true;

  const textarea = document.createElement('textarea');
  textarea.className = ['md-doc-textarea', opts.textareaClass || ''].filter(Boolean).join(' ');
  textarea.rows = typeof opts.rows === 'number' ? opts.rows : 8;
  textarea.value = value;
  textarea.placeholder = placeholder;
  textarea.disabled = disabled;
  if (opts.ariaLabel) textarea.setAttribute('aria-label', opts.ariaLabel);
  sourceWrap.appendChild(textarea);

  if (hideToolbar) {
    root.append(previewWrap, sourceWrap);
  } else {
    root.append(toolbar, previewWrap, sourceWrap);
  }

  const syncTextareaHeight = () => {
    if (!unclipped) return;
    textarea.style.height = 'auto';
    const next = Math.max(180, textarea.scrollHeight || 0);
    textarea.style.height = `${next}px`;
  };

  const renderPreview = () => {
    const trimmed = value.trim();
    if (!trimmed) {
      const emptyEl = document.createElement('div');
      emptyEl.className = 'md-doc-empty';
      emptyEl.textContent = disabled ? (placeholder || '加载中…') : emptyText;
      preview.replaceChildren(emptyEl);
      return;
    }
    const html = renderMarkdownWithMath(value, false);
    setHtmlTree(preview, html);
  };

  const syncToggleUi = () => {
    const isSource = mode === 'source';
    root.dataset.mdMode = mode;
    previewWrap.hidden = isSource;
    sourceWrap.hidden = !isSource;
    modeHint.textContent = isSource ? 'Markdown 源码' : 'Markdown 预览';
    setHtmlTree(iconSlot, isSource ? EYE_ICON_SVG : CODE_ICON_SVG);
    labelSlot.textContent = isSource ? '渲染' : '源码';
    toggleBtn.title = isSource ? '切换为渲染预览' : '切换为源码编辑';
    toggleBtn.setAttribute('aria-label', toggleBtn.title);
    toggleBtn.setAttribute('aria-pressed', isSource ? 'true' : 'false');
  };

  const setMode = (nextMode) => {
    const normalized = nextMode === 'source' ? 'source' : 'preview';
    if (normalized === mode) return;
    if (normalized === 'source') {
      textarea.value = value;
      mode = 'source';
      syncToggleUi();
      syncTextareaHeight();
      requestAnimationFrame(syncTextareaHeight);
      textarea.focus();
    } else {
      value = textarea.value;
      mode = 'preview';
      renderPreview();
      syncToggleUi();
    }
    if (typeof opts.onModeChange === 'function') opts.onModeChange(mode);
  };

  toggleBtn.addEventListener('click', () => {
    setMode(mode === 'preview' ? 'source' : 'preview');
  });

  textarea.addEventListener('input', () => {
    value = textarea.value;
    syncTextareaHeight();
    if (typeof opts.onInput === 'function') opts.onInput(value);
  });

  const setValue = (nextVal, nextOpts = {}) => {
    value = typeof nextVal === 'string' ? nextVal : '';
    if (typeof nextOpts.placeholder === 'string') {
      placeholder = nextOpts.placeholder;
      textarea.placeholder = placeholder;
    }
    if (typeof nextOpts.emptyText === 'string') {
      emptyText = nextOpts.emptyText;
    }
    if (typeof nextOpts.disabled === 'boolean') {
      disabled = nextOpts.disabled;
      textarea.disabled = disabled;
    }
    textarea.value = value;
    syncTextareaHeight();
    if (mode === 'preview') {
      renderPreview();
    }
  };

  const getValue = () => (mode === 'source' ? textarea.value : value);

  renderPreview();
  syncToggleUi();

  return {
    root,
    textarea,
    preview,
    toggleBtn,
    getValue,
    setValue,
    getMode: () => mode,
    setMode,
  };
}
