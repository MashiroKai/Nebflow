// image-upload-no-data-regression.spec.mjs — Regression suite for
// `[image: xxx.png (无数据)]` bug across:
//   1. Busy-direct send (`consoleInputMode() === 'direct'`) with Chinese+space filename
//   2. Async slow-upload race (clicking/calling send() while upload is in-flight)
//   3. Upload failure / missing-path server response (explicit error, never sends hollow frame)
//   4. Input history recall (`restoreEntryAttachments`) preserving `path`
//   5. Queue mode + `sendImmediate` preserving `path`
//   6. Backend disk persistence (`uploads/<sid>/...`) and no `(无数据)` degradation

import { test, expect } from '@playwright/test';
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { establishSession } from './helpers/session-rail.mjs';

const BASE_URL = process.env.BASE_URL ?? 'http://localhost:8094';
const NEBFLOW_HOME = process.env.NEBFLOW_HOME ?? process.env.NEBFLOW_HOME_DIR ?? '';
function defaultToken() {
  const envTok = process.env.NEBFLOW_TOKEN ?? process.env.TOKEN;
  if (envTok) return envTok;
  if (!NEBFLOW_HOME) return '';
  try { return JSON.parse(readFileSync(join(NEBFLOW_HOME, 'auth.json'), 'utf8')); } catch { return ''; }
}
const TOKEN = defaultToken();

const CJK_IMG_NAME = '截屏2026-12-08 14.53.28.png';

async function enter(page) {
  await page.route('**/api/neblink/status', async (route) => {
    const resp = await route.fetch();
    const body = await resp.json();
    body.enrollIsolated = true;
    await route.fulfill({ response: resp, json: body });
  });
  await page.addInitScript(() => {
    try { localStorage.setItem('nebflow_locale', 'zh-CN'); } catch { /* ignore */ }
  });
  await establishSession(BASE_URL, TOKEN, page);
  await page.waitForFunction(() => {
    const c = document.getElementById('chat');
    return c && c.getBoundingClientRect().width > 100;
  }, null, { timeout: 20000 });
  await page.waitForTimeout(800);
  await page.waitForFunction(async () => {
    const cv = await import('/js/chatView.js');
    const st = (await import('/js/state.js')).default;
    const v = cv.activeView;
    return !!(v && v.sessionId && v.dom && v.dom.input && st && st.ws && st.ws.readyState === 1);
  }, null, { timeout: 30000 });
}

