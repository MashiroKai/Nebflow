import { renderProviderFailureStatus, isSessionFrozenExpired } from './providerFailureStatus.js';
// bgAgentPopup.js — Live message viewer for background sub-agents.
//
// When an agent uses the Delegate/SubTask tool, sub-agent events arrive with
// nodeSessionId = "delegate-<agentName>-<uuid>" / "subtask-<uuid>" (backend protocol). This
// module intercepts those events in ws.js (via setBgAgentStepInterceptor)
// and renders them into a popup ChatView — the same pattern as flowAgentPopup.js.
//
// The user opens the popup by clicking the bg-agent dropdown entry.

import { ChatView, setActiveView, activeView, chatViews } from './chatView.js';
import { sendTrackedGetHistory, matchHistoryResponse, MAX_AUTO_RETRIES } from './chat/historyPagination.js';
import { renderGateBegin, renderGateEnd } from './chat/renderGate.js';
import { sendWs, onMessage, onReconnect, setBgAgentStepInterceptor } from './ws.js';
import { listScopedTasks, onDurableTasksChanged, refreshScopedTasks } from './delegateChainProvider.js';
import { taskExecutionPresentation } from './subagentRevision.js';
import { restoreFromBackendHistory } from './persistence.js';
import { isBgAgentId, truncateMiddle, shouldFollowBottom, initScrollFollow, statusIcon } from './utils.js';
import { nfIconHtml } from './iconButtons.js';
import state from './state.js';
import { key } from './branding.js';
import { t } from './i18n.js';
import { buildManageBar, bindManageActions, syncManageControls, onCancelResult, isFailedSnapshotStatus, fmtUptime } from './managePanel.js';
import { createUiButton, createUiCloseButton } from './uiKit.js';
import { buildPanelTitleCapsule } from './mobile/panelHeader.js';
import { placeStandPopover } from './components/standSelect.js';
import { EFFORT_OPTIONS, EFFORT_LADDER, EFFORT_BUDGETS, modelNameOf, providerOf } from './composerCapsules.js';
import { h } from './dom.js';
import { isErrorReason, errorTileText, errorIcon, reasonText } from './errorRecovery.js';
// 冻结态误报批（2026-11-05）：页脚冻结词按呈现分类分词（自动恢复族 vs 需人介入族）。
import { FREEZE_KIND, freezeKindOf } from './freezeState.js';
import { cleanupCardIframes } from './cardRegistry.js';
// 两层架构批（2026-10-09 · 规格 §A 净化）：弹窗只留 G4 单查一个数据缝——星型区
// （G3 children）迁任务列表（§B）、flow 节点区迁 L1 委托流程图（§C）、归档动作
// 全后台化（引擎终态自动归档 + L2 抽屉管理）。收起式摘要条 = 九点⑦承载面平移的
// 可见性保底（作者裁定：弹窗保留收起式摘要条承载 brief/结果）。
import { fetchDelegateDetail, isDelegateDomainId } from './delegateApi.js';
// 修订批（九点⑦ · 2026-10-09）：判词→状态映射（结果区词面）——stub 读取口单源。
import { verdictToStatus } from './delegateChainStub.js';
// #752 面板进展可见化：弹窗内「会话在做什么」条（最近动作 + 本会话后台任务行，
// 点击行 = 输出详情卡）。挂载/卸载与 openStepPopup/closeStepPopup 成对。
import { mountSessionWorkStrip, unmountSessionWorkStrip } from './bgAgentWorkStrip.js';
// 会话信息头批（2026-12-05 作者令「智能体对话窗口，也缺少了比如说插件，任务，等细节」）：
// 弹窗头下的**可折叠信息头**（项目/任务/插件/产物/状态读数）。状态读数单点 = 引擎
// DelegateCard.readingOf（经 /delegates/:id/card），本模块零推导。
import { mountAgentInfoHeader, unmountAgentInfoHeader, cleanHeading } from './bgAgentInfoHeader.js';
// 弹窗退场批（作者令 2026-10-31②）：手机层查看器铺满屏 + 左上返回（桌面零变化）。
import { mobileSheetBack, isMobileLayer } from './mobile/popSheet.js';
// 手机端简化批（作者令 2026-11-06 10:00/12:03）：手机层 chrome 化——顶带状态胶囊
// / ⋯ 详情浮层 / 右下悬浮终止钮 / 标题行 ✕ 退役；摘要条与「会话在做什么」条迁入
// ⋯ 详情（六条口径见 bgAgentMobileChrome.js 文件头）。桌面零变化（模块首闸
// body.mobile-layer；返回 null = 桌面原路径）。
import { mountBgAgentMobileChrome, closeBgAgentMobileChrome } from './bgAgentMobileChrome.js';
import { createVirtualList, prepareMessagesForPopup, attachMarkdownExpandButtons } from './bgAgentVirtualList.js';
import { BGAGENT_BOTTOM_CHROME, watchBottomReserve } from './mobile/bottomChrome.js';

// P2-4 cycle cut（flowAgentPopup 同款先例）：showToast 动态 import 破环。净化批
// （2026-10-09）后本文件暂零 toast 消费点（归档入口已迁 L2 抽屉）——常量在册保留
// （失去调用点的件先留＝projcreate 先例，键 face 归清理批）。
const showToast = (msg, type) =>
  import('./modal.js').then((m) => m.showToast(msg, type)).catch(() => {});

// ── delegate 摘要条样式（两层架构批 2026-10-09 · 规格 WF-01 净化形态；自注入，
//    不动 flowAgentPopup 的共享 POPUP_CSS——两弹窗模块同载但样式域分离）──────────
// 净化（用户需求 1 + 规格 §A）：详情条旧件（子代理 ×N 计数／星型子代理行族／
// flow 节点区／头部归档小图标）全部移除——子代理显示迁任务列表（§B），归档动作
// 全后台化（引擎终态自动归档 + L2 抽屉管理）。保留 = 收起式摘要条（九点⑦承载面
// 平移的可见性保底：一行摘要 + 点开 brief/结果全文）。
if (typeof document !== 'undefined' && !document.getElementById('bgagent-delegate-strip-css')) {
  document.head.insertAdjacentHTML('beforeend', `<style id="bgagent-delegate-strip-css">
/* panel-ia 批（2026-11-03）：摘要条材质/字阶全面走 --ds-* 槽（原来裸灰值 +
   非阶梯字号），条内两层（收起行 / 展开体）语言同源。 */
.bgagent-delegate-strip {
  border-bottom: var(--ds-border-width) solid var(--ds-border-hairline);
  padding: var(--ds-space-2) var(--ds-space-3);
  font-size: var(--ds-fs-hint);
}
/* 模型粒度批（作者令 2026-11-06 20:36「点击具体的对话框里去选择切换」）：弹窗头
   模型**单切**下拉（会话级 override，WS setSessionModel 单点）——类切 = 同类全部
   会话一起变（/model 面板 / 设置面）；这里是单会话粒度。
   ── 下拉收编批（作者令 2026-11-07「选择模式的下拉有bug，不美观」）────────────
   断因：本块自己画了一套原生 select 的脸（透明底 + 裸 hairline 边 + 8px 圆角 +
   零字族 + 零上下内距），类名末段是 switch ⇒ 没进任何输入面成员表 ⇒
   全站唯一输入面标准（css/inputSurface.css）根本管不到它：实测 16px 高、11px 字、
   原生箭头 + 自画边框两套箭头语言并存，这就是作者看到的「不美观」。
   修法：造型全部交还标准（裸件档 + 下拉档，本类已登记进
   css/inputSurface.css 的两个成员表），本块**只留几何**（flex/宽度上限/字档/
   纵向内距）——底/边/圆角/影/箭头/焦点环一处都不许在这里写（I2 判据）。 */
.bgagent-external-model-input { color: var(--color-text); }
.bgagent-model-switch {
  flex: 0 1 auto;
  min-width: 0; max-width: 14rem;
  padding-block: var(--ds-space-half); padding-left: var(--ds-space-2);
  font-size: var(--ds-fs-meta); color: var(--ds-text-muted);
  text-overflow: ellipsis;
}
/* 头部布局（作者令 2026-11-07「窗口关闭按钮应该靠右」）：名字槽吃掉全部剩余宽度，
   模型控件与关闭键因此被推到行尾（右缘对齐）。只挂 .bgagent-overlay 作用域——
   姊妹弹窗 flowAgentPopup 的头部（有 .flow-agent-subtitle 自带 margin-right:auto）
   逐像素不变。 */
.bgagent-overlay .flow-agent-header .flow-agent-name { margin-right: auto; }
/* 收起式摘要条（WF-01）：默认收起 = 一行（任务 chip + brief 摘要 + 结果词 +
   展开 chevron）；点开 = 任务 brief 全文 + 判词 + 报告全文（九点⑦正文不丢）。 */
.bgagent-strip-toggle {
  display: flex; align-items: center; gap: var(--ds-space-2); min-width: 0; width: 100%;
  padding: var(--ds-space-half) 0; border: none; background: transparent; color: inherit;
  font: inherit; text-align: left; cursor: pointer;
}
.bgagent-strip-toggle:hover .bgagent-strip-briefline { color: var(--color-text, inherit); }
.bgagent-strip-chip {
  flex-shrink: 0; padding: var(--ds-space-hair) var(--ds-space-2); border-radius: var(--ds-radius-input);
  font-size: var(--ds-fs-meta); font-weight: var(--ds-fw-title);
  letter-spacing: var(--ds-ls-body);
  color: var(--ds-text-muted);
  background: var(--color-frame-hover);
}
.bgagent-strip-briefline {
  flex: 1 1 auto; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  color: var(--ds-text-muted);
}
.bgagent-strip-result {
  flex-shrink: 0; font-weight: 500; color: var(--color-text, inherit);
}
.bgagent-strip-result[hidden] { display: none; }
.bgagent-strip-chev {
  flex-shrink: 0; width: 12px; height: 12px; display: inline-flex;
  color: var(--ds-text-dim);
  transition: transform var(--ds-dur-hover) var(--ds-ease-std);
}
.bgagent-strip-chev svg { width: 12px; height: 12px; display: block; }
.bgagent-strip-toggle[aria-expanded="true"] .bgagent-strip-chev { transform: rotate(180deg); }
.bgagent-strip-body {
  margin-top: var(--ds-space-2); padding-top: var(--ds-space-2); border-top: var(--ds-border-width) dashed var(--ds-border-hairline);
  max-height: 38vh; overflow-y: auto;
  display: flex; flex-direction: column; gap: var(--ds-space-half);
}
.bgagent-strip-body[hidden] { display: none; }
.bgagent-strip-plugins {
  color: var(--ds-text-dim);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.bgagent-strip-sec {
  display: flex; flex-direction: column; gap: var(--ds-space-half); min-width: 0;
}
/* hidden 属性守卫（修订批截图期发现）：author display 规则会压过 UA 的
   [hidden]{display:none}——结果区（在飞无判词）收起时以空壳区透出。零空区
   纪律（数据到位才显）靠本守卫成立。toggle 亦在册（任务面去重批 2026-11-07：
   桌面结果条在飞期整行缺席，flex 声明同样会压掉 [hidden]）。 */
.bgagent-strip-sec[hidden],
.bgagent-strip-verdict[hidden],
.bgagent-strip-toggle[hidden] { display: none; }
.bgagent-strip-sec-label {
  font-weight: var(--ds-fw-title); font-size: var(--ds-fs-meta);
  letter-spacing: var(--ds-ls-body);
  color: var(--ds-text-dim); flex-shrink: 0;
}
.bgagent-strip-tasktext {
  font-size: var(--ds-fs-hint); line-height: var(--ds-lh-body); color: var(--ds-text);
  white-space: pre-wrap; word-break: break-word;
  max-height: 88px; overflow-y: auto;
}
.bgagent-strip-verdict {
  display: flex; align-items: baseline; gap: var(--ds-space-2); min-width: 0;
  font-size: var(--ds-fs-hint); color: var(--ds-text);
}
.bgagent-strip-verdict-word { flex-shrink: 0; font-weight: 500; }
.bgagent-strip-verdict-reason {
  min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  color: var(--ds-text-muted);
}
.bgagent-strip-report {
  font-size: var(--ds-fs-hint); line-height: var(--ds-lh-body); color: var(--ds-text);
  white-space: pre-wrap; word-break: break-word;
  max-height: 132px; overflow-y: auto;
}
.bgagent-history-bar {
  display: flex; justify-content: center; align-items: center;
  padding: var(--ds-space-2) 0;
  flex-shrink: 0;
}
.bgagent-history-bar[hidden] { display: none; }
.bgagent-load-more-btn {
  padding: var(--ds-space-1) var(--ds-space-3);
  border-radius: var(--ds-radius-pill);
  border: var(--ds-border-width) solid var(--ds-border-hairline);
  background: var(--color-frame-hover);
  color: var(--ds-text-muted);
  font-size: var(--ds-fs-meta);
  cursor: pointer;
}
.bgagent-load-more-btn:hover:not(:disabled) {
  color: var(--color-text);
  border-color: var(--color-frame-border);
}
.bgagent-load-more-btn:disabled {
  opacity: 0.65;
  cursor: default;
}
.bgagent-history-end {
  font-size: var(--ds-fs-meta);
  color: var(--ds-text-dim);
  padding: var(--ds-space-half) 0;
}
.bgagent-overlay .flow-agent-chat {
  overflow-anchor: none;
  overflow-x: hidden;
}
.bgagent-vspacer-top,
.bgagent-vspacer-bottom {
  flex-shrink: 0;
  width: 100%;
  pointer-events: none;
}
.bgagent-md-expand-btn,
.ds-tool-expand-more {
  display: inline-flex; align-items: center;
  margin-top: var(--ds-space-2);
  padding: var(--ds-space-half) var(--ds-space-2);
  border-radius: var(--ds-radius-input);
  border: var(--ds-border-width) solid var(--ds-border-hairline);
  background: var(--color-frame-hover);
  color: var(--ds-text-muted);
  font-size: var(--ds-fs-meta);
  cursor: pointer;
}
.bgagent-md-expand-btn:hover,
.ds-tool-expand-more:hover {
  color: var(--color-text);
}
/* ── 统一面板标准重构（desktop + mobile 同律）─────────────────────────── */
.bgagent-overlay.flow-agent-overlay.fullscreen {
  position: fixed;
  inset: 0;
  z-index: 1000;
  display: flex;
  align-items: center;
  justify-content: center;
  visibility: visible;
}
.bgagent-overlay .flow-agent-modal {
  position: relative;
  left: auto; top: auto; transform: none;
  margin: auto;
  width: min(760px, calc(100vw - 48px));
  height: min(84vh, 860px);
  overflow: hidden;
  transition: width var(--ds-dur-panel, 220ms) var(--ds-ease-std, cubic-bezier(0.2, 0.8, 0.2, 1)),
              height var(--ds-dur-panel, 220ms) var(--ds-ease-std, cubic-bezier(0.2, 0.8, 0.2, 1));
}
.bgagent-overlay .flow-agent-modal.is-expanded {
  width: calc(100vw - 32px);
  height: calc(100vh - 32px);
  max-width: none;
  max-height: none;
}
body.mobile-layer .bgagent-overlay .flow-agent-modal {
  width: 100%;
  height: 100%;
  margin: 0;
}
.bgagent-floating-header {
  position: absolute;
  top: 0; left: 0; right: 0;
  z-index: 8;
  display: grid;
  grid-template-columns: 1fr auto 1fr;
  align-items: center;
  gap: var(--ds-space-2);
  padding: 14px 16px 8px;
  background: transparent;
  border: 0;
  pointer-events: none;
}
.bgagent-floating-header > * {
  pointer-events: auto;
}
.bgagent-floating-header #bgagent-close {
  justify-self: start;
}
.bgagent-floating-header .bgagent-title-capsule {
  position: relative;
  top: auto; left: auto; transform: none;
  justify-self: center;
  min-width: 0;
  max-width: min(440px, 100%);
  padding: 7px 18px;
  border-radius: var(--ds-radius-pill);
  border: 1px solid var(--glass-border);
  background: var(--nf-glass-input-bg);
  -webkit-backdrop-filter: var(--nf-glass-input-filter);
  backdrop-filter: var(--nf-glass-input-filter);
  color: var(--color-text);
  font-size: var(--ds-fs-body);
  font-weight: var(--ds-fw-title);
  box-shadow: var(--btn-shadow);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  text-align: center;
}
.bgagent-header-actions {
  justify-self: end;
}
.bgagent-info-fab,
.bgagent-expand-fab {
  position: relative;
}
.bgagent-header-actions .ui-pill-btn svg,
.bgagent-header-actions .g2-fab svg {
  width: 18px;
  height: 18px;
  stroke-width: 2;
  display: block;
  flex-shrink: 0;
}
.bgagent-info-fab.has-alert::after {
  content: '';
  position: absolute;
  top: 5px;
  right: 5px;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--color-error, #ef4444);
  pointer-events: none;
}
.bgagent-detail-popover {
  position: absolute;
  top: 62px;
  right: 16px;
  width: min(440px, calc(100% - 32px));
  max-height: 62vh;
  overflow-y: auto;
  z-index: 12;
  background: var(--ds-surface);
  border: 1px solid var(--glass-border);
  border-radius: var(--ds-radius-shell);
  box-shadow: var(--ds-shadow-panel);
  padding: var(--ds-space-2);
}
.bgagent-detail-popover[hidden] {
  display: none;
}
.bgagent-overlay .flow-agent-chat {
  padding-top: 72px;
  scroll-padding-top: 72px;
  padding-bottom: calc(var(--bgagent-chat-reserve, 0px) + var(--ds-space-3, 12px));
  scroll-padding-bottom: calc(var(--bgagent-chat-reserve, 0px) + var(--ds-space-3, 12px));
}
/* ── 底部控制栏（无边框轻盈悬浮设计，desktop + mobile 统一）──────────── */
.bgagent-bottom-bar {
  position: absolute;
  bottom: 0; left: 0; right: 0;
  z-index: 8;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 16px 14px;
  pointer-events: none;
}
.bgagent-bottom-bar .bgagent-bottom-pill {
  pointer-events: auto;
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 12px;
  border-radius: var(--ds-radius-pill);
  background: var(--nf-glass-input-bg);
  -webkit-backdrop-filter: var(--nf-glass-input-filter);
  backdrop-filter: var(--nf-glass-input-filter);
  border: none;
  box-shadow: var(--nf-glass-shadow);
}
.bgagent-bottom-pill .bgagent-status-chip,
.bgagent-bottom-pill .bgagent-think-chip,
.bgagent-bottom-pill .bgagent-model-chip {
  height: 28px;
  background: transparent;
  border: none;
  box-shadow: none;
  font-family: inherit;
  font-size: var(--ds-fs-meta);
  font-weight: 500;
  border-radius: var(--ds-radius-pill);
}
.bgagent-bottom-pill .bgagent-status-chip {
  width: auto;
  max-width: 190px;
  flex: 0 1 auto;
  overflow: hidden;
  padding: 0 8px 0 4px;
  gap: 6px;
}
.bgagent-bottom-pill .bgagent-status-chip .composer-status-dot {
  width: 7px;
  height: 7px;
}
.bgagent-bottom-pill .bgagent-status-chip .composer-status-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.bgagent-bottom-pill .bgagent-think-chip,
.bgagent-bottom-pill .bgagent-model-chip {
  padding: 0 10px;
  transition: background-color var(--ds-dur-hover) var(--ds-ease-std),
              color var(--ds-dur-hover) var(--ds-ease-std);
}
.bgagent-bottom-pill .bgagent-think-chip {
  margin-left: auto;
  margin-right: 0;
  max-width: 136px;
}
.bgagent-bottom-pill .bgagent-model-chip {
  margin-left: 0;
  max-width: 184px;
  text-overflow: ellipsis;
}
@media (hover: hover) {
  .bgagent-bottom-pill .bgagent-think-chip:hover,
  .bgagent-bottom-pill .bgagent-model-chip:hover {
    background: var(--ds-wash-16, rgba(128, 128, 128, 0.14));
    border-color: transparent;
  }
}
.bgagent-bottom-pill .bgagent-think-chip[aria-expanded="true"],
.bgagent-bottom-pill .bgagent-model-chip[aria-expanded="true"] {
  background: var(--ds-wash-16, rgba(128, 128, 128, 0.14));
}
body.mobile-layer .bgagent-overlay .bgagent-bottom-bar {
  gap: 8px;
  padding: 8px 12px calc(10px + env(safe-area-inset-bottom, 0px));
}
body.mobile-layer .bgagent-overlay .bgagent-bottom-pill {
  gap: 2px;
  padding: 5px 8px;
  overflow: hidden;
}
body.mobile-layer .bgagent-overlay .bgagent-status-chip {
  max-width: 120px;
  padding: 0 6px 0 4px;
}
body.mobile-layer .bgagent-overlay .bgagent-think-chip {
  max-width: 100px;
  padding: 0 8px;
}
body.mobile-layer .bgagent-overlay .bgagent-model-chip {
  flex: 0 1 auto;
  min-width: 0;
  max-width: 120px;
  padding: 0 8px;
}
.bgagent-turn-actions {
  pointer-events: auto;
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.bgagent-turn-actions .ds-turn-btn {
  border: none;
  box-shadow: var(--nf-glass-shadow);
}
.bgagent-turn-actions .ds-turn-btn--retry {
  background: var(--nf-glass-input-bg);
  -webkit-backdrop-filter: var(--nf-glass-input-filter);
  backdrop-filter: var(--nf-glass-input-filter);
  color: var(--color-text);
  border: none;
  box-shadow: var(--nf-glass-shadow);
}
@media (hover: hover) {
  .bgagent-turn-actions .ds-turn-btn--retry:hover:not(:disabled) {
    background: var(--ds-wash-16, rgba(128, 128, 128, 0.14));
    border-color: transparent;
  }
}
.bgagent-overlay .flow-agent-footer {
  display: none;
}
</style>`);
}

