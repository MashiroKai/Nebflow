#!/usr/bin/env node
// pop-favorite-star.spec.mjs — Pop 交付行 footer 星标收藏全壳规格（pop-favorite-star 批 2026-12-01）。
//
// 作者令（2026-12-01 20:01 逐字）：「然后给我们 pop 的文件 以及图片视频 都可以直接收藏
// 不需要点开 在 footer 加一个星星的收藏按钮就行」。
//
// 装置同 canvas-favorites-flow.spec.mjs：visual-harness 全壳（零端口 page.route 服务
// 源树 + MockWS 历史帧）+ 收藏引擎功能性桩（GET/PUT /api/canvas-favorites 记账）+
// nf-ticket/nf-file 缩略桩。断言读渲染 DOM，不读源码措辞。
//
// 覆盖（任务书验收② 规格面）：
//   P1 无 Pop 条目的消息不出星；
//   P2 带 Pop 条目（文件/图片叠卡组/视频）的交付行各出一枚星（整组一枚，footer 徽章内）；
//   P3 点击经现有收藏接口写入：每个条目各成一条记录，收藏页出现对应条目与缩略；
//   P4 全收藏 = 星亮（is-on / aria-pressed）；
//   P5 刷新后星态保持（GET 同步链路）；
//   P6 点亮态再点 = 全部取消（条目消失、星熄）；
//   P7 部分收藏态 = 星不亮，点击补齐其余；
//   P8 去重不产生重复条目（engineList 恒无重复 path）；
//   P9 零 pageerror；
//   截图：桌面 1440 / 手机 375 × 明 / 暗。
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const PRIMARY = ROOT.includes('/.stand/worktrees/') ? ROOT.split('/.stand/worktrees/')[0] : ROOT;
const SHOT_DIR = process.env.POP_FAV_SHOT_DIR || join(PRIMARY, '.stand', 'tmp', 'pop-favorite-star', 'evidence', 'screenshots');
mkdirSync(SHOT_DIR, { recursive: true });

const T0 = 1764576000000; // 固定锚（2026-12-01 前后，规格内时钟无关紧要，只需单调）
const popPayload = (items) => '___POP_JSON___' + JSON.stringify({ fileRefs: { failed: 0, ok: items.length }, warnings: [], items });

const F_MD = { kind: 'file', path: 'D:\\popdemo\\交付\\报告.md', name: '报告.md', ext: 'md', size: 1024 };
const IMG_A = { kind: 'image', path: 'D:\\popdemo\\图\\a.png', name: 'a.png', ext: 'png', size: 2048 };
const IMG_B = { kind: 'image', path: 'D:\\popdemo\\图\\b.png', name: 'b.png', ext: 'png', size: 2048 };
const IMG_C = { kind: 'image', path: 'D:\\popdemo\\图\\c.png', name: 'c.png', ext: 'png', size: 2048 };
const VID = { kind: 'video', path: 'D:\\popdemo\\影\\clip.mp4', name: 'clip.mp4', ext: 'mp4', size: 4096 };

const MESSAGES = [
  { type: 'ai', text: '开场白：这条消息不带任何 Pop 条目。', timestamp: T0 },
  { type: 'tool', label: 'Pop(报告.md)', summary: '已交付 报告.md', content: popPayload([F_MD]), timestamp: T0 + 1000 },
  { type: 'tool', label: 'Pop(a.png 等 3 张)', summary: '已交付 3 张图片', content: popPayload([IMG_A, IMG_B, IMG_C]), timestamp: T0 + 2000 },
  { type: 'tool', label: 'Pop(clip.mp4)', summary: '已交付 clip.mp4', content: popPayload([VID]), timestamp: T0 + 3000 },
];

const ALL_PATHS = [F_MD.path, IMG_A.path, IMG_B.path, IMG_C.path, VID.path];
const PNG_1PX = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=', 'base64');

