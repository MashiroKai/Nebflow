/**
 * NebLink — P2P device discovery via NebLink Server.
 * Device pairing: mystand.space login → auto-configure NebLink.
 */
import state from './state.js';
import { key, setDeviceScopeId } from './branding.js';
import { getActiveDeviceId, setActiveDeviceId, appendDeviceQuery } from './deviceScope.js';
// ⑨ 消息缓存生命周期挂靠点（作者 2026-09-12 口径：v1 介质 = localStorage 持久
// 落盘；登出清缓存）。方向是单向的：fmMessageCache 只依赖 branding.js，
// 本模块依赖它 —— 无环（scripts/check-circular.mjs 守）。
import { setCacheAccount, clearMessageCache } from './fmMessageCache.js';
// ⑩ Dropbox 消息缓存（fmDropboxCache.js）：与好友消息缓存**同一登出链、同一时机**。
// 分区键仍只有一份来源（`fmMessageCache.getCacheAccount()`），此处只补整槽清除。
import { clearDeviceMessageCache } from './fmDropboxCache.js';
// sessperf Phase B（2026-09-20）：本地优先层（IndexedDB，唯一属主 `localStore.js`）
// 的**生命周期两个挂点**都在这条既有链上：① 状态拍落位账号分区（`openLocalStore`，
// 与 `setCacheAccount` 同拍、同一分区键）；② 登出/换账号（`clear('all')`）。
import { openLocalStore, clear as clearLocalStore } from './localStore.js';
import { escapeHtml } from './utils.js';
import { t } from './i18n.js';
// C3（登录架构批 2026-12-02）：未登录读数 ⇒ 跳官网个人主页（跳转单点）。
import { jumpOfficialProfile } from './officialSite.js';

import { onMessage, sendWs } from './ws.js';
import { lookupAvatar, rememberAvatarProfile, lastKnownAvatarProfile, forgetAvatarProfile } from './avatarCache.js';
// knownAccounts.js（切换账号的本地账号记忆）已随 auth-trim 批（2026-10-20 作者令）
// 整体删除：设置页「切换账号/退出登录」两键退役 ⇒ 记忆的唯一消费面不存在。
// NOTE: dropbox.js is dynamically imported at the click site - P2-4 cycle cut
// (neblink <-> dropbox mutual import).

let neblinkState = {
  device: null,
  peers: [],
  paired: false,
  pairing: false,
  enrollMsg: '',
  // User login state: true when a NebLink device credential exists and
  // NebLink is enabled (reported by the backend).
  loggedIn: false,
  // 失效态（作者报障批 2026-12-06：「手机端没有好友/bot，控制台说登录已失效」）。
  // **与 `loggedIn === false` 不是一回事**：后者是服务端 2xx 明确答「没有登录」，
  // 前者是**鉴权被判失效**——`/api/neblink/status` 自己吃 401/403（引擎
  // `{"error":"Unauthorized"}`+`X-Nf-Reason`，或 relay ingress 门
  // `{"error":"Missing token"}` 无 reason 头 = 请求根本没到引擎，
  // PerceptionRoutesAuthGateSpec 已把两种 403 分形钉成结构事实）。
  // 两个状态页必须给不同文案 + 可点重登（「空/未登录/失效」三态不得共用一句话）。
  authExpired: false,
  // ①opt-A3（方案 §2.1）：relay 隧道状态进 state，供「降级增量回补」判据消费
  // （`relay.available === true` 才算通道可用）。形状 = /api/neblink/status 的
  // `relay` 对象原文 {available, authRejected, lastRejectedStatusCode,
  // lastRejectedAt, selfHeal}（NeblinkRelayTunnel.statusJson）；未取到 = null。
  relay: /** @type {{available?: boolean, authRejected?: boolean, lastRejectedStatusCode?: number|null, lastRejectedAt?: number|null, selfHeal?: string, signedOutElsewhere?: boolean}|null} */ (null),
  // 缺陷 A（加法字段）：`/status` 的 `credentialIssue` 原文（{code, reason, action, error}）；
  // null = 本机凭据面读干净（老网关缺该键也走这里 ⇒ 降级安全）。
  credentialIssue: /** @type {{code?: string, reason?: string, action?: string, error?: string}|null} */ (null),
  // 缺陷 A（判据 G6）：`/status` 非 2xx 的降级读数（{status}）；null = 状态面健康。
  // 修前该端点 500 被 `if (!resp.ok) return;` 静默吞掉 ⇒ 假「已登录」中间态 + 零痕迹。
  statusDegraded: /** @type {{status: number}|null} */ (null),
  /** 隔离闸读数（`enrollIsolated === false` 才允许 `officialSite.js` 跳官网）。 */
  enrollIsolated: /** @type {boolean|undefined} */ (undefined)
};

