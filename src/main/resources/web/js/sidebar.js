// sidebar.js — Left panel management: nav tabs, agent list, settings, session sidebar

import state, { getLsSessionsKey, getLsDraftsKey, uiBridge } from './state.js';
import { brand, getHomeUrl, HOME_URL } from './brand.js';
import { key } from './branding.js';
import { deviceScopedKey } from './deviceScope.js';
import { clearBotUnread, getBotSessionUnreadCount, isBotOrTempSessionId, isBotSessionFocused } from './botUnread.js';
import { captureMainUnreadOnOpen } from './utils.js';
import { getDraft, setDraft, clearDraft, draftKeyForSession, formatDraftPreview } from './input/draftStore.js';
import { setComposerText } from './input/autosize.js';
import { unarchiveBotSession, syncBotArchivedFromSessions, persistBotSessionArchive } from './components/convSwipeActions.js';
import { EVENTS } from './events.js';
import { sendTrackedGetHistory } from './chat/historyPagination.js';
import {
  cleanVersion,
  autoCheckOnSettingsOpen,
  renderAboutUpdateRows,
  bindAboutUpdateEvents,
} from './updateCheck.js';

/** 消息展示两开关的**缺省 = 关**读取口（作者令 2026-11-26 18:40 网页控制台，逐字：
 *  「消息展示的事件注入消息和过程性文本要默认关闭」）。
 *
 *  语义（本函数是唯一读口，:9/:10 的 class 切换与设置面开关初态都从这里取）：
 *    · 显式存过「开」('1')      → true（老用户的显式开启保持开）
 *    · 显式存过「关」('0')      → false（老用户的显式关闭保持关）
 *    · 无值 / 存取不可用 / 其它 → false（**缺省关闭**——本次改动唯一变更点）
 *
 *  存量兼容说明：历史写入只有 '1'（开）/ '0'（关）两种字符串（写入口见下方
 *  `localStorage.setItem(key(storage), enabled ? '1' : '0')`），因此「只认 '1' 为开」
 *  与旧值一一对应，不会把谁的显式设置翻面；改变的只是「从没动过开关」的那一档
 *  —— 旧行为显示、新行为隐藏，正是作者要的那一条。
 *  @param {string} storage 'mainBlueMessages' | 'mainNonReport' */
function mainDisplayOn(storage) {
  try { return localStorage.getItem(key(storage)) === '1'; } catch { return false; }
}

function applyMainDisplayPreferences() {
  try {
    // hide 类 = 「关」；缺省（无值）现在也归关，故两条 class 都按 !on 发。
    document.documentElement.classList.toggle('nf-hide-main-blue', !mainDisplayOn('mainBlueMessages'));
    document.documentElement.classList.toggle('nf-hide-main-non-report', !mainDisplayOn('mainNonReport'));
  } catch { /* Local storage may be unavailable. */ }
}
applyMainDisplayPreferences();
import { sendWs, onMessage } from './ws.js';
// Lazy wrapper - P2-4 cycle cut (sidebar <-> modal): modal.js statically
// imports sidebar.js, so this module must not statically import modal.js.
function showBatchDeleteModalLazy() {
  import('./modal.js').then(({ showBatchDeleteModal }) => showBatchDeleteModal());
}
import { renderMarkdownWithMath, smartScroll, stopSpinner, createIconsIn, statusIcon, syncScrollPill } from './utils.js';
import { syncNotificationsForSession } from './notificationBanner.js';
import { syncAskPlacement } from './askPending.js';
import { applyReplayFace } from './outputTag.js';
import { finishAgent, setStatus, renderToolPending, cancelThinkingRAF, bindCollapsibleToggle } from './chat.js';
import { restoreFromStorage, loadMsgs } from './persistence.js';
import { renderTodoTaskList } from './todoFace.js';
import { clearMemoryCache } from './memory.js';
import { chatViews, setActiveView, activeView } from './chatView.js';
import { emit } from './events.js';
import { cleanupCardIframes, resetCardAccumulator } from './cardRegistry.js';
import { replayHistoryPageInitialLoad } from './chat/historyReplay.js';
import { getCachedSessionHistory, getCachedSessionHistoryAsync, saveSessionScrollState, evictSessionHistoryCache, getLocalBotHistoryPage } from './chat/sessionHistoryCache.js';
import { hideHistoryLoader } from './main/historyIndicators.js';
import { pauseSessionPrefetch } from './chat/sessionPrefetch.js';
import { t, getLocale, setLocale, getAvailableLocales } from './i18n.js';
// neblink 设置页取数/绑定面（`fetchNeblinkStatus` / `neblinkSettingsHTML` /
// `accountCardHTML` / `bindNeblinkEvents`）随账户栏整件退役（2026-11-18 16:36 作者令）
// —— 设置页不再持有任何 neblink 读数面或事件绑定；账号/设备面的取数各自归
// `neblink.js` 的其它消费方（工作台 hero / 个人主页 / 联系人面板）。
// settingsIdentity.js 的设置页身份卡入口（`settingsIdentityCardHTML` /
// `paintSettingsIdentity`）同样无调用点：身份与头像的权威展示已迁工作台 hero
// （account-hero-dedupe 批 2026-11-07）；本文件身份面零残留。
// settings-ios-rows 批（2026-11-06 作者令）：设置页行/卡/chevron/动作钮的结构单点。
import { setCard, setGroup, setNavRow, setRow } from './settingsRows.js';
// 统一图标钮批（2026-11-26 18:40 作者令「为什么重置按钮有些不统一」）：设置面的
// 重置/删除键不再自选图形（重置曾是纯文字、段删除曾是一个 `×` 字符），一律经
// js/iconButtons.js 的语义键取图标——与面板行右槽的恢复/删除圆钮同一张表。
import { nfIconHtml } from './iconButtons.js';
// updateCheck.js（更新检查/更新执行链）已随 auth-trim 批（2026-10-20 作者令）整体删除：
// 设置页「更新」功能退役，未来由官网统一检测更新取代。重启面（restartStatus/
// restartResult 帧消费）曾迁到本文件模块级；settings-ios-rows 批（2026-11-06）随
// 「重启服务」入口整件移除而一并删除（见 bindSettingsEvents 内注释）。
import { toggleHTML, setToggleState } from './toggle.js';
// 时间滚轮选择器（time-wheel-picker 实施批 2026-11-03，作者令 22:16/22:20）：
// 冻结时段 = 原子段字段（整段一颗触发钮），交互单源 = js/timeWheel.js。
import { HHMM_RE, toMin, rangeTriggerHTML, paintRangeTrigger, attachTimeTriggers } from './timeWheel.js';
import { authHeaders } from './flowHelpers.js';
import { renderMigrationSection, refreshMigrationStatus, bindMigrationEvents } from './migrationPanel.js';
import { preloadModelCapabilities, renderVisionBadge } from './modelCapabilities.js';
import { renderAppearanceSection, bindAppearanceEvents } from './orbSettingsUI.js';
// 骨架卡（audit ②27，2026-10-25）：初次进会话（历史未加载完）的 loading 占位泡。
import { showHistoryLoader } from './main/historyIndicators.js';
// ⑤ 中文输入收归（作者裁定 2026-09-12）：组字判定唯一来源 = imeGuard.js。
import { bindImeGuard, isImeComposing } from './imeGuard.js';
import { withFocusKey, pushLayer, popLayer } from './focusTrap.js';
// Root agent's DISPLAY name — the single read point shared with onboarding /
// micOrb / chat / modelPanel (leaf module; no cycle risk).
import { rootDisplayName, isRootNamed, agentDisplayName, ROOT_AGENT_KEY } from './rootName.js';
// 文件缓存设置行（M2 · 设计 v1 §6.4/§7 表5）：占用读数/清空 seam 单源 = nfFileCache.js。
// 依赖纪律安全：nfFileCache 只 import state.js/branding.js（后者为叶子），本边不成环。
import { nfCacheStats, nfCacheReset } from './nfFileCache.js';
import { webSearchSettingsHTML, initWebSearchSettings } from './sidebar/webSearchSettings.js';
// uifix3 ② (2026-10-06 21:36 author order): the provider model-list probe is
// SHARED with the onboarding model question — implementation lives in
// providerModels.js (moved verbatim from here), one probe, no second copy.
// 合流落位：探针在本文件零消费点（唯一调用点 wireProviderModelFetch 随 Provider 界面族
// 迁 ./sidebar/providersUi.js，该件已自 ../providerModels.js 单源 import）⇒ 本文件
// 不再空挂该 import（A 侧单源语义由 providersUi.js 承接，零丢失）。

// sidebar.js 拆分(FE组件化批次二 2026-09-27):三簇实现迁至 js/sidebar/ 子模块 —
// Provider 界面族(providersUi.js)、Rules + PathPicker 模态(pathRules.js)。
// (预设管理 UI presetsAdmin.js 已随 A 线退役 presets.js 一并删除,合并 2026-10-02。)
// 本文件保持单向 import(子模块不得反向 import
// sidebar.js),公共导出面(批次前 41 符号)经下方 `export ... from` 显式转发,
// 外部 import 方零改动。
import { escapeHtml } from './sidebar/providersUi.js';
// 服务商面板（provider-add-tabs 批 2026-11-06 作者令「添加服务商统一成标签切换
// 类型 + 单一服务商面板」）：LLM / 生图 / JeV 三类服务商从此只有**一个面** ——
// 类型标签 + 一张列表 + 一套表单骨架全部在 sidebar/providerPanel.js（本文件只
// 挂宿主节点 + 调一次 bindProviderPanel）。旧的 Jev / 生图两节与本文件内联的
// LLM 列表/新增绑定整件退役（零空壳、零并存）。
import { bindProviderPanel, PROVIDER_PANEL_HOST_ID } from './sidebar/providerPanel.js';
// 同批②：设置页「模型回退链」节——/model 面板的回退链编辑器原样再放一份，
// 内容面/状态/保存通道与面板同源（modelPanel.js 单点实现）。
import { mountModelChainSection } from './modelPanel.js';
// 连接性测试钮已随 settings-panel-fourfix 批 ②件（2026-10-29 作者令「连接性
// 测试按钮应放到 LLM provider 配置页面里」）迁入 provider 编辑弹窗——设置页
// provider 卡模型行不再携带测试钮；模块 = sidebar/modelTestButton.js（弹窗面
// 自行 import）。
export { saveNewProvider, validateContextWindow, CTX_WINDOW_HARD_CEILING } from './sidebar/providersUi.js';
import { openRulesEditor, openPathPicker, injectRenderSessionSidebar } from './sidebar/pathRules.js';
export { handleRulesData, handleRulesSaved, handleRulesDeleted, initRulesModal, openPathPicker, openPathPickerCallback, handleBrowseResult, initPathPicker } from './sidebar/pathRules.js';
// pathRules 的 handleRulesSaved/handleRulesDeleted 需重渲会话侧栏(该段留守本
// 文件):模块求值即注入,函数声明提升保证 renderSessionSidebar 此处已可引用。
injectRenderSessionSidebar(renderSessionSidebar);

// 2026-09-03 作者裁定：光球（micOrb）按预设驱动，设置页隐藏光球配置区。
// 仅 UI 门控——orbSettingsUI/orbPresets/micOrb 代码与配置读取逻辑全部保留，
// 用户本地已存自定义配置照常生效；翻回 true 即恢复配置区。
const ORB_SETTINGS_VISIBLE = false;

// ---------- Active Folder (VSCode-style) ----------
export function setActiveFolder(folderId) {
  state.activeFolderId = folderId;
  // Update UI highlight
  document.querySelectorAll('.folder-item').forEach(el => {
    el.classList.toggle('active', (/** @type {HTMLElement} */ (el)).dataset.folderId === folderId);
  });
}

export function clearActiveFolder() {
  state.activeFolderId = null;
  document.querySelectorAll('.folder-item.active').forEach(el => el.classList.remove('active'));
}

// ---------- Panel Switching ----------
// Only one sidebar panel remains (Sessions/Explorer). Settings is a modal;
// Agents is a Canvas tab.
export function showPanel(tab) {
  document.querySelectorAll('.panel').forEach(p => p.classList.remove('active'));
  const panel = document.getElementById('panel-' + tab);
  if (panel) panel.classList.add('active');
}

/**
 * Open the Settings modal: show the centered overlay, fetch fresh config,
 * and render. Shared by the Activity Bar settings button.
 */
export function openSettingsPanel(opts = {}) {
  const ov = document.getElementById('settings-overlay');
  const expandProviders = !!(opts && opts.expandProviders);
  const expandModels = !!(opts && opts.expandModels);
  window.__settingsDisclosure = { providers: expandProviders, models: expandModels };
  syncSettingsBrandHome();
  ov?.classList.add('on');
  // B4：设置面板入层栈（本壳有 6 个打开入口：活动栏 / 命令面板 / 会话头 / 移动层，
  // 全部汇到本函数 ⇒ 单点接线）。Esc 仍由本模块既有 document keydown 收口。
  if (ov) pushLayer(ov, { name: 'settings' });
  sendWs({type: 'getConfig'});
  sendWs({type: 'getToolResultTtl'}); // #341: fresh TTL echo every open
  renderSettings();
  autoCheckOnSettingsOpen();
  refreshMigrationStatus(() => { if (isSettingsPanelActive()) renderSettings(); });
  if (expandProviders || expandModels) {
    requestAnimationFrame(() => {
      const target = document.querySelector(
        expandProviders
          ? '#settings-content [data-settings-disclosure="providers"]'
          : '#settings-content [data-settings-disclosure="models"]'
      );
      if (target && typeof target.scrollIntoView === 'function') {
        target.scrollIntoView({ behavior: 'smooth', block: 'start' });
      }
    });
  }
}

/** Close the Settings modal. */
export function closeSettingsPanel() {
  const ov = document.getElementById('settings-overlay');
  window.__settingsDisclosure = { providers: false, models: false };
  if (ov) popLayer(ov); // B4：出栈 + 回焦
  ov?.classList.remove('on');
  scheduleDraft = null;   // #334: closing the panel discards unsaved edits
}

/** Return whether the settings modal is currently shown. */
export function isSettingsPanelActive() {
  const overlay = document.getElementById('settings-overlay');
  return !!overlay && overlay.classList.contains('on');
}

// ---------- Session Switching ----------

/** Switch the main panel to display a different session. */
export function switchToSession(sessionId) {
  if (!sessionId) return;
  // Selecting an Agent session, the current one included, is a request to see the Agent: a conversation shown in the
  // main area gives way.
  emit(window, 'AGENT_VIEW_REQUESTED', { sessionId });

  // Same-session: just clear unread and scroll to bottom
  if (sessionId === state.activeSessionId) {
    state.unreadSessions.delete(sessionId);
    state.markedUnreadSessions.delete(sessionId);
    clearBotUnread(sessionId);
    persistUnread();
    persistMarkedUnread();
    updateSessionStatus(sessionId);
    renderSessionSidebar(state.sessions, state.activeSessionId);
    if (chatViews.primary?.dom?.chat) {
      chatViews.primary.dom.chat.scrollTop = chatViews.primary.dom.chat.scrollHeight;
    }
    return;
  }

  // Different session: save draft & scroll, switch, reset
  const prevId = state.activeSessionId;
  saveSessionScrollState(prevId, chatViews.primary?.dom?.chat);
  state.activeSessionId = sessionId;
  setActiveView(chatViews.primary);
  saveInputDraft(prevId);
  resetChatForActiveSession();
  window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId } }));
  restoreInputDraft(sessionId);
  clearMemoryCache();
  // Card iframes die with the previous session's chat DOM — their pending
  // interaction accumulations are unreachable orphans (D5, mem-diag 20260907).
  resetCardAccumulator();

  // Restore folder context: highlight the session's parent folder
  const session = (state.sessions || []).find(s => s.id === sessionId);
  if (session?.folderId) {
    setActiveFolder(session.folderId);
  } else {
    clearActiveFolder();
  }

  // Clear unread for the newly active session
  captureMainUnreadOnOpen(sessionId, getBotSessionUnreadCount(sessionId));
  state.unreadSessions.delete(sessionId);
  state.markedUnreadSessions.delete(sessionId);
  clearBotUnread(sessionId);
  persistUnread();
  persistMarkedUnread();
  updateSessionStatus(sessionId);

  renderSessionSidebar(state.sessions, sessionId);
  // Sync header indicators
  if (typeof state.updateBgTasksUI === 'function') state.updateBgTasksUI();
  if (typeof state.updateBgAgentIndicator === 'function') state.updateBgAgentIndicator();
  if (typeof state.updateBypassToggle === 'function') state.updateBypassToggle(chatViews.primary);
  // Close plan canvas if bound to a different session
  if (typeof state.onPlanSessionChange === 'function') state.onPlanSessionChange(sessionId);
}

function syncSettingsBrandHome() {
  const brandHome = document.getElementById('settings-brand-home');
  if (!(brandHome instanceof HTMLAnchorElement)) return;
  brandHome.href = getHomeUrl() || HOME_URL;
  const label = `${brand.productName} · ${t('activity.openOfficialSite')}`;
  brandHome.title = label;
  brandHome.setAttribute('aria-label', label);
  const lightImg = brandHome.querySelector('.settings-brand-logo-light');
  if (lightImg instanceof HTMLImageElement && brand.logoUrl) lightImg.src = brand.logoUrl;
  const darkImg = brandHome.querySelector('.settings-brand-logo-dark');
  if (darkImg instanceof HTMLImageElement && (brand.logoDarkUrl || brand.logoUrl)) {
    darkImg.src = brand.logoDarkUrl || brand.logoUrl || '';
  }
}

export function initNavTabs() {
  // Settings lives in a centered modal (opened from the Activity Bar via
  // openSettingsPanel). Wire its close affordances here.
  const overlay = document.getElementById('settings-overlay');
  syncSettingsBrandHome();
  document.getElementById('settings-modal-close')?.addEventListener('click', closeSettingsPanel);
  overlay?.addEventListener('click', (e) => {
    if (e.target === overlay) closeSettingsPanel();
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && isSettingsPanelActive()) closeSettingsPanel();
  });
}

// ---------- Agent icons in Nav Bar ----------
/** DISPLAY name of an agent by mechanism name — delegates to the SINGLE display
 *  read point (rootName.js#agentDisplayName), so the root agent renders the
 *  user's chosen name (generic appellation while unnamed — never the mechanism
 *  key) and background agents render their own name. Judgement keys
 *  (`a.name === ROOT_AGENT_KEY` below) stay untouched — display only. */
function agentDisplayLabel(agentName) {
  return agentDisplayName(agentName);
}

export function renderAgentList() {
  const list = document.getElementById('nav-agent-list');
  if (!list) return;
  list.innerHTML = '';
  // ⑧ root agent (orchestrator) pinned first with a separator before the rest
  // (entity-icons-visual-spec §3.3). It always renders the orbit icon —
  // its identity marker must stay stable, so custom avatars are ignored.
  const ordered = [...state.agentsData].sort((a, b) =>
    (b.name === ROOT_AGENT_KEY ? 1 : 0) - (a.name === ROOT_AGENT_KEY ? 1 : 0));
  ordered.forEach((a, idx) => {
    const isNebula = a.name === ROOT_AGENT_KEY;
    const el = document.createElement('div');
    const isActive = state.selectedAgent === a.name;
    el.className = 'nav-agent' + (isActive ? ' active' : '') + (isNebula ? ' nav-agent-orchestrator' : '');
    const avatar = a.avatar || '';
    // Display name = the single read point (named root → its name; unnamed root →
    // generic appellation; every other agent → its own name).
    const displayName = agentDisplayLabel(a.name);
    el.dataset.name = a.name;
    el.title = displayName;
    const iconHtml = isNebula
      ? `<span class="nav-agent-icon"><i data-lucide="orbit"></i></span>`
      : avatar
        ? `<span class="nav-agent-icon">${avatar}</span>`
        : `<span class="nav-agent-icon agent-letter-icon">${escapeHtml(displayName.charAt(0).toUpperCase())}</span>`;
    el.innerHTML = `${iconHtml}<span class="nav-agent-label">${escapeHtml(displayName.slice(0, 6))}</span>`;
    el.addEventListener('click', () => selectAgent(a.name));
    el.addEventListener('contextmenu', (e) => {
      e.preventDefault();
      sendWs({type: 'getAgentSystemPrompt', name: a.name});
    });
    list.appendChild(el);
    // Separator right after the orchestrator (only when agents follow)
    if (isNebula && ordered.length > 1) {
      const sep = document.createElement('div');
      sep.className = 'nav-agent-separator';
      list.appendChild(sep);
    }
  });
  createIconsIn(list);
  computeAgentStates();
}

// ---------- Agent State Animations ----------

/** Apply a visual state class to an agent nav element. */
function applyAgentState(agentName, stateClass) {
  const el = document.querySelector(`#nav-agent-list .nav-agent[data-name="${agentName}"]`);
  if (!el) return;
  el.classList.remove('state-working', 'state-waiting', 'state-compressing', 'state-complete');
  if (stateClass !== 'idle') {
    el.classList.add('state-' + stateClass);
  }
}

