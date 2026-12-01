import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import { stripBrowserTakeoverGlue } from '../lib/browser-takeover-glue.mjs';

const beginGlue = '// BEGIN BROWSER TAKEOVER VIEWER GLUE';
const endGlue = '// END BROWSER TAKEOVER VIEWER GLUE';
test('viewer glue rejects unpaired markers', () => {
  assert.throws(() => stripBrowserTakeoverGlue(`${beginGlue}\ntakeover`), /unpaired/);
});
test('viewer glue rejects blocks longer than 40 lines', () => {
  assert.throws(() => stripBrowserTakeoverGlue(`${beginGlue}\ntakeover\n${'\n'.repeat(40)}${endGlue}`), /40 lines/);
});
test('viewer glue rejects dead markers', () => {
  assert.throws(() => stripBrowserTakeoverGlue(`${beginGlue}\nordinary\n${endGlue}`), /no takeover/);
});

function client(transport) {
  const source = readFileSync(new URL('../../src/main/resources/web/js/canvas.js', import.meta.url), 'utf8');
  const start = source.indexOf('function createCanvasWriterClient(');
  const end = source.indexOf('// END CANVAS WRITER CLIENT', start);
  const context = { transport };
  if (start >= 0 && end > start) vm.runInNewContext(source.slice(start, end) + '\nthis.make = createCanvasWriterClient;', context);
  return context.make ? context.make(transport) : { role: () => 'writer', claim: async () => {}, put: async () => true, lost: () => {} };
}

test('new client starts reader; a write auto-claims when the writer slot is free', async () => {
  let claimed = 0;
  const a = client({ claim: async () => { claimed++; return { role: 'writer', epoch: 1 }; }, put: async () => true });
  assert.equal(a.role(), 'reader');
  assert.equal(await a.put({}), true);
  assert.equal(claimed, 1);
  assert.equal(a.role(), 'writer');
});
test('explicit claim enables writing', async () => {
  const a = client({ claim: async () => ({role: 'writer', epoch: 1}), put: async () => true });
  await a.claim();
  assert.equal(a.role(), 'writer');
  assert.equal(await a.put({}), true);
});
test('preempted client returns to reader and rejects writing', async () => {
  const a = client({ claim: async () => ({role: 'writer', epoch: 1}), put: async () => false });
  await a.claim();
  assert.equal(await a.put({}), false);
  assert.equal(a.role(), 'reader');
  assert.equal(await a.put({}), false);
});

test('failed save transitions to unsynced reader, drafts the buffer, without canvas takeover handler', async () => {
  const source = readFileSync(new URL('../../src/main/resources/web/js/canvas.js', import.meta.url), 'utf8');
  const begin = source.indexOf('function writerChanged(');
  const end = source.indexOf('const canvasWriter = createCanvasWriterClient(', begin);
  assert.ok(begin >= 0 && end > begin);
  const notices = [];
  const drafts = [];
  const context = { localUnsynced: false, writerStatusEl: null, writerClaimEl: null,
    captureSeatDraft: () => drafts.push(1), window: { __showToast: m => notices.push(m) },
    serverPersistTimer: null, pendingPersistPayload: null, persistDirty: false, clearTimeout,
    // fixclaim 批（2026-12-01）：writerChanged 晋升臂新增的协作者（本测只走
    // 失权臂，桩为空保持断言面不变）。
    readerLocalTabs: new Set(), persistTabs: () => {}, hideCanvasPersistAlert: () => {} };
  vm.runInNewContext(source.slice(begin, end), context);
  const a = client({ claim: async () => ({role: 'writer', epoch: 1}), put: async () => false,
    changed: context.writerChanged, failed: () => { context.localUnsynced = true; context.writerChanged('reader'); } });
  await a.claim();
  assert.equal(await a.put({}), false);
  assert.equal(a.role(), 'reader');
  assert.equal(context.localUnsynced, true);
  // 保存失败静默保留（作者令 2026-11-22）：失败路径不产生任何通知。
  assert.deepEqual(notices, [], 'a refused save must stay silent (no toast)');
  // 静默接管批（2026-11-19）：失权端**静默**落草稿 —— 丢席位的那一刻恰落一次。
  assert.deepEqual(drafts, [1], 'losing the writer seat must stash the buffer exactly once');
  assert.doesNotMatch(source.slice(begin, end), /showCanvasTakeover|takeoverModal|localStorage\.removeItem/);
});

