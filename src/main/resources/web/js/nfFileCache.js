// nfFileCache.js — 设备侧（浏览器端）已取文件的 blob 缓存账本（imgdoor #542 档2；
// M2 全数据面推广 · 设计 v1 §6）。
//
// 作者令 2026-10-20 逐字：「已点击下载过的文件（存在本机），应该也打开要很快。」
// ⇒ 档2：同一件文件第二次打开（新标签 / 刷新页面后重开）**零取数**直接渲染，
//   速度 = 档1（本机直读）体感。M2 把账本从 nf-file 两条腿推广为全数据面共享
//   （canvas 七 viewer / 设备取件 hash 副键 / 事件失效）。
//
// 形态（M2 起）：
//   · 字节存 Cache Storage（`caches`，同源持久，刷新页面仍在），**字节键 = 内容 id
//     （cid = 整件 sha256 前 16 hex；无 hash 条目回落取数键）**——同一份文件多设备
//     /多取数键只存一份字节（v1 §6.3 多设备去重；索引多键指向同一 Cache 条目，
//     引用计数淘汰：全部键出局才删字节）。`caches` 不可用（非安全上下文 / 老引擎）
//     ⇒ 退化为**会话级内存 Map**（同一刷新周期内仍命中，申报降级面，非静默失败）。
//   · 索引（LRU 序 + meta + 内容表）存 localStorage —— 键值都是小整数/短串；多标签
//     并发写同一索引是**可容忍竞态**（最坏 = 少记一次 LRU touch，字节上限由下次
//     put 重新收敛，v1 §6.4 申报保留）。v1 索引（无 cid/contents）读入即迁移。
//   · 淘汰 = **分桶预算**（v1 §6.2：local 128MiB / device 96MiB / server 32MiB，可配）
//     + 桶内 LRU——防一类大件把别桶全挤出局；**TTL 分档**（媒体 TTL 批 2026-12-05）：
//     带内容指纹（cid / hash）的条目 14 天，无指纹条目 30 分钟（与 nf-ticket TTL
//     同族）。**命中不做服务端再验证**（nf-file 无条件 GET，再验证 = 全量重下，
//     违背档2 目标）：陈旧窗 = 指纹不符即淘汰（逐次 cid 比对）+ 事件失效收敛 + TTL。
//   · **事件失效**（v1 §6.1）：引擎侧写路径（Write/Edit/编辑器保存/删除/移动）广播
//     `nf-cache-invalidate {path}` ⇒ `nfCacheInvalidatePath` 精确淘汰；列目录的
//     size+mtime 读数 ⇒ `nfCacheReconcile` 顺带比对（version = `size:mtimeMs`），
//     不一致静默淘汰。TTL 是事件丢失时的兜底，语义不变。
//   · 配置（缺席 = 缺省值）：<home>/stand.json（旧名 nebflow.json 只读兼容）
//       "nfFileCache": { "enabled": true, "maxBytes": 268435456, "ttlMs": 1800000,
//                        "mediaTtlMs": 1209600000,
//                        "buckets": { "localBytes": 134217728, "deviceBytes": 100663296, "serverBytes": 33554432 } }
//     经既有 configData 通道 → `state.parsedConfig` 原样到达；改动刷新页面生效。
//     `maxBytes` = 全局硬顶（分桶预算各自再被它夹顶）；清缓存用户入口随 M2 表5
//     落在设置面板「高级」区（占用读数 + 清空键，consumer = sidebar.js）。
//
// 放置/依赖纪律：本模块只 import `state.js` 与 `branding.js`（localStorage 命名
// 空间），**不** import canvas/attachmentPreview/messages/nfTicket（不入任何环，
// scripts/check-circular.mjs 面；nfTicket 用**动态 import** 在取数腿内解——动态边
// 不进静态环）。本模块**不新增取字节路**：`fetchBlobWithProgress` 只是调用方自带
// 的**既有路由 URL**（nf-ticket 票据路 / friendsApi 鉴权路）的流式读出器；
// `nfViewerSource` 同理——URL 仍由 nfTicket 票据链铸造，账本只做「查→取→入账」。

import state from './state.js';
import { deviceScopedKey, onDeviceSwitch } from './deviceScope.js';

const CACHE_NAME = 'nf-file-cache-v1';
/** 全局硬顶缺省 256 MiB（v1 §2.2 既有值；nebflow.json `nfFileCache.maxBytes` 可改）。 */
const DEFAULT_MAX_BYTES = 256 * 1024 * 1024;
/** 无内容指纹条目的缺省 TTL 30 分钟（与 nf-ticket TTL 同族；`nfFileCache.ttlMs` 可改）。 */
const DEFAULT_TTL_MS = 30 * 60 * 1000;
/**
 * **有内容指纹条目**（媒体类）缺省 TTL 14 天（应用级前端缓存与设备分级实施批
 * 2026-12-05 · 作者令「缓存要做」；设计件 §3.2 ②「TTL 放宽至 14 天，主要靠 LRU
 * 容量淘汰」）。容量桶预算不变（local 128 / device 96 / server 32 MiB，全局硬顶
 * 256 MiB 原样）——放宽的是时间，不是空间。
 *
 * 🔴 为什么敢放宽（stale 风险评估结论，见 nfCachedBlob 的判据）：媒体命中面**不是**
 * 只靠 TTL 兜底，而是逐次对**内容指纹**验证——`nfViewerSource` 每次打开都先取
 * `nfTicket.cidOf(absPath)`（= 当前内容 cid），`nfCachedBlob(key, expectedCid)`
 * 把它与入账时的 `contentCid` 逐字节比对，不等即淘汰重取（下面那段判据）。
 * 同路径覆盖写 ⇒ cid 变 ⇒ 旧条目当场出局，与 TTL 长短无关。
 * 因此本 TTL 只对**无法指纹验证**的条目保旧语义（30 分钟）：`contentCid` 为空的
 * 条目（老引擎无 cid 腿 / 非内容寻址腿）继续按 30 分钟过期。
 */
const DEFAULT_MEDIA_TTL_MS = 14 * 24 * 60 * 60 * 1000;
/** 分桶预算缺省（v1 §6.2 推荐值：local 128 / device 96 / server 32 MiB，可配）。 */
const DEFAULT_BUCKET_BYTES = {
  local: 128 * 1024 * 1024,
  device: 96 * 1024 * 1024,
  server: 32 * 1024 * 1024,
};
/** 配置下限保护：预算至少 1 MiB、TTL 至少 10s（防手误 0/负数把缓存打穿）。 */
const MIN_MAX_BYTES = 1024 * 1024;
const MIN_TTL_MS = 10 * 1000;
/** 索引 localStorage 键（branding 命名空间内）。 */
const INDEX_STORAGE_KEY = 'nfFileCacheV1';
/** Cache Storage 里的哑 URL 前缀（Cache.put 需要 http(s) Request；.invalid 保留 TLD）。 */
const DUMMY_URL_PREFIX = 'https://nf-cache.invalid/';

/** @typedef {{ size: number, at: number, last: number, ver: string, hash: string, contentCid?: string, cid: string, bucket: 'local'|'device'|'server', srcPath: string }} NfCacheMeta */
/** @typedef {{ size: number, refs: number }} NfCacheContent */
/** @typedef {{ v: number, bytes: number, order: string[], meta: Record<string, NfCacheMeta>, contents: Record<string, NfCacheContent> }} NfCacheIndex */

