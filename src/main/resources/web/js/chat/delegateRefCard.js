// chat/delegateRefCard.js — delegate 引用卡（delegate-ref-card 批片 1，2026-12-05 作者令
// 「让我可以在消息里引用 delegate，这样我点击就可以查看那次 delegate 的任务具体内容是什么。
// 目前状态如何」）。
//
// 组成：
//   · chip 渲染  = utils.js renderMarkdownWithMath 单管线（与 msg 牌同一条提取/恢复腿；
//                  本模块只消费 chip 上的 data-delegate-ref / data-delegate-id，**不**自己
//                  扫文本、不另起渲染器）
//   · 点击委托   = 文档级单点安装（innerHTML 重建不掉 listener——流式/历史/重放全渲染腿同活）
//   · 卡片面板   = 玻璃小窗（.msg-token-pop 同族壳 + .delegate-ref-pop；🔴 无 overlay 遮罩，
//                  点外 pointerdown / Esc / resize 关闭——与 msg 牌窗同一交互纪律）
//   · 取数       = GET /api/delegates/<id>/card（record × 引擎任务行 × agentRegistry 活性判词，
//                  **状态判定在引擎单点**（DelegateCard.readingOf）；本模块只做文案映射，
//                  绝不自己推状态——「状态不得撒谎」的实现边界就在这里）
//   · 失效       = 404（记录已清理）⇒ chip 与卡片都落显式「引用未能解析：<原文>」+ 原因，
//                  **绝不静默丢弃**
//
// 纪律边界：
//   · 牌面语法权威在引擎（DelegateRegistry.validId）与 utils.js 同一条正则；本模块零造牌。
//   · 渲染器永不抛：网络失败 / 非 JSON / 字段缺席都落「不可达」降级态（零崩溃面）。
//   · 前端不缓存状态：每次点开现读（状态是活的，快照会撒谎）。反映在 data-state 上。

import { t } from '../i18n.js';
import { authHeaders } from '../flowHelpers.js';
import { formatFooterTime } from '../timeFormat.js';

// ── 语法面 ──────────────────────────────────────────────────────────────────

/** 完整牌面读取器（与 utils.js RE_DELEGATE_REF_NAMED/BARE、引擎 validId 同一条规则）。 */
const RE_REF_PARSE = /^\{\{delegate:([a-zA-Z0-9._-]{1,128})(?:\|([^{}\n|]{1,40}))?\}\}$/;

/** 状态值域 → i18n 键（引擎 wire 值；未知值也必须出文案，不许留空）。 */
const STATUS_KEYS = {
  running: 'chat.delegateRefStatusRunning',
  interrupted: 'chat.delegateRefStatusInterrupted',
  restarting: 'chat.delegateRefStatusRestarting',
  completed: 'chat.delegateRefStatusCompleted',
  failed: 'chat.delegateRefStatusFailed',
  cancelled: 'chat.delegateRefStatusCancelled',
  'ready-to-merge': 'chat.delegateRefStatusReadyMerge',
  standby: 'chat.delegateRefStatusStandby',
  blocked: 'chat.delegateRefStatusBlocked',
  unknown: 'chat.delegateRefStatusUnknown',
};

/** 状态的本地化文案（纯函数；未知 wire 值回落「状态未知」而不是空白）。 */
export function statusLabel(status) {
  const key = STATUS_KEYS[String(status || '')] || STATUS_KEYS.unknown;
  return t(key);
}

/** 牌面 → {id, name}；畸形 = null（调用方据此字面透传/不弹窗）。 */
export function parseDelegateRef(raw) {
  const m = RE_REF_PARSE.exec(String(raw || '').trim());
  if (!m) return null;
  const id = m[1];
  const name = (m[2] || (id.length <= 20 ? id : id.slice(0, 20) + '…')).trim();
  return { id, name };
}

// ── 取数（每次点开现读；页内缓存只在同一次会话里复用「已读到的记录」以外一律不缓存）──

/** 清缓存（spec 探针专用；生产零调用）。 */
export function resetDelegateRefCacheForTest() {
  // 状态不缓存策略下这里没有状态表可清——保留该导出只为 spec 与 msg 牌腿同形。
}

/**
 * 卡片数据取数腿：GET /api/delegates/<id>/card。
 * 200 ⇒ {status:'ok', data}；404 ⇒ {status:'miss', reason}（记录已清理）；
 * 其它/网络失败 ⇒ {status:'error'}（不可达降级，**不**谎称已清理）。
 * @returns {Promise<{status:'ok',data:any}|{status:'miss',reason:string}|{status:'error'}>}
 */
