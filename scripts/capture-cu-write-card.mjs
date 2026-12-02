#!/usr/bin/env node
// capture-cu-write-card.mjs — 写类确认卡（cu-write-card 批）真机对照图采集（真 Chromium，零端口）
//
// 场景 = 作者认可的确认卡样张（assets/20261202_cu-write-confirm-card/card-confirm-{light,dark}.png）
// 的**实施后像素**：desktop_type 卡（动作摘要 + 门控行 + scope 行 + 问句「允许这次桌面键入吗？」
// + 允许执行/拒绝 + 卡尾宿主前置校验注）。明暗双主题各一张，供与样张并排对照。
//
// 用法：node scripts/capture-cu-write-card.mjs --out=<dir>
// 产物：<out>/cu-write-card-{light,dark}.png
//
// 🔴 零端口零进程：走 scripts/lib/visual-harness.mjs 的 page.route 打桩 + MockWS frame 注入
// （capture-focus-ring.mjs:101 perm 场景同款先例）。

import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, launchBrowser, createSession } from './lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const arg = (k, d) => (argv.find((a) => a.startsWith(`--${k}=`)) || '').slice(k.length + 3) || d;
const OUT = arg('out', join(tmpdir(), 'cu-write-card-captures'));
const ROOT = fileURLToPath(new URL('..', import.meta.url));

mkdirSync(OUT, { recursive: true });

// 样张场景逐字复刻（desktop_type · cubu-probe 测试窗 · 第 1 次/上限 3 · 120s）。
// 键入正文给的是样张外的占位值——它**不上卡**（脱敏红线），卡上只有 chars 计数。
const WRITE_FRAME = {
  type: 'askPermission', sessionId: 'visual-root', toolName: 'desktop_type',
  summary: '', dangerLevel: 2, requestId: 'req-cu-write-1', safetyMode: 'ask-edits',
  sourceAgent: 'delegate-cubu-demo', sourceSession: 'cubu-design-probe',
  input: { app: 'cubu-probe', window: 'cubu-probe 测试窗', text: 'cubu-probe 测试正文（值本体不上卡）' },
  permDetail: {
    tool: 'desktop_type',
    command: 'desktop_type\n  app     = "cubu-probe"\n  window  = "cubu-probe 测试窗"\n  chars   = （12 字符 · 摘要脱敏）\n  focus   = 窗口内当前焦点控件\n  audit   = events/desktop-write.jsonl',
    risky: true,
    reason: {
      gate: 'DesktopWriteGate', ruleId: 'desktop.write-needs-confirm',
      label: '写类门控 · 逐条确认', level: 2, levelRuleId: 'desktop.write',
      levelLabel: '桌面键入（desktop_type）', safetyMode: 'ask-edits'
    },
    scope: null,
    diff: null,
    write: { verb: 'desktop_type', sessionCount: 1, breakerLimit: 3, timeoutSec: 120, scope: 'single-action' }
  }
};

const pw = loadPlaywright();
const { browser, label: browserLabel } = await launchBrowser(pw.mod, {});
const results = [];

for (const theme of ['light', 'dark']) {
  const session = await createSession(browser, {
    colorScheme: theme,
    apiStubs: {
      '/api/agents': { body: { agents: [] } },
      '/api/projects': { body: { projects: [{ id: 'p1', name: 'nebflow-stand', path: '/w/nebflow-stand' }] } },
    },
  });
  const { page, frame } = session;
  await session.boot({ config: { llm: { providers: {} }, features: { friends: false } } });
  await page.evaluate((t) => document.documentElement.setAttribute('data-theme', t), theme);
  await page.waitForTimeout(250);
  await frame(WRITE_FRAME);
  await page.waitForTimeout(600);
  const ok = await page.evaluate(() => {
    const box = document.querySelector('.option-box');
    if (!box) return false;
    // 卡内事实位逐项断言（采到 = 断言过，不拿没核对的图充数）：
    const text = box.textContent || '';
    return {
      summaryNote: text.includes('动作摘要'),
      summaryBody: text.includes('desktop_type') && text.includes('events/desktop-write.jsonl'),
      gateRow: text.includes('写类门控 · 逐条确认') && text.includes('本会话第 1 次 / 熔断上限 3 次'),
      scopeRow: text.includes('single-action') && text.includes('120s 未决自动拒绝'),
      question: text.includes('允许这次桌面键入吗？'),
      allowBtn: [...box.querySelectorAll('button')].some((b) => b.textContent === '允许执行'),
      denyBtn: [...box.querySelectorAll('button')].some((b) => b.textContent === '拒绝'),
      footNote: text.includes('宿主名单前置校验'),
      // 脱敏红线：键入正文占位值不得出现在卡面任何位置
      noLeak: !text.includes('值本体不上卡'),
      bannerVerb: (document.querySelector('.perm-danger-banner')?.textContent || '').includes('桌面键入（desktop_type）'),
    };
  });
  if (!ok) {
    results.push({ theme, captured: false });
    await session.close();
    continue;
  }
  const row = await page.$('.row.ai');
  const buf = await row.screenshot({ animations: 'disabled' });
  const file = join(OUT, `cu-write-card-${theme}.png`);
  writeFileSync(file, buf);
  results.push({ theme, captured: true, file, assertions: ok });
  await session.close();
}
await browser.close();

console.log(`browser: ${browserLabel}`);
let failed = 0;
for (const r of results) {
  if (!r.captured) { console.log(`  ${r.theme}: 卡未上屏`); failed++; continue; }
  const bad = Object.entries(r.assertions).filter(([, v]) => !v).map(([k]) => k);
  if (bad.length) { console.log(`  ${r.theme}: 断言未过 ${bad.join(',')} → ${r.file}`); failed++; }
  else console.log(`  ${r.theme}: 断言全过 → ${r.file}`);
}
process.exit(failed ? 1 : 0);
