// Native renderer for MCP Interactive Cards (stand.mcp.card/v1)
// Zero arbitrary script execution; all text rendered via textContent.

function deepEqual(a, b) {
  if (a === b) return true;
  if (Array.isArray(a) && Array.isArray(b)) {
    return a.length === b.length && a.every((v, i) => deepEqual(v, b[i]));
  }
  if (a && b && typeof a === 'object' && typeof b === 'object') {
    const ka = Object.keys(a);
    const kb = Object.keys(b);
    return ka.length === kb.length && ka.every((k) => deepEqual(a[k], b[k]));
  }
  return false;
}

function formatVal(val) {
  if (Array.isArray(val)) return val.length ? val.join(', ') : '(空)';
  if (typeof val === 'boolean') return val ? '是' : '否';
  if (val === null || val === undefined || val === '') return '(空)';
  return String(val);
}

function formatTimeHHMM(ms) {
  if (!ms) return '';
  const d = new Date(ms);
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  return `${hh}:${mm}`;
}

function statusBadgeText(status, changedCount, resolvedAtMs) {
  const timeStr = resolvedAtMs ? ` · ${formatTimeHHMM(resolvedAtMs)}` : '';
  if (status === 'confirmed') return `已确认${timeStr}`;
  if (status === 'cancelled') return `已取消${timeStr}`;
  if (status === 'expired') return `已过期${timeStr}`;
  if (status === 'failed') return `执行失败${timeStr}`;
  if (status === 'invalidated') return `已失效${timeStr}`;
  if (status !== 'pending') return `已结束${timeStr}`;
  if (changedCount > 0) return `待确认 · 已修改 ${changedCount} 项`;
  return '待确认';
}

