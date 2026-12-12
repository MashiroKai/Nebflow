// js/diffView/shell.js — 差异组件的**引擎无关外壳层**（canvas-diff-p0 批，
// 2026-12-01；方案 §三：Shell + EngineAdapter 薄适配器，报告见
// D:/projects/general/.batch-reports/CanvasDiff查看器P0方案__20261201_173215.md）。
//
// 职责（边界铁律：本文件**不得** import CodeMirror 或 Monaco —— 只经
// EngineAdapter 与引擎通信；换引擎 = 换 adapter，外壳零重写）：
//   ① 吸顶信息条（.nf-dv-subbar）：只留 +N/−M 与 `‹ i/N ›`（定稿 ① 顶部去重，
//      2026-12-02；文件名归 .canvas-header / .mf-strip 激活芯片，不再三处重复）。
//      反馈批 r3（作者看图令 2026-12-02：状态条改成「灵动岛胶囊」）：信息原样
//      （+N/−M＋‹ i/N ›），容器换**现成灵动岛胶囊** `.tfl-capsule`（主会话顶带
//      「● N 待办」同一颗——todo-face.css 单源，圆点/底色/字号/内边距全跟现成
//      组件走；本文件只落座位，见 css/diffView.css §外壳层块）。
//   ★ 锚点图标语言（diff 设计统一批 2026-12-11，作者令）——**所有面、所有端同形
//     同字**：`✓✓` = 全部接受 / `✕` = 全部拒绝 / `✓` `✕` = 逐块接受、拒绝 /
//     `‹i/N›` = 逐处导航。凡是 diff 面（审阅页签、文件页签 Diff 视角、delegate
//     完工卡徽标）都只说这一门语言：文字条（「全部接受/全部拒绝」+键位提示串）
//     退役，键位说明改挂 tooltip / 长按提示（chromeButton 的 hint）。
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

import { setHtmlTree } from '../dom.js';
import { noticeElement, onNoticeChange } from '../canvasNotify.js';
import { ledgerVisible } from '../diffEntryGate.js';

/** 桌面/手机按钮位唯一落点配置（语义单源；座位类 ↔ css/diffView.css §P0 块互为镜像）。
 *  seat 语义：'fab-row' = 右缘 Ask 同行辅助圆钮（note 位第 1 格，entry 第 2 格，
 *  与 .ask-fab 同一 token 座）；'pane-left' = 左下角 Canvas 圆钮位（与视角切换
 *  并列，桌面端全部接受/拒绝确认落位）；'band-left' = 手机底部控件带左段
 *  （查找/引用位替换）。slot = 同 seat 内的格序（0 起），CSS 按 slot 算格距。 */
export const DIFF_VIEW_CHROME = {
  desktop: {
    diffEntry: { seat: 'fab-row', slot: 2, icon: 'diff', title: '进入 Diff 视角' },
    // 定稿 ③（2026-12-02）：双勾 = 全部剩余块；全部拒绝定稿（stage2 2026-12-02）：
    // C1 族单叉（plain ✕，不带圈/计数点，与逐块拒绝同形同字）；悬停 title =「全部接受 / 全部拒绝」。
    acceptAll: { seat: 'pane-left', slot: 0, icon: 'checks', title: '全部接受' },
    rejectAll: { seat: 'pane-left', slot: 1, icon: 'xx', title: '全部拒绝' },
    exit: { seat: 'fab-row', slot: 1, icon: 'eye', title: '回原视角' },
  },
  mobile: {
    diffEntry: { seat: 'fab-row', slot: 2, icon: 'diff', title: '进入 Diff 视角' },
    acceptAll: { seat: 'band-left', slot: 0, icon: 'checks', title: '全部接受' },
    rejectAll: { seat: 'band-left', slot: 1, icon: 'xx', title: '全部拒绝' },
    exit: { seat: 'fab-row', slot: 1, icon: 'eye', title: '回原视角' },
  },
};

