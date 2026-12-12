// frontendErrorReport.js — 前端未捕获 JS 报错的最小可观测上报（作者 2026-12-12 批 ⑥）。
//
// 现场缺口：主控台有**零**全局 error 钩子 —— 未捕获异常/未处理的 Promise 拒绝只
// 落在用户面前的 DevTools，报障时既看不到也没法定位（现场例会只能靠「我也遇到过」）。
// 本模块补一条**最小**链路：捕获 → 归并去重 → 单行结构化落日志（带位置与栈顶）。
//
// 纪律（「不刷屏、可定位」的落法）：
//   · 不刷屏：同一签名（message + 源文件 + 行 + 栈顶）COOLDOWN_MS 内只报**一次**，
//     期间只累加 suppressed 计数；整页上限 MAX_REPORTS_PER_PAGE 次，超限静默计数。
//   · 可定位：每条带版本/路由/会话/来源文件:行:列/栈顶若干帧/是否 resource 错误；
//     环形缓冲 30 条（window.__nfJsErrors 只读快照）+ localStorage 落盘，报障可直接取。
//   · 零副作用：本模块绝不再抛（全程 try/catch）；不新增网络请求（服务端 WebSocketRoutes
//     正被 #4663 改动，避开 —— 上报走 console + 本地盘，DevTools/现场日志两处可读）。

import state from './state.js';
import { deviceScopedKey } from './deviceScope.js';

const STORAGE_KEY = 'js_errors';
const RING_MAX = 30;
const COOLDOWN_MS = 60000;
const MAX_REPORTS_PER_PAGE = 20;

/** 环形缓冲（最近 RING_MAX 条；`window.__nfJsErrors` 快照同源）。 */
const ring = [];
/** 签名 → 最近一次上屏时刻（去重闸）。 */
const lastReportAt = new Map();
let reportCount = 0;
let suppressedCount = 0;
let installed = false;

function signatureOf(payload) {
  return [payload.message, payload.source, payload.line, payload.top].join('|');
}

function persistRing() {
  try {
    localStorage.setItem(deviceScopedKey(STORAGE_KEY), JSON.stringify(ring.slice(-RING_MAX)));
  } catch (_) {
    /* 配额/隐私模式：仅内存态，零影响 */
  }
}

/** 栈的前 3 帧（定位用；无栈 = 空数组）。 */
function stackTop(stack) {
  if (!stack || typeof stack !== 'string') return [];
  return stack.split('\n').slice(1, 4).map((l) => l.trim()).filter(Boolean);
}

function buildPayload(kind, detail) {
  const err = detail && detail.error;
  const message = String((err && (err.message || err.reason)) || (detail && detail.message) || kind).slice(0, 500);
  const source = String((err && err.fileName) || (detail && detail.filename) || '');
  const line = Number((err && err.lineno) || (detail && detail.lineno) || 0) || 0;
  const column = Number((err && err.colno) || (detail && detail.colno) || 0) || 0;
  const stack = (err && err.stack) || '';
  return {
    kind,                                  // 'error' | 'unhandledrejection'
    message,
    source,
    line,
    column,
    top: stackTop(stack)[0] || '',
    stack: stackTop(stack),
    route: String((typeof location !== 'undefined' && location.hash) || ''),
    path: String((typeof location !== 'undefined' && location.pathname) || ''),
    sessionId: String((state && state.activeSessionId) || ''),
    at: Date.now(),
    suppressed: 0,
  };
}

/**
 * 上报一次前端报错（幂等去重 + 上限；**绝不抛**）。
 * @param {'error'|'unhandledrejection'} kind
 * @param {any} detail ErrorEvent / PromiseRejectionEvent / {message}
 * @returns {object|null} 本次真正上屏的记录（被去重/超限 ⇒ null）
 */
export function reportFrontendError(kind, detail) {
  try {
    const payload = buildPayload(kind, detail);
    const sig = signatureOf(payload);
    const now = payload.at;
    const prev = lastReportAt.get(sig) || 0;
    if (prev && now - prev < COOLDOWN_MS) {
      suppressedCount++;
      if (ring.length) ring[ring.length - 1].suppressed = (ring[ring.length - 1].suppressed || 0) + 1;
      return null;
    }
    if (reportCount >= MAX_REPORTS_PER_PAGE) {
      suppressedCount++;
      return null;
    }
    lastReportAt.set(sig, now);
    reportCount++;
    ring.push(payload);
    while (ring.length > RING_MAX) ring.shift();
    persistRing();
    // 单行结构化上屏：现场日志 / DevTools 抓这一行即可定位（tag 固定，可 grep）。
    console.error('[nf-js-error]', JSON.stringify({ ...payload, suppressed: undefined, stack: payload.stack.join(' ⇠ ') }));
    return payload;
  } catch (_) {
    return null;
  }
}

/** 只读快照（报障取证 / spec 断言用；返回副本，改不到缓冲）。 */
export function jsErrorSnapshot() {
  return { reports: ring.map((r) => ({ ...r })), reportCount, suppressedCount };
}

/** 安装全局钩子（main.js 组合根调用一次；幂等）。 */
export function installFrontendErrorReport() {
  if (installed || typeof window === 'undefined') return;
  installed = true;
  window.addEventListener('error', (ev) => {
    // 资源加载失败（img/script/link）走同一事件但 target !== window：不算 JS 报错，
    // 但**记一条**（message 为空时用资源名兜底），否则「图挂了」这一类无迹可寻。
    const target = ev && ev.target;
    if (target && target !== window && target.tagName) {
      reportFrontendError('error', {
        message: `resource load failed: <${String(target.tagName).toLowerCase()}> ${target.src || target.href || ''}`,
      });
      return;
    }
    reportFrontendError('error', ev);
  }, true);
  window.addEventListener('unhandledrejection', (ev) => {
    reportFrontendError('unhandledrejection', ev);
  });
  // 只读窗口暴露（取证入口；不参与任何逻辑）。
  window.__nfJsErrors = () => jsErrorSnapshot();
}
