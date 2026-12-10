// takeoverModal.js — 控制台单实例（接管独占）客户端腿（2026-10-27 批；
// 四修批 2026-10-29 作者令）：①被顶出态断内容渲染（ws.js 入口闸 + 服务端
// gateFrame 双保险）②毛玻璃模糊背景（overlay .takeover-blur）③极简卡
// （一行标题+一行说明+操作 chip，errorfrozen-dialog-minimal 同口径）④两按钮
// 修真——【重新接管】= 发帧 + 回执 ok 后 reload 全量重同步重新进入（带 loading
// 态/超时/失败提示）；【退出】= 直达官网个人主页（brand.js getProfileUrl）。
//
// 接管/入场同族批（2026-11-01 作者令①②③）：
//   ① 接管必达：【重新接管】改走 HTTP 腿 POST /api/takeover/retake（同源
//      cookie 会话轨）——回执随 HTTP 响应同步必达，不再依赖本页 ws 存活（帧腿
//      的结构性缺口：sendWs 对死连接静默入队、回执可被出站队列溢出拆连吞掉、
//      4s 定时超时与服务器实际状态脱节——「重新接管不一定成功」的根因面）。
//      服务端所有权翻面 + 反向踢与帧腿同核（ConsoleTakeover.retakeBySession）。
//      失败面不再静默通用——错误码分类落卡面错误行 + toast（网络/超时/会话
//      过期/总闸关闭/拒绝各自有明确文案）。
//   ② 卡面同族重做：按钮语换代 g2 药丸族（次级白玻璃药丸 / 主动作墨玻璃药丸），
//      与入场加载卡同材质/版式/按钮语（css/modal.css + index.html DOM）。
//      —— 卡片家族批（2026-11-01 作者 16:05 令）再基准化：面板 = css/cards.css
//      .nfc 实色家族卡 + 官方字标双档（index.html DOM；玻璃面板档退役，
//      [USER-RULING] 申报见 docs/design/20261101_162000_cards-family-design__* §5）。
//      本文件逻辑零改动（DOM id 面不变）。
//   ③ 入场加载卡在 index.html 门脚本（window.__nfEntry 同族面）。
//
// 设计稿：reports/20261027_231456_console-single-instance/DESIGN.md（§6 前端落点；
// §7.3 数据透明口径已被 2026-10-29 作者令四修修订——被顶出态断内容渲染）。
//
// 模块图纪律：本文件是叶子（只 import ws.js/state.js/i18n.js/modal.js/brand.js，
// 无回边）——ws.js 不能反向 import 本模块（成环，flowStepInterceptor 同款教训），
// 故接管帧的路由权在 ws.js GLOBAL_MSG_TYPES 注册（takeover/takeoverResult 两型），
// 消费点在本模块。modal.js 的全局关闭钩子（Escape/遮罩/hideModals）按 DOM 在场
// 判别绕行本模态（强制二选一是互斥权的裁决点，不可被全局钩子误收）。
//
// 旗标（state.js 槽，跨模块读写）：
//   state.consoleSuperseded — 本页已让出控制权；ws.js onmessage 入口闸读点
//                             （被顶出态一律不渲染新内容帧，只放行接管协议帧）。

import state from './state.js';
import { onMessage, sendWs } from './ws.js';
import { t } from './i18n.js';
import { showToast } from './modal.js';
import { getProfileUrl } from './brand.js';
import { deviceClientId } from './deviceIdentity.js';

/** HTTP 腿中止预算：响应本身即裁决（无队列面），10s 只防主机挂死形状。 */
const RETAKE_TIMEOUT_MS = 10000;
/** 接管 HTTP 腿单点（接管必达批）：ConsoleTakeoverRoutes 契约。 */
const RETAKE_ENDPOINT = '/api/takeover/retake';

function boxEl() {
  return document.getElementById('takeover-box');
}

function overlay() {
  return state.dom?.modalOverlay || null;
}

/** 毛玻璃背景：弹窗出现即整页模糊（--cv-* 玻璃族同源材质，modal.css 消费）。 */
function setBlur(on) {
  const ov = overlay();
  if (ov) ov.classList.toggle('takeover-blur', on);
}

