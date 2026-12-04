// sidebar-plugins.spec.mjs — 插件页 shell 级 spec（隔离静态服务器 + 页内
// mock，真实 UI 代码全量执行）。2026-09-04 件 A 部分原样保留（Team/Flow
// 入口封存）；件 B 部分**2026-09-14 按「插件面板收敛」批（作者三裁之批一）再重写**
// （上一版 = 2026-09-13「无审批」批）：
//   B1 统一插件卡片：每插件一卡 = 名称/版本/作者 + 描述摘要 + 内容构成
//      标注（N 个技能·可展开 / MCP server+transport / 内建工具 +N）+
//      **状态药丸（绑 blocked / contentChanged，🔴 不绑 trusted；2026-09-15
//      作者令：默认态**不出文字**——「已启用」小字删除，药丸本体/状态样式保留）** +
//      **派发开关（2026-09-14 改口径：卡片**右上**、与状态药丸**同排**）
//      = 卡片唯一控件**；🔴 **2026-09-15 作者令：开关旁的可见 label 小字
//      「任务分发器可见性」/ Dispatcher visibility 整体删除**（toggle 本体自明），
//      该 key 只作 aria-label 保留（可访问性面）。
//      拒载插件出信息卡（无任何控件）。智能体区块 = 摘要行。独立 skills/MCP
//      板块、订阅 chips、平铺 config row 不复存在；插件页不再请求 /api/skills
//      与 /api/mcp（独立 MCP 管理入口在设置页）。
//      🔴 **退场件零残留（页面级计数断言）**：内容审批开关 `[data-plugin-switch]`
//      （2026-09-13 退场）+ 「更多」菜单三钩子 `[data-plugin-more]` /
//      `[data-plugin-menu]` / `[data-plugin-block]`（2026-09-14 退场）。
//   B2 旧入口不存在：#agents-btn 标题「插件」/Plugins、图标 puzzle；摘要行
//      深链打开 agent:<name> 详情页（openAgentDetail 复用不变）。
//   B3 封禁 UI 退场契约（2026-09-14 重写；原「更多 → 封禁 ⇒ POST /revoke」
//      断言随该 UI 退场而作废）：面板上**不存在**任何触发 `POST /api/plugins/*/revoke`
//      或 `/unblock` 的入口（wire 断言：整轮交互只出现 enable/disable 两种 POST）；
//      封禁态由**引擎侧**（API / CLI，本 spec 以夹具态翻转模拟）产生 ⇒ 面板必须把
//      该状态**收敛出来**（药丸「已封禁」+ 派发开关锁死 + 可行动提示指向 API / CLI），
//      且**不得**因此长回任何封禁入口。渲染以 GET /api/plugins 重同步（registry 为
//      单一事实源）。订阅 PUT /api/agents {skills} 调用清零；**UI 主线不再调用
//      /approve**（wire 断言）。
//
// Self-contained: static server on 127.0.0.1:8179 (8100+ per task discipline,
// never the host 8080); WS/API mocked in-page; server closed at end.

import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(HERE, '..', 'src', 'main', 'resources', 'web');
const PORT = 8179; // fixed, 8100+ — never the host 8080/8091/8092
const MIME = { '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html', '.svg': 'image/svg+xml' };

/** Static server rooted at the web dir (path-traversal safe). */
function startServer() {
  return new Promise((resolveDone) => {
    const server = createServer(async (req, res) => {
      try {
        let p = decodeURIComponent(new URL(req.url, 'http://x').pathname);
        if (p === '/') p = '/index.html';
        const file = resolve(join(WEB, p));
        if (!file.startsWith(WEB)) { res.writeHead(403); res.end(); return; }
        const data = await readFile(file);
        res.writeHead(200, { 'content-type': MIME[extname(file)] || 'application/octet-stream' });
        res.end(data);
      } catch {
        res.writeHead(404); res.end('not found');
      }
    });
    server.listen(PORT, '127.0.0.1', () => resolveDone(server));
  });
}

let server;
const base = `http://127.0.0.1:${PORT}`;

// ── Mock backend data (shapes mirror RestApiRoutes.scala responses) ──
// GET /api/plugins → approvalManifest[] (PluginRegistry.scala:88-113) + rejected[].
const MOCK_AGENTS = {
  agents: [
    { name: 'Nebula', displayName: 'Nebula', description: 'orchestrator', category: 'standalone', layer: 'global' },
    { name: 'Coder', displayName: 'Coder', description: 'coder agent', category: 'standalone', layer: 'global' },
  ],
};
const MOCK_MODEL = { preferred: 'gpt/test-model', current: 'gpt/test-model', preset: 'preset-one' };

/** Manifest fixture with the mutable C6 status (drives B1/B3).
 *  🔴 `trust` 是**契约保留但已不决定装载**的 legacy 块：本 spec 刻意把它写成
 *  untrusted（旧语义下的「未审批」），用来证明**药丸不读 trust**——
 *  一处改错（药丸重新绑回 trust）B1 立刻红。 */
const pluginState = { blocked: false, contentChanged: false, dispatchEnabled: true };
function fixtureManifest(st) {
  return {
    name: 'e2e-hello',
    version: '1.0.0',
    description: 'E2E fixture plugin for the plugins page',
    author: 'spec',
    digest: 'deadbeefcafe'.repeat(6),
    fileCount: 3,
    // C6（2026-09-13 无审批批）：trusted / blocked（新）/ contentChanged（新）
    trusted: true,
    blocked: st.blocked,
    contentChanged: st.contentChanged,
    // 令 1 派发面：面板唯一控件所写的字段（mock 侧可变 ⇒ 开关收敛可被断言）
    dispatch: { authorEnabled: st.dispatchEnabled, transitionActive: false },
    trust: {
      status: 'untrusted',
      reason: 'legacy gate record — retained in the payload, no longer decides loading',
    },
    skills: [
      { id: 'e2e-hello/hello', description: 'Say hello', preview: '---\nname: hello\n---\nHello body line' },
      { id: 'e2e-hello/wave', description: 'Wave goodbye', preview: '' },
    ],
    mcpServers: [
      { server: 'fs-server', transport: 'stdio', command: 'npx', args: ['-y', 'fs-mcp'], url: null, envKeys: ['FS_ROOT'] },
    ],
    toolsExtension: ['read_file', 'write_file'],
    warnings: [],
  };
}
const MOCK_REJECTED = [{ name: 'broken-plugin', reason: 'missing plugin.json manifest' }];
/** /approve 调用记录——UI 主线不得再调用它（审批语义退场，C5）。 */
const approveCalls = [];

