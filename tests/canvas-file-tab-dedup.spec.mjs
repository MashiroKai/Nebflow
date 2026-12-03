// Real Scala integration: isolated foreground server per scenario; no API or WS mocks.
// Run: node node_modules/playwright/cli.js test tests/canvas-file-tab-dedup.spec.mjs --workers=1
import { test, expect } from '@playwright/test';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawn } from 'node:child_process';
import { createServer } from 'node:net';
import { once } from 'node:events';

const root = resolve(process.cwd());
const cp = readFileSync(join(root, 'target/e2e-classpath.txt'), 'utf8').trim();

async function freePort() {
  const s = createServer();
  s.listen(0, '127.0.0.1');
  await once(s, 'listening');
  const port = s.address().port;
  await new Promise((ok, fail) => s.close((e) => (e ? fail(e) : ok())));
  if ([6138, 8080, 8097].includes(port)) throw new Error('protected port selected');
  return port;
}

async function start() {
  const dir = mkdtempSync(join(tmpdir(), 'stand-canvas-dedup-'));
  const home = join(dir, 'home');
  const data = join(home, '.stand');
  const wsDir = join(dir, 'workspace');
  mkdirSync(data, { recursive: true });
  mkdirSync(join(wsDir, 'sub'), { recursive: true });
  writeFileSync(join(wsDir, 'alpha.md'), '# Alpha Root\n\nPrimary synthetic file.\n');
  writeFileSync(join(wsDir, 'sub', 'alpha.md'), '# Alpha Sub\n\nDifferent directory same basename.\n');
  writeFileSync(join(data, 'nebflow.json'), JSON.stringify({ workSchedule: { enabled: false }, safety: { defaultMode: 'auto-all' } }));
  writeFileSync(join(data, 'onboarding.json'), JSON.stringify({ state: 'skipped' }));

  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = {
    ...process.env,
    HOME: home,
    USERPROFILE: home,
    STAND_HOME: data,
    NEBFLOW_HOME: data,
    NEBFLOW_GATEWAY_PORT: String(port),
    LANG: 'en_US.UTF-8',
  };
  const child = spawn(
    'java',
    [`-Duser.home=${home}`, '-cp', cp, 'nebflow.Main', '--foreground', '--home', data, '--port', String(port), '--no-browser'],
    { cwd: root, env, stdio: ['pipe', 'pipe', 'pipe'] },
  );
  let log = '';
  child.stdout.on('data', (d) => { log += d; });
  child.stderr.on('data', (d) => { log += d; });
  const exit = new Promise((r) => child.once('exit', (code, signal) => r({ code, signal })));
  try {
    await expect.poll(
      async () => {
        if (child.exitCode !== null) throw new Error(`server exited ${child.exitCode}: ${log.slice(-3000)}`);
        try { return (await fetch(`${base}/api/health`)).status; } catch { return 0; }
      },
      { timeout: 90000, intervals: [250, 500, 1000] },
    ).toBe(200);
    const token = JSON.parse(readFileSync(join(data, 'auth.json'), 'utf8'));
    return { base, child, exit, token, dir, data, wsDir, port, log: () => log };
  } catch (e) {
    try { child.stdin.write('quit\n'); } catch {}
    try { child.kill(); } catch {}
    throw new Error(`${e.message}\n--- server log ---\n${log.slice(-3000)}`);
  }
}

async function stop(server) {
  server.child.stdin.write('quit\n');
  const result = await Promise.race([server.exit, new Promise((r) => setTimeout(() => r(null), 20000))]);
  if (!result) throw new Error(`isolated server did not stop gracefully; preserved ${server.dir} port ${server.port}`);
  try { rmSync(server.dir, { recursive: true, force: true }); } catch {}
}

async function boot(browser, server) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 960 } });
  const page = await context.newPage();
  const errors = [];
  const askErrors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('websocket', (ws) => {
    if (new URL(ws.url()).pathname === '/ws') {
      ws.on('framereceived', (e) => {
        try {
          const f = JSON.parse(e.payload);
          if (f.type === 'askError') askErrors.push(f);
        } catch {}
      });
    }
  });
  const ticketResponse = await fetch(`${server.base}/api/auth/console-ticket`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${server.token}` },
  });
  expect(ticketResponse.status).toBe(200);
  const { ticket } = await ticketResponse.json();
  await page.goto(`${server.base}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await expect.poll(() => page.evaluate(() => document.readyState)).toBe('complete');
  return { context, page, errors, askErrors };
}

const getTabCount = (page) => page.evaluate(() => document.querySelectorAll('#canvas-tab-bar .canvas-tab').length);
const getTabsInfo = (page) => page.evaluate(() =>
  Array.from(document.querySelectorAll('#canvas-tab-bar .canvas-tab')).map((el) => ({
    id: el.dataset.tabId,
    title: el.querySelector('.canvas-tab-label')?.textContent || '',
    active: el.classList.contains('active'),
  }))
);

test.describe.configure({ mode: 'serial', timeout: 150000 });

let server;
let client;

