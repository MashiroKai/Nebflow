// Primary conversation display preferences: settings must expose independent controls.
import { test, expect } from '@playwright/test';
import { createSession } from '../scripts/lib/visual-harness.mjs';

for (const path of ['history', 'live', 'reconnect']) {
  test(`all-off visible layers: ${path}`, async ({ browser }) => {
    const session = await createSession(browser, { width: 1280, height: 800 });
    try {
      await session.boot({ messages: [
        { type: 'user', text: 'own green fixture' },
        { type: 'user', injected: true, source: 'delegate', eventType: 'completed', sender: 'worker', text: 'injected fixture' },
      ] });
      const page = session.page;
      const ownBefore = await page.locator('#chat .bubble.user:not(.injected)').first().evaluate(el => getComputedStyle(el).backgroundColor);
      await page.locator('#settings-btn').click();
      await page.locator('#message-display-entry').click();
      await page.locator('#toggle-main-blue-messages').click();
      await page.locator('#toggle-main-non-report').click();
      await page.locator('#settings-modal-close').click();
      if (path === 'history') {
        await page.evaluate(async () => {
          const { default: state, LS_SESSIONS_KEY } = await import('/js/state.js');
          const { restoreFromStorage } = await import('/js/persistence.js');
          localStorage.setItem(LS_SESSIONS_KEY, JSON.stringify({ [state.activeSessionId]: [
            { type: 'ai', text: 'process one' }, { type: 'ai', text: 'process two' },
            { type: 'ai', text: 'process exterior<report>report fixture</report>closing fixture' },
          ] }));
          restoreFromStorage();
        });
      } else if (path === 'live') {
        await page.evaluate(async () => {
          const chat = await import('/js/chat.js');
          for (const text of ['process one', 'process two', 'process exterior<report>report fixture</report>closing fixture']) { chat.appendAiText(text); chat.finishAi(); }
        });
      } else {
        await page.evaluate(async () => {
          const { default: state } = await import('/js/state.js');
          const { activeView } = await import('/js/chatView.js');
          const { replayHistoryPageInitialLoad } = await import('/js/chat/historyReplay.js');
          const sid = state.activeSessionId;
          state.busySessionIds.delete(sid);
          state.pendingRestore[sid] = { text: 'process exterior<report>report fixture</report>closing fixture' };
          replayHistoryPageInitialLoad({ type: 'historyPage', sessionId: sid, messages: [
            { type: 'user', text: 'own green fixture' },
            { type: 'user', injected: true, source: 'delegate', eventType: 'completed', sender: 'worker', text: 'injected fixture' },
            { type: 'ai', text: 'process one' }, { type: 'ai', text: 'process two' },
          ] }, activeView);
        });
      }
      const counts = await page.evaluate(() => {
        const visible = el => { const r = el.getBoundingClientRect(), s = getComputedStyle(el); return r.width > 0 && r.height > 0 && s.visibility !== 'hidden' && s.display !== 'none'; };
        const chat = document.querySelector('#chat');
        const bubbles = [...chat.querySelectorAll('.bubble')];
        const rows = [...chat.querySelectorAll(':scope > .row')];
        return {
          injected: bubbles.filter(el => el.matches('.injected') && visible(el)).length,
          process: bubbles.filter(el => /process (one|two|exterior)|closing fixture/.test(el.innerText) && visible(el)).length,
          hiddenRowsWithBox: rows.filter(el => (el.matches('.nf-main-no-report') || el.querySelector(':scope > .bubble.injected')) && visible(el)).length,
          report: bubbles.filter(el => el.innerText.includes('report fixture') && visible(el)).length,
          own: bubbles.filter(el => el.innerText.includes('own green fixture') && !el.matches('.injected') && visible(el)).map(el => getComputedStyle(el).backgroundColor),
        };
      });
      expect(counts.injected).toBe(0);
      expect(counts.process).toBe(0);
      expect(counts.hiddenRowsWithBox).toBe(0);
      expect(counts.report).toBeGreaterThan(0);
      expect(counts.own.length).toBeGreaterThan(0);
      expect(counts.own[0]).toBe(ownBefore);
      const channels = await page.evaluate(color => {
        const canvas = document.createElement('canvas'); canvas.width = canvas.height = 1;
        const ctx = canvas.getContext('2d'); ctx.fillStyle = color; ctx.fillRect(0, 0, 1, 1);
        return [...ctx.getImageData(0, 0, 1, 1).data];
      }, counts.own[0]);
      expect(channels[1]).toBeGreaterThan(channels[0]);
      expect(channels[1]).toBeGreaterThan(channels[2]);
    } finally { await session.close(); }
  });
}

