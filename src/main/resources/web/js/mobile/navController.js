// mobile/navController.js — dock 批（作者令 2026-10-29 13:31/13:36/13:38）：
// 小红书式五栏底 dock ＋「每个节目都是独立界面」的全屏页导航。
//
// ── 导航模型（dock 批重写；中键改版批 2026-10-29 23:36 修订）─────────
//   · 底 dock = 根页切换器：五栏 `消息 / 联系人 / 对话 / canvas / 工作台`
//     （工作台批 2026-10-30 作者令：设置从顶层导航降级为工作台成员——
//     第五栏 设置 → 工作台；DOCK_ORDER 钉死）。dock 常驻（聊天根上也显示，
//     激活中键）；点 tab = 切换根页（互斥替换，非堆叠）。
//   · 中键改版批（作者 23:36 逐字「中间那个对话 就是进入我跟你的这个输入框
//     …最左侧的消息就是 跟联系人的对话消息」）：第三栏对话语义 = **chat
//     home 键**（点 = 详情全清 + 回聊天根输入框；不是页面路由，无 section），
//     形态 = 小红书中心键（sapphire 主色大圆、高出基线、图标 = agent 头像，
//     无头像回落气泡字形）；消息键 = 跟联系人的对话消息（好友会话列表自原
//     「对话」面迁入，气泡图标随迁）。
//   · 栈模型 = `stack = [home, ...details]`：stack[0] ∈ 'chat' ∪ 五栏根；
//     详情页（任务/搜索/定时/心跳/后台/智能体/项目/图谱/插件/用量/
//     设置/会话窗）push 在当前根之上；返回 pop 一层；根页「<」= 回聊天根。
//   · 总原则（作者 13:38 逐字「各节目都是独立界面 不再像目前这样跟其他界面
//     重叠」）：页面 = 全屏不透明 section（#mobile-pages 容器互斥 .live）；
//     浮层族全部退役 —— v3 双液态下拉列（headerController/layoutController/
//     floatController）、任务浮层 morph（mh-tpanel 呈现位）、画板 bottom
//     sheet（#canvas-panel 悬浮卡）、二级液态 morph 面板全部改为**收编进
//     独立页面**（overlay/pane 锚点原位归还惯例不变）。
//   · canvas = 独立整页（作者 13:36 判）：dock tab 进全屏 canvas 页，
//     非弹窗非悬浮；页内卡片式切换多张 canvas 卡（卡片列表 chip 条 +
//     ‹ › 步进 + 内容区横滑切卡，环式）；桌面 canvas 零变化（pane re-parent
//     进页面体，#canvas-panel 手机层永不显示）。
//   · 栈状态 = 会话内存（模块变量）；刷新后归位聊天根（口径同前批：刷新 ≙
//     App 冷启动）。
//
// ── 面收编（沿用 paneAnchors / overlayAnchors 两套锚点惯例）─────────
//   · 面板页（项目/图谱/插件）：桌面画板 pane re-parent 进页面体（不变）。
//   · overlay 面（设置/用量/搜索/定时/心跳/后台/智能体/任务）：
//     面节点 re-parent 进页面体；overlay 载体原地保留作状态源（外部关闭
//     对账 = watchOverlayClose 扩展到全页面注册表）。
//   · 会话窗（#fm-chat-overlay）：窗体节点 re-parent 进「会话」详情页；
//     桌面 closeChat 摘除 overlay ⇒ 对账弃节点 + 弹页。
//
// ── App 打包留缝点 ──────────────────────────────────────────────────
//   · 路由名稳定：'chat' | 五栏根 | 详情页 id（PAGES 注册表）；
//   · 通用导航 API：pushPage / popPage / goHome / dockTo；
//   · 状态广播：document 事件 `nf:mobile-nav`（detail = { stack, top, home, action }）；
//   · 只读探针：window.__nfMobileNav = { stack, top, home, version }。
//
// 共享组件复用声明：本文件不复制任何桌面逻辑 —— 页面内容全部走桌面导出
// API / 桌面已渲染节点收编；桌面侧零改动。

import {
  getTabPane, setActiveTab, closeTab, deckFaceOf,
  quoteActiveCardRef, getActiveCardRef, quoteRefToActiveView,
  // 堆叠视角真快照（作者令 2026-11-02 21:47 §三「让堆叠视觉能看到卡片内容」）：
  // 源解析/克隆腿**单源复用**桌面 canvas.js 的同一内核（不另造第二套截图方案），
  // 手机层只负责缓存与挂载。
  canvasSnapshotFor, canvasSnapshotStamp,
  activeFavoriteTarget, FAV_SYNC_EVENT,
  toggleProjectFilterMenu, isProjectFilterActive, getProjectFilterActiveCount, resetProjectFilter, hasAnyCanvasTabs,
} from '../canvas.js';
import { toggleFavoritePath, isFavoritePath, onFavoritesChange, syncFavoritesFromEngine } from '../canvasFavorites.js';
import {
  installMobileEdgeSwipeBack,
  uninstallMobileEdgeSwipeBack,
  setMobileNavBackProvider,
  isMobileEdgeSwipeActive,
} from '../mobileEdgeSwipeBack.js';
import { key } from '../branding.js';
import { openSettingsPanel, closeSettingsPanel, isSettingsPanelActive } from '../sidebar.js';
import { createIconsIn } from '../utils.js';
import { openFavoritesPage, closeFavoritesPage, favoritesPageEl } from '../canvasFavoritesPage.js';
import { EVENTS, emit } from '../events.js';
import { ensureSocialPage, syncSocialFaces } from './socialFaces.js';
// The 'tasks' page body is the Apple-Reminders-style todo face, a three-page
// stack (tasks / todo-apple-list / todo-apple-item). The face receives push/pop
// by injection and never imports this module. mobile/taskPanel.js is no longer
// mounted by navigation; no runtime code imports it (only specs load it
// directly).
// 层事件流水（循环门禁修复批 2026-11-04）：叶子模块，taskPanel 等打事件方直取它，
// 本模块只写 + 在 activateNav 挂 window（见该定义处注释）。
import { logEvent, navLayerEvents } from './navEvents.js';
import { buildMeFace } from './meFace.js';
import { getDeviceList, switchToDevice } from '../profileDevices.js';
import { placeStandPopover, trackPopoverPosition, createStandMenuRow } from '../components/standSelect.js';
import { pushLayer } from '../focusTrap.js';
import { t } from '../i18n.js';
// 弹窗退场批③（2026-10-31）：设置页折叠配置项 → 层级子页（meFace 同款注入式）。
import { buildSettingsSubFace, syncSettingsSubFaces, initSettingsSub, SETTINGS_SUB } from './settingsSub.js';
// 手机面板顶栏单源批（2026-11-30 作者反馈 IMG_2117）：详情页顶栏 DOM 构造单源
// = panelHeader.js 工厂（收藏页 overlay 同源消费；本模块不再内联建顶栏，
// check-panel-header-single-source 闸钉死「构造只许在工厂」）。
import { buildPanelPageHeader, buildPanelBackButton, buildPanelTitleCapsule } from './panelHeader.js';
import { showLoginModal } from '../activityBar.js';
import { avatarViewState, noteAvatarFailure, paintAvatarSlot, getNeblinkState, onNeblinkStatus, fetchNeblinkStatus } from '../neblink.js';
import { brand } from '../brand.js';
import { agentAvatarDataUrl, onAgentAvatarChange } from '../agentProfile.js';
import { avatarImgNode } from '../avatarRender.js';
// 手机看板页「引用」钮字样（canvas-tab-reference 批 2026-11-18）：**单源引用入口字形**
// —— 与 composer footer 引用键 / 气泡引用牌同一枚（quoteLogo.js 是叶子方向：只 import
// i18n.js / fileIcon.js，对本模块零回边 ⇒ scripts/check-circular.mjs 不新增环）。
import { quoteEntryIconNode } from '../quoteLogo.js';
import state, { uiBridge } from '../state.js';
import { syncFirstUserOnboarding } from '../firstUserOnboarding.js';
import { clearBotUnread, isBotOrTempSessionId, isBotSessionFocused } from '../botUnread.js';
import { resolveHorizontalPriorityAxis } from '../gesture/axisLock.js';

/**
 * 底 dock 四栏（Phase 2 微信式 4 入口：消息 / 联系人 / 看板 / 工作台）。
 * 默认首页 = 'messages'；进入具体会话时以 'chat' 压栈覆盖，左上返回出栈回消息/联系人。
 */
export const DOCK_ORDER = ['messages', 'contacts', 'canvas', 'workbench'];

/** dock 键定义解析：直查 PAGES。 */
function dockDef(id) {
  return PAGE_BY_ID.get(id);
}

/** 工作台分组行（工作台根页体；dock 放不下的功能面的统一入口）。
 *  工作台批（作者令 2026-10-30「设置并入工作台一览」）：末行 = 设置——
 *  设置自顶层导航降级为工作台成员，点行进设置页（push 详情）。 */
const HUB_ROWS = [
  // 收藏（2026-11-23 收藏 r2）：不是 push 页——打开独立收藏页 overlay（action = 'favorites'）。
  { page: 'favorites',     icon: 'star',          zh: '收藏',          en: 'Favorites',             action: 'favorites' },
  { page: 'projects',      icon: 'folder-kanban', zh: '项目',          en: 'Projects' },
  { page: 'plugins',       icon: 'puzzle',        zh: '插件',          en: 'Plugins' },
  { page: 'usage',         icon: 'bar-chart-3',   zh: 'token 用量',    en: 'Usage' },
  { page: 'device-switch', icon: 'laptop',        zh: '切换设备控制台', en: 'Switch device console', action: 'device-switch' },
  { page: 'settings',      icon: 'settings',      zh: '设置',          en: 'Settings' },
];

/** 页面注册表。dock: true = 底栏根页；其余 = push 详情页。route id 稳定。
 *  （chat home 键不在此表 —— 见 DOCK_ORDER/CHAT_DEF。）中键改版批：消息键
 *  图标 = message-circle 气泡（作者令 23:36「图标换位」——气泡自原中键迁入；
 *  消息页内容 = 跟联系人的对话消息，面迁移见 socialFaces.js）。 */
export const PAGES = [
  { id: 'messages',      dock: true, icon: 'message-circle', zh: '消息',   en: 'Messages' },
  { id: 'contacts',      dock: true, icon: 'contact-round',  zh: '联系人', en: 'Contacts' },
  { id: 'canvas',        dock: true, icon: 'layers',         zh: '看板', en: 'canvas' },
  { id: 'workbench',     dock: true, icon: 'layout-grid',    zh: '工作台', en: 'Workspace' },
  { id: 'settings',      tabId: null,      icon: 'settings',  zh: '设置',   en: 'Settings' },
  { id: 'projects', tabId: 'projects', icon: 'folder-kanban',   zh: '项目',     en: 'Projects' },
  { id: 'plugins',  tabId: 'plugins',  icon: 'puzzle',          zh: '插件',     en: 'Plugins' },
  { id: 'usage',    tabId: null,       icon: 'bar-chart-3',     zh: 'token 用量', en: 'Usage' },
  // 'tasks' 页：移动端 Apple 提醒事项首页；入口由待办顶带只读摘要胶囊导航，不新增第二个任务钮。
  { id: 'tasks',    tabId: null,       icon: 'list-todo',       zh: '待办事项', en: 'To-Dos' },
  // Todo face sub-pages, drilled into from the 'tasks' home page. The face
  // hides the shell title on all three pages, so zh/en only feed the section
  // aria-label.
  { id: 'todo-apple-list', tabId: null, icon: 'list-todo',      zh: '待办列表', en: 'To-Do List' },
  { id: 'todo-apple-item', tabId: null, icon: 'square-pen',     zh: '待办详情', en: 'To-Do' },
  // 快速决策视角（todo-quick-decision 批 2026-11-18，作者令「首页右下角左侧加
  // 一枚叠卡图标钮，点进去进入 dating app 视角左右滑切换待办」）：详情页（无
  // tabId ⇒ 非 dock 根页），内容面 = todoAppleFace.js 的 buildQuick（同一支
  // 待办面的第四页，不新起模块）。图标 = 站内既有叠卡图（lucide layers，与
  // 看板堆叠卡视图同一枚）。返回路径 = 页壳左上返回钮 + 右滑边缘手势（既有）。
  { id: 'todo-quick-decision', tabId: null, icon: 'layers',     zh: '快速决策', en: 'Quick decision' },
  // 搜索页标题（三点入口批 2026-11-05 页名胶囊定为唯一标题；2026-11-06 作者令
  // 「不要有省略 那就用搜索两个字吧」——「搜索聊天记录」整族写法退役，页名胶囊
  // 随 search.title 同批改「搜索」）；面内部那枚重复的 `.search-modal-header`
  // 标题已由 mobileLayer.css 隐藏（顶部只剩这一个胶囊）。
  { id: 'search',   tabId: null,       icon: 'search',          zh: '搜索',     en: 'Search' },
  { id: 'reminder', tabId: null,       icon: 'alarm-clock',     zh: '自动任务', en: 'Auto Tasks' },
  // 改版批（2026-10-31 作者令）：待办事项页——入口 = 消息列表顶部行（桌面 =
  // #todo-page 玻璃 overlay；手机 = 本详情页收编同一 DOM，层级下钻左上返回）。
  // ⛔ 【整面退役】todo-unify-entry-collapse 2026-11-04：#todo-page 处置 = (a)
  // 整面退役（DOM 保留在 index.html、不可达）。两个入口（消息列表入口行 /
  // `nf:mobile-todo-entry` → pushPage('todo')）同时撤除后，本页已无触发器；
  // 待办面唯一实现 = 顶带胶囊 + 展开面板（js/todoFace.js / todoStore 真源）。
  // 理由全文见 js/scheduled-task.js openTodoPage 的退役注记。
  // { id: 'todo',     tabId: null,       icon: 'list-checks',     zh: '待办事项', en: 'To-Dos' },
  { id: 'background', tabId: null,     icon: 'square-terminal', zh: '后台任务', en: 'Background' },
  { id: 'profile',  tabId: null,       icon: 'bot',             zh: '智能体资料', en: 'Agent Profile' },
  // 手机接入 social 详情页随联系人页顶入口行整链撤除（作者令 2026-10-31
  // 22:55 撤除批，仅手机端；桌面 #social-btn/#social-overlay 不动）。
  { id: 'conversation', tabId: null,   icon: 'message-circle',  zh: '会话',   en: 'Conversation' },
  // 手机顶栏批（2026-10-31 作者令④）：个人主页。内容面 = 账号读数
  // （/api/neblink/status 的 id_token claims + /api/users/search 自证探针，
  // 单点 = settingsIdentity.js getIdentityReadout）+ 官网编辑指引 + 设备清单
  // （单点 = profileDevices.js，含逐设备独立退出）。
  // 🔴 profile-multidevice 批（单页资料）：`me-user` / `me-avatar` / `me-bind`
  // 三个层级子页**整族退役** —— 它们只读同一份读数、各带一句「接口暂无」，
  // 加上「编辑资料」空动作 = 四条通往同一张纸的路。本页成为唯一资料页。
  //   页名沿用作者原话「个人主页」（与桌面账号菜单 `activity.profile` 同一名字，
  //   本批**不**另起「个人资料」第二种叫法 —— 本仓禁第二套命名）。
  { id: 'me',        tabId: null, icon: 'user-round', zh: '个人主页', en: 'Profile' },
  // 弹窗退场批③（作者令「不再有展开式配置：点配置项进下一层级铺满屏、左上
  // 返回」）：设置页三处 chevron 折叠体的层级子页——内容面 = 收编桌面
  // .settings-collapse-body 节点（settingsSub.js 锚点惯例，桌面零改动）。
  ...SETTINGS_SUB.map((d) => ({ id: d.id, tabId: /** @type {string | null} */ (null), icon: 'chevron-right', zh: d.zh, en: d.en })),
];
/** 个人资料页 id 集（buildSection 面内容分派；meFace.js 单点实现）。
 *  profile-multidevice 批：单页 ⇒ 只剩 `me`（三个子页整族退役，见 PAGES 注）。 */
const ME_PAGE_IDS = new Set(['me']);
const PAGE_BY_ID = new Map(PAGES.map((p) => [p.id, p]));
/** 面板页 id 集（项目/图谱/插件——承载桌面画板 pane 的页）。栈顶 = 面板页时
 *  canvas-open 上升沿/切卡事件是面板开页签的副产物，自动弹 canvas 页会把刚
 *  push 的面板页顶掉（工作台误路由批 2026-10-30 作者令实证：点工作台行进
 *  项目 ⇒ 弹出 canvas）。 */
const PANEL_PAGE_IDS = new Set(PAGES.filter((p) => p.tabId).map((p) => p.id));

// ── 共享模块惰性单载（首次进入页面后同步可用；与 r1 同款机制）────────
/** @type {Record<string, Promise<any>>} */
const lazyMods = {};
function lazy(key, loader) {
  if (!lazyMods[key]) lazyMods[key] = loader().catch((err) => { delete lazyMods[key]; throw err; });
  return lazyMods[key];
}
const modProjects = () => lazy('projects', () => import('../projectTab.js'));
const modPlugins = () => lazy('plugins', () => import('../plugins.js'));
const modUsage = () => lazy('usage', () => import('../usageDashboard.js'));
const modAgentProfile = () => lazy('agentProfile', () => import('../agentProfile.js'));

/** 空闲预热（首次点击零延迟；失败静默 —— 页面路径有兜底）。 */
export function warm() { modProjects(); modPlugins(); modUsage(); }

function tt(zh, en) {
  // 语言源 = i18n.js 同源键（key('locale')，branding.js 命名空间派生）。
  let lang = '';
  try { lang = localStorage.getItem(key('locale')) || ''; } catch { /* private mode */ }
  if (!lang) lang = document.documentElement.lang || navigator.language || '';
  return /^zh/i.test(lang) ? zh : en;
}

// ── 层事件流水（QA 探针 window.__nfMobileLayerEvents，只读）──────────
// 循环门禁修复批（2026-11-04）：流水 + logEvent 抽到叶子 navEvents.js —— 这里是
// 它的**挂载点**（activateNav 把同一数组引用挂 window）。taskPanel/searchFace/
// socialSearch/chatChrome 打事件时直取叶子，不再反过来 import 本模块。

// ── 首触标记（启动自动展开抑制的判据）────────────────────────────────
let layerTouched = false;
export function touchLayer() {
  if (!layerTouched) { layerTouched = true; logEvent('layer-first-touch'); }
}
export function isLayerTouched() { return layerTouched; }

// ── 模块状态 ─────────────────────────────────────────────────────────
/** @type {string[]} 页面栈；stack[0] = home（默认 'messages'），其余 = 详情或 'chat'。 */
let stack = ['messages'];
/** @type {'chat'|'conversation'|null} messages Tab 切走时保留的会话页（切回时直恢复）。 */
let messagesSavedSession = null;
/** @type {Object[]} 从消息列表（未在对话窗）点 Canvas 引用时暂存的引用队列；进入任意会话后立即消费清空。 */
const pendingCanvasQuotes = [];

function stagePendingCanvasQuote(ref) {
  if (!ref) return;
  const key = ref.source?.path || ref.id || '';
  const idx = key
    ? pendingCanvasQuotes.findIndex((r) => (r.source?.path || r.id || '') === key)
    : -1;
  if (idx >= 0) {
    pendingCanvasQuotes.splice(idx, 1, ref);
  } else {
    pendingCanvasQuotes.push(ref);
  }
}

function consumePendingCanvasQuotes() {
  if (!pendingCanvasQuotes.length) return;
  const staged = pendingCanvasQuotes.splice(0);
  for (const ref of staged) {
    void quoteRefToActiveView(ref, { focus: false });
  }
}
/** @type {HTMLElement|null} */
let container = null;
/** @type {Map<string, HTMLElement>} route id → section */
const sections = new Map();
/** @type {Map<string, HTMLElement>} 页面 hub 容器 */
const hubBodies = new Map();
/** @type {{pane: Element, parent: Node, next: Node|null}[]} pane 归还锚点。 */
const paneAnchors = [];
/** @type {HTMLElement|null} 底 dock（dock 批：常驻根页切换器）。 */
let dockEl = null;
/** @type {MutationObserver|null} */
let contentObserver = null;
/** @type {MutationObserver|null} 会话窗收编观察者。 */
let chatModalMo = null;
/** @type {{modal: Element}|null} 会话窗收编槽。 */
let chatAdopted = null;
/** @type {MutationObserver[]} */
let overlayObservers = [];
/** @type {Array<() => void>} */
let unsubs = [];

const backLabel = () => tt('返回', 'Back');

// ── 大标题滚动收缩探针退役（ui-unify-panels B 批 2026-11-17）─────────────
// 两段式标题批（2026-11-02）起的 bindRollProbe/applyRoll/measureTitleStill/
// refreshRoll 整链随页名节点 .mobile-page-title 一并退役（作者令「一级与次级
// 面板都不渲染大标题」）：页壳零标题 ⇒ 无形态量可插值（--mtitle-p/.rolled/
// .mpt-pane-scroll/.mtitle-clip 四个判据全灭）。历史数值契约留档：
// 进度区间 [8, 56]、盒 52→48、字号 28→15、中心恒 40 = 返回钮中心。
/** reduced-motion（页面切换腿 :2305 仍消费）：全局减动偏好。 */
const reducedMotion = () => typeof window.matchMedia === 'function'
  && window.matchMedia('(prefers-reduced-motion: reduce)').matches;

// ── 页面壳构建 ───────────────────────────────────────────────────────

function buildSection(def) {
  const section = document.createElement('section');
  section.className = 'mobile-page';
  section.dataset.page = def.id;
  if (ME_PAGE_IDS.has(def.id)) section.classList.add('sp-panel');
  section.setAttribute('aria-label', tt(def.zh, def.en));

  const body = document.createElement('div');
  body.className = ME_PAGE_IDS.has(def.id) ? 'mobile-page-body sp-panel-body' : 'mobile-page-body';

  // 手机顶栏批（2026-10-31 作者令①「手机端各页顶部标题文字全去掉」，main 侧）
  //  ∪ 顶栏环形模糊批①（canvas 胶囊退役，本批）：dock 根页（消息/联系人/
  //  canvas/工作台）顶栏整体退役——标题胶囊移除、内容上移吃回顶栏空间；
  //  安全区顶距改由页面壳自管（mobileLayer.css .mobile-page-nohead =
  //  env(safe-area-inset-top)，真机不留刘海侵入、桌面视口零高）。
  //  ── 历史选型留档（面板头标识 B 批 2026-11-01 选型 B「iOS 大标题式」→
  //  两段式标题批 2026-11-02 → 标题单元素化批 2026-11-02 22:32）：详情页页名
  //  曾历经「两态大标题 → 静止居中大标题+吸附毛玻璃胶囊 → 单元素连续变形」。
  //  大标题退役（ui-unify-panels B 批 2026-11-17 作者令「一级与次级面板都不
  //  渲染大标题」）推翻该选型：页壳零页名节点，顶区 = 仅左上返回钮悬浮带，
  //  滚动收缩探针（bindRollProbe/applyRoll/measureTitleStill）随之整链退役。
  //  dock 根页无页头不变。
  if (!def.dock) {
    // 顶栏 = 共享工厂单源（panel-header-single-source 闸 2026-11-30）。
    // workbenchDetails 面（工作台成员详情 + me + 设置子页）= 返回键 + 居中胶囊
    // 页名 + 右动作槽——作者 23:47 指定的标准参照形态（个人主页那套）；其余
    // 详情页 = 仅返回键悬浮带。悬浮钮统一批（作者令 10-31 16:03）的几何
    // 口径（48px g2-fab 基准、左 16 / top 16+safe）由 mobileLayer.css 既有块
    // 承担，本壳只经工厂保证 DOM 结构同源。
    const workbenchDetails = new Set([...HUB_ROWS.map((row) => row.page), 'reminder', 'background', 'me', 'search', 'profile', ...SETTINGS_SUB.map((item) => item.id)]);
    const head = buildPanelPageHeader({
      label: workbenchDetails.has(def.id) ? tt(def.zh, def.en) : '',
      onBack: () => backOut(),
      extraClass: ME_PAGE_IDS.has(def.id) ? 'sp-panel-header' : '',
    });
    // 大标题退役（ui-unify-panels B 批 2026-11-17 作者令「一级与次级面板都不渲染
    // 大标题」）：页壳不再建页名节点 .mobile-page-title（原两态 = 静止流内大标题
    // → 吸附毛玻璃胶囊，随节点一并退役）。页名信息由 section aria-label 承担
    // （读屏照常播报）。首件内容让位改由页体自身 padding-top 承担
    // （mobileLayer.css 详情页规则，= --mchrome-clear 72 + safe，与 tasks/
    // todo-apple 三页既有口径合流）。
    section.append(head, body);
  } else {
    // 顶栏批：根页无页头 —— 壳级标记 = 安全区顶距由页面壳自管（mobileLayer.css）。
    section.classList.add('mobile-page-nohead');
    section.append(body);
  }
  if (def.id === 'workbench') buildHub(body);
  if (def.id === 'canvas') buildCanvasPage(body);
  if (ME_PAGE_IDS.has(def.id)) unsubs.push(buildMeFace(def.id, body, { push: pushPage, goHome }));
  if (SETTINGS_SUB.some((d) => d.id === def.id)) buildSettingsSubFace(def.id, body);
  return section;
}

