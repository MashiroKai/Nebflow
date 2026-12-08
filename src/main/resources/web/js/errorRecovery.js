// errorRecovery.js — Error-recovery "error family" UI (frozen-error-recovery
// plan §4/§5).
//
// The freeze mechanism is reused for error recovery: a transient LLM/network/
// provider failure parks the agent at a dispatch boundary (a "frozen" state)
// and auto-resumes when the condition clears. The UI must be DISTINCT from the
// time-table schedule freeze (sapphire, quiet wait) — this module renders the
// amber "error family": input-bar tint + reason strip + retry/abandon buttons +
// the escalation decision card (§5.3.2), plus the reason pass-through used by
// sub-agent tiles (UI-7).
//
// Schedule freeze (sapphire) stays in main.js. This module only handles the
// error-family distinction: reason ∈ {llm-transient, network, provider-down,
// restart-recovery}. reason==='schedule' (or absent → old backend default) is
// NOT ours.
//
// Consumed frames (the backend ⑪B lands these; we test with mock frames):
//   frozen        { sessionId, resumeAt, reason, detail?, retryCount?, escalation? }
//   agentFrozen   { sessionId, agentId, resumeAt, reason, ... }
//   errorEscalated{ sessionId, agentId?, reason, retryCount, level, escalateAt }
//   resumed       { sessionId }  (shared with schedule — main.js owns it)

import state, { getLsSessionsKey } from './state.js';
import { t } from './i18n.js';
import { sendWs } from './ws.js';
import { escapeHtml } from './utils.js';
import { findViewBySessionId } from './chatView.js';
// 人工取消确认批（作者令 2026-11-28）：「取消任务」是**人**取消后台智能体的一条入口，
// 与弹窗停止钮 / 手机终止钮 / 面板行删除共用同一确认闸（managePanel 单点），
// 本文件不再直发 cancelAgent。managePanel 只依赖 ws/i18n/modal/utils/freezeState，
// 不反向依赖本文件 ⇒ 无环。
import { confirmStopSession } from './managePanel.js';
// device-provenance 批（2026-10-23）：重发腿同为真人消息帧，随帧声明来源设备
// （叶子模块，静态 import 无环）。
import { deviceStamp } from './deviceIdentity.js';
import { skipCurrentFreeze } from './main/freeze.js';

// ── Reason metadata ──────────────────────────────────────────────────────
// wire names are the FreezeReason enum cases (kebab) emitted by protocol.scala.
// 'loop' (R3, 2026-09-10): LoopGuard L2 park. The backend enters it through the
// SAME error-family entry point (AgentActor enterErrorFrozen(..., FreezeReason
// .Loop, LoopFreezeResumeMs=365d)), so it belongs to this family. It used to be
// absent here ⇒ normalizeReason() folded it into 'schedule' ⇒ the loop freeze
// rendered as the sapphire TIME-TABLE freeze ("已冻结 · <+1y clock>", disabled
// composer, "跳过本次" button — itself a backend no-op for loop) and never got
// the retry/abandon affordances, i.e. the "why did it stop" was unanswerable
// and the family's only exits were invisible.
// 'waiting-network' (#692 修批 2026-10-21): 网络不可达退避等待 —— 后端对网络级
// LLM 失败不再终态判死，进入 5s→15s→45s→…封顶 5min 的指数退避等待（ErrorFrozen
// 机制），reason=waiting-network，直到网络恢复或作者取消。同一错误族 UI（amber），
// 专属文案「等待网络/供应商恢复」——等待是显式状态，不是静默卡死（监测面表达）。
const ERROR_REASONS = ['llm-transient', 'network', 'provider-down', 'restart-recovery', 'loop', 'waiting-network'];

/** True when the frozen reason is an error-family reason (not 'schedule'). */
export function isErrorReason(reason) {
  return ERROR_REASONS.includes(reason);
}

/** Normalize an incoming reason: absent/unknown → 'schedule' (old-backend
 *  safe default), so non-error reasons never take the amber path. */
export function normalizeReason(reason) {
  return isErrorReason(reason) ? reason : 'schedule';
}

