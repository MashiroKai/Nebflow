import { authHeaders } from './flowHelpers.js';
import state, { uiBridge } from './state.js';
import { sendWs, onMessage } from './ws.js';
import { resetChatForActiveSession, saveInputDraft, restoreInputDraft } from './sidebar.js';
import { chatViews } from './chatView.js';
import { saveSessionScrollState, evictSessionHistoryCache } from './chat/sessionHistoryCache.js';
import { EVENTS, emit } from './events.js';
import { clearBotUnread, getBotSessionUnreadCount } from './botUnread.js';
import { captureMainUnreadOnOpen } from './utils.js';
import { key } from './branding.js';
import { appendDeviceRouteQuery, deviceScopedKey } from './deviceScope.js';
import { getCacheAccount } from './fmMessageCache.js';
import { readRoster, writeRoster, isLocalStoreEnabled } from './localStore.js';
// 发布隐藏开关（bot-release-hide 批）：封存判据唯一真源，本文件只读不另立（见
// featureFlags.js:botEnabled）。封存时 **入口不挂**、渲染腿整支不动（零删除）。
import { botEnabled } from './featureFlags.js';
import { createPlusIcon } from './components/createFab.js';
import { createMdDocToggle } from './components/mdDocToggle.js';
import { setHtmlTree } from './dom.js';
import { createIconsIn } from './utils.js';
import { buildPanelPageHeader, mountCornerFabs } from './mobile/panelHeader.js';
import { createStandSelect, placeStandPopover } from './components/standSelect.js';
import { createUiButton, createUiCloseButton, createUiPillGroup } from './uiKit.js';
import { syncSelectFace } from './dropdown.js';
import { convItemKey, isConvPinnedLocal, setConvPinnedLocal } from './components/convSwipeActions.js';
import { createToggle, setToggleState, setToggleBusy } from './toggle.js';
import { setConversationPinned } from './friendsApi.js';
import { registerOverlayBack } from './gesture/backSwipe.js';
import { t } from './i18n.js';
import {
  PIXEL_GRID_SIZE,
  PIXEL_PALETTE_PRESETS,
  createEmptyPixelGrid,
  avatarToPixelGrid,
  pixelGridToBotAvatar,
  generateRandomPixelGrid,
  exportPixelGridToPngDataUrl,
} from './botPixelAvatar.js';

let botReturnBound = false;
let botFabConfigBound = false;

export const BOT_AVATAR_COLORS = [
  'var(--bot-palette-0)',
  'var(--bot-palette-1)',
  'var(--bot-palette-2)',
  'var(--bot-palette-3)',
  'var(--bot-palette-4)',
  'var(--bot-palette-5)',
];

// 2026-12-07 设计批 v2：预设 4 案（单色描边）→ 12 案（多色像素生灵，对齐用户预设画风）。
// 数据：pattern 每字符为调色板索引（'0'=透明，'1'=墨色五官，'2'+=体色/点缀），
// palette[0] 恒为墨色；旧单色 Bot（'0'/'1' + color、无 palette）由渲染器回退兼容。
// 设计说明与预览：vault docs/20261207_bot-avatar-set/（分支 design/bot-avatar-set-20261207）。
export const BOT_AVATAR_PRESETS = [
  // B01 小鸡（新建 Bot 默认案）
  {
    palette: ['#111827', '#FACC15', '#F97316'],
    pattern: [
      '0002000',
      '0022200',
      '0222220',
      '2212122',
      '2223222',
      '0222220',
      '0300030',
    ],
  },
  // B02 小猪
  {
    palette: ['#111827', '#F9A8D4', '#EC4899'],
    pattern: [
      '2000002',
      '2222222',
      '2212122',
      '2222222',
      '2233322',
      '0222220',
      '0022200',
    ],
  },
  // B03 小熊
  {
    palette: ['#111827', '#92603A', '#E8C9A0'],
    pattern: [
      '2000002',
      '2222222',
      '2212122',
      '2233322',
      '2231322',
      '0222220',
      '0022200',
    ],
  },
  // B04 猫头鹰
  {
    palette: ['#111827', '#8B5E3C', '#FCEBCF', '#F97316'],
    pattern: [
      '2000002',
      '2222222',
      '2333332',
      '2313132',
      '2333332',
      '2224222',
      '0222220',
    ],
  },
  // B05 绵羊
  {
    palette: ['#111827', '#E5E7EB', '#D9B382'],
    pattern: [
      '0222220',
      '2222222',
      '2333332',
      '2313132',
      '2333332',
      '0222220',
      '0100010',
    ],
  },
  // B06 蝴蝶
  {
    palette: ['#111827', '#EC4899', '#F9A8D4'],
    pattern: [
      '0100010',
      '0011100',
      '3334333',
      '3334333',
      '0331330',
      '0031300',
      '0000000',
    ],
  },
  // B07 小鼠
  {
    palette: ['#111827', '#9CA3AF', '#F9A8D4'],
    pattern: [
      '0300030',
      '0222220',
      '2212122',
      '2222222',
      '0223220',
      '0022203',
      '0000000',
    ],
  },
  // B08 外星人
  {
    palette: ['#111827', '#4ADE80'],
    pattern: [
      '0200020',
      '0022200',
      '0222220',
      '2112112',
      '2222222',
      '0222220',
      '0022200',
    ],
  },
  // B09 宇航员
  {
    palette: ['#111827', '#E5E7EB', '#38BDF8'],
    pattern: [
      '0222220',
      '2222222',
      '2233322',
      '2233322',
      '2222222',
      '0222220',
      '0022200',
    ],
  },
  // B10 史莱姆
  {
    palette: ['#111827', '#60A5FA', '#93C5FD'],
    pattern: [
      '0022200',
      '0232220',
      '2222222',
      '2112122',
      '2211122',
      '2222222',
      '2222222',
    ],
  },
  // B11 云朵
  {
    palette: ['#111827', '#BFDBFE'],
    pattern: [
      '0220220',
      '2222222',
      '2222222',
      '2212122',
      '2221222',
      '0222220',
      '0000000',
    ],
  },
  // B12 南瓜
  {
    palette: ['#111827', '#F97316', '#16A34A'],
    pattern: [
      '0003000',
      '0222220',
      '2222222',
      '2212122',
      '2222222',
      '2211122',
      '0222220',
    ],
  },
];

function normalizePattern(pattern) {
  if (Array.isArray(pattern) && pattern.length >= 1 && pattern.length <= 16) return pattern;
  return BOT_AVATAR_PRESETS[0].pattern;
}

/** palette 白名单清洗：非空字符串、截断 9 色（与后端 Decoder 同规）。 */
function normalizePalette(palette) {
  return Array.isArray(palette)
    ? palette.filter((c) => typeof c === 'string' && c.trim()).slice(0, 9)
    : [];
}

export function renderBotAvatarSvg(avatar, size = 36) {
  const color = (avatar && avatar.color) || BOT_AVATAR_COLORS[0];
  const pattern = normalizePattern(avatar && avatar.pattern);
  const gridSize = pattern.length;
  const viewBoxSize = gridSize + 4;
  // 多色：digit '1'..'9' → palette[N-1]；旧单色（无 palette）→ color（'1'）。
  const pal = normalizePalette(avatar && avatar.palette);
  const fillOf = (ch) => (pal.length ? pal[Number(ch) - 1] || color : color);
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', `0 0 ${viewBoxSize} ${viewBoxSize}`);
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('aria-hidden', 'true');
  svg.classList.add('bot-avatar-svg');

  for (let r = 0; r < gridSize; r++) {
    const row = String(pattern[r] || '');
    for (let c = 0; c < gridSize; c++) {
      const ch = row[c];
      if (ch >= '1' && ch <= '9') {
        const px = document.createElementNS(svgNS, 'rect');
        px.setAttribute('x', String(c + 2));
        px.setAttribute('y', String(r + 2));
        px.setAttribute('width', '1');
        px.setAttribute('height', '1');
        px.setAttribute('rx', '0.18');
        px.setAttribute('fill', fillOf(ch));
        svg.appendChild(px);
      }
    }
  }
  return svg;
}

export function renderBotAvatarNode(botOrAvatar, size = 36) {
  const rawUrl = botOrAvatar && typeof botOrAvatar.avatarUrl === 'string' ? botOrAvatar.avatarUrl.trim() : '';
  const avatarObj = botOrAvatar && botOrAvatar.avatar ? botOrAvatar.avatar : botOrAvatar;
  if (rawUrl) {
    const ver = botOrAvatar && botOrAvatar.updatedAt ? String(botOrAvatar.updatedAt) : '';
    let src = rawUrl;
    if (ver && src.startsWith('/api/bots/') && !src.includes('v=')) {
      src += (src.includes('?') ? '&' : '?') + 'v=' + encodeURIComponent(ver);
    }
    if (src.startsWith('/api/')) src = appendDeviceRouteQuery(src);
    const img = document.createElement('img');
    img.className = 'bot-avatar-img';
    img.src = src;
    img.alt = (botOrAvatar && botOrAvatar.name) ? String(botOrAvatar.name) : 'Bot';
    img.width = size;
    img.height = size;
    img.style.width = `${size}px`;
    img.style.height = `${size}px`;
    img.style.borderRadius = '50%';
    img.style.objectFit = 'cover';
    img.style.aspectRatio = '1 / 1';
    img.style.display = 'block';
    img.style.flexShrink = '0';
    img.draggable = false;
    img.addEventListener('error', () => {
      const fallback = renderBotAvatarSvg(avatarObj, size);
      img.replaceWith(fallback);
    }, { once: true });
    return img;
  }
  return renderBotAvatarSvg(avatarObj, size);
}

function apiHeaders(json = false) {
  const h = { ...authHeaders() };
  if (json) h['Content-Type'] = 'application/json';
  return h;
}

