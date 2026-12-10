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

/**
 * 为标准横向分段切换条（.ui-seg-bar）绑定键盘方向键导航（ArrowLeft / ArrowRight / Home / End）。
 * @param {HTMLElement} bar
 * @param {{
 *   itemSelector?: string,
 *   onSelect?: (btn: HTMLButtonElement, index: number) => void,
 * }} [opts]
 */
export function bindUiSegmentedBar(bar, opts = {}) {
  if (!bar || bar.dataset.uiSegBound === '1') return;
  bar.dataset.uiSegBound = '1';
  const itemSel = opts.itemSelector || '.ui-seg-tab, [role="tab"], [role="radio"]';
  const getTabs = () => Array.from(bar.querySelectorAll(itemSel))
    .filter((el) => el instanceof HTMLButtonElement && !el.disabled && el.getAttribute('aria-disabled') !== 'true' && !el.hidden);

  bar.addEventListener('keydown', (e) => {
    if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(e.key)) return;
    const tabs = getTabs();
    if (!tabs.length) return;
    const curIdx = tabs.indexOf(/** @type {HTMLButtonElement} */ (document.activeElement));
    if (curIdx < 0 && e.key !== 'Home' && e.key !== 'End') return;
    e.preventDefault();
    let nextIdx = 0;
    if (e.key === 'ArrowRight') nextIdx = (curIdx + 1) % tabs.length;
    else if (e.key === 'ArrowLeft') nextIdx = (curIdx - 1 + tabs.length) % tabs.length;
    else if (e.key === 'Home') nextIdx = 0;
    else if (e.key === 'End') nextIdx = tabs.length - 1;
    const nextBtn = tabs[nextIdx];
    if (nextBtn) {
      nextBtn.focus();
      if (typeof opts.onSelect === 'function') opts.onSelect(nextBtn, nextIdx);
      else nextBtn.click();
    }
  });
}

/**
 * 同步分段切换条内各选项的选中状态（aria-selected / aria-checked / is-selected / tabindex）。
 * @param {HTMLElement} bar
 * @param {string} activeValue
 * @param {{
 *   valueAttr?: string,
 *   role?: 'tablist'|'radiogroup',
 *   activeClass?: string,
 * }} [opts]
 */
export function setUiSegmentedValue(bar, activeValue, opts = {}) {
  if (!bar) return;
  const attr = opts.valueAttr || 'value';
  const role = opts.role || (bar.getAttribute('role') === 'radiogroup' ? 'radiogroup' : 'tablist');
  const stateAttr = role === 'radiogroup' ? 'aria-checked' : 'aria-selected';
  const activeClass = opts.activeClass || '';
  bar.querySelectorAll('.ui-seg-tab, [role="tab"], [role="radio"]').forEach((el) => {
    if (!(el instanceof HTMLElement)) return;
    const val = el.dataset[attr] ?? el.getAttribute(`data-${attr}`) ?? '';
    const on = val === activeValue;
    el.setAttribute(stateAttr, on ? 'true' : 'false');
    el.setAttribute('tabindex', on ? '0' : '-1');
    el.classList.toggle('is-selected', on);
    if (activeClass) el.classList.toggle(activeClass, on);
  });
}

/**
 * 构建标准横向分段切换条（Segmented Switch Bar · 单源基准 = 设置页 LLM Provider 切换条）。
 * 支持 tablist/tab (aria-selected) 与 radiogroup/radio (aria-checked) 两种 ARIA 语义，
 * 内置 ArrowLeft/ArrowRight/Home/End 键盘导航与零溢出胶囊布局。
 * @param {{
 *   id?: string,
 *   items: Array<{
 *     value: string,
 *     label: string,
 *     id?: string,
 *     title?: string,
 *     disabled?: boolean,
 *     dataset?: Record<string, string>,
 *   }>,
 *   value?: string,
 *   role?: 'tablist'|'radiogroup',
 *   ariaLabel?: string,
 *   inline?: boolean,
 *   compact?: boolean,
 *   className?: string,
 *   tabClassName?: string,
 *   activeClass?: string,
 *   valueAttr?: string,
 *   onChange?: (value: string, item: any, btn: HTMLButtonElement) => void,
 * }} opts
 * @returns {HTMLDivElement}
 */
export function createUiSegmentedBar(opts) {
  const role = opts.role === 'radiogroup' ? 'radiogroup' : 'tablist';
  const itemRole = role === 'radiogroup' ? 'radio' : 'tab';
  const stateAttr = role === 'radiogroup' ? 'aria-checked' : 'aria-selected';
  const valueAttr = opts.valueAttr || 'value';
  const activeClass = opts.activeClass || '';

  const bar = document.createElement('div');
  bar.className = [
    'ui-seg-bar',
    opts.inline ? 'ui-seg-bar--inline' : '',
    opts.compact ? 'ui-seg-bar--compact' : '',
    opts.className || '',
  ].filter(Boolean).join(' ');
  if (opts.id) bar.id = opts.id;
  bar.setAttribute('role', role);
  if (opts.ariaLabel) bar.setAttribute('aria-label', opts.ariaLabel);

  const items = Array.isArray(opts.items) ? opts.items : [];
  const initialValue = opts.value ?? (items[0]?.value ?? '');

  for (const item of items) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = ['ui-seg-tab', opts.tabClassName || ''].filter(Boolean).join(' ');
    if (item.id) btn.id = item.id;
    btn.setAttribute('role', itemRole);
    const isOn = item.value === initialValue;
    btn.setAttribute(stateAttr, isOn ? 'true' : 'false');
    btn.setAttribute('tabindex', isOn ? '0' : '-1');
    if (isOn) {
      btn.classList.add('is-selected');
      if (activeClass) btn.classList.add(activeClass);
    }
    btn.dataset[valueAttr] = item.value;
    if (item.dataset) {
      for (const [k, v] of Object.entries(item.dataset)) {
        btn.dataset[k] = v;
      }
    }
    btn.textContent = item.label;
    if (item.title) btn.title = item.title;
    if (item.disabled) btn.disabled = true;

    btn.addEventListener('click', () => {
      if (btn.disabled || btn.getAttribute('aria-disabled') === 'true') return;
      if (btn.getAttribute(stateAttr) === 'true') return;
      setUiSegmentedValue(bar, item.value, { valueAttr, role, activeClass });
      if (typeof opts.onChange === 'function') opts.onChange(item.value, item, btn);
    });
    bar.appendChild(btn);
  }

  bindUiSegmentedBar(bar);
  return bar;
}
