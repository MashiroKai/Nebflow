// flowAgentPopup.js — Mini session viewer for flow agents.
//
// Each flow agent session gets a ChatView instance that renders exactly
// like the main chat window. When the user clicks an agent pill, the
// pre-rendered DOM is moved into the popup modal — so all history and
// streaming output is preserved.
//
// The popup uses the .fullscreen variant: mounted on document.body and
// centered in the viewport (same style as the Delegate popup). It is NOT
// draggable — position is always centered.

import { ChatView, setActiveView, activeView, chatViews } from './chatView.js';
import { sendTrackedGetHistory, matchHistoryResponse } from './chat/historyPagination.js';
import { sendWs, onMessage, setFlowStepInterceptor, setTeamMetaApplier } from './ws.js';
import { restoreFromBackendHistory } from './persistence.js';
import { authHeaders } from './flowHelpers.js';
import state from './state.js';
// Nebula 退役批（作者令 2026-11-01）：浮窗标题的 agent 名走单一显示名读点。
import { agentDisplayName } from './rootName.js';
import { key } from './branding.js';
import { t } from './i18n.js';
import { buildManageBar, bindManageActions, syncManageControls } from './managePanel.js';
import { isErrorReason, errorTileText, errorIcon } from './errorRecovery.js';
import { truncateMiddle, shouldFollowBottom, initScrollFollow, statusIcon } from './utils.js';
import { nfIconHtml } from './iconButtons.js';
import { cleanupCardIframes } from './cardRegistry.js';
// 弹窗退场批（作者令 2026-10-31②）：手机层查看器铺满屏 + 左上返回（桌面零变化）。
import { mobileSheetBack, isMobileLayer } from './mobile/popSheet.js';

// ── Per-agent state ───────────────────────────────────────
// nodeSessionId → { view: ChatView, container: div, meta: {}, historyLoaded: bool }
const stepViews = new Map();
let currentStepId = null;
let popupOverlay = null;
let popupResizeObs = null;

