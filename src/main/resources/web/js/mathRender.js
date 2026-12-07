// mathRender.js — 数学公式围栏的按需装载腿（rich-render 批，作者令 2026-11-05
// 08:53：「KaTeX 数学公式 $$…$$ 块级 + $…$ 行内……同样本地 vendored、禁 CDN，
// 同样按需动态 import，不进首屏关键路径。安全：KaTeX 走 trust: false」）。
//
// 分工（与 mermaid/svg 同一纪律，单一管线不另起一套）：
//   utils.js（字符串面）在 `katex` 全局**缺席**时把每段公式换成
//   `<span class="nf-math" data-math-src="…" data-math-display="0|1">原始源码</span>`
//   —— 占位里直接躺着可读的原始 LaTeX，因此「水合没跑到」时的形态是**回退到源码**
//   而不是空白（失败可见的前置条件）；本文件（DOM 面）水合：
//     首次见公式才注入 vendor/katex.min.{css,js}（单飞 Promise，275KB 不进开屏包），
//     渲染成功 → 换成 KaTeX 产物；解析失败 → 保留原始源码 + 可见错误态。
//
// 安全：`trust: false`（作者令）——同时封闭 `\href` / `\url` / `\htmlClass` /
// `\includegraphics` 一类可注入/可外链面；产物落 DOM 前再逐节点剥 `on*` 与
// `href`（belt，见 `sanitizeKatexNodes`）。
//
// 库 PIN：vendored KaTeX（vendor/katex.min.js 275KB / vendor/katex.min.css 23KB，
// 均为上游 dist 原样件）——见 package.json `vendor.assets` 台账与批报告。

import { queueForViewport, registerFence, setFenceState } from './fenceKit.js';
import { t } from './i18n.js';

const KATEX_SCRIPT = '/vendor/katex.min.js';
const KATEX_CSS = '/vendor/katex.min.css';

/** @typedef {import('./fenceKit.js').FenceKind} FenceKind */

/** @type {FenceKind} */
const MATH_KIND = {
  name: 'math',
  selector: '.nf-math',
  stateAttr: 'data-math-state',
  srcAttr: 'data-math-src',
  bodyClass: 'nf-math',
  phClass: 'nf-math-ph',
  render: renderMath,
};

/** @type {Promise<any>|null} */
let katexReady = null;

/** 注入 vendor KaTeX 样式（一次）。 */
function ensureKatexCss() {
  if (document.querySelector('link[data-nf-katex]')) return;
  const link = document.createElement('link');
  link.rel = 'stylesheet';
  link.href = KATEX_CSS;
  link.setAttribute('data-nf-katex', '');
  document.head.appendChild(link);
}

/** 按需装载 vendor KaTeX（单飞）。
 *
 *  ⚠ 这里**不能**直接在主文档用 `<script src>` 注入：页面上 monaco 的 AMD loader
 *  定义了 `window.define.amd`，katex 的 UMD 头会走 `define([], factory)` 分支 ——
 *  模块值进了 loader，`window.katex` 永远不出现（实测 data-math-error =
 *  "katex global missing after load"，且是否命中取决于 monaco 装载时序，属竞态）。
 *  ⚠ 也**不能**用 `fetch + new Function(...)`：StaticRoutes 下发的 CSP 策略为
 *  `script-src 'self' 'unsafe-inline'`（无 `'unsafe-eval'`），`new Function`
 *  在生产环境会直接抛 `EvalError` 导致所有公式降级为红字源码（`.nf-math-error`）。
 *
 *  正解：在临时同源隐藏 `<iframe>` 内通过标准 `<script src="/vendor/katex.min.js">`
 *  装载 —— iframe 全局没有 Monaco 的 `define.amd` / `module` / `exports`，UMD 自动
 *  落到 `self.katex = factory()` 分支，且完全满足 CSP `script-src 'self'`，零竞态、
 *  零 `unsafe-eval`。装载完后挂到 `window.katex` 并移除临时 iframe。
 */
function loadKatex() {
  if (katexReady) return katexReady;
  katexReady = new Promise((resolve, reject) => {
    const w = /** @type {any} */ (window);
    ensureKatexCss();
    if (w.katex && typeof w.katex.renderToString === 'function') {
      resolve(w.katex);
      return;
    }
    const iframe = document.createElement('iframe');
    iframe.setAttribute('aria-hidden', 'true');
    iframe.tabIndex = -1;
    iframe.style.cssText = 'position:absolute;width:0;height:0;border:0;visibility:hidden;pointer-events:none;';
    const cleanup = () => {
      try { iframe.remove(); } catch {}
    };
    const fail = (msg) => {
      cleanup();
      katexReady = null;
      reject(new Error(msg));
    };
    const host = document.body || document.documentElement;
    host.appendChild(iframe);
    const doc = iframe.contentDocument;
    const win = /** @type {any} */ (iframe.contentWindow);
    if (!doc || !win) {
      fail('katex sandbox iframe unavailable');
      return;
    }
    const s = doc.createElement('script');
    s.src = KATEX_SCRIPT;
    s.onload = () => {
      const api = win.katex;
      if (!api || typeof api.renderToString !== 'function') {
        fail('katex global missing after load');
        return;
      }
      w.katex = api;
      cleanup();
      resolve(api);
    };
    s.onerror = () => fail('katex script load failed');
    (doc.head || doc.body || doc.documentElement).appendChild(s);
  });
  return katexReady;
}