/** 工作台「切换设备控制台」直出下拉菜单（无中间页；毛玻璃单级列表 + 点击直切设备控制台）。 */
let closeMobileDeviceDropdown = null;
let mobileDeviceDropdownTrigger = null;

function toggleMobileDeviceSwitchDropdown(triggerEl) {
  if (!(triggerEl instanceof HTMLElement)) return;
  const wasSame = mobileDeviceDropdownTrigger === triggerEl && typeof closeMobileDeviceDropdown === 'function';
  if (typeof closeMobileDeviceDropdown === 'function') {
    closeMobileDeviceDropdown();
  }
  if (wasSame) return;

  const menu = document.createElement('div');
  menu.id = 'mobile-device-switch-menu';
  menu.className = 'stand-select-menu mf-device-switch-menu';
  menu.setAttribute('role', 'listbox');
  menu.setAttribute('aria-label', tt('切换设备控制台', 'Switch device console'));

  const list = document.createElement('div');
  list.className = 'stand-select-list';
  menu.appendChild(list);

  let closed = false;
  let stopTrack = null;
  let unsubStatus = null;
  let popTrap = null;

  const close = () => {
    if (closed) return;
    closed = true;
    if (closeMobileDeviceDropdown === close) closeMobileDeviceDropdown = null;
    if (mobileDeviceDropdownTrigger === triggerEl) mobileDeviceDropdownTrigger = null;
    if (typeof stopTrack === 'function') { stopTrack(); stopTrack = null; }
    if (typeof unsubStatus === 'function') { unsubStatus(); unsubStatus = null; }
    if (popTrap && typeof popTrap.pop === 'function') { popTrap.pop(); popTrap = null; }
    document.removeEventListener('pointerdown', onOutsidePointerDown, true);
    document.removeEventListener('keydown', onMenuKeyDown);
    triggerEl.setAttribute('aria-expanded', 'false');
    menu.remove();
  };

  const renderRows = () => {
    const { current, peers } = getDeviceList();
    const devices = current ? [current, ...peers] : peers;
    list.replaceChildren();
    if (!devices.length) {
      list.appendChild(createStandMenuRow({ value: '', label: t('profile.deviceNone'), disabled: true }));
      return;
    }
    for (const dev of devices) {
      const switchable = !dev.current && dev.online === true;
      const statusText = dev.current
        ? t('profile.deviceCurrent')
        : (dev.online === true
            ? t('profile.deviceOnline')
            : (dev.online === false ? t('profile.deviceOffline') : t('settings.identityUnknown')));
      const rowEl = createStandMenuRow({
        value: dev.id,
        label: dev.name,
        desc: statusText,
        mark: switchable ? t('profile.deviceSwitch') : undefined,
        selected: !!dev.current,
        disabled: !switchable,
        extraClass: 'mf-device-switch-item',
      });
      rowEl.dataset.deviceId = dev.id;
      rowEl.dataset.deviceCurrent = dev.current ? '1' : '0';
      rowEl.dataset.deviceOnline = dev.online === true ? 'online' : dev.online === false ? 'offline' : 'unknown';
      rowEl.dataset.deviceSwitchable = switchable ? '1' : '0';
      if (dev.current) rowEl.setAttribute('aria-current', 'true');
      const dot = document.createElement('span');
      dot.className = `fm-menu-dot ${dev.online === true ? 'is-online' : dev.online === false ? 'is-offline' : 'is-unknown'}`;
      dot.setAttribute('aria-hidden', 'true');
      rowEl.prepend(dot);
      if (switchable) {
        rowEl.addEventListener('click', (ev) => {
          ev.stopPropagation();
          close();
          switchToDevice(dev.id);
        });
      }
      list.appendChild(rowEl);
    }
  };

  const onOutsidePointerDown = (ev) => {
    const target = ev.target;
    if (!(target instanceof Node)) return;
    if (menu.contains(target) || triggerEl.contains(target)) return;
    close();
  };

  const onMenuKeyDown = (ev) => {
    if (ev.key === 'ArrowDown' || ev.key === 'ArrowUp') {
      const items = [...menu.querySelectorAll('button:not(:disabled)')];
      if (!items.length) return;
      ev.preventDefault();
      const idx = items.indexOf(document.activeElement);
      const next = idx < 0
        ? (ev.key === 'ArrowDown' ? 0 : items.length - 1)
        : (idx + (ev.key === 'ArrowDown' ? 1 : items.length - 1)) % items.length;
      items[next].focus();
    }
  };

  renderRows();
  document.body.appendChild(menu);
  triggerEl.setAttribute('aria-expanded', 'true');
  closeMobileDeviceDropdown = close;
  mobileDeviceDropdownTrigger = triggerEl;

  const placeOpts = {
    align: 'right',
    minWidth: Math.min(260, window.innerWidth - 16),
    maxWidth: Math.min(340, window.innerWidth - 16),
  };
  placeStandPopover(menu, triggerEl, placeOpts);
  stopTrack = trackPopoverPosition(menu, triggerEl, placeOpts, close);
  unsubStatus = onNeblinkStatus(() => {
    if (!closed) {
      renderRows();
      placeStandPopover(menu, triggerEl, placeOpts);
    }
  });
  popTrap = pushLayer(menu, {
    initial: /** @type {HTMLElement|null} */ (menu.querySelector('button:not(:disabled)') || menu),
    contain: false,
    onEscape: () => {
      close();
      triggerEl.focus();
    },
  });
  document.addEventListener('pointerdown', onOutsidePointerDown, true);
  document.addEventListener('keydown', onMenuKeyDown);
  void fetchNeblinkStatus().catch(() => {});
}

function buildHubRow(r) {
  const row = document.createElement('button');
  row.type = 'button';
  row.className = 'mf-hub-row';
  row.dataset.hubPage = r.page;
  if (r.action === 'device-switch') {
    row.setAttribute('aria-haspopup', 'listbox');
    row.setAttribute('aria-expanded', 'false');
  }
  row.innerHTML = `<i data-lucide="${r.icon}"></i><span class="mf-hub-row-label"></span><i data-lucide="chevron-right" class="mf-hub-chev"></i>`;
  /** @type {HTMLElement|null} */ (row.querySelector('.mf-hub-row-label')).textContent = tt(r.zh, r.en);
  row.addEventListener('click', (e) => {
    // 打开的面板（桌面 outside-close 监听 document 冒泡）会被本记点击的
    // 继续冒泡误关 —— 入口键一律停冒泡（dock 批 2026-10-29 实测修复）。
    e.stopPropagation();
    if (r.action === 'favorites') {
      logEvent('hub-open', { page: r.page });
      touchLayer();
      openFavoritesPage({ onOpened: () => dockTo('canvas') });
      return;
    }
    if (r.action === 'device-switch') {
      logEvent('hub-open', { page: r.page });
      touchLayer();
      toggleMobileDeviceSwitchDropdown(row);
      return;
    }
    touchLayer();
    logEvent('hub-open', { page: r.page });
    pushPage(r.page);
  });
  return row;
}

function buildHub(body) {
  // 手机顶栏批（2026-10-31 作者令②④）：工作台顶 = 用户头像入口（圆形，与设置页
  // 头像同源同态：avatarViewState 双态 + paintAvatarSlot 就绪门绘制）。点击 =
  // 账号统一行为（activityBar 口径）：已登录 → push 个人主页；未登录/配对中 →
  // 登录面（showLoginModal 必须在真实手势栈内调用）。
  body.appendChild(buildWorkbenchMeEntry());
  const hub = document.createElement('div');
  hub.className = 'mf-hub';
  const label = document.createElement('div');
  label.className = 'mf-hub-label';
  label.textContent = tt('工作台', 'Workspace');
  hub.appendChild(label);
  const rows = document.createElement('div');
  rows.className = 'mf-hub-rows';
  hub.appendChild(rows);
  body.appendChild(hub);
  hubBodies.set('workbench', hub);
  for (const r of HUB_ROWS) rows.appendChild(buildHubRow(r));
  if (typeof lucide !== 'undefined') createIconsIn(rows);
  // 状态拍重绘（登录/登出/头像变更）：订阅 neblink 状态流，拆除时随层注销。
  unsubs.push(onNeblinkStatus(() => paintWorkbenchMe()));
  void fetchNeblinkStatus().then(() => paintWorkbenchMe()).catch(() => {});
}

/** @type {HTMLElement|null} 工作台头像入口（paintWorkbenchMe 重绘对象）。 */
let workbenchMeEntry = null;

function buildWorkbenchMeEntry() {
  // account-hero 批（2026-11-07 作者令逐字「手机端工作台上面的账户 做出 hero 那种
  // 感觉 并且去重 把设置的统一到这里」）：工作台顶部 = **身份 hero**（头像 88 /
  // 名 / 邮箱为主体，大面积留白），且是「账号 + 设置」的**唯一入口**：
  //   · 整块点击 = 个人主页（既有 me 层级面，含用户名/头像/绑定子页）；
  //   · hero 内独立「设置」钮 = 设置页（原先工作台列表里那一行 settings 已从
  //     HUB_ROWS 移除，避免同一功能两个入口打架）；
  //   · 设置页不再重复身份信息（见 js/sidebar.js 账号段去重注）。
  const entry = document.createElement('button');
  entry.type = 'button';
  entry.className = 'mf-me-entry';
  entry.setAttribute('data-me-entry', '1'); // QA 断言面：工作台头像入口机械定位
  entry.setAttribute('data-hero', 'account'); // hero 化断言面（本批新增）
  entry.innerHTML = `
    <span class="mf-me-avatar-frame huge">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="${brand.logoDarkUrl}">
        <img class="mf-me-avatar-logo" src="${brand.logoUrl}" alt="">
      </picture>
      <img class="mf-me-avatar-photo" alt="" hidden>
    </span>
    <span class="mf-me-meta">
      <span class="mf-me-name"></span>
      <span class="mf-me-sub"></span>
    </span>`;
  entry.addEventListener('click', (e) => {
    e.stopPropagation();
    touchLayer();
    const st = getNeblinkState();
    if (st.pairing) return;
    if (st.loggedIn) {
      logEvent('me-open', { from: 'workbench' });
      pushPage('me');
      return;
    }
    logEvent('me-login', { from: 'workbench' });
    showLoginModal();
  });
  workbenchMeEntry = entry;
  paintWorkbenchMe();
  if (typeof lucide !== 'undefined') createIconsIn(entry); // chevron 就位（图标绘制零依赖后续清扫）
  return entry;
}

/** 工作台头像入口重绘：头像双态（paintAvatarSlot 就绪门，永不空环）+ 名/副行。
 *  数据源 = neblink 状态（displayName/email，与设置账号区同读数面）。 */
function paintWorkbenchMe() {
  const entry = workbenchMeEntry;
  if (!entry) return;
  const st = getNeblinkState();
  const { url: validAvatarUrl, showPhoto } = avatarViewState();
  const photoEl = entry.querySelector('.mf-me-avatar-photo');
  const logoEl = entry.querySelector('.mf-me-avatar-logo');
  if (photoEl instanceof HTMLImageElement) {
    paintAvatarSlot(photoEl, logoEl instanceof HTMLImageElement ? logoEl : null,
      validAvatarUrl, showPhoto, () => {
        noteAvatarFailure(validAvatarUrl);
        const view = avatarViewState();
        photoEl.hidden = true;
        if (logoEl instanceof HTMLImageElement) logoEl.hidden = view.showPhoto;
      });
  }
  const nameEl = entry.querySelector('.mf-me-name');
  const subEl = entry.querySelector('.mf-me-sub');
  if (nameEl) nameEl.textContent = st.loggedIn
    ? (st.device?.displayName || st.device?.email || tt('已登录', 'Signed in'))
    : tt('未登录', 'Not signed in');
  if (subEl) subEl.textContent = st.loggedIn
    ? (st.device?.email || '')
    : tt('点击登录账号', 'Tap to sign in');
}

function ensureContainer() {
  if (container) return container;
  container = document.createElement('div');
  container.id = 'mobile-pages';
  for (const def of PAGES) {
    const section = buildSection(def);
    sections.set(def.id, section);
    container.appendChild(section);
  }
  setMobileNavBackProvider({
    getTopTarget: () => {
      if (stack.length <= 1) return null;
      const top = stack[stack.length - 1];
      const el = top === 'chat'
        ? document.getElementById('main')
        : sections.get(top) || null;
      return {
        el,
        pageId: top,
        onBack: () => {
          logEvent('edge-back', { page: top });
          backOut();
        },
      };
    },
  });
  installMobileEdgeSwipeBack();
  unsubs.push(() => {
    setMobileNavBackProvider(null);
    uninstallMobileEdgeSwipeBack();
  });
  document.body.appendChild(container);
  const onLocale = () => {
    for (const def of PAGES) {
      const s = sections.get(def.id);
      if (!s) continue;
      // 大标题退役（ui-unify-panels B 批 2026-11-17）：页名节点不再建，
      // locale 只重写 section aria-label 与返回钮文案。
      s.setAttribute('aria-label', tt(def.zh, def.en));
      const b = /** @type {HTMLElement|null} */ (s.querySelector('.mobile-back-btn'));
      if (b) { b.title = backLabel(); b.setAttribute('aria-label', backLabel()); }
    }
    const hub = hubBodies.get('workbench');
    const hubLabel = hub?.querySelector('.mf-hub-label');
    if (hubLabel) hubLabel.textContent = tt('工作台', 'Workspace');
    paintWorkbenchMe(); // 顶栏批：未登录/已登录文案随语言切换重绘
    const rows = hub?.querySelectorAll('.mf-hub-row');
    if (rows) {
      for (const row of rows) {
        const r = HUB_ROWS.find((x) => x.page === (/** @type {HTMLElement} */ (row)).dataset.hubPage);
        if (r) (/** @type {HTMLElement|null} */ (row.querySelector('.mf-hub-row-label'))).textContent = tt(r.zh, r.en);
      }
    }
    syncCanvasPage();
  };
  window.addEventListener('locale-changed', onLocale);
  unsubs.push(() => window.removeEventListener('locale-changed', onLocale));
  return container;
}

function bodyOf(pageId) {
  return sections.get(pageId)?.querySelector('.mobile-page-body') || null;
}

// ── 面板 pane re-parent（桌面画板 pane → 项目/图谱/插件页）──────────

/** 把面板页签 pane 移入页面体（幂等）。移动 = appendChild（监听随节点走）。 */
function adoptPane(pageId) {
  const def = PAGE_BY_ID.get(pageId);
  const pane = def?.tabId ? getTabPane(def.tabId) : null;
  const body = bodyOf(pageId);
  if (!pane || !body || pane.parentElement === body) return;
  paneAnchors.push({ pane, parent: pane.parentElement, next: pane.nextSibling });
  logEvent('pane-adopt', { page: pageId, tab: def.tabId });
  body.appendChild(pane);
}

// ── overlay 内容面收编（设置/用量惯例扩展到全部页面面）───────────────
// overlay 载体节点原地保留，只作状态载体（.on/.open/.hidden/[hidden] 与外部
// 关闭对账照旧）；可见内容面 re-parent 进页面体。桌面重渲/销毁兼容：面写入
// 都是收编节点内部的子树写入，与面的落点无关。
/** @type {Map<string, {face: Element, parent: Node, next: Node|null}>} page id → 面锚点 */
const overlayAnchors = new Map();
/** 页面 → overlay 内容面（收编对象；conversation 页走动态会话窗槽，不在此表）。 */
const overlayFaceByPage = {
  settings: '#settings-modal',
  usage: '#usage-dashboard',
  search: '#search-modal',
  reminder: '#reminder-panel',
  background: '#bg-dropdown',
  profile: '#memory-modal',
  // 'tasks' is absent on purpose: its body is the Apple todo face, mounted
  // straight into the page body by ensurePanelContent, so there is no overlay
  // to adopt.
  // 'todo'（#todo-page）仍整面退役（本批无入口要求，见 PAGES 同批注记）。
  // todo: '#todo-page',
};

/** 把 overlay 内容面移入页面体（幂等；锚点照 paneAnchors 惯例记录）。 */
function adoptOverlayFace(pageId) {
  const sel = overlayFaceByPage[pageId];
  const face = sel ? document.querySelector(sel) : null;
  const body = bodyOf(pageId);
  if (!face || !body || face.parentElement === body) return;
  overlayAnchors.set(pageId, { face, parent: face.parentElement, next: face.nextSibling });
  logEvent('pane-adopt', { page: pageId, face: sel });
  body.appendChild(face);
}

/** 页面体 → overlay 原位归还（出栈/拆层；面不在页面体时空操作）。 */
function restoreOverlayFace(pageId) {
  const a = overlayAnchors.get(pageId);
  if (!a) return;
  overlayAnchors.delete(pageId);
  const body = bodyOf(pageId);
  if (!a.face || !body || a.face.parentElement !== body || !a.parent || !a.parent.isConnected) return;
  try {
    a.parent.insertBefore(a.face, a.next);
    logEvent('pane-restore', { page: pageId, face: overlayFaceByPage[pageId] });
  } catch { /* 树已变：放弃归还，避免二次破坏 */ }
}

/** 栈 ↔ overlay 面对账（汇合点 = renderPages：在栈即收编，出栈即归还）。 */
function syncOverlayFaces() {
  for (const id of Object.keys(overlayFaceByPage)) {
    if (stack.includes(id)) adoptOverlayFace(id);
    else restoreOverlayFace(id);
  }
}

/** 页面 → 桌面模块入口（pane 的创建/渲染全部走桌面导出 API，零复制）。 */
const openFnByPage = {
  projects: () => modProjects().then((m) => m.openProjectsTab()),
  plugins: () => modPlugins().then((m) => m.openPlugins()),
};

/** 桌面按钮同一入口的合面腿（桌面键在手机层不可见，click 语义 = 同一处理函数）。 */
function clickDesktopBtn(id) { (/** @type {HTMLElement|null} */ (document.getElementById(id)))?.click(); }

async function ensurePanelContent(pageId) {
  const fn = openFnByPage[pageId];
  if (fn) {
    try {
      await fn();
    } catch (e) {
      console.error('[mobile-layer] page open failed:', pageId, e);
    }
    adoptPane(pageId);
    return;
  }
  // 页面内容臂（按页面 id 分派；全部幂等）。
  switch (pageId) {
    case 'messages':
    case 'contacts':
      ensureSocialPage(pageId, bodyOf(pageId));
      break;
    case 'settings':
      try {
        if (!document.getElementById('settings-overlay')?.classList.contains('on')) {
          openSettingsPanel();
        }
      } catch (e) { console.error('[mobile-layer] settings', e); }
      break;
    case 'usage':
      modUsage()
        .then((m) => {
          m.openUsageDashboard();
          ensureOverlayReconcile('usage', '#usage-overlay', (el) => !!el.hidden, ['hidden']);
          syncOverlayFaces(); // overlay 首开此刻才建出 —— 建好即收编
        })
        .catch((e) => console.error('[mobile-layer] usage', e));
      break;
    case 'search':
      try {
        const { openSearchModal } = await import('../chatSearch.js');
        openSearchModal();
      } catch (e) { console.error('[mobile-layer] search', e); }
      break;
    case 'reminder':
      if (!document.querySelector('#reminder-panel.open')) clickDesktopBtn('reminder-btn');
      break;
    // ⛔ 【退役】todo-unify-entry-collapse 2026-11-04：'todo' 页整面退役（PAGES
    // 与 overlayFaceByPage 的同批注记）——本分支不再可达（无 pushPage('todo')），
    // 原文留档，零物理删除：
    // case 'todo':
    //   // 改版批（2026-10-31）：待办页无桌面钮（入口 = 消息列表行）——直调
    //   // scheduled-task.js 开合臂；overlay 首开此刻建态，收编由 syncOverlayFaces 对账。
    //   import('../scheduled-task.js')
    //     .then((m) => m.openTodoPage())
    //     .catch((e) => console.error('[mobile-layer] todo', e));
    //   break;
    case 'background': {
      const isTemp = document.getElementById('main')?.dataset.sessionKind === 'temp';
      const bgDropdown = document.getElementById('bg-dropdown');
      if (bgDropdown) bgDropdown.classList.toggle('bg-temp-tasks', isTemp);
      if (document.querySelector('#bg-dropdown.hidden')) clickDesktopBtn('bg-indicator');
      if (!isTemp) {
        // dock 批：手机层 bgagent 键属退场桌面簇 —— 载体开时补跑子智能体列表
        // 渲染（桌面键开面分支同款 fetch + render；幂等，收编列表随节点走）。
        import('../main/bgAgents.js').then((m) => {
          m.fetchActiveAgentsOnOpen();
          m.renderBgAgentDropdown();
        }).catch(() => { /* 未载即无行 */ });
      }
      break;
    }
    case 'profile':
      try {
        const ap = await modAgentProfile();
        if (ap.openProfilePanel) ap.openProfilePanel();
      } catch (e) { console.error('[mobile-layer] profile', e); }
      break;
    default:
      break;
  }
}

/** 画板内容区监视：面板 pane 出现即收编进页面（文档 pane 由 canvas 页管）。 */
function watchCanvasContent() {
  const content = document.getElementById('canvas-content');
  if (!content) return;
  const tabIdToPage = new Map(PAGES.filter((p) => p.tabId).map((p) => [p.tabId, p.id]));
  const sweep = () => {
    for (const pane of content.querySelectorAll(':scope > .canvas-tab-pane')) {
      const pageId = tabIdToPage.get((/** @type {HTMLElement} */ (pane)).dataset.tabId);
      if (pageId) adoptPane(pageId);
    }
    syncCanvasPage();
  };
  contentObserver = new MutationObserver(sweep);
  contentObserver.observe(content, { childList: true });
  sweep();
  unsubs.push(() => { contentObserver?.disconnect(); contentObserver = null; });
}

// ══════════════════════════════════════════════════════════════════════
// canvas 独立页（作者令 2026-10-29 13:36：手机端 canvas 不做悬浮窗，独立
// 整页；页内卡片式呈现/切换多张 canvas 卡 —— 卡片列表 chip 条 + ‹ › 步进 +
// 内容区横滑切卡。桌面 canvas 行为零变化：pane re-parent，#canvas-panel
// 手机层永不显示（bottom sheet 退役）。
// ══════════════════════════════════════════════════════════════════════

/** 面板页签 id 集（文档页签 = 页签栏全集 − 本集）。 */
const PANEL_TAB_IDS = new Set(PAGES.filter((p) => p.tabId).map((p) => p.tabId));

const SWIPE_AXIS_PX = 8;
const SWIPE_SWITCH_PX = 48;

