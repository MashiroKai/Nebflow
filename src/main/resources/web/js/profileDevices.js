// profileDevices.js — 个人资料页的设备清单（**只读**）
// （profile-multidevice 批建面；登录架构批 2026-12-02 C7 只读化）。
//
// 定位：**唯一**的设备清单读数点。两个消费面共用本模块，禁第二份：
//   · 桌面 = `#settings-profile-overlay`（settingsIdentity.js 的个人资料面）
//   · 手机 = `me` 个人主页（mobile/meFace.js，层级子页本批退役后剩下的唯一页）
//
// ══ 数据纪律 ══════════════════════════════════════════════════════════════
// 读数源 = `neblink.js` 的 `getNeblinkState()`（其上游 = `GET /api/neblink/status`，
// 已在状态拍里落位 ⇒ 本模块**零新取数链、零新端点**）：
//   · 本机 = `state.device`：`deviceId` / `deviceName` / `platform`
//   · 对端 = `state.peers[]`（原样保留的上游对象）：`deviceId` / `deviceName` /
//     `platform` / `lastSeen`(ms) / `online`(新鲜度判据，服务端算好) / `directOnline`
//   · 在线态、最后活动时间 = **上游读数直显**，本模块不推算、不补值（读不到 = 「未知」）。
// 平台图标与文案 = `neblink.js` 的 `platformDisplay()`（同一实现，禁第二份平台判定）。
//
// ══ C7（登录架构批 2026-12-02）：退出 UI 撤除，清单只读 ═══════════════════
// 作者口径：控制台零登录/退出 UI —— 退出的两口 = 官网个人主页、CLI。本清单的
// 逐设备退出键（本机 = `openEndSessionHandoff` 链、对端 = `POST
// /api/neblink/devices/{id}/sign-out`）整段退役；后端端点**保留**给 CLI／官网。
// 模块纪律：叶子模块（只 import neblink / i18n / utils），不 import
// settingsIdentity / activityBar / navController，无回边成环。

import { fetchNeblinkStatus, getNeblinkState, onNeblinkStatus, platformDisplay } from './neblink.js';
import { getActiveDeviceId, setActiveDeviceId } from './deviceScope.js';
import { h } from './dom.js';
import { t } from './i18n.js';

const CHEVRON_RIGHT_SVG = '<svg xmlns="http://www.w3.org/2000/svg" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m9 18 6-6-6-6"/></svg>';

/** @typedef {{id: string, name: string, platform: string, lastSeen: number|null,
 *   online: boolean|null, current: boolean}} ProfileDevice */

/** 读数缺失的统一降级文案（禁空白、禁占位假值）。 */
function unknown() {
  return t('settings.identityUnknown');
}

/**
 * 最近活动文案（纯函数；`lastSeen` = 上游 ms 时间戳）。
 * 读不到 / 非正数 ⇒ 「未知」（**不做**「刚刚」之类的兜底猜测）。
 * @param {number|null|undefined} lastSeen @returns {string}
 */
export function lastSeenText(lastSeen) {
  const ms = Number(lastSeen);
  if (!Number.isFinite(ms) || ms <= 0) return unknown();
  const deltaSec = Math.max(0, Math.round((Date.now() - ms) / 1000));
  if (deltaSec < 60) return t('profile.deviceSeenNow');
  const min = Math.round(deltaSec / 60);
  if (min < 60) return t('profile.deviceSeenMinutes', { n: String(min) });
  const hr = Math.round(min / 60);
  if (hr < 24) return t('profile.deviceSeenHours', { n: String(hr) });
  return t('profile.deviceSeenDays', { n: String(Math.round(hr / 24)) });
}

/** 状态文案（`online` 三态：true / false / null=未知，禁把未知画成离线）。 */
function statusText(online) {
  if (online === true) return t('profile.deviceOnline');
  if (online === false) return t('profile.deviceOffline');
  return unknown();
}

/**
 * 当前设备清单读数（同步；源 = 状态拍，禁第二份取数）。
 * 本机恒在首位（`current:true`），其后为对端（上游已做本机自过滤）。
 * @returns {{current: ProfileDevice|null, peers: ProfileDevice[]}}
 */
export function getDeviceList() {
  const st = getNeblinkState();
  const d = st && st.device;
  const rawSelfId = d && d.deviceId ? String(d.deviceId) : '';
  const activeId = String(getActiveDeviceId() || '').trim();
  /** @type {ProfileDevice|null} */
  const hostEntry = rawSelfId
    ? {
        id: rawSelfId,
        name: String(d.deviceName || rawSelfId),
        platform: String(d.platform || ''),
        lastSeen: null,
        online: st.loggedIn === true ? true : null, // 本机在线 = 自己的登录态；未登录 ⇒ 未知
        current: true,
      }
    : null;
  const peers = (Array.isArray(st && st.peers) ? st.peers : [])
    .filter((p) => p && typeof p.deviceId === 'string' && p.deviceId)
    .map((p) => ({
      id: String(p.deviceId),
      name: String(p.deviceName || p.deviceId),
      platform: String(p.platform || ''),
      lastSeen: Number.isFinite(Number(p.lastSeen)) ? Number(p.lastSeen) : null,
      online: typeof p.online === 'boolean' ? p.online : null,
      current: false,
    }));
  if (activeId && hostEntry && activeId !== rawSelfId) {
    const idx = peers.findIndex((p) => p.id === activeId);
    if (idx >= 0) {
      const [picked] = peers.splice(idx, 1);
      const current = {
        ...picked,
        current: true,
        lastSeen: null,
        online: picked.online ?? (st.loggedIn === true ? true : null),
      };
      return { current, peers: [{ ...hostEntry, current: false }, ...peers] };
    }
  }
  return { current: hostEntry, peers };
}

