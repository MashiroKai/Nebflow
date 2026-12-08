// bgAgentInfoHeader.js — 智能体对话窗口的**可折叠信息头**（后台智能体面板与对话窗口
// 信息补全批 P1，2026-12-05 作者令「智能体对话窗口，也缺少了比如说插件，任务，等细节」）。
//
// == 承载面 ==
// 挂在 bgAgentPopup 弹窗头与聊天体之间（与 bgAgentWorkStrip 的「会话在做什么」条同一
// 插入位，本条件在其前）。**对话内容区零触碰**：本模块只读会话级元数据，不读消息流、
// 不参与渲染消息。收起态 = 一行摘要；点开 = 五段（项目 / 任务 / 插件 / 产物 / 状态）。
//
// == 数据面：零新协议、零第二状态机 ==
//   · 状态**唯一判定点**在引擎：`GET /api/delegates/:id/card`（DelegateCard.readingOf）。
//     本模块只做文案映射（`statusLabel` 复用 chat/delegateRefCard.js 的同一条映射，
//     不另起词表），并原样展示 `statusSource`（这条读数出自哪个权威面）——前端**绝不**
//     推导状态、绝不在缺字段时猜。
//   · 插件挂载 = `GET /api/plugins/available?session=<sid>` 每条 `mounted` 位（引擎侧
//     SessionPluginMounts.availableEntries 单点：受信 ∧ 派发许可内 ∧ 挂载态）。400 =
//     动态加载总闸关 ⇒ 如实写「未提供」，不当成「零挂载」。
//   · 记录缺失（非 delegate 域会话 / 记录已清理）= 404 ⇒ 各段如实「未提供」，整条仍在
//     （插件段对任何会话都可读，不因记录缺席而消失）。
//
// == 失效与降级 ==
//   · 网络/非 JSON ⇒ 段内「暂时读不到」（不崩、不留空壳）。
//   · 卡片每次展开现读（状态是活的，快照会撒谎）；插件名单每次展开现读（挂载是会话内
//     单调增长的事实，缓存只会漏）。
//
// == 样式纪律 ==
// 颜色/间距/字号全走 `--ds-*` / `--color-frame-*` 现役 token（与 bgAgentWorkStrip 同族
// 自注入 style 块，不改任何全局样式表）；文本一律 textContent（组件契约 R5）。

import { t } from './i18n.js';
import { authHeaders } from './flowHelpers.js';
import { formatFooterTime } from './timeFormat.js';
import { fetchDelegateCard, statusLabel } from './chat/delegateRefCard.js';

const CSS_ID = 'bgagent-info-header-css';

