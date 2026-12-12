import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(
  rootDir,
  '..',
  '..',
  'tmp',
  'at-bot-hash-project-20261208',
  'evidence'
);
mkdirSync(evidenceDir, { recursive: true });

const mime = {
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

const PROJECTS = [
  {
    name: 'proj-alpha',
    workspace: 'D:\\stand\\proj-alpha',
    agentFile: 'AGENTS.md',
    description: 'Alpha 核心后端与网关项目，负责 WS 路由与会话编排。',
    createdAt: 1700000003000,
    device: 'DESKTOP-SPE3UDA',
    local: true,
    botIds: ['bot-alpha'],
    botNames: ['AlphaBot'],
  },
  {
    name: 'proj-beta',
    workspace: 'D:\\stand\\proj-beta',
    agentFile: 'AGENTS.md',
    description: 'Beta 文档与知识库项目。',
    createdAt: 1700000002000,
    device: 'KAI',
    local: false,
    botIds: ['bot-beta'],
    botNames: ['BetaBot'],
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
    avatarUrl: '/api/bots/bot-beta/avatar-missing.png',
    avatar: { color: '#6366f1', pattern: [] },
    isDefault: false,
    projectIds: ['proj-beta'],
    updatedAt: 1700000002000,
  },
];

const SESSIONS = [
  { id: 'temp-sess-1', name: '临时对话', agentName: 'temp', sessionKind: 'temp', lastMessageAt: 1700000006000, lastPreview: '最近消息' },
  { id: 'bot-sess-alpha', name: 'AlphaBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-alpha', lastMessageAt: 1700000005000, lastPreview: '最近消息' },
];

let failures = 0;
function ok(label, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${label}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}

async function setupContext(browser, { mobile, theme }) {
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
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error' || m.type() === 'warn') console.log('CONSOLE:', m.type(), m.text()); });

  const historyMessages = [
    {
      type: 'ai',
      text: '已收到，请 @BetaBot 跟进 #proj-beta 的文档校验（参考任务 #692）。',
      timestamp: 1700000004000,
    },
  ];

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'DESKTOP-SPE3UDA', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/bots/bot-beta/avatar-missing.png') {
      return route.fulfill({ status: 404, body: 'missing' });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: BOTS } });
    }
    if (p === '/api/projects') {
      return route.fulfill({ json: { projects: PROJECTS, unmounted: [] } });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(normalize(web))) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      console.log('404_ROUTE:', p);
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: SESSIONS,
      folders: [],
      activeId: 'bot-sess-alpha',
    }));
    // requestId 必须回显：chat/historyPagination.js:94 matchHistoryResponse 以
    // 「activeRequestId === msg.requestId」为收帧判据，不回显的帧被当作陈旧帧丢弃
    // ⇒ 首屏历史永不落 DOM（本 spec 在基线提交 437710ecc 上就一直红在这一条）。
    const sendHistory = (sid, requestId) => {
      console.log('SEND_HISTORY:', sid, requestId || '');
      ws.send(JSON.stringify({
        type: 'historyPage',
        sessionId: sid,
        requestId: requestId || undefined,
        messages: historyMessages,
        hasMore: false,
        offset: 0,
        total: historyMessages.length,
      }));
    };
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
        else if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
        else if (msg.type === 'getHistory') sendHistory(msg.sessionId || 'temp-sess-1', msg.requestId);
        else if (msg.type === 'switchSession' && msg.sessionId) {
          ws.send(JSON.stringify({ type: 'sessionSwitched', sessionId: msg.sessionId }));
          sendHistory(msg.sessionId, msg.requestId);
        } else if (typeof msg.content === 'string') {
          historyMessages.push({ type: 'user', text: msg.content, timestamp: Date.now() });
          ws.send(JSON.stringify({ type: 'done', sessionId: msg.sessionId || 'temp-sess-1' }));
        }
      } catch {}
    });
  });

  await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#input', { state: 'visible', timeout: 15000 });
  await page.evaluate((th) => document.documentElement.setAttribute('data-theme', th), theme);
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    const convRow = page.locator('#fm-conversations [data-session-id="temp-sess-1"]').first();
    await convRow.waitFor({ state: 'visible', timeout: 10000 });
    await convRow.click();
    await page.waitForSelector('#input', { state: 'visible', timeout: 10000 });
  }
  try {
    await page.waitForFunction(() => document.querySelectorAll('.bot-mention-tag').length > 0, null, { timeout: 5000 });
  } catch (err) {
    const dbg = await page.evaluate(async () => {
      const { chatViews } = await import('/js/chatView.js');
      const state = (await import('/js/state.js')).default;
      const { getCachedBots } = await import('/js/botMode.js');
      return {
        activeSessionId: state.activeSessionId,
        primarySid: chatViews.primary?.sessionId,
        pendingInit: chatViews.primary?.pagination?.pendingInitialLoad,
        botsCount: getCachedBots().length,
        chatChildren: document.querySelector('#chat')?.children.length,
      };
    });
    console.error('DEBUG_BOOT:', dbg, 'pageErrors:', pageErrors);
    throw err;
  }
  return { ctx, page, pageErrors };
}

