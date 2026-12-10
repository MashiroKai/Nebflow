// avatarRender.js — 头像 <img> 的**复用池** + 群头像九宫格的**内容签名**。
//
// 2026-09-17 uifix 批（作者令逐字：「另外群头像没有被缓存，我每次点进群，对话框的
// 群头像都会闪一下。另外再检查一下，如果好友使用默认头像的话，也会闪一下的问题
// 有没有修复。」）——本模块 = ②③ 两条的**唯一**新增件。
//
// ── 根因（改前实测，读数见报告 §②；证据 .nebflow/evidence/20260917_uifix/）──
// `messages.js::paintGroupAvatarInto` 改前是 `host.innerHTML = ''` + 重建：
//   ① **元素重建**：每次重绘把 6 枚 `<img>` 全部销毁重造（实测 `rebuild=1` /
//      `imgCreate=6` / 节点复用 `0/6` 每次进群）⇒ 新节点必须重新解码，解码期间
//      槽位没有可绘制位图 ⇒「闪一下」；
//   ② **两级数据序导致的二次重绘**：窗头首帧用列表行 `conv.memberAvatars`，
//      名册腿（`getGroupMembers`）到达后 `refreshOpenGroupHeaderAvatar` 再整体
//      重绘一次 ⇒ 每次进群**必**发生一次全量替换。列表行字段缺席时首帧是群名
//      首字母、二次重绘换成六宫格 ⇒「字母 → 头像」的更明显一次闪。
//
// ── 本模块的两件（与 ②③ 判据一一对应）──
//  1. `avatarImgNode(url)`：**已解码节点复用池**。同 URL 若池中有**已脱离文档**
//     的 `<img>`（= 上一次开窗遗留、位图仍在内存、`complete` 恒真），直接复用
//     ⇒ 重新挂载**零网络、零解码、零空白帧**。禁止「每次重拉重绘」（作者令）。
//     🔴 池**只回收脱离文档的节点**：仍在文档里的节点被别的槽位（如会话列表行）
//     占着，抢走会把那一处挖空 ⇒ `isConnected` 闸是正确性必需，不是优化。
//  2. `avatarCellsSignature(list, total, label)`：九宫格**内容签名**（userId +
//     avatarUrl + 总数 + 降级文案）。渲染侧用它做「内容没变 ⇒ 零 DOM 操作」的
//     前置闸 —— 这是「禁先清空再赋值」的机械落点（签名相同 ⇒ 不碰 DOM）。
//
// 🔴 池是**会话内**内存缓存（不落 localStorage）：头像字节来自跨源头像源站
// （无 CORS 头，浏览器直 fetch 恒失败 —— 见 `avatarCache.js` 头部 2026-09-07
// 取证）⇒ 本模块只做「已解码节点」复用；**字节级**磁盘层（IndexedDB）的唯一
// 属主 = `localStore.js`（`readAvatar` / `buildAvatarLater`）。
// 上限 = LRU 兜底，防长会话累积（头像 URL 数 ≪ 上限，正常永不触发）。

import { readAvatar, avatarMeta, buildAvatarLater, avatarKey } from './localStore.js';
import { appendDeviceQuery, appendDeviceRouteQuery } from './deviceScope.js';

/** 每个 URL 最多留几个节点（同一头像可能同时出现在列表行 + 窗头 + 抽屉）。 */
const MAX_PER_URL = 3;
/** URL 条目上限（LRU：超限淘汰最久未用的 URL 组）。 */
const MAX_URLS = 160;

/** @type {Map<string, HTMLImageElement[]>} url -> 节点组（组内按 LRU 序，末尾最新） */
const pools = new Map();

function dropUrl(url) {
  pools.delete(url);
}

/**
 * 取一枚可用的头像 `<img>`：优先复用池中**已脱离文档**的解码节点，否则新建。
 *
 * @param {string} url 远端头像 URL（调用方已判非空）
 * @returns {HTMLImageElement}
 */
