// activityBar.js — Vertical icon strip to the left of #sidebar.
//
// Layout (top → bottom):
//   • Avatar — the account entry. Tap when logged out → same-window jump to the
//     official profile page (登录架构批 2026-12-02：控制台零登录 UI，入口只有官网;
//     the official site hosts the whole login and returns via /portal).
//     Tap when logged in → opens the in-app profile face (settingsIdentity.js).
//   • Side Bar panel switch buttons (Files; future panels register the same way).
//   • (spacer)
//   • Projects / Plugins (Canvas tabs) and Settings.
//
// This module also owns the Side Bar panel registry: the single source of
// truth for Side Bar visibility + the active panel. Panel buttons, the header
// #sidebar-toggle and ⌘B all drive the same API (setSideBarCollapsed /
// toggleSideBar) — nothing else toggles the sidebar-collapsed class.
//
// The bar is an independent glass card (see nav.css #activity-bar). It is NOT
// part of the 3-column layout — order:-1 keeps it leftmost, and it
// stays visible when the sidebar is collapsed.

import { openSettingsPanel, closeSettingsPanel, isSettingsPanelActive } from './sidebar.js';
// 远程轻量档的「侧栏按需展开」判据（档位读数单源在 deviceTier；本模块只读不问来源）。
import { getDeviceTier } from './deviceTier.js';
// 登录架构批（2026-12-02）C1/C2/C7：startPkceLogin / pollPkceState / cancelPkceFlow /
// LOCAL_FILE_CODES / openEndSessionHandoff / classifyLoginFailureCode / loginFailureText
// 已随控制台登录卡整段退役 —— 本模块的登录入口只剩「跳官网个人主页」。
import { fetchNeblinkStatus, getNeblinkState, avatarViewState, noteAvatarFailure, paintAvatarSlot } from './neblink.js';
// setUpdateDot（settings-btn 更新绿点，updateCheck.js）已随 auth-trim 批删除 ——
// 绿点与静默自动检查整链退役（2026-10-20 作者令，未来由官网统一检测更新取代）。
import { createIconsIn } from './utils.js';
import { brand } from './brand.js';
// Agent face of the avatar (a conversation is shown in the main area): the Agent's own avatar.
import { agentAvatarDataUrl, onAgentAvatarChange } from './agentProfile.js';
// 件四（作者令 2026-11-02）：设置页身份卡的头像引擎（换头像流程触发）+ App 内个人资料面。
// 无环：该模块是叶子（只依 neblink/friendsApi/utils/i18n/brand/mobile-popSheet）。
import { openSettingsAvatarPicker, openProfileFace } from './settingsIdentity.js';
import { t } from './i18n.js';
// 好友入口闸的编译期缺省读数（release marker vs. dev config chain）——入口可见性
// 与判定解耦修复批从这里取「判定未到时怎么渲染」，不另立第二份名单。
import { friendsEnabled } from './featureFlags.js';
import { key } from './branding.js';
// 账号菜单壳（contextMenu.js `showPopupMenu`）随 2026-11-26 作者令退役：已登录态
// 直接进个人资料面、退出登录键撤除 ⇒ 本模块不再引用该组件。
// 跳官网单点（登录架构批 2026-12-02）：同窗导航 + 隔离闸判据都在彼处。
import { jumpOfficialProfile } from './officialSite.js';

let initialized = false;
let statusPollTimer = null;

// ── 状态 beacon 拍（perf-481 A5：10s → 30s 节流）─────────────────────────
// 本拍是页面唯一的「活着」节拍（订阅者复用它做降级回补，见下方 onStatusTick）。
// 原值 10s 是稳态后台网络负载的**主贡献者**（130s 观测窗内 /api/neblink/status
// 占全部 /api/ 请求的 77%，≈6 次/分钟）。状态面（登录/配对态）在 30s 粒度上
// 语义等价 —— 该状态由 WS 事件推送驱动，本拍只是「事件面漏掉时」的兜底收敛，
// 不存在 30s 内可见的状态漂移。⇒ 节流到 30s：≈6 → ≈2 次/分钟。
//
// 🔴 与既有门控正交：可见性守卫（`document.hidden` 即 return）逐字保留 —— 页面
// 不在前台仍是 n=0。拍频只决定「可见时的频率」，不改变「不可见时不跑」这条。
const STATUS_POLL_MS = 30_000;

// ── 状态 beacon 订阅点（①opt-A3 载体）─────────────────────
// 既有状态轮询是页面唯一的「活着」节拍（只看可见性、不新增定时器；拍频见
// STATUS_POLL_MS）。订阅者复用这一拍做降级动作（好友消息面：relay 不可用时的
// REST 增量回补），因此**不引入第二个定时器**、频率与可见性守卫与 beacon 完全
// 同源。返回注销函数（当前唯一订阅者 messages.js 整页生命周期只装一次，保留
// 注销能力是为了不把「只能加不能减」的隐含约束写进接口语义）。
/** @type {Set<() => void>} */
const statusTickListeners = new Set();

/**
 * 订阅状态 beacon 的每一拍（仅页面可见时触发）。
 * @param {() => void} cb
 * @returns {() => void} unsubscribe
 */
export function onStatusTick(cb) {
  if (typeof cb !== 'function') return () => {};
  statusTickListeners.add(cb);
  return () => { statusTickListeners.delete(cb); };
}