/**
 * Recompute aggregate state for each agent based on all their sessions.
 * Priority order: waiting (attention) > working (busy) > compressing > idle.
 * Detects busy→idle transitions and triggers a brief 'complete' animation.
 */
export function computeAgentStates() {
  // Use sessionAgentMap (contains ALL sessions) instead of state.sessions (filtered by selectedAgent)
  const agentSessionIds = {};
  Object.entries(state.sessionAgentMap).forEach(([sid, agent]) => {
    if (!agentSessionIds[agent]) agentSessionIds[agent] = [];
    agentSessionIds[agent].push(sid);
  });

  // Ensure agents with no sessions still get 'idle'
  state.agentsData.forEach(a => {
    if (!agentSessionIds[a.name]) agentSessionIds[a.name] = [];
  });

  const newStates = {};

  Object.keys(agentSessionIds).forEach(agent => {
    const sids = agentSessionIds[agent];
    let hasAttention = false;
    let hasBusy = false;
    let hasCompacting = false;

    sids.forEach(sid => {
      if (state.attentionSessions.has(sid)) hasAttention = true;
      if (state.busySessionIds.has(sid)) hasBusy = true;
      if (state.compactingSessionIds.has(sid)) hasCompacting = true;
    });

    // Priority: attention > busy > compacting > idle
    if (hasAttention) {
      newStates[agent] = 'waiting';
    } else if (hasBusy) {
      newStates[agent] = 'working';
    } else if (hasCompacting) {
      newStates[agent] = 'compressing';
    } else {
      newStates[agent] = 'idle';
    }

    // Detect complete transition: was working, now idle
    const prevState = state.agentStates[agent];
    if (prevState === 'working' && newStates[agent] === 'idle') {
      newStates[agent] = 'complete';
      // Clear any existing timer
      if (state.agentStateTimers[agent]) {
        clearTimeout(state.agentStateTimers[agent]);
      }
      // Schedule return to idle after animation completes
      state.agentStateTimers[agent] = setTimeout(() => {
        applyAgentState(agent, 'idle');
        state.agentStates[agent] = 'idle';
      }, 600);
    }
  });

  // Apply state changes
  Object.keys(newStates).forEach(agent => {
    if (state.agentStates[agent] !== newStates[agent] || newStates[agent] === 'complete') {
      state.agentStates[agent] = newStates[agent];
      applyAgentState(agent, newStates[agent]);
    }
  });
}

/** Select an agent and load its sessions. */
export function selectAgent(agentName, { skipFetch = false } = {}) {
  const isSame = state.selectedAgent === agentName;
  if (isSame) return;
  // Agent tab switches only filter the sidebar list.
  state.selectedAgent = agentName;
  // Clear unread count for this agent
  const prevCount = state.agentUnreadCounts[agentName] || 0;
  if (prevCount > 0) {
    state.agentUnreadCounts[agentName] = 0;
    const el = document.querySelector(`#nav-agent-list .nav-agent[data-name="${agentName}"]`);
    if (el) { const dot = el.querySelector('.agent-notif-dot'); if (dot) dot.remove(); }
  }
  // Update nav bar active state
  document.querySelectorAll('#nav-agent-list .nav-agent').forEach(el => {
    el.classList.toggle('active', (/** @type {HTMLElement} */ (el)).dataset.name === agentName);
  });
  // Exit batch mode and clear active folder when switching agents
  if (state.selectedSessionIds.size > 0) exitBatchMode();
  clearActiveFolder();
  // Load sessions for this agent (skipped on initial auto-select when sessionList already arrived)
  if (!skipFetch) sendWs({type: 'listAgentSessions', name: agentName});
}

// ---------- Settings Panel ----------
/**
 * Freeze-time (work-schedule) settings block — the toggle row + the segment
 * editor. Renders `scheduleDraft ?? state.workSchedule` — the local edit draft
 * takes precedence over the server echo while the user is editing. F2: first
 * enable with no saved segments defaults to one 09:00-12:00 segment.
 *
 * SEMANTICS (user ruling 2026-08-19 23:16): the config is the FREEZE window
 * (non-work hours) — a BLACKLIST. Agents park INSIDE these intervals and work
 * outside them. Segments may cross midnight (start > end, e.g. 23:00-08:00 =
 * frozen overnight); start == end is rejected (zero-length freeze window).
 *
 * EXPLICIT SAVE (user ruling 2026-08-20 #334): while the user is editing, every
 * interaction (toggle / add / remove / time input) only mutates this local
 * draft — NOTHING is sent to the server until the explicit Save button. The
 * freeze engine reads state.workSchedule (server truth), so an editing
 * mid-state can never trigger a freeze. The draft survives renderSettings()
 * re-runs (serverConfig echoes for unrelated settings would otherwise wipe
 * in-progress edits); closing the panel discards it (same as the STT config:
 * unsaved typing does not persist). null = no edits in flight → render the
 * server state.
 */
let scheduleDraft = null;

/** Snapshot the current editor state into the draft (local only, no wire). */
function markScheduleDirty() {
  const enabled = document.getElementById('toggle-schedule')?.classList.contains('on') ?? false;
  scheduleDraft = { enabled, segments: collectSegments() };
  updateScheduleActionRow();
}

/** Show/hide the save/reset action row + "unsaved edits" hint. The action row
 *  stays visible whenever a draft exists — even when the schedule was toggled
 *  OFF while dirty, so the user can still commit (Save) or abandon (Reset) the
 *  disable. */
function updateScheduleActionRow() {
  const dirty = scheduleDraft !== null;
  const row = document.getElementById('schedule-actions');
  const hint = document.getElementById('schedule-dirty-hint');
  if (row) row.style.display = dirty ? 'flex' : 'none';
  if (hint) hint.style.display = dirty ? 'block' : 'none';
}

function renderWorkScheduleSection() {
  const serverWs = state.workSchedule && typeof state.workSchedule === 'object'
    ? state.workSchedule : { enabled: false, segments: [] };
  const ws = scheduleDraft ?? serverWs;
  const enabled = !!ws.enabled;
  const segs = Array.isArray(ws.segments) ? ws.segments : [];
  const segRows = segs.map((s, i) => buildSegmentRowHtml(s, i)).join('');
  return `
    ${setRow({
      title: t('settings.workSchedule'),
      control: toggleHTML({ on: enabled, id: 'toggle-schedule', label: t('settings.workSchedule') }),
    })}
    <div id="schedule-editor" class="set-sub" style="display:${enabled ? 'block' : 'none'};">
      <div class="segment-list" id="segment-list">${segRows}</div>
      <button class="cfg-btn cfg-btn-add set-btn set-btn-block" id="btn-add-segment">${t('settings.addSegment')}</button>
      <div class="set-row-hint">${t('settings.workScheduleOnHint')}</div>
    </div>
    <!-- Dirty hint + action row live OUTSIDE #schedule-editor so they stay
         visible even when the editor is display:none — a toggled-OFF draft
         must remain committable (Save) / abandonable (Reset). The segments
         themselves stay in the DOM (renderScheduleEditorRows rebuilds from
         the draft on re-enable), so nothing is cleared on toggle-off. -->
    <div class="set-row-hint" id="schedule-dirty-hint" style="display:${scheduleDraft !== null ? 'block' : 'none'}">${t('settings.scheduleDirtyHint')}</div>
    <div class="set-actions" style="display:${scheduleDraft !== null ? 'flex' : 'none'}" id="schedule-actions">
      <button class="cfg-btn cfg-btn-primary set-btn" id="btn-save-schedule">${t('settings.scheduleSave')}</button>
      <button class="cfg-btn set-btn nf-ic-labeled" id="btn-reset-schedule" data-nf-ic="reset"
        aria-label="${t('settings.scheduleReset')}" title="${t('settings.scheduleReset')}">${nfIconHtml('reset', 16)}${t('settings.scheduleReset')}</button>
    </div>
    <div class="set-row-hint" id="schedule-off-hint" style="display:${enabled ? 'none' : 'block'}">${t('settings.workScheduleOffHint')}</div>`;
}

/**
 * One segment row — 原子段字段（整段「09:00-12:00」一颗触发钮，作者令 2026-11-01 16:46
 * 「8:00-12:00 应该是一个整体」）+ remove。跨零点的行内 sapphire 徽标保留
 * （start > end = 冻结窗跨入次日，黑名单语义）。交互组件单源 = js/timeWheel.js。
 */
function buildSegmentRowHtml(s, i) {
  const start = HHMM_RE.test(s.start) ? s.start : '09:00';
  const end = HHMM_RE.test(s.end) ? s.end : '12:00';
  const crossMidnight = toMin(start) > toMin(end);
  return `
    <div class="segment-row" data-seg-index="${i}">
      <span class="seg-label">${t('settings.segmentLabel', { n: i + 1 })}</span>
      ${rangeTriggerHTML({ start, end, label: t('settings.segmentEdit'), presets: 'freeze' })}
      ${crossMidnight ? `<span class="seg-cross-midnight">${t('settings.segmentCrossMidnight')}</span>` : ''}
      <button class="nf-ic-btn seg-remove" data-nf-ic="delete" title="${t('settings.removeSegment')}" aria-label="${t('settings.removeSegment')}">${nfIconHtml('delete')}</button>
    </div>`;
}

/**
 * STT (speech-to-text) settings block — collapsed "advanced" panel (user
 * ruling 2026-08-20: the free browser path is the default, STT is advanced).
 * Echoes state.stt (serverConfig). The apiKey is NEVER echoed back (backend
 * contract: serverConfig.stt = {sttConfigured, endpoint?, model?} only), so
 * the password input starts empty on every render — a "已配置" badge +
 * masked placeholder carry the configured state instead. Saving sends exactly
 * what is typed (empty apiKey = omit the field, keep the stored key); the
 * clear button sends all-empty = clear config (back to the free browser path).
 */

/** Session-memory expand state: reopening settings within the same session
 *  keeps the panel open; a fresh session starts collapsed (advanced option —
 *  not persisted to storage on purpose). */
let sttAdvanceExpanded = false;
let messageDisplayExpanded = false;

/** Tool result TTL panel — same session-memory collapse semantics as STT
 *  advance (#341): collapsed by default, expanded state survives re-renders
 *  but not fresh sessions. */
let ttlAdvanceExpanded = false;

/** 模型回退链节上一任卸载函数（配置面风格统一批②：renderSettings 重渲前
 *  先卸上一任 mountModelChainSection 的监听，不叠订阅）。 */
let modelChainUnmount = /** @type {(() => void)|null} */ (null);

/** Backend defaults — mirrors ToolResultTtlConfig.parseStrict bounds. Used
 *  both for rendering before the first echo and for local pre-validation. */
const TTL_DEFAULTS = { enabled: false, ttlMinutes: 60, keepRecent: 5 };

/** True while a setToolResultTtl is in flight — lets the shared
 *  configUpdateFailed handler attribute the error to THIS panel (the same
 *  frame type is also emitted by workSchedule/STT saves, so without a guard
 *  a non-TTL failure would toast the TTL message). */
let ttlSavePending = false;
const TTL_BOUNDS = {
  ttlMinutes: { min: 1, max: 43200 },
  keepRecent: { min: 0, max: 200 },
};

/** Parse an integer input exactly like the backend parseStrict does — rejects
 *  empty/non-integer/float strings (backend accepts Int JSON only). */
function parseTtlInt(value) {
  const s = String(value).trim();
  if (!/^-?\d+$/.test(s)) return null;
  const n = Number(s);
  return Number.isSafeInteger(n) ? n : null;
}

/** Typed accessor for the TTL number inputs — getElementById returns
 *  HTMLElement (no .value/.disabled), so cast once here instead of at every
 *  call site (checkJs-clean). */
/** @param {string} id @returns {HTMLInputElement|null} */
function ttlInput(id) {
  return /** @type {HTMLInputElement|null} */ (document.getElementById(id));
}

/**
 * Tool result TTL settings block (#341 frontend tail) — collapsed advanced
 * panel mirroring the STT advance pattern. Echoes state.toolResultTtl
 * (fetched via getToolResultTtl; refreshed by toolResultTtl/toolResultTtlSaved
 * frames). EXPLICIT SAVE (#334 ruling applied to all runtime-behavior config):
 * edits stay in the DOM until the Save button; closing the panel discards
 * them; nothing reaches the freeze engine mid-edit. enabled=false greys the
 * three number inputs.
 */
function renderTtlSection() {
  const cfg = state.toolResultTtl && typeof state.toolResultTtl === 'object'
    ? state.toolResultTtl : TTL_DEFAULTS;
  const enabled = !!cfg.enabled;
  const rowHtml = (labelKey, hintKey, id, value) => `
      <div class="cfg-form-group ttl-config-fields">
        <label class="cfg-label" for="${id}">${t(labelKey)}</label>
        <input class="cfg-input" id="${id}" type="number" inputmode="numeric" value="${Number(value)}" ${enabled ? '' : 'disabled'} autocomplete="off">
        <div class="set-row-hint">${t(hintKey)}</div>
      </div>`;
  // settings-ios-rows 批：原地展开头行 = 同一套可点进行（setNavRow expand，chevron
  // 下转表达开合），主体 = .set-collapse-body；开关/保存按钮取同一行网格与尺寸令牌。
  return `
    ${setNavRow({
      icon: statusIcon('timer', 16),
      title: t('settings.ttlAdvanceTitle'),
      id: 'ttl-advance-toggle',
      expand: true,
      expanded: ttlAdvanceExpanded,
      controls: 'ttl-advance-body',
    })}
    <div class="set-collapse-body" id="ttl-advance-body" ${ttlAdvanceExpanded ? '' : 'hidden'}>
      ${setRow({
        title: t('settings.ttlEnabled'),
        control: toggleHTML({ on: enabled, id: 'toggle-ttl-enabled', label: t('settings.ttlEnabled') }),
        hint: t('settings.ttlEnabledHint'),
      })}
      ${setGroup(rowHtml('settings.ttlMinutesLabel', 'settings.ttlMinutesHint', 'ttl-minutes', cfg.ttlMinutes ?? TTL_DEFAULTS.ttlMinutes))}
      ${setGroup(rowHtml('settings.keepRecentLabel', 'settings.keepRecentHint', 'ttl-keep-recent', cfg.keepRecent ?? TTL_DEFAULTS.keepRecent))}
      <div class="set-actions">
        <button class="cfg-btn cfg-btn-primary set-btn" id="btn-save-ttl">${t('settings.ttlSave')}</button>
      </div>
    </div>`;
}

/** Re-render just the TTL section in place after a WS echo (settings open).
 *  Elements are rebuilt, so listeners bound by bindTtlEvents are re-attached
 *  to fresh nodes (old ones GC) — no accumulation. */
function refreshTtlSectionDom() {
  const wrap = document.getElementById('ttl-section-wrap');
  if (!wrap) return; // settings panel not open
  wrap.innerHTML = renderTtlSection();
  bindTtlEvents();
}

function bindTtlEvents() {
  // Expand/collapse — session-memory state, same pattern as STT advance.
  document.getElementById('ttl-advance-toggle')?.addEventListener('click', () => {
    ttlAdvanceExpanded = !ttlAdvanceExpanded;
    const body = document.getElementById('ttl-advance-body');
    const toggle = document.getElementById('ttl-advance-toggle');
    if (body) body.hidden = !ttlAdvanceExpanded;
    if (toggle) toggle.setAttribute('aria-expanded', String(ttlAdvanceExpanded));
  });

  // Enabled switch — toggles the .on class and the two number inputs'
  // disabled state in place (#341: enabled=false → inputs greyed). Local
  // only: nothing reaches the backend until the explicit Save button (#334
  // ruling — editing mid-states must never affect runtime behavior).
  const sw = document.getElementById('toggle-ttl-enabled');
  if (sw) {
    // Shared nb-toggle component (js/toggle.js): a real <button>, so Space and
    // Enter produce native clicks — setToggleState keeps class + aria-checked
    // in sync (the old div needed manual keydown wiring; removed to avoid
    // double-toggle).
    const flip = () => {
      const on = !sw.classList.contains('on');
      setToggleState(sw, on);
      ['ttl-minutes', 'ttl-keep-recent'].forEach(id => {
        const inp = ttlInput(id);
        if (inp) inp.disabled = !on;
      });
    };
    sw.addEventListener('click', flip);
  }

  // Explicit save (#334 semantics) — local STRICT pre-validation mirrors the
  // backend parseStrict bounds exactly (ttlMinutes 1–43200, keepRecent 0–200,
  // integers only) so a typo is blocked client-side with an actionable toast
  // instead of a round-trip to configUpdateFailed. The payload is always the
  // FULL config (three fields mandatory — the backend replaces the whole node,
  // there is no merge). minChars was removed by author ruling 2026-09-01
  // (over-design); the backend ignores the field if an old config still
  // carries it.
  document.getElementById('btn-save-ttl')?.addEventListener('click', () => {
    const enabled = document.getElementById('toggle-ttl-enabled')?.classList.contains('on') ?? false;
    const values = {
      ttlMinutes: parseTtlInt(ttlInput('ttl-minutes')?.value),
      keepRecent: parseTtlInt(ttlInput('ttl-keep-recent')?.value),
    };
    const fieldKey = {
      ttlMinutes: 'settings.ttlMinutesLabel',
      keepRecent: 'settings.keepRecentLabel',
    };
    for (const [name, raw] of Object.entries(values)) {
      if (raw === null) {
        window.__showToast?.(t('settings.ttlInvalidInt', { field: t(fieldKey[name]) }), 'error');
        return;
      }
      const { min, max } = TTL_BOUNDS[name];
      if (raw < min || raw > max) {
        window.__showToast?.(t('settings.ttlOutOfRange', { field: t(fieldKey[name]), min, max }), 'error');
        return;
      }
    }
    sendWs({
      type: 'setToolResultTtl',
      config: { enabled, ttlMinutes: values.ttlMinutes, keepRecent: values.keepRecent },
    });
    ttlSavePending = true; // configUpdateFailed attribution window
  });
}

// #341 echo: getToolResultTtl response — authoritative config into state +
// in-place refresh (no full renderSettings: unrelated drafts must survive).
onMessage('toolResultTtl', (msg) => {
  if (msg.config && typeof msg.config === 'object') state.toolResultTtl = msg.config;
  refreshTtlSectionDom();
});

// #341: setToolResultTtl success — same authoritative refresh + a success
// toast (save is NOT optimistic: the UI only confirms after the backend ack).
onMessage('toolResultTtlSaved', (msg) => {
  ttlSavePending = false;
  if (msg.config && typeof msg.config === 'object') state.toolResultTtl = msg.config;
  refreshTtlSectionDom();
  window.__showToast?.(t('settings.ttlSaved'), 'success');
});

// configUpdateFailed has NO global consumer (main.js only handles the
// configUpdated success flag) — surface backend validation errors as an error
// toast here. The same frame is emitted by workSchedule/STT saves too, so
// attribute the message to the TTL panel only while a TTL save is in flight;
// otherwise fall back to the generic copy (chat.configUpdateFailed) so other
// save paths never fail silently in the console.
onMessage('configUpdateFailed', (msg) => {
  const detail = typeof msg.message === 'string' && msg.message ? `: ${msg.message}` : '';
  const prefix = ttlSavePending ? t('settings.ttlSaveFailed') : t('chat.configUpdateFailed');
  ttlSavePending = false;
  window.__showToast?.(prefix + detail, 'error');
});