// ── CSS ───────────────────────────────────────────────────
const POPUP_CSS = `<style id="flow-agent-popup-css">
/* Overlay fills the flow card (position:absolute inside .team-card).
   No background dim — the modal's own glass effect is enough. */
.flow-agent-overlay {
  position: absolute; top: 0; left: 0; right: 0; bottom: 0;
  display: flex; align-items: center; justify-content: center;
  z-index: 50;
  pointer-events: auto;
}

/* Modal — fixed-position, always centered in the viewport. Not draggable. */
.flow-agent-modal {
  position: absolute;
  left: 50%; top: 50%;
  transform: translate(-50%, -50%);
  width: calc(100% - 48px);
  height: calc(100% - 48px);
  max-width: 100%; max-height: 100%;
  display: flex; flex-direction: column;
  background: var(--ds-surface);
  /* 电脑端实底不透明（desktop-solid-panels-20261208）：零透底，保证正文绝对清晰。 */
  border: 1px solid var(--glass-border);
  border-radius: var(--ds-radius-shell);
  overflow: hidden;
  /* 全站一套毛玻璃（sapphire.css --frost-shadow 单源；design-system 的
     --ds-shadow-panel 即其别名）：亮/暗双档由 token 自身解析——本面不再各画
     一套三元投影（panel-ia 批 · 面板族弹窗统一收编，暗档逐字同值，亮档底影
     收进「唯一投影」口径）。 */
  box-shadow: var(--ds-shadow-panel);
}

/* Header — matches #header glassmorphism + sapphire refraction line.
   ── panel-ia 批（2026-11-03 · 竖排字实拍 784832362646666_IMG_1707.jpg）────────
   症状：卡片标题「文字卡模板升级」逐字竖排（一字一行）。根因 = **flex 压缩**，
   不是 writing-mode / 逐字 span：旧头是一行 display:flex 且三个文本槽都可自由
   收缩，长任务全文（.flow-agent-subtitle）与长模型串（.flow-agent-model）同场时，
   主名槽被压到 min-content —— CJK 允许任意两字间断行 ⇒ 压缩终点就是「一列一个字」。
   修法写成机制契约（不是一次性补丁）：
     · .flow-agent-name 不参与收缩（flex:0 0 auto）+ 单行（nowrap）+ 自身截断
       （max-width 46% / ellipsis）—— 无论邻居多长都不会再退回竖排；
     · 长文本槽（subtitle / model）单行截断（nowrap + min-width:0 + ellipsis），
       不再靠多行换行撑高头部（原形态在窄屏把头部撑到 5 行，视觉噪音主源之一）；
     · 间距/字阶/圆角一律取 --ds-* 槽（design-system.css 单源）。
   回归断言：evidence/panel-ia/verify-panel-ia.mjs U1/U2/U4（U4 = 真实几何探针：
   390px 窄容器 + 长任务全文，量 .flow-agent-name 的宽高比与行数）。 */
.flow-agent-header {
  display: flex; align-items: center; gap: var(--ds-space-2);
  padding: var(--ds-space-2) var(--ds-space-4);
  border-bottom: var(--ds-border-width) solid var(--glass-border);
  flex-shrink: 0;
  position: relative;
  user-select: none;
}
.flow-agent-header::before {
  content: '';
  position: absolute;
  top: 0; left: 10%; right: 10%;
  height: 1px;
  background: linear-gradient(90deg,
    transparent 10%,
    var(--sapphire-refraction) 50%,
    transparent 90%);
  pointer-events: none;
  z-index: 1;
}
.flow-agent-name {
  flex: 0 0 auto;
  max-width: 46%;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: var(--ds-font-ui);
  font-size: var(--ds-fs-body);
  font-weight: var(--ds-fw-title);
  line-height: var(--ds-lh-title);
  color: var(--ds-text);
}
.flow-agent-subtitle {
  flex: 1 1 auto;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: var(--ds-font-ui);
  font-size: var(--ds-fs-meta);
  line-height: var(--ds-lh-title);
  color: var(--ds-text-muted);
  margin-right: auto; margin-left: 0;
}
/* 模型徽标槽：单行、可收缩、自身截断（长 provider/model 串不再撑行/挤邻居）。 */
.flow-agent-model {
  flex: 0 1 auto;
  min-width: 0;
  max-width: 42%;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: var(--ds-font-ui);
  font-size: var(--ds-fs-meta);
  line-height: var(--ds-lh-title);
  color: var(--ds-text-muted);
  text-align: right;
}
.flow-agent-model .flow-agent-subtitle,
.flow-agent-model .flow-agent-model-badge { margin: 0; min-width: 0; }
/* 弹窗头部用量环样式已随 2026-10-23 上下文用量显示退役批删除。 */
/* 关闭键（两个弹窗共用：flowAgentPopup 的 ✕ 是纯点击件，bgAgentPopup 的是
   <button>——下拉收编批 2026-11-07 键盘可达口径）。两条底线在这里一次写清：
   ① 元素复位（button 的 UA 边框/底色/字族不外泄成「第二套按钮脸」）；
   ② 键盘可见焦点环（--ds-focus-ring 单源，Tab 到必须看得见）。 */
.flow-agent-close { z-index: 10; }
/* Code copy buttons inside popup: shift left to avoid overlapping close button */
.flow-agent-modal .code-copy-btn { right: 40px; }

/* Chat area — no custom overrides; inherits chat.css bubble/tool-card styles.
   Matches #chat layout: flex column + overscroll-behavior.
   Bottom padding ≥12px: visual gap above the glass input bar (popup-input-polish §I). */
.flow-agent-chat {
  flex: 1; overflow-y: auto;
  padding: var(--ds-space-3) var(--ds-space-4) var(--ds-space-3);
  display: flex; flex-direction: column;
  overscroll-behavior: contain;
  scrollbar-color: var(--color-frame-border) transparent;
}

/* Footer status bar — matches #input-bar glassmorphism + sapphire refraction */
.flow-agent-footer {
  flex-shrink: 0;
  display: flex; align-items: center; gap: var(--ds-space-2);
  padding: var(--ds-space-2) var(--ds-space-4);
  border-top: 1px solid var(--glass-border);
  position: relative;
  /* 2026-08-24 frozen-input spec §4: 300ms material transition */
  transition: background 0.3s cubic-bezier(0.4, 0, 0.2, 1),
    border-color 0.3s cubic-bezier(0.4, 0, 0.2, 1),
    box-shadow 0.3s cubic-bezier(0.4, 0, 0.2, 1);
}
.flow-agent-footer::before {
  content: '';
  position: absolute;
  top: 0; left: 10%; right: 10%;
  height: 1px;
  background: linear-gradient(90deg,
    transparent 10%,
    var(--sapphire-refraction) 50%,
    transparent 90%);
  pointer-events: none;
  z-index: 1;
}
.flow-agent-footer .fa-status-dot {
  width: 7px; height: 7px; border-radius: 50%;
  background: var(--color-text-muted); opacity: 0.5; flex-shrink: 0;
}
.flow-agent-footer.running .fa-status-dot,
.flow-agent-footer.responding .fa-status-dot {
  background: var(--color-primary); opacity: 1;
  animation: fa-pulse 1.4s ease-in-out infinite;
}
.flow-agent-footer.done .fa-status-dot {
  background: var(--color-success); opacity: 1;
}
.flow-agent-footer.failed .fa-status-dot {
  background: var(--color-error); opacity: 1;
}
/* Frozen (work-schedule park, freeze-spec §3.2): sapphire dot + tint,
   sapphire task text — distinct from running (pulse green) / done (green) */
/* 2026-08-24 frozen-input spec §5.3: the footer container itself takes the
   ice-blue material. 极简批（2026-10-29 作者令「错误态/冻结态要极简」）：
   12px 外发光与状态点 3px 光环退役——色相（底/描边/点/字）即状态，不再叠
   光晕。Zero new tokens: sapphire/amber alpha variants only. */
.flow-agent-footer.frozen {
  background: rgb(var(--sapphire) / 0.08);
  border-top-color: rgb(var(--sapphire) / 0.30);
}
/* Error-recovery frozen tile (frozen-error-recovery plan UI-7): amber tint +
   amber dot — distinct from the sapphire schedule park. Applied as a modifier
   alongside .frozen when the agentFrozen reason is error-family. */
.flow-agent-footer.frozen.error {
  background: rgb(var(--amber) / 0.09);
  border-top-color: rgb(var(--amber) / 0.34);
}
@media (prefers-color-scheme: dark) {
  .flow-agent-footer.frozen {
    background: rgb(var(--sapphire) / 0.12);
    border-top-color: rgb(var(--sapphire) / 0.35);
  }
  .flow-agent-footer.frozen.error {
    background: rgb(var(--amber) / 0.14);
    border-top-color: rgb(var(--amber) / 0.40);
  }
}
@media (prefers-reduced-motion: reduce) {
  .flow-agent-footer { transition-duration: 0.01s !important; }
}
.flow-agent-footer.frozen .fa-status-dot {
  background: rgb(var(--sapphire)); opacity: 1;
  animation: none;
}
.flow-agent-footer.frozen .fa-task {
  color: rgb(var(--sapphire));
}
.flow-agent-footer.frozen.error .fa-status-dot {
  background: rgb(var(--amber)); opacity: 1;
}
.flow-agent-footer.frozen.error .fa-task {
  color: rgb(var(--amber));
}
.flow-agent-footer .fa-task .error-icon {
  width: 13px;
  height: 13px;
  color: rgb(var(--amber));
  vertical-align: -2px;
  margin-right: var(--ds-space-1);
  flex-shrink: 0;
}
.flow-agent-footer .fa-task .fa-task-text {
  font-weight: 500;
  vertical-align: middle;
}
@media (prefers-reduced-motion: reduce) {
  .flow-agent-footer .fa-task .error-icon { animation: none; }
}
/* #343 phase granularity: thinking = sapphire pulse, tool = amber pulse */
.flow-agent-footer.thinking .fa-status-dot {
  background: rgb(var(--sapphire)); opacity: 1;
  animation: fa-pulse 1.4s ease-in-out infinite;
}
.flow-agent-footer.tool .fa-status-dot {
  background: var(--status-warn-icon); opacity: 1;
  animation: fa-pulse 0.9s ease-in-out infinite;
}
/* 2026-09-03 toolline truncate fix: the phase line carries "Using tool: …"
   with an unbounded backend label. It must shrink like .fa-task (min-width:0
   + nowrap/ellipsis) instead of flex-shrink:0 — otherwise a long label
   pushes the right-side manage cluster (uptime/retries/buttons) past the
   modal's clipped edge. Hover tooltip shows the FULL label (set in JS). */
.flow-agent-footer .fa-phase {
  font: 500 var(--ds-fs-meta) -apple-system, BlinkMacSystemFont, sans-serif;
  color: var(--color-text-muted);
  margin-left: var(--ds-space-half);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
@keyframes fa-pulse { 0%,100% { opacity: 1; } 50% { opacity: 0.35; } }
.flow-agent-footer .fa-task {
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  font: 500 var(--ds-fs-meta) -apple-system, BlinkMacSystemFont, sans-serif;
  color: var(--color-text-muted);
}

/* ── Management cluster (2026-08-22 user ruling: sub-agent window = manage
   surface). Right-aligned in the footer; buttons reuse .glass-control
   material at 28px, stop tinted with the existing error token, retry with
   sapphire. Read-only kinds grey out instead of hiding (permission matrix). */
.flow-agent-footer .fa-manage {
  margin-left: auto;
  display: flex; align-items: center; gap: var(--ds-space-2);
  flex-shrink: 0;
  min-height: var(--set-btn-h);
}
/* 🔴 按钮形态统一批（2026-11-18 作者逐字：「包括后台智能体的恢复按钮也是」）——
   本块**几何整件上交设置页动作族**：两枚钮的标记挂 .cfg-btn.set-btn（配色 +
   几何令牌 --set-btn-h / --set-btn-pad-x / --ds-radius-pill / --ds-fs-btn），
   这里只留「页脚这一行的落位 + 图标档」。修前是自写的 28px × 28px / 50%（写死在
   本注入串里，与手机层 mobileLayer.css 的 --ds-hit-row 方钮 = 两处像素真相，
   桌面圆钮 / 手机方钮、28 与 44 两档并存）——那正是作者实拍里「不统一的按钮」。
   判据：scripts/check-settings-button-uniform.mjs（按钮规则禁字面量几何，只认令牌）。
   图标本体走 --set-icon-size（与设置页图标位同源）。 */
.flow-agent-footer .fa-mgmt-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: background var(--dur-2) ease, border-color var(--dur-2) ease, opacity var(--dur-2) ease;
}
/* 色调：.cfg-btn:not(.cfg-btn-primary)（sapphire.css，后面加载）会在同特异度平局里
   胜出 ⇒ 本行加一个类型选择器 button（(0,2,1) > (0,2,0)）保住危险/蓝两档 tint。 */
.flow-agent-footer button.fa-mgmt-stop { color: var(--ds-danger-icon); }
.flow-agent-footer button.fa-mgmt-retry { color: rgb(var(--sapphire)); }
.flow-agent-footer .fa-mgmt-btn svg {
  width: var(--set-icon-size);
  height: var(--set-icon-size);
  stroke-width: 2.5;
}
.flow-agent-footer .fa-mgmt-btn.readonly {
  opacity: 0.35;
  cursor: not-allowed;
}
.flow-agent-footer .fa-retries {
  font: 500 var(--ds-fs-meta) -apple-system, BlinkMacSystemFont, sans-serif;
  font-variant-numeric: tabular-nums;
  color: var(--status-warn-icon);
}
.flow-agent-footer .fa-uptime {
  font: 400 var(--ds-fs-meta) -apple-system, BlinkMacSystemFont, sans-serif;
  font-variant-numeric: tabular-nums;
  color: var(--color-text-muted);
}
/* Stuck (盘点 #14 / #13，S2 同构)：静态红描边环点（去脉冲 alarm 动效）＋
   任务词转中性字，语义红由词前 timer-off 图标（.st-ic token）承载。 */
.flow-agent-footer.stuck .fa-status-dot {
  background: transparent; opacity: 1;
  border: 1.5px solid var(--status-error-icon);
  animation: none;
}
.flow-agent-footer.stuck .fa-task { color: var(--status-word); }
.flow-agent-footer .fa-task .st-ic { width: 11px; height: 11px; margin-right: var(--ds-space-1); vertical-align: -1px; }
/* Stopped (user-intent interrupt): muted dot, no alarm. */
.flow-agent-footer.stopped .fa-status-dot {
  background: var(--color-text-muted); opacity: 0.7;
}

/* Hidden containers for background rendering */
.flow-agent-hidden {
  position: absolute;
  width: 0; height: 0; overflow: hidden;
  opacity: 0; pointer-events: none;
  left: -9999px;
}

/* Fullscreen variant — mounted on document.body, centered in the viewport.
   No dimming backdrop and no blur: the modal floats directly above the UI.
   Opening animation removed 2026-09-19 (author defect report): the 0.2s
   VIEWPORT-WIDE overlay opacity fade read as a "two-stage" opening (a whole
   screen of blurred glass lighting up, then a small card). The panel now
   appears at its terminal state on the very first frame. Geometry untouched;
   other panels' animations untouched. */
.flow-agent-overlay.fullscreen {
  position: fixed; top: 0; left: 0; right: 0; bottom: 0;
  z-index: 1000;
}
.flow-agent-overlay.fullscreen .flow-agent-modal {
  position: relative;
  left: auto; top: auto;
  transform: none;
  width: 90%; max-width: 720px;
  height: 80vh; max-height: 85vh;
  margin: 6vh auto;
}

/* Input-area CSS removed 2026-08-22 (user ruling: sub-agent windows are
   management surfaces — no message input bar). Management cluster styles
   live above (fa-manage / fa-mgmt-btn / stuck). */

</style>`;

