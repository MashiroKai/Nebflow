// mobileEdgeSwipeBack.js — 手机端统一左边缘右滑返回控制器（唯一真源）。
//
// 职责：
//   1. 在移动端/窄屏模式下，监听左边缘（startX <= 36px）右滑手势；
//   2. 按「最高可见浮层（backSwipe 栈 / 独立带返回按钮弹窗）→ 手机页面栈（含 #main 对话与 .mobile-page.live）」
//      顺序解析当前最顶层可返回目标，实现逐层返回；
//   3. 严格防误触：方向锁（dx > 12 && dx > |dy| * 1.4）、纵向滚动让位、忽略多指、
//      不与 convSwipeActions 冲突、不抢占 scrollLeft > 0 的横向滚动容器或缩放图片预览；
//   4. 轻量视觉反馈：左边缘跟手指示胶囊 + 当前层轻量阻尼位移，达标提交，未达标平滑回弹。

import { topBackHandler, runTopBack } from './gesture/backSwipe.js';

const EDGE_HOTSPOT_PX = 40;
const LOCK_DX_PX = 8;
const LOCK_VERTICAL_PX = 12;
const LOCK_RATIO = 0.75;
const COMMIT_DX_PX = 72;
const FLICK_MIN_DX_PX = 36;
const FLICK_MAX_DT_MS = 240;
const FLICK_MIN_VELOCITY = 0.35; // px/ms
const SPRING_MS = 220;
const SPRING_EASE = 'cubic-bezier(0.16, 1, 0.3, 1)';
const SENTINEL_KEY = '__nfMobileBackSentinel';

const FORM_OR_BACK_SEL = [
  'input',
  'textarea',
  'select',
  '[contenteditable="true"]',
  '.mobile-back-btn',
  '.mfs-back',
  '.fm-pick-back',
  '.flowmap-back-btn',
  '#bot-mobile-return-btn',
].join(',');

const STANDALONE_BACK_SEL = [
  '#canvas-fav-page.is-open .mobile-back-btn',
  '.mobile-subpage .mobile-back-btn',
  '#fm-group-create-overlay .mobile-back-btn',
  '#fm-group-create-overlay .fm-pick-back',
  '.ds-overlay.on .mobile-back-btn',
  '.mfs-overlay .mfs-back',
  '.flowmap-back-btn',
].join(',');

let installed = false;
let navProvider = null;
let g = null;
let pillEl = null;
let dispatchingSyntheticCancel = false;
let suppressSentinelPopCount = 0;

const reduceMotion = () => {
  try { return window.matchMedia('(prefers-reduced-motion: reduce)').matches; } catch { return false; }
};

function isMobileMode() {
  return document.body.classList.contains('mobile-layer') || window.innerWidth <= 768;
}

function isVisible(el) {
  if (!el || !el.isConnected) return false;
  const cs = getComputedStyle(el);
  if (cs.display === 'none' || cs.visibility === 'hidden') return false;
  const r = el.getBoundingClientRect();
  return r.width > 0 && r.height > 0;
}

function getEffectiveZIndex(el) {
  let cur = el;
  let maxZ = 0;
  while (cur && cur !== document.body && cur !== document.documentElement) {
    const z = parseInt(getComputedStyle(cur).zIndex, 10);
    if (!Number.isNaN(z) && z > maxZ) maxZ = z;
    cur = cur.parentElement;
  }
  return maxZ;
}

function isInHorizontalScrollWithOffset(target) {
  let cur = target instanceof Element ? target : null;
  while (cur && cur !== document.body && cur !== document.documentElement) {
    if (cur.scrollWidth > cur.clientWidth + 2 && cur.scrollLeft > 0) {
      const ox = getComputedStyle(cur).overflowX;
      if (ox === 'auto' || ox === 'scroll' || ox === 'overlay') return true;
    }
    cur = cur.parentElement;
  }
  return false;
}

function isLightboxZoomedDrag(target) {
  const el = target instanceof Element ? target : null;
  if (!el) return false;
  const stage = el.closest('.nf-lightbox-stage, .nf-lightbox-body');
  if (!stage) return false;
  const img = stage.querySelector('img');
  if (!img) return false;
  const tf = img.style.transform || '';
  const m = /scale\(([\d.]+)\)/.exec(tf);
  if (m && parseFloat(m[1]) > 1.05) return true;
  return img.getBoundingClientRect().width > window.innerWidth * 1.05;
}

