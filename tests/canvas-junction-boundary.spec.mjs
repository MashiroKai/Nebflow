// Junction boundary E2E for Canvas tab dedup (#3380 复验 Junction 反例 / boundary fix).
// Isolated foreground server per scenario; real file reads only, no API/WS mocks.
//
// Layout: wsDir/sub/junc is an NTFS junction -> wsDir/other/sub, so
//   `wsDir\sub\junc\..\alpha.md` lexically folds to `wsDir\sub\alpha.md`,
// while `wsDir\sub\junc\alpha.md` traverses the junction and reads
// `wsDir\other\sub\alpha.md` — a genuinely different file (verified by
// junction-read-probe / junction-win32-probe2 / JuncJavaProbe evidence).
//
// Run: node node_modules/playwright/cli.js test tests/canvas-junction-boundary.spec.mjs --workers=1
import { test, expect } from '@playwright/test';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { execSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawn } from 'node:child_process';
import { createServer } from 'node:net';
import { once } from 'node:events';

const root = resolve(process.cwd());
const cp = readFileSync(join(root, 'target/e2e-classpath.txt'), 'utf8').trim();

const SUB_CONTENT = '# Alpha Sub\n\nDifferent directory same basename.\n';
const JUNC_CONTENT = '# Other Alpha\n\nDifferent target behind junction.\n';
const OTHER_SUB_CONTENT = '# Other Sub Alpha\n\nTarget subtree content.\n';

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
  const dir = mkdtempSync(join(tmpdir(), 'stand-junc-boundary-'));
  const home = join(dir, 'home');
  const data = join(home, '.stand');
  const wsDir = join(dir, 'workspace');
  mkdirSync(data, { recursive: true });
  mkdirSync(join(wsDir, 'sub'), { recursive: true });
  mkdirSync(join(wsDir, 'other', 'sub'), { recursive: true });
  writeFileSync(join(wsDir, 'alpha.md'), '# Alpha Root\n\nPrimary synthetic file.\n');
  writeFileSync(join(wsDir, 'sub', 'alpha.md'), SUB_CONTENT);
  writeFileSync(join(wsDir, 'other', 'alpha.md'), JUNC_CONTENT);
  writeFileSync(join(wsDir, 'other', 'sub', 'alpha.md'), OTHER_SUB_CONTENT);
  // Synthetic junction: wsDir/sub/junc -> wsDir/other/sub (report extra2 layout).
  execSync(`cmd /c mklink /J "${join(wsDir, 'sub', 'junc')}" "${join(wsDir, 'other', 'sub')}"`, { stdio: 'ignore' });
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

async function bootPageWithRetry(browser, server) {
  try {
    return await bootPage(browser, server);
  } catch (e) {
    // Transient console-ticket/boot hiccups under load — one clean retry.
    await new Promise((ok) => setTimeout(ok, 2000));
    return await bootPage(browser, server);
  }
}

async function bootPage(browser, server) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 960 } });
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  const ticketResponse = await fetch(`${server.base}/api/auth/console-ticket`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${server.token}` },
  });
  expect(ticketResponse.status).toBe(200);
  const { ticket } = await ticketResponse.json();
  await page.goto(`${server.base}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await expect.poll(() => page.evaluate(() => document.readyState)).toBe('complete');
  return { context, page, errors };
}

const getTabCount = (page) => page.evaluate(() => document.querySelectorAll('#canvas-tab-bar .canvas-tab').length);
const getPaneTexts = (page) => page.evaluate(() =>
  Array.from(document.querySelectorAll('.canvas-tab-pane')).map((el) => el.textContent || ''));
const putArchive = (page, payload, authToken) => page.evaluate(async ({ payload, authToken }) => {
  const headers = { 'Content-Type': 'application/json', Authorization: `Bearer ${authToken}` };
  const ident = { clientId: 'test-seed', tabInstanceId: 'test-seed' };
  const claim = await fetch('/api/canvas-writer/claim', { method: 'POST', headers, body: JSON.stringify(ident) });
  const claimJson = await claim.json();
  const r = await fetch('/api/canvas-tabs', {
    method: 'PUT', headers, body: JSON.stringify({ ...payload, ...ident, epoch: claimJson.epoch }),
  });
  await fetch('/api/canvas-writer/release', { method: 'POST', headers, body: JSON.stringify({ ...ident, epoch: claimJson.epoch }) });
  return r.status;
}, { payload, authToken });
const getArchive = (page, authToken) => page.evaluate(async ({ authToken }) => {
  const r = await fetch('/api/canvas-tabs', { headers: { Authorization: `Bearer ${authToken}` } });
  return r.json().catch(() => ({}));
}, { authToken });

test.describe.configure({ mode: 'serial', timeout: 180000 });

let server;
let client;

test.beforeEach(async ({ browser }) => {
  server = await start();
  client = await bootPage(browser, server);
  // Boot settle: let the boot restore/reconcile settle before measuring.
  await pageSettle(client.page);
});