/** i18n key for the reason phrase (no prefix — caller prefixes "错误恢复中"). */
const REASON_KEYS = {
  'llm-transient': 'chat.errorRecovering.llmTransient',
  'network': 'chat.errorRecovering.network',
  'provider-down': 'chat.errorRecovering.providerDown',
  'restart-recovery': 'chat.errorRecovering.restartRecovery',
  'loop': 'chat.errorRecovering.loop',
  'waiting-network': 'chat.errorRecovering.waitingNetwork',
};

/** Human label for a reason (already translated, via t()). */
export function reasonText(reason) {
  const key = REASON_KEYS[normalizeReason(reason)];
  return key ? t(key) : '';
}

// ── Icon (dim 2: static warning glyph, no spinning ring) ─────────────────
const ICON_SHAPES = {
  // cloud + exclamation — "LLM service unavailable"
  'llm-transient':
    '<path d="M17.5 19H9a7 7 0 1 1 6.71-9h1.79a4.5 4.5 0 1 1 0 9Z"/>' +
    '<line x1="12" y1="10" x2="12" y2="14"/>' +
    '<line x1="12" y1="16.5" x2="12.01" y2="16.5"/>',
  // circled slash — "network down"
  'network':
    '<circle cx="12" cy="12" r="10"/><path d="m4.9 4.9 14.2 14.2"/>',
  // server rack — "all providers down"
  'provider-down':
    '<rect x="2" y="2" width="20" height="8" rx="2"/><rect x="2" y="14" width="20" height="8" rx="2"/>' +
    '<line x1="6" y1="6" x2="6.01" y2="6"/><line x1="6" y1="18" x2="6.01" y2="18"/>',
  // rotate-cw resume arrow — "restart recovery"
  'restart-recovery':
    '<polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/>',
  // rotate-ccw repeat cycle — "the same action keeps repeating"
  'loop':
    '<path d="m17 2 4 4-4 4"/><path d="M3 11v-1a4 4 0 0 1 4-4h14"/>' +
    '<path d="m7 22-4-4 4-4"/><path d="M21 13v1a4 4 0 0 1-4 4H3"/>',
  // circled slash (same as 'network') — "waiting for network/provider recovery"
  'waiting-network':
    '<circle cx="12" cy="12" r="10"/><path d="m4.9 4.9 14.2 14.2"/>',
};

/** 18px warning SVG for a reason. Static shape (pulse via CSS, not rotation). */
export function errorIcon(reason, cls) {
  const key = isErrorReason(reason) ? reason : 'llm-transient';
  const shape = ICON_SHAPES[key] || ICON_SHAPES['llm-transient'];
  return `<svg class="${cls || 'error-icon'}" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${shape}</svg>`;
}

/** Build the strip text: "错误恢复中 · {reason} · 第 n 次重试" (or the no-retry
 *  form when retryCount is absent). Appends " · 等待上级决策" when escalated.
 *  Never contains "已冻结". */
export function buildStripText(info) {
  const reason = reasonText(info.reason);
  const n = Number(info.retryCount);
  const hasRetry = Number.isFinite(n) && n >= 1;
  let base;
  if (normalizeReason(info.reason) === 'loop') {
    // R3: the loop park never auto-recovers (resumeAt = +365d) — the generic
    // "错误恢复中" prefix would be a lie. Dedicated line: what happened + the
    // two real exits (the buttons sit right next to it).
    base = t('chat.loopFrozenStrip');
  } else if (hasRetry) {
    const retry = t('chat.errorRecoveringRetryCount', { n });
    base = t('chat.errorRecoveringStrip', { reason, retry });
  } else {
    base = t('chat.errorRecoveringStripNoRetry', { reason });
  }
  if (info.escalation && info.escalation.level) {
    base += ` · ${t('chat.errorEscalatedEscalation')}`;
  }
  return base;
}

// ── Actions (dim 5: retry / abandon buttons) ─────────────────────────────
/** Fresh clientMessageId — byte-identical in shape to the input.js send paths.
 *  A NEW id per click is mandatory, not cosmetic: the frozen agent's wake
 *  branch dedups on it (AgentActor.checkDuplicate) and a repeated id is
 *  silently dropped — the 2nd click of a reused id would be a no-op. */
function newClientMessageId() {
  return Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
}

