// bot-profile-ux-polish.spec.mjs — 对话内点头像进资料页 + Bot 资料页 Soul 无截断 / 左下角悬浮切换 / 去「恢复默认」
import { mkdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, createSession, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

let checks = 0;
function ok(name, cond, detail = '') {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'feat-bot-profile-ux-polish-20261208', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: true } };
const BOT_PATTERN = ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'];

// 1x1 orange PNG data URL to ensure custom avatarUrl is set (previously triggered 「恢复默认」 button)
const AVATAR_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);

const LONG_SOUL_MD = `# Soul.md

Spider 的形象与行为准则 · 本文件自 2026-10-30 起降级为「导航页」——事实载体已迁往维度画像库 \`~/.stand/profile-db/agent-requirements/\`（建库裁定 D-001；红线一码一条 A1-01...A1-12）。

> 原文件逐字归档：\`~/.stand/profile-db/_archive/nav-migration-20261030/Soul.md\`（只增不删，可回溯核验）。

## 核心行为红线

- **A1-01 实事求是**：所有结论必须基于实测输出与代码证据，禁止编造路径、行号或未运行的测试结果。
- **A1-02 最小改动**：优先删除冗余与死代码，再做结构化收敛；不保留僵尸兼容分支。
- **A1-03 视觉对齐**：次级页顶栏与四角悬浮按钮严格复用 \`panelHeader.js\` 与 \`glass.css\` 单源规范。
- **A1-04 端到端闭环**：任何交互改造必须覆盖桌面端与手机端浅色/深色主题，并附真实截图。
- **A1-05 安全边界**：严禁触碰主工作区与现役服务进程，独立 worktree 内完成全部构建与门禁验证。
`;

const SPIDER_BOT = {
  id: 'bot-default',
  name: 'Spider',
  avatar: { color: '#FACC15', pattern: BOT_PATTERN, palette: ['#111827', '#FACC15', '#F97316'] },
  avatarUrl: '/api/bots/bot-default/avatar',
  intro: '默认智能体助手',
  isDefault: true,
  plugins: [],
  projectIds: ['stand'],
  sessionId: 'bot-sess-default',
  createdAt: 1764600000000,
  updatedAt: 1764600000000,
};

const FRIEND_ALICE = {
  userId: 'friend-alice',
  neblinkId: 'alice#1001',
  name: 'Alice',
  displayName: 'Alice',
  remark: '',
  bio: '负责视觉与交互走查',
  online: true,
  avatarUrl: '',
};

const FRIEND_CONV = {
  conversationId: 'conv-alice',
  kind: 'direct',
  friend: FRIEND_ALICE,
  lastMessage: {
    id: 'msg-1',
    senderId: 'friend-alice',
    body: '你好，帮忙看下资料页改版效果',
    createdAt: 1764600001000,
  },
  lastMessageAt: 1764600001000,
  unreadCount: 0,
};

const LONG_USER_MD = `# 个人档案 · Kai

两库序查红线（A1-11, D-003）：查「他是谁/要我怎样」先 \`stand-profile\`，查「当时怎么定的」再 \`stand-recall\`。

## 内容去向（逐条对账，迁移零丢失）

| 原节 | 去向 |
| --- | --- |
| 身份（称呼 Kai / 习惯） | \`kai/K1-identity.md\` |
| 视觉标准（Canvas 玻璃） | \`kai/K3-ui-standards.md\` |
| 门禁与实拍验收 | \`kai/K4-qa-gates.md\` |

- **交互偏好**：移动优先、无截断通顶通底滚动、清透毛玻璃四角悬浮控件。
- **信息密度**：重要结论与指标置顶，减少冗余框壳与嵌套滚动条。
`;

