import test from 'node:test';
import assert from 'node:assert/strict';
import { normalizeWorkspacePath, matchProjectByPath } from '../src/main/resources/web/js/canvasPath.js';

const PROJECTS = [
  { name: 'stand', workspace: 'D:\\stand\\stand', mounted: true },
  { name: 'stand-sub', workspace: 'D:\\stand\\stand\\plugins\\visual-report', mounted: true },
  { name: 'alpha', workspace: '/Users/kai/alpha/', mounted: true },
  { name: 'archived-proj', workspace: 'D:\\old\\archived', archived: true },
  { name: 'unmounted-proj', workspace: 'D:\\old\\unmounted', mounted: false },
];

test('normalizeWorkspacePath handles Windows, extended, POSIX, and trailing slashes', () => {
  assert.equal(normalizeWorkspacePath('D:\\stand\\stand\\'), 'd:/stand/stand');
  assert.equal(normalizeWorkspacePath('\\\\?\\D:\\stand\\stand\\src\\'), 'd:/stand/stand/src');
  assert.equal(normalizeWorkspacePath('/Users/kai/alpha/'), '/Users/kai/alpha');
  assert.equal(normalizeWorkspacePath('/'), '/');
  assert.equal(normalizeWorkspacePath(''), '');
});

test('matchProjectByPath matches Windows paths case-insensitively and across slashes', () => {
  assert.equal(matchProjectByPath('d:/STAND/stand/src/App.js', PROJECTS), 'stand');
  assert.equal(matchProjectByPath('D:\\stand\\stand\\.stand\\worktrees\\wt1\\README.md', PROJECTS), 'stand');
  assert.equal(matchProjectByPath('\\\\?\\D:\\stand\\stand\\index.html', PROJECTS), 'stand');
});

test('matchProjectByPath prefers longest matching nested workspace prefix', () => {
  assert.equal(
    matchProjectByPath('D:\\stand\\stand\\plugins\\visual-report\\README.md', PROJECTS),
    'stand-sub',
  );
});

test('matchProjectByPath enforces path segment boundaries and POSIX case sensitivity', () => {
  assert.equal(matchProjectByPath('D:\\stand\\stand-other\\file.md', PROJECTS), null);
  assert.equal(matchProjectByPath('/Users/kai/alpha/src/main.ts', PROJECTS), 'alpha');
  assert.equal(matchProjectByPath('/Users/kai/Alpha/src/main.ts', PROJECTS), null);
});

test('matchProjectByPath ignores unmounted/archived projects and non-paths', () => {
  assert.equal(matchProjectByPath('D:\\old\\archived\\a.md', PROJECTS), null);
  assert.equal(matchProjectByPath('D:\\old\\unmounted\\a.md', PROJECTS), null);
  assert.equal(matchProjectByPath('https://example.com/docs', PROJECTS), null);
  assert.equal(matchProjectByPath('', PROJECTS), null);
});