/** @type {NfCacheIndex} */
const index = { v: 2, bytes: 0, order: [], meta: {}, contents: {} };
/** 桶占用读数（增量维护；loadIndex 时重建）。 */
const bucketBytesMap = { local: 0, device: 0, server: 0 };
/** @type {Map<string, Blob>} 会话级内存退化面（`caches` 不可用时），键 = cid。 */
const memoryBlobs = new Map();
let indexLoaded = false;
/** @type {Promise<Cache>|null} caches.open 的单飞（不可用 ⇒ 恒 null）。 */
let cacheStorePromise = null;

onDeviceSwitch(() => {
  index.order = [];
  index.meta = {};
  index.contents = {};
  index.bytes = 0;
  bucketBytesMap.local = 0;
  bucketBytesMap.device = 0;
  bucketBytesMap.server = 0;
  memoryBlobs.clear();
  indexLoaded = false;
});

function configNow() {
  const c = /** @type {any} */ (state.parsedConfig)?.nfFileCache;
  const maxBytesRaw = Number(c && c.maxBytes);
  const ttlRaw = Number(c && c.ttlMs);
  const mediaTtlRaw = Number(c && c.mediaTtlMs);
  const b = c && c.buckets ? c.buckets : {};
  const clampBucket = (v, dflt) => {
    const n = Number(v);
    return Number.isFinite(n) && n > 0 ? Math.max(MIN_MAX_BYTES, n) : dflt;
  };
  return {
    enabled: !c || c.enabled !== false,
    maxBytes: Number.isFinite(maxBytesRaw) && maxBytesRaw > 0
      ? Math.max(MIN_MAX_BYTES, maxBytesRaw)
      : DEFAULT_MAX_BYTES,
    ttlMs: Number.isFinite(ttlRaw) && ttlRaw > 0
      ? Math.max(MIN_TTL_MS, ttlRaw)
      : DEFAULT_TTL_MS,
    // 媒体类（有内容指纹、逐次指纹验证）TTL：14 天缺省（`nfFileCache.mediaTtlMs` 可改）。
    mediaTtlMs: Number.isFinite(mediaTtlRaw) && mediaTtlRaw > 0
      ? Math.max(MIN_TTL_MS, mediaTtlRaw)
      : DEFAULT_MEDIA_TTL_MS,
    buckets: {
      local: clampBucket(b.localBytes, DEFAULT_BUCKET_BYTES.local),
      device: clampBucket(b.deviceBytes, DEFAULT_BUCKET_BYTES.device),
      server: clampBucket(b.serverBytes, DEFAULT_BUCKET_BYTES.server),
    },
  };
}

/**
 * 条目是否带**内容指纹**（可逐次验证内容身份 ⇒ 允许长 TTL）。
 *
 * 三条真值来源任一在场即算：① `contentCid`（取数时铸票链给的当前内容 cid，
 * `nfCachedBlob` 的命中判据正是它）；② `hash`（设备分块取件腿带回的整件 sha256
 * 前 16 hex）；③ `cid` ≠ 取数键（内容寻址键，v1 迁移条目 cid === 键 ⇒ 不算）。
 * 指纹缺席 = 无法判内容是否已变 ⇒ 只给短 TTL（30 分钟），旧语义。
 * @param {NfCacheMeta} meta @param {string} cacheKey @returns {boolean}
 */
function hasContentFingerprint(meta, cacheKey) {
  if (!meta) return false;
  if (meta.contentCid) return true;
  if (meta.hash) return true;
  return !!(meta.cid && meta.cid !== cacheKey);
}

/** 取数键 → 分桶（v1 §6.2 locality 分桶；显式桶参数胜，缺省按键前缀判）。 */
export function bucketOfKey(cacheKey, explicit) {
  if (explicit === 'local' || explicit === 'device' || explicit === 'server') return explicit;
  if (typeof cacheKey === 'string' && cacheKey.startsWith('dev:')) return 'device';
  if (typeof cacheKey === 'string' && cacheKey.startsWith('nf:')) return 'local';
  return 'server';
}

/** 索引惰性加载（首次使用时一次读 localStorage；v1 索引读入即迁移 v2）。 */
function loadIndex() {
  if (indexLoaded) return;
  indexLoaded = true;
  try {
    const raw = localStorage.getItem(deviceScopedKey(INDEX_STORAGE_KEY));
    if (!raw) return;
    const parsed = JSON.parse(raw);
    if (!parsed || !Array.isArray(parsed.order) || !parsed.meta) return;
    if (parsed.v === 1) {
      // v1 → v2 迁移：每键自持内容（cid = 键），桶按键前缀判。
      index.order = parsed.order;
      index.bytes = 0;
      for (const k of parsed.order) {
        const old = parsed.meta[k];
        if (!old) continue;
        const cid = k;
        const bucket = bucketOfKey(k);
        index.meta[k] = {
          size: old.size, at: old.at, last: old.last, ver: old.ver || '',
          hash: old.hash || '', cid, bucket, srcPath: '',
        };
        index.contents[cid] = { size: old.size, refs: 1 };
        index.bytes += old.size;
      }
      recomputeBucketBytes();
      saveIndex();
      return;
    }
    if (parsed.v === 2 && typeof parsed.bytes === 'number' && parsed.contents) {
      index.bytes = parsed.bytes;
      index.order = parsed.order;
      index.meta = parsed.meta;
      index.contents = parsed.contents;
      recomputeBucketBytes();
    }
  } catch { /* 损坏索引 = 无缓存起步（下次 put 重建） */ }
}

function recomputeBucketBytes() {
  bucketBytesMap.local = 0; bucketBytesMap.device = 0; bucketBytesMap.server = 0;
  for (const k of index.order) {
    const meta = index.meta[k];
    const c = meta && index.contents[meta.cid];
    if (meta && c) bucketBytesMap[meta.bucket] = (bucketBytesMap[meta.bucket] || 0) + c.size;
  }
}

function saveIndex() {
  try { localStorage.setItem(deviceScopedKey(INDEX_STORAGE_KEY), JSON.stringify(index)); }
  catch { /* 配额/隐私模式：索引不落盘 ⇒ 本会话内存序仍有效 */ }
}

/** `caches` 是否可用（安全上下文限定；不可用 ⇒ 内存退化面）。 */
function backendAvailable() {
  return typeof caches !== 'undefined' && typeof caches.open === 'function';
}

/** @returns {Promise<Cache>|null} */
function cacheStore() {
  if (!backendAvailable()) return null;
  if (!cacheStorePromise) {
    cacheStorePromise = caches.open(CACHE_NAME).catch(() => null);
  }
  return cacheStorePromise;
}

function dummyUrl(cacheKey) {
  return DUMMY_URL_PREFIX + encodeURIComponent(cacheKey);
}

/** LRU touch + 索引落盘。 */
function touch(cacheKey, now) {
  const i = index.order.indexOf(cacheKey);
  if (i >= 0) index.order.splice(i, 1);
  index.order.push(cacheKey);
  const meta = index.meta[cacheKey];
  if (meta) meta.last = now;
  saveIndex();
}

/**
 * 内容引用减一：refs 归零 ⇒ 删字节（Cache Storage + 内存面）并扣全局字节账。
 * 多键指向同一 cid 时字节不动（v1 §6.3 引用计数淘汰纪律）。返回释放的字节数
 * （0 = 内容仍被其他键引用——桶账不扣，由调用方据此记账）。
 */
