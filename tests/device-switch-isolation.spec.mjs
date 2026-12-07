// device-switch-isolation.spec.mjs — 跨设备切换控制台全量数据隔离端到端验收
//
// 验收矩阵（桌面 1440×900 + 手机 390×844）：
//   同 origin 模拟 设备 A（自定义头像 A + Agent 名 A + 会话 A + 草稿 A + NebLink 头像 A）
//   → 切换到 设备 B（先无头像态、再自定义头像 B + 会话 B + 草稿 B）：
//     1. 请求 URL 携带设备隔离参数（?d=<deviceId>），避免同源 HTTP 缓存串台；
//     2. 设备 B 无头像时（即使探针未落或离线）绝不显示设备 A 头像，回落默认 stand logo；
//     3. 设备 B 的 localStorage 按 deviceId 命名空间隔离（stand_dev_<deviceId>_*），
//        不污染也绝不读取设备 A 的头像、名称、会话、草稿与 NebLink avatar_cache；
//     4. 设备 B 有自定义头像 B 时，显示头像 B 且与设备 A 严格不同；
//     5. 切回设备 A，设备 A 自己的头像、名称、会话与草稿完好恢复（无需被 B 擦除）。
//
// Run: node tests/device-switch-isolation.spec.mjs
import { chromium } from 'playwright-core';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import crypto from 'node:crypto';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');

let failures = 0;
let passes = 0;
function ok(name, cond, extra = '') {
  if (cond) passes++;
  else failures++;
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const sha256hex = (buf) => crypto.createHash('sha256').update(buf).digest('hex');
const MIME = {
  '.html': 'text/html',
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json',
  '.woff2': 'font/woff2',
};

// 1×1 红色 PNG (Device A) 与 1×1 蓝色 PNG (Device B)
const PNG_A = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==', 'base64');
const PNG_B = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPj/HwADBwIAMCbHYQAAAABJRU5ErkJggg==', 'base64');
// 1×1 绿色 PNG (NebLink A)
const PNG_NL_A = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==', 'base64');

const devices = {
  'dev-A': {
    id: 'dev-A',
    name: 'Device A',
    email: 'a@example.com',
    neblinkAvatarUrl: 'https://cdn.example.com/nl-a.png',
    neblinkAvatarBytes: PNG_NL_A,
    agentAvatarBytes: PNG_A,
    metaStatus: 200,
    displayName: 'Agent-Alpha',
    session: { id: 'sess-A', name: 'Session Alpha' },
    draft: 'draft-from-device-A',
  },
  'dev-B-empty': {
    id: 'dev-B',
    name: 'Device B',
    email: 'b@example.com',
    neblinkAvatarUrl: '',
    neblinkAvatarBytes: null,
    agentAvatarBytes: null,
    // 模拟切换设备时离线/探针尚未返回（503）：若未做设备隔离，旧版会直接渲染设备 A 的 localStorage 头像！
    metaStatus: 503,
    displayName: 'Agent-Beta',
    session: { id: 'sess-B', name: 'Session Beta' },
    draft: 'draft-from-device-B',
  },
  'dev-B-custom': {
    id: 'dev-B',
    name: 'Device B',
    email: 'b@example.com',
    neblinkAvatarUrl: '',
    neblinkAvatarBytes: null,
    agentAvatarBytes: PNG_B,
    metaStatus: 200,
    displayName: 'Agent-Beta',
    session: { id: 'sess-B', name: 'Session Beta' },
    draft: 'draft-from-device-B',
  },
};

let activeProfile = devices['dev-A'];
const seenAvatarUrls = [];

function wireUpWs(ws) {
  ws.onMessage((raw) => {
    let m;
    try { m = JSON.parse(raw); } catch { return; }
    if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
    if (m.type === 'getHistory') {
      ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0, total: 0 }));
      return;
    }
    if (m.type === 'listAgents') {
      ws.send(JSON.stringify({
        type: 'agentList',
        agents: [{ name: 'Nebula', displayName: activeProfile.displayName }],
      }));
      return;
    }
  });
  ws.send(JSON.stringify({
    type: 'configData',
    config: '{"features":{}}',
    configured: true,
    onboarding: 'done',
    models: [],
    defaults: {},
  }));
  ws.send(JSON.stringify({
    type: 'sessionList',
    sessions: [activeProfile.session],
    activeId: activeProfile.session.id,
    folders: [],
  }));
}