// ── 横向圆环标签栏（作者令 2026-11-02 07:22「手机端 canvas 顶部标签栏重做」）──
// 桌面语言 = hover 后上下展开的竖向圆环（canvas.js §胶囊环：缘位逐级缩径 +
// 减淡 + 弧深，|d|≥2 越出 = 读作绕到圈外）；手机端无 hover，映射为**常驻展开
// 的横向圆环**（竖向 → 横向的等价变换：「上下展」改为「左右展」，缩径 / 减淡 /
// 模糊三条深度语言沿用并改为连续曲线 —— 见下「对齐修正批」）。
//
// 对齐修正批（作者令 2026-11-02 09:00「不应该都是同一水平吗」）——根因实证：
// 签的垂直定位 = `top:40px` + `translateY(-50% + var(--rdy))`。`-50%` 量的是**未
// 缩放盒**的一半，而 `--rdy` 是环的垂直弧深 ⇒ 渲染盒中心 = 40 + rdy（|k|=1 时
// 40 + 11.1 = 51.1，与中签 40 差 11.1px，正是实测偏差）。缩放本身无责：
// transform-origin:center 下 scale 围绕盒中心对称，中心不动。
// 修法（几何源头，不做反向偏移补偿）：**删除纵向弧深**。环的「绕到圈后」只由
// 横向位移 + 缩径 + 连续减淡/模糊表达，签心恒 y=40（= 两悬浮钮中心线）。
//
// 几何（375 基线；环带左右各让 68px = 悬浮钮 48 + 边距 16 + 4 气隙）：
//   · 环带（.mf-strip）高 72px，overflow:visible + 双侧 mask 52 → 64px 渐隐
//     （浮钮右缘 64 起恒全实色 ⇒ 可见签不被误伤）；
//   · 签心恒 y = 40（= 两悬浮钮垂直中心）；scale 走 transform-origin:center ⇒
//     缩放后中心不动 ⇒ 全组纸签严格同一水平线（机械断言极差 ≤1px）；
//   · 中签 dx=0、基准宽 112px（CSS `.on` 档）、scale 1.14 ⇒ 渲染 127.7×36.5，
//     文字框 78px（= 112 − 2×16 内衬 − 2 边框；旧 58px）⇒ 有效字号 14.82px、
//     单行可见约 5.3 个汉字宽（旧 4.5）——「能显示稍微完整一些」；中签左缘
//     123.7，远在悬浮钮右缘 64 之外（不压钮）；
//   · 步距 RING_DX1 = 95px：邻签基准宽 68px、scale 0.80 ⇒ 渲染 54.4×25.6，
//     中心 187.5 ± 95 ⇒ 左邻左缘 65.3 ≥ 悬浮钮右缘 64（不压钮，余量 1.3px）；
//     邻签右缘 119.7 vs 中签左缘 123.7 ⇒ 缝隙 4.0px（**不重叠**）；
//   · |k|=2 = ±190px：被环带 mask 咬掉 + 曲线归零 = 读作已绕到圈外
//     （.is-far 零透明零命中）；
//   · 露出半径 RING_VISIBLE = 1 —— 环带净宽只容得下「中签 + 左右各一枚邻签」。
const RING_DX1 = 93.5;
const RING_VISIBLE = 1;
// 宽度档住 CSS（唯一视觉源）：两侧签 `.mf-strip-chip` max-width 66px、中签
// `.mf-strip-chip.on` max-width 112px —— JS 只给 scale，不改宽，两者相乘才是
// 渲染宽度（中签 112×1.10 = 123.2 / 邻签 66×0.87 = 57.4）。
// 连续曲线（作者令「越到边缘越模糊」+「不用…号」）：三条量全按 t = min(|k|,2)/2
// ∈ [0,1] 连续单调取值，不再分三档跳；k 取整数，故实际采样点 = |k| 0/1/2，
// 其余行只为证明曲线连续（拖动换签的过渡帧即落在这些 t 上）。
//   t   |k|   scale           opacity        blur 系数     rotY
//   0    0    1.100           1.000          0.00         0.0°
//   0.25 0.5  0.988           0.951          0.50         −12.0°
//   0.5  1    0.870           0.901          1.00         −24.0°  ← 邻签（唯一可见的非中签）
//   0.75 1.5  0.735           0.772          1.50         −36.0°
//   1    2    0.600           0.000          2.00         −48.0°  ← 与 .is-far 的无缝点
// 三条曲线（**可读字批 2026-11-03 12:59 作者令**重定 —— 「两边的标签尽量能清晰
// 显现」+「切换要有旋转感」）：
//   · scale 用 (1−t)^0.889：邻签 0.87（旧 0.80）—— 字号档 × 0.87 ≥13px 可读
//     下限（基档 --mfs-sub 15 ⇒ 13.05px 有效），|k|≥2 仍触底 0.60 保轨迹连续；
//   · op 用 (1−t)^0.15：邻签 0.901（旧 0.66 —— 作者判「近乎不可见」的根因面）——
//     指数 < 0.2 ⇒ 前段几乎平坦（邻签保持全可见），只在 |k| 1→2 的最后一段
//     陡降到 0，与 .is-far 无缝衔接（可见集恒 = |k| ≤ 1）；
//   · blur **系数** = min(|k|, 2)：本文件不再写模糊半径（方案 C 落地批 2026-11-06，
//     作者令「还有电脑端hover 上下选项的那种模糊效果」）。半径与饱和的唯一出生地
//     = design-system.css ⑯b 槽的 `--ds-ring-blur`（1.6px）/ `--ds-ring-saturate`
//     （1.25）—— 与桌面 hover 环 `.cr-capsule.is-edge` 同两枚令牌；本文件只写
//     「拿几档」这枚系数（|k|=1 恰拿满一档 = 桌面 hover 上下选项的同一档）。
//     旧档（MAX 2.40、指数 2.6 ⇒ |k|=1 只有 0.40px）退役：数值自拟 + 邻位被压到
//     1/4 档，正是作者实拍「手机端没有电脑端那种糊感」的根因。
//   · rotY = −24°·k：**转盘位姿**（见 layoutRing 的 --rrot）。环是横向圆环，
//     邻签绕圆心转到侧面 ⇒ 环绕 Y 轴转 24°（左邻右缘退到纸面里、右邻对称），
//     换签时 k 变动 ⇒ 位移 + 缩径 + 旋转三者同步插值 = 「转盘转过去」的动效
//     （纯淡入淡出被否 —— 作者令「不要纯淡入淡出」）。
const RING_SCALE_ON = 1.10;      // 中签缩径（旧 1.14：与邻签 0.87 的宽度差仍 >2×）
const RING_SCALE_MIN = 0.60;     // 环外下限（|k| ≥ 2）
const RING_SCALE_POW = 0.889;    // s = MIN + (ON − MIN)·(1−t)^P ⇒ |k|=1 恰 0.870
const RING_OP_POW = 0.15;        // op = (1−t)^P ⇒ |k|=1 0.901、|k|=2 恰 0
/** 环邻位模糊系数上限 = 2（|k| 钳到 2；1 = 拿满 `--ds-ring-blur` 那一档）。
 *  CSS 侧只做一次乘法（blur: calc(--ds-ring-blur × 本系数)）⇒ 半径值的家仍在令牌层。 */
const RING_BLUR_FACTOR_MAX = 2;
/** 邻签绕 Y 轴转角（转盘位姿；单位 °，符号 = 环形偏移 k 的负值）。 */
const RING_ROT_Y_DEG = 24;

// ── 底部小点指示器（作者令：1 个标签不显示 / 2 个起显示 / 最多 3 点）──────
// 省略策略（申报，批文档 §3「小点数量规则」）：n > 3 时点数**恒为 3**，点位 =
// 标签序号归一映射 bucket = round(idx × 2 / (n−1)) ∈ {0,1,2} —— 点本身不滑动
// （位置稳定、不随换签跳动），当前位置由「哪一点高亮放大」表达 = 首/中/末三段
// 各占一档（5 签 ⇒ 序号 0/1,2,3/4 分别落三点）。n ≤ 3 时一一对应。
const DOTS_MAX = 3;
// ── 底部三点手势区（作者令 2026-11-02 21:47 §二「三点区手势化」）──────────
// 判据换代：**去掉长按门槛**（旧 DOT_LONGPRESS_MS 260ms 放大档已退役）——三点
// 那一条就是一枚手势交互区，一上手即响应：
//   · 左右滑 = 上一张 / 下一张（切文档卡）；
//   · 上滑   = 进入堆叠视角；
//   · 下滑   = **关闭当前标签页**（作者 2026-11-02 21:54 裁定「下滑删除不需要
//              确认 只是关闭标签页而已 后果没那么严重」——语义 = 关标签、不是
//              删文档；零确认步；失败不乐观：只有手势过阈才调 closeTab，
//              关不掉（页签已不在/closeTab 拒）就等于没发生，UI 由 syncCanvasPage
//              按真实页签集重建，绝不先删 DOM 再祈祷）；
//   · 轻触     = 跳该点对应签（旧腿保留，同时是「非手势可点等价入口」之一）。
// 阈值（实测调优读数见批文档 §I4/I5/I6/I7）：轴锁 6px（touch-action:none 下
// 不需要大的死区，但要压住点按抖动）；横向提交 = 位移 ≥26px **或** 位移 ≥14px
// 且末段速度 ≥0.35px/ms（快弹腿，短促轻扫也换页）；纵向提交 = 22px。纵向阈值
// 比横向小：纵向只有「开堆叠 / 关标签」两个明确意图，且要与横向互斥判定。
const DOT_AXIS_PX = 6;          // 轴锁死区（内 = 点按）
const DOT_SWIPE_X_PX = 26;      // 横向位移阈（换页）
const DOT_FLICK_X_PX = 14;      // 快弹位移下限（配合速度阈）
const DOT_FLICK_V_PX_MS = 0.35; // 快弹速度阈（px/ms）
const DOT_SWIPE_Y_PX = 22;      // 纵向位移阈（上滑开堆叠 / 下滑关标签）
// 点按容差 = 上面的轴锁死区本身（未过 DOT_AXIS_PX 即「没有位移」，等同点按）；
// 独立常量退役 —— 两个 6px 并存的读数口径只会互相打架。

// ── 堆叠视角（iOS app switcher 形态；作者令 2026-11-02 21:47 §三）───────
// 形态 = **横向卡列**（旧「纵向卡叠」退役）：中央卡最大最清晰，左右相邻卡
// 被裁切只露出一部分、越靠边越暗越模糊，背景重度模糊。位姿变量单源在本文件
// （layoutDeck 写 --dtx/--dsc/--dop/--dblur），CSS 只消费。
const DECK_CARD_W_RATIO = 0.78;  // 中央卡宽 = 舞台宽 × 0.78（iOS 观感档；高
                                 // 由 CSS 侧 min(74%, 520px) 承担 —— 高不参与 JS 几何）
const DECK_SIDE_STEP_RATIO = 0.66;  // 邻卡中心距 = 卡宽 × 0.66（露约 1/3 卡身）
const DECK_SCALE_SIDE = 0.84;    // 邻卡缩径
const DECK_SCALE_FAR = 0.72;     // 第二邻卡缩径
const DECK_SWITCH_PX = 56;       // 横拖过阈即换中央卡（松手吸附）
// 轴锁（2026-11-23 作者报「斜滑被误判成滚动/误触发」）：死区 = 合位移半径 14px
// （max(|dx|,|dy|) 越出即判轴）；判轴 = 越出那一刻的主导轴（|dx| vs |dy|），
// 一次性锁定到本次手势生命周期（touchend/cancel 才解锁，中途不翻转）。
// 14 而非 8/10：斜向手指常在头 2–3 帧带出 10–12px 的反向分量（实测 dy=12 先于
// dx=−130 的横滑），8px 档会在那一刻把斜滑误锁成纵轴。
const DECK_AXIS_PX = 14;         // 轴锁死区（内 = 点按）
const DECK_SWIPE_Y_PX = 48;      // 纵拖过阈：上滑或下滑关闭当前标签

// ── 手势仲裁（内容操作优先，作者令 2026-11-01「拖动图谱、调整图片大小这类
//    内容操作，会和左右滑动切换卡片的手势冲突……内容区起手的横滑归内容操作，
//    不触发切卡；切卡手势限定在非交互内容区」）────────────────────────
/** 内容手势面选择器：这些面上起手的指针序列归内容操作（拖图/调尺寸/拖图谱/
 *  流程图平移），切卡手势**永不接管**，也不许 host 抢 pointer capture（修前
 *  capture 把 viewport 自己的 pointermove/pointerup 拦走 —— 图片抓手开了也
 *  拖不动 + .panning 类泄漏）。逃逸口 = [data-nf-content-gesture] 标记。
 *  判据走 closest 委托：内容面内的子元素（img/文字层）同享仲裁。 */
const CONTENT_GESTURE_SELECTOR =
  '.canvas-image-viewport, .wiki-canvas, .fm-viewport, .canvas-md-viewer pre, .canvas-md-viewer pre > code.hljs, [data-nf-content-gesture]';

/** @type {{strip: HTMLElement, toolbar: HTMLElement, host: HTMLElement,
 *          empty: HTMLElement, dots: HTMLElement, star: HTMLButtonElement}|null} */
let canvasUI = null;
/** @type {{pane: Element, parent: Node, next: Node|null}|null} 活动文档 pane 收编槽（单槽）。 */
let canvasDocAnchor = null;

/** 文档页签全集（不按 pane 落点过滤 —— 活动 pane 可能已收编进页面体）。
 *  @returns {{id: string, label: string, buStatus: string}[]} */
export function docTabs() {
  const bar = document.getElementById('canvas-tab-bar');
  if (!bar) return [];
  const out = [];
  for (const el of bar.querySelectorAll('.canvas-tab')) {
    const htmlEl = /** @type {HTMLElement} */ (el);
    if (htmlEl.hidden || htmlEl.classList.contains('is-project-filtered-out')) continue;
    const id = htmlEl.dataset.tabId;
    if (!id || PANEL_TAB_IDS.has(id)) continue;
    out.push({
      id,
      label: el.querySelector('.canvas-tab-label')?.textContent || id,
      buStatus: htmlEl.dataset.buStatus || '',
    });
  }
  return out;
}

export function hasDocTabs() { return docTabs().length > 0; }

export function activeDocId() {
  const el = /** @type {HTMLElement|null} */ (document.querySelector('#canvas-tab-bar .canvas-tab.active'));
  const id = el ? el.dataset.tabId : null;
  return id && !PANEL_TAB_IDS.has(id) ? id : null;
}

/** 文档卡邻位切换（环绕；单卡不换）。@param {number} delta +1 下一张 / -1 上一张 */
export function switchDocCard(delta) {
  const docs = docTabs();
  const id = activeDocId();
  const idx = docs.findIndex((d) => d.id === id);
  if (docs.length < 2 || idx < 0) return;
  const nb = docs[(idx + delta + docs.length) % docs.length];
  if (nb && nb.id !== id) setActiveTab(nb.id);
}

/** 活动文档 pane 收编进 canvas 页内容区（单槽锚点；换卡即归旧纳新）。
 *  双页叠开修复批①（2026-10-31 作者令 23:29 截图实证「两个标签页上下叠着」）：
 *  修前只靠单锚点归还旧 pane——锚的邻位引用（a.next）若已被摘出画板内容区
 *  （邻卡被关等树变），insertBefore 抛错被吞、锚又已清空 ⇒ 旧 pane 永久滞留
 *  页体；再收编新 pane 后 host 内双 pane，叠加手机层 pane 通配 display:flex
 *  !important（压掉桌面 .active 显隐），两页同屏上下叠开 = 截图 bug。修复三件：
 *  ⑴ 归还腿 insertBefore 失败回退 appendChild（pane 可见性由 .active 驱动，
 *  内容区内位置无语义，追加零副作用）；⑵ 收编前扫口：host 内一切非当前活动
 *  pane（孤儿/历史滞留）一律送回画板内容区，单 pane 不变式机械保证；⑶ 离页
 *  即归还（closePageFace 'canvas'，头注「canvas 页离开 = 面归还」的兑现）。 */
function releaseDocPane(stale, home) {
  // 横滑跟手可能残留的内联位姿一并清掉（换卡由 adopt 归位，滞留 pane 无腿清）。
  stale.style.transition = '';
  stale.style.transform = '';
  stale.style.opacity = '';
  if (home && home.isConnected) home.appendChild(stale);
}

function adoptActiveDoc() {
  const id = activeDocId();
  const pane = id ? getTabPane(id) : null;
  const host = canvasUI?.host;
  if (!host) return;
  // ⑵ 收口扫口：host 内非当前活动 pane 全数归还（锚内 pane 交下方归还腿处理）。
  const home = document.getElementById('canvas-content');
  for (const stale of host.querySelectorAll(':scope > .canvas-tab-pane')) {
    if (pane && stale === pane) continue;
    if (canvasDocAnchor && canvasDocAnchor.pane === stale) continue;
    releaseDocPane(stale, home);
  }
  if (canvasDocAnchor && (!pane || canvasDocAnchor.pane !== pane)) {
    // 换卡/关卡：旧 pane 原位归还画板内容区。
    const a = canvasDocAnchor;
    canvasDocAnchor = null;
    if (a.pane.isConnected && a.parent && a.parent.isConnected) {
      try { a.parent.insertBefore(a.pane, a.next); } catch { releaseDocPane(a.pane, home); }
    }
  }
  if (pane && pane.parentElement !== host) {
    canvasDocAnchor = { pane, parent: pane.parentElement, next: pane.nextSibling };
    logEvent('canvas-page-adopt', { tab: id });
    host.appendChild(pane);
  }
}

// ══ 横向圆环标签栏（作者令 2026-11-02 07:22；对齐修正批 2026-11-02 09:00）══
// 环位姿 = 唯一几何源（ringPose）：chip 的 dx/scale/opacity/blur 四值全由环形
// 距离 k 派生，CSS 只消费变量不另算 —— 换签即换 k，四值同步过渡 = 环在转。
// **无纵向量（无 dy / 无 --rdy）**：对齐修正批删掉了弧深，签心恒 y=40，全组纸签
// 同一水平线；环的「绕到圈后」只由横向位移 + 缩径 + 连续减淡/模糊表达。
// 三条量都是 |k| 的连续单调函数（不再分档跳），|k| ≥ 2 时 s 触底、op 归零 ⇒
// 与 .is-far（零命中）无缝衔接；>2 仍参与计算，换签时轨迹连续而不是瞬切。

/** 环内最短偏移（i 相对活动位；n=1 恒 0）。@returns {number} */
function ringOffset(d, n) {
  if (n < 2) return 0;
  let k = ((d % n) + n) % n;      // 0..n-1
  if (k > n / 2) k -= n;          // (−n/2, n/2]
  return k;
}

/** chip 位姿四值（k → dx/scale/opacity/blur 系数）。三条曲线均按
 *  t = min(|k|,2)/2 ∈ [0,1] 连续单调；数值表见文件头 RING_* 常量注释。
 *  `blurf` 是**系数**不是半径（半径 = `--ds-ring-blur` × 本系数，配方在令牌层）。
 *  @returns {{dx: number, s: number, op: number, blurf: number}} */
function ringPose(k) {
  const t = Math.min(Math.abs(k), 2) / 2;
  return {
    dx: RING_DX1 * k,
    s: RING_SCALE_MIN + (RING_SCALE_ON - RING_SCALE_MIN) * (1 - t) ** RING_SCALE_POW,
    op: (1 - t) ** RING_OP_POW,
    blurf: Math.min(Math.abs(k), RING_BLUR_FACTOR_MAX),
  };
}

/** 环重排（不发 DOM 重建）：按当前活动位给每个 chip 写变量 + on/far 类。
 *  重建仅由签名闸驱动（syncCanvasPage）——本函数只做位姿对账，切签零建删。
 *  中签基准宽 112px（CSS `.on` 档 `max-width` 消费），两侧签 68px 窄一档 ——
 *  两者差只体现在**宽度**上：圆角/玻璃底/描边/字重/字号全同源（作者令
 *  「样式应该要是和两边的统一」，机械断言 T13③ 钉死）。 */
function layoutRing() {
  const strip = canvasUI?.strip;
  if (!strip) return;
  const docs = docTabs();
  const ai = docs.findIndex((d) => d.id === activeDocId());
  for (const chip of strip.querySelectorAll('.mf-strip-chip')) {
    const el = /** @type {HTMLElement} */ (chip);
    const i = docs.findIndex((d) => d.id === el.dataset.tabId);
    if (i < 0) continue;
    const k = ringOffset(i - (ai < 0 ? 0 : ai), docs.length);
    const p = ringPose(k);
    el.style.setProperty('--rdx', `${p.dx.toFixed(1)}px`);
    el.style.setProperty('--rsc', p.s.toFixed(3));
    el.style.setProperty('--rop', p.op.toFixed(2));
    /* 环邻位模糊 = 系数（方案 C 落地批 2026-11-06）：半径与饱和由 CSS 取
       `--ds-ring-blur` / `--ds-ring-saturate`（与桌面 hover 上下选项同两枚令牌），
       本文件只写「拿几档」。--rbl（半径字面量）同批退役。 */
    el.style.setProperty('--rblf', p.blurf.toFixed(2));
    /* 转盘位姿（可读字批 2026-11-03）：邻签绕 Y 轴 −24°×k —— 环是横向圆环，
       邻签绕到圆心侧面 ⇒ 左邻右缘退进纸面、右邻对称；换签时 k 变 ⇒ 位移 +
       缩径 + 旋转同步插值（CSS transform 过渡）＝「转盘转过去」。中签 k=0
       恒 0°（正面朝向读者，不受透视变形 ⇒ 文字恒正）。 */
    el.style.setProperty('--rrot', `${(-RING_ROT_Y_DEG * k).toFixed(1)}deg`);
    el.classList.toggle('on', k === 0);
    el.classList.toggle('is-far', Math.abs(k) > RING_VISIBLE);
    /* 环方向类（k 的符号）：保留为**环位语义**（「这枚签绕到了哪一侧」），判据与
       手势腿都读它。**水平渐隐的 CSS 消费已整条退役**（方案 C 落地批 2026-11-06，
       作者令「文字两边不要渐隐」）—— 旧档 `--rfade` 宽度同步停写：化开这件事不再
       存在，留着它只会让下一个人以为还有一条水平遮罩在跑。 */
    el.classList.toggle('side-l', k < 0);
    el.classList.toggle('side-r', k > 0);
    el.setAttribute('aria-selected', k === 0 ? 'true' : 'false');
    el.tabIndex = Math.abs(k) <= 1 ? 0 : -1;
  }
  // 环带渐隐门控退役（方案 C 落地批）：旧档 2 签起给带子挂 `.fade`（双侧 14px
  // 羽化 mask）。水平渐隐整族退役后 `.fade` 无消费面 ⇒ 不再挂类（带子恒无 mask）。
  fitRingLabels();
}

// ══ 中签整字收束（作者令 2026-11-02 11:23「前置显示的那个标签，两端不要有虚化
// 渐隐」）════════════════════════════════════════════════════════════
// 上一批给所有签的 label 加了水平 alpha 渐隐（`.mf-strip-label` 的 mask-image）
// 来替代「…」。本令只撤**中签**那一段（CSS `.mf-strip-chip.on .mf-strip-label`
// 的 `mask-image: none`），两侧邻签的渐隐原样保留。
//
// 撤掉 mask 之后，超宽文字若只靠 `overflow: hidden` 硬裁，右端会**切半个字**——
// 比渐隐更难看。故本函数把中签 label 的 `max-width` 收到**「能完整放下的最大整字
// 前缀」**上：截断点永远落在字界（grapheme cluster，中文一字、emoji 一簇、拉丁
// 一个字母），一个完整字都不缺省、也绝不出现半个字，**不出省略号、不溢出签盒**。
// 多出来的部分照既有展开腿承载（点活签 → `.is-expanded` 加宽一档 → 2600ms 自动
// 收）；全名另有两处保底（label.textContent 全名 + chip.title），收束只压绘制宽。
//
//   实测（375 基线，中签 scale 1.14）：常态 label 可用宽 78px ⇒ 整 6 个汉字；
//   展开档可用宽 168.6px ⇒ 整 12 个汉字（= 展开腿在 48px 浮钮钳制下的几何上限）。
//
// 只在**中签**上生效：非中签的 label 每次重排都清掉内联 max-width，回到「由
// max-width 收紧 + mask 渐隐」的原始行为 ⇒ 邻签视觉零变化。
//
// 度量腿 = 隐藏探针 span（字体从 label 抄）+ 签的**内衬内容宽**（= 计算 max-width
// − 左右内衬 − 左右描边，CSS px）：探针不受 chip 的 `scale(--rsc)` 与 flex 收紧
// 影响 ⇒ 与 `max-width` 同一度量面。签宽是 auto（贴合内容收缩），故「可用宽」取
// 签的上限内容宽，而不是 label 的当前宽（后者会被文字长短反向污染）。
const FIT_EPS_PX = 0.05;        // 亚像素容差（advance 边界处的侧承，非墨迹）

/** 按 grapheme cluster 切分（中文一字 / emoji 一簇 / 拉丁一字母）。 */
function graphemes(text) {
  if (typeof Intl !== 'undefined' && Intl.Segmenter) {
    return [...new Intl.Segmenter(undefined, { granularity: 'grapheme' }).segment(text)]
      .map((s) => s.segment);
  }
  return Array.from(text);
}

/** 度量用的隐藏探针（body 直属：不受签名 flex 收紧、不受 chip 的 scale 影响 ——
 *  量到的是**未缩放 CSS px**，正好是 max-width 的度量面）。字体样式从 label 抄。 */
let fitProbe = null;
function fitProbeEl(label) {
  if (!fitProbe) {
    fitProbe = document.createElement('span');
    fitProbe.setAttribute('aria-hidden', 'true');
    fitProbe.style.cssText = 'position:absolute;left:-9999px;top:0;visibility:hidden;white-space:nowrap;pointer-events:none;contain:layout style;';
    document.body.appendChild(fitProbe);
  }
  const cs = getComputedStyle(label);
  fitProbe.style.font = cs.font;
  fitProbe.style.letterSpacing = cs.letterSpacing;
  fitProbe.style.wordSpacing = cs.wordSpacing;
  fitProbe.style.textTransform = cs.textTransform;
  return fitProbe;
}