const browser = await chromium.launch();
try {
  for (const mobile of [false, true]) {
    for (const theme of ['light', 'dark']) {
      const prefix = `${mobile ? 'mobile' : 'desktop'}-${theme}`;
      const { ctx, page, pageErrors } = await setupContext(browser, { mobile, theme });
      const input = page.locator('#input');
      const dropdown = page.locator('#mention-dropdown');

      // 1. 输入 `@` 触发 Bot 补全列表（头像 + 名字 + 简介）
      await input.click();
      await input.fill('@');
      await dropdown.waitFor({ state: 'visible', timeout: 5000 });
      const botCheck = await page.evaluate(() => {
        const dd = document.querySelector('#mention-dropdown');
        const items = Array.from(dd?.querySelectorAll('.mention-item') || []);
        return {
          on: !!dd?.classList.contains('on'),
          names: items.map((i) => i.querySelector('.mention-name')?.textContent),
          avatars: items.filter((i) => i.querySelector('.mention-avatar svg, .mention-avatar img, .mention-avatar .bot-mention-avatar-fallback')).length,
          paths: items.map((i) => i.querySelector('.mention-path')?.textContent),
        };
      });
      ok(`${prefix}: @ opens Bot dropdown with avatars & intro`,
        botCheck.on && botCheck.names.includes('AlphaBot') && botCheck.avatars >= 2 && botCheck.paths.includes('代码与构建助手'),
        JSON.stringify(botCheck));
      await page.screenshot({ path: join(evidenceDir, `${prefix}-01-at-bot-dropdown.png`) });

      // 2. 输入 `#` 触发项目补全列表（名称 + 项目简介 + 归属 Bot 统一胶囊），且 #692 / #fff 不触发
      //    作者令 2026-12-12：归属 Bot 不再是一行纯文字徽标（统一 Bot 身份胶囊），
      //    workspace 路径与设备 token 不再进可见文本（`js/mentionComplete.js` 行内只留人话）。
      await input.fill('#692');
      await page.waitForTimeout(100);
      const digitBlocked = await page.evaluate(() => !document.querySelector('#mention-dropdown')?.classList.contains('on'));
      await input.fill('#fff');
      await page.waitForTimeout(100);
      const hexBlocked = await page.evaluate(() => !document.querySelector('#mention-dropdown')?.classList.contains('on'));
      await input.fill('#');
      await dropdown.waitFor({ state: 'visible', timeout: 5000 });
      const projCheck = await page.evaluate(() => {
        const dd = document.querySelector('#mention-dropdown');
        const items = Array.from(dd?.querySelectorAll('.mention-item') || []);
        return {
          on: !!dd?.classList.contains('on'),
          names: items.map((i) => i.querySelector('.mention-name')?.textContent),
          botPills: items.map((i) => i.querySelector('.mention-badges .bot-identity-pill .bot-identity-pill-name')?.textContent || ''),
          hasBotAvatar: items.filter((i) => i.querySelector('.mention-badges .bot-identity-pill-av svg, .mention-badges .bot-identity-pill-av img')).length,
          paths: items.map((i) => i.querySelector('.mention-path')?.textContent || ''),
        };
      });
      ok(`${prefix}: # opens Project dropdown with intro/bot pill & blocks #692/#fff`,
        digitBlocked && hexBlocked && projCheck.on && projCheck.names.includes('proj-alpha') &&
        projCheck.botPills.includes('AlphaBot') && projCheck.hasBotAvatar >= 2 &&
        projCheck.paths.every((p) => !/DESKTOP-SPE3UDA|KAI|\\|\/Users/.test(p)),
        JSON.stringify(projCheck));
      await page.screenshot({ path: join(evidenceDir, `${prefix}-02-hash-project-dropdown.png`) });

      // 3. 选中 @AlphaBot 后输入框内显示 Bot 头像 + 名字芯片，并验退格整块删除
      await input.fill('@Al');
      await dropdown.waitFor({ state: 'visible', timeout: 5000 });
      await page.keyboard.press('Enter');
      await page.waitForTimeout(100);
      const chipCheck = await page.evaluate(() => {
        const chips = Array.from(document.querySelectorAll('#composer-bot-chips .composer-bot-chip'));
        const chip = chips[0];
        const avatar = chip?.querySelector('svg, img, .bot-mention-avatar-fallback');
        const nameEl = chip?.querySelector('.composer-bot-chip-name');
        const rmEl = chip?.querySelector('.composer-bot-chip-remove');
        const cy = (el) => {
          if (!el) return null;
          const r = el.getBoundingClientRect();
          return r.top + r.height / 2;
        };
        const chipCy = cy(chip);
        const avatarCy = cy(avatar);
        const nameCy = cy(nameEl);
        const rmCy = cy(rmEl);
        return {
          inputVal: /** @type {HTMLTextAreaElement} */ (document.querySelector('#input')).value,
          count: chips.length,
          text: nameEl?.textContent,
          hasAvatar: !!avatar,
          avatarVsNameDy: avatarCy !== null && nameCy !== null ? Math.abs(avatarCy - nameCy) : 99,
          avatarVsChipDy: avatarCy !== null && chipCy !== null ? Math.abs(avatarCy - chipCy) : 99,
          rmVsChipDy: rmCy !== null && chipCy !== null ? Math.abs(rmCy - chipCy) : 99,
          noOverflow: document.documentElement.scrollWidth <= document.documentElement.clientWidth,
        };
      });
      ok(`${prefix}: composer displays @bot avatar+name chip centered without overflow`,
        chipCheck.inputVal === '@AlphaBot ' && chipCheck.count === 1 && chipCheck.text === '@AlphaBot' &&
        chipCheck.hasAvatar && chipCheck.avatarVsNameDy <= 1.5 && chipCheck.avatarVsChipDy <= 1.5 &&
        chipCheck.rmVsChipDy <= 1.5 && chipCheck.noOverflow,
        JSON.stringify(chipCheck));
      await page.screenshot({ path: join(evidenceDir, `${prefix}-03-composer-bot-chip.png`) });

      // 退格删除整块测试
      await page.keyboard.press('Backspace');
      await page.waitForTimeout(80);
      const afterBs = await page.evaluate(() => ({
        inputVal: /** @type {HTMLTextAreaElement} */ (document.querySelector('#input')).value,
        count: document.querySelectorAll('#composer-bot-chips .composer-bot-chip').length,
      }));
      ok(`${prefix}: Backspace deletes @AlphaBot block atomically`,
        afterBs.inputVal === '' && afterBs.count === 0,
        JSON.stringify(afterBs));

      // 4. 发送消息后气泡内 @bot 显示头像+名字，#proj 显示项目标签，重载一致
      await input.fill('@AlphaBot 请帮我看一下 #proj-alpha 的构建');
      await page.waitForTimeout(80);
      await page.keyboard.press('Enter');
      await page.waitForTimeout(150);
      const bubbleCheck = await page.evaluate(() => {
        const userBotTags = Array.from(document.querySelectorAll('.bubble.user .bot-mention-tag'));
        const aiBotTags = Array.from(document.querySelectorAll('.bubble:not(.user) .bot-mention-tag'));
        const projTags = Array.from(document.querySelectorAll('.mention-tag[data-project="proj-alpha"]'));
        const betaFallback = document.querySelector('.bot-mention-tag[data-bot-name="BetaBot"] .bot-mention-avatar-fallback');
        const cy = (r) => (r ? r.top + r.height / 2 : null);
        const measureTag = (tag) => {
          if (!tag) return null;
          const av = tag.querySelector('svg, img, .bot-mention-avatar-fallback');
          const nm = tag.querySelector('.bot-mention-name');
          const tagRect = tag.getBoundingClientRect();
          const avRect = av?.getBoundingClientRect();
          const nmRect = nm?.getBoundingClientRect();
          let adjLineDy = null;
          let withinLineBounds = false;
          const sib = tag.nextSibling && tag.nextSibling.nodeType === 3 && tag.nextSibling.textContent.trim()
            ? tag.nextSibling
            : (tag.previousSibling && tag.previousSibling.nodeType === 3 && tag.previousSibling.textContent.trim() ? tag.previousSibling : null);
          if (sib) {
            const range = document.createRange();
            const txt = sib.textContent || '';
            const idx = sib === tag.nextSibling ? txt.search(/\S/) : Math.max(0, txt.trimEnd().length - 1);
            if (idx >= 0 && idx < txt.length) {
              range.setStart(sib, idx);
              range.setEnd(sib, idx + 1);
              const charRect = range.getBoundingClientRect();
              adjLineDy = Math.abs(cy(tagRect) - cy(charRect));
              withinLineBounds = tagRect.top >= charRect.top - 2.5 && tagRect.bottom <= charRect.bottom + 2.5;
            }
          }
          return {
            avatarVsNameDy: avRect && nmRect ? Math.abs(cy(avRect) - cy(nmRect)) : 99,
            avatarVsTagDy: avRect && tagRect ? Math.abs(cy(avRect) - cy(tagRect)) : 99,
            tagVsLineDy: adjLineDy ?? 99,
            withinLineBounds,
          };
        };
        const userAlign = measureTag(userBotTags[0]);
        const aiAlign = measureTag(aiBotTags[0]);
        return {
          userBotCount: userBotTags.length,
          userBotName: userBotTags[0]?.querySelector('.bot-mention-name')?.textContent,
          userBotHasAvatar: !!userBotTags[0]?.querySelector('svg, img, .bot-mention-avatar-fallback'),
          aiBotCount: aiBotTags.length,
          betaFallbackText: betaFallback?.textContent || null,
          projCount: projTags.length,
          projText: projTags[0]?.textContent,
          userAlign,
          aiAlign,
          noOverflow: document.documentElement.scrollWidth <= document.documentElement.clientWidth,
        };
      });
      ok(`${prefix}: sent & assistant bubbles render @bot avatar+name centered inline with text`,
        bubbleCheck.userBotCount >= 1 && bubbleCheck.userBotName === '@AlphaBot' && bubbleCheck.userBotHasAvatar &&
        bubbleCheck.betaFallbackText === 'B' && bubbleCheck.projCount >= 1 && bubbleCheck.projText === '#proj-alpha' &&
        bubbleCheck.userAlign.avatarVsNameDy <= 1.5 && bubbleCheck.userAlign.avatarVsTagDy <= 1.5 &&
        bubbleCheck.userAlign.tagVsLineDy <= 1.5 && bubbleCheck.userAlign.withinLineBounds &&
        bubbleCheck.aiAlign.avatarVsNameDy <= 1.5 && bubbleCheck.aiAlign.avatarVsTagDy <= 1.5 &&
        bubbleCheck.aiAlign.tagVsLineDy <= 1.5 && bubbleCheck.aiAlign.withinLineBounds &&
        bubbleCheck.noOverflow,
        JSON.stringify(bubbleCheck));
      await page.screenshot({ path: join(evidenceDir, `${prefix}-04-chat-bot-mention.png`) });

      ok(`${prefix}: zero page errors`, pageErrors.length === 0, JSON.stringify(pageErrors));
      await ctx.close();
    }
  }
} finally {
  await browser.close();
}

if (failures > 0) {
  console.error(`\n${failures} FAILED`);
  process.exit(1);
}
console.log('\nALL PASS');
