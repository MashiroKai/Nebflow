// unreadJump.js — 「N 条未读 → 一键跳到最早未读」的**唯一实现**（unreadjump 批，
// 作者 2026-12-05 17:18 逐字：「我还想做一个功能就是像飞书那样的 一键跳转到未读
// 消息的 这个对主会话 bot 消息联系人等各种对话窗口都生效」）。
//
// ── 它是什么 / 不是什么 ───────────────────────────────────────────────────────
// 它**不新增未读状态机**：未读的唯一真值仍是现役那两条 ——
//   · 好友/群/设备会话：服务端会话行 `unreadCount`（messages.js「唯一真值」注，
//     NeblinkModel.scala:1377-1380 解码 / FriendService.scala:2219 合并）；
//   · 主会话（含 bot 消息）：离开贴底后到达的真实消息行（utils.js `rec.unreadRows`）。
// 本模块只做两件现役口径里没有的事：
//   ① **游标**——「这 N 条未读分别是哪几行」（现役只有数字，没有锚点）；
//   ② **定位**——把某一行带到视野内并给一次到达高亮（现役只有「贴底」一个动作）。
//
// ── 游标的语义（与「跳 ≠ 全读」配套）────────────────────────────────────────
// 行进入游标 = 「这条消息用户还没读到」。行离开游标（消费）只有两条腿，且都必须
// 是**用户动作**：
//   · `prune()`：用户往下读、该行被滚过（行底缘越过滚区可视顶缘）⇒ 已读推进；
//   · `clear()`：用户自己回到底部（现役「贴底即全见」口径，调用方判）。
// 🔴 `jumpToRow()` **不消费**任何一行：跳过去只定位，不把整会话标已读
//    （作者令「避免点一下就全清了」）。
//
// ── 滚动纪律 ────────────────────────────────────────────────────────────────
// 不用 `scrollIntoView`（它会把滚动写进任一 overflow:hidden 祖先；msgsend 面
// `messages.js` 与搜索面 `chatSearch.js` 同一条纪律）。落位一律用
// `scrollTop` 算术：目标 = 当前位 + 行相对滚区可视顶缘的偏移 − 视口高度 ×
// 对齐比，再 clamp 进 [0, maxScroll]。clamp 是必须的：目标行贴着底部时算术值会
// 越过 maxScroll，钳位后自然落到真底部（= 现役「最后一条未读恰好是末行」的
// 形态，与旧「点击回底」逐像素同结果）。
//
// ── 几何读法（B4 单探针纪律）────────────────────────────────────────────────
// `prune()` 内**先批量读**（滚区 1 次 + 每行 1 次），中间零写 ⇒ 同一帧只有一次
// 布局冲刷；调用方仍只在既有滚动监听里调它一次（禁第二个 scroll 监听）。为了不
// 让每帧都做无谓的读，调用方按「距上次 prune 已滚 ≥ PRUNE_STEP_PX」节流（见
// messages.js / utils.js 的调用点）。

/** 到达高亮驻留时长（ms）。1600 = 进场动效 220 + 阅读定位「看清是哪一条」的停留。 */
export const ARRIVE_MS = 1600;

/** 到达高亮的类名 / 数据属性（QA 断言面与 CSS 形态声明的唯一钩子）。 */
export const ARRIVE_CLASS = 'nf-unread-arrive';
export const ARRIVE_ATTR = 'data-nf-arrive';

/** prune 的最小滚动增量（px）：低于此值不重算（滚动事件高频，读几何要有理由）。 */
export const PRUNE_STEP_PX = 16;

/** 顶部呼吸留白（px）：无悬浮顶栏时，目标消息顶部距离滚区顶缘至少留出此留白，不压边。 */
export const TOP_BREATHING_PX = 12;

/**
 * 计算滚动容器的安全可视顶缘偏移（px，相对 `scrollEl.getBoundingClientRect().top`）。
 * 扣除顶栏/悬浮头/手机顶带（`--mchrome-clear`）高度与呼吸留白，确保目标消息顶部不被遮挡、不压字。
 *
 * @param {HTMLElement|null} scrollEl
 * @returns {number}
 */
