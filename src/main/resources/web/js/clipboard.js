/**
 * 剪贴板写入助手：
 *   1. 优先使用安全上下文的 `navigator.clipboard.writeText(text)`；
 *   2. 局域网 IP / http 非安全上下文导致 `navigator.clipboard` 缺失或抛错时，
 *      回退到隐藏 `<textarea>` + `document.execCommand('copy')`。
 *
 * 零外部依赖，可在浏览器与 Node 单测中直接导入复用。
 *
 * @param {string} text
 * @param {{ navigatorObj?: any, documentObj?: Document }} [env]
 * @returns {Promise<boolean>}
 */
export async function copyToClipboard(text, env = {}) {
  const str = String(text ?? '');
  const nav = env.navigatorObj !== undefined
    ? env.navigatorObj
    : (typeof navigator !== 'undefined' ? navigator : null);
  const doc = env.documentObj !== undefined
    ? env.documentObj
    : (typeof document !== 'undefined' ? document : null);

  if (nav && nav.clipboard && typeof nav.clipboard.writeText === 'function') {
    try {
      await nav.clipboard.writeText(str);
      return true;
    } catch {
      // 非安全上下文 / 权限被拒时继续走 execCommand 回退
    }
  }

  if (!doc || typeof doc.createElement !== 'function' || typeof doc.execCommand !== 'function') {
    return false;
  }

  const host = doc.body || doc.documentElement;
  if (!host) return false;

  const ta = doc.createElement('textarea');
  ta.value = str;
  ta.setAttribute('readonly', '');
  ta.style.position = 'fixed';
  ta.style.top = '-9999px';
  ta.style.left = '-9999px';
  ta.style.opacity = '0';
  host.appendChild(ta);

  const prevFocus = /** @type {HTMLElement | null} */ (doc.activeElement);
  try {
    if (typeof ta.focus === 'function') ta.focus({ preventScroll: true });
    if (typeof ta.select === 'function') ta.select();
    if (typeof ta.setSelectionRange === 'function') ta.setSelectionRange(0, str.length);
    return Boolean(doc.execCommand('copy'));
  } catch {
    return false;
  } finally {
    ta.remove();
    if (prevFocus && typeof prevFocus.focus === 'function') {
      try { prevFocus.focus({ preventScroll: true }); } catch { /* ignore */ }
    }
  }
}