function setRetakeLoading(loading) {
  const btn = /** @type {HTMLButtonElement|null} */ (document.getElementById('takeover-retake'));
  if (!btn) return;
  btn.disabled = loading;
  btn.textContent = loading ? t('takeover.retaking') : t('takeover.retake');
}

/**
 * 卡面错误行（接管必达批①「失败要给明确报错不许静默」）：S9 同族样式
 * （modal.css #takeover-error，中性字 + 红左缘）——失败原因常驻卡面，
 * toast 只是补充扩散面。
 */
function setTakeoverError(msg) {
  const el = document.getElementById('takeover-error');
  if (!el) return;
  if (msg) {
    el.textContent = msg;
    el.hidden = false;
  } else {
    el.textContent = '';
    el.hidden = true;
  }
}

/** 被踢面已上屏的那张卡的 `at`（服务端定向收回时按它比对；0 = 非服务端帧驱动）。 */
let takeoverShownAt = 0;

/**
 * 文案选择（座位误判批 2026-12-06，作者令「弹卡文案要能区分两种情形，不许共用一句」）：
 *   reason='other-device' ⇒ **另一台设备**确实接管了（服务端侧可证：两侧 clientId 都在场
 *     且不同）——带上接管时刻，能带端类（手机/电脑）时一并说清「是谁」；
 *   reason='interrupted' ⇒ 服务端**无法**证明另有设备（身份不可证 / 自己上一跳残留）⇒
 *     只说「连接中断期间让出了座位」，绝不指控一台并不存在的设备；
 *   缺席（老引擎帧）⇒ 原句逐字不动（零漂移）。
 */
function takeoverMsgFor(msg) {
  const at = msg && typeof msg.at === 'number' ? msg.at : 0;
  const time = at ? new Date(at).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) : '';
  if (msg && msg.reason === 'other-device') {
    const device = deviceWordFor(msg.otherUa);
    if (device) return t('takeover.msgOther', { device, time: time || '—' });
    return t('takeover.msgOtherPlain', { time: time || '—' });
  }
  if (msg && msg.reason === 'interrupted') return t('takeover.msgInterrupted');
  return t('takeover.msg');
}

/** 服务端 `otherUa`（UA 类读数：iphone/android/…）⇒ 人话端类（判不出 ⇒ 空串，不猜）。 */
function deviceWordFor(uaClass) {
  if (!uaClass || uaClass === '-') return '';
  if (/iphone|ipad|android|mobile/.test(String(uaClass))) return t('takeover.deviceMobile');
  return t('takeover.deviceDesktop');
}

/**
 * 提示回收（座位误判批 2026-12-06）：服务端已证实「座位仍在本键手里」（回前台按同一
 * clientId 续租成功 / 静默归因为后台挂起）⇒ 那张「已被挤掉、要重新接管」的卡当场撤掉。
 * 只收自己那张（`at` 相等），零整页刷新——用户直接继续用。
 */
function hideTakeoverNotice(msg) {
  const box = boxEl();
  if (!box || box.style.display === 'none' || box.style.display === '') return;
  if (recoveryMode) return; // 自愈卡走 consoleRecoveryClear，不在本函数职权内
  if (!takeoverShownAt) return; // 非服务端帧驱动的卡（canvas 夺权等）：不归本帧收回
  if (msg && typeof msg.at === 'number' && msg.at !== takeoverShownAt) return;
  takeoverShownAt = 0;
  state.consoleSuperseded = false;
  hide();
}