export function getSafeTopOffset(scrollEl) {
  if (!scrollEl) return TOP_BREATHING_PX;
  const box = scrollEl.getBoundingClientRect();
  let padTop = 0;
  let scrollPadTop = 0;
  let mchromeClear = 0;
  try {
    const cs = getComputedStyle(scrollEl);
    padTop = parseFloat(cs.paddingTop) || 0;
    scrollPadTop = parseFloat(cs.scrollPaddingTop) || 0;
    if ((scrollEl.closest && scrollEl.closest('.mobile-page')) || document.body?.classList.contains('mobile-mode')) {
      mchromeClear = parseFloat(cs.getPropertyValue('--mchrome-clear')) || 0;
    }
  } catch { /* ignore */ }
  let overlayClear = 0;
  if (scrollEl.id === 'chat') {
    for (const id of ['header', 'top-overlays', 'g2-edge-fade']) {
      const el = document.getElementById(id);
      if (!el) continue;
      const r = el.getBoundingClientRect();
      if (r.width > 0 && r.height > 0 && r.bottom > box.top) {
        overlayClear = Math.max(overlayClear, r.bottom - box.top + 8);
      }
    }
    for (const sel of ['.mobile-top-chrome', '.mchrome-cluster', '.mobile-chat-topbar']) {
      const el = document.querySelector(sel);
      if (!el) continue;
      const r = el.getBoundingClientRect();
      if (r.width > 0 && r.height > 0 && r.bottom > box.top && r.top < box.bottom) {
        overlayClear = Math.max(overlayClear, r.bottom - box.top + 8);
      }
    }
  } else {
    const modal = scrollEl.closest ? scrollEl.closest('.fm-modal, .flow-agent-modal, .ask-panel, .ask-dialog') : null;
    if (modal) {
      for (const sel of ['.fm-header', '.flow-agent-header', '.ask-header']) {
        const hdr = modal.querySelector(sel);
        if (!hdr) continue;
        const r = hdr.getBoundingClientRect();
        if (r.width > 0 && r.height > 0 && r.bottom > box.top + 1) {
          overlayClear = Math.max(overlayClear, r.bottom - box.top + TOP_BREATHING_PX);
        }
      }
    }
  }
  return Math.max(TOP_BREATHING_PX, Math.ceil(padTop), Math.ceil(scrollPadTop), Math.ceil(mchromeClear), Math.ceil(overlayClear));
}

/**
 * 计算滚动容器的真实有效可视区（视口坐标系）：
 * 扣除顶部悬浮顶带/header 遮挡区与底部输入框/composer 遮挡区，
 * 确保不被悬浮控件盖住的部分才算「用户可见范围」。
 *
 * @param {HTMLElement|null} scrollEl
 * @param {{bottomAnchors?: Array<Element|null>}} [opts]
 * @returns {{top: number, bottom: number, height: number, box: DOMRect}|null}
 */
export function getEffectiveVisibleRect(scrollEl, opts = {}) {
  if (!scrollEl || !scrollEl.isConnected) return null;
  const box = scrollEl.getBoundingClientRect();
  if (box.height <= 0 || box.width <= 0) return null;
  const safeTop = box.top + getSafeTopOffset(scrollEl);
  let safeBottom = box.bottom;

  /** @type {Element[]} */
  const bottomEls = [];
  if (Array.isArray(opts.bottomAnchors)) {
    for (const el of opts.bottomAnchors) if (el) bottomEls.push(el);
  }
  if (scrollEl.id === 'chat') {
    for (const id of ['input-area', 'mobile-bottom-bar']) {
      const el = document.getElementById(id);
      if (el) bottomEls.push(el);
    }
    const dock = document.querySelector('.mobile-composer-dock');
    if (dock) bottomEls.push(dock);
  } else if (scrollEl.closest) {
    const modal = scrollEl.closest('.fm-modal, .flow-agent-modal, .ask-panel, .ask-dialog');
    if (modal) {
      for (const sel of ['.fm-input-bar', '.fm-ref-strip', '.fm-select-bar', '.flow-agent-footer', '.ask-input-row']) {
        const el = modal.querySelector(sel);
        if (el) bottomEls.push(el);
      }
    }
  }

  for (const el of bottomEls) {
    if (!el || !el.isConnected) continue;
    const r = el.getBoundingClientRect();
    if (r.width > 0 && r.height > 0 && r.top < box.bottom && r.bottom > box.top) {
      safeBottom = Math.min(safeBottom, r.top);
    }
  }

  return {
    top: safeTop,
    bottom: safeBottom,
    height: Math.max(0, safeBottom - safeTop),
    box,
  };
}