function buildCardElement(msg, sendFn) {
  const card = msg.card || {};
  const fields = Array.isArray(card.fields) ? card.fields : [];
  const actions = Array.isArray(card.actions) && card.actions.length
    ? card.actions
    : [
        { id: 'confirm', label: '确认', style: 'primary' },
        { id: 'cancel', label: '取消', style: 'secondary' }
      ];
  const status = msg.status || 'pending';
  const isTerminal = status !== 'pending';
  const initialMap = {};
  const currentMap = {};
  const sourceFinal = (isTerminal && msg.finalValues && typeof msg.finalValues === 'object')
    ? msg.finalValues
    : null;

  for (const f of fields) {
    initialMap[f.key] = Array.isArray(f.value) ? [...f.value] : f.value;
    if (sourceFinal && Object.prototype.hasOwnProperty.call(sourceFinal, f.key)) {
      const fv = sourceFinal[f.key];
      currentMap[f.key] = Array.isArray(fv) ? [...fv] : fv;
    } else {
      currentMap[f.key] = Array.isArray(f.value) ? [...f.value] : f.value;
    }
  }

  const root = document.createElement('div');
  root.className = 'mcp-card';
  root.dataset.mcpCardId = msg.requestId || '';
  root.dataset.sessionId = msg.sessionId || '';
  root.dataset.status = status;

  // Header
  const header = document.createElement('div');
  header.className = 'mcp-card__header';
  const titleEl = document.createElement('h4');
  titleEl.className = 'mcp-card__title';
  titleEl.textContent = card.title || '确认操作';
  const badgeEl = document.createElement('span');
  badgeEl.className = 'mcp-card__badge';
  header.appendChild(titleEl);
  header.appendChild(badgeEl);
  root.appendChild(header);

  // Diff summary banner (state 2)
  const diffBanner = document.createElement('div');
  diffBanner.className = 'mcp-card__diff-summary';
  root.appendChild(diffBanner);

  // Error banner
  const errorEl = document.createElement('div');
  errorEl.className = 'mcp-card__error';
  root.appendChild(errorEl);

  const fieldsContainer = document.createElement('div');
  fieldsContainer.className = 'mcp-card__fields';
  root.appendChild(fieldsContainer);

  const fieldRefs = {};
  const emailFlushers = [];

  function refreshDiffState() {
    let changed = 0;
    for (const f of fields) {
      const ref = fieldRefs[f.key];
      if (!ref) continue;
      const beforeVal = initialMap[f.key];
      const afterVal = currentMap[f.key];
      const isDiff = !deepEqual(beforeVal, afterVal);
      if (isDiff) changed += 1;
      ref.fieldEl.classList.toggle('is-modified', isDiff);
      ref.beforeEl.textContent = formatVal(beforeVal);
      ref.afterEl.textContent = formatVal(afterVal);
    }
    if (!isTerminal) {
      root.dataset.state = changed > 0 ? 'modified' : 'pending';
      diffBanner.textContent = changed > 0 ? `已修改 ${changed} 项，确认后将回传 diff` : '';
      diffBanner.classList.toggle('is-visible', changed > 0);
    } else {
      root.dataset.state = status;
      diffBanner.classList.remove('is-visible');
    }
    const serverChangedCount = (msg.diff && typeof msg.diff.changedCount === 'number')
      ? msg.diff.changedCount
      : changed;
    badgeEl.textContent = statusBadgeText(status, serverChangedCount, msg.resolvedAtMs);
  }

  for (const f of fields) {
    const fieldEl = document.createElement('div');
    fieldEl.className = 'mcp-card__field';
    fieldEl.dataset.fieldKey = f.key;

    const labelRow = document.createElement('div');
    labelRow.className = 'mcp-card__label-row';
    const labelEl = document.createElement('label');
    labelEl.className = 'mcp-card__label';
    labelEl.textContent = f.required ? `${f.label} *` : f.label;
    const modTag = document.createElement('span');
    modTag.className = 'mcp-card__field-modified-tag';
    modTag.textContent = '已修改';
    labelRow.appendChild(labelEl);
    labelRow.appendChild(modTag);
    fieldEl.appendChild(labelRow);

    const editable = !isTerminal && f.editable !== false;
    if (!editable) {
      const ro = document.createElement('div');
      ro.className = 'mcp-card__readonly-val';
      ro.textContent = formatVal(currentMap[f.key]);
      fieldEl.appendChild(ro);
    } else if (f.type === 'textarea') {
      const ta = document.createElement('textarea');
      ta.className = 'mcp-card__textarea';
      ta.value = currentMap[f.key] == null ? '' : String(currentMap[f.key]);
      ta.addEventListener('input', () => {
        currentMap[f.key] = ta.value;
        refreshDiffState();
      });
      fieldEl.appendChild(ta);
    } else if (f.type === 'email_list') {
      const box = document.createElement('div');
      box.className = 'mcp-card__email-box';
      const input = document.createElement('input');
      input.type = 'text';
      input.className = 'mcp-card__email-input nf-field--bare';
      input.placeholder = '输入邮箱后按回车添加';

      function renderChips() {
        box.querySelectorAll('.mcp-card__email-chip').forEach((n) => n.remove());
        const list = Array.isArray(currentMap[f.key]) ? currentMap[f.key] : [];
        for (const email of list) {
          const chip = document.createElement('span');
          chip.className = 'mcp-card__email-chip';
          const txt = document.createElement('span');
          txt.textContent = email;
          const rm = document.createElement('button');
          rm.type = 'button';
          rm.className = 'mcp-card__email-remove';
          rm.textContent = '×';
          rm.title = '移除';
          rm.addEventListener('click', () => {
            currentMap[f.key] = (currentMap[f.key] || []).filter((e) => e !== email);
            renderChips();
            refreshDiffState();
          });
          chip.appendChild(txt);
          chip.appendChild(rm);
          box.insertBefore(chip, input);
        }
      }

      function commitPendingEmail() {
        const raw = input.value.trim();
        if (!raw) return;
        const parts = raw.split(/[,;\s]+/).map((s) => s.trim()).filter(Boolean);
        const list = Array.isArray(currentMap[f.key]) ? [...currentMap[f.key]] : [];
        for (const p of parts) {
          if (!list.includes(p)) list.push(p);
        }
        currentMap[f.key] = list;
        input.value = '';
        renderChips();
        refreshDiffState();
      }

      input.addEventListener('keydown', (ev) => {
        if (ev.key === 'Enter' || ev.key === ',') {
          ev.preventDefault();
          commitPendingEmail();
        }
      });
      input.addEventListener('blur', commitPendingEmail);
      emailFlushers.push(commitPendingEmail);

      box.appendChild(input);
      renderChips();
      fieldEl.appendChild(box);
    } else if (f.type === 'select') {
      const sel = document.createElement('select');
      sel.className = 'mcp-card__select';
      const opts = Array.isArray(f.options) ? f.options : [];
      for (const o of opts) {
        const optEl = document.createElement('option');
        optEl.value = o.value;
        optEl.textContent = o.label || o.value;
        if (String(currentMap[f.key]) === String(o.value)) optEl.selected = true;
        sel.appendChild(optEl);
      }
      sel.addEventListener('change', () => {
        currentMap[f.key] = sel.value;
        refreshDiffState();
      });
      fieldEl.appendChild(sel);
    } else if (f.type === 'boolean') {
      const row = document.createElement('label');
      row.className = 'mcp-card__checkbox-row';
      const cb = document.createElement('input');
      cb.type = 'checkbox';
      cb.checked = Boolean(currentMap[f.key]);
      const span = document.createElement('span');
      span.textContent = cb.checked ? '已开启' : '未开启';
      cb.addEventListener('change', () => {
        currentMap[f.key] = cb.checked;
        span.textContent = cb.checked ? '已开启' : '未开启';
        refreshDiffState();
      });
      row.appendChild(cb);
      row.appendChild(span);
      fieldEl.appendChild(row);
    } else if (f.type === 'number') {
      const inp = document.createElement('input');
      inp.type = 'number';
      inp.className = 'mcp-card__input';
      inp.value = currentMap[f.key] == null ? '' : String(currentMap[f.key]);
      inp.addEventListener('input', () => {
        const n = Number(inp.value);
        currentMap[f.key] = inp.value === '' || Number.isNaN(n) ? inp.value : n;
        refreshDiffState();
      });
      fieldEl.appendChild(inp);
    } else {
      const inp = document.createElement('input');
      inp.type = 'text';
      inp.className = 'mcp-card__input';
      inp.value = currentMap[f.key] == null ? '' : String(currentMap[f.key]);
      inp.addEventListener('input', () => {
        currentMap[f.key] = inp.value;
        refreshDiffState();
      });
      fieldEl.appendChild(inp);
    }

    // Inline diff row
    const diffRow = document.createElement('div');
    diffRow.className = 'mcp-card__diff-inline';
    const beforeEl = document.createElement('span');
    beforeEl.className = 'mcp-card__diff-before';
    const arrowEl = document.createElement('span');
    arrowEl.className = 'mcp-card__diff-arrow';
    arrowEl.textContent = '→';
    const afterEl = document.createElement('span');
    afterEl.className = 'mcp-card__diff-after';
    diffRow.appendChild(beforeEl);
    diffRow.appendChild(arrowEl);
    diffRow.appendChild(afterEl);
    fieldEl.appendChild(diffRow);

    fieldRefs[f.key] = { fieldEl, beforeEl, afterEl };
    fieldsContainer.appendChild(fieldEl);
  }

  if (!isTerminal) {
    const actionsRow = document.createElement('div');
    actionsRow.className = 'mcp-card__actions';
    const buttons = [];

    for (const act of actions) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'mcp-card__btn' +
        (act.style === 'primary' ? ' mcp-card__btn--primary' : '') +
        (act.style === 'danger' ? ' mcp-card__btn--danger' : '');
      btn.dataset.actionId = act.id;
      btn.textContent = act.label || act.id;
      btn.addEventListener('click', () => {
        emailFlushers.forEach((fn) => fn());
        errorEl.textContent = '';
        errorEl.classList.remove('is-visible');
        buttons.forEach((b) => { b.disabled = true; });
        if (typeof sendFn === 'function') {
          sendFn({
            type: 'mcpCardAction',
            requestId: msg.requestId,
            sessionId: msg.sessionId,
            decision: act.id,
            finalValues: currentMap
          });
        }
      });
      buttons.push(btn);
      actionsRow.appendChild(btn);
    }
    root.appendChild(actionsRow);
  } else {
    const footer = document.createElement('div');
    footer.className = 'mcp-card__terminal-footer';
    const changedCount = msg.diff && typeof msg.diff.changedCount === 'number' ? msg.diff.changedCount : 0;
    const prefix = status === 'confirmed'
      ? `✓ ${statusBadgeText(status, changedCount, msg.resolvedAtMs)}` +
        (changedCount > 0 ? ` · 已应用 ${changedCount} 项修改` : '')
      : statusBadgeText(status, changedCount, msg.resolvedAtMs);
    const summaryText = msg.resultSummary ? `\n${msg.resultSummary}` : '';
    footer.textContent = prefix + summaryText;
    footer.style.whiteSpace = 'pre-wrap';
    root.appendChild(footer);
  }

  refreshDiffState();
  return root;
}

