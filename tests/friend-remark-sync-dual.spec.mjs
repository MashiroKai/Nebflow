// friend-remark-sync-dual.spec.mjs — 双端（桌面 1440×900 + 手机 390×844）好友备注即时同步回归
// 验证通过 Profile 资料卡（profileFace.js）修改好友备注后，无需刷新页面，以下展示面立即生效：
//   1. Profile 资料卡自身标题（.pf-hero-name）
//   2. 好友列表（桌面 #panel-contacts / 手机 contacts 页）
//   3. 会话列表行（#fm-conversations .fm-row-name）
//   4. 聊天窗顶栏标题（.fm-modal-name）
//   5. 搜索结果（桌面 .fm-msg-search / 手机 .mobile-search 实时重绘 + 按新备注搜索命中）
// Run: node tests/friend-remark-sync-dual.spec.mjs
import { chromium } from 'playwright-core';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = join(ROOT, '..', '..', 'tmp', 'friend-remark-and-send-latency-20261209', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.woff2': 'font/woff2',
};

const UID = 'u-alice';
const CID = 'conv-u1';
const NAME0 = 'Alice';
const REMARK_INIT = '旧备注';
const REMARK_NEW = '新备注-即刻生效';

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}
const sleep = ms => new Promise(r => setTimeout(r, ms));

const browser = await chromium.launch();

