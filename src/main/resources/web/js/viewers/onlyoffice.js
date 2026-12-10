// viewers/onlyoffice.js — Local OnlyOffice Document Server integration + setup guide.

import { escapeHtml } from './shared.js';
import { mintTickets } from '../nfTicket.js';
import { createIconsIn } from '../utils.js';

let _editorSeq = 0;
let _statusCache = /** @type {{ at: number, data: any }|null} */ (null);
const STATUS_CACHE_TTL_MS = 5000;
const _scriptPromises = new Map();

export function currentThemeMode() {
  const explicit = document.documentElement.getAttribute('data-theme');
  if (explicit === 'dark' || explicit === 'light') return explicit;
  if (typeof window.matchMedia === 'function' && window.matchMedia('(prefers-color-scheme: dark)').matches) {
    return 'dark';
  }
  return 'light';
}

export async function getOnlyOfficeStatus(forceRefresh = false) {
  const now = Date.now();
  if (!forceRefresh && _statusCache && (now - _statusCache.at) < STATUS_CACHE_TTL_MS) {
    return _statusCache.data;
  }
  try {
    const resp = await fetch('/api/nf-office/onlyoffice/status', {
      signal: AbortSignal.timeout(2500),
      cache: 'no-store',
    });
    if (!resp.ok) {
      const data = { available: false, reason: `http-${resp.status}`, url: 'http://127.0.0.1:8080' };
      _statusCache = { at: now, data };
      return data;
    }
    const data = await resp.json();
    _statusCache = { at: now, data };
    return data;
  } catch (e) {
    const data = { available: false, reason: String(e && e.message || 'unreachable'), url: 'http://127.0.0.1:8080' };
    _statusCache = { at: now, data };
    return data;
  }
}

function loadDocsApi(apiScriptUrl) {
  const w = /** @type {any} */ (window);
  if (w.DocsAPI && typeof w.DocsAPI.DocEditor === 'function') {
    return Promise.resolve(w.DocsAPI);
  }
  if (_scriptPromises.has(apiScriptUrl)) {
    return _scriptPromises.get(apiScriptUrl);
  }
  const p = new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = apiScriptUrl;
    script.async = true;
    const timer = setTimeout(() => {
      _scriptPromises.delete(apiScriptUrl);
      script.remove();
      reject(new Error('OnlyOffice api.js load timeout'));
    }, 8000);
    script.onload = () => {
      clearTimeout(timer);
      if (w.DocsAPI && typeof w.DocsAPI.DocEditor === 'function') {
        resolve(w.DocsAPI);
      } else {
        _scriptPromises.delete(apiScriptUrl);
        reject(new Error('DocsAPI.DocEditor not found after loading api.js'));
      }
    };
    script.onerror = () => {
      clearTimeout(timer);
      _scriptPromises.delete(apiScriptUrl);
      script.remove();
      reject(new Error('Failed to load OnlyOffice api.js'));
    };
    document.head.appendChild(script);
  });
  _scriptPromises.set(apiScriptUrl, p);
  return p;
}

export function disposeOnlyOffice(pane) {
  if (!pane) return;
  const slot = /** @type {any} */ (pane);
  if (typeof slot._officeToolboxCleanup === 'function') {
    const cleanTb = slot._officeToolboxCleanup;
    slot._officeToolboxCleanup = null;
    try { cleanTb(); } catch (_) { /* ignore */ }
  }
  if (typeof slot._onlyOfficeDispose === 'function') {
    const fn = slot._onlyOfficeDispose;
    slot._onlyOfficeDispose = null;
    try { fn(); } catch (_) { /* ignore */ }
  }
}

/**
 * Attempt to mount local OnlyOffice DocEditor into `pane`.
 * Returns `{ mounted: true, status }` on success, or `{ mounted: false, status, error? }`
 * so callers can gracefully fall back to local read-only preview.
 * @param {HTMLElement} pane
 * @param {{ absPath?: string, fileName?: string, size?: number, objectUrl?: string, readOnly?: boolean, onRemount?: (oo: any) => void }} ctx
 */
