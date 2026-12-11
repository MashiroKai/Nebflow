// link-layer-v01.spec.mjs — Link Layer v0.1 dual-viewport × dual-theme E2E & visual evidence
// Covers:
//   - Scene A: inline URL chip + standalone LinkCard (OG unfurl) + failed link ("待验证")
//   - Scene B: multi-source research ([1][2] superscripts + bottom source cluster + click highlight)
//   - Scene C: internal path chip -> click opens directly in Canvas (.canvas-md-viewer)
//   - Surfaces: Bot session, Temporary session, Ask dialog (global singleton)
//   - Viewports & Themes: Desktop 1440x900 & Mobile 390x844 x Light & Dark, zero horizontal overflow

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const SHOTS_DIR = process.env.SHOTS_DIR || '';

// 1x1 PNG fixture for favicon / thumbnail
const PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const INTERNAL_DOC_PATH = 'C:\\Users\\admin\\.stand\\projects\\uicard-rollout__20261208_131345.md';
const INTERNAL_DOC_CONTENT = [
  '# uicard 全局落地决策与 Catalog v0',
  '',
  '统一设计（2026-12-08 22:00 作者确认）：Catalog 与链接层是全局单例，Ask / Bot / 临时会话共用同一套视觉与交互。',
  '',
  '参考链接：https://xiaohu.ai/article/chatgpt-intelligent-ui',
].join('\n');

const BOT_MD = [
  '刚看了这篇 https://xiaohu.ai/article/chatgpt-intelligent-ui ，拆解得很细，核心是模型用 DIL 描述界面，编译器和客户端把它运行起来。',
  '',
  '官网是 https://mystand.space。然后是独立成段的链接',
  '',
  '参考仓库 https://github.com 与超长域名 https://very-long-subdomain-for-chip-overflow-check.example-enterprise-platform-cdn.co.uk/docs/reference 。',
  '',
  'https://xiaohu.ai/article/chatgpt-intelligent-ui',
  '',
  '失效链接测试：',
  '',
  'https://broken.example.test/404',
  '',
  '多来源研究：逆向拆解[1]发现补丁流量里 83% 是重复代码；官方 FAQ[2]确认交互状态不跨会话保留。',
  '',
  'Sources:',
  'https://xiaohu.ai/article/chatgpt-intelligent-ui',
  'https://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt',
  'https://www.openui.com/blog/how-chatgpt-intelligent-ui-works',
  '',
  `决策已落盘：${INTERNAL_DOC_PATH}，转交 Spider 实施。`,
].join('\n');

