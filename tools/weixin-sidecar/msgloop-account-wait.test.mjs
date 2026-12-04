#!/usr/bin/env node
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const STATE = fs.mkdtempSync(path.join(os.tmpdir(), "nb-acct-wait-state-"));
const TOKEN_FILE = path.join(os.tmpdir(), `nb-acct-wait-token-${process.pid}`);
fs.writeFileSync(TOKEN_FILE, "test-token-shape-only");

process.env.WEIXIN_MSGLOOP_STATE_DIR = STATE;
process.env.WEIXIN_MSGLOOP_INGRESS_URL = "http://127.0.0.1:9/ingress";
process.env.WEIXIN_SEND_TOKEN_FILE = TOKEN_FILE;

const errLines = [];
const realLog = console.log;
const realErr = console.error;
console.log = () => {};
console.error = (...args) => {
  errLines.push(args.map(String).join(" "));
};

let polls = 0;
globalThis.fetch = async (url) => {
  if (String(url).includes("/ilink/bot/getupdates")) {
    polls += 1;
    await new Promise((r) => setTimeout(r, 5));
    return { ok: true, status: 200, text: async () => JSON.stringify({ ret: 0, msgs: [] }) };
  }
  return { ok: true, status: 200, text: async () => "{}" };
};

const { startMsgLoop, notifyAccountReady, inboundLoopState } = await import("./msgloop.mjs");

const waitFor = async (fn, budgetMs = 3000) => {
  const until = Date.now() + budgetMs;
  while (Date.now() < until) {
    if (fn()) return true;
    await new Promise((r) => setTimeout(r, 15));
  }
  return false;
};

test("无登录态启动不退出且无 error；扫码写入账号并通知后自动接续入站循环", async () => {
  const stop = startMsgLoop({ pollAccountMs: 10_000 });
  assert.ok(stop, "无登录态时不应直接 return null 放弃");

  const waiting = await waitFor(() => inboundLoopState().lastExitReason === "waiting_for_account");
  assert.equal(waiting, true, "应进入 waiting_for_account 等待状态");
  assert.equal(inboundLoopState().active, false);
  assert.equal(errLines.length, 0, `无登录态不应刷 error 日志: ${errLines.join("; ")}`);

  const accountId = "scan-added-im-bot";
  const accountsDir = path.join(STATE, "openclaw-weixin", "accounts");
  fs.mkdirSync(accountsDir, { recursive: true });
  fs.writeFileSync(path.join(STATE, "openclaw-weixin", "accounts.json"), JSON.stringify([accountId]));
  fs.writeFileSync(path.join(accountsDir, `${accountId}.json`), JSON.stringify({
    token: "bot-token-after-scan",
    baseUrl: "http://127.0.0.1:9",
  }));

  notifyAccountReady();

  const resumed = await waitFor(() => inboundLoopState().active === true && inboundLoopState().polls >= 1, 1500);
  assert.equal(resumed, true, `扫码写入账号后入站循环应自动接续 (polls=${polls}, state=${JSON.stringify(inboundLoopState())})`);
  assert.equal(inboundLoopState().lastExitReason, null);
  assert.ok(inboundLoopState().starts >= 1);

  stop.abort();
  await new Promise((r) => setTimeout(r, 30));
  console.log = realLog;
  console.error = realErr;
  try { fs.rmSync(STATE, { recursive: true, force: true }); } catch {}
  try { fs.rmSync(TOKEN_FILE, { force: true }); } catch {}
});
