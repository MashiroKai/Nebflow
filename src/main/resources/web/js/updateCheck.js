// updateCheck.js — Settings About-card auto-check, channel switcher (stable/beta), and update trigger.

import state from './state.js';
import { sendWs, onMessage } from './ws.js';
import { t } from './i18n.js';
import { escapeHtml } from './utils.js';
import { setRow } from './settingsRows.js';

const BASE_STEPS = ['checking', 'downloading', 'verifying', 'staging', 'restarting', 'verifying_health'];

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
  step: '', // 'checking' | 'downloading' | 'verifying' | 'staging' | 'warmup_cds' | 'restarting' | 'verifying_health' | 'done' | 'failed'
  stepIndex: 0,
  totalSteps: 6,
  downloadedBytes: null,
  totalBytes: null,
  percent: null,
  speedBps: null,
  elapsedMs: null,
  failedStep: '',
  hasWarmupCds: false,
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

function resetProgressFields() {
  updateUiState.step = '';
  updateUiState.stepIndex = 0;
  updateUiState.totalSteps = 6;
  updateUiState.downloadedBytes = null;
  updateUiState.totalBytes = null;
  updateUiState.percent = null;
  updateUiState.speedBps = null;
  updateUiState.elapsedMs = null;
  updateUiState.failedStep = '';
  updateUiState.hasWarmupCds = false;
}

function mapLegacyPhaseToStep(phase) {
  switch (String(phase || '')) {
    case 'checking':
    case 'preparing':
    case 'freezing':
      return 'checking';
    case 'updating':
      return 'downloading';
    case 'restarting':
      return 'restarting';
    case 'recovering':
      return 'verifying_health';
    case 'completed':
      return 'done';
    case 'aborted':
    case 'failed':
    case 'rolled-back':
      return 'failed';
    default:
      return '';
  }
}

