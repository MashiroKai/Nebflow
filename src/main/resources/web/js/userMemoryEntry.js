// userMemoryEntry.js — Shared User.md & Memory.md editor mounted in both
// mobile Workbench Profile (mobile/meFace.js) and desktop Settings (sidebar.js).

import { sendWs, onMessage } from './ws.js';
import { createMdDocToggle } from './components/mdDocToggle.js';

/**
 * Mounts the shared User.md & Memory.md editor into `host`.
 * Uses `.set-btn` / `.set-field` classes to stay compliant with settings-ios-rows & button-uniform gates.
 * @param {HTMLElement} host
 * @param {Object} [opts]
 * @param {boolean} [opts.unclipped=false]
 * @param {boolean} [opts.hideToolbar=false]
 * @param {boolean} [opts.hideInlineSave=false]
 * @param {(mode: 'preview' | 'source') => void} [opts.onModeChange]
 * @param {(saving: boolean) => void} [opts.onSaveStateChange]
 * @param {(api: { getMode: () => 'preview' | 'source', setMode: (m: 'preview' | 'source') => void, toggleMode: () => void, save: () => void }) => void} [opts.onReady]
 * @returns {() => void} cleanup
 */
export function mountSharedPersonalMemory(host, opts = {}) {
  if (!host) return () => {};
  const unclipped = opts.unclipped === true;
  const hideToolbar = opts.hideToolbar === true;
  const hideInlineSave = opts.hideInlineSave === true;
  let activeScope = 'user';
  const cache = { user: null, memory: null };

  const placeholderFor = (scope) => (scope === 'user'
    ? '输入你的称呼、交流偏好与背景信息…'
    : '- 当需要某类信息时 → 对应记忆来源');

  const emptyTextFor = (scope) => {
    const cue = hideToolbar ? '点击左下角「源码」即可编写' : '点击右上角「源码」即可编写';
    return scope === 'user'
      ? `暂无 User.md 内容，${cue}`
      : `暂无 Memory.md 内容，${cue}`;
  };

  const wrap = document.createElement('div');
  wrap.className = unclipped
    ? 'shared-personal-memory shared-personal-memory--unclipped'
    : 'shared-personal-memory';

  const tabBar = document.createElement('div');
  tabBar.className = 'spm-tabs';
  tabBar.setAttribute('role', 'tablist');

  const btnUser = document.createElement('button');
  btnUser.type = 'button';
  btnUser.className = 'cfg-btn set-btn spm-tab active';
  btnUser.dataset.scope = 'user';
  btnUser.setAttribute('role', 'tab');
  btnUser.setAttribute('aria-selected', 'true');
  btnUser.textContent = 'User.md · 个人资料';

  const btnMem = document.createElement('button');
  btnMem.type = 'button';
  btnMem.className = 'cfg-btn set-btn spm-tab';
  btnMem.dataset.scope = 'memory';
  btnMem.setAttribute('role', 'tab');
  btnMem.setAttribute('aria-selected', 'false');
  btnMem.textContent = 'Memory.md · 记忆索引';

  tabBar.append(btnUser, btnMem);

  const hint = document.createElement('div');
  hint.className = 'set-row-hint spm-hint';

  const mdDoc = createMdDocToggle({
    value: '',
    placeholder: '加载中…',
    emptyText: '加载中…',
    disabled: true,
    rows: 7,
    hideToolbar,
    unclipped,
    textareaClass: 'cfg-input set-field spm-textarea',
    ariaLabel: 'User.md 与 Memory.md 编辑器',
    onModeChange: opts.onModeChange,
  });

  const footer = document.createElement('div');
  footer.className = hideInlineSave ? 'set-actions spm-footer spm-footer--compact' : 'set-actions spm-footer';

  const statusEl = document.createElement('span');
  statusEl.className = 'set-row-hint spm-status';
  statusEl.setAttribute('role', 'status');

  const saveBtn = document.createElement('button');
  saveBtn.type = 'button';
  saveBtn.className = 'cfg-btn set-btn spm-save-btn';
  saveBtn.textContent = '保存';
  if (hideInlineSave) saveBtn.hidden = true;

  footer.append(statusEl, saveBtn);
  wrap.append(tabBar, hint, mdDoc.root, footer);
  host.replaceChildren(wrap);

  const updateHint = () => {
    hint.textContent = activeScope === 'user'
      ? '所有 Bot 共享的个人称呼、偏好与背景信息（~/.stand/User.md）'
      : '所有 Bot 共享的记忆索引地图（~/.stand/Memory.md），每行一条「- 触发场景 → 记忆来源」';
  };

  const loadScope = (scope) => {
    activeScope = scope;
    btnUser.classList.toggle('active', scope === 'user');
    btnUser.setAttribute('aria-selected', scope === 'user' ? 'true' : 'false');
    btnMem.classList.toggle('active', scope === 'memory');
    btnMem.setAttribute('aria-selected', scope === 'memory' ? 'true' : 'false');
    updateHint();
    statusEl.textContent = '';
    if (cache[scope] !== null) {
      mdDoc.setValue(cache[scope], {
        placeholder: placeholderFor(scope),
        emptyText: emptyTextFor(scope),
        disabled: false,
      });
    } else {
      mdDoc.setValue('', {
        placeholder: '加载中…',
        emptyText: '加载中…',
        disabled: true,
      });
      sendWs({ type: 'getMemory', scope });
    }
  };

  btnUser.addEventListener('click', () => {
    if (activeScope === 'user') return;
    if (cache[activeScope] !== null) cache[activeScope] = mdDoc.getValue();
    loadScope('user');
  });
  btnMem.addEventListener('click', () => {
    if (activeScope === 'memory') return;
    if (cache[activeScope] !== null) cache[activeScope] = mdDoc.getValue();
    loadScope('memory');
  });

  const triggerSave = () => {
    const content = mdDoc.getValue();
    cache[activeScope] = content;
    saveBtn.disabled = true;
    if (typeof opts.onSaveStateChange === 'function') opts.onSaveStateChange(true);
    statusEl.textContent = '保存中…';
    sendWs({ type: 'saveMemory', scope: activeScope, content });
  };

  saveBtn.addEventListener('click', triggerSave);

  const offData = onMessage('memoryData', (msg) => {
    if (!wrap.isConnected) return;
    if (msg.scope !== 'user' && msg.scope !== 'memory') return;
    cache[msg.scope] = msg.content || '';
    if (msg.scope === activeScope) {
      mdDoc.setValue(cache[msg.scope], {
        placeholder: placeholderFor(msg.scope),
        emptyText: emptyTextFor(msg.scope),
        disabled: false,
      });
    }
  });

  const offSaved = onMessage('memorySaved', (msg) => {
    if (!wrap.isConnected) return;
    if (msg.scope === activeScope) {
      saveBtn.disabled = false;
      if (typeof opts.onSaveStateChange === 'function') opts.onSaveStateChange(false);
      statusEl.textContent = '已保存';
      mdDoc.setMode('preview');
      setTimeout(() => {
        if (statusEl.textContent === '已保存') statusEl.textContent = '';
      }, 2000);
    }
  });

  const offErr = onMessage('error', (msg) => {
    if (!wrap.isConnected) return;
    if (saveBtn.disabled && typeof msg.message === 'string' && msg.message.includes('saveMemory')) {
      saveBtn.disabled = false;
      if (typeof opts.onSaveStateChange === 'function') opts.onSaveStateChange(false);
      statusEl.textContent = msg.message;
    }
  });

  loadScope('user');

  if (typeof opts.onReady === 'function') {
    opts.onReady({
      getMode: () => mdDoc.getMode(),
      setMode: (m) => mdDoc.setMode(m),
      toggleMode: () => mdDoc.setMode(mdDoc.getMode() === 'preview' ? 'source' : 'preview'),
      save: triggerSave,
    });
  }

  return () => {
    if (typeof offData === 'function') offData();
    if (typeof offSaved === 'function') offSaved();
    if (typeof offErr === 'function') offErr();
  };
}
