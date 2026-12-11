// dark-input-contrast.spec.mjs — 暗色/亮色表单输入对比度与 color-scheme E2E 实测
// 覆盖三态（显式 data-theme="dark"、系统 prefers-color-scheme: dark 无 data-theme、亮色）× 双端（桌面 1440px + 手机 390px）
// 真实打开 Bot 创建卡、Bot 资料卡、好友资料卡、群资料卡，计算每个可见输入控件与关键文本的 WCAG 对比度（断言 ≥ 4.5:1）。
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, createSession, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = 'D:\\stand\\stand\\.stand\\tmp\\task-dark-input-contrast-20261211\\evidence';
mkdirSync(EVIDENCE_DIR, { recursive: true });

let checks = 0;
const contrastReadings = [];

function ok(name, cond, detail = '') {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(`${name}: ${detail}`);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: true } };
const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];

const friendsState = [
  {
    userId: 'friend-1',
    neblinkId: 'alice_dev',
    name: 'Alice',
    remark: 'Mashiro',
    bio: '全栈工程师，负责前端架构',
    online: true,
    muted: false,
    pinned: true,
    blocked: false,
  },
];

const groupsState = [
  {
    conversationId: 'group-1',
    title: 'Mashiro 设计组',
    remark: '设计标准群',
    description: '讨论全站 UI 规范与自动化门禁',
    myRole: 'owner',
    memberCount: 2,
  },
];

const groupMembersState = {
  'group-1': [
    { userId: 'me', name: 'Kai', neblinkId: 'kai', role: 'owner' },
    { userId: 'friend-1', name: 'Alice', neblinkId: 'alice_dev', role: 'member' },
  ],
};

const botsState = [
  {
    id: 'bot-mashiro',
    name: 'Mashiro',
    pattern: BOT_PATTERN,
    fg: '#60a5fa',
    bg: '#1c1f27',
    intro: '负责视觉与交互对比度巡检的助手',
    soul: '# Mashiro\n保持高对比度可读性。',
    pinned: true,
    subagentModelRef: 'mock/model-a',
  },
];

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: true, relay: { available: true }, device: { id: 'dev-1', name: 'Local' }, peers: [] },
  },
  '/api/models': {
    body: {
      models: [
        { ref: 'mock/model-a', label: 'Mock Model A', description: '默认测试模型 A' },
        { ref: 'mock/model-b', label: 'Mock Model B', description: '备选测试模型 B' },
      ],
    },
  },
  '/api/projects': {
    body: { projects: [{ name: 'proj-alpha', workspace: 'D:/work/alpha' }] },
  },
  '/api/plugins': {
    body: {
      plugins: [{ name: 'bot-mail', type: 'bot', description: 'Bot 邮件收发插件' }],
      rejected: [],
    },
  },
  '/api/profile/sync-status': {
    body: { fields: { friendBio: { state: 'synced' }, groupDescription: { state: 'synced' } } },
  },
  '/api/conversations/pinned': {
    body: { pinnedKeys: ['conv:group-1'] },
  },
};

function installRoutes(page) {
  return Promise.all([
    page.route('**/api/friends', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ friends: friendsState }) });
    }),
    page.route('**/api/groups', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ groups: groupsState }) });
    }),
    page.route('**/api/groups/*/members', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ members: groupMembersState['group-1'] }) });
    }),
    page.route('**/api/bots', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bots: botsState }) });
    }),
    page.route('**/api/bots/*/profile', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ intro: botsState[0].intro, soul: botsState[0].soul }) });
    }),
    page.route('**/api/bots/*/feishu', async (route) => {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ enabled: false, appId: '', hasAppSecret: false, dmPolicy: 'open', groupPolicy: 'open' }) });
    }),
  ]);
}

