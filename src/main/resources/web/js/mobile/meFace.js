// mobile/meFace.js — 个人主页（单页；profile-multidevice 批，多设备改版）。
//
// 定位：工作台顶头像点击后的「个人主页」。**本批起是单页** —— 层级子页
// （me-user / me-avatar / me-bind）与「编辑资料」空动作一并退役（作者令：
// 单页资料 / 只读身份 / 设备清单含逐设备退出 / 无空动作、无子页）。
//
// ══ 页面成员（自上而下）══════════════════════════════════════════════════
//   ① 资料卡：**头像**（登录架构落地批 A，2026-12-02 作者令：控制台零登录 UI ——
//      未登录态不再出登录键，登录一律跳官网，App 内零新增）—— 结构
//      `mf-me-card sp-identity` + `mf-me-avatar-frame huge` 逐字保留
//      （`scripts/check-panel-uniform.mjs` 的登记判据，共享居中身份结构）。
//      卡内名/邮箱块已撤，身份读数只留一处。
//   ② 只读身份读数：username / nickname / email / 绑定 —— 全部
//      `settingsIdentity.js getIdentityReadout()` 单点，禁第二份取数。
//      profile-complete 批（2026-11-18 作者令「个人主页信息很多都没获取全」）：
//      · 用户名 —— **修前恒「未知」**：本页从不触发自证探针（探针只在设置页身份卡
//        / 桌面资料面打开时发起），`selfState` 停在 idle ⇒ username 空。本批建面即
//        调 `settingsIdentity.ensureIdentityLive()`（探针 + 状态订阅的单点入口）。
//      · GitHub 绑定 —— 此前写死「未知」；真源一直在
//        `status.device.githubLogin`（服务端 `github_username`，登录时下发、本机
//        `device.json` 持久化），本批映射并渲染真实值。
//      · Google 绑定 —— profile-page-cleanup 返工（2026-11-21）恢复为行：无真源时
//        显「未知」，无解释小字；真值通路 = getIdentityReadout().google（服务端暴露后自动生效）。
//   ③ 头像跳官网：点资料卡大头像 → 新标签页开 `https://mystand.space`
//      （`<a target="_blank" rel="noopener noreferrer">`；作者令 2026-11-18
//      「在个人主页再次点击头像要能跳转官网」）。修前该头像**零行为**（无点击监听、
//      无放大/展开），故不是覆盖既有行为，是给空位挂上新行为。
//   ④ 设备清单：`profileDevices.js` 单点（本机 + 对端；名称/平台/最近活动/状态/
//      本机标记；登录架构落地批 A 起只读 —— 退出/移除设备 = 官网设备页，与桌面
//      资料面同一份标记、同一只读语义）。
//   （原 ⑤「账号卡」= 底部「登录账号」栏，整件退役：作者令 2026-11-18 16:45
//     「底部的账户栏 功能重复 信息重复」——与上方读数组 + 设备行身份完全重复。）
//
// ══ profile-page-cleanup 批（2026-11-21 作者令，逐字两条）══════════════════
// ①「账号卡下方两段解释文字删除」—— 本页两段解释性小字（`.mf-me-hint` 官网编辑
//    指引 / `.mf-me-gapnote` 的 Google 缺口句）**整件撤除**。作者理由：读数行已经
//    说明自己是什么，多说一句只是噪音（同 ui-design-requirements 批「解释性文字太多」
//    的裁定）。判据：本页零 `.mf-me-hint`、零 `.mf-me-gapnote` 的 Google 句。
// ②（原裁定 b 整行撤销，已被作者复审推翻 —— 2026-11-21「谷歌绑定为什么没了？要也显示出来呀」）
//    返工：Google 行**恢复**，与 GitHub 行同款式；无真源时显「未知」，**不带解释小字**。
//    数据链路核实结论（保留为已知限制）= **本机无可用的真实绑定状态数据源**：
//    · 本机 REST 面 `/api/neblink/status` 的 `device` 块只有 id/name/platform/
//      capabilities/userDescription/avatarUrl/githubLogin/email/displayName
//      （`gateway/NeblinkRoutes.scala:290-300`）—— 无 Google 位，且 enroll 响应
//      （`NeblinkEnrollment.scala:169-174`）只取 deviceToken/networkId/avatarUrl/
//      githubUsername：GitHub 有上游字段，Google 没有对应字段。
//    · 登录凭据里的 id_token claim 实测只有
//      aud/created_at/email/email_verified/exp/iat/iss/name/picture/
//      preferred_username/sub/updated_at/username —— **无 identities/provider**
//      （申请 scope = `openid email profile`，`LogtoAuthCode.authorizeUrl`）。
//    · 官网账号页的绑定数据在 Logto 租户的 user `identities` 上（Management API
//      可读，本仓零 Management 客户端、且那需要 M2M 凭据 —— 面板不该持它）。
//    ⇒ 数据缺口是**已知限制**：行显「未知」直到服务端在 status 的 device 块暴露社交
//      绑定（账号服务侧，见 openspec proposal）；届时 getIdentityReadout().google 改读真值，
//      本页零改动即显真值。
//    GitHub 缺口说明仍保留（`.mf-me-gapnote` 只在**确实读不到** GitHub 时出句）——
//    作者令 2026-11-18「不许留『未知』而不解释」对仍存在的字段继续有效。
//
// ══ 为什么子页退役（不是「少了一个入口」，是那条入口本身就是假面）════════
// 修前 me-user / me-avatar / me-bind 三页只读同一个读数、各带一句「接口暂无」；
// 「编辑资料」键点了也只开一个同样只读的面。三个层级页 + 一个空动作 = 四条通往
// 同一张纸的路。本批收成单页：读数一次说完，编辑指引直说官网。
//
// 数据纪律：全部字段 = `settingsIdentity.js getIdentityReadout()` + `profileDevices.js`；
// 头像绘制与设置页/Activity Bar 同池（avatarViewState 双态 + paintAvatarSlot 就绪门）。
//
// 模块纪律：叶子模块（只 import neblink / brand / utils / settingsIdentity /
// profileDevices / i18n / dom）。不 import navController / activityBar。