test('reader can close shared tabs consecutively in order', () => {
  const source = readFileSync(new URL('../../src/main/resources/web/js/canvas.js', import.meta.url), 'utf8');
  const begin = source.indexOf('export function closeTab(');
  const end = source.indexOf('/** Promote a preview', begin);
  assert.ok(begin >= 0 && end > begin);
  const closed = [];
  const makeEntry = id => ({ id, tabEl: { style: {}, addEventListener() {} }, paneEl: { style: {} } });
  const tabs = new Map([['a', makeEntry('a')], ['b', makeEntry('b')], ['c', makeEntry('c')]]);
  const context = { tabs, activeTabId: 'a', window: {}, isTabDirty: () => false,
    independentWins: new Map(), cardWinWatch: new Map(), setTimeout: fn => fn(),
    teardownTab: id => { closed.push(id); tabs.delete(id); },
    setActiveTab: id => { context.activeTabId = id; }, closeCanvas() {}, syncCanvasPanelButtons() {},
    allowCanvasMutation: () => false, readerLocalTabs: new Set() };
  vm.runInNewContext(source.slice(begin, end).replace('export function closeTab', 'function closeTab'), context);
  context.closeTab('a');
  context.closeTab('b');
  assert.deepEqual(closed, ['a', 'b']);
  assert.deepEqual([...tabs.keys()], ['c']);
  assert.equal(context.activeTabId, 'c');
});

test('reader guards are silent (no notice surface on the canvas write path)', () => {
  const source = readFileSync(process.env.CANVAS_TEST_SOURCE || new URL('../../src/main/resources/web/js/canvas.js', import.meta.url), 'utf8');
  const notices = [];
  // 2026-11-22 作者令：保存失败弹窗已删，写路径不再有通知面；reader 守卫只剩静默拒绝。
  const context = { window: { __showToast: message => notices.push(message) }, writerStatusEl: null,
    localUnsynced: false, applyingLiveTabsFrame: false, canvasWriter: { role: () => 'reader' },
    key: s => s };
  const guardStart = source.indexOf('function allowCanvasMutation()');
  const guardEnd = source.indexOf('// F1:', guardStart);
  assert.ok(guardStart >= 0 && guardEnd > guardStart);
  vm.runInNewContext(source.slice(guardStart, guardEnd), context);
  assert.equal(context.allowCanvasMutation(), false);
  assert.deepEqual(notices, []);
});

// ── 规则②三条断言（2026-11-18 作者令：多开只做检测，第二窗口只读 + 服务端拒写
//    + 真实保存失败文案；不新增提示，不留接管/让出措辞）────────────────────────

test('① single instance never reads as multi-open and never reports a failure', async () => {
  const events = [];
  const notices = [];
  const a = client({
    changed: (role, lost) => events.push([role, !!lost]),
    failed: () => notices.push('failed'),
    claim: async () => ({ role: 'writer', epoch: 7 }),
    put: async () => true,
  });
  assert.equal(a.role(), 'reader');
  assert.equal(await a.put({ v: 2, tabs: [] }), true);
  assert.equal(await a.put({ v: 2, tabs: [] }), true);
  assert.equal(a.role(), 'writer');
  assert.deepEqual(notices, [], 'a normal single-instance write must never announce a save failure');
  assert.deepEqual(events.filter(([, lost]) => lost), [], 'no ownership loss on a normal write');
});

test('② a second window silently takes over (preemption) and writes; no failure notice', async () => {
  let putCalls = 0;
  const notices = [];
  // 静默抢占（静默接管批 2026-11-19 作者令）：服务端对第二个窗口的申请也授予（新 epoch）。
  const a = client({
    failed: () => notices.push('failed'),
    claim: async () => ({ role: 'writer', epoch: 9 }),
    put: async () => { putCalls++; return true; },
  });
  assert.equal(await a.put({ v: 2, tabs: [] }), true);
  assert.equal(putCalls, 1, 'preemptive seat: a second window reaches the shared PUT');
  assert.equal(a.role(), 'writer');
  assert.deepEqual(notices, [], 'a silent takeover is not a save failure');
  // 只读查询腿照常回报 reader（未持席位时窗口仍能读存档）。
  const b = client({ query: async () => ({ role: 'reader', epoch: null }) });
  await b.refresh();
  assert.equal(b.role(), 'reader');
});