export async function fetchBots() {
  const res = await fetch('/api/bots', {
    method: 'GET',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const data = await res.json();
  return Array.isArray(data.bots) ? data.bots : [];
}

export async function createBot({ name, avatar, avatarDataUrl = undefined, intro, plugins = [], projectIds = [], modelRef = null }) {
  /** @type {Record<string, any>} */
  const payload = { name, avatar, intro, plugins, projectIds, modelRef: modelRef || null };
  if (typeof avatarDataUrl === 'string' && avatarDataUrl.trim()) {
    payload.avatarDataUrl = avatarDataUrl.trim();
  }
  const res = await fetch('/api/bots', {
    method: 'POST',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify(payload),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data.bot;
}

export async function updateBot(id, opts = {}) {
  const { name, avatar, avatarUrl, avatarDataUrl, intro, plugins, projectIds, modelRef } = opts;
  /** @type {Record<string, any>} */
  const payload = {};
  if (name !== undefined) payload.name = name;
  if (avatar !== undefined) payload.avatar = avatar;
  if (avatarUrl !== undefined) payload.avatarUrl = avatarUrl;
  if (avatarDataUrl !== undefined) payload.avatarDataUrl = avatarDataUrl;
  if (intro !== undefined) payload.intro = intro;
  if (plugins !== undefined) payload.plugins = plugins;
  if (projectIds !== undefined) payload.projectIds = projectIds;
  if (modelRef !== undefined) payload.modelRef = modelRef || null;
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}`, {
    method: 'PUT',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify(payload),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data.bot;
}

export async function fetchBotFeishu(botId) {
  const res = await fetch(`/api/bots/${encodeURIComponent(botId)}/feishu`, {
    method: 'GET',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function beginBotFeishuScan(botId) {
  const res = await fetch(`/api/bots/${encodeURIComponent(botId)}/feishu/scan-bind/begin`, {
    method: 'POST',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function fetchBotFeishuScanStatus(botId, scanId) {
  const res = await fetch(
    `/api/bots/${encodeURIComponent(botId)}/feishu/scan-bind/status?scanId=${encodeURIComponent(scanId)}`,
    {
      method: 'GET',
      credentials: 'same-origin',
      headers: apiHeaders(false),
    }
  );
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function unbindBotFeishu(botId) {
  const res = await fetch(`/api/bots/${encodeURIComponent(botId)}/feishu`, {
    method: 'DELETE',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

/** @type {Promise<void>|null} */
let botQrVendorPromise = null;
function ensureBotVendorQr() {
  const w = /** @type {any} */ (window);
  if (typeof w.qrcode === 'function') return Promise.resolve();
  if (!botQrVendorPromise) {
    botQrVendorPromise = new Promise((resolve, reject) => {
      const script = document.createElement('script');
      script.src = '/vendor/qrcode.js';
      script.onload = () => resolve();
      script.onerror = () => {
        botQrVendorPromise = null;
        reject(new Error('vendor qrcode.js load failed'));
      };
      document.head.appendChild(script);
    });
  }
  return botQrVendorPromise;
}

function renderBotQrFallback(container, url) {
  const note = document.createElement('div');
  note.className = 'social-scan-fallback';
  note.textContent = '请使用飞书打开以下链接完成绑定：';
  const link = document.createElement('a');
  link.href = url;
  link.target = '_blank';
  link.rel = 'noopener noreferrer';
  link.textContent = url;
  container.replaceChildren(note, link);
}

function drawBotQr(container, url) {
  const qrFactory = /** @type {any} */ (window).qrcode;
  if (typeof qrFactory !== 'function') {
    renderBotQrFallback(container, url);
    return;
  }
  const qr = qrFactory(0, 'M');
  qr.addData(url);
  qr.make();
  const count = qr.getModuleCount();
  const cell = 5;
  const quiet = 4 * cell;
  const canvas = document.createElement('canvas');
  canvas.className = 'social-scan-canvas';
  canvas.width = count * cell + quiet * 2;
  canvas.height = count * cell + quiet * 2;
  const ctx = canvas.getContext('2d');
  if (!ctx) {
    renderBotQrFallback(container, url);
    return;
  }
  ctx.fillStyle = '#ffffff';
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.fillStyle = '#1b1e26';
  for (let r = 0; r < count; r++) {
    for (let c = 0; c < count; c++) {
      if (qr.isDark(r, c)) ctx.fillRect(quiet + c * cell, quiet + r * cell, cell, cell);
    }
  }
  container.replaceChildren(canvas);
}

function renderBotFeishuQr(container, url) {
  const w = /** @type {any} */ (window);
  if (typeof w.qrcode !== 'function') {
    ensureBotVendorQr()
      .then(() => {
        if (container.isConnected) drawBotQr(container, url);
      })
      .catch(() => {
        if (container.isConnected) renderBotQrFallback(container, url);
      });
    return;
  }
  drawBotQr(container, url);
}

export async function fetchAvailableProjects() {
  try {
    const res = await fetch('/api/projects', {
      method: 'GET',
      credentials: 'same-origin',
      headers: apiHeaders(false),
    });
    if (!res.ok) return [];
    const data = await res.json();
    return Array.isArray(data.projects) ? data.projects : [];
  } catch {
    return [];
  }
}

export async function fetchBotProfile(id) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}/profile`, {
    method: 'GET',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function saveBotProfile(id, { name, soul, intro, projectIds, plugins, modelRef, subagentModelRef }) {
  /** @type {Record<string, any>} */
  const payload = { name, soul };
  if (intro !== undefined) payload.intro = intro;
  if (projectIds !== undefined) payload.projectIds = projectIds;
  if (plugins !== undefined) payload.plugins = plugins;
  if (modelRef !== undefined) payload.modelRef = modelRef || null;
  if (subagentModelRef !== undefined) payload.subagentModelRef = subagentModelRef || null;
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}/profile`, {
    method: 'PUT',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify(payload),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function uploadBotAvatar(id, dataUrl) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}/avatar`, {
    method: 'PUT',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify({ dataUrl }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function deleteBotAvatar(id) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}/avatar`, {
    method: 'DELETE',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function fetchAvailableModels() {
  try {
    const res = await fetch('/api/models', {
      method: 'GET',
      credentials: 'same-origin',
      headers: apiHeaders(false),
    });
    if (!res.ok) return [];
    const data = await res.json();
    return Array.isArray(data.models) ? data.models : [];
  } catch {
    return [];
  }
}

export async function fetchAvailablePlugins() {
  try {
    const res = await fetch('/api/plugins?type=bot', {
      method: 'GET',
      credentials: 'same-origin',
      headers: apiHeaders(false),
    });
    if (!res.ok) return [];
    const data = await res.json();
    const list = Array.isArray(data.plugins) ? data.plugins : [];
    return list.filter((p) => p && p.type === 'bot');
  } catch {
    return [];
  }
}

export async function deleteBot(id) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}`, {
    method: 'DELETE',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.json();
}

/**
 * Clear a resident Bot's chat history & conversation context without deleting
 * the Bot config, Soul.md, avatar, plugins, or project bindings.
 */
export async function clearBotSessionHistory(sessionMeta) {
  const sid = typeof sessionMeta === 'string' ? sessionMeta : (sessionMeta && sessionMeta.id);
  if (!sid) throw new Error('Missing bot session id');
  const bot = getBotBySessionId(sid, typeof sessionMeta === 'object' ? sessionMeta?.botId : null);
  const url = bot && bot.id
    ? `/api/bots/${encodeURIComponent(bot.id)}/clear-history`
    : `/api/sessions/${encodeURIComponent(sid)}/messages`;
  const method = bot && bot.id ? 'POST' : 'DELETE';
  const res = await fetch(url, {
    method,
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const data = await res.json().catch(() => ({ ok: true }));
  clearBotUnread(sid);
  evictSessionHistoryCache(sid);
  if (Array.isArray(state.sessions)) {
    state.sessions = state.sessions.map((s) => (
      s && s.id === sid
        ? { ...s, lastPreview: '', lastMessageAt: 0, hasUnread: false }
        : s
    ));
  }
  if (state.activeSessionId === sid) {
    resetChatForActiveSession();
    syncMainSessionChrome();
  }
  return data;
}

/**
 * Delete a temporary session and its messages, safely returning to main session
 * if the deleted session was currently active.
 */
export async function deleteTempSession(sessionId) {
  if (!sessionId) throw new Error('Missing temp session id');
  const res = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}`, {
    method: 'DELETE',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const data = await res.json().catch(() => ({ deleted: true }));
  clearBotUnread(sessionId);
  if (Array.isArray(state.sessions)) {
    state.sessions = state.sessions.filter((s) => !(s && s.id === sessionId));
  }
  if (state.activeSessionId === sessionId) {
    returnToMainSession();
  }
  return data;
}

function syncBotSessionModelState(bot) {
  if (!bot || !bot.id) return;
  const sid = bot.sessionId || `bot-sess-${bot.id}`;
  const nextRef = typeof bot.modelRef === 'string' ? bot.modelRef.trim() : '';
  state.botModelDefaults ||= {};
  const prevRef = state.botModelDefaults[sid] || '';
  state.botModelDefaults[sid] = nextRef;
  if (state.sessionModelInfo && state.sessionModelInfo[sid] && state.sessionModelInfo[sid].model) {
    if (!nextRef || (prevRef && prevRef !== nextRef) || state.sessionModelInfo[sid].model !== nextRef) {
      delete state.sessionModelInfo[sid].model;
    }
  }
}

export function syncBotModelInCache(sessionId, modelRef) {
  if (!sessionId) return;
  const cleanRef = typeof modelRef === 'string' && modelRef.trim() && modelRef !== 'default' ? modelRef.trim() : null;
  let updatedBot = null;
  cachedBots = cachedBots.map((b) => {
    if (!b) return b;
    const sid = b.sessionId || `bot-sess-${b.id}`;
    if (sid !== sessionId) return b;
    if ((b.modelRef || null) === cleanRef) {
      updatedBot = b;
      return b;
    }
    updatedBot = { ...b, modelRef: cleanRef };
    return updatedBot;
  });
  if (updatedBot) {
    emit(window, EVENTS.BOT_LIST_CHANGED, { bot: updatedBot });
    emit(window, EVENTS.BOT_CACHE_UPDATED);
  }
}

export function syncUpdatedBotCache(updated) {
  if (!updated || !updated.id) return;
  const idx = cachedBots.findIndex((b) => b && b.id === updated.id);
  if (idx >= 0) {
    cachedBots = cachedBots.map((b, i) => (i === idx ? updated : b));
  } else {
    cachedBots = [...cachedBots, updated];
  }
  syncBotSessionModelState(updated);
  writeBotSnapshot(cachedBots);
  emit(window, EVENTS.BOT_LIST_CHANGED, { bot: updated });
  emit(window, EVENTS.BOT_CACHE_UPDATED);
  syncMainSessionChrome();
}

onMessage('botUpdated', (msg) => {
  if (msg && msg.bot && msg.bot.id) {
    syncUpdatedBotCache(msg.bot);
  }
});

/**
 * Shared 12×12 interactive pixel avatar editor used by Create Bot & Bot Profile.
 * @param {{ initialAvatar?: any, getPreviewBot?: () => any, onChange?: (avatar: any) => void }} [opts]
 */
function createBotPixelAvatarEditor(opts = {}) {
  const { initialAvatar = null, getPreviewBot = null, onChange = null } = opts;
  const gridSize = PIXEL_GRID_SIZE;
  let presetIdx = 0;
  let grid = avatarToPixelGrid(initialAvatar || BOT_AVATAR_PRESETS[0], gridSize);
  let activeColor = PIXEL_PALETTE_PRESETS[0];
  let tool = 'brush'; // 'brush' | 'eraser'
  let isDrawing = false;
  let lastPaintedKey = '';

  const editor = document.createElement('div');
  editor.className = 'bot-avatar-editor';

  const topRow = document.createElement('div');
  topRow.className = 'bot-pixel-top-row';

  const avatarPreviewEl = document.createElement('div');
  avatarPreviewEl.className = 'bot-avatar-preview';
  avatarPreviewEl.setAttribute('aria-hidden', 'true');

  const toolRow = document.createElement('div');
  toolRow.className = 'bot-pixel-tools';

  const mkToolBtn = (id, label, onClick) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'bot-pixel-tool-btn';
    btn.dataset.tool = id;
    btn.textContent = label;
    btn.addEventListener('click', onClick);
    return btn;
  };

  const brushBtn = mkToolBtn('brush', '画笔', () => {
    tool = 'brush';
    syncToolButtons();
    renderBrushes();
  });
  const eraserBtn = mkToolBtn('eraser', '橡皮', () => {
    tool = 'eraser';
    syncToolButtons();
    renderBrushes();
  });
  const clearBtn = mkToolBtn('clear', '清空', () => {
    grid = createEmptyPixelGrid(gridSize);
    paintGrid(true);
  });
  const randomBtn = mkToolBtn('random', '随机生成', () => {
    grid = generateRandomPixelGrid(gridSize);
    tool = 'brush';
    syncToolButtons();
    paintGrid(true);
  });
  const presetBtn = document.createElement('button');
  presetBtn.type = 'button';
  presetBtn.className = 'bot-preset-btn';
  presetBtn.textContent = '换一个图案';
  presetBtn.addEventListener('click', () => {
    presetIdx = (presetIdx + 1) % BOT_AVATAR_PRESETS.length;
    grid = avatarToPixelGrid(BOT_AVATAR_PRESETS[presetIdx], gridSize);
    tool = 'brush';
    syncToolButtons();
    paintGrid(true);
  });

  function syncToolButtons() {
    brushBtn.classList.toggle('active', tool === 'brush');
    brushBtn.setAttribute('aria-pressed', tool === 'brush' ? 'true' : 'false');
    eraserBtn.classList.toggle('active', tool === 'eraser');
    eraserBtn.setAttribute('aria-pressed', tool === 'eraser' ? 'true' : 'false');
  }

  toolRow.append(brushBtn, eraserBtn, clearBtn, randomBtn, presetBtn);
  topRow.append(avatarPreviewEl, toolRow);

  const pixelGridEl = document.createElement('div');
  pixelGridEl.className = 'bot-pixel-grid';
  pixelGridEl.style.setProperty('--pixel-grid-size', String(gridSize));
  pixelGridEl.setAttribute('role', 'grid');
  pixelGridEl.setAttribute('aria-label', `${gridSize}×${gridSize} 像素画板`);

  function getAvatar() {
    return pixelGridToBotAvatar(grid);
  }

  function exportPngDataUrl(outSize = 256) {
    return exportPixelGridToPngDataUrl(grid, outSize);
  }

  const cellButtons = [];
  function paintGrid(notify = false) {
    for (let r = 0; r < gridSize; r++) {
      for (let c = 0; c < gridSize; c++) {
        const btn = cellButtons[r * gridSize + c];
        const hex = grid[r][c];
        btn.style.background = hex || '';
        btn.setAttribute('aria-pressed', hex ? 'true' : 'false');
      }
    }
    const base = typeof getPreviewBot === 'function' ? getPreviewBot() : null;
    const previewData = (base && typeof base.avatarUrl === 'string' && base.avatarUrl.trim())
      ? { name: base.name || 'Bot', avatarUrl: base.avatarUrl, avatar: getAvatar() }
      : getAvatar();
    avatarPreviewEl.replaceChildren(renderBotAvatarNode(previewData, 48));
    if (notify && typeof onChange === 'function') onChange(getAvatar());
  }

  function applyCellAt(r, c) {
    if (r < 0 || r >= gridSize || c < 0 || c >= gridSize) return;
    const nextVal = tool === 'eraser' ? null : activeColor;
    if (grid[r][c] === nextVal) return;
    grid[r][c] = nextVal;
    paintGrid(true);
  }

  for (let r = 0; r < gridSize; r++) {
    for (let c = 0; c < gridSize; c++) {
      const cell = document.createElement('button');
      cell.type = 'button';
      cell.className = 'bot-pixel-cell';
      cell.dataset.r = String(r);
      cell.dataset.c = String(c);
      cell.setAttribute('aria-label', `像素 ${r + 1},${c + 1}`);
      cell.addEventListener('pointerdown', (e) => {
        if (e.button !== undefined && e.button !== 0) return;
        e.preventDefault();
        isDrawing = true;
        lastPaintedKey = `${r},${c}`;
        applyCellAt(r, c);
      });
      cell.addEventListener('click', (e) => {
        // 键盘回车/空格触发时 detail === 0；鼠标/触控已由 pointerdown 处理
        if (e.detail === 0) applyCellAt(r, c);
      });
      cellButtons.push(cell);
      pixelGridEl.appendChild(cell);
    }
  }

  pixelGridEl.addEventListener('pointermove', (e) => {
    if (!isDrawing) return;
    const hit = document.elementFromPoint(e.clientX, e.clientY);
    const cell = hit && hit.closest ? hit.closest('.bot-pixel-cell') : null;
    if (!cell || !pixelGridEl.contains(cell)) return;
    const key = `${cell.dataset.r},${cell.dataset.c}`;
    if (key === lastPaintedKey) return;
    lastPaintedKey = key;
    applyCellAt(Number(cell.dataset.r), Number(cell.dataset.c));
  });

  const stopDrawing = () => {
    isDrawing = false;
    lastPaintedKey = '';
  };
  window.addEventListener('pointerup', stopDrawing);
  window.addEventListener('pointercancel', stopDrawing);

  const controls = document.createElement('div');
  controls.className = 'bot-avatar-controls';
  const colorRow = document.createElement('div');
  colorRow.className = 'bot-color-row';

  const customWrap = document.createElement('label');
  customWrap.className = 'bot-custom-color-wrap';
  customWrap.title = '自定义颜色';
  const customInput = document.createElement('input');
  customInput.type = 'color';
  customInput.className = 'bot-custom-color-input';
  customInput.value = activeColor;
  customInput.setAttribute('aria-label', '自定义颜色');
  const customDot = document.createElement('span');
  customDot.className = 'bot-custom-color-dot';
  customDot.setAttribute('aria-hidden', 'true');
  const customText = document.createElement('span');
  customText.className = 'bot-custom-color-label';
  customText.textContent = '自定义';
  customWrap.append(customInput, customDot, customText);

  customInput.addEventListener('input', () => {
    activeColor = customInput.value.toUpperCase();
    tool = 'brush';
    syncToolButtons();
    renderBrushes();
  });

  const renderBrushes = () => {
    colorRow.replaceChildren();
    PIXEL_PALETTE_PRESETS.forEach((hex) => {
      const sw = document.createElement('button');
      sw.type = 'button';
      const isSelected = tool === 'brush' && activeColor.toUpperCase() === hex.toUpperCase();
      sw.className = 'bot-color-swatch' + (isSelected ? ' active' : '');
      sw.dataset.color = hex;
      sw.style.background = hex;
      sw.setAttribute('aria-label', `颜色 ${hex}`);
      sw.setAttribute('aria-pressed', isSelected ? 'true' : 'false');
      sw.title = `颜色 ${hex}`;
      sw.addEventListener('click', () => {
        activeColor = hex;
        customInput.value = hex;
        tool = 'brush';
        syncToolButtons();
        renderBrushes();
      });
      colorRow.appendChild(sw);
    });
    const isCustomActive = tool === 'brush' && !PIXEL_PALETTE_PRESETS.some((p) => p.toUpperCase() === activeColor.toUpperCase());
    customWrap.classList.toggle('active', isCustomActive);
    customDot.style.background = activeColor;
    colorRow.appendChild(customWrap);
  };

  syncToolButtons();
  renderBrushes();
  controls.append(colorRow);
  editor.append(topRow, pixelGridEl, controls);
  paintGrid(false);

  return {
    el: editor,
    getAvatar,
    exportPngDataUrl,
    refreshPreview: () => paintGrid(false),
    setAvatar: (nextAvatar) => {
      grid = avatarToPixelGrid(nextAvatar || BOT_AVATAR_PRESETS[0], gridSize);
      tool = 'brush';
      syncToolButtons();
      renderBrushes();
      paintGrid(false);
    },
  };
}

/**
 * @param {{ onSaved?: (bot?: any) => void }} [opts]
 */
function openBotFormModal(opts = {}) {
  const { onSaved = undefined } = opts;
  const isMobile = document.body.classList.contains('mobile-layer');
  document.querySelector('.bot-modal-backdrop')?.remove();
  document.querySelectorAll('.mobile-subpage[data-subpage="bot-form"]').forEach((el) => el.remove());

  const modalTitleText = '新建常驻 Bot';
  const backdrop = document.createElement('div');
  backdrop.className = 'bot-modal-backdrop';
  backdrop.setAttribute('role', 'dialog');
  backdrop.setAttribute('aria-modal', 'true');
  backdrop.setAttribute('aria-label', modalTitleText);

  const modal = document.createElement('div');
  modal.className = isMobile
    ? 'mobile-subpage-scroll bot-subpage-scroll'
    : 'bot-modal';

  if (!isMobile) {
    const header = document.createElement('div');
    header.className = 'bot-modal-header';
    header.appendChild(createUiCloseButton({
      className: 'bot-modal-close',
      ariaLabel: t('modal.cancel'),
      title: t('modal.cancel'),
      onClick: () => close(),
    }));
    const title = document.createElement('h3');
    title.className = 'bot-modal-title';
    title.textContent = modalTitleText;
    header.appendChild(title);
    modal.appendChild(header);
  }

  // Name field
  const nameField = document.createElement('div');
  nameField.className = 'bot-field';
  const nameLabel = document.createElement('label');
  nameLabel.className = 'bot-field-label';
  nameLabel.textContent = 'Bot 名称';
  const nameInput = document.createElement('input');
  nameInput.className = 'bot-input';
  nameInput.type = 'text';
  nameInput.placeholder = '例如：邮件小助手';
  nameInput.maxLength = 40;
  nameField.append(nameLabel, nameInput);
  modal.appendChild(nameField);

  // Avatar setting: Pixel Avatar Editor (default) OR Local Image Upload
  const avatarField = document.createElement('div');
  avatarField.className = 'bot-field';
  const avatarHeader = document.createElement('div');
  avatarHeader.className = 'bot-create-avatar-header';
  const avatarLabel = document.createElement('span');
  avatarLabel.className = 'bot-field-label';
  avatarLabel.textContent = '头像设置';

  let avatarMode = 'pixel'; // 'pixel' | 'upload'
  let uploadedAvatarDataUrl = '';

  const modeTabs = document.createElement('div');
  modeTabs.className = 'bot-create-avatar-tabs';
  modeTabs.setAttribute('role', 'tablist');
  const pixelModeBtn = document.createElement('button');
  pixelModeBtn.type = 'button';
  pixelModeBtn.className = 'bot-create-avatar-tab active';
  pixelModeBtn.dataset.mode = 'pixel';
  pixelModeBtn.textContent = '像素画板';
  pixelModeBtn.setAttribute('role', 'tab');
  pixelModeBtn.setAttribute('aria-selected', 'true');

  const uploadModeBtn = document.createElement('button');
  uploadModeBtn.type = 'button';
  uploadModeBtn.className = 'bot-create-avatar-tab';
  uploadModeBtn.dataset.mode = 'upload';
  uploadModeBtn.textContent = '上传图片';
  uploadModeBtn.setAttribute('role', 'tab');
  uploadModeBtn.setAttribute('aria-selected', 'false');

  modeTabs.append(pixelModeBtn, uploadModeBtn);
  avatarHeader.append(avatarLabel, modeTabs);

  const pixelEditor = createBotPixelAvatarEditor();

  const uploadPanel = document.createElement('div');
  uploadPanel.className = 'bot-create-upload-panel';
  uploadPanel.hidden = true;

  const uploadPreview = document.createElement('div');
  uploadPreview.className = 'bot-create-upload-preview';
  const uploadFileInput = document.createElement('input');
  uploadFileInput.type = 'file';
  uploadFileInput.accept = 'image/*';
  uploadFileInput.hidden = true;

  const uploadPickBtn = document.createElement('button');
  uploadPickBtn.type = 'button';
  uploadPickBtn.className = 'bot-btn-secondary bot-create-upload-btn';
  uploadPickBtn.textContent = '选择本地图片';
  uploadPickBtn.addEventListener('click', () => uploadFileInput.click());

  const uploadHint = document.createElement('span');
  uploadHint.className = 'bot-create-upload-hint';
  uploadHint.textContent = '支持 PNG / JPG / WebP，自动裁切为正方形头像';

  const renderUploadPreview = () => {
    if (uploadedAvatarDataUrl) {
      const img = document.createElement('img');
      img.className = 'bot-avatar-img';
      img.src = uploadedAvatarDataUrl;
      img.alt = '待上传头像预览';
      img.width = 64;
      img.height = 64;
      uploadPreview.replaceChildren(img);
      uploadPickBtn.textContent = '更换图片';
    } else {
      uploadPreview.replaceChildren(renderBotAvatarNode(pixelEditor.getAvatar(), 64));
      uploadPickBtn.textContent = '选择本地图片';
    }
  };
  renderUploadPreview();

  uploadFileInput.addEventListener('change', async () => {
    const file = uploadFileInput.files && uploadFileInput.files[0];
    uploadFileInput.value = '';
    if (!file) return;
    try {
      uploadedAvatarDataUrl = await cropSquareAvatarDataUrl(file);
      errEl.textContent = '';
      renderUploadPreview();
    } catch (e) {
      errEl.textContent = e?.message || '读取图片失败';
    }
  });

  const uploadInfo = document.createElement('div');
  uploadInfo.className = 'bot-create-upload-info';
  uploadInfo.append(uploadPickBtn, uploadHint);
  uploadPanel.append(uploadPreview, uploadInfo, uploadFileInput);

  const setAvatarMode = (nextMode) => {
    avatarMode = nextMode === 'upload' ? 'upload' : 'pixel';
    pixelModeBtn.classList.toggle('active', avatarMode === 'pixel');
    pixelModeBtn.setAttribute('aria-selected', avatarMode === 'pixel' ? 'true' : 'false');
    uploadModeBtn.classList.toggle('active', avatarMode === 'upload');
    uploadModeBtn.setAttribute('aria-selected', avatarMode === 'upload' ? 'true' : 'false');
    pixelEditor.el.hidden = avatarMode !== 'pixel';
    uploadPanel.hidden = avatarMode !== 'upload';
    if (avatarMode === 'upload') renderUploadPreview();
  };
  pixelModeBtn.addEventListener('click', () => setAvatarMode('pixel'));
  uploadModeBtn.addEventListener('click', () => setAvatarMode('upload'));

  avatarField.append(avatarHeader, pixelEditor.el, uploadPanel);
  modal.appendChild(avatarField);

  // Intro field
  const introField = document.createElement('div');
  introField.className = 'bot-field';
  const introLabel = document.createElement('label');
  introLabel.className = 'bot-field-label';
  introLabel.textContent = '人设 / 介绍';
  const introInput = document.createElement('textarea');
  introInput.className = 'bot-input bot-textarea';
  introInput.rows = 3;
  introInput.placeholder = '例如：你是日程小助手，只回答日程相关问题…';
  introInput.maxLength = 300;
  introField.append(introLabel, introInput);
  modal.appendChild(introField);

  // Model field
  const modelField = document.createElement('div');
  modelField.className = 'bot-field';
  const modelLabel = document.createElement('label');
  modelLabel.className = 'bot-field-label';
  modelLabel.textContent = '模型（可选）';
  const modelSelect = document.createElement('select');
  modelSelect.className = 'bot-input bot-select';
  const defaultOpt = document.createElement('option');
  defaultOpt.value = '';
  defaultOpt.textContent = '跟随全局默认';
  modelSelect.appendChild(defaultOpt);
  modelField.append(modelLabel, modelSelect);
  modal.appendChild(modelField);

  // Projects M:N binding field
  const projectsField = document.createElement('div');
  projectsField.className = 'bot-field';
  const projectsLabel = document.createElement('span');
  projectsLabel.className = 'bot-field-label';
  projectsLabel.textContent = '归属项目（支持多选，仅勾选项目会注入该 Bot 上下文）';
  const selectedProjects = new Set();
  const projectsPicker = createStandSelect({
    multiple: true,
    searchable: true,
    clearable: true,
    fullWidth: true,
    className: 'bot-project-picker',
    placeholder: '选择归属项目…',
    emptyText: '加载项目列表中…',
    searchPlaceholder: '搜索项目…',
    clearLabel: '清空',
    ariaLabel: '归属项目',
    value: [],
    onChange: (vals) => {
      selectedProjects.clear();
      for (const v of vals) selectedProjects.add(v);
    },
  });
  projectsField.append(projectsLabel, projectsPicker.el);
  modal.appendChild(projectsField);

  void fetchAvailableModels().then((models) => {
    const seen = new Set();
    for (const m of models) {
      if (!m || !m.ref || seen.has(m.ref)) continue;
      seen.add(m.ref);
      const label = m.label ? `${m.label} (${m.ref})` : m.ref;
      const opt = document.createElement('option');
      opt.value = m.ref;
      opt.textContent = label;
      modelSelect.appendChild(opt);
    }
    syncSelectFace(modelSelect);
  });
  void fetchAvailableProjects().then((projects) => {
    const listToRender = [];
    const seen = new Set();
    for (const p of projects) {
      const pname = p && (p.name || p.id);
      if (!pname || seen.has(pname)) continue;
      seen.add(pname);
      listToRender.push({ value: pname, label: pname, desc: p.workspace || '' });
    }
    projectsPicker.setOptions(listToRender);
    if (!listToRender.length) {
      projectsPicker.setDisabled(true);
      projectsPicker.trigger.querySelector('.stand-select-val').textContent = '暂无已挂载项目（可在项目面板添加后再绑定）';
    }
  });

  // Bot-type plugins selector (strictly GET /api/plugins?type=bot)
  const pluginsField = document.createElement('div');
  pluginsField.className = 'bot-field';
  const pluginsLabel = document.createElement('span');
  pluginsLabel.className = 'bot-field-label';
  pluginsLabel.textContent = 'Bot 型插件（仅展示可用于 Bot 的专有插件）';
  const selectedPlugins = new Set();
  const pluginsPicker = createStandSelect({
    multiple: true,
    searchable: true,
    clearable: true,
    fullWidth: true,
    className: 'bot-type-plugin-picker',
    placeholder: '选择 Bot 型插件…',
    emptyText: '加载 Bot 型插件列表中…',
    searchPlaceholder: '搜索 Bot 型插件…',
    clearLabel: '清空',
    ariaLabel: 'Bot 型插件',
    value: [],
    onChange: (vals) => {
      selectedPlugins.clear();
      for (const v of vals) selectedPlugins.add(v);
    },
  });
  pluginsField.append(pluginsLabel, pluginsPicker.el);
  modal.appendChild(pluginsField);

  void fetchAvailablePlugins().then((plugins) => {
    const listToRender = [];
    const seen = new Set();
    for (const p of plugins) {
      const pname = p && p.name;
      if (!pname || p.type !== 'bot' || seen.has(pname)) continue;
      seen.add(pname);
      listToRender.push({
        value: pname,
        label: pname,
        desc: p.description || '',
      });
    }
    pluginsPicker.setOptions(listToRender);
    if (!listToRender.length) {
      pluginsPicker.setDisabled(true);
      pluginsPicker.trigger.querySelector('.stand-select-val').textContent = '暂无可用 Bot 型插件';
    }
  });

  const errEl = document.createElement('div');
  errEl.className = 'bot-modal-error';
  modal.appendChild(errEl);

  let hostEl = backdrop;
  let mobileSaveBtn = null;
  let backHandle = null;
  const close = () => {
    backHandle?.release?.();
    hostEl.remove();
    document.removeEventListener('keydown', onKey);
  };
  const onKey = (e) => {
    if (e.key === 'Escape') close();
  };
  document.addEventListener('keydown', onKey);

  const actions = document.createElement('div');
  actions.className = 'bot-modal-actions';
  const cancelBtn = document.createElement('button');
  cancelBtn.type = 'button';
  cancelBtn.className = 'bot-btn-secondary';
  cancelBtn.textContent = '取消';
  const submitBtn = document.createElement('button');
  submitBtn.type = 'button';
  submitBtn.className = 'bot-btn-primary';
  submitBtn.textContent = '创建 Bot';

  const handleSubmit = async () => {
    const name = nameInput.value.trim();
    if (!name) {
      errEl.textContent = '请输入 Bot 名称';
      nameInput.focus();
      return;
    }
    if (avatarMode === 'upload' && !uploadedAvatarDataUrl) {
      errEl.textContent = '请先选择要上传的头像图片，或切换回像素画板';
      return;
    }
    errEl.textContent = '';
    submitBtn.disabled = true;
    if (mobileSaveBtn) mobileSaveBtn.disabled = true;
    try {
      const avatarDataUrl = avatarMode === 'upload'
        ? uploadedAvatarDataUrl
        : pixelEditor.exportPngDataUrl();
      const saved = await createBot({
        name,
        avatar: pixelEditor.getAvatar(),
        avatarDataUrl,
        intro: introInput.value.trim(),
        projectIds: Array.from(selectedProjects),
        plugins: Array.from(selectedPlugins),
        modelRef: modelSelect.value.trim() || null,
      });
      close();
      syncUpdatedBotCache(saved);
      if (typeof onSaved === 'function') onSaved(saved);
    } catch (e) {
      errEl.textContent = e?.message || '创建失败，请重试';
      submitBtn.disabled = false;
      if (mobileSaveBtn) mobileSaveBtn.disabled = false;
    }
  };

  if (isMobile) {
    const subpage = document.createElement('section');
    subpage.className = 'mobile-subpage bot-mobile-subpage';
    subpage.dataset.subpage = 'bot-form';
    subpage.setAttribute('role', 'dialog');
    subpage.setAttribute('aria-modal', 'true');
    subpage.setAttribute('aria-label', modalTitleText);
    hostEl = subpage;
    const header = buildPanelPageHeader({ label: modalTitleText, onBack: close });
    subpage.append(header, modal);
    mountCornerFabs(subpage, {
      tr: [{
        id: 'bot-form-save-fab',
        icon: 'check',
        label: '创建 Bot',
        onClick: handleSubmit,
      }],
    });
    mobileSaveBtn = subpage.querySelector('#bot-form-save-fab');
    document.body.appendChild(subpage);
  } else {
    cancelBtn.addEventListener('click', close);
    backdrop.addEventListener('click', (e) => {
      if (e.target === backdrop) close();
    });
    submitBtn.addEventListener('click', handleSubmit);
    actions.append(cancelBtn, submitBtn);
    modal.appendChild(actions);
    backdrop.appendChild(modal);
    document.body.appendChild(backdrop);
  }
  backHandle = registerOverlayBack('bot-form', close, hostEl);
  nameInput.focus();
}

/**
 * 打开新建常驻 Bot 弹窗。
 * @param {{ onCreated?: (bot?: any) => void }} [opts]
 * @returns {void}
 */
export function openCreateBotModal(opts = {}) {
  openBotFormModal({ onSaved: opts.onCreated });
}

/** Crop an image File to 256x256 square dataUrl (matching agentProfile.js). */
export async function cropSquareAvatarDataUrl(file) {
  const dataUrl = await new Promise((resolve, reject) => {
    const fr = new FileReader();
    fr.onload = () => resolve(String(fr.result || ''));
    fr.onerror = () => reject(new Error('读取图片失败'));
    fr.readAsDataURL(file);
  });
  const img = await new Promise((resolve, reject) => {
    const el = new Image();
    el.onload = () => resolve(el);
    el.onerror = () => reject(new Error('无法解析图片'));
    el.src = dataUrl;
  });
  const size = 256;
  const canvas = document.createElement('canvas');
  canvas.width = size;
  canvas.height = size;
  const ctx = canvas.getContext('2d');
  if (!ctx) throw new Error('Canvas unavailable');
  const side = Math.min(img.naturalWidth || img.width, img.naturalHeight || img.height);
  const sx = Math.max(0, Math.floor(((img.naturalWidth || img.width) - side) / 2));
  const sy = Math.max(0, Math.floor(((img.naturalHeight || img.height) - side) / 2));
  ctx.drawImage(img, sx, sy, side, side, 0, 0, size, size);
  return canvas.toDataURL('image/jpeg', 0.88);
}

/** Unified Bot Profile Sheet: Avatar (crop/upload) + Name + per-bot Soul.md only (no User/Memory). */
export function openBotProfileModal(bot) {
  if (!bot) return;
  const isMobile = document.body.classList.contains('mobile-layer');
  document.querySelector('.bot-modal-backdrop')?.remove();
  document.querySelectorAll('.mobile-subpage[data-subpage="bot-profile"]').forEach((el) => el.remove());
  const freshBot = (bot.id && cachedBots.find((b) => b && b.id === bot.id)) || bot;
  let currentBot = { ...freshBot };

  const backdrop = document.createElement('div');
  backdrop.className = 'bot-modal-backdrop';
  backdrop.setAttribute('role', 'dialog');
  backdrop.setAttribute('aria-modal', 'true');
  backdrop.setAttribute('aria-label', `${currentBot.name || 'Bot'} 资料`);

  const modal = document.createElement('div');
  modal.className = isMobile
    ? 'mobile-subpage-scroll bot-subpage-scroll bot-profile-ap-shell'
    : 'bot-modal bot-profile-modal bot-profile-ap-shell';

  let capsuleEl = null;
  const modalTitle = document.createElement('h3');
  modalTitle.className = 'bot-profile-modal-title';
  modalTitle.textContent = currentBot.name || 'Bot';
  if (!isMobile) {
    const profileHeader = document.createElement('div');
    profileHeader.className = 'bot-profile-modal-header';
    profileHeader.appendChild(createUiCloseButton({
      className: 'bot-profile-modal-close',
      ariaLabel: t('modal.close'),
      title: t('modal.close'),
      onClick: () => close(),
    }));
    profileHeader.appendChild(modalTitle);
    modal.appendChild(profileHeader);
  }

  let activeBotInfoPopover = null;
  const closeBotInfoPopover = () => {
    if (!activeBotInfoPopover) return;
    activeBotInfoPopover.cleanup();
    activeBotInfoPopover.btn.setAttribute('aria-expanded', 'false');
    activeBotInfoPopover.el.remove();
    activeBotInfoPopover = null;
  };
  const toggleBotInfoPopover = (btn, title, bodyText) => {
    if (activeBotInfoPopover && activeBotInfoPopover.btn === btn) {
      closeBotInfoPopover();
      return;
    }
    closeBotInfoPopover();
    const pop = document.createElement('div');
    pop.className = 'mp-info-popover';
    pop.setAttribute('role', 'dialog');
    pop.setAttribute('aria-label', title);
    const head = document.createElement('div');
    head.className = 'mp-info-popover-title';
    head.textContent = title;
    const body = document.createElement('div');
    body.className = 'mp-info-popover-body';
    body.textContent = bodyText;
    pop.append(head, body);
    document.body.appendChild(pop);
    placeStandPopover(pop, btn, { gap: 6 });
    btn.setAttribute('aria-expanded', 'true');
    const onPointerDown = (ev) => {
      const target = ev.target instanceof Node ? ev.target : null;
      if (!target || (!pop.contains(target) && !btn.contains(target))) closeBotInfoPopover();
    };
    const onKeyDown = (ev) => {
      if (ev.key === 'Escape') {
        ev.preventDefault();
        ev.stopImmediatePropagation();
        closeBotInfoPopover();
      }
    };
    const onResize = () => closeBotInfoPopover();
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown, true);
    window.addEventListener('resize', onResize);
    activeBotInfoPopover = {
      el: pop,
      btn,
      cleanup: () => {
        document.removeEventListener('pointerdown', onPointerDown);
        document.removeEventListener('keydown', onKeyDown, true);
        window.removeEventListener('resize', onResize);
      },
    };
  };
  const createBotInfoBtn = (title, bodyText) => {
    const infoBtn = document.createElement('button');
    infoBtn.type = 'button';
    infoBtn.className = 'mp-info-btn';
    infoBtn.textContent = 'i';
    infoBtn.setAttribute('aria-label', `${title} 说明`);
    infoBtn.setAttribute('aria-expanded', 'false');
    infoBtn.addEventListener('click', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      toggleBotInfoPopover(infoBtn, title, bodyText);
    });
    return infoBtn;
  };
  const createBotSectionCard = (labelText) => {
    const sec = document.createElement('div');
    sec.className = 'profile-sec';
    if (labelText) {
      const lbl = document.createElement('div');
      lbl.className = 'profile-sec-label';
      lbl.textContent = labelText;
      sec.appendChild(lbl);
    }
    const card = document.createElement('div');
    card.className = 'set-card profile-set-card';
    sec.appendChild(card);
    return { sec, card };
  };
  const createBotSettingRow = ({ title, desc, infoText, ctrlEl, stacked = false, inlineKeep = false, extraClass = '' }) => {
    const row = document.createElement('div');
    row.className = `profile-row${stacked ? ' profile-row--stack' : ' profile-row--stack-mobile'}${inlineKeep ? ' profile-row--inline-keep' : ''}${extraClass ? ` ${extraClass}` : ''}`;
    const left = document.createElement('div');
    left.className = 'profile-row-left';
    const titleEl = document.createElement('div');
    titleEl.className = 'profile-row-title';
    const titleSpan = document.createElement('span');
    titleSpan.textContent = title;
    titleEl.appendChild(titleSpan);
    if (infoText) titleEl.appendChild(createBotInfoBtn(title, infoText));
    left.appendChild(titleEl);
    if (desc) {
      const descEl = document.createElement('div');
      descEl.className = 'profile-row-desc';
      descEl.textContent = desc;
      left.appendChild(descEl);
    }
    row.appendChild(left);
    if (ctrlEl) {
      if (stacked) {
        row.appendChild(ctrlEl);
      } else {
        const ctrl = document.createElement('div');
        ctrl.className = 'profile-row-ctrl';
        ctrl.appendChild(ctrlEl);
        row.appendChild(ctrl);
      }
    }
    return row;
  };

  const pane = document.createElement('section');
  pane.className = 'profile-hero bot-profile-hero';

  const CAMERA_BADGE_SVG = '<svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M23 19a2 2 0 0 1-2 2H3a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4l2-3h6l2 3h4a2 2 0 0 1 2 2z"/><circle cx="12" cy="13" r="4"/></svg>';

  const avatarWrap = document.createElement('div');
  avatarWrap.className = 'profile-hero-avatar-wrap';
  const avatarBtn = document.createElement('button');
  avatarBtn.type = 'button';
  avatarBtn.className = 'ap-avatar-box bot-profile-avatar-box';
  avatarBtn.title = '点击更换头像';
  avatarBtn.setAttribute('aria-label', '点击更换头像');
  const renderAvatar = () => {
    const ring = document.createElement('span');
    ring.className = 'bot-profile-avatar-ring';
    ring.appendChild(renderBotAvatarNode(currentBot, 72));
    const badge = document.createElement('span');
    badge.className = 'bot-profile-avatar-badge';
    badge.setAttribute('aria-hidden', 'true');
    setHtmlTree(badge, CAMERA_BADGE_SVG);
    ring.appendChild(badge);
    avatarBtn.replaceChildren(ring);
  };
  renderAvatar();
  const statusDot = document.createElement('span');
  statusDot.className = 'profile-hero-dot';
  statusDot.setAttribute('aria-hidden', 'true');
  avatarWrap.append(avatarBtn, statusDot);

  const fileInput = document.createElement('input');
  fileInput.type = 'file';
  fileInput.accept = 'image/*';
  fileInput.hidden = true;
  avatarBtn.addEventListener('click', () => fileInput.click());

  const heroNameRow = document.createElement('div');
  heroNameRow.className = 'profile-hero-name-row';
  const heroNameEl = document.createElement('div');
  heroNameEl.className = 'profile-hero-name bot-profile-hero-name';
  heroNameEl.textContent = currentBot.name || 'Bot';
  const heroPill = document.createElement('span');
  heroPill.className = 'profile-hero-pill';
  heroPill.textContent = currentBot.isDefault ? '默认 Bot' : 'Bot';
  heroNameRow.append(heroNameEl, heroPill);

  const heroSubEl = document.createElement('div');
  heroSubEl.className = 'profile-hero-sub';
  heroSubEl.textContent = currentBot.isDefault ? '默认智能体 · 空闲' : '自定义智能体 · 空闲';

  const nameInput = document.createElement('input');
  nameInput.type = 'text';
  nameInput.className = 'bot-input bot-profile-name-input profile-inline-input';
  nameInput.maxLength = 40;
  nameInput.value = currentBot.name || '';
  nameInput.placeholder = 'Bot 名称';
  nameInput.setAttribute('aria-label', 'Bot 名称');
  nameInput.addEventListener('input', () => {
    const next = nameInput.value.trim() || 'Bot';
    modalTitle.textContent = next;
    heroNameEl.textContent = next;
    if (capsuleEl) capsuleEl.textContent = next;
  });

  let pixelDirty = false;
  let clearUploadedAvatar = false;
  const heroActions = document.createElement('div');
  heroActions.className = 'profile-hero-actions';
  const changeAvatarBtn = document.createElement('button');
  changeAvatarBtn.type = 'button';
  changeAvatarBtn.className = 'profile-hero-action-btn';
  changeAvatarBtn.textContent = '更换头像';
  changeAvatarBtn.addEventListener('click', () => fileInput.click());

  const pixelToggleBtn = document.createElement('button');
  pixelToggleBtn.type = 'button';
  pixelToggleBtn.className = 'profile-hero-action-btn bot-profile-pixel-toggle';
  pixelToggleBtn.textContent = '编辑像素头像';
  pixelToggleBtn.setAttribute('aria-expanded', 'false');
  heroActions.append(changeAvatarBtn, pixelToggleBtn);

  const pixelPanel = document.createElement('div');
  pixelPanel.className = 'bot-profile-pixel-panel';
  pixelPanel.hidden = true;

  const usePixelBtn = document.createElement('button');
  usePixelBtn.type = 'button';
  usePixelBtn.className = 'bot-preset-btn bot-profile-use-pixel-btn';
  usePixelBtn.textContent = '使用像素头像';
  usePixelBtn.hidden = !(typeof currentBot.avatarUrl === 'string' && currentBot.avatarUrl.trim());

  const pixelEditor = createBotPixelAvatarEditor({
    initialAvatar: currentBot.avatar || null,
    getPreviewBot: () => (clearUploadedAvatar ? { ...currentBot, avatarUrl: '' } : currentBot),
    onChange: (nextAvatar) => {
      pixelDirty = true;
      currentBot = { ...currentBot, avatar: nextAvatar };
      if (!currentBot.avatarUrl || clearUploadedAvatar) renderAvatar();
    },
  });

  usePixelBtn.addEventListener('click', () => {
    clearUploadedAvatar = true;
    pixelDirty = true;
    currentBot = { ...currentBot, avatarUrl: '', avatar: pixelEditor.getAvatar() };
    usePixelBtn.hidden = true;
    pixelEditor.refreshPreview();
    renderAvatar();
  });

  pixelToggleBtn.addEventListener('click', () => {
    const nextOpen = pixelPanel.hidden;
    pixelPanel.hidden = !nextOpen;
    pixelToggleBtn.setAttribute('aria-expanded', nextOpen ? 'true' : 'false');
    pixelToggleBtn.textContent = nextOpen ? '收起像素头像' : '编辑像素头像';
  });

  pixelPanel.append(pixelEditor.el, usePixelBtn);
  pane.append(avatarWrap, fileInput, heroNameRow, heroSubEl, heroActions, pixelPanel);
  modal.appendChild(pane);

  // Settings-style grouped config cards
  const configSec = document.createElement('div');
  configSec.className = 'bot-profile-section bot-profile-config-section';

  const introInput = document.createElement('textarea');
  introInput.className = 'bot-input bot-textarea bot-profile-intro-input';
  introInput.rows = 3;
  introInput.placeholder = '例如：你是日程小助手，只回答日程相关问题…';
  introInput.maxLength = 300;
  introInput.setAttribute('aria-label', '人设 / 介绍');
  if (currentBot.intro) introInput.value = currentBot.intro;

  let selectedModelRef = currentBot.modelRef ? String(currentBot.modelRef).trim() : '';
  const modelPicker = createStandSelect({
    multiple: false,
    searchable: true,
    clearable: false,
    fullWidth: false,
    cascaded: true,
    prefix: '模型',
    className: 'bot-profile-model-picker',
    placeholder: '跟随全局默认',
    emptyText: '加载模型列表中…',
    searchPlaceholder: '搜索模型…',
    ariaLabel: '模型（可选）',
    options: [
      { value: '', label: '跟随全局默认' },
      ...(selectedModelRef ? [{ value: selectedModelRef, label: selectedModelRef, group: selectedModelRef.includes('/') ? selectedModelRef.split('/')[0] : '' }] : []),
    ],
    value: selectedModelRef,
    onChange: (val) => {
      selectedModelRef = typeof val === 'string' ? val.trim() : '';
    },
  });

  let selectedSubagentModelRef = currentBot.subagentModelRef ? String(currentBot.subagentModelRef).trim() : '';
  const subagentModelPicker = createStandSelect({
    multiple: false,
    searchable: true,
    clearable: false,
    fullWidth: false,
    cascaded: true,
    prefix: '子智能体',
    className: 'bot-profile-subagent-model-picker',
    placeholder: t('bot.subagentModelFollow'),
    emptyText: '加载模型列表中…',
    searchPlaceholder: '搜索模型…',
    ariaLabel: t('bot.subagentModel'),
    options: [
      { value: '', label: t('bot.subagentModelFollow') },
      ...(selectedSubagentModelRef ? [{ value: selectedSubagentModelRef, label: selectedSubagentModelRef, group: selectedSubagentModelRef.includes('/') ? selectedSubagentModelRef.split('/')[0] : '' }] : []),
    ],
    value: selectedSubagentModelRef,
    onChange: (val) => {
      selectedSubagentModelRef = typeof val === 'string' ? val.trim() : '';
    },
  });

  let selectedSafetyMode = currentBot.safetyMode ? String(currentBot.safetyMode).trim() : '';
  const safetyModeField = document.createElement('div');
  safetyModeField.className = 'bot-field';
  const safetyModeLabel = document.createElement('span');
  safetyModeLabel.className = 'bot-field-label';
  safetyModeLabel.textContent = t('bot.safetyModeLabel');
  const safetyModePicker = createStandSelect({
    multiple: false,
    searchable: false,
    clearable: false,
    fullWidth: false,
    prefix: '权限',
    className: 'bot-profile-safety-picker',
    placeholder: t('bot.safetyModeFollow'),
    ariaLabel: t('bot.safetyModeLabel'),
    options: [
      { value: '', label: t('bot.safetyModeFollow') },
      { value: 'confirm-edits', label: t('composer.safety.confirmEdits') },
      { value: 'auto-edits', label: t('composer.safety.autoEdits') },
      { value: 'auto-all', label: t('composer.safety.autoAll') },
    ],
    value: selectedSafetyMode,
    onChange: (val) => {
      selectedSafetyMode = typeof val === 'string' ? val.trim() : '';
    },
  });
  const safetyModeHint = document.createElement('div');
  safetyModeHint.className = 'bot-field-hint';
  safetyModeHint.textContent = t('bot.safetyModeHint');
  safetyModeField.append(safetyModeLabel, safetyModePicker.el, safetyModeHint);

  const selectedProjects = new Set(Array.isArray(currentBot.projectIds) ? currentBot.projectIds : []);
  const projectsPicker = createStandSelect({
    multiple: true,
    searchable: true,
    clearable: true,
    fullWidth: false,
    prefix: '项目',
    className: 'bot-profile-project-picker',
    placeholder: '选择归属项目…',
    emptyText: '加载项目列表中…',
    searchPlaceholder: '搜索项目…',
    clearLabel: '清空',
    ariaLabel: '归属项目',
    value: Array.from(selectedProjects),
    onChange: (vals) => {
      selectedProjects.clear();
      for (const v of vals) selectedProjects.add(v);
    },
  });

  const selectedPlugins = new Set(Array.isArray(currentBot.plugins) ? currentBot.plugins : []);
  const pluginsPicker = createStandSelect({
    multiple: true,
    searchable: true,
    clearable: true,
    fullWidth: false,
    prefix: '插件',
    className: 'bot-profile-plugin-picker',
    placeholder: '选择 Bot 型插件…',
    emptyText: '加载 Bot 型插件列表中…',
    searchPlaceholder: '搜索 Bot 型插件…',
    clearLabel: '清空',
    ariaLabel: 'Bot 型插件',
    value: Array.from(selectedPlugins),
    onChange: (vals) => {
      selectedPlugins.clear();
      for (const v of vals) selectedPlugins.add(v);
    },
  });

  const botSessKey = convItemKey('sess', currentBot.sessionId || `bot-sess-${currentBot.id}`);
  const pinLabel = document.createElement('span');
  pinLabel.className = 'pf-switch-label';
  pinLabel.id = 'bot-profile-pin-label';
  pinLabel.textContent = t('profile.pinLabel') || '置顶聊天';
  const pinHolder = document.createElement('span');
  pinHolder.className = 'pf-switch-ctl';
  const pinBtn = createToggle({
    on: isConvPinnedLocal(botSessKey),
    label: pinLabel.textContent,
  });
  pinBtn.dataset.pfToggle = 'pinned';
  pinBtn.dataset.botToggle = 'pinned';
  pinBtn.setAttribute('aria-labelledby', pinLabel.id);
  pinBtn.addEventListener('click', async () => {
    const next = !pinBtn.classList.contains('on');
    setToggleState(pinBtn, next);
    setToggleBusy(pinBtn, true);
    try {
      setConvPinnedLocal(botSessKey, next);
      window.dispatchEvent(new CustomEvent('fm-conv-pinned-changed', {
        detail: { key: botSessKey, sessionId: currentBot.sessionId || `bot-sess-${currentBot.id}`, pinned: next },
      }));
      await setConversationPinned(botSessKey, next);
    } catch {
      // Keep local pin state if offline; backend sync best-effort
    } finally {
      setToggleBusy(pinBtn, false);
    }
  });
  const onBotPinSync = (ev) => {
    if (!pinBtn.isConnected) {
      window.removeEventListener('fm-conv-pinned-changed', onBotPinSync);
      return;
    }
    const d = ev && ev.detail;
    if (d && d.key === botSessKey) {
      setToggleState(pinBtn, !!d.pinned);
    }
  };
  window.addEventListener('fm-conv-pinned-changed', onBotPinSync);
  pinHolder.appendChild(pinBtn);

  const modelGroup = createBotSectionCard('模型配置');
  modelGroup.card.append(
    createBotSettingRow({
      title: 'Bot 默认模型',
      desc: '当前 Bot 对话与工具调用使用的模型',
      infoText: '当前 Bot 对话与工具调用使用的模型；未设置时跟随全局默认模型。',
      ctrlEl: modelPicker.el,
    }),
    createBotSettingRow({
      title: t('bot.subagentModel'),
      desc: '此 Bot 派发后台任务时使用的模型',
      infoText: t('bot.subagentModelHint'),
      ctrlEl: subagentModelPicker.el,
    }),
    createBotSettingRow({
      title: t('bot.safetyModeLabel'),
      desc: t('bot.safetyModeHint'),
      infoText: t('bot.safetyModeHint'),
      ctrlEl: safetyModePicker.el,
    })
  );

  const contextGroup = createBotSectionCard('上下文与扩展');
  contextGroup.card.append(
    createBotSettingRow({
      title: '归属项目',
      desc: '仅勾选项目会注入该 Bot 上下文',
      ctrlEl: projectsPicker.el,
    }),
    createBotSettingRow({
      title: 'Bot 型插件',
      desc: '仅展示可用于 Bot 的专有插件',
      ctrlEl: pluginsPicker.el,
    })
  );

  const identityGroup = createBotSectionCard('身份与会话');
  const pinRow = createBotSettingRow({
    title: pinLabel.textContent,
    desc: '固定在左侧消息列表顶部',
    ctrlEl: pinHolder,
    inlineKeep: true,
    extraClass: 'pf-switch bot-profile-pin-row',
  });
  pinRow.dataset.pfSwitch = 'pinned';
  const pinTitleSpan = pinRow.querySelector('.profile-row-title > span');
  if (pinTitleSpan) pinTitleSpan.id = pinLabel.id;
  identityGroup.card.append(
    createBotSettingRow({
      title: '显示名称',
      desc: '在消息列表与卡片抬头展示',
      ctrlEl: nameInput,
    }),
    createBotSettingRow({
      title: '人设 / 介绍',
      desc: '描述该 Bot 的角色定位与回复风格',
      ctrlEl: introInput,
      stacked: true,
    }),
    pinRow
  );

  configSec.append(modelGroup.sec, contextGroup.sec, identityGroup.sec);
  modal.appendChild(configSec);

  /** @type {(() => void) | null} */
  let cleanupFeishuScan = null;

  if (!isMobile && currentBot.id) {
    const feishuSec = document.createElement('div');
    feishuSec.className = 'bot-profile-section bot-feishu-section';

    const feishuCard = document.createElement('div');
    feishuCard.className = 'social-card social-card-scanbind bot-feishu-card';

    const feishuHead = document.createElement('div');
    feishuHead.className = 'social-card-head';
    const feishuIcon = document.createElement('i');
    feishuIcon.setAttribute('data-lucide', 'send');
    feishuIcon.className = 'social-card-icon';
    feishuIcon.setAttribute('aria-hidden', 'true');
    const feishuTitle = document.createElement('span');
    feishuTitle.className = 'social-card-name';
    feishuTitle.textContent = '飞书绑定';
    const feishuPill = document.createElement('span');
    feishuPill.className = 'social-status-pill plugins-state-pill';
    feishuPill.dataset.status = 'notConfigured';
    feishuPill.textContent = '加载中…';
    feishuHead.append(feishuIcon, feishuTitle, feishuPill);
    if (typeof lucide !== 'undefined') createIconsIn(feishuHead);

    // 1. Unbound minimal state
    const unboundFace = document.createElement('div');
    unboundFace.className = 'bot-feishu-unbound-face';
    const feishuGuide = document.createElement('div');
    feishuGuide.className = 'social-card-desc bot-feishu-guide';
    feishuGuide.textContent = '使用飞书扫码即可自动创建并绑定独立机器人，消息直达当前 Bot 会话。';
    const unboundActions = document.createElement('div');
    unboundActions.className = 'social-card-actions bot-feishu-actions';
    const feishuScanBtn = createUiButton({
      variant: 'primary',
      label: '扫码绑定飞书',
      icon: 'qr-code',
      className: 'bot-feishu-scan-btn',
    });
    unboundActions.append(feishuScanBtn);
    unboundFace.append(feishuGuide, unboundActions);

    // 2. Scanning QR code state (inline, zero text inputs)
    const scanFace = document.createElement('div');
    scanFace.className = 'social-scan-inline bot-feishu-scan-inline';
    scanFace.hidden = true;
    const scanQrBox = document.createElement('div');
    scanQrBox.className = 'social-scan-qr';
    scanQrBox.setAttribute('data-scan-qr', '');
    const scanCodeEl = document.createElement('div');
    scanCodeEl.className = 'social-scan-code';
    scanCodeEl.setAttribute('data-scan-code', '');
    scanCodeEl.hidden = true;
    const scanStatusEl = document.createElement('div');
    scanStatusEl.className = 'social-scan-status';
    scanStatusEl.setAttribute('data-scan-status', '');
    scanStatusEl.setAttribute('role', 'status');
    scanStatusEl.setAttribute('aria-live', 'polite');
    const scanActions = document.createElement('div');
    scanActions.className = 'social-card-actions bot-feishu-scan-actions';
    const scanRetryBtn = createUiButton({
      variant: 'primary',
      label: '重新扫码',
      icon: 'refresh-cw',
      className: 'bot-feishu-retry-btn',
    });
    scanRetryBtn.hidden = true;
    const scanCancelBtn = createUiButton({
      variant: 'secondary',
      label: '取消',
      className: 'bot-feishu-cancel-scan-btn',
    });
    scanActions.append(scanRetryBtn, scanCancelBtn);
    scanFace.append(scanQrBox, scanCodeEl, scanStatusEl, scanActions);

    // 3. Bound concise state (read-only status + rescan/unbind, zero text inputs)
    const boundFace = document.createElement('div');
    boundFace.className = 'bot-feishu-bound-face';
    boundFace.hidden = true;
    const boundInfo = document.createElement('div');
    boundInfo.className = 'bot-feishu-bound-info';
    const boundAppRow = document.createElement('div');
    boundAppRow.className = 'bot-feishu-bound-row';
    const boundAppLabel = document.createElement('span');
    boundAppLabel.className = 'bot-feishu-bound-label';
    boundAppLabel.textContent = '应用标识';
    const boundAppVal = document.createElement('span');
    boundAppVal.className = 'bot-feishu-bound-value';
    boundAppRow.append(boundAppLabel, boundAppVal);
    const boundConnRow = document.createElement('div');
    boundConnRow.className = 'bot-feishu-bound-row';
    const boundConnLabel = document.createElement('span');
    boundConnLabel.className = 'bot-feishu-bound-label';
    boundConnLabel.textContent = '连接状态';
    const boundConnVal = document.createElement('span');
    boundConnVal.className = 'bot-feishu-bound-value';
    boundConnRow.append(boundConnLabel, boundConnVal);
    boundInfo.append(boundAppRow, boundConnRow);

    const feishuHint = document.createElement('div');
    feishuHint.className = 'social-card-hint bot-feishu-hint';
    feishuHint.hidden = true;

    const boundActions = document.createElement('div');
    boundActions.className = 'social-card-actions bot-feishu-actions';
    const feishuRescanBtn = createUiButton({
      variant: 'secondary',
      label: '重新扫码',
      icon: 'qr-code',
      className: 'bot-feishu-rescan-btn',
    });
    const feishuUnbindBtn = createUiButton({
      variant: 'secondary',
      label: '解绑',
      icon: 'unplug',
      className: 'social-btn-danger bot-feishu-unbind-btn',
    });
    const feishuSaveState = document.createElement('span');
    feishuSaveState.className = 'social-save-state bot-feishu-save-state';
    boundActions.append(feishuRescanBtn, feishuUnbindBtn, feishuSaveState);
    boundFace.append(boundInfo, feishuHint, boundActions);

    feishuCard.append(feishuHead, unboundFace, scanFace, boundFace);
    feishuSec.appendChild(feishuCard);
    modal.appendChild(feishuSec);

    let lastIsBound = false;
    let scanPollTimer = /** @type {number|null} */ (null);
    let activeScanToken = 0;
    let lastRenderedQrUrl = '';
    let scanConsecutiveErrors = 0;

    const stopScanPoll = () => {
      activeScanToken++;
      if (scanPollTimer !== null) {
        clearInterval(scanPollTimer);
        scanPollTimer = null;
      }
    };
    cleanupFeishuScan = stopScanPoll;

    const showFace = (mode) => {
      unboundFace.hidden = mode !== 'unbound';
      scanFace.hidden = mode !== 'scanning';
      boundFace.hidden = mode !== 'bound';
    };

    const applyFeishuState = (data) => {
      const fields = data?.fields || {};
      const conn = data?.connection || {};
      const enabled = data?.enabled === true;
      const verified = data?.verified === true;
      const connected = data?.connected === true || conn.connected === true;
      const fpMatch = conn.fingerprintMatch;
      const bindError = data?.bindError || '';
      const storedAppId = fields.app_id || data?.appId || '';
      lastIsBound = enabled;

      let status = 'notConfigured';
      let label = '未绑定';
      let connText = '未连接';
      if (bindError || fpMatch === 'mismatch') {
        status = 'failed';
        label = '连接异常';
        connText = '连接异常';
      } else if (enabled && !verified) {
        status = 'configInvalid';
        label = '配置有误';
        connText = '配置待校验';
      } else if (enabled && connected) {
        status = 'connected';
        label = '已连接';
        connText = '长连接已就绪';
      } else if (enabled && verified) {
        status = 'configuredNotLinked';
        label = '已配置 · 未连接';
        connText = '正在建立长连接…';
      } else if (storedAppId) {
        status = 'notConfigured';
        label = '未绑定';
      }
      feishuPill.dataset.status = status;
      feishuPill.textContent = label;

      boundAppVal.textContent = storedAppId || '飞书机器人';
      boundConnVal.textContent = connText;

      if (bindError) {
        feishuHint.textContent = bindError;
        feishuHint.hidden = false;
      } else if (fpMatch === 'mismatch') {
        feishuHint.textContent = '运行态连接的应用与当前保存的 App ID 不一致，请重新扫码绑定。';
        feishuHint.hidden = false;
      } else {
        feishuHint.textContent = '';
        feishuHint.hidden = true;
      }

      if (!scanPollTimer && scanFace.hidden) {
        showFace(enabled ? 'bound' : 'unbound');
      }
    };

    const refreshFeishu = async () => {
      try {
        const data = await fetchBotFeishu(currentBot.id);
        applyFeishuState(data);
      } catch (e) {
        feishuPill.dataset.status = 'configInvalid';
        feishuPill.textContent = '读取失败';
        feishuHint.textContent = e?.message || '无法加载飞书绑定状态';
        feishuHint.hidden = false;
        showFace('bound');
      }
    };
    void refreshFeishu();

    const formatScanError = (reason) => {
      if (!reason) return '扫码绑定失败，请重试';
      if (reason === 'expired') return '二维码已过期，请重新生成';
      if (reason === 'access_denied') return '已取消授权，请重新扫码';
      if (reason.includes('already bound to')) return `绑定冲突：${reason}`;
      return `扫码绑定失败（${reason}）`;
    };

    const beginScan = async () => {
      stopScanPoll();
      const token = activeScanToken;
      lastRenderedQrUrl = '';
      scanConsecutiveErrors = 0;
      scanQrBox.replaceChildren();
      scanCodeEl.textContent = '';
      scanCodeEl.hidden = true;
      scanRetryBtn.hidden = true;
      scanStatusEl.classList.remove('st-err');
      scanStatusEl.textContent = '正在生成飞书二维码…';
      showFace('scanning');

      let scanId = '';
      try {
        const data = await beginBotFeishuScan(currentBot.id);
        if (token !== activeScanToken || !feishuSec.isConnected) return;
        scanId = typeof data?.scanId === 'string' ? data.scanId : '';
        if (!scanId) throw new Error('missing_scan_id');
      } catch (e) {
        if (token !== activeScanToken || !feishuSec.isConnected) return;
        scanStatusEl.classList.add('st-err');
        scanStatusEl.textContent = formatScanError(e?.message || 'io');
        scanRetryBtn.hidden = false;
        return;
      }

      const pollOnce = async () => {
        if (token !== activeScanToken || !feishuSec.isConnected) {
          stopScanPoll();
          return;
        }
        try {
          const s = await fetchBotFeishuScanStatus(currentBot.id, scanId);
          if (token !== activeScanToken || !feishuSec.isConnected) return;
          scanConsecutiveErrors = 0;
          const st = typeof s?.state === 'string' ? s.state : '';
          if (st === 'qr_ready' || st === 'polling') {
            const qrUrl = typeof s.qrUrl === 'string' ? s.qrUrl : '';
            if (qrUrl && qrUrl !== lastRenderedQrUrl) {
              lastRenderedQrUrl = qrUrl;
              renderBotFeishuQr(scanQrBox, qrUrl);
            }
            const userCode = typeof s.userCode === 'string' ? s.userCode : '';
            if (userCode) {
              scanCodeEl.textContent = `确认码：${userCode}`;
              scanCodeEl.hidden = false;
            } else {
              scanCodeEl.hidden = true;
            }
            scanStatusEl.classList.remove('st-err');
            scanStatusEl.textContent = st === 'polling'
              ? '已扫码，请在飞书客户端确认授权…'
              : '请使用飞书 App 扫码确认绑定';
          } else if (st === 'done') {
            stopScanPoll();
            scanStatusEl.classList.remove('st-err');
            scanStatusEl.textContent = '绑定成功，正在同步连接…';
            await refreshFeishu();
            showFace('bound');
            feishuSaveState.textContent = '已绑定';
          } else if (st === 'failed') {
            stopScanPoll();
            scanStatusEl.classList.add('st-err');
            scanStatusEl.textContent = formatScanError(typeof s.error === 'string' ? s.error : 'io');
            scanRetryBtn.hidden = false;
          }
        } catch {
          scanConsecutiveErrors++;
          if (scanConsecutiveErrors >= 5) {
            stopScanPoll();
            scanStatusEl.classList.add('st-err');
            scanStatusEl.textContent = '状态轮询失败，请重试';
            scanRetryBtn.hidden = false;
          }
        }
      };

      await pollOnce();
      if (token === activeScanToken && feishuSec.isConnected && !scanFace.hidden && scanRetryBtn.hidden) {
        scanPollTimer = window.setInterval(() => {
          void pollOnce();
        }, 2000);
      }
    };

    feishuScanBtn.addEventListener('click', () => {
      void beginScan();
    });
    feishuRescanBtn.addEventListener('click', () => {
      void beginScan();
    });
    scanRetryBtn.addEventListener('click', () => {
      void beginScan();
    });
    scanCancelBtn.addEventListener('click', () => {
      stopScanPoll();
      scanQrBox.replaceChildren();
      showFace(lastIsBound ? 'bound' : 'unbound');
    });

    feishuUnbindBtn.addEventListener('click', () => {
      const runUnbind = async () => {
        stopScanPoll();
        feishuRescanBtn.disabled = true;
        feishuUnbindBtn.disabled = true;
        feishuHint.textContent = '';
        feishuHint.hidden = true;
        feishuSaveState.textContent = '解绑中…';
        try {
          await unbindBotFeishu(currentBot.id);
          feishuSaveState.textContent = '';
          await refreshFeishu();
          showFace('unbound');
        } catch (e) {
          feishuSaveState.textContent = '';
          feishuHint.textContent = e?.message || '解绑失败，请重试';
          feishuHint.hidden = false;
        } finally {
          feishuRescanBtn.disabled = false;
          feishuUnbindBtn.disabled = false;
        }
      };
      if (typeof window.__showConfirm === 'function') {
        window.__showConfirm(
          '解绑飞书',
          `确定解绑「${currentBot.name || 'Bot'}」的飞书应用吗？解绑后将立即断开该 Bot 的飞书长连接。`,
          runUnbind,
          { tone: 'danger' }
        );
      } else {
        void runUnbind();
      }
    });
  }

  let loadedModels = [];
  let loadedProjects = [];
  let loadedPlugins = [];

  const syncModelOptions = (models) => {
    const opts = [{ value: '', label: '跟随全局默认' }];
    const seen = new Set(['']);
    for (const m of models) {
      if (!m || !m.ref || seen.has(m.ref)) continue;
      seen.add(m.ref);
      const group = m.provider || (m.ref.includes('/') ? m.ref.split('/')[0] : '');
      const shortName = m.ref.includes('/') ? m.ref.split('/').slice(1).join('/') : m.ref;
      opts.push({
        value: m.ref,
        label: m.label || shortName,
        desc: m.description || (m.label ? shortName : ''),
        group,
      });
    }
    if (selectedModelRef && !seen.has(selectedModelRef)) {
      seen.add(selectedModelRef);
      const group = selectedModelRef.includes('/') ? selectedModelRef.split('/')[0] : '';
      opts.push({ value: selectedModelRef, label: selectedModelRef, group });
    }
    modelPicker.setOptions(opts);
    modelPicker.setValue(selectedModelRef);
    const subOpts = [
      { value: '', label: t('bot.subagentModelFollow') },
      ...opts.slice(1),
    ];
    if (selectedSubagentModelRef && !seen.has(selectedSubagentModelRef)) {
      const group = selectedSubagentModelRef.includes('/') ? selectedSubagentModelRef.split('/')[0] : '';
      subOpts.push({ value: selectedSubagentModelRef, label: selectedSubagentModelRef, group });
    }
    subagentModelPicker.setOptions(subOpts);
    subagentModelPicker.setValue(selectedSubagentModelRef);
  };

  const syncProjectOptions = (projects) => {
    const listToRender = [];
    const seen = new Set();
    for (const p of projects) {
      const pname = p && (p.name || p.id);
      const pid = p && p.id;
      if (!pname) continue;
      const valueKey = pid && selectedProjects.has(pid) ? pid : pname;
      if (seen.has(valueKey)) continue;
      seen.add(valueKey);
      seen.add(pname);
      if (pid) seen.add(pid);
      listToRender.push({ value: valueKey, label: pname, desc: p.workspace || '' });
    }
    for (const name of selectedProjects) {
      if (!seen.has(name)) {
        seen.add(name);
        listToRender.push({ value: name, label: name, desc: '悬空绑定（项目未挂载或已改名/卸载）' });
      }
    }
    projectsPicker.setOptions(listToRender);
    projectsPicker.setValue(Array.from(selectedProjects));
    if (!listToRender.length) {
      projectsPicker.setDisabled(true);
      const valEl = projectsPicker.trigger.querySelector('.stand-select-val');
      if (valEl) valEl.textContent = '暂无已挂载项目（可在项目面板添加后再绑定）';
    } else {
      projectsPicker.setDisabled(false);
    }
  };

  const syncPluginOptions = (plugins) => {
    const listToRender = [];
    const seen = new Set();
    for (const p of plugins) {
      const pname = p && p.name;
      if (!pname || p.type !== 'bot' || seen.has(pname)) continue;
      seen.add(pname);
      listToRender.push({ value: pname, label: pname, desc: p.description || '' });
    }
    for (const pname of selectedPlugins) {
      if (!seen.has(pname)) {
        seen.add(pname);
        listToRender.push({ value: pname, label: pname, desc: '已绑定插件' });
      }
    }
    pluginsPicker.setOptions(listToRender);
    pluginsPicker.setValue(Array.from(selectedPlugins));
    if (!listToRender.length) {
      pluginsPicker.setDisabled(true);
      const valEl = pluginsPicker.trigger.querySelector('.stand-select-val');
      if (valEl) valEl.textContent = '暂无可用 Bot 型插件';
    } else {
      pluginsPicker.setDisabled(false);
    }
  };

  void fetchAvailableModels().then((models) => {
    loadedModels = models;
    syncModelOptions(loadedModels);
  });
  void fetchAvailableProjects().then((projects) => {
    loadedProjects = projects;
    syncProjectOptions(loadedProjects);
  });
  void fetchAvailablePlugins().then((plugins) => {
    loadedPlugins = plugins;
    syncPluginOptions(loadedPlugins);
  });

  /** @type {HTMLButtonElement|null} */
  let sourceFabBtn = null;
  const syncSourceFab = (nextMode) => {
    if (!sourceFabBtn) return;
    const isSource = nextMode === 'source';
    const label = isSource ? '切换为渲染预览' : '切换为源码编辑';
    sourceFabBtn.title = label;
    sourceFabBtn.setAttribute('aria-label', label);
    sourceFabBtn.setAttribute('aria-pressed', isSource ? 'true' : 'false');
    const ic = document.createElement('i');
    ic.setAttribute('data-lucide', isSource ? 'eye' : 'code');
    ic.setAttribute('aria-hidden', 'true');
    sourceFabBtn.replaceChildren(ic);
    if (typeof lucide !== 'undefined') createIconsIn(sourceFabBtn);
  };
  const soulGroup = createBotSectionCard('Soul.md（该 Bot 独立人格设定）');
  soulGroup.card.classList.add('bot-profile-soul-card');
  const soulDoc = createMdDocToggle({
    value: '',
    placeholder: '加载中…',
    emptyText: '暂无 Soul.md 内容，点击左下角「源码」即可编写',
    disabled: true,
    rows: 10,
    hideToolbar: true,
    unclipped: true,
    textareaClass: 'bot-input bot-textarea bot-profile-soul-input',
    ariaLabel: 'Soul.md（该 Bot 独立人格设定）',
    onModeChange: syncSourceFab,
  });
  soulGroup.card.appendChild(soulDoc.root);
  modal.appendChild(soulGroup.sec);

  const errEl = document.createElement('div');
  errEl.className = 'bot-modal-error';
  modal.appendChild(errEl);

  fileInput.addEventListener('change', async () => {
    const file = fileInput.files?.[0];
    fileInput.value = '';
    if (!file) return;
    errEl.textContent = '';
    try {
      const cropped = await cropSquareAvatarDataUrl(file);
      const res = await uploadBotAvatar(currentBot.id, cropped);
      if (res && res.bot) {
        currentBot = res.bot;
        syncUpdatedBotCache(currentBot);
      } else if (res && res.avatarUrl) {
        currentBot = { ...currentBot, avatarUrl: res.avatarUrl };
        syncUpdatedBotCache(currentBot);
      }
      clearUploadedAvatar = false;
      usePixelBtn.hidden = !(typeof currentBot.avatarUrl === 'string' && currentBot.avatarUrl.trim());
      pixelEditor.refreshPreview();
      renderAvatar();
    } catch (e) {
      errEl.textContent = e?.message || '头像上传失败';
    }
  });

  void fetchBotProfile(currentBot.id)
    .then((data) => {
      if (data && data.bot) {
        currentBot = data.bot;
        nameInput.value = currentBot.name || '';
        heroNameEl.textContent = currentBot.name || 'Bot';
        modalTitle.textContent = currentBot.name || 'Bot';
        if (capsuleEl) capsuleEl.textContent = currentBot.name || 'Bot';
        introInput.value = currentBot.intro || '';
        selectedModelRef = currentBot.modelRef ? String(currentBot.modelRef).trim() : '';
        selectedSubagentModelRef = currentBot.subagentModelRef ? String(currentBot.subagentModelRef).trim() : '';
        selectedSafetyMode = currentBot.safetyMode ? String(currentBot.safetyMode).trim() : '';
        safetyModePicker.setValue(selectedSafetyMode, { silent: true });
        selectedProjects.clear();
        if (Array.isArray(currentBot.projectIds)) {
          for (const pid of currentBot.projectIds) selectedProjects.add(pid);
        }
        selectedPlugins.clear();
        if (Array.isArray(currentBot.plugins)) {
          for (const pl of currentBot.plugins) selectedPlugins.add(pl);
        }
        syncModelOptions(loadedModels);
        syncProjectOptions(loadedProjects);
        syncPluginOptions(loadedPlugins);
        if (!pixelDirty) {
          pixelEditor.setAvatar(currentBot.avatar || null);
        }
        usePixelBtn.hidden = !(typeof currentBot.avatarUrl === 'string' && currentBot.avatarUrl.trim()) || clearUploadedAvatar;
        renderAvatar();
      }
      soulDoc.setValue(typeof data?.soul === 'string' ? data.soul : '', {
        placeholder: '描述该 Bot 的身份、语气与行为边界（仅属于该 Bot）',
        disabled: false,
      });
    })
    .catch((e) => {
      soulDoc.setValue('', {
        placeholder: '加载 Soul 失败',
        disabled: false,
      });
      errEl.textContent = e?.message || '加载资料失败';
    });

  let hostEl = backdrop;
  let mobileSaveBtn = null;
  let backHandle = null;
  /** @type {{ destroy: () => void } | null} */
  let cornerFabs = null;
  const close = () => {
    closeBotInfoPopover();
    cleanupFeishuScan?.();
    backHandle?.release?.();
    cornerFabs?.destroy();
    cornerFabs = null;
    modelPicker.destroy();
    subagentModelPicker.destroy();
    projectsPicker.destroy();
    pluginsPicker.destroy();
    hostEl.remove();
    document.removeEventListener('keydown', onKey);
  };

  const closeBtn = createUiButton({
    icon: 'x',
    label: '关闭',
    title: '关闭',
    variant: 'pill',
    iconOnly: true,
    className: 'bot-profile-close-btn',
    onClick: close,
  });
  const saveBtn = createUiButton({
    icon: 'check',
    label: '保存',
    title: '保存',
    variant: 'primary',
    iconOnly: true,
    className: 'bot-profile-save-btn',
  });

  const onKey = (e) => {
    if (e.key === 'Escape') {
      if (activeBotInfoPopover) {
        closeBotInfoPopover();
        return;
      }
      close();
    }
  };
  document.addEventListener('keydown', onKey);

  const handleSave = async () => {
    const nextName = nameInput.value.trim();
    if (!nextName) {
      errEl.textContent = '请输入 Bot 名称';
      nameInput.focus();
      return;
    }
    errEl.textContent = '';
    saveBtn.disabled = true;
    if (mobileSaveBtn) mobileSaveBtn.disabled = true;
    try {
      const nextIntro = introInput.value.trim();
      const nextProjects = Array.from(selectedProjects);
      const nextPlugins = Array.from(selectedPlugins);
      const nextModelRef = selectedModelRef || null;
      const nextSubagentModelRef = selectedSubagentModelRef || null;
      const nextSafetyMode = selectedSafetyMode || null;
      const shouldExportPixelPng = pixelDirty && (!currentBot.avatarUrl || clearUploadedAvatar);
      const updatedBot = await updateBot(currentBot.id, {
        name: nextName,
        ...(pixelDirty ? { avatar: pixelEditor.getAvatar() } : {}),
        ...(shouldExportPixelPng ? { avatarDataUrl: pixelEditor.exportPngDataUrl() } : {}),
        ...(clearUploadedAvatar ? { avatarUrl: null } : {}),
        intro: nextIntro,
        projectIds: nextProjects,
        plugins: nextPlugins,
        modelRef: nextModelRef,
        subagentModelRef: nextSubagentModelRef,
        safetyMode: nextSafetyMode,
      });
      const res = await saveBotProfile(currentBot.id, {
        name: nextName,
        soul: soulDoc.getValue(),
        intro: nextIntro,
        projectIds: nextProjects,
        plugins: nextPlugins,
        modelRef: nextModelRef,
        subagentModelRef: nextSubagentModelRef,
        safetyMode: nextSafetyMode,
      });
      const finalBot = (res && res.bot) || updatedBot;
      if (finalBot) {
        currentBot = finalBot;
        const sid = currentBot.sessionId || `bot-sess-${currentBot.id}`;
        state.botSafetyDefaults ||= {};
        state.botSafetyDefaults[sid] = currentBot.safetyMode || '';
        syncUpdatedBotCache(currentBot);
        window.__composerCapsules?.refresh?.();
      }
      close();
    } catch (e) {
      errEl.textContent = e?.message || '保存失败，请重试';
      saveBtn.disabled = false;
      if (mobileSaveBtn) mobileSaveBtn.disabled = false;
    }
  };

  const sourceFabItem = {
    id: 'bot-profile-source-fab',
    icon: 'code',
    label: '切换为源码编辑',
    title: '切换为源码编辑',
    className: 'bot-profile-source-fab',
    pressed: false,
    onClick: () => {
      soulDoc.setMode(soulDoc.getMode() === 'preview' ? 'source' : 'preview');
    },
  };

  if (!currentBot.isDefault) {
    const dangerWrap = document.createElement('div');
    dangerWrap.className = 'pf-danger-section bot-profile-danger-section';
    const deleteBtn = document.createElement('button');
    deleteBtn.type = 'button';
    deleteBtn.className = 'pf-danger-btn bot-profile-delete-btn';
    deleteBtn.dataset.botProfileAction = 'delete';
    deleteBtn.textContent = t('profile.deleteBot');
    deleteBtn.addEventListener('click', () => {
      const targetBot = currentBot;
      if (!targetBot || targetBot.isDefault) return;
      const runDelete = async () => {
        deleteBtn.disabled = true;
        errEl.textContent = '';
        try {
          await deleteBot(targetBot.id);
          setCachedBots(getCachedBots().filter((b) => b.id !== targetBot.id));
          close();
          emit(window, EVENTS.BOT_CACHE_UPDATED);
          emit(window, EVENTS.BOT_DELETED, { botId: targetBot.id, sessionId: targetBot.sessionId || '' });
        } catch (e) {
          deleteBtn.disabled = false;
          errEl.textContent = e?.message || '删除失败，请重试';
        }
      };
      if (typeof window.__showConfirm === 'function') {
        window.__showConfirm(
          t('contacts.botDeleteTitle'),
          t('contacts.botDeleteConfirm', { name: targetBot.name || 'Bot' }),
          runDelete,
          { tone: 'danger' }
        );
      } else {
        void runDelete();
      }
    });
    dangerWrap.appendChild(deleteBtn);
    modal.appendChild(dangerWrap);
  }

  if (isMobile) {
    const subpage = document.createElement('section');
    subpage.className = 'mobile-subpage bot-mobile-subpage';
    subpage.dataset.subpage = 'bot-profile';
    subpage.setAttribute('role', 'dialog');
    subpage.setAttribute('aria-modal', 'true');
    subpage.setAttribute('aria-label', `${currentBot.name || 'Bot'} 资料`);
    hostEl = subpage;
    const header = buildPanelPageHeader({ label: currentBot.name || 'Bot', onBack: close });
    capsuleEl = header.querySelector('.mobile-panel-capsule');
    subpage.append(header, modal);
    cornerFabs = mountCornerFabs(subpage, {
      tr: [
        {
          id: 'bot-profile-save-fab',
          icon: 'check',
          label: '保存',
          className: 'ui-pill-btn-primary',
          onClick: handleSave,
        },
      ],
      bl: [sourceFabItem],
    });
    mobileSaveBtn = subpage.querySelector('#bot-profile-save-fab');
    sourceFabBtn = subpage.querySelector('#bot-profile-source-fab');
    document.body.appendChild(subpage);
  } else {
    backdrop.addEventListener('click', (e) => {
      if (e.target === backdrop) close();
    });
    saveBtn.addEventListener('click', handleSave);
    const actionsBar = document.createElement('div');
    actionsBar.className = 'ui-panel-fab-bar bot-profile-fab-bar';
    actionsBar.appendChild(createUiPillGroup([closeBtn, saveBtn], { ariaLabel: 'Bot 资料操作' }));
    const modalFrame = document.createElement('div');
    modalFrame.className = 'bot-profile-modal-frame';
    modalFrame.append(modal, actionsBar);
    cornerFabs = mountCornerFabs(modalFrame, {
      bl: [sourceFabItem],
    });
    sourceFabBtn = modalFrame.querySelector('#bot-profile-source-fab');
    backdrop.appendChild(modalFrame);
    document.body.appendChild(backdrop);
  }
  backHandle = registerOverlayBack('bot-profile', close, hostEl);
}

const botListCacheKey = () => deviceScopedKey('bot_list_cache');
const BOT_CACHE_TTL_MS = 60 * 1000;

let cachedBots = [];
let botsFetchedAt = 0;
let botsCacheAcct = '';
/** @type {Promise<any[]>|null} */
let botsFetchInFlight = null;
let savedMainSessionId = null;

function compactBotMeta(b) {
  return {
    id: b.id,
    name: b.name || '',
    sessionId: b.sessionId || `bot-sess-${b.id}`,
    avatar: b.avatar || null,
    avatarUrl: b.avatarUrl || '',
    intro: b.intro || '',
    plugins: Array.isArray(b.plugins) ? b.plugins : [],
    projectIds: Array.isArray(b.projectIds) ? b.projectIds : [],
    modelRef: b.modelRef || null,
    isDefault: Boolean(b.isDefault),
    sortOrder: Number.isFinite(b.sortOrder) ? b.sortOrder : 0,
    createdAt: b.createdAt || 0,
    updatedAt: b.updatedAt || 0,
  };
}

function writeBotSnapshot(bots) {
  if (!botEnabled()) return;
  const acct = getCacheAccount();
  const compact = (Array.isArray(bots) ? bots : []).filter((b) => b && b.id).map(compactBotMeta);
  if (isLocalStoreEnabled()) {
    writeRoster('bots', compact);
  }
  try {
    localStorage.setItem(botListCacheKey(), JSON.stringify({ acct, bots: compact }));
  } catch { /* private mode / quota */ }
}

function readBotSnapshot() {
  if (!botEnabled()) return [];
  const acct = getCacheAccount();
  if (isLocalStoreEnabled()) {
    const cached = readRoster('bots');
    if (cached && Array.isArray(cached.payload)) return cached.payload;
  }
  try {
    const raw = JSON.parse(localStorage.getItem(botListCacheKey()) || 'null');
    if (raw && raw.acct === acct && Array.isArray(raw.bots)) return raw.bots;
  } catch { /* non-critical */ }
  return [];
}

export function seedBotsFromCache() {
  if (!botEnabled()) return [];
  const acct = getCacheAccount();
  if (botsCacheAcct && botsCacheAcct !== acct) {
    cachedBots = [];
    botsFetchedAt = 0;
  }
  botsCacheAcct = acct;
  if (cachedBots.length > 0) return cachedBots;
  const snap = readBotSnapshot();
  if (snap.length > 0) {
    cachedBots = snap;
    syncMainSessionChrome();
  }
  return cachedBots;
}

export function setCachedBots(bots, { persist = true } = {}) {
  botsCacheAcct = getCacheAccount();
  cachedBots = Array.isArray(bots) ? bots : [];
  for (const b of cachedBots) syncBotSessionModelState(b);
  if (persist && botEnabled()) {
    writeBotSnapshot(cachedBots);
  }
  syncMainSessionChrome();
  emit(window, EVENTS.BOT_CACHE_UPDATED);
}

export async function ensureBotsLoaded({ force = false, emitUpdate = true } = {}) {
  if (!botEnabled()) return [];
  seedBotsFromCache();
  if (!force && botsFetchedAt > 0 && (Date.now() - botsFetchedAt) < BOT_CACHE_TTL_MS) {
    return cachedBots;
  }
  if (botsFetchInFlight) return botsFetchInFlight;
  botsFetchInFlight = (async () => {
    try {
      const list = await fetchBots();
      botsFetchedAt = Date.now();
      setCachedBots(list);
      if (emitUpdate) emit(window, EVENTS.BOT_CACHE_UPDATED);
      return cachedBots;
    } finally {
      botsFetchInFlight = null;
    }
  })();
  return botsFetchInFlight;
}

export function getCachedBots() {
  return cachedBots;
}

onMessage('botUpdated', (msg) => {
  const botId = typeof msg?.botId === 'string' ? msg.botId : '';
  if (!botId) return;
  const projectIds = Array.isArray(msg.projectIds) ? msg.projectIds : null;
  if (projectIds) {
    let found = false;
    const next = cachedBots.map((b) => {
      if (b.id === botId) {
        found = true;
        return { ...b, projectIds };
      }
      return b;
    });
    if (found) {
      setCachedBots(next);
      return;
    }
  }
  ensureBotsLoaded({ force: true }).catch(() => {});
});

export function getBotBySessionId(sessionId, botId = null) {
  if (!sessionId && !botId) return null;
  return (
    cachedBots.find(
      (b) => (botId && b.id === botId) || (sessionId && (b.sessionId || `bot-sess-${b.id}`) === sessionId)
    ) || null
  );
}

uiBridge.getBotDisplayNameForSession = (s) => {
  if (!s) return '';
  const match = getBotBySessionId(s.id, s.botId);
  return (match && match.name) || s.name || '新对话';
};

uiBridge.getActiveSessionBotScope = () => {
  const active = Array.isArray(state.sessions)
    ? state.sessions.find((s) => s.id === state.activeSessionId)
    : null;
  const botMatch = getBotBySessionId(state.activeSessionId, active?.botId);
  const kind = active?.sessionKind || (botMatch ? 'bot' : '');
  if (kind !== 'bot') {
    return { isResidentBot: false, botId: null, projectIds: null };
  }
  return {
    isResidentBot: true,
    botId: botMatch?.id || active?.botId || state.activeBotId || null,
    projectIds: botMatch && Array.isArray(botMatch.projectIds) ? botMatch.projectIds : null,
  };
};

function getDefaultBot() {
  if (!Array.isArray(cachedBots) || cachedBots.length === 0) return null;
  return (
    cachedBots.find((b) => b && (b.isDefault || b.id === 'bot-default')) ||
    cachedBots.find((b) => b && b.sessionId) ||
    null
  );
}

function isLegacyRootSession(s) {
  return Boolean(
    s &&
    !s.sessionKind &&
    !s.isBackground &&
    (!s.agentName || s.agentName === 'Nebula')
  );
}

function isMainSession(s) {
  return s && s.sessionKind !== 'bot' && s.sessionKind !== 'temp';
}

function rememberMainSessionIfApplicable() {
  const curId = state.activeSessionId;
  if (!curId || !Array.isArray(state.sessions)) return;
  const cur = state.sessions.find((s) => s.id === curId);
  if (isMainSession(cur)) {
    savedMainSessionId = curId;
  }
}

function renderTempSessionIcon(size = 22) {
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const p = document.createElementNS(svgNS, 'path');
  p.setAttribute('d', 'M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z');
  svg.appendChild(p);
  return svg;
}

function countActiveBgAgentsForSession(sid) {
  const agents = (sid && state.sessionBgAgents && state.sessionBgAgents[sid]) || null;
  if (!agents) return 0;
  let n = 0;
  for (const aid of Object.keys(agents)) {
    const a = agents[aid];
    if (!a || a.done || a.ended) continue;
    const st = String(a.status || '').toLowerCase();
    if (st === 'processing' || st === 'running' || a.active === true) n += 1;
  }
  return n;
}

function countActiveBgTasksForSession(sid) {
  if (!sid) return 0;
  if (state.bgTaskCountBySession && typeof state.bgTaskCountBySession[sid] === 'number') {
    return state.bgTaskCountBySession[sid];
  }
  const tasks = (state.sessionBgTasks && state.sessionBgTasks[sid]) || null;
  if (!Array.isArray(tasks)) return 0;
  const now = Date.now();
  return tasks.filter((t) => {
    if (!t) return false;
    if (t.evictAt && now >= t.evictAt) return false;
    return t.status === 'running' || t.status === 'cancelling' ||
      t.status === 'completed' || t.status === 'failed' || t.status === 'cancelled' ||
      (t.finishedAt && (now - t.finishedAt < 3000));
  }).length;
}

export function syncBotPillBadges(sid = state.activeSessionId) {
  const count = countActiveBgAgentsForSession(sid);
  document.querySelectorAll('.bot-topbar-pill [data-bot-action="bg-agents"] .bot-pill-badge').forEach((badge) => {
    badge.textContent = count > 99 ? '99+' : String(count);
    badge.hidden = count <= 0;
  });
  const taskCount = countActiveBgTasksForSession(sid);
  document.querySelectorAll('#temp-bg-tasks-btn .bot-pill-badge, #temp-mobile-topbar-pill [data-temp-action="bg-tasks"] .bot-pill-badge').forEach((badge) => {
    badge.textContent = taskCount > 99 ? '99+' : String(taskCount);
    badge.hidden = taskCount <= 0;
  });
}

let botTopbarPillBound = false;

/**
 * 顶栏右侧横排胶囊（最多 3 枚按钮：搜索 / 自动任务 / 后台智能体）。
 * 已移除第 4 枚「更多（...）」按钮及弹出菜单，保持与四角悬浮圆钮高度严格一致。
 */
function initBotTopbarPill() {
  if (botTopbarPillBound) return;
  botTopbarPillBound = true;
  const pill = document.getElementById('bot-topbar-pill');
  if (pill) {
    pill.addEventListener('click', (e) => {
      const btn = e.target instanceof Element ? e.target.closest('[data-bot-action]') : null;
      if (!btn) return;
      e.stopPropagation();
      const action = btn.getAttribute('data-bot-action');
      if (action === 'search') {
        document.getElementById('search-btn')?.click();
      } else if (action === 'auto-tasks') {
        document.getElementById('reminder-btn')?.click();
      } else if (action === 'bg-agents') {
        document.getElementById('bgagent-indicator')?.click();
      }
    });
  }
  window.addEventListener('nf:bg-agents-updated', () => syncBotPillBadges());
  window.addEventListener('nf:bg-tasks-updated', () => syncBotPillBadges());
}

let lastSyncedSessionId = null;

export function syncMainSessionChrome() {
  initBotTopbarPill();
  const mainEl = document.getElementById('main');
  if (!mainEl) return;
  if (botEnabled() && botsFetchedAt === 0 && !botsFetchInFlight && cachedBots.length === 0) {
    void ensureBotsLoaded().catch((err) => {
      console.warn('[botMode] ensureBotsLoaded failed:', err);
    });
  }
  const active = Array.isArray(state.sessions)
    ? state.sessions.find((s) => s.id === state.activeSessionId)
    : null;
  let botMatch = getBotBySessionId(state.activeSessionId, active?.botId);
  if (!botMatch && botEnabled() && isLegacyRootSession(active)) {
    botMatch = getDefaultBot();
  }
  const kind = active?.sessionKind || (botMatch ? 'bot' : '');
  // 缺席配置不显示 bot/temp 特殊会话壳；会话数据与侧栏条目仍留存。
  const isSpecial = botEnabled() && (kind === 'bot' || kind === 'temp');

  if (isSpecial) {
    mainEl.dataset.sessionKind = kind;
  } else {
    delete mainEl.dataset.sessionKind;
  }
  state.activeBotId = (isSpecial && kind === 'bot' && botMatch?.id) ? botMatch.id : null;

  const isBotSession = isSpecial && kind === 'bot';
  const isTempSession = isSpecial && kind === 'temp';
  const headerEl = document.getElementById('header');
  if (headerEl) {
    headerEl.classList.toggle('bot-frameless-header', isSpecial);
  }

  const pillEl = document.getElementById('bot-topbar-pill');
  if (pillEl) {
    pillEl.hidden = !isBotSession;
  }
  const tempBgBtn = document.getElementById('temp-bg-tasks-btn');
  if (tempBgBtn) {
    tempBgBtn.hidden = !isTempSession;
    if (!isTempSession) tempBgBtn.setAttribute('aria-expanded', 'false');
  }
  const bgDropdownEl = document.getElementById('bg-dropdown');
  if (bgDropdownEl) {
    bgDropdownEl.classList.toggle('bg-temp-tasks', isTempSession);
  }
  syncBotPillBadges(state.activeSessionId);

  uiBridge.setMobileChromeTaskHidden?.(kind === 'temp');

  const avatarEl = document.getElementById('bot-header-avatar');
  const agentAvatarBtn = document.getElementById('agent-avatar-btn');
  if (avatarEl) {
    avatarEl.replaceChildren();
    if (isBotSession && botMatch) {
      avatarEl.appendChild(renderBotAvatarNode(botMatch, 40));
      avatarEl.hidden = false;
      avatarEl.title = 'Bot 资料与 Soul';
      avatarEl.classList.add('bot-avatar-clickable', 'chat-avatar-clickable');
      avatarEl.setAttribute('role', 'button');
      avatarEl.tabIndex = 0;
      avatarEl.setAttribute('aria-label', `${botMatch?.name || 'Bot'} 资料`);
      avatarEl.style.cursor = 'pointer';
      avatarEl.removeAttribute('aria-disabled');
      const openProfile = () => { if (botMatch) openBotProfileModal(botMatch); };
      avatarEl.onclick = openProfile;
      avatarEl.onkeydown = (e) => {
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault();
          openProfile();
        }
      };
      if (agentAvatarBtn) agentAvatarBtn.style.display = 'none';
    } else if (isSpecial && kind === 'temp') {
      avatarEl.appendChild(renderTempSessionIcon(20));
      avatarEl.hidden = false;
      avatarEl.title = '临时会话（不保留长期编排上下文）';
      avatarEl.classList.remove('bot-avatar-clickable', 'chat-avatar-clickable');
      avatarEl.removeAttribute('role');
      avatarEl.removeAttribute('tabindex');
      avatarEl.removeAttribute('aria-label');
      avatarEl.style.cursor = 'default';
      avatarEl.setAttribute('aria-disabled', 'true');
      avatarEl.onclick = null;
      avatarEl.onkeydown = null;
      if (agentAvatarBtn) agentAvatarBtn.style.display = 'none';
    } else {
      avatarEl.hidden = true;
      avatarEl.classList.remove('bot-avatar-clickable', 'chat-avatar-clickable');
      avatarEl.removeAttribute('role');
      avatarEl.removeAttribute('tabindex');
      avatarEl.removeAttribute('aria-label');
      avatarEl.style.cursor = '';
      avatarEl.removeAttribute('aria-disabled');
      avatarEl.onclick = null;
      avatarEl.onkeydown = null;
      if (agentAvatarBtn) agentAvatarBtn.style.display = (botEnabled() && !state.activeSessionId) ? 'none' : '';
    }
  }

  const sessionNameEl = document.getElementById('session-name');
  if (sessionNameEl) {
    if (isSpecial) {
      sessionNameEl.textContent = (botMatch?.name || active?.name || '新对话');
      sessionNameEl.style.display = '';
    }
    if (isBotSession && botMatch) {
      sessionNameEl.title = 'Bot 资料与 Soul';
      sessionNameEl.onclick = () => openBotProfileModal(botMatch);
    } else {
      sessionNameEl.title = '';
      sessionNameEl.onclick = null;
    }
  }

  const nextSid = state.activeSessionId || null;
  if (nextSid !== lastSyncedSessionId) {
    lastSyncedSessionId = nextSid;
    window.dispatchEvent(new CustomEvent('nf:session-switched', { detail: { sessionId: nextSid } }));
  }
}

uiBridge.getBotForSession = (sid) => {
  if (!sid) return null;
  return getCachedBots().find((b) => b && b.sessionId === sid) || null;
};
uiBridge.renderBotAvatarNode = renderBotAvatarNode;
uiBridge.openBotProfileModal = openBotProfileModal;

export function returnToMainSession() {
  const sessions = Array.isArray(state.sessions) ? state.sessions : [];
  let target = null;
  if (botEnabled()) {
    const defaultBot = getDefaultBot();
    if (defaultBot) {
      const sid = defaultBot.sessionId || `bot-sess-${defaultBot.id}`;
      let botSession = sessions.find((s) => s && (s.id === sid || s.botId === defaultBot.id));
      if (!botSession) {
        botSession = {
          id: sid,
          name: defaultBot.name || 'Spider',
          sessionKind: 'bot',
          botId: defaultBot.id,
          createdAt: defaultBot.createdAt || Date.now(),
          updatedAt: defaultBot.updatedAt || Date.now(),
        };
        state.sessions = [botSession, ...sessions];
      }
      syncBotSessionModelState(defaultBot);
      target = botSession;
    } else {
      target =
        sessions.find((s) => s && s.botId === 'bot-default') ||
        sessions.find((s) => s && s.sessionKind === 'bot') ||
        null;
    }
    if (!target) {
      const prevId = state.activeSessionId;
      if (prevId) {
        saveSessionScrollState(prevId, chatViews.primary?.dom?.chat);
        saveInputDraft(prevId);
      }
      state.activeSessionId = null;
      resetChatForActiveSession();
      restoreInputDraft(null);
      syncMainSessionChrome();
      queueMicrotask(() => syncMainSessionChrome());
      window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId: null } }));
      if (botsFetchedAt === 0 && !botsFetchInFlight) {
        void ensureBotsLoaded()
          .then(() => {
            if (!state.activeSessionId && getDefaultBot()) returnToMainSession();
          })
          .catch(() => {});
      }
      return;
    }
  } else {
    target =
      (savedMainSessionId && sessions.find((s) => s.id === savedMainSessionId && isMainSession(s))) ||
      sessions.find(isMainSession);
    if (!target) return;
  }
  const prevId = state.activeSessionId;
  if (prevId && prevId !== target.id) {
    saveSessionScrollState(prevId, chatViews.primary?.dom?.chat);
    saveInputDraft(prevId);
  }
  state.activeSessionId = target.id;
  clearBotUnread(target.id);
  resetChatForActiveSession();
  if (prevId !== target.id) {
    restoreInputDraft(target.id);
  }
  syncMainSessionChrome();
  queueMicrotask(() => syncMainSessionChrome());
  window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId: target.id } }));
  emit(window, EVENTS.NEBFLOW_ROOT_NAME_CHANGE);
}

function handleBotDeletedTransition(botId, sessionId) {
  if (botId && cachedBots.some((b) => b && b.id === botId)) {
    setCachedBots(cachedBots.filter((b) => b && b.id !== botId));
  }
  const wasActive = Boolean(
    state.activeSessionId &&
    ((sessionId && state.activeSessionId === sessionId) || (botId && state.activeBotId === botId))
  );
  if (Array.isArray(state.sessions)) {
    state.sessions = state.sessions.filter(
      (s) => !(s && ((sessionId && s.id === sessionId) || (botId && s.botId === botId)))
    );
  }
  if (wasActive) {
    returnToMainSession();
    uiBridge.popMobilePage?.();
  }
}

if (typeof window !== 'undefined') {
  window.addEventListener(EVENTS.BOT_DELETED, (e) => {
    const detail = /** @type {CustomEvent} */ (e)?.detail || {};
    handleBotDeletedTransition(detail.botId || '', detail.sessionId || '');
  });
}

export function openSessionInMainWindow(sessionMeta) {
  if (!sessionMeta || !sessionMeta.id) return;
  const prevId = state.activeSessionId;
  emit(window, 'AGENT_VIEW_REQUESTED', { sessionId: sessionMeta.id });
  rememberMainSessionIfApplicable();
  if (!Array.isArray(state.sessions)) state.sessions = [];
  if (!state.sessions.some((s) => s.id === sessionMeta.id)) {
    state.sessions = [sessionMeta, ...state.sessions];
  }
  if (prevId && prevId !== sessionMeta.id) {
    saveSessionScrollState(prevId, chatViews.primary?.dom?.chat);
    saveInputDraft(prevId);
  }
  state.activeSessionId = sessionMeta.id;
  captureMainUnreadOnOpen(sessionMeta.id, getBotSessionUnreadCount(sessionMeta.id));
  clearBotUnread(sessionMeta.id);
  resetChatForActiveSession();
  if (prevId !== sessionMeta.id) {
    restoreInputDraft(sessionMeta.id);
  }
  syncMainSessionChrome();
  queueMicrotask(() => syncMainSessionChrome());
  window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId: sessionMeta.id } }));
  if (document.body.classList.contains('mobile-layer')) {
    uiBridge.focusMobileChatDock?.();
  }
}

export function openBotSession(bot) {
  if (!bot || !botEnabled()) return;
  const freshBot = (bot.id && cachedBots.find((b) => b && b.id === bot.id)) || bot;
  if (!cachedBots.some((b) => b.id === freshBot.id)) {
    cachedBots = [freshBot, ...cachedBots];
  }
  syncBotSessionModelState(freshBot);
  const sid = freshBot.sessionId || `bot-sess-${freshBot.id}`;
  openSessionInMainWindow({
    id: sid,
    botId: freshBot.id,
    name: freshBot.name || 'Bot',
    sessionKind: 'bot',
    createdAt: freshBot.createdAt || Date.now(),
    updatedAt: freshBot.updatedAt || Date.now(),
    hasUnread: false,
  });
}

/** @type {Promise<any> | null} */
let createTempInFlight = null;
/** @type {Map<string, Promise<string | null>>} */
const pendingTempWaiters = new Map();

export function isPendingTempSessionId(sid) {
  return typeof sid === 'string' && sid.startsWith('pending-temp-');
}

/** @param {string} sid @returns {Promise<string | null>} */
export function awaitPendingTempSession(sid) {
  if (!isPendingTempSessionId(sid)) return Promise.resolve(sid || null);
  return pendingTempWaiters.get(sid) || Promise.resolve(null);
}

function setTempCreateFabBusy(busy) {
  const btns = document.querySelectorAll('.bot-fab-wrap[data-bot-fab="messages"] .bot-fab-btn--bubble');
  for (const btn of btns) {
    if (btn instanceof HTMLButtonElement) {
      btn.disabled = busy;
      btn.classList.toggle('is-creating', busy);
      if (busy) btn.setAttribute('aria-busy', 'true');
      else btn.removeAttribute('aria-busy');
    }
  }
}

/** @param {{ initialDraft?: string }} [opts] */
export function createTempSession(opts = {}) {
  if (createTempInFlight) return createTempInFlight;

  const prevId = state.activeSessionId;
  const pendingId = `pending-temp-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
  const now = Date.now();
  const pendingMeta = {
    id: pendingId,
    name: '新对话',
    sessionKind: 'temp',
    createdAt: now,
    updatedAt: now,
    hasUnread: false,
    _pending: true,
    _justCreated: true,
  };

  setTempCreateFabBusy(true);
  rememberMainSessionIfApplicable();
  openSessionInMainWindow(pendingMeta);

  const initialDraft = typeof opts?.initialDraft === 'string' ? opts.initialDraft : '';
  if (initialDraft && chatViews.primary?.dom?.input) {
    chatViews.primary.dom.input.value = initialDraft;
    chatViews.primary.dom.input.dispatchEvent(new Event('input', { bubbles: true }));
  }

  /** @type {(id: string | null) => void} */
  let resolveWaiter = () => {};
  const waiter = new Promise((resolve) => {
    resolveWaiter = resolve;
  });
  pendingTempWaiters.set(pendingId, waiter);

  const run = (async () => {
    try {
      const res = await fetch('/api/sessions', {
        method: 'POST',
        credentials: 'same-origin',
        headers: apiHeaders(true),
        body: JSON.stringify({ name: '新对话', sessionKind: 'temp' }),
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const meta = await res.json();
      if (!meta || !meta.id) throw new Error('Invalid session response');

      const realMeta = { ...meta, sessionKind: meta.sessionKind || 'temp', _justCreated: true };
      if (Array.isArray(state.sessions)) {
        const idx = state.sessions.findIndex((s) => s && s.id === pendingId);
        if (idx >= 0) {
          state.sessions = [
            ...state.sessions.slice(0, idx),
            realMeta,
            ...state.sessions.slice(idx + 1).filter((s) => s && s.id !== realMeta.id),
          ];
        } else if (!state.sessions.some((s) => s && s.id === realMeta.id)) {
          state.sessions = [realMeta, ...state.sessions];
        }
      } else {
        state.sessions = [realMeta];
      }

      if (state.activeSessionId === pendingId) {
        state.activeSessionId = realMeta.id;
        if (chatViews.primary) {
          chatViews.primary.sessionId = realMeta.id;
        }
        syncMainSessionChrome();
        queueMicrotask(() => syncMainSessionChrome());
        window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId: realMeta.id } }));
      }

      resolveWaiter(realMeta.id);
      emit(window, EVENTS.BOT_TEMP_SESSION_CREATED, { session: realMeta });
      return meta;
    } catch (err) {
      const liveDraft = (state.activeSessionId === pendingId && chatViews.primary?.dom?.input)
        ? chatViews.primary.dom.input.value
        : initialDraft;

      if (Array.isArray(state.sessions)) {
        state.sessions = state.sessions.filter((s) => s && s.id !== pendingId);
      }

      resolveWaiter(null);

      if (state.activeSessionId === pendingId) {
        const prevMeta = prevId && Array.isArray(state.sessions)
          ? state.sessions.find((s) => s && s.id === prevId)
          : null;
        if (prevMeta) {
          state.activeSessionId = prevMeta.id;
          resetChatForActiveSession();
          restoreInputDraft(prevMeta.id);
          syncMainSessionChrome();
          queueMicrotask(() => syncMainSessionChrome());
          window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId: prevMeta.id } }));
        } else {
          returnToMainSession();
        }
      }

      if (typeof window !== 'undefined' && typeof window.__showToast === 'function') {
        window.__showToast('创建临时会话失败，请重试', 'error', {
          closable: true,
          action: {
            label: '重试',
            onClick: () => {
              void createTempSession({ initialDraft: liveDraft }).catch(() => {});
            },
          },
        });
      }
      throw err;
    } finally {
      pendingTempWaiters.delete(pendingId);
      createTempInFlight = null;
      setTempCreateFabBusy(false);
    }
  })();

  createTempInFlight = run;
  return run;
}

function createDashedBubbleSvg() {
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2.1');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const arcs = [
    'M 6.2 7.2 A 7.5 7.5 0 0 1 17.8 7.2',
    'M 19.3 10.6 A 7.5 7.5 0 0 1 14.2 19.1',
    'M 10.4 19.3 L 4.5 20.5 L 5.7 15.2 A 7.5 7.5 0 0 1 4.7 10.6',
  ];
  for (const d of arcs) {
    const p = document.createElementNS(svgNS, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
  }
  return svg;
}

function createArchiveBoxSvg() {
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2.1');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const rect = document.createElementNS(svgNS, 'rect');
  rect.setAttribute('x', '3');
  rect.setAttribute('y', '4');
  rect.setAttribute('width', '18');
  rect.setAttribute('height', '4');
  rect.setAttribute('rx', '1');
  svg.appendChild(rect);
  for (const d of ['M 5 8 v 10 a 2 2 0 0 0 2 2 h 10 a 2 2 0 0 0 2 -2 V 8', 'M 10 12 h 4']) {
    const p = document.createElementNS(svgNS, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
  }
  return svg;
}

function mountPanelFab({ panelId, fabKey, label, items = null, onClick = null, iconType = 'plus', align = 'right' }) {
  const panel = document.getElementById(panelId);
  if (!panel || document.querySelector(`.bot-fab-wrap[data-bot-fab="${fabKey}"]`)) return;

  const wrap = document.createElement('div');
  wrap.className = align === 'left' ? 'bot-fab-wrap bot-fab-wrap--left' : 'bot-fab-wrap';
  wrap.dataset.botFab = fabKey;

  const btn = document.createElement('button');
  btn.type = 'button';
  const modCls = iconType === 'bubble'
    ? ' bot-fab-btn--bubble'
    : (iconType === 'archive' ? ' bot-fab-btn--archive' : '');
  btn.className = `canvas-button stand-fab g2-fab ask-fab-base bot-fab-btn${modCls}`;
  btn.title = label;
  btn.setAttribute('aria-label', label);
  const iconEl = iconType === 'bubble'
    ? createDashedBubbleSvg()
    : (iconType === 'archive' ? createArchiveBoxSvg() : createPlusIcon());
  btn.appendChild(iconEl);

  if (Array.isArray(items) && items.length > 0) {
    const menu = document.createElement('div');
    menu.className = 'bot-fab-menu';
    menu.setAttribute('role', 'menu');
    menu.hidden = true;

    function setOpen(open) {
      menu.hidden = !open;
      btn.setAttribute('aria-expanded', open ? 'true' : 'false');
    }

    for (const entry of items) {
      const item = document.createElement('button');
      item.type = 'button';
      item.className = 'bot-fab-menu-item';
      item.setAttribute('role', 'menuitem');
      item.textContent = entry.label;
      item.addEventListener('click', (e) => {
        e.stopPropagation();
        setOpen(false);
        entry.onAction();
      });
      menu.appendChild(item);
    }

    btn.setAttribute('aria-expanded', 'false');
    btn.setAttribute('aria-haspopup', 'menu');
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      setOpen(menu.hidden);
    });

    document.addEventListener('click', (e) => {
      if (!menu.hidden && e.target instanceof Node && !wrap.contains(e.target)) setOpen(false);
    });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !menu.hidden) setOpen(false);
    });

    wrap.append(menu, btn);
  } else {
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      if (typeof onClick === 'function') onClick();
    });
    wrap.appendChild(btn);
  }

  panel.appendChild(wrap);
}

