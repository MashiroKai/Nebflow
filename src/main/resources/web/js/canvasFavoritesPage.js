// canvasFavoritesPage.js — 收藏页（2026-11-23 收藏 r2 · 微信收藏形态）。
//
// 作者令：工作台新增「收藏」栏，点进去 = 独立收藏页：顶栏（返回 + 标题「收藏」）、搜索框、
// 分类 tab（笔记 / 图片与视频 / 文件 / 链接——仅显示实际存在的类型）、条目卡片列表
// （标题 + 摘要两行 + 来源 + 日期 + 右侧缩略图 / 类型角标）；点条目 = canvas 打开。
// 数据与失效判定复用 canvasFavorites.js（单源）；分类/过滤纯逻辑在 canvasFavoritesCore.js。
//
// 手机面板顶栏单源批（2026-11-30 作者反馈 IMG_2117 + 23:47 标准参照 = 个人主页）：
// 页面顶栏不再自建 `.cfp-bar`（朴素 ‹ + 居中标题与其它详情页明显不一致），改经
// 共享工厂 buildPanelPageHeader 挂悬浮胶囊壳（返回键 + 页名胶囊 + 动作槽）；
// 桌面侧栏实例改挂 panel-header / panel-title 共享族。单源闸
// scripts/check-panel-header-single-source.mjs 钉死本纪律。
//
// 路径显示批（同日 IMG_2117）：条目来源行不再原样渲染引擎归一化后的扩展长度
// 前缀绝对路径（`\\?\…` / `//?/…`）——显示层走 displayPath 短路径（身份键与
// 存储不动，路径身份归一在 bug/canvas-ask-file-binding 批）；完整原始路径仍经
// title / 悬浮 / 长按可读。
//
// 顶栏/搜索悬浮批量（作者 2026-12-05 08:25 手机实测 `link.mystand.space` 四条）：
//   · 搜索展开改「第二行」（与 canvas ask 同构：入口钮在顶栏、展开体自占一行），
//     顶栏（返回钮 / 页名胶囊）恒可见可点 —— 旧形态是搜索条压在顶栏同一行上、
//     顶栏整条 opacity 0 让位（css/canvasFavorites.css `:has(...)` 块，本批删除），
//     即作者所指「遮挡返回按钮和收藏胶囊」；
//   · 生长动画锚点 = 顶栏右上搜索钮（transform-origin 对准钮心，见 CSS ②块），
//     形变 = opacity + translate + scale 组合，reduced-motion 退化为无位移淡入；
//   · 单一分类不渲染 tab 行（只存在「笔记」一类时那行灰字就是它的 tab 标签，
//     作者「把下面那个笔记的文字去掉」＝单类不占位；两类以上仍照常出 tab）；
//   · 顶栏全部悬浮件走既有共享族（`.mobile-back-btn.g2-fab` / `.mobile-panel-
//     capsule.nf-glass` / 本批新增的 `.g2-fab` 搜索钮 / `.nf-glass` 搜索胶囊），
//     材质与投影单源 = css/glass.css + css/searchField.css，零新造风格。
import { t } from './i18n.js';
import { createIconsIn } from './utils.js';
import {
  loadFavorites, openFavorite, onFavoritesChange, syncFavoritesFromEngine, checkFavoriteStatus, removeFavoriteFromPage, FAV_STAR_PATH,
} from './canvasFavorites.js';
import { favKind, presentTabs, filterFavorites, extOf, displayPath } from './canvasFavoritesCore.js';
import { buildFieldShell } from './socialSearchCore.js';
import { buildPanelPageHeader } from './mobile/panelHeader.js';
import { registerOverlayBack } from './gesture/backSwipe.js';

