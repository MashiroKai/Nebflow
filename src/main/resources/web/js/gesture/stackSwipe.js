// stackSwipe.js — 叠卡（Pop 媒体叠卡 & AskUser 选项叠卡）共用手势模块
// 统一承接：桌面端鼠标按住横向拖动、触屏单指横滑、一次性方向锁定（不抢纵向滚动）、
// 防原生图片拖拽与拖动中文字选择、松手回弹/到位（含 prefers-reduced-motion）、
// 触控板双指横滑（wheel）以及聚焦键盘方向键切换。

import { resolveHorizontalPriorityAxis } from './axisLock.js';

const DRAG_SWITCH_THRESHOLD_PX = 38;
const CLICK_SUPPRESS_THRESHOLD_PX = 8;
const SNAPBACK_DURATION_MS = 180;
const SNAPBACK_EASING = 'cubic-bezier(0.22, 1, 0.36, 1)';
const WHEEL_SWIPE_STEP_PX = 56;
const WHEEL_SWIPE_QUIET_MS = 160;

function prefersReducedMotion() {
  return typeof window !== 'undefined'
    && typeof window.matchMedia === 'function'
    && window.matchMedia('(prefers-reduced-motion: reduce)').matches;
}

/**
 * 为叠卡视图绑定统一交互手势。
 * @param {object} opts
 * @param {HTMLElement} opts.view - `.pop-stack-view` 容器
 * @param {() => HTMLElement | undefined} opts.getFrontLayer - 获取当前前景卡层
 * @param {() => number} opts.getFrontIndex - 获取当前前景卡索引
 * @param {() => number} opts.getLayerCount - 获取总卡片数
 * @param {() => boolean} opts.isSwitching - 是否正在播放切卡动画
 * @param {() => boolean} opts.isMotionEnabled - 宿主窗口是否允许动效
 * @param {() => boolean} [opts.isDisabled] - 是否禁用滑动（保留只读/禁滑钩子）
 * @param {(step: number) => void} opts.switchFront - 切换前景卡（+1 / -1 / delta）
 * @param {() => void} opts.onOpenCurrent - 打开当前前景卡
 * @param {{ suppressClick: boolean }} opts.state - 共享点击抑制状态
 */
