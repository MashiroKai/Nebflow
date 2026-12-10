// viewers/xlsx.js — XLSX viewer (SheetJS, lazily loaded, multi-sheet tabs).
// Migrated verbatim from fileViewers.js (viewXlsx).

import { escapeHtml } from './shared.js';
import { publish as publishCanvasNotice, renderCanvasError } from '../canvasNotify.js';
import { reMint } from '../nfTicket.js';
import { nfViewerSource } from '../nfFileCache.js';
import { tryOfficeConvert, revokePaneBlobUrls } from './pptx.js';
import { tryOnlyOfficeEditor, disposeOnlyOffice, openOnlyOfficeSetupGuide, getOnlyOfficeStatus } from './onlyoffice.js';
import { mountOfficeToolbox } from './officeToolbox.js';

/** XLSX viewer — fetch binary, parse with SheetJS, render first sheet as table
 *
 *  `objectUrl` = 附件预览腿（attachmentPreview.js）：整件字节已由应用内鉴权路由取回，
 *  blob: URL 直接交给 SheetJS（fetch 后 `arrayBuffer()`），无本机路径 ⇒ 不触票据链。
 *  与 `pdf.js` / `image.js` 的 `objectUrl` 腿**同构**（同一模式，非第二套取字节路）。
 *
 *  canvas-office-render-fix 批（2026-10-06）：取件失败的自愈与 image.js/video.js
 *  **同构**（T3/T4 纪律）——票据腿取件失败 ⇒ 恰好一次 reMint 重取票＋重试；第二败
 *  即定局，落既有错误面板。blob 腿无可刷新的凭据 ⇒ 不重试（image.js 同守卫）。 */
async function viewXlsx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview = false }) {
  disposeOnlyOffice(pane);
  pane.innerHTML = `<div class="canvas-md-viewer cv-safe-pad" data-cv-hint="loading" style="display:flex;align-items:center;justify-content:center;">Loading spreadsheet...</div>`;
  revokePaneBlobUrls(pane);
  let ooStatus = null;
  if (absPath && !objectUrl && !readOnly) {
    if (!forcePreview) {
      const attachOnlyOfficeToolbox = (ooRes) => {
        const tb = mountOfficeToolbox(pane, {
          fileType: 'xlsx',
          mode: 'onlyoffice',
          ooStatus: ooRes.status,
          hasOnlyOfficeSupport: true,
          onlyoffice: {
            isDirty: ooRes.controller?.isDirty?.() || false,
            onSave: () => ooRes.controller?.triggerSave?.(),
            onSwitchToPreview: () => void viewXlsx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview: true }),
            onReconnect: () => void viewXlsx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview: false }),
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
    // Load SheetJS lazily (non-module script, attaches to window.XLSX)
    if (typeof window.XLSX === 'undefined') {
      await new Promise((resolve, reject) => {
        const s = document.createElement('script');
        s.src = '/vendor/xlsx.full.min.js';
        s.onload = resolve;
        s.onerror = () => reject(new Error('Failed to load SheetJS'));
        document.head.appendChild(s);
      });
    }
    const wb = window.XLSX.read(arrayBuffer, { type: 'array' });
    const sheetName = wb.SheetNames[0];
    if (!sheetName) {
      renderCanvasError(pane, {
        kind: 'viewer-error',
        tone: 'error',
        title: 'Spreadsheet has no sheets.',
        detail: absPath || fileName || '',
      });
      return;
    }
    // #303 C5-A4: record per-sheet dimensions for the reference anchor -
    // the anchor of an xlsx tab is { sheet, cellRange } (active sheet's full
    // table when there is no cell selection).
    /** @type {{active:string, dims:Object<string,string>}} */
    const xr = { active: sheetName, dims: {} };
    wb.SheetNames.forEach(n => { xr.dims[n] = (wb.Sheets[n] && wb.Sheets[n]['!ref']) || ''; });
    pane._xlsxRef = xr;
    const sheet = wb.Sheets[sheetName];
    const html = window.XLSX.utils.sheet_to_html(sheet, { editable: false });
    const sheetTabs = wb.SheetNames.map((name, i) =>
      `<button class="canvas-button xlsx-sheet-tab ${i === 0 ? 'active' : ''}" data-sheet="${escapeHtml(name)}">${escapeHtml(name)}</button>`
    ).join('');
    pane.innerHTML = `
      <div class="canvas-xlsx-viewer">
        <div class="xlsx-sheet-bar">${sheetTabs}</div>
        <div class="xlsx-sheet-content">${html}</div>
      </div>`;
    pane.classList.add('scrollable', 'canvas-viewer-safe-top');
    mountOfficeToolbox(pane, {
      fileType: 'xlsx',
      mode: 'preview',
      ooStatus,
      hasOnlyOfficeSupport: Boolean(absPath && !objectUrl && !readOnly),
      onSwitchToOnlyOffice: () => {
        if (pane.isConnected) void viewXlsx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview: false });
      },
      onReloadPreview: () => {
        if (pane.isConnected) void viewXlsx(pane, { absPath, fileName, size, objectUrl, readOnly, forcePreview: true });
      },
    });
    if (fallback) {
      publishCanvasNotice({
        kind: 'viewer-fallback',
        tone: 'info',
        title: 'PDF preview unavailable; showing simplified spreadsheet view.',
        paneEl: pane,
        actions: ooStatus ? [{
          label: '启用 OnlyOffice 编辑',
          onClick: () => openOnlyOfficeSetupGuide(ooStatus, () => {
            if (pane.isConnected) void viewXlsx(pane, { absPath, fileName, size, objectUrl, readOnly });
          }),
        }] : undefined,
      });
    }
    // Wire sheet tabs
    pane.querySelectorAll('.xlsx-sheet-tab').forEach(btn => {
      btn.addEventListener('click', () => {
        const name = btn.dataset.sheet;
        const s2 = wb.Sheets[name];
        const html2 = window.XLSX.utils.sheet_to_html(s2, { editable: false });
        pane.querySelector('.xlsx-sheet-content').innerHTML = html2;
        pane.querySelectorAll('.xlsx-sheet-tab').forEach(b => b.classList.toggle('active', b === btn));
        xr.active = name;
      });
    });
  } catch (err) {
    renderCanvasError(pane, {
      kind: 'viewer-error',
      tone: 'error',
      title: `Failed to render XLSX: ${err && err.message ? err.message : err}`,
      detail: absPath || fileName || '',
    });
  }
}

export default {
  name: 'xlsx',
  label: 'XLSX',
  extensions: ['.xls', '.xlsx', '.xlsm'],
  binary: true,
  priority: 0,
  render: viewXlsx,
  dispose: disposeOnlyOffice,
};
