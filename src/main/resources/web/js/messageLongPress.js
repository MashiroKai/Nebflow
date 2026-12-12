/**
 * messageLongPress.js — 消息行「长按 = 打开消息菜单」的**双平台单一入口**
 * （forward-generalize 批 1 · 作者 2026-12-12 裁定 2：手机端做长按入口；
 *  本裁定翻案 2026-10-31 长按退役令，本文件即其机械凭证）。
 *
 * 为什么要有这个文件（而不是各自再写一遍）：
 *   同一条消息行的「长按」在两个窗口各有一次实现冲动（社媒窗 `messages.js` /
 *   主会话·Bot 窗 `msgQuote.js`），三处判据（计时、位移阈值、交互子树让路、
 *   系统菜单抑制）一旦分叉，手机上的行为就会按窗口不同 —— 正是本批要消除的形态。
 *   于是：**判据只在本文件写一次**，两个窗口只注入「菜单内容」（`onOpen`）。
 *
 * 双平台收敛（同一菜单调用，两条触发腿）：
 *   · Android Chrome：长按由系统**补发原生 `contextmenu`** —— 这就是触发腿本身，
 *     我们 `preventDefault()` 掉原生菜单、在同一坐标调 `onOpen`（与桌面右键同一
 *     `showPopupMenu`）。没有第二套 Android 专属代码。
 *   · iOS Safari：**不补发 `contextmenu`** ⇒ 自实现 `touchstart` 600ms 静置计时 +
 *     10px 位移阈值（超阈值 = 滚动/swipe，立刻撤计时）。放手后 `touchend`
 *     `preventDefault()` 吞掉合成 click（长按不触发「点开该条」的副作用）。
 *
 * 与手机端**既有**长按/手势面的互斥（逐条，防误伤）：
 *   1. 文本选区优先：`touchstart` 时行内已有非折叠选区 ⇒ 本次手势归选区，不计时；
 *      计时期间若形成选区（iOS 长按选词）⇒ `selectionchange` 撤计时 ⇒「文字上的
 *      长按仍然选字」，只有行内非文字面（头/尾/留白）才弹菜单。这是裁定 2
 *      「注意处理好和手机端本身的长按交互的冲突」的直接落点。
 *   2. 交互子树让路：触点落在 `blockSelector`（按钮/链接/输入/媒体卡/文件卡/已就绪
 *      引用块）内 ⇒ 不计时（那些控件有自己的语义；`.file-card` 自己有
 *      `popArtifacts.js` 的长按菜单，本文件不抢）。
 *   3. 滚动 / swipe 让路：位移 > `MOVE_CANCEL_PX` 撤计时（消息流滚动、图片滑动、
 *      灯箱都不被打断）。
 *   4. 系统菜单抑制：`contextmenu` 在行上恒 `preventDefault()`（含手机层）——
 *      手机层的消息菜单由本文件统一提供，原生菜单不再与自建菜单双弹；
 *      触发后 `CLICK_SUPPRESS_MS` 窗口内的合成 click 被吞。
 *   5. 释放态样式抑制：计时已触发时给行加 `nf-lp-firing`（CSS 关掉
 *      `-webkit-touch-callout` 与 `user-select`），放手即摘 —— 抑制只覆盖这一次
 *      长按，不改变页面常态的文本可选性。
 *
 * 作用域边界（canvas / diffView / dock 三条既有手势腿零交集，见本批报告）：
 *   监听只挂在**消息行节点**上（而不是 document），且不 `stopPropagation`
 *   非菜单事件 —— 画布卡头/卡组面板的 `contextmenu`、`diffView` 的折叠带 400ms
 *   长按、`shell.js` 的 500ms 说明长按、底 dock 三点区的手势各自在自己的元素上，
 *   与消息行互不包含。
 */

/** 触发前需要的静置时长（与 popArtifacts 文件卡长按、既有 600ms 口径一致）。 */
export const LONG_PRESS_MS = 600;
/** 位移阈值：超过即判为滚动/swipe，撤计时（与既有 10px 同值）。 */
export const MOVE_CANCEL_PX = 10;
/** 触发后吞掉合成 click 的时间窗。 */
export const CLICK_SUPPRESS_MS = 500;

/** 默认让路子树：控件、媒体/文件卡（各自有长按语义）、已就绪引用块。 */
const DEFAULT_BLOCK_SELECTOR = [
  'button', 'a', 'input', 'textarea', 'select',
  '[role="button"]', '[role="checkbox"]', '[contenteditable="true"]',
  '.file-card', '.pop-media', '.pop-media-flat', '.pop-expanded-card',
  '.fm-quote-block[data-quote-jump="ready"]',
].join(', ');

/**
 * 判定手机交互层（单一判据，与 `mobile/bootstrap.js` 的 body 类同源）。
 * @returns {boolean}
 */
export function isMobileInteractionLayer() {
  return document.body.classList.contains('mobile-layer');
}

/**
 * 在消息行上装「长按 = 打开消息菜单」。
 *
 * `onOpen(x, y, targetEl)` 由宿主提供：两个窗口都传同一个
 * `showPopupMenu` 调用（复制 / 转发 / 转发给 Agent / 引用 / 多选）。
 *
 * @param {Element} rowEl
 * @param {{ onOpen?: (x: number, y: number, target: EventTarget|null) => boolean, blockSelector?: string }} [opts]
 *        `onOpen` return false ⇒ 该行此刻没有可弹的项（计时/事件都不产生副作用）。
 * @returns {() => void} detach
 */
