// swReg.js — 控制台温访问秒开注册器（console-load-perf 批 2026-10-21）。
//
// 注册 /sw.js（scope=/）。注册这个动作被刻意推到 window load 之后：SW 安装
// 线程与缓存填充不挤占首开关键路径（温访问收益在下一次导航兑现）。
//
// 降级与逃生门（任何一条不满足 = 页面行为与无 SW 时代逐字节一致）：
//  · 引擎未重启（/sw.js 路由未上，404）⇒ register 被拒 ⇒ 静默空转零影响——
//    本文件可以先行合入，激活完全等重启窗；
//  · localStorage `<lower>_sw`='0' ⇒ 反向注销现存注册并跳过；
//  · 硬刷新（Cmd/Ctrl+Shift+R）浏览器原生绕过 SW；URL 带 ?nfsw=0 同效；
//  · 本函数任何异常都被吞掉——注册面永远不能影响主功能。
//
// 陈旧防护链与缓存面 allowlist 见 sw.js 文件头。

import { syncAssetConfigToSw } from './localAssetReuse.js';
import state from './state.js';
import { hasActiveUploads } from './attachUpload.js';
import { showToast } from './modal.js';
import { t } from './i18n.js';
import { hasUnsavedEdits } from './canvas.js';
import { onDeviceSwitch } from './deviceScope.js';

onDeviceSwitch(() => {
  try {
    if (typeof navigator !== 'undefined' && navigator.serviceWorker && navigator.serviceWorker.controller) {
      navigator.serviceWorker.controller.postMessage({ type: 'CLEAR_DEVICE_CACHES' });
    }
  } catch { /* ignore */ }
});

let messageListenerBound = false;
let lastHandledIndexHash = '';
/** 「已为该 hash 升过一次」台账的有效窗（跨 reload）。 */
const SW_UPGRADE_LEDGER_MS = 60000;

/** 阻塞判据的测试缝（与 takeoverModal._officialSiteTestHooks 同族）：单测在无
 *  canvas 模型的环境里驱动「画布有未保存编辑」这一条件，替身只在本对象上注入，
 *  生产零注入 = 真 canvas 面谓词（hasUnsavedEdits）。 */
export const _swRegTestHooks = {
  /** @type {null | (() => boolean)} */
  hasUnsavedEdits: null,
};

/**
 * 检查当前是否存在会因自动刷新而丢失/中断的活跃任务：
 *   1. 输入框有未发送文字
 *   2. 有流式回复在跑
 *   3. 画布有未保存内容
 *   4. 有审批卡未答
 *   5. 有后台上传在进行
 * @returns {string[]} 命中的阻塞项标识列表；为空表示页面空闲可自动刷新。
 */
export function getIndexUpdateBlockers() {
  /** @type {string[]} */
  const blockers = [];
  if (typeof document !== 'undefined') {
    if (document.documentElement && document.documentElement.classList && document.documentElement.classList.contains('nf-boot-gate')) {
      blockers.push('boot-in-progress');
    }
    const inputEl = /** @type {HTMLInputElement|HTMLTextAreaElement|null} */ (document.getElementById('msg-input'));
    if (inputEl && typeof inputEl.value === 'string' && inputEl.value.trim().length > 0) {
      blockers.push('unsent-input');
    }
    if ((_swRegTestHooks.hasUnsavedEdits || hasUnsavedEdits)()) {
      blockers.push('unsaved-canvas');
    }
    if (document.querySelector('.option-box:not(.resolved)')) {
      blockers.push('pending-approval');
    }
    if (document.querySelector('.ask-att-uploading, [data-upload-state="uploading"]')) {
      blockers.push('uploading');
    }
  }
  if ((state.busySessionIds && state.busySessionIds.size > 0) || (state.activeDelegates && state.activeDelegates > 0)) {
    blockers.push('streaming-reply');
  }
  if (!blockers.includes('uploading') && hasActiveUploads()) {
    blockers.push('uploading');
  }
  return blockers;
}

