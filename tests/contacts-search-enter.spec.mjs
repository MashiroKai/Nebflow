// contacts-search-enter.spec.mjs — 联系人/设备面板「撤专用搜索键、回车即搜索」的 DOM 级判据
// （作者令 2026-11-26 17:34「设备和联系人面板不需要专门有一个搜索，和其他的保持一致
//  回车搜索就行了」）。
//
// 装置 = 仓内既有零端口夹具 `scripts/lib/visual-harness.mjs`（page.route 从磁盘喂
// src/main/resources/web，`/api/*` 走桩；不起服务、不碰宿主实例 6138、不跑 sbt）。
// 判据全部打在**真 DOM 与真实事件链**上：按键是真 keydown、界面走产品自己的
// contacts.js#buildSearch → submitSearch 流水（不直写 DOM、不打桩渲染）。
//
// 四条（作者令逐条）：
//   ① 回车触发搜索 = 与撤掉的按钮**同一动作**（同一 `submitSearch`；此处按 HTTP 请求
//      的 q 与结果卡内容取证，逐字对齐按钮时的行为）
//   ② 专用提交键零命中（`.fm-search-btn` = 0），输入框保留且有可读名（aria-label）
//   ③ 组字中（compositionstart → compositionend 之间）的 Enter **不触发**；
//      组字结束后的 Enter 才触发
//   ④ 空白输入回车不发请求
// 附 ⑤（同一判据面的边界）：Shift+Enter 不提交（`imeGuard.js#commitEnter` 口径）。
//
// 用法：
//   node tests/contacts-search-enter.spec.mjs
//   node tests/contacts-search-enter.spec.mjs --shots <evidence dir>   # 另出真实渲染截图
//
// 真实浏览器经 @playwright/test（1.62.0）+ PLAYWRIGHT_BROWSERS_PATH 解析；本脚本
// 不调 `playwright install`，也不读 build/web-dist（恒喂源树）。

import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { isAbsolute, join } from 'node:path';
import { createSession, loadPlaywright, settle } from '../scripts/lib/visual-harness.mjs';

/** 搜索接口的人为延迟：让 loading 态成为**可观察**的稳定窗口（不是猜时序）。 */
const SEARCH_DELAY_MS = 500;
/** 1s 最小提交间隔（contacts.js `lastSearchAt`）⇒ 相邻两次搜索之间必须让开。 */
const THROTTLE_GAP_MS = 1100;

const argv = process.argv.slice(2);
const shotsAt = (() => {
  const i = argv.indexOf('--shots');
  if (i < 0) return null;
  const v = argv[i + 1];
  if (!v) throw new Error('--shots 需要一个目录参数');
  return isAbsolute(v) ? v : join(process.cwd(), v);
})();

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let checks = 0;
function ok(name, cond, detail) {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

/** 桩：好友名册（面板要有真实列表，截图才有产品形态）＋ Neblink 登录态。 */
const API_STUBS = {
  '/api/neblink/status': {
    body: {
      loggedIn: true,
      paired: true,
      device: { deviceId: 'dev-self', name: '本机', platform: 'macos', online: true },
      peers: [],
      relay: { available: true },
    },
  },
  '/api/friends': {
    body: {
      friends: [
        { userId: 'u-p', username: 'pagfriend', display_name: '分页君', avatar: '', since: 1760000000 },
        { userId: 'u-k', username: 'kaifriend', display_name: '阿凯', avatar: '', since: 1760000000 },
      ],
      incoming: [],
      outgoing: [],
    },
  },
  '/api/groups/invites': { body: { incoming: [] } },
  // 同屏噪声面（截图给人看，别让 404 抢镜头）：群路由与插件注册表各答一个空态。
  '/api/groups': { body: { groups: [] } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
  '/api/plugins/updates': { body: { updates: {} } },
};

/** 搜索命中面：q = `ghost404` ⇒ 未找到（found:false）；其余 ⇒ 命中「新同学」。
 *  这两条正是 `/api/users/search?q=` 契约 v1.0 §4.1 的恒等形状。 */
const SEARCH_HIT = {
  found: true,
  user: { userId: 'u-new', username: 'xintongxue', display_name: '新同学', avatar: '' },
  relation_status: 'none',
};

async function installSearchRoute(page, hits) {
  // LIFO：后注册者先命中 ⇒ 覆盖夹具的静态桩；变化的是「服务端答什么 + 何时答」。
  await page.route('**/api/users/search*', async (route) => {
    const q = new URL(route.request().url()).searchParams.get('q') || '';
    hits.push(q);
    await sleep(SEARCH_DELAY_MS);
    const body = q === 'ghost404' ? { found: false } : SEARCH_HIT;
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) });
  });
}

