// bgTaskOutputPopup.js — 后台任务输出详情卡（2026-09-09 作者需求：
// 「后台任务点进去点击具体任务能不能让可以查看任务的具体输出」）。
//
// 后台任务面板（main.js renderBgDropdown）任务行的 click target 打开本卡片：
// 毛玻璃详情卡实时查看任务的 stdout/stderr 合并输出。
// - 设计语言复用 flow-agent-overlay / flow-agent-modal 族（同款 overlay 不暗化
//   不模糊、面板自身 --glass-bg + blur、顶缘蓝宝石折射线、footer 折射线）；
//   状态点复用 chat.css 的 .bg-task-status.bg-status-*；复制按钮走 glass-control
//   绿玻璃语言（#send-btn 参数）。零新增设计语言。
// - 数据面：REST GET /api/bg-tasks/:taskId/output?offset=N（后端
//   BgTaskOutputStore，字节游标增量），运行中 ~2s 轮询；终态（completed/failed/
//   cancelled）后停轮询——后端留存区（最近 20 条）+ 落盘（bg-task-logs/，
//   2026-10-25 输出查看补全批）保证可回看。
// - kind=remote（远端任务）——2026-10-25 输出查看补全批重做（作者令「远端任务
//   看不到」）：不再降级占位。运行中轮询 /api/bg-tasks/:id/remote-output（引擎
//   按 outputPath 经既有设备通道拉对端日志尾窗，~3s），终态（404）后单拍 /output
//   取灌账留存；无 outputPath / 设备不可达 = 「输出不可用 + 原因」，不再用
//   「暂不支持」搪塞。
// - 滚动跟随：输出增长时若用户在底部附近则自动滚到底；用户上滚即暂停跟随
//   （回看历史），重新滚回底部恢复跟随。
// - XSS 纪律：动态文本一律 textContent（骨架 innerHTML 仅静态结构）。

import { t } from './i18n.js';
import { rootDisplayName } from './rootName.js';
// 来源链批（作者令 2026-11-01 19:23）：详情卡来源行与面板行同走一条链解析
// （bgSourceChain 单点——「上层 · 下层」名字链；纯显示层既有镜像读数）。
import { chainForTask, chainLabel } from './bgSourceChain.js';
import { key } from './branding.js';
import { statusIcon, escapeHtml } from './utils.js';
import { nfIconHtml } from './iconButtons.js';
import { open as openSubscription } from './subscriptionRead.js';
// 弹窗退场批（作者令 2026-10-31②）：手机层输出卡铺满屏 + 左上返回（桌面零变化）。
import { mobileSheetBack } from './mobile/popSheet.js';

// ── State（单例卡：同一时刻最多一张详情卡）─────────────────
let overlayEl = null;
// cur.failCount：连续失败计数（网络/HTTP≥400/超时）——超预算终局，禁无限静默等待
// （2026-09-10 作者实测「完成的后台任务会卡在那」修复：旧版 resp!ok 与网络错误
//  都静默 return 无上限重试、完成态行也进 2s 轮询死等——三处全是无终局路径）。
let cur = null; // { taskId, offset, text, pollTimer, closed, gotData, restoreFocus, ... }
let escHandler = null;

// 终态集合（completed/failed/cancelled）——终态行走单次读取模式（不进轮询）。
const isTerminalStatus = (s) => s === 'completed' || s === 'failed' || s === 'cancelled';
// 轮询模式连续失败预算：5 次（~10s 无一成功即终局报错，不无限静默重试）。
const MAX_POLL_FAILS = 5;
// 单次读取模式（终态行）失败预算：3 拍（首拍+2 重试）。
const MAX_ONESHOT_ATTEMPTS = 3;
// 每次 fetch 的挂死兜底：8s 无响应按失败计（AbortController）。
const FETCH_TIMEOUT_MS = 8000;
// 轮询模式总预算：10min 无终态 → 停轮询并明示（persistent/僵死任务防线）。
const MAX_POLL_TOTAL_MS = 10 * 60 * 1000;
// 远端模式（2026-10-25 输出查看补全批）：轮询间隔 3s（设备通道拉尾的礼貌节拍）。
const REMOTE_POLL_MS = 3000;

function getToken() { return localStorage.getItem(key('token')) || ''; }
function authHeaders() {
  const tok = getToken();
  return tok ? { Authorization: `Bearer ${tok}` } : {};
}

function fmtBytes(n) {
  if (!Number.isFinite(n) || n < 0) n = 0;
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  return (n / 1024 / 1024).toFixed(2) + ' MB';
}
function fmtLines(n) {
  const x = Number(n);
  return Number.isFinite(x) ? x.toLocaleString() : '—';
}

