// askResize.js — Ask 面板「拖拽改尺寸 / 尺寸偏好」的**唯一一份**状态机。
//
// 抽取批（ask-parity 批 2026-12-05，作者令逐字「另外就是主会话的多选ask，那个没和
// canvas的 ask对齐，包括输出的md没渲染，对话框大小不可调，card工具有吗？没有也要
// 加上」）：本段原先整段住在 js/askDock.js（canvas 档），于是**只有 canvas 档**接
// 得到拖柄——主会话多选 Ask 用的是同一个对话框内核（askDialog.js）、同一枚拖柄
// DOM（`[data-ask-resize]`），却没有任何人绑定它：作者看到的「对话框大小不可调」。
// 抽取按「同一面单源」纪律：状态机搬成独立模块，两个消费者（内核 = ask 面；
// askDock = 记事本面）各按同一份实现挂一次，**不复制第二份**几何代码，也不新增
// 第二套持久键（`dock:size:ask` 两档同一个键 = 作者要的「记住上次尺寸」同律）。
//
// ── 拖拽改尺寸（作者令 2026-11-04「允许用户交互拖拽调整对话框大小（拖柄可见、
//    热区 ≥44px，按 Apple HIG）」）─────────────────────────────────────────
// 设计取舍（样张 canvas-ask-resize/mockup.html 即基线）：
//   · **一个把手**在面板左上角，同时改宽（向左拖 = 变宽）与高（向上拖 = 变高）：
//     面板右缘/下缘是钉位（右下角锚定），所以只有左上角是「自由角」——放一个把
//     手就够，不必条形分隔件（少一个可点面 = 少一处误触）。
//   · **桌面与手机同一段实现、同一组 CSS 变量**（宽 = --ask-dock-w，列高 =
//     --ask-col-maxh）。两档的差别只来自视口实测算出的上下限，不是两套代码。
//   · 上下限**每次手势现算**（不缓存）：面板钉位随视口/手机底 dock 变化，
//     缓存的极限值迟早过期。四条硬约束：① 宽不小于 --ds-resize-min-w；
//     ② 左缘不越过视口 --ds-resize-safe 缝；③ 面板顶距视口顶不小于
//     --ds-resize-top-guard（44 = 拖柄热区边长）；④ 把手**不与画布头带浮钮
//     叠压**（`#canvas-head-close` / `#deck-fab` 是 z 250 的 body 级 fixed，
//     压在面板之上 —— 把手一旦钻进去，那一段就是死区，44 热区名存实亡）
//     ⇒ 把手本体永远 100% 可点、且输入条与底部安全区在面板自己的 flex 列里
//     恒在最下方，永不被列压住。
//   · 一切形态/配色走 --ds-* 槽（design-system.css `.ds-resize-handle`），本段只
//     做几何与状态机。
// 组件化范式试点批：**本段原样保留命令式形态**（直接读写 el 与 CSS 变量，不经过
// 渲染树）——它正是试点要验证的「组件范式与命令式几何状态机共存」那一面。

// 记事本批（2026-11-05）：**本段是 ask 面板与记事本共用的唯一一份尺寸状态机**
// ——「被拖的盒子」抽成尺寸面 surface（ask 面见 askDialog.js 的内核实例化，
// 记事本面见 askDock.js ensureInner），本段只按 surface 读几何/写变量，不认识
// 任何一个具体的面板。

import { key } from './branding.js';

