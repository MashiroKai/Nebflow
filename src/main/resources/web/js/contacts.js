// contacts.js — Contacts panel (friends-messaging-spec §3.1).
// Search by Username or email (submit-style, no incremental search; 含 @ 判
// 邮箱、否则 Username——双识别语义上移服务端，前端单框单 q)，「新的朋友」
// request inbox (incoming + outgoing), friend list. Badges: pending incoming
// count on #contacts-btn (pure-badge model, [U3]).
import { t } from './i18n.js';
import { createIconsIn, escapeHtml } from './utils.js';
import { getNeblinkState, presenceBadgeHTML, onNeblinkStatus, platformDisplay } from './neblink.js';
import { setActivityBadge, openLoginModal } from './activityBar.js';
// R2（③ 更正轮）：本模块的验证键也要接**链路态**——判据唯一真源 = `state.js` 的
// `connected`（主对话框 `ws.js:119` / 会话窗 `messages.js:1160` / dropbox
// `dropbox.js:299` 三处同源），断连/重连两拍由 ws.js 的回调派发（禁第二份判据）。
import { onMessage, onDisconnect, onReconnect } from './ws.js';
import state from './state.js';
import * as api from './friendsApi.js';
// 设备会话统一批 MVP-1（2026-09-15）：设备段入本面板。数据源/开窗入口都从
// messages.js 取（设备会话的唯一属主面），本面板只做**行渲染**（禁第二份取数）。
import { openChatWithFriend, fmtTime, isFriendTrusted, setFriendTrusted, devicePeers, deviceLabel, openDeviceChat } from './messages.js';
// 群组一期（friendgroups 客户端腿）：建群对话框 + 群取数/可用性 = friendGroups.js
// 唯一属主；本面板只挂入口（fail-closed，主卡 G-2）与入站群邀请区。
import { openCreateGroupDialog, refreshGroups, groupsAvailable, groupErrToast } from './friendGroups.js';
import { showPopupMenu } from './contextMenu.js';
import { enhanceConvRowSwipe } from './components/convSwipeActions.js';
// 件一（2026-11-02）「好友/群 Profile 双描述」：Profile 面唯一属主 + 检索谓词叶子。
// 谓词单开在 `descSearch.js`（零依赖叶子）—— 三个过滤面共用一份，禁各写一套 includes。
import { openFriendProfile } from './profileFace.js';
import { descMatches } from './descSearch.js';
import { deleteBot, renderBotAvatarNode, openBotSession, openBotProfileModal, openCreateBotModal, setCachedBots, seedBotsFromCache, ensureBotsLoaded, getCachedBots } from './botMode.js';

// ⑥ 信任好友封存（作者裁定 2026-09-12）：静态常量，非配置读取、不过 latch。
// bot 段发布隐藏（bot-release-hide 批，作者 2026-12-03 13:01）：配置通道开关，缺省封存。
import { TRUST_SEALED, botEnabled } from './featureFlags.js';
import { EVENTS, emit } from './events.js';
import { h, setHtmlTree } from './dom.js';
// ⑤ 中文输入收归（作者裁定 2026-09-12）：组字判定唯一来源 = imeGuard.js。
// 本模块三个面：搜索框 / 验证附言 / ⑦ 备注行内编辑器（新增面必须同批接入，
// 否则就是第 16 个分叉点）。
// 设备平级批 2026-10-31（作者令）：设备段顶部的「本机 版本·通道·commit」更新卡
// **整块退役**（版本读数设置侧栏脚已有：`sidebar.js` serverVersion 面）——本机
// 改为以普通设备条目出现在设备分组（数据源 = `devicePeers()` 本机前置支，
// `updateCard.js` 模块连同其 i18n 键组/CSS 规则一并删除，零死键死规则）。
// ⑨-6（作者 2026-09-12 预授权令）：本模块两个裸键（已看请求 / 拉黑镜像）迁入
// `key()` 品牌命名空间；存量值经 branding.js 的 LEGACY_IRREGULAR 启动即迁移。
import { key } from './branding.js';
import { bindImeGuard, isImeComposing, commitEnter } from './imeGuard.js';
// 搜索字段壳（desktop-search-field 批）：与手机常驻条/桌面消息面板同一构建器。
import { buildFieldShell } from './socialSearchCore.js';
// 头像渲染单点（sessperf Phase B · 2026-09-20）：本文件此前的第二份 `avatarEl`
// 已收敛到 `avatarRender.avatarNodeFor`（判据：两份实现必然漂移）。
import { avatarNodeFor, attachAvatarFallback, avatarFallbackText, renderDefaultAvatarGlyph } from './avatarRender.js';
// 本地优先名册层（sessperf Phase B · 2026-09-20）：好友列表首帧来源 = 本地层
// 快照（同步、零网络），网络腿降为增量核对 —— 唯一属主 `localStore.js`。
import { readRoster, writeRoster, isLocalStoreEnabled } from './localStore.js';

let friends = [];
let incoming = [];
let outgoing = [];
let groupInvites = [];      // 入站群邀请（契约端点 GET /api/groups/invites → {incoming}；归一后
                            // [{inviteId,groupId,title,inviter:{userId,neblinkId,name,avatarUrl},createdAt}]）
let requestsExpanded = false;
// ②（作者 2026-09-15）：「Device 最好是想 New Friends 一样放在点进展开的里面」
// —— 设备入口与「新的朋友」**同构**：一行入口 + chevron 状态 + 展开体按态入 DOM。
// 🔴 复用 `.fm-nf-entry` 家族的类名与样式（friends.css），禁新造折叠式样。
let devicesExpanded = false;
let lastSearchAt = 0;
let searchResult = null;   // null | {found:false} | 契约搜索结果（归一内部形态，含 relation_status）

// ── 批 B 根因修复（增补①，2026-09-14「根因反转」裁定）──────────────────
// **关系态事件到达时必须重置搜索卡片缓存**。
//
// 修的是什么（真凶，不是服务端）：跨仓评估已否证「服务端 pending 残留」（`friendships`
// `UNIQUE(user_lo,user_hi)`；accept = 同行原地 UPDATE、同临界区；8 条写路径零残留）。
// 而「等待对方处理」**卡住**的机制在客户端：`buildResultCard` 读的是**缓存快照**
// `searchResult.relation_status`（下一行起的 `const rs = r.relation_status || 'addable'`），
// 而关系态事件只 `refresh()` 列表、**从不失效这个快照** ⇒ 卡片上的 `outgoing_pending`
// 是 **sticky** 的：对方同意之后本端列表已经对了（`friends[]` 命中、`outgoing[]` 清空），
// 搜索卡片却永远停在「等待对方处理」，直到用户手动再搜一次（重搜才会拿到服务端的
// `already_friends`）。⇒ 手动刷新能恢复、自动路径不能，正是本症状的指纹。
//
// 修法（跨仓建议的**首选 B**）：**失效**（置 `null`，让下一次渲染走服务端真态），
// 🔴 **不是**就地改 `relation_status` —— 就地写 `'addable'` 会退回 0908 症状①
// （关系态靠本地猜测 ⇒ 与「服务端是唯一权威」口径冲突）；就地写 `'already_friends'`
// 则是本地断言关系成立 ⇒ 违反红线③（收敛只依据服务端 `friends` 命中）。
const RELATION_STATE_EVENTS = new Set(['friend_request', 'friend_accepted', 'friend_rejected']);

/** 失效搜索卡片缓存（**唯一**写点；两个事件入口都调它，禁第二处判据）。 */
function invalidateSearchCard(reason) {
  if (!searchResult) return;
  searchResult = null;
  console.debug(`[contacts] search card cache invalidated (reason=${reason})`);
}
let verifyFor = null;      // username awaiting verification-note input
let sentTo = new Set();    // 本会话已发出请求的乐观回显键集（服务端态 = relation_status）；
                           // 键 = username 小写 或 `id:<userId>` 双键（userId 不受服务端档案形态影响）
let searching = false;     // search in flight → button loading state
let searchQ = '';          // preserved across re-renders (panel rebuilds on state change)
let searchErrorKind = null; // null | 'auth' | 'neblinkOff' | 'retryable'（api.errKind 分态；≠「未找到」；0908 作者令按 err.status 拆分三态）
let listErrorKind = null;   // null | 'auth' | 'login' | 'neblinkOff' | 'retryable'（好友列表加载失败分态，F4 20260910：
                            // 「列表失败」≠「空列表」——失败且无缓存数据时以错误态替代空态文案；
                            // 有缓存数据仍 keep-last-known 不打扰）
                            // 报障批 2026-12-06：+'login' = 服务端 2xx 明确「未登录」；'auth' 只留给
                            // 失效（401/403）——三态（空/未登录/失效）各一句话，禁共用。
                            // R4 20260911：同一分态亦由「新的朋友」请求区消费（buildRequests——
                            // 失败≠「暂无好友请求」，同规则：仅有缓存数据时 keep-last-known）

// ── 红点语义（0904 批次，微信常识）：未看过的请求才亮。展开「新的朋友」
// 即视为已看（与查看后即清的微信口径一致），新 friend_event 再亮；同意/
// 拒绝后条目离开 pending，自然熄灭。seen 集合持久化 localStorage。
const LS_SEEN_REQ = key('fm_seen_requests');
function loadSeenRequests() {
  try { return new Set(JSON.parse(localStorage.getItem(LS_SEEN_REQ) || '[]')); } catch { return new Set(); }
}
function saveSeenRequests(set) {
  try { localStorage.setItem(LS_SEEN_REQ, JSON.stringify([...set])); } catch { /* non-critical */ }
}
function unseenIncomingCount() {
  const seen = loadSeenRequests();
  // F3：与 F1 同一缺省约定——网关 incoming 行亦无 status（FriendRequestSummary
  // 无该字段），严格 === 'pending' 使直连模式红点恒 0；缺失视为 pending。
  return incoming.filter(r => (r.status === undefined || r.status === 'pending') && !seen.has(r.requestId)).length;
}

// #290 §1.2 WeChat-style blacklist: blocked friends stay in the list, greyed.
// The server (neblink-server list_friendships) currently excludes blocked
// rows from GET /api/friends - so the blocked set is mirrored client-side
// (localStorage) and merged back into the list on refresh. When the server
// starts returning blocked rows (with a blocked flag), the server data wins
// and the cache entry is dropped.
const LS_BLOCKED = key('fm_blocked');
function loadBlockedCache() {
  try { return JSON.parse(localStorage.getItem(LS_BLOCKED) || '[]'); } catch { return []; }
}
function saveBlockedCache(list) {
  try { localStorage.setItem(LS_BLOCKED, JSON.stringify(list)); } catch { /* non-critical */ }
}

function loggedIn() { return !!getNeblinkState().loggedIn; }

export function getFriendList() { return friends; }

