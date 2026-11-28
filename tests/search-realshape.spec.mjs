// search-realshape.spec.mjs — 搜索面「真后端形状」集成腿
//（2026-10-20 搜索空结果修复批；作者报障「控制台搜消息记录零结果」的回归腿）。
//
// 为什么有这条腿：既有搜索家族 spec 全部走 4 条手工夹具（mobile-p2-search 的
// historyFixture 等）——键集合、字段在缺性、类型配比照不到真实数据路径。本次
// 报障的漏网机制正在于此：真实传输面上，中继隧道抖动窗把 /history 打成非 2xx
// （2026-10-20 16:50 实测：隧道断连，28 条在途 portal http cycle 同时
// "Output closed"，控制台收 502/504/截断体），而 fetchHistory 把一切非 2xx 吞
// 成 [] ⇒ 搜索面假装「0 条结果」。手工夹具永不发非 2xx ⇒ 这条路径零覆盖。
//
// 形状来源：在役网关（8080 实例）真实 API payload 原样抓取后**脱敏保形**——
//   · 每行的键集合、字段在缺性、类型、嵌套形状（attachments/fileChanges/
//     askUser.items/system.i18nKey 等）逐行保持真实原样（构建脚本校验：夹具
//     的每个键集合都必须在真实 payload 键集合普查中存在）；
//   · 字符串值替换为确定性占位文本，作者私有内容零进仓；
//   · 类型配比保持（systematic 1/8 抽样：ai/tool/user/system/askUser 五类
//     107 行，injected=true 注入行、带附件行、无 timestamp 行均在场）。
//   夹具：tests/fixtures/search-realshape/{history,sessions}.json
//
// Run: node <stand>/node_modules/@playwright/test/cli.js test tests/search-realshape.spec.mjs

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { settlePanel } from './_mobile-panel-settle.mjs';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const FIX = join(dirname(fileURLToPath(import.meta.url)), 'fixtures', 'search-realshape');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'realspec-root-session';
const KW = '样例关键词'; // 种植行关键词（一条真实非注入 user + 一条 ai + 一条 tool）

// 视口由各测试经 bootApp 的 setViewportSize 控制（桌面 1400×900 / 手机 375×812，
// 手机层激活判据 = matchMedia max-width:768px）；触面/配色文件级统一。
test.use({ hasTouch: true, colorScheme: 'dark' });

/** 真实 payload 脱敏保形夹具（见文件头「形状来源」）。 */
const realSessions = JSON.parse(readFileSync(join(FIX, 'sessions.json'), 'utf8'));
const realHistory = JSON.parse(readFileSync(join(FIX, 'history.json'), 'utf8'));

/** 传输故障注入档：real | http502 | malformed | notfound。 */
let historyMode = 'real';
let recencyHistory = Array.from({ length: 180 }, (_, i) => ({
  type: 'user', text: i >= 175 ? `近期命中词 ${i}` : `旧消息 ${i}`, timestamp: 1700000000000 + i * 1000,
}));

async function bootApp(page, { viewport } = {}) {
  if (viewport) await page.setViewportSize(viewport);
  await page.addInitScript(() => {
    localStorage.setItem('stand_token', 'e2e-token');
    localStorage.setItem('stand_locale', 'zh-CN');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/search/chat' && historyMode === 'index-order') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ hits: [1, 3, 2].map(i => ({ sid: SID, ord: i, kind: 'message', ts: 1700000000000 + i * 1000, snippet: `索引排序词 ${i}`, extra: { role: 'user' } })), total: 3, indexGeneration: 'test' }) });
    }
    if (p === '/api/search/chat' && ['recency', 'legacy', 'large'].includes(historyMode)) {
      return route.fulfill({ status: 503, contentType: 'application/json', body: '{"error":"unavailable"}' });
    }
    if (p === `/api/sessions/${SID}/history`) {
      if (['recency', 'legacy', 'large'].includes(historyMode)) {
        const latest = url.searchParams.get('latest') === 'true' && historyMode !== 'legacy';
        const limit = historyMode === 'legacy' ? Math.min(Number(url.searchParams.get('limit') || 50), 500) : Number(url.searchParams.get('limit') || 50);
        const offset = latest ? Math.max(0, recencyHistory.length - limit) : Number(url.searchParams.get('offset') || 0);
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ messages: recencyHistory.slice(offset, offset + limit), total: recencyHistory.length, latestApplied: latest, offset, hasMore: offset + limit < recencyHistory.length }) });
      }
      if (historyMode === 'http502') {
        return route.fulfill({ status: 502, contentType: 'application/json', body: '{"error":"bad gateway"}' });
      }
      if (historyMode === 'malformed') {
        // 截断体同族：200 + messages 键缺失（"Output closed" 半截响应的 API 面）。
        return route.fulfill({ status: 200, contentType: 'application/json', body: '{"total":0}' });
      }
      if (historyMode === 'notfound') {
        return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"not found"}' });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(realHistory) });
    }
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions' || p.startsWith('/api/sessions?')) {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(realSessions) });
      }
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
      sessions: realSessions.sessions,
      folders: realSessions.folders || [],
      activeId: SID,
    }));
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
    sendConfig();
    sendSessions();
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

