// Ephemeral takeover viewer: no frame, key, or ticket persistence.
const disposers = new WeakMap();
export default {
  name: 'browser-takeover', label: '浏览器人工接管', extensions: [], binary: false, priority: 0,
  render(pane, ctx) {
    pane.dataset.correlationId = String(ctx.correlationId || '');
    disposers.set(pane, mountBrowserTakeover(pane, ctx.ticket, ctx.correlationId, ctx));
  },
  dispose(pane) { disposers.get(pane)?.(); disposers.delete(pane); delete pane.dataset.correlationId; },
};
import { onMessage, sendWsIfOpen } from '../ws.js';
import state from '../state.js';
import { EVENTS } from '../events.js';
import { bindImeGuard, isImeComposing } from '../imeGuard.js';
import { createIconsIn } from '../utils.js';
import { buildFileCard } from '../popArtifacts.js';
import { t } from '../i18n.js';
import { viewerControlIcon } from './shared.js';
import { enableViewerZoom } from './zoom.js';
import { setHtmlTree } from '../dom.js';
import { getActiveDeviceId } from '../deviceScope.js';

// Replace only rendered text nodes; malformed markers and code examples remain literal.
export function renderTakeoverCards(root) {
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  const nodes = [];
  while (walker.nextNode()) nodes.push(walker.currentNode);
  for (const node of nodes) {
    if (node.parentElement?.closest('code, pre, button, a')) continue;
    const text = node.nodeValue;
    const pattern = /\{\{takeover:([A-Za-z0-9_-]{1,128})\}\}/g;
    let match, last = 0;
    const fragment = document.createDocumentFragment();
    while ((match = pattern.exec(text))) {
      fragment.append(document.createTextNode(text.slice(last, match.index)));
      const matchId = match[1];
      const open = () => requestBrowserTakeover(matchId);
      const card = buildFileCard({ name: '浏览器接管', ext: 'html' }, { subNote: '打开浏览器接管', onOpen: open });
      card.classList.add('takeover-card');
      const icon = card.querySelector('.fc-icon');
      icon.classList.remove('html');
      icon.classList.add('code');
      card.querySelector('.fc-sub').textContent = '浏览器 · 打开浏览器接管';
      setHtmlTree(icon, viewerControlIcon('globe'));
      fragment.append(card);
      last = pattern.lastIndex;
    }
    if (last) { fragment.append(document.createTextNode(text.slice(last))); node.parentNode.replaceChild(fragment, node); }
  }
}

export async function openBrowserWorkspaceTab(id, item, { tabs, openTab, setActiveTab, disposeTabEditor, renderCanvasHeader, importFileViewers, renderFilePlaceholder, getActiveTabId }) {
  const { itemType } = item;
  if (itemType === 'browser-takeover') {
    if (!item.correlationId || !item.ticket) return;
    const existing = tabs.get(id);
    if (existing) {
      setActiveTab(id);
      if (existing.type === 'browser-takeover' && existing.paneEl?.dataset.correlationId === String(item.correlationId)) return;
      disposeTabEditor(existing);
      existing.type = 'browser-takeover';
      existing.paneEl.dataset.type = 'browser-takeover';
      existing.paneEl.replaceChildren();
      existing.buStatus = item.buStatus || 'takingOver';
      if (existing.tabEl) existing.tabEl.dataset.buStatus = existing.buStatus;
      if (item.title) {
        existing.title = item.title;
        const label = existing.tabEl?.querySelector('.tab-title, .canvas-tab-title, .canvas-tab-label');
        if (label) label.textContent = item.title;
      }
      renderCanvasHeader();
      const viewer = await importFileViewers();
      if (!viewer) { renderFilePlaceholder(existing.paneEl, t('canvas.unreadableHint'), id); return; }
      await viewer.renderFile(existing.paneEl, { itemType, ticket: item.ticket, correlationId: item.correlationId, agentSessionId: item.agentSessionId, session: item.session, tabId: item.tabId, title: item.title });
      return;
    }
    const entry = openTab(id, item.title || '浏览器人工接管', { type: 'browser-takeover', pinned: true, background: !!item.background });
    if (!entry) return;
    entry.buStatus = item.buStatus || 'takingOver';
    if (entry.tabEl) entry.tabEl.dataset.buStatus = entry.buStatus;
    if (getActiveTabId() === id) renderCanvasHeader();
    const viewer = await importFileViewers();
    if (!viewer) { renderFilePlaceholder(entry.paneEl, t('canvas.unreadableHint'), id); return; }
    await viewer.renderFile(entry.paneEl, { itemType, ticket: item.ticket, correlationId: item.correlationId, agentSessionId: item.agentSessionId, session: item.session, tabId: item.tabId, title: item.title });
    return;
  }
  if (itemType === 'browser-watch') {
    if (!item.agentSessionId || !item.ticket) return;
    if (tabs.has(id)) { if (!item.background) setActiveTab(id); return; }
    const tabTitle = item.title || t('browserWatch.tabTitle', { name: String(item.agentName || '').trim() });
    const entry = openTab(id, tabTitle, { type: 'browser-watch', pinned: true, background: !!item.background });
    if (!entry) return;
    entry.buStatus = item.buStatus || '';
    if (entry.tabEl) { if (entry.buStatus) entry.tabEl.dataset.buStatus = entry.buStatus; else delete entry.tabEl.dataset.buStatus; }
    if (getActiveTabId() === id) renderCanvasHeader();
    const viewer = await importFileViewers();
    if (!viewer) { renderFilePlaceholder(entry.paneEl, t('canvas.unreadableHint'), id); return; }
    await viewer.renderFile(entry.paneEl, { itemType, ticket: item.ticket, agentSessionId: item.agentSessionId, agentName: item.agentName, session: item.session, tabId: item.tabId, title: item.title });
  }
}

