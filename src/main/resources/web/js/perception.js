/*
 * perception.js — 感知域前端（mail-perception-impl 批）
 *
 * 三脸：① 感知面板（条目化 + 两问配置卡） ② OTP 单码片（ask 卡内）
 *      ③ 快照卡（ask 卡内感知草稿面）+ Canvas 邮件编辑器
 *
 * 纪律：
 *   · 视觉走 stand-tokens.css（官网单源 token）+ perception.css；无 emoji。
 *   · OTP 等待期零 UI（r3 裁决 2）：码到才出码片，点击即填并撤出。
 *   · 快照卡 = 只读快照；发送动作只由用户点击（卡片「照此发送」或画布「发送」）。
 *   · 动态文本一律 textContent / esc()，禁 innerHTML 注入不可信串。
 *   · ask 卡增强经 renderAskUser 注入的单一钩子（window.__perceptionEnhanceAskCard），
 *     对 chat.js 零结构改动（增强缺席 = 行为逐字节现状）。
 */

import { onMessage } from './ws.js';
import { nfIconHtml } from './iconButtons.js';
import { key } from './branding.js';
import { t } from './i18n.js';
import { openTab, isCanvasOpen } from './canvas.js';
import state from './state.js';
import { removePendingAsk } from './askPending.js';
// 鉴权拒绝伞（sessionGate 零静态依赖，本导入无环）。感知面板是控制台最后一个
// 未接伞的 REST 面——修前 401/403 只会把服务端错误体原样印进卡片死底。
import { noteAuthRejected } from './sessionGate.js';
import { toggleHTML, setToggleState, setToggleBusy } from './toggle.js';
import { isMobileLayer } from './mobile/popSheet.js';
import { createTagInput, getTagInput } from './components/tagInput.js';

// ── api ─────────────────────────────────────────────────────────────────

function getToken() { return localStorage.getItem(key('token')) || ''; }
function authHeaders() {
  const tok = getToken();
  return tok ? { Authorization: `Bearer ${tok}` } : {};
}

/** JSON API call; resolves { ok, status, data }. Never throws. */
async function api(method, path, body) {
  try {
    const opts = { method, headers: { ...authHeaders(), 'Content-Type': 'application/json' } };
    if (body !== undefined) opts.body = JSON.stringify(body);
    const resp = await fetch(path, opts);
    // 会话伞（Missing token 报障批 2026-10-26）：感知域业务面从不出 401/403——
    // 引擎 withAuth 拒 = 403「Unauthorized」+X-Nf-Reason，relay ingress 门拒 =
    // 403「Missing token」无 reason 头（不落隧道帧，引擎日志零痕）；两者都是
    // 会话面死亡 ⇒ 命中即拉 sessionGate（静默重座优先，单飞+60s 冷却防环，
    // 同页多调用并发命中无害化）。WS 活着 + HTTP 403 的盲区由该伞统一收口。
    if (resp.status === 401 || resp.status === 403) noteAuthRejected('perception');
    let data = null;
    try { data = await resp.json(); } catch { data = null; }
    return { ok: resp.ok, status: resp.status, data };
  } catch (e) {
    return { ok: false, status: 0, data: null };
  }
}

/** 失败文案面：鉴权拒绝显示会话引导，不透传裸错误体——修前「Missing token」
 *  原样印进连接卡红字（报障 2026-10-26 12:43）；服务商测连失败等业务错误仍
 *  透传服务端 error 原文（要直达作者）。
 *  根治批 2026-11-01：隧道中转面的英文 504「Host did not answer in time」
 *  （neblink relay portal_cycle_timeout，周期 15s 预算）不再裸上屏——分类成
 *  中文提示（连接可能已在后台完成，引导看面板状态）；本机网络不可达（fetch
 *  直接失败 status 0）同样分类。 */
function authErrMsg(r, fallback) {
  if (r.status === 401 || r.status === 403) return t('perception.sessionExpired');
  if (r.status === 504 || (r.data && (r.data.reason === 'portal_cycle_timeout' ||
      /did not answer/i.test(String((r.data && r.data.error) || ''))))) {
    return t('perception.relayTimeout');
  }
  if (r.status === 0) return t('perception.netFail');
  return (r.data && r.data.error) || fallback;
}

function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, c => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
  ));
}

/** 卡面答复：与 chat.js ask 卡同一帧形（answers + requestId；secret 键缺席）。 */
function answerAsk(targetSid, requestId, labels) {
  try {
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      state.ws.send(JSON.stringify({
        type: 'askUserAnswer',
        sessionId: targetSid,
        answers: labels,
        ...(requestId && { requestId })
      }));
    }
    if (requestId) removePendingAsk(requestId);
    window.dispatchEvent(new CustomEvent('session-attention', { detail: { sessionId: targetSid, attention: false } }));
  } catch (e) { /* 卡已关闭/WS 断开：静默（与卡面兜底同口径） */ }
}

// ── state ───────────────────────────────────────────────────────────────

let entriesCache = [];
let panelOpen = false;
let panelEl = null;
// windowId → { requestId }（码片事件 → 卡面路由）
const otpWindows = new Map(); // windowId → requestId
// requestId → handler（码片渲染进对应 ask 卡）
const otpCardHandlers = new Map(); // requestId → fn(frame)
// draftId → handler（sent/updated 帧路由到快照卡 / 画布页）
const draftCardHandlers = new Map(); // draftId → fn(frame)

// ── init ────────────────────────────────────────────────────────────────

export function initPerception() {
  onMessage('perception.state.changed', (msg) => {
    if (Array.isArray(msg.entries)) {
      entriesCache = msg.entries;
      if (panelOpen) renderPanel();
    }
  });

  onMessage('perception.otp.code', routePerceptionFrame);
  onMessage('perception.otp.expired', routePerceptionFrame);
  onMessage('perception.draft.sent', routePerceptionFrame);
  onMessage('perception.draft.updated', routePerceptionFrame);

  // ask 卡增强钩子（renderAskUser 注入；缺席 = 零增强）。
  window.__perceptionEnhanceAskCard = enhanceAskCard;

  // 面板入口按钮（挂在 daemon 按钮旁；缺席则挂 header 右端）。
  wirePanelButton();
}

/**
 * WS 帧路由单点（initPerception 的 onMessage 全部走这里；导出给静态
 * harness 用——spec 直接投帧，无需真 WebSocket）。帧契约：
 *   perception.otp.code{windowId,requestId,from,fromDomain,receivedAt}（无码值）
 *   perception.otp.expired{requestId}
 *   perception.draft.sent{draftId,messageId,sentAt}
 *   perception.draft.updated{draftId,...}
 */
export function routePerceptionFrame(msg) {
  if (!msg || !msg.type) return;
  switch (msg.type) {
    case 'perception.otp.code': {
      if (!msg.windowId) return;
      otpWindows.set(msg.windowId, msg.requestId || '');
      const handler = otpCardHandlers.get(msg.requestId);
      if (handler) handler(msg);
      break;
    }
    case 'perception.otp.expired': {
      const handler = msg.requestId ? otpCardHandlers.get(msg.requestId) : null;
      if (handler) handler({ type: 'expired' });
      break;
    }
    case 'perception.draft.sent':
    case 'perception.draft.updated': {
      if (!msg.draftId) return;
      const handler = draftCardHandlers.get(msg.draftId);
      if (handler) handler(msg);
      break;
    }
    default: break; // 未知感知帧：静默（前向兼容）
  }
}

function wirePanelButton() {
  // Phase 2: 顶部邮件入口已移除，统一由 Bot 管理邮件（底层数据能力保留）。
  const existing = document.getElementById('perception-btn');
  if (existing) existing.remove();
}

// ═══════════════════ ① 感知面板 ═══════════════════

function togglePanel() {
  if (panelOpen) { closePanel(); return; }
  openPerceptionPanel();
}

