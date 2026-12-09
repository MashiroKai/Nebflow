#!/usr/bin/env node
// sw-index-update.test.mjs — 验证 INDEX_UPDATED 客户端处理：
//   1. 输入框有未发送文字、有流式回复在跑、画布有未保存内容、有审批卡未答、有后台上传在进行时，
//      一律不许自动刷新，只提示；
//   2. 全部空闲时允许自动刷新换新；
//   3. 负控：未注册任何阻塞条件时不应阻止刷新；有阻塞条件时绝不触发 reload。

import { test } from 'node:test';
import assert from 'node:assert/strict';

function setupEnv({
  inputValue = '',
  pendingApproval = false,
  domUploading = false,
} = {}) {
  globalThis.HTMLElement = class {};
  globalThis.customElements = { get: () => null, define: () => {} };
  globalThis.localStorage = {
    getItem: () => null,
    setItem: () => {},
    removeItem: () => {},
  };
  globalThis.window = {
    __BRAND__: { lowerName: 'stand', name: 'Stand' },
    matchMedia: () => ({ matches: false, addEventListener: () => {} }),
    addEventListener: () => {},
    dispatchEvent: () => {},
  };
  globalThis.location = { protocol: 'https:', reload: () => {} };
  Object.defineProperty(globalThis, 'navigator', {
    configurable: true,
    value: {
      serviceWorker: {
        addEventListener: () => {},
        register: async () => ({}),
        ready: Promise.resolve({}),
      },
    },
  });
  globalThis.document = {
    readyState: 'complete',
    head: { appendChild: () => {} },
    body: { appendChild: () => {} },
    documentElement: { classList: { add: () => {}, remove: () => {}, contains: () => false } },
    createElement: () => ({ id: '', textContent: '', style: {}, className: '', classList: { add: () => {}, remove: () => {} }, setAttribute: () => {}, appendChild: () => {}, addEventListener: () => {} }),
    addEventListener: () => {},
    querySelectorAll: () => [],
    getElementsByTagName: () => [],
    getElementById: (id) => (id === 'msg-input' ? { value: inputValue } : null),
    querySelector: (sel) => {
      if (pendingApproval && sel.includes('.option-box:not(.resolved)')) return { id: 'pending-box' };
      if (domUploading && sel.includes('uploading')) return { id: 'upload-chip' };
      return null;
    },
  };
}

/** 「画布有未保存编辑」条件走 canvas 面谓词的测试缝（swReg._swRegTestHooks），
 *  替身只表达该条件真假；判据本身（blockers 含 unsaved-canvas）与改前同尺。 */
async function setCanvasDirty(dirty) {
  const { _swRegTestHooks } = await import('../../src/main/resources/web/js/swReg.js');
  _swRegTestHooks.hasUnsavedEdits = dirty ? () => true : null;
}

test('INDEX_UPDATED: blocks auto-reload and only notifies for each of the 5 busy conditions', async () => {
  setupEnv();
  const stateMod = await import('../../src/main/resources/web/js/state.js');
  const state = stateMod.default;
  const { handleSwMessage, getIndexUpdateBlockers, resetIndexUpdateStateForTest } = await import('../../src/main/resources/web/js/swReg.js');

  const cases = [
    {
      name: 'unsent-input',
      setup: () => setupEnv({ inputValue: '未发送草稿' }),
      teardown: () => setupEnv(),
    },
    {
      name: 'streaming-reply',
      setup: () => { setupEnv(); state.busySessionIds.add('s-1'); },
      teardown: () => { state.busySessionIds.clear(); },
    },
    {
      name: 'unsaved-canvas',
      setup: async () => { setupEnv(); await setCanvasDirty(true); },
      teardown: async () => { await setCanvasDirty(false); setupEnv(); },
    },
    {
      name: 'pending-approval',
      setup: () => setupEnv({ pendingApproval: true }),
      teardown: () => setupEnv(),
    },
    {
      name: 'uploading',
      setup: () => setupEnv({ domUploading: true }),
      teardown: () => setupEnv(),
    },
  ];

  for (let i = 0; i < cases.length; i++) {
    const c = cases[i];
    resetIndexUpdateStateForTest();
    await c.setup();
    const blockers = getIndexUpdateBlockers();
    assert.ok(blockers.includes(c.name), `${c.name} must be detected as a blocker, got: ${blockers}`);

    let reloadCount = 0;
    let notifyCount = 0;
    const result = handleSwMessage(
      { type: 'INDEX_UPDATED', hash: `hash-${i}` },
      {
        reload: () => { reloadCount++; },
        notify: () => { notifyCount++; },
      }
    );
    assert.equal(result, 'notified', `${c.name} must only notify`);
    assert.equal(reloadCount, 0, `${c.name} must NEVER auto-reload`);
    assert.equal(notifyCount, 1, `${c.name} must notify once`);
    await c.teardown();
  }
});

test('INDEX_UPDATED: auto-reloads when all 5 conditions are idle', async () => {
  setupEnv();
  const stateMod = await import('../../src/main/resources/web/js/state.js');
  stateMod.default.busySessionIds.clear();
  stateMod.default.activeDelegates = 0;
  const { handleSwMessage, getIndexUpdateBlockers, resetIndexUpdateStateForTest } = await import('../../src/main/resources/web/js/swReg.js');

  resetIndexUpdateStateForTest();
  assert.deepEqual(getIndexUpdateBlockers(), [], 'idle state must have 0 blockers');

  let reloadCount = 0;
  let notifyCount = 0;
  const result = handleSwMessage(
    { type: 'INDEX_UPDATED', hash: 'hash-idle' },
    {
      reload: () => { reloadCount++; },
      notify: () => { notifyCount++; },
    }
  );
  assert.equal(result, 'reloaded');
  assert.equal(reloadCount, 1);
  assert.equal(notifyCount, 0);
});

test('INDEX_UPDATED negative control: duplicate hash is ignored and non-INDEX_UPDATED is ignored', async () => {
  setupEnv();
  const { handleSwMessage, resetIndexUpdateStateForTest } = await import('../../src/main/resources/web/js/swReg.js');
  resetIndexUpdateStateForTest();

  let reloadCount = 0;
  assert.equal(handleSwMessage({ type: 'OTHER' }, { reload: () => { reloadCount++; } }), 'ignored');
  assert.equal(handleSwMessage({ type: 'INDEX_UPDATED', hash: 'h1' }, { reload: () => { reloadCount++; } }), 'reloaded');
  assert.equal(handleSwMessage({ type: 'INDEX_UPDATED', hash: 'h1' }, { reload: () => { reloadCount++; } }), 'ignored');
  assert.equal(reloadCount, 1);
});

test('INDEX_UPDATED: blocks auto-reload while html.nf-boot-gate is active (boot-in-progress)', async () => {
  setupEnv();
  globalThis.document.documentElement = {
    classList: { contains: (c) => c === 'nf-boot-gate' },
  };
  const { handleSwMessage, getIndexUpdateBlockers, resetIndexUpdateStateForTest } = await import('../../src/main/resources/web/js/swReg.js');
  resetIndexUpdateStateForTest();

  assert.ok(getIndexUpdateBlockers().includes('boot-in-progress'), 'nf-boot-gate must block mid-boot reload');
  let reloadCount = 0;
  let notifyCount = 0;
  const result = handleSwMessage(
    { type: 'INDEX_UPDATED', hash: 'hash-boot' },
    { reload: () => { reloadCount++; }, notify: () => { notifyCount++; } }
  );
  assert.equal(result, 'notified');
  assert.equal(reloadCount, 0);
  assert.equal(notifyCount, 1);
});
