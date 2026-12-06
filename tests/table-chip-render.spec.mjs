// table-chip-render.spec.mjs — GFM 表格单元格内 {{delegate:...}} / {{msg:...}} 引用芯片渲染与交互验收
//
// 运行：node tests/table-chip-render.spec.mjs
//      ENGINE=chromium node tests/table-chip-render.spec.mjs
// 可选 env：PORT=8359、SHOTS_DIR=<dir>

import { chromium, webkit } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB_DIR = resolve(ROOT, 'src/main/resources/web');
const FIXTURE = join(HERE, 'fixtures', 'delegate-ref-card', 'harness.html');
const PORT = Number(process.env.PORT || 8359);
const BASE = `http://127.0.0.1:${PORT}`;
const SHOTS_DIR = process.env.SHOTS_DIR || resolve(ROOT, '..', '..', 'tmp', 'table-chip-render-20261206', 'evidence');
const ENGINES = (process.env.ENGINE || 'chromium').split('+');

const DELEGATE_A = 'delegate-nebflow-fa90c768';
const DELEGATE_B = 'delegate-nebflow-cba11582';
const DELEGATE_C = 'delegate-nebflow-1a2b3c4d';

const CARD_DB = {
  [DELEGATE_A]: {
    found: true, id: DELEGATE_A, name: '后台对话跳动',
    title: '后台智能体对话面板跳动',
    taskNo: '4101', executor: 'nebflow', project: 'stand', cwd: 'D:/stand/stand',
    branch: '', worktree: '', createdAt: 1764900000000,
    continuation: `delegate:${DELEGATE_A}`,
    status: 'running', statusSource: 'agent-registry', statusAt: 1764900000000,
    completedAt: null, liveRunning: true, archived: false,
    errorFirstLine: '', resultSummary: '',
    brief: '修复后台智能体对话面板跳动。', briefChars: 14, briefPresent: true,
    taskRowPresent: true, verdict: null,
  },
  [DELEGATE_B]: {
    found: true, id: DELEGATE_B, name: '',
    title: '远程Git视图',
    taskNo: '4102', executor: 'nebflow', project: 'stand', cwd: 'D:/stand/stand',
    branch: '', worktree: '', createdAt: 1764900000000,
    continuation: `delegate:${DELEGATE_B}`,
    status: 'completed', statusSource: 'task-row', statusAt: 1764903600000,
    completedAt: 1764903600000, liveRunning: false, archived: false,
    errorFirstLine: '', resultSummary: '已修复 git-graph 409。',
    brief: '修复远程 Git 视图 409。', briefChars: 14, briefPresent: true,
    taskRowPresent: true, verdict: null,
  },
  [DELEGATE_C]: {
    found: true, id: DELEGATE_C, name: '引用卡片批',
    title: '引用卡片批',
    taskNo: '4103', executor: 'nebflow', project: 'stand', cwd: 'D:/stand/stand',
    branch: '', worktree: '', createdAt: 1764900000000,
    continuation: `delegate:${DELEGATE_C}`,
    status: 'completed', statusSource: 'task-row', statusAt: 1764903600000,
    completedAt: 1764903600000, liveRunning: false, archived: false,
    errorFirstLine: '', resultSummary: '已完成。',
    brief: '引用卡片批。', briefChars: 6, briefPresent: true,
    taskRowPresent: true, verdict: null,
  },
};

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8', '.json': 'application/json',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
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

let pass = 0;
const fails = [];
function ok(cond, label) {
  if (cond) { pass++; console.log(`  PASS ${label}`); }
  else { fails.push(label); console.error(`  FAIL ${label}`); }
}
const eq = (a, b, label) => ok(Object.is(a, b) || a === b, `${label} (expected=${JSON.stringify(b)}, got=${JSON.stringify(a)})`);

async function boot(browser, { viewport, colorScheme = 'light' }) {
  const ctx = await browser.newContext({ viewport, colorScheme, locale: 'zh-CN', reducedMotion: 'reduce' });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });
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
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ state: 'ready', title: '派单摘要', summary: '表格内芯片点击查看详情。', source: 'small-llm', model: 'gpt-6-luna', enabled: true }),
      });
    }
    const card = CARD_DB[id];
    return r.fulfill({
      status: card ? 200 : 404,
      contentType: 'application/json',
      body: JSON.stringify(card || { found: false, id, reason: 'no-record' }),
    });
  });
  await page.goto(`${BASE}/harness.html?sid=${encodeURIComponent('table-chip-render-session')}`);
  await page.waitForFunction(() => document.title === 'harness-ready');
  return { ctx, page, errors };
}

