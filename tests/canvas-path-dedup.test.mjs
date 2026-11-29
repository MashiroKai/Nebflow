import test from 'node:test';
import assert from 'node:assert/strict';

import {
  normalizeWindowsPath,
  normalizePosixPath,
  canonicalFileKey,
  hasAmbiguousDotSegments,
} from '../src/main/resources/web/js/canvasPath.js';
import {
  basenameOf,
  normalizeList,
  isFavorited,
  addFavorite,
  removeFavorite,
} from '../src/main/resources/web/js/canvasFavoritesCore.js';

test('normalizeWindowsPath canonicalizes drive case, slashes, dot segments, and extended prefixes', () => {
  const expected = 'd:/stand/stand/alpha.md';
  assert.equal(normalizeWindowsPath('D:\\stand\\stand\\alpha.md'), expected);
  assert.equal(normalizeWindowsPath('d:/stand/stand/alpha.md'), expected);
  assert.equal(normalizeWindowsPath('D:/stand/stand/./sub/../alpha.md'), expected);
  assert.equal(normalizeWindowsPath('\\\\?\\D:\\stand\\stand\\alpha.md'), expected);
  assert.equal(normalizeWindowsPath('//?/D:/stand/stand/alpha.md'), expected);
  assert.equal(normalizeWindowsPath('//?/d:/stand/stand/sub/../alpha.md'), expected);
});

test('normalizeWindowsPath handles UNC and extended UNC paths', () => {
  assert.equal(normalizeWindowsPath('\\\\Server\\Share\\dir\\file.md'), '//server/share/dir/file.md');
  assert.equal(normalizeWindowsPath('\\\\?\\UNC\\Server\\Share\\dir\\..\\file.md'), '//server/share/file.md');
  assert.equal(normalizeWindowsPath('//?/UNC/Server/Share/dir/file.md'), '//server/share/dir/file.md');
});

test('normalizeWindowsPath rejects POSIX, relative, and tilde paths', () => {
  assert.equal(normalizeWindowsPath('/Users/kaiyu/Alpha.md'), null);
  assert.equal(normalizeWindowsPath('alpha.md'), null);
  assert.equal(normalizeWindowsPath('~/alpha.md'), null);
});

test('normalizePosixPath preserves case and rejects extended Windows prefix', () => {
  assert.equal(normalizePosixPath('/Users/kaiyu/Alpha.md'), '/Users/kaiyu/Alpha.md');
  assert.equal(normalizePosixPath('/Users/kaiyu/./sub/../Alpha.md'), '/Users/kaiyu/Alpha.md');
  assert.notEqual(
    normalizePosixPath('/Users/kaiyu/Alpha.md'),
    normalizePosixPath('/Users/kaiyu/alpha.md'),
  );
  assert.equal(normalizePosixPath('//?/D:/stand/alpha.md'), null);
});

test('canonicalFileKey groups same Windows file and separates distinct dirs, devices, and POSIX case', () => {
  const k1 = canonicalFileKey('D:\\stand\\stand\\alpha.md');
  const k2 = canonicalFileKey('d:/stand/stand/alpha.md');
  const k3 = canonicalFileKey('//?/D:/stand/stand/alpha.md');
  const k4 = canonicalFileKey('\\\\?\\D:\\stand\\stand\\sub\\..\\alpha.md');
  assert.ok(k1);
  assert.equal(k1, k2);
  assert.equal(k1, k3);
  // 边界修复后：含 `..` 点段的拼写不再有可信身份键 —— 不得与折叠目标合并
  // （#3380 复验 Junction 反例；此前该断言错误地要求 k4 === k1）。
  assert.equal(k4, '');

  // Negative 1: same basename in different directory
  assert.notEqual(k1, canonicalFileKey('D:\\stand\\stand\\sub\\alpha.md'));

  // Negative 2: different device
  assert.notEqual(
    canonicalFileKey('/Users/kaiyu/alpha.md', 'MacBook-1'),
    canonicalFileKey('/Users/kaiyu/alpha.md', 'MacBook-2'),
  );
  assert.notEqual(
    canonicalFileKey('D:\\stand\\alpha.md', ''),
    canonicalFileKey('D:\\stand\\alpha.md', 'DESKTOP-OTHER'),
  );

  // Negative 3: remote POSIX case sensitivity
  assert.notEqual(
    canonicalFileKey('/Users/kaiyu/Alpha.md', 'MacBook-1'),
    canonicalFileKey('/Users/kaiyu/alpha.md', 'MacBook-1'),
  );

  // Negative 4: relative or empty paths never collide
  assert.equal(canonicalFileKey('alpha.md'), '');
  assert.equal(canonicalFileKey('~/alpha.md'), '');
  assert.equal(canonicalFileKey(''), '');
});

