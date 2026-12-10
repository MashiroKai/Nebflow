// bgAgentVirtualList.js — 后台智能体弹窗的虚拟滚动窗口与长 Markdown 分批展开控制器
//
// 目标：
// 1. 首屏与翻页后仅将视口附近（<= MAX_WINDOW_ROWS）的消息行挂载进 DOM，其余行以
//    topSpacer / bottomSpacer 占位，确保 .flow-agent-chat DOM 节点数稳定 < 1500；
// 2. 切走/关闭弹窗时主动回收窗口外 DOM 节点；
// 3. 对超长助手 Markdown（> MD_COLLAPSE_CHARS）首屏截断渲染并附「继续展开」按钮，
//    每次点击按 MD_EXPAND_STEP_CHARS 分批展开，避免主线程长任务。

import { renderMarkdownWithMath } from './utils.js';
import { setHtmlTree } from './dom.js';
import { t } from './i18n.js';

export const DEFAULT_ROW_HEIGHT = 72;
export const WINDOW_OVERSCAN_PX = 420;
export const MAX_WINDOW_ROWS = 14;
export const MD_COLLAPSE_CHARS = 120;
export const MD_EXPAND_STEP_CHARS = 800;

/**
 * 在传给 restoreFromBackendHistory 前对超长 ai 消息做首屏截断浅拷贝，
 * 返回 { preparedMsgs, truncatedMap } 供挂载后挂接「继续展开」按钮。
 */