/** 被踢面（superseded）：强制二选一。幂等——重连补推/多连接同帧不叠弹。 */
function show(msg) {
  const box = boxEl();
  if (!box) return; // 极旧入口无本盒：静默降级为现行为（无模态、连接照常）
  state.consoleSuperseded = true;
  // 座位自愈批：被顶出卡一旦上屏，就是「不可自动收回」的裁决面（互斥权真被让出），
  // 不能被随后到达的 consoleRecoveryClear 误收——故此处先摘掉自愈态。
  recoveryMode = false;
  // 座位误判批（2026-12-06）：本卡可被服务端**定向收回**（takeoverClear）——那时
  // 服务端已证实座位仍是本键的（后台挂起，不是被挤掉），见 hideTakeoverNotice。
  takeoverShownAt = (msg && typeof msg.at === 'number') ? msg.at : 0;
  setRetakeLoading(false);
  setTakeoverError(null);
  // 既有模态族同拍：一次只亮一个盒（showConfirm/showConflict 同款互斥）。
  for (const id of ['modal-box', 'delete-box', 'conflict-box']) {
    const el = document.getElementById(id);
    if (el) el.style.display = 'none';
  }
  document.getElementById('takeover-title').textContent = t('takeover.title');
  document.getElementById('takeover-msg').textContent = takeoverMsgFor(msg);
  const exitBtn = document.getElementById('takeover-exit');
  const retakeBtn = document.getElementById('takeover-retake');
  exitBtn.textContent = t('takeover.exit');
  retakeBtn.textContent = t('takeover.retake');
  exitBtn.hidden = false;
  retakeBtn.hidden = false;
  // 卡片家族批：面 = .nfc 家族卡（flex 列布局，css/cards.css）——显式 display
  // 须为 flex（旧行为 'block' 会压掉家族列布局，字标/标题归位失效）。
  box.style.display = 'flex';
  if (overlay()) overlay().classList.add('on');
  // 弹窗退场批：接管态隐藏 #modal-overlay 的注入返回钮（强制二选一，无返回
  // 语义；handler 侧 takeoverBlocking 守卫同款判据的双保险）。
  if (overlay()) overlay().classList.add('takeover-live');
  setBlur(true);
}

function hide() {
  const box = boxEl();
  if (box) box.style.display = 'none';
  if (overlay()) overlay().classList.remove('takeover-live');
  setBlur(false);
  // 收起 = ownership 已回。不调 modal.js hideModals（那会连带清其他盒的回调态——
  // 本模态受强制二选一保护，只摘自己的 overlay 面）。
  if (overlay()) overlay().classList.remove('on');
}

/** 失败收口单点：恢复可点 + 卡面错误行 + toast（明确报错，不许静默）。 */
function retakeFailed(msg) {
  setRetakeLoading(false);
  setTakeoverError(msg);
  showToast(msg, 'error');
}

/** HTTP 腿错误分类（ConsoleTakeoverRoutes 契约 + fetch 事故面）→ 明确文案。 */
function retakeErrorText(resp, json) {
  if (resp && (resp.status === 401 || resp.status === 403)) return t('takeover.errAuth');
  const code = json && json.error;
  if (code === 'disabled') return t('takeover.errDisabled');
  if (code) return t('takeover.errRefused');
  return t('takeover.retakeFailed');
}

/**
 * 【重新接管】（接管必达批①，2026-11-01 作者令）：HTTP 腿单飞 + loading 态。
 * POST /api/takeover/retake（同源 cookie 会话轨）——回执随响应同步必达（不依赖
 * 本页 ws 存活）。ok ⇒ owner 已回（服务端已把另一端顶进同款弹窗态/其重连补推
 * 同款）⇒ reload 全量重同步重新进入控制台——内容闸窗期的缺口只经 reload 愈合。
 * 失败 ⇒ 分类文案落卡面错误行 + toast（网络/超时/会话过期/总闸关闭/拒绝各自
 * 有名），恢复可点可再试——不静默。
 */
let canvasClaim = null;
export function showCanvasTakeover(claim, unsynced = false) {
  canvasClaim = claim;
  show();
  const button = document.getElementById('takeover-retake');
  if (button && unsynced) button.textContent = '放弃本地变更并取回控制权';
}
export function hideCanvasTakeover() {
  if (!canvasClaim) return;
  canvasClaim = null;
  state.consoleSuperseded = false;
  hide();
}

