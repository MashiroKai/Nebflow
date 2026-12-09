// deviceScope.js — 跨设备切换控制台全量数据隔离命名空间与切换总线（leaf 模块，零环依赖）。
//
// 同源（如 https://link.mystand.space）下切换设备时，浏览器共享同一份
// localStorage / sessionStorage / IndexedDB / HTTP 缓存。本模块提供：
//   1. 按 deviceId 分区的存储键生成（deviceScopedKey / deviceScopedRawKey）；
//   2. 跨设备切换检测（setActiveDeviceId）：当新连接的 deviceId !== lastActiveDeviceId
//      时触发全部订阅者（清空上一设备内存残留 + 重绘头像/会话/草稿/面板状态）；
//   3. URL 设备指纹附加（appendDeviceQuery）：为头像与身份探针附加 ?d=<deviceId>。

import { key, getDeviceScopeId, setDeviceScopeId } from './branding.js';

const TAB_DEVICE_KEY = key('tab_device_id');

function readInitialDeviceId() {
  let hasTicketWithoutDevice = false;
  try {
    if (typeof window !== 'undefined' && window.location && window.location.search) {
      const sp = new URLSearchParams(window.location.search);
      const q = (sp.get('device') || sp.get('deviceId') || sp.get('d') || '').trim();
      if (q) return q;
      if (sp.has('ticket')) hasTicketWithoutDevice = true;
    }
  } catch { /* ignore */ }
  try {
    if (typeof sessionStorage !== 'undefined') {
      if (hasTicketWithoutDevice) {
        sessionStorage.removeItem(TAB_DEVICE_KEY);
      } else {
        const tabId = (sessionStorage.getItem(TAB_DEVICE_KEY) || '').trim();
        if (tabId) return tabId;
      }
    }
  } catch { /* ignore */ }
  try {
    if (typeof window !== 'undefined') {
      const injected = /** @type {any} */ (window).__NF_DEVICE_ID__;
      if (typeof injected === 'string' && injected.trim()) return injected.trim();
    }
  } catch { /* ignore */ }
  return '';
}

function syncTabDeviceUrl(deviceId) {
  const clean = typeof deviceId === 'string' ? deviceId.trim() : '';
  if (!clean) return;
  try {
    if (typeof window === 'undefined' || !window.location || !window.history || typeof window.history.replaceState !== 'function') return;
    if (window.location.protocol !== 'http:' && window.location.protocol !== 'https:') return;
    const url = new URL(window.location.href);
    if (url.searchParams.get('device') === clean) return;
    url.searchParams.set('device', clean);
    window.history.replaceState(window.history.state, '', url.pathname + url.search + url.hash);
  } catch { /* ignore */ }
}

let activeDeviceId = readInitialDeviceId();
try {
  if (activeDeviceId) {
    if (typeof sessionStorage !== 'undefined') sessionStorage.setItem(TAB_DEVICE_KEY, activeDeviceId);
    setDeviceScopeId(activeDeviceId);
    syncTabDeviceUrl(activeDeviceId);
  }
} catch { /* ignore */ }

/** @type {Set<(newId: string, prevId: string) => void>} */
const switchListeners = new Set();

export function getActiveDeviceId() {
  return activeDeviceId;
}

/**
 * 更新当前标签页活跃设备 ID；若与本标签页上一活跃设备不同，触发全量设备切换清理。
 * 标签页身份锁在 sessionStorage + URL `?device=`，绝不被同源其他标签页的 localStorage 覆盖。
 * @param {string} nextId
 * @returns {boolean} 是否发生了设备切换
 */