async function unrefContent(cid) {
  const c = index.contents[cid];
  if (!c) return 0;
  c.refs -= 1;
  if (c.refs > 0) return 0;
  delete index.contents[cid];
  index.bytes = Math.max(0, index.bytes - c.size);
  const store = await cacheStore();
  if (store) { try { await store.delete(dummyUrl(cid)); } catch { /* 忽略单条删除失败 */ } }
  memoryBlobs.delete(cid);
  return c.size;
}

/** 删一个键（引用计数感知）：摘序 + 摘 meta + 内容引用减一（内容真死才扣桶账）。 */
async function dropEntry(cacheKey) {
  const i = index.order.indexOf(cacheKey);
  if (i >= 0) index.order.splice(i, 1);
  const meta = index.meta[cacheKey];
  delete index.meta[cacheKey];
  if (meta) {
    const freed = await unrefContent(meta.cid);
    if (freed > 0) bucketBytesMap[meta.bucket] = Math.max(0, (bucketBytesMap[meta.bucket] || 0) - freed);
  }
  saveIndex();
}

/**
 * 按分桶预算淘汰（v1 §6.2）：只在**超预算的桶内**选 LRU 受害者（`keep` = 刚写入、
 * 不许淘的键；桶内只剩 keep 时不再自我淘汰，超预算由下一个 put 收敛——同全局版语义）。
 */
async function evictToBudget(keep, bucket) {
  const cfg = configNow();
  const budget = Math.min(cfg.buckets[bucket], cfg.maxBytes);
  for (;;) {
    if ((bucketBytesMap[bucket] || 0) <= budget) break;
    let victim = '';
    for (const k of index.order) {
      const meta = index.meta[k];
      if (!meta || meta.bucket !== bucket) continue;
      if (k === keep) continue;
      victim = k;
      break; // order[0] = 最旧
    }
    if (!victim) break; // 桶内只剩 keep（或空表）：不自我淘汰
    index.order.splice(index.order.indexOf(victim), 1);
    const meta = index.meta[victim];
    delete index.meta[victim];
    if (meta) {
      const freed = await unrefContent(meta.cid);
      if (freed > 0) bucketBytesMap[bucket] = Math.max(0, (bucketBytesMap[bucket] || 0) - freed);
    }
    saveIndex();
  }
}

/**
 * 命中读数：键在场且未过 TTL ⇒ Blob（LRU touch；字节按 cid 取——多键同内容共享
 * 一份）。否则按未命中处理并**顺手清掉**过期/孤儿条目。绝不抛（缓存故障 ⇒ 未命中，
 * 回到档3 取数腿）。
 * @param {string} cacheKey @param {string} [expectedCid] @returns {Promise<Blob|null>}
 */
export async function nfCachedBlob(cacheKey, expectedCid) {
  if (!cacheKey || !configNow().enabled) return null;
  loadIndex();
  const meta = index.meta[cacheKey];
  if (!meta) return null;
  const now = Date.now();
  // TTL 按条目内容指纹分档（2026-12-05 媒体 TTL 批）：有指纹 ⇒ 14 天（下面那段
  // cid 判据每次命中都验内容身份，覆盖写当场出局）；无指纹 ⇒ 30 分钟旧语义。
  const cfg = configNow();
  const ttlMs = hasContentFingerprint(meta, cacheKey) ? cfg.mediaTtlMs : cfg.ttlMs;
  if (now - meta.at >= ttlMs) {
    await dropEntry(cacheKey); // 过期：按未命中，重取即刷新
    return null;
  }
  if (expectedCid && meta.contentCid !== expectedCid) {
    await dropEntry(cacheKey);
    freshOnce.add(cacheKey);
    return null;
  }
  const store = await cacheStore();
  if (store) {
    try {
      const hit = await store.match(dummyUrl(meta.cid));
      const blob = hit ? await hit.blob() : null;
      if (blob) { touch(cacheKey, now); return blob; }
    } catch { /* 读失败 ⇒ 未命中 */ }
  }
  const mem = memoryBlobs.get(meta.cid);
  if (mem) { touch(cacheKey, now); return mem; }
  // 索引在、字节不在（他端清了 Cache / 存储被逐）：清孤儿索引，按未命中。
  await dropEntry(cacheKey);
  return null;
}

/**
 * **hash 副键命中**（v1 §6.3 多设备同文件去重）：主键未命中时，用取件腿免费带回的
 * 整件 sha256 前 16 hex 查账——另一设备/另一键已缓存的**同内容**字节直接复用（字节
 * 已在浏览器，与它从哪台设备来无关）。命中即 touch 该条（LRU 记账）。
 * @param {string} hash16 @returns {Promise<Blob|null>}
 */
export async function nfCacheLookupByHash(hash16) {
  if (!hash16 || !configNow().enabled) return null;
  loadIndex();
  const now = Date.now();
  // 新→旧扫（LRU 尾部优先），找同内容且未过 TTL 的任何键。
  for (let i = index.order.length - 1; i >= 0; i--) {
    const k = index.order[i];
    const meta = index.meta[k];
    if (!meta) continue;
    if (meta.hash !== hash16 && meta.cid !== hash16) continue;
    // 同 nfCachedBlob 的分档 TTL（副键源本身必有内容指纹；仍走同一判据以免两处漂移）。
    const ttlMs = hasContentFingerprint(meta, k) ? configNow().mediaTtlMs : configNow().ttlMs;
    if (now - meta.at >= ttlMs) continue; // 过期条目不作副键源
    const blob = await nfCachedBlob(k);
    if (blob) return blob;
  }
  return null;
}

/**
 * 写入（成功取数后调用；`void`-able，失败只降级为「下次重取」）。
 *
 * M2 内容寻址：`opts.hash`（整件 sha256 前 16 hex，设备分块取件腿免费副产品）在场
 * ⇒ cid = hash——**同内容多键只存一份字节**（再次 put 同 cid 仅加引用，零重复写）；
 * 无 hash ⇒ cid = 键（行为与 v1 等价）。超出**所在桶**预算的单件不缓存（永远淘不进）。
 *
 * @param {string} cacheKey @param {Blob} blob @param {string} [version]
 *   取数时顺手拿到的版本读数（`size:mtimeMs`；仅记录，命中判据 = TTL）
 * @param {{ hash?: string, contentCid?: string, srcPath?: string, bucket?: 'local'|'device'|'server' }} [opts]
 * @returns {Promise<void>}
 */