export function avatarImgNode(url) {
  let list = pools.get(url);
  if (list) {
    // 池内已有**游离**节点（既未挂载到文档，也未被未挂载的父容器持有）⇒ 直接复用。
    // 必须同时检查 `!n.parentNode` 与未裂图：批量构造尚未挂入文档的列表行时，先建行的
    // <img> 尚未 `isConnected`，若只判 `!n.isConnected` 会被后续行/九宫格抢走，导致前一行
    // 头像槽被掏空成纯灰空圆。
    const i = list.findIndex((n) => !n.isConnected && !n.parentNode && !(n.complete && n.naturalWidth === 0));
    if (i >= 0) {
      const n = list.splice(i, 1)[0];
      n.hidden = false;
      n.alt = '';
      list.push(n); // LRU touch
      return n;
    }
  } else {
    list = [];
    pools.set(url, list);
    if (pools.size > MAX_URLS) {
      const oldest = pools.keys().next();
      if (!oldest.done && oldest.value !== url) dropUrl(oldest.value);
    }
  }
  const img = document.createElement('img');
  img.src = url;
  img.alt = '';
  img.onerror = () => {
    dropUrl(url);
    img.hidden = true;
  };
  list.push(img);
  // 组内只留游离节点（在文档里的是活的，不能丢）。
  while (list.length > MAX_PER_URL) {
    const j = list.findIndex((n) => !n.isConnected);
    if (j < 0) break;
    list.splice(j, 1);
  }
  return img;
}

/** 群头像九宫格的内容签名（跨帧可比的纯字符串；`''` 表示空列表）。
 *
 *  纳入签名的量 = **决定渲染结果的全部输入**：逐格身份 + 头像 URL（顺序语义
 *  = 服务端加入序，纯透传 ⇒ 顺序是内容的一部分）+ 成员总数（决定 `+N`）+
 *  降级文案（无格子时的首字母）。
 *
 *  @param {Array<{userId?: string, avatarUrl?: string, name?: string}>|undefined} list
 *  @param {number} total
 *  @param {string} [label] 降级态用的显示名（格子为空时决定首字母）
 *  @returns {string} */
export function avatarCellsSignature(list, total, label) {
  const cells = Array.isArray(list) ? list : [];
  const parts = cells.map((c) => `${(c && c.userId) || ''}\u0001${(c && c.avatarUrl) || ''}`).join('\u0002');
  return `${cells.length}\u0003${Number(total) || 0}\u0003${label || ''}\u0003${parts}`;
}

// ── 本地优先 src 解析（sessperf Phase B · 2026-09-20）────────────────────
// 卡 `.nebflow/20260920_184900_sessperf-local-first-card__chain-sessperf.md` §4③：
// 头像字节层（IndexedDB，唯一属主 `localStore.js`）**命中 ⇒ 渲染路径零网络**；
// 未命中 ⇒ 回落现状（远端 URL 直拉 + 本模块解码池），并由 `buildAvatarLater`
// **低频、有界**地把字节补进磁盘层（不改首帧等待、不放大请求数）。
//
// 🔴 本模块**不落盘、不取字节**：它只把「稳定键 → src」这一层解析收敛成单点
// （卡 §5.3：`contacts.js` 的第二份 `avatarEl` 正是要收敛的反例）。

/**
 * 头像 src 的单点解析（渲染路径；**同步、零 await**）。
 * @param {{userId?: string, avatarUrl?: string}|undefined|null} person
 * @returns {string} objectURL（本地层命中）或远端 URL；无头像 ⇒ `''`
 */
export function avatarSrc(person) {
  const raw = person && (person.avatarUrl ?? person.avatar);
  const url = raw ? String(raw).trim() : '';
  if (!url) return '';
  const isLocalSrc = url.startsWith('/') || url.startsWith('data:') || url.startsWith('blob:');
  const userId = (person && person.userId) ? String(person.userId).trim() : '';
  if (!userId) return isLocalSrc ? appendDeviceRouteQuery(url) : ''; // 无稳定身份键且为外部 URL ⇒ 禁直连撞 CSP
  const key = avatarKey(userId);
  const meta = avatarMeta(key);
  const cached = readAvatar(key);
  if (cached && (!meta || !meta.url || meta.url === url)) return cached;
  buildAvatarLater(key, { userId, url });
  return isLocalSrc ? appendDeviceRouteQuery(url) : appendDeviceQuery(`/api/avatars/${encodeURIComponent(userId)}`);
}

