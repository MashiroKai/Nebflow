// WebSearch & WebFetch settings panel (Zhipu web_search + DeepSeek Search/Fetch + builtin fallback).
import { t } from '../i18n.js';
import { authHeaders } from '../flowHelpers.js';
import { setRow } from '../settingsRows.js';

function esc(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function secretLabel(name) {
  return name || '';
}

let cachedState = {
  secrets: [],
  status: null,
};

function renderSecretOptions(secrets, selectedRef, includeReuse) {
  const opts = [];
  if (includeReuse) {
    opts.push(`<option value="">${esc(t('settings.webSearchReuseKey'))}</option>`);
  } else {
    opts.push(`<option value="">${esc(t('settings.webSearchSelectKey'))}</option>`);
  }
  for (const s of secrets) {
    const name = typeof s === 'string' ? s : s?.name;
    if (!name) continue;
    const sel = selectedRef === name ? ' selected' : '';
    opts.push(`<option value="${esc(name)}"${sel}>${esc(secretLabel(name))}</option>`);
  }
  const newSel = selectedRef === '__new__' ? ' selected' : '';
  opts.push(`<option value="__new__"${newSel}>${esc(t('settings.webSearchCreateKey'))}</option>`);
  return opts.join('');
}

function statusBadgeMeta(data) {
  if (!data) return { tone: 'mut', text: t('settings.webSearchStatusBuiltin') };
  const enabled = Boolean(data.enabled);
  const sp = data.provider || 'builtin';
  const fp = data.fetchProvider || 'builtin';
  const health = data.health || { status: 'unconfigured' };

  if (!enabled || (sp === 'builtin' && fp === 'builtin')) {
    return { tone: 'mut', text: t('settings.webSearchStatusBuiltin') };
  }
  if (health.status === 'down') {
    const reason = health.reason ? ` (${String(health.reason).slice(0, 48)})` : '';
    return { tone: 'err', text: `${t('settings.webSearchStatusDown')}${reason}` };
  }
  const searchOk = sp === 'builtin' || Boolean(data.keyConfigured);
  const fetchOk = fp === 'builtin' || Boolean(data.fetchKeyConfigured) || (sp === 'deepseek' && Boolean(data.keyConfigured));
  if (!searchOk || !fetchOk) {
    return { tone: 'warn', text: t('settings.webSearchStatusMissingKey') };
  }
  const activeParts = [];
  if (sp !== 'builtin') activeParts.push(sp === 'zhipu' ? '智谱' : 'DeepSeek Search');
  if (fp !== 'builtin') activeParts.push('DeepSeek Fetch');
  return { tone: 'ok', text: `${t('settings.webSearchStatusReady')} · ${activeParts.join(' + ')}` };
}

export function webSearchSettingsHTML() {
  return `<div id="web-search-settings" class="ws-settings">
    ${setRow({
      title: t('settings.webSearchStatus'),
      control: `<span id="web-search-status-badge" class="st-badge" data-tone="mut">${esc(t('settings.webSearchStatusBuiltin'))}</span>`,
    })}
    ${setRow({
      title: t('settings.webSearchEnable'),
      control: `<button type="button" class="nb-toggle" id="web-search-enabled" role="switch" aria-checked="false" aria-label="${esc(t('settings.webSearchEnable'))}"></button>`,
    })}
    ${setRow({
      title: t('settings.webSearchProvider'),
      control: `<select id="web-search-provider" class="cfg-select set-field" aria-label="${esc(t('settings.webSearchProvider'))}">
        <option value="builtin">${esc(t('settings.webSearchProviderBuiltin'))}</option>
        <option value="zhipu">${esc(t('settings.webSearchProviderZhipu'))}</option>
        <option value="deepseek">${esc(t('settings.webSearchProviderDeepSeek'))}</option>
      </select>`,
    })}
    <div id="web-search-engine-row" hidden>
      ${setRow({
        title: t('settings.webSearchEngine'),
        control: `<select id="web-search-engine" class="cfg-select set-field" aria-label="${esc(t('settings.webSearchEngine'))}">
          <option value="search_std">search_std (¥0.01/次)</option>
          <option value="search_pro">search_pro</option>
        </select>`,
      })}
    </div>
    <div id="web-search-baseurl-row" hidden>
      ${setRow({
        title: t('settings.webSearchBaseUrl'),
        control: `<input id="web-search-baseurl" type="text" class="cfg-input set-field" placeholder="https://open.bigmodel.cn/api/paas/v4/web_search" aria-label="${esc(t('settings.webSearchBaseUrl'))}">`,
      })}
    </div>
    <div id="web-search-keyref-row" hidden>
      ${setRow({
        title: t('settings.webSearchKeyRef'),
        control: `<select id="web-search-keyref" class="cfg-select set-field" aria-label="${esc(t('settings.webSearchKeyRef'))}">${renderSecretOptions([], '', false)}</select>`,
      })}
    </div>
    <div id="web-search-newkey-row" hidden>
      ${setRow({
        title: t('settings.webSearchNewKey'),
        control: `<input id="web-search-newkey" type="password" autocomplete="off" class="cfg-input set-field" placeholder="${esc(t('settings.webSearchNewKeyPlaceholder'))}" aria-label="${esc(t('settings.webSearchNewKey'))}">`,
      })}
    </div>
    ${setRow({
      title: t('settings.webFetchProvider'),
      control: `<select id="web-fetch-provider" class="cfg-select set-field" aria-label="${esc(t('settings.webFetchProvider'))}">
        <option value="builtin">${esc(t('settings.webFetchProviderBuiltin'))}</option>
        <option value="deepseek">${esc(t('settings.webFetchProviderDeepSeek'))}</option>
      </select>`,
    })}
    <div id="web-fetch-baseurl-row" hidden>
      ${setRow({
        title: t('settings.webFetchBaseUrl'),
        control: `<input id="web-fetch-baseurl" type="text" class="cfg-input set-field" placeholder="https://api.deepseek.com/v1/tools/fetch" aria-label="${esc(t('settings.webFetchBaseUrl'))}">`,
      })}
    </div>
    <div id="web-fetch-keyref-row" hidden>
      ${setRow({
        title: t('settings.webFetchKeyRef'),
        control: `<select id="web-fetch-keyref" class="cfg-select set-field" aria-label="${esc(t('settings.webFetchKeyRef'))}">${renderSecretOptions([], '', true)}</select>`,
      })}
    </div>
    <div id="web-fetch-newkey-row" hidden>
      ${setRow({
        title: t('settings.webSearchNewKey'),
        control: `<input id="web-fetch-newkey" type="password" autocomplete="off" class="cfg-input set-field" placeholder="${esc(t('settings.webSearchNewKeyPlaceholder'))}" aria-label="${esc(t('settings.webFetchKeyRef'))}">`,
      })}
    </div>
    <div id="web-search-hint" class="set-row-hint">${esc(t('settings.webSearchHint'))}</div>
    <div class="set-actions">
      <button type="button" class="cfg-btn cfg-btn-primary set-btn" id="btn-save-web-search">${esc(t('settings.webSearchSave'))}</button>
      <button type="button" class="cfg-btn set-btn" id="btn-test-web-search">${esc(t('settings.webSearchTest'))}</button>
    </div>
    <div id="web-search-action-status" class="set-row-hint" role="status"></div>
  </div>`;
}

function syncVisibility() {
  const sp = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-provider'))?.value || 'builtin';
  const fp = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-fetch-provider'))?.value || 'builtin';
  const sk = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-keyref'))?.value || '';
  const fk = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-fetch-keyref'))?.value || '';

  const engineRow = document.getElementById('web-search-engine-row');
  const baseRow = document.getElementById('web-search-baseurl-row');
  const keyRefRow = document.getElementById('web-search-keyref-row');
  const newKeyRow = document.getElementById('web-search-newkey-row');
  const baseInput = /** @type {HTMLInputElement|null} */ (document.getElementById('web-search-baseurl'));

  if (engineRow) engineRow.hidden = sp !== 'zhipu';
  if (baseRow) baseRow.hidden = sp === 'builtin';
  if (keyRefRow) keyRefRow.hidden = sp === 'builtin';
  if (newKeyRow) newKeyRow.hidden = sp === 'builtin' || sk !== '__new__';
  if (baseInput) {
    baseInput.placeholder = sp === 'deepseek'
      ? 'https://api.deepseek.com/v1/tools/search'
      : 'https://open.bigmodel.cn/api/paas/v4/web_search';
  }

  const fBaseRow = document.getElementById('web-fetch-baseurl-row');
  const fKeyRefRow = document.getElementById('web-fetch-keyref-row');
  const fNewKeyRow = document.getElementById('web-fetch-newkey-row');
  if (fBaseRow) fBaseRow.hidden = fp !== 'deepseek';
  if (fKeyRefRow) fKeyRefRow.hidden = fp !== 'deepseek';
  if (fNewKeyRow) fNewKeyRow.hidden = fp !== 'deepseek' || fk !== '__new__';
}

function applySearchData(data, secrets) {
  cachedState = { secrets: Array.isArray(secrets) ? secrets : [], status: data };
  const badge = document.getElementById('web-search-status-badge');
  if (badge) {
    const meta = statusBadgeMeta(data);
    badge.dataset.tone = meta.tone;
    badge.textContent = meta.text;
  }

  const toggle = document.getElementById('web-search-enabled');
  const enabled = Boolean(data?.enabled);
  if (toggle) {
    toggle.classList.toggle('on', enabled);
    toggle.setAttribute('aria-checked', enabled ? 'true' : 'false');
  }

  const spEl = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-provider'));
  if (spEl) spEl.value = data?.provider || 'builtin';

  const engEl = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-engine'));
  if (engEl) engEl.value = data?.engine || 'search_std';

  const baseEl = /** @type {HTMLInputElement|null} */ (document.getElementById('web-search-baseurl'));
  if (baseEl) baseEl.value = data?.baseUrl || '';

  const skEl = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-keyref'));
  if (skEl) {
    skEl.innerHTML = renderSecretOptions(cachedState.secrets, data?.keyRef || '', false);
    if (data?.keyRef && !cachedState.secrets.some((s) => (typeof s === 'string' ? s : s?.name) === data.keyRef)) {
      const opt = document.createElement('option');
      opt.value = data.keyRef;
      opt.textContent = data.keyRef;
      opt.selected = true;
      skEl.insertBefore(opt, skEl.lastElementChild);
    }
  }

  const fpEl = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-fetch-provider'));
  if (fpEl) fpEl.value = data?.fetchProvider || 'builtin';

  const fBaseEl = /** @type {HTMLInputElement|null} */ (document.getElementById('web-fetch-baseurl'));
  if (fBaseEl) fBaseEl.value = data?.fetchBaseUrl || '';

  const fkEl = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-fetch-keyref'));
  if (fkEl) {
    fkEl.innerHTML = renderSecretOptions(cachedState.secrets, data?.fetchKeyRef || '', true);
    if (data?.fetchKeyRef && !cachedState.secrets.some((s) => (typeof s === 'string' ? s : s?.name) === data.fetchKeyRef)) {
      const opt = document.createElement('option');
      opt.value = data.fetchKeyRef;
      opt.textContent = data.fetchKeyRef;
      opt.selected = true;
      fkEl.insertBefore(opt, fkEl.lastElementChild);
    }
  }

  syncVisibility();
}

export async function loadWebSearchSettings() {
  const root = document.getElementById('web-search-settings');
  if (!root) return;
  try {
    const [searchRes, secretsRes] = await Promise.all([
      fetch('/api/config/search', { headers: authHeaders() }),
      fetch('/api/secrets', { headers: authHeaders() }),
    ]);
    const searchData = searchRes.ok ? await searchRes.json().catch(() => null) : null;
    const secretsJson = secretsRes.ok ? await secretsRes.json().catch(() => ({})) : {};
    const secrets = Array.isArray(secretsJson) ? secretsJson : (secretsJson?.secrets || []);
    if (searchData) applySearchData(searchData, secrets);
  } catch {
    // non-fatal: keep current UI state
  }
}

async function persistNewSecret(name, value) {
  const headers = { ...authHeaders(), 'Content-Type': 'application/json' };
  const res = await fetch(`/api/secrets/${encodeURIComponent(name)}`, {
    method: 'POST',
    headers,
    body: JSON.stringify({ value, description: 'WebSearch / WebFetch API key' }),
  });
  if (res.status === 409) {
    const putRes = await fetch(`/api/secrets/${encodeURIComponent(name)}`, {
      method: 'PUT',
      headers,
      body: JSON.stringify({ value }),
    });
    if (!putRes.ok) {
      const err = await putRes.json().catch(() => ({}));
      throw new Error(err.error || `HTTP ${putRes.status}`);
    }
    return name;
  }
  if (!res.ok) {
    const err = await res.json().catch(() => ({}));
    throw new Error(err.error || `HTTP ${res.status}`);
  }
  return name;
}

async function handleSave() {
  const btn = /** @type {HTMLButtonElement|null} */ (document.getElementById('btn-save-web-search'));
  const statusEl = document.getElementById('web-search-action-status');
  const toggle = document.getElementById('web-search-enabled');
  const enabled = toggle?.classList.contains('on') || false;
  const sp = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-provider'))?.value || 'builtin';
  const engine = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-engine'))?.value || 'search_std';
  const baseUrl = /** @type {HTMLInputElement|null} */ (document.getElementById('web-search-baseurl'))?.value.trim() || '';
  let keyRef = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-search-keyref'))?.value || '';
  const newKey = /** @type {HTMLInputElement|null} */ (document.getElementById('web-search-newkey'))?.value.trim() || '';

  const fp = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-fetch-provider'))?.value || 'builtin';
  const fetchBaseUrl = /** @type {HTMLInputElement|null} */ (document.getElementById('web-fetch-baseurl'))?.value.trim() || '';
  let fetchKeyRef = /** @type {HTMLSelectElement|null} */ (document.getElementById('web-fetch-keyref'))?.value || '';
  const newFetchKey = /** @type {HTMLInputElement|null} */ (document.getElementById('web-fetch-newkey'))?.value.trim() || '';

  if (btn) btn.disabled = true;
  if (statusEl) statusEl.textContent = t('settings.webSearchSaving');

  try {
    if (sp !== 'builtin' && keyRef === '__new__') {
      if (!newKey) throw new Error(t('settings.webSearchKeyRequired'));
      keyRef = await persistNewSecret(`search-${sp}-key`, newKey);
    }
    if (fp === 'deepseek' && fetchKeyRef === '__new__') {
      if (!newFetchKey) throw new Error(t('settings.webSearchKeyRequired'));
      fetchKeyRef = await persistNewSecret('fetch-deepseek-key', newFetchKey);
    }

    const payload = {
      enabled,
      provider: sp,
      engine: sp === 'zhipu' ? engine : null,
      baseUrl: sp !== 'builtin' && baseUrl ? baseUrl : null,
      keyRef: sp !== 'builtin' && keyRef ? keyRef : null,
      fetchProvider: fp,
      fetchBaseUrl: fp === 'deepseek' && fetchBaseUrl ? fetchBaseUrl : null,
      fetchKeyRef: fp === 'deepseek' && fetchKeyRef ? fetchKeyRef : null,
    };

    const res = await fetch('/api/config/search', {
      method: 'PUT',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || `HTTP ${res.status}`);

    const newKeyInput = /** @type {HTMLInputElement|null} */ (document.getElementById('web-search-newkey'));
    const newFetchKeyInput = /** @type {HTMLInputElement|null} */ (document.getElementById('web-fetch-newkey'));
    if (newKeyInput) newKeyInput.value = '';
    if (newFetchKeyInput) newFetchKeyInput.value = '';

    await loadWebSearchSettings();
    if (statusEl) statusEl.textContent = t('settings.webSearchSaved');
    window.__showToast?.(t('settings.webSearchSaved'), 'success');
  } catch (err) {
    const msg = err instanceof Error ? err.message : String(err);
    if (statusEl) statusEl.textContent = `${t('settings.webSearchSaveFailed')}: ${msg}`;
    window.__showToast?.(msg, 'error');
  } finally {
    if (btn) btn.disabled = false;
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
    if (body.ok) {
      if (statusEl) statusEl.textContent = body.message || t('settings.webSearchTestOk');
    } else {
      if (statusEl) statusEl.textContent = body.error || t('settings.webSearchTestFail');
    }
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
      const toggle = target.closest('#web-search-enabled');
      if (toggle) {
        const next = !toggle.classList.contains('on');
        toggle.classList.toggle('on', next);
        toggle.setAttribute('aria-checked', next ? 'true' : 'false');
        return;
      }
      if (target.closest('#btn-save-web-search')) {
        void handleSave();
        return;
      }
      if (target.closest('#btn-test-web-search')) {
        void handleTest();
      }
    });
    document.addEventListener('change', (event) => {
      const target = event.target;
      if (!(target instanceof Element)) return;
      if (target.matches('#web-search-provider, #web-search-keyref, #web-fetch-provider, #web-fetch-keyref')) {
        syncVisibility();
      }
    });
  }
  void loadWebSearchSettings();
}
