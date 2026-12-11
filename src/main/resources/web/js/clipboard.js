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
function execCommandCopy(str, doc) {
  if (!doc || typeof doc.createElement !== 'function' || typeof doc.execCommand !== 'function') {
    return false;
  }
  const host = doc.body || doc.documentElement;
  if (!host) return false;

  const ta = doc.createElement('textarea');
  ta.value = str;
  ta.setAttribute('aria-hidden', 'true');
  ta.setAttribute('tabindex', '-1');
  ta.style.position = 'fixed';
  ta.style.top = '0';
  ta.style.left = '0';
  ta.style.width = '2px';
  ta.style.height = '2px';
  ta.style.padding = '0';
  ta.style.border = '0';
  ta.style.outline = 'none';
  ta.style.boxShadow = 'none';
  ta.style.background = 'transparent';
  ta.style.opacity = '0';
  ta.style.pointerEvents = 'none';
  ta.style.fontSize = '16px';
  host.appendChild(ta);

  const sel = typeof doc.getSelection === 'function' ? doc.getSelection() : null;
  const savedRanges = [];
  if (sel && sel.rangeCount > 0) {
    for (let i = 0; i < sel.rangeCount; i += 1) {
      savedRanges.push(sel.getRangeAt(i).cloneRange());
    }
  }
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
    if (sel) {
      try {
        sel.removeAllRanges();
        for (const r of savedRanges) sel.addRange(r);
      } catch { /* ignore */ }
    }
    if (prevFocus && typeof prevFocus.focus === 'function') {
      try { prevFocus.focus({ preventScroll: true }); } catch { /* ignore */ }
    }
  }
}

function isLikelyIosSafari(nav) {
  if (!nav || typeof nav.userAgent !== 'string') return false;
  const ua = nav.userAgent;
  return /iP(?:ad|hone|od)/.test(ua) || (/\bMacintosh\b/.test(ua) && typeof nav.maxTouchPoints === 'number' && nav.maxTouchPoints > 1);
}

export async function copyToClipboard(text, env = {}) {
  const str = String(text ?? '');
  const nav = env.navigatorObj !== undefined
    ? env.navigatorObj
    : (typeof navigator !== 'undefined' ? navigator : null);
  const doc = env.documentObj !== undefined
    ? env.documentObj
    : (typeof document !== 'undefined' ? document : null);
  const secure = typeof window === 'undefined' || window.isSecureContext !== false;

  if (secure && nav && nav.clipboard && typeof nav.clipboard.writeText === 'function') {
    try {
      await nav.clipboard.writeText(str);
      return true;
    } catch {
      // 非安全上下文 / 权限被拒时继续走 execCommand 回退
    }
  }

  return execCommandCopy(str, doc);
}

/**
 * 富文本剪贴板写入助手（用于 Markdown 表格等同时需要 text/plain 与 text/html 的场景）：
 *   1. 若环境支持 `navigator.clipboard.write` + `ClipboardItem` + `Blob`，同时写入
 *      `text/plain`（标准 GFM Markdown）与 `text/html`（干净 HTML 表格）；
 *   2. 不支持、iOS Safari 或抛错时优雅降级到 `copyToClipboard(text, env)`（`writeText` + `execCommand`）。
 *
 * @param {string} text
 * @param {string} html
 * @param {{ navigatorObj?: any, documentObj?: Document, ClipboardItemCtor?: any }} [env]
 * @returns {Promise<boolean>}
 */
export async function copyRichToClipboard(text, html, env = {}) {
  const str = String(text ?? '');
  const htmlStr = String(html ?? '');
  const nav = env.navigatorObj !== undefined
    ? env.navigatorObj
    : (typeof navigator !== 'undefined' ? navigator : null);
  const ClipboardItemImpl = env.ClipboardItemCtor !== undefined
    ? env.ClipboardItemCtor
    : (typeof ClipboardItem !== 'undefined' ? ClipboardItem : null);
  const secure = typeof window === 'undefined' || window.isSecureContext !== false;

  if (
    secure
    && !isLikelyIosSafari(nav)
    && nav
    && nav.clipboard
    && typeof nav.clipboard.write === 'function'
    && typeof ClipboardItemImpl === 'function'
    && typeof Blob === 'function'
  ) {
    try {
      /** @type {Record<string, Blob>} */
      const itemData = {
        'text/plain': new Blob([str], { type: 'text/plain' }),
      };
      if (htmlStr) {
        itemData['text/html'] = new Blob([htmlStr], { type: 'text/html' });
      }
      await nav.clipboard.write([new ClipboardItemImpl(itemData)]);
      return true;
    } catch {
      // 不支持或非安全上下文被拒时降级到纯文本写入
    }
  }

  return copyToClipboard(str, env);
}
