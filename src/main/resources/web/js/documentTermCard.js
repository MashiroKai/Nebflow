// Document-reference preview. The doc-metadata API is queried on every opening so
// a freshly produced document (and a fresh frontmatter edit) shows up without a
// page reload; no live-registry cache is involved.
// 批注（canvas-popup-unify 批 ④ · 2026-11-22）：批前这里按 basename 查词条库再用
// `documentIdentity` 反算绝对路径 —— 词条库只收**已登记提要**的文档，没有提要的
// 产出文档查不到 ⇒ 弹窗空白。现在改查文档元数据端点（服务端按路径读文档本身），
// 身份判定由服务端的路径解析承担，本文件不再自己猜。
import { authHeaders } from './flowHelpers.js';
import { t } from './i18n.js';
import { createUiCloseButton } from './uiKit.js';
import { createBotIdentityPill } from './components/botIdentityPill.js';
import { getDeviceRosterSnapshot } from './deviceRoster.js';

// 设备 token 形状（36 位 GUID / 无连字符 32 位 hex）：用户视角不需要看到它，
// 只有解析不出设备名时才允许省略整段（作者令 2026-12-12「关联项目的时候用户的
// 视角不需要看到 token 地址」）。设备名真源 = deviceRoster 的单一读取点。
const DEVICE_TOKEN_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$|^[0-9a-f]{32}$/i;

/**
 * 项目卡「设备」段的用户可读文案。
 * 顺序：花名册按 id 命中名 → 本机项目恒「本机」→ 非 token 形状的存储值原样 → 空（省略该段）。
 * @param {any} project
 * @returns {string}
 */
function resolveProjectDeviceLabel(project) {
  const raw = typeof project?.device === 'string' ? project.device.trim() : '';
  if (!raw) return project?.local ? '本机' : '';
  const snap = getDeviceRosterSnapshot();
  const all = snap ? [snap.self, ...(Array.isArray(snap.peers) ? snap.peers : [])] : [];
  const hit = all.find((d) => d && d.id === raw);
  // 花名册缺名时 deviceRoster 会拿 id 当 name（deviceRoster.js:44/56）——那不是设备名，
  // 不能把它当解析结果，继续往下走。
  if (hit && hit.name && hit.name !== raw) return hit.name;
  if (project?.local) return '本机';
  return DEVICE_TOKEN_RE.test(raw) ? '' : raw;
}

function positionCard(card, trigger) {
  const vv = typeof window !== 'undefined' ? window.visualViewport : null;
  const vpLeft = vv ? vv.offsetLeft : 0;
  const vpTop = vv ? vv.offsetTop : 0;
  const vpW = vv ? vv.width : window.innerWidth;
  const vpH = vv ? vv.height : window.innerHeight;
  const margin = 16;
  const gap = 8;
  const r = trigger.getBoundingClientRect();
  card.style.maxHeight = `${Math.max(160, vpH - margin * 2)}px`;
  const cardW = card.offsetWidth;
  const cardH = card.offsetHeight;
  const x = Math.max(vpLeft + margin, Math.min(r.left, vpLeft + vpW - cardW - margin));
  const spaceBelow = (vpTop + vpH - margin) - (r.bottom + gap);
  const spaceAbove = (r.top - gap) - (vpTop + margin);
  let y;
  if (spaceBelow >= cardH || spaceBelow >= spaceAbove) {
    y = r.bottom + gap;
    if (spaceBelow < cardH) card.style.maxHeight = `${Math.max(120, spaceBelow)}px`;
  } else {
    const avail = Math.max(120, spaceAbove);
    if (spaceAbove < cardH) card.style.maxHeight = `${avail}px`;
    const clampedH = Math.min(cardH, avail);
    y = Math.max(vpTop + margin, r.top - clampedH - gap);
  }
  card.style.left = `${x}px`;
  card.style.top = `${y}px`;
}

let active = null;
let generation = 0;
function closeCard(restore = true) {
  generation++;
  if (!active) return;
  const { card, trigger, onClose } = active;
  card.remove();
  active = null;
  onClose?.();
  if (restore && trigger && trigger.isConnected && typeof trigger.focus === 'function') trigger.focus();
}
document.addEventListener('keydown', e => {
  if (e.key === 'Escape' && active) { e.preventDefault(); closeCard(); }
});
document.addEventListener('pointerdown', e => {
  const inTrigger = active && active.trigger && typeof active.trigger.contains === 'function' && active.trigger.contains(e.target);
  if (active && !active.card.contains(e.target) && !inTrigger) {
    const trigger = active.trigger;
    closeCard(false);
    setTimeout(() => { if (trigger && trigger.isConnected && typeof trigger.focus === 'function' && !active) trigger.focus(); }, 0);
  }
}, true);
document.addEventListener('canvas-tab-switched', () => closeCard(false));