/** 判词 → 行状态词键（与 taskList.DELEGATE_WORD_KEY 同族映射；零 locale 新键）。
 *  #566：blocked 词退役（verdictToStatus 已把退役判词折 completed），不再出
 *  「已阻断」徽章；引擎 failed/cancelled 真值终态行照常出词。 */
const STRIP_VERDICT_KEY = {
  completed: 'flowmap.done',
  failed: 'flowmap.fail',
  cancelled: 'flowmap.st.cancelled',
  'ready-to-merge': 'delegate.readyToMerge',
};

/** 收起/展开 chevron（与 taskList 折叠钮同一 lucide 描边语言，内联 SVG 单源）。 */
const STRIP_CHEV_SVG = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m6 9 6 6 6-6"/></svg>';

/**
 * 挂 delegate 收起式摘要条（两层架构批 2026-10-09 · 规格 WF-01）：任务 brief 摘要
 * 一行 + 结果词（收起态）；点开展开 = brief 全文 + 判词 + 报告全文（九点⑦正文面）。
 * 仅 delegate 域会话（delegate-* 与 external-* 前缀）。数据 = G4 聚合单查（record
 * .plugins/record.archivedAt/verdict/record.reportDetail/record.taskId）；来源失败
 * → 条整体缺席（fail-soft）。brief 正文 = 会话历史首条注入行（getHistoryPage 回执
 * 侧 fillStripTaskBody 单点回填——G4 task 键只有台账标题截断形，正文唯一权威在历史）。
 * @param {string} nodeSessionId @param {Element} modal @param {Element} chatContainer
 * @param {{ hideTask?: boolean }} [opts] 任务面去重批（作者令 2026-11-07「顶部的任务
 *   可以不显示，因为蓝色气泡里已经包含了」）：桌面头部**不再承载任务**——任务全文的
 *   权威呈现面 = 会话流里的注入气泡（点来源行可展开逐字全文，见
 *   js/chat/injectedRows.js「Default-collapsed」段）+ 页脚 .fa-task 单行。桌面条因此
 *   收成**结果条**（判词/报告/批次 plugins），在飞期（无判词无报告）整条缺席 =
 *   作者要的「顶部不显示任务」形态。手机层不动（⋯ 详情里的任务全文是 2026-11-06
 *   手机简化批口径③的载力面，收进详情正是为了不在主界面重复）。
 */
