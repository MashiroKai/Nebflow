// chatSearch.js — Chat history search modal (v3.1: WeChat retrieval-window paradigm).
//
// v3.2 (#491 主题二, author 2026-10-05 「把Pop的内容按图片/视频/链接/文件等，
// 微信的这样的设计来进行分类和检索。用户输入的文件和LLM Pop的文件，按这个方式
// 一起管理」): the standalone Pop tab is retired. Categories read the UNIFIED
// media index (popMediaIndex.js — user attachments + LLM Pop payloads in one
// model): tabs are 全部 / 图片与视频 / 文件 / 链接 / 日期; the typed tabs
// render a thumbnail grid grouped 本周/按月 with source chips (全部来源/用户/
// 助手) and in-category keyword search over entry fields. The standalone Pop
// tab and its search.tabPop key are gone; tool-name category matching retired.
// v3.1 information architecture on top of the v2.1 contract:
//   - Opens straight into a browse stream of recent messages (no idle hint).
//   - Category tabs filter orthogonally with scope; switching tabs keeps the
//     keyword and re-runs.
//   - Date is an ANCHOR, not a filter: the calendar popover stages a single
//     day, OK applies it as a scroll anchor and the list loads
//     bidirectionally around it (before/after cursor pages, seamless across
//     days). Pop tab disables the date anchor (tool messages carry no ts).
//   - Esc is three-stage: calendar popover > keyword > close.
//
// Data model (spec §6.3):
//   - Browse/anchor modes stream pages of FETCH_PAGE with lazy rendering in
//     RENDER_BATCH chunks via an IntersectionObserver sentinel.
//   - Search mode (keyword non-empty) stays the v2.1 one-shot query
//     (300ms debounce + requestId race guard + MAX_RESULTS cap).
//
// Cursor contract (ratified 2026-08-17): fetchHistory sends
//   ?before=<epoch ms>&after=<epoch ms>&limit=<n>
// 'before' is inclusive (<= the anchor day's 23:59:59.999). Today's backend
// ignores unknown params and returns the full history, so pages are sliced
// client-side from the full response; once real pagination lands the
// frontend switches over with zero changes.
//
// Messages are fetched via the REST API (backend is the source of truth):
//   GET /api/sessions?includeUnindexed=1 → session list incl. unindexed
//   GET /api/sessions/{id}/history       → UiMessage list per session
//
// v2 (2026-09-11 author ruling): a hit whose tool message produced a Card
//   renders that card body inline under the preview (same renderer as the
//   chat: renderWithRegistry). Every other row keeps its exact DOM/styling.
//
// 弹窗退场批①（2026-10-31 作者令「点检索结果不再弹窗显示那条消息，改为主会话
//   直接跳转定位（滚动+高亮）」）：v2 的「点击非 Pop 命中开独立消息浮窗」
//   （chatSearchFloat.js，2026-09-11 msgsearch v2 浮层批引入）整体退役——
//   chatSearchFloat.js 已删除，非 Pop 命中恢复考古版主会话定位腿
//   （jumpToResult/scrollToMessage/flashRow + WS 翻页驱动，21fab56d5 考古），
//   滚动用就近滚容器 scrollTop 口径（msgQuote.js 同纪律，禁 scrollIntoView
//   泄漏 overflow:hidden 祖先）。手机层同一条腿：关搜索面后回聊天根再定位。

import state from './state.js';
import { openDropdownMenu } from './dropdownMenu.js';
import { key } from './branding.js';
import { t, getLocale } from './i18n.js';
import { pushLayer, popLayer } from './focusTrap.js';
import { escapeHtml, statusIcon } from './utils.js';
import { nfIconHtml } from './iconButtons.js';
import { popArtifactFromInput, openPopArtifact } from './chat.js';
import { indexMedia, entryMatchesTab, entryMatchesKeyword, groupEntriesByTime, mediaKindOf } from './popMediaIndex.js';
import { openMediaLightbox } from './popArtifacts.js';
// 媒体点击统一批（P16 · 2026-11-11 作者令「电脑端的媒体统一都是canvas打开，手机端
// 的媒体统一都是直接打开」）：媒体命中项点击的分流单点——手机 = 系统直开；桌面带
// path = Canvas 页签；兜底 = openMediaLightbox。
import { routeMediaClick } from './mediaOpenRoute.js';
import { ticketUrl } from './nfTicket.js';
// 二次加载清剿批（2026-10-24 · #816 同法）：媒体网格的 agent 引用**图片**缩略字节
// 改经 nfFileCache 账本单点（nfViewerSource）——命中零抓取 / 未命中取数即入账。
import { nfViewerSource } from './nfFileCache.js';
import { attachmentImageUrl } from './persistence.js';
// ⑤ 中文输入收归（作者裁定 2026-09-12）：组字判定唯一来源 = imeGuard.js。
import { bindImeGuard, isImeComposing } from './imeGuard.js';
import { renderWithRegistry, cleanupCardIframes } from './cardRegistry.js';
import { chatViews } from './chatView.js';
import { sendWs } from './ws.js';
import { expandGroupContaining } from './turnGroup.js';
import { canUseChatSearch } from './deviceTier.js';
// 手机层导航事件日志（来源档切换 / 同行化归位留痕；手机层统一 logEvent 单点）。
import { logEvent } from './mobile/navEvents.js';
// 日期滚轮（手机层「日期」tab）：全站唯一滚轮组件单源（作者令 2026-11-21）。
import { openDate as openDateWheel, close as closeWheel } from './timeWheel.js';
// 跳转回位胶囊（作者令 2026-11-01）：样式逐字复用现役「↓ N 条新消息」胶囊
// （.scroll-new-pill 同家族），锚点/降级/消失时机契约见 searchReturnPill.js 头注。
import { captureReturnAnchor, armReturnPill } from './searchReturnPill.js';
import { mountSearchSourceChips } from './searchSourceChips.js';
import { activeSocialScope } from './messages/mainHost.js';

// 检索全覆盖批（2026-11-07，作者报障「搜索为什么不是搜全部的内容，可以分段显示
// 但是我要能查看」）：**取消「前 200 条」硬顶**。搜索模式改为「首屏一页 + 滚到底
// 续取下一页」——服务端 `GET /api/search/chat?limit&offset` 本就是真分页（total +
// offset），前端此前只取了第一页就没有下文，于是 200 条以外的历史命中「存在但永远
// 看不到」。现在续取直到 total 取尽，可一路翻到最早一条；渲染仍走
// RENDER_BATCH + 哨兵懒渲染（手机不会一次渲染上千行），状态行恒报
// 「已加载 N/M 条」（search.loadedOf）。
const SEARCH_PAGE = 25;       // 首屏/每页命中数（轻量化按需拉取，服务端 limit clamp ≤200）
const SEARCH_PAGE_MAX = 200;  // 单页上限（与服务端 clamp 同一口径）
const FETCH_PAGE = 100;       // stream page size (spec §6.3 caps a page at ≤200;
                              // 100 keeps cursor pagination reachable for B9's ≥120-seed)
const RENDER_BATCH = 25;      // lazy-render batch (spec §6.1)
const FETCH_CONCURRENCY = 1;
const DEBOUNCE_MS = 300;
const SEARCH_TIMEOUT_MS = 15000;
const PAGE_JUMP = 5;

// 单次打开会话内的会话列表与分页命中缓存（关窗即清；避免同查询/切 tab 重复拉取）
let cachedSessionList = null;
let cachedSessionListAt = 0;
const SESSION_LIST_TTL_MS = 30000;
const searchPageMemCache = new Map();

// ── 数据层检索骨架（datalayer-spec 批 2026-10-30，设计稿 §4.5 C2-C6）─────
// 搜索模式优先走服务端 SQLite FTS5 索引查询 `GET /api/search/chat`
// （分片谓词 + ETag 凭证 304）；503/失败 ⇒ 回落旧全扫路径（设计稿 §4.6 R4
// 灰度零风险：新旧并行，旧路径保底可回退）。游空档（无关键词）维持既有
// 全量拉取流——设计稿 C3 只切搜索模式。
const SEARCH_API_ENABLED = true;
/** 五 tab → 索引类型片谓词（media/files/links 用 TAB_KINDS）。 */
const TAB_KINDS = { media: ['media'], files: ['file'], links: ['link'] };
/** all/date tab 的索引类型片：只搜对话（2026-10-30 作者令①——tool call/result
 *  不入索引不入结果；tool 行只留在浏览流，工件走 media/file/link 分类片）。 */
const SEARCH_KINDS_ALL = ['message'];

// ── C6 条件请求缓存（§4.4 凭证腿前端半边）：规范化查询 url → {etag, body}。
// 二次同查询带 If-None-Match，304 ⇒ 零重发，用缓存体渲染；会话变更 ⇒
// 服务端 ETag 必变 ⇒ 200 新体覆缓存（精确失效，不做内容缓存）。──────────
const searchEtagCache = new Map();

// ── C5 多选一次打开（作者令②）：选择态与批量打开 ─────────────
/** @type {Set<string>} 已选条目 id（媒体卡 = entry.id；结果行 = key）。 */
let multiSelected = new Set();
let multiAnchor = -1;        // Shift 范围选择的锚点（lastResults 下标）
let fileSelectionMode = false;

/** 条目选择 id：媒体卡 = entry.id；结果行 = key。 */
function selIdOf(res) { return (res && (res.key || res.id)) || ''; }

/** 选择态可视面：data-key 匹配的卡/行挂/摘 .multi-sel（样式随
 *  search-media-active-style 同款内联注入——chat.css 本批锁定）。 */
function paintMultiClass(id, on) {
  const results = document.getElementById('search-results');
  if (results && !results.hasAttribute('aria-multiselectable')) {
    results.setAttribute('aria-multiselectable', 'true');
    results.querySelectorAll('[role="option"]').forEach(el => {
      const item = /** @type {HTMLElement} */ (el);
      el.setAttribute('aria-selected', String(multiSelected.has(item.dataset.key || '')));
    });
  }
  document.querySelectorAll(`#search-results [data-key="${CSS.escape(id)}"]`)
    .forEach(el => {
      el.classList.toggle('multi-sel', on);
      el.setAttribute('aria-selected', String(on));
    });
}