function findHighestStandaloneBack() {
  const btns = Array.from(document.querySelectorAll(STANDALONE_BACK_SEL)).filter((btn) => {
    if (!isVisible(btn)) return false;
    if (btn.closest('#mobile-pages, #mobile-fab-layer')) return false;
    return true;
  });
  if (!btns.length) return null;

  let best = null;
  let bestZ = -1;
  for (const btn of btns) {
    const z = getEffectiveZIndex(btn);
    if (z >= bestZ) {
      bestZ = z;
      best = btn;
    }
  }
  if (!best) return null;
  const container = best.closest(
    '#canvas-fav-page, .mobile-subpage, #fm-group-create-overlay, .ds-overlay, .mfs-overlay, section',
  ) || best.parentElement;
  return {
    el: container instanceof HTMLElement ? container : null,
    z: bestZ,
    onBack: () => {
      best.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
    },
  };
}

function resolveTopBackTarget() {
  const topOverlay = topBackHandler();
  const standalone = findHighestStandaloneBack();

  if (topOverlay) {
    const overlayVisible = !topOverlay.root || isVisible(topOverlay.root);
    if (overlayVisible) {
      const overlayZ = topOverlay.root ? getEffectiveZIndex(topOverlay.root) : 0;
      if (standalone && standalone.z > overlayZ && (!topOverlay.root || !topOverlay.root.contains(standalone.el))) {
        return { kind: 'standalone', el: standalone.el, onBack: standalone.onBack };
      }
      return {
        kind: 'overlay',
        el: topOverlay.root || null,
        onBack: (reason) => runTopBack(reason),
      };
    }
  }

  if (standalone) {
    return { kind: 'standalone', el: standalone.el, onBack: standalone.onBack };
  }

  if (navProvider && typeof navProvider.getTopTarget === 'function') {
    const navTarget = navProvider.getTopTarget();
    if (navTarget) {
      return {
        kind: 'page',
        el: navTarget.el || null,
        onBack: navTarget.onBack,
        pageId: navTarget.pageId,
      };
    }
  }

  return null;
}

function ensurePill() {
  if (pillEl && pillEl.isConnected) return pillEl;
  pillEl = document.createElement('div');
  pillEl.id = 'mobile-edge-swipe-pill';
  pillEl.className = 'mobile-edge-swipe-pill';
  pillEl.setAttribute('aria-hidden', 'true');
  pillEl.innerHTML = '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><polyline points="15 18 9 12 15 6"></polyline></svg>';
  document.body.appendChild(pillEl);
  return pillEl;
}

function updatePill(dx, y, ready) {
  const pill = ensurePill();
  const progress = Math.max(0, Math.min(1, dx / COMMIT_DX_PX));
  const tx = Math.round(progress * 26 - 32);
  const clampedY = Math.max(96, Math.min(window.innerHeight - 96, y));
  pill.style.top = `${clampedY}px`;
  pill.style.opacity = String(Math.min(1, 0.25 + progress * 0.75));
  pill.style.transform = `translate3d(${tx}px, -50%, 0) scale(${0.86 + progress * 0.14})`;
  pill.classList.toggle('visible', true);
  pill.classList.toggle('ready', ready);
}

function hidePill() {
  if (!pillEl) return;
  pillEl.classList.remove('visible', 'ready');
  pillEl.style.opacity = '0';
  pillEl.style.transform = 'translate3d(-40px, -50%, 0) scale(0.86)';
}

function damp(dx, w) {
  const cap = w * 0.4;
  return dx <= cap ? dx : cap + (dx - cap) * 0.35;
}

function clearTargetTransform(el) {
  if (!el) return;
  el.style.transition = '';
  el.style.transform = '';
  delete el.dataset.edgeSwipeSpring;
}

function springBackTarget(el) {
  if (!el || !el.isConnected || reduceMotion()) {
    clearTargetTransform(el);
    return;
  }
  el.dataset.edgeSwipeSpring = '1';
  el.style.transition = `transform ${SPRING_MS}ms ${SPRING_EASE}`;
  el.style.transform = 'translate3d(0, 0, 0)';
  setTimeout(() => {
    if (el.dataset.edgeSwipeSpring !== '1') return;
    delete el.dataset.edgeSwipeSpring;
    el.style.transition = '';
    el.style.transform = '';
  }, SPRING_MS + 20);
}

