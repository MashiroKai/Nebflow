// viewportFabs.js — 跨端视角悬浮按钮（Viewport FAB）与自动胶囊组合（Action Pill Group）单源挂载器
// 规则：
//   - 同视角角位内仅 1 枚可见按钮 -> 自动呈标准圆形悬浮按钮（.g2-fab.stand-fab--<corner>）
//   - 同视角角位内 >= 2 枚可见按钮 -> 自动合成为无缝组合胶囊（.stand-fab-group.is-pill.action-pill-group.stand-fab-group--<corner>），
//     胶囊内子按钮（.stand-fab-pill-btn）无独立圆形边框、背景与投影。
import { createIconsIn } from '../utils.js';

const VALID_CORNERS = ['tl', 'tr', 'bl', 'br'];
const BOTTOM_CORNERS = new Set(['bl', 'br']);
const MOBILE_MAX_BOTTOM_PER_CORNER = 3;

function isMobileViewport() {
  if (typeof document !== 'undefined' && document.body?.classList.contains('mobile-layer')) return true;
  if (typeof window !== 'undefined' && typeof window.matchMedia === 'function') {
    return window.matchMedia('(max-width: 768px)').matches;
  }
  return false;
}

/**
 * @typedef {{
 *   id?: string,
 *   icon?: string,
 *   text?: string,
 *   label?: string,
 *   title?: string,
 *   className?: string,
 *   pressed?: boolean,
 *   disabled?: boolean,
 *   hidden?: boolean,
 *   dataset?: Record<string, string>,
 *   onClick?: (e: MouseEvent, btn: HTMLButtonElement) => void,
 * }} ViewportFabItem
 */

/**
 * @param {ViewportFabItem} item
 * @param {'tl'|'tr'|'bl'|'br'} corner
 * @param {boolean} isPillMember
 * @returns {HTMLButtonElement}
 */
function buildFabButton(item, corner, isPillMember) {
  const btn = document.createElement('button');
  btn.type = 'button';
  if (item.id) btn.id = item.id;
  const baseClass = isPillMember ? 'stand-fab-pill-btn' : `g2-fab stand-fab--${corner}`;
  btn.className = `${baseClass}${item.className ? ` ${item.className}` : ''}`;
  const aria = item.label || item.title || item.text || '';
  if (aria) {
    btn.title = item.title || aria;
    btn.setAttribute('aria-label', aria);
  }
  if (item.pressed !== undefined) btn.setAttribute('aria-pressed', item.pressed ? 'true' : 'false');
  if (item.disabled) btn.disabled = true;
  if (item.hidden) btn.hidden = true;
  if (item.dataset) {
    for (const [k, v] of Object.entries(item.dataset)) {
      btn.dataset[k] = v;
    }
  }
  if (item.icon) {
    const ic = document.createElement('i');
    ic.setAttribute('data-lucide', item.icon);
    ic.setAttribute('aria-hidden', 'true');
    btn.appendChild(ic);
  } else if (item.text) {
    btn.textContent = item.text;
  }
  if (typeof item.onClick === 'function') {
    btn.addEventListener('click', (e) => item.onClick(e, btn));
  }
  return btn;
}

/**
 * 视角悬浮按钮挂载器（单源）：
 * - 同角 1 枚可见按钮 -> 标准圆形 `.g2-fab.stand-fab--<corner>`；
 * - 同角 2~3 枚可见按钮 -> 自动合并为无缝毛玻璃组合胶囊（`.stand-fab-group.is-pill.action-pill-group.stand-fab-group--<corner>`）。
 *
 * @param {HTMLElement} container
 * @param {Partial<Record<'tl'|'tr'|'bl'|'br', Array<ViewportFabItem>>>} corners
 * @param {{ maxPerCorner?: number, mobileMaxBottomPerCorner?: number, balanceBottom?: boolean }} [opts]
 */