/** Return selected, Canvas-openable files in result order, de-duplicated by path. */
function selectedFilesForCanvas() {
  const files = [];
  const seen = new Set();
  for (const res of lastResults) {
    if (!multiSelected.has(selIdOf(res))) continue;
    let file = null;
    if (res.type === 'file' && res.ref) file = { filePath: res.ref, title: res.name };
    else if (!res.type) file = popArtifactFromInput(res.tool, res.input);
    if (!file?.filePath || seen.has(file.filePath)) continue;
    seen.add(file.filePath);
    const mime = String(res.mime || res.mimeType || '').toLowerCase();
    const path = file.filePath.toLowerCase().split(/[?#]/)[0];
    const kind = mime.startsWith('video/') ? 'video' : mime.startsWith('image/') ? 'image'
      : /\.(?:mp4|webm|mov|m4v|ogv)$/.test(path) ? 'video'
      : /\.(?:png|jpe?g|gif|webp|avif|svg|bmp|heic)$/.test(path) ? 'image' : 'file';
    files.push({ ...file, kind, source: res.source, thumbRef: res.thumbRef });
  }
  return files;
}

/** Keep the action bar tied to selected Canvas-openable files, not other rows. */
function syncMultiAction() {
  const select = document.getElementById('search-select-files');
  if (select) {
    select.hidden = currentTab !== 'files';
    select.textContent = t(fileSelectionMode ? 'search.cancelSelection' : 'search.selectFiles');
    select.setAttribute('aria-pressed', String(fileSelectionMode));
  }
  const button = batchOpenButton;
  if (!button) return;
  const count = selectedFilesForCanvas().length;
  button.hidden = count === 0;
  button.textContent = t('search.openSelectedInCanvas', { n: count });
}

function openSelectedFilesInCanvas() {
  const files = selectedFilesForCanvas();
  if (!files.length) return;
  closeSearchModal();
  // Dispatch synchronously so each mobile media route can reserve a tab in the gesture.
  for (const file of files) routeSelectedFile(file);
}

/** Cmd/Ctrl 点选：翻转入/出选择集；锚点恒更新到点中行。 */
function multiToggleAt(idx) {
  const res = lastResults[idx];
  const id = selIdOf(res);
  if (!id) return;
  if (multiSelected.has(id)) { multiSelected.delete(id); paintMultiClass(id, false); }
  else { multiSelected.add(id); paintMultiClass(id, true); }
  multiAnchor = idx;
  syncMultiAction();
}

/** Shift 范围选：锚点 ⇒ 点中行（含两端）并入选择集；无锚 ⇒ 退化为点选。 */
function multiRangeTo(idx) {
  if (multiAnchor < 0 || multiAnchor >= lastResults.length) { multiToggleAt(idx); return; }
  const lo = Math.min(multiAnchor, idx), hi = Math.max(multiAnchor, idx);
  for (let i = lo; i <= hi; i++) {
    const id = selIdOf(lastResults[i]);
    if (id && !multiSelected.has(id)) { multiSelected.add(id); paintMultiClass(id, true); }
  }
  syncMultiAction();
}

/** 全选本组（Cmd/Ctrl+A）：当前结果面全部条目。 */
function multiSelectAll() {
  lastResults.forEach((res) => {
    const id = selIdOf(res);
    if (id && !multiSelected.has(id)) { multiSelected.add(id); paintMultiClass(id, true); }
  });
  multiAnchor = lastResults.length - 1;
  syncMultiAction();
}

/** 批量打开：逐条走既有 activateMediaEntry/activateResult 单点路由
 * （entry 有 type = 媒体卡；否则 = 结果行）。不建持久化结果集——会话内
 * 一次性打开（未决项④裁定）。 */
function openMultiSelected() {
  const files = selectedFilesForCanvas();
  if (files.length) openSelectedFilesInCanvas();
  for (const res of lastResults) {
    if (!multiSelected.has(selIdOf(res))) continue;
    if (res.type === 'file' || (!res.type && popArtifactFromInput(res.tool, res.input))) continue;
    if (res.type) activateMediaEntry(res);
    else activateResult(res);
  }
}

/** 结果面重建（新查询/切 tab/新渲染）⇒ 选择态清零。 */
function resetMulti() {
  multiSelected = new Set();
  multiAnchor = -1;
  const results = document.getElementById('search-results');
  results?.removeAttribute('aria-multiselectable');
  results?.querySelectorAll('[role="option"]').forEach(el => {
    el.classList.remove('multi-sel');
    el.setAttribute('aria-selected', String(el.classList.contains('active')));
  });
  syncMultiAction();
}

// v3.2: the date tab JOINS the roving enumeration (keyboard arrows now cross
// it naturally); it keeps its anchor semantics — clicking it opens the calendar
// popover, it never switches the category.
const CONTENT_TABS = ['all', 'media', 'files', 'links', 'date'];
const TAB_I18N = { all: 'search.tabAll', media: 'search.tabMedia', files: 'search.tabFiles', links: 'search.tabLinks', date: 'search.tabDate' };
/** Tabs rendered as the unified media-entry grid (popMediaIndex entries). */
const MEDIA_TABS = ['media', 'files', 'links'];

let batchOpenButton = /** @type {HTMLButtonElement|null} */ (null);
let initialized = false;
let lastResults = [];        // loaded window items in display order
let modelKeys = new Map();   // item key → model index
let renderedCount = 0;       // how many of lastResults are in the DOM
let lastTotal = 0;           // uncapped total (search mode) / loaded count (stream)
let activeIndex = -1;
let searchSeq = 0;           // race guard — responses from older runs are dropped
let searchAbort = null;      // AbortController for the in-flight search
let debounceTimer = 0;

// ── v3.1 view state ────────────────────────────────────────
let currentTab = 'all';      // 'all' | 'media' | 'files' | 'links' (+ 'date' anchor tab)
let currentSource = '';      // media-grid source chip: '' | 'user' | 'agent'
/** @type {{y:number, m0:number, d:number}|null} applied date anchor (local) */
let anchorDate = null;
let calOpen = false;
let calView = { y: 0, m0: 0 };       // calendar grid month being displayed
/** @type {{y:number, m0:number, d:number}|null} staged (unconfirmed) pick */
let calStaged = null;
let pillListboxEl = null;    // open year/month listbox element
/** Mounted source-chip component API; lifetime follows the search modal's DOM. */
let sourceChips = null;

// ── Stream state (browse/anchor modes) ─────────────────────
/** @type {Array<{id:string, name:string, all:any[], view:any[], entries:any[], start:number, end:number, el:HTMLElement|null, headerEl:HTMLElement|null, convSource?:boolean}>} */
let streamSessions = [];
/** @type {Array<any>} sessions with non-empty windows, in display order */
let streamGroups = [];
let streamMode = 'browse';   // 'browse' | 'anchor' | 'search'
let historyCoverage = null;
let indexDegraded = false;
let pageInFlight = false;
let sentinelEl = null;
let sentinelObserver = null;
/** C4：媒体网格分批渲染的专属哨兵观察器（与文本流 sentinelObserver 互斥，
 *   renderStreamFresh/renderMediaGrid 各管各的，切换时先 disconnect）。 */
let mediaGridObserver = null;

// ── 会话内独立搜索（3(b) 会话内独立搜索批 2026-11-06 作者令）────────────────
// 「会话窗内搜索只搜当前会话（scope 隔离，不串全局）」。`convScope` 非空时：
//   · 数据源 = 好友/群会话消息（`/api/conversations/{id}/messages`，friendsApi
//     单点），**不是** agent 会话 history；FTS 索引快路（/api/search/chat 只索引
//     agent 会话）整体跳过，恒走全量拉取路径；
//   · 范围/agent 两枚 select 语义不存在 ⇒ overlay 挂 `data-conv-scope="1"`
//     （modal.css 折叠），`isGrouped` 恒 false（单会话无分组头）；
//   · 状态行前缀 = 会话名（scope 隔离可见化）；
//   · 结果跳转 = 打开该会话窗 + `messages.revealMessage`（会话窗既有跳转缝）。
// 清档点只有 `closeSearchModal`——主对话搜索钮 / 手机搜索页不带 scope ⇒ 恒 null。
/** @type {{id:string, name:string}|null} */
let convScope = null;

// ── 检索分页状态（检索全覆盖批 2026-11-07）────────────────────────────────
// 搜索模式的「已取到第几页 / 还有没有下一页」唯一状态点。两种源：
//   · mode='index'：服务端索引真分页（url 里带 limit/offset，续取即 offset+=page）；
//   · mode='local'：数据已全量在手（旧全扫回落路径、好友/群/设备会话档），
//     续取 = 逐段揭示内存里的命中（零请求），revealed 记录已揭示条数。
// `total` 恒为**命中总数**（索引给 total；本地路径 = 命中数组长度），UI 据此报
// 「已加载 N/M 条」，more=false 才停（= 已翻到最早一条）。
/**
 * @typedef {{mode:'index'|'local', url:string, offset:number, cursor?:string, total:number,
 *   loaded:number, revealed:number, pageSize:number, more:boolean,
 *   loading:boolean, failed:boolean}} SearchPager
 */
/** @type {SearchPager|null} */
let searchPager = null;
/** 索引分页腿的查询基址（q/kinds/sid——续取页由它 + offset 现造，禁另存一份）。 */
let searchIndexPages = null;
/** 索引分页腿的会话名表（首页一次性装填，续取页沿用——名字口径恒定）。 */
let searchNameById = new Map();
/** 本地分页源（mode='local'）的**全量**命中数组（排序后）；index 模式恒空。 */
let searchAllRows = [];
/** 续取尾钮节点（媒体网格档；模块内持有引用 ⇒ 不再跨面 getElementById 直查）。 */
let searchTailEl = null;
/** 结果面/状态面的现役节点（续取腿要用；renderStreamFresh 现装 ⇒ 零新增跨面直查）。 */
let searchResultsEl = /** @type {HTMLElement|null} */ (null);
let searchStatusEl = /** @type {HTMLElement|null} */ (null);
/** 来源筛选行容器（mountSourceChips 现装 ⇒ 同款缓存腿，零新增跨面直查）。 */
let sourceRowEl = /** @type {HTMLElement|null} */ (null);
/** 主弹层现役节点（locale 重绘腿要用；openSearchModal 现装 ⇒ 零新增跨面直查 ——
 *  component-contract R2 基线只许减不许增：locale-changed 监听器（FE 整合新增腿）
 *  一律读这里的缓存，不再自带 getElementById 直查）。 */
let searchOverlayEl = /** @type {HTMLElement|null} */ (null);
/** 日历弹层现役节点（locale 重绘腿要用；openCalendar 现装、closeCalendar 清档 ⇒ 同上）。 */
let calPopEl = /** @type {HTMLElement|null} */ (null);

/**
 * Typed element lookups (getElementById returns bare HTMLElement).
 * @param {string} id
 * @returns {HTMLInputElement|null}
 */
const inputById = (id) => /** @type {HTMLInputElement|null} */ (document.getElementById(id));
/**
 * @param {string} id
 * @returns {HTMLSelectElement|null}
 */
const selectById = (id) => /** @type {HTMLSelectElement|null} */ (document.getElementById(id));
const filterOptions = new Map();
let closeToolMenu = () => {};
function setFilterOptions(id, options, value = '') {
  const button = /** @type {(HTMLElement & {value: string})|null} */ (document.getElementById(id));
  if (!button) return;
  filterOptions.set(id, options);
  button.value = options.some(o => o.value === value) ? value : (options[0]?.value || '');
  button.textContent = options.find(o => o.value === button.value)?.label || '';
}
function setToolOptions(options, value = '') { setFilterOptions('search-tool', options, value); }
function openToolMenu(button) {
  closeToolMenu();
  const menu = document.createElement('div');
  menu.className = 'project-open-menu nf-glass search-filter-menu';
  menu.setAttribute('role', 'menu');
  for (const option of filterOptions.get(button.id) || []) {
    const item = document.createElement('button');
    item.type = 'button'; item.setAttribute('role', 'menuitemradio');
    item.setAttribute('aria-checked', String(option.value === button.value));
    const icon = document.createElement('span'), label = document.createElement('span'), check = document.createElement('span');
    label.textContent = option.label; check.textContent = option.value === button.value ? '✓' : '';
    check.setAttribute('aria-hidden', 'true'); item.append(icon, label, check);
    item.addEventListener('click', () => {
      closeToolMenu();
      if (button.value === option.value) return;
      button.value = option.value; button.textContent = option.label;
      button.dispatchEvent(new Event('change', { bubbles: true }));
    });
    menu.append(item);
  }
  closeToolMenu = openDropdownMenu(button, menu);
}

/** Resolve active session's isolation kind (Bot / Temp) and real display name. */
function activeSessionMeta() {
  const sid = state.activeSessionId || '';
  const sess = (state.sessions || []).find(s => s.id === sid) || null;
  const bot = (state.bots || []).find(b => b.sessionId === sid || (sess?.botId && b.id === sess.botId)) || null;
  const isBot = sess?.sessionKind === 'bot' || sid.startsWith('bot-sess-') || !!bot;
  const isTemp = sess?.sessionKind === 'temp';
  const isIsolated = isBot || isTemp;
  const rawName = isBot
    ? (bot?.name || sess?.name || '')
    : (sess?.name || '');
  const displayName = rawName.trim() || (isIsolated ? t('search.scopeCurrent') : t('search.scopeMain'));
  return { sid, sess, bot, isBot, isTemp, isIsolated, displayName };
}

function effectiveScope() {
  if (convScope || activeSessionMeta().isIsolated) return 'current';
  return selectById('search-scope')?.value || 'current';
}

function syncIsolatedScopeAttr(isolated) {
  for (const id of ['search-overlay', 'search-modal']) {
    const el = document.getElementById(id);
    if (!el) continue;
    if (isolated) el.dataset.isolatedScope = '1';
    else delete el.dataset.isolatedScope;
  }
}

// 会话档（convScope）或 Bot/临时会话恒单会话 ⇒ 无分组形态（与 scope=current 同视）。
const isGrouped = () => !convScope && !activeSessionMeta().isIsolated && (selectById('search-scope')?.value || 'current') === 'all';

// ── Init ───────────────────────────────────────────────────
export function initChatSearch() {
  if (initialized) return;
  initialized = true;

  // v3.2: the tab strip is REBUILT from CONTENT_TABS — the static HTML carries
  // the retired images/pop scaffold, and the strip must stay the single
  // normative tab list (index.html stays untouched; the category set is code-
  // owned). Runs before every binding below reads the nodes.
  buildTabBar();
  mountSourceChips();

  // 媒体直开批: the keyboard-selected media card's focus ring. chat.css is
  // locked this batch (parallel media batches own it), so the one-rule ring
  // rides this inline injection instead — receipt-documented — mirroring the
  // sibling .search-result.active idiom (modal.css): accent border + inset
  // bar in the same rgba(91,127,191,·) family. No new copy, no new tokens.
  if (!document.getElementById('search-media-active-style')) {
    const st = document.createElement('style');
    st.id = 'search-media-active-style';
    st.textContent = '.search-media-card.active{border-color:rgba(91,127,191,.9);' +
      'box-shadow:inset 2px 0 0 rgba(91,127,191,.5),0 0 0 1px rgba(91,127,191,.35);}';
    document.head.appendChild(st);
  }

  // C5 多选批: selection ring for multi-selected cards/rows — same locked-css
  // inline-injection receipt as above; .multi-sel rides the accent family,
  // dashed to stay distinguishable from the roving .active ring.
  if (!document.getElementById('search-multi-sel-style')) {
    const st = document.createElement('style');
    st.id = 'search-multi-sel-style';
    st.textContent = '.search-media-card.multi-sel,.search-result.multi-sel{' +
      'outline:2px dashed rgba(91,127,191,.85);outline-offset:1px;}';
    document.head.appendChild(st);
  }

  // While a friend, group or device conversation is shown in the main area, the header search is that conversation's
  // search (scoped to it); otherwise it is the Agent history search.
  document.getElementById('search-btn')?.addEventListener('click', () => openSearchModal(activeSocialScope()));
  document.getElementById('search-modal-close')?.addEventListener('click', closeSearchModal);
  const resultsEl = document.getElementById('search-results');
  let batchOpen = batchOpenButton;
  if (!batchOpen) {
    const button = document.createElement('button');
    button.type = 'button';
    batchOpen = button;
    batchOpen.id = 'search-open-selected-files';
    batchOpen.className = 'glass-control cfg-btn cfg-btn-sm search-batch-open';
    batchOpen.hidden = true;
    resultsEl?.before(batchOpen);
  }
  batchOpenButton = batchOpen;
  batchOpen.addEventListener('click', openSelectedFilesInCanvas);
  const selectFiles = document.createElement('button');
  selectFiles.id = 'search-select-files';
  selectFiles.type = 'button';
  selectFiles.className = 'glass-control cfg-btn cfg-btn-sm search-batch-open';
  selectFiles.hidden = true;
  batchOpen.before(selectFiles);
  selectFiles.addEventListener('click', () => {
    fileSelectionMode = !fileSelectionMode;
    if (!fileSelectionMode) {
      for (const id of multiSelected) paintMultiClass(id, false);
      resetMulti();
    }
    syncMultiAction();
  });
  const overlay = document.getElementById('search-overlay');
  overlay?.addEventListener('click', (e) => {
    if (e.target === overlay) closeSearchModal();
  });
  // Demoted to a secondary submit (progressive search is primary).
  document.getElementById('search-go')?.addEventListener('click', triggerSearch);

  // Progressive search: typing and filter changes re-search after a 300ms
  // debounce.
  document.getElementById('search-keyword')?.addEventListener('input', scheduleSearch);
  // ⑤ 元素级组字登记：模态键盘契约（capture 阶段）读同一个谓词。
  bindImeGuard(document.getElementById('search-keyword'));
  window.addEventListener('nebflow-session-change', () => {
    cachedSessionList = null;
    cachedSessionListAt = 0;
    searchPageMemCache.clear();
    searchEtagCache.clear();
  });
  for (const id of ['search-scope', 'search-agent', 'search-tool']) {
    document.getElementById(id)?.addEventListener('change', scheduleSearch);
  }

  for (const id of ['search-scope', 'search-agent', 'search-tool']) {
    document.getElementById(id)?.addEventListener('click', event => openToolMenu(event.currentTarget));
  }

  // Category tabs (click). The date tab (now IN the roving enumeration but
  // never a category) toggles the calendar popover instead of switching; its
  // inline × clears the anchor.
  for (const tab of CONTENT_TABS) {
    if (tab === 'date') continue;
    document.getElementById(`search-tab-${tab}`)?.addEventListener('click', () => switchTab(tab));
  }
  document.getElementById('search-tab-date')?.addEventListener('click', (e) => {
    if (!(e.target instanceof Element)) return;
    if (e.target.closest('.search-date-clear')) { e.stopPropagation(); clearAnchor(); return; }
    toggleCalendar();
  });

  // Outside click discards the staged calendar pick (staging-confirm
  // semantics: only OK applies). 手机层滚轮（timeWheel 面板，body 直挂）自带
  // 点外关闭腿 ⇒ 这里只需排除它，避免两套 outside 判定互相打架。
  document.addEventListener('pointerdown', (e) => {
    if (!calOpen || !(e.target instanceof Element)) return;
    const pop = document.getElementById('search-date-popover');
    const tab = document.getElementById('search-tab-date');
    const wheel = document.querySelector('.tw-panel');
    if (pop?.contains(e.target) || tab?.contains(e.target) || wheel?.contains(e.target)) return;
    closeCalendar(false);
  }, true);

  // Keyboard contract, single capture-phase handler active only while the
  // modal is open — also silences background chat shortcuts.
  document.addEventListener('keydown', onModalKeydown, true);

  // Cmd/Ctrl+F opens the modal (Slack mode). Yield to Monaco's own find
  // when a canvas editor has focus, and to the in-file search when a
  // canvas FILE tab is active (code/md/html content search, 2026-10-14) —
  // the chat history search stays the fallback for non-file states.
  document.addEventListener('keydown', (e) => {
    if (!(e.metaKey || e.ctrlKey) || (e.key !== 'f' && e.key !== 'F')) return;
    if (e.target instanceof Element && e.target.closest('.monaco-editor')) return;
    import('./fileSearch.js').then(({ findInActiveTab }) => {
      findInActiveTab().then((handled) => {
        if (!handled && canUseChatSearch()) openSearchModal(activeSocialScope());
      }).catch(() => { if (canUseChatSearch()) openSearchModal(activeSocialScope()); });
    }).catch(() => { if (canUseChatSearch()) openSearchModal(activeSocialScope()); });
    if (canUseChatSearch()) e.preventDefault();
  });

  // Result click — event delegation on the results container
  resultsEl?.addEventListener('click', (e) => {
    if (!(e.target instanceof Element)) return;
    const el = /** @type {HTMLElement|null} */ (e.target.closest('.search-result'));
    if (!el) return;
    const idx = modelKeys.get(el.dataset.key || '');
    const res = idx === undefined ? null : lastResults[idx];
    if (!res) return;
    // C5 多选：Cmd/Ctrl 点选、Shift 范围（批量打开 = Cmd/Ctrl+Enter）。
    if (e.metaKey || e.ctrlKey) { e.preventDefault(); multiToggleAt(idx); return; }
    if (e.shiftKey) { e.preventDefault(); multiRangeTo(idx); return; }
    activateResult(res);
  });
  // Hovering a result clears the keyboard selection — media-grid cards join
  // the same contract (媒体直开批; additive selector, text rows unaffected).
  resultsEl?.addEventListener('mouseover', (e) => {
    if (e.target instanceof Element && e.target.closest('.search-result, .search-media-card')) setActive(-1);
  });

  // Anchor mode: scrolling to the very top loads a NEWER page (after cursor).
  resultsEl?.addEventListener('scroll', () => {
    if (streamMode !== 'anchor' || pageInFlight) return;
    if ((resultsEl?.scrollTop ?? 1) <= 2) loadAfterPages();
  });

  // Anchor dead-zone fallback (design review F-1): the anchored list is born
  // at scrollTop=0, where a wheel-up (or upward touch drag) produces NO
  // scroll event and the listener above never fires - R1's "slide from the
  // anchor day into the next" was unreachable without a down-then-up detour.
  // An upward gesture at the top IS the reached-the-top signal: fire the
  // newer-page load directly.
  resultsEl?.addEventListener('wheel', (e) => {
    if (streamMode !== 'anchor' || pageInFlight) return;
    if (e.deltaY < 0 && (resultsEl?.scrollTop ?? 1) <= 2) loadAfterPages();
  }, { passive: true });
  let anchorTouchY = null;
  resultsEl?.addEventListener('touchstart', (e) => {
    anchorTouchY = e.touches[0]?.clientY ?? null;
  }, { passive: true });
  resultsEl?.addEventListener('touchmove', (e) => {
    if (anchorTouchY === null || streamMode !== 'anchor' || pageInFlight) return;
    // Finger moving down over a topped-out list = user wants newer content.
    const dy = (e.touches[0]?.clientY ?? anchorTouchY) - anchorTouchY;
    if (dy > 12 && (resultsEl?.scrollTop ?? 1) <= 2) loadAfterPages();
  }, { passive: true });

  // Lazy rendering: the sentinel at the list end renders the next batch, and
  // once the rendered batches are exhausted it fires the before-cursor page.
  sentinelObserver = new IntersectionObserver((entries) => {
    if (!entries.some(en => en.isIntersecting)) return;
    onSentinel();
  }, { root: resultsEl, rootMargin: '120px' });
}

// ── Modal open/close ───────────────────────────────────────
/**
 * 会话档装填（3(b)：唯一写点）。`scope = {convId, convName}` ⇒ 只搜该会话；
 * null/缺 convId ⇒ 清档（主对话搜索钮 / 手机搜索页的既有全局形态零变化）。
 * overlay 的 `data-conv-scope` = modal.css 折叠范围/agent select 的判定锚 +
 * QA 断言面。
 * @param {{convId: string, convName?: string}|null} [scope]
 */
function setConvScope(scope) {
  convScope = scope && scope.convId
    ? { id: String(scope.convId), name: String(scope.convName || scope.convId) }
    : null;
  const overlay = document.getElementById('search-overlay');
  if (!overlay) return;
  if (convScope) overlay.dataset.convScope = '1';
  else delete overlay.dataset.convScope;
  // 🔴 内容面同挂（收编批对账）：手机层页面化后 **#search-modal 被移入页面体**
  //（navController overlayFaceByPage.search）——overlay 载体原地留作状态源，但
  // CSS 选择器以载体为锚的后代匹配会随收编断链 ⇒ 落位属性必须**双写**（载体 =
  // QA/桌面 z 档锚；内容面 = 收编后仍跟随面走的样式锚）。
  const modal = document.getElementById('search-modal');
  if (modal) {
    if (convScope) modal.dataset.convScope = '1';
    else delete modal.dataset.convScope;
  }
}

/** 手机层「页面化入口」的会话档暂存（3(b)）：pushPage('search') 没有**参数通道**
 *  （navController `case 'search'` 无参调 openSearchModal()），而手机层 body 级
 *  overlay 在页面世界是 pointer-events:none 的状态载体（mobileLayer.css「遮罩/
 *  指针全退」族）⇒ 直接开面板 = 面可见但点不可交互。profileFace therefore：
 *  stageConvScope(scope) + pushPage('search')，页面激活时 openSearchModal() 在此
 *  **一次性消费**暂存（显式参优先；主入口无暂存 ⇒ 行为与改前逐字一致）。 */
let pendingConvScope = null;

/** 暂存会话档（单发；下一次 openSearchModal() 消费后清零）。 */
export function stageConvScope(scope) {
  pendingConvScope = scope && scope.convId ? scope : null;
}

export function openSearchModal(scope = null) {
  const overlay = document.getElementById('search-overlay');
  if (!overlay) return;
  searchOverlayEl = overlay; // locale 重绘腿的现装缓存（见模块级声明）
  const eff = scope || pendingConvScope || null; // 手机页面化入口的暂存消费（见上）
  pendingConvScope = null;
  setConvScope(eff || null); // 3(b)：会话档先落位（resetSearchState 不清它）
  const isolated = !eff && activeSessionMeta().isIsolated;
  syncIsolatedScopeAttr(isolated);
  // 手机层两件归位（v3.6 裁定② 恒主会话 + search-page-density 批 作者令② 同行化）。
  // Bot/临时会话在桌面端也严格锁定当前会话（隔离）。
  if (isMobileLayer() || isolated) pinScopeToCurrent();
  if (isMobileLayer()) seatSelectFilesInline();
  resetSearchState();   // Spotlight mode: every open is a fresh session
  renderStaticLabels();
  syncTabsUI();
  overlay.classList.add('on');
  // B4：搜索模态入层栈。本壳自己有 capture 键盘契约（onModalKeydown，含 Tab 陷阱），
  // 它先于层栈处理器注册 ⇒ Tab 仍由它独占；层提供的是「栈内身份 + 关闭回焦」。
  pushLayer(overlay, { name: 'search' });
  const kw = inputById('search-keyword');
  if (kw) { kw.value = ''; kw.focus(); }
  triggerSearch();      // open-into-browse: no idle hint state anymore
}

export function closeSearchModal() {
  closeToolMenu();
  // Abort any in-flight search and drop pending work.
  searchSeq++;
  searchAbort?.abort();
  searchAbort = null;
  clearTimeout(debounceTimer);
  cachedSessionList = null;
  cachedSessionListAt = 0;
  searchPageMemCache.clear();
  searchEtagCache.clear();
  syncIsolatedScopeAttr(false);
  if (calOpen) closeCalendar(false);
  sentinelObserver?.disconnect();
  sentinelEl = null;
  // Card bodies in the result list own sandboxed iframes — release their
  // browsing contexts/observers while the modal is closed (the next open
  // re-renders the list from scratch).
  const resultsEl = document.getElementById('search-results');
  if (resultsEl) cleanupCardIframes(resultsEl);
  const ov = document.getElementById('search-overlay');
  if (ov) popLayer(ov); // B4：出栈 + 回焦（同一落点：打开它的按钮）
  ov?.classList.remove('on');
  setConvScope(null); // 3(b)：会话档随面板关闭清档 ⇒ 主对话入口恒全局形态
  document.getElementById('search-btn')?.focus();   // return focus to the opener
}

/** Cancel pending/in-flight work and reset all view dimensions. */
function resetSearchState() {
  searchSeq++;
  searchAbort?.abort();
  searchAbort = null;
  clearTimeout(debounceTimer);
  lastResults = [];
  modelKeys = new Map();
  renderedCount = 0;
  lastTotal = 0;
  activeIndex = -1;
  currentTab = 'all';
  fileSelectionMode = false;
  resetMulti();
  currentSource = '';
  anchorDate = null;
  calStaged = null;
  if (calOpen) closeCalendar(false);
  streamSessions = [];
  streamGroups = [];
  streamMode = 'browse';
  pageInFlight = false;
  searchPager = null;
  searchAllRows = [];
  searchIndexPages = null;
  searchNameById = new Map();
  searchTailEl?.remove();
  searchTailEl = null;
  sentinelObserver?.disconnect();
  sentinelEl = null;
  const resultsEl = document.getElementById('search-results');
  resultsEl?.removeAttribute('data-loading');
  document.getElementById('search-keyword')?.removeAttribute('aria-activedescendant');
}

/** Fill labels/placeholders that depend on the current locale. */
function renderStaticLabels() {
  const defaultScope = (isMobileLayer() || (!convScope && activeSessionMeta().isIsolated)) ? 'current' : 'all';
  setFilterOptions('search-scope', [
    { value: 'current', label: t('search.scopeCurrent') },
    { value: 'all', label: t('search.scopeAll') }
  ], defaultScope);
  setToolOptions([{ value: '', label: t('search.allTypes') }]);
  setFilterOptions('search-agent', [{ value: '', label: t('search.allAgents') }]);
  for (const tab of CONTENT_TABS) {
    const el = document.getElementById(`search-tab-${tab}`);
    if (el) el.textContent = t(TAB_I18N[tab]);
  }
  syncDateTabLabel();
  syncSourceChips();
  // 手机层「选择文件」钮归位（幂等）：语言切换 / 面板重开 / 收编重挂都走这条腿。
  if (isMobileLayer()) seatSelectFilesInline();
  const go = document.getElementById('search-go');
  if (go) go.textContent = t('search.go');
  const status = document.getElementById('search-status');
  if (status) status.textContent = '';
  const results = document.getElementById('search-results');
  if (results) results.setAttribute('aria-label', t('search.title'));
  // Batch-open button label follows the locale too (count re-derived from the
  // live selection; hidden stays untouched while no openable file is picked).
  syncMultiAction();
}

// ── Category tabs ──────────────────────────────────────────
function switchTab(tab) {
  if (tab === currentTab) return;
  currentTab = tab;
  fileSelectionMode = false;
  resetMulti();
  syncTabsUI();
  scheduleSearch();   // keyword is kept; re-run in the new category range
}

/** Sync tab bar visuals + linked control states (tool select, date tab). */
function syncTabsUI() {
  for (const tab of CONTENT_TABS) {
    const el = document.getElementById(`search-tab-${tab}`);
    if (!el) continue;
    const active = tab === currentTab;
    el.classList.toggle('active', active);
    el.setAttribute('aria-selected', active ? 'true' : 'false');
  }
  // Tool select is a fine filter under All; mutually exclusive with the
  // typed categories (images/files/pop), so disable it there.
  const toolSel = selectById('search-tool');
  if (toolSel) {
    const disabled = currentTab !== 'all';
    toolSel.disabled = disabled;
    toolSel.setAttribute('aria-disabled', disabled ? 'true' : 'false');
    toolSel.title = disabled ? t('search.toolDisabledHint') : '';
  }
  // v3.2: no tab disables the date anchor any more — the index derives entry
  // times (nearest earlier row with a ts), so anchoring stays meaningful in
  // every category. (search.dateDisabledInPop's only consumer is gone; the
  // locale key itself stays untouched — it is outside the §6 candidate list.)
  const dateTab = document.getElementById('search-tab-date');
  if (dateTab) {
    dateTab.classList.toggle('active', !!anchorDate);
    dateTab.setAttribute('aria-selected', anchorDate ? 'true' : 'false');
    dateTab.setAttribute('aria-expanded', calOpen ? 'true' : 'false');
  }
  syncDateTabLabel();
  syncSourceChips();
}

/** Date tab label: plain "Date", or the anchor's short date + × clearer. */
function syncDateTabLabel() {
  const dateTab = document.getElementById('search-tab-date');
  if (!dateTab) return;
  if (!anchorDate) {
    dateTab.textContent = t('search.tabDate');
    return;
  }
  const short = new Date(anchorDate.y, anchorDate.m0, anchorDate.d)
    .toLocaleDateString(getLocale(), { month: 'short', day: 'numeric' });
  dateTab.innerHTML =
    `<span class="search-tab-label">${escapeHtml(short)}</span>` +
    `<span class="search-date-clear ds-close-btn" role="button" tabindex="-1" aria-label="${escapeHtml(t('search.dateClear'))}">${nfIconHtml('delete', 12)}</span>`;
}

function clearAnchor() {
  if (!anchorDate) return;
  anchorDate = null;
  syncTabsUI();
  triggerSearch();   // back to the default browse stream (positioned at latest)
}

// ── Calendar popover (date anchor picker) ──────────────────
// 两皮一核（search-page-density 批 2026-11-21 作者令②）：
//   · 桌面 ⇒ 日历弹层（本文件既有的 #search-date-popover，几何/键盘契约零改动）；
//   · 手机层 ⇒ 滚轮（js/timeWheel.js 的 openDate —— **全站唯一滚轮组件单源**，
//     作者令「手机端应使用统一的滑动选择（iOS 风格 wheel picker：年/月/日三列
//     滑动），替换现在的日历+下拉混搭」）。本文件不建第二个滚轮实现
//     （断言 = tests/time-wheel-picker.spec.mjs T1 单源用例）。
function toggleCalendar() {
  if (calOpen) closeCalendar(true);
  else if (isMobileLayer()) openMobileDateWheel();
  else openCalendar();
}

/** 手机层日期滚轮：值域 = [最早命中年, 今天]（搜索的日期锚只定位历史）。
 *  确认 ⇒ 写 anchorDate + 定位检索（与桌面 cal-confirm 同一条落点腿）。
 *
 *  🔴 年列**最小三档**（2026-11-21 证据期实测抓出）：值域原样 = [earliestMessageYear,
 *  今年]，历史集中在一个年度内时（新装/夹具/刚归档的会话）年列只剩 1 个值 ——
 *  环形滚轮于是把同一个「2026」铺成上下三行，读起来像渲染坏了（截图见批证据）。
 *  iOS 惯例：年列恒可回退，取 max(3, 实际跨度) 档。 */
function openMobileDateWheel() {
  const tab = document.getElementById('search-tab-date');
  if (!tab) return;
  const today = new Date();
  const nowIso = `${today.getFullYear()}-${String(today.getMonth() + 1).padStart(2, '0')}-${String(today.getDate()).padStart(2, '0')}`;
  const firstYear = Math.min(earliestMessageYear(), today.getFullYear());
  const minYear = Math.min(firstYear, today.getFullYear() - 2);   // ≥3 档年列
  const minD = new Date(minYear, 0, 1);
  const minIso = `${minD.getFullYear()}-${String(minD.getMonth() + 1).padStart(2, '0')}-01`;
  const cur = anchorDate
    ? `${anchorDate.y}-${String(anchorDate.m0 + 1).padStart(2, '0')}-${String(anchorDate.d).padStart(2, '0')}`
    : nowIso;
  calOpen = true;
  calWheelOpen = true;
  tab.setAttribute('aria-expanded', 'true');
  openDateWheel(/** @type {HTMLElement} */ (tab), {
    date: cur,
    min: minIso,
    max: nowIso,
    onConfirm: ({ date }) => {
      calOpen = false;
      calWheelOpen = false;
      tab.setAttribute('aria-expanded', 'false');
      const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(date || ''));
      if (!m) return;
      anchorDate = { y: Number(m[1]), m0: Number(m[2]) - 1, d: Number(m[3]) };
      syncTabsUI();
      triggerSearch();   // apply the anchor
    },
  });
}

function openCalendar() {
  const pop = document.getElementById('search-date-popover');
  const tab = document.getElementById('search-tab-date');
  if (!pop || !tab) return;
  calPopEl = pop; // locale 重绘腿的现装缓存（见模块级声明）
  const today = new Date();
  const base = anchorDate || { y: today.getFullYear(), m0: today.getMonth(), d: today.getDate() };
  calView = { y: base.y, m0: base.m0 };
  calStaged = anchorDate ? { ...anchorDate } : null;
  calOpen = true;
  renderCalendar(pop);
  positionCalendar(pop, tab);
  pop.hidden = false;
  tab.setAttribute('aria-expanded', 'true');
  // Focus the staged (or today's) day cell, falling back to the OK button.
  const focusTarget = pop.querySelector('.cal-day.cal-selected') ||
    pop.querySelector('.cal-day.cal-today:not([aria-disabled="true"])') ||
    pop.querySelector('.cal-confirm');
  if (focusTarget instanceof HTMLElement) focusTarget.focus();
}

function closeCalendar(refocus) {
  calOpen = false;
  calStaged = null;
  calPopEl = null; // locale 重绘腿缓存同步清档（下一次 openCalendar 现装）
  pillListboxEl?.remove();
  pillListboxEl = null;
  // 手机层滚轮也在这条关闭腿上收（ESC / 关面板 / 点外三处不各写一遍）。
  // 显式传 false：`close(commit)` 是必填参（省略 = TS2554，闸红），false = 取消/不写回
  // ——本腿本来就是「关掉面板」，不是提交。
  if (calWheelOpen) { closeWheel(false); }
  const pop = document.getElementById('search-date-popover');
  if (pop) pop.hidden = true;
  const tab = document.getElementById('search-tab-date');
  tab?.setAttribute('aria-expanded', 'false');
  if (refocus) tab?.focus();
}

/** 滚轮面板是否由本面板打开（timeWheel 的 session 状态不可直接读 ⇒ 本地镜像）。 */
let calWheelOpen = false;

/** Anchor the popover under the Date tab; keep it inside the panel on
 *  narrow layouts (left edge ≥ 12px handled by CSS at ≤768px). Vertical
 *  overflow is handled by #search-modal's overflow:visible (N1: in short
 *  modal states the popover is taller than the modal interior and must
 *  escape the modal's box rather than be clipped by it). */
function positionCalendar(pop, tab) {
  const controls = pop.parentElement;
  if (!controls) return;
  const cRect = controls.getBoundingClientRect();
  const tRect = tab.getBoundingClientRect();
  const tabCenter = tRect.left + tRect.width / 2 - cRect.left;
  const popW = 264;
  let left = tabCenter - popW / 2;
  left = Math.max(12, Math.min(left, cRect.width - popW - 12));
  pop.style.left = `${left}px`;
  pop.style.setProperty('--cal-arrow-left', `${tabCenter - left}px`);
}

/** Earliest year with a loaded timestamped message (year pill lower bound). */
function earliestMessageYear() {
  let min = Infinity;
  for (const s of streamSessions) {
    for (const m of (s.all || [])) {
      if (m.ts > 0) min = Math.min(min, new Date(m.ts).getFullYear());
    }
    for (const m of (s.view || [])) {
      if (m.ts > 0) min = Math.min(min, new Date(m.ts).getFullYear());
    }
  }
  return min === Infinity ? new Date().getFullYear() : min;
}

function renderCalendar(pop) {
  pillListboxEl = null;   // innerHTML rebuild below drops any open listbox
  const locale = getLocale();
  const weekStart = locale.startsWith('zh') ? 1 : 0;   // zh: Monday-first
  const now = new Date();
  const today = { y: now.getFullYear(), m0: now.getMonth(), d: now.getDate() };

  // Weekday header via Intl (no i18n keys per spec §5.2).
  const weekdays = Array.from({ length: 7 }, (_, i) =>
    new Date(2024, 0, 7 + weekStart + i).toLocaleDateString(locale, { weekday: 'narrow' }));

  const first = new Date(calView.y, calView.m0, 1);
  const offset = (first.getDay() - weekStart + 7) % 7;
  const dim = new Date(calView.y, calView.m0 + 1, 0).getDate();
  const isFuture = (y, m0, d) =>
    new Date(y, m0, d).getTime() > new Date(today.y, today.m0, today.d).getTime();

  let grid = '';
  for (let i = 0; i < offset; i++) grid += '<span></span>';   // no邻月 cells
  for (let d = 1; d <= dim; d++) {
    const cls = ['cal-day'];
    if (d === today.d && calView.m0 === today.m0 && calView.y === today.y) cls.push('cal-today');
    const staged = calStaged && calStaged.y === calView.y && calStaged.m0 === calView.m0 && calStaged.d === d;
    if (staged) cls.push('cal-selected');
    const fut = isFuture(calView.y, calView.m0, d);
    grid += `<button type="button" class="${cls.join(' ')}" role="gridcell" data-y="${calView.y}" data-m0="${calView.m0}" data-d="${d}"${fut ? ' aria-disabled="true"' : ''}>${d}</button>`;
  }

  const monthLabel = new Date(calView.y, calView.m0, 1).toLocaleDateString(locale, { month: 'short' });
  const yearLabel = locale.startsWith('zh') ? `${calView.y}年` : `${calView.y}`;
  const monthPill = locale.startsWith('zh') ? `${calView.m0 + 1}月` : monthLabel;

  pop.innerHTML =
    `<div class="cal-head">` +
      `<span class="cal-title">${escapeHtml(t('search.datePickTitle'))}</span>` +
      `<span class="cal-pills">` +
        `<button type="button" class="cal-pill glass-control" data-pill="year" aria-haspopup="listbox">${escapeHtml(yearLabel)} ▾</button>` +
        `<button type="button" class="cal-pill glass-control" data-pill="month" aria-haspopup="listbox">${escapeHtml(monthPill)} ▾</button>` +
      `</span>` +
    `</div>` +
    `<div class="cal-weekdays">${weekdays.map(w => `<span>${escapeHtml(w)}</span>`).join('')}</div>` +
    `<div class="cal-grid" role="grid">${grid}</div>` +
    `<div class="cal-foot">` +
      (anchorDate ? `<button type="button" class="cal-clear">${escapeHtml(t('search.dateClear'))}</button>` : '') +
      `<span class="cal-spacer"></span>` +
      `<button type="button" class="cal-cancel">${escapeHtml(t('search.dateCancel'))}</button>` +
      `<button type="button" class="cal-confirm glass-control cfg-btn cfg-btn-sm">${escapeHtml(t('search.dateConfirm'))}</button>` +
    `</div>`;
  pop.setAttribute('aria-label', t('search.datePickTitle'));

  pop.querySelectorAll('.cal-day').forEach(btn => {
    btn.addEventListener('click', () => {
      if (btn.getAttribute('aria-disabled') === 'true') return;   // future days inert
      calStaged = { y: +btn.dataset.y, m0: +btn.dataset.m0, d: +btn.dataset.d };
      pop.querySelectorAll('.cal-day.cal-selected').forEach(el => el.classList.remove('cal-selected'));
      btn.classList.add('cal-selected');
    });
  });
  pop.querySelector('.cal-cancel')?.addEventListener('click', () => closeCalendar(true));
  pop.querySelector('.cal-confirm')?.addEventListener('click', () => {
    if (calStaged) {
      anchorDate = { ...calStaged };
      syncTabsUI();
      closeCalendar(true);
      triggerSearch();   // apply the anchor
    } else {
      closeCalendar(true);
    }
  });
  pop.querySelector('.cal-clear')?.addEventListener('click', () => {
    closeCalendar(false);
    clearAnchor();
  });
  pop.querySelectorAll('.cal-pill').forEach(pill => {
    pill.addEventListener('click', (e) => {
      e.stopPropagation();
      openPillListbox(/** @type {HTMLElement} */ (pill), pop);
    });
  });
}

/** Small glass listbox for the year/month pills. */
function openPillListbox(pill, pop) {
  pillListboxEl?.remove();
  pillListboxEl = null;
  const kind = pill.dataset.pill;
  const locale = getLocale();
  const now = new Date();
  const box = document.createElement('div');
  box.className = 'cal-pill-listbox';
  box.setAttribute('role', 'listbox');

  if (kind === 'year') {
    const minY = earliestMessageYear();
    for (let y = now.getFullYear(); y >= minY; y--) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'cal-pill-option' + (y === calView.y ? ' active' : '');
      b.setAttribute('role', 'option');
      b.textContent = locale.startsWith('zh') ? `${y}年` : `${y}`;
      b.addEventListener('click', () => {
        calView.y = y;
        renderCalendar(pop);
      });
      box.appendChild(b);
    }
  } else {
    for (let m0 = 0; m0 < 12; m0++) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'cal-pill-option' + (m0 === calView.m0 ? ' active' : '');
      b.setAttribute('role', 'option');
      b.textContent = locale.startsWith('zh')
        ? `${m0 + 1}月`
        : new Date(2000, m0, 1).toLocaleDateString(locale, { month: 'short' });
      b.addEventListener('click', () => {
        calView.m0 = m0;
        renderCalendar(pop);
      });
      box.appendChild(b);
    }
  }
  const pRect = pill.getBoundingClientRect();
  const popRect = pop.getBoundingClientRect();
  box.style.left = `${pRect.left - popRect.left}px`;
  box.style.top = `${pRect.bottom - popRect.top + 4}px`;
  pop.appendChild(box);
  pillListboxEl = box;
}

