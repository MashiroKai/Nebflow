// profileFace.js — 微信式「联系人/群 Profile」面（资料卡统一标准）
//
// 本模块 = **Profile 面的唯一属主**（好友 / 群两种主体的建面 + 读写 + 回读），并导出
// `openFriendProfile` / `openGroupProfile` / `closeProfile` / `isProfileOpen`。

import { t } from './i18n.js';
import { createIconsIn } from './utils.js';
import * as api from './friendsApi.js';
import { personLabel, conversationSnapshot, openChatWithFriend } from './messages.js';
import { onMessage } from './ws.js';
import { createAvatarElement } from './avatarRender.js';
import { bindImeGuard, isImeComposing } from './imeGuard.js';
import { isMobileLayer } from './mobile/popSheet.js';
import { buildPanelPageHeader, mountCornerFabs } from './mobile/panelHeader.js';
import { registerOverlayBack } from './gesture/backSwipe.js';
import { createToggle, setToggleState, setToggleBusy } from './toggle.js';
import { convItemKey, isConvPinnedLocal, setConvPinnedLocal } from './components/convSwipeActions.js';
import { canUseChatSearch } from './deviceTier.js';
import { EVENTS, emit } from './events.js';
import { createUiButton, createUiCloseButton, createUiPillGroup } from './uiKit.js';
import {
  createProfileSectionCard,
  createProfileSettingRow,
  createProfileNavRow,
  createProfileDangerCard,
  openProfileSubPage,
} from './components/profileCardKit.js';

/** 描述长度上限（与好友备注 REMARK_MAX=64 同档：显示名/介绍不触文件系统）。 */
export const BIO_MAX = 64;

/** 当前打开的面（单例；同一时刻只有一面）。 @type {HTMLElement|null} */
let overlay = null;
/** @type {{kind: 'friend'|'group', id: string, conv: any}|null} */
let current = null;
/** @type {{ id: string, close: () => void } | null} */
let activeSubPage = null;
/** @type {{ destroy: () => void } | null} */
let cornerFabs = null;
/** @type {{ release?: () => void } | null} */
let backHandle = null;

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}

function tOr(key, fallback, vars) {
  const res = t(key, vars);
  return res === key ? fallback : res;
}

/** 头像节点（复用 `avatarRender.createAvatarElement` 唯一实现；无头像 ⇒ 首字母/字形）。 */
function avatarNode(person, size) {
  return createAvatarElement(person, size);
}

/** 主体显示名（好友 = 备注 > 显示名 > NL 号；群 = 群名，同列表/窗头口径）。 */
function subjectTitle() {
  if (!current) return '';
  if (current.kind === 'group') {
    const title = typeof current.conv?.title === 'string' ? current.conv.title.trim() : '';
    return title || t('messages.groupUntitled');
  }
  return personLabel(current.conv) || '';
}

async function readFieldValue(field) {
  if (!current) return '';
  if (current.kind === 'friend') {
    const list = await api.getFriends();
    const hit = (list.friends || []).find((f) => String(f.userId) === String(current.id));
    if (!hit) return '';
    if (field === 'muted') return hit.muted === true ? 'true' : 'false';
    if (field === 'pinned') return hit.pinned === true ? 'true' : 'false';
    return field === 'bio' ? (hit.bio || '') : (hit.remark || '');
  }
  if (field === 'pinned') return isConvPinnedLocal(convItemKey('conv', current.id)) ? 'true' : 'false';
  const env = await api.getGroups();
  const g = (env.groups || []).find((x) => String(x.conversationId) === String(current.id));
  if (!g) return '';
  if (field === 'title') return g.title || '';
  return field === 'description' ? (g.description || '') : (g.remark || '');
}

const SYNC_KIND_OF_FIELD = { bio: 'friendBio', description: 'groupDescription' };

function syncStateKey(state) {
  return state === 'local-only' ? 'localOnly' : state;
}

let syncBadgeSeq = 0;
async function refreshSyncBadges() {
  if (!overlay || overlay.hidden) return;
  const badges = [...overlay.querySelectorAll('[data-pf-sync-badge]')];
  if (!badges.length) return;
  const seq = ++syncBadgeSeq;
  let fields = null;
  try {
    const st = await api.getProfileSyncStatus();
    fields = st && st.fields && typeof st.fields === 'object' ? st.fields : null;
  } catch { /* ignore */ }
  if (seq !== syncBadgeSeq) return;
  for (const badge of badges) {
    if (!(badge instanceof HTMLElement)) continue;
    const kind = SYNC_KIND_OF_FIELD[badge.dataset.pfSyncBadge || ''] || '';
    const f = fields ? fields[kind] : null;
    const state = f && typeof f.state === 'string' ? f.state : '';
    badge.dataset.syncState = state;
    badge.textContent = state ? t(`profile.sync.${syncStateKey(state)}`) : '';
  }
}

onMessage('profileDescriptionsChanged', () => { void refreshSyncBadges(); });
window.addEventListener('locale-changed', () => {
  if (!overlay || overlay.hidden) return;
  for (const badge of overlay.querySelectorAll('[data-pf-sync-badge]')) {
    if (!(badge instanceof HTMLElement)) continue;
    const state = badge.dataset.syncState || '';
    if (state) badge.textContent = t(`profile.sync.${syncStateKey(state)}`);
  }
});

