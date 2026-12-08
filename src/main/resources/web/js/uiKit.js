// uiKit.js — 桌面端与手机端统一面板 / 按钮 / 胶囊组 / 下拉选框组件库
// 零重型框架依赖，供全站面板、弹窗、抽屉与手机端 Sheet 直接复用。
import { createStandSelect, placeStandPopover, trackPopoverPosition } from './components/standSelect.js';
import { createIconsIn } from './utils.js';

export {
  createStandSelect as createUiSelect,
  placeStandPopover as placeUiPopover,
  trackPopoverPosition as trackUiPopover,
};

/**
 * 构建统一规范按钮（支持 primary / secondary / glass / danger / icon / pill）。
 * @param {{
 *   label?: string,
 *   variant?: 'primary'|'secondary'|'glass'|'danger'|'icon'|'pill',
 *   icon?: string,
 *   iconOnly?: boolean,
 *   ariaLabel?: string,
 *   title?: string,
 *   className?: string,
 *   disabled?: boolean,
 *   pressed?: boolean,
 *   onClick?: (e: MouseEvent, btn: HTMLButtonElement) => void,
 * }} [opts]
 * @returns {HTMLButtonElement}
 */
export function createUiButton(opts = {}) {
  const variant = opts.variant || 'secondary';
  const iconOnly = !!(opts.iconOnly || variant === 'pill' || variant === 'glass' || variant === 'icon');
  if (iconOnly && !opts.icon) {
    throw new Error(`[uiKit] Floating/pill/icon button (${variant}) must specify an icon (icon-only, no text)`);
  }

  const btn = document.createElement('button');
  btn.type = 'button';

  const classes = [];
  if (variant === 'pill') {
    classes.push('ui-pill-btn', 'is-icon-only');
  } else {
    classes.push('ui-btn', `ui-btn-${variant}`);
    if (variant === 'glass') classes.push('nf-glass');
    if (iconOnly) classes.push('is-icon-only');
  }
  if (opts.className) classes.push(opts.className);
  btn.className = classes.join(' ');

  if (opts.icon) {
    const ic = document.createElement('i');
    ic.setAttribute('data-lucide', opts.icon);
    ic.setAttribute('aria-hidden', 'true');
    btn.appendChild(ic);
  }
  if (!iconOnly && opts.label) {
    const span = document.createElement('span');
    span.className = 'ui-btn-label';
    span.textContent = opts.label;
    btn.appendChild(span);
  }
  const tip = opts.title || opts.ariaLabel || opts.label || '';
  if (opts.ariaLabel || opts.label) btn.setAttribute('aria-label', opts.ariaLabel || opts.label);
  if (tip) btn.title = tip;
  if (opts.disabled) btn.disabled = true;
  if (typeof opts.pressed === 'boolean') btn.setAttribute('aria-pressed', opts.pressed ? 'true' : 'false');
  if (typeof opts.onClick === 'function') {
    btn.addEventListener('click', (e) => opts.onClick(e, btn));
  }
  if (opts.icon) createIconsIn(btn);
  return btn;
}

/**
 * 构建统一毛玻璃长胶囊容器（Pill Group）：
 * 同一行 2 个及以上连续悬浮/顶栏图标按钮必须包裹于此容器内，强制纯图标（无可见文字），
 * 子按钮不得各自渲染独立边框。
 * @param {Array<HTMLButtonElement | Parameters<typeof createUiButton>[0]>} items
 * @param {{ className?: string, ariaLabel?: string }} [opts]
 * @returns {HTMLDivElement}
 */
export function createUiPillGroup(items = [], opts = {}) {
  const group = document.createElement('div');
  group.className = ['ui-pill-group', 'nf-glass', opts.className || ''].filter(Boolean).join(' ');
  group.setAttribute('role', 'group');
  if (opts.ariaLabel) group.setAttribute('aria-label', opts.ariaLabel);

  for (const item of items) {
    if (!item) continue;
    if (item instanceof HTMLButtonElement) {
      if (item.textContent && item.textContent.trim() !== '') {
        throw new Error(`[uiKit] createUiPillGroup: floating pill buttons must be icon-only (found text "${item.textContent.trim()}")`);
      }
      if (!item.classList.contains('ui-btn-primary') && !item.classList.contains('ui-pill-btn')) {
        item.classList.add('ui-pill-btn');
      }
      item.classList.add('is-icon-only');
      group.appendChild(item);
    } else {
      if (!item.icon) {
        throw new Error('[uiKit] createUiPillGroup: every floating pill button must provide an icon');
      }
      const nextOpts = { ...item, iconOnly: true };
      if (!nextOpts.variant || nextOpts.variant === 'secondary' || nextOpts.variant === 'glass') {
        nextOpts.variant = 'pill';
      }
      group.appendChild(createUiButton(nextOpts));
    }
  }
  createIconsIn(group);
  return group;
}

