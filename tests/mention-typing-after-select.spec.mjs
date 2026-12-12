// mention-typing-after-select.spec.mjs — `@` / `#` 补全拾取后可继续输入 + 发送后零残留 E2E
//
// 作者报障（2026-12-11 21:39 / 21:52，网页控制台 + 手机截图两张实证）：
//   ① 「我使用@和#完之后 会打不了字」；
//   ② 「现在会出现我@发送完了 但是输入框还残留的问题」（绿色气泡已发出，输入栏顶部
//      仍挂 `@Mashiro ×` 胶囊，文字区已是 placeholder）。
//
// 本 spec 把这两条钉成机器判据（修复前红、修复后绿）：
//   A  @ 补全「鼠标拾取 / 键盘 Enter / 键盘 Tab」之后：输入框仍聚焦、光标落在插入
//      文本末尾、可立即继续输入 ASCII、可立即再开下一次 `@`；
//   B  # 补全同上（已划分项目 + 只读项目，含只读徽标断言）；
//   C  Esc / 零匹配关闭弹窗后继续输入；
//   D  发送族（普通发送 + 工作中追发直投腿）之后 `@` 胶囊、补全浮层、草稿**零残留**；
//   E  根因腿：组字被夺焦打断（compositionstart 后失焦，浏览器不保证补发
//      compositionend）之后，组字标志必须清除 —— 否则此后每个键都被当组字键前置
//      短路吃掉（Esc 关不掉弹窗、Enter 再也发不出去 = 作者说的「打不了字」）。
//
// 自包含：静态 route + WS mock，零端口、不碰 :6138。
// Run: npx playwright test tests/mention-typing-after-select.spec.mjs

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
// 交付证据落在 <project>/.stand/tmp/<wt>/evidence（可被 STAND_EVIDENCE_DIR 覆盖）。
const evidenceDir = process.env.STAND_EVIDENCE_DIR
  || join(rootDir, '..', '..', 'tmp', 'task-4616-7f855b28', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

// 已划分（bot-alpha 持有 proj-alpha）+ 只读（proj-beta 属别的 Bot）+ 无归属（proj-gamma）
const PROJECTS = [
  {
    name: 'proj-alpha', workspace: 'D:\\stand\\proj-alpha', agentFile: 'AGENTS.md',
    description: 'Alpha 核心后端与网关项目。', createdAt: 1700000003000,
    device: 'DESKTOP-SPE3UDA', local: true, botIds: ['bot-alpha'], botNames: ['Mashiro'],
  },
  {
    name: 'proj-beta', workspace: 'D:\\stand\\proj-beta', agentFile: 'AGENTS.md',
    description: 'Beta 文档与知识库项目。', createdAt: 1700000002000,
    device: 'DESKTOP-SPE3UDA', local: true, botIds: ['bot-beta'], botNames: ['BetaBot'],
  },
  {
    name: 'proj-gamma', workspace: 'D:\\stand\\proj-gamma', agentFile: 'AGENTS.md',
    description: '', createdAt: 1700000001000,
    device: 'KAI', local: false, botIds: [], botNames: [],
  },
];

const BOTS = [
  {
    id: 'bot-alpha', name: 'Mashiro', intro: '代码与构建助手', sessionId: 'bot-sess-alpha',
    avatar: { color: '#10b981', pattern: [] }, isDefault: true, projectIds: ['proj-alpha'],
  },
  {
    id: 'bot-beta', name: 'BetaBot', intro: '文档助手', sessionId: 'bot-sess-beta',
    avatar: { color: '#6366f1', pattern: [] }, isDefault: false, projectIds: ['proj-beta'],
  },
];

const SESSIONS = [
  { id: 'bot-sess-alpha', name: 'Mashiro', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-alpha', lastMessageAt: 1700000006000, lastPreview: '最近消息' },
  { id: 'temp-sess-1', name: '临时对话', agentName: 'temp', sessionKind: 'temp', lastMessageAt: 1700000004000, lastPreview: '最近消息' },
];

/**
 * 起页（静态 route + WS mock）。返回 { sentFrames, pushFrame }：
 * pushFrame 供「工作中」等引擎帧注入。
 */
async function boot(page, opts = {}) {
  const mobile = opts.mobile === true;
  const configJson = opts.config || '{}';
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1280, height: 860 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'DESKTOP-SPE3UDA', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/bots') return route.fulfill({ json: { bots: BOTS } });
    if (p === '/api/projects') return route.fulfill({ json: { projects: PROJECTS, unmounted: [] } });
    if (p === '/api/friends' || p === '/api/friends/requests') return route.fulfill({ json: { friends: [], incoming: [], outgoing: [] } });
    if (p === '/api/groups') return route.fulfill({ json: [] });
    if (p === '/api/tasks' || p === '/api/todos') return route.fulfill({ json: { tasks: [] } });
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  /** @type {Array<any>} */
  const sentFrames = [];
  /** @type {null | ((obj: any) => void)} */
  let push = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: configJson, configured: true, onboarding: 'done' }));
    config();
    ws.send(JSON.stringify({ type: 'sessionList', sessions: SESSIONS, folders: [], activeId: 'bot-sess-alpha' }));
    push = (obj) => ws.send(JSON.stringify(obj));
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(String(raw));
        sentFrames.push(msg);
        if (msg.type === 'getConfig') config();
        else if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
        else if (msg.type === 'getHistory') {
          ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId || 'bot-sess-alpha', messages: [], hasMore: false, offset: 0, total: 0 }));
        } else if (msg.type === 'switchSession' && msg.sessionId) {
          ws.send(JSON.stringify({ type: 'sessionSwitched', sessionId: msg.sessionId }));
        }
      } catch { /* 非法帧忽略 */ }
    });
  });

  await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
  await expect(page.locator('#input')).toBeVisible({ timeout: 15000 });
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 10000 });
    await page.evaluate(async () => {
      const { navigateTo } = await import('/js/mobile/navController.js');
      navigateTo('chat');
    });
  }
  // 等 provider 数据面（bots / projects）到齐，弹层才有候选。
  await page.waitForFunction(() => document.querySelector('#input') !== null, null, { timeout: 10000 });
  await page.waitForTimeout(500);
  return { sentFrames, pushFrame: (obj) => push && push(obj) };
}