/** Chrome 图标字形（SVG path 单源；stroke 族与 viewers/shared.js 同风格）。
 *  checks = 双勾（Lucide check-check 同形对角布局，定稿 ③ 选 B）。
 *  xx = 单叉（stage2 定稿 2026-12-02：作者选 C1 族单叉，不带圈、不带计数点，
 *  与逐块拒绝 .nf-dv-chunkbtn-reject 同形同字）。 */
const CHROME_ICONS = {
  diff: '<line x1="6" y1="4" x2="6" y2="20"/><circle cx="6" cy="6" r="2"/><line x1="18" y1="4" x2="18" y2="20"/><circle cx="18" cy="18" r="2"/>',
  check: '<polyline points="20 6 9 17 4 12"/>',
  checks: '<path d="M18 6 7 17l-5-5"/><path d="m22 10-7.5 7.5L13 16"/>',
  x: '<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/>',
  xx: '<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/>',
  eye: '<path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/>',
};

/** 渲染增删计数（+N 成功色 / −M 危险色，符号与颜色并存，色盲可辨）。
 *  @param {HTMLElement} el
 *  @param {string} rawCounts */
export function renderDiffCounts(el, rawCounts) {
  el.textContent = '';
  const parts = String(rawCounts ?? '').trim().split(/\s+/).filter(Boolean);
  parts.forEach((part, idx) => {
    if (idx > 0) el.append(document.createTextNode(' '));
    if (/^\+/.test(part)) {
      const s = document.createElement('span');
      s.className = 'nf-dv-count-add';
      s.textContent = part;
      el.append(s);
    } else if (/^[−-]/.test(part)) {
      const s = document.createElement('span');
      s.className = 'nf-dv-count-del';
      s.textContent = part;
      el.append(s);
    } else {
      el.append(document.createTextNode(part));
    }
  });
}

/** 造一颗外壳 chrome 圆钮（canvas-button g2-fab 家族 = 材质/六态由 glass.css
 *  共享档供给，几何/座位归 css/diffView.css §P0 块 —— 不新开第二份实现）。
 *  定稿 ③：`hint` 有值时长按 500ms 弹一次性说明（「接受全部剩余块」），放手约
 *  0.9s 自动收 —— 手机无悬停 title 的语义补偿。 */
export function chromeButton(kind, icon, title, hint) {
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'canvas-button g2-fab canvas-diff-fab canvas-diff-' + kind;
  b.setAttribute('data-nf-diff-chrome', kind);
  b.setAttribute('aria-label', title);
  b.title = title;
  setHtmlTree(b, '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">'
    + (CHROME_ICONS[icon] || '') + '</svg>');
  if (hint) {
    let holdTimer = 0;
    let tip = null;
    const hideTip = () => { if (tip) { tip.remove(); tip = null; } };
    const showTip = () => {
      hideTip();
      tip = document.createElement('div');
      tip.className = 'nf-dv-holdhint';
      tip.setAttribute('role', 'status');
      tip.textContent = hint;
      document.body.append(tip);
      const r = b.getBoundingClientRect();
      tip.style.left = Math.max(8, Math.round(r.left + r.width / 2 - (tip.offsetWidth || 0) / 2)) + 'px';
      tip.style.top = Math.max(8, Math.round(r.top - (tip.offsetHeight || 0) - 8)) + 'px';
    };
    const onDown = () => { hideTip(); clearTimeout(holdTimer); holdTimer = setTimeout(showTip, 500); };
    const onUp = () => { clearTimeout(holdTimer); setTimeout(hideTip, 900); };
    b.addEventListener('pointerdown', onDown);
    b.addEventListener('pointerup', onUp);
    b.addEventListener('pointercancel', onUp);
    b.addEventListener('pointerleave', () => { clearTimeout(holdTimer); hideTip(); });
  }
  return b;
}

