#!/usr/bin/env node
/**
 * 控制台单实例跨端互斥静态+契约测试（#3274）。
 *
 * 覆盖：
 *   1. 前端 ws.js 仅在 navigator.webdriver === true 时上报 automated，绝不误标 Electron/桌面端；
 *   2. 后端 ConsoleTakeover.uaLooksAutomated 不得将 Electron/ 桌面端判为自动化端；
 *   3. 后端 ConsoleTakeover.endprintOf 不得为 Java-http-client/ 通用代理 UA 生成端指纹；
 *   4. 前端 takeoverModal.js + ws.js 互锁：收到 takeover 帧置位 consoleSuperseded、回传 takeoverAck，
 *      且 ws.js 在 consoleSuperseded 为真时拦截非协议内容帧。
 *
 * Run: node --test scripts/tests/console-single-instance.test.mjs
 */
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const takeoverScala = readFileSync(
  join(ROOT, "src", "main", "scala", "nebflow", "gateway", "ConsoleTakeover.scala"),
  "utf8"
);
const wsJs = readFileSync(
  join(ROOT, "src", "main", "resources", "web", "js", "ws.js"),
  "utf8"
);
const takeoverModalJs = readFileSync(
  join(ROOT, "src", "main", "resources", "web", "js", "takeoverModal.js"),
  "utf8"
);

test("ws.js only flags automated when navigator.webdriver === true", () => {
  const m = /const automated\s*=\s*([^;]+);/.exec(wsJs);
  assert.ok(m, "ws.js must declare const automated");
  assert.match(m[1], /navigator\.webdriver\s*===\s*true/);
  assert.doesNotMatch(m[1], /Electron/);
});

test("ConsoleTakeover.uaLooksAutomated does not treat Electron desktop clients as automated", () => {
  const m = /def uaLooksAutomated\([^\)]*\):\s*Boolean\s*=\s*([^\n]+)/.exec(takeoverScala);
  assert.ok(m, "uaLooksAutomated definition must exist");
  assert.match(m[1], /Headless/);
  assert.match(m[1], /PhantomJS/);
  assert.doesNotMatch(m[1], /Electron/);
});

test("ConsoleTakeover.endprintOf ignores generic Java-http-client proxy UA", () => {
  const idx = takeoverScala.indexOf("def endprintOf(");
  assert.ok(idx >= 0, "endprintOf definition must exist");
  const block = takeoverScala.slice(idx, idx + 450);
  assert.match(block, /Java-http-client\//);
});

test("takeoverModal.js and ws.js enforce superseded content gate and takeoverAck", () => {
  assert.match(takeoverModalJs, /state\.consoleSuperseded\s*=\s*true/);
  assert.match(takeoverModalJs, /type:\s*['"]takeoverAck['"]/);
  // 假死座位批（2026-12-03）：接管协议族扩至三型（+consoleRecovery 自愈提示）——
  // 被顶出态仍只放行协议帧，但出路提示必须可达（不许静默零帧的服务端对偶面）。
  assert.match(
    wsJs,
    /if\s*\(\s*state\.consoleSuperseded\s*&&\s*msg\.type\s*!==\s*['"]takeover['"]\s*&&\s*msg\.type\s*!==\s*['"]takeoverResult['"]\s*&&\s*msg\.type\s*!==\s*['"]consoleRecovery['"]\s*\)/
  );
});