/**
 * 尺寸面（surface）：拖拽改尺寸的最小描述。
 *   · name   = 该面的持久化身份（`'ask'` | `'note'`，见 sizeKeyOf ⇒ 键
 *     `dock:size:<name>`；缺省按 'ask' 兜底）。**运行时真值，不是注解字段**：
 *     两个面板共用同一段尺寸状态机，唯一区分就是它。
 *   · panel  = 面板本体（绝对定位、右/下缘钉位 ⇒ 自由角只有左上）
 *   · handle = 左上角拖柄（design-system.css `.ds-resize-handle` 单源）
 *   · track  = 高度受控的可变盒（ask = 气泡列；note = 记文本体）
 *   · footer = 面板内固定高、不可被列压住的底部件（ask = 输入条；note = 无）
 *   · varW/varH = 落尺寸的两条 CSS 变量名（各面自己的）
 *   · onApply = 落尺寸后的钩子（ask 截断线状态机已随缩放空白批退役 ⇒ 两面皆 null；
 *     保留这个槽是为了下一次要写派生量时有单点落位，不必再改状态机）
 *   · lastSize = 最近一次落下的尺寸（视口/层切换时按同一目标重夹）
 * @typedef {{name: string, panel: any, handle: any, track: any, footer: any,
 *   varW: string, varH: string, onApply: (() => void)|null,
 *   lastSize: {w: number, h: number}|null,
 *   contentHost?: HTMLElement|null}} Surface
 */

/** 读某尺寸面的一个 px 令牌（缺/非数值回落 fallback）。 */
function dsPx(surface, name, fallback) {
  const raw = surface && surface.panel ? getComputedStyle(surface.panel).getPropertyValue(name) : '';
  const v = parseFloat(raw);
  return Number.isFinite(v) ? v : fallback;
}

/** 现算上下限（手势每次重算；见上注三条硬约束）。 @param {Surface} surface */
export function resizeLimits(surface) {
  const r = surface.panel.getBoundingClientRect();
  const gap = parseFloat(getComputedStyle(surface.panel).rowGap) || 7; // 面板的列缝
  const inputH = surface.footer ? surface.footer.getBoundingClientRect().height : 0;
  const safe = dsPx(surface, '--ds-resize-safe', 12);
  const topGuard = dsPx(surface, '--ds-resize-top-guard', 44);
  const minW = dsPx(surface, '--ds-resize-min-w', 260);
  const minH = dsPx(surface, '--ds-resize-min-h', 120);
  // 把手外挂量（ask.css 把它挂到面板左上角外侧 14px）：**上限必须把它算进去**，
  // 否则面板左缘贴到安全缝时把手会被顶出视口（本批实测 b2c 抓到：dock.left=12
  // 而 handle.left=−2 ⇒ 命中全丢）。外挂量从 DOM 实测，不在 JS 里复制 14。
  const hr = surface.handle ? surface.handle.getBoundingClientRect() : null;
  const overshoot = hr && hr.width > 0 ? Math.max(0, r.left - hr.left) : 0;
  // 左侧/顶侧硬界：桌面 = **#canvas-panel 的内容框**（面板 overflow:hidden +
  // 顶行 z 30 > dock 24「永不入顶行」）——拖过面板上缘会被裁剪，把手随即离开
  // 命中面（本批实测 b2c：dock.top=44 时把手落进顶行带，五点全丢）。手机层
  // dock 是 body 级 fixed（offsetParent = null），走视口安全缝。
  let minLeft = safe;
  let minTop = topGuard;
  const host = /** @type {HTMLElement|null} */ (surface.panel.offsetParent);
  if (host && host.id === 'canvas-panel') {
    const pr = host.getBoundingClientRect();
    const inset = 8; // 面板圆角 20 的内切安全档（把手左上角落在圆角内）
    minLeft = Math.max(minLeft, pr.left + inset);
    minTop = Math.max(minTop, pr.top + inset);
  }
  // 顶侧再让开画布自己的头带（.canvas-header 浮层胶囊 + #canvas-tab-bar）：
  // 实测 b2c 抓到把手顶缘落到 44 时被 `#canvas-head-close.g2-fab` 压住 ⇒ 命中全丢。
  // 以「内容区起点」的上缘为界（它就在头带之下），把手必须完整落在其下 —— 与
  // dock z 24 < 顶行 30「永不入顶行」同一口径。内容区由**消费者**经 surface.contentHost
  // 交出（抽取批 2026-12-05：本模块不再自己 getElementById('#canvas-content') —— 那是
  // canvas 面的 DOM，问档没有；无 canvas 档外的主人时该腿零动作，手机层同样跳过）。
  const content = surface.contentHost || null;
  if (content && content.offsetParent !== null && !document.body.classList.contains('mobile-layer')) {
    const cr = content.getBoundingClientRect();
    if (cr.height > 0) minTop = Math.max(minTop, cr.top + 4);
  }
  // 宽：右缘是钉位 ⇒ 左缘（含把手外挂）只需不越过左侧硬界。
  const maxW = Math.max(minW, Math.floor(r.right - (minLeft + overshoot)));
  // 高：底缘是钉位 ⇒ 列高上限 = 底缘 − 顶侧硬界 − 输入条 − 列缝
  //（顶侧硬界 44 > 把手外挂 14 ⇒ 把手顶缘恒完整在界内）。
  const maxHAt = (topLimit) => Math.max(minH, Math.floor(r.bottom - (topLimit + overshoot) - inputH - gap));
  /** 给定落定宽度 W 的高度上限：除上述顶侧硬界外，再让开与之叠压的头带浮钮。 */
  const maxHFor = (W) => {
    let cap = maxHAt(minTop);
    // 把手在宽度 W 下的水平跨度（右缘钉位 ⇒ 左缘 = 右缘 − W − 外挂）。
    const hl = r.right - W - overshoot;
    const hrr = hl + dsPx(surface, '--ds-resize-hit', 44);
    for (const ob of headerObstacles()) {
      // 只在与浮钮**水平相交**时让位：面板没拖到那一侧就零代价，
      // 不为不存在的冲突白扣最大高度（否则窄面板会被凭空压矮一截）。
      if (hrr > ob.left + 1 && hl < ob.right - 1) cap = Math.min(cap, maxHAt(ob.bottom + 2));
    }
    return cap;
  };
  return { minW, maxW, minH, maxH: maxHAt(minTop), maxHFor };
}