export function mountCornerFabs(container, corners = {}, opts = {}) {
  const maxPerCorner = typeof opts.maxPerCorner === 'number' && opts.maxPerCorner > 0 ? opts.maxPerCorner : 3;
  const mobileMaxBottom = typeof opts.mobileMaxBottomPerCorner === 'number' && opts.mobileMaxBottomPerCorner > 0
    ? Math.min(MOBILE_MAX_BOTTOM_PER_CORNER, opts.mobileMaxBottomPerCorner)
    : MOBILE_MAX_BOTTOM_PER_CORNER;
  const balanceBottom = opts.balanceBottom === true;
  if (container && typeof getComputedStyle === 'function' && getComputedStyle(container).position === 'static') {
    container.style.position = 'relative';
  }

  /** @type {Record<string, Array<ViewportFabItem>>} */
  const cornerState = {};
  /** @type {Record<string, HTMLElement>} */
  const cornerNodes = {};

  const capFor = (corner) => (BOTTOM_CORNERS.has(corner) && isMobileViewport()
    ? Math.min(maxPerCorner, mobileMaxBottom)
    : maxPerCorner);

  const computeBalancedBottom = () => {
    const blAll = (Array.isArray(cornerState.bl) ? cornerState.bl : []).filter((i) => i && !i.hidden);
    const brAll = (Array.isArray(cornerState.br) ? cornerState.br : []).filter((i) => i && !i.hidden);
    const blCap = capFor('bl');
    const brCap = capFor('br');
    if (!balanceBottom) {
      return { bl: blAll.slice(0, blCap), br: brAll.slice(0, brCap) };
    }
    const bl = blAll.slice(0, blCap);
    const br = brAll.slice(0, brCap);
    const blExtra = blAll.slice(blCap);
    const brExtra = brAll.slice(brCap);
    while (blExtra.length && br.length < brCap) br.push(blExtra.shift());
    while (brExtra.length && bl.length < blCap) bl.push(brExtra.shift());
    if (bl.length >= 2 && br.length === 0 && brCap >= 1) br.push(bl.pop());
    else if (br.length >= 2 && bl.length === 0 && blCap >= 1) bl.push(br.pop());
    return { bl, br };
  };

  const renderCorner = (corner, overrideItems = null) => {
    if (cornerNodes[corner]) {
      cornerNodes[corner].remove();
      delete cornerNodes[corner];
    }
    const visibleItems = overrideItems
      ? overrideItems
      : (Array.isArray(cornerState[corner]) ? cornerState[corner].filter(Boolean) : [])
          .filter((item) => !item.hidden)
          .slice(0, capFor(corner));
    if (!visibleItems.length) return;

    if (visibleItems.length === 1) {
      const btn = buildFabButton(visibleItems[0], corner, false);
      container.appendChild(btn);
      cornerNodes[corner] = btn;
    } else {
      const group = document.createElement('div');
      group.className = `stand-fab-group is-pill action-pill-group stand-fab-group--${corner}`;
      group.setAttribute('role', 'group');
      for (const item of visibleItems) {
        group.appendChild(buildFabButton(item, corner, true));
      }
      container.appendChild(group);
      cornerNodes[corner] = group;
    }
  };

  const renderBottomPair = () => {
    const { bl, br } = computeBalancedBottom();
    if (Array.isArray(cornerState.bl) || bl.length) renderCorner('bl', bl);
    if (Array.isArray(cornerState.br) || br.length) renderCorner('br', br);
  };

  for (const corner of VALID_CORNERS) {
    if (Array.isArray(corners[corner])) {
      cornerState[corner] = corners[corner];
      if (!BOTTOM_CORNERS.has(corner)) renderCorner(corner);
    }
  }
  renderBottomPair();

  const mq = typeof window !== 'undefined' && typeof window.matchMedia === 'function'
    ? window.matchMedia('(max-width: 768px)')
    : null;
  const onViewportFlip = () => {
    renderBottomPair();
    if (typeof lucide !== 'undefined') createIconsIn(container);
  };
  if (mq) {
    if (mq.addEventListener) mq.addEventListener('change', onViewportFlip);
    else if (mq.addListener) mq.addListener(onViewportFlip);
  }

  if (typeof lucide !== 'undefined') createIconsIn(container);

  return {
    get groups() {
      return Object.values(cornerNodes);
    },
    /**
     * 更新指定角位的按钮列表并自动切换单钮圆形 / 多钮胶囊形态。
     * @param {'tl'|'tr'|'bl'|'br'} corner
     * @param {Array<ViewportFabItem>} nextItems
     */
    setCorner(corner, nextItems) {
      if (!VALID_CORNERS.includes(corner)) return;
      cornerState[corner] = Array.isArray(nextItems) ? nextItems : [];
      if (BOTTOM_CORNERS.has(corner)) renderBottomPair();
      else renderCorner(corner);
      if (typeof lucide !== 'undefined') createIconsIn(container);
    },
    destroy() {
      if (mq) {
        if (mq.removeEventListener) mq.removeEventListener('change', onViewportFlip);
        else if (mq.removeListener) mq.removeListener(onViewportFlip);
      }
      for (const corner of Object.keys(cornerNodes)) {
        cornerNodes[corner]?.remove();
        delete cornerNodes[corner];
      }
    },
  };
}