/** 签的**目标档**内衬内容宽（CSS px，= max-width − 左右内衬 − 左右描边）。
 *  **不能直接读计算 max-width**：它带 220ms 过渡，切签瞬间读到的是过渡中的中间值
 *  （实测 34px ⇒ 中签只留 2 个字）。故先把该签的 `transition` 临时掐掉读一次目标值
 *  再复原（同一任务内改回 ⇒ 不触发重绘，无视觉抖动、无额外 DOM 节点）。
 *  **不造探针元素**：任何带 `.mf-strip-chip` 的离屏节点都会污染
 *  `querySelectorAll('.mf-strip-chip')` 的既有判据面（T13 / 手势腿 / 小点对账）。
 *  @returns {number} */
function chipInnerWidth(chip) {
  /* 陷阱（方案 C 落地批实测，别再加回来）：旧档为了拿**目标档** max-width 会先
     `chip.style.transition = 'none'`、读一次计算值、再复原。收束面从「只收中签」
     扩到「全组」以后，这一手会落在**正在切签的那几枚签**身上 —— 掐过渡的那次强制
     重算把**终点位姿**提前提交，整段切签动画就静默消失（实测：L3③ 无任何
     transitionend、L5 连拍零中间帧，且不影响任何静态判据 ⇒ 只有动的腿才看得见）。
     故此处只读不算：切签瞬间可能读到过渡起点档（比目标窄一档），稳态由下面
     `transitionend` 自校补齐。 */
  const cs = getComputedStyle(chip);
  const cap = parseFloat(cs.maxWidth);
  if (!Number.isFinite(cap)) return 0;
  let inner = cap - (parseFloat(cs.paddingLeft) || 0) - (parseFloat(cs.paddingRight) || 0)
    - (parseFloat(cs.borderLeftWidth) || 0) - (parseFloat(cs.borderRightWidth) || 0);
  // 引用钮批 0f2b45d62：展开档签内含 44px「引用此看板」热区（flex 0 0 44px）——
  // 它占的是同一份内容宽。收束预算不扣除的话，label 的内联 max-width 会大于真实
  // 可用盒：渲染宽 < max-width × --rsc，「不硬裁」合同失真（T13 实测差 45px）。
  const quote = chip.querySelector('.mf-strip-quote');
  if (quote) {
    const qcs = getComputedStyle(quote);
    if (qcs.display !== 'none') {
      const rsc = parseFloat((/** @type {HTMLElement} */ (chip)).style.getPropertyValue('--rsc')) || 1;
      inner -= quote.getBoundingClientRect().width / rsc;
    }
  }
  const star = chip.querySelector('.mf-cv-star');
  if (star && getComputedStyle(star).display !== 'none') {
    const rsc = parseFloat((/** @type {HTMLElement} */ (chip)).style.getPropertyValue('--rsc')) || 1;
    inner -= star.getBoundingClientRect().width / rsc;
  }
  return inner;
}

/** 把某枚签的 label 收到整字边界（幂等：先回原始态再量，收束只压绘制宽）。
 *  完整文件名批（作者令 2026-12-01 00:28「canvas手机端 打开html文件 底部也是
 *  截断的」）：邻签仍整字收束 —— label 的 max-width 收到「能完整放下的最大
 *  整字前缀」，截断点恒落在字界（不切半个字、不出省略号）。**中签（.on）**
 *  由 fitRingLabels 路由到 fitActiveLabel（canvas-reg 批两行硬上限，见其头注），
 *  本函数不再处理中签。旧档收中签到字界 = 「wireframe-desk」硬截，正是作者点名
 *  的反面。 */
function fitChipLabel(chip) {
  const label = /** @type {HTMLElement|null} */ (chip.querySelector('.mf-strip-label'));
  if (!label) return;
  label.style.maxWidth = '';                    // 回原始态：量到的是「未收束」的真实排版
  const avail = chipInnerWidth(chip);           // 签能容纳的文本上限（CSS px）
  if (avail <= 0) return;
  const chars = graphemes(label.textContent || '');
  if (!chars.length) return;
  const probe = fitProbeEl(label);
  probe.textContent = chars.join('');
  if (probe.getBoundingClientRect().width <= avail - FIT_EPS_PX) return;   // 全文放得下：不收
  let keep = 0;
  let keepW = 0;
  for (let i = 1; i < chars.length; i++) {
    probe.textContent = chars.slice(0, i).join('');
    const w = probe.getBoundingClientRect().width;
    if (w > avail - FIT_EPS_PX) break;          // 再放一个字就压进内衬 ⇒ 停在字界
    keep = i;
    keepW = w;
  }
  if (!keep) return;                            // 一个字都放不下（病态窄）：让 clip 兜底
  // 向上取整到 0.01：收到字界的那一刻不能比最后一个字的 advance 窄（窄 0.4px 就会
  // 削掉末字右缘的笔画 —— 那正是本批要消灭的「硬裁半个字」）。
  label.style.maxWidth = `${Math.ceil(keepW * 100) / 100}px`;
}

/** 活签（.on）label 的对账（尺寸恒定批 2026-12-06：**只回全名，不再缩字号**）。
 *  行数封顶与省略由 CSS 单源承担（mobileLayer.css `-webkit-line-clamp: 2` + 恒定
 *  盒高 --mf-chip-lh × 2）。完整文件名批（2026-12-02）那套「超两行就按
 *  12/11/10/9px 阶梯缩字号 + max-height:none 无限换行」在改后是**死代码**：
 *  ①clamp 后签盒高恒定，缩字号只会让字更小、行更多；②作者本轮令要的是
 *  「最多两行 + 尺寸固定」，不是「把全名挤进去」。故降级阶梯整段删除，本函数
 *  只剩两件事：把绘制文本复位成全名（幂等基准）+ 清掉旧批写过的内联宽/字号。 */
function fitActiveLabel(chip) {
  const label = /** @type {HTMLElement|null} */ (chip.querySelector('.mf-strip-label'));
  if (!label) return;
  const full = chip.dataset.fullLabel ?? label.textContent ?? '';
  chip.dataset.fullLabel = full;
  if (label.textContent !== full) label.textContent = full;    // 幂等回全名（全名通道）
  label.style.maxWidth = '';                                   // 收束/字号内联值一律归零
  label.style.fontSize = '';
}

/** 全体签的收束对账（方案 C 落地批 2026-11-06：**全组生效**，不再只收中签）。
 *  理由 = 水平渐隐整族退役（作者令「文字两边不要渐隐」）—— 旧档邻签超宽时靠
 *  方向 mask 化开兜底，mask 一去，若仍只收中签，邻签右端就会**硬裁半个字**。
 *  改为每枚签都把 label 收到字界（不出现半个字、不出省略号、不越签盒），
 *  代价是邻签可能比旧档少显示一个字（旧档那一个字本来也是半透明的）。
 *  canvas-reg 批：中签（.on）路由到 fitActiveLabel（两行硬上限 + 中省略）——
 *  旧「.on 短路不收束」随无限行换行档一并退役。 */
function fitRingLabels() {
  const strip = canvasUI?.strip;
  if (!strip) return;
  for (const chip of strip.querySelectorAll('.mf-strip-chip')) {
    const el = /** @type {HTMLElement} */ (chip);
    if (!el.querySelector('.mf-strip-label')) continue;
    if (el.classList.contains('on')) { fitActiveLabel(el); continue; }
    fitChipLabel(el);
  }
}

/** 切到第 idx 签（环绕安全；同签零动作）。@param {number} idx */
function switchToIndex(idx) {
  const docs = docTabs();
  if (!docs.length) return;
  const i = Math.min(docs.length - 1, Math.max(0, Math.round(idx)));
  const d = docs[i];
  if (!d || d.id === activeDocId()) return;
  logEvent('card-switch', { via: 'ring', tab: d.id });
  setActiveTab(d.id);
}

/** canvas 页同步：环标签重建（签名闸）+ 工具条态 + 小点指示器 + pane 收编 + 空态。 */
function syncCanvasPage() {
  if (!canvasUI) return;
  const docs = docTabs();
  const activeId = activeDocId();
  /* 内容区非空不变量（审阅收口空白面修复批 2026-11-19，作者令「切过去必须是
     可见内容，不许空白」）。真机实证的失效链：审阅页签收口时 `closeTab` 把**邻位
     签**激活，而邻位可能是**面板签**（`plugins` / `projects` / `wiki-graph` 这类
     PANEL_TAB_IDS）⇒ `activeDocId()` 为 null ⇒ `adoptActiveDoc()` 无 pane 可收编
     （`.mf-cv-host` 子节点 0），而 `.mf-cv-empty` 又因 `docTabs().length > 0` 保持
     hidden ⇒ canvas 页只剩空背景（实测：`#canvas-panel[display:none]` +
     `.mf-cv-host` 零子节点 + 活动签 = 面板签）。**不是**任何加载/品牌态 —— 页面里
     没有 splash 元素，等超时也不会自愈，故按「内容就绪」腿修，不引入计时器。
     自愈 = 本站于 canvas 页时切回最近的文档签（面板签不在环带/收编面上，本就不该
     占据手机页的活动槽）；不在 canvas 页时不动 ⇒ 桌面类语义零改。 */
  if (docs.length && !activeId && stack[stack.length - 1] === 'canvas') {
    logEvent('canvas-page-selfheal', { why: 'panel-tab-active', to: docs[0].id });
    setActiveTab(docs[0].id);
    return;
  }
  const sig = `${docs.map((d) => `${d.id}:${d.buStatus || ''}`).join('|')}::${activeId}`;
  if (canvasUI.strip.dataset.sig !== sig) {
    canvasUI.strip.dataset.sig = sig;
    canvasUI.star.remove();
    canvasUI.strip.innerHTML = '';
    for (const d of docs.filter((doc) => doc.id === activeId)) {
      const chip = document.createElement('div');
      chip.className = 'mf-strip-chip on is-expanded';
      chip.dataset.tabId = d.id;
      chip.setAttribute('role', 'tab');
      const label = document.createElement('span');
      label.className = 'mf-strip-label';
      label.textContent = d.label;
      chip.appendChild(label);
      if (d.buStatus === 'takingOver' || d.buStatus === 'pending') {
        const stBadge = document.createElement('span');
        stBadge.className = 'bu-header-status';
        stBadge.dataset.status = d.buStatus;
        stBadge.textContent = d.buStatus === 'takingOver' ? tt('接管中', 'Taking over') : tt('待接管', 'Pending');
        chip.appendChild(stBadge);
      }
      // ── 引用钮（canvas-tab-reference 批 2026-11-18）────────────────────────
      // 作者令逐字：「手机端我现在无法引用 canvas 标签页 我需要点击标签页顶部
      // 展开之后 我可以有一个引用按钮 现在是一个箭头 没什么意义」。
      //
      // 改前实测（本批报告 §①）：「箭头」= 本 span 的 `↗` 字形 —— 线是通的
      // （合成 el.click() 确实把引用送进 #attachment-preview），但它是**静态流内**
      // 元素，命中序上被签的 ::before 热区伪元素整片压住 ⇒ 真手指点不到（9/9 采样点
      // elementFromPoint 顶层恒为签本体）= 作者读到的「没什么意义」。
      // 故本批两件：① 命中层修复（css/mobileLayer.css `.mf-strip-quote` 升定位 +
      // z-index）；② 可见内容换成**同名控件的图标** —— 单源引用入口字形，**无文字**
      // （作者令 2026-11-18 22:10「引用只需要一个小图标就行了 不需要文字」）。
      // 箭头 `↗` 整条退役，不留装饰符、不加 tooltip 糊过去。
      //
      // 引用通路 = **单源复用**（零第三套引用体系）：本钮 →`quoteActiveCardRef()`
      // →（canvas.js）`refForTab` → `appendRefToActiveView` —— 与桌面右键「引用当前页」
      // 同一条通路、同一枚 chip 组件（composer 附件条 `.att-ref`）。另一支
      // feat/todo-card-click-left 的「点待办卡片补 # 引用」走的是同一条
      // appendRefToActiveView；本批不改通路、只改入口的外观与命中层。
      const quote = document.createElement('button');
      quote.type = 'button';
      quote.setAttribute('role', 'button');
      quote.setAttribute('tabindex', '0');
      quote.className = 'mf-strip-quote';
      quote.setAttribute('aria-label', tt('引用此看板', 'Quote this Canvas'));
      quote.title = tt('引用此看板', 'Quote this Canvas');
      // 钮面 = **一枚小图标**（作者令 · 2026-11-18 22:10 逐字「引用只需要一个小图标就行
      // 了 不需要文字」；同日早些的「保留可见文字」裁定以此为准，本钮**不留可见文字、
      // 不留文本子节点**）。字形 = 单源引用入口 `QUOTE_ENTRY_ICON`（js/quoteLogo.js，
      // 与 composer footer 引用键 / 气泡引用牌同一枚）。
      // 语义与可达性不靠可见字面承担，由 aria-label（唯一名字源）+ role=button +
      // tabindex=0 承担；命中盒仍 ≥44px（视觉面小、热区不缩：css 里 `--mhit` 撑盒，
      // `::after` 只画 28px 面）。箭头 `↗` 仍整条退役（换的是图标，不是回退装饰符）。
      // 落 DOM 走**既有安全构建路径**：`quoteEntryIconNode()`（quoteLogo.js 把同一份
      // 单源字形转成节点）→ `replaceChildren`，本处零裸 HTML 串赋值
      // （component-contract R5；本批判据见 scripts/check-component-contract.mjs）。
      const quoteIcon = quoteEntryIconNode();
      if (quoteIcon) quote.replaceChildren(quoteIcon);
      /** 引用动作（唯一引用通路）。setActiveTab 先行 = 引用对象是**刚点的那一签**的
       *  身份（不是「碰巧的活动签」）。
       *  场景 A（来自对话窗口）：回到该对话窗口（保留栈中 'chat' 或恢复 messagesSavedSession），
       *  直接引用进输入框，禁止自动 focus() 弹软键盘。
       *  场景 B（来自消息列表/非对话窗口）：回到消息列表，暂存引用并轻提示，待用户点进
       *  任意会话后自动填入并立即消费清空，同样禁止自动 focus()。 */
      const doQuote = () => {
        setActiveTab(d.id);
        const fromChat = stack.includes('chat') || messagesSavedSession === 'chat';
        if (fromChat) {
          pendingCanvasQuotes.length = 0;
          if (stack.includes('chat')) {
            popToPage('chat');
          } else {
            dockTo('messages');
          }
          blurChatInputIfFocused();
          void quoteActiveCardRef({ focus: false });
          return;
        }
        const ref = getActiveCardRef();
        if (!ref) return;
        stagePendingCanvasQuote(ref);
        goHome();
        blurChatInputIfFocused();
        window.__showToast?.(tt('已暂存引用，请选择会话', 'Quote staged, select a conversation'), 'info');
      };
      quote.addEventListener('click', (event) => {
        event.stopPropagation();
        doQuote();
      });
      quote.addEventListener('keydown', (event) => {
        if (event.key === 'Enter' || event.key === ' ') {
          event.preventDefault();
          event.stopPropagation();
          doQuote();
        }
      });
      chip.appendChild(quote);
      // 全名三处保留（对齐修正批：视觉上不再有「…」，但读屏/悬停仍拿得到全名;
      // canvas-reg 批起绘制文本可被 fitActiveLabel 收成两行中省略形态——全名
      // 通道不变）:
      //   ① label.textContent = 全名（fitActiveLabel 幂等回全名的基准；
      //      dataset.fullLabel 存全名原件）；
      //   ② chip.title = 全名（桌面悬停 / 长按提示）；
      //   ③ chip[aria-label] = 全名（读屏唯一名字源——绘制文本被中省略后仍
      //      播报完整文件名）+ 触屏展开腿 = 点活签 `.is-expanded`。
      chip.dataset.fullLabel = d.label;
      chip.title = d.label;
      chip.setAttribute('aria-label', d.label);
      const star = canvasUI.star;
      chip.insertBefore(star, label);
      canvasUI.strip.appendChild(chip);
      if (typeof lucide !== 'undefined') createIconsIn(chip);
    }
  }
  // 活签的全名展开态不跨切签存活（换签即收，防宽签压邻签）。
  for (const chip of canvasUI.strip.querySelectorAll('.mf-strip-chip.is-expanded')) {
    if ((/** @type {HTMLElement} */ (chip)).dataset.tabId !== activeId) chip.classList.remove('is-expanded');
  }
  layoutRing();
  syncDots();
  // 位置读数仍留 sr-only live 区（小点是纯视觉，读屏靠这行播报「第几/共几」）。
  const idx = docs.findIndex((d) => d.id === activeId);
  const cnt = /** @type {HTMLElement|null} */ (canvasUI.toolbar.querySelector('.mf-cv-count'));
  if (cnt) cnt.textContent = docs.length > 1 && idx >= 0 ? `${idx + 1}/${docs.length}` : '';
  // Canvas 改造批②⑤（2026-10-31 作者令）：工具条 = 左叉号 + 右堆叠视角钮
  // （计数改 sr-only；档位读数下沉到底部小点指示器）。
  const stackBtn = /** @type {HTMLButtonElement|null} */ (canvasUI.toolbar.querySelector('.mf-cv-stack'));
  if (stackBtn) stackBtn.disabled = docs.length === 0;
  const filterBtn = /** @type {HTMLButtonElement|null} */ (canvasUI.toolbar.querySelector('.mf-cv-filter'));
  if (filterBtn) {
    const filtered = isProjectFilterActive();
    const fCnt = getProjectFilterActiveCount();
    filterBtn.disabled = !hasAnyCanvasTabs();
    filterBtn.classList.toggle('is-filtered', filtered);
    filterBtn.setAttribute('aria-pressed', filtered ? 'true' : 'false');
    const badge = /** @type {HTMLElement|null} */ (filterBtn.querySelector('.canvas-filter-badge'));
    if (badge) {
      badge.hidden = !filtered;
      badge.textContent = filtered ? String(fCnt) : '';
    }
  }
  const closeBtn = /** @type {HTMLButtonElement|null} */ (canvasUI.toolbar.querySelector('.mf-cv-close'));
  if (closeBtn) closeBtn.disabled = docs.length === 0;
  const isFilteredEmpty = docs.length === 0 && isProjectFilterActive() && hasAnyCanvasTabs();
  const emptyTitle = canvasUI.empty.querySelector('.mf-cv-empty-title');
  const emptySub = canvasUI.empty.querySelector('.mf-cv-empty-sub');
  const emptyReset = /** @type {HTMLButtonElement|null} */ (canvasUI.empty.querySelector('.mf-cv-empty-reset'));
  if (emptyTitle) emptyTitle.textContent = isFilteredEmpty ? tt('当前筛选下暂无标签页', 'No tabs match the selected projects') : tt('看板暂无文档卡片', 'No document cards yet');
  if (emptySub) /** @type {HTMLElement} */ (emptySub).hidden = isFilteredEmpty;
  if (emptyReset) emptyReset.hidden = !isFilteredEmpty;
  adoptActiveDoc();
  canvasUI.empty.hidden = docs.length > 0;
  canvasUI.strip.hidden = docs.length === 0;
  canvasUI.toolbar.hidden = docs.length === 0 && !isFilteredEmpty;
  canvasUI.host.hidden = docs.length === 0;
  if (stackOpen) syncDeck();
}

/** 全名展开的自动收起定时（同一时刻至多一枚活签展开）。@type {number} */
let labelCollapseTimer = 0;
function armLabelCollapse(chip) {
  clearTimeout(labelCollapseTimer);
  labelCollapseTimer = window.setTimeout(() => {
    chip.classList.remove('is-expanded');
    fitRingLabels();     // 收回常态宽度 ⇒ 重按整字收束
  }, 2600);
}

// ══ 底部小点指示器（作者令 2026-11-02 07:22 §三）════════════════════
// 数量规则：n = 1 不显示；n ≥ 2 显示且最多 3 点（DOTS_MAX）。n > 3 时点**不滑动**
// ——点数恒 3，序号归一映射到 0/1/2 三档，当前位置由「高亮点」表达（申报口径）。
// 交互：见下方 bindDots 头注（长按门槛已退役，一上手即响应）。

/** 标签序号 → 点位（n ≤ 3 一一对应；n > 3 三段归一）。@returns {number} */
function dotBucket(idx, n) {
  if (n <= DOTS_MAX) return Math.max(0, idx);
  return Math.round((idx * (DOTS_MAX - 1)) / (n - 1));
}

/** 点位 → 该点的代表签序号（n > 3 时取该段首签；n ≤ 3 即本签）。@returns {number} */
function dotIndex(bucket, n) {
  if (n <= DOTS_MAX) return Math.min(bucket, n - 1);
  return Math.round((bucket * (n - 1)) / (DOTS_MAX - 1));
}

/** 小点重绘（点数 + 高亮；点数变化才重建 DOM，其余只改类）。 */
function syncDots() {
  const dotsEl = canvasUI?.dots;
  if (!dotsEl) return;
  const docs = docTabs();
  const n = docs.length;
  const ai = Math.max(0, docs.findIndex((d) => d.id === activeDocId()));
  const count = n < 2 ? 0 : Math.min(DOTS_MAX, n);
  dotsEl.hidden = count === 0;
  dotsEl.setAttribute('aria-hidden', count === 0 ? 'true' : 'false');
  if (Number(dotsEl.dataset.count) !== count) {
    dotsEl.dataset.count = String(count);
    dotsEl.innerHTML = '';
    for (let i = 0; i < count; i++) {
      const dot = document.createElement('span');
      dot.className = 'mf-dot';
      dotsEl.appendChild(dot);
    }
  }
  const on = dotBucket(ai, n);
  [...dotsEl.querySelectorAll('.mf-dot')].forEach((el, i) => el.classList.toggle('on', i === on));
  dotsEl.dataset.n = String(n);
  dotsEl.dataset.idx = String(ai);
}

/** 触感反馈（有 vibrate API 才响；reduced-motion 不影响触感，仅关动效）。 */
function hapticTap(ms = 8) {
  try { navigator.vibrate?.(ms); } catch { /* 无 API / 被策略拒 */ }
}

/** 小点手势区（作者令 2026-11-02 21:47 §二「三点区手势化……不用长按才响应」）：
 *  一上手即响应 —— 左右滑换签（快弹/位移双判据）、上滑进堆叠、下滑关标签
 *  （作者 21:54 裁定：关标签零确认）、轻触点跳签。阈值常量见上方 DOT_* 注释。 */
