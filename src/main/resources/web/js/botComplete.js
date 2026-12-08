// botComplete.js — `@` Bot 补全的数据面 + provider 注册 + 头像/点击兜底.
//
// 与 `#` 项目（mentionComplete.js）共用 tokenComplete.js 单一补全引擎：
//   · `@` 触发 Bot 补全列表（展示 Bot 头像、名字与简要说明），选中插入 `@<Bot名> `；
//   · 共享 Bot 快照（botMode.js getCachedBots / ensureBotsLoaded）与 `botListGen`
//     代次供渲染侧（utils.js `@bot` 头像+名字胶囊）与输入框芯片（composerBotChips.js）共用；
//   · 图片头像加载失败走 capture-phase error 监听，自动退回首字圆形徽标，零内联 JS。

import { ensureBotsLoaded, getCachedBots, openBotProfileModal, renderBotAvatarNode } from './botMode.js';
import { registerProvider, rankCandidates } from './tokenComplete.js';
import { EVENTS } from './events.js';
import { botEnabled } from './featureFlags.js';

let botsListGen = 0;
/** @type {Array<() => void> | null} */
let arrivalCbs = null;

function notifyBotsArrival() {
  const bots = getBotsSnapshot();
  if (bots.length === 0 || !arrivalCbs) return;
  const cbs = arrivalCbs;
  arrivalCbs = null;
  for (const fn of cbs) {
    try { fn(); } catch (_) { /* ignore broken subscriber */ }
  }
}

window.addEventListener(EVENTS.BOT_CACHE_UPDATED, () => {
  botsListGen++;
  notifyBotsArrival();
});

/**
 * 当前已缓存的 Bot 清单（只读快照）。
 * @returns {Array<{id?: string, name: string, intro?: string, avatarUrl?: string, avatar?: any, projectIds?: string[], updatedAt?: number, createdAt?: number}>}
 */
export function getBotsSnapshot() {
  if (!botEnabled()) return [];
  const list = getCachedBots();
  return Array.isArray(list) ? list.filter((b) => b && typeof b.name === 'string' && b.name.trim()) : [];
}

/**
 * Bot 清单代次 —— 每次 BOT_CACHE_UPDATED 自增，供消息渲染 LRU 缓存防陈旧。
 * @returns {number}
 */
export function getBotsListGen() {
  return botsListGen;
}

/** 预热 Bot 清单（静默，永不 reject）。 */
export function preheatBots() {
  if (!botEnabled()) return;
  void ensureBotsLoaded().catch(() => []);
}

/**
 * 订阅「Bot 清单首次非空到达」（每页加载最多一次）。
 * @param {() => void} cb
 */
export function onBotsArrival(cb) {
  if (getBotsSnapshot().length > 0) {
    cb();
    return;
  }
  (arrivalCbs ??= []).push(cb);
}

/**
 * 构建 Bot 首字兜底头像节点（当头像 URL 缺失或加载失败、且无有效像素头像时使用）。
 * @param {string} name
 * @param {number} [size]
 * @returns {HTMLSpanElement}
 */
export function createBotInitialAvatar(name, size = 18) {
  const span = document.createElement('span');
  span.className = 'bot-mention-avatar-fallback';
  span.style.width = `${size}px`;
  span.style.height = `${size}px`;
  span.style.fontSize = `${Math.max(9, Math.round(size * 0.56))}px`;
  const ch = String(name || 'B').trim().charAt(0).toUpperCase() || 'B';
  span.textContent = ch;
  span.setAttribute('aria-hidden', 'true');
  return span;
}

/**
 * 构建补全下拉 / 输入框芯片使用的 Bot 头像 DOM（优先图片/像素 SVG，异常时首字兜底）。
 * @param {any} bot
 * @param {number} [size]
 * @returns {HTMLElement}
 */
export function createBotMentionAvatarElement(bot, size = 18) {
  if (!bot) return createBotInitialAvatar('B', size);
  const hasUrl = typeof bot.avatarUrl === 'string' && bot.avatarUrl.trim().length > 0;
  const hasAvatar = bot.avatar && (Array.isArray(bot.avatar.pattern) && bot.avatar.pattern.length > 0 || bot.avatar.color);
  if (hasUrl || hasAvatar) {
    const node = renderBotAvatarNode(bot, size);
    if (node instanceof HTMLImageElement) {
      node.classList.add('bot-mention-avatar-img');
      node.dataset.botName = String(bot.name || 'B');
    } else {
      node.classList.add('bot-mention-avatar-svg');
    }
    return /** @type {HTMLElement} */ (/** @type {unknown} */ (node));
  }
  return createBotInitialAvatar(bot.name || 'B', size);
}

async function loadBotCandidates() {
  if (!botEnabled()) return [];
  let bots = getBotsSnapshot();
  if (bots.length === 0) {
    try {
      await ensureBotsLoaded();
      bots = getBotsSnapshot();
    } catch (_) {
      bots = getBotsSnapshot();
    }
  }
  return bots.map((b) => {
    const intro = typeof b.intro === 'string' ? b.intro.trim() : '';
    const projects = Array.isArray(b.projectIds) ? b.projectIds.filter(Boolean) : [];
    const subtitle = intro || (projects.length ? projects.join(', ') : '');
    return {
      name: b.name,
      subtitle,
      detail: [intro, ...projects].filter(Boolean).join(' '),
      createdAt: Number.isFinite(b.updatedAt) ? Number(b.updatedAt) : (Number.isFinite(b.createdAt) ? Number(b.createdAt) : 0),
      renderAvatar: () => createBotMentionAvatarElement(b, 20),
      ref: b,
    };
  });
}

// ── provider 注册（`@` Bot）────────────────────────────────────────────────
registerProvider({
  id: 'bot',
  trigger: '@',
  titleKey: 'botComplete.title',
  emptyKey: 'botComplete.noMatch',
  load: loadBotCandidates,
  rank: (items, query) => rankCandidates(items, query),
  insertText: (item) => '@' + item.name,
});

// ── 头像加载失败兜底（capture-phase error，零内联 onerror）──────────────────
document.addEventListener('error', (e) => {
  const target = e.target;
  if (!(target instanceof HTMLImageElement)) return;
  if (!target.classList.contains('bot-mention-avatar-img')) return;
  const size = target.width || parseInt(target.style.width || '18', 10) || 18;
  const botName = target.dataset.botName || target.alt || 'B';
  target.replaceWith(createBotInitialAvatar(botName, size));
}, true);

// ── 点击会话气泡里的 `@bot` 打开 Bot 资料卡 ────────────────────────────────
document.addEventListener('click', (e) => {
  const target = e.target;
  if (!(target instanceof Element)) return;
  const tag = target.closest('.bot-mention-tag');
  if (!tag) return;
  const botId = tag.getAttribute('data-bot-id') || '';
  const botName = tag.getAttribute('data-bot-name') || '';
  const bots = getBotsSnapshot();
  const bot = bots.find((b) => (botId && b.id === botId) || (botName && b.name.toLowerCase() === botName.toLowerCase()));
  if (bot) {
    openBotProfileModal(bot);
  }
});
