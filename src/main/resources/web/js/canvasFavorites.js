// canvasFavorites.js — Canvas 文档收藏：持久化 + 失效判定 + 侧栏/收藏页渲染（收藏页见 canvasFavoritesPage.js）。
//
// 作者令（2026-11-23，前端功能批）：canvas 顶部胶囊左侧加收藏钮（已收藏态实心/描边区分，
// 再点取消）；侧边栏与手机工作台加同源收藏列表（点击 = 重新打开）；文档被移除后条目置灰
// 标「已失效」、点击给可读提示（不静默、不开空 canvas）；存在性在渲染时检查。
//
// 数据模型（作者裁定：存储按仓内惯例 = 既有 UI 状态存储 localStorage，版本化 key）：
//   key = key('canvas_favorites_v1') → JSON FavoriteEntry[]（见 canvasFavoritesCore.js）。
// 纯逻辑（增删/去重/归一化）在 canvasFavoritesCore.js；本文件只做 IO 与 DOM。
import { key, deviceKey, getDeviceScopeId, onDeviceScopeChange } from './branding.js';
import { t } from './i18n.js';
import { showToast } from './modal.js';
import {
  normalizeList, isFavorited, toggleFavorite, addFavorite, removeFavorite, FAVORITES_MAX,
} from './canvasFavoritesCore.js';

export { FAVORITES_MAX };
export const FAVORITES_CHANGE_EVENT = 'nebflow-favorites-change';
/** 收藏星形 path 字面量单源（pop-favorite-star 批 2026-12-01）：canvas 胶囊星钮、
 *  收藏页移除钮、Pop 交付行 footer 星标钮共用这一份——字形漂移即第二套样式，禁。 */
export const FAV_STAR_PATH = 'M12 2.5l2.9 6.1 6.6.8-4.9 4.6 1.3 6.6L12 17.3l-5.9 3.3 1.3-6.6-4.9-4.6 6.6-.8z';
const storageKey = () => deviceKey('canvas_favorites_v1');

/** @typedef {import('./canvasFavoritesCore.js').FavoriteEntry} FavoriteEntry */

// 项 5（2026-11-23）收藏不显示的根因：存储原为 origin 隔离的 localStorage（桌面 localhost
// 与手机 mystand.space 各一份，跨端必空）。修法：引擎侧单源存储 `/api/canvas-favorites`
// （CanvasFavoritesRoutes.scala）为真源；内存缓存为运行期视图；localStorage 仅作离线镜像。
/** 引擎真源的内存缓存（null = 尚未与引擎同步，读回落本地镜像）。 */
let cache = null;
/** 缓存所对应的 localStorage 原始串。外部写入 storage（另一标签页 / 迁移 / 测试注入）
 *  使其与此不等 ⇒ 缓存失效、重读归一化（修 dedupe：缓存旁路会吞掉外部变更）。 */
let cacheRaw = null;

function readRaw() {
  const k = storageKey();
  if (!k) return null;
  try { return localStorage.getItem(k); } catch (_) { return null; }
}

/** 记住一份视图：缓存 + 其对应的 storage 原始串（写镜像之后调用）。 */
function remember(list) {
  cache = list;
  cacheRaw = readRaw();
}

/** 一次性同步的 promise（mount 多处调用，只发一次 GET；force=true 时强制重拉）。 */
let syncPromise = null;
let hasSyncedOnce = false;
let lastSyncedDeviceId = '';
let remoteVersion = 0;
let mutationQueue = Promise.resolve();
let inFlightMutations = 0;

function favoritesAuthHeaders() {
  const tok = localStorage.getItem(key('token')) || '';
  return tok ? { Authorization: `Bearer ${tok}` } : {};
}

function applyFavoritesView(list) {
  const k = storageKey();
  if (k) {
    try {
      localStorage.setItem(k, JSON.stringify(list));
    } catch (_) { /* 配额/隐私模式：镜像失效不影响内存与引擎真源 */ }
  }
  remember(list);
  window.dispatchEvent(new CustomEvent(FAVORITES_CHANGE_EVENT));
}

