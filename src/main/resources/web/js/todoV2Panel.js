// todoV2Panel.js — 自动任务（面向 Spider）独立面板组件

import { todoStore } from './todoStore.js';
import { toggleHTML } from './toggle.js';
import { setHtmlTree } from './dom.js';
import { createFab } from './components/createFab.js';
import { markCornerSurface, syncCornerClearance } from './cornerChrome.js';
import { bindImeGuard, isImeComposing } from './imeGuard.js';
import {
  getDaemons,
  normalizeDaemonStatus,
  subscribeDaemons,
  refreshDaemons,
  toggleDaemonAutoStart,
  runDaemonAction,
  removeDaemon,
  openDaemonConfig,
} from './daemons.js';

const ICON_TRASH = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18"/><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"/><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"/></svg>`;
const ICON_EDIT = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z"/></svg>`;
const ICON_ZAP = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/></svg>`;
const ICON_PLAY = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polygon points="6 3 20 12 6 21 6 3"/></svg>`;
const ICON_STOP = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="6" y="6" width="12" height="12" rx="2"/></svg>`;
const ICON_RESTART = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8"/><path d="M21 3v5h-5"/></svg>`;
const ICON_LOG = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="4 17 10 11 4 5"/><line x1="12" x2="20" y1="19" y2="19"/></svg>`;
const ICON_SLIDERS = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="4" x2="4" y1="21" y2="14"/><line x1="4" x2="4" y1="10" y2="3"/><line x1="12" x2="12" y1="21" y2="12"/><line x1="12" x2="12" y1="8" y2="3"/><line x1="20" x2="20" y1="21" y2="16"/><line x1="20" x2="20" y1="12" y2="3"/><line x1="2" x2="6" y1="14" y2="14"/><line x1="10" x2="14" y1="8" y2="8"/><line x1="18" x2="22" y1="16" y2="16"/></svg>`;
const ICON_CLOSE = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M18 6 6 18"/><path d="m6 6 12 12"/></svg>`;
const ICON_EMPTY = `<svg width="36" height="36" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><path d="m9 12 2 2 4-4"/></svg>`;

/**
 * @param {unknown} s
 * @returns {string}
 */
function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

/** @param {number} n */
function pad2(n) { return n < 10 ? `0${n}` : `${n}`; }

/** @param {number} ms */
function formatTimeShort(ms) {
  if (!Number.isFinite(ms)) return '';
  const d = new Date(ms);
  const now = new Date();
  const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const targetStart = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const diffDays = Math.round((targetStart - todayStart) / 86_400_000);
  const hhmm = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  if (diffDays === 0) return `今天 ${hhmm}`;
  if (diffDays === 1) return `明天 ${hhmm}`;
  if (diffDays === -1) return `昨天 ${hhmm}`;
  return `${d.getMonth() + 1}/${d.getDate()} ${hhmm}`;
}

/**
 * @param {'scheduled'|'conditional'} kind
 * @param {string} rawText
 * @param {'once'|'hourly'|'daily'|'weekly'|'cron'} [repeatHint]
 */
function parseAutoSchedule(kind, rawText, repeatHint) {
  const txt = String(rawText || '').trim();
  const now = Date.now();
  if (kind === 'conditional') {
    return {
      kind: 'conditional',
      probeParam: txt || 'true',
      intervalMs: 15 * 60 * 1000,
    };
  }
  if (repeatHint === 'cron') {
    return { kind: 'scheduled', cron: txt || '0 9 * * *', repeat: null };
  }
  const inferRepeat = () => {
    if (txt.includes('每天')) return 'daily';
    if (txt.includes('每小时')) return 'hourly';
    if (txt.includes('每周')) return 'weekly';
    if (repeatHint && repeatHint !== 'once') return repeatHint;
    return null;
  };
  const secMatch = txt.match(/(\d+)\s*秒/);
  if (secMatch) {
    return { kind: 'scheduled', triggerAt: now + Math.max(1, Number(secMatch[1])) * 1000, repeat: inferRepeat() };
  }
  const minMatch = txt.match(/(\d+)\s*分/);
  if (minMatch) {
    return { kind: 'scheduled', triggerAt: now + Math.max(1, Number(minMatch[1])) * 60_000, repeat: inferRepeat() };
  }
  const hhmmMatch = txt.match(/(\d{1,2}):(\d{2})/);
  if (hhmmMatch) {
    const h = Math.min(23, Math.max(0, Number(hhmmMatch[1])));
    const m = Math.min(59, Math.max(0, Number(hhmmMatch[2])));
    const d = new Date();
    d.setHours(h, m, 0, 0);
    if (d.getTime() <= now) d.setDate(d.getDate() + 1);
    return { kind: 'scheduled', triggerAt: d.getTime(), repeat: inferRepeat() };
  }
  return { kind: 'scheduled', triggerAt: now + 3_600_000, repeat: inferRepeat() };
}

