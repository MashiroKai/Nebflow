#!/usr/bin/env node
/**
 * 假死座位批（2026-12-03）前端契约钉：
 *
 *   1. consoleRecovery 帧：GLOBAL 路由权注册 + superseded 闸放行 + 消费/回执面
 *      （服务端「身份不可证 ⇒ 一条自愈提示帧，绝不静默零帧」的前端半边）；
 *   2. 服务端半边：GatePassTypes 放行 consoleRecovery、isRecoveryAckFrame 存在、
 *      incumbentDead 判据与 recoveryFrame 形状在源（Scala 侧契约的单点）；
 *   3. 旧缓存自愈腿：恢复卡主按钮 = 刷新并升级缓存（SW update + SKIP_WAITING +
 *      reload），swReg 登记 updateViaCache:'none' 并主动 update()，sw.js 接
 *      SKIP_WAITING 消息；
 *   4. 新票据退避清零：ws.js 在 ?ticket= 在场时把 reconnectAttempts 归零（flap
 *      判据不没收「人给的意图」）。
 *
 * Run: node --test scripts/tests/console-dead-seat-recovery.test.mjs
 */
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const read = (...p) => readFileSync(join(ROOT, ...p), "utf8");
const wsJs = read("src", "main", "resources", "web", "js", "ws.js");
const takeoverModalJs = read("src", "main", "resources", "web", "js", "takeoverModal.js");
const swJs = read("src", "main", "resources", "web", "sw.js");
const swRegJs = read("src", "main", "resources", "web", "js", "swReg.js");
const takeoverScala = read("src", "main", "scala", "nebflow", "gateway", "ConsoleTakeover.scala");

test("ws.js registers consoleRecovery in GLOBAL_MSG_TYPES and lets it through the superseded gate", () => {
  assert.match(wsJs, /'takeover', 'takeoverResult', 'consoleRecovery'/, "GLOBAL 路由权三型同组注册");
  assert.match(
    wsJs,
    /msg\.type !== 'takeover' && msg\.type !== 'takeoverResult' && msg\.type !== 'consoleRecovery'/,
    "superseded 入口闸必须放行 consoleRecovery（否则被顶出态永远看不到出路）"
  );
});

test("takeoverModal.js consumes consoleRecovery: idempotent card, ack receipt, refresh-and-upgrade button", () => {
  assert.match(takeoverModalJs, /onMessage\('consoleRecovery', showRecovery\)/, "消费点注册");
  assert.match(takeoverModalJs, /type: 'consoleRecoveryAck', at: msg\.at/, "回执消音（同 at 不叠弹 + 服务端留痕）");
  assert.match(takeoverModalJs, /recoveryShownAt/, "同 at 幂等位");
  assert.match(takeoverModalJs, /if \(recoveryMode\) \{/, "恢复态旗标接管主按钮");
  assert.match(takeoverModalJs, /upgradeCacheThenReload\(\)/, "主按钮 = 刷新并升级缓存");
});

test("cache-upgrade path: SKIP_WAITING posted, sw.js honors it, swReg registers with updateViaCache none + update()", () => {
  assert.match(takeoverModalJs, /\{\s*type: 'SKIP_WAITING'\s*\}/, "刷新前向 SW 请求启用等待中的新版本");
  assert.match(swJs, /data\.type === 'SKIP_WAITING'/, "sw.js 消息面接 SKIP_WAITING");
  assert.match(swJs, /self\.skipWaiting\(\)/, "SKIP_WAITING ⇒ 立即启用新版本");
  assert.match(swRegJs, /updateViaCache: 'none'/, "登记绕过浏览器 HTTP 缓存（旧 SW 升级不等 24h）");
  assert.match(swRegJs, /reg\.update\(\)\.catch/, "每次加载主动查一次更新");
});

test("ws.js resets backoff when the entry carries a fresh ?ticket= (new ticket is an explicit intent)", () => {
  const m = /new URLSearchParams\(location\.search\)\.has\('ticket'\)/.exec(wsJs);
  assert.ok(m, "ticket 探测存在");
  const block = wsJs.slice(m.index, m.index + 400);
  assert.match(block, /reconnectAttempts = 0/, "退避清零（flap 判据不没收显式意图）");
  assert.match(block, /connOpenedAt = 0/, "稳定窗起算点同步清零");
});

test("server side: GatePassTypes includes consoleRecovery; recovery frame shape + dead-seat predicate exist", () => {
  // 座位自愈批（2026-12-05）后放行集多一型：`consoleRecoveryClear`（提示回收）——
  // 被顶出/不可证的连接也必须能收到它，否则「撤卡」在半开连接上会被内容闸吞掉。
  assert.match(
    takeoverScala,
    /Set\("takeover", "takeoverResult", "consoleRecovery", RecoveryClearFrameType\)/,
    "内容闸放行 consoleRecovery + consoleRecoveryClear（协议族）"
  );
  assert.match(takeoverScala, /def isRecoveryAckFrame/, "回执帧判别存在");
  assert.match(takeoverScala, /def incumbentDead\(/, "假死座位判据存在");
  assert.match(takeoverScala, /"type" -> "consoleRecovery"\.asJson/, "自愈提示帧形状单点");
  assert.match(takeoverScala, /"hint" -> "refresh-or-upgrade"\.asJson/, "提示带出路（前端文案同源）");
  // 座位自愈的强制接管腿与提示回收腿（缺一即回到「反复显示那张卡」）
  assert.match(takeoverScala, /def seatVacant\(/, "座位残龄判据存在（无条件接管）");
  assert.match(takeoverScala, /seat takeover: stale=/, "接管留痕（作者令：日志行可查）");
  assert.match(takeoverScala, /def clearRecovery\(/, "提示回收腿存在");
  assert.match(takeoverScala, /def recoveryClearFrame\(/, "回收帧构造单点存在");
});

test("seat self-heal batch: the recovery card is retracted on the page and never accuses a window it cannot prove", () => {
  // 前端回收消费点（缺它 = 服务端发了撤卡帧，页面照样被挡住）
  assert.match(takeoverModalJs, /onMessage\('consoleRecoveryClear', hideRecovery\)/, "撤卡消费点注册");
  assert.match(wsJs, /'consoleRecoveryClear'/, "ws.js GLOBAL 路由权（否则该帧被当会话内事件丢弃）");
  // 文案不冤枉窗口：只在服务端 `other` 为真时才说「另一个已打开的窗口」
  assert.match(takeoverModalJs, /function recoveryMsgFor\(/, "文案按服务端判据选择（单一入口）");
  assert.match(takeoverModalJs, /takeover\.recoveryMsgOther/, "可证另有窗口的那句");
  // 按钮只做一件事：不再出现「刷新并升级缓存」这种并列指令
  assert.doesNotMatch(
    read("src", "main", "resources", "web", "js", "locales", "zh-CN.js"),
    /'takeover\.recoveryRefresh': '刷新并升级缓存'/,
    "按钮文案不得把刷新与缓存升级并列成一条指令"
  );
});
