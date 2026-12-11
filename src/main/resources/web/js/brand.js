// brand.js - Single source of truth for product branding on the frontend.
//
// The gateway injects window.__BRAND__ into <head> before any module loads
// (server-side rendering of index.html). The fallback below is the ONLY
// hardcoded brand value allowed under web/ (whitelist) - it keeps the UI
// correct when the page is served without the gateway (static file server,
// tests, worktree previews).

/**
 * @typedef {Object} Brand
 * @property {string} productName  Display name, e.g. "Stand"
 * @property {string} lowerName    Lowercase identifier, e.g. "stand"
 * @property {string} domain       Display-only product domain. NEVER build a
 *   URL from this: brand.conf ships the placeholder `neblink.example` and the
 *   server contract (StaticRoutes.brandScriptTag) declares the field
 *   display-only. Use `getProfileUrl()` / a dedicated injected URL field for
 *   anything navigable.
 * @property {string} [homeDirName] User home directory name, e.g. ".nebflow".
 *   Optional: injected by the gateway from batch 3 onward; absent in older
 *   gateways and static-server contexts, so call sites must fall back to
 *   the legacy literal '.nebflow'.
 * @property {string} [profileUrl] Absolute https URL of the account profile
 *   page (login-chain fix 2026-09-01). Optional: gateways that predate the
 *   field omit it, so read it through getProfileUrl().
 * @property {string} [name] Short display name slot (console switch batch
 *   2026-10-15). Optional: absent on older gateways — read sites fall back
 *   to the literal below (or to productName semantics). Consumed by the
 *   avatar-letter slot; NOT a replacement for productName in UI copy.
 * @property {string} [logoUrl] Console logo asset reference, bright variant
 *   (same batch). Reference slot only — an <img> source, never a URL builder.
 * @property {string} [logoDarkUrl] Console logo asset reference, dark
 *   (prefers-color-scheme) variant.
 */

/** @type {Brand} */
const fallback = {
  productName: 'stand',
  lowerName: 'stand',
  domain: 'mystand.space',
  name: 'stand',
  logoUrl: '/brand/releases/71a456e2d388b27e/symbol-light.svg',
  logoDarkUrl: '/brand/releases/71a456e2d388b27e/symbol-dark.svg'
};

const injected = /** @type {Window & { __BRAND__?: Brand }} */ (window).__BRAND__;

/** @type {Brand} */
export const brand = Object.freeze(injected || fallback);

/**
 * Account profile page URL.
 *
 * WHY a dedicated field instead of `https://${brand.domain}/profile`: `domain`
 * carries the brand.conf placeholder (`neblink.example`), so the old
 * string-built link opened a domain that does not resolve — the client's
 * "profile page is broken" report (login-chain analysis 2026-09-01, §3
 * item 1). The gateway now injects the real URL as `__BRAND__.profileUrl`;
 * this helper is the only place the frontend decides what that URL is.
 *
 * Only absolute https values are honoured — the result goes into
 * window.open(), so a javascript:/data: value must never be navigable.
 * Fallback (older gateway, static file server, worktree preview) is the live
 * product profile page, verified reachable in the same analysis.
 *
 * Landing-URL hint (`from=client`, gateway<->site session handoff 案 3,
 * 2026-09-15): the client marks the visit as coming from the desktop client, so
 * the site can recognise "arrived from the client" instead of showing its
 * sign-in wall. The hint is NOT a credential — no token, no session, nothing
 * verifiable: the worst a forged hint can do is send a visitor to the site's
 * own hosted login page.
 *
 * 🔴 Cross-repo contract name, do not rename or add siblings: `from=client`.
 * This helper is the landing URL's ONLY source, so every entry point (Activity
 * Bar avatar, settings avatar entry) carries the identical parameter by
 * construction.
 */
const PROFILE_URL_FALLBACK = 'https://mystand.space/profile';

/** Cross-repo contract (🔴 逐字 = `from=client`): landing-URL hint param + value. */
const FROM_CLIENT_PARAM = 'from';
const FROM_CLIENT_VALUE = 'client';

export function getProfileUrl() {
  const raw = /** @type {Brand} */ (brand).profileUrl;
  const url = typeof raw === 'string' && raw.startsWith('https://') ? raw : PROFILE_URL_FALLBACK;
  try {
    const parsed = new URL(url);
    // Idempotent: an operator-configured URL that already carries the hint
    // keeps its own value instead of gaining a duplicate parameter.
    if (parsed.searchParams.get(FROM_CLIENT_PARAM) !== FROM_CLIENT_VALUE) {
      parsed.searchParams.set(FROM_CLIENT_PARAM, FROM_CLIENT_VALUE);
    }
    return parsed.toString();
  } catch {
    // Unreachable for the https values admitted above; never break the entry.
    return url;
  }
}

