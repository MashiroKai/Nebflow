// ui-kit-bot-profile-dropdown.spec.mjs — Playwright E2E 验收：UI Kit + Bot 资料卡 + 下拉双 Bug 修复
import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
import { WebSocketServer } from 'ws';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(__dirname, '..');
const WEB = path.join(REPO, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = path.resolve(
  REPO,
  '..',
  '..',
  'tmp',
  'ui-kit-constraints-and-dropdown-fix-20261208',
  'evidence',
);
fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

const MOCK_BOT = {
  id: 'bot-test-1',
  name: '日程小助手',
  intro: '专注日程规划与提醒',
  sessionId: 'sess-bot-1',
  projectIds: ['proj-1', 'proj-2', 'proj-3'],
  plugins: ['bot-researcher'],
  modelRef: 'anthropic/claude-sonnet-4-5',
  soul: '# 日程小助手\n\n保持简洁清晰。',
};

const MOCK_MODELS = [
  { ref: 'anthropic/claude-sonnet-4-5', label: 'Claude Sonnet 4.5', description: '均衡主力' },
  { ref: 'openai/gpt-5.2', label: 'GPT-5.2', description: '通用推理' },
  { ref: 'google/gemini-2.5-pro', label: 'Gemini 2.5 Pro', description: '长上下文' },
];

const MOCK_PROJECTS = Array.from({ length: 16 }, (_, i) => ({
  id: `proj-${i + 1}`,
  name: `示例项目 ${i + 1}`,
  path: `D:\\projects\\demo-${i + 1}`,
}));

const MOCK_PLUGINS = [
  { name: 'bot-researcher', description: 'Bot 专属调研插件', botUsable: true },
  { name: 'bot-reviewer', description: 'Bot 专属审阅插件', botUsable: true },
];

function startServer() {
  const server = http.createServer((req, res) => {
    const urlPath = (req.url || '/').split('?')[0];
    const json = (obj) => {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify(obj));
    };

    if (urlPath === '/api/models') return json({ models: MOCK_MODELS });
    if (urlPath === '/api/projects') return json({ projects: MOCK_PROJECTS });
    if (urlPath === '/api/plugins') return json({ plugins: MOCK_PLUGINS, rejected: [] });
    if (urlPath === '/api/bots') return json({ bots: [MOCK_BOT] });
    if (urlPath === `/api/bots/${MOCK_BOT.id}/profile`) {
      return json({
        bot: MOCK_BOT,
        soul: MOCK_BOT.soul,
        models: MOCK_MODELS,
        projects: MOCK_PROJECTS,
        plugins: MOCK_PLUGINS,
      });
    }
    if (urlPath.startsWith(`/api/bots/${MOCK_BOT.id}`)) return json({ bot: MOCK_BOT });
    if (urlPath === '/api/neblink/status') return json({ loggedIn: false, peers: [] });
    if (urlPath === '/api/config') return json({ config: {} });
    if (urlPath.startsWith('/api/')) return json({});

    const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
    const file = path.resolve(WEB, rel);
    if (!file.startsWith(WEB) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) {
      res.writeHead(404);
      res.end('Not found');
      return;
    }
    const ext = path.extname(file);
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    fs.createReadStream(file).pipe(res);
  });

  const wss = new WebSocketServer({ server, path: '/ws' });
  wss.on('connection', (ws) => {
    ws.on('message', (buf) => {
      let msg;
      try { msg = JSON.parse(String(buf)); } catch { return; }
      if (msg.type === 'auth') {
        ws.send(JSON.stringify({ type: 'authOk', sessionId: 'sess-main' }));
        ws.send(JSON.stringify({
          type: 'serverConfig',
          language: 'zh-CN',
          thinking: { enabled: true, effort: 'medium', budgetTokens: 8192 },
          features: { bot: true },
          models: MOCK_MODELS,
        }));
        ws.send(JSON.stringify({ type: 'modelOptions', models: MOCK_MODELS }));
      } else if (msg.type === 'getModelOptions') {
        ws.send(JSON.stringify({ type: 'modelOptions', models: MOCK_MODELS }));
      }
    });
  });

  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, wss, url: `http://127.0.0.1:${addr.port}` });
    });
  });
}