const results = [];
const check = (name, ok, detail = '') => {
  results.push({ name, ok: !!ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${ok ? '' : ` — ${detail}`}`);
};
const uniq = (arr) => Array.from(new Set(arr));

/** 收藏引擎功能性桩：GET 返回当前真源；POST /mutate 与 PUT 记账并落真源。 */
async function wireFavorites(page, engineRef, putsRef) {
  await page.route('**/api/canvas-favorites/mutate', async (route) => {
    const body = JSON.parse(route.request().postData() || '{}');
    const op = body.op;
    const entry = body.entry || {};
    if (op === 'add' && entry.path) {
      engineRef.list = [entry, ...engineRef.list.filter((e) => e.path !== entry.path)];
    } else if (op === 'remove' && entry.path) {
      engineRef.list = engineRef.list.filter((e) => e.path !== entry.path);
    }
    putsRef.push(engineRef.list.map((e) => e.path));
    return route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ ok: true, count: engineRef.list.length, version: putsRef.length, list: engineRef.list }),
    });
  });
  await page.route('**/api/canvas-favorites', async (route) => {
    const req = route.request();
    if (req.method() === 'GET') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: engineRef.list }) });
    }
    if (req.method() === 'PUT') {
      const body = JSON.parse(req.postData() || '{}');
      engineRef.list = Array.isArray(body.list) ? body.list : [];
      putsRef.push(engineRef.list.map((e) => e.path));
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true, count: engineRef.list.length }) });
    }
    return route.fulfill({ status: 405, body: '' });
  });
}

/** 缩略桩（照抄 canvas-favorites-flow 口径）：图片回 1px PNG，其余回 markdown 字节。 */
async function wireMedia(page) {
  await page.route('**/api/nf-ticket', (route) => {
    const body = JSON.parse(route.request().postData() || '{}');
    const tickets = {};
    for (const p of body.paths || []) tickets[p] = { t: `tok${p.length}`, exp: Date.now() + 1800000, size: 1 };
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets }) });
  });
  await page.route(/\/api\/nf-file/, (route) => {
    const p = new URL(route.request().url()).searchParams.get('path') || '';
    if (/\.png$/i.test(p)) return route.fulfill({ status: 200, contentType: 'image/png', body: PNG_1PX });
    return route.fulfill({ status: 200, contentType: 'application/octet-stream', body: Buffer.from('demo-bytes') });
  });
}

const starOf = (page, rowIdx) => page.$$eval('#chat > .row.pop-artifact', (rows, i) => {
  const row = rows[i];
  if (!row) return null;
  const star = row.querySelector(':scope > .duration-badge .msg-fav');
  return star ? { cls: star.className, pressed: star.getAttribute('aria-pressed'), inBadge: !!star.closest('.duration-badge') } : null;
}, rowIdx);
const starCount = (page) => page.$$eval('#chat .msg-fav', (els) => els.filter((el) => {
  const r = el.getBoundingClientRect();
  return r.width > 0 && r.height > 0;
}).length);
const aiRowStarCount = (page) => page.$$eval('#chat > .row.ai .msg-fav', (els) => els.length);

async function clickStar(page, rowIdx) {
  // 守卫点击：红阶段星可能不存在（返回 false 而不是抛未捕获异常，让全壳跑完出全量红清单）。
  const ok = await page.$$eval('#chat > .row.pop-artifact', (rows, i) => {
    const el = rows[i]?.querySelector(':scope > .duration-badge .msg-fav');
    if (!el) return false;
    el.click();
    return true;
  }, rowIdx);
  await settle(page, 500);
  return ok;
}

async function shot(page, file, label, selector = null) {
  try {
    const target = selector ? page.locator(selector).first() : page;
    await (selector ? target.screenshot({ path: join(SHOT_DIR, file), timeout: 8000 }) : page.screenshot({ path: join(SHOT_DIR, file), timeout: 8000 }));
    check(`screenshot: ${label}`, true);
  } catch (e) {
    check(`screenshot: ${label}`, false, String(e.message).split('\n')[0]);
  }
}

async function runShell(browser, { width, height, colorScheme, tag, shots }) {
  const engine = { list: [] };
  const puts = [];
  const s = await createSession(browser, { width, height, colorScheme, hasTouch: width < 800, isMobile: width < 800 });
  const { page, boot, errors, close } = s;
  await wireFavorites(page, engine, puts);
  await wireMedia(page);

  const bootOnce = async () => { await boot({ sessionId: `popfav-${tag}`, messages: MESSAGES }); };

  await bootOnce();
  await settle(page, 400);

  // P2 三个 Pop 行各一枚星（整组一枚，footer 徽章内）。
  const r0 = await starOf(page, 0), r1 = await starOf(page, 1), r2 = await starOf(page, 2);
  check(`${tag} P2a 单文件行星在场（footer 徽章内）`, !!r0 && r0.inBadge, JSON.stringify(r0));
  check(`${tag} P2b 叠卡行星在场（一枚管全组）`, !!r1 && r1.inBadge, JSON.stringify(r1));
  check(`${tag} P2c 视频行星在场`, !!r2 && r2.inBadge, JSON.stringify(r2));
  check(`${tag} P2d 星总数 = 3（每交付行一枚）`, (await starCount(page)) === 3, `got ${await starCount(page)}`);

  // P1 无 Pop 消息零星。
  check(`${tag} P1 无 Pop 条目消息零星`, (await aiRowStarCount(page)) === 0, `got ${await aiRowStarCount(page)}`);

  if (shots) await shot(page, `${tag}-poprows-initial.png`, `${tag} pop rows with stars`);

  // P3 点击写入：文件行星 → 1 条；叠卡星 → +3；视频星 → +1。
  await clickStar(page, 0);
  const after1 = puts.at(-1) || [];
  check(`${tag} P3a 文件星点击写入 1 条记录`, after1.length === 1 && after1[0] === F_MD.path, JSON.stringify(after1));
  await clickStar(page, 1);
  const after2 = puts.at(-1) || [];
  check(`${tag} P3b 叠卡星点击补齐 3 条（每条目一条）`, after2.length === 4 && uniq(after2).length === 4, JSON.stringify(after2));
  await clickStar(page, 2);
  const after3 = puts.at(-1) || [];
  check(`${tag} P3c 视频星点击后共 5 条`, after3.length === 5, JSON.stringify(after3));
  check(`${tag} P8a 引擎真源无重复 path`, uniq(engine.list.map((e) => e.path)).length === engine.list.length, JSON.stringify(engine.list.map((e) => e.path)));

  // P4 全亮态。
  const on0 = await starOf(page, 0), on1 = await starOf(page, 1), on2 = await starOf(page, 2);
  check(`${tag} P4 三枚星全亮（is-on + aria-pressed）`,
    [on0, on1, on2].every((x) => x && /\bis-on\b/.test(x.cls) && x.pressed === 'true'), JSON.stringify([on0, on1, on2]));

  // P4b 叠卡展开态：整组 footer 隐藏，展开区每张卡各自 footer 一颗星（各收各的）。
  await page.$$eval('#chat > .row.pop-artifact', (rows) => rows[1]?.querySelector('.pop-stack-area .pill')?.click());
  await settle(page, 300);
  const expandInfo = await page.$$eval('#chat > .row.pop-artifact', (rows) => {
    const row = rows[1];
    if (!row) return null;
    const groupStar = row.querySelector(':scope > .duration-badge .msg-fav');
    const groupRect = groupStar ? groupStar.getBoundingClientRect() : null;
    const cardStars = Array.from(row.querySelectorAll('.pop-expanded-card > .duration-badge.pop-item-footer .msg-fav'));
    const visibleCardStars = cardStars.filter((el) => {
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    });
    return {
      groupHidden: !groupRect || (groupRect.width === 0 && groupRect.height === 0),
      visibleCards: visibleCardStars.length,
    };
  });
  check(`${tag} P4b 展开后整组 footer 不可见且每卡 footer 各 1 颗星可见`,
    !!expandInfo && expandInfo.groupHidden && expandInfo.visibleCards === 3, JSON.stringify(expandInfo));
  await page.$$eval('#chat > .row.pop-artifact', (rows) => rows[1]?.querySelectorAll('.pop-expanded-card > .duration-badge.pop-item-footer .msg-fav')[0]?.click());
  await settle(page, 400);
  const afterCardOff = await page.$$eval('#chat > .row.pop-artifact', (rows) =>
    Array.from(rows[1]?.querySelectorAll('.pop-expanded-card > .duration-badge.pop-item-footer .msg-fav') || []).map((el) => el.classList.contains('is-on')));
  check(`${tag} P4c 展开态单卡点星仅取消该张（其余两张仍亮）`,
    engine.list.length === 4 && afterCardOff[0] === false && afterCardOff[1] === true && afterCardOff[2] === true, JSON.stringify(afterCardOff));
  await page.$$eval('#chat > .row.pop-artifact', (rows) => rows[1]?.querySelectorAll('.pop-expanded-card > .duration-badge.pop-item-footer .msg-fav')[0]?.click());
  await settle(page, 400);
  await page.$$eval('#chat > .row.pop-artifact', (rows) => rows[1]?.querySelector('.pop-stack-area .pill')?.click());
  await settle(page, 300);

  // 收藏页出现条目（对应分类 + 缩略容器）。桌面走侧栏收藏页；手机跳过页内断言（星态已覆盖写链）。
  if (width >= 800) {
    await page.evaluate(async () => { (await import('/js/activityBar.js')).showSidePanel('favorites'); });
    await settle(page, 500);
    const favRows = await page.$$eval('#panel-favorites .cfp-row', (els) => els.map((e) => ({ p: e.dataset.favPath, k: e.dataset.kind })));
    const gotPaths = uniq(favRows.map((r) => r.p)).sort();
    check(`${tag} P3d 收藏页出现全部 5 条`, gotPaths.length === 5, JSON.stringify(favRows));
    const mediaRows = favRows.filter((r) => r.k === 'media');
    check(`${tag} P3e 图片/视频并入「图片与视频」类（media=4：3图+1视频，视频扩展名归 media）`, mediaRows.length === 4, JSON.stringify(favRows));
    const thumbs = await page.$$eval('#panel-favorites .cfp-thumb img', (els) => els.length);
    check(`${tag} P3f 媒体条目带真缩略 img`, thumbs >= 4, `got ${thumbs}`);
    if (shots) {
      await shot(page, `${tag}-favpage-on.png`, `${tag} favorites page with entries`);
      await page.evaluate(() => { const b = document.querySelector('#chat .row.pop-artifact .duration-badge .msg-fav'); if (b) b.scrollIntoView({ block: 'center' }); });
      await settle(page, 200);
      await shot(page, `${tag}-star-on-closeup.png`, `${tag} star lit closeup`, '#chat');
    }
    await page.keyboard.press('Escape');
    await settle(page, 200);
  }

  // P5 刷新保持：重走 boot（同历史帧）→ GET 同步链路 → 星仍亮。
  await bootOnce();
  await settle(page, 400);
  const r5a = await starOf(page, 0), r5b = await starOf(page, 1), r5c = await starOf(page, 2);
  check(`${tag} P5 刷新后星态保持`,
    [r5a, r5b, r5c].every((x) => x && /\bis-on\b/.test(x.cls)), JSON.stringify([r5a, r5b, r5c]));

  // P6 点亮态再点 = 全部取消。
  await clickStar(page, 1);
  const after6 = puts.at(-1) || [];
  check(`${tag} P6a 点亮态再点 = 该组全部取消（余 2 条）`, after6.length === 2, JSON.stringify(after6));
  const off1 = await starOf(page, 1);
  check(`${tag} P6b 取消后星熄`, off1 && !/\bis-on\b/.test(off1.cls), JSON.stringify(off1));
  check(`${tag} P6c 其余两行星仍亮`, (await starOf(page, 0))?.pressed === 'true' && (await starOf(page, 2))?.pressed === 'true');

  // P7 部分收藏态补齐：预置 a.png（引擎 + 本地镜像）→ boot → 叠卡星不亮 → 点击补齐 → 亮。
  engine.list = [{ path: IMG_A.path, title: 'a.png', savedAt: Date.now() }];
  await page.evaluate((seed) => {
    try { localStorage.setItem('stand_canvas_favorites_v1', JSON.stringify(seed)); } catch { /* ignore */ }
    try { localStorage.setItem('nebflow_canvas_favorites_v1', JSON.stringify(seed)); } catch { /* ignore */ }
  }, engine.list);
  await bootOnce();
  await settle(page, 400);
  const r7 = await starOf(page, 1);
  check(`${tag} P7a 部分收藏 ⇒ 星不亮`, r7 && !/\bis-on\b/.test(r7.cls), JSON.stringify(r7));
  await clickStar(page, 1);
  const after7 = puts.at(-1) || [];
  check(`${tag} P7b 点击补齐其余（3 图齐）`, after7.length === 3 && uniq(after7).length === 3, JSON.stringify(after7));
  check(`${tag} P7c 补齐后星亮`, /\bis-on\b/.test((await starOf(page, 1)).cls));

  // P8b 去重回归：收藏页重复收藏同路径不产生第二条（core 去重 + 引擎真源记账）。
  await page.evaluate(async (item) => {
    const m = await import('/js/canvasFavorites.js');
    m.toggleFavoritePath(item);
    m.toggleFavoritePath(item);
  }, { path: IMG_A.path, title: 'a.png' });
  await settle(page, 300);
  check(`${tag} P8 重复收藏不产生重复条目`, engine.list.filter((e) => e.path === IMG_A.path).length === 1, JSON.stringify(engine.list.map((e) => e.path)));

  check(`${tag} P9 零 pageerror`, errors.length === 0, errors.slice(0, 3).join(' | '));

  if (shots) {
    await shot(page, `${tag}-final.png`, `${tag} final state`);
  }
  await close();
}

const { browser } = await launchBrowser(loadPlaywright().mod);
try {
  await runShell(browser, { width: 1440, height: 900, colorScheme: 'dark', tag: 'desktop-dark', shots: true });
  await runShell(browser, { width: 1440, height: 900, colorScheme: 'light', tag: 'desktop-light', shots: true });
  await runShell(browser, { width: 375, height: 812, colorScheme: 'dark', tag: 'mobile-dark', shots: true });
  await runShell(browser, { width: 375, height: 812, colorScheme: 'light', tag: 'mobile-light', shots: true });
} finally {
  await browser.close();
}

const failed = results.filter((r) => !r.ok);
console.log(`\n== pop-favorite-star spec: ${results.length - failed.length}/${results.length} PASS ==`);
if (failed.length) {
  console.log('FAILED:');
  for (const f of failed) console.log(`  - ${f.name}${f.detail ? ` — ${f.detail}` : ''}`);
  process.exit(1);
}