async function measureContrast(page, rootSelector) {
  return page.evaluate((sel) => {
    function parseRgba(str) {
      if (!str || str === 'transparent') return [0, 0, 0, 0];
      const m = str.match(/rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)(?:\s*,\s*([\d.]+))?\s*\)/i);
      if (!m) return null;
      return [Number(m[1]), Number(m[2]), Number(m[3]), m[4] === undefined ? 1 : Number(m[4])];
    }
    function composite(fg, bg) {
      const a = fg[3];
      return [
        fg[0] * a + bg[0] * (1 - a),
        fg[1] * a + bg[1] * (1 - a),
        fg[2] * a + bg[2] * (1 - a),
        1,
      ];
    }
    function effectiveBg(el, isDarkFallback) {
      const layers = [];
      let cur = el;
      while (cur && cur.nodeType === 1) {
        const bg = parseRgba(getComputedStyle(cur).backgroundColor);
        if (bg && bg[3] > 0) layers.push(bg);
        cur = cur.parentElement;
      }
      let base = isDarkFallback ? [19, 22, 28, 1] : [255, 255, 255, 1];
      for (let i = layers.length - 1; i >= 0; i--) {
        base = composite(layers[i], base);
      }
      return base;
    }
    function relLum([r, g, b]) {
      const srgb = [r, g, b].map((v) => {
        const c = v / 255;
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
      });
      return 0.2126 * srgb[0] + 0.7152 * srgb[1] + 0.0722 * srgb[2];
    }
    function wcagRatio(c1, c2) {
      const l1 = relLum(c1);
      const l2 = relLum(c2);
      const hi = Math.max(l1, l2);
      const lo = Math.min(l1, l2);
      return (hi + 0.05) / (lo + 0.05);
    }

    const htmlTheme = document.documentElement.getAttribute('data-theme');
    const prefersDark = window.matchMedia('(prefers-color-scheme: dark)').matches;
    const isDark = htmlTheme === 'dark' || (!htmlTheme && prefersDark);

    const root = document.querySelector(sel);
    if (!root) return { found: false, items: [] };

    const targets = Array.from(root.querySelectorAll('input:not([type="hidden"]):not([type="file"]):not([type="color"]):not([type="checkbox"]):not([type="radio"]), textarea, select, .set-row-label, .profile-title, .bot-modal-title'));
    const items = [];
    for (const el of targets) {
      const rect = el.getBoundingClientRect();
      const cs = getComputedStyle(el);
      if (rect.width === 0 || rect.height === 0 || cs.visibility === 'hidden' || cs.display === 'none') continue;
      const fg = parseRgba(cs.color);
      const bg = effectiveBg(el, isDark);
      const ratio = fg ? wcagRatio(fg, bg) : 0;
      items.push({
        tag: el.tagName.toLowerCase(),
        cls: (el.className || '').toString().slice(0, 60),
        color: cs.color,
        caretColor: cs.caretColor,
        colorScheme: cs.colorScheme,
        bgRgb: `rgb(${Math.round(bg[0])}, ${Math.round(bg[1])}, ${Math.round(bg[2])})`,
        ratio: Number(ratio.toFixed(2)),
      });
    }
    return { found: true, htmlTheme, prefersDark, isDark, items };
  }, rootSelector);
}

async function setupTheme(page, mode) {
  if (mode === 'explicit-dark') {
    await page.emulateMedia({ colorScheme: 'light' });
    await page.evaluate(() => {
      localStorage.setItem('nebflow_theme', 'dark');
      document.documentElement.setAttribute('data-theme', 'dark');
    });
  } else if (mode === 'auto-dark') {
    await page.emulateMedia({ colorScheme: 'dark' });
    await page.evaluate(() => {
      localStorage.removeItem('nebflow_theme');
      document.documentElement.removeAttribute('data-theme');
    });
  } else {
    await page.emulateMedia({ colorScheme: 'light' });
    await page.evaluate(() => {
      localStorage.setItem('nebflow_theme', 'light');
      document.documentElement.setAttribute('data-theme', 'light');
    });
  }
  await settle(page, 200);
}