/**
 * Website home URL — the product's official site root.
 *
 * Used by the profile page's avatar entry (profile-complete batch, 2026-11-18:
 * "tapping the avatar on the profile page opens the official website"). Author
 * wording names the bare origin, so no path and no landing hint are appended.
 *
 * Same provenance discipline as `getProfileUrl()` / `getWebsiteLoginUrl()`:
 * only an absolute https value is honoured, and the origin is derived from the
 * injected profile URL rather than `brand.domain` (which ships the brand.conf
 * placeholder `neblink.example`). Fallback = the live product origin.
 */
const HOME_URL_FALLBACK = 'https://mystand.space';
export const HOME_URL = HOME_URL_FALLBACK;

export function getHomeUrl() {
  const raw = /** @type {Brand} */ (brand).profileUrl;
  if (typeof raw === 'string' && raw.startsWith('https://')) {
    try {
      return new URL(raw).origin;
    } catch {
      // fall through to the static fallback
    }
  }
  return HOME_URL_FALLBACK;
}

/**
 * Website sign-in URL for the console gate ("sign in via the website").
 *
 * The website session is the console's other front door: the site mints a
 * one-time console ticket for the account's bound host and navigates back
 * into the console (/portal route), so a fresh device never has to paste a
 * ticket by hand. The link itself carries no credential — minting requires
 * the website session, and a minted ticket is single-use.
 *
 * The origin is derived from the injected profile URL (same source the
 * profile entry uses), never from `brand.domain` (which carries the
 * brand.conf placeholder). The `from=client` hint is deliberately NOT set:
 * that contract marks desktop-client profile entries, not console-gate
 * returns; the `next=%2Fportal` target is what carries the user back.
 */
const WEBSITE_LOGIN_FALLBACK = 'https://mystand.space/login?next=%2Fportal';

export function getWebsiteLoginUrl() {
  const raw = /** @type {Brand} */ (brand).profileUrl;
  if (typeof raw === 'string' && raw.startsWith('https://')) {
    try {
      return `${new URL(raw).origin}/login?next=%2Fportal`;
    } catch {
      // fall through to the static fallback
    }
  }
  return WEBSITE_LOGIN_FALLBACK;
}

/**
 * Apply branding to document chrome (the tab title). index.html ships a
 * neutral empty <title>; this sets the real one. There are no brand-bearing
 * meta tags (description/og:title) in index.html at this time.
 * Called at the earliest point in main.js so the title is correct ASAP.
 *
 * The tab title brand token is UPPERCASE (rendered from lowerName via
 * toUpperCase, e.g. "STAND") per author ruling「所有的客户端网页标签的
 * STAND 都要用这个大写」— this supersedes the 2026-08-25 19:18 lowercase
 * ruling. The transform is display-only at this one call site: lowerName
 * keeps its lowercase semantics everywhere else (storage keys, jar names).
 */
export function initBranding() {
  document.title = brand.lowerName.toUpperCase();
  // Clear obsolete per-browser artwork overrides; the project owns the selection.
  try { localStorage.removeItem('stand_logo_choice'); } catch { /* Optional storage. */ }
}