export async function takeoverRetake() {
  if (recoveryMode) {
    // 假死座位批：恢复卡的主按钮 = 刷新并升级缓存（不是 retake——旧主活着时
    // retake 会在服务端把作者自己顶成 superseded）。SW 更新 + 等待版启用后重载；
    // 无 SW/隐私模式退化为普通刷新。重载后 takeoverIdentify 带上新缓存页的
    // clientId，服务端按既有裁决接住（死座位直接即位）。
    const btn = /** @type {HTMLButtonElement|null} */ (document.getElementById('takeover-retake'));
    if (btn) {
      btn.disabled = true;
      btn.textContent = t('takeover.recoveryRefreshing');
    }
    await upgradeCacheThenReload();
    return;
  }
  if (canvasClaim) {
    setRetakeLoading(true);
    try {
      if (await canvasClaim()) { hideCanvasTakeover(); return; }
      retakeFailed('取得控制权失败，请刷新后重试。');
    } catch { retakeFailed('取得控制权失败，请重试。'); }
    return;
  }
  const btn = /** @type {HTMLButtonElement|null} */ (document.getElementById('takeover-retake'));
  if (!btn || btn.disabled) return; // 单飞：loading 期间再点忽略
  setRetakeLoading(true);
  setTakeoverError(null);
  // 误报根修批（2026-11-02）：随请求带上浏览器稳定身份 clientId——服务端用它
  // 定实例键（与本页 ws 握手的 `?clientId=` 同一个值），否则「接管 ⇒ reload ⇒
  // 新连接」会被自己认成另一个实例，再弹一次同一张卡。
  let clientId = '';
  try { clientId = deviceClientId() || ''; } catch (_) { clientId = ''; }
  let resp = null;
  let json = null;
  try {
    resp = await fetch(RETAKE_ENDPOINT, {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(clientId ? { clientId } : {}),
      signal: AbortSignal.timeout(RETAKE_TIMEOUT_MS),
    });
    json = await resp.json().catch(() => null);
  } catch (e) {
    // 网络面两类事故各自有名：中止（主机挂死/无响应）与连接失败。
    const timedOut = e && (e.name === 'AbortError' || e.name === 'TimeoutError');
    retakeFailed(t(timedOut ? 'takeover.errTimeout' : 'takeover.errNetwork'));
    return;
  }
  if (resp.ok && json && json.ok) {
    // 所有权已回：reload 重新进入（抢位竞态下回执同样安全——owner 确已回本会话）。
    state.consoleSuperseded = false;
    setRetakeLoading(false);
    hide();
    reloadOnce();
    return;
  }
  retakeFailed(retakeErrorText(resp, json));
}

/**
 * 【退出】（2026-10-29 作者令四修修订，原「退出面/重入门」作废）：直达官网个人
 * 主页（brand 契约 profileUrl，activityBar.js 同源读点）。本页随导航卸载；
 * 被顶出连接的内容帧由服务端 gateFrame 断喂、ws.js 入口闸兜底不渲染。
 */
export function takeoverExit() {
  window.location.href = getProfileUrl();
}

// ── 帧消费（GLOBAL 路由权在 ws.js 注册）────────────────────────────────────
// takeoverResult 保留消费（兼容面）：接管必达批后本前端不再发 takeoverRetake 帧
// （HTTP 腿单点），但旧缓存页/服务端既有拦截面仍可能产出本帧——ok ⇒ reload 语义
// 不变，!ok ⇒ 与 HTTP 腿同一失败收口（不静默）。

onMessage('takeover', (msg) => {
  show(msg);
  // 补推账确认（2026-11-21）：卡已渲染 ⇒ 回 at，服务端据此清掉未确认通知；
  // 离线时 sendWs 入队，重连后随 identify 送达（同 at 幂等）。
  if (msg && typeof msg.at === 'number') sendWs({ type: 'takeoverAck', at: msg.at });
});

// 座位误判批（2026-12-06）：接管卡的**定向收回**（服务端已证实座位没丢）。
onMessage('takeoverClear', hideTakeoverNotice);

