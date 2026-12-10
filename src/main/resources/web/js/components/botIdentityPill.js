/**
 * botIdentityPill.js — 全站唯一「Bot 头像 + 名字胶囊」单点组件与实时联动中心。
 *
 * 规范（design-language/references/frontend/bot-identity-pill-spec.md）：
 * 1. 所有 Bot 名称与头像展示必须通过 `botId` 从统一 Bot store（cachedBots）实时解析最新
 *    `name` 与 `avatarUrl` / `avatar`（含 `updatedAt` 版本参数与设备路由参数）。
 * 2. 禁止在业务面板中直接读取 `botNames` 历史快照、裸文本拼接或自行拼装 `<img>`/点状占位。
 * 3. 全局订阅 `BOT_CACHE_UPDATED` / `BOT_LIST_CHANGED` / `BOT_DELETED`，任意 Bot 改名、换头像
 *    或列表更新时，页面所有已挂载胶囊零刷新同步更新。
 */

import { EVENTS } from '../events.js';
import {
  ensureBotsLoaded,
  getBotBySessionId,
  getCachedBots,
  renderBotAvatarNode,
} from '../botMode.js';

const ATTR_PILL = 'data-bot-identity-pill';
const ATTR_BOT_ID = 'data-bot-id';
const ATTR_SIZE = 'data-bot-pill-size';
const ATTR_FALLBACK_NAME = 'data-bot-pill-fallback-name';
const ATTR_TITLE_PREFIX = 'data-bot-pill-title-prefix';
const ATTR_SHOW_AVATAR = 'data-bot-pill-show-avatar';
const ATTR_SHOW_NAME = 'data-bot-pill-show-name';

let syncListenerMounted = false;
const fallbackRegistry = new WeakMap();

