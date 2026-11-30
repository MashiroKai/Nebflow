// input/pasteDrop.js — 共享附件粘贴 / 拖放行为原语（主会话 / 社交对话框 / Ask 对话框 / AskUser 卡片同源）。
//
// 零依赖纯 DOM 叶子模块，避免循环依赖。各消费面通过 `filter` 与 `onFiles`
// 声明各自后端能力边界（如 Ask 对话框仅接 image/*；主会话 / 社交 / AskUser 接全文件）。

/**
 * 从 ClipboardEvent 中提取文件列表。
 * @param {ClipboardEvent} e
 * @param {(file: File) => boolean} [filter]
 * @returns {File[]}
 */
export function extractClipboardFiles(e, filter) {
  const out = [];
  const items = (e && e.clipboardData && e.clipboardData.items) || [];
  for (const item of items) {
    if (item && item.kind === 'file') {
      const f = item.getAsFile();
      if (f && (!filter || filter(f))) out.push(f);
    }
  }
  return out;
}

/**
 * 判断 DragEvent 是否携带文件。
 * @param {DragEvent} e
 * @returns {boolean}
 */
export function hasTransferFiles(e) {
  return !!(e && e.dataTransfer && Array.from(e.dataTransfer.types || []).includes('Files'));
}

/**
 * 为输入框绑定统一的粘贴附件行为。
 * 剪贴板含匹配文件时阻止默认行为并交给 `onFiles`；纯文本粘贴交给浏览器默认或 `onTextPaste`。
 * @param {HTMLElement} input
 * @param {{
 *   onFiles: (files: File[]) => void,
 *   filter?: (file: File) => boolean,
 *   onTextPaste?: (e: ClipboardEvent, text: string) => void,
 *   stopPropagation?: boolean,
 *   isEnabled?: () => boolean,
 * }} opts
 */
export function bindComposerPaste(input, opts) {
  if (!input) return;
  input.addEventListener('paste', (e) => {
    if (opts.isEnabled && !opts.isEnabled()) return;
    const files = extractClipboardFiles(e, opts.filter);
    if (files.length === 0) {
      if (opts.onTextPaste) {
        const text = (e.clipboardData && e.clipboardData.getData('text/plain')) || '';
        opts.onTextPaste(e, text);
      }
      return;
    }
    e.preventDefault();
    if (opts.stopPropagation) e.stopPropagation();
    opts.onFiles(files);
  });
}

/**
 * 为输入容器绑定统一的文件拖放与高亮行为。
 * @param {HTMLElement} target
 * @param {{
 *   onFiles: (files: File[]) => void,
 *   filter?: (file: File) => boolean,
 *   stopPropagation?: boolean,
 *   activeClass?: string,
 *   highlightEl?: HTMLElement|null,
 *   isEnabled?: () => boolean,
 * }} opts
 */
export function bindComposerDrop(target, opts) {
  if (!target) return;
  const activeClass = opts.activeClass || 'drag-over';
  const highlight = opts.highlightEl || target;
  const clearHighlight = () => {
    if (highlight && activeClass) highlight.classList.remove(activeClass);
  };

  target.addEventListener('dragover', (e) => {
    if (opts.isEnabled && !opts.isEnabled()) return;
    if (!hasTransferFiles(e)) return;
    e.preventDefault();
    if (opts.stopPropagation) e.stopPropagation();
    if (highlight && activeClass) highlight.classList.add(activeClass);
  });

  target.addEventListener('dragleave', (e) => {
    const rel = e.relatedTarget;
    if (rel instanceof Node && target.contains(rel)) return;
    clearHighlight();
  });

  target.addEventListener('drop', (e) => {
    clearHighlight();
    if (opts.isEnabled && !opts.isEnabled()) return;
    if (!hasTransferFiles(e)) return;
    const raw = Array.from((e.dataTransfer && e.dataTransfer.files) || []);
    const files = opts.filter ? raw.filter(opts.filter) : raw;
    if (files.length === 0) return;
    e.preventDefault();
    if (opts.stopPropagation) e.stopPropagation();
    opts.onFiles(files);
  });
}