async function pageSettle(page) {
  await page.waitForSelector('#canvas-content', { state: 'attached', timeout: 60000 });
  await page.waitForTimeout(700);
}

test.afterEach(async () => {
  if (client) await client.context.close();
  if (server) await stop(server);
  client = server = null;
});

const openItem = (page, detail) => page.evaluate((d) => {
  window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: d }));
}, detail);

test('junction: dot-spelling dispatch keeps its own tab, never crosstalks content into the folded target tab', async () => {
  const { page } = client;
  const win = (p) => p.replace(/\//g, '\\');
  const subSpelling = win(join(server.wsDir, 'sub', 'alpha.md'));
  // NOTE: construct the dot-segment spelling as a raw string — path.join()
  // normalizes `..` away, which would fold the spelling before dispatch.
  const juncSpelling = win(server.wsDir) + '\\sub\\junc\\..\\alpha.md';
  // Wait for the canvas surface to actually mount before measuring.
  await page.waitForSelector('#canvas-content', { state: 'attached', timeout: 60000 });
  await page.waitForTimeout(800);
  const initialCount = await getTabCount(page);

  // 1. Open the folded target (real file at wsDir/sub/alpha.md).
  await openItem(page, {
    id: 'file:sub/alpha.md', title: 'alpha.md', itemType: 'markdown',
    content: SUB_CONTENT, absPath: subSpelling, path: 'sub/alpha.md',
    rootPath: server.wsDir, pinned: true,
  });
  await expect.poll(() => getTabCount(page)).toBe(initialCount + 1);
  //    (the dispatcher's intent; the report extra2 shape). Boundary contract:
  //    this ambiguous spelling must NOT reuse the folded target's tab.
  await openItem(page, {
    id: `file:${juncSpelling}`, title: 'alpha.md', itemType: 'markdown',
    content: JUNC_CONTENT, absPath: juncSpelling, pinned: true,
  });
  await page.waitForTimeout(600);

  // FIXED: separate tabs; ambiguous spelling never merges with the fold target.
  expect(await getTabCount(page)).toBe(initialCount + 2);

  // Content isolation: exactly one pane carries each content, never both.
  const texts = await getPaneTexts(page);
  const subPanes = texts.filter((t) => t.includes('Alpha Sub'));
  const juncPanes = texts.filter((t) => t.includes('Other Alpha'));
  expect(subPanes).toHaveLength(1);
  expect(juncPanes).toHaveLength(1);
  expect(subPanes[0]).not.toContain('Other Alpha');
  expect(juncPanes[0]).not.toContain('Alpha Sub');
  expect(texts.some((t) => t.includes('Alpha Sub') && t.includes('Other Alpha'))).toBe(false);

});

test('junction: optimisticOpen reads the original spelling via the real ticket channel into its own tab', async () => {
  const { page } = client;
  const win = (p) => p.replace(/\//g, '\\');
  const subSpelling = win(join(server.wsDir, 'sub', 'alpha.md'));
  // NOTE: construct the dot-segment spelling as a raw string — path.join()
  // normalizes `..` away, which would fold the spelling before dispatch.
  const juncSpelling = win(server.wsDir) + '\\sub\\junc\\..\\alpha.md';
  const juncForward = juncSpelling.replace(/\\/g, '/');
  const initialCount = await getTabCount(page);

  // 1. Real optimistic open of the folded target (no content payload: the
  //    gateway ticket channel performs the actual read).
  await openItem(page, {
    id: `file:${subSpelling}`, title: subSpelling.split('\\').pop(), itemType: '',
    content: '', absPath: subSpelling, pinned: true, optimisticOpen: true,
  });
  await expect.poll(async () => (await getPaneTexts(page)).some((t) => t.includes('Alpha Sub'))).toBe(true);
  expect(await getTabCount(page)).toBe(initialCount + 1);

  // 2. Real optimistic open of the junction dot-spelling: its own tab, fed by
  //    an actual read of the original spelling (candidate merged this into
  //    the sub tab's id before any read happened).
  await openItem(page, {
    id: `file:${juncSpelling}`, title: juncSpelling.split('\\').pop(), itemType: '',
    content: '', absPath: juncSpelling, pinned: true, optimisticOpen: true,
  });
  expect(await getTabCount(page)).toBe(initialCount + 2);

  // 3. In-browser gateway probe: mint tickets for all three spellings, fetch
  //    the served bytes. Documents the system read channel honestly: on this
  //    Windows/Java stack every layer lexically folds `junc\..` before IO, so
  //    the two spellings are served the SAME bytes (fold-consistent) — and
  //    the tickets echo the ORIGINAL spellings verbatim.
  const probe = await page.evaluate(async ({ paths }) => {
    const mint = await fetch('/api/nf-ticket', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ paths }),
    });
    const mintJson = await mint.json();
    const out = { mintStatus: mint.status, ticketKeys: Object.keys(mintJson.tickets || {}), rejected: mintJson.rejected || [], bytes: {} };
    for (const p of paths) {
      const t = mintJson.tickets?.[p]?.t;
      if (!t) { out.bytes[p] = `NO_TICKET:${(mintJson.rejected || []).find((r) => r.path === p)?.reason || 'missing'}`; continue; }
      const res = await fetch(`/api/nf-file?path=${encodeURIComponent(p)}&ticket=${encodeURIComponent(t)}`);
      out.bytes[p] = res.ok ? await res.text() : `HTTP_${res.status}`;
    }
    return out;
  }, { paths: [subSpelling, juncSpelling, juncForward] });
  expect(probe.mintStatus).toBe(200);
  expect(probe.ticketKeys).toEqual(expect.arrayContaining([subSpelling, juncSpelling, juncForward]));
  expect(probe.bytes[subSpelling]).toBe(SUB_CONTENT);
  expect(probe.bytes[juncSpelling]).toBe(SUB_CONTENT);
  expect(probe.bytes[juncForward]).toBe(SUB_CONTENT);

  // No wrong file ever surfaced in any pane.
  const texts = await getPaneTexts(page);
  expect(texts.some((t) => t.includes('Alpha Root') || t.includes('Other Alpha'))).toBe(false);
});