function disarm() {
  if (g) {
    if (g.claimed) {
      document.body.classList.remove('mobile-edge-swiping');
      hidePill();
      springBackTarget(g.targetEl);
    }
    g = null;
  }
}

function onPointerDown(e) {
  if (g) {
    if (!g.claimed && e.pointerId !== g.id) g = null;
    return;
  }
  if (e.isPrimary === false) return;
  if (!isMobileMode()) return;
  if (e.pointerType === 'mouse' && e.button !== 0) return;
  if (e.clientX > EDGE_HOTSPOT_PX) return;

  const target = e.target instanceof Element ? e.target : null;
  if (target && target.closest(FORM_OR_BACK_SEL)) return;
  if (target && target.closest('.conv-swipe-item.is-open')) return;
  if (isInHorizontalScrollWithOffset(target)) return;
  if (isLightboxZoomedDrag(target)) return;

  const resolved = resolveTopBackTarget();
  if (!resolved) return;

  g = {
    id: e.pointerId,
    x0: e.clientX,
    y0: e.clientY,
    t0: Date.now(),
    claimed: false,
    target,
    targetEl: resolved.el,
    onBack: resolved.onBack,
    kind: resolved.kind,
    pageId: resolved.pageId || null,
  };
}

function evaluateEdgeClaim(dx, dy) {
  if (dx < -8) return 'y';
  const ay = Math.abs(dy);
  if (dx >= LOCK_DX_PX && dx >= ay * LOCK_RATIO) return 'x';
  if (ay >= LOCK_VERTICAL_PX && Math.max(0, dx) < ay * LOCK_RATIO) return 'y';
  return null;
}

function claimEdgeSwipe(pointerId, pointerType) {
  if (!g || g.claimed) return;
  g.claimed = true;
  document.body.classList.add('mobile-edge-swiping');
  if (g.targetEl) delete g.targetEl.dataset.edgeSwipeSpring;
  if (g.target && g.target.isConnected) {
    dispatchingSyntheticCancel = true;
    try {
      g.target.dispatchEvent(new PointerEvent('pointercancel', {
        pointerId,
        pointerType: pointerType || 'touch',
        bubbles: true,
        cancelable: false,
      }));
    } catch { /* ignore */ } finally {
      dispatchingSyntheticCancel = false;
    }
  }
}

function onPointerMove(e) {
  if (!g || e.pointerId !== g.id) return;
  if (e.isPrimary === false) {
    if (!g.claimed) g = null;
    return;
  }
  const dx = e.clientX - g.x0;
  const dy = e.clientY - g.y0;

  if (!g.claimed) {
    const decision = evaluateEdgeClaim(dx, dy);
    if (decision === 'y') {
      g = null;
      return;
    }
    if (decision === 'x') {
      claimEdgeSwipe(e.pointerId, e.pointerType);
    } else {
      return;
    }
  }

  const dt = Math.max(1, Date.now() - g.t0);
  const ready = dx >= COMMIT_DX_PX || (dx >= FLICK_MIN_DX_PX && dx / dt >= FLICK_MIN_VELOCITY && dt < FLICK_MAX_DT_MS);
  updatePill(dx, e.clientY, ready);

  if (!reduceMotion() && g.targetEl && g.targetEl.isConnected) {
    const w = g.targetEl.getBoundingClientRect().width || window.innerWidth;
    g.targetEl.style.transition = 'none';
    g.targetEl.style.transform = `translate3d(${Math.max(0, damp(dx, w))}px, 0, 0)`;
  }
}

function settle(e) {
  if (dispatchingSyntheticCancel && e.type === 'pointercancel') return;
  if (!g || e.pointerId !== g.id) return;
  const st = g;
  g = null;
  document.body.classList.remove('mobile-edge-swiping');
  hidePill();

  if (!st.claimed) return;

  const dx = e.clientX - st.x0;
  const dy = e.clientY - st.y0;
  const dt = Math.max(1, Date.now() - st.t0);
  const velocity = dx / dt;
  const commit = e.type !== 'pointercancel'
    && dx >= Math.abs(dy) * LOCK_RATIO
    && (dx >= COMMIT_DX_PX || (dx >= FLICK_MIN_DX_PX && velocity >= FLICK_MIN_VELOCITY && dt < FLICK_MAX_DT_MS));

  if (commit) {
    clearTargetTransform(st.targetEl);
    try { st.onBack('swipe'); } catch { /* ignore */ }
  } else {
    springBackTarget(st.targetEl);
  }
}