export async function nfCachePut(cacheKey, blob, version, opts) {
  if (!cacheKey || !blob || typeof blob.size !== 'number' || !(blob.size > 0)) return;
  if (!configNow().enabled) return;
  loadIndex();
  const bucket = bucketOfKey(cacheKey, opts && opts.bucket);
  const budget = Math.min(configNow().buckets[bucket], configNow().maxBytes);
  if (blob.size > budget) return; // 大于整个桶预算的单件不缓存
  const now = Date.now();
  const prev = index.meta[cacheKey];
  const cid = (opts && opts.hash) || (prev && prev.cid) || cacheKey;
  const existing = index.contents[cid];
  // ── 写前可见（媒体加载慢批 2026-11-19 · 作者裁定真活①）────────────────────
  // 账本条目必须在**任何 await 之前**落账。修前顺序是「先 `await cacheStore()`
  // → `await store.put(字节)` → 才写 index.contents/index.meta/memoryBlobs」，而
  // 唯一调用点是 `void nfCachePut(...)`（[[nfViewerSource]] 不 await）⇒ 紧随其后
  // 的同键 `nfCachedBlob` 看到的仍是**空账本** ⇒ 判未命中 ⇒ 整件重传（实测：6 图
  // 消息在首取完成后 20 ms 内重渲，账本仍 miss，6 张全重传 4.72 MB）。
  // 把同步记账 + 内存面前置，字节落 Cache Storage 与预算淘汰仍走异步：未 await 的
  // 调用方在 put 返回前就能命中（内存面兜住「字节尚未落盘」的窗口，语义零新增）。
  if (!existing) {
    // 新内容：记账（refs = 本键 1 个引用）+ 内存面（命中第二读数 / 无 caches 退化面）。
    index.contents[cid] = { size: blob.size, refs: 1 };
    index.bytes += blob.size;
    bucketBytesMap[bucket] = (bucketBytesMap[bucket] || 0) + blob.size;
    memoryBlobs.set(cid, blob);
  } else if (!prev || prev.cid !== cid) {
    // 既有内容被一个**新键**链接：引用加一（同键重放同内容 = 已计过，不重复加）。
    index.contents[cid].refs += 1;
  }
  index.meta[cacheKey] = {
    size: blob.size, at: now, last: now, ver: String(version || ''),
    hash: (opts && opts.hash) || '', contentCid: (opts && opts.contentCid) || '', cid, bucket, srcPath: (opts && opts.srcPath) || '',
  };
  const i = index.order.indexOf(cacheKey);
  if (i >= 0) index.order.splice(i, 1);
  index.order.push(cacheKey);
  if (prev && prev.cid && prev.cid !== cid) await unrefContent(prev.cid); // 键换内容：旧引用减一
  saveIndex();
  // 字节落盘仍异步（写前可见之后，它不再是本会话命中的前提）；失败退化内存面。
  if (!existing) {
    const store = await cacheStore();
    if (store) {
      try {
        await store.put(
          new Request(dummyUrl(cid)),
          new Response(blob, { headers: { 'Content-Type': blob.type || 'application/octet-stream' } })
        );
      } catch { /* Cache 写失败 ⇒ 退化到内存面 */ }
    }
  }
  await evictToBudget(cacheKey, bucket);
}

/**
 * 单键淘汰（引用计数感知；410 对账 / 事件失效共用）：字节还有别的键引用 ⇒ 只摘键；
 * 最后一个引用出局 ⇒ 删字节。
 * @param {string} cacheKey @returns {Promise<boolean>} true = 确有一条被摘。
 */
export async function nfCacheDrop(cacheKey) {
  if (!cacheKey) return false;
  loadIndex();
  if (!index.meta[cacheKey]) {
    // 账本无此条但仍要求逐出（坏字节自愈腿）：内容不可信的信号照样交给下一取数
    // ——绕过 HTTP 缓存取新字节（否则同一份坏字节可能再从浏览器缓存回来）。
    freshOnce.add(cacheKey);
    return false;
  }
  await dropEntry(cacheKey);
  freshOnce.add(cacheKey);
  return true;
}

/**
 * 事件失效（v1 §6.1）：引擎广播 `nf-cache-invalidate {path}` ⇒ 精确淘汰——
 * ① 主键恰为 `nf:<path>` 的条目；② `srcPath` 记录了该路径的条目（设备取件等
 * 间接键）。返回被淘汰键数（诊断读数）。
 * @param {string} path @returns {Promise<number>}
 */
export async function nfCacheInvalidatePath(path) {
  if (!path) return 0;
  loadIndex();
  /** @type {string[]} */
  const hits = [];
  const direct = 'nf:' + path;
  if (index.meta[direct]) hits.push(direct);
  for (const k of index.order) {
    const meta = index.meta[k];
    if (meta && meta.srcPath && meta.srcPath === path && !hits.includes(k)) hits.push(k);
  }
  for (const k of hits) await dropEntry(k);
  for (const k of hits) freshOnce.add(k);   // 内容已变 ⇒ 下一取数绕过 HTTP 缓存
  return hits.length;
}

/**
 * 顺带对账（v1 §6.1「取数时顺带比对」腿）：消费**本来就流动着**的元数据
 * （列目录条目 `[{path,size,mtimeMs}]`），与账本 version（`size:mtimeMs`）不一致 ⇒
 * 静默淘汰该条（下次打开按未命中走）。命中零取数纪律不受影响——本函数只在
 * 「其他原因到达服务端的往返」里被动消费数据，零新增请求。
 * @param {{ path: string, size: number, mtimeMs?: number }[]} entries
 * @returns {Promise<number>} 被淘汰键数（诊断读数）。
 */
export async function nfCacheReconcile(entries) {
  if (!Array.isArray(entries) || entries.length === 0) return 0;
  loadIndex();
  /** @type {string[]} */
  const hits = [];
  for (const e of entries) {
    if (!e || !e.path) continue;
    const k = 'nf:' + e.path;
    const meta = index.meta[k];
    if (!meta || !meta.ver) continue;
    const mtime = Number(e.mtimeMs) || 0;
    if (!mtime) continue; // 无 mtime 读数不比对（保守：宁可放过不可误杀）
    const current = `${Number(e.size) || 0}:${mtime}`;
    if (meta.ver !== current) hits.push(k);
  }
  for (const k of hits) await dropEntry(k);
  for (const k of hits) freshOnce.add(k);   // version 不符 ⇒ 内容已变，下一取数绕过 HTTP 缓存
  return hits.length;
}

/**
 * 读数面（测试/诊断 seam）：引擎面板、spec 断言用。
 * @returns {{ enabled: boolean, backend: 'caches'|'memory', entries: number, bytes: number,
 *   maxBytes: number, ttlMs: number, buckets: {local: number, device: number, server: number},
 *   bucketBudgets: {local: number, device: number, server: number} }}
 */
export function nfCacheStats() {
  loadIndex();
  const cfg = configNow();
  return {
    enabled: cfg.enabled,
    backend: backendAvailable() ? 'caches' : 'memory',
    entries: index.order.length,
    bytes: index.bytes,
    maxBytes: cfg.maxBytes,
    ttlMs: cfg.ttlMs,
    mediaTtlMs: cfg.mediaTtlMs,
    buckets: { local: bucketBytesMap.local || 0, device: bucketBytesMap.device || 0, server: bucketBytesMap.server || 0 },
    bucketBudgets: cfg.buckets,
  };
}

/** 清空索引 + 字节。用户入口 = 设置面板「清空文件缓存」键（M2 表5，v1 §6.4 建议
 *  项落地；consumer 唯 sidebar.js；spec seam 同用）。 */
export async function nfCacheReset() {
  loadIndex();
  const store = await cacheStore();
  for (const cid of Object.keys(index.contents)) {
    if (store) { try { await store.delete(dummyUrl(cid)); } catch { /* 逐条删 */ } }
  }
  index.order = [];
  index.meta = {};
  index.contents = {};
  index.bytes = 0;
  bucketBytesMap.local = 0; bucketBytesMap.device = 0; bucketBytesMap.server = 0;
  memoryBlobs.clear();
  saveIndex();
  if (typeof window !== 'undefined' && /** @type {any} */ (window).__CROSS_DEVICE_CACHE__?.privateFileCacheEnabled) {
    try {
      const lpc = await import('./localPrivateCache.js');
      await lpc.purgeActiveLocalCache();
    } catch { /* B 引擎未就绪时仍完成浏览器侧清空 */ }
  }
}

