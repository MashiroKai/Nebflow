// Link Layer v0.1 (2026-12-08):
//   - Pipeline-level URL auto-chipping (inline chip + standalone LinkCard)
//   - Multi-source research citations ([1][2] superscripts + bottom source cluster)
//   - Internal path chips (cards/, stage docs, Pop files -> open directly in Canvas)
//   - Async server-side OG unfurl (/api/link/unfurl) with honest "待验证" degradation
//   - Global singleton shared across Ask, Bot, Temp sessions, and Canvas md viewer

import { EVENTS } from './events.js';
import { appendDeviceRouteQuery } from './deviceScope.js';

const FILE_ICON_SVG =
  '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" ' +
  'stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
  '<path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8Z"/>' +
  '<path d="M14 3v5h5"/></svg>';

const RE_CODE_SPLIT = /(<pre[\s\S]*?<\/pre>|<code[\s\S]*?<\/code>)/gi;

// Bare HTTP(S) URLs left as plain text by marked.parse (host must contain a dot; stop before CJK text or full-width punctuation)
const RE_BARE_URL = /https?:\/\/[^\s<>"'`./\u3000-\u303f\u3040-\u30ff\u4e00-\u9fff\uac00-\ud7af\uff00-\uffef]+\.[^\s<>"'`./\u3000-\u303f\u3040-\u30ff\u4e00-\u9fff\uac00-\ud7af\uff00-\uffef][^\s<>"'`\u3000-\u303f\u3040-\u30ff\u4e00-\u9fff\uac00-\ud7af\uff00-\uffef]*/g;
const RE_BARE_URL_TRAIL = /(?:[.,;:!?'"\)\]}）］｝】。，；：！？、》」』”’]+|&(?:quot|#39|apos|rdquo|rsquo);)+$/;
const RE_URL_CJK_STOP = /[\u3000-\u303f\u3040-\u30ff\u4e00-\u9fff\uac00-\ud7af\uff00-\uffef]/;

// Internal path patterns (Windows & POSIX/.stand/cards/openspec/docs)
const RE_INTERNAL_PATH =
  /(?:[A-Za-z]:\\(?:[^\s<>"'`)\],;\\]+\\)*[^\s<>"'`)\],;\\]+\.(?:md|html|htm|svg|png|jpg|jpeg|webp|json|txt|scala|js|ts|css)|(?:\/[^\s<>"'`)\],;]+)*\/(?:\.stand|cards|openspec|docs)\/[^\s<>"'`)\],;]+\.(?:md|html|htm|svg|png|jpg|jpeg|webp|json|txt|scala|js|ts|css)|(?:\.stand|cards|openspec|docs)\/[^\s<>"'`)\],;]+\.(?:md|html|htm|svg|png|jpg|jpeg|webp|json|txt|scala|js|ts|css))/g;

const RE_SOURCES_BLOCK =
  /<p>\s*(?:<(?:strong|b)>)?(?:Sources|参考来源|来源)[：:]?(?:<\/(?:strong|b)>)?\s*<\/p>\s*(?:<ol>([\s\S]*?)<\/ol>|<ul>([\s\S]*?)<\/ul>|<p>((?:[\s\S]*?<a\b[^>]*href="https?:\/\/[^"]+"[^>]*>[\s\S]*?<\/a>[\s\S]*?){2,})<\/p>)/gi;

const RE_SOURCES_INLINE_BR =
  /<p>\s*(?:<(?:strong|b)>)?(?:Sources|参考来源|来源)[：:]?(?:<\/(?:strong|b)>)?\s*(?:<br\s*\/?>\s*)+((?:<a\b[^>]*href="https?:\/\/[^"]+"[^>]*>[\s\S]*?<\/a>(?:\s*<br\s*\/?>\s*|\s*)){2,})<\/p>/gi;

const RE_STANDALONE_LINK_P =
  /<p>\s*<a\b([^>]*href="(https?:\/\/[^"]+)"[^>]*)>([\s\S]*?)<\/a>\s*<\/p>/gi;

const RE_INLINE_LINK_A =
  /<a\b([^>]*href="(https?:\/\/[^"]+)"[^>]*)>([\s\S]*?)<\/a>/gi;

function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function unescHtml(s) {
  return String(s == null ? '' : s)
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&amp;/g, '&');
}

