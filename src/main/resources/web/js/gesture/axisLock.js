// axisLock.js — 移动端横滑优先轴向判定（零依赖纯函数）
// 手机单手拇指横滑天然带有轻微斜向弧度：
//   - 小死区（默认 6px）后只要横向分量显著（|dx| >= |dy| * 0.75），立即锁定横向；
//   - 仅当纵向位移明确占优（|dy| >= 12 且 |dx| < |dy| * 0.75）才锁定纵向，保证正常上下浏览顺滑。

export const HORIZONTAL_LOCK_PX = 6;
export const VERTICAL_LOCK_PX = 12;
export const HORIZONTAL_PRIORITY_RATIO = 0.75;

/**
 * @param {number} dx
 * @param {number} dy
 * @param {{ horizontalPx?: number, verticalPx?: number, horizontalRatio?: number }} [opts]
 * @returns {'x' | 'y' | null}
 */
export function resolveHorizontalPriorityAxis(dx, dy, opts = {}) {
  const horizontalPx = opts.horizontalPx ?? HORIZONTAL_LOCK_PX;
  const verticalPx = opts.verticalPx ?? VERTICAL_LOCK_PX;
  const horizontalRatio = opts.horizontalRatio ?? HORIZONTAL_PRIORITY_RATIO;
  const ax = Math.abs(dx);
  const ay = Math.abs(dy);
  if (ax >= horizontalPx && ax >= ay * horizontalRatio) return 'x';
  if (ay >= verticalPx && ax < ay * horizontalRatio) return 'y';
  return null;
}
