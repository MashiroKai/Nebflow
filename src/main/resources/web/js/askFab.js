// askFab.js — Ask 入口钮的**唯一构造点**与落位腿（作者令 2026-11-26 19:10 逐字：
// 「主会话输入框，我多选的时候会出现 ask，但是这个 ask 气泡，我要跟 canvas 的 ask
//   按钮一样。然后点击之后，出现一样的输入框，让我可以问问题。」）。
//
// 为什么要一个共享工厂：canvas 档的入口钮（js/askDock.js buildFab）与主会话多选档
// 的气泡（js/selectionAsk.js ensureAnchor）此前各自拼 DOM —— 前者
// `<button class="canvas-button ask-fab">`，后者 `<button class="selection-ask-btn
// nf-glass">` 加一串手抄的 svg path。于是「看起来像」只能靠人眼，样式/图标/结构
// 三面各有一份，改一处漂一处。本文件把这三面收成一处：
//   · DOM 结构：chat/close 两枚 svg + 未读点（与 canvas 逐节点同构）；
//   · class 家族：`canvas-button ask-fab-base <站点类>` —— `ask-fab-base` 是 css
//     **圆钮级浮件档的成员名**（css/glass.css ③ 块 + css/ask.css ① 块的选择器名单
//     里与 `.ask-fab` 并列），材质/hover/active/disabled/focus-visible/手机档全部由
//     那一份声明供给，**本文件零材质零色值**；
//   · 站点类由调用方给（canvas 档 = `ask-fab`，主会话多选档 = `selection-ask-btn`）
//     —— 站点类只表达「这是哪一颗钮」，不携带任何外观。
// ⚠ 主会话那颗**刻意不挂** `.ask-fab`：`.ask-fab` 是页面级单点类名（css/ask.css
//   头注明文：`document.querySelector('.ask-fab')` 必须仍是 canvas 那颗），多一个
//   节点挂它就会让既有 15 个 spec 的取节点腿失真。共用走「同族成员名」，不叠身份。
//
// 与未合入的 feat/rules-panel-redesign（2b71d430d/8a36de4ab）的 askFab.js 同名同形
// （createAskFab / placeAskAnchor 两出口）：合入时按成员合并，不另立第三套。
import { h } from './dom.js';
import { svgNode } from './askDialog.js';

