#!/usr/bin/env node
import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { extname, resolve, sep } from 'node:path';

const web = resolve('src/main/resources/web');
const out = resolve(process.env.BGWAIT_EVIDENCE_DIR || '../../.stand/tmp/feat-bgwait-liveness-tail-and-collapse-20261210/evidence');
mkdirSync(out, { recursive: true });

const MIME = {
  '.html': 'text/html',
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.svg': 'image/svg+xml',
  '.json': 'application/json',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
};

const HISTORY_MESSAGES = [
  { type: 'user', text: 'Run docker build and wait for completion', timestamp: 1700000000000 },
  {
    type: 'tool',
    label: 'Bash(docker build -t app:latest .)',
    summary: 'Background job started',
    content: '[Background job started] Job ID: job-build-1',
    input: { command: 'docker build -t app:latest .', run_in_background: true },
    isError: false,
    timestamp: 1700000001000,
  },
  {
    type: 'tool',
    label: 'Bash(bgwait job-build-1, 300s)',
    summary: 'Background job running',
    content: '[Background job running] Job ID: job-build-1\n  300s running | 42 lines output | alive: true\n[Recent output (last 20 lines)]:\n#8 [4/6] RUN npm ci\n#8 12.4s added 412 packages',
    input: { background_job_id: 'job-build-1', timeout: 300000 },
    isError: false,
    timestamp: 1700000301000,
  },
  {
    type: 'tool',
    label: 'Bash(bgwait job-build-1, 300s)',
    summary: 'Background job running',
    content: '[Background job running] Job ID: job-build-1\n  600s running | 88 lines output | alive: true\n[Recent output (last 20 lines)]:\n#9 [5/6] RUN npm run build\n[Hint] 该后台任务仍在运行（已连续等待 2 次），请直接结束本轮等待引擎自动回调唤醒，不要循环调用 bgwait。',
    input: { background_job_id: 'job-build-1', timeout: 300000 },
    isError: false,
    timestamp: 1700000601000,
  },
  {
    type: 'tool',
    label: 'Bash(bgwait job-build-1, 300s)',
    summary: 'Background job completed',
    content: '[Background job completed] Job ID: job-build-1\nSuccessfully tagged app:latest',
    input: { background_job_id: 'job-build-1', timeout: 300000 },
    isError: false,
    timestamp: 1700000720000,
  },
  {
    type: 'tool',
    label: 'Read(README.md)',
    summary: 'Read README.md',
    content: '# App README',
    input: { file_path: 'README.md' },
    isError: false,
    timestamp: 1700000721000,
  },
  {
    type: 'tool',
    label: 'Bash(bgwait job-build-2, 60s)',
    summary: 'Background job completed',
    content: '[Background job completed] Job ID: job-build-2\nOK',
    input: { background_job_id: 'job-build-2', timeout: 60000 },
    isError: false,
    timestamp: 1700000722000,
  },
  {
    type: 'ai',
    text: '<report>Docker build finished and README verified.</report>',
    terminal: true,
    durationMs: 725000,
    timestamp: 1700000725000,
  },
];

