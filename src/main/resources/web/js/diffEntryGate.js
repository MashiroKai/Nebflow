// js/diffEntryGate.js — diff 入口的**响应式门控单源**（diff 设计统一批 2026-12-11，
// 作者令 c/d：一切 diff 入口仅在有未审变更时存在，无未审变更时自动隐藏/退场）。
//
// 为什么单开一个叶子模块：四个入口（文件页签圆钮 / 审阅页签 / delegate 完工卡
// diff 徽标 / 导航胶囊）此前各写各的可见性判据——判据一分散，就必然出现「有入口
// 无事可做」（无未审变更仍显示按钮、0/0 空胶囊）与「有事没入口」。本模块只回答
// 一个问题：**这里到底有没有未审变更**。呈现（class / hidden / DOM 增删）仍归各面。
//
// 纪律：
//   · 零 import（叶子）；不碰后端语义层（AskEditReviews 账本 / hunksOf /
//     DIFF_VIEW_CHROME 仍是唯一来源，本模块只读它们的**呈现面读数**）。
//   · 「未审」只按**可审内容**判：有 diff 可看（diffText 非空 / 增删计数非零 /
//     合成合计 partial）才算有未审变更；只有路径、只有降级原因、零增删的批次
//     不算——那类批次的入口点了也没有东西可看。

/** 该文件条目是否携带**可审编辑面**（真的能看到 diff）。
 *  @param {any} f delegate 批次 files[] 的一条
 *  @returns {boolean} */
export function fileHasReviewableDiff(f) {
  if (!f || typeof f !== 'object') return false;
  if (typeof f.diffText === 'string' && f.diffText.trim()) return true;
  const a = Number(f.added) || 0;
  const r = Number(f.removed) || 0;
  return a > 0 || r > 0;
}

/** delegate 批次载荷里是否有**未审变更**（delegate 完工卡 diff 徽标的响应式闸）。
 *  口径与文件页签入口闸对齐：有可审内容才给入口；零变更 ⇒ 入口不存在
 *  （完工卡只留卡头/摘要，不再挂一颗点了没东西的 `+0 −0` 徽标）。
 *  @param {any} fileChanges delegate 终态帧 / 落盘 UiMessage 的 fileChanges 载荷
 *  @returns {boolean} */
export function hasUnreviewedChanges(fileChanges) {
  if (!fileChanges || typeof fileChanges !== 'object') return false;
  const files = Array.isArray(fileChanges.files) ? fileChanges.files : [];
  if (files.some(fileHasReviewableDiff)) return true;
  const aggregate = fileChanges.aggregate && typeof fileChanges.aggregate === 'object'
    ? fileChanges.aggregate
    : (fileChanges.fileChanges && fileChanges.fileChanges.aggregate
      && typeof fileChanges.fileChanges.aggregate === 'object'
      ? fileChanges.fileChanges.aggregate
      : null);
  const merge = fileChanges.merge && typeof fileChanges.merge === 'object' && !Array.isArray(fileChanges.merge)
    ? fileChanges.merge
    : null;
  const sum = (x) => (Number(x && x.added) || 0) + (Number(x && x.removed) || 0) > 0;
  // 合成合计只在「有子批次 / partial」时才是**未审读数**（同 injectedRows 的合计口径）。
  const aggregateLive = !!aggregate
    && ((Array.isArray(aggregate.children) && aggregate.children.length > 0)
      || aggregate.partial === true
      || aggregate.partial);
  return (aggregateLive && sum(aggregate)) || (!!merge && sum(merge));
}

/** 审阅账 / 导航胶囊的同一把尺：有账（待审读数或引擎未审变更块）才算存在。
 *  @param {number} chunkCount 引擎报告的未审变更块数
 *  @param {string} [pendingText] 面声明的待审读数（如「3 块待审」）
 *  @returns {boolean} */
export function ledgerVisible(chunkCount, pendingText) {
  return Number(chunkCount) > 0 || !!pendingText;
}