const input = (page) => page.locator('#input');
const dropdown = (page) => page.locator('#mention-dropdown');
const chips = (page) => page.locator('#composer-bot-chips .composer-bot-chip');

/** 清场：清值 + 聚焦 + 光标落到末尾（不依赖上一腿的残留）。 */
async function resetComposer(page, seed = '') {
  await page.evaluate((s) => {
    const el = /** @type {HTMLTextAreaElement} */ (document.getElementById('input'));
    el.focus();
    el.value = s;
    el.setSelectionRange(s.length, s.length);
    el.dispatchEvent(new Event('input', { bubbles: true }));
  }, seed);
  await page.waitForTimeout(60);
}

/** 补全拾取之后的可输入性判据：聚焦、光标在末尾、能继续打字、能再开下一次补全。 */
async function expectStillTypable(page, insertedText) {
  // ① 焦点仍在输入框（落到 body / 弹层按钮都算失败）。
  expect(await page.evaluate(() => document.activeElement && document.activeElement.id)).toBe('input');
  // ② 光标在插入内容末尾（不是 0、不是不可编辑位置）。
  const caret = await page.evaluate(() => {
    const el = /** @type {HTMLTextAreaElement} */ (document.getElementById('input'));
    return { start: el.selectionStart, end: el.selectionEnd, len: el.value.length };
  });
  expect(caret.start).toBe(insertedText.length);
  expect(caret.end).toBe(caret.len);
  // ③ 立即继续输入 ASCII。
  await page.keyboard.type('tail');
  await expect(input(page)).toHaveValue(insertedText + 'tail');
  // ④ 立即继续输入中文（中文走 composition/insertText 路径，程序化写值后仍必须落字）。
  await page.evaluate(() => {
    const el = /** @type {HTMLTextAreaElement} */ (document.getElementById('input'));
    el.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
    el.value += '中文';
    el.setSelectionRange(el.value.length, el.value.length);
    el.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
    el.dispatchEvent(new Event('input', { bubbles: true }));
  });
  await expect(input(page)).toHaveValue(insertedText + 'tail中文');
  // ⑤ 补全状态位已复位：弹层不在 on 态，且能立刻再开一次 `@`。
  await expect(dropdown(page)).not.toHaveClass(/\bon\b/);
  await page.keyboard.type(' @');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.press('Escape');
  await expect(dropdown(page)).not.toHaveClass(/\bon\b/);
}