export function initActivityBar() {
  if (initialized) return;
  initialized = true;

  initSidePanels();
  bindSettingsButton();
  bindAvatar();
  bindSettingsAccountEntry();
  initMobileDrawer();

  // Refresh NebLink state now and periodically (only while the page is visible)
  // so the avatar reflects logged-in / pairing state.
  refresh();
  statusPollTimer = setInterval(() => {
    if (document.hidden) return;
    refresh();
    // ①opt-A3：beacon 的同一拍上跑订阅者（好友消息面降级回补）。订阅者自身
    // 负责「健康路径零请求」的判据与节流 —— 这里不做任何策略判断。
    for (const cb of [...statusTickListeners]) {
      try { cb(); } catch { /* 订阅者异常不得打断状态轮询 */ }
    }
  }, STATUS_POLL_MS);

  observeSettingsModal();

  if (typeof lucide !== 'undefined') createIconsIn(document.getElementById('activity-bar'));
}

// ── Side Bar panel registry ──────────────────────────────
// State:
//   body.sidebar-collapsed — visibility, persisted as key('sidebar_collapsed')
//   activePanelId          — last active panel id, persisted as
//                            key('sidebar_active_panel'); kept while collapsed
//                            so the next expand restores it
// Collapsed ⇔ no panel active. The inline pre-paint script in index.html
// restores the classes before first paint; this module re-syncs on init.
const LS_COLLAPSED = key('sidebar_collapsed');
const LS_PANEL = key('sidebar_active_panel');

/** @type {Map<string, {id: string, buttonId: string, panelId: string, i18nKey: string|undefined}>} */
const sidePanels = new Map();
/** Last active panel id (survives collapse so expand restores it). */
let activePanelId = 'files';

/**
 * Register a Side Bar panel + its Activity Bar switch button.
 * Adding a future panel is a registration — no layout code changes.
 * @param {{id: string, buttonId: string, panelId: string, i18nKey?: string}} def
 */
export function registerSidePanel(def) {
  const { id, buttonId, panelId, i18nKey } = def;
  if (!id || sidePanels.has(id)) return;
  sidePanels.set(id, { id, buttonId, panelId, i18nKey });
  const btn = document.getElementById(buttonId);
  if (!btn) return;
  if (i18nKey) btn.title = t(i18nKey);
  btn.addEventListener('click', () => onPanelButtonClick(id));
}

/** true when the Side Bar is collapsed (the Activity Bar stays visible). */
export function isSideBarCollapsed() {
  return document.body.classList.contains('sidebar-collapsed');
}

/**
 * Is this panel's entry actually offered in the current device tier?
 *
 * 判据 = 该面板自己的入口按钮（同一份注册表，不另立名单）：档位把重功能整块摘掉时
 * （js/deviceTier.js 的 hidden 属性 + split.css 的 display:none）按钮会不可见 ——
 * 这类面板不能当展开目标，否则用户看到的是一条空栏。
 * @param {{id: string, buttonId: string, panelId: string}} def
 */
function isPanelOffered(def) {
  const btn = document.getElementById(def.buttonId);
  if (!btn || btn.hidden) return false;
  return getComputedStyle(btn).display !== 'none';
}

/**
 * 展开侧栏的落点：没有可用面板 ⇒ `null`（保持收起，不摆空栏）。
 * 远程轻量档（remote-lite）与手机档都把文件/会话面板的内容摘掉了，而「文件」是
 * 持久化的默认 panel id —— 直接展开会落在一条空栏上。
 * @returns {string|null}
 */
function usablePanelId() {
  const current = sidePanels.get(activePanelId);
  if (current && isPanelOffered(current)) return current.id;
  for (const p of sidePanels.values()) {
    if (isPanelOffered(p)) return p.id;
  }
  return null;
}

/** Collapse/expand the Side Bar. Expanding restores the last active panel. */
export function setSideBarCollapsed(collapsed) {
  if (!collapsed) {
    const usable = usablePanelId();
    if (usable === null) collapsed = true;
    else if (usable !== activePanelId) activePanelId = usable;
  }
  document.body.classList.toggle('sidebar-collapsed', collapsed);
  localStorage.setItem(LS_COLLAPSED, String(collapsed));
  if (!collapsed) {
    if (!sidePanels.has(activePanelId)) activePanelId = 'files';
    localStorage.setItem(LS_PANEL, activePanelId);
  }
  syncPanelDom();
  syncMobileScrim();
  // Mobile drawer exclusivity (≤768px): the Side Bar drawer and the canvas
  // drawer are both full overlays — the canvas drawer (z 240) would sit on
  // top of the Side Bar drawer and hide it entirely, which reads as
  // "the file browser shows nothing". Whoever expands second wins, so an
  // expansion on a phone viewport is announced; canvas.js closes the canvas
  // drawer on it (canvas.js owns that close path).
  if (!collapsed && isMobileViewport()) {
    document.dispatchEvent(new CustomEvent('nf:mobile-drawer-expanded'));
  }
}

// ── Mobile drawer scrim (≤768px, css/mobile.css) ──────────────────────────
// On phone-width viewports the open Side Bar is an overlay drawer; the scrim
// is its tap-outside-to-close affordance. Driven by the SAME collapsed API
// as every other toggle — no second state source. The element exists only
// after initActivityBar; the sync is a no-op before that (and on desktop the
// media query keeps the scrim permanently inert).
const MOBILE_MQ = '(max-width: 768px)';

