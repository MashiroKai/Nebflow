// managePanel.js — Sub-agent management controls (2026-08-22 user ruling).
//
// User ruling 2026-08-22: sub-agent windows are MANAGEMENT surfaces, not
// conversation surfaces — the message input bar is removed and replaced by
// state display + control buttons mapped onto the backend's AgentControl
// capabilities (WS layer landed 2026-08-22 @179a009e):
//   - stop   → WS {type:'cancelAgent', sessionId} (terminal cancel; result
//              frame cancelAgentResult {ok, sessionId, message?|error?})
//              with graceful fallback to {type:'interrupt'} when the result
//              reports the handler missing (pre-restart instances)
//   - retry  → WS {type:'restartAgent', sessionId, level:'soft'} (soft only —
//              rollback/prune/full mutate session history, never bare-exposed)
//   - stuck  ← WS taskStuck {sessionId, kind, idleSecs, action}
//   - retries← WS taskStuck action=restart count + snapshot retryCount
//   - uptime ← snapshot startedAt (epoch ms, 0=unknown) / agentStart arrival
//   - failed ← snapshot status startsWith('Error') (no WS failed event yet)
//
// Permission matrix (AgentControl spec §4): Delegate/SubTask/Ephemeral are
// operable; Team/Flow/Root are read-only (buttons greyed + tooltip reason).
// Buttons are state-linked — no permanent dead buttons: stop only while the
// agent is processing, retry only on failed/stuck.

import { sendWs, onMessage } from './ws.js';
import { t } from './i18n.js';
import { showToast, showConfirm, canShowConfirm, disarmConfirm } from './modal.js';
import { isBgAgentId } from './utils.js';
// 冻结态误报批（2026-11-05）：冻结行的恢复入口判据（需人介入才给按钮）。
// 冻结状态两套真相批（2026-11-05）：改读后端权威块的 `wakeable`（单一真相）。
// 冻结通知策略批（2026-11-05）：provider 故障族额外排除「重启并续跑」——这一族不是任务
// 失败，RestartAgent 会扣 supervisor 重启预算；它只给「唤醒」（幂等 UserInput 腿）。
import { wakeableOf, delegateFreezeIsInfra } from './freezeState.js';
// 统一图标钮族（2026-11-26 18:40 作者令「为什么重置按钮有些不统一」）：管理面的
// 停止/恢复腿不再各自写 lucide 名，只给语义键，图形单源 = js/iconButtons.js。
import { nfIconHtml } from './iconButtons.js';

/** Kinds the user may stop/restart (AgentControl §4 operable bucket). */
// 'SubTask' 自阶段 B3 换标后不再由引擎产出（子代理会话 = Delegate），保留该成员是
// 对旧快照/旧盘行的兼容容忍（无副作用：新帧永不为该词）。
export const OPERABLE_KINDS = new Set(['Delegate', 'SubTask', 'Ephemeral']);

/** Read-only kinds get greyed buttons with a reason tooltip.
 *  Project 会话卡死修复：新 Project 系统的 Flow 会话（node- 前缀与 dispatcher- 前缀，
 *  会话 id 可区分——dag- 旧 flow 会话不在此列）有观察桥取消通道（后端
 *  AgentControl cancel / WS cancelAgent 已放行），stop 可操作；restart 对
 *  单次会话无意义（cancel + 重新触发），retry 恒隐。 */
export function managePolicy(kind, sessionId) {
  // B5：`kind === 'Team'` 分支已删——枚举值退场（Mail 激活的长驻会话现为 Root），
  // 该分支再无生产者；Root 仍只读，但原因文案改为自我保护口径（不再借用团队措辞）。
  if (kind === 'Flow') {
    if (isBgAgentId(sessionId)) return { operable: true, projectFlow: true, reason: '' };
    return { operable: false, reason: t('manage.readonlyFlow') };
  }
  if (kind === 'Root') return { operable: false, reason: t('manage.readonlyRoot') };
  return { operable: true, reason: '' };
}

/** True while the agent is in a processing phase (stop button visible). */
export function isProcessingStatus(status) {
  return status === 'running' || status === 'thinking' || status === 'tool' || status === 'responding';
}