// ── Data ─────────────────────────────────────────────────
//
// 批 B（§3.1③ + 事件风暴）：取数**单飞 + 合并**。
// 为什么需要：修前 `refresh()` 是裸 `GET /api/friends` —— 一次 `friend_request` 会
// 同时命中两个消费点（`messages.js` 派发的 `fm-friends-changed` 与 `contacts.js`
// 自己的 `onMessage('friend_event')`）⇒ **同拍两次并发同请求**；多帧连到时按帧数线性
// 放大（取证稿 §3.1「事件风暴 ⇒ 需沿用现有节流」）。单飞后：同拍最多一次在飞请求；
// 在飞期间到达的调用只**置一个重跑位**，请求落地后**恰好**再跑一次（不是每帧一次）。
//
// 正确性不依赖节流：`refresh()` 每次落地都整体覆盖 `friends/incoming/outgoing`
// （服务端是权威），故合并只减少请求数、不改变终态。
let refreshInFlight = null;
let refreshAgain = false;
/** 惰性标记（§3.1③）：关系态事件在**面板未挂载 / 未激活**期间到达且那一拍取数
  * **失败**时置位 ⇒ 面板激活时强制再取一次。为什么需要：这是「面板未打开时打开即见」
  * 的唯一缺口 —— 事件→取数→失败时，面板打开那一刻看到的是**事件前**的态，而修前的
  * 激活腿与失败腿之间没有任何粘合剂。取数成功时不置位（已是最新态，无须重复往返）。 */
let relationStateDirty = false;

/** 惰性标记的清点动作（唯一消费点 = 面板激活腿）。 */
function consumeRelationStateDirty() {
  const was = relationStateDirty;
  relationStateDirty = false;
  return was;
}

async function refresh() {
  if (refreshInFlight) { refreshAgain = true; return refreshInFlight; }
  refreshInFlight = (async () => {
    try { await doRefresh(); } finally { refreshInFlight = null; }
  })();
  await refreshInFlight;
  if (refreshAgain) { refreshAgain = false; await refresh(); }
}

async function doRefresh() {
  if (!loggedIn()) { friends = []; incoming = []; outgoing = []; groupInvites = []; listErrorKind = null; render(); return; }
  // sessperf Phase B（2026-09-20，卡 §4① / §5.3 `contacts.js:143-201`）：
  // 面板首帧来源 = 本地层名册快照（**同步、零网络**）；下面的网络腿降为补差。
  // 本地层不可用 / 无快照 / 已有内存行 ⇒ 无操作（回落既有网络腿，零回归）。
  seedFriendsFromStore();
  try {
    // 批 B（§3.4）：出口唯一 —— `getFriends()` 已按「服务端 `friends[]` 命中」收敛
    // 双向待处理（`friendsApi.convergeRequests`）⇒ 本模块**不再**自行过滤（禁第二份判据）。
    const data = await api.getFriends();
    listErrorKind = null; // F4: a successful load clears any previous failure state
    const serverFriends = data.friends || [];
    // Merge the client-side blocked mirror: rows the server excluded (blocked)
    // reappear greyed; if the server does return a blocked row, its data wins.
    const cache = loadBlockedCache();
    const serverIds = new Set(serverFriends.map(f => f.userId));
    const merged = [...serverFriends];
    const keepCache = [];
    for (const b of cache) {
      if (serverIds.has(b.userId)) continue; // server row wins
      merged.push({ ...b, blocked: true });
      keepCache.push(b);
    }
    saveBlockedCache(keepCache);
    friends = merged;
    incoming = (data.incoming || []);
    outgoing = (data.outgoing || []);
    // F1（症状②主修复）：网关出参 OutgoingRequestSummary 无 status 字段
    // （NeblinkModel.scala:336-340 deriveEncoder），严格 === 'pending' 恒空 →
    // 「等待对方处理」一次 refresh 即被 wipe。缺省约定：status 缺失视为 pending
    // （对齐 requestRow 的 rq.status || 'pending' 既有写法）；wire 将来带
    // status 时仍尊重。双键索引：username 键依赖服务端回填，userId 键兜底。
    sentTo = new Set();
    for (const r of outgoing) {
      if (r.status !== undefined && r.status !== 'pending') continue;
      if (r.to?.neblinkId) sentTo.add(String(r.to.neblinkId).toLowerCase());
      if (r.to?.userId) sentTo.add(`id:${r.to.userId}`);
    }
    // 群邀请（入站 pending）：与 messages 面同源取数口（refreshGroups，禁第二
    // 份归一）；null = keep-last-known（与好友列表失败同口径，不清空）。
    // pendingInvites 现由契约端点 GET /api/groups/invites 供数（行键 groupId），
    // 已是归一后的入站邀请数组。
    const grp = await refreshGroups();
    if (grp) groupInvites = grp.pendingInvites || [];
    // 写路径（本地层唯一写入口）：**合并后的最终名单**落盘（含拉黑镜像行，
    // 与 render 的输入逐字同形）⇒ 下一次进面板首帧零网络。
    if (isLocalStoreEnabled() && friends.length) writeRoster('friends', friends);
  } catch (err) {
    // F4（20260910）：失败≠空。记录分态供 render 区分「空列表」与「加载失败」；
    // 已有缓存数据时 keep-last-known 行为不变（不闪错误态）。
    listErrorKind = api.errKind(err);
    // §3.1③ 惰性标记：**这一拍没取到**且面板未激活 ⇒ 置位，面板激活时强制重取。
    if (!panelActive()) relationStateDirty = true;
  }
  const focusedRow = /** @type {HTMLElement | null | undefined} */ (document.activeElement?.closest?.('#fm-contacts-body .fm-friend-row'));
  const focusedId = focusedRow?.dataset.friendId;
  render();
  if (focusedId) {
    const replacement = [.../** @type {NodeListOf<HTMLElement>} */ (document.querySelectorAll('#fm-contacts-body .fm-friend-row'))]
      .find(row => row.dataset.friendId === focusedId);
    replacement?.focus({ preventScroll: true });
  }
  updateBadge();
}

/** 面板是否**已挂载且处于激活态**（`render()` 的 DOM 前提 + 事件可见性前提）。 */
function panelActive() {
  const panel = document.getElementById('panel-contacts');
  return !!(panel && panel.classList.contains('active'));
}

/** 首帧：本地层名册快照 → 好友列表（同步、零 await、零网络）。
 *  本地层不可用 / 无快照 / 已有内存行 ⇒ 无操作（回落既有网络腿，零回归）。 */
function seedFriendsFromStore() {
  if (!isLocalStoreEnabled() || friends.length) return false;
  const cached = readRoster('friends');
  const rows = cached && Array.isArray(cached.payload) ? cached.payload : null;
  if (!rows || !rows.length) return false;
  friends = rows.slice();
  render();
  return true;
}

function updateBadge() {
  const n = loggedIn() ? unseenIncomingCount() : 0;
  setActivityBadge('contacts-btn', n, t('contacts.ariaRequests', { n }));
}

// ── Render ───────────────────────────────────────────────
function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}

// ── 登录失效块（作者补充批 2026-10-31 07:36：失效块重复挂载 → 单例）──────────
// 修前：同一 `listErrorKind/searchErrorKind === 'auth'` 会驱动**多个**区域各自渲染
// 一整块「登录已失效 + 按钮」——现收敛为单句文案 + **一枚**重登键（见下）。
// 登录架构落地批 A（2026-12-02 作者令）：控制台零登录 UI ⇒ App 内**不再有密码面**，
// 重登键 = 复用既有自愈链（sessionGate.reloginNow：静默重座优先，落 ingress 登录腿
// 或 reload），不新造第二份登录实现。
// 报障批 2026-12-06（作者：手机端看不了好友与 bot）：「批 A 起无键」被执行成了
// **只有灰字、零动作**——relay/ingress 会话面死亡时全局链的自动跳转只在**非手势**
// 回合里跑一次（`openLoginModal({auto:true})` 受 15s 护栏压制），失效页因此可长期
// 停在一句死字上。键回到失效块本身，且只认**失效**，不与空态共用。

/** 在 wrap 上挂登录面文案 + 重登键（`kind`：'auth' 失效 / 'login' 未登录）。 */
function mountAuthExpired(wrap, kind = 'auth') {
  wrap.appendChild(el('div', 'fm-login-text',
    t(kind === 'login' ? 'messages.loginRequired' : 'contacts.searchAuthError')));
  const relogin = el('button', 'glass-control fm-auth-relogin', t('common.relogin'));
  relogin.type = 'button';
  relogin.style.marginTop = '8px'; // 同族既有先例（:534/:1227 的重试键）
  relogin.addEventListener('click', () => {
    // 动态 import（本文件静态面只碰 activityBar+friendsApi，禁再拉静态环）。
    void import('./sessionGate.js')
      .then((sg) => sg.reloginNow('contacts-auth'))
      .catch(() => { try { window.location.reload(); } catch (_) { /* 无导航域 */ } });
  });
  wrap.appendChild(relogin);
}

function avatarEl(person, size) {
  const a = el('span', `fm-avatar fm-avatar-${size}`);
  // sessperf Phase B（2026-09-20）：本文件此前是**第二份** `avatarEl` 实现
  // （`createElement('img') + img.src`，连会话内解码池都不走）⇒ 收敛到
  // `avatarRender.avatarNodeFor`（唯一实现：本地层 objectURL 优先 → 未命中回落
  // 远端 URL + 解码复用池）。判据面（有无头像）与改前逐字相同。
  const fallback = avatarFallbackText(person);
  const node = person ? avatarNodeFor(person) : null;
  if (node) {
    attachAvatarFallback(node, a, fallback);
    a.appendChild(node);
  } else if (fallback) {
    a.textContent = fallback;
  } else {
    renderDefaultAvatarGlyph(a);
  }
  a.setAttribute('aria-hidden', 'true');
  return a;
}

let botsCache = [];
let botsExpanded = true;

async function refreshBots({ force = false } = {}) {
  // 封存（bot-release-hide 批）：连 `/api/bots` 都不拉 —— 隐藏 = 不上入口，不是
  // 白拉一次数据（同 projectWorkspaces 封存的 C3 口径）。端点与 BotStore 全在。
  if (!botEnabled()) return;
  try {
    botsCache = await ensureBotsLoaded({ force, emitUpdate: false });
    render();
    emit(window, EVENTS.BOT_CACHE_UPDATED);
  } catch (err) {
    console.warn('[contacts] refreshBots failed:', err);
  }
}

function filterBotsByQuery(q) {
  const needle = String(q || '').trim();
  if (!needle) return botsCache;
  return botsCache.filter((bot) => descMatches(needle, [
    bot?.name,
    bot?.id,
    bot?.intro,
    bot?.sessionId,
    bot?.modelRef,
    ...(Array.isArray(bot?.projectIds) ? bot.projectIds : []),
  ]));
}

function buildBotsEntry(count = botsCache.length, q = '') {
  const expanded = botsExpanded || (Boolean(q) && count > 0);
  const entry = el('div', 'fm-nf-entry fm-bots-entry');
  entry.setAttribute('role', 'button');
  entry.setAttribute('tabindex', '0');
  entry.setAttribute('aria-expanded', String(expanded));
  entry.dataset.botsEntry = '1';

  const icon = el('span', 'fm-nf-icon');
  icon.replaceChildren(h('i', { 'data-lucide': 'bot' }));
  entry.appendChild(icon);

  const labelText = (count > 0 || q) ? `Bot (${count})` : 'Bot';
  entry.appendChild(el('span', 'fm-nf-label', labelText));

  const chevron = el('span', 'fm-nf-chevron', '');
  chevron.replaceChildren(h('i', { 'data-lucide': expanded ? 'chevron-down' : 'chevron-right' }));
  entry.appendChild(chevron);

  const toggle = () => {
    botsExpanded = !botsExpanded;
    render();
  };
  entry.addEventListener('click', toggle);
  entry.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      toggle();
    }
  });
  return entry;
}