async function openContext(browser, url, opts = {}) {
  const context = await browser.newContext({
    viewport: opts.mobile ? { width: 390, height: 844 } : { width: 1280, height: 840 },
    deviceScaleFactor: 1,
    hasTouch: !!opts.mobile,
    isMobile: !!opts.mobile,
  });
  await context.addInitScript((theme) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', theme);
  }, opts.theme || 'dark');

  const page = await context.newPage();
  await page.goto(url, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#composer-think-chip', { timeout: 15000 });
  await page.evaluate((theme) => {
    document.documentElement.setAttribute('data-theme', theme);
  }, opts.theme || 'dark');

  await page.evaluate(async (bot) => {
    const mod = await import('/js/botMode.js');
    mod.openBotProfileModal(bot);
  }, MOCK_BOT);

  await page.waitForSelector('.bot-profile-project-picker .stand-select-trigger', { timeout: 10000 });
  // Wait for async profile load & options sync
  await page.waitForTimeout(300);
  return { context, page };
}

async function verifyDropdownLifecycle(page, scrollSelector, shotScrolledPath) {
  const trigger = page.locator('.bot-profile-project-picker .stand-select-trigger');
  const menu = page.locator('.stand-select-menu');

  // 1. Open dropdown
  await trigger.click();
  await menu.waitFor({ state: 'visible', timeout: 5000 });

  const t1 = await trigger.boundingBox();
  const m1 = await menu.boundingBox();
  assert(t1 && m1, 'trigger/menu boundingBox must exist');
  const deltaBefore = m1.y - t1.y;

  // 2. Scroll container while trigger remains visible -> menu MUST follow trigger
  await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (el) el.scrollTop += 48;
  }, scrollSelector);
  await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));

  const t2 = await trigger.boundingBox();
  const m2 = await menu.boundingBox();
  assert(t2 && m2, 'trigger/menu boundingBox after scroll must exist');
  assert(Math.abs(t2.y - t1.y) > 10, `expected trigger to scroll, got t1.y=${t1.y}, t2.y=${t2.y}`);
  const belowGap = Math.abs(m2.y - (t2.y + t2.height) - 6);
  const aboveGap = Math.abs(t2.y - (m2.y + m2.height) - 6);
  assert(
    belowGap <= 3 || aboveGap <= 3,
    `dropdown failed to follow trigger on scroll: t2=(${t2.y},h=${t2.height}), m2=(${m2.y},h=${m2.height}), belowGap=${belowGap}, aboveGap=${aboveGap}`,
  );

  await page.screenshot({ path: shotScrolledPath });

  // 3. Re-click trigger -> MUST close
  await trigger.click();
  assert.equal(await menu.count(), 0, 're-clicking trigger must close dropdown');
  assert.equal(await trigger.getAttribute('aria-expanded'), 'false');

  // 4. Open again, click outside -> MUST close
  await trigger.click();
  await menu.waitFor({ state: 'visible', timeout: 5000 });
  await page.locator('.bot-profile-ap-pane .ap-name-label').click();
  assert.equal(await menu.count(), 0, 'clicking outside must close dropdown');

  // 5. Open again, press Escape -> MUST close
  await trigger.click();
  await menu.waitFor({ state: 'visible', timeout: 5000 });
  await page.keyboard.press('Escape');
  assert.equal(await menu.count(), 0, 'pressing Escape must close dropdown');
}

async function verifyIconOnlyPillGroup(page, groupSelector) {
  const btns = await page.locator(`${groupSelector} button`).evaluateAll((els) =>
    els.map((el) => ({
      text: el.innerText.trim(),
      hasSvg: el.querySelectorAll('svg').length > 0,
      ariaLabel: el.getAttribute('aria-label') || '',
      title: el.getAttribute('title') || '',
    })),
  );
  assert(btns.length >= 2, `expected >= 2 buttons in ${groupSelector}, got ${btns.length}`);
  for (const b of btns) {
    assert.equal(b.text, '', `floating pill button must be icon-only (no text), got "${b.text}"`);
    assert(b.hasSvg, `floating pill button in ${groupSelector} must contain <svg>`);
    assert(b.ariaLabel.length > 0, `floating pill button in ${groupSelector} must have aria-label`);
    assert(b.title.length > 0, `floating pill button in ${groupSelector} must have title`);
  }
}