/** 全量动作钮对（**单源**：审阅页签底栏与文件页签 Diff 视角共用这一份渲染）。
 *  锚点语言（作者令 2026-12-11）：`✓✓` = 全部接受、`✕` = 全部拒绝，与 Diff 视角
 *  页签级圆钮**同形同字同座位族**（同一 `chromeButton` = 同一材质/几何/六态）。
 *  键位说明不再占一行文字条，改挂 title（悬停）与长按提示（触屏），
 *  aria-keyshortcuts 保留给读屏（所有权仍在 askEditReview.js 的键盘 handler）。
 *  @param {{ tt?: (zh: string, en: string) => string,
 *            conf?: typeof DIFF_VIEW_CHROME.desktop,
 *            onAccept?: Function, onReject?: Function }} [opts] */
export function allActionButtons(opts = {}) {
  const tt = opts.tt || ((zh) => zh);
  const conf = opts.conf || DIFF_VIEW_CHROME.desktop;
  const isMac = /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent);
  const keyHint = isMac ? tt('⌘↩', '⌘↩') : tt('Ctrl+Enter', 'Ctrl+Enter');
  const keyHintReject = isMac ? tt('⌘⌫', '⌘⌫') : tt('Ctrl+Backspace', 'Ctrl+Backspace');
  const make = (kind, title, hint, shortcuts, onPick) => {
    const seat = kind === 'accept-all' ? conf.acceptAll : conf.rejectAll;
    const b = chromeButton(kind, seat.icon, title, hint);
    b.classList.add('nf-dv-actionbtn');
    b.setAttribute('data-chunk-action', kind === 'accept-all' ? 'accept' : 'reject');
    b.setAttribute('data-scope', 'all');
    b.setAttribute('aria-keyshortcuts', shortcuts);
    if (typeof onPick === 'function') b.addEventListener('click', (e) => { e.preventDefault(); onPick(); });
    return b;
  };
  return [
    make('accept-all', tt('全部接受', 'Accept all'),
      `${tt('接受全部剩余块', 'Accept all remaining blocks')} · ${keyHint}`,
      'Meta+Enter Control+Enter', opts.onAccept),
    make('reject-all', tt('全部拒绝', 'Reject all'),
      `${tt('拒绝全部剩余块', 'Reject all remaining blocks')} · ${keyHintReject}`,
      'Meta+Backspace Control+Backspace', opts.onReject),
  ];
}

/** 统一导航胶囊（**单源，两态一组件**——作者令 2026-12-11「导航胶囊两态合一」）：
 *  · state 'pending' = 审阅页签面：`+N −M` · `N 块待审` · `‹i/N›`；
 *  · state 'nav'     = 文件页签 Diff 视角面：`+N −M` · `‹i/N›`。
 *  两态共用同一渲染（本函数）、同一容器族与同一套样式（css/diffView.css §外壳层
 *  胶囊块，状态只经 data-cap-state 分流是否多一段「待审」读数）。
 *  「有账必有导航」：只要有未审块，两态都带 ‹i/N› 导航——审阅页签此前无导航的
 *  skipFloat 分支随本批退役。
 *  @param {{ state: 'pending'|'nav', counts?: string, pending?: string,
 *            tt?: (zh: string, en: string) => string }} o */
export function buildDiffCapsule(o) {
  const tt = o.tt || ((zh) => zh);
  const state = o.state === 'pending' ? 'pending' : 'nav';
  const subbar = document.createElement('div');
  subbar.className = 'nf-dv-subbar';
  const capsule = document.createElement('div');
  capsule.className = 'nf-dv-subbar-capsule tfl-capsule';
  capsule.setAttribute('data-cap-state', state);
  const dot = document.createElement('span');
  dot.className = 'tfl-capsule-dot';
  dot.setAttribute('aria-hidden', 'true');
  capsule.append(dot);
  let countsEl = null;
  if (o.counts) {
    countsEl = document.createElement('span');
    countsEl.className = 'nf-dv-subbar-counts';
    renderDiffCounts(countsEl, o.counts);
    capsule.append(countsEl);
  }
  let pendingEl = null;
  if (state === 'pending' && o.pending) {
    // 分隔符（2026-12-11 打回 ①）：计数尾数与「N 块待审」的块数此前连写成
    // 「−44 块待审」/「−33 块待审」（桌机、手机实拍均现）。段间恒插一枚 `·`
    // （纯装饰，读屏不念）+ CSS 段距 ⇒ 任何数字相邻都无歧义。
    if (o.counts) {
      const sep = document.createElement('span');
      sep.className = 'nf-dv-subbar-sep';
      sep.setAttribute('aria-hidden', 'true');
      sep.textContent = '·';
      capsule.append(sep);
    }
    pendingEl = document.createElement('span');
    pendingEl.className = 'nf-dv-subbar-pending';
    pendingEl.textContent = o.pending;
    capsule.append(pendingEl);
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
  capsule.append(nav);
  subbar.append(capsule);
  return { subbar, capsule, countsEl, pendingEl, nav, prevBtn, pos, nextBtn };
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
 *            hasOwnTitle?: boolean, tt?: (zh: string, en: string) => string }} opts */