/** 打开感知面板（幂等；导出面 = harness 与未来复用点，行为与 toggle 打开腿一致）。 */
export function openPerceptionPanel() {
  if (!panelEl) {
    panelEl = document.createElement('div');
    panelEl.id = 'perception-panel';
    panelEl.innerHTML = `
      <div class="pp-header">
        <button class="pp-icon-btn ui-close-btn nf-glass" id="pp-close-btn" type="button" title="${esc(t('perception.close'))}" aria-label="${esc(t('perception.close'))}">
          ${nfIconHtml('delete', 12)}
        </button>
        <span class="pp-dot" id="pp-dot"></span>
        <span class="pp-title">${esc(t('perception.title'))}</span>
      </div>
      <div class="pp-body" id="pp-body"></div>
      <div class="pp-footer">${esc(t('perception.footerPrivacy'))}</div>`;
    document.body.appendChild(panelEl);
    panelEl.querySelector('#pp-close-btn').addEventListener('click', (e) => { e.stopPropagation(); closePanel(); });
  }
  panelEl.style.display = 'block';
  panelOpen = true;
  setBtnActive(true);
  positionPanel();
  renderPanel();
  positionPanel();                                   // renderPanel 后体量落定 → 重钳一次（翻转判定用真高）
  api('GET', '/api/perception/entries').then(r => {
    if (r.ok && r.data && Array.isArray(r.data.entries)) { entriesCache = r.data.entries; renderPanel(); }
  });
  window.addEventListener('resize', positionPanel);
  document.addEventListener('click', panelOutsideClose);
}

/** 锚定弹出（作者令 2026-10-26「弹窗从点击的入口按钮锚定」）：面板右缘对齐入口
 *  按钮（#perception-btn）右缘、顶缘贴按钮下缘 +8px；下方放不下（视口底越界）
 *  整体翻到按钮上方；左右按视口 8px 内缝钳制。open 与 resize（开着时）都走这里
 *  ——固定 top56/right16 硬编码退役。 */
function positionPanel() {
  if (!panelEl) return;
  const btn = document.getElementById('perception-btn');
  const vw = window.innerWidth;
  const vh = window.innerHeight;
  const r = btn && btn.isConnected ? btn.getBoundingClientRect() : null;
  // 按钮缺席（理论不可达——面板入口即该按钮）：回落旧固定位，零回归。
  if (!r || (!r.width && !r.height)) {
    Object.assign(panelEl.style, { position: 'fixed', top: '56px', right: '16px', left: 'auto', zIndex: 250, display: 'block' });
    return;
  }
  const w = panelEl.offsetWidth || 400;
  const h = panelEl.offsetHeight || panelEl.scrollHeight || 200;
  const GAP = 8, EDGE = 8;
  // 右缘对齐按钮右缘，再双侧内缝钳制（按钮在屏幕左半时不得把面板推出去左侧）
  const right = Math.max(EDGE, Math.min(vw - r.right, vw - w - EDGE));
  let top = r.bottom + GAP;
  if (top + h > vh - EDGE) {
    const above = r.top - GAP - h;                   // 下方越界 → 翻按钮上方
    top = above >= EDGE ? above : Math.max(EDGE, vh - EDGE - h);
  }
  Object.assign(panelEl.style, {
    position: 'fixed', top: Math.round(top) + 'px',
    right: Math.round(right) + 'px', left: 'auto', zIndex: 250, display: 'block'
  });
}

function panelOutsideClose(e) {
  if (panelOpen && panelEl && !panelEl.contains(e.target) && e.target && !e.target.closest('#perception-btn')) closePanel();
}

/** 入口按钮激活面（顶栏幽灵族钉 2026-10-28）：面板开合 ⇄ #perception-btn.active。
 *  激活态走同排 #daemon-btn.active 档（CSS：图标 sapphire 提亮）——亮底填充在顶栏
 *  永不出现；按钮缺席（理论不可达）静默。 */
function setBtnActive(on) {
  const btn = document.getElementById('perception-btn');
  if (btn) btn.classList.toggle('active', on);
}

function closePanel() {
  panelOpen = false;
  setBtnActive(false);
  if (panelEl) panelEl.style.display = 'none';
  window.removeEventListener('resize', positionPanel);
  document.removeEventListener('click', panelOutsideClose);
}

let openEntryId = null;

function renderPanel() {
  if (!panelEl || !panelOpen) return;
  const body = panelEl.querySelector('#pp-body');
  if (!body) return;
  const dot = panelEl.querySelector('#pp-dot');
  const hasBad = entriesCache.some(en => en.state === 'AuthFailed' || en.state === 'Error');
  const hasWarn = entriesCache.some(en => en.state === 'Backoff' || en.state === 'Degraded');
  dot.className = 'pp-dot' + (hasBad ? ' show bad' : hasWarn ? ' show warn' : '');
  const parts = [];
  if (entriesCache.length === 0) parts.push(entryHtml({ id: '__mail__', icon: 'mail', name: t('perception.mailEntry'), state: 'Unconfigured', summary: t('perception.notConfigured'), notice: '' }));
  for (const en of entriesCache) parts.push(entryHtml(en));
  // 占位条目退役（作者令 2026-10-26「去掉文件/日历即将推出占位」）：面板只承载
  // 真实能力（邮件），结构随内容收敛——r3 假设 6（预留两枚虚位）随之作废。
  body.innerHTML = parts.join('');

  body.querySelectorAll('.pp-entry .pp-entry-head').forEach(head => {
    head.addEventListener('click', () => {
      const entry = head.closest('.pp-entry');
      const wasOpen = entry.classList.contains('open');
      body.querySelectorAll('.pp-entry.open').forEach(x => x.classList.remove('open'));
      if (!wasOpen) { entry.classList.add('open'); openEntryId = entry.dataset.id; renderEntryDetail(entry); }
      else openEntryId = null;
      positionPanel();                                 // 手风琴开合变体量 → 锚定重钳（越界翻转跟手）
    });
  });
  body.querySelectorAll('.pp-entry.open').forEach(renderEntryDetail);
  positionPanel();
}

function entryHtml(en) {
  const colorClass = stateColor(en.state);
  const sum = en.summary || '';
  return `
  <div class="pp-entry ${openEntryId === en.id ? 'open' : ''}" data-id="${esc(en.id)}">
    <button class="pp-entry-head" aria-expanded="${openEntryId === en.id}">
      <span class="pp-e-ic"><svg viewBox="0 0 24 24"><rect x="3" y="5" width="18" height="14" rx="3"/><path d="M3 8l9 6 9-6"/></svg></span>
      <span class="pp-e-main">
        <span class="pp-e-name">${esc(en.name)}</span>
        <span class="pp-e-sum">${esc(sum)}</span>
      </span>
      <span class="pp-e-dot ${colorClass}"></span>
      <svg class="pp-e-chev" viewBox="0 0 24 24"><path d="M9 6l6 6-6 6"/></svg>
    </button>
    <div class="pp-e-detail"></div>
  </div>`;
}

function stateColor(state) {
  switch (state) {
    case 'Idle': return 'ok';
    case 'Backoff': case 'Degraded': return 'warn';
    case 'AuthFailed': case 'Error': return 'bad';
    default: return '';
  }
}

