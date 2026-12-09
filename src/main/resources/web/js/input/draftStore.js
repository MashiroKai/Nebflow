/**
 * Unified per-session / per-conversation input draft store.
 *
 * Pure leaf module (zero app-state imports) so any input surface (`input.js`,
 * `sidebar.js`, `messages.js`, `botMode.js`) can read, write, clear, and
 * subscribe to draft changes without circular dependencies.
 *
 * Key convention aligns 1:1 with `convItemKey`:
 * - Bot / Temp / Main sessions: `sess:<sessionId>`
 * - Friend DM / Group / Device conversations: `conv:<conversationId>`
 * - Pending friend DM (no conversationId yet): `conv:__pending__<userId>`
 */

import { toPreviewPlainText } from '../chat/previewPlainText.js';

const DEFAULT_STORAGE_KEY = 'nebflow.perSessionDrafts.v1';

/** @type {Map<string, string>} */
const drafts = new Map();

/** @type {Set<(key: string, text: string) => void>} */
const listeners = new Set();

let storageKey = DEFAULT_STORAGE_KEY;
let hydrated = false;

function readStorage() {
  try {
    if (typeof localStorage === 'undefined') return {};
    const raw = localStorage.getItem(storageKey);
    if (!raw) return {};
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch {
    return {};
  }
}

function writeStorage() {
  try {
    if (typeof localStorage === 'undefined') return;
    if (drafts.size === 0) {
      localStorage.removeItem(storageKey);
      return;
    }
    const obj = Object.create(null);
    for (const [k, v] of drafts.entries()) {
      obj[k] = v;
    }
    localStorage.setItem(storageKey, JSON.stringify(obj));
  } catch {
    // Quota or private-mode storage errors are non-fatal; memory map still works.
  }
}

function ensureHydrated() {
  if (hydrated) return;
  hydrated = true;
  const stored = readStorage();
  for (const [k, v] of Object.entries(stored)) {
    if (k && typeof v === 'string' && v.trim() !== '') {
      drafts.set(k, v);
    }
  }
}

function notify(key, text) {
  for (const fn of [...listeners]) {
    try {
      fn(key, text);
    } catch {
      // Isolate subscriber errors.
    }
  }
}

export function draftKeyForSession(sessionId) {
  return sessionId ? `sess:${String(sessionId)}` : '';
}

export function draftKeyForConv(conversationId) {
  return conversationId ? `conv:${String(conversationId)}` : '';
}

/**
 * Format raw draft text into a single-line preview for conversation lists.
 * Collapses newlines into spaces and trims leading/trailing whitespace.
 */
export function formatDraftPreview(text) {
  return toPreviewPlainText(text);
}

/**
 * Get the raw draft text for a key, or '' if none exists.
 */
export function getDraft(key) {
  if (!key) return '';
  ensureHydrated();
  return drafts.get(key) || '';
}

/**
 * Whether a key currently has a non-blank draft.
 */
export function hasDraft(key) {
  return getDraft(key).trim() !== '';
}

/**
 * Set or clear a draft. Whitespace-only (`trim() === ''`) is treated as empty
 * and removes the key from both memory and localStorage.
 */
export function setDraft(key, text) {
  if (!key) return;
  ensureHydrated();
  const str = typeof text === 'string' ? text : '';
  const isEmpty = str.trim() === '';
  const prev = drafts.get(key) || '';

  if (isEmpty) {
    if (!drafts.has(key)) return;
    drafts.delete(key);
    writeStorage();
    notify(key, '');
    return;
  }

  if (prev === str) return;
  drafts.set(key, str);
  writeStorage();
  notify(key, str);
}

/**
 * Explicitly clear a draft for a key.
 */
export function clearDraft(key) {
  setDraft(key, '');
}

/**
 * Subscribe to draft changes: `fn(key, text)` where `text` is '' when cleared.
 * Returns an unsubscribe function.
 */
export function subscribeDrafts(fn) {
  if (typeof fn !== 'function') return () => {};
  listeners.add(fn);
  return () => listeners.delete(fn);
}

/**
 * Switch storage key (e.g. for account isolation or testing) and re-hydrate.
 */
export function reloadDraftStore(nextStorageKey) {
  if (nextStorageKey) storageKey = nextStorageKey;
  drafts.clear();
  hydrated = false;
  ensureHydrated();
}
