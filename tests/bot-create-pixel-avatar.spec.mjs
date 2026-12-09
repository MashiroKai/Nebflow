// bot-create-pixel-avatar.spec.mjs — 创建 Bot 直接设置头像 + 12x12 交互式像素色盘画板（桌面端 + 手机端 E2E & 实拍）
import fs from 'node:fs';
import path from 'node:path';
import { loadPlaywright, createSession, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = 'D:/stand/stand/.stand/tmp/bot-pixel-avatar-editor-20261209/evidence';
fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

let checks = 0;
function ok(name, cond, detail = '') {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: true } };

function makeBotStubState() {
  const bots = [];
  const avatarBlobs = new Map();
  const createPayloads = [];
  let seq = 1;

  const API_STUBS = {
    '/api/neblink/status': {
      body: { loggedIn: false, relay: { available: false }, device: null, peers: [] },
    },
    '/api/models': {
      body: { models: [{ ref: 'mock/model-a', label: 'Mock Model A', provider: 'mock' }] },
    },
    '/api/projects': {
      body: { projects: [{ id: 'stand', name: 'stand', workspace: 'D:\\stand\\stand' }] },
    },
    '/api/plugins': {
      body: { plugins: [], rejected: [] },
    },
    '/api/bots': {
      body: { bots: [] },
    },
  };

  function attach(s) {
    s.page.route('**/api/bots', async (route) => {
      const req = route.request();
      const method = req.method();
      if (method === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ bots }),
        });
        return;
      }
      if (method === 'POST') {
        const body = req.postDataJSON();
        createPayloads.push(body);
        const id = `bot-px-${seq++}`;
        let avatarUrl = null;
        if (typeof body.avatarDataUrl === 'string' && body.avatarDataUrl.startsWith('data:image/')) {
          const b64 = body.avatarDataUrl.split(',')[1] || '';
          avatarBlobs.set(id, Buffer.from(b64, 'base64'));
          avatarUrl = `/api/bots/${id}/avatar`;
        }
        const now = Date.now();
        const created = {
          id,
          name: body.name,
          avatar: body.avatar || { color: '#111827', pattern: [], palette: [] },
          avatarUrl,
          intro: body.intro || '',
          plugins: body.plugins || [],
          projectIds: body.projectIds || [],
          modelRef: body.modelRef || null,
          sessionId: `bot-sess-${id}`,
          createdAt: now,
          updatedAt: now,
        };
        bots.push(created);
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ bot: created }),
        });
        return;
      }
      await route.continue();
    });

    s.page.route('**/api/bots/*/avatar**', async (route) => {
      const url = new URL(route.request().url());
      const m = url.pathname.match(/\/api\/bots\/([^/]+)\/avatar/);
      const botId = m ? m[1] : '';
      const buf = avatarBlobs.get(botId);
      if (!buf) {
        await route.fulfill({ status: 404, body: 'Not found' });
        return;
      }
      await route.fulfill({
        status: 200,
        contentType: 'image/png',
        body: buf,
      });
    });

    s.page.route('**/api/bots/*/profile', async (route) => {
      const url = new URL(route.request().url());
      const m = url.pathname.match(/\/api\/bots\/([^/]+)\/profile/);
      const botId = m ? m[1] : '';
      const bot = bots.find((b) => b.id === botId) || bots[0];
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bot, soul: `# ${bot?.name || 'Bot'}\n` }),
      });
    });

    s.page.route('**/api/bots/*/feishu', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ enabled: false, verified: false, connected: false }),
      });
    });
  }

  return { API_STUBS, attach, bots, avatarBlobs, createPayloads };
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
try {
  // === 1. Desktop (1280x860) ===
  const deskState = makeBotStubState();
  const s = await createSession(browser, {
    width: 1280,
    height: 860,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: deskState.API_STUBS,
  });
  deskState.attach(s);

  await s.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await s.page.click('#contacts-btn');
  await s.page.locator('#panel-contacts [aria-label="添加 Bot 或朋友"]').first().click();
  await s.page.locator('.bot-fab-menu-item:has-text("添加 Bot")').first().click();
  await s.page.waitForSelector('.bot-modal:not(.bot-profile-modal)', { timeout: 8000 });
  await settle(s.page, 250);

  const cellCount = await s.page.locator('.bot-modal .bot-pixel-cell').count();
  const hasUploadTab = (await s.page.locator('.bot-create-avatar-tab[data-mode="upload"]').count()) === 1;
  const hasCustomColor = (await s.page.locator('.bot-custom-color-input').count()) === 1;
  ok('D1 创建 Bot 弹窗包含 12×12 像素画板、上传图片切换与自定义取色器', cellCount === 144 && hasUploadTab && hasCustomColor, `cells=${cellCount}`);

  // 测试切换上传图片再切回像素画板
  await s.page.locator('.bot-create-avatar-tab[data-mode="upload"]').click();
  const uploadVisible = await s.page.locator('.bot-create-upload-panel').isVisible();
  ok('D2 切换「上传图片」模式显示本地图片上传入口', uploadVisible);
  await s.page.locator('.bot-create-avatar-tab[data-mode="pixel"]').click();

  // 清空网格，选红色色块，点击 + 拖拽绘制
  await s.page.locator('.bot-pixel-tool-btn[data-tool="clear"]').click();
  await s.page.locator('.bot-color-swatch[data-color="#EF4444"]').click();
  const swatchActive = await s.page.locator('.bot-color-swatch[data-color="#EF4444"]').evaluate((el) => el.classList.contains('active'));
  ok('D3 选中色块明确高亮', swatchActive);

  // 点击 (2,2) 并拖拽绘制 (2,3)..(2,6)
  const startCell = s.page.locator('.bot-pixel-cell[data-r="2"][data-c="2"]');
  const endCell = s.page.locator('.bot-pixel-cell[data-r="2"][data-c="6"]');
  const b1 = await startCell.boundingBox();
  const b2 = await endCell.boundingBox();
  await s.page.mouse.move(b1.x + b1.width / 2, b1.y + b1.height / 2);
  await s.page.mouse.down();
  await s.page.mouse.move(b2.x + b2.width / 2, b2.y + b2.height / 2, { steps: 6 });
  await s.page.mouse.up();

  // 使用自定义取色器绘制 (4,4) (4,5)
  await s.page.locator('.bot-custom-color-input').fill('#10B981');
  const customActive = await s.page.locator('.bot-custom-color-wrap').evaluate((el) => el.classList.contains('active'));
  ok('D4 自定义取色器选中并高亮', customActive);
  await s.page.locator('.bot-pixel-cell[data-r="4"][data-c="4"]').click();
  await s.page.locator('.bot-pixel-cell[data-r="4"][data-c="5"]').click();

  // 使用橡皮擦擦除 (2,6)
  await s.page.locator('.bot-pixel-tool-btn[data-tool="eraser"]').click();
  await s.page.locator('.bot-pixel-cell[data-r="2"][data-c="6"]').click();

  const paintedCells = await s.page.locator('.bot-pixel-cell[aria-pressed="true"]').count();
  ok('D5 连续拖拽绘制、自定义颜色与橡皮擦生效', paintedCells >= 5, `painted=${paintedCells}`);

  await s.page.locator('.bot-modal .bot-input[type="text"]').fill('像素小画家');
  await settle(s.page, 150);

  await s.page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-create-bot-pixel-editor.png') });

  // 提交创建
  await s.page.locator('.bot-modal .bot-btn-primary').click();
  await s.page.waitForSelector('.bot-modal:not(.bot-profile-modal)', { state: 'detached', timeout: 8000 });
  await settle(s.page, 300);

  const payload = deskState.createPayloads[0];
  ok(
    'D6 提交创建发送 12×12 avatar 与高清 PNG avatarDataUrl',
    payload && payload.name === '像素小画家'
      && Array.isArray(payload.avatar?.pattern)
      && payload.avatar.pattern.length === 12
      && typeof payload.avatarDataUrl === 'string'
      && payload.avatarDataUrl.startsWith('data:image/png;base64,'),
    payload ? `patternLen=${payload.avatar?.pattern?.length}, dataUrlLen=${payload.avatarDataUrl?.length}` : 'no payload',
  );

  // 验证联系人列表中展示新头像（img.bot-avatar-img 且 naturalWidth > 0）
  await s.page.waitForSelector('.fm-bot-row .bot-avatar-img', { timeout: 8000 });
  const imgInfo = await s.page.locator('.fm-bot-row .bot-avatar-img').first().evaluate((img) => ({
    complete: img.complete,
    naturalWidth: img.naturalWidth,
    naturalHeight: img.naturalHeight,
    src: img.getAttribute('src') || '',
  }));
  ok(
    'D7 创建后联系人列表立即渲染 256×256 高清 PNG 像素头像',
    imgInfo.complete && imgInfo.naturalWidth === 256 && imgInfo.naturalHeight === 256 && imgInfo.src.includes('/api/bots/'),
    JSON.stringify(imgInfo),
  );

  // 点击头像打开 Bot 资料页验证资料页同样展示新头像
  await s.page.locator('.fm-bot-row .bot-avatar-clickable').first().click();
  await s.page.waitForSelector('.bot-profile-modal .bot-avatar-img', { timeout: 8000 });
  await settle(s.page, 250);
  await s.page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-created-bot-avatar.png') });
  ok('D8 桌面端无 JS 异常', s.errors.length === 0, s.errors.join('; '));
  await s.close();

  // === 2. Mobile (390x844) ===
  const mobState = makeBotStubState();
  const m = await createSession(browser, {
    width: 390,
    height: 844,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: mobState.API_STUBS,
  });
  mobState.attach(m);

  await m.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await m.page.locator('#mobile-dock .dock-key[data-dock="contacts"]').click();
  await m.page.locator('[aria-label="添加 Bot 或朋友"]:visible').first().click();
  await m.page.locator('.bot-fab-menu-item:has-text("添加 Bot"):visible').first().click();
  await m.page.waitForSelector('.mobile-subpage[data-subpage="bot-form"]', { timeout: 8000 });
  await settle(m.page, 250);

  const mobileLayout = await m.page.evaluate(() => {
    const sub = document.querySelector('.mobile-subpage[data-subpage="bot-form"]');
    const scroll = sub?.querySelector('.bot-subpage-scroll');
    const grid = sub?.querySelector('.bot-pixel-grid');
    return {
      vw: window.innerWidth,
      scrollW: scroll ? scroll.scrollWidth : 0,
      clientW: scroll ? scroll.clientWidth : 0,
      gridW: grid ? grid.getBoundingClientRect().width : 0,
    };
  });
  ok(
    'M1 手机端 390px 全屏新建 Bot 像素画板零横向溢出',
    mobileLayout.scrollW <= mobileLayout.clientW + 2 && mobileLayout.gridW > 0 && mobileLayout.gridW <= 358,
    JSON.stringify(mobileLayout),
  );

  // 点击随机生成并选蓝色点画
  await m.page.locator('.mobile-subpage[data-subpage="bot-form"] .bot-pixel-tool-btn[data-tool="random"]').click();
  await m.page.locator('.mobile-subpage[data-subpage="bot-form"] .bot-color-swatch[data-color="#3B82F6"]').click();
  await m.page.locator('.mobile-subpage[data-subpage="bot-form"] .bot-pixel-cell[data-r="1"][data-c="5"]').click();
  await m.page.locator('.mobile-subpage[data-subpage="bot-form"] .bot-input[type="text"]').fill('移动端像素Bot');
  await settle(m.page, 200);

  await m.page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-create-bot-pixel-editor.png') });

  await m.page.locator('#bot-form-save-fab').click();
  await m.page.waitForSelector('.mobile-subpage[data-subpage="bot-form"]', { state: 'detached', timeout: 8000 });
  await m.page.waitForSelector('.fm-bot-row .bot-avatar-img', { timeout: 8000 });
  await settle(m.page, 250);

  const mobImgOk = await m.page.locator('.fm-bot-row .bot-avatar-img').first().evaluate((img) => img.complete && img.naturalWidth === 256);
  ok('M2 手机端创建后联系人列表立即展示 256×256 像素头像', mobImgOk);
  await m.page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-created-bot-avatar.png') });
  ok('M3 手机端无 JS 异常', m.errors.length === 0, m.errors.join('; '));
  await m.close();

  console.log(`bot-create-pixel-avatar: ${checks} assertions passed`);
} finally {
  await browser.close();
}