function buildApiStubs() {
  return {
    '/api/neblink/status': {
      body: {
        loggedIn: true,
        userId: 'me-1',
        neblinkId: 'kai#0001',
        displayName: 'Kai',
        relay: { available: true },
        device: { deviceId: 'dev-1', name: 'DESKTOP-TEST', platform: 'windows' },
        peers: [],
      },
    },
    '/api/models': { body: { models: [{ ref: 'mock/model-a', label: 'Mock Model A' }] } },
    '/api/plugins': { body: { plugins: [], rejected: [] } },
    '/api/projects': { body: { projects: [{ id: 'stand', name: 'stand' }] } },
    '/api/bots': { body: { bots: [SPIDER_BOT] } },
    '/api/bots/bot-default/profile': { body: { bot: SPIDER_BOT, soul: LONG_SOUL_MD } },
    '/api/friends': { body: { friends: [FRIEND_ALICE] } },
    '/api/groups': { body: { groups: [] } },
    '/api/conversations': { body: [FRIEND_CONV] },
    '/api/conversations/conv-alice/messages': {
      body: [
        {
          id: 'msg-1',
          conversationId: 'conv-alice',
          senderId: 'friend-alice',
          kind: 'text',
          body: '你好，帮忙看下资料页改版效果',
          createdAt: 1764600001000,
        },
      ],
    },
    '/api/profile/sync-status': { body: { friendBio: 'synced' } },
  };
}

async function mountAvatarRoute(page) {
  await page.route('**/api/bots/bot-default/avatar*', async (route) => {
    await route.fulfill({ status: 200, contentType: 'image/png', body: AVATAR_PNG });
  });
}

async function verifyBotProfileCommon(page, scopeSelector, containerSelector, labelPrefix) {
  const scope = page.locator(scopeSelector);
  await scope.waitFor({ state: 'visible', timeout: 8000 });

  // 1. No 「恢复默认」 button & no redundant bot:<id> addr line
  const resetCount = await scope.locator('button', { hasText: '恢复默认' }).count();
  ok(`${labelPrefix} 无「恢复默认」按钮`, resetCount === 0, `count=${resetCount}`);
  const addrCount = await scope.locator('.bot-profile-addr').count();
  const hasBotIdText = await scope.evaluate((el) => (el.textContent || '').includes('bot:bot-default'));
  ok(`${labelPrefix} 无冗余 bot:<id> 技术文字`, addrCount === 0 && !hasBotIdText, `addrCount=${addrCount}`);

  // 2. No legacy top toolbar 「Markdown 预览 / <> 源码」
  const toolbarCount = await scope.locator('.md-doc-toolbar').count();
  ok(`${labelPrefix} 无旧版顶部 Markdown 预览/源码条`, toolbarCount === 0, `toolbarCount=${toolbarCount}`);

  // 3. Bottom-left Canvas-style FAB exists and sits in bottom-left of container
  const fab = page.locator('#bot-profile-source-fab');
  await fab.waitFor({ state: 'visible', timeout: 5000 });
  const fabMetrics = await page.evaluate((sel) => {
    const btn = document.querySelector('#bot-profile-source-fab');
    const box = document.querySelector(sel);
    if (!btn || !box) return null;
    const br = btn.getBoundingClientRect();
    const cr = box.getBoundingClientRect();
    const cs = getComputedStyle(btn);
    return {
      hasClasses: btn.classList.contains('g2-fab') && btn.classList.contains('stand-fab--bl'),
      leftOffset: br.left - cr.left,
      bottomOffset: cr.bottom - br.bottom,
      width: br.width,
      height: br.height,
      borderRadius: cs.borderRadius,
      backdropFilter: cs.backdropFilter || cs.webkitBackdropFilter || '',
    };
  }, containerSelector);
  ok(
    `${labelPrefix} 左下角悬浮切换按钮存在且位于容器左下角`,
    Boolean(fabMetrics)
      && fabMetrics.hasClasses
      && fabMetrics.leftOffset >= 8 && fabMetrics.leftOffset <= 32
      && fabMetrics.bottomOffset >= 8 && fabMetrics.bottomOffset <= 60,
    JSON.stringify(fabMetrics)
  );

  // 4. Soul.md preview is unclipped and expands naturally
  const previewMetrics = await page.evaluate((sel) => {
    const box = document.querySelector(sel);
    const wrap = box?.querySelector('.md-doc-preview-wrap');
    if (!wrap) return null;
    const cs = getComputedStyle(wrap);
    return {
      scrollHeight: wrap.scrollHeight,
      clientHeight: wrap.clientHeight,
      overflowY: cs.overflowY,
    };
  }, containerSelector);
  ok(
    `${labelPrefix} Soul.md 预览无高度截断且完整展开`,
    Boolean(previewMetrics)
      && previewMetrics.scrollHeight <= previewMetrics.clientHeight + 2
      && previewMetrics.overflowY !== 'auto'
      && previewMetrics.overflowY !== 'scroll'
      && previewMetrics.scrollHeight > 300,
    JSON.stringify(previewMetrics)
  );
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);