export function watchTabKey(agentSessionId, session, tabId) {
  const a = String(agentSessionId || '').trim();
  const s = String(session || '').trim();
  const t = String(tabId || '').trim();
  if (s && t) return `browser-watch:${a}:${s}:${t}`;
  if (s) return `browser-watch:${a}:${s}`;
  return `browser-watch:${a}`;
}

function sanitizeWindowDomain(url) {
  const raw = String(url || '').trim();
  if (!raw) return '';
  try {
    return new URL(raw).hostname.replace(/^www\./i, '');
  } catch {
    return '';
  }
}

export function formatWindowLabel(win) {
  const title = String(win?.title || '').trim();
  const domain = sanitizeWindowDomain(win?.url);
  if (title && domain) {
    return title.toLowerCase().includes(domain.toLowerCase()) ? title : `${title} · ${domain}`;
  }
  return title || domain || String(win?.tabId || win?.session || 'Window');
}

let awaiting = false;
export function requestBrowserTakeover(correlationId, meta = {}) {
  if (awaiting) return;
  awaiting = true;
  const unsubscribe = onMessage('browserTakeoverTicketResult', async message => {
    if (message.correlationId !== correlationId) return;
    unsubscribe();
    awaiting = false;
    if (message.error) { window.alert(message.error); return; }
    const agentSessionId = String(message.agentSessionId || meta.agentSessionId || '').trim();
    const session = String(message.session || meta.session || '').trim();
    const tabId = String(message.tabId || meta.tabId || '').trim();
    const rawTitle = String(message.title || meta.title || '').trim();
    const url = String(message.url || meta.url || '').trim();
    const title = (rawTitle || url) ? formatWindowLabel({ title: rawTitle, url, tabId, session }) : '';
    const id = agentSessionId ? watchTabKey(agentSessionId, session, tabId) : `browser-takeover:${correlationId}`;
    const { openWorkspaceItem } = await import('../canvas.js');
    await openWorkspaceItem({
      id,
      itemType: 'browser-takeover',
      correlationId,
      ticket: message.ticket,
      agentSessionId,
      session,
      tabId,
      title,
      url,
      buStatus: 'takingOver',
      pinned: true,
    });
  });
  if (!sendWsIfOpen({ type: 'browserTakeoverTicket', correlationId })) {
    unsubscribe(); awaiting = false;
    window.alert('连接不可用，请重新尝试');
  }
}

// ── BU 按需围观入口批 · 支4（2026-12-02）：Pop 卡状态行订阅单点 ─────────────
// 卡面状态行（等待中/已超时）的唯一真相 = 引擎账本（askhostState 查询 →
// askhostStateResult 回执）。引擎不推送超时（core → gateway 反向分层边不造），
// 翻面时机由前端补：①订阅即查一次；②页面可见期每 60s 轻轮询一次（隐藏页零查询）。
// 一个连接只挂一个 onMessage，按 correlationId 分发到注册回调；无订阅者时停表。
const stateSubs = new Map(); // correlationId -> Set<callback(state)>
let stateListening = false;
let stateTimer = null;
function ensureStateListener() {
  if (stateListening) return;
  stateListening = true;
  onMessage('askhostStateResult', message => {
    const callbacks = stateSubs.get(message.correlationId);
    if (callbacks) for (const cb of [...callbacks]) cb(String(message.state || ''));
  });
  stateTimer = setInterval(() => {
    if (document.visibilityState !== 'visible' || !stateSubs.size) return;
    for (const [id, callbacks] of stateSubs) if (callbacks.size) sendWsIfOpen({ type: 'askhostState', correlationId: id });
  }, 60000);
}
/** 注册一个接管请求的状态观察者。返回退订函数（终态翻面后调用，停轮询）。
 *  连接级 onMessage 一经挂载终身保留（重复挂会叠加分派；空表分派 = no-op）。 */
