// explainStore.js — 选区解释标注的**设备本地持久层**（唯一落点；作者令 2026-12-05
// 12:15 逐字「就是我们现在主会话的ask 解释，那个被解释内容的绿色下划线，对话窗口一
// 关闭就消失了，我希望它持久，让我问完之后可以一直点击查看。」）。
//
// ── 介质为什么是 IDB（不是 localStorage）────────────────────────────────
// 与 `localStore.js` 头注同一张账本：`localStorage` 是同步阻塞 API + 同源 ~5 MB
// 总量 + 字符串 JSON。一条标注的存档载荷 = 选中原文（数百字）+ 解释正文（小模型
// 首答，通常 300–1500 字）+ 追问问答，实测中位 ~1.1 KB；5000 条 ≈ 5.5 MB ⇒ 越过
// localStorage 的天花板，而它还要与 ask 转录（`ask:sess:<sid>`）、设置、草稿共用。
// IDB 配额为 GB 级、写入异步不阻塞流式渲染 ⇒ 本层与聊天转录层同一选型理由。
//
// 为什么**不**并进 `localStore.js`（同一枚 `nebflow-local` 库）：那个库是**按账号
// 分区**的会话面缓存（消息/花名册/头像/出站），它的 L3 降级是「结构不匹配 ⇒ 整库
// 丢弃重建（无迁移）」——标注是设备级、按会话 id 分区、与账号无关的另一族数据，
// 挤进同一库会把「加一个池」变成「动别人的分区与淘汰账」。故独立一库一 store，
// 零交叉：`localStore` 的任何降级/清库都不波及标注。
//
// ── 记录形态（落盘即这一份，无第二形态）──────────────────────────────
//   {
//     id:      '<sid8>-<ts36>-<rand4>'   标注身份（同时是 DOM 上的 data-explain-id）
//     sid:     会话 id（设备本地数据的唯一 NAT）
//     ts:      首次记录时间；updatedTs：最后一次追加/重定位时间
//     parts:   [{ rowKey, rowIndex, role, start, end, hash, sel, relocated? }]
//              「被解释的那段文字」的可寻址锚点：rowKey = 所在行正文气泡的
//              内容指纹（跨刷新寻址，因为 data-msg-id 每次恢复都会换，
//              见 msgQuote.js 头注「id 方案」）；start/end = 行内正文文本流
//              偏移；hash/sel = 目标文本指纹与原文（重定位与降级判据）。
//     entries: [{ ts, kind:'explain'|'ask', q, a }]  存档问答（原问题 + 原回答）
//   }
//
// ── 降级（每条都有确定行为，禁静默）────────────────────────────────────
//  L1 `indexedDB` 不可用（隐私模式 / 配额初始化失败）⇒ `available=false`，
//     本层退化为**内存镜像**（本会话内仍可点击查看，跨刷新丢失），不抛错。
//  L2 写失败（QuotaExceededError 等）⇒ 该次写只落内存 + `degraded=true`，
//     不阻断 UI（标注是体验面，不是数据真相源）。
//  L3 读失败/坏行 ⇒ 整库按空处理并重建一次（无迁移）。
//  清理策略：会话删除 ⇒ `purgeSession(sid)` 连带删除（sidebar.js deleteSession
//  唯一调用点）；另外 `prune()` 按容量上限（每会话 500 条 / 全局 20000 条）从最旧
//  的 `updatedTs` 起淘汰 —— 500 条 × 1.1 KB ≈ 550 KB/会话，全局 20000 条 ≈ 22 MB，
//  远低于 IDB 配额，同时给「长期使用」一个确定的界。

import { deviceScopedRawKey, onDeviceSwitch } from './deviceScope.js';

function dbName() { return deviceScopedRawKey('nebflow-explain'); }
const DB_VERSION = 1;
const STORE = 'anchors';
const IDX_SID = 'sid';

/** 容量闸：每会话最多保留的标注条数（最旧 updatedTs 先淘汰）。 */
export const MAX_ANCHORS_PER_SESSION = 500;
/** 容量闸：全局最多保留的标注条数（同上）。 */
export const MAX_ANCHORS_TOTAL = 20000;

/** @type {IDBDatabase|null} */
let db = null;
/** @type {Promise<boolean>|null} */
let opening = null;
/** 本层此刻是否当权威（false ⇒ 只有内存镜像，跨刷新不保留）。 */
let available = false;
let degraded = false;
/** @type {Map<string, Map<string, any>>} sid → (id → 标注) 的内存镜像（读写同源）。 */
const mirror = new Map();
/** @type {Set<string>} 已经预载过的会话（避免每次 mutation 都打一次 IDB）。 */
const loaded = new Set();
/** @type {Map<string, Promise<boolean>>} */
const loading = new Map();

