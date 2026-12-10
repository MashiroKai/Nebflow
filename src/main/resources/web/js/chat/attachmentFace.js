// chat/attachmentFace.js — 附件面单源组件（无后端依赖的纯 DOM 叶子模块）。
//
// 社交同标准批（2026-11-30，作者令「附件……跟主会话使用一个标准 最好是复用」）：
// 从 js/chat.js 原地上收为本模块 —— 附件 chip 的唯一渲染实现，消费方：
//   · 主会话输入条附件条（chat.js renderAttachmentPreviewInner）；
//   · AskUser 卡附件区（chat.js renderAskAttachments 一族）；
//   · 消息窗（好友/群/设备三面）composer 的预发送附件条（js/messages/fmComposer.js）。
// 机械判据 = 「多处附件渲染共用同一组件（grep 无第二份实现）」的本体；搬动为
// move-only（语句同序、类名同字面），行为零变化。
//
// 依赖全部是既有单点（无 messages.js / chat.js 回指，无环）：
//   i18n（文案）/ utils（escapeHtml）/ fileViewers（类型判据）/
//   popArtifacts（图标族 + 缩略字节账本）/ reference（✕ 字形单源）。

import { t } from '../i18n.js';
import { escapeHtml } from '../utils.js';
import { itemTypeForFileName } from '../fileViewers.js';
import { fileIconStyle, extOf, hydrateMedia, clearMediaFailure } from '../popArtifacts.js';
import { CLOSE_X_SVG } from '../reference.js';
import { setHtmlTree } from '../dom.js';

/** ✕ 删除圆盘（`.att-remove`）：附件条与引用 chip 同一枚角标（input.css 单块）。
 *  图形 = 几何对称 SVG ✕（修正②，作者 2026-09-19 04:22）—— 形心 == 圆盘中心。
 *  点击行为由调用方注入（各面的移除语义不同，本组件只造面）。
 *  @param {() => void} onRemove
 *  @param {string} [label] 可访问名（缺省 = common.remove）
 */
export function attachmentRemoveButton(onRemove, label) {
  const rm = document.createElement('button');
  rm.type = 'button';
  rm.className = 'att-remove';
  setHtmlTree(rm, CLOSE_X_SVG);
  const text = label || t('common.remove');
  rm.setAttribute('aria-label', text);
  rm.title = text;
  rm.addEventListener('click', (e) => {
    e.preventDefault();
    e.stopPropagation();
    onRemove?.(e);
  });
  return rm;
}

/** ── 附件面单源组件（ui-unification-20261103-askuser-attach）──────────────
 *  输入框附件条（renderAttachmentPreviewInner）与 AskUser 卡附件区
 *  （renderAskAttachments）**同一函数**产出附件面 —— 机械断言 a)「两处附件渲染
 *  共用同一组件/函数（grep 无第二份实现）」的本体：
 *   · 图片档 ⇒ `.att-thumb` 真缩略帧（同一 28px 几何档，桌面/手机层各自由 CSS
 *     接管尺寸）。字节源两档同构：`src` = data:/blob: 直显（输入框即时选中的
 *     本地 File；消息窗预发送条 = URL.createObjectURL）；`path` = 绝对路径（卡区）
 *     ⇒ 同一 `hydrateMedia` 账本腿取字节 —— 与灯箱共用一份字节，预览后再点开
 *     零重复抓取。
 *   · 其余/图无源 ⇒ `.att-file` chip（glyph + 色族块 `.fc-icon` + 文件名；图标
 *     语言 = fileIcon.js 色族单源）。
 *  attachment-thumb-unify 批（作者令 2026-11-05 12:57：「附件这里添加的图片文件等
 *  应该用我们输入框同款的小图标/缩略图」）：卡区媒体档改走本函数的图片档（此前
 *  走卡语言 220px 媒体卡 —— 竖图被放大成 220×476 的大卡，见批文档前后对照）。
 *  可点面（role/tabIndex/Enter·Space）与 ✕ 角标**两档同法**挂根元素 ⇒ 图片档与
 *  文件档的交互语义同源，不各写一套。
 *  @param {{name:string, src?:string, mime?:string, path?:string}} att
 *  @param {{rm?:HTMLElement, onClick?:EventListener, className?:string, ariaLabel?:string}} [opts]
 *  @returns {HTMLElement}
 */
