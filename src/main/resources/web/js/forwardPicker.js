/**
 * WeChat-style "Select Chat" ("选择聊天") forward target picker (C-2).
 *
 * Single shared component used by all four message windows:
 *   - Friend chat (`messages.js`)
 *   - Group chat (`messages.js`)
 *   - Device chat (`messages.js`)
 *   - Bot / Main chat (`msgQuote.js`)
 *
 * Desktop: solid-surface centered modal (no translucent glass bleed-through),
 * monochrome neutral palette, Esc-closable.
 * Mobile (`body.mobile-layer` or viewport <= 640px): full-screen page navigation
 * with zero horizontal overflow at 390px, sticky search bar, grouped list,
 * and bottom/center confirm-send card.
 */

import { t } from './i18n.js';
import state from './state.js';
import * as api from './friendsApi.js';
import { sendDeviceText } from './dropbox.js';
import { makeReference } from './refModel.js';
import { dispatchUserMessageFrames } from './input.js';
import {
  getCachedBots,
  ensureBotsLoaded,
  renderBotAvatarNode,
  openSessionInMainWindow,
  getBotBySessionId,
} from './botMode.js';
import { avatarEl } from './messages/elements.js';
import { createIconsIn } from './utils.js';
import {
  buildForwardTargets,
  filterForwardTargets,
  buildSourcePreviewSummary,
  buildBotForwardPayload,
  buildSocialForwardPayloads,
} from './forwardPickerCore.js';

