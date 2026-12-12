// mention-bot-owner-icon.spec.mjs — 作者令 2026-12-12 三件套门禁（真 Chromium + 真 web 树）：
//   ① 全局 Bot 归属图标统一：`#` 关联项目候选行的归属 Bot 必须是**统一身份胶囊**
//      （components/botIdentityPill.js 的 `renderBotAvatarNode` 像素头像 + 名字），
//      与 `@` 补全弹层里 Bot 行用的是**同一个头像渲染器**（同一 svg 签名/画布），
//      不再是「一行纯文字徽标」；
//   ② `#` 关联项目的用户视角**不出现 token 地址**：workspace 文件路径与本机设备 GUID
//      （36 位 token，如 `5c5118fd-503e-5e9c-b20e-2e17c048c58d`）不进可见文本，
//      行内只剩「项目名 / 项目简介 / 归属 Bot / 只读」；
//   ③ `@` 补全的类别徽标一律中文文案（智能体/好友/群聊/设备），不得回显
//      `bot|friend|group|device` 原始枚举键，也不得回显 `mention.*` 词条键名
//      （i18n.js:32 缺键时 t() 原样返回键名 —— 那正是作者看到的「kind 还是代码的」）。
//
// 面 = 桌面/手机 × 亮/暗四档，逐档出实拍图（evidence 目录）。
// 零后端：page.route 静态面 + WS 帧桩，不碰 :6138。

import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'task-4658-839a9f6f', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

// 真机形状夹具：本机项目的 `device` 就是 36 位设备 token（见 <dataRoot>/projects/stand/project.json
// 的 `device` 字段）；这是作者截图里「token 地址」的本体。
const SELF_DEVICE_TOKEN = '5c5118fd-503e-5e9c-b20e-2e17c048c58d';
const PEER_DEVICE_TOKEN = 'c4a9bee4-7d2a-5f31-a0cc-9c1e4471b0d3';
const ALPHA_WORKSPACE = 'D:\\stand\\proj-alpha';
const BETA_WORKSPACE = '/Users/kaiyu/proj-beta';

const PROJECTS = [
  {
    id: 'proj-alpha',
    name: 'proj-alpha',
    workspace: ALPHA_WORKSPACE,
    agentFile: 'AGENTS.md',
    description: 'Alpha 核心后端与网关项目，负责 WS 路由与会话编排。',
    createdAt: 1700000003000,
    device: SELF_DEVICE_TOKEN,
    local: true,
    botIds: ['bot-alpha'],
    botNames: ['AlphaBot'],
    bots: [{ id: 'bot-alpha', name: 'AlphaBot', isDefault: true }],
  },
  {
    id: 'proj-beta',
    name: 'proj-beta',
    workspace: BETA_WORKSPACE,
    agentFile: 'AGENTS.md',
    description: 'Beta 文档与知识库项目。',
    createdAt: 1700000002000,
    device: PEER_DEVICE_TOKEN,
    local: false,
    botIds: ['bot-beta'],
    botNames: ['BetaBot'],
    bots: [{ id: 'bot-beta', name: 'BetaBot', isDefault: false }],
  },
];

const BOTS = [
  {
    id: 'bot-alpha',
    name: 'AlphaBot',
    intro: '代码与构建助手',
    sessionId: 'bot-sess-alpha',
    avatar: {
      palette: ['#111827', '#FACC15', '#F97316'],
      pattern: ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'],
    },
    isDefault: true,
    projectIds: ['proj-alpha'],
    updatedAt: 1700000003000,
  },
  {
    id: 'bot-beta',
    name: 'BetaBot',
    intro: '文档与测试助手',
    sessionId: 'bot-sess-beta',
    avatar: { color: '#6366f1', pattern: [] },
    isDefault: false,
    projectIds: ['proj-beta'],
    updatedAt: 1700000002000,
  },
];

const FRIENDS = [{ userId: 'u-1', name: '张三', remark: '老张', neblinkId: 'zhangsan' }];
const GROUPS = [{ groupId: 'g-1', conversationId: 'g-1', title: '研发群', memberCount: 8 }];

