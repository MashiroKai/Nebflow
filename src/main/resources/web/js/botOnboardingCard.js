// botOnboardingCard.js — Phase 4 discrete pop-in onboarding cards for the default Bot.
// Renders:
//   1. `botOnboardingProfile`: Bot avatar upload/crop, Bot name, User call-name (User.md)
//   2. `botOnboardingModel`: Model configuration status + jump to Settings model/provider section

import { authHeaders } from './flowHelpers.js';
import state from './state.js';
import { EVENTS, emit } from './events.js';
import { key } from './branding.js';

export const PROFILE_CARD_PREFIX = '___BOT_ONBOARDING_PROFILE___';
export const MODEL_CARD_PREFIX = '___BOT_ONBOARDING_MODEL___';

let cachedStatusPromise = null;
let cachedStatus = null;

export function isBotOnboardingMarker(text) {
  if (typeof text !== 'string') return false;
  return text.startsWith(PROFILE_CARD_PREFIX) || text.startsWith(MODEL_CARD_PREFIX);
}

export function invalidateOnboardingStatusCache() {
  cachedStatusPromise = null;
  cachedStatus = null;
}

async function fetchOnboardingStatus(force = false) {
  if (!force && cachedStatus) return cachedStatus;
  if (!force && cachedStatusPromise) return cachedStatusPromise;
  cachedStatusPromise = (async () => {
    try {
      const res = await fetch('/api/onboarding/v2', {
        method: 'GET',
        credentials: 'same-origin',
        headers: authHeaders(),
      });
      if (!res.ok) return null;
      const data = await res.json();
      cachedStatus = data;
      return data;
    } catch {
      return null;
    }
  })();
  return cachedStatusPromise;
}

async function fetchBotById(botId) {
  if (!botId) return null;
  try {
    const res = await fetch(`/api/bots/${encodeURIComponent(botId)}`, {
      method: 'GET',
      credentials: 'same-origin',
      headers: authHeaders(),
    });
    if (!res.ok) return null;
    const data = await res.json();
    return data && data.bot ? data.bot : null;
  } catch {
    return null;
  }
}

async function cropSquareAvatarDataUrl(file) {
  const rawUrl = await new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result || ''));
    reader.onerror = () => reject(reader.error || new Error('read failed'));
    reader.readAsDataURL(file);
  });
  const img = await new Promise((resolve, reject) => {
    const el = new Image();
    el.onload = () => resolve(el);
    el.onerror = () => reject(new Error('invalid image'));
    el.src = rawUrl;
  });
  const size = 256;
  const canvas = document.createElement('canvas');
  canvas.width = size;
  canvas.height = size;
  const ctx = canvas.getContext('2d');
  if (!ctx) return rawUrl;
  const side = Math.min(img.width, img.height);
  const sx = Math.floor((img.width - side) / 2);
  const sy = Math.floor((img.height - side) / 2);
  ctx.drawImage(img, sx, sy, side, side, 0, 0, size, size);
  return canvas.toDataURL('image/jpeg', 0.86);
}

function isModelConfiguredFromState(status) {
  const providers = state.parsedConfig && state.parsedConfig.llm && state.parsedConfig.llm.providers;
  if (providers && typeof providers === 'object' && Object.keys(providers).length > 0) {
    return true;
  }
  return !!(status && status.configured);
}

function updateAvatarPreviewEl(previewEl, bot) {
  previewEl.replaceChildren();
  if (bot && bot.avatarUrl) {
    const img = document.createElement('img');
    const sep = bot.avatarUrl.includes('?') ? '&' : '?';
    img.src = `${bot.avatarUrl}${sep}v=${encodeURIComponent(String(bot.updatedAt || Date.now()))}`;
    img.alt = bot.name || 'Bot';
    previewEl.appendChild(img);
    return;
  }
  const fallback = document.createElement('span');
  fallback.className = 'nf-bot-ob-avatar-glyph';
  fallback.textContent = (bot && bot.name ? bot.name.trim().slice(0, 1) : 'S').toUpperCase();
  previewEl.appendChild(fallback);
}