function idb() {
  return typeof indexedDB !== 'undefined' && indexedDB ? indexedDB : null;
}

function reqToPromise(/** @type {IDBRequest} */ req) {
  return new Promise((res, rej) => {
    req.onsuccess = () => res(req.result);
    req.onerror = () => rej(req.error || new Error('idb request failed'));
  });
}

function txDone(/** @type {IDBTransaction} */ tx) {
  return new Promise((res, rej) => {
    tx.oncomplete = () => res(true);
    tx.onerror = () => rej(tx.error || new Error('idb tx failed'));
    tx.onabort = () => rej(tx.error || new Error('idb tx aborted'));
  });
}

onDeviceSwitch(() => {
  try { if (db) db.close(); } catch { /* noop */ }
  db = null;
  opening = null;
  available = false;
  degraded = false;
  mirror.clear();
  loaded.clear();
  loading.clear();
});

function openDb() {
  const factory = idb();
  if (!factory) return Promise.resolve(null);
  return new Promise((res) => {
    /** @type {IDBOpenDBRequest} */
    let req;
    try {
      req = factory.open(dbName(), DB_VERSION);
    } catch {
      res(null);
      return;
    }
    req.onupgradeneeded = () => {
      const d = req.result;
      if (!d.objectStoreNames.contains(STORE)) {
        const os = d.createObjectStore(STORE, { keyPath: 'id' });
        os.createIndex(IDX_SID, 'sid', { unique: false });
      }
    };
    req.onsuccess = () => {
      const d = req.result;
      // 另一个标签页升级了结构 ⇒ 关掉本句柄，下次操作重开（不挂死、不抛错）。
      d.onversionchange = () => { try { d.close(); } catch { /* noop */ } db = null; available = false; opening = null; };
      res(d);
    };
    req.onerror = () => res(null);
    req.onblocked = () => { /* 等对方关闭；onsuccess 仍会到达 */ };
  });
}

function dropDb() {
  const factory = idb();
  if (!factory) return Promise.resolve(true);
  try { if (db) db.close(); } catch { /* noop */ }
  db = null;
  return new Promise((res) => {
    let req;
    try { req = factory.deleteDatabase(DB_NAME); } catch { res(true); return; }
    req.onsuccess = () => res(true);
    req.onerror = () => res(true);
    req.onblocked = () => res(true);
  });
}

/** 惰性开库（模块求值零副作用；首次读写才开）。 */
export function openExplainStore() {
  if (opening) return opening;
  opening = (async () => {
    const d = await openDb();
    if (!d) { available = false; return false; }
    db = d;
    available = true;
    return true;
  })();
  return opening;
}

/** 本层此刻是否落盘（false ⇒ 仅内存镜像；表决/诊断与测试读数用）。 */
export function explainStoreAvailable() {
  return available;
}

/** 写入是否曾失败（诊断读数）。 */
export function explainStoreDegraded() {
  return degraded;
}

function bucketOf(sid) {
  let b = mirror.get(sid);
  if (!b) { b = new Map(); mirror.set(sid, b); }
  return b;
}

/** 会话的标注（同步读内存镜像；未预载时返回空数组 —— 调用方用 loadSessionAnchors）。 */
export function listSessionAnchors(sid) {
  const b = sid ? mirror.get(sid) : null;
  return b ? Array.from(b.values()).sort((a, c) => (a.ts || 0) - (c.ts || 0)) : [];
}

/** 单条标注（同步；点下划线的读取面）。 */
export function getAnchor(sid, id) {
  const b = sid ? mirror.get(sid) : null;
  return (b && b.get(id)) || null;
}

/** 预载某会话的标注（一次；失败按空处理，不抛）。 */
export function loadSessionAnchors(sid) {
  if (!sid) return Promise.resolve([]);
  if (loaded.has(sid)) return Promise.resolve(listSessionAnchors(sid));
  const inflight = loading.get(sid);
  if (inflight) return inflight.then(() => listSessionAnchors(sid));
  const p = (async () => {
    const ok = await openExplainStore();
    if (!ok || !db) return false;
    try {
      const tx = db.transaction(STORE, 'readonly');
      const idx = tx.objectStore(STORE).index(IDX_SID);
      const rows = await reqToPromise(idx.getAll(sid));
      const b = bucketOf(sid);
      for (const row of Array.isArray(rows) ? rows : []) {
        if (row && typeof row.id === 'string' && Array.isArray(row.parts)) b.set(row.id, row);
      }
      loaded.add(sid);
      return true;
    } catch {
      // L3：读失败 ⇒ 该会话按空处理（内存镜像不覆盖磁盘真相，保留既有内存内容）。
      loaded.add(sid);
      return false;
    }
  })();
  loading.set(sid, p);
  return p.then(() => { loading.delete(sid); return listSessionAnchors(sid); });
}

