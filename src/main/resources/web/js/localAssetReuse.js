// localAssetReuse.js — 应用级静态资源四级来源协调器（零弹窗硬门 + 清单同步）。
//
// 职责：
//   1. 拉取远端 /api/static-manifest，连同 window.__ASSET_CDN__ 同步给 sw.js；
//   2. 零弹窗门控下（仅 LNA 已授权或用户手动登记端口，手机端绝不探测）以 200ms
//      熔断探测本机 Stand 回环 /api/nf-reach 与 /api/static-manifest；
//   3. 跨版本仅对 sha256 完全一致的文件启用回环复用，严禁混版；
//   4. 30s 负缓存防摆闸（本机 Stand 未启动时零阻塞）。

import { key } from './branding.js';

const PORT_KEY = key('local_reuse_port');
const NEG_KEY = key('local_reuse_neg');
const PROBE_TIMEOUT_MS = 200;
const NEG_TTL_MS = 30000;

export function getLocalReusePort() {
  try {
    const raw = localStorage.getItem(PORT_KEY);
    if (!raw) return '';
    const n = Number(raw);
    return Number.isInteger(n) && n > 0 && n <= 65535 ? String(n) : '';
  } catch {
    return '';
  }
}

export function setLocalReusePort(portStr) {
  try {
    const trimmed = String(portStr || '').trim();
    if (!trimmed) {
      localStorage.removeItem(PORT_KEY);
      sessionStorage.removeItem(NEG_KEY);
      return '';
    }
    const n = Number(trimmed);
    if (!Number.isInteger(n) || n <= 0 || n > 65535) return '';
    localStorage.setItem(PORT_KEY, String(n));
    sessionStorage.removeItem(NEG_KEY);
    return String(n);
  } catch {
    return '';
  }
}

function isMobileOrLocal() {
  if (typeof window === 'undefined') return true;
  if (location.hostname === '127.0.0.1' || location.hostname === 'localhost') return true;
  if (window.matchMedia && window.matchMedia('(max-width: 768px)').matches) return true;
  return false;
}

async function canProbeSilentlyWithoutPopup() {
  // 已手动登记端口 = 用户显式授权
  if (getLocalReusePort()) return true;
  // 非 HTTPS（如本地测试）不触发公网 LNA 弹窗
  if (location.protocol !== 'https:') return true;
  try {
    if (navigator.permissions && navigator.permissions.query) {
      // @ts-ignore — Chromium local-network-access 权限描述符
      const st = await navigator.permissions.query({ name: 'local-network-access' });
      return st && st.state === 'granted';
    }
  } catch {
    // 浏览器不支持该权限查询（Safari/Firefox）：保守按禁止自动探测处理，绝不弹窗
  }
  return false;
}

function readNegCache() {
  try {
    const raw = sessionStorage.getItem(NEG_KEY);
    if (!raw) return false;
    const at = Number(raw);
    return Number.isFinite(at) && Date.now() - at < NEG_TTL_MS;
  } catch {
    return false;
  }
}

function writeNegCache() {
  try {
    sessionStorage.setItem(NEG_KEY, String(Date.now()));
  } catch {}
}

export async function probeLoopbackReuse(remoteManifest, explicitPort) {
  const port = explicitPort || getLocalReusePort() || '6138';
  const base = `http://127.0.0.1:${port}`;
  const lower = (window.__BRAND__ && window.__BRAND__.lowerName) || 'stand';
  try {
    const reachRes = await fetch(`${base}/api/nf-reach`, {
      cache: 'no-store',
      mode: 'cors',
      credentials: 'omit',
      signal: AbortSignal.timeout(PROBE_TIMEOUT_MS),
    });
    if ((!reachRes.ok && reachRes.status !== 204) || reachRes.headers.get(`x-${lower}-gateway`) !== '1') {
      writeNegCache();
      return null;
    }
    const lbRes = await fetch(`${base}/api/static-manifest`, {
      cache: 'no-store',
      mode: 'cors',
      credentials: 'omit',
      signal: AbortSignal.timeout(PROBE_TIMEOUT_MS),
    });
    if (!lbRes.ok) {
      writeNegCache();
      return null;
    }
    const lbManifest = await lbRes.json();
    const lbFiles = (lbManifest && lbManifest.files) || {};
    const remoteFiles = (remoteManifest && remoteManifest.files) || {};
    /** @type {Record<string, string>} */
    const matched = {};
    for (const [rel, meta] of Object.entries(remoteFiles)) {
      if (lbFiles[rel] && lbFiles[rel].sha256 && lbFiles[rel].sha256 === meta.sha256) {
        matched[rel] = meta.sha256;
      }
    }
    return { loopbackBase: base, loopbackFiles: matched };
  } catch {
    writeNegCache();
    return null;
  }
}

function postConfigToSw(payload) {
  try {
    const sw = navigator.serviceWorker;
    if (!sw) return;
    const send = (target) => {
      if (target) target.postMessage({ type: 'SET_ASSET_CONFIG', ...payload });
    };
    send(sw.controller);
    sw.addEventListener('controllerchange', () => send(sw.controller), { once: true });
  } catch {}
}

export async function syncAssetConfigToSw() {
  try {
    const res = await fetch('/api/static-manifest', { cache: 'no-cache', credentials: 'same-origin' });
    if (!res.ok) return;
    const manifest = await res.json();
    const cdnCfg = window.__ASSET_CDN__ || { enabled: false, base: '' };
    let loopbackBase = '';
    let loopbackFiles = {};

    if (!isMobileOrLocal() && !readNegCache() && (await canProbeSilentlyWithoutPopup())) {
      const hit = await probeLoopbackReuse(manifest);
      if (hit) {
        loopbackBase = hit.loopbackBase;
        loopbackFiles = hit.loopbackFiles;
      }
    }

    postConfigToSw({
      manifest,
      cdnBase: cdnCfg.base || '',
      cdnEnabled: cdnCfg.enabled !== false,
      loopbackBase,
      loopbackFiles,
    });
  } catch {
    /* 降级：静默回落同源隧道 */
  }
}