function renderSttSection() {
  const stt = state.stt && typeof state.stt === 'object' ? state.stt : {};
  const configured = !!stt.sttConfigured;
  // D 件（2026-10-28）：总开关——缺省开（缺席 = 现有行为逐字不变，存量用户
  // 零感知）；关 = STT 整体停用（入口与快捷键全收 + 引擎腿拒绝，见
  // voiceEngine.sttEnabled 门与 stt-disabled body 类）。
  const enabled = stt.sttEnabled !== false;
  const endpoint = stt.endpoint || '';
  const model = stt.model || '';
  const status = !enabled
    ? t('settings.sttDisabledStatus')
    : configured
      ? t('settings.sttConfiguredStatus', { endpoint: escapeHtml(endpoint), model: escapeHtml(model) })
      : t('settings.sttUnconfiguredStatus');
  // settings-ios-rows 批：头行与 TTL 节同一套可点进行（原地展开 = setNavRow expand），
  // 右侧只放一个状态读数（.set-nav-val），不再有第二种行壳。
  return `
    ${setNavRow({
      icon: statusIcon('mic', 16),
      title: t('settings.sttAdvanceTitle'),
      id: 'stt-advance-toggle',
      expand: true,
      expanded: sttAdvanceExpanded,
      controls: 'stt-advance-body',
      value: status,
      valueTitle: status.replace(/<[^>]*>/g, ''),
      valueId: 'stt-status-hint',
    })}
    <div class="set-collapse-body" id="stt-advance-body" ${sttAdvanceExpanded ? '' : 'hidden'}>
      ${setRow({
        title: t('settings.sttEnabled'),
        control: toggleHTML({ on: enabled, id: 'toggle-stt-enabled', label: t('settings.sttEnabled') }),
        hint: t('settings.sttEnabledHint'),
      })}
      <div class="cfg-form-group stt-config-fields">
        <label class="cfg-label" for="stt-endpoint">${t('settings.sttEndpoint')}</label>
        <input class="cfg-input" id="stt-endpoint" type="text" value="${escapeHtml(endpoint)}" placeholder="https://api.example.com/v1/audio/transcriptions" autocomplete="off" spellcheck="false" ${enabled ? '' : 'disabled'}>
        <label class="cfg-label" for="stt-model">${t('settings.sttModel')}</label>
        <input class="cfg-input" id="stt-model" type="text" value="${escapeHtml(model)}" placeholder="${t('settings.sttModelPlaceholder')}" autocomplete="off" spellcheck="false" ${enabled ? '' : 'disabled'}>
        <label class="cfg-label" for="stt-apikey">${t('settings.sttApiKey')}
          ${configured ? `<span class="stt-key-configured">${t('settings.sttKeyConfigured')}</span>` : ''}
        </label>
        <!-- 密钥字段关拼写检查（input-focus-ring 批 2026-11-05）：浏览器会把 key 当
             单词画红波浪线，且部分实现会把值送拼写服务 ⇒ 一并关自动大写/自动更正。 -->
        <input class="cfg-input" id="stt-apikey" type="password" value="" placeholder="${t(configured ? 'settings.sttApiKeyConfiguredPlaceholder' : 'settings.sttApiKeyPlaceholder')}" autocomplete="off" spellcheck="false" autocapitalize="off" autocorrect="off" ${enabled ? '' : 'disabled'}>
        <div class="set-row-hint">${t('settings.sttHint')}</div>
        <div class="set-actions">
          <button class="cfg-btn cfg-btn-primary set-btn" id="btn-save-stt">${t('settings.sttSave')}</button>
          <button class="cfg-btn set-btn" id="btn-clear-stt">${t('settings.sttClear')}</button>
        </div>
      </div>
    </div>`;
}

/**
 * Collect segments currently in the editor (all rows). 值域单源 = 原子段触发钮的
 * dataset（data-start/data-end）——整段一个字段，无半边输入框可取。
 */
function collectSegments() {
  const rows = document.querySelectorAll('#segment-list .segment-row');
  return Array.from(rows).map((row) => {
    const btn = /** @type {HTMLElement|null} */ (row.querySelector('[data-tw-range]'));
    return {
      start: btn ? (btn.dataset.start || '') : '',
      end: btn ? (btn.dataset.end || '') : ''
    };
  });
}

/** Rebuild the segment rows (used for the F2 default on first enable). */
function renderScheduleEditorRows(segs) {
  const list = document.getElementById('segment-list');
  if (!list) return;
  list.innerHTML = segs.map((s, i) => buildSegmentRowHtml(s, i)).join('');
}

/**
 * Blacklist validation contract (user ruling 2026-08-19 23:16): HH:mm format;
 * start == end → rejected (zero-length freeze window is meaningless); start > end
 * → LEGAL (crosses midnight, freeze window spans into the next day). Overlap
 * allowed — backend takes the union.
 * Returns null when valid, else an i18n error key resolved to text.
 */
function validateSegments(segs) {
  for (const s of segs) {
    if (!HHMM_RE.test(s.start) || !HHMM_RE.test(s.end)) return t('settings.scheduleInvalidTime');
    const sm = toMin(s.start);
    const em = toMin(s.end);
    if (sm === em) return t('settings.scheduleInvalidRange');
  }
  return null;
}

/** In-place toggle of a row's cross-midnight hint（值域单源 = 原子段触发钮 dataset）。 */
function updateSegmentRowHint(row) {
  if (!row) return;
  const btn = /** @type {HTMLElement|null} */ (row.querySelector('[data-tw-range]'));
  const start = btn ? (btn.dataset.start || '') : '';
  const end = btn ? (btn.dataset.end || '') : '';
  const cross = HHMM_RE.test(start) && HHMM_RE.test(end) && toMin(start) > toMin(end);
  let hint = row.querySelector('.seg-cross-midnight');
  if (cross && !hint) {
    hint = document.createElement('span');
    hint.className = 'seg-cross-midnight';
    hint.textContent = t('settings.segmentCrossMidnight');
    row.insertBefore(hint, row.querySelector('.seg-remove'));
  } else if (!cross && hint) {
    hint.remove();
  }
}

/**
 * Validate + persist. Local validation only guards the wire; the backend
 * re-validates (fail-safe → disabled, configUpdateFailed on bad payload).
 * Returns true when the frame was sent, false on validation failure — the
 * caller keeps the draft on failure so the user can fix and retry.
 */
function saveWorkSchedule(enabled, segs, opts) {
  if (enabled && (!Array.isArray(segs) || segs.length === 0)) {
    window.__showToast?.(t('settings.scheduleEmpty'), 'error');
    return false;
  }
  // Segment validation only matters when the freeze is ENABLED (a broken freeze
  // window would misbehave). When DISABLING, the segments are just preserved for
  // later re-enable (#337/#⑪G) and must never block a pure toggle-off — e.g. a
  // stale/in-progress segment edit must not stop the user turning the freeze off.
  if (enabled) {
    const err = validateSegments(segs);
    if (err) { window.__showToast?.(err, 'error'); return false; }
  }
  sendWs({ type: 'setWorkSchedule', workSchedule: { enabled, segments: segs } });
  if (opts && opts.toast) window.__showToast?.(t('settings.scheduleSaved'), 'success');
  return true;
}

/**
 * Nearest effort level for the persisted thinking config (#345) — used only
 * for dropdown echo. Boundaries mirror OpenAiAdapter.budgetToEffort so the
 * displayed level always equals what the adapter would send upstream.
 */
function effortFromConfig() {
  if (!state.thinkingMode?.enabled) return 'off';
  if (state.thinkingMode.effort) return state.thinkingMode.effort;
  const b = state.thinkingMode.budgetTokens ?? 32000;
  if (b <= 2048) return 'low';
  if (b <= 8192) return 'medium';
  return 'high'; // covers ≤32768 and legacy >32768 (xhigh collapsed to high)
}

// 权限模式（全局档位）设置页控件已于 permshield F1（2026-09-13，作者重裁
// 「候选 B」①「删设置页，盾牌改成写全局」）**整体删除**——控件、事件绑定与
// 7 个 i18n 键一并移除；`PUT /api/safety/mode` 的前端调用点随之归零（REST 端点
// 由后端保留，供外部/脚本使用）。档位的**唯一 UI 入口 = 顶栏盾牌**
// （`web/js/main.js` `initSafetyToggle`，写的是同一条全局持久路径）。
// 账户栏整件退役（作者令 2026-11-18 16:36「设置里的账户这一栏完全移除」）：
// 设置页原有 `[data-panel-group="account"]` 分组（`<h2>账号</h2>` + `accountCardHTML`
// 账号卡）**整栏移除**——不是隐藏、不留空容器、不留死样式/i18n 键。账号读数与设备子区
// 的权威展示 = 工作台 hero（`.mf-me-entry`）+ 个人主页（`mobile/meFace.js`）；逐设备登出
// 仍在个人主页设备清单（`profileDevices.js`）与桌面个人资料面，设置页零复述。
// 由此：正文不再有 `mobileAccountLayer` 数据集/层切换重渲（那套机制只服务账号卡两档
// 形态）——设置页 HTML 自此与层无关，`settingsLayerObserver` 一并退役。
export function renderSettings() {
  const content = document.getElementById('settings-content');
  const cfg = state.parsedConfig || {};
  // Build language selector options
  const locales = getAvailableLocales();
  const localeLabels = { 'zh-CN': '中文', en: 'English' };
  const llmProviders = cfg.llm?.providers || {};
  const providerCount = Object.values(llmProviders).filter(Boolean).length
    + Object.keys(cfg.imagegen?.providers || {}).length;
  const modelCount = ['Nebula', 'kernel', 'project-dispatcher', 'node', 'subagent'].length;
  const langOpts = locales.map(code =>
    `<option value="${code}" ${code === getLocale() ? 'selected' : ''}>${localeLabels[code] || code}</option>`
  ).join('');

  // settings-progressive-disclosure 批：供应商与模型只在每次新开设置时折叠；
  // renderSettings 会因 WS echo 重建 DOM，展开状态需跨同一设置会话保留。
  const settingsDisclosure = window.__settingsDisclosure || (window.__settingsDisclosure = {
    providers: false,
    models: false,
  });
  // ── settings-ios-rows 批（2026-11-06 作者令「能点击下一个面板的样式都统一成苹果的
  // 这种样式 然后 底部的重启服务去掉 并且这些可点击的按钮 布局规整一点」）──────────
  // 全页结构单点 = js/settingsRows.js（setCard / setGroup / setNavRow / setRow）；
  // 造型单点 = css/settingsRows.css（令牌 --set-* 落在 css/stand-tokens.css）。
  // 「能进下一面板」的行一律 setNavRow（图标位 + 主标题 + 单个副值 + chevron），
  // 读数/控件行一律 setRow（同一高度网格）；动作按钮一律 .set-btn（同尺寸令牌）。
  // ── 通用 + 运行时 融合为单块（作者令 2026-11-22 18:51「把设置面板里的通用和运行时融合为
  // 一个块」）：原「通用」（语言 / 外观）与「运行时」（思考 / 日志 / 工作时段 / 语音 / 工具
  // 结果缓存 / 开机自启）两个分区 + 两张白卡 ⇒ 一个分区（标题「通用」）+ 一张白卡。两组设置
  // 项在卡内各自成组（setGroup），组间靠 settingsRows.css 的组间分隔线区分。
  // 卡内不再发射第二个卡标题（栏目名去重：分区头 = 唯一栏目名，机检见
  // scripts/check-settings-section-dedupe.mjs）。
  content.innerHTML = `
    <section class="sp-panel-group" data-panel-group="general"><h2>${t('settings.general')}</h2>
    ${setCard({ body: `
      ${setGroup(setRow({ title: t('settings.language'), control: `<select class="cfg-select set-field" id="cfg-language" style="width:auto">${langOpts}</select>` }))}
      ${setGroup(`${setNavRow({ icon: statusIcon('message-square', 16), title: t('settings.messageDisplay'), id: 'message-display-entry', expand: true, expanded: messageDisplayExpanded, controls: 'message-display-body' })}
        <div class="set-collapse-body" id="message-display-body" ${messageDisplayExpanded ? '' : 'hidden'}>
          ${setRow({ title: t('settings.mainBlueMessages'), control: toggleHTML({ on: mainDisplayOn('mainBlueMessages'), id: 'toggle-main-blue-messages', label: t('settings.mainBlueMessages') }) })}
          <div class="set-row-hint" id="main-blue-hint">${t('settings.mainBlueMessagesHint')}</div>
          ${setRow({ title: t('settings.mainNonReport'), control: toggleHTML({ on: mainDisplayOn('mainNonReport'), id: 'toggle-main-non-report', label: t('settings.mainNonReport') }) })}
          <div class="set-row-hint" id="main-non-report-hint">${t('settings.mainNonReportHint')}</div>
        </div>`)}
      ${ORB_SETTINGS_VISIBLE ? renderAppearanceSection() : ''}
      ${setGroup(
        setRow({
          title: t('settings.thinkingMode'),
          control: `<select class="cfg-select set-field" id="cfg-thinking-effort" style="width:auto">
            ${['off','minimal','low','medium','high','max'].map(lvl => `<option value="${lvl}"${effortFromConfig() === lvl ? ' selected' : ''}>${t('settings.thinkingEffort.' + lvl)}</option>`).join('')}
          </select>`,
        })
        + setRow({
          title: t('settings.llmLog'),
          control: toggleHTML({ on: state.llmLogEnabled !== false, id: 'toggle-llm-log', label: t('settings.llmLog') }),
        })
      )}
      ${renderWorkScheduleSection()}
      ${setGroup(setRow({ title: '上下文保温', control: toggleHTML({ on: !!cfg.cacheGovernance?.keepWarm?.mode && cfg.cacheGovernance.keepWarm.mode === 'active', id: 'toggle-keep-warm', label: '上下文保温' }) }))}
      <div id="keep-warm-status" class="set-row-hint" role="status">状态：读取中…</div>
      <div id="keep-warm-pricing" class="set-row-hint">价格：${Object.keys(cfg.cacheGovernance?.pricingByModel || {}).length > 0 ? `已配置 ${Object.keys(cfg.cacheGovernance.pricingByModel).length} 个模型` : '未配置（收益无法估算）'}</div>
      <div class="set-actions" id="keep-warm-retry-actions" hidden><button class="cfg-btn set-btn set-btn-block" id="keep-warm-retry" type="button" hidden>解除闭锁并重探</button></div>
      ${renderSttSection()}
      <div id="ttl-section-wrap">${renderTtlSection()}</div>
      ${setGroup(
        setRow({
          title: t('settings.autostart'),
          control: toggleHTML({ on: !!(state.autostartStatus && state.autostartStatus.enabled), id: 'toggle-autostart', label: t('settings.autostart'), disabled: !!(state.autostartStatus && !state.autostartStatus.supported) }),
          hint: escapeHtml(state.autostartStatus?.reason || t('settings.autostartUnsupported')),
          hintId: 'autostart-hint',
          hintStyle: `display:${state.autostartStatus && !state.autostartStatus.supported ? 'block' : 'none'}`,
        })
      )}` })}
    </section>
    <section class="sp-panel-group" data-panel-group="models"><h2>${t('settings.modelsAndServices')}</h2>
    ${setCard({ title: t('settings.webSearch'), id: 'web-search-section', body: webSearchSettingsHTML() })}
    ${setCard({ title: t('settings.providers'), id: 'provider-section', body: `
      <button type="button" class="set-disclosure" data-settings-disclosure="providers"
        aria-expanded="${settingsDisclosure.providers ? 'true' : 'false'}" aria-controls="provider-panel-disclosure">
        <span>${t('settings.providersSummary', { n: providerCount })}</span><span class="set-disclosure-chevron" aria-hidden="true">›</span>
      </button>
      <div id="provider-panel-disclosure" class="set-disclosure-body"${settingsDisclosure.providers ? '' : ' hidden'}>
        <!-- 服务商面板的类型标签、列表和表单骨架唯一归 sidebar/providerPanel.js。 -->
        <div id="${PROVIDER_PANEL_HOST_ID}"></div>
      </div>` })}
    ${setCard({ title: t('settings.modelChainDisclosureTitle'), id: 'model-chain-section', body: `
      <button type="button" class="set-disclosure" data-settings-disclosure="models"
        aria-expanded="${settingsDisclosure.models ? 'true' : 'false'}" aria-controls="model-chain-disclosure">
        <span>${t('settings.modelsSummary', { n: modelCount })}</span><span class="set-disclosure-chevron" aria-hidden="true">›</span>
      </button>
      <div id="model-chain-disclosure" class="set-disclosure-body"${settingsDisclosure.models ? '' : ' hidden'}>
        <!-- 模型回退链节的状态与保存通道仍单点归 modelPanel.js，/model 同步不变。 -->
        <div class="set-row-hint" id="model-chain-hint">${t('settings.modelChainSectionHint')}</div>
        <div id="model-chain-section-body"></div>
      </div>` })}
      <!-- 🔴 provider-add-tabs 批（2026-11-06 作者令）：原 Jev 卡（setNavRow
           #jev-advance-toggle + #jev-advance-body）与生图卡（#imagegen-advance-toggle
           + #imagegen-section-wrap）两节随三入口统一整件退役——生图收进上方唯一
           服务商面板（sidebar/providerPanel.js 类型标签）；JeV 面随后于 jev-retire
           批（2026-11-16）随 JeV 全量退役整体删除（含 settings-jev-health 徽标）。 -->
    ${setCard({ title: t('settings.secrets'), body: `
      <!-- Secrets entry (secrets-frontend batch, 2026-09-27, author ruling
           2026-09-27 19:20): one row only — the list itself lives in the
           standalone dedicated dialog (#secrets-overlay, owned by
           js/secretsPanel.js), not inside #settings-modal.
           settings-ios-rows 批 2026-11-06：原来的「密钥管理 + 14 个密钥 + [14] 胶囊
           + chevron」四件行卡收编为本页唯一可点进行 setNavRow —— 副值只剩**一个**
           计数读数（设置项是图标位，不再是重复图标），不再有第二份数字。 -->
      ${setNavRow({
        icon: statusIcon('key-round', 16),
        title: t('settings.secretsManage'),
        id: 'btn-open-secrets',
        value: '…',
        valueId: 'secrets-entry-sub',
      })}` })}
    </section>
    <section class="sp-panel-group" data-panel-group="advanced"><h2>${t('settings.advanced')}</h2>
    <!-- 栏目名去重（见上方 runtime 段注）：section 标题「高级」与卡内标题逐字相同 ⇒
         卡内标题撤除，保留卡外 section 标题。 -->
    ${setCard({ body: `
      <!-- 高级区按钮排布重做（2026-11-18 作者实拍报障「这里的按钮排布也太乱太丑了」）：
           修前 = 两枚动作钮（.set-actions 等分列）+ 文件缓存读数行里**又嵌一枚**动作钮
           ⇒ 三枚钮两种宽度、右缘两条 x（动作钮贴卡内容缘，行内钮再内收一个 chevron 盒宽
           = 本卡内没有任何 chevron 行可对齐，纯粹是错位）。修后 = 全部动作钮收进**同一张
           .set-actions 网格**（同高 44 / 同内距 / 同圆角 / 同间隙），缓存读数退回**纯读数行**
           （.set-row + .set-row-val，行内零按钮）；清空键占满整行（.set-btn-block，
           .set-actions 内跨列）。同排对齐、间距一致、可点区一致三件一次到位；
           用的全是既有类与既有令牌（零新组件、零新令牌）。 -->
      ${setGroup(setRow({
        title: t('settings.fileCache'),
        control: `<span id="nf-cache-usage" role="status" class="set-row-val">…</span>`,
      }))}
      <div class="set-actions">
        <button class="cfg-btn set-btn" id="btn-toggle-json" title="${t('settings.editRawJson')}">${t('settings.editRawJson')}</button>
        <!-- 文件缓存清空键（M2 · 设计 v1 §6.4/§7 表5）：nfCacheReset seam，
             两段式确认 = 按钮第二击即确认位（逻辑零改动，只换落位）。 -->
        <button class="cfg-btn set-btn set-btn-block" id="btn-clear-nf-cache" type="button" title="${t('settings.fileCacheClear')}">${t('settings.fileCacheClear')}</button>
      </div>` })}
    ${setCard({ hidden: !state.settingsShowJson, id: 'json-editor-section', body: `
      <div class="config-editor-wrap">
        <textarea id="config-editor" spellcheck="false">${escapeHtml(state.configText)}</textarea>
        <div class="config-actions">
          <button class="btn-save" id="btn-save-config">${t('settings.save')}</button>
          <button id="btn-reload-config">${t('settings.reload')}</button>
        </div>
      </div>` })}
    ${/* 「重启服务」整件已由 settings-ios-rows 批（2026-11-06 作者令「底部的重启服务去掉」）
          移除：按钮 + 两段式确认逻辑 + #restart-status 状态行 + restartStatus/restartResult
          两个模块级订阅全删（前端零发射面）；后端 WS `restart` 命令保留不动（其余消费方
          仍在）。更新功能已随 auth-trim 批（2026-10-20 作者令）退役。 */ ''}
    </section>
    ${renderMigrationSection()}
    <section class="sp-panel-group" data-panel-group="about"><h2>${t('settings.about')}</h2>
    <!-- 栏目名去重（见 runtime 段注）：section 标题「关于」与卡内标题逐字相同 ⇒
         卡内标题撤除。卡体还顺带修了旧排版的“连接状态: / ⤷ 已连接”两行错位
         （作者实拍「重复信息」清单第 4 条）：连接读数收进**同一行**（label + 图标
         + 词面），与 .set-row 的「左标题右读数」同格。 -->
    ${setCard({ body: `
      <div class="about-info">
        <div class="about-version">${brand.productName} ${escapeHtml(cleanVersion(state.serverVersion) || '...')}</div>
        <div class="about-conn">
          <span class="about-conn-label">${t('settings.connection')}</span>
          <span class="about-conn-value">${state.connected
            ? statusIcon('circle-check', 14, 'st-ok') + '<span style="color:var(--status-word)">' + t('settings.connected') + '</span>'
            : statusIcon('wifi-off', 14, 'st-err') + '<span style="color:var(--status-word)">' + t('settings.disconnected') + '</span>'}</span>
        </div>
      </div>
      ${renderAboutUpdateRows()}
    ` })}</section>`;

  for (const name of ['general', 'models', 'advanced', 'migration', 'about']) {
    const group = content.querySelector(`[data-panel-group="${name}"]`);
    if (group) content.appendChild(group);
  }
  bindSettingsDisclosure(content);
  initWebSearchSettings();
  bindSettingsEvents(content, cfg);
  bindMigrationEvents(() => renderSettings());
  // Secrets entry count pill (secrets-ui-redesign, 2026-10-08): read/cached
  // module-side, repainted on every render and on `secrets-changed`.
  refreshSecretsEntryCount();
  // 服务商面板装配延至展开时：折叠状态不发投影请求；展开后沿用既有统一面板装配。
  if (settingsDisclosure.providers) void bindProviderPanel();
  // 模型回退链节：挂载/重挂（与 /model 面板共享状态/保存通道，modelPanel.js
  // 单点；先卸上一任监听再挂，重渲不叠订阅）。
  modelChainUnmount?.();
  modelChainUnmount = settingsDisclosure.models
    ? mountModelChainSection(document.getElementById('model-chain-section-body'))
    : () => {};
  // 设置页 apikey 明文回读预取（作者令 2026-10-27「设置里配置的 apikey 直接
  // 显示」）：进页即拉已存 provider key 真值（owner 鉴权单点
  // GET /api/config/provider-keys；providersUi 模块内 60s 缓存 + 单飞），编辑
  // 弹窗打开时已在手。失败静默——弹窗退回既有空态（留空保存 = "***" = 引擎
  // 保留旧值），保存路径零改动。
  // Provider credentials are fetched only after an explicit reveal action.

  // device-provenance 批（2026-10-23）的「消息设备标记」设置区已随标注全自动批
  // （2026-10-26 作者令「消息来源识别应该是自动的」）整区退役：来源识别由
  // deviceIdentity.js 按花名册自动判定（登录会话→账号设备名；配对设备→登记名；
  // 匿名→默认标注），设置页不再有手动命名/绑定面。

  // Pre-fetch model capabilities, then refresh badges on provider cards
  preloadModelCapabilities(() => {
    const providerList = document.getElementById('provider-list');
    if (providerList) {
      providerList.querySelectorAll('.cfg-model-vision').forEach(el => {
        const ref = (/** @type {HTMLElement|null} */ (el.closest('.cfg-model-row')))?.dataset.modelRef;
        if (ref) el.innerHTML = renderVisionBadge(ref);
      });
    }
  });

  // neblink 设置页刷新面（3s 在线态轮询 + 账号卡/身份卡/设备子区重画）随账户栏整件
  // 退役（2026-11-18 16:36 作者令）：设置页已无 `.neblink-logged-in` /
  // `.neblink-login-section` / `#settings-devices-slot` / `#settings-identity-card`
  // 任一面，`_neblinkRefreshTimer` 不再起表（在线态刷新只在工作台 hero / 个人主页 /
  // 联系人面板，均各自订阅 WS `peerListChanged`，不依赖本表）。
}

