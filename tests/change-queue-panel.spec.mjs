#!/usr/bin/env node
// change-queue-panel.spec.mjs — P4 变更申请/验收队列双面板真实隔离后端 E2E
//
// 验证：
//   1. 真实隔离 JVM 后端（独立端口 + 独立临时目录，零触碰宿主 :6138 与 D:\stand-data）
//   2. 真实 /api/projects/:name/changes 与 /cleanup-plan 投影渲染（零假数据）
//   3. 服务端禁止 POST /bypass（403 POLICY_FORBIDDEN）且前端「绕过测试强制落地」禁用状态与原因来自 allowedActions / disabledActions
//   4. KPI 条、四步预演、队列筛选、B+S→M 模型、三段证据链、批准操作（POST /approve）
//   5. 桌面端（1280x800）与移动端（390x844）亮/暗双主题实拍截图，零横向溢出、零 pageerror

import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import {
  startIsolatedInstance,
  openIsolatedBrowser,
  HOST_PORT,
} from './harness/isolated-browser.mjs';

const EVIDENCE_DIR = 'D:/stand/stand/.stand/tmp/change-queue-p4-20261208/evidence';
fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

let checks = 0;
let failures = 0;
function assert(name, cond, extra = '') {
  checks++;
  if (!cond) failures++;
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? ` — ${extra}` : ''}`);
}

const tempRepo = fs.mkdtempSync(path.join(os.tmpdir(), 'stand-cq-e2e-repo-'));
let inst = null;
let prof = null;

try {
  // 1. 初始化真实临时 git 仓库
  execFileSync('git', ['init'], { cwd: tempRepo });
  execFileSync('git', ['config', 'user.email', 'e2e@stand.local'], { cwd: tempRepo });
  execFileSync('git', ['config', 'user.name', 'Stand E2E'], { cwd: tempRepo });
  fs.writeFileSync(path.join(tempRepo, 'AGENTS.md'), '# Stand CQ E2E\n', 'utf8');
  fs.writeFileSync(path.join(tempRepo, 'README.md'), 'init\n', 'utf8');
  execFileSync('git', ['add', '.'], { cwd: tempRepo });
  execFileSync('git', ['commit', '-m', 'init baseline'], { cwd: tempRepo });
  execFileSync('git', ['branch', '-M', 'feat/base'], { cwd: tempRepo });
  const baseSha = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: tempRepo, encoding: 'utf8' }).trim();

  // 创建一个真实托管 worktree 供 /cleanup-plan 扫描
  const wtDir = path.join(tempRepo, '.stand', 'worktrees', 'wt-e2e-1');
  fs.mkdirSync(path.dirname(wtDir), { recursive: true });
  execFileSync('git', ['worktree', 'add', '-b', 'task/e2e-1', wtDir, 'feat/base'], { cwd: tempRepo });
  fs.writeFileSync(path.join(wtDir, 'feature.txt'), 'e2e change\n', 'utf8');
  execFileSync('git', ['add', 'feature.txt'], { cwd: wtDir });
  execFileSync('git', ['commit', '-m', 'e2e task commit'], { cwd: wtDir });
  const srcSha = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: wtDir, encoding: 'utf8' }).trim();

  // 2. 启动隔离后端实例
  inst = await startIsolatedInstance({ tag: 'stand-iso-cq-p4', quiet: false });
  assert('隔离后端起服且端口 ≠ 宿主端口', Boolean(inst.baseUrl) && inst.port !== HOST_PORT, inst.baseUrl);

  // 在隔离 home 注册项目 cq-demo
  const projDir = path.join(inst.home, 'projects', 'cq-demo');
  fs.mkdirSync(projDir, { recursive: true });
  fs.writeFileSync(
    path.join(projDir, 'project.json'),
    JSON.stringify({
      name: 'cq-demo',
      description: 'Change Queue P4 Isolated E2E',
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
  const page = await prof.newPage({ login: true });
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err.message));

  // 3. 通过真实 POST /api/projects/cq-demo/changes 入队 3 条变更并验证 /bypass 403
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

  // 将 3 条变更分别置为 blocked（含真实 Attempt）、awaiting_approval、landed（含真实 Receipt）以覆盖完整队列投影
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

  // 4. 打开项目面板 → 进入交付队列双面板
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.waitForSelector('#projects-btn', { state: 'visible', timeout: 15000 });
  await page.waitForTimeout(300);
  await page.click('#projects-btn');

  await page.waitForSelector('[data-cq-open="cq-demo"]', { timeout: 15000 });
  await page.click('[data-cq-open="cq-demo"]');
  await page.waitForSelector('[data-cq-panel="cq-demo"]', { timeout: 10000 });
  await page.waitForSelector('[data-cq-cleanup-plan="1"]', { timeout: 10000 });

  // 断言桌面端 projects 面板独占右栏（无 plugins 等其他 tab-pane 同屏），且顶栏胶囊与内容零重叠
  const desktopLayout = await page.evaluate(() => {
    const panes = [...document.querySelectorAll('#canvas-content .canvas-tab-pane')];
    const visibleOtherPanes = panes
      .filter((p) => p.dataset.type !== 'projects')
      .filter((p) => {
        const r = p.getBoundingClientRect();
        return getComputedStyle(p).display !== 'none' && r.height > 0;
      }).length;
    const projPane = document.querySelector('#canvas-content .canvas-tab-pane[data-type="projects"]');
    const content = document.getElementById('canvas-content');
    const canvasTitle = document.querySelector('#canvas-panel .canvas-title');
    const navBar = projPane?.querySelector('.flowmap-nav-bar');
    const topbar = projPane?.querySelector('.cq-topbar');
    const rect = (el) => (el ? el.getBoundingClientRect().toJSON() : null);
    return {
      visibleOtherPanes,
      projRect: rect(projPane),
      contentRect: rect(content),
      canvasTitleRect: rect(canvasTitle),
      navBarRect: rect(navBar),
      topbarRect: rect(topbar),
    };
  });
  assert('桌面端进入项目交付后右栏仅 projects 面板可见（无插件面板同屏拼装）', desktopLayout.visibleOtherPanes === 0, `visibleOther=${desktopLayout.visibleOtherPanes}`);
  assert(
    '桌面端悬浮胶囊与导航条、正文顶栏三层零重叠',
    Boolean(desktopLayout.navBarRect && desktopLayout.topbarRect)
      && desktopLayout.navBarRect.top >= (desktopLayout.canvasTitleRect?.bottom ?? 0) - 1
      && desktopLayout.topbarRect.top >= desktopLayout.navBarRect.bottom - 1,
    JSON.stringify({
      titleBottom: desktopLayout.canvasTitleRect?.bottom,
      navTop: desktopLayout.navBarRect?.top,
      navBottom: desktopLayout.navBarRect?.bottom,
      topbarTop: desktopLayout.topbarRect?.top,
    })
  );

  // 验证项目面板 KPI、四步预演、筛选与 /cleanup-plan
  const kpiText = await page.locator('.cq-kpi-grid').innerText();
  assert('KPI 渲染真实基线与计数', kpiText.includes('feat/base') && kpiText.includes('可回收'), kpiText.replace(/\s+/g, ' ').slice(0, 120));

  await page.click('.cq-step[data-step="1"]');
  const stepDetail = await page.locator('#cq-step-detail').innerText();
  assert('四步规则预演可交互切换', stepDetail.includes('02 · 候选验收'));

  await page.click('.cq-filter-btn[data-filter="blocked"]');
  const blockedCount = await page.locator('#cq-queue-list .cq-queue-item').count();
  assert('交付队列筛选 "需要处理" 精确过滤为 1 项', blockedCount === 1, `count=${blockedCount}`);
  await page.click('.cq-filter-btn[data-filter="all"]');

  // 实拍桌面端亮色截图（项目面板）
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-project-light.png'), fullPage: false });

  // 切换到 Git 面板查看阻断项
  await page.click('#cq-queue-list .cq-queue-item.is-blocked button');
  await page.waitForSelector('#cq-panel-git', { timeout: 5000 });

  // 验证三段证据链切换
  await page.click('.cq-ev-tab[data-ev-tab="test"]');
  const testEvText = await page.locator('.cq-ev-panel').innerText();
  assert('三段证据链 2. 行为测试渲染真实选择器', testEvText.includes('GIT-HANDOFF-01-default'));
  await page.click('.cq-ev-tab[data-ev-tab="run"]');
  const runEvText = await page.locator('.cq-ev-panel').innerText();
  assert('三段证据链 3. 本轮证据渲染真实 Round #884', runEvText.includes('884') && runEvText.includes('NEW_FAILURE'));

  // 验证「绕过测试强制落地」按钮禁用且原因来自服务端 disabledActions
  const bypassBtn = page.locator('[data-cq-action="bypass_gate"]');
  const isDisabled = await bypassBtn.isDisabled();
  const bypassTitle = await bypassBtn.getAttribute('title');
  const bypassText = await bypassBtn.innerText();
  assert(
    '绕过测试强制落地按钮由服务端 allowedActions/disabledActions 驱动禁用',
    isDisabled && Boolean(bypassTitle) && bypassText.includes('策略禁止'),
    `disabled=${isDisabled} title=${bypassTitle}`
  );

  // 实拍桌面端亮/暗截图（Git 面板）
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-git-light.png'), fullPage: false });
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.waitForTimeout(150);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-git-dark.png'), fullPage: false });

  // 切换到待批准项并验证真实 POST /approve
  await page.click(`.cq-cand-pill[data-cand-id="${apiRes.c2.data.changeId}"]`);
  await page.waitForSelector('[data-cq-action="approve"]', { timeout: 5000 });
  await page.click('[data-cq-action="approve"]');
  await page.waitForSelector('.cq-inline-notice', { timeout: 5000 });
  const postApproveText = await page.locator('#cq-git-candidate-card').innerText();
  assert('批准受保护分支后服务端状态更新为 待落地 (ready)', postApproveText.includes('待落地'), postApproveText.replace(/\s+/g, ' ').slice(0, 100));

  // 移动端窄窗（390x844）亮/暗双主题截图 + 零横向溢出检查
  await page.setViewportSize({ width: 390, height: 844 });
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
  await page.waitForTimeout(250);
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await page.waitForSelector('.mobile-page[data-page="workbench"].live .mf-hub-row[data-hub-page="projects"]', { timeout: 10000 });
  await page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="projects"]').click();
  await page.waitForSelector('.mobile-page[data-page="projects"].live [data-cq-open="cq-demo"]', { timeout: 10000 });
  await page.locator('.mobile-page[data-page="projects"].live [data-cq-open="cq-demo"]').click();
  await page.waitForSelector('.mobile-page[data-page="projects"] [data-cq-panel="cq-demo"]', { timeout: 10000 });
  await page.locator('.mobile-page[data-page="projects"] #cq-tab-git').click();
  await page.waitForSelector('.mobile-page[data-page="projects"] #cq-panel-git', { timeout: 5000 });

  // 校验手机端悬浮顶栏按钮/胶囊与面板内容 boundingBox 零重叠
  const mobileChromeBoxes = [];
  const chromeLocators = page.locator('.mobile-page[data-page="projects"].live .mobile-page-header button, .mobile-page[data-page="projects"].live .mobile-page-header .mobile-panel-capsule, .mobile-page[data-page="projects"].live .mobile-page-header .g2-fab');
  const chromeCount = await chromeLocators.count();
  for (let i = 0; i < chromeCount; i += 1) {
    const el = chromeLocators.nth(i);
    if (await el.isVisible()) {
      const box = await el.boundingBox();
      if (box && box.width > 0 && box.height > 0) mobileChromeBoxes.push(box);
    }
  }
  const mobileTopbarBox = await page.locator('.mobile-page[data-page="projects"].live .cq-topbar').boundingBox();
  const mobileTitleBox = await page.locator('.mobile-page[data-page="projects"].live .cq-title').boundingBox();
  const overlaps = (a, b) => Boolean(a && b)
    && a.x < b.x + b.width
    && a.x + a.width > b.x
    && a.y < b.y + b.height
    && a.y + a.height > b.y;
  const chromeOverlapsContent = mobileChromeBoxes.some((cb) => overlaps(cb, mobileTopbarBox) || overlaps(cb, mobileTitleBox));
  assert(
    '手机端悬浮顶栏按钮/胶囊与面板内容 boundingBox 零重叠',
    mobileChromeBoxes.length > 0 && Boolean(mobileTopbarBox) && !chromeOverlapsContent,
    JSON.stringify({ chrome: mobileChromeBoxes, topbar: mobileTopbarBox, title: mobileTitleBox })
  );

  const mobileLightOverflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  assert('移动端亮色窄窗 (390px) 零横向溢出', !mobileLightOverflow);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-git-light.png'), fullPage: false });

  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.waitForTimeout(150);
  const mobileDarkOverflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  assert('移动端暗色窄窗 (390px) 零横向溢出', !mobileDarkOverflow);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-git-dark.png'), fullPage: false });

  assert('浏览器零 pageerror', pageErrors.length === 0, pageErrors.join('; '));
  assert('宿主端口零请求命中', prof.hostHits.length === 0, `hits=${prof.hostHits.length}`);
} finally {
  if (prof) await prof.close().catch(() => {});
  if (inst) await inst.close().catch(() => {});
  fs.rmSync(tempRepo, { recursive: true, force: true });
}

console.log(`\nSummary: ${checks - failures}/${checks} passed`);
if (failures > 0) process.exit(1);
