// pptx.js — PowerPoint (.pptx) Stand 原生 16:9 幻灯片 + 缩略图目录 + 演讲备注实时编辑写回
import { reMint } from '../nfTicket.js';
import { escapeHtml } from '../utils.js';
import { nfViewerSource } from '../nfFileCache.js';
import { createOfficeShell, OFFICE_FAB_ICONS } from './officeShell.js';

function readUint16LE(u8, off) {
  return u8[off] | (u8[off + 1] << 8);
}

function readUint32LE(u8, off) {
  return (u8[off] | (u8[off + 1] << 8) | (u8[off + 2] << 16) | (u8[off + 3] << 24)) >>> 0;
}

async function inflateRaw(bytes) {
  const ds = new DecompressionStream('deflate-raw');
  const writer = ds.writable.getWriter();
  writer.write(bytes);
  writer.close();
  const ab = await new Response(ds.readable).arrayBuffer();
  return new Uint8Array(ab);
}

function parseZipDirectory(u8) {
  let eocd = -1;
  const minOff = Math.max(0, u8.length - 65557);
  for (let i = u8.length - 22; i >= minOff; i--) {
    if (u8[i] === 0x50 && u8[i + 1] === 0x4b && u8[i + 2] === 0x05 && u8[i + 3] === 0x06) {
      eocd = i;
      break;
    }
  }
  if (eocd < 0) throw new Error('无效的 PPTX 压缩包');

  const totalEntries = readUint16LE(u8, eocd + 10);
  const cdOffset = readUint32LE(u8, eocd + 16);
  const decoder = new TextDecoder('utf-8');
  const entries = new Map();

  let off = cdOffset;
  for (let i = 0; i < totalEntries && off + 46 <= u8.length; i++) {
    if (readUint32LE(u8, off) !== 0x02014b50) break;
    const method = readUint16LE(u8, off + 10);
    const compSize = readUint32LE(u8, off + 20);
    const nameLen = readUint16LE(u8, off + 28);
    const extraLen = readUint16LE(u8, off + 30);
    const commentLen = readUint16LE(u8, off + 32);
    const localOff = readUint32LE(u8, off + 42);
    const name = decoder.decode(u8.subarray(off + 46, off + 46 + nameLen));
    entries.set(name, { method, compSize, localOff });
    off += 46 + nameLen + extraLen + commentLen;
  }
  return entries;
}

async function readZipEntryBytes(u8, entries, name) {
  const meta = entries.get(name);
  if (!meta) return null;
  const { method, compSize, localOff } = meta;
  if (readUint32LE(u8, localOff) !== 0x04034b50) return null;
  const nameLen = readUint16LE(u8, localOff + 26);
  const extraLen = readUint16LE(u8, localOff + 28);
  const dataStart = localOff + 30 + nameLen + extraLen;
  const slice = u8.subarray(dataStart, dataStart + compSize);
  if (method === 0) return slice;
  if (method === 8) return inflateRaw(slice);
  throw new Error(`不支持的压缩方式: ${method}`);
}

async function readZipEntryText(u8, entries, name) {
  const bytes = await readZipEntryBytes(u8, entries, name);
  if (!bytes) return null;
  return new TextDecoder('utf-8').decode(bytes);
}

function resolveRelTarget(basePath, target) {
  if (!target) return '';
  if (target.startsWith('/')) return target.slice(1);
  const baseParts = basePath.split('/').slice(0, -1);
  const relParts = target.split('/');
  const out = [...baseParts];
  for (const seg of relParts) {
    if (!seg || seg === '.') continue;
    if (seg === '..') out.pop();
    else out.push(seg);
  }
  return out.join('/');
}

function parseRelsXml(xmlText) {
  const map = new Map();
  if (!xmlText) return map;
  const doc = new DOMParser().parseFromString(xmlText, 'application/xml');
  const rels = doc.getElementsByTagName('Relationship');
  for (let i = 0; i < rels.length; i++) {
    const el = rels[i];
    const id = el.getAttribute('Id') || '';
    const type = el.getAttribute('Type') || '';
    const target = el.getAttribute('Target') || '';
    if (id && target) map.set(id, { type, target });
  }
  return map;
}