export function prepareMessagesForPopup(msgs) {
  if (!Array.isArray(msgs) || msgs.length === 0) {
    return { preparedMsgs: msgs || [], truncatedMap: new Map() };
  }
  const truncatedMap = new Map();
  const preparedMsgs = msgs.map((m, idx) => {
    if (m && m.type === 'ai' && typeof m.text === 'string' && m.text.length > MD_COLLAPSE_CHARS) {
      truncatedMap.set(idx, m.text);
      let cut = m.text.slice(0, MD_COLLAPSE_CHARS);
      const firstFence = cut.indexOf('```');
      if (firstFence >= 20) {
        cut = cut.slice(0, firstFence).trimEnd();
      } else {
        const fenceIdx = cut.lastIndexOf('```');
        if (fenceIdx >= 20) {
          const fenceCount = (cut.match(/```/g) || []).length;
          if (fenceCount % 2 === 1) cut = cut.slice(0, fenceIdx).trimEnd();
        }
      }
      return { ...m, text: cut + '\n\n…' };
    }
    return m;
  });
  return { preparedMsgs, truncatedMap };
}

/**
 * 为已构建的阶段容器（stage）内超长 ai 行挂接「继续展开」按钮。
 * 由于 restoreFromBackendHistory 按顺序构建 .row.ai，我们按出现顺序匹配被截断的原文。
 */
export function attachMarkdownExpandButtons(stage, msgs, truncatedMap) {
  if (!stage || !truncatedMap || truncatedMap.size === 0) return;
  const fullTexts = [];
  for (let i = 0; i < msgs.length; i++) {
    if (truncatedMap.has(i)) fullTexts.push(truncatedMap.get(i));
  }
  if (fullTexts.length === 0) return;

  // 找出所有包含较长文本的 ai 气泡（排除注入气泡和主窗过滤副本）
  const aiBubbles = Array.from(stage.querySelectorAll('.row.ai .bubble.ai:not(.injected):not(.nf-main-filtered)'));
  let matchIdx = 0;
  for (const bubble of aiBubbles) {
    if (matchIdx >= fullTexts.length) break;
    const row = bubble.closest('.row');
    if (row && row.querySelector('.bgagent-md-expand-btn')) continue;

    const fullText = fullTexts[matchIdx++];
    let shownChars = MD_COLLAPSE_CHARS;

    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'bgagent-md-expand-btn';
    const updateBtnLabel = () => {
      const rem = Math.max(0, fullText.length - shownChars);
      btn.textContent = `继续展开（剩余 ${rem} 字）`;
    };
    updateBtnLabel();

    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      shownChars = Math.min(fullText.length, shownChars + MD_EXPAND_STEP_CHARS);
      const hasMore = shownChars < fullText.length;
      const slice = hasMore ? fullText.slice(0, shownChars) + '\n\n…' : fullText;
      const target = bubble.querySelector('.markdown-body, .md-content') || bubble;
      try {
        setHtmlTree(target, renderMarkdownWithMath(slice, true));
      } catch (_) {
        target.textContent = slice;
      }
      if (!hasMore) {
        btn.remove();
      } else {
        updateBtnLabel();
      }
    });

    bubble.after(btn);
  }
}

export function createVirtualList(container) {
  const historyBar = document.createElement('div');
  historyBar.className = 'bgagent-history-bar';

  const topSpacer = document.createElement('div');
  topSpacer.className = 'bgagent-vspacer-top';
  topSpacer.setAttribute('aria-hidden', 'true');

  const bottomSpacer = document.createElement('div');
  bottomSpacer.className = 'bgagent-vspacer-bottom';
  bottomSpacer.setAttribute('aria-hidden', 'true');

  /** @type {Array<{ el: HTMLElement, height: number, pinned?: boolean }>} */
  let items = [];
  let windowStart = 0;
  let windowEnd = -1;
  let rafPending = 0;
  let measureTimer = 0;
  let internalMutating = false;

  function ensureScaffold() {
    if (!container.contains(historyBar)) container.prepend(historyBar);
    if (!container.contains(topSpacer)) historyBar.after(topSpacer);
    if (!container.contains(bottomSpacer)) container.appendChild(bottomSpacer);
  }

  function sumHeight(from, to) {
    let h = 0;
    for (let i = from; i < to && i < items.length; i++) {
      h += items[i].height || DEFAULT_ROW_HEIGHT;
    }
    return h;
  }

  function measureOuterHeight(el) {
    if (!el || !el.isConnected) return 0;
    const h = el.offsetHeight;
    if (!(h > 0)) return 0;
    const cs = getComputedStyle(el);
    return h + (parseFloat(cs.marginTop) || 0) + (parseFloat(cs.marginBottom) || 0);
  }

  function computeRange(anchorBottom) {
    const n = items.length;
    if (n === 0) return [0, -1];
    if (anchorBottom) {
      const end = n - 1;
      const start = Math.max(0, end - MAX_WINDOW_ROWS + 1);
      return [start, end];
    }
    const viewTop = container.scrollTop;
    const viewH = container.clientHeight || 600;
    const targetTop = Math.max(0, viewTop - WINDOW_OVERSCAN_PX);
    const targetBottom = viewTop + viewH + WINDOW_OVERSCAN_PX;

    let acc = 0;
    let start = 0;
    while (start < n && acc + (items[start].height || DEFAULT_ROW_HEIGHT) < targetTop) {
      acc += items[start].height || DEFAULT_ROW_HEIGHT;
      start++;
    }
    if (start >= n) start = Math.max(0, n - 1);

    let end = start;
    let accEnd = acc;
    while (end < n - 1 && accEnd < targetBottom && (end - start + 1) < MAX_WINDOW_ROWS) {
      accEnd += items[end].height || DEFAULT_ROW_HEIGHT;
      end++;
    }
    // 尽量填满窗口上限，避免滚动过快露出空白
    while (start > 0 && (end - start + 1) < Math.min(MAX_WINDOW_ROWS, n) && acc > targetTop - 200) {
      start--;
      acc -= items[start].height || DEFAULT_ROW_HEIGHT;
    }
    return [start, end];
  }

  function reconcile(opts = {}) {
    const anchorBottom = !!opts.anchorBottom;
    const pinEnd = !!opts.pinEnd;
    ensureScaffold();
    const [nextStart, nextEnd] = computeRange(anchorBottom);
    const prevStart = windowStart;
    const prevEnd = windowEnd;

    // 检查是否需要变更 DOM
    let needsUpdate = nextStart !== prevStart || nextEnd !== prevEnd;
    if (!needsUpdate) {
      for (let i = nextStart; i <= nextEnd; i++) {
        if (items[i] && items[i].el.parentNode !== container) {
          needsUpdate = true;
          break;
        }
      }
    }

    internalMutating = true;
    try {
      // 若非贴底锚定且有滚动偏移，记录首个仍在窗口内的锚点行位置，防止 topSpacer 高度变化引起可见内容跳动
      const anchorItem = (!anchorBottom && container.scrollTop > 0)
        ? items.slice(Math.max(prevStart, nextStart), Math.min(prevEnd, nextEnd) + 1).find((it) => it && it.el.isConnected)
        : null;
      const prevAnchorTop = anchorItem ? anchorItem.el.getBoundingClientRect().top : null;

      if (needsUpdate) {
        // 先读取即将卸载节点的高度（含 margin，避免卸载后 topSpacer 少算 6px/行造成回弹）
        for (let i = 0; i < items.length; i++) {
          if (i >= nextStart && i <= nextEnd) continue;
          const it = items[i];
          if (it.el.parentNode === container && !it.pinned) {
            const h = measureOuterHeight(it.el);
            if (h > 0) it.height = h;
          }
        }
        // 卸载窗口之外的节点（流式 pinned 节点不强行拆掉，除非超出太多）
        for (let i = 0; i < items.length; i++) {
          if (i >= nextStart && i <= nextEnd) continue;
          const it = items[i];
          if (it.el.parentNode === container && !it.pinned) {
            it.el.remove();
          }
        }
        // 按顺序挂载窗口内节点（二次回挂抑制 fadeIn 位移动画）
        /** @type {HTMLElement} */
        let cursor = topSpacer;
        for (let i = nextStart; i <= nextEnd; i++) {
          const it = items[i];
          if (!it) continue;
          if (it.el.parentNode !== container || cursor.nextElementSibling !== it.el) {
            if (it.el.dataset.nfVirtualMountedOnce === '1' && it.el.classList.contains('row')) {
              it.el.classList.add('prepend-skip-anim');
            }
            cursor.after(it.el);
            it.el.dataset.nfVirtualMountedOnce = '1';
          }
          cursor = it.el;
        }
        if (cursor.nextElementSibling !== bottomSpacer) {
          cursor.after(bottomSpacer);
        }
        windowStart = nextStart;
        windowEnd = nextEnd;
      }

      topSpacer.style.height = `${sumHeight(0, nextStart)}px`;
      let bottomH = 0;
      for (let i = nextEnd + 1; i < items.length; i++) {
        if (items[i].el.parentNode !== container) {
          bottomH += items[i].height || DEFAULT_ROW_HEIGHT;
        }
      }
      bottomSpacer.style.height = `${bottomH}px`;

      if (prevAnchorTop !== null && anchorItem && anchorItem.el.isConnected) {
        const newAnchorTop = anchorItem.el.getBoundingClientRect().top;
        const delta = newAnchorTop - prevAnchorTop;
        if (Math.abs(delta) > 0.5) {
          container.scrollTop += delta;
        }
      }

      // 贴底分支的收尾：窗口换成「最后 N 行」后，估算占位与实测行高的差额会把视口
      // 从末端抬起来（scrollHeight 变小）；这里按实测末端钉回去 —— 「滚到底」的语义
      // 是末条完整贴住容器底的内垫，不是「滚到末端估值的尽头」。
      if (pinEnd) pinToEnd();

      // 异步测量当前已挂载行真实高度，放到独立定时器中避免与 rAF 帧渲染叠出长任务
      if (measureTimer) clearTimeout(measureTimer);
      measureTimer = setTimeout(() => {
        measureTimer = 0;
        if (!container.isConnected) return;
        for (let i = windowStart; i <= windowEnd; i++) {
          const it = items[i];
          if (it && it.el.isConnected) {
            const h = measureOuterHeight(it.el);
            if (h > 0) it.height = h;
          }
        }
        // 实测高度落账后几何会变（估算 72 → 实测 ~30），贴底态要再钉一次，
        // 否则末条又会被抬离容器底（= 作者报的那条死白）。
        if (atScrollEnd()) pinToEnd();
      }, 80);
    } finally {
      internalMutating = false;
    }
  }

  /** 贴底态：容器已经在滚动末端（容差 1px = 亚像素取整，不是经验值）。 */
  function atScrollEnd() {
    return container.scrollHeight - container.scrollTop - container.clientHeight <= 1;
  }

  /** 把视口钉回末端（滚到底就是滚到底：不因估算高度误差停在末条之上）。 */
  function pinToEnd() {
    const max = container.scrollHeight - container.clientHeight;
    if (Math.abs(max - container.scrollTop) > 0.5) container.scrollTop = max;
  }

  function scheduleReconcile() {
    if (rafPending) return;
    rafPending = requestAnimationFrame(() => {
      rafPending = 0;
      // ── 贴底分支（作者 2026-12-05 21:01「后台智能体对话窗口底部有一大段截断」）──
      // 断因：滚动路径此前恒按 `computeRange(false)` 以**估算行高**
      // （DEFAULT_ROW_HEIGHT = 72）把 scrollTop 映射成窗口起点。工具卡实测只有
      // ~30px，估算永远偏大 ⇒ 窗口落在真实末行之前，末尾那些行留在 bottomSpacer
      // 里按 72px 占位、永远不会被渲染：滚到底视口照样到不了末条，末条之下是一条
      // **内容吃不到的死白**（实测 1440×900：scrollH 2015、scrollTop 1455（已在
      // 末端）、末行 bottom 369.9、容器底 748 ⇒ 死白 378.1px）。
      // 判定改用**实测距离**：已经在末端 ⇒ 窗口取「最后 MAX_WINDOW_ROWS 行」
      // （computeRange(true) 分支本就在册，只是滚动路径从没走进去），并钉回末端。
      const atEnd = atScrollEnd();
      reconcile({ anchorBottom: atEnd, pinEnd: atEnd });
    });
  }

  // 监听实时流式追加的新节点，纳入 items 末尾并保持 bottomSpacer 在末位
  const childObserver = new MutationObserver((mutations) => {
    if (internalMutating) return;
    let addedCount = 0;
    let addedH = 0;
    for (const m of mutations) {
      for (const n of m.addedNodes) {
        if (!(n instanceof HTMLElement)) continue;
        if (n === historyBar || n === topSpacer || n === bottomSpacer) continue;
        if (items.some((it) => it.el === n)) continue;
        const h = n.offsetHeight || DEFAULT_ROW_HEIGHT;
        items.push({ el: n, height: h, pinned: true });
        addedCount++;
        addedH += h;
      }
    }
    if (addedCount > 0) {
      // 仅当追加前用户处于贴底态时才贴底锚定；上翻看历史时绝不把视口拽回底部
      const distBefore = container.scrollHeight - addedH - container.scrollTop - container.clientHeight;
      const atBottom = distBefore < 80;
      // 取消较老行的 pinned 标记，只保留最后 2 行为 pinned
      for (let i = 0; i < items.length - 2; i++) items[i].pinned = false;
      reconcile({ anchorBottom: atBottom });
    }
  });
  childObserver.observe(container, { childList: true });

  return {
    historyBar,
    get items() { return items; },
    setHistoryBarState({ loading, hasMore, hasItems, failed, onLoadMore, onRetry }) {
      ensureScaffold();
      historyBar.textContent = '';
      if (loading) {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'bgagent-load-more-btn';
        btn.disabled = true;
        btn.setAttribute('aria-busy', 'true');
        btn.textContent = '正在加载更早的消息…';
        historyBar.appendChild(btn);
        historyBar.hidden = false;
      } else if (failed && !hasItems) {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'bgagent-load-more-btn';
        btn.textContent = t('bgagent.historyLoadFailed');
        btn.addEventListener('click', () => {
          if (typeof onRetry === 'function') onRetry();
        });
        historyBar.appendChild(btn);
        historyBar.hidden = false;
      } else if (hasMore) {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'bgagent-load-more-btn';
        btn.textContent = '加载更早的消息';
        btn.addEventListener('click', () => {
          if (typeof onLoadMore === 'function') onLoadMore();
        });
        historyBar.appendChild(btn);
        historyBar.hidden = false;
      } else if (hasItems) {
        const endEl = document.createElement('div');
        endEl.className = 'bgagent-history-end';
        endEl.textContent = '已加载全部消息';
        historyBar.appendChild(endEl);
        historyBar.hidden = false;
      } else {
        historyBar.hidden = true;
      }
    },
    setInitialRows(elements) {
      internalMutating = true;
      try {
        for (const it of items) {
          if (it.el.parentNode === container) it.el.remove();
        }
        items = [];
        windowStart = 0;
        windowEnd = -1;
        for (const el of elements) {
          if (!(el instanceof HTMLElement)) continue;
          el.dataset.nfVirtualHistory = '1';
          items.push({ el, height: DEFAULT_ROW_HEIGHT, pinned: false });
        }
      } finally {
        internalMutating = false;
      }
      reconcile({ anchorBottom: true, pinEnd: true });
    },
    appendRows(elements, { followBottom = false } = {}) {
      const valid = elements.filter((el) => el instanceof HTMLElement);
      if (valid.length === 0) return;
      for (const el of valid) {
        el.dataset.nfVirtualHistory = '1';
        if (el.classList.contains('row')) el.classList.add('prepend-skip-anim');
        items.push({ el, height: DEFAULT_ROW_HEIGHT, pinned: false });
      }
      reconcile({ anchorBottom: !!followBottom, pinEnd: !!followBottom });
    },
    replaceTailFrom(keepCount, elements, { followBottom = false } = {}) {
      const keep = Math.max(0, Math.min(keepCount, items.length));
      const valid = elements.filter((el) => el instanceof HTMLElement);
      internalMutating = true;
      try {
        for (let i = keep; i < items.length; i++) {
          if (items[i].el.parentNode === container) items[i].el.remove();
        }
        items = items.slice(0, keep);
        windowEnd = Math.min(windowEnd, keep - 1);
        for (const el of valid) {
          el.dataset.nfVirtualHistory = '1';
          if (el.classList.contains('row')) el.classList.add('prepend-skip-anim');
          items.push({ el, height: DEFAULT_ROW_HEIGHT, pinned: false });
        }
      } finally {
        internalMutating = false;
      }
      reconcile({ anchorBottom: !!followBottom, pinEnd: !!followBottom });
    },
    pinToEnd,
    prependRows(elements) {
      const valid = elements.filter((el) => el instanceof HTMLElement);
      if (valid.length === 0) return;

      const newItems = valid.map((el) => {
        el.dataset.nfVirtualHistory = '1';
        return { el, height: DEFAULT_ROW_HEIGHT, pinned: false };
      });

      // 若当前窗口不在列表最顶部，且不需要立刻挂载新加的顶部行，直接增量更新 topSpacer 与 scrollTop，避免强制回流
      if (windowStart > 0 && container.scrollTop > WINDOW_OVERSCAN_PX) {
        const addedH = newItems.length * DEFAULT_ROW_HEIGHT;
        items = newItems.concat(items);
        windowStart += newItems.length;
        windowEnd += newItems.length;
        internalMutating = true;
        try {
          topSpacer.style.height = `${sumHeight(0, windowStart)}px`;
          container.scrollTop += addedH;
        } finally {
          internalMutating = false;
        }
        return;
      }

      // 锚定当前窗口第一行位置
      const anchorItem = items[windowStart] || null;
      const prevTop = (anchorItem && anchorItem.el.isConnected)
        ? anchorItem.el.getBoundingClientRect().top - container.getBoundingClientRect().top
        : null;

      items = newItems.concat(items);
      windowStart += newItems.length;
      windowEnd += newItems.length;

      // 保持当前锚点附近窗口
      internalMutating = true;
      try {
        topSpacer.style.height = `${sumHeight(0, windowStart)}px`;
        if (prevTop !== null && anchorItem && anchorItem.el.isConnected) {
          const newTop = anchorItem.el.getBoundingClientRect().top - container.getBoundingClientRect().top;
          container.scrollTop += (newTop - prevTop);
        }
      } finally {
        internalMutating = false;
      }
      reconcile({ anchorBottom: false });
    },
    onScroll() {
      scheduleReconcile();
    },
    collapseForHidden() {
      // 关闭弹窗/切走时只保留最后 6 行或全部卸载，降低隐藏树 DOM 规模
      if (rafPending) { cancelAnimationFrame(rafPending); rafPending = 0; }
      if (measureTimer) { clearTimeout(measureTimer); measureTimer = 0; }
      internalMutating = true;
      try {
        const keepFrom = Math.max(0, items.length - 6);
        for (let i = 0; i < keepFrom; i++) {
          if (items[i].el.parentNode === container) items[i].el.remove();
        }
        windowStart = keepFrom;
        windowEnd = items.length - 1;
        topSpacer.style.height = `${sumHeight(0, windowStart)}px`;
        bottomSpacer.style.height = '0px';
      } finally {
        internalMutating = false;
      }
    },
    destroy() {
      if (rafPending) { cancelAnimationFrame(rafPending); rafPending = 0; }
      if (measureTimer) { clearTimeout(measureTimer); measureTimer = 0; }
      childObserver.disconnect();
      items = [];
    },
  };
}