function confirmDeleteBot(bot) {
  if (!bot || bot.isDefault) return;
  const name = bot.name || 'Bot';
  const run = async () => {
    try {
      await deleteBot(bot.id);
      botsCache = botsCache.filter((b) => b.id !== bot.id);
      setCachedBots(botsCache);
      render();
      emit(window, EVENTS.BOT_CACHE_UPDATED);
      emit(window, EVENTS.BOT_DELETED, { botId: bot.id, sessionId: bot.sessionId || '' });
    } catch (err) {
      console.warn('[contacts] deleteBot failed:', err);
    }
  };
  if (typeof window.__showConfirm === 'function') {
    window.__showConfirm(t('contacts.botDeleteTitle'), t('contacts.botDeleteConfirm', { name }), run, { tone: 'danger' });
  } else {
    void run();
  }
}

function botContactRow(bot) {
  const row = el('div', 'fm-row fm-friend-row fm-bot-row');
  row.dataset.botId = bot.id;
  if (bot.isDefault) row.dataset.defaultBot = '1';
  row.setAttribute('role', 'option');
  row.setAttribute('tabindex', '0');
  row.setAttribute('aria-selected', 'false');

  const avatarWrap = el('div', 'fm-avatar fm-avatar-36 bot-avatar-wrap bot-avatar-clickable');
  avatarWrap.title = t('contacts.botProfileCard');
  avatarWrap.setAttribute('role', 'button');
  avatarWrap.setAttribute('tabindex', '0');
  avatarWrap.setAttribute('aria-label', `${bot.name || 'Bot'} ${t('contacts.botProfileCard')}`);
  avatarWrap.appendChild(renderBotAvatarNode(bot, 36));
  const openProfile = (e) => {
    e.stopPropagation();
    openBotProfileModal(bot);
  };
  avatarWrap.addEventListener('click', openProfile);
  avatarWrap.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      openProfile(e);
    }
  });
  row.appendChild(avatarWrap);

  const meta = el('div', 'fm-row-meta');
  const titleRow = el('div', 'fm-bot-title-row');
  titleRow.appendChild(el('div', 'fm-row-name', bot.name || 'Bot'));
  meta.appendChild(titleRow);
  const pluginCount = Array.isArray(bot.plugins) ? bot.plugins.length : 0;
  const subKey = pluginCount === 1 ? 'contacts.botRowSubOne' : 'contacts.botRowSub';
  const baseSub = t(subKey, { n: pluginCount });
  const rawModel = typeof bot.modelRef === 'string' ? bot.modelRef.trim() : '';
  const modelShort = rawModel ? (rawModel.includes('/') ? rawModel.split('/').pop() : rawModel) : '';
  const subText = modelShort ? `${baseSub} · ${modelShort}` : baseSub;
  meta.appendChild(el('div', 'fm-row-sub', subText));
  row.appendChild(meta);

  const profileLabel = t('contacts.botProfileCard');

  const openBot = () => openBotSession(bot);
  row.addEventListener('click', openBot);
  row.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      openBot();
    }
  });
  row.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    const items = [{ label: profileLabel, onClick: () => openBotProfileModal(bot) }];
    if (!bot.isDefault) {
      items.push({
        label: t('contacts.botRemove'),
        danger: true,
        onClick: () => confirmDeleteBot(bot),
      });
    }
    showPopupMenu(e.clientX, e.clientY, items);
  });
  if (!bot.isDefault) {
    enhanceConvRowSwipe(row, {
      mode: 'contact',
      deleteKind: 'bot',
      deleteLabel: t('contacts.botDeleteSwipe'),
      title: bot.name || 'Bot',
      confirmViaModal: true,
      bindContextMenu: false,
      onDelete: () => confirmDeleteBot(bot),
    });
  }
  return row;
}

function buildBotRows(list = botsCache, q = '') {
  const wrap = el('div', 'fm-bot-list');
  wrap.dataset.botSection = '1';
  wrap.dataset.botCount = String(list.length);
  if (list.length === 0) {
    wrap.appendChild(el('div', 'fm-empty', t(q ? 'contacts.botSearchEmpty' : 'contacts.botEmpty')));
    return wrap;
  }
  for (const bot of list) wrap.appendChild(botContactRow(bot));
  return wrap;
}

function render() {
  const body = document.getElementById('fm-contacts-body');
  if (!body) return;
  body.replaceChildren();
  updateBadge();

  if (!loggedIn()) {
    // 本地常驻 Bot 存在本机且走 /api/bots，不依赖 NebLink 登录。
    if (botEnabled()) {
      const q = String(searchQ || '').trim();
      const shownBots = filterBotsByQuery(q);
      body.appendChild(buildBotsEntry(shownBots.length, q));
      if (botsExpanded || (q && shownBots.length > 0)) body.appendChild(buildBotRows(shownBots, q));
    }
    // 登录架构落地批 A：App 内无登录键；未登录跳转 = neblink.js status 单点自动跳官网。
    // 🔴 报障批 2026-12-06（手机端看不了好友与 bot）：本分支原先把**失效**（status
    // 端点自己被 401/403 判死）与**从未登录**印成同一句「登录 stand 账号后使用消息
    // 与联系人」，且零可点动作 ⇒ 失效被说成未登录、用户无处可去。现在按事实分态：
    // authExpired ⇒ 'auth'（「登录已失效，请重新登录」+ 重登键）；否则 'login'
    // （未登录文案 + 重登键）。`data-fm-list-error` 断言契约沿用既有取值。
    const kind = getNeblinkState().authExpired ? 'auth' : 'login';
    const empty = el('div', 'fm-login-empty');
    empty.setAttribute('data-fm-list-error', kind);
    mountAuthExpired(empty, kind);
    body.appendChild(empty);
    return;
  }

  body.appendChild(buildSearch());

  // 「新的朋友」entry — badge counts UNSEEN pending requests (WeChat-style:
  // viewing the inbox clears the dot; a new request re-lights it).
  const pendingN = unseenIncomingCount();
  const nf = el('div', 'fm-nf-entry');
  nf.setAttribute('role', 'button');
  nf.setAttribute('tabindex', '0');
  const nfIcon = el('span', 'fm-nf-icon');
  nfIcon.replaceChildren(h('i', { 'data-lucide': 'user-plus' }));
  nf.appendChild(nfIcon);
  nf.appendChild(el('span', 'fm-nf-label', t('contacts.newFriends')));
  if (pendingN > 0) nf.appendChild(el('span', 'fm-row-badge', String(pendingN)));
  nf.appendChild(el('span', 'fm-nf-chevron', ''));
  nf.querySelector('.fm-nf-chevron')?.replaceChildren(h('i', { 'data-lucide': requestsExpanded ? 'chevron-down' : 'chevron-right' }));
  const toggleReq = () => {
    requestsExpanded = !requestsExpanded;
    if (requestsExpanded) {
      // Viewing the inbox = seen (WeChat-style red-dot semantics).
      const seen = loadSeenRequests();
      for (const r of incoming) if (r.status === undefined || r.status === 'pending') seen.add(r.requestId);
      saveSeenRequests(seen);
    }
    render();
  };
  nf.addEventListener('click', toggleReq);
  nf.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); toggleReq(); } });
  body.appendChild(nf);

  // 「新的朋友」的展开体（请求列表）**紧贴其本体**：请求区是 nf 的展开子体，
  // 与 nf 同属一个心智单元（点开 nf 即应紧见请求列表）⇒ 二者之间**不得**插入任何
  // 固定行（插入点的完整理由见下方设备段注释）。
  if (requestsExpanded) body.appendChild(buildRequests());

  // ── 设备入口（②，作者 2026-09-15）─────────────────────────────────────
  // 作者原话（2026-09-15 22:32）：「然后 Device 最好是想 New Friends 一样放在点进展开
  // 的里面」（形态）＋「设备那一栏，就放在新的朋友下面，不要隔着联系人」（位置）。
  // 形态 = **复用**「新的朋友」的折叠结构（`.fm-nf-entry` 入口行 + chevron 态切换
  // + 展开体按态入 DOM）；语义：本账号**自有设备**（非好友关系域）。
  // 🔴 **位置**：设备是**固定行**，落「新的朋友」**之后**（不再被好友列表隔开）⇒
  //  **收起态**固定区顺序 = 新的朋友 → 设备 → 联系人列表（与作者令逐字一致）。
  // 🔴 **插入点**（devpos 收口修复，2026-09-15）取「新的朋友」的展开体**之后**：
  //  展开体是条件入 DOM 的子体且**属 nf**，若插在它之前（旧位），展开态下设备行会把
  //  请求列表与其所属的 nf 行隔开 ⇒ 请求列表落在设备行下方、与自己的行脱钩。
  //  故**展开态**顺序 = 新的朋友 → 请求列表（紧贴 nf）→ 设备 → 联系人列表；
  //  **收起态**展开体不在 DOM，设备行仍紧邻 nf 本体（顺序与改前逐字相同）。
  // 设备平级批 2026-10-31：原「本机更新卡」行已退役（作者令——版本/commit 串不进
  // 联系人页；本机设备行经 `devicePeers()` 本机前置支落在展开体内，与其它设备
  // 同条目规格：在线态 + 系统 + 点进对话）。
  body.appendChild(buildDevicesEntry());
  if (devicesExpanded) body.appendChild(buildDeviceRows());

  // ── 常驻 Bot 段（bot-release-hide 批封存：入口行 + 行体整段不入 DOM）──
  // 封存 ⇒ 联系人页零 bot 入口（「Bot」入口行 / 「新建」钮 / bot 行 / 行右键菜单全随
  // 本段一起消失）；buildBotsEntry / buildBotRows 一行未删，开关打开即原样挂回。
  if (botEnabled()) {
    const q = String(searchQ || '').trim();
    const shownBots = filterBotsByQuery(q);
    body.appendChild(buildBotsEntry(shownBots.length, q));
    if (botsExpanded || (q && shownBots.length > 0)) body.appendChild(buildBotRows(shownBots, q));
  }

  // ── 群组一期（friendgroups 客户端腿）──
  // 入站群邀请（pending 态；「邀请需对方确认」= 主卡 A-4/O② 的被邀请侧确认面）。
  if (groupInvites.length > 0) body.appendChild(buildGroupInvites());
  // 发起群聊入口（fail-closed：群路由 404 ⇒ groupsAvailable()=false ⇒ 隐藏，
  // 主卡 G-2「404 ⇒ 隐藏群入口，不降级、不静默」——翻面时 friendGroups 已 toast）。
  if (groupsAvailable()) body.appendChild(buildCreateGroupEntry());

  // Friend list
  const q = String(searchQ || '').trim();
  const shownFriends = (friends.length > 0 && q)
    ? friends.filter((f) => descMatches(q, [f.remark, f.bio, f.name, f.neblinkId]))
    : friends;
  const friendCount = shownFriends.length;
  const friendsLabel = (friendCount > 0 || q)
    ? `${t('contacts.sectionFriends')} (${friendCount})`
    : t('contacts.sectionFriends');
  const friendsHeading = el('div', 'fm-req-group fm-friends-heading', friendsLabel);
  friendsHeading.dataset.friendsCount = String(friendCount);
  body.appendChild(friendsHeading);

  const list = el('div', 'fm-friend-list');
  list.setAttribute('role', 'listbox');
  list.setAttribute('aria-label', t('panel.contacts'));
  if (friends.length === 0 && listErrorKind) {
    // F4（20260910）：加载失败且无缓存数据 → 错误态替代空态（复用搜索卡
    // 分态 keys：auth/neblinkOff 与搜索共用文案；retryable 走列表专属 key）。
    // auth 态：走 mountAuthExpired —— 失效文案 + **重登键**（报障批 2026-12-06：
    // 失效态必须有可操作出口；键走 sessionGate.reloginNow 既有自愈链，不新造登录面）。
    // 不给「重试」：对已死会话重拉同一接口无意义（重登/重座才有意义）。
    // data-fm-list-error 断言契约保留。
    const errWrap = el('div', 'fm-empty');
    errWrap.setAttribute('data-fm-list-error', listErrorKind); // 断言契约（与视觉文案解耦）
    if (listErrorKind === 'auth' || listErrorKind === 'login') {
      mountAuthExpired(errWrap, listErrorKind);
    } else {
      const key = listErrorKind === 'neblinkOff' ? 'contacts.neblinkOff' : 'contacts.listError';
      errWrap.appendChild(el('div', null, t(key)));
      const retry = el('button', 'glass-control', t('contacts.retry'));
      retry.style.marginTop = '8px';
      retry.addEventListener('click', () => { listErrorKind = null; refresh(); });
      errWrap.appendChild(retry);
    }
    list.appendChild(errWrap);
  } else if (friends.length === 0) {
    list.appendChild(el('div', 'fm-empty', t('contacts.empty')));
  } else {
    if (shownFriends.length === 0 && q) {
      const empty = el('div', 'fm-empty', t('contacts.empty'));
      empty.dataset.fmDescFilterEmpty = '1';
      list.appendChild(empty);
    } else {
      for (const f of shownFriends) list.appendChild(friendRow(f));
    }
  }
  body.appendChild(list);
  createIconsIn(body);
}