/**
 * Create a dirty-tracked inline input or textarea commit controller.
 * @param {{
 *   field: string,
 *   input: HTMLInputElement|HTMLTextAreaElement,
 *   max: number,
 *   onSave: (v: string) => Promise<any>,
 *   onCommitted?: (fresh: string) => void,
 * }} spec
 */
function createFieldCommitter(spec) {
  let baseline = spec.input.value;
  let saving = false;
  const commit = async () => {
    if (saving) return true;
    const v = spec.input.value.trim().slice(0, spec.max);
    if (spec.field === 'title' && !v) {
      window.__showToast?.(t('contacts.createGroupNameRequired') || '请输入名称', 'error');
      spec.input.focus();
      return false;
    }
    saving = true;
    spec.input.disabled = true;
    try {
      await spec.onSave(v);
      const fresh = await readFieldValue(spec.field);
      spec.input.value = fresh || v;
      baseline = spec.input.value;
      if (current && current.kind === 'friend' && spec.field === 'remark') {
        if (current.conv) current.conv.remark = fresh || null;
        const heroName = overlay?.querySelector('.pf-hero-name');
        if (heroName) heroName.textContent = subjectTitle();
        emit(window, EVENTS.FM_REMARK_CHANGED, { userId: current.id, remark: fresh || null });
      }
      if (current && current.kind === 'group' && spec.field === 'title') {
        if (current.conv) current.conv.title = fresh || v;
        const heroName = overlay?.querySelector('.pf-hero-name');
        if (heroName) heroName.textContent = subjectTitle();
      }
      spec.onCommitted?.(spec.input.value);
      window.dispatchEvent(new CustomEvent(
        current && current.kind === 'friend' ? 'fm-friends-changed' : 'fm-groups-changed'
      ));
      void refreshSyncBadges();
      return true;
    } catch (err) {
      window.__showToast?.(t('messages.networkError'), 'error');
      console.debug('[profileFace] save failed', spec.field, err && err.message);
      return false;
    } finally {
      saving = false;
      spec.input.disabled = false;
    }
  };
  return {
    dirty: () => spec.input.value !== baseline,
    commit,
  };
}

function buildSwitchRow(spec) {
  const labelId = `pf-switch-label-${spec.field}`;
  const holder = el('span', 'pf-switch-ctl');
  const btn = createToggle({ on: spec.on, label: t(spec.labelKey) });
  holder.appendChild(btn);
  btn.dataset.pfToggle = spec.field;
  btn.setAttribute('aria-labelledby', labelId);
  btn.addEventListener('click', async () => {
    const next = !btn.classList.contains('on');
    setToggleState(btn, next);
    setToggleBusy(btn, true);
    try {
      await spec.onSave(next);
      const truth = await readFieldValue(spec.field);
      setToggleState(btn, truth === 'true');
      window.dispatchEvent(new CustomEvent(
        current && current.kind === 'friend' ? 'fm-friends-changed' : 'fm-groups-changed'
      ));
      if (spec.field === 'pinned' && current) {
        window.dispatchEvent(new CustomEvent('fm-conv-pinned-changed', {
          detail: {
            friendUserId: current.kind === 'friend' ? current.id : '',
            key: current.kind === 'group' ? convItemKey('conv', current.id) : '',
            pinned: truth === 'true',
          },
        }));
      }
    } catch (err) {
      setToggleState(btn, !next);
      window.__showToast?.(t('messages.networkError'), 'error');
      console.debug('[profileFace] toggle failed', spec.field, err && err.message);
    } finally {
      setToggleBusy(btn, false);
    }
  });
  if (spec.field === 'pinned') {
    const onPinSync = (ev) => {
      if (!btn.isConnected || !current) {
        window.removeEventListener('fm-conv-pinned-changed', onPinSync);
        return;
      }
      const d = ev && ev.detail;
      if (!d) return;
      const match = (current.kind === 'friend' && d.friendUserId && String(d.friendUserId) === String(current.id))
        || (current.kind === 'group' && d.key && d.key === convItemKey('conv', current.id));
      if (match) setToggleState(btn, !!d.pinned);
    };
    window.addEventListener('fm-conv-pinned-changed', onPinSync);
  }
  return createProfileSettingRow({
    icon: spec.icon || (spec.field === 'pinned' ? 'pin' : 'bell-off'),
    title: t(spec.labelKey),
    ctrlEl: holder,
    labelId,
    extraClass: 'pf-switch',
    dataset: { pfSwitch: spec.field },
  });
}

function ensureShell() {
  if (overlay && overlay.isConnected) return overlay;
  const ov = document.createElement('div');
  ov.id = 'profile-face-overlay';
  ov.hidden = true;
  document.body.appendChild(ov);
  ov.addEventListener('click', (e) => {
    if (e.target === ov && !isMobileLayer()) closeProfile();
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && overlay && !overlay.hidden) {
      if (activeSubPage) {
        activeSubPage.close();
        return;
      }
      closeProfile();
    }
  });
  overlay = ov;
  return ov;
}

