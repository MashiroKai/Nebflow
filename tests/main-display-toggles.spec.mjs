// Primary conversation display preferences: settings must expose independent controls.
import { test, expect } from '@playwright/test';
import { createSession } from '../scripts/lib/visual-harness.mjs';

test('workline stays at bottom and disappears on completion', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [{ type: 'user', text: 'question' }, { type: 'ai', text: 'existing response' }] });
    await session.page.evaluate(async () => {
      const { activeView } = await import('/js/chatView.js');
      const { startWorklineDots } = await import('/js/workline.js');
      startWorklineDots(activeView);
    });
    const line = session.page.locator('#chat .nf-workline');
    await expect(line).toBeVisible();
    expect(await line.evaluate(el => el === el.parentElement.lastElementChild)).toBe(true);
    await session.page.evaluate(async () => {
      const { activeView } = await import('/js/chatView.js');
      const { collapseTurn } = await import('/js/turnGroup.js');
      collapseTurn(activeView);
    });
    await expect(line).toHaveCount(0);
  } finally { await session.close(); }
});

test('primary turn completion removes the status line', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [{ type: 'user', text: 'question' }] });
    await session.page.evaluate(async () => {
      const { activeView } = await import('/js/chatView.js');
      (await import('/js/workline.js')).startWorklineDots(activeView);
    });
    await expect(session.page.locator('#chat .nf-workline')).toBeVisible();
    await session.page.evaluate(async () => {
      const { activeView } = await import('/js/chatView.js');
      (await import('/js/turnGroup.js')).collapseTurn(activeView);
    });
    await expect(session.page.locator('#chat .nf-workline')).toHaveCount(0);
  } finally { await session.close(); }
});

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