/** 开面板（桌面 = 顶栏搜索键直开； morph 面族终态守护同 P2 腿）。 */
async function openSearchDesktop(page) {
  await page.evaluate(async () => (await import('/js/chatSearch.js')).openSearchModal());
  await expect(page.locator('#search-overlay')).toHaveClass(/on/);
  await settlePanel(page, { overlaySel: '#search-overlay', panelSel: '#search-modal' });
}

/** 开面板（手机 = 聊天头搜索键 → 页面化入口，mobile/chatChrome.js pushPage('search')）。
 *  🔴 手机腿复活批（2026-11-26 22:0x）：search-page-density 批（2026-11-21）把
 *  mobile/searchFace.js 整件退役后，本 helper 还在点已不存在的左列液态下拉头
 *  `.mh-dd[data-dd="left"] .mh-dd-hd` —— T4 从此**永远超时**，手机搜索面等于零
 *  覆盖（作者两条手机搜索报障能一路溜进产品，正因这条腿早就死了）。现改点真入口
 *  并等页面化收编完成（#search-modal 已在 .mobile-page-body 里）。 */
async function openSearchMobile(page) {
  await page.evaluate(() => document.querySelector('[data-chrome="search"]')?.click());
  await page.waitForFunction(() => {
    const md = document.getElementById('search-modal');
    return !!md && !!md.closest('.mobile-page-body') && md.getBoundingClientRect().width > 200;
  }, null, { timeout: 15000 });
  await settlePanel(page, { overlaySel: '#search-overlay', panelSel: '#search-modal' });
}

test('recency fallback finds newest-only keyword', async ({ page }) => {
  historyMode = 'recency';
  recencyHistory = Array.from({ length: 4100 }, (_, i) => ({ type: 'user', text: i >= 4090 ? `近期命中词 ${i}` : `旧消息 ${i}`, timestamp: 1700000000000 + i * 1000 }));
  await bootApp(page, { viewport: { width: 1400, height: 900 } });
  await openSearchDesktop(page);
  await page.locator('#search-keyword').fill('近期命中词');
  await expect(page.locator('#search-results .search-result').first()).toContainText('近期命中词 4099', { timeout: 8000 });
});

test('recency baseline browse starts with oldest page', async ({ page }) => {
  historyMode = 'recency';
  recencyHistory = Array.from({ length: 180 }, (_, i) => ({ type: 'user', text: `旧消息 ${i}`, timestamp: 1700000000000 + i * 1000 }));
  await bootApp(page, { viewport: { width: 1400, height: 900 } });
  await openSearchDesktop(page);
  await expect(page.locator('#search-results .search-result').first()).toContainText('旧消息 99', { timeout: 8000 });
});

test('recency large history is truncated visibly', async ({ page }) => {
  historyMode = 'large';
  recencyHistory = Array.from({ length: 4100 }, (_, i) => ({ type: 'user', text: `大历史词 ${i}`, timestamp: 1700000000000 + i * 1000 }));
  await bootApp(page, { viewport: { width: 1400, height: 900 } });
  await openSearchDesktop(page);
  await page.locator('#search-keyword').fill('大历史词');
  await expect(page.locator('#search-status')).toContainText('已搜最近 4000 条', { timeout: 12000 });
  await expect(page.locator('#search-status')).toContainText('已截断');
  await expect(page.locator('#search-results .search-result').first()).toContainText('大历史词 4099');
});

test('recency old backend remains usable and warns', async ({ page }) => {
  historyMode = 'legacy';
  recencyHistory = Array.from({ length: 180 }, (_, i) => ({ type: 'user', text: `旧服搜索 ${i}`, timestamp: 1700000000000 + i * 1000 }));
  await bootApp(page, { viewport: { width: 1400, height: 900 } });
  await openSearchDesktop(page);
  await page.locator('#search-keyword').fill('旧服搜索');
  await expect(page.locator('#search-status')).toContainText('旧版服务', { timeout: 12000 });
  await expect(page.locator('#search-results .search-result').first()).toContainText('旧服搜索 179');
});

test('index results are newest first', async ({ page }) => {
  historyMode = 'index-order';
  await bootApp(page, { viewport: { width: 1400, height: 900 } });
  await openSearchDesktop(page);
  await page.locator('#search-keyword').fill('索引排序词');
  await expect(page.locator('#search-results .search-result')).toHaveCount(3, { timeout: 12000 });
  const rows = page.locator('#search-results .search-result');
  await expect(rows.nth(0)).toContainText('索引排序词 3');
  await expect(rows.nth(1)).toContainText('索引排序词 2');
  await expect(rows.nth(2)).toContainText('索引排序词 1');
});