// ── Keyboard contract ──────────────────────────────────────
function onModalKeydown(e) {
  const overlay = document.getElementById('search-overlay');
  if (!overlay?.classList.contains('on')) return;
  const expandedFilter = /** @type {HTMLElement|null} */ (document.querySelector('.search-filters [aria-expanded="true"]'));
  if (expandedFilter) {
    if (e.key === 'Escape') { e.preventDefault(); e.stopImmediatePropagation(); closeToolMenu(); expandedFilter.focus(); }
    return;
  }
  // ⑤ 收归：单一谓词（元素级 dataset 兜底 + 事件级 isComposing/keyCode 229）。
  if (isImeComposing(e, e.target instanceof HTMLElement ? e.target : null)) return;

  const modal = document.getElementById('search-modal');
  const ae = document.activeElement;
  // Native keyboard behavior wins inside selects.
  const inNativeControl = !!(ae && modal?.contains(ae) && ae.tagName === 'SELECT');
  const onTab = !!(ae instanceof Element && ae.classList?.contains('search-tab'));

  // C5 全选本组：Cmd/Ctrl+A（输入框内让原生全选文本）。
  if ((e.metaKey || e.ctrlKey) && (e.key === 'a' || e.key === 'A')) {
    if (ae && (ae.tagName === 'INPUT' || ae.tagName === 'TEXTAREA')) return;
    e.preventDefault();
    e.stopImmediatePropagation();
    multiSelectAll();
    return;
  }

  switch (e.key) {
    case 'Escape': {
      e.preventDefault();
      e.stopImmediatePropagation();
      // Three-stage Esc: ① calendar popover → close it only; ② keyword →
      // clear back to the browse state (tab and date anchor are navigation
      // state, NOT input content - both are kept); ③ otherwise close.
      if (calOpen) { closeCalendar(true); return; }
      const kw = inputById('search-keyword');
      if (kw && kw.value) {
        kw.value = '';
        triggerSearch();
      } else {
        closeSearchModal();
      }
      return;
    }
    case 'Enter': {
      // Buttons and selects keep their native Enter behavior.
      if (inNativeControl || ae?.tagName === 'BUTTON') return;
      e.preventDefault();
      e.stopImmediatePropagation();
      // C5 批量打开：Cmd/Ctrl+Enter 且选择集非空 ⇒ 逐条走既有激活路由。
      if ((e.metaKey || e.ctrlKey) && multiSelected.size > 0) {
        openMultiSelected();
        return;
      }
      if (activeIndex >= 0 && lastResults[activeIndex]) {
        // 媒体直开批: under the typed grid tabs the roving selection walks
        // media cards — Enter runs the SAME activation a card click does.
        if (MEDIA_TABS.includes(currentTab)) activateMediaEntry(lastResults[activeIndex]);
        else activateResult(lastResults[activeIndex]);
      }
      return;
    }
    case 'ArrowLeft':
    case 'ArrowRight': {
      // APG tabs pattern: ←/→ roves among the four content tabs (the Date
      // action button is deliberately outside the arrow sequence).
      if (!onTab) {
        e.stopImmediatePropagation();
        return;
      }
      e.preventDefault();
      e.stopImmediatePropagation();
      const idx = CONTENT_TABS.findIndex(tb => ae.id === `search-tab-${tb}`);
      if (idx === -1) return;
      const next = (idx + (e.key === 'ArrowRight' ? 1 : -1) + CONTENT_TABS.length) % CONTENT_TABS.length;
      const el = document.getElementById(`search-tab-${CONTENT_TABS[next]}`);
      el?.focus();
      switchTab(CONTENT_TABS[next]);   // automatic activation
      return;
    }
    case 'Home':
    case 'End': {
      if (!onTab) { e.stopImmediatePropagation(); return; }
      e.preventDefault();
      e.stopImmediatePropagation();
      const tab = e.key === 'Home' ? CONTENT_TABS[0] : CONTENT_TABS[CONTENT_TABS.length - 1];
      document.getElementById(`search-tab-${tab}`)?.focus();
      switchTab(tab);
      return;
    }
    case 'ArrowDown':
    case 'ArrowUp':
    case 'PageDown':
    case 'PageUp': {
      if (inNativeControl || onTab || calOpen) return;
      e.preventDefault();
      e.stopImmediatePropagation();
      const isPage = e.key === 'PageDown' || e.key === 'PageUp';
      const delta = e.key === 'ArrowDown' ? 1 : e.key === 'ArrowUp' ? -1
        : e.key === 'PageDown' ? PAGE_JUMP : -PAGE_JUMP;
      moveActive(delta, isPage);
      return;
    }
    case 'Tab':
      e.stopImmediatePropagation();
      trapFocus(e);
      return;
    default:
      // Silence background chat shortcuts while the modal is open.
      e.stopImmediatePropagation();
  }
}

/** Move the keyboard selection within the RENDERED results. */
function moveActive(delta, clamp) {
  const n = renderedCount;
  if (!n) return;
  let i = activeIndex;
  if (i < 0) i = delta > 0 ? 0 : n - 1;
  else if (clamp) i = Math.max(0, Math.min(n - 1, i + delta));
  else i = (i + delta + n) % n;
  setActive(i, true);
}

/** Apply (i >= 0) or clear (i < 0) the keyboard-selected result. Works over
 *  BOTH row faces — result rows AND media-grid cards (媒体直开批: the cards
 *  join the roving enumeration; the media-card selector in the clear step is
 *  additive, text rows never match it). */
function setActive(i, scroll = false) {
  const resultsEl = document.getElementById('search-results');
  if (!resultsEl) return;
  const prev = /** @type {HTMLElement|null} */ (resultsEl.querySelector('.search-result.active, .search-media-card.active'));
  if (prev) {
    prev.classList.remove('active');
    if (!resultsEl.hasAttribute('aria-multiselectable')) prev.setAttribute('aria-selected', 'false');
    prev.tabIndex = -1;
  }
  activeIndex = i;
  const kw = inputById('search-keyword');
  if (i < 0) { kw?.removeAttribute('aria-activedescendant'); return; }
  const item = lastResults[i];
  if (!item) return;
  const el = /** @type {HTMLElement|null} */ (resultsEl.querySelector(`[data-key="${CSS.escape(item.key || item.id || '')}"]`));
  if (!el) return;
  el.classList.add('active');
  el.setAttribute('aria-selected', resultsEl.hasAttribute('aria-multiselectable') ? String(multiSelected.has(selIdOf(item))) : 'true');
  el.tabIndex = 0;
  kw?.setAttribute('aria-activedescendant', el.id);
  if (scroll) el.scrollIntoView({ block: 'nearest' });
}

/** Focus trap: Tab/Shift+Tab cycle inside the modal (or inside the open
 *  calendar popover / 手机层日期滚轮), never escaping to the background chat area. */
function trapFocus(e) {
  // 手机层滚轮 = timeWheel 面板（body 直挂，自带 spinbutton 键盘契约与 ESC 收场）
  // ⇒ calOpen 且滚轮在场时把焦点圈收在它身上。
  const wheel = /** @type {HTMLElement|null} */ (document.querySelector('.tw-panel.in'));
  const scope = wheel || (calOpen
    ? document.getElementById('search-date-popover')
    : document.getElementById('search-modal'));
  if (!scope) return;
  const focusables = /** @type {HTMLElement[]} */ ([...scope.querySelectorAll('button, input, select, [tabindex="0"]')])
    .filter(el => !(/** @type {HTMLButtonElement} */ (el).disabled) &&
      el.getAttribute('aria-disabled') !== 'true' && el.offsetParent !== null &&
      !el.classList.contains('search-date-clear'));
  if (!focusables.length) return;
  const first = focusables[0];
  const last = focusables[focusables.length - 1];
  const ae = document.activeElement;
  if (e.shiftKey) {
    if (ae === first || !scope.contains(ae)) { e.preventDefault(); last.focus(); }
  } else if (ae === last || !scope.contains(ae)) {
    e.preventDefault();
    first.focus();
  }
}

// ── Progressive search scheduling ──────────────────────────
/** 导出缝（mobile-secondary-screens 实施批）：手机层角色筛选 change 后走同一
 *  去抖调度（与 scope/tool select 的 change 监听同一条路径）；桌面调用面零变化。 */
export function scheduleSearch() {
  clearTimeout(debounceTimer);
  debounceTimer = setTimeout(triggerSearch, DEBOUNCE_MS);
}

/** Mode dispatch: keyword non-empty → v2.1 one-shot search; keyword empty →
 *  browse/anchor stream. The date anchor never filters - it only positions. */
function triggerSearch() {
  const kw = (inputById('search-keyword')?.value || '').trim();
  if (kw) runSearch();
  else runStream();
}

// ── Data fetching ──────────────────────────────────────────
function authHeaders() {
  const tok = localStorage.getItem(key('token')) || '';
  return tok ? { Authorization: `Bearer ${tok}` } : {};
}

// A tunnel budget applies to all requests, so remember its cooldown across
// tab changes and retries. Abort superseded searches instead of waking them.
let searchRateLimitUntil = 0;
async function searchFetch(url, options = {}) {
  const wait = Math.max(0, searchRateLimitUntil - Date.now());
  if (wait) await new Promise((resolve, reject) => {
    const signal = options.signal;
    if (signal?.aborted) { reject(new DOMException('Aborted', 'AbortError')); return; }
    const timer = setTimeout(() => { signal?.removeEventListener('abort', abort); resolve(); }, wait);
    function abort() { clearTimeout(timer); reject(new DOMException('Aborted', 'AbortError')); }
    signal?.addEventListener('abort', abort, { once: true });
  });
  const response = await fetch(url, options);
  if (response.status === 429) {
    const header = response.headers.get('Retry-After');
    const seconds = header && /^\d+$/.test(header) ? Number(header) : 60;
    const delay = Math.min(3600, Math.max(1, seconds));
    searchRateLimitUntil = Math.max(searchRateLimitUntil, Date.now() + delay * 1000);
    const error = new Error(`请求过于频繁，请等待 ${delay} 秒后重试`);
    error.name = 'SearchRateLimitError';
    throw error;
  }
  return response;
}

