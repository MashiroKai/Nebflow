// bu-canvas-buttons-style.spec.mjs — BU 查看器底部圆钮「计算样式比对」门禁。
// 基准 = 同画布 HTML 查看器底栏圆钮（.canvas-ref-select / .canvas-find-toggle），
// 对 BU 围观（.takeover-zoom, .nf-watch-bridge）与接管（.takeover-zoom, .takeover-select,
// .takeover-more, .takeover-finish）在桌面(1280×800)/手机(390×844) × 深浅色四组合逐一比对：
//   - 直径 width / height（容差 ±0.5px）
//   - backgroundColor（与基准逐字符串相等）
//   - borderTopWidth（1px ±0.2px）、borderTopStyle（solid）、borderTopColor（与基准相等）
//   - borderTopLeftRadius、boxShadow、color（与基准相等）
//   - 图标 svg 尺寸（±0.5px）
import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const ROOT_SID = 'bucbs-root-session';
const FRAME_B64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';

async function bootApp(page, { width, height, mobile, theme }) {
  await page.setViewportSize({ width, height });
  await page.addInitScript(({ th }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('theme', th);
    localStorage.setItem('stand_sw', '0');
  }, { th: theme });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'nf' });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'start') {
        ws.send(JSON.stringify({ type: 'status', ready: true }));
        ws.send(JSON.stringify({ type: 'frame', frame: { data: FRAME_B64, metadata: { deviceWidth: 960, deviceHeight: 720 } } }));
      }
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.evaluate((th) => {
    document.documentElement.dataset.theme = th;
    document.documentElement.classList.toggle('dark', th === 'dark');
  }, theme);
  await page.waitForTimeout(300);
}

const COMBOS = [
  { name: 'desktop1280_dark', width: 1280, height: 800, mobile: false, theme: 'dark' },
  { name: 'desktop1280_light', width: 1280, height: 800, mobile: false, theme: 'light' },
  { name: 'mobile390_dark', width: 390, height: 844, mobile: true, theme: 'dark' },
  { name: 'mobile390_light', width: 390, height: 844, mobile: true, theme: 'light' },
];

