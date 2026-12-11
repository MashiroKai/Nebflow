#!/usr/bin/env node
// webdist-startup-order.spec.mjs — 打包产物（build/web-dist）启动顺序回归门禁。
// 目的：确保 esbuild 打包后的产物在真实隔离引擎上加载首页时，不因静态循环依赖触发
// fileViewers.js 顶层 registerBuiltIns() 在 browserTakeover 初始化前求值而抛出
// `TypeError: Cannot read properties of undefined (reading 'name')`，且所有内置查看器已注册。

import { chromium } from 'playwright';
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { ensureClasspath } from './harness/isolated-browser.mjs';

const REPO = join(dirname(fileURLToPath(import.meta.url)), '..');
// classpath 走单一实现（缺陷 4，2026-12-11）：旧写法直读缓存文件最后一行，绕过过期 /
// 死路径校验。ensureClasspath 缺失即导出、过期即重建。
const CP = (await ensureClasspath({ quiet: true })).cp;
const ISO_BASE = 'D:/stand-tmp/stand-webdist-startup-order';
const FORBIDDEN = new Set([6138, 6399, 13764, 8080, 8097, 3000, 5173]);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const assertions = [];
function assert(name, ok, detail = '') {
  assertions.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`);
}

async function freePort() {
  for (;;) {
    const s = createServer();
    await new Promise((ok, fail) => s.listen(0, '127.0.0.1', ok).once('error', fail));
    const p = s.address().port;
    await new Promise((ok) => s.close(ok));
    if (p >= 1024 && !FORBIDDEN.has(p)) return p;
  }
}

async function waitHealth(base, ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    try {
      const r = await fetch(base + '/api/health', { signal: AbortSignal.timeout(2000) });
      if (r.status === 200) return true;
    } catch { /* retry */ }
    await sleep(250);
  }
  return false;
}

let engine = null;
let isoRoot = null;

async function startIsolated() {
  mkdirSync(ISO_BASE, { recursive: true });
  isoRoot = mkdtempSync(join(ISO_BASE, 'iso-'));
  const home = join(isoRoot, 'home');
  mkdirSync(home, { recursive: true });
  writeFileSync(join(home, 'nebflow.json'), JSON.stringify({
    workSchedule: { enabled: false },
    safety: { defaultMode: 'auto-all' },
    plugins: { autoAllocate: false },
  }, null, 2) + '\n');
  writeFileSync(join(home, 'onboarding.json'), JSON.stringify({ state: 'skipped' }) + '\n');

  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = { ...process.env, STAND_HOME: home, NEBFLOW_HOME: home, NEBFLOW_HOME_DIR: home, NEBFLOW_GATEWAY_PORT: String(port) };
  delete env.STAND_OPEN_BROWSER;
  delete env.NEBFLOW_OPEN_BROWSER;
  delete env.STAND_ALLOW_PROD_ENROLL;
  delete env.NEBFLOW_ALLOW_PROD_ENROLL;

  const child = spawn('java', ['-cp', CP, 'nebflow.Main', '--home', home, '--port', String(port), '--no-browser', '--foreground'], {
    cwd: REPO, env, stdio: ['ignore', 'pipe', 'pipe'],
  });
  let bootStaticLine = '';
  child.stdout.on('data', (d) => {
    for (const line of String(d).split(/\r?\n/)) {
      if (line.includes('static tree:')) bootStaticLine = line.trim();
    }
  });
  const ok = await waitHealth(base, 90_000);
  if (!ok) {
    try { child.kill('SIGKILL'); } catch { /* ignore */ }
    throw new Error('isolated engine not ready');
  }
  return { home, port, base, child, getBootStaticLine: () => bootStaticLine };
}

async function run() {
  assert('build/web-dist/index.html exists', existsSync(join(REPO, 'build', 'web-dist', 'index.html')));
  engine = await startIsolated();
  const browser = await chromium.launch();
  try {
    const token = readFileSync(join(engine.home, 'auth.json'), 'utf8').trim().replace(/^"|"$/g, '');
    const res = await fetch(engine.base + '/api/auth/console-ticket', {
      method: 'POST', headers: { authorization: `Bearer ${token}` },
    });
    const { ticket } = await res.json();

    const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await ctx.newPage();
    const pageErrors = [];
    page.on('pageerror', (e) => pageErrors.push(String(e && e.message ? e.message : e)));

    await page.goto(`${engine.base}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30_000 });
    await page.waitForFunction(() => document.readyState === 'complete', null, { timeout: 30_000 });
    await page.waitForFunction(
      () => Boolean(
        window.__nfFileViewers
        && typeof window.__nfFileViewers.names === 'function'
        && window.__nfFileViewers.names().length >= 16,
      ),
      null,
      { timeout: 15_000 },
    ).catch(() => {});

    const staticLine = engine.getBootStaticLine();
    assert('isolated engine served disk web-dist', staticLine.includes('disk web-dist'), staticLine);
    assert('zero pageerrors on web-dist home load', pageErrors.length === 0, JSON.stringify(pageErrors));

    // Verify all built-in viewers are registered (including browser-takeover & markdown & html)
    const viewerProbe = await page.evaluate(async () => {
      const reg = window.__nfFileViewers;
      return {
        hasRegistry: !!reg,
        names: reg ? reg.names() : [],
        mdType: reg ? reg.itemTypeForFileName('notes.md') : null,
        htmlType: reg ? reg.itemTypeForFileName('page.html') : null,
      };
    });
    assert('all 16 built-in viewers registered', viewerProbe.names.length === 16 && viewerProbe.names.includes('browser-takeover') && viewerProbe.names.includes('browser-watch'), JSON.stringify(viewerProbe));
    assert('itemTypeForFileName resolves notes.md -> markdown', viewerProbe.mdType === 'markdown', String(viewerProbe.mdType));
    await ctx.close();
  } finally {
    await browser.close();
    if (engine?.child) {
      try { engine.child.kill('SIGKILL'); } catch { /* ignore */ }
    }
    if (isoRoot) {
      try { rmSync(isoRoot, { recursive: true, force: true }); } catch { /* ignore */ }
    }
  }
  const failed = assertions.filter((a) => !a.ok).length;
  console.log(`\nSUMMARY: ${assertions.length - failed}/${assertions.length} passed`);
  process.exit(failed > 0 ? 1 : 0);
}

run().catch((err) => {
  console.error('[webdist-startup-order] FATAL:', err);
  if (engine?.child) { try { engine.child.kill('SIGKILL'); } catch { /* */ } }
  if (isoRoot) { try { rmSync(isoRoot, { recursive: true, force: true }); } catch { /* */ } }
  process.exit(1);
});
