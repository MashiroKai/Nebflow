// Shared Canvas Ask entry; positioning and interaction belong to the caller.
import { h } from './dom.js';
import { svgNode } from './askDialog.js';

export function createAskFab({ title, label, onClick, className = '' } = {}) {
  const stroke = { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round' };
  const button = h('button', { type: 'button', class: `canvas-button ask-fab${className ? ' ' + className : ''}`, title, 'aria-label': label }, [
    svgNode('svg', { class: 'ask-fab-ic-chat', viewBox: '0 0 24 24', 'stroke-width': '2', ...stroke },
      [svgNode('path', { d: 'M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z' })]),
    svgNode('svg', { class: 'ask-fab-ic-close', viewBox: '0 0 24 24', 'stroke-width': '2.2', ...stroke },
      [svgNode('path', { d: 'm18 15-6-6-6 6' })]),
    h('span', { class: 'ask-sess-dot', 'aria-hidden': 'true' }),
  ]);
  if (onClick) button.addEventListener('click', onClick);
  return button;
}