/** Last user-authored message text of a session — the payload the retry
 *  re-sends. DOM first (it renders the live conversation AND the backend
 *  history restore), then the per-session localStorage cache written by
 *  persistence.saveMsg (covers sessions whose view is not mounted).
 *  Injected (blue) bubbles are `row user` + `bubble injected`, so the
 *  `.bubble.user` selector skips them by construction; attachment-only rows
 *  carry `att-bubble` and are skipped too (their text is a `[file: …]` tag).
 *  Within a bubble the payload is the LAST child (plain sends = the text div;
 *  /ask + skill bubbles = a label div followed by the question/argument div) —
 *  reading the bubble itself would prepend the label. */
function lastUserMessageText(sid) {
  const v = findViewBySessionIdSafe(sid);
  const chat = v && v.dom && v.dom.chat;
  if (chat) {
    const bubbles = chat.querySelectorAll('.row.user .bubble.user:not(.att-bubble)');
    for (let i = bubbles.length - 1; i >= 0; i--) {
      const txt = ((bubbles[i].lastElementChild || bubbles[i]).textContent || '').trim();
      if (txt) return txt;
    }
  }
  try {
    const all = JSON.parse(localStorage.getItem(getLsSessionsKey()) || '{}');
    const arr = all[sid] || [];
    for (let i = arr.length - 1; i >= 0; i--) {
      const m = arr[i];
      if (m && m.type === 'user' && !m.injected && typeof m.text === 'string' && m.text.trim()) {
        return m.text.trim();
      }
    }
  } catch (e) { /* cache unreadable — fall through to the empty return */ }
  return '';
}

/** "立即重试" — user wake: re-send the last user message as a normal browser
 *  send frame (typeless), which is what actually resumes the frozen agent.
 *
 *  R2 (2026-09-10). The previous form
 *      sendWs({ type: 'immediateInput', sessionId: sid, content: '' })
 *  was a structural no-op, twice over:
 *   (a) empty content — the immediateInput route funnels into handleUserText,
 *       whose `if sessionId.nonEmpty && content.nonEmpty` guard drops it with
 *       a "dropped EMPTY content" warn and dispatches nothing;
 *   (b) even with text it could never WAKE a frozen agent: the immediateInput
 *       route reads only sessionId + content and never forwards
 *       clientMessageId, and the frozen agent's only text exit is
 *       `case UserInput(...) if clientMessageId.isDefined` ⇒ wake; without an
 *       id the same message takes the queue-without-waking branch and the
 *       freeze is untouched.
 *  AgentCommand.Retry is not an alternative either: it has a handler
 *  (AgentActor ~:3788) but NO WS route, and it re-dispatches as Gated — a loop
 *  freeze would simply re-freeze. The typeless browser frame (content +
 *  clientMessageId + sessionId) is the only client shape that reaches
 *  AgentCommand.UserInput(content, None, clientMessageId, …) and thus the wake
 *  branch. Chat width rides along (as in input.js) so the resumed turn keeps
 *  the same wrap width.
 *
 *  Trade-off (inherent to re-sending): the agent's context gains a second copy
 *  of the last user message. That is the point — the wake re-states the user's
 *  request so the parked turn can be retried. */
export function sendRetry(sid) {
  if (!sid) return;
  const text = lastUserMessageText(sid);
  if (!text) {
    // No user text anywhere (no rendered row, no cache entry) — there is
    // nothing to re-send, and an empty frame is exactly the no-op being fixed.
    // Say so instead of failing silently.
    // N-1 (2026-09-10): this is now defense-in-depth only. ensureStrip probes
    // the same predicate at render time and renders the button `disabled` with
    // a visible reason, so the user-facing path never reaches this branch; it
    // survives for the strip-less callers (direct calls, a future entry point).
    console.warn('[errorRecovery] retry: no user message text available for session', sid);
    return;
  }
  const v = findViewBySessionIdSafe(sid);
  const chatWidth = (v && v.dom && v.dom.chat && v.dom.chat.clientWidth) || 0;
  sendWs({ content: text, device: deviceStamp(), clientMessageId: newClientMessageId(), sessionId: sid, chatWidth });
}

/** 会话显示名（确认弹窗的目标名读数；未知 ⇒ 空串，弹窗回落到会话 id）。 */
function abandonTargetName(sid) {
  const row = (state.sessions || []).find((s) => String(s && s.id) === String(sid));
  return (row && (row.name || row.agentName)) || '';
}

