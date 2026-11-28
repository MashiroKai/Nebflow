// agent-cancel-confirm.spec.mjs — 人工取消后台智能体的确认闸（误取消 #3270 事故批）
//
// 依据（作者令 2026-11-28，逐字要点）：「误取消了后台智能体 …… 取消后台智能体一定要
// 弹窗确认」；修复范围 = 桌面/移动控制台**所有人工**取消入口（含面板快捷入口），复用
// 产品既有确认弹窗与共同取消入口，明示目标名称与取消后果；默认焦点 = 保留/返回；
// Esc / 返回 / 关闭 / 失焦不得发送取消；仅显式二次确认后**恰一次**、且绑定**原目标**；
// 目标结束/消失 ⇒ 无害退出。后台**命令**取消与程序化 API 语义不动。
//
// 断言面（每条都是机械读数：WS 帧计数 + DOM 态，不做「看起来像」判断）：
//   C1 桌面弹窗停止钮：首击只开确认窗（零 cancelAgent 帧），弹窗带目标名 + 后果文案，
//      默认焦点 = 保留键；Esc / 保留键 / 遮罩点击三条关闭路径**零请求**。
//   C2 桌面弹窗停止钮：显式确认 ⇒ **恰一**帧，sessionId = 原目标；弹窗随即关闭。
//   C3 切换目标不误杀 + 悬空账本：A 的确认窗被 Esc 关掉后再确认 B ⇒ 只有 B 收帧；
//      且此时一个**无关**的删除会话弹窗点确认，绝不补发 A 的 cancelAgent
//      （hideModals 清空待确认账本）。
//   C4 目标已终结/消失 ⇒ 无害退出：不弹窗、不发帧（confirmStopSession 返回 false）。
//   C5 移动层（375）：悬浮终止钮同一族——首击零请求、手机返回键（.mfs-back）与遮罩
//      零请求、确认恰一帧且席标原目标。
//   C6 面板快捷入口（运行中行删除 = 停止 + 移出面板）：先确认；Esc ⇒ 零帧且行仍在；
//      确认 ⇒ 恰一帧 + 行离场。
//
// 数据面 = WS 帧直种 + 真 DOM；零后端、零 sbt、不碰任何在飞智能体（全部为 mock 会话）。
// Run: npx playwright test tests/agent-cancel-confirm.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = process.env.AGENT_CANCEL_WEB_ROOT
  ? resolve(process.env.AGENT_CANCEL_WEB_ROOT)
  : join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const ROOT_SID = 'confirm-root-session';
const SID_A = 'delegate-confirm-a';
const SID_B = 'delegate-confirm-b';
const NAME_A = '巡检智能体甲';
const NAME_B = '巡检智能体乙';

/** 本用例收到的 WS 帧（node 侧记录：routeWebSocket 处理器跑在 node 上下文）。 */
let sentFrames = [];

/** 运行中的后台 agent 行/弹窗（面板与本 spec 的既有夹具同构）。 */
function agentStart(sessionId, over = {}) {
  return {
    type: 'agentStart', sessionId: ROOT_SID, rootSessionId: ROOT_SID,
    agentId: sessionId, nodeSessionId: sessionId,
    name: sessionId, taskDescription: '', ...over,
  };
}

const cancelFrames = () => sentFrames.filter((f) => f.type === 'cancelAgent');

async function bootApp(page, { viewport } = {}) {
  sentFrames = [];
  if (viewport) await page.setViewportSize(viewport);
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      const body = readFileSync(file);
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }],
      folders: [], activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      sentFrames.push(msg); // 客户端 → 服务端的全部帧（断言面）
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
      else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], hasMore: false, offset: 0 }));
      } else if (msg.type === 'getActiveAgents') {
        ws.send(JSON.stringify({ type: 'activeAgents', agents: [] }));
      } else if (msg.type === 'cancelAgent') {
        // 真实后端回帧：结算停止腿（clear 1.5s 回落 interrupt 的定时器 ⇒ 帧面干净）。
        ws.send(JSON.stringify({ type: 'cancelAgentResult', ok: true, sessionId: msg.sessionId }));
      }
    });
  });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