/**
 * 处理 Service Worker 发来的消息（如 INDEX_UPDATED）。
 * 空闲时自动刷新换新；存在任一阻塞条件时一律不许自动刷新，仅弹提示。
 * @param {any} data
 * @param {{ getBlockers?: () => string[], reload?: () => void, notify?: (msg: string) => void }} [deps]
 * @returns {'ignored'|'notified'|'reloaded'}
 */
export function handleSwMessage(data, deps = {}) {
  if (!data || data.type !== 'INDEX_UPDATED') return 'ignored';
  const hash = typeof data.hash === 'string' ? data.hash : '';
  if (hash && hash === lastHandledIndexHash) return 'ignored';
  // 同一版本**跨 reload 也只升一次**（预览空白修复批 2026-12-05「刷新必须可解释」）：
  // 修前去重只在**本页内存**（`lastHandledIndexHash` 随 reload 清零），若 INDEX_UPDATED
  // 在同一个 hash 上被重复投递（SW 更新竞态 / 多标签同 hash 各推一次），页面会
  // reload→新页再收同 hash→再 reload —— 作者 21:51 口径「控制台一直在跳和刷新」。
  // 现在把「已为该 hash 升过一次」记进 sessionStorage（跨 reload 存活，60s 过期，
  // 与 sessionGate 的冷却同域）：同一 hash 只兑现一次刷新。
  const LEDGER = 'stand_sw_index_upgraded';
  if (hash) {
    try {
      const at = Number(sessionStorage.getItem(LEDGER + ':' + hash)) || 0;
      if (at && Date.now() - at < SW_UPGRADE_LEDGER_MS) { lastHandledIndexHash = hash; return 'ignored'; }
      sessionStorage.setItem(LEDGER + ':' + hash, String(Date.now()));
    } catch (e) { /* 无存储域：退回本页去重（与修前一致） */ }
  }
  if (hash) lastHandledIndexHash = hash;

  const blockers = (deps.getBlockers || getIndexUpdateBlockers)();
  if (blockers.length > 0) {
    const notify = deps.notify || ((msg) => showToast(msg, 'info'));
    notify(t('sw.indexUpdatedPending'));
    return 'notified';
  }
  const reload = deps.reload || (() => location.reload());
  reload();
  return 'reloaded';
}

export function resetIndexUpdateStateForTest() {
  lastHandledIndexHash = '';
}

export function initServiceWorker() {
  try {
    if (!('serviceWorker' in navigator)) return;
    if (location.protocol !== 'http:' && location.protocol !== 'https:') return;
    const lower = (/** @type {Window & { __BRAND__?: { lowerName?: string } }} */ (window).__BRAND__?.lowerName) || 'stand';
    const flagKey = lower + '_sw';
    if (localStorage.getItem(flagKey) === '0') {
      navigator.serviceWorker.getRegistration().then((reg) => reg && reg.unregister()).catch(() => {});
      return;
    }
    if (!messageListenerBound && typeof navigator.serviceWorker.addEventListener === 'function') {
      messageListenerBound = true;
      navigator.serviceWorker.addEventListener('message', (event) => {
        handleSwMessage(event && event.data);
      });
    }
    const kick = () => {
      navigator.serviceWorker.register('/sw.js', { scope: '/', updateViaCache: 'none' })
        .then((reg) => {
          // 假死座位批（2026-12-03）旧缓存自愈：登记完成立刻查一次更新——浏览器对
          // SW 脚本的 HTTP 缓存最长可达 24h，等自然更新太慢；页面每次加载都主动
          // `update()` 一拍，新版本 SW 下载后走浏览器原生 install → waiting，
          // controllerchange/INDEX_UPDATED 面接管后续（旧缓存页不依赖用户清缓存）。
          try { reg.update().catch(() => {}); } catch (_) { /* 老浏览器无 update */ }
          return navigator.serviceWorker.ready;
        })
        .then(() => syncAssetConfigToSw())
        .catch(() => {
          /* /sw.js 未上线（引擎未重启）或注册被拒：静默空转 */
        });
    };
    if (document.readyState === 'complete') kick();
    else addEventListener('load', kick, { once: true });
  } catch {
    /* 注册面任何意外都不能影响主功能 */
  }
}
