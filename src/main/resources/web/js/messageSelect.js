/**
 * messageSelect.js — 消息多选骨架（勾选圆 / 计数 / 底部动作条）的**共享单一实现**。
 *
 * 由来（forward-generalize 批 1 · 作者 2026-12-12 裁定 3）：社媒聊窗
 * （`messages.js`：好友/群/设备）原有的多选骨架是窗口私有的；主会话与 Bot 窗口
 * （`chat.js` 的 `#chat > .row`）根本没有多选。本批把骨架抽成共享组件，两个宿主
 * 都接同一份实现 —— 判据（谁可选、怎么计、动作条门控、退出收口）只有一处。
 *
 * 🔴 与「多选引用」的区别（禁混淆，命名与入口都分开）：
 *   · **多选引用**（`chat.js` / `msgQuote.js` 的 `startQuote`）= 把多条 chat-message
 *     `ref` 挂到输入框引用牌上，随下一条消息一起发出；入口是右键/长按菜单的「引用」，
 *     可连点多条，产物是 `refs`；
 *   · **多选转发**（本文件）= 勾选若干消息行 → 交给 C-2 转发目标选择器 → 逐条（批 2
 *     起可合并）转给另一会话；入口是菜单的「多选转发」，产物是一次转发动作。
 *   两者零耦合：本文件不碰输入框、不碰 `refs`。
 *
 * 视觉族沿用既有 `fm-*` 声明块（`css/friends.css` 的「多选态 / 多选工具条」段，
 * 设计语言已登记）：勾选圆 22px 视觉 + 手机层 ≥44px 触控命中区（同段 CSS），
 * 动作条 `.fm-select-bar` 与输入条同族。本文件**零新色值、零新材质**。
 */

import { t } from './i18n.js';
import { createIconsIn } from './utils.js';

/** @returns {any} 与 `messages.js` / `chat.js` 的同名装配助手同型（免逐处窄化推导）。 */
function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text != null) node.textContent = text;
  return node;
}

/** 主会话 / Bot 窗的多选实例（全局唯一：`#chat` 只有一个）。
 *  注册方 = `chat.js`（装配期），消费方 = `msgQuote.js` 的消息菜单「多选转发」
 *  —— 菜单模块不能反向 import `chat.js`（成环），故由本模块作单一持有面。 */
let primarySelect = null;

/**
 * 注册主会话多选实例（幂等：重复注册即替换）。
 * @param {object|null} sel
 */
export function registerPrimaryMessageSelect(sel) {
  primarySelect = sel;
}

/** 主会话「多选转发」入口（手机长按菜单与桌面右键菜单共用同一条）。 */
export function enterPrimaryMultiSelect() {
  if (primarySelect) primarySelect.enter();
}

/**
 * @param {object} cfg
 * @param {() => Element|null} cfg.getFlow 可选行的容器（每次取，容器可能被重建）
 * @param {string} cfg.rowSelector 行选择器（如 `.fm-msg` / `#chat > .row`）
 * @param {HTMLElement} cfg.barHost 动作条的挂载点
 * @param {HTMLElement} [cfg.barAnchor] 有值时插在它前面（否则追加到 barHost 末尾）
 * @param {HTMLElement} [cfg.countHost] 计数件的宿主（窗口头部）；缺省 ⇒ 计数落在动作条内
 * @param {(rowEl: HTMLElement) => object|null} cfg.getSource 行 → 转发源；null = 该行不可选
 * @param {(sources: Array<object>) => void} cfg.onForward 转发动作（C-2 选择器）
 * @param {() => void} [cfg.onExit] 退出多选时的宿主收口（如关掉面板）
 * @param {(select: object) => void} [cfg.onChange] 选中集变化后的宿主钩子
 * @returns {object} controller
 */