function bindDots(dotsEl) {
  /** @type {{id: number, x0: number, y0: number, t0: number, lx: number, lt: number,
   *          vx: number, axis: string|null, bucket: number}|null} */
  let g = null;
  const endGrip = () => dotsEl.classList.remove('is-grip');
  dotsEl.addEventListener('pointerdown', (e) => {
    if (e.pointerType === 'mouse' && e.button !== 0) return;
    const docs = docTabs();
    if (!docs.length) return;      // 无文档卡 = 手势区无对象（空态另有空态面）
    e.stopPropagation();          // 不惊动页面壳的边缘返回/切卡手势
    // 点按落点必须**下手时**取：setPointerCapture 会把后续 pointer 事件整体
    // 重定向到采集元素（pointerup.target 恒为 dotsEl，closest('.mf-dot') 恒
    // null ⇒ 轻触跳签整条腿失效 —— 探针实证）。
    // 其次，胶囊的 44px 热区是 ::before 伪元素（纵向把 26px 本体外扩），伪元素
    // 参与父元素的命中 ⇒ 落在点上方的指针 target 是 .mf-dots 本身（closest 拿
    // 不到点）。故 target 拿不到点时按**横坐标几何**兜底：取水平覆盖 x 的点。
    const hitEl = /** @type {Element|null} */ (e.target instanceof Element ? e.target.closest('.mf-dot') : null);
    const dots = [...dotsEl.querySelectorAll('.mf-dot')];
    const bucket0 = hitEl ? dots.indexOf(hitEl) : dots.findIndex((d) => {
      const r = d.getBoundingClientRect();
      return e.clientX >= r.left - 3 && e.clientX <= r.right + 3;
    });
    g = {
      id: e.pointerId, x0: e.clientX, y0: e.clientY, t0: performance.now(),
      lx: e.clientX, lt: performance.now(), vx: 0,
      axis: null, bucket: bucket0,
    };
    try { dotsEl.setPointerCapture(e.pointerId); } catch { /* 合成事件无 capture */ }
  });
  dotsEl.addEventListener('pointermove', (e) => {
    if (!g || e.pointerId !== g.id) return;
    const dx = e.clientX - g.x0;
    const dy = e.clientY - g.y0;
    // 末段速度 EMA（快弹判据用；普通位移腿不依赖它）。
    const dt = Math.max(1, performance.now() - g.lt);
    g.vx = 0.6 * g.vx + 0.4 * ((e.clientX - g.lx) / dt);
    g.lx = e.clientX;
    g.lt = performance.now();
    if (!g.axis && (Math.abs(dx) > DOT_AXIS_PX || Math.abs(dy) > DOT_AXIS_PX)) {
      g.axis = Math.abs(dx) >= Math.abs(dy) ? 'x' : 'y';
      // 横划即放大态（不等长按 —— 「抓住了」的读感保留，零等待）。
      if (g.axis === 'x') dotsEl.classList.add('is-grip');
    }
    if (g.axis !== 'x') return;
    // 横划**不在拖动中逐签换**（一次滑 = 一张，松手提交）：早期实现按
    // dx/26px 步距在「下手时基准」上连跳，52px 的快扫会一次翻两张 —— 与
    // 「左右滑 = 上一张 / 下一张」的语义不符（探针实证：52px 滑出落在两张
    // 之后）。拖动中只维持放大态（is-grip）作「抓住了」的临界反馈。
  });
  const finish = (e, cancelled) => {
    if (!g || e.pointerId !== g.id) return;
    const { axis, bucket, vx } = g;
    const dx = e.clientX - g.x0;
    const dy = e.clientY - g.y0;
    g = null;
    endGrip();
    if (cancelled) return;
    // 轻触（未过轴锁）：落点小点 = 跳到该点对应签。
    if (!axis) {
      if (bucket >= 0) {
        switchToIndex(dotIndex(bucket, docTabs().length));
        hapticTap(6);
      }
      return;
    }
    if (axis === 'x') {
      // 横向提交 = 位移阈 或 快弹（短位移 + 末段速度）。
      const hit = Math.abs(dx) >= DOT_SWIPE_X_PX ||
        (Math.abs(dx) >= DOT_FLICK_X_PX && Math.abs(vx) >= DOT_FLICK_V_PX_MS);
      if (hit && docTabs().length > 1) {
        logEvent('dots-swipe-x', { dx: Math.round(dx), dir: dx < 0 ? 1 : -1 });
        switchDocCard(dx < 0 ? 1 : -1);
        hapticTap(6);
      }
      return;
    }
    // 纵向：上滑进堆叠 / 下滑关当前标签（关标签 = closeTab 一发，零确认 ——
    // 作者 21:54 裁定「只是关闭标签页而已」；语义 = 关页签不是删文档）。
    if (dy <= -DOT_SWIPE_Y_PX) {
      if (!stackOpen) {
        logEvent('dots-swipe-up', { dy: Math.round(dy) });
        toggleDeck(true);
        hapticTap(8);
      }
    } else if (dy >= DOT_SWIPE_Y_PX) {
      logEvent('dots-swipe-down', { dy: Math.round(dy) });
      closeCard();
      hapticTap(12);
    }
  };
  dotsEl.addEventListener('pointerup', (e) => finish(e, false));
  dotsEl.addEventListener('pointercancel', (e) => finish(e, true));
  // 触屏长按的系统 contextmenu 一律吞掉（手势区自己的语义，不弹原生菜单）。
  dotsEl.addEventListener('contextmenu', (e) => e.preventDefault());
}

// ══ 堆叠视角（iOS app switcher 形态；作者令 2026-11-02 21:47 §三）════════
// 以作者附图（iPhone app switcher 实拍）为设计基准：
//   · **中央卡最大最清晰**，左右相邻卡**被裁切只露一部分**（横列，露约 1/3 卡身）；
//   · **越往边越暗**（邻卡 brightness 压暗 + 减淡 + 模糊，连续曲线）；
//   · **背景重度模糊**（浮层 backdrop blur 重档，阅读面在背后化开）；
//   · **每张卡有真实内容快照**（不是空白框也不是标题占位）——快照管线**单源复用
//     桌面 canvas.js 的 deckSnapshotNode 内核**（md/代码/html/图片/pdf 各自的
//     真渲染面克隆），本文件只做缓存与挂载；内容指纹（canvasSnapshotStamp）
//     命中即不重截，「内容变了再重截」由指纹失配兜底 —— 作者令「同一张卡不
//     重复截图，内容变了再重截」。
//   · 卡上方有可辨识标识（类型图标 + 标题 + ✕，参考图的「图标 + 名字」档）。
// 交互（与阅读面语义连续）：
//   · 左右拖 = 换中央卡（跟手 + 松手吸附/回弹）；
//   · 点中央卡 = 收面回阅读；点邻卡 = 换入中央；点 ✕ = 关该标签；
//   · 纵拖下滑 = 关当前标签（零确认，作者 21:54 裁定）；上滑 = 收面回阅读；
//   · 显式出口 = 头行 ✕ / Esc（可点等价入口，Apple HIG 硬要求）。
const DECK_VISIBLE = 2;

/** 堆叠卡视图开关态。 */
let stackOpen = false;
/** @type {{view: HTMLElement, stage: HTMLElement, count: HTMLElement,
 *          cards: Map<string, HTMLElement>}|null} */
let deckUI = null;
/** 拖动中的临时位移（px）：正值方向由轴决定 —— 横拖 = 卡列平移（换中央卡），
 *  纵拖 = 中央卡下坠（关闭预览）/ 整列上移（收面预览）。 */
let deckDragDx = 0;
let deckDragDy = 0;
/** 卡内 ✕ / 点卡换入的 pointerup 抑制窗（跟手拖过后松手不触发 click）。 */
let deckDragEndedAt = 0;

// ── 快照缓存（作者令「同一张卡不重复截图，内容变了再重截」）────────────
// tabId → { node, srcW, kind, stamp }。stamp = canvas.js canvasSnapshotStamp()
// 的内容指纹：命中即挂缓存节点（零重截）；失配（内容/类型变了）才走重截。
// 缓存不随堆叠面关闭清空（卡在、快照在），由指纹失配驱动刷新 —— 面每次开合
// 都重截的话，连开连关就是纯浪费（作者令的另一半「同一张卡不重复截图」）。
/** @type {Map<string, {node: Element, srcW: number, kind: string, stamp: string}>} */
const deckSnapCache = new Map();
/** 挂载中标记（防同卡并发重截；rAF 批处理用）。 */
const deckSnapPending = new Set();
/** 快照构建读数探针（性能验收 I9 用；window 只读）。 */
let deckSnapLastMs = 0;
/** 累计真建次数（缓存命中不计数）—— 「内容变了才重截」的机械判据。 */
let deckSnapBuilds = 0;
/** 单次构建的最长耗时（掉帧面读数）。 */
let deckSnapMaxMs = 0;

/** 建一张卡的快照并挂进 thumb 槽（mock 先在，真快照好了就位替换 —— 不闪白）。
 *  失败（不可克隆腿）= 留 mock，不清空：mock 也是桌面 deckThumbMock 单源。 */
function deckMountSnapshot(id, card) {
  if (deckSnapPending.has(id)) return;
  const thumb = card.querySelector('.mf-deck-thumb');
  if (!thumb) return;
  const stamp = canvasSnapshotStamp(id);
  const cached = deckSnapCache.get(id);
  if (cached && cached.stamp === stamp && cached.node.isConnected) return;
  if (!stamp) { deckSnapCache.delete(id); return; }   // 不可克隆面 → mock 兜底
  deckSnapPending.add(id);
  // rAF 卸载到下一帧：开面当帧只做布局，快照构建（cloneNode 重活）不挤首帧。
  requestAnimationFrame(() => {
    deckSnapPending.delete(id);
    if (!stackOpen || !deckUI || !docTabs().some((d) => d.id === id)) return;
    const t0 = performance.now();
    let snap = null;
    try {
      snap = canvasSnapshotFor(id, deckCardW());
    } catch { snap = null; }
    deckSnapLastMs = performance.now() - t0;
    deckSnapBuilds++;
    if (deckSnapLastMs > deckSnapMaxMs) deckSnapMaxMs = deckSnapLastMs;
    if (!snap || !snap.node) return;                 // 不可克隆 → mock 留守
    deckSnapCache.set(id, { node: snap.node, srcW: snap.srcW, kind: snap.kind, stamp });
    const slot = deckUI.cards.get(id)?.querySelector('.mf-deck-thumb');
    if (!slot) return;
    mountDeckSnapNode(slot, snap.node, snap.srcW, snap.kind);
  });
}

/** 快照节点挂载（桌面 .card-snap 同语言：原宽渲染 + scale 缩进槽，origin 左上，
 *  只读）。img 腿 = object-fit contain 直排（同桌面 card-snap-img 档）。 */
function mountDeckSnapNode(slot, node, srcW, kind) {
  const wrap = document.createElement('div');
  wrap.className = 'mf-deck-snap';
  wrap.dataset.kind = kind;
  const inner = document.createElement('div');
  inner.className = 'mf-deck-snap-inner';
  const slotW = Math.max(1, slot.clientWidth || (deckUI ? deckCardW() : 320));
  if (kind === 'img') {
    /** @type {HTMLElement} */ (node).classList.add('mf-deck-snap-img');
    /* 图片快照腿的几何单源 = 槽盒（CSS `.mf-deck-snap[data-kind="img"]
       .mf-deck-snap-inner { inset:0 }` ⇒ img 的 100%/100% + object-fit:contain
       有确定盒可解 = 按槽宽等比铺满、高受限时居中留白）。
       但克隆节点带的是**阅读面当时的内联变换**（viewers/image.js 的
       `translate(tx,ty) scale(s)`）—— 那是「按阅读视口算的适屏比」，原样带进
       卡槽就是作者实拍的「缩略图缩成中间一小块四周全白」（实测渲染宽 = 槽宽
       的 0.349 = 旧 fit 的 s 值，不是槽盒几何）。故此处必须掐掉内联几何：
       卡面是**只读缩放面**，视觉尺寸只由槽盒决定，与源视口的缩放态无关。 */
    const imgEl = /** @type {HTMLElement} */ (node);
    imgEl.style.transform = '';
    imgEl.style.transformOrigin = '';
    imgEl.style.width = '';
    imgEl.style.height = '';
    inner.appendChild(node);
  } else {
    const k = srcW > 0 ? slotW / srcW : 1;
    inner.style.width = `${srcW}px`;
    inner.style.transform = `scale(${k.toFixed(4)})`;
    inner.appendChild(node);
  }
  wrap.appendChild(inner);
  slot.replaceChildren(wrap);
  slot.classList.add('has-snap');
}

/** 中央卡宽（快照 srcW 与拖拽几何共用一个口径）。@returns {number} */
function deckCardW() {
  const stage = deckUI?.stage;
  const w = stage?.clientWidth || (canvasUI?.host?.clientWidth ?? window.innerWidth);
  return Math.max(240, Math.round(w * DECK_CARD_W_RATIO));
}

/** 卡片翻页视图构建（一次）：头行「N 张文档」+ ✕，卡叠舞台（.mf-deck）。
 *  浮层宿主仍用 .mf-stack-view 类名（开合动画/工具条让位选择器零改）。 */
function buildDeckView(wrap) {
  const view = document.createElement('div');
  view.className = 'mf-stack-view';
  view.hidden = true;
  const head = document.createElement('div');
  head.className = 'mf-stack-head ds-chrome-band';
  const count = buildPanelTitleCapsule('');
  count.classList.add('mf-stack-count');
  const x = document.createElement('button');
  x.type = 'button';
  x.className = 'mf-stack-x g2-fab';
  x.title = tt('返回标签视图', 'Back to tabs');
  x.setAttribute('aria-label', x.title);
  x.innerHTML = '<i data-lucide="x"></i>';
  x.addEventListener('click', () => toggleDeck(false));
  head.append(count, x);
  const stage = document.createElement('div');
  stage.className = 'mf-deck';
  view.append(head, stage);
  wrap.appendChild(view);
  bindDeckSwipe(stage);
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && stackOpen) toggleDeck(false);
  });
  deckUI = { view, stage, count, cards: new Map() };
  if (typeof lucide !== 'undefined') createIconsIn(head);
  return view;
}

/** 堆叠面拖拽（iOS app switcher 手势；轴锁 + 分轴语义）：
 *  · 横轴 = 卡列跟手平移，松手过 DECK_SWITCH_PX 换中央卡，不过阈回弹；
 *  · 纵轴任一方向 = 中央卡跟手移动 + 渐淡，松手过 DECK_SWIPE_Y_PX 关闭当前标签。 */
function bindDeckSwipe(stage) {
  /** @type {{id: number, x0: number, y0: number, axis: string|null}|null} */
  let g = null;
  /** 只读 QA 探针：本次手势锁定的轴（x|y|null）与累计判轴次数。 */
  const probe = { axis: /** @type {string|null} */ (null), claims: 0 };
  (/** @type {any} */ (window)).__nfDeckSwipe = probe;
  stage.addEventListener('pointerdown', (e) => {
    if (e.pointerType === 'mouse' && e.button !== 0) return;
    if (performance.now() < deckDragEndedAt) return;  // 拖后松手的 click 抑制窗内不再武装
    const t = /** @type {Element} */ (e.target);
    if (t.closest('button')) return;         // 卡内 ✕ 不参与翻页
    g = { id: e.pointerId, x0: e.clientX, y0: e.clientY, axis: null };
    probe.axis = null;
    // capture 延到轴锁后才抢：一上手就 setPointerCapture 会把 pointerup 整体
    // 重定向到舞台 ⇒ 卡面（含卡内 ✕ / 点卡换入）的 click 永不触发（探针实证）。
  });
  stage.addEventListener('pointermove', (e) => {
    if (!g || e.pointerId !== g.id) return;
    const dx = e.clientX - g.x0;
    const dy = e.clientY - g.y0;
    // 一次性判轴：越出死区（合位移 max(|dx|,|dy|) > DECK_AXIS_PX）那一刻取主导轴，
    // 之后 g.axis 不再改写 ⇒ 本次手势内轴恒定（不因后续斜向分量翻转）。
    if (!g.axis && Math.max(Math.abs(dx), Math.abs(dy)) > DECK_AXIS_PX) {
      g.axis = Math.abs(dx) >= Math.abs(dy) ? 'x' : 'y';
      probe.axis = g.axis;
      probe.claims += 1;
      if (g.axis) {
        try { stage.setPointerCapture(e.pointerId); } catch { /* 合成事件无 capture */ }
        stage.dataset.dragging = '1';             // CSS 关过渡（直写变量即跟手）
      }
    }
    if (!g.axis) return;
    if (g.axis === 'x') {
      deckDragDx = dx;
      deckDragDy = 0;
    } else {
      deckDragDy = dy;
      deckDragDx = 0;
    }
    layoutDeck();
  });
  const finish = (e, cancelled) => {
    if (!g || e.pointerId !== g.id) return;
    const { axis } = g;
    const dx = e.clientX - g.x0;
    const dy = e.clientY - g.y0;
    g = null;
    deckDragDx = 0;
    deckDragDy = 0;
    delete stage.dataset.dragging;            // 回过渡档：回弹/落位走弹簧
    // 只有**真的拖过**（轴锁建立过）才吞后续 click：一次纯点按没有轴 ⇒ click 必须
    // 照常送达卡面（否则「点邻卡换入 / 点中央卡收面」两条可点等价入口全废 ——
    // 点按的 pointerup 也会把 click 抑制窗打开，click 紧跟着就被吞掉）。
    if (axis) deckDragEndedAt = performance.now() + 350;
    if (cancelled) { layoutDeck(); return; }
    if (axis === 'x') {
      // 横向提交：左滑（dx<0）= 下一张；右滑 = 上一张。吸附 = 落到该签。
      if (Math.abs(dx) > DECK_SWITCH_PX && docTabs().length > 1) {
        logEvent('deck-page', { dir: dx < 0 ? 1 : -1 });
        switchDocCard(dx < 0 ? 1 : -1);
        hapticTap(6);
      }
    } else if (axis === 'y') {
      if (Math.abs(dy) >= DECK_SWIPE_Y_PX) {
        // Both vertical directions close the active card; horizontal switching is unchanged.
        logEvent('deck-close', { via: dy < 0 ? 'swipe-up' : 'swipe-down' });
        closeCard();
        hapticTap(12);
        return;                                // 面已收，无需回弹排版
      }
    }
    layoutDeck();                             // 回弹/落位（过阈时活动签已变）
  };
  stage.addEventListener('pointerup', (e) => finish(e, false));
  stage.addEventListener('pointercancel', (e) => finish(e, true));
}

/** 单张卡面（图标 + 标题 + ✕ + **真实内容快照**）。
 *  快照先在 mock（桌面 deckThumbMock 单源，立即有面），rAF 里换真快照。 */
function buildDeckCard(doc) {
  const card = document.createElement('div');
  card.className = 'mf-deck-card';
  card.dataset.tabId = doc.id;
  card.setAttribute('role', 'tab');
  const face = deckFaceOf({ id: doc.id, title: doc.label });
  const top = document.createElement('div');
  top.className = 'mf-deck-top';
  const icon = document.createElement('span');
  icon.className = 'mf-deck-icon';
  icon.innerHTML = face.icon;
  const title = document.createElement('span');
  title.className = 'mf-deck-title';
  title.textContent = doc.label;
  title.title = doc.label;
  const x = document.createElement('button');
  x.type = 'button';
  x.className = 'mf-deck-x';
  x.title = tt('关闭卡片', 'Close card');
  x.setAttribute('aria-label', `${tt('关闭', 'Close')} ${doc.label}`);
  x.innerHTML = '<i data-lucide="x"></i>';
  x.addEventListener('pointerdown', (e) => e.stopPropagation());
  x.addEventListener('click', (e) => {
    e.stopPropagation();
    logEvent('card-close', { tab: doc.id, via: 'deck' });
    closeTab(doc.id);
    syncCanvasPage();
  });
  top.append(icon, title, x);
  const thumb = document.createElement('div');
  thumb.className = 'mf-deck-thumb';
  thumb.innerHTML = face.thumb;
  card.append(top, thumb);
  /* 点击语义（iOS app switcher 同构）：
     · 邻卡（露出的那一段）= 换入中央（不换视图）；
     · 中央卡（= 活动签）= 收面回阅读。 */
  card.addEventListener('click', () => {
    if (performance.now() < deckDragEndedAt) return;   // 跟手拖过 = 不是点击
    if (doc.id !== activeDocId()) {
      logEvent('card-switch', { via: 'deck', tab: doc.id });
      setActiveTab(doc.id);
      return;
    }
    logEvent('deck-exit', { via: 'front-card' });
    toggleDeck(false);
  });
  return card;
}

/** 卡列位姿对账（唯一几何源；CSS 只消费 --dtx/--dty/--dsc/--dop/--ddark/--dblur）。
 *  iOS app switcher 形态：中央卡（|k|=0）满幅清晰；邻卡（|k|=1）横移露出约
 *  1/3、缩径、压暗、轻模糊；第二邻（|k|=2）更远更暗；再远（|k|>2）隐藏
 *  （class .is-far，op 已压到近 0 —— 留在列里只为换卡连续性）。
 *  |k| 是环距（整数），故位姿是**三档表**而非插值式；越靠边越暗越糊由档位
 *  单调性保证，拖动中的跟手连续量只来自 deckDragDx/deckDragDy（不是几何插值）：
 *    |k|   scale   opacity  brightness  blur
 *    0     1.000   1.000    1.000       0px     ← 中央
 *    1     0.840   0.920    0.620       1.4px   ← 邻卡
 *    2     0.720   0.520    0.340       3.2px   ← 第二邻
 */
function layoutDeck() {
  if (!deckUI) return;
  const docs = docTabs();
  if (!docs.length) return;
  const ai = Math.max(0, docs.findIndex((d) => d.id === activeDocId()));
  const cardW = deckCardW();
  const step = cardW * DECK_SIDE_STEP_RATIO;
  for (const [id, card] of deckUI.cards) {
    const i = docs.findIndex((d) => d.id === id);
    if (i < 0) continue;
    const k = ringOffset(i - ai, docs.length);
    const ak = Math.abs(k);
    const scale = ak === 0 ? 1 : (ak === 1 ? DECK_SCALE_SIDE : DECK_SCALE_FAR);
    const op = ak === 0 ? 1 : ak === 1 ? 0.92 : 0.52;
    const dark = ak === 0 ? 1 : ak === 1 ? 0.62 : 0.34;
    const blur = ak === 0 ? 0 : ak === 1 ? 1.4 : 3.2;
    // 中央卡 = 前景：拖划跟手（横 = 换卡预览 / 纵 = 下坠关预览、上移收面预览）；
    // 两侧卡零位移（P2 续批⑤ 作者令「叠卡滑动只动前景卡」）：跟手位移只属于
    // 前景卡，背景卡恒在自身环位（--dtx = k*step / --dty = 0，机检按 DOM 数值
    // 断言）；换卡落位仍由松手后的 transform 过渡承担（拖动中 data-dragging
    // 关过渡，松手恢复 —— 与既有机检 mobile-canvas-sheet T3 同面）。
    const dtx = k * step + (ak === 0 ? deckDragDx : 0);
    const dty = ak === 0 ? deckDragDy * 0.9 : 0;
    card.style.setProperty('--dtx', `${dtx.toFixed(1)}px`);
    card.style.setProperty('--dty', `${dty.toFixed(1)}px`);
    card.style.setProperty('--dsc', scale.toFixed(3));
    card.style.setProperty('--dop', String(op));
    card.style.setProperty('--ddark', dark.toFixed(2));
    card.style.setProperty('--dblur', `${blur.toFixed(2)}px`);
    // 中央卡拖动中随下坠/上移淡出（关闭/收面的跟手反馈）。
    if (ak === 0 && deckDragDy !== 0) {
      const fade = Math.max(0.35, 1 - Math.abs(deckDragDy) / 420);
      card.style.setProperty('--dop', fade.toFixed(3));
    }
    card.style.zIndex = String(60 - ak);
    card.classList.toggle('on', ak === 0);
    card.classList.toggle('is-far', ak > DECK_VISIBLE);
    card.tabIndex = ak === 0 ? 0 : -1;
    card.setAttribute('aria-selected', ak === 0 ? 'true' : 'false');
  }
}

/** 卡列重建（签名闸 = 签集）；点卡换入、✕ 关卡、拖拽换卡/关卡三腿都在此对账。 */
function syncDeck() {
  if (!deckUI || !stackOpen) return;
  const docs = docTabs();
  deckUI.count.textContent = docs.length ? tt(`${docs.length} 张文档`, `${docs.length} cards`) : '';
  deckUI.count.dataset.n = String(docs.length);
  const sig = docs.map((d) => d.id).join('|');
  if (deckUI.stage.dataset.sig !== sig) {
    deckUI.stage.dataset.sig = sig;
    deckUI.stage.innerHTML = '';
    deckUI.cards.clear();
    for (const d of docs) {
      const card = buildDeckCard(d);
      deckUI.stage.appendChild(card);
      deckUI.cards.set(d.id, card);
    }
  }
  // 卡集变了 ⇒ 缓存里已无主稿的条目清掉（防 Map 无界增长）
  for (const id of [...deckSnapCache.keys()]) {
    if (!docs.some((d) => d.id === id)) deckSnapCache.delete(id);
  }
  layoutDeck();
  // 快照：仅中央卡（ak=0）同步挂载；两侧邻卡分帧在 rAF 中逐张补齐，避免开卡瞬间长任务阻塞。
  const ordered = docs
    .map((d) => ({ id: d.id, ak: Math.abs(ringOffset(docs.findIndex((x) => x.id === d.id) - Math.max(0, docs.findIndex((x) => x.id === activeDocId())), docs.length)) }))
    .filter((o) => o.ak <= DECK_VISIBLE)
    .sort((a, b) => a.ak - b.ak);
  const deferred = [];
  for (const o of ordered) {
    const card = deckUI.cards.get(o.id);
    if (!card) continue;
    if (o.ak === 0) deckMountSnapshot(o.id, card);
    else deferred.push({ id: o.id, card });
  }
  if (deferred.length) {
    let di = 0;
    const step = () => {
      if (!stackOpen || !deckUI) return;
      const item = deferred[di++];
      if (item && item.card.isConnected) deckMountSnapshot(item.id, item.card);
      if (di < deferred.length) requestAnimationFrame(step);
    };
    requestAnimationFrame(step);
  }
}

/** 堆叠卡视图开合（open 省略 = 翻转）。开 = 摘 hidden → 建卡 → 下一帧 .open
 *  （浮面淡入 + 卡叠逐张自落位升起，CSS 承接，免同步强制回流）；收 = 摘 .open 即时回落 →
 *  淡出后 hidden（.closing 清零递延不拖尾）。 */