/** 走真实 ws.js 分发路径注入一帧（与后端广播等价）。 */
function inject(page, obj) {
  return page.evaluate(async (o) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify(o) });
  }, obj);
}

/** 打开后台 agent 弹窗并让它进入 running（停止钮可见）。 */
async function openRunningPopup(page, sid, name) {
  await page.evaluate(async ([s, n]) => {
    const m = await import('/js/bgAgentPopup.js');
    m.openStepPopup(s, n, '巡检任务');
  }, [sid, name]);
  await inject(page, agentStart(sid, { name }));
  await page.waitForSelector('.flow-agent-overlay .fa-mgmt-stop', { state: 'visible', timeout: 8000 });
}

const dialogOpen = (page) => page.evaluate(() => {
  const ov = document.getElementById('modal-overlay');
  const box = document.getElementById('delete-box');
  return !!ov && ov.classList.contains('on') && !!box && box.style.display !== 'none';
});

const dialogText = (page) => page.evaluate(() => ({
  title: (document.getElementById('delete-title') || {}).textContent || '',
  msg: (document.getElementById('delete-msg') || {}).textContent || '',
  confirm: (document.getElementById('delete-confirm') || {}).textContent || '',
  keep: (document.getElementById('delete-cancel') || {}).textContent || '',
  focused: (document.activeElement && document.activeElement.id) || '',
}));

async function openPanel(page) {
  await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
  await page.click('#bgagent-indicator');
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
}

/** 面板若被上一步的 Esc（面板自身的关闭键）收起，重新打开——行是否还在由断言单独判。 */
async function ensurePanelOpen(page) {
  const open = await page.evaluate(() => {
    const d = document.getElementById('bg-dropdown');
    return !!d && !d.classList.contains('hidden');
  });
  if (!open) await openPanel(page);
}

/** 遮罩关闭（手机层点击点可能落在卡片上，故直接向遮罩派发一次点击：
 *  modal.js 的判据是 e.target === overlay，语义与真人点遮罩空白处一致）。 */
function dismissByOverlay(page) {
  return page.evaluate(() => {
    const ov = document.getElementById('modal-overlay');
    ov.dispatchEvent(new MouseEvent('click', { bubbles: true }));
  });
}

// ── C1 桌面弹窗停止钮：首击零请求 + 三条关闭路径零请求 ────────────────────
test('C1 桌面弹窗停止钮：首击只开确认窗（目标名 + 后果），默认焦点=保留；Esc/保留/遮罩零请求', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page);
  await openRunningPopup(page, SID_A, NAME_A);

  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(150);
  expect(await dialogOpen(page), '停止钮必须只开确认窗').toBe(true);
  const txt = await dialogText(page);
  expect(txt.title.length, '确认窗必须有标题').toBeGreaterThan(0);
  expect(txt.msg, '必须写明目标名称').toContain(NAME_A);
  expect(txt.msg.length, '必须写明取消后果').toBeGreaterThan(NAME_A.length + 8);
  expect(txt.confirm, '确认键文案不得与「取消对话框」混淆').not.toContain('取消');
  expect(txt.keep, '保留键文案').toBeTruthy();
  expect(txt.focused, '默认焦点必须是保留/返回键').toBe('delete-cancel');
  expect(cancelFrames(), '首击不得发帧').toHaveLength(0);

  // ① Esc
  await page.keyboard.press('Escape');
  await page.waitForTimeout(100);
  expect(await dialogOpen(page), 'Esc 应关闭弹窗').toBe(false);
  expect(cancelFrames(), 'Esc 不得发帧').toHaveLength(0);

  // ② 保留键
  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(100);
  await page.click('#delete-cancel');
  await page.waitForTimeout(100);
  expect(await dialogOpen(page)).toBe(false);
  expect(cancelFrames(), '保留键不得发帧').toHaveLength(0);

  // ③ 遮罩点击
  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(100);
  await page.click('#modal-overlay', { position: { x: 4, y: 4 } });
  await page.waitForTimeout(100);
  expect(await dialogOpen(page)).toBe(false);
  expect(cancelFrames(), '遮罩关闭不得发帧').toHaveLength(0);

  expect(errors).toEqual([]);
});

