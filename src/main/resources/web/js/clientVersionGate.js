// clientVersionGate.js — 客户端版本握手的**判定面**（纯函数：零 import、零 DOM、
// 零 fetch）。DOM/fetch 胶水在同批的 clientHandshake.js，node 单测只 import 本文件
// （与 canvasFavoritesCore.js / canvasFavorites.js 同族的「判定面与副作用面分离」）。
//
// 为什么判定在服务端而不在本文件（客户端版本握手批，作者 2026-12-05 17:36 裁定
// 「加版本握手，能提示升级」）：版本序比较只许有一份实现（引擎
// `nebflow.Version.compareVersions` + `gateway/ClientVersionHandshake.isOutdated`）。
// 前端若自己再比一遍，就是第二份序定义——两端的 SemVer 边界（预发布、缺段、
// 不可解析）迟早分叉。所以前端**只读服务端判定**：
//   · 载荷里没有 `clientCompat`（老引擎 / 老服务端）⇒ 静默；
//   · `clientCompat.upgrade !== true`（相容、或版本不可解析）⇒ 静默；
//   · 本机已读档位 == 服务端最低版本（用户已关掉这一版提示）⇒ 静默。
// 三条都不满足才 show（见 evaluateUpgradeHint）。**任何不确定都不提示**：假阳
// （把正常客户端报成老版本）比漏报更糟。

/** 服务端读数在 `/api/health` 载荷里的键（字面量单点在引擎 `ClientVersionHandshake.Key`）。 */
export const COMPAT_KEY = 'clientCompat';

/**
 * 本机「已读」档位键（设备本地 localStorage；值 = 用户关掉过的那档服务端最低版本）。
 * 键在版本换代后仍读得到：升级完成后客户端版本 ≥ min ⇒ 判定本就不 show，旧档位
 * 不会把新提示挡掉；反过来若服务端最低版本抬高到新的一档，会重新提示一次（合理：
 * 那是一次新的「可升级」事实）。
 */
export const DISMISSED_KEY = 'nf.clientUpgrade.dismissed';

/**
 * 是否应出「建议升级」提示。
 * @param {unknown} payload `/api/health` 的 JSON 载荷（可为 null / 老引擎形态）
 * @param {unknown} ownVersion 本页被 serve 时注入的 `window.__NF_CLIENT_VERSION__`
 * @param {unknown} dismissedTier 本机已读档位（null / undefined = 从未关过）
 * @returns {{show: boolean, min: string, reported: string}}
 */
export function evaluateUpgradeHint(payload, ownVersion, dismissedTier) {
  const silent = { show: false, min: '', reported: '' };
  const own = typeof ownVersion === 'string' ? ownVersion.trim() : '';
  if (!own) return silent; // 老引擎不注入版本 ⇒ 本端也不知道自己是谁 ⇒ 不提示
  const compat = payload && typeof payload === 'object' ? payload[COMPAT_KEY] : null; // eslint-disable-line
  if (!compat || typeof compat !== 'object') return silent; // 老服务端没这个键 ⇒ 静默
  if (compat.upgrade !== true) return silent; // 相容 / 版本不可解析 ⇒ 静默
  const min = typeof compat.min === 'string' ? compat.min.trim() : '';
  const reported = typeof compat.reported === 'string' ? compat.reported.trim() : own;
  if (!min) return silent; // 没有档位就没法记「已读」，宁可不出
  if (typeof dismissedTier === 'string' && dismissedTier === min) return silent;
  return { show: true, min, reported };
}