if (!document.getElementById('flow-agent-popup-css')) {
  document.head.insertAdjacentHTML('beforeend', POPUP_CSS);
}

// ── Hidden container for background rendering ─────────────
let hiddenRoot = null;
function getHiddenRoot() {
  if (!hiddenRoot) {
    hiddenRoot = document.createElement('div');
    hiddenRoot.className = 'flow-agent-hidden';
    document.body.appendChild(hiddenRoot);
  }
  return hiddenRoot;
}

// ── Resolve a DAG node's real session id ──────────────────
// Flow node sessions are spawned as `dag-<flow[:10]>-<nodeId>-<millis6>`
// (FlowDagExecutor). Every node click site historically passed NO session id
// (or the instanceId), so the popup opened on a synthetic "flow/node" key —
// no getHistory, no live routing, an empty window (372-1 "消息不可见").
// Resolution: live stepViews first (this app session's node events), then a
// REST disk scan (sessions survive page reloads and flow completion).

/** True when id is a dag session for exactly this flowName + nodeId. */
function isDagSessionOf(id, flowName, nodeId) {
  const prefix = `dag-${String(flowName).slice(0, 10)}-${nodeId}-`;
  return id.startsWith(prefix) && /^\d{6}$/.test(id.slice(prefix.length));
}