// ── canvas viewer 接账本（M2 · 设计 v1 §7 M1-2 本批落地）────────────────────
// 七个 viewer（image/pdf/docx/xlsx/pptx/epub/video）的既有取数形态 =
// `objectUrl || await ticketUrl(absPath)`：objectUrl 腿（字节已在手的附件/Pop 面）
// 原样；票据腿接账本——`nf:<absPath>` 命中零取数（blob URL 直渲染），未命中走
// **既有票据链**（动态 import nfTicket，URL 铸造不归账本）并 `nfCachePut` 入账。
// 第二次打开（新标签/刷新后重开）= 零取数直渲染。

/** paneEl → blob URL 登记表：tab 关闭（canvas-tab-closed 广播）后 pane 已断连 ⇒
 *  撤 URL（禁泄漏；attachmentPreview.js 同款事件，零 import——document 级监听）。
 *  同 pane 多 URL（重试/重渲）全登记，断连一并撤。 */
/** @type {Map<Element, Set<string>>} */
const viewerUrls = new Map();
let viewerRevokeBound = false;

/** 账本未命中的**在飞取数合流表**（二次加载清剿批 2026-10-24 · 作者令「网络腿
 *  重复取按账本单点治」的收尾单点）：同键并发未命中（同帧 N 面、pane 双开、
 *  预览+打开同拍）合流为**恰一次网络抓取**——首发起者铸票+取数+入账，后续
 *  调用 await 同一枚 promise 分得同一份字节（各铸各的 blob URL，不共享 URL）。
 *  settle 即摘（成功后账本已可命中；失败不粘表 ⇒ 下次调用重新起腿）。进度回调
 *  只服务发起者（onProgress 是诊断面，分身不接）。 */
/** @type {Map<string, Promise<Blob>>} 键 = 'nf:<absPath>' */
const viewerFetchInFlight = new Map();

/** 冷启动批④（2026-10-30）：**旧账本字节类型自愈** —— 修前流式拼接腿产出
 *  无 type 的 Blob，入账时 CacheStorage 以 application/octet-stream 落盘
 *  （跨会话存活）⇒ 升级后同版本键仍命中这些不可辨型 blob，<img> 对 SVG
 *  走严格 MIME 照旧拒渲。消费单点按扩展名补 MIME：空 type 与 octet-stream
 *  两形都兜（二者都**零类型信息**，窄白名单扩展名覆盖才改，其余原样透传）。
 *  新取数字节已在 fetchBlobWithProgress 注类型，此处是双保险。 */
const EXT_MIME = {
  svg: 'image/svg+xml', png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg',
  gif: 'image/gif', webp: 'image/webp', bmp: 'image/bmp', avif: 'image/avif',
  ico: 'image/x-icon', tif: 'image/tiff', tiff: 'image/tiff',
  mp4: 'video/mp4', webm: 'video/webm', mov: 'video/quicktime',
};
/** @param {Blob} blob @param {string} absPath @returns {Blob} */
function ensureBlobType(blob, absPath) {
  if (!blob || !absPath) return blob;
  const hasInfo = blob.type && blob.type !== 'application/octet-stream';
  if (hasInfo) return blob;
  const seg = absPath.slice(absPath.lastIndexOf('/') + 1);
  const dot = seg.lastIndexOf('.');
  if (dot <= 0) return blob;
  const mime = EXT_MIME[seg.slice(dot + 1).toLowerCase()];
  return mime ? new Blob([blob], { type: mime }) : blob;
}

/** 会话内已知的路径→整件 hash 读数（设备取件腿 fileContent 帧免费带回；viewer
 *  取数入账时作 cid——同内容跨设备/跨键只存一份字节，v1 §6.3）。 */
/** @type {Map<string, string>} 键 = 'nf:<absPath>' → hash16 */
const knownHashes = new Map();

/** 内容已变、下一次取数必须绕过 HTTP 缓存的键（按对象复用批 2026-11-18）。
 *  只有**内容变更信号**（引擎 `nf-cache-invalidate` / 列目录 version 对账不符）
 *  会入本集；TTL 过期与预算淘汰**不入**（字节没变 ⇒ 允许 HTTP 缓存复用）。 */
const freshOnce = new Set();

/**
 * 记一条路径的整件 hash（explorer.js `fileContent` 成功腿调用；会话级，无持久化）。
 * @param {string} absPath @param {string} hash16
 */
export function nfCacheNoteHash(absPath, hash16) {
  if (absPath && hash16 && typeof hash16 === 'string') knownHashes.set('nf:' + absPath, hash16.slice(0, 16));
}

function trackViewerUrl(pane, url) {
  let set = viewerUrls.get(pane);
  if (!set) { set = new Set(); viewerUrls.set(pane, set); }
  set.add(url);
  if (!viewerRevokeBound) {
    viewerRevokeBound = true;
    document.addEventListener('canvas-tab-closed', () => {
      for (const [paneEl, urls] of [...viewerUrls]) {
        if (!paneEl.isConnected) {
          viewerUrls.delete(paneEl);
          for (const u of urls) setTimeout(() => URL.revokeObjectURL(u), 1000);
        }
      }
    });
  }
  return url;
}

/**
 * 同步内存账本快路（0ms 秒开）：仅查会话内 `memoryBlobs`（不触 IndexedDB/CacheStorage，
 * 不发网络铸票），命中即返回同步创建的 `blob:` URL；未命中返回 `null`（回落 `nfViewerSource`）。
 * @param {{ absPath: ?string, objectUrl?: ?string, pane?: Element, width?: number, expectedCid?: string }} p
 * @returns {{ url: string, cached: boolean }|null}
 */
export function nfViewerSourceSync(p) {
  const { absPath, objectUrl, pane, width, expectedCid } = p || {};
  if (objectUrl) return { url: objectUrl, cached: false };
  if (!absPath || !configNow().enabled) return null;
  // 跨设备私有持久缓存开启时，禁止绕过 A 端核权直接同步回放旧字节（防撤权/删除闪旧件）
  if (typeof window !== 'undefined' && /** @type {any} */ (window).__CROSS_DEVICE_CACHE__?.privateFileCacheEnabled) {
    return null;
  }
  const wNum = Number(width);
  const previewW = Number.isFinite(wNum) && wNum > 0 ? Math.round(wNum) : 0;
  const cacheKey = 'nf:' + absPath + (previewW ? '@w' + previewW : '');
  loadIndex();
  const meta = index.meta[cacheKey];
  if (!meta) return null;
  const now = Date.now();
  const cfg = configNow();
  const ttlMs = hasContentFingerprint(meta, cacheKey) ? cfg.mediaTtlMs : cfg.ttlMs;
  if (now - meta.at >= ttlMs) return null;
  if (expectedCid && meta.contentCid !== expectedCid) return null;
  const mem = memoryBlobs.get(meta.cid);
  if (!mem) return null;
  touch(cacheKey, now);
  const typed = ensureBlobType(mem, absPath);
  const url = trackViewerUrl(pane || document.body, URL.createObjectURL(typed));
  return { url, cached: true };
}

