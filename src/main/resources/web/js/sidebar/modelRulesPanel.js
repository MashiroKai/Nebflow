// modelRulesPanel.js — 设置页「模型规则」面板（P5，设计 §4）。
//
// 形态：左 = 规则脚本 SVG 框图 + Monaco 只读源码切换，
// 右 = 编写区（草稿 → staging 差异预览 → 应用）。顶栏三态 switch：follow / slots / rules（仅 rules 时规则接管）。
// 保存期校验由后端 PUT /api/model-rules 执行（P2 validate），错误带行号回显到右栏。
//
// 文件 ask 绑定隔离 staging 副本，作为唯一可编辑暂存源。

import { t } from './../i18n.js';
import { escapeHtml } from './../utils.js';
import markdownViewer from './../viewers/markdown.js';
import { getAuthToken } from './../neblink.js';
import { emit, EVENTS } from './../events.js';
import { setHtmlTree } from './../dom.js';
import { createAskPanel, claimAskShell, releaseAskShell } from './../askPanel.js';
import { createAskFab, placeAskAnchor } from './../askFab.js';
import { sendWs, addAskFrameSink } from './../ws.js';
import state from './../state.js';

const MODES = ['follow', 'slots', 'rules'];

/** Toggle a node reference; leave the list untouched when the limit is reached. */
export function toggleRuleReference(references, node) {
  const index = references.findIndex(r => r.nodeId === node.id && r.ruleId === node.ruleId);
  if (index >= 0) return { references: references.filter((_, i) => i !== index), limited: false };
  if (references.length >= 8) return { references, limited: true };
  return { references: [...references, { ruleId: node.ruleId, nodeId: node.id, label: node.label, srcLine: node.srcLine }], limited: false };
}

async function api(path, opts = {}) {
  /** @type {Record<string, string>} */
  const headers = { 'Content-Type': 'application/json', ...(opts.headers || {}) };
  const tok = getAuthToken();
  if (tok) headers['Authorization'] = `Bearer ${tok}`;
  return fetch(path, { ...opts, headers });
}

/** 行级 LCS 差异（脚本短，O(n·m) 足够）。返回 [{kind:'eq'|'add'|'del', text}]。 */
export function lineDiff(oldText, newText) {
  const a = oldText.split('\n');
  const b = newText.split('\n');
  const n = a.length;
  const m = b.length;
  const dp = Array.from({ length: n + 1 }, () => new Array(m + 1).fill(0));
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      dp[i][j] = a[i] === b[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
    }
  }
  const out = [];
  let i = 0;
  let j = 0;
  while (i < n && j < m) {
    if (a[i] === b[j]) { out.push({ kind: 'eq', text: a[i] }); i++; j++; }
    else if (dp[i + 1][j] >= dp[i][j + 1]) { out.push({ kind: 'del', text: a[i] }); i++; }
    else { out.push({ kind: 'add', text: b[j] }); j++; }
  }
  while (i < n) out.push({ kind: 'del', text: a[i++] });
  while (j < m) out.push({ kind: 'add', text: b[j++] });
  return out;
}