export function renderMcpCard(chatContainer, msg, opts = {}) {
  if (!chatContainer || !msg || !msg.requestId) return null;
  const existing = chatContainer.querySelector(`[data-mcp-card-id="${CSS.escape(msg.requestId)}"]`);
  const cardEl = buildCardElement(msg, opts.sendFn);
  if (existing) {
    existing.replaceWith(cardEl);
    return cardEl;
  }
  const row = document.createElement('div');
  row.className = 'row ai mcp-card-row';
  row.appendChild(cardEl);
  chatContainer.appendChild(row);
  if (opts.scrollToBottom !== false) {
    chatContainer.scrollTop = chatContainer.scrollHeight;
  }
  return cardEl;
}

export function updateMcpCardInDom(msg, opts = {}) {
  if (!msg || !msg.requestId) return false;
  const nodes = document.querySelectorAll(`[data-mcp-card-id="${CSS.escape(msg.requestId)}"]`);
  if (!nodes.length) return false;
  nodes.forEach((node) => {
    const replacement = buildCardElement(msg, opts.sendFn);
    node.replaceWith(replacement);
  });
  return true;
}

export function showMcpCardActionError(requestId, errorText) {
  if (!requestId) return;
  const nodes = document.querySelectorAll(`[data-mcp-card-id="${CSS.escape(requestId)}"]`);
  nodes.forEach((node) => {
    const errEl = node.querySelector('.mcp-card__error');
    if (errEl) {
      errEl.textContent = errorText || '提交失败';
      errEl.classList.add('is-visible');
    }
    node.querySelectorAll('.mcp-card__btn').forEach((btn) => {
      if (btn instanceof HTMLButtonElement) btn.disabled = false;
    });
  });
}