function toggleDeck(open) {
  if (!deckUI) return;
  const next = open === undefined ? !stackOpen : !!open;
  if (next === stackOpen) return;
  stackOpen = next;
  deckDragDx = 0;
  deckDragDy = 0;
  logEvent('canvas-stack-' + (next ? 'open' : 'close'));
  const view = deckUI.view;
  if (next) {
    view.hidden = false;
    view.classList.remove('closing');
    syncDeck();                        // 先建卡（卡生于收合落位态，:not(.open) 初始样式）
    requestAnimationFrame(() => {
      if (stackOpen) view.classList.add('open');
    });
  } else {
    view.classList.remove('open');
    view.classList.add('closing');
    setTimeout(() => {
      if (!stackOpen) { view.hidden = true; view.classList.remove('closing'); }
    }, 200);
  }
  syncCanvasPage();                    // 工具条让位/计数对账（:has 选择器读 hidden 态）
}

/** canvas 页内容臂构建（一次；环标签带 + 工具条 + 文档区 + 空态 + 小点 +
 *  卡叠视图）。Canvas 改造批②⑤（2026-10-31 作者令）：工具条换代 = 左叉号
 *  （液态玻璃悬浮钮）+ 右堆叠视角钮（.g2-fab 复用液体玻璃 v2 材质，零新造）。
 *  标签栏重做批（2026-11-02 07:22 作者令）：
 *   ① 两颗钮图标修复 —— toolbar 挂 section 根（body.parentElement），图标替换
 *      必须对它单独跑一次 createIconsIn（修前只跑 wrap 子树 ⇒ 两钮永远空圆）；
 *   ② 标签条 = 常驻展开的横向圆环（位姿变量由 layoutRing 写），计数降为
 *      sr-only（档位读数下沉到底部小点指示器）；
 *   ③ 底部小点指示器 = 内容区底部居中（不压 dock）——host 之后的独立行；
 *   ④ 右上堆叠钮 → 卡叠翻页视图（.mf-stack-view 宿主 + .mf-deck 卡叠）。
 *  退役：‹ › 步进、独立窗钮（批⑤）、堆叠列表（本批改卡叠）。 */
function buildCanvasPage(body) {
  const wrap = document.createElement('div');
  wrap.className = 'mf-canvas-page';
  const strip = document.createElement('div');
  // 零底带类 = design-system.css 单源（透传悬浮批 2026-11-03）：环带离流成
  // 覆盖层（几何零变化：签 top:40 / 高 72 不变），带本体零视觉 + 手势落穿
  // （pointer-events:none，签本体自接事件）—— 滚动正文从签底下穿过。
  strip.className = 'mf-strip ds-chrome-band';
  strip.setAttribute('role', 'tablist');
  strip.setAttribute('aria-label', tt('文档卡片', 'Document cards'));

  const toolbar = document.createElement('div');
  // 零底带类同上（与页头带 / 聊天根双钮带同一族）。
  toolbar.className = 'mf-cv-toolbar ds-chrome-band';
  const close = document.createElement('button');
  close.type = 'button';
  close.className = 'mf-cv-close g2-fab canvas-button';
  close.title = tt('关闭文档', 'Close document');
  close.setAttribute('aria-label', tt('关闭文档', 'Close document'));
  close.innerHTML = '<i data-lucide="x"></i>';
  close.addEventListener('click', () => closeCard());
  const count = document.createElement('span');
  count.className = 'mf-cv-count';
  const trPill = document.createElement('div');
  trPill.className = 'stand-fab-group is-pill action-pill-group mf-cv-tr-pill';
  trPill.setAttribute('role', 'toolbar');
  trPill.setAttribute('aria-label', tt('按项目过滤标签页', 'Filter tabs by project'));

  const filterBtn = document.createElement('button');
  filterBtn.type = 'button';
  filterBtn.className = 'stand-fab-pill-btn mf-cv-filter';
  filterBtn.title = tt('按项目过滤标签页', 'Filter tabs by project');
  filterBtn.setAttribute('aria-label', tt('按项目过滤标签页', 'Filter tabs by project'));
  filterBtn.setAttribute('aria-haspopup', 'listbox');
  filterBtn.setAttribute('aria-expanded', 'false');
  filterBtn.setAttribute('aria-pressed', 'false');
  filterBtn.innerHTML = '<i data-lucide="list-filter"></i><span class="canvas-filter-badge" hidden></span>';
  filterBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    toggleProjectFilterMenu(filterBtn);
  });

  const stack = document.createElement('button');
  stack.type = 'button';
  stack.className = 'stand-fab-pill-btn mf-cv-stack g2-fab canvas-button';
  stack.title = tt('堆叠卡视图', 'Stacked cards');
  stack.setAttribute('aria-label', tt('堆叠卡视图', 'Stacked cards'));
  stack.innerHTML = '<i data-lucide="layers"></i>';
  stack.addEventListener('click', () => { logEvent('canvas-stack-toggle'); toggleDeck(); });
  trPill.append(stack, filterBtn);
  // 文档星标（r2 · 作者令「电脑和手机端星标都要」）：手机端桌面胶囊被隐藏（mobileLayer.css），
  // 星标落在工具条内，与桌面同一写入口 toggleFavoritePath；激活态经 FAV_SYNC_EVENT / 收藏变更重绘。
  const star = document.createElement('button');
  star.type = 'button';
  // Author-approved r2 mobile favorite star: same g2-fab + canvas-button family as mf-cv-stack.
  star.className = 'mf-cv-star canvas-button';
  star.innerHTML = '<i data-lucide="star" class="canvas-fav-ic"></i>';
  const paintStar = () => {
    const tgt = activeFavoriteTarget();
    star.hidden = !tgt;
    if (!tgt) return;
    const on = isFavoritePath(tgt.path);
    star.classList.toggle('is-on', on);
    star.setAttribute('aria-pressed', on ? 'true' : 'false');
    const label = tt(on ? '取消收藏' : '收藏文档', on ? 'Remove from favorites' : 'Favorite document');
    star.title = label;
    star.setAttribute('aria-label', label);
  };
  star.addEventListener('click', () => {
    const tgt = activeFavoriteTarget();
    if (!tgt) return;
    const nowOn = toggleFavoritePath(tgt);
    paintStar();
    star.classList.remove('is-pop');
    void star.offsetWidth;
    if (nowOn) star.classList.add('is-pop');
    window.__showToast?.(tt(nowOn ? '已收藏' : '已取消收藏', nowOn ? 'Added to favorites' : 'Removed from favorites'), 'success');
  });
  window.addEventListener(FAV_SYNC_EVENT, paintStar);
  onFavoritesChange(paintStar);
  toolbar.append(close, count, trPill);
  paintStar();
  window.addEventListener('nebflow-canvas-filter-change', () => renderCanvas());

  const host = document.createElement('div');
  host.className = 'mf-cv-host';
  bindDocSwipe(host);
  bindStripSwipe(strip);
  /* 整字收束的**稳态自校**（方案 C 落地批 2026-11-06）：切签瞬间签的 max-width
     正在 220ms 过渡里，`chipInnerWidth` 直读到的是过渡起点档（比目标窄一档）。
     过渡一落定就再收一次 —— 稳态恒落在整字边界，且**不碰过渡**（本腿只读）。
     代价只有 220ms 内可能早收一个字（旧档那一个字本来也是半透明的边缘字）。 */
  strip.addEventListener('transitionend', (ev) => {
    if (/** @type {TransitionEvent} */ (ev).propertyName === 'max-width') fitRingLabels();
  });
  const dots = document.createElement('div');
  dots.className = 'mf-dots';
  dots.hidden = true;
  dots.setAttribute('role', 'group');
  dots.setAttribute('aria-label', tt('卡片位置', 'Card position'));
  bindDots(dots);
  const empty = document.createElement('div');
  empty.className = 'mf-cv-empty';
  const eIcon = document.createElement('i');
  eIcon.setAttribute('data-lucide', 'layers');
  const eTitle = document.createElement('div');
  eTitle.className = 'mf-cv-empty-title';
  eTitle.textContent = tt('看板暂无文档卡片', 'No document cards yet');
  const eSub = document.createElement('div');
  eSub.className = 'mf-cv-empty-sub';
  eSub.textContent = tt('在聊天里打开文件或文档后会出现在这里', 'Documents opened from chat appear here');
  const eReset = document.createElement('button');
  eReset.type = 'button';
  eReset.className = 'mf-cv-empty-reset canvas-filter-reset-btn';
  eReset.textContent = tt('显示全部标签页', 'Show all tabs');
  eReset.hidden = true;
  eReset.addEventListener('click', () => resetProjectFilter());
  empty.append(eIcon, eTitle, eSub, eReset);
  const stackView = buildDeckView(wrap);
  wrap.append(strip, host, dots, empty);
  body.appendChild(wrap);
  // 悬浮钮统一批：工具条 = 页面悬浮 chrome 带控件 —— 挂 section 根（与页头带同
  // 定位上下文，top:16+safe 落位），mf-canvas-page 只吃环带/文档区/小点/空态。
  body.parentElement?.appendChild(toolbar);
  canvasUI = { strip, toolbar, host, empty, dots, star };
  // 标签栏重做批①：图标替换覆盖到 toolbobar 子树（根因修复 —— 修前只 createIconsIn(wrap)，
  // 而 ✕/堆叠两钮在 toolbar 内、wrap 之外 ⇒ 永远停在 <i data-lucide>）。
  if (typeof lucide !== 'undefined') {
    createIconsIn(wrap);
    createIconsIn(toolbar);
  }
  // 视口变化：环带渐隐/小点位姿均为纯 CSS + 变量，无需重算；补小点计数对账，
  // 并按新可用宽重跑中签整字收束（字体/内衬不变时内联 maxWidth 数值不变，幂等）。
  window.addEventListener('resize', () => { syncDots(); fitRingLabels(); });
  // 字体后到（网络字体 / 首帧 fallback 度量不同）⇒ 重跑一次收束，避免按 fallback
  // 字体算出的截断点。document.fonts 缺失（老 WebView）则跳过，无副作用。
  document.fonts?.ready?.then(() => { fitRingLabels(); }).catch(() => {});
  void stackView;
}

// ══ 顶部环签横滑切签（ui-final-four ②；作者令 2026-11-04 13:04 逐字
// 「把canvas顶部的标签 支持左右滑的手势现在也没了」）══════════════════════
// 史检（本腿第一步，结论先行）：签条**从未**有过切签手势 —— 全史（git log -60
// 逐版 navController.js）对 `.mf-strip` / `.mf-strip-chip` 的 pointer 绑定命中数
// 恒为 0（chip 只绑 click）；切卡横滑一直是**内容区**那条腿（bindDocSwipe，
// dc7c965bb 引入，至今在场）。作者读到的「没了」= 签条横拖**响应面退化**：
// 9a992ea68（2026-11-02 08:39 标签栏重做）把签条从 in-flow `overflow-x:auto`
// 签行（横拖 = 原生横滚）改成离流覆盖带（overflow:visible + 带 pointer-events:
// none + 签 touch-action:manipulation）⇒ 横拖在签上零响应、零位移、零切签。
// 故本腿 = **加法**：只给签本体加横滑切签（内容是环式的既有语义一字不动 ——
// tests/mobile-canvas-sheet.spec.mjs T3 钉死）。判据三条：
//   ① 横滑真的切签（setActiveTab → syncCanvasPage；非「整段禁切」凑绿）；
//   ② 端点**非环式**：首/尾越界一律阻尼回弹，active 不变、不越界、不闪白；
//   ③ 纵拖一律不认领（axis=y 时不 setPointerCapture、不 preventDefault，原生
//      滚动路径保持）；横滑判定 = 双条件（|dx| ≥ 1.2×|dy| ∧ |dx| ≥ 8px），
//      轴锁后单次成立不来回翻转。
const STRIP_SWITCH_PX = 48;     // 提交阈（与内容区 SWIPE_SWITCH_PX 同参）
const STRIP_BOUNCE_K = 0.35;    // 端点越界段阻尼（跟手 0.35 折 = 回弹手感）

/** 签条横滑切签（非环式端点；只认签上的指针序列）。
 *  跟手位移 = 签组统一变量 `--sdx`（chip 的 transform 链里加一项，布局零改、
 *  环位姿 --rdx 照旧各算各的）；松手先摘 `.is-swiping`（恢复 CSS 过渡）再写 0
 *  ⇒ 真回弹（不靠 JS 补间）。探针 `window.__nfStripSwipe` = 只读判据面。
 *  @param {HTMLElement} strip */
function bindStripSwipe(strip) {
  /** @type {{id: number, x0: number, y0: number, axis: 'x'|'y'|null, captured: boolean}|null} */
  let g = null;
  /** 横滑后必须吞掉的那一次 click（否则松手瞬间 chip 的 click 腿会把刚切好的
   *  签再切一次 / 展开中签全名）。 */
  let swallowClick = false;
  const probe = { axis: /** @type {string|null} */ (null), claims: 0, switches: 0, bounces: 0, lastDx: 0, lastOffset: 0 };
  (/** @type {any} */ (window)).__nfStripSwipe = probe;
  const writeOffset = (px) => {
    strip.style.setProperty('--sdx', `${px.toFixed(1)}px`);
    probe.lastOffset = +px.toFixed(1);
  };
  const ringState = () => {
    const docs = docTabs();
    const i = docs.findIndex((d) => d.id === activeDocId());
    return { i, n: docs.length, atStart: i <= 0, atEnd: i < 0 || i >= docs.length - 1 };
  };
  /** 端点越界段阻尼（首签右滑 / 尾签左滑 —— 非环式，不许环绕）。 */
  const rubberBand = (dx, s) => ((s.atEnd && dx < 0) || (s.atStart && dx > 0) ? dx * STRIP_BOUNCE_K : dx);
  const drop = () => { g = null; strip.classList.remove('is-swiping'); };

  const lockStripAxis = (dx, dy, pointerId) => {
    if (!g || g.axis) return g?.axis || null;
    const axis = resolveHorizontalPriorityAxis(dx, dy);
    if (!axis) return null;
    g.axis = axis;
    probe.axis = axis;
    if (axis === 'x') {
      if (pointerId !== null && pointerId !== undefined && !g.captured) {
        g.captured = true;
        try { strip.setPointerCapture(pointerId); } catch { /* 合成事件无 capture */ }
      }
      swallowClick = true;
      strip.classList.add('is-swiping');
      probe.claims += 1;
    }
    return axis;
  };

  strip.addEventListener('pointerdown', (e) => {
    if (e.pointerType === 'mouse' && e.button !== 0) return;
    const target = e.target instanceof Element ? e.target : null;
    if (!target) return;
    // 仲裁①原样保留（内容手势面起手永不接管；签条不压在内容面上，本闸是
    // 「内容优先」硬口径的延续，防未来叠加层/标记面把内容手势漏进切签腿）。
    if (target.closest(CONTENT_GESTURE_SELECTOR)) return;
    if (docTabs().length < 2) return;     // 单签 / 空态：切签无对象
    if (g) return;
    swallowClick = false;
    probe.axis = null;
    g = { id: e.pointerId, x0: e.clientX, y0: e.clientY, axis: null, captured: false };
  });

  strip.addEventListener('touchmove', (e) => {
    if (!g) return;
    if (e.touches && e.touches.length > 1) { drop(); writeOffset(0); return; }
    if (g.axis === 'y') return;
    const t = e.changedTouches && e.changedTouches[0];
    if (!t) return;
    if (!g.axis) {
      const axis = lockStripAxis(t.clientX - g.x0, t.clientY - g.y0, null);
      if (axis !== 'x') return;
    }
    if (g.axis === 'x' && e.cancelable) e.preventDefault();
  }, { passive: false });

  strip.addEventListener('pointermove', (e) => {
    if (!g || e.pointerId !== g.id) return;
    // 双指 = pinch（调尺寸/缩放）：解除已武装的签条手势，让位内容操作。
    if (e.isPrimary === false) { drop(); writeOffset(0); return; }
    const dx = e.clientX - g.x0;
    const dy = e.clientY - g.y0;
    if (!g.axis) {
      const axis = lockStripAxis(dx, dy, e.pointerId);
      if (!axis || axis === 'y') return;
    }
    if (g.axis !== 'x') return;
    if (!g.captured) {
      g.captured = true;
      try { strip.setPointerCapture(e.pointerId); } catch { /* 合成事件无 capture */ }
    }
    e.preventDefault();
    probe.lastDx = dx;
    writeOffset(rubberBand(dx, ringState()));
  });

  const finish = (e) => {
    if (!g || e.pointerId !== g.id) return;
    const { axis } = g;
    g = null;
    strip.classList.remove('is-swiping');
    if (axis !== 'x') return;                 // 纵拖 / 死区：零接管、零归位写入
    const dx = probe.lastDx;
    const s = ringState();
    const dir = dx < 0 ? 1 : -1;              // 左滑 = 下一张签，右滑 = 上一张签
    const nextIdx = s.i + dir;
    const canSwitch = e.type !== 'pointercancel'
      && Math.abs(dx) >= STRIP_SWITCH_PX && s.n > 1 && s.i >= 0
      && nextIdx >= 0 && nextIdx < s.n;       // 端点非环式：越界一律回弹
    // 弹簧归位：先摘 `.is-swiping`（恢复 CSS transform 过渡）并强制一次样式刷新，
    // 再写 0 —— 同一帧「摘类 + 改值」在 WebKit 按无过渡直跳（实测），刷新后写值
    // 才是真回弹；换签腿同样归零（新环位姿接管位移，不叠双重偏移）。
    void strip.offsetWidth;
    writeOffset(0);
    // 吞 click 的旗有看门狗：pointercancel 路径不会到来 click，若旗滞留会吞掉
    // 下一次真实的键盘/辅助点击（指针路径的 pointerdown 已重置，这里再兜一层）。
    if (swallowClick) setTimeout(() => { swallowClick = false; }, 400);
    if (canSwitch) {
      probe.switches += 1;
      logEvent('card-switch', { via: 'strip-swipe', dir });
      switchToIndex(nextIdx);
    } else {
      probe.bounces += 1;
      logEvent('strip-swipe-bounce', {
        dir, edge: s.atStart ? 'start' : (s.atEnd ? 'end' : 'none'), dx: Math.round(dx),
      });
    }
  };
  strip.addEventListener('pointerup', finish);
  strip.addEventListener('pointercancel', finish);

  // 横滑吞 click（捕获阶段先于 chip 自身的 click 腿）。
  strip.addEventListener('click', (e) => {
    if (!swallowClick) return;
    swallowClick = false;
    e.stopPropagation();
    e.preventDefault();
  }, true);
}

// ══ 手势仲裁优先序（高 → 低）—— 作者报障 2026-12-06 09:17 逐字
//    「手机端canvas这种多选文字的左右拖动 目前会和 canvas标签页的左右滑动冲突」
//    （390×844 截图：正文长按选中一段文字、拖左右手柄时画布在切标签）═════
// 本块 = 手机 canvas 内容区**唯一**裁决口径；编号与判据同号，机械断言 =
// tests/canvas-gesture-arbitration.spec.mjs（G1/A1、G3/A2、G2+N1/A3、G4/A4）。
//   A1 文字选区拖动 / 长按选择（最高）—— 判据任一成立即本次手势归选区：
//      (a) 起手点落在非空选区的行盒内（外扩档 = 手柄抓取容差）；
//      (b) 本指针序列按住期间进入了选择态（selectionchange 生成非空选区 =
//          真机「长按选词 → 同一根手指继续拖」的时序）。
//      (c) **精确指针**（鼠标/触控板）在文字块（段落/标题/列表/表单元格）上起手：
//          该输入范式下正文上的横拖恒为拖选（触摸不吃这一条，触摸横拖过正文仍
//          归 A3 —— 真机横滑切卡的主路径）。
//      ⇒ 零 claim：不抢 pointer capture、不写 pane 跟手位移、不切卡、不抢滚动。
//   A2 块内横向滚动 —— 起手点落在可横滚容器内且该方向尚有行程 ⇒ 滚它，不切卡
//      （行程用尽则回落 A3：容器不永久吃掉切卡，阈值以外的位移照样能换签）。
//   A3 标签左右滑动 —— 仅当起手点不属于 A1/A2 且位移过既有阈值（轴锁
//      SWIPE_AXIS_PX = 8 / 提交 SWIPE_SWITCH_PX = 48，两档一字未改：本批不靠
//      「加大阈值」凑绿）才切卡。
//   A4 纵向拖动 —— 恒归页面/内容原生滚动，从不切卡（轴锁 y 支路原样）。
// 修前根因（读数见任务报告）：pointerdown 即 host.setPointerCapture() —— 指针流
// 在起手第一步就被切卡手势整个收走，选区拖动与切卡到轴锁时已无区别；文本层
// 为此在 viewers/pdf.js:60 单独挂了 [data-nf-content-gesture] 逃生口（旁证同一
// 缺陷）。本批把 capture **推迟到 A1/A2 都排除且轴锁成 x 之后**，并在轴锁前
// 跑 A1/A2 判定。

/** A1(a) 手柄抓取容差：选区行盒外扩档（真机手柄落在行盒下缘 ~20px、左右 ~10px）。 */
const SEL_HIT_PAD_X = 14;
const SEL_HIT_PAD_Y = 28;

/** 当前非空选区（真机长按选词后 getSelection() 即非空未折叠）。 */
function liveTextSelection() {
  if (typeof window.getSelection !== 'function') return null;
  const sel = window.getSelection();
  if (!sel || sel.isCollapsed || !sel.rangeCount) return null;
  return sel;
}

/** A1(c)：**精确指针**（鼠标/触控板）在正文文字面上起手 ⇒ 横拖即为拖选，切卡不武装。
 *  只对 pointerType = 'mouse' 生效：触摸横拖过正文仍归 A3（真机横滑切卡的主路径，
 *  作者报障面），触摸的选区路径是 A1(a)/(b)，二者互不侵占。
 *  命中判档 = 起手目标落在段落/标题/列表/表单元格这类**文字块**上（空白块/画布/图片
 *  不匹配 ⇒ 鼠标横滑照旧切卡，见 N1/G2 负对照）。 */
const TEXT_FACE_SELECTOR = 'p, li, td, th, h1, h2, h3, h4, h5, h6, blockquote, dd, dt';

/** A1(c) 判据：精确指针是否落在文字块上。 */
function textFaceAt(target, pointerType) {
  if (pointerType !== 'mouse') return false;   // 触摸不吃这一条
  return !!(target instanceof Element && target.closest(TEXT_FACE_SELECTOR));
}

/** A1(a)：点是否落在非空选区的某一行盒内（含手柄容差）。 */
function selectionHitAt(sel, x, y) {
  try {
    for (const r of sel.getRangeAt(0).getClientRects()) {
      if (!r.width && !r.height) continue;
      if (x >= r.left - SEL_HIT_PAD_X && x <= r.right + SEL_HIT_PAD_X
        && y >= r.top - SEL_HIT_PAD_Y && y <= r.bottom + SEL_HIT_PAD_Y) return true;
    }
  } catch { /* 选区起点已失效（DOM 被换掉）：按未命中处理 */ }
  return false;
}

/** A2：起手点的最近可横滚祖先 —— 该方向尚有行程、且原生横滑未被 touch-action
 *  禁掉时返回该容器，否则 null（回落 A3）。dir < 0 = 手指左移（内容右移）。
 *  `touchAction` 判档按 Chromium 的实际口径：命中目标到最近滚动盒之间的交集，
 *  故只认「容器自己允许 pan-x / auto / manipulation」这一条（pan-y / none 的容器
 *  原生也横不动，让位只会变成哑手势）。 */
function horizontalScrollOwner(target, dir, stopEl) {
  let el = target instanceof Element ? target : null;
  for (; el && el !== stopEl; el = el.parentElement) {
    const style = getComputedStyle(el);
    const ox = style.overflowX;
    if (ox !== 'auto' && ox !== 'scroll') continue;
    const max = el.scrollWidth - el.clientWidth;
    if (max <= 1) continue;
    const ta = style.touchAction || '';
    if (!(ta === 'auto' || ta.includes('pan-x') || ta.includes('manipulation'))) return null;
    return (dir < 0 ? el.scrollLeft < max - 1 : el.scrollLeft > 1) ? el : null;
  }
  return null;
}