// ── NL 号（Username）入口说明 ────────────────────────────
// 2026-09-05 10:54 裁定：NL 号 = 官网 Username，客户端不提供修改入口——
// 原 [U3] NL 号自定义 UI（查看/修改/available 实时检测，走 PUT
// /api/users/me/neblink-id）已整体移除；Username 统一经官网账号中心设置，
// 旧 neblink-id 端点同 release 退役（friend-search-contract §4.7）。
// contacts 列表/搜索卡片的 username 展示保持（friendsApi 契约归一）。

// ── 头像双态判定（共享）─────────────────────────────────
// 设置页头像区（sidebar.js renderSettings 的账号区）与 Activity Bar 头像
// （activityBar.js renderAvatar）共用同一套「登录且账号头像可用 → 显示照片，
// 否则显示 logo」判定。逻辑唯一来源在此，两侧只消费视图状态。
// 失败 URL latch：记住加载失败过的头像 URL（如无代理时账号头像不可达），
// 否则轮询刷新会反复显示坏 <img>，onerror 回落 logo 永远粘不住。
let avatarFailedUrl = '';

/** Record an avatar URL that failed to load (called from <img> onerror). */
export function noteAvatarFailure(url) {
  if (url) avatarFailedUrl = url;
}

/** Shared dual-state avatar view: { loggedIn, url, showPhoto }.
 *  Placeholder/fake URLs are filtered the same way for every consumer.
 *  2026-09-05 本地缓存优先（avatarCache.js）：命中即以 dataURL 直出——两个
 *  消费端（Activity Bar + 设置页）零请求即时渲染，消灭「登录了没头像」闪失；
 *  仅当源标记（avatarUrl 本身）变化或 TTL 过期才由缓存层后台回源。渲染路径
 *  从不等待网络。离线兜底：本会话拿不到 status（如启动即离线）时回落缓存里
 *  的 last-known 登录快照，跨刷新不丢头像（登出时 forgetAvatarProfile 清除）。 */
export function avatarViewState() {
  const url = neblinkState.device?.avatarUrl || '';
  const validAvatarUrl = url && url.startsWith('http') && !url.includes('example.com') ? url : '';
  let displayUrl = validAvatarUrl;
  let loggedIn = !!neblinkState.loggedIn;
  if (validAvatarUrl) {
    const cached = lookupAvatar(validAvatarUrl);
    displayUrl = cached || appendDeviceQuery('/api/neblink/avatar');
    rememberAvatarProfile(loggedIn, validAvatarUrl); // value-change short-circuited inside
  } else if (!neblinkState.device) {
    // No live status this session (offline boot / gateway restarting) — fall
    // back to the last-known snapshot instead of flashing the logo.
    const known = lastKnownAvatarProfile();
    if (known) { loggedIn = true; displayUrl = known.dataUrl; }
  }
  const showPhoto = loggedIn && !!displayUrl && avatarFailedUrl !== validAvatarUrl && avatarFailedUrl !== displayUrl;
  return { loggedIn, url: showPhoto ? displayUrl : '', showPhoto };
}

/** Paint the dual-state avatar slot: the photo when it is paintable, the logo
 *  otherwise. Both consumers (Activity Bar + settings account area) go through
 *  this one function, so the slot can never drift between them.
 *
 *  2026-09-15 闪烁修复（作者 12:16 报告①）。修前两个消费端都在**同一个同步任务**
 *  里翻转可见态：`photoEl.hidden = false` → 写 `src` → `logoEl.hidden = true`。
 *  可见态因此先于「照片可绘制」翻转，凡是需要真加载的一遍——冷字节首帧 /
 *  本地缓存未命中回落远端 URL 直拉（avatarCache.js 注释第 4 条的退化分支）/
 *  未命中→命中的 src 换帧 / 加载慢或失败——槽位都会**整个加载窗口空着**。
 *  实测（scripts/e2e-avatar-flicker.cjs）：空环 22~78 帧、持续 243~758 ms。
 *
 *  本函数把「翻到照片」推迟到字节就绪（`decode()` 落地 / 已 complete），
 *  期间由 logo 占着槽位 ⇒ 槽位永不空。**取舍链不变**（data URI → 远端 URL →
 *  logo），样式/尺寸/颜色/布局/语义一律不动——只是翻面的**时刻**改到
 *  「替代内容已就绪」。 */