for (const [device, width, height] of [['desktop', 1280, 800], ['mobile', 390, 844]]) {
  for (const theme of ['light', 'dark']) {
    test(`settings hints match schedule geometry ${device} ${theme}`, async ({ browser }) => {
      const session = await createSession(browser, { width, height, colorScheme: theme });
      try {
        await session.boot();
        const page = session.page;
        if (device === 'desktop') await page.locator('#settings-btn').click();
        else {
          await page.locator('#mobile-dock .dock-key[data-dock=workbench]').click();
          await page.locator('.mobile-page[data-page=workbench] .mf-hub-row[data-hub-page=settings]').click();
        }
        const measure = async (id, rowSelector) => page.evaluate(({ id, rowSelector }) => {
          const hint = document.getElementById(id);
          const row = rowSelector ? document.querySelector(rowSelector).closest('.set-row') : hint.previousElementSibling;
          const a = hint.getBoundingClientRect(), b = row.getBoundingClientRect(), s = getComputedStyle(hint);
          return { gap: a.top - b.bottom, left: a.left - b.left + parseFloat(s.paddingLeft), font: parseFloat(s.fontSize), line: parseFloat(s.lineHeight), color: s.color, parent: hint.parentElement.id, rowClass: row.className };
        }, { id, rowSelector });
        const ref = await measure('schedule-off-hint', '#toggle-schedule');
        await page.locator('#message-display-entry').click();
        if (device === 'mobile') await page.locator('.mobile-page[data-page="settings-message-display"].live #main-blue-hint').waitFor();
        for (const id of ['main-blue-hint', 'main-non-report-hint']) {
          const got = await measure(id);
          expect(got.parent).toBe('message-display-body');
          expect(got.rowClass).toContain('set-row');
          for (const key of ['gap', 'left', 'font', 'line']) expect(Math.abs(got[key] - ref[key]), `${id} ${key}`).toBeLessThanOrEqual(1);
          expect(got.color).toBe(ref.color);
        }
      } finally { await session.close(); }
    });
  }
}

for (const path of ['history', 'live', 'reconnect']) {
  test(`workline after visible content and removed on completion: ${path}`, async ({ browser }) => {
    const session = await createSession(browser, { width: 1280, height: 800 });
    try {
      await session.boot({ messages: [{ type: 'user', text: 'question' }] });
      await session.page.evaluate(async path => {
        const { activeView } = await import('/js/chatView.js');
        const { startWorklineDots } = await import('/js/workline.js');
        startWorklineDots(activeView);
        if (path === 'history') {
          const { default: state, LS_SESSIONS_KEY } = await import('/js/state.js');
          localStorage.setItem(LS_SESSIONS_KEY, JSON.stringify({ [state.activeSessionId]: [{ type: 'ai', text: 'history content' }] }));
          (await import('/js/persistence.js')).restoreFromStorage();
        } else if (path === 'live') {
          (await import('/js/chat.js')).appendAiText('live content');
        } else {
          const { default: state } = await import('/js/state.js');
          const sid = state.activeSessionId;
          state.busySessionIds.add(sid);
          state.sessionTexts[sid] = 'reconnect partial content';
          (await import('/js/chat/historyReplay.js')).replayHistoryPageInitialLoad({ type: 'historyPage', sessionId: sid, messages: [{ type: 'user', text: 'reconnect question' }] }, activeView);
        }
        await new Promise(resolve => requestAnimationFrame(resolve));
      }, path);
      const line = session.page.locator('#chat .nf-workline');
      await expect(line).toHaveCount(1);
      await expect(line).toBeVisible();
      expect(await line.evaluate(el => [...el.parentElement.children].filter(node => {
        const r = node.getBoundingClientRect(), s = getComputedStyle(node);
        return r.width > 0 && r.height > 0 && s.display !== 'none' && s.visibility !== 'hidden';
      }).at(-1) === el)).toBe(true);
      await session.page.evaluate(async () => {
        const { activeView } = await import('/js/chatView.js');
        (await import('/js/turnGroup.js')).collapseTurn(activeView);
      });
      await expect(line).toHaveCount(0);
    } finally { await session.close(); }
  });
}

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

