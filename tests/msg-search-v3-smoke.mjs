// msg-search-v3-smoke.mjs — pre-QA smoke for the v3.1 search modal.
// Self-contained: route-intercepted static files + mocked REST/WS, no backend.
// Run: node tests/msg-search-v3-smoke.mjs

import { chromium } from 'playwright-core';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.woff2': 'font/woff2' };

const SID = 'smoke-session-1';
let extraSession = false;
let additionalSession = false;
const NOW = Date.now();
const DAY = 86400000;
// Cross-day seed: today, yesterday, 3 days ago
const HISTORY = [
  { type: 'user', text: 'today plain message', timestamp: NOW - 3600000 },
  { type: 'ai', text: 'today ai reply', timestamp: NOW - 3500000 },
  { type: 'user', text: 'yesterday with image', timestamp: NOW - DAY, attachments: [{ type: 'image', name: 'photo.png' }] },
  { type: 'ai', text: 'yesterday ai reply', timestamp: NOW - DAY + 60000 },
  { type: 'user', text: 'three days ago text', timestamp: NOW - 3 * DAY },
  // v3.2: payload-less legacy rows degrade through the tool input (PLAN §3.7)
  { type: 'tool', label: 'Pop(report.html)', summary: 'pop output html', content: '<html>pop</html>', input: '{"filePath":"/tmp/report.html"}' },
  { type: 'tool', label: 'Card(report)', summary: 'legacy card output html', content: '<html>card</html>', input: '{"filePath":"/tmp/report"}' },
  { type: 'tool', label: 'Bash\n  (ls)', summary: 'ls output', content: 'file list' },
];

const checks = [];
function check(name, ok, extra = '') {
  checks.push({ name, ok });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
}

const browser = await chromium.launch();
const theme = process.env.SEARCH_TEST_THEME || 'light';
const mobile = process.env.SEARCH_TEST_MOBILE === '1';
const page = await (await browser.newContext({ viewport: mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 }, colorScheme: theme })).newPage();
const pageErrors = [];
page.on('pageerror', (e) => pageErrors.push(e.message));

await page.addInitScript(() => localStorage.setItem('nebflow_token', 'smoke-token'));

await page.route('**/*', (route) => {
  const url = new URL(route.request().url());
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  if (p === '/api/sessions') {
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'Smoke', agentName: 'Nebula' }, ...(extraSession ? [{ id: 'other-session', name: 'Other', agentName: 'OtherAgent' }] : []), ...(additionalSession ? [{ id: 'third-session', name: 'Third', agentName: 'ThirdAgent' }] : [])], activeId: SID }) });
  }
  if (p.startsWith('/api/sessions/other-session/history')) {
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ messages: [{type:'user', text:'unique other agent marker', timestamp:NOW}], total:1 }) });
  }
  if (p.startsWith(`/api/sessions/${SID}/history`)) {
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ messages: HISTORY, total: HISTORY.length, sessionId: SID }) });
  }
  if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  const file = normalize(join(WEB, p));
  if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
  try {
    return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
  } catch {
    return route.fulfill({ status: 404, body: 'not found' });
  }
});

await page.routeWebSocket(/\/ws/, (ws) => {
  const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
  const sendSessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'Smoke', agentName: 'Nebula' }], folders: [], activeId: SID }));
  sendConfig(); sendSessions();
  ws.onMessage((raw) => {
    let msg; try { msg = JSON.parse(raw); } catch { return; }
    if (msg.type === 'getConfig') sendConfig();
    else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
    else if (msg.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: HISTORY, hasMore: false, offset: HISTORY.length, total: HISTORY.length }));
  });
});

