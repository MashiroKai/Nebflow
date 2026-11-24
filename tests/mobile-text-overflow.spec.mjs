// Main chat text must wrap without expanding the mobile message column.
import assert from 'node:assert/strict';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { execFileSync } from 'node:child_process';

// 1305 fixture reconstructed from the visible screenshot; it is not the original text.
const fixtures = [
  '{"type":"error","error":{"code":"1305","message":"请求过大，请您稍后再试]","request_id":"20261124134011424aa9d48b93436d"}}',
  'https://example.com/' + 'abcdefghij'.repeat(16),
  'abcdefghijklmnopqrstuvwxyz'.repeat(6),
  '0123456789abcdef'.repeat(10),
  '中English混合Text无空格'.repeat(12),
  '`' + 'inlinecode'.repeat(16) + '`\n\n```\n' + 'blockcode'.repeat(18) + '\n```',
];
const engine = process.env.OVERFLOW_ENGINE || 'chromium';
const beforeCss = process.env.OVERFLOW_BASE ? execFileSync('git', ['show', `${process.env.OVERFLOW_BASE}:src/main/resources/web/css/chat.css`], { encoding: 'utf8' }) : null;
const browser = await loadPlaywright().mod[engine].launch({ headless: true });
const failures = [];
try {
  for (const width of [320, 360, 375, 390, 414, 430]) {
    const context = await browser.newContext({ viewport: { width, height: 844 }, hasTouch: true, reducedMotion: 'reduce' });
    try {
      const s = await createSession({ newPage: () => context.newPage() }, { width, height: 844, baseURL: 'https://stand.test/' });
      const { page } = s;
      if (beforeCss) await page.route('**/css/chat.css*', route => route.fulfill({ contentType: 'text/css', body: beforeCss }));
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
          const items = [...chat.querySelectorAll('.bubble, .error-card')];
          const nested = items.flatMap(el => [...el.querySelectorAll('*')].filter(c => c.tagName !== 'PRE' && !c.closest('pre') && c.clientWidth > 0).map(c => ({ tag: c.tagName, className: String(c.className), scroll: c.scrollWidth, client: c.clientWidth })));
          const preAncestors = [...chat.querySelectorAll('pre')].flatMap(pre => { const a = []; for (let p = pre.parentElement; p && p !== chat; p = p.parentElement) a.push({ tag: p.tagName, className: String(p.className), scroll: p.scrollWidth, client: p.clientWidth }); return a; });
          return { preCount: chat.querySelectorAll('pre').length, inlineCodeCount: chat.querySelectorAll('code:not(pre code)').length, viewport: innerWidth, document: document.documentElement.scrollWidth, scrolling: { scroll: document.scrollingElement.scrollWidth, client: document.scrollingElement.clientWidth }, visualOffset: visualViewport.offsetLeft, chat: rect(chat), nested, preAncestors,
            items: items.map(el => ({ rect: rect(el), scroll: el.scrollWidth, client: el.clientWidth, children: [...el.querySelectorAll(':scope > span')].map(c => ({ scroll: c.scrollWidth, client: c.clientWidth })) })) };
        });
        const { chat, items } = result;
        if (index === 0 && (width === 375 || width === 390)) console.log(JSON.stringify({ engine, phase: beforeCss ? 'base' : 'fixed', width, result }));
        if ((index === 5 && (result.preCount < 1 || result.inlineCodeCount < 1)) || result.document > width || result.scrolling.scroll > result.scrolling.client || Math.abs(result.visualOffset) > 1 || chat.left < -1 || chat.right > width + 1 || items.length !== 2 || [...result.nested, ...result.preAncestors].some(x => x.scroll > x.client + 1) || items.some(x => x.rect.left < chat.left - 1 || x.rect.right > chat.right + 1 || x.scroll > x.client + 1 || x.children.some(c => c.scroll > c.client + 1))) failures.push({ width, fixture: index, result });
        if (process.env.OVERFLOW_EVIDENCE && index === 0 && (width === 375 || width === 390)) {
          mkdirSync(process.env.OVERFLOW_EVIDENCE, { recursive: true });
          await page.evaluate(data => { const label = document.createElement('pre'); label.style.cssText = 'position:fixed;z-index:99999;top:0;left:0;background:white;color:black;font:9px monospace;white-space:pre-wrap;max-width:100vw'; label.textContent = JSON.stringify(data); document.body.append(label); }, result);
          await page.screenshot({ path: join(process.env.OVERFLOW_EVIDENCE, `${process.env.OVERFLOW_PHASE || 'run'}-${width}.png`) });
          await page.evaluate(() => document.body.lastElementChild.remove());
        }
      }
      // Generic inventory scan: exercise every supported card already mounted by the
      // fixture; report absent families rather than pretending they were exercised.
      await page.evaluate(async () => {
        document.querySelector('#chat').replaceChildren();
        const { renderAskUser } = await import('/js/chat.js');
        const { chatViews, setActiveView } = await import('/js/chatView.js');
        const state = (await import('/js/state.js')).default;
        setActiveView(chatViews.primary); state.ws = { readyState: 1, send() {} };
        renderAskUser([{ question: 'question', options: ['option'], multiSelect: false }], 'visual-root', 'Nebula', 'overflow-ask');
      });
      const cards = await page.evaluate(() => {
        const selectors = ['.option-box', '.llm-failure-card', '.nfc', '.notice-card', '.error-card', '.tool-card', '.delegate-card', '.bg-card', '.ask-card', '.decision-card'];
        const chat = document.querySelector('#chat');
        return selectors.map(selector => {
          const nodes = [...chat.querySelectorAll(selector)];
          return { selector, count: nodes.length, nodes: nodes.map(card => {
            const target = card.querySelector('p, .option-question, .ask-question, .nfc-body') || card;
            const probe = document.createElement('span'); probe.textContent = 'longtoken'.repeat(20); target.append(probe);
            const cr = card.getBoundingClientRect(), r = chat.getBoundingClientRect();
            const bad = [...card.querySelectorAll('*'), card].filter(el => el.clientWidth > 0 && el.scrollWidth > el.clientWidth + 1).map(el => ({ className: String(el.className), scroll: el.scrollWidth, client: el.clientWidth }));
            const out = { left: cr.left, right: cr.right, chatLeft: r.left, chatRight: r.right, document: document.documentElement.scrollWidth, bad }; probe.remove(); return out;
          }) };
        });
      });
      console.log('CARD INVENTORY ' + JSON.stringify({ width, cards }));
      for (const card of cards) for (const node of card.nodes) if (node.left < node.chatLeft - 1 || node.right > node.chatRight + 1 || node.document > width || node.bad.length) failures.push({ width, card: card.selector, node });
    } finally { await context.close(); }
  }
} finally { await browser.close(); }
assert.deepEqual(failures, [], JSON.stringify(failures, null, 2));
console.log('PASS mobile-text-overflow: 6 viewports × 6 fixtures × 2 message families');
