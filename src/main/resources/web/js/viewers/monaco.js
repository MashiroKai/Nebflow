// viewers/monaco.js — Monaco editor viewer (code / json / csv).
// Migrated verbatim from fileViewers.js (viewMonaco). Full editing, not read-only.
// Used for all text-based file types without a dedicated viewer.

import { publish as publishCanvasNotice, dismissKind as dismissCanvasNoticeKind } from '../canvasNotify.js';
import { t } from '../i18n.js';
import { resolveCodeTier, measureCodeByteSize, formatCodeByteSize } from '../codeTier.js';

/** Monaco editor viewer — replaces read-only code viewer with full editing.
 *  Used for all text-based file types (code, markdown, json, csv, etc.) */
async function viewMonaco(pane, ctx) {
  // Show loading indicator while Monaco loads (first time only).
  pane.innerHTML = '<div class="canvas-loading"><div class="canvas-loading-spinner"></div></div>';

  const { createEditor } = await import('../monacoEditor.js');
  const isRemote = !!(ctx.remoteSaveDisabled || (ctx.device && ctx.remotePath));
  const liteMode = resolveCodeTier(ctx) === 'lite';
  const byteSize = measureCodeByteSize(ctx);
  // Create a container for Monaco
  const container = document.createElement('div');
  // P0 §6 顶垫共享类（防胶囊遮挡；桌面常态零垫、手机层/环展开态垫）
  container.className = 'canvas-monaco-container canvas-viewer-safe-top';
  container.style.width = '100%';
  container.style.height = '100%';
  pane.innerHTML = '';
  pane.appendChild(container);
  pane.dataset.codeTier = liteMode ? 'lite' : 'full';
  if (isRemote) {
    publishCanvasNotice({
      kind: 'remote-readonly',
      tone: 'info',
      title: '暂不支持在控制台编辑远端文件，请让 agent 改',
      paneEl: pane,
    });
  }

  const handle = await createEditor(container, {
    path: ctx.path || ctx.fileName,
    content: ctx.content || '',
    fileName: ctx.fileName,
    rootPath: ctx.rootPath || null,
    size: byteSize,
    liteMode,
    readOnly: ctx.readOnly === true || isRemote,
    remoteSaveDisabled: ctx.remoteSaveDisabled,
    device: ctx.device,
    remotePath: ctx.remotePath,
  });

  if (liteMode) {
    publishCanvasNotice({
      kind: 'large-code-lite',
      tone: 'info',
      slot: 'top',
      title: t('canvas.largeCodeLiteTitle'),
      detail: formatCodeByteSize(byteSize),
      paneEl: pane,
      actions: [
        {
          label: t('canvas.largeCodeFullBtn'),
          attrs: { 'data-nf-full-mode': '1' },
          onClick: () => {
            handle.setLiteMode(false);
            pane.dataset.codeTier = 'full';
            dismissCanvasNoticeKind('large-code-lite', pane);
          },
        },
      ],
    });
  }

  // Store handle on the pane for canvas.js to access
  pane._editorHandle = handle;

  // Forward dirty state to the pane (for tab indicator)
  handle.onDirty((dirty) => {
    pane._dirty = dirty;
    pane.dispatchEvent(new CustomEvent('editor-dirty-change', { detail: { dirty } }));
  });

  // Notify canvas of the active editor
  const { setActiveEditor } = await import('../monacoEditor.js');
  pane.addEventListener('canvas-tab-activated', () => {
    setActiveEditor(handle);
    handle.focus();
  });

  // wiki-graph batch: floating in-file find toggle (opens Monaco's own find
  // widget; right:16px — the code viewer has no source toggle to stack with).
  const { addFindToggle, observeCanvasSafeArea } = await import('./shared.js');
  addFindToggle(pane, 16);

  // 统一安全区消费（canvas-safe-area）：Monaco 以原生 padding.{top,bottom} 让出
  // 顶部悬浮条与底部工具条，初态首行/末行不遮挡，滚动时代码仍从悬浮按钮下方穿过。
  const stopSafeArea = observeCanvasSafeArea(pane, ({ top, bottom }) => {
    try {
      handle.editor.updateOptions({
        padding: { top: Math.max(12, top), bottom: Math.max(12, bottom) },
      });
    } catch { /* editor disposed */ }
  });
  /** @type {any} */ (pane)._nfStopMonacoSafeArea = stopSafeArea;

  // If this pane is already active (just opened), set as active editor
  if (pane.classList.contains('active')) {
    setActiveEditor(handle);
  }
}

// 'code' is the registry fallback for every unknown text itemType —
// it declares no extensions of its own.
export default {
  name: 'code',
  label: 'Code (Monaco)',
  extensions: [],
  binary: false,
  priority: 0,
  render: viewMonaco,
};

export const jsonViewer = {
  name: 'json',
  label: 'JSON (Monaco)',
  extensions: ['.json'],
  binary: false,
  priority: 0,
  render: viewMonaco,
};

export const csvViewer = {
  name: 'csv',
  label: 'CSV (Monaco)',
  extensions: ['.csv', '.tsv'],
  binary: false,
  priority: 0,
  render: viewMonaco,
};
