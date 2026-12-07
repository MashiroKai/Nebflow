// deviceScope.js — 跨设备切换控制台全量数据隔离命名空间与切换总线（leaf 模块，零环依赖）。
//
// 同源（如 https://link.mystand.space）下切换设备时，浏览器共享同一份
// localStorage / sessionStorage / IndexedDB / HTTP 缓存。本模块提供：
//   1. 按 deviceId 分区的存储键生成（deviceScopedKey / deviceScopedRawKey）；
//   2. 跨设备切换检测（setActiveDeviceId）：当新连接的 deviceId !== lastActiveDeviceId
//      时触发全部订阅者（清空上一设备内存残留 + 重绘头像/会话/草稿/面板状态）；
//   3. URL 设备指纹附加（appendDeviceQuery）：为头像与身份探针附加 ?d=<deviceId>。

import { key } from './branding.js';

const LAST_DEVICE_KEY = key('last_active_device_id');

function readInitialDeviceId() {
  try {
    if (typeof window !== 'undefined') {
      const injected = /** @type {any} */ (window).__NF_DEVICE_ID__;
      if (typeof injected === 'string' && injected.trim()) return injected.trim();
      if (window.location && window.location.search) {
        const sp = new URLSearchParams(window.location.search);
        const q = (sp.get('d') || sp.get('deviceId') || '').trim();
        if (q) return q;
      }
    }
  } catch { /* ignore */ }
  try {
    const last = localStorage.getItem(LAST_DEVICE_KEY) || '';
    if (last.trim()) return last.trim();
  } catch { /* ignore */ }
  return '';
}

let activeDeviceId = readInitialDeviceId();
try {
  if (activeDeviceId) localStorage.setItem(LAST_DEVICE_KEY, activeDeviceId);
} catch { /* ignore */ }

/** @type {Set<(newId: string, prevId: string) => void>} */
const switchListeners = new Set();

export function getActiveDeviceId() {
  return activeDeviceId;
}

/**
 * 更新当前活跃设备 ID；若与上一活跃设备不同，触发全量设备切换清理。
 * @param {string} nextId
 * @returns {boolean} 是否发生了设备切换
 */
export function setActiveDeviceId(nextId) {
  const clean = typeof nextId === 'string' ? nextId.trim() : '';
  if (!clean) return false;
  let lastStored = '';
  try { lastStored = (localStorage.getItem(LAST_DEVICE_KEY) || '').trim(); } catch { /* ignore */ }
  const prev = activeDeviceId || lastStored;
  if (clean === activeDeviceId && clean === lastStored) return false;
  activeDeviceId = clean;
  try { localStorage.setItem(LAST_DEVICE_KEY, clean); } catch { /* ignore */ }
  if (prev && prev !== clean) {
    for (const fn of [...switchListeners]) {
      try { fn(clean, prev); } catch (e) { console.error('[deviceScope] switch listener failed:', e); }
    }
    try {
      if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
        window.dispatchEvent(new CustomEvent('nf-device-switched', { detail: { deviceId: clean, prevDeviceId: prev } }));
      }
    } catch { /* ignore */ }
    return true;
  }
  return false;
}

/**
 * 订阅设备切换事件（newId !== prevId 时触发）。
 * @param {(newId: string, prevId: string) => void} fn
 * @returns {() => void} 退订函数
 */
export function onDeviceSwitch(fn) {
  if (typeof fn !== 'function') return () => {};
  switchListeners.add(fn);
  return () => switchListeners.delete(fn);
}

/**
 * 生成按 deviceId 隔离的 branding 存储键：
 *   有 deviceId → `<brand>_dev_<deviceId>_<suffix>`
 *   无 deviceId → `<brand>_<suffix>`（兼容无设备上下文的单元测试）
 * @param {string} suffix
 * @param {string} [deviceId]
 */
export function deviceScopedKey(suffix, deviceId = activeDeviceId) {
  const clean = typeof deviceId === 'string' ? deviceId.trim() : '';
  return clean ? key(`dev_${clean}_${suffix}`) : key(suffix);
}

/**
 * 为非 branding 前缀的裸存储键追加设备后缀。
 * @param {string} rawKey
 * @param {string} [deviceId]
 */
export function deviceScopedRawKey(rawKey, deviceId = activeDeviceId) {
  const clean = typeof deviceId === 'string' ? deviceId.trim() : '';
  return clean ? `${rawKey}::dev:${clean}` : rawKey;
}

/**
 * 为接口 URL 附加设备查询参数 `?d=<deviceId>`（及可选版本指纹 `v=<sha>`）。
 * @param {string} url
 * @param {{ v?: string, deviceId?: string }} [opts]
 */
export function appendDeviceQuery(url, opts = {}) {
  const dev = (typeof opts.deviceId === 'string' ? opts.deviceId : activeDeviceId).trim();
  const ver = typeof opts.v === 'string' ? opts.v.trim() : '';
  const sep = url.includes('?') ? '&' : '?';
  const params = [];
  if (dev) params.push(`d=${encodeURIComponent(dev)}`);
  if (ver) params.push(`v=${encodeURIComponent(ver)}`);
  return params.length ? `${url}${sep}${params.join('&')}` : url;
}