export function paintAvatarSlot(photoEl, logoEl, url, showPhoto, onError) {
  if (onError) photoEl.onerror = onError;
  if (!showPhoto) {
    photoEl.hidden = true;
    if (logoEl) logoEl.hidden = false;
    return;
  }
  const show = () => { photoEl.hidden = false; if (logoEl) logoEl.hidden = true; };
  if (photoEl.getAttribute('src') !== url) {
    // New source: keep the logo on screen until the new bytes are paintable.
    photoEl.hidden = true;
    if (logoEl) logoEl.hidden = false;
    photoEl.setAttribute('src', url);
  }
  if (photoEl.complete && photoEl.naturalWidth > 0) { show(); return; }
  if (typeof photoEl.decode === 'function') {
    // decode() resolves once the image is decoded (ready to paint); it rejects
    // on a load error, which the onerror path owns (logo stays up).
    photoEl.decode().then(show, () => { /* onerror restores the logo */ });
  } else {
    photoEl.addEventListener('load', show, { once: true });
  }
}

/** Read-only accessor for the current NebLink state (used by the Activity Bar). */
export function getNeblinkState() {
  return neblinkState;
}

// Per-device remote update state: 'idle' | 'select' | 'updating' | 'done' | 'error' | 'timeout'
//
// 🔴 hotupdate 批 3 · G7：本变量是设备更新进度的**唯一**状态面——保留面原文（2026-09-15
// 摘除令注记）为「`deviceUpdateState` 的 WS 结果帧处理与其 i18n 键组**未删**，理由 =
// 远程更新是服务端面既有能力，本次只摘除其客户端入口」。入口恢复发生在**新家**
// （联系人面板设备行，`contacts.js`）⇒ 新家只**读/写**本变量与下述访问器，
// **禁**另建第二套进度状态变量、**禁**另建第二套结果帧处理（结果帧处理仍只有本文件
// `initNeblink()` 里那一处）。
//
// `timeout`（批 3 新增档）= 触发/受理面（裁定 7 的外层 300s）等不到任何结果帧时的
// 收口档：它是**同一条状态机**的追加档，不是第二个变量。
let deviceUpdateState = {};
let _rerender = null;

/** 设备更新状态订阅面（与既有 `onNeblinkStatus`/`statusSubscribers` 同款单点模式）：
 *  联系人面板设备行据此把进度回显刷成最新（结果帧的消费方仍只有本文件一处）。 */
const deviceUpdateSubscribers = new Set();

export function onDeviceUpdateChange(cb) {
  deviceUpdateSubscribers.add(cb);
  return () => deviceUpdateSubscribers.delete(cb);
}

/** 状态面变更的唯一播报点：既有保留面 `_rerender`（设置账号块）+ 新家订阅者。 */
function notifyDeviceUpdateChange() {
  _rerender?.();
  for (const cb of [...deviceUpdateSubscribers]) {
    try { cb(); } catch (e) { console.error('[neblink] device update subscriber failed:', e); }
  }
}

/** 现读某设备的更新状态（键 = `peer.deviceName`，与结果帧内 `device` 字段同口径）。 */
export function getDeviceUpdateState(deviceName) {
  return deviceUpdateState[deviceName] || null;
}

/** 触发面进入「更新中」（写入**同一条**状态机；`clientRequestId` 一并留存，供超时/重试
 *  复用同一枚幂等键——契约 §D.2「用户重试须复用同一个键」）。 */
export function markDeviceUpdating(deviceName, clientRequestId) {
  const prior = deviceUpdateState[deviceName];
  deviceUpdateState[deviceName] = {
    status: 'updating',
    clientRequestId: clientRequestId || prior?.clientRequestId || null,
  };
  notifyDeviceUpdateChange();
}

