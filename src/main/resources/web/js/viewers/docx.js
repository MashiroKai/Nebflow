// viewers/docx.js — DOCX viewer (mammoth.js, lazily loaded).
// Migrated verbatim from fileViewers.js (viewDocx).

import { publish as publishCanvasNotice, renderCanvasError } from '../canvasNotify.js';
import { reMint } from '../nfTicket.js';
import { nfViewerUrl } from '../nfFileCache.js';
import { tryOfficeConvert, revokePaneBlobUrls } from './pptx.js';

/** DOCX viewer — fetch binary, convert to HTML via mammoth.js
 *
 *  `objectUrl` = 附件预览腿（attachmentPreview.js）：整件字节已由应用内鉴权路由取回，
 *  blob: URL 直接交给 mammoth（fetch 后 `arrayBuffer()`），无本机路径 ⇒ 不触票据链。
 *  与 `pdf.js` / `image.js` 的 `objectUrl` 腿**同构**（同一模式，非第二套取字节路）。
 *
 *  canvas-office-render-fix 批（2026-10-06）：取件失败的自愈与 image.js/video.js
 *  **同构**（T3/T4 纪律）——票据腿取件失败 ⇒ 恰好一次 reMint 重取票＋重试；第二败
 *  即定局，落既有错误面板。blob 腿无可刷新的凭据 ⇒ 不重试（image.js 同守卫）。 */
async function viewDocx(pane, { absPath, fileName, objectUrl }) {
  pane.innerHTML = `<div class="canvas-md-viewer cv-safe-pad" data-cv-hint="loading" style="display:flex;align-items:center;justify-content:center;">Loading document...</div>`;
  if (!absPath && !objectUrl) {
    renderCanvasError(pane, {
      kind: 'viewer-error',
      tone: 'error',
      title: 'No file path provided for DOCX viewer.',
    });
    return;
  }
  revokePaneBlobUrls(pane);
  let fallback = false;
  if (absPath && !objectUrl) {
    try {
      if (await tryOfficeConvert(pane, { absPath, fileName }, {})) return;
    } catch (_) { /* conversion failure falls back to the frontend viewer */ }
    if (!pane.isConnected) return;
    fallback = true;
  }
  const fetchBytes = async (/** @type {string} */ url) => {
    const resp = await fetch(url);
    if (!resp.ok) {
      const detail = await resp.text().catch(() => '');
      throw new Error(`HTTP ${resp.status}${detail ? ': ' + detail : ''}`);
    }
    return resp.arrayBuffer();
  };
  let retried = false;
  try {
    let arrayBuffer;
    try {
      // M2 账本接缝（imgdoor #542 推广批）：票据腿经 nfViewerUrl——账本命中 = blob
      // URL 直开（第二次打开零取数），未命中走既有票据链并入账 `nf:<absPath>`。
      arrayBuffer = await fetchBytes(await nfViewerUrl({ absPath, objectUrl, pane }));
    } catch (err) {
      if (retried || !absPath || objectUrl) throw err;
      retried = true;
      arrayBuffer = await fetchBytes(await reMint(absPath));
    }
    // Load mammoth lazily.
    // mammoth.min.js is a UMD bundle: if Monaco's AMD loader (window.define)
    // is active, the UMD wrapper registers there instead of setting window.mammoth.
    // Fetch as text and eval via new Function with define/module/exports shadowed
    // so the UMD wrapper falls through to the window global branch.
    if (typeof window.mammoth === 'undefined') {
      try {
        const scriptResp = await fetch('vendor/mammoth.min.js');
        const code = await scriptResp.text();
        // Shadow AMD/CommonJS globals so UMD sets window.mammoth
        const exec = new Function('define', 'module', 'exports', code);
        exec(undefined, undefined, undefined);
      } catch (e) {
        throw new Error('Failed to load mammoth.js: ' + e.message);
      }
      if (typeof window.mammoth === 'undefined') {
        throw new Error('mammoth.js loaded but global not initialized');
      }
    }
    const result = await window.mammoth.convertToHtml(
      { arrayBuffer },
      {
        convertImage: window.mammoth.images.imgElement(function(image) {
          return image.read("base64").then(function(imageBuffer) {
            const supported = ['image/png', 'image/jpeg', 'image/jpg', 'image/gif',
              'image/svg+xml', 'image/webp', 'image/bmp', 'image/x-icon'];
            if (supported.includes(image.contentType)) {
              return { src: "data:" + image.contentType + ";base64," + imageBuffer };
            }
            // Unsupported format (EMF/WMF/TIFF from Windows Word)
            return {
              src: 'data:image/svg+xml;utf8,' + encodeURIComponent(
                `<svg xmlns="http://www.w3.org/2000/svg" width="200" height="60"><rect width="100%" height="100%" fill="%23f0f0f0" rx="8"/><text x="100" y="35" text-anchor="middle" font-size="12" fill="%23999">${image.contentType} — browser preview not supported</text></svg>`
              )
            };
          });
        })
      }
    );
    const html = result.value || '<p data-cv-hint="empty">Document is empty.</p>';
    pane.innerHTML = `<div class="canvas-md-viewer">${html}</div>`;
    pane.classList.add('scrollable', 'canvas-viewer-safe-top');
    if (fallback) {
      publishCanvasNotice({
        kind: 'viewer-fallback',
        tone: 'info',
        title: 'PDF preview unavailable; showing simplified document view.',
        paneEl: pane,
      });
    }
  } catch (err) {
    renderCanvasError(pane, {
      kind: 'viewer-error',
      tone: 'error',
      title: `Failed to render DOCX: ${err && err.message ? err.message : err}`,
      detail: absPath || fileName || '',
    });
  }
}

export default {
  name: 'docx',
  label: 'DOCX',
  extensions: ['.doc', '.docx'],
  binary: true,
  priority: 0,
  render: viewDocx,
};