/** 折叠箭头：DOM 构建器（不写裸 innerHTML——组件契约 R5）。 */
function chevronSvg() {
  const NS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(NS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  const path = document.createElementNS(NS, 'path');
  path.setAttribute('d', 'm6 9 6 6 6-6');
  svg.appendChild(path);
  return svg;
}

const CSS = `<style id="${CSS_ID}">
/* 会话信息头：弹窗头下、聊天体上的可折叠条（与 .bgws 同族版式，零新设计词）。 */
.bgaih {
  border-bottom: 1px solid var(--glass-border);
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
  font: 400 var(--ds-fs-meta) -apple-system, BlinkMacSystemFont, sans-serif;
  color: var(--color-text-muted);
}
.bgaih-toggle {
  display: flex;
  align-items: center;
  gap: var(--ds-space-1h);
  width: 100%;
  min-width: 0;
  padding: var(--ds-space-1h) var(--ds-space-4);
  border: 0;
  background: transparent;
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
}
.bgaih-toggle:hover { background: var(--color-frame-hover); }
.bgaih-toggle:focus-visible {
  outline: var(--nf-focus-ring-w) solid var(--nf-focus-ring);
  outline-offset: calc(var(--nf-focus-ring-w) * -1);
}
.bgaih-chip {
  flex-shrink: 0;
  font-weight: 500;
  color: var(--color-frame-text-dim, var(--color-text-muted));
}
.bgaih-sum {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--ds-font-mono);
  font-variant-numeric: tabular-nums;
  color: var(--color-frame-text-muted, var(--color-text-muted));
}
.bgaih-chev {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  color: var(--color-frame-text-muted);
  transition: transform 120ms ease;
}
.bgaih-chev svg { width: 12px; height: 12px; }
.bgaih[data-open="1"] .bgaih-chev { transform: rotate(180deg); }
.bgaih-body {
  display: flex;
  flex-direction: column;
  gap: var(--ds-space-1);
  padding: 0 var(--ds-space-4) var(--ds-space-2);
  max-height: 40vh;
  overflow-y: auto;
  overscroll-behavior: contain;
}
/* hidden 属性守卫（2026-12-08 作者报障「下拉的框只能点开不能关闭」）：本块给
   .bgaih-body 声明了 author 级 display:flex，会压过 UA 样式表的
   [hidden]{display:none}（作者 origin 恒胜 UA origin，与特异性无关）——收起态
   body.hidden=true 实际不隐藏，信息体恒展开、再点只转箭头关不上。与
   bgAgentPopup.js 摘要条 .bgagent-strip-sec[hidden] 同款坑同款修（修订批先例）。 */
.bgaih-body[hidden] { display: none; }
.bgaih-row {
  display: flex;
  align-items: baseline;
  gap: var(--ds-space-1h);
  min-width: 0;
}
.bgaih-label {
  flex-shrink: 0;
  width: 4.5em;
  font-weight: 500;
  color: var(--color-frame-text-dim, var(--color-text-muted));
}
.bgaih-value {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--ds-font-mono);
  font-variant-numeric: tabular-nums;
}
.bgaih-value-plain { font-family: inherit; }
.bgaih-missing { color: var(--ds-text-dim); font-style: normal; }
.bgaih-warn { color: var(--status-warn-icon); }
.bgaih-sec { display: flex; flex-direction: column; gap: var(--ds-space-half); }
</style>`;

function ensureCss() {
  if (document.getElementById(CSS_ID)) return;
  document.head.insertAdjacentHTML('beforeend', CSS);
}

/** 一行「标签 · 值」；值缺席 ⇒ 显式「未提供」/给定缺省词（不猜、不留空）。 */
function row(label, value, opts = {}) {
  const line = document.createElement('div');
  line.className = 'bgaih-row';
  const lab = document.createElement('span');
  lab.className = 'bgaih-label';
  lab.textContent = label;
  const val = document.createElement('span');
  val.className = 'bgaih-value' + (opts.plain ? ' bgaih-value-plain' : '')
    + (!value && opts.missing ? ' bgaih-missing' : '')
    + (opts.warn ? ' bgaih-warn' : '');
  const text = value || opts.missing || t('aih.notProvided');
  val.textContent = text;
  val.title = text;
  line.append(lab, val);
  return line;
}

function section(titleKey) {
  const sec = document.createElement('div');
  sec.className = 'bgaih-sec';
  const head = document.createElement('div');
  head.className = 'bgaih-row';
  const lab = document.createElement('span');
  lab.className = 'bgaih-label';
  lab.textContent = t(titleKey);
  head.appendChild(lab);
  sec.appendChild(head);
  // 段内条目缩进到标签槽右侧（同一行盒纪律：section 行本身不承载值）。
  const body = document.createElement('div');
  body.className = 'bgaih-sec';
  body.style.paddingLeft = 'calc(4.5em + var(--ds-space-1h))';
  sec.appendChild(body);
  return { sec, body };
}

/**
 * 标题清洗兜底（弹窗五项问题批 ⑤）：剥离行首 markdown 结构符号与加粗/斜体星号，
 * 供信息头标题/brief 首行与摘要条收起行复用（既有存量记录也干净）。
 * @param {string} raw
 * @returns {string}
 */
export function cleanHeading(raw) {
  if (raw == null) return '';
  let s = String(raw).trim();
  let prev = '';
  while (s !== prev) {
    prev = s;
    s = s
      .replace(/^(?:>\s*|#{1,6}\s+|[-*+]\s+|\d+[.)]\s+)/, '')
      .replace(/^["'「《【]+/, '')
      .replace(/["'」》】]+$/, '')
      .trim();
  }
  return s
    .replace(/\*+/g, '')
    .replace(/(^|[^\w])_+|_+([^\w]|$)/g, '$1$2')
    .replace(/\s+/g, ' ')
    .trim();
}

/** 卡片读数 → 收起态摘要（只拼**已有**的字段；一个都没有 ⇒ 显式「未提供」）。 */
function summaryOf(card) {
  const parts = [];
  if (card && card.project) parts.push(String(card.project));
  if (card && card.taskNo) parts.push('#' + String(card.taskNo));
  if (card && card.status) parts.push(statusLabel(card.status));
  return parts.join(' · ');
}

/**
 * 挂载信息头。
 * @param {string} nodeSessionId 弹窗会话 id
 * @param {HTMLElement} host 挂载父元素（桌面 = 弹窗 modal；手机 = ⋯ 详情面板体）
 * @param {HTMLElement | null} anchor 插入锚点（信息头插到它之前）
 * @param {{ compact?: boolean }} [opts] compact=true 用于手机 ⋯ 详情层（隐藏空插件段/判定来源行，产物合并单行，任务单行）
 */
export function mountAgentInfoHeader(nodeSessionId, host, anchor, opts = {}) {
  unmountAgentInfoHeader();
  if (!nodeSessionId || !host) return;
  const compact = !!(opts && opts.compact);
  ensureCss();
  const root = document.createElement('div');
  root.className = 'bgaih';
  root.dataset.agentInfoHeader = nodeSessionId;
  root.setAttribute('aria-label', t('aih.aria'));

  const toggle = document.createElement('button');
  toggle.type = 'button';
  toggle.className = 'bgaih-toggle';
  toggle.setAttribute('aria-expanded', 'false');
  const chip = document.createElement('span');
  chip.className = 'bgaih-chip';
  chip.textContent = t('aih.chip');
  const sum = document.createElement('span');
  sum.className = 'bgaih-sum';
  sum.textContent = '…';
  const chev = document.createElement('span');
  chev.className = 'bgaih-chev';
  chev.appendChild(chevronSvg());
  chev.setAttribute('aria-hidden', 'true');
  toggle.append(chip, sum, chev);
  root.appendChild(toggle);

  const body = document.createElement('div');
  body.className = 'bgaih-body';
  body.hidden = true;
  root.appendChild(body);

  /** 最近一次成功的卡片读数（收起态摘要 + 状态段共用）。 */
  let card = null;
  let cardState = 'idle'; // idle | ok | miss | error
  let pluginsState = 'idle'; // idle | ok | off | error

  const setSummary = () => {
    const s = summaryOf(card);
    if (s) { sum.textContent = s; return; }
    if (cardState === 'miss') { sum.textContent = t('aih.noRecord'); return; }
    if (cardState === 'error') { sum.textContent = t('aih.unavailable'); return; }
    sum.textContent = t('aih.notProvided');
  };

  /** 重画展开态（每次展开/每次读数回来都整段重画——单一渲染点，不留增量补丁）。 */
  const renderBody = (info) => {
    body.textContent = '';
    // ① 项目 / 执行器
    const p = section('aih.project');
    // 段标题已印「项目」，子行不再重复同一个词（作者 2026-12-05「UI 简陋」批：
    // 一处信息一个词——段标题给归属，子行给子项，不做「项目 项目 stand」的叠词）。
    p.body.appendChild(row(t('aih.name'), card && card.project));
    p.body.appendChild(row(t('aih.executor'), card && card.executor));
    body.appendChild(p.sec);
    // ② 任务（号 / 标题 / brief 可达性；compact 态只留单行标题）
    const k = section('aih.task');
    const cleanTitle = card && card.title ? cleanHeading(card.title) : '';
    const firstLine = (card && card.briefPresent && card.brief)
      ? (String(card.brief).split('\n').map((s) => cleanHeading(s)).find(Boolean) || '')
      : '';
    if (compact) {
      if (card && card.taskNo) k.body.appendChild(row(t('aih.taskNo'), card.taskNo));
      k.body.appendChild(row(t('aih.taskTitle'), cleanTitle || firstLine, { plain: true }));
    } else {
      k.body.appendChild(row(t('aih.taskNo'), card && card.taskNo));
      k.body.appendChild(row(t('aih.taskTitle'), cleanTitle, { plain: true }));
      if (card) {
        if (card.briefPresent && card.brief) {
          k.body.appendChild(row(t('aih.briefShort'), firstLine, { plain: true }));
        } else {
          k.body.appendChild(row(t('aih.briefShort'), '', { plain: true, missing: t('aih.briefGone'), warn: true }));
        }
      }
    }
    body.appendChild(k.sec);
    // ③ 插件（挂载 = 引擎 available 面的 mounted 位；总闸关/失败如实区分；compact 态有挂载才显）
    // 词键复用手机 ⋯ 详情的既有「插件」标签（bgagent.detail.plugins——同一语义，零新词）。
    const names = (pluginsState === 'ok' && info && Array.isArray(info.mounted)) ? info.mounted : [];
    if (!compact || names.length > 0) {
      const g = section('bgagent.detail.plugins');
      if (pluginsState === 'ok') {
        if (names.length) {
          const val = document.createElement('div');
          val.className = 'bgaih-value';
          val.textContent = names.join('、');
          val.title = names.join('、');
          g.body.appendChild(val);
        } else {
          g.body.appendChild(row(t('aih.mounted'), '', { plain: true, missing: t('aih.noPlugins') }));
        }
      } else if (pluginsState === 'off') {
        g.body.appendChild(row(t('aih.mounted'), '', { plain: true, missing: t('aih.pluginsOff') }));
      } else if (pluginsState === 'error') {
        g.body.appendChild(row(t('aih.mounted'), '', { plain: true, missing: t('aih.pluginsFail'), warn: true }));
      } else {
        g.body.appendChild(row(t('aih.mounted'), '', { plain: true, missing: t('aih.loading') }));
      }
      body.appendChild(g.sec);
    }
    // ④ 产物（桌面：工作树 / 分支 / 目录 / 完成时刻；compact：工作树 · 分支 单行，缺省零渲染）
    if (compact) {
      const wt = card && card.worktree ? String(card.worktree) : '';
      const br = card && card.branch ? String(card.branch) : '';
      const merged = [wt, br].filter(Boolean).join(' · ');
      if (merged || (card && card.completedAt)) {
        const a = section('aih.artifacts');
        if (merged) a.body.appendChild(row(t('bgagent.detail.worktree'), merged));
        if (card && card.completedAt) {
          a.body.appendChild(row(t('aih.completedAt'), formatFooterTime(Number(card.completedAt)), { plain: true }));
        }
        body.appendChild(a.sec);
      }
    } else {
      const a = section('aih.artifacts');
      // 工作树缺席的既有诚实词 = bgagent.detail.noWorktree（手机 ⋯ 详情同键，不另造）。
      a.body.appendChild(card && card.worktree
        ? row(t('bgagent.detail.worktree'), card.worktree)
        : row(t('bgagent.detail.worktree'), '', { plain: true, missing: t('bgagent.detail.noWorktree') }));
      a.body.appendChild(row(t('aih.branch'), card && card.branch));
      a.body.appendChild(row(t('aih.cwd'), card && card.cwd));
      if (card && card.completedAt) {
        a.body.appendChild(row(t('aih.completedAt'), formatFooterTime(Number(card.completedAt)), { plain: true }));
      } else if (card && card.createdAt) {
        a.body.appendChild(row(t('bgagent.detail.created'), formatFooterTime(Number(card.createdAt)), { plain: true }));
      }
      body.appendChild(a.sec);
    }
    // ⑤ 状态（引擎单点读数：词 + 来源 + 时刻；compact 隐藏判定来源行）
    const s = section('aih.status');
    s.body.appendChild(row(t('aih.current'), card && card.status ? statusLabel(card.status) : '', {
      plain: true, missing: card ? '' : (cardState === 'miss' ? t('aih.noRecord') : t('aih.unavailable')),
    }));
    if (card) {
      if (!compact) s.body.appendChild(row(t('aih.source'), String(card.statusSource || '')));
      if (card.statusAt) s.body.appendChild(row(t('aih.statusAt'), formatFooterTime(Number(card.statusAt)), { plain: true }));
      if (card.archived) s.body.appendChild(row(t('aih.archived'), t('aih.yes'), { plain: true }));
      if (card.errorFirstLine) {
        s.body.appendChild(row(t('aih.error'), String(card.errorFirstLine), { plain: true, warn: true }));
      }
    }
    body.appendChild(s.sec);
  };

  const loadCard = async () => {
    const res = await fetchDelegateCard(nodeSessionId);
    if (!root.isConnected) return;
    if (res.status === 'ok') { card = res.data; cardState = 'ok'; }
    else if (res.status === 'miss') { card = null; cardState = 'miss'; }
    else { card = null; cardState = 'error'; }
    setSummary();
    if (!body.hidden) renderBody({ mounted: mountedNames });
    return res;
  };

  /** 挂载插件名单（引擎 available 面 mounted 位；400 = 总闸关）。 */
  let mountedNames = [];
  const loadPlugins = async () => {
    try {
      const r = await fetch('/api/plugins/available?session=' + encodeURIComponent(nodeSessionId), {
        headers: authHeaders(),
      });
      if (!root.isConnected) return;
      if (r.status === 400) { pluginsState = 'off'; }
      else if (!r.ok) { pluginsState = 'error'; }
      else {
        const j = await r.json();
        const list = (j && Array.isArray(j.available)) ? j.available : [];
        mountedNames = list.filter((e) => e && e.mounted === true).map((e) => String(e.name || '')).filter(Boolean);
        pluginsState = 'ok';
      }
    } catch {
      pluginsState = 'error';
    }
    if (!body.hidden && root.isConnected) renderBody({ mounted: mountedNames });
  };

  let expandedOnce = false;
  toggle.addEventListener('click', () => {
    const open = body.hidden;
    body.hidden = !open;
    toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
    root.dataset.open = open ? '1' : '0';
    toggle.title = open ? t('aih.collapse') : t('aih.expand');
    if (open) {
      // 展开即现读（状态是活的）；插件名单只在首次展开或名单变化后重读。
      renderBody({ mounted: mountedNames });
      loadCard().then(() => { if (!body.hidden) renderBody({ mounted: mountedNames }); });
      if (!expandedOnce) { expandedOnce = true; loadPlugins(); }
    }
  });
  toggle.title = t('aih.expand');

  host.insertBefore(root, anchor || null);
  setSummary();
  loadCard();
  mounted = { root, nodeSessionId };
}

let mounted = null;

/** 卸载（closeStepPopup / 换会话时调用）。幂等。 */
export function unmountAgentInfoHeader() {
  if (!mounted) return;
  if (mounted.root && mounted.root.isConnected) mounted.root.remove();
  mounted = null;
}

/** 探针读数（spec 用；生产零调用）：当前挂载的会话 id。 */
export function agentInfoHeaderSession() {
  return mounted ? mounted.nodeSessionId : '';
}
