// memory-panel-entries.spec.mjs — 记忆面板条目面判据（memory-panel 批 2026-12-06）
//
// 判据来源（作者 08:45 问「为什么手机端看还是只有两种记忆 soul.md呢」）：
//   · 条目数 = 2（智能体形象 / 用户形象），来源 = 落盘双形象文件口径
//     （Soul.md:9-12「记忆口径（作者 2026-12-02 21:45 令）」：Soul.md 只写 Spider 形象、
//      User.md 只写用户形象；事实在 profile-db，不进本面板）。
//   · 条目名必须指向**真实读写的文件**：agent scope 的读写目标 =
//     MemoryStore.soulMemoryPath（Soul.md，MemoryStore.scala:41），
//     user scope = userMemoryPath（User.md，MemoryStore.scala:38）；
//     面板标签写 memory.md = 指向一个本面板从不读写的文件（Memory.md 是 case 导航图，
//     账本双库与Memory地图合流设计__20261204_173500.md:64）。本判据锁死这一点。
//   · 手机面卡读态（mobile/memoryFace.js）与桌面面编辑器（memory.js + index.html）
//     同属一份 #memory-modal：手机出卡、桌面出 textarea，二者都须「可见可点、点开有内容」。
//
// 数据面 = WS 夹具（getMemory → memoryData），零后端、零 sbt。
// Run: node <stand>/node_modules/@playwright/test/cli.js test tests/memory-panel-entries.spec.mjs

import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = join(HERE, '..', 'src', 'main', 'resources', 'web');
// 证据目录：<project>/.stand/tmp/<wt>/evidence（工作树检出之外）。
const EVIDENCE = process.env.MP_EVIDENCE
  || join(HERE, '..', '..', '..', 'tmp', 'memory-panel-20261206', 'evidence');

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'mpanel-root-session';

// 静态面全由 route 夹具应答，Service Worker 无意义且在 route 夹具下会报
// 「An unknown error occurred when fetching the script.」——整文件禁用 SW，
// 使「零控制台错误」判据只反映真实页面缺陷。
test.use({ serviceWorkers: 'block' });

// 与生产落盘同形：Soul.md = 形象页（含「记忆口径」节），User.md = 用户形象。
const SOUL_MD = [
  '# Soul.md',
  '> Spider 的形象与行为准则',
  '',
  '## 记忆口径（作者 2026-12-02 21:45 令）',
  '- 这个文件只写 Spider 的形象；`User.md` 只写用户的形象。',
  '',
  '## 自我认知',
  '- 名字：Spider',
].join('\n');
const USER_MD = '## 沟通偏好\n回复保持简短。';

async function boot(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    // 引擎静态面：agent 注册元数据由引擎路由出（非 web 目录文件），mock 掉避免 404 噪声。
    if (p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let parsed;
      try { parsed = JSON.parse(raw); } catch { return; }
      if (parsed.type === 'getConfig') sendConfig();
      else if (parsed.type === 'getSessions' || parsed.type === 'listSessions') sendSessions();
      else if (parsed.type === 'getMemory') {
        ws.send(JSON.stringify({ type: 'memoryData', scope: parsed.scope, content: parsed.scope === 'user' ? USER_MD : SOUL_MD }));
      } else if (parsed.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: parsed.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
  });
  // ?nfsw=0 = SW 逃生门（swReg.js:10）：静态面已由 route 夹具应答，关掉 SW 免注册噪声。
  await page.goto('http://localhost:1/?nfsw=0');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

/** 开合并面板并用「记忆」页签进入记忆分区（手机/桌面同一入口）。 */
async function openMemoryPane(page) {
  await page.locator('#agent-avatar-btn').click();
  await expect(page.locator('#memory-overlay')).toHaveClass(/on/);
  await expect(page.locator('#memory-modal')).toBeVisible();
  await page.locator('.merged-tab[data-pane="memory"]').click();
  await page.waitForTimeout(400);
}

function watchErrors(page) {
  const errors = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  page.on('console', (m) => { if (m.type() === 'error') errors.push(`console: ${m.text()}`); });
  page.on('response', (r) => { if (r.status() >= 400) errors.push(`http ${r.status()}: ${r.url()}`); });
  page.on('requestfailed', (r) => errors.push(`failed: ${r.url()} ${r.failure()?.errorText}`));
  return errors;
}

async function shot(page, name) {
  mkdirSync(EVIDENCE, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE, name), animations: 'disabled' });
}