// ── CSS（flow-agent-overlay 族同款；模块加载时注入一次）─────
const POPUP_CSS = `<style id="bgt-output-popup-css">
/* Overlay：fixed 全屏透明点击层——无暗化无模糊（视觉铁律：弹窗禁背景遮罩），
   面板自身毛玻璃。同 .flow-agent-overlay.fullscreen 定位。 */
.bgt-overlay {
  position: fixed; top: 0; left: 0; right: 0; bottom: 0;
  display: flex; align-items: center; justify-content: center;
  background: var(--overlay-bg);
  z-index: 1000;
  animation: bgt-fade-in 0.2s ease;
}
@keyframes bgt-fade-in { from { opacity: 0; } to { opacity: 1; } }

/* Modal：--glass-bg + blur + 蓝宝石玻璃边（同 .flow-agent-modal 材质与阴影）。 */
.bgt-modal {
  position: relative;
  width: min(720px, calc(100vw - 48px));
  height: min(560px, calc(100vh - 96px));
  display: flex; flex-direction: column;
  background: var(--glass-bg);
  border: 1px solid var(--glass-border);
  border-radius: var(--ds-radius-shell);
  overflow: hidden;
  /* panel-ia 批：面板族弹窗统一走 --ds-shadow-panel（= sapphire.css --frost-shadow
     单源，亮/暗双档由 token 解析）；本面不再各画一套三元投影。 */
  box-shadow: var(--ds-shadow-panel);
}

/* Header：同 .flow-agent-header（顶缘折射线 + 底部 hairline）。 */
.bgt-header {
  display: flex; align-items: center; gap: var(--ds-space-1h);
  padding: var(--ds-space-block-y) var(--ds-space-4);
  border-bottom: 1px solid var(--glass-border);
  flex-shrink: 0;
  position: relative;
  user-select: none;
}
.bgt-header::before {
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
.bgt-title-wrap { min-width: 0; flex: 1; display: flex; flex-direction: column; gap: var(--ds-space-hair); }
.bgt-title {
  font: 600 var(--ds-fs-body) -apple-system, BlinkMacSystemFont, sans-serif;
  color: var(--color-text);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  max-width: 100%;
}
.bgt-subtitle {
  font: 400 var(--ds-fs-meta) -apple-system, sans-serif;
  color: var(--color-text-muted);
  font-family: ui-monospace, SFMono-Regular, monospace;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  max-width: 100%;
}
.bgt-state-chip {
  display: inline-flex; align-items: center; gap: var(--ds-space-1);
  flex-shrink: 0;
  font: 400 var(--ds-fs-meta) -apple-system, sans-serif;
  color: var(--color-frame-text-muted);
}
/* Unified panel spec §3.1：状态词 400 让位主名；终态分色同行面板
   （done/cancelled/cancelling → dim，failed → error，chat.css:432-435 同源）。
   ui-status-redesign（盘点 #15，S2）：failed 词转中性字，红由词前 circle-x
   图标（.st-ic token）承载。 */
.bgt-state-label--done { color: var(--color-frame-text-dim); }
.bgt-state-label--failed { color: var(--status-word); }
.bgt-state-chip .st-ic { width: 11px; height: 11px; }
/* .bgt-close geometry/icon/states owned by .ds-close-btn */

/* 失败原因行（failed 任务终态回看）：ui-status-redesign（S9 同族）——正文转
   中性字，红由左侧 2px 描边（图案）＋行首 circle-alert 图标承载。 */
.bgt-error {
  flex-shrink: 0;
  display: flex; align-items: flex-start; gap: var(--ds-space-1h);
  padding: var(--ds-space-1h) var(--ds-space-4);
  font: 400 var(--ds-fs-meta) -apple-system, sans-serif;
  color: var(--status-word);
  border-bottom: 1px solid var(--glass-border);
  border-left: 2px solid var(--status-error-icon);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.bgt-error .st-ic { width: 12px; height: 12px; margin-top: var(--ds-space-hair); flex-shrink: 0; }

/* 输出区（2026-09-10 作者指令：终端化内芯）：后台任务输出是终端任务——
   内芯 = 跟随主题的深/浅终端底（light #f5f5f5 / dark #111419，与代码块
   .bubble.ai pre 同源值）+ 等宽栈 + pre-wrap 原始换行；外层 .bgt-modal
   仍守毛玻璃、overlay 禁暗化红线不变（面板外壳毛玻璃统一 + 内芯终端化）。
   复制：.bgt-body 复用代码块 .code-block-wrap 容器 class——.code-copy-btn
   的 hover 浮现（chat.css）与玻璃主题（sapphire.css Pattern B / dark 档）
   零复制生效；padding-top 抬高给右上角浮层按钮留位（28px = 按钮高+余量）。 */
.bgt-body { flex: 1; min-height: 0; display: flex; position: relative; padding: 0 var(--ds-space-3) var(--ds-space-block-y); }
/* 复制按钮落进输出框内（2026-09-12 作者令：「复制按钮需要在输出框内」）。
   公共定位（chat.css:1043-1046 .code-copy-btn）为 absolute top:4px/right:4px，
   定位祖先是最近的 position:relative 容器 .bgt-body（padding: 0 12px 10px）
   而非 pre ⇒ 按钮右缘落在 pre.bgt-output 右边界外 8px（12px 横向 padding − 4px）。
   本面板就地覆盖：right:18px = 12px(.bgt-body padding-right) + 6px（pre 边内缩
   6px，清开 .bgt-output 的 4px 细滚动条档，见下方 ::-webkit-scrollbar）；
   top:4px 与 pre 顶边对齐（.bgt-body padding-top 为 0、pre margin 为 0）——
   按钮四边因此全部落在 .bgt-output 矩形内（几何读数见本批 evidence）。
   选择器限 .bgt-body 直接子级（0,2,0 > chat.css 的 .code-copy-btn 0,1,0）
   ⇒ 公共 .code-copy-btn / chat.css 零改动，气泡代码块等其它场景不受影响。 */
.bgt-body > .code-copy-btn { top: 4px; right: 18px; }
.bgt-output {
  flex: 1;
  margin: 0;
  padding: 28px 14px var(--ds-space-3);
  overflow: auto;
  background: #f5f5f5;
  border: 1px solid var(--color-frame-border);
  border-radius: var(--ds-radius-input);
  font: 400 var(--ds-fs-hint)/1.55 ui-monospace, SFMono-Regular, Menlo, monospace;
  color: var(--color-text);
  white-space: pre-wrap;
  word-break: break-word;
  overscroll-behavior: contain;
  scrollbar-color: var(--color-frame-border) transparent;
}
@media (prefers-color-scheme: dark) {
  .bgt-output { background: #111419; scrollbar-color: rgba(255,255,255,0.15) transparent; }
}
/* 代码/终端面 4px 细滚动条档（base.css 全局 6px，tool-card body 先例同款覆宽）。 */
.bgt-output::-webkit-scrollbar { width: 4px; height: 4px; }
.bgt-placeholder {
  position: absolute; inset: 0;
  display: flex; align-items: center; justify-content: center;
  padding: var(--ds-space-4);
  font: 400 var(--ds-fs-hint) -apple-system, sans-serif;
  color: var(--color-text-muted);
  text-align: center;
}
.bgt-placeholder.bgt-hidden { display: none; }
.bgt-exit-label.bgt-hidden, .bgt-truncated.bgt-hidden, .bgt-error.bgt-hidden { display: none; }

/* Footer：同 .flow-agent-footer（顶缘折射线 + hairline）；meta 左、截断注记右。
   （2026-09-10 作者指令：显式复制按钮区移除——复制改为 hover 右上角浮现，
   与代码块同款交互同款样式，见 .bgt-body 的 code-block-wrap 复用。） */
.bgt-footer {
  flex-shrink: 0;
  display: flex; align-items: center; gap: var(--ds-space-2);
  padding: var(--ds-space-2) var(--ds-space-4);
  border-top: 1px solid var(--glass-border);
  position: relative;
}
.bgt-footer::before {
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
.bgt-meta {
  font: 400 var(--ds-fs-meta) ui-monospace, SFMono-Regular, Menlo, monospace;
  font-variant-numeric: tabular-nums;
  color: var(--color-text-muted);
  min-width: 0;
  display: inline-flex; align-items: center; gap: var(--ds-space-1h);
}
.bgt-meta-text {
  min-width: 0;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
/* 终端语言的状态标识（2026-09-10 作者指令③；2026-09-12 作者令：「绿色光标也
   要放在输出框内」）：运行态 = pre 文本流末尾的终端光标块（.tool-stream-body
   pre .cursor 同源视觉：--color-primary 5×12 blink）——渲染在 .bgt-output
   内（空输出时即其内容区左上角），随输出一起滚动、永不覆盖文本；伪元素不落
   pre DOM ⇒ pre.textContent（window.copyCode 的读取面）零污染。
   终态 = footer 的美元符 prompt 前缀 + exit 码（如 "$ exit 0 · 3 行 · 27 B"）。 */
.bgt-output.bgt-running::after {
  content: '';
  display: inline-block;
  width: 5px; height: 12px;
  margin-left: var(--ds-space-hair);
  background: var(--color-primary);
  vertical-align: text-bottom;
  animation: blink 1s steps(2) infinite;
}
.bgt-prompt { opacity: 0.7; flex-shrink: 0; }
.bgt-truncated {
  font: 500 var(--ds-fs-meta) -apple-system, sans-serif;
  color: var(--status-warn-icon);
  flex-shrink: 0;
}
@media (prefers-reduced-motion: reduce) {
  .bgt-overlay { animation: none; }
}
</style>`;

