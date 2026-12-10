import test from 'node:test';
import assert from 'node:assert/strict';
import {
  normalizeWorkspacePath,
  matchProjectByPath,
  extractUploadsSessionId,
  resolveCanvasTabProject,
} from '../src/main/resources/web/js/canvasPath.js';

const PROJECTS = [
  { id: 'proj-stand', name: 'stand', workspace: 'D:\\stand\\stand', mounted: true, local: true, botIds: ['bot-multi'] },
  { id: 'proj-sub', name: 'stand-sub', workspace: 'D:\\stand\\stand\\plugins\\visual-report', mounted: true, local: true },
  { id: 'proj-alpha', name: 'alpha', workspace: '/Users/kai/alpha/', mounted: true, local: true, botIds: ['bot-alpha'] },
  { id: 'proj-pscube', name: 'PsCube', workspace: 'D:\\projects\\PsCube', mounted: true, local: true, botIds: ['bot-pscube', 'bot-multi'] },
  { id: 'proj-kai', name: 'stand-kai', workspace: 'C:/Users/Kai/stand', mounted: true, local: false, device: 'dev-kai' },
  { name: 'archived-proj', workspace: 'D:\\old\\archived', archived: true },
  { name: 'unmounted-proj', workspace: 'D:\\old\\unmounted', mounted: false },
];

const SESSIONS = [
  { id: 'sess-pscube-1', botId: 'bot-pscube' },
  { id: 'sess-multi-1', botId: 'bot-multi' },
];

const BOTS = [
  { id: 'bot-pscube', sessionId: 'sess-pscube-1', projectIds: ['proj-pscube'] },
  { id: 'bot-multi', sessionId: 'sess-multi-1', projectIds: ['proj-stand', 'proj-pscube'] },
  { id: 'bot-alpha', sessionId: 'bot-sess-bot-alpha', projectIds: ['proj-alpha'] },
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

test('matchProjectByPath matches dataRoot/projects/<name> and ~/.stand/projects/<name>', () => {
  assert.equal(
    matchProjectByPath('D:\\stand-data\\projects\\stand\\.stand\\docs\\Memory__20261204.md', PROJECTS, {
      dataRoot: 'D:\\stand-data',
    }),
    'stand',
  );
  assert.equal(
    matchProjectByPath('C:/Users/admin/.stand/projects/PsCube/.stand/docs/design.md', PROJECTS, {
      dataRoot: 'D:\\stand-data',
    }),
    'PsCube',
  );
});

test('matchProjectByPath enforces device isolation for cross-device projects', () => {
  assert.equal(matchProjectByPath('C:/Users/Kai/stand/README.md', PROJECTS), null);
  assert.equal(
    matchProjectByPath('C:/Users/Kai/stand/README.md', PROJECTS, { device: 'dev-kai' }),
    'stand-kai',
  );
});

test('resolveCanvasTabProject resolves explicit, path, and single-project Bot uploads', () => {
  assert.deepEqual(
    resolveCanvasTabProject({
      project: 'custom-proj',
      absPath: 'D:\\stand\\stand\\README.md',
      projects: PROJECTS,
    }),
    { project: 'custom-proj', explicit: true },
  );

  assert.equal(extractUploadsSessionId('D:\\stand-data\\uploads\\sess-pscube-1\\fig.png'), 'sess-pscube-1');
  assert.equal(extractUploadsSessionId('C:\\Users\\admin\\.stand\\uploads\\pickups\\abc\\r.md'), '');

  assert.deepEqual(
    resolveCanvasTabProject({
      absPath: 'D:\\stand-data\\uploads\\sess-pscube-1\\fig.png',
      projects: PROJECTS,
      dataRoot: 'D:\\stand-data',
      sessions: SESSIONS,
      bots: BOTS,
    }),
    { project: 'PsCube', explicit: false },
  );

  // Multi-project Bot cannot unambiguously claim a single project
  assert.deepEqual(
    resolveCanvasTabProject({
      absPath: 'D:\\stand-data\\uploads\\sess-multi-1\\fig.png',
      projects: PROJECTS,
      dataRoot: 'D:\\stand-data',
      sessions: SESSIONS,
      bots: BOTS,
    }),
    { project: null, explicit: false },
  );

  // Bot sessionId without uploads path
  assert.deepEqual(
    resolveCanvasTabProject({
      sessionId: 'bot-sess-bot-alpha',
      projects: PROJECTS,
      sessions: SESSIONS,
      bots: BOTS,
    }),
    { project: 'alpha', explicit: false },
  );
});
