// ── Shared Tag Input Component ─────────────────────────────────────────────
// Standard multi-tag input used by the Secrets panel (create & edit) and other
// multi-value tag/list fields:
//   - Enter / comma / semicolon / blur commits pending text into a tag chip
//   - Paste splits on comma, Chinese comma, semicolon, whitespace, or newline
//   - Backspace on empty input removes the last chip; chip × removes that chip
//   - Deduplicates and trims/normalizes via caller-provided `normalize`
//   - Autocomplete dropdown from existing tags with ArrowUp/Down/Enter/Escape
//   - Full ARIA combobox/listbox + button labels; zero innerHTML assignments.

/** @typedef {{
 *   tags?: string[],
 *   suggestions?: string[] | (() => string[]),
 *   normalize?: (raw: string) => string,
 *   maxTags?: number,
 *   placeholder?: string,
 *   ariaLabel?: string,
 *   removeLabel?: (tag: string) => string,
 *   emptySuggestText?: string,
 *   inputId?: string,
 *   inputDataset?: Record<string, string>,
 *   chipPrefix?: string,
 *   onChange?: (tags: string[]) => void,
 * }} TagInputOptions */

/** @typedef {{
 *   el: HTMLDivElement,
 *   input: HTMLInputElement,
 *   getTags: (opts?: { includePending?: boolean }) => string[],
 *   setTags: (next: string[]) => void,
 *   addTags: (raw: string | string[]) => number,
 *   removeTag: (tagOrIndex: string | number) => boolean,
 *   commitPending: () => number,
 *   closeSuggestions: () => void,
 *   isSuggestOpen: () => boolean,
 *   focus: () => void,
 *   destroy: () => void,
 * }} TagInputController */

/** @type {WeakMap<Element, TagInputController>} */
const INSTANCES = new WeakMap();

let nextUid = 0;

/** Split a raw string on standard tag delimiters (comma, Chinese comma,
 *  semicolon, Chinese semicolon, whitespace, newlines).
 *  @param {string} raw
 *  @returns {string[]} */
export function splitTagText(raw) {
  return String(raw || '').split(/[,，;；\s]+/).filter(Boolean);
}

/** Look up the TagInputController attached to a wrapper `.nf-tag-input` or
 *  its inner `.nf-tag-input-field` input element.
 *  @param {Element | null | undefined} node
 *  @returns {TagInputController | null} */
export function getTagInput(node) {
  if (!node) return null;
  const direct = INSTANCES.get(node);
  if (direct) return direct;
  const host = node.closest('.nf-tag-input');
  return host ? (INSTANCES.get(host) || null) : null;
}

/** Create a standard tag input widget.
 *  @param {TagInputOptions} [opts]
 *  @returns {TagInputController} */