/** Preview an identified document; openDocument preserves its existing navigation. */
export function closeDocumentTermCard() { closeCard(false); }

export async function showDocumentTermCard(trigger, { path = '', title = '', remote = false, openDocument = null, term = null, project = null, onClose = null }) {
  closeCard(false);
  const card = document.createElement('section');
  card.className = 'document-term-card';
  card.setAttribute('role', 'dialog');
  card.setAttribute('aria-label', '文档词条');
  const heading = document.createElement('strong');
  const summary = document.createElement('div');
  summary.className = 'document-term-summary';
  const metadata = document.createElement('div');
  metadata.className = 'document-term-meta';
  const pathEl = document.createElement('div');
  pathEl.className = 'document-term-path';
  const button = document.createElement('button');
  button.type = 'button'; button.className = 'document-term-open';
  button.setAttribute('aria-label', '打开原文档');
  button.textContent = '↗ 打开原文档';
  heading.textContent = title || path.split(/[\\/]/).pop() || '文档';
  summary.textContent = '此文档暂无提要';
  metadata.textContent = '状态：—　更新：—';
  pathEl.textContent = path;
  if (project) {
    const header = document.createElement('div');
    header.className = 'document-term-header';
    const closeBtn = createUiCloseButton({
      className: 'document-term-close',
      ariaLabel: t('termPreview.close'),
      title: t('termPreview.close'),
      onClick: () => closeCard(true),
    });
    header.append(closeBtn, heading);
    card.append(header, summary, metadata, pathEl, button);
  } else {
    card.append(heading, summary, metadata, pathEl, button);
  }
  document.body.append(card);
  active = { card, trigger, onClose };
  const current = ++generation;
  positionCard(card, trigger);
  let resolvedPath = '';
  button.addEventListener('click', () => { if (!term && !project) { closeCard(false); openDocument(resolvedPath); } });
  // Place the button immediately after the trigger in keyboard order without
  // relying on body insertion order.
  card.addEventListener('keydown', e => { if (e.key === 'Tab' && e.shiftKey && document.activeElement === card.querySelector('button:not([hidden])')) { e.preventDefault(); if (typeof trigger?.focus === 'function') trigger.focus(); } });
  if (typeof trigger?.addEventListener === 'function') {
    trigger.addEventListener('keydown', function enterCard(e) {
      if (!active || active.trigger !== trigger) { trigger.removeEventListener?.('keydown', enterCard); return; }
      if (e.key === 'Tab' && !e.shiftKey) {
        const action = card.querySelector(/** @type {'button'} */ ('button:not([hidden])'));
        if (action) { e.preventDefault(); action.focus(); }
      }
    });
  }
  if (term) {
    card.setAttribute('aria-label', '词条预览');
    summary.setAttribute('aria-live', 'polite');
    pathEl.hidden = true;
    const header = document.createElement('div');
    header.className = 'document-term-header';
    const badgeEl = document.createElement('span');
    badgeEl.className = 'document-term-badge';
    badgeEl.hidden = true;
    heading.replaceWith(header);
    header.append(heading, badgeEl);
    const errorEl = document.createElement('div');
    errorEl.className = 'document-term-error';
    errorEl.setAttribute('role', 'status');
    errorEl.setAttribute('aria-live', 'polite');
    errorEl.hidden = true;
    button.before(errorEl);
    const revealBtn = document.createElement('button');
    revealBtn.type = 'button';
    revealBtn.className = 'document-term-open document-term-secondary document-term-reveal';
    revealBtn.textContent = '在文件浏览器中显示';
    revealBtn.hidden = true;
    button.after(revealBtn);
    let currentData = term;
    const runWithPreflight = async (btn, idleLabel, actionFn) => {
      if (!actionFn || btn.disabled) return;
      if (typeof currentData?.preflight !== 'function') {
        closeCard(false);
        actionFn();
        return;
      }
      button.disabled = true;
      revealBtn.disabled = true;
      btn.textContent = '验证中…';
      errorEl.hidden = true;
      try {
        const res = await currentData.preflight();
        if (active?.card !== card) return;
        if (res && res.allowed) {
          closeCard(false);
          actionFn(res);
          return;
        }
        errorEl.textContent = (res && res.message) ? res.message : '来源不可访问';
        errorEl.hidden = false;
      } catch {
        if (active?.card !== card) return;
        errorEl.textContent = '来源预检失败，请重试';
        errorEl.hidden = false;
      } finally {
        if (active?.card === card) {
          btn.textContent = idleLabel;
          button.disabled = false;
          revealBtn.disabled = false;
        }
      }
    };
    const update = (data) => {
      if (active?.card !== card) return;
      currentData = data;
      heading.textContent = data.title || '词条';
      summary.textContent = data.summary || '';
      summary.classList.toggle('document-term-empty', Boolean(data.empty));
      metadata.textContent = data.metadata || '';
      metadata.hidden = !data.metadata;
      if (data.error) {
        errorEl.textContent = data.error;
        errorEl.hidden = false;
      } else {
        errorEl.textContent = '';
        errorEl.hidden = true;
      }
      const openLabel = data.openLabel || `↗ ${t('termPreview.openSource')}`;
      button.hidden = !data.open;
      button.disabled = false;
      button.textContent = data.open ? openLabel : '';
      if (data.open) button.setAttribute('aria-label', openLabel.replace(/^↗\s*/, ''));
      else button.removeAttribute('aria-label');
      button.onclick = data.open ? () => runWithPreflight(button, openLabel, data.open) : null;

      if (data.badge) {
        badgeEl.textContent = data.badge;
        badgeEl.className = 'document-term-badge' + (data.badgeVariant ? ` is-${data.badgeVariant}` : '');
        badgeEl.hidden = false;
      } else {
        badgeEl.textContent = '';
        badgeEl.className = 'document-term-badge';
        badgeEl.hidden = true;
      }

      revealBtn.hidden = !data.reveal;
      revealBtn.disabled = false;
      revealBtn.textContent = '在文件浏览器中显示';
      revealBtn.onclick = data.reveal ? () => runWithPreflight(revealBtn, '在文件浏览器中显示', data.reveal) : null;

      let followUpBtn = /** @type {HTMLButtonElement | null} */ (card.querySelector('.document-term-followup'));
      if (typeof data.followUp === 'function' && !followUpBtn) {
        followUpBtn = document.createElement('button');
        followUpBtn.type = 'button';
        followUpBtn.className = 'document-term-open document-term-secondary document-term-followup';
        card.append(followUpBtn);
      }
      if (followUpBtn) {
        followUpBtn.textContent = data.followUpLabel || '追问';
        followUpBtn.hidden = typeof data.followUp !== 'function';
        followUpBtn.onclick = typeof data.followUp === 'function'
          ? () => { const fn = data.followUp; closeCard(false); fn(); }
          : null;
      }

      let retry = /** @type {HTMLButtonElement | null} */ (card.querySelector('.document-term-retry'));
      if (data.retry && !retry) {
        retry = document.createElement('button');
        retry.type = 'button'; retry.className = 'document-term-open document-term-secondary document-term-retry';
        retry.textContent = t('termPreview.retry'); card.append(retry);
      }
      if (retry) {
        retry.textContent = t('termPreview.retry');
        retry.hidden = !data.retry;
        retry.onclick = data.retry || null;
      }
      positionCard(card, trigger);
    };
    update(term);
    return { update };
  }
  if (project) {
    card.setAttribute('aria-label', '项目简介');
    const name = typeof project.name === 'string' && project.name.trim() ? project.name.trim() : (title || '项目');
    const desc = typeof project.description === 'string' ? project.description.trim() : '';
    const workspace = typeof project.workspace === 'string' ? project.workspace.trim() : '';
    const device = resolveProjectDeviceLabel(project);
    const assignedBots = Array.isArray(project.bots) && project.bots.length
      ? project.bots.map((b) => ({ id: b && b.id ? String(b.id) : '', name: b && b.name ? String(b.name) : '' })).filter((b) => b.id || b.name)
      : (Array.isArray(project.botIds) && project.botIds.length
        ? project.botIds.map((id, idx) => ({ id: String(id || ''), name: Array.isArray(project.botNames) ? String(project.botNames[idx] || '') : '' }))
        : (Array.isArray(project.botNames)
          ? project.botNames.map((n) => ({ id: '', name: String(n || '').trim() })).filter((b) => b.name)
          : []));
    const statusText = project.unmountedAt ? '已卸载' : '已挂载';

    heading.textContent = name;
    if (desc) {
      summary.textContent = desc;
      summary.classList.remove('document-term-empty');
    } else {
      summary.textContent = '暂无项目描述';
      summary.classList.add('document-term-empty');
    }
    const metaBits = [...(device ? [`设备：${device}`] : []), `状态：${statusText}`];
    metadata.textContent = metaBits.join('　');
    if (assignedBots.length > 0) {
      const label = document.createElement('span');
      label.textContent = '　归属 Bot：';
      metadata.appendChild(label);
      for (let i = 0; i < assignedBots.length; i++) {
        if (i > 0) metadata.appendChild(document.createTextNode(' '));
        const b = assignedBots[i];
        metadata.appendChild(createBotIdentityPill({
          botId: b.id,
          fallbackName: b.name,
          size: 14,
          variant: 'inline',
        }));
      }
    }
    if (workspace) {
      pathEl.textContent = workspace;
      pathEl.hidden = false;
    } else {
      pathEl.hidden = true;
    }
    button.hidden = true;
    const r = trigger.getBoundingClientRect();
    card.style.left = `${Math.max(8, Math.min(r.left, window.innerWidth - card.offsetWidth - 8))}px`;
    card.style.top = `${r.bottom + 8 + card.offsetHeight <= window.innerHeight ? r.bottom + 8 : Math.max(8, r.top - card.offsetHeight - 8)}px`;
    return;
  }
  if (remote) { summary.textContent = '远端文档提要不可用'; return; }
  if (!path) return;
  try {
    // 唯一数据腿 = 文档元数据端点（canvas-popup-unify 批 ④，2026-11-22 作者令
    // 「现在产出的文档 点击还是没有说明……现在点击还是空的」）：
    //   GET /api/wiki/doc?path=<absolute|project/.stand/docs/rel>
    // 服务端只认注册目录 vault 一种落位形态，读序 = frontmatter `summary:` 优先
    // → 旧文档 `<!-- reader-summary -->` 完整段落 → 无（WikiIndex.readerSummary）。
    // 批前这里查的是词条库（/api/wiki/terms?doc=basename）：词条库只收**已登记
    // 词条**的文档提要，没有提要的产出文档根本不在库里 ⇒ 弹窗只剩「暂无提要」，
    // 正是作者看到的「空的」。
    const res = await fetch('/api/wiki/doc?path=' + encodeURIComponent(path), {
      headers: { ...authHeaders() }, cache: 'no-store',
    });
    if (!res.ok) throw new Error('doc meta unavailable');
    const meta = await res.json();
    if (current !== generation || !active || active.card !== card) return;
    if (meta.available === false) {
      // 文档读不到（远端离线 / 超限 / 已移走）：壳照常画，措辞指出缺的是哪一层。
      summary.textContent = '读不到这篇文档的正文（离线或已移走），元数据暂不可用。';
      summary.classList.add('document-term-empty');
      summary.dataset.cvHint = 'empty';
      metadata.textContent = `类型：—　状态：—　更新：${meta.updated || '—'}`;
      return;
    }
    resolvedPath = meta.path || path;
    heading.textContent = meta.title || heading.textContent;
    // 提要顺序的服务端读序已经在 payload 里落定（summarySource 显式回报来源）；
    // 没有提要 = 可读空态 + 具名缺哪个字段，绝不画纯空白。
    if (meta.summary) {
      summary.textContent = meta.summary;
      summary.dataset.summarySource = meta.summarySource || 'frontmatter';
      summary.title = meta.summary;
    } else {
      summary.textContent = '此文档暂无提要：frontmatter 未写 summary:，正文也没有 <!-- reader-summary --> 标记。';
      summary.classList.add('document-term-empty');
      summary.dataset.cvHint = 'empty';
    }
    const metaBits = [`类型：${meta.type || '—'}`, `状态：${meta.status || '—'}`, `更新：${meta.updated || '—'}`];
    metadata.textContent = metaBits.join('　');
    if (Array.isArray(meta.tags) && meta.tags.length) {
      metadata.textContent += `　标签：${meta.tags.join(' · ')}`;
    }
  } catch {
    if (current === generation && active?.card === card) {
      summary.textContent = '文档元数据暂不可用（请求失败）。';
      summary.classList.add('document-term-empty');
    }
  }
}
