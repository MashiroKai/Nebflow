// deviceTier.js — 设备分级隐藏策略单源（P2：本机 / 远程已授权 / 远程轻量 / 手机）。
//
// 分级口径：
//   - mobile            : 视口 <= 768px（文件浏览器整个不出现，重型入口隐藏）
//   - local             : 127.0.0.1 / localhost / [::1]（完整功能 + 聊天记录检索入口）
//   - remote-with-stand : 远程来源且 LNA 已授权 granted（完整功能 + 聊天记录检索入口）
//   - remote-lite       : 远程来源且未授权（默认按未装 Stand 处理：文件浏览器默认折叠可展开，隐藏聊天记录检索）

import { isLocalOriginHost, queryLocalNetworkPermissionState } from './localAssetReuse.js';

const MOBILE_MQ = '(max-width: 768px)';
const TIER_CLASSES = ['nf-tier-local', 'nf-tier-remote-stand', 'nf-tier-remote-lite', 'nf-tier-mobile'];

/** @type {'local'|'remote-with-stand'|'remote-lite'|'mobile'} */
let currentTier = 'local';
/** @type {string} */
let currentLnaState = 'unknown';
let manualExplorerExpanded = false;
let initialized = false;

function isMobileViewport() {
  if (typeof window === 'undefined' || !window.matchMedia) return false;
  return window.matchMedia(MOBILE_MQ).matches;
}

function computeTier() {
  if (isMobileViewport()) return 'mobile';
  if (isLocalOriginHost()) return 'local';
  return currentLnaState === 'granted' ? 'remote-with-stand' : 'remote-lite';
}

export function getDeviceTier() {
  return currentTier;
}

/**
 * 聊天记录检索入口显隐口径：
 * - 本机来源（127.0.0.1 / localhost）显示；
 * - 经中继打开的远程来源（含手机）默认按「未装 Stand」处理不显示，
 *   除非浏览器里早已授权 local-network-access（granted），不引入任何权限弹窗。
 */
export function canUseChatSearch() {
  if (isLocalOriginHost()) return true;
  return currentLnaState === 'granted';
}

export function isExplorerExpandedManually() {
  return manualExplorerExpanded;
}

export function expandExplorerManually() {
  manualExplorerExpanded = true;
  applyDeviceTierDom();
}

function ensureRemoteExplorerBanner() {
  const panel = document.getElementById('panel-sessions');
  const explorer = document.getElementById('explorer-section');
  if (!panel || !explorer) return null;
  let card = document.getElementById('nf-remote-explorer-card');
  if (!card) {
    card = document.createElement('div');
    card.id = 'nf-remote-explorer-card';
    card.className = 'nf-remote-explorer-card';
    card.innerHTML = `
      <div class="nf-remote-explorer-text">当前为远程轻量模式，本机文件浏览已收起</div>
      <button type="button" class="nf-remote-explorer-expand-btn" id="nf-remote-explorer-expand-btn">展开完整功能</button>
    `;
    panel.insertBefore(card, explorer);
    card.querySelector('#nf-remote-explorer-expand-btn')?.addEventListener('click', () => {
      expandExplorerManually();
    });
  }
  return card;
}

export function applyDeviceTierDom() {
  if (typeof document === 'undefined') return;
  currentTier = computeTier();
  const root = document.documentElement;
  root.classList.remove(...TIER_CLASSES);
  const clsMap = {
    local: 'nf-tier-local',
    'remote-with-stand': 'nf-tier-remote-stand',
    'remote-lite': 'nf-tier-remote-lite',
    mobile: 'nf-tier-mobile',
  };
  root.classList.add(clsMap[currentTier]);
  root.dataset.deviceTier = currentTier;

  const searchAllowed = canUseChatSearch();
  root.classList.toggle('nf-hide-chat-search', !searchAllowed);
  root.classList.toggle('nf-explorer-expanded', manualExplorerExpanded);

  const searchBtn = document.getElementById('search-btn');
  if (searchBtn) {
    searchBtn.hidden = !searchAllowed;
  }

  const banner = ensureRemoteExplorerBanner();
  if (banner) {
    banner.hidden = !(currentTier === 'remote-lite' && !manualExplorerExpanded);
  }

  // @ts-ignore — 运行态只读快照
  window.__DEVICE_TIER__ = {
    tier: currentTier,
    canUseChatSearch: searchAllowed,
    lnaState: currentLnaState,
    manualExplorerExpanded,
  };

  window.dispatchEvent(new CustomEvent('nf:device-tier-changed', {
    detail: { tier: currentTier, canUseChatSearch: searchAllowed },
  }));
}

async function syncLnaPermissionState() {
  if (isLocalOriginHost()) {
    currentLnaState = 'local-origin';
    applyDeviceTierDom();
    return;
  }
  currentLnaState = await queryLocalNetworkPermissionState();
  applyDeviceTierDom();
  try {
    if (navigator.permissions && navigator.permissions.query) {
      // @ts-ignore
      const status = await navigator.permissions.query({ name: 'local-network-access' });
      if (status && typeof status.addEventListener === 'function') {
        status.addEventListener('change', () => {
          currentLnaState = status.state || 'unsupported';
          applyDeviceTierDom();
        });
      }
    }
  } catch {
    /* ignore */
  }
}

export function initDeviceTier() {
  if (initialized) return;
  initialized = true;
  applyDeviceTierDom();
  if (typeof window !== 'undefined' && window.matchMedia) {
    const mq = window.matchMedia(MOBILE_MQ);
    const onMqChange = () => applyDeviceTierDom();
    if (mq.addEventListener) mq.addEventListener('change', onMqChange);
    else if (mq.addListener) mq.addListener(onMqChange);
  }
  void syncLnaPermissionState();
}