function mountDelegateStrip(nodeSessionId, modal, chatContainer, opts) {
  if (!isDelegateDomainId(nodeSessionId)) return;
  const hideTask = !!(opts && opts.hideTask);
  const strip = document.createElement('div');
  strip.className = 'bgagent-delegate-strip';
  strip.dataset.delegateStrip = nodeSessionId;
  if (hideTask) strip.dataset.taskFace = 'hidden'; // 任务面去重批：桌面条不承载任务
  strip.hidden = true; // 数据到位才显（零空条）
  modal.insertBefore(strip, chatContainer);

  // 收起态一行：任务 chip + brief 摘要 + 结果词 + chevron（手机层）；
  // 桌面（hideTask）= 结果 chip + 结果词 + chevron（任务面整体不建）。
  const toggle = document.createElement('button');
  toggle.type = 'button';
  toggle.className = 'bgagent-strip-toggle';
  toggle.setAttribute('aria-expanded', 'false');
  const chip = document.createElement('span');
  chip.className = 'bgagent-strip-chip';
  chip.textContent = t(hideTask ? 'flowmap.archive.resultLabel' : 'flowmap.archive.taskLabel');
  const briefLine = document.createElement('span');
  briefLine.className = 'bgagent-strip-briefline';
  const resultWord = document.createElement('span');
  resultWord.className = 'bgagent-strip-result';
  resultWord.hidden = true; // 在飞无判词 = 缺席（零空位）
  const chev = document.createElement('span');
  chev.className = 'bgagent-strip-chev';
  chev.innerHTML = STRIP_CHEV_SVG;
  chev.setAttribute('aria-hidden', 'true');
  toggle.appendChild(chip);
  if (!hideTask) toggle.appendChild(briefLine);
  toggle.appendChild(resultWord);
  toggle.appendChild(chev);
  if (hideTask) toggle.hidden = true; // 有结果才出（在飞期整条缺席）
  strip.appendChild(toggle);

  // 展开态正文：plugins 数据行（G4）+ 任务 brief 全文（仅手机层）+ 结果（判词/报告）。
  const body = document.createElement('div');
  body.className = 'bgagent-strip-body';
  body.hidden = true; // 默认收起（WF-01）
  const plugins = document.createElement('div');
  plugins.className = 'bgagent-strip-plugins';
  body.appendChild(plugins);

  let taskText = null; // 桌面 hideTask ⇒ null（fillStripTaskBody 侧零写点）
  if (!hideTask) {
    const taskSec = document.createElement('div');
    taskSec.className = 'bgagent-strip-sec';
    const taskLabel = document.createElement('span');
    taskLabel.className = 'bgagent-strip-sec-label';
    taskLabel.textContent = t('flowmap.archive.taskLabel');
    taskSec.appendChild(taskLabel);
    taskText = document.createElement('div');
    taskText.className = 'bgagent-strip-tasktext';
    taskText.hidden = true; // 正文到位才显（零空区）
    taskSec.appendChild(taskText);
    body.appendChild(taskSec);
  }

  const resultSec = document.createElement('div');
  resultSec.className = 'bgagent-strip-sec';
  const resultLabel = document.createElement('span');
  resultLabel.className = 'bgagent-strip-sec-label';
  resultLabel.textContent = t('flowmap.archive.resultLabel'); // 「结果」——节点详情同键
  resultSec.appendChild(resultLabel);
  const verdictRow = document.createElement('div');
  verdictRow.className = 'bgagent-strip-verdict';
  const verdictWord = document.createElement('span');
  verdictWord.className = 'bgagent-strip-verdict-word';
  const verdictReason = document.createElement('span');
  verdictReason.className = 'bgagent-strip-verdict-reason';
  verdictRow.appendChild(verdictWord);
  verdictRow.appendChild(verdictReason);
  resultSec.appendChild(verdictRow);
  const reportText = document.createElement('div');
  reportText.className = 'bgagent-strip-report';
  resultSec.appendChild(reportText);
  resultSec.hidden = true; // 无判词无报告 = 缺席（在飞常态）
  body.appendChild(resultSec);
  strip.appendChild(body);

  // 收起/展开（单条内切换；对话流不受影响——脚注/弹窗机制零触碰）。
  toggle.addEventListener('click', () => {
    const open = body.hidden;
    body.hidden = !open;
    toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
  });

  /** G4 单查（并行面已随星型区移除——弹窗只剩一个数据缝）；失败 → 条缺席。 */
  fetchDelegateDetail(nodeSessionId).then((detail) => {
    if (!popupOverlay || currentStepId !== nodeSessionId) return; // 弹窗已切走 → 静默弃
    const record = (detail && detail.record && typeof detail.record === 'object') ? detail.record : null;
    if (!detail) return; // 拉取失败 → 条缺席（fail-soft，弹窗主体不受影响）
    const pluginNames = record && Array.isArray(record.plugins)
      ? record.plugins.map((p) => String(p || '')).filter(Boolean) : [];
    if (pluginNames.length) {
      plugins.textContent = `plugins: ${pluginNames.join(', ')}`; // 数据原文非文案
      plugins.title = plugins.textContent;
    } else {
      plugins.hidden = true;
    }
    // 任务 brief（手机层承载；桌面 hideTask ⇒ 三处写点全空转）：G4 task 键 =
    // 台账标题（截断形）——先占位（收起行 + 全文同源），正文由历史回执回填
    // （fillStripTaskBody 单点；历史不可达时标题即诚实降级面）。
    // 回执竞态守卫：历史 brief 已到（briefSource=history）→ 台账标题不再回写
    // （正文唯一权威在历史——台账标题只是历史不可达时的降级占位）。
    const ledgerTask = detail && detail.task && typeof detail.task === 'object' ? detail.task : null;
    const ledgerTitle = String((ledgerTask && ledgerTask.title) || (record && record.title) || '');
    const cleanLedgerTitle = cleanHeading(ledgerTitle) || ledgerTitle;
    if (!hideTask && cleanLedgerTitle && strip.dataset.briefSource !== 'history') {
      briefLine.textContent = cleanLedgerTitle;
      briefLine.title = cleanLedgerTitle;
      taskText.textContent = ledgerTitle;
      taskText.title = ledgerTitle;
      taskText.hidden = false;
    }
    // 结果（九点⑦）：判词（词+reason）＋ 报告正文（record.reportDetail 全文）。
    const verdict = detail && detail.verdict && typeof detail.verdict === 'object' ? detail.verdict : null;
    const reportDetail = String((record && record.reportDetail) || '');
    if (verdict || reportDetail) {
      const st = verdict ? verdictToStatus(String(verdict.verdict || '')) : '';
      const wordKey = STRIP_VERDICT_KEY[st] || '';
      const word = wordKey ? t(wordKey) : String((verdict && verdict.verdict) || '');
      verdictWord.textContent = word;
      verdictReason.textContent = String((verdict && verdict.reason) || '');
      verdictReason.title = String((verdict && verdict.reason) || '');
      verdictRow.hidden = !verdict;
      reportText.textContent = reportDetail;
      reportText.hidden = !reportDetail;
      resultSec.hidden = !verdict && !reportDetail;
      if (word) {
        resultWord.textContent = word; // 收起态结果词
        resultWord.hidden = false;
      }
    }
    // 归档态回显随头部归档小图标一并退役（规格 §A 移除清单 4）——G6 单旗仍在
    // 引擎侧（自动归档写），弹窗零归档件。
    // 任务面去重批（作者令 2026-11-07）：桌面条现在只有「结果」一件事可承载 ⇒
    // 无判词无报告时整条缺席（在飞期 = 顶部落空，零空条纪律）；有结果才出。
    if (hideTask) {
      const hasResult = !resultSec.hidden;
      toggle.hidden = !hasResult;
      strip.hidden = !hasResult;
    } else {
      strip.hidden = false;
    }
  }).catch(() => { /* fail-soft：条缺席，弹窗主体不受影响 */ });
}

/**
 * 任务 brief 正文回填（九点⑦单点）：getHistoryPage 首刷回执里首条 delegate 注入行
 * = 派发 brief 全文（引擎侧唯一持久正文面）。弹窗已切走 → 静默弃；条缺席 → 弃。
 * 回填双写点 = 收起态一行摘要 + 展开态正文（同一文本，两层呈现）。
 * 任务面去重批（2026-11-07）：桌面条不建这两处 DOM（hideTask）⇒ 查询全落空、
 * 本函数在桌面是空转（数据集位 briefSource 照旧写，G4 侧竞态守卫口径不变）。
 * @param {string} nodeSessionId @param {Array<any>} messages */
function fillStripTaskBody(nodeSessionId, messages) {
  if (currentStepId !== nodeSessionId) return;
  const strip = popupOverlay && popupOverlay.querySelector(`[data-delegate-strip="${CSS.escape(nodeSessionId)}"]`);
  if (!strip) return;
  const brief = (Array.isArray(messages) ? messages : []).find((m) => m && m.type === 'user' &&
    m.injected === true && (m.source === 'delegate' || m.source === 'subtask'));
  const text = brief && typeof brief.text === 'string' ? brief.text.trim() : '';
  if (!text) return;
  // 历史正文 = 唯一权威（覆盖台账标题占位——首刷回执与 G4 单查并行，到序不定）。
  const el = strip.querySelector('.bgagent-strip-tasktext');
  if (el) {
    el.textContent = text;
    el.title = text;
    el.hidden = false;
  }
  // 收起态一行摘要同源更新（首刷回执前 = 台账标题占位，正文到位即换真值；
  // 仅清洗首行 markdown 符号，展开态正文保留原文）。
  const line = strip.querySelector('.bgagent-strip-briefline');
  if (line) {
    const firstLine = text.split('\n').map((s) => cleanHeading(s)).find(Boolean) || cleanHeading(text) || text;
    line.textContent = firstLine;
    line.title = firstLine;
  }
  strip.dataset.briefSource = 'history'; // G4 回执侧竞态守卫读位（台账标题让位）
}

// ── Per-sub-agent state ────────────────────────────────────
// nodeSessionId → { view: ChatView, container: div, meta: {}, historyLoaded: bool }
const stepViews = new Map();
let currentStepId = null;
let popupOverlay = null;
let popupResizeObs = null;
let prevActiveViewBeforePopup = null;
// 手机端简化批：手机层 chrome 的活跃 api（状态胶囊 refresh 直呼口；桌面恒 null）。
let bgMobileChromeApi = null;

// ── Bounded history paging ─────────────────────────────────────────────
// Opens with one tail page bounded by BG_PAGE_LIMIT / BG_MAX_PAGE_BYTES;
// older pages are fetched only on user action (scroll-to-top debounce gate
// or clicking "加载更早的消息"), with no automatic head-seek backfill.
const BG_PAGE_LIMIT = 30;
const BG_MAX_PAGE_BYTES = 80 * 1024;
const SCROLL_TOP_DEBOUNCE_MS = 180;
const INITIAL_TAIL_COUNT = 12;
const HEAD_CHUNK_SIZE = 4;

// ── CSS (shared with flowAgentPopup — same modal style) ───
// The CSS is injected by flowAgentPopup.js at module load time.
// Both modules are always loaded together since they're imported by other
// modules, so the shared class names are always available.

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

// ── Ensure a ChatView exists for a nodeSessionId ──────────

function ensureStepView(sessionId) {
  if (stepViews.has(sessionId)) return stepViews.get(sessionId);

  const container = document.createElement('div');
  container.className = 'flow-agent-chat';
  getHiddenRoot().appendChild(container);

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
  const view = new ChatView('bgagent-' + sessionId, fakeDom);
  view.mounted = true;
  view.sessionId = sessionId;
  renderProviderFailureStatus(view, state.freezeDigest, (id, title) => openStepPopup(id, '', title),
    (id) => isSessionFrozenExpired(state.sessionBgAgents, id));
  // （c）面（作者 2026-10-08 裁定 · 定向重开）：subagent 弹窗的**在飞过程行**走
  // 9.19 裸行形态——turn-line 剧场（workline 单行呈现 + 过程卡预 tucked，10-03
  // stream-ux）只属主窗。弹窗在飞 = thinking 气泡裸流（§③ 5 行窗上限照钉）+
  // 工具卡裸行可见（9.19 同形），弹窗内不建 turn-line；终态收拢（turn-header
  // + tuckRows）与主窗同一 9.19 统一面（883712c40），零变化。chat.js / main.js
  // 各在飞渲染点读此标志分流；主窗与 flow 弹窗不置位 ⇒ 呈现零触碰。
  (/** @type {{nfBareProcessRows?: boolean}} */ (view)).nfBareProcessRows = true;
  view.dom.chat.dataset.nfBareProcessRows = '1';
  view.dom.chat.dataset.nfBgFoldProcess = '1';
  // Hidden until the popup opens — ws.js gates DOM rendering while false.
  view.visible = false;
  // Register in the global view registry so findViewBySessionId() can route
  // live events here even while hidden (streamDispatchView then marks
  // dirtyWhileHidden → reopen forces a history refresh).
  chatViews[view.id] = view;

  const vlist = createVirtualList(container);
  const entry = {
    view, container, vlist, meta: { agentName: '', task: '', status: '' }, historyLoaded: false,
    scrollTopTimer: null,
  };
  stepViews.set(sessionId, entry);
  enforceStepViewCap();
  return entry;
}

function syncHistoryBar(entry) {
  if (!entry || !entry.vlist || !entry.view || !entry.view.pagination) return;
  const pag = entry.view.pagination;
  entry.vlist.setHistoryBarState({
    loading: !!pag.loading,
    hasMore: !!pag.hasMore && pag.offset > 0,
    hasItems: entry.historyLoaded && entry.vlist.items.length > 0,
    failed: !!entry.historyLoadFailed,
    onLoadMore: () => requestOlderPage(entry),
    onRetry: () => {
      if (!currentStepId || entry.view.sessionId !== currentStepId) return;
      pag.retryCount = 0;
      sendBgInitialHistory(entry, currentStepId, entry.vlist.items.length > 0);
    },
  });
}

function sendBgInitialHistory(entry, sessionId, isRefresh) {
  if (!entry?.view?.pagination || !sessionId) return;
  const pag = entry.view.pagination;
  entry.historyLoadFailed = false;
  pag.pendingInitialLoad = !isRefresh;
  pag.pendingRefresh = !!isRefresh;
  syncHistoryBar(entry);
  sendTrackedGetHistory(entry.view, sessionId, { limit: BG_PAGE_LIMIT, maxBytes: BG_MAX_PAGE_BYTES }, {
    onTimeout: (v) => {
      if ((v.pagination.retryCount || 0) >= MAX_AUTO_RETRIES) {
        v.pagination.pendingInitialLoad = false;
        v.pagination.pendingRefresh = false;
        entry.historyLoadFailed = true;
      }
      syncHistoryBar(entry);
    },
    onRetry: (v, targetSid) => {
      if (currentStepId !== targetSid || !popupOverlay || !v.visible) return;
      sendBgInitialHistory(entry, targetSid, isRefresh);
    },
  });
}

function resetCardWidths(container) {
  const wraps = container.querySelectorAll('.html-card-wrap');
  wraps.forEach(w => { w.style.width = ''; });
}

// ── Open popup ────────────────────────────────────────────

let durableHistoryTimer = null;
const dirtyDurableHistories = new Set();
function refreshDurablePopupHistory() {
  const entry = stepViews.get(currentStepId);
  if (!entry?.view.visible) return;
  if (entry.view.pagination.pendingInitialLoad || entry.view.pagination.pendingRefresh || entry.chunkingHead) {
    dirtyDurableHistories.add(currentStepId);
    return;
  }
  dirtyDurableHistories.delete(currentStepId);
  sendBgInitialHistory(entry, currentStepId, !!entry.historyLoaded);
}

function durableMetaSig(row) {
  if (!row) return '';
  return `${row.executionStatus || ''}|${row.status || ''}|${row.terminalReason || ''}|${row.incomplete === true ? 1 : 0}`;
}

function applyDurableTaskMeta(entry, row) {
  const execution = taskExecutionPresentation(row);
  if (!execution) return;
  entry.meta.executionStatus = row.executionStatus;
  entry.meta.terminalReason = row.terminalReason;
  entry.meta.incomplete = row.incomplete === true;
  entry.meta.status = execution.state === 'pending-recovery' ? 'stopped'
    : execution.state === 'error' ? 'failed'
      : execution.state === 'done' ? 'done' : 'running';
}

onDurableTasksChanged((rows) => {
  const row = rows.find(task => task.taskId === currentStepId);
  if (!row) return;
  const entry = stepViews.get(currentStepId);
  if (!entry || !entry.view.visible) return;
  const nextSig = durableMetaSig(row);
  const unchangedOnFreshOpen = entry.lastDurableSig === nextSig && entry.openedAt && (Date.now() - entry.openedAt) < 1200;
  entry.lastDurableSig = nextSig;
  if (entry && row.executionStatus) {
    applyDurableTaskMeta(entry, row);
    updateFooterStatus(entry);
  }
  if (unchangedOnFreshOpen) return;
  if (durableHistoryTimer) return;
  durableHistoryTimer = setTimeout(() => {
    durableHistoryTimer = null;
    refreshDurablePopupHistory();
  }, 150);
});
onReconnect(refreshDurablePopupHistory);