const PAGE_ID = 'canvas-fav-page';
/** 无限滚动：每批渲染条数。 */
const BATCH = 30;
let pathTooltip;
function hidePathTooltip() { if (pathTooltip) pathTooltip.hidden = true; }
function showPathTooltip(row, path, keyboard = false) {
  if (!pathTooltip) {
    pathTooltip = document.createElement('div');
    pathTooltip.className = 'cfp-path-tooltip';
    pathTooltip.setAttribute('role', 'tooltip');
    pathTooltip.tabIndex = 0;
    pathTooltip.addEventListener('blur', hidePathTooltip);
    document.body.appendChild(pathTooltip);
  }
  pathTooltip.textContent = path;
  pathTooltip.classList.toggle('is-keyboard', keyboard);
  pathTooltip.hidden = false;
  const anchor = row.getBoundingClientRect();
  const tip = pathTooltip.getBoundingClientRect();
  const margin = 8;
  const left = Math.max(margin, Math.min(anchor.right + margin, innerWidth - tip.width - margin));
  const below = anchor.bottom + margin;
  const top = Math.max(margin, Math.min(below + tip.height <= innerHeight - margin ? below : anchor.top - tip.height - margin, innerHeight - tip.height - margin));
  pathTooltip.style.left = `${left}px`;
  pathTooltip.style.top = `${top}px`;
}

const TAB_LABEL = {
  note: () => t('canvas.favPage.tab.note'),
  media: () => t('canvas.favPage.tab.media'),
  file: () => t('canvas.favPage.tab.file'),
  link: () => t('canvas.favPage.tab.link'),
};
const KIND_LABEL = {
  note: () => t('canvas.favPage.kind.note'),
  media: () => t('canvas.favPage.kind.media'),
  pdf: () => t('canvas.favPage.kind.pdf'),
  file: () => t('canvas.favPage.kind.file'),
};

/** 日期文案：当天 = 时分；其余 = 月/日（跨年带年）。 */
function formatDate(ms) {
  if (!ms) return '';
  const d = new Date(ms);
  const now = new Date();
  if (d.toDateString() === now.toDateString()) {
    return d.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' });
  }
  const sameYear = d.getFullYear() === now.getFullYear();
  return d.toLocaleDateString(undefined, sameYear
    ? { month: 'numeric', day: 'numeric' }
    : { year: 'numeric', month: 'numeric', day: 'numeric' });
}

/** 右侧缩略图 / 类型角标。图片 = 真缩略图（nfTicket URL，浏览器按需拉取）；PDF = 红色文件角标；其它 = 扩展名角标。
 *  @param {import('./canvasFavoritesCore.js').FavoriteEntry} entry */
async function buildThumb(entry) {
  const kind = favKind(entry.path);
  const el = document.createElement('div');
  el.className = `cfp-thumb cfp-thumb-${kind}`;
  if (kind === 'media') {
    try {
      const { ticketUrl } = await import('./nfTicket.js');
      const url = await ticketUrl(entry.path);
      const img = document.createElement('img');
      img.alt = '';
      img.loading = 'lazy';
      img.src = url;
      el.appendChild(img);
    } catch (_) {
      el.textContent = extOf(entry.path).toUpperCase();
    }
  } else if (kind === 'pdf') {
    const badge = document.createElement('span');
    badge.className = 'cfp-pdf-badge';
    badge.textContent = 'PDF';
    el.appendChild(badge);
  } else {
    el.textContent = (extOf(entry.path) || 'TXT').toUpperCase().slice(0, 4);
  }
  return el;
}

/** 构建收藏页（overlay 根）。
 *  @param {() => void} onClose
 *  @param {(() => void)|undefined} onOpened
 *  @param {{ searchOpen?: boolean }} [opts] searchOpen：搜索行初始展开（桌面侧栏实例 =
 *    true —— 它没有顶栏动作槽，唤出钮只属于手机浮层；手机浮层 = false，入口是搜索钮）。 */
