// docx.js — Word (.docx) 轻量纸面阅读 + 原位排版条 + OOXML 轻量写回
import { reMint } from '../nfTicket.js';
import { escapeHtml } from '../utils.js';
import { nfViewerSource } from '../nfFileCache.js';
import { createOfficeShell, OFFICE_FAB_ICONS } from './officeShell.js';

let mammothFramePromise = null;
function loadMammothInSandbox() {
  if (mammothFramePromise) return mammothFramePromise;
  mammothFramePromise = new Promise((resolve, reject) => {
    const iframe = document.createElement('iframe');
    iframe.style.cssText = 'position:fixed;left:-9999px;top:-9999px;width:0;height:0;border:0;visibility:hidden;';
    iframe.srcdoc = '<!DOCTYPE html><html><head><meta charset="utf-8"><script src="/vendor/mammoth.min.js"><\/script></head><body></body></html>';
    iframe.onload = () => {
      try {
        const win = iframe.contentWindow;
        if (win && win.mammoth) resolve(win);
        else {
          mammothFramePromise = null;
          iframe.remove();
          reject(new Error('Word 解析组件加载失败'));
        }
      } catch (e) {
        mammothFramePromise = null;
        iframe.remove();
        reject(e);
      }
    };
    iframe.onerror = () => {
      mammothFramePromise = null;
      iframe.remove();
      reject(new Error('Word 解析组件加载失败'));
    };
    document.body.appendChild(iframe);
  });
  return mammothFramePromise;
}

function serializePaperToBlocks(paperEl) {
  const blocks = [];

  function collectRuns(node, state, out) {
    if (!node) return;
    if (node.nodeType === Node.TEXT_NODE) {
      const text = node.nodeValue || '';
      if (text) out.push({ text, bold: !!state.bold, italic: !!state.italic, highlight: !!state.highlight });
      return;
    }
    if (node.nodeType !== Node.ELEMENT_NODE) return;
    const tag = node.tagName.toLowerCase();
    if (tag === 'br') {
      out.push({ text: '\n', bold: !!state.bold, italic: !!state.italic, highlight: !!state.highlight });
      return;
    }
    const next = {
      bold: state.bold || tag === 'b' || tag === 'strong',
      italic: state.italic || tag === 'i' || tag === 'em',
      highlight: state.highlight || tag === 'mark'
    };
    for (const child of node.childNodes) {
      collectRuns(child, next, out);
    }
  }

  function pushBlock(kind, el) {
    const runs = [];
    collectRuns(el, { bold: false, italic: false, highlight: false }, runs);
    blocks.push({ kind, runs: runs.length ? runs : [{ text: '', bold: false, italic: false, highlight: false }] });
  }

  for (const child of paperEl.childNodes) {
    if (child.nodeType === Node.TEXT_NODE) {
      const t = (child.nodeValue || '').trim();
      if (t) blocks.push({ kind: 'p', runs: [{ text: t, bold: false, italic: false, highlight: false }] });
      continue;
    }
    if (child.nodeType !== Node.ELEMENT_NODE) continue;
    const tag = child.tagName.toLowerCase();
    if (tag === 'h1') {
      pushBlock('h1', child);
    } else if (tag === 'h2' || tag === 'h3') {
      pushBlock('h2', child);
    } else if (tag === 'ul' || tag === 'ol') {
      const lis = child.querySelectorAll(':scope > li');
      if (lis.length) lis.forEach((li) => pushBlock('li', li));
      else pushBlock('p', child);
    } else if (tag === 'li') {
      pushBlock('li', child);
    } else if (child.classList && child.classList.contains('word-callout')) {
      pushBlock('callout', child);
    } else if (tag === 'div' && child.classList && child.classList.contains('doc-subtitle')) {
      pushBlock('p', child);
    } else {
      pushBlock('p', child);
    }
  }
  return blocks;
}

