#!/usr/bin/env node
// mobile-no-truncate.spec.mjs — 「无截断悬浮」手机视口运行时闸（作者令 2026-11-30
// 23:02 反馈 + 23:47 裁定：标准参照 = 手机「个人主页」；扩面 2026-12-01 00:28
// 作者令「canvas手机端 打开html文件 底部也是截断的」→ C3 canvas 文档面入闸）。
//
// 背景（IMG_2117 / IMG_2118 实拍）：手机端
//   · 工作台→项目卡「描述」被省略号截断（Kai BP / CZT / DOSTEL 三张卡点名）；
//   · 收藏页顶栏 = 自建 .cfp-bar（朴素 ‹ + 居中标题），非共享悬浮胶囊壳；
//   · 收藏条目路径原样外露 `\\?\`（归一化后 `//?/`）扩展长度前缀绝对路径。
// C3 扩面（IMG_2123 实拍 + 逐查看器排查读数，375×812 visual-harness）：
//   · html iframe 底边 812 vs 底部工具条顶 686 —— 容器整条穿过钮带（修前）；
//   · code(Monaco) 末行 824 ⇒ 重叠 138；pdf 末页 796 ⇒ 重叠 110（修前）；
//   · md / txt / epub 既有让位档本就绿（epub 另有 mobile-epub-clearance.spec 钉）；
//   · image 无滚动语义（fit 适屏恒全见）；diff 无独立查看器面（ask 内联审阅带
//     已入 canvas-band-hittability 族清册）；
//   · 标题胶囊（strip 中签）：label 被整字收束钳到 91.5px = 「wireframe-desk」
//     硬截（作者点名的第二处）。
//
// 判据（真实 Chromium，iPhone 档 390×844 与 375×812 两档视口）：
//   O1 标准样例（个人主页）：`.mf-me-field-value` 全部 scrollWidth/scrollHeight
//      ≤ client + 1 —— 作者认定的合规面，必须通过；
//   O2 工作台项目卡：`.project-field-value`（含描述）与 `.project-card-name`
//      全部完整可见（同上判据），且计算样式不再是 ellipsis —— 修前必红；
//   O3 收藏页：顶栏经由共享工厂挂载（.mobile-back-btn.g2-fab + .mobile-panel-
//      capsule，无 cfp-back/cfp-title 残留）；条目路径显示层不得外露 \\?\ /
//      //?/ 前缀（完整路径仍在 title/悬浮）；行标题完整可见 —— 修前必红。
//   O4 canvas HTML 面：预览容器（iframe）底边 ≤ 底部工具条顶（作者判据形状①）+
//      帧内 12px 呼吸垫 + 滚到最底末段与工具条带重叠 = 0；负控（pane 让位垫清零）
//      同判据必须翻红 —— 证明闸对「正是被修的机制」敏感；
//   O5 标题胶囊：中签 label 全名两轴完整可见（sw/sh ≤ client+1）、无内联收束、
//      white-space 不是 nowrap、text-overflow 不是 ellipsis（换行档承载全名）；
//   O6 代码(Monaco) 面：滚动盒底边 ≤ 工具条顶 + 末行滚到底后重叠 = 0；
//   O7 PDF / Markdown / 纯文本面：滚到最底内容末段与工具条带重叠 = 0。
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

