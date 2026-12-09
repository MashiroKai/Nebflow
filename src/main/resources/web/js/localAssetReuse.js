// localAssetReuse.js — 应用级静态资源四级来源协调器（零弹窗硬门 + 清单同步）。
//
// 职责：
//   1. 清理历史遗留的手动端口登记键（stand_local_reuse_port）；
//   2. 拉取远端 /api/static-manifest，连同 window.__ASSET_CDN__ 同步给 sw.js；
//   3. 本机来源（127.0.0.1 / localhost）本来就是同源本地，不走回环复用；
//   4. 远程来源仅在浏览器已授权 local-network-access（state === 'granted'）且非手机视口时，
//      使用服务端下发的统一默认端口（window.__ASSET_CDN__.localPort）200ms 熔断探测本机回环；
//      未授权绝不探测、零弹窗，照常走 CDN（配置后）→ 缓存 → 隧道；
//   5. 跨版本仅对 sha256 完全一致的文件启用回环复用，严禁混版；
//   6. 30s 负缓存防摆闸（本机 Stand 未启动时零阻塞）。

import { key } from './branding.js';

const LEGACY_PORT_KEY = key('local_reuse_port');
const NEG_KEY = key('local_reuse_neg');
const PROBE_TIMEOUT_MS = 200;
const NEG_TTL_MS = 30000;

/** @typedef {{ originMode: 'local'|'remote', lnaState: string, probed: boolean, hit: boolean, port: number|null, loopbackBase: string, matchedCount: number }} LocalReuseState */

/** @type {LocalReuseState} */
let lastReuseState = {
  originMode: 'local',
  lnaState: 'unknown',
  probed: false,
  hit: false,
  port: null,
  loopbackBase: '',
  matchedCount: 0,
};

function publishReuseState(next) {
  lastReuseState = { ...lastReuseState, ...next };
  if (typeof window !== 'undefined') {
    // @ts-ignore — 运行态观测指针，供分级策略与测试读取
    window.__LOCAL_REUSE_STATE__ = { ...lastReuseState };
  }
}

export function getLocalReuseState() {
  return { ...lastReuseState };
}

/** 读到旧的 stand_local_reuse_port（及对应品牌前缀键）即清掉，不再使用。 */
export function cleanupLegacyLocalReusePort() {
  try {
    if (typeof localStorage !== 'undefined' && localStorage.getItem(LEGACY_PORT_KEY) !== null) {
      localStorage.removeItem(LEGACY_PORT_KEY);
    }
  } catch {
    /* ignore */
  }
}

cleanupLegacyLocalReusePort();

export function isLocalOriginHost(hostname = (typeof location !== 'undefined' ? location.hostname : '')) {
  return hostname === '127.0.0.1' || hostname === 'localhost' || hostname === '[::1]';
}

function isMobileViewport() {
  if (typeof window === 'undefined') return false;
  return !!(window.matchMedia && window.matchMedia('(max-width: 768px)').matches);
}

/** 从服务端注入的 window.__ASSET_CDN__.localPort 读取统一默认端口，不手填硬编码数字。 */
export function getConfiguredDefaultLocalPort() {
  try {
    // @ts-ignore
    const raw = window.__ASSET_CDN__ && window.__ASSET_CDN__.localPort;
    const n = Number(raw);
    return Number.isInteger(n) && n > 0 && n <= 65535 ? n : null;
  } catch {
    return null;
  }
}

/**
 * 零弹窗只读查询 LNA 权限状态。
 * 返回 'granted' | 'prompt' | 'denied' | 'unsupported'。
 */
export async function queryLocalNetworkPermissionState() {
  try {
    if (typeof navigator === 'undefined' || !navigator.permissions || !navigator.permissions.query) {
      return 'unsupported';
    }
    // @ts-ignore — Chromium local-network-access 权限描述符
    const st = await navigator.permissions.query({ name: 'local-network-access' });
    return (st && st.state) || 'unsupported';
  } catch {
    return 'unsupported';
  }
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

export async function probeLoopbackReuse(remoteManifest, portOverride = null) {
  const port = portOverride ?? getConfiguredDefaultLocalPort();
  if (!port) return null;
  const base = `http://127.0.0.1:${port}`;
  // @ts-ignore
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
      if (!rel.startsWith('assets/')) continue; // 仅 /assets/* 具备网关 CORS + PNA 放行头
      if (lbFiles[rel] && lbFiles[rel].sha256 && lbFiles[rel].sha256 === meta.sha256) {
        matched[rel] = meta.sha256;
      }
    }
    if (Object.keys(matched).length === 0) return null;
    return { loopbackBase: base, loopbackFiles: matched, port };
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
  cleanupLegacyLocalReusePort();
  try {
    const res = await fetch('/api/static-manifest', { cache: 'no-cache', credentials: 'same-origin' });
    if (!res.ok) return;
    const manifest = await res.json();
    // @ts-ignore
    const cdnCfg = window.__ASSET_CDN__ || { enabled: false, base: '' };
    const localOrigin = isLocalOriginHost();
    const defaultPort = getConfiguredDefaultLocalPort();

    let loopbackBase = '';
    let loopbackFiles = {};
    let probed = false;
    let hit = false;
    let lnaState = localOrigin ? 'local-origin' : await queryLocalNetworkPermissionState();

    // 本机来源（127.0.0.1 / localhost）本来就是同源本地，不走回环复用逻辑；
    // 手机视口不探测；远程来源仅 LNA 已允许（granted）且无负缓存时自动探测。
    if (!localOrigin && !isMobileViewport() && lnaState === 'granted' && !readNegCache() && defaultPort) {
      probed = true;
      const resHit = await probeLoopbackReuse(manifest, defaultPort);
      if (resHit) {
        hit = true;
        loopbackBase = resHit.loopbackBase;
        loopbackFiles = resHit.loopbackFiles;
      }
    }

    publishReuseState({
      originMode: localOrigin ? 'local' : 'remote',
      lnaState,
      probed,
      hit,
      port: defaultPort,
      loopbackBase,
      matchedCount: Object.keys(loopbackFiles).length,
    });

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