/** Resolve the newest session id for a flow node, or null when the node has
 *  never run (pending) within reach of live state or disk history. */
export async function resolveFlowNodeSession(flowName, nodeId) {
  // Live: stepViews were keyed by real node session ids as node events
  // arrived; prefer the most recently started attempt (restarts re-run a node
  // under a fresh millis suffix).
  let best = null;
  for (const [sid, entry] of stepViews) {
    if (!isDagSessionOf(sid, flowName, nodeId)) continue;
    if (!best || (entry.meta.startedAt || 0) > (best.startedAt || 0)) best = { sid, startedAt: entry.meta.startedAt || 0 };
  }
  if (best) return best.sid;
  // REST fallback: includeUnindexed scans .ui.json files on disk (dag-*
  // sessions never enter the session index), sorted by -updatedAt — the first
  // match is the latest run. `includeBgAgents=1` 会话搜索范围收窄批 2026-11-01：
  // includeUnindexed 的缺省形态已收窄到**主会话**（搜索面用）；本弹窗要看的是
  // dag- 后台族自己的会话 ⇒ 显式取全量（同端点另一档，非前端过滤）。
  try {
    const resp = await fetch('/api/sessions?includeUnindexed=1&includeBgAgents=1', { headers: authHeaders() });
    if (resp.ok) {
      const data = await resp.json();
      const hit = (data.sessions || []).find(s => isDagSessionOf(s.id || '', flowName, nodeId));
      if (hit) return hit.id;
    }
  } catch { /* non-critical */ }
  return null;
}

// ── Ensure a ChatView exists for a nodeSessionId ──────────

function ensureStepView(sessionId) {
  if (stepViews.has(sessionId)) return stepViews.get(sessionId);

  // Create hidden DOM container — this is the "chat" area for this agent
  const container = document.createElement('div');
  container.className = 'flow-agent-chat';
  getHiddenRoot().appendChild(container);

  // Create ChatView with a fakeDom pointing to this container.
  // ChatView is the same class used by the main chat window.
  const fakeDom = {
    chat: container,
    input: null, sendBtn: null, stopBtn: null, attachBtn: null,
    attPreview: null, slashDropdown: null, queueBar: null,
    voiceBtn: null, voiceOverlay: null, voiceText: null,
    bgIndicatorEl: null, bgCountEl: null,
    bgDropdownEl: null, bgDropdownListEl: null,
    bgagentIndicatorEl: null, bgagentDropdownEl: null, bgagentDropdownListEl: null,
    sessionNameEl: null,
  };
  const view = new ChatView('flow-' + sessionId, fakeDom);
  view.mounted = true;
  view.sessionId = sessionId;
  // Hidden until the popup opens — ws.js gates DOM rendering while false.
  view.visible = false;
  // Register in the global view registry so findViewBySessionId() can route
  // live events here even while hidden (streamDispatchView then marks
  // dirtyWhileHidden → reopen forces a history refresh). This is what makes
  // the team branch (ws.js "team-" prefix) reach an open team popup at all.
  chatViews[view.id] = view;

  const entry = { view, container, meta: { agentName: '', task: '', status: '' }, historyLoaded: false };
  stepViews.set(sessionId, entry);
  enforceStepViewCap();
  return entry;
}