// ── C2 桌面：显式确认 ⇒ 恰一次且绑原目标 ────────────────────────────────
test('C2 桌面弹窗停止钮：显式确认恰一帧且 sessionId=原目标；确认后弹窗关闭', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page);
  await openRunningPopup(page, SID_A, NAME_A);

  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(100);
  await page.click('#delete-confirm');
  await page.waitForTimeout(200);

  const frames = cancelFrames();
  expect(frames, '确认后必须恰发一帧').toHaveLength(1);
  expect(frames[0].sessionId).toBe(SID_A);
  expect(await dialogOpen(page), '确认后弹窗关闭').toBe(false);

  // 再点一次确认（弹窗已关）：绝不补发第二帧。弹窗隐去后真人点不到，
  // 故直接派发一次点击——测的是「回调已在确认时被清账、不会二次执行」。
  await page.evaluate(() => document.getElementById('delete-confirm').click());
  await page.waitForTimeout(100);
  expect(cancelFrames(), '重复点确认不得二次发送').toHaveLength(1);
  expect(errors).toEqual([]);
});

// ── C3 切换目标不误杀 + 悬空账本 ────────────────────────────────────────
test('C3 A 关窗后确认 B 只杀 B；随后无关的删除会话确认绝不补发 A 的取消', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page);

  // A：开窗 → Esc（放弃）
  await openRunningPopup(page, SID_A, NAME_A);
  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(100);
  await page.keyboard.press('Escape');
  await page.waitForTimeout(100);
  expect(cancelFrames()).toHaveLength(0);

  // 悬空账本探针：一个**无关**的删除会话弹窗点确认——修前会补发 A 的 cancelAgent。
  await page.evaluate(() => {
    const m = window.__showDeleteModal;
    if (m) m('delegate-some-other', '另一次会话');
  });
  await page.waitForTimeout(100);
  await page.click('#delete-confirm');
  await page.waitForTimeout(150);
  expect(cancelFrames(), '无关确认不得补发上一次的取消').toHaveLength(0);
  expect(sentFrames.filter((f) => f.type === 'deleteSession').map((f) => f.sessionId))
    .toEqual(['delegate-some-other']);

  // B：开窗 → 确认（只杀 B）
  await openRunningPopup(page, SID_B, NAME_B);
  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(100);
  const txt = await dialogText(page);
  expect(txt.msg, 'B 的确认窗必须写 B 的名字（不得残留 A）').toContain(NAME_B);
  await page.click('#delete-confirm');
  await page.waitForTimeout(200);
  const frames = cancelFrames();
  expect(frames, '只应有 B 的一帧').toHaveLength(1);
  expect(frames[0].sessionId, '不得误杀 A').toBe(SID_B);
  expect(errors).toEqual([]);
});

// ── C4 目标已终结/消失 ⇒ 无害退出 ──────────────────────────────────────
test('C4 目标已终结：不弹窗不发帧（无害退出），并返回 false', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page);

  const res = await page.evaluate(async () => {
    const m = await import('/js/managePanel.js');
    const out = {};
    out.stopped = m.confirmStopSession({ sessionId: 'delegate-already-done', status: 'stopped' });
    out.done = m.confirmStopSession({ sessionId: 'delegate-already-done', status: 'done' });
    out.noId = m.confirmStopSession({ sessionId: '' });
    // statusOf 动态读数：弹窗开着时目标自己结束 ⇒ 确认无害退出（不补发无效取消）。
    const box = document.getElementById('delete-box');
    out.aliveGating = m.confirmStopSession({ sessionId: 'delegate-live-x', statusOf: () => 'running' });
    out.boxShown = !!box && box.style.display !== 'none';
    return out;
  });
  expect(res.stopped, 'stopped 目标 = 无害退出').toBe(false);
  expect(res.done, 'done 目标 = 无害退出').toBe(false);
  expect(res.noId, '无 id = 无害退出').toBe(false);
  expect(res.aliveGating, '活目标必须开确认窗').toBe(true);
  expect(res.boxShown).toBe(true);
  expect(await dialogOpen(page), 'C4 的空转调用只开过活目标那一次窗').toBe(true);
  expect(cancelFrames(), '未确认 ⇒ 零帧').toHaveLength(0);
  expect(errors).toEqual([]);
});