const SESSIONS = [
  { id: 'temp-sess-1', name: '临时对话', agentName: 'temp', sessionKind: 'temp', lastMessageAt: 1700000006000, lastPreview: '最近消息' },
  { id: 'bot-sess-alpha', name: 'AlphaBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-alpha', lastMessageAt: 1700000005000, lastPreview: '最近消息' },
];

/** 中文字面标签白名单（`@` 补全类别徽标唯一合法取值）。 */
const KIND_LABELS = ['智能体', '好友', '群聊', '设备'];
/** 原始枚举键 / 词条键名 —— 出现在可见文本里即判失败。 */
const CODE_KIND_RE = /^(bot|friend|group|device|readonly)$|mention\./;

async function bootFace(browser, { mobile, theme }) {
  const ctx = await browser.newContext({
    viewport: mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 },
    deviceScaleFactor: 1,
  });
  await ctx.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', {
        value: () => Promise.resolve(),
        configurable: true,
      });
    }
  }, theme);

  const page = await ctx.newPage();
  /** @type {string[]} */
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));
  /** @type {Array<{type?: string, text?: string, timestamp?: number}>} */
  const historyMessages = [];

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: SELF_DEVICE_TOKEN, name: 'DESKTOP-SPE3UDA' },
          peers: [{ deviceId: PEER_DEVICE_TOKEN, deviceName: 'KAI', online: true }],
        },
      });
    }
    if (p === '/api/bots') return route.fulfill({ json: { bots: BOTS } });
    if (p === '/api/projects') return route.fulfill({ json: { projects: PROJECTS, unmounted: [] } });
    if (p === '/api/friends') return route.fulfill({ json: { friends: FRIENDS, incoming: [], outgoing: [] } });
    if (p === '/api/groups') return route.fulfill({ json: GROUPS });
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(normalize(web))) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({
        status: 200,
        contentType: MIME[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.send(JSON.stringify({ type: 'sessionList', sessions: SESSIONS, folders: [], activeId: 'temp-sess-1' }));
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
        else if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
        else if (msg.type === 'getHistory') {
          // requestId 回显 = 收帧判据（chat/historyPagination.js:94 matchHistoryResponse）。
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId || 'temp-sess-1',
            requestId: msg.requestId || undefined,
            messages: historyMessages,
            hasMore: false,
            offset: 0,
            total: historyMessages.length,
          }));
        } else if (msg.type === 'switchSession' && msg.sessionId) {
          ws.send(JSON.stringify({ type: 'sessionSwitched', sessionId: msg.sessionId }));
        } else if (typeof msg.content === 'string') {
          // 回执腿：发出的消息进历史并回 done（供「点开项目 chip → 项目简介卡」这一段使用）。
          historyMessages.push({ type: 'user', text: msg.content, timestamp: Date.now() });
          ws.send(JSON.stringify({ type: 'done', sessionId: msg.sessionId || 'temp-sess-1' }));
        }
      } catch { /* 非 JSON 帧忽略 */ }
    });
  });

  await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#input', { state: 'visible', timeout: 20000 });
  await page.evaluate((th) => document.documentElement.setAttribute('data-theme', th), theme);
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 15000 });
    const convRow = page.locator('#fm-conversations [data-session-id="temp-sess-1"]').first();
    await convRow.waitFor({ state: 'visible', timeout: 10000 });
    await convRow.click();
    await page.waitForSelector('#input', { state: 'visible', timeout: 10000 });
  }
  // 预热点：清单到达才有候选（共享 TTL 缓存 + 单飞请求）。
  await page.waitForTimeout(600);
  return { ctx, page, pageErrors };
}

const FACES = [
  { label: 'desktop-light', mobile: false, theme: 'light' },
  { label: 'desktop-dark', mobile: false, theme: 'dark' },
  { label: 'mobile-light', mobile: true, theme: 'light' },
  { label: 'mobile-dark', mobile: true, theme: 'dark' },
];