/** 设备入口行（②）：与「新的朋友」**同族形态**（复刻 contacts.js `:249-271` 的
 *  结构逐件：`.fm-nf-entry` 容器 + `.fm-nf-icon` 图标槽 + `.fm-nf-label` 标签 +
 *  `.fm-nf-chevron` 态图标；开关态变量 `devicesExpanded`）。
 *  🔴 复用面（零新增折叠样式）：类名全部取自既有 `.fm-nf-*` 家族，CSS 吃
 *  `friends.css:443-475`（`.fm-nf-entry` / `:hover` / `:focus-visible` / `.fm-nf-icon` /
 *  `.fm-nf-label` / `.fm-nf-chevron`）。
 *  ⚠ 与 nf 入口的**唯一**形态差异 = 不挂 `.fm-row-badge`（理由见行内注释）。 */
function buildDevicesEntry() {
  const entry = el('div', 'fm-nf-entry fm-devices-entry');
  entry.setAttribute('role', 'button');
  entry.setAttribute('tabindex', '0');
  entry.setAttribute('aria-expanded', String(devicesExpanded));
  entry.dataset.devicesEntry = '1'; // QA 断言面：设备入口可机械定位（②）
  const icon = el('span', 'fm-nf-icon');
  // ① 图标（作者 2026-09-15 22:32：「设备的这个图标也不对呀，一般都是电脑，这怎么是个
  //    手机呢」）：`smartphone` → `laptop`（电脑/笔记本形）。**沿用本仓既有图标集**
  //    （vendor/lucide.min.js v0.454.0，`Laptop` 已导出 ⇒ 运行期可解析）；
  //    🔴 线性风格 / 线宽 / 尺寸档零变化：两者同用共享 attrs（viewBox 0 0 24 24 /
  //    fill=none / stroke=currentColor / stroke-width=2 / round 端点），落点尺寸由既有
  //    `.fm-nf-icon svg{width:17px;height:17px}` 决定（`css/friends.css:473`）⇒ 零 CSS 改动。
  icon.replaceChildren(h('i', { 'data-lucide': 'laptop' }));
  entry.appendChild(icon);
  const devCount = devicePeers().length;
  const devLabel = devCount > 0
    ? `${t('contacts.sectionDevices')} (${devCount})`
    : t('contacts.sectionDevices');
  entry.appendChild(el('span', 'fm-nf-label', devLabel));
  // 🔴 **不挂计数徽章**：`nf` 的 `.fm-row-badge` 是**未读/待处理通知**语义（conv 行未读、
  // 待处理请求同款），设备台数挂上去会被读成「有新消息」。台数读数由展开体承担
  // （`data-device-count` + 行本身），空态另有 `contacts.devicesEmpty` ⇒ 零信息损失。
  const chevron = el('span', 'fm-nf-chevron', '');
  chevron.replaceChildren(h('i', { 'data-lucide': devicesExpanded ? 'chevron-down' : 'chevron-right' }));
  entry.appendChild(chevron);
  const toggle = () => { devicesExpanded = !devicesExpanded; render(); };
  entry.addEventListener('click', toggle);
  entry.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); toggle(); }
  });
  return entry;
}

/** 设备展开体（行列表；空态可见，禁静默空段）。
 *  🔴 只在 `devicesExpanded` 为真时入 DOM（与 `requestsExpanded` 同口径）⇒
 *  `[data-device-section="1"]` 在收起态**不存在**（②的可机械判据）。
 *  🔴 去重：`devicePeers()` 按 `deviceId` 去重（卡 O12/P9，上游 peers 可能重行）。 */
function buildDeviceRows() {
  const wrap = el('div', 'fm-device-list');
  // QA 断言面（与群/会话行的 dataset 契约同族）：设备段可机械定位 + 行数可对账。
  wrap.dataset.deviceSection = '1';
  const devs = devicePeers();
  wrap.dataset.deviceCount = String(devs.length);
  if (devs.length === 0) {
    wrap.appendChild(el('div', 'fm-empty', t('contacts.devicesEmpty')));
    return wrap;
  }
  for (const d of devs) wrap.appendChild(deviceRow(d));
  return wrap;
}

/** 设备行（③，作者 2026-09-15：「Device 的样式沿用目前的设置里的样式呀」）。
 *
 *  🔴 **复用清单**（逐件，禁另造一套；本函数**零新增样式家族**）：
 *   · 结构 = 设置账号段原设备行模板（`neblink.js:395-409`，逐件：图标槽 → 名 → 在线
 *     徽章 → 状态文本）——该模板随 ① 摘除后**唯一存续处即本行**（无第二份副本）；
 *   · 类名 = `.neblink-peer` / `.neblink-peer-offline` / `.neblink-peer-icon` /
 *     `.neblink-peer-name` / `.neblink-peer-status`（`neblink.css:91/104/117/127/144-145`）；
 *   · 平台图标 = `platformDisplay(platform).icon`（`neblink.js:456-469` 单点，禁第二份映射）；
 *   · 在线徽章 = `presenceBadgeHTML`（`neblink.js:292-301` 唯一实现，判据/文案零复制）；
 *   · 显示名 = `deviceLabel`（`messages.js` 单点：**设备名** > 占位文案；
 *     🔴 descname 2026-11-26 作者令：说明不占身份名，改说明不改本行名；
 *     2026-09-15 22:27 作者卡答 ⇒ 面板行兜底与窗头同键，**不回落 id**）。
 *  交互 = 点击开设备会话窗（`openDeviceChat` → `renderChatModal`，与好友窗同一渲染器）。
 *  ⚠ 行结构恒为四件，**无任何更新面**（件五 2026-11-02 退役；更新入口只在设置页设备区）。 */
function deviceRow(d) {
  const displayName = escapeHtml(deviceLabel(d));
  const icon = platformDisplay(d.platform).icon;
  const statusText = escapeHtml(platformDisplay(d.platform).text || '');
  const row = el('div', 'neblink-peer fm-device-row'
    + (d.online === true ? '' : ' neblink-peer-offline'));
  row.setAttribute('role', 'option');
  row.setAttribute('tabindex', '0');
  row.setAttribute('aria-selected', 'false');
  row.dataset.deviceId = String(d.deviceId || '');
  // 元素顺序逐字照抄设置设备行模板（icon → name → presence → status）。
  setHtmlTree(row, `<span class="neblink-peer-icon">${icon}</span>`
    + `<span class="neblink-peer-name">${displayName}</span>`
    + presenceBadgeHTML({ ...d, isLocal: false })
    + `<span class="neblink-peer-status">${statusText}</span>`);
  const open = () => openDeviceChat(d);
  row.addEventListener('click', open);
  row.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); open(); }
  });
  // 🔴 联系人设备段**无更新入口**（件五，作者令 2026-11-02「联系人里的设备更新去掉，
  // 现在统一由官网进行统一更新」）：hotupdate 批 3 · G7 的「单按钮 + 行内状态文本」
  // 整组退役。行尾**不留空按钮位/空容器/空白 flex 占位**——行结构回到四件
  // （icon → name → presence → status），与本函数复用清单逐件一致。
  // 更新入口现**唯一存续面 = 设置页设备区**（`messages.js` 的
  // `[data-settings-device-update]` 每行键 + `[data-fleet-open]` 全部更新，fleet 批
  // 2026-11-01 起），二者无共享 DOM、无共享进度面（见本批交付报告的重叠申报）。
  return row;
}

// ── 设备行更新入口已退役（件五，作者令 2026-11-02）────────────────────────
//
// 作者原话「联系人里的设备更新去掉，现在统一由官网进行统一更新」⇒ hotupdate 批 3 ·
// G7 在联系人设备行上的整组更新面**一并退役**，本段原内容（逐条留档，便于回溯）：
//   · `REMOTE_UPDATE_ACCEPT_TIMEOUT_MS`（300000，外层受理等待上限）；
//   · `newClientRequestId()`（`clientRequestId` 幂等键生成，契约 §D.2）；
//   · `triggerDeviceUpdate(d)`（`markDeviceUpdating` + 300s 超时 + `sendWs remoteUpdate`）；
//   · `deviceUpdateEntry(d)`（`[data-device-update-state]` 状态文本 +
//     `[data-device-update-btn]` / `.neblink-peer-update-btn` 单按钮，文案键 `neblink.update`）；
//   · `syncDeviceUpdateUI()`（按 `deviceUpdateState` 现读值扫 DOM 回显四态）及其两个调用点
//     （面板 `render()` 尾、`onDeviceUpdateChange` 订阅）。
//
// 🔴 连带判据（本批交付报告逐条给了 grep 读数）：
//   · `neblink.update` **保留**——设置页设备区每行仍在用（`messages.js:5639`，
//     `[data-settings-device-update]`，fleet 批 2026-11-01）。全仓零引用才可删，此处
//     恰有引用 ⇒ 不删。
//   · `neblink.updating` / `neblink.restarting` / `neblink.updateTimeout` 三键在退役后
//     全仓零引用 ⇒ 连同 zh-CN/en 双语对称删除（本段是本批三键的最后消费点）。
//   · `neblink.js` 的 `deviceUpdateState` 状态机 + `remoteUpdateResult` 结果帧处理
//     **保留**：它是共享 store（远程更新仍是服务端既有能力），本模块不再是其消费者，
//     保留它不产生死调用（导出面零引用只是「当前无消费者」，不是坏引用）。
//   · 更新入口**唯一存续面 = 设置页设备区**：`[data-fleet-open]` 全部更新 +
//     `[data-settings-device-update]` 每行（`messages.js` / `fleetUpdate.js`）。与联系人
//     入口无共享 DOM、无共享进度面 ⇒ 本批零触碰设置页。