function buildPage(onClose, onOpened, opts = {}) {
  const page = document.createElement('section');
  page.id = PAGE_ID;
  page.className = 'cfp-page';
  page.setAttribute('role', 'dialog');
  page.setAttribute('aria-label', t('canvas.favPage.title'));

  // 搜索钮 = 顶栏右动作槽的唯一成员（共享 .g2-fab 圆钮族：材质/描边/48 档/按压
  // 与返回钮同源，零私有几何）。语义 = 搜索开关：**同一颗钮、同一个放大镜图标**
  // 展/收两态都用（作者 2026-12-05 11:54：右侧那颗叉号意义不明 ⇒ 展开态不换图标，
  // 只用激活态底色表达「已展开」）；× 只属于输入框内部的清空键。
  const SEARCH_ROW_ID = 'cfp-search-row';
  const searchBtn = document.createElement('button');
  searchBtn.type = 'button';
  searchBtn.className = 'cfp-search-btn g2-fab';
  searchBtn.setAttribute('aria-expanded', 'false');
  searchBtn.setAttribute('aria-controls', SEARCH_ROW_ID);
  { // 唯一图标（放大镜）；两态共用，不做 叉/镜 图标切换。
    const ic = document.createElement('i');
    ic.setAttribute('data-lucide', 'search');
    ic.setAttribute('aria-hidden', 'true');
    searchBtn.appendChild(ic);
  }
  /** 提示/无障碍文案随态：未展开「搜索」，已展开「收起搜索」（同一颗钮的开关语义）。 */
  function paintSearchBtnLabel(open) {
    const label = t(open ? 'canvas.favPage.searchClose' : 'canvas.favPage.searchBtn');
    searchBtn.title = label;
    searchBtn.setAttribute('aria-label', label);
    searchBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
  }

  // 顶栏 = 共享悬浮胶囊壳（panel-header-single-source 闸；作者 23:47 标准参照
  // = 个人主页）：左 48 圆返回键 + 居中页名胶囊 + 右动作槽（本页挂搜索钮）。
  const bar = buildPanelPageHeader({
    label: t('canvas.favPage.title'), onBack: () => onClose(), actions: [searchBtn],
  });

  // 第二行搜索行：流内独立一行（非浮层压在顶栏上），收起 = 零高 + 不可见不可点。
  const search = document.createElement('div');
  search.className = 'cfp-search cfp-search-row';
  search.id = SEARCH_ROW_ID;
  const input = document.createElement('input');
  input.type = 'text';
  input.autocomplete = 'off';
  input.className = 'cfp-search-input';
  const { shell } = buildFieldShell(input, { placeholder: t('canvas.favPage.search') });
  shell.classList.add('cfp-search-field');
  shell.setAttribute('aria-label', t('canvas.favPage.search'));
  input.classList.add('mh-search-input');
  search.appendChild(shell);
  if (typeof lucide !== 'undefined') createIconsIn(search);
  createIconsIn(searchBtn);

  // 分类 tab（仅实际存在的类型）。
  const tabs = document.createElement('div');
  tabs.className = 'cfp-tabs';
  tabs.setAttribute('role', 'tablist');

  const body = document.createElement('div');
  body.className = 'cfp-body';
  const list = document.createElement('div');
  list.className = 'cfp-list';
  body.appendChild(list);

  const pageBody = document.createElement('div');
  pageBody.className = 'mobile-page-body cfp-page-body';
  pageBody.append(search, tabs, body);
  page.append(bar, pageBody);

  const state = { tab: '', query: '', shown: 0, items: [], gen: 0, searchOpen: !!opts.searchOpen };

  /** 搜索行开合单点（收/展两态都只翻这一个判据；CSS 见 canvasFavorites.css ②块）。
   *  契约（作者 2026-12-05 11:54 裁定后保持前后一致）：**收起即清查询**——否则
   *  过滤后的列表留在屏上却看不出为什么；只想清词不收起 ⇒ 用输入框内的清空键
   *  （`.sf-field-clear`，有词才出现、清词不收起）。 */
  function setSearchOpen(open, { focus = true } = {}) {
    if (state.searchOpen === open) return;
    state.searchOpen = open;
    search.classList.toggle('is-open', open);
    paintSearchBtnLabel(open);
    if (open) {
      if (focus) requestAnimationFrame(() => input.focus({ preventScroll: true }));
      return;
    }
    if (state.query) {
      input.value = '';
      state.query = '';
      paintList();
    }
    input.blur();
  }
  searchBtn.addEventListener('click', (event) => {
    event.stopPropagation();
    setSearchOpen(!state.searchOpen);
  });
  input.addEventListener('keydown', (event) => {
    if (event.key !== 'Escape') return;
    // Esc = 收回搜索行（不关页）；页级 Esc 关页由 closeFavoritesPage 的 document 腿管。
    event.preventDefault();
    event.stopPropagation();
    setSearchOpen(false);
  });
  search.classList.toggle('is-open', state.searchOpen);
  paintSearchBtnLabel(state.searchOpen);

  function paintTabs() {
    const present = presentTabs(loadFavorites());
    if (state.tab && !present.includes(state.tab)) state.tab = '';
    tabs.replaceChildren();
    // 单一分类不渲染 tab 行：一个 tab 不构成选择，只是把分类名重复成一行灰字
    // （作者 2026-12-05「下面那个笔记的文字去掉」）。两类以上照常出 tab。
    tabs.hidden = present.length <= 1;
    for (const id of present) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'cfp-tab' + (state.tab === id ? ' is-on' : '');
      b.setAttribute('role', 'tab');
      b.setAttribute('aria-selected', state.tab === id ? 'true' : 'false');
      b.dataset.tab = id;
      b.textContent = TAB_LABEL[id]();
      b.addEventListener('click', () => {
        state.tab = state.tab === id ? '' : id;
        paintTabs();
        paintList();
      });
      tabs.appendChild(b);
    }
  }

  function renderBatch() {
    const gen = state.gen;
    const from = state.shown;
    const to = Math.min(state.items.length, from + BATCH);
    state.shown = to;
    for (let i = from; i < to; i++) {
      const entry = state.items[i];
      const row = document.createElement('button');
      row.type = 'button';
      row.className = 'cfp-row';
      row.dataset.favPath = entry.path;
      row.dataset.kind = favKind(entry.path);
      row.addEventListener('mouseenter', () => { if (matchMedia('(hover: hover)').matches) showPathTooltip(row, entry.path); });
      row.addEventListener('mouseleave', () => { if (!row.matches(':focus-visible')) hidePathTooltip(); });
      row.addEventListener('focus', () => { if (row.matches(':focus-visible')) showPathTooltip(row, entry.path, true); });
      row.addEventListener('keydown', (event) => { if (event.key === 'Tab' && !event.shiftKey && pathTooltip && !pathTooltip.hidden) { event.preventDefault(); pathTooltip.focus(); } });
      row.addEventListener('blur', (event) => { if (event.relatedTarget !== pathTooltip) hidePathTooltip(); });
      const main = document.createElement('div');
      main.className = 'cfp-main';
      const h = document.createElement('div');
      h.className = 'cfp-row-title';
      h.textContent = entry.title;
      const meta = document.createElement('div');
      meta.className = 'cfp-row-meta';
      const src = document.createElement('span');
      src.className = 'cfp-row-src';
      // 显示层走短路径（去 \\?\ 前缀 + 数据根内折叠为 projects/<proj>/…）；
      // 身份键（dataset.favPath / 点击打开）与悬浮面（title / tooltip）恒为
      // 原始完整路径——存储与身份归一不在本批（bug/canvas-ask-file-binding）。
      src.textContent = displayPath(entry.path);
      src.title = entry.path;
      src.addEventListener('click', (event) => {
        if (!matchMedia('(hover: none)').matches) return;
        event.stopPropagation();
        src.classList.toggle('is-expanded');
      });
      const date = document.createElement('span');
      date.className = 'cfp-row-date';
      date.textContent = formatDate(entry.savedAt);
      meta.append(src, date);
      main.append(h, meta);
      row.appendChild(main);
      row.addEventListener('click', () => {
        void openFavorite(entry).then((status) => {
          if (status === 'missing') return;   // 失效：留在收藏页，toast 已给可读提示
          onClose();
          onOpened?.();                        // 手机端：切到 canvas 页（桌面无回调）
        });
      });
      const container = document.createElement('div');
      container.className = 'cfp-row-container';
      const remove = document.createElement('button');
      remove.type = 'button';
      remove.className = 'canvas-fav-btn is-on cfp-remove';
      remove.title = t('canvas.fav.remove');
      remove.setAttribute('aria-label', t('canvas.fav.remove'));
      const icon = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
      icon.setAttribute('viewBox', '0 0 24 24');
      icon.setAttribute('aria-hidden', 'true');
      icon.classList.add('canvas-fav-ic');
      const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
      path.setAttribute('d', FAV_STAR_PATH);
      icon.appendChild(path);
      remove.appendChild(icon);
      remove.addEventListener('click', () => { void removeFavoriteFromPage(entry); });
      container.append(row, remove);
      list.appendChild(container);
      // 失效判定（与侧栏同口径：仅 404/410 判失效）：置灰 + 「已失效」角标，点击仅给提示。
      void checkFavoriteStatus(entry.path).then((status) => {
        if (status !== 'missing' || !row.isConnected) return;
        row.classList.add('is-invalid');
        row.setAttribute('aria-disabled', 'true');
        const badge = document.createElement('span');
        badge.className = 'canvas-fav-badge';
        badge.textContent = t('canvas.fav.invalid');
        h.appendChild(badge);
      });
      void buildThumb(entry).then((thumb) => {
        if (gen !== state.gen || !row.isConnected) return;
        row.appendChild(thumb);
      });
    }
  }

  function paintList() {
    state.gen += 1;
    const all = loadFavorites();
    state.items = filterFavorites(all, { tab: state.tab, query: state.query });
    state.shown = 0;
    list.replaceChildren();
    body.querySelector('.cfp-empty')?.remove();
    if (!state.items.length) {
      const empty = document.createElement('div');
      empty.className = 'cfp-empty';
      empty.textContent = all.length ? t('canvas.favPage.noMatch') : t('canvas.favPage.empty');
      body.appendChild(empty);
      return;
    }
    renderBatch();
  }

  // 无限滚动：接近底部时追加下一批。
  body.addEventListener('scroll', () => {
    hidePathTooltip();
    if (body.scrollTop + body.clientHeight >= body.scrollHeight - 80 && state.shown < state.items.length) {
      renderBatch();
    }
  });

  input.addEventListener('input', () => {
    state.query = input.value;
    paintList();
  });

  paintTabs();
  paintList();
  const dispose = onFavoritesChange(() => { paintTabs(); paintList(); });
  return { el: page, dispose: () => { dispose(); } };
}