function escAttr(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

function escText(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

/**
 * 规范化 botId：去除首尾空白与可选 `bot:` 前缀。
 * @param {string|null|undefined} rawId
 * @returns {string}
 */
export function normalizeBotId(rawId) {
  const s = String(rawId ?? '').trim();
  if (!s) return '';
  return s.replace(/^bot:/i, '');
}

/**
 * 通过 `botId` 从统一 Bot store 实时解析最新身份（名称 + 头像）。
 * @param {string|null|undefined} botId
 * @param {{ name?: string, botName?: string, avatarUrl?: string, avatar?: any, updatedAt?: string|number, sessionId?: string }} [fallback]
 * @returns {{ id: string, bot: any, name: string, displayName: string, avatarUrl: string, avatar: any, updatedAt: string|number, isLive: boolean }}
 */
export function resolveBotIdentity(botId, fallback = {}) {
  const cleanId = normalizeBotId(botId);
  const fb = fallback && typeof fallback === 'object' ? fallback : {};
  const list = getCachedBots();
  let bot = null;
  if (cleanId && Array.isArray(list)) {
    bot = list.find((b) => b && b.id === cleanId) || null;
  }
  if (!bot && fb.sessionId) {
    bot = getBotBySessionId(fb.sessionId, cleanId || null);
  }

  const fbName = String(fb.name || fb.botName || '').trim();
  const displayName = (bot && typeof bot.name === 'string' && bot.name.trim())
    ? bot.name.trim()
    : (fbName || cleanId || 'Bot');

  // 一旦命中实时 store，严格以 store 的 avatarUrl 为准（包含清空头像后回退像素头像的情况）
  const avatarUrl = bot
    ? (typeof bot.avatarUrl === 'string' ? bot.avatarUrl.trim() : '')
    : (typeof fb.avatarUrl === 'string' ? fb.avatarUrl.trim() : '');
  const avatar = bot
    ? (bot.avatar || null)
    : (fb.avatar || null);
  const updatedAt = bot
    ? (bot.updatedAt ?? '')
    : (fb.updatedAt ?? '');

  return {
    id: (bot && bot.id) || cleanId,
    bot,
    name: displayName,
    displayName,
    avatarUrl,
    avatar,
    updatedAt,
    isLive: !!bot,
  };
}

/**
 * 实时解析单个 Bot 显示名称。
 * @param {string|null|undefined} botId
 * @param {string} [fallbackName]
 * @returns {string}
 */
export function resolveBotDisplayName(botId, fallbackName = '') {
  return resolveBotIdentity(botId, { name: fallbackName }).displayName;
}

/**
 * 按统一标准渲染 Bot 头像节点（优先实时 store，回退 fallback）。
 * @param {string|Record<string, any>} botIdOrObj
 * @param {number} [size]
 * @param {Record<string, any>} [fallback]
 * @returns {HTMLElement|SVGElement}
 */
export function renderBotAvatar(botIdOrObj, size = 36, fallback = {}) {
  if (typeof botIdOrObj === 'string') {
    const resolved = resolveBotIdentity(botIdOrObj, fallback);
    return renderBotAvatarNode(resolved, size);
  }
  if (botIdOrObj && typeof botIdOrObj === 'object') {
    const id = botIdOrObj.id || botIdOrObj.botId || '';
    if (id) {
      const resolved = resolveBotIdentity(id, { ...botIdOrObj, ...fallback });
      return renderBotAvatarNode(resolved, size);
    }
    return renderBotAvatarNode(botIdOrObj, size);
  }
  return renderBotAvatarNode(fallback || null, size);
}

function applyPillState(el) {
  if (!el || el.nodeType !== 1) return;
  const botId = el.getAttribute(ATTR_BOT_ID) || '';
  const size = Math.max(12, Number(el.getAttribute(ATTR_SIZE)) || 16);
  const fallbackName = el.getAttribute(ATTR_FALLBACK_NAME) || '';
  const titlePrefix = el.getAttribute(ATTR_TITLE_PREFIX) || '';
  const showAvatar = el.getAttribute(ATTR_SHOW_AVATAR) !== '0';
  const showName = el.getAttribute(ATTR_SHOW_NAME) !== '0';
  const storedFb = fallbackRegistry.get(el) || {};

  const resolved = resolveBotIdentity(botId, {
    ...storedFb,
    name: fallbackName || storedFb.name || '',
  });

  if (showAvatar) {
    let avWrap = el.querySelector(':scope > .bot-identity-pill-av');
    if (!avWrap) {
      avWrap = document.createElement('span');
      avWrap.className = 'bot-identity-pill-av';
      el.prepend(avWrap);
    }
    avWrap.style.width = `${size}px`;
    avWrap.style.height = `${size}px`;
    avWrap.replaceChildren(renderBotAvatarNode(resolved, size));
  }

  if (showName) {
    let nameEl = el.querySelector(':scope > .bot-identity-pill-name');
    if (!nameEl) {
      nameEl = document.createElement('span');
      nameEl.className = 'bot-identity-pill-name';
      el.appendChild(nameEl);
    }
    nameEl.textContent = resolved.displayName;
  }

  const titleText = titlePrefix ? `${titlePrefix}${resolved.displayName}` : resolved.displayName;
  if (titleText) el.setAttribute('title', titleText);
}

/**
 * 同步更新指定容器内所有已挂载的统一 Bot 胶囊（注入实时头像与最新名称）。
 * @param {ParentNode} [root]
 */
export function hydrateBotIdentityPills(root = document) {
  ensureBotIdentitySyncMounted();
  const scope = root && typeof root.querySelectorAll === 'function' ? root : document;
  const list = scope.querySelectorAll(`[${ATTR_PILL}="1"]`);
  for (const el of list) {
    applyPillState(el);
  }
  if (list.length > 0 && getCachedBots().length === 0) {
    ensureBotsLoaded().catch(() => {});
  }
}

/**
 * 全局同步页面中所有已挂载的统一 Bot 胶囊。
 */
export function syncAllBotIdentityPills() {
  hydrateBotIdentityPills(document);
}

/**
 * 确保全局 Bot 更新监听仅挂载一次；任意 Bot 改名/换头像/列表更新后立即零刷新同步全部胶囊。
 */
export function ensureBotIdentitySyncMounted() {
  if (syncListenerMounted || typeof window === 'undefined') return;
  syncListenerMounted = true;
  const onSync = () => syncAllBotIdentityPills();
  window.addEventListener(EVENTS.BOT_CACHE_UPDATED, onSync);
  window.addEventListener(EVENTS.BOT_LIST_CHANGED, onSync);
  window.addEventListener(EVENTS.BOT_DELETED, onSync);
}

/**
 * 订阅 Bot 身份更新事件（供列表/卡片外围容器在增删或重排序时联动）。
 * @param {(ev: Event) => void} listener
 * @returns {() => void}
 */
export function subscribeBotIdentityUpdates(listener) {
  if (typeof listener !== 'function' || typeof window === 'undefined') return () => {};
  ensureBotIdentitySyncMounted();
  window.addEventListener(EVENTS.BOT_CACHE_UPDATED, listener);
  window.addEventListener(EVENTS.BOT_LIST_CHANGED, listener);
  window.addEventListener(EVENTS.BOT_DELETED, listener);
  return () => {
    window.removeEventListener(EVENTS.BOT_CACHE_UPDATED, listener);
    window.removeEventListener(EVENTS.BOT_LIST_CHANGED, listener);
    window.removeEventListener(EVENTS.BOT_DELETED, listener);
  };
}

/**
 * 创建统一「Bot 头像 + 名字胶囊」DOM 节点。
 * @param {{
 *   botId?: string,
 *   fallbackName?: string,
 *   fallbackAvatar?: any,
 *   fallbackAvatarUrl?: string,
 *   size?: number,
 *   variant?: 'default'|'compact'|'inline',
 *   titlePrefix?: string,
 *   className?: string,
 *   showAvatar?: boolean,
 *   showName?: boolean,
 * }} [opts]
 * @returns {HTMLSpanElement}
 */
export function createBotIdentityPill(opts = {}) {
  ensureBotIdentitySyncMounted();
  const {
    botId = '',
    fallbackName = '',
    fallbackAvatar = null,
    fallbackAvatarUrl = '',
    size = 16,
    variant = 'default',
    titlePrefix = '',
    className = '',
    showAvatar = true,
    showName = true,
  } = opts || {};

  const cleanId = normalizeBotId(botId);
  const el = document.createElement('span');
  const classes = ['bot-identity-pill'];
  if (variant && variant !== 'default') classes.push(`bot-identity-pill--${variant}`);
  if (className) classes.push(...String(className).trim().split(/\s+/).filter(Boolean));
  el.className = classes.join(' ');

  el.setAttribute(ATTR_PILL, '1');
  el.setAttribute(ATTR_BOT_ID, cleanId);
  el.setAttribute(ATTR_SIZE, String(size));
  if (fallbackName) el.setAttribute(ATTR_FALLBACK_NAME, String(fallbackName));
  if (titlePrefix) el.setAttribute(ATTR_TITLE_PREFIX, String(titlePrefix));
  el.setAttribute(ATTR_SHOW_AVATAR, showAvatar ? '1' : '0');
  el.setAttribute(ATTR_SHOW_NAME, showName ? '1' : '0');

  if (fallbackAvatar || fallbackAvatarUrl || fallbackName) {
    fallbackRegistry.set(el, {
      name: fallbackName,
      avatar: fallbackAvatar,
      avatarUrl: fallbackAvatarUrl,
    });
  }

  applyPillState(el);
  if (getCachedBots().length === 0) {
    ensureBotsLoaded().catch(() => {});
  }
  return el;
}

/**
 * 生成统一「Bot 头像 + 名字胶囊」HTML 字符串（插入 DOM 后需配合 `hydrateBotIdentityPills(container)` 挂载实时头像）。
 * @param {{
 *   botId?: string,
 *   fallbackName?: string,
 *   fallbackAvatar?: any,
 *   fallbackAvatarUrl?: string,
 *   size?: number,
 *   variant?: 'default'|'compact'|'inline',
 *   titlePrefix?: string,
 *   className?: string,
 *   showAvatar?: boolean,
 *   showName?: boolean,
 * }} [opts]
 * @returns {string}
 */
export function botIdentityPillHtml(opts = {}) {
  ensureBotIdentitySyncMounted();
  const {
    botId = '',
    fallbackName = '',
    fallbackAvatar = null,
    fallbackAvatarUrl = '',
    size = 16,
    variant = 'default',
    titlePrefix = '',
    className = '',
    showAvatar = true,
    showName = true,
  } = opts || {};

  const cleanId = normalizeBotId(botId);
  const resolved = resolveBotIdentity(cleanId, {
    name: fallbackName,
    avatar: fallbackAvatar,
    avatarUrl: fallbackAvatarUrl,
  });

  const classes = ['bot-identity-pill'];
  if (variant && variant !== 'default') classes.push(`bot-identity-pill--${variant}`);
  if (className) classes.push(...String(className).trim().split(/\s+/).filter(Boolean));

  const titleText = titlePrefix ? `${titlePrefix}${resolved.displayName}` : resolved.displayName;
  const avHtml = showAvatar
    ? `<span class="bot-identity-pill-av" style="width:${Number(size) || 16}px;height:${Number(size) || 16}px"></span>`
    : '';
  const nameHtml = showName
    ? `<span class="bot-identity-pill-name">${escText(resolved.displayName)}</span>`
    : '';

  return `<span class="${escAttr(classes.join(' '))}" ${ATTR_PILL}="1" ${ATTR_BOT_ID}="${escAttr(cleanId)}" ${ATTR_SIZE}="${Number(size) || 16}"${fallbackName ? ` ${ATTR_FALLBACK_NAME}="${escAttr(fallbackName)}"` : ''}${titlePrefix ? ` ${ATTR_TITLE_PREFIX}="${escAttr(titlePrefix)}"` : ''} ${ATTR_SHOW_AVATAR}="${showAvatar ? '1' : '0'}" ${ATTR_SHOW_NAME}="${showName ? '1' : '0'}" title="${escAttr(titleText)}">${avHtml}${nameHtml}</span>`;
}