function ensureCss() {
  if (!document.getElementById('bgt-output-popup-css')) {
    const holder = document.createElement('div');
    holder.innerHTML = POPUP_CSS;
    document.head.appendChild(holder.firstElementChild);
  }
}

// ── Status mapping（复用行面板的状态点/文字约定）───────────
// state 仅作样式钩子（chip 终态分色，见 POPUP_CSS .bgt-state-label--*），状态→文案/点的映射本身不动。
function statusView(status) {
  if (status === 'completed') return { label: t('bg.completed'), dot: 'bg-task-status bg-status-done', state: 'done' };
  if (status === 'failed') return { label: t('bg.failed'), dot: 'bg-task-status bg-status-error', state: 'failed' };
  if (status === 'cancelled') return { label: t('bg.cancelled'), dot: 'bg-task-status bg-status-done', state: 'done' };
  if (status === 'cancelling') return { label: t('bg.cancelling'), dot: 'bg-task-status bg-status-done', state: 'done' };
  return { label: t('bg.running'), dot: 'bg-task-status bg-status-active', state: '' };
}

function renderStatus(status, exitCode) {
  if (!cur || cur.closed) return;
  cur.lastStatus = status;
  const chip = overlayEl.querySelector('.bgt-state-chip');
  const dotEl = chip.querySelector('.bg-task-status');
  const labelEl = chip.querySelector('.bgt-state-label');
  const v = statusView(status);
  dotEl.className = v.dot + ' bgt-dot';
  labelEl.className = 'bgt-state-label' + (v.state ? ' bgt-state-label--' + v.state : '');
  // ui-status-redesign（盘点 #15）：failed 词前 circle-x 红图标，词本体中性。
  labelEl.innerHTML = (v.state === 'failed' ? statusIcon('circle-x', 11, 'st-err') : '') + escapeHtml(v.label);
  // 非零退出码补注（completed 但 exit!=0 也如实展示）；outputPath 有值时补在
  // subtitle（输出查看补全批：本地=落盘路径 / remote=对端日志路径——title 带
  // 全文，视觉截断交给 CSS ellipsis）。
  const sub = overlayEl.querySelector('.bgt-subtitle');
  const exitNote = (exitCode !== undefined && exitCode !== null && exitCode !== 0)
    ? ' · ' + t('bg.detail.exit', { code: exitCode }) : '';
  const pathNote = cur.outputPath ? ' · ' + cur.outputPath : '';
  const origin = cur.originText || '';
  sub.textContent = cur.taskId + (origin ? ' · ' + origin : '') + exitNote + pathNote;
  sub.title = cur.outputPath || '';
}

