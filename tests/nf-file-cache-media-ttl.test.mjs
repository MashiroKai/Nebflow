// nf-file-cache-media-ttl.test.mjs — 媒体 TTL 分档的**可判红**单测（应用级前端缓存与
// 设备分级实施批 2026-12-05 · 作者令「缓存要做」）。
//
// 判据（三条，逐条对「TTL 放宽到 14 天」与「stale 风险」同时成立）：
//   ① 带内容指纹（contentCid）的条目：时间推进 1 天后**仍命中**（= 放宽真的生效）；
//   ② 指纹缺席的条目：时间推进 1 天后**未命中**（= 无边界的放宽，旧 30 分钟语义
//      对「无法验证内容是否已变」的条目原样保留）；
//   ③ 内容指纹变了的同键条目：**当场未命中**（= 覆盖写不会读到 14 天前的旧图；
//      与 TTL 长短无关）。
// 另断言容量桶预算未被本批改动（256 MiB 硬顶 + 128/96/32 分桶）。
//
// 运行（无需浏览器：模块只要 localStorage 桩；`caches` 缺席 ⇒ 内存退化面）：
//   node --test tests/nf-file-cache-media-ttl.test.mjs
// 对**改前**模块跑同一份用例即为红读数：
//   git show feat/base:src/main/resources/web/js/nfFileCache.js > /tmp/nfFileCache.base.js
//   NF_CACHE_MODULE=/tmp/nfFileCache.base.js node --test tests/nf-file-cache-media-ttl.test.mjs

import test from 'node:test';
import assert from 'node:assert/strict';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { dirname, resolve as resolvePath } from 'node:path';

const HERE = dirname(fileURLToPath(import.meta.url));
const DEFAULT_MODULE = resolvePath(HERE, '..', 'src', 'main', 'resources', 'web', 'js', 'nfFileCache.js');
const MODULE = process.env.NF_CACHE_MODULE ? resolvePath(process.env.NF_CACHE_MODULE) : DEFAULT_MODULE;

/** localStorage 桩（模块的索引面）；`caches` 故意缺席 ⇒ 会话级内存退化面。 */
function installDom() {
  const store = new Map();
  globalThis.localStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: (k) => store.delete(k),
    clear: () => store.clear(),
  };
  globalThis.window = globalThis;
  return store;
}

const DAY = 24 * 60 * 60 * 1000;

/** 每条用例独立模块实例（模块级 index 缓存），并控时。 */
async function freshModule() {
  installDom();
  const url = `${pathToFileURL(MODULE).href}?t=${Math.random().toString(36).slice(2)}`;
  return import(url);
}

test('① 有内容指纹的媒体条目：1 天后仍命中（14 天档生效）', async () => {
  const m = await freshModule();
  const realNow = Date.now;
  try {
    const t0 = realNow();
    let now = t0;
    Date.now = () => now;
    await m.nfCachePut('nf:/media/a.png', new Blob(['png-bytes']), '9:9', { contentCid: 'cid-aaa', srcPath: '/media/a.png' });
    now = t0 + DAY; // 推进 1 天（30 分钟档早已过期；14 天档仍在窗内）
    const hit = await m.nfCachedBlob('nf:/media/a.png', 'cid-aaa');
    assert.ok(hit, '带内容指纹的条目在 1 天后必须命中（TTL 已放宽到 14 天）');
  } finally {
    Date.now = realNow;
  }
});

test('② 无指纹条目：1 天后未命中（旧 30 分钟语义保留）', async () => {
  const m = await freshModule();
  const realNow = Date.now;
  try {
    const t0 = realNow();
    let now = t0;
    Date.now = () => now;
    // 无 hash / 无 contentCid ⇒ cid = 取数键（无指纹）
    await m.nfCachePut('nf:/media/plain.bin', new Blob(['plain']), '1:1');
    now = t0 + DAY;
    const hit = await m.nfCachedBlob('nf:/media/plain.bin');
    assert.equal(hit, null, '无指纹条目超过 30 分钟必须过期（不许被 14 天档顺带放宽）');
  } finally {
    Date.now = realNow;
  }
});

test('③ 同键内容指纹变了：当场未命中（覆盖写不出旧字节）', async () => {
  const m = await freshModule();
  const realNow = Date.now;
  try {
    const t0 = realNow();
    let now = t0;
    Date.now = () => now;
    await m.nfCachePut('nf:/media/b.png', new Blob(['v1']), '1:1', { contentCid: 'cid-v1' });
    now = t0 + 1000;
    const stale = await m.nfCachedBlob('nf:/media/b.png', 'cid-v2'); // 同路径内容已换
    assert.equal(stale, null, 'cid 不符必须判未命中并淘汰（长 TTL 不构成陈旧来源）');
  } finally {
    Date.now = realNow;
  }
});

test('④ 容量桶预算未被本批改动（256 MiB 硬顶 / 128·96·32 MiB 分桶）', async () => {
  const m = await freshModule();
  const stats = m.nfCacheStats();
  assert.equal(stats.maxBytes, 256 * 1024 * 1024);
  assert.deepEqual(stats.bucketBudgets, {
    local: 128 * 1024 * 1024,
    device: 96 * 1024 * 1024,
    server: 32 * 1024 * 1024,
  });
});