/** 画布头带浮钮盒（可见者才计入；display:none 的 0 盒自动跳过 —— 手机层两件都隐）。 */
function headerObstacles() {
  const out = [];
  for (const id of ['canvas-head-close', 'deck-fab']) {
    const n = document.getElementById(id);
    if (!n) continue;
    const b = n.getBoundingClientRect();
    if (b.width > 0 && b.height > 0) out.push({ left: b.left, right: b.right, bottom: b.bottom });
  }
  return out;
}

/** 落尺寸（夹取后写该面两条 CSS 变量；返回实际生效值，供断言/复位用）。
 * @param {Surface} surface @param {number} w @param {number} hgt */
export function applySize(surface, w, hgt) {
  if (!surface || !surface.panel) return null;
  const L = resizeLimits(surface);
  const W = Math.round(Math.min(Math.max(w, L.minW), L.maxW));
  // 高度上限依赖**落定宽度**（把手位置决定它与哪个浮钮叠压）⇒ 先定宽再夹高，
  // 一遍算清，不做「夹宽→夹高→回头再夹宽」的收敛循环。
  const H = Math.round(Math.min(Math.max(hgt, L.minH), L.maxHFor(W)));
  surface.panel.style.setProperty(surface.varW, W + 'px');
  surface.panel.style.setProperty(surface.varH, H + 'px');
  surface.lastSize = { w: W, h: H };
  if (surface.onApply) surface.onApply();
  return surface.lastSize;
}