// ── Settings avatar section — 已迁入 settingsIdentity.js（件四，作者令 2026-11-02）──
// 修前本处是 `renderSettingsAvatar()`（只画头像、点击委托 activityBar 的
// activateAccountEntry）：2026-09-06 起「头像 only、区内零文案」；2026-11-01 起
// 已登录态点头像 = 两选一菜单（其中「个人主页」= window.open 官网）。
// 件四按作者令整体改写：头像在上 + 用户名/邮箱单行胶囊 + 点胶囊进 **App 内**
// 个人资料面（零外链），绘制/交互/资料面全在 `settingsIdentity.js`
// （`settingsIdentityCardHTML()` 出结构，`paintSettingsIdentity()` 出读数）。
// 本文件不再持有任何头像绘制代码 —— 禁在此重建第二份（双真源必然分叉）。

// ---------- Autostart (开机自启动) ----------
// Target `enabled` while an autostartSet request is in flight; null when idle.
// The result handler compares the reported state against this to toast
// success/failure — the toggle itself is never flipped optimistically.
let autostartPendingSet = null;

onMessage('autostartStatusResult', (msg) => {
  state.autostartStatus = {
    enabled: !!msg.enabled,
    supported: msg.supported !== false,
    reason: msg.reason || '',
  };
  const toggle = /** @type {HTMLButtonElement|null} */ (document.getElementById('toggle-autostart'));
  if (toggle) {
    setToggleState(toggle, state.autostartStatus.enabled);
    toggle.disabled = !state.autostartStatus.supported; // native button disabled — :disabled styling
  }
  const hint = document.getElementById('autostart-hint');
  if (hint) {
    const show = !state.autostartStatus.supported;
    hint.style.display = show ? 'block' : 'none';
    if (show) hint.textContent = state.autostartStatus.reason || t('settings.autostartUnsupported');
  }
  if (autostartPendingSet !== null) {
    if (state.autostartStatus.enabled === autostartPendingSet) {
      window.__showToast?.(t(autostartPendingSet ? 'settings.autostartOn' : 'settings.autostartOff'), 'success');
    } else {
      window.__showToast?.(state.autostartStatus.reason || t('settings.autostartFailed'), 'error');
    }
    autostartPendingSet = null;
  }
});


// ── Secrets entry count (secrets-ui-redesign, 2026-10-08) ───────────────────
// The entry row carries an "{n} secrets" subtitle + a count pill. The count is
// the LIST LENGTH of GET /api/secrets — metadata only (the contract has no
// read-value face; secretsPanel.js's discipline header applies verbatim).
// Cached for 60s so settings re-renders don't re-fetch; secretsPanel.js
// dispatches a `secrets-changed` event after every successful list read,
// which busts the cache and re-paints immediately (add/delete reflect at once).
/** @type {{n: number|null, at: number}} */
let secretsCountCache = { n: null, at: 0 };

/** Paint a known count onto the entry row (0 = the "no secrets yet" wording).
 *  settings-ios-rows 批 2026-11-06：**只画一处**读数（行右副值 #secrets-entry-sub）
 *  —— 修前「{n} 个密钥」与计数胶囊两件并排，同一数字说了两遍，作者实拍点名。 */
function paintSecretsEntryCount(n) {
  const sub = document.getElementById('secrets-entry-sub');
  if (!sub) return;
  const txt = n > 0 ? t('settings.secretsCount', { n }) : t('settings.secretsNone');
  sub.textContent = txt;
  // provider-add-tabs 批（溢出零容忍断言）：副值省略号收尾时 title 全文。
  sub.title = txt;
}

/** Read the count (cached ≤60s) and paint it; a failure keeps the "…"
 *  placeholder — the same silent-catch convention as the health probe below. */
function refreshSecretsEntryCount() {
  const sub = document.getElementById('secrets-entry-sub');
  if (!sub) return;
  if (secretsCountCache.n !== null && Date.now() - secretsCountCache.at < 60000) {
    paintSecretsEntryCount(secretsCountCache.n);
    return;
  }
  fetch('/api/secrets', { headers: authHeaders() })
    .then(r => (r.ok ? r.json() : null))
    .then(data => {
      const rows = Array.isArray(data && data.secrets) ? data.secrets : [];
      secretsCountCache = { n: rows.length, at: Date.now() };
      if (!sub.isConnected) return;
      paintSecretsEntryCount(rows.length);
    })
    .catch(() => {});
}
if (typeof window !== 'undefined') {
  window.addEventListener('secrets-changed', () => { secretsCountCache.at = 0; refreshSecretsEntryCount(); });
}

// ── 文件缓存设置行（M2 · 设计 v1 §6.4/§7 表5）：占用读数 + 清空入口 ─────────
// 读数/清空 seam 单源 = nfFileCache.js（nfCacheStats/nfCacheReset）；模块头注已声明
// 依赖纪律（nfFileCache 只 import state/branding 叶子，本边不成环）。
// MB 读数格式与 explorer.js formatMb 同式（本地小助手，禁为四行跨模块新增公共面；
// 一处刻意偏差：explorer 版对 0 字节下限取 1 KB，本行读数要如实出「0 KB」）。
function nfCacheFormatMb(n) {
  const v = Number(n) || 0;
  if (v >= 1024 * 1024 * 1024) return (v / 1024 / 1024 / 1024).toFixed(2) + ' GB';
  if (v >= 1024 * 1024) return (v / 1024 / 1024).toFixed(1) + ' MB';
  return Math.max(0, Math.round(v / 1024)) + ' KB';
}

/** 占用读数入画：`N 条 · 大小`；title = 分桶明细（local/device/server，占/预算）。 */
function paintNfCacheUsage(el) {
  const s = nfCacheStats();
  el.textContent = `${s.entries} ${t('settings.fileCacheEntries')} · ${nfCacheFormatMb(s.bytes)}`;
  el.title = `local ${nfCacheFormatMb(s.buckets.local)}/${nfCacheFormatMb(s.bucketBudgets.local)}` +
    ` · device ${nfCacheFormatMb(s.buckets.device)}/${nfCacheFormatMb(s.bucketBudgets.device)}` +
    ` · server ${nfCacheFormatMb(s.buckets.server)}/${nfCacheFormatMb(s.bucketBudgets.server)}`;
}

function bindSettingsDisclosure(content) {
  content.querySelectorAll('[data-settings-disclosure]').forEach((button) => {
    button.addEventListener('click', () => {
      const key = button.dataset.settingsDisclosure;
      if (key !== 'providers' && key !== 'models') return;
      const expanded = button.getAttribute('aria-expanded') !== 'true';
      window.__settingsDisclosure[key] = expanded;
      button.setAttribute('aria-expanded', String(expanded));
      const body = document.getElementById(button.getAttribute('aria-controls') || '');
      if (body) body.hidden = !expanded;
      if (key === 'providers' && expanded) void bindProviderPanel();
      if (key === 'models' && expanded) {
        modelChainUnmount?.();
        modelChainUnmount = mountModelChainSection(document.getElementById('model-chain-section-body'));
      } else if (key === 'models') {
        modelChainUnmount?.();
        modelChainUnmount = null;
      }
    });
  });
}

function bindSettingsEvents(content, cfg) {
  const refreshAboutUpdate = () => {
    const block = content.querySelector('#about-update-block');
    if (!block) return;
    block.outerHTML = renderAboutUpdateRows();
    bindAboutUpdateEvents(content, refreshAboutUpdate);
  };
  bindAboutUpdateEvents(content, refreshAboutUpdate);

  const keepWarmStatus = document.getElementById('keep-warm-status');
  const keepWarmPricing = document.getElementById('keep-warm-pricing');
  const refreshKeepWarmStatus = async () => {
    const retryActions = document.getElementById('keep-warm-retry-actions');
    const retryButton = document.getElementById('keep-warm-retry');
    try {
      const response = await fetch('/api/config/keep-warm/status', { headers: authHeaders() });
      if (!response.ok) throw new Error('keep-warm status unavailable');
      const status = await response.json();
      const retry = status.retryAtMs ? `；下次重探：${new Date(status.retryAtMs).toLocaleString()}` : '';
      const stateText = status.globalReason ? `全局闭锁：${status.globalReason}${retry}`
        : status.sessionLockouts ? `会话闭锁 ${status.sessionLockouts} 个：${status.sessionReason || '发送失败'}${retry}`
        : status.enabled ? '运行中' : '关闭';
      if (keepWarmStatus) keepWarmStatus.textContent = `状态：${stateText}`;
      if (keepWarmPricing && !status.pricingCalibrated) keepWarmPricing.textContent = '价格：未配置（收益无法估算）';
      const locked = !!(status.globalReason || status.sessionLockouts);
      if (retryActions) retryActions.hidden = !locked;
      if (retryButton) retryButton.hidden = !locked;
    } catch {
      if (keepWarmStatus) keepWarmStatus.textContent = '状态：暂不可读取';
      if (retryActions) retryActions.hidden = true;
      if (retryButton) retryButton.hidden = true;
    }
  };
  refreshKeepWarmStatus();
  document.getElementById('toggle-keep-warm')?.addEventListener('click', async function() {
    const enabled = !this.classList.contains('on');
    setToggleState(this, enabled);
    const response = await fetch('/api/config/keep-warm', { method: 'PUT', headers: { ...authHeaders(), 'Content-Type': 'application/json' }, body: JSON.stringify({ enabled }) });
    if (!response.ok) { setToggleState(this, !enabled); window.__showToast?.('保温设置保存失败', 'error'); }
    else refreshKeepWarmStatus();
  });
  document.getElementById('keep-warm-retry')?.addEventListener('click', async () => {
    await fetch('/api/config/keep-warm/retry', { method: 'POST', headers: authHeaders() });
    refreshKeepWarmStatus();
  });
  // budgetToEffort uses (≤2048 low / ≤8192 medium / ≤32768 high), so a saved
  // value round-trips through the adapter unchanged. Legacy numeric configs
  // are displayed at their nearest level (no migration needed — saving
  // rewrites the canonical number for that level).
  const EFFORT_BUDGETS = { minimal: 1024, low: 2048, medium: 8192, high: 32768, max: 65536 };
  document.getElementById('cfg-thinking-effort')?.addEventListener('change', /** @this {HTMLSelectElement} */ function() {
    if (this.value === 'off') {
      state.thinkingMode = null;
    } else {
      state.thinkingMode = { enabled: true, effort: this.value, budgetTokens: EFFORT_BUDGETS[this.value] ?? 32768 };
    }
    sendWs({ type: 'setThinking', thinking: state.thinkingMode });
  });

  // 权限模式「全局」下拉的 change 绑定已随控件一并删除（permshield F1，2026-09-13
  // 作者重裁候选 B ①）：档位写入的唯一 UI 入口 = 顶栏盾牌（main.js
  // `initSafetyToggle` → WS `setSafetyMode` → 后端 `persistGlobalSafetyMode` 落盘
  // `nebflow.json` 的 `safety.defaultMode`），此处不再有第二个写入口。

  document.getElementById('message-display-entry')?.addEventListener('click', () => {
    messageDisplayExpanded = !messageDisplayExpanded;
    const body = document.getElementById('message-display-body');
    const toggle = document.getElementById('message-display-entry');
    if (body) body.hidden = !messageDisplayExpanded;
    if (toggle) toggle.setAttribute('aria-expanded', String(messageDisplayExpanded));
  });

  // 消息展示两开关：写入语义**未变**（显式开 = '1'、显式关 = '0'）——变的只是
  // `mainDisplayOn()` 的缺省档（无值 ⇒ 关，作者令 2026-11-26 18:40）。因此老用户的
  // 两种显式值仍然一一对应其原意，缺省用户首次点开即落 '1'（此后就是显式开）。
  for (const [id, storage] of [['toggle-main-blue-messages', 'mainBlueMessages'], ['toggle-main-non-report', 'mainNonReport']]) {
    document.getElementById(id)?.addEventListener('click', function() {
      const enabled = !this.classList.contains('on');
      setToggleState(this, enabled);
      try { localStorage.setItem(key(storage), enabled ? '1' : '0'); } catch { /* unavailable */ }
      applyMainDisplayPreferences();
    });
  }

  // LLM Log toggle — shared nb-toggle component; setToggleState keeps the
  // class and aria-checked in lockstep.
  document.getElementById('toggle-llm-log')?.addEventListener('click', function() {
    const enabled = !this.classList.contains('on');
    setToggleState(this, enabled);
    state.llmLogEnabled = enabled;
    sendWs({type: 'setLlmLog', enabled});
  });

  // ── Executors section retired (ui-train-threefix A, 2026-10-07): the
  // settings 默认执行器 row, the panel-entry button and the /agents command
  // left with their locale keys; ExecutorRegistry/detect (scala) untouched.

  // ── Work schedule (freeze) — spec §3.2 sidebar.js ──────────────────────
  // 作者裁定（2026-08-30, toggle 即时保存）：开关类设置变更即保存——toggle 不再
  // 需要显示的保存按钮，更改就是保存（覆盖 #334 对 toggle 的适用；非 toggle 的
  // 文本/数字输入仍按 #334 显式保存）。toggle 变更立即调 saveWorkSchedule →
  // sendWs setWorkSchedule → 后端 broadcastServerConfig + FreezeScheduler.scan
  // 立即解冻/冻结（现象1 Save 链路 S1 已实证 13/13）。段落编辑器（add/remove/
  // 时间输入）仍是文本/数字输入 → 保留显式 Save 按钮（markScheduleDirty）。
  document.getElementById('toggle-schedule')?.addEventListener('click', function() {
    const enabled = !this.classList.contains('on');
    setToggleState(this, enabled);
    const editor = document.getElementById('schedule-editor');
    const offHint = document.getElementById('schedule-off-hint');
    if (editor) editor.style.display = enabled ? 'block' : 'none';
    if (offHint) offHint.style.display = enabled ? 'none' : 'block';
    let segs = collectSegments();
    if (enabled && segs.length === 0) {
      segs = [{ start: '09:00', end: '12:00' }];   // F2: default one segment
      renderScheduleEditorRows(segs);
    }
    // toggle 即时保存：变更即 sendWs setWorkSchedule（无需点保存按钮）。
    if (saveWorkSchedule(enabled, segs, { toast: true })) {
      scheduleDraft = null;      // toggle 已即时提交，无"待保存"草稿态
      updateScheduleActionRow();
    } else {
      // 保存失败（enabled=true 且段落非法）→ 回滚 toggle（setToggleState 同步
      // class + aria-checked），保持原状态。
      setToggleState(this, !enabled);
      if (editor) editor.style.display = !enabled ? 'block' : 'none';
      if (offHint) offHint.style.display = !enabled ? 'none' : 'block';
    }
  });

  document.getElementById('btn-add-segment')?.addEventListener('click', () => {
    const list = document.getElementById('segment-list');
    if (!list) return;
    const idx = list.children.length;
    // 新段 = 合法默认段（09:00-12:00）：原子段字段没有「空值」这一状态
    // （空串不是 HH:mm，且面板只能产出合法的 HH:mm 二元组）。
    list.insertAdjacentHTML('beforeend', buildSegmentRowHtml({ start: '09:00', end: '12:00' }, idx));
    (/** @type {HTMLElement|null} */ (list.querySelector(`[data-seg-index="${idx}"] [data-tw-range]`)))?.focus();
    markScheduleDirty();
  });

  // Explicit commit / abandon — #334: nothing reaches the server until Save.
  document.getElementById('btn-save-schedule')?.addEventListener('click', () => {
    const enabled = document.getElementById('toggle-schedule')?.classList.contains('on') ?? false;
    const segs = collectSegments();
    if (saveWorkSchedule(enabled, segs, { toast: true })) {
      scheduleDraft = null;      // committed → back to server-state rendering
      updateScheduleActionRow(); // hide action row; the serverConfig echo re-renders
    }
  });
  document.getElementById('btn-reset-schedule')?.addEventListener('click', () => {
    scheduleDraft = null;        // abandon edits → render server truth again
    renderSettings();
  });

  // ── STT config (#295 + A1/A2) — save sends what's typed; all-empty = clear
  // (back to the free browser path). The apiKey input is never pre-filled
  // (server never echoes it) — the "已配置" badge + masked placeholder carry
  // the configured state; an EMPTY key omits the field from the payload so the
  // backend merge keeps the stored key (A2: an empty string would REPLACE
  // stt-config.json without the key and drop the service to unconfigured).
  function sendSttConfig(clear) {
    const endpoint = clear ? '' : ((/** @type {HTMLInputElement|null} */ (document.getElementById('stt-endpoint')))?.value.trim() || '');
    const model = clear ? '' : ((/** @type {HTMLInputElement|null} */ (document.getElementById('stt-model')))?.value.trim() || '');
    const apiKey = clear ? '' : ((/** @type {HTMLInputElement|null} */ (document.getElementById('stt-apikey')))?.value.trim() || '');
    // D 件（2026-10-28）：总开关随保存一起提交（显式布尔；后端三态合并——
    // 省略路径仅旧前端负载会出现）。关 = STT 整体停用：清空三串 + enabled=false
    // 时后端保留 {enabled:false} 文件（不再整体删档），停用态跨重启保持。
    const enabled = document.getElementById('toggle-stt-enabled')?.classList.contains('on') !== false;
    const allEmpty = !endpoint && !model && !apiKey;
    // Clear = explicit all-empty (three keys, backend deletes the config file);
    // normal save omits an empty apiKey so the backend merge keeps the stored
    // key — never send an empty string on a partial update.
    const sttConfig = clear
      ? { endpoint: '', apiKey: '', model: '', enabled }
      : { endpoint, model, enabled, ...(apiKey ? { apiKey } : {}) };
    sendWs({ type: 'setSttConfig', sttConfig });
    window.__showToast?.(t(allEmpty && enabled ? 'settings.sttCleared' : 'settings.sttSaved'), 'success');
  }
  // D 件：启用开关只翻本地态（显式保存随 #334 既有 STT 语义——非 toggle 即存
  // 族例外不新增），关=灰化三个输入框（TTL enabled 同款交互）。
  document.getElementById('toggle-stt-enabled')?.addEventListener('click', function () {
    const on = !this.classList.contains('on');
    setToggleState(this, on);
    ['stt-endpoint', 'stt-model', 'stt-apikey'].forEach((id) => {
      const inp = /** @type {HTMLInputElement|null} */ (document.getElementById(id));
      if (inp) inp.disabled = !on;
    });
    const hint = document.getElementById('stt-status-hint');
    if (hint) hint.textContent = t(on ? 'settings.sttUnconfiguredStatus' : 'settings.sttDisabledStatus');
  });
  document.getElementById('btn-save-stt')?.addEventListener('click', () => sendSttConfig(false));
  document.getElementById('btn-clear-stt')?.addEventListener('click', () => sendSttConfig(true));
  // A1: collapsed advanced panel — expand/collapse (session-memory state).
  document.getElementById('stt-advance-toggle')?.addEventListener('click', () => {
    sttAdvanceExpanded = !sttAdvanceExpanded;
    const body = document.getElementById('stt-advance-body');
    const toggle = document.getElementById('stt-advance-toggle');
    if (body) body.hidden = !sttAdvanceExpanded;
    if (toggle) toggle.setAttribute('aria-expanded', String(sttAdvanceExpanded));
  });

  // Tool result TTL section (#341) — element-level bindings on fresh nodes.
  bindTtlEvents();

  // Appearance section (v8.3.0 micOrb palette presets) — element-level
  // bindings on fresh nodes; commits persist + dispatch CHANGE_EVENT so the
  // live orb re-resolves its board. Gated off by ORB_SETTINGS_VISIBLE.
  if (ORB_SETTINGS_VISIBLE) bindAppearanceEvents(content);

  // Language selector
  document.getElementById('cfg-language')?.addEventListener('change', /** @this {HTMLSelectElement} */ function() {
    setLocale(this.value);
    renderSettings();
  });

  // Autostart toggle — server-authoritative: the toggle is only flipped by the
  // autostartStatusResult response (never optimistically), so a failed enable
  // (launchctl/schtasks error) leaves the UI showing the real state.
  document.getElementById('toggle-autostart')?.addEventListener('click', function() {
    const cur = state.autostartStatus;
    if (!cur || !cur.supported || autostartPendingSet !== null) return;
    autostartPendingSet = !cur.enabled;
    sendWs({ type: 'autostartSet', enabled: autostartPendingSet });
  });
  // Refresh status every time settings render (cheap; keeps toggle in sync
  // with CLI-side `nebflow autostart enable/disable`).
  sendWs({ type: 'autostartStatus' });

  // --- 服务商：新增/编辑/删除 ---
  // provider-add-tabs 批（2026-11-06）：这三条交互的**唯一实现**在
  // sidebar/providerPanel.js（类型标签 + 统一列表 + 单一表单骨架 + 一条保存腿），
  // 本函数不再绑任何 provider 面（旧的内联列表/新增/卡片点击/删除已整件退役）。
  // 面板由 renderSettings 尾部的 bindProviderPanel() 装配。

  // --- Advanced JSON editor ---
  document.getElementById('btn-toggle-json')?.addEventListener('click', () => {
    state.settingsShowJson = !state.settingsShowJson;
    const sec = document.getElementById('json-editor-section');
    if (sec) sec.style.display = state.settingsShowJson ? 'block' : 'none';
  });

  document.getElementById('btn-save-config')?.addEventListener('click', () => {
    const cfg = (/** @type {HTMLTextAreaElement} */ (document.getElementById('config-editor'))).value;
    try {
      JSON.parse(cfg);
      sendWs({type: 'updateConfig', config: cfg});
    } catch(e) {
      window.__showToast?.('Invalid JSON: ' + e.message, 'error');
    }
  });

  document.getElementById('btn-reload-config')?.addEventListener('click', () => {
    sendWs({type: 'getConfig'});
  });

  // --- Settings avatar section (dual state; click = Activity Bar avatar) ---
  // The click handler is NOT bound here: activityBar.js owns the account entry
  // (activateAccountEntry) and binds this element by document-level delegation,
  // which keeps the login popup reservation inside the user's own gesture.
  // The previous forwarding — synthesizing a click on #activity-avatar — carried
  // no transient user activation, so a real browser popup-blocked the login tab
  // and one click degraded into two (2026-09-15 session-handoff 案 3 ①).
  // Do not re-add a handler here: it would fire alongside the delegated one.
  // (The avatar's own rendering below stays in this module — it is view state,
  // not the entry.)

  // 「检查更新 / 立即更新 / 稍后」绑定已随 auth-trim 批（2026-10-20 作者令）删除：
  // 设置页更新功能退役（入口 + checkUpdate/doUpdate 发送 + updateCheck.js 消费链），
  // 未来由官网统一检测更新取代。

  // --- 「重启服务」按钮：已随 settings-ios-rows 批（2026-11-06 作者令「底部的重启
  //     服务去掉」）**整件移除** —— 按钮 + 两段式确认逻辑 + #restart-status 状态行
  //     + restartStatus/restartResult 两个模块级订阅（原在文件尾部）全删，前端
  //     对 WS `restart` 零发射面。后端 `case "restart"`（WebSocketRoutes）保留不动：
  //     它是引擎侧通用能力，其余消费方仍在，本批只摘 UI 入口。
  // --- 文件缓存：占用读数入画 + 清空入口（M2 · 设计 v1 §6.4/§7 表5） ---
  // 清空 = nfCacheReset()（索引 + Cache Storage 字节 + 会话内存 blob 全清；已铸的
  // blob URL 不受影响——URL 与字节源解耦，活动 viewer 继续渲染，下轮打开重新取数
  // 入账）。确认形态 = 两段式（按钮第二击即确认位，5 秒无第二击自动复位），同上方
  // btn-restart-gateway 先例：共用 #delete-box 弹窗其确认键文案是「删除」，复用会
  // 把「清空缓存」错标成删除。清空后读数即现「0 条 · 0 KB」= 清空反馈（诚实读数）。
  const cacheUsageEl = /** @type {HTMLElement|null} */ (document.getElementById('nf-cache-usage'));
  if (cacheUsageEl) paintNfCacheUsage(cacheUsageEl);
  const clearCacheBtn = /** @type {HTMLButtonElement|null} */ (document.getElementById('btn-clear-nf-cache'));
  if (clearCacheBtn && cacheUsageEl) {
    let cacheArmed = false;
    let cacheArmTimer = null;
    const cacheDisarm = () => {
      cacheArmed = false;
      if (cacheArmTimer) { clearTimeout(cacheArmTimer); cacheArmTimer = null; }
      clearCacheBtn.textContent = t('settings.fileCacheClear');
      clearCacheBtn.title = t('settings.fileCacheClear');
    };
    clearCacheBtn.addEventListener('click', async () => {
      if (!cacheArmed) {
        cacheArmed = true;
        clearCacheBtn.textContent = t('settings.fileCacheClearConfirm');
        clearCacheBtn.title = t('settings.fileCacheClearConfirm');
        cacheArmTimer = setTimeout(cacheDisarm, 5000);
        return;
      }
      cacheDisarm();
      clearCacheBtn.disabled = true;
      try { await nfCacheReset(); } finally { clearCacheBtn.disabled = false; }
      paintNfCacheUsage(cacheUsageEl);
    });
  }
}

