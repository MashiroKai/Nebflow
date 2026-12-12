import state from './state.js';
import { findViewBySessionId, setActiveView, activeView, chatViews } from './chatView.js';
import { isBgAgentId } from './utils.js';
import { addNotification } from './notificationBanner.js';
import { brand } from './brand.js';
import { armSessionKeepalive, takeReseatSlot } from './sessionGate.js';
// 渲染遮蔽门（perf 台账 922 号 · 2026-10-26）：补页/大帧渲染在途时心跳宽限窗
// 的 miss 走传输遮蔽同款旁路（不放松 HB_MAX_MISSES 与 sessionGate 重座阈值）。
// renderGate 是零依赖叶子模块 —— 静态环零增量（check-circular）。
import { renderGateBegin, renderGateEnd, renderGateBusy } from './chat/renderGate.js';
import { key, setDeviceScopeId } from './branding.js';
import { getActiveDeviceId, setActiveDeviceId } from './deviceScope.js';
import { t } from './i18n.js';
// 设备识别快速通道（console-fastpath 批 2026-10-23·作者令腿①）：nearpath.js
// 只依赖 deviceIdentity/branding（无 ws.js 回边——零环）；ws.js 负责「何时
// 探」（onopen 每连）与「跳不跳」（LAN 整页跳腿）。
import { probeNearPath } from './nearpath.js';
// 消息设备标注全自动批（2026-10-26 作者令）：来源识别自动判定——绑定读数
// （花名册 self）在每连 onopen 刷新（与近路探测同拍；deviceIdentity.js 只依赖
// deviceRoster/branding，无 ws.js 回边——零环）。
// 接管误报根修批（2026-11-02）：同一模块的 deviceClientId 也是 ws 握手要带的
// 实例身份（`?clientId=`）——同一条零环依赖，不新增边。
import { refreshAutoBinding, deviceClientId, deviceTimeZone } from './deviceIdentity.js';
// 断连风暴修复批（2026-11-04 作者报障「一直弹 连接断开 正在重连」）：退避的
// 「何时归零」抽成纯件——flap（握手成功但几秒必死）不得再清零退避。纯逻辑、
// 零依赖叶子（零环），机制级判据见 scripts/tests/ws-backoff.test.mjs。
import {
  backoffDelayMs,
  attemptsAfterClose,
  closeDiagnostic,
  BASE_RECONNECT_DELAY,
  MAX_RECONNECT_DELAY,
} from './wsBackoff.js';
// 弹窗回跳批（2026-11-05 作者报障「老是有弹窗然后重新进控制台」）：整页重座
// 导航目标解析——卡窗契约（`card-window=1&path&title`）在重座全程守恒，独立
// 卡窗不被重座升级成整控制台。纯逻辑、零依赖叶子（零环），判据见
// scripts/tests/reseat-target.test.mjs。
// 旧域回跳批 2026-12-03：同模块另给**控制台域闸** `consoleNavAllowed`——重座腿把
// 服务端 mint 回来的 consoleUrl 交给 location.href 之前先过闸，旧域/异源地址不跟随。
import { readReseatContext, resolveReseatTarget, consoleNavAllowed } from './reseatTarget.js';

// Long-lived token cookie name follows the brand namespace. This is one of
// the legacy credential copies the B' hook retires (purgeLongLivedCopies
// below) — the live credential is the HttpOnly session cookie.
const TOKEN_COOKIE = key('token');

// ── Exported protocol typedefs (P2-3 core contracts) ──────────────────────

/**
 * Incoming WS event from the backend (protocol.scala). `type` discriminates;
 * events carry session routing keys plus event-specific payloads - the index
 * signature keeps the protocol permissive while the named fields pin the
 * routing contract every event shares.
 * @typedef {{ type: string, sessionId?: string, rootSessionId?: string, nodeSessionId?: string, agentId?: string, delta?: string } & Record<string, any>} WSIncomingMessage
 */

/**
 * Outgoing WS message sent via sendWs. `type` is the command discriminator -
 * but NOTE: plain user-input messages deliberately OMIT it (the backend
 * treats a type-less message with `content` as user input; see input.js).
 * @typedef {{ type?: string } & Record<string, any>} WSOutgoingMessage
 */

/**
 * Handler registered via onMessage for a specific incoming event type.
 * `view` is the ChatView owning msg.sessionId (null when hidden-gated).
 * @typedef {(msg: WSIncomingMessage, view: any) => void} WSMessageHandler
 */

// ── Flow-step interceptor (registered by flowAgentPopup.js) ─────────────
// ws.js must NOT import flowAgentPopup.js directly: that creates a circular
// dependency (flowAgentPopup.js imports onMessage/sendWs from ws.js) which
// throws a TDZ ReferenceError when flowAgentPopup.js calls onMessage() at
// module top level before ws.js has finished initializing `handlers`.
// flowAgentPopup.js registers its interceptor here instead.
let flowStepInterceptor = null;
export function setFlowStepInterceptor(fn) { flowStepInterceptor = fn; }

// ── Background-agent step interceptor (registered by bgAgentPopup.js) ────
// Same pattern as flowStepInterceptor. Checked FIRST so background sub-agent
// events (nodeSessionId starts with "delegate-"/"subtask-" - backend protocol) don't get
// swallowed by the flowStepInterceptor which claims all nodeSessionId events.
let bgAgentStepInterceptor = null;
export function setBgAgentStepInterceptor(fn) { bgAgentStepInterceptor = fn; }

// ── Team lifecycle meta applier (registered by flowAgentPopup.js) ─────────
// The team branch routes converted events itself; the popup footer still
// needs raw lifecycle meta. Injected to avoid a ws→popup circular import.
let teamMetaApplier = null;
export function setTeamMetaApplier(fn) { teamMetaApplier = fn; }

// Committed task streams use history snapshots, never uncertain delta replay.
let durableTaskFrameObserver = null;
export function setDurableTaskFrameObserver(fn) { durableTaskFrameObserver = fn; }

// ── Ask-dock frame interceptor (registered by askDock.js) ────────────────
// Canvas ask mode（2026-10-28 实施批）：sessionId = "ask-<hash>" 的帧（后端
// WsAskHandlers 域 + ask 会话 AgentStream 流）路由进气泡列，与主会话视图
// 零交集。分支在 session 过滤之前（ask 会话不是 activeSession，不过滤会被
// 既有 sessionId 闸整批丢弃）；consume 后恢复 activeView（BUG 6 同律）。
let askFrameSink = null;
export function setAskFrameSink(fn) { askFrameSink = fn; }

// 第二消费者注册面（gitviz 分支管理问答，2026-11-19）：`ask-` 拦截面此前是**单点**
// 槽位（askDock 独占 setAskFrameSink）。分支管理问答是同一族 `ask-` 会话的第二个
// 独立消费者（它只吃 `ask-gv-` 前缀的帧），把槽位改成单点会被后注册者顶掉 ——
// 因此并列一条**多播**注册面：setAskFrameSink 仍是主消费者（canvas ask dock，行为
// 逐字不变），addAskFrameSink 追加旁听者，返回注销器。两者都跑完才 return，所以
// 旁听者不能吃掉主消费者的帧。
const askFrameSinks = new Set();
/** @param {(msg:any)=>void} fn @returns {() => void} 注销器 */
export function addAskFrameSink(fn) {
  if (typeof fn !== 'function') return () => {};
  askFrameSinks.add(fn);
  return () => { askFrameSinks.delete(fn); };
}

// ── fm session bridge fan-out (registered by messages/fmChatBridge.js) ───
// P12 阶段 1 铺垫件：`friend_event` 帧（好友/群/设备会话域，GLOBAL、无
// sessionId）镜像派发进对应会话的桥视图（fmChatBridge 按 conversationId 找
// ChatView）。与 askFrameSink 的**关键差异**：非独占 —— 本通道不 return，
// friend_event 的既有数据腿（messages.js onFriendEvent：未读 / fmMessageCache /
// 开窗 DOM）原样照跑；桥视图不接 DOM 渲染（阶段 1 = 行为不变纯增件）。
// setter 注入规避 ws→messages 循环 import（flowStepInterceptor 同律）。
let fmFrameSink = null;
export function setFmFrameSink(fn) { fmFrameSink = fn; }

// ── Hidden-view render gating ─────────────────────────────────────────────
// Popup ChatViews (flow / bg-agent / team) have visible === false while their
// popup is closed. Streaming events for hidden views are dispatched with
// view=null so chat.js handlers skip DOM rendering entirely - the global
// per-session buffers in state.js (sessionTexts/sessionThinkingBuffers/...)
// still accumulate, so nothing is lost; the popup re-renders from backend
// history when opened (dirtyWhileHidden forces the refresh).
// Interactive events (askUser/askPermission) are exempt: they keep the real
// view and render into the hidden container immediately - low frequency,
// negligible cost, and the prompt must exist when the popup opens.
function streamDispatchView(view) {
  if (view && view.visible === false) {
    view.dirtyWhileHidden = true;
    return null;
  }
  return view;
}

/**
 * Convert agent* events (agentTextDelta, agentToolStart, etc.) to standard
 * chat events (textDelta, toolStart, etc.) so the same rendering pipeline
 * in chat.js handles both the main chat and flow agent popups.
 * The converted event has sessionId = nodeSessionId so it routes correctly.
 */
function convertAgentEvent(msg) {
  const sid = msg.nodeSessionId;
  if (!sid) return null;
  switch (msg.type) {
    case 'agentStart':
      return { type: 'agentStart', sessionId: sid, agentId: msg.agentId || msg.name, name: msg.name };
    case 'agentTextDelta':
      // B2 (RC-2): the block/round identity of the frame travels with the delta
      // so sub-agent popups get the same deterministic segment boundary the
      // primary window gets. `undefined` when the backend is older ⇒ unchanged.
      return { type: 'textDelta', sessionId: sid, delta: msg.delta || '', round: msg.round, block: msg.block };
    case 'agentThinking':
      return { type: 'thinkingDelta', sessionId: sid, delta: msg.delta || '', round: msg.round, block: msg.block };
    case 'agentStreamReset':
      return { type: 'streamReset', sessionId: sid, reason: msg.reason || '', attempt: msg.attempt, maxAttempts: msg.maxAttempts };
    case 'agentToolCallDetected':
      return { type: 'toolCallDetected', sessionId: sid, name: msg.name || '' };
    case 'agentToolStart':
      return { type: 'toolStart', sessionId: sid, label: msg.label || '' };
    case 'agentToolEnd':
      return { type: 'toolEnd', sessionId: sid, label: msg.label || '', summary: msg.summary || '', content: msg.content || '', isError: msg.isError || false, input: msg.input || null };
    case 'agentToolHeartbeat':
      // 审计 20260903 子项①：工具执行期心跳——转换为标准事件喂活 busy timer。
      return { type: 'toolHeartbeat', sessionId: sid, label: msg.label || '' };
    case 'agentDone':
      return { type: 'done', sessionId: sid, model: msg.model, contextWindow: msg.contextWindow, inputTokens: msg.inputTokens, compactThreshold: msg.compactThreshold, outputTokens: msg.outputTokens };
    case 'usageUpdate':
      // #308 actual model: forward the round's actual model so popup badges
      // can live-refresh. model is None on older backends → falls back cleanly.
      return { type: 'usageUpdate', sessionId: sid, inputTokens: msg.inputTokens, contextWindow: msg.contextWindow, compactThreshold: msg.compactThreshold, outputTokens: msg.outputTokens, model: msg.model };
    case 'agentEnd':
      return null; // no standard equivalent
    default:
      return null;
  }
}

/** Reflect the connection state onto the send button (doubles as the connection
 *  indicator). Defined here (not imported from chat.js) to avoid a circular
 *  dependency: chat.js imports sendWs from ws.js. */
function syncSendButtonConnState() {
  const btn = activeView?.dom?.sendBtn || document.getElementById('send-btn');
  if (btn) btn.classList.toggle('disconnected', !state.connected);
  // §4 (todo-panel-spec): circle completion controls dim/disable while offline
  const taskList = document.getElementById('task-list');
  if (taskList) taskList.classList.toggle('task-ws-down', !state.connected);
  // conn-liveness（对话层活性批 2026-10-22）：连接态每一次翻转都同步顶栏横幅。
  updateConnBanner();
}

// ── conn-liveness：断连/重连顶栏横幅（对话层活性批 2026-10-22）─────────────
// 传输层问题不许再伪装成卡死：此前断连的唯一可见面 = 发送按钮变灰（触屏/远看
// 等同不可见），长回合期间断网 ⇒ 界面静止 + 用户消息滞留，体感死机。本横幅 =
// 固定顶栏（不推挤布局）：断开 ⇒ 「连接断开 · 正在重连」；离线排队消息在场
// ⇒ 追加「N 条待送达」（滞留状态可见）；重连成功 ⇒ 收起（冲刷由既有
// flushOfflineQueue / flushPendingSends 承担，onReconnect 已注册）。
//
// 渲染单点 = 本函数；写宿主 = #conn-banner（index.html body 顶部）。离线计数
// 读 state.messageQueue 的 offline 项（input.js 的入队/派发腿在变更后经
// state.updateConnBanner?.() 主动触发一次刷新）。
const CONN_BANNER_GLYPH =
  '<span class="conn-banner-glyph">' +
  '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
  '<line x1="2" y1="2" x2="22" y2="22"/><path d="M8.5 16.5a5 5 0 0 1 7 0"/>' +
  '<path d="M2 8.8a15 15 0 0 1 4.2-2.8"/><path d="M22 8.8a15 15 0 0 0-4.2-2.8"/>' +
  '<path d="M5 12.5a10 10 0 0 1 3-1.9"/><path d="M19 12.5a10 10 0 0 0-3-1.9"/>' +
  '<line x1="12" y1="20" x2="12.01" y2="20"/></svg></span>';

/** 离线排队消息计数（offline 项 = 断线入队、补发前；failed 项已有显式失败面，
 *  不计入「待送达」）。 */
function offlineQueuedCount() {
  let n = 0;
  for (const items of Object.values(state.messageQueue || {})) {
    if (!Array.isArray(items)) continue;
    for (const it of items) {
      if (it && it.offline && !it.failed) n++;
    }
  }
  return n;
}

let networkUnreachable = false;

export function isBrowserOffline() {
  return (typeof navigator !== 'undefined' && navigator.onLine === false) || networkUnreachable;
}

export function updateConnBanner() {
  const el = document.getElementById('conn-banner');
  if (!el) return;
  const offline = isBrowserOffline();
  if (state.connected && !offline) {
    el.classList.remove('show');
    el.classList.add('hidden');
    delete el.dataset.connState;
    return;
  }
  const pending = offlineQueuedCount();
  const text = offline
    ? (pending > 0 ? t('ws.connBanner.offlinePending', { n: pending }) : t('ws.connBanner.offline'))
    : (pending > 0 ? t('ws.connBanner.pending', { n: pending }) : t('ws.connBanner.reconnecting'));
  el.dataset.connState = offline ? 'offline' : 'reconnecting';
  el.innerHTML = CONN_BANNER_GLYPH + '<span class="conn-banner-text"></span>';
  const span = el.querySelector('.conn-banner-text');
  if (span) span.textContent = text;
  el.classList.remove('hidden');
  el.classList.add('show');
}
// input.js 的离线入队/派发腿在队列变更后调用（模块图上 input.js 已 import ws.js，
// 反向 import 成环 ⇒ 走 state 槽，与 updateBgTasksUI 同款机制）。
state.updateConnBanner = updateConnBanner;

// ---------- Handler registry (supports multiple handlers per type) ----------
// eslint-disable-next-line no-var
var handlers = handlers || {};

