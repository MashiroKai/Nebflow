// axisLock.js — 移动端横滑优先轴向判定（零依赖纯函数）
// 手机单手拇指横滑天然带有轻微斜向弧度：
//   - 小死区（默认 6px）后只要横向分量显著（|dx| >= |dy| * 0.75），立即锁定横向；
//   - 仅当纵向位移明确占优（|dy| >= 12 且 |dx| < |dy| * 0.75）才锁定纵向，保证正常上下浏览顺滑。
//
// 鼠标旁路（作者 2026-12-12 批 ⑤：会话行横滑轴锁误伤鼠标点击）：触屏的 6px 横滑
// 判据对鼠标是误伤 —— 玩家/作者用鼠标点会话行时手抖 6px 就被判成横滑，行内容跟手
// 位移并在收尾的 250ms 内吞掉这次点击（「点了没反应」）。指针类型 = mouse 时改用
// 24px 死区 + 2 倍横竖比（= 只有**明显**的横向拖动才算滑），点击一律不吞。

export const HORIZONTAL_LOCK_PX = 6;
export const VERTICAL_LOCK_PX = 12;
export const HORIZONTAL_PRIORITY_RATIO = 0.75;
/** 鼠标指针的横滑死区/比例（触屏判据不动 —— 触屏没有「点击被吞」这一族）。 */
export const MOUSE_HORIZONTAL_LOCK_PX = 24;
export const MOUSE_HORIZONTAL_PRIORITY_RATIO = 2;

/**
 * @param {number} dx
 * @param {number} dy
 * @param {{ horizontalPx?: number, verticalPx?: number, horizontalRatio?: number,
 *   pointerType?: string }} [opts] `pointerType === 'mouse'` ⇒ 鼠标旁路口径
 * @returns {'x' | 'y' | null}
 */
export function resolveHorizontalPriorityAxis(dx, dy, opts = {}) {
  const mouse = opts.pointerType === 'mouse';
  const horizontalPx = opts.horizontalPx ?? (mouse ? MOUSE_HORIZONTAL_LOCK_PX : HORIZONTAL_LOCK_PX);
  const verticalPx = opts.verticalPx ?? VERTICAL_LOCK_PX;
  const horizontalRatio = opts.horizontalRatio ?? (mouse ? MOUSE_HORIZONTAL_PRIORITY_RATIO : HORIZONTAL_PRIORITY_RATIO);
  const ax = Math.abs(dx);
  const ay = Math.abs(dy);
  if (ax >= horizontalPx && ax >= ay * horizontalRatio) return 'x';
  if (ay >= verticalPx && ax < ay * horizontalRatio) return 'y';
  return null;
}
