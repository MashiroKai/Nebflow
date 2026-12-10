#!/usr/bin/env node
// panel-restructure.spec.mjs — 裁定 A 线 2：项目面板与 Git 面板重整（单一队列视图 + 共用申请对象）E2E 回归
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import {
  startIsolatedInstance,
  openIsolatedBrowser,
  HOST_PORT,
} from './harness/isolated-browser.mjs';

const EVIDENCE_DIR = 'D:/stand/stand/.stand/tmp/panel-restructure-20261210/evidence';
fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

let checks = 0;
let failures = 0;
function assert(name, cond, extra = '') {
  checks++;
  if (!cond) failures++;
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? ` — ${extra}` : ''}`);
}

const tempRepo = fs.mkdtempSync(path.join(os.tmpdir(), 'stand-pr-e2e-repo-'));
let inst = null;
let prof = null;

try {
  // 1. 初始化真实临时 git 仓库
  execFileSync('git', ['init'], { cwd: tempRepo });
  execFileSync('git', ['config', 'user.email', 'e2e@stand.local'], { cwd: tempRepo });
  execFileSync('git', ['config', 'user.name', 'Stand E2E'], { cwd: tempRepo });
  fs.writeFileSync(path.join(tempRepo, 'AGENTS.md'), '# Stand Panel Restructure E2E\n', 'utf8');
  fs.writeFileSync(path.join(tempRepo, 'README.md'), 'init\n', 'utf8');
  execFileSync('git', ['add', '.'], { cwd: tempRepo });
  execFileSync('git', ['commit', '-m', 'init baseline'], { cwd: tempRepo });
  execFileSync('git', ['branch', '-M', 'feat/base'], { cwd: tempRepo });
  const baseSha = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: tempRepo, encoding: 'utf8' }).trim();

  const wtDir = path.join(tempRepo, '.stand', 'worktrees', 'wt-e2e-1');
  fs.mkdirSync(path.dirname(wtDir), { recursive: true });
  execFileSync('git', ['worktree', 'add', '-b', 'task/e2e-1', wtDir, 'feat/base'], { cwd: tempRepo });
  fs.writeFileSync(path.join(wtDir, 'feature.txt'), 'e2e change\n', 'utf8');
  execFileSync('git', ['add', 'feature.txt'], { cwd: wtDir });
  execFileSync('git', ['commit', '-m', 'e2e task commit'], { cwd: wtDir });
  const srcSha = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: wtDir, encoding: 'utf8' }).trim();

  // 2. 启动隔离后端实例（端口 != 宿主 :6138）
  inst = await startIsolatedInstance({ tag: 'stand-iso-panel-restructure', quiet: false });
  assert('隔离后端起服且端口 != 宿主端口', Boolean(inst.baseUrl) && inst.port !== HOST_PORT, inst.baseUrl);

  const projDir = path.join(inst.home, 'projects', 'cq-demo');
  fs.mkdirSync(projDir, { recursive: true });
  fs.writeFileSync(
    path.join(projDir, 'project.json'),
    JSON.stringify({
      name: 'cq-demo',
      description: 'Panel Restructure E2E',
      workspace: tempRepo,
      agentFile: path.join(tempRepo, 'AGENTS.md'),
      createdAt: Date.now(),
    }, null, 2),
    'utf8'
  );

  prof = await openIsolatedBrowser(inst, { quiet: false });
  await prof.context.route('**/api/neblink/status', async (route) => {
    const resp = await route.fetch();
    const json = await resp.json().catch(() => ({}));
    json.enrollIsolated = true;
    await route.fulfill({ response: resp, json });
  });
  let page = null;
  for (let attempt = 0; attempt < 15; attempt++) {
    try {
      page = await prof.newPage({ login: true });
      break;
    } catch (err) {
      if (!String(err?.message || '').includes('503') || attempt === 14) throw err;
      await new Promise((r) => setTimeout(r, 1000));
    }
  }
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err.message));

  // 3. 真实 POST /changes 入队 & POST /bypass 403 验证
  const apiRes = await page.evaluate(async ({ baseSha, srcSha }) => {
    const post = (url, body) => fetch(url, {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    }).then(async (r) => ({ status: r.status, data: await r.json().catch(() => ({})) }));

    const c1 = await post('/api/projects/cq-demo/changes', {
      taskId: 'task-1042',
      worktreeId: 'wt-e2e-1',
      targetRef: 'feat/base',
      sourceBranch: 'task/e2e-1',
      sourceSha: srcSha,
      specId: 'GIT-HANDOFF-01',
      note: 'Git 面板只读边界与移交门禁',
    });
    const c2 = await post('/api/projects/cq-demo/changes', {
      taskId: 'task-1045',
      worktreeId: 'wt-e2e-2',
      targetRef: 'release/2.4',
      sourceBranch: 'task/e2e-release',
      sourceSha: baseSha,
      specId: 'REL-GATE-02',
      note: '发布前默认配置收敛',
    });
    const c3 = await post('/api/projects/cq-demo/changes', {
      taskId: 'task-1039',
      worktreeId: 'wt-e2e-3',
      targetRef: 'feat/base',
      sourceBranch: 'task/e2e-empty',
      sourceSha: baseSha,
      specId: 'UI-EMPTY-01',
      note: '补齐交付队列空态提示',
    });
    const bypass = await post(`/api/projects/cq-demo/changes/${c1.data.changeId}/bypass`, {});
    return { c1, c2, c3, bypass };
  }, { baseSha, srcSha });

  assert('POST /changes 入队成功 (202)', apiRes.c1.status === 202 && apiRes.c2.status === 202 && apiRes.c3.status === 202);
  assert('POST /bypass 服务端强制拒绝 (403 POLICY_FORBIDDEN)', apiRes.bypass.status === 403 && apiRes.bypass.data?.error === 'POLICY_FORBIDDEN');

  const cqRoot = path.join(tempRepo, '.stand', 'change-queue');
  const patchChange = (id, patch) => {
    const p = path.join(cqRoot, 'changes', `${id}.json`);
    const cur = JSON.parse(fs.readFileSync(p, 'utf8'));
    fs.writeFileSync(p, JSON.stringify({ ...cur, ...patch }, null, 2), 'utf8');
  };
  patchChange(apiRes.c1.data.changeId, { status: 'blocked', reasonCode: 'NEW_FAILURE', detail: 'GIT-HANDOFF-01 failed in sandbox' });
  fs.mkdirSync(path.join(cqRoot, 'attempts'), { recursive: true });
  fs.writeFileSync(
    path.join(cqRoot, 'attempts', 'att-e2e-1.json'),
    JSON.stringify({
      attemptId: 'att-e2e-1',
      changeId: apiRes.c1.data.changeId,
      revision: 1,
      roundNumber: 884,
      sourceSha: srcSha,
      targetBaseSha: baseSha,
      candidateSha: null,
      policyVersion: 1,
      toolchainEnv: 'jdk21',
      gateMode: 'no-new-red',
      outcome: 'failed',
      reasonCode: 'NEW_FAILURE',
      conflictFiles: [],
      newFailures: ['GIT-HANDOFF-01-default'],
      existingFailures: [],
      fixedFailures: [],
      unknownFailures: [],
      unexecutedConstraints: [],
      recordedAt: new Date().toISOString(),
    }, null, 2),
    'utf8'
  );
  patchChange(apiRes.c2.data.changeId, {
    status: 'awaiting_approval',
    reasonCode: 'AWAITING_APPROVAL',
    detail: 'Gate passed; protected branch release/2.4 awaits approval',
    approvedCandidateSha: baseSha,
    approvedPolicyVersion: 1,
  });
  patchChange(apiRes.c3.data.changeId, {
    status: 'landed',
    reasonCode: 'LANDED',
    detail: 'Landed locally to refs/heads/feat/base without push',
  });
  fs.appendFileSync(
    path.join(cqRoot, 'receipts.jsonl'),
    JSON.stringify({
      protocolVersion: 1,
      receiptId: 'rcpt-e2e-1039',
      changeId: apiRes.c3.data.changeId,
      revision: 1,
      roundNumber: 880,
      taskId: 'task-1039',
      worktreeId: 'wt-e2e-3',
      project: 'cq-demo',
      repoId: 'cq-demo',
      targetRef: 'refs/heads/feat/base',
      sourceBranch: 'task/e2e-empty',
      sourceSha: baseSha,
      targetBaseSha: baseSha,
      candidateSha: baseSha,
      policyVersion: 1,
      constraintIds: ['UI-EMPTY-01-default'],
      toolchainEnv: 'jdk21',
      acceptedBy: 'change-engine',
      gateMode: 'no-new-red',
      gateResult: 'passed',
      recordedAt: new Date().toISOString(),
    }) + '\n',
    'utf8'
  );

  // 4. 桌面端 1440x900：打开项目面板，直接呈现顶层 KPI + 规则 chips + 单一队列视图
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
  await page.waitForSelector('#projects-btn', { state: 'visible', timeout: 15000 });
  await page.click('#projects-btn');

  await page.waitForSelector('.cq-top-host [data-cq-panel="cq-demo"]', { timeout: 15000 });
  await page.waitForSelector('#cq-queue-list .cq-queue-item', { timeout: 15000 });
  await page.waitForSelector('[data-cq-cleanup-plan="1"]', { timeout: 10000 });

  const structureCheck = await page.evaluate(() => {
    const pane = document.querySelector('#canvas-content .canvas-tab-pane[data-type="projects"]');
    const hasProjectsViewAttr = pane ? Object.prototype.hasOwnProperty.call(pane.dataset, 'projectsView') : true;
    const perCardSummaryCount = document.querySelectorAll('.project-card .cq-summary-bar, [data-cq-open]').length;
    const branchMergeCount = document.querySelectorAll('.project-branch-merge').length;
    const cardEl = document.querySelector('.project-card[data-project="cq-demo"]');
    const cardStyle = cardEl ? getComputedStyle(cardEl) : null;
    const primaryBtn = cardEl?.querySelector('.project-open-primary') || null;
    const caretBtn = cardEl?.querySelector('.project-open-caret') || null;
    const kpiCount = document.querySelectorAll('.cq-kpi-grid .cq-kpi').length;
    const policyExpandedAttr = document.getElementById('cq-btn-toggle-rehearse')?.getAttribute('aria-expanded');
    const rehearseVisibleInit = Boolean(document.getElementById('cq-rehearse-box'));
    const queueCount = document.querySelectorAll('#cq-queue-list .cq-queue-item').length;
    const firstQueueRect = document.querySelector('#cq-queue-list .cq-queue-item')?.getBoundingClientRect() || null;
    const queueVisibleInViewport = Boolean(firstQueueRect && firstQueueRect.top < window.innerHeight && firstQueueRect.bottom > 0);
    const viewEl = document.querySelector('.cq-view');
    const panelEl = document.querySelector('.cq-panel');
    const viewStyle = viewEl ? getComputedStyle(viewEl) : null;
    const panelStyle = panelEl ? getComputedStyle(panelEl) : null;
    const isOpaque = (bg) => {
      if (!bg || bg === 'transparent') return false;
      const m = bg.match(/rgba?\(([^)]+)\)/);
      if (!m) return true;
      const parts = m[1].split(',').map((s) => Number(s.trim()));
      return parts.length < 4 || parts[3] === 1;
    };
    return {
      hasProjectsViewAttr,
      perCardSummaryCount,
      branchMergeCount,
      cardOpaque: isOpaque(cardStyle?.backgroundColor),
      cardBackdrop: cardStyle?.backdropFilter || 'none',
      hasSplitButtons: Boolean(primaryBtn && caretBtn && primaryBtn !== caretBtn),
      kpiCount,
      policyExpandedAttr,
      rehearseVisibleInit,
      queueCount,
      queueVisibleInViewport,
      backdropFilter: viewStyle?.backdropFilter || 'none',
      viewOpaque: isOpaque(viewStyle?.backgroundColor),
      panelOpaque: isOpaque(panelStyle?.backgroundColor),
    };
  });

  assert('已移除 pane.dataset.projectsView 手工切视图', !structureCheck.hasProjectsViewAttr);
  assert('已移除逐卡动态挂载 (.cq-summary-bar / [data-cq-open])', structureCheck.perCardSummaryCount === 0, `count=${structureCheck.perCardSummaryCount}`);
  assert('已移除项目卡底部裸排分支与合入块 (.project-branch-merge)', structureCheck.branchMergeCount === 0, `count=${structureCheck.branchMergeCount}`);
  assert('项目卡极简实底不透明且具备分离式双按钮 (打开 + 选择编辑器)', structureCheck.cardOpaque && structureCheck.cardBackdrop === 'none' && structureCheck.hasSplitButtons, JSON.stringify(structureCheck));
  assert('规则策略默认折叠为 1 行', structureCheck.policyExpandedAttr === 'false' && !structureCheck.rehearseVisibleInit, JSON.stringify(structureCheck));
  assert('首屏队列直接可见 + 紧凑 KPI 条 + 单一队列视图', structureCheck.kpiCount === 4 && structureCheck.queueCount === 3 && structureCheck.queueVisibleInViewport, JSON.stringify(structureCheck));
  assert('桌面端面板实底不透明（无毛玻璃露底）', structureCheck.backdropFilter === 'none' && structureCheck.viewOpaque && structureCheck.panelOpaque, JSON.stringify(structureCheck));

  // 实拍桌面端亮色 1440x900（先展开一次项目卡可见区，确保交付面板与极简项目卡均入镜）
  await page.locator('.project-card[data-project="cq-demo"]').scrollIntoViewIfNeeded();
  await page.waitForTimeout(100);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-1440-light.png'), fullPage: false });

  // 4b. 验证分离式「打开 / 选择编辑器」双按钮与「选择其他编辑器…」真实后端联动 + 持久化
  const mockEditorPath = path.join(tempRepo, process.platform === 'win32' ? 'mock-editor.cmd' : 'mock-editor.sh');
  fs.writeFileSync(mockEditorPath, process.platform === 'win32' ? '@echo off\r\nexit /b 0\r\n' : '#!/bin/sh\nexit 0\n', 'utf8');
  if (process.platform !== 'win32') fs.chmodSync(mockEditorPath, 0o755);

  await page.click('.project-card[data-project="cq-demo"] .project-open-caret');
  await page.waitForSelector('.project-open-menu [data-open-custom-editor="1"]', { timeout: 5000 });
  const menuOpaque = await page.evaluate(() => {
    const m = document.querySelector('.project-open-menu');
    if (!m) return false;
    const cs = getComputedStyle(m);
    const bg = cs.backgroundColor || '';
    const match = bg.match(/rgba?\(([^)]+)\)/);
    const opaque = !match || match[1].split(',').map((s) => Number(s.trim())).length < 4 || Number(match[1].split(',')[3]) === 1;
    return cs.backdropFilter === 'none' && opaque;
  });
  assert('编辑器下拉菜单实底不透明且包含「选择其他编辑器…」', menuOpaque);

  await page.click('.project-open-menu [data-open-custom-editor="1"]');
  await page.waitForSelector('.project-open-menu .project-custom-editor-input', { state: 'visible', timeout: 5000 });
  await page.fill('.project-open-menu .project-custom-editor-input', mockEditorPath);
  const [customResp] = await Promise.all([
    page.waitForResponse((r) => r.url().includes('/api/projects/cq-demo/open-in-app') && r.request().method() === 'POST'),
    page.click('.project-open-menu .project-custom-editor-submit'),
  ]);
  const customJson = await customResp.json().catch(() => ({}));
  await page.waitForTimeout(100);
  const splitAfterCustom = await page.evaluate(() => ({
    label: document.querySelector('.project-card[data-project="cq-demo"] .project-open-primary-label')?.textContent?.trim() || '',
    stored: localStorage.getItem('stand.projectOpenApp') || '',
  }));
  assert('选择其他编辑器提交成功并持久化至当前打开按钮', customResp.status() === 200 && customJson.opened === true && splitAfterCustom.label.includes('mock-editor') && splitAfterCustom.stored.includes('custom'), JSON.stringify({ status: customResp.status(), customJson, splitAfterCustom }));

  const [directResp] = await Promise.all([
    page.waitForResponse((r) => r.url().includes('/api/projects/cq-demo/open-in-app') && r.request().method() === 'POST'),
    page.click('.project-card[data-project="cq-demo"] .project-open-primary'),
  ]);
  assert('左钮直接用已选自定义编辑器打开工作区 (200)', directResp.status() === 200);

  // 5. 验证项目面板与 Git 面板共用同一申请对象，且 gitVizView 仅保留候选/证据视图
  await page.click('#cq-queue-list .cq-queue-item.is-blocked');
  await page.waitForSelector('#cq-panel-git', { timeout: 5000 });
  const sharedCandidateId = await page.locator('#cq-git-candidate-card').getAttribute('data-selected-change-id');
  assert('从项目面板点击进入 Git 面板指向同一申请对象', sharedCandidateId === apiRes.c1.data.changeId, `selected=${sharedCandidateId}`);

  await page.click('.cq-ev-tab[data-ev-tab="run"]');
  const runEvText = await page.locator('.cq-code-block').innerText();
  assert('三段证据链日志渲染真实 Round #884 与 NEW_FAILURE', runEvText.includes('884') && runEvText.includes('NEW_FAILURE'));

  const bypassBtn = page.locator('[data-cq-action="bypass_gate"]');
  const isDisabled = await bypassBtn.isDisabled();
  const bypassTitle = await bypassBtn.getAttribute('title');
  const disabledNote = await page.locator('.cq-disabled-note').innerText();
  assert('绕过测试按钮禁用状态与原因来自服务端 allowedActions/disabledActions', isDisabled && Boolean(bypassTitle) && Boolean(disabledNote), `disabled=${isDisabled} title=${bypassTitle}`);

  // 验证 gitVizView 仅保留候选/证据视图（无旧热力图/泳道树）
  const gitVizResult = await page.evaluate(async (chgId) => {
    const { openGitViz } = await import('/js/gitVizView.js');
    const pane = document.querySelector('#canvas-content .canvas-tab-pane[data-type="projects"]');
    await openGitViz(pane, 'cq-demo', { changeId: chgId });
    const card = document.querySelector('#cq-git-candidate-card');
    return {
      hasOldHeat: document.querySelectorAll('.gitviz-heat, .gitviz-tree').length,
      cardExists: Boolean(card),
      selectedId: card?.getAttribute('data-selected-change-id') || '',
      hasProjectsView: pane ? Object.prototype.hasOwnProperty.call(pane.dataset, 'projectsView') : true,
    };
  }, apiRes.c2.data.changeId);
  assert('gitVizView 仅保留候选/证据视图且共用同一申请对象', gitVizResult.hasOldHeat === 0 && gitVizResult.selectedId === apiRes.c2.data.changeId && !gitVizResult.hasProjectsView, JSON.stringify(gitVizResult));

  // 实拍桌面端暗色 1440x900
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.waitForTimeout(150);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-1440-dark.png'), fullPage: false });

  // 验证真实 POST /approve 交互
  await page.waitForSelector('[data-cq-action="approve"]', { timeout: 5000 });
  await page.click('[data-cq-action="approve"]');
  await page.waitForSelector('.cq-inline-notice', { timeout: 5000 });
  const noticeText = await page.locator('.cq-inline-notice').innerText();
  const postApproveText = await page.locator('#cq-git-candidate-card').innerText();
  assert('批准受保护分支后服务端状态更新为 待落地 (ready)', postApproveText.includes('待落地'), `notice=${noticeText} | card=${postApproveText.replace(/\s+/g, ' ').slice(0, 100)}`);

  // 6. 移动端 390x844 亮/暗双主题 + 零横向溢出 + 零压盖
  await page.setViewportSize({ width: 390, height: 844 });
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
  await page.waitForTimeout(250);
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await page.waitForSelector('.mobile-page[data-page="workbench"].live .mf-hub-row[data-hub-page="projects"]', { timeout: 10000 });
  await page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="projects"]').click();
  await page.waitForSelector('.mobile-page[data-page="projects"].live .cq-top-host [data-cq-panel="cq-demo"]', { timeout: 10000 });

  const mobileLightMetrics = await page.evaluate(() => {
    const overflow = document.documentElement.scrollWidth > window.innerWidth;
    const headerBtns = [...document.querySelectorAll('.mobile-page[data-page="projects"].live .mobile-page-header button, .mobile-page[data-page="projects"].live .mobile-page-header .mobile-panel-capsule')];
    const topbar = document.querySelector('.mobile-page[data-page="projects"].live .cq-topbar');
    const topbarRect = topbar ? topbar.getBoundingClientRect() : null;
    const overlaps = (a, b) => Boolean(a && b) && a.x < b.x + b.width && a.x + a.width > b.x && a.y < b.y + b.height && a.y + a.height > b.y;
    const hasHeaderOverlap = headerBtns.some((el) => {
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0 && overlaps(r, topbarRect);
    });
    return { overflow, hasHeaderOverlap, scrollWidth: document.documentElement.scrollWidth, innerWidth: window.innerWidth };
  });
  assert('移动端亮色 (390x844) 零横向溢出且顶栏无压盖', !mobileLightMetrics.overflow && !mobileLightMetrics.hasHeaderOverlap, JSON.stringify(mobileLightMetrics));
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-light.png'), fullPage: false });

  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.waitForTimeout(150);
  const mobileDarkOverflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  assert('移动端暗色 (390x844) 零横向溢出', !mobileDarkOverflow);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-dark.png'), fullPage: false });

  assert('浏览器零 pageerror', pageErrors.length === 0, pageErrors.join('; '));
  assert('宿主端口零请求命中', prof.hostHits.length === 0, `hits=${prof.hostHits.length}`);
} finally {
  if (prof) await prof.close().catch(() => {});
  if (inst) await inst.close().catch(() => {});
  fs.rmSync(tempRepo, { recursive: true, force: true });
}

console.log(`\nSummary: ${checks - failures}/${checks} passed`);
if (failures > 0) process.exit(1);
