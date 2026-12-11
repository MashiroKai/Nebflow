// migrationPanel.js — 数据备份与打包（设置页分组 + 认领横幅 + 导出/导入弹窗 + 运行态/空态守卫）

import { t } from './i18n.js';
import { nfIconHtml } from './iconButtons.js';
import { authHeaders } from './flowHelpers.js';
import { setCard, setGroup, setNavRow, setRow } from './settingsRows.js';
import { statusIcon } from './utils.js';
import { toggleHTML, setToggleState } from './toggle.js';
import { pushLayer, popLayer } from './focusTrap.js';
import { setHtmlTree } from './dom.js';
import { openPicker } from './workspacePicker.js';

let migrationExpanded = false;

let migState = {
  loaded: false,
  loading: false,
  error: '',
  allSessions: false,
  claimableProjects: [],
  sessionStats: null,
  categories: [],
  inventory: [],
  reclaiming: false,
  reclaimedBannerMsg: '',
  lastReclaimBackupId: '',
  undoing: false,
};

function escHtml(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function fmtBytes(bytes) {
  const b = Number(bytes || 0);
  if (b < 1024) return `${b} B`;
  if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`;
  if (b < 1024 * 1024 * 1024) return `${(b / (1024 * 1024)).toFixed(1)} MB`;
  return `${(b / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

export function renderMigrationSection() {
  const claimable = migState.claimableProjects || [];
  const claimableCount = Number.isFinite(migState.claimableProjectsCount) ? migState.claimableProjectsCount : claimable.length;
  const bannerHtml = claimable.length > 0
    ? setGroup(setRow({
        id: 'mig-claim-banner',
        title: escHtml(t('migration.claimBannerTitle', { n: claimableCount })),
        control: `<button type="button" class="cfg-btn set-btn" id="btn-migration-reclaim" title="${escHtml(t('migration.claimBtn'))}">${escHtml(migState.reclaiming ? t('migration.claimingBtn') : t('migration.claimBtn'))}</button>`,
        hint: escHtml(t('migration.claimBannerDesc')),
      }))
    : (migState.reclaimedBannerMsg
      ? setGroup(setRow({
        id: 'mig-claim-banner',
        title: escHtml(migState.reclaimedBannerMsg),
        control: migState.lastReclaimBackupId
          ? `<button type="button" class="cfg-btn set-btn" id="btn-migration-reclaim-undo">${escHtml(migState.undoing ? t('migration.reclaimUndoingBtn') : t('migration.reclaimUndoBtn'))}</button>`
          : '',
      }))
      : '');

  const stats = migState.sessionStats || {
    residentCount: 0,
    ephemeralIncludedCount: 0,
    ephemeralExcludedCount: 0,
    orphanCount: 0,
    totalSessionBytes: 0,
    excludedSessionBytes: 0,
  };
  const cats = migState.categories || [];
  const inv = migState.inventory || [];
  const defaultPackBytes = cats.length > 0
    ? cats.reduce((acc, c) => acc + (c.totalBytes || 0), 0)
    : (stats.totalSessionBytes || 0);
  const defaultPackFiles = cats.length > 0
    ? cats.reduce((acc, c) => acc + (c.fileCount || 0), 0)
    : ((stats.residentCount || 0) + (stats.ephemeralIncludedCount || 0));

  const tierBInv = inv.filter(e => e.tier === 'B');
  const tierBPotentialBytes = (stats.excludedSessionBytes || 0) + tierBInv.reduce((acc, e) => acc + (e.rawTotalBytes || e.totalBytes || 0), 0);
  const tierBPotentialFiles = (stats.ephemeralExcludedCount || 0) + tierBInv.reduce((acc, e) => acc + (e.rawFileCount || e.fileCount || 0), 0);

  const tierABytes = defaultPackBytes;
  const tierBBytes = migState.allSessions ? tierBPotentialBytes : 0;
  const tierCInv = inv.filter(e => e.tier === 'C');
  const tierCBytes = tierCInv.reduce((acc, e) => acc + (e.totalBytes || 0), 0);

  const grandTotal = tierABytes + tierBBytes + tierCBytes;
  const tierAPct = grandTotal === 0 ? 50 : (tierABytes > 0 ? Math.max(6, Math.round((tierABytes / grandTotal) * 100)) : 0);
  const tierBPct = grandTotal === 0 ? 25 : (tierBBytes > 0 ? Math.max(6, Math.round((tierBBytes / grandTotal) * 100)) : 0);
  const tierCPct = grandTotal === 0 ? 25 : Math.max(tierCBytes > 0 ? 6 : 0, 100 - tierAPct - tierBPct);

  const packedBytes = migState.allSessions ? (tierABytes + tierBPotentialBytes) : tierABytes;
  const packedFiles = migState.allSessions ? (defaultPackFiles + tierBPotentialFiles) : defaultPackFiles;
  const isScanning = !migState.loaded && migState.loading;
  const rowSummaryText = isScanning
    ? t('migration.loading')
    : `${packedFiles} · ${fmtBytes(packedBytes)}`;
  const statusErrHtml = migState.error
    ? `<div class="mig-error" id="mig-status-error">${escHtml(migState.error)}</div>`
    : '';

  return `
    <section class="sp-panel-group" data-panel-group="migration">
    ${setCard({ body: `
      ${setNavRow({
        icon: statusIcon('hard-drive-download', 16),
        title: escHtml(t('migration.panelRowTitle')),
        id: 'migration-disclosure-toggle',
        value: escHtml(rowSummaryText),
        valueTitle: escHtml(rowSummaryText),
        expand: true,
        expanded: migrationExpanded,
        controls: 'migration-disclosure-body',
      })}
      <div class="set-disclosure-body" id="migration-disclosure-body"${migrationExpanded ? '' : ' hidden'}>
        ${bannerHtml}
        ${statusErrHtml}
        ${setGroup(`
          <div class="mig-bar-wrap" id="mig-retention-bar">
            <div class="mig-bar-head">
              <span>${escHtml(t('migration.retentionTitle'))}</span>
              <span id="mig-bar-summary" class="set-row-val">${escHtml(rowSummaryText)}</span>
            </div>
            <div class="mig-bar-track" aria-hidden="true">
              ${tierAPct > 0 ? `<div class="mig-bar-seg mig-bar-seg--retained" style="width:${tierAPct}%"></div>` : ''}
              ${tierBPct > 0 ? `<div class="mig-bar-seg mig-bar-seg--ephemeral" style="width:${tierBPct}%"></div>` : ''}
              ${tierCPct > 0 ? `<div class="mig-bar-seg mig-bar-seg--expired" style="width:${tierCPct}%"></div>` : ''}
            </div>
            <div class="mig-bar-legend">
              <span class="mig-legend-item"><span class="mig-legend-dot mig-legend-dot--retained"></span>${escHtml(t('migration.barRetained'))} (${fmtBytes(tierABytes)})</span>
              <span class="mig-legend-item"><span class="mig-legend-dot mig-legend-dot--ephemeral"></span>${escHtml(t('migration.barEphemeral'))} (${migState.allSessions ? fmtBytes(tierBBytes) : `${t('migration.previewTierBExcluded')} · +${fmtBytes(tierBPotentialBytes)}`})</span>
              <span class="mig-legend-item"><span class="mig-legend-dot mig-legend-dot--expired"></span>${escHtml(t('migration.barExpired'))} (${fmtBytes(tierCBytes)})</span>
            </div>
          </div>
          ${setRow({
            title: escHtml(t('migration.allSessions')),
            control: toggleHTML({ on: migState.allSessions, id: 'toggle-migration-all-sessions', label: t('migration.allSessions') }),
            hint: escHtml(t('migration.allSessionsHint')),
            hintId: 'mig-all-sessions-hint',
            hintStyle: 'display:block',
          })}
        `)}
        <div class="set-actions">
          <button type="button" class="cfg-btn set-btn" id="btn-migration-export" title="${escHtml(t('migration.exportBtn'))}">${escHtml(t('migration.exportBtn'))}</button>
          <button type="button" class="cfg-btn set-btn" id="btn-migration-import" title="${escHtml(t('migration.importBtn'))}">${escHtml(t('migration.importBtn'))}</button>
          <button type="button" class="cfg-btn set-btn set-btn-block" id="btn-migration-preview" title="${escHtml(t('migration.previewBtn'))}">${escHtml(t('migration.previewBtn'))}</button>
        </div>
      </div>` })}
    </section>`;
}

export async function refreshMigrationStatus(onUpdate) {
  migState.loading = true;
  migState.error = '';
  if (!migState.loaded && typeof onUpdate === 'function') onUpdate();
  try {
    const res = await fetch('/api/migration/status', { headers: authHeaders() });
    if (!res.ok) {
      migState.error = `${t('migration.previewError')} (HTTP ${res.status})`;
      return;
    }
    const data = await res.json();
    migState.loaded = true;
    migState.error = data.packError ? String(data.packError) : '';
    migState.claimableProjects = Array.isArray(data.claimableProjects) ? data.claimableProjects : [];
    migState.claimableProjectsCount = Number.isFinite(Number(data.claimableProjectsCount)) ? Number(data.claimableProjectsCount) : migState.claimableProjects.length;
    migState.sessionStats = data.sessionStats || migState.sessionStats;
    migState.categories = Array.isArray(data.categories) ? data.categories : [];
    migState.inventory = Array.isArray(data.inventory) ? data.inventory : [];
  } catch (e) {
    migState.error = String((e && e.message) || e || t('migration.previewError'));
  } finally {
    migState.loading = false;
    if (typeof onUpdate === 'function') onUpdate();
  }
}

export function bindMigrationEvents(rerender) {
  const disclosure = document.getElementById('migration-disclosure-toggle');
  if (disclosure) {
    disclosure.addEventListener('click', () => {
      migrationExpanded = !migrationExpanded;
      disclosure.setAttribute('aria-expanded', String(migrationExpanded));
      const body = document.getElementById('migration-disclosure-body');
      if (body) body.hidden = !migrationExpanded;
    });
  }

  const toggleBtn = document.getElementById('toggle-migration-all-sessions');
  if (toggleBtn) {
    toggleBtn.addEventListener('click', () => {
      migState.allSessions = !migState.allSessions;
      setToggleState(toggleBtn, migState.allSessions);
      rerender();
    });
  }

  const reclaimBtn = document.getElementById('btn-migration-reclaim');
  if (reclaimBtn) {
    reclaimBtn.addEventListener('click', () => {
      if (migState.reclaiming) return;
      openReclaimPreviewModal(rerender);
    });
  }

  const reclaimUndoBtn = document.getElementById('btn-migration-reclaim-undo');
  if (reclaimUndoBtn) {
    reclaimUndoBtn.addEventListener('click', async () => {
      if (migState.undoing || !migState.lastReclaimBackupId) return;
      migState.undoing = true;
      reclaimUndoBtn.textContent = t('migration.reclaimUndoingBtn');
      try {
        const res = await fetch('/api/migration/reclaim/undo', {
          method: 'POST',
          headers: { ...authHeaders(), 'Content-Type': 'application/json' },
          body: JSON.stringify({ backupId: migState.lastReclaimBackupId }),
        });
        const data = await res.json();
        if (res.ok && data.ok) {
          const count = data.count || 0;
          migState.lastReclaimBackupId = '';
          migState.reclaimedBannerMsg = t('migration.reclaimUndoSuccess', { n: count });
          await refreshMigrationStatus();
        }
      } finally {
        migState.undoing = false;
        rerender();
      }
    });
  }

  const exportBtn = document.getElementById('btn-migration-export');
  if (exportBtn) exportBtn.addEventListener('click', () => openExportModal());

  const importBtn = document.getElementById('btn-migration-import');
  if (importBtn) importBtn.addEventListener('click', () => openImportModal());

  const previewBtn = document.getElementById('btn-migration-preview');
  if (previewBtn) previewBtn.addEventListener('click', () => openPreviewModal());
}

function ensureOverlay(id, html) {
  let ov = document.getElementById(id);
  if (!ov) {
    ov = document.createElement('div');
    ov.id = id;
    ov.className = 'ds-overlay ds-overlay--top mig-overlay';
    document.body.appendChild(ov);
  }
  setHtmlTree(ov, html);
  return ov;
}

function showOverlay(ov, focusEl) {
  ov.classList.add('on');
  const close = () => {
    ov.classList.remove('on');
    popLayer(ov);
  };
  pushLayer(ov, { onEscape: close });
  ov.addEventListener('click', (e) => { if (e.target === ov) close(); });
  if (focusEl) setTimeout(() => focusEl.focus(), 20);
  return close;
}

function renderActiveAgentsBlockedHtml(titleText, msgText, activeAgents) {
  const listHtml = Array.isArray(activeAgents) && activeAgents.length > 0
    ? `<div class="mig-hint">${escHtml(t('migration.exportBlockedHint'))}</div>
       <ul class="mig-active-list">${activeAgents.slice(0, 12).map((a) => `<li>${escHtml(a.label || a.id || '')} (${escHtml(a.status || a.kind || '')})</li>`).join('')}</ul>`
    : '';
  return `
    <div class="mig-warn-box" id="mig-active-blocked-box">
      <div class="mig-warn-title">${statusIcon('circle-alert', 15, 'st-err')}<span>${escHtml(titleText)}</span></div>
      <div class="mig-hint">${escHtml(msgText)}</div>
      ${listHtml}
    </div>
    <div class="mig-modal-actions" style="margin-top:14px">
      <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-blocked-close">${escHtml(t('migration.close'))}</button>
    </div>`;
}

export async function openExportModal() {
  let selectedDir = '';

  // 导出前先预检：是否所有数据写入都已停止且无运行中 Agent / 任务
  let preflight = null;
  try {
    const preRes = await fetch('/api/migration/preflight', { headers: authHeaders() });
    if (preRes.ok) preflight = await preRes.json();
  } catch { /* ignore when offline */ }

  if (preflight && preflight.canExport === false) {
    const ov = ensureOverlay('migration-export-overlay', `
      <div class="mig-modal nf-glass ds-layer" role="dialog" aria-modal="true" aria-labelledby="mig-export-title">
        <div class="mig-modal-header">
          <button type="button" class="ui-close-btn nf-glass" id="mig-export-close" title="${escHtml(t('migration.close'))}" aria-label="${escHtml(t('migration.close'))}">${nfIconHtml('delete', 12)}</button>
          <span class="mig-modal-title" id="mig-export-title">${escHtml(t('migration.exportBlockedTitle'))}</span>
        </div>
        <div id="mig-export-body">
          ${renderActiveAgentsBlockedHtml(t('migration.exportBlockedTitle'), preflight.message || t('migration.exportBlockedMsg'), preflight.activeAgents)}
        </div>
      </div>`);
    const closeBtn = /** @type {HTMLElement} */ (ov.querySelector('#mig-blocked-close'));
    const close = showOverlay(ov, closeBtn);
    ov.querySelector('#mig-export-close').addEventListener('click', close);
    closeBtn.addEventListener('click', close);
    return;
  }

  const ov = ensureOverlay('migration-export-overlay', `
    <div class="mig-modal nf-glass ds-layer" role="dialog" aria-modal="true" aria-labelledby="mig-export-title">
      <div class="mig-modal-header">
        <button type="button" class="ui-close-btn nf-glass" id="mig-export-close" title="${escHtml(t('migration.close'))}" aria-label="${escHtml(t('migration.close'))}">${nfIconHtml('delete', 12)}</button>
        <span class="mig-modal-title" id="mig-export-title">${escHtml(t('migration.exportTitle'))}</span>
      </div>
      <div id="mig-export-body">
        <div class="mig-field-group">
          <span class="mig-field-label">${escHtml(t('migration.exportDirLabel'))}</span>
          <div class="mig-path-picker-row">
            <div class="mig-path-picker-val is-placeholder" id="mig-export-dir-val">${escHtml(t('migration.exportDirPlaceholder'))}</div>
            <button type="button" class="cfg-btn set-btn" id="mig-export-choose-dir">${escHtml(t('migration.choosePathBtn'))}</button>
          </div>
        </div>
        <div class="mig-field-group" style="margin-top:10px">
          <label class="mig-field-label" for="mig-export-pass1">${escHtml(t('migration.exportPassLabel'))}</label>
          <input type="password" class="mig-input" id="mig-export-pass1" autocomplete="new-password" />
        </div>
        <div class="mig-field-group" style="margin-top:10px">
          <label class="mig-field-label" for="mig-export-pass2">${escHtml(t('migration.exportPassConfirmLabel'))}</label>
          <input type="password" class="mig-input" id="mig-export-pass2" autocomplete="new-password" />
        </div>
        <div class="mig-hint" style="margin-top:8px">${escHtml(t('migration.exportPassHint'))}</div>
        <div class="mig-error" id="mig-export-error" hidden></div>
        <div class="mig-modal-actions" style="margin-top:14px">
          <button type="button" class="cfg-btn set-btn" id="mig-export-cancel">${escHtml(t('migration.cancel'))}</button>
          <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-export-submit">${escHtml(t('migration.exportStartBtn'))}</button>
        </div>
      </div>
    </div>`);

  const dirValEl = /** @type {HTMLElement} */ (ov.querySelector('#mig-export-dir-val'));
  const chooseDirBtn = /** @type {HTMLButtonElement} */ (ov.querySelector('#mig-export-choose-dir'));
  const p1 = /** @type {HTMLInputElement} */ (ov.querySelector('#mig-export-pass1'));
  const p2 = /** @type {HTMLInputElement} */ (ov.querySelector('#mig-export-pass2'));
  const errEl = /** @type {HTMLElement} */ (ov.querySelector('#mig-export-error'));
  const submitBtn = /** @type {HTMLButtonElement} */ (ov.querySelector('#mig-export-submit'));
  const close = showOverlay(ov, p1);
  ov.querySelector('#mig-export-close').addEventListener('click', close);
  ov.querySelector('#mig-export-cancel').addEventListener('click', close);

  chooseDirBtn.addEventListener('click', () => {
    openPicker({
      title: t('migration.exportDirLabel'),
      deviceSwitch: false,
      startPath: selectedDir || '~',
      onPick: (pickedDir) => {
        selectedDir = pickedDir || '';
        if (selectedDir) {
          dirValEl.textContent = selectedDir;
          dirValEl.title = selectedDir;
          dirValEl.classList.remove('is-placeholder');
        }
      },
    });
  });

  submitBtn.addEventListener('click', async () => {
    errEl.hidden = true;
    const v1 = p1.value;
    const v2 = p2.value;
    if (!v1) {
      errEl.textContent = t('migration.exportPassEmpty');
      errEl.hidden = false;
      return;
    }
    if (v1 !== v2) {
      errEl.textContent = t('migration.exportPassMismatch');
      errEl.hidden = false;
      return;
    }
    submitBtn.disabled = true;
    submitBtn.textContent = t('migration.exportingBtn');
    try {
      const payload = {
        dryRun: false,
        allSessions: migState.allSessions,
        retentionDays: 30,
        passphrase: v1,
      };
      if (selectedDir) payload.outputDir = selectedDir;
      const res = await fetch('/api/migration/pack', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        if (data.error === 'ACTIVE_AGENTS_RUNNING') {
          const exportBody = ov.querySelector('#mig-export-body');
          const titleEl = ov.querySelector('#mig-export-title');
          if (titleEl) titleEl.textContent = t('migration.exportBlockedTitle');
          if (exportBody) {
            setHtmlTree(exportBody, renderActiveAgentsBlockedHtml(
              t('migration.exportBlockedTitle'),
              data.message || t('migration.exportBlockedMsg'),
              data.activeAgents
            ));
            ov.querySelector('#mig-blocked-close')?.addEventListener('click', close);
          }
          return;
        }
        errEl.textContent = data.message || 'Export failed';
        errEl.hidden = false;
        submitBtn.disabled = false;
        submitBtn.textContent = t('migration.exportStartBtn');
        return;
      }
      const exportBody = ov.querySelector('#mig-export-body');
      if (exportBody) {
        setHtmlTree(exportBody, `
        <div class="mig-success-box">
          <div class="mig-field-label">${escHtml(t('migration.exportDoneTitle'))}</div>
          <div class="mig-hint">${escHtml(t('migration.exportDoneDesc'))}</div>
          <div class="mig-path-box" id="mig-export-done-path">${escHtml(data.outputPath || '')} (${fmtBytes(data.archiveBytes)})</div>
        </div>
        <div class="mig-modal-actions" style="margin-top:14px">
          <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-export-done-close">${escHtml(t('migration.close'))}</button>
        </div>`);
      }
      ov.querySelector('#mig-export-done-close')?.addEventListener('click', close);
    } catch (e) {
      errEl.textContent = String(e && e.message || e);
      errEl.hidden = false;
      submitBtn.disabled = false;
      submitBtn.textContent = t('migration.exportStartBtn');
    }
  });
}

export function openImportModal() {
  let selectedBundlePath = '';
  let attemptsLeft = 3;

  const stepsHtml = (completedUpTo) => {
    const steps = [
      t('migration.step1'),
      t('migration.step2'),
      t('migration.step3'),
      t('migration.step4'),
      t('migration.step5'),
    ];
    return `<ol class="mig-steps">${steps.map((label, idx) => {
      const done = idx < completedUpTo;
      return `<li class="mig-step${done ? ' is-done' : ''}">
        <span class="mig-step-badge">${done ? '✓' : (idx + 1)}</span>
        <span>${escHtml(label)}</span>
      </li>`;
    }).join('')}</ol>`;
  };

  const ov = ensureOverlay('migration-import-overlay', `
    <div class="mig-modal nf-glass ds-layer" role="dialog" aria-modal="true" aria-labelledby="mig-import-title">
      <div class="mig-modal-header">
        <button type="button" class="ui-close-btn nf-glass" id="mig-import-close" title="${escHtml(t('migration.close'))}" aria-label="${escHtml(t('migration.close'))}">${nfIconHtml('delete', 12)}</button>
        <span class="mig-modal-title" id="mig-import-title">${escHtml(t('migration.importTitle'))}</span>
      </div>
      <div id="mig-import-body">
        <div class="mig-field-group">
          <span class="mig-field-label">${escHtml(t('migration.importFileLabel'))}</span>
          <div class="mig-path-picker-row">
            <div class="mig-path-picker-val is-placeholder" id="mig-import-file-val">${escHtml(t('migration.importFilePlaceholder'))}</div>
            <button type="button" class="cfg-btn set-btn" id="mig-import-choose-file">${escHtml(t('migration.chooseFileBtn'))}</button>
          </div>
        </div>
        <div class="mig-field-group" style="margin-top:10px">
          <label class="mig-field-label" for="mig-import-pass">${escHtml(t('migration.importPassLabel'))}</label>
          <input type="password" class="mig-input" id="mig-import-pass" autocomplete="current-password" />
          <div class="mig-hint">${escHtml(t('migration.importPassHint'))}</div>
        </div>
        <div style="margin-top:10px">${stepsHtml(0)}</div>
        <div class="mig-error" id="mig-import-error" hidden></div>
        <div class="mig-modal-actions" style="margin-top:14px">
          <button type="button" class="cfg-btn set-btn" id="mig-import-cancel">${escHtml(t('migration.cancel'))}</button>
          <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-import-submit">${escHtml(t('migration.importVerifyBtn'))}</button>
        </div>
      </div>
    </div>`);

  const fileValEl = /** @type {HTMLElement} */ (ov.querySelector('#mig-import-file-val'));
  const chooseFileBtn = /** @type {HTMLButtonElement} */ (ov.querySelector('#mig-import-choose-file'));
  const passInput = /** @type {HTMLInputElement} */ (ov.querySelector('#mig-import-pass'));
  const errEl = /** @type {HTMLElement} */ (ov.querySelector('#mig-import-error'));
  const submitBtn = /** @type {HTMLButtonElement} */ (ov.querySelector('#mig-import-submit'));

  const close = showOverlay(ov, chooseFileBtn);
  ov.querySelector('#mig-import-close').addEventListener('click', close);
  ov.querySelector('#mig-import-cancel').addEventListener('click', close);

  chooseFileBtn.addEventListener('click', () => {
    openPicker({
      mode: 'file',
      fileExts: ['.tar.gz', '.tgz'],
      deviceSwitch: false,
      title: t('migration.importTitle'),
      startPath: '~',
      onPick: (pickedFile) => {
        selectedBundlePath = pickedFile || '';
        if (selectedBundlePath) {
          fileValEl.textContent = selectedBundlePath;
          fileValEl.title = selectedBundlePath;
          fileValEl.classList.remove('is-placeholder');
          errEl.hidden = true;
        }
      },
    });
  });

  const renderImportDone = (data) => {
    const importBody = ov.querySelector('#mig-import-body');
    if (!importBody) return;
    const hasBackup = !!(data.backupCreated && data.backupPath);
    setHtmlTree(importBody, `
      ${stepsHtml(5)}
      <div class="mig-success-box" style="margin-top:12px">
        <div class="mig-field-label">${escHtml(t('migration.importDoneTitle'))}</div>
        <div class="mig-hint">${escHtml(hasBackup ? t('migration.importDoneBackupDesc') : t('migration.importDoneEmptyDesc'))}</div>
        ${hasBackup ? `
          <div class="mig-cmd-row">
            <div class="mig-path-box" id="mig-backup-path">${escHtml(data.backupPath)}</div>
            <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-copy-backup-path">${escHtml(t('migration.copyPathBtn'))}</button>
          </div>` : ''}
      </div>
      <div class="mig-modal-actions" style="margin-top:14px">
        <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-import-done-close">${escHtml(t('migration.close'))}</button>
      </div>`);
    ov.querySelector('#mig-import-done-close')?.addEventListener('click', close);
    const copyBtn = ov.querySelector('#mig-copy-backup-path');
    if (copyBtn) {
      copyBtn.addEventListener('click', async () => {
        try {
          await navigator.clipboard.writeText(data.backupPath || '');
          copyBtn.textContent = t('migration.copiedPathBtn');
        } catch { /* ignore */ }
      });
    }
  };

  const executeImport = async (confirmBackupAndOverwrite, passphrase) => {
    const res = await fetch('/api/migration/import', {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({
        bundlePath: selectedBundlePath,
        passphrase: passphrase || '',
        confirmBackupAndOverwrite,
      }),
    });
    const data = await res.json();
    return { res, data };
  };

  submitBtn.addEventListener('click', async () => {
    errEl.hidden = true;
    if (!selectedBundlePath) {
      errEl.textContent = t('migration.importFilePlaceholder');
      errEl.hidden = false;
      return;
    }
    if (attemptsLeft <= 0) {
      errEl.textContent = t('migration.importAttemptsExhausted');
      errEl.hidden = false;
      return;
    }
    submitBtn.disabled = true;
    submitBtn.textContent = t('migration.importVerifyingBtn');
    const passphrase = passInput.value || '';
    try {
      const vRes = await fetch('/api/migration/verify', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ bundlePath: selectedBundlePath, passphrase }),
      });
      const vData = await vRes.json();
      if (!vRes.ok || !vData.ok) {
        if (vData.error === 'BAD_PASSPHRASE') {
          attemptsLeft -= 1;
          errEl.textContent = attemptsLeft > 0
            ? t('migration.importAttemptsLeft', { n: attemptsLeft })
            : t('migration.importAttemptsExhausted');
          submitBtn.disabled = attemptsLeft <= 0;
        } else {
          errEl.textContent = vData.message || 'Verification failed';
          submitBtn.disabled = false;
        }
        errEl.hidden = false;
        submitBtn.textContent = t('migration.importVerifyBtn');
        return;
      }

      // 校验通过后尝试执行导入（若本机非空，后端会返回 requiresConfirmation=true）
      submitBtn.textContent = t('migration.importingBtn');
      const { res, data } = await executeImport(false, passphrase);

      if (res.ok && data.ok) {
        renderImportDone(data);
        return;
      }

      if (data.error === 'ACTIVE_AGENTS_RUNNING') {
        const importBody = ov.querySelector('#mig-import-body');
        if (importBody) {
          setHtmlTree(importBody, renderActiveAgentsBlockedHtml(
            t('migration.importBlockedTitle'),
            data.message || t('migration.importBlockedMsg'),
            data.activeAgents
          ));
          ov.querySelector('#mig-blocked-close')?.addEventListener('click', close);
        }
        return;
      }

      if (data.requiresConfirmation) {
        const summaryList = Array.isArray(data.localDataSummary) && data.localDataSummary.length > 0
          ? `<ul class="mig-active-list">${data.localDataSummary.map((s) => `<li>${escHtml(s)}</li>`).join('')}</ul>`
          : '';
        const importBody = ov.querySelector('#mig-import-body');
        if (importBody) {
          setHtmlTree(importBody, `
            <div class="mig-warn-box" id="mig-local-data-confirm-box">
              <div class="mig-warn-title">${statusIcon('circle-alert', 15, 'st-warn')}<span>${escHtml(t('migration.importConfirmTitle'))}</span></div>
              <div class="mig-hint">${escHtml(data.message || t('migration.importConfirmDesc'))}</div>
              ${summaryList}
            </div>
            <div class="mig-error" id="mig-import-confirm-error" hidden></div>
            <div class="mig-modal-actions" style="margin-top:14px">
              <button type="button" class="cfg-btn set-btn" id="mig-import-confirm-cancel">${escHtml(t('migration.cancel'))}</button>
              <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-import-confirm-go">${escHtml(t('migration.importConfirmContinue'))}</button>
            </div>`);
          ov.querySelector('#mig-import-confirm-cancel')?.addEventListener('click', close);
          const goBtn = /** @type {HTMLButtonElement} */ (ov.querySelector('#mig-import-confirm-go'));
          const cErr = /** @type {HTMLElement} */ (ov.querySelector('#mig-import-confirm-error'));
          goBtn?.addEventListener('click', async () => {
            goBtn.disabled = true;
            goBtn.textContent = t('migration.importingBtn');
            cErr.hidden = true;
            try {
              const r2 = await executeImport(true, passphrase);
              if (r2.res.ok && r2.data.ok) {
                renderImportDone(r2.data);
              } else {
                cErr.textContent = r2.data.message || 'Import failed';
                cErr.hidden = false;
                goBtn.disabled = false;
                goBtn.textContent = t('migration.importConfirmContinue');
              }
            } catch (err) {
              cErr.textContent = String(err && err.message || err);
              cErr.hidden = false;
              goBtn.disabled = false;
              goBtn.textContent = t('migration.importConfirmContinue');
            }
          });
        }
        return;
      }

      errEl.textContent = data.message || 'Import failed';
      errEl.hidden = false;
      submitBtn.disabled = false;
      submitBtn.textContent = t('migration.importVerifyBtn');
    } catch (e) {
      errEl.textContent = String(e && e.message || e);
      errEl.hidden = false;
      submitBtn.disabled = false;
      submitBtn.textContent = t('migration.importVerifyBtn');
    }
  });
}

export async function openPreviewModal() {
  const ov = ensureOverlay('migration-preview-overlay', `
    <div class="mig-modal mig-modal--wide nf-glass ds-layer" role="dialog" aria-modal="true" aria-labelledby="mig-preview-title">
      <div class="mig-modal-header">
        <button type="button" class="ui-close-btn nf-glass" id="mig-preview-close" title="${escHtml(t('migration.close'))}" aria-label="${escHtml(t('migration.close'))}">${nfIconHtml('delete', 12)}</button>
        <span class="mig-modal-title" id="mig-preview-title">${escHtml(t('migration.previewTitle'))}</span>
      </div>
      <div id="mig-preview-body" class="mig-hint">${escHtml(t('migration.previewLoading'))}</div>
      <div class="mig-modal-actions">
        <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-preview-ok">${escHtml(t('migration.close'))}</button>
      </div>
    </div>`);
  const close = showOverlay(ov, ov.querySelector('#mig-preview-ok'));
  ov.querySelector('#mig-preview-close').addEventListener('click', close);
  ov.querySelector('#mig-preview-ok').addEventListener('click', close);

  const previewBody = ov.querySelector('#mig-preview-body');
  try {
    const res = await fetch('/api/migration/pack', {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ dryRun: true, allSessions: migState.allSessions, retentionDays: 30 }),
    });
    const data = await res.json();
    if (!res.ok || !data || data.ok === false) {
      if (previewBody) {
        setHtmlTree(previewBody, `<div class="mig-error" id="mig-preview-error">${escHtml((data && data.message) || `${t('migration.previewError')} (HTTP ${res.status})`)}</div>`);
      }
      return;
    }
    const cats = Array.isArray(data.categories) ? data.categories : [];
    const inv = Array.isArray(data.inventory) ? data.inventory : [];
    const tierA = inv.filter(e => e.tier === 'A');
    const tierB = inv.filter(e => e.tier === 'B');
    const totalCatFiles = cats.reduce((acc, c) => acc + (c.fileCount || 0), 0);
    const totalCatBytes = cats.reduce((acc, c) => acc + (c.totalBytes || 0), 0);
    const sStats = data.sessionStats || migState.sessionStats || {};
    const tierBBytesIfOn = (sStats.excludedSessionBytes || 0) + tierB.reduce((acc, e) => acc + (e.rawTotalBytes ?? e.totalBytes ?? 0), 0);
    const tierBBytesCurrentlyPacked = migState.allSessions
      ? tierB.reduce((acc, e) => acc + (e.totalBytes || 0), 0)
      : 0;
    const defaultTotalBytes = migState.allSessions
      ? Math.max(0, totalCatBytes - (sStats.excludedSessionBytes || 0) - tierBBytesCurrentlyPacked)
      : totalCatBytes;
    const allHistoryTotalBytes = migState.allSessions
      ? totalCatBytes
      : (totalCatBytes + tierBBytesIfOn);

    const formatRowSize = (r) => `${r.fileCount || 0} · ${fmtBytes(r.totalBytes || 0)}`;

    const renderTable = (rows) => `
      <div class="mig-inv-table-wrap">
        <table class="mig-inv-table">
          <thead>
            <tr>
              <th>${escHtml(t('migration.previewColDir'))}</th>
              <th>${escHtml(t('migration.previewColSize'))}</th>
              <th>${escHtml(t('migration.previewColEngine'))}</th>
              <th>${escHtml(t('migration.previewColMethod'))}</th>
              <th>${escHtml(t('migration.previewColDetail'))}</th>
            </tr>
          </thead>
          <tbody>
            ${rows.map(r => `<tr>
              <td><code>${escHtml(r.name)}/</code></td>
              <td>${formatRowSize(r)}</td>
              <td>${escHtml(r.storageEngine)}</td>
              <td>${escHtml(r.snapshotMethod)}</td>
              <td>${escHtml(r.reasonAndConsequence)}</td>
            </tr>`).join('')}
          </tbody>
        </table>
      </div>`;

    if (previewBody) {
      setHtmlTree(previewBody, `
      <div class="mig-preview-item" style="font-weight:600;margin-bottom:4px">
        <span>${escHtml(t('migration.retentionTitle'))}</span>
        <span>${totalCatFiles} · ${fmtBytes(totalCatBytes)}</span>
      </div>
      <div class="mig-preview-item" style="margin-bottom:8px;opacity:0.85">
        <span>${escHtml(t('migration.previewDefaultTotal'))}: ${fmtBytes(defaultTotalBytes)}</span>
        <span>${escHtml(t('migration.previewAllHistoryTotal'))}: ${fmtBytes(allHistoryTotalBytes)}</span>
      </div>
      <div class="mig-preview-list">
        ${cats.map(c => `<div class="mig-preview-item"><span>${escHtml(c.category)}</span><span>${c.fileCount} · ${fmtBytes(c.totalBytes)}</span></div>`).join('')}
      </div>
      ${tierA.length > 0 ? `<div class="mig-field-label" style="margin-top:12px">${escHtml(t('migration.previewTierATitle'))} (${tierA.length})</div>${renderTable(tierA)}` : ''}
      ${migState.allSessions && tierB.length > 0 ? `<div class="mig-field-label" style="margin-top:12px">${escHtml(t('migration.previewTierBTitle'))} (${tierB.length}) — ${escHtml(t('migration.previewTierBOn'))}</div>${renderTable(tierB)}` : ''}`);
    }
  } catch (e) {
    if (previewBody) {
      setHtmlTree(previewBody, `<div class="mig-error" id="mig-preview-error">${escHtml(String((e && e.message) || e || t('migration.previewError')))}</div>`);
    }
  }
}