export async function tryOnlyOfficeEditor(pane, ctx) {
  const { absPath, fileName, objectUrl, readOnly } = ctx;
  if (!absPath || objectUrl || readOnly) {
    return { mounted: false, status: { available: false, reason: 'local-only' } };
  }

  const status = await getOnlyOfficeStatus(false);
  if (!pane.isConnected) return { mounted: false, status };
  if (!status || !status.available) {
    return { mounted: false, status: status || { available: false, reason: 'unreachable' } };
  }

  let ticket = '';
  try {
    const map = await mintTickets([absPath]);
    ticket = map.get(absPath) || '';
  } catch (_) { /* ignore */ }
  if (!ticket || !pane.isConnected) {
    return { mounted: false, status, error: 'no-ticket' };
  }

  let cfgPayload;
  try {
    const theme = currentThemeMode();
    const cfgUrl = `/api/nf-office/onlyoffice/config?path=${encodeURIComponent(absPath)}&ticket=${encodeURIComponent(ticket)}&theme=${encodeURIComponent(theme)}`;
    const resp = await fetch(cfgUrl, { signal: AbortSignal.timeout(5000), cache: 'no-store' });
    if (!resp.ok) {
      return { mounted: false, status, error: `config-http-${resp.status}` };
    }
    cfgPayload = await resp.json();
  } catch (e) {
    return { mounted: false, status, error: String(e && e.message || e) };
  }
  if (!pane.isConnected) return { mounted: false, status };

  let DocsAPI;
  try {
    DocsAPI = await loadDocsApi(cfgPayload.apiScriptUrl || status.apiScriptUrl);
  } catch (e) {
    return { mounted: false, status, error: String(e && e.message || e) };
  }
  if (!pane.isConnected) return { mounted: false, status };

  disposeOnlyOffice(pane);
  pane.classList.remove('scrollable', 'canvas-viewer-safe-bottom');
  pane.classList.add('canvas-viewer-safe-top');
  pane.innerHTML = '';

  const theme = currentThemeMode();
  const shell = document.createElement('div');
  shell.className = 'nf-onlyoffice-shell';
  shell.dataset.ooTheme = theme;

  const editorId = `nf-onlyoffice-editor-${++_editorSeq}`;
  const host = document.createElement('div');
  host.id = editorId;
  host.className = 'nf-onlyoffice-host';
  shell.appendChild(host);
  pane.appendChild(shell);

  let isDirty = false;
  let editor = null;
  let attachedToolbox = null;
  const config = {
    ...(cfgPayload.config || {}),
    events: {
      onDocumentReady: () => {
        if (!pane.isConnected) return;
        const diag = /** @type {any} */ (pane)._onlyOfficeDiag;
        if (diag) diag.ready = true;
      },
      onDocumentStateChange: (/** @type {any} */ ev) => {
        isDirty = !!(ev && ev.data);
        if (attachedToolbox && typeof attachedToolbox.setDirty === 'function') {
          attachedToolbox.setDirty(isDirty);
        }
      },
      onError: (/** @type {any} */ ev) => {
        console.warn('OnlyOffice editor error:', ev);
      },
    },
  };

  try {
    editor = new DocsAPI.DocEditor(editorId, config);
  } catch (e) {
    shell.remove();
    return { mounted: false, status, error: String(e && e.message || e) };
  }

  let currentAppliedTheme = theme;
  const themeObserver = new MutationObserver(() => {
    if (!pane.isConnected) return;
    const nextTheme = currentThemeMode();
    if (nextTheme === currentAppliedTheme) return;
    currentAppliedTheme = nextTheme;
    shell.dataset.ooTheme = nextTheme;
    const diag = /** @type {any} */ (pane)._onlyOfficeDiag;
    if (diag) diag.theme = nextTheme;
    // Re-mount with updated uiTheme only when document has no unsaved edits
    if (!isDirty) {
      void tryOnlyOfficeEditor(pane, ctx).then((remounted) => {
        if (remounted && remounted.mounted && typeof ctx.onRemount === 'function') {
          ctx.onRemount(remounted);
        }
      });
    }
  });
  themeObserver.observe(document.documentElement, {
    attributes: true,
    attributeFilter: ['data-theme'],
  });

  /** @type {any} */ (pane)._onlyOfficeDiag = {
    mode: 'onlyoffice',
    url: status.url,
    fileName: fileName || '',
    theme,
    ready: false,
    editorId,
  };

  /** @type {any} */ (pane)._onlyOfficeDispose = () => {
    try { themeObserver.disconnect(); } catch (_) { /* ignore */ }
    if (editor && typeof editor.destroyEditor === 'function') {
      try { editor.destroyEditor(); } catch (_) { /* ignore */ }
    }
    editor = null;
  };

  return {
    mounted: true,
    status,
    controller: {
      isDirty: () => isDirty,
      setToolbox: (tb) => { attachedToolbox = tb; },
      triggerSave: async () => {
        if (editor && typeof editor.processSaveResult === 'function') {
          try { editor.processSaveResult(true); return true; } catch (_) { /* ignore */ }
        }
        return false;
      },
    },
  };
}

/**
 * Render a lightweight, non-intrusive OnlyOffice setup guide modal.
 * @param {any} status
 * @param {() => void} [onRetry]
 */
