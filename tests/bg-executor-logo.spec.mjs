// bg-executor-logo.spec.mjs — Regression test for built-in executor logo in background panel
// Tests desktop (1440x900) and mobile (390x844) in both light and dark themes.
import { mkdirSync } from 'node:fs';
import { join, isAbsolute } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const WEB_ROOT = valOf('--web-root', 'src/main/resources/web');
const OUT = valOf('--out', 'D:/stand/stand/.stand/tmp/fix-bg-executor-logo-20261210/evidence');

setWebRoot(isAbsolute(WEB_ROOT) ? WEB_ROOT : join(ROOT, WEB_ROOT));
mkdirSync(OUT, { recursive: true });

const ROOT_SID = 'visual-root';
const CLOCK = 1793940000000;

const ROWS = [
  { id: 'delegate-nebflow', name: 'built-in-nebflow', title: 'Built-in Executor (nebflow)', taskId: '201', executor: 'nebflow', project: 'stand', parentSessionId: ROOT_SID, createdAt: CLOCK - 60000 },
  { id: 'delegate-stand', name: 'built-in-stand', title: 'Built-in Executor (stand)', taskId: '202', executor: 'stand', project: 'stand', parentSessionId: ROOT_SID, createdAt: CLOCK - 120000 },
  { id: 'delegate-claude', name: 'ext-claude', title: 'Claude Code Executor', taskId: '203', executor: 'claude-code', project: 'stand', parentSessionId: ROOT_SID, createdAt: CLOCK - 180000 },
  { id: 'delegate-codex', name: 'ext-codex', title: 'Codex Executor', taskId: '204', executor: 'codex', project: 'stand', parentSessionId: ROOT_SID, createdAt: CLOCK - 240000 },
];

const AGENTS = ROWS.map((r) => ({
  rootSessionId: ROOT_SID,
  sessionId: r.id,
  agentId: r.id,
  name: r.name,
  task: r.title,
  kind: 'Delegate',
  status: 'Processing',
  startedAt: r.createdAt,
  retryCount: 0,
  project: '',
}));

const VIEWS = [
  { id: '1440-light', width: 1440, height: 900, theme: 'light' },
  { id: '1440-dark', width: 1440, height: 900, theme: 'dark' },
  { id: '390-light', width: 390, height: 844, theme: 'light' },
  { id: '390-dark', width: 390, height: 844, theme: 'dark' },
];

function assert(cond, msg) {
  if (!cond) throw new Error('ASSERT FAIL: ' + msg);
}

async function run() {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  console.log(`[bg-executor-logo] browser=${label} root=${WEB_ROOT}`);
  let passed = 0;

  try {
    for (const v of VIEWS) {
      const s = await createSession(browser, {
        width: v.width,
        height: v.height,
        colorScheme: v.theme,
        clock: CLOCK,
        apiStubs: {
          '/api/delegates': { body: { rows: ROWS } },
          '/api/subagent-tasks': { body: { tasks: [] } },
          '/api/plugins': { body: { plugins: [] } },
          '/api/agents': { body: { current: 'Irical/deepseek-flash', preferred: 'Irical/deepseek-flash' } },
        },
      });
      const pageErrors = [];
      const icon404s = [];
      s.page.on('pageerror', (e) => pageErrors.push(String(e)));
      s.page.on('response', (res) => {
        const u = res.url();
        if (res.status() >= 400 && /\.(svg|png|jpg|jpeg|webp|ico)(\?|$)/i.test(u)) {
          icon404s.push(`${res.status()} ${u}`);
        }
      });

      await s.boot({ sessionId: ROOT_SID, messages: [] });
      await s.frame({ type: 'activeAgents', agents: AGENTS });
      await settle(s.page, 200);
      await s.page.evaluate(() => document.getElementById('bgagent-indicator').click());
      await s.page.waitForTimeout(900);
      await s.page.evaluate(async () => {
        const m = await import('/js/main/bgAgents.js');
        m.renderBgAgentDropdown();
      });
      if (v.width <= 768) {
        await s.page.evaluate(async () => {
          const nav = await import('/js/mobile/navController.js');
          nav.pushPage('background');
        });
      }
      await settle(s.page, 300);

      const metrics = await s.page.evaluate(() => {
        const rows = [...document.querySelectorAll('#bg-dropdown .bg-task-row')];
        return rows.map((row) => {
          const sid = row.getAttribute('data-node-session-id');
          const ex = row.querySelector('.bg-task-executor');
          const icon = ex ? ex.querySelector('.executor-icon') : null;
          const svg = icon ? icon.querySelector('svg') : null;
          const img = icon ? icon.querySelector('img') : null;
          const svgRect = svg ? svg.getBoundingClientRect() : null;
          const imgRect = img ? img.getBoundingClientRect() : null;
          return {
            sid,
            text: ex ? ex.textContent.replace(/\s+/g, ' ').trim() : '',
            svg: svg ? {
              w: svgRect.width,
              h: svgRect.height,
              visible: getComputedStyle(svg).visibility !== 'hidden' && getComputedStyle(svg).display !== 'none',
              paths: svg.querySelectorAll('path').length,
            } : null,
            img: img ? {
              src: img.getAttribute('src'),
              complete: img.complete,
              nw: img.naturalWidth,
              w: imgRect.width,
              h: imgRect.height,
            } : null,
          };
        });
      });

      const bySid = Object.fromEntries(metrics.map((m) => [m.sid, m]));
      for (const builtinSid of ['delegate-nebflow', 'delegate-stand']) {
        const m = bySid[builtinSid];
        assert(m && m.text === '平台内建', `${v.id} ${builtinSid}: expected text 平台内建, got ${JSON.stringify(m)}`);
        assert(m.svg && m.svg.visible && m.svg.w > 0 && m.svg.h > 0 && m.svg.paths > 0, `${v.id} ${builtinSid}: built-in SVG logo missing or collapsed: ${JSON.stringify(m)}`);
        passed++;
      }
      for (const extSid of ['delegate-claude', 'delegate-codex']) {
        const m = bySid[extSid];
        assert(m && m.img && m.img.complete && m.img.nw > 0 && m.img.w > 0 && m.img.h > 0, `${v.id} ${extSid}: external img logo failed: ${JSON.stringify(m)}`);
        passed++;
      }
      assert(icon404s.length === 0, `${v.id}: icon 404s detected: ${icon404s.join(', ')}`);
      assert(pageErrors.length === 0, `${v.id}: page errors: ${pageErrors.join(', ')}`);
      passed += 2;

      const shotPath = join(OUT, `bg-executor-logo-${v.id}.png`);
      await s.page.screenshot({ path: shotPath });
      console.log(`PASS ${v.id} -> ${shotPath}`);
      await s.close();
    }
  } finally {
    await browser.close();
  }
  console.log(`[bg-executor-logo] ALL GREEN (${passed} assertions across ${VIEWS.length} views)`);
}

run().catch((e) => {
  console.error(e);
  process.exit(1);
});
