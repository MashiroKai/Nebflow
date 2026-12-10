// settingsIdentity.js — 设置页身份卡 + App 内「个人资料」面（件四 · 2026-11-02 作者令）。
//
// 作者原令（逐字）：「设置里，头像在上，下面是用户名和邮箱。点击用户和邮箱的这个
// 胶囊，直接进入自己的 profile 设置页面；可以修改自己的 user name / nickname，
// 修改和查看自己的 GitHub 和谷歌的快捷登陆绑定。这里和官网对齐。现在的设计是跳转
// 到官网，但是我是要在这里直接修改。」
//
// 本模块交付两件，都在 App 内，零 window.open：
//   ① 设置页顶部身份卡 —— 头像在上（`#settings-avatar-entry`，沿用既有选择器链），
//      下面一行胶囊 `#settings-identity-capsule`（用户名 + 邮箱同胶囊），点胶囊 =
//      开 App 内个人资料面；
//   ② 个人资料面 `#settings-profile-overlay` —— 头像 / 用户名 / 昵称 / 邮箱 /
//      GitHub 绑定 / Google 绑定，全部**只显示真实读数**，无一处假可编辑开关。
//
// ══ 数据纪律（本批实测，禁凭 recon 报告照抄）═══════════════════════════════
// 上游/网关探针（本机 :6138，2026-11-02）：
//   · 自身用户名的**唯一**可用权威读路 = `GET /api/users/search?q=<自己的 email>`
//     → 200 `{found:true,user:{userId,username,display_name,avatar},relation_status:'self'}`
//     （自证靠 `relation_status === 'self'`）。经 friendsApi.searchUser 单点（同一契约
//     单一实现，禁第二份取数）。
//   · `PUT /api/users/me/neblink-id` 与 `GET .../neblink-id/available` → 网关 502
//     （上游 `HTTP 403 {"error":"Invalid or expired token"}`）⇒ **上游该端点已不可用**，
//     不得据此造出「改了必失败」的假输入框。
//   · `PUT /api/neblink/device-info` → 200，但白名单只透传 `userDescription` +
//     `capabilities`（NeblinkRoutes.scala:904-912）⇒ **avatarUrl / githubLogin / email /
//     username 一律写不进去**（实测写 avatarUrl 后 status 读数不变）。
//   · `PUT|POST /api/users/me/avatar`、`/api/users/me`、`/api/users/me/bindings`
//     → 404（网关无此路由）。
//   ⇒ 本批**零可写字段**：身份卡与资料面只渲染真实读数；不可读的（GitHub / Google
//     绑定）显示「未知」+ 一句「账号服务暂未提供该接口」，并在交付报告里列卡点。
//     禁 window.open/跳官网伪装「编辑」，禁假开关，禁本地造值回显。
//
// ══ profile-complete 批（2026-11-18 作者令「个人主页信息很多都没获取全 比如
//    github 绑定信息」）════════════════════════════════════════════════════
// 上一条「GitHub 绑定不可读」的结论**被本批实测推翻一半**，逐条更正：
//   · GitHub 绑定**可读**：`GET /api/neblink/status` 的 `device.githubLogin`
//     一直在返回（`NeblinkRoutes.scala:296`），本机 `device.json` 也一直存着
//     （实测值 = 该账号的 GitHub 用户名）。前端此前**刻意不映射**它（neblink.js
//     旧注：无消费方）⇒ 是「取到了没渲染」，不是「拿不到」。本批映射并渲染。
//   · Google 绑定**仍不可读**，但原因已查清到层：登录 id_token 的 claim 只有
//     sub/email/name/username/preferred_username/picture（无 identities/无 provider）；
//     社交 provider 身份在 OIDC 往返后**不落地**（`AuthRoutes.beginPkceLogin` 注释
//     逐字：「provider identity is gone after the OIDC round-trip」）；
//     upstream 用户档案契约（friend-search-contract / NeblinkModel 用户解码器）
//     只有 username / display_name / avatar；官网账号页的绑定数据本仓不可达。
//     ⇒ 界面显「未知」+ 明确的缺口说明（谁维护、卡在哪层），不留无解释的未知。
//
// 手机个人主页的第二个缺口（同批修）：`mobile/meFace.js` 从不触发自证探针 ⇒
// 用户名恒「未知」。修法 = 导出 `ensureIdentityLive()`，消费面建面时调一次。
//
// ══ 头像点击语义（作者令「点击头像就是直接换头像」）════════════════════════
// 点头像 ≠ 进 profile 面。已登录 ⇒ 触发现役换头像流程的**同一机械形态**
// （隐藏 `<input type="file" accept="image/*">` + `.click()`，与
// `agentProfile.js` 头像预览盒同款）。账号头像写面不存在 ⇒ 选完图后**不假上传**，
// 只给可见提示 `settings.avatarChangeUnavailable`。未登录 ⇒ 跳官网登录（登录架构
// 落地批 A，2026-12-02 作者令：控制台零登录 UI；activityBar 委托链同一击承担，
// 本模块不碰，避免本叶子模块回边成环）。
//
// 模块纪律：叶子模块（只 import neblink / friendsApi / utils / i18n / brand /
// mobile/popSheet，均为既有无回边依赖），不 import activityBar / sidebar / navController。