import { avatarViewState, paintAvatarSlot, noteAvatarFailure, onNeblinkStatus, fetchNeblinkStatus } from '../neblink.js';
import { brand, getHomeUrl } from '../brand.js';
import { createIconsIn } from '../utils.js';
import { getIdentityReadout, ensureIdentityLive, bindingGapNote, googleBindingText } from '../settingsIdentity.js';
import { buildDeviceList, paintDeviceList, ensureDeviceListLive, deviceIdKey } from '../profileDevices.js';
import { mountSharedPersonalMemory } from '../userMemoryEntry.js';
import { mountCornerFabs } from './panelHeader.js';
import { t } from '../i18n.js';

/** 同步文案（建面时语言已定；单页四组标签共用）。 */
function ttSync(zh, en) {
  let lang = '';
  try { lang = localStorage.getItem('nebflow_locale') || ''; } catch { /* private mode */ }
  if (!lang) lang = document.documentElement.lang || navigator.language || '';
  return /^zh/i.test(lang) ? zh : en;
}

/** 状态拍 → 页面重绘（登录/登出/头像变更/设备增减；页不在 DOM 时零成本跳过）。 */
const paintCbs = new Set();
let unsubscribeStatus = null;

/** @param {HTMLElement} body */
function el(body, cls, tag = 'div') {
  const d = document.createElement(tag);
  d.className = cls;
  body.appendChild(d);
  return d;
}

/** 读数缺失的统一降级文案（禁空白、禁占位假值）。 */
function unknownText() {
  return t('settings.identityUnknown');
}

/** 字段行（label + 只读 value；本页信息排布单元）。 */
function fieldRow(body, label, valueText) {
  const row = el(body, 'mf-me-field');
  const l = document.createElement('span');
  l.className = 'mf-me-field-label';
  l.textContent = label;
  const v = document.createElement('span');
  v.className = 'mf-me-field-value';
  v.textContent = valueText;
  row.append(l, v);
  return v;
}

/** 头像双态绘制（logo 占槽 → 照片字节就绪翻面；与设置页同池同纪律）。 */
function paintAvatarFrame(frame) {
  if (!(frame instanceof HTMLElement)) return;
  const { url: validAvatarUrl, showPhoto } = avatarViewState();
  const photoEl = frame.querySelector('.mf-me-avatar-photo');
  const logoEl = frame.querySelector('.mf-me-avatar-logo');
  if (photoEl instanceof HTMLImageElement) {
    paintAvatarSlot(photoEl, logoEl instanceof HTMLImageElement ? logoEl : null,
      validAvatarUrl, showPhoto, () => {
        noteAvatarFailure(validAvatarUrl);
        const view = avatarViewState();
        photoEl.hidden = true;
        if (logoEl instanceof HTMLImageElement) logoEl.hidden = view.showPhoto;
      });
  }
}