await page.goto('http://localhost:1/');
await page.waitForFunction(async (sid) => {
  const s = (await import('/js/state.js')).default;
  return s.activeSessionId === sid && s.ws && s.ws.readyState === 1;
}, SID, { timeout: 15000 });
await page.waitForTimeout(300);
await page.evaluate(theme => { document.documentElement.dataset.theme = theme; }, theme);
if (mobile) {
  await page.evaluate(async () => {
    document.body.classList.add('mobile-layer');
    (await import('/js/chatSearch.js')).openSearchModal();
  });
  await page.waitForSelector('#search-overlay.on');
  check('mobile search filters hidden on actual page', await page.locator('.search-filters').evaluate(el => getComputedStyle(el).display === 'none'));
  await browser.close();
  if (checks.some(c => !c.ok)) process.exitCode = 1;
} else {

// ── Open the modal ──
await page.click('#search-btn');
await page.waitForSelector('#search-overlay.on', { timeout: 5000 });

// B1: open-into-browse — results within 2s, no legacy hint text
await page.waitForSelector('#search-results .search-result', { timeout: 2000 });
const hintText = await page.locator('#search-results .search-hint').allTextContents();
check('B1 open-into-browse (results present)', true);
check('B1 no legacy search.hint text', !hintText.some(t => t.includes('输入关键词')), JSON.stringify(hintText));

// B2: tab bar structure
const tabs = page.locator('.search-tabs .search-tab');
check('B2 exactly 5 tabs', await tabs.count() === 5);
const tabTexts = await tabs.allTextContents();
// v3.2 (#491 主题二): 图片与视频/链接 replace 图片/Pop — the standalone Pop tab
// is retired; legacy Pop/Card rows surface under 文件 via the index degrade.
check('B2 tab labels', JSON.stringify(tabTexts) === JSON.stringify(['全部', '图片与视频', '文件', '链接', '日期']), JSON.stringify(tabTexts));
check('B2 first tab active', await tabs.nth(0).getAttribute('class') === 'search-tab active' || (await tabs.nth(0).getAttribute('class') || '').includes('active'));

// B3/B4: switch to the MEDIA tab (图片与视频) — keyword retained, grid renders
await page.fill('#search-keyword', 'test');
await page.waitForTimeout(500);   // debounce + fetch
await tabs.nth(1).click();
await page.waitForTimeout(600);
check('B3 keyword kept on tab switch', await page.inputValue('#search-keyword') === 'test');
check('B3 media tab active', (await tabs.nth(1).getAttribute('class') || '').includes('active'));
// 'test' matches no entry name/ext/path in seed → noResults state in the grid
await page.waitForSelector('#search-results .search-hint', { timeout: 3000 });

// clear keyword → the media grid renders the seed's one image as a card
await page.fill('#search-keyword', '');
await page.waitForTimeout(700);
await page.waitForSelector('#search-results .search-media-card', { timeout: 3000 });
const mediaCards = await page.locator('#search-results .search-media-card').evaluateAll(els => els.map(e => ({ type: e.dataset.entryType, source: e.dataset.source })));
check('B4 media tab: the user image card (grid, source user)', mediaCards.length === 1 && mediaCards[0].type === 'image' && mediaCards[0].source === 'user', JSON.stringify(mediaCards));

// Files tab: the payload-less legacy Pop/Card rows degrade to file entries
await tabs.nth(2).click();
await page.waitForTimeout(700);
await page.waitForSelector('#search-results .search-media-card', { timeout: 3000 });
const fileCards = await page.locator('#search-results .search-media-card').evaluateAll(els => els.map(e => e.dataset.entryType));
check('B10 files tab: legacy Pop/Card degrade to file cards', fileCards.length === 2 && fileCards.every(t => t === 'file'), JSON.stringify(fileCards));

// Links tab: seed carries no URL leg → emptyCategory
await tabs.nth(3).click();
await page.waitForTimeout(700);
await page.waitForSelector('#search-results .search-hint', { timeout: 3000 });
const linksEmpty = await page.locator('#search-results .search-hint').textContent();
check('B10 links tab empty state text', linksEmpty?.trim() === '该栏目下暂无内容', linksEmpty || '');

// v3.2: no tab disables the date anchor any more (index entries carry derived
// times) — the old Pop×Date disable rule is retired.
const dateDisabled = await tabs.nth(4).getAttribute('aria-disabled');
check('§3 date tab never disabled in media tabs', dateDisabled !== 'true', String(dateDisabled));

// Back to All
await tabs.nth(0).click();
await page.waitForTimeout(600);
const dateEnabled = await tabs.nth(4).getAttribute('aria-disabled');
check('§3 date tab still enabled after leaving media', dateEnabled !== 'true', String(dateEnabled));

// Exercise the actual filtering chain with two distinguishable sessions.
// 桌面端自 f2670006e 起默认 scope === 'all'，先切到 'current' 再切回 'all' 才能触发真实切换与重查。
await page.locator('#search-scope').click();
await page.locator('.project-open-menu [role="menuitemradio"]').nth(0).click();
await page.waitForTimeout(400);
extraSession = true;
await page.evaluate((sid) => window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId: sid } })), SID);
await page.locator('#search-scope').click();
await page.locator('.project-open-menu [role="menuitemradio"]').nth(1).click();
await page.waitForFunction(() => document.querySelector('#search-results')?.textContent.includes('unique other agent marker'), null, { timeout: 5000 });
check('scope all fetches other session results', true);
await page.locator('#search-agent').click();
await page.locator('.project-open-menu [role="menuitemradio"]').filter({ hasText:'OtherAgent' }).click();
await page.waitForFunction(() => document.querySelector('#search-agent')?.value === 'OtherAgent' && document.querySelector('#search-results')?.textContent.includes('unique other agent marker') && !document.querySelector('#search-results')?.textContent.includes('today plain message'), null, { timeout: 5000 });
check('agent selection filters results', true);
additionalSession = true;
await page.evaluate((sid) => window.dispatchEvent(new CustomEvent('nebflow-session-change', { detail: { sessionId: sid } })), SID);
const refresh = page.waitForResponse(response => response.url().includes('/api/sessions?') && response.request().method() === 'GET', { timeout: 5000 });
await page.locator('#search-keyword').fill('unique');
await refresh;
await page.waitForFunction(() => document.querySelector('#search-results')?.textContent.includes('unique other agent marker') && document.querySelector('#search-agent')?.value === 'OtherAgent' && !document.querySelector('#search-results')?.hasAttribute('data-loading'), null, { timeout: 5000 });
await page.locator('#search-agent').click();
check('agent options rebuilt while value stays selected', await page.locator('.project-open-menu [aria-checked="true"]').innerText().then(s => s.includes('OtherAgent')) && await page.locator('.project-open-menu [role="menuitemradio"]').filter({hasText:'ThirdAgent'}).count() === 1);
await page.keyboard.press('Escape');
await page.locator('#search-keyword').fill('');
await page.locator('#search-agent').click();
await page.keyboard.press('Escape');
await page.locator('#search-agent').click(); await page.locator('.project-open-menu [role="menuitemradio"]').first().click();
await page.locator('#search-scope').click(); await page.locator('.project-open-menu [role="menuitemradio"]').first().click();
extraSession = false;
// Scope and agent remain keyboard-operable single-choice filters.
for (const id of ['search-scope', 'search-agent']) {
  const trigger = page.locator(`#${id}`);
  await trigger.click();
  const menu = page.locator('.project-open-menu');
  check(`${id} opens with a checked item`, await menu.isVisible() && await menu.locator('[aria-checked="true"]').count() === 1);
  const style = await menu.evaluate(el => { const s = getComputedStyle(el); return { bg: s.backgroundColor, radius: s.borderRadius, shadow: s.boxShadow }; });
  const background = theme === 'dark' ? 'rgba(24, 28, 38, 0.98)' : 'rgb(255, 255, 255)';
  check(`${id} ${theme} computed menu style`, style.bg === background && style.radius === '8px' && style.shadow !== 'none', JSON.stringify(style));
  await page.keyboard.press('ArrowDown');
  await page.keyboard.press('Escape');
  check(`${id} escape restores focus`, await menu.count() === 0 && await trigger.evaluate(el => document.activeElement === el));
}
// Tool filter uses the shared menu while retaining the search value contract.
await page.locator('#search-tool').click();
const toolMenu = page.locator('.project-open-menu');
check('tool menu opens on desktop', await toolMenu.isVisible());
check('tool menu initial check', await toolMenu.locator('[aria-checked="true"]').count() === 1);
await toolMenu.locator('[role="menuitemradio"]').nth(1).click();
check('tool menu changes value', await page.locator('#search-tool').evaluate(el => el.value) === '__any__');
await page.locator('#search-tool').click();
check('tool menu selected value persists', await toolMenu.locator('[aria-checked="true"]').count() === 1 && (await toolMenu.locator('[aria-checked="true"]').innerText()).includes('工具'));
await page.keyboard.press('Escape');
check('tool menu closes on escape', await toolMenu.count() === 0);
await page.locator('#search-tool').click();
await toolMenu.locator('[role="menuitemradio"]').first().click();
// B11: tool select linkage
await tabs.nth(1).click();
await page.waitForTimeout(300);
check('B11 tool select disabled in Images', await page.locator('#search-tool').isDisabled());
check('B11 tool select title hint', (await page.locator('#search-tool').getAttribute('title')) === '当前栏目下不适用工具筛选');
await tabs.nth(0).click();
await page.waitForTimeout(300);
check('B11 tool select restored in All', !(await page.locator('#search-tool').isDisabled()));

