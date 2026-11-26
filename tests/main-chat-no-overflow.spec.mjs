import { test, expect, devices } from '@playwright/test';
import { createSession } from '../scripts/lib/visual-harness.mjs';

const fileName = 'Markdown全局渲染标准设计__20261126_122431.md';
const long = 'unbreakablelongcontent'.repeat(25);
const messages = [
  { type: 'tool', label: 'Schedule(create)', summary: 'Scheduled task eb94d338', content: 'Scheduled task eb94d338 for 2026-11-26 14:15', isError: false, input: JSON.stringify({ action: 'create', kind: 'task', name: 'sbt-window-handoff', content: '先 `pgrep -fl isolated-sbt.py; echo "exit=$?"` ' + long, triggerAt: 1795673700000, project: 'stand' }) },
  { type: 'user', text: '可以实施', quote: { refMessageId: 'fixture-file', excerpt: '[文件]...', senderRole: 'ai', senderName: 'Spider', attachments: [{ type: 'file', name: fileName, path: '/fixture/' + fileName }] } },
];
for (const width of [375, 390, 430, 1280]) {
  test(`main chat remains inside viewport at ${width}`, async ({ browser }) => {
    const mobile = width < 500;
    const session = await createSession(browser, { width, height: 844, colorScheme: 'light', isMobile: mobile, hasTouch: mobile, userAgent: mobile ? devices['iPhone 13'].userAgent : undefined });
    try {
      await session.boot({ messages });
      const page = session.page;
      if (mobile) await expect(page.locator('#mobile-dock')).toBeVisible();
      await expect(page.locator('#chat .schedule-card')).toHaveCount(1);
      await expect(page.locator('#chat .msg-quote-att-file')).toHaveCount(1);
      if (process.env.OVERFLOW_SCREENSHOT_DIR) await page.screenshot({ path: `${process.env.OVERFLOW_SCREENSHOT_DIR}/${width}.png` });
      const geometry = await page.evaluate(() => {
        const chat = document.querySelector('#chat'), r = chat.getBoundingClientRect();
        return { documentScrollWidth: document.documentElement.scrollWidth, documentClientWidth: document.documentElement.clientWidth, scrollWidth: chat.scrollWidth, clientWidth: chat.clientWidth, left: r.left, right: r.right, bubbles: [...chat.querySelectorAll('.bubble, .msg-quote-att-file')].map(el => { const b = el.getBoundingClientRect(); return { className: el.className, left: b.left, right: b.right, width: b.width }; }).filter(b => b.width > 0) };
      });
      expect(geometry.documentScrollWidth).toBeLessThanOrEqual(geometry.documentClientWidth);
      expect(geometry.scrollWidth, JSON.stringify(geometry)).toBeLessThanOrEqual(geometry.clientWidth);
      for (const bubble of geometry.bubbles) {
        expect(bubble.left, JSON.stringify(bubble)).toBeGreaterThanOrEqual(geometry.left - 1);
        expect(bubble.right, JSON.stringify(bubble)).toBeLessThanOrEqual(geometry.right + 1);
      }
    } finally { await session.close(); }
  });
}