async function runSuite(browser, viewportMode, themeMode) {
  const isMobile = viewportMode === 'mobile';
  const ds = await createSession(browser, {
    width: isMobile ? 390 : 1440,
    height: isMobile ? 844 : 900,
    isMobile,
    colorScheme: themeMode === 'auto-dark' ? 'dark' : 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  const { page } = ds;
  await installRoutes(page);
  await ds.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });
  await settle(page, 400);
  await setupTheme(page, themeMode);

  const expectedScheme = themeMode === 'light' ? 'light' : 'dark';
  const prefix = `${viewportMode}-${themeMode}`;

  // 1. Bot creation card
  await page.evaluate(async () => {
    const m = await import('/js/botMode.js');
    m.openCreateBotModal();
  });
  await settle(page, 300);
  await page.evaluate(() => {
    const inp = document.querySelector('[data-profile-card="bot-create"] input[type="text"], [data-profile-card="bot-create"] input:not([type])');
    if (inp) {
      inp.value = 'Mashiro';
      inp.dispatchEvent(new Event('input', { bubbles: true }));
    }
  });
  await settle(page, 150);

  const botCreateRes = await measureContrast(page, '[data-profile-card="bot-create"]');
  ok(`${prefix}-bot-create:found`, botCreateRes.found && botCreateRes.items.length > 0, `count=${botCreateRes.items.length}`);
  for (const item of botCreateRes.items) {
    contrastReadings.push({ case: `${prefix}/bot-create`, ...item });
    ok(`${prefix}-bot-create:wcag(${item.tag})`, item.ratio >= 4.5, `${item.color} on ${item.bgRgb} = ${item.ratio}:1`);
    if (item.tag === 'input' || item.tag === 'textarea' || item.tag === 'select') {
      ok(`${prefix}-bot-create:colorScheme(${item.tag})`, item.colorScheme === expectedScheme, `scheme=${item.colorScheme}`);
    }
  }
  await page.screenshot({ path: join(EVIDENCE_DIR, `${prefix}-bot-create.png`) });
  await page.evaluate(() => {
    document.querySelector('[data-profile-card="bot-create"]')?.closest('.modal-overlay, [data-profile-subpage], section.mobile-subpage')?.remove();
  });
  await settle(page, 100);

  // 2. Bot profile card
  await page.evaluate(async (bot) => {
    const m = await import('/js/botMode.js');
    m.openBotProfileModal(bot);
  }, botsState[0]);
  await settle(page, 300);
  const botProfileRes = await measureContrast(page, '[data-profile-card="bot-profile"]');
  ok(`${prefix}-bot-profile:found`, botProfileRes.found && botProfileRes.items.length > 0, `count=${botProfileRes.items.length}`);
  for (const item of botProfileRes.items) {
    contrastReadings.push({ case: `${prefix}/bot-profile`, ...item });
    ok(`${prefix}-bot-profile:wcag(${item.tag})`, item.ratio >= 4.5, `${item.color} on ${item.bgRgb} = ${item.ratio}:1`);
    if (item.tag === 'input' || item.tag === 'textarea' || item.tag === 'select') {
      ok(`${prefix}-bot-profile:colorScheme(${item.tag})`, item.colorScheme === expectedScheme, `scheme=${item.colorScheme}`);
    }
  }
  await page.screenshot({ path: join(EVIDENCE_DIR, `${prefix}-bot-profile.png`) });
  await page.evaluate(() => {
    document.querySelector('[data-profile-card="bot-profile"]')?.closest('.modal-overlay, [data-profile-subpage], section.mobile-subpage')?.remove();
  });
  await settle(page, 100);

  // 3. Friend profile card
  await page.evaluate(async (f) => {
    const m = await import('/js/profileFace.js');
    await m.openFriendProfile(f);
  }, friendsState[0]);
  await settle(page, 300);
  const friendRes = await measureContrast(page, '[data-profile-card="friend-profile"]');
  ok(`${prefix}-friend-profile:found`, friendRes.found && friendRes.items.length > 0, `count=${friendRes.items.length}`);
  for (const item of friendRes.items) {
    contrastReadings.push({ case: `${prefix}/friend-profile`, ...item });
    ok(`${prefix}-friend-profile:wcag(${item.tag})`, item.ratio >= 4.5, `${item.color} on ${item.bgRgb} = ${item.ratio}:1`);
    if (item.tag === 'input' || item.tag === 'textarea' || item.tag === 'select') {
      ok(`${prefix}-friend-profile:colorScheme(${item.tag})`, item.colorScheme === expectedScheme, `scheme=${item.colorScheme}`);
    }
  }
  await page.screenshot({ path: join(EVIDENCE_DIR, `${prefix}-friend-profile.png`) });
  await page.evaluate(() => {
    document.querySelector('[data-profile-card="friend-profile"]')?.closest('.modal-overlay, [data-profile-subpage], section.mobile-subpage')?.remove();
  });
  await settle(page, 100);

  // 4. Group profile card
  await page.evaluate(async (g) => {
    const m = await import('/js/profileFace.js');
    await m.openGroupProfile(g);
  }, groupsState[0]);
  await settle(page, 300);
  const groupRes = await measureContrast(page, '[data-profile-card="group-profile"]');
  ok(`${prefix}-group-profile:found`, groupRes.found && groupRes.items.length > 0, `count=${groupRes.items.length}`);
  for (const item of groupRes.items) {
    contrastReadings.push({ case: `${prefix}/group-profile`, ...item });
    ok(`${prefix}-group-profile:wcag(${item.tag})`, item.ratio >= 4.5, `${item.color} on ${item.bgRgb} = ${item.ratio}:1`);
    if (item.tag === 'input' || item.tag === 'textarea' || item.tag === 'select') {
      ok(`${prefix}-group-profile:colorScheme(${item.tag})`, item.colorScheme === expectedScheme, `scheme=${item.colorScheme}`);
    }
  }
  await page.screenshot({ path: join(EVIDENCE_DIR, `${prefix}-group-profile.png`) });

  await ds.close();
}

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);
try {
  for (const vp of ['desktop', 'mobile']) {
    for (const theme of ['explicit-dark', 'auto-dark', 'light']) {
      await runSuite(browser, vp, theme);
    }
  }
  console.log('\n=== CONTRAST SUMMARY ===');
  for (const r of contrastReadings.filter((x) => x.tag === 'input' || x.tag === 'textarea' || x.tag === 'select')) {
    console.log(`${r.case} | <${r.tag}> | color=${r.color} | bg=${r.bgRgb} | ratio=${r.ratio}:1 | scheme=${r.colorScheme}`);
  }
  console.log(`\nALL CHECKS PASSED (${checks})`);
} finally {
  await browser.close();
}