export function openStepPopup(nodeSessionId, agentName, taskDescription) {
  closeStepPopup();
  if (activeView && !String(activeView.id || '').startsWith('bgagent-')) {
    prevActiveViewBeforePopup = activeView;
  }
  currentStepId = nodeSessionId;
  sendWs({ type: 'getModelOptions', sessionId: currentStepId });

  const entry = ensureStepView(currentStepId);
  entry.openedAt = Date.now();
  entry.chunkingHead = false;
  entry.view.visible = true;
  // Permission matrix: bg popups are Delegate/SubTask/Ephemeral (operable);
  // snapshot kind from activeAgents refines when present (backend gap: kind
  // arrives via sessionBgAgents once main.js stores it).
  entry.meta.kind = entry.meta.kind || 'Delegate';
  const durable = listScopedTasks(state.activeSessionId).find(row => row.taskId === nodeSessionId);
  if (durable) {
    entry.lastDurableSig = durableMetaSig(durable);
    applyDurableTaskMeta(entry, durable);
    entry.meta.startedAt = durable.spawnedAt;
    entry.meta.kind = durable.source === 'external' ? 'External' : entry.meta.kind;
  } else {
    entry.lastDurableSig = '';
  }
  // 设备分级数据面门（应用级前端缓存与设备分级实施批 2026-12-05）：本弹窗是
  // 子代理任务行的**用户面**入口 ⇒ 轻档下这一下才首发（并解锁后续自动腿）。
  refreshScopedTasks(undefined, { userInitiated: true });
  for (const byRoot of Object.values(state.sessionBgAgents || {})) {
    const row = byRoot && byRoot[nodeSessionId];
    if (row) {
      if (row.kind) entry.meta.kind = row.kind;
      if (row.startedAt) entry.meta.startedAt = entry.meta.startedAt || row.startedAt;
      // Snapshot refresh fields (@179a009e): restore status/retries across a
      // page refresh. Live events win — only seed when meta has no live state.
      if (!entry.meta.status && row.status) {
        if (isFailedSnapshotStatus(row.status)) entry.meta.status = 'failed';
        else if (row.status === 'Processing') entry.meta.status = 'running';
        else if (row.status === 'Frozen') {
          entry.meta.status = 'frozen';
          // 冻结态误报批（2026-11-05）：呈现分类随快照恢复（缺字段 ⇒ freezeState.js
          // 按原因线值回落同一张表）。没有这三行，刷新后的冻结页脚只能从 reason 猜。
          entry.meta.freezeKind = row.frozenKind || '';
          entry.meta.needsHuman = row.needsHuman === true;
          entry.meta.freezeReasonWire = row.freezeReasonWire || '';
        }
        // held-receipt 投递可靠性批（2026-10-21 fix 4）：显式停靠态快照恢复——
        // 「等合并轮」的 delegate 行不再貌似 Idle。
        else if (row.status === 'Waiting') entry.meta.status = 'waiting';
      }
      if (row.retryCount > 0) entry.meta.retries = Math.max(entry.meta.retries || 0, row.retryCount);
      break;
    }
  }
  // （e2e 断点②修曾在此按行活态补武装 turnExpecting——实测 T6（bgagent-injected-
  // bubbles）红：重开路径的缓冲重播会把思考缓冲多渲染一行。撤——页面刷新后在飞
  // 会话的思考尾流仍不入弹窗（残留边界，随批报告申报）；活 turn 的武装在
  // interceptBgAgentStep 的 agentStart 分支单点。
  if (entry.meta.status === 'running' || entry.meta.status === 'thinking' ||
      entry.meta.status === 'responding' || entry.meta.status === 'tool') {
    state.turnExpecting[nodeSessionId] = true;
  }

  // A panel that was CLOSED has no stream anchor to continue into: nothing
  // renders into this container while the panel is away, so the bubble left
  // behind belongs to the previous display cycle. Continuing it as-is is not
  // merely stale — `aiText` keeps accumulating across the cycle, so the next
  // live delta would re-render the PREVIOUS cycle's text plus the new tail.
  //
  // Two things must hold at once, and they pull in opposite directions:
  //   · the accumulated text must start from a clean slate (no cross-cycle /
  //     cross-turn concatenation), which is what resetStream gives;
  //   · the visible row must NOT be duplicated — resetStream drops the anchor,
  //     and a re-seeded `aiText` with no anchor would make chat.js open a
  //     SECOND bubble holding the same text again.
  // So the anchor is captured before the reset and re-adopted when it is still
  // attached: the same row keeps streaming the restored tail. When it is gone
  // (a terminal/tool boundary finalized that turn while the panel was closed)
  // there is nothing to continue, and the restored tail correctly opens a new
  // row — the same shape the primary window's history restore produces.
  // The tail itself is never lost either way: state.js accumulates per-session
  // buffers for EVERY session, the channel the primary window re-seeds from.
  if (entry.view.dirtyWhileHidden) {
    entry.view.dirtyWhileHidden = false;
    const anchor = entry.view.stream.currentAiBubble;
    const adopt = !!(anchor && anchor.isConnected);
    entry.view.resetStream();
    const sid = entry.view.sessionId;
    const buf = state.sessionTexts[sid];
    if (adopt) {
      // The buffer is the fuller of the two (it kept accumulating while the
      // panel was closed), so it wins; the anchor's own text is the fallback
      // when that buffer was already drained by a terminal.
      entry.view.stream.currentAiBubble = anchor;
      entry.view.stream.aiText = buf || anchor._nfText || anchor.textContent || '';
      if (state.sessionThinkingBuffers[sid]) entry.view.stream.thinkingText = state.sessionThinkingBuffers[sid];
    } else {
      if (buf) entry.view.stream.aiText = buf;
      if (state.sessionThinkingBuffers[sid]) entry.view.stream.thinkingText = state.sessionThinkingBuffers[sid];
    }
  }

  popupOverlay = document.createElement('div');
  // `bgagent-overlay` = 手机端简化批的作用域钩（mobileLayer.css 的手机 chrome 档
  // 全挂 body.mobile-layer .bgagent-overlay —— 姊妹弹窗 flowAgentPopup 零波及）。
  popupOverlay.className = 'flow-agent-overlay fullscreen bgagent-overlay';
  lastModelBadgeHtml = null; // fresh badge element — force first render on open
  // 下拉收编批（2026-11-07 作者报障「选择模式的下拉有bug」= 关一次再开下拉全空）：
  // 根因 = 本守卫是**模块级**的，open 时不复位 ⇒ 第二个弹窗拿到新 <select>（零选项）
  // 却因 sig 与上个弹窗相同而整段跳过填充，下拉表 empty。开窗即复位（与上行
  // lastModelBadgeHtml 同一纪律：新 DOM 必须重绘一次）。
  lastModelSwitchSig = null;
  popupModelCfg = null; // 配置属于本次会话，不能沿用上一个窗口的异步结果

  // Mount on document.body for bg-agent popups (not inside a flow card)
  // panel-ia 批（2026-11-03 · 作者报障「信息太多、太杂」+ 竖排字实拍）：弹窗头收敛为
  // 单一身份行（名字 + 模型徽标 + 关闭）——原第二行 .flow-agent-subtitle 承载的任务
  // 全文与页脚 .fa-task / delegate 摘要条 briefline 三处重复，属同一信息的二次上屏；
  // 退役头部副本后（任务全文单源 = 页脚），头部在窄屏不再把名字挤成逐字竖排
  // （.flow-agent-name 抗压缩契约见 POPUP_CSS 同批注释）。功能零删：页脚与摘要条
  // 两承载面原样保留。
  // 3(d) 按钮去重（panel-language 批 2026-11-06）：手机层返回键在（下方
  // mobileSheetBack 注入 .mfs-back）⇒ 头部 ✕ 不建（作者令「已经有返回键了，就不要
  // 再放叉号键（X）」）；桌面层无返回键 ⇒ ✕ 保留（点外关闭路径不变）。模板每次
  // open 重建 ⇒ 守卫逐次评估。🔴 守卫与 ✕ 同行相邻（机检 P2 = scripts/
  // check-panel-unify.mjs；判定单源 = popSheet.isMobileLayer，禁自写）。
  // 手机端 chrome 化批同期口径（3(d) 按钮去重）不变；下拉收编批（作者令
  // 2026-11-07）另补两条：① ✕ 由 `<div>` 改 `<button>`（键盘可达 = Tab 到 +
  // Enter/Space 触发，焦点环取 --ds-focus-ring 单源；此前是纯点击件，键盘用户
  // 关不掉窗口）；② 靠右改由 `.flow-agent-name { margin-right: auto }` 实现
  // （见上方注入样式块），关闭键因此贴行尾右缘。`id` 不变 ⇒ 既有点击腿、
  // 探针与规格（bg-merged-panel / subagent-panel-open-geometry）零改动。
  const shortTitle = agentName || taskDescription || entry.meta.agentName || 'Sub-agent';
  popupOverlay.innerHTML = `
    <div class="flow-agent-modal">
      <div class="bgagent-floating-header"></div>
      <div class="bgagent-detail-popover" id="bgagent-detail-popover" hidden></div>
      <div class="bgagent-bottom-bar" id="bgagent-bottom-bar">
        <div class="bgagent-bottom-pill nf-glass">
          <div class="mchain-chip composer-status s-idle bgagent-status-chip" id="bgagent-status-chip" role="status">
            <span class="composer-status-dot" aria-hidden="true"></span>
            <span class="composer-status-text" id="bgagent-status-text"></span>
          </div>
          <button type="button" class="mchain-chip composer-model composer-think bgagent-think-chip" id="bgagent-think-chip" aria-haspopup="listbox" aria-expanded="false"></button>
          <button type="button" class="mchain-chip composer-model bgagent-model-chip" id="bgagent-model-chip" aria-haspopup="listbox" aria-expanded="false"></button>
        </div>
        <div class="bgagent-turn-actions" id="bgagent-turn-actions"></div>
      </div>
      <div class="flow-agent-footer" id="bgagent-footer" style="display:none">
        <span class="fa-status-dot"></span>
        <span class="fa-task">${esc(entry.meta.task || 'Session')}</span>
        <span class="fa-phase" style="display:none"></span>
        <span class="fa-manage-slot"></span>
      </div>
    </div>
  `;

  // Async-fetch agent model info for header badge
  if (agentName) {
    fetchAgentModelBadge(agentName);
  }

  document.body.appendChild(popupOverlay);
  const modal = /** @type {HTMLElement} */ (popupOverlay.querySelector('.flow-agent-modal'));
  const detailPopover = /** @type {HTMLElement} */ (popupOverlay.querySelector('#bgagent-detail-popover'));
  const bottomBar = /** @type {HTMLElement} */ (popupOverlay.querySelector('#bgagent-bottom-bar'));
  const footer = popupOverlay.querySelector('#bgagent-footer');
  modal.insertBefore(entry.container, bottomBar);
  entry.footerEl = footer;

  // 统一悬浮透明顶带（桌面端：左上 40×40 × + 居中毛玻璃标题胶囊 + 右上 40×40 info 详情钮）
  const floatingHeader = popupOverlay.querySelector('.bgagent-floating-header');
  if (floatingHeader && !isMobileLayer()) {
    const closeBtn = createUiCloseButton({
      id: 'bgagent-close',
      ariaLabel: t('modal.close'),
      title: t('modal.close'),
      onClick: () => closeStepPopup(),
    });
    const titleCapsule = buildPanelTitleCapsule(shortTitle);
    titleCapsule.classList.add('bgagent-title-capsule');
    const infoBtn = createUiButton({
      variant: 'pill',
      icon: 'info',
      iconOnly: true,
      ariaLabel: t('bgagent.more'),
      title: t('bgagent.more'),
      className: 'bgagent-info-fab',
      onClick: (e) => {
        e.stopPropagation();
        if (!detailPopover) return;
        const nextOpen = detailPopover.hidden;
        detailPopover.hidden = !nextOpen;
        infoBtn.setAttribute('aria-expanded', nextOpen ? 'true' : 'false');
      },
    });
    infoBtn.id = 'bgagent-info-fab';
    infoBtn.setAttribute('aria-expanded', 'false');

    const renderExpandSvg = (expanded) => {
      const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
      svg.setAttribute('viewBox', '0 0 24 24');
      svg.setAttribute('width', '18');
      svg.setAttribute('height', '18');
      svg.setAttribute('fill', 'none');
      svg.setAttribute('stroke', 'currentColor');
      svg.setAttribute('stroke-width', '2');
      svg.setAttribute('stroke-linecap', 'round');
      svg.setAttribute('stroke-linejoin', 'round');
      svg.setAttribute('aria-hidden', 'true');
      svg.innerHTML = expanded
        ? '<polyline points="4 14 10 14 10 20"/><polyline points="20 10 14 10 14 4"/><line x1="14" y1="10" x2="21" y2="3"/><line x1="3" y1="21" x2="10" y2="14"/>'
        : '<polyline points="15 3 21 3 21 9"/><polyline points="9 21 3 21 3 15"/><line x1="21" y1="3" x2="14" y2="10"/><line x1="3" y1="21" x2="10" y2="14"/>';
      return svg;
    };

    const expandBtn = createUiButton({
      variant: 'pill',
      icon: 'maximize-2',
      iconOnly: true,
      ariaLabel: t('bgagent.expand'),
      title: t('bgagent.expand'),
      className: 'bgagent-expand-fab',
      onClick: (e) => {
        e.stopPropagation();
        const expanded = modal.classList.toggle('is-expanded');
        const label = expanded ? t('bgagent.restore') : t('bgagent.expand');
        expandBtn.setAttribute('aria-pressed', expanded ? 'true' : 'false');
        expandBtn.setAttribute('aria-label', label);
        expandBtn.title = label;
        expandBtn.replaceChildren(renderExpandSvg(expanded));
        requestAnimationFrame(() => {
          resetCardWidths(entry.container);
          if (entry.view.stream.scrollSnapped && entry.container.isConnected) {
            entry.container.scrollTop = entry.container.scrollHeight;
          }
        });
      },
    });
    expandBtn.id = 'bgagent-expand-fab';
    expandBtn.setAttribute('aria-pressed', 'false');
    expandBtn.replaceChildren(renderExpandSvg(false));

    modal.addEventListener('transitionend', (e) => {
      if (e.target !== modal || (e.propertyName !== 'width' && e.propertyName !== 'height')) return;
      resetCardWidths(entry.container);
      if (entry.view.stream.scrollSnapped && entry.container.isConnected) {
        entry.container.scrollTop = entry.container.scrollHeight;
      }
    });

    const headerActions = h('div', { className: 'bgagent-header-actions ui-pill-group nf-glass action-pill-group', role: 'group', 'aria-label': t('bgagent.more') }, [infoBtn, expandBtn]);
    floatingHeader.append(closeBtn, titleCapsule, headerActions);
  }

  setTimeout(() => {
    if (currentStepId !== nodeSessionId || !popupOverlay || !entry.view.visible) return;
    mountBottomCapsules(popupOverlay, nodeSessionId);
    renderModelBadge();
    if (nodeSessionId.startsWith('external-')) mountExternalModelControl(popupOverlay, nodeSessionId);
    mobileSheetBack(popupOverlay, closeStepPopup);

    const bar = buildManageBar();
    // 终止/重试按钮对齐主会话 .ds-turn-btn--stop / --retry 设计
    if (bar.stopBtn) {
      bar.stopBtn.className = 'ds-turn-btn ds-turn-btn--stop';
      bar.stopBtn.innerHTML = '';
      bar.stopBtn.appendChild(h('i', { 'data-lucide': 'square' }));
    }
    if (bar.retryBtn) {
      bar.retryBtn.className = 'ds-turn-btn ds-turn-btn--retry';
      bar.retryBtn.innerHTML = '';
      bar.retryBtn.appendChild(h('i', { 'data-lucide': 'rotate-ccw' }));
    }
    const turnActions = popupOverlay.querySelector('#bgagent-turn-actions');
    if (turnActions) {
      if (bar.retryBtn) turnActions.appendChild(bar.retryBtn);
      if (bar.stopBtn) turnActions.appendChild(bar.stopBtn);
    }
    entry.manageBar = bar;
    bindManageActions(bar, () => currentStepId, () => ({
      name: agentName || taskDescription || entry.meta.agentName || entry.meta.task || '',
      status: entry.meta.status || '',
    }));
    import('./utils.js').then(({ createIconsIn }) => {
      if (turnActions && turnActions.isConnected) createIconsIn(turnActions);
      if (floatingHeader && floatingHeader.isConnected) createIconsIn(floatingHeader);
    });
    updateFooterStatus(entry);
    if (entry.stopTailReserve) entry.stopTailReserve();
    entry.stopTailReserve = watchBottomReserve(
      entry.container,
      BGAGENT_BOTTOM_CHROME,
      popupOverlay,
      '--bgagent-chat-reserve',
      () => {
        if (entry.view.stream.scrollSnapped) {
          requestAnimationFrame(() => {
            if (entry.view.stream.scrollSnapped && entry.container.isConnected) {
              entry.container.scrollTop = entry.container.scrollHeight;
            }
          });
        }
      },
    );

    setTimeout(() => {
      if (currentStepId !== nodeSessionId || !popupOverlay || !entry.view.visible) return;
      bgMobileChromeApi = mountBgAgentMobileChrome({
        overlay: popupOverlay, modal, bar, nodeSessionId, agentName, taskDescription,
      });
      if (bgMobileChromeApi) {
        updateFooterStatus(entry);
      }
      setTimeout(() => {
        if (currentStepId !== nodeSessionId || !popupOverlay || !entry.view.visible) return;
        const stripHost = bgMobileChromeApi ? bgMobileChromeApi.sheetBody : detailPopover;
        const stripAnchor = bgMobileChromeApi ? bgMobileChromeApi.sheetAnchor : null;
        if (stripHost instanceof HTMLElement) {
          mountAgentInfoHeader(nodeSessionId, stripHost, stripAnchor, { compact: !!bgMobileChromeApi });
          mountDelegateStrip(nodeSessionId, stripHost, stripAnchor, { hideTask: !bgMobileChromeApi });
          if (entry.lastRawMsgs) fillStripTaskBody(nodeSessionId, entry.lastRawMsgs);
          if (bgMobileChromeApi) bgMobileChromeApi.autoExpandStrip(bgMobileChromeApi.sheetBody, nodeSessionId);
          mountSessionWorkStrip(nodeSessionId, stripHost, stripAnchor);
        }
      }, 24);
    }, 16);
  }, 0);

  popupOverlay.addEventListener('click', (e) => {
    const target = e.target;
    if (detailPopover && !detailPopover.hidden && target instanceof Element && !detailPopover.contains(target) && !target.closest('#bgagent-info-fab')) {
      detailPopover.hidden = true;
      popupOverlay.querySelector('#bgagent-info-fab')?.setAttribute('aria-expanded', 'false');
    }
    if (target === popupOverlay || (target instanceof Element && target.closest('#bgagent-close'))) closeStepPopup();
  });

  // Scroll-to-top gate → the older page, same gate the primary window uses
  // (main.js scroll listener: scrollTop < 100 && hasMore && !loading &&
  // offset > 0). Shares the automatic head-seek's page/row budget, so a
  // partial scroll cannot push the panel past the caps either.
  // B4 (2026-10-04): the listener is installed by initScrollFollow below (the
  // single scroll-machinery installer, so the follow decision and the ↓ N pill
  // share ONE geometry probe per event). This is the pagination half it calls.
  const onScrollGate = () => {
    if (entry.vlist) entry.vlist.onScroll();
    if (Date.now() < (entry.suppressScrollGateUntil || 0)) return;
    if (entry.container.scrollTop < 100 && entry.historyLoaded && !entry.view.pagination.loading && entry.view.pagination.hasMore) {
      if (entry.scrollTopTimer) clearTimeout(entry.scrollTopTimer);
      entry.scrollTopTimer = setTimeout(() => {
        entry.scrollTopTimer = null;
        if (Date.now() < (entry.suppressScrollGateUntil || 0)) return;
        if (entry.view.visible && entry.container.scrollTop < 100) {
          requestOlderPage(entry);
        }
      }, SCROLL_TOP_DEBOUNCE_MS);
    }
  };

  // Per-view scroll-follow machinery: row counting + "↓ N new messages" pill
  // (+ the scroll listener; the pagination gate above rides along with it).
  initScrollFollow(entry.view, { onScroll: onScrollGate });

  requestAnimationFrame(() => {
    entry.container.scrollTop = entry.container.scrollHeight;
  });
  entry.view.stream.scrollSnapped = true;

  popupResizeObs = new ResizeObserver(() => {
    resetCardWidths(entry.container);
  });
  popupResizeObs.observe(modal);

  // Load session history from backend. UNCONDITIONAL re-pull on open — the same
  // shape the sister popup has always used (flowAgentPopup.js: "always re-pull on
  // open"). Both channels must be merged on every open because they carry
  // DIFFERENT content for this session family: the injected rows (task dispatch /
  // mail / node notifications) exist ONLY in the persisted history, while the
  // dispatcher/node sessions' assistant text and tool rows are streamed live and
  // never reach .ui.json at all.
  //
  // The removed conjunction `entry.container.children.length === 0` was the
  // defect: ws.js renders bg-agent live frames into the HIDDEN container even
  // while the popup is closed (the "Gating EXEMPT" branch), so any single live
  // row made the container non-empty and the history leg was then skipped
  // forever — the panel showed exactly the live rows and not one injected
  // bubble. `historyLoaded` stays assigned (it still records "a load cycle has
  // been started" for callers/readers of the entry), it just no longer gates.
  if (nodeSessionId) {
    entry.historyLoaded = true;
    entry.renderedHistory = null;
    setActiveView(entry.view);
    entry.view.pagination.retryCount = 0;
    sendBgInitialHistory(entry, nodeSessionId, false);
  }
}