export function attachMessageLongPress(rowEl, { onOpen, blockSelector } = /** @type {any} */ ({})) {
  if (!rowEl || typeof rowEl.addEventListener !== 'function' || typeof onOpen !== 'function') {
    return () => {};
  }
  const blockedSelector = blockSelector || DEFAULT_BLOCK_SELECTOR;

  let timer = 0;
  let fired = false;
  let suppressClickUntil = 0;
  let x = 0;
  let y = 0;
  let touchTarget = null;

  const cancel = () => {
    if (timer) { clearTimeout(timer); timer = 0; }
    rowEl.classList.remove('nf-lp-arming');
    document.removeEventListener('selectionchange', onSelectionChange, true);
  };

  const fire = () => {
    timer = 0;
    document.removeEventListener('selectionchange', onSelectionChange, true);
    rowEl.classList.remove('nf-lp-arming');
    // 抑制这一次长按的系统菜单 / 文本选择（放手时随 touchend 一起摘）。
    rowEl.classList.add('nf-lp-firing');
    fired = true;
    suppressClickUntil = Date.now() + CLICK_SUPPRESS_MS;
    const opened = onOpen(x, y, touchTarget);
    if (opened === false) {
      // 没有可弹的项：不吞后续 click，反应与未触发一致。
      fired = false;
      rowEl.classList.remove('nf-lp-firing');
    }
  };

  /** 计时期间形成选区（iOS 长按选词）⇒ 让位给选区。 */
  const onSelectionChange = () => {
    const s = window.getSelection();
    if (s && !s.isCollapsed) cancel();
  };

  const inBlockedSubtree = (node) => {
    const elNode = node instanceof Element ? node : (node && node.parentElement);
    return !!(elNode && elNode.closest(blockedSelector));
  };

  const onTouchStart = (e) => {
    cancel();
    fired = false;
    rowEl.classList.remove('nf-lp-firing');
    if (!e.touches || e.touches.length !== 1) return;
    if (inBlockedSubtree(e.target)) return;
    // 行内已有的非折叠选区：本次手势归选区，不计时。
    const sel = window.getSelection();
    if (sel && !sel.isCollapsed && sel.rangeCount &&
        rowEl.contains(sel.getRangeAt(0).startContainer) &&
        rowEl.contains(sel.getRangeAt(0).endContainer)) return;
    x = e.touches[0].clientX;
    y = e.touches[0].clientY;
    touchTarget = e.target;
    rowEl.classList.add('nf-lp-arming');
    document.addEventListener('selectionchange', onSelectionChange, true);
    timer = setTimeout(fire, LONG_PRESS_MS);
  };

  const onTouchMove = (e) => {
    const t = e.touches && e.touches[0];
    if (!t) return;
    if (Math.hypot(t.clientX - x, t.clientY - y) > MOVE_CANCEL_PX) cancel();
  };

  const onTouchEnd = (e) => {
    cancel();
    rowEl.classList.remove('nf-lp-firing');
    if (fired) {
      // 长按已消费这次手势：吞掉合成 click，避免「长按又点开了该条」。
      e.preventDefault();
      fired = false;
      return;
    }
    if (Date.now() < suppressClickUntil) e.preventDefault();
  };

  // 吞合成 click 的窗口**只覆盖计时腿真正触发的那一次手势**，且不吞**控件上的**点击：
  // 长按刚收菜单、用户随即去点勾选圆/按钮时，那一击是新动作，不是长按的尾巴。
  // （本批实测红：捕获相吞掉 500ms 内的下一击，把「勾选第一条」整下丢掉。）
  const onClickCapture = (e) => {
    if (Date.now() >= suppressClickUntil) return;
    const t0 = e.target instanceof Element ? e.target : null;
    if (t0 && t0.closest('button, a, input, textarea, select, [role="checkbox"], [role="button"]')) return;
    e.stopPropagation();
    suppressClickUntil = 0;
  };

  const onContextMenu = (e) => {
    // Android 原生腿：长按补发 contextmenu = 触发入口本身。
    // 桌面右键 = 同一入口（既有两个窗口的行为逐字保留）。
    // 手机层同样受理：消息菜单在手机层由本文件统一提供，原生菜单不再双弹。
    if (inBlockedSubtree(e.target)) return;
    e.preventDefault();
    cancel();
    fired = false;
    const opened = onOpen(e.clientX, e.clientY, e.target);
    if (opened === false) return;
    e.stopPropagation();
    // 🔴 这里**不设** click 抑制窗：原生右键/长按已经由 preventDefault 收口，不会
    //    再产出一个需要吞的 click；而设窗会误吞「菜单刚关、用户立刻点下一处」的那一击。
    //    抑制窗的唯一设立点是计时腿 `fire()`（合成 click 确实紧随其后）。
  };

  rowEl.addEventListener('touchstart', onTouchStart, { passive: true });
  rowEl.addEventListener('touchmove', onTouchMove, { passive: true });
  rowEl.addEventListener('touchend', onTouchEnd, { passive: false });
  rowEl.addEventListener('touchcancel', cancel, { passive: true });
  rowEl.addEventListener('contextmenu', onContextMenu);
  rowEl.addEventListener('click', onClickCapture, true);

  return () => {
    cancel();
    rowEl.removeEventListener('touchstart', onTouchStart);
    rowEl.removeEventListener('touchmove', onTouchMove);
    rowEl.removeEventListener('touchend', onTouchEnd);
    rowEl.removeEventListener('touchcancel', cancel);
    rowEl.removeEventListener('contextmenu', onContextMenu);
    rowEl.removeEventListener('click', onClickCapture, true);
    rowEl.classList.remove('nf-lp-firing', 'nf-lp-arming');
  };
}
