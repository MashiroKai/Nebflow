// search-media-type-and-back.spec.mjs — 聊天记录搜索 两个前端缺陷（作者 2026-12-05
// 08:22 手机 iOS Safari 实测报障，截图见批附件）。
//
// 判据（每条对应作者原话的一句）：
//   A1 「图片和视频的区分」：图片条目（`image.jpg` 与历史占位 `<inline image/jpeg>`
//        两种输入）**永不**披时长角标、**永不**落 `<video>` 元素；它们的角标是
//        **时间**，且时间文案今天档带「今天」前缀 —— 改前时间只印 `00:25`，与视频
//        时长角标同形同位，作者读成「这几张图片的时长」。
//   A2 「真视频才有时长」：视频条目落 `<video>` + 时长角标，文案以 `▶` 起头
//        （`▶ 0:03` 这种形态），时长来自真字节（fixtures/pop-artifacts/clip.webm）。
//   A3 「整块纯黑」：媒体网关落盘的件（`D:\…\media\weixin-inbound\…`，不在 uploads
//        路由上）经 nf-file 铸票取到缩略字节（img.src 命中 `/api/nf-file?…&ticket=`）；
//        无字节的历史占位条目不挂破图（不留 alt 文本盖在角标上），走中性占位
//        `search-media-nothumb`。
//   B  「我退出图片预览应该还是在搜索这个界面」：点开图片预览再关掉，仍停在搜索页，
//        且查询词 / 分类 tab / 结果列表 / 滚动位（DOM 未被重建）全部保住。
//
// 零后端 harness（与 tests/search-page-density.spec.mjs 同族）：page.route 从磁盘喂
// web/ 源树 + routeWebSocket 帧桩 + nf-ticket/nf-file 桩。
// Run: node node_modules/@playwright/test/cli.js test tests/search-media-type-and-back.spec.mjs

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { settlePage } from './_mobile-dock-nav.mjs';

const TESTS = dirname(fileURLToPath(import.meta.url));
const WEB = join(TESTS, '..', 'src', 'main', 'resources', 'web');
const CLIP_WEBM = join(TESTS, 'fixtures', 'pop-artifacts', 'clip.webm');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

/** 1×1 PNG —— 图片缩略字节桩（真件在 setups 之外，只用「能解码」这一条性质）。 */
const PNG_1PX = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg==',
  'base64');

const SID = 'smb-root-session';
const T0 = Date.now();
const INLINE_NAME = '<inline image/jpeg>';
const WEIXIN_PATH = 'D:\\stand-data\\media\\weixin-inbound\\5925e75c0164-im-bot\\v1-4380452069052023249-image.jpg';
const CLIP_PATH = '/tmp/smb-preview/clip.webm';

/** 会话历史夹具：一条用户消息带三件媒体 —— 与作者截图里的三张卡同形
 *  （真 `.jpg` + 历史占位 `<inline image/jpeg>` + 一件真视频做对照）。 */
function historyFixture() {
  return { messages: [
    { type: 'user', text: '这几张图看一下', timestamp: T0 - 60_000,
      attachments: [
        { type: 'image', name: 'image.jpg', path: WEIXIN_PATH },
        { type: 'image', name: INLINE_NAME },
        { type: 'video', name: 'clip.webm', path: CLIP_PATH },
      ] },
  ] };
}

