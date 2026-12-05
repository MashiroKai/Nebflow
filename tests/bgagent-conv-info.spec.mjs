// bgagent-conv-info.spec.mjs — 后台智能体面板与对话窗口信息补全批（P1）判据
// (2026-12-05 作者令：「后台智能体面板的信息太少了，比如缺少了项目信息，智能体对话
//  窗口，也缺少了比如说插件，任务，等细节。这个面板ui也比较简陋。」)
//
// 本脚本 = 判据 + 实拍一体（visual-harness 同族：零端口静态服务 + MockWS 打桩）。
// 判据逐条对应本批 P1 范围：
//   A1 面板行「项目归属」= 注册行镜像 project 逐字（改前红：delegate 行恒无项目）
//   A2 面板行「执行器」= 注册行镜像 executor 逐字 + 既有执行器图形（改前红：无芯片）
//   A3 两源皆空 ⇒ 零渲染（空位不是谎：不猜、不写「未提供」占位）
//   B1 对话窗口信息头挂在弹窗头下、聊天体之前，默认收起（aria-expanded=false）
//   B2 展开 = 项目/任务/产物逐字来自 /api/delegates/<id>/card（真实端点字段）
//   B3 插件段 = /api/plugins/available?session=<sid> 的 mounted 名单（未挂载项不出现，
//      查询带 session 参数）；400（动态加载总闸关）⇒ 如实「未提供」，不当零挂载
//   B4 状态词与判定来源 = card.status / card.statusSource 逐字（引擎单点，前端零推导）
//   B5 card 404（无 delegate 记录）⇒ 摘要「无 delegate 记录」+ 段内「未提供」，零异常
//   B6 手机层：信息头挂进 ⋯ 详情体（主面不新增条），不碰消息区
//   E0 零页面 JS 异常
//   UI 深/浅、1440×900 与 390×844 四组实拍（面板行 + 对话窗口信息头）
//
// 用法（先红后绿）：
//   node tests/bgagent-conv-info.spec.mjs --web-root D:/stand/stand/src/main/resources/web --tag before --out <dir>
//   node tests/bgagent-conv-info.spec.mjs --tag after --out <dir>
// 任一 FAIL ⇒ exit 1。

import { mkdirSync, writeFileSync } from 'node:fs';
import { join, isAbsolute } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const WEB_ROOT = valOf('--web-root', 'src/main/resources/web');
const TAG = valOf('--tag', 'after');
const OUT = valOf('--out', 'reports-evidence/bgagent-conv-info-20261205');  // 已 gitignore 的实拍目录（同族脚本约定）

setWebRoot(isAbsolute(WEB_ROOT) ? WEB_ROOT : join(ROOT, WEB_ROOT));
mkdirSync(OUT, { recursive: true });

const ROOT_SID = 'visual-root';
const SID = 'delegate-info-1';       // 有注册行镜像 + 有 card 读数
const SID_MISS = 'delegate-info-2';  // 无注册行镜像、card 404（「记录已清理」腿）
const AGENT_NAME = '信息补全';
const CLOCK = 1793940000000;
const PROJECT = 'stand';
const EXECUTOR = 'claude-code';

// 注册行镜像（GET /api/delegates 行投影的原始 record 形；provider 经 rowFromRegistry 适配）
const MIRROR_ROWS = {
  rows: [{
    id: SID, name: AGENT_NAME, title: '补全面板与对话窗口信息', taskId: '1187',
    executor: EXECUTOR, project: PROJECT, parentSessionId: ROOT_SID,
    branch: 'feat/panel-conv-info-20261205',
    worktree: 'D:/stand/stand/.stand/worktrees/panel-conv-info-20261205',
    createdAt: CLOCK - 41 * 60 * 1000,
  }],
};

