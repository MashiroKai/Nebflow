// pop-favorite-star.test.mjs — Pop 交付行 footer 星标收藏（pop-favorite-star 批 2026-12-01）。
// 纯逻辑面：item → 收藏条目映射（popFavoriteTargets）与 全/缺 收藏裁定
// （favoritePlanOfItems）。node --test 直跑；popFavoriteStar.js 的相对导入按
// data:URL 桩替换（装置同 chat-meta-footer-plan.test.mjs——纯函数零 DOM）。
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';

async function loadModule() {
  const file = new URL('../../src/main/resources/web/js/popFavoriteStar.js', import.meta.url);
  const source = await readFile(file, 'utf8');
  // 桩：core 的 isFavorited（本测试只测本模块的裁定逻辑，不测 core 的键归一）、
  // i18n、canvasFavorites 的 IO 面（按钮构建/点击腿由全壳规格覆盖）。
  const stubs = [
    "const isFavorited = (list, path) => Array.isArray(list) && list.some((e) => e && e.path === path);",
    "const isFavoritePath = (p) => false;",
    "const toggleFavoritePath = (item) => true;",
    "const FAVORITES_CHANGE_EVENT = 'nebflow-favorites-change';",
    "const onFavoritesChange = (fn) => () => {};",
    "const t = (k) => k;",
  ].join('\n');
  const stripped = source.replace(/^import [^;]+ from '\.\/[^']+';.*$/gm, '');
  return import('data:text/javascript,' + encodeURIComponent(stubs + '\n' + stripped));
}

const FILE_ITEM = { kind: 'file', name: '报告.md', path: 'D:\\popdemo\\交付\\报告.md', ext: 'md', size: 1024 };
const IMG_A = { kind: 'image', name: 'a.png', path: 'D:\\popdemo\\图\\a.png', ext: 'png', size: 2048 };
const IMG_B = { kind: 'image', name: 'b.png', path: 'D:\\popdemo\\图\\b.png', ext: 'png', size: 2048 };

test('映射：文件 item → {path, title=name}', async () => {
  const { popFavoriteTargets } = await loadModule();
  assert.deepEqual(popFavoriteTargets([FILE_ITEM]), [{ path: FILE_ITEM.path, title: '报告.md' }]);
});

test('映射：无 name 的 item 回落 basename（正反斜杠都认）', async () => {
  const { popFavoriteTargets } = await loadModule();
  const t = popFavoriteTargets([{ kind: 'file', path: '/w/dir/notes.md' }]);
  assert.deepEqual(t, [{ path: '/w/dir/notes.md', title: 'notes.md' }]);
  const t2 = popFavoriteTargets([{ kind: 'file', path: 'D:\\w\\dir\\clip.mp4' }]);
  assert.deepEqual(t2, [{ path: 'D:\\w\\dir\\clip.mp4', title: 'clip.mp4' }]);
});

test('映射：无 path 的 item 丢弃（防御；buildPopArtifactRow 本已过滤）', async () => {
  const { popFavoriteTargets } = await loadModule();
  assert.deepEqual(popFavoriteTargets([{ kind: 'file', name: 'x' }, null]), []);
});

test('映射：跨机件存持久 pickup 路径（不存一次性 ticket；device/remotePath 不入收藏身份）', async () => {
  const { popFavoriteTargets } = await loadModule();
  const remote = { kind: 'image', name: 'pic.png', path: 'C:\\pickups\\h1\\pic.png', device: 'Mac', remotePath: '/Users/m/pic.png' };
  assert.deepEqual(popFavoriteTargets([remote]), [{ path: 'C:\\pickups\\h1\\pic.png', title: 'pic.png' }]);
});

test('映射：同 path 重复 item 只出一条目标（去重在目标层收口）', async () => {
  const { popFavoriteTargets } = await loadModule();
  const t = popFavoriteTargets([IMG_A, { ...IMG_A }]);
  assert.equal(t.length, 1);
});

test('裁定：空收藏表 ⇒ 全部缺失（all=false）', async () => {
  const { favoritePlanOfItems, popFavoriteTargets } = await loadModule();
  const plan = favoritePlanOfItems([], popFavoriteTargets([FILE_ITEM, IMG_A, IMG_B]));
  assert.equal(plan.all, false);
  assert.equal(plan.missing.length, 3);
});

test('裁定：全收藏 ⇒ all=true、missing 空', async () => {
  const { favoritePlanOfItems, popFavoriteTargets } = await loadModule();
  const list = popFavoriteTargets([FILE_ITEM, IMG_A, IMG_B]).map((e) => ({ ...e, savedAt: 1 }));
  const plan = favoritePlanOfItems(list, popFavoriteTargets([FILE_ITEM, IMG_A, IMG_B]));
  assert.equal(plan.all, true);
  assert.deepEqual(plan.missing, []);
});

test('裁定：部分收藏 ⇒ missing 只含缺的（星不亮，点击补齐）', async () => {
  const { favoritePlanOfItems, popFavoriteTargets } = await loadModule();
  const list = [{ path: IMG_A.path, title: 'a.png', savedAt: 1 }];
  const plan = favoritePlanOfItems(list, popFavoriteTargets([FILE_ITEM, IMG_A, IMG_B]));
  assert.equal(plan.all, false);
  assert.deepEqual(plan.missing.map((e) => e.path), [FILE_ITEM.path, IMG_B.path]);
});