function renderMeta(data) {
  if (!cur || cur.closed) return;
  const metaTextEl = overlayEl.querySelector('.bgt-meta-text');
  if (!metaTextEl) return;
  // #753 运行态活性：meta 段补「已运行」时长（等待型任务整段无 stdout 时，
  // 行数/字节恒 0——时长是「它还在跑」的唯一可见信号）。startedAt 来自行数据。
  const running = data.status === 'running' || data.status === 'cancelling';
  const upPart = running && cur.startedAtMs
    ? ' · ' + t('bg.detail.uptime', { dur: fmtDuration(Date.now() - cur.startedAtMs) })
    : '';
  metaTextEl.textContent = t('bg.detail.meta', { lines: fmtLines(data.totalLines), bytes: fmtBytes(data.totalBytes) }) + upPart;
}

/** 时长（bg.detail.uptime 陪伴面；轻实现——秒/分/时三档）。 */
function fmtDuration(ms) {
  const s = Math.max(0, Math.floor(ms / 1000));
  if (s < 60) return s + 's';
  const m = Math.floor(s / 60);
  if (m < 60) return m + 'm ' + (s % 60) + 's';
  return Math.floor(m / 60) + 'h ' + (m % 60) + 'm';
}

// 终端语言 meta（2026-09-10 作者指令③）：终态 → `$` prompt 前缀 + exit 码
// （复用 bg.detail.exit / 既有终态 label，零新 key）；运行态 → 绿光标块。
// 2026-09-12 作者令（「绿色光标也要放在输出框内」）：光标不再落 footer 的
// meta-marker，改为 pre 上的 bgt-running 状态类（POPUP_CSS 的
// .bgt-output.bgt-running::after 伪元素）——光标进输出框、随输出滚动，伪元素
// 不进 pre DOM ⇒ pre.textContent（复制面）零污染；运行态 marker 因此留空。
// 只动 pre 状态类 / marker / exit-label 三处——meta-text（行数/字节）由
// renderMeta 独占。
function renderTerminalState(status, exitCode) {
  if (!cur || cur.closed) return;
  const pre = overlayEl.querySelector('.bgt-output');
  const marker = overlayEl.querySelector('.bgt-meta-marker');
  const exitEl = overlayEl.querySelector('.bgt-exit-label');
  if (!pre || !marker || !exitEl) return;
  if (status && status !== 'running' && status !== 'cancelling') {
    pre.classList.remove('bgt-running');
    marker.innerHTML = '<span class="bgt-prompt">$</span>';
    const label = (exitCode !== undefined && exitCode !== null)
      ? t('bg.detail.exit', { code: exitCode })
      : statusView(status).label;
    exitEl.textContent = label;
    exitEl.classList.remove('bgt-hidden');
  } else {
    pre.classList.add('bgt-running');
    marker.textContent = '';
    exitEl.textContent = '';
    exitEl.classList.add('bgt-hidden');
  }
}

function showTruncatedNote() {
  if (!cur || cur.closed) return;
  const note = overlayEl.querySelector('.bgt-truncated');
  note.textContent = t('bg.detail.truncated');
  note.classList.remove('bgt-hidden');
}

function showErrorHint(text) {
  if (!cur || cur.closed || !text) return;
  const el = overlayEl.querySelector('.bgt-error');
  // 取消与失败分开措辞（cancelled 的 hint 是取消原因，不是失败原因）
  const key = cur.lastStatus === 'cancelled' ? 'bg.detail.cancelHint' : 'bg.detail.failedHint';
  // ui-status-redesign（S9 同族）：行首 circle-alert 红图标 + 中性正文（红由
  // 左侧 2px 描边承载，见 .bgt-error）。text = 后端原始错误串，必须 escape。
  el.innerHTML = statusIcon('circle-alert', 12, 'st-err') + '<span>' + escapeHtml(t(key, { error: text })) + '</span>';
  el.classList.remove('bgt-hidden');
}