// B5: calendar popover
await tabs.nth(4).click();
await page.waitForSelector('#search-date-popover:not([hidden])', { timeout: 3000 });
const bf = await page.locator('#search-date-popover').evaluate(el => getComputedStyle(el).backdropFilter || getComputedStyle(el).webkitBackdropFilter);
check('B5 popover glass blur', (bf || '').includes('blur('), bf);
const overlayBg = await page.locator('#search-overlay').evaluate(el => getComputedStyle(el).backgroundColor);
check('B5 overlay stays transparent', overlayBg === 'rgba(0, 0, 0, 0)', overlayBg);
const weekdayCount = await page.locator('.cal-weekdays span').count();
check('B5 weekday header 7 cells', weekdayCount === 7);
const todayRing = await page.locator('.cal-day.cal-today').count();
check('B5 today has cal-today', todayRing === 1);
const futureDisabled = await page.locator('.cal-day[aria-disabled="true"]').evaluateAll(els =>
  els.every(e => +e.textContent > new Date().getDate()));
check('B5 future days aria-disabled', futureDisabled);

// N1 (design review, spec §6.1 supplement): the modal must not clip the date
// popover — overflow:visible lets it hang below the card in short-modal
// states; confirm stays clickable and the popover's bottom edge is hittable.
await page.waitForTimeout(300);   // let the 0.12s fade-in finish (N2 note)
const n1 = await page.evaluate(() => {
  const modal = document.getElementById('search-modal');
  const pop = document.getElementById('search-date-popover');
  const p = pop.getBoundingClientRect();
  const hit = document.elementFromPoint(p.x + p.width / 2, p.bottom - 3);
  const confirm = document.querySelector('.cal-confirm').getBoundingClientRect();
  const cHit = document.elementFromPoint(confirm.x + confirm.width / 2, confirm.y + confirm.height / 2);
  return {
    overflow: getComputedStyle(modal).overflow,
    edgeHit: hit ? (hit.id || hit.className.toString().slice(0, 30)) : 'null',
    confirmHit: cHit ? (cHit.id || cHit.className.toString().slice(0, 30)) : 'null',
  };
});
check('N1 modal overflow visible (popover not clipped)', n1.overflow === 'visible', n1.overflow);
check('N1 popover bottom edge hittable', /search-date-popover|cal-/.test(n1.edgeHit), n1.edgeHit);
check('N1 confirm button clickable', n1.confirmHit.includes('cal-confirm'), n1.confirmHit);

