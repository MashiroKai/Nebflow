// panelHeader.js — 手机面板顶栏（悬浮胶囊形态）共享工厂（单源）。
//
// 作者令（2026-11-30 23:02 反馈 IMG_2117 + 23:47 指定标准参照 = 个人主页）：
// 详情页标准顶栏 = 左 48 圆悬浮返回键 + 居中玻璃胶囊页名 + 右动作槽——此前
// navController.buildSection 一处内联、收藏页又自建一套（.cfp-bar 朴素 ‹ +
// 居中标题），「各页各画一套」没有闸能拦。本模块把顶栏 DOM 结构收成唯一落点：
//   · navController.buildSection（全部 push 详情页）经本工厂挂顶栏；
//   · canvasFavoritesPage（收藏页 overlay）经本工厂挂顶栏；
//   · 单源闸 scripts/check-panel-header-single-source.mjs 钉死「DOM 构造只许
//     在本文件」（className 赋值形态；注释与只读 query 不算）。
// 样式（几何/玻璃材质）不在此处 —— 仍由 mobileLayer.css 的既有块承担
// （.mobile-page-header / .mobile-back-btn / .mobile-panel-capsule /
// .mobile-panel-actions，body.mobile-layer 作用域），本工厂只保证结构同源。
//
// 模块纪律：叶子模块（只 import i18n / utils；禁 import navController ——
// navController 反向消费本工厂，静态互引会触发 check-circular）。
import { t } from '../i18n.js';
import { createIconsIn } from '../utils.js';
import { h } from '../dom.js';

/**
 * 单颗返回键（单源构造原语）：页面壳顶栏与 navController 的注入返回钮
 * （.mobile-back-injected，拆层移除）共用同一颗按钮的构造出口。
 * @param {{ onBack?: () => void, extraClass?: string, dataset?: Record<string, string> }} [opts]
 * @returns {HTMLButtonElement} .mobile-back-btn.g2-fab（chevron-left）
 */
export function buildPanelBackButton({ onBack, extraClass = '', dataset } = {}) {
  const back = document.createElement('button');
  back.type = 'button';
  back.className = `mobile-back-btn g2-fab${extraClass ? ` ${extraClass}` : ''}`;
  back.title = t('nav.back');
  back.setAttribute('aria-label', t('nav.back'));
  back.appendChild(h('i', { 'data-lucide': 'chevron-left' }));
  if (dataset) for (const [k, v] of Object.entries(dataset)) back.dataset[k] = v;
  back.addEventListener('click', () => { if (onBack) onBack(); });
  return back;
}

/**
 * 构建居中标题胶囊（单源构造原语）：页面壳顶栏与弹层（popSheet / bgAgentMobileChrome）
 * 共用同一枚 .mobile-panel-capsule.nf-glass。
 * @param {string} [label]
 * @returns {HTMLDivElement}
 */
export function buildPanelTitleCapsule(label = '') {
  const capsule = document.createElement('div');
  capsule.className = 'mobile-panel-capsule nf-glass';
  capsule.textContent = label;
  return capsule;
}

/**
 * 构建面板页顶栏。
 * @param {{ label?: string, onBack?: () => void, extraClass?: string, actions?: Array<Node|null> }} [opts]
 *   label：页名（空串 = 仅返回键的详情页顶栏，如 canvas 页详情）；
 *   onBack：返回键回调（页面壳 = backOut()；收藏页 = 关页）；
 *   extraClass：页面壳差档类（如 me 页的 sp-panel-header）；
 *   actions：右动作槽成员（单圆钮；收藏页批 2026-12-05 首个消费方 = 搜索钮）。
 *     缺省 = 空槽（既有全部调用点零变化：槽 DOM 仍由本工厂建，落位/指针归 CSS）。
 * @returns {HTMLDivElement} .mobile-page-header 零高带（子件绝对悬浮）
 */
export function buildPanelPageHeader({ label = '', onBack, extraClass = '', actions = null } = {}) {
  const head = document.createElement('div');
  head.className = `mobile-page-header ds-chrome-band${extraClass ? ` ${extraClass}` : ''}`;

  head.append(buildPanelBackButton({ onBack }));

  if (label) {
    // 居中胶囊页名 + 右动作槽（槽留空 = 预留位，几何由 CSS 承担）。
    const capsule = buildPanelTitleCapsule(label);
    const slot = document.createElement('div');
    slot.className = 'mobile-panel-actions';
    // 动作槽成员由调用方给（单圆钮 = 调用方自己按 .g2-fab 族造；工厂只管槽位）。
    if (Array.isArray(actions)) for (const node of actions) if (node) slot.appendChild(node);
    head.append(capsule, slot);
  }

  if (typeof lucide !== 'undefined') createIconsIn(head);
  return head;
}

/**
 * 四角悬浮控件挂载器（单源）：
 * - 同角 1 枚按钮 -> 标准 48px `.g2-fab.stand-fab--<corner>` 圆钮；
 * - 同角 2~3 枚按钮 -> 自动合并为与 `.bot-topbar-pill` 同源的清透毛玻璃联合胶囊（`.stand-fab-group.is-pill.stand-fab-group--<corner>`）。
 * @param {HTMLElement} container
 * @param {Partial<Record<'tl'|'tr'|'bl'|'br', Array<{
 *   id?: string,
 *   icon?: string,
 *   text?: string,
 *   label?: string,
 *   title?: string,
 *   className?: string,
 *   pressed?: boolean,
 *   disabled?: boolean,
 *   hidden?: boolean,
 *   onClick?: (e: MouseEvent, btn: HTMLButtonElement) => void,
 * }>>>} corners
 */
export function mountCornerFabs(container, corners = {}) {
  const mounted = [];
  const validCorners = ['tl', 'tr', 'bl', 'br'];
  for (const corner of validCorners) {
    const raw = Array.isArray(corners[corner]) ? corners[corner].filter(Boolean) : [];
    const items = raw.slice(0, 3);
    if (!items.length) continue;

    const buildBtn = (item, isPillMember) => {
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
    };

    if (items.length === 1) {
      const btn = buildBtn(items[0], false);
      container.appendChild(btn);
      mounted.push(btn);
    } else {
      const group = document.createElement('div');
      group.className = `stand-fab-group is-pill stand-fab-group--${corner}`;
      group.setAttribute('role', 'group');
      for (const item of items) {
        group.appendChild(buildBtn(item, true));
      }
      container.appendChild(group);
      mounted.push(group);
    }
  }
  if (typeof lucide !== 'undefined') createIconsIn(container);
  return {
    groups: mounted,
    destroy() {
      for (const el of mounted) el.remove();
    },
  };
}