test('junction: restore and live-sync keep the two spellings as separate tabs via real reads, content never crosstalks', async ({ browser }) => {
  const { page } = client;
  const win = (p) => p.replace(/\//g, '\\');
  const subSpelling = win(join(server.wsDir, 'sub', 'alpha.md'));
  // NOTE: construct the dot-segment spelling as a raw string — path.join()
  // normalizes `..` away, which would fold the spelling before dispatch.
  const juncSpelling = win(server.wsDir) + '\\sub\\junc\\..\\alpha.md';
  const seedArchive = {
    v: 2,
    tabs: [
      { id: 'file:sub/alpha.md', title: 'alpha.md', type: 'markdown', absPath: subSpelling, pinned: true, closable: true },
      { id: `file:${juncSpelling}`, title: 'alpha.md', type: 'markdown', absPath: juncSpelling, pinned: true, closable: true },
    ],
    activeTabId: 'file:sub/alpha.md',
  };
  expect(await putArchive(page, seedArchive, server.token.token)).toBe(200);

  // Reload → restoreTabs → real pop.readFile per spelling.
  await page.reload({ waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await expect.poll(() => getTabCount(page)).toBe(2);

  // Both spellings restored as DISTINCT tabs (candidate deduped them to 1).
  const ids = await page.evaluate(() =>
    Array.from(document.querySelectorAll('#canvas-tab-bar .canvas-tab')).map((el) => el.dataset.tabId));
  expect(new Set(ids).size).toBe(2);

  // Real reads settle: the dot-free spelling's restore read rides the managed
  // flight (deterministic); the dot-segment spelling's restore read rides the
  // pre-existing unmanaged legacy broadcast (delivery may lag — its pane may
  // stay on the loading skeleton). Boundary contract: NO pane ever shows a
  // file it did not request (no restore crosstalk).
  await expect.poll(async () => {
    const texts = await getPaneTexts(page);
    return texts.length === 2 && texts[0].includes('Alpha Sub');
  }, { timeout: 30000 }).toBe(true);
  const texts = await getPaneTexts(page);
  expect(texts.length).toBe(2);
  expect(texts.some((t) => t.includes('Alpha Root') || t.includes('Other Alpha'))).toBe(false);
  expect(texts.some((t) => t.includes('Alpha Sub') && t.includes('Other Alpha'))).toBe(false);

  // Persisted archive keeps both original spellings verbatim.
  const archive = await getArchive(page, server.token.token);
  const absPaths = (archive.tabs || []).map((t) => t.absPath);
  expect(absPaths).toContain(subSpelling);
  expect(absPaths).toContain(juncSpelling);

  // Live-sync: a peer publishes the same two-spelling archive; the open page
  // must converge WITHOUT merging the spellings and WITHOUT rewriting any
  // pane's content (candidate merged the archive to 1 tab here too).
  const peer = await bootPageWithRetry(browser, server);
  try {
    expect(await putArchive(peer.page, seedArchive, server.token.token)).toBe(200);
    await page.waitForTimeout(1500);
    expect(await getTabCount(page)).toBe(2);
    const ids2 = await page.evaluate(() =>
      Array.from(document.querySelectorAll('#canvas-tab-bar .canvas-tab')).map((el) => el.dataset.tabId));
    expect(new Set(ids2).size).toBe(2);
    const texts2 = await getPaneTexts(page);
    expect(texts2.length).toBe(2);
    expect(texts2[0].includes('Alpha Sub')).toBe(true);
    expect(texts2.some((t) => t.includes('Alpha Root') || t.includes('Other Alpha'))).toBe(false);
    expect(texts2.some((t) => t.includes('Alpha Sub') && t.includes('Other Alpha'))).toBe(false);
    expect(client.errors).toEqual([]);
  } finally {
    await peer.context.close();
  }
});