export function watchTakeoverState(correlationId, callback) {
  ensureStateListener();
  let set = stateSubs.get(correlationId);
  if (!set) { set = new Set(); stateSubs.set(correlationId, set); }
  set.add(callback);
  sendWsIfOpen({ type: 'askhostState', correlationId });
  return () => {
    set.delete(callback);
    if (!set.size) {
      stateSubs.delete(correlationId);
      if (!stateSubs.size && stateTimer) { clearInterval(stateTimer); stateTimer = null; }
    }
  };
}

// ── BU 按需围观入口批 · 支3（2026-12-02 · 设计稿 §三）：同一查看器两种模式 ─────
// 围观态 = 只看：画面台/状态行/1–3x 缩放保留；元素选择、键盘、输入转发**不渲染**
// （DOM 里无此通道——A4 前端半）；「接入接管」桥仅在途请求在场时出现（快照行
// browserWatch.pendingRequest 为唯一读数，A5）；连接走只读 /ws/browser-watch
// （start {ticket}，服务端 input/elements 一律拒）。接管态 = 现状全量，逐字节不动。
/**
 * @param {HTMLElement} pane
 * @param {{ ticket?: string, agentSessionId?: string, agentName?: string, session?: string, tabId?: string }} [opts]
 */
export function mountBrowserWatch(pane, { ticket, agentSessionId, agentName, session, tabId } = {}) {
  return mountBrowserViewer(pane, { mode: 'watch', ticket, agentSessionId, agentName, session, tabId });
}

/**
 * @param {HTMLElement} pane
 * @param {string} ticket
 * @param {string} correlationId
 * @param {{ agentSessionId?: string, agentName?: string, session?: string, tabId?: string }} [ctx]
 */
export function mountBrowserTakeover(pane, ticket, correlationId, ctx = {}) {
  return mountBrowserViewer(pane, {
    mode: 'takeover',
    ticket,
    correlationId,
    agentSessionId: ctx.agentSessionId,
    agentName: ctx.agentName,
    session: ctx.session,
    tabId: ctx.tabId,
  });
}

/**
 * Mount a direct BU browser stream inside a Canvas `url` tab (no AskHost correlationId).
 * @param {HTMLElement} pane
 * @param {{ ticket: string, session?: string, tabId?: string, onReady?: () => void, onUrlChange?: (msg: any) => void, onFallback?: (reason: string) => void }} opts
 */
export function mountCanvasBrowserStream(pane, opts = {}) {
  let navFn = () => false;
  const dispose = mountBrowserViewer(pane, {
    mode: 'takeover',
    ticket: opts.ticket,
    session: opts.session,
    tabId: opts.tabId,
    canvasUrlMode: true,
    onReady: opts.onReady,
    onUrlChange: opts.onUrlChange,
    onFallback: opts.onFallback,
    onNavReady: fn => { navFn = fn; },
  });
  return { dispose, nav: action => navFn(action) };
}

/**
 * @param {HTMLElement} pane
 * @param {{ mode: string, ticket?: string, correlationId?: string, agentSessionId?: string, agentName?: string, session?: string, tabId?: string, canvasUrlMode?: boolean, onReady?: () => void, onUrlChange?: (msg: any) => void, onFallback?: (reason: string) => void, onNavReady?: (fn: (action: string) => boolean) => void }} opts
 */