test.use({ deviceScaleFactor: 1 });

test('A: @ 补全拾取（鼠标 / Enter / Tab）之后可以继续打字', async ({ page }) => {
  await boot(page);

  // A1 鼠标拾取
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.locator('#mention-dropdown .mention-item').first().dispatchEvent('mousedown');
  const mousePicked = await input(page).inputValue();
  expect(mousePicked.startsWith('@')).toBe(true);
  expect(mousePicked.endsWith(' ')).toBe(true);
  await expectStillTypable(page, mousePicked);
  await page.screenshot({ path: join(evidenceDir, 'A1-at-mouse-pick-typable.png') });

  // A2 键盘 Enter 拾取
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.press('Enter');
  const enterPicked = await input(page).inputValue();
  expect(enterPicked.endsWith(' ')).toBe(true);
  await expectStillTypable(page, enterPicked);

  // A3 键盘 Tab 拾取
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.press('Tab');
  const tabPicked = await input(page).inputValue();
  expect(tabPicked.endsWith(' ')).toBe(true);
  await expectStillTypable(page, tabPicked);
});

test('B: # 项目补全拾取（已划分 / 只读，鼠标与键盘）之后可以继续打字', async ({ page }) => {
  await boot(page);

  // B1 已划分项目（当前 Bot 持有的 proj-alpha）：鼠标拾取
  await resetComposer(page, '');
  await page.keyboard.type('#');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 8000 });
  const names = await dropdown(page).locator('.mention-item .mention-name').allTextContents();
  expect(names).toContain('proj-alpha');
  await dropdown(page).locator('.mention-item', { hasText: 'proj-alpha' }).first().dispatchEvent('mousedown');
  await expect(input(page)).toHaveValue('#proj-alpha ');

  await expectStillTypable(page, '#proj-alpha ');
  await page.screenshot({ path: join(evidenceDir, 'B1-hash-assigned-typable.png') });

  // B2 只读项目（proj-beta 属别的 Bot）：带只读徽标，键盘拾取后仍可打字
  await resetComposer(page, '');
  await page.keyboard.type('#proj-beta');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 8000 });
  const betaRow = dropdown(page).locator('.mention-item', { hasText: 'proj-beta' }).first();
  await expect(betaRow.locator('.mention-badge[data-mention-kind="readonly"]')).toBeVisible();
  await page.keyboard.press('Enter');
  await expect(input(page)).toHaveValue('#proj-beta ');
  await expectStillTypable(page, '#proj-beta ');
  await page.screenshot({ path: join(evidenceDir, 'B2-hash-readonly-typable.png') });
});

test('C: Esc 与零匹配关闭补全之后可以继续打字', async ({ page }) => {
  await boot(page);

  // C1 Esc 关闭
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.press('Escape');
  await expect(dropdown(page)).not.toHaveClass(/\bon\b/);
  await page.keyboard.type('hello');
  await expect(input(page)).toHaveValue('@hello');
  expect(await page.evaluate(() => document.activeElement && document.activeElement.id)).toBe('input');

  // C2 空格结束 token（零匹配形态）后继续输入
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.type(' ');
  await expect(dropdown(page)).not.toHaveClass(/\bon\b/);
  await page.keyboard.type('world');
  await expect(input(page)).toHaveValue('@ world');
});