test.beforeAll(async () => { server = await startServer(); });
test.afterAll(async () => { server.close(); });

test.beforeEach(async ({ page }) => {
  pluginState.blocked = false;
  pluginState.contentChanged = false;
  pluginState.dispatchEnabled = true;
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
  });
  // API mocks. Playwright route matching is LIFO — the catch-all must be
  // registered FIRST so the specific patterns registered after it win.
  await page.route('**/api/**', r => r.fulfill({ json: {} }));
  // 🔴 UI 主线**不再**调用 /approve（审批语义退场）——本路由只用来记录
  // 「有没有人误调它」（B3 的 wire 断言）。
  approveCalls.length = 0;
  await page.route('**/api/plugins/e2e-hello/approve', r => {
    approveCalls.push(r.request().method());
    r.fulfill({ json: { ok: true, message: 'legacy approve (UI must not call this)' } });
  });
  // revoke = 封禁（保留路径名 + 语义翻转，C5）
  await page.route('**/api/plugins/e2e-hello/revoke', r => {
    if (r.request().method() === 'POST') { pluginState.blocked = true; r.fulfill({ json: { ok: true, message: 'blocked' } }); }
    else r.fulfill({ json: {} });
  });
  // unblock = 解封（C5 新增）
  await page.route('**/api/plugins/e2e-hello/unblock', r => {
    if (r.request().method() === 'POST') { pluginState.blocked = false; r.fulfill({ json: { ok: true, message: 'unblocked' } }); }
    else r.fulfill({ json: {} });
  });
  // 派发开关（面板唯一控件）：enable/disable 只写 dispatch.authorEnabled（令 1 派发面）
  await page.route('**/api/plugins/e2e-hello/disable', r => {
    if (r.request().method() === 'POST') { pluginState.dispatchEnabled = false; r.fulfill({ json: { ok: true, message: 'disabled' } }); }
    else r.fulfill({ json: {} });
  });
  await page.route('**/api/plugins/e2e-hello/enable', r => {
    if (r.request().method() === 'POST') { pluginState.dispatchEnabled = true; r.fulfill({ json: { ok: true, message: 'enabled' } }); }
    else r.fulfill({ json: {} });
  });
  await page.route('**/api/plugins', r => r.fulfill({ json: { plugins: [fixtureManifest(pluginState)], rejected: MOCK_REJECTED } }));
  await page.route('**/api/agents/*/model', r => r.fulfill({ json: MOCK_MODEL }));
  await page.route('**/api/agents', r => r.fulfill({ json: MOCK_AGENTS }));
  await page.routeWebSocket(/\/ws/, ws => {
    ws.onMessage(raw => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [], activeId: null, folders: [] }));
    ws.send(JSON.stringify({ type: 'serverConfig', mcpServers: [{ id: 'fs-server', enabled: true }], streamTimeoutMs: 60000, version: 'test', thinking: {}, workSchedule: {}, tools: [] }));
  });
});

/** Load the real shell with the given locale.
 *  The locale loop drives TWO navigations over the SAME context — localStorage
 *  must be cleared per navigation, or tabs persisted by the first iteration
 *  (e.g. the agent:Coder deep-link detail tab) restore as the active tab in
 *  the second and hide the plugins pane. */
async function loadShell(page, locale) {
  await page.addInitScript((l) => {
    localStorage.clear();
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', l);
    localStorage.setItem('neblink_locale', l);
  }, locale);
  await page.goto(base + '/index.html');
  await page.waitForSelector('#activity-bar', { timeout: 15000 });
}

// ══ 件 A — Team/Flow 旧入口退役（2026-09-05 旧 UI 退役批改写：
// 原断言「封存但留在 DOM」已失效——作者裁定「直接删除，不是封存」，
// 入口/popover/按钮整体摘除；详细断言见 tests/legacy-ui-retire.spec.mjs，
// 此处保留零残留哨兵防止回归。）════════════════

test('A1: legacy Team/Flow entry retired from the shell (zh-CN + en)', async ({ page }) => {
  for (const locale of ['zh-CN', 'en']) {
    await loadShell(page, locale);
    const dump = await page.evaluate(() => ({
      btn: !!document.getElementById('legacy-btn'),
      pop: !!document.getElementById('legacy-pop'),
      teams: !!document.getElementById('teams-btn'),
      flows: !!document.getElementById('flows-btn'),
      flowsIndicator: !!document.getElementById('flows-indicator'),
      flowsDropdown: !!document.getElementById('flows-dropdown'),
      // Siblings that share the slot must remain untouched.
      projects: !!document.getElementById('projects-btn'),
      agents: !!document.getElementById('agents-btn'),
      settings: !!document.getElementById('settings-btn'),
    }));
    expect(dump.btn, `[${locale}] legacy-btn retired`).toBe(false);
    expect(dump.pop, `[${locale}] legacy-pop retired`).toBe(false);
    expect(dump.teams, `[${locale}] teams-btn retired`).toBe(false);
    expect(dump.flows, `[${locale}] flows-btn retired`).toBe(false);
    expect(dump.flowsIndicator, `[${locale}] flows-indicator retired`).toBe(false);
    expect(dump.flowsDropdown, `[${locale}] flows-dropdown retired`).toBe(false);
    expect(dump.projects, `[${locale}] projects-btn untouched`).toBe(true);
    expect(dump.agents, `[${locale}] agents-btn untouched`).toBe(true);
    expect(dump.settings, `[${locale}] settings-btn untouched`).toBe(true);
  }
});