// ── 尺寸偏好持久（持久化缺陷批 2026-11-05）───────────────────────────────
// 作者批要求「resize 尺寸是否同批持久」：**改前两面板都不持久**（applySize 只写
// 内存里的 CSS 变量，刷新即回默认档）——ask 没有先例可抄，所以本批给**同一段
// 实现两个入参**（与 bindResize/applySize 同一条复用律，零第二套）。
// 键 = `dock:size:<ask|note>`（branding 命名空间）：**尺寸是人的界面偏好，不是
// 文件的属性**——随文件会让每次切卡窗口尺寸乱跳（同一块屏、同一双手想要的仍是
// 那一档尺寸），故全局一份，不挂 sid。
// 写点 = 拖拽结束（pointerup/cancel）与键盘改尺寸；读点 = 首次挂载与每次开窗
// （收起态带 scale(0.6)，bbox 不能当夹取输入 ⇒ 入场后按实测几何重夹一档）。
const SIZE_STORE_PREFIX = 'dock:size:';

/** 某尺寸面的持久键（name 缺省 = ask：先例面）。 */
function sizeKeyOf(surface) {
  return key(SIZE_STORE_PREFIX + (surface && surface.name ? surface.name : 'ask'));
}

/** 读尺寸偏好（无/坏/存储不可用 ⇒ null = 走 CSS 默认档）。 */
function loadSize(surface) {
  try {
    const raw = localStorage.getItem(sizeKeyOf(surface));
    if (!raw) return null;
    const v = JSON.parse(raw);
    if (!v || typeof v.w !== 'number' || typeof v.h !== 'number') return null;
    if (!(v.w > 0) || !(v.h > 0)) return null;
    return { w: v.w, h: v.h };
  } catch { return null; }
}

/** 写尺寸偏好（静默降级：存不下 = 回到默认档，内容另有持久层故不提示）。 */
function persistSize(surface) {
  if (!surface || !surface.lastSize) return;
  try {
    localStorage.setItem(sizeKeyOf(surface), JSON.stringify({ w: surface.lastSize.w, h: surface.lastSize.h }));
  } catch { /* 存储不可用：尺寸退回默认档（内容持久面不受影响，不弹提示） */ }
}

/** 恢复尺寸偏好（开窗/首挂时调；入场动效落定后按实测几何重夹，越界不越视口）。 */
export function restoreSize(surface) {
  if (!surface || !surface.panel) return;
  const s = loadSize(surface);
  if (!s) return;
  surface.panel.style.setProperty(surface.varW, s.w + 'px');
  surface.panel.style.setProperty(surface.varH, s.h + 'px');
  surface.lastSize = { w: s.w, h: s.h };
  setTimeout(() => {
    if (!surface.panel.isConnected || surface.panel.classList.contains('closed')) return;
    applySize(surface, s.w, s.h); // 夹取（换屏/转屏后同一目标不越界）
    persistSize(surface); // 夹取后的落定值回写（下次开窗直接对）
  }, 360);
}

/**
 * 缩放空白批（作者令 2026-11-05 09:32「现在调整窗口大小会导致对话框和内容直接
 * 有一大段空白」）：**截断线状态机整体退役**。
 * 退役面 = `syncTruncLine()` 与它写的三条变量（--ask-trunc-h / --ask-trunc-from
 * / --ask-col-overhang）+ 只服务于它的 dock ResizeObserver。
 * 病根（本批改前实测，见批报告）：截断线 = 面板高 × 50%，却画在**列**上；
 * 面板高含输入条与列缝 ⇒ 列底那一截恒被 alpha 0 遮掉，而最新气泡锚在列底
 * （flex-end）⇒ 内容与输入条之间恒有一大段空白（默认档 208px）；且它是首帧/
 * RO 触发的缓存 px，窗口尺寸变了要等下一次 RO 才改写（实测：三次 resize 里
 * 有两次仍读 108px 旧值）。
 * 现态：底缘收口 = .ask-col 自己的百分比 mask 停点（ask.css 注释），与面板高
 * 彻底解耦 ⇒ 本函数无存在必要，删掉等于消灭这一类 bug 的产生面（不是把缓存
 * 刷新得更勤）。列/输入条的间距恒 = dock 的 row-gap（--ds-space-1h）。
 */


