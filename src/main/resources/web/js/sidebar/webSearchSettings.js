// WebSearch & WebFetch settings panel — reuses model provider card + modal design.
import { t } from '../i18n.js';
import { authHeaders } from '../flowHelpers.js';
import { setRow } from '../settingsRows.js';
import { providerCardHTML, addProviderButtonHTML, bindCardRemove, bindCardSelect } from '../cfgProviderCard.js';
import { showProviderForm } from './providersUi.js';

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

function typeDisplayName(type) {
  return type === 'deepseek' ? 'DeepSeek' : '智谱';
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
  const capText = entry.type === 'deepseek'
    ? t('settings.webSearchCapDeepSeek')
    : t('settings.webSearchCapZhipu');
  return { tone: 'ok', text: `${t('settings.webSearchStatusReady')} · ${active}（${capText}）` };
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
      <button type="button" class="cfg-btn set-btn set-btn-block" id="btn-test-web-search">${esc(t('settings.webSearchTest'))}</button>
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
    const tpe = p?.type === 'deepseek' ? 'deepseek' : 'zhipu';
    const keyBadge = p?.keyConfigured
      ? `<span class="cfg-card-badge">${esc(t('settings.webSearchKeyOk'))}</span>`
      : `<span class="cfg-card-badge">${esc(t('settings.webSearchKeyMissing'))}</span>`;
    const ep = p?.baseUrl ? esc(p.baseUrl) : esc(t('settings.cfgCard.endpointDefault'));
    return providerCardHTML({
      name,
      face: 'websearch',
      protocolBadge: typeDisplayName(tpe),
      metaExtra: `${keyBadge}<span class="cfg-card-sub">${ep}</span>`,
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

  showProviderForm({
    title: isEdit
      ? t('settings.webSearchEditTitle', { name: existingName })
      : t('settings.webSearchAddTitle'),
    fields: [
      {
        key: 'name',
        label: t('settings.webSearchModalName'),
        value: existingName || 'zhipu',
        placeholder: 'zhipu / deepseek',
        disabled: isEdit,
      },
      {
        key: 'type',
        label: t('settings.webSearchModalType'),
        type: 'select',
        value: existing?.type || 'zhipu',
        options: [
          { value: 'zhipu', label: t('settings.webSearchTypeZhipu') },
          { value: 'deepseek', label: t('settings.webSearchTypeDeepSeek') },
        ],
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
        key: 'baseUrl',
        label: t('settings.webSearchModalBaseUrl'),
        value: existing?.baseUrl || '',
        placeholder: t('settings.webSearchModalBaseUrlPlaceholder'),
      },
    ],
    bindExtra(overlay) {
      if (isEdit && keyConfigured) {
        const keyInput = overlay.querySelector('input[data-field="apiKey"]');
        if (keyInput instanceof HTMLInputElement) {
          keyInput.dataset.revealEndpoint = `/api/config/search/keys/${encodeURIComponent(existingName)}`;
        }
      }
      if (!isEdit) {
        const nameInput = overlay.querySelector('input[data-field="name"]');
        const typeSelect = overlay.querySelector('select[data-field="type"]');
        if (nameInput instanceof HTMLInputElement && typeSelect instanceof HTMLSelectElement) {
          typeSelect.addEventListener('change', () => {
            if (nameInput.value === 'zhipu' || nameInput.value === 'deepseek' || !nameInput.value.trim()) {
              nameInput.value = typeSelect.value;
            }
          });
        }
      }
    },
    async onConfirm(values) {
      const name = String(isEdit ? existingName : values.name || '').trim();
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
        type: values.type || 'zhipu',
        apiKey: apiKey || '***',
        ...(String(values.baseUrl || '').trim() ? { baseUrl: String(values.baseUrl).trim() } : {}),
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

async function handleTest() {
  const btn = /** @type {HTMLButtonElement|null} */ (document.getElementById('btn-test-web-search'));
  const statusEl = document.getElementById('web-search-action-status');
  if (btn) btn.disabled = true;
  if (statusEl) statusEl.textContent = t('settings.webSearchTesting');
  try {
    const res = await fetch('/api/config/search/test', {
      method: 'POST',
      headers: authHeaders(),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || `HTTP ${res.status}`);
    if (statusEl) statusEl.textContent = body.ok ? (body.message || t('settings.webSearchTestOk')) : (body.error || t('settings.webSearchTestFail'));
    await loadWebSearchSettings();
  } catch (err) {
    if (statusEl) statusEl.textContent = `${t('settings.webSearchTestFail')}: ${err instanceof Error ? err.message : String(err)}`;
  } finally {
    if (btn) btn.disabled = false;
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
        return;
      }
      if (target.closest('#btn-test-web-search')) {
        void handleTest();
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