// ── Reset card widths so they re-flow to match the new container width ──
function resetCardWidths(container) {
  const wraps = container.querySelectorAll('.html-card-wrap');
  wraps.forEach(w => { w.style.width = ''; });
}

// ── Open popup ────────────────────────────────────────────

export function openStepPopup(stepId, nodeLabel, agentName, flowName, nodeSessionId, kindHint) {
  closeStepPopup();
  currentStepId = nodeSessionId || stepId;

  // Ensure view exists (in case no events arrived yet)
  const entry = ensureStepView(currentStepId);
  entry.view.visible = true;
  // Permission matrix source: caller knows the attribution (team tile = Team,
  // DAG node = Flow); snapshot kind from activeAgents may refine later.
  entry.meta.kind = kindHint || 'Flow';

  // Events were skipped while hidden → DOM is stale or empty. Force a full
  // refresh from backend history (same pipeline as first open) and seed
  // in-flight stream text so the current turn's tail renders live.
  if (entry.view.dirtyWhileHidden) {
    entry.view.dirtyWhileHidden = false;
    entry.view.resetStream();
    entry.container.innerHTML = '';
    entry.historyLoaded = false;
    const sid = entry.view.sessionId;
    if (state.sessionTexts[sid]) entry.view.stream.aiText = state.sessionTexts[sid];
    if (state.sessionThinkingBuffers[sid]) entry.view.stream.thinkingText = state.sessionThinkingBuffers[sid];
  }

  popupOverlay = document.createElement('div');
  popupOverlay.className = 'flow-agent-overlay fullscreen';
  lastModelBadgeHtml = null; // fresh badge element — force first render on open

  // Mount on document.body — the popup is always viewport-centered (same as
  // the Delegate popup). Mounting inside the flow pane would let renderAll's
  // scroll rebuild destroy an open popup; mounting on .team-card would drag
  // it with the scroll.
  const mountEl = document.body;

  popupOverlay.innerHTML = `
    <div class="flow-agent-modal">
      <div class="flow-agent-header">
        ${isMobileLayer() ? '' : `<button type="button" class="flow-agent-close ui-close-btn nf-glass" id="flow-agent-close" aria-label="${esc(t('modal.close'))}" title="${esc(t('modal.close'))}">${nfIconHtml('delete', 12)}</button>`}
        <span class="flow-agent-name">${esc(agentDisplayName(agentName || entry.meta.agentName || ''))}</span>
        <span class="flow-agent-subtitle">${esc(flowName || '')}</span>
        <span class="flow-agent-model" id="flow-agent-model"></span>
      </div>
      <div class="flow-agent-footer" id="flow-agent-footer">
        <span class="fa-status-dot"></span>
        <span class="fa-task">${esc(entry.meta.task || 'Session')}</span>
        <span class="fa-phase" style="display:none"></span>
        <span class="fa-manage-slot"></span>
      </div>
    </div>
  `;
  // 3(d) 按钮去重（panel-language 批 2026-11-06）：头部 ✕ 建不建由上一行模板内联
  // 守卫分档 —— 手机层返回键在（下方 mobileSheetBack 注入 .mfs-back）⇒ ✕ 不建
  // （作者令「已经有返回键了，就不要再放叉号键（X）」）；桌面层无返回键 ⇒ ✕ 保留。
  // 模板每次 open 重建 ⇒ 守卫逐次评估。🔴 判定单源 = popSheet.isMobileLayer（禁自写
  // body.classList），守卫与 ✕ 同行相邻（机检 P2 = scripts/check-panel-unify.mjs）。

  // Async-fetch agent model info for header badge
  if (agentName) {
    fetchAgentModelBadge(agentName);
  }

  mountEl.appendChild(popupOverlay);
  const capsuleTitle = agentDisplayName(agentName || entry.meta.agentName || '') || flowName || 'SubAgent';
  mobileSheetBack(popupOverlay, closeStepPopup, { title: capsuleTitle });

  // Move the pre-rendered container from hidden root into the modal,
  // inserting it BEFORE the footer so the layout is header / chat / footer.
  const modal = popupOverlay.querySelector('.flow-agent-modal');
  const footer = popupOverlay.querySelector('#flow-agent-footer');
  modal.insertBefore(entry.container, footer);
  entry.footerEl = footer;

  // Management panel (2026-08-22 ruling): no input bar — stop/retry + state.
  const v = entry.view;
  const bar = buildManageBar();
  footer.querySelector('.fa-manage-slot').replaceWith(bar.root);
  entry.manageBar = bar;
  bindManageActions(bar, () => currentStepId, () => ({
    // 人工取消确认批（作者令 2026-11-28）：目标名称口径与标题行一致
    // （agentName → meta.agentName → nodeLabel），状态取同一 meta。
    name: agentName || entry.meta.agentName || nodeLabel || entry.meta.task || '',
    status: entry.meta.status || '',
  }));
  import('./utils.js').then(({ createIconsIn }) => { createIconsIn(bar.root); });

  // Sync footer with any meta captured before opening
  updateFooterStatus(entry);

  popupOverlay.addEventListener('click', (e) => {
    if (e.target === popupOverlay || (/** @type {Element} */ (e.target)).id === 'flow-agent-close') closeStepPopup();
  });

  // Auto-scroll / follow-intent latch. B4 (2026-10-04): the follow decision is
  // delegated to initScrollFollow's registry below, where this view's chat
  // element is also what the ↓ N pill measures (`fakeDom.chat === container`,
  // ensureStepView). openStepPopup() runs on every open, so it must NOT install
  // a listener of its own — a duplicate listener would put two geometry probes
  // back on every scroll event (the B4 defect: 6 forced reads/event).

  // Per-view scroll-follow machinery: row counting + "↓ N new messages" pill
  // are per ChatView (view.stream.scrollPill) — never a global singleton.
  initScrollFollow(entry.view);

  // Scroll to bottom on open + set initial snapped state
  requestAnimationFrame(() => {
    entry.container.scrollTop = entry.container.scrollHeight;
  });
  entry.view.stream.scrollSnapped = true;

  // Observe modal size changes
  popupResizeObs = new ResizeObserver(() => {
    resetCardWidths(entry.container);
  });
  popupResizeObs.observe(modal);

  // Load session history from backend via WS getHistory (same as main chat).
  // Flow/team sessions are real sessions persisted live on disk, so always
  // re-pull on open — cheap (disk read, 100-msg cap) and guarantees fresh
  // content even if events streamed in while the popup was closed or the
  // same session was shown in the main window meanwhile.
  if (nodeSessionId) {
    entry.historyLoaded = true;
    setActiveView(entry.view);
    entry.view.pagination.pendingInitialLoad = true;
    sendTrackedGetHistory(entry.view, nodeSessionId, { limit: 40, maxBytes: 128 * 1024 });
  }
}