onDeviceScopeChange((next, prev) => {
  if (prev && next !== prev) {
    cache = null;
    cacheRaw = null;
    syncPromise = null;
    hasSyncedOnce = false;
    lastSyncedDeviceId = '';
    remoteVersion = 0;
    window.dispatchEvent(new CustomEvent(FAVORITES_CHANGE_EVENT));
    void syncFavoritesFromEngine({ force: true });
  } else if (!prev && next) {
    if (hasSyncedOnce && lastSyncedDeviceId === next && Array.isArray(cache)) {
      const k = storageKey();
      if (k) {
        try { localStorage.setItem(k, JSON.stringify(cache)); } catch (_) {}
        remember(cache);
      }
    } else {
      cache = null;
      cacheRaw = null;
      syncPromise = null;
      hasSyncedOnce = false;
      lastSyncedDeviceId = '';
      remoteVersion = 0;
      window.dispatchEvent(new CustomEvent(FAVORITES_CHANGE_EVENT));
      void syncFavoritesFromEngine({ force: true });
    }
  }
});

/** @returns {FavoriteEntry[]} */
export function loadFavorites() {
  if (!storageKey()) return cache || [];
  const raw = readRaw();
  if (cache && raw === cacheRaw) return cache;   // 缓存与 storage 一致 ⇒ 直接用
  try {
    const list = normalizeList(JSON.parse(raw || '[]'));
    if (raw !== null) { cache = list; cacheRaw = raw; }   // storage 为真镜像：外部变更生效
    return list;
  } catch (_) {
    return cache || [];
  }
}

/**
 * 与引擎同步（启动即尽早调用；force=true 时用于 WS 推送后强制重拉）。
 * 仅在「首次同步且网关为空、本地有旧镜像」时执行一次带版本校验的迁移 PUT；
 * 其余情况一律以网关真源为准，禁止空表/旧表整表覆盖。
 * @param {{ force?: boolean }} [opts]
 * @returns {Promise<void>}
 */
export function syncFavoritesFromEngine(opts = {}) {
  const force = Boolean(opts && opts.force);
  if (!force && syncPromise) return syncPromise;
  const fetchDev = getDeviceScopeId();
  const run = (async () => {
    try {
      const resp = await fetch('/api/canvas-favorites', {
        headers: favoritesAuthHeaders(),
        credentials: 'same-origin',
      });
      if (!resp.ok) return;
      if (getDeviceScopeId() !== fetchDev) return;
      const data = await resp.json();
      const remote = normalizeList(data && data.list);
      const serverVer = Number.isFinite(data && data.version) ? Number(data.version) : 0;
      const local = loadFavorites();
      if (!hasSyncedOnce && !remote.length && local.length) {
        // 唯一保留的整表写场景：首次启动且网关真源为空时，将旧 localStorage 迁入引擎（带版本+非空校验）。
        hasSyncedOnce = true;
        lastSyncedDeviceId = fetchDev;
        remoteVersion = serverVer;
        const migResp = await fetch('/api/canvas-favorites', {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json', ...favoritesAuthHeaders() },
          credentials: 'same-origin',
          body: JSON.stringify({ list: local, expectedVersion: serverVer, ifEmpty: true }),
        });
        if (migResp.status === 409) {
          const conflictData = await migResp.json().catch(() => null);
          const authoritative = normalizeList(conflictData && conflictData.list);
          if (Number.isFinite(conflictData && conflictData.version)) remoteVersion = Number(conflictData.version);
          applyFavoritesView(authoritative);
          return;
        }
        if (migResp.ok) {
          const okData = await migResp.json().catch(() => null);
          if (Number.isFinite(okData && okData.version)) remoteVersion = Number(okData.version);
        }
        remember(local);
        return;
      }
      hasSyncedOnce = true;
      lastSyncedDeviceId = fetchDev;
      remoteVersion = serverVer;
      applyFavoritesView(remote);
    } catch (_) {
      // 引擎不可达：沿用本地镜像视图（离线可读）。
    }
  })();
  syncPromise = run;
  return run;
}

/** WS `canvasFavoritesChanged` 推送处理：若版本更新则重新拉取真源并触发 FAVORITES_CHANGE_EVENT。 */
export function handleFavoritesChangedFrame(msg) {
  const pushedVer = Number.isFinite(msg && msg.version) ? Number(msg.version) : -1;
  if (pushedVer >= 0 && pushedVer <= remoteVersion && hasSyncedOnce) return Promise.resolve();
  return syncFavoritesFromEngine({ force: true });
}