export function isMobileViewport() {
  return window.matchMedia(MOBILE_MQ).matches;
}

function syncMobileScrim() {
  const scrim = document.getElementById('mobile-scrim');
  if (!scrim) return;
  scrim.classList.toggle('show', !isSideBarCollapsed() && isMobileViewport());
}

function initMobileDrawer() {
  if (document.getElementById('mobile-scrim')) return;
  const scrim = document.createElement('div');
  scrim.id = 'mobile-scrim';
  scrim.addEventListener('click', () => setSideBarCollapsed(true));
  document.body.appendChild(scrim);
  syncMobileScrim();

  // Crossing into the phone layout collapses the drawer (the pre-paint
  // script in index.html already handles the load-time case; this covers a
  // live window resize / rotation without a reload).
  const mq = window.matchMedia(MOBILE_MQ);
  const onChange = (e) => { if (e.matches) setSideBarCollapsed(true); };
  if (typeof mq.addEventListener === 'function') mq.addEventListener('change', onChange);
  else if (typeof mq.addListener === 'function') mq.addListener(onChange);
}

/** ⌘B / header #sidebar-toggle entry point. */
export function toggleSideBar() {
  setSideBarCollapsed(!isSideBarCollapsed());
}

/**
 * Show a Side Bar panel without the icon-button toggle semantics.
 *
 * onPanelButtonClick collapses the bar when you re-click the ACTIVE panel
 * (VSCode behaviour) — correct for the icon, wrong for a programmatic
 * "reveal this panel" (Project card → open workspace in the file explorer):
 * revealing must never collapse the bar the user is about to read.
 * @param {string} id — registered side panel id (e.g. 'files')
 */
export function showSidePanel(id) {
  if (!sidePanels.has(id)) return;
  activePanelId = id;
  localStorage.setItem(LS_PANEL, id);
  setSideBarCollapsed(false);
}

function onPanelButtonClick(id) {
  if (!sidePanels.has(id)) return;
  if (!isSideBarCollapsed() && activePanelId === id) {
    // Re-click the active icon → collapse the Side Bar (VSCode semantics).
    setSideBarCollapsed(true);
    return;
  }
  // Switch panel (instant — no width animation) and/or expand.
  activePanelId = id;
  localStorage.setItem(LS_PANEL, id);
  setSideBarCollapsed(false);
}

/** Mirror state onto panel/button classes + aria-pressed. */
function syncPanelDom() {
  const collapsed = isSideBarCollapsed();
  for (const p of sidePanels.values()) {
    const on = !collapsed && p.id === activePanelId;
    const panel = document.getElementById(p.panelId);
    const btn = document.getElementById(p.buttonId);
    if (panel) panel.classList.toggle('active', on);
    if (btn) {
      btn.classList.toggle('active', on);
      btn.setAttribute('aria-pressed', on ? 'true' : 'false');
    }
  }
}

function initSidePanels() {
  registerSidePanel({
    id: 'files',
    buttonId: 'files-btn',
    panelId: 'panel-sessions',
    i18nKey: 'activity.files',
  });
  registerSidePanel({ id: 'favorites', buttonId: 'favorites-btn', panelId: 'panel-favorites' });
  const favoritesButton = document.getElementById('favorites-btn');
  if (favoritesButton) {
    const label = t('canvas.favPage.title');
    favoritesButton.title = label;
    favoritesButton.setAttribute('aria-label', label);
  }
  const favoritesPage = import('./canvasFavoritesPage.js').then((m) => m.mountFavoritesSidebar());
  favoritesButton?.addEventListener('click', () => {
    void favoritesPage.then(() => {
      if (document.getElementById('panel-favorites')?.classList.contains('active')) {
        const search = document.querySelector('#panel-favorites .cfp-search-input');
        if (search instanceof HTMLElement) search.focus();
      }
    });
  });
  // 待办分家批（2026-10-30 作者令）的 todo 侧边栏槽随改版批（2026-10-31）退役：
  // 待办不占单独侧边栏空间——入口 = 消息列表顶部「待办事项」行，内页 =
  // #todo-page（scheduled-task.js 渲染核）。
  // Friends gating — single decision point: js/featureFlags.js friendsEnabled()
  // (release marker vs. dev config chain). Entry visibility is DERIVED from the
  // gate snapshot (syncFriendEntries), never a one-shot side effect here: the
  // first configData frame may have landed before this run (main.js handler) or
  // may land after it — both orders converge on the same bar. Default is ON /
  // unsealed (author ruling 2026-09-14).
  syncFriendEntries();
  // Restore the persisted panel; unregistered ids fall back to files.
  const stored = localStorage.getItem(LS_PANEL);
  activePanelId = stored && sidePanels.has(stored) ? stored : 'files';
  // 远程轻量档：侧栏是「按需展开」的容器。展开态落在本档未提供的面板（文件/会话）
  // 上时默认收起 —— 对话区照旧占满，点消息/联系人/收藏才展开对应面板。档位读数归
  // deviceTier（本模块不自己判来源），侧栏状态归本模块（deviceTier 不碰这个面）。
  collapseIfLandingUnusable();
  // Classes were already restored pre-paint by the inline script; this
  // re-sync is authoritative for the runtime (aria-pressed included).
  syncPanelDom();
  // Button titles follow the language.
  window.addEventListener('locale-changed', () => {
    for (const p of sidePanels.values()) {
      if (!p.i18nKey) continue;
      const btn = document.getElementById(p.buttonId);
      if (btn) btn.title = t(p.i18nKey);
    }
  });
  bridgeExplorerTitle();
}