test('A2: SIDEBAR_LEGACY_ENTRIES flag removed from activityBar.js (code-level)', async ({ page }) => {
  await page.goto(base + '/index.html');
  const src = await page.evaluate(async () => await (await fetch('/js/activityBar.js')).text());

  // The sealed-entry flag + binding functions are fully deleted (not archived).
  expect(src).not.toMatch(/SIDEBAR_LEGACY_ENTRIES/);
  expect(src).not.toMatch(/bindLegacyPanels/);
  expect(src).not.toMatch(/anchorLegacyPop/);

  // Settings + avatar wiring (the rest of the module) stays intact.
  expect(src).toMatch(/bindSettingsButton\(\)/);
  expect(src).toMatch(/bindAvatar\(\)/);
});

// ══ 件 B — 统一插件系统 + 每插件一开关（重设计后形态）══════════════════

/** Close the plugins tab if present (boot fallback auto-opens it in a fresh
 *  session — main.js restoreTabs fallback lands on openPlugins), so the
 *  entry-click path can be exercised from the canvas.js 4-state machine. */
async function closePluginsTabIfOpen(page) {
  await page.evaluate(() => {
    const tab = document.querySelector('#canvas-tab-bar .canvas-tab[data-tab-id="plugins"] .canvas-tab-close');
    tab?.click();
  });
  await page.waitForFunction(() =>
    !document.querySelector('#canvas-tab-bar .canvas-tab[data-tab-id="plugins"]'), { timeout: 5000 });
}