test('direct injected append keeps workline last', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [{ type: 'user', text: 'question' }] });
    const result = await session.page.evaluate(async () => {
      const { activeView } = await import('/js/chatView.js');
      const { startWorklineDots } = await import('/js/workline.js');
      const { renderInjectedBubble } = await import('/js/chat/injectedRows.js');
      startWorklineDots(activeView);
      const chat = activeView.dom.chat;
      const original = chat.querySelector('.nf-workline');
      renderInjectedBubble('message', 'delegate', Date.now(), 'completed', 'worker');
      await new Promise(resolve => requestAnimationFrame(resolve));
      return chat.lastElementChild === original;
    });
    expect(result).toBe(true);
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
    const revived = await session.page.evaluate(async () => {
      const { activeView } = await import('/js/chatView.js');
      const { renderInjectedBubble } = await import('/js/chat/injectedRows.js');
      renderInjectedBubble('after', 'delegate', Date.now(), 'completed', 'worker');
      await new Promise(resolve => requestAnimationFrame(resolve));
      return !!activeView.dom.chat.querySelector('.nf-workline');
    });
    expect(revived).toBe(false);
  } finally { await session.close(); }
});

test('legacy unmarked history obeys non-report switch', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [
      { type: 'user', text: 'question' },
      { type: 'ai', text: 'legacy private narration' },
      { type: 'ai', text: 'legacy outside<report>legacy visible report</report>' },
    ] });
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await expect(session.page.locator('#chat')).not.toContainText('legacy private narration', { useInnerText: true });
    await expect(session.page.locator('#chat')).not.toContainText('legacy outside', { useInnerText: true });
    await expect(session.page.locator('#chat')).toContainText('legacy visible report', { useInnerText: true });
  } finally { await session.close(); }
});

test('report copy excludes outside text when non-report is off', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.page.addInitScript(() => {
      window.__copiedText = '';
      Object.defineProperty(navigator, 'clipboard', { value: { writeText: async text => { window.__copiedText = text; } } });
    });
    await session.boot({ messages: [{ type: 'user', text: 'question' }, { type: 'ai', isRoot: true, text: 'outside secret<report>report only</report>', timestamp: 1795320001000 }] });
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await session.page.locator('#chat .row.ai .msg-copy:not(.msg-quote-btn)').click();
    expect(await session.page.evaluate(() => window.__copiedText)).toBe('report only');
  } finally { await session.close(); }
});

test('hidden zero-block has no quote entry; report quote excludes narration', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [
      { type: 'user', text: 'question' },
      { type: 'ai', text: 'private zero', timestamp: 1795320001000 },
      { type: 'ai', text: 'private prefix<report>quoted report</report>', timestamp: 1795320002000 },
    ] });
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    const zero = session.page.locator('#chat > .row.ai').filter({ hasText: 'private zero' });
    await expect(zero).toBeHidden();
    await expect(zero.locator('.msg-quote-btn')).toBeHidden();
    const report = session.page.locator('#chat > .row.ai').filter({ hasText: 'quoted report' });
    await report.locator('.msg-quote-btn').click();
    const refs = await session.page.evaluate(async () => (await import('/js/chatView.js')).activeView.pendingAttachments);
    expect(JSON.stringify(refs)).toContain('quoted report');
    expect(JSON.stringify(refs)).not.toContain('private prefix');
  } finally { await session.close(); }
});

test('default-on copy preserves original report source', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.page.addInitScript(() => {
      window.__copiedText = '';
      Object.defineProperty(navigator, 'clipboard', { value: { writeText: async text => { window.__copiedText = text; } } });
    });
    await session.boot({ messages: [{ type: 'user', text: 'question' }, { type: 'ai', isRoot: true, text: 'outside<report>report</report>', timestamp: 1795320001000 }] });
    await session.page.locator('#chat .row.ai .msg-copy:not(.msg-quote-btn)').click();
    expect(await session.page.evaluate(() => window.__copiedText)).toBe('outside<report>report</report>');
  } finally { await session.close(); }
});

test('default-on quote preserves existing report excerpt', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [{ type: 'user', text: 'question' }, { type: 'ai', text: 'outside<report>report</report>', timestamp: 1795320001000 }] });
    await session.page.locator('#chat .row.ai .msg-quote-btn').click();
    const refs = await session.page.evaluate(async () => (await import('/js/chatView.js')).activeView.pendingAttachments);
    expect(refs[0].content.excerpt).toBe('report');
    expect(refs[0].content.fullText).toBe('outside<report>report</report>');
  } finally { await session.close(); }
});