test.beforeEach(async ({ browser }) => {
  server = await start();
  client = await boot(browser, server);
});

test.afterEach(async () => {
  if (client) await client.context.close();
  if (server) await stop(server);
  client = server = null;
});

test('dedup: same Windows file across filename/path/slash/case/prefix entries opens 1 tab, preserves content, keeps distinct dirs/devices separate', async () => {
  const { page } = client;
  const winBackslash = join(server.wsDir, 'alpha.md').replace(/\//g, '\\');
  const winForward = winBackslash.replace(/\\/g, '/');
  const winLowerDrive = winForward[0].toLowerCase() + winForward.slice(1);
  const winExtended = `//?/${winForward}`;
  const subBackslash = join(server.wsDir, 'sub', 'alpha.md').replace(/\//g, '\\');
  const initialCount = await getTabCount(page);

  // 1. Open via Explorer-style relative id + filename title
  await page.evaluate(({ absPath, rootPath }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: 'file:alpha.md',
        title: 'alpha.md',
        itemType: 'markdown',
        content: '# Alpha Root\n\nPrimary synthetic file.\n',
        absPath,
        path: 'alpha.md',
        rootPath,
        pinned: true,
      },
    }));
  }, { absPath: winBackslash, rootPath: server.wsDir });

  await expect.poll(() => getTabCount(page)).toBe(initialCount + 1);

  // 2. Open same file via Pop-style forward-slash path (optimisticOpen)
  await page.evaluate(({ filePath }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: `file:${filePath}`,
        title: filePath.split('/').pop() || filePath,
        itemType: '',
        content: '',
        absPath: filePath,
        pinned: true,
        optimisticOpen: true,
      },
    }));
  }, { filePath: winForward });
  await page.waitForTimeout(400);
  expect(await getTabCount(page)).toBe(initialCount + 1);

  // 3. Open same file via Pop-style backslash path (title becomes full path if not deduped)
  await page.evaluate(({ filePath }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: `file:${filePath}`,
        title: filePath.split('/').pop() || filePath,
        itemType: '',
        content: '',
        absPath: filePath,
        pinned: true,
        optimisticOpen: true,
      },
    }));
  }, { filePath: winBackslash });
  await page.waitForTimeout(400);
  expect(await getTabCount(page)).toBe(initialCount + 1);

  // 4. Open same file via lowercase drive letter & //?/ extended prefix (favorites / legacy)
  await page.evaluate(({ p1, p2 }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: `file:${p1}`, title: p1, itemType: '', content: '', absPath: p1, pinned: true },
    }));
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: `file:${p2}`, title: 'alpha.md', itemType: '', content: '', absPath: p2, pinned: true },
    }));
  }, { p1: winLowerDrive, p2: winExtended });
  await page.waitForTimeout(400);
  expect(await getTabCount(page)).toBe(initialCount + 1);

  // Verify original content is preserved in the reused tab
  const activePaneText = await page.evaluate(() => {
    const active = document.querySelector('.canvas-tab-pane.active');
    return active ? active.textContent : '';
  });
  expect(activePaneText).toContain('Alpha Root');

  // 5. Negative case A: same basename in different directory MUST open a second tab
  await page.evaluate(({ absPath, rootPath }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: 'file:sub/alpha.md',
        title: 'alpha.md',
        itemType: 'markdown',
        content: '# Alpha Sub\n\nDifferent directory same basename.\n',
        absPath,
        path: 'sub/alpha.md',
        rootPath,
        pinned: true,
      },
    }));
  }, { absPath: subBackslash, rootPath: server.wsDir });
  await expect.poll(() => getTabCount(page)).toBe(initialCount + 2);

  // 6. Negative case B: remote POSIX paths with different case or different device MUST NOT merge
  await page.evaluate(() => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: 'file:remote:mac1:Alpha.md',
        pointer: { device: 'MacBook-1', path: '/Users/kaiyu/Alpha.md' },
        title: 'Alpha.md',
        itemType: 'markdown',
        content: '# Remote Upper',
        absPath: '/Users/kaiyu/Alpha.md',
        fileContentDevice: 'MacBook-1',
        pinned: true,
      },
    }));
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: 'file:remote:mac1:alpha.md',
        pointer: { device: 'MacBook-1', path: '/Users/kaiyu/alpha.md' },
        title: 'alpha.md',
        itemType: 'markdown',
        content: '# Remote Lower',
        absPath: '/Users/kaiyu/alpha.md',
        fileContentDevice: 'MacBook-1',
        pinned: true,
      },
    }));
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: 'file:remote:mac2:Alpha.md',
        pointer: { device: 'MacBook-2', path: '/Users/kaiyu/Alpha.md' },
        title: 'Alpha.md',
        itemType: 'markdown',
        content: '# Remote Mac 2',
        absPath: '/Users/kaiyu/Alpha.md',
        fileContentDevice: 'MacBook-2',
        pinned: true,
      },
    }));
  });
  await expect.poll(() => getTabCount(page)).toBe(initialCount + 5);
});