export function createTagInput(opts = {}) {
  const uid = ++nextUid;
  const listboxId = `nf-tag-suggest-${uid}`;
  const normalize = typeof opts.normalize === 'function'
    ? opts.normalize
    : (/** @param {string} s */ (s) => s.trim());
  const maxTags = typeof opts.maxTags === 'number' && opts.maxTags > 0 ? opts.maxTags : 16;
  const chipPrefix = typeof opts.chipPrefix === 'string' ? opts.chipPrefix : '#';
  const removeLabel = typeof opts.removeLabel === 'function'
    ? opts.removeLabel
    : (/** @param {string} tag */ (tag) => `Remove tag ${tag}`);

  /** @type {string[]} */
  let tags = [];
  let composing = false;
  let suggestOpen = false;
  let activeIndex = -1;
  /** @type {string[]} */
  let filteredSuggestions = [];

  const el = document.createElement('div');
  el.className = 'nf-tag-input';

  const chipsWrap = document.createElement('div');
  chipsWrap.className = 'nf-tag-input-chips';
  chipsWrap.setAttribute('role', 'list');

  const input = document.createElement('input');
  input.type = 'text';
  input.className = 'nf-tag-input-field nf-field--bare';
  input.autocomplete = 'off';
  input.spellcheck = false;
  if (opts.inputId) input.id = opts.inputId;
  if (opts.placeholder) input.placeholder = opts.placeholder;
  if (opts.ariaLabel) {
    input.setAttribute('aria-label', opts.ariaLabel);
    chipsWrap.setAttribute('aria-label', opts.ariaLabel);
  }
  input.setAttribute('role', 'combobox');
  input.setAttribute('aria-autocomplete', 'list');
  input.setAttribute('aria-expanded', 'false');
  input.setAttribute('aria-controls', listboxId);

  if (opts.inputDataset) {
    for (const [k, v] of Object.entries(opts.inputDataset)) {
      input.dataset[k] = v;
    }
  }

  const listbox = document.createElement('ul');
  listbox.id = listboxId;
  listbox.className = 'nf-tag-suggest';
  listbox.setAttribute('role', 'listbox');
  listbox.hidden = true;

  const liveRegion = document.createElement('span');
  liveRegion.className = 'nf-tag-input-live';
  liveRegion.setAttribute('aria-live', 'polite');
  liveRegion.setAttribute('aria-atomic', 'true');

  chipsWrap.appendChild(input);
  el.appendChild(chipsWrap);
  el.appendChild(listbox);
  el.appendChild(liveRegion);

  /** @returns {string[]} */
  function readAllSuggestions() {
    const src = typeof opts.suggestions === 'function' ? opts.suggestions() : opts.suggestions;
    if (!Array.isArray(src)) return [];
    /** @type {string[]} */
    const out = [];
    for (const item of src) {
      if (typeof item !== 'string') continue;
      const n = normalize(item);
      if (n && !out.includes(n)) out.push(n);
    }
    return out;
  }

  function syncPlaceholder() {
    if (!opts.placeholder) return;
    input.placeholder = tags.length === 0 ? opts.placeholder : '';
  }

  function renderChips() {
    // Keep the input as the last child of chipsWrap.
    while (chipsWrap.firstChild && chipsWrap.firstChild !== input) {
      chipsWrap.removeChild(chipsWrap.firstChild);
    }
    for (let i = 0; i < tags.length; i++) {
      const tag = tags[i];
      const chip = document.createElement('span');
      chip.className = 'nf-tag-chip';
      chip.setAttribute('role', 'listitem');
      chip.dataset.tagValue = tag;

      const label = document.createElement('span');
      label.className = 'nf-tag-chip-text';
      label.textContent = `${chipPrefix}${tag}`;

      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'nf-tag-chip-remove';
      btn.dataset.tagRemove = String(i);
      btn.setAttribute('aria-label', removeLabel(tag));
      btn.textContent = '×';

      chip.appendChild(label);
      chip.appendChild(btn);
      chipsWrap.insertBefore(chip, input);
    }
    syncPlaceholder();
  }

  /** @param {string} msg */
  function announce(msg) {
    liveRegion.textContent = msg;
  }

  function notifyChange() {
    if (typeof opts.onChange === 'function') {
      opts.onChange([...tags]);
    }
  }

  /** @param {string | string[]} raw @returns {number} */
  function addTags(raw) {
    const tokens = Array.isArray(raw) ? raw : splitTagText(raw);
    let added = 0;
    /** @type {string[]} */
    const addedList = [];
    for (const tok of tokens) {
      if (tags.length >= maxTags) break;
      const t = normalize(tok);
      if (!t || tags.includes(t)) continue;
      tags.push(t);
      added++;
      addedList.push(t);
    }
    if (added > 0) {
      renderChips();
      announce(addedList.join(', '));
      notifyChange();
    }
    return added;
  }

  /** @param {string | number} tagOrIndex @returns {boolean} */
  function removeTag(tagOrIndex) {
    const idx = typeof tagOrIndex === 'number'
      ? tagOrIndex
      : tags.indexOf(normalize(tagOrIndex));
    if (idx < 0 || idx >= tags.length) return false;
    const [removed] = tags.splice(idx, 1);
    renderChips();
    announce(removed);
    notifyChange();
    return true;
  }

  /** @param {string[]} next */
  function setTags(next) {
    /** @type {string[]} */
    const cleaned = [];
    for (const raw of Array.isArray(next) ? next : []) {
      if (cleaned.length >= maxTags) break;
      const t = normalize(raw);
      if (t && !cleaned.includes(t)) cleaned.push(t);
    }
    tags = cleaned;
    renderChips();
  }

  /** @returns {number} */
  function commitPending() {
    const raw = input.value;
    if (!raw || !raw.trim()) {
      input.value = '';
      return 0;
    }
    const added = addTags(raw);
    input.value = '';
    return added;
  }

  /** @param {{ includePending?: boolean }} [readOpts] @returns {string[]} */
  function getTags(readOpts) {
    if (!readOpts?.includePending || !input.value.trim()) return [...tags];
    const pending = splitTagText(input.value).map(normalize).filter(Boolean);
    /** @type {string[]} */
    const merged = [...tags];
    for (const p of pending) {
      if (merged.length >= maxTags) break;
      if (!merged.includes(p)) merged.push(p);
    }
    return merged;
  }

  function positionSuggest() {
    if (!suggestOpen) return;
    const rect = el.getBoundingClientRect();
    const spaceBelow = window.innerHeight - rect.bottom;
    const spaceAbove = rect.top;
    if (spaceBelow < 170 && spaceAbove > spaceBelow) {
      el.setAttribute('data-drop-up', '1');
    } else {
      el.removeAttribute('data-drop-up');
    }
  }

  function renderSuggestions() {
    while (listbox.firstChild) listbox.removeChild(listbox.firstChild);
    if (!suggestOpen || filteredSuggestions.length === 0) {
      listbox.hidden = true;
      input.setAttribute('aria-expanded', 'false');
      input.removeAttribute('aria-activedescendant');
      el.removeAttribute('data-suggest-open');
      return;
    }
    for (let i = 0; i < filteredSuggestions.length; i++) {
      const tag = filteredSuggestions[i];
      const li = document.createElement('li');
      li.id = `${listboxId}-opt-${i}`;
      li.className = 'nf-tag-suggest-item';
      li.setAttribute('role', 'option');
      li.dataset.suggestIdx = String(i);
      li.dataset.suggestTag = tag;
      li.setAttribute('aria-selected', i === activeIndex ? 'true' : 'false');
      if (i === activeIndex) li.setAttribute('data-active', '');
      li.textContent = `${chipPrefix}${tag}`;
      listbox.appendChild(li);
    }
    listbox.hidden = false;
    input.setAttribute('aria-expanded', 'true');
    el.setAttribute('data-suggest-open', '1');
    if (activeIndex >= 0 && activeIndex < filteredSuggestions.length) {
      const activeId = `${listboxId}-opt-${activeIndex}`;
      input.setAttribute('aria-activedescendant', activeId);
      const activeEl = listbox.children[activeIndex];
      if (activeEl instanceof HTMLElement) {
        activeEl.scrollIntoView({ block: 'nearest' });
      }
    } else {
      input.removeAttribute('aria-activedescendant');
    }
    positionSuggest();
  }

  /** @param {boolean} [forceOpen] */
  function updateSuggestions(forceOpen = false) {
    if (tags.length >= maxTags) {
      closeSuggestions();
      return;
    }
    const q = normalize(input.value);
    const all = readAllSuggestions().filter((t) => !tags.includes(t));
    if (!q) {
      filteredSuggestions = all.slice(0, 12);
    } else {
      const prefix = all.filter((t) => t.startsWith(q));
      const sub = all.filter((t) => !t.startsWith(q) && t.includes(q));
      filteredSuggestions = [...prefix, ...sub].slice(0, 12);
    }
    if (filteredSuggestions.length === 0) {
      closeSuggestions();
      return;
    }
    if (forceOpen || q.length > 0 || suggestOpen) {
      suggestOpen = true;
      if (activeIndex >= filteredSuggestions.length) activeIndex = 0;
      renderSuggestions();
    }
  }

  function closeSuggestions() {
    suggestOpen = false;
    activeIndex = -1;
    filteredSuggestions = [];
    renderSuggestions();
  }

  /** @param {number} idx */
  function pickSuggestion(idx) {
    if (idx < 0 || idx >= filteredSuggestions.length) return;
    const picked = filteredSuggestions[idx];
    addTags([picked]);
    input.value = '';
    activeIndex = -1;
    updateSuggestions(false);
    closeSuggestions();
    input.focus();
  }

  // ── Event handlers ───────────────────────────────────────────────────────
  /** @param {CompositionEvent} _ev */
  function onCompositionStart(_ev) { composing = true; }
  /** @param {CompositionEvent} _ev */
  function onCompositionEnd(_ev) {
    composing = false;
    updateSuggestions(false);
  }

  function onInput() {
    if (composing) return;
    const raw = input.value;
    // Commit immediately when user types a delimiter (comma, Chinese comma, semicolon, newline).
    if (/[,，;；\n]/.test(raw)) {
      const parts = raw.split(/[,，;；\n]+/);
      const endedWithDelim = /[,，;；\n]\s*$/.test(raw);
      const toCommit = endedWithDelim ? parts : parts.slice(0, -1);
      const rest = endedWithDelim ? '' : (parts[parts.length - 1] || '');
      addTags(toCommit);
      input.value = rest;
    }
    activeIndex = -1;
    updateSuggestions(true);
  }

  /** @param {KeyboardEvent} ev */
  function onKeydown(ev) {
    if (composing || ev.isComposing || ev.keyCode === 229) return;
    if (ev.key === 'ArrowDown') {
      if (!suggestOpen) {
        updateSuggestions(true);
      }
      if (suggestOpen && filteredSuggestions.length > 0) {
        ev.preventDefault();
        activeIndex = (activeIndex + 1) % filteredSuggestions.length;
        renderSuggestions();
      }
      return;
    }
    if (ev.key === 'ArrowUp') {
      if (suggestOpen && filteredSuggestions.length > 0) {
        ev.preventDefault();
        activeIndex = activeIndex <= 0 ? filteredSuggestions.length - 1 : activeIndex - 1;
        renderSuggestions();
      }
      return;
    }
    if (ev.key === 'Escape') {
      if (suggestOpen) {
        ev.preventDefault();
        ev.stopPropagation();
        closeSuggestions();
      }
      return;
    }
    if (ev.key === 'Enter') {
      if (suggestOpen && activeIndex >= 0 && activeIndex < filteredSuggestions.length) {
        ev.preventDefault();
        ev.stopPropagation();
        pickSuggestion(activeIndex);
        return;
      }
      if (input.value.trim()) {
        ev.preventDefault();
        ev.stopPropagation();
        commitPending();
        closeSuggestions();
        return;
      }
      // Empty input & no active suggestion: let Enter bubble to the host form.
      return;
    }
    if (ev.key === ',' || ev.key === '，' || ev.key === ';' || ev.key === '；') {
      if (input.value.trim()) {
        ev.preventDefault();
        commitPending();
        closeSuggestions();
      } else {
        ev.preventDefault();
      }
      return;
    }
    if (ev.key === 'Backspace' && input.value === '' && tags.length > 0) {
      ev.preventDefault();
      removeTag(tags.length - 1);
      updateSuggestions(false);
    }
  }

  /** @param {ClipboardEvent} ev */
  function onPaste(ev) {
    const text = ev.clipboardData ? ev.clipboardData.getData('text/plain') : '';
    if (!text) return;
    if (/[,，;；\r\n\s]/.test(text)) {
      ev.preventDefault();
      const combined = input.value ? `${input.value} ${text}` : text;
      addTags(combined);
      input.value = '';
      closeSuggestions();
    }
  }

  function onFocus() {
    updateSuggestions(true);
  }

  /** @param {FocusEvent} ev */
  function onBlur(ev) {
    const rel = ev.relatedTarget instanceof Node ? ev.relatedTarget : null;
    if (rel && el.contains(rel)) return;
    commitPending();
    closeSuggestions();
  }

  /** @param {MouseEvent} ev */
  function onContainerClick(ev) {
    const target = ev.target instanceof Element ? ev.target : null;
    if (!target) return;
    const rm = target.closest('[data-tag-remove]');
    if (rm instanceof HTMLElement) {
      ev.stopPropagation();
      const idx = Number(rm.dataset.tagRemove);
      if (Number.isInteger(idx)) removeTag(idx);
      input.focus();
      return;
    }
    if (target.closest('.nf-tag-suggest')) return;
    input.focus();
  }

  /** @param {PointerEvent} ev */
  function onListboxPointerDown(ev) {
    const target = ev.target instanceof Element ? ev.target : null;
    const item = target ? target.closest('[data-suggest-idx]') : null;
    if (item instanceof HTMLElement) {
      // Prevent input blur before selection completes.
      ev.preventDefault();
      ev.stopPropagation();
      const idx = Number(item.dataset.suggestIdx);
      if (Number.isInteger(idx)) pickSuggestion(idx);
    }
  }

  input.addEventListener('compositionstart', onCompositionStart);
  input.addEventListener('compositionend', onCompositionEnd);
  input.addEventListener('input', onInput);
  input.addEventListener('keydown', onKeydown);
  input.addEventListener('paste', onPaste);
  input.addEventListener('focus', onFocus);
  input.addEventListener('blur', onBlur);
  el.addEventListener('click', onContainerClick);
  listbox.addEventListener('pointerdown', onListboxPointerDown);

  if (Array.isArray(opts.tags) && opts.tags.length > 0) {
    setTags(opts.tags);
  } else {
    renderChips();
  }

  /** @type {TagInputController} */
  const ctrl = {
    el,
    input,
    getTags,
    setTags,
    addTags,
    removeTag,
    commitPending,
    closeSuggestions,
    isSuggestOpen: () => suggestOpen,
    focus: () => input.focus(),
    destroy: () => {
      input.removeEventListener('compositionstart', onCompositionStart);
      input.removeEventListener('compositionend', onCompositionEnd);
      input.removeEventListener('input', onInput);
      input.removeEventListener('keydown', onKeydown);
      input.removeEventListener('paste', onPaste);
      input.removeEventListener('focus', onFocus);
      input.removeEventListener('blur', onBlur);
      el.removeEventListener('click', onContainerClick);
      listbox.removeEventListener('pointerdown', onListboxPointerDown);
      INSTANCES.delete(el);
      INSTANCES.delete(input);
    },
  };

  INSTANCES.set(el, ctrl);
  INSTANCES.set(input, ctrl);
  return ctrl;
}