/** 资料卡 + 只读身份 + 官网指引 + 设备清单（单页全部内容；底部账号卡已随 #4 退役）。 */
function buildMeHome(body, teardowns = [], nav = null) {
  const id = getIdentityReadout();
  // ① 资料卡：**只有头像**（未登录态给登录键，与顶栏批登录面同源）。
  //    大头像 = 官网出口（profile-complete 批，作者令「再次点击头像跳转官网」）：
  //    `<a>` 直落官网首页、新标签页打开（`rel="noopener noreferrer"`）。几何与
  //    绘制全走既有 `.mf-me-avatar-frame` 规则（标签从 div 换 a，类名与结构逐字不变）。
  //    卡内的名/邮箱块（`.mf-me-names`）已撤：身份**读数**的唯一渲染点 = ② 的读数行
  //    （disclosure-dedup-spec.md §3.2 表 2 · U2「同一信息组只允许 1 个渲染点」；
  //    名与邮箱原本卡里报一次、读数行再报一次 = 同页两处渲染 ⇒ 重复）。
  const card = el(body, 'mf-me-card sp-identity');
  const frame = /** @type {HTMLAnchorElement} */ (el(card, 'mf-me-avatar-frame huge', 'a'));
  frame.href = getHomeUrl();
  frame.target = '_blank';
  frame.rel = 'noopener noreferrer';
  frame.setAttribute('aria-label', ttSync('打开官网', 'Open website'));
  frame.innerHTML = `
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="${brand.logoDarkUrl}">
      <img class="mf-me-avatar-logo" src="${brand.logoUrl}" alt="">
    </picture>
    <img class="mf-me-avatar-photo" alt="" hidden>`;
  paintAvatarFrame(frame);

  // ② 只读身份读数（全部真实读数；读不到 = 「未知」，禁冒充）。
  el(body, 'mf-hub-label mf-me-grouplabel').textContent = ttSync('账号', 'Account');
  const fields = el(body, 'mf-hub-rows mf-me-fields');
  const vName = fieldRow(fields, ttSync('用户名', 'Username'), id.username || unknownText());
  const vNick = fieldRow(fields, ttSync('昵称', 'Nickname'), id.nickname || unknownText());
  const vEmail = fieldRow(fields, ttSync('邮箱', 'Email'), id.email || unknownText());
  const vGh = fieldRow(fields, ttSync('GitHub 绑定', 'GitHub binding'), id.github || unknownText());
  const vGg = fieldRow(fields, ttSync('Google 绑定', 'Google binding'), unknownText());
  // ③ 绑定缺口说明（单点 = settingsIdentity.bindingGapNote）：只对**确实读不到**的
  //    GitHub 出句；读到时整句收起（hidden）。Google 行无解释小字（作者令 2026-11-21）。
  const gapNote = el(body, 'mf-me-gapnote');
  gapNote.hidden = true;

  // ④ 设备清单（与桌面资料面同一份只读标记；标记由
  //    profileDevices.buildDeviceList({ onSwitch: () => nav?.goHome?.() }) 单点产出，本面只做挂载 —— 零第二套 HTML 串）。
  el(body, 'mf-hub-label mf-me-grouplabel').textContent = t('profile.deviceSection');
  const devHost = el(body, 'mf-hub-rows mf-me-fields');
  devHost.replaceChildren(buildDeviceList({ onSwitch: () => nav?.goHome?.() }));
  ensureDeviceListLive(devHost);
  paintDeviceList(devHost);

  el(body, 'mf-hub-label mf-me-grouplabel').textContent = ttSync('个人资料与记忆', 'Profile & Memory');
  const memHost = el(body, 'mf-hub-rows mf-me-fields');
  /** @type {{ getMode: () => 'preview'|'source', setMode: (m: 'preview'|'source') => void, toggleMode: () => void, save: () => void } | null} */
  let memApi = null;
  /** @type {HTMLButtonElement | null} */
  let sourceFabBtn = null;
  /** @type {HTMLButtonElement | null} */
  let saveFabBtn = null;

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

  const unmountMem = mountSharedPersonalMemory(memHost, {
    unclipped: true,
    hideToolbar: true,
    hideInlineSave: true,
    onModeChange: syncSourceFab,
    onSaveStateChange: (saving) => {
      if (saveFabBtn) saveFabBtn.disabled = saving;
    },
    onReady: (api) => { memApi = api; },
  });

  const pageSection = body.closest('.mobile-page') || body.parentElement;
  let cornerFabs = null;
  if (pageSection instanceof HTMLElement) {
    cornerFabs = mountCornerFabs(pageSection, {
      bl: [
        {
          id: 'me-memory-source-fab',
          icon: 'code',
          label: '切换为源码编辑',
          title: '切换为源码编辑',
          className: 'me-memory-source-fab',
          pressed: false,
          onClick: () => memApi?.toggleMode(),
        },
      ],
      br: [
        {
          id: 'me-memory-save-fab',
          icon: 'check',
          label: '保存个人资料与记忆',
          title: '保存',
          className: 'me-memory-save-fab',
          onClick: () => memApi?.save(),
        },
      ],
    });
    sourceFabBtn = pageSection.querySelector('#me-memory-source-fab');
    saveFabBtn = pageSection.querySelector('#me-memory-save-fab');
    const syncMemFabs = () => {
      const rect = memHost.getBoundingClientRect();
      const visible = rect.height > 0 && rect.top <= window.innerHeight - 160;
      pageSection.dataset.memFabs = visible ? '1' : '0';
    };
    syncMemFabs();
    body.addEventListener('scroll', syncMemFabs, { passive: true });
    window.addEventListener('resize', syncMemFabs, { passive: true });
    teardowns.push(() => {
      body.removeEventListener('scroll', syncMemFabs);
      window.removeEventListener('resize', syncMemFabs);
    });
  }
  teardowns.push(() => {
    cornerFabs?.destroy();
    cornerFabs = null;
    unmountMem();
  });

  // ⑤ 底部「登录账号」账户卡**整件退役**（作者令 2026-11-18 16:45「底部的账户栏
  //    功能重复 信息重复 …不要有重复的功能和信息」）：它与上方「账号」读数组
  //    （用户名/昵称/邮箱/GitHub/Google）**完全重复**，也与设备行身份信息重复。
  //    本页身份/头像的权威展示 = 资料卡 + 只读读数组；逐设备登出 = 设备清单
  //    （`profileDevices.js`）——账户卡移除后本页零新增、零残留。

  const paintIdentity = () => {
    const s = getIdentityReadout();
    vName.textContent = s.username || unknownText();
    vNick.textContent = s.nickname || unknownText();
    vEmail.textContent = s.email || unknownText();
    vGh.textContent = s.github || unknownText();
    vGg.textContent = googleBindingText(s.google);
    const gap = bindingGapNote(s);
    gapNote.textContent = gap;
    gapNote.hidden = !gap;
    paintAvatarFrame(frame);
    // 身份读数保活（探针 + 状态订阅；幂等单飞）—— 见文件头②：本页不调它 = 用户名恒「未知」。
    ensureIdentityLive();
  };
  paintCbs.add(paintIdentity);
  paintCbs.add(() => {
    // 设备集合变了才重建行（重建会吃掉正在进行的退出动作的禁用态）。
    const wanted = deviceIdKey();
    if (devHost.dataset.pdIds !== wanted) {
      devHost.replaceChildren(buildDeviceList({ onSwitch: () => nav?.goHome?.() }));
      devHost.dataset.pdIds = wanted;
    }
    paintDeviceList(devHost);
  });
}