async function bootApp(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/*', async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    // nf-file 字节腿（缩略图铸票后取数）：webm 喂真件，其余喂 1×1 PNG。
    if (p === '/api/nf-file') {
      const target = url.searchParams.get('path') || '';
      const isVid = /\.(mp4|webm|mov|m4v|ogv)$/i.test(target);
      return route.fulfill({
        status: 200,
        contentType: isVid ? 'video/webm' : 'image/png',
        body: isVid ? readFileSync(CLIP_WEBM) : PNG_1PX,
      });
    }
    if (p === '/api/nf-ticket') {
      let paths = [];
      try { paths = JSON.parse(req.postData() || '{}').paths || []; } catch { paths = []; }
      const tickets = {};
      for (const path of paths) tickets[path] = { t: 'e2e-ticket', exp: Date.now() + 600000 };
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets }) });
    }
    if (p === `/api/sessions/${SID}/history`) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(historyFixture()) });
    }
    if (p === '/api/sessions') {
      return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
      });
    }
    // 智能体身份卡（头像/显示名）：缺这条 = 两条 404 console error（既有 spec 同法供）。
    if (/^\/agents\/[^/]+\/agent\.json$/.test(p)) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ name: 'Nebula', displayName: 'Nebula' }) });
    }
    if (p.startsWith('/api/')) {
      // /api/search/chat 也落这里（`{}` 过不了索引体的形状闸）⇒ 走旧全扫回落腿，
      // 正是索引不可用时手机端真实的取数形态。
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
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{}', configured: true, onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      folders: [], activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let parsed;
      try { parsed = JSON.parse(raw); } catch { return; }
      if (parsed.type === 'getConfig') sendConfig();
      else if (parsed.type === 'getSessions' || parsed.type === 'listSessions') sendSessions();
      else if (parsed.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage', sessionId: parsed.sessionId, messages: [], hasMore: false, offset: 0,
        }));
      }
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

function watchErrors(page) {
  const errors = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  page.on('console', (m) => { if (m.type() === 'error') errors.push(`console: ${m.text()}`); });
  return errors;
}

async function openMobileSearch(page) {
  await page.locator('[data-chrome="search"]').click();
  await expect(page.locator('.mobile-page[data-page="search"]')).toHaveClass(/live/);
  await expect(page.locator('#search-overlay')).toHaveClass(/on/);
  await expect(page.locator('#search-modal')).toBeVisible();
  await settlePage(page, 'search');
}

/** 打开搜索页的「图片与视频」分类，等到网格出现三张卡（夹具固定件数）。 */
async function openMediaGrid(page) {
  await openMobileSearch(page);
  await page.locator('#search-tab-media').click();
  await expect(page.locator('#search-results .search-media-card')).toHaveCount(3, { timeout: 15000 });
  await page.waitForTimeout(400);   // 缩略图异步水合窗（铸票/解码）
}

/** 按名字定位一张媒体卡。 */
function cardByName(page, name) {
  return page.locator('#search-results .search-media-card')
    .filter({ has: page.locator('.search-media-name', { hasText: name }) });
}

test.describe('聊天记录搜索 · 媒体类型与预览返回栈（作者 2026-12-05 报障）', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: 'light' });

  test('A1 图片条目不披时长：image.jpg 与 <inline image/jpeg> 都不是视频', async ({ page }) => {
    const errors = watchErrors(page);
    await bootApp(page);
    await openMediaGrid(page);
    // 批附件（可选）：SMB_SHOT=<abs png> ⇒ 整屏截图（改前/改后同一机位，供交付对照）。
    if (process.env.SMB_SHOT) await page.screenshot({ path: process.env.SMB_SHOT });

    for (const name of ['image.jpg', INLINE_NAME]) {
      const card = cardByName(page, name).first();
      await expect(card).toHaveCount(1);
      // 图片 ⇒ 无时长角标、无 <video>、有 <img>。
      await expect(card.locator('.search-media-dur')).toHaveCount(0);
      await expect(card.locator('video')).toHaveCount(0);
      await expect(card.locator('img.search-media-thumb')).toHaveCount(1);
      // 角标是**时间**，今天档带「今天」前缀（改前只印 `00:25`，读起来就是时长）。
      const label = await card.locator('.search-media-time').textContent();
      expect(label).toMatch(/^今天 \d{2}:\d{2}$/);
      console.log(`[A1] ${name}：dur角标=${await card.locator('.search-media-dur').count()} `
        + `video元素=${await card.locator('video').count()} 时间角标="${label}"`);
    }
    expect(errors).toEqual([]);
  });

  test('A2 真视频才有时长：<video> + ▶ 时长角标（真 webm 字节）', async ({ page }) => {
    const errors = watchErrors(page);
    await bootApp(page);
    await openMediaGrid(page);

    const card = cardByName(page, 'clip.webm').first();
    await expect(card.locator('video.search-media-thumb')).toHaveCount(1);
    await expect(card.locator('img.search-media-thumb')).toHaveCount(0);
    // 时长来自浏览器 metadata 探针（真字节）⇒ 文案 = 「▶ m:ss」。
    await expect(card.locator('.search-media-dur')).toHaveText(/^▶ \d+:\d{2}$/, { timeout: 15000 });
    console.log('[A2] 视频时长角标读数 =', await card.locator('.search-media-dur').textContent());
    expect(errors).toEqual([]);
  });

  test('A3 黑缩略图：网关件走铸票腿取字节，占位条目走中性占位', async ({ page }) => {
    const errors = watchErrors(page);
    await bootApp(page);
    await openMediaGrid(page);

    // 媒体网关落盘的件（不在 uploads 路由上）：img.src 必须命中 nf-file 铸票腿。
    const weixinImg = cardByName(page, 'image.jpg').first().locator('img.search-media-thumb');
    await expect(weixinImg).toHaveAttribute('src', /\/api\/nf-file\?path=.*ticket=/, { timeout: 15000 });

    // 历史占位条目（索引里没有路径 ⇒ 没有字节）：不挂破图、不留 alt 文本。
    const inlineCard = cardByName(page, INLINE_NAME).first();
    await expect(inlineCard).toHaveClass(/search-media-nothumb/);
    const inlineAlt = await inlineCard.locator('img.search-media-thumb').getAttribute('alt');
    expect(inlineAlt || '').toBe('');
    // 时间角标没被 alt 文本/黑块挤掉。
    await expect(inlineCard.locator('.search-media-time')).toHaveText(/^今天 \d{2}:\d{2}$/);
    expect(errors).toEqual([]);
  });

  test('B 关闭预览回到搜索页：查询词/分类/结果/滚动位全部保留', async ({ page }) => {
    const errors = watchErrors(page);
    await bootApp(page);
    await openSearchKeywordFlow(page);

    // 预置：搜索态 = 分类「图片与视频」+ 关键词 + 结果列表在场。
    const results = page.locator('#search-results');
    await expect(results.locator('.search-media-card')).toHaveCount(2);
    // DOM 实例标记：关闭预览后仍在 ⇒ 结果面没有被重建（滚动位因此得以保留）。
    await page.evaluate(() => { document.getElementById('search-results').dataset.probe = 'kept'; });

    // 点开图片预览（应用内画廊）。
    await cardByName(page, 'image.jpg').first().click();
    await expect(page.locator('.nf-lightbox')).toHaveClass(/on/, { timeout: 15000 });

    // 关掉预览（画廊左上角关闭钮 = 作者说的「退出图片预览」）。
    await page.locator('.nf-lightbox .nf-lightbox-close').click();
    await expect(page.locator('.nf-lightbox')).not.toHaveClass(/on/);

    // 仍在搜索页：overlay 未关、关键词/分类/结果/滚动位都在。
    await expect(page.locator('#search-overlay')).toHaveClass(/on/);
    await expect(page.locator('#search-modal')).toBeVisible();
    expect(await page.locator('#search-keyword').inputValue()).toBe('image');
    await expect(page.locator('#search-tab-media')).toHaveAttribute('aria-selected', 'true');
    await expect(page.locator('#search-results .search-media-card')).toHaveCount(2);
    expect(await page.evaluate(() => document.getElementById('search-results').dataset.probe)).toBe('kept');
    // 主会话面没有被弹到前面：聊天根仍在搜索面之下（overlay 仍占层栈顶）。
    expect(errors).toEqual([]);
  });
});

/** 搜索态夹具：分类 tab = 图片与视频 + 关键词 'image'（命中 image.jpg 与
 *  `<inline image/jpeg>` 两条 —— 后者名字里也含 image）。 */
async function openSearchKeywordFlow(page) {
  await openMobileSearch(page);
  await page.locator('#search-tab-media').click();
  await expect(page.locator('#search-results .search-media-card')).toHaveCount(3, { timeout: 15000 });
  await page.locator('#search-keyword').fill('image');
  await expect(page.locator('#search-results .search-media-card')).toHaveCount(2, { timeout: 15000 });
  await page.waitForTimeout(400);
}