async function fetchSessionList(signal) {
  if (cachedSessionList && (Date.now() - cachedSessionListAt) < SESSION_LIST_TTL_MS) {
    return cachedSessionList;
  }
  // includeUnindexed=1：会话搜索范围收窄批（2026-11-01，作者 17:29 令）之后，
  // 服务端只回**主会话**（索引会话 ∪ 盘上主会话；后台 agent 族 delegate/subtask/
  // subagent/workflow/node/dispatcher/external/dag 一条不回——判据单点 =
  // nebflow.shared.SessionScope）。范围收口在服务端数据源层（+ 索引库
  // /api/search/chat 同判据），所以本文件与手机层、搜索浮钮等所有入口**零过滤
  // 代码**即自动一致；禁在前端追加事后剔除。
  const resp = await searchFetch('/api/sessions?includeUnindexed=1', { headers: authHeaders(), signal });
  if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
  const data = await resp.json();
  cachedSessionList = data.sessions || [];
  cachedSessionListAt = Date.now();
  return cachedSessionList;
}

/**
 * History fetch with the v3.1 cursor contract: before/after are epoch ms
 * ('before' inclusive), limit the page size. The backend ignores unknown
 * params today and returns the full history; pages are sliced client-side.
 * @param {string} sessionId
 * @param {AbortSignal} [signal]
 * @param {{before?:number, after?:number, limit?:number, latest?:boolean}} [cursor]
 */
async function fetchHistory(sessionId, signal, cursor = {}) {
  const params = new URLSearchParams();
  if (cursor.before != null) params.set('before', String(cursor.before));
  if (cursor.after != null) params.set('after', String(cursor.after));
  if (cursor.limit != null) params.set('limit', String(cursor.limit));
  if (cursor.latest) params.set('latest', 'true');
  const qs = params.toString();
  const resp = await searchFetch(
    `/api/sessions/${encodeURIComponent(sessionId)}/history${qs ? `?${qs}` : ''}`,
    { headers: authHeaders(), signal });
  // 2026-10-20 搜索空结果修复批：非 2xx 不再吞成 [] —— 中继隧道抖动窗（实测
  // 2026-10-20 16:50 隧道断连，28 条在途 portal http cycle 同时 "Output closed"，
  // 控制台收 502/504/截断体）曾把 fetchHistory 吞成 [] ⇒ 搜索面假装「0 条结果」，
  // 传输故障与真空数据不可分辨（作者报障「搜消息记录零结果」的机制）。
  //   · 404 = 会话已删 ⇒ 合法空（scope=all 扫 6345 会话时单会话消失不炸全队）；
  //   · 其余非 2xx ⇒ 抛（fetchSessionList 同律）⇒ runSearch/
  //     runStream 既有 catch ⇒ showError 渲染「加载失败: … + 重试」钮；
  //   · 2xx 但体损坏（messages 缺失/非数组 = 截断体）⇒ 同样抛。
  if (resp.status === 404) return cursor.latest ? { messages: [], total: 0, latestApplied: true } : [];
  if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
  const data = await resp.json().catch((e) => {
    if (e && e.name === 'AbortError') throw e;
    return null;
  });
  if (!data || !Array.isArray(data.messages)) throw new Error('malformed history payload');
  return cursor.latest ? { messages: data.messages, total: data.total, latestApplied: data.latestApplied === true } : data.messages;
}

// ── 会话消息源（3(b) 会话内独立搜索批 2026-11-06）──────────────────────────
// 好友/群会话的消息**不住** agent 会话 history 里——唯一取数点 = friendsApi 的
// `getMessages`（`GET /api/conversations/{id}/messages`，id-keyset 前向分页，
// 服务端 clamp 1..200）。动态 import：chatSearch 不新增对 friendsApi 的静态边
// （静态图闸 check-circular 的既有形态；运行期才需要）。
//
// 适配纪律：wire 行 `{id, senderId, kind, body, createdAt, attachments?}` →
// UiMessage 形 `{type, text, timestamp, attachments}`，让 normalizeMessage /
// indexMedia / buildView **零改动**复用（单一渲染管线，禁第二套归一化）：
//   · type 恒 'user' —— 人类会话两条腿都是人，kind 徽标只有 user|agent|ai|tool
//     四档，对方标 ai/agent 是撒谎 ⇒ 全部按「用户」档（方向信息由会话窗本面承载，
//     搜索行不再重复一套方向词汇）；
//   · 附件类型由**名字**判（messages.js mediaFaceKindOf 同判据：图片/视频扩展名
//     ⇒ image/video，其余 file）——wire 行没有独立类型字段，名字就是判据；
//     判据本身走 popMediaIndex.mediaKindOf 单点（2026-12-05 媒体类型误判批：裸按
//     扩展名会把 `<inline image/jpeg>` 这类**历史占位文本**判成「无扩展名 ⇒ 文件」，
//     也会漏掉 `vp-…-image` 这类网关名 —— 占位形态与词形由那个单点认）。
//   · timestamp = createdAt 的 epoch ms（ISO/数字都吃；解析不动 = 0，排序面兜底）。
function convRowToUiMessage(m) {
  const ts = Date.parse(m && m.createdAt);
  const atts = (Array.isArray(m && m.attachments) ? m.attachments : []).map((a) => {
    const name = String((a && a.name) || '');
    const type = mediaKindOf(name, (a && (a.mime || a.type)) || '') || 'file';
    return { type, name };
  }).filter((a) => a.type === 'image' || a.type === 'video' || a.name);
  // 🔴 wire id 必须随行透传（normalizeConv 把 ord 换回真实消息 id 的数据源）——
  // 会话窗跳转缝 revealMessage 认的是 `data-message-id`（= wire id），丢了 id
  // 就只能落回数组下标 ⇒ 跳转永不命中。
  return { id: m && m.id, type: 'user', text: String((m && m.body) || ''), timestamp: Number.isFinite(ts) ? ts : 0, attachments: atts };
}

/** 会话行名判据已上收 popMediaIndex.mediaKindOf（2026-12-05 媒体类型误判批）——
 *  旧的本地两把刷子（CONV_IMG_RE / CONV_VID_RE + isImage/isVideoAttachmentName）
 *  是「按扩展名裸判」的第三份拷贝，判不到占位名与网关名，已整件退役。 */

/**
 * 全量拉一个会话的消息（升序），翻页到尽（50×200=10000 行硬顶——单会话检索
 * 足够；到顶即停）。非 2xx 由 friendsApi req() 抛 ⇒ runStream/runSearch 既有
 * catch ⇒ showError 渲染失败态（与 fetchHistory 同律）。
 * @param {string} conversationId
 * @param {AbortSignal} [_signal] 占位（friendsApi req 无信号位；seq 守卫弃陈旧跑）
 * @returns {Promise<any[]>} UiMessage 形数组（文档序）
 */
async function fetchConvHistory(conversationId, _signal) {
  const api = await import('./friendsApi.js');
  const out = [];
  let after = 0;
  const LIMIT = 200;
  for (let page = 0; page < 50; page++) {
    const batch = await api.getMessages(conversationId, { after, limit: LIMIT });
    if (!Array.isArray(batch)) throw new Error('malformed conversation payload');
    out.push(...batch.map(convRowToUiMessage));
    if (batch.length < LIMIT) break;
    const next = Number(batch[batch.length - 1] && batch[batch.length - 1].id);
    if (!Number.isFinite(next) || next <= after) break; // id 不前进 ⇒ 防死循环
    after = next;
  }
  return out;
}

/**
 * 会话档归一（normalizeAll 的 conv 包装）：归一后把每行的 `ord` 换回**真实消息
 * id**——normalizeMessage 的 ord = 数组下标，而会话窗跳转缝（messages.revealMessage）
 * 认的是 `data-message-id`（= wire id）。适配器 1:1 保序（convRowToUiMessage 恒
 * 产出非空行 ⇒ norm.all 与 raw 同长同序），长度不齐 = 适配器回归 ⇒ 保下标不换
 * （fail-safe，宁可用下标也不贴错 id）。
 */
function normalizeConv(raw, meta) {
  const norm = normalizeAll(raw, meta);
  if (norm.all.length === raw.length) {
    norm.all.forEach((n, i) => { n.ord = Number(raw[i] && raw[i].id) || n.ord; });
  }
  return norm;
}

/** Run async tasks with a concurrency limit. */
async function mapLimit(items, limit, fn, onProgress) {
  const out = [];
  let idx = 0;
  let done = 0;
  async function worker() {
    while (idx < items.length) {
      const item = items[idx++];
      out.push(await fn(item));
      done++;
      onProgress?.(done, items.length);
    }
  }
  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, worker));
  return out;
}

// ── Message normalization ──────────────────────────────────
/**
 * Message-source classification — THE single point (author ruling 2026-09-19,
 * "检索分类粒度": 「用户消息」= the author's own input ONLY; the agent-produced
 * blue bubble is its own class). Every consumer — the filters/badges/counts
 * below AND the result rows' kind badges — derives from this one
 * function; never re-map UiMessage.type to a kind anywhere else.
 *
 *   - 'user'  ⇔ type === 'user' ∧ injected !== true
 *               Real input by the author (also: the recorded answer on an
 *               askUser card). UiMessage.User's encoder writes `injected` ONLY
 *               when true (shared/protocol.scala) ⇒ a MISSING key means a real
 *               user row, which is why pre-field legacy history rows stay
 *               'user' as well.
 *   - 'agent' ⇔ type === 'user' ∧ injected === true
 *               Agent-produced injected row (node result / mail / deviceMail /
 *               task / dispatch / background …) rendered as a blue bubble.
 *               Same divider the history readers already use: persistence.js
 *               skips `injected` rows when it scans for the author's real
 *               answer, and turnGroup.js renders them as `.bubble.injected` —
 *               an injected row is NOT a user message.
 *   - 'ai'    ⇔ type ∈ {ai, agent, ask} — the raw `agent` TYPE is an assistant
 *               message; it is NOT the `agent` KIND above.
 *   - 'tool'  ⇔ type === 'tool'. Everything else (system / askUser /
 *               askPermission …) is not searchable → null.
 * @param {any} m raw UiMessage (see shared/protocol.scala UiMessage encoder)
 * @returns {'user'|'agent'|'ai'|'tool'|null}
 */
export function messageKind(m) {
  switch (m?.type) {
    case 'user':
      return m.injected === true ? 'agent' : 'user';
    case 'ai':
    case 'agent':
    case 'ask':
      return 'ai';
    case 'tool':
      return 'tool';
    default:
      return null;
  }
}

// Extract searchable plain text per UiMessage type (see shared/protocol.scala
// UiMessage encoder for the JSON shape). Attachment names are merged into the
// searchable text so the Images/Files categories can be keyword-hit by
// filename (spec §6.1); attachments render as text only, never inline images.
// The row's `kind` always comes from messageKind() — the switch below only
// picks the text/attachment shape per raw type.
function normalizeMessage(m, ord) {
  const kind = messageKind(m);
  if (kind === null) return null; // system/askUser/askPermission etc. are not searchable
  switch (m.type) {
    case 'user': {
      const attachments = (Array.isArray(m.attachments) ? m.attachments : [])
        .map(a => ({ type: a?.type || '', name: a?.name || '' }))
        .filter(a => a.type || a.name);
      const attText = attachments.map(a => `📎 ${a.name}`).filter(s => s.trim().length > 2).join('\n');
      return {
        kind, ord, attachments,
        text: (m.text || '') + (attText ? `\n${attText}` : ''),
        ts: m.timestamp || 0,
      };
    }
    case 'ai':
      return { kind, ord, attachments: [], text: (m.text || '') + (m.thinking ? '\n' + m.thinking : ''), ts: m.timestamp || 0 };
    case 'tool':
      return {
        kind, ord, attachments: [],
        tool: m.label || '',
        input: m.input,   // raw tool input (JSON string) — Pop artifacts parse from it
        text: [m.summary, m.input, m.content].filter(Boolean).join('\n'),
        // Raw segments kept separately (#41): the chat DOM localizes tool
        // labels/summaries, so jump-by-text must also carry the unlocalized
        // content/summary through to the jump site to survive locale swaps.
        summary: m.summary || '',
        content: m.content || '',
        ts: 0,
      };
    case 'agent':
      return { kind, ord, attachments: [], text: m.text || '', ts: 0 };
    case 'ask':
      return { kind, ord, attachments: [], text: [m.question, m.answer].filter(Boolean).join('\n'), ts: 0 };
    default:
      return null; // unreachable — messageKind() already gated the raw type
  }
}

// ── Filters (category tab × tool select) ───────────────────
/** v3.2: typed tabs read the UNIFIED INDEX — membership is the message's own
 *  entry types, so user attachments and LLM Pop content land in the same
 *  categories (the standalone Pop tab and its tool-name test are retired;
 *  legacy payload-less rows are covered by the index's degrade path). */
function matchesTab(m) {
  const entries = m.mediaEntries || [];
  switch (currentTab) {
    case 'media': return entries.some(e => e.type === 'image' || e.type === 'video');
    case 'files': return entries.some(e => e.type === 'file');
    case 'links': return entries.some(e => e.type === 'link');
    default: return true;
  }
}

function matchesTool(m, toolSel) {
  if (toolSel === '__any__') return m.kind === 'tool';
  if (toolSel) return m.kind === 'tool' && cleanToolName(m.tool) === toolSel;
  return true;
}

/** Tool select only applies under the All tab (disabled elsewhere). */
function activeToolFilter() {
  return currentTab === 'all' ? (selectById('search-tool')?.value || '') : '';
}

/** 来源筛选（search-page-density 批 2026-11-21 作者令①②）：来源 chips 是**唯一**
 *  来源筛选点。原手机层角色 select（`#mh-search-kind`：全部来源/用户/助手/AI）
 *  与 chips 行功能重复，整件退役 —— 档值随之从 window.__mhSearchKind 缝收回到
 *  本模块的 `currentSource`（chips 本来就有的那一份状态，零第二状态点）。
 *  词表 = chips 三档：'' 全部来源（不筛）/ 'user' 用户行 / 'agent' 助手行。
 *  行级映射：用户 ⇒ m.kind==='user'；助手 ⇒ m.kind==='ai'（messageKind 把
 *  ai/agent/ask 三型归一为 'ai'，显示名就是「助手」）。
 *  生效范围 = chips 在场（sourceChipsVisible）：手机层恒在场；桌面只在类型网格档
 *  在场 ⇒ 桌面「全部」档仍由 scope/agent/tool 三枚 select 负责，零行为漂移。 */
function matchesSource(m) {
  if (!sourceFilterActive()) return true;
  return currentSource === 'user' ? m.kind === 'user' : m.kind === 'ai';
}

/** chips 在场判据（= 来源筛选可用判据）。 */
function sourceChipsVisible() {
  return isMobileLayer() || MEDIA_TABS.includes(currentTab) || (!convScope && activeSessionMeta().isIsolated);
}

/** 来源筛选正在改变结果集（chips 在场且选了具体档）。 */
function sourceFilterActive() {
  return !!currentSource && sourceChipsVisible();
}

/** 手机层判据：`body.mobile-layer` 是手机层唯一开关（样式面同源）。 */
function isMobileLayer() {
  return document.body.classList.contains('mobile-layer');
}

/** Filtered + display-sorted view: timestamped newest-first, untimestamped
 *  (ts=0: tool/ask/agent) last by reverse document order. */
function buildView(all) {
  const toolSel = activeToolFilter();
  const arr = all.filter(m => matchesTab(m) && matchesTool(m, toolSel) && matchesSource(m));
  arr.sort((a, b) => ((b.ts || 0) - (a.ts || 0)) || (b.ord - a.ord));
  return arr;
}

/** Normalize one session's raw history: the message view (searchable rows)
 *  PLUS the unified media index over the SAME array (popMediaIndex.js). Each
 *  normalized message carries its own entries on `.mediaEntries` (the typed
 *  tabs' message-level membership), and the session's full entry list comes
 *  back for the media grid. */
function normalizeAll(raw, meta) {
  const all = [];
  raw.forEach((m, i) => {
    const n = normalizeMessage(m, i);
    if (n) all.push(n);
  });
  const entries = indexMedia(raw, meta || {});
  const byOrd = new Map();
  for (const e of entries) {
    if (!byOrd.has(e.msgOrd)) byOrd.set(e.msgOrd, []);
    byOrd.get(e.msgOrd).push(e);
  }
  for (const n of all) n.mediaEntries = byOrd.get(n.ord) || [];
  return { all, entries };
}

/** End-of-day (23:59:59.999 local) epoch ms for an anchor date. */
function anchorEndTs(a) {
  return new Date(a.y, a.m0, a.d, 23, 59, 59, 999).getTime();
}

// A deadline covers the entire operation, including fallback and response bodies.
// Invalidate the sequence before aborting: even a non-cooperative request cannot
// overwrite the timeout error when it eventually completes.
function searchDeadline(ac, seq, statusEl, resultsEl) {
  return setTimeout(() => {
    if (seq !== searchSeq) return;
    ++searchSeq;
    ac.abort();
    resultsEl.removeAttribute('data-loading');
    showError(statusEl, new Error(t('search.timeout')));
  }, SEARCH_TIMEOUT_MS);
}

// ── Stream mode (browse / anchor) ──────────────────────────
async function runStream() {
  const mySeq = ++searchSeq;
  searchAbort?.abort();
  const ac = new AbortController();
  searchAbort = ac;

  const scope = effectiveScope();
  const agentSel = selectById('search-agent')?.value || '';
  const statusEl = document.getElementById('search-status');
  const resultsEl = document.getElementById('search-results');
  if (!statusEl || !resultsEl) return;

  streamMode = anchorDate ? 'anchor' : 'browse';
  resultsEl.dataset.loading = 'true';
  statusEl.textContent = t('search.searching');
  const deadline = searchDeadline(ac, mySeq, statusEl, resultsEl);

  try {
    if (!convScope && SEARCH_API_ENABLED) {
      const anchorEnd = anchorDate ? anchorEndTs(anchorDate) : null;
      const handled = await runSearchIndex('', scope, agentSel, ac, mySeq, statusEl, resultsEl, anchorEnd);
      if (handled) return;
    }
    let sessions;
    if (convScope) {
      // 3(b)：会话档 = 只搜当前会话（scope 隔离）。数据源 = 会话消息 API
      // （fetchConvHistory 适配），agent 会话清单完全不进视野。
      sessions = [{ id: convScope.id, name: convScope.name, convSource: true }];
    } else if (scope === 'current') {
      const sid = state.activeSessionId;
      if (!sid) {
        if (mySeq !== searchSeq) return;
        resultsEl.removeAttribute('data-loading');
        clearResults(resultsEl);
        resultsEl.innerHTML = `<div class="search-hint">${escapeHtml(t('search.emptyCategory'))}</div>`;
        statusEl.textContent = t('search.noSession');
        streamSessions = [];
        lastResults = [];
        renderedCount = 0;
        lastTotal = 0;
        return;
      }
      const meta = activeSessionMeta();
      sessions = [{ id: sid, name: meta.displayName }];
    } else {
      sessions = await fetchSessionList(ac.signal);
      if (mySeq === searchSeq) populateAgentFilter(sessions, agentSel);
      if (agentSel) sessions = sessions.filter(s => agentNameOf(s) === agentSel);
    }

    const anchorEnd = anchorDate ? anchorEndTs(anchorDate) : null;
    const showProgress = sessions.length > 1;
    const perSession = await mapLimit(sessions, FETCH_CONCURRENCY, async (s) => {
      // Anchor page: newest page at or below the anchor day's end. Browse
      // page: newest page from the latest. Params are the cursor contract;
      // today's backend ignores them and returns everything.
      // 3(b)：会话档（convSource）= 全量拉取（会话消息 API 是 id-keyset 前向分页，
      // fetchConvHistory 一次性翻完），游标参数不适用。
      const raw = s.convSource
        ? await fetchConvHistory(s.id, ac.signal)
        : await fetchHistory(s.id, ac.signal,
            anchorEnd ? { before: anchorEnd, limit: FETCH_PAGE } : { limit: FETCH_PAGE });
      const norm = s.convSource
        ? normalizeConv(raw, { sessionId: s.id, sessionName: s.name || s.id })
        : normalizeAll(raw, { sessionId: s.id, sessionName: s.name || s.id });
      const all = norm.all;
      const view = buildView(all);
      let start = 0;
      if (anchorEnd) {
        const ai = view.findIndex(m => m.ts > 0 && m.ts <= anchorEnd);
        // All entries newer than the anchor → position at the stream tail
        // (the earliest end) per spec §3 ruling 3.
        start = ai === -1 ? Math.max(0, view.length - FETCH_PAGE) : ai;
      }
      return {
        id: s.id, name: s.name || s.id, all, view, entries: norm.entries,
        convSource: !!s.convSource,
        start,
        // 3(b)：会话档已全量在手 ⇒ end 一次到位（分页加载器对 conv 档也另有守卫）。
        end: s.convSource ? view.length : Math.min(view.length, start + FETCH_PAGE),
        el: null, headerEl: null,
      };
    }, showProgress ? (done, total) => {
      if (mySeq === searchSeq) statusEl.textContent = t('search.progress', { done, total });
    } : null);

    if (mySeq !== searchSeq) return;   // superseded by a newer run

    populateToolFilter(perSession, selectById('search-tool')?.value || '');
    streamSessions = perSession;
    buildModel();
    renderStreamFresh(resultsEl, statusEl);
  } catch (e) {
    if (e.name === 'AbortError' || mySeq !== searchSeq) return;
    resultsEl.removeAttribute('data-loading');
    showError(statusEl, e);
  } finally {
    clearTimeout(deadline);
  }
}

/** Sentinel entry: render the next batch (no request) or, when the rendered
 *  batches are exhausted, fire the before-cursor page (exactly one per
 *  session with a live cursor). */
function onSentinel() {
  if (pageInFlight) return;
  if (renderedCount < lastResults.length) {
    renderNextBatch();
    updateStatus();
    return;
  }
  if (streamMode === 'search') {
    // 检索全覆盖批 2026-11-07：渲染批次耗尽且还有未取命中 ⇒ 续取下一页（无限
    // 滚动——这就是「一直往下翻到最早一条」的实现，取代原来的「前 200 条」硬顶）。
    if (searchPager && searchPager.more) loadMoreSearch();
    return;
  }
  loadBeforePages();
}