export function openOnlyOfficeSetupGuide(status, onRetry) {
  const existing = document.querySelector('.nf-oo-guide-backdrop');
  if (existing) existing.remove();

  const url = (status && status.url) || 'http://127.0.0.1:8080';
  const reason = (status && status.reason) || 'unreachable';
  const composeCmd = 'docker compose -f deploy/onlyoffice/docker-compose.yml up -d';
  const cfgSnippet = JSON.stringify({
    onlyoffice: {
      url,
      jwtSecret: 'change-me-if-jwt-enabled',
    },
  }, null, 2);

  const backdrop = document.createElement('div');
  backdrop.className = 'nf-oo-guide-backdrop';
  backdrop.setAttribute('role', 'dialog');
  backdrop.setAttribute('aria-modal', 'true');
  backdrop.setAttribute('aria-label', 'OnlyOffice Local Editor Setup');

  backdrop.innerHTML = `
    <div class="nf-oo-guide-card">
      <div class="nf-oo-guide-head">
        <div class="nf-oo-guide-title">
          <i data-lucide="file-edit"></i>
          <span>本地 OnlyOffice 全功能编辑</span>
        </div>
        <button type="button" class="nf-oo-guide-close" aria-label="Close">
          <i data-lucide="x"></i>
        </button>
      </div>
      <div class="nf-oo-guide-body">
        <div class="nf-oo-guide-status">
          当前状态：<strong>未连接</strong>（探测地址 <code>${escapeHtml(url)}</code>，原因：<code>${escapeHtml(reason)}</code>）。当前已自动降级为本地只读预览。
        </div>
        <div class="nf-oo-guide-step">
          <div class="nf-oo-guide-step-title">1. 启动本地 OnlyOffice Document Server（Docker Desktop）</div>
          <div class="nf-oo-guide-code-wrap">
            <pre class="nf-oo-guide-code">${escapeHtml(composeCmd)}</pre>
            <button type="button" class="nf-oo-copy-btn" data-copy="${escapeHtml(composeCmd)}">复制</button>
          </div>
        </div>
        <div class="nf-oo-guide-step">
          <div class="nf-oo-guide-step-title">2. 在数据根 <code>nebflow.json</code> 放行本地地址（可选）</div>
          <div class="nf-oo-guide-code-wrap">
            <pre class="nf-oo-guide-code">${escapeHtml(cfgSnippet)}</pre>
            <button type="button" class="nf-oo-copy-btn" data-copy="${escapeHtml(cfgSnippet)}">复制</button>
          </div>
        </div>
        <div class="nf-oo-guide-note">
          详细说明与 Linux <code>host.docker.internal</code> 配置见仓内 <code>deploy/onlyoffice/README.md</code>。
        </div>
      </div>
      <div class="nf-oo-guide-foot">
        <button type="button" class="nf-oo-btn nf-oo-btn-secondary nf-oo-dismiss-btn">保持只读预览</button>
        <button type="button" class="nf-oo-btn nf-oo-btn-primary nf-oo-recheck-btn">重新检测并启用编辑</button>
      </div>
    </div>
  `;

  const close = () => {
    document.removeEventListener('keydown', onKeyDown);
    backdrop.remove();
  };
  const onKeyDown = (/** @type {KeyboardEvent} */ e) => {
    if (e.key === 'Escape') close();
  };
  document.addEventListener('keydown', onKeyDown);

  backdrop.addEventListener('click', (e) => {
    if (e.target === backdrop) close();
  });
  backdrop.querySelector('.nf-oo-guide-close')?.addEventListener('click', close);
  backdrop.querySelector('.nf-oo-dismiss-btn')?.addEventListener('click', close);

  backdrop.querySelectorAll('.nf-oo-copy-btn').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const text = btn.getAttribute('data-copy') || '';
      try {
        await navigator.clipboard.writeText(text);
        const orig = btn.textContent;
        btn.textContent = '已复制';
        setTimeout(() => { btn.textContent = orig || '复制'; }, 1500);
      } catch (_) { /* ignore */ }
    });
  });

  const recheckBtn = /** @type {HTMLButtonElement|null} */ (backdrop.querySelector('.nf-oo-recheck-btn'));
  recheckBtn?.addEventListener('click', async () => {
    recheckBtn.disabled = true;
    recheckBtn.textContent = '检测中...';
    const nextStatus = await getOnlyOfficeStatus(true);
    if (nextStatus && nextStatus.available) {
      close();
      if (typeof onRetry === 'function') onRetry();
    } else {
      recheckBtn.disabled = false;
      recheckBtn.textContent = '仍未检测到，点击重试';
      const statusEl = backdrop.querySelector('.nf-oo-guide-status');
      if (statusEl) {
        statusEl.innerHTML = `当前状态：<strong>未连接</strong>（探测地址 <code>${escapeHtml(nextStatus?.url || url)}</code>，原因：<code>${escapeHtml(nextStatus?.reason || 'unreachable')}</code>）。`;
      }
    }
  });

  document.body.appendChild(backdrop);
  createIconsIn(backdrop);
}
