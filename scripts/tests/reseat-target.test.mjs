#!/usr/bin/env node
/**
 * 整页重座导航目标 · 卡窗守恒（弹窗回跳批 2026-11-05）。
 *
 * ── 事故 ────────────────────────────────────────────────────────────────────
 * 作者报障 2026-11-05 09:23（逐字）「现在怎么老是有弹窗然后重新进控制台？」。
 * 证据截图（09:19:36）：一个独立浏览器窗口停在入口/门户面「Entering your
 * console…」，地址栏已是控制台 URL、加载条未走完 —— 一次**自动**整页导航在途。
 *
 * 控制台侧「整页重进」有三条腿，全部把 mint 回来的 URL 原样丢给 location.href：
 *   · ws.js remintHostSessionAndReload（WS 握手被拒的自愈重座）
 *   · ws.js 环回近路跳（relay 腿 → 127.0.0.1:<port>）
 *   · ws.js LAN 近路跳（relay 腿 → LAN 地址）
 * 三条 URL 都只带 `?ticket=`，**不带卡窗契约** `card-window=1&path=…&title=…`。
 * ⇒ 独立卡窗（popoutCardWindow 的 `popup=yes` 弹窗）一旦遇到握手被拒，就被
 * 重座导航从「一张内容卡」升级成「一整个控制台」：弹窗还在，里面已经换了东西
 * = 作者逐字描述的「弹窗然后重新进控制台」。副产物 = 同一浏览器多出一个控制台
 * 实例（抢 WS ⇒ 接管模态 ⇒ 再 reload），这就是「老是」的节奏。
 *
 * ── 本测钉的契约 ────────────────────────────────────────────────────────────
 *   1. 红（旧规则）：卡窗页重座 ⇒ 目标只有 ticket，`card-window` 丢失 ⇒ 重座后
 *      变成整控制台（第 1 组用例把旧规则逐字复刻并断言其"丢失"）。
 *   2. 绿（新规则）：卡窗页重座 ⇒ 目标保留 ticket **且**带 card-window=1 与
 *      path/title ⇒ 重座后仍是同一张卡窗。
 *   3. 不误伤：主窗（非卡窗）重座 ⇒ 返回的目标与传入逐字相同（relay 腿与本地
 *      直连腿零变化）。
 *   4. 契约不完整（卡窗但无 path）⇒ 仍带 card-window=1（宁可停在卡窗自己的
 *      引导/失败面，绝不悄悄退化成整控制台）。
 *   5. 不可解析的目标 ⇒ 原样返回（诊断逻辑绝不拦重座）。
 *   6. 相对目标按基址解析（共用一个出口，相对形态也必须成立）。
 *
 * 旧域回跳批 2026-12-03 追加（作者 12:53 报障「掉线之后重连 会误入旧域名
 * https://nebflow.space/settings」）：同模块的**控制台域闸** `consoleNavAllowed`
 * —— 重座腿把服务端 mint 回来的 consoleUrl 交给 location.href 之前的判据，钉 7 组：
 *   7. 旧裸域 consoleUrl ⇒ 拒绝（红：不过闸的旧规则会照跳）。
 *   8. 负控：撤掉闸（`() => true`）⇒ 同一断言转红——这是「修复被回退必红」的机械证明。
 *   9. 同源绝对 / 相对目标 ⇒ 放行（现状腿零回归）。
 *  10. 环回目标（127.0.0.1 / localhost / [::1]）⇒ 放行（本机直连面不误伤）。
 *  11. 任意异源（含同品牌的官网域）⇒ 拒绝：判据是「当前控制台」，不是品牌白名单。
 *  12. 空值 / 不可解析 / 无基址 ⇒ 放行（诊断闸绝不反噬重座）。
 *  13. 闸只判导航目标、不改 target 本体（与 resolveReseatTarget 各管一段，可组合）。
 *
 * 纯函数直测：reseatTarget 零依赖零副作用（ws.js 本身带 DOM 副作用，无法在
 * node 里 import）。零网络、零浏览器、零实例。
 *
 * Run: node --test tests/reseat-target.test.mjs
 */
import test from "node:test";
import assert from "node:assert/strict";

import {
  consoleNavAllowed,
  readReseatContext,
  resolveReseatTarget,
} from "../../src/main/resources/web/js/reseatTarget.js";

const CARD_SEARCH = "?card-window=1&path=%2Ftmp%2Fnotes%2Fa.md&title=Notes%20A";
const MAIN_SEARCH = "";
const BASE = "https://link.mystand.space/?card-window=1&path=%2Fa.md&title=A";
const CONSOLE_URL = "https://link.mystand.space/?ticket=T1ck%2Bbet";
const LOCAL_URL = "http://127.0.0.1:6138/?ticket=T1ck%2Bbet";

/** 旧规则逐字复刻：把 mint 回来的 URL 原样交给 location.href。 */
const legacyTarget = (target) => target;