/** 文档区横滑切卡（轴锁 8px / 阈 48px；环式；纵滚零劫持 —— 卡头手势同参数）。
 *  Canvas 改造批③（2026-10-31 作者令「标签页手机端左右滑动，两边露圆环相邻
 *  页 = 桌面上下滚动的横屏变体」）：横拖跟手位移 + 拖向侧露圆环（邻卡环露
 *  指示，进深随拖距 0→1）+ 松手判定（过阈换卡滑出 / 不过阈弹簧回位）。
 *  圆环 = 玻璃描边半露圆（CSS .mf-swipe-ring），只在横轴锁后出现，松手即退。
 *  手势仲裁批（2026-11-01 作者令②「内容操作优先、误切率趋零」）三闸：
 *   ① 内容手势面（CONTENT_GESTURE_SELECTOR）起手 = 内容操作，不接管、不抢
 *     capture（图片拖动/双指调尺寸、图谱/流程图平移全链原生）；
 *   ② 双指 = pinch：第二指落地即解除已武装的切卡手势（调尺寸永不误切卡）；
 *   ③ 边缘返回认领期（swipeSuppressed）整体让路。
 *  选区仲裁批（2026-12-06 作者报障 A1–A4）在上面三闸之前先跑：选区拖动 /
 *  块内横滚 / 纵向滚动一律不被切卡收编，详见本函数上方的优先序块。 */
function bindDocSwipe(host) {
  /** @type {{id: number, x0: number, y0: number, dx: number, dy: number, axis: string|null,
   *          target: Element|null, selGen: number}|null} */
  let g = null;
  /** @type {HTMLElement|null} 当前收编 pane（跟手位移对象；换卡由 adoptActiveDoc 归位）。 */
  let paneEl = null;
  /** @type {HTMLElement|null} */
  let ringL = null;
  /** @type {HTMLElement|null} */
  let ringR = null;
  const ensureChrome = () => {
    if (!ringL) {
      ringL = document.createElement('div');
      ringL.className = 'mf-swipe-ring left';
      ringL.setAttribute('aria-hidden', 'true');
      ringR = document.createElement('div');
      ringR.className = 'mf-swipe-ring right';
      ringR.setAttribute('aria-hidden', 'true');
      host.append(ringL, ringR);
    }
  };
  const setRing = (side, k) => {
    const el = side < 0 ? ringL : ringR;
    if (!el) return;
    const v = Math.max(0, Math.min(1, k));
    el.style.opacity = v <= 0 ? '' : String(0.25 + 0.75 * v);
    el.style.transform = `translateY(-50%) scale(${0.72 + 0.28 * v})`;
  };
  const clearRings = () => {
    if (ringL) { ringL.style.opacity = ''; ringL.style.transform = ''; }
    if (ringR) { ringR.style.opacity = ''; ringR.style.transform = ''; }
  };
  /** 解除武装时把跟手位移一并清掉（仲裁②③让位路径 —— pane 不能带着
   *  translate3d 滞留，否则下一拍渲染就是叠影卡）。 */
  const dropSwipePane = () => {
    if (paneEl) { paneEl.style.transition = ''; paneEl.style.transform = ''; paneEl.style.opacity = ''; }
    paneEl = null;
  };
  /** A1(b) 判据源：selectionchange 生成非空选区 = 选择态成立（计数只增不减）。
   *  只记「非空」——塌陷/清空不算进入选择态，否则清完选区后的下一次横滑会被
   *  误判成选区拖动。 */
  let selGeneration = 0;
  const onSelectionChange = () => { if (liveTextSelection()) selGeneration += 1; };
  document.addEventListener('selectionchange', onSelectionChange);
  unsubs.push(() => document.removeEventListener('selectionchange', onSelectionChange));
  /** 只读判据面（与 __nfStripSwipe 同档，供断言/取证读）：axis 记录本次序列
   *  落在哪条仲裁支路（'x'/'y' = 切卡/纵滚，'selection'/'scroll' = 让路）。 */
  const probe = {
    axis: /** @type {string|null} */ (null),
    claims: 0,
    switches: 0,
    bounces: 0,
    selBails: 0,
    scrollBails: 0,
    /** capture 认领点（本批契约：只允许 'axis-lock'；'pointerdown' = 修前缺陷）。 */
    captureAt: /** @type {string|null} */ (null),
  };
  (/** @type {any} */ (window)).__nfDocSwipe = probe;
  /** A1/A2 让路：本次手势交还选区拖动 / 块内横滚 —— 零 claim、零跟手位移。 */
  const bail = (/** @type {'selection'|'scroll'} */ why) => {
    if (why === 'selection') probe.selBails += 1;
    else probe.scrollBails += 1;
    probe.axis = why;
    g = null;
    dropSwipePane();
    clearRings();
  };
  const lockDocAxis = (dx, dy, pointerId) => {
    if (!g || g.axis) return g?.axis || null;
    const axis = resolveHorizontalPriorityAxis(dx, dy);
    if (!axis) return null;
    // ── A1(b)：按住期间进入选择态（长按选词 → 同指继续拖）⇒ 归选区；并复检
    // 起手点是否已落进（按住期间才生成/扩张的）选区行盒。
    const selNow = liveTextSelection();
    if (selNow && (selGeneration !== g.selGen || selectionHitAt(selNow, g.x0, g.y0))) {
      bail('selection');
      return null;
    }
    const horizontal = axis === 'x';
    // ── A2：块内横向滚动优先（容器在该方向尚有行程 ⇒ 滚它）。
    if (horizontal && horizontalScrollOwner(g.target, dx, host)) {
      bail('scroll');
      return null;
    }
    // ── A3/A4：轴锁。横轴此刻才抢 capture（唯一认领点）；纵轴零接管。
    g.axis = axis;
    probe.axis = axis;
    if (axis === 'x') {
      ensureChrome();
      if (pointerId !== null && pointerId !== undefined && !g.captured) {
        g.captured = true;
        try { host.setPointerCapture(pointerId); } catch (_) { /* 合成事件无 capture */ }
        probe.captureAt = 'axis-lock';
      }
      probe.claims += 1;
    }
    return axis;
  };
  host.addEventListener('pointerdown', (e) => {
    if (e.pointerType === 'mouse' && e.button !== 0) return;
    const target = /** @type {Element} */ (e.target);
    if (isMobileEdgeSwipeActive()) return;
    // 仲裁②前置：已武装 + 新触点 = 双指（调尺寸）——解除切卡手势，让位 pinch。
    if (g && e.pointerId !== g.id) { g = null; dropSwipePane(); clearRings(); return; }
    if (target.closest('button, input, textarea, select, a')) return;
    // 仲裁①：内容手势面起手 = 内容操作（拖图/调尺寸/拖图谱），切卡零接管、
    // 零 capture —— viewport/画布自己的 pointer 管线全链保活。
    if (target.closest(CONTENT_GESTURE_SELECTOR)) return;
    // ── A1(a)：起手点落在既有非空选区内（拖正文/拖选区手柄的起手）⇒ 不武装，
    // 后续 pointermove 完全不经过切卡判定（零位移、零圆环、零切卡）。
    const selDown = liveTextSelection();
    if (selDown && selectionHitAt(selDown, e.clientX, e.clientY)) { bail('selection'); return; }
    // ── A1(c)：精确指针（鼠标/触控板）在文字块上起手 ⇒ 本次横拖是拖选（A1 同档）。
    if (textFaceAt(target, e.pointerType)) { bail('selection'); return; }
    g = {
      id: e.pointerId, x0: e.clientX, y0: e.clientY, dx: 0, dy: 0, axis: null,
      target, selGen: selGeneration, captured: false,
    };
    paneEl = /** @type {HTMLElement|null} */ (host.querySelector(':scope > .canvas-tab-pane'));
    // ⚠️ capture **不在这里抢**（修前缺陷 = 作者报障的根因）：A1/A2 判定完、
    // 轴锁成 x 才收编指针流。修前 pointerdown 即 setPointerCapture ⇒ 正文/PDF
    // 文本层的原生拖选被 host 整个抢走（viewers/pdf.js:60 的
    // [data-nf-content-gesture] 逃生口正是为绕开这一步而存在的旁证）。
  });
  host.addEventListener('touchmove', (e) => {
    if (!g) return;
    if (e.touches && e.touches.length > 1) { g = null; dropSwipePane(); clearRings(); return; }
    if (isMobileEdgeSwipeActive()) { g = null; dropSwipePane(); clearRings(); return; }
    if (g.axis === 'y') return;
    const t = e.changedTouches && e.changedTouches[0];
    if (!t) return;
    if (!g.axis) {
      const axis = lockDocAxis(t.clientX - g.x0, t.clientY - g.y0, null);
      if (axis !== 'x') return;
    }
    if (g.axis === 'x' && e.cancelable) e.preventDefault();
  }, { passive: false });
  host.addEventListener('pointermove', (e) => {
    if (!g || e.pointerId !== g.id) return;
    // 仲裁②：第二触点落地 = pinch（调尺寸）—— 已武装的切卡手势立即解除。
    if (e.isPrimary === false) { g = null; dropSwipePane(); clearRings(); return; }
    // 仲裁③：边缘返回认领期，切卡手势整体让路。
    if (isMobileEdgeSwipeActive()) { g = null; dropSwipePane(); clearRings(); return; }
    g.dx = e.clientX - g.x0;
    g.dy = e.clientY - g.y0;
    if (!g.axis) {
      const axis = lockDocAxis(g.dx, g.dy, e.pointerId);
      if (!axis || axis === 'y') return;
    }
    if (g.axis === 'x') {
      if (!g.captured) {
        g.captured = true;
        try { host.setPointerCapture(e.pointerId); } catch (_) { /* 合成事件无 capture */ }
        probe.captureAt = 'axis-lock';
      }
      const docs = docTabs();
      if (paneEl && docs.length > 1) {
        paneEl.style.transition = 'none';
        paneEl.style.transform = `translate3d(${g.dx}px,0,0)`;
      }
      setRing(-1, docs.length > 1 && g.dx > 0 ? g.dx / SWIPE_SWITCH_PX : 0);
      setRing(1, docs.length > 1 && g.dx < 0 ? -g.dx / SWIPE_SWITCH_PX : 0);
    }
  });
  const finish = (e) => {
    if (!g || e.pointerId !== g.id) return;
    const { dx, axis } = g;
    g = null;
    if (axis !== 'x') { paneEl = null; return; }
    const docs = docTabs();
    const hit = e.type !== 'pointercancel' && Math.abs(dx) > SWIPE_SWITCH_PX && docs.length > 1 && !!activeDocId();
    if (hit) {
      // 过阈：即刻换卡（adoptActiveDoc 归位旧 pane、纳新 pane——松手即切是
      // 既有契约，spec T3 同步断言；跟手位移已发生在拖动段）。
      probe.switches += 1;
      logEvent('card-switch', { via: 'page-swipe', dir: dx < 0 ? 1 : -1 });
      switchDocCard(dx < 0 ? 1 : -1);
      if (paneEl) { paneEl.style.transition = ''; paneEl.style.transform = ''; paneEl.style.opacity = ''; paneEl = null; }
      clearRings();
    } else {
      // 不过阈：弹簧回位（220ms 后清内联，避免遗留过渡影响后续纵滚）。
      probe.bounces += 1;
      if (paneEl) {
        paneEl.style.transition = 'transform 220ms cubic-bezier(0.16, 1, 0.3, 1)';
        paneEl.style.transform = 'translate3d(0,0,0)';
        const el = paneEl;
        paneEl = null;
        setTimeout(() => { el.style.transition = ''; el.style.transform = ''; }, 240);
      } else paneEl = null;
      clearRings();
    }
  };
  host.addEventListener('pointerup', finish);
  host.addEventListener('pointercancel', finish);
}

// ══════════════════════════════════════════════════════════════════════
// 边缘返回手势已统一收编至 js/mobileEdgeSwipeBack.js（唯一真源）。

/** 关闭当前文档（工具条 X）：关单卡；关后落相邻文档卡，无文档卡则保持空态。 */
export function closeCard() {
  const id = activeDocId();
  if (!id) return;
  const docs = docTabs();
  const idx = docs.findIndex((d) => d.id === id);
  logEvent('card-close', { tab: id, via: 'canvas-page' });
  closeTab(id);
  const rest = docTabs().filter((d) => d.id !== id);
  if (rest.length) {
    const next = rest[Math.min(Math.max(idx, 0), rest.length - 1)];
    if (next && next.id !== activeDocId()) setActiveTab(next.id);
  }
  syncCanvasPage();
}

/** 回默认首页（'messages'）；canvas 页离开 = 面归还、文档保留。 */
export function goHome() {
  if (messagesSavedSession === 'conversation') closePageFace('conversation');
  messagesSavedSession = null;
  while (stack.length > 1) closePageFace(stack.pop());
  if (stack[0] !== 'messages') {
    closePageFace(stack[0]);
    stack[0] = 'messages';
  }
  renderPages();
  emitNav('home');
}

// ── 页面栈（home + details）─────────────────────────────────────────

export function navState() {
  return {
    stack: [...stack],
    top: stack[stack.length - 1],
    home: stack[0],
    cardsLive: false, // dock 批：bottom sheet 退役；字段保留兼容旧探针读者
  };
}

function emitNav(action) {
  document.dispatchEvent(new CustomEvent('nf:mobile-nav', { detail: { ...navState(), action } }));
}

function renderPages() {
  const top = stack[stack.length - 1];
  for (const [id, section] of sections) {
    const live = top === id;
    section.classList.toggle('live', live);
    // 大标题退役（ui-unify-panels B 批 2026-11-17）：原进场两件事（页名节点
    // 聚焦 + refreshRoll 进度对账）随节点退役；页名播报由 section aria-label 承担。
  }
  document.body.classList.toggle('mf-page-open', top !== 'chat');
  syncDockActive();
  // 徽标可能晚于 buildDock 建出（封存态剖面好友面不初始化）——翻页时重查补绑。
  syncDockBadges();
  syncOverlayFaces();
  syncSettingsSubFaces(stack);
  syncSocialFaces((id) => stack.includes(id));
  if (top === 'canvas') syncCanvasPage();
}

/** dock 根页「<」/详情页「<」统一出栈腿：详情 pop 一层；非首页回消息首页。 */
function backOut() {
  if (stack.length > 1) popPage();
  else if (stack[0] !== 'messages') goHome();
}

// 大标题内容宽重测监听（locale-changed/resize → measureTitleStill）随页名节点
// 退役（ui-unify-panels B 批 2026-11-17）：无标题 ⇒ 无静止档内容宽可重测。

/** 页面面关闭（出栈/换根时归位桌面开/关态）。 */
function closePageFace(pageId) {
  switch (pageId) {
    case 'settings':
      try { if (isSettingsPanelActive()) closeSettingsPanel(); } catch { /* 模块态异常不阻断 */ }
      break;
    case 'usage':
      modUsage().then((m) => m.closeUsageDashboard()).catch(() => { /* 未载即未开 */ });
      break;
    case 'search':
      // 搜索页出栈批（2026-11-26 22:0x，作者报障「历史记录搜索整片空白，隐约几行
      // 占位轮廓」的机制修复）：原实现只摘 `#search-overlay.on`，**在途检索不停**
      // —— 检索之后继续把结果写进已回位到 `#search-overlay`（display:none）子树里的
      // `#search-results`，实测该容器 390×629 → **0×0**、行 0×0，而 status 仍报
      // 「主会话 · 5 条结果」＝作者看到的「行渲染了但没有内容/高度为 0」。
      // 修法 = 与设置页同档：出栈走完整关闭（abort + 清态 + popLayer），隐藏子树里
      // 不再有人绘制。桌面零命中（本分支只在手机层页面栈里跑）。
      lazy('chatSearch', () => import('../chatSearch.js'))
        .then((m) => m.closeSearchModal())
        .catch(() => { document.getElementById('search-overlay')?.classList.remove('on'); });
      break;
    case 'reminder':
      document.querySelector('#reminder-panel')?.classList.remove('open');
      break;
    // ⛔ 【退役】todo-unify-entry-collapse 2026-11-04：'todo' 页整面退役（PAGES
    // 同批注记）；原文留档，零物理删除：
    // case 'todo':
    //   document.querySelector('#todo-page')?.classList.remove('open');
    //   break;
    case 'background':
      document.querySelector('#bg-dropdown')?.classList.add('hidden');
      break;
    case 'profile':
      import('../memory.js').then((m) => m.closeMemoryModal?.()).catch(() => { /* 未载即未开 */ });
      break;
    case 'tasks':   // Apple todo face pages keep no overlay: nothing to close
    case 'todo-apple-list':
    case 'todo-apple-item':
      break;
    case 'messages':
      resetRootSubView('messages');
      break;
    case 'workbench':
      resetRootSubView('workbench');
      break;
    case 'canvas':
      // 双页叠开修复批①（2026-10-31）：离页即归还活动文档 pane（头注既有契约
      // 「canvas 页离开 = 面归还、文档保留」的兑现——修前默认 no-op，pane 滞留
      // 隐藏页体直到下次换卡才归还，滞留窗内的树变即触发双页叠开）。
      resetRootSubView('canvas');
      releaseAdoptedDoc();
      break;
    case 'conversation':
      // 会话页头同构批（件二+件三，2026-11-02）：会话页的左上返回钮必须**真关窗**
      // —— 旧 `default` 是 no-op，靠随后「桌面关窗 ⇒ watchChatModal 对账」
      // 巧合兜底；现在窗体头（×）与窗头行在手机层已退场（身份头接管），返回钮
      // 成为唯一出页入口 ⇒ 在这里显式走 `messages.closeChat()`（唯一关窗实现：
      // 摘 overlay ⇒ watchChatModal 的 childList 腿照旧弃收编节点 + 弹页）。
      // 动态 import：`messages.js` 静态引 `navController.js`（pushPage/logEvent），
      // 静态反向边会成环 —— 本腿只在运行期、页面已建出时执行，模块必已求值。
      import('../messages.js')
        .then((m) => m.closeChat?.())
        .catch(() => { /* 模块态异常不阻断出页 */ });
      break;
    default:
      break; // messages/contacts/canvas/panels：面态无需翻转
  }
}

/** 活动文档 pane 归还画板内容区（单点：离页/层拆除共用；幂等）。 */
function releaseAdoptedDoc() {
  if (!canvasDocAnchor) return;
  const a = canvasDocAnchor;
  canvasDocAnchor = null;
  if (a.pane.isConnected && a.parent && a.parent.isConnected) {
    try { a.parent.insertBefore(a.pane, a.next); } catch { releaseDocPane(a.pane, document.getElementById('canvas-content')); }
  }
}

/**
 * 通用 push（详情页/壳/深链留缝点）：dock 根 id 走 dockTo；'chat' = 中键
 * home；目标已在栈中先摘除再压顶（摘除位移的 overlay 面同步关闭）。
 * @param {string} pageId
 */
export function pushPage(pageId) {
  if (pageId === 'chat') return openMobileChat();
  if (!PAGE_BY_ID.has(pageId)) return;
  if (PAGE_BY_ID.get(pageId).dock) return dockTo(pageId);
  ensureContainer();
  const displaced = [];
  stack = stack.filter((p) => (p === pageId ? (displaced.push(p), false) : true));
  for (const d of displaced) closePageFace(d);
  stack.push(pageId);
  logEvent('nav-push', { page: pageId, depth: stack.length });
  void ensurePanelContent(pageId);
  renderPages();
  emitNav('push');
}

function clearFocusedBotUnreadIfActive() {
  const sid = state.activeSessionId;
  if (sid && isBotOrTempSessionId(sid) && isBotSessionFocused(sid)) {
    clearBotUnread(sid);
  }
}

/** pop 一层（返回钮契约）。 */
export function popPage() {
  if (stack.length <= 1) return;
  const pageId = stack.pop();
  logEvent('nav-pop', { page: pageId });
  closePageFace(pageId);
  renderPages();
  clearFocusedBotUnreadIfActive();
  emitNav('pop');
}

/** pop 到 home（当前 dock 根；详情全清）。 */
export function popToRoot() {
  if (stack.length <= 1) return;
  while (stack.length > 1) closePageFace(stack.pop());
  renderPages();
  clearFocusedBotUnreadIfActive();
  emitNav('pop-to-root');
}

/** pop 到指定页（注入式返回钮用：被弹页可能不在栈顶）。 */
export function popToPage(pageId) {
  const i = stack.lastIndexOf(pageId);
  if (i === -1) return;
  while (stack.length - 1 > i) closePageFace(stack.pop());
  renderPages();
  clearFocusedBotUnreadIfActive();
  emitNav('pop');
}

function blurChatInputIfFocused() {
  const active = document.activeElement;
  if (!(active instanceof HTMLElement)) return;
  if (active.closest('#main, .mobile-page[data-page="conversation"]')) {
    active.blur();
  }
}

/**
 * 切入会话聊天视图（#main）：从消息列表/联系人点击会话或新建临时会话时压入 'chat'。
 */
function openMobileChat() {
  ensureContainer();
  if (messagesSavedSession) {
    if (messagesSavedSession === 'conversation') closePageFace('conversation');
    messagesSavedSession = null;
  }
  if (state.activeSessionId) clearBotUnread(state.activeSessionId);
  if (stack[stack.length - 1] === 'chat') {
    if (pendingCanvasQuotes.length) {
      consumePendingCanvasQuotes();
      blurChatInputIfFocused();
    }
    emitNav('push-noop');
    return;
  }
  const displaced = [];
  stack = stack.filter((p) => (p === 'chat' ? (displaced.push(p), false) : true));
  for (const d of displaced) closePageFace(d);
  stack.push('chat');
  logEvent('nav-push', { page: 'chat', depth: stack.length });
  renderPages();
  consumePendingCanvasQuotes();
  blurChatInputIfFocused();
  emitNav('push');
}

/**
 * 退出 dock 根页内部的非栈子界面（如消息归档视图、看板卡叠视图、工作台收藏浮层），
 * 返回是否实际发生过状态重置（用于区分「退出子页回根」与真正的 dock-noop）。
 * @param {string} pageId
 * @returns {boolean}
 */
function resetRootSubView(pageId) {
  let changed = false;
  if (pageId === 'messages') {
    if (
      document.querySelector('#mobile-pages .mobile-page[data-page="messages"].is-archive-view')
      || document.getElementById('panel-messages')?.classList.contains('is-archive-view')
    ) {
      emit(window, EVENTS.BOT_ARCHIVE_VIEW_OPEN, { open: false });
      changed = true;
    }
  } else if (pageId === 'canvas') {
    if (stackOpen) {
      toggleDeck(false);
      changed = true;
    }
  } else if (pageId === 'workbench') {
    if (favoritesPageEl()) {
      closeFavoritesPage();
      changed = true;
    }
  }
  return changed;
}

/**
 * 底 dock 切换根页：切离「消息」Tab 时保活其当前会话（'chat' / 'conversation'），
 * 切回「消息」时直恢复该会话；其余详情页出栈关闭。
 * 同 Tab 再点时，若当前位于子页/归档态/卡叠态，则退出并回到该 Tab 默认顶层界面。
 * @param {string} pageId dock 根 id
 */
export function dockTo(pageId) {
  if (pageId === 'chat') return openMobileChat();
  if (!PAGE_BY_ID.get(pageId)?.dock) return;
  ensureContainer();
  if (stack[0] === pageId && stack.length === 1) {
    if (!resetRootSubView(pageId)) {
      emitNav('dock-noop');
      return;
    }
    if (pageId === 'messages') {
      messagesSavedSession = null;
      blurChatInputIfFocused();
    }
    void ensurePanelContent(pageId);
    renderPages();
    emitNav('dock');
    return;
  }
  if (stack[0] !== pageId) {
    const wasInConversation = stack.includes('chat') || stack.includes('conversation');
    if (stack[0] === 'messages' && (stack[1] === 'chat' || stack[1] === 'conversation')) {
      while (stack.length > 2) closePageFace(stack.pop());
      messagesSavedSession = /** @type {'chat'|'conversation'} */ (stack.pop());
      blurChatInputIfFocused();
    } else {
      while (stack.length > 1) closePageFace(stack.pop());
    }
    if (stack[0] !== 'chat') closePageFace(stack[0]);
    stack[0] = pageId;
    logEvent('dock-switch', { page: pageId });
    if (pageId === 'messages' && messagesSavedSession) {
      if (wasInConversation) {
        if (messagesSavedSession === 'conversation') closePageFace('conversation');
        messagesSavedSession = null;
      } else {
        const saved = messagesSavedSession;
        messagesSavedSession = null;
        if (saved === 'chat') {
          stack.push('chat');
          if (state.activeSessionId) clearBotUnread(state.activeSessionId);
        } else if (saved === 'conversation' && chatAdopted?.modal?.isConnected) {
          stack.push('conversation');
        }
      }
    }
  } else {
    while (stack.length > 1) closePageFace(stack.pop());
    resetRootSubView(pageId);
    if (pageId === 'messages') {
      messagesSavedSession = null;
      blurChatInputIfFocused();
    }
  }
  void ensurePanelContent(pageId);
  renderPages();
  emitNav('dock');
}