test('B1: unified plugin cards + agent summary rows; no subscription/config blocks (zh-CN + en)', async ({ page }) => {
  const apiRequests = [];
  page.on('request', (req) => {
    const p = new URL(req.url()).pathname;
    if (p === '/api/skills' || p === '/api/mcp') apiRequests.push(p);
  });

  for (const locale of ['zh-CN', 'en']) {
    await loadShell(page, locale);

    // Boot fallback: fresh session auto-opens the plugins page.
    await page.waitForSelector('#plugins-content .plugins-card[data-plugin="e2e-hello"]', { timeout: 10000 });
    // （agent 行异步药丸等待已随 2026-10-21 作者令① agent 区块退役删除——纯插件
    //  视角下面板只等插件卡片。）

    const dump = await page.evaluate(() => {
      const q = (s) => document.querySelector(s);
      const qa = (s) => [...document.querySelectorAll(s)];
      const txt = (el) => el?.textContent.trim();
      return {
        tabId: q('#canvas-tab-bar .canvas-tab[data-tab-id="plugins"]') ? 'plugins' : null,
        tabLabel: txt(q('#canvas-tab-bar .canvas-tab[data-tab-id="plugins"] .canvas-tab-label')),
        // unified card (2026-10-07 条目式批：条目行 + 展开详情区)
        card: !!q('.plugins-card[data-plugin="e2e-hello"]'),
        cardName: txt(q('.plugins-card[data-plugin="e2e-hello"] .plugins-card-name')),
        cardMeta: txt(q('.plugins-card[data-plugin="e2e-hello"] .plugins-card-meta')),
        rowSummary: txt(q('.plugins-card[data-plugin="e2e-hello"] .plugins-item-summary')),
        rowRole: q('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item]')?.getAttribute('role'),
        rowAriaExpanded: q('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item]')?.getAttribute('aria-expanded'),
        detailHiddenBefore: q('.plugins-card[data-plugin="e2e-hello"] .plugins-item-detail')?.hidden,
        // 单 toggle 定版（2026-10-29）：条目行零控件；唯一开关 = 详情区 -dispatch 钩子；
        // -row 钩子退场（页面级零残留）
        rowHasDispatch: !!q('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item] [data-plugin-dispatch]'),
        rowHasDispatchRow: !!q('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item] [data-plugin-dispatch-row]'),
        cardDesc: txt(q('.plugins-card[data-plugin="e2e-hello"] .plugins-card-desc')),
        comps: qa('.plugins-card[data-plugin="e2e-hello"] .plugins-comp').map(txt),
        statePill: txt(q('.plugins-card[data-plugin="e2e-hello"] .plugins-state-pill')),
        pillClass: q('.plugins-card[data-plugin="e2e-hello"] .plugins-state-pill')?.className,
        statePillElCount: qa('.plugins-card[data-plugin="e2e-hello"] .plugins-state-pill').length,
        // C7 主控件退场：页面级零残留（内容审批开关）
        contentSwitchCount: qa('#plugins-content [data-plugin-switch]').length,
        // 2026-09-14 面板收敛批：退场件（更多菜单三钩子）页面级零残留
        moreCount: qa('#plugins-content [data-plugin-more]').length,
        menuCount: qa('#plugins-content [data-plugin-menu]').length,
        blockCount: qa('#plugins-content [data-plugin-block]').length,
        // 单 toggle 定版（2026-10-29）：唯一钩子 = -dispatch（详情区）；-row 零残留
        dispatchCount: qa('#plugins-content [data-plugin-dispatch]').length,
        rowDispatchCount: qa('#plugins-content [data-plugin-dispatch-row]').length,
        dispatchRole: q('.plugins-card[data-plugin="e2e-hello"] [data-plugin-dispatch]')?.getAttribute('role'),
        dispatchDisabled: q('.plugins-card[data-plugin="e2e-hello"] [data-plugin-dispatch]')?.disabled,
        dispatchAriaLabel: q('.plugins-card[data-plugin="e2e-hello"] [data-plugin-dispatch]')?.getAttribute('aria-label'),
        dispatchVisibleLabel: txt(q('.plugins-card[data-plugin="e2e-hello"] .plugins-dispatch-label')) ?? null,
        dispatchGeom: (() => {
          const card = q('.plugins-card[data-plugin="e2e-hello"]');
          const head = card?.querySelector('.plugins-card-head');
          const detail = card?.querySelector('.plugins-item-detail');
          const state = card?.querySelector('.plugins-card-state');
          const pill = card?.querySelector('.plugins-state-pill');
          const dsw = card?.querySelector('[data-plugin-dispatch]');
          if (!card || !head || !detail || !dsw) return null;
          return {
            // 2026-10-07 条目式批：唯一开关在详情区 actions 行内（单 toggle 定版
            // 2026-10-29 后仍是唯一位置）；条目行零控件
            inDetail: detail.contains(dsw), inHead: head.contains(dsw),
            inActions: !!dsw.closest('.plugins-item-actions'),
            rowControls: head.querySelectorAll('button, [role="switch"]').length,
            // 2026-09-15「删掉空框」：默认态药丸元素缺席；单 toggle 定版后状态区 =
            // chevron 单子元素（行尾开关随批退场）
            pillAbsent: !pill,
            stateChildren: state ? state.children.length : null,
            stateChevronOnly: !!state && state.children.length === 1
              && !state.querySelector('[data-plugin-dispatch], [data-plugin-dispatch-row]')
              && !!state.querySelector('.plugins-item-chevron'),
          };
        })(),
        // rejected card：信息卡，任何控件（含派发开关及其状态注记）都不得出现
        rejectedPill: txt(q('.plugins-card[data-plugin="broken-plugin"] .plugins-rejected-pill')),
        rejectedNoControls: !q('.plugins-card[data-plugin="broken-plugin"] [data-plugin-dispatch]')
          && !q('.plugins-card[data-plugin="broken-plugin"] .plugins-dispatch-note:not([hidden])')
          && !q('.plugins-card[data-plugin="broken-plugin"] [data-plugin-block]')
          && !q('.plugins-card[data-plugin="broken-plugin"] [data-plugin-more]'),
        // old forms must be gone
        noSubChecks: qa('.plugins-sub-check').length,
        noPresetSelects: qa('.plugins-preset-select').length,
        noModelTags: qa('.plugins-model-tag').length,
        noSkillCards: qa('.plugins-skill-card').length,
        noMcpCards: qa('.plugins-mcp-card').length,
        // agent summary rows
        agentRows: qa('#plugins-section-agents .plugins-agent-row').length,
        coderName: txt(q('.plugins-agent-row[data-detail-agent="Coder"] .plugins-agent-name')),
        coderDesc: txt(q('.plugins-agent-row[data-detail-agent="Coder"] .plugins-agent-desc')),
        coderMeta: qa('.plugins-agent-row[data-detail-agent="Coder"] .plugins-agent-meta-pill').map(txt),
        titles: {
          plugins: txt(q('#plugins-section-plugins .plugins-section-title')),
          agents: txt(q('#plugins-section-agents .plugins-section-title')),
        },
      };
    });

    expect(dump.tabId, `[${locale}] plugins tab opened at boot`).toBe('plugins');
    expect(dump.tabLabel, `[${locale}] tab label localized`).toBe(locale === 'zh-CN' ? '插件' : 'Plugins');
    // 2026-10-07 条目式批：条目行形态钉（role=button + aria-expanded=false + 详情默认收起）
    expect(dump.rowRole, `[${locale}] item row carries role=button`).toBe('button');
    expect(dump.rowAriaExpanded, `[${locale}] item row starts collapsed (aria-expanded=false)`).toBe('false');
    expect(dump.detailHiddenBefore, `[${locale}] detail area collapsed initially`).toBe(true);
    expect(dump.rowHasDispatch, `[${locale}] 既有钩子不在条目行上（唯一开关在详情区）`).toBe(false);
    expect(dump.rowHasDispatchRow, `[${locale}] 行尾开关零元素（单 toggle 定版 -row 钩子退场）`).toBe(false);
    expect(dump.card, `[${locale}] unified plugin card rendered`).toBe(true);
    expect(dump.cardName, `[${locale}] card shows plugin name`).toBe('e2e-hello');
    expect(dump.cardMeta, `[${locale}] card meta = version + author`).toBe(locale === 'zh-CN' ? 'v1.0.0 · 作者 spec' : 'v1.0.0 · by spec');
    // 条目行一行摘要 = description 既有字段现读（零新造文案）
    expect(dump.rowSummary, `[${locale}] row one-line summary = description`).toBe('E2E fixture plugin for the plugins page');
    expect(dump.cardDesc, `[${locale}] description summary (detail area, same field)`).toBe('E2E fixture plugin for the plugins page');
    expect(dump.comps.length, `[${locale}] composition annotations: skills + mcp + tools`).toBe(3);
    expect(dump.comps[0], `[${locale}] skills annotation with count`).toBe(locale === 'zh-CN' ? '2 个技能' : '2 skill(s)');
    expect(dump.comps[1], `[${locale}] mcp annotation with server + transport`).toBe(locale === 'zh-CN' ? 'MCP：fs-server (stdio)' : 'MCP: fs-server (stdio)');
    expect(dump.comps[2], `[${locale}] tools annotation with count`).toBe(locale === 'zh-CN' ? '内建工具 +2' : 'builtin tools +2');
    // 2026-09-15 作者令：默认态药丸**不出文字**（「已启用」小字整体删除——在位即
    // 信任下它恒显，是冗余说明）；后裁「**删掉空框**」⇒ 文字为空时**元素不生成**，
    // 判据 = `.plugins-state-pill` count = 0（🔴 非「元素在、CSS 藏起来」）。
    expect(dump.statePillElCount, `[${locale}] 默认态药丸零元素（「删掉空框」：空文案 ⇒ 不渲染 pill 元素）`).toBe(0);
    expect(dump.statePill, `[${locale}] 默认态药丸无元素 ⇒ 文本读数 undefined（txt() 对缺席元素返回 undefined）`).toBe(undefined);
    expect(dump.pillClass, `[${locale}] 默认态无类可挂（旧「on 类保留」口径已退场）`).toBe(undefined);
    // C7 主控件退场 + 2026-09-14 面板收敛批：封禁 UI 三钩子零残留 + 唯一控件在右上
    expect(dump.contentSwitchCount, `[${locale}] content approval switch retired — zero on the page`).toBe(0);
    expect(dump.moreCount, `[${locale}] 「更多」菜单入口 retired — zero on the page`).toBe(0);
    expect(dump.menuCount, `[${locale}] 次级动作行 retired — zero on the page`).toBe(0);
    expect(dump.blockCount, `[${locale}] 封禁/解封入口 retired — zero on the page`).toBe(0);
    expect(dump.dispatchCount, `[${locale}] 既有钩子（详情区视图）每卡恰一`).toBe(1);
    expect(dump.dispatchRole, `[${locale}] dispatch switch still on the card (role=switch)`).toBe('switch');
    expect(dump.dispatchDisabled, `[${locale}] dispatch switch NOT blocked when the plugin is not blocked`).toBe(false);
    // 2026-09-15 作者令：开关旁的**可见** label 小字整体删除（toggle 本体自明）；
    // 可访问性面保留 ⇒ aria-label 仍 = locale `plugins.dispatchLabel`（🔴 非空）。
    expect(dump.dispatchVisibleLabel, `[${locale}] 开关旁无可见 label 小字（「任务分发器可见性」已删）`).toBe(null);
    expect(dump.dispatchAriaLabel, `[${locale}] 开关 aria-label 仍 = locale plugins.dispatchLabel（可访问性面保留）`)
      .toBe(locale === 'zh-CN' ? '任务分发器可见性' : 'Dispatcher visibility');
    // 2026-10-07 条目式批几何钉（单 toggle 定版 2026-10-29 收口）：唯一开关收进展开
    // 详情区（actions 行内）；条目行零控件；-row 钩子页面级零残留
    expect(dump.dispatchGeom?.inDetail, `[${locale}] 开关落在展开详情区`).toBe(true);
    expect(dump.dispatchGeom?.inActions, `[${locale}] 开关在详情区 actions 行`).toBe(true);
    expect(dump.dispatchGeom?.inHead, `[${locale}] 唯一开关不在条目行上（在详情区）`).toBe(false);
    expect(dump.dispatchGeom?.rowControls, `[${locale}] 条目行零控件（单 toggle 定版）`).toBe(0);
    expect(dump.dispatchGeom?.pillAbsent, `[${locale}] 条目行状态区无药丸元素（空框不占位）`).toBe(true);
    expect(dump.dispatchGeom?.stateChevronOnly, `[${locale}] 状态区 = chevron 单子元素（行尾开关退场）`).toBe(true);
    expect(dump.rowDispatchCount, `[${locale}] -row 钩子页面级零残留（单 toggle 定版）`).toBe(0);
    expect(dump.detailHiddenBefore, `[${locale}] 详情区默认收起`).toBe(true);
    expect(dump.rejectedPill, `[${locale}] rejected card carries the pill`).toBe(locale === 'zh-CN' ? '拒载' : 'Rejected');
    expect(dump.rejectedNoControls, `[${locale}] rejected card carries no control at all`).toBe(true);
    expect(dump.noSubChecks, `[${locale}] subscription chips removed`).toBe(0);
    expect(dump.noPresetSelects, `[${locale}] preset selects removed`).toBe(0);
    expect(dump.noModelTags, `[${locale}] legacy model tags removed`).toBe(0);
    expect(dump.noSkillCards, `[${locale}] standalone skills section removed`).toBe(0);
    expect(dump.noMcpCards, `[${locale}] standalone MCP section removed`).toBe(0);
    // 2026-10-21 作者令①「只看纯插件」：agent 区块整段退役（行/深链钩子/标题零在场）。
    expect(dump.agentRows, `[${locale}] agent rows retired — zero on the page (pure-plugins view)`).toBe(0);
    expect(dump.coderName, `[${locale}] agent row name absent`).toBe(undefined);
    expect(dump.coderDesc, `[${locale}] agent row description absent`).toBe(undefined);
    expect(dump.coderMeta, `[${locale}] agent row meta pills absent`).toEqual([]);
    expect(dump.titles.plugins, `[${locale}] plugins section title zh/en paired`)
      .toBe(locale === 'zh-CN' ? '插件' : 'Plugins');
    expect(dump.titles.agents, `[${locale}] agents section retired — no title`).toBe(undefined);

    // Expand path: click the item row → detail area opens with the per-skill
    // capsule list（2026-10-21 作者令⑥：skill 改胶囊；data-skill-id 钩子为深链输入）。
    await page.click('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item]');
    const expanded = await page.evaluate(() => ({
      visible: !document.querySelector('.plugins-card[data-plugin="e2e-hello"] .plugins-item-detail')?.hidden,
      ariaExpanded: document.querySelector('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item]')?.getAttribute('aria-expanded'),
      expandedClass: document.querySelector('.plugins-card[data-plugin="e2e-hello"]')?.classList.contains('expanded'),
      skillIds: [...document.querySelectorAll('.plugins-card[data-plugin="e2e-hello"] .plugins-item-skills .plugins-skill-capsule')].map(el => el.getAttribute('data-skill-id')),
      capsules: document.querySelectorAll('.plugins-card[data-plugin="e2e-hello"] .plugins-skill-capsule').length,
    }));
    expect(expanded.visible, `[${locale}] item row click opens the detail area`).toBe(true);
    expect(expanded.ariaExpanded, `[${locale}] aria-expanded flips to true`).toBe('true');
    expect(expanded.expandedClass, `[${locale}] card carries the expanded class`).toBe(true);
    expect(expanded.skillIds, `[${locale}] capsule skill ids`).toEqual(['e2e-hello/hello', 'e2e-hello/wave']);
    expect(expanded.capsules, `[${locale}] capsule count = skills`).toBe(2);

    // Collapse path: click again → 收回（accordion 语义自洽）。
    await page.click('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item]');
    const collapsed = await page.evaluate(() => ({
      hidden: document.querySelector('.plugins-card[data-plugin="e2e-hello"] .plugins-item-detail')?.hidden,
      ariaExpanded: document.querySelector('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item]')?.getAttribute('aria-expanded'),
    }));
    expect(collapsed.hidden, `[${locale}] second click collapses the detail area`).toBe(true);
    expect(collapsed.ariaExpanded, `[${locale}] aria-expanded flips back to false`).toBe('false');
  }

  expect(apiRequests, 'plugins page must not call /api/skills or /api/mcp (unified plugin system)').toEqual([]);
});