/** 触发/受理面等不到结果帧（外层 300s 上限）⇒ 同一条状态机的 `timeout` 档
 *  （幂等键沿用 ⇒ 重试仍复用同键）。 */
export function markDeviceUpdateTimeout(deviceName) {
  const cur = deviceUpdateState[deviceName];
  if (!cur || cur.status !== 'updating') return;
  deviceUpdateState[deviceName] = { status: 'timeout', clientRequestId: cur.clientRequestId || null };
  notifyDeviceUpdateChange();
  // 与既有 'done'/'error' 同款 TTL（10 秒后自动清除）：瞬态行状态不留陈旧回显。
  setTimeout(() => {
    if (deviceUpdateState[deviceName]?.status === 'timeout') {
      delete deviceUpdateState[deviceName];
      notifyDeviceUpdateChange();
    }
  }, 10000);
}

/** 重试复用：把该设备**当前这次逻辑请求**的幂等键交回触发点（契约 §D.2/H10
 *  「用户重试须复用同一个键」）。留存范围 = 触发/受理/超时/**错误**四档（错误档的含义
 *  是该次逻辑请求未被送达或未被受理 ⇒ 用户再点仍是「同一次请求」的重试）；
 *  触达 `done`（设备已受理并重启）⇒ 该次逻辑请求已成立，条目按既有 10s TTL 清空，
 *  此后再点即新请求（新键）。条目被 TTL 清除后同样返回 null。 */
export function pendingDeviceUpdateKey(deviceName) {
  const cur = deviceUpdateState[deviceName];
  if (!cur || !cur.clientRequestId) return null;
  if (cur.status === 'done') return null;
  return cur.clientRequestId;
}

export function getAuthToken() {
  return localStorage.getItem(key('token')) || '';
}

