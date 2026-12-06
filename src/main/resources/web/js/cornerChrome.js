// cornerChrome.js — 「四角悬浮 chrome」标准 v1 的**唯一让位实现**。
//
// 标准正文（取证 + 契约 + 判据 + 不可做）：
//   <dataRoot>/projects/stand/.stand/docs/canvas四角悬浮布局标准__20261206_*.md
// 几何/落位在 css/cornerChrome.css（.cc-surface / .cc-corner--tl|tr|bl|br）。
//
// 这个模块只做一件既有实现已经证明必须由**实测**完成的事：底部浮钮带的净空。
// 出处 = canvas 正文底部遮挡修复批（css/split.css:4727-4764 的注释逐字：
// 「值只有一个来源：JS 实测」，实现是 js/viewers/shared.js:918-957 的
// measureBottomClearance / syncBottomClearance —— 浮钮带顶到面底缘 + 12 呼吸，
// 无浮钮 ⇒ 0）。为什么不能写常量：钮档会变（桌面 --cv-size-circle 40 / 手机
// --band-d 48）、面宽变窄时钮可能换行、浮件可能整组缺席 —— 任何常量都会在某个
// 档位失真；本批改前 js 之外的 84px 字面量就是这一类失真（见标准 §5 取证表）。

/** 末件与浮钮带顶之间的呼吸缝（与 canvas BOTTOM_CLEARANCE_GAP 同值同义）。 */
export const CORNER_GAP = 12;

/**
 * 把面标成标准的消费面（幂等）。只加类，不动几何。
 * @param {Element|null|undefined} surface
 * @returns {boolean}
 */
export function markCornerSurface(surface) {
  if (!(surface instanceof HTMLElement)) return false;
  surface.classList.add('cc-surface');
  return true;
}

/** @param {Element} el */
function shown(el) {
  if (!el.isConnected) return false;
  if (el instanceof HTMLElement && el.hidden) return false;
  // 只认「不占位」的隐藏（display:none / 零盒）。visibility:hidden、opacity:0 的
  // 面仍在版式里占位 —— 净空是版式事实，不随显隐变化，故照样计入（关着的面板
  // 与开着时同一个盒子，改前的 0 值就是被可见性判定误伤出来的）。
  const cs = getComputedStyle(el);
  if (cs.display === 'none') return false;
  const r = el.getBoundingClientRect();
  return r.width > 0.5 && r.height > 0.5;
}

/**
 * 实测底部角件带高，并把 `--cc-bottom-clearance` 写到面上（值不变则不写）。
 *
 * 语义（与 canvas 同一条算式）：净空 = 面的滚动视口底缘 − 底部角件带顶 + 呼吸缝。
 * 返回 0 的三种情形都是**正常态**：无底部角件 / 角件整组隐藏 / 面未挂载。
 * @param {Element|null|undefined} surface 角件的包含面（标准 §3.1：必须 = 它服务的面）
 * @param {Element|null|undefined} scrollPort 该面的滚动视口（缺省 = surface 本身）
 * @returns {number} 写入的净空像素值
 */
export function syncCornerClearance(surface, scrollPort) {
  if (!(surface instanceof HTMLElement) || !surface.isConnected) return 0;
  const port = scrollPort instanceof HTMLElement && scrollPort.isConnected ? scrollPort : surface;
  const pr = port.getBoundingClientRect();
  if (pr.width < 1 || pr.height < 1) return 0;
  let top = Infinity;
  for (const el of surface.querySelectorAll('.cc-corner--bl, .cc-corner--br')) {
    if (!shown(el)) continue;
    const r = el.getBoundingClientRect();
    // 只认「与滚动视口横向相交、且顶缘落在视口竖向范围内」的底部角件：别处的
    // 角件（另一个面、或已滚出视口的）不参与本面的净空。
    if (r.right <= pr.left || r.left >= pr.right) continue;
    if (r.bottom <= pr.top || r.top >= pr.bottom) continue;
    if (r.top < top) top = r.top;
  }
  const px = Number.isFinite(top) ? Math.max(0, Math.round((pr.bottom - top + CORNER_GAP) * 100) / 100) : 0;
  const next = `${px}px`;
  if (surface.style.getPropertyValue('--cc-bottom-clearance') !== next) {
    surface.style.setProperty('--cc-bottom-clearance', next);
  }
  return px;
}