test("红腿 · 旧规则把卡窗导航成整控制台（card-window 丢失）", () => {
  const out = legacyTarget(CONSOLE_URL);
  assert.equal(out, CONSOLE_URL);
  assert.equal(new URL(out).searchParams.get("card-window"), null, "旧规则必然丢卡窗标记");
  assert.equal(new URL(out).searchParams.get("path"), null, "旧规则必然丢内容路径");
});

test("绿腿 · 卡窗重座后仍是卡窗（ticket + 卡窗契约都在）", () => {
  const ctx = readReseatContext(CARD_SEARCH);
  assert.deepEqual(ctx, { cardWindow: true, path: "/tmp/notes/a.md", title: "Notes A" });
  const out = resolveReseatTarget(CONSOLE_URL, ctx, BASE);
  const u = new URL(out);
  assert.equal(u.origin, "https://link.mystand.space");
  assert.equal(u.pathname, "/", "入口路径不变（卡窗白屏修复批：入口必须是 /）");
  assert.equal(u.searchParams.get("ticket"), "T1ck+bet", "票原样保留（本次重座的凭据）");
  assert.equal(u.searchParams.get("card-window"), "1");
  assert.equal(u.searchParams.get("path"), "/tmp/notes/a.md");
  assert.equal(u.searchParams.get("title"), "Notes A");
});

test("不误伤 · 主窗重座目标逐字不变", () => {
  for (const target of [CONSOLE_URL, LOCAL_URL, "https://link.mystand.space/?ticket=x&cwpo=y"]) {
    assert.equal(resolveReseatTarget(target, readReseatContext(MAIN_SEARCH), BASE), target);
  }
  assert.deepEqual(readReseatContext(MAIN_SEARCH), { cardWindow: false, path: "", title: "" });
});

test("近路腿 · 环回/LAN 目标同样守恒（绝对串与票都保持）", () => {
  const ctx = readReseatContext(CARD_SEARCH);
  const out = resolveReseatTarget(LOCAL_URL, ctx, BASE);
  const u = new URL(out);
  assert.equal(u.origin, "http://127.0.0.1:6138", "环回 origin 不被改写");
  assert.equal(u.searchParams.get("ticket"), "T1ck+bet");
  assert.equal(u.searchParams.get("card-window"), "1");
  assert.equal(u.searchParams.get("path"), "/tmp/notes/a.md");
});

test("契约不完整 · 卡窗无 path 时仍不得退化成整控制台", () => {
  const ctx = readReseatContext("?card-window=1");
  assert.equal(ctx.cardWindow, true);
  assert.equal(ctx.path, "");
  const u = new URL(resolveReseatTarget(CONSOLE_URL, ctx, BASE));
  assert.equal(u.searchParams.get("card-window"), "1");
  assert.equal(u.searchParams.get("path"), null, "无 path 就不写 path（不留空值）");
  assert.equal(u.searchParams.get("ticket"), "T1ck+bet");
});

test("不可解析目标 ⇒ 原样返回（诊断逻辑绝不拦重座）", () => {
  const ctx = readReseatContext(CARD_SEARCH);
  assert.equal(resolveReseatTarget("", ctx, BASE), "");
  assert.equal(resolveReseatTarget(null, ctx, BASE), null);
  assert.equal(resolveReseatTarget(undefined, ctx, BASE), undefined);
  assert.equal(resolveReseatTarget("http://", ctx, BASE), "http://");
});

test("相对目标按基址解析", () => {
  const ctx = readReseatContext(CARD_SEARCH);
  const u = new URL(resolveReseatTarget("/?ticket=rel", ctx, BASE));
  assert.equal(u.origin, "https://link.mystand.space");
  assert.equal(u.searchParams.get("ticket"), "rel");
  assert.equal(u.searchParams.get("card-window"), "1");
});

test("输入面健壮 · search 畸形不抛，判为非卡窗（现状腿）", () => {
  assert.deepEqual(readReseatContext(undefined), { cardWindow: false, path: "", title: "" });
  assert.deepEqual(readReseatContext(null), { cardWindow: false, path: "", title: "" });
  assert.equal(readReseatContext("card-window=1&path=%2Fb.md").cardWindow, true);
});

// ── 旧域回跳批 2026-12-03：控制台域闸 ────────────────────────────────────────
/** 已退役的官网裸域 + 账号设置页（事故落地页；今天 DNS/连接都不可达）。 */
const RETIRED_SITE = "https://nebflow.space/settings";
/** 中继服务面下控制台页（consoleUrl 的合法同源形态）。 */
const RELAY_PAGE = "https://link.mystand.space/?ticket=T1ck%2Bbet";
/** 已登录的官网页面（同品牌的另一 origin，同样不是「当前控制台」）。 */
const SITE_PAGE = "https://mystand.space/portal";