import { getNeblinkState, avatarViewState, paintAvatarSlot, noteAvatarFailure, onNeblinkStatus } from './neblink.js';
import { nfIconHtml } from './iconButtons.js';
import { searchUser } from './friendsApi.js';
import { escapeHtml, createIconsIn } from './utils.js';
import { t } from './i18n.js';
import { brand, getProfileUrl } from './brand.js';
import { mobileSheetBack, isMobileLayer } from './mobile/popSheet.js';
import { mountCornerFabs } from './mobile/panelHeader.js';

let profileMemoryUnmount = null;
let profileCornerFabs = null;

// ── 自身身份读数（用户名 / userId）─────────────────────────────────────────
// 缓存键 = 当前账号 email（登录态改变或 email 改变才重探）。结论只有两种：
// ok（拿到 relation_status==='self' 的 username）/ unavailable（读不到 ⇒ 界面显
// 「未知」，**不做重试风暴**，也不拿昵称/邮箱冒充用户名）。
/** @typedef {{email: string, status: 'idle'|'loading'|'ok'|'unavailable', username: string, userId: string}} SelfState */
/** @type {SelfState} */
let selfState = { email: '', status: 'idle', username: '', userId: '' };
let probeInFlight = false;

/** 订阅面：身份卡与资料面共用一拍重绘（状态拍 + 自证探针结果都走这里）。 */
const paintCbs = /** @type {Set<() => void>} */ (new Set());
/** 订阅单飞标记（见 subscribeOnce）。 */
let subscribed = false;

function notify() {
  for (const cb of [...paintCbs]) {
    try { cb(); } catch (e) { console.error('[settingsIdentity] paint failed:', e); }
  }
}

/** 当前账号 email（唯一探针键；空 = 不可探）。 */
function accountEmail() {
  const st = getNeblinkState();
  if (!st.loggedIn) return '';
  return String(st.device?.email || '').trim();
}

/**
 * 自证探针（单飞 + 结论缓存）：`GET /api/users/search?q=<email>` 且
 * `relation_status==='self'` ⇒ username 权威读数。失败一律降级为 unavailable，
 * 不抛、不重试、不冒泡（契约失败不得把设置页打崩）。
 * @param {string} email
 * @returns {Promise<{username: string, userId: string} | null>}
 */
async function probeSelf(email) {
  try {
    const r = await searchUser(email);
    if (r && r.found === true && r.relation_status === 'self') {
      return { username: String(r.username || ''), userId: String(r.userId || '') };
    }
    return null;
  } catch {
    return null;
  }
}

/** 需要时发起探针（幂等；同一 email 已有结论则不再探）。 */
function ensureSelfProbe() {
  const email = accountEmail();
  if (!email) {
    if (selfState.status !== 'idle') { selfState = { email: '', status: 'idle', username: '', userId: '' }; notify(); }
    return;
  }
  if (selfState.email === email && selfState.status !== 'idle') return; // ok / unavailable 都是结论
  if (probeInFlight) return;
  probeInFlight = true;
  selfState = { email, status: 'loading', username: '', userId: '' };
  notify();
  probeSelf(email).then((r) => {
    probeInFlight = false;
    selfState = {
      email,
      status: r ? 'ok' : 'unavailable',
      username: r ? r.username : '',
      userId: r ? r.userId : '',
    };
    notify();
  });
}