// ── C5 移动层入口（悬浮终止钮）─────────────────────────────────────────
test('C5 移动层 375：悬浮终止钮首击零请求、返回键/遮罩零请求、确认恰一帧绑原目标', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page, { viewport: { width: 375, height: 812 } });
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 8000 });
  await openRunningPopup(page, SID_A, NAME_A);

  const fab = page.locator('.bgagent-stop-fab');
  await expect(fab).toBeVisible();

  // ① 首击
  await fab.click();
  await page.waitForTimeout(150);
  expect(await dialogOpen(page), '悬浮终止钮首击只开确认窗').toBe(true);
  expect((await dialogText(page)).msg).toContain(NAME_A);
  expect(cancelFrames()).toHaveLength(0);

  // ② 手机返回键（弹窗左上 .mfs-back）
  const back = page.locator('#modal-overlay > .mfs-back');
  await expect(back).toBeVisible();
  await back.click();
  await page.waitForTimeout(150);
  expect(await dialogOpen(page), '返回键应关闭确认窗').toBe(false);
  expect(cancelFrames(), '返回键不得发帧').toHaveLength(0);

  // ③ 遮罩关闭
  await fab.click();
  await page.waitForTimeout(100);
  expect(await dialogOpen(page)).toBe(true);
  await dismissByOverlay(page);
  await page.waitForTimeout(120);
  expect(await dialogOpen(page), '遮罩应关闭确认窗').toBe(false);
  expect(cancelFrames(), '遮罩关闭不得发帧').toHaveLength(0);

  // ④ 确认
  await fab.click();
  await page.waitForTimeout(100);
  await page.click('#delete-confirm');
  await page.waitForTimeout(200);
  const frames = cancelFrames();
  expect(frames, '移动确认恰一帧').toHaveLength(1);
  expect(frames[0].sessionId).toBe(SID_A);
  expect(errors).toEqual([]);
});

// ── C6 面板快捷入口（删除运行中行 = 停止 + 移出面板）────────────────────
test('C6 面板运行中行删除：先确认；Esc 零帧且行仍在；确认恰一帧 + 行离场', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page);

  await inject(page, agentStart(SID_A));
  await inject(page, agentStart(SID_B));
  await openPanel(page);
  const rowA = page.locator(`#bg-dropdown .bg-task-row:has([data-bg-row-clear="${SID_A}"])`);
  await expect(rowA).toHaveCount(1);
  const rowName = await rowA.locator('.bg-task-name').first().textContent();

  // ① 首次点击 → 确认窗（行仍在）
  await rowA.locator(`[data-bg-row-clear="${SID_A}"]`).click();
  await page.waitForTimeout(150);
  expect(await dialogOpen(page), '面板运行行删除必须先确认').toBe(true);
  expect((await dialogText(page)).msg, '确认窗要写行名').toContain(String(rowName || '').trim());
  expect(cancelFrames()).toHaveLength(0);

  // ② Esc → 零帧且行还在（Esc 同时收起面板本身的关闭键：这是面板既有行为，
  //    重新打开面板后行必须仍在 = 没有被这一步删掉）
  await page.keyboard.press('Escape');
  await page.waitForTimeout(150);
  expect(await dialogOpen(page)).toBe(false);
  expect(cancelFrames(), 'Esc 不得发帧').toHaveLength(0);
  await ensurePanelOpen(page);
  await expect(page.locator(`#bg-dropdown .bg-task-row:has([data-bg-row-clear="${SID_A}"])`)).toHaveCount(1);

  // ③ 再点 + 确认 → 恰一帧 + 只移该行
  await ensurePanelOpen(page);
  await page.locator(`#bg-dropdown .bg-task-row:has([data-bg-row-clear="${SID_A}"]) [data-bg-row-clear="${SID_A}"]`).click();
  await page.waitForTimeout(100);
  await page.click('#delete-confirm');
  await page.waitForTimeout(250);
  const frames = cancelFrames();
  expect(frames, '面板确认恰一帧').toHaveLength(1);
  expect(frames[0].sessionId).toBe(SID_A);
  await expect(page.locator(`#bg-dropdown .bg-task-row:has([data-bg-row-clear="${SID_A}"])`)).toHaveCount(0);
  await expect(page.locator(`#bg-dropdown .bg-task-row:has([data-bg-row-clear="${SID_B}"])`)).toHaveCount(1);
  expect(errors).toEqual([]);
});