// ---- Fetch status ----
export async function fetchNeblinkStatus() {
  try {
    // M1（登录架构批 2026-12-02）：控制台登录/状态面只信 ticket 发的 cookie 会话，
    // 不再回退 localStorage Bearer（旧网关缺该键的降级语义不受影响）。
    const resp = await fetch('/api/neblink/status');
    if (!resp.ok) {
      // 🔴 缺陷 A（上游 S4 / 判据 G6）：修前这里是 `if (!resp.ok) return;` —— 状态端点
      // 500 被**完全静默吞掉**（用户看到停在旧值的假「已登录」中间态，控制台也零痕迹，
      // 「坏」持续存在却不可见）。现在：留可见痕迹（降级读数进 state）+ 一条归因 console。
      // 刻意**不**改写 `loggedIn`：拿不到权威读数时不猜，降级提示由渲染面承担。
      neblinkState.statusDegraded = { status: resp.status };
      // 失效态判据（报障批 2026-12-06）：401/403 = 鉴权被判失效（两道门同族：
      // 引擎 withAuth 拒 = 403「Unauthorized」+X-Nf-Reason；relay ingress 门拒 =
      // 403「Missing token」无 reason 头，隧道之前就断，引擎零痕）。这不是
      // 「没有登录」——它是「曾经登录过、现在被判死」⇒ 两页要出**失效**文案 +
      // 可点重登，而不是「登录 stand 账号后使用……」。5xx/网络错不置该位
      // （服务坏 ≠ 会话死，仍按降级处理，不误导用户去重登）。
      if (resp.status === 401 || resp.status === 403) neblinkState.authExpired = true;
      console.warn('[neblink] status poll failed', { status: resp.status });
      notifyStatusSubscribers();
      return;
    }
    const data = await resp.json();
    neblinkState.statusDegraded = null;
    neblinkState.authExpired = false;
    neblinkState.enrollIsolated = typeof data.enrollIsolated === 'boolean' ? data.enrollIsolated : undefined;
    // C3（登录架构批 2026-12-02）：未登录读数且**非隔离**实例 ⇒ 跳官网个人主页
    // （作者口径：控制台零登录 UI，入口只有官网 —— 未登录即 bug 的自愈出口）。
    // 判据在 officialSite.js 单点（只认显式 `enrollIsolated === false`：旧网关 /
    // 测试桩 / 隔离实例缺该键 ⇒ 不跳，e2e 与隔离实例不误跳产线域）。跳转后本函数
    // 照常完成状态落位（导航是异步的，卸载前状态面保持一致）。
    if (!data.loggedIn) jumpOfficialProfile(data);
    // 凭据面读数（加法字段 `credentialIssue`；老网关缺该键 ⇒ null ⇒ 不渲染）。
    neblinkState.credentialIssue =
      (data.credentialIssue && typeof data.credentialIssue === 'object') ? data.credentialIssue : null;
    const wasLoggedIn = neblinkState.loggedIn;
    neblinkState.loggedIn = !!data.loggedIn;
    // Normalize local device fields to match peer field names.
    // `githubLogin` (profile-complete batch, 2026-11-18): the gateway has always
    // returned it and the local device identity has always persisted it — the
    // value is the GitHub account name captured from the server's
    // `github_username` at enrollment (`NeblinkEnrollment` reads it off the
    // register response; `NeblinkService.updateDeviceInfo` merges, so an absent
    // incoming value keeps the stored one). It used to be unmapped because no
    // consumer existed; the profile surfaces now render it as the GitHub
    // binding, so it is threaded through here instead of being dropped.
    const d = data.device;
    if (d && d.id) {
      const tabDev = getActiveDeviceId();
      if (!tabDev) {
        setDeviceScopeId(d.id);
        setActiveDeviceId(d.id);
      }
    }
    neblinkState.device = d ? {
      deviceId: d.id,
      deviceName: d.name,
      platform: d.platform,
      capabilities: d.capabilities || {},
      userDescription: d.userDescription || '',
      avatarUrl: d.avatarUrl || '',
      githubLogin: d.githubLogin || '',
      // Google 绑定三态（2026-11-21 真值通路）：{bound, account} 对象 / false（未绑）/
      // null（未知：字段缺失 = 旧服务端，或服务端读取失败）。原样透传，不在此解释。
      google: (d.google && typeof d.google === 'object') ? d.google : (d.google === false ? false : null),
      // Account identity hints (switch-account, 2026-09-10): decoded
      // server-side from the persisted id_token's email/name claims
      // (read-only). Empty strings when the credential predates the claims
      // or the provider omitted them.
      email: d.email || '',
      displayName: d.displayName || ''
    } : null;
    // 账号记忆捕获（rememberAccount，原切换账号 spec §6）已随 auth-trim 批删除：
    // 「切换账号」入口退役 ⇒ 本地账号记忆（knownAccounts.js）连同其写入点一并退场。
    // F5（症状③防自过滤）：服务端 peers 若回显本机设备，下方 UI 合并
    // [{...local,isLocal}, ...peers] 会出现「本机 + 同名 peer」双行（数量虚增
    // 恰好 +1）。客户端整条链路零 self 防御（LAN announce 路径有、server 路径
    // 无），此处兜底；幽灵注册属服务端数据缺口（S3/S4），不在本修复面。
    const selfId = d ? d.id : null;
    neblinkState.peers = (data.peers || []).filter(p => !selfId || p.deviceId !== selfId);

    // ①opt-A3：relay 隧道状态（本批新增字段，加法语义——老网关缺该字段 ⇒ null，
    // 消费方按「不可用」处理 = 降级兜底方向）。
    neblinkState.relay = (data.relay && typeof data.relay === 'object') ? data.relay : null;

    // ⑨ 消息缓存账号分区（作者 2026-09-12 落盘口径）：登出/凭证失效 ⇒ 清缓存；
    // 分区键 = deviceId|email 复合（任一变化即「另一个账号」，跨账号绝不串数据）。
    if (wasLoggedIn && !neblinkState.loggedIn) { clearMessageCache(); clearDeviceMessageCache(); }
    // 登录态单例闩复位（作者根因批 2026-10-31）：loggedIn 任意**翻转**（登入成功 /
    // 被登出）= 一个失效回合的边界 ⇒ 派 `fm-auth-resolved` 给 `friendsApi.js` 的
    // `notifyAuthRequired` 闩复位 —— 下一段失效仍会有且仅有一次登录卡，登录之后
    // 旧闩不会把后续失效吞掉。
    if (wasLoggedIn !== neblinkState.loggedIn) {
      try { window.dispatchEvent(new CustomEvent('fm-auth-resolved')); } catch (_) { /* 永不反噬状态链 */ }
    }
    setCacheAccount(neblinkState.device
      ? `${neblinkState.device.deviceId || ''}|${neblinkState.device.email || ''}`
      : '');
    // sessperf Phase B：同一分区的本地层落位/切换（幂等；账号未知 ⇒ 本层整体关闭）。
    // 🔴 与 `setCacheAccount` **同拍、同键** ⇒ 不存在两套分区状态（卡 §5.4 风险表
    // 「跨账号串数据 = 最高危」的唯一防线）。异步打开 + 预热，绝不阻塞状态拍。
    void openLocalStore(neblinkState.loggedIn && neblinkState.device
      ? `${neblinkState.device.deviceId || ''}|${neblinkState.device.email || ''}`
      : '');
    // 设备会话统一批 MVP-1/O10：状态拍落地 ⇒ 推送订阅面（联系人面板设备段等）。
    // 唯一推送源 = 本函数；WS `peerListChanged`（initNeblink）已在此汇流。
    notifyStatusSubscribers();
  } catch (e) {
    // neblink not available yet
  }
}

