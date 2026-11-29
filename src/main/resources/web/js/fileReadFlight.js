import { canonicalFileKey, hasAmbiguousDotSegments } from './canvasPath.js';

// Correlate file reads without changing the access rules of their senders.
const flights = new Map();
const byId = new Map();

function keyFor(kind, ident, path) {
  if (typeof path !== 'string' || hasAmbiguousDotSegments(path)) return null;
  const cKey = canonicalFileKey(path, ident.device || '');
  if (!cKey) return null;
  if (kind === 'pop.readFile') return `${kind}\0local\0${cKey}`;
  if (kind !== 'readFile' || !ident.sessionId || !ident.rootPath) return null;
  return [kind, ident.rootPath, ident.sessionId, cKey].join('\0');
}

export function requestFile(kind, ident, path, tabId, callback, send) {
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
  // Bound stalled reads to 30 seconds so retries can create a fresh request.
  entry.timer = setTimeout(() => {
    byId.delete(requestId);
    flights.delete(key);
    for (const notify of entry.tabs.values()) notify({ path, device: device || undefined, error: 'File read timed out' });
  }, 30000);
  send(requestId);
  return true;
}

export function closeFileReadTab(tabId) {
  for (const entry of flights.values()) entry.tabs.delete(tabId);
}

export function deliverFileRead(msg) {
  const entry = byId.get(msg.requestId);
  if (!entry) return false;
  if (msg.path !== entry.path || (msg.device || '') !== entry.device) {
    console.warn('[fileReadFlight] response path/device mismatch', msg.path, msg.device);
    return true; // Consumed: never fall back to the legacy broadcast for this token.
  }
  clearTimeout(entry.timer);
  byId.delete(msg.requestId);
  flights.delete(entry.key);
  for (const callback of entry.tabs.values()) callback(msg);
  return true;
}

export function isManagedKey(path, device) {
  for (const entry of flights.values()) {
    if (entry.path === path && entry.device === (device || '')) return true;
  }
  return false;
}

export function hasPopFileRead(path) {
  const key = keyFor('pop.readFile', {}, path);
  return !!key && flights.has(key);
}
