// branding.js - Storage key namespacing and rename-day migration.
//
// Every client-side persistence key (localStorage keys and the token
// cookie) is namespaced by brand.lowerName: key('token') is "nebflow_token"
// today and becomes "neblink_token" after a rename. The gateway-injected
// window.__BRAND__ decides the namespace, so a rename is a server-side
// change only - except that existing users already hold data under the old
// namespace. This module migrates that data at startup.
//
// Import-order contract: main.js imports this module FIRST. Migration runs
// as a top-level side effect during module evaluation, before state.js and
// i18n.js read localStorage in their own module scope.
//
// The legacy spellings below are intentionally hardcoded literals: they are
// the compatibility layer itself, not branding, and must never be derived
// from the current brand.

import { brand } from './brand.js';

/**
 * Namespaced storage key for the current brand.
 * @param {string} suffix e.g. 'token', 'sessions', 'tasks_'
 * @returns {string} e.g. 'nebflow_token'
 */
export function key(suffix) {
  return `${brand.lowerName}_${suffix}`;
}

// --- Device-scoped storage namespace (cross-device console isolation) ---

let currentDeviceId = '';
const deviceScopeListeners = new Set();
const LEGACY_CANVAS_BARE_KEYS = [
  'nebflow_canvas_tabs',
  'neblink_canvas_tabs',
  'stand_canvas_tabs',
  'nebflow_canvas_favorites_v1',
  'neblink_canvas_favorites_v1',
  'stand_canvas_favorites_v1',
  'nebflow_canvas_seat_draft',
  'neblink_canvas_seat_draft',
  'stand_canvas_seat_draft',
];
let legacyCanvasCleaned = false;

function cleanupLegacyCanvasBareKeys() {
  if (legacyCanvasCleaned) return;
  legacyCanvasCleaned = true;
  try {
    for (const k of LEGACY_CANVAS_BARE_KEYS) localStorage.removeItem(k);
  } catch { /* storage unavailable */ }
}

/** Current authoritative console deviceId (empty string = not yet known). */
export function getDeviceScopeId() {
  return currentDeviceId;
}

/**
 * Set the authoritative deviceId for the currently connected console engine.
 * Returns true when the deviceId actually changed.
 */
export function setDeviceScopeId(id) {
  const next = typeof id === 'string' ? id.trim() : '';
  if (!next) return false;
  cleanupLegacyCanvasBareKeys();
  if (next === currentDeviceId) return false;
  const prev = currentDeviceId;
  currentDeviceId = next;
  for (const fn of [...deviceScopeListeners]) {
    try { fn(next, prev); } catch { /* listener error must not break boot */ }
  }
  return true;
}

/** Subscribe to authoritative deviceId updates: fn(nextDeviceId, prevDeviceId). */
export function onDeviceScopeChange(fn) {
  if (typeof fn !== 'function') return () => {};
  deviceScopeListeners.add(fn);
  return () => deviceScopeListeners.delete(fn);
}

/**
 * Device-scoped storage key: `<brand>_<suffix>::<deviceId>`.
 * Returns `''` when deviceId is unknown so callers never read/write bare keys.
 */
export function deviceKey(suffix, devId = currentDeviceId) {
  const id = typeof devId === 'string' ? devId.trim() : '';
  return id ? `${key(suffix)}::${id}` : '';
}

/**
 * Device-scoped key prefix: `<prefix><deviceId>:`.
 * Returns `''` when deviceId is unknown.
 */
export function deviceScopePrefix(prefix, devId = currentDeviceId) {
  const id = typeof devId === 'string' ? devId.trim() : '';
  return id ? `${prefix}${id}:` : '';
}

// --- Legacy namespace (the compatibility layer) ---

const LEGACY_PREFIX = 'nebflow_';

// Legacy keys whose spelling does not follow `nebflow_<suffix>`. Values map
// suffix -> literal. Normalized on every boot (not only on rename day) so
// these pre-standardization spellings disappear immediately.
//
// ⑨-6（作者 2026-09-12 预授权令）：好友域三个裸键（好友信任标记 / 已看请求 /
// 拉黑镜像）此前无视命名空间纪律直接写死在 messages.js / contacts.js 里 ——
// 迁到 `key()` 命名空间（`nebflow_fm_trusted` 等），存量值经本表**启动即迁移**
// （migrateKey 是「新键已有数据则不动」的幂等拷贝，数据不丢；裸键字面自此只
// 存在于这一张兼容表里）。
const LEGACY_IRREGULAR = {
  task_collapsed: 'nebflow-task-collapsed',
  time_format: 'nebflow:timeFormat',
  fm_trusted: 'fm_trusted',
  fm_seen_requests: 'fm_seen_requests',
  fm_blocked: 'fm_blocked',
};

/**
 * Copy oldKey to newKey and remove oldKey. No-op when newKey already has
 * data (newer data always wins) or oldKey is absent.
 * @param {string} oldKey
 * @param {string} newKey
 */
function migrateKey(oldKey, newKey) {
  if (oldKey === newKey) return;
  try {
    if (localStorage.getItem(newKey) !== null) return;
    const v = localStorage.getItem(oldKey);
    if (v === null) return;
    localStorage.setItem(newKey, v);
    localStorage.removeItem(oldKey);
  } catch { /* storage unavailable - never break boot */ }
}

// 1. Cross-brand migration: every key under the legacy prefix moves to the
//    current namespace. Prefix enumeration covers the nebflow_tasks_* family
//    and any forgotten key automatically. No-op when the brand is unchanged.
if (`${brand.lowerName}_` !== LEGACY_PREFIX) {
  try {
    const oldKeys = [];
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (k && k.startsWith(LEGACY_PREFIX)) oldKeys.push(k);
    }
    for (const k of oldKeys) {
      migrateKey(k, `${brand.lowerName}_${k.slice(LEGACY_PREFIX.length)}`);
    }
  } catch { /* storage unavailable - never break boot */ }
}

// 2. Irregular-spelling normalization: runs on every boot, even without a
//    rename, so 'nebflow-task-collapsed' / 'nebflow:timeFormat' are
//    rewritten into the standard scheme immediately.
for (const [suffix, literal] of Object.entries(LEGACY_IRREGULAR)) {
  migrateKey(literal, key(suffix));
}

// (Stage D: the old rename-day token-cookie copy lives only in the B' purge
// — ws.js purgeLongLivedCopies removes every legacy spelling from the jar.)