function showPlaceholder(text) {
  if (!cur || cur.closed) return;
  const ph = overlayEl.querySelector('.bgt-placeholder');
  ph.textContent = text;
  ph.classList.remove('bgt-hidden');
}
function hidePlaceholder() {
  if (!cur || cur.closed) return;
  overlayEl.querySelector('.bgt-placeholder').classList.add('bgt-hidden');
}

// ── 滚动跟随：近底部才跟随，用户上滚即暂停 ────────────────
function appendOutput(text) {
  if (!cur || cur.closed || !text) return;
  const pre = overlayEl.querySelector('.bgt-output');
  const nearBottom = pre.scrollTop + pre.clientHeight >= pre.scrollHeight - 32;
  // 增量块行对齐（后端按整行切）——与已有内容间补行分隔，避免首行粘连
  const sep = cur.text ? '\n' : '';
  cur.text += sep + text;
  pre.textContent += sep + text;
  if (nearBottom) pre.scrollTop = pre.scrollHeight;
}

// ── 轮询（统一订阅生命周期 subscriptionRead；本地与远端增量游标）──────
function stopAll() {
  if (!cur) return;
  if (cur.sub) { cur.sub.close(); cur.sub = null; }
}

function showReadFailure() {
  if (!cur || cur.closed) return;
  stopAll();
  const dotEl = overlayEl.querySelector('.bgt-dot');
  if (dotEl) dotEl.className = 'bg-task-status bg-status-error bgt-dot';
  showPlaceholder(t(cur.remoteMode ? 'bg.detail.remoteOffline' : 'bg.detail.readError'));
}

function showBudgetStopped() {
  if (!cur || cur.closed) return;
  stopAll();
  const dotEl = overlayEl.querySelector('.bgt-dot');
  if (dotEl) dotEl.className = 'bg-task-status bg-status-done bgt-dot';
  showPlaceholder(t('bg.detail.stopped'));
}

async function fetchWithTimeout(url, opts, parentSignal) {
  const ctl = new AbortController();
  const onParentAbort = () => ctl.abort();
  if (parentSignal) {
    if (parentSignal.aborted) ctl.abort();
    else parentSignal.addEventListener('abort', onParentAbort, { once: true });
  }
  const timer = setTimeout(() => ctl.abort(), FETCH_TIMEOUT_MS);
  try {
    return await fetch(url, { ...opts, signal: ctl.signal });
  } finally {
    clearTimeout(timer);
    if (parentSignal) parentSignal.removeEventListener('abort', onParentAbort);
  }
}

function startPoll() {
  stopAll();
  const targetCur = cur;
  const oneShotInitial = isTerminalStatus(targetCur.initialStatus);
  targetCur.oneShot = oneShotInitial;

  targetCur.sub = openSubscription(
    { taskId: targetCur.taskId, mode: 'local' },
    {
      intervalMs: oneShotInitial ? 0 : 2000,
      immediate: true,
      visibility: 'pause-when-hidden',
      backoff: {
        baseMs: 1200,
        maxMs: 8000,
        factor: 1.5,
        maxFailures: oneShotInitial ? MAX_ONESHOT_ATTEMPTS : MAX_POLL_FAILS,
      },
      maxTotalMs: oneShotInitial ? 0 : MAX_POLL_TOTAL_MS,
      canRead: () => cur === targetCur && !targetCur.closed,
      onFailureLimit: () => { if (cur === targetCur && !targetCur.closed) showReadFailure(); },
      onBudgetExhausted: () => { if (cur === targetCur && !targetCur.closed) showBudgetStopped(); },
    },
    async ({ signal }) => {
      const resp = await fetchWithTimeout(
        `/api/bg-tasks/${encodeURIComponent(targetCur.taskId)}/output?offset=${targetCur.offset}`,
        { headers: authHeaders() },
        signal
      );
      if (resp.status === 404) return { kind: 'notFound' };
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      const data = await resp.json();
      return { kind: 'ok', data };
    },
    (res, ctx) => {
      if (cur !== targetCur || targetCur.closed) return { done: true };
      if (!targetCur.sub || ctx.generation !== targetCur.sub.generation) return { done: true };
      if (res.kind === 'notFound') {
        if (!targetCur.gotData) showPlaceholder(t('bg.detail.notFound'));
        const dotEl = overlayEl.querySelector('.bgt-dot');
        if (dotEl) dotEl.className = 'bg-task-status bg-status-done bgt-dot';
        return { done: true };
      }
      const data = res.data;
      targetCur.gotData = true;
      if (data.outputPath) targetCur.outputPath = data.outputPath;
      hidePlaceholder();
      if (data.output) appendOutput(data.output);
      else if (!targetCur.text) {
        const runningEmpty = !data.status || data.status === 'running';
        showPlaceholder(t(runningEmpty ? 'bg.detail.waitingLive' : 'bg.detail.empty'));
      }
      if (typeof data.nextOffset === 'number') targetCur.offset = data.nextOffset;
      renderMeta(data);
      renderStatus(data.status, data.exitCode);
      renderTerminalState(data.status, data.exitCode);
      if (data.truncated) showTruncatedNote();
      if (data.errorHint) showErrorHint(data.errorHint);
      if (data.status && data.status !== 'running') return { done: true };
      if (targetCur.oneShot) {
        targetCur.oneShot = false;
        return { intervalMs: 2000 };
      }
    }
  );
}

// ── 远端模式（流式增量 generation + offset，兼容旧设备 tail 回退）──