async function openReclaimPreviewModal(rerender) {
  const ov = ensureOverlay('migration-reclaim-preview-overlay', `
    <div class="mig-modal mig-modal--wide nf-glass ds-layer" role="dialog" aria-modal="true" aria-labelledby="mig-reclaim-title">
      <div class="mig-modal-header">
        <button type="button" class="ui-close-btn nf-glass" id="mig-reclaim-close" title="${escHtml(t('migration.close'))}" aria-label="${escHtml(t('migration.close'))}">${nfIconHtml('delete', 12)}</button>
        <span class="mig-modal-title" id="mig-reclaim-title">${escHtml(t('migration.reclaimPreviewTitle'))}</span>
      </div>
      <div id="mig-reclaim-body" class="mig-hint">${escHtml(t('migration.reclaimPreviewLoading'))}</div>
      <div class="mig-error" id="mig-reclaim-error" hidden></div>
      <div class="mig-modal-actions">
        <button type="button" class="cfg-btn set-btn" id="mig-reclaim-cancel">${escHtml(t('migration.reclaimCancelBtn'))}</button>
        <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="mig-reclaim-confirm" disabled>${escHtml(t('migration.reclaimConfirmBtn'))}</button>
      </div>
    </div>`);
  const confirmBtn = ov.querySelector('#mig-reclaim-confirm');
  const cancelBtn = ov.querySelector('#mig-reclaim-cancel');
  const closeBtn = ov.querySelector('#mig-reclaim-close');
  const errEl = ov.querySelector('#mig-reclaim-error');
  const bodyEl = ov.querySelector('#mig-reclaim-body');
  if (
    !(confirmBtn instanceof HTMLButtonElement) ||
    !(cancelBtn instanceof HTMLButtonElement) ||
    !(errEl instanceof HTMLElement) ||
    !(bodyEl instanceof HTMLElement)
  ) {
    return;
  }
  const close = showOverlay(ov, cancelBtn);
  if (closeBtn) closeBtn.addEventListener('click', close);
  cancelBtn.addEventListener('click', close);

  let confirmToken = null;
  try {
    const res = await fetch('/api/migration/reclaim/preview', {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: '{}',
    });
    const data = await res.json();
    if (!res.ok || !data.ok) {
      errEl.textContent = data.message || 'Preview failed';
      errEl.hidden = false;
      return;
    }
    const willReclaim = Array.isArray(data.willReclaim) ? data.willReclaim : [];
    const skipped = Array.isArray(data.protectedSkipped) ? data.protectedSkipped : [];
    confirmToken = data.confirmToken || null;

    const reasonText = (r) => {
      if (r === 'remote_origin') return t('migration.reclaimReasonRemoteOrigin');
      if (r === 'workspace_not_found') return t('migration.reclaimReasonWorkspaceMissing');
      return r || '';
    };

    const willHtml = willReclaim.length > 0
      ? `<div class="mig-inv-table-wrap"><table class="mig-inv-table">
          <thead><tr>
            <th>${escHtml(t('migration.reclaimColProject'))}</th>
            <th>${escHtml(t('migration.reclaimColCurrentDevice'))}</th>
            <th>${escHtml(t('migration.reclaimColTargetDevice'))}</th>
          </tr></thead>
          <tbody>${willReclaim.map(c => `<tr>
            <td><code>${escHtml(c.name)}</code></td>
            <td><code>${escHtml(c.currentDevice || '-')}</code></td>
            <td><code>${escHtml(c.targetDevice)}</code></td>
          </tr>`).join('')}</tbody>
        </table></div>`
      : `<div class="mig-hint">${escHtml(t('migration.reclaimWillChangeEmpty'))}</div>`;

    const skippedHtml = skipped.length > 0
      ? `<div class="mig-field-label" style="margin-top:12px">${escHtml(t('migration.reclaimSkippedTitle'))} (${skipped.length})</div>
        <div class="mig-inv-table-wrap"><table class="mig-inv-table">
          <thead><tr>
            <th>${escHtml(t('migration.reclaimColProject'))}</th>
            <th>${escHtml(t('migration.reclaimColCurrentDevice'))}</th>
            <th>${escHtml(t('migration.reclaimColReason'))}</th>
          </tr></thead>
          <tbody>${skipped.map(s => `<tr>
            <td><code>${escHtml(s.name)}</code></td>
            <td><code>${escHtml(s.originDevice || s.currentDevice || '-')}</code></td>
            <td>${escHtml(reasonText(s.reason))}</td>
          </tr>`).join('')}</tbody>
        </table></div>`
      : '';

    setHtmlTree(bodyEl, `
      <div class="mig-field-label">${escHtml(t('migration.reclaimWillChangeTitle'))} (${willReclaim.length})</div>
      ${willHtml}
      ${skippedHtml}`);

    if (confirmToken && willReclaim.length > 0) {
      confirmBtn.disabled = false;
    }
  } catch (e) {
    errEl.textContent = String(e && e.message || e);
    errEl.hidden = false;
  }

  confirmBtn.addEventListener('click', async () => {
    if (!confirmToken || migState.reclaiming) return;
    migState.reclaiming = true;
    confirmBtn.disabled = true;
    confirmBtn.textContent = t('migration.claimingBtn');
    errEl.hidden = true;
    try {
      const res = await fetch('/api/migration/reclaim', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ confirmToken }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        errEl.textContent = data.message || 'Reclaim failed';
        errEl.hidden = false;
        confirmBtn.disabled = false;
        confirmBtn.textContent = t('migration.reclaimConfirmBtn');
        return;
      }
      const count = data.count || 0;
      migState.claimableProjects = [];
      migState.lastReclaimBackupId = data.backupId || '';
      migState.reclaimedBannerMsg = count > 0
        ? t('migration.claimedSuccess', { n: count })
        : t('migration.claimedNone');
      await refreshMigrationStatus();
      close();
      if (typeof rerender === 'function') rerender();
    } catch (e) {
      errEl.textContent = String(e && e.message || e);
      errEl.hidden = false;
      confirmBtn.disabled = false;
      confirmBtn.textContent = t('migration.reclaimConfirmBtn');
    } finally {
      migState.reclaiming = false;
    }
  });
}