const UNFURL_MAP = {
  'https://xiaohu.ai/article/chatgpt-intelligent-ui': {
    url: 'https://xiaohu.ai/article/chatgpt-intelligent-ui',
    finalUrl: 'https://xiaohu.ai/article/chatgpt-intelligent-ui',
    domain: 'xiaohu.ai',
    status: 'ok',
    title: 'ChatGPT Intelligent UI 技术拆解：模型描述界面，编译器和客户端把它运行起来',
    description: '沿 DIL 描述、服务端编译和客户端运行的链路，拆开流式显示、状态更新与数据填入',
    image: '/__e2e_thumb.png',
    favicon: '/__e2e_fav.png',
    siteName: 'Xiaohu AI',
    fetchedAt: Date.now(),
  },
  'https://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt': {
    url: 'https://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt',
    finalUrl: 'https://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt',
    domain: 'help.openai.com',
    status: 'ok',
    title: 'Intelligent UI in ChatGPT',
    description: 'Official OpenAI Help Center guide for Intelligent UI.',
    favicon: '/__e2e_fav.png',
    fetchedAt: Date.now(),
  },
  'https://www.openui.com/blog/how-chatgpt-intelligent-ui-works': {
    url: 'https://www.openui.com/blog/how-chatgpt-intelligent-ui-works',
    finalUrl: 'https://www.openui.com/blog/how-chatgpt-intelligent-ui-works',
    domain: 'openui.com',
    status: 'ok',
    title: "How ChatGPT's Intelligent UI works",
    description: 'Architecture notes on dynamic UI blocks.',
    favicon: '/__e2e_fav.png',
    fetchedAt: Date.now(),
  },
  'https://xiaohu.ai/search?q=ui&lang=zh': {
    url: 'https://xiaohu.ai/search?q=ui&lang=zh',
    finalUrl: 'https://xiaohu.ai/search?q=ui&lang=zh',
    domain: 'xiaohu.ai',
    status: 'ok',
    title: 'Xiaohu Search',
    description: 'Search results',
    favicon: '/__e2e_fav.png',
    fetchedAt: Date.now(),
  },
  'https://mystand.space': {
    url: 'https://mystand.space',
    finalUrl: 'https://mystand.space',
    domain: 'mystand.space',
    status: 'ok',
    title: 'STAND — Be You, Be More',
    description: 'Stand workspace',
    favicon: '/__e2e_fav.png',
    fetchedAt: Date.now(),
  },
  'https://github.com': {
    url: 'https://github.com',
    finalUrl: 'https://github.com',
    domain: 'github.com',
    status: 'ok',
    title: 'GitHub · Change is constant',
    description: 'GitHub developer platform',
    favicon: '/__e2e_fav.png',
    fetchedAt: Date.now(),
  },
  'https://very-long-subdomain-for-chip-overflow-check.example-enterprise-platform-cdn.co.uk/docs/reference': {
    url: 'https://very-long-subdomain-for-chip-overflow-check.example-enterprise-platform-cdn.co.uk/docs/reference',
    finalUrl: 'https://very-long-subdomain-for-chip-overflow-check.example-enterprise-platform-cdn.co.uk/docs/reference',
    domain: 'very-long-subdomain-for-chip-overflow-check.example-enterprise-platform-cdn.co.uk',
    status: 'ok',
    title: 'Enterprise Reference Docs',
    favicon: '/__e2e_fav.png',
    fetchedAt: Date.now(),
  },
  'https://broken.example.test/404': {
    url: 'https://broken.example.test/404',
    finalUrl: 'https://broken.example.test/404',
    domain: 'broken.example.test',
    status: 'pending_verify',
    reason: 'http-404',
    fetchedAt: Date.now(),
  },
};

let server;
let baseUrl = '';

test.beforeAll(async () => {
  server = createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/__e2e_thumb.png' || p === '/__e2e_fav.png') {
      res.writeHead(200, { 'Content-Type': 'image/png' });
      res.end(PNG);
      return;
    }
    if (p.endsWith('/agent.json') || p === '/api/static-manifest') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end('{}');
      return;
    }
    const file = join(WEB_DIR, p);
    if (!file.startsWith(WEB_DIR)) {
      res.writeHead(403);
      res.end();
      return;
    }
    try {
      const body = readFileSync(file);
      res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
      res.end(body);
    } catch {
      res.writeHead(404);
      res.end('not found');
    }
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  baseUrl = `http://127.0.0.1:${server.address().port}`;
  if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });
});

test.afterAll(async () => {
  await new Promise((r) => server.close(r));
});

