// History loading indicator must not shift the reader's visible row.
import assert from 'node:assert/strict';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';
const browser = await loadPlaywright().mod.chromium.launch({ headless: true });
const session = await createSession(browser, { width: 390, height: 844, apiStubs: { '/api/nf-authcheck': { status: 204 } } });
const { page, frame } = session;
try {
  await page.goto('http://localhost:8765/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => window.__wsMock);
  await page.evaluate(() => { window.__wsMock.readyState = 1; window.__wsMock.onopen(); });
  await frame({ type: 'sessionList', sessionId: 'visual-root', activeId: 'visual-root', folders: [], sessions: [{ id: 'visual-root', name: 'Nebula', agentName: 'Nebula' }] });
  await frame({ type: 'configData', config: '{}', configured: true, onboarding: 'done' });
  await frame({ type: 'historyPage', sessionId: 'visual-root', messages: Array.from({ length: 50 }, (_, i) => ({ type: 'user', text: `Message ${i} ${'text '.repeat(20)}` })), offset: 50, total: 100, hasMore: true });
  await page.waitForSelector('#chat .row');
  const result = await page.evaluate(async () => {
    const c = document.querySelector('#chat'); c.style.overflowAnchor = 'none';
    document.dispatchEvent(new WheelEvent('wheel', { bubbles: true }));
    c.scrollTop = 500;
    const mod = await import('/js/main/historyIndicators.js');
    const row = [...c.querySelectorAll('.row')].find(r => r.getBoundingClientRect().bottom > c.getBoundingClientRect().top);
    const before = row.getBoundingClientRect().top;
    mod.showHistoryLoader(); const shown = row.getBoundingClientRect().top;
    mod.hideHistoryLoader(); const hidden = row.getBoundingClientRect().top;
    mod.showHistoryEnd(); const ended = row.getBoundingClientRect().top;
    mod.hideHistoryLoader(); const endVisible = getComputedStyle(c.querySelector('.history-end')).visibility;
    return { before, shown, hidden, ended, endVisible };
  });
  console.log('loader anchor:', JSON.stringify(result));
  assert.ok(Math.abs(result.shown - result.before) <= 1, 'show shifts anchor');
  assert.ok(Math.abs(result.hidden - result.before) <= 1, 'hide shifts anchor');
  assert.ok(Math.abs(result.ended - result.before) <= 1, 'history end shifts anchor');
  assert.equal(result.endVisible, 'visible', 'history end remains visible after loader cleanup');
  console.log('PASS history loader does not shift anchor');
} finally { await session.close(); await browser.close(); }