for (const face of FACES) {
  test(`mention faces unify bot owner icon, hide project token address, keep kind labels Chinese — ${face.label}`, async ({ browser }) => {
    const { ctx, page, pageErrors } = await bootFace(browser, face);
    try {
      const input = page.locator('#input');
      const dropdown = page.locator('#mention-dropdown');

      await input.click();
      await input.fill('#');
      await dropdown.waitFor({ state: 'visible', timeout: 10000 });
      await page.waitForTimeout(500);

      const hashRows = await page.evaluate(() => {
        const dd = document.querySelector('#mention-dropdown');
        const rows = Array.from(dd?.querySelectorAll('.mention-item') || []);
        const avSig = (root) => {
          const svg = root.querySelector('svg');
          const img = root.querySelector('img');
          return {
            svgClass: svg ? svg.getAttribute('class') || '' : '',
            svgViewBox: svg ? svg.getAttribute('viewBox') || '' : '',
            hasImg: !!img,
          };
        };
        return {
          on: !!dd?.classList.contains('on'),
          groupTitle: dd?.querySelector('.dd-group-title')?.textContent || '',
          rows: rows.map((el) => {
            const pill = el.querySelector('.mention-badges .bot-identity-pill');
            const av = pill?.querySelector('.bot-identity-pill-av');
            const nameEl = pill?.querySelector('.bot-identity-pill-name');
            const plainBotBadges = Array.from(el.querySelectorAll('.mention-badge[data-mention-kind="bot"]')).length;
            const pathEl = el.querySelector('.mention-path');
            const pillRect = pill?.getBoundingClientRect();
            const avRect = av?.getBoundingClientRect();
            const nameRect = nameEl?.getBoundingClientRect();
            return {
              projectName: el.querySelector('.mention-name')?.textContent?.trim() || '',
              visibleText: el.innerText.replace(/\n/g, ' · '),
              fullText: el.textContent || '',
              subtitle: pathEl?.textContent?.trim() || '',
              pill: pill ? {
                botId: pill.getAttribute('data-bot-id') || '',
                name: nameEl?.textContent?.trim() || '',
                avBox: avRect ? [Math.round(avRect.width), Math.round(avRect.height)] : null,
                avSig: av ? avSig(av) : null,
                // 头像与名字必须横向相邻且同一行高（= 「头像 + 名字」胶囊，不是散件）
                sameRow: !!(avRect && nameRect && Math.abs((avRect.top + avRect.height / 2) - (nameRect.top + nameRect.height / 2)) <= 1.5
                  && avRect.right <= nameRect.left + 0.5),
                pillBox: pillRect ? [Math.round(pillRect.width), Math.round(pillRect.height)] : null,
              } : null,
              plainBotBadges,
            };
          }),
        };
      });

      expect(hashRows.on, `# 弹层未打开（${face.label}）`).toBe(true);
      // 前置：`#` 触发的是项目 provider（而不是同字符的待办 provider）
      expect(hashRows.groupTitle).toBe('项目');
      expect(hashRows.rows.length).toBe(2);

      for (const row of hashRows.rows) {
        // ① 归属 Bot = 统一身份胶囊（头像 + 名字），不再有纯文字 Bot 徽标
        expect(row.plainBotBadges, `row ${row.projectName}: 归属 Bot 不得退回纯文字徽标`).toBe(0);
        expect(row.pill, `row ${row.projectName}: 缺少统一 Bot 身份胶囊`).not.toBeNull();
        expect(row.pill.botId).toBeTruthy();
        expect(row.pill.name.length).toBeGreaterThan(0);
        expect(row.pill.avSig.svgViewBox).toBe('0 0 11 11'); // renderBotAvatarNode 的像素画布
        expect(row.pill.avSig.svgClass).toContain('bot-avatar-svg');
        expect(row.pill.avBox[0]).toBeGreaterThan(0);
        expect(row.pill.avBox[0]).toBe(row.pill.avBox[1]);
        expect(row.pill.sameRow, `row ${row.projectName}: 头像与名字必须同排相邻`).toBe(true);

        // ② 用户视角不出现 token 地址：无 workspace 路径、无 36 位设备 token
        expect(row.visibleText).not.toContain(SELF_DEVICE_TOKEN);
        expect(row.visibleText).not.toContain(PEER_DEVICE_TOKEN);
        expect(row.visibleText).not.toContain(ALPHA_WORKSPACE);
        expect(row.visibleText).not.toContain(BETA_WORKSPACE);
        expect(row.fullText).not.toMatch(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-/i);
        // 行内次级文案 = 项目简介（人话），不是路径
        expect(row.subtitle.length).toBeGreaterThan(0);
        expect(row.subtitle).not.toContain('\\');
        expect(row.subtitle).not.toContain('/Users');
        // ③ 类别文案同样不得漏出代码态标识
        expect(row.visibleText).not.toMatch(/mention\./);

        const expectedBot = row.projectName === 'proj-alpha' ? 'AlphaBot' : 'BetaBot';
        expect(row.pill.name).toBe(expectedBot);
      }

      await page.screenshot({ path: join(evidenceDir, `01-hash-project-dropdown-${face.label}.png`) });

      // ── `@` 补全：类别徽标中文 + Bot 行头像与 `#` 行同源 ──────────────
      await input.fill('@');
      await dropdown.waitFor({ state: 'visible', timeout: 10000 });
      await page.waitForTimeout(600);

      const atRows = await page.evaluate(() => {
        const dd = document.querySelector('#mention-dropdown');
        const rows = Array.from(dd?.querySelectorAll('.mention-item') || []);
        return rows.map((el) => {
          const svg = el.querySelector('.mention-avatar svg');
          return {
            kind: el.getAttribute('data-mention-kind') || '',
            name: el.querySelector('.mention-name')?.textContent?.trim() || '',
            badges: Array.from(el.querySelectorAll('.mention-badge')).map((b) => (b.textContent || '').trim()),
            visibleText: el.innerText.replace(/\n/g, ' · '),
            avatarSvgClass: svg ? svg.getAttribute('class') || '' : '',
            avatarSvgViewBox: svg ? svg.getAttribute('viewBox') || '' : '',
          };
        });
      });

      expect(atRows.length).toBeGreaterThanOrEqual(4); // bot + friend + group + device
      const kinds = new Set(atRows.map((r) => r.kind));
      for (const k of ['bot', 'friend', 'group', 'device']) {
        expect(kinds.has(k), `@ 弹层缺少 ${k} 行`).toBe(true);
      }
      for (const row of atRows) {
        expect(row.badges.length).toBeGreaterThan(0);
        for (const text of row.badges) {
          expect(KIND_LABELS, `徽标「${text}」不是中文标签（${face.label}/${row.kind}）`).toContain(text);
          expect(text, `徽标「${text}」像代码标识`).not.toMatch(CODE_KIND_RE);
        }
        expect(row.visibleText).not.toMatch(/mention\./);
      }
      // Bot 行头像与 `#` 行胶囊头像同渲染器（同一像素画布 + 同一 svg 类族）
      const botRow = atRows.find((r) => r.kind === 'bot');
      expect(botRow.avatarSvgViewBox).toBe('0 0 11 11');
      expect(botRow.avatarSvgClass).toContain('bot-avatar-svg');

      await page.screenshot({ path: join(evidenceDir, `02-at-mention-dropdown-${face.label}.png`) });

      // ── 详情面（点开 `#` 项目 chip → 项目简介卡）同一条用户视角纪律：设备段给名字/本机，
      //    不印 36 位设备 token；工作区路径仍留在详情面（它不是 token，是文档级定位）。
      await input.fill('#proj-alpha 请检查一下构建');
      await page.waitForTimeout(120);
      await page.keyboard.press('Enter');
      const tag = page.locator('.mention-tag[data-project="proj-alpha"]').first();
      await tag.waitFor({ state: 'visible', timeout: 8000 });
      await tag.click();
      const card = page.locator('.document-term-card');
      await card.waitFor({ state: 'visible', timeout: 8000 });
      const cardMeta = (await card.locator('.document-term-meta').innerText()).replace(/\s+/g, ' ');
      expect(cardMeta, '项目简介卡不得印设备 token').not.toContain(SELF_DEVICE_TOKEN);
      expect(cardMeta, '项目简介卡设备段应给设备名').toContain('DESKTOP-SPE3UDA');
      expect(cardMeta).not.toMatch(/mention\./);
      await page.screenshot({ path: join(evidenceDir, `03-project-term-card-${face.label}.png`) });
      await page.keyboard.press('Escape');

      expect(pageErrors, pageErrors.join('; ')).toEqual([]);
    } finally {
      await ctx.close();
    }
  });
}