/** Re-fetch status and re-render settings panel. */
export async function refreshNeblink() {
  await fetchNeblinkStatus();
  _rerender?.();
}

// ---- Pairing flow ----

// 旧 `checkPairingRedirect`（旧域 /connect 重定向 → POST /api/neblink/pair）
// 已随门户 MVP E7 批（2026-10-10）整体删除：后端从未有 /api/neblink/pair 路由
// （死路径技术债，方案 §6 偏差 #12 顺手清），main.js 初始化流程亦早已摘除调用。
// 配对码入网卡（E7 引入）已按作者令（2026-10-13「不需要本机配对码」）整体移除：
// 唯一入网路径 = 头像点击的账号登录（PKCE → /api/device/register，服务端
// get_or_create_default_network 即账号即网络——登录即入网，无码、无建网步骤）。

// ---- Settings section HTML ----
// ── 设备在线态徽章：**单一实现**（设备会话统一批 MVP-1/O10）──────────────
// 抽取动因（卡 §6.1「在线/离线」行 + O10）：判据与标记原本**内联在
// neblinkSettingsHTML 的模板字符串里**（旧 :312-318），第二处复用（联系人面板
// 设备段）只能复制 ⇒ 两处必然漂移。现在唯一实现在此，两个消费面都只调它：
//   · 联系人面板设备行（contacts.js `deviceRow`，① 后设备行的宿主）
//   · 设备会话窗窗头（messages.js `renderChatModal` 的 presence 槽）
// 数据源唯一 = `/api/neblink/status`（本文件 fetchNeblinkStatus）。本函数**只做形态**，
// 不取数、不缓存 ⇒ 消费面各自决定何时重渲（O10：面板只依赖 WS `peerListChanged` 推送）。
/** @param {{isLocal?: boolean, online?: boolean, directOnline?: boolean, relayAvailable?: boolean}} d */
export function presenceBadgeHTML(d) {
  if (d && d.isLocal) return ''; // 本机行恒在线，不挂徽章（沿既有口径）
  const isOnline = !!(d && d.online === true);
  const reachHint = !d ? ''
    : d.directOnline ? t('neblink.reachDirect')
    : d.relayAvailable ? t('neblink.reachRelay')
    : t('neblink.reachServerOnly');
  return `<span class="neblink-presence ${isOnline ? 'online' : 'offline'}" title="${escapeHtml(reachHint)}">`
    + `${isOnline ? t('neblink.online') : t('neblink.offline')}</span>`;
}

/** 在线态**推送订阅**（O10）：状态拍落地后逐个通知。
 *  约束：回调必须同步、廉价、自吞异常（本函数已 try/catch，仍要求回调不阻塞取数链）。 */
const statusSubscribers = /** @type {Set<(s:any) => void>} */ (new Set());

/** @param {(s:any) => void} cb @returns {() => void} 注销函数 */
export function onNeblinkStatus(cb) {
  statusSubscribers.add(cb);
  return () => statusSubscribers.delete(cb);
}

function notifyStatusSubscribers() {
  for (const cb of [...statusSubscribers]) {
    try { cb(neblinkState); } catch (e) { console.error('[neblink] status subscriber failed:', e); }
  }
}