/** True when a restart makes sense (retry button visible).
 *  'failed' comes from the activeAgents snapshot status ("Error(msg)" form —
 *  the backend has no WS failed event for sub-agents yet).
 *
 *  冻结态误报批（2026-11-05）：`frozen` **按分类**进白名单——需人介入的冻结
 *  （循环检测 L2 / delegate 错误冻结 / 已升级到人）必须有可见的恢复入口（这里 =
 *  「重启并续跑」= restartAgent soft，与 AgentControl restart 同机制，同会话从
 *  检查点续跑）；自动恢复族（时间表/退避/探测）**不给按钮**（引擎正在自己做的事
 *  不该变成用户的按钮）。判据单点 = freezeState.js（后端 FreezeDisplay 的呈现面）。
 *  @param {string} status  @param {any} [meta] 行/弹窗 meta（读 freezeKind / 原因线值） */
export function isRetryableStatus(status, meta) {
  // 冻结状态两套真相批（2026-11-05）：恢复入口只认后端权威块的 `wakeable`
  // （旧后端无块 ⇒ 退回分类表，同一张表的退化副本）。
  // 冻结通知策略批（2026-11-05 作者令 + 对齐清单第③条）：provider 故障族再叠一把闸——
  // 即便后端块说「可唤醒」，也**不给**「重启并续跑」（RestartAgent(Soft) 扣 2 次/5min
  // 重启预算，而 provider 故障不是任务失败）；该族的入口是行上的「唤醒」按钮。
  if (status === 'frozen') {
    const m = meta || { frozen: true };
    // ① 权威块优先：恢复入口只认后端 FreezeTruth 的 wakeable（两套真相批）。
    if (!wakeableOf(meta || { frozen: true })) return false;
    // ② 再叠 provider 故障族闸：即便可唤醒，也不给「重启并续跑」。
    if (delegateFreezeIsInfra(m)) return false;
    return true;
  }
  return status === 'failed' || status === 'stuck' || status === 'stopped';
}

/** Snapshot status parse: AgentStatus.toString yields "Error(msg)" for the
 *  failed state (msg may contain spaces/parens — prefix check only). */
export function isFailedSnapshotStatus(status) {
  return typeof status === 'string' && status.startsWith('Error');
}

// ── cancelAgent result-driven stop with graceful fallback ─────────────
// The WS cancelAgent handler landed 2026-08-22 (@179a009e). Pre-restart
// instances silently drop unknown frames (handleMessage case _ => IO.unit) —
// no cancelAgentResult ever arrives. So: send cancelAgent, arm a short timer;
// a result frame settles it, timer expiry falls back to interrupt (the
// pre-upgrade semantics) so the stop button never goes dead on old backends.
const CANCEL_FALLBACK_MS = 1500;
const pendingCancelTimers = new Map(); // sessionId → timeout handle
const cancelListeners = new Set();

/** Popup modules register a listener for settled cancel outcomes
 *  (bg and flow popups each watch their own open session). */
export function onCancelResult(fn) { cancelListeners.add(fn); }

/** Feed a cancelAgentResult frame: clear the fallback timer, notify listeners. */
export function noteCancelResult(msg) {
  const timer = pendingCancelTimers.get(msg.sessionId);
  if (timer) { clearTimeout(timer); pendingCancelTimers.delete(msg.sessionId); }
  for (const fn of cancelListeners) fn(msg);
}

// WS result frame for the panel stop action (whitelisted in ws.js TERMINAL).
// ok=false → error toast (stale id / read-only kind); ok=true is silent — the
// footer transition rides the subsequent interrupted/agentEnd event.
onMessage('cancelAgentResult', (msg) => {
  noteCancelResult(msg);
  if (msg && msg.ok === false && msg.error) {
    showToast(t('manage.stopFailed') + ' — ' + msg.error, 'error');
  }
});

/** Relative uptime formatter — shared with the Sub-Agents dropdown rows
 *  (main.js renderBgAgentDropdown, subagents-panel spec 2026-08-25). */
export function fmtUptime(ms) {
  if (ms == null || ms < 0) return '';
  const s = Math.floor(ms / 1000);
  if (s < 60) return s + 's';
  const m = Math.floor(s / 60);
  if (m < 60) return m + 'm ' + (s % 60) + 's';
  const h = Math.floor(m / 60);
  return h + 'h ' + (m % 60) + 'm';
}

/** Build the right-side management cluster for a popup footer.
 *  Returns { root, stopBtn, retryBtn, uptimeEl, retriesEl }. */