export function initBotFabs() {
  if (!botFabConfigBound) {
    botFabConfigBound = true;
    onMessage('configData', () => {
      syncMainSessionChrome();
      if (botEnabled()) {
        initBotFabs();
        emit(window, EVENTS.BOT_FEATURE_ENABLED);
      } else {
        document.querySelectorAll('.bot-fab-wrap').forEach((el) => el.remove());
        emit(window, EVENTS.BOT_FEATURE_DISABLED);
      }
    });
  }

  if (!botEnabled()) return;

  mountPanelFab({
    panelId: 'panel-contacts',
    fabKey: 'contacts',
    label: '添加 Bot 或朋友',
    iconType: 'plus',
    items: [
      { label: '添加 Bot', onAction: () => openCreateBotModal() },
      {
        label: '添加朋友',
        onAction: () => {
          const input = document.querySelector('#panel-contacts .fm-search-input');
          if (input instanceof HTMLInputElement) {
            input.scrollIntoView({ block: 'center', behavior: 'smooth' });
            input.focus();
          }
        },
      },
    ],
  });

  mountPanelFab({
    panelId: 'panel-messages',
    fabKey: 'messages',
    label: '发起临时会话',
    iconType: 'bubble',
    onClick: () => {
      void createTempSession().catch((err) => {
        console.warn('[botMode] createTempSession failed:', err);
      });
    },
  });

  mountPanelFab({
    panelId: 'panel-messages',
    fabKey: 'messages-archive',
    label: t('messages.openArchive'),
    iconType: 'archive',
    align: 'left',
    onClick: () => {
      emit(window, EVENTS.BOT_ARCHIVE_VIEW_OPEN, { open: true });
    },
  });
}