/** 打开联系人面板（桌面侧栏入口；等价作者截图里的那座面板）。 */
async function openContactsPanel(page) {
  await page.click('#contacts-btn');
  await page.waitForSelector('#panel-contacts.active .fm-search-input', { timeout: 15000 });
  await settle(page, 120);
}

/** 面板形态读数：提交键计数 / 输入框可读名 / 行内控件。 */
function readSearchShape(page) {
  return page.evaluate(() => {
    const body = document.getElementById('fm-contacts-body');
    const row = body?.querySelector('.fm-search');
    const input = row?.querySelector('.fm-search-input');
    return {
      buttons: body ? body.querySelectorAll('.fm-search-btn').length : -1,
      hasRow: !!row,
      inputVisible: !!input && input.getBoundingClientRect().width > 0,
      ariaLabel: input?.getAttribute('aria-label') || '',
      placeholder: input?.getAttribute('placeholder') || '',
      clearKey: !!row?.querySelector('.sf-field-clear'),
      // 行内交互控件清单：撤键后只允许 输入框 + 清空键（壳图标是装饰、非交互）。
      interactive: row ? [...row.querySelectorAll('button, input')].map((e) => e.tagName.toLowerCase() + '.' + (e.className || '')) : [],
    };
  });
}

/** 搜索态读数：loading 卡（role/aria）+ 输入框 aria-busy + 结果卡文本。 */
function readSearchState(page) {
  return page.evaluate(() => {
    const block = document.querySelector('#fm-contacts-body .fm-search-block');
    const card = block?.querySelector('.fm-result-card');
    const loading = block?.querySelector('.fm-searching');
    const input = block?.querySelector('.fm-search-input');
    return {
      loading: !!loading,
      loadingRole: loading?.getAttribute('role') || '',
      loadingAria: loading?.getAttribute('aria-label') || '',
      inputBusy: input?.getAttribute('aria-busy') || '',
      cardText: card?.textContent || '',
      cardRole: card?.getAttribute('role') || '',
    };
  });
}

async function waitFor(predicate, { timeout = 8000, label = 'condition' } = {}) {
  const started = Date.now();
  for (;;) {
    if (await predicate()) return true;
    if (Date.now() - started > timeout) throw new Error(`timeout waiting for ${label}`);
    await sleep(50);
  }
}

async function shotOf(page, path) {
  if (!shotsAt) return;
  await settle(page, 120);
  await page.screenshot({ path, animations: 'disabled', caret: 'hide' });
  console.log(`SHOT ${path}`);
}