/** "取消任务" — abandon recovery → terminal settle (reuses cancelAgent).
 *  人工取消确认批（作者令 2026-11-28）：先过共用确认闸（明确目标名 + 后果）；
 *  Esc / 返回 / 关闭 = 恢复卡留着、零帧。收尾动作（关卡）只在**确认后**执行。
 *  @param {string} sid  @param {Function} [onConfirmed] 确认后才执行的收尾 */
export function sendAbandon(sid, onConfirmed) {
  if (!sid) return;
  confirmStopSession({
    sessionId: sid,
    name: abandonTargetName(sid),
    onConfirmed,
  });
}

/** "重启并续跑" — parent/user restarts a frozen child (parentRestart WS
 *  action; backend routes by kind §5.3.3). */
export function sendParentRestart(sid) {
  if (!sid) return;
  sendWs({ type: 'parentRestart', sessionId: sid });
}

// ── In-input-bar single recovery / unfreeze button (2026-12-08) ─────────────
const STRIP_CLASS = 'error-recovery-strip';
const SLOT_ID = 'input-recovery-slot';

const RETRY_ICON_SVG =
  '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
  '<polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/></svg>';

const UNFREEZE_ICON_SVG =
  '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
  '<rect x="3" y="11" width="18" height="11" rx="2" ry="2"/><path d="M7 11V7a5 5 0 0 1 9.9-1"/></svg>';

/** Resolve the input-wrap element inside a view's input bar (cleanup helper). */
function stripHost(view) {
  if (!view || !view.dom || !view.dom.inputBar) return null;
  const bar = view.dom.inputBar;
  return bar.querySelector('#input-wrap') || bar;
}

function syncRecoveryTypingState(wrap, slot) {
  if (!wrap || !slot) return;
  const input = wrap.querySelector('#input');
  const visible = !slot.hidden;
  const active = visible && !!input && !input.disabled && (input.value || '').length > 0;
  slot.classList.toggle('is-typing', active);
  wrap.classList.toggle('has-recovery-typing', active);
  wrap.classList.toggle('has-recovery-centered', visible && !active);
}

function bindRecoveryTypingListeners(wrap, slot) {
  const input = wrap && wrap.querySelector('#input');
  if (!input || input.dataset.recoveryTypingBound === '1') return;
  input.dataset.recoveryTypingBound = '1';
  const update = () => syncRecoveryTypingState(wrap, document.getElementById(SLOT_ID));
  input.addEventListener('focus', update);
  input.addEventListener('blur', update);
  input.addEventListener('input', update);
}

/** Sync the minimalist centered recovery/unfreeze button inside #input-bar for
 *  the currently active session. Strictly isolated per sessionId.
 *  - LLM error state: single "重试" button
 *  - Frozen state: single "解除" button */