onMessage('takeoverResult', (msg) => {
  if (msg && msg.ok) {
    // 所有权已回：reload 重新进入（抢位竞态下迟到回执同样安全——owner 确已回本会话）。
    state.consoleSuperseded = false;
    setRetakeLoading(false);
    hide();
    reloadOnce();
  } else {
    retakeFailed(t('takeover.retakeFailed'));
  }
});

// ── 假死座位批（2026-12-03）：consoleRecovery 消费 ──────────────────────────
// 服务端在「旧主仍活着但加入者身份不可证」时不再静默零帧，改发本帧。前端给出
// 可见出路：①刷新（顺带把 SW/前端缓存升到新版本）②回执消音（同 at 不叠弹，
// 重连补推幂等）。刷新前先向 SW 索一次更新并把等待中的新版本直接启用——旧缓存
// 页因此能自行升级，不依赖用户清缓存。
//
// 座位自愈批（2026-12-05 硬阻断报障「一直进不去，刷新了还是反复显示这张卡」）：
//   ① 本卡**可被服务端收回**（consoleRecoveryClear）——身份到达后证实「座位其实就是
//      我自己的」，或座位已被强制接管时，卡当场撤掉，不再盖在正常内容上。
//   ② 文案只说实话：服务端 `other` 字段为真（确实可证还有另一个端）才说「另一个已打开
//      的窗口」；否则一律说「上一个窗口的座位还没释放，正在收回…」——不指认具体窗口，
//      因为不可证的时候那个「另一个窗口」可能就是自己上一跳，冤枉人。
//   ③ 按钮只做一件事：主按钮 = 刷新（缓存升级是刷新的副作用，不再写成并列指令）。
let recoveryShownAt = 0;
/** 恢复态旗标：本卡是「看不到内容」的自愈卡，不是「被顶出」卡。 */
let recoveryMode = false;

/** 刷新前把本地缓存升级到最新：登记更新 + 启用等待中的新版本（有预算封顶）。 */
async function upgradeCacheThenReload() {
  try {
    const reg = await navigator.serviceWorker?.getRegistration?.();
    if (reg) {
      // updateViaCache:'none' 由 swReg.js 的登记参数保证；这里主动拉一次。
      await Promise.race([reg.update(), new Promise((r) => setTimeout(r, 3000))]).catch(() => {});
      if (reg.waiting) {
        reg.waiting.postMessage({ type: 'SKIP_WAITING' });
        // controllerchange（swReg.js）会接管 reload；这里只等一个短窗。
        await new Promise((r) => setTimeout(r, 1200));
      }
    }
  } catch (_) {
    /* 无 SW / 被禁用（?nfsw=0）/ 隐私模式：直接刷新即可 */
  }
  reloadOnce();
}

/** 座位接管面的一次性刷新（预览空白修复批 2026-12-05「刷新必须可解释」）。
 *
 *  修前实证（作者 2026-12-05 21:51 口径「控制台一直在跳和刷新」，且只在这一台
 *  设备上；<dataRoot>/logs/stand.2026-12-05.2.log 20:38:31 段原文：
 *    console-takeover: instance cTc32uZf joined — no takeover (joining page carries
 *      no client id (legacy cache)) … owner instance 65545dbb untouched
 *    console-takeover: instance 01b14642 took over from instance 65545dbb
 *    20:38:26.554 与 20:38:31.892 两条 console ticket redeemed origin=relay-mint
 *  —— 5.3s 内整页导航两次）：旧缓存页不带 client id 入座 ⇒ 身份只能带内声明 ⇒
 *  两实例互相接管 ⇒ 每接一次刷一次，**刷出来的还是那张旧缓存页**（SW 供的正是它）
 *  ⇒ 座位乒乓 = 「一直在跳」。故同一台设备的接管刷新单飞 10s：窗内再收 supersede
 *  通知不再刷，只留横幅，等本轮的 controllerchange / 版本升级腿接管。 */
const TAKEOVER_RELOAD_KEY = 'stand_takeover_reload_at';
const TAKEOVER_RELOAD_MS = 10000;
let takeoverReloading = false;