test('B2: entry drives the plugins page; agent 区块退役后零深链残留（openAgentDetail 保留为独立面板函数）', async ({ page }) => {
  for (const locale of ['zh-CN', 'en']) {
    await loadShell(page, locale);
    await page.waitForSelector('#plugins-content .plugins-card[data-plugin="e2e-hello"]', { timeout: 10000 });
    const dump = await page.evaluate(async () => {
      const btn = document.getElementById('agents-btn');
      const holder = btn?.querySelector('[data-lucide]');
      const svg = btn?.querySelector('svg');
      const iconName = holder?.getAttribute('data-lucide')
        || [...(svg?.getAttribute('class') || '').split(' ')].find(c => c.startsWith('lucide-'))?.slice('lucide-'.length)
        || null;
      // 2026-10-21 作者令①：agent 深链钩子整段退役——行不存在、点击面不存在。
      const am = await import('/js/agentManager.js');
      return {
        btnTitle: btn?.title,
        iconName,
        agentRows: document.querySelectorAll('#plugins-section-agents .plugins-agent-row').length,
        detailAgentHooks: document.querySelectorAll('[data-detail-agent]').length,
        agentsTabCreated: !!document.querySelector('#canvas-tab-bar .canvas-tab[data-tab-id="agents"]'),
        openAgentsType: typeof am.openAgents,
        openAgentDetailType: typeof am.openAgentDetail,
      };
    });
    expect(dump.btnTitle, `[${locale}] entry title is Plugins (not Agents)`)
      .toBe(locale === 'zh-CN' ? '插件' : 'Plugins');
    expect(dump.iconName, `[${locale}] icon is puzzle (not bot)`).toBe('puzzle');
    expect(dump.agentRows, `[${locale}] agent rows retired (pure-plugins view)`).toBe(0);
    expect(dump.detailAgentHooks, `[${locale}] agent deep-link hooks retired`).toBe(0);
    expect(dump.agentsTabCreated, `[${locale}] no standalone agents tab may appear`).toBe(false);
    expect(dump.openAgentsType, 'openAgents preserved (hidden entry ≠ deleted function)').toBe('function');
    expect(dump.openAgentDetailType, 'openAgentDetail preserved (agentManager 面自有入口仍用)').toBe('function');
  }
});

