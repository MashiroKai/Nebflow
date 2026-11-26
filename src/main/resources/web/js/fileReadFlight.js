// Correlate file reads without changing the access rules of their senders.
const flights = new Map();
const byId = new Map();

function keyFor(kind, ident, path) {
  if (typeof path !== 'string' || !path.startsWith('/') || /(^|\/)\.\.?($|\/)/.test(path)) return null;
  if (kind === 'pop.readFile') return `${kind}\0local\0${path}`;
  if (kind !== 'readFile' || !ident.sessionId || !ident.rootPath) return null;
  return [kind, ident.rootPath, ident.sessionId, ident.device || '', path].join('\0');
}

export function requestFile(kind, ident, path, tabId, callback, send) {
  const key = keyFor(kind, ident, path);
  if (!key) { send(null); return false; }
  let entry = flights.get(key);
  if (entry) { entry.tabs.set(tabId, callback); return true; }
  const requestId = crypto.randomUUID();
  entry = { key, tabs: new Map([[tabId, callback]]) };
  flights.set(key, entry);
  byId.set(requestId, entry);
  send(requestId);
  return true;
}

export function closeFileReadTab(tabId) {
  for (const entry of flights.values()) entry.tabs.delete(tabId);
}

export function deliverFileRead(msg) {
  const entry = byId.get(msg.requestId);
  if (!entry) return false;
  byId.delete(msg.requestId);
  flights.delete(entry.key);
  for (const callback of entry.tabs.values()) callback(msg);
  return true;
}

export function hasPopFileRead(path) {
  const key = keyFor('pop.readFile', {}, path);
  return !!key && flights.has(key);
}