function reloadOnce() {
  if (takeoverReloading) return;
  try {
    const at = Number(sessionStorage.getItem(TAKEOVER_RELOAD_KEY)) || 0;
    if (at && Date.now() - at < TAKEOVER_RELOAD_MS) return;   // 刚刷过：不再刷（防座位乒乓）
    sessionStorage.setItem(TAKEOVER_RELOAD_KEY, String(Date.now()));
  } catch (_) { /* 无存储域：放行（与修前一致） */ }
  takeoverReloading = true;
  window.location.reload();
}

/**
 * 文案选择（座位自愈批 ②，作者令「不要再冤枉窗口」）：服务端 `other` 为真才算「确实
 * 检测到另一个活着的窗口」。缺席/为假（老服务端、身份不可证、加入者其实就是 owner）
 * ⇒ 中性表述，不指认具体窗口。
 */
function recoveryMsgFor(msg) {
  const other = !!(msg && msg.other === true);
  return other ? t('takeover.recoveryMsgOther') : t('takeover.recoveryMsg');
}

function showRecovery(msg) {
  if (msg && typeof msg.at === 'number') {
    if (msg.at === recoveryShownAt) return; // 同 at 幂等（重连补推不叠弹）
    recoveryShownAt = msg.at;
  }
  const box = boxEl();
  if (!box) {
    // 极旧入口无本盒：至少给一条可见 toast——绝不允许静默零帧。
    showToast(recoveryMsgFor(msg), 'error');
    return;
  }
  canvasClaim = null;
  setRetakeLoading(false);
  setTakeoverError(null);
  for (const id of ['modal-box', 'delete-box', 'conflict-box']) {
    const el = document.getElementById(id);
    if (el) el.style.display = 'none';
  }
  document.getElementById('takeover-title').textContent = t('takeover.recoveryTitle');
  document.getElementById('takeover-msg').textContent = recoveryMsgFor(msg);
  const exitBtn = document.getElementById('takeover-exit');
  // 同本文件 64/171/187 的既有形态（js-types 闸 TS2339：`disabled` 只在
  // HTMLButtonElement 上，getElementById 的静态类型是 HTMLElement）。
  const retakeBtn = /** @type {HTMLButtonElement} */ (document.getElementById('takeover-retake'));
  exitBtn.textContent = t('takeover.exit');
  retakeBtn.textContent = t('takeover.recoveryRefresh');
  exitBtn.hidden = false;
  retakeBtn.hidden = false;
  retakeBtn.disabled = false;
  recoveryMode = true;
  box.style.display = 'flex';
  if (overlay()) overlay().classList.add('on');
  if (overlay()) overlay().classList.add('takeover-live');
  setBlur(true);
  // 回执消音：服务端据此不再为同一 at 补推（同 takeoverAck 语义，独立型避免误清接管账）。
  if (msg && typeof msg.at === 'number') sendWs({ type: 'consoleRecoveryAck', at: msg.at });
}

/**
 * 提示回收（座位自愈批 ①）：服务端已证实这张卡的处境不成立 ⇒ 撤卡、恢复页面。
 * `at` 相等才收（只收自己那张，不误收随后的新卡）；本卡是本页唯一该自动消失的模态，
 * 撤卡**不**动 state.consoleSuperseded（那是「被顶出」语义，与自愈卡无关）。
 */
function hideRecovery(msg) {
  if (!recoveryMode) return;
  if (msg && typeof msg.at === 'number' && msg.at !== recoveryShownAt) return;
  recoveryMode = false;
  recoveryShownAt = 0;
  canvasClaim = null;
  setRetakeLoading(false);
  setTakeoverError(null);
  hide();
}

onMessage('consoleRecovery', showRecovery);
onMessage('consoleRecoveryClear', hideRecovery);

// ── 按钮接线（ESM deferred：import 时 DOM 已就绪，modal.js initModals 同拍语义）──

const exitBtn = document.getElementById('takeover-exit');
if (exitBtn) exitBtn.onclick = () => takeoverExit();
const retakeBtn = document.getElementById('takeover-retake');
if (retakeBtn) retakeBtn.onclick = () => takeoverRetake();