/** Older page(s): extend each session window downward (before cursor). */
async function loadBeforePages() {
  // 3(b)：会话档（convSource）全量已在手 ⇒ 永不进入 agent 会话分页（守卫防回归
  // ——conv id 误进 fetchHistory 会打到不存在的会话路由上）。
  const targets = streamSessions.filter(s => !s.convSource && s.end < s.view.length);
  if (!targets.length) return;
  pageInFlight = true;
  const mySeq = searchSeq;
  try {
    await mapLimit(targets, FETCH_CONCURRENCY, async (s) => {
      const lastLoaded = s.view[s.end - 1];
      const raw = await fetchHistory(s.id, searchAbort?.signal,
        { before: lastLoaded?.ts ?? 0, limit: FETCH_PAGE });
      const norm = normalizeAll(raw, { sessionId: s.id, sessionName: s.name });
      s.all = norm.all;
      s.entries = norm.entries;
      s.view = buildView(s.all);
      s.end = Math.min(s.view.length, s.end + FETCH_PAGE);
      s.start = Math.min(s.start, s.end);
    });
    if (mySeq !== searchSeq) return;
    buildModel();
    renderNextBatch();
    updateStatus();
  } catch (e) {
    if (e.name !== 'AbortError') { /* pagination failure is non-fatal */ }
  } finally {
    if (mySeq === searchSeq) pageInFlight = false;
  }
}

/** Newer page(s) in anchor mode: extend each session window upward (after
 *  cursor) and PREPEND, preserving the scroll position. Existing entries
 *  stay put (zero removal, zero reorder - spec B13). */
async function loadAfterPages() {
  // 3(b)：会话档守卫（同 loadBeforePages——全量在手，永不分页）。
  const targets = streamSessions.filter(s => !s.convSource && s.start > 0);
  if (!targets.length) return;
  pageInFlight = true;
  const mySeq = searchSeq;
  const resultsEl = document.getElementById('search-results');
  const prevHeight = resultsEl?.scrollHeight || 0;
  const prevTop = resultsEl?.scrollTop || 0;
  try {
    const added = new Map();   // session → items prepended (display order)
    await mapLimit(targets, FETCH_CONCURRENCY, async (s) => {
      const oldStart = s.start;
      const firstLoaded = s.view[s.start];
      const raw = await fetchHistory(s.id, searchAbort?.signal,
        { after: firstLoaded?.ts ?? 0, limit: FETCH_PAGE });
      const norm = normalizeAll(raw, { sessionId: s.id, sessionName: s.name });
      s.all = norm.all;
      s.entries = norm.entries;
      s.view = buildView(s.all);
      s.start = Math.max(0, s.start - FETCH_PAGE);
      const items = [];
      for (let i = s.start; i < Math.min(oldStart, s.view.length); i++) items.push(wrapItem(s, i));
      added.set(s.id, items);
    });
    if (mySeq !== searchSeq) return;
    buildModel();
    // Prepend into each group container, above its first existing item.
    let addedTotal = 0;
    for (const s of streamSessions) {
      const items = added.get(s.id);
      if (!items?.length) continue;
      addedTotal += items.length;
      const frag = document.createDocumentFragment();
      items.forEach((item) => frag.appendChild(resultElement(item)));
      const container = s.el || resultsEl;
      if (!container) continue;
      const anchor = s.headerEl ? s.headerEl.nextSibling : container.firstChild;
      container.insertBefore(frag, anchor);
    }
    renderedCount += addedTotal;
    if (activeIndex >= 0) activeIndex += addedTotal;   // selection follows its item
    if (resultsEl) resultsEl.scrollTop = prevTop + (resultsEl.scrollHeight - prevHeight);
    updateStatus();
  } catch (e) {
    if (e.name !== 'AbortError') { /* non-fatal */ }
  } finally {
    if (mySeq === searchSeq) pageInFlight = false;
  }
}

// ── Search mode (keyword) — v2.1 one-shot query ────────────

/**
 * C3：搜索模式的索引快路（GET /api/search/chat——分片谓词 + FTS5 命中 +
 * ETag 凭证）。返回 true = 结果已渲染（或本查询已中止/被取代，UI 归更新
 * 的查询所有）；false = 索引不可用，调用方回落旧全扫（§4.6 R4 灰度零风险：
 * 新旧并行，旧路径逐字保底）。
 *
 * 谓词纪律（§4.1 ③）：current 档带 sid（会话键谓词）；all 档 kinds 必给
 * （五 tab 映射——media/files/links 用 TAB_KINDS，all/date = message 单
 * 片〔作者令①：tool 片退役，服务端亦剥除/过滤——见 SEARCH_KINDS_ALL〕）。
 * agentSel 保留既有前端过滤语义（all 档按会话 agent 名过滤；current 档与
 * 旧路径同——不过滤），在命中侧按 sid 归组前过滤会话清单。
 *
 * C6：同查询二次发起带 If-None-Match（searchEtagCache 按规范化 url 存
 * 凭证）；304 ⇒ 零重发，缓存体直接渲染；200 ⇒ 新凭证+新体覆缓存。
 */
/**
 * 索引检索的分页 URL 构造（分页腿唯一构造点：首屏与续取页同源，禁第二套拼装）。
 * @param {{q:string, kinds:string[], sid:string, until?:number|string|null}} base 查询基址
 * @param {string} cursor Opaque continuation cursor.
 * @returns {string}
 */
function indexPageUrl(base, cursor) {
  const params = new URLSearchParams({
    q: base.q, kinds: base.kinds.join(','), limit: String(SEARCH_PAGE),
  });
  if (cursor) params.set('cursor', cursor);
  if (base.sid) params.set('sid', base.sid);
  if (base.until) params.set('until', String(base.until));
  return `/api/search/chat?${params.toString()}`;
}

async function runSearchIndex(kw, scope, agentSel, ac, mySeq, statusEl, resultsEl, until = null) {
  try {
    let sessions;
    let sessionNameById = new Map();
    if (scope === 'current') {
      const sid = state.activeSessionId;
      if (!sid) {
        if (mySeq !== searchSeq) return true;
        resultsEl.removeAttribute('data-loading');
        clearResults(resultsEl);
        resultsEl.innerHTML = `<div class="search-hint">${escapeHtml(t('search.noResults'))}<br>${escapeHtml(t('search.noResultsSuggestion'))}</div>`;
        statusEl.textContent = t('search.noSession');
        streamSessions = [];
        lastResults = [];
        renderedCount = 0;
        lastTotal = 0;
        return true;
      }
      const meta = activeSessionMeta();
      sessions = [{ id: sid, name: meta.displayName }];
      sessionNameById = new Map([[sid, meta.displayName]]);
    } else {
      sessions = await fetchSessionList(ac.signal);
      if (mySeq === searchSeq) populateAgentFilter(sessions, agentSel);
      if (agentSel) sessions = sessions.filter(s => agentNameOf(s) === agentSel);
      sessionNameById = new Map(sessions.map(s => [s.id, s.name || s.id]));
    }

    const kinds = MEDIA_TABS.includes(currentTab) ? (TAB_KINDS[currentTab] || []) : SEARCH_KINDS_ALL;
    const pages = { q: kw, kinds, sid: scope === 'current' ? (state.activeSessionId || '') : '', until: until || 0 };
    const url = indexPageUrl(pages, '');

    /** 首页到手 ⇒ 落分页档（续取基址/已取偏移/命中总数/是否还有下一页）。 */
    const take = (body) => {
      const n = Array.isArray(body.hits) ? body.hits.length : 0;
      const total = Number(body.total) || 0;
      searchPager = {
        mode: 'index', url, offset: n, cursor: body.nextCursor || '', total, loaded: 0, revealed: 0,
        pageSize: SEARCH_PAGE, loading: false, failed: false, more: !!body.nextCursor,
      };
      searchIndexPages = pages;
      searchNameById = sessionNameById;
      return applyIndexResults(body, sessions, sessionNameById, mySeq, statusEl, resultsEl, false);
    };
    // C6 条件请求：总是带 If-None-Match 向服务端校验水位/ETag，304 零重发，
    // 绝不跳过服务端直接复用过期空页缓存。
    const cached = searchEtagCache.get(url);
    const headers = { ...authHeaders() };
    if (cached) headers['If-None-Match'] = cached.etag;
    const resp = await searchFetch(url, { headers, signal: ac.signal });
    if (resp.status === 304 && cached) {
      searchPageMemCache.set(url, cached.body);
      return take(cached.body);
    }
    if (!resp.ok) return false;          // 503 降级面 / 5xx ⇒ 回落旧全扫
    const etag = resp.headers.get('ETag') || '';
    const body = await resp.json();
    // 形状把关：夹具/代理误答的 200（hits/total 缺字段）不得吞掉结果——
    // 不是合法索引响应 ⇒ 回落旧全扫（与 fetchHistory 的 malformed 同律）。
    if (!body || !Array.isArray(body.hits) || typeof body.total !== 'number' || typeof body.indexGeneration !== 'string') return false;
    if (!body.degraded) {
      indexDegraded = false;
      searchPageMemCache.set(url, body);
      if (etag) searchEtagCache.set(url, { etag, body });
    } else {
      indexDegraded = true;
      historyCoverage = '索引部分未覆盖，结果可能不完整（可重试）';
      searchPageMemCache.delete(url);
      searchEtagCache.delete(url);
    }
    return take(body);
  } catch (e) {
    if (e.name === 'AbortError' || e.name === 'SearchRateLimitError') throw e;
    if (mySeq !== searchSeq) return true;   // 已被取代：UI 归新查询，勿回落
    return false;                           // 网络错/体损坏 ⇒ 回落旧全扫
  }
}

/**
 * 索引命中 → 既有渲染管线（与旧全扫路径同一 streamSessions/lastResults
 * 模型，渲染/键盘/浮窗零分叉）。媒体三 tab 用 hit.extra 的 popMediaIndex
 * 条目形状直渲染（C4——免重抽）；all/date tab 补 wrapItem 同款字段面。
 */
function applyIndexResults(body, sessions, sessionNameById, mySeq, statusEl, resultsEl, append = false) {
  if (mySeq !== searchSeq) return true;
  // 旧库残留兜底（与服务端同口径）：tool 片不入对话检索结果，前端再滤一层防御。
  const hits = ((body && Array.isArray(body.hits)) ? body.hits : []).filter(h => h.kind !== 'tool');
  const pager = searchPager;
  const nameOf = (sid) => sessionNameById?.get(sid) || searchNameById.get(sid) || sid;

  if (MEDIA_TABS.includes(currentTab)) {
    const entries = [];
    for (const h of hits) {
      if (selectById('search-agent')?.value && !sessionNameById.has(h.sid)) continue;
      const extra = (h.extra && typeof h.extra === 'object') ? h.extra : {};
      const e = {
        ...extra,
        id: h.stableId || extra.id || `${h.sid}:${h.ord}`,
        sessionId: h.sid,
        sessionName: nameOf(h.sid),
        msgOrd: typeof extra.msgOrd === 'number' ? extra.msgOrd : h.ord,
        ts: h.ts || extra.ts || 0,
        // 类型**单点归一**（2026-12-05 媒体类型误判批）：后端下发的 type/mime 优先，
        // 空档才落 mediaKindOf 的名字兜底 —— 网格的「时长角标 / 视频元素」只认
        // 归一后的 'video'，图片条目永不披时长。
        type: mediaKindOf(extra.name, extra.type || extra.mime) || extra.type || 'file',
      };
      if (currentSource && e.source !== currentSource) continue;
      entries.push(e);
    }
    entries.sort((a, b) => (b.ts - a.ts) || (b.msgOrd - a.msgOrd));
    if (append) {
      // 续取页：尾部追加（不重排已渲染面、不重置滚动位）。
      mergeMediaEntries(entries);
      appendMediaGrid(entries, resultsEl);
      if (pager) { pager.loaded += entries.length; }
      syncSearchTail(resultsEl);
      updateStatus();
      return true;
    }
    const extraSids = [];
    const knownSids = new Set(sessions.map(s => s.id));
    for (const e of entries) {
      if (!knownSids.has(e.sessionId)) {
        knownSids.add(e.sessionId);
        extraSids.push({ id: e.sessionId, name: e.sessionName || e.sessionId });
      }
    }
    streamSessions = [...sessions, ...extraSids].map(s => {
      const mine = entries.filter(e => e.sessionId === s.id);
      return { id: s.id, name: s.name || s.id, all: [], view: mine, entries: mine,
               start: 0, end: mine.length, el: null, headerEl: null };
    });
    if (pager) pager.loaded = entries.length;
    buildModel();          // message view empty under grid tabs — keep state coherent
    renderStreamFresh(resultsEl, statusEl);
    syncSearchTail(resultsEl);
    return true;
  }

  // all/date tab：message 行（作者令①后 tool 片不再出现在命中里——服务端
  // 剥除/过滤；上面的 tool 过滤分支仅为兼容旧索引体的防御，永不触发）。
  // tool 过滤/手机角色筛选沿用既有前端谓词。
  if (!append) {
    populateToolFilter(
      [{ all: hits.map(h => ({ kind: h.kind, tool: (h.extra && h.extra.tool) || '' })) }],
      selectById('search-tool')?.value || '');
  }
  const toolSel = activeToolFilter();
  const hasAgentSel = !!(selectById('search-agent')?.value);
  const rows = [];
  for (const h of hits) {
    if (hasAgentSel && !sessionNameById.has(h.sid)) continue;
    // kind 词汇对齐前端 messageKind（user|agent|ai|tool）——索引片只有
    // message|tool 两档，message 的角色由 extra.role 投影（adapter 同源）。
    const kind = h.kind === 'tool' ? 'tool' : ((h.extra && h.extra.role) || 'ai');
    const m = { kind, tool: (h.extra && h.extra.tool) || '' };
    if (!matchesTool(m, toolSel)) continue;
    if (!matchesSource(m)) continue; // 来源 chips 筛选（chips 不在场时恒真）
    rows.push({
      sessionId: h.sid,
      sessionName: nameOf(h.sid),
      kind,
      tool: m.tool,
      input: '',
      text: h.snippet || '',
      // 索引行不投影原始 segments——跳转定位按 (sid, ord, kind) 直查 +
      // 文本/时间戳兜底（chatSearch.js#scrollToMessage，C3 兼容面）。
      summary: '',
      content: '',
      ts: h.ts,
      ord: h.ord,
      // 压缩前归档段（adapter 的 origin='archive'）：回放窗口外的老消息，命中
      // 行照常出结果与排序，跳转退化为「归档提示」（见 jumpToResult 注释）。
      origin: (h.extra && h.extra.origin) || '',
      attachments: [],
    });
  }
  rows.sort((a, b) => ((b.ts || 0) - (a.ts || 0)) || (b.ord - a.ord));
  if (pager) pager.loaded += rows.length;

  if (append) {
    if (rows.length) mergeSearchRows(rows);
    buildModel();
    renderNextBatch();
    syncSearchTail(resultsEl);
    updateStatus();
    return true;
  }

  lastTotal = typeof body.total === 'number' ? body.total : rows.length;
  const extraSids = [];
  const knownSids = new Set(sessions.map(s => s.id));
  for (const r of rows) {
    if (!knownSids.has(r.sessionId)) {
      knownSids.add(r.sessionId);
      extraSids.push({ id: r.sessionId, name: r.sessionName || r.sessionId });
    }
  }
  streamSessions = [...sessions, ...extraSids].map(s => {
    const view = rows.filter(r => r.sessionId === s.id);
    return {
      id: s.id, name: s.name || s.id, all: [], view, entries: [],
      start: 0, end: view.length, el: null, headerEl: null,
    };
  });
  buildModel();
  renderStreamFresh(resultsEl, statusEl);
  syncSearchTail(resultsEl);
  if (anchorDate) scrollToAnchorInResults();
  return true;
}

/**
 * 续取页命中并入现有会话窗口（检索全覆盖批）：新会话（首页没出现过的 sid）现建
 * 窗口 + 分组头，渲染侧 renderNextBatch 再按需开组（组序 = 队尾，与「命中按时间
 * 降序」一致：后续页恒为更旧的行）。
 * @param {any[]} rows 已排序的新命中行
 */
function mergeSearchRows(rows) {
  const bySid = new Map(streamSessions.map(s => [s.id, s]));
  for (const r of rows) {
    let s = bySid.get(r.sessionId);
    if (!s) {
      s = { id: r.sessionId, name: r.sessionName || r.sessionId, all: [], view: [],
            entries: [], start: 0, end: 0, el: null, headerEl: null };
      bySid.set(r.sessionId, s);
      streamSessions.push(s);
    }
    s.view.push(r);
  }
  for (const s of streamSessions) {
    if (!s.view.length) continue;
    s.view.sort((a, b) => ((b.ts || 0) - (a.ts || 0)) || ((b.ord || 0) - (a.ord || 0)));
    s.end = s.view.length;
  }
}

/** 续取页媒体条目并入现有网格视图（免重抽的条目形状原样入列）。 */
function mergeMediaEntries(entries) {
  const bySid = new Map(streamSessions.map(s => [s.id, s]));
  for (const e of entries) {
    let s = bySid.get(e.sessionId);
    if (!s) {
      s = { id: e.sessionId, name: e.sessionName || e.sessionId, all: [], view: [],
            entries: [], start: 0, end: 0, el: null, headerEl: null };
      bySid.set(e.sessionId, s);
      streamSessions.push(s);
    }
    s.entries.push(e);
    s.view.push(e);
    s.end = s.entries.length;
  }
  if (entries.length) {
    entries.forEach((e) => {
      if (modelKeys.has(e.id)) return;
      modelKeys.set(e.id, lastResults.length);
      lastResults.push(e);
    });
    renderedCount = lastResults.length;
  }
}

/** 媒体网格续取页：按时间分组续开组（同标签的连续组并进上一格），卡片逐张追加。 */
function appendMediaGrid(entries, resultsEl) {
  if (!resultsEl || !entries.length) return;
  const tail = searchTailEl;
  const frag = document.createDocumentFragment();
  const groups = groupEntriesByTime(entries, new Date());
  let gridEl = null;
  let lastLabel = '';
  const lastHeader = resultsEl.querySelector('.search-media-group-header:last-of-type');
  const lastGrid = resultsEl.querySelector('.search-media-grid:last-of-type');
  if (lastHeader && lastGrid) { lastLabel = lastHeader.textContent || ''; gridEl = lastGrid; }
  for (const g of groups) {
    const label = g.key === 'undated' ? '' : (g.key === 'week'
      ? t('search.groupThisWeek') : t('search.groupMonth', { n: g.m0 + 1 }));
    if (label && label !== lastLabel) {
      const header = document.createElement('div');
      header.className = 'search-media-group-header';
      header.textContent = label;
      frag.appendChild(header);
      gridEl = document.createElement('div');
      gridEl.className = 'search-media-grid';
      frag.appendChild(gridEl);
      lastLabel = label;
    } else if (!gridEl) {
      gridEl = document.createElement('div');
      gridEl.className = 'search-media-grid';
      frag.appendChild(gridEl);
    }
    for (const en of g.entries) gridEl.appendChild(mediaEntryCard(en));
  }
  if (tail) resultsEl.insertBefore(frag, tail);
  else resultsEl.appendChild(frag);
}

/** 续取尾钮（媒体网格档；消息流档走 .search-sentinel 无限滚动）。 */
function syncSearchTail(resultsEl) {
  if (!resultsEl) return;
  const p = searchPager;
  if (!p || !p.more) {
    searchTailEl?.remove();
    searchTailEl = null;
    return;
  }
  let el = searchTailEl;
  if (!el || !el.isConnected) {
    el = document.createElement('button');
    el.type = 'button';
    el.className = 'search-more-tail';
    el.addEventListener('click', () => { loadMoreSearch(); });
    resultsEl.appendChild(el);
    searchTailEl = el;
  }
  el.textContent = t('search.loadMore', { n: p.loaded, m: p.total });
  el.disabled = false;
}

/**
 * 检索续取（检索全覆盖批 2026-11-07，作者报障「为什么不是搜全部的内容，可以
 * 分段显示但是我要能查看」）：把下一页命中并入结果面，直到 total 取尽。
 *   · mode='local'：旧全扫回落路径 / 好友·群·设备会话档——全量命中已在内存，
 *     续取 = 逐段揭示（零请求、零重复扫描）；
 *   · mode='index'：服务端索引真分页（offset 续取，服务端 limit clamp ≤200）。
 * 失败只落 pager.failed（尾钮重试），不打断已上屏的结果。
 */
async function loadMoreSearch() {
  const p = searchPager;
  if (!p || !p.more || p.loading) return;
  const resultsEl = searchResultsEl;
  const statusEl = searchStatusEl;
  if (!resultsEl || !statusEl) return;
  const mySeq = searchSeq;
  p.loading = true;
  p.failed = false;
  try {
    if (p.mode === 'local') {
      p.revealed = Math.min(p.total, p.revealed + SEARCH_PAGE);
      p.more = p.revealed < p.total;
      p.loaded = p.revealed;
      streamSessions = buildLocalSearchWindows(searchAllRows, p.revealed);
      buildModel();
      renderNextBatch();
      syncSearchTail(resultsEl);
      updateStatus();
      return;
    }
    if (!searchIndexPages) { p.more = false; return; }
    const url = indexPageUrl(searchIndexPages, p.cursor);
    const cached = searchEtagCache.get(url);
    const headers = { ...authHeaders() };
    if (cached) headers['If-None-Match'] = cached.etag;
    const resp = await searchFetch(url, { headers, signal: searchAbort?.signal });
    let body = null;
    if (resp.status === 304 && cached) {
      body = cached.body;
    } else if (resp.ok) {
      body = await resp.json();
      const etag = resp.headers.get('ETag') || '';
      if (body && !body.degraded && etag) {
        searchEtagCache.set(url, { etag, body });
      }
    }
    if (body && !body.degraded && Array.isArray(body.hits) && typeof body.total === 'number') {
      searchPageMemCache.set(url, body);
    } else if (body && body.degraded) {
      indexDegraded = true;
      historyCoverage = '索引部分未覆盖，结果可能不完整（可重试）';
      searchPageMemCache.delete(url);
      searchEtagCache.delete(url);
    }
    if (mySeq !== searchSeq) return;
    if (!body || !Array.isArray(body.hits) || typeof body.total !== 'number') {
      p.failed = true;
      return;
    }
    const n = body.hits.length;
    p.offset = body.generationChanged ? n : p.offset + n;
    p.cursor = body.nextCursor || '';
    p.total = body.total;
    p.more = !!body.nextCursor;
    if (body.generationChanged) {
      p.loaded = 0;
      applyIndexResults(body, streamSessions, searchNameById, mySeq, statusEl, resultsEl, false);
    } else {
      applyIndexResults(body, [], new Map(), mySeq, statusEl, resultsEl, true);
    }
  } catch (e) {
    if (e.name === 'AbortError') return;
    p.failed = true;
  } finally {
    if (mySeq === searchSeq) { p.loading = false; updateStatus(); }
  }
}