/**
 * viewer 取数单点（**字节路由零新增**：票据腿仍走 `/api/nf-file?path&ticket`）。
 * @param {{ absPath: ?string, objectUrl: ?string, onProgress?: ((loaded: number, total: number) => void)|null, pane?: Element, width?: number }} p
 * @returns {Promise<{ url: string, cached: boolean }>} `url` = objectUrl（腿A 原样 /
 *   账本命中新建 / 票据腿取回新建）；`cached` = 本次是否走了账本字节（诊断读数）。
 */
export async function nfViewerSource(p) {
  const { absPath, objectUrl, onProgress, pane, width } = p || {};
  if (objectUrl) return { url: objectUrl, cached: false };
  if (!absPath) return { url: '', cached: false };
  // 预览腿（媒体加载慢批 2026-11-19 · 作者裁定 D5-A）：调用方给 `width` ⇒ 取
  // **缩略**（服务端 `/api/nf-obj/<cid>/<name>?w=<px>`；同 (cid,w) 第二次是浏览器
  // 缓存命中）。预览与原件是**两个不同的账本键**（`nf:<path>@w<w>` vs `nf:<path>`）：
  // 媒体脸只落预览字节，点开（灯箱/查看器不带 width）仍走原件键 ⇒ 首屏只取预览、
  // 点开才取原图，互不串味。`width` 缺席 = 逐字既有行为。
  const wNum = Number(width);
  const previewW = Number.isFinite(wNum) && wNum > 0 ? Math.round(wNum) : 0;
  const cacheKey = 'nf:' + absPath + (previewW ? '@w' + previewW : '');

  // ── P1 跨设备设备级持久缓存分支（开关开启时启用；关闭时零改动走原路径）────────
  if (typeof window !== 'undefined' && /** @type {any} */ (window).__CROSS_DEVICE_CACHE__?.privateFileCacheEnabled) {
    const lpc = await import('./localPrivateCache.js');
    const descRes = await lpc.describeAuthorityObjects([
      previewW ? { path: absPath, width: previewW } : { path: absPath },
    ]);
    if (!descRes.ok) {
      await dropEntry(cacheKey);
      const err = /** @type {Error & {status?: number}} */ (new Error('HTTP ' + (descRes.status || 503)));
      err.status = descRes.status || 503;
      throw err;
    }
    const item = descRes.items && descRes.items[0];
    if (!item || !item.allowed) {
      await dropEntry(cacheKey);
      const err = /** @type {Error & {status?: number, nfReason?: string}} */ (
        new Error('HTTP 403 (' + ((item && item.reason) || 'denied') + ')')
      );
      err.status = 403;
      err.nfReason = (item && item.reason) || 'denied';
      throw err;
    }
    // 已核权且版本已知：先查浏览器缓存（仅当 contentCid 与 sha256 均匹配当前权威版本才算命中）
    if (item.cid) {
      const browserHit = await nfCachedBlob(cacheKey, item.cid);
      if (browserHit) {
        const typed = ensureBlobType(browserHit, absPath);
        const url = trackViewerUrl(pane || document.body, URL.createObjectURL(typed));
        return { url, cached: true };
      }
    }
    // 浏览器未命中（如清除了站点数据）→ 跨标签合并锁内优先读 B 引擎持久盘，未命中再向 A 取并写入 B
    if (item.sha256) {
      const lockKey = `${item.authorityId}:${item.accountSub}:${item.resourceId}:${item.representation}:${item.sha256}`;
      const result = await lpc.withCrossTabObjectLock(lockKey, async () => {
        const bHit = await lpc.readObjectFromLocalEngine(item);
        if (bHit && bHit.blob) {
          void nfCachePut(cacheKey, bHit.blob, `${item.size}:${item.mtimeMs || 0}`, {
            hash: item.sha256.slice(0, 16),
            contentCid: item.cid || '',
            srcPath: absPath,
          });
          return { blob: bHit.blob, cached: true };
        }
        const nfTicket = await import('./nfTicket.js');
        const ticketedUrl = await nfTicket.contentAddressedUrl(
          absPath,
          previewW || undefined,
          { freshMeta: true }
        );
        const fetchUrl = (previewW ? null : await nfTicket.largeFileDirectUrl(absPath)) || ticketedUrl;
        const fetched = await fetchBlobWithProgress(fetchUrl, onProgress || null, { revalidate: true });
        await lpc.writeObjectToLocalEngine(item, fetched.blob);
        void nfCachePut(cacheKey, fetched.blob, fetched.version, {
          hash: item.sha256.slice(0, 16),
          contentCid: item.cid || nfTicket.cidOf(absPath) || '',
          srcPath: absPath,
        });
        return { blob: fetched.blob, cached: false };
      });
      const typed = ensureBlobType(result.blob, absPath);
      const url = trackViewerUrl(pane || document.body, URL.createObjectURL(typed));
      return { url, cached: result.cached };
    }
    // 超大件（sha256 为空）诚实降级走原票据/Range 路径
  }

  const nfTicket = await import('./nfTicket.js');
  let currentCid = nfTicket.cidOf(absPath);
  const fastHit = await nfCachedBlob(cacheKey, currentCid);
  if (fastHit) {
    const typed = ensureBlobType(fastHit, absPath);
    const url = trackViewerUrl(pane || document.body, URL.createObjectURL(typed));
    return { url, cached: true };
  }
  const ticketedUrl = await nfTicket.contentAddressedUrl(
    absPath,
    previewW || undefined,
    freshOnce.has(cacheKey) ? { freshMeta: true } : undefined
  );
  currentCid = nfTicket.cidOf(absPath);
  const hit = currentCid ? await nfCachedBlob(cacheKey, currentCid) : null;
  if (hit) {
    const typed = ensureBlobType(hit, absPath);
    const url = trackViewerUrl(pane || document.body, URL.createObjectURL(typed));
    return { url, cached: true };
  }
  let shared = viewerFetchInFlight.get(cacheKey);
  if (!shared) {
    shared = (async () => {
      // 预览腿**不**走大件 LAN 直传（那是整件直取的腿）：预览字节小，走近路无所得，
      // 且直传 URL 不带 `w` ⇒ 会把整件取回（正好是本腿要避免的）。
      let url = (previewW ? null : await nfTicket.largeFileDirectUrl(absPath)) || ticketedUrl;
      // ── 票链自愈 + 升级路径（Pop 图片 403 批 2026-10-24）────────────────────
      // 修前形态：取数腿 401/403 直抛「HTTP 403」进各 viewer 终态错误面板——无重试
      // 无提示升级路径（<img> onerror 腿的 reMint 自愈对本腿不可达：失败是 fetch
      // 抛出，不是元素 error 事件）。两个 403 源分治：
      //   · 网关形状（X-Nf-Reason 在场：invalid-ticket/expired/path-mismatch/
      //     credential-*）⇒ 重铸一票重试恰一次（T3 语义同 image.js）；确定性拒
      //     （credential-*）二次同败即终态，不成环。
      //   · relay 门形状（relayGate：中继平面凭据死）⇒ 重铸无意义（铸票同门被
      //     拒）⇒ 交 sessionGate 统一重认证伞（可见横幅 + 自愈 reload——两条
      //     已设计落点），不再静默死亡。
      let res = null;
      for (let attempt = 0; attempt < 2; attempt++) {
        try {
          // 按对象复用批：内容未变 ⇒ 允许浏览器 HTTP 缓存承接（同一 URL 的第二条腿
          // 零网络）；本键刚被判「内容已变/坏字节」（freshOnce）⇒ 本次强制取新字节。
          res = await fetchBlobWithProgress(url, onProgress || null, { revalidate: freshOnce.has(cacheKey) });
          break;
        } catch (e) {
          const status = e && /** @type {any} */ (e).status;
          if (attempt === 0 && (status === 401 || status === 403)) {
            if (/** @type {any} */ (e).relayGate) {
              try {
                const sg = await import('./sessionGate.js');
                sg.noteAuthRejected('nf-file');
              } catch (e2) { /* 伞缺席：仍落下方错误面 */ }
              throw e;
            }
            const fresh = await nfTicket.reMint(absPath);
            currentCid = nfTicket.cidOf(absPath) || currentCid;
            if (fresh && fresh !== url && /[?&]ticket=/.test(fresh)) {
              url = fresh;
              continue;
            }
          }
          throw e;
        }
      }
      if (!res) throw new Error('nfViewerSource: fetch failed');
      freshOnce.delete(cacheKey);   // 新字节已到手 ⇒ 复用面重新放行
      // 入账带 hash（设备取件腿已知时）+ contentCid（内容变更校验）+ srcPath（事件失效/对账的路径锚）。
      void nfCachePut(cacheKey, res.blob, res.version, {
        hash: knownHashes.get(cacheKey) || '',
        contentCid: currentCid,
        srcPath: absPath,
      });
      return res.blob;
    })();
    viewerFetchInFlight.set(cacheKey, shared);
    const settle = () => { if (viewerFetchInFlight.get(cacheKey) === shared) viewerFetchInFlight.delete(cacheKey); };
    shared.then(settle, settle);
  }
  const blob = await shared;
  const typed = ensureBlobType(blob, absPath);
  const url = trackViewerUrl(pane || document.body, URL.createObjectURL(typed));
  return { url, cached: false };
}