try {
  // ── 1. Mobile Light (390x844) ───────────────────────────────────────────────
  {
    const s = await createSession(browser, {
      width: 390,
      height: 844,
      isMobile: true,
      hasTouch: true,
      colorScheme: 'light',
      locale: 'zh-CN',
      apiStubs: buildApiStubs(),
    });
    await mountAvatarRoute(s.page);
    await s.boot({
      sessionId: 'bot-sess-default',
      sessions: [
        { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
        { id: 'bot-sess-default', name: 'Spider', sessionKind: 'bot', botId: 'bot-default', lastMessageAt: 1764600001000, updatedAt: 1764600001000 },
      ],
      config: OPEN_CONFIG,
      messages: [{ role: 'assistant', content: '你好，我是 Spider。' }],
    });

    // On mobile, switch to Contacts dock tab and tap Spider Bot row to enter Bot chat
    await s.page.click('#mobile-dock .dock-key[data-dock="contacts"]');
    await s.page.waitForSelector('.fm-bot-row[data-bot-id="bot-default"]', { state: 'visible', timeout: 8000 });
    await s.page.click('.fm-bot-row[data-bot-id="bot-default"] .fm-row-main, .fm-bot-row[data-bot-id="bot-default"]');
    await settle(s.page, 350);

    // Click Bot avatar inside conversation
    await s.page.waitForSelector('#bot-header-avatar', { state: 'visible', timeout: 8000 });
    await s.page.click('#bot-header-avatar');
    await settle(s.page, 350);

    await verifyBotProfileCommon(
      s.page,
      '.mobile-subpage[data-subpage="bot-profile"]',
      '.mobile-subpage[data-subpage="bot-profile"]',
      'M1 手机浅色'
    );

    await s.page.screenshot({
      path: join(evidenceDir, 'mobile-light-bot-profile-preview.png'),
      animations: 'disabled',
    });

    const fabPreviewColor = await s.page.evaluate(() => {
      const fab = document.querySelector('#bot-profile-source-fab');
      if (!fab) return null;
      const cs = getComputedStyle(fab);
      return { color: cs.color, bg: cs.backgroundColor, border: cs.borderColor };
    });

    // Toggle to source mode via bottom-left FAB
    await s.page.click('#bot-profile-source-fab');
    await settle(s.page, 250);
    const sourceState = await s.page.evaluate(() => {
      const sub = document.querySelector('.mobile-subpage[data-subpage="bot-profile"]');
      const box = sub?.querySelector('.md-doc-box');
      const ta = sub?.querySelector('.md-doc-textarea');
      const fab = document.querySelector('#bot-profile-source-fab');
      const taCs = ta ? getComputedStyle(ta) : null;
      const fabCs = fab ? getComputedStyle(fab) : null;
      return {
        mode: box?.getAttribute('data-md-mode'),
        taVisible: Boolean(ta && ta.offsetParent !== null),
        taScrollH: ta ? ta.scrollHeight : 0,
        taClientH: ta ? ta.clientHeight : 0,
        taBorderW: taCs ? taCs.borderTopWidth : '',
        taBorderStyle: taCs ? taCs.borderTopStyle : '',
        taRadius: taCs ? parseFloat(taCs.borderRadius) : 0,
        taBg: taCs ? taCs.backgroundColor : '',
        pressed: fab?.getAttribute('aria-pressed'),
        fabColor: fabCs ? fabCs.color : '',
        fabBg: fabCs ? fabCs.backgroundColor : '',
        fabBorder: fabCs ? fabCs.borderColor : '',
      };
    });
    ok(
      'M2 点击左下角悬浮按钮切到源码态、textarea 自适应撑开且带清晰输入框边框，按钮保持中性玻璃态不变绿',
      sourceState.mode === 'source'
        && sourceState.taVisible
        && sourceState.taScrollH <= sourceState.taClientH + 2
        && sourceState.taBorderW !== '0px'
        && sourceState.taBorderStyle === 'solid'
        && sourceState.taRadius >= 8
        && sourceState.taBg !== 'rgba(0, 0, 0, 0)'
        && sourceState.pressed === 'true'
        && Boolean(fabPreviewColor)
        && sourceState.fabColor === fabPreviewColor.color
        && sourceState.fabBg === fabPreviewColor.bg
        && sourceState.fabBorder === fabPreviewColor.border,
      JSON.stringify(sourceState)
    );

    await s.page.screenshot({
      path: join(evidenceDir, 'mobile-light-bot-profile-source.png'),
      animations: 'disabled',
    });

    // Toggle back to preview mode
    await s.page.click('#bot-profile-source-fab');
    await settle(s.page, 200);
    const backMode = await s.page.locator('.mobile-subpage[data-subpage="bot-profile"] .md-doc-box').getAttribute('data-md-mode');
    ok('M3 再次点击左下角悬浮按钮切回渲染预览态', backMode === 'preview', `mode=${backMode}`);

    // Close Bot profile -> FAB must not leak
    await s.page.click('.mobile-subpage[data-subpage="bot-profile"] .mobile-back-btn');
    await settle(s.page, 250);
    const leakedFabs = await s.page.locator('#bot-profile-source-fab').count();
    ok('M4 关闭资料页后左下角悬浮按钮无残留', leakedFabs === 0, `leaked=${leakedFabs}`);

    // Navigate to 个人主页 (Workbench -> me) and verify User.md / Memory.md unclipped + corner FABs
    await s.page.click('.bot-mobile-return-btn');
    await settle(s.page, 250);
    await s.page.click('#mobile-dock .dock-key[data-dock="workbench"]');
    await s.page.waitForSelector('button:has(.mf-me-meta)', { state: 'visible', timeout: 8000 });
    await s.page.click('button:has(.mf-me-meta)');
    await s.page.waitForSelector('.mobile-page[data-page="me"]', { state: 'visible', timeout: 8000 });
    await s.page.evaluate((content) => {
      window.__wsMock?.onmessage?.({ data: JSON.stringify({ type: 'memoryData', scope: 'user', content }) });
    }, LONG_USER_MD);
    await settle(s.page, 300);

    const meChecks = await s.page.evaluate(() => {
      const pageEl = document.querySelector('.mobile-page[data-page="me"]');
      const wrap = pageEl?.querySelector('.shared-personal-memory .md-doc-preview-wrap');
      const toolbarCount = pageEl?.querySelectorAll('.md-doc-toolbar').length ?? -1;
      const inlineSave = pageEl?.querySelector('.spm-save-btn');
      const srcFab = pageEl?.querySelector('#me-memory-source-fab');
      const saveFab = pageEl?.querySelector('#me-memory-save-fab');
      const cs = wrap ? getComputedStyle(wrap) : null;
      return {
        toolbarCount,
        inlineSaveHidden: inlineSave ? inlineSave.hidden : false,
        hasSrcFab: Boolean(srcFab && srcFab.classList.contains('g2-fab') && srcFab.classList.contains('stand-fab--bl')),
        hasSaveFab: Boolean(saveFab && saveFab.classList.contains('g2-fab') && saveFab.classList.contains('stand-fab--br')),
        scrollH: wrap ? wrap.scrollHeight : 0,
        clientH: wrap ? wrap.clientHeight : 0,
        overflowY: cs ? cs.overflowY : '',
      };
    });
    ok(
      'M4b 个人主页 User.md/Memory.md 无顶部切换条、无截断、使用左下/右下角悬浮按钮',
      meChecks.toolbarCount === 0
        && meChecks.inlineSaveHidden
        && meChecks.hasSrcFab
        && meChecks.hasSaveFab
        && meChecks.scrollH <= meChecks.clientH + 2
        && meChecks.overflowY === 'visible'
        && meChecks.scrollH > 300,
      JSON.stringify(meChecks)
    );

    // Scroll to the User.md/Memory.md section for screenshot
    await s.page.evaluate(() => {
      const mem = document.querySelector('.mobile-page[data-page="me"] .shared-personal-memory');
      mem?.scrollIntoView({ block: 'start' });
    });
    await settle(s.page, 250);
    await s.page.screenshot({
      path: join(evidenceDir, 'mobile-light-personal-memory.png'),
      animations: 'disabled',
    });

    // Toggle source mode via #me-memory-source-fab then back
    const meFabPreview = await s.page.evaluate(() => {
      const fab = document.querySelector('#me-memory-source-fab');
      if (!fab) return null;
      const cs = getComputedStyle(fab);
      return { color: cs.color, bg: cs.backgroundColor, border: cs.borderColor };
    });
    await s.page.click('#me-memory-source-fab');
    await settle(s.page, 200);
    const meSrcState = await s.page.evaluate(() => {
      const pageEl = document.querySelector('.mobile-page[data-page="me"]');
      const box = pageEl?.querySelector('.md-doc-box');
      const ta = pageEl?.querySelector('.md-doc-textarea');
      const fab = pageEl?.querySelector('#me-memory-source-fab');
      const taCs = ta ? getComputedStyle(ta) : null;
      const fabCs = fab ? getComputedStyle(fab) : null;
      return {
        mode: box?.getAttribute('data-md-mode'),
        taBorderW: taCs ? taCs.borderTopWidth : '',
        taRadius: taCs ? parseFloat(taCs.borderRadius) : 0,
        fabColor: fabCs ? fabCs.color : '',
        fabBg: fabCs ? fabCs.backgroundColor : '',
        fabBorder: fabCs ? fabCs.borderColor : '',
      };
    });
    ok(
      'M4c 个人主页左下角悬浮按钮可切到源码编辑态、带输入框边框且按钮保持中性玻璃态',
      meSrcState.mode === 'source'
        && meSrcState.taBorderW !== '0px'
        && meSrcState.taRadius >= 8
        && Boolean(meFabPreview)
        && meSrcState.fabColor === meFabPreview.color
        && meSrcState.fabBg === meFabPreview.bg
        && meSrcState.fabBorder === meFabPreview.border,
      JSON.stringify(meSrcState)
    );
    await s.page.click('#me-memory-source-fab');
    await settle(s.page, 200);

    // Leave 个人主页 -> FABs must not be visible on Workbench or other pages
    await s.page.click('.mobile-page[data-page="me"] .mobile-back-btn');
    await settle(s.page, 300);
    const leakedMeFabs = await s.page.locator('#me-memory-source-fab:visible, #me-memory-save-fab:visible').count();
    ok('M4d 离开个人主页后悬浮按钮无残留可见', leakedMeFabs === 0, `visibleLeaked=${leakedMeFabs}`);

    await s.close();
  }

  // ── 2. Mobile Dark (390x844) ────────────────────────────────────────────────
  {
    const s = await createSession(browser, {
      width: 390,
      height: 844,
      isMobile: true,
      hasTouch: true,
      colorScheme: 'dark',
      locale: 'zh-CN',
      apiStubs: buildApiStubs(),
    });
    await mountAvatarRoute(s.page);
    await s.boot({
      sessionId: 'bot-sess-default',
      sessions: [
        { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
        { id: 'bot-sess-default', name: 'Spider', sessionKind: 'bot', botId: 'bot-default', lastMessageAt: 1764600001000, updatedAt: 1764600001000 },
      ],
      config: OPEN_CONFIG,
      messages: [{ role: 'assistant', content: '你好，我是 Spider。' }],
    });

    await s.page.click('#mobile-dock .dock-key[data-dock="contacts"]');
    await s.page.waitForSelector('.fm-bot-row[data-bot-id="bot-default"]', { state: 'visible', timeout: 8000 });
    await s.page.click('.fm-bot-row[data-bot-id="bot-default"] .fm-row-main, .fm-bot-row[data-bot-id="bot-default"]');
    await settle(s.page, 350);

    await s.page.waitForSelector('#bot-header-avatar', { state: 'visible', timeout: 8000 });
    await s.page.click('#bot-header-avatar');
    await settle(s.page, 350);

    await verifyBotProfileCommon(
      s.page,
      '.mobile-subpage[data-subpage="bot-profile"]',
      '.mobile-subpage[data-subpage="bot-profile"]',
      'M5 手机深色'
    );

    await s.page.screenshot({
      path: join(evidenceDir, 'mobile-dark-bot-profile-preview.png'),
      animations: 'disabled',
    });

    await s.close();
  }

  // ── 3. Desktop Light (1280x860) + Friend DM Avatar Click ────────────────────
  {
    const s = await createSession(browser, {
      width: 1280,
      height: 860,
      colorScheme: 'light',
      locale: 'zh-CN',
      apiStubs: buildApiStubs(),
    });
    await mountAvatarRoute(s.page);
    await s.boot({
      sessionId: 'bot-sess-default',
      sessions: [
        { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
        { id: 'bot-sess-default', name: 'Spider', sessionKind: 'bot', botId: 'bot-default', lastMessageAt: 1764600001000, updatedAt: 1764600001000 },
      ],
      config: OPEN_CONFIG,
      messages: [{ role: 'assistant', content: '你好，我是 Spider。' }],
    });

    // Click Bot avatar inside desktop conversation
    await s.page.waitForSelector('#bot-header-avatar', { state: 'visible', timeout: 8000 });
    await s.page.click('#bot-header-avatar');
    await settle(s.page, 350);

    await verifyBotProfileCommon(
      s.page,
      '.bot-profile-modal-frame',
      '.bot-profile-modal-frame',
      'D1 桌面浅色'
    );

    await s.page.screenshot({
      path: join(evidenceDir, 'desktop-light-bot-profile-preview.png'),
      animations: 'disabled',
    });

    // Close desktop modal -> FAB must not leak
    await s.page.locator('.bot-profile-modal button', { hasText: '关闭' }).click();
    await settle(s.page, 250);
    const leakedDesktopFabs = await s.page.locator('#bot-profile-source-fab').count();
    ok('D2 桌面关闭资料页后左下角悬浮按钮无残留', leakedDesktopFabs === 0, `leaked=${leakedDesktopFabs}`);

    // Friend DM avatar click inside conversation
    await s.page.click('#messages-btn');
    await s.page.waitForSelector('.fm-conv-row', { timeout: 8000 });
    await s.page.locator('.fm-conv-row', { hasText: 'Alice' }).first().click();
    await s.page.waitForSelector('.fm-modal-avatar', { state: 'visible', timeout: 8000 });
    const dmAvatarClickable = await s.page.evaluate(() => {
      const av = document.querySelector('.fm-modal-avatar');
      return av ? getComputedStyle(av).cursor === 'pointer' && av.getAttribute('role') === 'button' : false;
    });
    ok('D3 好友 DM 对话内头像具备 pointer 与 button 语义', dmAvatarClickable);
    await s.page.click('.fm-modal-avatar');
    await s.page.waitForSelector('.pf-modal .pf-field', { state: 'visible', timeout: 8000 });
    ok('D4 好友 DM 对话内点击头像成功打开好友资料页', true);

    await s.close();
  }

  console.log(`ALL PASSED (${checks} checks)`);
} finally {
  await browser.close();
}