test('②b a never-granted claim never reaches the shared PUT and reports the real failure once', async () => {
  let putCalls = 0;
  const notices = [];
  const a = client({
    failed: () => notices.push('failed'),
    // 抢占式下 claim 恒授予；唯一「未授予」= 网络失败 / 显式 CAS（expectedEpoch）不匹配。
    claim: async () => null,
    put: async () => { putCalls++; return true; },
  });
  assert.equal(await a.put({ v: 2, tabs: [] }), false);
  assert.equal(putCalls, 0, 'a refused seat must never reach the shared PUT');
  assert.equal(a.role(), 'reader');
  assert.deepEqual(notices, ['failed']);
});

test('③ a refused write is kept silently locally (no toast, no takeover/yield wording)', () => {
  const source = readFileSync(new URL('../../src/main/resources/web/js/canvas.js', import.meta.url), 'utf8');
  const wire = /failed:\s*\(\)\s*=>\s*\{([^}]*)\}/.exec(source);
  assert.ok(wire, 'canvas.js must wire a `failed` handler for refused writes');
  assert.match(wire[1], /localUnsynced\s*=\s*true/, 'the local fallback must stay');
  assert.doesNotMatch(wire[1], /__showToast|showToast|writerNotice|保存失败/, 'the save-failure popup is retired');
  assert.doesNotMatch(wire[1], /接管|让出|取回|控制权/);
  assert.doesNotMatch(stripBrowserTakeoverGlue(source).outside, /takeover/i, 'the canvas producer must carry no console-takeover surface');
});

// ── fixclaim 批（2026-12-01）：claim 三态透传 / 晋升重评 / 有界重试 + 可见失败态 ──

function readCanvasSource() {
  return readFileSync(new URL('../../src/main/resources/web/js/canvas.js', import.meta.url), 'utf8');
}

test('client.claim passes the tri-state result through (granted / refused / error)', async () => {
  const granted = client({ claim: async () => ({ role: 'writer', epoch: 3 }) });
  assert.deepEqual(await granted.claim(), { role: 'writer', epoch: 3 });
  assert.equal(granted.role(), 'writer');
  const refused = client({ claim: async () => 'refused' });
  assert.equal(await refused.claim(), 'refused');
  assert.equal(refused.role(), 'reader');
  const errored = client({ claim: async () => 'error' });
  assert.equal(await errored.claim(), 'error');
  assert.equal(errored.role(), 'reader');
});

test('client.claim stays single-shot (retry arbitration lives in ensureCanvasWriterClaim, not the client)', async () => {
  let calls = 0;
  const a = client({ claim: async () => { calls++; return 'error'; } });
  await a.claim();
  assert.equal(calls, 1, 'one client.claim = one transport attempt; the write path contract is unchanged');
});

test('writer promotion re-evaluates readerLocalTabs and republishes the archive', () => {
  const source = readCanvasSource();
  const begin = source.indexOf('function writerChanged(');
  const end = source.indexOf('const canvasWriter = createCanvasWriterClient(', begin);
  assert.ok(begin >= 0 && end > begin);
  const calls = { persist: 0, hide: 0 };
  const readerLocalTabs = new Set(['early-a', 'early-b']);
  const context = { localUnsynced: false, captureSeatDraft: () => {}, clearTimeout,
    serverPersistTimer: null, pendingPersistPayload: null, persistDirty: false,
    readerLocalTabs, persistTabs: () => { calls.persist++; }, hideCanvasPersistAlert: () => { calls.hide++; } };
  vm.runInNewContext(source.slice(begin, end), context);
  context.writerChanged('writer');
  assert.equal(readerLocalTabs.size, 0, 'promotion must re-admit pre-claim local tabs into the persistence set');
  assert.equal(calls.persist, 1, 're-evaluation must republish the archive');
  context.writerChanged('writer'); // 幂等：空集零动作
  assert.equal(calls.persist, 1, 'an idempotent promotion must not republish');
  context.writerChanged('reader', true);
  assert.equal(calls.hide, 2, 'alert state must clear on every writer-state transition');
});