/**
 * viewer URL 简形（七个 viewer 的 `objectUrl || await ticketUrl(absPath)` 直换形态；
 * 语义 = [[nfViewerSource]] 只取 url）。`maxBytes` 在场且声明尺寸超限 ⇒ 不走账本
 * （保持票据 URL 流式/Range 原状——视频 seek 依赖 Range，大件整收是 UX 回归；
 * 阈值 64 MiB 与 96MiB device 桶/128MiB local 桶留距，超预算本也不可缓存）。
 * `onProgress` 原样透传 [[nfViewerSource]]（#815 收口批：pptx 大件取数进度读数；
 * objectUrl 腿/账本命中不触发——字节已在本地，无可报）。
 * @param {{ absPath: ?string, objectUrl: ?string, onProgress?: ((loaded: number, total: number) => void)|null, pane?: Element, size?: number, maxBytes?: number, width?: number }} p
 * @returns {Promise<string>}
 */
export async function nfViewerUrl(p) {
  const sizeOk = !p.size || !p.maxBytes || p.size <= p.maxBytes;
  const src = sizeOk
    ? await nfViewerSource(p)
    : { url: p.objectUrl || await (await import('./nfTicket.js')).ticketUrl(/** @type {string} */ (p.absPath)), cached: false };
  return src.url;
}

// ── 历史页指纹账（M2 · 设计 v2 §3.1 ② 键族扩展）────────────────────────────
// `hist:<sessionId>` → 最近一次 historyPage 帧的页指纹 `{total, offset, pageLen,
// last, lastAt, at}`。**只存键不存渲染**（载荷小——文本页不入 256MiB 字节预算，决策
// 记录在案防过度设计，v2 §3.1 ② 原注）；「本地先行渲染」的渲染语义 = 设计件开放
// 问题 Q18（候作者裁），本账只提供重连/翻页「同页否」的对账基础。LRU 上限 40 会话。

const HIST_FP_KEY = 'nfHistoryFingerprintsV1';
const HIST_FP_CAP = 40;

/** @returns {{ fps: Record<string, any>, order: string[] }} */
function loadHistFps() {
  try {
    const raw = localStorage.getItem(deviceScopedKey(HIST_FP_KEY));
    if (raw) {
      const parsed = JSON.parse(raw);
      if (parsed && parsed.fps && Array.isArray(parsed.order)) return parsed;
    }
  } catch { /* 损坏 = 空账起步 */ }
  return { fps: {}, order: [] };
}

/**
 * 记一帧页指纹（main.js `historyPage` 订阅点调用；失败不响——读数面纪律）。
 * @param {string} sessionId @param {any} fp
 */
export function noteHistoryFingerprint(sessionId, fp) {
  if (!sessionId || !fp || typeof fp !== 'object') return;
  const { fps, order } = loadHistFps();
  const i = order.indexOf(sessionId);
  if (i >= 0) order.splice(i, 1);
  order.push(sessionId);
  while (order.length > HIST_FP_CAP) {
    const evict = order.shift();
    if (evict) delete fps[evict];
  }
  fps[sessionId] = { total: fp.total || 0, offset: fp.offset || 0, pageLen: fp.pageLen || 0, last: fp.last ?? -1, lastAt: fp.lastAt || 0, at: Date.now() };
  try { localStorage.setItem(deviceScopedKey(HIST_FP_KEY), JSON.stringify({ fps, order })); } catch { /* 配额：账不落盘，会话内仍有效 */ }
}

/**
 * 读一帧页指纹（重连/翻页对账用；本批消费方 = spec + 后续 Q18 裁定后的本地先行腿）。
 * @param {string} sessionId @returns {any|null}
 */
export function getHistoryFingerprint(sessionId) {
  const { fps } = loadHistFps();
  return fps[sessionId] || null;
}

// ── 过载退避重试（#750 · nf-file 媒体面高载 503 硬失败批）─────────────────────
// 作者实测（2026-10-22 18:52，五 JVM 并行构建压载）：文档里点图报
// 「Failed to render: HTTP 503」——网关文件腿过载时上游回裸 503（同源旁证
// 18:42 relay uplink inbox full），本函数直抛 `HTTP 503` 进 viewer 终态错误，
// 用户唯一出路是刷新整页。本批给取数腿补**过载退避语义**（服务端对偶腿 =
// NfServeGate 的 429 + Retry-After）：
//   · 429/503 = 可重试的过载信号（非确定性失败）⇒ 按 Retry-After（缺席/非法 =
//     缺省 1s）短退避后**恰一次**重试；
//   · 第二败即定局（照旧抛 `HTTP <status>` 进各 viewer 既有失败面）；
//   · 其余状态码照旧直抛（4xx = 确定性失败，重试无意义）。
// 🔴 红线（零超时设计）：Retry-After 是服务端建议的等待时长（恒定钳在
// [0.5s, 5s]），不是任何 deadline/超时判据；重试恰一次，不成环不成闸。
const OVERLOAD_RETRY_STATUSES = new Set([429, 503]);
const OVERLOAD_RETRY_DEFAULT_MS = 1000;
const OVERLOAD_RETRY_MIN_MS = 500;
const OVERLOAD_RETRY_MAX_MS = 5000;