/**
 * 构建桌面端窗口左上角统一关闭按钮（1:1 对齐 Canvas #canvas-head-close 圆形毛玻璃 ×）。
 * @param {{
 *   id?: string,
 *   ariaLabel?: string,
 *   title?: string,
 *   className?: string,
 *   disabled?: boolean,
 *   onClick?: (e: MouseEvent, btn: HTMLButtonElement) => void,
 * }} [opts]
 * @returns {HTMLButtonElement}
 */
export function createUiCloseButton(opts = {}) {
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = ['ui-close-btn', 'nf-glass', opts.className || ''].filter(Boolean).join(' ');
  if (opts.id) btn.id = opts.id;

  const ic = document.createElement('i');
  ic.setAttribute('data-lucide', 'x');
  ic.setAttribute('aria-hidden', 'true');
  btn.appendChild(ic);

  const label = opts.ariaLabel || opts.title || '关闭';
  btn.setAttribute('aria-label', label);
  btn.title = opts.title || label;
  if (opts.disabled) btn.disabled = true;
  if (typeof opts.onClick === 'function') {
    btn.addEventListener('click', (e) => opts.onClick(e, btn));
  }
  createIconsIn(btn);
  return btn;
}

/**
 * 构建桌面端与手机端统一结构面板（顶栏 + 可滚正文区 + 悬浮操作底栏）。
 * @param {{
 *   title?: string,
 *   ariaLabel?: string,
 *   isMobile?: boolean,
 *   className?: string,
 *   onClose?: () => void,
 *   actions?: Array<HTMLButtonElement | Parameters<typeof createUiButton>[0]>,
 *   bodyNodes?: Node[],
 * }} [opts]
 */
export function createUiPanel(opts = {}) {
  const isMobile = typeof opts.isMobile === 'boolean'
    ? opts.isMobile
    : document.body.classList.contains('mobile-layer');

  const panel = document.createElement('section');
  panel.className = [
    'ui-panel',
    isMobile ? 'ui-panel--sheet' : 'ui-panel--modal',
    opts.className || '',
  ].filter(Boolean).join(' ');
  panel.setAttribute('role', 'dialog');
  panel.setAttribute('aria-modal', 'true');
  if (opts.ariaLabel || opts.title) {
    panel.setAttribute('aria-label', opts.ariaLabel || opts.title);
  }

  const header = document.createElement('div');
  header.className = 'ui-panel-header';
  if (typeof opts.onClose === 'function' && !isMobile) {
    header.appendChild(createUiCloseButton({
      ariaLabel: '关闭',
      title: '关闭',
      onClick: opts.onClose,
    }));
  }
  const titleEl = document.createElement('h3');
  titleEl.className = 'ui-panel-title';
  titleEl.textContent = opts.title || '';
  header.appendChild(titleEl);

  const body = document.createElement('div');
  body.className = 'ui-panel-body';
  if (Array.isArray(opts.bodyNodes)) {
    for (const node of opts.bodyNodes) {
      if (node) body.appendChild(node);
    }
  }

  panel.append(header, body);

  let fabBar = null;
  if (Array.isArray(opts.actions) && opts.actions.length > 0) {
    fabBar = document.createElement('div');
    fabBar.className = 'ui-panel-fab-bar';
    if (opts.actions.length >= 2) {
      fabBar.appendChild(createUiPillGroup(opts.actions));
    } else {
      const first = opts.actions[0];
      fabBar.appendChild(first instanceof HTMLButtonElement ? first : createUiButton(first));
    }
    panel.appendChild(fabBar);
  }

  return { panel, header, titleEl, body, fabBar };
}