export function syncCenterRecoveryOverlay() {
  const activeSid = state.activeSessionId || '';
  const bar = document.getElementById('input-bar');
  if (!bar) return;
  const wrap = bar.querySelector('#input-wrap') || bar;

  const legacyOverlay = document.getElementById('chat-recovery-overlay');
  if (legacyOverlay) legacyOverlay.remove();

  const errInfo = activeSid && state.errorRecovery ? state.errorRecovery[activeSid] : null;
  const isFrozen = !errInfo && !!activeSid && (
    (state.frozenSessions && state.frozenSessions.has(activeSid)) ||
    !!(bar.classList.contains('frozen') && !bar.classList.contains('frozen-error'))
  );

  let slot = document.getElementById(SLOT_ID);
  if (!errInfo && !isFrozen) {
    if (slot) {
      slot.hidden = true;
      slot.textContent = '';
      slot.classList.remove('is-typing');
      delete slot.dataset.sessionId;
      delete slot.dataset.mode;
    }
    wrap.classList.remove('has-recovery-typing', 'has-recovery-centered');
    return;
  }

  if (!slot) {
    slot = document.createElement('div');
    slot.id = SLOT_ID;
    slot.className = 'input-recovery-slot';
    slot.setAttribute('role', 'region');
    wrap.appendChild(slot);
  } else if (slot.parentElement !== wrap) {
    wrap.appendChild(slot);
  }
  bindRecoveryTypingListeners(wrap, slot);

  slot.hidden = false;
  slot.dataset.sessionId = activeSid;
  slot.textContent = '';

  if (errInfo) {
    slot.dataset.mode = 'error';
    const reason = reasonText(errInfo.reason);
    slot.setAttribute('aria-label', reason || t('composer.status.error'));

    const retryBtn = document.createElement('button');
    retryBtn.type = 'button';
    retryBtn.className = 'ui-btn ui-btn-primary input-recovery-btn input-recovery-retry';
    retryBtn.innerHTML = `${RETRY_ICON_SVG}<span>${escapeHtml(t('chat.recovery.retry'))}</span>`;
    if (!lastUserMessageText(activeSid)) {
      retryBtn.disabled = true;
      retryBtn.setAttribute('aria-disabled', 'true');
      retryBtn.dataset.unavailable = 'no-user-message';
      retryBtn.title = t('chat.errorRetryNoTextTitle');
    } else {
      retryBtn.title = reason ? `${t('chat.errorRetry')} · ${reason}` : t('chat.errorRetry');
    }
    retryBtn.addEventListener('click', () => sendRetry(activeSid));
    slot.appendChild(retryBtn);
  } else {
    slot.dataset.mode = 'frozen';
    slot.setAttribute('aria-label', t('composer.status.frozen'));

    const unfreezeBtn = document.createElement('button');
    unfreezeBtn.type = 'button';
    unfreezeBtn.className = 'ui-btn ui-btn-primary input-recovery-btn input-recovery-unfreeze';
    unfreezeBtn.innerHTML = `${UNFREEZE_ICON_SVG}<span>${escapeHtml(t('chat.recovery.release'))}</span>`;
    unfreezeBtn.title = t('chat.recovery.releaseFreezeTitle');
    unfreezeBtn.addEventListener('click', () => skipCurrentFreeze());
    slot.appendChild(unfreezeBtn);
  }

  syncRecoveryTypingState(wrap, slot);
}

if (typeof window !== 'undefined') {
  window.addEventListener('nf:freeze-changed', () => syncCenterRecoveryOverlay());
}

/** Apply the error-family state marker to a view's input bar and show the
 *  centered recovery pill (no input-bar tint/strip/placeholder). */
export function applyErrorFrozen(view, info) {
  const v = view || (info.sessionId ? findViewBySessionIdSafe(info.sessionId) : null);
  if (v && v.dom && v.dom.inputBar) {
    const bar = v.dom.inputBar;
    bar.classList.remove('frozen');
    bar.classList.add('frozen-error');
    bar.dataset.errorFrozen = 'true';
    const host = stripHost(v);
    const strip = host && host.querySelector('.' + STRIP_CLASS);
    if (strip) strip.remove();
  }
  syncCenterRecoveryOverlay();
}

/** Clear the error-family state marker from a view and hide the centered pill. */
export function clearErrorFrozen(sid) {
  const v = findViewBySessionIdSafe(sid);
  if (v && v.dom && v.dom.inputBar) {
    const bar = v.dom.inputBar;
    bar.classList.remove('frozen-error');
    delete bar.dataset.errorFrozen;
    const host = stripHost(v);
    const strip = host && host.querySelector('.' + STRIP_CLASS);
    if (strip) strip.remove();
  }
  syncCenterRecoveryOverlay();
}

// ── Escalation decision card (dim: escalated state, §5.3.2) ──────────────
/** Render the persistent user-level decision card at the top of a session view.
 *  Called on errorEscalated. The card is not auto-dismissed (user is the final
 *  arbiter); "继续等待" closes it and defers (escalateAt is advanced server-side). */