// ── C3 canvas 文档面夹具（作者点名的 wireframe-desktop.html + 逐查看器清册）──
/** HTML：足够长 + 末段 id 锚（IMG_2123 同名文件）。 */
const LONG_HTML = [
  '<!DOCTYPE html><html><head><title>wireframe-desktop</title><style>',
  'body{font-family:-apple-system,sans-serif;padding:24px;line-height:1.6;}',
  '</style></head><body><h1>Wireframe：桌面端信息架构</h1>',
  ...Array.from({ length: 30 }, (_, i) =>
    `<div class="wire" id="sec-${i + 1}"><h2>区块 ${i + 1}</h2><p>这一段用于撑高 HTML 预览的内部滚动高度，让「滚到最底」真的发生（第 ${i + 1} 段）。末段必须停在底部工具条带之上。</p></div>`),
  '<p id="end-marker">末段标记：END-OF-HTML-DOCUMENT</p></body></html>',
].join('\n');
/** 代码（Monaco）：200 行。 */
const LONG_JS = [...Array.from({ length: 200 }, (_, i) => `// 第 ${i + 1} 行：代码阅读面滚到底的末行必须完整可见。`), 'const END_OF_SWEEP = "JS-END";'].join('\n');
/** PDF：30 页（无依赖手拼：catalog/pages/page/content stream/Helv）。 */
function makePdf(pages) {
  const objs = [];
  const kids = [];
  for (let i = 0; i < pages; i++) kids.push(4 + i * 2);
  objs.push('1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n');
  objs.push(`2 0 obj\n<< /Type /Pages /Kids [${kids.map((k) => `${k} 0 R`).join(' ')}] /Count ${pages} >>\nendobj\n`);
  objs.push('3 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n');
  kids.forEach((k, i) => {
    const c = k + 1;
    objs.push(`${k} 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 3 0 R >> >> /Contents ${c} 0 R >>\nendobj\n`);
    const text = `BT /F1 20 Tf 60 700 Td (Page ${i + 1} of ${pages}) Tj ET`;
    objs.push(`${c} 0 obj\n<< /Length ${text.length} >>\nstream\n${text}\nendstream\nendobj\n`);
  });
  let out = '%PDF-1.4\n';
  const offsets = [];
  for (const o of objs) { offsets.push(out.length); out += o; }
  const xref = out.length;
  out += `xref\n0 ${objs.length + 1}\n0000000000 65535 f \n` +
    offsets.map((o) => `${String(o).padStart(10, '0')} 00000 n \n`).join('') +
    `trailer\n<< /Size ${objs.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`;
  return out;
}
const LONG_PDF = makePdf(30);
const LONG_MD = ['# 清单', '', ...Array.from({ length: 60 }, (_, i) => `第 ${i + 1} 段：markdown 面滚到最底的末段必须停在工具条带之上。`, ), '', '末段标记：MD-END'].join('\n');
const LONG_TXT = [...Array.from({ length: 120 }, (_, i) => `第 ${i + 1} 行：纯文本阅读面滚到最底的末行必须完整可见。`), '末段标记：TXT-END'].join('\n');

/** 底部遮挡带顶 = 底部工具条带（find/ref 圆钮 + ask/note 气泡钮 + 页点条）与 App
 *  底 dock 两类浮层的最靠上可见件。dock 必须入列：textReader 面设计上不挂浮钮
 *  （ask 座让位、无 find/ref），它的底净空尺就是 dock（--mobile-scroll-end 72）；
 *  只有 dock 可见时 band = dock 顶，浮钮带可见时取更靠上的工具条顶。 */