export async function fetchDelegateCard(id) {
  try {
    const r = await fetch('/api/delegates/' + encodeURIComponent(id) + '/card', { headers: authHeaders() });
    if (r.status === 404) {
      let reason = '';
      try {
        const j = await r.json();
        reason = String((j && j.reason) || '');
      } catch {
        reason = '';
      }
      return { status: 'miss', reason };
    }
    if (!r.ok) return { status: 'error' };
    const j = await r.json();
    if (!j || j.found !== true) return { status: 'error' };
    return { status: 'ok', data: j };
  } catch {
    return { status: 'error' };
  }
}

/**
 * 卡片说明取数腿（片 2）：GET /api/delegates/<id>/card/digest。
 * 应答 state ∈ ready|cached|failed|disabled|none（引擎侧单一实现：small-llm 生成 +
 * (id,briefHash) 缓存 + 失败必降级）。任何异常都按 failed 处理——前端**不编内容**。
 * @returns {Promise<{state:string,title:string,summary:string,source:string}>}
 */
export async function fetchDelegateDigest(id) {
  const fallback = { state: 'failed', title: '', summary: '', source: 'fallback' };
  try {
    const r = await fetch('/api/delegates/' + encodeURIComponent(id) + '/card/digest', { headers: authHeaders() });
    if (!r.ok) return fallback;
    const j = await r.json();
    if (!j) return fallback;
    return {
      state: String(j.state || 'failed'),
      title: String(j.title || ''),
      summary: String(j.summary || ''),
      source: String(j.source || ''),
    };
  } catch {
    return fallback;
  }
}

// ── 小窗（玻璃；无 overlay 遮罩——点外 pointerdown 判定）──────────────────────
let popEl = null;
let popCurrentChip = null;
let popFullBrief = '';
let popOutsideHandler = null;
let popKeyHandler = null;
let popResizeHandler = null;

/** brief 夹取（前 12 行 / 400 字 + **显式省略号**）：不做 CSS 裁切——静默裁切是
 *  noclip 铁律禁止的形态；展开只换文本长度，全文恒可从展开腿读到。 */
export function clampBriefText(text) {
  const raw = String(text || '');
  const lines = raw.split('\n');
  if (lines.length > 12) return lines.slice(0, 12).join('\n') + '\n…';
  if (raw.length > 400) return raw.slice(0, 400) + '…';
  return raw;
}

/** 关闭当前小窗（幂等；拆卸全部文档级监听）。 */
export function closeDelegateRefCard() {
  if (popOutsideHandler) {
    document.removeEventListener('pointerdown', popOutsideHandler, true);
    popOutsideHandler = null;
  }
  if (popKeyHandler) {
    document.removeEventListener('keydown', popKeyHandler, true);
    popKeyHandler = null;
  }
  if (popResizeHandler) {
    window.removeEventListener('resize', popResizeHandler);
    popResizeHandler = null;
  }
  if (popEl && popEl.isConnected) popEl.remove();
  popEl = null;
  popCurrentChip = null;
  popFullBrief = '';
}

/** 挂点定位：chip 正下方优先；下放不下翻上方；双向夹取进视口（手机档自适应）。 */
function positionCard(chip) {
  if (!popEl) return;
  const cr = chip.getBoundingClientRect();
  const vw = window.innerWidth;
  const vh = window.innerHeight;
  const width = Math.min(380, vw - 24);
  popEl.style.width = width + 'px';
  popEl.style.visibility = 'hidden';
  popEl.style.left = '0px';
  popEl.style.top = '0px';
  const ph = popEl.offsetHeight;
  const gap = 8;
  let top = cr.bottom + gap;
  if (top + ph > vh - 8) {
    top = cr.top - ph - gap;
    if (top < 8) top = Math.max(8, Math.min(cr.bottom + gap, vh - ph - 8));
  }
  let left = cr.left;
  if (left + width > vw - 8) left = vw - width - 8;
  if (left < 8) left = 8;
  popEl.style.left = Math.round(left) + 'px';
  popEl.style.top = Math.round(Math.max(8, top)) + 'px';
  popEl.style.visibility = '';
}