async function runScenario(browser, { name, viewport, theme, isMobile }) {
  const context = await browser.newContext({
    viewport,
    deviceScaleFactor: isMobile ? 2 : 1,
    hasTouch: isMobile,
    reducedMotion: 'reduce',
    colorScheme: theme,
  });
  const page = await context.newPage();
  page.on('pageerror', (err) => console.error(`[${name}] pageerror:`, err.message));
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
    localStorage.setItem('stand_theme', th);
  }, theme);

  await page.route('**/*', (route) => {
    const p = decodeURIComponent(new URL(route.request().url()).pathname);
    if (p.startsWith('/api/')) {
      return route.fulfill({
        json: p === '/api/sessions' ? { sessions: [{ id: 'bgwait-ui-test', name: 'root', agentName: 'Nebula' }], activeId: 'bgwait-ui-test' } : {},
      });
    }
    const f = resolve(web, '.' + (p === '/' ? '/index.html' : p));
    if (f !== web && !f.startsWith(web + sep)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({ body: readFileSync(f), contentType: MIME[extname(f)] || 'application/octet-stream' });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'bgwait-ui-test', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 'bgwait-ui-test' }));
    config();
    sessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') config();
      if (['getSessions', 'listSessions'].includes(m.type)) sessions();
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: m.sessionId,
          requestId: m.requestId,
          messages: HISTORY_MESSAGES,
          totalCount: HISTORY_MESSAGES.length,
          hasMore: false,
          offset: 0,
        }));
      }
    });
  });

  await page.goto('http://localhost:8899/');
  try {
    await page.waitForSelector('#chat .row.bgwait-group', { state: 'attached', timeout: 8000 });
  } catch (e) {
    const diag = await page.evaluate(() => ({
      chatCount: document.querySelectorAll('#chat > *').length,
      chatClasses: [...document.querySelectorAll('#chat > *')].map((el) => el.className),
      bgwaitTools: [...document.querySelectorAll('#chat .row.tool')].map((el) => ({
        jobId: el.dataset.nfBgwaitJobId,
        input: el.dataset.nfInput,
      })),
    }));
    console.error('DIAG:', JSON.stringify(diag));
    throw e;
  }
  if (theme === 'dark') {
    await page.evaluate(() => {
      document.documentElement.setAttribute('data-theme', 'dark');
      document.documentElement.classList.add('dark');
    });
  } else {
    await page.evaluate(() => {
      document.documentElement.setAttribute('data-theme', 'light');
      document.documentElement.classList.remove('dark');
    });
  }

  if (isMobile) {
    await page.waitForSelector('body.mobile-layer', { timeout: 10000 });
    await page.evaluate(async () => {
      const n = await import('/js/mobile/navController.js');
      n.popToRoot();
      n.dockTo('chat');
    });
    await page.waitForTimeout(300);
  }
  // Enable process row visibility (e.g. sub-agent / process view) & untuck turn rows
  await page.evaluate(() => {
    document.documentElement.classList.remove('nf-hide-main-non-report');
    document.body.classList.remove('nf-hide-main-non-report');
    for (const el of document.querySelectorAll('#chat .nf-tucked')) {
      el.classList.remove('nf-tucked');
    }
  });

  const group = page.locator('#chat .row.bgwait-group[data-nf-bgwait-group-job-id="job-build-1"]');
  await group.waitFor({ state: 'visible', timeout: 5000 });

  const collapsedCheck = await page.evaluate(() => {
    const g = document.querySelector('#chat .row.bgwait-group[data-nf-bgwait-group-job-id="job-build-1"]');
    const singleGroup = document.querySelector('#chat .row.bgwait-group[data-nf-bgwait-group-job-id="job-build-2"]');
    const members = [...document.querySelectorAll('#chat .row.tool[data-nf-bgwait-job-id="job-build-1"]')];
    const singleMember = document.querySelector('#chat .row.tool[data-nf-bgwait-job-id="job-build-2"]');
    const gRect = g.getBoundingClientRect();
    return {
      title: g.querySelector('.ds-bgwait-group-card__title')?.textContent || '',
      toggleText: g.querySelector('.ds-bgwait-group-card__toggle')?.textContent || '',
      ariaExpanded: g.querySelector('.ds-bgwait-group-card__toggle')?.getAttribute('aria-expanded'),
      memberCount: members.length,
      allMembersHidden: members.every((m) => getComputedStyle(m).display === 'none'),
      singleNotGrouped: !singleGroup && !!singleMember && getComputedStyle(singleMember).display !== 'none',
      singleDebug: singleMember ? { cls: singleMember.className, disp: getComputedStyle(singleMember).display } : null,
      overflowX: document.documentElement.scrollWidth - window.innerWidth,
      cardFitsViewport: gRect.right <= window.innerWidth + 1 && gRect.left >= -1,
    };
  });

  if (!collapsedCheck.title.includes('job-build-1') || !collapsedCheck.title.includes('3 次') || !collapsedCheck.title.includes('15m')) {
    throw new Error(`[${name}] unexpected collapsed title: ${JSON.stringify(collapsedCheck)}`);
  }
  if (collapsedCheck.ariaExpanded !== 'false' || !collapsedCheck.allMembersHidden || !collapsedCheck.singleNotGrouped) {
    throw new Error(`[${name}] collapsed state invalid: ${JSON.stringify(collapsedCheck)}`);
  }
  if (collapsedCheck.overflowX > 0 || !collapsedCheck.cardFitsViewport) {
    throw new Error(`[${name}] horizontal overflow in collapsed state: ${JSON.stringify(collapsedCheck)}`);
  }

  await group.scrollIntoViewIfNeeded();
  await page.screenshot({ path: resolve(out, `${name}-collapsed.png`) });

  // Click to expand
  await group.locator('.ds-bgwait-group-card').click();
  await page.waitForTimeout(200);

  const expandedCheck = await page.evaluate(() => {
    const g = document.querySelector('#chat .row.bgwait-group[data-nf-bgwait-group-job-id="job-build-1"]');
    const members = [...document.querySelectorAll('#chat .row.tool[data-nf-bgwait-job-id="job-build-1"]')];
    return {
      ariaExpanded: g.querySelector('.ds-bgwait-group-card__toggle')?.getAttribute('aria-expanded'),
      toggleText: g.querySelector('.ds-bgwait-group-card__toggle')?.textContent || '',
      visibleMembers: members.filter((m) => getComputedStyle(m).display !== 'none' && m.offsetHeight > 0).length,
      overflowX: document.documentElement.scrollWidth - window.innerWidth,
      allMembersFit: members.every((m) => m.getBoundingClientRect().right <= window.innerWidth + 1),
    };
  });

  if (expandedCheck.ariaExpanded !== 'true' || expandedCheck.visibleMembers !== 3) {
    throw new Error(`[${name}] expanded state invalid: ${JSON.stringify(expandedCheck)}`);
  }
  if (expandedCheck.overflowX > 0 || !expandedCheck.allMembersFit) {
    throw new Error(`[${name}] horizontal overflow in expanded state: ${JSON.stringify(expandedCheck)}`);
  }

  await page.screenshot({ path: resolve(out, `${name}-expanded.png`) });

  // Click again to collapse back
  await group.locator('.ds-bgwait-group-card').click();
  await page.waitForTimeout(150);
  const recollapsed = await page.evaluate(() => {
    const g = document.querySelector('#chat .row.bgwait-group[data-nf-bgwait-group-job-id="job-build-1"]');
    const members = [...document.querySelectorAll('#chat .row.tool[data-nf-bgwait-job-id="job-build-1"]')];
    return {
      ariaExpanded: g.querySelector('.ds-bgwait-group-card__toggle')?.getAttribute('aria-expanded'),
      allHidden: members.every((m) => getComputedStyle(m).display === 'none'),
    };
  });
  if (recollapsed.ariaExpanded !== 'false' || !recollapsed.allHidden) {
    throw new Error(`[${name}] re-collapse failed: ${JSON.stringify(recollapsed)}`);
  }

  console.log(`PASS [${name}] collapsed=${JSON.stringify(collapsedCheck)} expanded=${JSON.stringify(expandedCheck)}`);
  await context.close();
}

const browser = await chromium.launch();
try {
  await runScenario(browser, { name: 'desktop-light', viewport: { width: 1440, height: 900 }, theme: 'light', isMobile: false });
  await runScenario(browser, { name: 'desktop-dark', viewport: { width: 1440, height: 900 }, theme: 'dark', isMobile: false });
  await runScenario(browser, { name: 'mobile-390', viewport: { width: 390, height: 844 }, theme: 'light', isMobile: true });
} finally {
  await browser.close();
}
