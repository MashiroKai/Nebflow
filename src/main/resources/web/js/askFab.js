// Shared Canvas Ask entry; positioning and interaction belong to the caller.
import { h } from './dom.js';
import { svgNode } from './askDialog.js';

// Geometry shared by selection and rules Ask anchors; coordinates are viewport-relative.
export function placeAskAnchor({ reference, container, width, height, gap, horizontalBounds, verticalInset = 4, avoid = [] }) {
  const side = reference.left + reference.width / 2 >= container.left + container.width / 2 ? 'right' : 'left';
  const bounds = horizontalBounds || container;
  const clamp = (v, lo, hi) => Math.min(Math.max(v, lo), hi);
  const left = clamp(side === 'right' ? reference.left - gap - width : reference.right + gap, bounds.left, bounds.right - width);
  const lo = container.top + verticalInset, hi = container.bottom - height - verticalInset;
  const desired = clamp((reference.top + reference.bottom - height) / 2, lo, hi);
  const intersects = (y, r) => left < r.right && left + width > r.left && y < r.bottom && y + height > r.top;
  const candidates = [desired, ...avoid.flatMap(r => [r.top - height, r.bottom])].filter(y => y >= lo && y <= hi && avoid.every(r => !intersects(y, r)));
  const top = candidates.length ? candidates.reduce((a, b) => Math.abs(b - desired) < Math.abs(a - desired) ? b : a) : desired;
  return { left, top, side, avoided: candidates.length > 0 };
}

/**
 * 共享 Ask 入口按钮（Canvas 与规则面板同一构建函数）。
 * 四个字段全部可选：调用方按需给 onClick；不给时按钮不绑点击（等价于现状）。
 * @param {{ title?: string, label?: string, onClick?: (event: MouseEvent) => void, className?: string }} [options]
 */
export function createAskFab({ title, label, onClick, className } = {}) {
  const stroke = { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round' };
  const button = h('button', { type: 'button', class: `canvas-button ask-fab-base ${className}`, title, 'aria-label': label }, [
    svgNode('svg', { class: 'ask-fab-ic-chat', viewBox: '0 0 24 24', 'stroke-width': '2', ...stroke },
      [svgNode('path', { d: 'M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z' })]),
    svgNode('svg', { class: 'ask-fab-ic-close', viewBox: '0 0 24 24', 'stroke-width': '2.2', ...stroke },
      [svgNode('path', { d: 'm18 15-6-6-6 6' })]),
    h('span', { class: 'ask-sess-dot', 'aria-hidden': 'true' }),
  ]);
  if (onClick) button.addEventListener('click', onClick);
  return button;
}