export function closeStepPopup() {
  if (!popupOverlay) return;
  unmountBottomCapsules();
  closeBgAgentMobileChrome(); // 手机端简化批：chrome 账本（胶囊节拍）随弹窗关闭停（幂等）
  bgMobileChromeApi = null;
  unmountSessionWorkStrip(); // #752「会话在做什么」条随弹窗关闭停拍、摘除（幂等）
  unmountAgentInfoHeader(); // 会话信息头随弹窗关闭摘除（幂等；无定时器，零残影）
  if (durableHistoryTimer) {
    clearTimeout(durableHistoryTimer);
    durableHistoryTimer = null;
  }
  if (currentStepId) {
    dirtyDurableHistories.delete(currentStepId);
    const entry = stepViews.get(currentStepId);
    if (entry) {
      entry.renderGen = (entry.renderGen || 0) + 1;
      entry.chunkingHead = false;
      if (entry.view?.pagination) {
        if (entry.view.pagination.requestTimer) { clearTimeout(entry.view.pagination.requestTimer); entry.view.pagination.requestTimer = null; }
        if (entry.view.pagination.retryTimer) { clearTimeout(entry.view.pagination.retryTimer); entry.view.pagination.retryTimer = null; }
        entry.view.pagination.activeRequestId = null;
        entry.view.pagination.loading = false;
        entry.view.pagination.pendingInitialLoad = false;
        entry.view.pagination.pendingRefresh = false;
      }
      if (entry.scrollTopTimer) { clearTimeout(entry.scrollTopTimer); entry.scrollTopTimer = null; }
      if (entry.stopTailReserve) { entry.stopTailReserve(); entry.stopTailReserve = null; }
      entry.view.visible = false; // hidden — ws.js gates DOM rendering again
      if (activeView === entry.view) {
        const fallback = (prevActiveViewBeforePopup && prevActiveViewBeforePopup.dom) ? prevActiveViewBeforePopup : chatViews.primary;
        if (fallback) setActiveView(fallback);
      }
      // Mark the view dirty on EVERY close, so the next open runs the existing
      // refresh branch above (resetStream + clear the stale container +
      // re-seed the in-flight live tail). Without this the container keeps its
      // old DOM and the view keeps its old stream state across a close/reopen
      // cycle — state that cannot heal on its own (stream text would keep
      // concatenating across turns, and rows rendered from the previous cycle
      // would survive into the next one).
      //
      // Note this is the *same* flag ws.js sets for skipped-while-hidden events;
      // for bg-agent sessions that branch is gating-EXEMPT (ws.js "Gating
      // EXEMPT"), so nothing else ever set it here — which is exactly why the
      // reopen case was broken.
      entry.view.dirtyWhileHidden = true;
      if (entry.vlist) entry.vlist.collapseForHidden();
      getHiddenRoot().appendChild(entry.container);
      entry.footerEl = null;
      if (entry.meta.status === 'done') cleanupBgAgentView(currentStepId);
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

export function removeStepView(sessionId) {
  const entry = stepViews.get(sessionId);
  if (entry) {
    if (entry.scrollTopTimer) { clearTimeout(entry.scrollTopTimer); entry.scrollTopTimer = null; }
    if (entry.stopTailReserve) { entry.stopTailReserve(); entry.stopTailReserve = null; }
    delete chatViews[entry.view.id];
    // Release card iframe observers/browsing contexts BEFORE the container
    // detaches (D1, mem-diag 20260907 — same contract as P0-1 chat paths).
    cleanupCardIframes(entry.container);
    if (entry.vlist) {
      for (const it of entry.vlist.items) cleanupCardIframes(it.el);
      entry.vlist.destroy();
    }
    entry.container.remove();
    stepViews.delete(sessionId);
  }
}

/** Simple LRU — evict oldest views (Map insertion order) beyond the cap.
 *  Never evicts the currently open view. */
const STEP_VIEW_LRU_CAP = 20;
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

// ── Model badge (context usage ring retired 2026-10-23) ──────────────────

// Update the popup model badge when model info arrives for any session.
// (弹窗头部用量环已随 2026-10-23 上下文用量显示退役批删除 ——
// 防复活钉：tests/remove-context-usage.spec.mjs。)
onMessage('usageUpdate', () => { if (popupOverlay) renderModelBadge(); });
onMessage('done', () => { if (popupOverlay) renderModelBadge(); });
// main.js 保存 modelOptions；等同一帧的所有监听器执行后再读取，避免打开时选项迟到而不刷新。
onMessage('modelOptions', () => { queueMicrotask(() => { if (popupOverlay) renderModelBadge(); }); });
onMessage('sessionModelSet', (msg) => {
  if (popupOverlay && msg.sessionId === currentStepId) queueMicrotask(() => renderModelBadge());
});

// ── WS event interception ────────────────────────────────

export function interceptBgAgentStep(msg) {
  // "delegate-"/"subtask-" prefix is backend protocol (DelegateTool/SubTaskTool session naming).
  if (!msg.nodeSessionId || !isBgAgentId(msg.nodeSessionId)) return false;
  const entry = ensureStepView(msg.nodeSessionId);

  if (msg.type === 'agentStart') {
    entry.meta.agentName = msg.name || '';
    entry.meta.task = msg.taskDescription || '';
    entry.meta.status = 'running';
    entry.meta.startedAt = entry.meta.startedAt || Date.now(); // uptime anchor
    entry.meta.stuck = null;
    // e2e 断点②修（2026-10-07）：thinkingDelta 渲染门的武装位。门（main.js
    // onMessage('thinkingDelta')）要求 turnExpecting[sid] ∨ 已有思考/AI 气泡，
    // 否则丢弃 delta——本意防 done 后迟到的杂音思考泡，但 delegate 会话永远
    // 不经真人派发点（turnExpecting 只在 input.js 四个发送点置位）⇒ 弹窗里
    // delegate 的思考流整段被丢（作者 23:05 实测：delegate 纯 thinking 4m21s，
    // 弹窗体只剩注入气泡）。agentStart = 引擎侧「该会话一 turn 开始」的事实，
    // 与真人派发同语义 ⇒ 在此武装同一门位；agentDone 的既有清理路径
    // （main.js done/error 分支按 sessionId delete turnExpecting）照常拆闸，
    // 防杂音的原意不破。
    state.turnExpecting[msg.nodeSessionId] = true;
  } else if (msg.type === 'agentDone' || msg.type === 'agentEnd') {
    entry.meta.status = 'done';
    entry.meta.stuck = null;
  } else if (msg.type === 'agentFrozen') {
    entry.meta.status = 'frozen';
    entry.meta.frozenResumeAt = msg.resumeAt || null;
    entry.meta.freezeReason = msg.reason; // UI-7: error-family → amber tile
    // 冻结态误报批（2026-11-05）：呈现分类随帧到（后端 FreezeDisplay 判定）。
    entry.meta.freezeKind = msg.freezeKind || '';
    entry.meta.needsHuman = msg.needsHuman === true;
    entry.meta.freezeReasonWire = msg.reason || '';
    entry.meta.escalation = msg.escalation ? msg.escalation.level : null;
  } else if (msg.type === 'agentResumed') {
    entry.meta.status = 'running';
    entry.meta.frozenResumeAt = null;
    entry.meta.freezeReason = null;
    entry.meta.freezeKind = '';
    entry.meta.needsHuman = false;
    entry.meta.freezeReasonWire = '';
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
    // User pressed stop — the turn ended by intent, not failure. The agent
    // goes idle; retry is offered (restart makes sense for a stopped task).
    entry.meta.status = 'stopped';
    entry.meta.stuck = null;
  }

  setActiveView(entry.view);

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

setBgAgentStepInterceptor(interceptBgAgentStep);

// ── historyPage handler ───────────────────────────────────

/** One bounded step of the back-fill walk — shared by the automatic head-seek
 *  (first load) and the user's scroll-to-top. `beforeIndex` = the index of the
 *  oldest row we already hold, so the backend answers with the ≤limit rows
 *  before it (SessionStore.getHistoryPage), exactly like the primary window.
 *  Returns false when no frame was sent: nothing older exists, a request is
 *  already in flight, or a page/row ceiling has been reached. */
function createHistoryStage(entry) {
  const stage = document.createElement('div');
  stage.className = 'flow-agent-chat';
  if (entry?.container?.dataset?.nfBareProcessRows) stage.dataset.nfBareProcessRows = entry.container.dataset.nfBareProcessRows;
  if (entry?.container?.dataset?.nfBgFoldProcess) stage.dataset.nfBgFoldProcess = entry.container.dataset.nfBgFoldProcess;
  return stage;
}

function requestOlderPage(entry) {
  const pag = entry.view.pagination;
  if (!pag || pag.loading || !pag.hasMore || !(pag.offset > 0)) return false;
  if (entry.scrollTopTimer) {
    clearTimeout(entry.scrollTopTimer);
    entry.scrollTopTimer = null;
  }
  entry.suppressScrollGateUntil = Date.now() + 400;
  pag.loading = true;
  syncHistoryBar(entry);
  const prevActive = activeView;
  setActiveView(entry.view);
  sendTrackedGetHistory(entry.view, entry.view.sessionId, {
    limit: BG_PAGE_LIMIT,
    beforeIndex: pag.offset,
    maxBytes: BG_MAX_PAGE_BYTES,
  }, {
    onTimeout: () => syncHistoryBar(entry),
  });
  if (prevActive && prevActive !== entry.view) setActiveView(prevActive);
  return true;
}

/** Does a historyPage payload carry rows that `restoreFromBackendHistory`
 *  renders in their own right (i.e. not the injected-bubble channel)?
 *  Those are exactly the ui.json row kinds that another writer — the WS
 *  recording layer wired to the engine's own wsSendFn — persists for the
 *  session families whose engines are bound to a per-session send, so a panel
 *  may safely rebuild its container from the frame.
 *  When NO such row is present the panel must NOT treat the frame as the whole
 *  timeline: for the dispatcher/node family the assistant text and tool rows
 *  never reach .ui.json at all and this container is their only copy.
 *  Read-only and conservative — an unknown/future row kind simply falls into
 *  "not reproducible", which keeps the container rather than dropping it. */
function historyCarriesRenderedRows(messages) {
  if (!Array.isArray(messages)) return false;
  return messages.some((m) => m && (m.type === 'ai' || m.type === 'tool' || m.type === 'agent'));
}

function msgSig(m) {
  if (!m || typeof m !== 'object') return '';
  return JSON.stringify([
    m.type || '', m.id || '', m.timestamp || '', m.injected ? 1 : 0, m.source || '',
    m.text || '', m.thinking || '', m.label || '', m.summary || '', m.status || '', m.toolCallId || '',
  ]);
}

function renderSliceToStage(entry, view, sliceMsgs, sliceOpts) {
  const { preparedMsgs, truncatedMap } = prepareMessagesForPopup(sliceMsgs);
  const prevActive = activeView;
  setActiveView(view);
  const origChat = view.dom.chat;
  const stage = createHistoryStage(entry);
  view.dom.chat = stage;
  restoreFromBackendHistory(preparedMsgs, sliceOpts);
  view.dom.chat = origChat;
  if (prevActive !== view) setActiveView(prevActive);
  attachMarkdownExpandButtons(stage, sliceMsgs, truncatedMap);
  return Array.from(stage.children);
}

function renderMessagesTracked(entry, view, msgsSlice, sliceOpts) {
  const allEls = [];
  const counts = [];
  for (let i = 0; i < msgsSlice.length; i++) {
    const els = renderSliceToStage(
      entry,
      view,
      [msgsSlice[i]],
      i === msgsSlice.length - 1 ? sliceOpts : { scrollToBottom: false },
    );
    counts.push(els.length);
    for (const el of els) allEls.push(el);
  }
  return { allEls, counts };
}

export function handleBgAgentHistoryError(msg) {
  const entry = stepViews.get(msg?.sessionId);
  if (!entry) return false;
  const view = entry.view;
  if (!matchHistoryResponse(view, msg)) return true;
  const wasInitial = !!(view.pagination.pendingInitialLoad || view.pagination.pendingRefresh);
  view.pagination.loading = false;
  view.pagination.pendingInitialLoad = false;
  view.pagination.pendingRefresh = false;
  if (wasInitial && entry.vlist.items.length === 0) entry.historyLoadFailed = true;
  syncHistoryBar(entry);
  return true;
}

export function handleBgAgentHistory(msg) {
  const entry = stepViews.get(msg.sessionId);
  if (!entry) return false;

  const view = entry.view;
  if (!matchHistoryResponse(view, msg)) return true;
  view.pagination.loading = false;
  entry.historyLoadFailed = false;
  entry.suppressScrollGateUntil = Date.now() + 800;

  const isInitialLoad = view.pagination.pendingInitialLoad;
  const isRefresh = !isInitialLoad && view.pagination.pendingRefresh;
  if (isInitialLoad || isRefresh) {
    view.pagination.pendingInitialLoad = false;
    view.pagination.pendingRefresh = false;
    if (!view.visible || currentStepId !== msg.sessionId) {
      syncHistoryBar(entry);
      return true;
    }
    entry.historyLoaded = true;
    entry.renderGen = (entry.renderGen || 0) + 1;
    const renderGen = entry.renderGen;
    entry.chunkingHead = false;
    if (dirtyDurableHistories.has(msg.sessionId)) {
      dirtyDurableHistories.delete(msg.sessionId);
      setTimeout(refreshDurablePopupHistory, 0);
    }

    const followBottom = isInitialLoad ? true : shouldFollowBottom(view, entry.container);
    const rawMsgs = Array.isArray(msg.messages) ? msg.messages : [];
    const preserveLive = !historyCarriesRenderedRows(rawMsgs);

    if (preserveLive) {
      if (isRefresh && entry.renderedHistory && entry.renderedHistory.preserveLive) {
        const prevSigs = entry.renderedHistory.sigs || [];
        const newSigs = rawMsgs.map(msgSig);
        let commonLen = 0;
        while (commonLen < prevSigs.length && commonLen < newSigs.length && prevSigs[commonLen] === newSigs[commonLen]) {
          commonLen++;
        }
        view.pagination.offset = msg.offset;
        view.pagination.total = msg.total;
        view.pagination.hasMore = msg.hasMore;
        entry.lastRawMsgs = rawMsgs;
        if (commonLen === prevSigs.length && rawMsgs.length === commonLen) {
          syncHistoryBar(entry);
          return true;
        }
        if (commonLen === prevSigs.length && rawMsgs.length > commonLen) {
          const addedEls = renderSliceToStage(entry, view, rawMsgs.slice(commonLen), { scrollToBottom: false });
          entry.vlist.appendRows(addedEls, { followBottom });
          entry.renderedHistory = { preserveLive: true, offset: msg.offset, sigs: newSigs, msgRowCounts: [] };
          fillStripTaskBody(msg.sessionId, rawMsgs);
          syncHistoryBar(entry);
          return true;
        }
      }
      const keptLive = [];
      const seenLive = new Set();
      const liveCandidates = entry.vlist.items.length
        ? entry.vlist.items.map((it) => it.el)
        : Array.from(entry.container.children);
      for (const child of liveCandidates) {
        if (!child || seenLive.has(child)) continue;
        if (child === entry.vlist.historyBar || child.classList?.contains('bgagent-vspacer-top') || child.classList?.contains('bgagent-vspacer-bottom')) continue;
        if (child.querySelector && child.querySelector('.bubble.injected')) continue;
        seenLive.add(child);
        keptLive.push(child);
      }
      view.pagination.offset = msg.offset;
      view.pagination.total = msg.total;
      view.pagination.hasMore = msg.hasMore;

      const busyTail = ['running', 'thinking', 'tool', 'frozen', 'stuck'].includes(entry.meta.status);
      const stageEls = renderSliceToStage(entry, view, rawMsgs, { busyTail, scrollToBottom: false });
      entry.lastRawMsgs = rawMsgs;
      entry.renderedHistory = { preserveLive: true, offset: msg.offset, sigs: rawMsgs.map(msgSig), msgRowCounts: [] };
      fillStripTaskBody(msg.sessionId, rawMsgs);

      entry.vlist.setInitialRows(stageEls.concat(keptLive));
      syncHistoryBar(entry);

      if (followBottom) {
        requestAnimationFrame(() => {
          if (entry.vlist) entry.vlist.pinToEnd();
          else entry.container.scrollTop = entry.container.scrollHeight;
        });
      }
      return true;
    }

    const busyTail = ['running', 'thinking', 'tool', 'frozen', 'stuck'].includes(entry.meta.status);
    const newSigs = rawMsgs.map(msgSig);
    const prev = entry.renderedHistory;

    // 增量更新路径：复用已有 DOM 节点，绝不重建未变化的消息，绝不丢展开态，绝不拉回底部
    if (isRefresh && prev && !prev.preserveLive && prev.offset === msg.offset) {
      let commonLen = 0;
      while (commonLen < prev.sigs.length && commonLen < newSigs.length && prev.sigs[commonLen] === newSigs[commonLen]) {
        commonLen++;
      }
      view.pagination.offset = msg.offset;
      view.pagination.total = msg.total;
      view.pagination.hasMore = msg.hasMore;
      entry.lastRawMsgs = rawMsgs;

      if (commonLen === prev.sigs.length && rawMsgs.length === commonLen) {
        syncHistoryBar(entry);
        return true;
      }

      // 计算前 commonLen 条消息对应的历史 DOM 行数（其后的实时尾行与变化尾行由 replaceTailFrom 替换）
      const prevHistStart = entry.vlist.items.findIndex((it) => it.el?.dataset?.nfVirtualHistory === '1');
      const histBase = prevHistStart >= 0 ? prevHistStart : 0;
      let keepHistRows = 0;
      for (let i = 0; i < commonLen && i < prev.msgRowCounts.length; i++) {
        keepHistRows += prev.msgRowCounts[i];
      }
      const keepTotal = histBase + keepHistRows;
      const tailSlice = rawMsgs.slice(commonLen);
      const { allEls: tailEls, counts: tailCounts } = renderMessagesTracked(
        entry,
        view,
        tailSlice,
        { busyTail, scrollToBottom: false },
      );
      const nextCounts = prev.msgRowCounts.slice(0, commonLen).concat(tailCounts);
      const hasTrailingLive = keepTotal < entry.vlist.items.length;

      if (!hasTrailingLive && commonLen === prev.sigs.length) {
        entry.vlist.appendRows(tailEls, { followBottom });
      } else {
        entry.vlist.replaceTailFrom(keepTotal, tailEls, { followBottom });
      }
      entry.renderedHistory = { preserveLive: false, offset: msg.offset, sigs: newSigs, msgRowCounts: nextCounts };
      fillStripTaskBody(msg.sessionId, rawMsgs);
      syncHistoryBar(entry);
      return true;
    }

    // 初次装载：优先渲染尾部可见窗口（INITIAL_TAIL_COUNT），其余头部历史按 HEAD_CHUNK_SIZE 分片异步挂载，
    // 全程持 renderGate 保护 WS 心跳不被重渲染饿死；切走/关闭时通过 renderGen 立即中止。
    cleanupCardIframes(entry.container);
    view.resetStream();
    const sid = view.sessionId;
    if (state.sessionTexts[sid]) view.stream.aiText = state.sessionTexts[sid];
    if (state.sessionThinkingBuffers[sid]) view.stream.thinkingText = state.sessionThinkingBuffers[sid];
    view.pagination.offset = msg.offset;
    view.pagination.total = msg.total;
    view.pagination.hasMore = msg.hasMore;

    entry.lastRawMsgs = rawMsgs;
    const splitAt = rawMsgs.length > INITIAL_TAIL_COUNT ? rawMsgs.length - INITIAL_TAIL_COUNT : 0;
    const headMsgs = splitAt > 0 ? rawMsgs.slice(0, splitAt) : [];
    const tailMsgs = rawMsgs.slice(splitAt);

    renderGateBegin();
    let tailEls = [];
    let tailCounts = [];
    try {
      const renderedTail = renderMessagesTracked(entry, view, tailMsgs, { busyTail, scrollToBottom: false });
      tailEls = renderedTail.allEls;
      tailCounts = renderedTail.counts;
      entry.vlist.setInitialRows(tailEls);
    } finally {
      renderGateEnd();
    }

    const headCountsPlaceholder = new Array(headMsgs.length).fill(0);
    entry.renderedHistory = {
      preserveLive: false,
      offset: msg.offset,
      sigs: newSigs,
      msgRowCounts: headCountsPlaceholder.concat(tailCounts),
    };
    fillStripTaskBody(msg.sessionId, rawMsgs);
    syncHistoryBar(entry);
    if (followBottom) {
      requestAnimationFrame(() => {
        if (entry.renderGen !== renderGen || !view.visible || currentStepId !== msg.sessionId) return;
        if (entry.vlist) entry.vlist.pinToEnd();
        else entry.container.scrollTop = entry.container.scrollHeight;
      });
    }

    if (headMsgs.length > 0) {
      entry.chunkingHead = true;
      let cursor = headMsgs.length;
      const pumpHeadChunk = () => {
        if (entry.renderGen !== renderGen || !view.visible || currentStepId !== msg.sessionId) {
          entry.chunkingHead = false;
          return;
        }
        const chunkStart = Math.max(0, cursor - HEAD_CHUNK_SIZE);
        const chunkMsgs = headMsgs.slice(chunkStart, cursor);
        cursor = chunkStart;
        renderGateBegin();
        try {
          const { allEls: chunkEls, counts: chunkCounts } = renderMessagesTracked(
            entry,
            view,
            chunkMsgs,
            { busyTail, scrollToBottom: false },
          );
          if (entry.renderedHistory && Array.isArray(entry.renderedHistory.msgRowCounts)) {
            for (let k = 0; k < chunkCounts.length; k++) {
              entry.renderedHistory.msgRowCounts[chunkStart + k] = chunkCounts[k];
            }
          }
          if (chunkEls.length > 0) {
            entry.vlist.prependRows(chunkEls);
          }
        } finally {
          renderGateEnd();
        }
        if (cursor > 0) {
          setTimeout(pumpHeadChunk, 0);
        } else {
          entry.chunkingHead = false;
          if (dirtyDurableHistories.has(msg.sessionId)) {
            dirtyDurableHistories.delete(msg.sessionId);
            setTimeout(refreshDurablePopupHistory, 0);
          }
        }
      };
      setTimeout(pumpHeadChunk, 0);
    }
    return true;
  }

  // Older page → prepend (仅由用户主动点击「加载更早的消息」或滚顶防抖触发，不再自动回填).
  if (msg.offset >= view.pagination.offset) {
    syncHistoryBar(entry);
    return true;
  }
  if (!view.visible || currentStepId !== msg.sessionId) {
    syncHistoryBar(entry);
    return true;
  }

  renderGateBegin();
  try {
    const { preparedMsgs, truncatedMap } = prepareMessagesForPopup(msg.messages);
    const prevActive = activeView;
    setActiveView(view);
    const origChat = view.dom.chat;
    const stage = createHistoryStage(entry);
    view.dom.chat = stage;
    restoreFromBackendHistory(preparedMsgs, { scrollToBottom: false });
    view.dom.chat = origChat;
    if (prevActive !== view) setActiveView(prevActive);
    attachMarkdownExpandButtons(stage, msg.messages, truncatedMap);

    const prependedEls = [];
    for (const child of Array.from(stage.children)) {
      if (child instanceof Element && child.classList.contains('row')) child.classList.add('prepend-skip-anim');
      prependedEls.push(child);
    }
    entry.vlist.prependRows(prependedEls);
    view.pagination.offset = msg.offset;
    view.pagination.hasMore = msg.hasMore;
    syncHistoryBar(entry);
  } finally {
    renderGateEnd();
  }
  return true;
}

function updateFooterStatus(entry) {
  if (!entry.footerEl) return;
  const status = entry.meta.status || '';
  entry.footerEl.classList.remove('running', 'done', 'failed', 'frozen', 'thinking', 'tool', 'responding', 'stuck', 'stopped', 'error');
  if (status) entry.footerEl.classList.add(status);
  const taskEl = entry.footerEl.querySelector('.fa-task');
  // 冻结态误报批（2026-11-05）：冻结页脚按**呈现分类**分词——
  //   · 需人介入族（循环检测 / 错误冻结 / 已升级到人）：amber 原因词（既有 UI-7），
  //     恢复入口在页脚管理条（managePanel 的「重启并续跑」）；
  //   · 自动恢复族（时间表/退避/探测/断点续跑）：只写「在等什么 + 会自己续跑」，
  //     绝不写「已冻结」（那是需人工措辞——作者报障的原文就是被这句话骗的）。
  const freezeKind = status === 'frozen' ? freezeKindOf(entry.meta) : '';
  const isErrorFrozen = status === 'frozen' && freezeKind === FREEZE_KIND.manual;
  // UI-7: error-recovery frozen → amber tile (add .error modifier).
  if (isErrorFrozen) entry.footerEl.classList.add('error');
  if (taskEl) {
    if (status === 'frozen') {
      if (!isErrorFrozen) {
        // 自动恢复族：状态事实（原因 + 在等什么），零按钮。
        const why = reasonText(entry.meta.freezeReason) || '';
        taskEl.textContent = freezeKind === FREEZE_KIND.window
          ? t('chat.freezeWindowTile')
          : (why ? t('chat.freezeAutoTile', { reason: why }) : t('chat.freezeAutoTile', { reason: '' }).replace(/\s*·\s*$/, ''));
      } else if (isErrorReason(entry.meta.freezeReason)) {
        // 需人介入 + 错误族原因（循环检测 L2 / 已升级到人）：amber 原因词自带判词
        // （loop ⇒「循环检测暂停 · 不会自动恢复」），恢复入口在页脚管理条。
        const escTxt = errorTileText(entry.meta);
        taskEl.innerHTML = `${errorIcon(entry.meta.freezeReason, 'error-icon')}<span class="fa-task-text">${escTxt}</span>`;
      } else {
        // 需人介入但非错误族（delegate 错误冻结 / 原因未记录）：如实说「需处理」。
        taskEl.textContent = t('subagents.freezeBadge');
      }
    } else if (status === 'stuck' && entry.meta.stuck) {
      // Restrained stuck label (manage-panel, 2026-08-22) — ui-status-redesign
      // （盘点 #13，S2 同构）：词前 timer-off 红图标 + 中性字。
      // Hard-recovery P7 (2026-09-07): label mirrors the REAL backend action.
      taskEl.innerHTML = statusIcon('timer-off', 11, 'st-err') + '<span class="fa-task-text">' + (
        entry.meta.stuck.action === 'restart'
          ? esc(t('manage.stuckAutoRestart'))
          : entry.meta.stuck.action === 'hard-abort'
            ? esc(t('manage.stuckHardAbort'))
            : entry.meta.stuck.action === 'failed'
              ? esc(t('manage.stuckFailed'))
              : esc(t('manage.stuck', { secs: entry.meta.stuck.idleSecs ?? '' }))
      ) + '</span>';
    } else {
      taskEl.textContent = entry.meta.task || 'Session';
    }
  }
  const durableExecution = taskExecutionPresentation(entry.meta);
  if (taskEl && durableExecution) {
    taskEl.title = durableExecution.reason;
    if (durableExecution.reason) taskEl.textContent = durableExecution.reason;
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
    const execution = taskExecutionPresentation(entry.meta);
    const text = execution?.label || phaseMap[status] || '';
    phaseEl.textContent = text;
    // Unified panel spec §7: long text → single-line ellipsis + title with
    // the full text (hover tooltip). Non-tool phases are short — no tooltip.
    phaseEl.title = execution ? [execution.label, execution.reason].filter(Boolean).join(' · ')
      : (status === 'tool' && fullLabel) ? `Using tool: ${fullLabel}` : '';
    phaseEl.style.display = text ? '' : 'none';
  }
  // Management cluster: state-linked buttons + permission matrix.
  syncManageControls(entry.manageBar, entry.meta, currentStepId);
  syncBgStatusChip(entry);
  const infoFab = popupOverlay?.querySelector('#bgagent-info-fab');
  if (infoFab) {
    const st = String(entry.meta.status || '');
    infoFab.classList.toggle('has-alert', st === 'failed' || st === 'stuck' || st === 'frozen');
  }
  // 手机端简化批：顶带状态胶囊与页脚同一拍刷新（词面/时长/动作区开合）。
  if (bgMobileChromeApi) bgMobileChromeApi.refresh(entry.meta);
}

// ── cancelAgent result linkage (stop button, @179a009e) ────────────────
// ok=true: terminal cancel accepted — settle the footer to stopped
// immediately (retry offered); the backend's terminal event (agentEnd/
// interrupted) refines/cleans up afterwards. ok=false is toasted by
// managePanel's own handler (stale id / read-only kind).
onCancelResult((msg) => {
  if (!msg || msg.sessionId !== currentStepId) return;
  const entry = stepViews.get(msg.sessionId);
  if (!entry || msg.ok !== true) return;
  entry.meta.status = 'stopped';
  entry.meta.stuck = null;
  updateFooterStatus(entry);
});

// ── Stuck visibility (taskStuck broadcast, whitelisted 2026-08-22) ──────
// taskStuck carries the child's bare sessionId — the same key stepViews uses.
// action=restart counts as one auto-restart (the visible "retries" number);
// any subsequent activity event clears stuck in the interceptor.
onMessage('taskStuck', (msg) => {
  const entry = stepViews.get(msg.sessionId);
  if (!entry) return;
  entry.meta.status = 'stuck';
  entry.meta.stuck = { idleSecs: msg.idleSecs, action: msg.action };
  if (msg.action === 'restart') entry.meta.retries = (entry.meta.retries || 0) + 1;
  if (currentStepId === msg.sessionId) updateFooterStatus(entry);
});

// ── Cleanup when a sub-agent session ends ─────────────────
// Called from main.js agentDone handler when a background sub-agent finishes.
export function cleanupBgAgentView(nodeSessionId) {
  // Keep the view for a few seconds so the user can read the output,
  // then remove it.
  setTimeout(() => {
    // Never destroy the view while the user is looking at it.
    if (currentStepId === nodeSessionId && popupOverlay) return;
    removeStepView(nodeSessionId);
  }, 5000);
}

// ── Utils ────────────────────────────────────────────────
// 转义（下拉收编批 2026-11-07 顺带修）：原实现五条 replace 全都把字符换成**它自己**
// （`&` → `&`、`<` → `<`…），等于什么都没转义——agent 名/任务行里出现 `<` 时
// 模板串 innerHTML 会被它截断。按 HTML 文本/属性双料口径补齐实体，`&` 先行。
function esc(str) {
  if (!str) return '';
  return String(str).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#039;');
}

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

let bgModelMenuEl = null;
let bgThinkMenuEl = null;
let bgMenuCleanup = null;
let bgModelMenuLevel = 'providers';
let bgModelMenuProvider = '';

function closeBgCapsuleMenus() {
  if (bgModelMenuEl && !bgModelMenuEl.hidden) {
    bgModelMenuEl.hidden = true;
    popupOverlay?.querySelector('#bgagent-model-chip')?.setAttribute('aria-expanded', 'false');
  }
  if (bgThinkMenuEl && !bgThinkMenuEl.hidden) {
    bgThinkMenuEl.hidden = true;
    popupOverlay?.querySelector('#bgagent-think-chip')?.setAttribute('aria-expanded', 'false');
  }
}

function unmountBottomCapsules() {
  closeBgCapsuleMenus();
  if (bgMenuCleanup) {
    bgMenuCleanup();
    bgMenuCleanup = null;
  }
  if (bgModelMenuEl) { bgModelMenuEl.remove(); bgModelMenuEl = null; }
  if (bgThinkMenuEl) { bgThinkMenuEl.remove(); bgThinkMenuEl = null; }
}

function syncBgStatusChip(entry) {
  const chip = popupOverlay?.querySelector('#bgagent-status-chip');
  const textEl = popupOverlay?.querySelector('#bgagent-status-text');
  if (!chip || !textEl || !entry) return;
  const status = String(entry.meta?.status || '');
  const stateCls =
    (status === 'running' || status === 'thinking' || status === 'tool' || status === 'responding') ? 's-nebula'
      : (status === 'failed' || status === 'stuck') ? 's-frozenerr'
      : (status === 'waiting' || status === 'frozen') ? 's-frozen'
      : 's-idle';
  for (const c of ['s-idle', 's-nebula', 's-frozen', 's-frozenerr', 's-processing', 's-offline', 's-bg']) {
    chip.classList.toggle(c, c === stateCls);
  }
  const word =
    (status === 'running' || status === 'thinking' || status === 'tool' || status === 'responding') ? t('bg.running')
      : status === 'waiting' ? t('subagents.status.waiting')
      : status === 'frozen' ? t('subagents.status.frozen')
      : status === 'stuck' ? t('subagents.status.stuck')
      : status === 'failed' ? t('bg.failed')
      : status === 'done' ? t('bg.completed')
      : status === 'stopped' ? t('bg.cancelled')
      : t('subagents.status.idle');
  const started = entry.meta?.startedAt || null;
  const dur = (started && status !== 'done') ? fmtUptime(Date.now() - started) : '';
  const label = dur ? `${word} · ${dur}` : word;
  textEl.textContent = label;
  chip.title = label;
}

function bgThinkSnapshot(sessionId) {
  const sessionTm = (state.sessionThinkingSelections && sessionId && state.sessionThinkingSelections[sessionId]) || null;
  const tm = sessionTm || state.thinkingMode || null;
  const enabled = !!(tm && tm.enabled !== false);
  const rawEffort = (tm && tm.effort) || '';
  let level = enabled ? EFFORT_LADDER.indexOf(rawEffort) : -1;
  if (enabled && level < 0) level = 2;
  const effort = enabled ? EFFORT_LADDER[level] : 'off';
  return {
    effort,
    enabled,
    label: enabled ? t('composer.think.level.' + effort) : t('settings.thinkingEffort.off'),
  };
}

function bgModelSnapshot(sessionId) {
  const selected = sessionId ? state.sessionModelSelections?.[sessionId] : '';
  const explicit = selected !== undefined ? selected : '';
  const live = sessionId ? state.sessionModelInfo[sessionId]?.model : '';
  const botDefault = (sessionId && state.botModelDefaults?.[sessionId]) || '';
  const cfg = popupModelCfg || {};
  const globalDefault = (state.defaultModelRef || '').trim() || (state.parsedConfig?.llm?.fallback?.preferred || '').trim();
  const firstRef = (Array.isArray(state.allModelRefs) && state.allModelRefs[0]) || '';
  const inherited = live || cfg.current || cfg.preferred || botDefault || globalDefault || firstRef || '';
  const effective = explicit || inherited;
  let text = '...';
  if (explicit) text = modelNameOf(explicit);
  else if (effective) text = modelNameOf(effective);
  else if (popupModelCfg !== null || state.parsedConfig !== null || (Array.isArray(state.allModelRefs) && state.allModelRefs.length === 0)) {
    text = t('composer.modelChip.noModel');
  }
  return { explicit, inherited, effective, text };
}

function makeCapsuleMenuRow({ text, sub = '', current = false, ref = '' }) {
  const row = document.createElement('button');
  row.type = 'button';
  row.className = 'composer-model-item' + (current ? ' active' : '');
  row.setAttribute('role', 'option');
  row.setAttribute('aria-selected', current ? 'true' : 'false');
  row.dataset.ref = ref;
  const top = document.createElement('div');
  top.className = 'composer-model-row';
  const name = document.createElement('span');
  name.className = 'composer-model-name';
  name.textContent = text;
  top.appendChild(name);
  row.appendChild(top);
  if (sub) {
    const subEl = document.createElement('span');
    subEl.className = 'composer-model-sub';
    subEl.textContent = sub;
    row.appendChild(subEl);
  }
  return row;
}

function renderBgThinkChip(sessionId) {
  const chip = popupOverlay?.querySelector('#bgagent-think-chip');
  if (!chip) return;
  const snap = bgThinkSnapshot(sessionId);
  chip.textContent = t('composer.think.chip', { label: snap.label });
  chip.title = t('composer.think.title');
}

function renderBgModelChip(sessionId) {
  const chip = popupOverlay?.querySelector('#bgagent-model-chip');
  if (!chip) return;
  const snap = bgModelSnapshot(sessionId);
  chip.textContent = snap.text;
  chip.title = snap.effective || t('composer.modelChip.title');
}

function renderBgThinkMenu(sessionId) {
  if (!bgThinkMenuEl) return;
  const snap = bgThinkSnapshot(sessionId);
  bgThinkMenuEl.textContent = '';
  for (const effort of EFFORT_OPTIONS) {
    const label = effort === 'off' ? t('settings.thinkingEffort.off') : t('composer.think.level.' + effort);
    const row = makeCapsuleMenuRow({ ref: effort, text: label, current: snap.effort === effort });
    row.dataset.effort = effort;
    bgThinkMenuEl.appendChild(row);
  }
}

function renderBgModelMenu(sessionId) {
  if (!bgModelMenuEl) return;
  const snap = bgModelSnapshot(sessionId);
  const currentRef = snap.explicit || '';
  const currentProvider = providerOf(currentRef || snap.effective);
  const refs = (state.allModelRefs || []).slice();
  if (currentRef && !refs.includes(currentRef)) refs.unshift(currentRef);
  bgModelMenuEl.textContent = '';
  if (bgModelMenuLevel === 'models') {
    const back = document.createElement('button');
    back.type = 'button';
    back.className = 'composer-model-back';
    back.dataset.action = 'back';
    back.textContent = t('composer.modelChip.back');
    bgModelMenuEl.appendChild(back);
    for (const r of refs) {
      if (providerOf(r) !== bgModelMenuProvider) continue;
      bgModelMenuEl.appendChild(makeCapsuleMenuRow({
        ref: r,
        text: modelNameOf(r),
        current: r === currentRef,
      }));
    }
    return;
  }
  bgModelMenuEl.appendChild(makeCapsuleMenuRow({
    ref: '',
    text: t('delegate.modelFollowSlot'),
    sub: snap.inherited ? modelNameOf(snap.inherited) : '',
    current: !currentRef,
  }));
  const seen = new Set();
  for (const r of refs) {
    const pid = providerOf(r);
    if (!pid || seen.has(pid)) continue;
    seen.add(pid);
    bgModelMenuEl.appendChild(makeCapsuleMenuRow({
      ref: pid,
      text: pid,
      current: !!(currentRef && pid === currentProvider),
    }));
  }
}

function mountBottomCapsules(overlay, sessionId) {
  unmountBottomCapsules();
  const thinkChip = overlay.querySelector('#bgagent-think-chip');
  const modelChip = overlay.querySelector('#bgagent-model-chip');
  if (!thinkChip || !modelChip) return;

  bgThinkMenuEl = document.createElement('div');
  bgThinkMenuEl.className = 'composer-model-menu';
  bgThinkMenuEl.id = 'bgagent-think-menu';
  bgThinkMenuEl.setAttribute('role', 'listbox');
  bgThinkMenuEl.hidden = true;
  document.body.appendChild(bgThinkMenuEl);

  bgModelMenuEl = document.createElement('div');
  bgModelMenuEl.className = 'composer-model-menu';
  bgModelMenuEl.id = 'bgagent-model-menu';
  bgModelMenuEl.setAttribute('role', 'listbox');
  bgModelMenuEl.hidden = true;
  document.body.appendChild(bgModelMenuEl);

  renderBgThinkChip(sessionId);
  renderBgModelChip(sessionId);

  thinkChip.addEventListener('click', (ev) => {
    ev.preventDefault();
    ev.stopPropagation();
    if (!bgThinkMenuEl) return;
    const willOpen = bgThinkMenuEl.hidden;
    closeBgCapsuleMenus();
    if (!willOpen) return;
    renderBgThinkMenu(currentStepId || sessionId);
    bgThinkMenuEl.hidden = false;
    thinkChip.setAttribute('aria-expanded', 'true');
    placeStandPopover(bgThinkMenuEl, thinkChip, { maxWidth: 180, minWidth: 140, align: 'center', fitWidth: true, prefer: 'up' });
  });

  bgThinkMenuEl.addEventListener('click', (ev) => {
    const row = ev.target instanceof Element ? ev.target.closest('button') : null;
    if (!row) return;
    const effort = row.dataset.effort || '';
    const sid = currentStepId || sessionId;
    closeBgCapsuleMenus();
    if (!effort || !sid) return;
    if (effort === 'off') {
      sendWs({ type: 'setSessionThinking', sessionId: sid, thinking: { enabled: false, budgetTokens: 32000 } });
    } else {
      const budgetTokens = EFFORT_BUDGETS[effort] ?? 32000;
      sendWs({ type: 'setSessionThinking', sessionId: sid, thinking: { enabled: true, effort, budgetTokens } });
    }
    if (!state.sessionThinkingSelections) state.sessionThinkingSelections = {};
    state.sessionThinkingSelections[sid] = effort === 'off'
      ? { enabled: false, budgetTokens: 32000 }
      : { enabled: true, effort, budgetTokens: EFFORT_BUDGETS[effort] ?? 32000 };
    renderBgThinkChip(sid);
  });

  modelChip.addEventListener('click', (ev) => {
    ev.preventDefault();
    ev.stopPropagation();
    if (!bgModelMenuEl) return;
    const willOpen = bgModelMenuEl.hidden;
    closeBgCapsuleMenus();
    if (!willOpen) return;
    bgModelMenuLevel = 'providers';
    bgModelMenuProvider = '';
    const sid = currentStepId || sessionId;
    if (sid) sendWs({ type: 'getModelOptions', sessionId: sid });
    renderBgModelMenu(sid);
    bgModelMenuEl.hidden = false;
    modelChip.setAttribute('aria-expanded', 'true');
    placeStandPopover(bgModelMenuEl, modelChip, { maxWidth: 260, minWidth: 180, align: 'right', fitWidth: true, prefer: 'up' });
  });

  bgModelMenuEl.addEventListener('click', (ev) => {
    const row = ev.target instanceof Element ? ev.target.closest('button') : null;
    if (!row) return;
    ev.stopPropagation();
    const sid = currentStepId || sessionId;
    if (row.dataset.action === 'back') {
      bgModelMenuLevel = 'providers';
      bgModelMenuProvider = '';
      renderBgModelMenu(sid);
      placeStandPopover(bgModelMenuEl, modelChip, { maxWidth: 260, minWidth: 180, align: 'right', fitWidth: true, prefer: 'up' });
      return;
    }
    const ref = row.dataset.ref ?? '';
    if (bgModelMenuLevel === 'providers' && ref !== '') {
      bgModelMenuLevel = 'models';
      bgModelMenuProvider = ref;
      renderBgModelMenu(sid);
      placeStandPopover(bgModelMenuEl, modelChip, { maxWidth: 260, minWidth: 180, align: 'right', fitWidth: true, prefer: 'up' });
      return;
    }
    closeBgCapsuleMenus();
    if (!sid) return;
    sendWs({ type: 'setSessionModel', sessionId: sid, modelRef: ref || null });
    if (!state.sessionModelSelections) state.sessionModelSelections = {};
    state.sessionModelSelections[sid] = ref || '';
    renderBgModelChip(sid);
  });

  const onDocClick = (ev) => {
    const tgt = ev.target;
    if (tgt instanceof Node && (bgModelMenuEl?.contains(tgt) || bgThinkMenuEl?.contains(tgt) || modelChip.contains(tgt) || thinkChip.contains(tgt))) return;
    closeBgCapsuleMenus();
  };
  const onDocKey = (ev) => {
    if (ev.key === 'Escape') closeBgCapsuleMenus();
  };
  document.addEventListener('click', onDocClick);
  document.addEventListener('keydown', onDocKey);
  bgMenuCleanup = () => {
    document.removeEventListener('click', onDocClick);
    document.removeEventListener('keydown', onDocKey);
  };
}

function renderModelBadge() {
  if (currentStepId) {
    renderBgModelChip(currentStepId);
    renderBgThinkChip(currentStepId);
  }
}

function mountExternalModelControl(overlay, sessionId) {
  const executor = ['claude-code', 'codex', 'zcode'].find(id => sessionId.startsWith(`external-${id}-`));
  if (!executor) return;
  const modelChip = overlay.querySelector('#bgagent-model-chip');
  const thinkChip = overlay.querySelector('#bgagent-think-chip');
  if (modelChip) modelChip.hidden = true;
  if (thinkChip) thinkChip.hidden = true;
  const host = overlay.querySelector('#bgagent-detail-popover') || overlay.querySelector('.flow-agent-modal');
  if (!host) return;
  const container = document.createElement('div');
  container.className = 'bgagent-delegate-strip';
  const label = document.createElement('label');
  label.textContent = t('delegate.externalModelFuture');
  const status = document.createElement('span');
  status.setAttribute('role', 'status');
  container.append(label, status);
  host.prepend(container);
  const token = localStorage.getItem(key('token')) || '';
  const headers = token ? { Authorization: `Bearer ${token}` } : {};
  const url = `/api/executors/${encodeURIComponent(executor)}/model`;
  fetch(url, { headers }).then(response => {
    if (!response.ok) throw new Error('load failed');
    return response.json();
  }).then(config => {
    if (!overlay.isConnected) return;
    if (!config.supported) { status.textContent = t('delegate.externalModelUnsupported'); return; }
    const input = document.createElement('input');
    input.type = 'text';
    input.className = 'bgagent-external-model-input';
    input.value = config.model || '';
    input.placeholder = t('delegate.externalModelDefault');
    input.setAttribute('aria-label', t('delegate.externalModelFuture'));
    const list = document.createElement('datalist');
    list.id = 'bgagent-external-model-suggestions';
    input.setAttribute('list', list.id);
    for (const suggestion of config.suggestions || []) {
      const option = document.createElement('option');
      option.value = suggestion;
      list.appendChild(option);
    }
    label.append(input, list);
    let saved = input.value;
    input.addEventListener('change', async () => {
      input.disabled = true;
      try {
        const response = await fetch(url, { method: 'PUT', headers: { ...headers, 'Content-Type': 'application/json' }, body: JSON.stringify({ model: input.value }) });
        if (!response.ok) throw new Error('save failed');
        const result = await response.json();
        saved = result.model;
        input.value = saved;
        status.textContent = t('delegate.externalModelSaved');
      } catch (_) {
        input.value = saved;
        status.textContent = t('delegate.externalModelError');
      } finally { input.disabled = false; }
    });
  }).catch(() => { if (overlay.isConnected) status.textContent = t('delegate.externalModelError'); });
}

let lastModelSwitchSig = null; // value-change guard — keep DOM stable

/** Fetch agent model config and render a badge in the popup header. */
async function fetchAgentModelBadge(agentName) {
  const requestedOverlay = popupOverlay;
  const requestedSession = currentStepId;
  try {
    const token = localStorage.getItem(key('token')) || '';
    const headers = token ? { Authorization: `Bearer ${token}` } : {};
    const resp = await fetch(`/api/agents/${encodeURIComponent(agentName)}/model`, { headers });
    if (!resp.ok) return;
    const cfg = await resp.json();
    if (popupOverlay !== requestedOverlay || currentStepId !== requestedSession) return;
    popupModelCfg = cfg;
    renderModelBadge();
  } catch (e) { /* non-critical */ }
}