/** 单条变更持久化（串行队列 + resp.ok 校验 + 失败回滚与提示，绝不静默吞错）。 */
function enqueueSingleMutation(op, entry, rollbackFn) {
  inFlightMutations += 1;
  const task = mutationQueue.then(async () => {
    try {
      const resp = await fetch('/api/canvas-favorites/mutate', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...favoritesAuthHeaders() },
        credentials: 'same-origin',
        body: JSON.stringify({ op, entry }),
      });
      if (!resp.ok) throw new Error(`Favorites mutate failed (${resp.status})`);
      const data = await resp.json().catch(() => null);
      hasSyncedOnce = true;
      if (data && Number.isFinite(data.version)) remoteVersion = Number(data.version);
      if (data && Array.isArray(data.list) && inFlightMutations <= 1) {
        applyFavoritesView(normalizeList(data.list));
      }
      return true;
    } catch (_) {
      rollbackFn();
      showToast(t('canvas.fav.saveFailed'), 'error');
      return false;
    } finally {
      inFlightMutations = Math.max(0, inFlightMutations - 1);
    }
  });
  mutationQueue = task.then(() => undefined, () => undefined);
  return task;
}

/** 按 path 从收藏页移除（单条变更接口 + 失败回滚与提示）。 */
const pendingPageRemovals = new Set();
export async function removeFavoriteFromPage(entry) {
  if (pendingPageRemovals.has(entry.path)) return false;
  pendingPageRemovals.add(entry.path);
  const before = loadFavorites().slice();
  if (!isFavorited(before, entry.path)) { pendingPageRemovals.delete(entry.path); return true; }
  const idx = before.findIndex((item) => item.path === entry.path);
  const next = removeFavorite(before, entry.path);
  applyFavoritesView(next);
  try {
    return await enqueueSingleMutation('remove', { path: entry.path }, () => {
      const current = loadFavorites();
      if (!isFavorited(current, entry.path)) {
        const restored = current.slice();
        restored.splice(Math.min(Math.max(0, idx), restored.length), 0, entry);
        applyFavoritesView(restored);
      }
    });
  } finally {
    pendingPageRemovals.delete(entry.path);
  }
}

/** 按 path 切换收藏（桌面钮与列表共用的唯一写入口；单条增删 + 失败回滚）。
 *  @param {{ path: string, title?: string }} item @returns {boolean} 切换后是否为已收藏 */
export function toggleFavoritePath(item) {
  const before = loadFavorites().slice();
  const wasOn = isFavorited(before, item.path);
  const prevEntry = wasOn ? before.find((e) => e.path === item.path) : null;
  const { list, favorited } = toggleFavorite(before, item, Date.now());
  applyFavoritesView(list);
  const entryPayload = favorited
    ? (list.find((e) => e.path === item.path) || { path: item.path, title: item.title || '', savedAt: Date.now() })
    : { path: item.path };
  void enqueueSingleMutation(favorited ? 'add' : 'remove', entryPayload, () => {
    const cur = loadFavorites();
    const rolled = favorited
      ? removeFavorite(cur, item.path)
      : addFavorite(cur, prevEntry || item, prevEntry ? prevEntry.savedAt : Date.now());
    applyFavoritesView(rolled);
  });
  return favorited;
}

/** 收藏页打开入口计数（工作台 / 侧栏共用）。 */
export function favoriteCount() {
  return loadFavorites().length;
}

/** @param {string} path */
export function isFavoritePath(path) {
  return isFavorited(loadFavorites(), path);
}

/**
 * 文档存在性判定（渲染时检查）。只有明确的「不存在」（404/410）判 missing；网络/鉴权
 * 等不确定情况判 unknown —— 不把暂时不可达误标成「已失效」。
 * 走既有 nfTicket 票据通道，Range 0-0 只拉 1 字节，不下载整文件。
 * @param {string} path @returns {Promise<'ok'|'missing'|'unknown'>}
 */
export async function checkFavoriteStatus(path) {
  try {
    const { ticketUrl } = await import('./nfTicket.js');
    const url = await ticketUrl(path);
    const res = await fetch(url, { headers: { Range: 'bytes=0-0' }, credentials: 'same-origin' });
    try { await res.body?.cancel(); } catch (_) { /* 丢弃 1 字节响应体 */ }
    if (res.status === 404 || res.status === 410) return 'missing';
    if (res.ok || res.status === 206 || res.status === 416) return 'ok';
    return 'unknown';
  } catch (_) {
    return 'unknown';
  }
}

/** 点击收藏条目：先重判存在性；失效 = 可读提示 + 不开 canvas；其余 = 交 canvas 打开。
 *  @param {FavoriteEntry} entry */