/** 未读到的值一律显「未知」（禁空白禁占位假值）。 */
function orUnknown(v) {
  const s = String(v == null ? '' : v).trim();
  return s || t('settings.identityUnknown');
}

/**
 * 绑定读数缺口说明的**单点**（桌面资料面 + 手机个人主页共用；禁第二份文案拼接）。
 * 规则：只对**确实读不到**的字段出句 —— 「不许留『未知』而不解释」（作者令
 * 2026-11-18）。未登录态不出句：那种「未知」由页面自身的未登录读数解释。
 * profile-page-cleanup 批（2026-11-21）：Google 绑定行整行撤销（本机无真实数据源），
 * 故缺口句只剩 GitHub 一条。
 * @param {{loggedIn?: boolean, github?: string|null}} id
 * @returns {string} 空串 = GitHub 绑定读到了（或未登录）
 */
export function bindingGapNote(id) {
  if (!id || !id.loggedIn) return '';
  if (id.github) return '';
  return t('profile.githubUnavailable');
}

/**
 * 身份读数**单点**（身份卡 / 资料面 / 手机 me 页共用，禁第二份取数链）。
 * 六个能力位与交付报告的能力矩阵一一对应：
 *   username   自证探针（`relation_status==='self'`）——读不到 = 未知
 *   nickname   status.device.displayName（id_token name claim，只读）
 *   email      status.device.email（id_token email claim，只读）
 *   avatarUrl  status.device.avatarUrl（只读；写面无端点）
 *   github     status.device.githubLogin —— GitHub 绑定账号名（profile-complete
 *              批 2026-11-18 **改为真实取数**：该字段一直在 `/api/neblink/status`
 *              的 device 块里返回、也一直落在本机 `device.json`，只是前端刻意
 *              未映射。来源 = 服务端 `github_username`（enroll 响应，由
 *              `NeblinkEnrollment` 写入本机身份）。空串 ⇒ 该账号没有绑定读数，
 *              界面显「未知」+ 一句缺口说明。
 *   google     Google 绑定三态（作者令 2026-11-21「要显示谷歌真值」）：
 *              · {account}  = 已绑定（account 可空 ⇒ 显「已绑定」）；
 *              · false      = 已确认未绑定；
 *              · null       = 无可读来源 / 旧服务端 / 调用失败 ⇒ 显「未知」。
 *              来源 = status.device.google = {bound, account}，由服务端持 M2M 凭据读 Logto identities。
 * @returns {{loggedIn: boolean, userId: string, username: string, nickname: string,
 *   email: string, avatarUrl: string, github: string|null, google: {account: string}|false|null}}
 */
export function getIdentityReadout() {
  const st = getNeblinkState();
  const github = String(st.device?.githubLogin || '').trim();
  return {
    loggedIn: !!st.loggedIn,
    userId: selfState.status === 'ok' ? selfState.userId : '',
    username: selfState.status === 'ok' ? selfState.username : '',
    nickname: String(st.device?.displayName || '').trim(),
    email: String(st.device?.email || '').trim(),
    avatarUrl: String(st.device?.avatarUrl || '').trim(),
    github: github || null,
    google: googleReading(st.device?.google),
  };
}

/** Google 绑定读数归一（三态，见 getIdentityReadout）。缺失/非法 ⇒ null（未知，不冒充）。 */
function googleReading(raw) {
  if (raw && typeof raw === 'object' && typeof raw.bound === 'boolean') {
    return raw.bound ? { account: String(raw.account || '').trim() } : false;
  }
  return null;
}

/**
 * Google 绑定行显示文本（手机 / 桌面共用单点）。
 * @param {{account: string}|false|null} g  见 getIdentityReadout().google
 */
export function googleBindingText(g) {
  if (g && typeof g === 'object') return g.account || t('settings.identityBound');
  if (g === false) return t('settings.identityNotBound');
  return t('settings.identityUnknown');
}