const MD_SAMPLE = [
  '两件事都已派单，下面是派单汇总：',
  '',
  '| 问题 | 派单 |',
  '| --- | --- |',
  `| 后台智能体对话面板跳动 | {{delegate:${DELEGATE_A}\\|后台对话跳动}} |`,
  `| Git 视图报 \`git-graph 409\` | {{delegate:${DELEGATE_B}}} |`,
  `| 兼容未转义竖线 | {{delegate:${DELEGATE_C}|引用卡片批}} |`,
  '| 消息牌转义竖线 | {{msg:12345678-000001\\|输入统一令}} |',
  '| 残牌兜底 | [引用未能解析：{{msg:deadbeef-000002\\|残牌}}] 原因：已清理 |',
  `| 表格内行内代码 | \`{{delegate:${DELEGATE_A}\\|代码内不替换}}\` |`,
  '',
  `正文外引用：{{delegate:${DELEGATE_A}|后台对话跳动}} 与 {{msg:12345678-000001|正文消息}}`,
  '',
  `- 列表内：{{delegate:${DELEGATE_B}}}`,
  '',
  `> 引用块内：{{delegate:${DELEGATE_C}|引用卡片批}}`,
  '',
  '```markdown',
  `{{delegate:${DELEGATE_A}|围栏内不替换}}`,
  '{{msg:12345678-000001|围栏内消息}}',
  '```',
].join('\n');

mkdirSync(SHOTS_DIR, { recursive: true });

