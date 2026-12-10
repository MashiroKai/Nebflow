// accountSyncSection.js — 设置页「API Key 与配置账号同步（端到端加密）」区块（M1）
import { h } from '../dom.js';
import { authHeaders } from '../flowHelpers.js';

/** @type {{
 *   enabled: boolean,
 *   cloudInitialized: boolean,
 *   unlocked: boolean,
 *   deviceId: string,
 *   deviceName: string,
 *   lastSyncAt: number|null,
 *   lastError: string|null,
 *   kekVersion: number,
 *   syncedLlmCount: number,
 *   syncedSecretCount: number,
 * }|null} */
let syncStatus = null;
let syncBusy = false;
let syncError = '';
let resetConfirmOpen = false;

async function callE2eeApi(path, method = 'GET', body = null) {
  const opts = {
    method,
    headers: {
      ...authHeaders(),
      ...(body ? { 'Content-Type': 'application/json' } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  };
  const resp = await fetch(path, opts);
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok) {
    throw new Error(data.message || data.error || `HTTP ${resp.status}`);
  }
  return data;
}

export async function refreshE2eeSyncStatus() {
  try {
    syncStatus = await callE2eeApi('/api/account/e2ee/status', 'GET');
    syncError = '';
  } catch {
    // 网关未登录或暂不可达时保持现有状态，不阻断面板渲染
  }
}

function formatSyncTime(ms) {
  if (!ms) return '尚未同步';
  const d = new Date(ms);
  const mm = String(d.getMonth() + 1).padStart(2, '0');
  const dd = String(d.getDate()).padStart(2, '0');
  const hh = String(d.getHours()).padStart(2, '0');
  const mi = String(d.getMinutes()).padStart(2, '0');
  return `${mm}-${dd} ${hh}:${mi}`;
}

/**
 * 构建「API Key 与配置账号同步」DOM 区块（极简黑白灰，实底不透明）。
 * @param {() => void} onRepaint
 * @returns {HTMLElement}
 */
export function accountSyncSectionDOM(onRepaint) {
  const st = syncStatus || {
    enabled: false,
    cloudInitialized: false,
    unlocked: false,
    deviceId: '',
    deviceName: '',
    lastSyncAt: null,
    lastError: null,
    kekVersion: 1,
    syncedLlmCount: 0,
    syncedSecretCount: 0,
  };

  let badgeText = '未开启';
  let badgeTone = 'off';
  if (st.enabled && st.unlocked) {
    badgeText = '已解锁 · 已同步';
    badgeTone = 'ok';
  } else if (st.enabled && !st.unlocked) {
    badgeText = '已锁定';
    badgeTone = 'warn';
  }

  const header = h('div', { class: 'nf-e2ee-head' }, [
    h('div', { class: 'nf-e2ee-title-wrap' }, [
      h('span', { class: 'nf-e2ee-title' }, 'API Key 与配置账号同步'),
      h('span', { class: 'nf-e2ee-badge', 'data-tone': badgeTone, id: 'e2ee-sync-badge' }, badgeText),
    ]),
  ]);

  const notice = h(
    'p',
    { class: 'nf-e2ee-notice' },
    '使用独立同步主密码端到端加密（PBKDF2 + AES-256-GCM），服务器不可见；忘记主密码无法找回，只能清空云端密文并重设。'
  );

  const errMsg = syncError || st.lastError || '';
  const errEl = errMsg ? h('div', { class: 'nf-e2ee-error', role: 'alert', id: 'e2ee-sync-error' }, errMsg) : null;

  /** @type {HTMLElement[]} */
  const bodyChildren = [];

  if (!st.enabled) {
    if (st.cloudInitialized) {
      bodyChildren.push(
        h('div', { class: 'nf-e2ee-sub' }, '检测到云端已有加密同步数据，请输入原同步主密码开启并解锁：'),
        h('div', { class: 'nf-e2ee-row' }, [
          h('input', {
            type: 'password',
            class: 'cfg-input nf-e2ee-input',
            id: 'e2ee-master-pw',
            placeholder: '输入同步主密码',
            autocomplete: 'off',
          }),
          h('button', { type: 'button', class: 'cfg-btn cfg-btn-primary', id: 'e2ee-btn-enable', disabled: syncBusy }, syncBusy ? '处理中…' : '开启并解锁'),
        ]),
        h('div', { class: 'nf-e2ee-actions' }, [
          h('button', { type: 'button', class: 'cfg-btn cfg-btn-sm nf-e2ee-btn-danger-outline', id: 'e2ee-btn-toggle-reset' }, '忘记主密码？清空重设'),
        ])
      );
    } else {
      bodyChildren.push(
        h('div', { class: 'nf-e2ee-row' }, [
          h('input', {
            type: 'password',
            class: 'cfg-input nf-e2ee-input',
            id: 'e2ee-master-pw',
            placeholder: '设置独立同步主密码（至少 8 位）',
            autocomplete: 'new-password',
          }),
          h('input', {
            type: 'password',
            class: 'cfg-input nf-e2ee-input',
            id: 'e2ee-master-pw2',
            placeholder: '确认同步主密码',
            autocomplete: 'new-password',
          }),
          h('button', { type: 'button', class: 'cfg-btn cfg-btn-primary', id: 'e2ee-btn-enable', disabled: syncBusy }, syncBusy ? '初始化中…' : '开启端到端同步'),
        ])
      );
    }
  } else if (!st.unlocked) {
    bodyChildren.push(
      h('div', { class: 'nf-e2ee-row' }, [
        h('input', {
          type: 'password',
          class: 'cfg-input nf-e2ee-input',
          id: 'e2ee-unlock-pw',
          placeholder: '输入同步主密码解锁',
          autocomplete: 'current-password',
        }),
        h('button', { type: 'button', class: 'cfg-btn cfg-btn-primary', id: 'e2ee-btn-unlock', disabled: syncBusy }, syncBusy ? '解锁中…' : '解锁并同步'),
      ]),
      h('div', { class: 'nf-e2ee-actions' }, [
        h('button', { type: 'button', class: 'cfg-btn cfg-btn-sm', id: 'e2ee-btn-disable', disabled: syncBusy }, '关闭同步'),
        h('button', { type: 'button', class: 'cfg-btn cfg-btn-sm nf-e2ee-btn-danger-outline', id: 'e2ee-btn-toggle-reset', disabled: syncBusy }, '忘记主密码？清空重设'),
      ])
    );
  } else {
    const devLabel = st.deviceName || st.deviceId || '当前设备';
    bodyChildren.push(
      h('div', { class: 'nf-e2ee-meta' }, [
        h('span', {}, `设备: ${devLabel}`),
        h('span', {}, `LLM: ${st.syncedLlmCount}`),
        h('span', {}, `密钥: ${st.syncedSecretCount}`),
        h('span', {}, `上次同步: ${formatSyncTime(st.lastSyncAt)}`),
      ]),
      h('div', { class: 'nf-e2ee-actions' }, [
        h('button', { type: 'button', class: 'cfg-btn cfg-btn-primary cfg-btn-sm', id: 'e2ee-btn-sync', disabled: syncBusy }, syncBusy ? '同步中…' : '立即同步'),
        h('button', { type: 'button', class: 'cfg-btn cfg-btn-sm', id: 'e2ee-btn-lock', disabled: syncBusy }, '锁定'),
        h('button', { type: 'button', class: 'cfg-btn cfg-btn-sm', id: 'e2ee-btn-disable', disabled: syncBusy }, '关闭同步'),
        h('button', { type: 'button', class: 'cfg-btn cfg-btn-sm nf-e2ee-btn-danger-outline', id: 'e2ee-btn-toggle-reset', disabled: syncBusy }, '清空重设'),
      ])
    );
  }

  if (resetConfirmOpen) {
    bodyChildren.push(
      h('div', { class: 'nf-e2ee-reset-box', id: 'e2ee-reset-confirm-box' }, [
        h('div', { class: 'nf-e2ee-reset-warn' }, '确认清空云端全部加密配置与密钥密文？此操作不可撤销；可同时输入新主密码重新初始化（留空则仅清空）。'),
        h('div', { class: 'nf-e2ee-row' }, [
          h('input', {
            type: 'password',
            class: 'cfg-input nf-e2ee-input',
            id: 'e2ee-reset-new-pw',
            placeholder: '新同步主密码（可选，至少 8 位）',
            autocomplete: 'new-password',
          }),
          h('button', { type: 'button', class: 'cfg-btn cfg-btn-danger cfg-btn-sm', id: 'e2ee-btn-reset-confirm', disabled: syncBusy }, '确认清空并重设'),
          h('button', { type: 'button', class: 'cfg-btn cfg-btn-sm', id: 'e2ee-btn-reset-cancel', disabled: syncBusy }, '取消'),
        ]),
      ])
    );
  }

  const box = h('section', { class: 'nf-e2ee-sync-box', id: 'account-e2ee-sync-box', 'aria-label': 'API Key 与配置账号同步' }, [
    header,
    notice,
    ...bodyChildren,
    errEl,
  ]);

  // 绑定事件
  queueMicrotask(() => {
    const root = document.getElementById('account-e2ee-sync-box');
    if (!root) return;

    const runAction = async (fn) => {
      if (syncBusy) return;
      syncBusy = true;
      syncError = '';
      onRepaint();
      try {
        const res = await fn();
        if (res && typeof res.enabled === 'boolean') syncStatus = res;
        resetConfirmOpen = false;
      } catch (e) {
        syncError = e?.message || '操作失败';
      } finally {
        syncBusy = false;
        onRepaint();
      }
    };

    root.querySelector('#e2ee-btn-enable')?.addEventListener('click', () => {
      const pw1 = /** @type {HTMLInputElement|null} */ (root.querySelector('#e2ee-master-pw'))?.value || '';
      const pw2El = /** @type {HTMLInputElement|null} */ (root.querySelector('#e2ee-master-pw2'));
      if (pw2El && pw1 !== pw2El.value) {
        syncError = '两次输入的主密码不一致';
        onRepaint();
        return;
      }
      if (pw1.length < 8) {
        syncError = '同步主密码至少需要 8 位字符';
        onRepaint();
        return;
      }
      void runAction(() => callE2eeApi('/api/account/e2ee/enable', 'POST', { masterPassword: pw1 }));
    });

    root.querySelector('#e2ee-btn-unlock')?.addEventListener('click', () => {
      const pw = /** @type {HTMLInputElement|null} */ (root.querySelector('#e2ee-unlock-pw'))?.value || '';
      if (!pw) {
        syncError = '请输入同步主密码';
        onRepaint();
        return;
      }
      void runAction(() => callE2eeApi('/api/account/e2ee/unlock', 'POST', { masterPassword: pw }));
    });

    root.querySelector('#e2ee-btn-sync')?.addEventListener('click', () => {
      void runAction(() => callE2eeApi('/api/account/e2ee/sync', 'POST'));
    });

    root.querySelector('#e2ee-btn-lock')?.addEventListener('click', () => {
      void runAction(() => callE2eeApi('/api/account/e2ee/lock', 'POST'));
    });

    root.querySelector('#e2ee-btn-disable')?.addEventListener('click', () => {
      void runAction(() => callE2eeApi('/api/account/e2ee/disable', 'POST'));
    });

    root.querySelector('#e2ee-btn-toggle-reset')?.addEventListener('click', () => {
      resetConfirmOpen = !resetConfirmOpen;
      onRepaint();
    });

    root.querySelector('#e2ee-btn-reset-cancel')?.addEventListener('click', () => {
      resetConfirmOpen = false;
      onRepaint();
    });

    root.querySelector('#e2ee-btn-reset-confirm')?.addEventListener('click', () => {
      const newPw = /** @type {HTMLInputElement|null} */ (root.querySelector('#e2ee-reset-new-pw'))?.value || '';
      if (newPw && newPw.length < 8) {
        syncError = '新同步主密码至少需要 8 位字符';
        onRepaint();
        return;
      }
      void runAction(() =>
        callE2eeApi('/api/account/e2ee/reset', 'POST', {
          confirm: 'RESET',
          ...(newPw ? { newMasterPassword: newPw } : {}),
        })
      );
    });
  });

  return box;
}
