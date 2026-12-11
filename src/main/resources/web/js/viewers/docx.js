// viewers/docx.js — DOCX viewer (mammoth.js, lazily loaded).
// Migrated verbatim from fileViewers.js (viewDocx).

import { publish as publishCanvasNotice, renderCanvasError } from '../canvasNotify.js';
import { reMint } from '../nfTicket.js';
import { nfViewerSource } from '../nfFileCache.js';
import { tryOfficeConvert, revokePaneBlobUrls } from './pptx.js';
import { tryOnlyOfficeEditor, disposeOnlyOffice, openOnlyOfficeSetupGuide, getOnlyOfficeStatus } from './onlyoffice.js';
import { mountOfficeToolbox } from './officeToolbox.js';

/** DOCX viewer — fetch binary, convert to HTML via mammoth.js
 *
 *  `objectUrl` = 附件预览腿（attachmentPreview.js）：整件字节已由应用内鉴权路由取回，
 *  blob: URL 直接交给 mammoth（fetch 后 `arrayBuffer()`），无本机路径 ⇒ 不触票据链。
 *  与 `pdf.js` / `image.js` 的 `objectUrl` 腿**同构**（同一模式，非第二套取字节路）。
 *
 *  canvas-office-render-fix 批（2026-10-06）：取件失败的自愈与 image.js/video.js
 *  **同构**（T3/T4 纪律）——票据腿取件失败 ⇒ 恰好一次 reMint 重取票＋重试；第二败
 *  即定局，落既有错误面板。blob 腿无可刷新的凭据 ⇒ 不重试（image.js 同守卫）。 */
async function viewDocx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview = false }) {
  disposeOnlyOffice(pane);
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
  let ooStatus = null;
  if (absPath && !objectUrl && !readOnly) {
    if (!forcePreview) {
      const attachOnlyOfficeToolbox = (ooRes) => {
        const tb = mountOfficeToolbox(pane, {
          fileType: 'docx',
          mode: 'onlyoffice',
          ooStatus: ooRes.status,
          hasOnlyOfficeSupport: true,
          onlyoffice: {
            isDirty: ooRes.controller?.isDirty?.() || false,
            onSave: () => ooRes.controller?.triggerSave?.(),
            onSwitchToPreview: () => void viewDocx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview: true }),
            onReconnect: () => void viewDocx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview: false }),
          },
        });
        ooRes.controller?.setToolbox?.(tb);
      };
      const oo = await tryOnlyOfficeEditor(pane, { absPath, fileName, size, objectUrl, readOnly, onRemount: attachOnlyOfficeToolbox });
      if (!pane.isConnected) return;
      if (oo.mounted) {
        attachOnlyOfficeToolbox(oo);
        return;
      }
      ooStatus = oo.status || null;
    } else {
      ooStatus = await getOnlyOfficeStatus(false);
    }
  }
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
      // 直接取 Blob（needUrl: false）并在本端读出 ArrayBuffer，
      // 规避 `blob:` URL 在 CSP `connect-src` / WebKit 下 fetch 报 `Load failed`。
      const src = await nfViewerSource({ absPath, objectUrl, pane, needUrl: false });
      arrayBuffer = src.blob ? await src.blob.arrayBuffer() : await fetchBytes(src.url);
    } catch (err) {
      if (retried || !absPath || objectUrl) throw err;
      retried = true;
      arrayBuffer = await fetchBytes(await reMint(absPath));
    }
    // Load mammoth lazily via a hidden same-origin iframe <script> tag:
    // 1. CSP script-src 'self' forbids new Function / unsafe-eval;
    // 2. Isolating in a clean window prevents Monaco's async AMD loader (window.define)
    //    from intercepting the UMD bundle or racing on globalThis.define.
    if (typeof window.mammoth === 'undefined') {
      await new Promise((resolve, reject) => {
        const loaderFrame = document.createElement('iframe');
        loaderFrame.style.cssText = 'position:fixed;left:-9999px;width:0;height:0;border:0;visibility:hidden;';
        loaderFrame.setAttribute('aria-hidden', 'true');
        loaderFrame.srcdoc = '<!doctype html><html><head><script src="/vendor/mammoth.min.js"><' + '/script></head><body></body></html>';
        loaderFrame.onload = () => {
          const fw = /** @type {any} */ (loaderFrame.contentWindow);
          const lib = fw && fw.mammoth;
          const FrameUint8 = fw && fw.Uint8Array;
          if (lib) {
            const origConvert = lib.convertToHtml.bind(lib);
            /** @type {any} */ (window).mammoth = {
              ...lib,
              convertToHtml: (input, opts) => {
                if (input && input.arrayBuffer && FrameUint8) {
                  const copy = new FrameUint8(new Uint8Array(input.arrayBuffer)).buffer;
                  return origConvert({ ...input, arrayBuffer: copy }, opts);
                }
                return origConvert(input, opts);
              },
            };
            resolve(undefined);
          } else {
            loaderFrame.remove();
            reject(new Error('mammoth.js loaded but global not initialized'));
          }
        };
        loaderFrame.onerror = () => {
          loaderFrame.remove();
          reject(new Error('Failed to load mammoth.js'));
        };
        document.body.appendChild(loaderFrame);
      });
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
    mountOfficeToolbox(pane, {
      fileType: 'docx',
      mode: 'preview',
      ooStatus,
      hasOnlyOfficeSupport: Boolean(absPath && !objectUrl && !readOnly),
      onSwitchToOnlyOffice: () => {
        if (pane.isConnected) void viewDocx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview: false });
      },
      onReloadPreview: () => {
        if (pane.isConnected) void viewDocx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview: true });
      },
    });
    if (fallback) {
      publishCanvasNotice({
        kind: 'viewer-fallback',
        tone: 'info',
        title: 'PDF preview unavailable; showing simplified document view.',
        paneEl: pane,
        actions: ooStatus ? [{
          label: '启用 OnlyOffice 编辑',
          onClick: () => openOnlyOfficeSetupGuide(ooStatus, () => {
            if (pane.isConnected) void viewDocx(pane, { absPath, fileName, size, objectUrl, readOnly });
          }),
        }] : undefined,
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
  dispose: disposeOnlyOffice,
};