/**
 * 判断给定的一批消息行是否全部完整落在滚动容器的有效可视范围内（顶边不截断、底边不超出或被输入框遮挡）。
 * 能够完整展示 → 返回 true（不需要跳转，也不弹出跳转按钮）；
 * 任一行不能完整展示 → 返回 false（需要跳转/显示跳转入口）。
 *
 * @param {HTMLElement|null} scrollEl
 * @param {Iterable<HTMLElement>|null} rows
 * @param {{bottomAnchors?: Array<Element|null>}} [opts]
 * @returns {boolean}
 */
export function areRowsCompletelyVisible(scrollEl, rows, opts = {}) {
  const vis = getEffectiveVisibleRect(scrollEl, opts);
  if (!vis || vis.height <= 0) return false;
  let hasAny = false;
  for (const row of rows || []) {
    if (!(row instanceof HTMLElement) || !row.isConnected) continue;
    const rect = row.getBoundingClientRect();
    if (rect.width === 0 && rect.height === 0) continue;
    hasAny = true;
    if (rect.top < vis.top - 2 || rect.bottom > vis.bottom + 2) return false;
  }
  return hasAny ? true : true;
}

/**
 * 判断「最早那条未读消息的顶部」是否已经被用户看到或向上越过。
 * - 进入有效可视区内（`rect.top >= vis.top - 2 && rect.top < vis.bottom - 12`）⇒ 已看到；
 * - 此前在安全顶缘之上，现已越过安全顶缘（`track.seenAbove && rect.top >= vis.top - 2`）⇒ 已越过。
 *
 * @param {HTMLElement|null} scrollEl
 * @param {HTMLElement|null} firstRow
 * @param {{seenAbove?: boolean}} [track]
 * @returns {boolean}
 */
export function hasReachedEarliestTop(scrollEl, firstRow, track = null) {
  if (!scrollEl || !firstRow || !firstRow.isConnected) return false;
  const vis = getEffectiveVisibleRect(scrollEl);
  if (!vis) return false;
  const rect = firstRow.getBoundingClientRect();
  if (rect.top < vis.top - 2) {
    if (track) track.seenAbove = true;
    return false;
  }
  if (rect.top < vis.bottom - 12) return true;
  if (track && track.seenAbove) return true;
  return false;
}

/** 尊重 `prefers-reduced-motion`（每次动作现读：用户可运行中切换）。 */
function reduceMotion() {
  try { return window.matchMedia('(prefers-reduced-motion: reduce)').matches; } catch { return false; }
}

/**
 * 未读游标：持有「还没读到的那些行」的 DOM 引用（DOM 序 = 阅读序）。
 *
 * 行的身份 = **节点本身**，不做 id 映射：三面（主会话 `.row`、好友/群/设备
 * `.fm-msg`）的行都是「一条消息一个节点」，节点被替换（重渲/差分）时游标里那条
 * 自然 `isConnected === false` ⇒ `count()` 不再计它（诚实：不再假装它还在）。
 */
