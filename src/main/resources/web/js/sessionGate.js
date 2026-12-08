// sessionGate.js — 同源鉴权拒绝（401/403）的统一可见面 + 自愈腿。
//
// 为什么必须有（#520 取证批 2026-10-18：作者 22:38 实报「图片我还是点不动」，
// 前一批 #503 的「429 风暴窗 + 陈旧页」结论已被现役证据推翻）：
//
//   控制台可以经 relay 源（neblink.*）同源服务（冷启动门户回投的既有形态）。
//   该形态下浏览器的**有效凭据**是 relay 侧短期会话 cookie（link-server
//   `neblink_session`，ACCESS_TOKEN_TTL_SECS = 15min，HttpOnly），而控制台前端
//   **从不调用** `/api/auth/refresh`（全 web/ 零调用点，grep 已证）⇒ 15 分钟后
//   每个 same-origin `/api/*`（nf-ticket 铸票、插件面、项目列表…）都被 relay
//   门的 `require_user` 裸 403（**不落隧道帧**，conn-guard tunnelReq 平线可证），
//   而早已建立的 WS 照常工作 ⇒ 用户感知 = 「点了零反应 + 一部分面板永远要登录」，
//   ws.js 的 showTicketEntry（WS 掉线才触发）对「WS 活着 + HTTP 403」这一形
//   完全致盲。
//
// 本模块就是那个盲区的统一收口：首个 401/403 ⇒ **静默重座优先**（稳定性批
// 2026-10-26 ·「403 自愈：真失效才引导重登」——ws.js attemptSilentReseat：
// portal status → console-ticket → consoleUrl 导航重座；relay 门真死走 ingress
// 登录腿；本地直连源两探 404 即 false）⇒ 重座不可用才**可见横幅 + reload**——
//   · relay 源：reload 重新走进 console_shell 的登录腿，长会话（30d refresh
//     cookie / Logto 30d `_session`）在位时**静默重铸** 15min 票，控制台恢复；
//   · 本地源：reload 落到既有已设计的未登录卡（ws.js showTicketEntry 门）。
//   两种落点都是**已设计状态**，好过静默死亡。
//
// 防循环：单页生命周期单飞（`fired`）+ 60s 冷却（sessionStorage，跨 reload
// 存活 ⇒ reload 后若立刻再 403 也不会连环刷）。重座腿自带 30s 防摆闸（remint）
// 与 8s 封顶竞速（重座在途不横幅，封顶后照常横幅——导航与横幅互不吞）。
// 零静态 import：nfTicket 的导入纪律（只碰 branding）不因本模块破坏；ws.js 的
// 动态 import 是**运行期后向边**（ws.js 静态 import 本模块，反向边必须动态——
// check-circular 静态环不收录，nfFileCache 先例），i18n/modal 的依赖环一概不沾。

/** 冷却键（sessionStorage 字面量，同 ws.js `nebflow_ws_remint_at` 先例：
 *  页面会话域、非持久状态，不进 branding 命名空间）。 */
const COOLDOWN_KEY = 'stand_auth_gate_at';
/** 冷却窗：跨 reload 也生效的最小重触发间隔。 */
const COOLDOWN_MS = 60000;
/** 横幅可见到 reload 的留窗（给作者读到文案）。 */
const RELOAD_DELAY_MS = 1500;
/** 静默重座竞速封顶：重座探链在途超过该窗（隧道拥堵/黑洞）不再等，照常落
 *  可见面——横幅迟到好过永不出现；重座若随后导航，两个导航后到者胜，无环。 */
const RESEAT_CAP_MS = 8000;

let fired = false;
/** 测试缝（specs 换掉 reload，断言「自愈腿被拉动」而不真导航）。 */
let reloadImpl = () => window.location.reload();
/** 静默重座腿（默认 = 动态 import ws.js 的 attemptSilentReseat；spec 可换）。
 *  形参 = 触发面读数（透传给 attemptSilentReseat 的触发源标记；默认腿不用它，
 *  但签名必须收下——noteAuthRejected 单点传参，spec 缝同型）。 */
let reseatImpl = async (_source) => {
  try {
    const ws = await import('./ws.js');
    if (typeof ws.attemptSilentReseat === 'function') return await ws.attemptSilentReseat();
  } catch (e) { /* ws.js 不可用（异常环境）：按「重座不可用」落既有可见面 */ }
  return false;
};