/** ensureCanvasWriterClaim 切片装置：可控 setTimeout（同步触发，退避窗零等待）+ 假 document。 */
function ensureHarness(transportClaim, roleOf = () => 'reader') {
  const source = readCanvasSource();
  const begin = source.indexOf('const CLAIM_RETRY_DELAYS_MS');
  const end = source.indexOf('// END CANVAS CLAIM RETRY', begin);
  assert.ok(begin >= 0 && end > begin);
  const el = { hidden: true, appendChild() {} };
  const document = {
    getElementById: () => el,
    createElement: () => ({ hidden: true, setAttribute() {}, addEventListener() {}, appendChild() {} }),
    body: { appendChild() {} },
  };
  const delays = [];
  const context = {
    document,
    setTimeout: (fn, ms) => { delays.push(ms); fn(); },
    canvasWriter: { role: roleOf, claim: transportClaim },
    Promise, Number,
  };
  vm.runInNewContext(`${source.slice(begin, end)}\nthis.api = { ensureCanvasWriterClaim, canvasPersistAlertEl };`, context);
  return { context, el, delays, ensure: context.api.ensureCanvasWriterClaim, alertEl: () => context.api.canvasPersistAlertEl() };
}

test('claim fetch failure retries with bounded backoff, then surfaces the visible failure state', async () => {
  let calls = 0;
  const h = ensureHarness(async () => { calls++; return 'error'; });
  const ok = await h.ensure();
  assert.equal(ok, false, 'exhausted retries must report failure');
  assert.equal(calls, 4, '1 initial + 3 retries (0.5s/1s/2s backoff)');
  assert.deepEqual(h.delays, [500, 1000, 2000]);
  assert.equal(h.el.hidden, false, 'the final failure must be visible');
  assert.ok(h.alertEl(), 'alert element must exist for the retry entry');
});

test('a mid-retry grant promotes (alert hidden, no failure state)', async () => {
  let calls = 0;
  let writer = false;
  const h = ensureHarness(
    async () => { calls++; if (calls >= 3) writer = true; return writer ? { role: 'writer', epoch: 9 } : 'error'; },
    () => (writer ? 'writer' : 'reader'),
  );
  const ok = await h.ensure();
  assert.equal(ok, true, 'a granted retry must resolve success');
  assert.equal(calls, 3);
  assert.equal(h.el.hidden, true, 'no failure state when a retry lands');
});

test('a refused claim (CAS 409) does not retry; it surfaces the failure state once', async () => {
  let calls = 0;
  const h = ensureHarness(async () => { calls++; return 'refused'; });
  const ok = await h.ensure();
  assert.equal(ok, false);
  assert.equal(calls, 1, 'CAS refusal is a normal multi-open face: one attempt, no retry loop');
  assert.equal(h.el.hidden, false);
});

test('ensure with the seat already held is a no-op that clears the alert', async () => {
  const h = ensureHarness(async () => { throw new Error('must not claim'); }, () => 'writer');
  const ok = await h.ensure();
  assert.equal(ok, true);
  assert.equal(h.el.hidden, true);
});

test('the moved trigger lives in the explicit openTab leg only', () => {
  const source = readCanvasSource();
  const begin = source.indexOf('export function openTab(');
  const end = source.indexOf('function openWorkspaceItem', begin);
  const body = source.slice(begin, end);
  assert.match(body, /readerLocalTabs\.add\(id\);\s*\n[^]*?ensureCanvasWriterClaim\(\);/,
    'the claim trigger must fire in the same explicit-leg branch that marks readerLocalTabs');
  const restoreOrRemote = source.slice(begin, end);
  assert.match(restoreOrRemote, /!noRevive && !applyingLiveTabsFrame/,
    'restore legs (noRevive) and remote frames must not trigger claims');
});