export function createUnreadCursor() {
  /** @type {HTMLElement[]} */
  let rows = [];
  const track = { seenAbove: false };

  /** 去掉已离树 / 重复的节点（幂等；调用方不必自己判）。 */
  function live() {
    const seen = new Set();
    rows = rows.filter((r) => {
      if (!r || !r.isConnected || seen.has(r)) return false;
      seen.add(r);
      return true;
    });
    return rows;
  }

  return {
    /** 记一条未读行（已在本游标 / 已离树 ⇒ 无操作）。 */
    add(row) {
      if (!(row instanceof HTMLElement) || !row.isConnected) return false;
      if (rows.includes(row)) return false;
      rows.push(row);
      return true;
    },
    /** 批量记（调用方按键集顺序给：阅读序 = DOM 序）。 */
    seed(list) {
      let n = 0;
      for (const r of list || []) if (this.add(r)) n += 1;
      return n;
    },
    /** 未读条数（离树行不计）。 */
    count() { return live().length; },
    /** 最早那条未读的行（= 点击要跳到的目标；没有 ⇒ null）。 */
    first() { return live()[0] || null; },
    /** 全部未读行（阅读序快照）。 */
    all() { return live().slice(); },
    /** 摘掉一行（行被撤回 / 被替换的调用方腿）。 */
    drop(row) {
      const i = rows.indexOf(row);
      if (i >= 0) rows.splice(i, 1);
    },
    /** 清空（点一次跳转完成 / 用户看到最早未读顶部 / 回到底部）。 */
    clear() { rows = []; track.seenAbove = false; },
    /**
     * 当前未读消息是否不能在有效可视区内完整展示（需要显示跳转入口）。
     * @param {HTMLElement|null} scrollEl
     * @returns {boolean}
     */
    needsJump(scrollEl) {
      const list = live();
      if (!list.length) return false;
      return !areRowsCompletelyVisible(scrollEl, list);
    },
    /**
     * 消费游标：
     * - 若所有未读行都已完整落在有效可视区内 ⇒ 已完整展示，清空游标；
     * - 若为用户手动滚动且已看到或向上越过最早那条未读消息顶部 ⇒ 清空游标。
     * @param {HTMLElement} scrollEl 滚区（`#chat` / `.fm-flow`）
     * @param {{userScrolled?: boolean}} [opts]
     * @returns {number} 本次消费条数（0 = 未读集无变化，调用方据此决定是否重画）
     */
    prune(scrollEl, opts = {}) {
      if (!scrollEl) return 0;
      const list = live();
      if (!list.length) return 0;
      const reached = opts.userScrolled
        ? (areRowsCompletelyVisible(scrollEl, list) || hasReachedEarliestTop(scrollEl, list[0], track))
        : areRowsCompletelyVisible(scrollEl, list);
      if (reached) {
        const n = list.length;
        rows = [];
        track.seenAbove = false;
        return n;
      }
      return 0;
    },
  };
}

/**
 * 把最早未读行顶部带到滚区安全可视区顶部（扣除顶栏/悬浮头与呼吸留白）。
 *
 * @param {HTMLElement|null} scrollEl 滚区（`.fm-flow` / `#chat`）
 * @param {HTMLElement|null} row 目标行
 * @param {{topOffset?: number, smooth?: boolean}} [opts]
 * @returns {boolean} 是否真的落了位（滚区/行不在场 ⇒ false，调用方据此降级）
 */
export function jumpToRow(scrollEl, row, opts = {}) {
  if (!scrollEl || !row || !row.isConnected) return false;
  const box = scrollEl.getBoundingClientRect();
  const rect = row.getBoundingClientRect();
  const max = Math.max(0, scrollEl.scrollHeight - scrollEl.clientHeight);
  const topOffset = Number.isFinite(opts.topOffset) ? opts.topOffset : getSafeTopOffset(scrollEl);
  const want = scrollEl.scrollTop + (rect.top - box.top) - topOffset;
  const target = Math.max(0, Math.min(max, Math.round(want)));
  const smooth = opts.smooth === undefined ? !reduceMotion() : !!opts.smooth;
  try {
    if (smooth && typeof scrollEl.scrollTo === 'function') scrollEl.scrollTo({ top: target, behavior: 'smooth' });
    else scrollEl.scrollTop = target;
  } catch {
    scrollEl.scrollTop = target; // 老引擎不认 options 对象
  }
  return true;
}

/**
 * 到达高亮（一次性；重复点击同一行 = 续期不是叠加）。
 * 形态声明只在 css/chat.css 的 `.nf-unread-arrive` 段（本模块零内联外观）。
 *
 * @param {HTMLElement|null} row
 * @param {{ms?: number}} [opts]
 * @returns {boolean}
 */
export function flashArrival(row, opts = {}) {
  if (!(row instanceof HTMLElement)) return false;
  const ms = Number.isFinite(opts.ms) ? opts.ms : ARRIVE_MS;
  const prev = arriveTimers.get(row);
  if (prev) clearTimeout(prev);
  row.classList.add(ARRIVE_CLASS);
  row.setAttribute(ARRIVE_ATTR, '1');
  arriveTimers.set(row, setTimeout(() => {
    row.classList.remove(ARRIVE_CLASS);
    row.removeAttribute(ARRIVE_ATTR);
    arriveTimers.delete(row);
  }, ms));
  return true;
}

/** 到达高亮的在途计时器（同一行重复点击 = 续期；行离树后计时器自己跑完即摘）。 */
/** @type {WeakMap<HTMLElement, ReturnType<typeof setTimeout>>} */
const arriveTimers = new WeakMap();
