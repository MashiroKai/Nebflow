// updateCheck.js — Settings About-card auto-check, channel switcher (stable/beta), and update trigger.

import state from './state.js';
import { sendWs, onMessage } from './ws.js';
import { t } from './i18n.js';
import { escapeHtml } from './utils.js';
import { setRow } from './settingsRows.js';

const updateUiState = {
  channel: null, // 'stable' | 'beta' | null (derived from installed version/channel until user picks)
  channelUserSelected: false,
  checkedOnce: false,
  status: 'idle', // 'idle' | 'checking' | 'upToDate' | 'available' | 'error'
  latestVersion: '',
  error: '',
  updating: false,
  progressText: '',
  outcome: 'idle', // 'idle' | 'started' | 'failed'
  outcomeError: '',
};

let listenersBound = false;
let rerenderCallback = null;

/** Strip any leading `v` prefix (Stand versions never display `v`). */
export function cleanVersion(v) {
  return String(v || '').trim().replace(/^v/i, '');
}

/** Determine installed channel (`beta` if serverChannel==='beta' or version contains `-beta`, else `stable`). */
export function getInstalledChannel() {
  if (state.serverChannel === 'beta' || state.serverChannel === 'stable') {
    return state.serverChannel;
  }
  return cleanVersion(state.serverVersion).includes('-beta') ? 'beta' : 'stable';
}

/** Active target channel in the dropdown. */
export function getActiveChannel() {
  if (updateUiState.channel === 'beta' || updateUiState.channel === 'stable') {
    return updateUiState.channel;
  }
  return getInstalledChannel();
}

function notifyChange() {
  if (typeof rerenderCallback === 'function') {
    rerenderCallback();
  }
}

export function ensureUpdateListeners(onChange) {
  if (typeof onChange === 'function') {
    rerenderCallback = onChange;
  }
  if (listenersBound) return;
  listenersBound = true;

  onMessage('updateCheckResult', (msg) => {
    const msgChannel = msg.channel === 'beta' || msg.channel === 'stable'
      ? msg.channel
      : (typeof msg.beta === 'boolean' ? (msg.beta ? 'beta' : 'stable') : null);
    const active = getActiveChannel();
    if (msgChannel && msgChannel !== active) return;

    if (msg.error) {
      updateUiState.status = 'error';
      updateUiState.latestVersion = '';
      updateUiState.error = String(msg.error);
    } else {
      const latest = cleanVersion(msg.latestVersion || msg.releaseName || '');
      const current = cleanVersion(msg.currentVersion || state.serverVersion || '');
      const hasUpd = typeof msg.hasUpdate === 'boolean'
        ? msg.hasUpdate
        : (latest !== '' && latest !== current);
      updateUiState.latestVersion = latest;
      updateUiState.error = '';
      updateUiState.status = hasUpd ? 'available' : 'upToDate';
    }
    notifyChange();
  });

  onMessage('updateStarted', () => {
    updateUiState.updating = true;
    updateUiState.outcome = 'started';
    updateUiState.outcomeError = '';
    updateUiState.progressText = t('settings.updating');
    notifyChange();
  });

  onMessage('updateProgress', (msg) => {
    const phase = String(msg.phase || '');
    if (phase === 'aborted' || phase === 'failed') {
      updateUiState.updating = false;
      updateUiState.outcome = 'failed';
      updateUiState.outcomeError = String(msg.detail || msg.reason || t('settings.updateFailed'));
      updateUiState.progressText = '';
    } else if (phase) {
      updateUiState.updating = true;
      updateUiState.progressText = String(msg.detail || phase);
    }
    notifyChange();
  });

  onMessage('updateCompleted', (msg) => {
    updateUiState.updating = false;
    if (msg.success) {
      updateUiState.outcome = 'started';
      updateUiState.outcomeError = '';
      updateUiState.progressText = '';
    } else {
      updateUiState.outcome = 'failed';
      updateUiState.outcomeError = String(msg.error || t('settings.updateFailed'));
      updateUiState.progressText = '';
    }
    notifyChange();
  });

  onMessage('updateError', (msg) => {
    updateUiState.updating = false;
    updateUiState.outcome = 'failed';
    updateUiState.outcomeError = String(msg.error || msg.message || t('settings.updateFailed'));
    updateUiState.progressText = '';
    notifyChange();
  });
}

export function triggerUpdateCheck(channel = getActiveChannel()) {
  const target = channel === 'beta' ? 'beta' : 'stable';
  updateUiState.channel = target;
  updateUiState.checkedOnce = true;
  updateUiState.status = 'checking';
  updateUiState.latestVersion = '';
  updateUiState.error = '';
  if (!updateUiState.updating) {
    updateUiState.outcome = 'idle';
    updateUiState.outcomeError = '';
  }
  notifyChange();
  sendWs({
    type: 'checkUpdate',
    channel: target,
    beta: target === 'beta',
  });
}

export function autoCheckOnSettingsOpen() {
  if (!updateUiState.channelUserSelected) {
    updateUiState.channel = getInstalledChannel();
  }
  if (!updateUiState.updating) {
    triggerUpdateCheck(getActiveChannel());
  }
}