async function setupContext(browser, { width, height, theme }) {
  const ctx = await browser.newContext({ viewport: { width, height } });
  await ctx.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', th);
    localStorage.setItem('stand_theme', th);
    localStorage.setItem('stand_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  }, theme);

  const page = await ctx.newPage();
  const pageErrors = [];
  const consoleErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e.message || e)));
  page.on('console', (m) => {
    if (m.type() === 'error') consoleErrors.push(m.text());
  });

  await page.route('**/api/**', async (route) => {
    const u = new URL(route.request().url());
    if (u.pathname === '/api/link/img') {
      const target = u.searchParams.get('u') || '';
      if (target === '/__e2e_thumb.png' || target === '/__e2e_fav.png') {
        return route.fulfill({
          status: 200,
          contentType: 'image/png',
          headers: {
            'Cache-Control': 'private, max-age=604800',
            'X-Content-Type-Options': 'nosniff',
          },
          body: PNG,
        });
      }
      return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"http-404"}' });
    }
    if (u.pathname === '/api/link/unfurl') {
      const target = u.searchParams.get('url') || '';
      const payload = UNFURL_MAP[target] || {
        url: target,
        finalUrl: target,
        domain: '',
        status: 'pending_verify',
        reason: 'http-404',
        fetchedAt: Date.now(),
      };
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(payload),
      });
    }
    if (u.pathname === '/api/nf-ticket') {
      const tickets = {};
      try {
        const post = route.request().postDataBuffer();
        const j = post ? JSON.parse(post.toString('utf8')) : {};
        for (const k of Object.keys(j.paths || {})) {
          tickets[k] = { t: 'e2e-ticket', exp: Date.now() + 1800000, size: INTERNAL_DOC_CONTENT.length };
        }
      } catch {}
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets }) });
    }
    if (u.pathname === '/api/nf-file') {
      return route.fulfill({
        status: 200,
        contentType: 'text/markdown; charset=utf-8',
        body: INTERNAL_DOC_CONTENT,
      });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') {
        ws.send(JSON.stringify({ type: 'pong' }));
        return;
      }
      if (m.type === 'listAgents') {
        ws.send(JSON.stringify({ type: 'agentList', agents: [{ name: 'Nebula', displayName: 'Nebula' }] }));
        return;
      }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: m.sessionId,
          ...(m.requestId ? { requestId: m.requestId } : {}),
          hasMore: false,
          offset: 0,
          total: 2,
          messages: [
            { id: 'u1', type: 'user', text: '帮我看看这篇讲了什么，并总结来源和决策文件', timestamp: Date.now() - 2000 },
            { id: 'a1', type: 'ai', text: BOT_MD, timestamp: Date.now() - 1000 },
          ],
        }));
      }
      if (m.type === 'pop.readFile') {
        ws.send(JSON.stringify({
          type: 'fileContent',
          path: m.path,
          absPath: m.path,
          itemType: 'markdown',
          fileName: 'uicard-rollout__20261208_131345.md',
          content: INTERNAL_DOC_CONTENT,
          size: INTERNAL_DOC_CONTENT.length,
        }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', config: '{"features":{}}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [
        { id: 's-bot', name: 'Bot 会话 · Link Layer', agentName: 'Nebula', title: 'Bot 会话 · Link Layer', sessionKind: 'bot', updatedAt: Date.now() },
        { id: 's-temp', name: '临时会话 · Link Layer', agentName: 'Temp', title: '临时会话 · Link Layer', sessionKind: 'temp', temporary: true, updatedAt: Date.now() - 5000 },
      ],
      activeId: 's-bot',
      folders: [],
    }));
  });

  await page.goto(`${baseUrl}/index.html`);
  await page.waitForFunction(() => !document.documentElement.classList.contains('nf-boot-gate'), null, { timeout: 15000 });
  await page.evaluate((th) => {
    document.documentElement.dataset.theme = th;
    if (th === 'dark') document.documentElement.classList.add('dark');
    else document.documentElement.classList.remove('dark');
  }, theme);
  await page.waitForTimeout(250);

  return { ctx, page, pageErrors, consoleErrors };
}

async function assertNoHorizontalOverflow(page, label) {
  const overflow = await page.evaluate(() => {
    const docOverflow = document.documentElement.scrollWidth > document.documentElement.clientWidth + 1;
    const chatEl = document.getElementById('chat');
    const chatOverflow = chatEl ? chatEl.scrollWidth > chatEl.clientWidth + 1 : false;
    return {
      docOverflow,
      docScroll: document.documentElement.scrollWidth,
      docClient: document.documentElement.clientWidth,
      chatOverflow,
      chatScroll: chatEl ? chatEl.scrollWidth : 0,
      chatClient: chatEl ? chatEl.clientWidth : 0,
    };
  });
  expect(overflow.docOverflow, `${label} document horizontal overflow: ${JSON.stringify(overflow)}`).toBe(false);
  expect(overflow.chatOverflow, `${label} #chat horizontal overflow: ${JSON.stringify(overflow)}`).toBe(false);
}