/** @param {any} task */
function formatAutoWhenInput(task) {
  if (!task) return '每天 09:00';
  if (task.kind === 'conditional') {
    return (task.triggerSpec && task.triggerSpec.probeParam) || 'git-tip:main';
  }
  const spec = task.triggerSpec || {};
  if (spec.cron) return spec.cron;
  const at = Number.isFinite(task.nextTriggerAt) ? task.nextTriggerAt : spec.triggerAt;
  const prefix = spec.repeat === 'daily' ? '每天 ' : (spec.repeat === 'hourly' ? '每小时 ' : (spec.repeat === 'weekly' ? '每周 ' : ''));
  if (Number.isFinite(at)) {
    const d = new Date(at);
    return `${prefix}${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  }
  return '每天 09:00';
}

/** @param {string} txt */
function detectRepeatFromText(txt) {
  if (txt.includes('每天')) return 'daily';
  if (txt.includes('每小时')) return 'hourly';
  if (txt.includes('每周')) return 'weekly';
  return 'once';
}

/** @param {string} txt @param {'once'|'hourly'|'daily'|'weekly'|'cron'} repeat */
function applyRepeatPrefix(txt, repeat) {
  const clean = String(txt || '').trim();
  if (repeat === 'cron') {
    return clean.split(/\s+/).length === 5 ? clean : '0 9 * * *';
  }
  const stripped = clean.replace(/^(每天|每小时|每周)\s*/, '').trim() || '09:00';
  const base = stripped.split(/\s+/).length === 5 ? '09:00' : stripped;
  if (repeat === 'daily') return `每天 ${base}`;
  if (repeat === 'hourly') return `每小时 ${base}`;
  if (repeat === 'weekly') return `每周 ${base}`;
  return base;
}

/** 内联描边图标（禁 innerHTML 面：组件契约 R5 —— 写 DOM 走 DOM 构建器）。 */
function svgIcon(/** @type {string[]} */ ds) {
  const NS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(NS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('focusable', 'false');
  for (const d of ds) {
    const p = document.createElementNS(NS, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
  }
  return svg;
}

/**
 * 挂载独立「自动任务」面板（无待办页签，桌面与手机共用）。
 * @param {HTMLElement} container
 * @param {{ isMobile?: boolean, showHeader?: boolean, onCountChange?: (runningCount: number, totalCount: number) => void, onClose?: () => void }} [opts]
 */
export function mountAutoTaskPanel(container, { isMobile = false, showHeader = true, onCountChange = undefined, onClose = undefined } = {}) {
  if (!container) return { destroy() {}, openCreate() {}, setMobile() {} };

  /** @type {{ mode: 'create'|'edit', id?: string, content: string, kind: 'scheduled'|'conditional', whenText: string, repeat: 'once'|'hourly'|'daily'|'weekly'|'cron' } | null} */
  let autoForm = null;
  /** @type {{ ok: boolean, nextTriggers?: number[], error?: string, cron?: string } | null} */
  let cronPreview = null;
  let cronPreviewTimer = null;
  let mobileMode = !!isMobile;
  /** @type {'all'|'auto'|'daemon'} */
  let activeTab = 'all';
  /** @type {string|null} */
  let logDaemonId = null;

  function requestCronPreview(expr) {
    const clean = String(expr || '').trim();
    if (!clean) {
      cronPreview = null;
      return;
    }
    let tz = '';
    try { tz = Intl.DateTimeFormat().resolvedOptions().timeZone || ''; } catch {}
    todoStore.previewEventTask({ originalInput: clean, cron: clean, timeZone: tz });
  }

  // ── 四角悬浮 chrome（「corner-chrome」标准 v1 的第一实例；几何见
  //    css/cornerChrome.css，标准正文见 vault 文档）──────────────────────────
  // 为什么挂在**面根**而不是滚动流里：改前那颗「新建」是 position: fixed 的视口
  // 角标（css/todo-v2.css:390 旧行），面是 360px 顶栏下拉时它就脱面飘到视口右下
  // 角、压在主输入条上（标准 §5 取证表，本批实测读数见批报告）。标准 §3.1 要求
  // 角件的包含块**恒等于它服务的面** ⇒ 角件成为面根的绝对定位子件。
  const surface = container.parentElement instanceof HTMLElement ? container.parentElement : null;
  if (surface) markCornerSurface(surface);
  /** @type {HTMLButtonElement|null} */
  let closeCorner = null;
  /** @type {HTMLButtonElement|null} */
  let createCorner = null;

  /** 角槽占用律（标准 §3.2）：左上 = 面的退出（手机层同一角槽已由页面壳返回钮
   *  占用 ⇒ 不叠第二颗）；右下 = 主操作（新建）。空槽不造钮。 */
  function syncCornerChrome() {
    if (!surface) return;
    const mobile = !!mobileMode;
    if (!mobile && !closeCorner && typeof onClose === 'function') {
      closeCorner = document.createElement('button');
      closeCorner.type = 'button';
      closeCorner.className = 'g2-fab ui-close-btn nf-glass cc-corner cc-corner--tl auto-task-close';
      closeCorner.title = '关闭';
      closeCorner.setAttribute('aria-label', '关闭自动任务');
      closeCorner.appendChild(svgIcon(['M18 6 6 18', 'm6 6 12 12']));
      closeCorner.addEventListener('click', (e) => { e.stopPropagation(); onClose(); });
      surface.appendChild(closeCorner);
    } else if (mobile && closeCorner) {
      closeCorner.remove();
      closeCorner = null;
    }
    if (!createCorner) {
      createCorner = createFab({
        label: '新建自动任务',
        className: 'auto-task-fab cc-corner cc-corner--br',
        onClick: openCreate,
      });
    }
    // 表单在场时主操作角件退场（旧口径同：改前 `if (!autoForm)` 才挂加号）。
    createCorner.hidden = !!autoForm;
    if (createCorner.parentElement !== surface) surface.appendChild(createCorner);
  }

  /** 尾让位同步（标准 §4.3：值只有一个来源 = 实测）。 */
  let measuring = false;
  function syncClearance() {
    if (!surface || measuring) return;
    measuring = true;
    try { syncCornerClearance(surface, container.querySelector('.v2-auto-scroll')); } finally { measuring = false; }
  }
  window.addEventListener('resize', syncClearance);
  // 面板开合是 display 切换：挂载首帧量到 0×0（净空 = 0），开面板时尺寸才成立。
  // 让实测跟着面的真实尺寸走（与 canvas 同一条纪律：值只能来自当场的几何）。
  const ccObserver = surface && typeof ResizeObserver === 'function' ? new ResizeObserver(() => syncClearance()) : null;
  ccObserver?.observe(surface);

  todoStore.init();

  /** @param {string} [output] */
  function lastOutputLine(output) {
    const lines = String(output || '').split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
    if (lines.length === 0) return '';
    const last = lines[lines.length - 1];
    return last.length > 68 ? `${last.slice(0, 65)}...` : last;
  }

  function renderDaemonRow(/** @type {any} */ d) {
    const st = normalizeDaemonStatus(d.status);
    const isRunning = st === 'running';
    const isStarting = st === 'starting';
    const isCrashed = st === 'crashed';
    const dotCls = isRunning ? 'is-running' : (isStarting ? 'is-starting' : (isCrashed ? 'is-crashed' : 'is-stopped'));
    const pillCls = isRunning ? 'v2-pill-daemon-run' : (isStarting ? 'v2-pill-sched' : (isCrashed ? 'v2-pill-daemon-err' : 'v2-pill-paused'));
    const exitHint = isCrashed && d.exitCode != null ? ` (${d.exitCode})` : '';
    const pillLabel = isRunning ? '运行中' : (isStarting ? '启动中' : (isCrashed ? `异常退出${exitHint}` : '已停止'));
    const portHtml = d.port && d.portOpen
      ? `<a class="v2-port-link" href="http://localhost:${esc(d.port)}" target="_blank" rel="noopener noreferrer">localhost:${esc(d.port)} ↗</a>`
      : '';
    const cmdHtml = d.command ? `<code class="v2-cmd-code">${esc(d.command)}</code>` : '';
    const recent = lastOutputLine(d.recentOutput);
    const autoText = `自启动：${d.autoStart ? '已开启' : '关闭'}`;
    const lastLine = recent ? `${autoText} · 最近输出：${recent}` : autoText;

    const primaryAction = (isRunning || isStarting)
      ? `<button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab" data-daemon-act="stop" data-id="${esc(d.id)}" title="停止" aria-label="停止">${ICON_STOP}</button>`
      : `<button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab" data-daemon-act="start" data-id="${esc(d.id)}" title="启动" aria-label="启动">${ICON_PLAY}</button>`;
    const configBtn = d.hasConfigPanel
      ? `<button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab" data-daemon-act="config" data-id="${esc(d.id)}" title="配置" aria-label="配置">${ICON_SLIDERS}</button>`
      : '';
    const deleteBtn = (!isRunning && !isStarting)
      ? `<button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab v2-btn-danger" data-daemon-act="delete" data-id="${esc(d.id)}" title="删除" aria-label="删除">${ICON_TRASH}</button>`
      : '';

    return `
      <div class="v2-row v2-daemon-row" data-daemon-id="${esc(d.id)}">
        <div class="v2-main">
          <div class="v2-title-line">
            <span class="v2-daemon-dot ${dotCls}"></span>
            <span class="v2-title">${esc(d.name || d.id)}</span>
            <span class="v2-pill ${pillCls}">${esc(pillLabel)}</span>
            ${portHtml}
          </div>
          ${cmdHtml ? `<div class="v2-meta">${cmdHtml}</div>` : ''}
          <div class="v2-last-res">${esc(lastLine)}</div>
        </div>
        <div class="v2-row-controls">
          ${toggleHTML({ on: !!d.autoStart, label: '自启动', attrs: `data-daemon-act="autostart" data-id="${esc(d.id)}"` })}
          <div class="ds-btn-row ds-btn-row--icon">
            ${primaryAction}
            <button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab" data-daemon-act="restart" data-id="${esc(d.id)}" title="重启" aria-label="重启">${ICON_RESTART}</button>
            <button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab" data-daemon-act="log" data-id="${esc(d.id)}" title="日志" aria-label="日志">${ICON_LOG}</button>
            ${configBtn}
            ${deleteBtn}
          </div>
        </div>
      </div>
    `;
  }

  function renderAutoRow(/** @type {any} */ t) {
    const isRunning = t.status === 'running';
    const isFailed = t.status === 'failed';
    const isEvent = t.kind === 'conditional' || t.kind === 'heartbeat';
    const pillCls = isFailed
      ? 'v2-pill-failed'
      : (!isRunning ? 'v2-pill-paused' : (isEvent ? 'v2-pill-event' : 'v2-pill-sched'));
    const pillLabel = isFailed
      ? `${isEvent ? '事件' : '定时'} · 失败`
      : (!isRunning ? `${isEvent ? '事件' : '定时'} · 已暂停` : (isEvent ? '事件' : '定时'));
    const cronExpr = t.triggerSpec && t.triggerSpec.cron ? String(t.triggerSpec.cron).trim() : '';
    const repeatBadge = cronExpr
      ? `cron ${cronExpr}`
      : (t.triggerSpec && t.triggerSpec.repeat === 'daily'
        ? '每天'
        : (t.triggerSpec && t.triggerSpec.repeat === 'hourly'
          ? '每小时'
          : (t.triggerSpec && t.triggerSpec.repeat === 'weekly' ? '每周' : '')));
    const nextText = isFailed
      ? '已失败（需手动清除）'
      : (!isRunning
        ? '暂停中'
        : (Number.isFinite(t.nextTriggerAt) ? formatTimeShort(t.nextTriggerAt) : '已完成'));
    const lastAt = Number.isFinite(t.lastFiredAt) ? formatTimeShort(t.lastFiredAt) : '';
    const lastSummary = isFailed
      ? (t.lastError || t.lastResultSummary || '执行失败')
      : (t.lastResultSummary || (t.lastFiredAt ? '已转发至 Bot 会话' : '尚未触发'));
    const lastLine = lastAt ? `上次（${lastAt}）：${lastSummary}` : `上次：${lastSummary}`;
    return `
      <div class="v2-row ${isFailed ? 'v2-row-failed' : ''}" data-event-id="${esc(t.id)}">
        <div class="v2-main">
          <div class="v2-title">${esc(t.title || t.content)}</div>
          <div class="v2-meta">
            <span class="v2-pill ${pillCls}">${esc(pillLabel)}</span>
            ${repeatBadge ? `<span class="v2-pill v2-pill-paused">${esc(repeatBadge)}</span>` : ''}
            <span>下次：${esc(nextText)}</span>
          </div>
          <div class="v2-last-res">${esc(lastLine)}</div>
        </div>
        <div class="v2-row-controls">
          ${toggleHTML({ on: isRunning, label: '开关', attrs: `data-auto="toggle" data-id="${esc(t.id)}"` })}
          <div class="ds-btn-row ds-btn-row--icon">
            <button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab" data-auto="fire" data-id="${esc(t.id)}" title="立即触发" aria-label="立即转发一次">${ICON_ZAP}</button>
            <button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab" data-auto="edit" data-id="${esc(t.id)}" title="编辑" aria-label="编辑">${ICON_EDIT}</button>
            <button type="button" class="ds-btn-row__item ds-btn-row__item--icon g2-fab v2-btn-danger" data-auto="delete" data-id="${esc(t.id)}" title="删除" aria-label="删除">${ICON_TRASH}</button>
          </div>
        </div>
      </div>
    `;
  }

  function renderLogModal(/** @type {any[]} */ daemons) {
    if (!logDaemonId) return '';
    const d = daemons.find((x) => x.id === logDaemonId);
    if (!d) return '';
    const st = normalizeDaemonStatus(d.status);
    const pillLabel = st === 'running' ? '运行中' : (st === 'starting' ? '启动中' : (st === 'crashed' ? '异常退出' : '已停止'));
    const output = String(d.recentOutput || '').trim();
    return `
      <div class="v2-log-backdrop" data-daemon-act="close-log">
        <div class="v2-log-dialog" role="dialog" aria-modal="true" aria-label="进程日志">
          <div class="v2-log-head">
            <button type="button" class="v2-ico-btn g2-fab ui-close-btn nf-glass" data-daemon-act="close-log" title="关闭日志" aria-label="关闭日志">${ICON_CLOSE}</button>
            <div class="v2-log-title-wrap">
              <span class="v2-log-title">${esc(d.name || d.id)}</span>
              <span class="v2-pill v2-pill-paused">${esc(pillLabel)}</span>
            </div>
          </div>
          ${d.command ? `<div class="v2-log-cmd"><code class="v2-cmd-code">${esc(d.command)}</code></div>` : ''}
          <pre class="v2-log-pre">${output ? esc(output) : '暂无输出'}</pre>
        </div>
      </div>
    `;
  }

  function render() {
    const activeEl = document.activeElement;
    const activeId = activeEl && activeEl.id ? activeEl.id : null;
    const selStart = (activeEl instanceof HTMLInputElement || activeEl instanceof HTMLTextAreaElement) && typeof activeEl.selectionStart === 'number'
      ? activeEl.selectionStart
      : null;

    const eventTasks = todoStore.eventTasks();
    const daemons = getDaemons();
    const totalCount = eventTasks.length + daemons.length;
    const runningTasks = eventTasks.filter((t) => t.status === 'running').length;
    const runningDaemons = daemons.filter((d) => normalizeDaemonStatus(d.status) === 'running').length;
    if (typeof onCountChange === 'function') onCountChange(runningTasks + runningDaemons, totalCount);

    let bodyHtml = '';
    if (autoForm) {
      const isEdit = autoForm.mode === 'edit';
      const repeatChips = autoForm.kind === 'scheduled'
        ? `
          <div class="v2-chip-row v2-repeat-row">
            <button type="button" class="v2-chip ${autoForm.repeat === 'once' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="once">一次</button>
            <button type="button" class="v2-chip ${autoForm.repeat === 'hourly' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="hourly">每小时</button>
            <button type="button" class="v2-chip ${autoForm.repeat === 'daily' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="daily">每天</button>
            <button type="button" class="v2-chip ${autoForm.repeat === 'weekly' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="weekly">每周</button>
            <button type="button" class="v2-chip ${autoForm.repeat === 'cron' ? 'is-selected' : ''}" data-auto="repeat" data-repeat="cron">Cron</button>
          </div>
        `
        : '';
      const isCronMode = autoForm.kind === 'scheduled' && autoForm.repeat === 'cron';
      let cronPreviewHtml = '';
      if (isCronMode) {
        if (cronPreview && cronPreview.ok && Array.isArray(cronPreview.nextTriggers) && cronPreview.nextTriggers.length > 0) {
          const times = cronPreview.nextTriggers.slice(0, 3).map((ms) => formatTimeShort(ms)).join(' · ');
          cronPreviewHtml = `<div class="v2-cron-preview" data-auto="cron-preview">下次 ${cronPreview.nextTriggers.slice(0, 3).length} 次：${esc(times)}</div>`;
        } else if (cronPreview && !cronPreview.ok) {
          cronPreviewHtml = `<div class="v2-cron-preview is-error" data-auto="cron-preview">${esc(cronPreview.error || 'Cron 表达式无效（需 5 段：分 时 日 月 周）')}</div>`;
        } else {
          cronPreviewHtml = '<div class="v2-cron-preview" data-auto="cron-preview">格式：分 时 日 月 周（如 0 9 * * 1-5 或 */5 * * * *）</div>';
        }
      }
      const whenPlaceholder = autoForm.kind === 'conditional'
        ? '例如：git-tip:main 或 shell 条件'
        : (isCronMode ? '例如：0 9 * * 1-5 或 */5 * * * *' : '例如：每天 09:00 或 5秒后');
      bodyHtml = `
        <div class="v2-inline-form" data-auto="form">
          <div class="v2-form-title">${isEdit ? '编辑自动任务' : '新建自动任务'}</div>
          <div>
            <div class="v2-field-label">要它做什么</div>
            <textarea id="v2-auto-content" class="v2-textarea" placeholder="例如：每天 09:00 检查昨晚测试报告，整理失败项摘要并转发给我">${esc(autoForm.content)}</textarea>
          </div>
          <div>
            <div class="v2-field-label">什么时候</div>
            <div class="v2-chip-row" style="margin-bottom:8px;">
              <button type="button" class="v2-chip ${autoForm.kind === 'scheduled' ? 'is-selected' : ''}" data-auto="kind" data-kind="scheduled">定时触发</button>
              <button type="button" class="v2-chip ${autoForm.kind === 'conditional' ? 'is-selected' : ''}" data-auto="kind" data-kind="conditional">事件触发</button>
            </div>
            ${repeatChips}
            <input id="v2-auto-when" class="v2-input" type="text" placeholder="${whenPlaceholder}" value="${esc(autoForm.whenText)}" />
            ${cronPreviewHtml}
            <div class="v2-field-hint" style="margin-top:6px;">到点或事件满足时，自动转发给当前 Bot 执行并记录上次结果</div>
          </div>
          <div class="v2-form-foot">
            <button type="button" class="v2-btn-ghost ui-btn ui-btn-secondary" data-auto="cancel">取消</button>
            <button type="button" class="v2-btn-primary ui-btn ui-btn-primary" data-auto="save">保存任务</button>
          </div>
        </div>
      `;
    } else {
      const showDaemons = activeTab === 'all' || activeTab === 'daemon';
      const showAuto = activeTab === 'all' || activeTab === 'auto';
      const daemonEmpty = daemons.length === 0;
      const autoEmpty = eventTasks.length === 0;

      if ((activeTab === 'all' && daemonEmpty && autoEmpty) || (activeTab === 'daemon' && daemonEmpty) || (activeTab === 'auto' && autoEmpty)) {
        const emptyTitle = activeTab === 'daemon' ? '暂无常驻进程' : '暂无自动任务';
        const emptySub = activeTab === 'daemon'
          ? '可在工作区配置文件中添加常驻服务进程'
          : '点击右下角「+」创建定时或事件触发任务，到点将自动转发给当前 Bot';
        bodyHtml = `
          <div class="v2-empty-card">
            ${ICON_EMPTY}
            <div class="v2-empty-title">${emptyTitle}</div>
            <div class="v2-empty-sub">${emptySub}</div>
          </div>
        `;
      } else {
        const sections = [];
        if (showDaemons && !daemonEmpty) {
          sections.push(`
            <div class="v2-sec-block">
              <div class="v2-sec-label"><span>常驻进程</span><span>${daemons.length}</span></div>
              <div class="v2-card-group">${daemons.map(renderDaemonRow).join('')}</div>
            </div>
          `);
        }
        if (showAuto && eventTasks.length > 0) {
          sections.push(`
            <div class="v2-sec-block">
              <div class="v2-sec-label"><span>定时与事件触发</span><span>${eventTasks.length}</span></div>
              <div class="v2-card-group">${eventTasks.map(renderAutoRow).join('')}</div>
            </div>
          `);
        }
        bodyHtml = sections.join('');
      }
    }

    const filterBarHtml = !autoForm
      ? `
        <div class="v2-seg-wrap">
          <div class="ds-btn-row ds-btn-row--text v2-seg-bar" role="tablist" aria-label="自动任务分类">
            <button type="button" role="tab" aria-selected="${activeTab === 'all'}" class="ds-btn-row__item ${activeTab === 'all' ? 'is-selected' : ''}" data-auto="tab" data-tab="all">全部 (${totalCount})</button>
            <button type="button" role="tab" aria-selected="${activeTab === 'auto'}" class="ds-btn-row__item ${activeTab === 'auto' ? 'is-selected' : ''}" data-auto="tab" data-tab="auto">定时与触发 (${eventTasks.length})</button>
            <button type="button" role="tab" aria-selected="${activeTab === 'daemon'}" class="ds-btn-row__item ${activeTab === 'daemon' ? 'is-selected' : ''}" data-auto="tab" data-tab="daemon">常驻进程 (${daemons.length})</button>
          </div>
        </div>
      `
      : '';

    const headerHtml = showHeader
      ? `
        <div class="v2-header v2-auto-header">
          <div class="v2-title-row">
            <div class="v2-title-left">
              <h2 class="v2-h2">自动任务</h2>
              <span class="v2-count-pill">${totalCount}</span>
            </div>
          </div>
          ${filterBarHtml}
        </div>
      `
      : filterBarHtml;

    setHtmlTree(container, `
      <div class="v2-shell v2-auto-shell${mobileMode ? ' is-mobile' : ''}">
        ${headerHtml}
        <div class="v2-scroll v2-auto-scroll">
          ${bodyHtml}
        </div>
        ${renderLogModal(daemons)}
      </div>
    `);
    syncCornerChrome();
    syncClearance();

    const contentInput = container.querySelector('#v2-auto-content');
    const whenInput = container.querySelector('#v2-auto-when');
    if (contentInput) bindImeGuard(contentInput);
    if (whenInput) bindImeGuard(whenInput);

    if (activeId) {
      const nextFocus = container.querySelector(`#${activeId}`);
      if (nextFocus instanceof HTMLElement) {
        nextFocus.focus();
        if (selStart != null && (nextFocus instanceof HTMLInputElement || nextFocus instanceof HTMLTextAreaElement)) {
          try { nextFocus.setSelectionRange(selStart, selStart); } catch {}
        }
      }
    }
  }

  /** @param {Event} e */
  function onInput(e) {
    const t = e.target;
    if (!(t instanceof HTMLInputElement || t instanceof HTMLTextAreaElement) || !autoForm) return;
    if (t.id === 'v2-auto-content') autoForm.content = t.value;
    else if (t.id === 'v2-auto-when') {
      autoForm.whenText = t.value;
      if (autoForm.kind === 'scheduled') {
        if (autoForm.repeat === 'cron') {
          if (cronPreviewTimer) clearTimeout(cronPreviewTimer);
          cronPreviewTimer = setTimeout(() => requestCronPreview(autoForm ? autoForm.whenText : ''), 150);
        } else {
          autoForm.repeat = detectRepeatFromText(t.value);
        }
      }
    }
  }

  /** @param {KeyboardEvent} e */
  function onKeyDown(e) {
    const target = e.target instanceof Element ? e.target : null;
    if (target && isImeComposing(e, target)) return;
    if (e.key === 'Escape') {
      if (logDaemonId) {
        e.preventDefault();
        logDaemonId = null;
        render();
        return;
      }
      if (autoForm) {
        e.preventDefault();
        autoForm = null;
        render();
      }
    }
  }

  function openCreate() {
    autoForm = { mode: 'create', content: '', kind: 'scheduled', whenText: '每天 09:00', repeat: 'daily' };
    render();
    const ta = container.querySelector('#v2-auto-content');
    if (ta instanceof HTMLElement) ta.focus();
  }

  /** @param {MouseEvent} e */
  function onClick(e) {
    const target = e.target instanceof Element ? e.target : null;
    if (!target) return;

    const daemonBtn = target.closest('[data-daemon-act]');
    if (daemonBtn) {
      const act = daemonBtn.getAttribute('data-daemon-act');
      const id = daemonBtn.getAttribute('data-id');
      if (act === 'close-log') {
        if (daemonBtn.classList.contains('v2-log-backdrop') && target !== daemonBtn) return;
        logDaemonId = null;
        render();
        return;
      }
      if (!id) return;
      if (act === 'autostart') {
        toggleDaemonAutoStart(id);
        return;
      }
      if (act === 'start' || act === 'stop' || act === 'restart') {
        runDaemonAction(id, act);
        return;
      }
      if (act === 'log') {
        logDaemonId = id;
        refreshDaemons();
        render();
        return;
      }
      if (act === 'config') {
        openDaemonConfig(id, daemonBtn);
        return;
      }
      if (act === 'delete') {
        removeDaemon(id);
        return;
      }
    }

    const btn = target.closest('[data-auto]');
    if (!btn) return;
    const act = btn.getAttribute('data-auto');
    const id = btn.getAttribute('data-id');

    if (act === 'tab') {
      const nextTab = btn.getAttribute('data-tab');
      if (nextTab === 'all' || nextTab === 'auto' || nextTab === 'daemon') {
        activeTab = nextTab;
        render();
      }
      return;
    }
    if (act === 'new') {
      openCreate();
      return;
    }
    if (act === 'kind' && autoForm) {
      autoForm.kind = btn.getAttribute('data-kind') === 'conditional' ? 'conditional' : 'scheduled';
      if (autoForm.kind === 'conditional' && (autoForm.whenText === '每天 09:00' || autoForm.whenText === '09:00')) {
        autoForm.whenText = 'git-tip:main';
      } else if (autoForm.kind === 'scheduled' && autoForm.whenText === 'git-tip:main') {
        autoForm.whenText = applyRepeatPrefix('09:00', autoForm.repeat);
      }
      render();
      return;
    }
    if (act === 'repeat' && autoForm) {
      const rep = btn.getAttribute('data-repeat');
      if (rep === 'once' || rep === 'hourly' || rep === 'daily' || rep === 'weekly' || rep === 'cron') {
        autoForm.repeat = rep;
        autoForm.whenText = applyRepeatPrefix(autoForm.whenText, rep);
        if (rep === 'cron') requestCronPreview(autoForm.whenText);
        else cronPreview = null;
        render();
      }
      return;
    }
    if (act === 'cancel') {
      autoForm = null;
      cronPreview = null;
      render();
      return;
    }
    if (act === 'save' && autoForm) {
      const contentEl = container.querySelector('#v2-auto-content');
      const whenEl = container.querySelector('#v2-auto-when');
      const content = (contentEl instanceof HTMLTextAreaElement ? contentEl.value : autoForm.content).trim();
      const whenText = (whenEl instanceof HTMLInputElement ? whenEl.value : autoForm.whenText).trim();
      if (!content) return;
      if (autoForm.kind === 'scheduled' && autoForm.repeat === 'cron') {
        const parts = whenText.split(/\s+/).filter(Boolean);
        if (parts.length !== 5) {
          cronPreview = { ok: false, error: 'Cron 表达式需为 5 段（分 时 日 月 周）' };
          render();
          return;
        }
      }
      const parsed = parseAutoSchedule(autoForm.kind, whenText, autoForm.repeat);
      if (autoForm.mode === 'edit' && autoForm.id) {
        todoStore.updateEventTask(autoForm.id, { content, title: content.split('\n')[0].slice(0, 48), ...parsed });
      } else {
        todoStore.createEventTask({ content, title: content.split('\n')[0].slice(0, 48), ...parsed });
      }
      autoForm = null;
      cronPreview = null;
      render();
      return;
    }
    if (act === 'toggle' && id) {
      todoStore.toggleEventTask(id);
      return;
    }
    if (act === 'fire' && id) {
      todoStore.fireEventTaskNow(id);
      return;
    }
    if (act === 'edit' && id) {
      const task = todoStore.eventTasks().find((x) => x.id === id);
      if (!task) return;
      const whenText = formatAutoWhenInput(task);
      const hasCron = !!(task.triggerSpec && task.triggerSpec.cron);
      autoForm = {
        mode: 'edit',
        id: task.id,
        content: task.content || task.title || '',
        kind: task.kind === 'conditional' ? 'conditional' : 'scheduled',
        whenText,
        repeat: hasCron ? 'cron' : detectRepeatFromText(whenText),
      };
      if (hasCron) requestCronPreview(whenText);
      else cronPreview = null;
      render();
      return;
    }
    if (act === 'delete' && id) {
      todoStore.deleteEventTask(id);
    }
  }

  container.addEventListener('click', onClick);
  container.addEventListener('input', onInput);
  container.addEventListener('keydown', onKeyDown);
  const unsub = todoStore.subscribe(() => render());
  const unsubPreview = todoStore.subscribePreview((msg) => {
    if (!autoForm || autoForm.repeat !== 'cron') return;
    cronPreview = msg;
    render();
  });
  const unsubDaemons = subscribeDaemons(() => render());
  refreshDaemons();
  const pollTimer = setInterval(() => {
    if (document.visibilityState !== 'hidden' && container.isConnected) {
      refreshDaemons();
    }
  }, 5000);
  render();

  return {
    openCreate,
    /** @param {boolean} val */
    setMobile(val) {
      if (mobileMode !== !!val) {
        mobileMode = !!val;
        render();
      }
    },
    destroy() {
      clearInterval(pollTimer);
      if (cronPreviewTimer) clearTimeout(cronPreviewTimer);
      unsub();
      unsubPreview();
      unsubDaemons();
      container.removeEventListener('click', onClick);
      container.removeEventListener('input', onInput);
      container.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('resize', syncClearance);
      ccObserver?.disconnect();
      // 角件挂在面根（不在本组件容器内）⇒ 随挂载生命周期自行退场，不留孤儿钮。
      closeCorner?.remove();
      createCorner?.remove();
      closeCorner = null;
      createCorner = null;
    },
  };
}