function diagramHtml(diagram) {
  if (!diagram || !Array.isArray(diagram.nodes) || diagram.nodes.length === 0) {
    return `<div class="mr-empty">${escapeHtml(t('modelRules.diagramEmpty'))}</div>`;
  }
  const positions = new Map();
  const wrap = (value, width = 22) => {
    const lines = [''];
    let size = 0;
    for (const char of String(value)) {
      const weight = char.codePointAt(0) > 255 ? 2 : 1;
      if (size + weight > width) { lines.push(''); size = 0; }
      lines[lines.length - 1] += char;
      size += weight;
    }
    return lines;
  };
  const textLines = diagram.nodes.map(node => [wrap(node.label), wrap(`${node.ruleId} · L${Number(node.srcLine) || 1}`)]);
  const height = Math.max(50, ...textLines.map(([label, rule]) => 12 + (label.length + rule.length) * 16));
  const step = height + 15;
  const nodes = diagram.nodes.map((node, index) => {
    const x = 42;
    const y = 12 + index * step;
    positions.set(node.id, { x, y });
    const label = escapeHtml(String(node.label));
    const rule = escapeHtml(String(node.ruleId));
    const line = Number(node.srcLine) || 1;
    const lines = textLines[index].flat().map((text, i) => `<text x="${x + 10}" y="${y + 18 + i * 16}">${escapeHtml(text)}</text>`).join('');
    return `<g class="mr-svg-node${node.kind === 'freeze' ? ' mr-svg-freeze' : ''}" role="button" tabindex="0" data-node-id="${escapeHtml(String(node.id))}" data-rule-id="${rule}" data-src-line="${line}" aria-label="${rule}: ${label}, L${line}"><rect x="${x}" y="${y}" width="190" height="${height}" rx="10"/>${lines}</g>`;
  }).join('');
  const edges = (diagram.edges || []).map((edge, index) => {
    const from = positions.get(edge.from);
    const to = positions.get(edge.to);
    if (!from || !to) return '';
    const dash = edge.kind === 'overflow' ? ' stroke-dasharray="6 4"' : '';
    const lane = 10 + (index % 5) * 5;
    return `<path class="mr-svg-edge" d="M${from.x} ${from.y + height / 2} H${lane} V${to.y + height / 2} H${to.x}"${dash}/>`;
  }).join('');
  return `<div class="mr-diagram-scroll" tabindex="0"><svg class="mr-svg" viewBox="0 0 244 ${Math.max(90, diagram.nodes.length * step + 12)}" role="group">${edges}${nodes}</svg></div>`;
}

/**
 * 挂载「模型规则」节到宿主。返回卸载函数（重渲时先卸后挂，不叠监听）。
 * @param {HTMLElement|null} host
 * @returns {() => void}
 */