/** 一行「标签 → 值」（值缺席 = 整行不出，零空壳行）。 */
function row(labelKey, value) {
  const v = String(value == null ? '' : value).trim();
  if (!v) return null;
  const box = document.createElement('div');
  box.className = 'delegate-ref-row';
  const dt = document.createElement('span');
  dt.className = 'delegate-ref-row-k';
  dt.textContent = t(labelKey);
  const dd = document.createElement('span');
  dd.className = 'delegate-ref-row-v';
  dd.textContent = v;
  box.append(dt, dd);
  return box;
}

/** 头部：短名 + 状态徽标 + 时间（状态只读引擎给的 status 字段）。 */
function renderHead(data, name) {
  const head = popEl.querySelector('.delegate-ref-pop-head');
  const nameEl = popEl.querySelector('.delegate-ref-pop-name');
  const statusEl = popEl.querySelector('.delegate-ref-pop-status');
  const timeEl = popEl.querySelector('.delegate-ref-pop-time');
  if (nameEl) nameEl.textContent = name || data.name || data.id || '';
  if (statusEl) {
    const status = String(data.status || 'unknown');
    statusEl.dataset.status = status;
    statusEl.textContent = statusLabel(status);
  }
  if (timeEl) {
    const ts = Number(data.status === 'completed' || data.status === 'failed' || data.status === 'cancelled'
      ? Number(data.completedAt) || Number(data.createdAt) || 0
      : Number(data.createdAt) || 0);
    timeEl.textContent = ts ? formatFooterTime(ts) : '';
  }
  if (head) head.hidden = false;
}

/** 主体：详情行 + brief 原文 + 失败原因 + 最近结果 + 续做地址。 */
function renderBody(data, name) {
  const body = popEl.querySelector('.delegate-ref-pop-body');
  if (!body) return;
  body.textContent = '';
  body.classList.remove('delegate-ref-pop-clamped');
  // 任务摘要（record.title = 派发时的任务摘要；逐字取源，不加工）。
  const titleEl = popEl.querySelector('.delegate-ref-pop-title');
  if (titleEl) {
    titleEl.textContent = String(data.title || '');
    titleEl.hidden = !data.title;
  }
  const rows = popEl.querySelector('.delegate-ref-pop-rows');
  if (rows) {
    rows.textContent = '';
    const items = [
      row('chat.delegateRefExecutor', data.executor),
      row('chat.delegateRefProject', data.project),
      row('chat.delegateRefTaskNo', data.taskNo ? '#' + data.taskNo : ''),
      row('chat.delegateRefStarted', data.createdAt ? formatFooterTime(Number(data.createdAt)) : ''),
      row('chat.delegateRefFinished', data.completedAt ? formatFooterTime(Number(data.completedAt)) : ''),
      row('chat.delegateRefContinuation', data.continuation),
    ].filter(Boolean);
    items.forEach((el) => rows.appendChild(el));
  }
  // 失败/阻塞原因首行（引擎现读；只在真有原因时出现——不写「无」占位）。
  const errEl = popEl.querySelector('.delegate-ref-pop-error');
  if (errEl) {
    const reason = String(data.errorFirstLine || '').trim();
    errEl.hidden = !reason;
    errEl.textContent = reason ? t('chat.delegateRefFailReason') + '：' + reason : '';
  }
  // brief 原文（**任务具体内容**；默认按 12 行/400 字夹取并带显式 …，按钮展开全文——
  // 不做 CSS 裁切，也不许静默截断）。
  const brief = String(data.brief || '');
  popFullBrief = brief;
  const briefLabel = popEl.querySelector('.delegate-ref-brief-label');
  const briefBody = popEl.querySelector('.delegate-ref-pop-brief');
  const toggle = popEl.querySelector('.delegate-ref-pop-toggle');
  if (briefLabel) briefLabel.hidden = !brief;
  const clampedText = clampBriefText(brief);
  const long = clampedText !== brief;
  if (briefBody) {
    if (!brief) {
      briefBody.hidden = true;
      briefBody.textContent = '';
    } else {
      briefBody.hidden = false;
      briefBody.textContent = clampedText;
      briefBody.classList.toggle('clamped', long);
    }
  }
  if (toggle) {
    toggle.hidden = !long;
    toggle.textContent = t('chat.delegateRefExpand');
    toggle.setAttribute('aria-expanded', 'false');
  }
  // 最近结果摘要（任务行 diagnostic → 记录 workReport → 判词 reason；逐字取源）。
  const resultEl = popEl.querySelector('.delegate-ref-pop-result');
  if (resultEl) {
    const summary = String(data.resultSummary || '').trim();
    resultEl.hidden = !summary;
    if (summary) {
      const label = document.createElement('div');
      label.className = 'delegate-ref-result-label';
      label.textContent = t('chat.delegateRefLastResult');
      const val = document.createElement('div');
      val.className = 'delegate-ref-result-text';
      val.textContent = summary;
      resultEl.textContent = '';
      resultEl.append(label, val);
    }
  }
  // 任务行被清理（brief 不可达）——显式注记，不假装有内容。
  const noteEl = popEl.querySelector('.delegate-ref-pop-note');
  if (noteEl) {
    const archived = !!data.archived;
    const noRow = data.taskRowPresent === false;
    const text = noRow ? t('chat.delegateRefBriefCleared') : archived ? t('chat.delegateRefArchived') : '';
    noteEl.hidden = !text;
    noteEl.textContent = text;
  }
  const foot = popEl.querySelector('.msg-token-pop-foot');
  if (foot) {
    foot.textContent = popEl.dataset.token || '';
    foot.hidden = false;
  }
  body.hidden = false;
  positionCard(popCurrentChip);
}