test("旧域回跳 · 已退役裸域的 consoleUrl 一律不跟随（事故面）", () => {
  assert.equal(consoleNavAllowed(RETIRED_SITE, RELAY_PAGE), false, "旧域 /settings 必须被拒");
  assert.equal(
    consoleNavAllowed("https://nebflow.space/settings?ticket=T1ck", RELAY_PAGE),
    false,
    "带票的旧域地址同样被拒（票丢在旧域 = 重座白丢一次）",
  );
  assert.equal(
    consoleNavAllowed("https://nebflow.space/", RELAY_PAGE),
    false,
    "旧域裸根也拒：判的是 origin，不是路径",
  );
});

test("负控 · 撤掉闸（修复前规则）同一断言转红", () => {
  // ws.js 修复前的行为逐字复刻：不过闸，服务端给什么就交出去。
  const legacyAllowed = () => true;
  const legacyNavigate = (target) => target;
  assert.equal(legacyAllowed(RETIRED_SITE), true, "旧规则必然放行");
  assert.equal(legacyNavigate(RETIRED_SITE), RETIRED_SITE, "旧规则必然照跳");
  // 下面两条就是「修复」——撤掉 consoleNavAllowed，本测试文件立刻红。
  assert.equal(consoleNavAllowed(RETIRED_SITE, RELAY_PAGE), false);
  assert.notEqual(
    consoleNavAllowed(RETIRED_SITE, RELAY_PAGE),
    legacyAllowed(RETIRED_SITE),
    "新旧规则必须在此处相反，否则本测失去负控意义",
  );
  // 机械证明：同一句断言换回旧规则必然抛（= 撤掉修复即红）。
  assert.throws(
    () => assert.equal(legacyAllowed(RETIRED_SITE), false),
    assert.AssertionError,
    "旧规则下「旧域必须被拒」这条断言必然红",
  );
});

test("不误伤 · 同源绝对与相对目标放行（现状腿零回归）", () => {
  assert.equal(consoleNavAllowed(CONSOLE_URL, RELAY_PAGE), true, "同源 consoleUrl 照跳");
  assert.equal(consoleNavAllowed("/?ticket=T1", RELAY_PAGE), true, "相对目标按当前 origin 解析");
  assert.equal(consoleNavAllowed(RELAY_PAGE, RELAY_PAGE), true, "自身即同源");
  assert.equal(consoleNavAllowed(LOCAL_URL, RELAY_PAGE), true, "环回目标 = 本机直连面，放行");
});

test("不误伤 · 环回三形态放行（中继把票铸到本机时不误拦）", () => {
  for (const target of [
    "http://127.0.0.1:6138/?ticket=T1",
    "http://localhost:6138/?ticket=T1",
    "http://[::1]:6138/?ticket=T1",
  ]) {
    assert.equal(consoleNavAllowed(target, RELAY_PAGE), true, target);
  }
  for (const target of [
    "https://127.0.0.1:6138/?ticket=T1",
    "https://localhost:6138/?ticket=T1",
    "https://[::1]:6138/?ticket=T1",
  ]) {
    assert.equal(consoleNavAllowed(target, RELAY_PAGE), false, `非 http 环回不得误放：${target}`);
  }
});

test("判据是「当前控制台」而非品牌白名单 · 任何异源都拒", () => {
  assert.equal(consoleNavAllowed(SITE_PAGE, RELAY_PAGE), false, "同品牌官网 origin 也拒");
  assert.equal(consoleNavAllowed("https://staging.mystand.space/x", RELAY_PAGE), false);
  assert.equal(consoleNavAllowed("https://example.com/x", RELAY_PAGE), false);
  // 反向同理：页面在官网页上、中继域是异源 ⇒ 拒（安全方向 = 误停不误跳）。
  assert.equal(consoleNavAllowed(RELAY_PAGE, SITE_PAGE), false);
});

test("健壮 · 空值/不可解析/无基址一律放行（闸不反噬重座）", () => {
  assert.equal(consoleNavAllowed("", RELAY_PAGE), true);
  assert.equal(consoleNavAllowed(null, RELAY_PAGE), true);
  assert.equal(consoleNavAllowed(undefined, RELAY_PAGE), true);
  assert.equal(consoleNavAllowed("http://", RELAY_PAGE), true);
  assert.equal(consoleNavAllowed("https://nebflow.space/settings", undefined), true, "无基址无从判 ⇒ 不拦");
  assert.equal(consoleNavAllowed("/?ticket=T1", undefined), true, "相对目标无基址 ⇒ 不拦");
});

test("闸与重座目标解析各管一段，可组合（闸只判不放宽契约）", () => {
  const ctx = readReseatContext(CARD_SEARCH);
  assert.equal(consoleNavAllowed(CONSOLE_URL, RELAY_PAGE), true);
  const out = resolveReseatTarget(CONSOLE_URL, ctx, RELAY_PAGE);
  assert.equal(new URL(out).searchParams.get("card-window"), "1", "过闸后卡窗契约仍成立");
  assert.equal(new URL(out).searchParams.get("ticket"), "T1ck+bet");
  // 被拒的目标根本不进 resolveReseatTarget：闸在前，导航不发生。
  assert.equal(consoleNavAllowed(RETIRED_SITE, RELAY_PAGE), false);
});
