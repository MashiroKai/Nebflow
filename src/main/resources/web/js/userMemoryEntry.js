// userMemoryEntry.js — Shared User.md & Memory.md editor mounted in both
// mobile Workbench Profile (mobile/meFace.js) and desktop Settings (sidebar.js).

import { sendWs, onMessage } from './ws.js';

/**
 * Mounts the shared User.md & Memory.md editor into `host`.
 * Uses `.set-btn` / `.set-field` classes to stay compliant with settings-ios-rows & button-uniform gates.
 * @param {HTMLElement} host
 * @returns {() => void} cleanup
 */
export function mountSharedPersonalMemory(host) {
  if (!host) return () => {};
  let activeScope = 'user';
  const cache = { user: null, memory: null };

  const wrap = document.createElement('div');
  wrap.className = 'shared-personal-memory';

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

  const textarea = document.createElement('textarea');
  textarea.className = 'cfg-input set-field spm-textarea';
  textarea.rows = 7;
  textarea.placeholder = '加载中…';

  const footer = document.createElement('div');
  footer.className = 'set-actions spm-footer';

  const statusEl = document.createElement('span');
  statusEl.className = 'set-row-hint spm-status';
  statusEl.setAttribute('role', 'status');

  const saveBtn = document.createElement('button');
  saveBtn.type = 'button';
  saveBtn.className = 'cfg-btn set-btn spm-save-btn';
  saveBtn.textContent = '保存';

  footer.append(statusEl, saveBtn);
  wrap.append(tabBar, hint, textarea, footer);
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
      textarea.value = cache[scope];
    } else {
      textarea.value = '';
      textarea.placeholder = '加载中…';
      sendWs({ type: 'getMemory', scope });
    }
  };

  btnUser.addEventListener('click', () => {
    cache[activeScope] = textarea.value;
    loadScope('user');
  });
  btnMem.addEventListener('click', () => {
    cache[activeScope] = textarea.value;
    loadScope('memory');
  });

  saveBtn.addEventListener('click', () => {
    const content = textarea.value;
    cache[activeScope] = content;
    saveBtn.disabled = true;
    statusEl.textContent = '保存中…';
    sendWs({ type: 'saveMemory', scope: activeScope, content });
  });

  const offData = onMessage('memoryData', (msg) => {
    if (!wrap.isConnected) return;
    if (msg.scope !== 'user' && msg.scope !== 'memory') return;
    cache[msg.scope] = msg.content || '';
    if (msg.scope === activeScope) {
      textarea.value = msg.content || '';
      textarea.placeholder = msg.scope === 'user'
        ? '输入你的称呼、交流偏好与背景信息…'
        : '- 当需要某类信息时 → 对应记忆来源';
    }
  });

  const offSaved = onMessage('memorySaved', (msg) => {
    if (!wrap.isConnected) return;
    if (msg.scope === activeScope) {
      saveBtn.disabled = false;
      statusEl.textContent = '已保存';
      setTimeout(() => {
        if (statusEl.textContent === '已保存') statusEl.textContent = '';
      }, 2000);
    }
  });

  const offErr = onMessage('error', (msg) => {
    if (!wrap.isConnected) return;
    if (saveBtn.disabled && typeof msg.message === 'string' && msg.message.includes('saveMemory')) {
      saveBtn.disabled = false;
      statusEl.textContent = msg.message;
    }
  });

  loadScope('user');

  return () => {
    if (typeof offData === 'function') offData();
    if (typeof offSaved === 'function') offSaved();
    if (typeof offErr === 'function') offErr();
  };
}
