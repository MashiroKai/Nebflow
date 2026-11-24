// Main chat text must wrap without expanding the mobile message column.
import assert from 'node:assert/strict';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';

const fixtures = [
  '{"type":"error","error":{"code":"1305","message":"请求过大，请您稍后再试]","request_id":"20261124134011424aa9d48b93436d"}}',
  'https://example.com/' + 'abcdefghij'.repeat(16),
  'abcdefghijklmnopqrstuvwxyz'.repeat(6),
  '0123456789abcdef'.repeat(10),
  '中English混合Text无空格'.repeat(12),
  '`' + 'inlinecode'.repeat(16) + '`\n\n```\n' + 'blockcode'.repeat(18) + '\n```',
];
const browser = await loadPlaywright().mod.chromium.launch({ headless: true });
const failures = [];
try {
  for (const width of [320, 360, 375, 390, 414, 430]) {
    const context = await browser.newContext({ viewport: { width, height: 844 }, hasTouch: true, reducedMotion: 'reduce' });
    try {
      const s = await createSession({ newPage: () => context.newPage() }, { width, height: 844, baseURL: 'https://stand.test/' });
      const { page } = s;
      await s.boot({ messages: [] });
      for (const [index, text] of fixtures.entries()) {
        await page.evaluate(async ({ text }) => {
          const chat = document.querySelector('#chat');
          chat.replaceChildren();
          const { renderError } = await import('/js/chat.js');
          renderError(text);
          const row = document.createElement('div'); row.className = 'row ai';
          const bubble = document.createElement('div'); bubble.className = 'bubble ai';
          const { renderMarkdownWithMath } = await import('/js/utils.js');
          bubble.innerHTML = renderMarkdownWithMath(text);
          row.append(bubble); chat.append(row);
        }, { text });
        const result = await page.evaluate(() => {
          const chat = document.querySelector('#chat');
          const rect = el => { const r = el.getBoundingClientRect(); return { left: r.left, right: r.right, width: r.width }; };
          return { viewport: innerWidth, document: document.documentElement.scrollWidth, chat: rect(chat),
            items: [...chat.querySelectorAll('.bubble, .error-card')].map(el => ({ rect: rect(el), scroll: el.scrollWidth, client: el.clientWidth, children: [...el.querySelectorAll(':scope > span')].map(c => ({ scroll: c.scrollWidth, client: c.clientWidth })) })) };
        });
        const { chat, items } = result;
        if (result.document > width || chat.left < -1 || chat.right > width + 1 || items.length !== 2 || items.some(x => x.rect.left < chat.left - 1 || x.rect.right > chat.right + 1 || x.scroll > x.client + 1 || x.children.some(c => c.scroll > c.client + 1))) failures.push({ width, fixture: index, result });
        if (process.env.OVERFLOW_EVIDENCE && index === 0 && (width === 375 || width === 390)) {
          mkdirSync(process.env.OVERFLOW_EVIDENCE, { recursive: true });
          await page.evaluate(data => { const label = document.createElement('pre'); label.style.cssText = 'position:fixed;z-index:99999;top:0;left:0;background:white;color:black;font:9px monospace;white-space:pre-wrap;max-width:100vw'; label.textContent = JSON.stringify(data); document.body.append(label); }, result);
          await page.screenshot({ path: join(process.env.OVERFLOW_EVIDENCE, `${process.env.OVERFLOW_PHASE || 'run'}-${width}.png`) });
          await page.evaluate(() => document.body.lastElementChild.remove());
        }
      }
    } finally { await context.close(); }
  }
} finally { await browser.close(); }
assert.deepEqual(failures, [], JSON.stringify(failures, null, 2));
console.log('PASS mobile-text-overflow: 6 viewports × 6 fixtures × 2 message families');
