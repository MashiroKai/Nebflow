// xlsx.js — Excel (.xlsx) Stand 原生表格网格 + 公式/筛选条 + 双击原地编辑 + OOXML 轻量写回
import { reMint } from '../nfTicket.js';
import { escapeHtml } from '../utils.js';
import { nfViewerSource } from '../nfFileCache.js';
import { createOfficeShell, OFFICE_FAB_ICONS } from './officeShell.js';

function ensureXlsxLoaded() {
  if (window.XLSX) return Promise.resolve();
  return new Promise((resolve, reject) => {
    const s = document.createElement('script');
    s.src = '/vendor/xlsx.full.min.js';
    s.onload = () => resolve();
    s.onerror = () => reject(new Error('Excel 解析组件加载失败'));
    document.head.appendChild(s);
  });
}

function colLetters(c) {
  let s = '';
  let n = c + 1;
  while (n > 0) {
    const rem = (n - 1) % 26;
    s = String.fromCharCode(65 + rem) + s;
    n = Math.floor((n - 1) / 26);
  }
  return s;
}

export async function viewXlsx(pane, ctx) {
  const { absPath, fileName, objectUrl, readOnly } = ctx;
  pane.innerHTML = '<div class="canvas-md-viewer cv-safe-pad" data-cv-hint="loading">加载 Excel 表格中…</div>';

  let { blob } = await nfViewerSource({ absPath, objectUrl, pane, needUrl: false });
  if (absPath && !objectUrl && blob.size === 0) {
    await reMint(absPath);
    ({ blob } = await nfViewerSource({ absPath, objectUrl, pane, needUrl: false }));
  }
  const buf = await blob.arrayBuffer();
  await ensureXlsxLoaded();

  const wb = window.XLSX.read(new Uint8Array(buf), { type: 'array' });
  const sheetNames = wb.SheetNames || [];
  const sheets = sheetNames.map((name) => {
    const ws = wb.Sheets[name];
    const rawRows = window.XLSX.utils.sheet_to_json(ws, { header: 1, defval: '' });
    const maxCols = Math.max(
      1,
      rawRows.reduce((m, r) => Math.max(m, Array.isArray(r) ? r.length : 0), 0)
    );
    const rows = rawRows.length
      ? rawRows.map((r) => {
          const arr = Array.isArray(r) ? r.slice() : [];
          while (arr.length < maxCols) arr.push('');
          return arr;
        })
      : [new Array(maxCols).fill('')];
    return { name, rows, cols: maxCols };
  });

  if (!sheets.length) {
    sheets.push({ name: 'Sheet1', rows: [['']], cols: 1 });
  }

  const extLower = String(fileName || absPath || '').toLowerCase();
  const canEdit = !readOnly && !!absPath && (extLower.endsWith('.xlsx') || extLower.endsWith('.xlsm'));

  const shell = createOfficeShell(pane, {
    fmt: 'xlsx',
    badge: 'XLSX',
    badgeClass: 'badge-xlsx',
    fileName: fileName || 'workbook.xlsx',
    absPath,
    readOnly: !canEdit,
    onRefresh: () => viewXlsx(pane, ctx)
  });

  const workspace = document.createElement('div');
  workspace.className = 'excel-workspace';

  const toolbar = document.createElement('div');
  toolbar.className = 'excel-toolbar nf-glass';
  toolbar.innerHTML = `
    <div class="excel-formula-wrap">
      <span class="excel-cell-ref">A1</span>
      <input class="excel-formula-input" type="text" aria-label="单元格内容" ${canEdit ? '' : 'readonly'} />
    </div>
    <div class="ui-seg-bar" role="tablist" aria-label="表格筛选"></div>
  `;
  const segBar = toolbar.querySelector('.ui-seg-bar');
  [
    { mode: 'all', label: '全部', selected: true },
    { mode: 'nonempty', label: '非空行', selected: false }
  ].forEach((opt) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'ui-seg-item' + (opt.selected ? ' is-selected' : '');
    b.dataset.excelFilter = opt.mode;
    b.setAttribute('role', 'tab');
    b.setAttribute('aria-selected', opt.selected ? 'true' : 'false');
    b.textContent = opt.label;
    segBar.appendChild(b);
  });

  const gridScroll = document.createElement('div');
  gridScroll.className = 'excel-grid-scroll';
  const table = document.createElement('table');
  table.className = 'excel-table';
  gridScroll.appendChild(table);

  const sheetsBar = document.createElement('div');
  sheetsBar.className = 'excel-sheets-bar';

  workspace.append(toolbar, gridScroll, sheetsBar);
  shell.mainEl.appendChild(workspace);

  const cellRefEl = toolbar.querySelector('.excel-cell-ref');
  const formulaInput = toolbar.querySelector('.excel-formula-input');
  const filterBtns = toolbar.querySelectorAll('[data-excel-filter]');

  let activeSheet = 0;
  let filterMode = 'all';
  let selected = { r: 0, c: 0 };
  const pendingEdits = new Map();

  function recordEdit(sheetIndex, row, col, rawVal) {
    const trimmed = String(rawVal ?? '').trim();
    const isNumber = trimmed !== '' && !Number.isNaN(Number(trimmed)) && Number.isFinite(Number(trimmed));
    const stored = isNumber ? Number(trimmed) : String(rawVal ?? '');
    sheets[sheetIndex].rows[row][col] = stored;
    pendingEdits.set(`${sheetIndex}:${row}:${col}`, {
      sheetIndex,
      row,
      col,
      value: String(rawVal ?? ''),
      isNumber
    });
    shell.setDirty(true);
    updateFab();
  }

  function render() {
    const sheet = sheets[activeSheet];
    const cols = sheet.cols;

    const visibleRows = [];
    sheet.rows.forEach((row, rIdx) => {
      if (rIdx === 0 || filterMode === 'all') {
        visibleRows.push(rIdx);
      } else if (row.some((v) => String(v ?? '').trim() !== '')) {
        visibleRows.push(rIdx);
      }
    });

    let html = '<thead><tr><th style="width:42px">#</th>';
    for (let c = 0; c < cols; c++) html += `<th>${colLetters(c)}</th>`;
    html += '</tr></thead><tbody>';

    visibleRows.forEach((rIdx) => {
      const row = sheet.rows[rIdx];
      const isHeader = rIdx === 0;
      html += `<tr class="${isHeader ? 'is-header-row' : ''}" data-r="${rIdx}">`;
      html += `<td class="excel-row-num">${rIdx + 1}</td>`;
      for (let cIdx = 0; cIdx < cols; cIdx++) {
        const val = row[cIdx] ?? '';
        const isSel = selected.r === rIdx && selected.c === cIdx;
        const isNum = !isHeader && val !== '' && typeof val === 'number';
        const display = isNum ? Number(val).toLocaleString('zh-CN') : escapeHtml(String(val));
        html += `<td data-r="${rIdx}" data-c="${cIdx}" class="${isSel ? 'is-selected' : ''} ${isNum ? 'is-num' : ''}">${display}</td>`;
      }
      html += '</tr>';
    });

    html += '</tbody>';
    table.innerHTML = html;

    if (sheet.rows[selected.r] && sheet.rows[selected.r][selected.c] !== undefined) {
      cellRefEl.textContent = `${colLetters(selected.c)}${selected.r + 1}`;
      formulaInput.value = String(sheet.rows[selected.r][selected.c] ?? '');
    } else {
      cellRefEl.textContent = 'A1';
      formulaInput.value = '';
    }

    table.querySelectorAll('td[data-r]').forEach((td) => {
      td.addEventListener('click', () => {
        selected = { r: Number(td.dataset.r), c: Number(td.dataset.c) };
        table.querySelectorAll('td.is-selected').forEach((el) => el.classList.remove('is-selected'));
        td.classList.add('is-selected');
        cellRefEl.textContent = `${colLetters(selected.c)}${selected.r + 1}`;
        formulaInput.value = String(sheet.rows[selected.r]?.[selected.c] ?? '');
      });
      if (canEdit) {
        td.addEventListener('dblclick', () => startInlineEdit(td));
      }
    });

    sheetsBar.innerHTML = '';
    sheets.forEach((s, idx) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'excel-sheet-tab' + (idx === activeSheet ? ' is-active' : '');
      btn.textContent = s.name;
      btn.addEventListener('click', () => {
        activeSheet = idx;
        selected = { r: 0, c: 0 };
        render();
      });
      sheetsBar.appendChild(btn);
    });
  }

  function startInlineEdit(td) {
    if (!canEdit) return;
    const r = Number(td.dataset.r);
    const c = Number(td.dataset.c);
    const sheet = sheets[activeSheet];
    const orig = String(sheet.rows[r][c] ?? '');
    const input = document.createElement('input');
    input.className = 'excel-cell-editor';
    input.value = orig;
    td.innerHTML = '';
    td.appendChild(input);
    input.focus();
    input.select();

    let finished = false;
    const commit = () => {
      if (finished) return;
      finished = true;
      if (input.value !== orig) {
        recordEdit(activeSheet, r, c, input.value);
      }
      render();
    };
    input.addEventListener('blur', commit);
    input.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        input.blur();
      } else if (e.key === 'Escape') {
        finished = true;
        render();
      }
    });
  }

  if (canEdit) {
    formulaInput.addEventListener('change', () => {
      const { r, c } = selected;
      if (!sheets[activeSheet].rows[r]) return;
      recordEdit(activeSheet, r, c, formulaInput.value);
      render();
    });
  }

  filterBtns.forEach((btn) => {
    btn.addEventListener('click', () => {
      filterMode = btn.dataset.excelFilter;
      filterBtns.forEach((b) => {
        const sel = b === btn;
        b.classList.toggle('is-selected', sel);
        b.setAttribute('aria-selected', sel ? 'true' : 'false');
      });
      render();
    });
  });

  async function saveXlsx() {
    if (!canEdit) return;
    const edits = Array.from(pendingEdits.values());
    if (!edits.length) {
      shell.showToast('当前没有待保存的修改');
      return;
    }
    try {
      const resp = await fetch('/api/office/xlsx/save', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          path: absPath,
          expectedMtimeMs: shell.getMtime() || undefined,
          edits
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
      pendingEdits.clear();
      if (data?.mtimeMs) shell.setMtime(data.mtimeMs);
      shell.setDirty(false);
      updateFab();
      shell.showToast('已保存表格修改');
    } catch {
      shell.showToast('保存请求失败');
    }
  }

  function updateFab() {
    if (!canEdit) {
      shell.setFabItems([], []);
      return;
    }
    shell.setFabItems(
      [
        {
          family: 'nf-office-toolbox-fab',
          iconHtml: OFFICE_FAB_ICONS.addRow,
          title: '新增行',
          onClick: () => {
            const sheet = sheets[activeSheet];
            const newRowIdx = sheet.rows.length;
            const newRow = new Array(sheet.cols).fill('');
            sheet.rows.push(newRow);
            selected = { r: newRowIdx, c: 0 };
            recordEdit(activeSheet, newRowIdx, 0, '');
            render();
            shell.showToast('已新增一行，双击单元格可直接编辑');
          }
        }
      ],
      [
        {
          family: 'nf-office-toolbox-fab',
          iconHtml: OFFICE_FAB_ICONS.save,
          title: '保存表格修改',
          primary: pendingEdits.size > 0,
          onClick: saveXlsx
        }
      ]
    );
  }

  updateFab();

  render();
}

export function disposeXlsx(pane) {
  if (typeof pane?._officeShellCleanup === 'function') {
    try { pane._officeShellCleanup(); } catch {}
    pane._officeShellCleanup = null;
  }
}

export default {
  name: 'xlsx',
  label: 'Excel 表格',
  extensions: ['.xls', '.xlsx', '.xlsm'],
  binary: true,
  priority: 100,
  render: viewXlsx,
  dispose: disposeXlsx
};