// ── Message-type filter sets (module-level for O(1) lookup) ─────────────
// Hoisted out of onmessage so we don't allocate three ~20-entry arrays and run
// three O(n) Array.includes() calls on every single inbound WS frame. During
// agent streaming (text/tool deltas can fire dozens of times per second) this
// per-message allocation + linear scan was measurable main-thread overhead
// and contributed to CSS-spinner jank (the compositor can't paint frames while
// the main thread is busy).
const GLOBAL_MSG_TYPES = new Set([
  'sessionList', 'serverConfig', 'toolsList', 'agentList', 'agentSessionList', 'sessionRenamed',
  'agentSystemPrompt', 'agentSystemPromptSaved',
  'configData', 'configUpdated', 'configUpdateFailed',
  'toolResultTtl', 'toolResultTtlSaved', 'modelOptions',
  'memoryData', 'memorySaved', 'memoryStatus', 'memoryChanged',
  // memoryQueueAlert retired 2026-09-25 (govmemory batch): the memory-queue
  // mechanism and its consolidation track are gone; the engine no longer
  // emits this frame.
  'rulesData', 'rulesSaved', 'rulesDeleted', 'rulesStatus',
  'browseResult',
  // auth-trim 批（2026-10-20 作者令）：设置页更新功能退役（updateCheck.js 已删），
  // 但这些帧类型**保留在 GLOBAL**——后端仍会在 CLI/中继触发更新时广播
  // updateProgress/updateResult；帧不在 GLOBAL 会被 :485-494 当会话内事件
  // ⇒ 每次相位推进都把用户正在看的视图切走。留此 = 纯路由惰性（无订阅者即无操作）。
  'updateCheckResult', 'updateStarted', 'updateCompleted',
  // Unified update progress (hotupdate 批 1 契约 · 设计 §4/§7): the update
  // orchestrator broadcasts {type:'updateProgress', phase, messageKey, ...} on
  // the same channel (wsHub.broadcast → all connections) with NO sessionId.
  // 🔴 必须入 GLOBAL：无 sessionId 的非 GLOBAL 帧会被 :485-494 当会话内事件 ⇒
  // setActiveView(primary)，把用户正在看的视图切走（每次相位推进都切一次）。
  // 本批只钉**契约**（帧类型 + 文案键），前端**消费/渲染**属批 3（G6）——此处零消费。
  // 'updateResult' = 受理/已在途/更新中/拒绝的即时应答（同为全局、无 sessionId）。
  'updateProgress', 'updateResult',
  // 既有热重启进度帧 + 其即时应答（hotupdate 批 3 · G6 后半的前端触发面）：
  //   restartStatus {type,phase,detail} —— wsHub.broadcast 到**所有**连接、无 sessionId
  //     ⇒ 不入 GLOBAL 会把**每个**用户正在看的视图切走（不止触发者）。
  //   restartResult {type,ok,error?|message?} —— 'restart' 命令的直回帧（无 sessionId）。
  // 两者都只是「既有帧 + 补消费」，零新消息类型。
  'restartStatus', 'restartResult',
  'selectionExplain', 'selectionExplainError',
  'remoteUpdateResult', 'peerListChanged',
  // 全设备统一更新（fleet 批 2026-11-01）：状态卡的进度快照帧
  // {type:'fleetUpdate', minRemoteVersion, protocol, currentVersion, job, inflight}
  // ——wsHub.broadcast 到**所有**连接、无 sessionId。🔴 必须入 GLOBAL：否则每
  // 一次阶段推进都被 :485-494 当会话内事件 ⇒ setActiveView(primary)，把用户正在
  // 看的视图抢走。`fleetUpdateResult` = 四个命令（start/cancel/retry/snapshot）的
  // 直回帧（无 sessionId，同律）。
  'fleetUpdate', 'fleetUpdateResult',
  'activeBgTasks', 'activeAgents',
  // P0 面板投影批（设计稿 20261030 §3.2/§3.4）：bgHealth 徽标帧
  // {type:'bgHealth', unread, suspect, escalated}——全表健康计数对账广播
  // （heldReceipts 同款机制；发射面 = BgTaskRegistry.syncHealthBadge，P1
  // reconciler 每拍驱动），无 sessionId ⇒ 必须 GLOBAL：否则被入口过滤器当
  // 会话内事件 ⇒ setActiveView(primary) 抢走当前视图（projectCreated 同律）。
  'bgHealth',
  // 台账 929 号（后台子智能体跨设备透明）：远端设备投影行帧 {type:'remoteAgents',
  // agents:[{sessionId,title,source,status,startedAt,endedAt,retryCount,deviceId,
  // deviceName,deviceOnline}]}——无 sessionId 的全应用广播（wsHub.broadcast +
  // 快照回复本连接直发两路）。🔴 必须入 GLOBAL：无 sessionId 的非 GLOBAL 帧会被
  // :485-494 当会话内事件 ⇒ setActiveView(primary)，把用户正在看的视图抢走。
  // 消费点 = main.js（state.remoteBgAgents 合并 → 面板渲染）。
  'remoteAgents',
  'dropbox-message', 'dropbox-file-response', 'dropbox-file-complete', 'dropbox-file-progress', 'dropbox-file-probe', 'dropbox-history', 'dropboxError',
  'friend_event',
  // Project 域节点广播（#28 0b 契约 §2）：{type,project,nodeId,node}，无 sessionId，
  // 是全应用级广播。入 GLOBAL 使 onmessage 路由不把他们当会话内事件（不 setActiveView
  // 为 primary），保持当前视图；多个 onMessage 订阅者（projectTab / flowMapTab）都收。
  'nodeCreated', 'nodeUpdated', 'nodeCompleted', 'nodeRemoved',
  // Project 域**项目级**事件（tabrealtime 批 2026-09-17，作者裁定 (b)/(e)）：
  //   projectCreated  {type,project,row{name,workspace,agentFile,description,createdAt},mounted}
  //   projectArchived {type,project,archivedAt}
  //   projectUnmounted {type,project,unmountedAt}   （N2 project-tool 批 2026-10-06：
  //     Project 工具/控制台 unmount 成功腿；载荷镜像 archived 三键形状）
  //   projectRemounted {type,project,row{...},remountedAt}（unmount-console 面板批
  //     2026-11-02：remount 成功腿——row 与 projectCreated 同构 + remountedAt；
  //     前端据它定点恢复卡片 + 摘「已卸载」灰态行）
  //   projectDescriptionUpdated {type,project,description,updatedAt}（台账 920 号 2026-10-27：
  //     REST POST /projects/<name>/description 成功腿；面板侧描述写穿的实时回声）
  // 同族：无 sessionId 的全应用广播（后端 emit 点 = Project 创建腿 / 归档 REST 腿 /
  // unmount 单点 / remount 单点 / 描述写穿 REST 腿，经同一 wsHub.broadcast 面）。🔴 必须入 GLOBAL
  // ——否则 :485-494 会把无 sessionId 的非 GLOBAL 帧当会话内事件 ⇒ setActiveView(primary)，
  // 把用户正在看的会话/面板视图抢走。
  'projectCreated', 'projectArchived', 'projectUnmounted', 'projectRemounted', 'projectDescriptionUpdated', 'botUpdated', 'workspaceLedgerUpdated', 'delegateFreezeDigest', 'delegateWakeResult',
  // frozen-auto-wake 批（2026-12-01）：「唤醒全部（模型不可用）」批量回执
  // delegateWakeAllResult {ok,queued,message}（WsSessionChatHandlers.handleDelegateWakeAll）
  // ——无 sessionId 的弹窗私有请求-响应，必须 GLOBAL（否则把无 sessionId 的非 GLOBAL
  // 帧当会话内事件 ⇒ 抢走当前视图，同上 delegateWakeResult 的理由）。
  'delegateWakeAllResult',
  // 应用内工作区浏览器（workspace-picker Route C 兜底）响应帧：无 sessionId 的
  // 弹窗私有请求-响应。必须 GLOBAL——无 sessionId 时 GLOBAL 保视图不换（:457 语义），
  // TERMINAL 会把 activeView 换成 primary。
  'wsBrowseList', 'wsBrowseMkdir',
  // 链控状态广播（chainview 批 2026-10-01 · 引擎面单点 ProjectActor.chainStateFrame）：
  //   {type:'chainState', project, chainId, status:'active'|'paused'|'cancelled',
  //    pausedAt|null, cancelledAt|null} —— 无 sessionId 的全应用广播（引擎面每条链控
  //   成功腿经既有 wsHub.broadcast 发一帧）。🔴 必须入 GLOBAL：否则 :647 会把无
  //   sessionId 的非 GLOBAL 帧当会话内事件 ⇒ setActiveView(null)，把用户正在看的
  //   会话/面板视图抢走（每次链控动作抢一次）——与上方 projectCreated/nodeCreated 同款。
  'chainState',
  // 链级取消回帧（chaincancel 批 2026-09-17，R2）：{type, ok, chainId, chainTitle?,
  // cancelled[]/preserved[]/skipped[]/injected/notified, error?}——无 sessionId 的
  // 弹窗私有请求-响应（与 cancelAgentResult 同族）；必须 GLOBAL：无 sessionId 时
  // GLOBAL 保视图不换（flow-map 面板正在看的项目不该被取消动作切走视图）。
  'chainCancelResult',
  // askucancel 批位2（2026-10-08）：askUserCancel 帧的裁决回执 {type, ok,
  // requestId, state, error?} —— 无 sessionId 的**本连接**直回帧（与
  // chainCancelResult 同「弹窗私有请求-响应」族）。🔴 必须入 GLOBAL：无 sessionId
  // 的非 GLOBAL 帧会被 :485-494 当会话内事件 ⇒ setActiveView(primary)，取消一张
  // 后台问题的卡也会把用户正在看的视图抢走。消费点 = main.js（仅 !ok → toast）。
  'askUserCancelResult',
  // M2 本地加速批（2026-10-20 · 设计 v1 §6.1/§4.4）：三条无 sessionId 的引擎广播/
  // 直回帧。🔴 必须入 GLOBAL：无 sessionId 的非 GLOBAL 帧会被 :485-494 当会话内
  // 事件 ⇒ setActiveView(primary)，把用户正在看的视图抢走。
  //   nf-cache-invalidate {type,path} —— 引擎写路径广播（本机文件被改/删/移），前端
  //     账本按 path 淘汰（main.js 订阅 → nfFileCache.nfCacheInvalidatePath）。
  //   fileProgress {type,path,device,bytesReceived,totalBytes,chunkMs} —— 设备取件
  //     分块拉取腿逐块进度（explorer.js 订阅 → 取件进度条）；进度**不得**切视图。
  //   fileTransferCancelResult {type,path,device,active} —— fileTransferCancel 的
  //     直回帧（无在途 = active:false，前端静默清理）。
  'nf-cache-invalidate', 'fileProgress', 'fileTransferCancelResult',
  // 修复批 2026-10-25「待答徽章常显」顺带面：pendingAsksSnapshot（#250 ③ 全局
  // 待答快照，hub ListAllPendingAsks 的直回帧）——无 sessionId 的**本连接**直回
  // 帧，与 askUserCancelResult / chainCancelResult 同「弹窗私有请求-响应」族。
  // 🔴 必须入 GLOBAL：无 sessionId 的非 GLOBAL 帧会被下方视图路由当会话内事件
  // ⇒ 每次对账（现在还有可见期节拍，比改前频繁）都 setActiveView(primary)，
  // 把用户正在看的视图抢走。消费点 = main.js（applyPendingAskSnapshot，零
  // view 依赖）。
  'pendingAsksSnapshot',
  // schedule-created-card 批（2026-11-05）：定时任务/待办面四帧进 GLOBAL。
  // 为什么必须：这些帧的 sessionId = **条目所属会话**，而待办收件箱与消息内嵌
  // 卡片的回执面是**跨会话**的（卡片可能是历史会话里的条目，收件箱聚合 scope:all
  // 天然跨会话）。不入 GLOBAL ⇒ 下方入口过滤器把「sessionId ≠ 当前会话」的帧整帧
  // 丢弃，于是卡片/收件箱永远等不到 scheduledTaskUpdated/Deleted 回执，只能超时
  // ——本批实测（隔离实例 + 真浏览器）：卡上保存后引擎已写库，卡片却停在「提交中」。
  // 入 GLOBAL 只改**路由**（不切视图 + 不被会话过滤丢弃），消费面 = scheduled-task.js
  // 与 js/scheduleApi.js，两者都是按 id 幂等收敛，跨会话多收一帧无副作用。
  'eventTaskList', 'eventTaskCreated', 'eventTaskUpdated', 'eventTaskDeleted', 'eventTasksUpdated',
  // canvas-tab-sync 批（2026-11-17）：canvas 页签跨设备实时收敛帧
  // {type:'canvasTabsChanged', v:2, tabs:[...], tombstones?, activeTabId?} ——
  // 服务端 /api/canvas-tabs PUT 落盘成功后把合并存档 wsHub.broadcast 到全部
  // 连接（无 sessionId）。🔴 必须入 GLOBAL：否则会被下方视图路由当会话内事件
  // ⇒ setActiveView(primary)，任一端开/关页签都把其他端正在看的视图抢走
  // （projectCreated 同律）。消费点 = canvas.js applyLiveTabsFrame（幂等收敛）。
  'canvasTabsChanged', 'canvasWriterChanged', 'canvasFavoritesChanged',
]);
const TERMINAL_MSG_TYPES = new Set([
  'done', 'error', 'interrupted', 'maxTokens', 'sessionBusy',
  'compactStart', 'compactComplete', 'compactFailed',
  // queue-idle-return 批（2026-10-25）缺戳终态路审计收口（B/C 项）：两帧此前不在
  // 任何路由集 ⇒ 非活跃会话帧被入口过滤器静默丢弃 ⇒ 终态/回执处理器永远饥饿：
  //   messageDuplicate — 判重回执（AgentSession.scala:51 带 sessionId 广播）：
  //     busy-stuck-fix 精确腿（收幻影 busy + 落 lastTerminalAt 越界戳 + drain）是
  //     投递未决闸（③）的权威收口点之一，非活跃会话帧被丢 ⇒ 幻影 busy 滞留 +
  //     队列缺戳滞留。入 TERMINAL = 回执族路由权（与 done/error 同律）。
  //   timeout — 客户端终态处理器（main.js clearBusyFor 族）在册帧型；引擎现无
  //     生产点（兜底语义：后端补发/中继转换的 timeout 终态帧不再被入口过滤丢弃）。
  'timeout', 'messageDuplicate', 'messageTooLarge',
  // taskListUpdate 已移出（2026-09-05 10:54 裁定：旧任务区退役）——非活跃
  // 会话帧被入口过滤器丢弃，活跃会话帧无订阅者 no-op（后端照发，零触碰）。
  'backgroundTaskUpdate',
  'askUser', 'askPermission',
  'mcpCard', 'mcpCardUpdated', 'mcpCardActionResult',
  // 控制台单实例接管独占两帧（2026-10-27；2026-11-22 历史基线回补）——均无 sessionId 的
  // **本连接**直回/定向帧。🔴 必须入 GLOBAL（remoteAgents 同律）：否则会被下方视图路由当
  // 会话内事件 ⇒ setActiveView(primary) 抢走正在看的视图。消费点 = takeoverModal.js。
  //   takeover        服务端→被移位实例（fresh-claim 翻位 / 旧主回连 superseded 通知）
  //   takeoverResult  【重新接管】的回执（ok ⇒ 收模态回 active）
  //   consoleRecovery 假死座位批（2026-12-03）服务端→身份不可证的加入者：给出路
  //                   （刷新 / 升级缓存），绝不许静默零帧。消费点 = takeoverModal.js。
  //   consoleRecoveryClear 座位自愈批（2026-12-05）服务端→该提示已不成立（身份到达后
  //                   证实「座位就是我自己的」/ 座位已被强制接管）⇒ 撤卡，别继续挡屏。
  //   takeoverClear   座位误判批（2026-12-06）服务端→本键回前台后证实座位仍是自己的
  //                   （后台挂起不是「被挤掉」）⇒ 撤掉那张断言「被接管」的卡，零刷新。
  'takeover', 'takeoverResult', 'consoleRecovery', 'consoleRecoveryClear', 'takeoverClear',
  // model-fallback-card 批（2026-11-18 作者裁定 14:37）：统一「模型不可用」卡
  // （任何槽：small-llm / kernel / node / dispatcher / subagent 共用同一张）。
  'modelUnavailable',
  // LLM 失败卡片批（2026-11-21）：非阻塞卡（发帧即返回）。sessionId = 失败的会话；
  //   llmFailure          LLM 类失败出卡（错误摘要 + 等待恢复 + 换模型）
  //   llmFailureRecovered 同 agent 下一次成功调用 ⇒ 自动收卡
  'llmFailure', 'llmFailureRecovered',
  // askUserAnswered 已摘（uiclean 批 2026-09-15）：该帧的唯一生产者（hub
  // handleChatInputAnswer）随输入框直通腿退役（e59ed251d），接收点亦已摘除 ⇒
  // 路由表项冗余且不再被引用（详见本批报告 C 项引用读数）。
  // D6 批 F2: source-death close frame (engine cascade = batch E2; frontend
  // handling already in place) — same view routing as askUser.
  'askUserClosed',
  // 工作区目录选择结果（workspace-picker 批次）：{sessionId, requestId, path|
  // cancelled|fallback}——askUser 交互家族同语义（带 sessionId，视图路由同 askUser）。
  'workspaceDirPicked',
  'frozen', 'resumed', 'agentFrozen', 'agentResumed',
  'errorEscalated', // error-recovery escalation → parent/user decision card
  'taskStuck', // sub-agent management panel (2026-08-22): stuck visibility for any session
  // 子代理/父会话生命周期状态帧（sessionId = 委派子会话自身 / 持有积压的父会话，
  // 往往不是用户正在看的会话）——不入门面过滤集就会被入口过滤器静默丢弃，
  // 处理器饥饿。taskStuck 同律先例。
  'delegateWaiting', // delegate ready-to-merge 停靠态（平台修复批 fix 4；对话层活性批 2026-10-22 补路由）
  // 错误冻结批（2026-11-01）：delegate 错误冻结三帧——sessionId = 被冻结的子会话
  // 自身（几乎总不是用户正在看的会话），不入门面过滤集就会被入口过滤器静默丢弃，
  // 面板的「已冻结」徽标/原因 tooltip 与唤醒回执永远不出现（delegateWaiting 同律）。
  //   delegateFrozen        冻结发生（徽标上线 + 详情卡原因/唤醒入口）
  //   delegateFrozenDormant 长期无人唤醒提示（dormantSweep 的 24h 提醒）
  //   delegateWakeResult    面板「唤醒」动作回执
  //   delegateWoken         状态变更帧（冻结状态两套真相批 2026-11-05）：任何腿
  //                         （面板/Mail/自动恢复/复活）清掉冻结后必发——面板据此
  //                         即时收起「需唤醒」；漏进过滤集 = Mail 唤醒后不刷新（原报障）。
  'delegateFrozen', 'delegateFrozenDormant', 'delegateWakeResult', 'delegateWoken',
  'heldReceipts', // held-receipt 投递可靠性批（2026-10-21）：父会话积压/未读计数
  // #753 速率闸熔断告警帧：{sessionId, rootSessionId, count, windowSec,
  // cooldownSec}——sessionId = 被熔断的（往往非活跃）会话。不入门面过滤集会被
  // 入口过滤器静默丢弃、toast 永不出现（taskStuck/heldReceipts 同律先例）。
  'bgRateAlert',
  'cancelAgentResult', // management panel stop action result (2026-08-23 upgrade)
  'historyPage', // flow agent popups receive historyPage with their own sessionId
  'historyPageError',
  'historyAnchorResult'
]);
const STREAM_MSG_TYPES = new Set([
  'thinkingDelta', 'textDelta', 'textDone', 'streamReset',
  'toolCallDetected', 'toolCallStart', 'toolCallChunk', 'toolStart', 'toolEnd',
  'toolHeartbeat', // 审计 20260903 子项①：工具执行期心跳（喂活 busy timer）——
  'agentToolHeartbeat', // 非 active 会话也必须过过滤器才能到 resetStreamTimeout。
  'toolArgDelta',
  'roundComplete',
  'agentStart', 'agentTextDelta', 'agentToolCallDetected',
  'agentToolStart', 'agentToolEnd', 'agentEnd',
  'agentThinking', 'agentRetryStatus', 'agentStreamReset', 'agentDone',
  // 任务工具重做 (2026-08-30): team 域任务帧（{team, tasks}，无 sessionId）——
  // 裁定② 统一进 Nebula 会话任务列表面板（taskList.js 合并渲染）。
  // teamTaskListUpdate 已移出（2026-09-05 10:54 裁定：旧任务区退役）——
  // 无 sessionId 帧直达分发但无订阅者 = no-op（后端照发，零触碰）。
  // Legacy flow-canvas events (flowMail/flowStarted/flowNodesAdded/
  // flowProgress/flowCompleted/teamList/tree-branch*) removed 2026-09-05
  // 旧 UI 退役 — the backend may still broadcast them; unknown types with no
  // registered handler are dispatched to an empty handler list (no-op), and
  // off-session frames are dropped by the entry filter above.
  // #308 actual model: sub-agent usageUpdate (sessionId = nodeSessionId) must
  // survive the entry filter below to reach the popup live-refresh path.
  // Without this, the event is silently dropped for non-active sessions.
  'usageUpdate'
]);