function friendRow(f) {
  const blocked = !!f.blocked;
  const row = el('div', 'fm-row fm-friend-row' + (blocked ? ' fm-blocked' : ''));
  row.dataset.friendId = String(f.userId || '');
  row.setAttribute('role', 'option');
  row.setAttribute('tabindex', '0');
  row.setAttribute('aria-selected', 'false');
  const friendAv = avatarEl(f, 36);
  friendAv.title = t('profile.open');
  friendAv.style.cursor = 'pointer';
  friendAv.setAttribute('role', 'button');
  friendAv.setAttribute('tabindex', '0');
  friendAv.setAttribute('aria-label', `${f.remark || f.name || f.neblinkId || ''} ${t('profile.open')}`);
  const openFProfile = (e) => {
    e.stopPropagation();
    void openFriendProfile(f);
  };
  friendAv.addEventListener('click', openFProfile);
  friendAv.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      openFProfile(e);
    }
  });
  row.appendChild(friendAv);
  const meta = el('div', 'fm-row-meta');
  // ⑦ 显示优先级：备注 > 显示名（第三字段 username/NL 号不变，仍在次行）。
  meta.appendChild(el('div', 'fm-row-name', f.remark || f.name || f.neblinkId));
  meta.appendChild(el('div', 'fm-row-sub', f.neblinkId));
  row.appendChild(meta);
  if (blocked) row.appendChild(el('span', 'fm-status-text fm-blocked-tag', t('contacts.blocked')));
  const open = () => openChatWithFriend(f);
  // ⑦ 行内编辑器在场时行激活让位：编辑器里的 click / Enter 会**冒泡**到本行，
  // 若不挡就会一边编辑一边开会话窗（Enter 提交后直接开窗）。既有同款先例 =
  // sidebar.js 会话行 `e.target.closest('.session-name[contenteditable="true"]')` 让位。
  const inInlineEditor = (e) => !!(e.target instanceof Element && e.target.closest('.fm-remark-edit'));
  row.addEventListener('click', (e) => { if (inInlineEditor(e)) return; open(); });
  row.addEventListener('keydown', (e) => {
    if (inInlineEditor(e)) return; // 编辑器的 Enter/Esc 自管，不触发行激活
    if (e.key === 'Enter') { e.preventDefault(); open(); }
  });
  // #290 §1.1/§1.2: WeChat-style row context menu (delete / block / unblock).
  // 信任模式 v1: 非拉黑好友多出「信任此好友/取消信任」（纯本地标记；拉黑态
  // 不显示——黑名单优先于信任，trusted 标记对 blocked 行无意义）。
  // ⑦ 备注（作者裁定 2026-09-12）：入口**仅此一处** = 右键菜单「设置备注」
  // → 行内编辑（⑦-D2 否决玻璃弹窗 / 否决会话窗头第二入口）。
  row.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    const items = [];
    items.push({ label: t('contacts.menuSetRemark'), onClick: () => startRemarkEdit(f, row) });
    // 件一：微信式 Profile 面（备注 + 对方自我介绍两个描述字段并排可编辑）。
    // 入口不止这一处（会话窗头的「右上三点」由 profileFace 的独立函数承担入口；
    // 两入口共用同一个 `openFriendProfile`，禁第二套 Profile 实现）。
    items.push({ label: t('profile.open'), onClick: () => { void openFriendProfile(f); } });
    // SEALED (author ruling 2026-09-12): 信任好友入口隐藏——`TRUST_SEALED`
    // 为 true（默认）时菜单项不推入；整块代码保留原样，回退 = featureFlags.js
    // 把常量改回 false（回退步骤见该文件注释）。
    if (!blocked && !TRUST_SEALED) {
      const trusted = isFriendTrusted(f.userId);
      items.push({
        label: trusted ? t('contacts.menuUntrust') : t('contacts.menuTrust'),
        onClick: () => setFriendTrusted(f.userId, !trusted),
      });
    }
    items.push(
      { label: t('contacts.menuDelete'), danger: true, onClick: () => confirmDeleteFriend(f) },
      blocked
        ? { label: t('contacts.menuUnblock'), onClick: () => unblockFriend(f) }
        : { label: t('contacts.menuBlock'), danger: true, onClick: () => confirmBlockFriend(f) },
    );
    showPopupMenu(e.clientX, e.clientY, items);
  });
  enhanceConvRowSwipe(row, {
    mode: 'contact',
    deleteKind: 'friend',
    deleteLabel: t('contacts.menuDelete'),
    title: f.remark || f.name || f.neblinkId || '',
    confirmViaModal: true,
    bindContextMenu: false,
    onDelete: () => confirmDeleteFriend(f),
  });
  return row;
}

// ── ⑦ 好友备注：行内编辑（新增面；⑤ 同批接入 imeGuard）─────────────
// 形态对齐既有行内编辑惯例（sidebar.js 的 .folder-new-row、explorer.js 的
// .explorer-name-input、modal.js 的 startInlineNewSession）：就在行内把名字那
// 一行换成输入框，Enter 提交 / Esc 取消 / blur 取消；trim 空串 = 清除备注；
// 长度 ≤64（maxlength + 提交前 trim）。禁第二入口、禁玻璃弹窗（⑦-D2）。
const REMARK_MAX = 64;

function startRemarkEdit(f, row) {
  if (!row || row.querySelector('.fm-remark-edit')) return;
  const nameEl = row.querySelector('.fm-row-name');
  if (!nameEl || !nameEl.parentNode) return;

  const input = document.createElement('input');
  input.className = 'fm-remark-edit';
  input.type = 'text';
  input.maxLength = REMARK_MAX;
  input.value = f.remark || '';
  input.placeholder = t('contacts.remarkPlaceholder');
  input.title = t('contacts.remarkHint');
  input.setAttribute('aria-label', t('contacts.menuSetRemark'));
  input.autocomplete = 'off';
  bindImeGuard(input);

  let done = false;
  const restore = () => {
    if (done) return;
    done = true;
    input.remove();
    nameEl.hidden = false;
  };
  const commit = () => {
    if (done) return;
    // trim + 长度上限：maxlength 只管键盘输入，程序化赋值不受其约束 ⇒ 提交边界
    // 再夹一次（冻结契约 §4「长度 ≤64（trim 后）」在 PUT 出口处必然成立）。
    const next = input.value.trim().slice(0, REMARK_MAX);
    restore(); // 先还原行（PUT 失败时列表照旧可读），再落库
    const prev = f.remark || '';
    if (next === prev) return; // 无变化：零请求
    persistRemark(f, next);
  };
  const cancel = () => restore();

  input.addEventListener('keydown', (e) => {
    if (isImeComposing(e, input)) return; // 组字期间所有键交还输入法（⑤）
    if (e.key === 'Enter') { e.preventDefault(); commit(); return; }
    if (e.key === 'Escape') { e.preventDefault(); cancel(); }
  });
  input.addEventListener('blur', cancel);

  nameEl.hidden = true;
  nameEl.parentNode.insertBefore(input, nameEl);
  input.focus();
  input.setSelectionRange(input.value.length, input.value.length);
}

async function persistRemark(f, remark) {
  try {
    await api.setFriendRemark(f.userId, remark);
    f.remark = remark || null;
    // 三处显示面同步：本行 render() 就地重画；会话列表行 / 聊天窗头由
    // messages.js 订阅该事件就地更新（③ 处显示优先级）。
    render();
    emit(window, EVENTS.FM_REMARK_CHANGED, { userId: f.userId, remark: f.remark });
  } catch (err) {
    friendErrToast(err);
  }
}

// ── Delete / block flows (#290 §1.1/§1.2, WeChat-style confirm) ─────────
function confirmDeleteFriend(f) {
  const name = f.name || f.neblinkId || '';
  const run = async () => {
    try {
      await api.removeFriend(f.userId);
      friends = friends.filter(x => x.userId !== f.userId);
      saveBlockedCache(loadBlockedCache().filter(b => b.userId !== f.userId));
      setFriendTrusted(f.userId, false); // 删除好友连同本地信任标记一起清
      render();
      emit(window, EVENTS.FM_FRIENDS_CHANGED);
      emit(window, EVENTS.FM_FRIEND_REMOVED, { userId: f.userId });
    } catch (err) { friendErrToast(err); }
  };
  if (typeof window.__showConfirm === 'function') {
    window.__showConfirm(t('contacts.deleteTitle'), t('contacts.deleteConfirm', { name }), run);
  } else { run(); }
}

function confirmBlockFriend(f) {
  const name = f.name || f.neblinkId || '';
  const run = async () => {
    try {
      await api.blockFriend(f.userId);
      const cache = loadBlockedCache();
      if (!cache.some(b => b.userId === f.userId)) {
        cache.push({ userId: f.userId, neblinkId: f.neblinkId || '', name: f.name || '', avatarUrl: f.avatarUrl || '', remark: f.remark || null });
        saveBlockedCache(cache);
      }
      const row = friends.find(x => x.userId === f.userId);
      if (row) row.blocked = true;
      render();
      emit(window, EVENTS.FM_FRIENDS_CHANGED);
    } catch (err) { friendErrToast(err); }
  };
  if (typeof window.__showConfirm === 'function') {
    window.__showConfirm(t('contacts.blockTitle'), t('contacts.blockConfirm', { name }), run);
  } else { run(); }
}

async function unblockFriend(f) {
  try {
    await api.unblockFriend(f.userId);
    saveBlockedCache(loadBlockedCache().filter(b => b.userId !== f.userId));
    await refresh();
    emit(window, EVENTS.FM_FRIENDS_CHANGED);
  } catch (err) { friendErrToast(err); }
}

/**
 * 搜索提交（唯一流水：桌面搜索框回车 / 手机常驻搜索条 两处同源；enter-search 批
 * 2026-11-26 撤掉专用提交键后，桌面唯一手势就是回车）。
 * 常驻搜索条批（作者令 2026-11-02 07:13）：手机消息/联系人两页搜索框固定页顶、
 * 输入即搜 ⇒ 手机侧调用带 `{ throttle: false }`（输入去抖已在上游做），桌面键
 * 保持 1s 反爬最小间隔。空串 = 清场回列表（结果卡/错误卡一并收起，与「点外面
 * 收起搜索卡」同一语义面）。
 * @param {string} rawQ
 * @param {{ throttle?: boolean }} [opts]
 */
