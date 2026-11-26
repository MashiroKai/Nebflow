import { test, expect, devices } from '@playwright/test';
import { createSession } from '../scripts/lib/visual-harness.mjs';

const long = 'averylongunbrokenword'.repeat(30);
const items = [
  ['table', { type: 'ai', text: '| Header A | Header B | Header C | Header D | Header E | Header F |\n|---|---|---|---|---|---|\n| ' + Array(6).fill(long).join(' | ') + ' |' }],
  ['code', { type: 'ai', text: '```text\n' + long + '\n```' }],
  ['mermaid', { type: 'ai', text: '```mermaid\ngraph LR\nA[First long label] --> B[Second long label] --> C[Third long label]\n```' }],
  ['link', { type: 'ai', text: '[long link](https://example.com/' + long + ')' }],
  ['long-text', { type: 'ai', text: long }],
  ['image', { type: 'ai', text: '![sample](data:image/svg+xml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHdpZHRoPSI0MDAiIGhlaWdodD0iMjAwIj48cmVjdCB3aWR0aD0iNDAwIiBoZWlnaHQ9IjIwMCIgZmlsbD0iYmx1ZSIvPjwvc3ZnPg==)' }],
  ['file', { type: 'user', text: 'file', attachments: [{ type: 'file', name: long + '.md', path: '/fixture/' + long + '.md' }] }],
  ['reference', { type: 'user', text: '可以实施', quote: { refMessageId: 'missing', excerpt: '[文件]...', senderRole: 'ai', senderName: 'Spider', attachments: [{ type: 'file', name: 'Markdown全局渲染标准设计__20261126_122431.md', path: '/fixture/file.md' }] } }],
  ['tool', { type: 'tool', label: 'Bash', summary: 'complete', content: long, isError: false, input: JSON.stringify({ command: long }) }],
  ['thinking', { type: 'ai', text: 'Response', thinking: long }],
  ['ask', { type: 'askUser', items: [{ question: long, options: [{ label: 'A' }, { label: 'B' }] }], requestId: 'fixture-ask', agentName: 'Nebula' }],
  ['system', { type: 'system', content: long }],
  ['schedule', { type: 'tool', label: 'Schedule(create name)', summary: 'scheduled', content: 'Scheduled task eb94d338 for 2026-11-26 14:15', isError: false, input: JSON.stringify({ action: 'create', kind: 'task', name: 'sbt-window-handoff', content: '先 `pgrep -fl isolated-sbt.py; echo "exit=$?"`', triggerAt: 1795673700000 }) }],
];
test('all samples mobile screenshot', async ({ browser }) => {
  const s = await createSession(browser, { width: 390, height: 5000, isMobile: true, hasTouch: true, userAgent: devices['iPhone 13'].userAgent, colorScheme: 'light' });
  try {
    await s.boot({ messages: items.map(([, message]) => message) });
    await expect(s.page.locator('#mobile-dock')).toBeVisible();
    await expect(s.page.locator('#chat .option-box')).toBeVisible();
    if (process.env.OVERFLOW_ALL_SHOT) await s.page.screenshot({ path: process.env.OVERFLOW_ALL_SHOT, fullPage: true });
  } finally { await s.close(); }
});
for (const [kind, message] of items) for (const width of [375, 390, 430, 1280]) {
  test(`${kind} ${width}`, async ({ browser }) => {
    const mobile = width < 500;
    const s = await createSession(browser, { width, height: 844, isMobile: mobile, hasTouch: mobile, userAgent: mobile ? devices['iPhone 13'].userAgent : undefined });
    try {
      await s.boot({ messages: kind === 'tool' || kind === 'thinking' ? [{ type: 'user', text: 'question' }, { type: 'ai', text: 'process' }, message, { type: 'ai', text: 'answer', terminal: true }] : [message] });
      if (mobile) await expect(s.page.locator('#mobile-dock')).toBeVisible();
      if (kind === 'tool' || kind === 'thinking') {
        const row = s.page.locator(kind === 'tool' ? '#chat .row.tool' : '#chat .row.thinking-row').first();
        await expect(row).toHaveClass(/nf-tucked/);
        await expect(row).toBeHidden();
        const widths = await s.page.locator('#chat').evaluate(el => [el.scrollWidth, el.clientWidth]);
        expect(widths[0]).toBeLessThanOrEqual(widths[1]);
        return;
      }
      const selectors = { table: 'table', code: 'pre', mermaid: '.nf-mermaid', link: 'a', 'long-text': '.bubble.ai.nf-main-original', image: 'img', file: '.file-card', reference: '.msg-quote-att-file', tool: '.tool-card .body', thinking: '.thinking-content', ask: '.option-box', system: '.notice-card', schedule: '.schedule-card' };
      await expect(s.page.locator('#chat').locator(selectors[kind]).first()).toBeVisible();
      if (kind === 'table') {
        const table = s.page.locator('#chat table').first();
        expect((await table.textContent()).includes(long)).toBe(true);
        const sizes = await table.evaluate(el => ({ sw:el.scrollWidth, cw:el.clientWidth }));
        expect(sizes.sw).toBeLessThanOrEqual(sizes.cw);
      }
      if (kind === 'code') {
        const scroll = await s.page.locator('#chat pre code').first().evaluate(el => { const sw = el.scrollWidth, cw = el.clientWidth; el.scrollLeft = 100; return { sw, cw, left: el.scrollLeft }; });
        expect(scroll.sw).toBeGreaterThan(scroll.cw);
        expect(scroll.left).toBeGreaterThan(0);
      }
      if (kind === 'mermaid') {
        const svg = s.page.locator('#chat .nf-mermaid[data-mermaid-state="done"] .nf-mermaid-body svg');
        await expect(svg).toBeVisible({ timeout: 15000 });
        const sizes = await svg.evaluate(el => { const p=el.parentElement; return { w:el.getBoundingClientRect().width, pw:p.getBoundingClientRect().width, sw:p.scrollWidth, cw:p.clientWidth }; });
        expect(sizes.w).toBeLessThanOrEqual(sizes.pw + 1);
        expect(sizes.sw).toBeLessThanOrEqual(sizes.cw);
        await svg.click();
        await expect(s.page.locator('.nf-lightbox')).toBeVisible();
        await s.page.locator('.nf-lightbox-close').click();
      }
      const result = await s.page.evaluate(() => {
        const chat = document.querySelector('#chat'), r = chat.getBoundingClientRect();
        const elements = [...chat.querySelectorAll('.bubble, .msg-quote-att-file, .file-card, .ask-bub, .tool-card, .thinking-content, .notice-card')].map(e => { const b=e.getBoundingClientRect(); return { className: String(e.className), left:b.left, right:b.right, width:b.width }; }).filter(e=>e.width>0);
        return { left:r.left, right:r.right, sw:chat.scrollWidth, cw:chat.clientWidth, dw:document.documentElement.scrollWidth, dc:document.documentElement.clientWidth, elements };
      });
      expect(result.elements.length, JSON.stringify(result)).toBeGreaterThan(0);
      expect(result.sw, JSON.stringify(result)).toBeLessThanOrEqual(result.cw);
      expect(result.dw).toBeLessThanOrEqual(result.dc);
      for (const el of result.elements) { expect(el.left, JSON.stringify(el)).toBeGreaterThanOrEqual(result.left - 1); expect(el.right, JSON.stringify(el)).toBeLessThanOrEqual(result.right + 1); }
    } finally { await s.close(); }
  });
}