export function mountShell(root, opts) {
  const adapter = opts.adapter;
  const tt = opts.tt || ((zh) => zh);
  const info = opts.info && (opts.info.file || opts.info.counts || opts.info.status) ? opts.info : null;

  // ── ① 顶部状态 = 灵动岛胶囊（反馈批 r3 2026-12-02）：信息仍是定稿 ① 的
  //    +N/−M 与 ‹ i/N ›（只挪容器），胶囊本体 = 现成 `.tfl-capsule`（主会话
  //    「● N 待办」同一颗：圆点 + 一行读数，扁平淡底、圆角 999、mono 11px、
  //    内边距 --tfl-cap-pad-x 全跟现成组件，本文件零新造样式）。座位（悬浮在
  //    内容之上、挂在 Canvas 顶部胶囊下方）在 css/diffView.css §外壳层块。
  //    导航 ‹ › 在胶囊内改小件（箭头文本钮），命中区用透明 padding 外扩补回
  //    ≥44px（CSS 侧）—— 26px 胶囊高装不下 44px 盒，触控档由外扩命中面兑现。
  const capState = opts.capsule && opts.capsule.state === 'pending' ? 'pending' : 'nav';
  const pendingText = capState === 'pending' ? String((opts.capsule && opts.capsule.pending) || '') : '';
  const cap = buildDiffCapsule({
    state: capState,
    counts: info && info.counts ? info.counts : '',
    pending: pendingText,
    tt,
  });
  const subbar = cap.subbar;
  const capsule = cap.capsule;
  const { pos, prevBtn, nextBtn } = cap;

  // ── 收尾令（2026-12-02 14:5x 退回①）：**同带已有组件自建标题胶囊**（页/流形态
  //    title chip：「notes.md · +N −M · N 块待审」，index.js hasOwnTitle）且本面在
  //    canvas pane 内走浮动座时——浮动状态胶囊再挂上去就是同带相撞 + 信息重复
  //    （实拍 askreview 页签胶囊压住标题胶囊半截）⇒ 跳挂浮动胶囊。文件页签 Diff
  //    视角（chrome:'tab'，无自建标题）不受影响——灵动岛胶囊照常；纯流形态（无
  //    pane，静态流内行）也不受影响（无相撞面，既有行为保留）。元素仍创建（返回
  //    值 API 兼容），只是不入树。
  // ── 两态合一（作者令 2026-12-11「导航胶囊两态合一 · 有账必有导航」）：
  //    收尾令 14:5x 的 skipFloat 分支（自建标题胶囊的面干脆不挂浮动胶囊）**退役**。
  //    自建标题胶囊的面（审阅页签）改为：标题胶囊只留文件名，计数 + 待审读数 +
  //    逐处导航**全部**归这颗共享胶囊，座位挂到标题胶囊**下方**（见 seatSync 的
  //    第二把尺）——信息零重复、导航缺位补齐、两态共用同一组件同一座位。
  //    响应式门控（同令 d）：无未审账（无待审读数且引擎零变更块）⇒ 胶囊整个不挂
  //    （DOM 零残留，不留 0/0 空胶囊）。
  const ownsTitleEl = opts.hasOwnTitle === true ? root.querySelector('.nf-dv-title') : null;
  const closestPane = root.closest ? root.closest('.canvas-tab-pane') : null;
  const pane = closestPane instanceof HTMLElement ? closestPane : null;
  const hasLedger = ledgerVisible(adapter.getChangeCount(), pendingText);
  let seatRaf = 0;
  let seatObs = null;
  let seatOffNotice = null;
  let clearPending = false;

  if (hasLedger) root.prepend(subbar);

  // ── 悬浮座纵位同步 + 正文初态占位（退回修补 + 收尾令 14:5x ③）：实测几何写入
  //    pane 级 `--dv-subbar-top`（胶囊 top）与 `--dv-clear-top`（正文初态让位），
  //    CSS 只消费（缺省回退原值/0）。基座两把尺（都读**真实 rect**，不读 token 链
  //    —— --mf-strip-h 是 var(--mchrome-clear) 的 calc 链，自定义属性
  //    getComputedStyle 不化简 calc，parseFloat 必 NaN）：
  //    · 桌面 = 卡头胶囊 `.canvas-header` 底缘 + --ds-space-2 —— 挂在 header
  //      **下方**（实拍 top:12px 与 header 同带居中 = 被盖不可见，硬伤①）；
  //    · 手机 = `.mf-strip` 底缘 + --ds-space-1（与 CSS 的 --mf-strip-h 档同一读法）。
  //    · 追加尺：「磁盘有更新」提示条 `.canvas-update-hint`（canvas.js 迟滞腿，
  //      pane 流内首件）在场 ⇒ 其底缘 + --ds-space-1 与基座取大 —— 胶囊让到
  //      提示条下方，撤场/滚走即回常位（硬伤②最小让位；提示条体系归既有批，
  //      这里只读几何，不碰通知逻辑）。
  //    · 占位（③）：--dv-clear-top = 首行顶距胶囊底缘的差额（**按 .cm-line 实测**，
  //      根内已有安全顶/内距不可粗算）+ --ds-space-2，累加到 cm-scroller padding-top
  //      —— 首屏内容让出胶囊高度，滚动语义不变（占位随流滚走，内容从胶囊下滚过，
  //      灵动岛同一读法）。**只在挂载/提示条挂撤/resize 且未滚动时重算**，滚动不
  //      重算 —— 占位是静态的，正文照常从胶囊下滚过，不被动态顶开。
  const seatSync = (withClear) => {
    seatRaf = 0;
    if (!pane || !pane.isConnected) return;
    const paneTop = pane.getBoundingClientRect().top;
    const num = (v) => parseFloat(v) || 0;
    const tok = getComputedStyle(root);
    const sp1 = num(tok.getPropertyValue('--ds-space-1')) || 4;
    const sp2 = num(tok.getPropertyValue('--ds-space-2')) || 8;
    const mobile = document.body.classList.contains('mobile-layer');
    const strip = mobile ? document.querySelector('.mf-strip') : null;
    const header = mobile ? null : document.querySelector('.canvas-header');
    const base = mobile
      ? ((strip && strip.getClientRects().length
        ? Math.max(0, Math.round(strip.getBoundingClientRect().bottom - paneTop)) + sp1
        : (num(getComputedStyle(document.body).getPropertyValue('--mf-strip-h')) || 48) + sp1))
      : (header && header.getClientRects().length
        ? Math.max(0, Math.round(header.getBoundingClientRect().bottom - paneTop)) + sp2
        : 12);
    // 通知登记表（canvasNotify.noticeElement，判据单源在这里）按页签认领，几何读取
    // 方式不变；文档内该条唯一，登记表未认领时（如提示条先落脚、登记尚未落地）
    // 退回文档级选择器兜底——`noticeElement` 未命中返回 null，兜底不改变主判据。
    const hint = noticeElement('canvas-update-hint', pane)
      || document.querySelector('.canvas-update-hint');
    const hintMin = hint && hint.getClientRects().length
      ? Math.round(hint.getBoundingClientRect().bottom - paneTop) + sp1
      : 0;
    // 第二把尺（两态合一令）：自建标题胶囊的面（审阅页签）——浮动胶囊挂标题胶囊
    // **下方**（底缘 + --ds-space-2），与第一把尺取大。标题胶囊只留文件名，计数与
    // 待审读数归胶囊，同带不再有两颗说同一件事的胶囊。
    const titleMin = ownsTitleEl && ownsTitleEl.getClientRects().length
      ? Math.round(ownsTitleEl.getBoundingClientRect().bottom - paneTop) + sp2
      : 0;
    const top = Math.max(base, hintMin, titleMin);
    pane.style.setProperty('--dv-subbar-top', `${top}px`);
    if (withClear) {
      // 占位（③）按**首行实位**精算（根内已有安全顶/内距，粗算会过让）：首行顶
      // 距胶囊底缘不足一档呼吸 ⇒ 把差额累加到 --dv-clear-top（CSS = cm-scroller
      // padding-top）。只修初态：scroller 已滚动（scrollTop>0）时不占位——正文
      // 该从胶囊下滚过，不该被顶开。
      const sc = root.querySelector('.cm-scroller');
      if (sc && sc.scrollTop <= 0) {
        const capH = Math.round(capsule.getBoundingClientRect().height) || 26;
        const capBottomVp = paneTop + top + capH;
        const line = root.querySelector('.cm-line');
        const lineTop = line ? line.getBoundingClientRect().top : null;
        const cur = parseFloat(getComputedStyle(sc).paddingTop) || 0;
        const need = lineTop != null ? Math.max(0, capBottomVp + sp2 - lineTop) : 0;
        pane.style.setProperty('--dv-clear-top', `${Math.round(cur + need)}px`);
      }
    }
  };
  const seatQueue = (withClear) => {
    if (withClear) clearPending = true;
    if (!seatRaf) seatRaf = requestAnimationFrame(() => {
      seatRaf = 0;
      const wc = clearPending;
      clearPending = false;
      seatSync(wc);
    });
  };
  const onSeatScroll = () => seatQueue(false);   // 滚动只让位，占位不重算
  const onSeatResize = () => seatQueue(true);
  // 门控两态合一（作者令 2026-12-11「有账必有导航」）：skipFloat 分支已随本批退役，
  // 改按 hasLedger —— 无未审账时胶囊不挂（DOM 零残留），座位工作整体跳过。
  if (pane && hasLedger) {
    seatQueue(true);
    seatObs = new MutationObserver(() => seatQueue(true));   // 页签自身内容变（含正文占位）⇒ 重算
    seatObs.observe(pane, { childList: true });
    // 提示条挂/撤的触发源（缺陷 2）：胶囊不在本页签内（挂 #canvas-notify-host），
    // 页签 MutationObserver 看不到它 ⇒ 订阅通知登记表的变更（判据单源在彼处）。
    seatOffNotice = onNoticeChange(() => seatQueue(true));
    pane.addEventListener('scroll', onSeatScroll, { passive: true });
    window.addEventListener('resize', onSeatResize);
  }

  // ── 计数与导航（末块 › 绕回首块；‹ 对称 —— M12）──────────────────────────
  let n = 0;
  let i = 0;
  // 响应式门控（两态合一令 d）：账清（无待审读数且引擎零变更块）⇒ 胶囊退场
  // （data-empty 交给 CSS display:none，DOM 不删以便同一实例随账回场）。
  const sync = () => {
    pos.textContent = `${n > 0 ? i + 1 : 0}/${n}`;
    prevBtn.disabled = nextBtn.disabled = n === 0;
    const empty = n === 0 && !pendingText;
    subbar.toggleAttribute('data-empty', empty);
    subbar.hidden = empty;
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
    if (seatRaf) cancelAnimationFrame(seatRaf);
    seatObs?.disconnect();
    seatOffNotice?.();
    if (pane) {
      pane.removeEventListener('scroll', onSeatScroll);
      window.removeEventListener('resize', onSeatResize);
    }
    subbar.remove();
  };

  return { subbar, destroy };
}
