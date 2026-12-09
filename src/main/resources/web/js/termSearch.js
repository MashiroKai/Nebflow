// termSearch.js — dual-end term index search, tag filter, detail & reference navigation.
// Desktop (>= 768px): centered solid opaque modal card (list + detail split).
// Mobile (<= 767px): full-screen page navigation (list -> detail) with zero horizontal overflow.

import { authHeaders } from './flowHelpers.js';
import { t } from './i18n.js';
import { checkWikiSource, isMobileTermViewport } from './termTip.js';
import { createUiCloseButton } from './uiKit.js';

const CACHE_TTL_MS = 300000;
const STATS_THROTTLE_MS = 60000;

const searchCache = new Map();
const detailCache = new Map();
let indexVersion = null;
let statsCheckedAt = 0;
let statsPending = false;
let cacheEpoch = 0;

let activeOverlay = null;
let lastFocused = null;
let onOpenSourceHandler = null;

/** Clear client-side term search and detail caches (primarily for tests). */
export function clearTermSearchCache() {
  searchCache.clear();
  detailCache.clear();
  indexVersion = null;
  statsCheckedAt = 0;
  cacheEpoch++;
}

/** Register a callback for opening a term's source document or reference location. */
export function setTermSearchOpenHandler(fn) {
  onOpenSourceHandler = typeof fn === 'function' ? fn : null;
}

async function checkIndexStats(headers, force = false) {
  const now = Date.now();
  if (statsPending || (!force && statsCheckedAt && now - statsCheckedAt < STATS_THROTTLE_MS)) return null;
  statsCheckedAt = now;
  statsPending = true;
  try {
    const res = await fetch('/api/wiki/terms/stats', {
      headers,
      signal: AbortSignal.timeout(5000),
    });
    const data = res.ok ? await res.json() : null;
    if (data && typeof data.last_rebuild === 'string') {
      if (indexVersion !== null && indexVersion !== data.last_rebuild) {
        cacheEpoch++;
        searchCache.clear();
        detailCache.clear();
      }
      indexVersion = data.last_rebuild;
    }
    return data;
  } catch {
    return null;
  } finally {
    statsPending = false;
  }
}

async function fetchTerms({ q = '', project = '', topic = '', includeSummaries = false, limit = 50, signal }) {
  const params = new URLSearchParams();
  if (q.trim()) params.set('q', q.trim());
  if (project.trim()) params.set('project', project.trim());
  if (topic.trim()) params.set('topic', topic.trim());
  if (includeSummaries) params.set('include_summaries', '1');
  params.set('limit', String(limit));
  const key = params.toString();
  const cached = searchCache.get(key);
  if (cached && Date.now() - cached.time < CACHE_TTL_MS) {
    return cached.data;
  }
  searchCache.delete(key);
  const headers = { ...authHeaders() };
  void checkIndexStats(headers);
  const epoch = cacheEpoch;
  const res = await fetch(`/api/wiki/terms?${key}`, {
    headers,
    signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(5000)]) : AbortSignal.timeout(5000),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const data = await res.json();
  if (data && data.available === true && Array.isArray(data.terms)) {
    if (epoch === cacheEpoch && !signal?.aborted) {
      searchCache.set(key, { time: Date.now(), data });
    }
  }
  return data;
}

async function fetchTermDetail(name, project = '', rel = '', signal) {
  const key = JSON.stringify([name.toLowerCase(), project, rel]);
  const cached = detailCache.get(key);
  if (cached && Date.now() - cached.time < CACHE_TTL_MS) {
    return cached.data;
  }
  detailCache.delete(key);
  const headers = { ...authHeaders() };
  const epoch = cacheEpoch;
  const res = await fetch('/api/wiki/terms/lookup?name=' + encodeURIComponent(name), {
    headers,
    signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(5000)]) : AbortSignal.timeout(5000),
  });
  if (res.status === 404) return { available: true, results: [] };
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const data = await res.json();
  if (data && data.available === true && Array.isArray(data.results)) {
    const match = data.results.find((item) =>
      (!project || item.doc?.project === project) && (!rel || item.doc?.rel === rel)
    ) || data.results[0] || null;
    if (match && epoch === cacheEpoch && !signal?.aborted) {
      detailCache.set(key, { time: Date.now(), data: match });
    }
    return match;
  }
  return null;
}