// explorer.js (zero-change file) owns the explorer header title: it shows the
// root folder name when a folder is open, and the hardcoded literal
// 'Explorer' otherwise. Bridge the no-root case to i18n: whenever the title
// carries no root path (its title tooltip attr is empty), show the localized
// panel name. Self-heals after every explorer.js rewrite via observer.
function bridgeExplorerTitle() {
  const el = document.getElementById('panel-title-explorer');
  if (!el) return;
  const apply = () => {
    if (el.title) return; // a root folder name is shown — leave it
    const localized = t('panel.explorer');
    if (el.textContent !== localized) el.textContent = localized;
  };
  apply();
  new MutationObserver(apply).observe(el, { childList: true, characterData: true, subtree: true });
  window.addEventListener('locale-changed', apply);
}

// ── Friends feature release gating (author ruling 2026-09-08) ────────────
// Friend messaging + contacts ship disabled by default: a release user has no
// reachable friend backend, so any leftover entry would be a dead end. The
// flag lives in the existing server config channel — nebflow.json key
// "features": { "friends": true } reaches the frontend verbatim via WS
// configData → state.parsedConfig (see featureFlags.js). Gating = DOM
// removal, not CSS hiding. Decision latches once per boot (main.js); a config
// edit takes effect on reload.
//
// 🔴 入口加载竞态修复批（2026-12-05，作者归本批）：修前本模块有两个各自的
// 一次性副作用 —— initActivityBar 里无条件 detachFriendEntries()、首帧上
// enableFriendPanels() 回挂；两者谁先跑决定产物。帧早于挂载时回挂腿在
// `!friendEntryNodes`（此刻还没摘过、引用仍是 null）处早退，随后挂载腿把入口
// 摘掉 ⇒ 消息/联系人两颗入口永久消失（活动条四颗变两颗、不恢复），而这与
// 「先渲染后补状态」的正常语义毫无关系。
// 现形态：入口可见性 = **判定快照的纯函数**（syncFriendEntries，幂等）；
// `enableFriendPanels(<判定>)` 只记判定并（若已挂载）立刻落，init 时按快照落
// —— 任何到达顺序（帧先/帧后/不来）都收敛到同一根活动条，机制是「判定可重放
// + 挂载与数据解耦」，不是延时。
/** 入口四件套（摘除后由本模块持有；回挂用同一批节点，不重新查 DOM）。 */
/** @type {{msgsBtn: HTMLElement, contactsBtn: HTMLElement, msgsPanel: HTMLElement, contactsPanel: HTMLElement} | null} */
let friendEntryNodes = null;
/** 当前 DOM 实况：入口是否已被摘除（幂等重述的闸，避免重复插/删）。 */
let friendEntriesDetached = false;
/** 判定快照：null = 首帧 configData 未到；true/false = main.js 已落判定。 */
/** @type {boolean | null} */
let friendGateDecision = null;

/** 取入口四件套（首次从 DOM 收；摘除后 DOM 查询已拿不到，故只在首取时查）。 */
function friendEntries() {
  if (friendEntryNodes) return friendEntryNodes;
  const msgsBtn = document.getElementById('messages-btn');
  const contactsBtn = document.getElementById('contacts-btn');
  const msgsPanel = document.getElementById('panel-messages');
  const contactsPanel = document.getElementById('panel-contacts');
  if (!msgsBtn || !contactsBtn || !msgsPanel || !contactsPanel) return null;
  friendEntryNodes = { msgsBtn, contactsBtn, msgsPanel, contactsPanel };
  return friendEntryNodes;
}

/** Detach the gated friend entries from the DOM (judged-off posture).
 *
 *  friendseal batch (2026-09-25, author ruling ④): the social-cards entry is
 *  a social-channel CONFIG panel ("Phone access") — it is NOT part of the
 *  friends feature and is NOT sealed with it (the plan card's co-detach
 *  recommendation was voided). The button stays mounted in its static
 *  index.html slot (directly below the contacts entry, before the spacer)
 *  and stays functional in every flag state; socialPanel.js keeps zero diff.
 *  mountFriendEntries() re-attaches the friend entries BEFORE the social
 *  button when it exists, so the W1 order (contacts stays the social entry's
 *  previous sibling) holds in both states. */
function detachFriendEntries() {
  const nodes = friendEntries();
  if (!nodes || friendEntriesDetached) return;
  friendEntriesDetached = true;
  for (const el of [nodes.msgsBtn, nodes.contactsBtn, nodes.msgsPanel, nodes.contactsPanel]) el.remove();
  // 摘掉的面板若正是当前落点，落点必须回到仍在场的面板 —— 否则「文件」点不动
  // （activePanelId 指向一个已不在 DOM 的面板，setSideBarCollapsed 会留空栏）。
  if (activePanelId === 'messages' || activePanelId === 'contacts') {
    activePanelId = 'files';
    localStorage.setItem(LS_PANEL, activePanelId);
    syncPanelDom();
    collapseIfLandingUnusable();
  }
}

/**
 * Mount + register the gated friend entries (judged on) — idempotent: it only
 * touches the DOM on the detached → mounted transition, then re-states the
 * registry every time (so a call after initActivityBar's own pass is a no-op
 * on the DOM and still lands the registry/pressed state).
 */