/**
 * @param {string} type - incoming event name (TERMINAL_MSG_TYPES / STREAM_MSG_TYPES)
 * @param {WSMessageHandler} handler
 * @returns {() => void} unsubscribe - removes this handler (one-shot response
 *   listeners like fileSaved rely on it; push() alone returns a number, and
 *   calling that as a function throws inside the dispatch loop).
 */
export function onMessage(type, handler) {
  if (!handlers) handlers = {};
  if (!handlers[type]) handlers[type] = [];
  handlers[type].push(handler);
  return () => {
    const list = handlers[type];
    const i = list.indexOf(handler);
    if (i >= 0) list.splice(i, 1);
  };
}

// ---------- Reconnect callback registry ----------
// Called after the connection is re-established (not on first connect).
// Used by main.js to re-fetch session history that may have been generated
// by the agent while the frontend was disconnected (e.g. during OS sleep).
// eslint-disable-next-line no-var
var reconnectCallbacks = reconnectCallbacks || [];
let hasConnectedBefore = false;

export function onReconnect(callback) {
  if (!reconnectCallbacks) reconnectCallbacks = [];
  reconnectCallbacks.push(callback);
}

// ---------- Disconnect callback registry ----------
// Mirror of onReconnect for UI that must react to connection loss (e.g. the
// friends chat modal's "reconnecting" bar + disabled input, spec §7).
// eslint-disable-next-line no-var
var disconnectCallbacks = disconnectCallbacks || [];

export function onDisconnect(callback) {
  if (!disconnectCallbacks) disconnectCallbacks = [];
  disconnectCallbacks.push(callback);
}

// ---------- Reconnection state ----------
// No hard limit on attempts - this is a desktop app; the connection should
// always recover from sleep / wake, network changes, or server restarts.
//
// 断连风暴修复批（2026-11-04）：退避**不再**因握手成功而清零（旧口径见
// wsBackoff.js 头注）——清零判据改为「这条连接活够了 STABLE_CONN_MS」。
// flap 形态（开得起来、2–9s 必死）因此逐拍升档直到 30s 封顶，重连频率随着
// 故障持续而下降，而不是恒定 2–3s 一直弹横幅。
let reconnectAttempts = 0;
let reconnectTimer = null;
/** 本次连接握手成功时刻（0 = 尚未成功过）；与 reconnectAttempts 配对使用。 */
let connOpenedAt = 0;

function reconnectDelay() {
  return backoffDelayMs(reconnectAttempts);
}

function scheduleReconnect() {
  if (reconnectTimer) return; // already scheduled
  const delay = reconnectDelay();
  reconnectAttempts++;
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    connect();
  }, delay);
}

/** Force immediate reconnect, skipping exponential backoff. */
export function forceReconnect() {
  if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
  // 显式动作（唤醒探针判死／用户点重连）⇒ 归零是人给的意图，不走 flap 判据。
  reconnectAttempts = 0;
  connOpenedAt = 0;
  // Close the old connection cleanly before opening a new one - prevents orphan sockets.
  if (state.ws) {
    try { state.ws.onclose = null; state.ws.close(); } catch (_) {}
    state.ws = null;
  }
  connect();
}

// ---------- Send ----------
// 观察项① 收口（hotupdate 批 3 · G6；批 1 判词裁「可接受 / 留后续，建议批 3 落地进度面
// 时一并收口」）：连接未开时 sendWs **静默丢弃**（无报错、无队列、无回调）——点击
// 「立即更新」/「重启」时该帧直接消失，界面停在「更新中…」。
//
// 本批收口形态 = **有界 pending 队列**（二选一中的队列案）：未连接 ⇒ 入队；连接开启时
// 按序补发。🔴 生效面 = 本函数这一个**单点**，因此对 ALL WS 命令一致（不是给「立即更新」
// 开的特例——没有任何命令/按键白名单）。
// 边界（逐条）：① 容量 100，溢出丢**最旧**（有界，防长时间离线导致内存无界增长）；
// ② 补发在 onopen 里**先于**既有引导命令（用户显式意图优先；引导命令自带幂等语义，
//    后发无副作用）；③ 补发中途发送异常 ⇒ 该项退回队首、停止本轮补发（保序），剩余项
//    留到下一次 open。读取面 `pendingSendCount()` 只作诊断读数。
const PENDING_SEND_CAP = 100;
let pendingSends = [];

/** 现读 pending 队列长度（诊断/验证读数；不改变发送语义）。 */
export function pendingSendCount() {
  return pendingSends.length;
}

/** 补发队列内容快照（诊断/spec 只读；返回帧本体，不改变队形与语义）。 */
export function pendingSendsSnapshot() {
  return pendingSends.map((item) => (item && item.__nfQueued === 1 ? item.msg : item));
}

/** 连接开启后按序补发 pending 队列（仅由 onopen 调用一次）。
 *  resend-dedup 批（修复批 #569）幂等契约：本函数**无条件按序补发**是「真未送达
 *  ⇒ 补送不丢」的承担腿（离线入队的帧从未被写过任何 socket ⇒ 必然未送达），
 *  行为保持不变；「已送达还重发」的抑制**不在这一层**——WS 无应用层 ack，本层
 *  无从判定送达，判定单点 = 服务端 clientMessageId 去重（AgentActor
 *  recentMessageIds 命中 ⇒ 丢弃 + `messageDuplicate` 回执）。因此：用户输入帧
 *  （content 帧 / 排队 drain / 立即发送）的幂等键在 input.js 生成并**跨重发稳定**
 *  （同一条逻辑消息一个 id），重发因此天然无害；ping 等控制帧重发无副作用。 */
function flushPendingSends() {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
  while (pendingSends.length > 0) {
    const item = pendingSends.shift();
    // 队列项形态 = {__nfQueued:1, msg, onSent?}（sendWs 唯一入队口）。
    const queued = item && item.__nfQueued === 1;
    const msg = queued ? item.msg : item;
    try {
      state.ws.send(typeof msg === 'string' ? msg : JSON.stringify(msg));
      if (queued && typeof item.onSent === 'function') {
        try { item.onSent(); } catch (e) { console.error('[ws] queued onSent callback error:', e); }
      }
    } catch (e) {
      console.error('[ws] pending send failed - keeping it at the head of the queue:', e);
      pendingSends.unshift(item);
      return;
    }
  }
}

/** Sensitive one-shot requests must never enter the reconnect queue. */
export function sendWsIfOpen(msg) {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return false;
  state.ws.send(typeof msg === 'string' ? msg : JSON.stringify(msg));
  return true;
}

/**
 * @param {WSOutgoingMessage | string} msg
 * @param {{ onSent?: () => void }} [opts] 入队项的补发成功回调（答复帧「待发送 ⇒
 *   已发出」的卡面收口唯一入口；直发路径不回调——调用方已同步拿到 true）。
 * @returns {boolean} true = 已写入 socket；false = 已入有界补发队列（**不是丢弃**）
 */
export function sendWs(msg, opts) {
  if (state.ws && state.ws.readyState === WebSocket.OPEN) {
    state.ws.send(typeof msg === 'string' ? msg : JSON.stringify(msg));
    return true;
  }
  // 未连接 ⇒ 入有界队列（不静默丢弃）。溢出丢最旧。
  pendingSends.push({
    __nfQueued: 1,
    msg,
    onSent: opts && typeof opts.onSent === 'function' ? opts.onSent : null,
  });
  while (pendingSends.length > PENDING_SEND_CAP) pendingSends.shift();
  return false;
}

/** 补发队列的受控冲刷（spec 缝 2026-12-12 批 ③）：入队语义无需等真重连即可验证。 */
export function _flushPendingSendsForTest() {
  flushPendingSends();
}

/**
 * 把一帧直接喂给**真实**入站派发体（spec 缝 2026-12-12 批 · 主根因）：用例无需
 * 握手即可断言「别的会话帧到达后 activeView 是否被还原 / 用户手势是否仍有效」。
 * @param {object|string} msg
 * @returns {boolean} 恒为 true（派发体是模块级实现，永在）
 */
export function _dispatchFrameForTest(msg) {
  handleInboundFrame({ data: typeof msg === 'string' ? msg : JSON.stringify(msg) });
  return true;
}

/** 入站帧派发体（2026-12-12 批：从 connect 的闭包提到模块级 —— 派发语义逐字不变，
 *  但用例无需真握手即可驱动；见 spec 缝 `_dispatchFrameForTest`）。 */