/** Desktop sidebar keeps its own instance; the mobile Workbench retains the page route. */
export function mountFavoritesSidebar() {
  const panel = document.getElementById('panel-favorites');
  if (!panel || panel.firstElementChild) return;
  const built = buildPage(() => {}, undefined, { searchOpen: true });
  // 桌面侧栏头 = panel-header / panel-title 共享族（sidebar.css 单源，与
  // #panel-messages 等面板同款）；手机悬浮胶囊壳只属于页面 overlay，在此
  // 整体替换 —— 收藏页零自建顶栏件（check-panel-header-single-source I2/I3）。
  const header = document.createElement('div');
  header.className = 'panel-header';
  const label = document.createElement('span');
  label.className = 'panel-title';
  label.textContent = t('canvas.favPage.title');
  header.append(label);
  built.el.firstElementChild.replaceWith(header);
  built.el.querySelector('.cfp-search').classList.add('panel-top-search');
  built.el.id = 'canvas-fav-sidebar-page';
  built.el.classList.add('cfp-sidebar', 'is-open');
  built.el.removeAttribute('role');
  panel.appendChild(built.el);
  void syncFavoritesFromEngine();
}

/** 当前打开的收藏页（单例）。 */
let current = null;

function onKey(e) {
  if (e.key === 'Escape') closeFavoritesPage();
}