function renderEntryDetail(entryEl) {
  const detail = entryEl.querySelector('.pp-e-detail');
  const id = entryEl.dataset.id;
  const en = entriesCache.find(x => x.id === id);
  if (!en) {
    // 未配置占位条目：两步直达 hero
    detail.innerHTML = `
      <div class="pp-setup-hero">
        <svg viewBox="0 0 24 24"><rect x="3" y="5" width="18" height="14" rx="3"/><path d="M3 8l9 6 9-6"/></svg>
        <div class="pp-setup-h">${esc(t('perception.setupTitle'))}</div>
        <div class="pp-setup-p">${esc(t('perception.setupDesc'))}</div>
        <button class="pp-btn primary">${esc(t('perception.connect'))}</button>
      </div>`;
    detail.querySelector('.pp-btn').addEventListener('click', () => openConfigCard(null));
    return;
  }
  const isPaused = en.state === 'Paused';
  const isAuthFail = en.state === 'AuthFailed';
  const isBackoff = en.state === 'Backoff' || en.state === 'Degraded';
  const addr = (en.summary || '').split(' · ')[0] || '';
  const provider = providerOf(addr);
  let html = '';
  if (isAuthFail) {
    html += `
      <div class="pp-alert bad">
        <svg viewBox="0 0 24 24"><path d="M12 3l10 18H2L12 3zM12 10v5M12 18h.01"/></svg>
        <div style="flex:1;min-width:0">
          <div class="ah">${esc(t('perception.authFailTitle'))}</div>
          <div class="ad">${esc(t('perception.authFailDesc'))}</div>
          <div class="abtns">
            <button class="pp-btn primary" data-act="reconnect">${esc(t('perception.reconnect'))}</button>
            <button class="pp-btn danger-line" data-act="remove">${esc(t('perception.removeMailbox'))}</button>
          </div>
        </div>
      </div>`;
  } else if (isBackoff) {
    html += `
      <div class="pp-alert warnbox">
        <svg viewBox="0 0 24 24"><path d="M12 9v4M12 17h.01"/><path d="M10.3 3.9L1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z"/></svg>
        <div style="flex:1;min-width:0">
          <div class="ah">${esc(t('perception.backoffTitle'))}</div>
          <div class="ad">${esc(t('perception.backoffDesc'))}</div>
        </div>
      </div>`;
  }
  if (isPaused) html += `<div class="pp-paused-banner show">${esc(t('perception.pausedBanner'))}</div>`;
  html += `
    <div class="pp-mailrow">
      <div style="flex:1;min-width:0">
        <div class="addr">${esc(addr)}</div>
        <div class="srv">${esc(provider)}</div>
      </div>
      ${toggleHTML({
        on: !!en.enabled,
        label: t('perception.toggleTitle'),
        title: t('perception.toggleTitle'),
        attrs: 'data-act="toggle"',
      })}
    </div>
    <div style="height:8px"></div>
    <div class="pp-quiet-line">
      <svg viewBox="0 0 24 24"><path d="M20 6L9 17l-5-5"/></svg>
      <span>${esc(t('perception.quietLine'))}</span>
    </div>
    <div class="pp-actions">
      <button class="pp-btn" data-act="config">${esc(t('perception.configBtn'))}</button>
    </div>`;
  detail.innerHTML = html;
  // 共享开关组件（js/toggle.js）：乐观翻面 + 后端写；失败回滚（不留假态）。
  // toggle-unify 批 2026-11-05 前这里是 `.pp-toggle` 自画开关（38×22 轨道 +
  // 带投影的 16px 圆钮，无 role/aria-checked —— 对读屏是一枚无状态按钮）。
  const mailSwitch = /** @type {HTMLButtonElement|null} */ (detail.querySelector('.nb-toggle[data-act="toggle"]'));
  if (mailSwitch) {
    mailSwitch.addEventListener('click', async () => {
      const on = !mailSwitch.classList.contains('on');
      setToggleState(mailSwitch, on);
      // aria-busy 而不是 disabled：停用一个正在被键盘操作的开关会丢焦点（同 daemons）
      setToggleBusy(mailSwitch, true);
      const ok = await api('POST', '/api/perception/mail/toggle', { id, enabled: on });
      setToggleBusy(mailSwitch, false);
      if (!ok || ok.ok !== true) setToggleState(mailSwitch, !on);
    });
  }
  detail.querySelector('[data-act="config"]').addEventListener('click', () => openConfigCard(en));
  const reconn = detail.querySelector('[data-act="reconnect"]');
  if (reconn) reconn.addEventListener('click', () => openConfigCard(en));
  const rm = detail.querySelector('[data-act="remove"]');
  if (rm) rm.addEventListener('click', async () => {
    await api('POST', '/api/perception/mail/remove', { id });
    api('GET', '/api/perception/entries').then(r => {
      if (r.ok && r.data && Array.isArray(r.data.entries)) { entriesCache = r.data.entries; renderPanel(); }
    });
  });
}

function providerOf(addr) {
  const dom = (addr.split('@')[1] || '').toLowerCase();
  const map = { 'qq.com': 'QQ', 'foxmail.com': 'QQ', '163.com': '网易 163', '126.com': '网易 126', 'gmail.com': 'Gmail', 'googlemail.com': 'Gmail', 'outlook.com': 'Outlook', 'hotmail.com': 'Outlook', 'live.com': 'Outlook', 'icloud.com': 'iCloud', 'me.com': 'iCloud' };
  return map[dom] || dom;
}

// ── 两问配置卡 ──────────────────────────────────────────────────────────

/** 两问配置卡（导出面 = harness 直驱；行为同条目「邮箱设置/重新连接」入口）。 */
export function openPerceptionConfig(existing) {
  return openConfigCard(existing);
}

