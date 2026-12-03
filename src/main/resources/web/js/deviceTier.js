// deviceTier.js — 设备分级隐藏策略单源（P2：本机 / 远程已授权 / 远程轻量 / 手机）。
//
// 分级口径（2026-12-02 流量压缩后开放聊天检索入口）：
//   - mobile            : 视口 <= 768px（重数据功能按钮与入口一律不显示，但保留聊天记录检索入口）
//   - local             : 127.0.0.1 / localhost / [::1]（完整功能 + 聊天记录检索入口）
//   - remote-with-stand : 远程来源且 LNA 已授权 granted（完整功能 + 聊天记录检索入口）
//   - remote-lite       : 远程来源且未授权（重数据功能在侧边栏/面板/快捷键一律不显示按钮、不留任何入口，但保留聊天记录检索入口）

import { isLocalOriginHost, queryLocalNetworkPermissionState } from './localAssetReuse.js';
import { EVENTS, emit } from './events.js';

const MOBILE_MQ = '(max-width: 768px)';
const TIER_CLASSES = ['nf-tier-local', 'nf-tier-remote-stand', 'nf-tier-remote-lite', 'nf-tier-mobile'];
export const HIDDEN_FEATURE_BUTTON_IDS = ['files-btn', 'projects-btn', 'agents-btn', 'usage-btn'];
const HIDDEN_PANEL_IDS = ['explorer-section', 'panel-sessions'];
const SIDEBAR_CONTROL_IDS = ['sidebar', 'sidebar-toggle'];
const SEARCH_BUTTON_ID = 'search-btn';

/** @type {'local'|'remote-with-stand'|'remote-lite'|'mobile'} */
let currentTier = 'local';
/** @type {string} */
let currentLnaState = 'unknown';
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
 * 检索已改为服务端分页 + 摘要截断 + gzip 压缩 + 按需拉取全文，流量可控，
 * 本机、手机与远程访问均开放聊天检索入口。
 */
export function canUseChatSearch() {
  return true;
}

function setElementHidden(el, hide) {
  if (!el) return;
  el.hidden = hide;
  if (typeof el.setAttribute === 'function' && typeof el.removeAttribute === 'function') {
    if (hide) el.setAttribute('aria-hidden', 'true');
    else el.removeAttribute('aria-hidden');
  }
}

export function applyDeviceTierDom() {
  if (typeof document === 'undefined') return;
  currentTier = computeTier();
  const root = document.documentElement;
  root.classList.remove(...TIER_CLASSES, 'nf-explorer-expanded');
  const clsMap = {
    local: 'nf-tier-local',
    'remote-with-stand': 'nf-tier-remote-stand',
    'remote-lite': 'nf-tier-remote-lite',
    mobile: 'nf-tier-mobile',
  };
  root.classList.add(clsMap[currentTier]);
  root.dataset.deviceTier = currentTier;

  const hideHeavyFeatures = currentTier === 'remote-lite' || currentTier === 'mobile';
  for (const id of HIDDEN_FEATURE_BUTTON_IDS) {
    setElementHidden(document.getElementById(id), hideHeavyFeatures);
  }
  for (const id of HIDDEN_PANEL_IDS) {
    setElementHidden(document.getElementById(id), hideHeavyFeatures);
  }

  // remote-lite 桌面端：左侧文件/会话栏内容全隐后整栏不渲染，对话区占满；
  // mobile 本来就没有这一栏（由 mobileLayer.css 隐藏），不受影响；回到完整档位时恢复。
  const hideSidebarInRemoteLite = currentTier === 'remote-lite';
  for (const id of SIDEBAR_CONTROL_IDS) {
    setElementHidden(document.getElementById(id), hideSidebarInRemoteLite);
  }

  // 若当前激活面板是被隐藏的文件面板（#panel-sessions），切回消息面板避免空侧栏
  if (hideHeavyFeatures) {
    const filesPanel = document.getElementById('panel-sessions');
    const filesBtn = document.getElementById('files-btn');
    if (filesPanel && filesPanel.classList?.contains('active')) {
      filesPanel.classList.remove('active');
      filesBtn?.classList?.remove('active');
      filesBtn?.setAttribute?.('aria-pressed', 'false');
      const msgPanel = document.getElementById('panel-messages');
      const msgBtn = document.getElementById('messages-btn');
      if (msgPanel) msgPanel.classList?.add('active');
      if (msgBtn) {
        msgBtn.classList?.add('active');
        msgBtn.setAttribute?.('aria-pressed', 'true');
      }
    }
  }

  const searchAllowed = canUseChatSearch();
  root.classList.toggle('nf-hide-chat-search', !searchAllowed);

  const searchBtn = document.getElementById(SEARCH_BUTTON_ID);
  setElementHidden(searchBtn, !searchAllowed);
  if (typeof document.querySelectorAll === 'function') {
    document.querySelectorAll('[data-chrome="search"]').forEach((el) => {
      setElementHidden(el, !searchAllowed);
    });
  }

  // @ts-ignore — 运行态只读快照
  window.__DEVICE_TIER__ = {
    tier: currentTier,
    canUseChatSearch: searchAllowed,
    lnaState: currentLnaState,
    hideHeavyFeatures,
  };

  emit(window, EVENTS.NF_DEVICE_TIER_CHANGED, {
    tier: currentTier,
    canUseChatSearch: searchAllowed,
  });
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
