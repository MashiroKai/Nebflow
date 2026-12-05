// gitviz-entry.spec.mjs — 「Git 可视化」面板入口开通判据 + 工作树只读区块判据
// （2026-12-05 解封批；本文件前身 = gitviz-seal.spec.mjs 的封存判据）。
//
// 作者令（2026-12-05 11:51，逐字）：「git 面板 / worktree **可以打开**」。
// 前史：2026-11-21 12:03「git可视化面板完全先封存」把入口封在
// `featureFlags.js` 的 `GITVIZ_SEALED = true`；本批判据 = 入口真的回来了，且
// 封存回滚点仍然有效（一条常量翻回去就零入口）。
//
// 判据（每条都能被负控打红 —— 见文末「负控」）：
//   E1 开关状态：`GITVIZ_SEALED === false`、`gitvizSealed() === false`，
//      且「工作区」开关仍独立（两个开关不互相牵连）。
//   E2 入口可见可点：每张项目卡都挂 `.project-gitviz-btn[data-gitviz-project]`，
//      可访问名 = 「Git 可视化（只读） <项目名>」，钮在卡头真实可见（非零尺寸）。
//   E3 点击进面板：点钮 ⇒ `projectsView="git-viz"` + `.gitviz[data-state="ready"]`、
//      导航标题「Git 可视化」、泳道图有节点与边（`path.gitviz-edge` > 0）、
//      分支泳道标签与提交行在。数据面 = 真发 git-graph 请求（不再零请求）。
//   E4 四角控件：桌面档在位面 = 右下「分支管理问答」（tl/tr/bl 是手机档，桌面按设计
//      隐藏，见 gitViz.css 的 `@media (min-width: 641px)` 档）⇒ 桌面验 br 真可点
//      （非 0×0、命中自身、dock 真打开）+ 深色档渲染完好；其余三颗在 M 段手机档验。
//   E5 工作树只读区块（本批新增面）：`.gitviz-wt-row` ≥ 1，行内有分支与干净状态、
//      有「跳转」，点击跳转后详情区真换焦点（该分支泳道高亮或该工作树详情）。
//   E6 封存回滚点仍有效（副本树把常量翻回 true）：卡头零钮、零 `/git-graph` 请求、
//      项目卡其余部分照常 —— 即入口开关仍是单点、可回滚。
//   M  手机视口 390×844：入口可见可点、面板可开、泳道渲染、四角齐备（tl/tr/bl/br
//      全在位且 ≥44pt）、tr/bl/tl 三个钮真响应、无横向溢出、工作树区块在。
//
// 负控（N1..N3，跑法见文件尾注释）：
//   N1 把 GITVIZ_SEALED 改回 true ⇒ E1/E2/E3 红（且 E5 因入口不可达而跳过记红）。
//   N2 删掉 projectTab.js 卡头那颗钮（或条件恒为 ''）⇒ E2/E3 红。
//   N3 封存副本树保持常量 true 却强行渲染钮 ⇒ E6 红。

import assert from 'node:assert/strict';
import { cpSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, setWebRoot, settle, webRoot, ROOT } from '../scripts/lib/visual-harness.mjs';
import { buildGitGraph } from '../tools/gitviz-dev/git-graph.mjs';

const OUT = process.env.GITVIZ_ENTRY_EVIDENCE_DIR || join(tmpdir(), 'gitviz-entry-evidence');
mkdirSync(OUT, { recursive: true });

const failures = [];
const emitted = new Set();
/** @param {string} name @param {boolean} cond @param {string} [detail] */
function ok(name, cond, detail = '') {
  emitted.add(name);
  if (cond) { console.log(`PASS ${name}${detail ? ` — ${detail}` : ''}`); return true; }
  failures.push(`${name}${detail ? ` — ${detail}` : ''}`);
  console.log(`FAIL ${name}${detail ? ` — ${detail}` : ''}`);
  return false;
}
/** 一段判据抛错（典型：入口不在 ⇒ 点击超时）时，把该段**尚未出读数**的判据记红而不断跑。 */
async function leg(names, fn) {
  try {
    await fn();
  } catch (e) {
    const why = `抛错/跳过：${String(e.message).split('\n')[0]}`;
    names.filter((n) => !emitted.has(n)).forEach((n) => ok(n, false, why));
  }
}