const BAND_SNIPPET = `(() => {
  const vis = (el) => { if (!el) return null; const r = el.getBoundingClientRect(); return (r.width > 0 && r.height > 0) ? r.top : null; };
  const sels = ['.canvas-find-toggle', '.canvas-ref-select', '.ask-fab', '.note-fab', '.mf-dots', '#mobile-dock'];
  const tops = sels.map((s) => vis(document.querySelector(s))).filter((t) => t != null);
  return tops.length ? Math.min(...tops) : null;
})()`;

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

  // ── O4–O7 canvas 文档面（IMG_2123 + 逐查看器清册；2026-12-01 00:28 作者令）──
  results.push(await runScenario(browser, {
    id: 'canvas-doc-faces', width, height,
    apiStubs: {
      '/api/neblink/status': { body: { loggedIn: false } },
      '/api/canvas-favorites': { body: { list: [] } },
    },
    setup: async (session) => {
      // pdf.js 取数腿（nfViewerUrl → /api/nf-file）整件回桩。
      await session.page.route(/\/api\/nf-file/, (route) => {
        const u = route.request().url();
        if (/\.pdf(\?|$)/i.test(u)) return route.fulfill({ status: 200, contentType: 'application/pdf', body: Buffer.from(LONG_PDF, 'binary') });
        return route.fulfill({ status: 200, contentType: 'text/plain', body: 'x' });
      });
      await session.page.evaluate((html) => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', {
          detail: { id: 'file:/tmp/wireframe-desktop.html', itemType: 'html', title: 'wireframe-desktop.html', content: html, pinned: true, absPath: '/tmp/wireframe-desktop.html', size: html.length },
        }));
      }, LONG_HTML);
      await session.page.waitForSelector('iframe[data-nf-canvas-html]', { timeout: 20000 });
      await session.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.dockTo('canvas'); });
      await settle(session.page, 400);
    },
    verify: async (session, failures) => {
      const page = session.page;
      const readings = { faces: {} };
      const r2 = (n) => Math.round(n * 100) / 100;

      /** 打开下一份文档并把 canvas 页切到它（docTabs 末位 = 刚开的签）。 */
      const openDoc = (detail) => page.evaluate(async (d) => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: d }));
        const canvas = await import('/js/canvas.js');
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('canvas');
        const tabs = nav.docTabs();
        canvas.setActiveTab(tabs[tabs.length - 1].id);
        return tabs.length;
      }, detail);

      // ══ O4 + O5：HTML 预览面（iframe）+ 标题胶囊（作者点名两处）══════════
      const html = await page.evaluate((bandSnippet) => {
        const out = {};
        const iframe = document.querySelector('iframe[data-nf-canvas-html]');
        const pane = document.querySelector('.mf-cv-host .canvas-tab-pane');
        out.bandTop = eval(bandSnippet);
        out.chromeFound = ['.canvas-find-toggle', '.canvas-ref-select', '.ask-fab', '.note-fab'].filter((s) => { const el = document.querySelector(s); return el && el.getBoundingClientRect().width > 0; }).length;
        out.panePadBottom = getComputedStyle(pane).paddingBottom;
        out.iframeBottom = iframe.getBoundingClientRect().bottom;
        try {
          const fd = iframe.contentDocument;
          out.framePadBottom = getComputedStyle(fd.body).paddingBottom;
          const sc = fd.scrollingElement || fd.documentElement;
          sc.scrollTop = sc.scrollHeight;   // 滚到最底
          out.frameScroll = { top: sc.scrollTop, max: sc.scrollHeight - sc.clientHeight };
          const marker = fd.getElementById('end-marker');
          const mr = marker.getBoundingClientRect();
          const fr = iframe.getBoundingClientRect();
          out.markerBottom = fr.top + mr.bottom;
        } catch (e) { out.frameErr = String(e); }
        // 标题胶囊（strip 中签）
        const chip = document.querySelector('.mf-strip-chip.on');
        const label = chip?.querySelector('.mf-strip-label');
        if (chip && label) {
          const cs = getComputedStyle(label);
          out.chip = {
            text: label.textContent, title: chip.title,
            sw: label.scrollWidth, cw: label.clientWidth, sh: label.scrollHeight, ch: label.clientHeight,
            inlineMaxWidth: label.style.maxWidth || null,
            whiteSpace: cs.whiteSpace, textOverflow: cs.textOverflow,
            className: chip.className,
          };
        } else out.chip = null;
        return out;
      }, BAND_SNIPPET);
      readings.faces.html = html;
      if (html.bandTop == null || html.chromeFound < 1) failures.push(`O4 底部工具条带没量到（chromeFound=${html.chromeFound} band=${html.bandTop}）——闸盲跑`);
      else {
        if (!(html.iframeBottom <= html.bandTop + 1)) failures.push(`O4 HTML 预览容器底边 ${r2(html.iframeBottom)} > 工具条顶 ${html.bandTop}（形状①破）`);
        const overlap = Math.max(0, r2((html.markerBottom ?? 0) - html.bandTop));
        if (overlap > 0) failures.push(`O4 HTML 滚到最底末段与工具条带重叠 ${overlap}px（判据=0）`);
        if (html.frameScroll && html.frameScroll.max <= 0) failures.push(`O4 夹具不可滚（maxScroll=${html.frameScroll.max}）——闸盲跑`);
        if (parseFloat(html.framePadBottom) > 24) failures.push(`O4 帧内底盘应退为呼吸缝（≤24px），实测 ${html.framePadBottom}`);
      }
      if (!html.chip) failures.push('O5 标题胶囊没量到（.mf-strip-chip.on 缺失）——闸盲跑');
      else {
        const c = html.chip;
        if (c.text !== 'wireframe-desktop.html') failures.push(`O5 胶囊文本不是完整文件名: "${c.text}"`);
        if (c.sw > c.cw + 1) failures.push(`O5 胶囊文本横向截断 sw=${c.sw} cw=${c.cw}`);
        if (c.sh > c.ch + 1) failures.push(`O5 胶囊文本纵向截断 sh=${c.sh} ch=${c.ch}`);
        if (c.inlineMaxWidth) failures.push(`O5 中签 label 仍带整字收束内联 max-width: ${c.inlineMaxWidth}`);
        if (c.whiteSpace === 'nowrap') failures.push(`O5 中签 label 仍 nowrap（换行档未生效）`);
        if (c.textOverflow === 'ellipsis') failures.push(`O5 胶囊出现省略号`);
      }
      // 负控：pane 让位垫清零 ⇒ 同判据必须翻红（证明闸对被修机制敏感），随后复原。
      const neg = await page.evaluate((bandSnippet) => {
        const pane = document.querySelector('.mf-cv-host .canvas-tab-pane');
        const before = pane.style.paddingBottom;
        pane.style.paddingBottom = '0px';
        const iframe = document.querySelector('iframe[data-nf-canvas-html]');
        const fd = iframe.contentDocument;
        const sc = fd.scrollingElement || fd.documentElement;
        sc.scrollTop = sc.scrollHeight;
        const band = eval(bandSnippet);
        const ir = iframe.getBoundingClientRect();
        const mr = fd.getElementById('end-marker').getBoundingClientRect();
        const markerBottom = ir.top + mr.bottom;
        pane.style.paddingBottom = before;   // 复原
        return { bandTop: band, iframeBottom: ir.bottom, markerBottom };
      }, BAND_SNIPPET);
      readings.faces.htmlNegative = neg;
      if (!(neg.iframeBottom > neg.bandTop + 1)) failures.push(`O4 负控未翻红（清零后 iframe 底 ${r2(neg.iframeBottom)} ≤ 带顶 ${neg.bandTop}）——判据对该缺陷不敏感`);
      if (!(neg.markerBottom > neg.bandTop)) failures.push(`O4 负控未翻红（清零后末段 ${r2(neg.markerBottom)} ≤ 带顶 ${neg.bandTop}）`);

      // ══ O6：代码（Monaco）面 ════════════════════════════════════════════
      await openDoc({ id: 'file:/tmp/sweep-code.js', itemType: 'code', title: 'sweep-code.js', content: LONG_JS, pinned: true, absPath: '/tmp/sweep-code.js', size: LONG_JS.length });
      await page.waitForSelector('.mf-cv-host .monaco-editor', { timeout: 20000 });
      await settle(page, 600);
      const code = await page.evaluate(() => {
        const out = {};
        const pane = document.querySelector('.mf-cv-host > .canvas-tab-pane.active, .mf-cv-host .canvas-tab-pane');
        const cont = document.querySelector('.canvas-monaco-container');
        out.containerBottom = cont?.getBoundingClientRect().bottom ?? null;
        const handle = pane?._editorHandle;
        if (handle?.editor) {
          const model = handle.editor.getModel();
          handle.editor.revealLine(model.getLineCount());
          handle.editor.setScrollTop(handle.editor.getScrollHeight());
        }
        return out;
      });
      await settle(page, 350);
      const code2 = await page.evaluate((bandSnippet) => {
        const band = eval(bandSnippet);
        const lines = document.querySelectorAll('.canvas-monaco-container .view-lines .view-line');
        const last = lines[lines.length - 1];
        return { bandTop: band, lastLineBottom: last ? last.getBoundingClientRect().bottom : null, lineEls: lines.length };
      }, BAND_SNIPPET);
      readings.faces.code = { ...code, ...code2 };
      if (code2.bandTop == null || code2.lastLineBottom == null) failures.push(`O6 代码面没量到（band=${code2.bandTop} lastLine=${code2.lastLineBottom}）——闸盲跑`);
      else {
        const overlap = Math.max(0, r2(code2.lastLineBottom - code2.bandTop));
        if (!(code.containerBottom <= code2.bandTop + 1)) failures.push(`O6 代码滚动盒底边 ${r2(code.containerBottom)} > 工具条顶 ${code2.bandTop}（形状①破）`);
        if (overlap > 0) failures.push(`O6 代码末行与工具条带重叠 ${overlap}px（判据=0）`);
      }

      // ══ O7a：PDF 面 ═════════════════════════════════════════════════════
      await openDoc({ id: 'file:/tmp/sweep.pdf', itemType: 'pdf', title: 'sweep.pdf', pinned: true, absPath: '/tmp/sweep.pdf', size: LONG_PDF.length });
      await page.waitForSelector('.canvas-pdf-viewer .pdf-pages', { timeout: 20000 });
      await settle(page, 900);
      const pdf = await page.evaluate((bandSnippet) => {
        const pp = document.querySelector('.canvas-pdf-viewer .pdf-pages');
        const wrap = document.querySelector('.canvas-pdf-viewer');
        pp.scrollTop = pp.scrollHeight;
        const pages = [...pp.querySelectorAll('.pdf-page')];
        const last = pages[pages.length - 1];
        const band = eval(bandSnippet);
        return { bandTop: band, wrapBottom: wrap.getBoundingClientRect().bottom, lastPageBottom: last ? last.getBoundingClientRect().bottom : null, pages: pages.length, scrolled: pp.scrollTop, max: pp.scrollHeight - pp.clientHeight };
      }, BAND_SNIPPET);
      readings.faces.pdf = pdf;
      if (pdf.bandTop == null || pdf.lastPageBottom == null) failures.push(`O7 PDF 面没量到（band=${pdf.bandTop} lastPage=${pdf.lastPageBottom}）——闸盲跑`);
      else {
        if (!(pdf.wrapBottom <= pdf.bandTop + 1)) failures.push(`O7 PDF 滚动盒底边 ${r2(pdf.wrapBottom)} > 工具条顶 ${pdf.bandTop}（形状①破）`);
        const overlap = Math.max(0, r2(pdf.lastPageBottom - pdf.bandTop));
        if (overlap > 0) failures.push(`O7 PDF 末页与工具条带重叠 ${overlap}px（判据=0）`);
      }

      // ══ O7b：Markdown 面 ════════════════════════════════════════════════
      await openDoc({ id: 'file:/tmp/sweep.md', itemType: 'markdown', title: 'sweep.md', content: LONG_MD, pinned: true, absPath: '/tmp/sweep.md', size: LONG_MD.length });
      await page.waitForSelector('.canvas-md-scroll', { timeout: 20000 });
      await settle(page, 400);
      const md = await page.evaluate((bandSnippet) => {
        const sc = document.querySelector('.canvas-md-scroll');
        sc.scrollTop = sc.scrollHeight;
        const band = eval(bandSnippet);
        let marker = null;
        const walker = document.createTreeWalker(sc, NodeFilter.SHOW_TEXT);
        for (let n = walker.nextNode(); n; n = walker.nextNode()) {
          if ((n.textContent || '').includes('MD-END')) { marker = n.parentElement; break; }
        }
        return { bandTop: band, scrollerBottom: sc.getBoundingClientRect().bottom, markerBottom: marker ? marker.getBoundingClientRect().bottom : null, max: sc.scrollHeight - sc.clientHeight };
      }, BAND_SNIPPET);
      readings.faces.markdown = md;
      if (md.bandTop == null || md.markerBottom == null) failures.push(`O7 markdown 面没量到（band=${md.bandTop} marker=${md.markerBottom}）——闸盲跑`);
      else {
        const overlap = Math.max(0, r2(md.markerBottom - md.bandTop));
        if (overlap > 0) failures.push(`O7 markdown 末段与工具条带重叠 ${overlap}px（判据=0）`);
      }

      // ══ O7c：纯文本面（产品路径：itemType 'code' + .txt → textReader）═════
      await openDoc({ id: 'file:/tmp/sweep.txt', itemType: 'code', title: 'sweep.txt', content: LONG_TXT, pinned: true, absPath: '/tmp/sweep.txt', size: LONG_TXT.length });
      await page.waitForSelector('.canvas-txt-scroll', { timeout: 20000 });
      // 面切换后 ask 座让位有过渡（读数面前等它落定，避免把过渡帧当带顶）。
      await settle(page, 900);
      const txt = await page.evaluate((bandSnippet) => {
        const sc = document.querySelector('.canvas-txt-scroll');
        sc.scrollTop = sc.scrollHeight;
        const band = eval(bandSnippet);
        let marker = null;
        const walker = document.createTreeWalker(sc, NodeFilter.SHOW_TEXT);
        for (let n = walker.nextNode(); n; n = walker.nextNode()) {
          if ((n.textContent || '').includes('TXT-END')) { marker = n.parentElement; break; }
        }
        return { bandTop: band, markerBottom: marker ? marker.getBoundingClientRect().bottom : null };
      }, BAND_SNIPPET);
      readings.faces.text = txt;
      if (txt.bandTop == null || txt.markerBottom == null) failures.push(`O7 纯文本面没量到（band=${txt.bandTop} marker=${txt.markerBottom}）——闸盲跑`);
      else {
        const overlap = Math.max(0, r2(txt.markerBottom - txt.bandTop));
        if (overlap > 0) failures.push(`O7 纯文本末行与工具条带重叠 ${overlap}px（判据=0）`);
      }
      // 结论登记（清册面，本闸不重复钉：image 无滚动语义 / epub 另有专闸 / diff 无查看器面）
      readings.faces.catalog = {
        image: 'fit-适屏无滚动语义（mobile-image-gesture.spec 族钉手势），底部带无内容可盖',
        epub: 'mobile-epub-clearance.spec.mjs 已钉（viewport bottom ≤ 悬浮钮 top）',
        diff: '无独立 diff 查看器面；ask 内联审阅动作带已入 canvas-band-hittability 族清册（--mf-row-bottom 尺）',
        video: '流内控件条（video.js 消费 --canvas-bottom-clearance），非浮层带面',
      };
      return readings;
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