// ── Model badge (context usage ring retired 2026-10-23) ──

// #308 actual-model display: the header badge shows the model this agent
// ACTUALLY used on its last LLM round (live from state.sessionModelInfo),
// falling back to the backend health-resolved candidate (cfg.current), then
// to the configured preferred. Never show "preferred" as if it were live.
let popupModelCfg = null;      // last fetched /api/agents/:name/model response
let lastModelBadgeHtml = null; // value-change guard — keep DOM stable

function modelBadgeHtml(current, preferred) {
  if (!current) return '';
  const isFallback = !!(preferred && current !== preferred);
  return isFallback
    ? `<span class="flow-agent-model-badge">${esc(current)}</span>`
    : `<span class="flow-agent-subtitle">${esc(current)}</span>`;
}

function renderModelBadge() {
  const el = popupOverlay?.querySelector('#flow-agent-model');
  if (!el) return;
  const live = currentStepId ? state.sessionModelInfo[currentStepId]?.model : null;
  const cfg = popupModelCfg || {};
  const current = live || cfg.current || cfg.preferred || '';
  const html = modelBadgeHtml(current, cfg.preferred);
  if (html === lastModelBadgeHtml) return; // unchanged — no DOM write
  lastModelBadgeHtml = html;
  el.innerHTML = html;
}

/** Fetch agent model config and render a badge in the popup header. */
async function fetchAgentModelBadge(agentName) {
  try {
    const token = localStorage.getItem(key('token')) || '';
    const headers = token ? { Authorization: `Bearer ${token}` } : {};
    const resp = await fetch(`/api/agents/${encodeURIComponent(agentName)}/model`, { headers });
    if (!resp.ok) return;
    popupModelCfg = await resp.json();
    renderModelBadge();
  } catch (e) { /* non-critical */ }
}

// Update the popup model badge when model info arrives for any session.
// (弹窗头部用量环已随 2026-10-23 上下文用量显示退役批删除 ——
// 防复活钉：tests/remove-context-usage.spec.mjs。)
onMessage('usageUpdate', () => { if (popupOverlay) renderModelBadge(); });
onMessage('done', () => { if (popupOverlay) renderModelBadge(); });

export function closeStepPopup() {
  if (!popupOverlay) return;
  if (currentStepId) {
    const entry = stepViews.get(currentStepId);
    if (entry) {
      entry.view.visible = false; // hidden — ws.js gates DOM rendering again
      getHiddenRoot().appendChild(entry.container);
      entry.footerEl = null;
      // Finished agents don't need their DOM kept around — schedule cleanup.
      if (entry.meta.status === 'done') scheduleStepViewRemoval(currentStepId);
    }
  }
  if (popupResizeObs) {
    popupResizeObs.disconnect();
    popupResizeObs = null;
  }
  popupOverlay.remove();
  popupOverlay = null;
  currentStepId = null;
}

// ── View cleanup (memory) ────────────────────────────────
// Without this, every flow agent's hidden container lived forever — 10
// finished agents ≈ 50-500MB of detached DOM. Views are destroyed a few
// seconds after the agent finishes (user can still reopen from history),
// and a simple LRU cap prevents long-session accumulation.
const STEP_VIEW_TTL_MS = 8000;
const STEP_VIEW_LRU_CAP = 20;
const removalTimers = new Map();

export function removeStepView(sessionId) {
  const entry = stepViews.get(sessionId);
  if (entry) {
    if (removalTimers.has(sessionId)) {
      clearTimeout(removalTimers.get(sessionId));
      removalTimers.delete(sessionId);
    }
    delete chatViews[entry.view.id];
    // Release card iframe observers/browsing contexts BEFORE the container
    // detaches (D1, mem-diag 20260907 — same contract as P0-1 chat paths).
    cleanupCardIframes(entry.container);
    entry.container.remove();
    stepViews.delete(sessionId);
  }
}