const BUILDERS = {
  me: buildMeHome,
};

/**
 * 构建个人主页页面体（navController buildSection 分派；幂等——只建一次，
 * 重绘走状态订阅）。返回拆除函数（nav 层注销时调用）。
 * @param {string} pageId 'me'
 * @param {HTMLElement} body 页面体容器
 * @param {{ push: (pageId: string) => void }} nav 导航回调（本批已无子页；参数保留
 *   以维持 navController 的单点调用签名，**不**新增层级入口）
 * @returns {() => void} teardown
 */
export function buildMeFace(pageId, body, nav) {
  const build = BUILDERS[pageId];
  if (!build) return () => {};
  const existingCbs = new Set(paintCbs);
  /** @type {Array<() => void>} */
  const teardowns = [];
  build(body, teardowns, nav);
  const ownCbs = [...paintCbs].filter(cb => !existingCbs.has(cb));
  for (const cb of ownCbs) cb();
  if (pageId === 'me') { ensureIdentityLive(); void fetchNeblinkStatus(); }
  if (typeof lucide !== 'undefined') createIconsIn(body);
  // 状态订阅（模块级单飞）：一拍重绘本页在场元素。
  if (!unsubscribeStatus) {
    unsubscribeStatus = onNeblinkStatus(() => { for (const cb of [...paintCbs]) { try { cb(); } catch { /* One face must not block the others. */ } } });
  }
  return () => {
    for (const fn of teardowns) { try { fn(); } catch { /* ignore */ } }
    for (const cb of ownCbs) paintCbs.delete(cb);
    if (!paintCbs.size) { unsubscribeStatus?.(); unsubscribeStatus = null; }
  };
}