// ── 「登录账号」账户卡已整件退役（作者令 2026-11-18）────────────────────────
// 原 `accountCardHTML()` / `neblinkSettingsHTML()`（桌面设置账号卡 + 手机个人主页
// 底部账号卡）随作者 2026-11-18 16:36「设置里的账户这一栏完全移除」+ 16:45
// 「底部的账户栏 功能重复 信息重复 …不要有重复的功能和信息」整体删除：
//   · 其唯一内容 = 只读「登录账号：<名>」行（`neblink.loggedInAs`），与工作台 hero、
//     个人主页读数组（用户名/昵称/邮箱/GitHub/Google）及设备行身份完全重复；
//   · 逐设备登出与身份读数各有权威面（个人主页设备清单 `profileDevices.js` /
//     工作台 hero），本文件不再持有任何账号卡渲染。
// 连带退役的独占面：`#account-card` / `#settings-devices-slot` / `.neblink-logged-in`
// / `.neblink-account-ro` / `.neblink-kicked-*` / `.neblink-logged-out-hint` /
// `.neblink-pairing-status` / `.neblink-error` / `.neblink-account-actions` /
// `#neblink-cleanup-btn` 及其独占 i18n 键（清理见本批交付报告）。
// `openEndSessionHandoff` / `loginFailureText` / `LOCAL_FILE_CODES` 三件**保留**：
// 它们是 activityBar 登录失败面与个人主页设备清单的共享实现，非本卡独占。
// （登录架构批 2026-12-02 勘误：控制台零登录/退出 UI 落地 ⇒ 上述三件连同 PKCE
// 发起/轮询、end-session 链与失败分类器**已整段删除** —— 控制台的登录面只剩
// `fetchNeblinkStatus` 的未登录跳转（C3），登出权威面 = 官网个人主页 / CLI。）

/** Map a raw platform string (e.g. "macos", "windows") to a friendly label +
 *  inline SVG icon for the device row. Falls back to a generic device icon. */
export function platformDisplay(platform) {
  const p = (platform || '').toLowerCase();
  const mac = '<svg viewBox="0 0 24 24" fill="currentColor" width="15" height="15"><path d="M16.36 12.93c.02 2.3 2.02 3.07 2.04 3.08-.02.05-.32 1.1-1.06 2.18-.64.93-1.3 1.86-2.34 1.88-1.02.02-1.35-.6-2.52-.6-1.17 0-1.53.58-2.5.62-1 .04-1.77-1-2.42-1.93-1.32-1.9-2.33-5.39-.97-7.74.67-1.17 1.88-1.91 3.19-1.93.99-.02 1.92.66 2.52.66.6 0 1.74-.82 2.93-.7.5.02 1.9.2 2.8 1.52-.07.05-1.67.98-1.65 2.92M14.6 5.4c.55-.67.92-1.6.82-2.52-.79.03-1.75.53-2.32 1.2-.51.59-.96 1.53-.84 2.44.88.07 1.79-.45 2.34-1.12"/></svg>';
  const win = '<svg viewBox="0 0 24 24" fill="currentColor" width="15" height="15"><path d="M3 5.48 10.4 4.4v7.1H3V5.48m0 13.04V13.4h7.4v7.1L3 18.52M11.4 4.26 21 3v8.5H11.4V4.26m0 15.48V13.4H21V21l-9.6-1.26"/></svg>';
  const linux = '<svg viewBox="0 0 24 24" fill="currentColor" width="15" height="15"><path d="M12.5 2c-1.3 0-2 1.1-2 2.4 0 .4.1.8.2 1.1-.5.5-1 1.4-1.4 2.5-.4 1.2-1 2.2-1.5 2.7-.5.4-1 .9-1.3 1.6-.3.7-.4 1.9.3 2.7-.3.5-.6 1.4-.3 2.3.2.7.7 1.2.8 1.7.1.5 0 .9.3 1.3.4.5 1 .5 1.6.3.4.6 1.1.9 1.9.9.9 0 1.6-.4 2-1 .4.2.9.3 1.4.1.8-.3 1.2-1 1.2-1.8 0-.4-.1-.7-.2-1 .3-.4.6-.9.6-1.6 0-.6-.2-1.1-.5-1.5.2-.4.3-.9.1-1.5-.2-.7-.7-1.2-.8-1.7-.1-.5 0-.9-.3-1.3-.4-.5-1-.5-1.6-.3-.4-.6-1.1-.9-1.9-.9-.5 0-.9.1-1.3.3.1-.3.2-.7.2-1.1 0-1.3-.7-2.4-2-2.4"/></svg>';
  const generic = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" width="15" height="15"><rect x="3" y="4" width="18" height="12" rx="1"/><path d="M8 20h8M12 16v4"/></svg>';
  // 🔴 匹配精度修复（设备会话统一批 MVP-1 发现、就地修单点）：`'darwin'.includes('win')`
  // 为**真** ⇒ macOS 设备被标成「Windows」。旧面只消费 `icon`（字形），文本面从未被
  // 显示 ⇒ 缺陷不可见；MVP-1 的设备窗副行/设备行**要显示 .text** ⇒ 必须按平台词精确判。
  if (p.includes('mac') || p.includes('darwin') || p === 'ios') return { icon: mac, text: 'macOS' };
  if (p.includes('win')) return { icon: win, text: 'Windows' };
  if (p.includes('linux') || p === 'android') return { icon: linux, text: 'Linux' };
  return { icon: generic, text: platform || 'Device' };
}