// ---- 会话保活腿（session TTL 批 2026-10-21；节奏收紧 2026-10-26 稳定性批）----
//
// 引擎侧会话 = 30d 绝对上限 + 7d 滑动闲置窗（GatewaySessionStore 2592000/604800）；
// 服务端滑动续期长在每个鉴权请求（verifyAndTouch），浏览器 cookie 的 Max-Age 由
// /api/nf-authcheck 的 204 重签（同 sid、全新 Max-Age——NfFileRoutes A15-slide）。
// 本腿补足最后一块：**健康长命标签页**。全 WS 通信的页面在零 reload 期间一个
// HTTP 请求都不发 ⇒ 两处滑动都不发生 ⇒ 7d 闲置窗到期、下一个 HTTP 调用触发
// sessionGate reload 重排。1h 一拍的 authcheck 同时拉动两处滑动（服务端
// verifyAndTouch + 204 Set-Cookie），令「开着就常驻」字面成立（修前 12h 一拍：
// WS-only 长会话的 lastSeen 最长滞后 12h——本批收紧到 1h，48 倍裕量仍充足，
// 后台标签页节流窗（≥1min 级）也远够不着 1h 拍距的下限）。
//
// 武装条件（防误报）：仅在**首次证实已入座**（204 + rail=session）后调用——
// 未入座页面（本地源未登录卡）永不武装，1h 一拍的 403 不会对故意未登录的
// 页面刷「登录已过期」横幅。拍间 403 ⇒ noteAuthRejected（静默重座优先 +
// 单飞+冷却纪律）；网络错/超时 ⇒ 静默跳过（离线抖动不是会话死亡，reload 救不了断网）。

/** 保活拍间隔：1h。远小于 7d 闲置窗（168 拍裕量），大于后台标签页节流窗。 */
export const KEEPALIVE_INTERVAL_MS = 60 * 60 * 1000;

let keepaliveArmed = false;

/** 测试缝：换掉保活的 fetch 与定时器实现 / 复位（仅 specs 使用）。 */
let keepaliveFetchImpl = () =>
  fetch('/api/nf-authcheck', { credentials: 'same-origin', cache: 'no-store', signal: AbortSignal.timeout(3000) });
let keepaliveScheduleImpl = (fn, ms) => setInterval(fn, ms);

export function _keepaliveTestHooks() {
  return {
    setFetch(fn) { keepaliveFetchImpl = fn; },
    setSchedule(fn) { keepaliveScheduleImpl = fn; },
    reset() { keepaliveArmed = false; },
    isArmed() { return keepaliveArmed; },
  };
}

/**
 * 武装会话保活（幂等）：由 ws.js 的入座证实点（authcheck 204 + rail=session）
 * 调用。此后每 1h 拍一次 authcheck：204 ⇒ 服务端滑动窗 + 浏览器 cookie
 * Max-Age 双续；403 ⇒ 走既有 noteAuthRejected 自愈腿；其余（网络错/超时）⇒
 * 静默跳过等下一拍。
 */
export function armSessionKeepalive() {
  if (keepaliveArmed) return;
  keepaliveArmed = true;
  keepaliveScheduleImpl(() => {
    keepaliveFetchImpl()
      .then((resp) => {
        if (resp.status === 403) noteAuthRejected('keepalive');
        // 204（或其他 2xx）= 活着：服务端与浏览器两侧的滑动都已在拍内发生。
      })
      .catch(() => { /* 网络错/超时：静默跳过，非会话死亡 */ });
  }, KEEPALIVE_INTERVAL_MS);
}

/**
 * 汇报一次同源鉴权拒绝。首个调用先走**静默重座腿**（ws.js attemptSilentReseat：
 * 重座成功即导航，横幅与 reload 都不发生——「会话仍有效时无感恢复」）；重座
 * 不可用/被拒/8s 封顶 ⇒ 可见横幅 + 自愈 reload。同页后续调用与冷却窗内的调用
 * 一律无害化（幂等）。
 * @param {string} source 触发面读数（仅进横幅 data 属性，非行为分支）
 * @returns {Promise<boolean>} 判定回执（canvas-relay-recover 批 2026-12-02 最小扩展，
 *   既有调用方全部忽略返回值、行为逐字不变）：true = 静默重座已接管（正在导航，
 *   调用方可就地自愈重试恰一次）；false = 重座不可用/被拒/8s 封顶（可见横幅 +
 *   自愈 reload 已排定）或本次调用被单飞/冷却无害化。单飞在途时后续调用共享
 *   同一枚回执 promise（同一批并发 403 同判）。C4 跳官网个人主页接管时回执
 *   false（非重座，但自愈已接管——调用方落红字，导航随后换页）。
 */