/** Retry-After 头 → 等待毫秒（只认非负整数秒；缺席/非法 = 缺省 1s；钳位见上）。 */
function overloadRetryDelayMs(resp) {
  const raw = Number(resp.headers.get('Retry-After'));
  const ms = Number.isFinite(raw) && raw >= 0 ? raw * 1000 : OVERLOAD_RETRY_DEFAULT_MS;
  return Math.min(Math.max(ms, OVERLOAD_RETRY_MIN_MS), OVERLOAD_RETRY_MAX_MS);
}

/**
 * 流式取数器（**字节路由由调用方给定**——既有票据路/鉴权路 URL，禁第三条路）：
 * 边收边报进度（`onProgress(loaded, total)`；`total` 来自 Content-Length，
 * 缺席 = 0 ⇒ 调用方转不定态转圈）。失败抛错（status 挂在 error.status 上），
 * 调用方出**可见**失败态（档3 可见面，禁静默）。过载面例外：429/503 在抛出前
 * 恰一次短退避重试（见上方块注释）。
 *
 * 返回 `version` = `size:mtimeMs`（Last-Modified 头可得时；不可得 = `size:0`）——
 * 档2 条目的版本读数（`nfCacheReconcile` 对账用；命中判据见上「TTL」）。
 *
 * 按对象复用批（2026-11-18 · 作者令逐字：「我们这些网络数据传输 能不能也是按对象
 * 传输这样 文件存储复用 也是按对象来 这样 加载过的内容 不会重复加载」）：
 * 本取数腿此前恒 `cache:'no-store'` —— 账本**自己**的复用面不受影响（命中根本不
 * 发请求），但它把**浏览器 HTTP 缓存**整条关掉，于是**同一对象经另一条腿**已经
 * 在页里落过地（Card/iframe 的裸 `<img src="/api/nf-file?…&ticket=…">` 直显、
 * `<video>` 自身加载、新标签页导航）时，账本腿仍会**整件重下**。而服务端本就为
 * 「重复消费」发了确定性缓存头（`NfFileRoutes.NfCacheControl = "private,
 * max-age=300"` + ETag + Last-Modified；`StaticRoutes` 的 `/uploads/` 同值）——
 * 两边口径此前是矛盾的。
 * 现在：默认走浏览器缓存（`cache:'default'`）⇒ 同一 URL 的第二条腿零字节、零请求；
 * **内容真的变了**（引擎 `nf-cache-invalidate` 广播 / 列目录对账发现 version 不符）
 * 的那一次取数改 `cache:'no-store'` 强制取新字节（`revalidate` 入参，见下方
 * `freshOnce`），失效语义不降档。陈旧上界 = 服务端自己标的 `max-age=300`（5 分钟），
 * 远低于票据 TTL（默认 1800s），且与任何普通 `<img src>` 消费同一份策略。
 * @param {string} url
 * @param {((loaded: number, total: number) => void)|null} [onProgress]
 * @param {{ revalidate?: boolean, signal?: AbortSignal }} [opts] revalidate=true ⇒ 本次强制绕过 HTTP
 *   缓存（`cache: 'no-store'`，缺省 'default'）；`signal`（pop-optimistic-canvas 批
 *   2026-11-18）：关页签 / 超时腿据此**真 abort** 在飞取件（不许后台继续下）。
 *   两个开关各自缺席 = 逐字现状。落队并集口径（作者裁 2026-11-19）：两腿同一条
 *   fetch —— 不许第二份取件实现。
 * @returns {Promise<{blob: Blob, total: number, lastModified: string, version: string}>}
 */
export async function fetchBlobWithProgress(url, onProgress, opts) {
  const o = opts || {};
  const cacheMode = o.revalidate ? 'no-store' : 'default';
  const signal = o.signal ? o.signal : undefined;
  const send = () => fetch(url, { credentials: 'same-origin', cache: cacheMode, signal });
  let resp = await send();
  // #750：过载腿（429/503）退避后恰一次重试。失败 body 先 cancel 归还连接，
  // 再按 Retry-After 等一拍——等待时长是服务端建议，不是本端测时。
  if (!resp.ok && OVERLOAD_RETRY_STATUSES.has(resp.status)) {
    const delayMs = overloadRetryDelayMs(resp);
    try { if (resp.body) await resp.body.cancel(); } catch { /* 已断的 body 不必收拾 */ }
    await new Promise((r) => setTimeout(r, delayMs));
    resp = await send();
  }
  if (!resp.ok) {
    const err = /** @type {Error & {status?: number, nfReason?: string, relayGate?: boolean}} */ (new Error('HTTP ' + resp.status));
    err.status = resp.status;
    let reason = '';
    let jsonish = false;
    try { reason = resp.headers.get('X-Nf-Reason') || ''; } catch (e) { /* 无头面：只留裸 status */ }
    try { jsonish = /json/i.test(resp.headers.get('Content-Type') || ''); } catch (e) { /* 同上 */ }
    err.nfReason = reason;
    // relay ingress 拒答形状（link-server require_user，Pop 图片 403 批 2026-10-24）：
    // 403/401 + JSON 体 + 无 X-Nf-Reason。网关全出向 401/403 一律 text/plain 且
    // verdict/票拒带 X-Nf-Reason——两种形状机械可分：relayGate = 中继平面凭据死
    // （重铸票无意义，铸票过同一道门），调用面据此升级可见（sessionGate 伞），
    // 而不是落成「Failed to render: HTTP 403」死文案。
    err.relayGate = (resp.status === 401 || resp.status === 403) && !reason && jsonish;
    if (reason) err.message = 'HTTP ' + resp.status + ' (' + reason + ')';
    throw err;
  }
  const lastModified = resp.headers.get('Last-Modified') || '';
  const lmMs = Date.parse(lastModified) || 0; // HTTP-date → epoch ms（对账口径与列目录 mtime 同轴）
  // 冷启动批④（2026-10-30 作者实证：聊天搜索里 SVG 附件缩略图渲染失败出「?」
  // 占位 —— pelican-bike.svg 案）：流式拼接腿**必须**把响应 Content-Type 注进
  // Blob —— 修前 `new Blob(chunks)` 无 type，object URL 以 text/plain 出件，
  // <img> 对 SVG 走严格 MIME（image/svg+xml 才渲染）⇒ 整链必败。非流式腿
  // `resp.blob()` 自带类型，天然免疫。
  const mimeType = (resp.headers.get('Content-Type') || '').split(';')[0].trim();
  const lenHeader = Number(resp.headers.get('Content-Length'));
  const total = Number.isFinite(lenHeader) && lenHeader > 0 ? lenHeader : 0;
  /** @type {Blob} */
  let blob;
  if (resp.body && typeof resp.body.getReader === 'function') {
    const reader = resp.body.getReader();
    /** @type {Uint8Array[]} */
    const chunks = [];
    let loaded = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value && value.length) { chunks.push(value); loaded += value.length; }
      if (onProgress) onProgress(loaded, total);
    }
    blob = new Blob(/** @type {BlobPart[]} */ (chunks), mimeType ? { type: mimeType } : undefined);
  } else {
    blob = await resp.blob(); // 无流式 body 的引擎：整收（进度退化为一次 100%）
    if (onProgress) onProgress(blob.size, blob.size || total);
  }
  const finalTotal = total || blob.size;
  return { blob, total: finalTotal, lastModified, version: finalTotal + ':' + lmMs };
}