export function buildManageBar() {
  const root = document.createElement('div');
  root.className = 'fa-manage';
  const retriesEl = document.createElement('span');
  retriesEl.className = 'fa-retries';
  retriesEl.style.display = 'none';
  const uptimeEl = document.createElement('span');
  uptimeEl.className = 'fa-uptime';
  uptimeEl.style.display = 'none';
  // 按钮形态统一批（2026-11-18）：两枚管理钮挂设置页动作族（.cfg-btn 配色 +
  // .set-btn 几何令牌），**不再**挂 .glass-control（材质类只给配方不给几何 ⇒ 修前
  // 桌面 28px 圆钮 / 手机 44px 方钮两档并存，且带 glass 投影）。族类落地见
  // scripts/check-settings-button-uniform.mjs 的登记表。
  const stopBtn = document.createElement('button');
  stopBtn.className = 'fa-mgmt-btn fa-mgmt-stop cfg-btn set-btn';
  // 统一图标钮族登记（作者令 2026-11-26 18:40「为什么重置按钮有些不统一」）：
  // 图形与墨色归 js/iconButtons.js 的语义表 + css/chat.css 的族块——停止仍用产品
  // 既有停止图形（square），几何仍走 .set-btn 令牌，只并入同一张登记表。
  stopBtn.classList.add('nf-ic-labeled');
  stopBtn.setAttribute('data-nf-ic', 'stop');
  stopBtn.title = t('manage.stop');
  stopBtn.setAttribute('aria-label', t('manage.stop'));
  stopBtn.innerHTML = nfIconHtml('stop', 16);
  const retryBtn = document.createElement('button');
  retryBtn.className = 'fa-mgmt-btn fa-mgmt-retry cfg-btn set-btn';
  retryBtn.classList.add('nf-ic-labeled');
  retryBtn.setAttribute('data-nf-ic', 'retry');
  retryBtn.title = t('manage.retry');
  retryBtn.setAttribute('aria-label', t('manage.retry'));
  retryBtn.innerHTML = nfIconHtml('retry', 16);
  root.append(retriesEl, uptimeEl, stopBtn, retryBtn);
  return { root, stopBtn, retryBtn, uptimeEl, retriesEl };
}

/**
 * 请求停止一个会话（停止腿的**唯一实现**）：WS `cancelAgent` + 1.5s 内无
 * `cancelAgentResult` 回落 `interrupt`（pre-restart 实例静默丢未知帧）。
 *
 * 调用面：**只**由 [[confirmStopSession]] 的确认回调调用（人工取消闸，2026-11-28）——
 * 本函数是「现在就发」的原语，不含任何询问；人点的那一下必须先过确认闸。
 * 后端**没有** session 级 pause 端点，所以「暂停」语义当前就等于这条停止请求。
 * @param {string} sid 会话 id
 */
export function requestStopSession(sid) {
  const sessionId = String(sid || '');
  if (!sessionId) return;
  sendWs({ type: 'cancelAgent', sessionId });
  if (pendingCancelTimers.has(sessionId)) clearTimeout(pendingCancelTimers.get(sessionId));
  pendingCancelTimers.set(sessionId, setTimeout(() => {
    pendingCancelTimers.delete(sessionId);
    sendWs({ type: 'interrupt', sessionId });
  }, CANCEL_FALLBACK_MS));
}

// ── 人工取消闸（作者令 2026-11-28；误取消 #3270 事故批）────────────────────
// 事故：网页控制台把后台智能体 #3270 误取消了。作者令：**人**取消后台智能体一律先出
// 产品确认弹窗，并明确显示目标名称与取消后果。
//
// 本闸是人工入口的**唯一**取消路径（弹窗页脚停止钮 / 手机悬浮终止钮 / 子智能体面板
// 行级删除运行行 / 错误恢复卡的「取消任务」）。纪律逐条：
//   · 复用产品既有确认弹窗（modal.js showConfirm → #delete-box 单源），不发明第二套；
//   · 明确显示目标名称 + 后果；确认钮文案明写「停止该智能体」，保留键写「保留」
//     （「取消」一词在取消动作的语境里两义，故不在该键上复用它）；
//   · 默认焦点 = 保留/返回（showConfirm opts.focus:'keep'）；
//   · Esc / 返回 / 遮罩 / 关闭 / 失焦 ⇒ 只关不发（hideModals 清空待确认账本）；
//   · 确认后**恰一次**，且只用开窗时捕获的 sessionId（绑定原目标——绝不在确认那一刻
//     去读「当前是谁」，那是切换目标误杀族的根因）；
//   · 目标已终结/消失 ⇒ 无害退出：不弹窗、不发帧（弹窗期间目标自己结束的，确认时
//     再判一次）；
//   · **失败关闭**（续验 #3297，作者令 2026-11-28）：确认宿缺失、#delete-box 游离出
//     文档、或打开途中抛错 ⇒ 一律零 `cancelAgent`，并给一条可见提示（复用 showToast）。
//     绝不因为「弹不出来」就替用户按下取消——问不到人就不动手。
//
// 语义边界（不改）：`cancelAgent` 帧语义、requestStopSession 的 1.5s interrupt 回落、
// 后台**命令**取消（bg 任务任务书的 cancelBackgroundJob，另一条腿）与程序化
// AgentControl（后端 API）均不经过本闸。