test('live unmarked terminal narration is hidden with non-report disabled', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [{ type: 'user', text: 'question' }] });
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await session.page.evaluate(async () => {
      const chat = await import('/js/chat.js');
      chat.appendAiText('live private narration');
      chat.finishAi();
    });
    await expect(session.page.locator('#chat')).not.toContainText('live private narration', { useInnerText: true });
  } finally { await session.close(); }
});

test('live report and quote exclude exterior when non-report disabled', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [{ type: 'user', text: 'question' }] });
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await session.page.evaluate(async () => {
      const chat = await import('/js/chat.js');
      chat.appendAiText('live outside<report>live report</report>');
      chat.finishAi();
    });
    const row = session.page.locator('#chat > .row.ai').filter({ hasText: 'live report' });
    await expect(row).not.toContainText('live outside', { useInnerText: true });
    await row.locator('.msg-quote-btn').click();
    const refs = await session.page.evaluate(async () => (await import('/js/chatView.js')).activeView.pendingAttachments);
    expect(JSON.stringify(refs)).toContain('live report');
    expect(JSON.stringify(refs)).not.toContain('live outside');
  } finally { await session.close(); }
});

test('local history filters unmarked narration and report exterior', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot();
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await session.page.evaluate(async () => {
      const { default: state, LS_SESSIONS_KEY } = await import('/js/state.js');
      const { restoreFromStorage } = await import('/js/persistence.js');
      localStorage.setItem(LS_SESSIONS_KEY, JSON.stringify({ [state.activeSessionId]: [
        { type: 'ai', text: 'local hidden' },
        { type: 'ai', text: 'local outside<report>local report</report>' },
      ] }));
      document.querySelector('#chat').replaceChildren();
      restoreFromStorage();
    });
    await expect(session.page.locator('#chat')).not.toContainText('local hidden', { useInnerText: true });
    await expect(session.page.locator('#chat')).not.toContainText('local outside', { useInnerText: true });
    await expect(session.page.locator('#chat')).toContainText('local report', { useInnerText: true });
  } finally { await session.close(); }
});

test('reconnect busy partial narration is not visible when disabled', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot();
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await session.page.evaluate(async () => {
      const { default: state } = await import('/js/state.js');
      const { activeView } = await import('/js/chatView.js');
      const { replayHistoryPageInitialLoad } = await import('/js/chat/historyReplay.js');
      const sid = state.activeSessionId;
      state.busySessionIds.add(sid);
      state.sessionTexts[sid] = 'reconnect partial private';
      replayHistoryPageInitialLoad({ type: 'historyPage', sessionId: sid, messages: [] }, activeView);
    });
    await expect(session.page.locator('#chat')).not.toContainText('reconnect partial private', { useInnerText: true });
  } finally { await session.close(); }
});

test('reconnect completed unmarked report excludes outside text', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot();
    await session.page.locator('#settings-btn').click();
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await session.page.evaluate(async () => {
      const { default: state } = await import('/js/state.js');
      const { activeView } = await import('/js/chatView.js');
      const { replayHistoryPageInitialLoad } = await import('/js/chat/historyReplay.js');
      const sid = state.activeSessionId;
      state.busySessionIds.delete(sid);
      state.pendingRestore[sid] = { text: 'reconnect outside<report>reconnect report</report>' };
      replayHistoryPageInitialLoad({ type: 'historyPage', sessionId: sid, messages: [] }, activeView);
    });
    await expect(session.page.locator('#chat')).toContainText('reconnect report', { useInnerText: true });
    await expect(session.page.locator('#chat')).not.toContainText('reconnect outside', { useInnerText: true });
  } finally { await session.close(); }
});

test('settings expose blue-message and non-report switches', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot();
    await session.page.locator('#settings-btn').click();
    await expect(session.page.locator('#message-display-entry')).toBeVisible();
    await expect(session.page.locator('#message-display-entry')).toHaveAttribute('aria-expanded', 'false');
    await session.page.locator('#message-display-entry').click();
    await expect(session.page.locator('#message-display-entry')).toHaveAttribute('aria-expanded', 'true');
    await expect(session.page.locator('#message-display-body')).toHaveClass(/set-collapse-body/);
    await expect(session.page.locator('#toggle-main-blue-messages')).toBeVisible();
    await expect(session.page.locator('#toggle-main-non-report')).toBeVisible();
  } finally { await session.close(); }
});