function handleInboundFrame(e) {
  // 大帧渲染遮蔽（perf 台账 922 号）：超大帧（historyPage 大页等）的
  // JSON.parse + 处理器同步段本身就是一次主线程长任务 —— 与其让宽限定时器
  // 在阻塞结束前先到（miss 记一笔假账），不如把这段如实标记为渲染在途。
  // try/finally 保证异常路径也退门；小帧零额外开销（一次 length 比较）。
  const bigFrame = typeof e.data === 'string' && e.data.length > HB_BIG_FRAME_GATE_CHARS;
  if (bigFrame) renderGateBegin();
  try {
    const msg = JSON.parse(e.data);

    // 通道活性水位（freezetimeout B2 · 施工图 §4.2③）：收到**任何**入站帧 = 这条
    // 通道还活着，是 busy 看门在阶梯到点时可用的唯一独立活性证据。必须在下面各
    // early-return（pong 等）之前推进。
    state.lastWsInboundAt = Date.now();

    // Pong reply - clear pending flag (used by heartbeat + wake detection)
    if (msg.type === 'pong') {
      state.pendingPong = false;
      hbMisses = 0;
      shelteredMisses = 0;   // 传输遮蔽窗计数随活性证据清零（本地回路短路批）
      if (hbPingAt) {
        const rtt = Date.now() - hbPingAt;
        hbPingAt = 0;
        // 衰减保留：连续正常心跳会把一次性抖动收回 5s 底限。
        hbMaxRttMs = Math.max(rtt, Math.round(hbMaxRttMs * 0.5));
      }
      return;
    }

    // 控制台单实例四修批（2026-10-29 作者令 · 隐私面）：被顶出态（consoleSuperseded，
    // 唯一写点 = takeoverModal.js）一律不渲染新内容帧——服务端已对该会话连接断喂
    // （ConsoleTakeover.gateFrame），此处前端兜底（旧引擎 / 本连接直发帧）。放行
    // 白名单 = 接管协议帧（takeover 重弹 / takeoverResult 裁决 / consoleRecovery 自愈
    // 提示 / consoleRecoveryClear 撤自愈卡 / takeoverClear 撤接管卡）。放在 pong 之后：
    // 通道活性水位（lastWsInboundAt）已推进，心跳面不受影响。
    if (state.consoleSuperseded && msg.type !== 'takeover' && msg.type !== 'takeoverResult' && msg.type !== 'consoleRecovery' && msg.type !== 'takeoverClear') {
      return;
    }

    if (durableTaskFrameObserver?.(msg)) return;

    // ── BUG 6 fix: save/restore activeView ────────────────────────────
    // activeView is a module-global (chatView.js). The bg-agent/flow
    // interceptors below call setActiveView() to render into popup ChatViews,
    // which would otherwise leak into subsequent rendering within the same
    // event-loop tick. Snapshot here and restore after each interceptor
    // branch so popup rendering never disturbs the user's current view.
    const savedView = activeView;

    // ── Ask dock: per-file ask sessions route to the dock ──────────────
    // (ask-* sessionIds are never the active main session; handled BEFORE
    // the session filter so the dock lane never touches the main view.)
    if (msg.sessionId && typeof msg.sessionId === 'string' && msg.sessionId.startsWith('ask-')
        && (askFrameSink || askFrameSinks.size)) {
      try { askFrameSink?.(msg); } catch (e) { console.error('[ws] ask handler error for', msg.type, ':', e.message); }
      // 旁听者（gitviz 分支管理问答）：各自只吃自己前缀的会话，异常不得影响主消费者。
      for (const fn of askFrameSinks) {
        try { fn(msg); } catch (e) { console.error('[ws] ask旁听 error for', msg.type, ':', e.message); }
      }
      setActiveView(savedView);
      return;
    }

    // ── fm session bridge: friend_event fan-out to the conv's ChatView ──
    // P12 阶段 1（纯增件）：帧镜像投给会话桥视图后**继续走既有路由**——
    // friend_event 是 GLOBAL 帧（无 sessionId），下面 :1584 起的 view 路由对它
    // 本来就是「view=null + 保 activeView」，数据腿（handlers.friend_event →
    // messages.js onFriendEvent）不在这里 return 的前提下原样执行。桥通道
    // 自带 try/catch（bridge 侧异常不得拖垮数据腿），且不碰 activeView。
    if (msg.type === 'friend_event' && fmFrameSink) {
      try { fmFrameSink(msg); } catch (e) { console.error('[ws] fm bridge error for', msg.event, ':', e.message); }
    }

    // ── Message filtering ────────────────────────────────────────────
    // GLOBAL/TERMINAL/STREAM sets are module-level (see top of file) for O(1)
    // lookup and to avoid per-message allocation.
    // Sub-agent frames (nodeSessionId present) must NOT be gated on sessionId:
    // NodeRunner's routeSubagentWsSend leaves sessionId = the sub-agent's OWN id
    // (emitInjectedUserEvent already stamped it), while DelegateTool's routeWsSend
    // overwrites sessionId with the PARENT's. Every node-/dispatcher- live frame is
    // therefore dropped here, so a running sub-agent's popup shows history only
    // until the agent finishes and its ui.json lands on disk.
    // Exempt them; the owning window is decided downstream (bg-agent step
    // interceptor + the injected-bubble ownership gate in main.js).
    // Frames WITHOUT nodeSessionId evaluate this condition exactly as before —
    // same operands in the same order, one extra final operand.
    if (state.activeSessionId && msg.sessionId && msg.sessionId !== state.activeSessionId &&
        !GLOBAL_MSG_TYPES.has(msg.type) && !TERMINAL_MSG_TYPES.has(msg.type) &&
        !STREAM_MSG_TYPES.has(msg.type) &&
        !msg.nodeSessionId) {
      return;
    }

    // ── View routing ─────────────────────────────────────────────────
    // Find the ChatView that displays this session. Set it as activeView
    // so rendering functions target the correct window. The pre-message
    // binding is restored after the dispatch (see the guarded restore below
    // the handler loop): rendering functions only need the routed view for
    // the SYNCHRONOUS span of the dispatch, while user gestures must never
    // be left looking at another session's view (author 2026-12-12 主根因).
    let view = findViewBySessionId(msg.sessionId);
    // Messages without sessionId default to primary view (e.g. 'thinking'
    // events that use msg.sessionId || activeSessionId internally).
    if (!view && !msg.sessionId && !GLOBAL_MSG_TYPES.has(msg.type)) {
      view = chatViews.primary || null;
    }
    // Global messages (serverConfig, sessionList, configData…) are app-wide
    // and carry no sessionId — they must NOT null the current view. Before
    // this guard, every serverConfig broadcast called setActiveView(null),
    // tearing down the active window after any config save (STT/freeze
    // echo). Keep the pre-message view for them.
    const routedView = (msg.sessionId || !GLOBAL_MSG_TYPES.has(msg.type)) ? (view || null) : savedView;
    setActiveView(routedView);

    // ── Background-agent popup: intercept events with nodeSessionId ─────
    // Delegate sub-agent events carry nodeSessionId (injected by DelegateTool's
    // routeWsSend - the "delegate-" prefix is backend protocol). Route them
    // to the bg-agent popup's ChatView.
    // Checked BEFORE flowStepInterceptor because both use nodeSessionId —
    // bg-agent IDs start with "delegate-"/"subtask-" so we can distinguish.
    if (msg.nodeSessionId && isBgAgentId(msg.nodeSessionId) && bgAgentStepInterceptor && bgAgentStepInterceptor(msg)) {
      const converted = convertAgentEvent(msg);
      if (converted) {
        const convList = handlers[converted.type];
        // Gating EXEMPT (regression fix): Delegate/SubTask sessions are
        // ephemeral - the backend only persists their ui.json at completion,
        // so getHistory returns empty while the sub-agent is still running.
        // Before hidden-view gating, live events rendered into the hidden
        // popup container and masked that gap; gating made the popup blank.
        // Render live (pre-gating behavior). Memory stays bounded via
        // cleanupBgAgentView's post-done TTL + the stepViews LRU cap.
        const convView = activeView;
        if (convList) for (const h of convList.slice()) {
          try { h(converted, convView); }
          catch (e) { console.error('[ws] bg-agent handler error for', converted.type, ':', e.message); }
        }
      }
      // Also dispatch the original event (for bg-agent indicator status, etc.)
      const origView = activeView;
      const list = handlers[msg.type];
      if (list) for (const h of list.slice()) {
        try { h(msg, origView); }
        catch (e) { console.error('[ws] bg-agent handler error for', msg.type, ':', e.message); }
      }
      setActiveView(savedView); // restore pre-message view (BUG 6)
      return;
    }

    // ── Team agent events: convert + route to the agent's popup ──
    // MailTool.activateAgent stamps Mail-activated team agent events with
    // nodeSessionId = "team-<sessionId>". Convert them to standard chat
    // events (agentTextDelta → textDelta, etc. - same as the flow/delegate
    // branches below) and route them to the popup ChatView. The popup is
    // registered under the BARE sessionId, so strip the
    // prefix before converting/looking up. Must NOT fall through to the
    // flow interceptor below - its ensureStepView would key on the
    // prefixed id and never match the popup.
    if (msg.nodeSessionId && msg.nodeSessionId.startsWith('team-')) {
      const bareSid = msg.nodeSessionId.replace(/^team-/, '');
      const teamView = findViewBySessionId(bareSid) || null;
      setActiveView(teamView);
      // Management panel (2026-08-22): the team branch routes converted
      // events itself, but the popup's status footer still needs the raw
      // lifecycle meta (running/thinking/tool/stuck-clear) — apply it here.
      if (teamMetaApplier) teamMetaApplier(msg);
      const converted = convertAgentEvent({ ...msg, nodeSessionId: bareSid });
      if (converted) {
        const convList = handlers[converted.type];
        const convView = streamDispatchView(teamView);
        if (convList) for (const h of convList.slice()) {
          try { h(converted, convView); }
          catch (e) { console.error('[ws] team handler error for', converted.type, ':', e.message); }
        }
      }
      // Also dispatch the original event (status tracking, delegate
      // indicator, stream timeouts) with the pre-routed view.
      const teamList = handlers[msg.type];
      if (teamList) for (const h of teamList.slice()) {
        try { h(msg, view); }
        catch (e) { console.error('[ws] team handler error for', msg.type, ':', e.message); }
      }
      setActiveView(savedView); // restore pre-message view (BUG 6)
      return;
    }

    // ── Flow agent popup: intercept events with nodeSessionId ────
    // Flow agent events carry nodeSessionId (injected by FlowAgentActivator).
    // Route them to the agent's hidden ChatView for the popup.
    // They must NOT render into the primary chat view.
    if (msg.nodeSessionId && flowStepInterceptor && flowStepInterceptor(msg)) {
      // interceptFlowStep already set activeView to the flow ChatView.
      // Convert agent* events to standard chat events so chat.js
      // rendering functions (textDelta, toolStart, toolEnd, done, etc.)
      // render into the popup's ChatView just like the main chat window.
      const converted = convertAgentEvent(msg);
      if (converted) {
        const convList = handlers[converted.type];
        // Hidden popup → view=null: accumulate state buffers only, no DOM.
        const convView = streamDispatchView(activeView);
        if (convList) for (const h of convList.slice()) {
          try { h(converted, convView); }
          catch (e) { console.error('[ws] handler error for', converted.type, ':', e.message); }
        }
      }
      // Also dispatch the original event (for status tracking, etc.)
      // Interactive events keep the real view (render into hidden container).
      const origView = (msg.type === 'askUser' || msg.type === 'askPermission') ? activeView : streamDispatchView(activeView);
      const list = handlers[msg.type];
      if (list) for (const h of list.slice()) {
        try { h(msg, origView); }
        catch (e) { console.error('[ws] handler error for', msg.type, ':', e.message); }
      }
      setActiveView(savedView); // restore pre-message view (BUG 6)
      return;
    }

    // Dispatch to handlers
    const list = handlers[msg.type];
    if (list) for (const h of list.slice()) {
      try { h(msg, view); }
      catch (e) { console.error('[ws] handler error for', msg.type, ':', e.message); }
    }

    // ── BUG 6 fix (2026-12-12 主根因批): restore the pre-message view ─────
    // The routed view is a DISPATCH-TIME binding only. Without this restore a
    // frame of another session left activeView at that session's view — or at
    // null when no ChatView shows it — for as long as that traffic kept
    // arriving, so the user's own window lost every gesture handler that read
    // the global (引用/附件引用/卡片注入/牌窗本地腿; see chatView.js
    // viewForUserAction). Guard: only revert a value WE installed — a handler
    // that switched views itself (e.g. openConversation) keeps its choice.
    if (activeView === routedView) setActiveView(savedView);

  } catch (err) {
    console.error('[ws] message parse error:', err);
  } finally {
    if (bigFrame) renderGateEnd();
  }
}

// ---------- Connect ----------
// The WS handshake authenticates with the HttpOnly session cookie — the live
// credential since phase 3b (stage D removed the legacy credential rails
// server-side). One cheap same-origin authcheck fetch fires before the first
// WebSocket attempt so the B' retirement hook runs the moment the session
// cookie is VERIFIED working:
//   204 + rail header `session` → purge the long-lived credential copies;
//   anything else → inconclusive or diagnostic; the handshake itself is the
//              authoritative probe, and a rejected one lands on the
//              paste-ticket entry (see onclose).
let authProbePromise = null;
let authProbeSettled = false;

// Phase 3b stage B' (plan §6.6): once the HttpOnly session cookie has VERIFIED
// (probe 204 + rail header `session`), the long-lived localStorage token and
// the non-HttpOnly legacy cookie are copies that can be retired — this flag
// records that the purge ran and suppresses every later re-write of them for
// the rest of the page lifecycle (the cookie rewrite below).
let longLivedPurged = false;
// Stage B: the paste-ticket entry is shown at most once per page (a rejected
// handshake then keeps reconnecting silently behind the modal).
let ticketEntryShown = false;

// Probe target: GET /api/nf-authcheck — validated by the unified GatewayAuth
// criterion (session cookie; Bearer for non-browser clients), so a bare
// same-origin fetch exercises exactly the cookie path the WS handshake relies
// on. Semantics are unambiguous: valid credential → 204, invalid → 403. The
// endpoint touches zero disk and has no other side effect.
//
// (Historical: this used to point at a bare GET /api/nf-file and read
// "400 = missing path ⇒ cookie works"; once the read endpoint went
// ticket-only, a credential-less request answered 401 — the same status a
// broken cookie produces — so the probe moved to the dedicated authcheck
// endpoint.)
function probeCookieAuth() {
  return fetch('/api/nf-authcheck', {
    credentials: 'same-origin',
    cache: 'no-store',
    signal: AbortSignal.timeout(3000),
  }).then(resp => {
    if (resp.status === 204 && !longLivedPurged) {
      // Stage B' trigger (plan §6.6): the server answers the read-only rail
      // header on every 204. ONLY `session` means the HttpOnly session cookie
      // is verified working — the one moment retiring the long-lived copies
      // cannot cut a live credential (same-origin fetch rides the session
      // from here on). The other rail value (bearer) is diagnostic and
      // deliberately not consumed.
      if (resp.headers.get(`x-${brand.lowerName}-credential`) === 'session') {
        purgeLongLivedCopies();
        // 会话保活腿（session TTL 批 2026-10-21）：首次证实已入座（204 +
        // rail=session）即武装 1h 一拍的 authcheck 保活（稳定性批 2026-10-26
        // 收紧，原 12h）——健康长命标签页在
        // 零 reload 期间也持续拉动服务端滑动窗与浏览器 cookie Max-Age 双续
        //（30d 绝对上限 / 7d 闲置窗，GatewaySessionStore）。幂等。
        armSessionKeepalive();
      }
    }
  }).catch(() => { /* inconclusive - proceed */ });
}

// Remove the long-lived credential copies (plan §6.6): the branded
// localStorage key, the branded non-HttpOnly cookie (both attribute
// variants — same-name-different-attrs are separate jar entries a plain
// write cannot replace), and — on rebrand day — the hardcoded legacy
// `nebflow_token` spelling, so the "no nebflow_token in the jar" assertion
// holds under every brand. Never touches the HttpOnly session cookie, so
// the WS handshake (session rail) has no empty-jar window.
function purgeLongLivedCopies() {
  const gone = '; expires=Thu, 01 Jan 1970 00:00:00 GMT';
  const purgeCookie = (name) => {
    document.cookie = `${name}=; path=/${gone}`;
    document.cookie = `${name}=; path=/; domain=${location.hostname}${gone}`;
  };
  try { localStorage.removeItem(key('token')); } catch (e) { /* storage unavailable */ }
  purgeCookie(TOKEN_COOKIE);
  if (TOKEN_COOKIE !== 'nebflow_token') {
    purgeCookie('nebflow_token');
    try { localStorage.removeItem('nebflow_token'); } catch (e) { /* storage unavailable */ }
  }
  longLivedPurged = true;
}

// Stage B (plan §6.5): the paste-ticket entry replaces the old "reopen with
// the tokenized startup URL" fallback (that URL no longer exists — the
// startup link carries no token). Both degraded shapes (no credential /
// stale credential) land here: the user pastes a one-time console ticket
// (`nebflow token`) and the redemption face (?ticket=) exchanges it for an
// HttpOnly session cookie. Minimal card on purpose — the unified
// signed-out-card redesign belongs to period 4.
function showTicketEntry() {
  if (ticketEntryShown) return;
  ticketEntryShown = true;
  // WS 握手 403 且静默重座失败 ⇒ 浏览器缺少有效会话 cookie（即使宿主守护进程
  // `st.loggedIn === true`，也不应弹出「个人资料」浮层遮挡界面，而应直接走
  // 官网个人主页入口重铸一次性票据；隔离实例由 officialSite 隔离闸拦截）。
  // 动态 import 保持 ws.js ↔ activityBar.js 无模块环（同 micOrb 模式）。
  import('./activityBar.js').then((m) => m.openOfficialProfile()).catch(() => {});
}