export function avatarFallbackText(person) {
  if (!person || typeof person !== 'object') return '';
  const raw = person.name || person.displayName || person.neblinkId || person.username || person.userId || '';
  return String(raw).trim().charAt(0).toUpperCase();
}

export function renderDefaultAvatarGlyph(host) {
  if (!host) return;
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', '55%');
  svg.setAttribute('height', '55%');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const circle = document.createElementNS(ns, 'circle');
  circle.setAttribute('cx', '12');
  circle.setAttribute('cy', '8');
  circle.setAttribute('r', '4');
  const path = document.createElementNS(ns, 'path');
  path.setAttribute('d', 'M4 20a8 8 0 0 1 16 0');
  svg.appendChild(circle);
  svg.appendChild(path);
  host.replaceChildren(svg);
}

/**
 * 为头像 <img> 绑定加载失败兜底：隐藏/移除裂图节点，在容器内回落首字母/默认占位，
 * 绝不展示浏览器 broken-image 图标，也绝不展示裸 `?`。
 * @param {HTMLImageElement} img
 * @param {HTMLElement} host
 * @param {string} [fallbackText]
 * @returns {HTMLImageElement}
 */
export function attachAvatarFallback(img, host, fallbackText) {
  if (!img || !host) return img;
  let applied = false;
  const applyFallback = () => {
    if (applied) return;
    applied = true;
    const src = img.getAttribute('src') || img.src || '';
    if (src) dropUrl(src);
    img.hidden = true;
    if (img.parentNode === host) host.removeChild(img);
    const ch = (fallbackText || '').trim();
    if (ch && ch !== '?') host.textContent = ch;
    else renderDefaultAvatarGlyph(host);
  };
  img.onerror = applyFallback;
  if (img.complete && img.naturalWidth === 0) {
    applyFallback();
  }
  return img;
}

/**
 * 渲染用节点：src = `avatarSrc(person)`，节点走**同一**解码复用池
 * （objectURL 与远端 URL 同池同语义 ⇒ 命中本地层时零网络、零解码）。
 * @param {{userId?: string, avatarUrl?: string}|undefined|null} person
 * @returns {HTMLImageElement|null} null = 无头像（调用方走首字母/字形兜底）
 */
export function avatarNodeFor(person) {
  const src = avatarSrc(person);
  return src ? avatarImgNode(src) : null;
}

/**
 * 统一单源好友/人物圆形头像元素（消息列表、联系人列表、对话框顶栏/气泡、资料弹窗共用）。
 * 有头像 URL 时挂载受保护的 <img>（失败自动回落首字母/默认字形），无 URL 时直接显示首字母/默认字形，
 * 绝不出现纯灰空圆。
 * @param {{userId?: string, avatarUrl?: string, avatar?: string, name?: string, displayName?: string, neblinkId?: string, username?: string}|undefined|null} person
 * @param {number|string} [size=40]
 * @returns {HTMLSpanElement}
 */
export function createAvatarElement(person, size = 40) {
  const host = document.createElement('span');
  host.className = `fm-avatar fm-avatar-${size}`;
  const fallback = avatarFallbackText(person);
  const node = person ? avatarNodeFor(person) : null;
  if (node) {
    attachAvatarFallback(node, host, fallback);
    host.appendChild(node);
  } else if (fallback) {
    host.textContent = fallback;
  } else {
    renderDefaultAvatarGlyph(host);
  }
  host.setAttribute('aria-hidden', 'true');
  return host;
}

/** 测试/诊断用：池现状（只读）。 */
export function avatarPoolStats() {
  let nodes = 0;
  let detached = 0;
  for (const list of pools.values()) {
    nodes += list.length;
    detached += list.filter((n) => !n.isConnected).length;
  }
  return { urls: pools.size, nodes, detached };
}
