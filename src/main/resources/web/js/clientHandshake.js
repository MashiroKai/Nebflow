// clientHandshake.js — 客户端版本握手 + 一次性「建议升级」提示（去主机化设计稿
// §6.1「兼容 + 提示升级」，作者 2026-12-05 17:36 裁定逐字「加版本握手，能提示升级」）。
//
// 结构：判定面在 clientVersionGate.js（纯函数，node 单测）；本文件只做三件副作用事
// ——读本页被 serve 时注入的版本、发一次握手请求、把判定结果落成一条可关的顶栏通知。
//
// 四条边界（对应验收③「协议红线」）：
//  1. **不硬拦**：握手失败/超时/载荷形状不对/老引擎没有该键 ⇒ 全部静默返回，
//     零 throw、零重试、零门禁。它不在任何业务链路上（boot 后独立腿）。
//  2. **不挡操作**：提示落在现役 #notification-banner（顶部通知条，逐条可关、
//     不遮内容、不弹全屏卡）——不新造第二套横幅体系，也不加新 CSS。
//  3. **一次性**：用户关掉后把「服务端最低版本」记进设备本地
//     （clientVersionGate.DISMISSED_KEY），同一档不再出现；升级完成后客户端版本
//     ≥ min，判定本就为 false ⇒ 也不再出现。
//  4. **版本号单一真源**：本文件一行版本串都不写，只读 `window.__NF_CLIENT_VERSION__`
//     ——该值由引擎在 serve index.html 时从 `VERSION` 注入（见
//     `StaticRoutes.clientVersionScriptTag`）。

import { addNotification } from './notificationBanner.js';
import { t } from './i18n.js';
import { setDeviceScopeId } from './branding.js';
import { DISMISSED_KEY, evaluateUpgradeHint } from './clientVersionGate.js';
import { setActiveDeviceId } from './deviceScope.js';

/** 与引擎 `ClientVersionHandshake.HeaderName` 同一字面量（协议面）。 */
const VERSION_HEADER = 'X-Nf-Client-Version';
const TIMEOUT_MS = 8000;

/** 本页被 serve 时注入的客户端包版本（老引擎不注入 ⇒ 空串）。 */
export function clientVersion() {
  const v = /** @type {any} */ (window).__NF_CLIENT_VERSION__;
  return typeof v === 'string' ? v.trim() : '';
}

function dismissedTier() {
  try {
    return localStorage.getItem(DISMISSED_KEY) || '';
  } catch (_) {
    return ''; // 隐私模式 / 被禁 ⇒ 无档位（提示会再出现一次，宁可多一次也不报错）
  }
}

function rememberTier(tier) {
  try {
    localStorage.setItem(DISMISSED_KEY, tier);
  } catch (_) {
    /* 存不进就算了：本次会话内 addNotification 的去重已足够，不因此报错 */
  }
}

/**
 * 发一次握手（`GET /api/health` + 版本头），拿到服务端读数后按判定面决定是否提示。
 * 缺本端版本（老引擎未注入）⇒ 不发请求（无版本可报，发了也只能静默）。
 * @returns {Promise<{show: boolean, min: string, reported: string}|null>}
 */
export async function handshake() {
  const own = clientVersion();
  if (!own) return null;
  /** @type {any} */
  let payload = null;
  try {
    const res = await fetch('/api/health', {
      headers: { [VERSION_HEADER]: own },
      cache: 'no-store',
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
    if (res.ok) {
      payload = await res.json();
      if (payload && typeof payload.deviceId === 'string') setDeviceScopeId(payload.deviceId);
      if (payload && typeof payload.deviceId === 'string' && payload.deviceId.trim()) {
        setActiveDeviceId(payload.deviceId);
      }
    }
  } catch (_) {
    return null; // 断网/超时/老引擎 404 ⇒ 静默（老服务端不认识该头也不报错）
  }
  const verdict = evaluateUpgradeHint(payload, own, dismissedTier());
  if (!verdict.show) return verdict;
  addNotification(
    'client',
    t('clientVersion.upgradeNotice', { client: verdict.reported || own, min: verdict.min }),
    { onDismiss: () => rememberTier(verdict.min) }
  );
  return verdict;
}

/**
 * boot 腿：卡片窗/嵌入式 frame 不跑（内容卡面没有顶栏通知位，跑了也无处显示）。
 * 全部失败静默——这条腿永远不许把 boot 拽红。
 */
export function initClientVersionHandshake() {
  try {
    const doc = document.documentElement;
    if (doc && (doc.dataset.nfEmbedded === '1' || doc.classList.contains('card-window-boot'))) return;
  } catch (_) {
    /* 无 DOM 的测试环境：照常尝试（handshake 自身已静默） */
  }
  handshake().catch(() => {});
}