function parseMarkerPayload(text, prefix) {
  try {
    return JSON.parse(text.slice(prefix.length)) || {};
  } catch {
    return {};
  }
}

function renderProfileCard(container, payload) {
  const card = document.createElement('div');
  card.className = 'nf-bot-ob-card nf-bot-ob-profile-card';
  card.dataset.cardType = 'botOnboardingProfile';

  const header = document.createElement('div');
  header.className = 'nf-bot-ob-header';
  const title = document.createElement('div');
  title.className = 'nf-bot-ob-title';
  title.textContent = '认识一下 · 形象与称呼';
  const badge = document.createElement('span');
  badge.className = 'nf-bot-ob-badge';
  badge.textContent = '基础设置';
  header.append(title, badge);
  card.appendChild(header);

  // Avatar row
  const avatarRow = document.createElement('div');
  avatarRow.className = 'nf-bot-ob-avatar-row';
  const avatarBtn = document.createElement('button');
  avatarBtn.type = 'button';
  avatarBtn.className = 'nf-bot-ob-avatar-btn';
  avatarBtn.title = '点击上传并裁剪 Bot 头像';
  avatarBtn.setAttribute('aria-label', '上传 Bot 头像');

  const avatarHintWrap = document.createElement('div');
  avatarHintWrap.className = 'nf-bot-ob-avatar-meta';
  const avatarLabel = document.createElement('div');
  avatarLabel.className = 'nf-bot-ob-avatar-label';
  avatarLabel.textContent = '默认 Bot 头像';
  const avatarAction = document.createElement('button');
  avatarAction.type = 'button';
  avatarAction.className = 'nf-bot-ob-upload-btn';
  avatarAction.textContent = '上传头像';
  avatarHintWrap.append(avatarLabel, avatarAction);

  const fileInput = document.createElement('input');
  fileInput.type = 'file';
  fileInput.accept = 'image/*';
  fileInput.hidden = true;

  avatarRow.append(avatarBtn, avatarHintWrap, fileInput);
  card.appendChild(avatarRow);

  // Fields
  const fields = document.createElement('div');
  fields.className = 'nf-bot-ob-fields';

  const botNameWrap = document.createElement('label');
  botNameWrap.className = 'nf-bot-ob-field';
  const botNameLbl = document.createElement('span');
  botNameLbl.className = 'nf-bot-ob-field-label';
  botNameLbl.textContent = '给 Bot 起个名字';
  const botNameInput = document.createElement('input');
  botNameInput.type = 'text';
  botNameInput.className = 'nf-bot-ob-input';
  botNameInput.placeholder = '例如：Stand、小助手、Jarvis';
  botNameInput.maxLength = 40;
  botNameInput.value = payload.botName || 'Stand';
  botNameWrap.append(botNameLbl, botNameInput);

  const userNameWrap = document.createElement('label');
  userNameWrap.className = 'nf-bot-ob-field';
  const userNameLbl = document.createElement('span');
  userNameLbl.className = 'nf-bot-ob-field-label';
  userNameLbl.textContent = '我该如何称呼你';
  const userNameInput = document.createElement('input');
  userNameInput.type = 'text';
  userNameInput.className = 'nf-bot-ob-input';
  userNameInput.placeholder = '例如：Kai、老板、你的昵称';
  userNameInput.maxLength = 40;
  userNameWrap.append(userNameLbl, userNameInput);

  fields.append(botNameWrap, userNameWrap);
  card.appendChild(fields);

  const statusMsg = document.createElement('div');
  statusMsg.className = 'nf-bot-ob-status-msg';
  card.appendChild(statusMsg);

  const receiptEl = document.createElement('div');
  receiptEl.className = 'nf-bot-ob-receipt';
  receiptEl.hidden = true;
  card.appendChild(receiptEl);

  const actions = document.createElement('div');
  actions.className = 'nf-bot-ob-actions';
  const saveBtn = document.createElement('button');
  saveBtn.type = 'button';
  saveBtn.className = 'nf-bot-ob-primary-btn';
  saveBtn.textContent = '保存设置';
  actions.appendChild(saveBtn);
  card.appendChild(actions);

  let currentBotId = payload.botId || 'bot-default';
  let currentBot = { id: currentBotId, name: botNameInput.value };
  updateAvatarPreviewEl(avatarBtn, currentBot);

  const applySavedReceipt = (botName, userName) => {
    card.classList.add('is-saved');
    badge.textContent = '已保存';
    badge.classList.add('is-done');
    fields.hidden = true;
    actions.hidden = true;
    avatarAction.hidden = true;
    avatarBtn.disabled = true;
    receiptEl.hidden = false;
    receiptEl.replaceChildren();

    const line1 = document.createElement('div');
    line1.className = 'nf-bot-ob-receipt-row';
    line1.textContent = `Bot 名称：${botName || 'Stand'}`;
    const line2 = document.createElement('div');
    line2.className = 'nf-bot-ob-receipt-row';
    line2.textContent = userName ? `你的称呼：${userName}` : '你的称呼：未填写';
    receiptEl.append(line1, line2);
  };

  const triggerUpload = () => {
    if (card.classList.contains('is-saved')) return;
    fileInput.click();
  };
  avatarBtn.addEventListener('click', triggerUpload);
  avatarAction.addEventListener('click', triggerUpload);

  fileInput.addEventListener('change', async () => {
    const file = fileInput.files && fileInput.files[0];
    fileInput.value = '';
    if (!file) return;
    statusMsg.textContent = '正在处理并上传头像…';
    statusMsg.classList.remove('is-error');
    try {
      const dataUrl = await cropSquareAvatarDataUrl(file);
      const res = await fetch(`/api/bots/${encodeURIComponent(currentBotId)}/avatar`, {
        method: 'PUT',
        credentials: 'same-origin',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ dataUrl }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok || !data.bot) {
        throw new Error(data.error || `HTTP ${res.status}`);
      }
      currentBot = data.bot;
      updateAvatarPreviewEl(avatarBtn, currentBot);
      statusMsg.textContent = '头像已更新并生效';
      emit(window, EVENTS.BOT_LIST_CHANGED, { bot: currentBot });
    } catch (err) {
      statusMsg.textContent = err?.message || '头像上传失败';
      statusMsg.classList.add('is-error');
    }
  });

  saveBtn.addEventListener('click', async () => {
    const botName = botNameInput.value.trim();
    const userName = userNameInput.value.trim();
    if (!botName) {
      statusMsg.textContent = '请先填写 Bot 名称';
      statusMsg.classList.add('is-error');
      botNameInput.focus();
      return;
    }
    statusMsg.textContent = '';
    statusMsg.classList.remove('is-error');
    saveBtn.disabled = true;
    saveBtn.textContent = '保存中…';
    try {
      const res = await fetch('/api/onboarding/v2/profile', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({
          botId: currentBotId,
          botName,
          userName,
        }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok || !data.ok) {
        throw new Error(data.error || `HTTP ${res.status}`);
      }
      invalidateOnboardingStatusCache();
      if (data.bot) {
        currentBot = data.bot;
        updateAvatarPreviewEl(avatarBtn, currentBot);
        emit(window, EVENTS.BOT_LIST_CHANGED, { bot: currentBot });
      }
      applySavedReceipt(botName, data.userName || userName);
    } catch (err) {
      statusMsg.textContent = err?.message || '保存失败，请重试';
      statusMsg.classList.add('is-error');
      saveBtn.disabled = false;
      saveBtn.textContent = '保存设置';
    }
  });

  // Hydrate live state from backend
  void Promise.all([fetchOnboardingStatus(), fetchBotById(currentBotId)]).then(([st, bot]) => {
    if (bot) {
      currentBot = bot;
      currentBotId = bot.id;
      if (bot.name) botNameInput.value = bot.name;
      updateAvatarPreviewEl(avatarBtn, currentBot);
    }
    if (st) {
      if (st.userName) userNameInput.value = st.userName;
      if (st.profileSaved) {
        applySavedReceipt((bot && bot.name) || st.botName || botNameInput.value, st.userName || '');
      }
    }
  });

  container.appendChild(card);
}

function renderModelCard(container) {
  const card = document.createElement('div');
  card.className = 'nf-bot-ob-card nf-bot-ob-model-card';
  card.dataset.cardType = 'botOnboardingModel';

  const header = document.createElement('div');
  header.className = 'nf-bot-ob-header';
  const title = document.createElement('div');
  title.className = 'nf-bot-ob-title';
  title.textContent = '模型配置';
  const badge = document.createElement('span');
  badge.className = 'nf-bot-ob-badge';
  header.append(title, badge);
  card.appendChild(header);

  const desc = document.createElement('div');
  desc.className = 'nf-bot-ob-model-desc';
  card.appendChild(desc);

  const actions = document.createElement('div');
  actions.className = 'nf-bot-ob-actions';
  const jumpBtn = document.createElement('button');
  jumpBtn.type = 'button';
  jumpBtn.className = 'nf-bot-ob-primary-btn';
  jumpBtn.addEventListener('click', () => {
    window.dispatchEvent(new CustomEvent('nf:open-settings-models'));
  });
  actions.appendChild(jumpBtn);
  card.appendChild(actions);

  const applyModelState = (configured) => {
    card.classList.toggle('is-configured', configured);
    badge.classList.toggle('is-done', configured);
    if (configured) {
      badge.textContent = '已配置';
      desc.textContent = '当前已检测到可用模型服务商，你可以随时开始对话，或前往设置页管理模型。';
      jumpBtn.textContent = '查看模型设置';
      jumpBtn.classList.add('is-secondary');
    } else {
      badge.textContent = '待配置';
      desc.textContent = '开始智能对话前，请前往设置页配置至少一个可用的模型服务商。';
      jumpBtn.textContent = '去配置模型';
      jumpBtn.classList.remove('is-secondary');
    }
  };

  applyModelState(isModelConfiguredFromState(cachedStatus));
  void fetchOnboardingStatus().then((st) => {
    applyModelState(isModelConfiguredFromState(st));
  });

  const onConfigUpdated = () => {
    if (!card.isConnected) {
      window.removeEventListener('nf:config-updated', onConfigUpdated);
      return;
    }
    invalidateOnboardingStatusCache();
    applyModelState(isModelConfiguredFromState(null));
  };
  window.addEventListener('nf:config-updated', onConfigUpdated);

  container.appendChild(card);
}

export function renderBotOnboardingMessage(container, text) {
  if (typeof text !== 'string') return false;
  if (text.startsWith(PROFILE_CARD_PREFIX)) {
    const payload = parseMarkerPayload(text, PROFILE_CARD_PREFIX);
    renderProfileCard(container, payload);
    return true;
  }
  if (text.startsWith(MODEL_CARD_PREFIX)) {
    renderModelCard(container);
    return true;
  }
  return false;
}

/**
 * Apply staggered discrete pop-in animation on first view of the onboarding
 * rows (non-streaming: whole bubbles pop in sequentially, never re-animated on
 * subsequent refreshes).
 */
export function applyDiscreteOnboardingPop(chatEl, sessionId) {
  if (!chatEl || !sessionId) return;
  const storageKey = key(`obV2Popped:${sessionId}`);
  try {
    if (localStorage.getItem(storageKey) === '1') return;
  } catch {}
  const obCards = chatEl.querySelectorAll('[data-card-type="botOnboardingProfile"], [data-card-type="botOnboardingModel"]');
  if (!obCards.length) return;
  const rows = [];
  const profileRow = obCards[0]?.closest('.row.ai');
  if (profileRow) {
    const prevRow = profileRow.previousElementSibling;
    if (prevRow && prevRow.classList.contains('row') && prevRow.classList.contains('ai')) {
      rows.push(prevRow);
    }
    rows.push(profileRow);
  }
  const modelRow = obCards[1]?.closest('.row.ai');
  if (modelRow && modelRow !== profileRow) rows.push(modelRow);

  rows.forEach((row, idx) => {
    row.classList.add('ob-discrete-pop');
    row.style.animationDelay = `${idx * 280}ms`;
  });
  try {
    localStorage.setItem(storageKey, '1');
  } catch {}
}