async function verifyNoChevronMinimalistSelects(page, containerSelector) {
  const selects = await page.locator(`${containerSelector} .stand-select-trigger`).evaluateAll((els) =>
    els.map((el) => {
      const st = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      return {
        text: el.innerText.trim(),
        svgCount: el.querySelectorAll('svg').length,
        borderRadius: parseFloat(st.borderRadius) || 0,
        height: r.height,
        width: r.width,
        parentWidth: el.parentElement?.parentElement?.getBoundingClientRect().width || 0,
      };
    }),
  );
  assert(selects.length >= 3, `expected >= 3 .stand-select-trigger in ${containerSelector}, got ${selects.length}`);
  for (const s of selects) {
    assert.equal(s.svgCount, 0, `select trigger must NOT have chevron <svg>, got ${s.svgCount} (${s.text})`);
    assert(!/[▾▼⌄∨]/.test(s.text), `select trigger must NOT contain arrow glyphs, got "${s.text}"`);
    assert(s.borderRadius >= s.height / 2 - 1, `select trigger must be full-pill, got radius=${s.borderRadius}, h=${s.height}`);
    if (s.parentWidth > 260) {
      assert(s.width < s.parentWidth * 0.92, `select trigger should be compact pill, got width=${s.width} vs parentWidth=${s.parentWidth}`);
    }
  }
}

async function verifyCascadedModelSelect(page, shotPath) {
  const trigger = page.locator('.bot-profile-model-picker .stand-select-trigger');
  const menu = page.locator('.stand-select-menu');
  await trigger.click();
  await menu.waitFor({ state: 'visible', timeout: 5000 });

  // Level 1: provider group items must exist
  const groupItems = menu.locator('.stand-select-group-item');
  const groupCount = await groupItems.count();
  assert(groupCount >= 3, `expected >= 3 cascaded provider groups, got ${groupCount}`);
  if (shotPath) await page.screenshot({ path: shotPath });

  // Drill into 'openai'
  await menu.locator('.stand-select-group-item[data-group="openai"]').click();
  const backBtn = menu.locator('.stand-select-back');
  await backBtn.waitFor({ state: 'visible', timeout: 3000 });
  assert((await backBtn.innerText()).includes('openai'), 'back button must show active group openai');

  // Back to Level 1
  await backBtn.click();
  assert.equal(await menu.locator('.stand-select-back').count(), 0, 'back button must disappear on Level 1');
  assert((await menu.locator('.stand-select-group-item').count()) >= 3, 'Level 1 provider groups must restore');

  // Drill into 'openai' and pick GPT-5.2
  await menu.locator('.stand-select-group-item[data-group="openai"]').click();
  await menu.locator('.stand-select-item[data-value="openai/gpt-5.2"]').click();
  assert.equal(await menu.count(), 0, 'selecting cascaded leaf item must close menu');
  assert((await trigger.innerText()).includes('GPT-5.2'), `trigger must show selected model GPT-5.2, got ${await trigger.innerText()}`);
}

