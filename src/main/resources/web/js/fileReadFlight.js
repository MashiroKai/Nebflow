import { canonicalFileKey, hasAmbiguousDotSegments } from './canvasPath.js';

// Correlate file reads without changing the access rules of their senders.
const flights = new Map();
const byId = new Map();

/** 取件看门（ask-file-identity 批提升为导出常量：读失败必须带真实原因出终态，
 *  节点测试用短时限验证超时腿，调用方零改动）。 */
export const FILE_READ_TIMEOUT_MS = 30000;

function keyFor(kind, ident, path) {
  if (typeof path !== 'string' || hasAmbiguousDotSegments(path)) return null;
  const cKey = canonicalFileKey(path, ident.device || '');
  if (!cKey) return null;
  // ask-file-identity 批（2026-11-30）修复：`pop.readFile` 的关联键**计入 device**。
  // 改前键为 `${kind}\0local\0<cKey>`（device 被丢弃）——同一路径、不同来源设备的
  // 两条在飞取件被并进同一条 flight（popRemoteRead.js 注释声称的「关联键含 device」
  // 与实现不符），先回的帧冒领另一条的回调。
  if (kind === 'pop.readFile') return [kind, ident.device || 'local', cKey].join('\0');
  if (kind !== 'readFile' || !ident.sessionId || !ident.rootPath) return null;
  return [kind, ident.rootPath, ident.sessionId, cKey].join('\0');
}

export function requestFile(kind, ident, path, tabId, callback, send, timeoutMs = FILE_READ_TIMEOUT_MS) {
  const device = ident.device || '';
  if (device !== device.trim()) {
    console.warn('[fileReadFlight] device 含首尾空白，服务端会 trim，回帧 device 与请求不同');
    send(null); return false;
  }
  const key = keyFor(kind, ident, path);
  if (!key) { send(null); return false; }
  let entry = flights.get(key);
  if (entry) { entry.tabs.set(tabId, callback); return true; }
  const requestId = crypto.randomUUID();
  entry = { key, path, device, tabs: new Map([[tabId, callback]]), timer: null };
  flights.set(key, entry);
  byId.set(requestId, entry);
  // Bound stalled reads so retries can create a fresh request. The message is
  // the real reason (no response frame within the window), not a generic failure.
  entry.timer = setTimeout(() => {
    byId.delete(requestId);
    flights.delete(key);
    // 真实原因 = 窗口内没有任何应答帧；窗口按整秒/毫秒自适应可读。
    const window_ = timeoutMs % 1000 === 0 ? `${timeoutMs / 1000}s` : `${timeoutMs}ms`;
    for (const notify of entry.tabs.values()) {
      notify({ path, device: device || undefined, error: `File read timed out (no response in ${window_})` });
    }
  }, timeoutMs);
  send(requestId);
  return true;
}

export function closeFileReadTab(tabId) {
  for (const entry of flights.values()) entry.tabs.delete(tabId);
}

export function deliverFileRead(msg) {
  const entry = byId.get(msg.requestId);
  if (!entry) return false;
  // ask-file-identity 批（2026-11-30）：requestId 是**权威关联**。改前 path/device
  // 原串不等就吞帧（return true 但不回调）——服务端对 `\\?\…` / Junction 别名拼写
  // 规范化后回帧、或 device 键大小写漂移时，flight 挂到 30s 看门才出「超时」，
  // 真实应答（含 error 帧）被丢弃 ⇒ 用户看到的是假超时。现在：原串不等只 warn
  // （保留诊断），应答照交——宁可多交一次，不再吞帧挂死。
  if (msg.path !== entry.path || (msg.device || '') !== entry.device) {
    console.warn('[fileReadFlight] response path/device mismatch (delivering by requestId)', msg.path, msg.device);
  }
  clearTimeout(entry.timer);
  byId.delete(msg.requestId);
  flights.delete(entry.key);
  for (const callback of entry.tabs.values()) callback(msg);
  return true;
}

export function isManagedKey(path, device) {
  const pKey = canonicalFileKey(path, device || '');
  for (const entry of flights.values()) {
    if (entry.device === (device || '') && (entry.path === path ||
        (pKey && canonicalFileKey(entry.path, entry.device) === pKey))) return true;
  }
  return false;
}

export function hasPopFileRead(path) {
  const key = keyFor('pop.readFile', {}, path);
  return !!key && flights.has(key);
}