// Silent host-session re-establishment (same-origin console). The relay's own
// session outlives the host's in-memory session store (every host restart
// wipes it), but the WS bridge's second leg forwards the browser's cookies to
// the host's local face — so a live relay session alone still fails the
// handshake. Before surfacing any login face, re-run the portal's own cycle
// same-origin: mint a fresh one-time ticket for the bound host (the relay
// issues it over the live tunnel) and navigate to its consoleUrl — the host
// redeems the ticket and the relayed Set-Cookie re-seats the host session;
// the reload then connects on its own.
//
// Two-plane discipline (2026-10-21 诊断修复批): a tunneled console answers to
// TWO independent session planes — the relay ingress (every /api/* and /ws
// admission is gated by the relay's own login; a dead relay session 403s at
// the ingress BEFORE the host is ever reached) and the host session store
// (wiped by every host restart). A refusal here can therefore mean either
// plane. When the portal-status leg itself is refused, probe the relay's
// PUBLIC /api/auth/login-config: on a hit, navigate to the relay's own login
// leg (/api/auth/login?return_to=<here>) — that is the ONLY login that can
// restore the ingress plane; the host-PKCE account entry cannot (it mints a
// host session the ingress still refuses), so falling through to it here
// produced the "logged in but everything still 403" trap. Direct-LAN consoles
// have no relay (login-config absent) and keep the existing fall-through to
// the login gate. Once-per-page-life guard (sessionStorage): a persistently
// failing host must not turn this into a reload loop.
/**
 * 整页重座目标（弹窗回跳批 2026-11-05）：三条重进腿（自愈重座 / 环回近路 /
 * LAN 近路）共用的单一出口。卡窗页（独立窗 popup）⇒ 补回卡窗契约；主窗 ⇒
 * 逐字返回原 URL（零回归面）。任何异常都退回原 URL（绝不让诊断逻辑拦重座）。
 * @param {string} target consoleUrl / 本机票 URL
 * @returns {string}
 */
function reseatTarget(target) {
  try {
    return resolveReseatTarget(target, readReseatContext(location.search), location.href);
  } catch (_) {
    return target;
  }
}

/**
 * 尝试静默会话重座。
 * @returns {Promise<'navigating'|'offline'|'auth_failed'>}
 */
async function remintHostSessionOutcome() {
  if (isBrowserOffline()) return 'offline';
  // 台账 522 键盘点收尾：GUARD 原 `nebflow_ws_remint_at` 裸字面随品牌迁移失效——
  // 与台账 500 同族迁 `key()`（branding.js 单一真源）。
  // 预览空白修复批 2026-12-05：`ws_remint_at` 这套**独立**30s 闸拆掉，改与
  // sessionGate 的 HTTP 403 自愈腿共用一枚跨 reload 的单飞名额（`takeReseatSlot`
  // 60s）—— 修前两套闸互不知情，同一段会话死亡会让页面导航两次（作者 20:38
  // 手机：20:38:26 与 20:38:31 两条 relay-mint 兑换）。
  if (!takeReseatSlot()) return 'auth_failed';
  try {
    const status = await fetch('/api/portal/status', { credentials: 'same-origin' });
    networkUnreachable = false;
    if (!status.ok) {
      // Ingress-plane refusal (relay session dead/expired): hand the page to
      // the relay's own login leg when this origin serves one. return_to is
      // same-origin validated server-side; an already-logged-in caller is
      // bounced straight back with no provider round trip.
      try {
        const cfg = await fetch('/api/auth/login-config', { credentials: 'same-origin' });
        if (cfg.ok) {
          const back = encodeURIComponent(location.pathname + location.search);
          window.location.href = `/api/auth/login?return_to=${back}`;
          return 'navigating';
        }
      } catch (_) { /* not a relay-served origin — keep the legacy fallback */ }
      return 'auth_failed';
    }
    const boundDeviceId = (await status.json())?.boundHost?.deviceId;
    const tabDeviceId = getActiveDeviceId();
    const deviceId = tabDeviceId || (typeof boundDeviceId === 'string' ? boundDeviceId.trim() : '');
    if (typeof deviceId !== 'string' || deviceId === '') return 'auth_failed';
    if (!tabDeviceId) {
      setDeviceScopeId(deviceId);
      setActiveDeviceId(deviceId);
    }
    const mint = await fetch('/api/portal/console-ticket', {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId }),
    });
    if (!mint.ok) return 'auth_failed';
    const consoleUrl = (await mint.json())?.consoleUrl;
    if (typeof consoleUrl !== 'string' || consoleUrl === '') return 'auth_failed';
    // 旧域回跳批 2026-12-03（作者 12:53「掉线重连误入旧域名 /settings」）：中继 mint
    // 回来的 consoleUrl 是**本控制台**的地址，不是官网地址 —— 只许同源/环回。异源
    // （典型 = 已退役裸域）一律不跟随，落既有失败面（重座不可用 ⇒ 票门/横幅+reload），
    // 用户留在当前控制台而不是被带去别处。判据与边界见 reseatTarget.js 的控制台域闸注：
    // 浏览器导航内部的 302 链本闸拦不住，中继侧才是根治点。
    if (!consoleNavAllowed(consoleUrl, location.href)) {
      console.info('[ws] 重座目标不在控制台域，拒绝跟随');
      return 'auth_failed';
    }
    // 弹窗回跳批：卡窗页重座后仍是卡窗（见 reseatTarget 注）。
    window.location.href = reseatTarget(consoleUrl);
    return 'navigating';
  } catch (_) {
    networkUnreachable = true;
    return 'offline';
  }
}

async function remintHostSessionAndReload() {
  return (await remintHostSessionOutcome()) === 'navigating';
}

// ---------- 静默重座单点（稳定性批 2026-10-26 ·「403 自愈：真失效才引导重登」）──
// HTTP 面的 401/403（sessionGate 统一入口消费）与 WS 握手拒绝（onclose 消费）
// 共用同一条静默自愈链：portal status → console-ticket → consoleUrl 导航重座
// （relay 门真死时走 ingress 自己的登录腿）。此前该链只有 WS 臂可达；HTTP 面
// 403 直接横幅 + reload——「上滑历史/打开大图 403 一发就整页重登」的登出级观感。
// 本出口把链暴露成**单飞**的模块 API：同页并发 403 共享同一次重座尝试（页面
// 随导航卸载，无需复位窗口）；30s 防摆闸仍由 remintHostSessionAndReload 自持。
let reseatInFlight = null;

/**
 * 尝试一次静默会话重座（不弹任何登录面）。返回：
 *   true  = 正在导航（重座链已接管，调用方不得再横幅/reload）；
 *   false = 重座不可用（本地直连源无 portal 面，或链路被拒）——调用方落既有
 *           可见面（sessionGate 横幅 + reload）。
 * @returns {Promise<boolean>}
 */
export function attemptSilentReseat() {
  if (reseatInFlight) return reseatInFlight;
  reseatInFlight = remintHostSessionAndReload().finally(() => {
    // 导航失败（false）时允许后续 403 再试（remint 自带 30s 防摆闸兜底防环）。
    setTimeout(() => { reseatInFlight = null; }, 0);
  });
  return reseatInFlight;
}

// ---------- 本机近路短路（本地回路短路批 2026-10-22 · 诊断修复批）────────────
// 症状：Mac 本机控制台默认经 portal→relay 链路加载（PortalUrl 缺省开门户），
// 本机文件字节（readFile 大帧 / /api/nf-file 流）全走隧道——单条有序隧道流上
// bulk 帧把心跳 pong 饿死 ⇒ 前端 3-miss 自我逐出 ⇒ 「点开大文件就重连」。
// 修法 = 控制台页自检同机近路，命中即跳回 http://127.0.0.1:<port> 本地直连接口
// （文件从此零隧道；relay/远端设备场景探测必败 ⇒ 停留现状，一行不多改）。
//
// 判定链（每步失败都静默停留现状，绝不影响连接）：
//   1. /api/portal/status 可达且有 boundHost.deviceId —— 只有经 relay 加载的
//      控制台才有此面；本地/LAN 直连源 404 ⇒ 跳过（判别源 = 加载路径，不是
//      hostname——同一 LAN 页也可能想看本机有没有网关，但 relay 腿才需要跳）。
//   2. /api/health/loopback-info（鉴权）给本机端口锚；
//   3. 环回探测 http://127.0.0.1:<port>/api/health 并核对 deviceId 一致 ——
//      跨设备/无网关/PNA 拒答 ⇒ 读不到或不等 ⇒ 停留；
//   4. 经 relay 铸一次性 console ticket（复用 remint 的端点），把票挪到
//      环回兑换面跳过去（#522 已保证 http 腿 cookie 不挂 Secure）。
// 防摆闸：module 一次 + sessionStorage 30s（与 remint 同纪律）。
//
// 近路 miss 诊断面（门户身份透传批·方案 B 小刀②，2026-10-28 作者令「为什么没走
// localhost 要可答」）：判定链每一环失败都把** miss 原因**写进 sessionStorage
// `stand_ws_nearpath_loopback_miss`（{at, reason}）+ console.info 一行——排查面从
// 猜测变成可答（Safari PNA 拒答 / deviceId 不等 / 铸票失败各自可辨）。命中不打。
// Safari 探测加固（方案 B 小刀①，同批）：环回探测 host **双试** `127.0.0.1` 与
// `localhost`——Safari 对二者的 PNA/混合内容处理不一致是近路 miss 的头号嫌疑
// （设计 §6.1），首腿失败自动换 host 重试，预算仍各 4s；命中判据不变（deviceId
// 等值），双败才记 miss 停留现状。
// ── 近路批（2026-11-04）根因修复：探针形态 + 闸序 ─────────────────────────────
// 实测台逐闸钉死（reports-evidence/20261104_nearpath-fire/red/FINDINGS.md）：
//   · Chromium 四闸全通（真跳 723/741ms）⇒ **本批不许回归**；
//   · WebKit（Safari 引擎）**死在闸③**：https 页面对 `http://127.0.0.1` 的跨源
//     fetch 是 active mixed content，网络层之前就被拦（`[blocked] … insecure
//     content …`），连 HTTP 状态都拿不到 ⇒ 旧代码只能记 `probe_unreachable`，
//     与「本机没有网关」**不可区分**——这正是旧设计最要命的地方；
//   · 闸链 window 内 presence 行数 = 0（assert-zero-presence PASS）⇒ 与 P2P 无关。
//
// 修法 = 「正证才通过」+「可并行的并起来」，**判据一个字没放宽**：
//
//   A. 闸③ 换正证取得方式（两条腿，顺序固定：先现状腿，抛错才换腿）
//      腿 A = 原 CORS fetch（Chromium 今天就靠它命中，行为逐字保留：
//             200 ∧ `deviceId` 与闸① 全等）；它**抛错**（策略拦截 / 无 CORS 头 /
//             连接被拒——三者本就不可区分）才走腿 B。
//      腿 B = **身份像素**（no-cors `<img>`，WebKit 不拦的被动子资源形态）：
//             请求 `http://<host>:<port>/api/health/loopback-pixel.png?expect=<闸①
//             的 deviceId>`；网关新臂（HealthRoutes.LoopbackPixel）只在「请求从
//             **环回 socket** 进来 ∧ expect == 本机 deviceId」时回一张 5×3 的哨兵
//             PNG，页面读 `img.naturalWidth/Height`（跨源可读，不受 canvas taint
//             限制）比对哨兵尺寸。
//      为什么这张图就是「同机证明」：127.0.0.1/localhost 的 TCP 连接**不可能离开
//      本机**，能在这条连接上答出「我持有你在闸① 拿到的那个 deviceId」的进程，
//      只可能是本机那个引擎 ⇒ **环回请求本身就是证明**（候选 e），`<img>` 是
//      WebKit 里唯一还能发出去的形态（候选 b）。
//      为什么不用导航型判据（候选 a/c 变体）：导航到无人监听的环回端口 = 浏览器
//      错误页，作者明令禁止；本实现里导航只发生在「身份已正证」之后，错误页的
//      唯一来源被结构性消掉。为什么不用本机 https 自签（候选 c）：证书信任是用户
//      手势级一次性动作，未信任态的证书警告页本身就是错误页，且与「无网关」同样
//      不可区分。为什么不用同源反代（候选 d）：门户面在 link-server（独立仓
//      Rust），本仓改不到那一层，本批零行改动。
//      误判面（写死）：
//        ①「被策略拦」vs「本机无网关」页面侧不可区分 —— 无所谓：两者都必须停留
//          隧道腿，方向安全（本实现**永不误跳**，只会误停）；
//        ②同机别的进程占住同一端口：fetch 腿要它答出 deviceId、像素腿要它答出
//          expect 匹配的哨兵图 —— 都要求它先知道本机 deviceId（有本地文件读权限
//          = 已失守，与本批前同一威胁面，未扩大）；
//        ③像素 200 但尺寸不符（占位进程回图）⇒ 记 `pixel_mismatch` 停留，绝不跳；
//        ④跨设备场景在闸① deviceId 与闸③ 全等处天然不成立（见下「同机判据」）。
//
//   B. 闸序：闸① ∥ 闸②（都是同源隧道腿请求，互不依赖；串行 = 白付一程 RTT）；
//      闸④ 铸票**只在闸③ 正证之后**发 —— 远端设备/身份不符场景**绝不铸票**
//      （「不发任何票」是硬判据），所以铸票与探测不并行：再省 ~1 程的代价是回落
//      路径上多一张废票，判据优先。分段计时进 console + sessionStorage
//      （`ws_nearpath_timings`），台子从 consoleLines 直接收数，不进任何载荷。
//
// 同机判据清单（回执③，逐条写死，顺序 = 短路顺序；任一不成立 ⇒ miss + 停留隧道腿）：
//   ① 隧道腿页面判别：`/api/portal/status` 200 ∧ `boundHost.deviceId` 非空——只有
//      经 relay 加载的控制台才有此面（直连/LAN 腿 404 ⇒ 不进链）。
//   ② 引擎自报端口锚：`/api/health/loopback-info`（withAuth）给 1..65535 的 port。
//   ③ 环回侧身份全等：腿 A `http://<host>:<port>/api/health` 的 deviceId == ①的
//      deviceId；腿 B 身份像素 `expect=①的 deviceId` 由网关自比 ∧ 哨兵尺寸全等。
//      环回地址不可能跨机 ⇒ ③ 成立即「同一台机器上的同一个引擎」。
//   ④ 铸票面向同一 device：`POST /api/portal/console-ticket` body.deviceId = ① 的
//      deviceId，2xx ∧ consoleUrl 非空 ∧ 带 `?ticket=`。
//   ⑤ 落地页自证：导航目标 = ③ 里答出身份的那个 host:port（同一监听面）；票在环
//      回腿兑换（引擎侧 origin=relay-mint + one-shot，见 ConsoleTicketRoutes），落
//      错 device 兑换必败 ⇒ 用户看到的是页面自身的失败面，不是本实现的跳转错误页。
//   ⑥ 零 presence：命中路径不咨询 presence/P2P、不调 `/api/neblink/**`（派发侧硬
//      判据；实测台断言闸链窗口 presence 行数 = 0）。
//
// 失效回落（全部 ⇒ noteLoopbackMiss + return false，**不可能出现浏览器错误页**）：
//   被策略拦 / 超时 / 读数缺失 / deviceId 不等 / 像素尺寸不符 / 铸票非 2xx / 任何
//   意外异常。导航只发生在 ③∧④ 全绿的末尾一行。
//
// 可观测（回执④）：hit / miss 各打一次 beacon 到 `/api/health/nearpath-event`
// （hit 在导航前用 sendBeacon —— 导航会掐掉普通 fetch）；reason 用稳定词表；
// sessionStorage `stand_ws_nearpath_loopback_miss` 照旧写（形状仍是 `{at, reason}`，
// 旧取证工具与历史证据链不断）；beacon 端点不在（老引擎 404）/ sendBeacon 返回
// false ⇒ 静默跳过，**绝不影响跳转判定**。
let loopbackSwitchAttempted = false;