/**
 * 当前设备集合的幂等键（本机 id + 对端 id，顺序敏感）。两个消费面共用 —— 「设备
 * 集合变了才重建行」的重建判据只此一处（重建会吃掉正在进行的退出动作的禁用态）。
 * @returns {string}
 */
export function deviceIdKey() {
  const { current, peers } = getDeviceList();
  return [current ? current.id : '', ...peers.map((p) => p.id)].filter(Boolean).join('|');
}

/** 单行副行文案：`平台 · 状态 · 最近活动 <时间>`（逐段都能缺；全缺 = 未知）。 */
export function deviceMetaText(dev) {
  const parts = [platformDisplay(dev.platform).text, statusText(dev.online)];
  if (!dev.current) parts.push(t('profile.deviceLastSeen', { when: lastSeenText(dev.lastSeen) }));
  return parts.filter((s) => s && s !== unknown()).join(' · ') || unknown();
}

/**
 * SVG 串 → 可插入节点。走 XML 文档解析 + `importNode`（**不经活 DOM 的 HTML
 * 解析面**）⇒ 图标这条唯一需要解析标记的支路也不得回退到裸 innerHTML 赋值
 * （`scripts/check-component-contract.mjs` R5：新文件五项计数必须为 0；该闸是
 * **文本级**判据、不剥注释，故此处连注释里的字面量形态也不写）。
 * 解析失败 ⇒ `null`（图标缺位；读数不假造、不抛）。
 * @param {string} markup @returns {Node|null}
 */
function svgNode(markup) {
  try {
    const doc = new DOMParser().parseFromString(String(markup || ''), 'image/svg+xml');
    const root = doc.documentElement;
    if (!root || String(root.nodeName).toLowerCase() === 'parsererror') return null;
    return document.importNode(root, true);
  } catch {
    return null;
  }
}

/**
 * 切换到目标在线设备（只允许对端在线设备；当前设备或离线/未知设备直接忽略）。
 * @param {string} deviceId
 * @param {((dev: ProfileDevice) => void) | null} onSwitch
 */
export function switchToDevice(deviceId, onSwitch) {
  const targetId = String(deviceId || '').trim();
  if (!targetId) return;
  const { current, peers } = getDeviceList();
  if (current && current.id === targetId) return;
  const peer = peers.find((p) => p.id === targetId);
  if (!peer || peer.online !== true) return;
  if (typeof onSwitch === 'function') onSwitch(peer);
  setActiveDeviceId(targetId);
  document.dispatchEvent(new CustomEvent('nf-device-switcher-select', { detail: { deviceId: targetId } }));
  void import('./ws.js').then((m) => {
    if (typeof m.forceReconnect === 'function') m.forceReconnect();
  }).catch(() => {});
  void fetchNeblinkStatus();
}

/**
 * 同步单行设备状态与交互属性（建表与重绘共用）。
 * @param {HTMLElement} row
 * @param {ProfileDevice} dev
 */
function applyRowState(row, dev) {
  const switchable = !dev.current && dev.online === true;
  const offline = !dev.current && dev.online === false;
  const unavailable = !dev.current && dev.online !== true;

  row.dataset.deviceCurrent = dev.current ? '1' : '0';
  row.dataset.deviceOnline = dev.online === true ? 'online' : dev.online === false ? 'offline' : 'unknown';
  row.dataset.deviceSwitchable = switchable ? '1' : '0';

  row.classList.toggle('is-current', !!dev.current);
  row.classList.toggle('is-switchable', switchable);
  row.classList.toggle('is-offline', offline);
  row.classList.toggle('is-unavailable', unavailable);

  if (dev.current) {
    row.setAttribute('aria-current', 'true');
  } else {
    row.removeAttribute('aria-current');
  }

  if (switchable) {
    row.setAttribute('role', 'button');
    row.tabIndex = 0;
    row.setAttribute('aria-label', t('profile.deviceSwitchTo', { name: dev.name }));
    row.removeAttribute('aria-disabled');
  } else {
    row.removeAttribute('role');
    row.removeAttribute('tabindex');
    row.removeAttribute('aria-label');
    if (unavailable) {
      row.setAttribute('aria-disabled', 'true');
    } else {
      row.removeAttribute('aria-disabled');
    }
  }

  const actionEl = row.querySelector('.pd-device-action');
  if (actionEl instanceof HTMLElement) {
    if (dev.current) {
      actionEl.hidden = true;
      actionEl.replaceChildren();
    } else if (switchable) {
      actionEl.hidden = false;
      actionEl.classList.remove('is-disabled');
      actionEl.replaceChildren(
        h('span', { class: 'pd-device-action-text', text: t('profile.deviceSwitch') }),
        svgNode(CHEVRON_RIGHT_SVG),
      );
    } else {
      actionEl.hidden = false;
      actionEl.classList.add('is-disabled');
      actionEl.replaceChildren(
        h('span', { class: 'pd-device-action-text', text: t('profile.deviceUnavailable') }),
      );
    }
  }
}

