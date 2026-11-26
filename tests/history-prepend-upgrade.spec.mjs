// Regression: every deferred markdown job in a prepended history page must run.
import assert from 'node:assert/strict';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const { mod } = loadPlaywright();
const browser = await mod.chromium.launch({ headless: true });
const session = await createSession(browser, { width: 390, height: 844, apiStubs: { '/api/nf-authcheck': { status: 204 } } });
const { page, frame } = session;
try {
  await page.goto('http://localhost:8765/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => window.__wsMock);
  await page.evaluate(() => { window.__wsMock.readyState = 1; window.__wsMock.onopen(); });
  await frame({ type: 'sessionList', sessionId: 'visual-root', activeId: 'visual-root', folders: [], sessions: [{ id: 'visual-root', name: 'Nebula', agentName: 'Nebula' }] });
  await frame({ type: 'configData', config: '{}', configured: true, onboarding: 'done' });
  await frame({ type: 'historyPage', sessionId: 'visual-root', messages: [{ type: 'user', text: 'baseline' }], offset: 12, total: 13, hasMore: true });
  await page.waitForSelector('#chat .row');
  const messages = Array.from({ length: 12 }, (_, i) => ({ type: 'ai', text: `Row ${i}\n\n![fixture](/api/nf-file?path=fixture-${i}.png)\n\n\`\`\`js\nconst n = ${i};\n\`\`\`\n\n| a | b |\n|---|---|\n| ${i} | x |` }));
  await frame({ type: 'historyPage', sessionId: 'visual-root', messages, offset: 0, total: 13, hasMore: false });
  await page.waitForSelector('#chat .history-page');
  await page.waitForFunction(() => document.querySelectorAll('#chat .history-page .row .bubble img').length === 12, null, { timeout: 5000 }).catch(() => {});
  const result = await page.evaluate(() => [...document.querySelectorAll('#chat .history-page .row')].map(row => ({ image: !!row.querySelector('img'), code: !!row.querySelector('pre code'), table: !!row.querySelector('table') })));
  console.log('upgrade rows:', JSON.stringify(result));
  assert.equal(result.length, 12);
  assert.ok(result.every(row => row.image && row.code && row.table), 'every row must finish markdown upgrade');
  console.log('PASS history prepend upgrades all 12 rows');
} finally {
  await session.close();
  await browser.close();
}
