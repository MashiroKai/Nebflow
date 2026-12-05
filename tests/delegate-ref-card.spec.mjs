// delegate-ref-card.spec.mjs — delegate 引用卡（delegate-ref-card 批，作者令 2026-12-05
// 13:32「让我可以在消息里引用 delegate，这样我点击就可以查看那次 delegate 的任务具体
// 内容是什么。目前状态如何」）的验收。
//
// 驱动 tests/fixtures/delegate-ref-card/harness.html（真实前端模块 + 真 marked/katex
// vendor 管线，无 stub）。引擎端点 GET /api/delegates/<id>/card 由 page.route 拦截
// （可编程载荷/失败），服务端兜底同形态应答保证 WebKit fetch 泄漏零 404。
//
//   T1  合法引用 → .delegate-ref-chip（牌面=短名）→ 点开 = 卡片（brief 原文全文、执行器、
//       项目、任务号、开始时间、状态、最近结果、续做地址）；长文夹取 + 展开/收起
//   T2  失效（记录已清理 404）→ chip 落 is-unresolved + 卡片显式「引用未能解析：<原文>」
//       + 原因；**chip 不被丢弃**（绝不静默丢）
//   T3  状态真实：running → 运行中（可点开）；completed → 已完成 + 完成时间；
//       failed → 失败 + 失败原因首行；任务行已清理 → 状态未知（**不冒充运行中**）
//   T4  小模型失败降级（片 2）：digest 失败 ⇒ 卡片显示「brief 首行 + 执行器」降级说明 +
//       显式「说明生成失败」；生成中态可见
//   T5  手机 390×844：卡片不出视口、高度 ≤70vh、chip 点击区 ≥20px（不盖住正文）
//   T6  畸形牌面矩阵 → 字面透传，零 chip 零 pageerror
//   T7  代码区豁免：围栏内牌面 = 代码内容，字面现形
//   T8  i18n（zh-CN/en）+ 深浅色（状态徽标与卡片在两种主题下都可读）
//   T9  实拍存证：桌面 1440×900 + 手机 390×844 × 暗/亮（chip + 卡片开窗）
//
// 运行：node tests/delegate-ref-card.spec.mjs               # 双引擎
//      ENGINE=chromium node tests/delegate-ref-card.spec.mjs
// 可选 env：PORT=8357、SHOTS_DIR=<dir>（默认 <repo>/.nebflow/evidence/20261205_delegate_ref_card/）

import { chromium, webkit } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB_DIR = resolve(ROOT, 'src/main/resources/web');
const FIXTURE = join(HERE, 'fixtures', 'delegate-ref-card', 'harness.html');
const PORT = Number(process.env.PORT || 8357);
const BASE = `http://127.0.0.1:${PORT}`;
const SHOTS_DIR = process.env.SHOTS_DIR || join(ROOT, '.nebflow', 'evidence', '20261205_delegate_ref_card');
const ENGINES = (process.env.ENGINE || 'chromium+webkit').split('+');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ── 夹具数据（形状逐字对齐引擎 GET /api/delegates/<id>/card 的载荷）────────────
const RUN_ID = 'delegate-nebflow-1a2b3c4d';
const DONE_ID = 'delegate-nebflow-9f8e7d6c';
const FAIL_ID = 'delegate-nebflow-deadbeef';
const GONE_ID = 'delegate-nebflow-0000dead';
const ORPHAN_ID = 'delegate-kernel-abc.def_1'; // 合法 id 字符集（. 与 _）
const RUN_NAME = '引用卡片批';
const RUN_TOKEN = `{{delegate:${RUN_ID}|${RUN_NAME}}}`;
const BARE_TOKEN = `{{delegate:${DONE_ID}}}`;
const GONE_TOKEN = `{{delegate:${GONE_ID}|已清理的批次}}`;