for (const preference of ['injected', 'process']) {
  test(`independent ${preference} visibility toggles off and on`, async ({ browser }) => {
    const session = await createSession(browser, { width: 1280, height: 800 });
    try {
      await session.boot({ messages: [
        { type: 'user', text: 'own message' },
        { type: 'user', injected: true, source: 'delegate', eventType: 'completed', sender: 'worker', text: 'event' },
        { type: 'ai', text: 'narration unique<report>report unique</report>closing unique' },
      ] });
      const page = session.page, chat = page.locator('#chat');
      const injected = chat.locator('.bubble.injected');
      const original = chat.locator('.nf-main-original').filter({ hasText: 'narration unique' });
      await expect(injected).toBeVisible();
      await expect(original).toBeVisible();
      await page.locator('#settings-btn').click();
      await page.locator('#message-display-entry').click();
      await page.locator(preference === 'injected' ? '#toggle-main-blue-messages' : '#toggle-main-non-report').click();
      await page.locator('#settings-modal-close').click();
      if (preference === 'injected') { await expect(injected).toBeHidden(); await expect(original).toBeVisible(); }
      else { await expect(original).toBeHidden(); await expect(injected).toBeVisible(); }
      await expect(chat).toContainText('report unique', { useInnerText: true });
      await page.locator('#settings-btn').click();
      if (await page.locator('#message-display-entry').getAttribute('aria-expanded') === 'false') await page.locator('#message-display-entry').click();
      await page.locator(preference === 'injected' ? '#toggle-main-blue-messages' : '#toggle-main-non-report').click();
      await page.locator('#settings-modal-close').click();
      await expect(injected).toBeVisible();
      await expect(original).toBeVisible();
    } finally { await session.close(); }
  });
}

test('each display switch restores its own visible history content', async ({ browser }) => {
  const session = await createSession(browser, { width: 1280, height: 800 });
  try {
    await session.boot({ messages: [
      { type: 'user', text: 'own message' },
      { type: 'user', injected: true, source: 'delegate', eventType: 'completed', sender: 'worker', text: 'event' },
      { type: 'ai', text: 'process before<report>final report</report>closing note' },
    ] });
    const page = session.page, chat = page.locator('#chat');
    await expect(chat.locator('.bubble.injected')).toBeVisible();
    await expect(chat).toContainText('process before', { useInnerText: true });
    await page.locator('#settings-btn').click();
    await page.locator('#message-display-entry').click();
    await page.locator('#toggle-main-blue-messages').click();
    await page.locator('#toggle-main-non-report').click();
    await page.locator('#settings-modal-close').click();
    await expect(chat.locator('.bubble.injected')).toBeHidden();
    await expect(chat).not.toContainText('process before', { useInnerText: true });
    await expect(chat).not.toContainText('closing note', { useInnerText: true });
    await expect(chat).toContainText('final report', { useInnerText: true });
    await expect(chat).toContainText('own message', { useInnerText: true });
    await page.locator('#settings-btn').click();
    if (await page.locator('#message-display-entry').getAttribute('aria-expanded') === 'false') await page.locator('#message-display-entry').click();
    await page.locator('#toggle-main-blue-messages').click();
    await page.locator('#toggle-main-non-report').click();
    await page.locator('#settings-modal-close').click();
    await expect(chat.locator('.bubble.injected')).toBeVisible();
    await expect(chat).toContainText('process before', { useInnerText: true });
    await expect(chat).toContainText('closing note', { useInnerText: true });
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
    await session.page.locator('#message-display-entry').click();
    await session.page.locator('#toggle-main-blue-messages').click();
    await session.page.locator('#toggle-main-non-report').click();
    await session.page.locator('#settings-modal-close').click();
    await expect(session.page.locator('#chat .bubble.injected')).toBeHidden();
    await expect(session.page.locator('#chat')).not.toContainText('secret narration', { useInnerText: true });
    await expect(session.page.locator('#chat')).not.toContainText('outside narration', { useInnerText: true });
    await expect(session.page.locator('#chat')).toContainText('visible report', { useInnerText: true });
  } finally { await session.close(); }
});
