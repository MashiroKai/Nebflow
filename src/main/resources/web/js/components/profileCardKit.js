import { statusIcon } from '../utils.js';
import { setHtmlTree } from '../dom.js';
import { createUiButton } from '../uiKit.js';
import { buildPanelPageHeader } from '../mobile/panelHeader.js';
import { registerOverlayBack } from '../gesture/backSwipe.js';
import { t } from '../i18n.js';

/**
 * Create a settings-aligned grouped section card:
 * `.profile-sec` > `.set-card.profile-set-card` > `.set-group[role="group"]`
 * @param {string} [extraClass]
 * @returns {{ sec: HTMLDivElement, card: HTMLDivElement, group: HTMLDivElement }}
 */
export function createProfileSectionCard(extraClass = '') {
  const sec = document.createElement('div');
  sec.className = 'profile-sec';
  const card = document.createElement('div');
  card.className = `set-card profile-set-card${extraClass ? ` ${extraClass}` : ''}`;
  const group = document.createElement('div');
  group.className = 'set-group';
  group.setAttribute('role', 'group');
  card.appendChild(group);
  sec.appendChild(card);
  return { sec, card, group };
}

/**
 * Create a left-right single-row setting item (icon + single-line label on left, right-aligned control on right).
 * @param {{
 *   icon?: string,
 *   title: string,
 *   ctrlEl?: HTMLElement|null,
 *   hint?: string,
 *   extraClass?: string,
 *   dataset?: Record<string, string>,
 *   labelId?: string,
 * }} opts
 * @returns {{ frag: DocumentFragment, row: HTMLDivElement, labelEl: HTMLSpanElement, ctrlWrap: HTMLSpanElement|null }}
 */
export function createProfileSettingRow({
  icon = '',
  title,
  ctrlEl = null,
  hint = '',
  extraClass = '',
  dataset = {},
  labelId = '',
}) {
  const frag = document.createDocumentFragment();
  const row = document.createElement('div');
  row.className = `set-row sp-panel-row profile-card-row${extraClass ? ` ${extraClass}` : ''}`;
  for (const [k, v] of Object.entries(dataset)) {
    if (v !== undefined && v !== null) row.dataset[k] = String(v);
  }
  if (icon) {
    const ic = document.createElement('span');
    ic.className = 'set-nav-ic';
    ic.setAttribute('aria-hidden', 'true');
    setHtmlTree(ic, statusIcon(icon, 16));
    row.appendChild(ic);
  }
  const labelEl = document.createElement('span');
  labelEl.className = 'set-row-label';
  if (labelId) labelEl.id = labelId;
  labelEl.title = title;
  labelEl.textContent = title;
  row.appendChild(labelEl);

  let ctrlWrap = null;
  if (ctrlEl) {
    ctrlWrap = document.createElement('span');
    ctrlWrap.className = 'set-row-ctrl';
    ctrlWrap.appendChild(ctrlEl);
    row.appendChild(ctrlWrap);
  }
  frag.appendChild(row);
  if (hint) {
    const hintEl = document.createElement('div');
    hintEl.className = 'set-row-hint';
    hintEl.textContent = hint;
    frag.appendChild(hintEl);
  }
  return { frag, row, labelEl, ctrlWrap };
}

/**
 * Create a settings-style navigation row (icon + label on left, summary value + chevron on right).
 * @param {{
 *   icon?: string,
 *   title: string,
 *   value?: string,
 *   onClick?: () => void,
 *   extraClass?: string,
 *   dataset?: Record<string, string>,
 * }} opts
 * @returns {{ btn: HTMLButtonElement, labelEl: HTMLSpanElement, valEl: HTMLSpanElement }}
 */
export function createProfileNavRow({
  icon = '',
  title,
  value = '',
  onClick,
  extraClass = '',
  dataset = {},
}) {
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = `set-nav profile-card-nav${extraClass ? ` ${extraClass}` : ''}`;
  for (const [k, v] of Object.entries(dataset)) {
    if (v !== undefined && v !== null) btn.dataset[k] = String(v);
  }
  if (icon) {
    const ic = document.createElement('span');
    ic.className = 'set-nav-ic';
    ic.setAttribute('aria-hidden', 'true');
    setHtmlTree(ic, statusIcon(icon, 16));
    btn.appendChild(ic);
  }
  const labelEl = document.createElement('span');
  labelEl.className = 'set-nav-label';
  labelEl.title = title;
  labelEl.textContent = title;
  const valEl = document.createElement('span');
  valEl.className = 'set-nav-val';
  if (value) {
    valEl.textContent = value;
    valEl.title = value;
  }
  const chev = document.createElement('span');
  chev.className = 'set-nav-chev';
  chev.setAttribute('aria-hidden', 'true');
  setHtmlTree(chev, statusIcon('chevron-right', 16));
  btn.append(labelEl, valEl, chev);
  if (typeof onClick === 'function') btn.addEventListener('click', onClick);
  return { btn, labelEl, valEl };
}