function scheduleStepViewRemoval(sessionId) {
  if (removalTimers.has(sessionId)) return;
  removalTimers.set(sessionId, setTimeout(() => {
    removalTimers.delete(sessionId);
    // Never destroy the view while the user is looking at it — the LRU cap
    // reclaims it after the popup is closed.
    if (currentStepId === sessionId && popupOverlay) return;
    removeStepView(sessionId);
  }, STEP_VIEW_TTL_MS));
}

/** Evict oldest views (Map insertion order) beyond the cap. Never evicts
 *  the currently open view. */
function enforceStepViewCap() {
  while (stepViews.size > STEP_VIEW_LRU_CAP) {
    let evicted = false;
    for (const key of stepViews.keys()) {
      if (key === currentStepId && popupOverlay) continue;
      removeStepView(key);
      evicted = true;
      break;
    }
    if (!evicted) break;
  }
}

// ── WS event interception ────────────────────────────────
// Called from ws.js BEFORE handler dispatch.
// Routes agent* events to the correct ChatView by setting it as activeView,
// so chat.js rendering functions target the right container.
// Returns true if the event was handled (should NOT render into primary chat).

/** Shared meta capture for flow/team agent lifecycle events. The team branch
 *  in ws.js routes converted events itself but must still update popup meta —
 *  it calls applyTeamMeta() for the raw msg. */
export function applyAgentMeta(msg) {
  if (!msg.nodeSessionId) return null;
  const entry = stepViews.get(msg.nodeSessionId) || ensureStepView(msg.nodeSessionId);
  if (msg.type === 'agentStart') {
    entry.meta.agentName = msg.name || '';
    entry.meta.task = msg.taskDescription || '';
    entry.meta.status = 'running';
    entry.meta.startedAt = entry.meta.startedAt || Date.now(); // uptime anchor
    entry.meta.stuck = null;
  } else if (msg.type === 'agentDone' || msg.type === 'agentEnd') {
    entry.meta.status = 'done';
    entry.meta.stuck = null;
    scheduleStepViewRemoval(msg.nodeSessionId);
  } else if (msg.type === 'agentFrozen') {
    entry.meta.status = 'frozen';
    entry.meta.frozenResumeAt = msg.resumeAt || null;
    entry.meta.freezeReason = msg.reason; // UI-7: error-family → amber tile
    entry.meta.escalation = msg.escalation ? msg.escalation.level : null;
  } else if (msg.type === 'agentResumed') {
    entry.meta.status = 'running';
    entry.meta.frozenResumeAt = null;
    entry.meta.freezeReason = null;
    entry.meta.escalation = null;
  } else if (msg.type === 'agentThinking') {
    // Granular phase (#343): LLM reasoning in progress — set once, subsequent
    // delta chunks no-op so the footer doesn't churn on every token.
    if (entry.meta.status !== 'thinking') entry.meta.status = 'thinking';
  } else if (msg.type === 'agentToolStart') {
    entry.meta.status = 'tool';
    entry.meta.toolLabel = msg.label || '';
  } else if (msg.type === 'agentToolEnd') {
    entry.meta.status = 'running';
    entry.meta.toolLabel = '';
  } else if (msg.type === 'agentTextDelta') {
    if (entry.meta.status !== 'responding') entry.meta.status = 'responding';
  } else if (msg.type === 'interrupted') {
    // User pressed stop — the turn ended by intent, not failure.
    entry.meta.status = 'stopped';
    entry.meta.stuck = null;
  }
  return entry;
}

/** Team branch entry (ws.js): raw team-* events update popup meta even though
 *  converted-event routing happens in ws.js itself. */
export function applyTeamMeta(msg) {
  if (!msg.nodeSessionId || !msg.nodeSessionId.startsWith('team-')) return;
  const entry = applyAgentMeta({ ...msg, nodeSessionId: msg.nodeSessionId.replace(/^team-/, '') });
  if (entry && currentStepId === entry.view.sessionId) updateFooterStatus(entry);
}

export function interceptFlowStep(msg) {
  if (!msg.nodeSessionId) return false;
  const entry = applyAgentMeta(msg);
  if (!entry) return false;

  // Set activeView so chat.js rendering functions target this view's container.
  // This is the same mechanism used for the primary chat window.
  setActiveView(entry.view);

  // Auto-scroll if popup is showing this agent
  if (currentStepId === msg.nodeSessionId) {
    requestAnimationFrame(() => {
      const snapped = entry.view.stream.scrollSnapped;
      if (snapped || shouldFollowBottom(entry.view, entry.container)) {
        entry.container.scrollTop = entry.container.scrollHeight;
      }
    });
    updateFooterStatus(entry);
  }
  return true;
}

// Register the interceptor with ws.js. This breaks what would otherwise be a
// circular import (ws.js → flowAgentPopup.js → ws.js). ws.js holds the
// interceptor in a variable and calls it at runtime during onmessage.
setFlowStepInterceptor(interceptFlowStep);
setTeamMetaApplier(applyTeamMeta);

// ── historyPage handler ───────────────────────────────────
// When the backend responds to getHistory for a flow agent session,
// we need to render it into the popup's ChatView, not the primary one.
// This is called from main.js's historyPage handler when the sessionId
// matches a flow agent session.

export function handleFlowAgentHistoryError(msg) {
  const entry = stepViews.get(msg?.sessionId);
  if (!entry) return false;
  const view = entry.view;
  if (!matchHistoryResponse(view, msg)) return true;
  view.pagination.loading = false;
  view.pagination.pendingInitialLoad = false;
  return true;
}