const LOOPBACK_PROBE_HOSTS = ['127.0.0.1', 'localhost'];

/** 近路事件上报面（近路批 2026-11-04；契约 = 引擎侧 NearPathStats）。 */
const NEARPATH_EVENT_PATH = '/api/health/nearpath-event';
/** 身份像素（闸③ 腿 B）：路径与哨兵尺寸与 HealthRoutes.LoopbackPixel 双写，改动须成对。 */
const NEARPATH_PIXEL_PATH = '/api/health/loopback-pixel.png';
const NEARPATH_PIXEL_W = 5;
const NEARPATH_PIXEL_H = 3;
const NEARPATH_PIXEL_TIMEOUT_MS = 4000;

/**
 * 近路事件 beacon（观测面；任何失败静默 —— 绝不影响跳转判定）。
 * reason 词表（稳定 token，引擎侧归一化 `^[a-z0-9_.:-]{1,64}$`）：
 *   hit  : `fetch`（腿 A 命中）/ `pixel`（腿 B 命中）
 *   miss : `portal_status_http_<n>` `portal_status_unreachable` `no_bound_host`
 *          `loopback_info_http_<n>` `loopback_info_unreachable` `no_loopback_port`
 *          `probe_unreachable` `probe_http_<n>` `pixel_mismatch` `device_mismatch`
 *          `mint_http_<n>` `mint_unreachable` `mint_no_url` `mint_no_ticket`
 *          `nearpath_error`
 */
function nearPathEvent(event, reason, port) {
  try {
    const payload = { event, reason };
    if (Number.isInteger(port) && port > 0) payload.port = port;
    if (typeof navigator !== 'undefined' && typeof navigator.sendBeacon === 'function') {
      navigator.sendBeacon(NEARPATH_EVENT_PATH, JSON.stringify(payload));
    }
  } catch (_) { /* 观测面永不影响判定 */ }
}

/**
 * 近路 miss 原因曝光（sessionStorage 诊断键 + console 一行 + miss beacon；命中不写）。
 * `reason` 同时是 sessionStorage 里的原文（历史证据链格式，可带 host 明细）；
 * `beaconReason` 是干净 token（缺省同 reason）。
 */
function noteLoopbackMiss(reason, beaconReason) {
  try {
    sessionStorage.setItem(
      key('ws_nearpath_loopback_miss'),
      JSON.stringify({ at: Date.now(), reason })
    );
  } catch (_) { /* 内存态即可 */ }
  console.info(`[nearpath] loopback probe miss: ${reason}`);
  nearPathEvent('miss', beaconReason || reason);
}

/** 分段计时读数（console 一行 + sessionStorage；台子从 consoleLines 直接收数）。 */
function noteNearPathTimings(seg) {
  console.info(
    `[nearpath] timings g1=${seg.g1Ms}ms g2=${seg.g2Ms}ms probe=${seg.probeMs}ms ` +
      `mint=${seg.mintMs}ms total=${seg.totalMs}ms leg=${seg.leg || '-'}`
  );
  try { sessionStorage.setItem(key('ws_nearpath_timings'), JSON.stringify(seg)); } catch (_) {}
}

/**
 * 闸③ 腿 B：身份像素探针（`<img>`，no-cors 被动子资源）。
 * 判据：onload ∧ naturalWidth === 5 ∧ naturalHeight === 3（哨兵尺寸）⇒ 'ok'。
 * onload 但尺寸不符 ⇒ 'mismatch'（有进程答图，但不是本机网关的哨兵；绝不跳）。
 * onerror / 超时 ⇒ 'unreachable'（被策略拦 or 无人监听 —— 不可区分，两者都停留）。
 * 不怕「mixed image 被升级成 https」（Chromium 的 auto-upgrade）：127.0.0.1 是
 * potentially trustworthy origin，按规范不构成 mixed content；即便某版本升级，
 * 结果也只是 onerror ⇒ 'unreachable' ⇒ 停留 —— 本腿只在 fetch 已抛错时才走，
 * 与改动前同结论，不产生新失败面。
 * @param {string} host
 * @param {number} port
 * @param {string} expectId 闸① 的 boundHost.deviceId（网关侧自比）
 * @returns {Promise<'ok'|'mismatch'|'unreachable'>}
 */
function probeLoopbackPixel(host, port, expectId) {
  return new Promise((resolve) => {
    try {
      const img = new Image();
      let settled = false;
      const settle = (verdict) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        img.onload = null;
        img.onerror = null;
        try { img.src = ''; } catch (_) { /* 卸载不关心 */ }
        resolve(verdict);
      };
      const timer = setTimeout(() => settle('unreachable'), NEARPATH_PIXEL_TIMEOUT_MS);
      img.onload = () => settle(
        img.naturalWidth === NEARPATH_PIXEL_W && img.naturalHeight === NEARPATH_PIXEL_H ? 'ok' : 'mismatch'
      );
      img.onerror = () => settle('unreachable');
      img.referrerPolicy = 'no-referrer';
      img.src = `http://${host}:${port}${NEARPATH_PIXEL_PATH}` +
        `?expect=${encodeURIComponent(expectId)}&v=${Date.now()}`;
    } catch (_) {
      resolve('unreachable');
    }
  });
}

/** 闸① 回执（`/api/portal/status`）：判别式 `ok` 收敛成功/失败两支——
 *  成功带 deviceId、失败带 reason。对侧字段声明为**可选**而非缺席，是因为本仓
 *  checkJs 跑在 `strict:false`（无 strictNullChecks）下：该配置里 `if (!r.ok)` 的
 *  假分支**不做判别式收敛**（falsy 收敛依赖 strictNullChecks），写成两支互斥的
 *  类型别名会让「失败支读 reason」这句合法代码报 TS2339。运行时形状不变：
 *  每个回执只带自己那侧的字段，缺省键仍是 undefined。 */
/** @typedef {{ok:true, deviceId:string, reason?:string} | {ok:false, reason:string, deviceId?:string}} Gate1Result */
/** 闸② 回执（`/api/health/loopback-info`）：同款判别式，成功带 port。 */
/** @typedef {{ok:true, port:number, reason?:string} | {ok:false, reason:string, port?:number}} Gate2Result */

/**
 * 判定当前控制台是否处于「本机/本地直连」源（`http:` 或环回主机 `localhost` / `127.0.0.1` / `[::1]`）。
 * 本机本地状态下绝不因 NebLink 断连/重连或近路探测触发整页跳转/reload。
 * @param {Location | { protocol?: string, hostname?: string } | null} [loc]
 * @returns {boolean}
 */
export function isLocalConsoleOrigin(loc = typeof location !== 'undefined' ? location : null) {
  try {
    if (!loc) return false;
    if (loc.protocol === 'http:') return true;
    const host = String(loc.hostname || '').toLowerCase();
    return host === 'localhost' || host === '127.0.0.1' || host === '::1' || host === '[::1]';
  } catch (_) {
    return false;
  }
}

function isAlreadyLocalOrigin() {
  return isLocalConsoleOrigin();
}

async function attemptLoopbackNearPath() {
  if (isAlreadyLocalOrigin()) return false;
  if (loopbackSwitchAttempted) return false;
  loopbackSwitchAttempted = true;
  const GUARD = key('ws_nearpath_at');
  let last = 0;
  try { last = Number(sessionStorage.getItem(GUARD)) || 0; } catch (_) {}
  if (Date.now() - last < 30000) return false;
  try { sessionStorage.setItem(GUARD, String(Date.now())); } catch (_) {}

  const nowMs = () => ((typeof performance !== 'undefined' && performance.now) ? performance.now() : Date.now());
  const t0 = nowMs();
  const seg = { g1Ms: -1, g2Ms: -1, probeMs: -1, mintMs: -1, totalMs: -1, leg: '' };
  const stamp = () => Math.round(nowMs() - t0);
  const fail = (storageReason, beaconReason) => {
    seg.totalMs = stamp();
    noteLoopbackMiss(storageReason, beaconReason);
    noteNearPathTimings(seg);
    return false;
  };

  try {
    // ── 闸① ∥ 闸②（同源隧道腿，互不依赖；串行 = 白付一程 RTT）──────────────
    const gate1P = fetch('/api/portal/status', {
      credentials: 'same-origin', cache: 'no-store', signal: AbortSignal.timeout(5000),
    }).then(async (r) => {
      if (!r.ok) return { ok: false, reason: `portal_status_http_${r.status}` };
      const id = (await r.json().catch(() => null))?.boundHost?.deviceId;
      if (typeof id !== 'string' || id === '') return { ok: false, reason: 'no_bound_host' };
      const tabDev = getActiveDeviceId();
      if (tabDev && tabDev !== id) return { ok: false, reason: 'tab_device_mismatch' };
      if (!tabDev) setActiveDeviceId(id);
      return { ok: true, deviceId: id };
    }).catch(() => ({ ok: false, reason: 'portal_status_unreachable' }));

    const gate2P = fetch('/api/health/loopback-info', {
      credentials: 'same-origin', cache: 'no-store', signal: AbortSignal.timeout(5000),
    }).then(async (r) => {
      if (!r.ok) return { ok: false, reason: `loopback_info_http_${r.status}` };
      const p = (await r.json().catch(() => null))?.port;
      if (!Number.isInteger(p) || p <= 0 || p > 65535) return { ok: false, reason: 'no_loopback_port' };
      return { ok: true, port: p };
    }).catch(() => ({ ok: false, reason: 'loopback_info_unreachable' }));

    // 回执收敛点：两条腿的 `{ok, ...}` 契约在 Gate1Result / Gate2Result 单点声明
    // （`ok` 分支对象字面量在 .then 里会被放宽成 boolean，故在此显式收敛到 typedef）。
    const [g1, g2] = /** @type {[Gate1Result, Gate2Result]} */ (await Promise.all([gate1P, gate2P]));
    seg.g1Ms = stamp();
    seg.g2Ms = stamp();
    // 原因归属按闸序（① 先于 ②）：两闸同拍失败时给上游闸的原因，词表与历史证据一致。
    if (!g1.ok) return fail(g1.reason);
    if (!g2.ok) return fail(g2.reason);
    const deviceId = g1.deviceId;
    const port = g2.port;

    // ── 闸③：环回身份（正证才通过；腿 A 现状腿 → 抛错才换腿 B）──────────────
    let probeHost = '';
    let probeLeg = '';        // 'fetch' | 'pixel'
    let reachedStatus = 0;    // 任一 host 拿到的 HTTP 状态（⇒ 不是被策略拦）
    let pixelMismatch = false;
    for (const host of LOOPBACK_PROBE_HOSTS) {
      let blocked = false;
      try {
        const candidate = await fetch(`http://${host}:${port}/api/health`, {
          signal: AbortSignal.timeout(4000), cache: 'no-store',
        });
        if (candidate.ok) {
          const probeId = (await candidate.json().catch(() => null))?.deviceId;
          if (probeId !== deviceId) {
            seg.probeMs = stamp();
            return fail(`device_mismatch (${host})`, 'device_mismatch');
          }
          probeHost = host;
          probeLeg = 'fetch';
          break;
        }
        reachedStatus = candidate.status;   // 到 HTTP 层 ⇒ 没被策略拦，无需像素腿
      } catch (_) {
        blocked = true;                     // 策略拦截 / 连接被拒 / 主机不可达 —— 不可区分
      }
      if (blocked) {
        const px = await probeLoopbackPixel(host, port, deviceId);
        if (px === 'ok') { probeHost = host; probeLeg = 'pixel'; break; }
        if (px === 'mismatch') { pixelMismatch = true; break; }
      }
    }
    seg.probeMs = stamp();
    if (!probeHost) {
      if (pixelMismatch) return fail('pixel_mismatch');
      return fail(reachedStatus ? `probe_http_${reachedStatus}` : 'probe_unreachable');
    }

    // ── 闸④：铸票（只在 ③ 正证之后 —— 远端/身份不符场景绝不铸票）────────────
    const mint = await fetch('/api/portal/console-ticket', {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId }),   // 票永远只面向闸① 的绑定 device
      signal: AbortSignal.timeout(8000),
    }).catch(() => null);
    seg.mintMs = stamp();
    if (!mint) return fail('mint_unreachable');
    if (!mint.ok) return fail(`mint_http_${mint.status}`);
    const consoleUrl = (await mint.json().catch(() => null))?.consoleUrl;
    if (typeof consoleUrl !== 'string' || consoleUrl === '') return fail('mint_no_url');
    const ticket = new URL(consoleUrl, location.href).searchParams.get('ticket');
    if (!ticket) return fail('mint_no_ticket');

    // 命中：beacon 必须在导航前用 sendBeacon（普通 fetch 会被导航掐掉）；
    // 跳转 host = ③ 里答出身份的那个 host（双 host 腿赢在谁就跳谁，绝不回退硬编码）。
    seg.leg = probeLeg;
    seg.totalMs = stamp();
    nearPathEvent('hit', probeLeg === 'pixel' ? 'pixel' : 'fetch', port);
    noteNearPathTimings(seg);
    window.location.href = reseatTarget(`http://${probeHost}:${port}/?ticket=${encodeURIComponent(ticket)}`);
    return true;
  } catch (_) {
    return fail('nearpath_error');
  }
}


// ── LAN 近路跳（console-fastpath 批 2026-10-23·作者令腿①）───────────────────
// 环回短路未命中后的第二腿：probeNearPath() 主动探测（设备识别：boundDeviceId
// 命中设备列表 ⇒ enrolled ⇒ 服务端才给 LAN 地址清单）——LAN 候选 nf-reach
// 验证命中 ⇒ 经 relay 铸一次性 console ticket（复用环回跳腿的 mint 面），整页
// 跳 http://<lan-ip>:<port>/?ticket=…（鉴权等价：兑换链路与环回腿逐字同构，
// 不绕过任何门；跳过去之后一切请求本就同源直连，大文件不再过隧道 = 腿③的
// 页面级形态）。未登记/无候选/探测失败 ⇒ 返回 false 停留 relay（静默，一行
// 不多改）。防摆闸：模块一次闸 + sessionStorage 30s（与环回腿同纪律）。
let lanSwitchAttempted = false;

async function attemptLanNearPathJump() {
  if (isAlreadyLocalOrigin()) return false;
  if (lanSwitchAttempted) return false;
  lanSwitchAttempted = true;
  const GUARD = key('ws_nearpath_lan_at');
  let last = 0;
  try { last = Number(sessionStorage.getItem(GUARD)) || 0; } catch (_) {}
  if (Date.now() - last < 30000) return false;
  try { sessionStorage.setItem(GUARD, String(Date.now())); } catch (_) {}
  try {
    const near = await probeNearPath();
    if (!near || near.kind !== 'lan') return false; // 仅 LAN 候选走本跳腿；环回由短路链负责
    // 铸票前置：只有经 relay 加载的控制台才有 /api/portal 面（与环回腿同判别）。
    const status = await fetch('/api/portal/status', {
      credentials: 'same-origin', cache: 'no-store', signal: AbortSignal.timeout(5000),
    });
    if (!status.ok) return false;
    const deviceId = (await status.json())?.boundHost?.deviceId;
    if (typeof deviceId !== 'string' || deviceId === '') return false;
    const tabDev = getActiveDeviceId();
    if (tabDev && tabDev !== deviceId) return false;
    if (!tabDev) setActiveDeviceId(deviceId);
    const mint = await fetch('/api/portal/console-ticket', {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId }),
      signal: AbortSignal.timeout(8000),
    });
    if (!mint.ok) return false;
    const consoleUrl = (await mint.json())?.consoleUrl;
    if (typeof consoleUrl !== 'string' || consoleUrl === '') return false;
    const ticket = new URL(consoleUrl, location.href).searchParams.get('ticket');
    if (!ticket) return false;
    window.location.href = reseatTarget(`${near.base}/?ticket=${encodeURIComponent(ticket)}`);
    return true;
  } catch (_) {
    return false;
  }
}