export function createMessageSelect(cfg) {
  const {
    getFlow,
    rowSelector,
    barHost,
    barAnchor = null,
    countHost = null,
    getSource,
    onForward,
    onExit = null,
    onChange = null,
  } = cfg;

  let active = false;
  /** @type {Set<string>} 选中 id 集（顺序不参与语义：发送序 = DOM 序）。 */
  const selected = new Set();
  let bar = null;
  let forwardBtn = null;
  let exitBtn = null;
  let countEl = null;

  const syncCount = () => {
    const n = selected.size;
    const text = t('messages.selectedCount', { n });
    if (countEl) countEl.textContent = text;
    if (countHost) countHost.hidden = !active;
    if (countHost) countHost.textContent = text;
    if (forwardBtn) forwardBtn.disabled = n === 0;
    if (typeof onChange === 'function') onChange(controller);
  };

  /** @param {any} row */
  const rowCheckOf = (row) => row.querySelector(':scope > .fm-msg-check');

  /** @param {any} row */
  const syncRow = (row) => {
    const id = String(row.dataset.messageId || row.dataset.msgId || '');
    const on = selected.has(id);
    row.dataset.selected = on ? '1' : '0';
    row.classList.toggle('fm-selected', on);
    const btn = rowCheckOf(row);
    if (btn) btn.setAttribute('aria-checked', on ? 'true' : 'false');
  };

  /** @param {any} row */
  const toggle = (row) => {
    const id = String(row.dataset.messageId || row.dataset.msgId || '');
    if (!id) return;
    if (selected.has(id)) selected.delete(id); else selected.add(id);
    syncRow(row);
    syncCount();
  };

  /**
   * 为目标行装勾选面（幂等：同一行重复调用不产生第二枚圆）。
   * @param {any} row
   */
  const attachRow = (row) => {
    if (!active || !row || row.querySelector(':scope > .fm-msg-check')) return;
    const id = String(row.dataset.messageId || row.dataset.msgId || '');
    if (!id) return;
    row.classList.add('fm-selecting');
    const on = selected.has(id);
    row.dataset.selected = on ? '1' : '0';
    row.classList.toggle('fm-selected', on);
    const btn = el('button', 'fm-msg-check');
    btn.type = 'button';
    btn.setAttribute('role', 'checkbox');
    btn.setAttribute('aria-checked', on ? 'true' : 'false');
    btn.dataset.messageId = id;
    btn.dataset.testid = 'nf-select-check';
    const label = t('messages.selectItem');
    btn.title = label;
    btn.setAttribute('aria-label', label);
    btn.innerHTML = '<i data-lucide="check"></i>';
    btn.addEventListener('click', (e) => { e.stopPropagation(); toggle(row); });
    row.appendChild(btn);
  };

  const rowsNow = () => {
    const flow = typeof getFlow === 'function' ? getFlow() : null;
    if (!flow) return [];
    return /** @type {any[]} */ (Array.from(flow.querySelectorAll(rowSelector)));
  };

  /** 选中集 → 转发源列表（**DOM 序 = 会话序 = 发送序**；禁点击序）。 */
  const selectedSources = () => {
    const out = [];
    for (const row of rowsNow()) {
      const id = String(row.dataset.messageId || row.dataset.msgId || '');
      if (!id || !selected.has(id)) continue;
      const src = typeof getSource === 'function' ? getSource(row) : null;
      if (src) out.push(src);
    }
    return out;
  };

  const buildBar = () => {
    if (bar) return;
    bar = el('div', 'fm-select-bar');
    bar.hidden = true;
    bar.dataset.testid = 'nf-select-bar';
    forwardBtn = el('button', 'fm-select-act fm-select-forward', t('messages.forward'));
    forwardBtn.type = 'button';
    forwardBtn.disabled = true;
    forwardBtn.dataset.testid = 'nf-select-forward';
    exitBtn = el('button', 'fm-select-exit', t('messages.selectExit'));
    exitBtn.type = 'button';
    exitBtn.dataset.testid = 'nf-select-exit';
    bar.append(forwardBtn, exitBtn);
    // 计数落点只有一处：给了 countHost（社媒窗头，既有 D5 裁定）就落窗头，
    // 否则落在动作条内（主会话/Bot 窗没有多选窗头槽位）。禁两处同时显示。
    if (!countHost) {
      countEl = el('span', 'fm-select-count');
      countEl.dataset.testid = 'nf-select-count';
      bar.prepend(countEl);
    }
    forwardBtn.addEventListener('click', () => {
      const sources = selectedSources();
      if (!sources.length) return;
      onForward(sources);
    });
    exitBtn.addEventListener('click', () => controller.exit());
    if (barAnchor && barAnchor.parentNode === barHost) barHost.insertBefore(bar, barAnchor);
    else barHost.appendChild(bar);
  };

  const controller = {
    /** 进多选态（入口 = 消息菜单的「多选转发」）。 */
    enter() {
      if (active) return;
      active = true;
      selected.clear();
      buildBar();
      bar.hidden = false;
      const flow = typeof getFlow === 'function' ? getFlow() : null;
      if (flow) flow.classList.add('fm-select-mode');
      controller.refresh();
      createIconsIn(bar);
      syncCount();
    },
    /** 出多选态（Esc / 动作条退出 / 转发完成 / 关窗 —— 共用同一条收口）。 */
    exit() {
      if (!active) return;
      active = false;
      selected.clear();
      if (bar) bar.hidden = true;
      const flow = typeof getFlow === 'function' ? getFlow() : null;
      if (flow) {
        flow.classList.remove('fm-select-mode');
        for (const row of /** @type {any[]} */ (Array.from(flow.querySelectorAll(rowSelector)))) {
          row.classList.remove('fm-selecting', 'fm-selected');
          row.dataset.selected = '0';
          rowCheckOf(row)?.remove();
        }
      }
      if (countHost) countHost.hidden = true;
      syncCount();
      if (typeof onExit === 'function') onExit();
    },
    isActive() { return active; },
    size() { return selected.size; },
    attachRow,
    /** 重扫容器：新渲染的消息行也带勾选面（与既有节点同一条 `attachRow`）。 */
    refresh() {
      if (!active) return;
      for (const row of rowsNow()) {
        if (typeof getSource === 'function' && !getSource(row)) continue;
        attachRow(row);
      }
      syncCount();
    },
    selectedSources,
    syncCount,
    get barEl() { return bar; },
  };

  return controller;
}