const RUN_BRIEF = [
  '给消息加 delegate 引用卡：Nebula 在回复里能像引用消息那样引用某一次 delegate。',
  '要点：',
  '1. 语法与 msg 牌同族（{{delegate:<id>|短名}}），不复用第二套渲染管线；',
  '2. 点击卡片能看到那次 delegate 的任务具体内容与当前状态；',
  '3. 状态必须真实：运行中/已完成/失败/已取消来自引擎任务行与活性判词；',
  '4. 记录被清理后卡片显示「引用未能解析」，不许假装还在跑；',
  '5. 手机 390×844 上卡片不得盖住正文，点击区 ≥20px。',
  '交付物：',
  '- 引擎端点 /api/delegates/<id>/card（record × 任务行 × 活性判词）',
  '- 前端 chip + 卡片（浅深色 + 手机视口）',
  '- 测试先红后绿（合法/失效/状态一致/降级/手机）',
  '运行：node tests/delegate-ref-card.spec.mjs（双引擎）',
  '证据：截图落 .nebflow/evidence/20261205_delegate_ref_card/',
].join('\n');

const CARD_DB = {
  [RUN_ID]: {
    found: true, id: RUN_ID, name: RUN_NAME,
    title: 'delegate 引用卡：语法 + 卡片数据 + 真实状态 + 渲染',
    taskNo: '4210', executor: 'nebflow', project: 'stand', cwd: 'D:/stand/stand',
    branch: '', worktree: '', createdAt: 1764900000000,
    continuation: `delegate:${RUN_ID}`,
    status: 'running', statusSource: 'agent-registry', statusAt: 1764900000000,
    completedAt: null, liveRunning: true, archived: false,
    errorFirstLine: '', resultSummary: '',
    brief: RUN_BRIEF, briefChars: RUN_BRIEF.length, briefPresent: true,
    taskRowPresent: true, verdict: null,
  },
  [DONE_ID]: {
    found: true, id: DONE_ID, name: '', title: '收藏页搜索钮改纯开关语义',
    taskNo: '4209', executor: 'nebflow', project: 'stand', cwd: 'D:/stand/stand',
    branch: '', worktree: '', createdAt: 1764800000000,
    continuation: `delegate:${DONE_ID}`,
    status: 'completed', statusSource: 'task-row', statusAt: 1764803600000,
    completedAt: 1764803600000, liveRunning: false, archived: false,
    errorFirstLine: '', resultSummary: '已提交 5d5383386：搜索钮改纯开关语义，测试全绿。',
    brief: '把收藏页搜索钮改成纯开关语义（两态同一放大镜、顶栏无叉号）。',
    briefChars: 34, briefPresent: true, taskRowPresent: true, verdict: null,
  },
  [FAIL_ID]: {
    found: true, id: FAIL_ID, name: '失败的批次', title: '小模型标题批',
    taskNo: '4208', executor: 'nebflow', project: 'stand', cwd: 'D:/stand/stand',
    branch: '', worktree: '', createdAt: 1764700000000,
    continuation: `delegate:${FAIL_ID}`,
    status: 'failed', statusSource: 'task-row', statusAt: 1764701800000,
    completedAt: 1764701800000, liveRunning: false, archived: false,
    errorFirstLine: 'sbt 编译失败：DelegateCardDigest.scala:42 type mismatch',
    resultSummary: '', brief: '跑一遍编译并修红。', briefChars: 9, briefPresent: true,
    taskRowPresent: true, verdict: null,
  },
  [ORPHAN_ID]: {
    found: true, id: ORPHAN_ID, name: '', title: '历史 delegate（任务行已清理）',
    taskNo: '', executor: 'nebflow', project: '', cwd: 'D:/stand/stand',
    branch: '', worktree: '', createdAt: 1764000000000,
    continuation: `delegate:${ORPHAN_ID}`,
    status: 'unknown', statusSource: 'none', statusAt: 1764000000000,
    completedAt: null, liveRunning: false, archived: true,
    errorFirstLine: '', resultSummary: '', brief: '', briefChars: 0, briefPresent: false,
    taskRowPresent: false, verdict: null,
  },
};

