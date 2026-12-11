// officeShell.js — Stand 轻量 Office Canvas 原生外壳（复用 Canvas 顶栏、左下角组胶囊 + 打开方式 + 外部保存自动刷新）
import { openDropdownMenu } from '../dropdownMenu.js';

const ICONS = {
  word: '<svg width="15" height="15" viewBox="0 0 24 24" fill="none"><rect x="3" y="3" width="18" height="18" rx="4" fill="#2B579A"/><path d="M7.5 8l2 8 2.5-6 2.5 6 2-8" stroke="#fff" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>',
  wps: '<svg width="15" height="15" viewBox="0 0 24 24" fill="none"><rect x="3" y="3" width="18" height="18" rx="4" fill="#E64A19"/><path d="M7 8.5l2.8 7 2.2-4.8 2.2 4.8L17 8.5" stroke="#fff" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>',
  ppt: '<svg width="15" height="15" viewBox="0 0 24 24" fill="none"><rect x="3" y="3" width="18" height="18" rx="4" fill="#D24726"/><path d="M9 16V8h3.5a2.5 2.5 0 010 5H9" stroke="#fff" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>',
  excel: '<svg width="15" height="15" viewBox="0 0 24 24" fill="none"><rect x="3" y="3" width="18" height="18" rx="4" fill="#217346"/><path d="M8.5 8.5l7 7M15.5 8.5l-7 7" stroke="#fff" stroke-width="1.8" stroke-linecap="round"/></svg>',
  libre: '<svg width="15" height="15" viewBox="0 0 24 24" fill="none"><rect x="3" y="3" width="18" height="18" rx="4" fill="#4B5563"/><path d="M8 7h5l3 3v7H8V7z" stroke="#fff" stroke-width="1.6" stroke-linejoin="round"/></svg>',
  sys: '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M18 13v6a2 2 0 01-2 2H5a2 2 0 01-2-2V8a2 2 0 012-2h6"/><polyline points="15 3 21 3 21 9"/><line x1="10" y1="14" x2="21" y2="3"/></svg>'
};

export const OFFICE_FAB_ICONS = {
  format: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 20h6M7 4v16M13 8h7M16.5 8v12M13 14h6"/></svg>',
  save: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M19 21H5a2 2 0 01-2-2V5a2 2 0 012-2h11l5 5v11a2 2 0 01-2 2z"/><polyline points="17 21 17 13 7 13 7 21"/><polyline points="7 3 7 8 15 8"/></svg>',
  slides: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="4" width="18" height="14" rx="2"/><path d="M8 21h8M12 18v3M7 9h4M7 13h6"/></svg>',
  notes: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M14 3H6a2 2 0 00-2 2v14a2 2 0 002 2h12a2 2 0 002-2V9z"/><polyline points="14 3 14 9 20 9"/><line x1="8" y1="13" x2="16" y2="13"/><line x1="8" y1="17" x2="13" y2="17"/></svg>',
  addRow: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="4" width="18" height="10" rx="2"/><line x1="3" y1="9" x2="21" y2="9"/><line x1="12" y1="17" x2="12" y2="22"/><line x1="9.5" y1="19.5" x2="14.5" y2="19.5"/></svg>'
};

const appsCache = new Map();

function iconHtmlForApp(app) {
  if (!app) return ICONS.sys;
  if (app.icon) {
    return `<img src="${app.icon}" alt="" width="15" height="15" style="border-radius:3px;object-fit:contain;" />`;
  }
  const id = String(app.id || '');
  if (id === 'ms-word') return ICONS.word;
  if (id === 'ms-ppt') return ICONS.ppt;
  if (id === 'ms-excel') return ICONS.excel;
  if (id.startsWith('wps-')) return ICONS.wps;
  if (id.startsWith('libre-')) return ICONS.libre;
  return ICONS.sys;
}

function appStorageKey(fmt) {
  return `nf_office_open_app_${fmt}`;
}

function customStorageKey(fmt) {
  return `nf_office_custom_app_${fmt}`;
}