/** 是否已经预载过（测试/诊断读数；避免重复打库）。 */
export function isSessionLoaded(sid) {
  return !!sid && loaded.has(sid);
}

/** 落一条标注（内存镜像 + IDB；IDB 不可用/写失败 ⇒ 只落内存，不抛）。 */
export async function saveAnchor(anchor) {
  if (!anchor || !anchor.sid || !anchor.id) return false;
  const b = bucketOf(anchor.sid);
  const prev = b.get(anchor.id);
  const row = prev ? { ...anchor, ts: prev.ts } : anchor;
  b.set(row.id, row);
  const ok = await openExplainStore();
  if (!ok || !db) return false;
  try {
    const tx = db.transaction(STORE, 'readwrite');
    tx.objectStore(STORE).put(row);
    await txDone(tx);
    void prune(anchor.sid);
    return true;
  } catch {
    degraded = true; // L2：配额/事务失败 ⇒ 内存镜像仍是本会话的权威
    return false;
  }
}

/** 删一条标注（会话内撤销/合并时用）。 */
export async function deleteAnchor(sid, id) {
  if (!sid || !id) return false;
  const b = mirror.get(sid);
  if (b) b.delete(id);
  if (!db) return false;
  try {
    const tx = db.transaction(STORE, 'readwrite');
    tx.objectStore(STORE).delete(id);
    await txDone(tx);
    return true;
  } catch { return false; }
}

/** 会话删除时的连带清理（唯一调用点 = sidebar.js deleteSession）。 */
export async function purgeSession(sid) {
  if (!sid) return false;
  mirror.delete(sid);
  loaded.delete(sid);
  if (!db) return false;
  try {
    const tx = db.transaction(STORE, 'readwrite');
    const store = tx.objectStore(STORE);
    const keys = await reqToPromise(store.index(IDX_SID).getAllKeys(sid));
    for (const k of Array.isArray(keys) ? keys : []) store.delete(k);
    await txDone(tx);
    return true;
  } catch { return false; }
}

/** 容量淘汰（L5）：每会话 500 条、全局 20000 条，最旧 `updatedTs` 先出。 */
async function prune(/** @type {string} */ sid) {
  const b = mirror.get(sid);
  if (!b) return;
  const drop = [];
  const kept = Array.from(b.values()).sort((a, c) =>
    (Number(a.updatedTs || a.ts) || 0) - (Number(c.updatedTs || c.ts) || 0));
  if (kept.length > MAX_ANCHORS_PER_SESSION) {
    for (const a of kept.slice(0, kept.length - MAX_ANCHORS_PER_SESSION)) drop.push(a.id);
  }
  let total = 0;
  for (const m of mirror.values()) total += m.size;
  if (total - drop.length > MAX_ANCHORS_TOTAL) {
    const all = [];
    for (const [s, m] of mirror) for (const a of m.values()) all.push({ sid: s, id: a.id, ts: Number(a.updatedTs || a.ts) || 0 });
    all.sort((a, c) => a.ts - c.ts);
    let need = total - drop.length - MAX_ANCHORS_TOTAL;
    for (const e of all) {
      if (need <= 0) break;
      if (e.sid === sid && drop.includes(e.id)) continue;
      drop.push(e.id);
      need--;
    }
  }
  if (!drop.length) return;
  for (const id of drop) {
    for (const m of mirror.values()) m.delete(id);
  }
  if (!db) return;
  try {
    const tx = db.transaction(STORE, 'readwrite');
    const store = tx.objectStore(STORE);
    for (const id of drop) store.delete(id);
    await txDone(tx);
  } catch { /* 淘汰失败不是功能失败：下次写再试 */ }
}

/** 读数（诊断/测试）：条数、字节估算、是否落盘。 */
export function explainStoreStats() {
  let total = 0;
  let bytes = 0;
  for (const m of mirror.values()) {
    total += m.size;
    for (const a of m.values()) {
      try { bytes += JSON.stringify(a).length; } catch { /* 坏行不计 */ }
    }
  }
  return { total, bytes, available, degraded };
}