// ── 静态服务（真 web/ 树 + fixture harness + /api 兜底）─────────────────────
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8', '.json': 'application/json',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/tf',
};
const webServer = createServer((req, res) => {
  const u = new URL(req.url, BASE);
  const p = decodeURIComponent(u.pathname);
  if (p === '/' || p === '/harness.html') {
    res.writeHead(200, { 'Content-Type': MIME['.html'] });
    res.end(readFileSync(FIXTURE));
    return;
  }
  if (p.startsWith('/api/')) {
    const m = p.match(/^\/api\/delegates\/(.+)\/card(?:\/digest)?$/);
    const hit = m ? CARD_DB[decodeURIComponent(m[1])] : null;
    res.writeHead(hit ? 200 : 404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify(hit || { found: false, reason: 'no-record' }));
    return;
  }
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(404); res.end('not found');
  }
});
await new Promise((r) => webServer.listen(PORT, '127.0.0.1', r));

// ── 断言器 ───────────────────────────────────────────────────────────────────
let pass = 0;
const fails = [];
function ok(cond, label) {
  if (cond) { pass++; console.log(`  PASS ${label}`); }
  else { fails.push(label); console.error(`  FAIL ${label}`); }
}
const eq = (a, b, label) => ok(Object.is(a, b) || a === b, `${label} (got=${JSON.stringify(String(a).slice(0, 120))})`);