// ── 官方横排 lockup（mobile-mockup-375 v3④ · 登录卡）────────────────────
// 集中源 = src/main/resources/web/brand/stand/illustrator/svg/
// stand-horizontal-compact-black.svg（原文件 innerSVG 逐字节，fill 换
// currentColor 随主题亮/暗 —— img 引用做不到继承色，故按样张 v3④ 同款内联）。
// viewBox 1219.03×224.41 与源文件一致；消费方自带展示尺寸（width/height）。
const STAND_LOCKUP_INNER = '<g transform="translate(12.00,12.00) scale(0.640000)" fill="currentColor" fill-rule="evenodd"><path d="M 22.96,167.53 L 27.19,174.53 L 32.46,179.99 L 37.46,183.80 L 46.46,188.91 L 58.46,193.82 L 68.46,196.76 L 90.46,200.79 L 102.46,201.93 L 121.46,202.18 L 150.46,199.84 L 174.46,194.71 L 186.46,190.82 L 198.46,185.85 L 206.46,181.86 L 206.46,180.81 L 185.46,183.98 L 174.46,184.80 L 160.46,184.79 L 142.46,182.69 L 127.46,177.99 L 119.03,172.53 L 115.30,168.53 L 113.11,164.53 L 112.05,160.53 L 112.04,155.53 L 115.16,145.53 L 118.19,140.53 L 123.13,134.53 L 134.46,124.20 L 145.46,116.23 L 165.46,104.32 L 198.46,88.22 L 237.46,72.24 L 291.46,53.27 L 336.36,39.53 L 347.46,31.86 L 386.55,0.53 L 385.46,0.00 L 373.46,0.20 L 344.46,2.29 L 316.46,6.40 L 278.46,14.36 L 244.46,23.31 L 199.46,37.41 L 164.46,50.21 L 133.46,63.25 L 102.46,78.21 L 80.46,90.35 L 60.46,103.21 L 44.46,115.98 L 33.21,127.53 L 28.07,134.53 L 24.31,141.53 L 22.08,147.53 L 20.95,154.53 L 21.13,161.53 Z M 0.00,312.53 L 1.46,313.15 L 12.46,312.94 L 42.46,310.78 L 77.46,305.78 L 117.46,297.83 L 159.46,287.80 L 191.46,278.79 L 225.46,267.89 L 255.46,256.74 L 286.46,242.70 L 304.46,232.86 L 320.46,221.84 L 329.91,213.53 L 338.81,203.53 L 344.83,192.53 L 346.62,185.53 L 346.85,180.53 L 345.82,173.53 L 341.66,165.53 L 336.25,159.53 L 327.46,153.14 L 320.46,149.27 L 308.46,144.37 L 298.46,141.24 L 273.46,136.23 L 246.46,134.53 L 219.46,136.21 L 193.46,141.31 L 172.46,148.35 L 158.21,155.53 L 158.46,156.42 L 186.46,152.28 L 203.46,151.98 L 221.46,154.13 L 229.46,156.24 L 236.46,159.04 L 244.46,164.18 L 249.69,170.53 L 251.73,178.53 L 249.76,187.53 L 242.62,197.53 L 230.46,207.68 L 211.46,218.93 L 192.46,227.86 L 170.46,236.75 L 147.46,244.88 L 99.46,259.83 L 49.46,274.05 L 42.46,278.25 Z"/></g><g transform="translate(283.39,44.61) scale(1.000000)" fill="currentColor" fill-rule="evenodd"><path d="M 544.59,124.16 L 454.52,1.16 L 433.31,0.00 L 420.31,0.74 L 337.45,103.16 L 319.12,124.16 L 320.31,124.71 L 362.31,124.05 L 433.04,35.16 L 436.31,32.11 L 505.31,123.73 L 543.31,124.72 Z M 181.48,104.16 L 183.66,98.16 L 184.53,92.16 L 184.57,78.16 L 183.67,72.16 L 181.55,66.16 L 178.50,61.16 L 174.31,56.75 L 168.31,52.72 L 161.31,49.75 L 150.31,47.86 L 62.31,47.89 L 59.31,47.27 L 55.15,44.16 L 53.98,42.16 L 53.00,37.16 L 54.05,33.16 L 56.31,30.34 L 58.31,28.81 L 62.31,27.57 L 153.31,27.19 L 184.31,2.51 L 184.87,1.16 L 153.31,0.34 L 51.31,0.78 L 42.31,2.88 L 33.31,7.95 L 28.31,12.10 L 24.81,16.16 L 20.12,24.16 L 18.86,28.16 L 18.15,34.16 L 18.10,45.16 L 18.81,50.16 L 22.03,59.16 L 27.62,66.16 L 35.31,71.41 L 41.31,73.60 L 47.31,74.71 L 138.31,75.11 L 142.31,75.68 L 146.31,77.81 L 148.63,81.16 L 149.47,85.16 L 148.63,90.16 L 146.86,93.16 L 144.31,95.48 L 139.31,96.84 L 36.31,97.48 L 0.00,124.16 L 1.31,124.79 L 152.31,124.01 L 162.31,121.50 L 169.31,117.39 L 176.31,111.12 Z M 182.06,27.16 L 255.31,27.41 L 257.45,28.16 L 257.51,134.16 L 258.31,135.20 L 288.60,107.16 L 288.80,28.16 L 290.31,27.45 L 341.31,27.40 L 368.00,1.16 L 367.31,0.50 L 205.31,0.53 L 182.24,26.16 Z M 726.38,124.16 L 726.31,0.98 L 711.31,0.24 L 696.31,0.56 L 695.06,1.16 L 695.01,87.16 L 694.31,88.01 L 584.31,1.75 L 580.31,0.80 L 555.31,0.46 L 554.03,1.16 L 554.31,123.95 L 583.31,124.29 L 584.62,123.16 L 584.65,44.16 L 585.31,42.80 L 692.31,123.47 L 694.31,124.50 L 725.31,124.76 Z M 921.76,98.16 L 923.64,91.16 L 923.55,32.16 L 921.47,26.16 L 914.58,15.16 L 908.31,8.01 L 901.31,3.10 L 895.31,1.02 L 888.31,0.38 L 737.31,0.57 L 736.67,1.16 L 753.62,19.16 L 753.58,123.16 L 754.31,124.32 L 883.31,124.24 L 889.31,123.46 L 897.31,120.45 L 905.31,115.38 L 914.65,107.16 Z M 886.66,87.16 L 883.31,91.34 L 879.31,94.49 L 870.31,97.31 L 786.90,97.16 L 786.02,95.16 L 786.05,28.16 L 788.31,27.40 L 869.31,27.42 L 876.31,28.79 L 880.31,30.88 L 886.43,37.16 L 888.52,42.16 L 888.96,45.16 L 888.98,79.16 Z"/></g>';