/**
 * KaTeX 产物节点消毒（belt over trust:false）：剥 `on*` 事件属性、剥一切
 * `href`（公式不是链接面 —— `\href` 的可见文字保留，可点性去掉）、剥
 * `<script>` / `<iframe>` / `<object>` / `<embed>`。
 * @param {ParentNode} root
 */
function sanitizeKatexNodes(root) {
  root.querySelectorAll('script, iframe, object, embed').forEach((n) => n.remove());
  root.querySelectorAll('*').forEach((el) => {
    for (const at of Array.from(el.attributes)) {
      const name = at.name.toLowerCase();
      if (name.startsWith('on') || name === 'href' || name.endsWith(':href')) el.removeAttribute(at.name);
    }
  });
}

/** HTML 字符串 → 已消毒的节点列表（DOMParser 解析，零 innerHTML）。 */
function htmlToNodes(/** @type {string} */ html) {
  const doc = new DOMParser().parseFromString(html, 'text/html');
  sanitizeKatexNodes(doc.body);
  return Array.from(doc.body.childNodes).map((n) => document.importNode(n, true));
}

/** 失败态：原始源码保持可见（占位里本来就是它）+ 可读错误读数。 */
function mathError(/** @type {HTMLElement} */ el, /** @type {string} */ detail) {
  el.classList.add('nf-math-error');
  el.setAttribute('data-math-error', detail.slice(0, 160));
  el.setAttribute('title', t('fence.mathFailed') + ' · ' + detail.slice(0, 120));
  setFenceState(el, MATH_KIND, 'error');
}

/** 渲染一段 `.nf-math`。 @param {HTMLElement} el */
async function renderMath(el) {
  const src = el.getAttribute('data-math-src') || '';
  const display = el.getAttribute('data-math-display') === '1';
  try {
    const katex = await loadKatex();
    // 失败一律走**抛出**这条腿（throwOnError: true），不在产物里找红字：
    // KaTeX 0.16.11 的失败面有两条形态 —— ① 结构性解析错 = `<span class="katex-error">`；
    // ② 未定义的命令（例如未加载宏包时的 \foo）= **红字内联**，不带任何错误类，
    // 只能靠颜色认（本批首轮实证）。颜色口径随主题/设计令牌变，写死颜色判据既是
    // 字面量违规（design-tokens 门禁），也会在换主题时失真 —— 所以改判据来源：
    // throwOnError:true 让两条形态都变成同一个 ParseError，错误判定与配色彻底解耦。
    const html = katex.renderToString(src, {
      displayMode: display,
      throwOnError: true,
      strict: 'ignore',
      // 作者令 2026-11-05 08:53：trust 恒 false（禁 \href/\htmlClass 注入面）。
      trust: false,
    });
    const nodes = htmlToNodes(html);
    el.replaceChildren(...nodes);
    // belt：throwOnError 之后产物里理论上不该再有错误节点，出现即按错误态处理
    // （防 KaTeX 未来版本把某类错误降级成「渲染出错误样式」）。
    if (el.querySelector('.katex-error')) {
      el.classList.add('nf-math-error');
      el.setAttribute('data-math-error', t('fence.mathFailed'));
      setFenceState(el, MATH_KIND, 'error');
      return;
    }
    el.classList.remove('nf-math-error');
    setFenceState(el, MATH_KIND, 'done');
  } catch (e) {
    // 占位里躺着的就是原始 LaTeX ⇒ 不 replaceChildren，源码保持可见（失败可见）。
    mathError(el, String((e && /** @type {any} */ (e).message) || e));
  }
}

/**
 * 显式水合（幂等）：把未排队的公式排进 fenceKit 的同一个 IntersectionObserver
 * （queueForViewport 单点），装载仍发生在首次渲染时。
 * @param {Element|Document} root
 */
export function hydrateMathIn(root) {
  const scope = /** @type {ParentNode} */ (root);
  scope.querySelectorAll('.nf-math:not([data-math-state])').forEach((el) => {
    queueForViewport(/** @type {HTMLElement} */ (el), MATH_KIND);
  });
}

/** 全局注册（fenceKit 的 body 级 observer 会把新落 DOM 的公式排进队列）。 */
export function armMathHydrate() {
  registerFence(MATH_KIND);
}

/** 主题翻转：清掉错误着色读数（KaTeX 产物本身跟 CSS 变量走，无需重渲）。 */
export function bumpMathGeneration() {
  document.querySelectorAll('.nf-math[data-math-state="error"]').forEach((el) => {
    el.classList.remove('nf-math-error');
  });
}