export async function openFavorite(entry) {
  const status = await checkFavoriteStatus(entry.path);
  if (status === 'missing') {
    window.__showToast?.(t('canvas.fav.missing', { title: entry.title }), 'error');
    return 'missing';
  }
  const { openWorkspaceItem } = await import('./canvas.js');
  await openWorkspaceItem({
    id: `file:${entry.path}`,
    itemType: '',
    title: entry.title,
    content: '',
    absPath: entry.path,
  });
  return status;
}

/**
 * 渲染收藏列表到 container（侧边栏 / 手机工作台共用同一份 DOM 语义）。
 * 失效判定对每条异步回填 —— 条目先以快照渲染（不阻塞），判定完成后置灰标「已失效」。
 * 全部 textContent 写入（不拼 innerHTML，标题可能含任意字符）。
 * @param {HTMLElement} container
 * @param {{ compact?: boolean, onOpened?: () => void }} [opts]
 */
export function renderFavoritesList(container, opts = {}) {
  const list = loadFavorites();
  container.replaceChildren();
  container.classList.add('canvas-fav-list');
  if (!list.length) {
    const empty = document.createElement('div');
    empty.className = 'canvas-fav-empty';
    empty.textContent = t('canvas.fav.empty');
    container.appendChild(empty);
    return;
  }
  for (const entry of list) {
    const row = document.createElement('button');
    row.type = 'button';
    row.className = 'canvas-fav-row' + (opts.compact ? ' compact' : '');
    row.dataset.favPath = entry.path;
    const name = document.createElement('span');
    name.className = 'canvas-fav-title';
    name.textContent = entry.title;
    const meta = document.createElement('span');
    meta.className = 'canvas-fav-meta';
    meta.textContent = entry.savedAt ? new Date(entry.savedAt).toLocaleString() : '';
    row.append(name, meta);
    row.addEventListener('click', (e) => {
      e.stopPropagation();
      void openFavorite(entry).then((status) => {
        if (status !== 'missing') opts.onOpened?.();   // 手机端：打开成功后切到 canvas 页
      });
    });
    container.appendChild(row);
    void checkFavoriteStatus(entry.path).then((status) => {
      if (status !== 'missing' || !row.isConnected) return;
      row.classList.add('is-invalid');
      row.setAttribute('aria-disabled', 'true');
      const badge = document.createElement('span');
      badge.className = 'canvas-fav-badge';
      badge.textContent = t('canvas.fav.invalid');
      row.appendChild(badge);
    });
  }
}

/** 监听收藏变化，对已挂载的列表重绘（增删/置顶即时反映到所有端）。
 *  @param {() => void} fn @returns {() => void} 取消监听 */
export function onFavoritesChange(fn) {
  window.addEventListener(FAVORITES_CHANGE_EVENT, fn);
  return () => window.removeEventListener(FAVORITES_CHANGE_EVENT, fn);
}

/** 侧边栏收藏区：挂在会话列表（#session-list）之前，标题 + 列表。幂等。 */
export function mountSidebarFavorites() {
  if (document.getElementById('canvas-fav-section')) return;
  // 锚点：桌面侧栏真实容器 #panel-sessions 内、#explorer-section 之前（index.html）。
  // 旧锚点 #session-list 在当前 DOM 中不存在（挂载曾是静默 no-op，2026-11-23 实测）。
  const anchor = document.getElementById('explorer-section') || document.getElementById('session-list');
  if (!anchor || !anchor.parentElement) return;
  const section = document.createElement('section');
  section.id = 'canvas-fav-section';
  section.className = 'canvas-fav-section';
  // 表头可点 = 打开收藏页（微信收藏形态的全量入口；与工作台「收藏」栏同一页）。
  const head = document.createElement('button');
  head.type = 'button';
  head.className = 'canvas-fav-head';
  head.textContent = `${t('canvas.fav.sectionTitle')} ›`;
  head.setAttribute('aria-label', t('canvas.favPage.open'));
  head.addEventListener('click', (e) => {
    e.stopPropagation();
    void import('./activityBar.js').then((m) => m.showSidePanel('favorites'));
  });
  const body = document.createElement('div');
  section.append(head, body);
  anchor.parentElement.insertBefore(section, anchor);
  const paint = () => renderFavoritesList(body, { compact: true });
  paint();
  onFavoritesChange(paint);
  void syncFavoritesFromEngine();
}