function mountFriendEntries() {
  const nodes = friendEntries();
  if (!nodes) return;
  if (friendEntriesDetached) {
    friendEntriesDetached = false;
    // Re-attach in the static order: messages → contacts → social, before the
    // spacer (W1: the social entry's previous sibling stays the contacts entry).
    // friendseal (2026-09-25 ④): the social button is no longer detached with
    // the friend gate — it is already in the DOM, so anchor on it when present
    // (inserting before the spacer alone would land the friend entries AFTER
    // the social entry and silently reorder the bar).
    const socialBtn = document.getElementById('social-btn');
    (socialBtn ?? document.querySelector('#activity-bar .activity-spacer'))?.before(nodes.msgsBtn, nodes.contactsBtn);
    document.getElementById('sidebar-panel')?.append(nodes.msgsPanel, nodes.contactsPanel);
    // The buttons were detached before initActivityBar's createIconsIn pass —
    // convert their <i data-lucide> placeholders now.
    if (typeof lucide !== 'undefined') {
      createIconsIn(nodes.msgsBtn);
      createIconsIn(nodes.contactsBtn);
    }
  }
  registerSidePanel({
    id: 'messages',
    buttonId: 'messages-btn',
    panelId: 'panel-messages',
    i18nKey: 'activity.messages',
  });
  registerSidePanel({
    id: 'contacts',
    buttonId: 'contacts-btn',
    panelId: 'panel-contacts',
    i18nKey: 'activity.contacts',
  });
  // Honor the persisted active panel now that the registry knows these ids.
  const stored = localStorage.getItem(LS_PANEL);
  if (stored && sidePanels.has(stored)) activePanelId = stored;
  syncPanelDom();
}

/**
 * 远程轻量档的落点自检：展开态落在本档**未提供**的面板（文件/会话）上时收起，
 * 不留一条空栏（本档侧栏是按需展开的容器，档位读数归 deviceTier）。两个调用点
 * 共用同一条规则：initActivityBar 的落点恢复，以及判定为关时摘入口导致的落点
 * 迁移（摘掉的面板恰是当前落点）。
 */
function collapseIfLandingUnusable() {
  if (getDeviceTier() !== 'remote-lite') return;
  const current = sidePanels.get(activePanelId);
  if (!current || !isPanelOffered(current)) document.body.classList.add('sidebar-collapsed');
}

/**
 * 好友入口闸的判定落点（main.js 首帧 configData 单点调用的唯一写入面）。
 *
 * 可重放：判定快照先记下来，挂载腿还没跑（initActivityBar 未执行）也**不会丢**
 * —— init 时的 syncFriendEntries() 用同一份快照落。判定本身仍是一 boot 一次
 * （main.js 的 latch）：本函数不引入热切换。
 *
 * 无参调用 = 「判定为开」= 修前那份「回挂 + 注册」的语义（既有调用点
 * favorites/sidebar-top 系 spec 按这个口径用）。
 * @param {boolean} [enabled]
 */
export function enableFriendPanels(enabled = true) {
  friendGateDecision = enabled !== false;
  if (initialized) syncFriendEntries();
}

/**
 * 按当前判定快照幂等重述入口可见性（initActivityBar 与判定到达共用这一处，
 * 因此两种到达顺序不可能落到不同的活动条）。
 *
 * 判定未到（首帧 configData 尚未来）= 按编译期缺省落：featureFlags 的
 * friendsEnabled() 在 dev 树是「缺席即开放」、在 --strip-friends 产物里是常量
 * false ⇒ 个别实例的封存产物仍然一启动就是两颗，只有显式判定才会摘。
 */
function syncFriendEntries() {
  const on = friendGateDecision ?? friendsEnabled();
  if (on) mountFriendEntries();
  else detachFriendEntries();
}

/**
 * Set the count badge on an Activity Bar button (friends-messaging §4 L1/L1b).
 * 0 hides the badge; >99 shows "99+". The badge slot lives inside the button
 * markup (`<span class="activity-badge" hidden>`).
 * @param {string} buttonId
 * @param {number} count
 * @param {string} [ariaLabel] - full accessible label (already interpolated)
 */
export function setActivityBadge(buttonId, count, ariaLabel) {
  const btn = document.getElementById(buttonId);
  const badge = /** @type {HTMLElement|null} */ (btn ? btn.querySelector('.activity-badge') : null);
  if (!badge) return;
  const n = Math.max(0, Math.floor(Number(count) || 0));
  badge.hidden = n === 0;
  badge.textContent = n > 99 ? '99+' : String(n);
  if (ariaLabel !== undefined) badge.setAttribute('aria-label', n > 0 ? ariaLabel : '');
}

// ── Settings ─────────────────────────────────────────────
function bindSettingsButton() {
  const btn = document.getElementById('settings-btn');
  if (!btn) return;
  btn.addEventListener('click', () => {
    // Settings is a centered modal — click toggles it open/closed.
    if (isSettingsPanelActive()) {
      closeSettingsPanel();
    } else {
      // Opening settings used to be the update green-dot clear point — the dot
      // and its updateCheck.js chain are retired (auth-trim batch, 2026-10-20).
      openSettingsPanel();
    }
  });
}

/** Mirror the settings modal's open state onto the button highlight. */
function observeSettingsModal() {
  const btn = document.getElementById('settings-btn');
  const overlay = document.getElementById('settings-overlay');
  if (!btn || !overlay) return;
  const sync = () => btn.classList.toggle('active', overlay.classList.contains('on'));
  sync();
  new MutationObserver(sync).observe(overlay, { attributes: true, attributeFilter: ['class'] });
}