export async function viewDocx(pane, ctx) {
  const { absPath, fileName, size, objectUrl, readOnly } = ctx;
  pane.innerHTML = '<div class="canvas-md-viewer cv-safe-pad" data-cv-hint="loading">加载 Word 文档中…</div>';

  const ext = String(fileName || absPath || '').toLowerCase();
  if (ext.endsWith('.doc') && !ext.endsWith('.docx')) {
    const shell = createOfficeShell(pane, {
      fmt: 'docx',
      badge: 'DOC',
      badgeClass: 'badge-docx',
      fileName: fileName || 'document.doc',
      absPath,
      readOnly: true
    });
    shell.mainEl.innerHTML = `<div class="word-workspace"><article class="word-paper"><h2>${escapeHtml(fileName || 'document.doc')}</h2><p>旧版 .doc 二进制格式暂不支持内嵌编辑，请使用右上角「打开方式」在本地 Word / WPS 中打开查看。</p></article></div>`;
    shell.setFabItems([]);
    return;
  }

  let { blob } = await nfViewerSource({ absPath, objectUrl, pane, needUrl: false });
  if (absPath && !objectUrl && blob.size === 0) {
    await reMint(absPath);
    ({ blob } = await nfViewerSource({ absPath, objectUrl, pane, needUrl: false }));
  }
  const buf = await blob.arrayBuffer();

  const sandboxWin = await loadMammothInSandbox();
  const safeBytes = new sandboxWin.Uint8Array(new Uint8Array(buf));
  const result = await sandboxWin.mammoth.convertToHtml(
    { arrayBuffer: safeBytes.buffer },
    {
      convertImage: sandboxWin.mammoth.images.imgElement((image) =>
        image.read('base64').then((imageBuffer) => {
          const ct = image.contentType || 'image/png';
          if (ct === 'image/x-emf' || ct === 'image/x-wmf' || ct === 'image/tiff') {
            return {
              src:
                'data:image/svg+xml;charset=utf-8,' +
                encodeURIComponent(
                  '<svg xmlns="http://www.w3.org/2000/svg" width="240" height="44"><rect width="240" height="44" rx="6" fill="#f3f4f6" stroke="#d1d5db"/><text x="120" y="26" font-family="sans-serif" font-size="12" fill="#6b7280" text-anchor="middle">[矢量图片暂不支持]</text></svg>'
                )
            };
          }
          return { src: `data:${ct};base64,${imageBuffer}` };
        })
      )
    }
  );

  const shell = createOfficeShell(pane, {
    fmt: 'docx',
    badge: 'DOCX',
    badgeClass: 'badge-docx',
    fileName: fileName || 'document.docx',
    absPath,
    readOnly,
    onRefresh: () => viewDocx(pane, ctx)
  });

  const workspace = document.createElement('div');
  workspace.className = 'word-workspace';

  const formatBar = document.createElement('div');
  formatBar.className = 'word-format-bar nf-glass';
  formatBar.hidden = true;
  if (!readOnly) {
    formatBar.innerHTML = `
      <button class="fmt-btn" type="button" data-cmd="h1" title="大标题">H1</button>
      <button class="fmt-btn" type="button" data-cmd="h2" title="小标题">H2</button>
      <button class="fmt-btn" type="button" data-cmd="p" title="正文">正文</button>
      <span class="fmt-sep"></span>
      <button class="fmt-btn" type="button" data-cmd="bold" title="加粗"><b>B</b></button>
      <button class="fmt-btn" type="button" data-cmd="italic" title="斜体"><i>I</i></button>
      <button class="fmt-btn" type="button" data-cmd="insertUnorderedList" title="项目列表">• 列表</button>
      <button class="fmt-btn" type="button" data-cmd="highlight" title="荧光强调">荧光</button>
    `;
  }

  const paper = document.createElement('article');
  paper.className = 'word-paper';
  if (!readOnly) {
    paper.setAttribute('contenteditable', 'true');
    paper.setAttribute('spellcheck', 'false');
  }
  const html = result.value || '';
  paper.innerHTML = html.trim()
    ? html
    : `<p>${escapeHtml('（空文档 — 点击此处开始输入）')}</p>`;

  workspace.append(formatBar, paper);
  shell.mainEl.appendChild(workspace);

  async function saveDocx() {
    if (readOnly || !absPath) return;
    const blocks = serializePaperToBlocks(paper);
    try {
      const resp = await fetch('/api/office/docx/save', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          path: absPath,
          expectedMtimeMs: shell.getMtime() || undefined,
          blocks
        })
      });
      const data = await resp.json().catch(() => ({}));
      if (resp.status === 409) {
        shell.showConflictBanner(data?.currentMtimeMs || 0);
        shell.showToast('外部文件已更新，请先选择重新加载或保留当前');
        return;
      }
      if (!resp.ok) {
        shell.showToast(data?.message || data?.error || '保存失败');
        return;
      }
      if (data?.mtimeMs) shell.setMtime(data.mtimeMs);
      shell.setDirty(false);
      updateFab();
      shell.showToast('已保存修改到文档');
    } catch {
      shell.showToast('保存请求失败');
    }
  }

  function updateFab() {
    if (readOnly) {
      shell.setFabItems([], []);
      return;
    }
    shell.setFabItems(
      [
        {
          family: 'nf-office-toolbox-fab',
          iconHtml: OFFICE_FAB_ICONS.format,
          title: formatBar.hidden ? '展开排版条' : '收起排版条',
          active: !formatBar.hidden,
          onClick: () => {
            formatBar.hidden = !formatBar.hidden;
            workspace.classList.toggle('has-fmt-bar', !formatBar.hidden);
            updateFab();
          }
        }
      ],
      [
        {
          family: 'nf-office-toolbox-fab',
          iconHtml: OFFICE_FAB_ICONS.save,
          title: '保存修改',
          primary: shell.isDirty(),
          onClick: saveDocx
        }
      ]
    );
  }

  if (!readOnly) {
    paper.addEventListener('focus', () => {
      if (formatBar.hidden) {
        formatBar.hidden = false;
        workspace.classList.add('has-fmt-bar');
        updateFab();
      }
    });
    paper.addEventListener('input', () => {
      shell.setDirty(true);
      updateFab();
    });

    formatBar.querySelectorAll('[data-cmd]').forEach((btn) => {
      btn.addEventListener('mousedown', (e) => e.preventDefault());
      btn.addEventListener('click', () => {
        const cmd = btn.dataset.cmd;
        if (cmd === 'h1' || cmd === 'h2' || cmd === 'p') {
          document.execCommand('formatBlock', false, cmd.toUpperCase());
        } else if (cmd === 'highlight') {
          const sel = window.getSelection();
          if (sel && sel.rangeCount && !sel.isCollapsed) {
            const mark = document.createElement('mark');
            try {
              sel.getRangeAt(0).surroundContents(mark);
            } catch {
              document.execCommand('hiliteColor', false, 'rgba(250,204,21,0.38)');
            }
          }
        } else {
          document.execCommand(cmd, false, null);
        }
        shell.setDirty(true);
        updateFab();
      });
    });
  }

  updateFab();
}

export function disposeDocx(pane) {
  if (typeof pane?._officeShellCleanup === 'function') {
    try { pane._officeShellCleanup(); } catch {}
    pane._officeShellCleanup = null;
  }
}

export default {
  name: 'docx',
  label: 'Word 文档',
  extensions: ['.doc', '.docx'],
  binary: true,
  priority: 100,
  render: viewDocx,
  dispose: disposeDocx
};