function extractDomain(rawUrl) {
  try {
    const u = new URL(rawUrl);
    const host = (u.hostname || '').toLowerCase();
    return host.startsWith('www.') && host.length > 4 ? host.slice(4) : host;
  } catch (_) {
    return '';
  }
}

function stripTags(html) {
  return unescHtml(String(html || '').replace(/<[^>]+>/g, '')).trim();
}

function isUrlLikeLabel(label, rawUrl) {
  const cleanLabel = String(label || '').trim();
  if (!cleanLabel) return true;
  if (cleanLabel === rawUrl) return true;
  if (/^https?:\/\//i.test(cleanLabel)) return true;
  return false;
}

function splitAutolinkCjkSuffix(rawUrl, label) {
  if (!isUrlLikeLabel(label, rawUrl)) return { url: rawUrl, trail: '' };
  const source = /^https?:\/\//i.test(label) ? label : rawUrl;
  const idx = source.search(RE_URL_CJK_STOP);
  if (idx <= 0) return { url: rawUrl, trail: '' };
  const prefix = source.slice(0, idx);
  const cleanUrl = prefix.replace(RE_BARE_URL_TRAIL, '');
  const trail = source.slice(cleanUrl.length);
  return { url: cleanUrl, trail };
}

function favLetterForDomain(domain) {
  if (!domain) return 'L';
  return domain.charAt(0).toUpperCase();
}

function shortInternalTitle(rawPath) {
  const parts = String(rawPath || '').split(/[\\/]/).filter(Boolean);
  const file = parts.length ? parts[parts.length - 1] : rawPath;
  const noExt = file.replace(/\.[^.]+$/, '');
  const noStamp = noExt.replace(/__\d{8}_\d{6}(?:__[\w-]+)?$/, '');
  return noStamp.length > 36 ? noStamp.slice(0, 35) + '…' : noStamp || file;
}

function buildChipHtml(url, customTitle) {
  const domain = extractDomain(url);
  if (!domain) return '';
  const cleanTitle = customTitle || '';
  const letter = favLetterForDomain(domain);
  const urlEsc = esc(url);
  const domainEsc = esc(domain);
  const titleSpan = cleanTitle
    ? `<span class="nf-link-chip-sep"> · </span><span class="nf-link-chip-title">${esc(cleanTitle)}</span>`
    : `<span class="nf-link-chip-sep nf-hidden"> · </span><span class="nf-link-chip-title nf-hidden"></span>`;
  return (
    `<a class="nf-link-chip" href="${urlEsc}" target="_blank" rel="noopener noreferrer"` +
    ` data-link-url="${urlEsc}" data-link-domain="${domainEsc}" data-link-state="pending"` +
    (cleanTitle ? ` data-link-custom-title="1"` : '') + `>` +
      `<span class="nf-link-chip-fav" aria-hidden="true"><span class="nf-link-fav-letter">${esc(letter)}</span></span>` +
      `<span class="nf-link-chip-text"><span class="nf-link-chip-domain">${domainEsc}</span>${titleSpan}</span>` +
    `</a>`
  );
}

function renderSourceClusterHtml(items, citeIndices) {
  const rows = items
    .map((item, idx) => {
      const n = idx + 1;
      citeIndices.add(n);
      const urlEsc = esc(item.url);
      const domain = extractDomain(item.url) || item.url;
      const domainEsc = esc(domain);
      const customLabel = !isUrlLikeLabel(item.label, item.url) ? item.label : '';
      const titleText = customLabel || domain;
      return (
        `<a class="nf-source-item" href="${urlEsc}" target="_blank" rel="noopener noreferrer"` +
        ` data-cite-index="${n}" data-link-url="${urlEsc}" data-link-domain="${domainEsc}" data-link-state="pending">` +
          `<span class="nf-source-num">${n}</span>` +
          `<span class="nf-source-domain">${domainEsc}</span>` +
          `<span class="nf-source-title">${esc(titleText)}</span>` +
          `<span class="nf-source-status" aria-hidden="true"></span>` +
        `</a>`
      );
    })
    .join('');
  return `<div class="nf-source-cluster" role="region" aria-label="参考来源">${rows}</div>`;
}

function extractLinksFromHtmlFragment(frag) {
  const items = [];
  const re = /<a\b[^>]*href="(https?:\/\/[^"]+)"[^>]*>([\s\S]*?)<\/a>/gi;
  let m;
  while ((m = re.exec(frag)) !== null) {
    items.push({ url: unescHtml(m[1]), label: stripTags(m[2]) });
  }
  return items;
}