function setOutput(text) {
  if (!cur || cur.closed) return;
  const pre = overlayEl.querySelector('.bgt-output');
  const nearBottom = pre.scrollTop + pre.clientHeight >= pre.scrollHeight - 32;
  cur.text = text || '';
  pre.textContent = cur.text;
  if (nearBottom) pre.scrollTop = pre.scrollHeight;
}

function renderRemoteMeta() {
  if (!cur || cur.closed) return;
  const metaTextEl = overlayEl.querySelector('.bgt-meta-text');
  if (!metaTextEl) return;
  const running = cur.lastStatus === 'running' || cur.lastStatus === 'cancelling';
  const upPart = running && cur.startedAtMs
    ? ' · ' + t('bg.detail.uptime', { dur: fmtDuration(Date.now() - cur.startedAtMs) })
    : '';
  metaTextEl.textContent = (cur.outputPath || '') + upPart;
  metaTextEl.title = cur.outputPath || '';
}

async function fetchRemoteFinal(targetCur, signal) {
  let resp = null;
  try {
    resp = await fetchWithTimeout(
      `/api/bg-tasks/${encodeURIComponent(targetCur.taskId)}/output?offset=0`,
      { headers: authHeaders() },
      signal
    );
  } catch {
    if (cur === targetCur && !targetCur.closed) showReadFailure();
    return;
  }
  if (cur !== targetCur || targetCur.closed) return;
  if (!resp.ok) {
    const dotEl = overlayEl.querySelector('.bgt-dot');
    if (dotEl) dotEl.className = 'bg-task-status bg-status-done bgt-dot';
    if (!targetCur.text) showPlaceholder(t('bg.detail.remoteLost'));
    return;
  }
  let data = null;
  try { data = await resp.json(); } catch { if (cur === targetCur && !targetCur.closed) showReadFailure(); return; }
  if (cur !== targetCur || targetCur.closed) return;
  if (data.outputPath) targetCur.outputPath = data.outputPath;
  const sameSource = !targetCur.streamActive || (
    data.sourceKind !== 'remote-retained' &&
    (!targetCur.generation || !data.generation || data.generation === targetCur.generation)
  );
  if (data.output) {
    // 非同来源留存绝不拼接到增量流文本；仅在未进入增量流或同源时覆盖/展示。
    if (!targetCur.streamActive || !targetCur.text || sameSource) {
      setOutput(data.output);
    }
  } else if (!targetCur.text) {
    showPlaceholder(t('bg.detail.empty'));
  }
  renderMeta(data);
  renderStatus(data.status || targetCur.initialStatus, data.exitCode);
  renderTerminalState(data.status || targetCur.initialStatus, data.exitCode);
  if (data.output && data.truncated) showTruncatedNote();
  if (data.errorHint) showErrorHint(data.errorHint);
}

function startRemotePoll() {
  stopAll();
  const targetCur = cur;
  targetCur.remoteMode = true;
  renderStatus(targetCur.initialStatus);
  renderTerminalState(targetCur.initialStatus);
  renderRemoteMeta();
  if (isTerminalStatus(targetCur.initialStatus)) {
    fetchRemoteFinal(targetCur, null);
    return;
  }
  showPlaceholder(t('bg.detail.remotePulling', { device: targetCur.deviceName || '' }));

  targetCur.sub = openSubscription(
    { taskId: targetCur.taskId, mode: 'remote' },
    {
      intervalMs: REMOTE_POLL_MS,
      immediate: true,
      visibility: 'pause-when-hidden',
      backoff: { baseMs: 2000, maxMs: 12000, factor: 1.5, maxFailures: MAX_POLL_FAILS },
      maxTotalMs: MAX_POLL_TOTAL_MS,
      canRead: () => cur === targetCur && !targetCur.closed && !isTerminalStatus(targetCur.lastStatus || ''),
      onFailureLimit: () => { if (cur === targetCur && !targetCur.closed) showReadFailure(); },
      onBudgetExhausted: () => { if (cur === targetCur && !targetCur.closed) showBudgetStopped(); },
    },
    async ({ signal }) => {
      const genParam = targetCur.generation ? `&generation=${encodeURIComponent(targetCur.generation)}` : '';
      const resp = await fetchWithTimeout(
        `/api/bg-tasks/${encodeURIComponent(targetCur.taskId)}/remote-output?offset=${targetCur.offset}${genParam}`,
        { headers: authHeaders() },
        signal
      );
      if (resp.status === 404) return { kind: 'final404' };
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      const data = await resp.json();
      return { kind: 'ok', data };
    },
    async (res, ctx) => {
      if (cur !== targetCur || targetCur.closed) return { done: true };
      if (!targetCur.sub || ctx.generation !== targetCur.sub.generation) return { done: true };
      if (res.kind === 'final404') {
        await fetchRemoteFinal(targetCur, ctx.signal);
        return { done: true };
      }
      const data = res.data;
      if (data.outputPath) targetCur.outputPath = data.outputPath;
      if (data.available === false) {
        const kind = data.reasonKind || 'pullFailed';
        if (kind === 'noOutputPath' || kind === 'noExecutor') {
          showPlaceholder(t(kind === 'noOutputPath' ? 'bg.detail.remoteNoPath' : 'bg.detail.remoteNoExecutor'));
          return { done: true };
        }
        showPlaceholder(t('bg.detail.remoteUnavailable', { reason: data.reason || '' }));
        return;
      }
      hidePlaceholder();
      if (data.protocol === 'stream-v1') {
        const k = data.kind;
        if (k === 'unchanged') {
          if (data.generation && !targetCur.generation) targetCur.generation = data.generation;
        } else if (k === 'reset') {
          targetCur.streamActive = true;
          targetCur.generation = data.generation || targetCur.generation;
          targetCur.offset = typeof data.next === 'number' ? data.next : 0;
          setOutput(data.data || '');
          if (data.truncated) showTruncatedNote();
        } else if (k === 'append' || k === 'terminal') {
          const genMatch = !targetCur.generation || !data.generation || data.generation === targetCur.generation;
          const offMatch = typeof data.from === 'number' && data.from === targetCur.offset;
          if (genMatch && offMatch) {
            targetCur.streamActive = true;
            if (data.generation) targetCur.generation = data.generation;
            if (data.data) appendOutput(data.data);
            if (typeof data.next === 'number') targetCur.offset = data.next;
          }
          if (k === 'terminal') {
            const st = data.status || 'completed';
            renderStatus(st, data.exitCode);
            renderTerminalState(st, data.exitCode);
            renderRemoteMeta();
            return { done: true };
          }
          if (data.more && targetCur.sub) {
            targetCur.sub.invalidate({ reason: 'more' });
          }
        }
      } else {
        // Legacy tail fallback
        setOutput(data.output || '');
        if (data.truncated) showTruncatedNote();
      }
      renderStatus('running');
      renderTerminalState('running');
      renderRemoteMeta();
    }
  );
}