for (const engineName of ENGINES) {
  console.log(`\n=== [${engineName}] ===`);
  const browser = await ({ chromium, webkit }[engineName]).launch();
  try {
    // Desktop 1440x900
    {
      const { ctx, page, errors } = await boot(browser, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
      await page.evaluate((md) => window.__renderAI(md), MD_SAMPLE);

      const inspect = await page.evaluate(() => {
        const bubble = document.querySelector('.bubble.ai');
        const table = bubble.querySelector('table');
        const thCount = table ? table.querySelectorAll('thead th').length : 0;
        const bodyRows = table ? Array.from(table.querySelectorAll('tbody tr')) : [];
        const tdCounts = bodyRows.map((tr) => tr.querySelectorAll('td').length);
        const tdChips = table ? Array.from(table.querySelectorAll('td .delegate-ref-chip')).map((c) => ({
          id: c.dataset.delegateId || '',
          ref: c.dataset.delegateRef || '',
          text: c.textContent || '',
        })) : [];
        const tdMsgChips = table ? Array.from(table.querySelectorAll('td .msg-token-chip')).map((c) => ({
          token: c.dataset.msgToken || '',
          text: c.textContent || '',
        })) : [];
        const tdFallbacks = table ? Array.from(table.querySelectorAll('td .msg-token-fallback')).map((c) => c.textContent || '') : [];
        const tableClone = table ? table.cloneNode(true) : null;
        if (tableClone) tableClone.querySelectorAll('code').forEach((el) => el.remove());
        const tableProseText = tableClone ? tableClone.textContent || '' : '';
        const codeChips = bubble.querySelectorAll('code .delegate-ref-chip, pre .delegate-ref-chip, code .msg-token-chip, pre .msg-token-chip').length;
        const inlineCodeText = Array.from(bubble.querySelectorAll('td code')).map((c) => c.textContent || '').join(' | ');
        const preText = Array.from(bubble.querySelectorAll('pre')).map((p) => p.textContent || '').join('\n');
        const outsideChips = Array.from(bubble.querySelectorAll(':scope > p .delegate-ref-chip, :scope > ul .delegate-ref-chip, :scope > blockquote .delegate-ref-chip')).length;
        return { thCount, tdCounts, tdChips, tdMsgChips, tdFallbacks, tableProseText, codeChips, inlineCodeText, preText, outsideChips };
      });

      eq(inspect.thCount, 2, `${engineName} table header columns == 2`);
      ok(inspect.tdCounts.length === 6 && inspect.tdCounts.every((n) => n === 2), `${engineName} every table body row has 2 cells (got ${JSON.stringify(inspect.tdCounts)})`);
      eq(inspect.tdChips.length, 3, `${engineName} table has 3 delegate-ref-chip elements`);
      eq(inspect.tdChips[0]?.id, DELEGATE_A, `${engineName} first table chip id`);
      eq(inspect.tdChips[0]?.ref, `{{delegate:${DELEGATE_A}|后台对话跳动}}`, `${engineName} first table chip canonical data-delegate-ref`);
      eq(inspect.tdChips[0]?.text, '后台对话跳动', `${engineName} first table chip label`);
      eq(inspect.tdChips[1]?.id, DELEGATE_B, `${engineName} bare table chip id`);
      eq(inspect.tdChips[2]?.id, DELEGATE_C, `${engineName} unescaped-pipe table chip id`);
      ok(!inspect.tableProseText.includes('{{delegate:') && !inspect.tableProseText.includes('{{msg:'), `${engineName} no leaked {{delegate:/{{msg: in table prose`);
      ok(inspect.inlineCodeText.includes(`{{delegate:${DELEGATE_A}\\|代码内不替换}}`) || inspect.inlineCodeText.includes(`{{delegate:${DELEGATE_A}|代码内不替换}}`), `${engineName} inline code inside table preserves {{delegate:...}}`);
      eq(inspect.tdMsgChips.length, 1, `${engineName} table has 1 msg-token-chip`);
      eq(inspect.tdMsgChips[0]?.token, '{{msg:12345678-000001|输入统一令}}', `${engineName} table msg-token-chip canonical data-msg-token`);
      eq(inspect.tdMsgChips[0]?.text, '输入统一令', `${engineName} table msg-token-chip label`);
      eq(inspect.tdFallbacks.length, 1, `${engineName} table unresolved-quote fallback rendered`);
      eq(inspect.codeChips, 0, `${engineName} zero chips inside code/pre`);
      ok(inspect.preText.includes(`{{delegate:${DELEGATE_A}|围栏内不替换}}`), `${engineName} fenced code preserves {{delegate:...}}`);
      eq(inspect.outsideChips, 3, `${engineName} outside-table chips (p/ul/blockquote) preserved`);

      // Click first chip in table and verify popover opens
      await page.locator(`td .delegate-ref-chip[data-delegate-id="${DELEGATE_A}"]`).first().click();
      await page.waitForFunction(() => {
        const p = document.querySelector('.delegate-ref-pop');
        return p && p.dataset.state === 'ok';
      });
      const card = await page.evaluate(() => window.__card());
      ok(card && card.state === 'ok' && card.id === DELEGATE_A, `${engineName} clicking table delegate chip opens card`);
      eq(card && card.token, `{{delegate:${DELEGATE_A}|后台对话跳动}}`, `${engineName} card token canonical`);

      await page.screenshot({ path: join(SHOTS_DIR, `table-chip-desktop-1440x900-${engineName}.png`) });
      eq(errors.length, 0, `${engineName} desktop zero console/page errors`);
      await ctx.close();
    }

    // Mobile 390x844
    {
      const { ctx, page, errors } = await boot(browser, { viewport: { width: 390, height: 844 }, colorScheme: 'dark' });
      await page.evaluate((md) => window.__renderAI(md), MD_SAMPLE);
      await page.locator(`td .delegate-ref-chip[data-delegate-id="${DELEGATE_A}"]`).first().click();
      await page.waitForFunction(() => {
        const p = document.querySelector('.delegate-ref-pop');
        return p && p.dataset.state === 'ok';
      });
      const mobileCard = await page.evaluate(() => window.__card());
      ok(mobileCard && mobileCard.rect.left >= 0 && mobileCard.rect.right <= 390, `${engineName} mobile card stays within 390px viewport`);
      await page.screenshot({ path: join(SHOTS_DIR, `table-chip-mobile-390x844-${engineName}.png`) });
      eq(errors.length, 0, `${engineName} mobile zero console/page errors`);
      await ctx.close();
    }
  } finally {
    await browser.close();
  }
}

webServer.close();
console.log(`\nSummary: ${pass} PASS, ${fails.length} FAIL`);
if (fails.length) {
  console.error('Failed checks:', fails);
  process.exit(1);
}
