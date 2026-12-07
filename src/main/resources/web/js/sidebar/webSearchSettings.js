// WebSearch & WebFetch settings panel — reuses model provider card + modal design.
import { t } from '../i18n.js';
import { authHeaders } from '../flowHelpers.js';
import { setRow } from '../settingsRows.js';
import { providerCardHTML, addProviderButtonHTML, bindCardRemove, bindCardSelect } from '../cfgProviderCard.js';
import { showProviderForm } from './providersUi.js';
import { testResultsBlockHTML, paintTestingLine, paintTestResultLine } from './modelTestButton.js';

function esc(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

let currentState = {
  activeProvider: 'builtin',
  providers: {},
  health: { status: 'unconfigured' },
};

const VENDOR_ORDER = ['zhipu', 'deepseek', 'kimi', 'openai', 'anthropic', 'minimax'];
const VENDOR_META = {
  zhipu: { label: '智谱', typeKey: 'settings.webSearchTypeZhipu', capKey: 'settings.webSearchCapZhipu' },
  deepseek: { label: 'DeepSeek', typeKey: 'settings.webSearchTypeDeepSeek', capKey: 'settings.webSearchCapDeepSeek' },
  kimi: { label: 'Kimi', typeKey: 'settings.webSearchTypeKimi', capKey: 'settings.webSearchCapKimi' },
  openai: { label: 'OpenAI', typeKey: 'settings.webSearchTypeOpenAi', capKey: 'settings.webSearchCapOpenAi' },
  anthropic: { label: 'Claude', typeKey: 'settings.webSearchTypeAnthropic', capKey: 'settings.webSearchCapAnthropic' },
  minimax: { label: 'MiniMax', typeKey: 'settings.webSearchTypeMiniMax', capKey: 'settings.webSearchCapMiniMax' },
};

function normalizeVendor(type) {
  const raw = String(type || '').trim().toLowerCase();
  if (raw === 'claude') return 'anthropic';
  if (raw === 'moonshot') return 'kimi';
  return VENDOR_META[raw] ? raw : 'zhipu';
}

function typeDisplayName(type) {
  return VENDOR_META[normalizeVendor(type)].label;
}

function capTextFor(type) {
  return t(VENDOR_META[normalizeVendor(type)].capKey);
}

function nextDefaultProviderName(tpe) {
  const provs = currentState.providers || {};
  if (!provs[tpe]) return tpe;
  let idx = 2;
  while (provs[`${tpe}-${idx}`]) idx += 1;
  return `${tpe}-${idx}`;
}

function statusBadgeMeta(data) {
  const active = data?.activeProvider || 'builtin';
  const provs = data?.providers || {};
  const health = data?.health || { status: 'unconfigured' };

  if (active === 'builtin' || !provs[active]) {
    if (data?.enabled && data?.provider && data.provider !== 'builtin') {
      return {
        tone: 'ok',
        text: `${t('settings.webSearchStatusReady')} · ${typeDisplayName(data.provider)}`,
      };
    }
    return { tone: 'mut', text: t('settings.webSearchStatusBuiltin') };
  }
  if (health.status === 'down') {
    const reason = health.reason ? ` (${String(health.reason).slice(0, 48)})` : '';
    return { tone: 'err', text: `${t('settings.webSearchStatusDown')}${reason}` };
  }
  const entry = provs[active];
  if (!entry.keyConfigured) {
    return { tone: 'warn', text: t('settings.webSearchStatusMissingKey') };
  }
  return { tone: 'ok', text: `${t('settings.webSearchStatusReady')} · ${active}（${capTextFor(entry.type)}）` };
}

export function webSearchSettingsHTML() {
  return `<div id="web-search-settings" class="ws-settings">
    ${setRow({
      title: t('settings.webSearchActive'),
      control: `<select id="web-search-active" class="cfg-select set-field" aria-label="${esc(t('settings.webSearchActive'))}">
        <option value="builtin">${esc(t('settings.webSearchProviderBuiltin'))}</option>
      </select>`,
    })}
    ${setRow({
      title: t('settings.webSearchStatus'),
      control: `<span id="web-search-status-badge" class="st-badge" data-tone="mut">${esc(t('settings.webSearchStatusBuiltin'))}</span>`,
    })}
    <div id="web-search-provider-list" class="cfg-provider-list"></div>
    <div class="set-actions">
      ${addProviderButtonHTML({ id: 'btn-add-web-search-provider', face: 'websearch' })}
    </div>
    <div id="web-search-action-status" class="set-row-hint" role="status"></div>
  </div>`;
}

function renderActiveSelect(active, provs) {
  const sel = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-active'));
  if (!sel) return;
  const opts = [`<option value="builtin">${esc(t('settings.webSearchProviderBuiltin'))}</option>`];
  for (const [name, p] of Object.entries(provs || {})) {
    const label = `${name} (${typeDisplayName(p?.type)})`;
    opts.push(`<option value="${esc(name)}">${esc(label)}</option>`);
  }
  sel.innerHTML = opts.join('');
  sel.value = active && provs?.[active] ? active : 'builtin';
}

function renderProviderCards(active, provs) {
  const list = document.getElementById('web-search-provider-list');
  if (!list) return;
  const entries = Object.entries(provs || {});
  if (entries.length === 0) {
    list.innerHTML = `<div class="set-row-hint">${esc(t('settings.webSearchEmptyList'))}</div>`;
    return;
  }
  list.innerHTML = entries.map(([name, p]) => {
    const tpe = normalizeVendor(p?.type);
    const keyBadge = p?.keyConfigured
      ? `<span class="cfg-card-badge">${esc(t('settings.webSearchKeyOk'))}</span>`
      : `<span class="cfg-card-badge">${esc(t('settings.webSearchKeyMissing'))}</span>`;
    return providerCardHTML({
      name,
      face: 'websearch',
      protocolBadge: typeDisplayName(tpe),
      metaExtra: `${keyBadge}<span class="cfg-card-sub">${esc(capTextFor(tpe))}</span>`,
      models: [],
      active: name === active,
    });
  }).join('');

  bindCardSelect(list, (name) => openWebSearchProviderModal(name));
  bindCardRemove(list, (name) => {
    void removeProvider(name);
  });
}

function applySearchData(data) {
  currentState = {
    activeProvider: data?.activeProvider || 'builtin',
    providers: data?.providers || {},
    health: data?.health || { status: 'unconfigured' },
  };
  renderActiveSelect(currentState.activeProvider, currentState.providers);
  renderProviderCards(currentState.activeProvider, currentState.providers);
  const badge = document.getElementById('web-search-status-badge');
  if (badge) {
    const meta = statusBadgeMeta(data);
    badge.dataset.tone = meta.tone;
    badge.textContent = meta.text;
  }
}

export async function loadWebSearchSettings() {
  const root = document.getElementById('web-search-settings');
  if (!root) return;
  try {
    const res = await fetch('/api/config/search', { headers: authHeaders(), cache: 'no-store' });
    if (!res.ok) return;
    const data = await res.json().catch(() => null);
    if (data) applySearchData(data);
  } catch {
    // non-fatal
  }
}

async function putSearch(payload) {
  const res = await fetch('/api/config/search', {
    method: 'PUT',
    headers: { ...authHeaders(), 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(body.error || `HTTP ${res.status}`);
  await loadWebSearchSettings();
}

async function removeProvider(name) {
  const statusEl = document.getElementById('web-search-action-status');
  try {
    const payload = {
      providers: { [name]: null },
      ...(currentState.activeProvider === name ? { activeProvider: 'builtin' } : {}),
    };
    await putSearch(payload);
    if (statusEl) statusEl.textContent = t('settings.webSearchSaved');
    window.__showToast?.(t('settings.webSearchSaved'), 'success');
  } catch (err) {
    const msg = err instanceof Error ? err.message : String(err);
    if (statusEl) statusEl.textContent = `${t('settings.webSearchSaveFailed')}: ${msg}`;
    window.__showToast?.(msg, 'error');
  }
}

function openWebSearchProviderModal(existingName = null) {
  const isEdit = Boolean(existingName && currentState.providers?.[existingName]);
  const existing = isEdit ? currentState.providers[existingName] : null;
  const keyConfigured = Boolean(existing?.keyConfigured);

  const vendorOptions = VENDOR_ORDER.map((v) => ({
    value: v,
    label: t(VENDOR_META[v].typeKey),
  }));

  showProviderForm({
    title: isEdit
      ? t('settings.webSearchEditTitle', { name: existingName })
      : t('settings.webSearchAddTitle'),
    fields: [
      {
        key: 'type',
        label: t('settings.webSearchModalType'),
        type: 'select',
        value: normalizeVendor(existing?.type || 'zhipu'),
        options: vendorOptions,
      },
      {
        key: 'apiKey',
        label: 'API Key',
        password: true,
        value: '',
        placeholder: keyConfigured
          ? t('settings.cfgCard.keyReentryPlaceholder')
          : t('settings.cfgCard.keyPlaceholder'),
      },
      {
        key: 'name',
        label: t('settings.webSearchModalName'),
        value: existingName || '',
        placeholder: t('settings.webSearchModalNamePlaceholder'),
        disabled: isEdit,
      },
    ],
    extraActionsHTML: `<button type="button" class="cfg-btn" id="btn-test-web-search">${esc(t('settings.webSearchTest'))}</button>`,
    bindExtra(overlay) {
      if (isEdit && keyConfigured) {
        const keyInput = overlay.querySelector('input[data-field="apiKey"]');
        if (keyInput instanceof HTMLInputElement) {
          keyInput.dataset.revealEndpoint = `/api/config/search/keys/${encodeURIComponent(existingName)}`;
        }
      }
      const modalBody = overlay.querySelector('.cfg-modal-body');
      if (modalBody) modalBody.insertAdjacentHTML('beforeend', testResultsBlockHTML());
      const testBtn = /** @type {HTMLButtonElement|null} */ (overlay.querySelector('#btn-test-web-search'));
      const resultsEl = /** @type {HTMLElement|null} */ (overlay.querySelector('[data-role="test-results"]'));
      if (testBtn && resultsEl) {
        testBtn.addEventListener('click', () => {
          void handleModalTest(overlay, testBtn, resultsEl, isEdit ? existingName : '');
        });
      }
    },
    async onConfirm(values) {
      const tpe = normalizeVendor(values.type || 'zhipu');
      const rawName = String(isEdit ? existingName : values.name || '').trim();
      const name = isEdit ? rawName : (rawName || nextDefaultProviderName(tpe));
      if (!name || name === 'builtin') {
        window.__showToast?.(t('settings.webSearchNameRequired'), 'error');
        return false;
      }
      const apiKey = String(values.apiKey || '').trim();
      if (!isEdit && !apiKey) {
        window.__showToast?.(t('settings.webSearchKeyRequired'), 'error');
        return false;
      }
      const entry = {
        type: tpe,
        apiKey: apiKey || '***',
      };
      const shouldActivate = !isEdit && (currentState.activeProvider === 'builtin' || !currentState.activeProvider);
      try {
        await putSearch({
          providers: { [name]: entry },
          ...(shouldActivate ? { activeProvider: name } : {}),
        });
        const statusEl = document.getElementById('web-search-action-status');
        if (statusEl) statusEl.textContent = t('settings.webSearchSaved');
        window.__showToast?.(t('settings.webSearchSaved'), 'success');
        return true;
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        window.__showToast?.(msg, 'error');
        return false;
      }
    },
  });
}

async function handleActiveChange(value) {
  const statusEl = document.getElementById('web-search-action-status');
  try {
    await putSearch({ activeProvider: value || 'builtin' });
    if (statusEl) statusEl.textContent = t('settings.webSearchSaved');
    window.__showToast?.(t('settings.webSearchSaved'), 'success');
  } catch (err) {
    const msg = err instanceof Error ? err.message : String(err);
    if (statusEl) statusEl.textContent = `${t('settings.webSearchSaveFailed')}: ${msg}`;
    window.__showToast?.(msg, 'error');
  }
}

async function handleModalTest(overlay, btn, resultsEl, fixedName) {
  const fieldVal = (key) => /** @type {HTMLInputElement|HTMLSelectElement|null} */ (overlay.querySelector(`[data-field="${key}"]`))?.value?.trim() || '';
  const type = normalizeVendor(fieldVal('type') || 'zhipu');
  const name = fixedName || fieldVal('name');
  const apiKey = fieldVal('apiKey');
  if (!fixedName && !apiKey) {
    window.__showToast?.(t('settings.webSearchKeyRequired'), 'error');
    return;
  }
  const labelKey = name || type;
  const started = Date.now();
  btn.disabled = true;
  paintTestingLine(resultsEl, labelKey);
  try {
    const payload = {
      ...(name ? { provider: name } : {}),
      type,
      ...(apiKey ? { apiKey } : {}),
    };
    const res = await fetch('/api/config/search/test', {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
    const body = await res.json().catch(() => ({}));
    const latencyMs = Date.now() - started;
    if (!res.ok) throw new Error(body.error || `HTTP ${res.status}`);
    const ok = Boolean(body.ok);
    paintTestResultLine(resultsEl, labelKey, {
      ok,
      latencyMs,
      error: body.error || t('settings.webSearchTestFail'),
    });
    if (ok && body.message) {
      const textEl = resultsEl.querySelector('.cfg-test-result-line.ok .cfg-test-line-text');
      if (textEl) {
        const msg = String(body.message).startsWith(`${labelKey} `)
          ? String(body.message).slice(labelKey.length + 1)
          : String(body.message);
        textEl.textContent = `${msg} · ${latencyMs}ms`;
      }
    }
  } catch (err) {
    paintTestResultLine(resultsEl, labelKey, {
      ok: false,
      error: err instanceof Error ? err.message : String(err),
    });
  } finally {
    btn.disabled = false;
  }
}

export function initWebSearchSettings() {
  if (document.documentElement.dataset.webSearchBound !== '1') {
    document.documentElement.dataset.webSearchBound = '1';
    document.addEventListener('click', (event) => {
      const target = event.target;
      if (!(target instanceof Element)) return;
      if (target.closest('#btn-add-web-search-provider')) {
        openWebSearchProviderModal(null);
      }
    });
    document.addEventListener('change', (event) => {
      const target = event.target;
      if (!(target instanceof HTMLSelectElement)) return;
      if (target.id === 'web-search-active') {
        void handleActiveChange(target.value);
      }
    });
  }
  void loadWebSearchSettings();
}