/** 拖柄状态机（pointer capture + 键盘；桌面/手机/两个面板同一段）。
 * @param {Surface} surface */
export function bindResize(surface) {
  const handle = surface.handle;
  if (!handle) return;
  let active = false;
  let grabX = 0, grabY = 0, baseW = 0, baseH = 0;

  handle.addEventListener('pointerdown', (e) => {
    if (e.button !== undefined && e.button !== 0) return;
    const r = surface.panel.getBoundingClientRect();
    active = true;
    grabX = e.clientX;
    grabY = e.clientY;
    baseW = r.width;
    // 基线高 = 可变盒的**实测**高（内容短时 < 声明档，用 CSS 声明值会让第一次
    // 拖动就跳一大截）。
    baseH = surface.track.getBoundingClientRect().height;
    try { handle.setPointerCapture(e.pointerId); } catch { /* 合成事件无 pointerId */ }
    handle.dataset.resizing = 'true';
    surface.panel.classList.add('is-resizing');
    e.preventDefault();
    e.stopPropagation();
  });

  handle.addEventListener('pointermove', (e) => {
    if (!active) return;
    // 右/下钉位 ⇒ 鼠标向左移（dx < 0）变宽、向上移（dy < 0）变高。
    applySize(surface, baseW + (grabX - e.clientX), baseH + (grabY - e.clientY));
    e.preventDefault();
  });

  const end = (e) => {
    if (!active) return;
    active = false;
    if (handle.hasPointerCapture && e && e.pointerId !== undefined) {
      try { handle.releasePointerCapture(e.pointerId); } catch { /* 已释放 */ }
    }
    delete handle.dataset.resizing;
    // 液态形变批（作者令 2026-11-07 12:22）：`is-resizing` 的摘除必须**推迟一帧**。
    // 本帧内 pointermove 已经把 --ask-dock-w / --note-h 写到落定值；若在同一帧里
    // 把类摘掉，样式重算只会看到「过渡属性已恢复 + 尺寸变了一大段」这一个事实 ——
    // 浏览器于是补一段开合过渡（实测：canvas-note-panel N4e 拖 −120/−140 后 140ms
    // 读到 358.9 而非落定的 380，增量-100 判据忽绿忽红）。推迟到下一帧：本帧重算
    // 仍命中「.is-resizing 期零补间」，尺寸直落；下一帧摘类时值不再变化 ⇒ 不起补间。
    // 期间若又开始新一次拖拽（active 复位为 true），本 rAF 让位不摘。
    const panel = surface.panel;
    requestAnimationFrame(() => { if (!active) panel.classList.remove('is-resizing'); });
    persistSize(surface); // 持久化缺陷批：拖拽落定即存尺寸偏好（拖拽中不写）
  };
  handle.addEventListener('pointerup', end);
  handle.addEventListener('pointercancel', end);

  // 键盘同源（←→ 改宽 / ↑↓ 改高）：拖柄是 tabindex=0 的 separator，键盘用户
  // 拿得到的必须是**同一个**尺寸状态机，不是第二套。
  handle.addEventListener('keydown', (e) => {
    const step = dsPx(surface, '--ds-resize-step', 16);
    const r = surface.panel.getBoundingClientRect();
    const cur = surface.lastSize || { w: r.width, h: surface.track.getBoundingClientRect().height };
    let { w, h: hh } = cur;
    if (e.key === 'ArrowLeft') w += step;
    else if (e.key === 'ArrowRight') w -= step;
    else if (e.key === 'ArrowUp') hh += step;
    else if (e.key === 'ArrowDown') hh -= step;
    else return;
    e.preventDefault();
    applySize(surface, w, hh);
    persistSize(surface); // 键盘与指针同一份偏好（同一个落定即存口径）
  });
}

