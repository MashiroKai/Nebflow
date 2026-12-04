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
//      **宿主卡片边缘**的左右距离 = --set-row-pad-x ±1px；
//   E2 同页一致：两块各元素的内距值互相相等（同一令牌，不出现第二档）；
//   E3 输入框与按钮不越出卡片边界（左 >= 卡左缘、右 <= 卡右缘）；
//   E4 标题行右端开关不与卡片右缘贴齐（净空 >= --set-row-pad-x）；
//   E5 说明文字（.set-row-hint）左右内距同档，不与卡片边缘重叠。
// 改前取证：EDGE_BASELINE=1 运行 —— 只量测 + 截图（before-*.png），跳过 E1/E2 断言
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
const STT_CONTENT = ['#stt-endpoint', '#stt-model', '#stt-apikey', '#btn-save-stt', '#btn-clear-stt'];
const TTL_CONTENT = ['#ttl-minutes', '#ttl-keep-recent', '#btn-save-ttl'];
const HINT_BLOCKS = { '#stt-endpoint': 'stt-advance-body', '#ttl-minutes': 'ttl-advance-body' };

test('settings blocks keep the shared row inset at their card edges (desktop + mobile)', async ({ browser }) => {
  const port = server.address().port;
  for (const width of [1280, 390]) {
    const page = await browser.newPage({ viewport: { width, height: 900 } });
    await page.addInitScript(() => { localStorage.setItem('nebflow_token','e2e'); localStorage.setItem('nebflow_locale','zh-CN'); });
    await page.route('**/api/**', route => route.fulfill({ json: {} }));
    await page.routeWebSocket(/\/ws/, ws => ws.onMessage(raw => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      if (m.type === 'getConfig') ws.send(JSON.stringify({ type:'serverConfig', config:'{}', configured:true, onboarding:'done' }));
      if (m.type === 'getToolResultTtl') ws.send(JSON.stringify({ type:'toolResultTtl', config:{ enabled:true, ttlMinutes:60, keepRecent:5 } }));
      if (m.type === 'getSessions' || m.type === 'listSessions') ws.send(JSON.stringify({ type:'sessionList', sessions:[{id:'s',name:'root',agentName:'Nebula'}], folders:[], activeId:'s' }));
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type:'historyPage', sessionId:m.sessionId, messages:[], hasMore:false, offset:0 }));
    }));
    await page.goto(`http://127.0.0.1:${port}/`);
    await page.waitForSelector('#settings-btn', { state: 'attached' });
    // 直接渲染设置面：沿用应用真 DOM/CSS，但不需要登录态与 WS 数据往返。
    await page.evaluate(async () => {
      document.body.classList.remove('mobile-layer');
      document.getElementById('settings-overlay')?.classList.add('on');
      const mod = await import('./js/sidebar.js');
      mod.renderSettings();
    });
    // 两块都展开（含「旧工具结果清理」展开态）。
    await page.evaluate(() => {
      for (const id of ['stt-advance-body','ttl-advance-body']) document.getElementById(id).hidden = false;
      for (const id of ['stt-advance-toggle','ttl-advance-toggle']) document.getElementById(id).setAttribute('aria-expanded','true');
    });
    const geometry = await page.evaluate(({ tokenName, sttSelectors, ttlSelectors }) => {
      const px = value => Number.parseFloat(value) || 0;
      const expected = px(getComputedStyle(document.documentElement).getPropertyValue(tokenName));
      const measure = el => {
        const r = el.getBoundingClientRect();
        const card = el.closest('.set-card')?.getBoundingClientRect();
        return {
          left: r.left, right: r.right, cardLeft: card?.left, cardRight: card?.right,
          leftInset: card ? r.left - card.left : null,
          rightInset: card ? card.right - r.right : null,
        };
      };
      const nodes = {};
      for (const selector of [...sttSelectors, ...ttlSelectors]) {
        const el = document.querySelector(selector);
        if (el) nodes[selector] = measure(el);
      }
      // 说明文字是整行块，边界贴卡是正常的 —— 判据是它的**内距**（文字起止点相对卡缘）。
      const hints = [...document.querySelectorAll('#stt-advance-body .set-row-hint, #ttl-advance-body .set-row-hint')]
        .map(el => {
          const cs = getComputedStyle(el);
          const card = el.closest('.set-card').getBoundingClientRect();
          const r = el.getBoundingClientRect();
          return {
            text: (el.textContent || '').trim().slice(0, 24),
            textLeftInset: (r.left - card.left) + px(cs.paddingLeft),
            textRightInset: (card.right - r.right) + px(cs.paddingRight),
          };
        });
      const toggles = ['toggle-stt-enabled', 'toggle-ttl-enabled'].map(id => {
        const el = document.getElementById(id);
        if (!el) return { id, missing: true };
        const r = el.getBoundingClientRect();
        const card = el.closest('.set-card').getBoundingClientRect();
        return { id, rightClearance: card.right - r.right };
      });
      return { expected, nodes, hints, toggles };
    }, { tokenName: EDGE_INSET_TOKEN, sttSelectors: STT_CONTENT, ttlSelectors: TTL_CONTENT });
    console.log(`GEOMETRY width=${width} ${JSON.stringify(geometry)}`);

    const token = geometry.expected;
    expect(token, 'row inset token resolves').toBeGreaterThan(0);

    // E3 不越界：每块内容元素都在自身卡片边界内（改前改后都必须成立）。
    for (const [selector, box] of Object.entries(geometry.nodes)) {
      expect(box.cardLeft, `${selector} hosted by a settings card`).not.toBeNull();
      expect(box.left, `${selector} left within card`).toBeGreaterThanOrEqual(box.cardLeft - TOLERANCE_PX);
      expect(box.right, `${selector} right within card`).toBeLessThanOrEqual(box.cardRight + TOLERANCE_PX);
    }

    if (!BASELINE) {
      // E1：内容元素相对**卡缘**的内距 = 令牌值。成组动作钮是并排网格：首钮判左、末钮判右
      // （网格本身的两端才是块的内容缘），通栏钮两侧都判。
      const sides = {
        '#stt-endpoint': ['left', 'right'], '#stt-model': ['left', 'right'], '#stt-apikey': ['left', 'right'],
        '#btn-save-stt': ['left'], '#btn-clear-stt': ['right'],
        '#ttl-minutes': ['left', 'right'], '#ttl-keep-recent': ['left', 'right'], '#btn-save-ttl': ['left', 'right'],
      };
      for (const [selector, edges] of Object.entries(sides)) {
        const box = geometry.nodes[selector];
        expect(box, `${selector} rendered`).toBeDefined();
        for (const edge of edges) {
          const value = edge === 'left' ? box.leftInset : box.rightInset;
          expect(Math.abs(value - token), `${selector} ${edge} inset follows ${EDGE_INSET_TOKEN}`).toBeLessThan(TOLERANCE_PX);
        }
      }
      // E2 同页一致：两块所有块级内容元素的左缘内距是同一个值（不出现第二档留白）。
      const blockInset = ['#stt-endpoint', '#ttl-minutes', '#btn-save-ttl'].map(s => geometry.nodes[s].leftInset);
      for (const value of blockInset) {
        expect(Math.abs(value - blockInset[0]), 'both blocks share one inset value').toBeLessThan(TOLERANCE_PX);
      }
      // 同一块内的字段左缘也必须同一条 x（标签 / 输入框 / hint 不各自错位）。
      expect(Math.abs(geometry.nodes['#stt-model'].leftInset - geometry.nodes['#stt-endpoint'].leftInset)).toBeLessThan(TOLERANCE_PX);
      expect(Math.abs(geometry.nodes['#stt-apikey'].leftInset - geometry.nodes['#stt-endpoint'].leftInset)).toBeLessThan(TOLERANCE_PX);
      expect(Math.abs(geometry.nodes['#ttl-keep-recent'].leftInset - geometry.nodes['#ttl-minutes'].leftInset)).toBeLessThan(TOLERANCE_PX);
      // E4 标题行右端开关不贴卡片右缘。
      for (const toggle of geometry.toggles) {
        expect(toggle.missing, `${toggle.id} rendered`).toBeFalsy();
        expect(toggle.rightClearance, `${toggle.id} clears the card right edge`).toBeGreaterThanOrEqual(token - TOLERANCE_PX);
      }
      // E5 说明文字的文字起止点离开卡缘（不与边缘重叠、右端不顶边）。
      expect(geometry.hints.length, 'hint rows rendered in both blocks').toBeGreaterThan(0);
      for (const hint of geometry.hints) {
        expect(hint.textLeftInset, `hint "${hint.text}" left clear of card edge`).toBeGreaterThanOrEqual(token - TOLERANCE_PX);
        expect(hint.textRightInset, `hint "${hint.text}" right clear of card edge`).toBeGreaterThanOrEqual(token - TOLERANCE_PX);
      }
    }

    // 两块同处一张通用卡：取整张设置页截图，保证长展开态在视口以外也完整入证。
    await page.screenshot({ path: `${SHOTS}/${SHOT_PREFIX}-${width}-settings.png`, fullPage: true });
    await page.close();
  }
});
