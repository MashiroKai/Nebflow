// executorIcons.js — per-executor logo marks for the unified delegate face
// (executor-registry batch, 2026-10-03; icon-native batch 2026-10-10).
//
// Asset policy (icon-native batch): where an official/native mark exists it is
// referenced as a LOCAL, self-hosted asset — no hand-drawn approximations, zero
// runtime external links. Provenance registry: web/vendor/logos/README.md.
//   nebflow/stand/builtin → official Stand symbol (brand/releases/71a456e2d388b27e/
//                  symbol-light.svg path, fill→currentColor for zero-404 inline
//                  rendering & theme parity, matching brand.js standLockupSvg)
//   claude-code  → vendor/logos/claude-code.svg (simple-icons slug `claudecode`)
//   codex        → vendor/logos/codex.svg (simple-icons v13 slug `openai`,
//                  fill→currentColor for theme parity)
//   zcode        → NO public official logo (simple-icons 404) — legacy in-house
//                  Z monogram kept until an official asset exists (declared)
//   hermes       → NO applicable official logo (simple-icons `hermes` is an
//                  unrelated brand) — legacy in-house wing monogram kept (declared)
//
// Every consumer (bgAgents.js, taskList.js, delegateChainView.js, executorsPanel.js)
// goes through executorIcon() — swapping the mark here propagates to all faces.

/** Official Stand symbol inner SVG (from brand/releases/71a456e2d388b27e/symbol-light.svg, fill=currentColor). */
const STAND_SYMBOL_INNER =
  '<g transform="translate(8.00,8.00) scale(1.000000)" fill="currentColor" fill-rule="evenodd">' +
  '<path d="M 22.96,167.53 L 27.19,174.53 L 32.46,179.99 L 37.46,183.80 L 46.46,188.91 L 58.46,193.82 L 68.46,196.76 L 90.46,200.79 L 102.46,201.93 L 121.46,202.18 L 150.46,199.84 L 174.46,194.71 L 186.46,190.82 L 198.46,185.85 L 206.46,181.86 L 206.46,180.81 L 185.46,183.98 L 174.46,184.80 L 160.46,184.79 L 142.46,182.69 L 127.46,177.99 L 119.03,172.53 L 115.30,168.53 L 113.11,164.53 L 112.05,160.53 L 112.04,155.53 L 115.16,145.53 L 118.19,140.53 L 123.13,134.53 L 134.46,124.20 L 145.46,116.23 L 165.46,104.32 L 198.46,88.22 L 237.46,72.24 L 291.46,53.27 L 336.36,39.53 L 347.46,31.86 L 386.55,0.53 L 385.46,0.00 L 373.46,0.20 L 344.46,2.29 L 316.46,6.40 L 278.46,14.36 L 244.46,23.31 L 199.46,37.41 L 164.46,50.21 L 133.46,63.25 L 102.46,78.21 L 80.46,90.35 L 60.46,103.21 L 44.46,115.98 L 33.21,127.53 L 28.07,134.53 L 24.31,141.53 L 22.08,147.53 L 20.95,154.53 L 21.13,161.53 Z M 0.00,312.53 L 1.46,313.15 L 12.46,312.94 L 42.46,310.78 L 77.46,305.78 L 117.46,297.83 L 159.46,287.80 L 191.46,278.79 L 225.46,267.89 L 255.46,256.74 L 286.46,242.70 L 304.46,232.86 L 320.46,221.84 L 329.91,213.53 L 338.81,203.53 L 344.83,192.53 L 346.62,185.53 L 346.85,180.53 L 345.82,173.53 L 341.66,165.53 L 336.25,159.53 L 327.46,153.14 L 320.46,149.27 L 308.46,144.37 L 298.46,141.24 L 273.46,136.23 L 246.46,134.53 L 219.46,136.21 L 193.46,141.31 L 172.46,148.35 L 158.21,155.53 L 158.46,156.42 L 186.46,152.28 L 203.46,151.98 L 221.46,154.13 L 229.46,156.24 L 236.46,159.04 L 244.46,164.18 L 249.69,170.53 L 251.73,178.53 L 249.76,187.53 L 242.62,197.53 L 230.46,207.68 L 211.46,218.93 L 192.46,227.86 L 170.46,236.75 L 147.46,244.88 L 99.46,259.83 L 49.46,274.05 L 42.46,278.25 Z"/>' +
  '</g>';

/** Local asset marks: executor id → asset reference (self-hosted, no CDN). */
const BRAND_ASSET = {
  'claude-code': { src: 'vendor/logos/claude-code.svg' },
  codex: { src: 'vendor/logos/codex.svg' },
};

/**
 * SVG/img mark for an executor id. Returns an HTML string.
 * @param {string} id executor id (nebflow | stand | builtin | zcode | claude-code | codex | hermes)
 * @param {number} [size=18] rendered square size in px
 */
export function executorIcon(id, size = 18) {
  const s = size;
  const key = String(id || '').trim().toLowerCase();
  const asset = BRAND_ASSET[key];
  const wrap = (inner) =>
    `<span class="executor-icon executor-icon-${esc(key)}" aria-hidden="true">${inner}</span>`;
  if (asset) {
    // Official mark = local <img> (asset bytes live in the repo; the
    // renderer fetches them same-origin — zero external links).
    return wrap(`<img src="${asset.src}" alt="" width="${s}" height="${s}" draggable="false">`);
  }
  const svg = (inner, vb = '0 0 24 24') =>
    `<svg width="${s}" height="${s}" viewBox="${vb}" fill="none" aria-hidden="true">${inner}</svg>`;
  switch (key) {
    case 'nebflow':
    case 'stand':
    case 'builtin':
      return wrap(svg(STAND_SYMBOL_INNER, '0 0 402.55 329.15'));
    case 'zcode':
      // Legacy in-house mark — no public official ZCode logo found (declared).
      return wrap(
        svg(
          `<rect x="3" y="3" width="18" height="18" rx="5" stroke="#10b981" stroke-width="2"/>
           <path d="M8.2 8.4h7.6L8.6 15.6h7.2" stroke="#10b981" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>`
        )
      );
    case 'hermes':
      // Legacy in-house mark — no applicable official logo (declared).
      return wrap(
        svg(
          `<g stroke="#0ea5e9" stroke-width="2.2" stroke-linecap="round">
             <path d="M7.5 4.5v15"/><path d="M16.5 4.5v15"/><path d="M7.5 12h9"/>
             <path d="M16.5 7.2c2.6 0 4.2-.9 5-2.2" stroke-width="1.9"/>
           </g>`
        )
      );
    default:
      // unknown executor: neutral gear-dot
      return wrap(
        svg(
          `<circle cx="12" cy="12" r="8" stroke="currentColor" stroke-width="2" stroke-dasharray="3 3"/>
           <circle cx="12" cy="12" r="2.4" fill="currentColor"/>`
        )
      );
  }
}

function esc(str) {
  return String(str ?? '').replace(/[&<>"']/g, c => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
  ));
}