let dataSource = {
  getConversations: () => [],
  openTargetConversation: null,
  newClientMsgId: () => `fwd-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
};

/**
 * Register live social conversation accessor & navigation callback from `messages.js`
 * (avoids circular module imports).
 * @param {object} ds
 */
export function registerForwardDataSource(ds) {
  if (!ds || typeof ds !== 'object') return;
  dataSource = { ...dataSource, ...ds };
}

let activePicker = null;
let toastTimer = null;

function isMobileMode() {
  return document.body.classList.contains('mobile-layer') || window.innerWidth <= 640;
}

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text != null) node.textContent = text;
  return node;
}

function groupLabelFor(key) {
  switch (key) {
    case 'recent': return t('forwardPicker.groupRecent');
    case 'bot': return t('forwardPicker.groupBot');
    case 'friend': return t('forwardPicker.groupFriend');
    case 'group': return t('forwardPicker.groupGroup');
    case 'device': return t('forwardPicker.groupDevice');
    default: return key;
  }
}

function kindBadgeFor(item) {
  if (item.targetKind === 'bot') {
    if (item.botSubKind === 'spider') return t('forwardPicker.kindSpider');
    if (item.botSubKind === 'temp') return t('forwardPicker.kindTemp');
    return t('forwardPicker.kindBot');
  }
  if (item.targetKind === 'group') return t('forwardPicker.kindGroup');
  if (item.targetKind === 'device') return t('forwardPicker.kindDevice');
  return t('forwardPicker.kindFriend');
}

function renderTargetAvatar(item, size = 36) {
  if (item.targetKind === 'bot') {
    if (item.bot) {
      return renderBotAvatarNode(item.bot, size);
    }
    const wrap = el('div', 'nf-fwd-avatar-fallback');
    wrap.style.width = `${size}px`;
    wrap.style.height = `${size}px`;
    wrap.innerHTML = item.botSubKind === 'temp'
      ? '<i data-lucide="message-square"></i>'
      : '<i data-lucide="bot"></i>';
    return wrap;
  }
  if (item.targetKind === 'device') {
    return avatarEl({ isDevice: true, name: item.displayName }, size);
  }
  if (item.targetKind === 'group') {
    return avatarEl({ name: item.displayName }, size);
  }
  const f = (item.conv && item.conv.friend) || { name: item.displayName };
  return avatarEl(f, size);
}

function showForwardToast({ message, isError = false, target = null }) {
  const existing = document.querySelector('.nf-fwd-toast');
  if (existing) existing.remove();
  if (toastTimer) { clearTimeout(toastTimer); toastTimer = null; }

  const toast = el('div', `nf-fwd-toast${isError ? ' is-error' : ''}`);
  toast.setAttribute('role', 'status');
  toast.setAttribute('aria-live', 'polite');

  const msgSpan = el('span', 'nf-fwd-toast-msg', message);
  toast.appendChild(msgSpan);

  if (!isError && target) {
    const jumpBtn = el('button', 'nf-fwd-toast-jump', t('forwardPicker.jumpToTarget'));
    jumpBtn.type = 'button';
    jumpBtn.addEventListener('click', () => {
      toast.remove();
      if (toastTimer) { clearTimeout(toastTimer); toastTimer = null; }
      jumpToTarget(target);
    });
    toast.appendChild(jumpBtn);
  }

  document.body.appendChild(toast);
  toastTimer = setTimeout(() => {
    toast.remove();
    toastTimer = null;
  }, 4500);
}

function jumpToTarget(target) {
  if (!target) return;
  if (target.targetKind === 'bot') {
    const bot = target.bot || getBotBySessionId(target.sessionId, target.botId);
    const meta = bot
      ? {
          id: target.sessionId,
          name: bot.name || target.displayName,
          sessionKind: 'bot',
          botId: bot.id,
        }
      : {
          id: target.sessionId,
          name: target.displayName,
          sessionKind: target.botSubKind === 'temp' ? 'temp' : undefined,
        };
    openSessionInMainWindow(meta);
    return;
  }
  if (typeof dataSource.openTargetConversation === 'function') {
    dataSource.openTargetConversation(target.conv || target);
  }
}

async function executeForward({ source, target, note }) {
  if (target.targetKind === 'bot') {
    const payload = buildBotForwardPayload({
      source,
      target,
      note,
      defaultPrompt: t('forwardPicker.defaultBotPrompt'),
      makeReferenceFn: makeReference,
    });
    const clientMessageId = (typeof dataSource.newClientMsgId === 'function')
      ? dataSource.newClientMsgId()
      : `fwd-${Date.now()}`;
    const wireRefs = payload.refs.map((a) => ({
      refType: a.refType,
      id: a.id,
      source: a.source,
      anchor: a.anchor,
      meta: a.meta,
      display: a.display,
      ...(a.content ? { content: a.content } : {}),
    }));
    const chatEl = document.getElementById('chat');
    const chatWidth = chatEl ? Math.round(chatEl.clientWidth || 0) : 0;
    const ok = dispatchUserMessageFrames({
      sessionId: payload.sessionId,
      content: payload.content,
      clientMessageId,
      taskRefs: [],
      refs: wireRefs,
      wireAtts: [],
      chatWidth,
    });
    if (!ok) {
      throw new Error('WebSocket unavailable');
    }
    const ids = payload.refs.map((r) => r && r.source && r.source.messageId).filter(Boolean);
    if (ids.length) {
      window.dispatchEvent(new CustomEvent('fm-refs-sent', { detail: { messageIds: ids } }));
    }
    return;
  }

  const socialPayload = buildSocialForwardPayloads({ source, target, note });
  const msgIdGen = () => (typeof dataSource.newClientMsgId === 'function'
    ? dataSource.newClientMsgId()
    : `fwd-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`);

  if (target.targetKind === 'device') {
    const did = target.deviceId || (target.conv && target.conv.device && target.conv.device.deviceId);
    if (!did) throw new Error('Missing deviceId');
    for (const line of socialPayload.texts) {
      sendDeviceText(did, line);
    }
    return;
  }

  const attIds = socialPayload.attachmentIds;
  const texts = socialPayload.texts;
  if (texts.length === 0 && attIds.length === 0) {
    throw new Error('Empty forward payload');
  }

  // Send note first if present, then body (+ attachments on the primary message)
  if (texts.length === 0 && attIds.length > 0) {
    if (target.targetKind === 'group') {
      await api.sendGroupMessage(target.conversationId, '', attIds, msgIdGen());
    } else {
      await api.sendFriendMessage(target.friendUserId, '', attIds, msgIdGen());
    }
    return;
  }

  for (let i = 0; i < texts.length; i += 1) {
    const isLast = i === texts.length - 1;
    const msgAtts = isLast && attIds.length > 0 ? attIds : undefined;
    if (target.targetKind === 'group') {
      await api.sendGroupMessage(target.conversationId, texts[i], msgAtts, msgIdGen());
    } else {
      await api.sendFriendMessage(target.friendUserId, texts[i], msgAtts, msgIdGen());
    }
  }
}

export function closeForwardPicker() {
  if (!activePicker) return;
  if (activePicker.onKeyDown) {
    document.removeEventListener('keydown', activePicker.onKeyDown, true);
  }
  if (activePicker.overlay && activePicker.overlay.parentNode) {
    activePicker.overlay.remove();
  }
  activePicker = null;
}

/**
 * Open the WeChat-style "Select Chat" forward target picker.
 * @param {object} source
 * @param {string} source.kind - 'friend' | 'group' | 'device' | 'bot'
 * @param {string} [source.conversationId]
 * @param {string} [source.conversationName]
 * @param {string|number} [source.messageId]
 * @param {string} [source.senderId]
 * @param {string} [source.senderName]
 * @param {string} [source.friendNeblinkId]
 * @param {string} [source.direction]
 * @param {number} [source.createdAtMs]
 * @param {string} [source.date]
 * @param {string} [source.body]
 * @param {Array} [source.attachments]
 * @param {string} [source.sessionId]
 */
export async function openForwardPicker(source) {
  closeForwardPicker();

  // Ensure bot list is populated if empty
  try {
    await ensureBotsLoaded({ force: false, emitUpdate: false });
  } catch { /* non-fatal */ }

  const mobile = isMobileMode();
  const overlay = el('div', `nf-fwd-overlay${mobile ? ' is-mobile' : ''}`);
  overlay.dataset.testid = 'nf-forward-picker-overlay';

  const dialog = el('div', 'nf-fwd-dialog');
  dialog.setAttribute('role', 'dialog');
  dialog.setAttribute('aria-modal', 'true');
  dialog.setAttribute('aria-label', t('forwardPicker.title'));
  dialog.dataset.testid = 'nf-forward-picker';

  // Header: Cancel | Select Chat | spacer
  const header = el('div', 'nf-fwd-header');
  const cancelBtn = el('button', 'nf-fwd-header-cancel', t('forwardPicker.cancel'));
  cancelBtn.type = 'button';
  cancelBtn.dataset.testid = 'nf-forward-cancel';
  cancelBtn.addEventListener('click', () => closeForwardPicker());

  const titleEl = el('div', 'nf-fwd-header-title', t('forwardPicker.title'));
  const spacerEl = el('div', 'nf-fwd-header-spacer');
  header.append(cancelBtn, titleEl, spacerEl);
  dialog.appendChild(header);

  // Sticky Search Bar
  const searchWrap = el('div', 'nf-fwd-search-wrap');
  const searchBox = el('div', 'nf-fwd-search-box');
  const searchIcon = el('span', 'nf-fwd-search-icon');
  searchIcon.innerHTML = '<i data-lucide="search"></i>';
  const searchInput = document.createElement('input');
  searchInput.type = 'search';
  searchInput.className = 'nf-fwd-search-input';
  searchInput.placeholder = t('forwardPicker.searchPlaceholder');
  searchInput.setAttribute('aria-label', t('forwardPicker.searchPlaceholder'));
  searchInput.dataset.testid = 'nf-forward-search';
  const clearBtn = el('button', 'nf-fwd-search-clear');
  clearBtn.type = 'button';
  clearBtn.hidden = true;
  clearBtn.setAttribute('aria-label', t('forwardPicker.cancel'));
  clearBtn.innerHTML = '<i data-lucide="x"></i>';
  searchBox.append(searchIcon, searchInput, clearBtn);
  searchWrap.appendChild(searchBox);
  dialog.appendChild(searchWrap);

  // Scrollable List
  const listWrap = el('div', 'nf-fwd-list-wrap');
  listWrap.dataset.testid = 'nf-forward-list';
  dialog.appendChild(listWrap);

  overlay.appendChild(dialog);
  document.body.appendChild(overlay);
  createIconsIn(dialog);

  const conversations = typeof dataSource.getConversations === 'function'
    ? dataSource.getConversations()
    : [];
  const bots = getCachedBots();
  const sessions = Array.isArray(state.sessions) ? state.sessions : [];

  const allGroups = buildForwardTargets({
    conversations,
    bots,
    sessions,
    currentConvId: source && source.kind !== 'bot' ? source.conversationId : null,
    currentSessionId: source && source.kind === 'bot' ? source.sessionId : null,
  });

  let confirmBackdrop = null;

  const closeConfirm = () => {
    if (confirmBackdrop && confirmBackdrop.parentNode) {
      confirmBackdrop.remove();
    }
    confirmBackdrop = null;
  };

  const openConfirmCard = (target) => {
    closeConfirm();
    confirmBackdrop = el('div', 'nf-fwd-confirm-backdrop');
    confirmBackdrop.dataset.testid = 'nf-forward-confirm-backdrop';

    const card = el('div', 'nf-fwd-confirm-card');
    card.setAttribute('role', 'dialog');
    card.setAttribute('aria-modal', 'true');
    card.setAttribute('aria-label', t('forwardPicker.confirmTitle'));
    card.dataset.testid = 'nf-forward-confirm-card';

    const cardTitle = el('div', 'nf-fwd-confirm-title', t('forwardPicker.confirmTitle'));
    card.appendChild(cardTitle);

    const targetRow = el('div', 'nf-fwd-confirm-target');
    targetRow.appendChild(renderTargetAvatar(target, 38));
    const targetInfo = el('div', 'nf-fwd-confirm-target-info');
    targetInfo.appendChild(el('div', 'nf-fwd-confirm-target-name', target.displayName));
    targetInfo.appendChild(el('span', 'nf-fwd-kind-tag', kindBadgeFor(target)));
    targetRow.appendChild(targetInfo);
    card.appendChild(targetRow);

    const summaryText = buildSourcePreviewSummary(source, {
      attachmentImage: t('forwardPicker.attachmentImage'),
      attachmentFile: t('forwardPicker.attachmentFile'),
    });
    const previewBox = el('div', 'nf-fwd-confirm-preview', summaryText);
    previewBox.dataset.testid = 'nf-forward-preview';
    card.appendChild(previewBox);

    const noteInput = document.createElement('textarea');
    noteInput.className = 'nf-fwd-confirm-note';
    noteInput.rows = 2;
    noteInput.placeholder = t('forwardPicker.notePlaceholder');
    noteInput.setAttribute('aria-label', t('forwardPicker.notePlaceholder'));
    noteInput.dataset.testid = 'nf-forward-note';
    card.appendChild(noteInput);

    const errorEl = el('div', 'nf-fwd-confirm-error');
    errorEl.hidden = true;
    card.appendChild(errorEl);

    const actions = el('div', 'nf-fwd-confirm-actions');
    const cCancel = el('button', 'nf-fwd-btn-cancel', t('forwardPicker.cancel'));
    cCancel.type = 'button';
    cCancel.dataset.testid = 'nf-forward-confirm-cancel';
    cCancel.addEventListener('click', () => closeConfirm());

    const cSend = el('button', 'nf-fwd-btn-send', t('forwardPicker.send'));
    cSend.type = 'button';
    cSend.dataset.testid = 'nf-forward-confirm-send';
    cSend.addEventListener('click', async () => {
      cSend.disabled = true;
      cCancel.disabled = true;
      cSend.textContent = t('forwardPicker.sending');
      errorEl.hidden = true;
      try {
        await executeForward({ source, target, note: noteInput.value });
        closeConfirm();
        closeForwardPicker();
        showForwardToast({
          message: t('forwardPicker.sentSuccess', { name: target.displayName }),
          target,
        });
      } catch (err) {
        cSend.disabled = false;
        cCancel.disabled = false;
        cSend.textContent = t('forwardPicker.send');
        const errMsg = (err && err.message) ? err.message : 'Error';
        errorEl.textContent = t('forwardPicker.sentFailed', { error: errMsg });
        errorEl.hidden = false;
      }
    });

    actions.append(cCancel, cSend);
    card.appendChild(actions);

    confirmBackdrop.appendChild(card);
    confirmBackdrop.addEventListener('click', (e) => {
      if (e.target === confirmBackdrop) closeConfirm();
    });
    overlay.appendChild(confirmBackdrop);
    createIconsIn(card);
    noteInput.focus();
  };

  const renderList = () => {
    listWrap.innerHTML = '';
    const q = searchInput.value || '';
    clearBtn.hidden = !q.trim();
    const filtered = filterForwardTargets(allGroups, q);

    if (!filtered.length) {
      listWrap.appendChild(el('div', 'nf-fwd-empty', t('forwardPicker.empty')));
      return;
    }

    for (const group of filtered) {
      const section = el('div', 'nf-fwd-section');
      section.dataset.groupKey = group.key;
      section.appendChild(el('div', 'nf-fwd-section-title', groupLabelFor(group.key)));

      for (const item of group.items) {
        const row = el('button', 'nf-fwd-item');
        row.type = 'button';
        row.dataset.testid = `nf-forward-item-${item.targetKind}`;
        row.dataset.targetId = item.id;

        const av = renderTargetAvatar(item, 36);
        row.appendChild(av);

        const mid = el('div', 'nf-fwd-item-mid');
        const nameRow = el('div', 'nf-fwd-item-name-row');
        nameRow.appendChild(el('span', 'nf-fwd-item-name', item.displayName));
        if (group.key === 'recent' || item.targetKind === 'bot') {
          nameRow.appendChild(el('span', 'nf-fwd-kind-tag', kindBadgeFor(item)));
        }
        mid.appendChild(nameRow);
        if (item.subtitle && item.subtitle !== item.displayName) {
          mid.appendChild(el('div', 'nf-fwd-item-sub', item.subtitle));
        }
        row.appendChild(mid);

        const chev = el('span', 'nf-fwd-item-chev');
        chev.innerHTML = '<i data-lucide="chevron-right"></i>';
        row.appendChild(chev);

        row.addEventListener('click', () => openConfirmCard(item));
        section.appendChild(row);
      }

      listWrap.appendChild(section);
    }
    createIconsIn(listWrap);
  };

  searchInput.addEventListener('input', renderList);
  clearBtn.addEventListener('click', () => {
    searchInput.value = '';
    renderList();
    searchInput.focus();
  });

  overlay.addEventListener('click', (e) => {
    if (e.target === overlay && !confirmBackdrop) {
      closeForwardPicker();
    }
  });

  const onKeyDown = (e) => {
    if (e.key === 'Escape') {
      e.preventDefault();
      e.stopPropagation();
      if (confirmBackdrop) {
        closeConfirm();
      } else {
        closeForwardPicker();
      }
    }
  };
  document.addEventListener('keydown', onKeyDown, true);

  activePicker = { overlay, onKeyDown };
  renderList();
  if (!mobile) searchInput.focus();
}