/** 官方横排 lockup 的内联 SVG（fill=currentColor 随主题）。 */
export function standLockupSvg() {
  return `<svg class="stand-lockup" viewBox="0 0 1219.03 224.41" role="img" aria-label="${brand.lowerName}">${STAND_LOCKUP_INNER}</svg>`;
}

const STAND_SYMBOL_INNER =
  '<g transform="translate(8.00,8.00) scale(1.000000)" fill="currentColor" fill-rule="evenodd">' +
  '<path d="M 22.96,167.53 L 27.19,174.53 L 32.46,179.99 L 37.46,183.80 L 46.46,188.91 L 58.46,193.82 L 68.46,196.76 L 90.46,200.79 L 102.46,201.93 L 121.46,202.18 L 150.46,199.84 L 174.46,194.71 L 186.46,190.82 L 198.46,185.85 L 206.46,181.86 L 206.46,180.81 L 185.46,183.98 L 174.46,184.80 L 160.46,184.79 L 142.46,182.69 L 127.46,177.99 L 119.03,172.53 L 115.30,168.53 L 113.11,164.53 L 112.05,160.53 L 112.04,155.53 L 115.16,145.53 L 118.19,140.53 L 123.13,134.53 L 134.46,124.20 L 145.46,116.23 L 165.46,104.32 L 198.46,88.22 L 237.46,72.24 L 291.46,53.27 L 336.36,39.53 L 347.46,31.86 L 386.55,0.53 L 385.46,0.00 L 373.46,0.20 L 344.46,2.29 L 316.46,6.40 L 278.46,14.36 L 244.46,23.31 L 199.46,37.41 L 164.46,50.21 L 133.46,63.25 L 102.46,78.21 L 80.46,90.35 L 60.46,103.21 L 44.46,115.98 L 33.21,127.53 L 28.07,134.53 L 24.31,141.53 L 22.08,147.53 L 20.95,154.53 L 21.13,161.53 Z M 0.00,312.53 L 1.46,313.15 L 12.46,312.94 L 42.46,310.78 L 77.46,305.78 L 117.46,297.83 L 159.46,287.80 L 191.46,278.79 L 225.46,267.89 L 255.46,256.74 L 286.46,242.70 L 304.46,232.86 L 320.46,221.84 L 329.91,213.53 L 338.81,203.53 L 344.83,192.53 L 346.62,185.53 L 346.85,180.53 L 345.82,173.53 L 341.66,165.53 L 336.25,159.53 L 327.46,153.14 L 320.46,149.27 L 308.46,144.37 L 298.46,141.24 L 273.46,136.23 L 246.46,134.53 L 219.46,136.21 L 193.46,141.31 L 172.46,148.35 L 158.21,155.53 L 158.46,156.42 L 186.46,152.28 L 203.46,151.98 L 221.46,154.13 L 229.46,156.24 L 236.46,159.04 L 244.46,164.18 L 249.69,170.53 L 251.73,178.53 L 249.76,187.53 L 242.62,197.53 L 230.46,207.68 L 211.46,218.93 L 192.46,227.86 L 170.46,236.75 L 147.46,244.88 L 99.46,259.83 L 49.46,274.05 L 42.46,278.25 Z"/>' +
  '</g>';

/** 官方 Stand 标志内联 SVG（fill=currentColor 随主题，零网络请求，彻底避免 classpath/dist 错位导致的 404 破图）。 */
export function standSymbolSvg({ className = 'stand-symbol', size = 15, label = '' } = {}) {
  const aria = label ? ` role="img" aria-label="${label}"` : ' aria-hidden="true"';
  return `<svg class="${className}" width="${size}" height="${size}" viewBox="0 0 402.55 329.15" focusable="false"${aria}>${STAND_SYMBOL_INNER}</svg>`;
}