// ── 复制（hover 右上角浮现，2026-09-10 作者指令：与代码块同款）──
// 点击处理直接复用代码块全局 window.copyCode（utils.js）：读取
// .code-block-wrap 内 pre 的当前 textContent（运行中=已加载部分，规格允许）、
// chat.copied 反馈 2s 还原、降级选中文本——交互/反馈与代码块行为完全一致。
// 防御性 fallback：window.copyCode 缺席时用本地最小实现（同款反馈语义）。
function wireCopyButton(btn) {
  if (typeof window.copyCode === 'function') {
    btn.addEventListener('click', () => window.copyCode(btn));
    return;
  }
  btn.addEventListener('click', async () => {
    const pre = overlayEl && overlayEl.querySelector('.bgt-output');
    const text = pre ? pre.textContent : '';
    if (!text) return;
    try {
      await navigator.clipboard.writeText(text);
      const span = btn.querySelector('span');
      span.textContent = t('chat.copied');
      btn.classList.add('copied');
      setTimeout(() => {
        span.textContent = t('chat.copy');
        btn.classList.remove('copied');
      }, 2000);
    } catch { /* 与代码块同语义：静默失败 */ }
  });
}

// 与 utils.js renderMarkdown 注入的代码块复制按钮同构（svg + span 双语 title）。
function copyButtonHtml() {
  return '<button class="code-copy-btn" type="button" title="' + t('chat.copy') + '">' +
    '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="9" width="13" height="13" rx="2" ry="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>' +
    '<span>' + t('chat.copy') + '</span></button>';
}

// ── Open / close ──────────────────────────────────────────