function transformSegment(seg, opts, clusterStore) {
  if (!seg) return seg;
  const citeIndices = new Set();

  // 1. Source clusters (Scene B)
  let out = seg.replace(RE_SOURCES_BLOCK, (full, ol, ul, pLinks) => {
    const items = extractLinksFromHtmlFragment(ol || ul || pLinks || '');
    if (items.length < 2) return full;
    const idx = clusterStore.length;
    clusterStore.push(renderSourceClusterHtml(items, citeIndices));
    return `NF_SOURCE_CLUSTER_${idx}_END`;
  });

  out = out.replace(RE_SOURCES_INLINE_BR, (full, pLinks) => {
    const items = extractLinksFromHtmlFragment(pLinks || '');
    if (items.length < 2) return full;
    const idx = clusterStore.length;
    clusterStore.push(renderSourceClusterHtml(items, citeIndices));
    return `NF_SOURCE_CLUSTER_${idx}_END`;
  });

  // 2. Standalone LinkCard (Scene A)
  const cardStore = [];
  const chipStore = [];
  function chipStoreFallback(chipHtml, trailHtml) {
    const idx = chipStore.length;
    chipStore.push(chipHtml + (trailHtml || ''));
    return `NF_LINK_CHIP_${idx}_END`;
  }
  out = out.replace(RE_STANDALONE_LINK_P, (full, attrs, rawHref, innerHtml) => {
    const rawUrl = unescHtml(rawHref);
    const label = stripTags(innerHtml);
    const split = splitAutolinkCjkSuffix(rawUrl, label);
    const url = split.url;
    const domain = extractDomain(url);
    if (!domain) return full;
    if (split.trail) {
      const chip = buildChipHtml(url, '');
      if (!chip) return full;
      const idx = chipStoreFallback(chip, `${esc(split.trail)}`);
      return `<p>${idx}</p>`;
    }
    const initialTitle = !isUrlLikeLabel(label, url) ? label : domain;
    const letter = favLetterForDomain(domain);
    const urlEsc = esc(url);
    const domainEsc = esc(domain);
    const html =
      `<a class="nf-link-card" href="${urlEsc}" target="_blank" rel="noopener noreferrer"` +
      ` data-link-url="${urlEsc}" data-link-domain="${domainEsc}" data-link-state="pending">` +
        `<div class="nf-link-card-thumb nf-hidden"></div>` +
        `<div class="nf-link-card-body">` +
          `<div class="nf-link-card-head">` +
            `<span class="nf-link-card-title">${esc(initialTitle)}</span>` +
            `<span class="nf-link-card-badge nf-hidden">待验证</span>` +
          `</div>` +
          `<div class="nf-link-card-desc nf-hidden"></div>` +
          `<div class="nf-link-card-meta">` +
            `<span class="nf-link-card-fav" aria-hidden="true"><span class="nf-link-fav-letter">${esc(letter)}</span></span>` +
            `<span class="nf-link-card-domain">${domainEsc}</span>` +
            `<span class="nf-link-card-url nf-hidden">${urlEsc}</span>` +
          `</div>` +
        `</div>` +
      `</a>`;
    const idx = cardStore.length;
    cardStore.push(html);
    return `NF_LINK_CARD_${idx}_END`;
  });

  // 3. Inline URL chips (Scene A)
  out = out.replace(RE_INLINE_LINK_A, (full, attrs, rawHref, innerHtml) => {
    const rawUrl = unescHtml(rawHref);
    const label = stripTags(innerHtml);
    const split = splitAutolinkCjkSuffix(rawUrl, label);
    const url = split.url;
    const customTitle = !isUrlLikeLabel(label, rawUrl) ? label : '';
    const html = buildChipHtml(url, customTitle);
    if (!html) return full;
    return chipStoreFallback(html, split.trail ? esc(split.trail) : '');
  });

  // 4. Text-node-only transforms (outside HTML tags): cite superscripts [1][2], bare URL chips & internal path chips
  // Note on `safe` mode: internal path chips are gated by `allowInternal` (!opts.safe) because they open local files,
  // whereas bare URL chips follow existing <a> chip policy (rendered across all surfaces including safe mode) and rely
  // on buildChipHtml + esc() + rel="noopener noreferrer" for sanitization.
  const allowInternal = !(opts && opts.safe);
  out = out.replace(/(<[^>]+>)|([^<]+)/g, (m, tag, text) => {
    if (tag) return tag;
    let t = text;
    if (citeIndices.size > 0) {
      t = t.replace(/\[(\d{1,2})\](?!\()/g, (cm, numStr) => {
        const n = parseInt(numStr, 10);
        if (!citeIndices.has(n)) return cm;
        return `<sup class="nf-cite-sup" data-cite-index="${n}" role="button" tabindex="0" aria-label="查看来源 ${n}" title="查看来源 [${n}]">[${n}]</sup>`;
      });
    }
    t = t.replace(RE_BARE_URL, (rawUrl, offset, fullStr) => {
      // Attribute residue guard: do not match after = / =" / ='
      if (offset > 0) {
        if (fullStr[offset - 1] === '=') return rawUrl;
        if (offset >= 2) {
          const prev2 = fullStr.slice(offset - 2, offset);
          if (prev2 === '="' || prev2 === "='") return rawUrl;
        }
      }
      const cleanRaw = rawUrl.replace(RE_BARE_URL_TRAIL, '');
      const trail = rawUrl.slice(cleanRaw.length);
      const url = unescHtml(cleanRaw);
      const domain = extractDomain(url);
      if (!domain || !domain.includes('.')) return rawUrl;
      const chip = buildChipHtml(url, '');
      if (!chip) return rawUrl;
      return `${chip}${trail}`;
    });
    if (allowInternal) {
      t = t.replace(RE_INTERNAL_PATH, (rawPath) => {
        const cleanPath = rawPath.replace(/[.,;:!?。，；：！？]+$/, '');
        const trail = rawPath.slice(cleanPath.length);
        const title = shortInternalTitle(cleanPath);
        const pathEsc = esc(cleanPath);
        const titleEsc = esc(title);
        return (
          `<span class="nf-internal-chip" role="button" tabindex="0"` +
          ` data-internal-path="${pathEsc}" data-internal-title="${titleEsc}"` +
          ` aria-label="${titleEsc} · Canvas 打开" title="在 Canvas 中打开: ${pathEsc}">` +
            `<span class="nf-internal-chip-ic" aria-hidden="true">${FILE_ICON_SVG}</span>` +
            `<span class="nf-internal-chip-text">${titleEsc} · Canvas 打开 ▸</span>` +
          `</span>${trail}`
        );
      });
    }
    return t;
  });

  // Restore placeholders
  if (cardStore.length) {
    out = out.replace(/NF_LINK_CARD_(\d+)_END/g, (_, idx) => cardStore[parseInt(idx, 10)] || '');
  }
  if (chipStore.length) {
    out = out.replace(/NF_LINK_CHIP_(\d+)_END/g, (_, idx) => chipStore[parseInt(idx, 10)] || '');
  }
  if (clusterStore.length) {
    out = out.replace(/NF_SOURCE_CLUSTER_(\d+)_END/g, (_, idx) => clusterStore[parseInt(idx, 10)] || '');
  }
  return out;
}

/**
 * Transform rendered HTML (before uicard/mermaid/highlight passes) to apply
 * Link Layer v0.1: inline URL chips, LinkCards, source clusters, and internal path chips.
 * @param {string} html
 * @param {{ safe?: boolean }} [opts]
 * @returns {string}
 */
export function transformLinksAndPaths(html, opts) {
  if (!html) return html;
  const clusterStore = [];
  const parts = String(html).split(RE_CODE_SPLIT);
  return parts
    .map((seg, i) => (i % 2 === 1 ? seg : transformSegment(seg, opts, clusterStore)))
    .join('');
}

// ── Async OG Unfurl Hydration ────────────────────────────────────────────

/** @type {Map<string, { data: any, expiresAt: number }>} */
const unfurlCache = new Map();
/** @type {Map<string, Promise<any>>} */
const inFlightUnfurl = new Map();

const UNFURL_POS_TTL_MS = 15 * 60 * 1000;
const UNFURL_NEG_TRANSIENT_TTL_MS = 30 * 1000;
const UNFURL_NEG_TTL_MS = 2 * 60 * 1000;
const TRANSIENT_REASONS = new Set(['timeout', 'network-error', 'fetch-failed', 'http-429', 'http-502', 'http-503', 'http-504']);

function fetchUnfurl(url) {
  const cached = unfurlCache.get(url);
  if (cached && Date.now() < cached.expiresAt) return Promise.resolve(cached.data);
  if (cached) unfurlCache.delete(url);
  if (inFlightUnfurl.has(url)) return inFlightUnfurl.get(url);

  const p = fetch('/api/link/unfurl?url=' + encodeURIComponent(url), {
    credentials: 'same-origin',
    headers: { Accept: 'application/json' },
  })
    .then((res) => (res.ok ? res.json() : { url, status: 'pending_verify', reason: 'http-' + res.status }))
    .catch(() => ({ url, status: 'pending_verify', reason: 'network-error' }))
    .then((data) => {
      const normalized = data && typeof data === 'object' ? data : { url, status: 'pending_verify' };
      const ttl = normalized.status === 'ok'
        ? UNFURL_POS_TTL_MS
        : (TRANSIENT_REASONS.has(normalized.reason) ? UNFURL_NEG_TRANSIENT_TTL_MS : UNFURL_NEG_TTL_MS);
      unfurlCache.set(url, { data: normalized, expiresAt: Date.now() + ttl });
      inFlightUnfurl.delete(url);
      return normalized;
    });

  inFlightUnfurl.set(url, p);
  return p;
}

/**
 * Route external favicons & og:image thumbnails through same-origin `/api/link/img?u=`:
 *   - Preserves strict console CSP (`img-src 'self' ...`) with zero CSP header changes
 *   - Avoids third-party hotlink/Referer failures
 *   - Prevents browser from leaking user IP to third-party origins
 *   - Works seamlessly on relay / mobile clients via `appendDeviceRouteQuery`
 */
function buildProxiedImageUrl(rawUrl) {
  if (!rawUrl || typeof rawUrl !== 'string') return '';
  const trimmed = rawUrl.trim();
  if (!trimmed) return '';
  if (trimmed.startsWith('/api/link/img?')) return appendDeviceRouteQuery(trimmed);
  return appendDeviceRouteQuery('/api/link/img?u=' + encodeURIComponent(trimmed));
}

function setFaviconImg(container, faviconUrl, domain) {
  if (!container || !faviconUrl) return;
  const proxiedUrl = buildProxiedImageUrl(faviconUrl);
  if (!proxiedUrl) return;
  const img = document.createElement('img');
  img.className = 'nf-link-fav-img';
  img.src = proxiedUrl;
  img.alt = '';
  img.loading = 'lazy';
  img.decoding = 'async';
  img.addEventListener('error', () => {
    const span = document.createElement('span');
    span.className = 'nf-link-fav-letter';
    span.textContent = favLetterForDomain(domain);
    container.replaceChildren(span);
  }, { once: true });
  container.replaceChildren(img);
}

function applyUnfurlToElement(el, data) {
  const isOk = data && data.status === 'ok';
  const domain = (data && data.domain) || el.dataset.linkDomain || '';
  el.dataset.linkState = isOk ? 'ok' : 'pending_verify';

  if (el.classList.contains('nf-link-card')) {
    const titleEl = el.querySelector('.nf-link-card-title');
    const descEl = el.querySelector('.nf-link-card-desc');
    const badgeEl = el.querySelector('.nf-link-card-badge');
    const urlEl = el.querySelector('.nf-link-card-url');
    const favEl = el.querySelector('.nf-link-card-fav');
    const thumbEl = el.querySelector('.nf-link-card-thumb');
    const domainEl = el.querySelector('.nf-link-card-domain');

    if (domainEl && domain) domainEl.textContent = data.siteName ? `${domain} · ${data.siteName}` : domain;
    if (isOk) {
      el.classList.remove('nf-link-card-pending');
      if (badgeEl) badgeEl.classList.add('nf-hidden');
      if (urlEl) urlEl.classList.add('nf-hidden');
      if (titleEl && data.title) titleEl.textContent = data.title;
      if (descEl) {
        descEl.textContent = data.description || '';
        descEl.classList.toggle('nf-hidden', !data.description);
      }
      if (favEl && data.favicon) setFaviconImg(favEl, data.favicon, domain);
      if (thumbEl && data.image) {
        const proxiedThumb = buildProxiedImageUrl(data.image);
        if (proxiedThumb) {
          const img = document.createElement('img');
          img.src = proxiedThumb;
          img.alt = '';
          img.loading = 'lazy';
          img.decoding = 'async';
          img.addEventListener('error', () => { thumbEl.classList.add('nf-hidden'); }, { once: true });
          thumbEl.replaceChildren(img);
          thumbEl.classList.remove('nf-hidden');
        }
      }
    } else {
      el.classList.add('nf-link-card-pending');
      if (badgeEl) {
        badgeEl.textContent = '待验证';
        badgeEl.classList.remove('nf-hidden');
      }
      if (titleEl) titleEl.textContent = domain || el.dataset.linkUrl || '';
      if (descEl) {
        descEl.textContent = '链接暂不可达或未通过校验，已保留原始链接';
        descEl.classList.remove('nf-hidden');
      }
      if (urlEl) {
        urlEl.textContent = el.dataset.linkUrl || '';
        urlEl.classList.remove('nf-hidden');
      }
    }
    return;
  }

  if (el.classList.contains('nf-link-chip')) {
    const sepEl = el.querySelector('.nf-link-chip-sep');
    const titleEl = el.querySelector('.nf-link-chip-title');
    const favEl = el.querySelector('.nf-link-chip-fav');
    if (isOk) {
      el.classList.remove('nf-link-chip-pending');
      if (!el.dataset.linkCustomTitle && data.title && titleEl && sepEl) {
        titleEl.textContent = data.title.length > 26 ? data.title.slice(0, 25) + '…' : data.title;
        sepEl.classList.remove('nf-hidden');
        titleEl.classList.remove('nf-hidden');
      }
      if (favEl && data.favicon) setFaviconImg(favEl, data.favicon, domain);
    } else {
      el.classList.add('nf-link-chip-pending');
      el.title = '待验证 · ' + (el.dataset.linkUrl || '');
      if (!el.dataset.linkCustomTitle && titleEl && sepEl) {
        titleEl.textContent = '待验证';
        sepEl.classList.remove('nf-hidden');
        titleEl.classList.remove('nf-hidden');
      }
    }
    return;
  }

  if (el.classList.contains('nf-source-item')) {
    const titleEl = el.querySelector('.nf-source-title');
    const statusEl = el.querySelector('.nf-source-status');
    if (isOk) {
      el.classList.remove('nf-source-item-pending');
      if (titleEl && data.title) titleEl.textContent = data.title;
      if (statusEl) statusEl.textContent = '';
    } else {
      el.classList.add('nf-source-item-pending');
      if (statusEl) statusEl.textContent = '待验证';
    }
  }
}

export function hydrateLinkLayer(root = document.body) {
  if (!root || typeof root.querySelectorAll !== 'function') return;
  const nodes = root.querySelectorAll('[data-link-state="pending"][data-link-url]');
  nodes.forEach((node) => {
    if (!(node instanceof HTMLElement)) return;
    const url = node.dataset.linkUrl;
    if (!url) return;
    node.dataset.linkState = 'loading';
    fetchUnfurl(url).then((data) => applyUnfurlToElement(node, data));
  });
}

let hydrateMO = null;
let hydrateQueued = false;

export function armLinkLayerHydrate() {
  if (typeof document === 'undefined' || !document.body) return;
  hydrateLinkLayer(document.body);
  if (hydrateMO) return;
  hydrateMO = new MutationObserver(() => {
    if (hydrateQueued) return;
    hydrateQueued = true;
    queueMicrotask(() => {
      hydrateQueued = false;
      hydrateLinkLayer(document.body);
    });
  });
  hydrateMO.observe(document.body, { childList: true, subtree: true });
}

// ── Document-level Click & Keyboard Delegation ───────────────────────────

let delegationInstalled = false;

function handleInternalChipActivate(chip) {
  const absPath = chip.dataset.internalPath || '';
  if (!absPath) return;
  const title = chip.dataset.internalTitle || shortInternalTitle(absPath);
  window.dispatchEvent(
    new CustomEvent(EVENTS.WORKSPACE_OPEN_ITEM, {
      detail: {
        id: 'file:' + absPath,
        title,
        itemType: '',
        content: '',
        absPath,
        pinned: true,
        optimisticOpen: true,
      },
    })
  );
}

function handleCiteSupActivate(sup) {
  const idx = sup.dataset.citeIndex;
  if (!idx) return;
  const scope =
    sup.closest('.msg-content, .ask-answer, .ask-dialog-body, .nf-md-viewer, .chat-message') ||
    document.body;
  const target = scope.querySelector(`.nf-source-item[data-cite-index="${idx}"]`);
  if (!target) return;
  target.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  target.classList.remove('nf-source-item-highlight');
  void target.offsetWidth;
  target.classList.add('nf-source-item-highlight');
  setTimeout(() => target.classList.remove('nf-source-item-highlight'), 1600);
}

export function installLinkLayer() {
  if (delegationInstalled || typeof document === 'undefined') return;
  delegationInstalled = true;

  document.addEventListener('click', (e) => {
    if (!(e.target instanceof Element)) return;
    const internal = e.target.closest('.nf-internal-chip');
    if (internal instanceof HTMLElement) {
      e.preventDefault();
      e.stopPropagation();
      handleInternalChipActivate(internal);
      return;
    }
    const sup = e.target.closest('.nf-cite-sup');
    if (sup instanceof HTMLElement) {
      e.preventDefault();
      e.stopPropagation();
      handleCiteSupActivate(sup);
    }
  });

  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' && e.key !== ' ') return;
    if (!(e.target instanceof Element)) return;
    const internal = e.target.closest('.nf-internal-chip');
    if (internal instanceof HTMLElement) {
      e.preventDefault();
      e.stopPropagation();
      handleInternalChipActivate(internal);
      return;
    }
    const sup = e.target.closest('.nf-cite-sup');
    if (sup instanceof HTMLElement) {
      e.preventDefault();
      e.stopPropagation();
      handleCiteSupActivate(sup);
    }
  });
}
