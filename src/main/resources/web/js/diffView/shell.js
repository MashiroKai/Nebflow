// js/diffView/shell.js — 差异组件的**引擎无关外壳层**（canvas-diff-p0 批，
// 2026-12-01；方案 §三：Shell + EngineAdapter 薄适配器，报告见
// D:/projects/general/.batch-reports/CanvasDiff查看器P0方案__20261201_173215.md）。
//
// 职责（边界铁律：本文件**不得** import CodeMirror 或 Monaco —— 只经
// EngineAdapter 与引擎通信；换引擎 = 换 adapter，外壳零重写）：
//   ① 吸顶信息条（.nf-dv-subbar）：文件信息（文件名 + +N/−M）+ `‹ i/N ›` 变更导航。
//      确认令（派发席 2026-12-01）：吸顶条**只放**这两样 —— 标题/动作区都不进。
//   ② 键盘：`n` 下一处 / `N` 上一处 / `Alt+↓` 下一处 / `Alt+↑` 上一处。
//   ③ 手势：正文水平左滑 >48px = 下一处、右滑 = 上一处；垂直滚动不误触。
//   ④ 桌面/手机按钮位**唯一落点配置**（DIFF_VIEW_CHROME，见下）——两处布局
//      一处易改（派发席确认令）；CSS 侧的座位规则在 css/diffView.css §P0 块，
//      本配置是语义单源，两者互为镜像（改座位先改这里，再同步 CSS 类）。
//
// EngineAdapter 契约（由 js/diffView/index.js 的 CM6 ReviewEngine 实现；P1 的
// Monaco ReadEngine 实现同一契约）：
//   getChangeCount() / getActiveIndex() — 变更块总数 N 与当前索引 i
//   goToChange(i)                       — 滚动定位第 i 处变更（含聚焦高亮环）
//   onChangeIndex(cb)                   — 引擎侧变化（手动滚动等）回调 (i, N)
//   surface                             — 手势宿主元素（编辑面）
//   destroy()                           — 外壳拆除时反初始化引擎侧监听
//   负控接缝：_navEnabled / _swipeEnabled（缺省 true；测试定向负控置 false）

/** 桌面/手机按钮位唯一落点配置（语义单源；座位类 ↔ css/diffView.css §P0 块互为镜像）。
 *  seat 语义：'fab-row' = 右缘 Ask 同行辅助圆钮（note 位第 1 格，entry 第 2 格，
 *  与 .ask-fab 同一 token 座）；'pane-left' = 左下角 Canvas 圆钮位（与视角切换
 *  并列，桌面端全部接受/拒绝确认落位）；'band-left' = 手机底部控件带左段
 *  （查找/引用位替换）。slot = 同 seat 内的格序（0 起），CSS 按 slot 算格距。 */
export const DIFF_VIEW_CHROME = {
  desktop: {
    diffEntry: { seat: 'fab-row', slot: 2, icon: 'diff', title: '进入 Diff 视角' },
    acceptAll: { seat: 'pane-left', slot: 0, icon: 'check', title: '全部接受' },
    rejectAll: { seat: 'pane-left', slot: 1, icon: 'x', title: '全部拒绝' },
    exit: { seat: 'fab-row', slot: 1, icon: 'eye', title: '回原视角' },
  },
  mobile: {
    diffEntry: { seat: 'fab-row', slot: 2, icon: 'diff', title: '进入 Diff 视角' },
    acceptAll: { seat: 'band-left', slot: 0, icon: 'check', title: '全部接受' },
    rejectAll: { seat: 'band-left', slot: 1, icon: 'x', title: '全部拒绝' },
    exit: { seat: 'fab-row', slot: 1, icon: 'eye', title: '回原视角' },
  },
};

/** Chrome 图标字形（SVG path 单源；stroke 族与 viewers/shared.js 同风格）。 */
const CHROME_ICONS = {
  diff: '<line x1="6" y1="4" x2="6" y2="20"/><circle cx="6" cy="6" r="2"/><line x1="18" y1="4" x2="18" y2="20"/><circle cx="18" cy="18" r="2"/>',
  check: '<polyline points="20 6 9 17 4 12"/>',
  x: '<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/>',
  eye: '<path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/>',
};

/** 造一颗外壳 chrome 圆钮（canvas-button g2-fab 家族 = 材质/六态由 glass.css
 *  共享档供给，几何/座位归 css/diffView.css §P0 块 —— 不新开第二份实现）。 */
export function chromeButton(kind, icon, title) {
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'canvas-button g2-fab canvas-diff-fab canvas-diff-' + kind;
  b.setAttribute('data-nf-diff-chrome', kind);
  b.setAttribute('aria-label', title);
  b.title = title;
  b.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">'
    + (CHROME_ICONS[icon] || '') + '</svg>';
  return b;
}

const KEY_SKIP = 'input, textarea, select, [contenteditable], [contenteditable] *';

function typingTarget(e) {
  const t = /** @type {Element|null} */ (e.target instanceof Element ? e.target : null);
  return !t || t.closest(KEY_SKIP) !== null;
}

function shellVisible(root) {
  return root.isConnected && root.offsetParent !== null;
}

/** Mount the engine-agnostic shell into the component root.
 *  @param {HTMLElement} root — `.nf-dv` component root
 *  @param {{ adapter: any, info: null | { file: string, counts: string, status: string, path: string },
 *            tt?: (zh: string, en: string) => string }} opts */