function openConfigCard(existing) {
  closeConfigCard();
  const overlay = document.createElement('div');
  overlay.className = 'pp-overlay open';
  overlay.id = 'pp-cfg-overlay';
  overlay.innerHTML = `
    <div class="pp-cfg" role="dialog" aria-label="${esc(t('perception.cfgTitle'))}">
      <div class="pp-cfg-head">
        ${isMobileLayer() ? '' : `<button type="button" class="ui-close-btn nf-glass pp-cfg-close" id="pp-cfg-close" aria-label="${esc(t('perception.cancel'))}" title="${esc(t('perception.cancel'))}">${nfIconHtml('delete', 12)}</button>`}
        <div class="pp-cfg-h">${esc(t('perception.cfgTitle'))}</div>
      </div>
      <div class="pp-cfg-sub">${esc(t('perception.cfgSub'))}</div>
      <div class="pp-cfg-b">
        <div class="pp-field">
          <label for="pp-cfg-addr">${esc(t('perception.cfgAddress'))}</label>
          <input id="pp-cfg-addr" type="email" autocomplete="off" spellcheck="false" placeholder="name@example.com">
        </div>
        <div class="pp-field">
          <label for="pp-cfg-code">${esc(t('perception.cfgAuthCode'))}</label>
          <input id="pp-cfg-code" type="password" autocomplete="new-password" spellcheck="false" autocapitalize="off" autocorrect="off" placeholder="· · · · · · · ·">
          <div class="hint">${esc(t('perception.cfgAuthCodeHint'))}</div>
        </div>
        <div class="pp-auto-note">
          <svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><path d="M12 8h.01M11 12h1v4h1"/></svg>
          <span id="pp-cfg-autonote">${esc(t('perception.cfgAutoNote'))}</span>
        </div>
        <details class="pp-adv">
          <summary>
            <svg viewBox="0 0 24 24"><path d="M9 6l6 6-6 6"/></svg>
            ${esc(t('perception.cfgAdvanced'))}
          </summary>
          <div class="pp-adv-body">
            <div class="pp-field-grid">
              <div class="pp-field"><label for="pp-cfg-imap">${esc(t('perception.cfgImapHost'))}</label><input id="pp-cfg-imap" placeholder="imap.qq.com" spellcheck="false" autocapitalize="off" autocorrect="off"></div>
              <div class="pp-field"><label for="pp-cfg-imapport">${esc(t('perception.cfgPort'))}</label><input id="pp-cfg-imapport" placeholder="993" spellcheck="false" inputmode="numeric"></div>
            </div>
            <div class="pp-field-grid">
              <div class="pp-field"><label for="pp-cfg-smtp">${esc(t('perception.cfgSmtpHost'))}</label><input id="pp-cfg-smtp" placeholder="smtp.qq.com" spellcheck="false" autocapitalize="off" autocorrect="off"></div>
              <div class="pp-field"><label for="pp-cfg-smtpport">${esc(t('perception.cfgPort'))}</label><input id="pp-cfg-smtpport" placeholder="465" spellcheck="false" inputmode="numeric"></div>
            </div>
            <div class="pp-field"><label for="pp-cfg-name">${esc(t('perception.cfgDisplayName'))}</label><input id="pp-cfg-name" placeholder="${esc(t('perception.cfgDisplayNamePh'))}"></div>
            <div class="pp-field"><label for="pp-cfg-trusted">${esc(t('perception.cfgTrusted'))}</label><div id="pp-cfg-trusted-mount"></div><div class="hint">${esc(t('perception.cfgTrustedHint'))}</div></div>
          </div>
        </details>
      </div>
      <div class="pp-cfg-result" id="pp-cfg-result"></div>
      <div class="pp-cfg-foot">
        <span class="spacer"></span>
        <button class="pp-btn" id="pp-cfg-cancel">${esc(t('perception.cancel'))}</button>
        <button class="pp-btn primary" id="pp-cfg-connect">${esc(t('perception.connect'))}</button>
      </div>
    </div>`;
  document.body.appendChild(overlay);
  const trustedMount = overlay.querySelector('#pp-cfg-trusted-mount');
  if (trustedMount) {
    const trustedTi = createTagInput({
      inputId: 'pp-cfg-trusted',
      normalize: (s) => s.trim().toLowerCase(),
      maxTags: 64,
      chipPrefix: '',
      placeholder: t('perception.cfgTrustedPh'),
      ariaLabel: t('perception.cfgTrusted'),
      removeLabel: (tag) => t('secrets.removeTag', { tag }),
    });
    trustedMount.replaceChildren(trustedTi.el);
  }
  overlay.addEventListener('click', (e) => { if (e.target === overlay) closeConfigCard(); });
  overlay.querySelector('#pp-cfg-cancel').addEventListener('click', closeConfigCard);
  overlay.querySelector('#pp-cfg-close')?.addEventListener('click', closeConfigCard);
  // 自动配置显形（根治批 2026-11-01）：地址可识别 ⇒ 即时回显将拨的 host:port
  // （高级设置占位符同步预填）；不可识别 ⇒ 明说，引导高级手填。输 Mist. 300ms
  // 防抖；同地址命中缓存不重复打。失败静默（说明行保持默认文案——识别腿只是
  // 体验增强，连接本身以服务端 preset 为准）。
  const autoNoteEl = overlay.querySelector('#pp-cfg-autonote');
  const presetCache = new Map();
  let presetTimer = null;
  function updateAutoNote() {
    const a = (/** @type {any} */ (overlay.querySelector('#pp-cfg-addr') || {})).value || '';
    const addr = a.trim();
    if (!addr || addr.indexOf('@') < 0) { autoNoteEl.textContent = t('perception.cfgAutoNote'); return; }
    if (presetCache.has(addr)) { applyPreset(addr, presetCache.get(addr)); return; }
    autoNoteEl.textContent = t('perception.cfgAutoNote');
    api('GET', '/api/perception/mail/preset?address=' + encodeURIComponent(addr)).then((r) => {
      presetCache.set(addr, r && r.ok ? r.data : null);
      applyPreset(addr, presetCache.get(addr));
    });
  }
  function applyPreset(addr, data) {
    const cur = (/** @type {any} */ (overlay.querySelector('#pp-cfg-addr') || {})).value || '';
    if (cur.trim() !== addr) return; // 地址已改：过期响应弃用
    if (data && data.recognized) {
      // 服务端解析面（根治批 2026-11-01）：preset 端点带 host:port/TLS——
      // 显形与占位符预填以此为准；旧引擎无字段时降级为内置 QQ 映射。
      const ih = data.imapHost || '', sh = data.smtpHost || '';
      const ip = Number.isFinite(data.imapPort) ? String(data.imapPort) : '';
      const sp = Number.isFinite(data.smtpPort) ? String(data.smtpPort) : '';
      const tls = data.smtpImplicitTls === false ? 'STARTTLS' : 'SSL';
      const resolved = ih && sh ? `${ih}:${ip || 993} · ${sh}:${sp || 465}（${tls}）` : '';
      autoNoteEl.textContent = t('perception.cfgAutoResolved', { addr, resolved: resolved || t('perception.cfgAutoNote') });
      const imapEl = /** @type {HTMLInputElement|null} */ (overlay.querySelector('#pp-cfg-imap'));
      const smtpEl = /** @type {HTMLInputElement|null} */ (overlay.querySelector('#pp-cfg-smtp'));
      const ipEl = /** @type {HTMLInputElement|null} */ (overlay.querySelector('#pp-cfg-imapport'));
      const spEl = /** @type {HTMLInputElement|null} */ (overlay.querySelector('#pp-cfg-smtpport'));
      const dom = addr.slice(addr.indexOf('@') + 1).toLowerCase();
      const qqish = /^(qq|foxmail|vip\.qq)\.com$/.test(dom);
      // 预填只填占位符不填值：显式手填优先于推断（权威识别在服务端）。
      if (ih) { if (imapEl) imapEl.placeholder = ih; if (ipEl) ipEl.placeholder = ip || '993'; }
      else if (qqish) { if (imapEl) imapEl.placeholder = 'imap.qq.com'; if (ipEl) ipEl.placeholder = '993'; }
      if (sh) { if (smtpEl) smtpEl.placeholder = sh; if (spEl) spEl.placeholder = sp || '465'; }
      else if (qqish) { if (smtpEl) smtpEl.placeholder = 'smtp.qq.com'; if (spEl) spEl.placeholder = '465'; }
    } else {
      autoNoteEl.textContent = t('perception.cfgAutoUnknown');
    }
  }
  overlay.querySelector('#pp-cfg-addr').addEventListener('input', () => {
    if (presetTimer) clearTimeout(presetTimer);
    presetTimer = setTimeout(() => { presetTimer = null; updateAutoNote(); }, 300);
  });
  overlay.querySelector('#pp-cfg-connect').addEventListener('click', async () => {
    const result = overlay.querySelector('#pp-cfg-result');
    const addrEl = overlay.querySelector('#pp-cfg-addr');
    const codeEl = overlay.querySelector('#pp-cfg-code');
    const addr = addrEl instanceof HTMLInputElement ? addrEl.value.trim() : '';
    const code = codeEl instanceof HTMLInputElement ? codeEl.value : '';
    if (!addr || !code) { setResult(result, t('perception.cfgNeedBoth'), false); return; }
    const btn = overlay.querySelector('#pp-cfg-connect');
    if (btn instanceof HTMLButtonElement) btn.disabled = true;
    result.textContent = t('perception.cfgTesting');
    result.className = 'pp-cfg-result';
    const body = {
      address: addr,
      authCode: code,
      imapHost: val(overlay, 'pp-cfg-imap') || undefined,
      imapPort: intOrNull(val(overlay, 'pp-cfg-imapport')) || undefined,
      smtpHost: val(overlay, 'pp-cfg-smtp') || undefined,
      smtpPort: intOrNull(val(overlay, 'pp-cfg-smtpport')) || undefined,
      displayName: val(overlay, 'pp-cfg-name') || undefined,
      trustedSenders: getTagInput(overlay.querySelector('#pp-cfg-trusted'))?.getTags({ includePending: true })
        ?? (val(overlay, 'pp-cfg-trusted') || '').split(/[,;\s]+/).map(s => s.trim()).filter(Boolean)
    };
    const r = await api('POST', '/api/perception/mail/connect', body);
    if (btn instanceof HTMLButtonElement) btn.disabled = false;
    if (r.ok) {
      // 连接成功态带统计（报障 2026-10-28：连接卡只显示「已连接」级别的友好
      // 文案；服务器 SELECT 统计缺席/旧引擎无 mailbox 字段时逐级降级）。
      const mb = r.data && r.data.mailbox;
      const n = mb && Number.isFinite(mb.exists) ? mb.exists : null;
      const u = mb && Number.isFinite(mb.unseen) ? mb.unseen : null;
      const okMsg = n == null ? t('perception.cfgConnected')
        : u == null ? t('perception.cfgConnectedInbox', { n })
        : t('perception.cfgConnectedStats', { n, u });
      setResult(result, okMsg, true);
      setTimeout(closeConfigCard, 600);
      api('GET', '/api/perception/entries').then(rr => {
        if (rr.ok && rr.data && Array.isArray(rr.data.entries)) { entriesCache = rr.data.entries; renderPanel(); }
      });
    } else {
      setResult(result, authErrMsg(r, t('perception.cfgFailed')), false);
    }
  });
  const addrFocus = overlay.querySelector('#pp-cfg-addr');
  if (addrFocus instanceof HTMLElement) addrFocus.focus();
  function val(root, id) {
    const el = root.querySelector('#' + id);
    return (el instanceof HTMLInputElement || el instanceof HTMLTextAreaElement) ? el.value.trim() : '';
  }
  function intOrNull(s) { const n = parseInt(s, 10); return Number.isFinite(n) ? n : null; }
  function setResult(el, msg, ok) { el.textContent = msg; el.className = 'pp-cfg-result ' + (ok ? 'ok' : 'err'); }
}

