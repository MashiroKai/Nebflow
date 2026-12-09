// botComplete.js — `@` 补全的数据面（Bot + 好友 + 群聊）+ provider 注册 + 头像/点击兜底.
//
// 与 `#` 项目（mentionComplete.js）共用 tokenComplete.js 单一补全引擎：
//   · `@` 触发统一补全列表（展示头像、名字、类型徽标 Bot/好友/群聊 与简要说明），选中插入 `@<名称> `；
//   · 共享 Bot 快照（botMode.js getCachedBots / ensureBotsLoaded）与好友/群聊快照；
//   · 图片头像加载失败走 capture-phase error 监听，自动退回首字圆形徽标，零内联 JS。

import { ensureBotsLoaded, getCachedBots, openBotProfileModal, renderBotAvatarNode } from './botMode.js';
import { getFriends as fetchFriendsApi, getGroups as fetchGroupsApi, friendStateSnapshot } from './friendsApi.js';
import { registerProvider, rankCandidates } from './tokenComplete.js';
import { EVENTS } from './events.js';
import { botEnabled } from './featureFlags.js';
import { t } from './i18n.js';

let botsListGen = 0;
/** @type {Array<() => void> | null} */
let arrivalCbs = null;

let cachedFriendsList = [];
let cachedGroupsList = [];
let socialFetchedAt = 0;
let socialInFlight = null;
const SOCIAL_CACHE_TTL_MS = 30_000;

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
 * 同步读取已缓存的好友 + 群聊 + Bot 统一候选目标（供输入框芯片与整块退格识别）。
 * @returns {Array<{kind: 'bot'|'friend'|'group', id: string, name: string, avatarUrl?: string, avatar?: any, raw: any}>}
 */
export function getMentionTargetsSnapshot() {
  const out = [];
  for (const b of getBotsSnapshot()) {
    out.push({ kind: 'bot', id: b.id || '', name: b.name, avatarUrl: b.avatarUrl, avatar: b.avatar, raw: b });
  }
  const snap = friendStateSnapshot();
  const friends = cachedFriendsList.length > 0 ? cachedFriendsList : (Array.isArray(snap?.friends) ? snap.friends : []);
  for (const f of friends) {
    if (!f) continue;
    const name = String(f.remark || f.name || f.displayName || f.neblinkId || f.username || '').trim();
    if (!name) continue;
    out.push({ kind: 'friend', id: f.userId || '', name, avatarUrl: f.avatarUrl || f.avatar, raw: f });
  }
  for (const g of cachedGroupsList) {
    if (!g) continue;
    const gid = String(g.conversationId || g.groupId || '').trim();
    const name = String(g.title || gid).trim();
    if (!name) continue;
    out.push({ kind: 'group', id: gid, name, raw: g });
  }
  return out;
}

async function ensureSocialLoaded() {
  const snap = friendStateSnapshot();
  if (Array.isArray(snap?.friends) && snap.friends.length > 0 && cachedFriendsList.length === 0) {
    cachedFriendsList = snap.friends;
  }
  const now = Date.now();
  if (socialFetchedAt > 0 && now - socialFetchedAt < SOCIAL_CACHE_TTL_MS) {
    return { friends: cachedFriendsList, groups: cachedGroupsList };
  }
  if (socialInFlight) return socialInFlight;
  socialInFlight = Promise.all([
    fetchFriendsApi().then((r) => (Array.isArray(r?.friends) ? r.friends : [])).catch(() => cachedFriendsList),
    fetchGroupsApi().then((r) => (Array.isArray(r) ? r : (Array.isArray(r?.groups) ? r.groups : []))).catch(() => cachedGroupsList),
  ]).then(([friends, groups]) => {
    cachedFriendsList = friends;
    cachedGroupsList = groups;
    socialFetchedAt = Date.now();
    return { friends, groups };
  }).finally(() => {
    socialInFlight = null;
  });
  return socialInFlight;
}

/**
 * Bot 清单代次 —— 每次 BOT_CACHE_UPDATED 自增，供消息渲染 LRU 缓存防陈旧。
 * @returns {number}
 */
export function getBotsListGen() {
  return botsListGen;
}

