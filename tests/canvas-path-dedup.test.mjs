import test from 'node:test';
import assert from 'node:assert/strict';

import {
  normalizeWindowsPath,
  normalizePosixPath,
  canonicalFileKey,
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
  assert.equal(k1, k4);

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
});