test('D: 发送之后 @ 胶囊 / 补全浮层 / 草稿零残留（普通发送 + 工作中追发）', async ({ page }) => {
  await boot(page);

  // D1 普通发送腿
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.press('Enter');
  const pickedBot = await input(page).inputValue();
  expect(pickedBot.startsWith('@')).toBe(true);
  expect(pickedBot.endsWith(' ')).toBe(true);
  await expect(chips(page)).toHaveCount(1);
  await page.screenshot({ path: join(evidenceDir, 'D1-chip-before-send.png') });

  await page.keyboard.type('hello');
  await page.keyboard.press('Enter');
  await expect(input(page)).toHaveValue('');
  await expect(chips(page)).toHaveCount(0);
  await expect(page.locator('#composer-bot-chips')).toHaveJSProperty('childElementCount', 0);
  await expect(dropdown(page)).not.toHaveClass(/\bon\b/);
  await page.screenshot({ path: join(evidenceDir, 'D1-after-send-no-residue.png') });

  // D2 工作中追发（引擎 sessionBusy 在场 ⇒ busy 直投腿），同一批清空判据
  await page.waitForFunction(() => document.querySelector('#input').value === '');
  // 上一次发送的 300ms isSending 防抖窗口过去，并确认会话确实处于 busy 态
  // （busy 直投腿 = 作者截图里「工作中」的那条腿）。
  await page.waitForTimeout(450);
  const busy = await page.evaluate(async () => {
    const st = (await import('/js/state.js')).default;
    return { busy: st.busySessionIds?.has?.(st.activeSessionId) === true, sid: st.activeSessionId };
  });
  expect(busy.busy).toBe(true);
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.press('Enter');
  await expect(chips(page)).toHaveCount(1);
  await page.keyboard.type('追发一句话');
  await page.keyboard.press('Enter');
  // 追发无二次防抖窗口：同 tick 内必须清空（该腿 = dispatchQueuedItemNow + 清空）。
  await page.waitForTimeout(200);
  await expect(input(page)).toHaveValue('');
  await expect(chips(page)).toHaveCount(0);
  await expect(page.locator('#composer-bot-chips')).toHaveJSProperty('childElementCount', 0);
  await expect(page.locator('#composer-bot-chips')).not.toHaveAttribute('data-render-key', /.*/);
  await expect(dropdown(page)).not.toHaveClass(/\bon\b/);

  // 内部状态也清了：该会话草稿槽位无残留
  const draft = await page.evaluate(async () => {
    const mod = await import('/js/state.js');
    const st = mod.default;
    const sid = st.activeSessionId;
    return { sid, draft: st.sessionInputDrafts?.[sid] ?? null };
  });
  expect(draft.draft).toBeNull();
  await page.screenshot({ path: join(evidenceDir, 'D2-busy-send-no-residue.png') });

  // 清空后立即可继续输入并再次出现胶囊（没有把输入框/胶囊区锁死）
  await page.keyboard.type('again');
  await expect(input(page)).toHaveValue('again');
});

test('G: 手机层 + 队列模式（console.inputMode=queue）工作中发送后同样零残留', async ({ page }) => {
  await boot(page, { mobile: true, config: JSON.stringify({ console: { inputMode: 'queue' } }) });

  // 首发：让会话进入 busy（工作中有排队腿 = 队列模式）。
  await resetComposer(page, '');
  await page.keyboard.type('first');
  await page.keyboard.press('Enter');
  await expect(input(page)).toHaveValue('');
  await page.waitForTimeout(450);

  // 工作中带 @ 胶囊追发 → 入队腿清空
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.press('Enter');
  await expect(chips(page)).toHaveCount(1);
  await page.keyboard.type('queued');
  await page.keyboard.press('Enter');
  await page.waitForTimeout(200);

  await expect(input(page)).toHaveValue('');
  await expect(chips(page)).toHaveCount(0);
  await expect(page.locator('#composer-bot-chips')).toHaveJSProperty('childElementCount', 0);
  await expect(dropdown(page)).not.toHaveClass(/\bon\b/);
  await page.screenshot({ path: join(evidenceDir, 'G-mobile-queue-no-residue.png') });

  // 队列项在场（真入队了，不是静默丢弃）
  const qlen = await page.evaluate(async () => {
    const st = (await import('/js/state.js')).default;
    const sid = st.activeSessionId;
    return (st.messageQueue?.[sid] || []).length;
  });
  expect(qlen).toBeGreaterThan(0);
});