export async function submitSearch(rawQ, opts = {}) {
  const q = String(rawQ || '').trim();
  const prevQ = searchQ;
  searchQ = String(rawQ || '');
  if (!q) {
    // 件一（2026-11-02）：空串 = 清场回列表 —— `searchQ` 现在同时是**好友列表本地
    // 过滤**的输入源（描述进检索）⇒ 这里必须重渲一次把过滤解除，否则清空搜索后
    // 列表会停在「过滤后为空」的旧态（手机常驻条清空键踩的就是这条）。
    searchQ = '';
    if (searchResult || searchErrorKind || prevQ) { searchResult = null; searchErrorKind = null; render(); }
    return;
  }
  if (searching) return;
  const now = Date.now();
  if (opts.throttle !== false && now - lastSearchAt < 1000) return; // anti-crawl min interval
  lastSearchAt = now;
  verifyFor = null;
  searching = true;
  searchErrorKind = null;
  render(); // loading 态（输入值经 searchQ 存活）
  try {
    searchResult = await api.searchUser(q);
    searchErrorKind = null;
  } catch (err) {
    // 失败分态（09-06 作者令拆分「未找到」；0908 作者令再按 err.status 三分）：
    // 401/403→登录失效卡（fm-auth-required 全局链保留，卡片为兜底可见反馈；
    // 登录架构落地批 A 起无重登键 —— 跳转走全局链）；404→「Neblink 未启用」
    // （≠「未找到」，found:false 恒 200）；5xx/422/429/网络/窗口期→可重试卡。
    searchResult = null;
    searchErrorKind = api.errKind(err);
  }
  searching = false;
  render();
}

// ── Search (submit-style, 1s min interval) ───────────────
// 0906 布局修复（作者反馈「结果在同一行，把其他内容挤到一边」）：搜索块
// .fm-search-block 为列布局——输入行 .fm-search 只承载输入壳，结果区
// （命中卡/未找到/加载/失败）作为其下方的独立整宽块，永不做行内 flex 子项。
// desktop-search-field 批（2026-11-17）：输入行壳收编 socialSearchCore.buildFieldShell
// （与手机常驻条/桌面消息面板搜索框**同一构建器**：lucide search 图标 + 清空键 +
// .sf-field.nf-glass 玻璃壳，几何令牌单源 css/searchField.css）。
// enter-search 批（作者令 2026-11-26 17:34「设备和联系人面板不需要专门有一个搜索，
// 和其他的保持一致回车搜索就行了」）：**撤掉专用「搜索」提交键**，本面板与手机
// 常驻条/桌面消息面板/收藏页搜索框四者形态一致（输入框 + 回车）。提交语义 = 同一
// 条 `submitSearch` 流水（1s 最小间隔/六态结果卡/清空键/Esc 清场零改动）；回车判据
// 收归 `imeGuard.js#commitEnter`（Enter 不带 Shift、组字中不触发），本文件不再自持
// 第二份「Enter + 组字」判定。
function buildSearch() {
  const block = el('div', 'fm-search-block');
  const row = el('div', 'fm-search');
  const input = document.createElement('input');
  input.className = 'fm-search-input';
  input.type = 'text';
  input.autocomplete = 'off';
  input.value = searchQ; // preserved across panel re-renders
  const { shell, clear } = buildFieldShell(input, { placeholder: t('contacts.searchPlaceholder') });
  input.addEventListener('input', () => { searchQ = input.value; });
  // ⑤ A4：搜索框组字 Enter 不得提交（此前零判定）。
  bindImeGuard(input);
  input.addEventListener('keydown', (e) => {
    if (isImeComposing(e, input)) return; // 组字中：整个按键归输入法
    if (commitEnter(e, input)) { submitSearch(input.value.trim()); return; }
    if (e.key === 'Escape') {
      // Esc = 清空回列表（与手机常驻条同语义；空串腿 = 既有清场流水）。
      e.preventDefault();
      if (!input.value) return;
      input.value = '';
      searchQ = '';
      shell.classList.remove('has-text');
      submitSearch('');
    }
  });
  // 清空键：清输入 + 空串提交（微信式「清空即回列表」，leg = submitSearch 空串）。
  clear.addEventListener('click', () => { searchQ = input.value; submitSearch(input.value.trim()); });
  if (searching) {
    // ④-P5 无障碍语义（enter-search 批改写）：原挂在提交键上的 loading 读数
    // （disabled/aria-busy）随按钮退役 ⇒ 迁到输入框 + 结果区的 role=status 卡
    // （buildSearching 的 aria-label = contacts.searching）。不可把输入框 disabled：
    // 焦点会掉，用户就按不动第二次回车。
    input.setAttribute('aria-busy', 'true');
  }
  block.appendChild(row);
  row.appendChild(shell);
  if (searching) {
    block.appendChild(buildSearching());
  } else if (searchErrorKind) {
    block.appendChild(buildSearchError());
  } else if (searchResult) {
    block.appendChild(buildResultCard());
  }
  return block;
}

// 加载态：区域级三点脉冲（+输入框 aria-busy 读数；禁静默空白）
function buildSearching() {
  const card = el('div', 'fm-result-card fm-searching');
  card.setAttribute('role', 'status');
  card.setAttribute('aria-label', t('contacts.searching'));
  card.appendChild(el('i'));
  card.appendChild(el('i'));
  card.appendChild(el('i'));
  return card;
}

// 请求失败态（0908 作者令三分态）：明确反馈，不冒充「未找到」。
// auth → 登录失效卡（全局 fm-auth-required 链保留，卡片为兜底可见反馈；
// 登录架构落地批 A 起无重登键 —— 跳转走全局链）；neblinkOff → 「Neblink 未启用」；
// retryable → 可重试文案（网络错另有 fm-network-error 全局 toast，并存不冲突）。
function buildSearchError() {
  const card = el('div', 'fm-result-card fm-search-error');
  card.setAttribute('role', 'alert');
  if (searchErrorKind === 'auth') {
    mountAuthExpired(card);
  } else if (searchErrorKind === 'neblinkOff') {
    card.appendChild(el('div', 'fm-empty', t('contacts.neblinkOff')));
  } else {
    card.appendChild(el('div', 'fm-empty', t('contacts.searchError')));
  }
  return card;
}

// 好友操作失败 toast 分态（0908 作者令：delete/block/unblock 同族折叠拆分）：
// auth→登录引导；404→Neblink 未启用；其余 HTTP 错→networkError 现文案。
// 网络错（err 无 status）已由 fm-network-error 全局 toast 覆盖，本地跳过
// 避免双提示。
function friendErrToast(err) {
  if (!err || err.status === undefined) return;
  const kind = api.errKind(err);
  const key = kind === 'auth' ? 'contacts.searchAuthError'
    : kind === 'neblinkOff' ? 'contacts.neblinkOff'
    : 'messages.networkError';
  window.__showToast?.(t(key), 'error');
}