export function onServerVersionReady() {
  if (!updateUiState.channelUserSelected) {
    const installed = getInstalledChannel();
    const prev = updateUiState.channel;
    updateUiState.channel = installed;
    const settingsActive = document.getElementById('settings-overlay')?.classList.contains('on')
      || document.body.classList.contains('mobile-layer');
    if (settingsActive && prev !== installed && !updateUiState.updating) {
      triggerUpdateCheck(installed);
      return;
    }
  }
  notifyChange();
}

export function setSelectedChannel(channel) {
  const target = channel === 'beta' ? 'beta' : 'stable';
  updateUiState.channelUserSelected = true;
  updateUiState.channel = target;
  triggerUpdateCheck(target);
}

export function triggerDoUpdate() {
  if (updateUiState.updating || updateUiState.status !== 'available') return;
  const target = getActiveChannel();
  updateUiState.updating = true;
  updateUiState.outcome = 'idle';
  updateUiState.outcomeError = '';
  updateUiState.progressText = t('settings.updating');
  notifyChange();
  const idempotencyKey = `settings:${target}:${Date.now()}`;
  sendWs({
    type: 'doUpdate',
    channel: target,
    beta: target === 'beta',
    confirm: true,
    idempotencyKey,
  });
}

function statusDisplay() {
  if (updateUiState.updating) {
    return {
      cls: 'is-checking',
      text: updateUiState.progressText || t('settings.updating'),
    };
  }
  if (updateUiState.outcome === 'started') {
    return { cls: 'is-ok', text: t('settings.updateStarted') };
  }
  if (updateUiState.outcome === 'failed') {
    return {
      cls: 'is-error',
      text: `${t('settings.updateFailed')}${updateUiState.outcomeError ? `: ${updateUiState.outcomeError}` : ''}`,
    };
  }
  const active = getActiveChannel();
  const installed = getInstalledChannel();
  const latest = cleanVersion(updateUiState.latestVersion);
  const current = cleanVersion(state.serverVersion);
  switch (updateUiState.status) {
    case 'checking':
      return { cls: 'is-checking', text: t('settings.checkingUpdate') };
    case 'upToDate':
      return {
        cls: 'is-ok',
        text: latest
          ? `${t('settings.upToDate')} (${latest})`
          : (current ? `${t('settings.upToDate')} (${current})` : t('settings.upToDate')),
      };
    case 'available': {
      const label = active !== installed
        ? t('settings.channelSwitchAvailable')
        : t('settings.updateAvailable');
      return {
        cls: 'is-available',
        text: latest ? `${label} ${latest}` : label,
      };
    }
    case 'error':
      return {
        cls: 'is-error',
        text: t('settings.updateCheckFailed'),
      };
    default:
      return { cls: '', text: t('settings.checkingUpdate') };
  }
}

export function renderAboutUpdateRows() {
  const active = getActiveChannel();
  const st = statusDisplay();
  const canUpdate = updateUiState.status === 'available' && !updateUiState.updating;
  const checkingOrUpdating = updateUiState.status === 'checking' || updateUiState.updating;
  const checkBtnLabel = updateUiState.status === 'error'
    ? t('settings.retryCheck')
    : t('settings.recheckUpdate');

  return `
    <div id="about-update-block">
      ${setRow({
        title: escapeHtml(t('settings.updateChannel')),
        control: `<select id="update-channel-select" class="set-field" aria-label="${escapeHtml(t('settings.updateChannel'))}" ${updateUiState.updating ? 'disabled' : ''}>
          <option value="stable"${active === 'stable' ? ' selected' : ''}>${escapeHtml(t('neblink.stable'))}</option>
          <option value="beta"${active === 'beta' ? ' selected' : ''}>${escapeHtml(t('neblink.beta'))}</option>
        </select>`,
      })}
      <div class="set-row sp-panel-row" id="update-status-row">
        <span class="set-row-label">${escapeHtml(t('settings.updateStatus'))}</span>
        <span class="set-row-ctrl">
          <span id="update-status" class="set-row-val about-update-status ${st.cls}" title="${escapeHtml(st.text)}">${escapeHtml(st.text)}</span>
        </span>
      </div>
      <div class="set-actions about-update-actions">
        <button type="button" class="set-btn cfg-btn" id="btn-check-update" title="${escapeHtml(checkBtnLabel)}" ${checkingOrUpdating ? 'disabled' : ''}>${escapeHtml(checkBtnLabel)}</button>
        <button type="button" class="set-btn cfg-btn cfg-btn-primary" id="btn-do-update" title="${escapeHtml(t('settings.updateNow'))}" ${canUpdate ? '' : 'disabled'}>${escapeHtml(updateUiState.updating ? t('settings.updating') : t('settings.updateNow'))}</button>
      </div>
    </div>`;
}

export function bindAboutUpdateEvents(container, rerender) {
  ensureUpdateListeners(rerender);
  const sel = container.querySelector('#update-channel-select');
  sel?.addEventListener('change', (e) => {
    setSelectedChannel(e.target.value);
  });
  const checkBtn = container.querySelector('#btn-check-update');
  checkBtn?.addEventListener('click', () => {
    triggerUpdateCheck(getActiveChannel());
  });
  const updateBtn = container.querySelector('#btn-do-update');
  updateBtn?.addEventListener('click', () => {
    triggerDoUpdate();
  });
}
