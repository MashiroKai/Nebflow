// popRemoteRead.js — 跨机 Pop 引用的**前端**单件取件承诺口（2026-11-29 跨机
// Pop 交付批）。
//
// 定位：`pop.readFile`（WS）带 `device` 键的应答式封装。远端引用的每一次
// 打开/重开/媒体水合都经这一条腿回到来源设备重验授权与新鲜度——服务端
// readRemoteFile 腿自带的「父目录元数据探测 → 指纹未变才准近端缓存 → 否则
// 全量分块拉取（对端出口白名单闸）」序列就是本口的语义，前端零策略复制。
//
// 为什么走 requestFile（fileReadFlight.js 单点）：requestId 关联让应答**只**
// 递给本调用（explorer.js 的 fileContent 分发对带 requestId 的帧优先入 flight
// 账，不再广播开标签）——乐观打开的占位页签因此不会被应答广播复制出第二张；
// 同 (device, path) 的并发取件在同一条 flight 上去重（一次取件多方受益）。
// 关联键含 device（fileReadFlight keyFor 同批改）——同路径不同来源是两条
 // flight，绝不串。
//
// 失败面：error 帧 / 超时 / WS 未连 ⇒ reject（调用方落各自既有的可见失败态：
// 占位页签错误腿 / 媒体失败注记），**绝不静默回落本机 pickup 直读**——那是
// 授权/新鲜度语义的旁路。
//
// 模块纪律：叶子模块（只 import fileReadFlight/ws）不回指任何 Pop/Canvas 面。

import { requestFile } from './fileReadFlight.js';
import { sendWs } from './ws.js';

/** 取件超时（与 input.js 拖拽读取同档：8s）。 */
const REMOTE_READ_TIMEOUT_MS = 8000;

/**
 * 远端单件取件：pop.readFile {path, device} → fileContent 帧。
 * @param {string} remotePath 来源设备上的绝对路径（原样发送，不做本地展开）
 * @param {string} device 来源设备（名字或 id；服务端 identity/peers 同序解析）
 * @param {string} [tabId] flight 去重的调用方页签 id（媒体腿传合成 id）
 * @returns {Promise<{absPath: string, itemType?: string, content?: string, size?: number, fileName?: string, cached?: boolean}>}
 *   resolve = 应答帧（`absPath` = 本机 pickup 落点，uploads 白名单子树）；
 *   reject = error 帧消息 / 超时 / 请求被拒。
 */
export function popReadRemote(remotePath, device, tabId = 'media:' + remotePath) {
  return new Promise((resolve, reject) => {
    if (!remotePath || !device) { reject(new Error('popReadRemote: path/device required')); return; }
    let settled = false;
    const finish = (fn, val) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      fn(val);
    };
    const timer = setTimeout(() => finish(reject, new Error('remote file read timed out')), REMOTE_READ_TIMEOUT_MS);
    const managed = requestFile('pop.readFile', { device }, remotePath, tabId, (msg) => {
      if (msg.error) { finish(reject, new Error(msg.error)); return; }
      finish(resolve, msg);
    }, (requestId) => sendWs({
      type: 'pop.readFile',
      path: remotePath,
      device,
      sessionId: undefined,
      ...(requestId ? { requestId } : {}),
    }));
    if (!managed) finish(reject, new Error('remote file read rejected (bad path/device)'));
  });
}