/** 卡片形态读数（B3 用）：药丸 / 唯一控件（派发开关）/ 提示行 / 退场件计数。 */
async function cardDump(page) {
  return page.evaluate(() => {
    const qa = (s) => [...document.querySelectorAll(s)];
    const card = document.querySelector('.plugins-card[data-plugin="e2e-hello"]');
    const dw = card?.querySelector('[data-plugin-dispatch]');
    return {
      pill: card?.querySelector('.plugins-state-pill')?.textContent.trim() ?? null,
      pillClass: card?.querySelector('.plugins-state-pill')?.className ?? null,
      pillElCount: card ? card.querySelectorAll('.plugins-state-pill').length : null,
      dispatchLabel: card?.querySelector('.plugins-dispatch-label')?.textContent.trim() ?? null,
      dispatchDisabled: dw ? dw.disabled : null,
      dispatchBlockedAttr: dw?.getAttribute('data-dispatch-blocked') ?? null,
      dispatchNote: card?.querySelector('.plugins-dispatch-note')?.hidden
        ? null : card?.querySelector('.plugins-dispatch-note')?.textContent.trim() ?? null,
      blockedHint: card?.querySelector('.plugins-card-hint.blocked')?.textContent.trim() ?? null,
      changedHint: card?.querySelector('.plugins-card-hint.changed')?.textContent.trim() ?? null,
      // 退场件零残留（封禁态下**也不得**长回来）
      moreCount: qa('#plugins-content [data-plugin-more]').length,
      menuCount: qa('#plugins-content [data-plugin-menu]').length,
      blockCount: qa('#plugins-content [data-plugin-block]').length,
      dispatchCount: qa('#plugins-content [data-plugin-dispatch]').length,
    };
  });
}

