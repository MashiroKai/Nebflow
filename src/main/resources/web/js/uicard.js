// Catalog v0 uicard renderer & fallbackMarkdown generator (2026-12-08)

export const UICARD_ICON_WHITELIST = Object.freeze([
  'chip',
  'cpu',
  'database',
  'image',
  'code',
  'search',
  'shield',
  'box',
  'users',
  'git-branch',
  'file',
  'clock',
  'arrow-right',
]);

const MAX_FLOW_STEPS = 6;
const MAX_COMPARE_POINTS = 4;

// Compact Lucide-compatible 24x24 stroke paths for the 13 whitelisted icons.
const ICON_PATHS = {
  chip: '<rect x="6" y="6" width="12" height="12" rx="2"/><path d="M9 2v4M15 2v4M9 18v4M15 18v4M2 9h4M2 15h4M18 9h4M18 15h4"/>',
  cpu: '<rect x="4" y="4" width="16" height="16" rx="2"/><rect x="9" y="9" width="6" height="6"/><path d="M15 2v2M15 20v2M2 15h2M2 9h2M20 15h2M20 9h2M9 2v2M9 20v2"/>',
  database: '<path d="M21 5c0 1.66-4.03 3-9 3S3 6.66 3 5s4.03-3 9-3 9 1.34 9 3z"/><path d="M3 5v14a9 3 0 0 0 18 0V5"/><path d="M3 12a9 3 0 0 0 18 0"/>',
  image: '<rect x="3" y="3" width="18" height="18" rx="2" ry="2"/><circle cx="9" cy="9" r="2"/><path d="m21 15-3.086-3.086a2 2 0 0 0-2.828 0L6 21"/>',
  code: '<polyline points="16 18 22 12 16 6"/><polyline points="8 6 2 12 8 18"/>',
  search: '<circle cx="11" cy="11" r="8"/><path d="m21 21-4.3-4.3"/>',
  shield: '<path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"/>',
  box: '<path d="M21 8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73l7 4a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16Z"/><path d="m3.3 7 8.7 5 8.7-5M12 22V12"/>',
  users: '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
  'git-branch': '<line x1="6" y1="3" x2="6" y2="15"/><circle cx="18" cy="6" r="3"/><circle cx="6" cy="18" r="3"/><path d="M18 9a9 9 0 0 1-9 9"/>',
  file: '<path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7Z"/><path d="M14 2v4a2 2 0 0 0 2 2h4"/>',
  clock: '<circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/>',
  'arrow-right': '<path d="M5 12h14"/><path d="m12 5 7 7-7 7"/>',
};