export function setActiveDeviceId(nextId) {
  const clean = typeof nextId === 'string' ? nextId.trim() : '';
  if (!clean) return false;
  const prev = activeDeviceId;
  if (clean === prev) {
    try {
      if (typeof sessionStorage !== 'undefined' && sessionStorage.getItem(TAB_DEVICE_KEY) !== clean) {
        sessionStorage.setItem(TAB_DEVICE_KEY, clean);
      }
      setDeviceScopeId(clean);
      syncTabDeviceUrl(clean);
    } catch { /* ignore */ }
    return false;
  }
  activeDeviceId = clean;
  try {
    if (typeof sessionStorage !== 'undefined') sessionStorage.setItem(TAB_DEVICE_KEY, clean);
  } catch { /* ignore */ }
  setDeviceScopeId(clean);
  syncTabDeviceUrl(clean);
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
 * 为接口 URL 附加设备查询参数 `?d=<deviceId>&device=<deviceId>`（及可选版本指纹 `v=<sha>`）。
 * 保留 `d=` 兼容既有头像缓存/单测，同时附带 `device=` 供 link-server 显式路由。
 * @param {string} url
 * @param {{ v?: string, deviceId?: string }} [opts]
 */
export function appendDeviceQuery(url, opts = {}) {
  const dev = (typeof opts.deviceId === 'string' ? opts.deviceId : activeDeviceId).trim();
  const ver = typeof opts.v === 'string' ? opts.v.trim() : '';
  const hashIdx = url.indexOf('#');
  const base = hashIdx === -1 ? url : url.slice(0, hashIdx);
  const hash = hashIdx === -1 ? '' : url.slice(hashIdx);
  const params = [];
  if (dev) {
    if (!/[?&]d=/.test(base)) params.push(`d=${encodeURIComponent(dev)}`);
    if (!/[?&](?:device|deviceId)=/.test(base)) params.push(`device=${encodeURIComponent(dev)}`);
  }
  if (ver && !/[?&]v=/.test(base)) params.push(`v=${encodeURIComponent(ver)}`);
  if (!params.length) return url;
  const sep = base.includes('?') ? '&' : '?';
  return `${base}${sep}${params.join('&')}${hash}`;
}

/**
 * 为同源路由 URL（WS / 文件 / 上传 / 头像 / 媒体）附加 `?device=<deviceId>`。
 * 若 URL 非同源或已显式携带 `device=` / `deviceId=` 则原样返回。
 * @param {string} url
 * @param {string} [deviceId]
 */
export function appendDeviceRouteQuery(url, deviceId = activeDeviceId) {
  if (typeof url !== 'string' || !url) return url;
  const clean = (typeof deviceId === 'string' ? deviceId : activeDeviceId).trim();
  if (!clean) return url;
  if (/^(?:data|blob|mailto|tel):/i.test(url)) return url;
  try {
    if (typeof window !== 'undefined' && window.location && window.location.origin && window.location.origin !== 'null') {
      const parsed = new URL(url, window.location.href);
      if (parsed.origin !== window.location.origin) return url;
    }
  } catch { /* ignore relative edge cases */ }
  const hashIdx = url.indexOf('#');
  const base = hashIdx === -1 ? url : url.slice(0, hashIdx);
  const hash = hashIdx === -1 ? '' : url.slice(hashIdx);
  if (/[?&](?:device|deviceId)=/.test(base)) return url;
  const sep = base.includes('?') ? '&' : '?';
  return `${base}${sep}device=${encodeURIComponent(clean)}${hash}`;
}

const ROUTE_QUERY_PATH_RE = /^\/(?:api\/(?:nf-file|uploads|bots|avatars|neblink\/avatar|agents)|uploads\/)/;

let fetchInterceptorInstalled = false;

/**
 * 安装同源 fetch 设备路由拦截器（幂等）：
 * 自动为所有同源请求附加 `X-Neblink-Device-Id: <activeDeviceId>` 请求头，
 * 并为文件/上传/头像等资源路径附带 `?device=<activeDeviceId>`，彻底摆脱共享 Cookie 串扰。
 */
export function installDeviceFetchInterceptor() {
  if (fetchInterceptorInstalled) return;
  if (typeof window === 'undefined' || typeof window.fetch !== 'function') return;
  fetchInterceptorInstalled = true;
  const rawFetch = window.fetch.bind(window);
  window.fetch = function deviceRoutedFetch(input, init) {
    const dev = activeDeviceId || getDeviceScopeId();
    if (!dev) return rawFetch(input, init);
    let rawUrl = '';
    try {
      rawUrl = typeof input === 'string'
        ? input
        : input instanceof URL
          ? input.href
          : input && typeof input.url === 'string'
            ? input.url
            : '';
    } catch { /* ignore */ }
    if (!rawUrl) return rawFetch(input, init);
    let parsed;
    try {
      parsed = new URL(rawUrl, window.location.origin);
    } catch {
      return rawFetch(input, init);
    }
    if (parsed.origin !== window.location.origin) {
      return rawFetch(input, init);
    }
    let nextUrl = rawUrl;
    if (ROUTE_QUERY_PATH_RE.test(parsed.pathname) && !parsed.searchParams.has('device') && !parsed.searchParams.has('deviceId')) {
      nextUrl = appendDeviceRouteQuery(rawUrl, dev);
    }
    if (typeof Request !== 'undefined' && input instanceof Request) {
      const headers = new Headers(input.headers);
      if (init && init.headers) {
        new Headers(init.headers).forEach((v, k) => headers.set(k, v));
      }
      if (!headers.has('X-Neblink-Device-Id')) {
        headers.set('X-Neblink-Device-Id', dev);
      }
      const nextInit = init ? { ...init, headers } : { headers };
      const req = nextUrl !== rawUrl ? new Request(nextUrl, input) : input;
      return rawFetch(req, nextInit);
    }
    const headers = new Headers(init && init.headers ? init.headers : undefined);
    if (!headers.has('X-Neblink-Device-Id')) {
      headers.set('X-Neblink-Device-Id', dev);
    }
    const nextInit = init ? { ...init, headers } : { headers };
    const nextInput = input instanceof URL && nextUrl !== rawUrl ? new URL(nextUrl) : nextUrl;
    return rawFetch(nextInput, nextInit);
  };
}

installDeviceFetchInterceptor();