// ── Agents ───────────────────────────────────────────────
// Agents is a Canvas tab (same pattern as Teams/Flows). Its button click and
// pressed state are owned by canvas.js registerCanvasPanelButton (registered
// from agentManager.js) — the 4-state toggle machine shared with Teams/Flows.

// ── Avatar / login ───────────────────────────────────────
/**
 * The account entry — ONE function, so every entry point (Activity Bar avatar,
 * settings avatar entry, friends/messages logged-out empty states) behaves
 * identically and can never drift.
 *
 * 🔴 MUST run synchronously inside a real user-gesture click handler: the
 * logged-out branch reserves the login popup inside the caller's gesture stack.
 * A synthesized `el.click()` carries no transient user activation, so a real
 * browser popup-blocks the tab it opens (that is why the settings entry no
 * longer forwards a synthetic click — see bindSettingsAccountEntry).
 *
 * Logged out → the single click starts the PKCE flow (no second confirmation
 * step); logged in → open the account menu (in-app profile + sign out).
 *
 * 2026-11「退出登录没有入口」修复批（作者裁「只修退不出」）：已登录态原先一点
 * 就**直接打开**官网个人页。当批改为一个两选一菜单，退出登录是菜单里的
 * **第二枚键**（需明确点击两次：点头像 → 点「退出登录」）⇒ 不会误触。
 *
 * 2026-11-02 件四·身份卡本地化（作者令：「现在的设计是跳转到官网，但是我是要在这里
 * 直接修改」）—— 菜单里那条「打开个人页」从 `window.open(getProfileUrl())`
 * 改为打开 **App 内个人资料面**（settingsIdentity.js `openProfileFace`）；
 * 个人资料入口现在由应用内面板提供。
 * @param {Element|null} [anchorEl] 菜单锚点（调用者传入自己那个入口元素；
 *   缺省回退到活动条头像）。
 */
export function activateAccountEntry(anchorEl) {
  const st = getNeblinkState();
  if (st.pairing) return; // pairing in progress — ignore
  if (st.loggedIn) {
    // 设置页身份卡的头像点击 = 「直接换头像」（作者令 2026-11-02：「点击头像就是
    // 直接换头像进去就是自己的 profile 设置页」—— 头像本体走换头像流程，胶囊才是 profile 面）。
    // 只对**设置页那枚入口**生效：活动条头像仍是账号菜单（那里没有身份卡语境，且菜单里
    // 的「个人资料」已是 App 内面）。换头像函数返回 false = 该入口不在场⇒ 回退菜单。
    if (anchorEl instanceof Element && anchorEl.id === 'settings-avatar-entry' && openSettingsAvatarPicker()) {
      return;
    }
    // 2026-11-26 17:15 作者令（登录入口统一到官网登录卡）：账号菜单两枚键退役 ⇒
    // 已登录态一次点击 = 直接进 App 内个人资料面（`openProfileFace`，件四的既有链路）。
    // 「退出登录」键随之撤除：登出的权威面 = 个人主页设备清单的逐设备退出 /
    // 官网；本机 CLI 面仍有 `stand logout`（网关链 `openEndSessionHandoff` 本体未删）。
    openProfileFace();
    return;
  }
  // 未登录（登录架构批 2026-12-02）：同窗跳官网个人主页（作者口径：控制台零登录
  // UI、入口只有官网 —— 官网侧自带登录，官网登录完成后本机设备自动注册上线）。
  openOfficialProfile();
}

/**
 * 官网个人主页跳转（登录架构批 2026-12-02 取代 `openWebsiteLogin` 的官网 /login 新开窗）：
 * 同窗 `location.assign` + 判据/单飞在 officialSite.js 单点（隔离实例 / 旧网关不跳）。
 * `loginFlowGuardUntil` 护栏保留：非手势事件重复触发时压制在守卫窗内。
 */
export function openOfficialProfile() {
  if (Date.now() < loginFlowGuardUntil) return;
  loginFlowGuardUntil = Date.now() + LOGIN_FLOW_GUARD_MS;
  jumpOfficialProfile(/** @type {{enrollIsolated?: boolean}} */ (/** @type {unknown} */ (getNeblinkState())));
}

function bindAvatar() {
  const avatar = document.getElementById('activity-avatar');
  if (!avatar) return;
  // While the avatar shows the Agent face a click returns to the Agent instead of opening the account entry.
  avatar.addEventListener('click', () => {
    if (agentFaceReturn) agentFaceReturn();
    else activateAccountEntry(avatar);
  });
}

// ── Agent face ─────────────────────────────────────────────────────────────
// While a friend, group or device conversation is shown in the main chat area (messages/mainHost.js), the avatar flips
// from the account face to the Agent face; clicking it returns to the Agent. The face is a data attribute on the same
// button, so the account renderer above keeps working untouched.

/** @type {(() => void)|null} */
let agentFaceReturn = null;
/** @type {(() => void)|null} */
let unsubscribeAgentAvatar = null;
let flipTimer = 0;
let flipEndTimer = 0;
/** @type {((e: AnimationEvent) => void)|null} */
let flipEndHandler = null;
/** One card flip lasts this long (the CSS animation `nf-avatar-flip` runs for the same time); the face changes at half. */
const FLIP_MS = 280;