/** 已终结的状态档：这些状态下的 cancel 是空动作（终态已落，断了也无事可断）。 */
export const TERMINAL_CANCEL_STATUSES = new Set(['done', 'stopped', 'failed']);

/** 目标是否已终结（人工取消闸的无害退出判据）。 */
export function isCancelTargetGone(status) {
  return TERMINAL_CANCEL_STATUSES.has(String(status || ''));
}

/**
 * 确认宿缺失/打不开时的可见提示（失败关闭的唯一副作用面）。
 * 复用产品既有暂态通知单源（showToast）；连通知宿主都没有时也不能再抛一次错——
 * 一次点击的最坏结果是「没有提示」，绝不能是「悄悄取消了」。
 */
function notifyCancelUnavailable() {
  try {
    showToast(t('manage.cancelUnavailable'), 'error');
  } catch {
    /* 无通知宿主：零副作用（不弹窗、不发帧、不抛错）。 */
  }
}

/**
 * 打开人工取消确认窗，返回「是否真的把问题摆到了用户面前」。
 * 失败关闭（续验 #3297，作者令 2026-11-28）：宿主缺失 / #delete-box 已游离出文档 /
 * 打开途中抛错 ⇒ 一律**零取消请求**，绝不退化成「没弹就问过了、直接发」。
 * 打不开时顺手摘掉可能已挂上的待确认账本：否则下一次无关弹窗点确认会补发这次取消。
 */
function openCancelConfirm(title, message, onConfirm) {
  if (!canShowConfirm()) return false;
  try {
    return showConfirm(title, message, onConfirm, {
      tone: 'danger',
      confirmLabel: t('manage.cancelConfirm'),
      keepLabel: t('manage.cancelKeep'),
      focus: 'keep',
      failClosed: true, // 宿主在 showConfirm 内部被判缺失时也不代执行 onConfirm
    }) === true;
  } catch {
    disarmConfirm(onConfirm);
    return false;
  }
}

/**
 * 人工取消后台智能体的确认闸（唯一人工入口的共用实现）。
 * @param {{sessionId?: string, name?: string, status?: string,
 *   statusOf?: (() => string)|null, onConfirmed?: Function, onDismissed?: Function,
 *   onUnavailable?: Function}} opts
 * @returns {boolean} 是否真的弹出了确认窗；false = 目标已终结/无 id（无害退出）
 *   或**确认窗打不开**（失败关闭：零取消请求 + 可见提示，入口据此保留自身状态）
 */
export function confirmStopSession(opts = {}) {
  const sessionId = String(opts.sessionId || '');
  if (!sessionId) return false;
  const statusOf = typeof opts.statusOf === 'function' ? opts.statusOf : null;
  const goneNow = () => isCancelTargetGone(opts.status)
    || (!!statusOf && isCancelTargetGone(statusOf()));
  // 目标已终结/消失：无害退出（不弹窗、不发帧、不报错）。
  if (goneNow()) { opts.onDismissed?.(); return false; }
  let fired = false; // 恰一次（双保险：confirmDeleteSession 已在回调前清账本）
  // 确认动作：只发开窗时捕获的 sessionId（绑定原目标），且只发一次。
  const onConfirm = () => {
    if (fired) return;
    fired = true;
    // 弹窗期间目标自己结束/消失 ⇒ 无害退出，不补发一次无效取消。
    if (goneNow()) { opts.onDismissed?.(); return; }
    requestStopSession(sessionId); // 绑原目标（开窗时捕获的值）
    opts.onConfirmed?.();
  };
  const name = String(opts.name || '').trim();
  const message = t('manage.cancelTarget', { name: name || sessionId })
    + ' ' + t('manage.cancelConsequence');
  if (!openCancelConfirm(t('manage.cancelTitle'), message, onConfirm)) {
    // 失败关闭（续验 #3297）：没问过用户 ⇒ 零取消请求 + 可见提示。
    opts.onUnavailable?.();
    notifyCancelUnavailable();
    return false;
  }
  return true;
}