export function openBgTaskOutput(task, bucketSid) {
  if (!task || !task.taskId) return;
  closeBgTaskOutput();
  ensureCss();

  const restoreFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  // 来源链批（作者令 2026-11-01 19:23）：卡面来源行 = 面板行同源链解析（「上层 ·
  // 下层」名字链）——delegate 批显短名链、节点/分发器链带所属 delegate、根会话件
  // 显主 agent 显示名（既有口径）。空链（设备任务/解析不出）= 旧读数逐字节回退
  // （此前 delegate 件在此误显 root 名——origin='nebula' 走 rootDisplayName 分支，
  // 本链顺修：ownerName 在场即短名链）。
  const taskChain = chainLabel(chainForTask(task, bucketSid));
  const legacyOrigin = task.origin === 'nebula'
    ? rootDisplayName()
    : String(task.originLabel || '').trim();
  cur = {
    taskId: task.taskId,
    offset: 0,
    generation: '',
    streamActive: false,
    text: '',
    sub: null,
    oneShot: false,
    closed: false,
    gotData: false,
    restoreFocus,
    // 行面板乐观态——单次读取模式的判定基准 + 404 时 chip 不谎报的依据
    initialStatus: task.status || 'running',
    // #753 运行态 meta 的「已运行」时长来源（行数据自带 startedAt；缺省 0 = 不显示）。
    startedAtMs: Number(task.startedAt) || 0,
    // 设备同级批（作者令 2026-11-01「本地/远程这组徽标整对退役」）：详情卡来源行
    // 同步停止拼「· 本地 / · 远程」尾缀——设备名（originLabel，设备任务恒为对端
    // 设备名）已在，跑在哪由面板行设备 chip 承载（禁残留第二口径）。
    // Nebula 退役批（同令）：来源行与面板行同口径——delegate 批次显短名，主 agent
    // 开启的件显**用户给它起的名字**（后端 originLabel 的机制名不上屏）。
    originText: taskChain || legacyOrigin,
    // 远端模式面（输出查看补全批）：remoteMode = 轮询 /remote-output 的整窗渲染
    // 分叉；outputPath = 对端日志路径（引擎逐拍回带）；deviceName = 设备名
    // （origin chip 的 label，拉取中占位文案用）。
    remoteMode: false,
    outputPath: '',
    deviceName: task.originLabel || ''
  };

  overlayEl = document.createElement('div');
  overlayEl.className = 'bgt-overlay';
  // 行身份（R2，2026-09-10）：main.js 的后台任务面板靠它判断「这一行的输出卡正开着」
  // ⇒ 该行到期倒计时暂停（卡片关闭后重新计时，不是关闭即到期）。
  overlayEl.dataset.taskId = task.taskId;
  overlayEl.setAttribute('role', 'dialog');
  overlayEl.setAttribute('aria-label', t('bg.detail.aria'));
  overlayEl.innerHTML =
    '<div class="bgt-modal">' +
      '<div class="bgt-header">' +
        '<button class="bgt-close ui-close-btn nf-glass" type="button" title="Close" aria-label="Close">' + nfIconHtml('delete', 12) + '</button>' +
        '<span class="bgt-state-chip"><span class="bg-task-status bg-status-active bgt-dot" aria-hidden="true"></span>' +
        '<span class="bgt-state-label"></span></span>' +
        '<div class="bgt-title-wrap">' +
          '<div class="bgt-title"></div>' +
          '<div class="bgt-subtitle"></div>' +
        '</div>' +
      '</div>' +
      '<div class="bgt-error bgt-hidden"></div>' +
      '<div class="bgt-body code-block-wrap">' +
        copyButtonHtml() +
        '<pre class="bgt-output"></pre>' +
        '<div class="bgt-placeholder bgt-hidden"></div>' +
      '</div>' +
      '<div class="bgt-footer">' +
        '<span class="bgt-meta"><span class="bgt-meta-marker"></span><span class="bgt-exit-label bgt-hidden"></span><span class="bgt-meta-text"></span></span>' +
        '<span class="bgt-truncated bgt-hidden"></span>' +
      '</div>' +
    '</div>';

  // 动态文本一律 textContent（XSS 纪律）
  const titleText = task.description || task.taskId || '';
  overlayEl.querySelector('.bgt-title').textContent = titleText;
  const copyBtn = overlayEl.querySelector('.code-copy-btn');
  wireCopyButton(copyBtn);

  document.body.appendChild(overlayEl);
  mobileSheetBack(overlayEl, closeBgTaskOutput, { title: titleText });

  // 关闭交互：× 按钮 / 点 overlay 空白 / Esc（capture——避免被其他全局 Esc 抢）
  overlayEl.querySelector('.bgt-close').addEventListener('click', closeBgTaskOutput);
  overlayEl.addEventListener('click', (e) => {
    if (e.target === overlayEl) closeBgTaskOutput();
  });
  escHandler = (e) => {
    if (e.key === 'Escape') { e.stopPropagation(); closeBgTaskOutput(); }
  };
  // window 捕获级（capture 顺序 window → document）：main.js initGlobalEscHandler
  // 在 document 捕获级关 #bg-dropdown——卡片在最顶层，Esc 两段式先关卡片，
  // stopPropagation 挡住后续层（再按一次 Esc 才轮到下拉，既有行为不变）。
  window.addEventListener('keydown', escHandler, true);

  // 初始状态（行面板乐观态）→ 首拍立刻校正。remote 任务显示行传入的真实
  // 状态（2026-09-10 修复：旧版写死 running——完成的 remote 任务在卡内永远
  // 转圈，即作者实测「卡在那」的形态之一）。
  renderStatus(cur.initialStatus);
  renderMeta({ totalLines: 0, totalBytes: 0 });
  renderTerminalState(cur.initialStatus);

  // 焦点管理：聚焦关闭按钮，关闭时归还触发行
  // guard：querySelector 失配（null）/ 非 HTMLElement 时无害 no-op——旧写法在该
  // 情形抛 TypeError。instanceof 为运行期窄化守卫（本仓焦点行既有写法，见
  // chatSearch.js:368），非类型断言逃逸。命中处无变化。
  const closeBtn = overlayEl.querySelector('.bgt-close');
  if (closeBtn instanceof HTMLElement) closeBtn.focus();

  if (task.kind === 'remote') {
    // 远端任务（输出查看补全批 2026-10-25 重做）：不再降级占位——轮询引擎的
    // remote-output 面（对端日志尾窗按需拉取），终态收口取灌账留存；无路径 /
    // 设备不可达 = 「输出不可用 + 原因」真实内容。复制按钮照常 hover 浮现
    // （空输出点击 no-op——window.copyCode 空文本 guard）。
    startRemotePoll();
    return;
  }
  startPoll();
}

export function closeBgTaskOutput() {
  if (!overlayEl) { cur = null; return; }
  stopAll();
  if (cur) cur.closed = true;
  const restore = cur && cur.restoreFocus;
  escHandler && window.removeEventListener('keydown', escHandler, true);
  escHandler = null;
  overlayEl.remove();
  overlayEl = null;
  cur = null;
  if (restore && document.contains(restore)) restore.focus();
}

export function isBgTaskOutputOpen() {
  return !!overlayEl;
}