export function renderAttachmentFace(att, opts) {
  const o = opts || {};
  const nameText = String(att.name || '');
  const src = String(att.src || '');
  const pathText = String(att.path || '');
  const isMedia = /^image\//.test(String(att.mime || '')) || itemTypeForFileName(nameText) === 'image';
  const withClass = (cls) => cls + (o.className ? ' ' + o.className : '');
  let root;
  if (isMedia && (src || pathText)) {
    root = document.createElement('div');
    root.className = withClass('att-thumb-wrap');
    const img = document.createElement('img');
    img.className = 'att-thumb';
    img.alt = nameText;
    img.draggable = false;
    const thumbRoot = root;
    // A thumbnail that cannot be shown stays in the strip as a failed item; its retry control loads this
    // one thumbnail again and touches nothing else.
    const showThumbFailed = () => {
      if (thumbRoot.classList.contains('is-failed')) return;
      thumbRoot.classList.add('is-failed');
      img.style.display = 'none';
      const retry = document.createElement('button');
      retry.type = 'button';
      retry.className = 'att-thumb-retry';
      retry.title = t('messages.retry');
      retry.setAttribute('aria-label', t('messages.retry') + (nameText ? ' ' + nameText : ''));
      const svgNs = 'http://www.w3.org/2000/svg';
      const icon = document.createElementNS(svgNs, 'svg');
      for (const [name, value] of Object.entries({
        viewBox: '0 0 24 24', width: '14', height: '14', fill: 'none', stroke: 'currentColor',
        'stroke-width': '2', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'aria-hidden': 'true',
      })) icon.setAttribute(name, value);
      for (const d of ['M21 12a9 9 0 1 1-3-6.7', 'M21 3v6h-6']) {
        const path = document.createElementNS(svgNs, 'path');
        path.setAttribute('d', d);
        icon.appendChild(path);
      }
      retry.appendChild(icon);
      retry.addEventListener('click', (event) => {
        event.preventDefault();
        event.stopPropagation();
        retry.remove();
        thumbRoot.classList.remove('is-failed');
        img.style.display = '';
        if (src) {
          img.removeAttribute('src');
          img.src = src;
        } else {
          clearMediaFailure(img);
          hydrateMedia(img, { path: pathText }, showThumbFailed);
        }
      });
      thumbRoot.appendChild(retry);
    };
    if (src) {
      img.src = src;
      img.onerror = showThumbFailed;
    } else {
      // Ticket / ledger leg (popArtifacts.hydrateMedia); its terminal failure lands in the same failed item.
      hydrateMedia(img, { path: pathText }, showThumbFailed);
    }
    root.appendChild(img);
  } else {
    root = document.createElement('div');
    root.className = withClass('att-file');
    const iconSpec = fileIconStyle(extOf(nameText));
    root.title = nameText;
    setHtmlTree(root, '<svg class="att-file-glyph" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="flex-shrink:0"><path d="M13 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V9z"/><polyline points="13 2 13 9 20 9"/></svg>'
      + '<span class="att-file-icon fc-icon ' + iconSpec.cls + '" aria-hidden="true">' + escapeHtml(iconSpec.label) + '</span>'
      + '<span class="att-file-name">' + escapeHtml(nameText) + '</span>');
  }
  if (o.onClick) {
    root.classList.add('is-clickable');
    root.setAttribute('role', 'button');
    root.tabIndex = 0;
    if (o.ariaLabel) root.setAttribute('aria-label', o.ariaLabel);
    root.addEventListener('click', /** @type {EventListener} */ (/** @type {any} */ (o.onClick)));
    root.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); o.onClick(e); }
    });
  }
  if (o.rm) root.appendChild(o.rm);
  return root;
}