export function mountShell(root, opts) {
  const adapter = opts.adapter;
  const tt = opts.tt || ((zh) => zh);
  const info = opts.info && (opts.info.file || opts.info.counts || opts.info.status) ? opts.info : null;

  // ── ① 吸顶信息条：文件信息 + ‹ i/N ›（确认令：只放这两样）────────────────
  const subbar = document.createElement('div');
  subbar.className = 'nf-dv-subbar';
  let fileEl = null;
  let countsEl = null;
  if (info) {
    const infoSeg = document.createElement('span');
    infoSeg.className = 'nf-dv-subbar-info';
    fileEl = document.createElement('span');
    fileEl.className = 'nf-dv-subbar-file';
    fileEl.textContent = info.file || info.path || '';
    if (info.path) fileEl.title = info.path;
    infoSeg.append(fileEl);
    if (info.counts) {
      countsEl = document.createElement('span');
      countsEl.className = 'nf-dv-subbar-counts';
      countsEl.textContent = info.counts;
      infoSeg.append(countsEl);
    }
    subbar.append(infoSeg);
  }
  const nav = document.createElement('span');
  nav.className = 'nf-dv-subbar-nav';
  const prevBtn = document.createElement('button');
  prevBtn.type = 'button';
  prevBtn.className = 'nf-dv-navbtn nf-dv-navbtn-prev';
  prevBtn.textContent = '‹';
  prevBtn.setAttribute('aria-label', tt('上一处变更', 'Previous change'));
  const pos = document.createElement('span');
  pos.className = 'nf-dv-navpos';
  pos.setAttribute('aria-live', 'polite');
  const nextBtn = document.createElement('button');
  nextBtn.type = 'button';
  nextBtn.className = 'nf-dv-navbtn nf-dv-navbtn-next';
  nextBtn.textContent = '›';
  nextBtn.setAttribute('aria-label', tt('下一处变更', 'Next change'));
  nav.append(prevBtn, pos, nextBtn);
  subbar.append(nav);
  root.prepend(subbar);

  // ── 计数与导航（末块 › 绕回首块；‹ 对称 —— M12）──────────────────────────
  let n = 0;
  let i = 0;
  const sync = () => {
    pos.textContent = `${n > 0 ? i + 1 : 0}/${n}`;
    prevBtn.disabled = nextBtn.disabled = n === 0;
  };
  const step = (dir) => {
    if (!adapter._navEnabled) return;                       // 定向负控接缝
    const count = adapter.getChangeCount();
    if (!count) return;
    adapter.goToChange(((adapter.getActiveIndex() + dir) % count + count) % count);
  };
  prevBtn.addEventListener('click', () => step(-1));
  nextBtn.addEventListener('click', () => step(1));
  adapter.onChangeIndex?.((ni, nn) => { i = ni; n = nn; sync(); });
  n = adapter.getChangeCount();
  i = adapter.getActiveIndex();
  sync();

  // ── ② 键盘：n / N / Alt+↑↓（作用域 = 外壳在场可见；输入面不抢）────────────
  const onKey = (e) => {
    if (!shellVisible(root)) return;
    if (typingTarget(e)) return;
    if (e.metaKey || e.ctrlKey) return;
    const k = e.key;
    if (k === 'n') { step(1); e.preventDefault(); }
    else if (k === 'N') { step(-1); e.preventDefault(); }
    else if (k === 'ArrowDown' && e.altKey) { step(1); e.preventDefault(); }
    else if (k === 'ArrowUp' && e.altKey) { step(-1); e.preventDefault(); }
  };
  document.addEventListener('keydown', onKey);

  // ── ③ 手势：水平滑 >48px 切换；垂直滚动不误触（|dy| ≤ 24 且 |dx| ≥ 2|dy|）──
  //    起手在钮/折叠带上不触发（逐块动作与点按展开优先）。
  let touch = null;
  const SWIPE_PX = 48;
  const surface = adapter.surface;
  const onTouchStart = (e) => {
    if (!adapter._swipeEnabled) return;                     // 定向负控接缝
    if (!e.touches || e.touches.length !== 1) return;       // 多指 = 捏合/双指滚动，不抢
    const t = e.touches[0];
    const el = /** @type {Element|null} */ (e.target instanceof Element ? e.target : null);
    if (el && el.closest('button, .cm-chunkButtons, .cm-collapsedLines, a')) return;
    touch = { x: t.clientX, y: t.clientY };
  };
  const onTouchEnd = (e) => {
    if (!touch) return;
    const t = e.changedTouches && e.changedTouches[0];
    const start = touch;
    touch = null;
    if (!t) return;
    const dx = t.clientX - start.x;
    const dy = t.clientY - start.y;
    if (Math.abs(dx) > SWIPE_PX && Math.abs(dy) <= 24 && Math.abs(dx) >= 2 * Math.abs(dy)) {
      step(dx < 0 ? 1 : -1);
    }
  };
  const onTouchCancel = () => { touch = null; };
  surface?.addEventListener?.('touchstart', onTouchStart, { passive: true });
  surface?.addEventListener?.('touchend', onTouchEnd, { passive: true });
  surface?.addEventListener?.('touchcancel', onTouchCancel, { passive: true });

  const destroy = () => {
    document.removeEventListener('keydown', onKey);
    surface?.removeEventListener?.('touchstart', onTouchStart);
    surface?.removeEventListener?.('touchend', onTouchEnd);
    surface?.removeEventListener?.('touchcancel', onTouchCancel);
    subbar.remove();
  };

  return { subbar, destroy };
}