/**
 * 本地分页源的会话窗口构造：view 按**全局名次**升序（新→旧），end = 该会话落在
 * 「已揭示名次」内的条数——揭示边界按全局名次切一刀，禁逐会话各切一刀（否则
 * 各会话进度不一，「已加载 N/M」读数与可见面会对不上）。
 * @param {any[]} rows 全量命中（已排序）
 * @param {number} revealed 已揭示的全局条数
 */
function buildLocalSearchWindows(rows, revealed) {
  const bySid = new Map();
  rows.forEach((r, i) => {
    let s = bySid.get(r.sessionId);
    if (!s) {
      s = { id: r.sessionId, name: r.sessionName || r.sessionId, all: [], view: [],
            entries: [], start: 0, end: 0, el: null, headerEl: null };
      bySid.set(r.sessionId, s);
    }
    s.view.push(r);
    if (i < revealed) s.end += 1;
  });
  return [...bySid.values()];
}

async function runSearch() {
  const mySeq = ++searchSeq;
  searchAbort?.abort();
  const ac = new AbortController();
  searchAbort = ac;

  const kw = (inputById('search-keyword')?.value || '').trim();
  const scope = effectiveScope();
  const agentSel = selectById('search-agent')?.value || '';
  const statusEl = document.getElementById('search-status');
  const resultsEl = document.getElementById('search-results');
  if (!statusEl || !resultsEl) return;

  streamMode = 'search';
  historyCoverage = null;
  indexDegraded = false;
  resultsEl.dataset.loading = 'true';
  statusEl.textContent = t('search.searching');
  // 每次新查询清零分页档（续取腿只能挂在本次查询的档上）。
  searchPager = null;
  searchAllRows = [];
  searchIndexPages = null;
  searchNameById = new Map();
  searchTailEl?.remove();
  searchTailEl = null;
  const deadline = searchDeadline(ac, mySeq, statusEl, resultsEl);

  try {
    // C3：索引快路优先——成功（或已被更新的查询取代/中止）⇒ handled；
    // 索引不可用（503/5xx/网络错）⇒ false，继续旧全扫路径（§4.6 R4 保底）。
    // 3(b)：会话档恒跳过索引快路——FTS 索引只覆盖 agent 会话，会话消息不在
    // 索引里；跳过 = 直接走全量拉取路径（fetchConvHistory），scope 零泄漏。
    if (SEARCH_API_ENABLED && kw && !convScope) {
      const handled = await runSearchIndex(kw, scope, agentSel, ac, mySeq, statusEl, resultsEl);
      if (handled || mySeq !== searchSeq || ac.signal.aborted) return;
    }

    let sessions;
    if (convScope) {
      // 3(b)：会话档 = 只搜当前会话。agent 会话清单不进视野（scope 隔离）。
      sessions = [{ id: convScope.id, name: convScope.name, convSource: true }];
    } else if (scope === 'current') {
      const sid = state.activeSessionId;
      if (!sid) {
        if (mySeq !== searchSeq) return;
        resultsEl.removeAttribute('data-loading');
        clearResults(resultsEl);
        resultsEl.innerHTML = `<div class="search-hint">${escapeHtml(t('search.noResults'))}<br>${escapeHtml(t('search.noResultsSuggestion'))}</div>`;
        statusEl.textContent = t('search.noSession');
        streamSessions = [];
        lastResults = [];
        renderedCount = 0;
        lastTotal = 0;
        return;
      }
      const meta = activeSessionMeta();
      sessions = [{ id: sid, name: meta.displayName }];
    } else {
      sessions = await fetchSessionList(ac.signal);
      if (mySeq === searchSeq) populateAgentFilter(sessions, agentSel);
      if (agentSel) sessions = sessions.filter(s => agentNameOf(s) === agentSel);
    }

    statusEl.textContent = '正在搜索历史…';
    const showProgress = sessions.length > 1;
    let searched = 0;
    let truncated = false;
    let legacy = false;
    const perSession = await mapLimit(sessions, FETCH_CONCURRENCY, async (s) => {
      const page = s.convSource ? null : await fetchHistory(s.id, ac.signal, { latest: true, limit: 4000 });
      const raw = s.convSource ? await fetchConvHistory(s.id, ac.signal) : page.messages;
      searched += raw.length;
      if (page && page.total > raw.length) truncated = true;
      if (page && !page.latestApplied) legacy = true;
      const norm = s.convSource
        ? normalizeConv(raw, { sessionId: s.id, sessionName: s.name || s.id })
        : normalizeAll(raw, { sessionId: s.id, sessionName: s.name || s.id });
      return { session: s, all: norm.all, entries: norm.entries };
    }, showProgress ? (done, total) => {
      if (mySeq === searchSeq) statusEl.textContent = t('search.progress', { done, total });
    } : null);

    if (mySeq !== searchSeq) return;

    historyCoverage = legacy ? `旧版服务：已搜 ${searched} 条，可能不是最近内容` : `已搜最近 ${searched} 条${truncated ? ' · 已截断' : ' · 更早历史可能已超出留存范围'}`;
    populateToolFilter(perSession.map(p => ({ all: p.all })), selectById('search-tool')?.value || '');

    // v3.2: typed media tabs search ENTRY FIELDS, not message text (PLAN §3.5)
    // — the one-shot contract (debounce upstream, seq race guard, cap) stays.
    if (MEDIA_TABS.includes(currentTab)) {
      const entries = [];
      for (const { entries: es } of perSession) {
        for (const e of es || []) {
          if (!entryMatchesTab(e, currentTab)) continue;
          if (currentSource && e.source !== currentSource) continue;
          if (kw && !entryMatchesKeyword(e, kw)) continue;
          entries.push(e);
        }
      }
      entries.sort((a, b) => (b.ts - a.ts) || (b.msgOrd - a.msgOrd));
      streamSessions = sessions.map(s => {
        const mine = entries.filter(e => e.sessionId === s.id);
        return { id: s.id, name: s.name || s.id, all: [], view: mine, entries: mine,
                 start: 0, end: mine.length, el: null, headerEl: null };
      });
      buildModel();          // message view empty under grid tabs — keep state coherent
      renderStreamFresh(resultsEl, statusEl);
      return;
    };

    // Match (v2.1 semantics, plus the category tab filter)
    // 作者令①（2026-10-30）：关键词搜索只搜对话——tool call/result 行不入结果
    // （与索引快路 kinds=message 同口径；tool 行只在浏览流出现，工件走
    // media/files/links 分类索引）。
    const kwLower = kw.toLowerCase();
    const toolSel = activeToolFilter();
    const results = [];
    for (const { session, all } of perSession) {
      for (const m of all) {
        if (m.kind === 'tool') continue;
        if (!matchesTab(m)) continue;
        if (!matchesTool(m, toolSel)) continue;
        if (!matchesSource(m)) continue; // 来源 chips 筛选（chips 不在场时恒真）
        if (!m.text.toLowerCase().includes(kwLower)) continue;
        results.push({
          sessionId: session.id,
          sessionName: session.name || session.id,
          kind: m.kind,
          tool: m.tool || '',
          input: m.input,
          text: m.text,
          // #41: carry the raw segments through — keyword-search results are
          // rebuilt field-by-field here, and dropping them starved the jump
          // site of its locale-independent candidates.
          summary: m.summary || '',
          content: m.content || '',
          ts: m.ts,
          ord: m.ord,
          attachments: m.attachments,
        });
      }
    }

    // Newest first (timestamped), untimestamped last
    results.sort((a, b) => ((b.ts || 0) - (a.ts || 0)) || (b.ord - a.ord));
    // 检索全覆盖批 2026-11-07：不再截断前 N 条——全量命中进分页档（mode='local'，
    // 数据已在手 ⇒ 续取 = 逐段揭示，零请求），首段揭示 SEARCH_PAGE 条，滚到底续揭示。
    searchAllRows = results;
    searchIndexPages = null;
    lastTotal = results.length;
    const firstReveal = Math.min(results.length, SEARCH_PAGE);
    searchPager = {
      mode: 'local', url: '', offset: firstReveal, total: results.length,
      loaded: firstReveal, revealed: firstReveal, pageSize: SEARCH_PAGE,
      loading: false, failed: false, more: firstReveal < results.length,
    };

    // Reuse the stream render pipeline: one pseudo window per session.
    streamSessions = buildLocalSearchWindows(results, firstReveal);
    buildModel();
    renderStreamFresh(resultsEl, statusEl);
    syncSearchTail(resultsEl);
    if (anchorDate) scrollToAnchorInResults();
  } catch (e) {
    if (e.name === 'AbortError' || mySeq !== searchSeq) return;
    resultsEl.removeAttribute('data-loading');
    showError(statusEl, e);
  } finally {
    clearTimeout(deadline);
  }
}

/** Search-mode anchor positioning: client-side scroll to the first result at
 *  or below the anchor day's end (no extra requests - spec §6.3). */
function scrollToAnchorInResults() {
  if (!anchorDate) return;
  const end = anchorEndTs(anchorDate);
  let idx = lastResults.findIndex(r => r.ts > 0 && r.ts <= end);
  const resultsEl = document.getElementById('search-results');
  if (!resultsEl) return;
  if (idx === -1) {
    // Everything is newer than the anchor → position at the stream tail.
    while (renderedCount < lastResults.length) renderNextBatch();
    resultsEl.scrollTop = resultsEl.scrollHeight;
    return;
  }
  while (renderedCount <= idx && renderedCount < lastResults.length) renderNextBatch();
  const item = lastResults[idx];
  const el = resultsEl.querySelector(`[data-key="${CSS.escape(item.key)}"]`);
  if (el instanceof HTMLElement) el.scrollIntoView({ block: 'center' });
}

// ── Model + incremental rendering ──────────────────────────
function wrapItem(s, viewIdx) {
  const m = s.view[viewIdx];
  return {
    sessionId: s.id,
    sessionName: s.name,
    kind: m.kind,
    tool: m.tool || '',
    input: m.input,
    text: m.text,
    // #41: copy the raw tool segments too — this wrapper is what the click
    // handler hands to the message window (chatSearchFloat); without them the
    // window's hit-locating candidates are undefined under every locale.
    summary: m.summary || '',
    content: m.content || '',
    ts: m.ts,
    ord: m.ord,
    attachments: m.attachments || [],
    key: `${s.id}:${m.ord}`,
  };
}

/** Flatten session windows into display order (scope=all groups per session,
 *  groups ordered by their newest loaded entry, newest first). */
function buildModel() {
  lastResults = [];
  modelKeys = new Map();
  if (!isGrouped()) {
    const s = streamSessions[0];
    streamGroups = s && s.end > s.start ? [s] : [];
    if (s) for (let i = s.start; i < s.end; i++) lastResults.push(wrapItem(s, i));
  } else {
    streamGroups = streamSessions
      .filter(s => s.end > s.start)
      .sort((a, b) => ((b.view[b.start]?.ts || 0) - (a.view[a.start]?.ts || 0)) ||
                      ((b.view[b.start]?.ord || 0) - (a.view[a.start]?.ord || 0)));
    for (const s of streamGroups) {
      for (let i = s.start; i < s.end; i++) lastResults.push(wrapItem(s, i));
    }
  }
  lastResults.forEach((r, i) => modelKeys.set(r.key, i));
  lastTotal = streamMode === 'search' ? lastTotal : lastResults.length;
}

/** Drop the rendered list. Card bodies own sandboxed iframes, so their
 *  observers/browsing contexts are released FIRST (cardRegistry contract:
 *  cleanup before a mass DOM removal — a re-search reruns on every keystroke).
 *  @param {HTMLElement} resultsEl */
function clearResults(resultsEl) {
  cleanupCardIframes(resultsEl);
  resultsEl.innerHTML = '';
}

/** Fresh full render of the current window (initial load / mode switch). */
function renderStreamFresh(resultsEl, statusEl) {
  searchResultsEl = resultsEl;
  searchStatusEl = statusEl;
  resultsEl.removeAttribute('data-loading');
  sentinelObserver?.disconnect();
  sentinelEl = null;
  mediaGridObserver?.disconnect();
  mediaGridObserver = null;
  resetMulti();              // C5：结果面重建 ⇒ 选择态清零
  clearResults(resultsEl);
  renderedCount = 0;
  activeIndex = -1;

  // v3.2: the typed media tabs render the ENTRY GRID (thumbnails, time groups,
  // source chips) — a different view over the same fetched history, so the
  // message-stream pipeline below is untouched for all/date tabs.
  if (MEDIA_TABS.includes(currentTab)) {
    renderMediaGrid(resultsEl, statusEl);
    return;
  }

  if (!lastResults.length) {
    // Empty state: never disguise a degraded/partial index response as confirmed 0 hits.
    const kw = (inputById('search-keyword')?.value || '').trim();
    if (indexDegraded) {
      resultsEl.innerHTML = '';
      const hint = document.createElement('div');
      hint.className = 'search-hint search-hint-degraded';
      hint.textContent = historyCoverage || '索引部分未覆盖，未能确认结果（可重试）';
      const retryBtn = document.createElement('button');
      retryBtn.type = 'button';
      retryBtn.className = 'glass-control cfg-btn cfg-btn-sm';
      retryBtn.style.marginLeft = '8px';
      retryBtn.textContent = t('search.retry');
      retryBtn.addEventListener('click', triggerSearch);
      hint.appendChild(retryBtn);
      resultsEl.appendChild(hint);
    } else {
      resultsEl.innerHTML = kw
        ? `<div class="search-hint">${escapeHtml(t('search.noResults'))}<br>${escapeHtml(t('search.noResultsSuggestion'))}</div>`
        : `<div class="search-hint">${escapeHtml(t('search.emptyCategory'))}</div>`;
    }
    statusEl.textContent = statusSummary();
    return;
  }

  if (isGrouped()) {
    for (const s of streamGroups) {
      const g = document.createElement('div');
      g.className = 'search-group';
      const header = document.createElement('div');
      header.className = 'search-group-header';
      g.appendChild(header);
      resultsEl.appendChild(g);
      s.el = g;
      s.headerEl = header;
      updateGroupHeader(s);
    }
  } else if (streamSessions[0]) {
    streamSessions[0].el = null;
    streamSessions[0].headerEl = null;
  }

  sentinelEl = document.createElement('div');
  sentinelEl.className = 'search-sentinel';
  resultsEl.appendChild(sentinelEl);
  sentinelObserver?.observe(sentinelEl);

  renderNextBatch();
  statusEl.textContent = statusSummary();
  if (lastResults.length) setActive(0);   // first entry pre-selected (Top Hit)
}

function updateGroupHeader(s) {
  if (!s.headerEl) return;
  s.headerEl.innerHTML =
    `<span class="search-result-session">${escapeHtml(s.name)}</span> (${s.end - s.start})`;
}

/** Render the next lazy batch (≤ RENDER_BATCH rows). No network. */
function renderNextBatch() {
  const resultsEl = document.getElementById('search-results');
  if (!resultsEl || renderedCount >= lastResults.length) return false;
  const batch = lastResults.slice(renderedCount, renderedCount + RENDER_BATCH);
  const grouped = isGrouped();
  const bySid = new Map();
  if (grouped) for (const s of streamGroups) bySid.set(s.id, s);
  let appended = 0;
  for (const item of batch) {
    const el = resultElement(item);
    if (grouped) {
      const s = bySid.get(item.sessionId);
      if (s && s.el) s.el.appendChild(el);
      else if (s) {
        // 续取页带来的**新会话**（首页没出现过的 sid）：组容器现建、落在队尾
        // ——命中按时间降序，后续页恒更旧，组序与既有面一致。
        s.el = appendGroupShell(resultsEl, s);
        s.el.appendChild(el);
      } else {
        resultsEl.insertBefore(el, sentinelEl);
      }
    } else {
      resultsEl.insertBefore(el, sentinelEl);
    }
    appended++;
  }
  renderedCount += appended;
  if (grouped) for (const s of streamGroups) updateGroupHeader(s);
  return appended > 0;
}

/**
 * 分组壳（组容器 + 头）现建并挂到结果流尾部（续取页新会话 / 首屏分组共用形态）。
 * @param {HTMLElement} resultsEl
 * @param {{id:string, name:string, end:number, start:number, el:HTMLElement|null, headerEl:HTMLElement|null}} s
 * @returns {HTMLElement} 组容器
 */
function appendGroupShell(resultsEl, s) {
  const g = document.createElement('div');
  g.className = 'search-group';
  const header = document.createElement('div');
  header.className = 'search-group-header';
  g.appendChild(header);
  if (sentinelEl && sentinelEl.parentNode === resultsEl) resultsEl.insertBefore(g, sentinelEl);
  else resultsEl.appendChild(g);
  s.headerEl = header;
  updateGroupHeader(s);
  return g;
}

function updateStatus() {
  const statusEl = document.getElementById('search-status');
  if (statusEl) statusEl.textContent = statusSummary();
  if (isGrouped()) for (const s of streamGroups) updateGroupHeader(s);
}

/** Status line: 已加载/总数（检索全覆盖批——不再有「仅显示前 N 条」的截断尾注）。 */
function statusSummary() {
  // 3(b) 会话档：前缀 = 会话名（scope 隔离可见化）；
  // Bot/临时会话或 current 档：前缀 = 当前会话真实名称（绝不硬编码「主会话」）；
  // 手机层全局档仍带「主会话」前缀；桌面全局档零改动。
  const meta = activeSessionMeta();
  const prefix = convScope
    ? convScope.name
    : (meta.isIsolated || effectiveScope() === 'current'
        ? meta.displayName
        : (isMobileLayer() ? t('search.scopeMain') : ''));
  const pager = streamMode === 'search' ? searchPager : null;
  // 来源筛选生效 ⇒ 读数 = 屏上可见条目（2026-11-21 批：筛选后的计数必须与所见
  // 一致，不报未过滤的 pager.total）；未筛选 ⇒ 既有分页口径逐值不变。
  const scoped = sourceFilterActive();
  const total = scoped
    ? (MEDIA_TABS.includes(currentTab) ? filteredEntries().length : lastResults.length)
    : (pager ? pager.total : lastTotal);
  const loaded = scoped ? total : (pager ? pager.loaded : lastTotal);
  // 还有未取命中 ⇒ 报「已加载 N/M 条」（可继续下翻到最早一条）；取尽 ⇒ 报总数。
  const count = (pager && total > loaded)
    ? t('search.loadedOf', { n: loaded, m: total })
    : t('search.results', { n: total });
  const summary = prefix ? `${prefix} · ${count}` : count;
  return historyCoverage && streamMode === 'search' ? `${summary} · ${historyCoverage}` : summary;
}

/** Error state: message + an inline retry button (glass control). */
function showError(statusEl, e) {
  statusEl.textContent = `${t('search.failed')}: ${e.message}`;
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'glass-control cfg-btn cfg-btn-sm';
  btn.textContent = t('search.retry');
  if (e.name === 'SearchRateLimitError') {
    btn.disabled = true;
    const delay = Math.max(0, searchRateLimitUntil - Date.now());
    setTimeout(() => { btn.disabled = false; }, delay);
  }
  btn.addEventListener('click', triggerSearch);
  statusEl.appendChild(btn);
}

// ── Tool name normalization ────────────────────────────────
// ui.json tool labels are RICH display strings, not tool names:
//   "Edit(jarvis.html)\n  (\"/path\")", "Bash\n  (cd \"...\")",
//   "Mail(→Manager) [RESULT]", "TaskUpdate(#1, completed)"
// Extract the clean tool name — the leading identifier before
// '(' / whitespace / newline.
function cleanToolName(label) {
  const m = /^([A-Za-z_][A-Za-z0-9_-]*)/.exec(label || '');
  return m ? m[1] : (label || '');
}

/** Display name of the agent that owns a session. */
function agentNameOf(s) {
  return s.agentName || '';
}

/** Rebuild the agent filter options from the fetched session list. */
function populateAgentFilter(sessions, keepValue) {
  const sel = selectById('search-agent');
  if (!sel) return;
  const counts = new Map();
  for (const s of sessions) {
    const name = agentNameOf(s);
    if (name) counts.set(name, (counts.get(name) || 0) + 1);
  }
  const sorted = [...counts.keys()].sort((a, b) => a.localeCompare(b));
  setFilterOptions('search-agent', [
    { value: '', label: t('search.allAgents') },
    ...sorted.map(n => ({ value: n, label: `${n} (${counts.get(n)})` }))
  ], keepValue);
}

/** Rebuild the tool filter options from the tool labels in the fetched set.
 *  Options are CLEAN tool names (with call counts), not raw labels. */
function populateToolFilter(perSession, keepValue) {
  const sel = selectById('search-tool');
  if (!sel) return;
  const counts = new Map();
  for (const { all } of perSession) {
    for (const m of all) {
      if (m.kind === 'tool' && m.tool) {
        const name = cleanToolName(m.tool);
        if (name) counts.set(name, (counts.get(name) || 0) + 1);
      }
    }
  }
  const sorted = [...counts.keys()].sort();
  setToolOptions([
    { value: '', label: t('search.allTypes') },
    { value: '__any__', label: t('search.anyTool') },
    ...sorted.map(n => ({ value: n, label: `${n} (${counts.get(n)})` }))
  ], keepValue);
}

// ── Result rendering ───────────────────────────────────────
/** Card marker written by the Card tool (`___CARD_HTML___{json}`) — the same
 *  payload chat.js / persistence.js feed to renderWithRegistry when they draw
 *  a tool message's card body. */
