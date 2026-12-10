// iconButtons.js — 「重置／恢复／删除／停止／重试／刷新」类图标按钮的**唯一图标发点**
// 与语义键表。
//
// 作者令（2026-11-26 18:40，网页控制台，逐字）：「为什么重置按钮有些不统一」。
// 判据不是「再改功能」，是**同一语义的按钮在全产品长一样**。要让这条判据可机检，
// 语义（做什么）与图形（长什么样）必须是一张**表**、一个**发射点**——否则下一面
// 加入时必然再出现「同一个恢复动作在 A 处是 rotate-ccw、在 B 处是 rotate-cw」。
//
// 口径单源：.stand/tmp/button-unify-20261126/DESIGN.md（语义→图标→尺寸→墨色→态→
// aria 规则）；机器判据：scripts/check-icon-button-family.mjs（I1 断言本表是全仓
// 唯一的图标名出现地，I2 断言每个消费面都带 data-nf-ic 键）。
//
// 纪律：
//   · 消费面**不得**内联图标名（不许直接写 statusIcon('rotate-ccw', …)）——只许
//     nfIconHtml('<语义键>', size)。
//   · 语义键 = DOM 上的 data-nf-ic 值 = CSS 语义墨的键（css/chat.css 统一族块）。
//   · 新增语义 = 先加进本表，再加消费点；两边同时改名 = 闸双红。
//
// 图标名的选择依据（不是口味，是既有产品事实 + 语义方向）：
//   restore / reset = rotate-ccw —— 「回到先前状态」（逆时针回卷）。产品既有
//     `.bg-row-btn-restore` 就是 rotate-ccw（行级清理与恢复批 2026-11-26 17:09）。
//   retry = rotate-cw —— 「再做一遍」（顺时针重跑）。产品既有 `.fa-mgmt-retry`
//     就是 rotate-cw（AgentControl 管理面 2026-08-22）。
//   两者方向相反是**故意的**：恢复 ≠ 重试，互换会让「点了会不会丢上下文」不可读。
//   stop = square —— 产品既有停止图标（managePanel `buildManageBar`，与
//     AgentControl cancelAgent 同一枚）；不再发明第二种停止图形。
//   delete = x —— 行右槽删除键既有字形。
//   refresh = refresh-cw —— 映射预留：新刷新键一律用它，不许自选。

import { statusIcon } from './utils.js';

/** 语义键 → 图标名（**全仓唯一**映射；键同时是 DOM 的 data-nf-ic 值）。 */
export const NF_ICON = Object.freeze({
  restore: 'rotate-ccw',
  reset: 'rotate-ccw',
  retry: 'rotate-cw',
  stop: 'square',
  delete: 'x',
  refresh: 'refresh-cw',
  watch: 'monitor',
  monitor: 'monitor',
});

/** 语义键 → 归属族（仅文档/闸用：圆钮 `key`、标注变体 `labeled`）。 */
export const NF_ICON_SHAPE = Object.freeze({
  restore: 'key',
  reset: 'labeled',
  retry: 'labeled',
  stop: 'labeled',
  delete: 'key',
  refresh: 'key',
  watch: 'key',
  monitor: 'key',
});

/** 图标本体尺寸（圆钮档 12px；与 css/chat.css 族块的 24px 命中盒配套）。 */
export const NF_ICON_SIZE = 12;

/**
 * 语义键 → `<svg>`（或 lucide 占位 `<i>`）HTML 串。
 * @param {string} semantic NF_ICON 的键
 * @param {number} [size] 图标本体像素（默认圆钮档）
 * @param {string} [cls] 附加类（族块只做 display:block，不改像素）
 * @returns {string} 空串 = 未知语义（不抛，避免渲染面被一个错键整块打断）
 */
export function nfIconHtml(semantic, size = NF_ICON_SIZE, cls = 'nf-ic-glyph') {
  const name = NF_ICON[semantic];
  if (!name) return '';
  return statusIcon(name, size, cls);
}

/**
 * 语义键 → DOM 元素（无裸 innerHTML 赋值，供 imperative DOM 构造器直接 append/replaceChildren）。
 * @param {string} semantic NF_ICON 的键
 * @param {number} [size] 图标本体像素（默认圆钮档）
 * @param {string} [cls] 附加类
 * @returns {Element | null}
 */
export function nfIconEl(semantic, size = NF_ICON_SIZE, cls = 'nf-ic-glyph') {
  const html = nfIconHtml(semantic, size, cls);
  if (!html) return null;
  const doc = new DOMParser().parseFromString(html, 'text/html');
  return doc.body.firstElementChild;
}