// ── 重启进度面：整体退役（settings-ios-rows 批 2026-11-06）────────────────────
// 原 updateCheck.js 的两条订阅随该文件退役后迁到本文件模块级；「重启服务」入口
// 本轮被作者明令删除 ⇒ 唯一消费元素（#restart-status）不复存在，两条订阅
// （restartStatus / restartResult）随之整段删除，前端零消费面。WS 端
// `restartStatus`/`restartResult` 广播帧本身不受影响（引擎侧照旧发，只是没人听）。

// Delegated segment-editor listeners — bound ONCE at module scope, NOT inside
// bindSettingsEvents. renderSettings() re-runs on every serverConfig echo while
// the panel is open; #settings-content is a persistent container, so listeners
// bound to it inside bindSettingsEvents would accumulate and fire N× per event
// (duplicate setWorkSchedule saves). Delegating from document keeps exactly one
// listener for the whole app lifetime.
document.addEventListener('click', (e) => {
  const settings = document.getElementById('settings-content');
  if (!settings || !(e.target instanceof Element) || !settings.contains(e.target)) return;
  const rm = e.target.closest('.seg-remove');
  if (!rm) return;
  const row = rm.closest('.segment-row');
  if (row) row.remove();
  settings.querySelectorAll('#segment-list .segment-row .seg-label').forEach((el, i) => {
    el.textContent = t('settings.segmentLabel', { n: i + 1 });
  });
  markScheduleDirty();   // #334: local draft only — Save commits
});

// 时段选择器（原子段字段 = 整段一颗触发钮，js/timeWheel.js 单源）：
// 委托单点绑定——面板确认回写 dataset 后刷新行内跨零点徽标 + 落本地草稿。
// 精确输入行（.tw-in）在面板内、不走 settings 容器，故不再需要 change 委托。
attachTimeTriggers(document, {
  onRangeChange(btn) {
    const row = btn.closest('.segment-row');
    if (!row) return;
    updateSegmentRowHint(row);
    markScheduleDirty();   // #334: local draft only — Save commits
  },
});

// Listen for config validation errors
onMessage('error', (data) => {
  if (data.message && typeof data.message === 'string' && data.message.includes('Provider')) {
    // Show validation errors from backend.
    // notice-unify 批（2026-11-18）：本处曾是**第二份 toast**（自绘 .cfg-toast 玻璃卡
    // ＋自带 5s 生命周期）——并回全站唯一瞬时提示源 showToast（语义 = error；玻璃材质 /
    // 图标 / token 全部单源，见 scripts/check-notice-unify.mjs）。cfg-toast 类已删除。
    window.__showToast?.(data.message, 'error');
  }
});

// ---------- Session Sidebar ----------
export function formatSessionTime(ts) {
  if (!ts) return '';
  const d = new Date(ts);
  const now = new Date();
  const isToday = d.toDateString() === now.toDateString();
  const yesterday = new Date(now);
  yesterday.setDate(yesterday.getDate() - 1);
  const isYesterday = d.toDateString() === yesterday.toDateString();
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  if (isToday) return hh + ':' + mm;
  if (isYesterday) return t('time.yesterday') + ' ' + hh + ':' + mm;
  return (d.getMonth() + 1) + '/' + d.getDate() + ' ' + hh + ':' + mm;
}

/** Render a single session item into the given container. */
function renderOneSessionItem(s, container, opts = {}) {
  const inFolder = opts.inFolder || false;
  const item = document.createElement('div');
  const isSelected = state.selectedSessionIds.has(s.id);
  // 侧栏族（ui-unification-20261103-sidebar）：.ds-side-row = 形态唯一家
  // （design-system.css），.session-item 保留为 DOM 寻址钩子（JS 查询 + spec）。
  item.className = 'session-item ds-side-row'
    + (inFolder ? ' in-folder' : '')
    + (s.id === state.activeSessionId ? ' ds-side-row--active active' : '')
    + (state.pinnedSessions.has(s.id) ? ' ds-side-row--pinned pinned' : '')
    + (isSelected ? ' ds-side-row--selected selected' : '');
  item.dataset.id = s.id;
  // B3-2 生产者：会话行的跨重渲稳定 key（重渲后按 key 回焦，见 renderSessionSidebar）。
  item.dataset.focusKey = `session:${s.id}`;
  item.draggable = true;
  item.addEventListener('dragstart', (e) => {
    const selected = state.selectedSessionIds;
    if (selected.size > 1 && selected.has(s.id)) {
      e.dataTransfer.setData('text/plain', 'batch:' + [...selected].join(','));
    } else if (selected.size === 1 && selected.has(s.id)) {
      e.dataTransfer.setData('text/plain', 'batch:' + s.id);
    } else {
      e.dataTransfer.setData('text/plain', s.id);
    }
    e.dataTransfer.effectAllowed = 'move';
    item.classList.add('dragging', 'ds-side-row--dragging');
    showDeleteZone();
  });
  item.addEventListener('dragend', () => {
    item.classList.remove('dragging', 'ds-side-row--dragging');
    document.querySelectorAll('.folder-item.drag-over').forEach(el => el.classList.remove('drag-over'));
    hideDeleteZone();
  });
  const statusCls = getSessionStatusClass(s.id);
  const draft = state.sessionInputDrafts[s.id];
  // 行内文字形态走族内槽（.ds-side-title 主文案 / .ds-side-meta 时间与草稿），
  // 旧 class 全保留为钩子（重命名 contenteditable 与查询都按旧名）。
  const draftClean = draft && draft.text ? formatDraftPreview(draft.text) : '';
  const draftHtml = draftClean
    ? '<div class="session-draft ds-side-meta ds-side-meta--dim">' + escapeHtml(draftClean.slice(0, 60)) + '</div>'
    : '';
  const deleteBtnHtml = '<button class="session-delete ds-side-danger" title="' + t('session.delete') + '"><i data-lucide="x"></i></button>';
  item.innerHTML =
    '<div class="session-info">' +
    '<div class="session-name ds-side-title">' + escapeHtml(s.name) + '</div>' +
    (draftHtml || '<div class="session-time ds-side-meta">' + formatSessionTime(s.updatedAt || s.createdAt) + '</div>') +
    '</div>' +
    '<div class="session-status ' + statusCls + '">' +
    '<div class="status-spinner"><i data-lucide="loader-2"></i></div>' +
    '<div class="status-dot"></div>' +
    '</div>' +
    deleteBtnHtml;
  // Double-click to rename (only in normal mode)
  const nameEl = /** @type {HTMLElement} */ (item.querySelector('.session-name'));
  if (state.selectedSessionIds.size === 0) {
    nameEl.addEventListener('dblclick', (e) => {
      e.stopPropagation();
      nameEl.contentEditable = 'true';
      nameEl.focus();
      const range = document.createRange();
      range.selectNodeContents(nameEl);
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(range);
    });
    const finishRename = () => {
      nameEl.contentEditable = 'false';
      const newName = nameEl.textContent.trim();
      if (newName && newName !== s.name) {
        sendWs({type: 'renameSession', sessionId: s.id, name: newName});
      } else {
        nameEl.textContent = s.name;
      }
    };
    nameEl.addEventListener('blur', finishRename);
    bindImeGuard(nameEl);
    nameEl.addEventListener('keydown', (e) => {
      if (isImeComposing(e, nameEl)) return; // ⑤ 组字期间 ↑↓/Enter/Esc 交还输入法
      if (e.key === 'Enter') {
        e.preventDefault(); nameEl.blur();
      }
      if (e.key === 'Escape') { nameEl.textContent = s.name; nameEl.blur(); }
    });
  }
  if (state.selectedSessionIds.size === 0) {
    (/** @type {HTMLElement} */ (item.querySelector('.session-delete'))).onclick = (e) => {
      e.stopPropagation();
      if (typeof window.__showDeleteModal === 'function') window.__showDeleteModal(s.id, s.name);
    };
  }
  item.onclick = (e) => {
    if ((/** @type {Element} */ (e.target)).closest('.session-name[contenteditable="true"]')) return;
    if ((/** @type {Element} */ (e.target)).closest('.session-delete')) return;
    const hasSelection = state.selectedSessionIds.size > 0;
    if (e.ctrlKey || e.metaKey) {
      e.preventDefault();
      toggleSessionSelection(s.id);
    } else if (e.shiftKey && state.lastSelectedSessionId) {
      e.preventDefault();
      if (!hasSelection) state.lastSelectedSessionId = state.activeSessionId;
      selectSessionRange(state.lastSelectedSessionId, s.id);
    } else if (hasSelection) {
      // In multi-select: click selected item does nothing; click unselected exits multi-select and switches
      if (state.selectedSessionIds.has(s.id)) {
        // do nothing, keep selection
      } else {
        exitBatchMode();
        // Unified: any session switches the main panel
        switchToSession(s.id);
      }
    } else {
      // Unified session switching — all agents display in the main panel.
      // switchToSession handles folder context restoration.
      switchToSession(s.id);
    }
  };
  item.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    if (state.selectedSessionIds.size > 0) {
      showBatchCtxMenu(e.clientX, e.clientY);
    } else {
      showSessionCtxMenu(e.clientX, e.clientY, s.id);
    }
  });
  container.appendChild(item);
}

/** Update the main header's session name + brand based on the active session.
 *  Extracted from renderSessionSidebar so the "skip rebuild" fast path can
 *  still refresh the header without a full DOM rebuild. */
function updateHeaderSessionName() {
  const sessionNameEl = chatViews.primary?.dom?.sessionNameEl;
  const active = state.sessions.find(s => s.id === state.activeSessionId);
  if (active) {
    const agentName = active.agentName || ROOT_AGENT_KEY;
    // Show agent display name in center (session name is redundant when there's only one session).
    if (sessionNameEl) {
      // Root agent reads the SINGLE display-name read point (rootName.js): both
      // the in-session onboarding rename override (state.rootDisplayName) and the
      // persisted `displayName` live there. The old agentsData-only read was the
      // 「起名不影响 Header」 gap — it ignored the override and fell back to the
      // bare 'Nebula' literal whenever the agentsData row had not arrived.
      // N1 (unnamed-state batch 2026-10-06): UNNAMED root → the title area is an
      // EMPTY string — the mechanism name is a key, not a display fallback, and
      // the empty <span> keeps the header's center-slot layout intact (no jump).
      // Named root → display name as before; non-root agents keep their own name.
      const label = active.sessionKind === 'bot'
        ? (uiBridge.getBotDisplayNameForSession?.(active) || active.name || '新对话')
        : active.sessionKind === 'temp'
          ? (active.name || '新对话')
          : agentName === ROOT_AGENT_KEY
            ? (isRootNamed() ? rootDisplayName() : '')
            : agentDisplayName(agentName);
      sessionNameEl.textContent = label;
      sessionNameEl.style.display = '';
    }
  } else {
    if (sessionNameEl) { sessionNameEl.textContent = ''; sessionNameEl.style.display = 'none'; }
  }
}

// Onboarding rename → refresh the header center in place (author 2026-10-05:
// 「起名是会影响Header的标题的」). A rename does not change the session-list
// fingerprint, so no render path would otherwise fire; onboarding.js dispatches
// `nebflow-root-name-change` (event, not import — keeps the module graph acyclic).
window.addEventListener('nebflow-root-name-change', () => { updateHeaderSessionName(); });
window.addEventListener('bot-cache-updated', () => { updateHeaderSessionName(); });
window.addEventListener('bot-list-changed', () => { updateHeaderSessionName(); });

export function renderSessionSidebar(sessionData, activeId) {
  // B3-2：侧栏整表重建（`sessionList.innerHTML = ''` + 全量重排）会换掉当前聚焦的
  // `.session-item` / `.folder-item`。重渲前后按 key 回焦，Shift+] 的落脚点不再丢。
  const list = state.dom.sessionList;
  return withFocusKey(list instanceof HTMLElement ? list : null, () => renderSessionSidebarInner(sessionData, activeId));
}