function closeConfigCard() {
  const overlay = document.getElementById('pp-cfg-overlay');
  if (overlay) overlay.remove();
}

// ═══════════════════ ② ③ ask 卡增强（OTP 单码片 + 快照卡）═══════════════════

const OTP_INTENT_RE = /(验证码|校验码|确认码|动态码|安全码|verification\s*code|verify\s*code|security\s*code|one[-\s]?time|otp\b|passcode|login\s*code)/i;

/**
 * renderAskUser 注入点：气泡 + items + requestId/targetSid（答复走 answerAsk 同形帧）。
 * - secret 题 & OTP 意图 → 开窗（零 UI），码到渲染单码片。
 * - perceptionDraft 题 → 快照面替换默认选项区。
 */
function enhanceAskCard(bubble, items, requestId, targetSid) {
  if (!Array.isArray(items) || items.length === 0) return;
  // ── OTP 单码片 ──
  const otpItemIdx = items.findIndex(i => i && i.secret && OTP_INTENT_RE.test(i.question || ''));
  if (otpItemIdx >= 0 && requestId) {
    // 引擎已在 ask 发射点开窗（幂等 by requestId，本腿复用同一窗）。响应带槽内
    // 命中元数据（无码值）——渲染晚于命中的卡面（console 重开/刷新）立即补片，
    // 不再等一个可能永不再来的新码事件。
    api('POST', '/api/perception/otp/window/open', { requestId, windowSec: 600 }).then((resp) => {
      if (resp && resp.ok && resp.data && resp.data.hasHit && resp.data.windowId) {
        const handler = otpCardHandlers.get(requestId);
        if (handler) handler({
          type: 'perception.otp.code',
          windowId: resp.data.windowId,
          requestId,
          from: resp.data.from,
          fromDomain: resp.data.fromDomain,
          receivedAt: resp.data.receivedAt,
        });
      }
    });
    const inputFound = bubble.querySelector('input[type="password"]');
    const input = inputFound instanceof HTMLInputElement ? inputFound : null;
    otpCardHandlers.set(requestId, (frame) => {
      if (frame.type === 'expired') { removeOtpChip(bubble); return; }
      renderOtpChip(bubble, input, frame, otpItemIdx);
    });
  }
  // ── 快照卡 ──
  const draftItem = items.find(i => i && typeof i.id === 'string' && i.id.startsWith('perceptionDraft:'));
  if (draftItem) {
    const draftId = draftItem.id.slice('perceptionDraft:'.length);
    renderSnapshotFace(bubble, items, draftItem, draftId, targetSid, requestId);
  }
}

function renderOtpChip(bubble, input, frame, otpItemIdx) {
  removeOtpChip(bubble);
  const chip = document.createElement('div');
  chip.className = 'otp-chip';
  chip.setAttribute('role', 'button');
  chip.setAttribute('aria-label', t('perception.otpFill'));
  const codeEl = document.createElement('span');
  codeEl.className = 'code';
  codeEl.textContent = '····';
  const meta = document.createElement('span');
  meta.className = 'meta';
  const fromEl = document.createElement('div');
  fromEl.className = 'from';
  fromEl.textContent = `${frame.from || frame.fromDomain || t('perception.otpSource')} · ${t('perception.otpArrived')}`;
  const hint = document.createElement('div');
  hint.className = 'fill-hint';
  hint.textContent = t('perception.otpFill');
  meta.appendChild(fromEl); meta.appendChild(hint);
  chip.appendChild(codeEl); chip.appendChild(meta);
  chip.addEventListener('click', async () => {
    if (chip.classList.contains('filling')) return;
    const r = await api('GET', `/api/perception/otp/consume?windowId=${encodeURIComponent(frame.windowId)}`);
    if (r.ok && r.data && r.data.code && input) {
      codeEl.textContent = r.data.code;
      chip.classList.add('filling');
      setTimeout(() => {
        chip.remove();
        input.value = r.data.code;
        input.dispatchEvent(new Event('input', { bubbles: true }));
        input.dispatchEvent(new Event('change', { bubbles: true }));
        // 一次性通道：值直接进密码框（与手输同路，用户仍点确认——不自动提交）
        input.focus();
      }, 200);
    } else {
      chip.remove(); // 码已被消费/窗口过期：零残留
    }
  });
  // 挂在密码框之后（输入框下方展开——作者逐字形态）
  if (input && input.parentNode) input.parentNode.insertBefore(chip, input.nextSibling);
  else bubble.appendChild(chip);
}

function removeOtpChip(bubble) {
  bubble.querySelectorAll('.otp-chip').forEach(el => el.remove());
}

// ── 快照卡（只读；极简首屏 + 渐进式披露 + 两动作与放弃）────────────────────