function loadPref(fmt) {
  try {
    return {
      appId: localStorage.getItem(appStorageKey(fmt)) || '',
      customPath: localStorage.getItem(customStorageKey(fmt)) || ''
    };
  } catch {
    return { appId: '', customPath: '' };
  }
}

function savePref(fmt, appId, customPath = '') {
  try {
    localStorage.setItem(appStorageKey(fmt), appId || '');
    if (customPath) localStorage.setItem(customStorageKey(fmt), customPath);
    else localStorage.removeItem(customStorageKey(fmt));
  } catch {
    // ignore storage quota
  }
}

async function fetchOfficeApps(fmt) {
  if (appsCache.has(fmt)) return appsCache.get(fmt);
  try {
    const resp = await fetch(`/api/office-open-apps?ext=${encodeURIComponent(fmt)}`, { credentials: 'same-origin' });
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    const data = await resp.json();
    const list = Array.isArray(data?.apps) ? data.apps : [];
    appsCache.set(fmt, list);
    return list;
  } catch {
    return [{ id: 'system', label: '系统默认应用', icon: null }];
  }
}

/**
 * 挂载轻量 Office Canvas 原生外壳：
 * - 零双顶栏：复用真实 Canvas `#canvas-header` 居中标题胶囊与 `.t-dot` 脏状态指示；
 * - 遵循 `--cv-safe-top` / `--canvas-bottom-clearance` 安全留白；
 * - 左下角 `.nf-office-fab-row` 挂载 Canvas 标准图标合胶囊（`.stand-fab-group.is-pill`）与「打开方式」玻璃双钮（`.project-open-split`）。
 */