test.describe('Link Layer v0.1 E2E (Ask / Bot / Temp x Desktop & Mobile x Light & Dark)', () => {
  test('Desktop 1440x900 Light: Bot + Temp + Ask + Internal Canvas + Zero Overflow', async ({ browser }) => {
    const { ctx, page, pageErrors, consoleErrors } = await setupContext(browser, {
      width: 1440,
      height: 900,
      theme: 'light',
    });

    // 1. Bot session: Scene A (chip + LinkCard + pending_verify), Scene B (sources), Scene C (internal chip)
    const chat = page.locator('#chat');
    await expect(chat.locator('.nf-link-chip').first()).toBeVisible({ timeout: 10000 });
    await expect(chat.locator('.nf-link-chip[data-link-domain="xiaohu.ai"]').first()).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    const favImg = chat.locator('.nf-link-chip[data-link-domain="xiaohu.ai"] img.nf-link-fav-img').first();
    await expect(favImg).toBeVisible({ timeout: 10000 });
    await expect(favImg).toHaveAttribute('src', /\/api\/link\/img\?u=/);
    await expect(chat.locator('.nf-link-card')).toHaveCount(2);

    // Alignment batch checks in live Bot chat:
    // (1) Bare URL + full-width period + CJK sentence does NOT swallow CJK into IDNA
    const mystandChip = chat.locator('.nf-link-chip[data-link-domain="mystand.space"]');
    await expect(mystandChip).toHaveCount(1);
    await expect(mystandChip).toHaveAttribute('data-link-url', 'https://mystand.space');
    await expect(mystandChip).not.toContainText('xn--');
    await expect(chat.locator('.nf-link-chip[data-link-domain*="xn--"]')).toHaveCount(0);
    await expect(chat).toContainText('。然后是独立成段的链接');

    // (2) github.com chip hydrated ok
    await expect(chat.locator('.nf-link-chip[data-link-domain="github.com"]')).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });

    // (3) Long-domain .nf-link-chip single-line ellipsis + icon flex:none
    const longChip = chat.locator('.nf-link-chip[data-link-domain="very-long-subdomain-for-chip-overflow-check.example-enterprise-platform-cdn.co.uk"]');
    await expect(longChip).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    const longChipGeom = await longChip.evaluate((el) => {
      const text = el.querySelector('.nf-link-chip-text');
      const fav = el.querySelector('.nf-link-chip-fav');
      const cs = text ? getComputedStyle(text) : null;
      const favCs = fav ? getComputedStyle(fav) : null;
      const rect = el.getBoundingClientRect();
      return {
        height: rect.height,
        whiteSpace: cs?.whiteSpace,
        overflow: cs?.overflow,
        textOverflow: cs?.textOverflow,
        minWidth: cs?.minWidth,
        favFlex: favCs ? `${favCs.flexGrow} ${favCs.flexShrink} ${favCs.flexBasis}` : '',
        favWidth: fav?.getBoundingClientRect().width || 0,
      };
    });
    expect(longChipGeom.height).toBeLessThanOrEqual(30);
    expect(longChipGeom.whiteSpace).toBe('nowrap');
    expect(longChipGeom.overflow).toBe('hidden');
    expect(longChipGeom.textOverflow).toBe('ellipsis');
    expect(longChipGeom.minWidth).toBe('0px');
    expect(longChipGeom.favFlex).toBe('0 0 auto');
    expect(longChipGeom.favWidth).toBeGreaterThanOrEqual(14);

    const okCard = chat.locator('.nf-link-card[data-link-domain="xiaohu.ai"]');
    await expect(okCard).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(okCard.locator('.nf-link-card-title')).toContainText('ChatGPT Intelligent UI 技术拆解');
    await expect(okCard.locator('.nf-link-card-desc')).toContainText('沿 DIL 描述');
    const thumbImg = okCard.locator('.nf-link-card-thumb img');
    await expect(thumbImg).toBeVisible({ timeout: 10000 });
    await expect(thumbImg).toHaveAttribute('src', /\/api\/link\/img\?u=/);

    // (4) LinkCard head has NO favicon; meta row has 14px aligned favicon; thumb is 4:3 with object-fit: cover
    await expect(okCard.locator('.nf-link-card-head .nf-link-card-fav')).toHaveCount(0);
    const metaFav = okCard.locator('.nf-link-card-meta .nf-link-card-fav');
    await expect(metaFav).toHaveCount(1);
    const cardGeom = await okCard.evaluate((card) => {
      const fav = card.querySelector('.nf-link-card-meta .nf-link-card-fav');
      const dom = card.querySelector('.nf-link-card-meta .nf-link-card-domain');
      const thumb = card.querySelector('.nf-link-card-thumb');
      const img = card.querySelector('.nf-link-card-thumb img');
      const favRect = fav?.getBoundingClientRect();
      const domRect = dom?.getBoundingClientRect();
      const thumbRect = thumb?.getBoundingClientRect();
      const imgRect = img?.getBoundingClientRect();
      const imgCs = img ? getComputedStyle(img) : null;
      return {
        favW: favRect?.width || 0,
        favH: favRect?.height || 0,
        favCenterY: favRect ? favRect.top + favRect.height / 2 : 0,
        domCenterY: domRect ? domRect.top + domRect.height / 2 : 0,
        thumbW: thumbRect?.width || 0,
        thumbH: thumbRect?.height || 0,
        imgW: imgRect?.width || 0,
        imgH: imgRect?.height || 0,
        objectFit: imgCs?.objectFit || '',
      };
    });
    expect(Math.round(cardGeom.favW)).toBe(14);
    expect(Math.round(cardGeom.favH)).toBe(14);
    expect(Math.abs(cardGeom.favCenterY - cardGeom.domCenterY)).toBeLessThanOrEqual(3);
    expect(Math.abs(cardGeom.thumbW / cardGeom.thumbH - 4 / 3)).toBeLessThan(0.05);
    expect(Math.abs(cardGeom.imgW - cardGeom.thumbW)).toBeLessThanOrEqual(1);
    expect(Math.abs(cardGeom.imgH - cardGeom.thumbH)).toBeLessThanOrEqual(1);
    expect(cardGeom.objectFit).toBe('cover');

    const pendingCard = chat.locator('.nf-link-card[data-link-domain="broken.example.test"]');
    await expect(pendingCard).toHaveAttribute('data-link-state', 'pending_verify', { timeout: 10000 });
    await expect(pendingCard.locator('.nf-link-card-badge')).toContainText('待验证');
    await expect(pendingCard.locator('.nf-link-card-url')).toContainText('https://broken.example.test/404');

    // Scene B: superscripts + hydrated source cluster
    await expect(chat.locator('.nf-cite-sup[data-cite-index="1"]')).toBeVisible();
    await expect(chat.locator('.nf-cite-sup[data-cite-index="2"]')).toBeVisible();
    await expect(chat.locator('.nf-source-item')).toHaveCount(3);
    await expect(chat.locator('.nf-source-item[data-cite-index="2"]')).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(chat.locator('.nf-source-item[data-cite-index="2"] .nf-source-title')).toContainText('Intelligent UI in ChatGPT');

    // Click citation superscript -> highlights matching source item
    await chat.locator('.nf-cite-sup[data-cite-index="1"]').click();
    await expect(chat.locator('.nf-source-item[data-cite-index="1"]')).toHaveClass(/nf-source-item-highlight/);

    await assertNoHorizontalOverflow(page, 'desktop-light-bot');
    if (SHOTS_DIR) {
      await chat.locator('.nf-link-card').first().scrollIntoViewIfNeeded();
      await page.screenshot({ path: join(SHOTS_DIR, 'desktop-light-bot-links.png') });
    }

    // 2. Temporary session parity (renderMarkdownWithMath shared pipeline + bare URL chip unfurl)
    await page.evaluate(async (md) => {
      const { renderMarkdownWithMath } = await import('/js/utils.js');
      const tempBox = document.createElement('div');
      tempBox.id = 'e2e-temp-session';
      tempBox.className = 'msg-content';
      tempBox.innerHTML = renderMarkdownWithMath(md);
      document.getElementById('chat')?.appendChild(tempBox);
    }, BOT_MD);
    const tempBox = page.locator('#e2e-temp-session');
    await expect(tempBox.locator('.nf-link-card[data-link-domain="xiaohu.ai"]')).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(tempBox.locator('.nf-link-chip[data-link-domain="xiaohu.ai"]').first()).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(tempBox.locator('.nf-link-chip[data-link-domain="xiaohu.ai"] img.nf-link-fav-img').first()).toBeVisible({ timeout: 10000 });
    await expect(tempBox.locator('.nf-internal-chip')).toBeVisible();
    await tempBox.evaluate((el) => el.remove());

    // 3. Ask session parity (window.renderMarkdown shared pipeline + bare URL chip unfurl)
    await page.evaluate((md) => {
      const host = document.createElement('div');
      host.id = 'e2e-ask-dialog';
      host.className = 'ask-dialog-body';
      host.style.cssText = 'position:fixed;right:24px;bottom:24px;width:420px;max-height:70vh;overflow:auto;z-index:9999;background:var(--surface);border:1px solid var(--line);border-radius:16px;padding:16px;box-shadow:0 12px 32px rgba(0,0,0,0.18);';
      host.innerHTML = `<div style="font-weight:700;font-size:13px;margin-bottom:8px;">Ask 会话 · 全局单例一致性验证</div><div class="ask-answer">${window.renderMarkdown(md)}</div>`;
      document.body.appendChild(host);
    }, BOT_MD);
    const askBox = page.locator('#e2e-ask-dialog');
    await expect(askBox.locator('.nf-link-card[data-link-domain="xiaohu.ai"]')).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(askBox.locator('.nf-link-chip[data-link-domain="xiaohu.ai"]').first()).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(askBox.locator('.nf-link-chip[data-link-domain="xiaohu.ai"] img.nf-link-fav-img').first()).toBeVisible({ timeout: 10000 });
    await expect(askBox.locator('.nf-source-item')).toHaveCount(3);
    await expect(askBox.locator('.nf-internal-chip')).toBeVisible();
    if (SHOTS_DIR) {
      await page.screenshot({ path: join(SHOTS_DIR, 'desktop-light-ask-links.png') });
    }
    await askBox.evaluate((el) => el.remove());

    // 4. Scene C: click internal chip -> opens directly in Canvas (.canvas-md-viewer)
    const internalChip = chat.locator('.nf-internal-chip').first();
    await internalChip.scrollIntoViewIfNeeded();
    await internalChip.click();
    const viewer = page.locator('.canvas-md-viewer').first();
    await expect(viewer).toBeVisible({ timeout: 10000 });
    await expect(viewer).toContainText('uicard 全局落地决策与 Catalog v0');
    await expect(viewer.locator('.nf-link-chip')).toBeVisible();
    if (SHOTS_DIR) {
      await page.screenshot({ path: join(SHOTS_DIR, 'desktop-light-canvas-opened.png') });
    }

    expect(pageErrors, 'desktop-light pageErrors').toEqual([]);
    expect(consoleErrors, 'desktop-light consoleErrors').toEqual([]);
    await ctx.close();
  });

  test('Desktop 1440x900 Dark: Link Layer rendering & zero overflow', async ({ browser }) => {
    const { ctx, page, pageErrors, consoleErrors } = await setupContext(browser, {
      width: 1440,
      height: 900,
      theme: 'dark',
    });

    const chat = page.locator('#chat');
    await expect(chat.locator('.nf-link-card[data-link-domain="xiaohu.ai"]')).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(chat.locator('.nf-link-card[data-link-domain="broken.example.test"]')).toHaveAttribute('data-link-state', 'pending_verify', { timeout: 10000 });
    await expect(chat.locator('.nf-source-item[data-cite-index="1"]')).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(chat.locator('.nf-internal-chip')).toBeVisible();

    await assertNoHorizontalOverflow(page, 'desktop-dark');
    if (SHOTS_DIR) {
      await chat.locator('.nf-link-card').first().scrollIntoViewIfNeeded();
      await page.screenshot({ path: join(SHOTS_DIR, 'desktop-dark-bot-links.png') });
    }

    expect(pageErrors, 'desktop-dark pageErrors').toEqual([]);
    expect(consoleErrors, 'desktop-dark consoleErrors').toEqual([]);
    await ctx.close();
  });

  test('Mobile 390x844 Light & Dark: Link Layer rendering & zero horizontal overflow', async ({ browser }) => {
    for (const theme of ['light', 'dark']) {
      const { ctx, page, pageErrors, consoleErrors } = await setupContext(browser, {
        width: 390,
        height: 844,
        theme,
      });

      await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 15000 });
      await page.evaluate(async () => {
        const m = await import('/js/mobile/navController.js');
        if (typeof m.navigateTo === 'function') m.navigateTo('chat');
      });

      const chat = page.locator('#chat');
      await expect(chat.locator('.nf-link-card[data-link-domain="xiaohu.ai"]')).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
      await expect(chat.locator('.nf-link-card[data-link-domain="broken.example.test"]')).toHaveAttribute('data-link-state', 'pending_verify', { timeout: 10000 });
      await expect(chat.locator('.nf-source-item')).toHaveCount(3);
      await expect(chat.locator('.nf-internal-chip')).toBeVisible();

      await assertNoHorizontalOverflow(page, `mobile-${theme}`);
      if (SHOTS_DIR) {
        await chat.locator('.nf-link-card').first().scrollIntoViewIfNeeded();
        await page.screenshot({ path: join(SHOTS_DIR, `mobile-${theme}-links.png`) });
      }

      expect(pageErrors, `mobile-${theme} pageErrors`).toEqual([]);
      expect(consoleErrors, `mobile-${theme} consoleErrors`).toEqual([]);
      await ctx.close();
    }
  });

  test('Bare URL text-node chipping: 6 edge cases + safe mode + attribute guard + unfurl', async ({ browser }) => {
    const { ctx, page, pageErrors, consoleErrors } = await setupContext(browser, {
      width: 1440,
      height: 900,
      theme: 'light',
    });

    const results = await page.evaluate(async () => {
      const { transformLinksAndPaths } = await import('/js/linkLayer.js');
      const { renderMarkdownWithMath } = await import('/js/utils.js');

      // 1. 中文句子中段裸 URL（含无空格紧接中文与标点场景）
      const case1Html = transformLinksAndPaths(
        '<p>请看这里https://xiaohu.ai/article/chatgpt-intelligent-ui，后续还有拆解说明。</p>'
      );

      // 2. 句尾带标点（中英文句号/括号/引号等）
      const case2Html = transformLinksAndPaths(
        '<p>参见（https://xiaohu.ai/article/chatgpt-intelligent-ui）。以及"https://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt"!</p>'
      );
      const case2EntitiesHtml = transformLinksAndPaths(
        '<p>引号实体：&quot;https://xiaohu.ai/article/chatgpt-intelligent-ui&quot;。</p>'
      );

      // 3. 已是 [label](url) 的不得双处理（无嵌套 <a>、保留 customTitle）
      const case3Html = renderMarkdownWithMath(
        '推荐阅读[自定义标题](https://xiaohu.ai/article/chatgpt-intelligent-ui)继续了解。'
      );

      // 4. 代码围栏 / 行内代码内 URL 保持原样
      const case4Html = renderMarkdownWithMath(
        '行内代码 `https://xiaohu.ai/inline-code` 不应转换。\n\n```text\nhttps://xiaohu.ai/fenced-code\n```'
      );

      // 5. 含 &amp; 查询串（href 与 data-link-url 正确还原并在属性中安全转义）
      const case5Html = transformLinksAndPaths(
        '<p>搜索结果：https://xiaohu.ai/search?q=ui&amp;lang=zh。</p>'
      );

      // 6. 行尾 URL（无尾部空白或标点）
      const case6Html = transformLinksAndPaths(
        '<p>行尾直贴 https://xiaohu.ai/article/chatgpt-intelligent-ui</p>'
      );

      // 7. 属性残留防护（= / =" / =' 后不匹配）与 safe 档策略
      const attrGuardHtml = transformLinksAndPaths(
        '<p>attr=https://xiaohu.ai/eq data-a="https://xiaohu.ai/dq" data-b=\'https://xiaohu.ai/sq\'</p>'
      );
      const safeHtml = transformLinksAndPaths(
        '<p>安全档裸链 https://xiaohu.ai/article/chatgpt-intelligent-ui 与内部路径 docs/readme.md</p>',
        { safe: true }
      );

      // Mount case 1, 2, 3, 4, 5, 6 into DOM to verify structure + MutationObserver unfurl
      const box = document.createElement('div');
      box.id = 'e2e-bare-url-cases';
      box.className = 'msg-content';
      box.innerHTML = [
        `<div data-case="1">${case1Html}</div>`,
        `<div data-case="2">${case2Html}</div>`,
        `<div data-case="2b">${case2EntitiesHtml}</div>`,
        `<div data-case="3">${case3Html}</div>`,
        `<div data-case="4">${case4Html}</div>`,
        `<div data-case="5">${case5Html}</div>`,
        `<div data-case="6">${case6Html}</div>`,
        `<div data-case="attr">${attrGuardHtml}</div>`,
        `<div data-case="safe">${safeHtml}</div>`,
      ].join('');
      document.getElementById('chat')?.appendChild(box);

      return {
        case1Text: box.querySelector('[data-case="1"]')?.textContent || '',
        case2Text: box.querySelector('[data-case="2"]')?.textContent || '',
        case2bText: box.querySelector('[data-case="2b"]')?.textContent || '',
        case3Count: box.querySelectorAll('[data-case="3"] a.nf-link-chip').length,
        case3NestedA: box.querySelectorAll('[data-case="3"] a a').length,
        case3Title: box.querySelector('[data-case="3"] .nf-link-chip-title')?.textContent || '',
        case4ChipCount: box.querySelectorAll('[data-case="4"] .nf-link-chip').length,
        case4CodeText: box.querySelector('[data-case="4"] code')?.textContent || '',
        case4PreText: box.querySelector('[data-case="4"] pre')?.textContent || '',
        case5Url: box.querySelector('[data-case="5"] .nf-link-chip')?.getAttribute('data-link-url') || '',
        case5Href: box.querySelector('[data-case="5"] .nf-link-chip')?.getAttribute('href') || '',
        case5Text: box.querySelector('[data-case="5"]')?.textContent || '',
        case6Url: box.querySelector('[data-case="6"] .nf-link-chip')?.getAttribute('data-link-url') || '',
        attrChipCount: box.querySelectorAll('[data-case="attr"] .nf-link-chip').length,
        safeBareChipCount: box.querySelectorAll('[data-case="safe"] .nf-link-chip').length,
        safeInternalChipCount: box.querySelectorAll('[data-case="safe"] .nf-internal-chip').length,
      };
    });

    // ① 中文句子中段裸 URL
    expect(results.case1Text).toContain('请看这里');
    expect(results.case1Text).toContain('，后续还有拆解说明。');
    await expect(page.locator('#e2e-bare-url-cases [data-case="1"] .nf-link-chip')).toHaveAttribute(
      'data-link-url',
      'https://xiaohu.ai/article/chatgpt-intelligent-ui'
    );

    // ② 句尾带标点（中英文句号/括号/引号/实体引号）
    expect(results.case2Text).toContain('参见（');
    expect(results.case2Text).toContain('）。以及"');
    expect(results.case2Text).toContain('"!'.trim());
    expect(results.case2bText).toContain('引号实体："');
    expect(results.case2bText).toContain('"。');
    await expect(page.locator('#e2e-bare-url-cases [data-case="2"] .nf-link-chip')).toHaveCount(2);
    await expect(page.locator('#e2e-bare-url-cases [data-case="2b"] .nf-link-chip')).toHaveAttribute(
      'data-link-url',
      'https://xiaohu.ai/article/chatgpt-intelligent-ui'
    );

    // ③ 已是 [label](url) 的不得双处理
    expect(results.case3Count).toBe(1);
    expect(results.case3NestedA).toBe(0);
    expect(results.case3Title).toBe('自定义标题');

    // ④ 代码围栏 / 行内代码内 URL 保持原样
    expect(results.case4ChipCount).toBe(0);
    expect(results.case4CodeText).toContain('https://xiaohu.ai/inline-code');
    expect(results.case4PreText).toContain('https://xiaohu.ai/fenced-code');

    // ⑤ 含 &amp; 查询串
    expect(results.case5Url).toBe('https://xiaohu.ai/search?q=ui&lang=zh');
    expect(results.case5Href).toBe('https://xiaohu.ai/search?q=ui&lang=zh');
    expect(results.case5Text).toContain('。');

    // ⑥ 行尾 URL
    expect(results.case6Url).toBe('https://xiaohu.ai/article/chatgpt-intelligent-ui');

    // 属性残留防护 + safe 档策略
    expect(results.attrChipCount).toBe(0);
    expect(results.safeBareChipCount).toBe(1);
    expect(results.safeInternalChipCount).toBe(0);

    // 水合链路确认：MutationObserver 自动水合并加载 favicon
    const case5Chip = page.locator('#e2e-bare-url-cases [data-case="5"] .nf-link-chip');
    await expect(case5Chip).toHaveAttribute('data-link-state', 'ok', { timeout: 10000 });
    await expect(case5Chip.locator('img.nf-link-fav-img')).toBeVisible({ timeout: 10000 });

    expect(pageErrors, 'bare-url-cases pageErrors').toEqual([]);
    expect(consoleErrors, 'bare-url-cases consoleErrors').toEqual([]);
    await ctx.close();
  });
});