function buildResultCard() {
  const card = el('div', 'fm-result-card');
  const r = searchResult;
  if (!r.found) {
    // 空结果态：主文案 + 常识提示（对方可能未设置用户名 / 输入有误）
    card.appendChild(el('div', 'fm-empty', t('contacts.notFound')));
    card.appendChild(el('div', 'fm-empty-hint', t('contacts.notFoundHint')));
    return card;
  }
  // 契约 v1.0 搜索结果（friendsApi 归一后内部扁平形态）：username 可空、
  // displayName 永不空（服务端 fallback 链镜像）、relation_status 六态。
  // 分层结构（微信式）：头像 / 显示名 / @Username。
  const person = el('div', 'fm-result-person');
  person.appendChild(avatarEl({ userId: r.userId, neblinkId: r.username, avatarUrl: r.avatar, name: r.displayName }, 40));
  const meta = el('div', 'fm-row-meta');
  meta.appendChild(el('div', 'fm-row-name', r.displayName || r.username || r.userId || ''));
  const handle = r.username ? (r.username.includes('@') ? r.username : `@${r.username}`) : '';
  const idLine = handle && r.userId && r.userId !== r.username
    ? `${handle} · ${r.userId}`
    : (handle || (r.userId ? `ID: ${r.userId}` : ''));
  if (idLine) {
    meta.appendChild(el('div', 'fm-row-sub', idLine));
  }
  person.appendChild(meta);
  card.appendChild(person);

  // ── relation_status 六态 → 状态文案 + 动作区（契约 §4.1 逐态映射；值缺失按
  // addable 兜底，窗口期/载荷残缺时不渲染成死卡）。可加性判断以服务端
  // relation_status 为唯一事实源（本端不再做好友/在途推断）；唯一保留的本地
  // 乐观态是本次会话刚发出的请求（sentTo），服务端列表刷新前给出即时反馈。
  const rs = r.relation_status || 'addable';
  const username = r.username || '';
  const foot = el('div', 'fm-result-foot');

  if (rs === 'self') {
    foot.appendChild(el('span', 'fm-status-text', t('contacts.self')));
    card.appendChild(foot);
    return card;
  }

  if (rs === 'already_friends') {
    // 已好友 → 状态「已是好友」+「发消息」（复用好友行同款 openChatWithFriend 链路）
    foot.appendChild(el('span', 'fm-status-text', t('contacts.alreadyFriends')));
    const msgBtn = el('button', 'fm-msg-btn', t('contacts.sendMessage'));
    msgBtn.addEventListener('click', () => {
      const fr = friends.find(f => f.userId === r.userId)
        || { userId: r.userId, neblinkId: username, name: r.displayName, avatarUrl: r.avatar };
      openChatWithFriend(fr);
    });
    foot.appendChild(msgBtn);
    card.appendChild(foot);
    return card;
  }

  if (rs === 'outgoing_pending' || (rs === 'addable' && (sentTo.has(username.toLowerCase()) || (r.userId && sentTo.has(`id:${r.userId}`))))) {
    // 我方出站待处理 → 「等待对方处理」（sentTo 为乐观回显，非服务端态）
    foot.appendChild(el('span', 'fm-status-text', t('contacts.outgoingPending')));
    card.appendChild(foot);
    return card;
  }

  if (rs === 'incoming_pending') {
    // 对方入站待我处理 → 「回应请求」accept/decline（requestId 从已加载的
    // 请求列表取；列表落后时后台 refresh，按钮态随重渲染回归）
    const rq = incoming.find(x => x.from?.userId === r.userId && (x.status || 'pending') === 'pending');
    if (!rq) { refresh(); return card; }
    foot.appendChild(el('span', 'fm-status-text', t('contacts.respondRequest')));
    const accept = el('button', 'fm-req-accept', t('contacts.accept'));
    accept.addEventListener('click', async () => {
      accept.disabled = true;
      try { await api.acceptFriendRequest(rq.requestId); } catch { /* keep */ }
      searchResult = null;
      await refresh();
      emit(window, EVENTS.FM_FRIENDS_CHANGED);
    });
    const decline = el('button', 'fm-req-decline', t('contacts.decline'));
    decline.addEventListener('click', async () => {
      decline.disabled = true;
      try { await api.declineFriendRequest(rq.requestId); } catch { /* keep */ }
      searchResult = null;
      await refresh();
    });
    foot.appendChild(accept);
    foot.appendChild(decline);
    card.appendChild(foot);
    return card;
  }

  if (rs === 'blocked_by_me') {
    // 我拉黑对方（调用者私有信息可安全显示）→ 禁用添加 + 「取消拉黑」入口
    foot.appendChild(el('span', 'fm-status-text fm-blocked-tag', t('contacts.blocked')));
    const ub = el('button', 'fm-unblock-btn', t('contacts.unblock'));
    ub.addEventListener('click', async () => {
      ub.disabled = true;
      try {
        await api.unblockFriend(r.userId);
        saveBlockedCache(loadBlockedCache().filter(b => b.userId !== r.userId));
      } catch (err) { friendErrToast(err); }
      searchResult = null;
      await refresh();
      emit(window, EVENTS.FM_FRIENDS_CHANGED);
    });
    foot.appendChild(ub);
    card.appendChild(foot);
    return card;
  }

  // addable（默认兜底）：无关系/可发起（含被对方拉黑，不可区分 §5.4）——
  // 微信式验证消息流（≤50 字，可选，Enter 直发）
  if (verifyFor === username) {
    const box = el('div', 'fm-verify-box');
    const input = document.createElement('input');
    input.className = 'fm-verify-input';
    input.maxLength = 50;
    input.placeholder = t('contacts.verifyMessagePlaceholder');
    // ① 发送键（作者 2026-09-14 主诉）：自带类名 `fm-verify-send`——旧形态只带
    // 裸 `glass-control`，样式只能靠结构选择器 `.fm-verify-box button.glass-control
    // :not(.fm-verify-cancel)` 命中（sapphire.css），断言也无从定位本键本体。
    // `cfg-btn-primary` = ③ 发送键族统一批：只为承接既有主操作墨色（既有类名），
    // 材质/几何/状态由 `sapphire.css` 的发送族块统一覆盖。
    const sendBtn = el('button', 'glass-control cfg-btn-primary fm-verify-send', t('messages.send'));
    // ① 可提交性谓词（唯一来源）：按钮 enabled 态与 Enter 路径**共用**它，
    // 杜绝「按钮禁用而 Enter 照发」的双写分叉。
    // 唯一真「不能提交」态 = 在飞（sending）；附言为**可选**（i18n 逐字
    // 「发送验证消息（可选）」/『Add a message (optional)』、friendsApi.js:263-266
    // `note?`）⇒ 空附言是可提交的合法输入，不得按「空=禁用」处理（那会删掉
    // 无附言发请求这条既有活路径）。username 缺失（契约允许 username 可空）时
    // 请求无法成立 ⇒ 一并 fail-closed 为禁用（不再「看着能点、点了发不出去」）。
    let sending = false;
    const canSend = () => !sending && !!username;
    const syncSendState = () => {
      sendBtn.disabled = !canSend();
      // ③ R2（掉线灰）：本键的链路档与发送键族**同一机制**——断连 ⇒ 挂
      // `.disconnected`（`sapphire.css` 发送族块的末档，灰 + not-allowed）。
      // 判据出处 = `state.js:60` 的 `connected`，与 `ws.js:119`（主对话框基准）/
      // `messages.js:1160`（会话窗）/ `dropbox.js:299`（设备输入条）逐字同源，
      // 🔴 禁第二份判据、禁字面量色值（掉线档的色由本族既有 token 承接）。
      sendBtn.classList.toggle('disconnected', !state.connected);
      if (sending) sendBtn.setAttribute('aria-busy', 'true');
      else sendBtn.removeAttribute('aria-busy');
    };
    const doSend = async () => {
      if (!canSend()) return; // click / Enter 双路同闸（旧形态 Enter 无判定 ⇒ 在飞中再按 Enter 会重复 POST）
      sending = true;
      syncSendState();
      try {
        await api.sendFriendRequest(username, input.value.trim());
        sentTo.add(username.toLowerCase());
        if (searchResult?.userId) sentTo.add(`id:${searchResult.userId}`);
        // F2：就地翻转搜索卡 relation_status——此后任何 refresh/重渲染都不再
        // 依赖 sentTo 或搜索时刻的陈旧 rs，卡片稳定停「等待对方处理」。
        if (searchResult?.found) searchResult.relation_status = 'outgoing_pending';
      } catch (err) {
        if (err && err.status === 409) {
          // 重复申请（neblink-server friends.rs:399-404 语义：同对 pending 已
          // 存在）——请求确实在服务端在途，按「已申请」处理：就地翻转卡片态，
          // 绝不回退「加好友」可点态（0908 分发器对焦①b；旧统一 catch 吞掉
          // 409 是「验证中弹回加好友」根因之一）。
          sentTo.add(username.toLowerCase());
          if (searchResult?.userId) sentTo.add(`id:${searchResult.userId}`);
          if (searchResult?.found) searchResult.relation_status = 'outgoing_pending';
          window.__showToast?.(t('contacts.alreadyRequested'), 'info');
        } else {
          friendErrToast(err); // F4：HTTP 类失败分态 toast（网络错由全局 fm-network-error 覆盖，friendErrToast 内已跳过）
        }
      }
      sending = false;
      verifyFor = null;
      render();
    };
    sendBtn.addEventListener('click', doSend);
    // ③ R2 初始拍：验证卡可能在**已断连**的链路上被渲染（此时不会有 onDisconnect
    // 事件再来敲门）⇒ 建键即按链路态定档，禁只依赖后续事件（否则漏档）。
    sendBtn.classList.toggle('disconnected', !state.connected);
    // Enter 直发 + 取消回退（微信常识：附言后点发送；不想发可退出）
    // ⑤ A4：验证附言组字 Enter 不得直发（此前零判定）。
    // ① 2026-09-14：Enter 与 click 同闸——`doSend()` 自带 `canSend()` 判定
    // （本行不再写第二份判据，避免「按钮禁用、Enter 照发」的旧分叉复活）。
    bindImeGuard(input);
    input.addEventListener('keydown', (e) => {
      if (isImeComposing(e, input)) return;
      if (e.key === 'Enter') { e.preventDefault(); doSend(); }
    });
    const cancelBtn = el('button', 'glass-control fm-verify-cancel', t('contacts.cancelVerify'));
    cancelBtn.addEventListener('click', () => { verifyFor = null; render(); });
    box.appendChild(input);
    box.appendChild(sendBtn);
    box.appendChild(cancelBtn);
    card.appendChild(box);
    setTimeout(() => input.focus(), 0);
    return card;
  }
  const addBtn = el('button', 'fm-add-btn', t('contacts.addFriend'));
  addBtn.addEventListener('click', () => { verifyFor = username; render(); });
  foot.appendChild(addBtn);
  card.appendChild(foot);
  return card;
}

// ── Requests (「新的朋友」) ───────────────────────────────
function buildRequests() {
  const wrap = el('div', 'fm-requests');
  if (incoming.length === 0 && outgoing.length === 0) {
    if (listErrorKind) {
      // R4（20260911）：请求区此前无错误分支——加载失败时 incoming/outgoing
      // 保持 []，于是「失败」被折叠成「暂无好友请求」（用户以为真的没有请求）。
      // 与列表区同规则：仅在无缓存数据（in/out 皆空）时以错误态替代空态；
      // 有缓存数据仍 keep-last-known 不打扰。分态与列表区同源（api.errKind）：
      // auth → 登录失效 + 重新登录；neblinkOff → Neblink 未启用；
      // 其余（retryable）→ 请求区专属文案 contacts.requestsError + 重试。
      const errWrap = el('div', 'fm-empty');
      errWrap.setAttribute('data-fm-req-error', listErrorKind); // 断言契约（与视觉文案解耦，镜像 data-fm-list-error）
      if (listErrorKind === 'auth' || listErrorKind === 'login') {
        // 与列表区共用 mountAuthExpired —— 失效/未登录文案 + 重登键（报障批 2026-12-06）。
        mountAuthExpired(errWrap, listErrorKind);
      } else if (listErrorKind === 'neblinkOff') {
        errWrap.appendChild(el('div', null, t('contacts.neblinkOff')));
      } else {
        errWrap.appendChild(el('div', null, t('contacts.requestsError')));
        const retry = el('button', 'glass-control', t('contacts.retry'));
        retry.style.marginTop = '8px';
        retry.addEventListener('click', () => { listErrorKind = null; refresh(); });
        errWrap.appendChild(retry);
      }
      wrap.appendChild(errWrap);
      return wrap;
    }
    wrap.appendChild(el('div', 'fm-empty', t('contacts.noRequests')));
    return wrap;
  }
  for (const rq of incoming) wrap.appendChild(requestRow(rq, 'in'));
  if (outgoing.length > 0) {
    wrap.appendChild(el('div', 'fm-req-group', t('contacts.sentRequests')));
    for (const rq of outgoing) wrap.appendChild(requestRow(rq, 'out'));
  }
  return wrap;
}

function requestRow(rq, dir) {
  const person = dir === 'in' ? (rq.from || rq) : (rq.to || rq);
  const row = el('div', 'fm-row fm-req-row');
  row.appendChild(avatarEl(person || {}, 36));
  const meta = el('div', 'fm-row-meta');
  const displayName = person?.name || person?.neblinkId || person?.userId || '';
  meta.appendChild(el('div', 'fm-row-name', displayName));
  const handle = person?.neblinkId
    ? (person.neblinkId.includes('@') ? person.neblinkId : `@${person.neblinkId}`)
    : '';
  const idLine = handle && person?.userId && person.userId !== person.neblinkId
    ? `${handle} · ${person.userId}`
    : (handle || (person?.userId ? `ID: ${person.userId}` : ''));
  if (idLine) meta.appendChild(el('div', 'fm-row-sub fm-req-id', idLine));
  if (rq.note) meta.appendChild(el('div', 'fm-row-sub', rq.note));
  row.appendChild(meta);
  if (rq.createdAt) row.appendChild(el('span', 'fm-req-time', fmtTime(rq.createdAt)));

  const status = rq.status || 'pending';
  if (status !== 'pending') {
    row.appendChild(el('span', 'fm-status-text',
      status === 'accepted' ? t('contacts.accepted') : t('contacts.declined')));
    return row;
  }
  if (dir === 'out') {
    row.appendChild(el('span', 'fm-status-text', t('contacts.outgoingPending')));
    return row;
  }
  const accept = el('button', 'fm-req-accept', t('contacts.accept'));
  accept.addEventListener('click', async (e) => {
    e.stopPropagation();
    accept.disabled = true;
    try { await api.acceptFriendRequest(rq.requestId); } catch { /* keep */ }
    await refresh();
    emit(window, EVENTS.FM_FRIENDS_CHANGED);
  });
  const decline = el('button', 'fm-req-decline', t('contacts.decline'));
  decline.addEventListener('click', async (e) => {
    e.stopPropagation();
    decline.disabled = true;
    try { await api.declineFriendRequest(rq.requestId); } catch { /* keep */ }
    await refresh();
  });
  const btns = el('span', 'fm-req-btns');
  btns.appendChild(accept);
  btns.appendChild(decline);
  row.appendChild(btns);
  return row;
}

// ── 群组一期：发起群聊入口 + 群邀请区（建群/邀请契约 = 主卡案1② + A-4）──
function buildCreateGroupEntry() {
  const entry = el('div', 'fm-nf-entry');
  entry.setAttribute('role', 'button');
  entry.setAttribute('tabindex', '0');
  const icon = el('span', 'fm-nf-icon');
  icon.replaceChildren(h('i', { 'data-lucide': 'users' }));
  entry.appendChild(icon);
  entry.appendChild(el('span', 'fm-nf-label', t('contacts.createGroup')));
  const chev = el('span', 'fm-nf-chevron', '');
  chev.replaceChildren(h('i', { 'data-lucide': 'chevron-right' }));
  entry.appendChild(chev);
  const open = () => openCreateGroupDialog();
  entry.addEventListener('click', open);
  entry.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); open(); } });
  return entry;
}