function renderBody(onSaveAll) {
  const ov = ensureShell();
  const isMobile = isMobileLayer();
  activeSubPage?.close?.();
  activeSubPage = null;
  cornerFabs?.destroy?.();
  cornerFabs = null;
  backHandle?.release?.();
  backHandle = null;

  ov.dataset.pfKind = current?.kind || '';
  const titleText = subjectTitle() || (current?.kind === 'group' ? t('profile.groupTitle') : t('profile.friendTitle'));
  ov.className = isMobile
    ? 'mobile-subpage profile-mobile-subpage'
    : 'bot-modal-backdrop pf-modal-backdrop';
  ov.setAttribute('role', 'dialog');
  ov.setAttribute('aria-modal', 'true');
  ov.setAttribute('aria-label', titleText);
  if (isMobile) ov.dataset.subpage = 'profile-face';
  else delete ov.dataset.subpage;

  const modal = el('div', isMobile
    ? 'mobile-subpage-scroll bot-subpage-scroll bot-profile-ap-shell profile-card-ap-shell pf-modal'
    : 'bot-modal bot-profile-modal bot-profile-ap-shell profile-card-ap-shell pf-modal');
  modal.dataset.pfKind = current?.kind || '';
  modal.dataset.profileCard = current?.kind === 'group' ? 'group-profile' : 'friend-profile';

  const modalTitle = el('h3', 'profile-modal-title', titleText);
  if (!isMobile) {
    const header = el('div', 'profile-modal-header');
    header.appendChild(createUiCloseButton({
      className: 'pf-close',
      ariaLabel: t('profile.close'),
      title: t('profile.close'),
      onClick: () => closeProfile(),
    }));
    header.appendChild(modalTitle);
    modal.appendChild(header);
  }

<<<<<<< HEAD
  // Top Hero (centered 72px avatar, NO green dot, concise metadata)
  const hero = document.createElement('section');
  hero.className = 'profile-hero pf-hero sp-identity';
=======
  // 居中 Hero 身份区：72px 居中头像 + 名称与身份胶囊 + 副标题 + 快捷操作
  const hero = el('div', 'profile-hero pf-hero sp-identity');
>>>>>>> 7da65b6ae
  const avatarWrap = el('div', 'profile-hero-avatar-wrap');
  let heroSubEl = null;

  if (current?.kind === 'group') {
    avatarWrap.appendChild(avatarNode({ name: current.conv?.title || '' }, 72));
    hero.appendChild(avatarWrap);
    const nameRow = el('div', 'profile-hero-name-row');
    nameRow.appendChild(el('div', 'pf-hero-name profile-hero-name', subjectTitle()));
    nameRow.appendChild(el('span', 'profile-hero-pill', t('profile.groupBadge')));
    hero.appendChild(nameRow);
    heroSubEl = el('div', 'pf-hero-sub profile-hero-sub', t('messages.memberCount', { n: Number(current.conv?.memberCount) || 0 }));
    hero.appendChild(heroSubEl);
  } else {
    const f = current?.conv || {};
    avatarWrap.appendChild(avatarNode({ userId: f.userId, name: f.name, neblinkId: f.neblinkId, avatarUrl: f.avatarUrl }, 72));
    hero.appendChild(avatarWrap);
    const nameRow = el('div', 'profile-hero-name-row');
    nameRow.appendChild(el('div', 'pf-hero-name profile-hero-name', subjectTitle()));
    nameRow.appendChild(el('span', 'profile-hero-pill', t('profile.friendBadge')));
    hero.appendChild(nameRow);
    const nlHandle = f.neblinkId ? (f.neblinkId.startsWith('@') ? f.neblinkId : `@${f.neblinkId}`) : '';
    const statusText = f.online === true ? t('profile.online') : (f.online === false ? t('profile.offline') : '');
    const subText = nlHandle || statusText;
    heroSubEl = el('div', 'pf-hero-sub profile-hero-sub', subText);
    hero.appendChild(heroSubEl);

    const heroActions = el('div', 'profile-hero-actions');
    const msgBtn = el('button', 'profile-hero-action-btn is-primary', t('profile.sendMessage'));
    msgBtn.type = 'button';
    msgBtn.dataset.pfAction = 'send-message';
    msgBtn.addEventListener('click', () => {
      const targetFriend = current?.conv || f;
      closeProfile();
      if (targetFriend) void openChatWithFriend(targetFriend);
    });
    heroActions.appendChild(msgBtn);
    hero.appendChild(heroActions);
  }
  modal.appendChild(hero);

  const body = el('div', 'profile-card-config-section pf-fields');
  modal.appendChild(body);

  let modalFrameEl = null;
  let mobileSaveBtn = null;
  let desktopSaveBtn = null;

  const runSave = async () => {
    if (desktopSaveBtn) desktopSaveBtn.disabled = true;
    if (mobileSaveBtn) mobileSaveBtn.disabled = true;
    try {
      const ok = await onSaveAll();
      if (ok !== false) closeProfile();
    } finally {
      if (desktopSaveBtn) desktopSaveBtn.disabled = false;
      if (mobileSaveBtn) mobileSaveBtn.disabled = false;
    }
  };

  if (isMobile) {
    const header = buildPanelPageHeader({ label: titleText, onBack: () => closeProfile() });
    ov.replaceChildren(header, modal);
    cornerFabs = mountCornerFabs(ov, {
      tr: [{
        id: 'pf-save-fab',
        icon: 'check',
        label: t('profile.save'),
        className: 'ui-pill-btn-primary',
        onClick: runSave,
      }],
    });
    mobileSaveBtn = ov.querySelector('#pf-save-fab');
  } else {
    const closeBtn = createUiButton({
      icon: 'x',
      label: t('profile.close'),
      title: t('profile.close'),
      variant: 'pill',
      iconOnly: true,
      className: 'pf-close-btn',
      onClick: () => closeProfile(),
    });
    closeBtn.id = 'profile-face-close';
    desktopSaveBtn = createUiButton({
      icon: 'check',
      label: t('profile.save'),
      title: t('profile.save'),
      variant: 'primary',
      iconOnly: true,
      className: 'pf-save-btn',
      onClick: runSave,
    });
    const actionsBar = el('div', 'ui-panel-fab-bar pf-fab-bar');
    actionsBar.appendChild(createUiPillGroup([closeBtn, desktopSaveBtn], { ariaLabel: titleText }));
    const frame = el('div', 'profile-modal-frame pf-modal-frame');
    modalFrameEl = frame;
    frame.append(modal, actionsBar);
    ov.replaceChildren(frame);
  }

  backHandle = registerOverlayBack('profile-face', () => closeProfile(), ov);

  const openSubPage = (subOpts) => openProfileSubPage({
    ...subOpts,
    isMobile,
    subpagePrefix: 'profile-face',
    shellClass: 'bot-subpage-scroll bot-profile-ap-shell profile-card-ap-shell',
    subpageModalClass: 'bot-modal bot-profile-modal bot-profile-ap-shell profile-card-ap-shell profile-subpage-panel',
    modal,
    modalFrameEl,
    fabBarSelector: '.pf-fab-bar',
    getActive: () => activeSubPage,
    setActive: (next) => { activeSubPage = next; },
  });

  return { ov, body, modalTitle, heroSubEl, openSubPage };
}