const HB_INTERVAL_MS = 30000;const HB_PONG_GRACE_MIN_MS = 5000;
const HB_PONG_GRACE_MAX_MS = 30000;
const HB_MAX_MISSES = 3;
let hbMisses = 0;          // 连续 miss 计数（收到 pong / 新连接 / 进后台即归零）
let hbPingAt = 0;          // 最近一次 ping 的发出时刻（算 RTT）
let hbMaxRttMs = 0;        // 实测 RTT 高点（逐次成功后对折衰减：一次性抖动不会永久放宽）

// ── 后台保活（作者 2026-12-12 批 ④：后台不发心跳 ⇒ 回前台必重连）────────────
// 现场：后台期本拍直接 `hbMisses = 0; return;`（一帧不发）⇒ 服务端 90s 僵尸回收
// 把连接判死，回前台 checkConnection 必走重连。修法只动**前端**（服务端
// WebSocketRoutes.scala 正被 #4663 修改，避开）：hidden 期每拍发 ping，且仍然
// **不计 miss**——后台的「没回 pong」照旧不作数，只是入账水位继续推进。
//
// 为什么「每拍都发」而不是「距上次保活 ≥N 才发」（作者 2026-12-12 复核裁定一）：
// 拍源是 setInterval(30s)，浏览器后台把定时器节流/对齐到 ≥60s，而**实际触发点带
// 亚毫秒抖动**。任何「≥60000 才发」的闸都会落在抖动的对立面上：拍间隔 59999ms 时
// 判未满而跳拍 ⇒ 后台变 120s 一发，贴死服务端 WsZombieGuard.ConsoleLiveness 的
// deadAfter=90s。删掉这道闸即删掉整类抖动风险：后台每拍 = 浏览器给的节流拍本身
// （≥60s 一拍，< 90s 回收窗），前台拍节奏不受影响（前台走 hbProbe 判死腿）。
let hiddenKeepAliveAt = 0;
let hiddenKeepAlives = 0;

// ── 传输遮蔽（heartbeat × 大文件传输解耦，本地回路短路批 2026-10-22 兜底腿）──
// 单条有序 WS 流上，一个大帧（readFile 2MB content / 隧道 bulk body）在途期间
// pong 必然迟到——这不是 socket 死了，是通道被传输占头。遮蔽语义：传输在途时
// 本窗 miss 不计入逐出；但有硬上限（HB_TRANSFER_SHELTER_MAX 窗），超限照常判死
// ——真死连接在传输掩护下也不得永久赖活。遮蔽窗计数在收到 pong / 新连接时清零。
// 计数字段：/api/nf-file 的 fetch 在途数（window.fetch 单点包装，下面立刻安装）。
// 只数 fetch 腿：媒体标签（<img>/<video> src）腿走独立浏览器连接，不阻塞 WS。
// 计数口径：响应**头**到达不落幕——大文件的字节在体里，挂到体消费完成
// （blob/text/arrayBuffer/json 任一读完）或 5min 泄漏保险到点。
let activeFileTransfers = 0;
let shelteredMisses = 0;
const HB_TRANSFER_SHELTER_MAX = 12;

(function trackFileTransfers() {
  const rawFetch = window.fetch ? window.fetch.bind(window) : null;
  if (!rawFetch) return;
  /** @param {RequestInfo | URL} input @returns {string} */
  function urlOf(input) {
    return typeof input === 'string' ? input
      : input instanceof URL ? input.href
      : input.url;
  }
  window.fetch = function (input, init) {
    let url = '';
    try { url = urlOf(input); } catch (_) { /* 奇异 input 按未跟踪处理 */ }
    if (url.indexOf('/api/nf-file') === -1) return rawFetch(input, init);
    activeFileTransfers++;
    let released = false;
    const release = () => { if (!released) { released = true; activeFileTransfers--; } };
    // 泄漏保险：调用方若从不读体，计数也不会无限占位（遮蔽另有 12 窗硬上限）。
    setTimeout(release, 300000);
    return rawFetch(input, init).then((resp) => {
      const origBlob = resp.blob.bind(resp);
      resp.blob = () => origBlob().then((v) => { release(); return v; });
      const origText = resp.text.bind(resp);
      resp.text = () => origText().then((v) => { release(); return v; });
      const origAb = resp.arrayBuffer.bind(resp);
      resp.arrayBuffer = () => origAb().then((v) => { release(); return v; });
      const origJson = resp.json.bind(resp);
      resp.json = () => origJson().then((v) => { release(); return v; });
      return resp;
    }, (err) => { release(); throw err; });
  };
})();

/** 单次 pong 宽限：max(5s, 3×实测 RTT 高点)，上限 30s。 */
function hbGraceMs() {
  return Math.min(HB_PONG_GRACE_MAX_MS, Math.max(HB_PONG_GRACE_MIN_MS, hbMaxRttMs * 3));
}

/** 诊断读数（spec 用）：传输遮蔽窗计数 + 在途大文件传输数。 */
export function hbTransferStats() {
  return { activeFileTransfers, shelteredMisses };
}

/**
 * 心跳诊断读数（perf 台账 922 号 · spec 用）：连续 miss 计数、遮蔽窗计数、
 * 实测 RTT 高点、渲染门 busy 与在途传输数、后台保活拍数。只读，零副作用。
 */
export function hbStats() {
  return {
    misses: hbMisses,
    shelteredMisses,
    maxRttMs: hbMaxRttMs,
    renderBusy: renderGateBusy(),
    activeFileTransfers,
    hiddenKeepAlives,
    hiddenKeepAliveAt,
  };
}

/** 后台保活一拍（hidden 期 ping；不计 miss —— 见上方后台保活注）。
 *  @returns {boolean} 本次是否真的发出 */
function hiddenKeepAlive() {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return false;
  hiddenKeepAliveAt = Date.now();
  hiddenKeepAlives++;
  sendWs({type: 'ping'});
  return true;
}

/**
 * spec 缝（perf 台账 922 号；_keepaliveTestHooks 先例）：受控触发一次真实
 * hbProbe（ping + 宽限定时器武装），让遮蔽腿无需等 30s 自然拍即可验证。
 * `tick` = 心跳定时的**唯一实现**（hidden 保活腿的受控入口，2026-12-12 批 ④）。
 */
export function _hbTestHooks() {
  return { probe: hbProbe, tick: heartbeatTick };
}

/**
 * 大帧渲染遮蔽阈值（perf 台账 922 号）：入站帧超过该字符数（≈256KB JSON），
 * parse + 派发整段（含 historyPage 补页处理器的同步前段）落进渲染遮蔽窗 ——
 * 挂载腿（main.js 补页异步挂载）随后接力持门，直到挂载完成。
 */
const HB_BIG_FRAME_GATE_CHARS = 262144;

/** 心跳一排（唯一定时实现；onopen 的 interval 与 _hbTestHooks().tick 共用）。
 *  前台 = 判死探针；后台 = 保活（发 ping、不计 miss —— 后台的「没回 pong」
 *  不是死连接，但服务端的僵尸回收只认入站水位，故每拍都必须发）。 */
function heartbeatTick() {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
  // 冻结/后台期**暂停计时**（freezetimeout B2 · 施工图 §4.1 B 面）：后台期间浏览器
  // 会掐/降频定时器，此刻的「没回 pong」不是 socket 死了，不能计入 miss。
  if (document.visibilityState === 'hidden') {
    hbMisses = 0;
    hiddenKeepAlive();
    return;
  }
  hbProbe();
}

/** 发一次 ping 并在宽限内等 pong；未等到记一次 miss —— 连续 HB_MAX_MISSES 次才判死。 */
function hbProbe() {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
  state.pendingPong = true;
  hbPingAt = Date.now();
  sendWs({type: 'ping'});
  setTimeout(() => {
    if (!state.pendingPong) return;                                    // pong 已回 ⇒ 健康
    if (state.ws?.readyState !== WebSocket.OPEN) return;               // 已被 onclose 收走
    if (document.visibilityState === 'hidden') {                       // 期间进后台 ⇒ 本窗不作数
      state.pendingPong = false;
      hbMisses = 0;
      return;
    }
    // 传输遮蔽：大文件在途 ⇒ 本窗不计入逐出（硬上限内；超限落到正常判死）。
    if (activeFileTransfers > 0 && shelteredMisses < HB_TRANSFER_SHELTER_MAX) {
      shelteredMisses++;
      console.debug(`[ws] heartbeat miss sheltered: file transfer in flight (${shelteredMisses}/${HB_TRANSFER_SHELTER_MAX})`);
      return;
    }
    // 渲染遮蔽（perf 台账 922 号 · 2026-10-26）：补页挂载/大帧派发占住主线程的
    // 窗里，pong 即使已到也处理不了（或压在超大帧后面）——这是「渲染饿死心跳」，
    // 不是 socket 死了。同款旁路：本窗 miss 不计入逐出；硬上限（同一计数
    // shelteredMisses）不变 ⇒ 真死连接在遮蔽掩护下也照常判死；pong/新连接清零。
    if (renderGateBusy() && shelteredMisses < HB_TRANSFER_SHELTER_MAX) {
      shelteredMisses++;
      console.debug(`[ws] heartbeat miss sheltered: render gate busy (${shelteredMisses}/${HB_TRANSFER_SHELTER_MAX})`);
      return;
    }
    hbMisses++;
    if (hbMisses >= HB_MAX_MISSES) {
      console.log(`[ws] heartbeat: no pong after ${HB_MAX_MISSES} consecutive misses, closing dead connection`);
      state.ws._nfCloseAction = 'heartbeat';
      state.ws.close();
    }
  }, hbGraceMs());
}

/** 唤醒/回网探针（原 :706-713 平 2s 单次即 force reconnect 的容错化）：
 *  同一 ping/pong 口径，连续 maxMisses 次未回才判死。 */
function probeSocketAfterWake(maxMisses) {
  let misses = 0;
  const attempt = () => {
    if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;    // onclose 路径已接管
    if (document.visibilityState === 'hidden') return;                  // 后台期不判死
    state.pendingPong = true;
    hbPingAt = Date.now();
    sendWs({type: 'ping'});
    setTimeout(() => {
      if (!state.pendingPong) { hbMisses = 0; return; }                 // 活着
      if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
      if (document.visibilityState === 'hidden') { state.pendingPong = false; return; }
      misses++;
      if (misses >= maxMisses) {
        console.log('[ws] no pong after wake: consecutive misses, force reconnect');
        state.ws._nfCloseAction = 'wake';
        state.ws.close();                                              // onclose → scheduleReconnect
        return;
      }
      attempt();
    }, hbGraceMs());
  };
  attempt();
}