/** 入站群邀请行（accept/decline = POST /api/groups/{id}/invites/{inviteId}/accept|decline，
 *  主卡:249 接口清单逐字）。行内消费字段 = **契约为准**（GroupInviteEntry，
 *  model.rs:872-880 经 friendsApi.normalizeInviteRow 归一）：群行键 `groupId`、
 *  群名 `title`、邀请人 `inviter`（平铺 FriendPublic → 内部 {userId,neblinkId,name,
 *  avatarUrl}）。旧的多键猜测读法（groupName/conversationId/inviterId）已删——
 *  承载件里没有这些键，猜读只会把 undefined 渲染成 "undefined"。 */
function buildGroupInvites() {
  const wrap = el('div', 'fm-requests fm-group-invites');
  wrap.appendChild(el('div', 'fm-req-group', t('contacts.groupInvites')));
  for (const inv of groupInvites) {
    const row = el('div', 'fm-row fm-req-row fm-invite-row');
    const groupName = inv.title || '';
    const inviterName = (inv.inviter && (inv.inviter.name || inv.inviter.neblinkId || inv.inviter.userId)) || '';
    row.appendChild(avatarEl({ name: String(groupName) }, 36));
    const meta = el('div', 'fm-row-meta');
    meta.appendChild(el('div', 'fm-row-name', String(groupName)));
    meta.appendChild(el('div', 'fm-row-sub', t('contacts.groupInviteFrom', { name: String(inviterName) })));
    row.appendChild(meta);
    const btns = el('span', 'fm-req-btns');
    const accept = el('button', 'fm-req-accept', t('contacts.accept'));
    accept.addEventListener('click', async (e) => {
      e.stopPropagation();
      accept.disabled = true;
      try {
        await api.respondGroupInvite(String(inv.groupId), String(inv.inviteId), true);
        groupInvites = groupInvites.filter(x => x !== inv);
        render();
        emit(window, EVENTS.FM_GROUPS_CHANGED, {
          openConversationId: String(inv.groupId),
        });
      } catch (err) {
        accept.disabled = false;
        groupErrToast(err);
      }
    });
    const decline = el('button', 'fm-req-decline', t('contacts.decline'));
    decline.addEventListener('click', async (e) => {
      e.stopPropagation();
      decline.disabled = true;
      try {
        await api.respondGroupInvite(String(inv.groupId), String(inv.inviteId), false);
        groupInvites = groupInvites.filter(x => x !== inv);
        render();
      } catch (err) {
        decline.disabled = false;
        groupErrToast(err);
      }
    });
    btns.appendChild(accept);
    btns.appendChild(decline);
    row.appendChild(btns);
    wrap.appendChild(row);
  }
  return wrap;
}

// ── Wiring ───────────────────────────────────────────────
let initialized = false;

export function initContacts() {
  if (initialized) return;
  initialized = true;

  onMessage('friend_event', (msg) => {
    if (RELATION_STATE_EVENTS.has(msg.event)) {
      // 批 B 根因修复（增补①）：关系态事件到达 ⇒ **重置搜索卡片缓存** + 重取列表。
      invalidateSearchCard(msg.event);
      refresh();
    }
  });
  // 设备更新进度回显订阅（hotupdate 批 3 · G7）已随件五（2026-11-02）退役：联系人设备行
  // 不再有更新面 ⇒ 无 `onDeviceUpdateChange` 订阅者（该订阅面在 `neblink.js` 仍属共享
  // store 的导出，其它面将来要用可直接接，零死调用）。
  // P3 error surface — friendsApi dispatches on auth failure / network error.
  // `{auto:true}`: this is not a user gesture — it fires once per failed
  // friendship request, so it must not open an OAuth window per event
  // (repeat guard, 2026-09-15 OIDC fix; the 登录失效卡 itself stays the
  // visible manual retry surface).
  // `deferPopup:true`（作者根因批 2026-10-31）：自动链**零 window.open** ——
  // 微信内置浏览器对非手势 window.open 弹系统拦截窗，401 轮询不停则弹窗循环；
  // 登录卡页面内单飞，卡内「重新打开登录页面」键才是真手势的唯一点开入口。
  window.addEventListener('fm-auth-required', () => { openLoginModal({ auto: true, deferPopup: true }); });
  window.addEventListener('fm-network-error', () => { window.__showToast?.(t('messages.networkError'), 'error'); });
  // `fm-friends-changed` 由**他模块**派发（`messages.js` 的 friend_accepted/friend_request
  // 分支、以及本模块自身 accept/unblock 之后）⇒ 同一条关系态判据必须同样生效，否则
  // 「消息面板收到帧」这条路径会绕过缓存失效（禁两份判据：缓存失效只在
  // `invalidateSearchCard` 一处，两个入口都调它）。
  window.addEventListener('fm-friends-changed', () => {
    invalidateSearchCard('fm-friends-changed');
    refresh();
  });
  window.addEventListener(EVENTS.FM_REMARK_CHANGED, (e) => {
    const d = /** @type {CustomEvent<{userId?: string, remark?: string|null}>} */ (e).detail || {};
    if (!d.userId) return;
    const remark = d.remark || null;
    let changed = false;
    for (const f of friends) {
      if (f && f.userId === d.userId && (f.remark || null) !== remark) {
        f.remark = remark;
        changed = true;
      }
    }
    const blocked = loadBlockedCache();
    let blockedChanged = false;
    for (const b of blocked) {
      if (b && b.userId === d.userId && (b.remark || null) !== remark) {
        b.remark = remark;
        blockedChanged = true;
      }
    }
    if (blockedChanged) saveBlockedCache(blocked);
    if (changed || blockedChanged) render();
  });

  // Refresh when the panel becomes active (covers login-state changes + §3.1③ 惰性标记)。
  const panel = document.getElementById('panel-contacts');
  if (panel) {
    new MutationObserver(() => {
      if (panel.classList.contains('active')) {
        // 惰性标记清点（§3.1③）：事件期间取数失败过 ⇒ 打开即见的保证不能只靠
        // 「上一次那拍成功」，此处强制重取一次（`refresh()` 恒走 `GET /api/friends`）。
        if (consumeRelationStateDirty()) {
          console.debug('[contacts] panel activated while relation-state refresh had failed — re-fetching');
        }
        refresh();
        if (botEnabled() && botsCache.length === 0) void refreshBots();
      }
    }).observe(panel, { attributes: true, attributeFilter: ['class'] });
  }

  // 设备段在线态 = **推送驱动**（卡 O10）：唯一推送源 = neblink.js 的
  // `onNeblinkStatus`（`/api/neblink/status` 落地拍，WS `peerListChanged` 已在其上游
  // 汇流）。本面板**不引入任何轮询**（修前的 3s 轮询属于设置面板账号段，已解绑）。
  // 面板不在场 ⇒ 不渲染（下次激活由既有 MutationObserver 触发 refresh/render）。
  onNeblinkStatus(() => { if (panelActive()) render(); });

  // ── ③ R2（掉线灰）：验证卡发送键的**链路两拍** ────────────────────────
  // 与 `dropbox.js:700-705` 同款（断连加类 / 重连去类），判据同为 ws.js 的连接态
  // 回调 ⇒ 与主对话框（`ws.js:119` 的 `syncSendButtonConnState`）同源。
  // 本键是**按需渲染**的（验证卡随 searchResult 出现），故两拍都在已渲染的键上
  // 就地打类；建键那拍的初值由上面的「初始拍」承接（两处合起来覆盖全时序）。
  onDisconnect(() => {
    document.querySelectorAll('button.fm-verify-send').forEach((b) => b.classList.add('disconnected'));
  });
  onReconnect(() => {
    document.querySelectorAll('button.fm-verify-send').forEach((b) => b.classList.remove('disconnected'));
  });

  // ── ⑦（作者 2026-09-15）：搜索结果提示小面板必须能收起 ────────────────
  // 作者原话：「搜索用户之后出现的 User not found / The user may not have set a
  // Username yet, or the input may be wrong 小面板，还是不会自动收起。」
  //
  // 口径 = **全站悬浮面板统一惯例**：点面板外即收起（本处「面板」= 搜索块
  // `.fm-search-block`，卡片 `.fm-result-card` 是其子项）。逐字对齐既有先例
  // 「已退役的头部用量环拖动模块」（用 `mousedown` 而非 `click`：拖动时松手点可能落在面板外，
  // click 会把「拖完松手」误判成「点外面」；外加 Escape —— 同族面板同款成对口径）。
  // 🔴 **不引入定时器**：全站面板族无超时惯例（超时只属 toast 族 —— `modal.js:221-224` /
  // `utils.js:880-885`）⇒ 本面板加超时就是自创双标。
  // 🔴 搜索输入框/清空键都在 `.fm-search-block` 内 ⇒ 「点搜索框即收起」被 contains 判据挡掉。
  // 🔴 历史考证（forensic §6）：本面**从未有过**收起实现（全历史 0 命中）⇒ 首次修复。
  const dismissSearchCard = (reason) => {
    if (!searchResult && !searchErrorKind) return;
    searchResult = null;
    searchErrorKind = null;
    console.debug(`[contacts] search card dismissed (reason=${reason})`);
    render();
  };
  document.addEventListener('mousedown', (e) => {
    if (!searchResult && !searchErrorKind) return;
    const block = document.querySelector('.fm-search-block');
    if (block && e.target instanceof Node && block.contains(e.target)) return;
    dismissSearchCard('outside-mousedown');
  });
  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return;
    // 行内编辑器（备注 / 验证附言）自己有 Esc 语义 ⇒ 让它们先处理（同一键不得双消费）。
    if (document.querySelector('.fm-remark-edit, .fm-verify-input')) return;
    dismissSearchCard('escape');
  });

  window.addEventListener('bot-list-changed', () => { if (botEnabled()) void refreshBots({ force: true }); });
  window.addEventListener(EVENTS.BOT_CACHE_UPDATED, () => {
    if (!botEnabled()) return;
    const next = getCachedBots();
    if (next !== botsCache) {
      botsCache = next;
      render();
    }
  });
  window.addEventListener(EVENTS.BOT_FEATURE_ENABLED, () => { void refreshBots({ force: true }); render(); });
  window.addEventListener(EVENTS.BOT_FEATURE_DISABLED, () => { botsCache = []; setCachedBots([]); render(); });
  window.addEventListener(EVENTS.BOT_DELETED, (e) => {
    const botId = e?.detail?.botId;
    if (!botId) return;
    botsCache = botsCache.filter((b) => b.id !== botId);
    setCachedBots(botsCache);
    render();
  });
  window.addEventListener(EVENTS.FM_FRIEND_REMOVED, (e) => {
    const uid = e?.detail?.userId;
    if (!uid) return;
    friends = friends.filter((x) => String(x.userId) !== String(uid));
    saveBlockedCache(loadBlockedCache().filter((b) => String(b.userId) !== String(uid)));
    setFriendTrusted(uid, false);
    render();
  });

  botsCache = seedBotsFromCache();
  render();
  void refreshBots();
  if (loggedIn()) refresh();
}

/** Used by messages.js for the not-friend gate (§3.3/R8). Blocked rows stay
 *  in the list (WeChat-style) but are not messageable - same gate as deleted. */
export function isFriendUser(userId) {
  return friends.some(f => f.userId === userId && !f.blocked);
}