export function mountModelRulesSection(host, footer) {
  if (!host) return () => {};
  let saved = '';
  let mode = 'follow';
  let view = 'diagram';
  let diagram = null;
  let loadError = null;
  let errors = [];
  let status = '';
  let draft = '';
  let staged = null;
  let lastAction = null;
  let validating = false;
  let disposed = false;
  let revision = 0;
  let editorGeneration = 0;
  let focusLine = null;
  let askFace = null;
  let mobileShell = null;
  let askOff = null;
  let askSession = null;
  let askPath = '';
  /** @type {{ruleId:string,nodeId:string,label:string,srcLine:number}[]} */
  let references = [];
  let referenceNotice = '';
  const currentNode = ref => (diagram?.nodes || []).find(n => n.id === ref.nodeId && n.ruleId === ref.ruleId);
  const referenceText = () => references.map(ref => {
    const node = currentNode(ref);
    if (!node) return t('modelRules.referenceInvalidText', { label: ref.label, reason: t('modelRules.referenceMissing') });
    const line = Math.max(1, Number(node.srcLine) || 1);
    const source = saved.split('\n')[line - 1] || '';
    return `<rule-node ruleId="${escapeHtml(ref.ruleId)}" nodeId="${escapeHtml(ref.nodeId)}" label="${escapeHtml(String(node.label))}" srcLine="${line}" lines="${line}-${line}">${escapeHtml(source)}</rule-node>`;
  }).join('\n');
  const clearReferences = () => { references = []; referenceNotice = ''; renderReferences(); };
  const renderReferences = () => {
    const tray = askFace?.root.querySelector('.mr-references');
    if (!tray) return;
    tray.replaceChildren();
    references.forEach(ref => {
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'mr-reference';
      const valid = !!currentNode(ref);
      button.textContent = `${ref.ruleId}: ${ref.label} · L${ref.srcLine}${valid ? '' : ` — ${t('modelRules.referenceMissing')}`} ×`;
      button.setAttribute('aria-label', t('modelRules.referenceRemove', { label: ref.label }));
      button.addEventListener('click', () => { references = references.filter(r => r !== ref); renderReferences(); });
      tray.appendChild(button);
    });
    const notice = document.createElement('span');
    notice.setAttribute('role', 'status');
    notice.textContent = referenceNotice;
    tray.appendChild(notice);
  };

  const positionAsk = () => {
    const button = /** @type {HTMLElement} */ (footer?.querySelector('.rules-footer-ask'));
    const entry = /** @type {HTMLElement} */ (host.querySelector('.mr-ask-entry'));
    const area = /** @type {HTMLElement} */ (document.querySelector('#settings-content'));
    if (!button || !entry || !area) return;
    const rect = area.getBoundingClientRect();
    const header = document.querySelector('.settings-modal-header, .mobile-page-header');
    const hr = header?.getBoundingClientRect();
    const bounds = { left: Math.max(0, rect.left), right: Math.min(innerWidth, rect.right), top: Math.max(0, rect.top, hr?.bottom || 0), bottom: Math.min(innerHeight, rect.bottom) };
    bounds.width = bounds.right - bounds.left;
    const size = button.getBoundingClientRect();
    const gap = parseFloat(getComputedStyle(entry).getPropertyValue('--ds-space-4')) || 16;
    const dock = /** @type {HTMLElement | null | undefined} */ (askFace?.root);
    const mobile = document.body.classList.contains('mobile-layer');
    if (mobile && dock && askFace?.isOpen()) {
      // 走组件对外的方法面（dialog.inputRow = 输入条行），不摸 askDock 的私有
      // .ask-input 结构类 —— component-contract R4 组件 DOM 外泄。
      const input = askFace.dialog.inputRow;
      const footerHeight = footer?.getBoundingClientRect().height || 0;
      const clearance = (input?.getBoundingClientRect().height || 0) + footerHeight;
      area.style.setProperty('--rules-ask-clearance', `${Math.ceil(clearance)}px`);
      const footerTop = footer?.getBoundingClientRect().top;
      if (footerTop != null) dock.style.setProperty('bottom', `${Math.max(0, innerHeight - footerTop)}px`, 'important');
    }
    const origin = host.querySelector('.mr-left').getBoundingClientRect();
    entry.style.setProperty('--mr-ask-max-height', `${Math.max(0, bounds.bottom - bounds.top - 8)}px`);
    const anchor = button.getBoundingClientRect();
    const x = anchor.left;
    const y = anchor.top;
    const width = Math.min(372, bounds.width - 24);
    entry.style.setProperty('--mr-ask-width', `${width}px`);
    const height = dock ? Math.min(dock.getBoundingClientRect().height, bounds.bottom - bounds.top - 8) : 84;
    const clampInside = (value, min, max) => Math.max(Math.ceil(min), Math.min(Math.round(value), Math.floor(max)));
    const top = clampInside(y - gap - height < bounds.top + 4 && y + size.height + gap + height <= bounds.bottom - 4 ? y + size.height + gap : y - gap - height, bounds.top + 4, bounds.bottom - height - 4);
    const left = clampInside(x + size.width - width, bounds.left + 12, bounds.right - width - 12);
    if (dock && !mobile) { dock.style.left = `${left - origin.left}px`; dock.style.top = `${top - origin.top}px`; }
  };
  const closeAsk = () => {
    const area = /** @type {HTMLElement | null} */ (document.querySelector('#settings-content'));
    area?.classList.remove('rules-ask-open');
    area?.style.removeProperty('--rules-ask-clearance');
    releaseAskShell(closeAsk);
    askOff?.(); askOff = null;
    askFace?.destroy(); askFace = null;
    mobileShell?.remove(); mobileShell = null;
    footer?.querySelector('.rules-footer-ask')?.classList.remove('open');
    askSession = null; askPath = '';
    positionAsk();
  };

  const openAsk = async () => {
    if (!staged?.path) return;
    if (askFace?.isOpen()) { closeAsk(); footer?.querySelector('.rules-footer-ask')?.classList.remove('open'); return; }
    const path = staged.path;
    const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(path));
    if (disposed || staged?.path !== path) return;
    const sid = 'ask-' + Array.from(new Uint8Array(bytes).slice(0, 4), b => b.toString(16).padStart(2, '0')).join('');
    closeAsk();
    askPath = path;
    askSession = { sid, fileName: path.split('/').pop(), msgs: [], stateSent: false, unread: false };
    const fileSession = askSession;
    askFace = createAskPanel({ dialog: {
      tt: (zh, en) => document.documentElement.lang.startsWith('zh') ? zh : en,
      panelClass: 'ask-dock', placeholder: t('modelRules.draftLabel'),
      activeSession: () => fileSession, canSubmit: () => !!askPath,
      draftReferences: referenceText, clearDraftReferences: clearReferences,
      ensureSession: async () => fileSession,
      ensureBound: s => { s.stateSent = true; sendWs({ type: 'askOpen', file: { absPath: path, name: s.fileName }, mainSessionId: state.activeSessionId || '' }); },
      send: (s, content, attachments) => sendWs({ type: 'askQuestion', sessionId: s.sid, content, mainSessionId: state.activeSessionId || '', ...(attachments?.length ? { attachments } : {}) }),
      frameKind: msg => ({ askState: 'state', textDelta: 'delta', done: 'done', interrupted: 'interrupted', error: 'error', askError: 'error', user: 'user' })[msg.type] || null,
    } });
    askOff = addAskFrameSink(msg => {
      if (msg.sessionId !== sid || !askFace) return;
      askFace.dialog.consume(msg, fileSession);
      if (['askEditApplied', 'done'].includes(msg.type)) void refreshStaging();
    });
    const tray = document.createElement('div');
    tray.className = 'mr-references';
    tray.setAttribute('aria-label', t('modelRules.referenceTray'));
    askFace.dialog.input.parentElement?.before(tray);
    if (document.body.classList.contains('mobile-layer')) {
      mobileShell = document.createElement('div');
      mobileShell.className = 'mr-mobile-ask-shell';
      mobileShell.style.display = 'contents';
      mobileShell.appendChild(askFace.root);
      document.body.appendChild(mobileShell);
    } else host.querySelector('.mr-ask-host')?.appendChild(askFace.root);
    renderReferences();
    claimAskShell(closeAsk);
    askFace.open();
    if (document.body.classList.contains('mobile-layer')) document.querySelector('#settings-content')?.classList.add('rules-ask-open');
    positionAsk();
    requestAnimationFrame(positionAsk);
    footer?.querySelector('.rules-footer-ask')?.classList.add('open');
    fileSession.stateSent = true;
    sendWs({ type: 'askOpen', file: { absPath: path, name: fileSession.fileName }, mainSessionId: state.activeSessionId || '' });
  };

  const refreshStaging = async () => {
    if (!staged) return;
    const id = staged.id;
    const r = await api(`/api/model-rules/staging/${encodeURIComponent(id)}`);
    if (!r.ok || disposed || staged?.id !== id) return;
    const updated = await r.json();
    if (disposed || staged?.id !== id) return;
    staged = updated;
    draft = updated.candidate;
    errors = [];
    const validation = await api('/api/model-rules/validate', { method: 'POST', body: JSON.stringify({ source: draft }) });
    if (disposed || staged?.id !== id) return;
    if (!validation.ok) {
      const result = await validation.json().catch(() => ({}));
      errors = Array.isArray(result.errors) ? result.errors : [];
    }
    render();
  };

  const render = () => {
    const generation = ++editorGeneration;
    const previousPane = /** @type {any} */ (host.querySelector('.mr-source-wrap'));
    previousPane?._editorHandle?.dispose({ disposeModel: true });
    const stagedDiff = lineDiff(saved, staged?.candidate ?? saved).filter((d) => d.kind !== 'eq');
    const diffHtml = stagedDiff.length === 0
      ? `<div class="mr-empty">${escapeHtml(t('modelRules.noChanges'))}</div>`
      : `<pre class="mr-diff">${stagedDiff.map((d) =>
          `<div class="mr-diff-${d.kind}">${d.kind === 'add' ? '+' : '-'} ${escapeHtml(d.text)}</div>`).join('')}</pre>`;
    const errHtml = errors.length
      ? `<ul class="mr-errors">${errors.map((e) =>
          `<li><button type="button" data-error-line="${Number(e.line) || 1}" data-err-line="${Number(e.line) || 1}">${escapeHtml(t('modelRules.errLine', { line: e.line }))}：${escapeHtml(e.message)}</button></li>`).join('')}</ul>`
      : '';
    const actionsHtml = `<div class="mr-actions ds-btn-row ds-btn-row--text">
      <button type="button" class="ds-btn-row__item" data-act="stage" ${validating ? 'disabled' : ''}>${escapeHtml(t('modelRules.stage'))}</button>
      <button type="button" class="ds-btn-row__item ds-btn-row__item--primary" data-act="apply" ${staged === null || validating || errors.length ? 'disabled' : ''}>${escapeHtml(t('modelRules.apply'))}</button>
      <button type="button" class="ds-btn-row__item" data-act="reject" ${staged === null || validating ? 'disabled' : ''}>${escapeHtml(t('modelRules.reject'))}</button>
      ${lastAction ? `<button type="button" class="ds-btn-row__item" data-act="retry" ${validating ? 'disabled' : ''}>${escapeHtml(t('modelRules.retry'))}</button>` : ''}
    </div>`;
    const centerSlot = footer?.querySelector('.mp-mode-footer-center');
    setHtmlTree(host, `
      <div class="mr-root" data-mode="${mode}">
        ${loadError ? `<div class="mr-error">${escapeHtml(loadError)}</div>` : ''}
        ${centerSlot ? '' : `<div class="mr-topbar">${actionsHtml}</div>`}
        <div class="mr-cols">
          <section class="mr-left">
            <span class="mr-ask-entry"><span class="mr-ask-host"></span></span>
            <div class="mr-source-wrap canvas-tab-pane active"></div>
          </section>
          <section class="mr-right">
            <div class="mr-status">${escapeHtml(status)}</div>
            ${(staged?.hunks || []).map(h => `<div class="mr-hunk"><span>${escapeHtml(h.id)}</span><button type="button" class="cfg-btn set-btn" data-act="accept-hunk" data-hunk="${escapeHtml(h.id)}" ${validating || errors.length ? 'disabled' : ''}>${escapeHtml(t('modelRules.apply'))}</button><button type="button" class="cfg-btn set-btn" data-act="reject-hunk" data-hunk="${escapeHtml(h.id)}" ${validating ? 'disabled' : ''}>${escapeHtml(t('modelRules.reject'))}</button></div>`).join('')}
            ${errHtml}
            <div class="mr-staging-title">${escapeHtml(t('modelRules.stagedDiff'))}</div>
            ${diffHtml}
          </section>
        </div>
      </div>`);
    if (centerSlot) setHtmlTree(/** @type {HTMLElement} */ (centerSlot), actionsHtml);
    const askButton = createAskFab({ title: 'Ask', label: 'Ask', className: 'rules-footer-ask' });
    askButton.disabled = !staged || validating;
    askButton.addEventListener('click', () => void openAsk());
    footer?.querySelector('.mp-mode-footer-right')?.replaceChildren(askButton);
    let sourceButton = footer?.querySelector('.rules-footer-source');
    if (!sourceButton && footer) {
      sourceButton = document.createElement('button');
      sourceButton.type = 'button';
      sourceButton.className = 'canvas-button g2-fab rules-footer-source';
      sourceButton.setAttribute('aria-label', t('canvas.viewSource'));
      sourceButton.addEventListener('click', () => /** @type {HTMLElement|null} */ (host.querySelector('.canvas-source-toggle'))?.click());
      footer.querySelector('.mp-mode-footer-left')?.replaceChildren(sourceButton);
    }
    if (sourceButton && !sourceButton.firstChild) {
      const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
      svg.setAttribute('viewBox', '0 0 24 24');
      svg.setAttribute('width', '18'); svg.setAttribute('height', '18');
      svg.setAttribute('fill', 'none'); svg.setAttribute('stroke', 'currentColor'); svg.setAttribute('stroke-width', '2');
      const eye = document.createElementNS('http://www.w3.org/2000/svg', 'path');
      eye.setAttribute('d', 'M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12z');
      const pupil = document.createElementNS('http://www.w3.org/2000/svg', 'circle');
      pupil.setAttribute('cx', '12'); pupil.setAttribute('cy', '12'); pupil.setAttribute('r', '3');
      svg.append(eye, pupil); sourceButton.appendChild(svg);
    }
    if (askFace) { if (!mobileShell) host.querySelector('.mr-ask-host')?.appendChild(askFace.root); askButton.classList.toggle('open', askFace.isOpen()); }
    renderReferences();
    positionAsk();
    requestAnimationFrame(positionAsk);
    const wrap = /** @type {HTMLElement} */ (host.querySelector('.mr-source-wrap'));
    void markdownViewer.render(wrap, { content: saved, absPath: '', anchor: null, fileName: 'model-rules.dsl', readOnly: true, remoteSaveDisabled: false, lang: 'model-rules', ruleGraph: diagram })
      .catch((err) => { if (!disposed && generation === editorGeneration) wrap.textContent = String(err); });
    bind();
  };

  const onClick = async (ev) => {
    const el = ev.target instanceof Element ? ev.target.closest('button, [data-src-line]') : null;
    if (!el || (!host.contains(el) && !footer?.contains(el))) return;
    if (el.dataset.modeSet) return setMode(el.dataset.modeSet);
    if (el.dataset.view) { view = el.dataset.view; return render(); }
    if (el.dataset.errorLine) {
      view = 'source';
      focusLine = Math.max(1, Number(el.dataset.errorLine) || 1);
      render();
      return;
    }
    if (el.dataset.srcLine) {
      const node = (diagram?.nodes || []).find(n => n.id === el.dataset.nodeId && n.ruleId === el.dataset.ruleId);
      if (node) {
        const result = toggleRuleReference(references, node);
        references = result.references;
        referenceNotice = result.limited ? t('modelRules.referenceLimit') : '';
      }
      view = 'source';
      focusLine = Math.max(1, Number(el.dataset.srcLine) || 1);
      render();
      return;
    }
    if (el.dataset.act === 'stage') {
      const candidate = saved;
      const requestRevision = ++revision;
      staged = null;
      validating = true;
      status = '';
      errors = [];
      render();
      try {
        const r = await api('/api/model-rules/validate', { method: 'POST', body: JSON.stringify({ source: candidate }) });
        if (disposed || requestRevision !== revision) return;
        if (r.ok) {
          const created = await api('/api/model-rules/staging', { method: 'POST', body: JSON.stringify({ source: candidate }) });
          if (!created.ok) throw new Error(`HTTP ${created.status}`);
          const result = await created.json();
          if (!disposed && requestRevision === revision) {
            if (result.base !== saved) throw new Error('Source changed during review');
            staged = result;
          }
        }
        else if (r.status === 422) {
          const j = await r.json();
          errors = Array.isArray(j.errors) ? j.errors : [];
          status = t('modelRules.rejected');
        } else status = `${t('modelRules.saveFailed')}: HTTP ${r.status}`;
      } catch (e) {
        if (!disposed && requestRevision === revision) status = `${t('modelRules.saveFailed')}: ${e.message || e}`;
      } finally {
        if (!disposed && requestRevision === revision) { validating = false; render(); }
      }
      return;
    }
    if (staged && !validating) {
      if (el.dataset.act === 'ask') await openAsk();
      else if (el.dataset.act === 'apply') await resolveAction('accept', null);
      else if (el.dataset.act === 'reject') await resolveAction('reject', null);
      else if (el.dataset.act === 'accept-hunk') await resolveAction('accept', el.dataset.hunk);
      else if (el.dataset.act === 'reject-hunk') await resolveAction('reject', el.dataset.hunk);
      else if (el.dataset.act === 'retry' && lastAction) await resolveAction(lastAction.action, lastAction.hunkId);
    }
  };

  const bind = () => {
    /* 事件走宿主委托，无需逐节点绑定 */
  };

  const load = async () => {
    try {
      const r = await api('/api/model-rules');
      if (!r.ok) throw new Error(`HTTP ${r.status}`);
      const j = await r.json();
      saved = j.source || '';
      draft = saved;
      mode = MODES.includes(j.mode) ? j.mode : 'follow';
      diagram = j.diagram || null;
      loadError = j.error ? `${t('modelRules.loadError')}: ${j.error}` : null;
    } catch (e) {
      loadError = `${t('modelRules.loadFailed')}: ${e && e.message ? e.message : e}`;
    }
    render();
  };

  const setMode = async (m) => {
    const r = await api('/api/model-rules/mode', { method: 'PUT', body: JSON.stringify({ mode: m }) });
    if (r.ok) { mode = m; status = t('modelRules.modeSaved'); }
    else status = `${t('modelRules.saveFailed')}: HTTP ${r.status}`;
    render();
  };

  const resolveAction = async (action, hunkId) => {
    if (!staged) return;
    const request = { action, revision: staged.revision, hunkId };
    const id = staged.id;
    validating = true;
    lastAction = null;
    render();
    try {
      const r = await api(`/api/model-rules/staging/${encodeURIComponent(id)}/resolve`, { method: 'POST', body: JSON.stringify(request) });
      const result = await r.json().catch(() => ({}));
      if (disposed) return;
      if (r.ok) {
        staged = result.resolved ? null : result;
        if (!staged) closeAsk();
        errors = [];
        if (action === 'accept') {
          const remaining = staged;
          await load();
          staged = remaining;
          if (remaining) draft = remaining.candidate;
          emit(host, EVENTS.MODEL_RULES_SAVED);
        } else if (staged) draft = staged.candidate;
        else draft = saved;
        status = t('modelRules.applied');
      } else if (r.status === 422) {
        errors = Array.isArray(result.errors) ? result.errors : [];
        status = t('modelRules.rejected');
      } else {
        lastAction = { action, hunkId };
        status = `${t('modelRules.saveFailed')}: ${result.error || `HTTP ${r.status}`}`;
      }
    } catch (e) {
      lastAction = { action, hunkId };
      status = `${t('modelRules.saveFailed')}: ${e.message || e}`;
    } finally {
      validating = false;
      if (!disposed) render();
    }
  };

  const onKeyDown = (ev) => {
    if ((ev.key === 'Enter' || ev.key === ' ') && ev.target instanceof Element && ev.target.matches('[data-src-line]')) {
      ev.preventDefault();
      void onClick(ev);
    }
  };
  host.addEventListener('click', onClick);
  footer?.addEventListener('click', onClick);
  host.addEventListener('keydown', onKeyDown);
  window.addEventListener('scroll', positionAsk, true);
  window.addEventListener('resize', positionAsk);
  const askResize = new ResizeObserver(positionAsk);
  askResize.observe(host);
  setHtmlTree(host, `<div class="mr-empty">${escapeHtml(t('modelRules.loading'))}</div>`);
  void load();

  return () => {
    disposed = true;
    closeAsk();
    revision++;
    editorGeneration++;
    askResize.disconnect();
    window.removeEventListener('scroll', positionAsk, true);
    window.removeEventListener('resize', positionAsk);
    host.removeEventListener('keydown', onKeyDown);
    host.removeEventListener('click', onClick);
    footer?.removeEventListener('click', onClick);
    host.replaceChildren();
    footer?.querySelector('.mp-mode-footer-left')?.replaceChildren();
    footer?.querySelector('.mp-mode-footer-center')?.replaceChildren();
    footer?.querySelector('.mp-mode-footer-right')?.replaceChildren();
  };
}
