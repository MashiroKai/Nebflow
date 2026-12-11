// CU M2 只读窗口观察查看器（严格只读：零输入控件、零接管按钮、零重复关闭按钮）。
import { viewerControlIcon } from './shared.js';
import { createIconsIn } from '../utils.js';

const disposers = new WeakMap();

export function cuWatchTabKey(taskSessionId, deviceId, targetKey, generation) {
  const s = String(taskSessionId || 'local').trim();
  const d = String(deviceId || 'local').trim();
  const k = String(targetKey || '').trim();
  const g = String(generation || '0').trim();
  return `cu-watch:${s}:${d}:${k}@${g}`;
}

export async function openCuWorkspaceTab(
  id,
  item,
  { tabs, openTab, setActiveTab, renderCanvasHeader, importFileViewers, renderFilePlaceholder, getActiveTabId }
) {
  if (!item?.ticket) return;
  if (tabs.has(id)) {
    if (!item.background) setActiveTab(id);
    return;
  }
  const tabTitle = item.title || 'CU 窗口只读观察';
  const entry = openTab(id, tabTitle, { type: 'cu-watch', pinned: true, background: !!item.background });
  if (!entry) return;
  entry.buStatus = '';
  if (entry.tabEl) delete entry.tabEl.dataset.buStatus;
  if (getActiveTabId() === id) renderCanvasHeader();
  const viewer = await importFileViewers();
  if (!viewer) {
    renderFilePlaceholder(entry.paneEl, '无法加载 CU 观察视图', id);
    return;
  }
  await viewer.renderFile(entry.paneEl, {
    itemType: 'cu-watch',
    ticket: item.ticket,
    taskSessionId: item.taskSessionId,
    deviceId: item.deviceId || 'local',
    targetKey: item.targetKey,
    generation: item.generation,
    stableId: item.stableId,
    title: item.title,
  });
}