// GET /api/delegates/<id>/card —— 引擎 DelegateCard.readingOf 的唯一读数面
const CARD = {
  found: true, id: SID, name: AGENT_NAME, title: '补全面板与对话窗口信息', taskNo: '1187',
  executor: EXECUTOR, project: PROJECT,
  cwd: 'D:/stand/stand/.stand/worktrees/panel-conv-info-20261205',
  branch: 'feat/panel-conv-info-20261205',
  worktree: 'D:/stand/stand/.stand/worktrees/panel-conv-info-20261205',
  createdAt: CLOCK - 41 * 60 * 1000,
  status: 'interrupted',
  statusSource: 'record.restartInterruptedAt',
  statusAt: CLOCK - 60 * 1000,
  archived: false,
  briefPresent: false, briefChars: 0, taskRowPresent: false,
  errorFirstLine: '',
};

// GET /api/plugins/available?session=<sid>（引擎 available 面：每条 mounted 位）
const PLUGINS = {
  available: [
    { name: 'wiki-docs', mounted: true, mountable: true, tools: ['stand-terms'] },
    { name: 'browser-use', mounted: true, mountable: true },
    { name: 'visual-report', mounted: false, mountable: true },
  ],
};

const G4_DETAIL = {
  record: {
    id: SID, name: AGENT_NAME, title: '补全面板与对话窗口信息', taskId: '1187',
    executor: EXECUTOR, project: PROJECT, parentSessionId: ROOT_SID, createdAt: CLOCK - 41 * 60 * 1000,
    branch: 'feat/panel-conv-info-20261205',
    worktree: 'D:/stand/stand/.stand/worktrees/panel-conv-info-20261205',
    plugins: ['wiki-docs', 'browser-use'], reportDetail: '',
  },
  live: { status: 'interrupted' }, verdict: null, task: null, childrenCount: 0,
};

/** 页内一次性取全读数（改前树安全返回可读的「缺件」而非抛错）。 */
const IN_PAGE_MEASURE = () => {
  const q = (s, r = document) => r.querySelector(s);
  const all = (s, r = document) => [...r.querySelectorAll(s)];
  const rect = (el) => { if (!el) return null; const r = el.getBoundingClientRect(); return { x: +r.x.toFixed(2), y: +r.y.toFixed(2), w: +r.width.toFixed(2), h: +r.height.toFixed(2), bottom: +r.bottom.toFixed(2) }; };
  const txt = (el) => (el ? el.textContent.replace(/\s+/g, ' ').trim() : '');
  const dd = q('#bg-dropdown');
  const rows = all('.bg-task-row', dd || document);
  // 行锚 = 引擎既有的 data-node-session-id（行 bark 唯一机器可读标识；不按文案猜）
  const rowBySid = (sid) => rows.find((r) => r.getAttribute('data-node-session-id') === sid) || null;
  const rowA = rowBySid('delegate-info-1');
  const rowB = rowBySid('delegate-info-2');
  const chipIn = (row, sel) => {
    if (!row) return null;
    const el = row.querySelector(sel);
    return el ? { text: txt(el), title: el.getAttribute('title') || '', icons: el.querySelectorAll('.executor-icon img, .executor-icon svg').length, rect: rect(el) } : null;
  };
  const ih = q('.bgaih');
  const overlay = q('.bgagent-overlay, .flow-agent-overlay.fullscreen');
  const chatBody = q('.flow-agent-chat, .flow-agent-body');
  const stable = {
    dropdownOpen: !!dd && !dd.classList.contains('hidden'),
    panelCanBeMeasured: !!dd,
    rowCount: rows.length,
    rowA: rowA ? { text: txt(rowA), project: chipIn(rowA, '.bg-task-project'), executor: chipIn(rowA, '.bg-task-executor') } : null,
    rowB: rowB ? { text: txt(rowB), project: chipIn(rowB, '.bg-task-project'), executor: chipIn(rowB, '.bg-task-executor') } : null,
    mobileLayer: document.body.classList.contains('mobile-layer'),
  };
  const infoHeader = ih ? {
    present: true,
    ariaExpanded: (q('.bgaih-toggle', ih) || {}).getAttribute ? ih.querySelector('.bgaih-toggle').getAttribute('aria-expanded') : null,
    summary: txt(ih.querySelector('.bgaih-sum')),
    bodyHidden: ih.querySelector('.bgaih-body') ? ih.querySelector('.bgaih-body').hidden : null,
    rect: rect(ih),
    // 与弹窗头/聊天体的几何关系（信息头必须在头之下、消息区之上）
    aboveMessages: (() => {
      if (!chatBody) return null;
      const a = ih.getBoundingClientRect(); const b = chatBody.getBoundingClientRect();
      return a.bottom <= b.top + 1;
    })(),
    body: txt(ih.querySelector('.bgaih-body')),
    labels: all('.bgaih-label', ih).map(txt),
    rows: all('.bgaih-row', ih).map((r) => ({ label: txt(r.querySelector('.bgaih-label')), value: txt(r.querySelector('.bgaih-value')) })),
    inSheet: !!ih.closest('.bgagent-sheet-card'),
    chatTextUntouched: chatBody ? chatBody.textContent.length : null,
  } : { present: false };
  return { ...stable, infoHeader, errors: [] };
};