/** Stop the flip class: the animation is over, or a new face was asked for before it was. */
function endFlip(button) {
  window.clearTimeout(flipEndTimer);
  if (flipEndHandler) button.removeEventListener('animationend', flipEndHandler);
  flipEndHandler = null;
  button.classList.remove('is-flipping');
}
/** Title and label of the account face, put back when the avatar flips back. While the Agent face is shown the status
 *  refresh keeps `title` current here instead of writing the button. */
let accountFace = { title: '', label: /** @type {string|null} */ (null) };

/** Paint the Agent face: the Agent's own avatar, or the brand mark when it has none. */
function paintAgentFace(button) {
  let face = button.querySelector('.activity-avatar-agent');
  if (!face) {
    face = document.createElement('span');
    face.className = 'activity-avatar-agent';
    face.setAttribute('aria-hidden', 'true');
    button.appendChild(face);
  }
  const dataUrl = agentAvatarDataUrl();
  if (dataUrl) {
    const image = document.createElement('img');
    image.className = 'activity-avatar-agent-photo';
    image.alt = '';
    image.draggable = false;
    image.src = dataUrl;
    face.replaceChildren(image);
    return;
  }
  const picture = document.createElement('picture');
  const dark = document.createElement('source');
  dark.media = '(prefers-color-scheme: dark)';
  dark.srcset = brand.logoDarkUrl;
  const logo = document.createElement('img');
  logo.className = 'activity-avatar-agent-logo';
  logo.alt = '';
  logo.src = brand.logoUrl;
  picture.append(dark, logo);
  face.replaceChildren(picture);
}

/** @param {'account'|'agent'} face */
function setAvatarFace(face) {
  const button = document.getElementById('activity-avatar');
  if (!button) return;
  window.clearTimeout(flipTimer);
  const showing = button.dataset.face === 'agent' ? 'agent' : 'account';
  // The account's title and label are read now, before the flip replaces them half way through it.
  if (face === 'agent' && showing === 'account') accountFace = { title: button.title, label: button.getAttribute('aria-label') };
  const apply = () => {
    if (face === 'agent') {
      paintAgentFace(button);
      button.dataset.face = 'agent';
      button.setAttribute('aria-label', t('messages.backToAgent'));
      button.title = t('messages.backToAgent');
    } else {
      delete button.dataset.face;
      if (accountFace.label === null) button.removeAttribute('aria-label');
      else button.setAttribute('aria-label', accountFace.label);
      button.title = accountFace.title;
    }
  };
  endFlip(button);
  // Already showing that face: nothing to change (a flip that was on its way elsewhere is cancelled above).
  if (showing === face) return;
  const reduced = typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;
  if (reduced) { apply(); return; }
  // A short card flip: the face changes at its half-way point and the flip runs on to its end.
  button.classList.add('is-flipping');
  flipTimer = window.setTimeout(apply, FLIP_MS / 2);
  // The class goes when the animation has run to its end; the timer is only the way out if no animation ever runs.
  flipEndHandler = (e) => { if (e.target === button) endFlip(button); };
  button.addEventListener('animationend', flipEndHandler);
  flipEndTimer = window.setTimeout(() => endFlip(button), FLIP_MS + 200);
}

/**
 * Flip the avatar to the Agent face; a click runs `onReturn` instead of the account entry.
 * @param {() => void} onReturn
 */
export function flipAvatarToAgent(onReturn) {
  agentFaceReturn = onReturn;
  if (unsubscribeAgentAvatar) unsubscribeAgentAvatar();
  unsubscribeAgentAvatar = onAgentAvatarChange(() => {
    const button = document.getElementById('activity-avatar');
    if (button && button.dataset.face === 'agent') paintAgentFace(button);
  });
  setAvatarFace('agent');
}

/** Put the account face (and its click) back. */
export function restoreAvatarAccountFace() {
  agentFaceReturn = null;
  if (unsubscribeAgentAvatar) unsubscribeAgentAvatar();
  unsubscribeAgentAvatar = null;
  setAvatarFace('account');
}

/**
 * The settings page's avatar entry (second entry point, same behaviour).
 *
 * WHY delegation instead of a direct binding: sidebar.js renders
 * #settings-avatar-entry lazily (renderSettings), so the element does not exist
 * when this module initialises; and sidebar.js may not statically import this
 * module — `scripts/check-circular.mjs` fails any static sidebar <-> activityBar
 * cycle. The sanctioned escape hatch (dynamic import()) is unusable here: it
 * would move the popup reservation out of the gesture stack.
 * A document-level delegated listener keeps the popup reservation synchronous
 * inside the user's own click and follows re-renders for free.
 */
function bindSettingsAccountEntry() {
  document.addEventListener('click', (e) => {
    const target = e.target instanceof Element ? e.target : null;
    // 锚点 = 设置里那个头像入口本身。未登录 ⇒ 登录卡（与活动条头像同一肿）；
    // 已登录 ⇒ 「直接换头像」（件四，只对本入口生效；见 activateAccountEntry）。
    const entry = target ? target.closest('#settings-avatar-entry') : null;
    if (entry) activateAccountEntry(entry);
  });
}