/**
 * 设备清单节点（**唯一**标记源，两个消费面共用这一份 ⇒ 不存在两套列表）。
 * 构建走 `dom.js` 的 `h()`：零 HTML 串落 DOM（R5），文本一律 `textContent`
 * ⇒ 不需要第二套转义口径。
 * @param {{ onSwitch?: (dev: ProfileDevice) => void }} [opts]
 * @returns {HTMLElement}
 */
export function buildDeviceList(opts = {}) {
  const onSwitch = opts && typeof opts.onSwitch === 'function' ? opts.onSwitch : null;
  const { current, peers } = getDeviceList();
  const all = current ? [current, ...peers] : peers;
  const box = h('div', { class: 'pd-devices', 'data-device-list': '1' });
  if (!all.length) {
    box.append(h('p', { class: 'pd-device-empty', role: 'note', text: t('profile.deviceNone') }));
    return box;
  }
  for (const dev of all) {
    const nameWrap = h('span', { class: 'pd-device-name' }, [
      h('span', { class: 'pd-device-name-text', text: dev.name }),
      dev.current ? h('span', { class: 'pd-device-badge', text: t('profile.deviceCurrent') }) : null,
    ]);
    const row = h('div', {
      class: 'pd-device-row',
      'data-device-id': dev.id,
      'data-device-current': dev.current ? '1' : '0',
      'data-device-online': dev.online === true ? 'online' : dev.online === false ? 'offline' : 'unknown',
    }, [
      h('span', { class: 'pd-device-icon', 'aria-hidden': 'true' }, svgNode(platformDisplay(dev.platform).icon)),
      h('span', { class: 'pd-device-main' }, [
        nameWrap,
        h('span', { class: 'pd-device-meta', text: deviceMetaText(dev) }),
      ]),
      h('span', { class: 'pd-device-action', 'aria-hidden': 'true' }),
    ]);
    applyRowState(row, dev);
    row.addEventListener('click', () => {
      if (row.dataset.deviceSwitchable === '1') switchToDevice(dev.id, onSwitch);
    });
    row.addEventListener('keydown', (e) => {
      if (row.dataset.deviceSwitchable === '1' && (e.key === 'Enter' || e.key === ' ')) {
        e.preventDefault();
        switchToDevice(dev.id, onSwitch);
      }
    });
    box.append(row);
  }
  return box;
}

/**
 * 绘制清单文本（建表与重绘共用；元素不在场零成本）。
 * 只改文本与状态位，**不重建行**。
 * @param {ParentNode} root
 */
export function paintDeviceList(root) {
  const list = root instanceof Element && root.matches('[data-device-list="1"]')
    ? root
    : root.querySelector('[data-device-list="1"]');
  if (!(list instanceof HTMLElement)) return;
  const { current, peers } = getDeviceList();
  /** @type {Map<string, ProfileDevice>} */
  const byId = new Map();
  if (current) byId.set(current.id, current);
  for (const p of peers) byId.set(p.id, p);
  for (const row of list.querySelectorAll('.pd-device-row')) {
    if (!(row instanceof HTMLElement)) continue;
    const dev = byId.get(row.dataset.deviceId || '');
    if (!dev) continue;
    const nameEl = row.querySelector('.pd-device-name-text');
    if (nameEl instanceof HTMLElement) nameEl.textContent = dev.name;
    const metaEl = row.querySelector('.pd-device-meta');
    if (metaEl instanceof HTMLElement) metaEl.textContent = deviceMetaText(dev);
    applyRowState(row, dev);
  }
}


/** 状态拍订阅（清单在场时重绘；单飞，禁每次绘制加新闭包）。 */
let subscribed = false;
/** 🔴 修残（2026-11-18 独立评审判定）：修前用 `document.querySelector('[data-device-list="1"]')`
 * —— `querySelector` **只回第一张表**，而两张消费面（桌面资料面 / 手机 me 页）
 * 的清单可以同时在 DOM 里活着（页面栈 non-live 面 display:none 但仍然在树上），
 * 于是「第二张表永远不随状态拍更新」：设备增减、在线态变化只画在其中一张上，
 * 另一张停在建表那一刻的旧读数（静默陈旧 = 本仓禁止的缺陷族）。现改为逐表重绘
 * （`querySelectorAll` + 每表各自重绘），订阅仍是单飞。
 * @param {ParentNode} root */
export function ensureDeviceListLive(root) {
  if (subscribed) return;
  subscribed = true;
  onNeblinkStatus(() => {
    for (const list of document.querySelectorAll('[data-device-list="1"]')) paintDeviceList(list);
  });
  void root;
}