/**
 * 重座导航单飞闸（预览空白修复批 2026-12-05「刷新必须可解释」）——**所有**会整页
 * 导航的重座腿共用这一枚键与这一个窗口。
 *
 * 修前实证（作者 2026-12-05 20:38 手机，<dataRoot>/logs/stand.2026-12-05.2.log）：
 *   20:38:26 console ticket redeemed origin=relay-mint / 20:38:31 … relay-mint
 * —— 5.3s 内整页导航了**两次**。原因不是冷却失效，而是**两条腿各有一套闸**：
 *   · 本模块 `COOLDOWN_KEY`（60s）管 HTTP 403 自愈腿；
 *   · ws.js `remintHostSessionOutcome` 自带的 `ws_remint_at`（30s）管 WS onclose 腿。
 *   HTTP 403 先触发重座导航 ⇒ 新页面 boot 后 WS 握手再吃同一次会话死亡 ⇒ 第二套
 *   闸是空的 ⇒ 又导航一次。作者看到的就是「打开这些文档还会触发控制台刷新」。
 *
 * 现在：任一腿取到名额（60s 窗）后其余腿一律不导航 ⇒ 同一段会话死亡最多一次
 * 整页刷新。取不到名额返回 false（调用方按「已被别的腿接管」处理，不报错）。
 */
export function takeReseatSlot() {
  let last = 0;
  try { last = Number(sessionStorage.getItem(COOLDOWN_KEY)) || 0; } catch (e) { /* 无存储域 */ }
  if (Date.now() - last < COOLDOWN_MS) return false;
  try { sessionStorage.setItem(COOLDOWN_KEY, String(Date.now())); } catch (e) { /* 无存储域 */ }
  return true;
}

export function noteAuthRejected(source) {
  if (fired) return reseatVerdict || Promise.resolve(false);
  fired = true;
  if (typeof window !== 'undefined' && (/** @type {any} */ (window).__CROSS_DEVICE_CACHE__?.privateFileCacheEnabled || /** @type {any} */ (window).__CROSS_DEVICE_CACHE__?.messageCacheEnabled)) {
    void import('./localPrivateCache.js').then((m) => m.notifyAllLocalCacheLogout()).catch(() => {});
  }
  // 冷却中：不横幅不 reload 不重座（防环）。窗口与 ws.js 的 WS 腿共用一闸。
  if (!takeReseatSlot()) return Promise.resolve(false);
  // 静默重座优先（稳定性批 2026-10-26）：true = 正在导航（自愈链接管）；否则
  // （false = 不可用 / 被拒 / 8s 封顶竞速超时）落既有可见面。竞速封顶防「重座
  // 探链黑洞时横幅永不出现」——迟到好过永不；封顶后若重座仍导航成功，后到的
  // 导航胜出（location 导航幂等），无环。
  reseatVerdict = Promise.race([
    Promise.resolve(reseatImpl(source)).catch(() => false),
    new Promise((r) => setTimeout(() => r('cap'), RESEAT_CAP_MS)),
  ]).then(async (verdict) => {
    reseatVerdict = null;
    if (verdict === true) return true; // 导航接管：横幅/reload 都不让路
    // C4（登录架构批 2026-12-02）：重座失败 = 本机会话真死了 —— 作者口径
    // 「检测到未登录一律跳官网个人主页（未登录即 bug）」。动态 import
    // officialSite.exitToOfficialProfile（依赖纪律：本模块零静态 import，运行期
    // 后向边同 ws.js 先例；判据/单飞在 officialSite 单点）：跳官网个人主页成功
    // 即止（横幅与 reload 都不发生）；不允许（隔离实例 / 旧网关形状 / status
    // 不可达 / 已登录）⇒ 落既有横幅 + reload（本地源 reload 落未登录卡，行为不变）。
    // （canvas-relay-recover 批合取：跳转接管 ⇒ 回执 false——非重座、但自愈已接管。）
    try {
      const site = await import('./officialSite.js');
      if (await site.exitToOfficialProfile()) return false;
    } catch (e) { /* 跳转腿不可用：照旧落可见面 */ }
    showBanner(source);
    setTimeout(() => { try { reloadImpl(); } catch (e) { /* 测试缝缺席等 */ } }, RELOAD_DELAY_MS);
    return false;
  });
  return reseatVerdict;
}

/** 在途判定回执（单飞在途时后续调用共享；null = 无在途）。 */
let reseatVerdict = null;