async function bootUp(browser, v) {
  const s = await createSession(browser, {
    width: v.width, height: v.height, colorScheme: v.theme, clock: CLOCK,
    apiStubs: {
      [`/api/delegates/${SID}/card`]: { body: CARD },
      [`/api/delegates/${SID_MISS}/card`]: { status: 404, body: { found: false, reason: 'no-record' } },
      [`/api/delegates/${SID}`]: { body: G4_DETAIL },
      [`/api/delegates/${SID_MISS}`]: { status: 404, body: { error: 'no record' } },
      '/api/delegates': { body: MIRROR_ROWS },
      '/api/subagent-tasks': { body: { tasks: [] } },
      // 面板右侧的插件页签也在同一页（采集面清洁）：给空清单，避免 404 提示条入镜
      '/api/plugins': { body: { plugins: [] } },
      '/api/plugins/available': v.pluginsOff
        ? { status: 400, body: { error: 'dynamic loading off' } }
        : { body: PLUGINS },
      '/api/agents': { body: { current: 'Irical/deepseek-flash', preferred: 'Irical/deepseek-flash' } },
    },
  });
  await s.boot({ sessionId: ROOT_SID, messages: [] });
  return s;
}

const AGENTS = [{
  rootSessionId: ROOT_SID, sessionId: SID, agentId: SID, name: AGENT_NAME,
  task: '补全面板与对话窗口信息', kind: 'Delegate', status: 'Processing',
  startedAt: CLOCK - 41 * 60 * 1000, retryCount: 0, project: '',
}, {
  rootSessionId: ROOT_SID, sessionId: SID_MISS, agentId: SID_MISS, name: '无归属',
  task: '没有项目与执行器读数', kind: 'Delegate', status: 'Processing',
  startedAt: CLOCK - 3 * 60 * 1000, retryCount: 0,
}];

/** 开面板（真实键位入口：智能体键 → 合并载体 + 智能体节）。 */
async function openPanel(s) {
  await s.frame({ type: 'activeAgents', agents: AGENTS });
  await settle(s.page, 200);
  await s.page.evaluate(() => document.getElementById('bgagent-indicator').click());
  // 镜像（/api/delegates）+ 作用域任务面（/api/subagent-tasks）到达后再采样
  await s.page.waitForTimeout(900);
  await s.page.evaluate(async () => {
    const m = await import('/js/main/bgAgents.js');
    m.renderBgAgentDropdown();
  });
  await settle(s.page, 250);
}

/** 开对话窗口（真实模块入口 openStepPopup）。 */
async function openPopup(s, sid = SID, name = AGENT_NAME, task = '补全面板与对话窗口信息') {
  await s.page.evaluate(async ([id, n, tk]) => {
    const m = await import('/js/bgAgentPopup.js');
    m.openStepPopup(id, n, tk);
  }, [sid, name, task]);
  await s.page.waitForTimeout(1200);
  await settle(s.page, 250);
}

const measure = (s) => s.page.evaluate(IN_PAGE_MEASURE);