test('B3: 封禁 UI 退场契约 — 面板零 revoke/unblock wire；引擎侧封禁 ⇒ 卡片收敛「已封禁」+ 开关锁死', async ({ page }) => {
  const puts = [];
  const posts = [];
  page.on('request', (req) => {
    if (req.method() === 'PUT' && new URL(req.url()).pathname.startsWith('/api/agents')) puts.push(req.url());
    if (req.method() === 'POST' && new URL(req.url()).pathname.startsWith('/api/plugins/')) posts.push(new URL(req.url()).pathname);
  });

  await loadShell(page, 'zh-CN');
  await page.waitForSelector('#plugins-content .plugins-card[data-plugin="e2e-hello"]', { timeout: 10000 });

  // 起点：未封禁 ⇒ 默认态药丸**零元素**（「删掉空框」）+ 唯一控件（派发开关）可用 + 封禁 UI 零残留。
  const before = await cardDump(page);
  expect(before.pillElCount, 'start: 默认态药丸零元素（空文案 ⇒ 不渲染 pill 元素，「删掉空框」）').toBe(0);
  expect(before.pill, 'start: 默认态pill 无元素 ⇒ 文本读数 null').toBe(null);
  expect(before.pillClass, 'start: 默认态无类可挂（旧「on 类保留」口径已退场）').toBe(null);
  expect(before.dispatchDisabled, 'start: dispatch switch usable').toBe(false);
  expect(before.dispatchLabel, 'start: 开关旁无可见 label 小字（「任务分发器可见性」已删）').toBe(null);
  expect([before.moreCount, before.menuCount, before.blockCount], 'start: 封禁 UI 三钩子零残留').toEqual([0, 0, 0]);
  expect(before.dispatchCount, 'start: 页面唯一控件 = 派发开关').toBe(1);

  // 面板上仅存的动作：派发开关（乐观翻转 → 收敛；2026-10-07 条目式批收在展开
  // 详情区内 ⇒ 先展开条目行）。wire 只应出现 enable/disable。
  await page.click('.plugins-card[data-plugin="e2e-hello"] [data-plugin-item]');
  await page.waitForFunction(() =>
    !document.querySelector('.plugins-card[data-plugin="e2e-hello"] .plugins-item-detail')?.hidden);
  await page.click('.plugins-card[data-plugin="e2e-hello"] [data-plugin-dispatch]');
  await page.waitForFunction(() =>
    !document.querySelector('.plugins-card[data-plugin="e2e-hello"] [data-plugin-dispatch]')?.classList.contains('on'),
    { timeout: 8000 });
  await page.click('.plugins-card[data-plugin="e2e-hello"] [data-plugin-dispatch]');
  await page.waitForFunction(() =>
    document.querySelector('.plugins-card[data-plugin="e2e-hello"] [data-plugin-dispatch]')?.classList.contains('on'),
    { timeout: 8000 });
  expect(posts, 'wire: 面板只打 enable/disable，**零** revoke/unblock').toEqual([
    '/api/plugins/e2e-hello/disable', '/api/plugins/e2e-hello/enable',
  ]);

  // 引擎侧封禁（作者选定的在飞止损路径 = API / CLI；本 spec 以夹具态翻转 + 面板
  // 重同步模拟该路径的**结果**）⇒ 面板必须把状态收敛出来，且不长回封禁入口。
  pluginState.blocked = true;
  await page.evaluate(async () => { const m = await import('/js/plugins.js'); m.renderPlugins(); });
  await page.waitForFunction(() =>
    document.querySelector('.plugins-card[data-plugin="e2e-hello"] .plugins-state-pill')?.classList.contains('blocked'),
    { timeout: 8000 });
  const blocked = await cardDump(page);
  expect(blocked.pillClass, 'blocked pill class').toContain('blocked');
  // 例外态仍出文字（可行动信号；删的只是默认态的冗余小字）。
  expect(blocked.pill, 'blocked pill 仍出文字 = 已封禁').toBe('已封禁');
  expect(blocked.dispatchDisabled, 'blocked ⇒ dispatch switch disabled（写 authorEnabled 不会生效）').toBe(true);
  expect(blocked.dispatchBlockedAttr, 'blocked reason exposed on the element').toBe('blocked');
  expect(blocked.blockedHint, 'blocked hint is actionable and non-empty').toBeTruthy();
  expect(blocked.blockedHint, 'blocked hint 指向 API / CLI（面板已无入口）').toContain('API / CLI');
  expect(blocked.dispatchNote, 'blocked note 指向 API / CLI').toContain('API / CLI');
  expect([blocked.moreCount, blocked.menuCount, blocked.blockCount],
    'blocked 态下封禁 UI 仍零残留（不得长回入口）').toEqual([0, 0, 0]);

  // 解封（同样引擎侧）⇒ 回默认态（药丸**零元素**）+ 开关恢复可用。
  pluginState.blocked = false;
  await page.evaluate(async () => { const m = await import('/js/plugins.js'); m.renderPlugins(); });
  // 等重渲完成（卡片 class 回 on + loading 占位消失）：旧口径「pill 回 on 类」已随
  // 空框退场，改等卡片级完成信号，避免与 innerHTML 重写竞态。
  await page.waitForFunction(() => {
    const c = document.querySelector('.plugins-card[data-plugin="e2e-hello"]');
    return !!c && c.classList.contains('on') && !document.querySelector('#plugins-content .plugins-loading');
  }, undefined, { timeout: 8000 });
  const after = await cardDump(page);
  expect(after.pillElCount, 'pill 回默认态 = 零元素（不是「回到无文字的 on 药丸」）').toBe(0);
  expect(after.pill, 'pill 回默认态：无元素 ⇒ 读数 null').toBe(null);
  expect(after.dispatchDisabled, 'dispatch switch usable again').toBe(false);
  expect(after.dispatchBlockedAttr, 'blocked attribute cleared').toBe(null);
  expect(after.blockedHint, 'blocked hint removed').toBe(null);
  expect(posts, 'wire 全程无 revoke/unblock（面板不再提供该入口；端点本身零改动）').toEqual([
    '/api/plugins/e2e-hello/disable', '/api/plugins/e2e-hello/enable',
  ]);

  // 内容已变更 = **不再有任何面板提示**（2026-10-21 作者令④「不再提示变更」：
  // 药丸 changed 档 / `.plugins-card-hint.changed` / 卡片 changed 类整面退役；
  // contentChanged 契约字段仍在 payload，本页零消费——派发开关照常可用）。
  pluginState.contentChanged = true;
  await page.evaluate(async () => { const m = await import('/js/plugins.js'); m.renderPlugins(); });
  await page.waitForFunction(() => {
    const c = document.querySelector('.plugins-card[data-plugin="e2e-hello"]');
    return !!c && c.classList.contains('on') && !document.querySelector('#plugins-content .plugins-loading');
  }, undefined, { timeout: 8000 });
  const changed = await cardDump(page);
  expect(changed.pillElCount, 'contentChanged ⇒ 零状态药丸（变更档退役后默认态无药丸）').toBe(0);
  expect(changed.pill, 'contentChanged ⇒ 药丸文本 null（零元素）').toBe(null);
  expect(changed.changedHint, 'contentChanged ⇒ 零变更提示条（不再提示变更）').toBe(null);
  expect(changed.blockedHint, 'contentChanged 不是封禁——无封禁提示').toBe(null);
  expect(changed.dispatchDisabled, 'contentChanged does NOT disable dispatch (≠ 封禁)').toBe(false);
  expect(changed.dispatchBlockedAttr, '无 data-dispatch-blocked').toBe(null);

  expect(approveCalls, 'UI 主线绝不调用 /approve（审批语义已退场，C5）').toEqual([]);
  expect(puts, 'PUT /api/agents {skills} subscription writes must be zero (per-plugin controls replace per-agent config)').toEqual([]);
});