function renderSnapshotFace(bubble, items, draftItem, draftId, targetSid, requestId) {
  // 默认选项区（fallback 面）隐藏——快照面接管；CLI/降级不受影响（后端 options 仍在）
  const optionsBox = bubble.querySelector('.option-box');
  const face = document.createElement('div');
  face.className = 'pdraft';
  bubble.appendChild(face);
  if (optionsBox && optionsBox.parentNode === bubble) optionsBox.style.display = 'none';

  const head = document.createElement('div');
  head.className = 'pdraft-head';
  head.innerHTML = `
    <div class="pdraft-subject" data-f="subject"></div>
    <div class="pdraft-to-row"><span class="pdraft-mlabel">${esc(t('perception.to'))}</span><span class="pdraft-mval" data-f="to"></span></div>
    <div class="pdraft-preview" data-f="preview" hidden></div>`;
  face.appendChild(head);

  const disclosureBtn = document.createElement('button');
  disclosureBtn.type = 'button';
  disclosureBtn.className = 'pdraft-disclosure-btn';
  disclosureBtn.setAttribute('aria-expanded', 'false');
  disclosureBtn.innerHTML = `
    <span class="pdraft-disclosure-label">${esc(t('perception.showDetails'))}</span>
    <span class="pdraft-disclosure-right">
      <span class="pdraft-disclosure-meta" hidden></span>
      <svg class="pdraft-disclosure-chev" viewBox="0 0 16 16" aria-hidden="true"><path d="M6 3.5L10.5 8 6 12.5"/></svg>
    </span>`;
  face.appendChild(disclosureBtn);

  const detailsEl = document.createElement('div');
  detailsEl.className = 'pdraft-details';
  detailsEl.hidden = true;
  detailsEl.innerHTML = `
    <div class="pdraft-mrow" data-cc-row hidden><span class="pdraft-mlabel">${esc(t('perception.cc'))}</span><span class="pdraft-mval" data-f="cc"></span></div>
    <div class="pdraft-body"></div>
    <div class="pdraft-atts" hidden></div>`;
  face.appendChild(detailsEl);

  const previewEl = head.querySelector('[data-f="preview"]');
  const disclosureLabel = disclosureBtn.querySelector('.pdraft-disclosure-label');
  disclosureBtn.addEventListener('click', () => {
    const expanded = disclosureBtn.getAttribute('aria-expanded') === 'true';
    const next = !expanded;
    disclosureBtn.setAttribute('aria-expanded', String(next));
    detailsEl.hidden = !next;
    if (previewEl) previewEl.hidden = next || !previewEl.textContent;
    if (disclosureLabel) disclosureLabel.textContent = next ? t('perception.hideDetails') : t('perception.showDetails');
  });

  const staleEl = document.createElement('div');
  staleEl.className = 'pdraft-stale';
  staleEl.innerHTML = `<i></i><span>${esc(t('perception.staleNote'))}</span>`;
  face.appendChild(staleEl);

  const btnrow = document.createElement('div');
  btnrow.className = 'pdraft-actions';
  btnrow.innerHTML = `
    <button type="button" class="pdraft-btn-ghost" data-act="abandon">${esc(t('perception.abandon'))}</button>
    <div class="pdraft-actions-right">
      <button type="button" class="pdraft-btn-secondary" data-act="canvas">${esc(t('perception.openCanvas'))}</button>
      <button type="button" class="pdraft-btn-primary" data-act="send">${esc(t('perception.sendAsIs'))}</button>
    </div>`;
  face.appendChild(btnrow);

  const answer = (label) => answerAsk(targetSid, requestId, [label]);
  // 快照正文 doc（loadDraft 后填充；回执「收件人/附件数」口径来源）
  let loadedDoc = null;
  // checkJs：querySelector 产出 Element——按钮一次性窄化为 HTMLButtonElement。
  const asBtn = (el) => (el instanceof HTMLButtonElement ? el : null);
  // 一致性守则可见面（r2 §7.3 / r3 裁决 4）：画布一旦编辑（mtime > snapshotAt），
  // 「照此发送」停用 + stale 提示行——服务端 409 仍是兜底，停用是设计首层。
  const markStale = () => {
    staleEl.classList.add('show');
    if (sendBtn) sendBtn.disabled = true;
  };

  const sendBtn = asBtn(btnrow.querySelector('[data-act="send"]'));
  sendBtn?.addEventListener('click', async () => {
    sendBtn.disabled = true;
    const r = await api('POST', '/api/perception/mail/send', { draftId, snapshot: true });
    sendBtn.disabled = false;
    if (r.ok) { showReceipt(face, true, r.data, null, loadedDoc); answer(t('perception.answerSent')); }
    else if (r.status === 409) markStale();
    else showReceipt(face, false, null, authErrMsg(r, t('perception.sendFailed')));
  });
  btnrow.querySelector('[data-act="canvas"]')?.addEventListener('click', () => {
    openMailEditor(draftId);
  });
  const abandonBtn = asBtn(btnrow.querySelector('[data-act="abandon"]'));
  abandonBtn?.addEventListener('click', async () => {
    abandonBtn.disabled = true;
    await api('POST', `/api/perception/mail/drafts/${encodeURIComponent(draftId)}/abandon`, {});
    answer(t('perception.answerAbandoned'));
  });

  draftCardHandlers.set(draftId, (frame) => {
    if (frame.type === 'perception.draft.sent') {
      showReceipt(face, true, frame, null, loadedDoc);
      answer(t('perception.answerSent'));
    } else if (frame.type === 'perception.draft.updated') {
      if (frame.state === 'abandoned') answer(t('perception.answerAbandoned'));
      // 画布编辑落地帧：拉最新 stale 位——已编辑 ⇒ 照此发送停用 + 提示行（r2 §7.3）。
      else loadDraft(draftId).then(d => { if (d && d.stale) markStale(); });
    }
  });

  loadDraft(draftId).then(d => {
    if (!d) {
      const bodyEl = detailsEl.querySelector('.pdraft-body');
      if (bodyEl) bodyEl.textContent = t('perception.draftGone');
      if (previewEl) { previewEl.textContent = t('perception.draftGone'); previewEl.hidden = false; }
      disclosureBtn.hidden = true;
      btnrow.querySelectorAll('button').forEach(b => { b.disabled = true; });
      return;
    }
    loadedDoc = d.doc || null;
    fillSnapshot(face, d);
    if (d.stale) markStale();
  });
}

async function loadDraft(draftId) {
  const r = await api('GET', `/api/perception/mail/drafts/${encodeURIComponent(draftId)}`);
  if (r.ok && r.data) return r.data;
  return null;
}

function mailHtmlToSnippet(html) {
  const tpl = document.createElement('template');
  tpl.innerHTML = sanitizeMailHtml(html || '');
  return (tpl.content.textContent || '').replace(/\s+/g, ' ').trim();
}

function fillSnapshot(face, d) {
  const doc = d.doc || {};
  const setF = (f, v) => { const el = face.querySelector(`[data-f="${f}"]`); if (el) el.textContent = v || '—'; };
  setF('subject', doc.subject);
  setF('to', (doc.to || []).join('、'));
  const ccList = doc.cc || [];
  const ccRow = face.querySelector('[data-cc-row]');
  if (ccRow) {
    if (ccList.length) { ccRow.hidden = false; setF('cc', ccList.join('、')); }
    else ccRow.hidden = true;
  }
  const previewEl = face.querySelector('[data-f="preview"]');
  const snippet = mailHtmlToSnippet(doc.bodyHtml || '');
  if (previewEl) {
    previewEl.textContent = snippet;
    const expanded = face.querySelector('.pdraft-disclosure-btn')?.getAttribute('aria-expanded') === 'true';
    previewEl.hidden = expanded || !snippet;
  }
  const bodyEl = face.querySelector('.pdraft-body');
  if (bodyEl) {
    bodyEl.innerHTML = sanitizeMailHtml(doc.bodyHtml || '');
    const quote = doc.quoteHtml;
    if (quote) {
      const q = document.createElement('div');
      q.className = 'mail-quote';
      q.innerHTML = sanitizeMailHtml(quote);
      bodyEl.appendChild(q);
    }
  }
  const atts = doc.attachments || [];
  const attsWrap = face.querySelector('.pdraft-atts');
  if (attsWrap) {
    attsWrap.innerHTML = '';
    if (atts.length) {
      attsWrap.hidden = false;
      atts.forEach(a => {
        const chip = document.createElement('div');
        chip.className = 'pdraft-att';
        const name = String(a).split('/').pop() || String(a);
        chip.innerHTML = `<svg viewBox="0 0 16 16" aria-hidden="true"><path d="M11.5 4.5l-5.6 5.6a1.8 1.8 0 0 1-2.5-2.5l6.3-6.3a3 3 0 0 1 4.2 4.2L7.6 11.8a4.2 4.2 0 0 1-5.9-5.9L7.3.3"/></svg><span class="nm">${esc(name)}</span>`;
        attsWrap.appendChild(chip);
      });
    } else {
      attsWrap.hidden = true;
    }
  }
  const metaParts = [];
  if (ccList.length) metaParts.push(`${t('perception.cc')} ${ccList.length}`);
  if (atts.length) metaParts.push(`${t('perception.attachments')} ${atts.length}`);
  const metaEl = face.querySelector('.pdraft-disclosure-meta');
  if (metaEl) {
    metaEl.textContent = metaParts.join(' · ');
    metaEl.hidden = metaParts.length === 0;
  }
}

function showReceipt(face, ok, data, errMsg, doc) {
  let receipt = face.querySelector('.pdraft-receipt');
  if (!receipt) {
    receipt = document.createElement('div');
    face.appendChild(receipt);
  }
  receipt.className = 'pdraft-receipt ' + (ok ? 'ok' : 'bad');
  const time = data && data.sentAt ? new Date(data.sentAt).toLocaleString() : '';
  // r3 回执口径（作者裁决 4 引申）：时间 + 收件人数 + 附件数 + Message-ID——少字，
  // 详情在快照行与画布里，不重复。doc 缺席（帧先于草稿加载到达）时逐段省略。
  const parts = [t('perception.receiptSent')];
  if (time) parts.push(time);
  if (doc && Array.isArray(doc.to)) {
    const n = doc.to.length + ((doc.cc || []).length);
    if (n > 0) parts.push(`${t('perception.to')} ${n}`);
  }
  if (doc && Array.isArray(doc.attachments) && doc.attachments.length) {
    parts.push(`${t('perception.attachments')} ${doc.attachments.length}`);
  }
  if (data && data.messageId) parts.push(String(data.messageId).slice(0, 40));
  receipt.textContent = ok ? parts.join(' · ') : `${t('perception.receiptFail')}${errMsg ? ' · ' + errMsg : ''}`;
  // 终态只认成功：失败卡保留全部动作（重试=再点「照此发送」、放弃、画布）——
  // r2 §7.5「失败卡带 [重试] 与 [放弃并告知 agent]」，修前失败把按钮一并禁死。
  if (ok) {
    face.classList.add('resolved');
    const btnrow = face.querySelector('.pdraft-actions');
    if (btnrow) btnrow.querySelectorAll('button').forEach(b => { b.disabled = true; });
  }
}