function _esc(s) {
  return String(s)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function _nonEmptyStr(v) {
  return typeof v === 'string' && v.trim() ? v.trim() : null;
}

function _scalarStr(v) {
  if (typeof v === 'string') return v.trim() ? v.trim() : null;
  if (typeof v === 'number' || typeof v === 'boolean') return String(v);
  return null;
}

function _renderIcon(name, forceDefault = false) {
  const key = _nonEmptyStr(name);
  if (!key && !forceDefault) return '';
  const resolved = key && Object.prototype.hasOwnProperty.call(ICON_PATHS, key) ? key : 'box';
  return `<span class="nf-uicard-ic" aria-hidden="true"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">${ICON_PATHS[resolved]}</svg></span>`;
}

function _arrowSvg(vertical = false) {
  return vertical
    ? '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 5v14"/><path d="m19 12-7 7-7-7"/></svg>'
    : '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M5 12h14"/><path d="m12 5 7 7-7 7"/></svg>';
}

function _validateAndNormalize(spec) {
  if (!spec || typeof spec !== 'object' || Array.isArray(spec)) return null;
  const type = _nonEmptyStr(spec.type);
  if (!type) return null;
  const title = _nonEmptyStr(spec.title);
  const cap = _nonEmptyStr(spec.cap);

  if (type === 'flow-h' || type === 'flow-v') {
    if (!Array.isArray(spec.steps) || spec.steps.length === 0 || spec.steps.length > MAX_FLOW_STEPS) return null;
    const steps = [];
    for (const st of spec.steps) {
      if (!st || typeof st !== 'object' || Array.isArray(st)) return null;
      const t = _nonEmptyStr(st.t);
      if (!t) return null;
      steps.push({ t, s: _nonEmptyStr(st.s), icon: _nonEmptyStr(st.icon) });
    }
    return { type, title, cap, steps };
  }

  if (type === 'tree') {
    if (!spec.root || typeof spec.root !== 'object' || Array.isArray(spec.root)) return null;
    const rootT = _nonEmptyStr(spec.root.t);
    if (!rootT || !Array.isArray(spec.children)) return null;
    const children = [];
    for (const ch of spec.children) {
      if (!ch || typeof ch !== 'object' || Array.isArray(ch)) return null;
      if (ch.children !== undefined) return null; // v0 strictly 2 levels
      const t = _nonEmptyStr(ch.t);
      if (!t) return null;
      children.push({ t, s: _nonEmptyStr(ch.s), icon: _nonEmptyStr(ch.icon) });
    }
    return {
      type,
      title,
      cap,
      root: { t: rootT, icon: _nonEmptyStr(spec.root.icon) },
      children,
    };
  }

  if (type === 'compare') {
    const parseCol = (col) => {
      if (!col || typeof col !== 'object' || Array.isArray(col)) return null;
      const t = _nonEmptyStr(col.t);
      if (!t || !Array.isArray(col.points) || col.points.length > MAX_COMPARE_POINTS) return null;
      const points = [];
      for (const p of col.points) {
        const s = _scalarStr(p);
        if (s) {
          points.push(s);
        } else if (p && typeof p === 'object' && !Array.isArray(p)) {
          const pt = _nonEmptyStr(p.t);
          if (!pt) return null;
          const ps = _nonEmptyStr(p.s);
          points.push(ps ? `${pt} (${ps})` : pt);
        } else {
          return null;
        }
      }
      return { t, s: _nonEmptyStr(col.s), icon: _nonEmptyStr(col.icon), points };
    };
    const left = parseCol(spec.left);
    const right = parseCol(spec.right);
    if (!left || !right) return null;
    return { type, title, cap, left, right };
  }

  if (type === 'kv') {
    if (!Array.isArray(spec.items) || spec.items.length === 0) return null;
    const items = [];
    for (const it of spec.items) {
      if (!it || typeof it !== 'object' || Array.isArray(it)) return null;
      const k = _nonEmptyStr(it.k);
      const v = _scalarStr(it.v);
      if (!k || !v) return null;
      items.push({ k, v, s: _nonEmptyStr(it.s) });
    }
    return { type, title, cap, items };
  }

  return null;
}

export function uicardToFallbackMarkdown(rawOrObj) {
  let obj = rawOrObj;
  if (typeof rawOrObj === 'string') {
    try { obj = JSON.parse(rawOrObj); } catch (_) { return null; }
  }
  const n = _validateAndNormalize(obj);
  if (!n) return null;

  const escCell = (s) => String(s).replace(/\|/g, '\\|').replace(/\r/g, '').replace(/\n/g, ' ');
  let body = '';
  if (n.type === 'flow-h' || n.type === 'flow-v') {
    body = n.steps
      .map((st, idx) => (st.s ? `${idx + 1}. **${st.t}** — ${st.s}` : `${idx + 1}. **${st.t}**`))
      .join('\n');
  } else if (n.type === 'tree') {
    const lines = [`- **${n.root.t}**`];
    for (const ch of n.children) {
      lines.push(ch.s ? `  - ${ch.t} — ${ch.s}` : `  - ${ch.t}`);
    }
    body = lines.join('\n');
  } else if (n.type === 'compare') {
    const rows = Math.max(n.left.points.length, n.right.points.length);
    const lines = [`| ${escCell(n.left.t)} | ${escCell(n.right.t)} |`, '|---|---|'];
    for (let i = 0; i < rows; i++) {
      const l = i < n.left.points.length ? escCell(n.left.points[i]) : '';
      const r = i < n.right.points.length ? escCell(n.right.points[i]) : '';
      lines.push(`| ${l} | ${r} |`);
    }
    body = lines.join('\n');
  } else if (n.type === 'kv') {
    const lines = ['| Key | Value |', '|---|---|'];
    for (const it of n.items) {
      const v = it.s ? `${it.v} (${it.s})` : it.v;
      lines.push(`| ${escCell(it.k)} | ${escCell(v)} |`);
    }
    body = lines.join('\n');
  }

  let out = '';
  if (n.title) out += `**${n.title}**\n\n`;
  out += body;
  if (n.cap) out += `\n\n> ${n.cap}`;
  return out;
}

export function renderUiCard(rawJson) {
  let parsed;
  try {
    parsed = JSON.parse(rawJson);
  } catch (_) {
    return null;
  }
  const n = _validateAndNormalize(parsed);
  if (!n) return null;

  let inner = '';
  if (n.type === 'flow-h') {
    const parts = [];
    n.steps.forEach((st, idx) => {
      if (idx > 0) parts.push(`<div class="nf-uicard-arrow" aria-hidden="true">${_arrowSvg(false)}</div>`);
      parts.push(
        `<div class="nf-uicard-step">` +
          `${_renderIcon(st.icon)}` +
          `<div class="nf-uicard-step-body">` +
            `<div class="nf-uicard-t">${_esc(st.t)}</div>` +
            (st.s ? `<div class="nf-uicard-s">${_esc(st.s)}</div>` : '') +
          `</div>` +
        `</div>`
      );
    });
    inner = `<div class="nf-uicard-flow-h">${parts.join('')}</div>`;
  } else if (n.type === 'flow-v') {
    const parts = [];
    n.steps.forEach((st, idx) => {
      if (idx > 0) parts.push(`<div class="nf-uicard-arrow" aria-hidden="true">${_arrowSvg(true)}</div>`);
      parts.push(
        `<div class="nf-uicard-step">` +
          `${_renderIcon(st.icon)}` +
          `<div class="nf-uicard-step-body">` +
            `<div class="nf-uicard-t">${_esc(st.t)}</div>` +
            (st.s ? `<div class="nf-uicard-s">${_esc(st.s)}</div>` : '') +
          `</div>` +
        `</div>`
      );
    });
    inner = `<div class="nf-uicard-flow-v">${parts.join('')}</div>`;
  } else if (n.type === 'tree') {
    const rootHtml =
      `<div class="nf-uicard-tree-root">` +
        `${_renderIcon(n.root.icon, true)}` +
        `<div class="nf-uicard-t">${_esc(n.root.t)}</div>` +
      `</div>`;
    const childrenHtml = n.children
      .map(
        (ch) =>
          `<div class="nf-uicard-tree-child">` +
            `${_renderIcon(ch.icon)}` +
            `<div class="nf-uicard-tree-child-body">` +
              `<div class="nf-uicard-t">${_esc(ch.t)}</div>` +
              (ch.s ? `<div class="nf-uicard-s">${_esc(ch.s)}</div>` : '') +
            `</div>` +
          `</div>`
      )
      .join('');
    inner = `${rootHtml}<div class="nf-uicard-tree-children">${childrenHtml}</div>`;
  } else if (n.type === 'compare') {
    const renderCol = (col, side) => {
      const pts = col.points.map((p) => `<li><span>${_esc(p)}</span></li>`).join('');
      return (
        `<div class="nf-uicard-col nf-uicard-col-${side}">` +
          `<div class="nf-uicard-col-head">` +
            `${_renderIcon(col.icon)}` +
            `<div>` +
              `<div class="nf-uicard-t">${_esc(col.t)}</div>` +
              (col.s ? `<div class="nf-uicard-s">${_esc(col.s)}</div>` : '') +
            `</div>` +
          `</div>` +
          (pts ? `<ul class="nf-uicard-points">${pts}</ul>` : '') +
        `</div>`
      );
    };
    inner = `<div class="nf-uicard-compare">${renderCol(n.left, 'left')}${renderCol(n.right, 'right')}</div>`;
  } else if (n.type === 'kv') {
    const itemsHtml = n.items
      .map(
        (it) =>
          `<div class="nf-uicard-kv-item">` +
            `<div class="nf-uicard-kv-k">${_esc(it.k)}</div>` +
            `<div class="nf-uicard-kv-v">${_esc(it.v)}</div>` +
            (it.s ? `<div class="nf-uicard-s">${_esc(it.s)}</div>` : '') +
          `</div>`
      )
      .join('');
    inner = `<div class="nf-uicard-kv">${itemsHtml}</div>`;
  }

  const titleHtml = n.title ? `<div class="nf-uicard-title">${_esc(n.title)}</div>` : '';
  const capHtml = n.cap ? `<div class="nf-uicard-cap">${_esc(n.cap)}</div>` : '';
  const fallbackMarkdown = uicardToFallbackMarkdown(n);
  const html = `<div class="nf-uicard" data-uicard-type="${_esc(n.type)}">${titleHtml}${inner}${capHtml}</div>`;
  return { html, type: n.type, fallbackMarkdown };
}