/** 侧栏重建本体（重渲保焦包装见 renderSessionSidebar）。 */
function renderSessionSidebarInner(sessionData, activeId) {
  state.sessions = sessionData || [];
  syncBotArchivedFromSessions(state.sessions);
  const prevActiveId = state.activeSessionId;
  if (activeId) {
    state.activeSessionId = activeId;
    window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId: activeId } }));
  }
  const focusedSid = activeId || state.activeSessionId;
  if (focusedSid && isBotOrTempSessionId(focusedSid) && isBotSessionFocused(focusedSid)) {
    clearBotUnread(focusedSid);
  }
  // If active session changed (new session, agent session, delete active), reset chat area
  if (activeId && activeId !== prevActiveId) {
    saveSessionScrollState(prevActiveId, chatViews.primary?.dom?.chat);
    emit(window, 'AGENT_VIEW_REQUESTED', { sessionId: activeId });
    setActiveView(chatViews.primary);
    saveInputDraft(prevActiveId);
    resetChatForActiveSession();
    restoreInputDraft(activeId);
    clearMemoryCache();
  }

  // ── Performance: skip full DOM rebuild when nothing changed ──────────
  // sessionList and agentSessionList often carry identical data (especially during
  // initial load where both fire in sequence). Detect this and avoid the expensive
  // innerHTML='' + rebuild cycle. We compare a lightweight fingerprint: the set of
  // session ids + their updatedAt timestamps + expanded folders (folder
  // expand/collapse changes the DOM but not the session data).
  //
  // NOTE: activeId is deliberately NOT in the fingerprint. Switching the active
  // session only changes which item is highlighted — the in-place fast path below
  // toggles the `.active` class and refreshes the header without rebuilding 100+
  // DOM nodes. (Fix 4: session-switch sidebar performance.)
  const fingerprint =
    (sessionData || []).map(s => s.id + ':' + (s.updatedAt || 0) + ':' + (s.hasUnread ? 1 : 0)).sort().join(',') +
    '|folders:' + (state.folders || []).map(f => f.id + ':' + (f.parentId || '')).sort().join(';') +
    '|expanded:' + [...(state.expandedFolders || [])].sort().join(',') +
    '|pinned:' + [...(state.pinnedSessions || [])].sort().join(',') +
    '|selected:' + [...state.selectedSessionIds].sort().join(',') +
    '|rules:' + [...(state.foldersWithRules || [])].sort().join(',') +
    '|locale:' + getLocale();
  const sessionList = state.dom.sessionList;
  if (sessionList && sessionList._lastFingerprint === fingerprint) {
    // Data unchanged — just update active highlight in-place (much cheaper than rebuild).
    sessionList.querySelectorAll('.session-item').forEach(el => {
      el.classList.toggle('active', el.dataset.id === state.activeSessionId);
    });
    updateHeaderSessionName();
    return;
  }
  if (sessionList) sessionList._lastFingerprint = fingerprint;

  // Clean up localStorage for deleted sessions
  const currentIds = new Set((sessionData || []).map(s => s.id));
  try {
    const all = (() => { try { return JSON.parse(localStorage.getItem(getLsSessionsKey()) || '{}'); } catch(e) { return {}; } })();
    let changed = false;
    for (const key of Object.keys(all)) {
      if (!currentIds.has(key)) { delete all[key]; changed = true; }
    }
    if (changed) { try { localStorage.setItem(getLsSessionsKey(), JSON.stringify(all)); } catch(e) {} }
  } catch(e) {}
  // Session list DOM removed in single-session architecture — sidebar shows only scheduled tasks.
  // Sub-agent sessions are accessed via the flow canvas node popup.
  if (!sessionList) {
    updateHeaderSessionName();
    return;
  }
  sessionList.innerHTML = '';

  // Setup unified drop handler on sessionList (once)
  // VS Code-style: folder-wrapper is a "scope" — drop inside = move into folder, drop outside = move to root
  if (!sessionList._dropSetup) {
    sessionList._dropSetup = true;
    sessionList.addEventListener('dragover', (e) => {
      e.preventDefault();
      e.dataTransfer.dropEffect = 'move';
    });
    sessionList.addEventListener('drop', (e) => {
      e.preventDefault();
      // Clean up any drag-over highlights
      document.querySelectorAll('.folder-item.drag-over').forEach(el => el.classList.remove('drag-over'));
      const data = e.dataTransfer.getData('text/plain');
      if (!data) return;
      // Determine target folder: closest folder-wrapper = move into, none = move to root
      const folderWrapper = e.target.closest('.folder-wrapper');
      const targetFolderId = folderWrapper ? folderWrapper.dataset.folderId : null;
      if (data.startsWith('folder:')) {
        const fid = data.slice(7);
        if (fid && fid !== targetFolderId) {
          sendWs({ type: 'moveFolder', folderId: fid, parentId: targetFolderId });
        }
      } else if (data.startsWith('batch:')) {
        const ids = data.slice(6).split(',').filter(Boolean);
        ids.forEach(sid => sendWs({ type: 'moveSessionToFolder', sessionId: sid, folderId: targetFolderId }));
      } else {
        sendWs({ type: 'moveSessionToFolder', sessionId: data, folderId: targetFolderId });
      }
    });
    // Click on empty area clears active folder (VSCode-style)
    sessionList.addEventListener('click', (e) => {
      if (e.target === sessionList) {
        clearActiveFolder();
      }
    });
  }

  // ── Single-session architecture: only render the active session ──
  // Sub-agent sessions are accessed via the flow canvas node popup.
  const activeSession = (sessionData || []).find(s => s.id === state.activeSessionId);
  const visibleSessions = activeSession ? [activeSession] : (sessionData || []).slice(0, 1);

  // Sort sessions helper
  const sortSessions = (list) => [...list].sort((a, b) => {
    const pa = state.pinnedSessions.has(a.id) ? 1 : 0;
    const pb = state.pinnedSessions.has(b.id) ? 1 : 0;
    if (pb !== pa) return pb - pa;
    return (b.updatedAt || b.createdAt || 0) - (a.updatedAt || a.createdAt || 0);
  });

  // Group sessions and folders by agent
  const allFolders = state.folders || [];
  const agentGroups = {};
  visibleSessions.forEach(s => {
    const agent = s.agentName || ROOT_AGENT_KEY;
    if (!agentGroups[agent]) agentGroups[agent] = { sessions: [], folders: [] };
    agentGroups[agent].sessions.push(s);
  });
  allFolders.forEach(f => {
    const agent = f.agentName || ROOT_AGENT_KEY;
    if (!agentGroups[agent]) agentGroups[agent] = { sessions: [], folders: [] };
    agentGroups[agent].folders.push(f);
  });

  // Sort agent groups alphabetically
  const agentOrder = Object.keys(agentGroups).sort((a, b) => a.localeCompare(b));

  // Render each agent group
  agentOrder.forEach(agentName => {
    const group = agentGroups[agentName];

    // Agent group header (only when multiple agents exist)
    if (agentOrder.length > 1) {
      const header = document.createElement('div');
      header.className = 'agent-group-header ds-side-label ds-side-label--meta';
      header.textContent = agentDisplayLabel(agentName);
      sessionList.appendChild(header);
    }

    // Separate sessions by folder within this agent group
    const groupFolderIds = new Set(group.folders.map(f => f.id));
    const rootSessions = [];
    const sessionsByFolder = {};
    group.sessions.forEach(s => {
      if (s.folderId && groupFolderIds.has(s.folderId)) {
        if (!sessionsByFolder[s.folderId]) sessionsByFolder[s.folderId] = [];
        sessionsByFolder[s.folderId].push(s);
      } else {
        rootSessions.push(s);
      }
    });

    const sortedRoots = sortSessions(rootSessions);
    Object.keys(sessionsByFolder).forEach(fid => {
      sessionsByFolder[fid] = sortSessions(sessionsByFolder[fid]);
    });

    const agentFolders = group.folders.filter(f => !f.parentId);
    agentFolders.sort((a, b) => a.name.localeCompare(b.name));

    // Build mixed list of root sessions and folders
    const mixedItems = [];
    sortedRoots.forEach(s => {
      mixedItems.push({ type: 'session', data: s, pinned: state.pinnedSessions.has(s.id), time: s.updatedAt || s.createdAt || 0 });
    });
    agentFolders.forEach(f => {
      mixedItems.push({ type: 'folder', data: f, pinned: state.pinnedFolders.has(f.id) });
    });
    mixedItems.sort((a, b) => {
      if (b.pinned !== a.pinned) return b.pinned ? 1 : -1;
      if (a.type !== b.type) return a.type === 'folder' ? -1 : 1;
      if (a.type === 'folder') return a.data.name.localeCompare(b.data.name);
      return b.time - a.time;
    });

    // Render items
    let hasPinned = false;
    let renderedDivider = false;
    mixedItems.forEach(item => {
      if (item.pinned) {
        hasPinned = true;
      } else if (hasPinned && !renderedDivider) {
        const divider = document.createElement('div');
        divider.className = 'session-divider';
        sessionList.appendChild(divider);
        renderedDivider = true;
      }
      if (item.type === 'session') {
        renderOneSessionItem(item.data, sessionList, { inFolder: false });
      } else {
        renderFolderItem(item.data, sessionsByFolder[item.data.id] || [], sessionList);
      }
    });
  });
  if (typeof lucide !== 'undefined') createIconsIn(sessionList);
  updateHeaderSessionName();
  computeAgentStates();
}

// Persist sessionInputDrafts to localStorage (strip transient skill/ask mode)
function persistDrafts() {
  const stripped = {};
  for (const [sid, draft] of Object.entries(state.sessionInputDrafts)) {
    stripped[sid] = { text: draft.text, attachments: draft.attachments };
  }
  try { localStorage.setItem(getLsDraftsKey(), JSON.stringify(stripped)); } catch(e) {}
}

// Save current input box content as draft for the given session
export function saveInputDraft(sessionId, view) {
  view = view || activeView || chatViews.primary;
  if (!sessionId || !view?.dom?.input) return;
  const text = view.dom.input.value;
  setDraft(draftKeyForSession(sessionId), text);
  const attachments = view.pendingAttachments;
  const skillMode = view.skillMode ? {
    name: view.skillModeName,
    desc: view.skillModeDesc,
    argHint: view.skillModeArgHint,
  } : null;
  const askMode = !!view.stream.askMode;
  if (text.trim() !== '' || attachments.length > 0 || skillMode || askMode) {
    state.sessionInputDrafts[sessionId] = {
      text,
      attachments: JSON.parse(JSON.stringify(attachments)),
      skillMode,
      askMode,
    };
    if (unarchiveBotSession(sessionId)) {
      void persistBotSessionArchive(sessionId, false);
      emit(window, EVENTS.BOT_SESSION_ARCHIVE_CHANGED, { sessionId, archived: false });
    }
  } else {
    delete state.sessionInputDrafts[sessionId];
  }
  persistDrafts();
  updateSessionDraftDisplay(sessionId);
}

/** Lightweight in-place update of a single session's draft/time display in the sidebar.
 *  Avoids a full renderSessionSidebar rebuild — just swaps the draft text or timestamp
 *  in the existing DOM node. */
function updateSessionDraftDisplay(sessionId) {
  if (!sessionId || !state.dom.sessionList) return;
  const item = state.dom.sessionList.querySelector('.session-item[data-id="' + sessionId + '"]');
  if (!item) return;
  const infoEl = item.querySelector('.session-info');
  if (!infoEl) return;
  const draft = state.sessionInputDrafts[sessionId];
  const existingDraft = infoEl.querySelector('.session-draft');
  const existingTime = infoEl.querySelector('.session-time');
  const rawText = (draft && draft.text && draft.text.trim()) ? draft.text : getDraft(draftKeyForSession(sessionId));
  if (rawText && rawText.trim()) {
    const draftText = formatDraftPreview(rawText).slice(0, 60);
    if (existingDraft) {
      existingDraft.textContent = draftText;
    } else {
      if (existingTime) existingTime.remove();
      const el = document.createElement('div');
      el.className = 'session-draft';
      el.textContent = draftText;
      infoEl.appendChild(el);
    }
  } else {
    if (existingDraft) {
      existingDraft.remove();
    }
    if (!existingTime) {
      const session = (state.sessions || []).find(s => s.id === sessionId);
      if (session) {
        const el = document.createElement('div');
        el.className = 'session-time';
        el.textContent = formatSessionTime(session.updatedAt || session.createdAt);
        infoEl.appendChild(el);
      }
    }
  }
}

// Restore input box content from draft for the given session
export function restoreInputDraft(sessionId, view) {
  view = view || chatViews.primary;
  if (!view?.dom?.input) return;
  const input = view.dom.input;
  const ticket = (view._draftRestoreTicket = (view._draftRestoreTicket || 0) + 1);
  const draft = state.sessionInputDrafts[sessionId];
  const storeText = getDraft(draftKeyForSession(sessionId));
  const textToRestore = storeText || (draft && typeof draft.text === 'string' && draft.text.trim() ? draft.text : '');
  if (textToRestore || draft) {
    setComposerText(input, textToRestore);
    view.pendingAttachments = Array.isArray(draft?.attachments) ? JSON.parse(JSON.stringify(draft.attachments)) : [];
    import('./chat.js').then(({ renderAttachmentPreview }) => {
      if (view._draftRestoreTicket !== ticket) return;
      setActiveView(view);
      renderAttachmentPreview({ attPreviewEl: view.dom?.attPreview, attachments: view.pendingAttachments });
    });
  } else {
    input.value = '';
    input.style.height = 'auto';
    view.pendingAttachments = [];
    if (view.dom.attPreview) view.dom.attPreview.innerHTML = '';
  }
  import('./input.js').then(({ applyInputModes }) => {
    setActiveView(view);
    applyInputModes(draft?.skillMode, draft?.askMode);
  });
}

// Reset chat area for the current activeSessionId (used after session list updates)
export function resetChatForActiveSession() {
  const pv = chatViews.primary;
  if (!pv) return;
  // CRITICAL: sync the view's sessionId so findViewBySessionId can route
  // historyPage and streaming events to this view after session switch.
  pv.sessionId = state.activeSessionId;
  setActiveView(pv);
  pv.stream.aiText = '';
  pv.stream.currentAiBubble = null;
  pv.stream.currentThinkingBubble = null;
  pv.stream.thinkingText = '';
  pv.stream.agentBubbles = {};
  pv.stream.activeAgentId = null;
  Object.keys(state.sessionToolCards).forEach(sid => {
    if (state.sessionToolCards[sid]) state.sessionToolCards[sid].remove();
  });
  state.sessionToolCards = {};
  const sid = state.activeSessionId;
  pauseSessionPrefetch();
  const isStreaming = state.busySessionIds.has(sid);
  const cached = sid ? getCachedSessionHistory(sid) : null;

  pv.resetPagination();
  pv.pagination.offset = cached ? cached.offset : 0;
  pv.pagination.total = cached ? cached.total : 0;
  pv.pagination.hasMore = cached ? !!cached.hasMore : false;
  pv.pagination.pendingInitialLoad = !cached;
  pv.pagination.pendingReconcile = !!cached;
  cancelThinkingRAF();
  // Clear queue bar for the new session and re-render with this session's queue
  if (pv.dom.queueBar) {
    pv.dom.queueBar.innerHTML = '';
    pv.dom.queueBar.classList.remove('visible');
  }
  window.dispatchEvent(new CustomEvent('queuebar-refresh', { detail: { sessionId: state.activeSessionId } }));
  syncNotificationsForSession();
  syncAskPlacement();

  if (cached && Array.isArray(cached.messages)) {
    // Cache HIT: render immediately (0ms), keep spinner hidden, and reconcile silently in background.
    replayHistoryPageInitialLoad({
      type: 'historyPage',
      sessionId: sid,
      messages: cached.messages,
      total: cached.total,
      offset: cached.offset,
      hasMore: cached.hasMore,
      pageFingerprint: cached.pageFingerprint,
      _fromCache: true,
      _scrollTop: cached.scrollTop,
      _atBottom: cached.atBottom,
    }, pv);
    pv.pagination.pendingReconcile = true;
    sendTrackedGetHistory(pv, sid, {
      limit: 20,
      maxBytes: 512 * 1024,
      ...(cached.pageFingerprint ? { knownFingerprint: cached.pageFingerprint } : {}),
    });
  } else {
    cleanupCardIframes(pv.dom.chat);
    pv.dom.chat.innerHTML = '';
    pv.dom.chat.scrollTop = 0;
    pv.dom.chat.querySelectorAll('.history-loader, .history-end').forEach(el => el.remove());
    syncScrollPill(pv, true);

    const activeMeta = sid && Array.isArray(state.sessions)
      ? state.sessions.find((s) => s && s.id === sid)
      : null;
    if (activeMeta && (activeMeta._pending || activeMeta._justCreated)) {
      activeMeta._justCreated = false;
      pv.pagination.pendingInitialLoad = false;
      pv.pagination.pendingReconcile = false;
      pv.pagination.hasMore = false;
      hideHistoryLoader();
    } else if (sid) {
      if (typeof window !== 'undefined' && /** @type {any} */ (window).__CROSS_DEVICE_CACHE__?.messageCacheEnabled) {
        const paginationAtStart = pv.pagination;
        void getLocalBotHistoryPage(sid, 'tail').then((bHit) => {
          if (bHit && Array.isArray(bHit.messages) && pv.sessionId === sid && pv.pagination === paginationAtStart && pv.pagination.pendingInitialLoad) {
            hideHistoryLoader();
            pv.pagination.pendingInitialLoad = false;
            pv.pagination.pendingReconcile = true;
            replayHistoryPageInitialLoad({
              type: 'historyPage',
              sessionId: sid,
              messages: bHit.messages,
              total: bHit.total,
              offset: bHit.offset,
              hasMore: bHit.hasMore,
              pageFingerprint: bHit.pageFingerprint,
              _fromCache: true,
              _scrollTop: bHit.scrollTop,
              _atBottom: bHit.atBottom,
            }, pv);
            sendTrackedGetHistory(pv, sid, {
              limit: 20,
              maxBytes: 512 * 1024,
              ...(bHit.pageFingerprint ? { knownFingerprint: bHit.pageFingerprint } : {}),
            }, { onTimeout: () => { try { hideHistoryLoader(); } catch (_) {} } });
          } else {
            sendTrackedGetHistory(pv, sid, { limit: 20, maxBytes: 512 * 1024 }, {
              onTimeout: () => { try { hideHistoryLoader(); } catch (_) {} },
            });
          }
        }).catch(() => {
          sendTrackedGetHistory(pv, sid, { limit: 20, maxBytes: 512 * 1024 }, {
            onTimeout: () => { try { hideHistoryLoader(); } catch (_) {} },
          });
        });
      } else {
        sendTrackedGetHistory(pv, sid, { limit: 20, maxBytes: 512 * 1024 }, {
          onTimeout: () => { try { hideHistoryLoader(); } catch (_) {} },
        });
        const paginationAtStart = pv.pagination;
        getCachedSessionHistoryAsync(sid).then((idbHit) => {
          if (!idbHit || !Array.isArray(idbHit.messages)) return;
          if (pv.sessionId !== sid || pv.pagination !== paginationAtStart || !pv.pagination.pendingInitialLoad) return;
          hideHistoryLoader();
          pv.pagination.pendingInitialLoad = false;
          pv.pagination.pendingReconcile = true;
          replayHistoryPageInitialLoad({
            type: 'historyPage',
            sessionId: sid,
            messages: idbHit.messages,
            total: idbHit.total,
            offset: idbHit.offset,
            hasMore: idbHit.hasMore,
            pageFingerprint: idbHit.pageFingerprint,
            _fromCache: true,
            _scrollTop: idbHit.scrollTop,
            _atBottom: idbHit.atBottom,
          }, pv);
        });
      }
    }

    // Restore buffered thinking + text
    const pendingData = state.pendingRestore[sid];
    const thinkingBuf = state.sessionThinkingBuffers[sid] || pendingData?.thinking;
    const textBuf = state.sessionTexts[sid] || pendingData?.text;
    if (thinkingBuf || textBuf) {
      const chat = pv.dom.chat;

      if (thinkingBuf) {
        pv.stream.thinkingText = thinkingBuf;
        const hasText = !!textBuf;
        const done = hasText || !isStreaming;
        const row = document.createElement('div');
        row.className = 'row ai thinking-row';
        const bubble = document.createElement('div');
        bubble.className = 'bubble ai thinking-bubble' + (done ? ' thinking-done' : '');
        const label = document.createElement('div');
        label.className = 'thinking-label' + (done ? ' collapsible' : '');
        label.textContent = t('chat.thinkingLabel');
        const content = document.createElement('div');
        content.className = 'thinking-content';
        if (done) {
          content.style.display = 'none';
          label.classList.add('expanded');
          label.onclick = () => {
            const visible = content.style.display !== 'none';
            content.style.display = visible ? 'none' : '';
            label.classList.toggle('expanded', !visible);
          };
        } else {
          // 重连折叠持久批（2026-10-20）口径对齐（残片清理批 2026-10-29）：busy
          // 重建面恒折叠 —— 会话切换重放腿与 historyReplay 同一契约，不得把缓冲
          // 的思考全文摊开；用户可点 label 手动展开。
          content.style.display = 'none';
          bindCollapsibleToggle(label, () => content);
        }
        // 残片清理批：重放补发的 thinking 段按历史渲染，不带流式游标（与
        // historyReplay 同批语义；真仍在飞的轮次由 live 增量帧的 rAF 自带游标）。
        content.innerHTML = renderMarkdownWithMath(pv.stream.thinkingText, true, { cache: done });
        bubble.appendChild(label);
        bubble.appendChild(content);
        row.appendChild(bubble);
        chat.appendChild(row);
        pv.stream.currentThinkingBubble = done ? null : bubble;
      }

      if (textBuf) {
        pv.stream.aiText = textBuf;
        const row = document.createElement('div');
        row.className = 'row ai';
        pv.stream.currentAiBubble = document.createElement('div');
        pv.stream.currentAiBubble.className = 'bubble ai';
        // 追加批（2026-11-22）：身份取服务端戳（sessionTextIdentity 与 sessionTexts 同写；
        // 仅剩 pendingRestore 时取其落盘的 isRoot）。root ⇒ 报告面（与主腿同款）；
        // 非 root / 缺戳 ⇒ 下方原全文渲染逐字不变。
        const txtRoot = state.sessionTexts[sid] ? state.sessionTextIdentity[sid] === true : pendingData?.isRoot === true;
        if (!applyReplayFace(pv.stream.currentAiBubble, pv.stream.aiText, { root: txtRoot, streaming: isStreaming, cache: !isStreaming })) {
          pv.stream.currentAiBubble.innerHTML = renderMarkdownWithMath(pv.stream.aiText, true, { cache: !isStreaming, stream: isStreaming }) + (isStreaming ? '<span class="cursor"></span>' : '');
        }
        row.appendChild(pv.stream.currentAiBubble);
        chat.appendChild(row);
        if (!isStreaming) {
          pv.stream.currentAiBubble = null;
          pv.stream.aiText = '';
        }
      }

      smartScroll();
    } else if (sid) {
      // 骨架占位卡整件退役（作者令 2026-11-05 12:28「我们目前的逻辑是通过一个卡片来
      // 显示加载过程 进来就应该是加载好的 这个占位逻辑多余了」；实拍形态 = 聊天流顶部
      // 4 条大圆角占位泡，含右侧用户位**绿泡**）。
      // 🔴 旧形态的真 bug：本支每次重渲都挂，摘除却只发生在 historyPage 帧 ⇒ 已渲染
      // 真消息的会话重渲后「占位与真内容同框」，且没有新 historyPage 到达时占位永不
      // 退场。现在：线程**真的空**（一条消息都没渲染）才出一条细加载行 —— 既有
      // `.history-loader`（spinner + 「加载中…」，与翻页加载同一个件，非卡片/非气泡
      // 形态），historyPage 到场由 main.js 处理器同帧摘除。三档判据因此仍分开：
      // 加载中 = 这一行；有内容 = 零占位；失败/空态各有自己的面（不吃本条）。
      if (!pv.dom.chat.children.length && pv.pagination.pendingInitialLoad) showHistoryLoader();
    }

    if (state.sessionPendingTools[sid]) {
      renderToolPending(state.sessionPendingTools[sid].label, sid);
    }
  }

  const isBusy = isStreaming;
  pv.dom.sendBtn.style.display = isBusy ? 'none' : 'flex';
  pv.dom.stopBtn.style.display = isBusy ? 'flex' : 'none';

  stopSpinner();

  const activeMeta = Array.isArray(state.sessions) ? state.sessions.find((s) => s.id === sid) : null;
  const skipAutoFocus = activeMeta?.sessionKind === 'bot' || document.body.classList.contains('mobile-layer');
  if (!isBusy && !skipAutoFocus) pv.dom.input.focus();

  // 任务面换血（ReminderIsland 复刻批 2026-11-02）：本槽位渲染 = 待办列表
  //（renderTodoTaskList；旧 delegate 链块渲染 taskList.renderTaskList 代码零删除、
  // 本面零触发——模块仍被 todoFace/mobile/taskPanel 引用，数据面活在别面）。
  renderTodoTaskList(sid);
  if (state.updateBgTasksUI) state.updateBgTasksUI();
  if (state.updateBgAgentIndicator) state.updateBgAgentIndicator();
  if (state.updateBypassToggle) state.updateBypassToggle(pv);
}