test('restore: duplicate entries in persisted archive deduplicate on reload and preserve active tab + Ask observation', async () => {
  const { page } = client;
  const winBackslash = join(server.wsDir, 'alpha.md').replace(/\//g, '\\');
  const winForward = winBackslash.replace(/\\/g, '/');

  // Seed server archive with pre-existing duplicate tabs for the same file
  const dupArchive = {
    v: 2,
    tabs: [
      { id: 'file:alpha.md', title: 'alpha.md', type: 'markdown', absPath: winBackslash, pinned: true, closable: true },
      { id: `file:${winForward}`, title: winBackslash, type: 'markdown', absPath: winForward, pinned: true, closable: true },
    ],
    activeTabId: `file:${winForward}`,
  };
  const putRes = await page.evaluate(async ({ payload, authToken }) => {
    const headers = { 'Content-Type': 'application/json', Authorization: `Bearer ${authToken}` };
    const ident = { clientId: 'test-seed', tabInstanceId: 'test-seed' };
    const claim = await fetch('/api/canvas-writer/claim', {
      method: 'POST',
      headers,
      body: JSON.stringify(ident),
    });
    const claimJson = await claim.json();
    const r = await fetch('/api/canvas-tabs', {
      method: 'PUT',
      headers,
      body: JSON.stringify({ ...payload, ...ident, epoch: claimJson.epoch }),
    });
    await fetch('/api/canvas-writer/release', {
      method: 'POST',
      headers,
      body: JSON.stringify({ ...ident, epoch: claimJson.epoch }),
    });
    return r.status;
  }, { payload: dupArchive, authToken: server.token.token });
  expect(putRes).toBe(200);

  // Reload page to trigger restoreTabs + reconcileFromServer
  await page.reload({ waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await expect.poll(() => page.evaluate(() => document.readyState)).toBe('complete');

  // Wait for restore to settle, then assert only 1 tab exists and is active
  await expect.poll(() => getTabCount(page)).toBe(1);
  const tabsInfo = await getTabsInfo(page);
  expect(tabsInfo).toHaveLength(1);
  expect(tabsInfo[0].active).toBe(true);

  // Record Ask pure-text behavior on the reused/restored tab (#3380 observation)
  const askBtnVisible = await page.locator('#canvas-ask-btn').isVisible().catch(() => false);
  if (askBtnVisible) {
    await page.locator('#canvas-ask-btn').click();
    const askInput = page.locator('.ask-dock-panel textarea, .ask-panel textarea').first();
    if (await askInput.isVisible().catch(() => false)) {
      await askInput.fill('你好');
      await askInput.press('Enter');
      await page.waitForTimeout(1500);
    }
  }
  console.log('[#3380-obs] tabsInfo=', JSON.stringify(tabsInfo), 'askErrors=', JSON.stringify(client.askErrors));
});

test('close: closing a Windows file tab suppresses slash alias across reload and avoids idle PUT storm', async () => {
  const { page } = client;
  const winBackslash = join(server.wsDir, 'alpha.md').replace(/\//g, '\\');
  const winForward = winBackslash.replace(/\\/g, '/');
  const subForward = join(server.wsDir, 'sub', 'alpha.md').replace(/\\/g, '/');

  // Seed canvas_tabs.json directly with pre-existing backslash + forward-slash duplicates
  writeFileSync(join(server.data, 'canvas_tabs.json'), JSON.stringify({
    v: 2,
    tabs: [
      { id: `file:${winBackslash}`, title: 'alpha.md', type: 'markdown', absPath: winBackslash, pinned: false, closable: true },
      { id: `file:${winForward}`, title: 'alpha.md', type: 'markdown', absPath: winForward, pinned: true, closable: true },
      { id: `file:${subForward}`, title: 'sub-alpha.md', type: 'markdown', absPath: subForward, pinned: true, closable: true },
    ],
    activeTabId: `file:${winForward}`,
    tombstones: [],
  }));

  await page.reload({ waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await expect.poll(() => getTabCount(page)).toBe(2);

  let putCount = 0;
  const onReq = (req) => {
    if (req.method() === 'PUT' && req.url().includes('/api/canvas-tabs')) putCount++;
  };
  page.on('request', onReq);

  // Close the deduplicated alpha.md tab
  const alphaTab = page.locator('.canvas-tab', { hasText: 'alpha.md' }).first();
  await alphaTab.locator('.canvas-tab-close').dispatchEvent('click');
  await expect.poll(() => getTabCount(page)).toBe(1);

  // Wait > 2x debounce window (500ms) and verify no repeated PUT storm
  await page.waitForTimeout(1600);
  page.off('request', onReq);
  expect(putCount).toBeLessThanOrEqual(1);

  // Reload and verify neither backslash nor forward-slash alpha.md revives
  await page.reload({ waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await page.waitForTimeout(1000);
  const tabsAfter = await getTabsInfo(page);
  expect(tabsAfter).toHaveLength(1);
  expect(tabsAfter[0].id).toBe(`file:${subForward}`);
});