// 数据面 = 真读数（本仓）：`tools/gitviz-dev/git-graph.mjs` 是后端 GitGraph 的
// 参考实现，同一份契约（含本批新增的 worktrees 块）。窗口取小档（4 泳道 / 20 提交），
// 只为让截图里的泳道可辨；`worktrees` 是全仓真读数（前 10 个）。
const GRAPH = buildGitGraph({ root: ROOT, limit: 20, lanes: 4, heatDays: 84, project: 'STAND' });
assert.equal(GRAPH.state, 'ok', 'fixture: 本仓必须是 git 工作树（参考实现取数成功）');

const PROJECTS = {
  projects: [
    { name: 'STAND', workspace: ROOT, description: 'Stand 本仓（解封批真机数据面）…', agentFile: true, createdAt: 1 },
    { name: 'CZT', workspace: 'C:/Users/kaiyu/.stand/projects/CZT', description: 'CZT 探测器研究…', agentFile: true, createdAt: 2 },
  ],
};

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
const BASE_WEB = webRoot();

try {
  // ══ E6 封存回滚点（副本树把常量翻回 true；本批源码零改动）══════════════════
  await leg(['E6'], async () => {
    const tmp = mkdtempSync(join(tmpdir(), 'gitviz-entry-sealed-'));
    try {
      cpSync(BASE_WEB, join(tmp, 'web'), { recursive: true });
      const target = join(tmp, 'web', 'js', 'featureFlags.js');
      const src = readFileSync(target, 'utf8');
      // 行锚定（注释里也出现该常量名，裸串替换会命中注释）：两种声明形态都接受，
      // 一律归一到 `true` —— 同一份判据因此既能验「本批解封」也能验「回滚点」。
      const DECL = /^export const GITVIZ_SEALED = (?:true|false);$/m;
      ok('E6a 副本树能找到常量声明行', DECL.test(src), '找不到 export const GITVIZ_SEALED = …; — 常量形态变了，夹具需同步');
      writeFileSync(target, src.replace(DECL, 'export const GITVIZ_SEALED = true;'));
      ok('E6b 副本树已封存', /^export const GITVIZ_SEALED = true;$/m.test(readFileSync(target, 'utf8')));

      setWebRoot(join(tmp, 'web'));
      const graphReqs = [];
      const sealed = await createSession(browser, {
        width: 1440, height: 900,
        apiStubs: {
          '/api/projects': { body: PROJECTS },
          '/api/projects/STAND/git-graph': { body: GRAPH },
          '/api/projects/STAND/flow-map': { body: { nodes: [], worktrees: [], meta: { project: 'STAND', updatedAt: 1 } } },
          '/api/projects/CZT/flow-map': { body: { nodes: [], worktrees: [], meta: { project: 'CZT', updatedAt: 1 } } },
        },
      });
      sealed.page.on('request', (r) => { if (/\/api\/projects\/[^/]+\/git-graph/.test(r.url())) graphReqs.push(r.url()); });
      await sealed.boot({ sessionId: 'gitviz-entry-sealed', messages: [] });
      await sealed.page.evaluate(async () => { (await import('/js/projectTab.js')).openProjectsTab(); });
      await sealed.page.waitForFunction(() => document.querySelectorAll('.team-card.project-card').length >= 2, null, { timeout: 15000 });
      await settle(sealed.page, 400);

      const flags = await sealed.page.evaluate(async () => {
        const m = await import('/js/featureFlags.js');
        return { constant: m.GITVIZ_SEALED, fn: m.gitvizSealed() };
      });
      ok('E6c 副本树常量 = true 且读取面一致', flags.constant === true && flags.fn === true, JSON.stringify(flags));
      ok('E6d 封存态零入口钮', (await sealed.page.locator('.project-card .project-gitviz-btn').count()) === 0);
      ok('E6e 封存态零 /git-graph 请求', graphReqs.length === 0, graphReqs.join(', '));
      ok('E6f 封存不误伤卡片本体', (await sealed.page.locator('.project-card .project-card-name').count()) >= 2
        && (await sealed.page.locator('.project-card .project-unmount-btn').count()) >= 2);

      await sealed.page.evaluate(() => { document.documentElement.dataset.theme = 'light'; });
      await settle(sealed.page, 200);
      await sealed.page.screenshot({ path: join(OUT, 'before.png') });
      await sealed.close();
    } finally {
      setWebRoot(BASE_WEB);
      rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ══ 开通态（本批源码树）══════════════════════════════════════════════════════
  const graphReqs = [];
  const session = await createSession(browser, {
    width: 1440, height: 900,
    apiStubs: {
      '/api/projects': { body: PROJECTS },
      '/api/projects/STAND/git-graph': { body: GRAPH },
      '/api/projects/CZT/git-graph': { body: { ...GRAPH, project: 'CZT' } },
      '/api/projects/STAND/flow-map': { body: { nodes: [], worktrees: [], meta: { project: 'STAND', updatedAt: 1 } } },
      '/api/projects/CZT/flow-map': { body: { nodes: [], worktrees: [], meta: { project: 'CZT', updatedAt: 1 } } },
    },
  });
  session.page.on('request', (r) => { if (/\/api\/projects\/[^/]+\/git-graph/.test(r.url())) graphReqs.push(r.url()); });
  await session.boot({ sessionId: 'gitviz-entry-root', messages: [] });

  // ── E1 开关状态 ───────────────────────────────────────────────────────────
  const flags = await session.page.evaluate(async () => {
    const m = await import('/js/featureFlags.js');
    return { constant: m.GITVIZ_SEALED, fn: m.gitvizSealed(), ws: m.panelWorkspaceSectionsHidden() };
  });
  ok('E1a GITVIZ_SEALED = false', flags.constant === false, `constant=${flags.constant}`);
  ok('E1b gitvizSealed() = false', flags.fn === false, `fn=${flags.fn}`);
  ok('E1c 与「工作区」开关正交（各自独立）', flags.ws === true, `panelWorkspaceSectionsHidden=${flags.ws}`);

  await session.page.evaluate(() => { document.documentElement.dataset.theme = 'light'; });
  await session.page.evaluate(async () => { (await import('/js/projectTab.js')).openProjectsTab(); });
  await session.page.waitForFunction(() => document.querySelectorAll('.team-card.project-card').length >= 2, null, { timeout: 15000 });
  await settle(session.page, 400);

  // ── E2 入口可见可点 ───────────────────────────────────────────────────────
  const btns = session.page.locator('.project-card .project-gitviz-btn[data-gitviz-project]');
  const btnCount = await btns.count();
  ok('E2a 每张项目卡都挂 Git 可视化入口钮', btnCount === 2, `count=${btnCount}`);
  const btnInfo = await session.page.evaluate(() => {
    const b = document.querySelector('.project-card .project-gitviz-btn');
    if (!b) return null;
    const r = b.getBoundingClientRect();
    const st = getComputedStyle(b);
    return {
      label: b.getAttribute('aria-label'), title: b.getAttribute('title'),
      project: b.getAttribute('data-gitviz-project'),
      w: r.width, h: r.height, display: st.display, visibility: st.visibility, opacity: st.opacity,
    };
  });
  ok('E2b 入口可访问名正确', !!btnInfo && /Git 可视化（只读）/.test(btnInfo.label || '') && !!btnInfo.project,
    JSON.stringify(btnInfo));
  ok('E2c 入口真实可见（非零尺寸/未隐藏）', !!btnInfo && btnInfo.w > 8 && btnInfo.h > 8
    && btnInfo.display !== 'none' && btnInfo.visibility !== 'hidden' && Number(btnInfo.opacity) > 0.5,
    JSON.stringify(btnInfo));
  await session.page.screenshot({ path: join(OUT, 'entry.png') });

  // ── E3 点入口 ⇒ 面板打开 + 泳道渲染 ──────────────────────────────────────
  let entered = false;
  await leg(['E3a', 'E3b', 'E3c', 'E3d', 'E3e'], async () => {
    await btns.first().click();
    await session.page.waitForSelector('.gitviz[data-state="ready"]', { timeout: 20000 });
    await settle(session.page, 500);
    entered = true;
    const panel = await session.page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane[data-type="projects"]');
      const root = document.querySelector('.gitviz');
      return {
        view: pane?.dataset.projectsView || '',
        proj: pane?.dataset.gitVizProject || '',
        state: root?.dataset.state || '',
        edges: document.querySelectorAll('.gitviz-svg path.gitviz-edge').length,
        nodes: document.querySelectorAll('.gitviz-svg .gitviz-node').length,
        laneTags: document.querySelectorAll('.gitviz-lane-tag').length,
        rows: document.querySelectorAll('.gitviz-row').length,
        title: document.querySelector('.delegate-chain-title')?.textContent?.trim() || '',
        heat: !!document.querySelector('.gitviz-heat'),
      };
    });
    ok('E3a 卡片翻转进 git-viz 视图', panel.view === 'git-viz' && panel.state === 'ready' && panel.proj === 'STAND',
      JSON.stringify(panel));
    ok('E3b 面板标题在（Git 可视化）', /Git 可视化/.test(panel.title), panel.title);
    ok('E3c 泳道图有边与节点（真渲染）', panel.edges > 0 && panel.nodes > 0, `edges=${panel.edges} nodes=${panel.nodes}`);
    ok('E3d 泳道标签与提交行在', panel.laneTags > 0 && panel.rows > 0, `tags=${panel.laneTags} rows=${panel.rows}`);
    ok('E3e 数据面来自 git-graph（入口打开后才发请求）', graphReqs.some((u) => u.includes('/STAND/git-graph')),
      graphReqs.join(', '));
  });

  // ── E5 工作树只读区块 ────────────────────────────────────────────────────
  await leg(['E5a', 'E5b', 'E5c', 'E5d', 'E5e'], async () => {
    const wt = await session.page.evaluate(() => {
      const rows = [...document.querySelectorAll('.gitviz-wt-row')];
      const first = rows[0];
      return {
        rows: rows.length,
        title: [...document.querySelectorAll('.gitviz-sec-title')].map((n) => n.textContent.trim()).find((t) => t.startsWith('工作树')) || '',
        branch: first?.querySelector('.gitviz-wt-branch')?.textContent?.trim() || '',
        state: first?.querySelector('.gitviz-wt-state')?.textContent?.trim() || '',
        path: first?.querySelector('.gitviz-wt-path')?.textContent?.trim() || '',
        jump: !!first?.querySelector('.gitviz-wt-jump'),
      };
    });
    ok('E5a 工作树区块渲染（行数 = 载荷前列数）',
      wt.rows === Math.min(10, GRAPH.worktrees.total) && wt.rows > 0, `rows=${wt.rows} loaded=${GRAPH.worktrees.total}`);
    ok('E5b 区块标题如实上报全量/列出行', /工作树（只读）：\d+\/\d+/.test(wt.title), wt.title);
    ok('E5c 行内有分支/路径/干净状态', !!wt.branch && !!wt.path && /干净|有未提交改动|未探|路径已失效/.test(wt.state),
      JSON.stringify({ branch: wt.branch, state: wt.state, path: wt.path }));
    ok('E5d 每行有「跳转」钮', wt.jump === true);
    const jumpProbe = await session.page.evaluate(async () => {
      const row = document.querySelector('.gitviz-wt-row');
      const branch = row.querySelector('.gitviz-wt-branch')?.textContent?.trim() || '';
      row.querySelector('.gitviz-wt-jump').click();
      await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)));
      return {
        branch,
        labels: [...document.querySelectorAll('.gitviz-kv dt')].map((n) => n.textContent.trim()),
        vals: [...document.querySelectorAll('.gitviz-kv dd')].map((n) => n.textContent.trim()),
        hot: document.querySelectorAll('.gitviz-row.is-hot').length,
      };
    });
    // 跳转落点两种合法结果：图窗内有该支 ⇒ 详情切到该分支（不是「工作树」行）；
    // 该支 tip 不在图窗内 ⇒ 详情切到该工作树本身。两种都必须带上该行自己的分支名。
    const detailIsThisBranch = jumpProbe.labels.includes('分支') && jumpProbe.vals.includes(jumpProbe.branch);
    const detailIsThisWt = jumpProbe.labels.includes('工作树') && jumpProbe.vals.includes(jumpProbe.branch);
    ok('E5e 跳转真的换焦点（详情切到该分支或该工作树）', detailIsThisBranch || detailIsThisWt,
      JSON.stringify(jumpProbe));
  });

  // 取证前把右侧画布栏放宽（`--canvas-width` 是产品自己的分栏变量；只为让泳道图在
  // 截图里可辨，不改任何产品逻辑），并把浅色档**真**切过来：`--card-bg` 等 token 由
  // `prefers-color-scheme` 媒体查询供给，只改 `html[data-theme]` 不会变色（首轮踩过），
  // 因此这里同时 emulateMedia 与 data-theme 两条腿都摆到 light。
  await session.page.emulateMedia({ colorScheme: 'light' });
  await session.page.evaluate(() => {
    document.documentElement.style.setProperty('--canvas-width', '1080px');
    document.documentElement.dataset.theme = 'light';
  });
  await settle(session.page, 400);
  const lightShots = await session.page.evaluate(() => {
    const cs = getComputedStyle(document.documentElement);
    return {
      theme: document.documentElement.dataset.theme,
      cardBg: cs.getPropertyValue('--card-bg').trim(),
      surface: cs.getPropertyValue('--color-surface').trim(),
      wtRows: document.querySelectorAll('.gitviz-wt-row').length,
      edges: document.querySelectorAll('.gitviz-svg path.gitviz-edge').length,
    };
  });
  ok('E4浅色档取证（真浅色 token：--card-bg 白档，泳道边与工作树区块都在）',
    lightShots.theme === 'light' && lightShots.cardBg.includes('255, 255, 255')
      && lightShots.edges > 0 && lightShots.wtRows > 0, JSON.stringify(lightShots));
  await session.page.screenshot({ path: join(OUT, 'after.png') });

  // ── E4 四角控件（桌面档在位面 = 右下分支问答；tl/tr/bl 是手机档，见 M 段）──
  await leg(['E4a', 'E4b', 'E4c', 'E4d'], async () => {
    const br = await session.page.evaluate(() => {
      const b = document.querySelector('.gitviz-corner--br');
      const r = b?.getBoundingClientRect();
      const st = b ? getComputedStyle(b) : null;
      const hit = r ? document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2) : null;
      return {
        exists: !!b, w: r?.width || 0, h: r?.height || 0, display: st?.display || '',
        hitSelf: !!hit && (hit === b || b.contains(hit)),
        mobileOnly: [...document.querySelectorAll('.gitviz-corner--tl, .gitviz-corner--tr, .gitviz-corner--bl')]
          .map((n) => getComputedStyle(n).display),
      };
    });
    ok('E4a 桌面档右下钮（分支管理问答）真实可点：非 0×0 且命中的是它自己',
      br.exists && br.w >= 32 && br.h >= 32 && br.hitSelf, JSON.stringify(br));

    await session.page.click('.gitviz-corner--br');
    await session.page.waitForSelector('.gitviz-ask-dock:not([hidden])', { timeout: 5000 });
    ok('E4b br（分支管理问答）打开问答 dock', true);
    await session.page.click('.gitviz-corner--br');

    await session.page.emulateMedia({ colorScheme: 'dark' });
    await session.page.evaluate(() => { document.documentElement.dataset.theme = 'dark'; document.querySelector('.gitviz-main')?.scrollTo({ top: 0 }); });
    await settle(session.page, 400);
    const dark = await session.page.evaluate(() => {
      const cs = getComputedStyle(document.documentElement);
      return {
        theme: document.documentElement.dataset.theme,
        cardBg: cs.getPropertyValue('--card-bg').trim(),
        wtRows: document.querySelectorAll('.gitviz-wt-row').length,
        edges: document.querySelectorAll('.gitviz-svg path.gitviz-edge').length,
      };
    });
    ok('E4c 深色档渲染完好（暗档 token + 泳道边/工作树区块都在）',
      dark.theme === 'dark' && dark.cardBg.includes('30, 34, 45') && dark.edges > 0 && dark.wtRows > 0,
      JSON.stringify(dark));
    await session.page.screenshot({ path: join(OUT, 'after-dark.png') });

    await session.page.click('[data-gitviz-back]');
    await settle(session.page, 400);
    const back = await session.page.evaluate(() => ({
      view: document.querySelector('.canvas-tab-pane[data-type="projects"]')?.dataset.projectsView || '',
      cards: document.querySelectorAll('.team-card.project-card').length,
      workspaces: document.querySelectorAll('.project-card .project-workspaces').length,
    }));
    ok('E4d 返回钮回项目列表（卡片在；「工作区」折叠块仍按自身开关隐藏）',
      back.view === 'list' && back.cards >= 2 && back.workspaces === 0, JSON.stringify(back));
  });

  // ── M 手机视口 390×844 ───────────────────────────────────────────────────
  await leg(['M1', 'M2', 'M3', 'M4'], async () => {
    await session.page.evaluate(() => { document.documentElement.style.removeProperty('--canvas-width'); });
    await session.page.setViewportSize({ width: 390, height: 844 });
    await settle(session.page, 300);
    await session.page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      nav.navigateTo('projects');
    });
    await session.page.waitForFunction(() => document.querySelectorAll('.team-card.project-card').length >= 2, null, { timeout: 15000 });
    await settle(session.page, 600);
    const mobileEntry = await session.page.evaluate(() => {
      const b = document.querySelector('.project-gitviz-btn');
      if (!b) return null;
      b.scrollIntoView({ block: 'center' });
      const r = b.getBoundingClientRect();
      return { visible: r.width > 8 && r.height > 8, w: r.width, h: r.height, project: b.getAttribute('data-gitviz-project') };
    });
    ok('M1 手机视口卡头入口可见可点', !!mobileEntry && mobileEntry.visible, JSON.stringify(mobileEntry));
    await settle(session.page, 200);
    await session.page.screenshot({ path: join(OUT, 'entry-mobile-390x844.png') });

    await session.page.evaluate(() => { document.querySelector('.project-gitviz-btn')?.click(); });
    await session.page.waitForSelector('.gitviz[data-state="ready"]', { timeout: 20000 });
    await settle(session.page, 600);
    const mobilePanel = await session.page.evaluate(() => {
      const root = document.querySelector('.gitviz');
      if (root) root.scrollIntoView({ block: 'start' });
      return {
        state: root?.dataset.state || '',
        edges: document.querySelectorAll('.gitviz-svg path.gitviz-edge').length,
        corners: document.querySelectorAll('.gitviz-corner--tl, .gitviz-corner--tr, .gitviz-corner--bl, .gitviz-corner--br').length,
        wtRows: document.querySelectorAll('.gitviz-wt-row').length,
        vw: window.innerWidth,
        docOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
      };
    });
    ok('M2 手机视口面板可开且泳道渲染', mobilePanel.state === 'ready' && mobilePanel.edges > 0, JSON.stringify(mobilePanel));
    ok('M3 手机视口四角控件齐备 + 工作树区块在', mobilePanel.corners === 4 && mobilePanel.wtRows > 0, JSON.stringify(mobilePanel));
    ok('M4 手机视口无横向溢出', mobilePanel.vw === 390 && mobilePanel.docOverflow <= 0, JSON.stringify(mobilePanel));
    await settle(session.page, 200);
    await session.page.screenshot({ path: join(OUT, 'after-mobile-390x844.png') });
    await session.page.evaluate(() => { document.querySelector('.gitviz-wt-row')?.scrollIntoView({ block: 'center' }); });
    await settle(session.page, 300);
    await session.page.screenshot({ path: join(OUT, 'worktrees-mobile-390x844.png') });

    // 手机档四角（tl/tr/bl 只在 ≥641px 之外显示，桌面档按设计只有 br）
    const cornerSizes = await session.page.evaluate(() => [...document.querySelectorAll('.gitviz-corner--tl, .gitviz-corner--tr, .gitviz-corner--bl, .gitviz-corner--br')]
      .map((n) => { const r = n.getBoundingClientRect(); return { cls: n.className.match(/gitviz-corner--\w+/)?.[0], w: Math.round(r.width), h: Math.round(r.height), display: getComputedStyle(n).display }; }));
    ok('M5 手机档四角齐备且都真实可点（≥44pt 档）',
      cornerSizes.length === 4 && cornerSizes.every((c) => c.w >= 40 && c.h >= 40 && c.display !== 'none'), JSON.stringify(cornerSizes));

    await session.page.evaluate(() => { document.querySelector('.gitviz-main')?.scrollTo({ top: 0 }); });
    await session.page.click('.gitviz-corner--tr');
    await settle(session.page, 300);
    ok('M6 tr（视图与筛选）真响应：aria-pressed 翻到 true',
      (await session.page.evaluate(() => document.querySelector('.gitviz-corner--tr')?.getAttribute('aria-pressed'))) === 'true');
    await session.page.click('.gitviz-corner--tr');
    await settle(session.page, 200);

    await session.page.click('.gitviz-corner--bl');
    await session.page.waitForSelector('.gitviz-sheet:not([hidden])', { timeout: 5000 });
    const sheet = await session.page.evaluate(() => ({
      segs: [...document.querySelectorAll('.gitviz-sheet .gitviz-seg-btn')].map((n) => n.textContent.trim()),
    }));
    ok('M7 bl（缩放与热力图）打开薄面板且有档位', sheet.segs.length > 0, JSON.stringify(sheet));
    await session.page.click('.gitviz-corner--bl');
    await settle(session.page, 200);

    await session.page.click('.gitviz-corner--tl');
    await settle(session.page, 500);
    const back = await session.page.evaluate(() => ({
      view: document.querySelector('.canvas-tab-pane[data-type="projects"]')?.dataset.projectsView || '',
      cards: document.querySelectorAll('.team-card.project-card').length,
    }));
    ok('M8 tl（返回）回项目列表', back.view === 'list' && back.cards >= 2, JSON.stringify(back));
  });

  ok('Z 零 page error', session.errors.length === 0, session.errors.join('; '));
  await session.close();
} finally {
  await browser.close();
}

console.log(`\n${failures.length === 0 ? 'ALL PASS' : `${failures.length} FAILED`} — evidence: ${OUT}`);
process.exit(failures.length ? 1 : 0);

// 负控跑法（每条都必须让对应判据变红，否则判据对该缺陷不敏感）：
//   N1: 把 featureFlags.js 的 `export const GITVIZ_SEALED = false;` 改回 true
//         ⇒ `node tests/gitviz-entry.spec.mjs` 的 E1/E2/E3 红（E5 因入口不可达记红）。
//   N2: 把 projectTab.js 卡头那颗钮的条件改成恒不渲染 ⇒ E2/E3 红。
//   N3: 封存副本树上强行渲染钮（`gitvizSealed() ? ''` → `false ? ''`）⇒ E6d 红。
// 复位后本判据复绿。