export function closeTermSearch() {
  if (!activeOverlay) return;
  const { root, abort, onKeyDown } = activeOverlay;
  abort?.abort();
  document.removeEventListener('keydown', onKeyDown);
  root.remove();
  activeOverlay = null;
  if (lastFocused && lastFocused.isConnected) lastFocused.focus();
  lastFocused = null;
}

/** Open the Term Index search & browse dialog (desktop modal / mobile full-screen page). */
export function openTermSearch({ initialQuery = '', initialProject = '', initialTopic = '', onOpenSource = null } = {}) {
  if (activeOverlay) closeTermSearch();
  lastFocused = document.activeElement instanceof HTMLElement ? document.activeElement : null;

  const state = {
    q: initialQuery,
    project: initialProject,
    topic: initialTopic,
    includeSummaries: false,
    terms: [],
    selected: null,
    selectedDetail: null,
    projects: [],
    status: 'idle', // idle | loading | ready | empty | offline | error
    mobileView: 'list', // list | detail
    requestGen: 0,
    detailGen: 0,
  };

  const abort = new AbortController();
  const root = document.createElement('div');
  root.className = 'nf-term-search-backdrop';
  root.setAttribute('role', 'dialog');
  root.setAttribute('aria-modal', 'true');
  root.setAttribute('aria-label', t('termSearch.title'));

  const panel = document.createElement('section');
  panel.className = 'nf-term-search-panel';

  // Header
  const header = document.createElement('header');
  header.className = 'nf-term-search-header';

  const backBtn = document.createElement('button');
  backBtn.type = 'button';
  backBtn.className = 'nf-term-search-back';
  backBtn.textContent = `‹ ${t('termSearch.back')}`;
  backBtn.hidden = true;

  const titleEl = document.createElement('h2');
  titleEl.className = 'nf-term-search-title';
  titleEl.textContent = t('termSearch.title');

  const closeBtn = createUiCloseButton({
    className: 'nf-term-search-close',
    ariaLabel: t('termPreview.close'),
    title: t('termPreview.close'),
    onClick: closeTermSearch,
  });

  header.append(backBtn, titleEl, closeBtn);

  // Filter bar
  const filtersBar = document.createElement('div');
  filtersBar.className = 'nf-term-search-filters';

  const searchInput = document.createElement('input');
  searchInput.type = 'search';
  searchInput.className = 'nf-term-search-input';
  searchInput.placeholder = t('termSearch.placeholder');
  searchInput.setAttribute('aria-label', t('termSearch.placeholder'));
  searchInput.value = state.q;

  const filterRow = document.createElement('div');
  filterRow.className = 'nf-term-search-filter-row';

  const projectSelect = document.createElement('select');
  projectSelect.className = 'nf-term-search-select';
  projectSelect.setAttribute('aria-label', t('termSearch.projectAll'));
  const allOpt = document.createElement('option');
  allOpt.value = '';
  allOpt.textContent = t('termSearch.projectAll');
  projectSelect.append(allOpt);

  const topicInput = document.createElement('input');
  topicInput.type = 'text';
  topicInput.className = 'nf-term-search-topic';
  topicInput.placeholder = t('termSearch.topicPlaceholder');
  topicInput.setAttribute('aria-label', t('termSearch.topicPlaceholder'));
  topicInput.value = state.topic;

  const summaryLabel = document.createElement('label');
  summaryLabel.className = 'nf-term-search-toggle';
  const summaryCheck = document.createElement('input');
  summaryCheck.type = 'checkbox';
  summaryCheck.checked = state.includeSummaries;
  const summaryText = document.createElement('span');
  summaryText.textContent = t('termSearch.includeSummaries');
  summaryLabel.append(summaryCheck, summaryText);

  filterRow.append(projectSelect, topicInput, summaryLabel);
  filtersBar.append(searchInput, filterRow);

  // Body split (list + detail)
  const body = document.createElement('div');
  body.className = 'nf-term-search-body';

  const listPane = document.createElement('div');
  listPane.className = 'nf-term-search-list';
  listPane.setAttribute('role', 'listbox');
  listPane.setAttribute('aria-live', 'polite');

  const detailPane = document.createElement('div');
  detailPane.className = 'nf-term-search-detail';
  detailPane.setAttribute('aria-live', 'polite');

  body.append(listPane, detailPane);
  panel.append(header, filtersBar, body);
  root.append(panel);
  document.body.append(root);

  const syncMobileView = () => {
    const mobile = isMobileTermViewport();
    const showDetail = mobile && state.mobileView === 'detail' && state.selected;
    panel.dataset.view = showDetail ? 'detail' : 'list';
    backBtn.hidden = !showDetail;
    filtersBar.hidden = Boolean(showDetail);
  };

  const navigateSource = async (target, errorBanner) => {
    const handler = onOpenSource || onOpenSourceHandler;
    const preflight = await checkWikiSource({
      project: target.project || '',
      rel: target.rel || '',
    });
    if (!preflight || !preflight.allowed) {
      if (errorBanner) {
        errorBanner.textContent = preflight?.message || '来源路径不可访问';
        errorBanner.hidden = false;
      }
      return;
    }
    if (errorBanner) errorBanner.hidden = true;
    closeTermSearch();
    if (handler) {
      handler({
        project: target.project || preflight.project || '',
        rel: target.rel || '',
        line: target.line || 0,
        anchor: target.anchor || '',
        resolvedPath: preflight.resolvedPath || '',
      });
    }
  };

  const renderDetail = () => {
    detailPane.replaceChildren();
    syncMobileView();
    const item = state.selectedDetail || state.selected;
    if (!item) {
      const hint = document.createElement('div');
      hint.className = 'nf-term-search-status';
      hint.textContent = state.terms.length ? t('termSearch.title') : t('termSearch.empty');
      detailPane.append(hint);
      return;
    }

    const head = document.createElement('div');
    head.className = 'nf-term-detail-head';
    const nameEl = document.createElement('h3');
    nameEl.className = 'nf-term-detail-name';
    nameEl.textContent = item.name || '';
    const srcBadge = document.createElement('span');
    srcBadge.className = 'nf-term-badge';
    srcBadge.textContent = item.source || 'doc';
    head.append(nameEl, srcBadge);
    detailPane.append(head);

    if (Array.isArray(item.aliases) && item.aliases.length > 0) {
      const aliasRow = document.createElement('div');
      aliasRow.className = 'nf-term-detail-aliases';
      aliasRow.textContent = `${t('termSearch.aliases')}：${item.aliases.join(' / ')}`;
      detailPane.append(aliasRow);
    }

    const defEl = document.createElement('div');
    defEl.className = 'nf-term-detail-def';
    if (item.definition) {
      defEl.textContent = item.definition;
    } else {
      defEl.textContent = t('termPreview.empty');
      defEl.classList.add('is-empty');
    }
    detailPane.append(defEl);

    const tags = item.tags || {};
    const allTags = [
      ...(tags.project || []).map((v) => ({ facet: 'project', value: v, label: `#proj/${v}` })),
      ...(tags.topic || []).map((v) => ({ facet: 'topic', value: v, label: `#topic/${v}` })),
      ...(tags.extra || []).map((v) => ({ facet: 'extra', value: v, label: `#${v}` })),
    ];
    if (allTags.length > 0) {
      const tagRow = document.createElement('div');
      tagRow.className = 'nf-term-detail-tags';
      for (const tg of allTags) {
        const chip = document.createElement('button');
        chip.type = 'button';
        chip.className = 'nf-term-tag-chip';
        chip.textContent = tg.label;
        if (tg.facet === 'project' || tg.facet === 'topic') {
          chip.addEventListener('click', () => {
            if (tg.facet === 'project') {
              state.project = tg.value;
              projectSelect.value = tg.value;
            } else {
              state.topic = tg.value;
              topicInput.value = tg.value;
            }
            state.mobileView = 'list';
            void runSearch();
          });
        } else {
          chip.disabled = true;
        }
        tagRow.append(chip);
      }
      detailPane.append(tagRow);
    }

    const docProject = item.doc?.project || item.project || '';
    const docRel = item.doc?.rel || item.rel || '';
    const metaEl = document.createElement('div');
    metaEl.className = 'nf-term-detail-meta';
    metaEl.textContent = `${docProject ? docProject + ' / ' : ''}${docRel}${item.line ? ':' + item.line : ''}`;
    detailPane.append(metaEl);

    const errBanner = document.createElement('div');
    errBanner.className = 'document-term-error';
    errBanner.hidden = true;
    detailPane.append(errBanner);

    if (docRel) {
      const openBtn = document.createElement('button');
      openBtn.type = 'button';
      openBtn.className = 'document-term-open';
      openBtn.textContent = `↗ ${t('termPreview.openSource')}`;
      openBtn.addEventListener('click', () => {
        void navigateSource({ project: docProject, rel: docRel, line: item.line || 0, anchor: item.anchor || '' }, errBanner);
      });
      detailPane.append(openBtn);
    }

    const refsTitle = document.createElement('div');
    refsTitle.className = 'nf-term-refs-title';
    refsTitle.textContent = t('termSearch.refsTitle');
    detailPane.append(refsTitle);

    const refs = Array.isArray(item.refs) ? item.refs : [];
    if (refs.length === 0) {
      const noRefs = document.createElement('div');
      noRefs.className = 'nf-term-refs-empty';
      noRefs.textContent = t('termSearch.refsEmpty');
      detailPane.append(noRefs);
    } else {
      const refList = document.createElement('div');
      refList.className = 'nf-term-refs-list';
      for (const rf of refs) {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'nf-term-ref-item';
        const loc = document.createElement('span');
        loc.className = 'nf-term-ref-loc';
        loc.textContent = `${rf.from_rel}${rf.line ? ':' + rf.line : ''}`;
        const raw = document.createElement('span');
        raw.className = 'nf-term-ref-raw';
        raw.textContent = rf.raw || '';
        btn.append(loc, raw);
        btn.addEventListener('click', () => {
          void navigateSource({ project: docProject, rel: rf.from_rel, line: rf.line || 0 }, errBanner);
        });
        refList.append(btn);
      }
      detailPane.append(refList);
    }
  };

  const selectTerm = async (item) => {
    state.selected = item;
    state.selectedDetail = null;
    if (isMobileTermViewport()) state.mobileView = 'detail';
    renderList();
    renderDetail();
    const gen = ++state.detailGen;
    try {
      const detail = await fetchTermDetail(item.name, item.doc?.project || item.project || '', item.doc?.rel || item.rel || '', abort.signal);
      if (gen !== state.detailGen || state.selected !== item) return;
      if (detail) {
        state.selectedDetail = detail;
        renderDetail();
      }
    } catch { /* keep summary item visible */ }
  };

  const renderList = () => {
    listPane.replaceChildren();
    if (state.status === 'loading' && state.terms.length === 0) {
      const msg = document.createElement('div');
      msg.className = 'nf-term-search-status';
      msg.textContent = t('termPreview.loading');
      listPane.append(msg);
      return;
    }
    if (state.status === 'offline' || state.status === 'error') {
      const box = document.createElement('div');
      box.className = 'nf-term-search-status';
      const txt = document.createElement('div');
      txt.textContent = state.status === 'offline' ? t('termSearch.offline') : t('termSearch.error');
      const retryBtn = document.createElement('button');
      retryBtn.type = 'button';
      retryBtn.className = 'document-term-open document-term-secondary';
      retryBtn.textContent = t('termPreview.retry');
      retryBtn.addEventListener('click', () => { void runSearch(true); });
      box.append(txt, retryBtn);
      listPane.append(box);
      return;
    }
    if (state.terms.length === 0) {
      const msg = document.createElement('div');
      msg.className = 'nf-term-search-status';
      msg.textContent = t('termSearch.empty');
      listPane.append(msg);
      return;
    }
    for (const item of state.terms) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'nf-term-search-item';
      btn.setAttribute('role', 'option');
      const isSelected = state.selected && state.selected.id === item.id;
      btn.setAttribute('aria-selected', isSelected ? 'true' : 'false');
      if (isSelected) btn.classList.add('is-selected');

      const rowTop = document.createElement('div');
      rowTop.className = 'nf-term-item-top';
      const title = document.createElement('span');
      title.className = 'nf-term-item-name';
      title.textContent = item.name || '';
      const meta = document.createElement('span');
      meta.className = 'nf-term-item-proj';
      meta.textContent = item.doc?.project || item.project || '';
      rowTop.append(title, meta);

      const preview = document.createElement('div');
      preview.className = 'nf-term-item-def';
      preview.textContent = item.definition || t('termPreview.empty');

      btn.append(rowTop, preview);
      btn.addEventListener('click', () => { void selectTerm(item); });
      listPane.append(btn);
    }
  };

  const runSearch = async (forceRefresh = false) => {
    const gen = ++state.requestGen;
    if (state.terms.length === 0 || forceRefresh) {
      state.status = 'loading';
      renderList();
    }
    try {
      const data = await fetchTerms({
        q: state.q,
        project: state.project,
        topic: state.topic,
        includeSummaries: state.includeSummaries,
        signal: abort.signal,
      });
      if (gen !== state.requestGen) return;
      if (!data || data.available === false) {
        state.terms = [];
        state.selected = null;
        state.selectedDetail = null;
        state.status = 'offline';
        renderList();
        renderDetail();
        return;
      }
      state.terms = Array.isArray(data.terms) ? data.terms : [];
      state.status = state.terms.length > 0 ? 'ready' : 'empty';
      if (!state.selected || !state.terms.some((x) => x.id === state.selected.id)) {
        state.selected = state.terms[0] || null;
        state.selectedDetail = null;
        if (state.selected && !isMobileTermViewport()) {
          void selectTerm(state.selected);
          return;
        }
      }
      renderList();
      renderDetail();
    } catch {
      if (gen !== state.requestGen) return;
      state.terms = [];
      state.selected = null;
      state.selectedDetail = null;
      state.status = 'error';
      renderList();
      renderDetail();
    }
  };

  let debounceTimer = 0;
  const scheduleSearch = () => {
    clearTimeout(debounceTimer);
    debounceTimer = setTimeout(() => { void runSearch(); }, 180);
  };

  searchInput.addEventListener('input', () => { state.q = searchInput.value; scheduleSearch(); });
  searchInput.addEventListener('keydown', (e) => { if (e.key === 'Enter') { clearTimeout(debounceTimer); void runSearch(); } });
  projectSelect.addEventListener('change', () => { state.project = projectSelect.value; void runSearch(); });
  topicInput.addEventListener('input', () => { state.topic = topicInput.value; scheduleSearch(); });
  summaryCheck.addEventListener('change', () => { state.includeSummaries = summaryCheck.checked; void runSearch(); });
  backBtn.addEventListener('click', () => { state.mobileView = 'list'; renderDetail(); });

  root.addEventListener('pointerdown', (e) => {
    if (e.target === root) closeTermSearch();
  });

  const onKeyDown = (e) => {
    if (e.key === 'Escape') {
      e.preventDefault();
      if (isMobileTermViewport() && state.mobileView === 'detail') {
        state.mobileView = 'list';
        renderDetail();
      } else {
        closeTermSearch();
      }
    }
  };
  document.addEventListener('keydown', onKeyDown);

  activeOverlay = { root, abort, onKeyDown };
  syncMobileView();
  searchInput.focus();

  // Populate project options from stats in background without blocking initial search
  void checkIndexStats({ ...authHeaders() }, true).then((stats) => {
    if (!activeOverlay || activeOverlay.root !== root) return;
    if (stats && Array.isArray(stats.projects)) {
      for (const p of stats.projects) {
        if (!p || !p.project) continue;
        const opt = document.createElement('option');
        opt.value = p.project;
        opt.textContent = `${p.project} (${p.documents ?? 0})`;
        projectSelect.append(opt);
      }
      if (state.project) projectSelect.value = state.project;
    }
  });

  void runSearch();
  return { close: closeTermSearch };
}
