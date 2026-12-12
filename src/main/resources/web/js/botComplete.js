// botComplete.js — `@` 补全的数据面（Bot + 好友 + 群聊 + 设备）+ provider 注册 + 头像/点击兜底.
//
// 与 `#` 项目（mentionComplete.js）共用 tokenComplete.js 单一补全引擎：
//   · `@` 触发统一补全列表（展示头像/设备图标、名字、类型徽标 Bot/好友/群聊/设备 与简要说明），选中插入 `@<名称> `；
//   · 共享 Bot 快照（botMode.js getCachedBots / ensureBotsLoaded）、好友/群聊快照与设备花名册（deviceRoster.js）；
//   · 图片头像加载失败走 capture-phase error 监听，自动退回首字圆形徽标，零内联 JS。

import { ensureBotsLoaded, getCachedBots, openBotProfileModal, renderBotAvatarNode } from './botMode.js';
import { createAvatarElement } from './avatarRender.js';
import { getDeviceRoster, getDeviceRosterSnapshot } from './deviceRoster.js';
import { getFriends as fetchFriendsApi, getGroups as fetchGroupsApi, friendStateSnapshot } from './friendsApi.js';
import { registerProvider, rankCandidates } from './tokenComplete.js';
import { EVENTS } from './events.js';
import { botEnabled } from './featureFlags.js';
import { t } from './i18n.js';
import { mentionKindLabel } from './mentionKindLabels.js';

let botsListGen = 0;
/** @type {Array<() => void> | null} */
let arrivalCbs = null;

let cachedFriendsList = [];
let cachedGroupsList = [];
let socialFetchedAt = 0;
let socialInFlight = null;
const SOCIAL_CACHE_TTL_MS = 30_000;