async function runViewport(label, viewport, isMobile) {
  let currentRemark = REMARK_INIT;
  const ctx = await browser.newContext({ viewport, isMobile, hasTouch: isMobile });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.removeItem('fm_api_mock');
  });
  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', e => pageErrors.push(e.message));

  const wireFriend = () => ({
    userId: UID,
    username: 'alice_nb',
    display_name: NAME0,
    avatar: '',
    remark: currentRemark,
  });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    const file = normalize(join(WEB, p));
    if (!file.startsWith(normalize(WEB))) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.route('**/api/neblink/status', r => r.fulfill({
    json: { loggedIn: true, device: { id: 'd1', name: '本机', platform: 'windows', userDescription: '', avatarUrl: '' }, peers: [] },
  }));
  await page.route('**/api/friends', r => r.fulfill({
    json: { friends: [{ ...wireFriend(), since: new Date().toISOString() }], incoming: [], outgoing: [] },
  }));
  await page.route('**/api/conversations', r => r.fulfill({
    json: [{
      conversationId: CID,
      friend: wireFriend(),
      lastMessage: { id: 10, senderId: UID, kind: 'text', body: '开会纪要已发', createdAt: Date.now() },
      unreadCount: 0,
    }],
  }));
  await page.route('**/api/conversations/*/messages*', r => r.fulfill({
    json: [{ id: 10, senderId: UID, kind: 'text', body: '开会纪要已发', createdAt: Date.now() }],
  }));
  await page.route('**/api/conversations/search', r => r.fulfill({
    json: {
      hits: [{
        conversationId: CID,
        message: {
          id: 10,
          senderId: UID,
          kind: 'text',
          body: '开会纪要已发',
          createdAt: Date.now(),
        },
      }],
      pages: 1,
      truncated: false,
      failed: false,
    },
  }));
  await page.route('**/api/friends/*/remark', async (route) => {
    const body = route.request().postDataJSON();
    currentRemark = (body && typeof body.remark === 'string' && body.remark.trim()) ? body.remark.trim() : null;
    await route.fulfill({ json: { ok: true } });
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage(() => {});
    ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 's1', folders: [] }));
  });

  await page.goto('http://localhost:31337/index.html');
  await page.waitForSelector('#contacts-btn', { state: 'attached', timeout: 15000 });
  await sleep(800);
  if (!isMobile) {
    await page.click('#messages-btn');
    await sleep(500);
  }
  await page.waitForSelector('#fm-conversations .fm-conv-row', { timeout: 10000 });
  await sleep(300);

  // 1) 在搜索框输入关键字触发搜索结果渲染
  const searchInputSel = isMobile ? '[data-mh="msgsearch"] .mh-search-input' : '#fm-msg-search-input';
  await page.fill(searchInputSel, '开会');
  await page.press(searchInputSel, 'Enter');
  await page.waitForSelector('.mh-sr-group', { timeout: 5000 });
  await sleep(250);
  const searchBefore = await page.locator('.mh-sr-group').first().textContent();
  ok(`[${label}] 搜索结果初始显示旧备注`, Boolean(searchBefore && searchBefore.includes(REMARK_INIT)), searchBefore);

  // 清空搜索以便打开会话
  await page.fill(searchInputSel, '');
  await page.dispatchEvent(searchInputSel, 'input');
  await sleep(150);

  // 2) 打开好友聊天窗
  await page.locator('#fm-conversations .fm-conv-row').first().click();
  await page.waitForSelector('.fm-modal-name', { timeout: 5000 });
  const headerBefore = (await page.locator('.fm-modal-name').first().textContent())?.trim();
  ok(`[${label}] 聊天窗顶栏初始显示旧备注`, headerBefore === REMARK_INIT, headerBefore);

  // 3) 点击顶栏标题打开 Profile 资料卡并修改备注
  await page.locator('.fm-modal-name.fm-modal-title-btn').first().click();
  await page.waitForSelector('.pf-modal input[data-pf-input="remark"]', { timeout: 5000 });
  const pfInput = page.locator('.pf-modal input[data-pf-input="remark"]');
  await pfInput.click();
  await pfInput.fill(REMARK_NEW);
  await pfInput.press('Enter');
  await sleep(350);

  // 验证 Profile 资料卡自身标题即时更新
  const pfHeroName = (await page.locator('.pf-modal .pf-hero-name').textContent())?.trim();
  ok(`[${label}] Profile 资料卡 .pf-hero-name 即时更新`, pfHeroName === REMARK_NEW, pfHeroName);

  // 关闭 Profile 资料卡，检查聊天窗顶栏
  if (isMobile) {
    await page.locator('.cfg-modal-overlay .mobile-back-btn').first().click();
  } else {
    await page.locator('#profile-face-close').first().click();
  }
  await sleep(250);
  const headerAfter = (await page.locator('.fm-modal-name').first().textContent())?.trim();
  ok(`[${label}] 聊天窗顶栏标题即时更新`, headerAfter === REMARK_NEW, headerAfter);

  // 手机端需退回会话列表看列表行 & 搜索
  if (isMobile) {
    const backBtn = page.locator('#mobile-pages .mobile-page.live .mobile-back-btn, #mobile-pages .mobile-back-btn:visible').first();
    if (await backBtn.count() && await backBtn.isVisible()) await backBtn.click();
    await sleep(300);
  }

  // 4) 会话列表行即时更新
  const convNameAfter = (await page.locator('#fm-conversations .fm-row-name').first().textContent())?.trim();
  ok(`[${label}] 会话列表行即时更新`, convNameAfter === REMARK_NEW, convNameAfter);

  // 5) 搜索框按新备注搜索命中
  await page.fill(searchInputSel, REMARK_NEW);
  await page.press(searchInputSel, 'Enter');
  await sleep(300);
  const descHitText = await page.locator('.mh-sr-group-desc ~ .mh-sr-item, .mh-sr-sender').first().textContent().catch(() => '');
  ok(`[${label}] 按新备注搜索命中`, Boolean(descHitText && descHitText.includes(REMARK_NEW)), descHitText);

  // 截图存证（搜索命中 + 会话列表同框）
  const shotPath = join(EVIDENCE_DIR, `remark-sync-${label}-${viewport.width}x${viewport.height}.png`);
  await page.screenshot({ path: shotPath, fullPage: false });
  console.log(`SHOT  ${shotPath}`);

  // 清空搜索，切到联系人/好友列表验证即时更新
  await page.fill(searchInputSel, '');
  await page.dispatchEvent(searchInputSel, 'input');
  await sleep(150);

  if (isMobile) {
    await page.locator('#mobile-dock button:has-text("联系人"), [data-dock="contacts"], [data-tab="contacts"], button:has-text("联系人")').first().click();
    await sleep(250);
  } else {
    await page.click('#contacts-btn');
    await sleep(250);
  }
  const contactNameAfter = (await page.locator('#fm-contacts-body .fm-row-name').first().textContent())?.trim();
  ok(`[${label}] 好友列表/手机联系人页即时更新`, contactNameAfter === REMARK_NEW, contactNameAfter);

  ok(`[${label}] 零 page error`, pageErrors.length === 0, pageErrors.join('; '));
  await ctx.close();
}

await runViewport('desktop', { width: 1440, height: 900 }, false);
await runViewport('mobile', { width: 390, height: 844 }, true);

await browser.close();
if (failures > 0) {
  console.error(`\nFAILED: ${failures} check(s)`);
  process.exit(1);
}
console.log('\nALL PASSED');