function extractParagraphTexts(containerEl) {
  const paras = [];
  const pNodes = containerEl.getElementsByTagNameNS('*', 'p');
  for (let i = 0; i < pNodes.length; i++) {
    const tNodes = pNodes[i].getElementsByTagNameNS('*', 't');
    let line = '';
    for (let j = 0; j < tNodes.length; j++) {
      line += tNodes[j].textContent || '';
    }
    const trimmed = line.trim();
    if (trimmed) paras.push(trimmed);
  }
  return paras;
}

async function parsePptxDeck(arrayBuffer, objectUrls) {
  const u8 = new Uint8Array(arrayBuffer);
  const entries = parseZipDirectory(u8);

  const presXml = await readZipEntryText(u8, entries, 'ppt/presentation.xml');
  const presRelsXml = await readZipEntryText(u8, entries, 'ppt/_rels/presentation.xml.rels');
  const presRels = parseRelsXml(presRelsXml);

  let slidePaths = [];
  if (presXml) {
    const doc = new DOMParser().parseFromString(presXml, 'application/xml');
    const sldIds = doc.getElementsByTagNameNS('*', 'sldId');
    for (let i = 0; i < sldIds.length; i++) {
      const rid = sldIds[i].getAttribute('r:id') || sldIds[i].getAttributeNS('http://schemas.openxmlformats.org/officeDocument/2006/relationships', 'id');
      const rel = rid ? presRels.get(rid) : null;
      if (rel) slidePaths.push(resolveRelTarget('ppt/presentation.xml', rel.target));
    }
  }
  if (!slidePaths.length) {
    slidePaths = Array.from(entries.keys())
      .filter((k) => /^ppt\/slides\/slide\d+\.xml$/i.test(k))
      .sort((a, b) => {
        const na = Number(a.match(/(\d+)/)?.[1] || 0);
        const nb = Number(b.match(/(\d+)/)?.[1] || 0);
        return na - nb;
      });
  }

  const slides = [];
  for (let idx = 0; idx < slidePaths.length; idx++) {
    const slidePath = slidePaths[idx];
    const slideXml = await readZipEntryText(u8, entries, slidePath);
    const slideFile = slidePath.split('/').pop();
    const relsPath = `ppt/slides/_rels/${slideFile}.rels`;
    const slideRels = parseRelsXml(await readZipEntryText(u8, entries, relsPath));

    let title = '';
    const bullets = [];
    const images = [];

    if (slideXml) {
      const doc = new DOMParser().parseFromString(slideXml, 'application/xml');
      const spNodes = doc.getElementsByTagNameNS('*', 'sp');
      for (let i = 0; i < spNodes.length; i++) {
        const sp = spNodes[i];
        const ph = sp.getElementsByTagNameNS('*', 'ph')[0];
        const phType = ph ? ph.getAttribute('type') || '' : '';
        const paras = extractParagraphTexts(sp);
        if (!paras.length) continue;
        if (!title && (phType === 'title' || phType === 'ctrTitle')) {
          title = paras.join(' ');
        } else {
          bullets.push(...paras);
        }
      }
      if (!title && bullets.length) {
        title = bullets.shift();
      }

      const blips = doc.getElementsByTagNameNS('*', 'blip');
      for (let i = 0; i < blips.length; i++) {
        const rid = blips[i].getAttribute('r:embed') || blips[i].getAttributeNS('http://schemas.openxmlformats.org/officeDocument/2006/relationships', 'embed');
        const rel = rid ? slideRels.get(rid) : null;
        if (rel) {
          const mediaPath = resolveRelTarget(slidePath, rel.target);
          const imgBytes = await readZipEntryBytes(u8, entries, mediaPath);
          if (imgBytes) {
            const ext = (mediaPath.split('.').pop() || 'png').toLowerCase();
            const mime = ext === 'jpg' || ext === 'jpeg' ? 'image/jpeg' : ext === 'svg' ? 'image/svg+xml' : `image/${ext}`;
            const url = URL.createObjectURL(new Blob([imgBytes], { type: mime }));
            objectUrls.push(url);
            images.push(url);
          }
        }
      }
    }

    let notes = '';
    for (const rel of slideRels.values()) {
      if (rel.type.endsWith('/notesSlide')) {
        const notesPath = resolveRelTarget(slidePath, rel.target);
        const notesXml = await readZipEntryText(u8, entries, notesPath);
        if (notesXml) {
          const ndoc = new DOMParser().parseFromString(notesXml, 'application/xml');
          const spNodes = ndoc.getElementsByTagNameNS('*', 'sp');
          for (let i = 0; i < spNodes.length; i++) {
            const ph = spNodes[i].getElementsByTagNameNS('*', 'ph')[0];
            if (ph && ph.getAttribute('type') === 'body') {
              notes = extractParagraphTexts(spNodes[i]).join('\n');
              break;
            }
          }
          if (!notes && spNodes.length > 1) {
            notes = extractParagraphTexts(spNodes[1]).join('\n');
          }
        }
        break;
      }
    }

    slides.push({
      index: idx + 1,
      title: title || `第 ${idx + 1} 页`,
      bullets,
      images,
      notes
    });
  }

  return slides;
}