/**
 * Create a standalone bottom danger card with one or more full-width red action rows.
 * @param {Array<{ label: string, action?: string, className?: string, onClick?: (btn: HTMLButtonElement) => void }>} items
 * @param {string} [extraCardClass]
 * @returns {{ sec: HTMLDivElement, card: HTMLDivElement, group: HTMLDivElement, buttons: HTMLButtonElement[] }}
 */
export function createProfileDangerCard(items = [], extraCardClass = '') {
  const { sec, card, group } = createProfileSectionCard(
    `profile-danger-card${extraCardClass ? ` ${extraCardClass}` : ''}`
  );
  const buttons = [];
  for (const item of items) {
    if (!item || !item.label) continue;
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `profile-danger-btn${item.className ? ` ${item.className}` : ''}`;
    if (item.action) btn.dataset.pfAction = item.action;
    btn.textContent = item.label;
    if (typeof item.onClick === 'function') {
      btn.addEventListener('click', () => item.onClick(btn));
    }
    group.appendChild(btn);
    buttons.push(btn);
  }
  return { sec, card, group, buttons };
}

/**
 * Open a standard Profile Card subpage (desktop embedded with `<` header, mobile `buildPanelPageHeader`).
 * @param {{
 *   id: string,
 *   title: string,
 *   isMobile: boolean,
 *   subpagePrefix?: string,
 *   shellClass?: string,
 *   subpageModalClass?: string,
 *   modal: HTMLElement,
 *   modalFrameEl?: HTMLElement|null,
 *   fabBarSelector?: string,
 *   mountBody: (container: HTMLElement) => void,
 *   onEnter?: (hostEl: HTMLElement) => ({ destroy?: () => void } | null | void),
 *   onLeave?: () => void,
 *   getActive: () => ({ id: string, close: () => void } | null),
 *   setActive: (next: { id: string, close: () => void } | null) => void,
 * }} opts
 */
export function openProfileSubPage({
  id,
  title,
  isMobile,
  subpagePrefix = 'profile',
  shellClass = 'profile-card-ap-shell',
  subpageModalClass = 'bot-modal bot-profile-modal profile-card-ap-shell profile-subpage-panel',
  modal,
  modalFrameEl = null,
  fabBarSelector = '.ui-panel-fab-bar',
  mountBody,
  onEnter,
  onLeave,
  getActive,
  setActive,
}) {
  getActive()?.close?.();
  if (isMobile) {
    const subEl = document.createElement('section');
    subEl.className = 'mobile-subpage profile-mobile-subpage';
    subEl.dataset.subpage = `${subpagePrefix}-${id}`;
    subEl.setAttribute('role', 'dialog');
    subEl.setAttribute('aria-modal', 'true');
    subEl.setAttribute('aria-label', title);

    const scrollEl = document.createElement('div');
    scrollEl.className = `mobile-subpage-scroll ${shellClass}`;
    mountBody(scrollEl);

    let subFabs = null;
    let subBack = null;
    const closeSub = () => {
      const cur = getActive();
      if (!cur || cur.id !== id) return;
      setActive(null);
      subBack?.release?.();
      subFabs?.destroy?.();
      subFabs = null;
      onLeave?.();
      subEl.remove();
    };

    const subHeader = buildPanelPageHeader({ label: title, onBack: closeSub });
    subEl.append(subHeader, scrollEl);
    subFabs = onEnter?.(subEl) || null;
    document.body.appendChild(subEl);
    subBack = registerOverlayBack(`${subpagePrefix}-${id}`, closeSub, subEl);
    setActive({ id, close: closeSub });
    return;
  }

  if (!modalFrameEl) return;
  const subPanel = document.createElement('div');
  subPanel.className = subpageModalClass;
  subPanel.dataset.profileSubpage = id;

  let subFabs = null;
  const closeSub = () => {
    const cur = getActive();
    if (!cur || cur.id !== id) return;
    setActive(null);
    subFabs?.destroy?.();
    subFabs = null;
    onLeave?.();
    subPanel.remove();
    modal.hidden = false;
  };

  const subHeader = document.createElement('div');
  subHeader.className = 'profile-modal-header profile-subpage-header';
  const backBtn = createUiButton({
    icon: 'chevron-left',
    label: t('nav.back') || '返回',
    title: t('nav.back') || '返回',
    variant: 'glass',
    iconOnly: true,
    className: 'ui-close-btn profile-subpage-back-btn',
    onClick: closeSub,
  });
  const subTitleEl = document.createElement('h3');
  subTitleEl.className = 'profile-modal-title';
  subTitleEl.textContent = title;
  subHeader.append(backBtn, subTitleEl);

  const subBody = document.createElement('div');
  subBody.className = 'profile-subpage-body';
  mountBody(subBody);
  subPanel.append(subHeader, subBody);

  modal.hidden = true;
  const actionsBarEl = fabBarSelector ? modalFrameEl.querySelector(fabBarSelector) : null;
  modalFrameEl.insertBefore(subPanel, actionsBarEl || null);
  subFabs = onEnter?.(modalFrameEl) || null;
  setActive({ id, close: closeSub });
}