test('junction boundary: dot-segment spellings carry no trusted identity and never merge with their fold target', () => {
  // Synthetic junction counterexample (#3380 复验): ws/sub/junc -> other/sub.
  // `ws\sub\junc\..\alpha.md` lexically folds to `ws/sub/alpha.md`, but a
  // reparse point in the folded-away segment may resolve the spelling to a
  // DIFFERENT file via actual reads on some devices/platforms.
  const kPlain = canonicalFileKey('D:\\ws\\sub\\alpha.md');
  assert.ok(kPlain);
  for (const ambiguous of [
    'D:\\ws\\sub\\junc\\..\\alpha.md',
    'D:/ws/sub/junc/../alpha.md',
    '//?/D:/ws/sub/junc/../alpha.md',
    'D:\\ws\\sub\\.\\alpha.md',
    'D:\\ws\\sub\\junc\\x\\..\\alpha.md',
    '\\\\?\\UNC\\Server\\Share\\dir\\..\\file.md',
    '/Users/kaiyu/./sub/../Alpha.md',
    'D:\\ws\\sub\\alpha.md\\..',
  ]) {
    assert.equal(hasAmbiguousDotSegments(ambiguous), true, ambiguous);
    assert.equal(canonicalFileKey(ambiguous), '', ambiguous);
    assert.notEqual(canonicalFileKey(ambiguous), kPlain, ambiguous);
  }
  // Traversal spelling WITHOUT cross-`..` fold keeps its own distinct key:
  // `junc\alpha.md` goes through the junction and must never equal the plain
  // sibling's key.
  const kTraverse = canonicalFileKey('D:\\ws\\sub\\junc\\alpha.md');
  assert.ok(kTraverse);
  assert.notEqual(kTraverse, kPlain);
  // Plain, verified-safe variants (no dot segments, same device) still fold.
  assert.equal(hasAmbiguousDotSegments('D:\\ws\\sub\\alpha.md'), false);
  assert.equal(canonicalFileKey('//?/D:/ws/sub/alpha.md'), kPlain);
  assert.equal(canonicalFileKey('d:/ws/sub/ALPHA.md'), kPlain);
});

test('canvasFavoritesCore supports Windows paths and deduplicates path variants', () => {
  assert.equal(basenameOf('D:\\stand\\alpha.md'), 'alpha.md');
  const list = addFavorite([], { path: 'D:\\stand\\alpha.md', title: 'alpha.md' }, 100);
  assert.equal(list.length, 1);
  assert.equal(isFavorited(list, 'd:/stand/alpha.md'), true);
  assert.equal(isFavorited(list, '//?/D:/stand/alpha.md'), true);

  const updated = addFavorite(list, { path: 'd:/stand/alpha.md', title: 'alpha.md' }, 200);
  assert.equal(updated.length, 1);
  assert.equal(updated[0].savedAt, 100);

  const normalized = normalizeList([
    { path: 'D:\\stand\\alpha.md', title: 'alpha.md', savedAt: 10 },
    { path: 'd:/stand/alpha.md', title: 'alpha.md', savedAt: 20 },
  ]);
  assert.equal(normalized.length, 1);

  assert.equal(removeFavorite(list, 'd:/stand/alpha.md').length, 0);

  // 边界修复后收藏行为保持不变：点段歧义路径在收藏层退回纯词法键
  //（收藏只做列表去重，不复用标签或内容 —— 与页签/内容身份层区分）。
  const dotList = addFavorite([], { path: 'D:\\ws\\sub\\junc\\..\\alpha.md', title: 'alpha.md' }, 300);
  assert.equal(dotList.length, 1);
  assert.equal(isFavorited(dotList, 'D:/ws/sub/alpha.md'), true);
  const dotUpdated = addFavorite(dotList, { path: 'D:/ws/sub/alpha.md', title: 'alpha.md' }, 400);
  assert.equal(dotUpdated.length, 1);
  assert.equal(dotUpdated[0].savedAt, 300);
});
