#!/usr/bin/env node
// mobile-no-truncate.spec.mjs — 「无截断悬浮」手机视口运行时闸（作者令 2026-11-30
// 23:02 反馈 + 23:47 裁定：标准参照 = 手机「个人主页」）。
//
// 背景（IMG_2117 / IMG_2118 实拍）：手机端
//   · 工作台→项目卡「描述」被省略号截断（Kai BP / CZT / DOSTEL 三张卡点名）；
//   · 收藏页顶栏 = 自建 .cfp-bar（朴素 ‹ + 居中标题），非共享悬浮胶囊壳；
//   · 收藏条目路径原样外露 `\\?\`（归一化后 `//?/`）扩展长度前缀绝对路径。
// 三面此前的闸都拦不住：静态腿台账把它们登记为已知、几何腿清册没有这几个面。
//
// 判据（真实 Chromium，iPhone 档 390×844 与 375×812 两档视口）：
//   O1 标准样例（个人主页）：`.mf-me-field-value` 全部 scrollWidth/scrollHeight
//      ≤ client + 1 —— 作者认定的合规面，必须通过；
//   O2 工作台项目卡：`.project-field-value`（含描述）与 `.project-card-name`
//      全部完整可见（同上判据），且计算样式不再是 ellipsis —— 修前必红；
//   O3 收藏页：顶栏经由共享工厂挂载（.mobile-back-btn.g2-fab + .mobile-panel-
//      capsule，无 cfp-back/cfp-title 残留）；条目路径显示层不得外露 \\?\ /
//      //?/ 前缀（完整路径仍在 title/悬浮）；行标题完整可见 —— 修前必红。
//
// 装置：visual-harness 离线应用壳 + 契约桩（/api/* 打桩，无真实后端）；
// 修前/修后各跑一次并存 .webm 录屏 + PNG 帧（NO_TRUNCATE_SHOTS_DIR 指向
// checkout 外 evidence 目录）。O0 非空律：宣告面没量到 = 红，不许静默绿。
//
// Run: node tests/mobile-no-truncate.spec.mjs
// 退出码：0 = 绿；1 = 红；2 = SKIP/环境（无 playwright / 无浏览器）。
import { readFileSync, mkdirSync, renameSync, writeFileSync, existsSync, readdirSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';
import { evidenceOut } from '../scripts/lib/evidence-batch.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const OUT = evidenceOut(process.env.NO_TRUNCATE_SHOTS_DIR, 'mobile-no-truncate', 'runtime');
const isCI = () => Boolean(process.env.CI || process.env.GITLAB_CI || process.env.GITHUB_ACTIONS);
const skip = (msg) => {
  if (isCI()) { console.error(`mobile-no-truncate: SKIP: ${msg} — counted as FAIL under CI`); process.exit(1); }
  console.error(`mobile-no-truncate: SKIP: ${msg} (exit 2 = environment, not red)`);
  process.exit(2);
};

let mod;
try { ({ mod } = loadPlaywright()); } catch (error) { skip(`playwright not resolvable (${String(error.message).split('\n')[0]})`); }
let browser;
try { ({ browser } = await launchBrowser(mod)); } catch (error) { skip(`no usable chromium (${String(error.message).split('\n')[0]})`); }

mkdirSync(OUT, { recursive: true });

// ── 页内探针：受规面文本必须完整可见（无省略号、无横/纵裁切）─────────────────
const PROBE = (sel) => [...document.querySelectorAll(sel)].map((el) => {
  const cs = getComputedStyle(el);
  const r = el.getBoundingClientRect();
  return {
    cls: String(el.className), text: (el.textContent || '').slice(0, 40),
    sw: el.scrollWidth, cw: el.clientWidth, sh: el.scrollHeight, ch: el.clientHeight,
    textOverflow: cs.textOverflow, whiteSpace: cs.whiteSpace, overflow: cs.overflow,
    w: +r.width.toFixed(1), h: +r.height.toFixed(1),
  };
});
const fits = (e) => e.sw <= e.cw + 1 && e.sh <= e.ch + 1;

/** 作者点名的三张项目卡（IMG_2118）；描述长度足以在任何手机视口超一行。 */
const PROJECTS = [
  { name: 'Kai BP', workspace: 'D:\\projects\\kai-bp', agentFile: '', createdAt: 1793940000000,
    description: 'Kai 的商业计划书（BP）打磨：叙事主线、市场规模测算、财务模型与融资节奏安排' },
  { name: 'CZT', workspace: 'D:\\projects\\CZT', agentFile: '', createdAt: 1793940000000,
    description: 'CZT (CdZnTe) 探测器研究——晶体生长工艺、电极结构与室温能谱标定实验' },
  { name: 'DOSTEL', workspace: 'D:\\dostel', agentFile: '', createdAt: 1793940000000,
    description: 'DOSTEL——SiPM/DOSTEL 数据链路设计与剂量换算标定，跨设备数据一致性验证' },
];

/** 收藏条目：引擎归一化后的两种扩展长度前缀形态各一条 + 数据根内 projects 路径。 */
const FAV_PATHS = [
  '\\\\?\\D:\\stand-data\\projects\\DOSTEL\\.stand\\docs\\输入谱——剂量刻度与谱仪响应.md',
  '//?/D:/stand-data/projects/CZT/.stand/docs/探测器研究周报——晶体生长批次记录.md',
  '\\\\?\\D:\\stand-data\\projects\\kai-bp\\.stand\\docs\\BP 打磨会议纪要——融资节奏.md',
  '/workspace/notes/普通工作区笔记.md',
];

async function runScenario(browser, { id, width, height, apiStubs, setup, verify }) {
  const videoDir = join(OUT, `_video-${id}`);
  mkdirSync(videoDir, { recursive: true });
  const session = await createSession(browser, {
    width, height, hasTouch: true, isMobile: true, colorScheme: 'dark',
    recordVideo: { dir: videoDir, size: { width, height } },
    apiStubs,
  });
  const video = session.page.video();
  const failures = [];
  try {
    await session.boot({ config: { llm: { providers: {} }, features: { friends: true } }, sessionId: 'no-truncate-root', messages: [] });
    await setup(session);
    const readings = await verify(session, failures);
    await session.page.screenshot({ path: join(OUT, `${id}-${width}.png`), animations: 'disabled' });
    return { id, width, readings, failures };
  } catch (error) {
    failures.push(`scenario ${id}: ${String(error.message).split('\n')[0]}`);
    return { id, width, readings: [], failures };
  } finally {
    await session.close();
    try {
      const raw = await video.path();
      if (raw) renameSync(raw, join(OUT, `${id}-${width}.webm`));
    } catch { /* 视频取回失败不改变判色 */ }
  }
}

const results = [];
const VIEWPORTS = [[390, 844], [375, 812]];

for (const [width, height] of VIEWPORTS) {
  // ── O1 标准样例：个人主页（作者 23:47 指定）──────────────────────────────
  results.push(await runScenario(browser, {
    id: 'me-standard', width, height,
    apiStubs: {
      '/api/nf-authcheck': { status: 204 },
      '/api/neblink/status': { body: { loggedIn: true, device: { id: 'd1', name: 'DESKTOP-SPE3UDA', platform: 'windows', displayName: '本机', email: 'kaimashiro@qq.com' }, peers: [] } },
    },
    setup: async (session) => {
      await session.page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
        nav.pushPage('me');
      });
      await session.page.waitForSelector('.mobile-page[data-page="me"].live .mf-me-field-value', { timeout: 15000 });
      await settle(session.page, 300);
    },
    verify: async (session, failures) => {
      const readings = await session.page.evaluate(PROBE, '.mf-me-field-value');
      if (!readings.length) failures.push('O1 个人主页读数行没量到（0 行）——闸盲跑');
      for (const e of readings) if (!fits(e)) failures.push(`O1 标准样例被截断: ${e.cls} "${e.text}" sw=${e.sw} cw=${e.cw}`);
      return readings;
    },
  }));

  // ── O2 工作台项目卡（IMG_2118 反例）─────────────────────────────────────
  results.push(await runScenario(browser, {
    id: 'workbench-projects', width, height,
    apiStubs: {
      '/api/projects': { body: { projects: PROJECTS, unmounted: [] } },
    },
    setup: async (session) => {
      await session.page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
        nav.pushPage('projects');
      });
      await session.page.waitForSelector('.mobile-page[data-page="projects"].live .project-card .project-field-value.desc', { timeout: 15000 });
      await settle(session.page, 400);
    },
    verify: async (session, failures) => {
      const readings = await session.page.evaluate(PROBE, '.project-card .project-field-value, .project-card .project-card-name');
      const desc = readings.filter((e) => /desc/.test(e.cls));
      if (readings.length < 6) failures.push(`O2 项目卡受规面没量全（${readings.length} < 6：3 卡名 + 3 字段值）——闸盲跑`);
      if (!desc.length) failures.push('O2 描述行没量到——闸盲跑');
      for (const e of readings) {
        if (!fits(e)) failures.push(`O2 项目卡文本被截断: ${e.cls} "${e.text}" sw=${e.sw} cw=${e.cw} textOverflow=${e.textOverflow}`);
        if (e.textOverflow === 'ellipsis') failures.push(`O2 项目卡计算样式仍是 ellipsis: ${e.cls} "${e.text}"`);
      }
      return readings;
    },
  }));

  // ── O3 收藏页（IMG_2117 反例：自建顶栏 + \\?\ 路径外露）──────────────────
  results.push(await runScenario(browser, {
    id: 'favorites-page', width, height,
    apiStubs: {
      '/api/canvas-favorites': { body: { list: [] } },
      '/api/neblink/status': { body: { loggedIn: true, device: { id: 'd1', name: '本机', platform: 'windows' }, peers: [] } },
    },
    setup: async (session) => {
      // nf-ticket / nf-file 桩：让存在性判定落 ok（条目不置灰，面即常态）。
      await session.page.route('**/api/nf-ticket', (route) => {
        const body = JSON.parse(route.request().postData() || '{}');
        const tickets = {};
        for (const p of body.paths || []) tickets[p] = { t: `tok${p.length}`, exp: Date.now() + 1800000, size: 1 };
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets }) });
      });
      await session.page.route(/\/api\/nf-file/, (route) => route.fulfill({ status: 200, contentType: 'text/markdown', body: '# doc' }));
      await session.page.evaluate(async (paths) => {
        const f = await import('/js/canvasFavorites.js');
        for (const [i, p] of paths.entries()) f.toggleFavoritePath({ path: p, title: `收藏样例 ${i + 1}` });
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
      }, FAV_PATHS);
      await session.page.locator('.mobile-page[data-page="workbench"].live .mf-hub-row[data-hub-page="favorites"]').click();
      await session.page.waitForSelector('#canvas-fav-page.is-open .cfp-row', { timeout: 15000 });
      await settle(session.page, 300);
    },
    verify: async (session, failures) => {
      const header = await session.page.evaluate(() => {
        const page = document.querySelector('#canvas-fav-page');
        const back = page.querySelector('.mobile-back-btn');
        const capsule = page.querySelector('.mobile-panel-capsule');
        const legacyBack = page.querySelectorAll('.cfp-back').length;
        const legacyTitle = page.querySelectorAll('.cfp-title').length;
        return {
          hasBack: !!back, backIsFab: back ? back.classList.contains('g2-fab') : false,
          capsuleText: capsule ? capsule.textContent : '',
          hasCapsule: !!capsule, legacyBack, legacyTitle,
        };
      });
      if (!header.hasBack || !header.backIsFab) failures.push(`O3 收藏页顶栏未走共享壳（.mobile-back-btn.g2-fab 缺失）: ${JSON.stringify(header)}`);
      if (!header.hasCapsule || header.capsuleText !== '收藏') failures.push(`O3 收藏页页名胶囊缺失/文案不对: "${header.capsuleText}"`);
      if (header.legacyBack || header.legacyTitle) failures.push(`O3 收藏页仍残留自建顶栏件 cfp-back=${header.legacyBack} cfp-title=${header.legacyTitle}`);

      const rows = await session.page.evaluate(() => [...document.querySelectorAll('#canvas-fav-page .cfp-row')].map((row) => {
        const src = row.querySelector('.cfp-row-src');
        const title = row.querySelector('.cfp-row-title');
        return {
          path: row.dataset.favPath, srcText: src ? src.textContent : '', srcTitle: src ? src.title : '',
          titleSw: title ? title.scrollWidth : -1, titleCw: title ? title.clientWidth : -1,
        };
      }));
      if (rows.length < FAV_PATHS.length) failures.push(`O3 收藏行没量全（${rows.length} < ${FAV_PATHS.length}）——闸盲跑`);
      for (const r of rows) {
        if (/\\\\\?\\|\/\/\?\//.test(r.srcText)) failures.push(`O3 路径显示外露扩展长度前缀: "${r.srcText.slice(0, 48)}"`);
        if (r.srcTitle && r.srcTitle !== r.path) failures.push(`O3 完整路径悬浮面（title）不再是原始路径: "${r.srcTitle.slice(0, 40)}"`);
        if (/\\\\\?\\|\/\/\?\//.test(r.path) && !/^projects\//.test(r.srcText)) failures.push(`O3 数据根内条目未给友好短路径: "${r.srcText.slice(0, 48)}"`);
        if (r.titleSw > r.titleCw + 1) failures.push(`O3 收藏行标题被截断 sw=${r.titleSw} cw=${r.titleCw}`);
      }
      return { header, rows };
    },
  }));
}

await browser.close();

const report = { note: 'mobile-no-truncate runtime readings', results };
writeFileSync(join(OUT, 'readings.json'), JSON.stringify(report, null, 2));
const allFailures = results.flatMap((r) => r.failures);
if (allFailures.length) {
  console.error(`mobile-no-truncate: ${allFailures.length} failure(s):`);
  for (const f of allFailures) console.error(`  ${f}`);
  console.error(`  shots/videos/readings: ${OUT}`);
  process.exit(1);
}
console.log(`mobile-no-truncate: PASS — O1 标准样例 + O2 项目卡 + O3 收藏页（${VIEWPORTS.length} 档 iPhone 视口）全部完整可见`);
console.log(`  shots/videos/readings: ${OUT}`);
process.exit(0);