function mountCuWatch(pane, ctx) {
  const prev = disposers.get(pane);
  if (prev) prev();

  pane.replaceChildren();
  pane.dataset.cuReadonly = 'true';

  const root = document.createElement('div');
  root.className = 'takeover-viewer cu-watch-viewer';
  root.setAttribute('data-readonly', 'true');

  // 顶部只读状态横幅（不暴露任何人工输入控件）
  const banner = document.createElement('div');
  banner.className = 'live-banner-strip live-banner-watch';

  const bannerLeft = document.createElement('div');
  bannerLeft.className = 'live-banner-left';
  const bannerDot = document.createElement('span');
  bannerDot.className = 'live-banner-dot dot-live';
  const bannerText = document.createElement('span');
  bannerText.className = 'cu-banner-text';
  bannerText.textContent = '只读观察 · Windows 窗口隔离直播';
  bannerLeft.append(bannerDot, bannerText);

  const bannerRight = document.createElement('div');
  bannerRight.className = 'live-banner-right';
  const bannerMeta = document.createElement('span');
  bannerMeta.className = 'live-banner-meta';
  bannerMeta.textContent = '仅只读';
  bannerRight.append(bannerMeta);
  banner.append(bannerLeft, bannerRight);

  // 失活/关闭遮罩：末帧灰置锁定，零重复关闭按钮，仅保留唯一独特动作「重选窗口」
  const closedOverlay = document.createElement('div');
  closedOverlay.className = 'bu-window-closed cu-window-closed';
  closedOverlay.setAttribute('role', 'status');
  closedOverlay.hidden = true;

  const closedBadge = document.createElement('div');
  closedBadge.className = 'cu-closed-badge';
  closedBadge.textContent = '已失活 · 末帧存档（非直播）';

  const closedText = document.createElement('div');
  closedText.className = 'bu-window-closed-text';
  closedText.textContent = '目标窗口已关闭或句柄已失效，不自动跟随新窗口';

  const reselectBtn = document.createElement('button');
  reselectBtn.type = 'button';
  reselectBtn.className = 'ui-btn ui-btn-secondary cu-reselect-btn';
  reselectBtn.textContent = '重选窗口';
  reselectBtn.addEventListener('click', () => {
    window.dispatchEvent(new CustomEvent('stand:open-live-sessions', { detail: { preferCuPicker: true } }));
  });
  closedOverlay.append(closedBadge, closedText, reselectBtn);

  const viewport = document.createElement('div');
  viewport.className = 'takeover-viewport canvas-viewer-safe-top';
  const stage = document.createElement('div');
  stage.className = 'takeover-stage';
  const image = document.createElement('img');
  image.className = 'takeover-image cu-watch-image';
  image.alt = ctx?.title ? `CU 只读观察：${ctx.title}` : 'CU 窗口只读画面';
  image.draggable = false;
  stage.append(image);
  viewport.append(stage);

  // 底部左胶囊（切换窗口 / 刷新画面），严格只读
  const leftPills = document.createElement('div');
  leftPills.className = 'ui-pill-group nf-glass live-viewer-pills-left';
  leftPills.setAttribute('role', 'group');
  leftPills.setAttribute('aria-label', '窗口控制');

  const switchWindowBtn = document.createElement('button');
  switchWindowBtn.type = 'button';
  switchWindowBtn.className = 'ui-pill-btn cu-switch-window-btn';
  switchWindowBtn.title = '切换窗口';
  switchWindowBtn.setAttribute('aria-label', '切换窗口');
  switchWindowBtn.innerHTML = '<i data-lucide="monitor"></i>';
  switchWindowBtn.addEventListener('click', () => {
    window.dispatchEvent(new CustomEvent('stand:open-live-sessions', { detail: { preferCuPicker: true } }));
  });

  const refreshBtn = document.createElement('button');
  refreshBtn.type = 'button';
  refreshBtn.className = 'ui-pill-btn cu-refresh-btn';
  refreshBtn.title = '刷新画面';
  refreshBtn.setAttribute('aria-label', '刷新画面');
  refreshBtn.innerHTML = '<i data-lucide="refresh-cw"></i>';

  leftPills.append(switchWindowBtn, refreshBtn);

  // 底部右胶囊：缩放与全屏控制，绝不挂载鼠标/键盘/输入监听或接管按钮
  const pills = document.createElement('div');
  pills.className = 'ui-pill-group nf-glass live-viewer-pills';
  pills.setAttribute('role', 'group');
  pills.setAttribute('aria-label', '视图缩放');

  const zoomInBtn = document.createElement('button');
  zoomInBtn.type = 'button';
  zoomInBtn.className = 'ui-pill-btn takeover-zoom-in';
  zoomInBtn.title = '放大画面';
  zoomInBtn.setAttribute('aria-label', '放大画面');
  zoomInBtn.innerHTML = viewerControlIcon('plus');

  const zoomResetBtn = document.createElement('button');
  zoomResetBtn.type = 'button';
  zoomResetBtn.className = 'ui-pill-btn takeover-zoom';
  zoomResetBtn.title = '适应窗口';
  zoomResetBtn.setAttribute('aria-label', '适应窗口');
  zoomResetBtn.innerHTML = viewerControlIcon('maximize');

  const fullscreenBtn = document.createElement('button');
  fullscreenBtn.type = 'button';
  fullscreenBtn.className = 'ui-pill-btn cu-fullscreen-btn';
  fullscreenBtn.title = '全屏';
  fullscreenBtn.setAttribute('aria-label', '全屏');
  fullscreenBtn.innerHTML = '<i data-lucide="expand"></i>';
  fullscreenBtn.addEventListener('click', () => {
    if (document.fullscreenElement === root) {
      document.exitFullscreen?.().catch(() => {});
    } else {
      root.requestFullscreen?.().catch(() => {});
    }
  });

  pills.append(zoomInBtn, zoomResetBtn, fullscreenBtn);

  let zoomMode = 'fit';
  let scale = 1;
  const applyZoom = () => {
    if (zoomMode === 'fit') {
      scale = 1;
      image.style.maxWidth = '';
      image.style.maxHeight = '';
      image.style.transform = '';
      zoomResetBtn.classList.add('is-active');
      zoomInBtn.classList.remove('is-active');
    } else {
      image.style.maxWidth = 'none';
      image.style.maxHeight = 'none';
      image.style.transform = `scale(${scale})`;
      image.style.transformOrigin = 'top left';
      zoomResetBtn.classList.remove('is-active');
      zoomInBtn.classList.add('is-active');
    }
  };
  zoomInBtn.addEventListener('click', () => {
    zoomMode = 'manual';
    scale = Math.min(2.5, +(scale + 0.25).toFixed(2));
    applyZoom();
  });
  zoomResetBtn.addEventListener('click', () => {
    zoomMode = 'fit';
    applyZoom();
  });
  applyZoom();

  root.append(banner, viewport, leftPills, pills, closedOverlay);
  pane.append(root);
  createIconsIn(root);

  let disposed = false;
  let terminalClosed = false;
  let socket = null;

  const enterClosedState = (reasonCode = 'TARGET_GONE') => {
    terminalClosed = true;
    banner.className = 'live-banner-strip live-banner-disconnected';
    bannerDot.className = 'live-banner-dot dot-off';
    bannerText.textContent = '已失活 · 末帧存档（非直播）';
    bannerMeta.textContent = '非直播';
    image.classList.add('cu-last-frame-locked');
    closedText.textContent = `目标窗口已关闭或句柄已失效（${reasonCode}），不自动跟随新窗口`;
    closedOverlay.hidden = false;
  };

  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const wsUrl = `${proto}//${location.host}/ws/cu-watch`;

  const connect = () => {
    if (disposed || !ctx?.ticket) return;
    const ws = new WebSocket(wsUrl);
    socket = ws;
    ws.onopen = () => {
      if (ws !== socket || disposed) return;
      ws.send(JSON.stringify({ type: 'start', ticket: ctx.ticket }));
    };
    ws.onmessage = ev => {
      if (ws !== socket || disposed) return;
      let msg;
      try {
        msg = JSON.parse(ev.data);
      } catch {
        return;
      }
      if (msg.type === 'frame') {
        const payload = msg.frame || msg;
        if (payload?.data) {
          image.src = `data:image/jpeg;base64,${payload.data}`;
        }
        return;
      }
      if (msg.type === 'status') {
        if (msg.state === 'target_closed') {
          enterClosedState(msg.reasonCode || 'TARGET_GONE');
          return;
        }
        if (msg.ready) {
          banner.className = 'live-banner-strip live-banner-watch';
          bannerDot.className = 'live-banner-dot dot-live';
          bannerText.textContent = '只读观察 · Windows 窗口隔离直播';
          bannerMeta.textContent = '仅只读';
          return;
        }
        if (msg.errorCode || msg.error) {
          banner.className = 'live-banner-strip live-banner-disconnected';
          bannerDot.className = 'live-banner-dot dot-off';
          bannerText.textContent = msg.error || msg.errorCode;
          bannerMeta.textContent = msg.errorCode || '异常';
        }
      }
    };
    ws.onclose = () => {
      if (ws !== socket || disposed || terminalClosed) return;
      banner.className = 'live-banner-strip live-banner-disconnected';
      bannerDot.className = 'live-banner-dot dot-off';
      bannerText.textContent = '观察连接已断开 · 末帧保留（非直播）';
      bannerMeta.textContent = '已断开';
      image.classList.add('cu-last-frame-locked');
    };
  };

  connect();

  refreshBtn.addEventListener('click', () => {
    if (disposed || terminalClosed) return;
    if (socket) {
      try { socket.close(1000); } catch { /* ignore */ }
      socket = null;
    }
    image.classList.remove('cu-last-frame-locked');
    connect();
  });

  const cleanup = () => {
    disposed = true;
    if (socket) {
      try {
        socket.close(1000);
      } catch {
        // ignore
      }
      socket = null;
    }
    disposers.delete(pane);
  };
  disposers.set(pane, cleanup);
  return cleanup;
}

export default {
  name: 'cu-watch',
  label: 'CU 窗口只读观察',
  extensions: [],
  binary: false,
  priority: 0,
  render(pane, ctx) {
    mountCuWatch(pane, ctx);
  },
  dispose(pane) {
    const fn = disposers.get(pane);
    if (fn) fn();
  },
};