export async function viewPptx(pane, ctx) {
  const { absPath, fileName, size, objectUrl, readOnly } = ctx;
  const objectUrls = [];

  pane.innerHTML = '<div class="canvas-md-viewer cv-safe-pad" data-cv-hint="loading">加载 PPT 幻灯片中…</div>';

  let { blob } = await nfViewerSource({ absPath, objectUrl, pane, needUrl: false });
  if (absPath && !objectUrl && blob.size === 0) {
    await reMint(absPath);
    ({ blob } = await nfViewerSource({ absPath, objectUrl, pane, needUrl: false }));
  }
  const buf = await blob.arrayBuffer();
  const magic = new Uint8Array(buf, 0, Math.min(4, buf.byteLength));
  const isZip = magic[0] === 0x50 && magic[1] === 0x4b;

  if (!isZip) {
    const shell = createOfficeShell(pane, {
      fmt: 'pptx',
      badge: 'PPT',
      badgeClass: 'badge-pptx',
      fileName: fileName || 'presentation.ppt',
      absPath,
      readOnly: true
    });
    shell.mainEl.innerHTML = `<div class="ppt-workspace"><div class="ppt-stage-col"><div class="ppt-slide-frame"><div class="ppt-slide-title">${escapeHtml(fileName || 'presentation.ppt')}</div><div class="ppt-slide-body"><p class="ppt-empty-hint">旧版 .ppt 二进制格式暂不支持内嵌预览，请使用右上角「打开方式」在本地 PowerPoint / WPS 中打开查看。</p></div></div></div></div>`;
    shell.setFabItems([]);
    return;
  }

  const slides = await parsePptxDeck(buf, objectUrls);
  if (!slides.length) {
    slides.push({ index: 1, title: fileName || '空演示文稿', bullets: ['此演示文稿暂无幻灯片内容'], images: [], notes: '' });
  }

  const canEdit = !readOnly && !!absPath;
  const shell = createOfficeShell(pane, {
    fmt: 'pptx',
    badge: 'PPTX',
    badgeClass: 'badge-pptx',
    fileName: fileName || 'presentation.pptx',
    absPath,
    readOnly: !canEdit,
    openWithSide: 'right',
    onRefresh: () => viewPptx(pane, ctx)
  });

  const prevCleanup = pane._officeShellCleanup;
  pane._officeShellCleanup = () => {
    objectUrls.forEach((u) => {
      try { URL.revokeObjectURL(u); } catch {}
    });
    if (typeof prevCleanup === 'function') prevCleanup();
  };

  const workspace = document.createElement('div');
  workspace.className = 'ppt-workspace';

  const thumbsDrawer = document.createElement('aside');
  thumbsDrawer.className = 'ppt-thumbs-drawer nf-glass';
  thumbsDrawer.setAttribute('aria-label', '幻灯片缩略图目录');
  thumbsDrawer.innerHTML = `
    <div class="ppt-thumbs-header">
      <span>幻灯片目录</span>
      <span class="ppt-count-badge">1 / ${slides.length}</span>
    </div>
    <div class="ppt-thumb-list"></div>
  `;

  const stageCol = document.createElement('div');
  stageCol.className = 'ppt-stage-col';

  const slideFrame = document.createElement('div');
  slideFrame.className = 'ppt-slide-frame';
  slideFrame.innerHTML = `
    <div>
      <div class="ppt-slide-kicker"></div>
      <h2 class="ppt-slide-title"></h2>
    </div>
    <div class="ppt-slide-body"></div>
    <div class="ppt-slide-footer">
      <span class="ppt-slide-docname"></span>
      <div class="ppt-slide-pager">
        <button class="ppt-pager-btn" type="button" data-ppt-nav="prev" aria-label="上一页" title="上一页">‹</button>
        <span class="ppt-slide-page"></span>
        <button class="ppt-pager-btn" type="button" data-ppt-nav="next" aria-label="下一页" title="下一页">›</button>
      </div>
    </div>
  `;

  const notesBar = document.createElement('div');
  notesBar.className = 'ppt-notes-bar nf-glass';
  notesBar.innerHTML = `
    <span class="ppt-notes-label">演讲备注</span>
    <textarea class="ppt-notes-input" rows="2" placeholder="点击输入当前页演讲备注…" ${canEdit ? '' : 'readonly'}></textarea>
  `;

  stageCol.append(slideFrame, notesBar);
  workspace.append(thumbsDrawer, stageCol);
  shell.mainEl.appendChild(workspace);

  const countBadge = thumbsDrawer.querySelector('.ppt-count-badge');
  const thumbList = thumbsDrawer.querySelector('.ppt-thumb-list');
  const kickerEl = slideFrame.querySelector('.ppt-slide-kicker');
  const titleEl = slideFrame.querySelector('.ppt-slide-title');
  const bodyEl = slideFrame.querySelector('.ppt-slide-body');
  const docNameEl = slideFrame.querySelector('.ppt-slide-docname');
  const pageEl = slideFrame.querySelector('.ppt-slide-page');
  const prevPageBtn = slideFrame.querySelector('[data-ppt-nav="prev"]');
  const nextPageBtn = slideFrame.querySelector('[data-ppt-nav="next"]');
  const notesInput = notesBar.querySelector('.ppt-notes-input');

  let currentIdx = 0;
  let showThumbs = true;
  let showNotes = true;
  const dirtyNotes = {};

  function renderSlide() {
    thumbsDrawer.hidden = !showThumbs;
    notesBar.hidden = !showNotes;

    const s = slides[currentIdx];
    countBadge.textContent = `${currentIdx + 1} / ${slides.length}`;
    kickerEl.textContent = `SLIDE ${String(currentIdx + 1).padStart(2, '0')}`;
    titleEl.textContent = s.title;
    docNameEl.textContent = fileName || 'presentation.pptx';
    pageEl.textContent = `第 ${currentIdx + 1} 页 / 共 ${slides.length} 页`;
    if (prevPageBtn) prevPageBtn.disabled = currentIdx <= 0;
    if (nextPageBtn) nextPageBtn.disabled = currentIdx >= slides.length - 1;
    notesInput.value = s.notes || '';

    let bodyHtml = '';
    if (s.bullets.length) {
      bodyHtml += '<ul class="ppt-bullets">' + s.bullets.map((b) => `<li>${escapeHtml(b)}</li>`).join('') + '</ul>';
    }
    if (s.images.length) {
      bodyHtml += '<div class="ppt-media-row">' + s.images.map((u) => `<img src="${u}" alt="" />`).join('') + '</div>';
    }
    if (!bodyHtml) {
      bodyHtml = '<p class="ppt-empty-hint">（当前页无正文文本）</p>';
    }
    bodyEl.innerHTML = bodyHtml;

    thumbList.innerHTML = '';
    slides.forEach((slide, idx) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'ppt-thumb-item' + (idx === currentIdx ? ' is-active' : '');
      btn.innerHTML = `
        <div class="ppt-thumb-mini">
          <div class="ppt-thumb-mini-title">${escapeHtml(slide.title)}</div>
          <div class="ppt-thumb-mini-lines">
            <div class="ppt-thumb-mini-bar" style="width:82%"></div>
            <div class="ppt-thumb-mini-bar" style="width:58%"></div>
          </div>
        </div>
        <div class="ppt-thumb-label"><span>第 ${idx + 1} 页</span></div>
      `;
      btn.addEventListener('click', () => {
        currentIdx = idx;
        renderSlide();
        renderFab();
      });
      thumbList.appendChild(btn);
    });
  }

  async function saveNotes() {
    if (!canEdit) return;
    const keys = Object.keys(dirtyNotes);
    if (!keys.length) {
      shell.showToast('当前没有待保存的备注修改');
      return;
    }
    try {
      const resp = await fetch('/api/office/pptx/save-notes', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          path: absPath,
          expectedMtimeMs: shell.getMtime() || undefined,
          notes: dirtyNotes
        })
      });
      const data = await resp.json().catch(() => ({}));
      if (resp.status === 409) {
        shell.showConflictBanner(data?.currentMtimeMs || 0);
        shell.showToast('外部文件已更新，请先选择重新加载或保留当前');
        return;
      }
      if (!resp.ok) {
        shell.showToast(data?.message || data?.error || '保存备注失败');
        return;
      }
      keys.forEach((k) => delete dirtyNotes[k]);
      if (data?.mtimeMs) shell.setMtime(data.mtimeMs);
      shell.setDirty(false);
      renderFab();
      shell.showToast('已保存演讲备注');
    } catch {
      shell.showToast('保存备注请求失败');
    }
  }

  function renderFab() {
    const leftItems = [
      {
        family: 'nf-pptx-slides-fab',
        iconHtml: OFFICE_FAB_ICONS.slides,
        title: showThumbs ? '隐藏幻灯片目录' : '展开幻灯片目录',
        active: showThumbs,
        onClick: () => {
          showThumbs = !showThumbs;
          renderSlide();
          renderFab();
        }
      },
      {
        family: 'nf-office-toolbox-fab',
        iconHtml: OFFICE_FAB_ICONS.notes,
        title: showNotes ? '隐藏演讲备注' : '展开演讲备注',
        active: showNotes,
        onClick: () => {
          showNotes = !showNotes;
          renderSlide();
          renderFab();
        }
      }
    ];
    const rightItems = canEdit
      ? [
          {
            family: 'nf-office-toolbox-fab',
            iconHtml: OFFICE_FAB_ICONS.save,
            title: '保存演讲备注',
            primary: Object.keys(dirtyNotes).length > 0,
            onClick: saveNotes
          }
        ]
      : [];
    shell.setFabItems(leftItems, rightItems);
  }

  if (prevPageBtn) {
    prevPageBtn.addEventListener('click', () => {
      if (currentIdx > 0) {
        currentIdx--;
        renderSlide();
      }
    });
  }
  if (nextPageBtn) {
    nextPageBtn.addEventListener('click', () => {
      if (currentIdx < slides.length - 1) {
        currentIdx++;
        renderSlide();
      }
    });
  }

  if (canEdit) {
    notesInput.addEventListener('input', () => {
      const val = notesInput.value;
      slides[currentIdx].notes = val;
      dirtyNotes[String(currentIdx + 1)] = val;
      shell.setDirty(true);
      renderFab();
    });
  }

  renderSlide();
  renderFab();
}

export function disposePptx(pane) {
  if (typeof pane?._officeShellCleanup === 'function') {
    try { pane._officeShellCleanup(); } catch {}
    pane._officeShellCleanup = null;
  }
}

export default {
  name: 'pptx',
  label: 'PPT 演示文稿',
  extensions: ['.ppt', '.pptx'],
  binary: true,
  priority: 100,
  render: viewPptx,
  dispose: disposePptx
};