// ── 手机面 390×844（作者手机档） ────────────────────────────────────────────
test.describe('手机 390×844', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true });

  for (const scheme of ['dark', 'light']) {
    test(`条目面：两条形象条目 可见可点 点开有内容（${scheme}）`, async ({ page }) => {
      await page.emulateMedia({ colorScheme: scheme });
      const errors = watchErrors(page);
      await boot(page);
      await openMemoryPane(page);

      // ① 条目数 = 2（设计口径：两条形象条目，不塞第三类）。
      const tabs = page.locator('.memory-tab');
      await expect(tabs).toHaveCount(2);

      // ② 条目名 = 真实读写文件（Soul.md / User.md），不得再指向本面板不读的 memory.md。
      expect(await tabs.nth(0).textContent()).toBe('智能体 · Soul.md');
      expect(await tabs.nth(1).textContent()).toBe('用户 · User.md');

      // ③ 每条可见可点，且点开有内容（卡面正文非空 + 卡脚指向同一文件）。
      for (const [i, file] of [[0, 'Soul.md'], [1, 'User.md']]) {
        const tab = tabs.nth(i);
        await expect(tab).toBeVisible();
        await tab.click();
        await expect(tab).toHaveClass(/active/);
        await page.waitForTimeout(250);

        const cards = page.locator('.mh-memory-card');
        expect(await cards.count(), `${file} 条目应至少有 1 张内容卡`).toBeGreaterThan(0);
        const body = (await page.locator('.mh-memory-cards').innerText()).trim();
        expect(body.length, `${file} 条目点开必须有内容`).toBeGreaterThan(0);
        expect(await cards.first().locator('.mh-memory-card-title').textContent()).toBeTruthy();
        expect(await cards.first().locator('.mh-memory-card-foot').textContent()).toBe(file);
      }

      // 内容锚点：agent 条目必须显示 Soul.md 的形象正文。
      await tabs.nth(0).click();
      await page.waitForTimeout(200);
      await expect(page.locator('.mh-memory-cards')).toContainText('Spider 的形象与行为准则');

      expect(errors).toEqual([]);
      await shot(page, `记忆面板-手机390-${scheme}.png`);
    });
  }
});

// ── 桌面 1440×900（同一 #memory-modal：桌面出编辑器，不出手机卡） ─────────────
test.describe('桌面 1440×900', () => {
  test.use({ viewport: { width: 1440, height: 900 } });

  test('条目面：两条形象条目 可见可点 点开有内容', async ({ page }) => {
    await page.emulateMedia({ colorScheme: 'dark' });
    const errors = watchErrors(page);
    await boot(page);
    await openMemoryPane(page);

    const tabs = page.locator('.memory-tab');
    await expect(tabs).toHaveCount(2);
    // 桌面 tab 文案为页面静态原文（Agent/User，从不曾显示文件名）——只锁「可见可点」。
    await expect(tabs.nth(0)).toBeVisible();
    await expect(tabs.nth(1)).toBeVisible();
    // 手机卡面是手机层自建件，桌面零出现（同一实现的边界证据）。
    await expect(page.locator('#mh-memory-cards')).toHaveCount(0);

    const input = page.locator('#memory-content-input');
    for (const [i, anchor] of [[0, 'Spider 的形象与行为准则'], [1, '回复保持简短']]) {
      const tab = tabs.nth(i);
      await tab.click();
      await expect(tab).toHaveClass(/active/);
      await expect(input).toBeVisible();
      await expect.poll(async () => (await input.inputValue()).trim().length, { timeout: 5000 }).toBeGreaterThan(0);
      expect(await input.inputValue()).toContain(anchor);
    }

    expect(errors).toEqual([]);
    await shot(page, '记忆面板-桌面1440.png');
  });
});