// B8: staging — pick yesterday then Cancel → no anchor, no new fetch
let fetchCount = 0;
page.on('request', (r) => { if (r.url().includes('/history')) fetchCount++; });
const firstRowBefore = await page.locator('#search-results .search-result').first().getAttribute('data-ts');
const yd = new Date(Date.now() - DAY);
await page.click(`.cal-day[data-d="${yd.getDate()}"]:not([aria-disabled="true"])`);
await page.click('.cal-cancel');
await page.waitForTimeout(600);
check('B8 cancel: no new history fetch', fetchCount === 0, `fetches=${fetchCount}`);
check('B8 cancel: popover closed', await page.locator('#search-date-popover').isHidden());
const firstRowAfter = await page.locator('#search-results .search-result').first().getAttribute('data-ts');
check('B8 cancel: list unchanged', firstRowBefore === firstRowAfter, `${firstRowBefore} vs ${firstRowAfter}`);

// B7: apply anchor = yesterday
await tabs.nth(4).click();
await page.waitForSelector('#search-date-popover:not([hidden])');
await page.click(`.cal-day[data-d="${yd.getDate()}"]:not([aria-disabled="true"])`);
await page.click('.cal-confirm');
await page.waitForTimeout(800);
const anchorEnd = new Date(yd.getFullYear(), yd.getMonth(), yd.getDate(), 23, 59, 59, 999).getTime();
const firstTs = +(await page.locator('#search-results .search-result').first().getAttribute('data-ts') || '0');
check('B7 anchor: first visible row ts <= anchor end', firstTs > 0 && firstTs <= anchorEnd, `ts=${firstTs} end=${anchorEnd}`);
const dateTabText = await tabs.nth(4).textContent();
check('B7 date tab shows anchor label + ×', (await tabs.nth(4).getAttribute('class') || '').includes('active') && await tabs.nth(4).locator('.search-date-clear').count() === 1, dateTabText || '');