async function main() {
  if (shotsAt) mkdirSync(shotsAt, { recursive: true });
  const { mod } = loadPlaywright();
  const browser = await mod.chromium.launch({ headless: true });
  try {
    // ══════════════════════════════════════════════════════════════════════
    // 桌面档 1280×900：作者截图同面的面板
    // ══════════════════════════════════════════════════════════════════════
    const desktop = await createSession(browser, {
      width: 1280, height: 900, colorScheme: 'light', locale: 'zh-CN', apiStubs: API_STUBS,
    });
    const hits = [];
    await installSearchRoute(desktop.page, hits);
    // 🔴 features 必须留空（= 好友功能默认开放，featureFlags.js:56）：夹具缺省配置里
    // `features.friends=false` 会把联系人/消息入口整条 detach（面板根本不存在）。
    await desktop.boot({ config: { llm: { providers: {} }, features: {} }, messages: [] });
    await openContactsPanel(desktop.page);

    await shotOf(desktop.page, shotsAt && join(shotsAt, 'desktop-1280-empty.png'));

    // ── ④ 空白输入回车不发请求（也不进 loading）──────────────────────────
    await desktop.page.fill('.fm-search-input', '');
    await desktop.page.press('.fm-search-input', 'Enter');
    await sleep(SEARCH_DELAY_MS + 300);
    ok('CE-④ 空白回车零请求', hits.length === 0, `requests=${JSON.stringify(hits)}`);
    const blankState = await readSearchState(desktop.page);
    ok('CE-④ 空白回车不进 loading、不出结果卡',
      !blankState.loading && blankState.cardText === '', JSON.stringify(blankState));

    // ── ① 回车触发搜索：同一 `submitSearch` 动作（请求 q = 输入值）────────
    await desktop.page.fill('.fm-search-input', 'xintongxue');
    await desktop.page.press('.fm-search-input', 'Enter');
    await waitFor(async () => hits.length === 1, { label: 'first search request' });
    ok('CE-① 回车发出搜索请求（q = 输入串）', hits[0] === 'xintongxue', `q=${JSON.stringify(hits[0])}`);
    // loading 态：区域 role=status 卡（撤键前后同一条渲染腿，判定它没丢）。
    const loading = await readSearchState(desktop.page);
    ok('CE-① 搜索中：loading 卡在且 role=status',
      loading.loading && loading.loadingRole === 'status', JSON.stringify(loading));
    await shotOf(desktop.page, shotsAt && join(shotsAt, 'desktop-1280-searching.png'));
    await waitFor(async () => (await readSearchState(desktop.page)).cardText.length > 0,
      { label: 'result card' });
    const hit = await readSearchState(desktop.page);
    ok('CE-① 结果卡渲染命中（与按钮时同一结果面）', hit.cardText.includes('新同学'), hit.cardText.slice(0, 60));
    await shotOf(desktop.page, shotsAt && join(shotsAt, 'desktop-1280-results.png'));

    // ── ③ 组字中 Enter 不触发；组字结束后 Enter 才触发 ────────────────────
    await sleep(THROTTLE_GAP_MS); // 让开 1s 最小提交间隔
    await desktop.page.fill('.fm-search-input', 'ghost404');
    ok('CE-③ 前置：组字前无新请求', hits.length === 1, JSON.stringify(hits));
    // compositionstart ⇒ 输入法接管；随后的 keydown Enter 带 isComposing:true
    await desktop.page.evaluate(() => {
      const input = document.querySelector('.fm-search-input');
      input.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true, data: '' }));
      input.dispatchEvent(new KeyboardEvent('keydown', {
        key: 'Enter', code: 'Enter', keyCode: 13, which: 13,
        bubbles: true, cancelable: true, isComposing: true,
      }));
    });
    await sleep(SEARCH_DELAY_MS + 250);
    const composingState = await readSearchState(desktop.page);
    ok('CE-③ 组字中 Enter 不发请求', hits.length === 1, `requests=${JSON.stringify(hits)}`);
    ok('CE-③ 组字中 Enter 不进 loading', !composingState.loading, JSON.stringify(composingState));
    // 组字结束（选词落定）⇒ 同一次物理按键的尾随 Enter 已被 flag/microtask 挡掉；
    // 之后**新的一次** Enter 才提交（组字结束后可再搜）。
    await desktop.page.evaluate(() => {
      const input = document.querySelector('.fm-search-input');
      input.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true, data: '幽灵' }));
    });
    await sleep(80);
    ok('CE-③ 组字结束本身不提交', hits.length === 1, `requests=${JSON.stringify(hits)}`);
    await desktop.page.press('.fm-search-input', 'Enter');
    await waitFor(async () => hits.length === 2, { label: 'post-composition search' });
    ok('CE-③ 组字结束后 Enter 才触发搜索', hits[1] === 'ghost404', `q=${JSON.stringify(hits[1])}`);
    await waitFor(async () => (await readSearchState(desktop.page)).cardText.includes('未找到'),
      { label: 'not-found card' });
    ok('CE-③ 未找到态文案保留（≠ 失败）',
      (await readSearchState(desktop.page)).cardText.includes('未找到该用户'));

    // ── ⑤ 边界：Shift+Enter 不提交（`commitEnter` 的「Enter 不带 Shift」口径）──
    await sleep(THROTTLE_GAP_MS);
    const beforeShift = hits.length;
    await desktop.page.fill('.fm-search-input', 'xintongxue');
    await desktop.page.press('.fm-search-input', 'Shift+Enter');
    await sleep(SEARCH_DELAY_MS + 250);
    ok('CE-⑤ Shift+Enter 不提交', hits.length === beforeShift, `requests=${JSON.stringify(hits)}`);

    // ── ② 形态组：专用提交键零命中 + 输入框保留且可读 + loading 无障碍读数搬家 ──
    //    （这一组就是本批**行为 delta** 的判据面：基线上 buttons=1、aria-busy 挂在
    //     按钮上 ⇒ 本组在基线必红、改后必绿。）
    const shape = await readSearchShape(desktop.page);
    ok('CE-② 面板内 `.fm-search-btn` 零命中', shape.buttons === 0, `buttons=${shape.buttons}`);
    ok('CE-② 搜索输入框保留且可见', shape.hasRow && shape.inputVisible, JSON.stringify(shape));
    ok('CE-② 输入框有可读名（aria-label = 占位名）',
      shape.ariaLabel.length > 0 && shape.ariaLabel === shape.placeholder,
      `aria-label=${JSON.stringify(shape.ariaLabel)}`);
    ok('CE-② 行内交互控件只剩输入框与清空键',
      shape.interactive.length === 2
        && shape.interactive.some((s) => s.startsWith('input'))
        && shape.clearKey,
      JSON.stringify(shape.interactive));
    // loading 无障碍读数：撤键后必须迁到输入框（不得因撤键丢掉「搜索中」的可读信号）。
    await sleep(THROTTLE_GAP_MS);
    await desktop.page.fill('.fm-search-input', 'xintongxue');
    await desktop.page.press('.fm-search-input', 'Enter');
    await waitFor(async () => (await readSearchState(desktop.page)).loading, { label: 'loading again' });
    const busy = await readSearchState(desktop.page);
    ok('CE-② 搜索中：输入框 aria-busy（loading 可读信号随键迁移）', busy.inputBusy === 'true', JSON.stringify(busy));
    await waitFor(async () => (await readSearchState(desktop.page)).cardText.length > 0,
      { label: 'result card again' });

    if (desktop.errors.length) throw new Error(`browser errors: ${desktop.errors.join('; ')}`);
    await desktop.close();

    // ══════════════════════════════════════════════════════════════════════
    // 手机档 390×844：同一条搜索链的手机页（`.mh-search-bar`，本批前就无提交键
    // ——截图腿用来给作者看两端同形）
    // ══════════════════════════════════════════════════════════════════════
    const mobile = await createSession(browser, {
      width: 390, height: 844, colorScheme: 'light', locale: 'zh-CN', apiStubs: API_STUBS,
      hasTouch: true, isMobile: true,
    });
    const mHits = [];
    await installSearchRoute(mobile.page, mHits);
    await mobile.boot({ config: { llm: { providers: {} }, features: {} }, messages: [] });
    await mobile.page.locator('#mobile-dock .dock-key[data-dock="contacts"]').click();
    await mobile.page.waitForFunction(() => {
      const el = document.querySelector('.mobile-page[data-page="contacts"]');
      return !!el && el.classList.contains('live');
    }, null, { timeout: 15000 });
    await settle(mobile.page, 260);
    await shotOf(mobile.page, shotsAt && join(shotsAt, 'mobile-390-empty.png'));

    const mShape = await mobile.page.evaluate(() => ({
      buttons: document.querySelectorAll('.mobile-page[data-page="contacts"] .fm-search-btn').length,
      input: !!document.querySelector('.mobile-page[data-page="contacts"] .mh-search-input'),
      aria: document.querySelector('.mobile-page[data-page="contacts"] .mh-search-input')?.getAttribute('aria-label') || '',
    }));
    ok('CE-② 手机联系人页同形：无提交键 + 输入框带可读名',
      mShape.buttons === 0 && mShape.input && mShape.aria.length > 0, JSON.stringify(mShape));

    await mobile.page.fill('.mobile-page[data-page="contacts"] .mh-search-input', 'xintongxue');
    await mobile.page.press('.mobile-page[data-page="contacts"] .mh-search-input', 'Enter');
    await waitFor(async () => mHits.length >= 1, { label: 'mobile search request' });
    ok('CE-① 手机页回车同样触发搜索', mHits[0] === 'xintongxue', `q=${JSON.stringify(mHits[0])}`);
    await shotOf(mobile.page, shotsAt && join(shotsAt, 'mobile-390-searching.png'));
    await waitFor(async () => {
      const txt = await mobile.page.evaluate(() => {
        const p = document.querySelector('.mobile-page[data-page="contacts"]');
        return p?.querySelector('.fm-result-card')?.textContent || '';
      });
      return txt.includes('新同学');
    }, { label: 'mobile result card' });
    await shotOf(mobile.page, shotsAt && join(shotsAt, 'mobile-390-results.png'));

    if (mobile.errors.length) throw new Error(`browser errors (mobile): ${mobile.errors.join('; ')}`);
    await mobile.close();

    console.log(`contacts-search-enter: ${checks} assertions passed`);
  } finally {
    await browser.close();
  }
}

main().catch((e) => {
  console.error(`contacts-search-enter: FAIL — ${e.message}`);
  process.exitCode = 1;
});
