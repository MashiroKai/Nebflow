// chat/sessionHistoryCache.js — Per-session frontend history cache (LRU + compact localStorage snapshot)
// Eliminates blank/spinner reloads when switching back to already-visited sessions.

import { deviceScopedKey } from '../deviceScope.js';

const MEMORY_LRU_CAP = 32;
const MAX_CACHED_MESSAGES = 200;
const STORAGE_KEY = 'nfSessionHistCacheV1';
const STORAGE_LRU_CAP = 10;
const STORAGE_ENTRY_MAX_CHARS = 48 * 1024;
const STORAGE_TAIL_MESSAGES = 50;

/** @type {Map<string, {
 *   sessionId: string,
 *   messages: any[],
 *   total: number,
 *   offset: number,
 *   hasMore: boolean,
 *   pageFingerprint: any,
 *   scrollTop: number | null,
 *   atBottom: boolean,
 *   updatedAt: number,
 * }>} */
const memoryCache = new Map();

/** @type {Map<string, { scrollTop: number, atBottom: boolean }>} */
const scrollMemory = new Map();

function touchLru(sessionId, entry) {
  memoryCache.delete(sessionId);
  memoryCache.set(sessionId, entry);
  while (memoryCache.size > MEMORY_LRU_CAP) {
    const oldestKey = memoryCache.keys().next().value;
    if (oldestKey === undefined) break;
    memoryCache.delete(oldestKey);
  }
}

function readStorageStore() {
  try {
    const raw = localStorage.getItem(deviceScopedKey(STORAGE_KEY));
    if (raw) {
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === 'object' && parsed.entries && Array.isArray(parsed.order)) {
        return parsed;
      }
    }
  } catch { /* ignore corrupt storage */ }
  return { entries: {}, order: [] };
}

function writeStorageStore(store) {
  try {
    localStorage.setItem(deviceScopedKey(STORAGE_KEY), JSON.stringify(store));
  } catch {
    // Quota exceeded — trim oldest entries and retry once
    try {
      while (store.order.length > 2) {
        const drop = store.order.shift();
        if (drop) delete store.entries[drop];
      }
      localStorage.setItem(deviceScopedKey(STORAGE_KEY), JSON.stringify(store));
    } catch { /* give up silently */ }
  }
}

function persistCompactSnapshot(sessionId, entry) {
  if (!sessionId || !entry || !Array.isArray(entry.messages)) return;
  try {
    const tail = entry.messages.length > STORAGE_TAIL_MESSAGES
      ? entry.messages.slice(-STORAGE_TAIL_MESSAGES)
      : entry.messages;
    const tailOffset = entry.offset + (entry.messages.length - tail.length);
    const compact = {
      sessionId,
      messages: tail,
      total: entry.total,
      offset: tailOffset,
      hasMore: tailOffset > 0 || entry.hasMore,
      pageFingerprint: entry.pageFingerprint || null,
      updatedAt: entry.updatedAt,
    };
    const serialized = JSON.stringify(compact);
    if (serialized.length > STORAGE_ENTRY_MAX_CHARS) return;

    const store = readStorageStore();
    const idx = store.order.indexOf(sessionId);
    if (idx >= 0) store.order.splice(idx, 1);
    store.order.push(sessionId);
    store.entries[sessionId] = compact;
    while (store.order.length > STORAGE_LRU_CAP) {
      const evict = store.order.shift();
      if (evict) delete store.entries[evict];
    }
    writeStorageStore(store);
  } catch { /* ignore */ }
}

/**
 * Get cached history page for `sessionId` (memory LRU first, then localStorage snapshot).
 * @param {string} sessionId
 */
export function getCachedSessionHistory(sessionId) {
  if (!sessionId) return null;
  const mem = memoryCache.get(sessionId);
  if (mem) {
    touchLru(sessionId, mem);
    const savedScroll = scrollMemory.get(sessionId);
    if (savedScroll) {
      mem.scrollTop = savedScroll.scrollTop;
      mem.atBottom = savedScroll.atBottom;
    }
    return mem;
  }
  const store = readStorageStore();
  const snap = store.entries[sessionId];
  if (snap && Array.isArray(snap.messages)) {
    const savedScroll = scrollMemory.get(sessionId);
    const hydrated = {
      sessionId,
      messages: snap.messages,
      total: snap.total || snap.messages.length,
      offset: snap.offset || 0,
      hasMore: !!snap.hasMore,
      pageFingerprint: snap.pageFingerprint || null,
      scrollTop: savedScroll ? savedScroll.scrollTop : null,
      atBottom: savedScroll ? savedScroll.atBottom : true,
      updatedAt: snap.updatedAt || Date.now(),
    };
    touchLru(sessionId, hydrated);
    return hydrated;
  }
  return null;
}