export function createOfficeShell(pane, opts) {
  if (typeof pane._officeShellCleanup === 'function') {
    try { pane._officeShellCleanup(); } catch {}
    pane._officeShellCleanup = null;
  }

  const fmt = opts.fmt || 'docx';
  const absPath = opts.absPath || '';
  const readOnly = !!opts.readOnly;
  const openWithSide = opts.openWithSide === 'right' ? 'right' : 'left';
  const onRefresh = typeof opts.onRefresh === 'function' ? opts.onRefresh : null;

  let dirty = false;
  let loadedMtimeMs = 0;
  let disposed = false;
  let toastTimer = null;
  let pollTimer = null;
  let activeMenu = null;
  let detectedApps = [];

  pane.innerHTML = '';
  const shellEl = document.createElement('section');
  shellEl.className = 'office-shell';
  shellEl.setAttribute('aria-label', 'Stand 轻量 Office 视图');

  // ── Toast & External Change Conflict Banner ──
  const toastEl = document.createElement('div');
  toastEl.className = 'office-toast nf-glass';
  toastEl.hidden = true;

  const conflictBanner = document.createElement('div');
  conflictBanner.className = 'office-external-banner nf-glass';
  conflictBanner.hidden = true;
  const conflictMsg = document.createElement('span');
  conflictMsg.textContent = '检测到外部编辑器已保存新版本，当前存在未保存修改';
  const reloadBtn = document.createElement('button');
  reloadBtn.type = 'button';
  reloadBtn.className = 'fmt-btn is-primary';
  reloadBtn.textContent = '重新加载';
  const ignoreBtn = document.createElement('button');
  ignoreBtn.type = 'button';
  ignoreBtn.className = 'fmt-btn';
  ignoreBtn.textContent = '保留当前';
  conflictBanner.append(conflictMsg, reloadBtn, ignoreBtn);

  let pendingExternalMtime = 0;
  reloadBtn.addEventListener('click', () => {
    conflictBanner.hidden = true;
    if (pendingExternalMtime) loadedMtimeMs = pendingExternalMtime;
    if (onRefresh) onRefresh();
  });
  ignoreBtn.addEventListener('click', () => {
    conflictBanner.hidden = true;
    if (pendingExternalMtime) loadedMtimeMs = pendingExternalMtime;
  });

  // ── Main Content Container (respects Canvas --cv-safe-top & --canvas-bottom-clearance) ──
  const mainEl = document.createElement('div');
  mainEl.className = 'office-main canvas-viewer-safe-top canvas-viewer-safe-bottom';

  // ── Bottom-Left & Bottom-Right Canvas Corner Rows ──
  const fabRow = document.createElement('div');
  fabRow.className = 'nf-office-fab-row';

  const fabPillGroup = document.createElement('div');
  fabPillGroup.className = 'stand-fab-group is-pill action-pill-group nf-office-pill-group nf-office-pill-left';
  fabPillGroup.hidden = true;
  fabRow.appendChild(fabPillGroup);

  const fabRowRight = document.createElement('div');
  fabRowRight.className = 'nf-office-fab-row-right';

  const fabPillGroupRight = document.createElement('div');
  fabPillGroupRight.className = 'stand-fab-group is-pill action-pill-group nf-office-pill-group nf-office-pill-right';
  fabPillGroupRight.hidden = true;
  fabRowRight.appendChild(fabPillGroupRight);

  // ── Open-With Split Pill (.project-open-split) ──
  if (absPath && !readOnly) {
    const split = document.createElement('div');
    split.className = 'project-open-split nf-glass';

    const primaryBtn = document.createElement('button');
    primaryBtn.type = 'button';
    primaryBtn.className = 'project-open-primary';
    primaryBtn.title = '使用选定本地应用打开';

    const primaryIcon = document.createElement('span');
    primaryIcon.className = 'project-open-primary-icon';
    primaryIcon.innerHTML = ICONS.sys;

    const primaryLabel = document.createElement('span');
    primaryLabel.className = 'project-open-primary-label';
    primaryLabel.textContent = '系统默认应用';

    primaryBtn.append(primaryIcon, primaryLabel);

    const caretBtn = document.createElement('button');
    caretBtn.type = 'button';
    caretBtn.className = 'project-open-caret';
    caretBtn.setAttribute('aria-haspopup', 'menu');
    caretBtn.setAttribute('aria-expanded', 'false');
    caretBtn.title = '选择打开方式';
    caretBtn.textContent = '▾';

    split.append(primaryBtn, caretBtn);
    if (openWithSide === 'right') {
      fabRowRight.insertBefore(split, fabPillGroupRight);
    } else {
      fabRow.appendChild(split);
    }

    const renderPrimaryApp = () => {
      const pref = loadPref(fmt);
      if (pref.appId === 'custom' && pref.customPath) {
        const base = pref.customPath.split(/[\\/]/).pop().replace(/\.(exe|app|cmd|bat)$/i, '') || '自定义应用';
        primaryIcon.innerHTML = ICONS.sys;
        primaryLabel.textContent = base;
      } else {
        const found = detectedApps.find((a) => a.id === pref.appId) || detectedApps[0] || { id: 'system', label: '系统默认应用' };
        primaryIcon.innerHTML = iconHtmlForApp(found);
        primaryLabel.textContent = found.label;
      }
    };

    const launchExternal = async (appIdOverride, customOverride) => {
      const pref = loadPref(fmt);
      const app = appIdOverride !== undefined ? appIdOverride : (pref.appId || (detectedApps[0]?.id || 'system'));
      const customPath = customOverride !== undefined ? customOverride : pref.customPath;
      try {
        const resp = await fetch('/api/office/open-in-app', {
          method: 'POST',
          credentials: 'same-origin',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ path: absPath, app, customPath: app === 'custom' ? customPath : undefined })
        });
        const data = await resp.json().catch(() => ({}));
        if (!resp.ok) {
          showToast(data?.error || '打开本地应用失败');
          return;
        }
        showToast(`已调用本地 ${data?.label || primaryLabel.textContent} 打开`);
      } catch {
        showToast('调用本地应用失败');
      }
    };

    primaryBtn.addEventListener('click', () => { launchExternal(); });

    const closeMenu = () => {
      if (activeMenu) {
        activeMenu.remove();
        activeMenu = null;
      }
      caretBtn.setAttribute('aria-expanded', 'false');
    };

    caretBtn.addEventListener('click', async (e) => {
      e.stopPropagation();
      if (activeMenu) {
        closeMenu();
        return;
      }
      if (!detectedApps.length) {
        detectedApps = await fetchOfficeApps(fmt);
        renderPrimaryApp();
      }
      const pref = loadPref(fmt);
      const selId = pref.appId || detectedApps[0]?.id || 'system';

      const menu = document.createElement('div');
      menu.className = 'project-open-menu';
      menu.setAttribute('role', 'menu');

      const header = document.createElement('div');
      header.className = 'project-open-menu-header';
      header.textContent = '选择打开方式';
      menu.appendChild(header);

      detectedApps.forEach((app) => {
        const item = document.createElement('button');
        item.type = 'button';
        item.className = 'project-open-menu-item';
        item.setAttribute('role', 'menuitemradio');
        item.setAttribute('aria-checked', app.id === selId ? 'true' : 'false');
        item.innerHTML = `<span class="project-open-app-icon">${iconHtmlForApp(app)}</span><span></span><span class="project-open-check">${app.id === selId ? '✓' : ''}</span>`;
        item.children[1].textContent = app.label;
        item.addEventListener('click', () => {
          savePref(fmt, app.id, '');
          renderPrimaryApp();
          closeMenu();
          launchExternal(app.id, '');
        });
        menu.appendChild(item);
      });

      const sep = document.createElement('div');
      sep.className = 'project-open-menu-sep';
      sep.setAttribute('role', 'separator');
      menu.appendChild(sep);

      const otherBtn = document.createElement('button');
      otherBtn.type = 'button';
      otherBtn.setAttribute('role', 'menuitem');
      otherBtn.className = 'project-open-menu-item project-open-other-btn';
      otherBtn.innerHTML = '<span class="project-open-app-icon"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 5v14M5 12h14"/></svg></span><span>选择其他应用…</span>';

      const customForm = document.createElement('form');
      customForm.className = 'project-custom-editor-box';
      customForm.hidden = true;
      customForm.innerHTML = `
        <div class="project-custom-editor-hint">输入本地可执行文件路径</div>
        <div class="project-custom-editor-row">
          <input class="project-custom-editor-input" type="text" placeholder="C:\\Program Files\\...\\app.exe" />
          <button class="project-custom-editor-submit" type="submit">确定</button>
        </div>
      `;
      const customInput = customForm.querySelector('.project-custom-editor-input');
      if (pref.customPath) customInput.value = pref.customPath;

      otherBtn.addEventListener('click', (ev) => {
        ev.stopPropagation();
        customForm.hidden = !customForm.hidden;
        if (!customForm.hidden) customInput.focus();
      });

      customForm.addEventListener('submit', (ev) => {
        ev.preventDefault();
        const val = customInput.value.trim();
        if (!val) return;
        savePref(fmt, 'custom', val);
        renderPrimaryApp();
        closeMenu();
        launchExternal('custom', val);
      });

      menu.append(otherBtn, customForm);
      document.body.appendChild(menu);
      activeMenu = menu;
      caretBtn.setAttribute('aria-expanded', 'true');
      openDropdownMenu(caretBtn, menu);
    });

    fetchOfficeApps(fmt).then((list) => {
      if (disposed) return;
      detectedApps = list;
      renderPrimaryApp();
    });
  }

  shellEl.append(conflictBanner, mainEl, toastEl, fabRow, fabRowRight);
  pane.appendChild(shellEl);

  function syncCanvasDirtyIndicator(isDirty) {
    if (!pane.classList.contains('active')) return;
    const canvasTitle = document.getElementById('canvas-title');
    if (canvasTitle) canvasTitle.classList.toggle('is-dirty', !!isDirty);
    const mobileTitle = document.querySelector('.mf-cv-title');
    if (mobileTitle) mobileTitle.classList.toggle('is-dirty', !!isDirty);
  }

  function showToast(msg) {
    if (disposed) return;
    toastEl.textContent = msg;
    toastEl.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { toastEl.hidden = true; }, 2400);
  }

  function setDirty(isDirty) {
    dirty = !!isDirty;
    syncCanvasDirtyIndicator(dirty);
  }

  function renderPillGroup(groupEl, items) {
    groupEl.innerHTML = '';
    const valid = (items || []).filter(Boolean).slice(0, 2);
    groupEl.hidden = valid.length === 0;
    valid.forEach((item) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'stand-fab-pill-btn canvas-button ' + (item.family === 'nf-pptx-slides-fab' ? 'nf-pptx-slides-fab' : 'nf-office-toolbox-fab') + (item.primary ? ' ui-pill-btn-primary' : '');
      if (item.iconHtml) {
        btn.innerHTML = item.iconHtml;
      } else {
        btn.textContent = item.label || '';
      }
      const label = item.title || item.label || '';
      if (label) {
        btn.title = label;
        btn.setAttribute('aria-label', label);
      }
      if (typeof item.active === 'boolean') {
        btn.setAttribute('aria-pressed', item.active ? 'true' : 'false');
      }
      if (item.disabled) btn.disabled = true;
      btn.addEventListener('click', item.onClick);
      groupEl.appendChild(btn);
    });
  }

  function syncAskFabAvoidance() {
    const scope = pane.closest('#canvas-slide, .mf-cv-page') || document;
    const askFab = scope.querySelector('.ask-fab:not(.gate-off):not([hidden])');
    const hasVisibleAsk = !!(askFab && getComputedStyle(askFab).display !== 'none' && getComputedStyle(askFab).visibility !== 'hidden');
    fabRowRight.classList.toggle('has-ask-offset', hasVisibleAsk);
  }

  function setFabItems(leftItems, rightItems) {
    renderPillGroup(fabPillGroup, leftItems);
    renderPillGroup(fabPillGroupRight, rightItems);
    fabRowRight.hidden = fabPillGroupRight.hidden && !fabRowRight.querySelector('.project-open-split');
    syncAskFabAvoidance();
  }

  // ── External Save Auto-Refresh Polling ──
  async function checkExternalMtime() {
    if (disposed || !absPath || readOnly || document.hidden) return;
    try {
      const resp = await fetch(`/api/office/meta?path=${encodeURIComponent(absPath)}`, { credentials: 'same-origin' });
      if (!resp.ok) return;
      const data = await resp.json();
      const serverMtime = Number(data?.mtimeMs || 0);
      if (!serverMtime) return;
      if (!loadedMtimeMs) {
        loadedMtimeMs = serverMtime;
        return;
      }
      if (serverMtime > loadedMtimeMs) {
        if (!dirty) {
          loadedMtimeMs = serverMtime;
          if (onRefresh) onRefresh();
          showToast('检测到外部保存，已自动刷新');
        } else {
          pendingExternalMtime = serverMtime;
          conflictBanner.hidden = false;
        }
      }
    } catch {
      // ignore transient network errors
    }
  }

  const onVisibility = () => { if (!document.hidden) checkExternalMtime(); };
  const onFocus = () => { checkExternalMtime(); };
  if (absPath && !readOnly) {
    checkExternalMtime();
    pollTimer = setInterval(checkExternalMtime, 2500);
    document.addEventListener('visibilitychange', onVisibility);
    window.addEventListener('focus', onFocus);
  }

  function destroy() {
    disposed = true;
    clearTimeout(toastTimer);
    clearInterval(pollTimer);
    document.removeEventListener('visibilitychange', onVisibility);
    window.removeEventListener('focus', onFocus);
    if (activeMenu) {
      activeMenu.remove();
      activeMenu = null;
    }
    syncCanvasDirtyIndicator(false);
  }

  pane._officeShellCleanup = destroy;

  return {
    shellEl,
    mainEl,
    setDirty,
    isDirty: () => dirty,
    setMtime: (ms) => { loadedMtimeMs = Number(ms || 0); conflictBanner.hidden = true; },
    getMtime: () => loadedMtimeMs,
    showConflictBanner: (ms) => { pendingExternalMtime = Number(ms || 0); conflictBanner.hidden = false; },
    showToast,
    setFabItems,
    destroy
  };
}