/** 打开收藏页（幂等：已打开则不重复建）。
 *  @param {{ onOpened?: () => void }} [opts] 条目打开成功后的回调（手机端 = 切到 canvas 页）。 */
export function openFavoritesPage(opts = {}) {
  if (current) return;
  const previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  const built = buildPage(() => closeFavoritesPage(), opts.onOpened);
  built.el.classList.add('mobile-page', 'live');
  built.el.tabIndex = -1;
  built.el.style.outline = 'none';
  document.body.appendChild(built.el);
  const releaseBack = registerOverlayBack('canvas-favorites', () => closeFavoritesPage(), built.el);
  current = { ...built, previousFocus, releaseBack };
  requestAnimationFrame(() => {
    built.el.classList.add('is-open');
    built.el.focus({ preventScroll: true });
  });
  document.addEventListener('keydown', onKey);
  void syncFavoritesFromEngine();   // 打开即与引擎真源对齐（同步完成派发变更 ⇒ 页内重绘）
}

/** 关闭收藏页。 */
export function closeFavoritesPage() {
  if (!current) return;
  current.releaseBack?.release?.();
  current.dispose();
  current.el.remove();
  const previousFocus = current.previousFocus;
  current = null;
  if (previousFocus?.isConnected) previousFocus.focus();
  document.removeEventListener('keydown', onKey);
}

/** 收藏页根元素（未打开 = null）；供视觉闸断言。 */
export function favoritesPageEl() {
  return current ? current.el : null;
}