function mountBrowserViewer(pane, { mode, ticket, correlationId, agentSessionId, agentName, session, tabId, canvasUrlMode = false, onReady, onUrlChange, onFallback, onNavReady }) {
  const watch = mode === 'watch';
  let currentSession = String(session || '').trim();
  let currentTabId = String(tabId || '').trim();
  let inputRevoked = watch;
  let readyNotified = false;
  pane.classList.add('takeover-viewer');
  // 异常/终态轻量提示条（正常态零遮挡，仅在异常/超时时弹出）。
  const notice = document.createElement('div');
  notice.className = 'notice-card notice-info nf-watch-notice';
  notice.setAttribute('role', 'status');
  notice.hidden = true;
  const setNotice = text => {
    const msg = String(text || '').trim();
    notice.textContent = msg;
    notice.hidden = !msg;
  };
  // 窗口已关闭态：不自动跳页，原地灰置末帧并提示（零重复关闭按钮，关闭走 Canvas 原生 ×）。
  const closedOverlay = document.createElement('div');
  closedOverlay.className = 'bu-window-closed';
  closedOverlay.setAttribute('role', 'status');
  closedOverlay.hidden = true;
  const closedText = document.createElement('div');
  closedText.className = 'bu-window-closed-text';
  closedText.textContent = t('browserWatch.windowClosed');
  closedOverlay.append(closedText);

  // 顶部状态横幅（严格对齐视觉预览：只读观察态 / 人工接管态 / 断开最后一帧态）。
  const banner = document.createElement('div');
  banner.className = `live-banner-strip ${watch ? 'live-banner-watch' : 'live-banner-human'}`;
  const bannerLeft = document.createElement('div');
  bannerLeft.className = 'live-banner-left';
  const bannerDot = document.createElement('span');
  bannerDot.className = `live-banner-dot ${watch ? 'dot-live' : 'dot-human'}`;
  const bannerText = document.createElement('span');
  bannerText.textContent = t(watch ? 'browserWatch.bannerReadonly' : 'takeover.bannerHuman');
  bannerLeft.append(bannerDot, bannerText);
  const bannerRight = document.createElement('div');
  bannerRight.className = 'live-banner-right';
  const bannerMeta = document.createElement('span');
  bannerMeta.className = 'live-banner-meta';

  const finish = document.createElement('button');
  finish.type = 'button';
  finish.className = 'ui-btn ui-btn-primary takeover-finish';
  finish.textContent = t('takeover.handbackBtn');

  if (watch) {
    bannerMeta.textContent = t('browserWatch.bannerLiveTag');
    bannerRight.append(bannerMeta);
  } else {
    bannerRight.append(finish);
  }
  banner.append(bannerLeft, bannerRight);

  // 断开 / 最后一帧恢复遮罩（R3/R7：仅接管态断开时出现，防止双写）。
  const disconnectOverlay = document.createElement('div');
  disconnectOverlay.className = 'live-disconnect-overlay';
  disconnectOverlay.setAttribute('role', 'alertdialog');
  disconnectOverlay.hidden = true;
  const disconnectTitle = document.createElement('div');
  disconnectTitle.className = 'live-disconnect-title';
  disconnectTitle.textContent = t('takeover.disconnectTitle');
  const disconnectDesc = document.createElement('div');
  disconnectDesc.className = 'live-disconnect-desc';
  disconnectDesc.textContent = t('takeover.disconnectDesc');
  const disconnectActions = document.createElement('div');
  disconnectActions.className = 'live-disconnect-actions';
  const reconnectBtn = document.createElement('button');
  reconnectBtn.type = 'button';
  reconnectBtn.className = 'ui-btn ui-btn-primary live-reconnect-btn';
  reconnectBtn.textContent = t('takeover.reconnectBtn');
  const explicitHandbackBtn = document.createElement('button');
  explicitHandbackBtn.type = 'button';
  explicitHandbackBtn.className = 'ui-btn ui-btn-secondary live-explicit-handback-btn';
  explicitHandbackBtn.textContent = t('takeover.explicitHandbackBtn');
  disconnectActions.append(reconnectBtn, explicitHandbackBtn);
  disconnectOverlay.append(disconnectTitle, disconnectDesc, disconnectActions);

  const setDisconnectedBanner = (disconnected) => {
    if (disconnected) {
      banner.className = 'live-banner-strip live-banner-disconnected';
      bannerDot.className = 'live-banner-dot dot-off';
      bannerText.textContent = t(watch ? 'browserWatch.bannerDisconnected' : 'takeover.bannerDisconnected');
      if (watch) {
        bannerMeta.textContent = t('browserWatch.statusWatching');
      } else {
        bannerRight.replaceChildren(bannerMeta);
        bannerMeta.textContent = t('takeover.bannerPausedTag');
        disconnectOverlay.hidden = false;
      }
    } else {
      banner.className = `live-banner-strip ${watch ? 'live-banner-watch' : 'live-banner-human'}`;
      bannerDot.className = `live-banner-dot ${watch ? 'dot-live' : 'dot-human'}`;
      bannerText.textContent = t(watch ? 'browserWatch.bannerReadonly' : 'takeover.bannerHuman');
      if (watch) {
        bannerMeta.textContent = t('browserWatch.bannerLiveTag');
      } else {
        bannerRight.replaceChildren(finish);
        disconnectOverlay.hidden = true;
      }
    }
  };

  const image = document.createElement('img');
  image.tabIndex = 0;
  image.className = 'takeover-image';
  const viewportBox = document.createElement('div');
  viewportBox.dataset.nfContentGesture = '';
  viewportBox.className = 'takeover-viewport canvas-safe-top';
  const stage = document.createElement('div');
  stage.className = 'takeover-stage';
  // 元素选择叠层 = 接管态专属输入通道件——围观态不创建（DOM 里无此通道）。
  let overlay = null;
  if (!watch) {
    overlay = document.createElement('div');
    overlay.className = 'takeover-elements';
    stage.append(image, overlay);
  } else {
    stage.append(image);
  }
  if (canvasUrlMode) {
    viewportBox.append(stage);
  } else {
    viewportBox.append(banner, stage);
  }

  let selecting = false;
  let select = null;
  let keyboard = null;
  let pan = null;
  let textInput = null;
  if (!watch) {
    select = document.createElement('button');
    select.type = 'button';
    select.className = `ui-pill-btn takeover-select${canvasUrlMode ? ' is-desktop-only-pill' : ''}`;
    setHtmlTree(select, '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 3l7 17 2.5-6.5L19 11z"/></svg>');
    select.setAttribute('aria-label', t('ref.selectElement'));
    select.title = t('ref.selectElement');
    select.setAttribute('aria-pressed', 'false');
    select.onclick = () => {
      if (inputRevoked) return;
      selecting = !selecting;
      select.setAttribute('aria-pressed', String(selecting));
      select.classList.toggle('is-active', selecting);
      select.setAttribute('aria-label', t(selecting ? 'ref.exitSelect' : 'ref.selectElement'));
      overlay.replaceChildren();
      if (selecting) send({ type: 'elements' });
    };
    keyboard = document.createElement('button');
    keyboard.type = 'button';
    keyboard.className = 'ui-pill-btn takeover-keyboard';
    setHtmlTree(keyboard, viewerControlIcon('keyboard'));
    keyboard.setAttribute('aria-label', t('takeover.keyboard'));
    keyboard.title = t('takeover.keyboard');
    keyboard.setAttribute('aria-pressed', 'false');
    pan = document.createElement('button');
    pan.type = 'button';
    pan.className = `ui-pill-btn takeover-pan${canvasUrlMode ? ' is-desktop-only-pill' : ''}`;
    setHtmlTree(pan, viewerControlIcon('pan'));
    pan.setAttribute('aria-label', t('takeover.pan'));
    pan.title = t('takeover.pan');
    pan.setAttribute('aria-pressed', 'false');
    textInput = document.createElement('textarea');
    textInput.className = 'takeover-text-input';
    textInput.placeholder = '输入文字；完成后收起键盘';
    textInput.setAttribute('aria-label', '浏览器文字输入');
    textInput.hidden = true;
  }
  let panning = false;
  if (pan) pan.onclick = () => {
    panning = !panning;
    pan.setAttribute('aria-pressed', String(panning));
    pan.classList.toggle('is-active', panning);
  };

  // 右下角统一纯图标毛玻璃胶囊组（ui-kit-spec.md §1.3 + 视觉预览）：
  // 观察态仅保留视图缩放/适配控制；接管态保留点选/键盘/平移/适配控制；
  // Canvas URL 流在手机端收拢次要控制进更多菜单，保持单侧 ≤3 颗按钮。
  const pillGroup = document.createElement('div');
  pillGroup.className = 'ui-pill-group nf-glass live-viewer-pills';
  pillGroup.setAttribute('role', 'group');
  pillGroup.setAttribute('aria-label', watch ? t('browserWatch.statusWatching') : t('takeover.keyboard'));

  const zoomBtn = document.createElement('button');
  zoomBtn.type = 'button';
  zoomBtn.className = 'ui-pill-btn takeover-zoom';
  setHtmlTree(zoomBtn, viewerControlIcon('maximize'));
  zoomBtn.title = t('canvas.zoomFit');
  zoomBtn.setAttribute('aria-label', t('canvas.zoomFit'));

  let fullscreenBtn = null;
  let moreMenu = null;
  let moreBtn = null;
  const toggleFullscreen = () => {
    const target = pane.closest('.canvas-tab-pane') || pane;
    if (document.fullscreenElement === target) {
      document.exitFullscreen?.().catch(() => {});
    } else {
      target.requestFullscreen?.().catch(() => {});
    }
  };
  if (canvasUrlMode && !watch) {
    fullscreenBtn = document.createElement('button');
    fullscreenBtn.type = 'button';
    fullscreenBtn.className = 'ui-pill-btn takeover-fullscreen is-desktop-only-pill';
    setHtmlTree(fullscreenBtn, '<i data-lucide="expand"></i>');
    fullscreenBtn.title = '全屏';
    fullscreenBtn.setAttribute('aria-label', '全屏');
    fullscreenBtn.onclick = toggleFullscreen;

    moreBtn = document.createElement('button');
    moreBtn.type = 'button';
    moreBtn.className = 'ui-pill-btn takeover-more is-mobile-only-pill';
    setHtmlTree(moreBtn, '<i data-lucide="ellipsis"></i>');
    moreBtn.title = '更多操作';
    moreBtn.setAttribute('aria-label', '更多操作');
    moreBtn.setAttribute('aria-expanded', 'false');

    moreMenu = document.createElement('div');
    moreMenu.className = 'live-viewer-more-menu nf-glass';
    moreMenu.setAttribute('role', 'menu');
    moreMenu.hidden = true;

    const makeMenuItem = (label, onClick) => {
      const item = document.createElement('button');
      item.type = 'button';
      item.className = 'live-viewer-more-item';
      item.setAttribute('role', 'menuitem');
      item.textContent = label;
      item.onclick = () => {
        moreMenu.hidden = true;
        moreBtn.setAttribute('aria-expanded', 'false');
        onClick();
      };
      return item;
    };
    const mSelect = makeMenuItem(t('ref.selectElement'), () => select?.click());
    const mPan = makeMenuItem(t('takeover.pan'), () => pan?.click());
    const mFs = makeMenuItem('全屏', toggleFullscreen);
    moreMenu.append(mSelect, mPan, mFs);

    moreBtn.onclick = (e) => {
      e.stopPropagation();
      const willOpen = moreMenu.hidden;
      moreMenu.hidden = !willOpen;
      moreBtn.setAttribute('aria-expanded', String(willOpen));
      mSelect.classList.toggle('is-active', selecting);
      mPan.classList.toggle('is-active', panning);
    };
  }

  let zoomInBtn = null;
  if (watch) {
    zoomInBtn = document.createElement('button');
    zoomInBtn.type = 'button';
    zoomInBtn.className = 'ui-pill-btn takeover-zoom-in';
    setHtmlTree(zoomInBtn, viewerControlIcon('plus'));
    zoomInBtn.title = t('browserWatch.zoomIn');
    zoomInBtn.setAttribute('aria-label', t('browserWatch.zoomIn'));
    pillGroup.append(zoomInBtn, zoomBtn);
    pane.replaceChildren(viewportBox, notice, closedOverlay, pillGroup);
  } else if (canvasUrlMode) {
    pillGroup.append(select, keyboard, pan, zoomBtn, fullscreenBtn, moreBtn);
    pane.replaceChildren(viewportBox, notice, disconnectOverlay, closedOverlay, textInput, moreMenu, pillGroup);
  } else {
    pillGroup.append(select, keyboard, pan, zoomBtn);
    pane.replaceChildren(viewportBox, notice, disconnectOverlay, closedOverlay, textInput, pillGroup);
  }
  createIconsIn(pane);
  let zoom = 1;
  const updateZoom = () => {
    image.style.maxWidth = zoom === 1 ? '' : 'none';
    image.style.maxHeight = zoom === 1 ? '' : 'none';
    image.style.width = zoom === 1 ? '' : '100%';
    image.style.height = 'auto';
    stage.style.width = zoom === 1 ? '' : `${zoom * 100}%`;
    stage.style.maxWidth = zoom === 1 ? '' : 'none';
    if (selecting && !watch && !inputRevoked) send({ type: 'elements' });
  };
  if (zoomInBtn) {
    zoomInBtn.onclick = () => {
      zoom = Math.min(3, +(zoom + 0.5).toFixed(2));
      updateZoom();
    };
  }
  zoomBtn.onclick = () => { zoom = 1; updateZoom(); };
  const sharedZoom = enableViewerZoom(pane, {
    min: 1, max: 3,
    getScale: () => zoom,
    applyScale: value => { zoom = value; updateZoom(); },
    reset: () => { zoom = 1; updateZoom(); },
    attachTo: viewportBox,
    controls: 'none',
  });
  if (!watch) keyboard.onclick = () => {
    if (inputRevoked) return;
    textInput.hidden = !textInput.hidden;
    const open = !textInput.hidden;
    const label = t(open ? 'takeover.hideKeyboard' : 'takeover.keyboard');
    keyboard.setAttribute('aria-pressed', String(open));
    keyboard.classList.toggle('is-active', open);
    keyboard.setAttribute('aria-label', label);
    keyboard.title = label;
    if (textInput.hidden) textInput.blur(); else textInput.focus();
  };
  const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
  // 围观走只读订阅面（支1）：无 input/elements 分支；接管面现状不动。
  const wsDev = getActiveDeviceId();
  const wsPath = `${scheme}//${location.host}/ws/browser${watch ? '-watch' : '-takeover'}` +
    (wsDev ? `?device=${encodeURIComponent(wsDev)}` : '');
  let socket = null;
  let closed = false;
  let viewport = null;
  let engineError = false;
  let restartGap = false;
  const send = data => { if (socket && socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(data)); };
  const connectStream = initialTicket => {
    if (socket) {
      try { socket.close(1000); } catch {}
    }
    let pendingTicket = initialTicket;
    const ws = new WebSocket(wsPath);
    socket = ws;
    ws.onopen = () => {
      if (ws !== socket) return;
      if (pendingTicket) ws.send(JSON.stringify({ type: 'start', ticket: pendingTicket }));
      pendingTicket = null;
    };
    ws.onmessage = event => {
      if (ws !== socket) return;
      const msg = JSON.parse(event.data);
      if (msg.type === 'frame') {
        viewport = msg.frame.metadata;
        image.src = `data:image/jpeg;base64,${msg.frame.data}`;
        if (!readyNotified) {
          readyNotified = true;
          if (onReady) onReady();
        }
      }
      if (msg.type === 'url' && onUrlChange) {
        onUrlChange(msg);
      }
      if (msg.type === 'elements' && selecting && viewport) {
        overlay.replaceChildren();
        const width = viewport.deviceWidth || image.naturalWidth, height = viewport.deviceHeight || image.naturalHeight;
        for (const item of msg.list || []) {
          if (![item.x, item.y, item.w, item.h].every(Number.isFinite) || item.w <= 0 || item.h <= 0) continue;
          const target = document.createElement('button');
          target.type = 'button'; target.className = 'takeover-element';
          target.setAttribute('aria-label', item.label || item.role || '元素');
          target.style.left = `${item.x / width * 100}%`; target.style.top = `${item.y / height * 100}%`;
          target.style.width = `${item.w / width * 100}%`; target.style.height = `${item.h / height * 100}%`;
          target.onpointerenter = () => target.setAttribute('data-nf-ref-hover', '');
          target.onpointerleave = () => target.removeAttribute('data-nf-ref-hover');
          target.onclick = () => {
            target.setAttribute('data-nf-ref-picked', '');
            const point = { x: item.x + item.w / 2, y: item.y + item.h / 2, button: 'left', clickCount: 1 };
            input({ type: 'mousePressed', ...point }); input({ type: 'mouseReleased', ...point });
            setTimeout(() => target.removeAttribute('data-nf-ref-picked'), 200);
          };
          overlay.append(target);
        }
      }
      if (msg.type === 'status') {
        if (watch) {
          engineError = !!msg.error;
          setNotice(msg.error || '');
          if (msg.error) setDisconnectedBanner(true);
        } else {
          if (msg.ready && !readyNotified) {
            readyNotified = true;
            if (onReady) onReady();
          }
          if (msg.error) {
            inputRevoked = true;
            if (canvasUrlMode && onFallback) {
              onFallback(msg.error);
              return;
            }
            setDisconnectedBanner(true);
          }
          setNotice(msg.error || (msg.timedOut ? t('takeover.timedOut') : ''));
        }
      }
      if (msg.type === 'finish' && !watch) {
        inputRevoked = true;
        window.dispatchEvent(new CustomEvent(EVENTS.BROWSER_TAKEOVER_FINISHED, { detail: { correlationId } }));
      }
    };
    ws.onclose = ev => {
      if (ws !== socket || closed || ev.code === 1000) return;
      restartGap = true;
      inputRevoked = true;
      if (textInput) { textInput.hidden = true; textInput.blur(); }
      if (overlay) overlay.replaceChildren();
      if (canvasUrlMode && onFallback) {
        onFallback('内置浏览器流连接已断开');
        return;
      }
      setDisconnectedBanner(true);
      setNotice(watch ? t('browserWatch.statusRestartGap') : '');
    };
    ws.onerror = () => {
      if (ws !== socket) return;
      inputRevoked = true;
      if (canvasUrlMode && onFallback) {
        onFallback('内置浏览器流连接失败');
        return;
      }
      setDisconnectedBanner(true);
      setNotice(watch ? t('browserWatch.streamError') : '');
    };
  };
  if (canvasUrlMode) {
    if (finish) finish.hidden = true;
    if (banner) banner.hidden = true;
  }
  if (onNavReady) onNavReady(action => send({ type: 'nav', action }));
  connectStream(ticket);
  ticket = null;

  if (!watch) {
    reconnectBtn.onclick = () => {
      if (correlationId) {
        requestBrowserTakeover(correlationId, { agentSessionId, agentName, session: currentSession, tabId: currentTabId });
      }
    };
    explicitHandbackBtn.onclick = () => {
      inputRevoked = true;
      if (socket && socket.readyState === WebSocket.OPEN) {
        send({ type: 'finish' });
      } else {
        window.dispatchEvent(new CustomEvent(EVENTS.BROWSER_TAKEOVER_FINISHED, { detail: { correlationId } }));
        const tid = pane.dataset.tabId;
        if (tid) import('../canvas.js').then(({ closeTab }) => closeTab(tid));
      }
    };
  }

  let unsubAgents = null;
  if (agentSessionId) {
    const applyRow = row => {
      if (restartGap) return;
      const block = (row && typeof row === 'object') ? row : null;
      const hasWindowsList = !!(block && Array.isArray(block.windows));
      const windows = hasWindowsList ? block.windows : [];
      const win = currentTabId
        ? windows.find(w => String(w.tabId || '') === currentTabId && (!currentSession || !w.session || String(w.session) === currentSession))
        : (currentSession ? windows.find(w => String(w.session || '') === currentSession) : null);
      const isWinClosed = (hasWindowsList && !!currentTabId && !win) || (!!block && block.session === false);
      closedOverlay.hidden = !isWinClosed;
      if (win && pane.dataset.tabId) {
        const nextTitle = (win.title || win.url) ? formatWindowLabel(win) : '';
        const nextStatus = win.takingOver ? 'takingOver' : (win.pendingRequest ? 'pending' : '');
        import('../canvas.js').then(({ updateBrowserTabMeta }) => {
          if (!closed && updateBrowserTabMeta && pane.dataset.tabId) {
            updateBrowserTabMeta(pane.dataset.tabId, { title: nextTitle, buStatus: nextStatus });
          }
        }).catch(() => {});
      }
      if (watch && !engineError) setNotice('');
    };
    unsubAgents = onMessage('activeAgents', msg => {
      const hit = (msg.agents || []).find(a => a.sessionId === agentSessionId);
      if (hit) applyRow(hit.browserWatch);
    });
    for (const bucket of Object.values(state.sessionBgAgents || {})) {
      const cached = Object.values(bucket || {}).find(e => e && e.sessionId === agentSessionId);
      const bw = cached && (cached.browserWatch || cached.watch);
      if (bw) { applyRow(bw); break; }
    }
    sendWsIfOpen({ type: 'getActiveAgents' });
  }

  // 围观态零输入通道（A4 前端半）：pointer/wheel/key/IME 转发整族不挂载——不是
  // 藏起来，是页面上根本没有这些监听（元素选择/键盘/平移/交还钮同理不渲染）。
  if (watch) {
    return () => {
      if (!closed) {
        closed = true;
        sharedZoom.destroy();
        if (socket) try { socket.close(1000); } catch {}
        image.removeAttribute('src');
        pane.classList.remove('takeover-viewer');
      }
      if (unsubAgents) unsubAgents();
    };
  }
  const coords = event => {
    const r = image.getBoundingClientRect();
    const width = viewport?.deviceWidth || image.naturalWidth;
    const height = viewport?.deviceHeight || image.naturalHeight;
    return { x: Math.max(0, (event.clientX - r.left) * width / r.width), y: Math.max(0, (event.clientY - r.top) * height / r.height) };
  };
  const input = event => { if (!inputRevoked) send({ type: 'input', event }); };
  let touch = null;
  image.onpointerdown = event => {
    if (inputRevoked) return;
    image.focus(); image.setPointerCapture(event.pointerId);
    if (event.pointerType === 'touch') touch = { x: event.clientX, y: event.clientY, moved: false };
    else input({ type: 'mousePressed', ...coords(event), button: 'left', clickCount: 1 });
  };
  image.onpointermove = event => {
    if (inputRevoked) return;
    if (touch && event.pointerType === 'touch') {
      const dx = touch.x - event.clientX, dy = touch.y - event.clientY;
      if (Math.abs(dx) + Math.abs(dy) > 1) {
        touch.moved = true;
        if (panning) { viewportBox.scrollLeft += dx; viewportBox.scrollTop += dy; }
        else input({ type: 'mouseWheel', ...coords(event), deltaX: dx, deltaY: dy });
      }
      touch.x = event.clientX; touch.y = event.clientY;
    } else input({ type: 'mouseMoved', ...coords(event), button: event.buttons ? 'left' : 'none' });
  };
  image.onpointerup = event => {
    if (inputRevoked) return;
    if (touch && event.pointerType === 'touch') {
      if (!touch.moved) { input({ type: 'mousePressed', ...coords(event), button: 'left', clickCount: 1 }); input({ type: 'mouseReleased', ...coords(event), button: 'left', clickCount: 1 }); }
      touch = null;
    } else input({ type: 'mouseReleased', ...coords(event), button: 'left', clickCount: 1 });
  };
  bindImeGuard(textInput);
  textInput.addEventListener('input', event => {
    if (inputRevoked) return;
    if (isImeComposing(event, textInput) && /** @type {InputEvent} */ (event).inputType !== 'insertFromComposition') return;
    if (textInput.value) input({ type: 'insertText', text: textInput.value });
    textInput.value = '';
  });
  textInput.addEventListener('keydown', event => {
    if (inputRevoked || isImeComposing(event, textInput)) return;
    if (['Enter', 'Backspace', 'ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(event.key)) {
      event.preventDefault();
      input({ type: 'keyDown', key: event.key, code: event.code });
    }
  });
  textInput.addEventListener('keyup', event => {
    if (inputRevoked) return;
    if (['Enter', 'Backspace', 'ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(event.key))
      input({ type: 'keyUp', key: event.key, code: event.code });
  });
  image.onwheel = event => { if (inputRevoked) return; event.preventDefault(); input({ type: 'mouseWheel', ...coords(event), deltaX: event.deltaX, deltaY: event.deltaY }); };
  image.onkeydown = event => { if (inputRevoked) return; event.preventDefault(); if (event.key.length === 1 && !event.ctrlKey && !event.metaKey) input({ type: 'insertText', text: event.key }); else input({ type: 'keyDown', key: event.key, code: event.code }); };
  image.onkeyup = event => { if (inputRevoked) return; if (event.key.length !== 1) input({ type: 'keyUp', key: event.key, code: event.code }); };
  finish.onclick = () => {
    // 先撤销人工输入，再经 AskHost 回执恢复后台智能体（R6）。
    inputRevoked = true;
    selecting = false;
    if (textInput) { textInput.hidden = true; textInput.blur(); }
    if (overlay) overlay.replaceChildren();
    finish.disabled = true;
    send({ type: 'finish' });
  };
  return () => {
    if (!closed) {
      closed = true;
      sharedZoom.destroy();
      if (socket) try { socket.close(1000); } catch {}
      image.removeAttribute('src');
      pane.classList.remove('takeover-viewer');
    }
    if (unsubAgents) unsubAgents();
  };
}