async function run() {
  const { server, wss, url } = await startServer();
  const browser = await chromium.launch({ headless: true });

  try {
    // ── Desktop Light ──
    {
      const { context, page } = await openContext(browser, url, { theme: 'light', mobile: false });
      const pillGroup = page.locator('.bot-profile-fab-bar .ui-pill-group');
      assert(await pillGroup.isVisible(), 'desktop light: .ui-pill-group must be visible');
      await verifyIconOnlyPillGroup(page, '.bot-profile-fab-bar .ui-pill-group');
      const saveBtn = page.locator('.bot-profile-save-btn');
      const saveStyle = await saveBtn.evaluate((el) => {
        const st = getComputedStyle(el);
        return { bg: st.backgroundColor, color: st.color, radius: st.borderRadius };
      });
      assert.equal(saveStyle.color, 'rgb(255, 255, 255)', `desktop light save text must be white, got ${saveStyle.color}`);
      assert.notEqual(saveStyle.bg, 'rgb(255, 255, 255)', 'desktop light save bg must not be white');

      const closeBtnBorder = await page.locator('.bot-profile-close-btn').evaluate((el) => getComputedStyle(el).borderTopWidth);
      assert.equal(closeBtnBorder, '0px', 'pill group child button must have 0px border');

      await verifyNoChevronMinimalistSelects(page, '.bot-profile-modal');
      await page.screenshot({ path: path.join(EVIDENCE_DIR, '01-desktop-light-bot-profile.png') });
      await verifyDropdownLifecycle(
        page,
        '.bot-profile-modal',
        path.join(EVIDENCE_DIR, '02-desktop-light-dropdown-scrolled.png'),
      );

      // Verify bottom clearance when scrolled to bottom (删除 Bot must not be occluded by fab bar)
      await page.evaluate(() => {
        const modal = document.querySelector('.bot-profile-modal');
        if (modal) modal.scrollTop = modal.scrollHeight;
      });
      const delBox = await page.locator('.bot-profile-delete-btn').boundingBox();
      const fabBox = await page.locator('.bot-profile-fab-bar').boundingBox();
      assert(delBox && fabBox, 'deleteBtn and fabBar boundingBox must exist');
      assert(
        delBox.y + delBox.height <= fabBox.y + 1,
        `deleteBtn occluded by fabBar at bottom scroll: delBottom=${delBox.y + delBox.height}, fabTop=${fabBox.y}`,
      );
      await context.close();
    }

    // ── Desktop Dark ──
    {
      const { context, page } = await openContext(browser, url, { theme: 'dark', mobile: false });
      await verifyIconOnlyPillGroup(page, '.bot-profile-fab-bar .ui-pill-group');
      const saveStyle = await page.locator('.bot-profile-save-btn').evaluate((el) => {
        const st = getComputedStyle(el);
        return { bg: st.backgroundColor, color: st.color };
      });
      assert.equal(saveStyle.color, 'rgb(255, 255, 255)', `desktop dark save text must be white, got ${saveStyle.color}`);
      assert.notEqual(saveStyle.bg, 'rgb(255, 255, 255)', 'desktop dark save bg must not be white');

      await verifyNoChevronMinimalistSelects(page, '.bot-profile-modal');
      await page.screenshot({ path: path.join(EVIDENCE_DIR, '03-desktop-dark-bot-profile.png') });
      await verifyCascadedModelSelect(
        page,
        path.join(EVIDENCE_DIR, '07-desktop-dark-cascaded-model-menu.png'),
      );
      await verifyDropdownLifecycle(
        page,
        '.bot-profile-modal',
        path.join(EVIDENCE_DIR, '04-desktop-dark-dropdown-scrolled.png'),
      );
      await context.close();
    }

    // ── Mobile Dark (390x844) ──
    {
      const { context, page } = await openContext(browser, url, { theme: 'dark', mobile: true });
      const pillGroup = page.locator('.stand-fab-group.is-pill.stand-fab-group--tr');
      assert(await pillGroup.isVisible(), 'mobile: .stand-fab-group.is-pill must be visible');
      await verifyIconOnlyPillGroup(page, '.stand-fab-group.is-pill.stand-fab-group--tr');
      const saveFab = page.locator('#bot-profile-save-fab');
      const saveStyle = await saveFab.evaluate((el) => {
        const st = getComputedStyle(el);
        return { bg: st.backgroundColor, color: st.color };
      });
      assert.equal(saveStyle.color, 'rgb(255, 255, 255)', `mobile save fab text must be white, got ${saveStyle.color}`);

      await verifyNoChevronMinimalistSelects(page, '.bot-subpage-scroll');
      await page.screenshot({ path: path.join(EVIDENCE_DIR, '05-mobile-dark-bot-profile.png') });
      await verifyDropdownLifecycle(
        page,
        '.bot-subpage-scroll',
        path.join(EVIDENCE_DIR, '06-mobile-dark-dropdown-scrolled.png'),
      );
      await context.close();
    }

    console.log('[ui-kit-bot-profile-dropdown] ALL PLAYWRIGHT ASSERTIONS PASSED');
  } finally {
    await browser.close();
    wss.close();
    server.close();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