/** 说明块渲染（片 2）：state 决定文案与显式注记——生成中 / 失败降级 / 关闭 三种态都
 *  必须一眼可辨（作者硬要求「生成中/失败两种状态显示清楚」）。标题/说明缺省时保留引擎
 *  给的降级文案（brief 首行 + 执行器），前端不补编。 */
export function renderDigest(digest) {
  if (!popEl || !popEl.isConnected) return;
  const el = popEl.querySelector('.delegate-ref-pop-digest');
  if (!el) return;
  const title = popEl.querySelector('.delegate-ref-pop-digest-title');
  const summary = popEl.querySelector('.delegate-ref-pop-digest-summary');
  const note = popEl.querySelector('.delegate-ref-pop-digest-note');
  const state = String((digest && digest.state) || 'failed');
  el.hidden = false;
  el.dataset.state = state;
  if (state === 'pending') {
    if (title) title.textContent = t('chat.delegateRefDigestPending');
    if (summary) summary.textContent = '';
    if (note) {
      note.textContent = '';
      note.hidden = true;
    }
    return;
  }
  if (title) title.textContent = String((digest && digest.title) || '');
  if (summary) summary.textContent = String((digest && digest.summary) || '');
  if (note) {
    const msg = state === 'failed'
      ? t('chat.delegateRefDigestFailed')
      : state === 'disabled'
        ? t('chat.delegateRefDigestOff')
        : '';
    note.textContent = msg;
    note.hidden = !msg;
  }
  if (popCurrentChip) positionCard(popCurrentChip);
}

/** 显式「引用未能解析」态（记录已清理 / 不可达——两种原因分文案，绝不假装成空白卡）。 */
function renderMiss(kind, rawToken, reason) {
  if (!popEl || !popEl.isConnected) return;
  popEl.dataset.state = kind === 'miss' ? 'miss' : 'error';
  const head = popEl.querySelector('.delegate-ref-pop-head');
  if (head) head.hidden = true;
  const rows = popEl.querySelector('.delegate-ref-pop-rows');
  if (rows) rows.hidden = true;
  const titleEl = popEl.querySelector('.delegate-ref-pop-title');
  if (titleEl) titleEl.hidden = true;
  const body = popEl.querySelector('.delegate-ref-pop-body');
  const foot = popEl.querySelector('.msg-token-pop-foot');
  const miss = popEl.querySelector('.delegate-ref-pop-miss');
  if (miss) {
    miss.hidden = false;
    const lead = document.createElement('div');
    lead.className = 'delegate-ref-miss-lead';
    lead.textContent = t('chat.delegateRefUnresolved') + '：' + rawToken;
    const why = document.createElement('div');
    why.className = 'delegate-ref-miss-why';
    why.textContent = (kind === 'miss' ? t('chat.delegateRefMissRecordGone') : t('chat.delegateRefMissUnreachable'))
      + (reason ? '（' + reason + '）' : '');
    miss.textContent = '';
    miss.append(lead, why);
  }
  if (body) body.hidden = true;
  const toggle = popEl.querySelector('.delegate-ref-pop-toggle');
  if (toggle) toggle.hidden = true;
  const errEl = popEl.querySelector('.delegate-ref-pop-error');
  if (errEl) errEl.hidden = true;
  const resultEl = popEl.querySelector('.delegate-ref-pop-result');
  if (resultEl) resultEl.hidden = true;
  const noteEl = popEl.querySelector('.delegate-ref-pop-note');
  if (noteEl) noteEl.hidden = true;
  const digestEl = popEl.querySelector('.delegate-ref-pop-digest');
  if (digestEl) digestEl.hidden = true;
  const briefLabel = popEl.querySelector('.delegate-ref-brief-label');
  if (briefLabel) briefLabel.hidden = true;
  const briefBody = popEl.querySelector('.delegate-ref-pop-brief');
  if (briefBody) briefBody.hidden = true;
  if (foot) {
    foot.textContent = rawToken;
    foot.hidden = false;
  }
  if (popCurrentChip) positionCard(popCurrentChip);
}