function afterMount(ov) {
  ov.hidden = false;
  if (typeof lucide !== 'undefined') createIconsIn(ov);
  void refreshSyncBadges();
  return ov;
}

function convScopeForCurrent() {
  if (!current) return null;
  if (current.kind === 'group') {
    return { convId: String(current.id), convName: subjectTitle() };
  }
  const uid = String(current.id);
  const hit = conversationSnapshot().find(
    (c) => c && c.friend && String(c.friend.userId) === uid
  );
  if (!hit || !hit.conversationId) return null;
  return { convId: String(hit.conversationId), convName: personLabel(current.conv) || '' };
}

function openSearchForCurrent() {
  const scope = convScopeForCurrent();
  closeProfile();
  if (isMobileLayer()) {
    void import('./chatSearch.js')
      .then((m) => { m.stageConvScope(scope); return import('./mobile/navController.js'); })
      .then((nav) => { nav.pushPage('search'); })
      .catch((e) => console.debug('[profileFace] open search failed', e && e.message));
    return;
  }
  void import('./chatSearch.js')
    .then((m) => m.openSearchModal(scope || undefined))
    .catch((e) => console.debug('[profileFace] open search failed', e && e.message));
}

/**
 * 打开好友 Profile（资料卡统一标准）。
 * @param {any} friend
 * @returns {Promise<HTMLElement|null>}
 */