/** 预热 Bot / 好友 / 群聊清单（静默，永不 reject）。 */
export function preheatBots() {
  if (botEnabled()) {
    void ensureBotsLoaded().catch(() => []);
  }
  void ensureSocialLoaded().catch(() => ({ friends: [], groups: [] }));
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

/**
 * 构建好友头像 DOM（优先图片，失败走 capture-phase error 退回首字圆形徽标）。
 * @param {any} friend
 * @param {number} [size]
 * @returns {HTMLElement}
 */
export function createFriendMentionAvatarElement(friend, size = 18) {
  const displayName = String(friend?.remark || friend?.displayName || friend?.username || 'F').trim() || 'F';
  const url = typeof friend?.avatarUrl === 'string' ? friend.avatarUrl.trim() : '';
  if (url) {
    const img = document.createElement('img');
    img.className = 'bot-mention-avatar-img friend-mention-avatar-img';
    img.src = url;
    img.alt = displayName;
    img.width = size;
    img.height = size;
    img.style.width = `${size}px`;
    img.style.height = `${size}px`;
    img.style.borderRadius = '50%';
    img.style.objectFit = 'cover';
    img.dataset.botName = displayName;
    return img;
  }
  const span = createBotInitialAvatar(displayName, size);
  span.classList.add('kind-friend');
  return span;
}

/**
 * 构建群聊头像 DOM（首字/群徽标圆形节点）。
 * @param {any} group
 * @param {number} [size]
 * @returns {HTMLElement}
 */
export function createGroupMentionAvatarElement(group, size = 18) {
  const title = String(group?.title || group?.groupId || 'G').trim() || 'G';
  const span = createBotInitialAvatar(title, size);
  span.classList.add('kind-group');
  return span;
}

async function loadMentionCandidates() {
  let bots = [];
  if (botEnabled()) {
    bots = getBotsSnapshot();
    if (bots.length === 0) {
      try {
        await ensureBotsLoaded();
        bots = getBotsSnapshot();
      } catch (_) {
        bots = getBotsSnapshot();
      }
    }
  }
  const { friends, groups } = await ensureSocialLoaded();

  const botItems = bots.map((b) => {
    const intro = typeof b.intro === 'string' ? b.intro.trim() : '';
    const projects = Array.isArray(b.projectIds) ? b.projectIds.filter(Boolean) : [];
    const subtitle = intro || (projects.length ? projects.join(', ') : '');
    return {
      kind: 'bot',
      name: b.name,
      badges: [t('mention.kindBot') || 'Bot'],
      subtitle,
      detail: [intro, ...projects].filter(Boolean).join(' '),
      createdAt: Number.isFinite(b.updatedAt) ? Number(b.updatedAt) : (Number.isFinite(b.createdAt) ? Number(b.createdAt) : 0),
      renderAvatar: () => createBotMentionAvatarElement(b, 20),
      ref: b,
    };
  });

  const friendItems = (Array.isArray(friends) ? friends : [])
    .filter((f) => f && (f.remark || f.name || f.displayName || f.neblinkId || f.username))
    .map((f) => {
      const remark = typeof f.remark === 'string' ? f.remark.trim() : '';
      const displayName = typeof (f.name || f.displayName) === 'string' ? (f.name || f.displayName).trim() : '';
      const username = typeof (f.neblinkId || f.username) === 'string' ? (f.neblinkId || f.username).trim() : '';
      const email = typeof f.email === 'string' ? f.email.trim() : '';
      const name = remark || displayName || username;
      const subParts = [];
      if (remark && displayName && remark !== displayName) subParts.push(displayName);
      if (username) subParts.push('@' + username);
      return {
        kind: 'friend',
        name,
        badges: [t('mention.kindFriend') || '好友'],
        subtitle: subParts.join(' · '),
        detail: [remark, displayName, username, email].filter(Boolean).join(' '),
        createdAt: Number.isFinite(f.updatedAt) ? Number(f.updatedAt) : 0,
        renderAvatar: () => createFriendMentionAvatarElement(f, 20),
        ref: f,
      };
    });

  const groupItems = (Array.isArray(groups) ? groups : [])
    .filter((g) => g && (g.title || g.conversationId || g.groupId))
    .map((g) => {
      const title = typeof g.title === 'string' ? g.title.trim() : '';
      const groupId = typeof (g.conversationId || g.groupId) === 'string' ? (g.conversationId || g.groupId).trim() : '';
      const name = title || groupId;
      const count = Number(g.memberCount);
      const subtitle = Number.isFinite(count) && count > 0
        ? (t('mention.groupMembers', { count }) || `${count} 人`)
        : groupId;
      return {
        kind: 'group',
        name,
        badges: [t('mention.kindGroup') || '群聊'],
        subtitle,
        detail: [title, groupId].filter(Boolean).join(' '),
        createdAt: Number.isFinite(g.updatedAt) ? Number(g.updatedAt) : 0,
        renderAvatar: () => createGroupMentionAvatarElement(g, 20),
        ref: g,
      };
    });

  return [...botItems, ...friendItems, ...groupItems];
}

// ── provider 注册（`@` Bot + 好友 + 群聊）────────────────────────────────────
registerProvider({
  id: 'bot',
  trigger: '@',
  titleKey: 'botComplete.title',
  emptyKey: 'botComplete.noMatch',
  load: loadMentionCandidates,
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