const CARD_MARKER_RE = /^___\w+_HTML___/;

/** The card payload to hand to renderWithRegistry for this row, or null when
 *  the message carries no card body. */
function cardPayloadOf(r) {
  if (r.kind !== 'tool') return null;
  const c = r.content;
  if (typeof c === 'string' && CARD_MARKER_RE.test(c)) return c;
  if (c && typeof c === 'object' && typeof c.html === 'string' && c.html) return c;
  return null;
}

/** True when the message WAS a Card delivery, so a missing/unrenderable body
 *  is a visible failure rather than a no-op (row gets an inline warning). */
function expectsCardBody(r) {
  return r.kind === 'tool' && cleanToolName(r.tool) === 'Card';
}

/** Inline warning strip inside a result row (failure must be visible, never
 *  console-only and never a silently missing card). ui-status-redesign（盘点
 *  #28，S9 同族）：行首 circle-alert 红图标 + 中性正文。 */
function mountRowNotice(rowEl, msg) {
  const existing = rowEl.querySelector('.search-result-card-warn');
  if (existing) { existing.innerHTML = statusIcon('circle-alert', 12, 'st-err') + '<span>' + escapeHtml(msg) + '</span>'; return existing; }
  const el = document.createElement('div');
  el.className = 'search-result-card-warn';
  el.setAttribute('role', 'status');
  el.innerHTML = statusIcon('circle-alert', 12, 'st-err') + '<span>' + escapeHtml(msg) + '</span>';
  rowEl.appendChild(el);
  return el;
}

/**
 * Render a historical card body inside a result row through the shared card
 * registry renderer (no bespoke card DOM). Every failure branch is surfaced in
 * the row itself.
 * @param {HTMLElement} host  the row's `.search-result-card` container
 * @param {any} payload       renderWithRegistry payload (marker string/object)
 * @param {HTMLElement} rowEl the owning result row (notice target)
 */
function mountResultCard(host, payload, rowEl) {
  const fail = (msg) => {
    host.dataset.cardState = 'failed';
    mountRowNotice(rowEl, msg);
  };
  if (!payload) { fail(t('search.cardUnavailable')); return; }
  let ok = false;
  try {
    ok = renderWithRegistry(host, payload);
  } catch (e) {
    console.debug('[chatSearch] card render threw', e);
    fail(t('search.cardRenderFailed'));
    return;
  }
  if (!ok) { fail(t('search.cardRenderFailed')); return; }
  host.dataset.cardState = 'rendered';
  // Late failure detector: a card iframe that got its srcdoc but never reported
  // a height means its own content/assets never rendered (the height protocol
  // is the only signal the parent gets from inside the sandboxed frame).
  setTimeout(() => {
    if (!host.isConnected || host.dataset.cardState !== 'rendered') return;
    const frame = host.querySelector('iframe[data-nf-card-id]');
    if (!(frame instanceof HTMLIFrameElement)) { fail(t('search.cardRenderFailed')); return; }
    if (frame.hasAttribute('srcdoc') && !frame.style.height) fail(t('search.cardLoadFailed'));
  }, 4000);
}

/** One result row element. data-key is the stable identity (sessionId:ord);
 *  data-ts / data-kind / data-attachments are the QA assertion surface.
 *  data-kind carries the full kind vocabulary ('user' | 'agent' | 'ai' |
 *  'tool') — 'agent' = the injected blue-bubble class, a class of its own. */
function resultElement(r) {
  const kw = (inputById('search-keyword')?.value || '').trim();
  // Queue #2: Pop/Card artifact rows (Canvas-openable) get data-artifact="1" —
  // the QA surface for the click-routing split + the CSS ↗ affordance.
  const artifact = popArtifactFromInput(r.tool, r.input) ? '1' : '';
  const typeBadge = r.kind === 'tool'
    ? `${escapeHtml(t('search.typeTool'))} · ${escapeHtml(cleanToolName(r.tool))}`
    : r.kind === 'user'
      ? escapeHtml(t('search.typeUser'))
      : r.kind === 'agent'
        ? escapeHtml(t('search.typeAgent'))
        : escapeHtml(t('search.typeAi'));
  const time = r.ts ? formatTime(r.ts) : '';
  const attTypes = (r.attachments || []).map(a => a.type).filter(Boolean).join(' ');
  const tpl = document.createElement('template');
  tpl.innerHTML = `<div class="search-result" id="sr-${escapeHtml(r.key)}" data-key="${escapeHtml(r.key)}" data-ts="${r.ts}" data-kind="${escapeHtml(r.kind)}" data-attachments="${escapeHtml(attTypes)}" data-artifact="${artifact}" role="option" aria-selected="false" tabindex="-1">
    <div class="search-result-head">
      <span class="search-result-session">${escapeHtml(r.sessionName)}</span>
      <span class="search-result-type type-${escapeHtml(r.kind)}">${typeBadge}</span>
      <span class="search-result-time">${escapeHtml(time)}</span>
    </div>
    <div class="search-result-preview">${highlightPreview(r.text, kw)}</div>
  </div>`;
  const el = /** @type {HTMLElement} */ (tpl.content.firstElementChild);
  // Card-bearing messages get their card body expanded right under the
  // preview; every other row keeps its exact previous DOM (zero new nodes).
  const payload = cardPayloadOf(r);
  if (payload || expectsCardBody(r)) {
    const host = document.createElement('div');
    host.className = 'search-result-card';
    el.appendChild(host);
    mountResultCard(host, payload, el);
  }
  return el;
}

/** Preview snippet centered on the first keyword match, with <mark> highlights. */
function highlightPreview(text, kw) {
  const MAX = 180;
  const flat = (text || '').replace(/\s+/g, ' ').trim();
  let start = 0;
  if (kw) {
    const idx = flat.toLowerCase().indexOf(kw.toLowerCase());
    if (idx > 60) start = idx - 60;
  }
  const slice = flat.slice(start, start + MAX);
  const prefix = start > 0 ? '…' : '';
  const suffix = start + MAX < flat.length ? '…' : '';
  if (!kw) return prefix + escapeHtml(slice) + suffix;

  // Index-based marking on the raw slice (escape each segment separately)
  const kwLower = kw.toLowerCase();
  let html = '';
  let pos = 0;
  const lower = slice.toLowerCase();
  while (pos < slice.length) {
    const idx = lower.indexOf(kwLower, pos);
    if (idx === -1) { html += escapeHtml(slice.slice(pos)); break; }
    html += escapeHtml(slice.slice(pos, idx));
    html += '<mark>' + escapeHtml(slice.slice(idx, idx + kw.length)) + '</mark>';
    pos = idx + kw.length;
  }
  return prefix + html + suffix;
}

function formatTime(ts) {
  const d = new Date(ts);
  const now = new Date();
  const sameDay = d.toDateString() === now.toDateString();
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  if (sameDay) return hh + ':' + mm;
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')} ${hh}:${mm}`;
}

/** 媒体卡的**时间**角标文案（2026-12-05 媒体类型误判批，作者报障①）。
 *
 *  改前：今天的条目只印 `00:25` —— 与视频**时长**角标同形同位（都是角上深色小胶囊），
 *  作者把它们读成「这几张图片的时长」，于是「图片被当成视频」。改后：今天的条目印
 *  「今天 00:25」，绝对日期档本就走 formatTime 的全日期形，两种形态都不可能再被
 *  读作时长；时长角标只剩视频条目有，且以 ▶ 起头。*/
function mediaTimeLabel(ts) {
  if (!ts) return '';
  const d = new Date(ts);
  const now = new Date();
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  if (d.toDateString() === now.toDateString()) return t('search.timeToday', { time: `${hh}:${mm}` });
  return formatTime(ts);
}

// ── v3.2 media grid (#491 主题二) ───────────────────────────
// The unified-index view: one grid per typed tab, grouped 本周/按月, source
// chips (全部来源/用户/助手), in-category keyword over entry fields. Entries
// are REFERENCES — thumbnails mint at render time through the single URL
// builders (inline data URI → uploads route for user refs → nf-file ticket for
// agent refs); video duration badges lazy-load via <video preload=metadata>
// (PLAN §3.4 default: zero backend change).

/** Rebuild the tab strip from CONTENT_TABS. index.html keeps its static
 *  scaffold untouched; THIS list is the normative set (v3.2: images/pop tabs
 *  retired, media/links added, date joins the roving enumeration). */
function buildTabBar() {
  const wrap = document.querySelector('#search-modal .search-tabs');
  if (!wrap) return;
  wrap.innerHTML = CONTENT_TABS.map(tab => tab === 'date'
    ? `<button type="button" class="search-tab" id="search-tab-date" role="tab" aria-selected="false" aria-haspopup="dialog" aria-expanded="false" data-tab="date"></button>`
    : `<button type="button" class="search-tab" id="search-tab-${tab}" role="tab" aria-selected="false" data-tab="${tab}"></button>`
  ).join('');
}

// Lifecycle/method contract for the chat-search UI:
//   initChatSearch() mounts one-time modal bindings; openSearchModal/closeSearchModal
//     own modal visibility, focus trapping and cleanup of transient search state.
//   buildTabBar() and mountSourceChips() own the controls' DOM construction;
//     searchSourceChips owns only the source-filter row and exposes sync/unmount.
//   chatSearch owns search data, query scheduling, result rendering, calendar
//     staging, keyboard focus/roving navigation and result-to-chat navigation.
//   Mobile adapters call the compatibility scheduleSearch() method rather than
//     owning search logic; the former mobile/searchFace.js was RETIRED in the
//     search-page-density batch (2026-11-21) — its two duties (pin scope to the
//     main session + seat 「选择文件」 inline) are this module's own (face
//     ownership = path prefix; the mobile face must not query search-face DOM).
// Method compatibility surface: initChatSearch, openSearchModal, closeSearchModal,
// scheduleSearch and stageConvScope remain the integration methods.

/** Mount the source-chip component; query/filter behavior remains here.
 *  search-page-density 批（2026-11-21）：chips 挂在自有的 `#search-filter-row`
 *  行容器里 —— 手机层「选择文件」钮由本模块 seatSelectFilesInline() 搬进同一行，
 *  桌面端该行只装 chips（几何与改前一致：仍是 .search-controls 内一行）。
 *  来源档改变 ⇒ 就地重绘当前视图（零重取、零改分页状态）。 */
function mountSourceChips() {
  const controls = /** @type {HTMLElement|null} */ (document.querySelector('#search-modal .search-controls'));
  if (!controls || sourceChips) return;
  let row = document.getElementById('search-filter-row');
  if (!row) {
    row = document.createElement('div');
    row.id = 'search-filter-row';
    row.hidden = true;
    controls.appendChild(row);
  }
  sourceRowEl = row;
  sourceChips = mountSearchSourceChips(row, {
    getSource: () => currentSource,
    onChange: (source) => {
      currentSource = source;
      syncSourceChips();
      rerenderForSource();
      logEvent('p2-source-filter', { source });
    },
  });
}

/** 手机层同行化（作者令②）：把「选择文件」钮收进来源 chips 行。
 *  由**本模块**（`#search-modal` 这座 DOM 的属主）对外提供 —— 手机层
 *  手机层 adapter（原 mobile/searchFace.js，本批退役）曾直查本面的 `#search-*`
 *  节点 —— 那是 R2 cross-face-dom 违规（面归属 = 路径前缀，mobile 模块碰
 *  `#search-*` 即红），故落点收回属主，adapter 随之整件删除。
 *  幂等：已在行内 / 行或钮缺席 = 零动作。 */
export function seatSelectFilesInline() {
  const row = document.getElementById('search-filter-row');
  const selectFiles = document.getElementById('search-select-files');
  if (!row || !selectFiles || selectFiles.parentElement === row) return false;
  row.appendChild(selectFiles);
  return true;
}

/** 手机层恒主会话（v3.6 裁定②）：默认落 current 档。
 *  同样由属主对外提供 —— 手机层不直查 `#search-scope`。幂等。 */
export function pinScopeToCurrent() {
  const scope = /** @type {(HTMLElement & {value: string})|null} */ (document.getElementById('search-scope'));
  if (!scope || scope.value === 'current') return false;
  scope.value = 'current';
  return true;
}

/** 来源档改变后的就地重绘：
 *   · 关键字检索档（streamMode='search'）⇒ 重跑检索（筛选谓词在命中收集面 ——
 *     lastResults 的行不带原始 `all`，不能靠 rebuild 视图）；
 *   · 类型网格档 ⇒ 重画网格（条目全在手，零取数）；
 *   · 浏览/锚点档 ⇒ 各会话视图按新谓词重算后整面重绘（零取数）。
 *  三条腿都不动 searchPager / 游标状态：来源筛选是视图谓词，不是数据谓词。 */
function rerenderForSource() {
  const resultsEl = searchResultsEl;
  const statusEl = searchStatusEl;
  if (!resultsEl || !statusEl) return;
  if (streamMode === 'search') { triggerSearch(); return; }
  if (MEDIA_TABS.includes(currentTab)) {
    clearResults(resultsEl);
    renderMediaGrid(resultsEl, statusEl);
    return;
  }
  if (streamSessions.every(s => !s.all || s.all.length === 0)) {
    triggerSearch();
    return;
  }
  for (const s of streamSessions) {
    s.view = buildView(s.all);
    s.start = 0;
    s.end = s.view.length;
  }
  buildModel();
  renderStreamFresh(resultsEl, statusEl);
}

/** Keep the component state synchronized without exposing its internal DOM. */
function syncSourceChips() {
  const visible = sourceChipsVisible();
  sourceChips?.sync({ visible });
  // 行容器由 mountSourceChips 现装并持有引用（零新增跨面直查）。
  if (sourceRowEl) sourceRowEl.hidden = !visible;
}

/** All index entries across the loaded sessions. */
function collectEntries() {
  const out = [];
  for (const s of streamSessions) for (const e of (s.entries || [])) out.push(e);
  return out;
}

/** The grid's data set: tab membership × source chip × in-category keyword. */
function filteredEntries() {
  let entries = collectEntries().filter(e => entryMatchesTab(e, currentTab));
  if (currentSource) entries = entries.filter(e => e.source === currentSource);
  const kw = (inputById('search-keyword')?.value || '').trim();
  if (kw) entries = entries.filter(e => entryMatchesKeyword(e, kw));
  entries.sort((a, b) => (b.ts - a.ts) || (b.msgOrd - a.msgOrd));
  return entries;
}

/** 本机路径形态判据：占位文本（`<inline image/jpeg>`）不是路径，禁拿去铸票；
 *  相对名（`image.jpg`）也不是路径（没有可读的绝对位置）。 */
function looksLikePath(ref) {
  const s = String(ref || '');
  if (!s || s.startsWith('<')) return false;
  if (/^[A-Za-z]:[\\/]/.test(s)) return true;   // Windows 绝对路径
  return s.startsWith('/') || s.includes('\\');
}

/** Thumbnail URL for one entry: inline data URI wins; user refs ride the
 *  uploads route; agent refs mint an nf-file ticket — the same two byte legs
 *  the inline faces use. Returns a promise (ticket minting is async). */
function resolveEntryThumb(e) {
  if (e.thumbRef) return Promise.resolve(e.thumbRef);
  if (!e.ref) return Promise.resolve('');
  if (e.source === 'user') {
    let url = '';
    try { url = attachmentImageUrl(e.ref) || ''; } catch { url = ''; }
    // uploads 路由只认 `…/uploads/<sid>/<file>` 一段形态；媒体网关落盘的件
    // （`D:\stand-data\media\weixin-inbound\…`）不在这条路由上 ⇒ 落到下面的
    // 铸票兜底（2026-12-05 黑缩略图修复：这些卡此前 img 空 src = 纯黑块）。
    if (url) return Promise.resolve(url);
  }
  if (!looksLikePath(e.ref)) return Promise.resolve('');
  return ticketUrl(e.ref).catch(() => '');
}

/** Image-grid thumb bytes for one agent-ref entry, via the **ledger single
 *  point** (二次加载清剿批 2026-10-24 · #816 同法): `nf:<ref>` hit = blob URL
 *  (zero fetch — the same bytes the bubble/Canvas faces already registered);
 *  miss = the existing ticketed fetch + `nfCachePut` (exactly once, so the
 *  Canvas open of that image then reuses them). Failure ⇒ the pre-batch
 *  ticketed-URL leg, verbatim. Video thumbs stay on `resolveEntryThumb`
 *  (Range/metadata-probe semantics ride the native media stack, not the
 *  byte ledger — same boundary #816 drew for <video>). */
function resolveEntryImageThumb(e) {
  if (e.thumbRef || !e.ref || e.source === 'user') return resolveEntryThumb(e);
  return nfViewerSource({ absPath: e.ref, objectUrl: null })
    .then(({ url }) => url)
    .catch(() => resolveEntryThumb(e));
}

function mediaEntryCard(e) {
  const card = document.createElement('div');
  card.className = 'search-media-card';
  card.dataset.entryType = e.type;
  card.dataset.source = e.source;
  card.dataset.ts = String(e.ts || 0);
  card.dataset.entryId = e.id;
  // 媒体直开批: the card JOINS the panel's roving enumeration — same option
  // face the result rows carry (resultElement), so setActive/moveActive/Enter
  // drive cards through the exact machinery text rows use. key = the entry id.
  card.dataset.key = e.id;
  card.id = 'sr-' + e.id;
  card.setAttribute('role', 'option');
  card.setAttribute('aria-selected', 'false');
  card.tabIndex = -1;
  if (e.type === 'image' || e.type === 'video') {
    // 无字节条目兜底（`<inline image/jpeg>` 这类历史占位：索引里只有占位文本，没有
    // 路径）⇒ 不挂空 src 的破图；破图会把 alt 文本画在角标上、盒底 = 纯黑，
    // 正是作者 2026-12-05 报障里「整块纯黑」的那几张。
    const markNoThumb = () => {
      card.classList.add('search-media-nothumb');
      card.setAttribute('aria-label', e.name);
    };
    if (e.type === 'image') {
      const img = document.createElement('img');
      img.className = 'search-media-thumb';
      img.alt = e.name;
      img.loading = 'lazy';
      img.draggable = false;
      resolveEntryImageThumb(e).then(url => {
        if (!img.isConnected) return;
        if (url) img.src = url;
        else { img.alt = ''; markNoThumb(); }
      }).catch(() => { img.alt = ''; markNoThumb(); });
      // 冷启动批④（2026-10-30 SVG 缩略图「?」占位案）：img 为主形态（网格
      // object-fit 尺寸语言），onerror 回退 <object type="image/svg+xml"> ——
      // 兜「旧账本 blob 无 MIME / 引擎不认 img 内 SVG」两形；object 形态下
      // 再错才落 search-media-broken 占位。
      img.addEventListener('error', () => {
        if (!img.isConnected || img.dataset.nfObjFallback === '1') { card.classList.add('search-media-broken'); return; }
        img.dataset.nfObjFallback = '1';
        const obj = document.createElement('object');
        obj.className = 'search-media-thumb';
        obj.type = 'image/svg+xml';
        obj.data = img.src;
        obj.setAttribute('aria-label', e.name);
        obj.addEventListener('error', () => card.classList.add('search-media-broken'));
        img.replaceWith(obj);
      });
      card.appendChild(img);
    } else {
      // 时长角标只属于**视频**条目（e.type 已由 mediaKindOf 归一：后端类型优先）。
      // 时长取浏览器自己的 metadata 探针——payload 无 duration 字段（PLAN §3.4
      // 前端懒填）。角标以 ▶ 起头（视频标记），空文本由 CSS :empty 收起。
      const vid = document.createElement('video');
      vid.className = 'search-media-thumb';
      vid.preload = 'metadata';
      vid.muted = true;
      vid.playsInline = true;
      resolveEntryThumb(e).then(url => { if (vid.isConnected && url) vid.src = url; }).catch(() => {});
      const chip = document.createElement('div');
      chip.className = 'search-media-dur';
      vid.addEventListener('loadedmetadata', () => {
        const d = Math.round(vid.duration);
        if (Number.isFinite(d) && d > 0) {
          chip.textContent = '▶ ' + Math.floor(d / 60) + ':' + String(d % 60).padStart(2, '0');
        }
      });
      card.appendChild(vid);
      card.appendChild(chip);
    }
    const name = document.createElement('div');
    name.className = 'search-media-name';
    name.textContent = e.name;
    name.title = e.name;
    card.appendChild(name);
  } else if (e.type === 'link') {
    const icon = document.createElement('div');
    icon.className = 'search-media-ext link';
    icon.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/></svg>';
    const body = document.createElement('div');
    body.className = 'search-media-linkbody';
    const label = document.createElement('div');
    label.className = 'search-media-name';
    label.textContent = e.name;
    const url = document.createElement('div');
    url.className = 'search-media-url';
    url.textContent = e.ref;
    body.append(label, url);
    card.append(icon, body);
  } else {
    const icon = document.createElement('div');
    icon.className = 'search-media-ext' + (e.ext ? '' : ' generic');
    icon.textContent = (e.ext || 'file').toUpperCase().slice(0, 4);
    const body = document.createElement('div');
    body.className = 'search-media-linkbody';
    const label = document.createElement('div');
    label.className = 'search-media-name';
    label.textContent = e.name;
    label.title = e.ref || e.name;
    body.appendChild(label);
    card.append(icon, body);
  }
  // Source badge (user / assistant) — the alignment marker (主题三).
  const badge = document.createElement('span');
  badge.className = 'search-media-source src-' + e.source;
  badge.textContent = t(e.source === 'user' ? 'search.sourceUser' : 'search.sourceAgent');
  card.appendChild(badge);
  const time = document.createElement('span');
  time.className = 'search-media-time';
  time.textContent = mediaTimeLabel(e.ts);
  card.appendChild(time);
  // C5 多选：Cmd/Ctrl 点选、Shift 范围（卡片的直开单击语义保留给裸点）。
  card.addEventListener('click', (ev) => {
    if ((fileSelectionMode && currentTab === 'files') || ev.metaKey || ev.ctrlKey || ev.shiftKey) {
      ev.preventDefault();
      ev.stopPropagation();
      const idx = modelKeys.get(e.id);
      if (idx === undefined) return;
      if (ev.shiftKey) multiRangeTo(idx);
      else multiToggleAt(idx);
      return;
    }
    activateMediaEntry(e);
  });
  return card;
}