export function handleFlowAgentHistory(msg) {
  const entry = stepViews.get(msg.sessionId);
  if (!entry) return false; // not a flow agent session

  const view = entry.view;
  if (!matchHistoryResponse(view, msg)) return true;
  view.pagination.loading = false;

  const isInitialLoad = view.pagination.pendingInitialLoad;
  if (isInitialLoad) {
    view.pagination.pendingInitialLoad = false;
    entry.container.innerHTML = '';
    view.pagination.offset = msg.offset;
    view.pagination.total = msg.total;
    view.pagination.hasMore = msg.hasMore;

    setActiveView(view);
    // #346 boundary fix: mid-turn tail stays flat when the agent is still
    // active (running/thinking/tool/frozen/stuck) — terminal event gathers it.
    const busyTail = ['running', 'thinking', 'tool', 'frozen', 'stuck'].includes(entry.meta.status);
    restoreFromBackendHistory(msg.messages, { busyTail });

    requestAnimationFrame(() => {
      entry.container.scrollTop = entry.container.scrollHeight;
    });
  }
  return true;
}

// Reflect entry.meta (status/task) into the footer element, if mounted.
function updateFooterStatus(entry) {
  if (!entry.footerEl) return;
  const status = entry.meta.status || '';
  entry.footerEl.classList.remove('running', 'done', 'failed', 'frozen', 'thinking', 'tool', 'responding', 'stuck', 'stopped', 'error');
  if (status) entry.footerEl.classList.add(status);
  const taskEl = entry.footerEl.querySelector('.fa-task');
  const isErrorFrozen = status === 'frozen' && isErrorReason(entry.meta.freezeReason);
  // UI-7: error-recovery frozen → amber tile (add .error modifier for the dot/text).
  if (isErrorFrozen) entry.footerEl.classList.add('error');
  if (taskEl) {
    if (status === 'frozen') {
      if (isErrorFrozen) {
        // Error family: reason short text (重试中 / 等恢复 / 等待上级决策).
        const escTxt = errorTileText(entry.meta);
        // Show the title icon + short reason (no HH:mm — it's not a schedule wait).
        taskEl.innerHTML = `${errorIcon(entry.meta.freezeReason, 'error-icon')}<span class="fa-task-text">${escTxt}</span>`;
      } else {
        // Frozen tile: "已冻结 · HH:mm 恢复" — resumeAt epoch → local HH:mm
        const at = entry.meta.frozenResumeAt;
        const clock = at ? (() => {
          const d = new Date(at);
          if (Number.isNaN(d.getTime())) return '';
          return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
        })() : '';
        taskEl.textContent = clock ? t('chat.frozenShort', { time: clock }) : t('chat.frozenNoTime');
      }
    } else if (status === 'stuck' && entry.meta.stuck) {
      // Hard-recovery P7 (2026-09-07): label mirrors the REAL backend action.
      // ui-status-redesign（盘点 #14，S2）：词前 timer-off 红图标 + 中性字。
      const stuckTxt = entry.meta.stuck.action === 'restart'
        ? t('manage.stuckAutoRestart')
        : entry.meta.stuck.action === 'hard-abort'
          ? t('manage.stuckHardAbort')
          : entry.meta.stuck.action === 'failed'
            ? t('manage.stuckFailed')
            : t('manage.stuck', { secs: entry.meta.stuck.idleSecs ?? '' });
      taskEl.innerHTML = `${statusIcon('timer-off', 11, 'st-err')}<span class="fa-task-text">${esc(stuckTxt)}</span>`;
    } else {
      taskEl.textContent = entry.meta.task || 'Session';
    }
  }
  // Phase text (#343): granular activity — thinking / tool / responding.
  const phaseEl = entry.footerEl.querySelector('.fa-phase');
  if (phaseEl) {
    // 2026-09-03 toolline truncate fix: truncate at the RENDER layer only —
    // meta.toolLabel keeps the full label; the tooltip below shows it whole.
    const fullLabel = entry.meta.toolLabel || '';
    const phaseMap = {
      running: 'Working…',
      thinking: 'Thinking…',
      responding: 'Responding…',
      tool: fullLabel ? `Using tool: ${truncateMiddle(fullLabel, 96, 24)}` : 'Running tool…',
      done: 'Done',
      failed: 'Failed',
      stuck: 'Stuck',
      stopped: 'Stopped',
    };
    const text = phaseMap[status] || '';
    phaseEl.textContent = text;
    // Unified panel spec §7: long text → single-line ellipsis + title with
    // the full text (hover tooltip). Non-tool phases are short — no tooltip.
    phaseEl.title = (status === 'tool' && fullLabel) ? `Using tool: ${fullLabel}` : '';
    phaseEl.style.display = text ? '' : 'none';
  }
  // Management cluster: state-linked buttons + permission matrix.
  syncManageControls(entry.manageBar, entry.meta, currentStepId);
}

// ── Stuck visibility (taskStuck broadcast, whitelisted 2026-08-22) ──────
// Team/Flow popups key stepViews on the bare sessionId — taskStuck carries it.
onMessage('taskStuck', (msg) => {
  const entry = stepViews.get(msg.sessionId);
  if (!entry) return;
  entry.meta.status = 'stuck';
  entry.meta.stuck = { idleSecs: msg.idleSecs, action: msg.action };
  if (msg.action === 'restart') entry.meta.retries = (entry.meta.retries || 0) + 1;
  if (currentStepId === msg.sessionId) updateFooterStatus(entry);
});

// ── Utils ────────────────────────────────────────────────
function esc(str) {
  if (!str) return '';
  return String(str).replace(/&/g, '&').replace(/</g, '<').replace(/>/g, '>')
    .replace(/"/g, '"').replace(/'/g, '&#039;');
}