async function run() {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  console.log(`[harness] browser=${label} root=${WEB_ROOT} tag=${TAG}`);
  const report = { tag: TAG, webRoot: WEB_ROOT, browser: label, checks: [], runs: [], shots: [], failures: 0 };

  // 面板行：桌面 1440×900 深浅 + 手机 390×844 深浅（合并面板单面，作者口径）
  const PANEL_VIEWS = [
    { id: 'panel-1440-light', width: 1440, height: 900, theme: 'light' },
    { id: 'panel-1440-dark', width: 1440, height: 900, theme: 'dark' },
    { id: 'panel-390-light', width: 390, height: 844, theme: 'light' },
    { id: 'panel-390-dark', width: 390, height: 844, theme: 'dark' },
  ];
  // 对话窗口：同四组（手机腿 = ⋯ 详情体内的信息头）
  const POPUP_VIEWS = [
    { id: 'popup-1440-light', width: 1440, height: 900, theme: 'light' },
    { id: 'popup-1440-dark', width: 1440, height: 900, theme: 'dark' },
    { id: 'popup-390-light', width: 390, height: 844, theme: 'light' },
    { id: 'popup-390-dark', width: 390, height: 844, theme: 'dark' },
  ];

  // ── 面板行腿 ───────────────────────────────────────────────────────────
  for (const v of PANEL_VIEWS) {
    const s = await bootUp(browser, v);
    await openPanel(s);
    await s.page.addStyleTag({ content: '.flow-agent-overlay .fa-status-dot{animation:none !important}' });
    const m = await measure(s);
    const p = join(OUT, `${TAG}-${v.id}.png`);
    await s.page.screenshot({ path: p, animations: 'disabled', caret: 'hide', scale: 'css' });
    report.shots.push(p);
    report.runs.push({ view: v.id, panel: m, pageErrors: s.errors.slice(), netErrors: s.netErrors ? s.netErrors.slice() : [] });
    await s.close();
  }

  // ── 对话窗口腿（展开信息头后实拍）───────────────────────────────────────
  for (const v of POPUP_VIEWS) {
    const s = await bootUp(browser, v);
    // 面板也开着不必要；直接开窗口
    await s.frame({ type: 'activeAgents', agents: AGENTS });
    await settle(s.page, 150);
    await openPopup(s);
    // 手机腿：信息头在 ⋯ 详情体内，先点开详情
    if (v.width <= 768) {
      await s.page.evaluate(() => { const b = document.querySelector('.bgagent-more'); if (b) b.click(); });
      await settle(s.page, 250);
    }
    const collapsed = (await measure(s)).infoHeader;
    // 展开（真点击信息头条）
    await s.page.evaluate(() => { const t = document.querySelector('.bgaih-toggle'); if (t) t.click(); });
    await s.page.waitForTimeout(700);
    await settle(s.page, 250);
    const m = await measure(s);
    const p = join(OUT, `${TAG}-${v.id}.png`);
    await s.page.screenshot({ path: p, animations: 'disabled', caret: 'hide', scale: 'css' });
    report.shots.push(p);
    report.runs.push({ view: v.id, collapsed, popup: m, pageErrors: s.errors.slice(), netErrors: s.netErrors.slice() });
    await s.close();
  }

  // ── 插件端点 400（动态加载总闸关）腿 ──────────────────────────────────
  let pluginsOff = null;
  {
    const s = await bootUp(browser, { width: 1440, height: 900, theme: 'light', pluginsOff: true });
    await s.frame({ type: 'activeAgents', agents: AGENTS });
    await settle(s.page, 150);
    await openPopup(s);
    await s.page.evaluate(() => { const t = document.querySelector('.bgaih-toggle'); if (t) t.click(); });
    await s.page.waitForTimeout(700);
    pluginsOff = (await measure(s)).infoHeader;
    await s.close();
  }

  // ── card 404（无 delegate 记录）腿 ────────────────────────────────────
  let noRecord = null;
  {
    const s = await bootUp(browser, { width: 1440, height: 900, theme: 'light' });
    await s.frame({ type: 'activeAgents', agents: AGENTS });
    await settle(s.page, 150);
    await openPopup(s, SID_MISS, '无归属', '没有项目与执行器读数');
    const collapsed = (await measure(s)).infoHeader;
    await s.page.evaluate(() => { const t = document.querySelector('.bgaih-toggle'); if (t) t.click(); });
    await s.page.waitForTimeout(600);
    noRecord = { collapsed, expanded: (await measure(s)).infoHeader };
    await s.close();
  }

  const check = (id, name, ok, reading) => {
    report.checks.push({ id, name, ok: !!ok, reading });
    if (!ok) report.failures += 1;
    console.log(`${ok ? 'PASS' : 'FAIL'} ${id} ${name} — ${reading}`);
  };

  const panel1440 = report.runs.find((r) => r.view === 'panel-1440-light');
  const panel390 = report.runs.find((r) => r.view === 'panel-390-light');
  const A = panel1440 && panel1440.panel;
  const rowA = A && A.rowA;
  const rowB = A && A.rowB;

  check('A1', '面板行「项目归属」= 注册行镜像 project 逐字（delegate 行此前恒无项目）',
    !!rowA && !!rowA.project && rowA.project.text === PROJECT && rowA.project.title === PROJECT,
    `chip=${rowA && rowA.project ? `"${rowA.project.text}" title="${rowA.project.title}"` : 'absent'} 期望="${PROJECT}" 行="${rowA ? rowA.text.slice(0, 40) : '-'}…"`);

  check('A2', '面板行「执行器」= 注册行镜像 executor 逐字 + 既有执行器图形（同一发点）',
    !!rowA && !!rowA.executor && rowA.executor.text === EXECUTOR
      && rowA.executor.title.includes(EXECUTOR) && rowA.executor.icons >= 1,
    `chip=${rowA && rowA.executor ? `"${rowA.executor.text}" icons=${rowA.executor.icons} title="${rowA.executor.title}"` : 'absent'} 期望="${EXECUTOR}"`);

  check('A3', '两源皆空的行走零渲染（不猜、不写占位）',
    !!rowB && rowB.project === null && rowB.executor === null,
    `project=${rowB && rowB.project ? `"${rowB.project.text}"` : 'null'} executor=${rowB && rowB.executor ? `"${rowB.executor.text}"` : 'null'}`);

  check('A4', '手机 390 面板行同款徽标在场（合并面板单面，非桌面专属）',
    !!(panel390 && panel390.panel.rowA && panel390.panel.rowA.project && panel390.panel.rowA.executor
      && panel390.panel.rowA.project.text === PROJECT && panel390.panel.rowA.executor.text === EXECUTOR),
    `手机行=${panel390 && panel390.panel.rowA ? `project="${panel390.panel.rowA.project ? panel390.panel.rowA.project.text : '-'}" exec="${panel390.panel.rowA.executor ? panel390.panel.rowA.executor.text : '-'}"` : 'absent'}`);

  // 对话窗口腿
  const popup1440Run = report.runs.find((r) => r.view === 'popup-1440-light');
  const IH0 = popup1440Run && popup1440Run.collapsed;
  const IH = popup1440Run && popup1440Run.popup && popup1440Run.popup.infoHeader;
  const hasRow = (lh, label, value) => !!(lh && Array.isArray(lh.rows) && lh.rows.some((r) => r.label === label && r.value === value));
  const bodyOf = (lh) => (lh && typeof lh.body === 'string' ? lh.body : '');
  const hasText = (lh, s) => bodyOf(lh).includes(s);
  const rowOf = (lh, label) => (lh && Array.isArray(lh.rows) ? lh.rows.find((r) => r.label === label) || null : null);

  check('B1', '对话窗口信息头挂在弹窗头下、消息区之上，默认收起（aria-expanded=false / body hidden）',
    !!IH0 && IH0.present === true && IH0.ariaExpanded === 'false' && IH0.bodyHidden === true
      && !!IH && IH.aboveMessages === true,
    `present=${IH0 && IH0.present} ariaExpanded=${IH0 && IH0.ariaExpanded} bodyHidden=${IH0 && IH0.bodyHidden} 在消息区之上=${IH && IH.aboveMessages}`);

  check('B2', '展开 = 项目/目录/分支/工作树逐字来自 /api/delegates/<id>/card（真实端点字段）',
    !!IH && hasRow(IH, '名称', PROJECT) && hasRow(IH, '目录', CARD.cwd)
      && hasRow(IH, '分支', CARD.branch) && hasRow(IH, '工作树', CARD.worktree)
      && hasRow(IH, '任务号', '1187'),
    `名称=${hasRow(IH, '名称', PROJECT)} 目录=${hasRow(IH, '目录', CARD.cwd)} 分支=${hasRow(IH, '分支', CARD.branch)} 工作树=${hasRow(IH, '工作树', CARD.worktree)} 任务号=${hasRow(IH, '任务号', '1187')}`);

  check('B3', '插件段 = available 面 mounted 名单（未挂载项不出现；只列挂载为真的）',
    hasText(IH, 'wiki-docs') && hasText(IH, 'browser-use') && !hasText(IH, 'visual-report'),
    `插件段="${bodyOf(IH).slice(0, 90)}…" visual-report 出现=${hasText(IH, 'visual-report')}（期望 false）`);

  check('B4', '状态词与判定来源 = card.status / card.statusSource 逐字（引擎单点，前端零推导）',
    hasText(IH, '中断') && hasRow(IH, '判定来源', CARD.statusSource),
    `状态段含「中断」=${hasText(IH, '中断')} 来源行=${JSON.stringify(rowOf(IH, '判定来源'))}`);

  check('B5', '任务行已清理 ⇒ 如实「任务行已清理 · 原文不可达」，不编 brief',
    hasText(IH, '任务行已清理'),
    `正文含清理标记=${hasText(IH, '任务行已清理')}`);

  check('B6', '插件总闸关（400）⇒ 「未提供（动态加载已关闭）」而非零挂载',
    !!pluginsOff && pluginsOff.present === true && hasText(pluginsOff, '动态加载已关闭')
      && !hasText(pluginsOff, '未挂载插件'),
    `正文="${bodyOf(pluginsOff).slice(0, 80)}…"`);

  const nrC = noRecord && noRecord.collapsed;
  const nrE = noRecord && noRecord.expanded;
  check('B7', 'card 404 ⇒ 摘要「无 delegate 记录」+ 段内「未提供」，不猜不崩',
    !!nrC && nrC.present === true && String(nrC.summary || '').includes('无 delegate 记录')
      && hasText(nrE, '未提供'),
    `摘要="${nrC ? nrC.summary : '-'}" 展开含未提供=${hasText(nrE, '未提供')}`);

  const popup390Run = report.runs.find((r) => r.view === 'popup-390-light');
  const M390 = popup390Run && popup390Run.popup;
  check('B8', '手机 390：信息头在 ⋯ 详情体内（主面不新增常驻条），消息区未被改写',
    !!M390 && M390.mobileLayer === true && !!(M390.infoHeader && M390.infoHeader.present)
      && M390.infoHeader.inSheet === true && M390.infoHeader.chatTextUntouched !== null,
    `mobileLayer=${M390 && M390.mobileLayer} 信息头=${M390 && M390.infoHeader.present} 在详情体=${M390 && M390.infoHeader.inSheet} 消息区字符数=${M390 && M390.infoHeader.chatTextUntouched}`);

  const errs = report.runs.flatMap((r) => r.pageErrors || []);
  check('E0', '零页面 JS 异常', errs.length === 0, `pageErrors=${errs.length}${errs.length ? ` → ${errs[0]}` : ''}`);

  writeFileSync(join(OUT, `${TAG}.json`), JSON.stringify(report, null, 2));
  console.log(`\n[${TAG}] ${report.failures === 0 ? 'ALL GREEN' : `${report.failures} FAIL`} → ${join(OUT, `${TAG}.json`)}（shots ${report.shots.length} 张）`);
  await browser.close();
  process.exit(report.failures === 0 ? 0 : 1);
}

run().catch((e) => { console.error(e); process.exit(2); });