/**
 * 保证身份读数**活着**（自证探针 + 状态订阅就位）。
 *
 * 为什么必须由消费面显式调用：`username` 的唯一权威读路是自证探针
 * （`GET /api/users/search?q=<email>`，`relation_status==='self'`），而探针原本只在
 * 设置页身份卡与桌面资料面打开时才发起。手机个人主页（`mobile/meFace.js`）直接
 * 读 `getIdentityReadout()` 却从不触发它 —— 于是自证探针从未跑过、`selfState`
 * 停在 `idle`，「用户名」恒显「未知」（作者 2026-11-18 手机端截图实证）。本函数
 * 是那条缺口的**单点入口**：任何消费身份的页面建面时调一次即可（幂等、单飞）。
 * @returns {void}
 */
export function ensureIdentityLive() {
  subscribeOnce();
  ensureSelfProbe();
}

// ── ① 身份卡（已从设置页移除：桌面端改由侧边栏 #activity-avatar 进入，手机端由工作台 hero 进入）──

/** 状态订阅 + 资料面绘制器注册（模块级单飞；**禁**在每次绘制里 add 新闭包，
 *  否则订阅集合会随绘制次数无界增长）。 */
function subscribeOnce() {
  if (subscribed) return;
  subscribed = true;
  onNeblinkStatus(() => notify());
  paintCbs.add(() => paintProfileFace());
}

// ── ② App 内个人资料面（`#settings-profile-overlay`）──────────────────────
//
// 形态 = 既有 `.cfg-modal-overlay` + `.cfg-modal` 覆层（dropbox / friendGroups 同族，
// 零新弹层形态）；手机层由 mobileLayer.css 既有的 A 族铺平规则覆盖（overlay/box
// 两个类名都在该族选择器里）+ `mobileSheetBack` 注入左上「<」返回（桌面不注入）。
// 整个面**零可编辑控件**：没有 input/select/switch，只有读数行 + 一句接口缺失提示。

/** @type {HTMLElement | null} */
let profileOverlay = null;

const PROFILE_FIELDS = [
  // [field id, i18n label key, 取值来源]  value 由 paintProfileFace 单点填充
  ['username', 'settings.profileUsername'],
  ['nickname', 'settings.profileNickname'],
  ['email', 'settings.profileEmail'],
  ['github', 'settings.profileGithub'],
  ['google', 'settings.profileGoogle'],
];

/** 建面（幂等；只建一次，之后走重绘）。 */
function ensureProfileFace() {
  const existing = document.getElementById('settings-profile-overlay');
  if (existing instanceof HTMLElement) { profileOverlay = existing; return existing; }

  const overlay = document.createElement('div');
  overlay.id = 'settings-profile-overlay';
  overlay.className = 'cfg-modal-overlay';
  overlay.hidden = true;
  overlay.innerHTML = `
    <div class="cfg-modal settings-profile-modal ds-layer sp-panel" role="dialog" aria-modal="true"
      aria-label="${escapeHtml(t('settings.profileSelf'))}">
      <div class="cfg-modal-title sp-panel-header sp-modal-head">
        ${isMobileLayer() ? '' : `<button class="settings-profile-close ui-close-btn nf-glass" id="settings-profile-close" type="button"
          title="${escapeHtml(t('settings.profileClose'))}" aria-label="${escapeHtml(t('settings.profileClose'))}">${nfIconHtml('delete', 12)}</button>`}
        <span class="sp-modal-title nf-glass">${escapeHtml(t('settings.profileSelf'))}</span>
      </div>
      <div class="sp-modal-body sp-panel-body">
        <div class="sp-hero sp-identity">
          <span class="sp-avatar-frame">
            <picture>
              <source media="(prefers-color-scheme: dark)" srcset="${brand.logoDarkUrl}">
              <img class="sp-avatar-logo" src="${brand.logoUrl}" alt="">
            </picture>
            <img class="sp-avatar-photo" alt="" hidden>
          </span>
          <span class="sp-hero-name"></span>
          <span class="sp-hero-sub"></span>
        </div>
        <div class="set-card sp-card">
          <div class="set-card-title">${escapeHtml(t('settings.profileAccountSection'))}</div>
          <div class="set-group sp-fields">
            ${PROFILE_FIELDS.map(([id, labelKey]) => `
            <div class="set-row sp-field" data-sp-field="${id}">
              <span class="sp-label">${escapeHtml(t(labelKey))}</span>
              <span class="sp-value"></span>
            </div>`).join('')}
          </div>
        </div>
        <p class="sp-note" role="note">${escapeHtml(t('settings.profileReadonlyNote'))}</p>
        <p class="sp-note sp-note-warn" role="note">${escapeHtml(t('settings.accountServiceUnavailable'))}</p>
        <p class="sp-note sp-note-bind" id="settings-profile-bindnote" role="note" hidden></p>
        <div class="set-card sp-card">
          <div class="set-card-title">${escapeHtml(t('settings.profileMemorySection'))}</div>
          <div class="sp-memory-card" id="settings-profile-memory"></div>
        </div>
      </div>
    </div>`;
  document.body.appendChild(overlay);

  const close = () => closeProfileFace();
  // 「切换账号」键不再存在（登录架构落地批 A，2026-12-02 作者令：A 控制台零登录
  // UI）——App 内不做登出/切换账号，登录/登出/换号一律跳官网账号页（外部入口
  // = neblink.js → officialSite.js 单点）。设备切换入口已移至桌面头像菜单与手机工作台。
  const closeBtn = overlay.querySelector('#settings-profile-close');
  if (closeBtn instanceof HTMLElement) closeBtn.addEventListener('click', close);
  overlay.addEventListener('click', (e) => { if (e.target === overlay) close(); });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !overlay.hidden) close();
  });
  mobileSheetBack(overlay, close);
  if (typeof lucide !== 'undefined') createIconsIn(overlay);
  profileOverlay = overlay;
  return overlay;
}

