// Shared create FAB: visual and accessibility contract is centralized here.
// 图标走 DOM 构建器（组件契约 R5：js 里禁裸 innerHTML 赋值 —— 改前这里用字符串
// 拼图标，被 component-contract 闸判红；本批按「写 DOM 走构建器」改成
// createElementNS，输出等价：同 viewBox / 同 path d / 同 aria-hidden·focusable
// 属性，零视觉变化）。
const SVG_NS = 'http://www.w3.org/2000/svg';

/** 唯一标准加号 SVG 图标源（全站所有 `+` FAB 共用；尺寸由 `.stand-fab svg` 单源控制）。 @returns {SVGElement} */
export function createPlusIcon() {
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('focusable', 'false');
  const path = document.createElementNS(SVG_NS, 'path');
  path.setAttribute('d', 'M12 5v14M5 12h14');
  svg.appendChild(path);
  return svg;
}

/** @param {{label:string, onClick:()=>void, className?:string}} options */
export function createFab({ label, onClick, className = '' }) {
  const button = document.createElement('button');
  button.type = 'button';
  button.className = `stand-fab g2-fab todo-create-fab ${className}`.trim();
  button.setAttribute('aria-label', label);
  button.title = label;
  button.appendChild(createPlusIcon());
  button.addEventListener('click', onClick);
  return button;
}