function formatBytes(bytes) {
  if (typeof bytes !== 'number' || !Number.isFinite(bytes) || bytes < 0) return '';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function formatSpeed(bps) {
  if (typeof bps !== 'number' || !Number.isFinite(bps) || bps <= 0) return '';
  if (bps < 1024) return `${Math.round(bps)} B/s`;
  if (bps < 1024 * 1024) return `${(bps / 1024).toFixed(1)} KB/s`;
  return `${(bps / (1024 * 1024)).toFixed(1)} MB/s`;
}

function formatElapsed(ms) {
  if (typeof ms !== 'number' || !Number.isFinite(ms) || ms < 0) return '';
  if (ms < 1000) return `${Math.round(ms)}ms`;
  return `${(ms / 1000).toFixed(1)}s`;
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
    if (!updateUiState.step) {
      updateUiState.step = 'checking';
      updateUiState.stepIndex = 1;
    }
    notifyChange();
  });

  onMessage('updateProgress', (msg) => {
    const phase = String(msg.phase || '');
    const incomingStep = typeof msg.step === 'string' && msg.step
      ? msg.step
      : mapLegacyPhaseToStep(phase);
    if (incomingStep === 'warmup_cds') {
      updateUiState.hasWarmupCds = true;
    }
    if (typeof msg.stepIndex === 'number') updateUiState.stepIndex = msg.stepIndex;
    if (typeof msg.totalSteps === 'number') updateUiState.totalSteps = msg.totalSteps;
    if (typeof msg.downloadedBytes === 'number') updateUiState.downloadedBytes = msg.downloadedBytes;
    if (typeof msg.totalBytes === 'number') updateUiState.totalBytes = msg.totalBytes;
    if (typeof msg.percent === 'number') {
      updateUiState.percent = Math.max(0, Math.min(100, msg.percent));
    } else if (typeof msg.progress === 'number') {
      updateUiState.percent = Math.max(0, Math.min(100, msg.progress * 100));
    }
    if (typeof msg.speedBps === 'number') updateUiState.speedBps = msg.speedBps;
    if (typeof msg.elapsedMs === 'number') updateUiState.elapsedMs = msg.elapsedMs;

    if (phase === 'aborted' || phase === 'failed' || incomingStep === 'failed') {
      const prevActive = updateUiState.step && updateUiState.step !== 'failed' && updateUiState.step !== 'done'
        ? updateUiState.step
        : '';
      updateUiState.updating = false;
      updateUiState.outcome = 'failed';
      updateUiState.failedStep = String(msg.failedStep || prevActive || 'staging');
      updateUiState.step = 'failed';
      updateUiState.outcomeError = String(msg.error || msg.detail || msg.reason || t('settings.updateFailed'));
      updateUiState.progressText = '';
    } else if (phase === 'completed' || incomingStep === 'done') {
      updateUiState.updating = false;
      updateUiState.outcome = 'started';
      updateUiState.step = 'done';
      updateUiState.percent = 100;
      updateUiState.outcomeError = '';
      updateUiState.progressText = t('settings.updateStarted');
    } else if (phase || incomingStep) {
      updateUiState.updating = true;
      if (incomingStep) updateUiState.step = incomingStep;
      updateUiState.progressText = String(msg.detail || (incomingStep ? t(`settings.updateStep.${incomingStep}`) : phase));
    }
    notifyChange();
  });

  onMessage('updateResult', (msg) => {
    if (msg.accepted === false && msg.status === 'refused') {
      updateUiState.updating = false;
      updateUiState.outcome = 'failed';
      updateUiState.failedStep = 'checking';
      updateUiState.step = 'failed';
      updateUiState.outcomeError = String(msg.error || msg.detail || t('settings.updateFailed'));
      updateUiState.progressText = '';
      notifyChange();
    } else if (msg.accepted === false && (msg.status === 'busy' || msg.status === 'already-in-flight')) {
      const s = mapLegacyPhaseToStep(msg.phase);
      if (s) updateUiState.step = s;
      updateUiState.updating = true;
      updateUiState.progressText = String(msg.detail || t('settings.updating'));
      notifyChange();
    }
  });

  onMessage('updateCompleted', (msg) => {
    if (msg.success) {
      updateUiState.outcome = 'started';
      updateUiState.outcomeError = '';
      if (!updateUiState.step || updateUiState.step === 'downloading' || updateUiState.step === 'staging') {
        updateUiState.updating = false;
        updateUiState.progressText = '';
      }
    } else {
      updateUiState.updating = false;
      updateUiState.outcome = 'failed';
      updateUiState.failedStep = updateUiState.step && updateUiState.step !== 'failed' ? updateUiState.step : 'staging';
      updateUiState.step = 'failed';
      updateUiState.outcomeError = String(msg.error || t('settings.updateFailed'));
      updateUiState.progressText = '';
    }
    notifyChange();
  });

  onMessage('updateError', (msg) => {
    updateUiState.updating = false;
    updateUiState.outcome = 'failed';
    updateUiState.failedStep = updateUiState.step && updateUiState.step !== 'failed' ? updateUiState.step : 'checking';
    updateUiState.step = 'failed';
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
  resetProgressFields();
  updateUiState.updating = true;
  updateUiState.outcome = 'idle';
  updateUiState.outcomeError = '';
  updateUiState.step = 'checking';
  updateUiState.stepIndex = 1;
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

function getOrderedSteps() {
  if (!updateUiState.hasWarmupCds) return BASE_STEPS;
  return ['checking', 'downloading', 'verifying', 'staging', 'warmup_cds', 'restarting', 'verifying_health'];
}

function stepLabel(step) {
  const key = `settings.updateStep.${step}`;
  const v = t(key);
  return v && v !== key ? v : step;
}

function renderProgressPanel() {
  const show = updateUiState.updating || updateUiState.outcome === 'failed' || updateUiState.step === 'done';
  if (!show) return '';

  const steps = getOrderedSteps();
  const currentStep = updateUiState.step || 'checking';
  const isFailed = updateUiState.outcome === 'failed' || currentStep === 'failed';
  const isDone = currentStep === 'done';
  const failedAt = updateUiState.failedStep || '';
  const activeIdx = isDone
    ? steps.length
    : (isFailed ? Math.max(0, steps.indexOf(failedAt)) : Math.max(0, steps.indexOf(currentStep)));

  let pct = updateUiState.percent;
  if (pct === null) {
    pct = isDone ? 100 : Math.round(((activeIdx + 0.5) / steps.length) * 100);
  }
  const pctStr = `${Math.round(pct)}%`;
  const bytesStr = updateUiState.downloadedBytes !== null
    ? (updateUiState.totalBytes !== null
      ? `${formatBytes(updateUiState.downloadedBytes)} / ${formatBytes(updateUiState.totalBytes)}`
      : formatBytes(updateUiState.downloadedBytes))
    : '';
  const speedStr = formatSpeed(updateUiState.speedBps);
  const elapsedStr = formatElapsed(updateUiState.elapsedMs);

  const metricParts = [pctStr];
  if (bytesStr) metricParts.push(bytesStr);
  if (speedStr) metricParts.push(speedStr);
  if (elapsedStr) metricParts.push(`${t('settings.updateElapsed')}: ${elapsedStr}`);

  const headerStep = isFailed
    ? t('settings.updateStep.failed')
    : (isDone ? t('settings.updateStep.done') : stepLabel(currentStep));

  const stepItemsHtml = steps.map((s, idx) => {
    let cls = 'is-pending';
    let mark = '○';
    if (isDone || idx < activeIdx) {
      cls = 'is-done';
      mark = '✓';
    } else if (isFailed && (s === failedAt || idx === activeIdx)) {
      cls = 'is-failed';
      mark = '✕';
    } else if (!isFailed && idx === activeIdx) {
      cls = 'is-active';
      mark = '●';
    }
    return `<div class="update-step-item ${cls}" data-update-step="${escapeHtml(s)}">
      <span class="update-step-mark" aria-hidden="true">${mark}</span>
      <span class="update-step-name">${escapeHtml(stepLabel(s))}</span>
    </div>`;
  }).join('');

  const errorHtml = isFailed
    ? `<div class="update-error-box" id="update-error-box" role="alert">
        <div class="update-error-head">${escapeHtml(t('settings.updateFailedAt'))}: <strong>${escapeHtml(stepLabel(failedAt || 'staging'))}</strong></div>
        <div class="update-error-msg">${escapeHtml(updateUiState.outcomeError || t('settings.updateFailed'))}</div>
        <div class="update-error-actions">
          <button type="button" class="set-btn cfg-btn cfg-btn-primary" id="btn-retry-update">${escapeHtml(t('settings.updateRetry'))}</button>
        </div>
      </div>`
    : '';

  return `<div id="update-progress-panel" class="update-progress-panel${isFailed ? ' is-failed' : (isDone ? ' is-done' : '')}">
    <div class="update-progress-head">
      <span class="update-progress-title">${escapeHtml(headerStep)}</span>
      <span class="update-progress-metrics">${escapeHtml(metricParts.join(' · '))}</span>
    </div>
    <div class="update-progress-bar" role="progressbar" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${Math.round(pct)}">
      <div class="update-progress-fill${isFailed ? ' is-failed' : (isDone ? ' is-done' : '')}" style="width:${Math.max(0, Math.min(100, pct))}%"></div>
    </div>
    <div class="update-step-list">${stepItemsHtml}</div>
    ${errorHtml}
  </div>`;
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
      ${renderProgressPanel()}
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
  const retryBtn = container.querySelector('#btn-retry-update');
  retryBtn?.addEventListener('click', () => {
    triggerDoUpdate();
  });
}