/**
 * 登录入口单点（登录架构批 2026-12-02，C1 删净后的形态）：控制台**零登录 UI** ——
 * 控制台自己的登录卡（PKCE 发起/轮询，`showLoginCard`）连同其机器整段退役，本入口
 * 与全部调用方（活动条头像、面板未登录态、手机层、`fm-auth-required` 监听）一律
 * **同窗跳官网个人主页**（`openOfficialProfile`；官网侧自带登录，完成后经
 * /portal 回控制台）。签名不变（`opts` 被忽略），调用方零改动。
 *
 * 护栏语义逐字保留：`opts.auto === true`（非手势事件）受 `loginFlowGuardUntil`
 * 压制 —— 一次失败回合至多一次导航，绝不刷屏。
 */
export function openLoginModal(opts = {}) {
  showLoginModal(opts);
}


/** Repeat guard for the AUTO-started login flow (2026-09-15 OIDC fix).
 *
 * Defect it closes: `friendsApi.js` dispatches `fm-auth-required` on every
 * friendship 401/403 (two call sites) and both handlers call
 * `openLoginModal()`. Every one of those used to reserve a popup and start a
 * FULL PKCE flow, so an auth-failure burst opened one OAuth window after
 * another, each landing on the loopback callback page — the "switch account
 * keeps reopening http://127.0.0.1:<port>/auth/callback?code=…" symptom.
 *
 * Semantics: at most one AUTO jump per guard window; a repeat is a no-op that
 * leaves the visible surfaces (panel empty states) as the manual retry face —
 * the failure is still surfaced, never silently swallowed. User gestures are
 * not rate-limited — only `openLoginModal({auto:true})` callers consult this. */
const LOGIN_FLOW_GUARD_MS = 15000;
let loginFlowGuardUntil = 0;


/**
 * 登录入口（登录架构批 2026-12-02）：同窗跳官网个人主页（跳转单点 =
 * officialSite.js `jumpOfficialProfile`，隔离闸判据在彼处：旧网关/测试桩/
 * 隔离实例 ⇒ 不跳）。导出面（顶栏批 2026-10-31）语义不变：手机层与 Activity Bar
 * 同一入口，禁第二份登录实现。
 */
export function showLoginModal(_opts = {}) {
  openOfficialProfile();
}


// ── State refresh → avatar styling ───────────────────────
// Dual-state decision (photo vs logo) + the failed-URL latch live in
// neblink.js (avatarViewState / noteAvatarFailure) — shared with the settings
// page avatar section so both entries can never drift apart.

async function refresh() {
  await fetchNeblinkStatus();
  renderAvatar();
}

function renderAvatar() {
  const avatar = document.getElementById('activity-avatar');
  if (!avatar) return;
  const st = getNeblinkState();
  const { url: validAvatarUrl, showPhoto } = avatarViewState();
  const logoEl = avatar.querySelector('.activity-avatar-logo');
  const photoEl = /** @type {HTMLElement|null} */ (avatar.querySelector('.activity-avatar-photo'));
  const letterEl = /** @type {HTMLElement|null} */ (avatar.querySelector('.activity-avatar-letter'));

  if (photoEl) {
    // Slot paint is shared with the settings account area and gated on the
    // photo being paintable (neblink.js paintAvatarSlot, 2026-09-15 flicker fix).
    paintAvatarSlot(photoEl, logoEl, validAvatarUrl, showPhoto, () => {
      noteAvatarFailure(validAvatarUrl); // latch: stop re-showing the broken image
      photoEl.hidden = true;
      if (logoEl) (/** @type {HTMLElement} */ (logoEl)).hidden = false;
    });
  } else if (logoEl) {
    (/** @type {HTMLElement} */ (logoEl)).hidden = showPhoto;
  }
  if (letterEl) letterEl.hidden = true; // account avatar replaces the letter

  // ── Logged-out slot form = the pre-existing dimmed logo (2026-09-16 回退) ──
  // 作者 2026-09-16 11:55 方向纠正（逐字）：「这个大绿色按钮是什么意思，我要让优化
  // 的是那个登陆的按钮，这个绿色的位置回到以前的logo。」
  // ⇒ 本槽位不再套主键皮（`logged-out` / `cfg-btn-primary` 两处 class 与
  //   `ensureLoginGlyph` 字形同批摘除，`sapphire.css` 侧的 `#activity-avatar
  //   .logged-out` 块与 `.login-glyph` 规则一并删除）。
  // ⇒ 未登录态 = `nav.css` 的既有基线（36px 圆 + 24px 灰化 logo，零本文件声明）；
  //   登录键族的真正交付面 = `.fm-login-btn`（消息 / 联系人未登录空态 + 两处重新
  //   登录键），由 `sapphire.css` 登录键族块承接。
  // 🔴 本槽位零改面：结构（photo / logo / letter 三节点 + paintAvatarSlot 门控）
  //   与 `paired` / `pairing` / `title` 全部保持原样。

  // State styling: paired (logged in) / pairing.
  avatar.classList.toggle('paired', !!st.loggedIn);
  avatar.classList.toggle('pairing', !!st.pairing);

  // Tooltip via i18n (this used to write Chinese literals, clobbering the
  // `activity-avatar → activity.login` mapping in i18n.js on every 10s refresh).
  const accountTitle = st.pairing
    ? t('activity.pairing')
    : (st.loggedIn ? t('activity.profile') : t('activity.login'));
  // While the Agent face is shown the tooltip says where a click goes; the account's own waits for the way back.
  if (avatar.dataset.face === 'agent') accountFace.title = accountTitle;
  else avatar.title = accountTitle;
}
