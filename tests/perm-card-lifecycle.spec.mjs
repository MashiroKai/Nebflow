// perm-card-lifecycle.spec.mjs — 权限卡生命周期批（#3619，2026-12-01）E2E。
//
// 作者现场（07:26 手机截图）：01:18 引擎已超时撤回（caller-withdrew）的权限卡，
// 手机端 07:26 仍显示可点「允许／拒绝」——错过那一帧的端（后台挂起 / WS 半开）
// 卡面永久停在可操作态；重载后 AskPermission 历史行无 requestId 无从寻址。
//
// 四条验收（续令 2026-12-01 09:02）+ 旧后端不劣化线：
//   T1 错过 caller-withdrew 帧的端：快照重放（权威集不含该 rid）⇒ 卡锁终态
//      「-> 已超时关闭，未执行」，点死卡零出站帧 + 明确 toast + 行不摘
//   T2 死卡点击明确反馈（拒绝腿同闸：不发帧、锁卡、toast）
//   T3 重载后历史行可寻址：askPermission 行带 requestId ⇒ data-request-id 在场 +
//      超时终态行（同 input isError=true tool 行为证据）；批准行不带超时行；旧行无 rid 不贴标
//   T4 迟到答复仍可达：活卡（rid 在权威集）作答照常出帧（回归闸，两树同绿）
//   T5 旧后端不劣化：快照无 covers 键（旧引擎不快照 Permission）⇒ 活权限卡不被
//      清扫/误锁——行为与现状逐字节一致（守卫钉，两树同绿）
//
// 手机面同码路径：viewport 375×812（作者现场同款）——卡片渲染/判据/闸门无分设备
// 代码路径（单一 renderPermissionPrompt + showOptions + askPending 判据面）。
// 录屏：video on，落 NB_PERM_EVIDENCE（默认 .nebflow/evidence/permcard-lifecycle）。
//
// 跑法：
//   node <repo>/node_modules/@playwright/test/cli.js test tests/perm-card-lifecycle.spec.mjs
// 红腿（对修复前树；never checkout main）：
//   mkdir -p /tmp/nb-permcard-base
//   git -C <repo> archive <base-sha> src/main/resources/web | tar -x -C /tmp/nb-permcard-base
//   NB_UX_ROOT=/tmp/nb-permcard-base PIN_EXPECT=red node ... test tests/perm-card-lifecycle.spec.mjs
import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const REPO_ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const HARNESS_PATH = '/tests/fixtures/perm-card-lifecycle/harness.html';
const HARNESS_FILE = path.join(REPO_ROOT, HARNESS_PATH.replace(/^\//, ''));
// 被测树 = NB_UX_ROOT（红腿基线树）或本 worktree（绿腿）。
const SERVE_ROOT = process.env.NB_UX_ROOT || REPO_ROOT;
const RED = process.env.PIN_EXPECT === 'red';
const EVID = process.env.NB_PERM_EVIDENCE ||
  path.join(REPO_ROOT, '.nebflow', 'evidence', 'perm-card-lifecycle');
/** 新面钉：绿腿要求新行为在场；红腿（PIN_EXPECT=red）要求缺陷在场。 */
function pinNewFace(holds, desc) {
  if (RED) expect(holds, `红腿要求缺陷在场：${desc}`).toBe(false);
  else expect(holds, `绿腿要求新行为在场：${desc}`).toBe(true);
}
/** 守卫钉：两棵树上都必须成立。 */
function pinGuard(holds, desc) {
  expect(holds, `守卫钉（${RED ? '红腿' : '绿腿'}）：${desc}`).toBe(true);
}
let port;
let srv;
function freePort() {
  return new Promise((resolve, reject) => {
    const s = net.createServer();
    s.listen(0, '127.0.0.1', () => { const p = s.address().port; s.close(() => resolve(p)); });
    s.on('error', reject);
  });
}
function startStaticServer(p, dir) {
  const MIME = {
    '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
    '.mjs': 'text/javascript; charset=utf-8', '.json': 'application/json',
    '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.webm': 'video/webm',
  };
  const s = http.createServer((req, res) => {
    let u = decodeURIComponent(new URL(req.url, 'http://127.0.0.1').pathname);
    if (u.endsWith('/')) u += 'index.html';
    const file = path.join(dir, u);
    if (!file.startsWith(dir)) { res.writeHead(403); res.end(); return; }
    try {
      const b = fs.readFileSync(file);
      res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.')).toLowerCase()] || 'application/octet-stream' });
      res.end(b);
    } catch { res.writeHead(404); res.end('not found'); }
  });
  s.listen(p, '127.0.0.1');
  return s;
}
test.beforeAll(async () => {
  // 红腿自举（tool-card-leak-on-reload 同款）：基线树只导出 src/main/resources/web
  // ⇒ 把本树的 harness 覆盖复制过去（覆盖 = /tmp 陈年副本不会静默失效）。
  const serveHarness = path.join(SERVE_ROOT, HARNESS_PATH.replace(/^\//, ''));
  if (path.resolve(serveHarness) !== path.resolve(HARNESS_FILE)) {
    fs.mkdirSync(path.dirname(serveHarness), { recursive: true });
    fs.copyFileSync(HARNESS_FILE, serveHarness);
  }
  expect(fs.existsSync(serveHarness)).toBe(true);
  port = await freePort();
  srv = startStaticServer(port, path.resolve(SERVE_ROOT));
  expect(port).not.toBe(8080); // host discipline: never touch the host port
  expect(port).not.toBe(6138);
});
test.afterAll(async () => {
  if (srv) await new Promise(r => srv.close(r));
});
// 手机面（作者 07:26 现场同款 viewport）+ 每条用例录屏。
test.use({
  viewport: { width: 375, height: 812 },
  locale: 'zh-CN',
  video: { mode: 'on', size: { width: 375, height: 812 } },
});
const VIDEO_TMP = path.join(REPO_ROOT, 'test-results', 'perm-card-videos');
async function newPage(browser) {
  const context = await browser.newContext({
    viewport: { width: 375, height: 812 },
    locale: 'zh-CN',
    recordVideo: { dir: VIDEO_TMP, size: { width: 375, height: 812 } },
  });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err.message));
  await page.goto(`http://127.0.0.1:${port}${HARNESS_PATH}`);
  await page.waitForFunction(() => window.__ready === true, null, { timeout: 20000 });
  return { context, page, pageErrors };
}
const PERM_MSG = (rid, extra = {}) => ({
  type: 'askPermission',
  requestId: rid,
  sessionId: 'harness-session',
  toolName: 'Bash',
  summary: 'ls -la',
  input: 'ls -la',
  dangerLevel: 2,
  sourceAgent: 'delegate-stand',
  sourceSession: 'delegate-stand-ab12',
  ...extra,
});
// 快照里「别处还挂着一张 askUser」的常驻条目（真实新引擎快照形态 + covers 键；
// 快照帧全部带 replayed/replaces 标 = renderPending 深合并的既有形态）。
const NEW_COVERS = ['askUser', 'mcpPermission', 'askPermission'];
const SNAPSHOT_WITH = (entries, covers = NEW_COVERS) => ([
  { type: 'askUser', requestId: 'ask-other', sessionId: 'sess-2', agentName: 'Nebula', items: [{ question: '另一会话的问题?' }] },
  ...entries,
]).map(m => ({ ...m, replayed: true, replaces: true }));
async function saveVideo(video, slug) {
  try {
    if (!video) return;
    const p = await video.path(); // 录屏在 context.close() 后才定稿
    fs.mkdirSync(EVID, { recursive: true });
    fs.copyFileSync(p, path.join(EVID, `${slug}.webm`));
  } catch (e) { console.log('VIDEO-ERR:', e && e.message); }
}
test.describe('权限卡生命周期（#3619）· 手机面 375×812 · 录屏', () => {
  test('T1 错过 caller-withdrew 帧的端：快照重放补锁终态（DOM 层死透：零可点面）', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    // ① 活卡到达（错过后续所有帧的起点形态）：可点、未锁。
    await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-t1'));
    let card = await page.evaluate(() => window.__cardOf('perm-t1'));
    pinGuard(!!card, '活卡在场');
    pinGuard(card.locked === false, '活卡未锁（可操作形态）');
    pinGuard(card.buttons.some(b => b.text.startsWith('允许')) && card.buttons.some(b => b.text.startsWith('拒绝')),
      `允许/拒绝两钮在场（got ${JSON.stringify(card.buttons.map(b => b.text))}；「其他...」为生产卡既有面，不在本批判据内）`);
    // ② 快照重放（新引擎：covers 含 askPermission；权威集不含 perm-t1 —— 槽位已被
    //    超时撤回收口）。错过关卡帧的端由此补锁终态。
    const swept = await page.evaluate(([a, c]) => window.__snapshot(a, c), [SNAPSHOT_WITH([]), NEW_COVERS]);
    pinNewFace(swept === 1, `快照清扫把死卡补锁（swept=${swept}；修复前 0）`);
    card = await page.evaluate(() => window.__cardOf('perm-t1'));
    pinNewFace(card.locked, '卡已锁终态');
    pinNewFace(card.answer.includes('已超时关闭，未执行'), `终态行文案（got「${card.answer}」）`);
    pinNewFace(card.confirmsHidden, '确认/取消钮隐藏（终态不可再操作）');
    pinNewFace(card.buttons.every(b => b.disabled), '选项钮全部 disabled（新面：DOM 层死透——误点不产生任何事件；缺陷面 = 钮仍可点）');
    // 快照清扫是纯本地对账腿——零出站帧；终端态行 + 全钮 disabled = 死卡的可见反馈面。
    expect(await page.evaluate(() => window.__sent.length)).toBe(0);
    expect(pageErrors).toEqual([]);
    const video = page.video(); // close 前取句柄
    await context.close();
    await saveVideo(video, 't1-missed-withdraw-sweep-terminal');
  });
  test('T2 死卡点击闸（权威已判关闭、卡面未及清扫的竞态窗）：零出站帧 + 锁卡 + 明确反馈', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    // 卡先到（此时无权威 ⇒ 不登记活标）→ 权威快照落位但**不跑清扫**（= 清扫锁走
    // 动态 import 微任务窗口 / 清扫腿未达的端）：rid 不在权威集、covers 在场 ⇒
    // isAskCertainlyClosed=true ⇒ 点击必须被闸接管，而不是照发帧。
    // 两卡都先于权威落位渲染（快照后渲染的卡会被活标保护——那是正确的竞态语义）。
    await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-t2'));
    await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-t2b'));
    await page.evaluate(([a, c]) => window.__snapshotNoSweep(a, c), [SNAPSHOT_WITH([]), NEW_COVERS]);
    await page.evaluate(() => { window.__toasts.length = 0; window.__sent.length = 0; });
    const clicked = await page.evaluate(() => window.__click('perm-t2', '允许'));
    pinGuard(clicked === true, '死卡可触达（未清扫窗内钮仍活）');
    // 闸：不发帧、就地锁卡、明确 toast、行不摘。
    pinNewFace((await page.evaluate(() => window.__sent.filter(f => f.type === 'permissionAnswer'))).length === 0,
      '死卡点击零出站帧（缺陷面 = 照发 permissionAnswer）');
    pinNewFace((await page.evaluate(() => window.__toasts)).some(t => t.msg.includes('已超时关闭，未执行')),
      '死卡点击给明确 toast（缺陷面 = 静默吞点击）');
    const card = await page.evaluate(() => window.__cardOf('perm-t2'));
    pinNewFace(!!card, '卡仍在场（行不凭空消失；缺陷面 = 作答即摘行）');
    pinNewFace(!!card && card.locked, '点击闸就地补锁（无第二次静默点击机会）');
    // 拒绝腿同闸：同一窗内点拒绝同样零帧 + 反馈。
    await page.evaluate(() => { window.__toasts.length = 0; window.__sent.length = 0; });
    const clickedDeny = await page.evaluate(() => window.__click('perm-t2b', '拒绝'));
    pinGuard(clickedDeny === true, '拒绝钮可触达');
    pinNewFace((await page.evaluate(() => window.__sent.filter(f => f.type === 'permissionAnswer'))).length === 0,
      '拒绝腿零出站帧（缺陷面 = 照发 permissionAnswer）');
    pinNewFace((await page.evaluate(() => window.__toasts)).some(t => t.msg.includes('已超时关闭，未执行')),
      '拒绝腿同样给明确反馈');
    pinGuard(pageErrors.length === 0, '两腿零页面错误');
    const video = page.video(); // close 前取句柄
    await context.close();
    await saveVideo(video, 't2-dead-card-click-gate');
  });
  test('T3 重载后历史行可寻址：rid 贴标 + 超时终态行；批准行不带；旧行不贴标', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    const IN = 'git push origin main';
    const msgs = [
      { type: 'user', text: '推一下', timestamp: 1750000000000 },
      // 超时撤回卡：同 input 的 isError=true tool 行 = 引擎终态落盘证据。
      { type: 'askPermission', toolName: 'Bash', summary: IN, input: IN, dangerLevel: 2, requestId: 'perm-hist-dead', sourceAgent: 'delegate-stand' },
      { type: 'tool', label: 'Bash', summary: IN, input: IN, content: '权限等待超时', isError: true },
      // 被批准卡：isError=false ⇒ 已答（无超时行）。
      { type: 'askPermission', toolName: 'Bash', summary: 'pwd', input: 'pwd', dangerLevel: 1, requestId: 'perm-hist-ok', sourceAgent: 'delegate-stand' },
      { type: 'tool', label: 'Bash', summary: 'pwd', input: 'pwd', content: '/repo', isError: false },
      // 旧行：无 requestId（案 B 前形态）⇒ 不贴标（逐字节旧行为）。
      { type: 'askPermission', toolName: 'Bash', summary: 'ls', input: 'ls', dangerLevel: 1, sourceAgent: 'delegate-stand' },
      { type: 'tool', label: 'Bash', summary: 'ls', input: 'ls', content: 'a b', isError: false },
      { type: 'ai', text: '完成。', durationMs: 5000, terminal: true, timestamp: 1750000060000 },
    ];
    const cards = await page.evaluate((m) => window.__reload(m), msgs);
    const dead = cards.find(c => c.rid === 'perm-hist-dead');
    const ok = cards.find(c => c.rid === 'perm-hist-ok');
    pinNewFace(!!dead, '超时卡带 data-request-id（重载后可寻址；修复前无）');
    pinNewFace(!!ok, '批准卡同贴 rid（寻址面一致）');
    pinNewFace(!!(dead && dead.locked && dead.answer.includes('已超时关闭，未执行')),
      `超时卡重载即终态行（got「${dead ? dead.answer : '无卡'}」；修复前无标注的裸禁用卡）`);
    pinGuard(!ok || ok.locked === false, '批准卡无超时终态行（不冤枉已答卡；基线树无 rid 寻址=旧行为）');
    pinGuard((await page.evaluate(() => window.__permCardsNoRid())) >= 1, '旧行（无 rid）不贴标——旧行为保留（基线树全部不贴）');
    pinGuard(pageErrors.length === 0, '重载零页面错误');
    const video = page.video(); // close 前取句柄
    await context.close();
    await saveVideo(video, 't3-reload-addressable-history');
  });
  test('T4 迟到答复仍可达：活卡（权威集在场）作答照常出帧', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-live'));
    // 快照先到（权威集含 perm-live）——卡活着。
    await page.evaluate(([a, c]) => window.__snapshot(a, c), [SNAPSHOT_WITH([
      { type: 'askPermission', requestId: 'perm-live', sessionId: 'harness-session', toolName: 'Bash', summary: 'ls -la', input: 'ls -la', dangerLevel: 2 },
    ]), NEW_COVERS]);
    const card = await page.evaluate(() => window.__cardOf('perm-live'));
    pinGuard(!!card && card.locked === false, '权威集在场的卡不被误锁（清扫零误伤）');
    await page.evaluate(() => { window.__sent.length = 0; });
    const clicked = await page.evaluate(() => window.__click('perm-live', '允许'));
    pinGuard(clicked === true, '活卡可点');
    const answers = await page.evaluate(() => window.__sent.filter(f => f.type === 'permissionAnswer'));
    expect(answers).toHaveLength(1);
    expect(answers[0]).toMatchObject({ type: 'permissionAnswer', sessionId: 'harness-session', approved: true, requestId: 'perm-live' });
    pinGuard(await page.evaluate(() => window.__cardOf('perm-live')) === null, '作答后卡摘行（既有收口不变）');
    expect(pageErrors).toEqual([]);
    const video = page.video(); // close 前取句柄
    await context.close();
    await saveVideo(video, 't4-late-answer-still-lands');
  });
  test('T5 旧后端不劣化：快照无 covers 键 ⇒ 权限卡不被清扫误锁', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    // 活卡先到，随后旧引擎形状的快照到达（无 covers 键 = 不快照 Permission）。
    await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-oldbe'));
    await page.evaluate(([a]) => window.__snapshot(a, undefined), [SNAPSHOT_WITH([])]);
    const card = await page.evaluate(() => window.__cardOf('perm-oldbe'));
    pinGuard(!!card, '卡在场');
    pinGuard(card.locked === false, `旧引擎快照不构成权限卡的关闭证据（升级不劣化线；got locked=${card.locked}）`);
    // 旧后端上点活卡照常出帧（现状行为原样）。
    await page.evaluate(() => { window.__sent.length = 0; });
    await page.evaluate(() => window.__click('perm-oldbe', '允许'));
    const answers = await page.evaluate(() => window.__sent.filter(f => f.type === 'permissionAnswer'));
    pinGuard(answers.length === 1, '旧后端形状下活卡作答照常（现状零变化）');
    expect(answers[0]).toMatchObject({ approved: true, requestId: 'perm-oldbe' });
    expect(pageErrors).toEqual([]);
    const video = page.video(); // close 前取句柄
    await context.close();
    await saveVideo(video, 't5-old-backend-no-degradation');
  });

  test('T6 超时后卡片不作废：仅改提示文案、按钮保持可点、点击仍发带原 requestId 的答复', async ({ browser }) => {
    const { context, page, pageErrors } = await newPage(browser);
    await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-timeout-keep'));
    await page.evaluate(([a, c]) => window.__snapshot(a, c), [SNAPSHOT_WITH([
      { type: 'askPermission', requestId: 'perm-timeout-keep', sessionId: 'harness-session', toolName: 'Edit', summary: 'edit protected', input: 'edit protected', dangerLevel: 2 },
    ]), NEW_COVERS]);
    // 收到 askPermissionTimedOut：不锁卡、不隐藏确认钮、仅展示迟到答复提示文案
    await page.evaluate(() => window.__timedOutFrame({ sessionId: 'harness-session', requestId: 'perm-timeout-keep' }));
    const card = await page.evaluate(() => window.__cardOf('perm-timeout-keep'));
    pinNewFace(!!card, '超时后卡片仍在场');
    pinNewFace(card.locked === false, '超时后卡片不被锁死');
    pinNewFace(card.confirmsHidden === false, '超时后确认/取消钮保持可见可点');
    pinNewFace(card.buttons.every(b => !b.disabled), '超时后选项按钮保持可点');
    pinNewFace(card.timeoutNote.includes('等待已超时，你仍可以答复，答复会迟到送达'),
      `超时后提示文案如实（got「${card.timeoutNote}」）`);
    // 快照重放（带 timedOut:true）同样保持可点与提示文案
    await page.evaluate((m) => window.__permCard(m), PERM_MSG('perm-timeout-keep', { replayed: true, replaces: true, timedOut: true }));
    const replayedCard = await page.evaluate(() => window.__cardOf('perm-timeout-keep'));
    pinNewFace(!!replayedCard && replayedCard.locked === false && replayedCard.timeoutNote.includes('等待已超时，你仍可以答复，答复会迟到送达'),
      '重放后仍保持可点与超时提示文案');
    // 点击允许 → 正常发出带原 requestId 的 permissionAnswer
    await page.evaluate(() => { window.__sent.length = 0; });
    const clicked = await page.evaluate(() => window.__click('perm-timeout-keep', '允许'));
    pinGuard(clicked === true, '超时后仍可点击允许');
    const answers = await page.evaluate(() => window.__sent.filter(f => f.type === 'permissionAnswer'));
    expect(answers).toHaveLength(1);
    expect(answers[0]).toMatchObject({ type: 'permissionAnswer', sessionId: 'harness-session', approved: true, requestId: 'perm-timeout-keep' });
    expect(pageErrors).toEqual([]);
    const video = page.video();
    await context.close();
    await saveVideo(video, 't6-timeout-keeps-card-clickable');
  });
});