function notifyBotsArrival() {
  const targets = getMentionTargetsSnapshot();
  if (targets.length === 0 || !arrivalCbs) return;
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

window.addEventListener('fm-friends-changed', () => {
  socialFetchedAt = 0;
  cachedFriendsList = [];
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
 * 归一设备花名册（self + peers，按 id / 小写名去重；self 恒在且在线）。
 * @param {any} roster
 * @returns {Array<{id: string, name: string, platform: string, userDescription: string, online: boolean, isSelf: boolean}>}
 */
function collectRosterDevices(roster) {
  if (!roster) return [];
  const out = [];
  const seenIds = new Set();
  const seenNames = new Set();
  const pushDevice = (d, isSelf) => {
    if (!d) return;
    const id = String(d.id || '').trim();
    const name = String(d.name || id).trim();
    if (!name) return;
    const lname = name.toLowerCase();
    if ((id && seenIds.has(id)) || seenNames.has(lname)) return;
    if (id) seenIds.add(id);
    seenNames.add(lname);
    out.push({
      id,
      name,
      platform: typeof d.platform === 'string' ? d.platform.trim() : '',
      userDescription: typeof d.userDescription === 'string' ? d.userDescription.trim() : '',
      online: isSelf ? true : d.online === true,
      isSelf,
    });
  };
  if (roster.self) pushDevice(roster.self, true);
  if (Array.isArray(roster.peers)) {
    for (const p of roster.peers) pushDevice(p, false);
  }
  return out;
}

/**
 * 同步读取已缓存的好友 + 群聊 + Bot + 设备统一候选目标（供输入框芯片、消息渲染与整块退格识别）。
 * @returns {Array<{kind: 'bot'|'friend'|'group'|'device', id: string, name: string, avatarUrl?: string, avatar?: any, platform?: string, online?: boolean, isSelf?: boolean, raw: any}>}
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
  for (const d of collectRosterDevices(getDeviceRosterSnapshot())) {
    out.push({
      kind: 'device',
      id: d.id,
      name: d.name,
      platform: d.platform,
      online: d.online,
      isSelf: d.isSelf,
      raw: d,
    });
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

/** 预热 Bot / 好友 / 群聊 / 设备清单（静默，永不 reject）。 */
export function preheatBots() {
  if (botEnabled()) {
    void ensureBotsLoaded().catch(() => []);
  }
  void ensureSocialLoaded()
    .then(({ friends, groups }) => {
      if ((friends && friends.length > 0) || (groups && groups.length > 0)) {
        botsListGen++;
        notifyBotsArrival();
      }
    })
    .catch(() => ({ friends: [], groups: [] }));
  void getDeviceRoster()
    .then((roster) => {
      if (collectRosterDevices(roster).length > 0) {
        botsListGen++;
        notifyBotsArrival();
      }
    })
    .catch(() => null);
}

/**
 * 订阅「@ 提及目标清单首次非空到达」（每页加载最多一次）。
 * @param {() => void} cb
 */
export function onBotsArrival(cb) {
  if (getMentionTargetsSnapshot().length > 0) {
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
 * 构建好友头像 DOM（收口到 createAvatarElement 单一源，与通讯录/消息列表完全一致）。
 * @param {any} friend
 * @param {number} [size]
 * @returns {HTMLElement}
 */
export function createFriendMentionAvatarElement(friend, size = 18) {
  const el = createAvatarElement(friend, size);
  el.classList.add('friend-mention-avatar');
  el.style.width = `${size}px`;
  el.style.height = `${size}px`;
  el.style.fontSize = `${Math.max(9, Math.round(size * 0.56))}px`;
  return el;
}

/**
 * 构建群聊头像 DOM（收口到 createAvatarElement 单一源）。
 * @param {any} group
 * @param {number} [size]
 * @returns {HTMLElement}
 */
export function createGroupMentionAvatarElement(group, size = 18) {
  const title = String(group?.title || group?.groupId || 'G').trim() || 'G';
  const el = createAvatarElement({ name: title, avatarUrl: group?.avatarUrl || '' }, size);
  el.classList.add('group-mention-avatar');
  el.style.width = `${size}px`;
  el.style.height = `${size}px`;
  el.style.fontSize = `${Math.max(9, Math.round(size * 0.56))}px`;
  return el;
}

/**
 * 根据平台/设备名选择设备图标类型（smartphone / laptop / monitor）。
 * @param {string} [platform]
 * @param {string} [name]
 * @returns {'smartphone'|'laptop'|'monitor'}
 */
export function resolveDeviceIconType(platform, name) {
  const p = String(platform || '').toLowerCase();
  const n = String(name || '').toLowerCase();
  if (p.includes('ios') || p.includes('android') || p.includes('phone') || p.includes('mobile') || n.includes('iphone') || n.includes('ipad') || n.includes('pixel')) {
    return 'smartphone';
  }
  if (p.includes('mac') || p.includes('darwin') || n.includes('macbook') || n.includes('laptop')) {
    return 'laptop';
  }
  return 'monitor';
}

/**
 * 构建设备提及图标 DOM（Lucide monitor/laptop/smartphone 矢量图标，无头像绿点；离线态用图标次级色）。
 * @param {any} device
 * @param {number} [size]
 * @returns {HTMLSpanElement}
 */
export function createDeviceMentionIconElement(device, size = 18) {
  const wrap = document.createElement('span');
  const online = device?.isSelf ? true : device?.online !== false;
  wrap.className = 'device-mention-icon' + (online ? '' : ' is-offline');
  wrap.style.width = `${size}px`;
  wrap.style.height = `${size}px`;
  wrap.setAttribute('aria-hidden', 'true');

  const iconType = resolveDeviceIconType(device?.platform, device?.name);
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  const iconSize = Math.max(12, Math.round(size * 0.72));
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', String(iconSize));
  svg.setAttribute('height', String(iconSize));
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');

  const addEl = (tag, attrs) => {
    const el = document.createElementNS(svgNS, tag);
    for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, v);
    svg.appendChild(el);
  };
  if (iconType === 'smartphone') {
    addEl('rect', { width: '14', height: '20', x: '5', y: '2', rx: '2', ry: '2' });
    addEl('path', { d: 'M12 18h.01' });
  } else if (iconType === 'laptop') {
    addEl('path', { d: 'M20 16V7a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v9m16 0H4m16 0 1.28 2.55a1 1 0 0 1-.9 1.45H3.62a1 1 0 0 1-.9-1.45L4 16' });
  } else {
    addEl('rect', { width: '20', height: '14', x: '2', y: '3', rx: '2' });
    addEl('line', { x1: '8', x2: '16', y1: '21', y2: '21' });
    addEl('line', { x1: '12', x2: '12', y1: '17', y2: '21' });
  }

  wrap.appendChild(svg);
  return wrap;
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
  const [{ friends, groups }, roster] = await Promise.all([
    ensureSocialLoaded(),
    getDeviceRoster().catch(() => null),
  ]);

  const botItems = bots.map((b) => {
    const intro = typeof b.intro === 'string' ? b.intro.trim() : '';
    const projects = Array.isArray(b.projectIds) ? b.projectIds.filter(Boolean) : [];
    const subtitle = intro || (projects.length ? projects.join(', ') : '');
    return {
      kind: 'bot',
      name: b.name,
      badges: [{ text: mentionKindLabel('bot'), kind: 'bot' }],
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
        badges: [{ text: mentionKindLabel('friend'), kind: 'friend' }],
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
      // 成员数是文案不是标识：`mention.groupMembers` 词条两语言表都已登记，
      // 原先的 `|| ${count} 人` 兜底是死代码（缺键时 t() 返回键名，真值 ⇒ 永不触发）。
      const subtitle = Number.isFinite(count) && count > 0
        ? t('mention.groupMembers', { count })
        : groupId;
      return {
        kind: 'group',
        name,
        badges: [{ text: mentionKindLabel('group'), kind: 'group' }],
        subtitle,
        detail: [title, groupId].filter(Boolean).join(' '),
        createdAt: Number.isFinite(g.updatedAt) ? Number(g.updatedAt) : 0,
        renderAvatar: () => createGroupMentionAvatarElement(g, 20),
        ref: g,
      };
    });

  const devices = collectRosterDevices(roster);
  const deviceItems = devices.map((d) => {
    const statusLabel = d.isSelf
      ? (t('mention.deviceSelf') || '本机')
      : (d.online ? (t('mention.deviceOnline') || '在线') : (t('mention.deviceOffline') || '离线'));
    const subtitle = [statusLabel, d.platform, d.userDescription].filter(Boolean).join(' · ');
    return {
      kind: 'device',
      name: d.name,
      badges: [{ text: mentionKindLabel('device'), kind: 'device' }],
      subtitle,
      detail: [d.name, d.id, d.platform, d.userDescription].filter(Boolean).join(' '),
      createdAt: d.isSelf ? 2 : (d.online ? 1 : 0),
      renderAvatar: () => createDeviceMentionIconElement(d, 20),
      ref: d,
    };
  });

  return [...botItems, ...friendItems, ...groupItems, ...deviceItems];
}

// ── provider 注册（`@` Bot + 好友 + 群聊 + 设备）────────────────────────────────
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
  const mentionKind = tag.getAttribute('data-mention-kind') || 'bot';
  if (mentionKind !== 'bot') return;
  const botId = tag.getAttribute('data-bot-id') || '';
  const botName = tag.getAttribute('data-bot-name') || '';
  const bots = getBotsSnapshot();
  const bot = bots.find((b) => (botId && b.id === botId) || (botName && b.name.toLowerCase() === botName.toLowerCase()));
  if (bot) {
    openBotProfileModal(bot);
  }
});
