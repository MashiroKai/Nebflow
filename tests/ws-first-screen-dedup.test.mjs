import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');

function readWebJs(relPath) {
  return fs.readFileSync(path.join(repoRoot, 'src/main/resources/web/js', relPath), 'utf8');
}

test('ws.js passes isReconnect (hasConnectedBefore) to reconnectCallbacks before setting hasConnectedBefore = true', () => {
  const wsSrc = readWebJs('ws.js');
  // 1) reconnectCallbacks invocation must pass hasConnectedBefore (or isReconnect derived from it)
  assert.match(
    wsSrc,
    /const\s+isReconnect\s*=\s*hasConnectedBefore\s*;[\s\S]*?reconnectCallbacks\.forEach\([^)]*cb\s*\(\s*isReconnect\s*\)/,
    'ws.js must pass isReconnect (= hasConnectedBefore) into each reconnect callback'
  );
});

test('main.js gates listSessions in onReconnect on isReconnect and skips listAgentSessions on initial auto-select', () => {
  const mainSrc = readWebJs('main.js');
  // 1) onReconnect must accept isReconnect and gate listSessions
  assert.match(
    mainSrc,
    /onReconnect\(\s*\(\s*isReconnect\s*\)\s*=>\s*\{[\s\S]*?if\s*\(\s*isReconnect\s*\)\s*sendWs\(\s*\{\s*type:\s*['"]listSessions['"]\s*\}\s*\)/,
    'main.js onReconnect must gate listSessions on isReconnect so initial connect relies on server push'
  );
  // 2) onMessage('sessionList') records initialSessionListReceived
  assert.match(
    mainSrc,
    /onMessage\(\s*['"]sessionList['"][\s\S]*?state\.initialSessionListReceived\s*=\s*true/,
    'main.js sessionList handler must mark state.initialSessionListReceived = true'
  );
  // 3) agentList auto-select passes skipFetch when initialSessionListReceived is true
  assert.match(
    mainSrc,
    /selectAgent\([\s\S]*?skipFetch:\s*Boolean\(\s*state\.initialSessionListReceived\s*\)/,
    'main.js agentList auto-select must pass skipFetch: Boolean(state.initialSessionListReceived)'
  );
});

test('sidebar.js selectAgent supports skipFetch option to avoid duplicate listAgentSessions', () => {
  const sidebarSrc = readWebJs('sidebar.js');
  assert.match(
    sidebarSrc,
    /export\s+function\s+selectAgent\(\s*agentName\s*,\s*\{\s*skipFetch\s*=\s*false\s*\}\s*=\s*\{\}\s*\)/,
    'sidebar.js selectAgent must accept { skipFetch = false } = {}'
  );
  assert.match(
    sidebarSrc,
    /if\s*\(\s*!skipFetch\s*\)\s*sendWs\(\s*\{\s*type:\s*['"]listAgentSessions['"]\s*,\s*name:\s*agentName\s*\}\s*\)/,
    'sidebar.js selectAgent must only send listAgentSessions when !skipFetch'
  );
});
