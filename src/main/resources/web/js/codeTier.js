// codeTier.js — Volume-based code preview tiering (desktop vs mobile).
//
// Single source of truth for deciding whether a Monaco-backed text file opens
// in 'full' mode or 'lite' mode (large-code-tier batch, 2026-12-11):
//   - Desktop (< 512 KiB): 'full'
//   - Mobile  (< 128 KiB): 'full' (calibrated: 5k-line ~200KB+ files enter lite
//     on mobile to avoid main-thread jank while remaining full on desktop)
//   - [threshold, 8 MiB]: 'lite' (same editable Monaco + save pipeline, heavy
//     render features disabled; one-click switch back to full mode)
//   - > 8 MiB: handled upstream by stream descriptor -> largeTextViewer (unchanged)

export const DESKTOP_LITE_THRESHOLD_BYTES = 512 * 1024;
export const MOBILE_LITE_THRESHOLD_BYTES = 128 * 1024;

/**
 * Detect whether the current viewport/layer is mobile.
 * @returns {boolean}
 */
export function isMobileCodeTierViewport() {
  if (typeof document !== 'undefined' && document.body?.classList?.contains('mobile-layer')) {
    return true;
  }
  if (typeof window !== 'undefined' && typeof window.innerWidth === 'number' && window.innerWidth > 0) {
    return window.innerWidth <= 768;
  }
  return false;
}

/**
 * Return the byte threshold for entering Monaco lite mode on the current viewport.
 * @param {boolean} [mobile]
 * @returns {number}
 */
export function getCodeLiteThresholdBytes(mobile = isMobileCodeTierViewport()) {
  return mobile ? MOBILE_LITE_THRESHOLD_BYTES : DESKTOP_LITE_THRESHOLD_BYTES;
}

/**
 * Measure byte size from ctx/opts (`size` when available, otherwise UTF-8 byte length of `content`).
 * @param {{ size?: number, content?: string } | null | undefined} opts
 * @returns {number}
 */
export function measureCodeByteSize(opts) {
  if (!opts) return 0;
  if (typeof opts.size === 'number' && Number.isFinite(opts.size) && opts.size > 0) {
    return opts.size;
  }
  if (typeof opts.content === 'string' && opts.content.length > 0) {
    if (typeof TextEncoder !== 'undefined') {
      return new TextEncoder().encode(opts.content).length;
    }
    return opts.content.length;
  }
  return 0;
}

/**
 * Resolve the Monaco tier ('full' | 'lite') for a file context.
 * @param {{ size?: number, content?: string, liteMode?: boolean, forceFullMode?: boolean } | null | undefined} opts
 * @param {boolean} [mobile]
 * @returns {'full' | 'lite'}
 */
export function resolveCodeTier(opts, mobile = isMobileCodeTierViewport()) {
  if (!opts) return 'full';
  if (opts.forceFullMode === true || opts.liteMode === false) return 'full';
  if (opts.liteMode === true) return 'lite';
  const bytes = measureCodeByteSize(opts);
  return bytes >= getCodeLiteThresholdBytes(mobile) ? 'lite' : 'full';
}

/**
 * Format byte size for the lite-mode notice pill.
 * @param {number} bytes
 * @returns {string}
 */
export function formatCodeByteSize(bytes) {
  if (!Number.isFinite(bytes) || bytes <= 0) return '';
  if (bytes >= 1024 * 1024) {
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  }
  return `${Math.max(1, Math.round(bytes / 1024))} KB`;
}