export function deleteSession(sessionId) {
  // Release any live card iframe observers/browsing contexts for this
  // session's messages before the DOM is dropped (P0-1/P1-5).
  if (activeView?.dom?.chat && state.activeSessionId === sessionId) {
    cleanupCardIframes(activeView.dom.chat);
  }
  delete state.sessionInputDrafts[sessionId];
  clearDraft(draftKeyForSession(sessionId));
  evictSessionHistoryCache(sessionId);
  state.unreadSessions.delete(sessionId);
  state.markedUnreadSessions.delete(sessionId);
  state.pinnedSessions.delete(sessionId);
  // Session-keyed runtime state — purge so deleted sessions don't accumulate
  // stale buffers/DOM refs over the app's lifetime (P1-5).
  state.attentionSessions.delete(sessionId);
  state.busySessionIds.delete(sessionId);
  state.compactingSessionIds.delete(sessionId);
  state.selectedSessionIds.delete(sessionId);
  if (state.lastSelectedSessionId === sessionId) state.lastSelectedSessionId = null;
  delete state.sessionBusyTimeouts[sessionId];
  delete state.sessionTexts[sessionId];
  delete state.sessionAskBuffers[sessionId];
  delete state.sessionToolCards[sessionId];
  delete state.sessionPendingTools[sessionId];
  delete state.sessionPendingAiMessages[sessionId];
  // state.sessionTasks 已随旧任务区退役移除（2026-09-05 裁定）——无需清理
  delete state.sessionThinkingBuffers[sessionId];
  delete state.sessionBgTasks[sessionId];
  delete state.sessionBgAgents[sessionId];
  delete state.sessionModelInfo[sessionId];
  // Hidden bg-agent popup views hold full DOM containers keyed by sessionId.
  import('./bgAgentPopup.js').then(({ removeStepView }) => removeStepView(sessionId)).catch(() => {});
  // D2 (mem-diagnosis 20260907): purge the remaining session-keyed state —
  // messageQueue holds queued-message entries, pendingRestore/turn*/safetyModes
  // hold per-session buffers/flags, and agentStateTimers holds a live debounce
  // timer for the session's agent — all otherwise linger for the app lifetime.
  // (Capture the agent name BEFORE its map entry goes.)
  const agentName = state.sessionAgentMap[sessionId];
  delete state.sessionAgentMap[sessionId];
  if (agentName && state.agentStateTimers[agentName]) {
    clearTimeout(state.agentStateTimers[agentName]);
    delete state.agentStateTimers[agentName];
  }
  delete state.messageQueue[sessionId];
  delete state.pendingRestore[sessionId];
  delete state.turnStartTimes[sessionId];
  delete state.turnExpecting[sessionId];
  state.frozenSessions.delete(sessionId);
  state.answeredPermissions.delete(sessionId);
  delete state.safetyModes[sessionId];
  // Card accumulator entries for the deleted session's cards are orphans too.
  resetCardAccumulator();
  // Sync the persisted queue copy — otherwise the next page reload resurrects
  // the deleted session's queued messages from localStorage (restoreQueue).
  import('./input.js').then(({ persistQueue }) => persistQueue()).catch(() => {});
  persistUnread();
  persistMarkedUnread();
  persistPinned();
  persistDrafts();
  // 选区解释标注（设备本地 IDB）随会话连带清理（作者新设计口径：聊天记录/ask 属
  // 设备级本地数据；会话删除不该在本地留下再也点不开的孤儿标记）。
  void import('./explainStore.js').then(({ purgeSession }) => purgeSession(sessionId)).catch(() => {});
  sendWs({type: 'deleteSession', sessionId});
}

export function deleteFolder(folderId) {
  // Remove from local state immediately so UI reflects deletion without waiting for server.
  // Cascading: collect all descendant folder IDs (children, grandchildren, etc.)
  const allFolders = state.folders || [];
  const descendantIds = (fid) => {
    const children = allFolders.filter(f => f.parentId === fid).map(f => f.id);
    return children.concat(children.flatMap(descendantIds));
  };
  const idsToRemove = new Set([folderId, ...descendantIds(folderId)]);
  state.folders = allFolders.filter(f => !idsToRemove.has(f.id));
  renderSessionSidebar(state.sessions, state.activeSessionId);
  sendWs({type: 'deleteFolder', folderId});
}

// ---------- Session status state machine ----------
// Priority: attention > busy > marked unread > unread > idle
// Only one indicator visible at a time, controlled by a single CSS class.
// Attention takes priority so AskUser/permission prompts are visible.
//
// 压缩中无独立可见态（作者令 2026-10-09 ①「『压缩中』可见指示列为拆除项」，
// compaction-pill-remove 批）：compactingSessionIds 仅剩功能职责（输入闸 /
// 排队闸），侧栏会话/文件夹行不再显示压缩指示（压缩 spinner 元素与样式已拆）。

function getSessionStatusClass(sessionId) {
  if (state.attentionSessions.has(sessionId)) return 'attention';
  if (state.busySessionIds.has(sessionId)) return 'busy';
  if (state.markedUnreadSessions.has(sessionId) || state.unreadSessions.has(sessionId)) return 'unread';
  return '';
}

function persistMarkedUnread() {
  try {
    localStorage.setItem(deviceScopedKey('marked_unread'), JSON.stringify([...state.markedUnreadSessions]));
  } catch(e) {}
}

function persistUnread() {
  try {
    localStorage.setItem(deviceScopedKey('unread'), JSON.stringify([...state.unreadSessions]));
  } catch(e) {}
}

export { persistUnread };

function persistPinned() {
  try {
    localStorage.setItem(deviceScopedKey('pinned'), JSON.stringify([...state.pinnedSessions]));
  } catch(e) {}
}

// ---------- Session context menu ----------

let activeCtxMenu = null;

function dismissCtxMenu() {
  if (activeCtxMenu) { activeCtxMenu.remove(); activeCtxMenu = null; }
}

function showSessionCtxMenu(x, y, sessionId) {
  dismissCtxMenu();
  const isPinned = state.pinnedSessions.has(sessionId);
  const session = state.sessions.find(s => s.id === sessionId);
  const currentFolderId = session?.folderId || null;

  // Build folder submenu HTML — unified list, no agent filtering
  const agentFolders = state.folders || [];
  let folderSubHtml = '';
  if (currentFolderId !== null) {
    folderSubHtml += '<div class="ctx-sub" data-folder-id="">' + t('ctx.removeFolder') + '</div>';
  }
  if (agentFolders.length > 0) {
    agentFolders.forEach(f => {
      if (f.id !== currentFolderId) {
        folderSubHtml += '<div class="ctx-sub" data-folder-id="' + f.id + '">' + escapeHtml(f.name) + '</div>';
      }
    });
  }
  if (!folderSubHtml) {
    folderSubHtml = '<div class="ctx-disabled">' + t('ctx.noFolders') + '</div>';
  }

  const menu = document.createElement('div');
  menu.className = 'session-ctx-menu';
  menu.innerHTML =
    '<div class="ctx-item" data-action="mark-unread">' + t('ctx.markUnread') + '</div>' +
    '<div class="ctx-item" data-action="toggle-pin">' + (isPinned ? t('ctx.unpin') : t('ctx.pin')) + '</div>' +
    '<div class="ctx-separator"></div>' +
    '<div class="ctx-item ctx-has-sub" data-action="move-to-folder">' + t('ctx.moveToFolder') + ' <span style="float:right;color:var(--color-frame-text-muted)">▸</span></div>' +
    '<div class="ctx-submenu" id="ctx-folder-submenu">' + folderSubHtml + '</div>';
  document.body.appendChild(menu);
  menu.style.left = x + 'px';
  menu.style.top = y + 'px';

  menu.querySelector('[data-action="mark-unread"]').addEventListener('click', () => {
    state.markedUnreadSessions.add(sessionId);
    state.unreadSessions.delete(sessionId);
    persistUnread();
    persistMarkedUnread();
    updateSessionStatus(sessionId);
    dismissCtxMenu();
  });
  menu.querySelector('[data-action="toggle-pin"]').addEventListener('click', () => {
    if (isPinned) state.pinnedSessions.delete(sessionId);
    else state.pinnedSessions.add(sessionId);
    persistPinned();
    renderSessionSidebar(state.sessions, state.activeSessionId);
    dismissCtxMenu();
  });

  // Submenu interactions
  const subTrigger = menu.querySelector('[data-action="move-to-folder"]');
  const subMenu = /** @type {HTMLElement} */ (menu.querySelector('#ctx-folder-submenu'));
  let subTimer = null;

  subTrigger.addEventListener('mouseenter', () => {
    subTimer = setTimeout(() => { subMenu.style.display = 'block'; }, 100);
  });
  subTrigger.addEventListener('mouseleave', () => {
    if (subTimer) clearTimeout(subTimer);
  });
  subMenu.addEventListener('mouseenter', () => {
    if (subTimer) clearTimeout(subTimer);
  });
  subMenu.addEventListener('mouseleave', () => {
    subMenu.style.display = 'none';
  });

  subMenu.querySelectorAll('.ctx-sub').forEach(el => {
    el.addEventListener('click', () => {
      const fid = (/** @type {HTMLElement} */ (el)).dataset.folderId;
      sendWs({ type: 'moveSessionToFolder', sessionId, folderId: fid || null });
      dismissCtxMenu();
    });
  });

  activeCtxMenu = menu;
}

// ---------- Batch Selection Context Menu ----------

function showBatchCtxMenu(x, y) {
  dismissCtxMenu();
  const count = state.selectedSessionIds.size;
  const allCount = state.sessions.length;
  const menu = document.createElement('div');
  menu.className = 'session-ctx-menu';
  menu.innerHTML =
    '<div class="ctx-item" data-action="batch-select-all">' + (count === allCount ? t('ctx.deselectAll') : t('ctx.selectAll', { count: allCount })) + '</div>' +
    '<div class="ctx-separator"></div>' +
    '<div class="ctx-item" data-action="batch-delete">' + t('ctx.batchDelete', { count }) + '</div>' +
    '<div class="ctx-item" data-action="batch-cancel">' + t('ctx.batchCancel') + '</div>';
  document.body.appendChild(menu);
  menu.style.left = x + 'px';
  menu.style.top = y + 'px';

  menu.querySelector('[data-action="batch-select-all"]').addEventListener('click', () => {
    const allIds = state.sessions.map(s => s.id);
    const allSelected = allIds.every(id => state.selectedSessionIds.has(id));
    if (allSelected) {
      state.selectedSessionIds.clear();
    } else {
      allIds.forEach(id => state.selectedSessionIds.add(id));
    }
    state.lastSelectedSessionId = null;
    updateBatchToolbar();
    renderSessionSidebar(state.sessions, state.activeSessionId);
    dismissCtxMenu();
  });
  menu.querySelector('[data-action="batch-delete"]').addEventListener('click', () => {
    if (state.selectedSessionIds.size > 0) {
      showBatchDeleteModalLazy();
    }
    dismissCtxMenu();
  });
  menu.querySelector('[data-action="batch-cancel"]').addEventListener('click', () => {
    exitBatchMode();
    dismissCtxMenu();
  });
  activeCtxMenu = menu;
}

// ---------- Batch Selection Logic ----------

export function toggleSessionSelection(sessionId) {
  if (state.selectedSessionIds.has(sessionId)) {
    state.selectedSessionIds.delete(sessionId);
  } else {
    state.selectedSessionIds.add(sessionId);
  }
  state.lastSelectedSessionId = sessionId;
  updateBatchToolbar();
  // Full re-render to keep selection visuals consistent with Shift+select
  renderSessionSidebar(state.sessions, state.activeSessionId);
}

function selectSessionRange(fromId, toId) {
  const fromSession = state.sessions.find(s => s.id === fromId);
  const toSession = state.sessions.find(s => s.id === toId);
  if (!fromSession || !toSession) return;

  const fromFolder = fromSession.folderId || null;
  const toFolder = toSession.folderId || null;

  if (fromFolder !== toFolder) {
    // Different levels — just select both, no range
    state.selectedSessionIds.add(fromId);
    state.selectedSessionIds.add(toId);
  } else {
    // Same level — select range within this level only
    const sameLevel = state.sessions.filter(s => (s.folderId || null) === fromFolder);
    sameLevel.sort((a, b) => {
      if (!fromFolder) {
        const pa = state.pinnedSessions.has(a.id) ? 1 : 0;
        const pb = state.pinnedSessions.has(b.id) ? 1 : 0;
        if (pb !== pa) return pb - pa;
      }
      return (b.updatedAt || b.createdAt || 0) - (a.updatedAt || a.createdAt || 0);
    });
    const fromIdx = sameLevel.findIndex(s => s.id === fromId);
    const toIdx = sameLevel.findIndex(s => s.id === toId);
    if (fromIdx === -1 || toIdx === -1) return;
    const start = Math.min(fromIdx, toIdx);
    const end = Math.max(fromIdx, toIdx);
    for (let i = start; i <= end; i++) {
      state.selectedSessionIds.add(sameLevel[i].id);
    }
  }
  state.lastSelectedSessionId = toId;
  updateBatchToolbar();
  renderSessionSidebar(state.sessions, state.activeSessionId);
}

export function exitBatchMode() {
  state.selectedSessionIds.clear();
  state.lastSelectedSessionId = null;
  updateBatchToolbar();
  renderSessionSidebar(state.sessions, state.activeSessionId);
}

function updateBatchToolbar() {
  // Floating toolbar removed — batch actions are via drag-to-delete-zone or context menu
  const count = state.selectedSessionIds.size;
  let bar = document.getElementById('multi-select-bar');
  if (count === 0 && bar) bar.remove();
}

let _deleteZone = null;

function showDeleteZone() {
  const panel = document.getElementById('panel-sessions');
  if (!panel) return;
  if (_deleteZone) return;
  const zone = document.createElement('div');
  zone.className = 'delete-drop-zone';
  const count = state.selectedSessionIds.size;
  zone.innerHTML =
    '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="3 6 5 6 21 6"/><path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2"/></svg>' +
    '<span>' + (count > 1 ? t('session.dropDeleteCount', { count }) : t('session.dropDelete')) + '</span>';
  zone.addEventListener('dragover', (e) => {
    e.preventDefault();
    e.dataTransfer.dropEffect = 'move';
    zone.classList.add('active');
  });
  zone.addEventListener('dragleave', () => {
    zone.classList.remove('active');
  });
  zone.addEventListener('drop', (e) => {
    e.preventDefault();
    zone.classList.remove('active');
    const data = e.dataTransfer.getData('text/plain');
    // Handle folder drop
    if (data.startsWith('folder:')) {
      const fid = data.slice(7);
      const f = state.folders.find(x => x.id === fid);
      if (f && typeof window.__showDeleteFolderModal === 'function') {
        window.__showDeleteFolderModal(fid, f.name);
      }
      return;
    }
    let ids = [];
    if (data.startsWith('batch:')) {
      ids = data.slice(6).split(',').filter(Boolean);
    } else if (data) {
      ids = [data];
    }
    if (ids.length > 0) {
      // If already in selection mode, show batch delete confirmation
      if (state.selectedSessionIds.size > 1) {
        showBatchDeleteModalLazy();
      } else {
        // Single drag — confirm delete
        const sid = ids[0];
        const s = state.sessions.find(x => x.id === sid);
        if (s && typeof window.__showDeleteModal === 'function') {
          window.__showDeleteModal(sid, s.name);
        }
      }
    }
  });
  panel.appendChild(zone);
  _deleteZone = zone;
}

function hideDeleteZone() {
  if (_deleteZone) {
    _deleteZone.remove();
    _deleteZone = null;
  }
}

export function batchDeleteSelected() {
  const ids = [...state.selectedSessionIds];
  if (ids.length === 0) return;
  sendWs({ type: 'batchDeleteSessions', sessionIds: ids });
  // Clean up local state
  ids.forEach(id => {
    delete state.sessionInputDrafts[id];
    clearDraft(draftKeyForSession(id));
    state.unreadSessions.delete(id);
    state.markedUnreadSessions.delete(id);
    state.pinnedSessions.delete(id);
  });
  persistUnread();
  persistMarkedUnread();
  persistPinned();
  persistDrafts();
  exitBatchMode();
}

// Keyboard shortcuts for multi-select
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && state.selectedSessionIds.size > 0) {
    e.preventDefault();
    exitBatchMode();
  }
  if (e.key === 'Delete' && state.selectedSessionIds.size > 0) {
    e.preventDefault();
    showBatchDeleteModalLazy();
  }
});

// Dismiss on click outside
document.addEventListener('click', (e) => {
  if (activeCtxMenu && !activeCtxMenu.contains(e.target)) dismissCtxMenu();
});
document.addEventListener('contextmenu', (e) => {
  if (activeCtxMenu && !activeCtxMenu.contains(e.target)) dismissCtxMenu();
}, true);

function updateFolderStatus(folderId) {
  // Update this folder's DOM element if it exists (may be absent when parent is collapsed)
  const folderEl = state.dom.sessionList.querySelector(`.folder-item[data-folder-id="${folderId}"]`);
  if (folderEl) {
    const el = folderEl.querySelector('.folder-status');
    if (el) el.className = 'folder-status ' + getFolderStatusClass(folderId);
  }
  // Always cascade up to parent folder — even if this folder's DOM element is absent,
  // the status should still propagate to ancestors that ARE rendered.
  const folder = (state.folders || []).find(f => f.id === folderId);
  if (folder && folder.parentId) {
    updateFolderStatus(folder.parentId);
  }
}

export function updateSessionStatus(sessionId) {
  if (!sessionId || !state.dom.sessionList) return;
  const item = state.dom.sessionList.querySelector(`.session-item[data-id="${sessionId}"]`);
  if (item) {
    const el = item.querySelector('.session-status');
    if (el) el.className = 'session-status ' + getSessionStatusClass(sessionId);
  }
  // Cascade update parent folder status if session belongs to one
  const session = (state.sessions || []).find(s => s.id === sessionId);
  if (session && session.folderId) {
    updateFolderStatus(session.folderId);
  }
}

/** Show/hide the attention indicator for a session in the sidebar. */
export function setSessionAttention(sessionId, attention) {
  if (!sessionId) return;
  if (attention) state.attentionSessions.add(sessionId);
  else state.attentionSessions.delete(sessionId);
  updateSessionStatus(sessionId);
  // Also update agent notification dot for attention (yellow dot for askUser)
  const agentName = state.sessionAgentMap[sessionId];
  if (agentName && agentName !== state.selectedAgent) {
    if (attention) {
      state.agentUnreadCounts[agentName] = (state.agentUnreadCounts[agentName] || 0) + 1;
    } else {
      const cur = state.agentUnreadCounts[agentName] || 0;
      if (cur > 0) state.agentUnreadCounts[agentName] = cur - 1;
    }
    updateAgentNotificationDotExternal(agentName);
  }
}

