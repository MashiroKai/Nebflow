// officialSite.js — 官网个人主页跳转单点（登录架构落地批 A，2026-12-02）。
//
// 作者架构口径：控制台零登录/退出 UI、入口只有官网；检测到未登录一律跳官网个人
// 主页（未登录即 bug，控制台不提供任何登录/注册面）。本模块是「跳官网」的**唯一**
// 实现：
//   · `officialProfileAllowed(data)` — 隔离闸读数判据。只认**显式** `false` 的
//     `enrollIsolated`（网关 `/api/neblink/status` 加法字段，登录架构批 C 侧）：
//     旧网关 / 测试桩 / 隔离实例缺该键或为 true ⇒ 不跳 —— 版本偏斜安全，e2e 与
//     隔离开发实例不误跳产线域。
//   · `jumpOfficialProfile(data)` — 判据通过 ⇒ 单飞（同一时刻至多一次导航）+
//     `location.assign` 官网个人主页。
//   · `exitToOfficialProfile()` — 先 fetch status 再判（sessionGate C4「重座失败」
//     腿用：静默重座走不通时离开控制台，而不是停在横幅 + reload 循环里）。
//
// 测试缝：`_officialSiteTestHooks` 供 Playwright / 单测注入 `assign` 与 `fetchImpl`；
// 生产零注入 = 真 `window.location` / 真 `fetch`。
import { getProfileUrl } from './brand.js';

/** 单飞冷却：跳转后短时间内不重复 assign（多路并发触发同一未登录读数时只走一次）。 */
const JUMP_COOLDOWN_MS = 4000;

let lastJumpAt = 0;

/** 隔离闸判据：仅显式 `false`（缺键 = 旧形状 = 不跳）。 */
export function officialProfileAllowed(data) {
  return !!data && data.enrollIsolated === false;
}

export const _officialSiteTestHooks = {
  /** @type {null | ((url: string) => void)} */
  assign: null,
  /** @type {null | ((url: string) => Promise<Response>)} */
  fetchImpl: null,
};

/**
 * 未登录 → 官网个人主页（同窗导航）。判据不过 / 冷却中 ⇒ `false`（调用方自行兜底）。
 * @param {{enrollIsolated?: boolean}} data `/api/neblink/status` 读数
 * @returns {boolean} 是否发起了跳转
 */
export function jumpOfficialProfile(data) {
  if (!officialProfileAllowed(data)) return false;
  const now = Date.now();
  if (now - lastJumpAt < JUMP_COOLDOWN_MS) return false;
  lastJumpAt = now;
  const assign = _officialSiteTestHooks.assign || ((url) => window.location.assign(url));
  try { console.info('[official-site] 未登录读数 ⇒ 跳官网个人主页（控制台零登录 UI，入口只有官网）'); } catch (_) { /* 不可观测面绝不反噬跳转 */ }
  assign(getProfileUrl());
  return true;
}

/**
 * 重座失败出口（sessionGate C4）：先读 status 再判 —— 已登录 ⇒ `false`（不跳，
 * 调用方走原横幅 + reload）；未登录且判据过 ⇒ 跳官网并 `true`；status 不可达 /
 * 隔离实例 ⇒ `false`（留在控制台，横幅照旧）。
 * @returns {Promise<boolean>} 是否发起了跳转
 */
export async function exitToOfficialProfile() {
  const doGet = _officialSiteTestHooks.fetchImpl || ((url) => fetch(url));
  try {
    const resp = await doGet('/api/neblink/status');
    if (!resp.ok) return false;
    const data = await resp.json();
    if (data.loggedIn) return false;
    return jumpOfficialProfile(data);
  } catch (e) {
    return false;
  }
}
