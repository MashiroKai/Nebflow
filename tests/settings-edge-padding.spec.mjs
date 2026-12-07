// settings-edge-padding.spec.mjs — 设置页「边缘留白」机检（作者令 2026-12-04 12:04
// 逐字：「设置里的这两项做的太丑了，完全没有考虑边缘留白的设计，和我们整理的设计风格
// 不符，同时加上测试和断言来优化这个问题，就是边缘留白」）。
//
// 规则源（唯一数值出生地）：src/main/resources/web/css/stand-tokens.css:711
//   `--set-row-pad-x: var(--ds-space-4)` = 16 —— 设置页行/动作网格的左右内距，
//   同文件 :704 `--set-panel-pad-x` 为面板安全区。本 spec 只消费该令牌，不写死像素。
//
// 断言面（桌面 1280 / 手机 390 各一遍）：
//   E1 两块内容元素（STT 三个输入框 / 两个动作钮、TTL 两个数字输入框 / 保存钮）相对
//      宿主内容容器边缘的左右距离 = --set-row-pad-x ±1px；
//   E2 同页一致：设置页各区块（含两块与同页其它 .set-row/.set-actions）内距同一档；
//   E3 输入框与按钮不越出宿主边界（左 >= 宿主左缘、右 <= 宿主右缘）；
//   E4 标题行右端开关不与卡片/容器右缘贴齐（净空 >= --set-row-pad-x）；
//   E5 说明文字（.set-row-hint）左右内距同档，不与边缘重叠。
// 改前取证：EDGE_BASELINE=1 运行 —— 量测 + 截图（before-*.png），跳过 E1/E2/E5 断言
// （改前 E1 必然红，这正是本批要修的问题）。
import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(HERE, '../src/main/resources/web');
const SHOTS = process.env.SHOT_DIR || 'D:/stand-tmp/stand-settings-edge-padding-20261204';
const MIME = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.svg':'image/svg+xml', '.woff2':'font/woff2', '.json':'application/json' };
const server = createServer((req, res) => {
  let path = decodeURIComponent(new URL(req.url, 'http://localhost').pathname);
  if (path === '/') path = '/index.html';
  const file = join(WEB, path);
  try { res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' }); res.end(readFileSync(file)); }
  catch { if (!res.headersSent) res.writeHead(404); res.end(); }
});
test.beforeAll(async () => { await new Promise(done => server.listen(0, '127.0.0.1', done)); });
test.afterAll(async () => { await new Promise(done => server.close(done)); });

/** stand-tokens.css:711 → 16px. 具名常量，值来自令牌而非字面量。 */
const EDGE_INSET_TOKEN = '--set-row-pad-x';
const TOLERANCE_PX = 1;
const BASELINE = process.env.EDGE_BASELINE === '1';
const SHOT_PREFIX = BASELINE ? 'before' : 'after';

async function openAppAndSettings(page, port, mobile) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/api/**', route => route.fulfill({ json: {} }));
  await page.routeWebSocket(/\/ws/, ws => {
    const cfg = () => ws.send(JSON.stringify({
      type: 'configData',
      config: JSON.stringify({ cacheGovernance: { pricingByModel: [], keepWarm: { mode: 'shadow' }, coldPreCompact: { enabled: false } } }),
      configured: true,
      onboarding: 'done',
    }));
    cfg();
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 's' }));
    ws.onMessage(raw => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      if (m.type === 'getConfig') cfg();
      if (m.type === 'getToolResultTtl') ws.send(JSON.stringify({ type: 'toolResultTtl', config: { enabled: true, ttlMinutes: 60, keepRecent: 5 } }));
      if (m.type === 'getSessions' || m.type === 'listSessions') ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 's' }));
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
  await page.goto(`http://127.0.0.1:${port}/`);
  await page.waitForFunction(() => {
    const gate = document.getElementById('nf-boot-gate');
    return !document.documentElement.classList.contains('nf-boot-gate')
      && (!gate || getComputedStyle(gate).display === 'none')
      && document.body.classList.contains('mobile-layer') === (innerWidth <= 768);
  }, { timeout: 20000 });
  if (mobile) {
    await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
    await page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="settings"]').click();
  } else {
    await page.locator('#settings-btn').click();
  }
  await expect(page.locator('#settings-content')).toBeVisible();
}

function assertBlockGeometry(geometry, sides, toggleId, modeLabel) {
  const token = geometry.expected;
  expect(token, `${modeLabel}: row inset token resolves`).toBeGreaterThan(0);

  for (const [selector, box] of Object.entries(geometry.nodes)) {
    expect(box.hostLeft, `${modeLabel} ${selector} has host`).not.toBeNull();
    expect(box.left, `${modeLabel} ${selector} left within host`).toBeGreaterThanOrEqual(box.hostLeft - TOLERANCE_PX);
    expect(box.right, `${modeLabel} ${selector} right within host`).toBeLessThanOrEqual(box.hostRight + TOLERANCE_PX);
  }

  if (!BASELINE) {
    for (const [selector, edges] of Object.entries(sides)) {
      const box = geometry.nodes[selector];
      expect(box, `${modeLabel} ${selector} rendered`).toBeDefined();
      for (const edge of edges) {
        const value = edge === 'left' ? box.leftInset : box.rightInset;
        expect(Math.abs(value - token), `${modeLabel} ${selector} ${edge} inset (${value}) follows ${EDGE_INSET_TOKEN} (${token})`).toBeLessThan(TOLERANCE_PX);
      }
    }
    const toggle = geometry.toggles.find(t => t.id === toggleId);
    expect(toggle && !toggle.missing, `${modeLabel} ${toggleId} rendered`).toBeTruthy();
    expect(toggle.rightClearance, `${modeLabel} ${toggleId} clears right edge`).toBeGreaterThanOrEqual(token - TOLERANCE_PX);

    expect(geometry.hints.length, `${modeLabel} hint rows rendered`).toBeGreaterThan(0);
    for (const hint of geometry.hints) {
      expect(hint.textLeftInset, `${modeLabel} hint "${hint.text}" left clear`).toBeGreaterThanOrEqual(token - TOLERANCE_PX);
      expect(hint.textRightInset, `${modeLabel} hint "${hint.text}" right clear`).toBeGreaterThanOrEqual(token - TOLERANCE_PX);
    }
  }
}

test('settings blocks keep the shared row inset at their card edges (desktop + mobile)', async ({ browser }) => {
  const port = server.address().port;

  // ── 1. Desktop (1280x900) ──────────────────────────────────────────────
  {
    const page = await browser.newPage({ viewport: { width: 1280, height: 900 } });
    await openAppAndSettings(page, port, false);

    // Wait for initial WS echo re-renders to settle before clicking collapse toggles.
    await expect(page.locator('#stt-advance-toggle')).toBeVisible();
    await page.locator('#stt-advance-toggle').click();
    await expect(page.locator('#stt-endpoint')).toBeVisible();

    await expect(page.locator('#ttl-advance-toggle')).toBeVisible();
    await page.locator('#ttl-advance-toggle').click();
    await expect(page.locator('#ttl-minutes')).toBeVisible();

    const geometry = await page.evaluate((tokenName) => {
      const px = v => Number.parseFloat(v) || 0;
      const expected = px(getComputedStyle(document.documentElement).getPropertyValue(tokenName));
      const measure = el => {
        const r = el.getBoundingClientRect();
        const card = el.closest('.set-card')?.getBoundingClientRect();
        return {
          left: r.left, right: r.right,
          hostLeft: card?.left ?? null, hostRight: card?.right ?? null,
          leftInset: card ? r.left - card.left : null,
          rightInset: card ? card.right - r.right : null,
        };
      };
      const selectors = [
        '#stt-endpoint', '#stt-model', '#stt-apikey', '#btn-save-stt', '#btn-clear-stt',
        '#ttl-minutes', '#ttl-keep-recent', '#btn-save-ttl',
      ];
      const nodes = {};
      for (const s of selectors) {
        const el = document.querySelector(s);
        if (el) nodes[s] = measure(el);
      }
      // Also check all visible .set-row and .set-actions across all .set-card blocks for page-wide consistency.
      const cardRows = [...document.querySelectorAll('#settings-content .set-card .set-row, #settings-content .set-card .set-actions')]
        .filter(el => el.getBoundingClientRect().width > 0 && !el.closest('.set-collapse-body[hidden]'))
        .map(el => {
          const cs = getComputedStyle(el);
          const card = el.closest('.set-card')?.getBoundingClientRect();
          const r = el.getBoundingClientRect();
          return {
            cls: el.className,
            padLeft: card ? (r.left - card.left) + px(cs.paddingLeft) : null,
            padRight: card ? (card.right - r.right) + px(cs.paddingRight) : null,
          };
        });
      const hints = [...document.querySelectorAll('#stt-advance-body .set-row-hint, #ttl-advance-body .set-row-hint')]
        .map(el => {
          const cs = getComputedStyle(el);
          const card = el.closest('.set-card')?.getBoundingClientRect();
          const r = el.getBoundingClientRect();
          return {
            text: (el.textContent || '').trim().slice(0, 24),
            textLeftInset: card ? (r.left - card.left) + px(cs.paddingLeft) : 0,
            textRightInset: card ? (card.right - r.right) + px(cs.paddingRight) : 0,
          };
        });
      const toggles = ['toggle-stt-enabled', 'toggle-ttl-enabled'].map(id => {
        const el = document.getElementById(id);
        const card = el?.closest('.set-card')?.getBoundingClientRect();
        if (!el || !card) return { id, missing: true };
        return { id, rightClearance: card.right - el.getBoundingClientRect().right };
      });
      return { expected, nodes, cardRows, hints, toggles };
    }, EDGE_INSET_TOKEN);

    console.log(`GEOMETRY width=1280 ${JSON.stringify(geometry)}`);

    assertBlockGeometry(geometry, {
      '#stt-endpoint': ['left', 'right'], '#stt-model': ['left', 'right'], '#stt-apikey': ['left', 'right'],
      '#btn-save-stt': ['left'], '#btn-clear-stt': ['right'],
    }, 'toggle-stt-enabled', 'desktop-stt');

    assertBlockGeometry(geometry, {
      '#ttl-minutes': ['left', 'right'], '#ttl-keep-recent': ['left', 'right'], '#btn-save-ttl': ['left', 'right'],
    }, 'toggle-ttl-enabled', 'desktop-ttl');

    if (!BASELINE) {
      // E2: Cross-section consistency across all settings cards on the page.
      for (const row of geometry.cardRows) {
        if (row.padLeft == null) continue;
        // Nested .set-actions inside .stt-config-fields has padding-inline: 0 on itself because its parent supplies --set-row-pad-x.
        expect(Math.abs(row.padLeft - geometry.expected), `desktop row (${row.cls}) left pad`).toBeLessThan(TOLERANCE_PX);
        expect(Math.abs(row.padRight - geometry.expected), `desktop row (${row.cls}) right pad`).toBeLessThan(TOLERANCE_PX);
      }
    }

    // Desktop screenshots: scroll each block into view and clip its card section cleanly.
    await page.locator('#stt-advance-toggle').scrollIntoViewIfNeeded();
    const sttClip = await page.evaluate(() => {
      const top = document.getElementById('stt-advance-toggle').getBoundingClientRect();
      const bot = document.getElementById('stt-advance-body').getBoundingClientRect();
      const card = document.getElementById('stt-advance-toggle').closest('.set-card').getBoundingClientRect();
      return { x: Math.max(0, card.left), y: Math.max(0, top.top), width: card.width, height: Math.min(900 - Math.max(0, top.top), bot.bottom - top.top + 8) };
    });
    await page.screenshot({ path: `${SHOTS}/${SHOT_PREFIX}-1280-stt.png`, clip: sttClip });

    await page.locator('#ttl-advance-toggle').scrollIntoViewIfNeeded();
    await page.locator('#btn-save-ttl').scrollIntoViewIfNeeded();
    const ttlClip = await page.evaluate(() => {
      const top = document.getElementById('ttl-advance-toggle').getBoundingClientRect();
      const bot = document.getElementById('ttl-advance-body').getBoundingClientRect();
      const card = document.getElementById('ttl-advance-toggle').closest('.set-card').getBoundingClientRect();
      const y = Math.max(0, top.top);
      return { x: Math.max(0, card.left), y, width: card.width, height: Math.min(900 - y, bot.bottom - y + 8) };
    });
    await page.screenshot({ path: `${SHOTS}/${SHOT_PREFIX}-1280-ttl-expanded.png`, clip: ttlClip });
    await page.close();
  }

  // ── 2. Mobile (390x844) ────────────────────────────────────────────────
  {
    const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
    await openAppAndSettings(page, port, true);

    const measureMobileSub = async (bodyId, selectors, toggleId) => page.evaluate(({ tokenName, bodyId, selectors, toggleId }) => {
      const px = v => Number.parseFloat(v) || 0;
      const expected = px(getComputedStyle(document.documentElement).getPropertyValue(tokenName));
      const host = document.getElementById(bodyId);
      const hRect = host.getBoundingClientRect();
      const hCs = getComputedStyle(host);
      // Mobile subpage .set-collapse-body provides outer padding-inline: var(--ds-space-4);
      // its content box is the shared reference edge for .set-row / .set-actions / .*-config-fields.
      const hostLeft = hRect.left + px(hCs.paddingLeft);
      const hostRight = hRect.right - px(hCs.paddingRight);
      const nodes = {};
      for (const s of selectors) {
        const el = document.querySelector(s);
        if (!el) continue;
        const r = el.getBoundingClientRect();
        nodes[s] = {
          left: r.left, right: r.right,
          hostLeft, hostRight,
          leftInset: r.left - hostLeft,
          rightInset: hostRight - r.right,
        };
      }
      const hints = [...host.querySelectorAll('.set-row-hint')].map(el => {
        const cs = getComputedStyle(el);
        const r = el.getBoundingClientRect();
        return {
          text: (el.textContent || '').trim().slice(0, 24),
          textLeftInset: (r.left - hostLeft) + px(cs.paddingLeft),
          textRightInset: (hostRight - r.right) + px(cs.paddingRight),
        };
      });
      const sw = document.getElementById(toggleId);
      const toggles = sw
        ? [{ id: toggleId, rightClearance: hostRight - sw.getBoundingClientRect().right }]
        : [{ id: toggleId, missing: true }];
      return { expected, nodes, hints, toggles };
    }, { tokenName: EDGE_INSET_TOKEN, bodyId, selectors, toggleId });

    // Mobile STT subpage
    await page.locator('#stt-advance-toggle').click();
    await expect(page.locator('#stt-endpoint')).toBeVisible();
    const sttGeo = await measureMobileSub(
      'stt-advance-body',
      ['#stt-endpoint', '#stt-model', '#stt-apikey', '#btn-save-stt', '#btn-clear-stt'],
      'toggle-stt-enabled',
    );
    console.log(`GEOMETRY width=390-stt ${JSON.stringify(sttGeo)}`);
    assertBlockGeometry(sttGeo, {
      '#stt-endpoint': ['left', 'right'], '#stt-model': ['left', 'right'], '#stt-apikey': ['left', 'right'],
      '#btn-save-stt': ['left'], '#btn-clear-stt': ['right'],
    }, 'toggle-stt-enabled', 'mobile-stt');
    await page.screenshot({ path: `${SHOTS}/${SHOT_PREFIX}-390-stt.png` });

    // Back to settings list, then open TTL subpage
    await page.locator('.mobile-page[data-page="settings-stt"]').getByRole('button', { name: '返回' }).click();
    await expect(page.locator('#ttl-advance-toggle')).toBeVisible();
    await page.locator('#ttl-advance-toggle').click();
    await expect(page.locator('#ttl-minutes')).toBeVisible();
    const ttlGeo = await measureMobileSub(
      'ttl-advance-body',
      ['#ttl-minutes', '#ttl-keep-recent', '#btn-save-ttl'],
      'toggle-ttl-enabled',
    );
    console.log(`GEOMETRY width=390-ttl ${JSON.stringify(ttlGeo)}`);
    assertBlockGeometry(ttlGeo, {
      '#ttl-minutes': ['left', 'right'], '#ttl-keep-recent': ['left', 'right'], '#btn-save-ttl': ['left', 'right'],
    }, 'toggle-ttl-enabled', 'mobile-ttl');
    await page.screenshot({ path: `${SHOTS}/${SHOT_PREFIX}-390-ttl-expanded.png` });
    await page.close();
  }
});

test('provider cards and modal follow edge padding spec (desktop + mobile)', async ({ browser }) => {
  const port = server.address().port;
  const PROVIDER_CFG = {
    llm: {
      providers: {
        anthropic: {
          baseUrl: 'https://api.anthropic.example/v1/',
          apiKey: '***',
          protocol: 'anthropic',
          models: [{ id: 'claude-3-7-sonnet', contextWindow: 200000 }],
        },
      },
    },
  };
  const PROVIDER_TYPES = {
    domains: [{ id: 'llm', enabledSwitch: false }, { id: 'imagegen', enabledSwitch: true }],
    adapters: { llm: ['anthropic', 'openai'], imagegen: ['cogview', 'openai-images'] },
  };
  const IMAGEGEN_CFG = {
    compiledIn: true, enabled: true, defaultProvider: 'zhipu',
    providers: { zhipu: { type: 'cogview', model: 'cogview-4', keyConfigured: true } },
  };

  async function openWithProviders(page, mobile) {
    await page.addInitScript(() => {
      localStorage.setItem('nebflow_token', 'e2e');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('stand_sw', '0');
    });
    await page.route('**/api/**', (route) => {
      const p = new URL(route.request().url()).pathname;
      if (p === '/api/config/provider-types') return route.fulfill({ json: PROVIDER_TYPES });
      if (p === '/api/config/imagegen') return route.fulfill({ json: IMAGEGEN_CFG });
      if (p === '/api/config/provider-keys') return route.fulfill({ json: { providers: {} } });
      if (p === '/api/secrets') return route.fulfill({ json: { secrets: [] } });
      if (p === '/api/sessions') return route.fulfill({ json: { sessions: [{ id: 's', name: 'root', agentName: 'Nebula' }], activeId: 's' } });
      return route.fulfill({ json: {} });
    });
    await page.routeWebSocket(/\/ws/, (ws) => {
      const cfg = () => ws.send(JSON.stringify({
        type: 'configData',
        config: JSON.stringify(PROVIDER_CFG),
        configured: true,
        onboarding: 'done',
      }));
      cfg();
      ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 's' }));
      ws.onMessage((raw) => {
        let m; try { m = JSON.parse(raw); } catch { return; }
        if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
        if (m.type === 'getConfig') cfg();
        if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      });
    });
    await page.goto(`http://127.0.0.1:${port}/`);
    await page.waitForFunction(() => {
      const gate = document.getElementById('nf-boot-gate');
      return !document.documentElement.classList.contains('nf-boot-gate')
        && (!gate || getComputedStyle(gate).display === 'none')
        && document.body.classList.contains('mobile-layer') === (innerWidth <= 768);
    }, { timeout: 20000 });
    if (mobile) {
      await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
      await page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="settings"]').click();
    } else {
      await page.locator('#settings-btn').click();
    }
    await expect(page.locator('#settings-content')).toBeVisible();
  }

  for (const [label, vp, mobile] of [
    ['desktop-1280', { width: 1280, height: 900 }, false],
    ['mobile-390', { width: 390, height: 844 }, true],
  ]) {
    const page = await browser.newPage({ viewport: vp });
    await openWithProviders(page, mobile);
    const disc = page.locator('[data-settings-disclosure="providers"]');
    await disc.scrollIntoViewIfNeeded();
    await disc.click();
    await expect(page.locator('.cfg-card').first()).toBeVisible();

    const cardMetrics = await page.evaluate(() => {
      const px = (v) => Number.parseFloat(v) || 0;
      const rootCs = getComputedStyle(document.documentElement);
      const minCardX = px(rootCs.getPropertyValue('--ds-space-3')); // 12
      const minCardY = px(rootCs.getPropertyValue('--ds-space-1h')); // 6
      const minModalX = px(rootCs.getPropertyValue('--ds-space-4')); // 16
      const card = document.querySelector('.cfg-card');
      const cardRect = card.getBoundingClientRect();
      const rows = ['.cfg-card-header', '.cfg-card-meta', '.cfg-model-row'].map((sel) => {
        const el = card.querySelector(sel);
        const cs = getComputedStyle(el);
        const r = el.getBoundingClientRect();
        return {
          sel,
          padL: px(cs.paddingLeft),
          padR: px(cs.paddingRight),
          padT: px(cs.paddingTop),
          padB: px(cs.paddingBottom),
          leftInCard: r.left - cardRect.left,
          rightInCard: cardRect.right - r.right,
        };
      });
      const meta = card.querySelector('.cfg-card-meta');
      const badge = meta.querySelector('.cfg-card-badge');
      const bRect = badge.getBoundingClientRect();
      return {
        minCardX,
        minCardY,
        minModalX,
        rows,
        badgeLeftInCard: bRect.left - cardRect.left,
        badgeTopInMeta: bRect.top - meta.getBoundingClientRect().top,
      };
    });

    for (const r of cardMetrics.rows) {
      expect(r.padL, `${label} ${r.sel} padL`).toBeGreaterThanOrEqual(cardMetrics.minCardX - TOLERANCE_PX);
      expect(r.padR, `${label} ${r.sel} padR`).toBeGreaterThanOrEqual(cardMetrics.minCardX - TOLERANCE_PX);
      expect(r.padT, `${label} ${r.sel} padT`).toBeGreaterThanOrEqual(cardMetrics.minCardY - TOLERANCE_PX);
      expect(r.padB, `${label} ${r.sel} padB`).toBeGreaterThanOrEqual(cardMetrics.minCardY - TOLERANCE_PX);
    }
    expect(cardMetrics.badgeLeftInCard, `${label} .cfg-card-badge clears card border`).toBeGreaterThanOrEqual(cardMetrics.minCardX);
    expect(cardMetrics.badgeTopInMeta, `${label} .cfg-card-badge clears divider`).toBeGreaterThanOrEqual(cardMetrics.minCardY - TOLERANCE_PX);

    // Imagegen tab toggle row check
    await page.locator('.nf-ptab[data-provider-type="imagegen"]').click();
    const toggleRow = page.locator('#provider-type-extra .nf-provider-toggle-row');
    await expect(toggleRow).toBeVisible();
    const igDisplay = await toggleRow.evaluate((el) => getComputedStyle(el).display);
    expect(igDisplay, `${label} imagegen toggle row uses flex`).toBe('flex');

    // Modal edge padding check
    await page.locator('.nf-ptab[data-provider-type="llm"]').click();
    await page.locator('#btn-add-provider').click();
    const modal = page.locator('.cfg-modal:visible').first();
    await expect(modal).toBeVisible();
    const modalMetrics = await modal.evaluate((el) => {
      const px = (v) => Number.parseFloat(v) || 0;
      return ['.cfg-modal-title', '.cfg-modal-body', '.cfg-modal-actions'].map((sel) => {
        const node = el.querySelector(sel);
        const cs = node ? getComputedStyle(node) : null;
        return { sel, padL: cs ? px(cs.paddingLeft) : 0, padR: cs ? px(cs.paddingRight) : 0 };
      });
    });
    for (const m of modalMetrics) {
      expect(m.padL, `${label} ${m.sel} padL`).toBeGreaterThanOrEqual(cardMetrics.minModalX - TOLERANCE_PX);
      expect(m.padR, `${label} ${m.sel} padR`).toBeGreaterThanOrEqual(cardMetrics.minModalX - TOLERANCE_PX);
    }
    await page.close();
  }
});