/** 可见过期横幅（内联样式零依赖；一次性，reload 即随页销毁）。
 *  极简批（2026-10-29 作者令「错误态浮层要极简，错误色不大面积铺红」）：
 *  整条红底实色块退役 → 深霜玻璃 chip（staleTabHint 同族材质，
 *  主题无关恒可读）+ 行首一枚 --status-error-icon 红图标（错误色的唯一载体）
 *  + 中性白字。形态 = 一行说明（「正在重新进入」已是自愈动作，无需按钮）。 */
function showBanner(source) {
  if (document.getElementById('stand-session-gate')) return;
  const bar = document.createElement('div');
  bar.id = 'stand-session-gate';
  bar.dataset.sessionGate = '1';
  bar.dataset.source = String(source || '');
  bar.setAttribute('role', 'alert');
  bar.style.cssText =
    'position:fixed;left:50%;transform:translateX(-50%);bottom:24px;z-index:2147483647;' +
    'display:flex;align-items:center;gap:var(--ds-space-2);max-width:92vw;padding:var(--ds-space-block-y) var(--ds-space-4);' +
    'border-radius:var(--ds-radius-xl);background:rgba(28,30,38,0.92);color:#f4f5f7;' +
    "font:var(--ds-fs-body)/1.5 -apple-system,'Segoe UI',sans-serif;" +
    'box-shadow:0 6px 24px rgba(0,0,0,0.28);border:1px solid rgba(255,255,255,0.12);';
  // glass-unify 批 2026-11-05：此处原有一条 blur(8px) —— 底已是 α.92 的近实心
  // 深色 toast，8px 模糊在 8% 的透光里根本不可见，属「挂着毛玻璃却不像毛玻璃」
  // 的第二处 backdrop-filter。按「全站只有一处毛玻璃」摘除（零视觉变化），
  // 不改成 .nf-glass：这是深色提示条，不是玻璃面。
  const glyph = document.createElement('span');
  glyph.setAttribute('aria-hidden', 'true');
  glyph.style.cssText =
    'display:inline-flex;flex-shrink:0;color:var(--status-error-icon,#f26b6b);';
  glyph.innerHTML =
    '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor"' +
    ' stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
    '<circle cx="12" cy="12" r="10"/><line x1="12" y1="8" x2="12" y2="12"/>' +
    '<line x1="12" y1="16" x2="12.01" y2="16"/></svg>';
  const text = document.createElement('span');
  text.textContent = '登录状态已过期，正在重新进入控制台… / Session expired — re-entering the console…';
  bar.append(glyph, text);
  (document.body || document.documentElement).appendChild(bar);
}

/**
 * 用户手势重登腿（报障批 2026-12-06：「手机端查看不了自己的好友和 bot」）。
 *
 * 报障现场：`link.mystand.space` 上 `/api/neblink/status` 与 `/api/friends` 全是
 * ingress 门的 403 `{"error":"Missing token"}`（无 `X-Nf-Reason` ⇒ 请求**没到引擎**，
 * 是 relay 会话面死亡），而两页只印一句灰字（消息页甚至印「登录 stand 账号后使用
 * 消息与联系人」= 把失效说成未登录），**没有任何可点动作** ⇒ 用户只能困在原页。
 *
 * 本腿**不新造登录实现**：先复用既有静默重座链（ws.js `attemptSilentReseat` =
 * portal status → console-ticket → consoleUrl；relay 门真死时它自己走 ingress
 * 登录腿 `/api/auth/login?return_to=`），重座不可用才落本模块既有可见面（reload
 * 重回登录腿/未登录卡，二者都是**已设计状态**）。单飞/冷却纪律由被调方自持。
 *
 * @param {string} source 触发面标记（排障用，透传给静默重座链）
 * @returns {Promise<boolean>} true = 重座已接管导航；false = 走了 reload 兜底
 */
export async function reloginNow(source = 'relogin') {
  try {
    if (await reseatImpl(source)) return true;
  } catch (e) { /* 重座链自身异常 ⇒ 仍要给用户一个出口，落 reload */ }
  reloadImpl();
  return false;
}

/** 测试缝：替换 reload 实现 / 静默重座腿 / 复位单飞与冷却（仅 specs 使用）。 */
export function _sessionGateTestHooks() {
  return {
    setReload(fn) { reloadImpl = fn; },
    setReseat(fn) { reseatImpl = fn; },
    reset() {
      fired = false;
      try { sessionStorage.removeItem(COOLDOWN_KEY); } catch (e) { /* 无存储域 */ }
    },
  };
}