export function renderEscalationCard(msg) {
  const sid = msg.sessionId;
  if (!sid) return;
  const v = findViewBySessionIdSafe(sid);
  const chat = (v && v.dom && v.dom.chat) || null;
  if (!chat) return;

  // Remove any previous card for this session (re-render, not duplicate).
  clearEscalationCard(sid);

  const card = document.createElement('div');
  card.className = 'error-escalation-card';
  card.dataset.session = sid;

  const reason = reasonText(msg.reason);
  const n = Number(msg.retryCount);
  const retry = Number.isFinite(n) && n >= 1 ? t('chat.errorRecoveringRetryCount', { n }) : '';
  const levelTxt = t('chat.errorEscalatedLevel', { n: msg.level || 1 });
  const meta = t('chat.errorEscalatedMeta', { reason, retry, level: levelTxt });

  const header = document.createElement('div');
  header.className = 'error-escalation-header';
  header.innerHTML =
    `<span class="error-recovery-icon">${errorIcon(msg.reason, 'error-icon')}</span>` +
    `<span class="error-escalation-title-text"></span>`;
  header.querySelector('.error-escalation-title-text').textContent =
    t('chat.errorEscalatedTitle', { agent: msg.agentId || '' });

  const metaEl = document.createElement('div');
  metaEl.className = 'error-escalation-meta';
  metaEl.textContent = meta;

  // "等待上级决策 · 剩余 Xm" — countdown from escalateAt (ticked once a minute).
  const waitEl = document.createElement('div');
  waitEl.className = 'error-escalation-wait';
  const tickWait = () => {
    const at = Number(msg.escalateAt);
    if (Number.isFinite(at) && at > 0) {
      const rem = Math.max(0, Math.ceil((at - Date.now()) / 60000));
      waitEl.textContent = t('chat.errorWaitRemaining', { m: rem });
      waitEl.style.display = '';
    } else {
      waitEl.style.display = 'none';
      return;
    }
  };
  tickWait();
  const waitInt = setInterval(tickWait, 60000);
  escalationTickers.set(card, waitInt);

  const actions = document.createElement('div');
  actions.className = 'error-escalation-actions';
  const mk = (cls, text, handler) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = cls;
    b.textContent = text;
    b.addEventListener('click', handler);
    return b;
  };
  actions.appendChild(mk('error-restart-btn', t('chat.errorRestartContinue'), () => {
    sendParentRestart(sid);
    clearEscalationCard(sid);
  }));
  actions.appendChild(mk('error-abandon-btn', t('chat.errorAbandon'), () => {
    // 人工取消确认批：卡片只在确认后收（取消/关闭 = 决策还没做完，卡必须在场）。
    sendAbandon(sid, () => clearEscalationCard(sid));
  }));
  actions.appendChild(mk('error-wait-btn', t('chat.errorWait'), () => {
    // Keep waiting — close the card; the frozen state (and its strip) remains.
    clearEscalationCard(sid);
  }));

  card.appendChild(header);
  card.appendChild(metaEl);
  card.appendChild(waitEl);
  card.appendChild(actions);

  // Mark as a control so the card's chat-children don't count as a message row.
  chat.insertBefore(card, chat.firstChild);
}

// Ticker handle per escalation card (cleared in clearEscalationCard).
const escalationTickers = new Map();

/** Remove the escalation card for a session (if rendered). */
export function clearEscalationCard(sid) {
  if (!sid) return;
  const q = document.querySelectorAll(`.error-escalation-card[data-session="${CSS.escape(sid)}"]`);
  q.forEach(el => {
    const int = escalationTickers.get(el);
    if (int) { clearInterval(int); escalationTickers.delete(el); }
    el.remove();
  });
}

// ── Sub-agent tile text (UI-7) ───────────────────────────────────────────
/** Short tile label for a sub-agent footer (UI-7): schedule → '' (the caller
 *  renders the sapphire "已冻结 · HH:mm" text), error → 重试中 (actively
 *  retrying) / 等恢复 (waiting for external recovery), escalation → 等待上级决策. */
export function errorTileText(meta) {
  const reason = normalizeReason(meta.freezeReason);
  if (reason === 'schedule') return '';
  if (meta.escalation) return t('chat.errorEscalatedEscalation');
  if (reason === 'llm-transient') return t('chat.errorTileRetry');
  // Loop park is manual-only (no auto-recovery) — "等恢复" would promise a
  // resume that never comes; label the cause instead.
  if (reason === 'loop') return t('chat.errorRecovering.loop');
  return t('chat.errorTileWaiting');
}

// ── Small helpers ────────────────────────────────────────────────────────
function findViewBySessionIdSafe(sid) {
  return findViewBySessionId(sid);
}