function routeSelectedFile(file) {
  if (file.kind === 'file') {
    // 跨机 Pop 批（2026-11-29）：popArtifactFromInput 对引用对象回传 device ——
    // 搜索结果重开远端件走同一唯一开面的来源取件腿；本地件行为逐字节不变。
    if (file.device) openPopArtifact(file.filePath, file.title, file.device, file.filePath);
    else openPopArtifact(file.filePath, file.title);
    return;
  }
  const resolver = file.source === 'user'
    ? (p) => { try { return attachmentImageUrl(p) || ''; } catch { return ''; } }
    : undefined;
  const item = { kind: file.kind, name: file.title, path: file.filePath, src: file.thumbRef || '', resolver };
  routeMediaClick(item, openPopArtifact, () => openMediaLightbox(item));
}

/** Grid activation: media (image/video) opens the in-app preview (gallery /
 *  lightbox, via the routeMediaClick single point) **on top of the search
 *  surface**: the search panel stays open so closing the preview returns to
 *  the search state (query / tab / source / results / scroll), 2026-12-05.
 *  File → the workspace-open-item single point, act-and-exit (v2 ruling: the
 *  Canvas tab is a real face swap, so the panel closes); link → a new tab.
 *  mobile-image-lightbox 批（2026-11-17）：手机图片改开画廊（routeMediaClick
 *  手机腿），当前结果集内的全部图片为组（左右滑切图）。 */
function activateMediaEntry(e) {
  if (e.type === 'image' || e.type === 'video') {
    // 🔴 预览是**浮层/系统页**（gallery 灯箱 z 400 > 搜索面 z 300；视频走系统直开），
    // 不是替身面 ⇒ 搜索面必须留在下面（2026-12-05 作者报障②「我退出图片预览应该
    // 还是在搜索这个界面而不是回到主会话界面」）。改前这里先 closeSearchModal()
    // 再开预览：预览一关，露出的就是主会话，且 closeSearchModal 的
    // resetSearchState 语义会连查询词/筛选/结果/滚动位一起清掉。文件条目仍走
    // act-and-exit（Canvas 页签是真正换面，下面那段不变）。
    const itemOf = (r) => ({
      kind: r.type,
      name: r.name,
      src: r.thumbRef || '',
      path: r.ref || '',
      resolver: r.source === 'user'
        ? (p) => { try { return attachmentImageUrl(p) || ''; } catch { return ''; } }
        : undefined,
    });
    const item = itemOf(e);
    // 图组 = 当前结果集（lastResults）内的全部图片；视频/文件不入组。
    const pics = (lastResults || []).filter((r) => r && r.type === 'image');
    const gi = pics.indexOf(e);
    const group = gi >= 0 ? pics.map(itemOf) : undefined;
    routeMediaClick(
      group ? group[gi] : item,
      openPopArtifact,
      () => openMediaLightbox(item),
      group,
      gi >= 0 ? gi : undefined
    );
  } else if (e.type === 'file') {
    // Act-and-exit, mirroring the artifact-row routing (v2 ruling): the modal
    // closes and the file opens in Canvas through the single point.
    if (e.ref) {
      closeSearchModal();
      openPopArtifact(e.ref, e.name);
    }
  } else if (e.type === 'link') {
    window.open(e.ref, '_blank', 'noopener');
  }
}

/** Fresh grid render: time groups → headers → card grids. */
function renderMediaGrid(resultsEl, statusEl) {
  syncSourceChips();
  activeIndex = -1;
  const entries = filteredEntries();
  lastTotal = entries.length;
  // 媒体直开批: the grid JOINS the panel's roving enumeration — entries ride
  // lastResults under their own ids so ArrowUp/Down + Enter run the SAME
  // machinery the result rows use (setActive/moveActive + the Enter branch);
  // the cards carry the matching data-key/id/role=option face. The text path
  // never sees this state: buildModel rebuilds lastResults on every switch.
  lastResults = entries;
  modelKeys = new Map(entries.map((en, i) => [en.id, i]));
  renderedCount = entries.length;
  if (!entries.length) {
    const kw = (inputById('search-keyword')?.value || '').trim();
    resultsEl.innerHTML = kw
      ? `<div class="search-hint">${escapeHtml(t('search.noResults'))}<br>${escapeHtml(t('search.noResultsSuggestion'))}</div>`
      : `<div class="search-hint">${escapeHtml(t('search.emptyCategory'))}</div>`;
    statusEl.textContent = statusSummary();
    return;
  }
  clearResults(resultsEl);
  statusEl.textContent = statusSummary();

  // C4 分批渲染：首块 RENDER_BATCH 张卡立刻上屏（Top Hit 预选契约不变），
  // 尾部哨兵可见时续渲下一块（与文本行 renderNextBatch 的
  // RENDER_BATCH/IntersectionObserver 同思路）——千级条目的网格不再一次
  // 性卡主线程。分组边界跨块时先封口旧 grid、再开新组的 header+grid。
  mediaGridObserver?.disconnect();
  const groups = groupEntriesByTime(entries, new Date());
  let pi = 0, ci = 0, gridEl = null, firstPainted = false;

  const openGroup = (g) => {
    if (g.key !== 'undated') {
      const header = document.createElement('div');
      header.className = 'search-media-group-header';
      header.textContent = g.key === 'week'
        ? t('search.groupThisWeek')
        : t('search.groupMonth', { n: g.m0 + 1 });
      resultsEl.appendChild(header);
    }
    gridEl = document.createElement('div');
    gridEl.className = 'search-media-grid';
    resultsEl.appendChild(gridEl);
  };

  const paintNext = () => {
    let painted = 0;
    while (pi < groups.length && painted < RENDER_BATCH) {
      const g = groups[pi];
      if (!gridEl) openGroup(g);
      const take = Math.min(g.entries.length - ci, RENDER_BATCH - painted);
      for (let k = 0; k < take; k++) gridEl.appendChild(mediaEntryCard(g.entries[ci++]));
      painted += take;
      if (ci >= g.entries.length) { pi++; ci = 0; gridEl = null; }
    }
    if (!firstPainted) {
      firstPainted = true;
      if (entries.length) setActive(0);   // Top-Hit contract（同 renderStreamFresh）
    }
    // 仍有未渲块 ⇒ 尾部挂哨兵，可见续渲；渲完 ⇒ 摘哨兵。
    mediaGridObserver?.disconnect();
    mediaGridObserver = null;
    if (pi < groups.length || ci < (groups[pi]?.entries.length || 0)) {
      const sentinel = document.createElement('div');
      sentinel.className = 'search-sentinel';
      resultsEl.appendChild(sentinel);
      const ob = new IntersectionObserver((obs) => {
        for (const en of obs) {
          if (en.isIntersecting) { paintNext(); break; }
        }
      }, { root: resultsEl });
      ob.observe(sentinel);
      mediaGridObserver = ob;
    }
  };

  paintNext();
}

// ── Result activation ───────────────────────────────────────
/**
 * Activate a result row (click or Enter). Pop/Card artifact messages (with a
 * Canvas-openable filePath — same detection as the message bubble's Pop card)
 * open the content DIRECTLY in Canvas, no message jump; everything else
 * locates-and-jumps in the MAIN session (scroll + highlight, 弹窗退场批①
 * 2026-10-31: the v2 message float window is retired). The modal closes in
 * both cases (act-and-exit).
 */
function activateResult(res) {
  const art = popArtifactFromInput(res.tool, res.input);
  if (art) {
    closeSearchModal();
    openPopArtifact(art.filePath, art.title);
    return;
  }
  jumpToResult(res);
}

// ── Jump to message（弹窗退场批①：考古回退 21fab56d5 口径 + msgQuote 滚动纪律）──
// DOM matching normalizes away whitespace and non-alphanumeric characters so
// markdown formatting (**bold**, `code`, list bullets) doesn't break the match.
const stripForMatch = (s) => (s || '').replace(/[^\p{L}\p{N}]/gu, '').toLowerCase();

// The chat view initially renders only the newest 50 messages and pages older
// history on scroll-to-top, so a search hit can sit far outside the loaded
// window — a pure DOM scan fails "most of the time" (2026-08-18 user report).
// scrollToMessage therefore drives the same WS pagination the scroll listener
// uses: while the target is unmatched and the view has older pages, request
// them (50 at a time) and retry, up to JUMP_MAX_PAGES / JUMP_DEADLINE_MS.
const JUMP_TICK_MS = 250;
const JUMP_MAX_PAGES = 40;        // 40 × 50 = 2000 messages of lookback
const JUMP_DEADLINE_MS = 25000;   // overall budget

function jumpToResult(res) {
  // 3(b)：会话档行跳会话窗（jumpToConvResult）——主会话锚点/分页机制全不适用。
  if (convScope) { jumpToConvResult(res); return; }
  // 跳转回位胶囊（作者令 2026-11-01）：先于任何 DOM/滚动变更捕获跳转前锚点
  // （跨会话跳转在模块内主动清锚 = 不设胶囊，锚住在另一条会话流里无法保真）。
  captureReturnAnchor(res);
  closeSearchModal();
  // 手机层：检索面收编在「搜索」页里——关闭后回**聊天根**再定位。首版走 goHome，
  // 当时 home='chat'，语义等价；12-08 d3b4044f7（点消息 Tab 回消息列表批）把
  // 默认首页改为 'messages' 后，goHome 会把聊天页一并弹出 ⇒ 定位发生在被消息
  // 列表盖住的 #main 里，作者看到的就是「点结果没跳转、直接退出了」（2026-12-08
  // 报障；tmp/mobile-jump-repro 取证：栈 ['messages','chat','search'] →
  // ['messages']，mf-page-open=true）。改 popToPage('chat')：只弹搜索页及其上
  // 的层，聊天页保留原地；聊天页不在栈（理论边缘）再 navigateTo('chat') 兜底。
  if (document.body.classList.contains('mobile-layer')) {
    import('./mobile/navController.js').then((m) => {
      m.popToPage('chat');
      if (!m.navState().stack.includes('chat')) m.navigateTo('chat');
    }).catch(() => { /* 导航缺席：聊天根本就在场 */ });
  }
  // 跨会话：切会话是异步腿（history 重放落后一拍），scrollToMessage 的
  // pendingInitialLoad 闸保证初载完成前不发分页请求。
  if (res.sessionId && res.sessionId !== state.activeSessionId) {
    import('./sidebar.js').then(({ switchToSession }) => {
      switchToSession(res.sessionId);
    }).catch(() => { /* 切换失败：scrollToMessage 的同会话守卫会静默收口 */ });
  }
  scrollToMessage(res, { pages: 0, start: Date.now(), settleTicks: 0 });
}

/**
 * 3(b) 会话档跳转：关闭面板 → 开该会话窗（messages.openConversation，好友/群/
 * 设备三窗同一入口；手机层 watchChatModal 收编链自动接管）→ `revealMessage`
 * （会话窗既有跳转缝，2026-10-31 搜索批：自带 keyset 翻旧页 + 滚动居中 + 闪烁）。
 * 跳转回位胶囊不设——锚住在另一条会话流里无法保真（jumpToResult 跨会话裁定同源）。
 * `res.ord` = 真实消息 id（normalizeConv 覆写）；定位失败 = 可见 toast，不静默。
 * @param {any} res 会话档结果行（{sessionId: conversationId, ord: messageId}）
 */
async function jumpToConvResult(res) {
  closeSearchModal();
  // 🔴 会话档跳转**不走 goHome**（2026-11-06 C5 实证批）：面板是从**会话窗**（手机
  // 「会话」页）里调起的——closeSearchModal 摘 .on ⇒ CLOSE_WATCH 弹回「会话」页，
  // 窗还开着（同一会话）。jumpToResult 的 goHome 腿在这里是**复制错位**：它把
  // 「会话」页一并弹掉 ⇒ closePageFace('conversation') 的异步 closeChat 链与紧接着
  // 的 openConversation 赛跑（closeChat 摘 overlay ⇒ watchChatModal 对账「弹页」
  // ⇒ 又一轮 closePageFace ⇒ closeChat 落在**新窗**头上把整窗摘除，实测
  // reveal=true 后整窗消失）。跳转 = 直接 openConversation（幂等整建）+ revealMessage。
  try {
    const msg = await import('./messages.js');
    await msg.openConversation(res.sessionId);
    const ok = await msg.revealMessage(res.ord);
    if (!ok) window.__showToast?.(t('search.jumpFailed'), 'error');
  } catch (e) {
    console.debug('[chatSearch] conv jump failed', e && e.message);
    window.__showToast?.(t('search.jumpFailed'), 'error');
  }
}

/**
 * 在主会话/Bot 会话窗口内定位并高亮一条已切换到该会话的消息（供 socialSearchCore 跳转复用）。
 * @param {{ sessionId: string, text?: string, ts?: number }} opts
 */
export function revealSessionMessage({ sessionId, text = '', ts = 0 }) {
  if (!sessionId) return;
  scrollToMessage(
    { sessionId, kind: 'message', text: String(text || ''), ts: Number(ts) || 0 },
    { pages: 0, start: Date.now(), settleTicks: 0 }
  );
}

/**
 * @param {HTMLElement} el
 * @param {string} [matchedSnippet]
 */
function flashRow(el, matchedSnippet = '') {
  const chat = chatViews.primary?.dom?.chat;
  const row = /** @type {HTMLElement} */ (el.closest('.row') || el);
  if (chat) {
    chat.querySelectorAll('.row.nf-search-reveal').forEach((r) => {
      if (r !== row) r.classList.remove('nf-search-reveal');
    });
  }
  if (document.documentElement.classList.contains('nf-hide-main-non-report')) {
    const rowHidden = getComputedStyle(row).display === 'none';
    const filteredEl = row.querySelector('.nf-main-filtered');
    const originalEl = row.querySelector('.nf-main-original');
    const hitInOriginalOnly = !!(
      matchedSnippet &&
      filteredEl &&
      originalEl &&
      !stripForMatch(filteredEl.textContent).includes(matchedSnippet) &&
      stripForMatch(originalEl.textContent).includes(matchedSnippet)
    );
    if (rowHidden || hitInOriginalOnly) {
      row.classList.add('nf-search-reveal');
    }
  }
  expandGroupContaining(el); // #346 E10: reveal collapsed turn before scrolling
  // 就近滚容器（overflow-y auto/scroll 的最近祖先）内平滑居中——禁
  // scrollIntoView（泄漏进 overflow:hidden 祖先，msgQuote.js 同纪律）。
  let scroller = el.parentElement;
  while (scroller && scroller !== document.body) {
    const oy = getComputedStyle(scroller).overflowY;
    if (oy === 'auto' || oy === 'scroll') break;
    scroller = scroller.parentElement;
  }
  if (scroller && scroller !== document.body) {
    const fr = scroller.getBoundingClientRect();
    const nr = el.getBoundingClientRect();
    const max = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
    const top = Math.max(0, Math.min(max,
      scroller.scrollTop + (nr.top - fr.top) - Math.max(0, (scroller.clientHeight - nr.height) / 2)));
    scroller.scrollTo({ top, behavior: 'smooth' });
    // 跳转回位胶囊（作者令 2026-11-01）：定位成功即落地出胶囊；top = 落地滚动的
    // 目标位（searchReturnPill 的到位豁免用它区分「程序滚动」与「用户滚离」）。
    armReturnPill(top);
  }
  el.classList.remove('search-hit-flash');
  void el.offsetWidth;   // restart the flash animation on repeat jumps
  el.classList.add('search-hit-flash');
  setTimeout(() => el.classList.remove('search-hit-flash'), 1800);
}

/**
 * @param {any} res search result ({sessionId, kind, text, summary, content, ts})
 * @param {{pages:number, start:number, settleTicks:number}} st jump state
 */
function scrollToMessage(res, st) {
  if (st.done) return;
  const pv = chatViews.primary;
  const chat = pv?.dom?.chat;
  if (!chat) return;
  // User navigated away mid-jump — abort silently.
  if (state.activeSessionId !== res.sessionId) return;

  // 1. Text-snippet match (primary, human-meaningful). Tool cards localize
  //    label/summary at render time, so under a non-English UI the raw summary
  //    heading the joined text never matches the DOM (#41). Try candidates in
  //    order: content (rendered verbatim in the card body — locale-independent),
  //    then the raw summary and the legacy joined text (keeps the English-UI
  //    path intact). Non-tool kinds keep the single legacy snippet.
  const candidates = res.kind === 'tool'
    ? [res.content, res.summary, res.text]
    : [res.text];
  const snippets = [];
  for (const cand of candidates) {
    const s = stripForMatch(cand).slice(0, 40);
    if (s.length >= 4 && !snippets.includes(s)) snippets.push(s);
  }
  for (const snippet of snippets) {
    const rows = chat.querySelectorAll('.row, .tool-card');
    for (const el of rows) {
      if (stripForMatch(el.textContent).includes(snippet)) { st.done = true; flashRow(/** @type {HTMLElement} */ (el), snippet); return; }
    }
  }
  // 2. Exact-timestamp fallback — covers image-only / very short messages
  //    whose stripped snippet is under 4 chars (the duration badge carries
  //    data-ts epoch ms). Tool/agent/ask rows normalize to ts=0 and skip.
  if (res.ts) {
    const badge = chat.querySelector(`[data-ts="${res.ts}"]`);
    const row = badge?.closest('.row, .tool-card');
    if (row) { st.done = true; flashRow(row); return; }
  }

  // 3. Not in the loaded window — prefer 1-shot backend locateHistoryAnchor
  //    before falling back to serial WS pagination.
  const p = pv.pagination;
  const expired = Date.now() - st.start > JUMP_DEADLINE_MS;
  if (st.anchorPending && !expired) {
    setTimeout(() => scrollToMessage(res, st), JUMP_TICK_MS);
    return;
  }

  if (!expired && p && !p.pendingInitialLoad && !p.loading && p.hasMore && p.offset > 0 && !st.anchorRequested) {
    st.anchorRequested = true;
    st.anchorPending = true;
    const requestId = `ha-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
    st.anchorRequestId = requestId;
    const rawPrefix = candidates.find(c => typeof c === 'string' && c.trim().length > 0) || '';
    const textPrefix = rawPrefix.trim().slice(0, 80);
    const role = res.kind === 'user' ? 'user' : undefined;
    let anchorTimer = null;
    const cleanupAnchor = () => {
      window.removeEventListener('nf-history-anchor-result', onAnchor);
      if (anchorTimer) { clearTimeout(anchorTimer); anchorTimer = null; }
    };
    const onAnchor = (ev) => {
      const detail = ev?.detail;
      if (!detail || detail.requestId !== requestId) return;
      cleanupAnchor();
      st.anchorPending = false;
      if (state.activeSessionId !== res.sessionId) { st.done = true; return; }
      if (detail.applied) {
        st.anchorApplied = true;
        setTimeout(() => scrollToMessage(res, st), 0);
        return;
      }
      if (detail.found === false && !detail.error) {
        st.done = true;
        (/** @type {any} */ (window)).__showToast?.(
          t(res.origin === 'archive' ? 'search.jumpArchived' : 'search.jumpFailed'), 'error');
        return;
      }
      st.anchorFallback = true;
      setTimeout(() => scrollToMessage(res, st), 0);
    };
    window.addEventListener('nf-history-anchor-result', onAnchor);
    anchorTimer = setTimeout(() => {
      cleanupAnchor();
      if (!st.anchorPending) return;
      st.anchorPending = false;
      st.anchorFallback = true;
    }, 5000);
    sendWs({
      type: 'locateHistoryAnchor',
      sessionId: res.sessionId,
      requestId,
      ...(res.ts ? { ts: res.ts } : {}),
      ...(role ? { role } : {}),
      ...(textPrefix ? { textPrefix } : {}),
      currentOffset: p.offset,
    });
    setTimeout(() => scrollToMessage(res, st), JUMP_TICK_MS);
    return;
  }

  if (!expired && st.anchorFallback && p && !p.pendingInitialLoad && !p.loading && p.hasMore && p.offset > 0 && st.pages < JUMP_MAX_PAGES) {
    p.loading = true;
    st.pages++;
    sendWs({ type: 'getHistory', sessionId: res.sessionId, limit: 50, beforeIndex: p.offset });
  } else if (!expired && p && !p.pendingInitialLoad && !p.loading && (!p.hasMore || st.anchorApplied)) {
    // History fully loaded (or anchor window applied) and still no match — allow a few settle ticks for
    // deferred markdown rendering, then give up.
    if (++st.settleTicks > 4) {
      st.done = true;
      (/** @type {any} */ (window)).__showToast?.(
        t(res.origin === 'archive' ? 'search.jumpArchived' : 'search.jumpFailed'), 'error');
      return;
    }
  } else if (expired) {
    st.done = true;
    (/** @type {any} */ (window)).__showToast?.(
      t(res.origin === 'archive' ? 'search.jumpArchived' : 'search.jumpFailed'), 'error');
    return;
  }
  setTimeout(() => scrollToMessage(res, st), JUMP_TICK_MS);
}

// Re-apply labels when the locale changes while the modal is open.
// Rendered results are re-drawn too so badges/status stay localized; the
// calendar grid (weekday header / month names) re-renders as well.
window.addEventListener('locale-changed', () => {
  // 跨面直查零新增（R2 基线只许减不许增）：overlay/pop/results/status 一律读
  // 模块级现装缓存（openSearchModal / openCalendar / renderStreamFresh 维护）。
  if (!searchOverlayEl?.classList.contains('on')) return;
  renderStaticLabels();
  syncTabsUI();
  if (calOpen && calPopEl) {
    renderCalendar(calPopEl);
  }
  // Redraw the rendered window in the new locale (badges/times are localized).
  const resultsEl = searchResultsEl;
  const statusEl = searchStatusEl;
  if (resultsEl && (lastResults.length || MEDIA_TABS.includes(currentTab))) {
    renderStreamFresh(resultsEl, /** @type {HTMLElement} */ (statusEl));
  }
});
