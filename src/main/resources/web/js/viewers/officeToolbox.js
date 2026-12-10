// viewers/officeToolbox.js — Canvas-standard FAB + animated side/bottom drawers for Office viewers (PPTX / DOCX / XLSX).

import { escapeHtml } from './shared.js';
import { createIconsIn } from '../utils.js';
import { getOnlyOfficeStatus, openOnlyOfficeSetupGuide } from './onlyoffice.js';

/**
 * Mount Canvas-standard floating action buttons and expandable drawers onto `pane`.
 * @param {HTMLElement} pane
 * @param {any} options
 */
export function mountOfficeToolbox(pane, options) {
  if (!pane) return null;
  const prevCleanup = /** @type {any} */ (pane)._officeToolboxCleanup;
  if (typeof prevCleanup === 'function') {
    try { prevCleanup(); } catch (_) { /* ignore */ }
  }

  const {
    fileType = 'office',
    mode = 'preview',
    ooStatus = null,
    hasOnlyOfficeSupport = false,
    slides = null,
    onlyoffice = null,
    onSwitchToOnlyOffice = null,
    onReloadPreview = null,
  } = options || {};

  let currentOoStatus = ooStatus || { available: false, url: 'http://127.0.0.1:8080', reason: 'unreachable' };
  let isDirty = !!(onlyoffice && onlyoffice.isDirty);
  let slidesOpen = false;
  let toolboxOpen = false;
  let thumbsRendered = false;

  // ── 1. FAB Row (Canvas-standard g2-fab + canvas-button) ─────────────────
  const fabRow = document.createElement('div');
  fabRow.className = 'nf-office-fab-row';

  /** @type {HTMLButtonElement|null} */
  let slidesFab = null;
  /** @type {HTMLElement|null} */
  let slidesDrawer = null;
  /** @type {HTMLElement|null} */
  let slidesList = null;

  if (slides && slides.total > 0) {
    slidesFab = document.createElement('button');
    slidesFab.type = 'button';
    slidesFab.className = 'g2-fab canvas-button nf-pptx-slides-fab';
    slidesFab.setAttribute('aria-label', '幻灯片目录预览');
    slidesFab.setAttribute('aria-pressed', 'false');
    slidesFab.title = '展开幻灯片目录';
    slidesFab.innerHTML = '<i data-lucide="layers"></i>';
    fabRow.appendChild(slidesFab);
  }

  const toolboxFab = document.createElement('button');
  toolboxFab.type = 'button';
  toolboxFab.className = 'g2-fab canvas-button nf-office-toolbox-fab';
  toolboxFab.setAttribute('aria-label', 'Office 工具箱');
  toolboxFab.setAttribute('aria-pressed', 'false');
  toolboxFab.title = '展开 Office 编辑工具箱';
  toolboxFab.innerHTML = '<i data-lucide="sliders-horizontal"></i>';
  fabRow.appendChild(toolboxFab);

  // ── 2. PPTX Side Slide Preview Drawer ───────────────────────────────────
  if (slides && slides.total > 0) {
    slidesDrawer = document.createElement('aside');
    slidesDrawer.className = 'nf-pptx-slides-drawer';
    slidesDrawer.setAttribute('aria-label', '幻灯片目录预览');
    slidesDrawer.setAttribute('aria-hidden', 'true');
    slidesDrawer.innerHTML = `
      <div class="nf-office-drawer-head">
        <span class="nf-office-drawer-title">幻灯片预览 (${slides.total})</span>
        <button type="button" class="ui-close-btn nf-office-drawer-close" aria-label="关闭幻灯片目录">
          <i data-lucide="x"></i>
        </button>
      </div>
      <div class="nf-pptx-slides-list" role="list"></div>
    `;
    slidesList = slidesDrawer.querySelector('.nf-pptx-slides-list');

    for (let i = 0; i < slides.total; i++) {
      const item = document.createElement('button');
      item.type = 'button';
      item.className = 'nf-pptx-slide-thumb-item' + (i === slides.currentPage ? ' active' : '');
      item.dataset.slideIdx = String(i);
      item.setAttribute('role', 'listitem');
      item.setAttribute('aria-current', i === slides.currentPage ? 'true' : 'false');

      const d = slides.slideDims[i] || slides.slideDims[0] || { w: 960, h: 720 };
      const ratio = Math.max(0.4, Math.min(1.5, d.h / (d.w || 960)));
      item.innerHTML = `
        <div class="nf-pptx-slide-thumb-box" style="aspect-ratio: 1 / ${ratio.toFixed(4)};">
          <div class="nf-pptx-slide-thumb-placeholder">第 ${i + 1} 页</div>
        </div>
        <div class="nf-pptx-slide-thumb-meta">
          <span class="nf-pptx-slide-thumb-num">${i + 1} / ${slides.total}</span>
          <span class="nf-pptx-slide-thumb-tag">幻灯片</span>
        </div>
      `;
      item.addEventListener('click', () => {
        if (typeof slides.onSelectPage === 'function') {
          slides.onSelectPage(i);
        }
        if (document.body.classList.contains('mobile-layer') || window.innerWidth <= 768) {
          setSlidesOpen(false);
        }
      });
      slidesList?.appendChild(item);
    }

    slidesDrawer.querySelector('.nf-office-drawer-close')?.addEventListener('click', () => setSlidesOpen(false));
    pane.appendChild(slidesDrawer);
  }

  // ── 3. Office Edit Toolbox Expandable Panel ─────────────────────────────
  const toolboxPanel = document.createElement('section');
  toolboxPanel.className = 'nf-office-toolbox';
  toolboxPanel.setAttribute('aria-label', 'Office 编辑工具箱');
  toolboxPanel.setAttribute('aria-hidden', 'true');

  const typeLabel = fileType.toUpperCase();
  const modeText = mode === 'onlyoffice' ? 'OnlyOffice 编辑' : '本地只读预览';
  const ooConnected = Boolean(currentOoStatus && currentOoStatus.available);
  const ooUrl = (currentOoStatus && currentOoStatus.url) || 'http://127.0.0.1:8080';

  toolboxPanel.innerHTML = `
    <div class="nf-office-drawer-head">
      <div class="nf-office-toolbox-title-wrap">
        <span class="nf-office-drawer-title">${escapeHtml(typeLabel)} 工具箱</span>
        <span class="nf-office-mode-badge ${mode === 'onlyoffice' ? 'is-online' : ''}">${escapeHtml(modeText)}</span>
      </div>
      <button type="button" class="ui-close-btn nf-office-drawer-close" aria-label="关闭工具箱">
        <i data-lucide="x"></i>
      </button>
    </div>
    <div class="nf-office-toolbox-body">
      <div class="nf-tb-card">
        <div class="nf-tb-row">
          <span class="nf-tb-label">OnlyOffice 服务</span>
          <span class="nf-tb-status-pill ${ooConnected ? 'is-ok' : 'is-off'}">
            <span class="nf-tb-dot"></span>
            <span class="nf-tb-status-text">${ooConnected ? '已连接' : '未连接'}</span>
          </span>
        </div>
        <div class="nf-tb-subtext">${escapeHtml(ooUrl)}</div>
        ${mode === 'onlyoffice' ? `
          <div class="nf-tb-row nf-tb-save-row">
            <span class="nf-tb-label">保存状态</span>
            <span class="nf-tb-save-state">${isDirty ? '有未保存修改' : '已保存'}</span>
          </div>
          <div class="nf-tb-actions">
            <button type="button" class="nf-tb-btn nf-tb-btn--primary nf-tb-save-btn">
              <i data-lucide="save"></i><span>保存 / 同步</span>
            </button>
            <button type="button" class="nf-tb-btn nf-tb-preview-btn">
              <i data-lucide="eye"></i><span>本地预览</span>
            </button>
            <button type="button" class="nf-tb-btn nf-tb-reconnect-btn">
              <i data-lucide="refresh-cw"></i><span>重连</span>
            </button>
          </div>
        ` : (hasOnlyOfficeSupport ? `
          <div class="nf-tb-actions">
            <button type="button" class="nf-tb-btn nf-tb-btn--primary nf-tb-connect-btn">
              <i data-lucide="edit-3"></i><span>${ooConnected ? '切换到编辑模式' : '连接 OnlyOffice 编辑'}</span>
            </button>
            <button type="button" class="nf-tb-btn nf-tb-guide-btn">
              <i data-lucide="help-circle"></i><span>启动指引</span>
            </button>
          </div>
        ` : `
          <div class="nf-tb-subtext">当前为只读/临时附件视图，支持本地浏览。</div>
        `)}
      </div>
      ${slides && slides.total > 0 ? `
        <div class="nf-tb-card">
          <div class="nf-tb-section-title">幻灯片与视图</div>
          <div class="nf-tb-control-row">
            <button type="button" class="nf-tb-btn nf-tb-prev-slide" aria-label="上一页">
              <i data-lucide="chevron-left"></i>
            </button>
            <span class="nf-tb-readout nf-tb-page-readout">${slides.currentPage + 1} / ${slides.total}</span>
            <button type="button" class="nf-tb-btn nf-tb-next-slide" aria-label="下一页">
              <i data-lucide="chevron-right"></i>
            </button>
            <button type="button" class="nf-tb-btn nf-tb-open-slides">
              <i data-lucide="layers"></i><span>目录</span>
            </button>
          </div>
          <div class="nf-tb-control-row">
            <button type="button" class="nf-tb-btn nf-tb-zoom-out" aria-label="缩小">
              <i data-lucide="minus"></i>
            </button>
            <span class="nf-tb-readout nf-tb-zoom-readout">${Math.round((slides.getZoom ? slides.getZoom() : 1) * 100)}%</span>
            <button type="button" class="nf-tb-btn nf-tb-zoom-in" aria-label="放大">
              <i data-lucide="plus"></i>
            </button>
            <button type="button" class="nf-tb-btn nf-tb-fit-btn">
              <i data-lucide="maximize-2"></i><span>适应</span>
            </button>
          </div>
        </div>
      ` : (mode === 'preview' && typeof onReloadPreview === 'function' ? `
        <div class="nf-tb-card">
          <div class="nf-tb-section-title">视图控制</div>
          <div class="nf-tb-actions">
            <button type="button" class="nf-tb-btn nf-tb-reload-btn">
              <i data-lucide="refresh-cw"></i><span>重新加载文档</span>
            </button>
          </div>
        </div>
      ` : '')}
    </div>
  `;

  pane.appendChild(toolboxPanel);
  pane.appendChild(fabRow);
  createIconsIn(fabRow);
  if (slidesDrawer) createIconsIn(slidesDrawer);
  createIconsIn(toolboxPanel);

  // ── 4. Thumbnail Lazy Hydration ─────────────────────────────────────────
  const ensureThumbsRendered = () => {
    if (thumbsRendered || !slides || !slidesList) return;
    thumbsRendered = true;
    const boxes = slidesList.querySelectorAll('.nf-pptx-slide-thumb-box');
    boxes.forEach((box, idx) => {
      const d = slides.slideDims[idx] || slides.slideDims[0] || { w: 960, h: 720 };
      const thumbW = 192;
      const scale = thumbW / (d.w || 960);
      const h = Math.max(40, Math.round((d.h || 720) * scale));
      const iframe = document.createElement('iframe');
      iframe.setAttribute('sandbox', '');
      iframe.title = `Slide ${idx + 1}`;
      iframe.className = 'nf-pptx-slide-thumb-frame';
      iframe.style.width = thumbW + 'px';
      iframe.style.height = h + 'px';
      iframe.srcdoc = slides.buildSlideShell(slides.unitsHtml[idx] || '', d, scale);
      box.innerHTML = '';
      box.appendChild(iframe);
    });
  };

  // ── 5. Open / Close State Machines ──────────────────────────────────────
  const setSlidesOpen = (next) => {
    if (!slidesDrawer || !slidesFab) return;
    slidesOpen = !!next;
    if (slidesOpen) {
      setToolboxOpen(false);
      ensureThumbsRendered();
      const activeEl = slidesList?.querySelector('.nf-pptx-slide-thumb-item.active');
      if (activeEl) activeEl.scrollIntoView({ block: 'nearest' });
    }
    slidesDrawer.classList.toggle('is-open', slidesOpen);
    slidesDrawer.setAttribute('aria-hidden', slidesOpen ? 'false' : 'true');
    slidesFab.setAttribute('aria-pressed', slidesOpen ? 'true' : 'false');
    slidesFab.classList.toggle('active', slidesOpen);
  };

  const setToolboxOpen = (next) => {
    toolboxOpen = !!next;
    if (toolboxOpen && slidesOpen) {
      setSlidesOpen(false);
    }
    toolboxPanel.classList.toggle('is-open', toolboxOpen);
    toolboxPanel.setAttribute('aria-hidden', toolboxOpen ? 'false' : 'true');
    toolboxFab.setAttribute('aria-pressed', toolboxOpen ? 'true' : 'false');
    toolboxFab.classList.toggle('active', toolboxOpen);
  };

  const closeAll = () => {
    setSlidesOpen(false);
    setToolboxOpen(false);
  };

  slidesFab?.addEventListener('click', (e) => {
    e.stopPropagation();
    setSlidesOpen(!slidesOpen);
  });

  toolboxFab.addEventListener('click', (e) => {
    e.stopPropagation();
    setToolboxOpen(!toolboxOpen);
  });

  toolboxPanel.querySelector('.nf-office-drawer-close')?.addEventListener('click', () => setToolboxOpen(false));

  // Wire toolbox actions
  const saveStateEl = toolboxPanel.querySelector('.nf-tb-save-state');
  const saveBtn = /** @type {HTMLButtonElement|null} */ (toolboxPanel.querySelector('.nf-tb-save-btn'));
  saveBtn?.addEventListener('click', async () => {
    if (!onlyoffice || typeof onlyoffice.onSave !== 'function') return;
    saveBtn.disabled = true;
    const ok = await onlyoffice.onSave();
    saveBtn.disabled = false;
    if (saveStateEl) {
      saveStateEl.textContent = ok ? '已触发同步' : '已发送保存指令';
    }
  });

  toolboxPanel.querySelector('.nf-tb-preview-btn')?.addEventListener('click', () => {
    setToolboxOpen(false);
    if (onlyoffice && typeof onlyoffice.onSwitchToPreview === 'function') {
      onlyoffice.onSwitchToPreview();
    }
  });

  toolboxPanel.querySelector('.nf-tb-reconnect-btn')?.addEventListener('click', () => {
    setToolboxOpen(false);
    if (onlyoffice && typeof onlyoffice.onReconnect === 'function') {
      onlyoffice.onReconnect();
    }
  });

  const connectBtn = /** @type {HTMLButtonElement|null} */ (toolboxPanel.querySelector('.nf-tb-connect-btn'));
  connectBtn?.addEventListener('click', async () => {
    connectBtn.disabled = true;
    const status = await getOnlyOfficeStatus(true);
    currentOoStatus = status;
    connectBtn.disabled = false;
    if (status && status.available) {
      setToolboxOpen(false);
      if (typeof onSwitchToOnlyOffice === 'function') onSwitchToOnlyOffice();
    } else {
      openOnlyOfficeSetupGuide(status, onSwitchToOnlyOffice || undefined);
    }
  });

  toolboxPanel.querySelector('.nf-tb-guide-btn')?.addEventListener('click', () => {
    openOnlyOfficeSetupGuide(currentOoStatus, onSwitchToOnlyOffice || undefined);
  });

  toolboxPanel.querySelector('.nf-tb-reload-btn')?.addEventListener('click', () => {
    setToolboxOpen(false);
    if (typeof onReloadPreview === 'function') onReloadPreview();
  });

  // Wire PPTX slide & zoom controls inside toolbox
  const pageReadout = toolboxPanel.querySelector('.nf-tb-page-readout');
  const zoomReadout = toolboxPanel.querySelector('.nf-tb-zoom-readout');
  const prevSlideBtn = /** @type {HTMLButtonElement|null} */ (toolboxPanel.querySelector('.nf-tb-prev-slide'));
  const nextSlideBtn = /** @type {HTMLButtonElement|null} */ (toolboxPanel.querySelector('.nf-tb-next-slide'));

  if (slides) {
    prevSlideBtn?.addEventListener('click', () => slides.onSelectPage?.(Math.max(0, slides.currentPage - 1)));
    nextSlideBtn?.addEventListener('click', () => slides.onSelectPage?.(Math.min(slides.total - 1, slides.currentPage + 1)));
    toolboxPanel.querySelector('.nf-tb-open-slides')?.addEventListener('click', () => setSlidesOpen(true));
    toolboxPanel.querySelector('.nf-tb-zoom-out')?.addEventListener('click', () => slides.onZoomStep?.(-0.2));
    toolboxPanel.querySelector('.nf-tb-zoom-in')?.addEventListener('click', () => slides.onZoomStep?.(0.2));
    toolboxPanel.querySelector('.nf-tb-fit-btn')?.addEventListener('click', () => slides.onFit?.());
  }

  // Close on outside click & Escape
  const onDocPointerDown = (/** @type {PointerEvent} */ e) => {
    if (!slidesOpen && !toolboxOpen) return;
    const target = /** @type {Node|null} */ (e.target);
    if (!target) return;
    if (fabRow.contains(target)) return;
    if (slidesDrawer && slidesDrawer.contains(target)) return;
    if (toolboxPanel.contains(target)) return;
    closeAll();
  };
  const onDocKeyDown = (/** @type {KeyboardEvent} */ e) => {
    if (e.key === 'Escape' && (slidesOpen || toolboxOpen)) {
      e.stopPropagation();
      closeAll();
    }
  };
  document.addEventListener('pointerdown', onDocPointerDown, true);
  document.addEventListener('keydown', onDocKeyDown);

  const destroy = () => {
    document.removeEventListener('pointerdown', onDocPointerDown, true);
    document.removeEventListener('keydown', onDocKeyDown);
    fabRow.remove();
    slidesDrawer?.remove();
    toolboxPanel.remove();
    if (/** @type {any} */ (pane)._officeToolboxCleanup === destroy) {
      /** @type {any} */ (pane)._officeToolboxCleanup = null;
    }
  };
  /** @type {any} */ (pane)._officeToolboxCleanup = destroy;

  return {
    updateSlideState({ currentPage, total, userZoom }) {
      if (slides) slides.currentPage = currentPage;
      if (pageReadout) pageReadout.textContent = `${currentPage + 1} / ${total}`;
      if (zoomReadout && typeof userZoom === 'number') zoomReadout.textContent = `${Math.round(userZoom * 100)}%`;
      if (prevSlideBtn) prevSlideBtn.disabled = currentPage <= 0;
      if (nextSlideBtn) nextSlideBtn.disabled = currentPage >= total - 1;
      if (slidesList) {
        slidesList.querySelectorAll('.nf-pptx-slide-thumb-item').forEach((el, idx) => {
          const isActive = idx === currentPage;
          el.classList.toggle('active', isActive);
          el.setAttribute('aria-current', isActive ? 'true' : 'false');
        });
      }
    },
    setDirty(dirty) {
      isDirty = !!dirty;
      if (saveStateEl) saveStateEl.textContent = isDirty ? '有未保存修改' : '已保存';
    },
    openSlides: () => setSlidesOpen(true),
    openToolbox: () => setToolboxOpen(true),
    closeAll,
    destroy,
  };
}
