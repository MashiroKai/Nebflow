// js/mobile/bottomChrome.js — 手机层「底部 chrome 足迹」唯一测量源
// （末条被输入条/底导航遮挡批 · 作者报障 2026-12-05 17:18 手机截图）。
//
// ── 为什么要有这个模块（删掉「每个面自己再算一遍」）──────────────────────────
// 修前两处各自成算，且都只覆盖**一层**：
//   ① 主会话 #chat 的底部让位（js/main.js 底让位块）：reserve 从 #input-area 一个
//      盒子推导。底 dock 那一层之所以被算进去，纯粹因为输入卡的 padding-bottom
//      恰好装着 dock 座位（`--mobile-dock-clearance`）—— 耦合而非测量：任何让
//      输入卡不再装座位的形态（悬浮输入条 / 座位未就位 / 层的高变更大）都会静默
//      掉一层，末条落回玻璃之下（作者截图：气泡下圆角整个压在输入条里）。
//   ② 社交对话页的末端净空（css/mobileLayer.css `--mobile-composer-reserve: 62px`）：
//      CSS 魔法常量冒充「输入条本体实测高」。输入条一变高（附件预览 / 多行 / 字号
//      档）净空就短 —— 实测 390×844：一条附件预览把末条净空从 25.5px 压到 7.1px，
//      再加一条预览即相交。
// 本模块把「底部 chrome 由哪几层组成、每层真实上缘在哪」收成**一处**，两个消费面
// 只读结果，不再各写一份高度：
//   · chatBottomReserve(chat)          —— 主会话 #chat 需要的底部净空（层取并集）；
//   · watchComposerFootprint(el, host) —— 发布当前输入条真实高（`--mobile-composer-measured`，
//     页壳 `--mobile-scroll-end` 的输入条层来源；CSS 侧只留测量缺席前的兜底常量）。
// 零魔法像素：所有数值都来自 getBoundingClientRect()。零 import（叶子模块，无环）。

/**
 * 主会话底部 chrome 的层清册（视口坐标系，按「离屏底由近到远」消费）：
 *   ① `#input-area` —— 输入卡（含它自己装着的 dock 座位内距）；
 *   ② `#mobile-dock` —— 五栏底 dock（仅手机层；桌面层缺席即不参与）。
 * 两层互不共面，缺一层就少算一层遮挡；层与层之间**取并集不取相加**（座位内距与
 * dock 实高重叠，相加会多留一块空白 = 作者点名的反向缺陷）。
 * @type {readonly string[]}
 */
export const CHAT_BOTTOM_CHROME = Object.freeze(['#input-area', '#mobile-dock']);

/**
 * 底部 chrome 各层的真实上缘（视口坐标）。不在场 / 零尺寸（display:none、
 * 未布局）的层跳过 —— 零尺寸层对遮挡没有贡献。
 * @param {ParentNode} [root] 查询根（默认 document；spec 可传子树）
 * @returns {{ selector: string, el: Element, top: number }[]}
 */
export function bottomChromeLayers(root = document) {
  /** @type {{ selector: string, el: Element, top: number }[]} */
  const layers = [];
  for (const selector of CHAT_BOTTOM_CHROME) {
    const el = root.querySelector(selector);
    if (!el) continue;
    const rect = el.getBoundingClientRect();
    if (rect.height <= 0) continue;
    layers.push({ selector, el, top: rect.top });
  }
  return layers;
}

/**
 * #chat 需要的底部净空 = 各层上缘到 #chat 底边的**最远**距离（并集）。
 * 覆盖全部在场层 ⇒ 输入条与 dock 谁更靠上都算得到，不再依赖输入卡的座位内距。
 * @param {Element} chatEl 滚动容器（#chat）
 * @returns {number} 0 = 没有任何底部 chrome
 */
export function chatBottomReserve(chatEl) {
  const bottom = chatEl.getBoundingClientRect().bottom;
  let reserve = 0;
  for (const layer of bottomChromeLayers()) {
    const covered = bottom - layer.top;
    if (covered > reserve) reserve = covered;
  }
  return Math.max(0, reserve);
}

/**
 * 把输入条的真实高发布成一条自定义属性（默认 `--mobile-composer-measured`，
 * 与 navController 发布 `--mobile-dock-measured` 同一手法：**测量**，不是常量）。
 * 页壳末端净空（`--mobile-scroll-end` 的输入条层）据此取值 ⇒ 输入条长高（多行 /
 * 附件预览 / 字号档）净空同步跟着长高。
 *
 * 发布面 = `document.body`：`.mobile-page` 上的 `--mobile-scroll-end` 在**该元素**
 * 上完成 var() 替换，取值只能来自祖先（body 恒在，页面壳随导航重建）。
 * 返回停止函数：调用即断开观察并撤掉属性（关窗后不留陈旧读数）。
 * @param {Element} el 输入条本体（`.fm-input-bar`）
 * @param {string} [propName] 发布的自定义属性名
 * @returns {() => void}
 */
export function watchComposerFootprint(el, propName = '--mobile-composer-measured') {
  const host = document.body;
  /** @type {ResizeObserver|null} */
  let ro = null;
  const publish = () => {
    const h = el.getBoundingClientRect().height;
    // 未布局（0）不发布：让 CSS 落到测量缺席前的兜底常量，而不是把净空清成 0。
    if (h > 0) host.style.setProperty(propName, `${h.toFixed(2)}px`);
    else host.style.removeProperty(propName);
  };
  publish();
  if (typeof ResizeObserver === 'function') {
    ro = new ResizeObserver(publish);
    ro.observe(el);
  }
  return () => {
    if (ro) ro.disconnect();
    ro = null;
    host.style.removeProperty(propName);
  };
}