/** 快照/引用 HTML 白化：剥 script/style/事件属性（卡面只读展示）。 */
function sanitizeMailHtml(html) {
  const tpl = document.createElement('template');
  tpl.innerHTML = String(html || '');
  tpl.content.querySelectorAll('script,style,link,iframe,object,embed').forEach(el => el.remove());
  tpl.content.querySelectorAll('*').forEach(el => {
    [...el.attributes].forEach(attr => {
      const name = attr.name.toLowerCase();
      if (name.startsWith('on') || (name === 'href' && /^\s*javascript:/i.test(attr.value))) el.removeAttribute(attr.name);
    });
  });
  return tpl.innerHTML;
}

// ═══════════════════ ④ Canvas 邮件编辑器 ═══════════════════

export async function openMailEditor(draftId, opts = {}) {
  const d = await loadDraft(draftId);
  if (!d || !d.doc) { window.__showToast?.(t('perception.draftGone'), 'error'); return; }
  const doc = d.doc;
  const tabId = 'perception-draft:' + draftId;
  const entry = openTab(tabId, t('perception.newMail'), { type: 'perception-draft' });
  if (!entry) return;
  const pane = entry.paneEl;
  pane.innerHTML = '';
  pane.classList.add('perception-draft-pane');
  pane.style.cssText += 'overflow-y:auto;position:relative;';

  const tools = document.createElement('div');
  tools.className = 'canvas-tools';
  tools.style.cssText = 'position:absolute;top:10px;right:14px;z-index:30;display:flex;align-items:center;gap:var(--ds-space-1h);padding:var(--ds-space-1) var(--ds-space-1h) var(--ds-space-1) var(--ds-space-inline-x);border-radius:var(--ds-radius-pill);background:var(--st-control-bg);border:1px solid var(--st-control-border);box-shadow:inset 0 1px 0 var(--st-control-highlight),inset 0 -1px 0 var(--st-control-underedge),0 1px 3px var(--st-control-glow),0 2px 8px var(--st-control-shadow)';
  tools.innerHTML = `
    <button class="pp-btn" data-t="abandon">${esc(t('perception.abandon'))}</button>
    <button class="pp-btn primary" data-t="send">${esc(t('perception.send'))}</button>`;
  pane.appendChild(tools);

  const wrap = document.createElement('div');
  wrap.className = 'mailcompose';
  wrap.style.paddingTop = '56px';
  pane.appendChild(wrap);

  // ── 收件人 chips ──
  wrap.appendChild(crow(t('perception.to'), toLine(doc.to || [], 'to')));
  const ccLine = toLine(doc.cc || [], 'cc');
  const ccRow = crow(t('perception.cc'), ccLine);
  ccRow.classList.add('cc-row');
  if ((doc.cc || []).length) ccRow.classList.add('show');
  const bccLine = toLine(doc.bcc || [], 'bcc');
  const bccRow = crow(t('perception.bcc'), bccLine);
  bccRow.classList.add('cc-row');
  if ((doc.bcc || []).length) bccRow.classList.add('show');
  const toRow = wrap.lastChild;
  const ccBtn = document.createElement('button');
  ccBtn.className = 'cc-toggle';
  ccBtn.textContent = t('perception.ccBcc');
  ccBtn.addEventListener('click', () => {
    ccRow.classList.toggle('show'); bccRow.classList.toggle('show');
  });
  toRow.appendChild(ccBtn);
  wrap.appendChild(ccRow);
  wrap.appendChild(bccRow);

  // ── 主题 ──
  const subRow = document.createElement('div');
  subRow.className = 'crow';
  subRow.innerHTML = `<span class="clabel"></span>`;
  const subInput = document.createElement('input');
  subInput.className = 'subject-input';
  subInput.value = doc.subject || '';
  subInput.placeholder = t('perception.subjectPh');
  const subVal = document.createElement('div');
  subVal.className = 'cval';
  subVal.appendChild(subInput);
  subRow.appendChild(subVal);
  subRow.querySelector('.clabel').textContent = t('perception.subject');
  wrap.appendChild(subRow);

  // ── 工具栏 ──
  const toolbar = document.createElement('div');
  toolbar.className = 'mail-toolbar';
  toolbar.innerHTML = `
    <button class="mt-btn" data-cmd="bold" title="${esc(t('perception.tbBold'))}"><span class="bi">B</span></button>
    <button class="mt-btn" data-cmd="italic" title="${esc(t('perception.tbItalic'))}"><span style="font-style:italic">I</span></button>
    <span class="mt-sep"></span>
    <button class="mt-btn" data-cmd="insertUnorderedList" title="${esc(t('perception.tbUl'))}"><svg viewBox="0 0 24 24"><path d="M9 6h12M9 12h12M9 18h12"/><circle cx="4" cy="6" r="1"/><circle cx="4" cy="12" r="1"/><circle cx="4" cy="18" r="1"/></svg></button>
    <button class="mt-btn" data-cmd="insertOrderedList" title="${esc(t('perception.tbOl'))}"><svg viewBox="0 0 24 24"><path d="M10 6h11M10 12h11M10 18h11"/><path d="M4 6h1v4M4 14h2v4H4v-2"/></svg></button>
    <button class="mt-btn" data-cmd="formatBlock" data-val="blockquote" title="${esc(t('perception.tbQuote'))}"><svg viewBox="0 0 24 24"><path d="M3 21c3-1 4-3 4-6V6h6v9H7c0 3-1 5-4 6zM14 21c3-1 4-3 4-6V6h6v9h-6c0 3-1 5-4 6z" transform="scale(.8) translate(3 1)"/></svg></button>
    <button class="mt-btn" data-cmd="link" title="${esc(t('perception.tbLink'))}"><svg viewBox="0 0 24 24"><path d="M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7l-1.7 1.7"/><path d="M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7l1.7-1.7"/></svg></button>`;
  wrap.appendChild(toolbar);

  // ── 引用上下文（只读）──
  if (doc.quoteHtml) {
    const quote = document.createElement('div');
    quote.className = 'mail-quote';
    quote.innerHTML = sanitizeMailHtml(doc.quoteHtml);
    wrap.appendChild(quote);
  }

  // ── 正文 ──
  const bodyEl = document.createElement('div');
  bodyEl.className = 'mail-body-edit';
  bodyEl.contentEditable = 'true';
  bodyEl.setAttribute('data-placeholder', t('perception.bodyPh'));
  bodyEl.innerHTML = sanitizeMailHtml(doc.bodyHtml || '');
  wrap.appendChild(bodyEl);

  // ── 附件（r3 裁决 4：chip 带 ×移除；在位性+大小来自 attachmentStats 面）──
  let attachments = (doc.attachments || []).slice();
  // path → { exists, sizeBytes }（旧引擎/降级形态缺字段 = 未知大小，不判缺失）。
  const attStats = {};
  (d.attachmentStats || []).forEach((s) => { attStats[s.path] = s; });
  const humanBytes = (n) => {
    if (!Number.isFinite(n) || n <= 0) return '';
    const units = ['B', 'KB', 'MB', 'GB'];
    let v = n, i = 0;
    while (v >= 1024 && i < units.length - 1) { v /= 1024; i += 1; }
    return `${v >= 100 ? Math.round(v) : v.toFixed(1).replace(/\.0$/, '')} ${units[i]}`;
  };
  const hasMissingAtt = () => attachments.some((a) => attStats[a] && attStats[a].exists === false);
  const attRow = document.createElement('div');
  attRow.className = 'att-row';
  const renderAtts = () => {
    attRow.innerHTML = '';
    attachments.forEach((a) => {
      const chip = document.createElement('span');
      chip.className = 'att-chip' + (attStats[a] && attStats[a].exists === false ? ' missing' : '');
      chip.title = attStats[a] && attStats[a].exists === false ? t('perception.attMissingNote') : String(a);
      chip.innerHTML = `<svg viewBox="0 0 24 24"><path d="M21.4 11.05l-9.19 9.19a6 6 0 0 1-8.49-8.49l9.19-9.19a4 4 0 0 1 5.66 5.66l-9.2 9.19a2 2 0 0 1-2.83-2.83l8.49-8.48"/></svg><span class="nm"></span><span class="sz"></span><button class="x" title="${esc(t('perception.removeAtt'))}">${nfIconHtml('delete', 12)}</button>`;
      chip.querySelector('.nm').textContent = String(a).split('/').pop();
      const sz = attStats[a] ? humanBytes(attStats[a].sizeBytes) : '';
      if (sz) chip.querySelector('.sz').textContent = sz;
      chip.querySelector('.x').addEventListener('click', () => {
        attachments = attachments.filter(x => x !== a);
        renderAtts();
        scheduleSave();
      });
      attRow.appendChild(chip);
    });
    // 路径不存在 → 发送禁用并标红（r2 §7.3）；全移除后自动解禁。
    const sendNode = tools.querySelector('[data-t="send"]');
    if (sendNode instanceof HTMLButtonElement) sendNode.disabled = hasMissingAtt();
  };
  renderAtts();
  wrap.appendChild(attRow);

  const note = document.createElement('div');
  note.className = 'mail-send-note';
  wrap.appendChild(note);

  // ── 行为：编辑 → 防抖保存（实时写盘语义）；工具栏命令 ──
  toolbar.querySelectorAll('.mt-btn').forEach(node => {
    if (!(node instanceof HTMLElement)) return; // dataset 窄化（contacts.js 同法）
    const btn = node;
    btn.addEventListener('mousedown', (e) => e.preventDefault());
    btn.addEventListener('click', () => {
      const cmd = btn.dataset.cmd;
      if (cmd === 'link') {
        const url = window.prompt(t('perception.linkPrompt'), 'https://');
        if (url) document.execCommand('createLink', false, url);
      } else if (cmd === 'formatBlock') {
        document.execCommand('formatBlock', false, btn.dataset.val || 'blockquote');
      } else {
        document.execCommand(cmd, false, null);
      }
      bodyEl.focus();
      scheduleSave();
    });
  });

  let saveTimer = null;
  function scheduleSave() {
    if (saveTimer) clearTimeout(saveTimer);
    saveTimer = setTimeout(saveDraftContent, 600);
  }
  subInput.addEventListener('input', scheduleSave);
  bodyEl.addEventListener('input', scheduleSave);

  async function serialize() {
    const tos = collectChips('to');
    const ccs = collectChips('cc');
    const bccs = collectChips('bcc');
    const subject = subInput.value.trim();
    let bodyHtml = bodyEl.innerHTML.trim();
    if (doc.quoteHtml) bodyHtml += '\n' + doc.quoteHtml.trim();
    const lines = ['---', 'draft: perception-mail-send', `to: ${tos.join(', ')}`];
    if (ccs.length) lines.push(`cc: ${ccs.join(', ')}`);
    if (bccs.length) lines.push(`bcc: ${bccs.join(', ')}`);
    lines.push(`subject: ${subject}`);
    attachments.forEach(a => lines.push(`attach: ${a}`));
    lines.push('---', '', bodyHtml, '');
    return lines.join('\n');
  }
  function collectChips(kind) {
    const line = kind === 'to' ? toLine0 : kind === 'cc' ? ccLine : bccLine;
    return [...line.querySelectorAll('.to-chip')].map(ch => ch.dataset.addr).filter(Boolean);
  }
  async function saveDraftContent() {
    const content = await serialize();
    await api('PUT', `/api/perception/mail/drafts/${encodeURIComponent(draftId)}`, { content });
    if (opts.onEdited) opts.onEdited();
  }

  // ── 发送 / 放弃 ──
  const toolBtn = (sel) => {
    const el = tools.querySelector(sel);
    return el instanceof HTMLButtonElement ? el : null;
  };
  const sendToolBtn = toolBtn('[data-t="send"]');
  sendToolBtn?.addEventListener('click', async () => {
    if (hasMissingAtt()) {
      note.className = 'mail-send-note show err';
      note.textContent = t('perception.attMissingNote');
      return;
    }
    sendToolBtn.disabled = true;
    if (saveTimer) { clearTimeout(saveTimer); await saveDraftContent(); }
    const r = await api('POST', '/api/perception/mail/send', { draftId, snapshot: false });
    sendToolBtn.disabled = hasMissingAtt(); // 失败可重试；缺失态仍禁发
    if (r.ok) {
      note.className = 'mail-send-note ok show';
      note.textContent = t('perception.receiptSent');
      if (opts.onSent) opts.onSent(r.data);
    } else {
      note.className = 'mail-send-note show ' + (r.status === 409 ? 'warn' : 'err');
      note.textContent = authErrMsg(r, t('perception.sendFailed'));
    }
  });
  tools.querySelector('[data-t="abandon"]').addEventListener('click', async () => {
    await api('POST', `/api/perception/mail/drafts/${encodeURIComponent(draftId)}/abandon`, {});
    note.className = 'mail-send-note warn show';
    note.textContent = t('perception.abandoned');
    if (opts.onAbandoned) opts.onAbandoned();
  });

  // sent 帧也路由到画布页（画布与卡片同时开着时状态一致）
  const prevHandler = draftCardHandlers.get(draftId);
  draftCardHandlers.set(draftId, (frame) => {
    if (prevHandler) prevHandler(frame);
    if (frame.type === 'perception.draft.sent') {
      note.className = 'mail-send-note ok show';
      note.textContent = t('perception.receiptSent');
    }
  });

  // ── chips 行构造 ──
  function crow(label, lineEl) {
    const row = document.createElement('div');
    row.className = 'crow';
    const lb = document.createElement('span');
    lb.className = 'clabel';
    lb.textContent = label;
    const valEl = document.createElement('div');
    valEl.className = 'cval';
    valEl.appendChild(lineEl);
    row.appendChild(lb); row.appendChild(valEl);
    return row;
  }
  function toLine(addrs, kind) {
    const line = document.createElement('div');
    line.className = 'to-line';
    addrs.forEach(a => line.appendChild(toChip(a)));
    const input = document.createElement('input');
    input.className = 'to-input';
    input.placeholder = kind === 'to' ? t('perception.toPh') : t('perception.addrPh');
    input.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' || e.key === ',') {
        e.preventDefault();
        const v = input.value.trim();
        if (v && /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(v)) { line.insertBefore(toChip(v), input); input.value = ''; scheduleSave(); }
        else if (v) input.classList.add('bad');
      } else if (e.key === 'Backspace' && !input.value) {
        const chips = line.querySelectorAll('.to-chip');
        if (chips.length) { chips[chips.length - 1].remove(); scheduleSave(); }
      }
    });
    input.addEventListener('blur', () => {
      const v = input.value.trim();
      if (v && /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(v)) { line.insertBefore(toChip(v), input); input.value = ''; scheduleSave(); }
    });
    input.addEventListener('input', () => input.classList.remove('bad'));
    line.appendChild(input);
    return line;
  }
  let toLine0 = null; // set below after construction
  function toChip(addr) {
    const chip = document.createElement('span');
    chip.className = 'to-chip';
    chip.dataset.addr = addr;
    const txt = document.createElement('span');
    txt.textContent = addr;
    const x = document.createElement('button');
    x.className = 'x';
    x.setAttribute('aria-label', t('perception.removeAddr'));
    x.innerHTML = nfIconHtml('delete', 12);
    x.addEventListener('click', () => { chip.remove(); scheduleSave(); });
    chip.appendChild(txt); chip.appendChild(x);
    return chip;
  }
  // bind toLine0 (the 'to' line) for collectChips
  toLine0 = wrap.querySelector('.to-line');
  // register canvas-side handler cleanup on tab close
  // (draftCardHandlers entry overwritten above intentionally)
  return tabId;
}