// ── C7 确认宿缺失（引用为 null / 元素游离出文档）⇒ 失败关闭：零取消 + 可见提示 ──
// 续验 #3297：旧码在「无确认宿」时**直发** cancelAgent（等于没问就取消），违反作者令；
// 宿主被摘出文档时旧码又会写出一个「屏幕上不存在的确认窗」（假弹过）。两种形态都必须
// 失败关闭：问不到人 ⇒ 一帧都不发；但必须给可见提示，且这一下不能把按钮变死键。
test('C7 确认宿缺失（引用为 null 与元素游离两形态）：零取消请求 + 可见提示；恢复后正常确认恰一帧绑原目标', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page);
  await openRunningPopup(page, SID_A, NAME_A);
  const hintText = () => page.evaluate(() => Array.from(
    document.querySelectorAll('.nebflow-toast .nebflow-toast-msg')).map((e) => e.textContent).join(' | '));

  // 形态①：确认宿引用为 null（极早期 DOM 缺失 = 旧码直发的分支）。
  await page.evaluate(async () => {
    const s = (await import('/js/state.js')).default;
    window.__deleteBoxRef = s.dom.deleteBox;
    s.dom.deleteBox = null;
  });
  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(200);
  expect(cancelFrames(), '宿主引用为 null ⇒ 零取消请求（旧码在这里直发）').toHaveLength(0);
  expect(await dialogOpen(page), '没有宿主就不该有可见确认窗').toBe(false);
  expect(await hintText(), '必须给可见提示：什么都没取消').toContain('未发送停止指令');
  expect(errors, '失败关闭不得把异常抛给页面').toEqual([]);

  // 形态②：元素还在但已游离出文档（旧码往游离元素写字 = 假弹窗）。
  await page.evaluate(async () => {
    const s = (await import('/js/state.js')).default;
    s.dom.deleteBox = window.__deleteBoxRef;
    // 还原要按**原位**插回（#delete-box 住在遮罩层内；appendChild 到 body 会被遮罩挡住点击）。
    window.__deleteBoxParent = window.__deleteBoxRef.parentNode;
    window.__deleteBoxNext = window.__deleteBoxRef.nextSibling;
    window.__deleteBoxRef.remove();
    // 上一段的提示已经看过，清掉以免下文误读。
    document.querySelectorAll('.nebflow-toast').forEach((t) => t.remove());
  });
  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(200);
  expect(cancelFrames(), '宿主游离 ⇒ 零取消请求').toHaveLength(0);
  expect(await dialogOpen(page), '游离宿主画不出窗，不得算「弹过」').toBe(false);
  expect(await hintText(), '必须给可见提示').toContain('未发送停止指令');
  expect(errors).toEqual([]);

  // 宿主恢复：确认闸必须还是活的（不是死键），确认后恰一帧且绑原目标。
  await page.evaluate(() => window.__deleteBoxParent
    .insertBefore(window.__deleteBoxRef, window.__deleteBoxNext));
  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(150);
  expect(await dialogOpen(page), '宿主恢复后必须能正常开窗').toBe(true);
  await page.click('#delete-confirm');
  await page.waitForTimeout(200);
  const frames = cancelFrames();
  expect(frames, '恢复后确认恰一帧').toHaveLength(1);
  expect(frames[0].sessionId).toBe(SID_A);
  expect(errors).toEqual([]);
});