/** chip 落「未解析」形态（要求：显式标记，不是静默丢弃；原文保留在 title/data 上）。 */
function markChipUnresolved(chip, rawToken) {
  if (!chip || !chip.isConnected) return;
  chip.dataset.unresolved = '1';
  chip.classList.add('is-unresolved');
  const inner = chip.querySelector('.delegate-ref-chip-text');
  if (inner) inner.textContent = t('chat.delegateRefUnresolved') + '：' + rawToken;
  chip.setAttribute('title', t('chat.delegateRefUnresolved'));
}

/** 打开卡片（同一 chip 再点 = 关闭；换 chip = 换内容重开）。 */
export function openDelegateRefCard(chip, rawToken) {
  if (popEl && popEl.isConnected && popCurrentChip === chip) {
    closeDelegateRefCard();
    return;
  }
  closeDelegateRefCard();
  const raw = String(rawToken || '').trim();
  const parsed = parseDelegateRef(raw);
  if (!parsed) return; // 畸形牌面不弹窗（零崩溃面）
  popEl = document.createElement('div');
  popEl.className = 'msg-token-pop delegate-ref-pop glass';
  popEl.setAttribute('role', 'dialog');
  popEl.setAttribute('aria-label', t('chat.delegateRefCardTitle'));
  popEl.dataset.token = raw;
  popEl.dataset.delegateId = parsed.id;
  popEl.dataset.state = 'loading';

  const head = document.createElement('div');
  head.className = 'delegate-ref-pop-head';
  head.hidden = true;
  const nameEl = document.createElement('span');
  nameEl.className = 'delegate-ref-pop-name';
  nameEl.textContent = parsed.name;
  const statusEl = document.createElement('span');
  statusEl.className = 'delegate-ref-pop-status';
  statusEl.dataset.status = 'loading';
  statusEl.textContent = t('chat.delegateRefLoading');
  const timeEl = document.createElement('span');
  timeEl.className = 'delegate-ref-pop-time';
  head.append(nameEl, statusEl, timeEl);

  const titleEl = document.createElement('div');
  titleEl.className = 'delegate-ref-pop-title';
  titleEl.hidden = true;

  const rowsEl = document.createElement('div');
  rowsEl.className = 'delegate-ref-pop-rows';

  const errEl = document.createElement('div');
  errEl.className = 'delegate-ref-pop-error';
  errEl.hidden = true;

  const briefLabel = document.createElement('div');
  briefLabel.className = 'delegate-ref-brief-label';
  briefLabel.hidden = true;
  briefLabel.textContent = t('chat.delegateRefBrief');

  const briefBody = document.createElement('div');
  briefBody.className = 'delegate-ref-pop-brief';
  briefBody.hidden = true;

  const toggle = document.createElement('button');
  toggle.type = 'button';
  toggle.className = 'delegate-ref-pop-toggle';
  toggle.hidden = true;
  toggle.addEventListener('click', (e) => {
    e.stopPropagation();
    const b = popEl && popEl.querySelector('.delegate-ref-pop-brief');
    if (!b) return;
    const expand = b.classList.contains('clamped');
    b.textContent = expand ? popFullBrief : clampBriefText(popFullBrief);
    b.classList.toggle('clamped', !expand);
    toggle.textContent = expand ? t('chat.delegateRefCollapse') : t('chat.delegateRefExpand');
    toggle.setAttribute('aria-expanded', expand ? 'true' : 'false');
    if (popCurrentChip) positionCard(popCurrentChip);
  });

  const resultEl = document.createElement('div');
  resultEl.className = 'delegate-ref-pop-result';
  resultEl.hidden = true;

  const noteEl = document.createElement('div');
  noteEl.className = 'delegate-ref-pop-note';
  noteEl.hidden = true;

  const missEl = document.createElement('div');
  missEl.className = 'delegate-ref-pop-miss';
  missEl.hidden = true;

  const body = document.createElement('div');
  body.className = 'delegate-ref-pop-body';
  body.hidden = true;
  body.textContent = t('chat.delegateRefLoading');

  const foot = document.createElement('div');
  foot.className = 'msg-token-pop-foot';
  foot.hidden = true;

  // 卡片说明块（片 2：小模型标题/一句话说明；生成中 → ready / failed 降级 / disabled）
  const digestEl = document.createElement('div');
  digestEl.className = 'delegate-ref-pop-digest';
  digestEl.hidden = true;
  digestEl.dataset.state = 'pending';
  const digestLabel = document.createElement('div');
  digestLabel.className = 'delegate-ref-pop-digest-label';
  digestLabel.textContent = t('chat.delegateRefDigestLabel');
  const digestTitle = document.createElement('div');
  digestTitle.className = 'delegate-ref-pop-digest-title';
  const digestSummary = document.createElement('div');
  digestSummary.className = 'delegate-ref-pop-digest-summary';
  const digestNote = document.createElement('div');
  digestNote.className = 'delegate-ref-pop-digest-note';
  digestEl.append(digestLabel, digestTitle, digestSummary, digestNote);

  popEl.append(head, titleEl, digestEl, rowsEl, missEl, noteEl, errEl, briefLabel, briefBody, toggle, resultEl, body, foot);
  document.body.appendChild(popEl);
  popCurrentChip = chip;
  positionCard(chip);

  popOutsideHandler = (e) => {
    if (!popEl) return;
    const target = e.target instanceof Element ? e.target : null;
    if (target && (popEl.contains(target) || (popCurrentChip && popCurrentChip.contains(target)))) return;
    closeDelegateRefCard();
  };
  document.addEventListener('pointerdown', popOutsideHandler, true);
  popKeyHandler = (e) => {
    if (e.key !== 'Escape') return;
    if (!popEl) return;
    e.stopPropagation();
    closeDelegateRefCard();
  };
  document.addEventListener('keydown', popKeyHandler, true);
  popResizeHandler = () => closeDelegateRefCard();
  window.addEventListener('resize', popResizeHandler);

  fetchDelegateCard(parsed.id).then((res) => {
    if (!popEl || popEl.dataset.token !== raw) return;
    if (res.status === 'ok') {
      renderHead(res.data, parsed.name);
      renderBody(res.data, parsed.name);
      popEl.dataset.state = 'ok';
      // 片 2：说明块只在有 brief 时才有意义（任务行已清理 = 无可摘内容，不调模型）。
      if (res.data.briefPresent === false) {
        const el = popEl.querySelector('.delegate-ref-pop-digest');
        if (el) el.hidden = true;
        return;
      }
      renderDigest({ state: 'pending', title: '', summary: '' });
      fetchDelegateDigest(parsed.id).then((d) => {
        if (!popEl || popEl.dataset.token !== raw) return;
        renderDigest(d);
      });
      return;
    }
    if (res.status === 'miss') {
      markChipUnresolved(chip, raw);
      renderMiss('miss', raw, '');
      return;
    }
    renderMiss('error', raw, '');
  });
}

// ── 文档级委托（单点安装；innerHTML 重建不掉 listener）──────────────────────

let installed = false;

/** 安装 chip 点击委托（main.js 组合根调用一次；幂等）。 */
export function installDelegateRefCard() {
  if (installed) return;
  installed = true;
  document.addEventListener('click', (e) => {
    if (!(e.target instanceof Element)) return;
    const chip = /** @type {HTMLElement|null} */ (e.target.closest('.delegate-ref-chip'));
    if (!chip) return;
    e.preventDefault();
    e.stopPropagation();
    openDelegateRefCard(chip, chip.dataset.delegateRef || '');
  });
  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' && e.key !== ' ' && e.key !== 'Spacebar') return;
    if (!(e.target instanceof Element)) return;
    const chip = /** @type {HTMLElement|null} */ (e.target.closest('.delegate-ref-chip'));
    if (!chip) return;
    e.preventDefault();
    e.stopPropagation();
    openDelegateRefCard(chip, chip.dataset.delegateRef || '');
  });
}