test('B4: 三类工具能力如实展示（CU/BU 引擎工具、纯传统、纯 MCP、无工具显「无」＋手机视口不截断）', async ({ page }) => {
  const baseManifest = (name, extra) => ({
    name,
    version: '1.0.0',
    description: `${name} plugin`,
    author: 'stand',
    digest: 'a'.repeat(64),
    fileCount: 2,
    trusted: true,
    blocked: false,
    contentChanged: false,
    dispatch: { enabled: true, authorEnabled: true, transitionActive: false, reason: '' },
    skills: [],
    mcpServers: [],
    toolsExtension: [],
    engineTools: [],
    warnings: [],
    ...extra,
  });

  const buVerbs = [
    'browser_open', 'browser_snapshot', 'browser_click', 'browser_type',
    'browser_press', 'browser_wait', 'browser_eval', 'browser_screenshot', 'browser_close',
  ];
  const cuVerbs = ['desktop_screenshot', 'desktop_click', 'desktop_type'];

  await page.route('**/api/plugins', (r) => r.fulfill({
    json: {
      plugins: [
        baseManifest('browser-use', { engineTools: buVerbs }),
        baseManifest('computer-use', {
          engineTools: cuVerbs,
          dispatch: { enabled: false, authorEnabled: false, transitionActive: false, reason: 'disabled' },
        }),
        baseManifest('builtin-only', { toolsExtension: ['WebSearch', 'WebFetch'] }),
        baseManifest('mcp-only', {
          mcpServers: [{ server: 'custom-mcp-server-with-long-name', transport: 'stdio', command: 'node', args: [], url: null, envKeys: [] }],
        }),
        baseManifest('skills-only', {
          skills: [{ id: 'skills-only/guide', description: 'Guide skill', preview: '' }],
        }),
      ],
      rejected: [],
    },
  }));

  await page.setViewportSize({ width: 375, height: 812 });
  await page.addInitScript(() => {
    localStorage.setItem('stand_locale', 'zh-CN');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });
  await page.goto(base + '/index.html');
  await page.waitForFunction(() => !!document.querySelector('#mobile-pages'), undefined, { timeout: 15000 });
  await page.evaluate(async () => {
    const m = await import('/js/mobile/navController.js');
    m.navigateTo('plugins');
  });
  await page.waitForSelector('#plugins-content .plugins-card[data-plugin="browser-use"]', { timeout: 10000 });

  for (const name of ['browser-use', 'computer-use', 'builtin-only', 'mcp-only', 'skills-only']) {
    await page.click(`.plugins-card[data-plugin="${name}"] [data-plugin-item]`);
  }

  const dump = await page.evaluate(() => {
    const qa = (s, root = document) => [...root.querySelectorAll(s)];
    const txt = (el) => el?.textContent.trim();
    const cardInfo = (name) => {
      const card = document.querySelector(`.plugins-card[data-plugin="${name}"]`);
      return {
        comps: qa('.plugins-comp', card).map(txt),
        kinds: qa('[data-cap-kind]', card).map((el) => el.getAttribute('data-cap-kind')),
        engineTools: qa('[data-cap-kind="engine"] .plugins-cap-tool', card).map(txt),
        builtinTools: qa('[data-cap-kind="builtin"] .plugins-cap-tool', card).map(txt),
        mcpTools: qa('[data-cap-kind="mcp"] .plugins-cap-tool', card).map(txt),
        engineSource: txt(card.querySelector('[data-cap-kind="engine"] .plugins-cap-source')),
        enginePerm: txt(card.querySelector('[data-cap-kind="engine"] .plugins-cap-perm')),
        builtinSource: txt(card.querySelector('[data-cap-kind="builtin"] .plugins-cap-source')),
        mcpSource: txt(card.querySelector('[data-cap-kind="mcp"] .plugins-cap-source')),
        emptyText: txt(card.querySelector('[data-cap-kind="none"]')),
        overflowing: [...card.querySelectorAll('.plugins-comp, .plugins-cap-tool, .plugins-cap-source')].some(
          (el) => el.scrollWidth > el.clientWidth + 1 || getComputedStyle(el).textOverflow === 'ellipsis'
        ),
        cardOverflow: card.scrollWidth > card.clientWidth + 1,
      };
    };
    return {
      bu: cardInfo('browser-use'),
      cu: cardInfo('computer-use'),
      builtin: cardInfo('builtin-only'),
      mcp: cardInfo('mcp-only'),
      empty: cardInfo('skills-only'),
    };
  });

  // 1. BU / CU 显示引擎工具名，且不混入传统工具
  expect(dump.bu.comps).toEqual(['引擎工具 +9']);
  expect(dump.bu.kinds).toEqual(['engine']);
  expect(dump.bu.engineTools).toEqual(buVerbs);
  expect(dump.bu.engineSource).toContain('plugin_browser-use_engine');
  expect(dump.bu.enginePerm).toBe('已许可（按需挂载）');

  expect(dump.cu.comps).toEqual(['引擎工具 +3']);
  expect(dump.cu.kinds).toEqual(['engine']);
  expect(dump.cu.engineTools).toEqual(cuVerbs);
  expect(dump.cu.engineSource).toContain('plugin_computer-use_engine');
  expect(dump.cu.enginePerm).toBe('未许可（派发已关闭）');

  // 2. 只有传统工具 vs 只有 MCP 各自只显示各自类别
  expect(dump.builtin.comps).toEqual(['内建工具 +2']);
  expect(dump.builtin.kinds).toEqual(['builtin']);
  expect(dump.builtin.builtinTools).toEqual(['WebSearch', 'WebFetch']);
  expect(dump.builtin.builtinSource).toContain('org.nebflow/tools.json');

  expect(dump.mcp.comps).toEqual(['MCP：custom-mcp-server-with-long-name (stdio)']);
  expect(dump.mcp.kinds).toEqual(['mcp']);
  expect(dump.mcp.mcpTools).toEqual(['custom-mcp-server-with-long-name (stdio)']);
  expect(dump.mcp.mcpSource).toContain('mcp.json');

  // 3. 无工具的插件显示「无」而不是空白
  expect(dump.empty.comps).toEqual(['1 个技能', '工具：无']);
  expect(dump.empty.kinds).toEqual(['none']);
  expect(dump.empty.emptyText).toBe('工具能力：无');

  // 4. 手机视口（375px）不截断、无溢出
  for (const [k, v] of Object.entries(dump)) {
    expect(v.overflowing, `[${k}] no ellipsis or element horizontal overflow on 375px mobile`).toBe(false);
    expect(v.cardOverflow, `[${k}] card itself does not overflow 375px mobile`).toBe(false);
  }
});