// ── C8 打开途中抛错 ⇒ 失败关闭：零取消 + 提示 + 账本已摘（不补发）────────────
// 抛点故意选在「账本已挂上之后」（遮罩 on 这一步）：若失败关闭不摘账，
// 下一个无关弹窗点确认就会把这次取消补发出去——同一族跨目标误取消。
test('C8 打开途中抛错：零取消请求 + 可见提示；不挂账（无关确认不补发），事后正常确认恰一帧', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page);
  await openRunningPopup(page, SID_A, NAME_A);

  await page.evaluate(() => {
    const ov = document.getElementById('modal-overlay');
    ov.classList.add = () => { throw new Error('overlay-broken'); }; // 只坏这一下
  });

  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(200);
  expect(await dialogOpen(page), '抛错后没有确认窗').toBe(false);
  expect(cancelFrames(), '打开失败 ⇒ 零取消请求').toHaveLength(0);
  const hint = await page.evaluate(() => Array.from(
    document.querySelectorAll('.nebflow-toast .nebflow-toast-msg')).map((e) => e.textContent).join(' | '));
  expect(hint, '必须给可见提示').toContain('未发送停止指令');
  expect(errors, '抛错必须被确认闸吃掉，页面无未捕获错误').toEqual([]);

  // 恢复遮罩（删掉实例上的坏方法 ⇒ 回到原型实现）。
  await page.evaluate(() => { delete document.getElementById('modal-overlay').classList.add; });

  // 悬空账本探针：一个**无关**的删除会话确认，绝不能补发 A 的取消。
  await page.evaluate(() => window.__showDeleteModal('delegate-unrelated', '另一次会话'));
  await page.waitForTimeout(100);
  await page.click('#delete-confirm');
  await page.waitForTimeout(150);
  expect(cancelFrames(), '无关确认不得补发失败的这次取消').toHaveLength(0);

  // 正常确认仍恰一帧、且绑原目标。
  await page.click('.flow-agent-overlay .fa-mgmt-stop');
  await page.waitForTimeout(150);
  expect(await dialogOpen(page), '恢复后正常开窗').toBe(true);
  await page.click('#delete-confirm');
  await page.waitForTimeout(200);
  const frames = cancelFrames();
  expect(frames, '事后确认恰一帧').toHaveLength(1);
  expect(frames[0].sessionId).toBe(SID_A);
  expect(errors).toEqual([]);
});

// ── C9 面板运行行 + 确认宿缺失 ⇒ 零取消、行留着（不得「移走了却还在跑」）──────
test('C9 面板运行行：确认宿缺失 ⇒ 零取消 + 行仍在 + 可见提示', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await bootApp(page);
  await inject(page, agentStart(SID_A));
  await openPanel(page);
  const rowSel = `#bg-dropdown .bg-task-row:has([data-bg-row-clear="${SID_A}"])`;
  await expect(page.locator(rowSel)).toHaveCount(1);

  await page.evaluate(() => {
    const b = document.getElementById('delete-box');
    window.__detachedDeleteBox = b;
    window.__detachedParent = b.parentNode;
    window.__detachedNext = b.nextSibling;
    b.remove();
  });

  await page.locator(`${rowSel} [data-bg-row-clear="${SID_A}"]`).click();
  await page.waitForTimeout(250);
  expect(cancelFrames(), '宿主缺失 ⇒ 零取消请求').toHaveLength(0);
  const hint = await page.evaluate(() => Array.from(
    document.querySelectorAll('.nebflow-toast .nebflow-toast-msg')).map((e) => e.textContent).join(' | '));
  expect(hint, '必须给可见提示').toContain('未发送停止指令');
  await ensurePanelOpen(page);
  await expect(page.locator(rowSel), '行必须留着（不能移走了却还在跑）').toHaveCount(1);

  // 宿主恢复后同一行仍能正常确认（行没被这一步弄坏）。
  await page.evaluate(() => window.__detachedParent
    .insertBefore(window.__detachedDeleteBox, window.__detachedNext));
  await page.locator(`${rowSel} [data-bg-row-clear="${SID_A}"]`).click();
  await page.waitForTimeout(150);
  expect(await dialogOpen(page), '恢复后必须能开确认窗').toBe(true);
  await page.click('#delete-confirm');
  await page.waitForTimeout(250);
  const frames = cancelFrames();
  expect(frames, '恢复后确认恰一帧').toHaveLength(1);
  expect(frames[0].sessionId).toBe(SID_A);
  await expect(page.locator(rowSel)).toHaveCount(0);
  expect(errors).toEqual([]);
});