// 线性图标档（lucide 同族；构形器 svgNode 单点 = askDialog.js，命名空间理由见该文件）。
const STROKE = { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round' };

/** 入口钮字形：问（气泡）/ 解释（灯泡）/ 收（上折角）。与 canvas 档改前逐属性相同（24 视框）。 */
const ICONS = {
  chat: () => svgNode('svg', { class: 'ask-fab-ic-chat', viewBox: '0 0 24 24', 'stroke-width': '2', ...STROKE },
    [svgNode('path', { d: 'M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z' })]),
  explain: () => svgNode('svg', { class: 'ask-fab-ic-chat ask-fab-ic-explain', viewBox: '0 0 24 24', 'stroke-width': '2', ...STROKE }, [
    svgNode('path', { d: 'M15 14c.2-1 .7-1.7 1.5-2.5 1-.9 1.5-2.2 1.5-3.5A6 6 0 0 0 6 8c0 1 .2 2.2 1.5 3.5.7.7 1.3 1.5 1.5 2.5' }),
    svgNode('path', { d: 'M9 18h6' }),
    svgNode('path', { d: 'M10 22h4' }),
  ]),
  close: () => svgNode('svg', { class: 'ask-fab-ic-close', viewBox: '0 0 24 24', 'stroke-width': '2.2', ...STROKE },
    [svgNode('path', { d: 'm18 15-6-6-6 6' })]),
};

/**
 * 造一枚 Ask 入口钮（canvas / 主会话多选同一构造点）。
 *
 * 类串固定三段：`canvas-button ask-fab-base <站点类>`（`canvas-button` = 全站身份
 * 钩子；`ask-fab-base` = 圆钮级浮件档成员；站点类 = 调用方身份）。落位/交互一律归
 * 调用方（本函数不写 position，不绑除 onClick 外的任何事件）。
 *
 * @param {Object} [opts]
 * @param {string} [opts.className] 站点类（canvas 档 `ask-fab` / 多选档 `selection-ask-btn`）
 * @param {string} [opts.title] 悬停提示（站点文案）
 * @param {string} [opts.label] aria-label（站点文案）
 * @param {'chat'|'explain'} [opts.icon] 图标字形（缺省 `chat`；多选直接解释档传 `explain`）
 * @param {(e: MouseEvent) => void} [opts.onClick] 点击腿（可选）
 * @returns {HTMLButtonElement}
 */
export function createAskFab({ className, title, label, icon = 'chat', onClick } = {}) {
  const iconFn = ICONS[icon] || ICONS.chat;
  const button = h('button', {
    type: 'button',
    class: 'canvas-button ask-fab-base ' + (className || ''),
    title: title || '',
    'aria-label': label || title || '',
    'data-ask-icon': icon,
  }, [
    iconFn(),
    ICONS.close(),
    h('span', { class: 'ask-sess-dot', 'aria-hidden': 'true' }),
  ]);
  if (onClick) button.addEventListener('click', onClick);
  return button;
}

/**
 * Ask 入口钮的落位（唯一几何腿；主会话多选档与规则面板入口共用）。
 *
 * 口径（作者 2026-11-21/11-23 两轮实拍裁定，逐条保留）：按钮贴**气泡归属侧靠会话
 * 列中线的内边**（右侧气泡 ⇒ 其左缘外 8px；左侧气泡 ⇒ 其右缘外 8px），纵向 =
 * 覆盖段上下居中；越界一律夹在 container/视口内；`avoid` 里给的矩形（主输入条、
 * 顶部工具条等）不与按钮相交——放不下就沿纵向换最近的不相交位（找不到则退回期望
 * 位，绝不外溢）。
 *
 * @param {Object} opts
 * @param {{left: number, right: number, width: number, top: number, bottom: number}} opts.reference 选中段/触发件实测矩形
 * @param {{left: number, right: number, width: number, top: number, bottom: number}} opts.container 允许落位的容器（会话列；`width` 用于中线判据与右界夹紧）
 * @param {number} opts.width 钮宽（实测）
 * @param {number} opts.height 钮高（实测）
 * @param {number} opts.gap 与气泡的水平缝（px）
 * @param {{left: number, right: number}} [opts.horizontalBounds] 水平夹紧边界（缺省 = container）
 * @param {number} [opts.verticalInset] 纵向安全内距
 * @param {Array<{left: number, right: number, top: number, bottom: number}>} [opts.avoid] 禁入矩形（输入条等）
 * @param {boolean} [opts.outward] 侧别落法：`false`（缺省，规则面板入口档）= 贴**内边**
 *  （向会话列中线那侧退到气泡外）；`true`（主会话多选档，2026-11-21 玩家裁定 G6 的既有
 *  验收事实）= 贴**外边**（右侧气泡 ⇒ 按钮在其右缘外 8px）。两条都是"同侧、贴气泡"，
 *  差的只是往中线还是往列边退一格 —— 多选档必须保持既验收的带外落法，别在统一外观时
 *  顺手挪位。
 * @returns {{left: number, top: number, side: 'left'|'right', avoided: boolean}}
 */
export function placeAskAnchor({ reference, container, width, height, gap, horizontalBounds, verticalInset = 4, avoid = [], outward = false }) {
  const side = reference.left + reference.width / 2 >= container.left + container.width / 2 ? 'right' : 'left';
  const bounds = horizontalBounds || container;
  const clamp = (v, lo, hi) => Math.min(Math.max(v, lo), hi);
  const inner = side === 'right' ? reference.left - gap - width : reference.right + gap;
  const outer = side === 'right' ? reference.right + gap : reference.left - gap - width;
  const left = clamp(outward ? outer : inner, bounds.left, bounds.right - width);
  const lo = container.top + verticalInset, hi = container.bottom - height - verticalInset;
  const desired = clamp((reference.top + reference.bottom - height) / 2, lo, hi);
  const intersects = (y, r) => left < r.right && left + width > r.left && y < r.bottom && y + height > r.top;
  const candidates = [desired, ...avoid.flatMap(r => [r.top - height, r.bottom])]
    .filter(y => y >= lo && y <= hi && avoid.every(r => !intersects(y, r)));
  const top = candidates.length
    ? candidates.reduce((a, b) => (Math.abs(b - desired) < Math.abs(a - desired) ? b : a))
    : desired;
  return { left, top, side, avoided: candidates.length > 0 };
}