/** 资料面重绘（读数全部走单点：状态拍 + 自证探针）。 */
function paintProfileFace() {  const overlay = profileOverlay && profileOverlay.isConnected
    ? profileOverlay
    : document.getElementById('settings-profile-overlay');
  if (!(overlay instanceof HTMLElement) || overlay.hidden) return;
  const id = getIdentityReadout();

  // 头像大头像（同池同就绪门）。
  const frame = overlay.querySelector('.sp-avatar-frame');
  const photoEl = overlay.querySelector('.sp-avatar-photo');
  const logoEl = overlay.querySelector('.sp-avatar-logo');
  if (photoEl instanceof HTMLImageElement) {
    const { url: validAvatarUrl, showPhoto } = avatarViewState();
    paintAvatarSlot(photoEl, logoEl instanceof HTMLElement ? logoEl : null, validAvatarUrl, showPhoto, () => {
      noteAvatarFailure(validAvatarUrl);
      photoEl.hidden = true;
      if (logoEl instanceof HTMLElement) logoEl.hidden = avatarViewState().showPhoto;
    });
  }
  if (frame instanceof HTMLElement) frame.dataset.loggedIn = id.loggedIn ? '1' : '0';

  const heroName = overlay.querySelector('.sp-hero-name');
  if (heroName instanceof HTMLElement) {
    heroName.textContent = id.loggedIn
      ? orUnknown(id.nickname || id.username || id.email)
      : t('settings.identityNotSignedIn');
  }
  const heroSub = overlay.querySelector('.sp-hero-sub');
  if (heroSub instanceof HTMLElement) heroSub.textContent = id.loggedIn ? orUnknown(id.email) : '';

  /** @param {string} fieldId @param {string} value @param {boolean} [unavailable] */
  const setField = (fieldId, value, unavailable = false) => {
    const row = overlay.querySelector(`.sp-field[data-sp-field="${fieldId}"]`);
    if (!(row instanceof HTMLElement)) return;
    const v = row.querySelector('.sp-value');
    if (v instanceof HTMLElement) v.textContent = value;
    row.dataset.spState = unavailable ? 'unavailable' : 'read';
  };

  // 取值面（逐字段，全部真实读数）：
  //   username → 自证探针（relation_status==='self'）；读不到 = 未知（不冒充）
  //   nickname → status.device.displayName（id_token name claim，只读）
  //   email    → status.device.email（id_token email claim，只读）
  //   github   → status.device.githubLogin（GitHub 绑定账号名；profile-complete 批
  //              2026-11-18 起改为真实取数，空 ⇒ 未知 + 缺口说明）
  //   google   → getIdentityReadout().google 三态（真值 / 未绑定 / 未知）；无解释小字（作者令 2026-11-21）
  setField('username', id.username || t('settings.identityUnknown'), !id.username);
  setField('nickname', orUnknown(id.nickname));
  setField('email', orUnknown(id.email));
  setField('github', id.github || t('settings.identityUnknown'), !id.github);
  setField('google', googleBindingText(id.google), id.google === null);
  paintBindingGapNote(overlay, id);
}