export async function openFriendProfile(friend) {
  if (!friend || !friend.userId) return null;
  current = { kind: 'friend', id: String(friend.userId), conv: friend };

  const committers = [];
  const commitAll = async () => {
    let anyCommitted = false;
    for (const c of committers) {
      if (c.dirty()) {
        const ok = await c.commit();
        if (!ok) return false;
        anyCommitted = true;
      }
    }
    if (anyCommitted) window.__showToast?.(t('profile.saved'), 'info');
    return true;
  };

  const { ov, body, modalTitle, openSubPage } = renderBody(commitAll);

  let fresh = friend;
  try {
    const list = await api.getFriends();
    fresh = (list.friends || []).find((f) => String(f.userId) === String(friend.userId)) || friend;
    current.conv = fresh;
  } catch { /* fallback to passed friend */ }

  const summarize = (v) => String(v || '').trim().replace(/\s+/g, ' ') || '未填写';

  // Remark inline input
  const remarkInput = document.createElement('input');
  remarkInput.type = 'text';
  remarkInput.className = 'profile-inline-input';
  remarkInput.maxLength = BIO_MAX;
  remarkInput.value = fresh.remark || '';
  remarkInput.placeholder = t('profile.friendRemarkPlaceholder');
  remarkInput.autocomplete = 'off';
  remarkInput.dataset.pfInput = 'remark';
  remarkInput.setAttribute('aria-label', t('profile.friendRemarkLabel'));
  bindImeGuard(remarkInput);
  const remarkCtrl = createFieldCommitter({
    field: 'remark',
    input: remarkInput,
    max: BIO_MAX,
    onSave: (v) => api.setFriendRemark(current.id, v),
    onCommitted: () => {
      modalTitle.textContent = subjectTitle() || t('profile.friendTitle');
    },
  });
  committers.push(remarkCtrl);
  remarkInput.addEventListener('keydown', (e) => {
    if (isImeComposing(e, remarkInput)) return;
    if (e.key === 'Enter') {
      e.preventDefault();
      void remarkCtrl.commit().then((ok) => { if (ok) window.__showToast?.(t('profile.saved'), 'info'); });
    }
  });

  // Bio subpage input
  const bioInput = document.createElement('textarea');
  bioInput.className = 'bot-input bot-textarea profile-subpage-textarea';
  bioInput.rows = 3;
  bioInput.maxLength = BIO_MAX;
  bioInput.value = fresh.bio || '';
  bioInput.placeholder = t('profile.friendBioPlaceholder');
  bioInput.dataset.pfInput = 'bio';
  bioInput.setAttribute('aria-label', t('profile.friendBioLabel'));
  bindImeGuard(bioInput);
  const bioCtrl = createFieldCommitter({
    field: 'bio',
    input: bioInput,
    max: BIO_MAX,
    onSave: (v) => api.setFriendBio(current.id, v),
  });
  committers.push(bioCtrl);

  let bioNavRow = null;
  const openBioSubPage = () => {
    const card = createProfileSectionCard('pf-subpage-card');
    const wrap = el('div', 'profile-subpage-field');
    wrap.dataset.pfField = 'bio';
    wrap.appendChild(bioInput);
    const syncRow = el('div', 'set-row sp-panel-row profile-card-row');
    syncRow.appendChild(el('span', 'set-row-label', '同步状态'));
    const syncCtrl = el('span', 'set-row-ctrl');
    const badge = el('span', 'pf-cache-hint pf-sync-badge', '');
    badge.dataset.pfSyncBadge = 'bio';
    badge.dataset.syncField = 'friendBio';
    badge.dataset.syncState = '';
    syncCtrl.appendChild(badge);
    syncRow.appendChild(syncCtrl);
    card.group.append(wrap, syncRow);

    openSubPage({
      id: 'bio',
      title: t('profile.friendBioLabel'),
      mountBody: (container) => {
        container.appendChild(card.sec);
        void refreshSyncBadges();
      },
      onLeave: () => {
        const s = summarize(bioInput.value);
        if (bioNavRow) {
          bioNavRow.valEl.textContent = s;
          bioNavRow.valEl.title = s;
        }
      },
    });
  };

  bioNavRow = createProfileNavRow({
    icon: 'file-text',
    title: t('profile.friendBioLabel'),
    value: summarize(fresh.bio),
    onClick: openBioSubPage,
    dataset: { pfNav: 'bio' },
  });

  const primarySec = createProfileSectionCard();
  const remarkRow = createProfileSettingRow({
    icon: 'tag',
    title: t('profile.friendRemarkLabel'),
    ctrlEl: remarkInput,
    dataset: { pfField: 'remark' },
  });
  primarySec.group.append(remarkRow.frag, bioNavRow.btn);

  if (fresh.neblinkId) {
    const handle = fresh.neblinkId.startsWith('@') ? fresh.neblinkId : `@${fresh.neblinkId}`;
    const idVal = el('span', 'profile-value-mono', handle);
    primarySec.group.appendChild(createProfileSettingRow({
      icon: 'at-sign',
      title: t('profile.accountLabel'),
      ctrlEl: idVal,
      dataset: { pfReadonly: 'account' },
    }).frag);
  }
  body.appendChild(primarySec.sec);

  // Chat & Session settings group
  const chatSec = createProfileSectionCard();
  chatSec.group.appendChild(buildSwitchRow({
    field: 'pinned',
    icon: 'pin',
    labelKey: 'profile.pinLabel',
    on: !!fresh.pinned,
    onSave: (v) => api.setFriendPinned(current.id, v),
  }).frag);
  chatSec.group.appendChild(buildSwitchRow({
    field: 'muted',
    icon: 'bell-off',
    labelKey: 'profile.muteLabel',
    on: !!fresh.muted,
    onSave: (v) => api.setFriendMuted(current.id, v),
  }).frag);
  if (canUseChatSearch()) {
    chatSec.group.appendChild(createProfileNavRow({
      icon: 'search',
      title: t('profile.searchMessages'),
      onClick: openSearchForCurrent,
      dataset: { pfNav: 'search' },
    }).btn);
  }
  chatSec.group.appendChild(createProfileNavRow({
    icon: 'message-square',
    title: t('profile.sendMessage'),
    onClick: () => {
      const targetFriend = current?.conv || fresh;
      closeProfile();
      if (targetFriend) void openChatWithFriend(targetFriend);
    },
    dataset: { pfNav: 'open-chat' },
  }).btn);
  body.appendChild(chatSec.sec);

  // Bottom Danger Card (Block/Unblock + Delete Friend)
  const uid = String(current?.id || fresh.userId || '');
  const friendName = fresh.name || fresh.neblinkId || '';
  let isBlocked = !!fresh.blocked;
  const dangerItems = [
    {
      label: isBlocked ? tOr('contacts.unblock', '解除拉黑') : tOr('contacts.block', '拉黑好友'),
      action: isBlocked ? 'unblock-friend' : 'block-friend',
      onClick: (btn) => {
        if (!uid) return;
        const runBlock = async () => {
          btn.disabled = true;
          try {
            if (isBlocked) {
              await api.unblockFriend(uid);
              isBlocked = false;
              btn.textContent = tOr('contacts.block', '拉黑好友');
              btn.dataset.pfAction = 'block-friend';
            } else {
              await api.blockFriend(uid);
              isBlocked = true;
              btn.textContent = tOr('contacts.unblock', '解除拉黑');
              btn.dataset.pfAction = 'unblock-friend';
            }
            emit(window, EVENTS.FM_FRIENDS_CHANGED);
            window.__showToast?.(t('profile.saved'), 'info');
          } catch (e) {
            window.__showToast?.(t('messages.networkError'), 'error');
            console.warn('[profileFace] block/unblock failed:', e);
          } finally {
            btn.disabled = false;
          }
        };
        if (!isBlocked && typeof window.__showConfirm === 'function') {
          window.__showConfirm(
            tOr('contacts.block', '拉黑好友'),
            `确定拉黑「${friendName}」吗？`,
            runBlock,
            { tone: 'danger' }
          );
        } else {
          void runBlock();
        }
      },
    },
    {
      label: t('profile.deleteFriend'),
      action: 'delete-friend',
      onClick: (btn) => {
        if (!uid) return;
        const runDelete = async () => {
          btn.disabled = true;
          try {
            await api.removeFriend(uid);
            closeProfile();
            emit(window, EVENTS.FM_FRIENDS_CHANGED);
            emit(window, EVENTS.FM_FRIEND_REMOVED, { userId: uid });
          } catch (e) {
            btn.disabled = false;
            console.warn('[profileFace] removeFriend failed:', e);
          }
        };
        if (typeof window.__showConfirm === 'function') {
          window.__showConfirm(t('contacts.deleteTitle'), t('contacts.deleteConfirm', { name: friendName }), runDelete, { tone: 'danger' });
        } else {
          void runDelete();
        }
      },
    },
  ];
  const dangerCard = createProfileDangerCard(dangerItems);
  body.appendChild(dangerCard.sec);

  return afterMount(ov);
}