// B7④: clear via × → back to latest browse
await tabs.nth(4).locator('.search-date-clear').click();
await page.waitForTimeout(800);
const firstTsCleared = +(await page.locator('#search-results .search-result').first().getAttribute('data-ts') || '0');
const newestTs = Math.max(...HISTORY.map(m => m.timestamp || 0));
check('B7 clear: back to latest', firstTsCleared === newestTs, `ts=${firstTsCleared} newest=${newestTs}`);
check('B7 clear: date tab label restored', (await tabs.nth(4).textContent())?.trim() === '日期');

// B6: Esc three-stage
await tabs.nth(4).click();
await page.waitForSelector('#search-date-popover:not([hidden])');
await page.fill('#search-keyword', 'abc');
await page.keyboard.press('Escape');
await page.waitForTimeout(200);
check('B6 Esc1: popover closed, modal open, kw kept',
  await page.locator('#search-date-popover').isHidden() &&
  await page.locator('#search-overlay.on').count() === 1 &&
  await page.inputValue('#search-keyword') === 'abc');
await page.waitForTimeout(500);   // let the 'abc' search settle
await page.keyboard.press('Escape');
await page.waitForTimeout(200);
check('B6 Esc2: kw cleared, modal open',
  await page.inputValue('#search-keyword') === '' && await page.locator('#search-overlay.on').count() === 1);

// A4 regression: arrow nav + activeIndex + Enter jump (key-based lookup rework)
// Focus must be back in the keyword input: after Esc1 the focus returned to
// the Date tab button, where arrows/Enter are the tab's own APG behavior.
await page.locator('#search-keyword').focus();
await page.waitForSelector('#search-results .search-result', { timeout: 3000 });
const active0 = await page.locator('#search-results .search-result.active').count();
check('A4 first result pre-selected on render', active0 === 1);
await page.keyboard.press('ArrowDown');
await page.waitForTimeout(150);
const actives = await page.locator('#search-results .search-result').evaluateAll(els => els.map(e => e.classList.contains('active')));
check('A4 ArrowDown moves active to 2nd', actives[1] === true && actives[0] === false, JSON.stringify(actives));
await page.keyboard.press('Enter');
// 弹窗退场批①（2026-10-31 作者令）：Enter = 激活当前行 ⇒ 主会话直接跳转定位——
// 搜索面关闭（act-and-exit）+ #chat 命中行滚动定位 + .search-hit-flash 高亮；
// 消息浮窗已整体退役（chatSearchFloat.js 删除）。
await page.waitForSelector('#chat .search-hit-flash', { timeout: 5000 });
check('A4 Enter 激活当前行（换代：主会话命中行闪击带落地）', true);
const actAndExit = await page.evaluate(() =>
  !document.getElementById('search-overlay')?.classList.contains('on') &&
  document.querySelectorAll('.nf-msgfloat').length === 0);
check('A4 act-and-exit：modal 已关 + 无消息浮窗', actAndExit);
await page.waitForTimeout(2000);   // let the flash expire before A8 reopens the modal

// A8 regression: focus trap — 20 Tabs never leave the modal subtree
await page.click('#search-btn');
await page.waitForSelector('#search-overlay.on', { timeout: 3000 });
await page.locator('#search-modal-close').focus();
let trapped = true;
for (let i = 0; i < 20; i++) {
  await page.keyboard.press('Tab');
  const inside = await page.evaluate(() => document.getElementById('search-modal')?.contains(document.activeElement));
  if (!inside) { trapped = false; break; }
}
check('A8 focus trap holds for 20 Tabs (tabs bar included)', trapped);

await page.keyboard.press('Escape');
await page.waitForTimeout(200);
check('B6 Esc3: modal closed', await page.locator('#search-overlay.on').count() === 0);

check('no page errors', pageErrors.length === 0, pageErrors.join('; '));

const failed = checks.filter(c => !c.ok);
console.log(`\n${checks.length - failed.length}/${checks.length} passed`);
await browser.close();
process.exitCode = failed.length ? 1 : 0;
}