/** 绑定缺口说明节点刷新（文案单点 = [[bindingGapNote]]；无缺口则整句收起）。 */
function paintBindingGapNote(overlay, id) {
  const note = overlay.querySelector('#settings-profile-bindnote');
  if (!(note instanceof HTMLElement)) return;
  const text = bindingGapNote(id);
  note.textContent = text;
  note.hidden = !text;
}

/** 打开 App 内个人资料面（唯一入口：身份卡胶囊 / activityBar 账号菜单 / 手机 me 页）。 */
export function openProfileFace() {
  const overlay = ensureProfileFace();
  overlay.hidden = false;
  const settingsModal = document.getElementById('settings-modal');
  if (settingsModal instanceof HTMLElement) settingsModal.style.visibility = 'hidden';
  // 3(d) 开面对账（panel-language 批 2026-11-06）：壳只建一次（ensureProfileFace 幂等），
  // 视口跨档（桌面建壳 → 缩进手机层重开）时 X 会残留 ⇒ 每次打开对账一次：
  // 手机层返回键在（mobileSheetBack 注入 .mfs-back）⇒ X 摘除（判定与建壳 ternary 同源
  // = popSheet.isMobileLayer）。同一行守卫+选择器相邻（机检 P2 = check-panel-unify.mjs）。
  if (isMobileLayer()) overlay.querySelector('#settings-profile-close')?.remove();
  paintProfileFace();
  ensureIdentityLive();
  const memHost = overlay.querySelector('#settings-profile-memory');
  const modalBox = overlay.querySelector('.settings-profile-modal');
  if (memHost instanceof HTMLElement && modalBox instanceof HTMLElement) {
    /** @type {{ getMode: () => 'preview'|'source', setMode: (m: 'preview'|'source') => void, toggleMode: () => void, save: () => void } | null} */
    let memApi = null;
    profileCornerFabs?.destroy();
    profileCornerFabs = mountCornerFabs(modalBox, {
      bl: [
        {
          id: 'sp-memory-source-fab',
          icon: 'code',
          label: '切换为源码编辑',
          title: '切换为源码编辑',
          className: 'sp-memory-source-fab',
          pressed: false,
          onClick: () => memApi?.toggleMode(),
        },
      ],
      br: [
        {
          id: 'sp-memory-save-fab',
          icon: 'check',
          label: '保存个人资料与记忆',
          title: '保存',
          className: 'sp-memory-save-fab',
          onClick: () => memApi?.save(),
        },
      ],
    });
    const sourceFabBtn = modalBox.querySelector('#sp-memory-source-fab');
    const saveFabBtn = modalBox.querySelector('#sp-memory-save-fab');
    const syncSourceFab = (nextMode) => {
      if (!(sourceFabBtn instanceof HTMLButtonElement)) return;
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
    void import('./userMemoryEntry.js').then(({ mountSharedPersonalMemory }) => {
      if (overlay.hidden) return;
      profileMemoryUnmount?.();
      profileMemoryUnmount = mountSharedPersonalMemory(memHost, {
        unclipped: true,
        hideToolbar: true,
        hideInlineSave: true,
        onModeChange: syncSourceFab,
        onSaveStateChange: (saving) => {
          if (saveFabBtn instanceof HTMLButtonElement) saveFabBtn.disabled = saving;
        },
        onReady: (api) => { memApi = api; },
      });
    });
  }
  document.dispatchEvent(new CustomEvent('profile-face-change', { detail: { open: true } }));
  return overlay;
}

/** 关闭个人资料面（幂等）。 */
export function closeProfileFace() {
  profileCornerFabs?.destroy();
  profileCornerFabs = null;
  profileMemoryUnmount?.();
  profileMemoryUnmount = null;
  const overlay = document.getElementById('settings-profile-overlay');
  if (overlay instanceof HTMLElement) overlay.hidden = true;
  const settingsModal = document.getElementById('settings-modal');
  if (settingsModal instanceof HTMLElement) settingsModal.style.visibility = '';
  document.dispatchEvent(new CustomEvent('profile-face-change', { detail: { open: false } }));
}