/** UI 内统一入口：dock 根走 dockTo，详情走 pushPage，'chat' 走 openMobileChat。 */
export function navigateTo(pageId) {
  if (pageId === 'chat') return openMobileChat();
  if (!PAGE_BY_ID.has(pageId)) return;
  if (PAGE_BY_ID.get(pageId).dock) return dockTo(pageId);
  if (stack[stack.length - 1] === pageId) { emitNav('push-noop'); return; }
  pushPage(pageId);
}

// ── overlay 面外部关闭对账（watchOverlayClose 扩展到全页面注册表）────

/** @type {HTMLElement[]} 注入的返回钮（拆层移除，桌面零残留）。 */
const injectedBacks = [];

function ensureInjectedBack(hostSel, pageId) {
  const host = document.querySelector(hostSel);
  if (!host || host.querySelector('.mobile-back-injected')) return;
  // 注入返回钮 = 工厂单源构造（panel-header-single-source 闸）：与页面壳「<」
  // 同材质同几何（g2-fab 基准），差档 = mobile-back-injected（拆层移除标记）。
  const back = buildPanelBackButton({
    onBack: () => {
      if (stack[stack.length - 1] === pageId) popPage();
      else popToPage(pageId);
    },
    extraClass: 'mobile-back-injected',
    dataset: { page: pageId },
  });
  host.insertBefore(back, host.firstChild);
  injectedBacks.push(back);
  if (typeof lucide !== 'undefined') createIconsIn(back);
}

/** 外部关闭对账注册表：页面 ←→ overlay 状态载体（桌面关闭路径 ⇄ 栈同步弹层）。 */
const CLOSE_WATCH = [
  { page: 'settings', sel: '#settings-overlay', off: (el) => !el.classList.contains('on'), attr: ['class'] },
  { page: 'search', sel: '#search-overlay', off: (el) => !el.classList.contains('on'), attr: ['class'] },
  { page: 'reminder', sel: '#reminder-panel', off: (el) => !el.classList.contains('open'), attr: ['class'] },
  // ⛔ 【退役】todo-unify-entry-collapse 2026-11-04：'todo' 页整面退役 ⇒ 关闭对账
  // 无对象（#todo-page 不再有 .open 开合路径）；原文留档：
  // { page: 'todo', sel: '#todo-page', off: (el) => !el.classList.contains('open'), attr: ['class'] },
  { page: 'background', sel: '#bg-dropdown', off: (el) => el.classList.contains('hidden'), attr: ['class'] },
  { page: 'profile', sel: '#memory-overlay', off: (el) => !el.classList.contains('on'), attr: ['class'] },
];

/** overlay 载体建出后才可挂观察者的页面（usage 面板首开建；taskPanel 惰性建）。 */
const overlayReconcileBound = new Map();
function ensureOverlayReconcile(pageId, sel, off, attr) {
  if (overlayReconcileBound.get(pageId)) return;
  const ov = document.querySelector(sel);
  if (!ov) return;
  overlayReconcileBound.set(pageId, true);
  bindReconcile(pageId, ov, off, attr);
}

function bindReconcile(pageId, ov, off, attr) {
  const reconcile = () => {
    const top = stack[stack.length - 1];
    if (top === pageId && off(ov)) {
      stack.pop();
      renderPages();
      emitNav('pop-external');
    }
  };
  const mo = new MutationObserver(reconcile);
  mo.observe(ov, { attributes: true, attributeFilter: attr });
  overlayObservers.push(mo);
}

function watchOverlayClose() {
  for (const w of CLOSE_WATCH) {
    const ov = document.querySelector(w.sel);
    if (ov) bindReconcile(w.page, ov, w.off, w.attr);
  }
  unsubs.push(() => {
    for (const mo of overlayObservers.splice(0)) mo.disconnect();
  });
  // 头像腿（桌面 handler 直开合并面板）：memory-overlay 被外部置 .on 且本层
  // 不在 profile 页 ⇒ pushPage 收编进页面（浮层形态不落地）。与 closeWatch
  // 同源观察（close 腿弹栈 / open 腿进页，一对镜像）。
  const memOv = document.getElementById('memory-overlay');
  if (memOv) {
    let onPrev = memOv.classList.contains('on');
    const mo = new MutationObserver(() => {
      const on = memOv.classList.contains('on');
      const rose = on && !onPrev;
      onPrev = on;
      if (rose && stack[stack.length - 1] !== 'profile' && !stack.includes('profile')) {
        logEvent('profile-open-adopt', {});
        pushPage('profile');
      }
    });
    mo.observe(memOv, { attributes: true, attributeFilter: ['class'] });
    overlayObservers.push(mo);
  }
  // 设置腿（onboarding nf:open-settings-models / 命令面板等外部直开设置面板）：
  // settings-overlay 被外部置 .on 且本层不在 settings 页 ⇒ pushPage 收编进
  // 全屏设置页（严禁浮层弹窗形态落地）。与 CLOSE_WATCH 同源镜像。
  const settingsOv = document.getElementById('settings-overlay');
  if (settingsOv) {
    let onPrev = settingsOv.classList.contains('on');
    const adoptSettings = () => {
      if (stack[stack.length - 1] !== 'settings' && !stack.includes('settings')) {
        logEvent('settings-open-adopt', {});
        pushPage('settings');
      }
    };
    const mo = new MutationObserver(() => {
      const on = settingsOv.classList.contains('on');
      const rose = on && !onPrev;
      onPrev = on;
      if (rose) adoptSettings();
    });
    mo.observe(settingsOv, { attributes: true, attributeFilter: ['class'] });
    overlayObservers.push(mo);
    if (onPrev) adoptSettings();
  }
}

// ── 会话窗收编（对话列表行 → 「会话」详情页）────────────────────────
// 桌面 renderChatModal 每次整建 #fm-chat-overlay（remove + create）；窗体
// .fm-modal re-parent 进 conversation 页体；closeChat remove overlay ⇒ 对账
// 弃收编节点（桌面整建语义下复用无意义）+ 弹页。

function watchChatModal() {
  chatModalMo = new MutationObserver(() => {
    const ov = document.getElementById('fm-chat-overlay');
    const modal = ov?.querySelector('.fm-modal') || null;
    if (modal && chatAdopted?.modal !== modal) {
      // 新窗建出：弃旧槽 + 收编新窗。
      // 🔴 串窗根因修复（设备平级批 2026-10-31，截图②实锤）：旧收编窗被
      // re-parent **出** overlay 进了页体 ⇒ 桌面 renderChatModal 整建时摘除的
      // 只是空 overlay 壳，**旧窗体留在页体内**；此处若只弃引用不摘节点，
      // 新窗 append 后页体里就是上下两个对话窗（各带各的输入条）。故弃槽
      // 必须连同旧窗节点一起摘（节点已不在 DOM 时 remove() 为空操作）。
      chatAdopted?.modal?.remove();
      chatAdopted = null;
      messagesSavedSession = null;
      const body = bodyOf('conversation');
      if (!body) return;
      logEvent('chat-adopt', {});
      chatAdopted = { modal };
      body.appendChild(modal);
      if (stack[stack.length - 1] !== 'conversation') pushPage('conversation');
    } else if (!ov && chatAdopted) {
      // 桌面关窗：弃收编节点（其 overlay 已整体摘除）+ 弹页。
      chatAdopted.modal.remove();
      chatAdopted = null;
      if (messagesSavedSession === 'conversation') messagesSavedSession = null;
      if (stack[stack.length - 1] === 'conversation') popPage();
    }
  });
  chatModalMo.observe(document.body, { childList: true, subtree: true });
  unsubs.push(() => { chatModalMo?.disconnect(); chatModalMo = null; chatAdopted = null; });
}

// ── 底 dock（五栏根页切换器；作者令 2026-10-29 小红书样式基准）───────
// 白底固定底栏、图标在上 + 文字标签在下、五等分、active 态可辨（克制形态：
// 强调色 icon/label）、未读红点徽标镜像桌面既有徽标读数。
// 中键改版批（同日 23:36；收形批②③ 2026-10-31 22:50 修订）：中键 = 小红书
// 中心键形态 —— sapphire 主色实心圆收进 dock 边界内（lift 退役）、**只留图案**
// （「对话」文字标签退役）、无头像回落 stand logo（气泡字形退役），点 = 回主
// 对话输入框（chat home）。

/** @type {Map<string, HTMLElement>} dock id → 键 */
const dockKeys = new Map();
/** @type {MutationObserver|null} 徽标镜像观察者。 */
let badgeMo = null;

function buildDock() {
  if (dockEl) return dockEl;
  dockEl = document.createElement('nav');
  dockEl.id = 'mobile-dock';
  dockEl.setAttribute('role', 'tablist');
  dockEl.setAttribute('aria-label', tt('主导航', 'Main navigation'));
  const DEFS = DOCK_ORDER.map(dockDef);
  for (const def of DEFS) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'dock-key';
    btn.dataset.dock = def.id;
    btn.setAttribute('role', 'tab');
    btn.setAttribute('aria-selected', 'false');
    const badge = document.createElement('span');
    badge.className = 'dock-badge';
    badge.hidden = true;
    const label = document.createElement('span');
    label.className = 'dock-label';
    label.textContent = tt(def.zh, def.en);
    const icon = document.createElement('span');
    icon.className = 'dock-ic';
    icon.innerHTML = `<i data-lucide="${def.icon}"></i>`;
    btn.append(icon, label, badge);
    btn.addEventListener('click', (e) => {
      // 同 hub 行：桌面面 outside-close 监听 document 冒泡，入口键停冒泡防误关。
      e.stopPropagation();
      touchLayer();
      logEvent('dock-click', { page: def.id });
      dockTo(def.id);
    });
    dockEl.appendChild(btn);
    dockKeys.set(def.id, btn);
  }
  document.body.appendChild(dockEl);
  const dock = dockEl;
  const measureDock = () => document.body.style.setProperty('--mobile-dock-measured', `${dock.getBoundingClientRect().height}px`);
  measureDock();
  const dockObserver = new ResizeObserver(measureDock);
  dockObserver.observe(dock);
  unsubs.push(() => { dockObserver.disconnect(); document.body.style.removeProperty('--mobile-dock-measured'); });
  if (typeof lucide !== 'undefined') createIconsIn(dockEl);
  const onLocale = () => {
    for (const def of DEFS) {
      const k = dockKeys.get(def.id);
      if (!k) continue;
      const lbl = k.querySelector('.dock-label');
      if (lbl) lbl.textContent = tt(def.zh, def.en);
    }
    if (dockEl) dockEl.setAttribute('aria-label', tt('主导航', 'Main navigation'));
  };
  window.addEventListener('locale-changed', onLocale);
  unsubs.push(() => window.removeEventListener('locale-changed', onLocale));
  watchDockBadges();
  return dockEl;
}

/** 徽标镜像：桌面徽标读数（#messages-badge/#contacts-badge，手机层按钮不可见
 *  但 WS 计数流照写）→ dock 徽标。零新轮询、零第二判据。
 *
 *  数字角标（作者令 2026-10-30 08:29 逐字「就像微信一样就行了，有新消息在消息
 *  按钮的右上角加数字角标就行」）：消息键 = **数字角标**，读数与文案逐字取桌面
 *  `#messages-badge`（messages.js `updateBadge` → `setActivityBadge` 已归一
 *  「>99 ⇒ 99+」+ 空串/0 ⇒ hidden），手机层零换算零第二实现。联系人键口径不变
 *  （布尔红点 —— 该键语义 = 好友待处理请求，非「新消息」，作者令只针对消息键）。
 *
 *  🔴 写回必须**幂等**（同值不写）：`watchDockBadges` 挂的是 body 子树
 *  childList 观察器，而 `textContent =` 无论值是否相同都会重建子节点 ——
 *  无守卫的赋值 = 自触发无限循环（本轮实测：D3 3 分钟超时、页面假死）。 */
function applyDockBadges() {
  const msgs = document.getElementById('messages-badge');
  const setBadge = (dockId, on, text = '') => {
    const b = /** @type {HTMLElement|null} */ (dockKeys.get(dockId)?.querySelector('.dock-badge'));
    if (!b) return;
    const want = on ? text : '';
    if (b.hidden !== !on) b.hidden = !on;
    if (b.textContent !== want) b.textContent = want;
    b.classList.toggle('is-count', on && text !== ''); // 数字角标形态 vs 纯红点
  };
  const msgOn = !!msgs && !msgs.hidden && Number.parseInt(msgs.textContent || '', 10) > 0;
  setBadge('messages', msgOn, msgOn ? String(msgs.textContent) : '');
  // Friend requests are not messages; their status stays inside Contacts.
  setBadge('contacts', false);
}

/** 已观察的徽标节点（徽标可能晚于 buildDock 才建出 —— 封存态剖面里好友面
 *  不初始化，D3 判据实测：build 时查无节点 ⇒ 观察从未绑定，晚写的徽标读数
 *  不触发镜像）。观察者挂 body 子树 childList 兜底捕捉晚建节点 + 已绑节点的
 *  读数变化，回调统一走 bind+apply。 */
const badgeWatched = new Set();
function syncDockBadges() {
  if (!badgeMo) return;
  for (const sel of ['messages-badge', 'contacts-badge']) {
    const el = document.getElementById(sel);
    if (el && !badgeWatched.has(el)) {
      badgeMo.observe(el, { attributes: true, attributeFilter: ['hidden'], childList: true, characterData: true, subtree: true });
      badgeWatched.add(el);
    }
  }
  applyDockBadges();
}

function watchDockBadges() {
  badgeMo = new MutationObserver(() => syncDockBadges());
  badgeWatched.clear();
  badgeMo.observe(document.body, { childList: true, subtree: true });
  syncDockBadges();
  unsubs.push(() => { badgeMo?.disconnect(); badgeMo = null; badgeWatched.clear(); });
}

function syncDockActive() {
  const home = stack[0];
  for (const [id, btn] of dockKeys) {
    const on = home === id;
    btn.classList.toggle('active', on);
    btn.setAttribute('aria-selected', on ? 'true' : 'false');
  }
}

// ── 入口归属裁定（2026-12-06，作者令「项目和后台智能体应该显示在工作台」）──
// 上一批（24e123bbd）在顶带 #top-overlays 加过一排四入口（#mobile-console-entries
// / CONSOLE_ENTRY_DEFS / wireConsoleEntries），本批**整排撤除**，四个目的地各回
// 唯一的归属入口：
//   消息 / 联系人 → 底 dock 根键（DOCK_ORDER 既有，本批不动）；
//   项目 / 后台   → 工作台分组行（HUB_ROWS + buildHubRow，本批解除手机档整行隐藏，
//                   见 css/split.css「P2 设备分级隐藏」块）。
// 撤除理由（改前树实测，读数见 tests/mobile-console-entries.spec.mjs --tag before）：
//   ① 消息/联系人 = 与底 dock **同一目的地两处入口**（作者令：同一目的地只留一处）；
//   ② 顶带行实测**点不开** —— 它落在 #top-overlays 的 z-index:1 层，被
//      #mobile-pages（z-index:156）整块压住：390×844 在联系人页对「好友」钮中心
//      elementFromPoint 取回的是列表行的 SPAN.fm-nf-label，点击落到下层列表行上
//      （实测：点「好友」停在联系人页 / 从消息页点「联系人」反而进了会话页）。
//      像素能看到 ≠ 点得到 —— 修法不是补层级常量，而是把入口放回它本来就该在的
//      工作台与 dock（那里没有叠层竞争），零自检/零失败反馈代码。
// 目标面全部是 PAGES 注册表既有手机页，本轮零新建面板、零新增 DOM。

// ── 画板事件 → canvas 页同步（canvas-open 拦截：桌面 openCanvas ⇒ 进页）─

function watchCanvasEvents() {
  // 桌面开画板/切卡 ⇒ 手机层仅在明确用户打开意图（nf:canvas-open-intent /
  // __nfPendingCanvasOpen）时进 canvas 独立页；恢复、重连同步、后台加载完成
  // 或切回聊天后的延迟恢复只同步 canvas 页内容（syncCanvasPage），不抢跳页面。
  const clearPending = () => {
    try { (/** @type {any} */ (window)).__nfPendingCanvasOpen = 0; } catch { /* ignore */ }
  };
  const adoptNow = (why) => {
    if (!document.body.classList.contains('canvas-open')) return;
    if (stack[stack.length - 1] === 'canvas') return;
    // 工作台误路由修复（作者令 2026-10-30「点工作台弹出的是 canvas」）：项目/
    // 图谱/插件面板页在栈顶时，canvas-open 上升沿是面板页开页签的副产物——
    // 面板页自己承载 pane，自动弹 canvas 页会把刚 push 的面板详情顶掉（canvas
    // 页只呈现文档卡，不呈现面板 pane）。文档卡路径（Pop/文件卡）栈顶恒非面板页。
    if (PANEL_PAGE_IDS.has(stack[stack.length - 1])) return;
    clearPending();
    logEvent('canvas-open-adopt', { why });
    dockTo('canvas');
  };
  const onIntent = () => adoptNow('open-intent');
  document.addEventListener('nf:canvas-open-intent', onIntent);
  // 点击早于本层挂载的竞态补放（canvas.js 用户打开意图记旗）：慢机冷启时用户在
  // navController 挂载前点完 Pop/收藏——open 沿与意图事件都已错过，无回放则
  // 「点了不弹、手动开才弹」。旗 = 显式用户开卡意图（boot 恢复/同步不记旗）；
  // freshness 30s + canvas-open 在场双判据，陈旧旗/用户已手动关面板都不拽页。
  try {
    const pending = (/** @type {any} */ (window)).__nfPendingCanvasOpen;
    if (pending && Date.now() - pending < 30000 && document.body.classList.contains('canvas-open')) {
      clearPending();
      if (stack[stack.length - 1] !== 'canvas') {
        logEvent('canvas-open-adopt', { why: 'pending-replay' });
        dockTo('canvas');
      }
    }
  } catch { /* ignore */ }
  const onSync = () => { syncCanvasPage(); };
  document.addEventListener('canvas-tab-switched', onSync);
  document.addEventListener('canvas-tab-closed', onSync);
  document.addEventListener('canvas-independent-changed', onSync);
  // 「手机接入」入口行已撤除（作者令 2026-10-31 22:55）——nf:mobile-social-entry
  // 事件环外发腿随之摘除，联系人页无 social 页 push 路径。
  // ⛔ 【退役】todo-unify-entry-collapse 2026-11-04：消息列表「待办事项」入口行已撤
  // ⇒ 它的手机层推页腿（事件环外发 nf:mobile-todo-entry → pushPage('todo')）随之
  // 摘除；手机端待办唯一入口 = 顶带待办胶囊（点开即展开面板）。原文留档：
  //  document.addEventListener('nf:mobile-todo-entry', () => pushPage('todo'));
  const onTodoSummaryOpen = () => pushPage('tasks');
  document.addEventListener('nf:mobile-todo-summary-open', onTodoSummaryOpen);
  document.addEventListener('nf:mobile-goto', (e) => {
    const page = (/** @type {CustomEvent<{page?: string}>} */ (e)).detail?.page;
    if (page && PAGE_BY_ID.get(page)?.dock) dockTo(page);
  });
  unsubs.push(() => {
    document.removeEventListener('canvas-tab-switched', onSync);
    document.removeEventListener('canvas-tab-closed', onSync);
    document.removeEventListener('canvas-tab-meta-updated', onSync);
    document.removeEventListener('canvas-independent-changed', onSync);
    document.removeEventListener('nf:canvas-open-intent', onIntent);
    document.removeEventListener('nf:mobile-todo-summary-open', onTodoSummaryOpen);
  });
}

// ── 激活 / 拆除 ─────────────────────────────────────────────────────

export function activateNav() {
  (/** @type {any} */ (window)).__nfMobileLayerEvents = navLayerEvents();
  // 堆叠视角只读探针（性能验收 I9：首建耗时 / 缓存命中数 / 缓存条目）。
  (/** @type {any} */ (window)).__nfDeckProbe = () => ({
    lastMs: +deckSnapLastMs.toFixed(2),
    maxMs: +deckSnapMaxMs.toFixed(2),
    builds: deckSnapBuilds,
    cacheSize: deckSnapCache.size,
    pending: deckSnapPending.size,
    open: stackOpen,
    cards: deckUI ? deckUI.cards.size : 0,
    snapped: deckUI ? [...deckUI.cards.values()].filter((c) => c.querySelector('.mf-deck-thumb.has-snap')).length : 0,
  });
  (/** @type {any} */ (window)).__nfDeckProbeReset = () => { deckSnapBuilds = 0; deckSnapMaxMs = 0; deckSnapLastMs = 0; };
  ensureContainer();
  buildDock();
  void syncFavoritesFromEngine();
  // Measure the shared top-control size, rather than its zero-height band.
  const topProbe = document.createElement('button');
  topProbe.className = 'g2-fab';
  topProbe.style.cssText = 'position:fixed;visibility:hidden;pointer-events:none;top:0';
  document.body.appendChild(topProbe);
  const measureTop = () => document.body.style.setProperty('--mobile-top-measured', `${topProbe.getBoundingClientRect().height}px`);
  measureTop();
  const topObserver = new ResizeObserver(measureTop);
  topObserver.observe(topProbe);
  unsubs.push(() => { topObserver.disconnect(); topProbe.remove(); document.body.style.removeProperty('--mobile-top-measured'); });
  watchCanvasContent();
  watchOverlayClose();
  watchCanvasEvents();
  watchChatModal();
  initSettingsSub({ push: pushPage });
  // 激活即收编启动恢复已建成的面板 pane（同步路径；异步路径走 watchCanvasContent）。
  for (const def of PAGES) if (def.tabId) adoptPane(def.id);
  renderPages();
  syncFirstUserOnboarding();
  // 只读探针（App 壳/深链留缝点）。
  (/** @type {any} */ (window)).__nfMobileNav = {
    get stack() { return navState().stack; },
    get top() { return navState().top; },
    get home() { return navState().home; },
    get dock() { return [...DOCK_ORDER]; },
    version: 'mobile dock batch (five-tab dock + workbench root + settings-as-hub-row + chat-home center key + fullscreen pages + canvas page) + popup-retire (mfs sheets + settings sub-pages)',
  };
  return function teardownNav() {
    for (const fn of unsubs.splice(0)) { try { fn(); } catch { /* ignore */ } }
    // pane 原样归还画板内容区（逆序归还）。
    for (const a of paneAnchors.reverse()) {
      try {
        if (a.pane && a.parent && a.parent.isConnected) a.parent.insertBefore(a.pane, a.next);
      } catch { /* 树已变：放弃归还 */ }
    }
    paneAnchors.length = 0;
    // canvas 页活动文档 pane 归还（双页叠开修复批①：与离页同一收口单点）。
    releaseAdoptedDoc();
    // overlay 内容面原位归还。
    for (const id of [...overlayAnchors.keys()].reverse()) restoreOverlayFace(id);
    overlayAnchors.clear();
    if (chatAdopted) { try { chatAdopted.modal.remove(); } catch { /* ignore */ } chatAdopted = null; }
    if (dockEl) { dockEl.remove(); dockEl = null; }
    dockKeys.clear();
    canvasUI = null;
    // 标签栏重做批：卡叠视图/小点手势句柄随页面树一并归零（重挂时重建，
    // 防旧节点引用悬挂 + stackOpen 卡在 true 导致新页首帧就开浮面）。
    deckUI = null;
    stackOpen = false;
    deckDragDy = 0;
    hubBodies.clear();
    for (const b of injectedBacks.splice(0)) b.remove();
    document.body.classList.remove('mf-page-open');
    if (container) { container.remove(); container = null; }
    sections.clear();
    stack = ['messages'];
    messagesSavedSession = null;
    pendingCanvasQuotes.length = 0;
    layerTouched = false;
    overlayReconcileBound.clear();
    delete (/** @type {any} */ (window)).__nfMobileNav;
    delete (/** @type {any} */ (window)).__nfDeckProbe;
  };
}

/**
 * 切入移动端会话聊天视图（#main）。
 * @returns {void}
 */
export function focusMobileChatDock() {
  openMobileChat();
}

/**
 * 读取移动端底栏的边界矩形（供外部避让计算，不暴露 DOM 节点）。
 * @returns {DOMRect|null}
 */
export function getMobileDockRect() {
  const el = dockEl || document.getElementById('mobile-dock');
  return el ? el.getBoundingClientRect() : null;
}
uiBridge.focusMobileChatDock = focusMobileChatDock;
uiBridge.openMobileMePage = () => pushPage('me');
uiBridge.getMobileDockRect = getMobileDockRect;
uiBridge.isMobileChatActive = () => stack[stack.length - 1] === 'chat';
uiBridge.popMobilePage = () => {
  if (stack[stack.length - 1] === 'chat') popPage();
};
