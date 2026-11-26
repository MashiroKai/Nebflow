// Primary conversation display preferences: settings must expose independent controls.
import { test, expect } from '@playwright/test';
import { createSession } from '../scripts/lib/visual-harness.mjs';

test('settings expose blue-message and non-report switches', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot();
    await session.page.locator('#settings-btn').click();
    await expect(session.page.locator('#toggle-main-blue-messages')).toBeVisible();
    await expect(session.page.locator('#toggle-main-non-report')).toBeVisible();
  } finally { await session.close(); }
});

test('all off hides injected messages and root narration but keeps report', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [
      { type: 'user', text: 'question' },
      { type: 'user', injected: true, source: 'delegate', eventType: 'completed', sender: 'worker', text: 'injected detail' },
      { type: 'ai', isRoot: true, text: 'secret narration' },
      { type: 'ai', isRoot: true, text: 'outside narration<report>visible report</report>' },
    ] });
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#toggle-main-blue-messages').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await expect(session.page.locator('#chat .bubble.injected')).toBeHidden();
    await expect(session.page.locator('#chat')).not.toContainText('secret narration', { useInnerText: true });
    await expect(session.page.locator('#chat')).not.toContainText('outside narration', { useInnerText: true });
    await expect(session.page.locator('#chat')).toContainText('visible report', { useInnerText: true });
  } finally { await session.close(); }
});