for (const c of COMBOS) {
  test(`BU 底部圆钮计算样式与同画布 HTML 基准一致 (${c.name})`, async ({ page }) => {
    await bootApp(page, c);

    // 1. 打开 HTML 查看器取基准圆钮样式（.canvas-ref-select）
    await page.evaluate(async () => {
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'file:/tmp/ref-compare.html',
        absPath: '/tmp/ref-compare.html',
        name: 'ref-compare.html',
        title: 'ref-compare.html',
        itemType: 'html',
        content: '<!doctype html><html><body>hi</body></html>',
        pinned: true,
      });
      if (document.body.classList.contains('mobile-layer')) {
        const { dockTo } = await import('/js/mobile/navController.js');
        dockTo('canvas');
      }
    });
    await page.waitForSelector('.canvas-tab-pane[data-type="html"] .canvas-ref-select', { state: 'visible', timeout: 10000 });

    const pickStyle = async (selector) => page.evaluate((sel) => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const cs = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      const svg = el.querySelector('svg');
      const sr = svg ? svg.getBoundingClientRect() : null;
      return {
        visible: r.width > 0 && r.height > 0 && cs.display !== 'none' && cs.visibility === 'visible',
        w: Math.round(r.width * 100) / 100,
        h: Math.round(r.height * 100) / 100,
        bg: cs.backgroundColor,
        borderW: parseFloat(cs.borderTopWidth),
        borderStyle: cs.borderTopStyle,
        borderColor: cs.borderTopColor,
        radius: cs.borderTopLeftRadius,
        shadow: cs.boxShadow,
        color: cs.color,
        svgW: sr ? Math.round(sr.width * 100) / 100 : null,
        svgH: sr ? Math.round(sr.height * 100) / 100 : null,
      };
    }, selector);

    const baseline = await pickStyle('.canvas-tab-pane[data-type="html"] .canvas-ref-select');
    expect(baseline).not.toBeNull();
    expect(baseline.visible).toBe(true);
    expect(Math.abs(baseline.borderW - 1)).toBeLessThanOrEqual(0.2);

    const assertMatchesBaseline = (actual, label) => {
      expect(actual, `${label} missing`).not.toBeNull();
      expect(actual.visible, `${label} visible`).toBe(true);
      expect(Math.abs(actual.w - baseline.w), `${label} width`).toBeLessThanOrEqual(0.5);
      expect(Math.abs(actual.h - baseline.h), `${label} height`).toBeLessThanOrEqual(0.5);
      expect(actual.bg, `${label} backgroundColor`).toBe(baseline.bg);
      expect(Math.abs(actual.borderW - baseline.borderW), `${label} borderWidth`).toBeLessThanOrEqual(0.2);
      expect(actual.borderStyle, `${label} borderStyle`).toBe(baseline.borderStyle);
      expect(actual.borderColor, `${label} borderColor`).toBe(baseline.borderColor);
      expect(actual.radius, `${label} borderRadius`).toBe(baseline.radius);
      expect(actual.shadow, `${label} boxShadow`).toBe(baseline.shadow);
      expect(actual.color, `${label} color`).toBe(baseline.color);
      if (baseline.svgW && actual.svgW) {
        expect(Math.abs(actual.svgW - baseline.svgW), `${label} svgW`).toBeLessThanOrEqual(0.5);
        expect(Math.abs(actual.svgH - baseline.svgH), `${label} svgH`).toBeLessThanOrEqual(0.5);
      }
    };

    // 2. 打开 BU 围观查看器（含 pendingRequest 以显示 .nf-watch-bridge）
    await page.evaluate(async () => {
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'browser-watch:agent-style',
        itemType: 'browser-watch',
        ticket: 'wtk-style-1',
        agentSessionId: 'agent-style',
        agentName: 'AgentS',
      });
      const s = (await import('/js/state.js')).default;
      s.ws.onmessage({ data: JSON.stringify({
        type: 'activeAgents',
        agents: [{ sessionId: 'agent-style', agentId: 'agent-style', agentName: 'AgentS', browserWatch: { available: true, session: true, takingOver: false, pendingRequest: 'req-style-1' } }],
      }) });
    });
    await page.waitForSelector('.canvas-tab-pane[data-type="browser-watch"] .nf-watch-bridge', { state: 'visible', timeout: 10000 });

    const watchZoom = await pickStyle('.canvas-tab-pane[data-type="browser-watch"] .takeover-zoom');
    const watchBridge = await pickStyle('.canvas-tab-pane[data-type="browser-watch"] .nf-watch-bridge');
    assertMatchesBaseline(watchZoom, `${c.name} watch .takeover-zoom`);
    assertMatchesBaseline(watchBridge, `${c.name} watch .nf-watch-bridge`);

    // 3. 打开 BU 人工接管查看器
    await page.evaluate(async () => {
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'browser-takeover:req-style-1',
        itemType: 'browser-takeover',
        correlationId: 'req-style-1',
        ticket: 'ttk-style-1',
      });
    });
    await page.waitForSelector('.canvas-tab-pane[data-type="browser-takeover"] .takeover-finish', { state: 'visible', timeout: 10000 });

    for (const sel of ['.takeover-zoom', '.takeover-select', '.takeover-pan', '.takeover-keyboard', '.takeover-finish']) {
      const st = await pickStyle(`.canvas-tab-pane[data-type="browser-takeover"] ${sel}`);
      assertMatchesBaseline(st, `${c.name} takeover ${sel}`);
    }
    await expect(page.locator('.canvas-tab-pane[data-type="browser-takeover"] .takeover-more')).toHaveCount(0);
    await expect(page.locator('.canvas-tab-pane[data-type="browser-takeover"] .takeover-menu')).toHaveCount(0);

    // 4. 几何零重叠：5 枚底部圆钮互不重叠，且与 .mf-dots / #mobile-dock / .nebflow-toast 零重叠
    await page.evaluate(async () => {
      const { showToast } = await import('/js/modal.js');
      showToast('通知让位检测');
    });
    await page.waitForTimeout(150);
    const geomErrors = await page.evaluate(() => {
      const errs = [];
      const pane = document.querySelector('.canvas-tab-pane[data-type="browser-takeover"]');
      const sels = ['.takeover-zoom', '.takeover-select', '.takeover-pan', '.takeover-keyboard', '.takeover-finish'];
      const rects = sels.map(s => ({ s, r: pane.querySelector(s).getBoundingClientRect() }));
      const inter = (a, b) => Math.max(0, Math.min(a.right, b.right) - Math.max(a.left, b.left))
        * Math.max(0, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top));
      for (let i = 0; i < rects.length; i++) {
        for (let j = i + 1; j < rects.length; j++) {
          if (inter(rects[i].r, rects[j].r) > 0.5) errs.push(`button overlap: ${rects[i].s} & ${rects[j].s}`);
        }
      }
      for (const extraSel of ['#mobile-dock', '.mf-dots', '.nebflow-toast.show']) {
        const el = document.querySelector(extraSel);
        if (!el) continue;
        const cs = getComputedStyle(el);
        if (cs.display === 'none' || cs.visibility === 'hidden') continue;
        const er = el.getBoundingClientRect();
        if (er.width < 1 || er.height < 1) continue;
        for (const b of rects) {
          if (inter(b.r, er) > 0.5) errs.push(`${b.s} overlaps ${extraSel}`);
        }
      }
      return errs;
    });
    expect(geomErrors).toEqual([]);
  });
}