/**
 * 打开群 Profile（资料卡统一标准：群名 + 群简介子内页 + 我的群备注子内页 + 成员管理/邀请子内页 + 置顶 + 退群/解散）。
 * @param {any} conv
 * @returns {Promise<HTMLElement|null>}
 */
export async function openGroupProfile(conv) {
  if (!conv || !(conv.conversationId || conv.groupId)) return null;
  const groupId = String(conv.conversationId || conv.groupId);
  current = { kind: 'group', id: groupId, conv };

  const committers = [];
  const commitAll = async () => {
    let anyCommitted = false;
    for (const c of committers) {
      if (c.dirty()) {
        const ok = await c.commit();
        if (!ok) return false;
        anyCommitted = true;
      }
    }
    if (anyCommitted) window.__showToast?.(t('profile.saved'), 'info');
    return true;
  };

  const { ov, body, modalTitle, heroSubEl, openSubPage } = renderBody(commitAll);

  let fresh = conv;
  try {
    const env = await api.getGroups();
    fresh = (env.groups || []).find((g) => String(g.conversationId) === groupId) || conv;
    current.conv = fresh;
  } catch { /* fallback to passed conv */ }

  const isOwner = fresh.myRole === 'owner';
  const isAdmin = fresh.myRole === 'admin';
  const canManage = isOwner || isAdmin;
  const summarize = (v) => String(v || '').trim().replace(/\s+/g, ' ') || '未填写';

  // Group title inline input
  const titleInput = document.createElement('input');
  titleInput.type = 'text';
  titleInput.className = 'profile-inline-input';
  titleInput.maxLength = 40;
  titleInput.value = fresh.title || '';
  titleInput.placeholder = t('contacts.createGroupName') || '群名称';
  titleInput.disabled = !canManage;
  titleInput.dataset.pfInput = 'title';
  titleInput.setAttribute('aria-label', t('messages.groupTitleLabel') || '群名称');
  bindImeGuard(titleInput);
  if (canManage) {
    const titleCtrl = createFieldCommitter({
      field: 'title',
      input: titleInput,
      max: 40,
      onSave: (v) => api.renameGroup(groupId, v),
      onCommitted: () => {
        modalTitle.textContent = subjectTitle() || t('profile.groupTitle');
      },
    });
    committers.push(titleCtrl);
    titleInput.addEventListener('keydown', (e) => {
      if (isImeComposing(e, titleInput)) return;
      if (e.key === 'Enter') {
        e.preventDefault();
        void titleCtrl.commit().then((ok) => { if (ok) window.__showToast?.(t('messages.groupRenamed'), 'info'); });
      }
    });
  }

  // Group description subpage input
  const descInput = document.createElement('textarea');
  descInput.className = 'bot-input bot-textarea profile-subpage-textarea';
  descInput.rows = 3;
  descInput.maxLength = BIO_MAX;
  descInput.value = fresh.description || '';
  descInput.placeholder = t('profile.groupDescriptionPlaceholder');
  descInput.dataset.pfInput = 'description';
  descInput.setAttribute('aria-label', t('profile.groupDescriptionLabel'));
  bindImeGuard(descInput);
  const descCtrl = createFieldCommitter({
    field: 'description',
    input: descInput,
    max: BIO_MAX,
    onSave: (v) => api.setGroupDescription(groupId, v),
  });
  committers.push(descCtrl);

  // My group remark subpage input
  const remarkInput = document.createElement('textarea');
  remarkInput.className = 'bot-input bot-textarea profile-subpage-textarea';
  remarkInput.rows = 2;
  remarkInput.maxLength = BIO_MAX;
  remarkInput.value = fresh.remark || '';
  remarkInput.placeholder = t('profile.groupRemarkPlaceholder');
  remarkInput.dataset.pfInput = 'remark';
  remarkInput.setAttribute('aria-label', t('profile.groupRemarkLabel'));
  bindImeGuard(remarkInput);
  const remarkCtrl = createFieldCommitter({
    field: 'remark',
    input: remarkInput,
    max: BIO_MAX,
    onSave: (v) => api.setGroupRemark(groupId, v),
  });
  committers.push(remarkCtrl);

  let descNavRow = null;
  let remarkNavRow = null;
  let membersNavRow = null;

  const openDescSubPage = () => {
    const card = createProfileSectionCard('pf-subpage-card');
    const wrap = el('div', 'profile-subpage-field');
    wrap.dataset.pfField = 'description';
    wrap.appendChild(descInput);
    const syncRow = el('div', 'set-row sp-panel-row profile-card-row');
    syncRow.appendChild(el('span', 'set-row-label', '同步状态'));
    const syncCtrl = el('span', 'set-row-ctrl');
    const badge = el('span', 'pf-cache-hint pf-sync-badge', '');
    badge.dataset.pfSyncBadge = 'description';
    badge.dataset.syncField = 'groupDescription';
    badge.dataset.syncState = '';
    syncCtrl.appendChild(badge);
    syncRow.appendChild(syncCtrl);
    card.group.append(wrap, syncRow);

    openSubPage({
      id: 'description',
      title: t('profile.groupDescriptionLabel'),
      mountBody: (container) => {
        container.appendChild(card.sec);
        void refreshSyncBadges();
      },
      onLeave: () => {
        const s = summarize(descInput.value);
        if (descNavRow) {
          descNavRow.valEl.textContent = s;
          descNavRow.valEl.title = s;
        }
      },
    });
  };

  const openRemarkSubPage = () => {
    const card = createProfileSectionCard('pf-subpage-card');
    const wrap = el('div', 'profile-subpage-field');
    wrap.dataset.pfField = 'remark';
    wrap.appendChild(remarkInput);
    card.group.appendChild(wrap);

    openSubPage({
      id: 'remark',
      title: t('profile.groupRemarkLabel'),
      mountBody: (container) => {
        container.appendChild(card.sec);
      },
      onLeave: () => {
        const s = summarize(remarkInput.value);
        if (remarkNavRow) {
          remarkNavRow.valEl.textContent = s;
          remarkNavRow.valEl.title = s;
        }
      },
    });
  };

  const openMembersSubPage = () => {
    const membersCard = createProfileSectionCard('pf-members-card');
    const loadingRow = createProfileSettingRow({
      icon: 'users',
      title: '加载成员中…',
    });
    membersCard.group.appendChild(loadingRow.frag);

    const inviteCard = canManage ? createProfileSectionCard('pf-invite-card') : null;

    openSubPage({
      id: 'members',
      title: t('messages.groupMembers') || '群成员',
      mountBody: (container) => {
        container.appendChild(membersCard.sec);
        if (inviteCard) container.appendChild(inviteCard.sec);

        const paintMembers = async () => {
          try {
            const members = await api.getGroupMembers(groupId);
            const list = Array.isArray(members) ? members : (members?.members || []);
            membersCard.group.replaceChildren();
            if (membersNavRow) {
              const countStr = `${list.length} 人`;
              membersNavRow.valEl.textContent = countStr;
              membersNavRow.valEl.title = countStr;
            }
            if (heroSubEl) {
              heroSubEl.textContent = t('messages.memberCount', { n: list.length });
            }
            if (!list.length) {
              membersCard.group.appendChild(createProfileSettingRow({ title: '暂无成员' }).frag);
            } else {
              for (const mem of list) {
                const info = el('div', 'profile-member-info');
                info.appendChild(el('span', 'profile-member-name', mem.remark || mem.name || mem.neblinkId || String(mem.userId)));
                if (mem.role === 'owner' || mem.role === 'admin') {
                  info.appendChild(el('span', 'profile-member-role-pill', mem.role === 'owner' ? '群主' : '管理员'));
                }
                const row = el('div', 'set-row sp-panel-row profile-card-row');
                row.appendChild(info);
                const canKickMem = isOwner ? mem.role !== 'owner' : (isAdmin && mem.role === 'member');
                if (canKickMem) {
                  const kickBtn = el('button', 'profile-member-kick-btn', t('messages.groupKick') || '移出');
                  kickBtn.type = 'button';
                  kickBtn.addEventListener('click', async () => {
                    kickBtn.disabled = true;
                    try {
                      await api.kickGroupMember(groupId, mem.userId);
                      window.dispatchEvent(new CustomEvent('fm-groups-changed'));
                      await paintMembers();
                    } catch {
                      kickBtn.disabled = false;
                      window.__showToast?.(t('messages.networkError'), 'error');
                    }
                  });
                  const ctrl = el('span', 'set-row-ctrl');
                  ctrl.appendChild(kickBtn);
                  row.appendChild(ctrl);
                }
                membersCard.group.appendChild(row);
              }
            }

            if (inviteCard) {
              inviteCard.group.replaceChildren();
              const friendEnv = await api.getFriends().catch(() => ({ friends: [] }));
              const memberIds = new Set(list.map((m) => String(m.userId)));
              const candidates = (friendEnv.friends || []).filter((f) => f && f.userId && !memberIds.has(String(f.userId)));
              if (!candidates.length) {
                inviteCard.group.appendChild(createProfileSettingRow({
                  icon: 'user-plus',
                  title: t('messages.groupAddMember') || '邀请好友',
                  ctrlEl: el('span', 'profile-value-mono', '暂无可邀请好友'),
                }).frag);
              } else {
                for (const f of candidates) {
                  const invBtn = createUiButton({
                    variant: 'secondary',
                    label: '邀请',
                    className: 'ui-pill-btn',
                    onClick: async () => {
                      invBtn.disabled = true;
                      try {
                        await api.inviteToGroup(groupId, f.userId);
                        invBtn.textContent = '已邀请';
                      } catch {
                        invBtn.disabled = false;
                        window.__showToast?.(t('messages.networkError'), 'error');
                      }
                    },
                  });
                  inviteCard.group.appendChild(createProfileSettingRow({
                    icon: 'user-plus',
                    title: f.remark || f.name || f.neblinkId || String(f.userId),
                    ctrlEl: invBtn,
                  }).frag);
                }
              }
            }
          } catch {
            membersCard.group.replaceChildren(createProfileSettingRow({ title: '加载成员失败' }).frag);
          }
        };
        void paintMembers();
      },
    });
  };

  descNavRow = createProfileNavRow({
    icon: 'file-text',
    title: t('profile.groupDescriptionLabel'),
    value: summarize(fresh.description),
    onClick: openDescSubPage,
    dataset: { pfNav: 'description' },
  });
  remarkNavRow = createProfileNavRow({
    icon: 'tag',
    title: t('profile.groupRemarkLabel'),
    value: summarize(fresh.remark),
    onClick: openRemarkSubPage,
    dataset: { pfNav: 'remark' },
  });
  membersNavRow = createProfileNavRow({
    icon: 'users',
    title: t('messages.groupMembers') || '群成员',
    value: `${Number(fresh.memberCount) || 0} 人`,
    onClick: openMembersSubPage,
    dataset: { pfNav: 'members' },
  });

  const primarySec = createProfileSectionCard();
  primarySec.group.append(
    createProfileSettingRow({
      icon: 'type',
      title: t('messages.groupTitleLabel') || '群名称',
      ctrlEl: titleInput,
      dataset: { pfField: 'title' },
    }).frag,
    descNavRow.btn,
    remarkNavRow.btn,
    membersNavRow.btn
  );
  body.appendChild(primarySec.sec);

  // Chat Settings card
  const chatSec = createProfileSectionCard();
  const groupConvKey = convItemKey('conv', groupId);
  chatSec.group.appendChild(buildSwitchRow({
    field: 'pinned',
    icon: 'pin',
    labelKey: 'profile.pinLabel',
    on: isConvPinnedLocal(groupConvKey),
    onSave: (v) => {
      setConvPinnedLocal(groupConvKey, v);
      return api.setConversationPinned(groupConvKey, v);
    },
  }).frag);
  if (canUseChatSearch()) {
    chatSec.group.appendChild(createProfileNavRow({
      icon: 'search',
      title: t('profile.searchMessages'),
      onClick: openSearchForCurrent,
      dataset: { pfNav: 'search' },
    }).btn);
  }
  body.appendChild(chatSec.sec);

  // Bottom Danger Card (Leave or Dissolve Group)
  const dangerCard = createProfileDangerCard([
    isOwner
      ? {
          label: tOr('messages.groupDisband', '解散群聊'),
          action: 'dissolve-group',
          onClick: (btn) => {
            const runDissolve = async () => {
              btn.disabled = true;
              try {
                await api.dissolveGroup(groupId);
                closeProfile();
                emit(window, EVENTS.FM_GROUPS_CHANGED);
                emit(window, EVENTS.FM_GROUP_LEFT, { groupId });
              } catch (e) {
                btn.disabled = false;
                console.warn('[profileFace] dissolveGroup failed:', e);
              }
            };
            if (typeof window.__showConfirm === 'function') {
              window.__showConfirm(tOr('messages.groupDisband', '解散群聊'), tOr('messages.confirmDisband', '确定解散该群聊吗？'), runDissolve, { tone: 'danger' });
            } else {
              void runDissolve();
            }
          },
        }
      : {
          label: t('profile.leaveGroup'),
          action: 'leave-group',
          onClick: (btn) => {
            const runLeave = async () => {
              btn.disabled = true;
              try {
                await api.leaveGroup(groupId);
                closeProfile();
                emit(window, EVENTS.FM_GROUPS_CHANGED);
                emit(window, EVENTS.FM_GROUP_LEFT, { groupId });
              } catch (e) {
                btn.disabled = false;
                console.warn('[profileFace] leaveGroup failed:', e);
              }
            };
            if (typeof window.__showConfirm === 'function') {
              window.__showConfirm(t('messages.groupLeave'), t('messages.confirmLeave'), runLeave, { tone: 'danger' });
            } else {
              void runLeave();
            }
          },
        },
  ]);
  body.appendChild(dangerCard.sec);

  return afterMount(ov);
}