// ── T1 真形状关键词搜索（桌面）──────────────────────────────
// 真实形状数据（含 injected 注入行/无 ts 工具行/system·askUser 不可检索行）
// 上：种植行（user/ai）命中，tool 种植行被排除（2026-10-30 作者令①：搜索结果
// 只搜对话，tool call/result 不入结果），kind 词表 = data-kind 同款。
test('T1 real-shape keyword search hits user+ai, excludes tool, across real payload shapes (desktop)', async ({ page }) => {
  historyMode = 'real';
  await bootApp(page, { viewport: { width: 1400, height: 900 } });
  await openSearchDesktop(page);

  await page.locator('#search-keyword').fill(KW);
  await expect(page.locator('#search-status')).toHaveText(/^2 条结果/, { timeout: 8000 });

  const rows = page.locator('#search-results .search-result');
  await expect(rows).toHaveCount(2);
  const kinds = await rows.evaluateAll((els) => els.map((el) => el.getAttribute('data-kind')).sort());
  expect(kinds).toEqual(['ai', 'user']); // 对话两腿可检索；tool 种植行被排除

  // 工具行的真实形状字段（label 换行富串/input 为 JSON 字符串）即便含关键词
  // 也不入结果（作者令①）：
  await expect(page.locator('#search-results .search-result[data-kind="tool"]')).toHaveCount(0);
});

// ── T2 浏览流（真形状）───────────────────────────────────────
// 打开即 browse（open-into-browse v3.1）：真实形状全量分页渲染，system/
// askUser 不可检索行被滤除（真实 payload 里它们占 6/107）。
test('T2 real-shape browse stream renders searchable rows only (desktop)', async ({ page }) => {
  historyMode = 'real';
  await bootApp(page, { viewport: { width: 1400, height: 900 } });
  await openSearchDesktop(page);

  // 真形状可检索行 = 107 - 4 system - 2 askUser = 101；首页 cap 100。
  await expect(page.locator('#search-status')).toHaveText(/^100 条结果/, { timeout: 8000 });
  const rows = page.locator('#search-results .search-result');
  await expect(rows).toHaveCount(50); // RENDER_BATCH 首批
  const kinds = new Set(await rows.evaluateAll((els) => els.map((el) => el.getAttribute('data-kind'))));
  for (const k of kinds) expect(['user', 'agent', 'ai', 'tool']).toContain(k);
});

// ── T3 传输诚实化（本次报障的回归腿）─────────────────────────
// 非 2xx / 截断体 ⇒ 「加载失败: … + 重试」钮（既有 showError 面），绝不伪装
// 「0 条结果」；404（会话已删）⇒ 合法空态，无错误面。
test('T3 transport failure surfaces error+retry, never fake zero (the reported bug)', async ({ page }) => {
  historyMode = 'http502';
  await bootApp(page, { viewport: { width: 1400, height: 900 } });
  await openSearchDesktop(page);

  await page.locator('#search-keyword').fill(KW);
  const status = page.locator('#search-status');
  await expect(status).toContainText('搜索失败', { timeout: 8000 });
  await expect(status).toContainText('502');
  await expect(status).not.toContainText('条结果');        // 不再假装 0 条
  await expect(status.locator('button')).toHaveCount(1);   // 重试钮在场

  // 重试腿：故障解除 ⇒ 同一面板内直接恢复（真实使用 = 隧道回连后点重试）。
  historyMode = 'real';
  await status.locator('button').click();
  await expect(status).toHaveText(/^2 条结果/, { timeout: 8000 });

  // 截断体（200 + messages 缺失）同罪同罚。
  historyMode = 'malformed';
  await page.locator('#search-keyword').fill('占位');
  await expect(status).toContainText('搜索失败', { timeout: 8000 });
  await expect(status).toContainText('malformed history payload');
  await expect(status).not.toContainText('条结果');

  // 404 = 会话已删 ⇒ 合法空（无错误面、无重试钮）。
  historyMode = 'notfound';
  await page.locator('#search-keyword').fill(KW);
  await expect(status).toHaveText(/^0 条结果/, { timeout: 8000 });
  await expect(status.locator('button')).toHaveCount(0);
});

// ── T4 手机面真形状 + 角色筛选缝（P2 裁定②面在真形状上仍成立）─
test('T4 mobile P2 face on real shapes: main-session search + kind filter narrow', async ({ page }) => {
  historyMode = 'real';
  await bootApp(page, { viewport: { width: 375, height: 812 } });
  expect(await page.evaluate(() => document.body.classList.contains('mobile-layer'))).toBe(true);
  await openSearchMobile(page);

  await page.locator('#search-keyword').fill(KW);
  await expect(page.locator('#search-status')).toHaveText(/^主会话 · 2 条结果/, { timeout: 8000 });
  const rows = page.locator('#search-results .search-result');
  await expect(rows).toHaveCount(2);

  // 来源筛选（P2 唯一筛选行）在真形状数据上收窄：助手档 ⇒ 仅 ai 种植行
  // （「工具」档随作者令①退役——tool 行不入结果）。search-page-density 批：
  // 角色 select `#mh-search-kind` 退役，来源改由 chips 三档承担。
  await page.locator('#search-filter-row .search-source-chip[data-source="agent"]').click();
  await expect(rows).toHaveCount(1, { timeout: 8000 });
  await expect(rows.first()).toHaveAttribute('data-kind', 'ai');
  await page.locator('#search-filter-row .search-source-chip[data-source=""]').click();
  await expect(rows).toHaveCount(2, { timeout: 8000 });
});