const server = createServer(async (req, res) => {
  try {
    const path = decodeURIComponent(new URL(req.url, 'http://x').pathname);
    const file = normalize(join(WEB, path === '/' ? 'index.html' : path));
    const body = await readFile(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(404);
    res.end('not found');
  }
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

async function setupRoutes(page) {
  await page.routeWebSocket('**/*', (ws) => wireUpWs(ws));
  await page.route('**/agents/Nebula/agent.json*', (r) => {
    return r.fulfill({
      status: 200,
      json: { name: 'Nebula', displayName: activeProfile.displayName },
    });
  });
  await page.route('**/api/**', (r) => {
    const u = new URL(r.request().url());
    const p = u.pathname;
    if (p === '/api/health') {
      return r.fulfill({ json: { ok: true, deviceId: activeProfile.id } });
    }
    if (p === '/api/portal/status') {
      return r.fulfill({ json: { boundHost: { deviceId: activeProfile.id } } });
    }
    if (p === '/api/neblink/status') {
      return r.fulfill({
        json: {
          loggedIn: true,
          device: {
            id: activeProfile.id,
            name: activeProfile.name,
            platform: 'windows',
            avatarUrl: activeProfile.neblinkAvatarUrl,
            email: activeProfile.email,
          },
          peers: [],
        },
      });
    }
    if (p === '/api/neblink/avatar') {
      seenAvatarUrls.push(u.pathname + u.search);
      if (!activeProfile.neblinkAvatarBytes) {
        return r.fulfill({ status: 404, json: { error: 'no avatar' } });
      }
      return r.fulfill({
        status: 200,
        body: activeProfile.neblinkAvatarBytes,
        headers: {
          'Content-Type': 'image/png',
          'Cache-Control': 'no-cache, private',
        },
      });
    }
    if (p === '/api/agents/Nebula/avatar/meta') {
      seenAvatarUrls.push(u.pathname + u.search);
      if (activeProfile.metaStatus !== 200) {
        return r.fulfill({ status: activeProfile.metaStatus, json: { error: 'unavailable' } });
      }
      if (!activeProfile.agentAvatarBytes) {
        return r.fulfill({ status: 404, json: { error: 'no custom avatar' } });
      }
      return r.fulfill({
        json: {
          sha256: sha256hex(activeProfile.agentAvatarBytes),
          updatedAt: Date.now(),
          displayName: activeProfile.displayName,
        },
      });
    }
    if (p === '/api/agents/Nebula/avatar' && r.request().method() === 'GET') {
      seenAvatarUrls.push(u.pathname + u.search);
      if (!activeProfile.agentAvatarBytes) {
        return r.fulfill({ status: 404, json: { error: 'no custom avatar' } });
      }
      return r.fulfill({
        status: 200,
        body: activeProfile.agentAvatarBytes,
        headers: {
          'Content-Type': 'image/png',
          'Cache-Control': 'no-cache, private',
        },
      });
    }
    return r.fulfill({ status: 200, json: {} });
  });
}

async function runViewportSuite(browser, label, viewport) {
  console.log(`\n=== Viewport: ${label} (${viewport.width}x${viewport.height}) ===`);
  const ctx = await browser.newContext({ viewport });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });

  try {
    // ── Step 1: Visit Device A ────────────────────────────────────────────────
    activeProfile = devices['dev-A'];
    seenAvatarUrls.length = 0;
    const pageA = await ctx.newPage();
    await setupRoutes(pageA);
    await pageA.goto(`${BASE}/?d=dev-A`, { waitUntil: 'domcontentloaded' });
    await pageA.waitForSelector('#agent-avatar-btn', { timeout: 10000 });
    await sleep(900);

    await pageA.locator('#input-bar textarea').fill(devices['dev-A'].draft);
    await sleep(300);

    const stateA = await pageA.evaluate(async (nlUrl) => {
      const { saveInputDraft } = await import('/js/sidebar.js');
      const { lookupAvatar, rememberAvatarProfile } = await import('/js/avatarCache.js');
      saveInputDraft('sess-A');
      rememberAvatarProfile(true, nlUrl);
      lookupAvatar(nlUrl);
      await new Promise((r) => setTimeout(r, 300));
      const img = document.querySelector('#agent-avatar-btn img.agent-avatar-img');
      return {
        hasImg: !!img,
        imgSrc: img ? img.getAttribute('src') : '',
        scopedAvatarA: localStorage.getItem('stand_dev_dev-A_agent_avatar_Nebula') || '',
        scopedDraftsA: localStorage.getItem('stand_dev_dev-A_input_drafts') || '',
        scopedNlAvatarA: localStorage.getItem('stand_dev_dev-A_avatar_cache') || '',
        bareAvatar: localStorage.getItem('stand_agent_avatar_Nebula') || '',
      };
    }, devices['dev-A'].neblinkAvatarUrl);

    ok(`[${label}] Device A renders custom avatar A`, stateA.hasImg && stateA.imgSrc.startsWith('data:') && stateA.imgSrc.includes(PNG_A.toString('base64')));
    ok(`[${label}] Device A stores avatar under device-scoped key`, !!stateA.scopedAvatarA && !stateA.bareAvatar, `scoped=${!!stateA.scopedAvatarA}, bare=${!!stateA.bareAvatar}`);
    ok(`[${label}] Device A avatar URLs carry ?d=dev-A`, seenAvatarUrls.some((u) => u.includes('d=dev-A')), `urls=${seenAvatarUrls.join(',')}`);
    await pageA.close();

    // ── Step 2: Switch to Device B (NO custom avatar, meta=503) on SAME origin ─
    activeProfile = devices['dev-B-empty'];
    seenAvatarUrls.length = 0;
    const pageB1 = await ctx.newPage();
    await setupRoutes(pageB1);
    await pageB1.goto(`${BASE}/?d=dev-B`, { waitUntil: 'domcontentloaded' });
    await pageB1.waitForSelector('#agent-avatar-btn', { timeout: 10000 });
    await sleep(900);

    const stateB1 = await pageB1.evaluate(async () => {
      const { lastKnownAvatarProfile } = await import('/js/avatarCache.js');
      const btn = document.querySelector('#agent-avatar-btn');
      const img = btn ? btn.querySelector('img.agent-avatar-img') : null;
      const logo = btn ? btn.querySelector('.agent-avatar-stand-logo') : null;
      const inp = document.querySelector('#input-bar textarea');
      const sessionItems = Array.from(document.querySelectorAll('.session-item, [data-session-id]')).map((el) => el.textContent || '');
      return {
        hasImg: !!img,
        imgSrc: img ? img.getAttribute('src') : '',
        hasLogo: !!logo,
        nlLastKnown: lastKnownAvatarProfile(),
        draftValue: inp ? inp.value : '',
        sessionText: sessionItems.join('|'),
        scopedAvatarAStillIntact: !!localStorage.getItem('stand_dev_dev-A_agent_avatar_Nebula'),
        scopedDraftsB: localStorage.getItem('stand_dev_dev-B_input_drafts') || '',
      };
    });

    ok(`[${label}] Device B (no avatar, offline/503) does NOT show Device A avatar`, !stateB1.hasImg && stateB1.imgSrc !== stateA.imgSrc, `hasImg=${stateB1.hasImg}`);
    ok(`[${label}] Device B (no avatar) falls back to stand logo`, stateB1.hasLogo);
    ok(`[${label}] Device B NebLink avatarCache has zero Device A residue`, stateB1.nlLastKnown === null);
    ok(`[${label}] Device B preserves Device A scoped avatar untouched`, stateB1.scopedAvatarAStillIntact);
    ok(`[${label}] Device B has zero draft residue from Device A`, !stateB1.draftValue.includes('draft-from-device-A'), `draft=${stateB1.draftValue}`);
    ok(`[${label}] Device B has zero session residue from Device A`, !stateB1.sessionText.includes('Session Alpha'), `sessions=${stateB1.sessionText}`);

    // Write Device B draft
    await pageB1.locator('#input-bar textarea').fill(devices['dev-B-empty'].draft);
    await pageB1.evaluate(async () => {
      const { saveInputDraft } = await import('/js/sidebar.js');
      saveInputDraft('sess-B');
    });
    await sleep(200);
    await pageB1.close();

    // ── Step 3: Device B with custom avatar B ─────────────────────────────────
    activeProfile = devices['dev-B-custom'];
    const pageB2 = await ctx.newPage();
    await setupRoutes(pageB2);
    await pageB2.goto(`${BASE}/?d=dev-B`, { waitUntil: 'domcontentloaded' });
    await pageB2.waitForSelector('#agent-avatar-btn', { timeout: 10000 });
    await sleep(900);

    const stateB2 = await pageB2.evaluate(() => {
      const img = document.querySelector('#agent-avatar-btn img.agent-avatar-img');
      return {
        hasImg: !!img,
        imgSrc: img ? img.getAttribute('src') : '',
        scopedAvatarB: localStorage.getItem('stand_dev_dev-B_agent_avatar_Nebula') || '',
      };
    });
    ok(`[${label}] Device B (custom avatar B) renders avatar B`, stateB2.hasImg && stateB2.imgSrc.startsWith('data:') && stateB2.imgSrc.includes(PNG_B.toString('base64')));
    ok(`[${label}] Device B avatar strictly differs from Device A avatar`, stateB2.imgSrc !== stateA.imgSrc);
    ok(`[${label}] Device B stores avatar in its own scoped key`, !!stateB2.scopedAvatarB);
    await pageB2.close();

    // ── Step 4: Switch back to Device A, verify Device A state intact ─────────
    activeProfile = devices['dev-A'];
    const pageA2 = await ctx.newPage();
    await setupRoutes(pageA2);
    await pageA2.goto(`${BASE}/?d=dev-A`, { waitUntil: 'domcontentloaded' });
    await pageA2.waitForSelector('#agent-avatar-btn', { timeout: 10000 });
    await sleep(900);

    const stateA2 = await pageA2.evaluate(() => {
      const img = document.querySelector('#agent-avatar-btn img.agent-avatar-img');
      const inp = document.querySelector('#input-bar textarea');
      return {
        hasImg: !!img,
        imgSrc: img ? img.getAttribute('src') : '',
        draftValue: inp ? inp.value : '',
        scopedDraftsA: localStorage.getItem('stand_dev_dev-A_input_drafts') || '',
        scopedDraftsB: localStorage.getItem('stand_dev_dev-B_input_drafts') || '',
      };
    });
    ok(`[${label}] Switch back to Device A restores avatar A`, stateA2.hasImg && stateA2.imgSrc === stateA.imgSrc);
    ok(`[${label}] Switch back to Device A restores draft A without Device B residue`,
      (stateA2.draftValue === devices['dev-A'].draft || stateA2.scopedDraftsA.includes(devices['dev-A'].draft))
        && !stateA2.scopedDraftsA.includes(devices['dev-B-empty'].draft)
        && !stateA2.draftValue.includes(devices['dev-B-empty'].draft),
      `draft=${stateA2.draftValue}, scopedA=${stateA2.scopedDraftsA}`);
    await pageA2.close();
  } finally {
    await ctx.close();
  }
}

const browser = await chromium.launch();
try {
  await runViewportSuite(browser, 'desktop', { width: 1440, height: 900 });
  await runViewportSuite(browser, 'mobile', { width: 390, height: 844 });
} finally {
  await browser.close();
  server.close();
}

console.log(`\nSUMMARY: ${passes} PASS, ${failures} FAIL`);
process.exit(failures > 0 ? 1 : 0);