test('F: 真实 IME 组字期拾取（CDP 组字 → 点击候选）之后焦点/组字标志/输入全部复位', async ({ page }) => {
  await boot(page);
  const cdp = await page.context().newCDPSession(page);

  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  // 真实 IME 组字（不是手搓事件）：作者的中文输入法路径。
  await cdp.send('Input.imeSetComposition', { text: 'ma', selectionStart: 2, selectionEnd: 2 });
  await expect.poll(() => page.evaluate(() => document.getElementById('input').dataset.imeComposing || '')).toBe('1');
  await page.screenshot({ path: join(evidenceDir, 'F1-ime-composing.png') });

  await dropdown(page).locator('.mention-item').first().dispatchEvent('mousedown');
  await page.waitForTimeout(200);

  // 组字被拾取腿的 blur 打断后，标志必须已清（修复前可能永久停在 '1'）。
  expect(await page.evaluate(() => document.getElementById('input').dataset.imeComposing || '')).toBe('');
  expect(await page.evaluate(() => document.activeElement && document.activeElement.id)).toBe('input');
  const picked = await input(page).inputValue();
  expect(picked.endsWith(' ')).toBe(true);

  // 拾取后照常打中文、照常回车发送（组字标志滞留时两者都会被吞）。
  await page.keyboard.type('ok');
  await expect(input(page)).toHaveValue(picked + 'ok');
  await page.keyboard.press('Enter');
  await expect(input(page)).toHaveValue('');
  await expect(chips(page)).toHaveCount(0);
  await page.screenshot({ path: join(evidenceDir, 'F2-after-ime-pick-send.png') });
});

test('E: 根因腿 — 组字被夺焦打断后组字标志必须清除（否则此后按键全被吞）', async ({ page }) => {
  await boot(page);
  await resetComposer(page, '');

  // 模拟「组字过程中被夺焦打断」：compositionstart 之后失焦，浏览器不保证补发
  // compositionend（@ / # 补全的鼠标拾取腿正是 blur → focus，见 tokenComplete.pickToken）。
  const stuck = await page.evaluate(async () => {
    const el = /** @type {HTMLTextAreaElement} */ (document.getElementById('input'));
    el.focus();
    el.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
    const during = el.dataset.imeComposing || '';
    el.blur();
    document.body.focus();
    await new Promise((r) => setTimeout(r, 120));
    return { during, after: el.dataset.imeComposing || '' };
  });
  expect(stuck.during).toBe('1');
  // 失败点（修复前）：'1' —— 标志永久滞留 ⇒ 每个物理键都被当组字键前置短路。
  expect(stuck.after).toBe('');

  // ② 该形态之后 Esc 仍能关掉补全浮层、Enter 仍能发送（组字键吃掉一切的现场判据）。
  await resetComposer(page, '');
  await page.keyboard.type('@');
  await expect(dropdown(page)).toHaveClass(/on/, { timeout: 5000 });
  await page.keyboard.press('Escape');
  await expect(dropdown(page)).not.toHaveClass(/\bon\b/);

  await resetComposer(page, 'hello');
  await page.keyboard.press('Enter');
  await expect(input(page)).toHaveValue('');
  await expect(page.locator('.row.user').last()).toContainText('hello');
  await page.screenshot({ path: join(evidenceDir, 'E-interrupted-composition.png') });
});