// ---- Bind events after HTML insert ----
// 原 `bindNeblinkEvents()`（设置账号卡 / 个人主页账号卡的插入后绑定）随「登录账号」
// 账户卡整件退役（2026-11-18 作者令）；PKCE 登录机器与 end-session 链随登录架构批
// （2026-12-02，C1/C2/C7）删除。`_rerender` 保留为可空重绘钩子（当前无登记方，
// 调用点全部安全空转）。

// ---- Init (called once from main.js) ----
export async function initNeblink() {
  await fetchNeblinkStatus();
  // Push-based peer status: when backend broadcasts peerListChanged,
  // immediately re-fetch neblink status instead of waiting for poll.
  onMessage('peerListChanged', () => { fetchNeblinkStatus().then(() => _rerender?.()); });

  // Handle remote update result
  // 🔴 本处理体是设备更新结果帧的**唯一**消费点（hotupdate 批 3 · G7 仅把播报面从
  // `_rerender` 扩到 `notifyDeviceUpdateChange()`，使联系人面板设备行同帧刷新）；
  // 状态机语义 / TTL / 泛化分支一律原样——禁另建第二套结果处理。
  onMessage('remoteUpdateResult', (msg) => {
    // msg.device may not be set on error, but we update all 'updating' devices
    const targetDevice = msg.device;
    // 幂等键**留存**（批 3 · G8/G7 增量，唯一改动点）：结果帧已回显 `clientRequestId`
    // ⇒ 终局条目也把键带上，使 H10「携带 clientRequestId 的重试须复用同键」在
    // **错误档**同样成立（重试窗 = 该条目既有 10s TTL；见 `pendingDeviceUpdateKey`）。
    const keyOf = (dn) => (deviceUpdateState[dn]?.clientRequestId)
      || (typeof msg.clientRequestId === 'string' ? msg.clientRequestId : null);
    if (targetDevice) {
      deviceUpdateState[targetDevice] = msg.success
        ? { status: 'done', clientRequestId: keyOf(targetDevice) }
        : { status: 'error', message: msg.error || 'Failed', clientRequestId: keyOf(targetDevice) };
      // Clear 'done' state after 10 seconds (device should be back online)
      if (msg.success) {
        setTimeout(() => { delete deviceUpdateState[targetDevice]; notifyDeviceUpdateChange(); }, 10000);
      }
    } else {
      // No device specified — update all 'updating' entries
      for (const [dn, st] of Object.entries(deviceUpdateState)) {
        if (st.status === 'updating') {
          deviceUpdateState[dn] = msg.success
            ? { status: 'done', clientRequestId: keyOf(dn) }
            : { status: 'error', message: msg.error || 'Failed', clientRequestId: keyOf(dn) };
          if (msg.success) setTimeout(() => { delete deviceUpdateState[dn]; notifyDeviceUpdateChange(); }, 10000);
        }
      }
    }
    // Clear 'error' state after 10 seconds
    for (const dn of Object.keys(deviceUpdateState)) {
      if (deviceUpdateState[dn].status === 'error') {
        const devName = dn;
        setTimeout(() => { delete deviceUpdateState[devName]; notifyDeviceUpdateChange(); }, 10000);
      }
    }
    notifyDeviceUpdateChange();
  });
}
