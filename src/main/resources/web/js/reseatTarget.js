// reseatTarget.js — 整页重座（silent reseat）导航目标解析（弹窗回跳批 2026-11-05）
//
// 作者报障（2026-11-05 09:23 逐字）「现在怎么老是有弹窗然后重新进控制台？」，
// 证据截图 = 一个独立浏览器窗口停在入口面「Entering your console…」且地址栏已是
// 控制台 URL、加载条未走完（= 一次**自动**整页导航在途）。
//
// 根因（本文件负责的那一段）：控制台里有三条「整页重进」腿，全部把
// **consoleUrl / 本机票 URL 原样**丢给 location.href ——
//   · ws.js remintHostSessionAndReload（WS 握手被拒的自愈重座）
//   · ws.js 环回近路跳（relay 腿 → 127.0.0.1）
//   · ws.js LAN 近路跳（relay 腿 → LAN 地址）
// 而这三条 URL 都不带卡窗契约（`card-window=1&path=…&title=…`）⇒ 独立卡窗
// （popoutCardWindow 开出来的那个 `popup=yes` 弹窗）一旦遇到握手被拒，就被重座
// 导航**升级成一整个控制台**：弹窗还在，但里面已经是完整控制台 = 作者看到并
// 报障的「弹窗然后重新进控制台」。副产物：同一浏览器由此多出一个控制台实例
// （两者抢 WS → 接管模态 → 再 reload），即「老是」的节奏。
//
// 判据与修法：重座是「把会话换新、页面重进一次」，**不是**「换个页面」——
// 所以卡窗模式在重座全程必须守恒。非卡窗页面逐字不变（零回归面）。
//
// 模块纪律：叶子（零 import，不依赖 ws/canvas），纯逻辑核 + 极薄读取面，
// 供 scripts/tests/reseat-target.test.mjs 直接跑。

/** 卡窗契约参数名（与 canvas.js popoutCardWindow / index.html 门脚本同源拼法）。 */
const CARD_FLAG = 'card-window';
const CARD_PATH = 'path';
const CARD_TITLE = 'title';

/**
 * 读当前页的重座上下文（纯函数：只吃入参，不碰 DOM/URL）。
 * @param {string} search 当前页的 location.search（含 '?'）
 * @returns {{cardWindow: boolean, path: string, title: string, device: string}}
 */
export function readReseatContext(search) {
  const ctx = { cardWindow: false, path: '', title: '', device: '' };
  let q;
  try {
    q = new URLSearchParams(typeof search === 'string' ? search : '');
  } catch (_) {
    return ctx;                    // 不可解析 ⇒ 非卡窗（现状腿）
  }
  ctx.cardWindow = q.get(CARD_FLAG) === '1';
  ctx.path = q.get(CARD_PATH) || '';
  ctx.title = q.get(CARD_TITLE) || '';
  ctx.device = (q.get('device') || q.get('deviceId') || q.get('d') || '').trim();
  return ctx;
}

/**
 * 解析重座导航目标：卡窗模式在重座全程守恒。
 *
 * 规则（每条都可由 scripts/tests/reseat-target.test.mjs 机械判定）：
 *   ① 非卡窗 / 无上下文 ⇒ **原样返回 target**（relay 腿与本地直连腿逐字不变）；
 *   ② 卡窗 ⇒ target 上补回 `card-window=1`，并补回 `path` / `title`（有才补）；
 *      target 已带的 `ticket` 等参数一律不动（票是这次重座的凭据）；
 *   ③ 卡窗但 path 缺失（契约不完整）⇒ 仍只补 `card-window=1`：宁可停在卡窗
 *      自己的引导/失败面上，也绝不悄悄退化成整控制台；
 *   ④ target 不可解析成 URL ⇒ 原样返回（调用方拿到的仍是现状值）。
 *
 * @param {string} target consoleUrl / 本机票 URL
 * @param {{cardWindow: boolean, path: string, title: string}} ctx 见 readReseatContext
 * @param {string} base 解析相对 target 用的基址（调用方传 location.href）
 * @returns {string} 要导航到的绝对 URL（或原样 target）
 */