function onTouchMove(e) {
  if (!g) return;
  if (e.touches && e.touches.length > 1) {
    disarm();
    return;
  }
  const t = e.changedTouches && e.changedTouches[0];
  if (!t) return;
  const dx = t.clientX - g.x0;
  const dy = t.clientY - g.y0;
  if (!g.claimed) {
    // Left-edge rightward intent: prevent native browser back-swipe even before LOCK_DX_PX
    // so iOS Safari / Android Chrome cannot hijack the pointer stream mid-lock.
    if (dx > 4 && dx > Math.abs(dy) * 1.1 && e.cancelable) {
      e.preventDefault();
    }
    const decision = evaluateEdgeClaim(dx, dy);
    if (decision === 'y') {
      g = null;
      return;
    }
    if (decision === 'x') {
      claimEdgeSwipe(g.id, 'touch');
    } else {
      return;
    }
  }
  if (g.claimed && e.cancelable) e.preventDefault();
}

function hasSentinelState() {
  try {
    return !!(window.history?.state && window.history.state[SENTINEL_KEY] === true);
  } catch {
    return false;
  }
}

export function hasActiveMobileBackTarget() {
  return isMobileMode() && !!resolveTopBackTarget();
}

export function syncHistorySentinel() {
  if (!installed || typeof window.history?.pushState !== 'function') return;
  if (!isMobileMode()) return;
  const canBack = !!resolveTopBackTarget();
  const hasSentinel = hasSentinelState();
  if (canBack && !hasSentinel) {
    const base = (window.history.state && typeof window.history.state === 'object') ? window.history.state : {};
    try {
      window.history.pushState({ ...base, [SENTINEL_KEY]: true }, '', window.location.href);
    } catch { /* ignore */ }
  } else if (!canBack && hasSentinel) {
    suppressSentinelPopCount += 1;
    try {
      window.history.back();
    } catch {
      suppressSentinelPopCount = Math.max(0, suppressSentinelPopCount - 1);
    }
  }
}

function onPopState() {
  if (suppressSentinelPopCount > 0) {
    suppressSentinelPopCount -= 1;
    return;
  }
  if (!installed || !isMobileMode()) return;
  const resolved = resolveTopBackTarget();
  if (!resolved) return;
  try {
    resolved.onBack('popstate');
  } catch { /* ignore */ }
  queueMicrotask(() => syncHistorySentinel());
}

export function setMobileNavBackProvider(provider) {
  navProvider = provider || null;
  syncHistorySentinel();
}

export function isMobileEdgeSwipeActive() {
  return !!(g && g.claimed);
}

export function installMobileEdgeSwipeBack() {
  if (installed) return;
  installed = true;
  document.addEventListener('pointerdown', onPointerDown, true);
  document.addEventListener('pointermove', onPointerMove, true);
  document.addEventListener('pointerup', settle, true);
  document.addEventListener('pointercancel', settle, true);
  document.addEventListener('touchmove', onTouchMove, { passive: false, capture: true });
  document.addEventListener('nf:mobile-nav', syncHistorySentinel);
  document.addEventListener('nf:back-stack-change', syncHistorySentinel);
  window.addEventListener('popstate', onPopState);
  syncHistorySentinel();
}

export function uninstallMobileEdgeSwipeBack() {
  if (!installed) return;
  installed = false;
  document.removeEventListener('pointerdown', onPointerDown, true);
  document.removeEventListener('pointermove', onPointerMove, true);
  document.removeEventListener('pointerup', settle, true);
  document.removeEventListener('pointercancel', settle, true);
  document.removeEventListener('touchmove', onTouchMove, { capture: true });
  document.removeEventListener('nf:mobile-nav', syncHistorySentinel);
  document.removeEventListener('nf:back-stack-change', syncHistorySentinel);
  window.removeEventListener('popstate', onPopState);
  suppressSentinelPopCount = 0;
  if (hasSentinelState() && typeof window.history?.replaceState === 'function') {
    const clean = { ...window.history.state };
    delete clean[SENTINEL_KEY];
    try { window.history.replaceState(clean, '', window.location.href); } catch { /* ignore */ }
  }
  disarm();
  if (pillEl) {
    pillEl.remove();
    pillEl = null;
  }
}