export function attachStackSwipe({
  view,
  getFrontLayer,
  getFrontIndex,
  getLayerCount,
  isSwitching,
  isMotionEnabled,
  isDisabled = () => false,
  switchFront,
  onOpenCurrent,
  state,
}) {
  if (!view) return () => {};

  let sx = null;
  let sy = null;
  let dx = 0;
  let dy = 0;
  /** @type {null | 'x' | 'y'} */
  let axis = null;
  let pointerId = null;
  let captured = false;
  let suppressTimer = 0;

  let swipeAcc = 0;
  let swipeArmed = true;
  let swipeQuietTimer = 0;

  const lockStackAxis = (curDx, curDy, pid) => {
    if (axis !== null) return axis;
    const resolved = resolveHorizontalPriorityAxis(curDx, curDy);
    if (!resolved) return null;
    axis = resolved;
    if (axis === 'x') {
      view.classList.add('dragging');
      document.body.classList.add('nf-stack-dragging');
      const frontLayer = getFrontLayer();
      if (frontLayer && !isSwitching()) frontLayer.style.willChange = 'transform';
      if (pid !== null && pid !== undefined && !captured) {
        captured = true;
        try { view.setPointerCapture(pid); } catch { /* detached */ }
      }
    }
    return axis;
  };

  const armSuppressClick = () => {
    state.suppressClick = true;
    if (suppressTimer) clearTimeout(suppressTimer);
    suppressTimer = setTimeout(() => {
      suppressTimer = 0;
      state.suppressClick = false;
    }, 60);
  };

  const clearDragChrome = () => {
    view.classList.remove('dragging');
    document.body.classList.remove('nf-stack-dragging');
  };

  const snapBack = (layer) => {
    if (!layer) return;
    const from = layer.style.transform;
    layer.style.transform = '';
    layer.style.willChange = '';
    if (!from || prefersReducedMotion() || !isMotionEnabled()) return;
    if (typeof layer.animate === 'function') {
      layer.animate(
        [{ transform: from }, { transform: 'translate3d(0,0,0) rotate(0deg) scale(1)' }],
        { duration: SNAPBACK_DURATION_MS, easing: SNAPBACK_EASING }
      );
    }
  };

  const onDragStart = (e) => {
    e.preventDefault();
  };

  const onPointerDown = (e) => {
    if (isDisabled()) return;
    const control = e.target instanceof Element ? e.target.closest('button') : null;
    if (control && view.contains(control)) return;
    // 手机层左右边缘保留给系统/面板返回手势
    if (document.body.classList.contains('mobile-layer')
        && (e.clientX <= 20 || e.clientX >= window.innerWidth - 20)) return;
    if (!e.isPrimary || (e.pointerType === 'mouse' && e.button !== 0)) return;
    sx = e.clientX;
    sy = e.clientY;
    dx = 0;
    dy = 0;
    axis = null;
    pointerId = e.pointerId;
    captured = false;
  };

  const onTouchMove = (e) => {
    if (sx === null) return;
    if (e.touches && e.touches.length > 1) return;
    if (axis === 'y') return;
    const t = e.changedTouches && e.changedTouches[0];
    if (!t) return;
    if (axis === null) {
      const resolved = lockStackAxis(t.clientX - sx, t.clientY - sy, null);
      if (resolved !== 'x') return;
    }
    if (axis === 'x' && e.cancelable) e.preventDefault();
  };

  const onPointerMove = (e) => {
    if (sx === null || e.pointerId !== pointerId) return;
    dx = e.clientX - sx;
    dy = e.clientY - sy;

    if (axis === null) {
      const resolved = lockStackAxis(dx, dy, e.pointerId);
      if (!resolved || resolved === 'y') return;
    }

    if (axis !== 'x') return;
    if (!captured) {
      captured = true;
      try { view.setPointerCapture(e.pointerId); } catch { /* detached */ }
    }
    const frontLayer = getFrontLayer();
    if (frontLayer && !isSwitching()) {
      frontLayer.style.transform = `translate3d(${dx * 0.65}px,0,0) rotate(${dx * 0.04}deg) scale(.98)`;
    }
  };

  const onPointerFinish = (e) => {
    if (sx === null || (pointerId !== null && e.pointerId !== pointerId)) return;
    const lockedAxis = axis;
    const finalDx = dx;
    const finalDist = Math.hypot(dx, dy);

    clearDragChrome();
    if (lockedAxis === 'x' && captured) {
      try {
        if (view.hasPointerCapture && view.hasPointerCapture(e.pointerId)) {
          view.releasePointerCapture(e.pointerId);
        }
      } catch { /* detached */ }
    }
    captured = false;

    const step = lockedAxis === 'x'
      && e.type !== 'pointercancel'
      && Math.abs(finalDx) > DRAG_SWITCH_THRESHOLD_PX
      ? (finalDx < 0 ? 1 : -1)
      : 0;

    if (step) {
      switchFront(step);
    } else if (!isSwitching() && lockedAxis === 'x') {
      snapBack(getFrontLayer());
    }

    if (!step && (lockedAxis === 'x' || finalDist > CLICK_SUPPRESS_THRESHOLD_PX)) {
      armSuppressClick();
    }

    sx = null;
    sy = null;
    dx = 0;
    dy = 0;
    axis = null;
    pointerId = null;
  };

  const swipeRearm = () => {
    swipeQuietTimer = 0;
    swipeArmed = true;
    swipeAcc = 0;
  };

  const onWheel = (e) => {
    if (isDisabled() || sx !== null) return;
    const k = e.deltaMode === 1 ? 40 : e.deltaMode === 2 ? 100 : 1;
    const wx = e.deltaX * k;
    const wy = e.deltaY * k;
    const d = Math.abs(wx) >= Math.abs(wy) ? wx : (e.shiftKey ? wy : 0);
    if (!d) { swipeAcc = 0; return; }
    e.preventDefault();
    if (swipeQuietTimer) { clearTimeout(swipeQuietTimer); swipeQuietTimer = 0; }
    if (!swipeArmed) {
      swipeQuietTimer = setTimeout(swipeRearm, WHEEL_SWIPE_QUIET_MS);
      return;
    }
    swipeAcc += d;
    if (Math.abs(swipeAcc) >= WHEEL_SWIPE_STEP_PX) {
      switchFront(swipeAcc > 0 ? 1 : -1);
      swipeArmed = false;
    }
    swipeQuietTimer = setTimeout(swipeRearm, WHEEL_SWIPE_QUIET_MS);
  };

  const onKeyDown = (e) => {
    if (e.target !== view) return;
    if (e.key === 'Enter' || e.key === ' ' || e.key === 'Spacebar') {
      e.preventDefault();
      e.stopPropagation();
      if (!state.suppressClick) onOpenCurrent();
      return;
    }
    if (isDisabled()) return;
    const n = getLayerCount();
    const front = getFrontIndex();
    if (e.key === 'ArrowRight' || e.key === 'ArrowDown') switchFront(1);
    else if (e.key === 'ArrowLeft' || e.key === 'ArrowUp') switchFront(-1);
    else if (e.key === 'Home') switchFront(-front);
    else if (e.key === 'End') switchFront(n - 1 - front);
    else return;
    e.preventDefault();
    e.stopPropagation();
  };

  view.tabIndex = 0;
  view.addEventListener('dragstart', onDragStart);
  view.addEventListener('pointerdown', onPointerDown);
  view.addEventListener('touchmove', onTouchMove, { passive: false });
  view.addEventListener('pointermove', onPointerMove);
  view.addEventListener('pointerup', onPointerFinish);
  view.addEventListener('pointercancel', onPointerFinish);
  view.addEventListener('wheel', onWheel, { passive: false });
  view.addEventListener('keydown', onKeyDown);

  return () => {
    clearDragChrome();
    if (suppressTimer) { clearTimeout(suppressTimer); suppressTimer = 0; }
    if (swipeQuietTimer) { clearTimeout(swipeQuietTimer); swipeQuietTimer = 0; }
    view.removeEventListener('dragstart', onDragStart);
    view.removeEventListener('pointerdown', onPointerDown);
    view.removeEventListener('touchmove', onTouchMove);
    view.removeEventListener('pointermove', onPointerMove);
    view.removeEventListener('pointerup', onPointerFinish);
    view.removeEventListener('pointercancel', onPointerFinish);
    view.removeEventListener('wheel', onWheel);
    view.removeEventListener('keydown', onKeyDown);
  };
}