export function resolveReseatTarget(target, ctx, base) {
  if (typeof target !== 'string' || target === '') return target;
  const hasCard = !!(ctx && ctx.cardWindow);
  const dev = ctx && typeof ctx.device === 'string' ? ctx.device.trim() : '';
  if (!hasCard && !dev) return target;                 // ① 现状逐字
  let u;
  try {
    u = new URL(target, base || undefined);
  } catch (_) {
    return target;                                     // ④ 不可解析：现状
  }
  if (hasCard) {
    u.searchParams.set(CARD_FLAG, '1');                // ②③ 卡窗守恒
    if (typeof ctx.path === 'string' && ctx.path !== '') u.searchParams.set(CARD_PATH, ctx.path);
    if (typeof ctx.title === 'string' && ctx.title !== '') u.searchParams.set(CARD_TITLE, ctx.title);
  }
  if (dev && !u.searchParams.has('device') && !u.searchParams.has('deviceId') && !u.searchParams.has('d')) {
    u.searchParams.set('device', dev);
  }
  return u.toString();
}

// ── 控制台域闸（旧域回跳批 2026-12-03）──────────────────────────────────────
//
// 作者报障 2026-12-03 12:53（逐字）「就是我们客户端掉线之后重连 会误入旧域名
// https://nebflow.space/settings」。根因在**中继（独立仓 Rust）**：brand 面把产品
// 站点写成已退役的裸域，`/exit` 等出口用 302 把浏览器送去 `<旧裸域>/settings`。
// 本仓改不到那一层 ⇒ 中继修 `PRODUCT_SITE` 仍是权威修复；本模块只管客户端自己
// **交出去**的那一腿（纵深防御，同一类回归的负控）。
//
// 为什么客户端有可管的一腿：ws.js 静默重座腿会把 mint 回来的 `consoleUrl` 原样丢给
// location.href（本文件上诉三条重进腿中的第一条）。该腿只在**中继服务面**的页面上
// 可达（`/api/portal/*` 由中继应答），所以 `consoleUrl` 的契约就是「同一个控制台
// origin」——它不是一个可以随便指向官网的地址。旧域 URL 一旦从这里进队，浏览器就
// 忠实跟过去（本次事故之外还有 `?ticket=` 丢在旧域的同类面）。
//
// 判据（安全方向 = 只误停、绝不误跳，与近路批 ws.js 的闸同纪律）：
//   · 允许：与当前页同 origin（相对目标 / 同源绝对 URL）；
//   · 允许：http 环回地址（127.0.0.1 / localhost / [::1]）——本机直连面是控制台的
//     另一合法形态，中继把 consoleUrl 铸成本机地址时不得误拦；scheme 必须是 http，
//     不接受凭 hostname 为环回但 scheme 异常的 URL；
//   · 拒绝：其余一切绝对异源 URL（典型 = 已退役的官网裸域；同理拦下任何「跳往非
//     当前控制台域名」的服务端地址）；
//   · 放行：空值 / 不可解析 / 无基址 —— 诊断闸绝不反噬重座本身。
//
// 边界（写死，别指望它做更多）：浏览器**导航内部**的 302 链（中继 `/` →
// `/api/auth/login?return_to=/exit` → `/exit` → 旧域）客户端拦不住，只有中继侧修
// 才能根治；本闸只保证「客户端交出去的地址不会把用户带离当前控制台」。
const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '[::1]', '::1']);

/**
 * 整页导航目标是否允许（控制台域闸）。
 * @param {string} target 待导航目标（consoleUrl 或本机票 URL）
 * @param {string} base 当前页 location.href（判据基址）
 * @returns {boolean} true = 可以交给 location.href
 */
export function consoleNavAllowed(target, base) {
  if (typeof target !== 'string' || target === '') return true;   // 无可判对象：放行
  let dest;
  let here;
  try {
    dest = new URL(target, base || undefined);
    here = base ? new URL(base) : dest;   // 无基址 ⇒ 只有相对/同源可言，等价放行
  } catch (_) {
    return true;                                        // 不可解析：放行（绝不拦重座）
  }
  if (dest.origin === here.origin) return true;
  // ↓ 负控反转点（evidence 脚本按本行注释原文定位，把下一行整体换成 `return true;`
  //   ⇒ 复刻修复前「服务端给什么就跳什么」的行为，绿灯用例应转红）
  return dest.protocol === 'http:' && LOOPBACK_HOSTS.has(dest.hostname);
}