/** Wire stop/retry actions for a session.
 *  stop = cancelAgent (terminal) with interrupt fallback for pre-upgrade
 *  backends (see CANCEL_FALLBACK_MS); retry = restartAgent soft only.
 *  @param {{root: HTMLElement, stopBtn: HTMLButtonElement, retryBtn: HTMLButtonElement}} bar
 *  @param {() => string} getSessionId
 *  @param {() => ({name?: string, status?: string})} [getTargetMeta] 目标名称/状态解析
 *    （人工取消确认弹窗的「目标名称 + 是否已终结」读数面；缺省则只显示会话 id）。 */
export function bindManageActions(bar, getSessionId, getTargetMeta) {
  const readMeta = typeof getTargetMeta === 'function' ? getTargetMeta : null;
  bar.stopBtn.addEventListener('click', () => {
    const sid = getSessionId();
    if (!sid) return;
    const meta = (readMeta && readMeta()) || {};
    // 人工取消确认批（作者令 2026-11-28）：先出确认弹窗；toast 只在**确认后**说
    // 「已发送停止指令」（此前点了就喊，取消后仍留一条谎话）。
    confirmStopSession({
      sessionId: sid,
      name: meta.name,
      status: meta.status,
      statusOf: readMeta ? () => (readMeta() || {}).status : null,
      onConfirmed: () => showToast(t('manage.stopSent'), 'info'),
    });
  });
  bar.retryBtn.addEventListener('click', () => {
    const sid = getSessionId();
    if (!sid) return;
    sendWs({ type: 'restartAgent', sessionId: sid, level: 'soft' });
    showToast(t('manage.retrySent'), 'info');
  });
}

/** State-linked visibility + permission matrix.
 *  entry.meta: { status, kind, stuck: {idleSecs, action}|null, retries, startedAt }
 *  sessionId（可选）：node-/dispatcher- 单次会话的 stop-only 放行判定键。 */
export function syncManageControls(bar, meta, sessionId) {
  if (!bar) return;
  const policy = managePolicy(meta.kind || '', sessionId);
  const status = meta.status || '';
  const processing = isProcessingStatus(status);
  const retryable = isRetryableStatus(status, meta);

  if (!policy.operable) {
    // Read-only: greyed, disabled, tooltip explains why.
    for (const btn of [bar.stopBtn, bar.retryBtn]) {
      btn.disabled = true;
      btn.classList.add('readonly');
      btn.title = policy.reason;
      btn.style.display = 'flex';
    }
    return;
  }
  // Operable: show only when the action makes sense (no dead buttons).
  bar.stopBtn.disabled = false;
  bar.retryBtn.disabled = false;
  bar.stopBtn.classList.remove('readonly');
  bar.retryBtn.classList.remove('readonly');
  bar.stopBtn.title = t('manage.stop');
  bar.retryBtn.title = t('manage.retry');
  bar.stopBtn.style.display = processing ? 'flex' : 'none';
  // 单次会话（node-/dispatcher-）：cancel + 重新触发取代 restart——retry 恒隐。
  bar.retryBtn.style.display = policy.projectFlow ? 'none' : (retryable ? 'flex' : 'none');

  // Retries chip (agentRetryStatus count) — visible once > 0.
  if (bar.retriesEl) {
    const n = meta.retries || 0;
    bar.retriesEl.style.display = n > 0 ? '' : 'none';
    bar.retriesEl.textContent = '×' + n;
    bar.retriesEl.title = t('manage.retry') + ' ×' + n;
  }
  // Uptime — from agentStart arrival (frontend) or snapshot startedAt.
  if (bar.uptimeEl) {
    const started = meta.startedAt || null;
    if (started && status !== 'done') {
      bar.uptimeEl.style.display = '';
      bar.uptimeEl.textContent = t('manage.uptime', { time: fmtUptime(Date.now() - started) });
    } else {
      bar.uptimeEl.style.display = 'none';
    }
  }
}