// ── 应用引导 ─────────────────────────────────────────────────────────────────
/** digest 端点行为（片 2 用；null = 走默认 200 ready 载荷）。 */
let digestBehavior = null;
async function boot(browser, { viewport, colorScheme, locale = 'zh-CN' }) {
  const ctx = await browser.newContext({ viewport, colorScheme, locale, reducedMotion: 'reduce' });
  await ctx.addInitScript((loc) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('nebflow_locale', loc.startsWith('en') ? 'en' : 'zh-CN');
  }, locale);
  const page = await ctx.newPage();
  page.setDefaultTimeout(9000);
  const errors = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${String(e.message || e).slice(0, 200)}`));
  page.on('console', (m) => {
    if (m.type() === 'error' && !m.text().includes('Failed to load resource')) errors.push(`console: ${m.text().slice(0, 200)}`);
  });
  await page.route('**/api/delegates/**', async (r) => {
    const p = decodeURIComponent(new URL(r.request().url()).pathname);
    const digest = p.endsWith('/digest');
    const id = decodeURIComponent(p.replace(/^\/api\/delegates\//, '').replace(/\/card(\/digest)?$/, ''));
    if (digest) {
      const b = digestBehavior ? digestBehavior(id) : null;
      if (b && b.abort) return r.abort('connectionrefused');
      const body = b ? b.body : { state: 'ready', title: '引用卡片批', summary: '给消息加 delegate 引用卡（点开看任务与状态）。', source: 'small-llm', model: 'gpt-6-luna', enabled: true };
      if (b && b.delayMs) await sleep(b.delayMs);
      return r.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) });
    }
    const card = CARD_DB[id];
    return r.fulfill({
      status: card ? 200 : 404,
      contentType: 'application/json',
      body: JSON.stringify(card || { found: false, id, reason: 'no-record' }),
    });
  });
  await page.goto(`${BASE}/harness.html?sid=${encodeURIComponent('delegate-ref-harness-session')}`);
  await page.waitForFunction(() => document.title === 'harness-ready');
  return { ctx, page, errors };
}

/** 打开某枚 chip 并等待卡片落态（close 后再点 = 重开）。 */
async function openCard(page, id) {
  await page.click(`.delegate-ref-chip[data-delegate-id="${id}"]`);
  await page.waitForFunction(() => {
    const p = document.querySelector('.delegate-ref-pop');
    return p && p.dataset.state !== 'loading';
  });
  return page.evaluate(() => window.__card());
}

// ── 测试体 ───────────────────────────────────────────────────────────────────
async function runSuite(engineName, browser) {
  console.log(`\n===== 引擎 ${engineName} =====`);
  // 计数口径：pass/fails 是模块级累计器，本函数按差量返回（否则双引擎会把前一轮再算一遍）。
  const passAtStart = pass;
  const failsAtStart = fails.length;

  // ── T1 合法引用 → chip → 卡片（任务原文/执行器/项目/开始时间/状态/结果/续做地址）──
  {
    const { ctx, page, errors } = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    await page.evaluate((t) => window.__renderAI(`收到，卡片批已派出：${t} —— 等它回来我就并进 base。`), RUN_TOKEN);
    const chips = await page.evaluate(() => window.__delegateChips());
    eq(chips.length, 1, 'T1 合法牌面产 1 枚 delegate chip');
    eq(chips[0].name, RUN_NAME, 'T1 chip 牌面 = 短名');
    eq(chips[0].token, RUN_TOKEN, 'T1 chip data-delegate-ref = 完整牌面');
    eq(chips[0].role, 'button', 'T1 chip role=button');
    eq(chips[0].tabindex, '0', 'T1 chip 可聚焦（tabindex=0）');
    ok(chips[0].rect.h >= 20, `T1 chip 点击区高度 ≥20px（实测 ${chips[0].rect.h.toFixed(1)}）`);
    ok(chips[0].rect.w >= 20, `T1 chip 点击区宽度 ≥20px（实测 ${chips[0].rect.w.toFixed(1)}）`);
    const bubble = await page.evaluate(() => window.__lastBubbleText());
    ok(!bubble.includes(RUN_TOKEN), 'T1 牌面不再以字面出现在气泡里（已被 chip 替换）');
    ok(bubble.includes(RUN_NAME), 'T1 气泡文本里保留短名文字（chip 文本）');
    const card = await openCard(page, RUN_ID);
    eq(card.state, 'ok', 'T1 点开 = 卡片 ok 态');
    eq(card.status, 'running', 'T1 状态徽标 wire 值 = 引擎应答');
    eq(card.statusText, '运行中', 'T1 状态文案 = 运行中');
    eq(card.token, RUN_TOKEN, 'T1 卡片 data-token = 完整牌面');
    ok(card.title.includes('delegate 引用卡'), 'T1 卡片标题 = record 任务摘要');
    const rowOf = (k) => (card.rows.find((r) => r.k === k) || {}).v || '';
    eq(rowOf('执行器'), 'nebflow', 'T1 行：执行器');
    eq(rowOf('项目'), 'stand', 'T1 行：项目');
    eq(rowOf('任务号'), '#4210', 'T1 行：任务号');
    eq(rowOf('续做地址'), `delegate:${RUN_ID}`, 'T1 行：续做地址');
    ok(rowOf('开始时间').length > 0, 'T1 行：开始时间非空');
    eq(card.briefLabel, '任务内容（brief 原文）', 'T1 brief 分区标签');
    ok(card.brief.startsWith('给消息加 delegate 引用卡'), 'T1 brief 以任务首行开头');
    ok(!card.brief.includes('证据：截图落'), 'T1 长 brief 默认夹取（末行未上屏）');
    ok(card.brief.trim().endsWith('…'), 'T1 夹取带显式省略号（不静默截断）');
    ok(card.briefClamped, 'T1 长 brief 标记 clamped 态');
    ok(!card.toggleHidden && card.toggleText === '展开全文', 'T1 长 brief 有「展开全文」按钮');
    await page.click('.delegate-ref-pop-toggle');
    const expanded = await page.evaluate(() => window.__card());
    ok(!expanded.briefClamped && expanded.toggleText === '收起', 'T1 展开后不夹取 + 按钮转「收起」');
    eq(expanded.brief, RUN_BRIEF, 'T1 展开后 brief = 任务原文逐字（全文）');
    eq(card.foot, RUN_TOKEN, 'T1 卡片页脚 = 原始牌面（可复制）');
    eq(errors.length, 0, 'T1 零 console/page error');
    await ctx.close();
  }

  // ── T2 失效：记录已清理（404）⇒ 显式 marker，chip 不被丢弃 ──
  {
    const { ctx, page, errors } = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    await page.evaluate((t) => window.__renderAI(`早先那批：${t}`), GONE_TOKEN);
    const before = await page.evaluate(() => window.__delegateChips());
    eq(before.length, 1, 'T2 合法牌面先生成 chip（不因记录缺失而不渲染）');
    eq(before[0].unresolved, false, 'T2 点开前 chip 未标未解析（不预判）');
    const card = await openCard(page, GONE_ID);
    eq(card.state, 'miss', 'T2 卡片落 miss 态');
    eq(card.missLead, '引用未能解析：' + GONE_TOKEN, 'T2 显式标记 = 「引用未能解析：<原文>」');
    ok(card.missWhy.includes('该 delegate 记录已不存在'), 'T2 原因行 = 记录已清理');
    const after = await page.evaluate(() => window.__delegateChips());
    eq(after.length, 1, 'T2 chip 不被丢弃（仍在 DOM 里）');
    eq(after[0].unresolved, true, 'T2 chip 落 is-unresolved 形态');
    eq(after[0].name, '引用未能解析：' + GONE_TOKEN, 'T2 chip 牌面改成显式未解析文本');
    eq(card.foot, GONE_TOKEN, 'T2 卡片页脚仍保留原文');
    eq(errors.length, 0, 'T2 零 error');
    await ctx.close();
  }

  // ── T3 状态真实（运行中 / 已完成 / 失败 / 状态未知——前端不臆造）──
  {
    const { ctx, page, errors } = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    await page.evaluate((t) => window.__renderAI(t), `三个批次：${RUN_TOKEN} ${BARE_TOKEN} {{delegate:${FAIL_ID}|失败批}} {{delegate:${ORPHAN_ID}|历史批}}`);
    const chips = await page.evaluate(() => window.__delegateChips());
    eq(chips.length, 4, 'T3 四枚 chip（含裸形态）');
    eq(chips[1].id, DONE_ID, 'T3 裸形态 {{delegate:<id>}} 也出 chip（data-delegate-id = id）');
    ok(chips[1].name.startsWith('delegate-nebflow'), 'T3 裸形态牌面 = id 截断（无短名时的确定读法）');
    const running = await openCard(page, RUN_ID);
    eq(running.statusText, '运行中', 'T3 运行中：活体在册 ⇒ 运行中');
    ok(!running.note, 'T3 运行中：无清理/归档注记');
    await page.keyboard.press('Escape');
    const done = await openCard(page, DONE_ID);
    eq(done.status, 'completed', 'T3 已完成：wire 值 = completed');
    eq(done.statusText, '已完成', 'T3 已完成：文案 = 已完成');
    ok(done.time.length > 0, 'T3 已完成：显示完成时间');
    ok(done.result.includes('已提交 5d5383386'), 'T3 已完成：最近结果摘要逐字取源');
    await page.keyboard.press('Escape');
    const failed = await openCard(page, FAIL_ID);
    eq(failed.statusText, '失败', 'T3 失败：文案 = 失败');
    ok(failed.error.includes('sbt 编译失败'), 'T3 失败：显示失败原因首行');
    await page.keyboard.press('Escape');
    const orphan = await openCard(page, ORPHAN_ID);
    eq(orphan.status, 'unknown', 'T3 任务行已清理：wire 值 = unknown');
    eq(orphan.statusText, '状态未知（任务行已清理）', 'T3 任务行已清理：不冒充运行中/已完成');
    ok(orphan.note.includes('任务行已清理'), 'T3 任务行已清理：显式注记 brief 不可达');
    ok(orphan.brief === '', 'T3 任务行已清理：brief 空着（不编内容）');
    eq(errors.length, 0, 'T3 零 error');
    await ctx.close();
  }

  // ── T5 手机 390×844：卡片不出视口、不盖住正文、点击区 ≥20px ──
  {
    const { ctx, page, errors } = await boot(browser, { viewport: { width: 390, height: 844 }, colorScheme: 'dark' });
    await page.evaluate((t) => window.__renderAI(`手机档：${t}`), RUN_TOKEN);
    const chips = await page.evaluate(() => window.__delegateChips());
    ok(chips[0].rect.h >= 20 && chips[0].rect.w >= 20, 'T5 手机 chip 点击区 ≥20×20');
    const card = await openCard(page, RUN_ID);
    ok(card.rect.left >= 0 && card.rect.right <= 390, `T5 卡片横向在视口内（${card.rect.left.toFixed(1)}→${card.rect.right.toFixed(1)}）`);
    ok(card.rect.top >= 0 && card.rect.bottom <= 844, `T5 卡片纵向在视口内（${card.rect.top.toFixed(1)}→${card.rect.bottom.toFixed(1)}）`);
    ok(card.rect.width <= 390 - 24, `T5 卡片宽 ≤ vw-24（${card.rect.width.toFixed(1)}）`);
    ok(card.rect.height <= 844 * 0.7 + 1, `T5 卡片高 ≤70vh（${card.rect.height.toFixed(1)} ≤ ${(844 * 0.7).toFixed(1)}）`);
    // 正文仍在：卡片不遮满屏 ⇒ 至少一条气泡的可见区未被完全覆盖。
    const chatVisible = await page.evaluate(() => {
      const p = document.querySelector('.delegate-ref-pop');
      const rows = Array.from(document.querySelectorAll('#chat .row.ai'));
      if (!p || !rows.length) return false;
      const pr = p.getBoundingClientRect();
      return rows.some((row) => {
        const r = row.getBoundingClientRect();
        return r.height > 0 && (r.bottom < pr.top || r.top > pr.bottom || r.left < pr.left || r.right > pr.right);
      });
    });
    ok(chatVisible, 'T5 卡片不遮满：仍有正文区域可见（无 overlay 遮罩）');
    eq(errors.length, 0, 'T5 零 error');
    await ctx.close();
  }

  // ── T6 畸形矩阵 ⇒ 字面透传（零 chip 零崩）──
  {
    const { ctx, page, errors } = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    const malformed = [
      '{{delegate:}}',
      '{{delegate: bad id |名}}',
      '{{delegate:abc|}}',
      '{{delegate:abc|x|y}}',
      '{{delegate:' + 'a'.repeat(129) + '}}',
    ];
    await page.evaluate((arr) => window.__renderAI('畸形矩阵：\n\n' + arr.join('\n\n')), malformed);
    const chips = await page.evaluate(() => window.__delegateChips());
    eq(chips.length, 0, 'T6 畸形牌面零 chip');
    const bubble = await page.evaluate(() => window.__lastBubbleText());
    ok(malformed.every((m) => bubble.includes(m)), 'T6 畸形牌面逐字原样保留（零噪声）');
    eq(errors.length, 0, 'T6 零 error');
    await ctx.close();
  }

  // ── T7 代码区豁免 ──
  {
    const { ctx, page, errors } = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    await page.evaluate((t) => window.__renderAI('写法如下：\n\n```\n' + t + '\n```\n\n行内 `' + t + '` 同理。'), RUN_TOKEN);
    const chips = await page.evaluate(() => window.__delegateChips());
    eq(chips.length, 0, 'T7 围栏与行内代码里的牌面零 chip');
    const body = await page.evaluate(() => window.__lastBubbleText());
    eq((body.match(/\{\{delegate:/g) || []).length, 2, 'T7 两处牌面字面保留');
    eq(errors.length, 0, 'T7 零 error');
    await ctx.close();
  }

  // ── T8 i18n + 深浅色 ──
  {
    const zh = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark', locale: 'zh-CN' });
    await zh.page.evaluate((t) => window.__renderAI(t), RUN_TOKEN);
    eq(await zh.page.evaluate(() => document.querySelector('.delegate-ref-chip').getAttribute('title')), '查看这次 delegate', 'T8 zh chip title');
    const zhCard = await openCard(zh.page, RUN_ID);
    eq(zhCard.statusText, '运行中', 'T8 zh 状态文案');
    eq(await zh.page.evaluate(() => window.__statusLabel('nonsense')), '状态未知（任务行已清理）', 'T8 未知 wire 值也出文案（不留空）');
    const darkBadge = await zh.page.evaluate(() => {
      const el = document.querySelector('.delegate-ref-pop-status');
      const s = getComputedStyle(el);
      return { color: s.color, bg: s.backgroundColor };
    });
    ok(darkBadge.color !== darkBadge.bg, 'T8 暗色主题下状态徽标可读（前景≠背景）');
    eq(zh.errors.length, 0, 'T8 zh 零 error');
    await zh.ctx.close();

    const en = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'light', locale: 'en-US' });
    await en.page.evaluate((t) => window.__renderAI(t), RUN_TOKEN);
    eq(await en.page.evaluate(() => document.querySelector('.delegate-ref-chip').getAttribute('title')), 'View this delegate run', 'T8 en chip title');
    const enCard = await openCard(en.page, RUN_ID);
    eq(enCard.statusText, 'Running', 'T8 en 状态文案');
    eq(enCard.briefLabel, 'Task (verbatim brief)', 'T8 en brief 标签');
    ok(enCard.miss === '' && enCard.state === 'ok', 'T8 en 卡片 ok 态');
    const lightBadge = await en.page.evaluate(() => {
      const el = document.querySelector('.delegate-ref-pop-status');
      const s = getComputedStyle(el);
      return { color: s.color, bg: s.backgroundColor };
    });
    ok(lightBadge.color !== lightBadge.bg, 'T8 亮色主题下状态徽标可读（前景≠背景）');
    eq(en.errors.length, 0, 'T8 en 零 error');
    await en.ctx.close();
  }

  // ── T4 卡片说明（片 2）：生成中态可见 + 小模型失败必降级 + 关闭态显式 ──
  {
    // 4a 生成中态：digest 延迟 1200ms ⇒ 卡片先出状态面，说明块显式「生成中…」。
    digestBehavior = () => ({
      delayMs: 1200,
      body: { state: 'ready', title: '给消息加 delegate 引用卡', summary: '让作者点开就能看到任务与真实状态。', source: 'small-llm', model: 'gpt-6-luna', enabled: true },
    });
    const a = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    await a.page.evaluate((t) => window.__renderAI(t), RUN_TOKEN);
    await a.page.click(`.delegate-ref-chip[data-delegate-id="${RUN_ID}"]`);
    await a.page.waitForFunction(() => {
      const p = document.querySelector('.delegate-ref-pop');
      const d = document.querySelector('.delegate-ref-pop-digest');
      return p && p.dataset.state === 'ok' && d && d.dataset.state === 'pending';
    });
    const pending = await a.page.evaluate(() => window.__card());
    eq(pending.digestState, 'pending', 'T4a 取说明期间 = 显式 pending 态');
    eq(pending.digestTitle, '卡片说明生成中…', 'T4a 生成中文案可见');
    eq(pending.statusText, '运行中', 'T4a 状态面不因等模型而延迟（状态先出）');
    await a.page.waitForFunction(() => {
      const d = document.querySelector('.delegate-ref-pop-digest');
      return d && d.dataset.state === 'ready';
    });
    const ready = await a.page.evaluate(() => window.__card());
    eq(ready.digestState, 'ready', 'T4a 说明落地 = ready 态');
    eq(ready.digestTitle, '给消息加 delegate 引用卡', 'T4a 说明标题 = 模型应答');
    eq(ready.digestNote, '', 'T4a ready 态无降级注记');
    eq(a.errors.length, 0, 'T4a 零 error');
    await a.ctx.close();

    // 4b 小模型失败 ⇒ 引擎已降级的文案（brief 首行 + 执行器名）+ 显式失败注记。
    digestBehavior = () => ({
      body: {
        state: 'failed',
        title: '给消息加 delegate 引用卡',
        summary: '执行器 nebflow（小模型不可用，已降级为 brief 首行）',
        source: 'fallback', model: '', enabled: true,
      },
    });
    const b = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    await b.page.evaluate((t) => window.__renderAI(t), RUN_TOKEN);
    await b.page.click(`.delegate-ref-chip[data-delegate-id="${RUN_ID}"]`);
    await b.page.waitForFunction(() => {
      const d = document.querySelector('.delegate-ref-pop-digest');
      return d && d.dataset.state === 'failed';
    });
    const failed = await b.page.evaluate(() => window.__card());
    eq(failed.digestState, 'failed', 'T4b 失败态显式');
    ok(failed.digestTitle.includes('delegate 引用卡'), 'T4b 降级标题 = brief 首行（不空着）');
    ok(failed.digestSummary.includes('执行器 nebflow'), 'T4b 降级说明 = 执行器名（不空着）');
    ok(failed.digestNote.includes('说明生成失败'), 'T4b 失败注记可见');
    ok(failed.brief.length > 0, 'T4b 降级时 brief 原文照旧可读');
    eq(b.errors.length, 0, 'T4b 零 error');
    await b.ctx.close();

    // 4c 开关关闭 ⇒ disabled 显式 + 降级文案（前端不做二次推断）。
    digestBehavior = () => ({
      body: { state: 'disabled', title: '给消息加 delegate 引用卡', summary: '执行器 nebflow（小模型不可用，已降级为 brief 首行）', source: 'fallback', model: '', enabled: false },
    });
    const c = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    await c.page.evaluate((t) => window.__renderAI(t), RUN_TOKEN);
    await c.page.click(`.delegate-ref-chip[data-delegate-id="${RUN_ID}"]`);
    await c.page.waitForFunction(() => {
      const d = document.querySelector('.delegate-ref-pop-digest');
      return d && d.dataset.state === 'disabled';
    });
    const off = await c.page.evaluate(() => window.__card());
    eq(off.digestState, 'disabled', 'T4c 关闭态显式');
    ok(off.digestNote.includes('不调用小模型'), 'T4c 关闭注记 = 事实句（不说谎、不带路径）');
    eq(c.errors.length, 0, 'T4c 零 error');
    await c.ctx.close();

    // 4d 无 brief（任务行已清理）⇒ 不调模型，说明块整块不出。
    digestBehavior = null;
    const d = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    await d.page.evaluate((t) => window.__renderAI(t), `历史批：{{delegate:${ORPHAN_ID}|历史批}}`);
    const orphan = await openCard(d.page, ORPHAN_ID);
    ok(orphan.digestHidden, 'T4d 无 brief ⇒ 说明块不出现（不空跑模型）');
    eq(d.errors.length, 0, 'T4d 零 error');
    await d.ctx.close();
    digestBehavior = null;
  }

  // ── T9 实拍存证 ──
  if (SHOTS_DIR) {
    mkdirSync(SHOTS_DIR, { recursive: true });
    digestBehavior = null;
    for (const scheme of ['dark', 'light']) {
      for (const [tag, vp] of [['desktop1440', { width: 1440, height: 900 }], ['mobile390', { width: 390, height: 844 }]]) {
        const s = await boot(browser, { viewport: vp, colorScheme: scheme });
        await s.page.evaluate((t) => window.__renderAI(t), `卡片批进度：${RUN_TOKEN}（等它回来）`);
        await sleep(200);
        await s.page.screenshot({ path: join(SHOTS_DIR, `${engineName}-${tag}-${scheme}-chip.png`) });
        await openCard(s.page, RUN_ID);
        await sleep(150);
        await s.page.screenshot({ path: join(SHOTS_DIR, `${engineName}-${tag}-${scheme}-card.png`) });
        await s.ctx.close();
      }
    }
    // 失效态存证（显式 marker）
    const g = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    await g.page.evaluate((t) => window.__renderAI(t), `早先那批：${GONE_TOKEN}`);
    await openCard(g.page, GONE_ID);
    await sleep(120);
    await g.page.screenshot({ path: join(SHOTS_DIR, `${engineName}-desktop1440-dark-unresolved.png`) });
    await g.ctx.close();
    console.log(`  SHOTS -> ${SHOTS_DIR}（${engineName} 桌面/手机 × 暗/亮 × chip/card + 未解析态）`);
  }

  return { pass: pass - passAtStart, fails: fails.slice(failsAtStart) };
}

// ── 主流程 ───────────────────────────────────────────────────────────────────
const browsers = [];
if (ENGINES.includes('chromium')) browsers.push(['chromium', await chromium.launch()]);
if (ENGINES.includes('webkit')) browsers.push(['webkit', await webkit.launch()]);
let totalPass = 0;
const totalFails = [];
try {
  for (const [name, browser] of browsers) {
    const r = await runSuite(name, browser);
    totalPass += r.pass;
    totalFails.push(...r.fails.map(f => `[${name}] ${f}`));
  }
} finally {
  for (const [, b] of browsers) await b.close().catch(() => {});
  webServer.close();
}
console.log(`\n===== 结果：${totalPass} PASS / ${totalFails.length} FAIL =====`);
if (totalFails.length) {
  console.error(totalFails.map(f => 'FAIL ' + f).join('\n'));
  process.exit(1);
}