/**
 * Store an initial/latest `historyPage` frame in the per-session cache.
 * @param {string} sessionId
 * @param {{ messages?: any[], total?: number, offset?: number, hasMore?: boolean, pageFingerprint?: any }} page
 */
export function setCachedSessionHistory(sessionId, page) {
  if (!sessionId || !page || !Array.isArray(page.messages)) return;
  const prev = memoryCache.get(sessionId);
  const savedScroll = scrollMemory.get(sessionId);
  const msgs = page.messages.length > MAX_CACHED_MESSAGES
    ? page.messages.slice(-MAX_CACHED_MESSAGES)
    : page.messages.slice();
  const trimmedHead = page.messages.length - msgs.length;
  const offset = (page.offset || 0) + trimmedHead;
  const entry = {
    sessionId,
    messages: msgs,
    total: page.total ?? msgs.length,
    offset,
    hasMore: offset > 0 || !!page.hasMore,
    pageFingerprint: page.pageFingerprint ?? prev?.pageFingerprint ?? null,
    scrollTop: savedScroll ? savedScroll.scrollTop : (prev ? prev.scrollTop : null),
    atBottom: savedScroll ? savedScroll.atBottom : (prev ? prev.atBottom : true),
    updatedAt: Date.now(),
  };
  touchLru(sessionId, entry);
  persistCompactSnapshot(sessionId, entry);
}

/**
 * Prepend older paginated messages to an already-cached session entry.
 * @param {string} sessionId
 * @param {any[]} olderMessages
 * @param {number} newOffset
 * @param {boolean} newHasMore
 */
export function prependCachedSessionHistory(sessionId, olderMessages, newOffset, newHasMore) {
  if (!sessionId || !Array.isArray(olderMessages) || !olderMessages.length) return;
  const entry = memoryCache.get(sessionId);
  if (!entry) return;
  const combined = [...olderMessages, ...entry.messages];
  if (combined.length > MAX_CACHED_MESSAGES) {
    entry.messages = combined.slice(-MAX_CACHED_MESSAGES);
    // Keep offset aligned with the oldest retained message
    entry.offset = (newOffset || 0) + (combined.length - entry.messages.length);
    entry.hasMore = entry.offset > 0 || !!newHasMore;
  } else {
    entry.messages = combined;
    entry.offset = newOffset;
    entry.hasMore = !!newHasMore;
  }
  entry.updatedAt = Date.now();
  touchLru(sessionId, entry);
}

/**
 * Save scroll position before leaving `sessionId`.
 * @param {string} sessionId
 * @param {HTMLElement | null | undefined} chatEl
 */
export function saveSessionScrollState(sessionId, chatEl) {
  if (!sessionId || !chatEl) return;
  // Don't overwrite scroll state if the chat container only has a loader / is empty
  if (!chatEl.children.length || (chatEl.children.length === 1 && chatEl.firstElementChild?.classList.contains('history-loader'))) {
    return;
  }
  const distFromBottom = chatEl.scrollHeight - chatEl.scrollTop - chatEl.clientHeight;
  const stateObj = {
    scrollTop: chatEl.scrollTop,
    atBottom: distFromBottom <= 48,
  };
  scrollMemory.set(sessionId, stateObj);
  const entry = memoryCache.get(sessionId);
  if (entry) {
    entry.scrollTop = stateObj.scrollTop;
    entry.atBottom = stateObj.atBottom;
  }
}

/**
 * Remove a session from cache (e.g. on deleteSession).
 * @param {string} sessionId
 */
export function evictSessionHistoryCache(sessionId) {
  if (!sessionId) return;
  memoryCache.delete(sessionId);
  scrollMemory.delete(sessionId);
  const store = readStorageStore();
  if (store.entries[sessionId]) {
    delete store.entries[sessionId];
    store.order = store.order.filter((id) => id !== sessionId);
    writeStorageStore(store);
  }
}

export function clearSessionHistoryCache() {
  memoryCache.clear();
  scrollMemory.clear();
  try { localStorage.removeItem(deviceScopedKey(STORAGE_KEY)); } catch { /* ignore */ }
}