test('busy-direct send, slow-upload race, failure guard, history recall & sendImmediate all preserve image path', async ({ page }) => {
  expect(TOKEN, 'TOKEN/NEBFLOW_TOKEN must be set for this instance-backed spec').toBeTruthy();

  const sentFrames = [];
  const recvFrames = [];
  page.on('websocket', (ws) => {
    ws.on('framesent', (f) => {
      try {
        const j = JSON.parse(String(f.payload || ''));
        if (j && Array.isArray(j.attachments) && j.attachments.length > 0) sentFrames.push(j);
      } catch { /* ignore */ }
    });
    ws.on('framereceived', (f) => {
      const p = String(f.payload || '');
      if (p.includes('attachmentsSaved')) recvFrames.push(p);
    });
  });

  await enter(page);

  // ── 1. Busy-direct send with Chinese+space filename ──────────────────────
  sentFrames.length = 0;
  recvFrames.length = 0;
  const sid = await page.evaluate(async (name) => {
    const c = document.createElement('canvas');
    c.width = 160; c.height = 120;
    const g = c.getContext('2d');
    g.fillStyle = '#1565c0'; g.fillRect(0, 0, 160, 120);
    const blob = await new Promise((r) => c.toBlob(r, 'image/png'));
    const file = new File([blob], name, { type: 'image/png' });

    const att = await import('/js/input/attachments.js');
    const inputMod = await import('/js/input.js');
    const cv = await import('/js/chatView.js');
    const st = (await import('/js/state.js')).default;
    const view = cv.activeView;
    await att.addFileAttachment(file);

    // Simulate busy session in default 'direct' mode
    st.busySessionIds.add(view.sessionId);
    view.dom.input.value = 'busy direct cjk screenshot';
    inputMod.send();
    st.busySessionIds.delete(view.sessionId);
    return view.sessionId;
  }, CJK_IMG_NAME);

  await expect.poll(() => sentFrames.length, { timeout: 10000 }).toBeGreaterThanOrEqual(1);
  const busyAtt = sentFrames[0].attachments[0];
  expect(busyAtt.name).toBe(CJK_IMG_NAME);
  expect(busyAtt.path, 'busy-direct frame must carry uploaded path').toBeTruthy();
  expect(existsSync(busyAtt.path), `uploaded file must exist on disk: ${busyAtt.path}`).toBe(true);

  await expect.poll(() => recvFrames.length, { timeout: 10000 }).toBeGreaterThanOrEqual(1);
  const savedPayload = JSON.parse(recvFrames[0]);
  expect(savedPayload.attachments?.[0]?.path).toBeTruthy();
  expect(savedPayload.attachments?.[0]?.type).toBe('image');

  // ── 2. Async slow-upload race: send() immediately while uploading ────────
  sentFrames.length = 0;
  let releaseSlowUpload;
  const slowUploadGate = new Promise((r) => { releaseSlowUpload = r; });
  await page.route('**/api/uploads/single*', async (route) => {
    await slowUploadGate;
    await route.continue();
  });

  await page.evaluate(async (name) => {
    const c = document.createElement('canvas');
    c.width = 120; c.height = 90;
    const g = c.getContext('2d');
    g.fillStyle = '#2e7d32'; g.fillRect(0, 0, 120, 90);
    const blob = await new Promise((r) => c.toBlob(r, 'image/png'));
    const file = new File([blob], name, { type: 'image/png' });

    const att = await import('/js/input/attachments.js');
    const inputMod = await import('/js/input.js');
    const cv = await import('/js/chatView.js');
    const view = cv.activeView;
    view.isSending = false;
    // Fire without await, then immediately trigger send()
    void att.addFileAttachment(file);
    view.dom.input.value = 'slow upload race test';
    inputMod.send();
  }, CJK_IMG_NAME);

  // Give microtasks/timers a moment — must NOT have sent while upload is gated
  await page.waitForTimeout(350);
  expect(sentFrames.length, 'must not send hollow frame while upload is still in flight').toBe(0);

  // Release upload -> send() must auto-resume and send with non-empty path
  releaseSlowUpload();
  await page.unroute('**/api/uploads/single*');
  await expect.poll(() => sentFrames.length, { timeout: 15000 }).toBeGreaterThanOrEqual(1);
  expect(sentFrames[0].attachments[0].path).toBeTruthy();
  expect(sentFrames[0].attachments[0].name).toBe(CJK_IMG_NAME);

  // ── 3. Upload failure: must block send and show error ────────────────────
  sentFrames.length = 0;
  await page.route('**/api/uploads/single*', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ ok: true, path: '' }),
    });
  });

  const errResult = await page.evaluate(async (name) => {
    const c = document.createElement('canvas');
    c.width = 64; c.height = 64;
    const blob = await new Promise((r) => c.toBlob(r, 'image/png'));
    const file = new File([blob], name, { type: 'image/png' });
    const att = await import('/js/input/attachments.js');
    const inputMod = await import('/js/input.js');
    const cv = await import('/js/chatView.js');
    const view = cv.activeView;
    view.isSending = false;
    await att.addFileAttachment(file);
    await view.pendingAttachments[0]?._uploadPromise;
    const stateAfter = view.pendingAttachments.map(a => ({ uploadState: a.uploadState, uploadError: a.uploadError }));
    view.dom.input.value = 'should not send';
    inputMod.send();
    return stateAfter;
  }, CJK_IMG_NAME);

  await page.unroute('**/api/uploads/single*');
  expect(errResult[0].uploadState).toBe('error');
  expect(sentFrames.length, 'failed upload must never emit WS frame').toBe(0);

  // Clean up failed attachment before next check
  await page.evaluate(async () => {
    const cv = await import('/js/chatView.js');
    cv.activeView.pendingAttachments = [];
    cv.activeView.dom.input.value = '';
    cv.activeView.isSending = false;
  });

  // ── 4. History recall preserves path ─────────────────────────────────────
  const recalled = await page.evaluate(async () => {
    const st = (await import('/js/state.js')).default;
    const hs = await import('/js/input/historyStore.js');
    const idx = st.inputHistory.length - 1;
    const res = await hs.restoreEntryAttachments(idx);
    return res;
  });
  expect(recalled.lost).toBe(0);
  expect(recalled.atts.length).toBe(1);
  expect(recalled.atts[0].path).toBeTruthy();

  // ── 5. Queue mode + sendImmediate preserves path ─────────────────────────
  sentFrames.length = 0;
  await page.evaluate(async (name) => {
    const c = document.createElement('canvas');
    c.width = 80; c.height = 60;
    const blob = await new Promise((r) => c.toBlob(r, 'image/png'));
    const file = new File([blob], name, { type: 'image/png' });
    const att = await import('/js/input/attachments.js');
    const inputMod = await import('/js/input.js');
    const cv = await import('/js/chatView.js');
    const st = (await import('/js/state.js')).default;
    const view = cv.activeView;
    view.isSending = false;
    await att.addFileAttachment(file);
    localStorage.setItem('nebflow_console_input_mode', 'queue');
    st.busySessionIds.add(view.sessionId);
    view.dom.input.value = 'queued sendImmediate test';
    inputMod.send();
    st.busySessionIds.delete(view.sessionId);
    localStorage.removeItem('nebflow_console_input_mode');
    // Trigger sendImmediate via queue bar button
    const btn = document.querySelector('.queue-send-now, [data-action="immediate"]');
    if (btn) btn.click();
  }, CJK_IMG_NAME);

  await expect.poll(() => sentFrames.length, { timeout: 10000 }).toBeGreaterThanOrEqual(1);
  expect(sentFrames[0].attachments[0].path).toBeTruthy();
  expect(sentFrames[0].attachments[0].name).toBe(CJK_IMG_NAME);
});