/** 关闭 Profile 面（幂等）。 */
export function closeProfile() {
  activeSubPage?.close?.();
  activeSubPage = null;
  cornerFabs?.destroy?.();
  cornerFabs = null;
  backHandle?.release?.();
  backHandle = null;
  if (overlay) {
    overlay.hidden = true;
    delete overlay.dataset.pfKind;
    delete overlay.dataset.subpage;
    overlay.replaceChildren();
  }
  current = null;
}

/** 当前面是否开着（断言面）。 */
export function isProfileOpen() {
  return !!overlay && !overlay.hidden;
}

window.addEventListener(EVENTS.FM_REMARK_CHANGED, (e) => {
  const d = /** @type {CustomEvent<{userId?: string, remark?: string|null}>} */ (e).detail || {};
  if (!d.userId || !overlay || overlay.hidden || !current || current.kind !== 'friend') return;
  if (String(current.id) !== String(d.userId)) return;
  const nextRemark = d.remark || null;
  if (current.conv) current.conv.remark = nextRemark;
  const heroName = overlay.querySelector('.pf-hero-name');
  if (heroName) heroName.textContent = subjectTitle();
  const remarkInput = /** @type {HTMLInputElement|null} */ (overlay.querySelector('[data-pf-input="remark"]'));
  if (remarkInput && document.activeElement !== remarkInput) {
    remarkInput.value = nextRemark || '';
  }
});