export function connect() {
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  // Stage D: the URL credential ingestion is gone along with the server rail
  // it fed — a stale bookmarked URL carrying a credential now lands on the
  // paste-ticket entry via the normal rejected-handshake path. The only
  // remaining source for the legacy copies below is pre-existing storage,
  // which the B' purge clears once the session cookie verifies.
  const storedToken = localStorage.getItem(key('token')) || '';
  // Set auth cookie so the WebSocket connection authenticates via cookie
  // instead of exposing the token in the URL (history/logs/Referer leakage).
  // After the B' purge ran, this page lifecycle never re-writes the
  // long-lived copies (the session cookie is the live credential now).
  if (storedToken && !longLivedPurged) {
    // Skip the rewrite when the cookie already holds the right value: every
    // document.cookie op is a separate async message to the network service,
    // so a purge+set immediately followed by new WebSocket() can race - the
    // handshake may be evaluated in the empty-jar window between the purge
    // and the set → spurious 403 (observed in smoke tests). No rewrite, no
    // window.
    const desired = encodeURIComponent(storedToken);
    const current = document.cookie.match(new RegExp(`(?:^|;\\s*)${TOKEN_COOKIE}=([^;]*)`))?.[1];
    if (current !== desired) {
      // Purge stale variants first: a cookie written by an older build with
      // different attributes (Secure / domain=) is a SEPARATE jar entry that a
      // plain document.cookie write cannot replace - the server would keep
      // seeing the stale value win the cookie race.
      const gone = '; expires=Thu, 01 Jan 1970 00:00:00 GMT';
      document.cookie = `${TOKEN_COOKIE}=; path=/${gone}`;
      document.cookie = `${TOKEN_COOKIE}=; path=/; domain=${location.hostname}${gone}`;
      document.cookie = `${TOKEN_COOKIE}=${desired}; path=/; SameSite=Strict`;
    }
  }
  // First connect: run the authcheck probe once before opening the WebSocket
  // so the B' purge fires the moment the session cookie is verified — before
  // the legacy-copy rewrite below can recreate one. Deferred connects while
  // the probe is in flight simply wait for it to settle.
  if (!authProbeSettled) {
    if (!authProbePromise) {
      authProbePromise = probeCookieAuth().finally(() => {
        authProbeSettled = true;
        connect();
      });
    }
    return;
  }
  // 本机近路短路：模块内一次闸——同机场景随后整页跳走（WS 开路作废也无害），
  // 非本机/探测失败 ⇒ 正常连 relay，一行不多等（全程不 await）。
  attemptLoopbackNearPath();

  // ── LAN 近路跳（console-fastpath 批 2026-10-23·作者令腿①「设备识别快速通道」）──
  // 环回未命中 ⇒ 主动探测 LAN 候选：识别标记 = 浏览端 device stamp 的
  // boundDeviceId 命中本实例设备列表（/api/neblink/nearpath enrolled——与
  // 「消息标记设备」同一判定原理）；命中清单内候选 nf-reach 验证后带
  // console ticket 整页跳 LAN 直连（鉴权等价：ticket 兑换链路不变，不绕过
  // 任何门）。未登记/探测失败 ⇒ 停留 relay（作者令「不是就走 relay」）。
  // 同样全程不 await、30s 防摆闸（与环回腿同纪律）。
  attemptLanNearPathJump();
  // Session-only connect: the handshake rides the HttpOnly session cookie
  // (gateway WsAuth). A rejected handshake lands on the paste-ticket entry.
  // 接管误报根修批（2026-11-02）：随握手带上浏览器稳定身份 clientId——服务端
  // 单实例注册表以它为实例键（会话 id 会变：过期/静默重座/换设备，clientId 不变）。
  // 无鉴权含义（鉴权仍是会话 cookie）：它只决定「是不是同一个人」，伪造最坏
  // 只是不弹接管提示。取不到 id（storage 全禁）时省略该参数 ⇒ 服务端落会话退路。
  let clientIdParam = '';
  try { clientIdParam = deviceClientId() || ''; } catch (_) { clientIdParam = ''; }
  // 假死座位批（2026-12-03）：新票据进入（?ticket= 兑换后重座/注册）= 作者给了
  // 「现在就要进控制台」的显式意图 ⇒ 退避清零，立即按基值重连。flap 判据管的是
  // 「无人操作的自动重连」，不没收人给的意图（forceReconnect 同口径）。
  try {
    if (new URLSearchParams(location.search).has('ticket')) {
      reconnectAttempts = 0;
      connOpenedAt = 0;
    }
  } catch (_) { /* 异形 location：零副作用 */ }
  const wsParams = [];
  if (clientIdParam) wsParams.push(`clientId=${encodeURIComponent(clientIdParam)}`);
  let wsDeviceParam = '';
  try { wsDeviceParam = getActiveDeviceId() || ''; } catch (_) { wsDeviceParam = ''; }
  if (wsDeviceParam) wsParams.push(`device=${encodeURIComponent(wsDeviceParam)}`);
  const wsUrl = `${proto}//${location.host}/ws` +
    (wsParams.length ? `?${wsParams.join('&')}` : '');
  try {
    state.ws = new WebSocket(wsUrl);
  } catch (e) {
    console.error('[ws] WebSocket constructor failed:', e);
    scheduleReconnect();
    return;
  }

  let opened = false;
  state.ws.onopen = () => {
    opened = true;
    // 入场加载卡（接管/入场同族批 2026-11-01 作者令③）：「连接主机」项的真实
    // 完成信号（index.html 门脚本定义；typeof 防御——面不在场即零副作用）。
    try { window.__nfEntry && window.__nfEntry.mark && window.__nfEntry.mark('host', 'done'); } catch (_) {}
    // 断连风暴修复批（2026-11-04）：这里**不再**无条件 `reconnectAttempts = 0`。
    // 握手成功不等于连接健康——flap 形态下每次握手都成功，一清零就把退避钉死在
    // 基值（旧口径 = 恒定 2–3s 一次重连，即作者看到的「一直弹」）。现在只记
    // 「何时开起来的」，由 onclose 按存活时长（STABLE_CONN_MS）决定是否归零。
    connOpenedAt = Date.now();
    networkUnreachable = false;
    state.connected = true;
    hbMisses = 0;             // freezetimeout B2: 新连接从零计 miss
    shelteredMisses = 0;      // 传输遮蔽窗计数同清零（本地回路短路批）
    state.pendingPong = false;
    syncSendButtonConnState();
    // 单实例在带身份声明批（2026-11-03 作者报障「手机+电脑同时在线，没有被挤掉」）：
    // 实例身份**必须**在连接建立后于数据面重申一次。根因实证：握手 `?clientId=` 在
    // 控制台的真实交付路径上会丢（门户/隧道腿与中转代理会重写请求目标）——
    // stand.log 2026-11-03 10:07–10:30 连续 7 条控制台连接全部以会话 id 入账
    //（`joined — no takeover (joining page carries no client id)`），其中一个还来自
    // 刚在 HTTP retake 体里带上 clientId 的同一浏览器 ⇒ 服务端身份不可证 ⇒ 永不
    // 提示永不踢。在带声明走数据面：只要能收到本连接的应用帧，引擎就必然收到它。
    // 与握手腿同一份 deviceClientId()（同一 localStorage 键，无第二身份源）；
    // 老引擎把未知帧型走既有回退，零破坏。
    try {
      // 同端判据批（2026-11-07）：声明帧同时上报「本页是不是自动化浏览器」——
      // Playwright/Puppeteer/Selenium 会把 navigator.webdriver 置 true，服务端据此让
      // 自动化验跑落**观察位**（看得见内容但不夺作者手机端的控制权，不弹接管框）；
      // 缺这个位，每次临时 profile 的新 clientId 都会把作者顶出去一次。
      const cid = deviceClientId();
      const automated = (typeof navigator !== 'undefined' && navigator.webdriver === true) ? true : undefined;
      // 座位误判批（2026-12-06）：后台挂起期间连接若被系统杀掉，重连的这一帧就是唯一的
      // 挂起申报出口 —— 身份逐字不变（同一 deviceClientId），只附带挂起时长。
      const resumeMs = pendingResumeMs;
      if (cid) {
        sendWs({
          type: 'takeoverIdentify', clientId: cid, automated, timeZone: deviceTimeZone(),
          ...(resumeMs > 0 ? { resume: true, hiddenMs: resumeMs } : {}),
        });
        if (resumeMs > 0) pendingResumeMs = 0;
      }
    } catch (_) { /* 取不到身份 ⇒ 省略该帧（服务端落会话退路，行为同本批之前） */ }
    // 离线期间入队的 WS 命令按序补发（观察项① 收口；先于以下引导命令）。
    flushPendingSends();
    sendWs({type: 'setVoiceMuted', muted: localStorage.getItem('voiceMuted') === 'true'});
    sendWs({type: 'getSkills'});
    sendWs({type: 'getTeams'});
    sendWs({type: 'memoryStatus'});
    sendWs({type: 'getLlmLog'});
    sendWs({type: 'getConfig'});
    // perf-481 A4: the tool-description list (~93.5 KB) no longer rides every
    // serverConfig frame — it is fetched once per connection instead.
    sendWs({type: 'getToolsList'});
    sendWs({type: 'getModelOptions', sessionId: state.activeSessionId});
    // freezetimeout B2: 新连接从零计 miss；先清残留 interval 再武装 —— forceReconnect
    // 会置空 onclose 后 close()（不触发 onclose ⇒ 走不到下面的 clearInterval），若不在
    // 此处清掉，旧 interval 泄漏 ⇒ 双倍 ping / 双倍 miss 计数（实测 pingTs 间隔 70ms）。
    if (state.heartbeat) { clearInterval(state.heartbeat); state.heartbeat = null; }
    state.heartbeat = setInterval(heartbeatTick, HB_INTERVAL_MS);
    // On (re)connect, notify callbacks so they can fetch state that
    // requires an open WS (e.g. workspace items, scheduled tasks).
    const isReconnect = hasConnectedBefore;
    reconnectCallbacks.forEach(cb => { try { cb(isReconnect); } catch (e) { console.error('[ws] connect callback error:', e); } });
    // 主动近路探测（console-fastpath 批·腿①）：会话打开/重连即探——记录结论
    // 到会话（nearpath.js sessionStorage），大文件 LAN 直传腿（腿③）消费它。
    // 失败静默（停留 relay），绝不拖延 onopen 后续。
    probeNearPath();
    // 消息设备标注全自动批（2026-10-26）：自动绑定读数每连刷新（登录/登出走
    // WS 重连 ⇒ 花名册 self 判定自动跟上；失败静默，绝不拖延 onopen 后续）。
    refreshAutoBinding();
    hasConnectedBefore = true;
  };

  const observedSocket = state.ws;
  state.ws.onclose = (event) => {
    const observedLifetimeMs = opened && connOpenedAt ? Date.now() - connOpenedAt : -1;
    // Local console only; no reason, URL, stable ID, or automatic upload.
    console.info('[ws] close diagnostic', closeDiagnostic(event, opened, observedLifetimeMs, observedSocket._nfCloseAction));
    state.connected = false;
    syncSendButtonConnState();
    // 断连风暴修复批（2026-11-04）：退避归零的判据 = 这条连接**活够了**才归零。
    // 存活时长 ≥ STABLE_CONN_MS ⇒ 健康连接的正常断开（睡醒/换网/服务端重启），
    // 下一次重连用基值 2s；< STABLE_CONN_MS ⇒ flap（开得起来、几秒必死），保持
    // 升档，由下面的 scheduleReconnect 继续 +1 ⇒ 2s→4s→8s→16s→30s 封顶。
    // 必须先于 scheduleReconnect 算——它读 reconnectAttempts 定本拍时长。
    const lifetimeMs = connOpenedAt ? Date.now() - connOpenedAt : -1;
    reconnectAttempts = attemptsAfterClose(reconnectAttempts, { opened, lifetimeMs });
    connOpenedAt = 0;
    disconnectCallbacks.forEach(cb => { try { cb(); } catch (e) { console.error('[ws] disconnect callback error:', e); } });
    if (state.heartbeat) { clearInterval(state.heartbeat); state.heartbeat = null; }
    if (!opened) {
      if (isBrowserOffline()) {
        // 离线态不触发登录/重座：仅保留单条离线横幅，恢复联网后再静默重连（已登录会话不因离线要求重新登录）。
        updateConnBanner();
      } else {
        // Handshake rejected before the socket ever opened. First try the
        // silent host-session re-establishment (fresh ticket → redemption →
        // reload): a live relay session with a stale host session is the
        // common shape after a host restart, and it must self-heal without
        // any login face. Only when the remint is refused (or this origin
        // doesn't serve the portal routes — direct-LAN consoles) does the
        // unified login entry appear; the reconnect loop continues behind it.
        console.warn('[ws] connect failed - attempting silent console-session re-establishment');
        // 入场加载卡 fail 腿（接管/入场同族批 2026-11-01 作者令③）：握手被拒 =
        // 入场无法继续——「连接主机」项标 fail 并立即揭幕，让位给既有的
        // 自愈重登/登录门面（绝不扣住入口）。typeof 防御同 onopen 腿。
        try { window.__nfEntry && window.__nfEntry.mark && window.__nfEntry.mark('host', 'fail'); } catch (_) {}
        // 卡窗白屏修复批（2026-10-22）：握手拒绝即广播（卡窗引导态面的快失败
        // 钩子 —— 无会话开窗在秒级落「登录过期」引导卡，不等 12s 通用超时）。
        try { document.dispatchEvent(new CustomEvent('nebflow-ws-rejected')); } catch (_) { /* 早于 document 就绪等 */ }
        remintHostSessionOutcome().then((outcome) => {
          if (outcome === 'navigating' || outcome === 'offline' || isBrowserOffline()) {
            updateConnBanner();
            return;
          }
          addNotification('conn', t('ws.ticketEntry.notify'));
          showTicketEntry();
        });
      }
    }
    scheduleReconnect();
  };

  state.ws.onerror = () => {
    // `error` is diagnostic, not a transport-state transition: browser WebSocket
    // errors do not identify whether the socket closed. Keep the last known state
    // until the authoritative `close` event below schedules recovery; otherwise
    // a transient/error notification can flash the reconnect banner on a live WS.
  };

  // 入站帧派发体（模块级实现 handleInboundFrame；spec 缝 _dispatchFrameForTest 共用）。
  state.ws.onmessage = handleInboundFrame;
}

// ---------- LLM Log toggle sync ----------
onMessage('llmLogState', (msg) => {
  state.llmLogEnabled = msg.enabled;
  const toggle = document.getElementById('toggle-llm-log');
  if (toggle) toggle.classList.toggle('on', msg.enabled);
});

// ---------- Wake-up / network recovery ----------
// When the OS sleeps, the browser suspends timers and the WebSocket dies at the
// TCP level. On wake, detect this immediately and reconnect - don't wait for
// the exponential backoff timer (which may not fire for a while).
function checkConnection() {
  if (!state.ws || state.ws.readyState === WebSocket.CLOSED || state.ws.readyState === WebSocket.CLOSING) {
    // Connection is dead - reconnect immediately
    forceReconnect();
  } else if (state.ws.readyState === WebSocket.OPEN) {
    // Connection looks alive - probe with ping/pong. Mac lid-open can leave the TCP
    // connection in a half-open state where the browser hasn't fired onclose yet.
    // freezetimeout B2: 平 2s 单次 miss 即 force reconnect 改为连续 HB_MAX_MISSES
    // 次未回才判死（承压期单次 2s 太短，误伤健康 socket ⇒ 断连抖动 + 静默累积）。
    probeSocketAfterWake(HB_MAX_MISSES);
  }
}

/**
 * 数据面唤醒信号（clientconn item 2，2026-09-12 客户端长连接批）。
 *
 * 现状缺口（现场重取）：回前台 / 回网**只**走 `checkConnection()` —— 它探的是
 * 浏览器↔本机网关那条 WS 的死活，**完全不碰好友/消息数据**。后台期间丢掉的
 * `friend_event`（隧道断、WS 重连窗口内没人收帧）因此不会补回来，会话列表预览 /
 * 角标 / 开着的会话要等用户**手动关窗重开或切面板**才更新 —— 即「关窗才显示」
 * 的结构性残余。
 *
 * 收发分离：ws.js 是唤醒事件的天然属主（visibility / online 两个监听器都在本文件），
 * 它只负责**广播**；数据面动作（复用既有 REST 腿 + keyset `after=` 增量，禁尾窗全量）
 * 由 `messages.js` 消费。用 window CustomEvent 而非 import：messages.js 本来就 import
 * 本模块，反向 import 会成环（同 flowStepInterceptor 的注释口径）。
 */
function notifyWake(reason) {
  try { window.dispatchEvent(new CustomEvent('fm-wake', { detail: { reason } })); }
  catch (e) { console.error('[ws] fm-wake dispatch failed:', e.message); }
}

// ── 座位误判批（2026-12-06 作者报障）─────────────────────────────────────────
// 作者逐字（2026-12-06 09:12）：「我们控制台的被挤掉的 重新接管的这个判断逻辑的
// 设计应该还有问题 我没有在其他设备上接管 就是在手机浏览器上看 可能我切到其他app了
// 然后回来就显示 要重新接管」。
//
// 结构性事实（本文件侧）：后台期本页**一个 ping 都不发**（见上方 HB 腿
// `visibilityState === 'hidden' ⇒ return`，且移动浏览器还会把定时器整拍掐掉）⇒
// 服务端只看到「入站帧静默」。若把静默当「座位空出/持有者死了」，那么每一次
// 「切到其他 app 再回来」都会在服务端被判成一次座位让出（`stand.log` 2026-12-06
// 08:49:06 `seat takeover: stale=116s … (owner … has sent nothing for 116s > 90s)`）。
//
// 修法（客户端腿）：回前台的第一件事 = 按**同一 clientId** 在数据面重申身份并申报
// 挂起时长（`takeoverIdentify{resume:true, hiddenMs}`）——「这段静默是挂起，不是我
// 走了」。服务端据此静默续租：座位是我的就不弹卡、不刷整页；只有确实另有 clientId
// 持有时才弹「另一台设备接管」。同帧型、同身份源（deviceClientId），零新协议族。
let hiddenSince = 0;       // 进后台的时刻（0 = 当前在前台）
let pendingResumeMs = 0;   // 待上行的挂起时长（回前台时算出；下一次身份上行后清零）

/** 后台挂起时长读数（ms；未进过后台 / 已回前台并上行过 ⇒ 0）。诊断与 spec 用。 */
export function backgroundedMs() {
  if (hiddenSince) return Math.max(0, Date.now() - hiddenSince);
  return pendingResumeMs;
}

/** 上行一次身份重申（挂起申报只在确实进过后台时附带，其余字段逐字同 onopen 腿）。 */
function declareSeatIdentity() {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
  try {
    const cid = deviceClientId();
    if (!cid) return;
    const hiddenMs = pendingResumeMs;
    const automated = (typeof navigator !== 'undefined' && navigator.webdriver === true) ? true : undefined;
    const frame = { type: 'takeoverIdentify', clientId: cid, automated, timeZone: deviceTimeZone() };
    if (hiddenMs > 0) { frame.resume = true; frame.hiddenMs = hiddenMs; pendingResumeMs = 0; }
    sendWs(frame);
  } catch (_) { /* 取不到身份 ⇒ 省略该帧（服务端落会话退路，行为同本批之前） */ }
}

document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'hidden') { hiddenSince = Date.now(); return; }
  if (hiddenSince) { pendingResumeMs = Math.max(1, Date.now() - hiddenSince); hiddenSince = 0; }
  // 先续租后探活：identity 先到，服务端的入账/裁决就不会拿一个「静默 = 死亡」的
  // 旧读数做判断（探活若判死重连，onopen 腿会把同一份挂起申报带上）。
  declareSeatIdentity();
  if (document.visibilityState === 'visible') { checkConnection(); notifyWake('visibility'); }
});

window.addEventListener('offline', () => {
  updateConnBanner();
});

window.addEventListener('online', () => {
  networkUnreachable = false;
  updateConnBanner();
  // Network came back - give it a moment then check
  setTimeout(() => { checkConnection(); notifyWake('online'); }, 500);
});