// Update agent notification dot (callable from other modules)
function updateAgentNotificationDotExternal(agentName) {
  const el = document.querySelector(`#nav-agent-list .nav-agent[data-name="${agentName}"]`);
  if (!el) return;
  const count = state.agentUnreadCounts[agentName] || 0;
  let dot = el.querySelector('.agent-notif-dot');
  if (count > 0) {
    if (!dot) {
      dot = document.createElement('div');
      dot.className = 'agent-notif-dot';
      el.appendChild(dot);
    }
  } else if (dot) {
    dot.remove();
  }
}

/** Update a session's activity timestamp without reordering it.
 *  Visual indicators (bold/unread dot) are handled by updateSessionStatus separately.
 *  Root sessions never move above folders — sorting is handled by renderSessionList.
 *  In-folder sessions update their folder's latest activity time for folder-level sorting. */
function markSessionActivity(sessionId) {
  // Don't update if session is busy (in progress)
  if (state.busySessionIds.has(sessionId)) return;
  if (!state.dom.sessionList) return;

  // Update updatedAt in state.sessions so future renders stay sorted
  const session = state.sessions.find(s => s.id === sessionId);
  if (!session) return;
  session.updatedAt = Date.now();

  const sessionList = state.dom.sessionList;
  const item = sessionList.querySelector(`.session-item[data-id="${sessionId}"]`);
  if (!item) return;

  // Update the time display to reflect the new activity
  const timeEl = item.querySelector('.session-time');
  if (timeEl) timeEl.textContent = formatSessionTime(session.updatedAt);

  // In-folder sessions: also update the folder's latestActivity so the folder
  // itself sorts correctly among root sessions on next render.
  if (item.classList.contains('in-folder')) {
    const folderEl = item.closest('.folder-section');
    if (folderEl) {
      const folderId = folderEl.dataset.id;
      if (folderId && state.folders[folderId]) {
        state.folders[folderId].latestActivity = session.updatedAt;
      }
    }
  }
}

// Listen for state changes from other modules (dispatched via CustomEvent)
window.addEventListener('session-busy', (e) => {
  updateSessionStatus(/** @type {CustomEvent<{sessionId: string}>} */ (e).detail.sessionId);
  computeAgentStates();
});

window.addEventListener('session-attention', (e) => {
  const detail = /** @type {CustomEvent<{sessionId: string, attention: string}>} */ (e).detail;
  setSessionAttention(detail.sessionId, detail.attention);
  computeAgentStates();
});

window.addEventListener('session-unread', (e) => {
  updateSessionStatus(/** @type {CustomEvent<{sessionId: string}>} */ (e).detail.sessionId);
  markSessionActivity(/** @type {CustomEvent<{sessionId: string}>} */ (e).detail.sessionId);
});

window.addEventListener('session-compacting', (e) => {
  updateSessionStatus(/** @type {CustomEvent<{sessionId: string}>} */ (e).detail.sessionId);
  computeAgentStates();
});

// 头部用量环刷新入口已随 2026-10-23 上下文用量显示退役批删除
//（作者令逐字「把桌面端的上下文用量显示也去掉」）。
// 防复活钉：tests/remove-context-usage.spec.mjs。


/** Determine which agent a new session/folder should belong to, based on context.
 *  Mirrors the folder-id resolution logic: active folder → active session → fallback. */
export function getTargetAgent() {
  // 1. Active folder context
  if (state.activeFolderId) {
    const folder = (state.folders || []).find(f => f.id === state.activeFolderId);
    if (folder?.agentName) return folder.agentName;
  }
  // 2. Active session
  const active = (state.sessions || []).find(s => s.id === state.activeSessionId);
  if (active?.agentName) return active.agentName;
  return ROOT_AGENT_KEY;
}

/** Resolve the target folder ID for creating new sessions/folders, based on context.
 *  Priority: explicitly selected folder → active session's folder. */
export function getCurrentFolderId() {
  // 1. Active folder context (user clicked on a folder in the sidebar)
  if (state.activeFolderId) return state.activeFolderId;
  // 2. Active session
  const active = (state.sessions || []).find(s => s.id === state.activeSessionId);
  return active?.folderId || null;
}

/** Build a human-readable breadcrumb path for a folder ID, e.g. "项目A / 模块B". */
export function getTargetPath(folderId) {
  if (!folderId) return null;
  const allFolders = state.folders || [];
  const parts = [];
  let current = allFolders.find(f => f.id === folderId);
  while (current) {
    parts.unshift(current.name);
    current = current.parentId ? allFolders.find(f => f.id === current.parentId) : null;
  }
  return parts.length > 0 ? parts.join(' / ') : null;
}

/** Create a new folder inline (no prompt). Inserts an editable row into the sidebar. */
export function createNewFolder(parentFolderId) {
  let container;
  if (parentFolderId) {
    // Ensure parent folder is expanded so children container exists
    if (!state.expandedFolders.has(parentFolderId)) {
      state.expandedFolders.add(parentFolderId);
      persistExpandedFolders();
      renderSessionSidebar(state.sessions, state.activeSessionId);
    }
    const wrapper = state.dom.sessionList.querySelector('.folder-wrapper[data-folder-id="' + parentFolderId + '"]');
    container = wrapper ? wrapper.querySelector('.folder-children') : null;
  } else {
    container = document.getElementById('session-list');
  }
  if (!container) return;

  // Remove any existing inline-new-folder input
  container.querySelectorAll('.folder-new-row').forEach(el => el.remove());

  const targetPath = getTargetPath(parentFolderId) || t('path.root');

  const row = document.createElement('div');
  row.className = 'folder-new-row';
  row.innerHTML =
    '<div class="creation-path">' + escapeHtml(targetPath) + ' &gt;</div>' +
    '<div class="folder-new-row-inner">' +
    '<div class="folder-new-arrow"><i data-lucide="chevron-right"></i></div>' +
    '<div class="folder-new-icon"><i data-lucide="folder"></i></div>' +
    '<input class="folder-new-input" placeholder="' + t('folder.newPlaceholder') + '">' +
    '</div>';
  container.insertBefore(row, container.firstChild);

  const input = /** @type {HTMLInputElement} */ (row.querySelector('.folder-new-input'));
  if (typeof lucide !== 'undefined') createIconsIn(row);
  input.focus();

  const cancel = () => row.remove();
  const confirm = () => {
    const name = input.value.trim();
    row.remove();
    if (name) {
      const payload = { type: 'createFolder', name, agentName: getTargetAgent() };
      if (parentFolderId) payload.parentId = parentFolderId;
      import('./ws.js').then(({ sendWs }) => sendWs(payload));
    }
  };

  // ⑤ 组字期间 Enter/Esc 交还输入法（非组字态行为逐键不变）。
  bindImeGuard(input);
  input.addEventListener('keydown', (e) => {
    if (isImeComposing(e, input)) return;
    if (e.key === 'Enter') { e.preventDefault(); confirm(); }
    if (e.key === 'Escape') { e.preventDefault(); cancel(); }
  });
  input.addEventListener('blur', () => {
    // Small delay so Enter can fire first
    setTimeout(() => {
      if (document.activeElement !== input && row.parentNode) cancel();
    }, 150);
  });
}

// ===== Folder helpers =====

function persistExpandedFolders() {
  try {
    localStorage.setItem(deviceScopedKey('expanded_folders'), JSON.stringify([...state.expandedFolders]));
  } catch(e) {}
}

function persistPinnedFolders() {
  try {
    localStorage.setItem(deviceScopedKey('pinned_folders'), JSON.stringify([...state.pinnedFolders]));
  } catch(e) {}
}

// Collect all descendant folder IDs (including the folder itself) recursively
function getAllDescendantFolderIds(folderId) {
  const allFolders = state.folders || [];
  const result = new Set([folderId]);
  const children = allFolders.filter(f => f.parentId === folderId);
  for (const child of children) {
    const desc = getAllDescendantFolderIds(child.id);
    desc.forEach(id => result.add(id));
  }
  return result;
}

function getFolderStatusClass(folderId, sessions) {
  const allSessions = sessions || (state.sessions || []);
  const descendantIds = getAllDescendantFolderIds(folderId);
  const folderSessions = allSessions.filter(s => descendantIds.has(s.folderId));
  for (const s of folderSessions) {
    if (state.attentionSessions.has(s.id)) return 'attention';
  }
  // 压缩中指示已拆除（作者令 2026-10-09 ①）——文件夹行不再有 compacting 态。
  for (const s of folderSessions) {
    if (state.busySessionIds.has(s.id)) return 'busy';
  }
  for (const s of folderSessions) {
    if (state.markedUnreadSessions.has(s.id) || state.unreadSessions.has(s.id)) return 'unread';
  }
  return '';
}

function renderFolderItem(folder, sessions, container) {
  const folderWrapper = document.createElement('div');
  folderWrapper.className = 'folder-wrapper';
  folderWrapper.dataset.folderId = folder.id;

  const isExpanded = state.expandedFolders.has(folder.id);
  const isPinned = state.pinnedFolders.has(folder.id);

  // 侧栏族：树行 = .ds-side-row .ds-side-row--tree（32px 热区 + 紧内距）；
  // .folder-item 保留为 DOM 寻址钩子（拖放态 .drag-over 仍写在旧 class 上）。
  const folderEl = document.createElement('div');
  folderEl.className = 'folder-item ds-side-row ds-side-row--tree'
    + (isPinned ? ' ds-side-row--pinned pinned' : '')
    + (state.activeFolderId === folder.id ? ' ds-side-row--active active' : '');
  folderEl.dataset.folderId = folder.id;
  folderEl.draggable = true;

  // Always use state.sessions (not the passed-in direct children) so subfolder
  // sessions are included in the status calculation.
  const statusCls = getFolderStatusClass(folder.id);

  folderEl.innerHTML =
    '<div class="folder-arrow">' +
      (isExpanded
        ? '<i data-lucide="chevron-down"></i>'
        : '<i data-lucide="chevron-right"></i>') +
    '</div>' +
    '<div class="folder-icon"><i data-lucide="folder"></i></div>' +
    '<div class="folder-name ds-side-title">' + escapeHtml(folder.name) + '</div>' +
    (folder.projectRoot ? '<span class="folder-badge ds-side-meta" title="' + escapeHtml(folder.projectRoot) + '"><i data-lucide="hard-drive" style="width:12px;height:12px"></i></span>' : '') +
    '<div class="folder-status ' + statusCls + '">' +
      '<div class="status-spinner"><i data-lucide="loader-2"></i></div>' +
      '<div class="folder-status-dot"></div>' +
    '</div>' +
    '<button class="folder-delete ds-side-danger" title="' + t('sidebar.folderDelete') + '"><i data-lucide="x"></i></button>';

  // Drag: folder itself can be dragged (into another folder) or to delete zone
  folderEl.addEventListener('dragstart', (e) => {
    e.dataTransfer.setData('text/plain', 'folder:' + folder.id);
    e.dataTransfer.effectAllowed = 'move';
    folderEl.classList.add('dragging', 'ds-side-row--dragging');
    showDeleteZone();
  });
  folderEl.addEventListener('dragend', () => {
    folderEl.classList.remove('dragging', 'ds-side-row--dragging');
    document.querySelectorAll('.folder-item.drag-over').forEach(el => el.classList.remove('drag-over'));
    hideDeleteZone();
  });

  // VSCode-style: click selects folder + expand/collapse
  folderEl.addEventListener('click', (e) => {
    if ((/** @type {Element} */ (e.target)).closest('.folder-delete')) return;
    if ((/** @type {Element} */ (e.target)).closest('.folder-name[contenteditable="true"]')) return;
    setActiveFolder(folder.id);
    toggleFolder(folder.id);
  });

  // Right-click context menu
  folderEl.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    showFolderCtxMenu(e.clientX, e.clientY, folder.id);
  });

  // Double-click to rename folder (inline, same as session)
  const folderNameEl = /** @type {HTMLElement} */ (folderEl.querySelector('.folder-name'));
  const startFolderRename = () => {
    folderNameEl.contentEditable = 'true';
    folderNameEl.focus();
    const range = document.createRange();
    range.selectNodeContents(folderNameEl);
    const sel = window.getSelection();
    sel.removeAllRanges();
    sel.addRange(range);
  };
  folderNameEl.addEventListener('dblclick', (e) => {
    e.stopPropagation();
    startFolderRename();
  });
  const finishFolderRename = () => {
    folderNameEl.contentEditable = 'false';
    const newName = folderNameEl.textContent.trim();
    if (newName && newName !== folder.name) {
      sendWs({ type: 'renameFolder', folderId: folder.id, name: newName });
    } else {
      folderNameEl.textContent = folder.name;
    }
  };
  folderNameEl.addEventListener('blur', finishFolderRename);
  bindImeGuard(folderNameEl);
  folderNameEl.addEventListener('keydown', (e) => {
    if (isImeComposing(e, folderNameEl)) return; // ⑤ 组字期间交还输入法
    if (e.key === 'Enter') {
      e.preventDefault(); folderNameEl.blur();
    }
    if (e.key === 'Escape') { folderNameEl.textContent = folder.name; folderNameEl.blur(); }
  });

  // Delete button
  folderEl.querySelector('.folder-delete').addEventListener('click', (e) => {
    e.stopPropagation();
    if (typeof window.__showDeleteFolderModal === 'function') {
      window.__showDeleteFolderModal(folder.id, folder.name);
    }
  });

  // Dragover highlight for folder scope
  folderEl.addEventListener('dragover', (e) => {
    folderEl.classList.add('drag-over');
  });
  folderEl.addEventListener('dragleave', () => {
    folderEl.classList.remove('drag-over');
  });

  folderWrapper.appendChild(folderEl);

  // Render children if expanded (sub-folders first, then sessions)
  if (isExpanded) {
    const childrenContainer = document.createElement('div');
    childrenContainer.className = 'folder-children';

    // Rules.md entry — only shown when rules exist for this folder
    if (state.foldersWithRules && state.foldersWithRules.has(folder.id)) {
      const rulesItem = document.createElement('div');
      rulesItem.className = 'session-item in-folder rules-item ds-side-row ds-side-row--tree';
      rulesItem.innerHTML =
        '<div class="session-icon"><i data-lucide="file-text" style="width:14px;height:14px;color:var(--color-text-muted)"></i></div>' +
        '<div class="session-name ds-side-title">rules.md</div>';
      rulesItem.addEventListener('click', (e) => {
        e.stopPropagation();
        openRulesEditor(folder.id, folder.name);
      });
      childrenContainer.appendChild(rulesItem);
    }

    // Sub-folders — alphabetically sorted
    const subFolders = (state.folders || [])
      .filter(f => f.parentId === folder.id)
      .sort((a, b) => a.name.localeCompare(b.name));
    subFolders.forEach(sub => {
      const subSessions = (state.sessions || []).filter(s => s.folderId === sub.id)
        .sort((a, b) => (b.updatedAt || b.createdAt || 0) - (a.updatedAt || a.createdAt || 0));
      renderFolderItem(sub, subSessions, childrenContainer);
    });

    // Sessions inside this folder
    sessions.forEach(s => {
      renderOneSessionItem(s, childrenContainer, { inFolder: true });
    });
    // Dragover highlight for expanded children area
    childrenContainer.addEventListener('dragover', (e) => {
      folderEl.classList.add('drag-over');
    });
    childrenContainer.addEventListener('dragleave', (e) => {
      if (!childrenContainer.contains(/** @type {Node|null} */ (e.relatedTarget))) {
        folderEl.classList.remove('drag-over');
      }
    });
    folderWrapper.appendChild(childrenContainer);
  }

  container.appendChild(folderWrapper);
}

export function toggleFolder(folderId) {
  if (state.expandedFolders.has(folderId)) {
    state.expandedFolders.delete(folderId);
  } else {
    state.expandedFolders.add(folderId);
  }
  persistExpandedFolders();
  renderSessionSidebar(state.sessions, state.activeSessionId);
}

function showFolderCtxMenu(x, y, folderId) {
  dismissCtxMenu();
  const isPinned = state.pinnedFolders.has(folderId);
  const folder = state.folders.find(f => f.id === folderId);
  const hasParent = folder && folder.parentId;
  const menu = document.createElement('div');
  menu.className = 'session-ctx-menu';
  let html =
    '<div class="ctx-item" data-action="toggle-pin">' + (isPinned ? t('ctx.unpin') : t('ctx.pin')) + '</div>' +
    '<div class="ctx-item" data-action="rename">' + t('ctx.rename') + '</div>' +
    '<div class="ctx-item" data-action="new-subfolder">' + t('ctx.newSubfolder') + '</div>';
  // Project root — available for all folders
  html += '<div class="ctx-separator"></div>' +
    '<div class="ctx-item" data-action="set-project-root">' + t('ctx.setProjectRoot') + '</div>';
  // Rules — dynamic: create if not exists, edit if exists
  const hasRules = state.foldersWithRules && state.foldersWithRules.has(folderId);
  html += '<div class="ctx-item" data-action="edit-rules">' + (hasRules ? t('ctx.editRules') : t('ctx.createRules')) + '</div>';
  if (hasParent) {
    html += '<div class="ctx-item" data-action="move-out">' + t('ctx.moveOut') + '</div>';
  }
  html +=
    '<div class="ctx-separator"></div>' +
    // ui-status-redesign（S10 / 盘点 #47）：常显危险文字项字转常规色，危险语义由
    // 行首 trash-2 红图标承载；hover 时刻字转红（ctx.css :hover 交互红保留）。
    '<div class="ctx-item" data-action="delete">' + statusIcon('trash-2', 12, 'st-err') + '<span>' + t('ctx.deleteFolder') + '</span></div>';
  menu.innerHTML = html;
  createIconsIn(menu);

  menu.querySelector('[data-action="toggle-pin"]').addEventListener('click', () => {
    if (isPinned) state.pinnedFolders.delete(folderId);
    else state.pinnedFolders.add(folderId);
    persistPinnedFolders();
    renderSessionSidebar(state.sessions, state.activeSessionId);
    dismissCtxMenu();
  });

  menu.querySelector('[data-action="rename"]').addEventListener('click', () => {
    dismissCtxMenu();
    if (!folder) return;
    // Trigger inline edit on the folder name element
    const folderEl = state.dom.sessionList.querySelector(`.folder-item[data-folder-id="${folderId}"]`);
    const nameEl = folderEl ? folderEl.querySelector('.folder-name') : null;
    if (nameEl) {
      nameEl.contentEditable = 'true';
      nameEl.focus();
      const range = document.createRange();
      range.selectNodeContents(nameEl);
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(range);
    }
  });

  menu.querySelector('[data-action="new-subfolder"]').addEventListener('click', () => {
    dismissCtxMenu();
    createNewFolder(folderId);
  });

  // Set project root — opens the unified directory picker (workspacePicker.js).
  // Clear commits projectRoot:null (button shown only when a root is set);
  // both commit pipes dispatch 'project-root-changed' exactly like the retired
  // in-module path picker did.
  menu.querySelector('[data-action="set-project-root"]').addEventListener('click', () => {
    if (!folder) return;
    import('./workspacePicker.js').then(({ openPicker }) => {
      openPicker({
        startPath: folder.projectRoot || '~',
        title: t('workspacePicker.projectTitle'),
        // picker-device-switch 批：项目根绑定本机会话工作区（回写面无设备定语——
        // setFolderProjectRoot 只收路径串），选择器内禁用设备切换，杜绝远端路径
        // 静默落本机的错觉（G.12）。新建/迁移项目与文件浏览器的入口不受影响。
        deviceSwitch: false,
        showClear: !!folder.projectRoot,
        onPick: (path) => {
          sendWs({ type: 'setFolderProjectRoot', folderId: folder.id, projectRoot: path });
          window.dispatchEvent(new CustomEvent('project-root-changed'));
        },
        onClear: () => {
          sendWs({ type: 'setFolderProjectRoot', folderId: folder.id, projectRoot: null });
          window.dispatchEvent(new CustomEvent('project-root-changed'));
        },
      });
    });
    dismissCtxMenu();
  });

  // Edit rules
  menu.querySelector('[data-action="edit-rules"]').addEventListener('click', () => {
    if (!folder) return;
    openRulesEditor(folderId, folder.name);
    dismissCtxMenu();
  });

  if (hasParent) {
    menu.querySelector('[data-action="move-out"]').addEventListener('click', () => {
      sendWs({ type: 'moveFolder', folderId, parentId: null });
      dismissCtxMenu();
    });
  }

  menu.querySelector('[data-action="delete"]').addEventListener('click', () => {
    if (folder && typeof window.__showDeleteFolderModal === 'function') {
      window.__showDeleteFolderModal(folder.id, folder.name);
    }
    dismissCtxMenu();
  });

  document.body.appendChild(menu);
  menu.style.left = x + 'px';
  menu.style.top = y + 'px';
  activeCtxMenu = menu;
}

export function moveSessionToFolder(sessionId, folderId) {
  sendWs({ type: 'moveSessionToFolder', sessionId, folderId });
}

