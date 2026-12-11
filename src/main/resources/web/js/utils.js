import { sanitizeMarkdownHtml, markTrustedMath } from './mdSanitize.js';
import { renderUiCard } from './uicard.js';
import { transformLinksAndPaths } from './linkLayer.js';
import state from './state.js';

// ask-code-copy 修（2026-12-01）：代码块复制改走剪贴板单源（安全上下文
// navigator.clipboard；局域网 http 非安全上下文回退 textarea+execCommand）。
import { copyToClipboard, copyRichToClipboard } from './clipboard.js';

import { t, getLocale } from './i18n.js';
import { appendDeviceRouteQuery } from './deviceScope.js';// 本机设备显示名读数（设备角标本名批 2026-10-27）：deviceRoster 单一读取点
// （花名册 self + configData.selfDevice 两源缓存），utils 只消费其同步读数面。
import { currentSelfDeviceName } from './deviceRoster.js';
// voice 块补封批 2026-10-31（作者令「封存所有会话的 voice 块——应随全双工 TTS
// 一起封存，漏网」）：<voice> TTS 输出族与全双工同 flag（voiceEnabled，缺席封存）。
// featureFlags 只依赖 state.js，无导入环。
import { voiceEnabled } from './featureFlags.js';
// 胶囊单实现批 2026-11-06（作者令「回到底部的按钮不要自己造，要跟新消息通知/
// 搜索聊天记录跳转使用同一套」）：↓N / 回到底部 / 搜索回跳 = 同一工厂、同一类名
// `.scroll-new-pill`、同一形态声明（css/chat.css）。
import { createScrollPill } from './scrollPill.js';
import { countUnread } from './unreadCount.js';
// 「N 条未读 → 跳到最上面那条未读」唯一实现（unreadjump 批 2026-12-05）：游标只是
// 「未读行集合」的持有者（本文件仍是 `rec.unreadRows` 那一份，禁第二套计数），本行
// 取的是定位 + 到达高亮两个原语。
import { jumpToRow, flashArrival, PRUNE_STEP_PX, hasReachedEarliestTop, areRowsCompletelyVisible, getEffectiveVisibleRect } from './unreadJump.js';

// ── Exported protocol typedefs (P2-3 core contracts) ──────────────────────

/**
 * One unresolved local file reference reported by a backend tool (Card payload
 * `warnings` / Pop `popFile` item `warnings`). Renderer:
 * cardRegistry.renderCardWarnings.
 * @typedef {Object} FileRefWarning
 * @property {string} [ref] - the verbatim reference as the agent wrote it
 * @property {string|null} [resolvedPath] - resolved filesystem path, when one exists
 * @property {string} [reason] - failure code: not-found / unresolvable / extension-not-allowed / size-exceeded / not-regular-file / other
 * @property {string} [detail] - human-readable reason
 * @property {number} [count] - identical references collapsed into this entry
 */

/**
 * Viewer render context - the payload canvas.js/fileViewers.js hands to a
 * viewer's render(). Binary viewers receive no `content` (backend omits it).
 * @typedef {Object} ViewerContext
 * @property {string} itemType - registry key ('code', 'markdown', 'image', ...)
 * @property {string} [content] - text content (absent for binary files)
 * @property {string} [absPath] - absolute path (resolve relative assets against its dir)
 * @property {string} [fileName]
 * @property {number} [size] - bytes
 * @property {string} [path] - path relative to the workspace root
 * @property {string} [rootPath] - workspace root
 * @property {{device:string,path:string}} [pointer] - canonical remote source identity
 * @property {string} [device] - legacy remote source device
 * @property {string} [remotePath] - legacy remote source path
 * @property {string} [objectUrl] - in-memory viewer resource URL
 * @property {{pageStart?: number}} [anchor] - #303 C3: document-reference jump target (pdf page)
 * @property {FileRefWarning[]} [warnings] - unresolved local references (Pop's popFile item); rendered as the html-card-warning notice above the frame
 * @property {string} [ticket] - nf-file byte-leg access ticket (browser-takeover viewer: mountBrowserTakeover(pane, ctx.ticket, ctx.correlationId)); real runtime field, previously undeclared → canvas.js renderFile call TS2353
 * @property {string} [correlationId] - correlation id paired with `ticket` on the same leg (also used by openWorkspaceItem dedup keys)
 * @property {string} [device] - remote source device; absent for local files
 * @property {string} [remotePath] - remote source path; absent for local files
 * @property {boolean} [readOnly] - remote pointer viewers are read-only
 * @property {boolean} [remoteSaveDisabled] - whether writing back is disabled
 * @property {string|Blob} [objectUrl] - existing object URL or binary Blob for viewer handoff
 */

/**
 * Viewer protocol object - every module under viewers/ default-exports this
 * shape and fileViewers.js registers it by `name`.
 * @typedef {Object} ViewerProtocol
 * @property {string} name - itemType this viewer handles
 * @property {string} label - human label
 * @property {string[]} extensions - file extensions this viewer claims
 * @property {boolean} binary - true when the backend sends no text content
 * @property {number} priority - higher wins on extension conflicts
 * @property {(pane: HTMLElement, ctx: ViewerContext) => (void | Promise<void>)} render
 * @property {(pane: HTMLElement) => void} [dispose] - OPTIONAL teardown (阅读/
 *   编辑体验优化批 2026-11-01). Called by fileViewers.disposeViewer() exactly
 *   once per mount: before the same pane is re-rendered and when the tab is
 *   torn down (canvas.js disposeTabEditor → every close path). Implement it
 *   for anything a pane does NOT own: document/window listeners, timers,
 *   ResizeObserver/IntersectionObserver/MutationObserver, pdf.js documents and
 *   workers, viewer-created object URLs. Element-scoped listeners (including
 *   pane descendants) die with the DOM and need no cleanup. Omitting it is
 *   legal and means "nothing outside the pane survives".
 */

// === Lottie spinner JSON (rotating ring) ===
export const spinnerJson = {
  "v":"5.7.4","fr":60,"ip":0,"op":60,"w":48,"h":48,"nm":"spinner","ddd":0,"assets":[],
  "layers":[{
    "ddd":0,"ind":1,"ty":4,"nm":"ring","sr":1,
    "ks":{
      "o":{"a":0,"k":100},
      "r":{"a":1,"k":[{"i":{"x":[0.833],"y":[0.833]},"o":{"x":[0.167],"y":[0.167]},"t":0,"s":[0]},{"t":60,"s":[360]}]},
      "p":{"a":0,"k":[24,24,0]},"a":{"a":0,"k":[0,0,0]},"s":{"a":0,"k":[100,100,100]}
    },
    "ao":0,
    "shapes":[{
      "ty":"gr",
      "it":[
        {"ty":"el","d":1,"s":{"a":0,"k":[36,36]},"p":{"a":0,"k":[0,0]}},
        {"ty":"st","c":{"a":0,"k":[1,1,1,1]},"o":{"a":0,"k":100},"w":{"a":0,"k":3},"lc":2,"lj":2,"d":[{"n":"d","v":{"a":0,"k":90}},{"n":"g","v":{"a":0,"k":50}}]},
        {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
      ]
    }],
    "ip":0,"op":60,"st":0,"bm":0
  }]
};

// === Lottie spinner initialization ===
const _spinners = {};

export function initSpinner() {
  for (const id of ['lottie-spinner']) {
    const el = document.getElementById(id);
    if (el) {
      _spinners[id] = lottie.loadAnimation({
        container: el, renderer: 'svg', loop: true, autoplay: false,
        animationData: spinnerJson
      });
    }
  }
}

export function playSpinner() {
  const id = state.getActiveView?.()?.dom?.lottieSpinnerEl?.id;
  if (id && _spinners[id]) _spinners[id].play();
}

export function stopSpinner() {
  const id = state.getActiveView?.()?.dom?.lottieSpinnerEl?.id;
  if (id && _spinners[id]) _spinners[id].stop();
}

// === Markdown initialization ===
export function initMarkdown() {
  marked.setOptions({ breaks: true, gfm: true, headerIds: false });
}

// === External-input safe mode (fm-md-social batch, 2026-11-02) ==============
//
// The agent sessions (chat.js / persistence.js / askDock / canvas md viewer …)
// all render through renderMarkdownWithMath. The friend/group/device faces
// (messages.js fillBubble) rendered bodies as raw textContent — agent-generated
// structured text arrived as visible `**`/`- ` syntax. Fix: wire the SAME
// pipeline into those faces (one renderer, no second implementation), with a
// `safe` mode for EXTERNAL input: a friend/group/device peer's message is
// untrusted — a full trust tier above agent output — so raw HTML, non-http(s)
// link schemes and KaTeX trust extensions are refused there.
//
// Safe-mode contract (per-call via opts.safe on renderMarkdownWithMath):
//   · marked `html` tokens (block + inline raw HTML) are ESCAPED to literal
//     text — `<img onerror>` / `<script>` can never enter the DOM;
//   · `link` hrefs are scheme-allow-listed (http/https/mailto; protocol-
//     relative forced to https); everything else degrades to label text;
//     allowed links carry target=_blank rel="noopener noreferrer nofollow"
//     and class md-ext (the face confirms before navigating — messages.js
//     delegate, modal.js __showConfirm);
//   · `image` tokens never auto-fetch remote bytes: rendered as an md-ext
//     link chip to the sanitized src (tracking-pixel refusal), alt text kept;
//   · KaTeX runs with trust:false (no \href/\includegraphics escapes).
// Everything else — code fences + hljs, tables, lists, math, mermaid
// placeholders, output blocks, mention/msg-token chips, copy buttons — is the
// unmodified shared pipeline (single source; agent faces keep trust mode).
//
// 🔴 Fail-closed: safe mode with no usable marked.Renderer degrades the WHOLE
// text to escapeHtml output — never falls through to the trusting path.

/** Scheme allow-list for external links (lowercase; exact scheme match). */
const SAFE_LINK_SCHEMES = ['http', 'https', 'mailto'];
/** Defensive cap: no href longer than this is emitted at all. */
const SAFE_HREF_MAX_LEN = 2048;

/** Sanitize one external href. Returns the URL to emit or null (= refuse →
 *  the anchor degrades to its label text). Bare relative/anchor hrefs are
 *  refused: inside a chat bubble they would resolve against the app origin. */
function safeExternalHref(raw) {
  const s = String(raw || '').trim();
  if (!s || s.length > SAFE_HREF_MAX_LEN) return null;
  const m = s.match(/^([a-zA-Z][a-zA-Z0-9+.-]*):/);
  if (m) return SAFE_LINK_SCHEMES.includes(m[1].toLowerCase()) ? s : null;
  if (s.startsWith('//')) return 'https:' + s; // protocol-relative → pin https
  return null;
}

/** @type {any} */
let _safeRenderer = null;

/** Build (once) the hardened marked renderer. Null = library shape unknown →
 *  callers fail closed. */
function safeMarkedRenderer() {
  if (_safeRenderer !== null || typeof marked === 'undefined') return _safeRenderer;
  const Base = /** @type {any} */ (marked).Renderer;
  if (typeof Base !== 'function') return null;
  const r = new Base();
  // Raw HTML (block + inline): escaped to visible literal text. marked v12
  // hands over either a string (string form) or a token object (loose form).
  r.html = (html) => escapeHtml(typeof html === 'string' ? html : String((html && html.text) || ''));
  // Links: allow-list + hardened anchor. Label renders inline-token content
  // when the token form carries tokens, else the plain label.
  r.link = (href, title, text) => {
    const t = /** @type {any} */ (href && typeof href === 'object' ? href : { href, title, text });
    const url = safeExternalHref(t.href);
    const label = t.tokens && t.tokens.length
      ? /** @type {any} */ (r.parser ? r.parser.parseInline(t.tokens) : escapeHtml(String(t.text || t.href || '')))
      : escapeHtml(String(t.text != null ? t.text : t.href || ''));
    if (!url) return label; // refused → plain label text, no anchor at all
    const titleAttr = t.title ? ` title="${escapeHtml(String(t.title))}"` : '';
    return `<a href="${escapeHtml(url)}"${titleAttr} target="_blank" rel="noopener noreferrer nofollow" class="md-ext">${label}</a>`;
  };
  // Images: never auto-fetch. Allowed-src images render as an external link
  // chip (same confirm gate as links); refused srcs degrade to alt text.
  r.image = (href, title, text) => {
    const t = /** @type {any} */ (href && typeof href === 'object' ? href : { href, title, text });
    const url = safeExternalHref(t.href);
    const alt = String(t.text || t.alt || '');
    if (!url) return escapeHtml(alt);
    const titleAttr = t.title ? ` title="${escapeHtml(String(t.title))}"` : '';
    return `<a href="${escapeHtml(url)}"${titleAttr} target="_blank" rel="noopener noreferrer nofollow" class="md-ext md-ext-img">${escapeHtml(alt || url)}</a>`;
  };
  _safeRenderer = r;
  return r;
}

/**
 * Markdown-ness detector for the fm faces: bodies WITHOUT any markdown
 * syntax keep the byte-identical plain-text face (A3 regression gate);
 * bodies WITH syntax route through the shared markdown pipeline. Single
 * source, imported by messages.js — no second implementation.
 *
 * The guard list mirrors what the pipeline actually transforms (headings,
 * lists, bold/italic/strike, fences, inline code, links, images, tables,
 * blockquotes, math). Single `*` emphasis and single-`_` italics are
 * deliberately NOT detected (multiplication / snake_case false positives);
 * `$x$` inline math uses the same guarded shape the renderer pairs on.
 * @param {string} text
 * @returns {boolean}
 */
export function looksLikeMarkdown(text) {
  if (!text || typeof text !== 'string') return false;
  return /(^|\n)[ \t]{0,3}(#{1,6}[ \t]|\*|-|\+|[>]|\d{1,9}[.)][ \t])/.test(text) // heading / list / quote
    || /(^|\n)[ \t]{0,3}(```|~~~)/.test(text)                                     // fence
    || /\*\*[^*\n]+\*\*/.test(text)                                               // bold
    || /(^|[^\w\\])\*[^*\n]+\*(?!\*)/.test(text)                                  // *italic* (word-bounded)
    || /(^|\n)[ \t]{0,3}(---+|\*\*\*+|___+)[ \t]*($|\n)/.test(text)               // hr
    || /~~[^~\n]+~~/.test(text)                                                   // strike
    || /`[^`\n]+`/.test(text)                                                     // inline code
    || /\[[^\]\n]+\]\([^)\n]+\)/.test(text)                                       // link / image
    || /^\s{0,3}\|.+\|/m.test(text)                                               // table row
    || /\$\$[^$\n]+\$\$/.test(text)                                               // display math
    || /(^|[^\s$])\$(?![\s$])((?:\\\$|[^$\n])*?[^\s$])\$(?!\d)/.test(text)        // inline math (same guards)
    || /(^|[^\w\\])(_{2})[^_\n]+\2/.test(text);                                   // __bold__
}

// === @-mention rendering (mention-render batch, 2026-09-27) ===
//
// Message text naming a MOUNTED project (`@<name>` at word start, the name
// ending at a whitespace boundary) renders as a blue clickable span that
// opens the project workspace in the side file explorer (the click delegate
// lives in mentionComplete.js). Matching runs INSIDE this shared markdown
// pipeline — the VOICEBLOCK/MATHBLOCK placeholder-restore pattern — so the
// streaming, finished and history-restored faces stay byte-consistent, and
// it reuses the ONE project list + fetch cache owned by mentionComplete.js.
//
// The list reaches this module through a provider (wired once in main.js)
// instead of a direct import: utils.js is imported by 29 files, and a new
// module-graph edge from here into mentionComplete → … → branding.js would
// interact with branding's import-order contract (see branding.js header).
//
// Zero-regression contract: text with NO matching @token renders
// byte-identically — the scan is a pure pass-through when nothing matches,
// and code segments (fenced / inline) are split out before scanning, so
// `@` inside code and mid-word `@` (email addresses) never transform.
//
// LRU correctness: `_mdCache` is keyed by raw text, so the shared list's
// generation is part of the key (see renderMarkdownWithMath) — a list change
// starts a new key space and cached HTML can never contradict the list that
// produced the current spans.

/**
 * A mounted project as exposed by the shared mention list.
 * @typedef {{name: string, workspace?: string}} MentionProject
 */

/**
 * A configured bot as exposed by the shared bot-mention list.
 * @typedef {{id?: string, name: string, intro?: string, avatarUrl?: string, avatar?: {color?: string, palette?: string[], pattern?: string[]}, updatedAt?: number}} MentionBot
 */

/** @type {null | (() => {projects: MentionProject[], gen: number})} */
let _mentionProvider = null;

/** @type {null | (() => {bots: MentionBot[], gen: number})} */
let _botMentionProvider = null;

/**
 * Wire the shared project-list readout (main.js, once at boot). The provider
 * is the ONLY data path: this module never fetches and never caches projects.
 * @param {() => {projects: MentionProject[], gen: number}} fn
 */
export function setMentionListProvider(fn) {
  _mentionProvider = fn;
}

/**
 * Wire the shared bot-list readout (main.js, once at boot).
 * @param {() => {bots: MentionBot[], gen: number}} fn
 */
export function setBotMentionListProvider(fn) {
  _botMentionProvider = fn;
}

/**
 * Current provider state; the safe fallback is an empty list (renders stay
 * plain text until wiring/list arrival).
 * @returns {{projects: MentionProject[], gen: number}}
 */
function mentionListState() {
  if (!_mentionProvider) return { projects: [], gen: 0 };
  try {
    const s = _mentionProvider();
    if (s && Array.isArray(s.projects)) return { projects: /** @type {MentionProject[]} */ (s.projects), gen: s.gen };
  } catch (_) { /* a provider hiccup must never break rendering */ }
  return { projects: [], gen: 0 };
}

/**
 * Current bot provider state.
 * @returns {{bots: MentionBot[], gen: number}}
 */
function botMentionListState() {
  if (!_botMentionProvider) return { bots: [], gen: 0 };
  try {
    const s = _botMentionProvider();
    if (s && Array.isArray(s.bots)) return { bots: /** @type {MentionBot[]} */ (s.bots), gen: s.gen };
  } catch (_) { /* a provider hiccup must never break rendering */ }
  return { bots: [], gen: 0 };
}

const MENTION_BOUNDARY_RE = /[\s,，。；;：:！!？?、)）\]】}'"]/;
const MENTION_ASCII_ALNUM_RE = /[a-zA-Z0-9]/;
const MENTION_HEX_RE = /^(?:[0-9a-f]{3}|[0-9a-f]{4}|[0-9a-f]{6}|[0-9a-f]{8})$/i;

function isMentionWordStart(text, at) {
  return at === 0 || !MENTION_ASCII_ALNUM_RE.test(text[at - 1]);
}

export function resolveBotAvatarSrc(bot) {
  const raw = bot && typeof bot.avatarUrl === 'string' ? bot.avatarUrl.trim() : '';
  if (!raw) return '';
  const ver = bot && bot.updatedAt ? String(bot.updatedAt) : '';
  const withVer = (ver && raw.startsWith('/api/bots/') && !raw.includes('v='))
    ? (raw + (raw.includes('?') ? '&' : '?') + 'v=' + encodeURIComponent(ver))
    : raw;
  return withVer.startsWith('/api/') ? appendDeviceRouteQuery(withVer) : withVer;
}

function resolveDeviceMentionIconKind(bot) {
  const p = String((bot && bot.platform) || '').toLowerCase();
  const n = String((bot && bot.name) || '').toLowerCase();
  if (p.includes('ios') || p.includes('android') || p.includes('phone') || p.includes('mobile') || n.includes('iphone') || n.includes('ipad') || n.includes('pixel')) {
    return 'smartphone';
  }
  if (p.includes('mac') || p.includes('darwin') || n.includes('macbook') || n.includes('laptop')) {
    return 'laptop';
  }
  return 'monitor';
}

function buildDeviceMentionIconHtml(bot) {
  const iconKind = resolveDeviceMentionIconKind(bot);
  const cls = 'device-mention-icon' + (bot && bot.online === false ? ' is-offline' : '');
  const inner = iconKind === 'smartphone'
    ? '<rect width="14" height="20" x="5" y="2" rx="2" ry="2"/><path d="M12 18h.01"/>'
    : iconKind === 'laptop'
      ? '<path d="M20 16V7a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v9m16 0H4m16 0 1.28 2.55a1 1 0 0 1-.9 1.45H3.62a1 1 0 0 1-.9-1.45L4 16"/>'
      : '<rect width="20" height="14" x="2" y="3" rx="2"/><line x1="8" x2="16" y1="21" y2="21"/><line x1="12" x2="12" y1="17" y2="21"/>';
  return '<span class="' + cls + '" aria-hidden="true">'
    + '<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">'
    + inner + '</svg></span>';
}

function buildDeviceMentionIconDom(bot) {
  const span = document.createElement('span');
  span.className = 'device-mention-icon' + (bot && bot.online === false ? ' is-offline' : '');
  span.setAttribute('aria-hidden', 'true');
  const iconKind = resolveDeviceMentionIconKind(bot);
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', '13');
  svg.setAttribute('height', '13');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  const addEl = (tag, attrs) => {
    const el = document.createElementNS(svgNS, tag);
    for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, v);
    svg.appendChild(el);
  };
  if (iconKind === 'smartphone') {
    addEl('rect', { width: '14', height: '20', x: '5', y: '2', rx: '2', ry: '2' });
    addEl('path', { d: 'M12 18h.01' });
  } else if (iconKind === 'laptop') {
    addEl('path', { d: 'M20 16V7a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v9m16 0H4m16 0 1.28 2.55a1 1 0 0 1-.9 1.45H3.62a1 1 0 0 1-.9-1.45L4 16' });
  } else {
    addEl('rect', { width: '20', height: '14', x: '2', y: '3', rx: '2' });
    addEl('line', { x1: '8', x2: '16', y1: '21', y2: '21' });
    addEl('line', { x1: '12', x2: '12', y1: '17', y2: '21' });
  }
  span.appendChild(svg);
  return span;
}

function buildBotAvatarHtml(bot) {
  if (bot && bot.kind === 'device') return buildDeviceMentionIconHtml(bot);
  const name = bot && typeof bot.name === 'string' ? bot.name : 'B';
  const initial = escapeHtml(name.trim().charAt(0).toUpperCase() || 'B');
  const src = resolveBotAvatarSrc(bot);
  if (src) {
    const srcAttr = escapeHtml(src).replace(/"/g, '&quot;');
    const nameAttr = escapeHtml(name).replace(/"/g, '&quot;');
    return '<img class="bot-mention-avatar-img" src="' + srcAttr + '" alt="" width="16" height="16" data-bot-name="' + nameAttr + '">';
  }
  const av = bot && bot.avatar;
  if (av && Array.isArray(av.pattern) && av.pattern.length > 0) {
    const color = typeof av.color === 'string' && av.color ? av.color : '#6366f1';
    const pal = Array.isArray(av.palette) ? av.palette : [];
    const gridSize = av.pattern.length;
    const vbSize = gridSize + 4;
    let rects = '';
    for (let r = 0; r < gridSize; r++) {
      const row = String(av.pattern[r] || '');
      for (let c = 0; c < Math.min(gridSize, row.length); c++) {
        const ch = row[c];
        if (ch >= '1' && ch <= '9') {
          const fill = (pal.length ? pal[Number(ch) - 1] : '') || color;
          rects += '<rect x="' + (c + 2) + '" y="' + (r + 2) + '" width="1" height="1" rx="0.18" fill="' + escapeHtml(fill).replace(/"/g, '&quot;') + '"/>';
        }
      }
    }
    if (rects) {
      return '<svg class="bot-mention-avatar-svg" viewBox="0 0 ' + vbSize + ' ' + vbSize + '" width="16" height="16" aria-hidden="true">' + rects + '</svg>';
    }
  }
  return '<span class="bot-mention-avatar-fallback" aria-hidden="true">' + initial + '</span>';
}

function buildBotAvatarDom(bot) {
  if (bot && bot.kind === 'device') return buildDeviceMentionIconDom(bot);
  const name = bot && typeof bot.name === 'string' ? bot.name : 'B';
  const initial = name.trim().charAt(0).toUpperCase() || 'B';
  const src = resolveBotAvatarSrc(bot);
  if (src) {
    const img = document.createElement('img');
    img.className = 'bot-mention-avatar-img';
    img.src = src;
    img.alt = '';
    img.width = 16;
    img.height = 16;
    img.dataset.botName = name;
    return img;
  }
  const av = bot && bot.avatar;
  if (av && Array.isArray(av.pattern) && av.pattern.length > 0) {
    const color = typeof av.color === 'string' && av.color ? av.color : '#6366f1';
    const pal = Array.isArray(av.palette) ? av.palette : [];
    const gridSize = av.pattern.length;
    const vbSize = gridSize + 4;
    const svgNS = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(svgNS, 'svg');
    svg.setAttribute('viewBox', `0 0 ${vbSize} ${vbSize}`);
    svg.setAttribute('width', '16');
    svg.setAttribute('height', '16');
    svg.setAttribute('aria-hidden', 'true');
    svg.classList.add('bot-mention-avatar-svg');
    let count = 0;
    for (let r = 0; r < gridSize; r++) {
      const row = String(av.pattern[r] || '');
      for (let c = 0; c < Math.min(gridSize, row.length); c++) {
        const ch = row[c];
        if (ch >= '1' && ch <= '9') {
          const px = document.createElementNS(svgNS, 'rect');
          px.setAttribute('x', String(c + 2));
          px.setAttribute('y', String(r + 2));
          px.setAttribute('width', '1');
          px.setAttribute('height', '1');
          px.setAttribute('rx', '0.18');
          px.setAttribute('fill', (pal.length ? pal[Number(ch) - 1] : '') || color);
          svg.appendChild(px);
          count++;
        }
      }
    }
    if (count > 0) return /** @type {any} */ (svg);
  }
  const fallback = document.createElement('span');
  fallback.className = 'bot-mention-avatar-fallback';
  fallback.setAttribute('aria-hidden', 'true');
  fallback.textContent = initial;
  return fallback;
}

/**
 * Longest mounted-name match at a word-start '#'.
 * @param {string} text segment being scanned
 * @param {number} at index of the '#'
 * @param {MentionProject[]} projects read-only shared snapshot
 * @returns {{canonical: string, len: number} | null}
 */
function matchMentionAt(text, at, projects) {
  const after = text.slice(at + 1);
  if (/^\d+(?:$|[\s,，。；;：:！!？?、)）\]】}'"])/.test(after)) return null;
  const firstWord = after.split(MENTION_BOUNDARY_RE, 1)[0];
  if (MENTION_HEX_RE.test(firstWord)) return null;
  let bestCanonical = '';
  let bestLen = 0;
  for (const p of projects) {
    const name = p && typeof p.name === 'string' ? p.name : '';
    if (!name || after.length < name.length) continue;
    if (after.slice(0, name.length).toLowerCase() !== name.toLowerCase()) continue;
    const tail = after.slice(name.length);
    if (tail && !MENTION_BOUNDARY_RE.test(tail[0])) continue;
    if (name.length > bestLen) {
      bestLen = name.length;
      bestCanonical = name;
    }
  }
  return bestLen > 0 ? { canonical: bestCanonical, len: bestLen } : null;
}

/**
 * Longest bot-name match at a word-start '@'.
 * @param {string} text
 * @param {number} at
 * @param {MentionBot[]} bots
 * @returns {{bot: MentionBot, len: number} | null}
 */
function matchBotMentionAt(text, at, bots) {
  const after = text.slice(at + 1);
  let bestBot = null;
  let bestLen = 0;
  for (const b of bots) {
    const name = b && typeof b.name === 'string' ? b.name : '';
    if (!name || after.length < name.length) continue;
    if (after.slice(0, name.length).toLowerCase() !== name.toLowerCase()) continue;
    const tail = after.slice(name.length);
    if (tail && !MENTION_BOUNDARY_RE.test(tail[0])) continue;
    if (name.length > bestLen) {
      bestLen = name.length;
      bestBot = b;
    }
  }
  return bestBot ? { bot: bestBot, len: bestLen } : null;
}

/**
 * Replace word-start `@<bot-name>` and `#<mounted-project>` occurrences in a prose segment with
 * MENTIONBLOCK placeholders (collected into `out`), restored as spans after
 * marked.parse. Pure function: no match ⇒ byte-identical string out.
 *
 * @param {string} seg prose segment (code already split out)
 * @param {Array<{canonical?: string, bot?: MentionBot, slice: string}>} out collection sink
 * @returns {string}
 */
function protectMentions(seg, out) {
  const { projects } = mentionListState();
  const { bots } = botMentionListState();
  if (projects.length === 0 && bots.length === 0) return seg;
  let result = '';
  let i = 0;
  while (i < seg.length) {
    const atBot = bots.length ? seg.indexOf('@', i) : -1;
    const atProj = projects.length ? seg.indexOf('#', i) : -1;
    let idx = atBot;
    let ch = '@';
    if (atProj >= 0 && (atBot < 0 || atProj < atBot)) {
      idx = atProj;
      ch = '#';
    }
    if (idx < 0) {
      result += seg.slice(i);
      break;
    }
    const wordStart = isMentionWordStart(seg, idx);
    if (!wordStart) {
      result += seg.slice(i, idx + 1);
      i = idx + 1;
      continue;
    }
    if (ch === '@') {
      const hit = matchBotMentionAt(seg, idx, bots);
      if (hit) {
        out.push({ bot: hit.bot, slice: seg.slice(idx + 1, idx + 1 + hit.len) });
        result += seg.slice(i, idx) + 'MENTIONBLOCK' + (out.length - 1) + 'END';
        i = idx + 1 + hit.len;
        continue;
      }
    } else {
      const hit = matchMentionAt(seg, idx, projects);
      if (hit) {
        out.push({ canonical: hit.canonical, slice: seg.slice(idx + 1, idx + 1 + hit.len) });
        result += seg.slice(i, idx) + 'MENTIONBLOCK' + (out.length - 1) + 'END';
        i = idx + 1 + hit.len;
        continue;
      }
    }
    result += seg.slice(i, idx + 1);
    i = idx + 1;
  }
  return result;
}

/**
 * Restore MENTIONBLOCK placeholders as clickable bot/project mention spans.
 *
 * @param {string} html
 * @param {Array<{canonical?: string, bot?: MentionBot, slice: string}>} blocks
 * @returns {string}
 */
function restoreMentions(html, blocks) {
  return html.replace(RE_MENTION_RESTORE, (m, idx) => {
    const rec = blocks[parseInt(idx, 10)];
    if (!rec) return m;
    if (rec.bot) {
      const idAttr = escapeHtml(rec.bot.id || '').replace(/"/g, '&quot;');
      const nameAttr = escapeHtml(rec.bot.name || rec.slice).replace(/"/g, '&quot;');
      const kindAttr = escapeHtml(rec.bot.kind || 'bot').replace(/"/g, '&quot;');
      return '<span class="bot-mention-tag" data-mention-kind="' + kindAttr + '" data-bot-id="' + idAttr + '" data-bot-name="' + nameAttr + '" role="button" tabindex="0">'
        + buildBotAvatarHtml(rec.bot)
        + '<span class="bot-mention-name">@' + escapeHtml(rec.slice) + '</span></span>';
    }
    const attr = escapeHtml(rec.canonical || '').replace(/"/g, '&quot;');
    return '<span class="mention-tag" data-project="' + attr + '">#' + escapeHtml(rec.slice) + '</span>';
  });
}

// === `#` 待办引用渲染（待办结构化批, 2026-11-05 作者令「允许使用 # 来引用待办」）===
//
// 与 `@` 同一条渲染管线、同一套「最长名匹配」算法，只是触发符与边界判据不同：
//   · 触发符 `#`，起始门与 `@` 一致（前置 ASCII 字母/数字不触发，行首/空白/汉字/
//     中文标点之后触发）；
//   · `#` 后紧跟纯数字（任务号形状：井号+数字）或 3/4/6/8 位十六进制（CSS 色值
//     形状：井号+十六进制）**不识别**
//     —— 与补全侧的门禁逐条对齐（同一份判据文字，两处各自实现但规则同源）；
//   · 名字结束边界：空、非字母数字非汉字（标点/空白）—— 中文逗号句号紧跟其后
//     也照样收，这是 `@` 那套"必须空白"判据在中文里的必然放宽；
//   · **识别不到就原样显示**：匹配失败不吞字，扫描只跳过这一个 `#` 继续走。
// 数据面同样走 provider（main.js 注入 todoStore.openItems 快照），本文件不 import
// 待办 store —— 与 @ 提及保持同一个单向依赖形状。

/**
 * 一条可引用的待办（渲染侧只需要名字与详情/ id）。
 * @typedef {{name: string, detail?: string, id?: string}} MentionTodo
 */

/** @type {null | (() => {todos: MentionTodo[], gen: number})} */
let _todoProvider = null;

/**
 * 注入待办清单读口（main.js 启动时一次）。provider 是唯一数据路径：
 * 本模块不取数、不缓存待办。
 * @param {() => {todos: MentionTodo[], gen: number}} fn
 */
export function setTodoListProvider(fn) {
  _todoProvider = fn;
}

/**
 * 当前待办清单状态；安全回落 = 空清单（清单未到 ⇒ 引用按纯文本显示）。
 * @returns {{todos: MentionTodo[], gen: number}}
 */
function todoListState() {
  if (!_todoProvider) return { todos: [], gen: 0 };
  try {
    const s = _todoProvider();
    if (s && Array.isArray(s.todos)) return { todos: /** @type {MentionTodo[]} */ (s.todos), gen: s.gen };
  } catch (_) { /* provider 打嗝不能影响渲染 */ }
  return { todos: [], gen: 0 };
}

/** `#` 之后的 token 若命中色值/任务号形状 ⇒ 不是待办引用。 */
const TODO_DIGIT_HEAD_RE = /^\d/;
const TODO_HEX_SHAPE_RE = /^[0-9a-f]{3}$|^[0-9a-f]{4}$|^[0-9a-f]{6}$|^[0-9a-f]{8}$/i;
/** 名字后续字符必须是"词边界"（非字母数字非汉字）才算完整引用。 */
const TODO_WORD_CONT_RE = /[\p{L}\p{N}_]/u;

/**
 * `#` 处的待办引用最长名匹配。
 *
 * @param {string} text 正在扫描的片段
 * @param {number} at `#` 的下标
 * @param {MentionTodo[]} todos 只读清单快照
 * @returns {{todo: MentionTodo, len: number} | null}
 */
function matchTodoAt(text, at, todos) {
  const after = text.slice(at + 1);
  if (!after) return null;
  // 形状门禁（与补全侧 blockDigitStart / blockHexColor 同源）：任务号与色值一律
  // 不认作待办引用。
  if (TODO_DIGIT_HEAD_RE.test(after)) return null;
  const token = after.split(/[\s，。！？；：、,.!?;:)/\]】」』]/)[0];
  if (token && TODO_HEX_SHAPE_RE.test(token)) return null;
  /** @type {Array<{todo: MentionTodo, len: number}>} */
  const matches = [];
  for (const todo of todos) {
    const name = todo && typeof todo.name === 'string' ? todo.name : '';
    if (!name || after.slice(0, name.length).toLowerCase() !== name.toLowerCase()) continue;
    const tail = after.slice(name.length);
    const suffix = todo.id ? '·' + todo.id : '';
    if (suffix && tail.startsWith(suffix) && !TODO_WORD_CONT_RE.test(tail.slice(suffix.length, suffix.length + 1))) {
      matches.push({ todo, len: name.length + suffix.length });
    } else if (!tail.startsWith('·') && (!tail || !TODO_WORD_CONT_RE.test(tail[0]))) {
      matches.push({ todo, len: name.length });
    }
  }
  const longest = Math.max(0, ...matches.map(match => match.len));
  const winners = matches.filter(match => match.len === longest);
  return winners.length === 1 ? winners[0] : null;
}

/**
 * 把 prose 片段里的 `#<待办名>` 换成 TODOBLOCK 占位符（收集进 `out`），
 * marked.parse 之后再还原成可点 chip。纯函数：无命中 ⇒ 原样返回。
 *
 * @param {string} seg
 * @param {Array<{todo: MentionTodo, slice: string}>} out
 * @returns {string}
 */
function protectTodoRefs(seg, out) {
  const { todos } = todoListState();
  if (todos.length === 0) return seg;
  let result = '';
  let i = 0;
  while (i < seg.length) {
    const at = seg.indexOf('#', i);
    if (at < 0) {
      result += seg.slice(i);
      break;
    }
    // 起始门与 `@` 逐字同源：ASCII 字母/数字之前不触发（`C#` / `a#1`）。
    const wordStart = at === 0 || !/[a-zA-Z0-9]/.test(seg[at - 1]);
    const hit = wordStart ? matchTodoAt(seg, at, todos) : null;
    if (hit) {
      out.push({ todo: hit.todo, slice: seg.slice(at + 1, at + 1 + hit.len) });
      result += seg.slice(i, at) + 'TODOBLOCK' + (out.length - 1) + 'END';
      i = at + 1 + hit.len;
    } else {
      result += seg.slice(i, at + 1);
      i = at + 1;
    }
  }
  return result;
}

/**
 * 还原 TODOBLOCK 占位符为可点待办 chip。动态值一律 escapeHtml；落进双引号
 * 属性的值再转义 `"`（escapeHtml 是文本节点序列化器，不转引号）。
 *
 * @param {string} html
 * @param {Array<{todo: MentionTodo, slice: string}>} blocks
 * @returns {string}
 */
function restoreTodoRefs(html, blocks) {
  return html.replace(RE_TODO_RESTORE, (m, idx) => {
    const rec = blocks[parseInt(idx, 10)];
    if (!rec) return m;
    const t0 = rec.todo;
    const nameAttr = escapeHtml(t0.name).replace(/"/g, '&quot;');
    const idAttr = escapeHtml(t0.id || '').replace(/"/g, '&quot;');
    const detailAttr = escapeHtml(t0.detail || '').replace(/"/g, '&quot;');
    return '<span class="todo-tag" data-todo="' + nameAttr + '" data-todo-id="' + idAttr
      + '" data-todo-detail="' + detailAttr + '" role="button" tabindex="0">#'
      + escapeHtml(rec.slice) + '</span>';
  });
}

// === KaTeX math rendering - protect math blocks from Markdown processing ===
// Bounded LRU cache for rendered markdown HTML. History restore and session
// switching re-render identical content; caching avoids repeated
// marked.parse + KaTeX.renderToString work.
// - Key: `${parseVoice}${markedLoaded}${katexLoaded}${locale}|${mentionGen}|${safe}|${stream}|${reportFace}|${text}` —
//   captures every factor that changes the output (voice parsing, library
//   load state, i18n locale used by the copy button, the @-mention project
//   list generation (mention-render batch: a list change must not let cached
//   HTML contradict the current list), the sandbox and streaming modes, the
//   report-block face (report 块可见性批 2026-11-20: a root row and a non-root
//   row render the SAME text differently, so the face must be part of the key),
//   and the raw text).
// - Capacity: 200 entries. Map preserves insertion order; on get we
//   delete+set to move the entry to the end (most recent); on set we evict
//   the first (least recently used) key when over capacity.
const MD_CACHE_CAP = 200;
const _mdCache = new Map();

// ---------- Precompiled hot-path regexes (修法 2, 2026-09-30) ----------
// Every streaming frame re-runs these over the WHOLE accumulated text. A regex
// literal in a function body allocates a fresh RegExp on each evaluation; on a
// per-frame hot path that is pure waste. String.replace/split always start from
// index 0 for a global regex, so hoisting them out is behaviour-preserving.
const RE_VOICE = /<voice>([\s\S]+?)<\/voice>/g;
const RE_CODE_SPLIT = /(```[\s\S]*?(?:```|$)|~~~[\s\S]*?(?:~~~|$)|`+[^`\n]*?`+)/g;
const RE_MATH_DISPLAY_DOLLAR = /\$\$([\s\S]+?)\$\$/g;
const RE_MATH_DISPLAY_BRACKET = /\\\[([\s\S]+?)\\\]/g;
const RE_MATH_INLINE_DOLLAR = /(^|[^\\$])\$(?![\s$])((?:\\\$|[^$\n])*?[^\s$])\$(?!\d)/g;
const RE_MATH_INLINE_PAREN = /(^|[^\\])\\\(\s*(\S(?:[^\n]*?\S)?)\s*\\\)/g;
// The <pre> wrap + close pair used to run as TWO whole-string replace passes.
// They are disjoint (an opening tag can never be a `</pre>`), so ONE alternation
// pass emits byte-identical output while scanning the HTML only once.
const RE_PRE_TAG = /<pre[^>]*>|<\/pre>/g;
const RE_TABLE_TAG = /<table(?:\s[^>]*)?>|<\/table>/gi;
const RE_VOICE_RESTORE = /VOICEBLOCK(\d+)END/g;
const RE_OUTPUT_RESTORE = /<p>OUTPUTBLOCK(\d+)END<\/p>|OUTPUTBLOCK(\d+)END/g;
const RE_OUTPUT_PAIR = /<report>([\s\S]*?)<\/report>/g;
const RE_OUTPUT_ANY_TAG = /<\/?report>/g;
const KNOWN_HTML_TAGS = new Set(
  'a abbr b blockquote br button code dd del details div dl dt em h1 h2 h3 h4 h5 h6 hr i img input kbd li mark ol p pre s samp small span strong sub summary sup table tbody td th thead tr u ul var script iframe object embed form meta base style link template textarea select option svg math'.split(' ')
);
const RE_STANDALONE_TAG_LINE = /^[ \t]{0,3}<\/?([a-zA-Z][a-zA-Z0-9-]*)(?:[ \t][^>\n]*)?>[ \t]*$/;
const RE_MENTION_RESTORE = /MENTIONBLOCK(\d+)END/g;
const RE_TODO_RESTORE = /TODOBLOCK(\d+)END/g;
// msgchip 批（2026-11-01 作者令「消息身份牌系统升级」）：带短名引用形态
// {{msg:sid8-seq6|短名}} → 渲染成可点小牌 chip（牌面 = 短名；点击弹小窗看原消息）。
// 语法与引擎侧单一实现源（scala nebflow.core.msgtokens.MsgTokenRegistry.TokenRegex）
// 同一条规则：sid8 = 8 位 hex、seq = 6 位、短名 = 除 `{` `}` `|` 换行外 1..40 字。
// 🔴 只匹配**带名**形态——旧裸牌 {{msg:sid8-seq6}} 不入本正则（现状渲染逐字节不变）。
// 畸形/超长/空名 = 不匹配 = 原样字面透传（零解析豁免、零崩溃面）；占位符恢复与
// MATHBLOCK 同构（marked 前提取、marked 后恢复；提取只在非代码段——RE_CODE_SPLIT
// 奇偶分段内做，围栏/行内代码里的牌是代码内容，保持字面）。
const RE_MSG_TOKEN_NAMED = /^\{\{msg:([0-9a-f]{8})-(\d{6})\\?\|([^{}\n|]{1,40})\}\}$/;
const RE_MSG_TOKEN_BARE = /^\{\{msg:([0-9a-f]{8})-(\d{6})\}\}$/;
const RE_MSG_TOKEN_ANY = /\{\{msg(?::(?:[^{}]|\{[^{}]*\})*|\|[^{}\n]*)\}\}/g;
// chatmeta 批（2026-12-01 作者令）：投递面兜底残牌标记——发送方把引擎投递腿的
// `[引用未能解析：{{msg:…}}] 原因：…` 原文回显进消息时，整段收进一枚弱化小牌
// （牌面 = chat.msgTokenUnresolved），**绝不原样露出花括号文本与兜底原因长文**。
// 判据 = 标记位置+形态（方括号包裹 + 内含 {{msg 牌形；「原因：」尾注可缺席），
// 作者自己写的叙述性文字（方括号内无牌形）不受影响。标签形态同样受理
// （unresolved quote / reason:，见游戏本地化注释）。
const RE_UNRESOLVED_QUOTE = /\[(?:引用未能解析|unresolved\s+quote)[^\]\n]*\{\{msg(?::[^{}\n]*|\|[^{}\n]*)\}\}[^\]\n]*\][ \t]*(?:原因：[^\n]*|reason:[^\n]*)?/gi;
const RE_MSGTOKEN_RESTORE = /MSGTOKENBLOCK(\d+)END/g;
// delegate-ref-card 批片 1（2026-12-05 作者令「在消息里引用 delegate，点击就能看到那次
// delegate 的任务具体内容与当前状态」）：`{{delegate:<id>|短名}}`（id = 续做地址 payload =
// DelegateRegistry.validId 的字符集，1..128；短名 = 除 `{}` `|` 换行外 1..40 字）与裸形态
// `{{delegate:<id>}}`（Delegate 回执里给的可粘牌面，短名缺省 = id 自身截断）同族受理。
// 渲染/交互单点 = js/chat/delegateRefCard.js（文档级委托，innerHTML 重建不掉 listener）。
// 🔴 畸形（空 id / 非法字符 / 空名）⇒ 字面透传（与 msg 牌 Plain 判据同纪律，零噪声）；
// 合法牌面即便指向已清理的记录也**先出牌**，点开时由引擎 404 落显式「引用未能解析」。
const RE_DELEGATE_REF_NAMED = /^\{\{delegate:([a-zA-Z0-9._-]{1,128})\\?\|([^{}\n|]{1,40})\}\}$/;
const RE_DELEGATE_REF_BARE = /^\{\{delegate:([a-zA-Z0-9._-]{1,128})\}\}$/;
const RE_DELEGATE_REF_ANY = /\{\{delegate:[^{}\n]*\}\}/g;
const RE_IMG_TAG = /<img\b(?![^>]*\bclass=)/g;
// mermaid-md batch: marked v12 emits fenced ```mermaid exactly as this shape
// (plain `<pre>`, single language class, escaped body). The body is captured
// as-is (already HTML-escaped by marked) — safe for the double-quoted
// data-mermaid-src attribute because marked escapes `"` to `&quot;`.
const RE_MERMAID_BLOCK = /<pre><code class="language-mermaid"[^>]*>([\s\S]*?)<\/code><\/pre>/g;
// rich-render 批（2026-11-05 作者令 08:55「可以，试试内联svg」）：```svg 围栏走
// 与 mermaid 同一形状的占位替换；安全审查不在这条字符串腿上做（字符串正则挡不住
// 实体/命名空间变体），而在 js/svgFence.js 的「解析成 DOM → 白名单重建」腿做。
const RE_SVG_BLOCK = /<pre><code class="language-svg"[^>]*>([\s\S]*?)<\/code><\/pre>/g;

/** 源码面读「末尾有没有未闭合的围栏」，返回它的 info 词（小写；闭合 = 空串）。
 *  这就是流式判据的第二条（第一条 = 调用点报的 `stream` 事实）：
 *  CommonMark 里未闭合围栏 body 仍是代码块，我们**不改它**——图只在围栏闭合后
 *  出现一次。与 `_humanFencesBalanced` 同一读法（开栏 = 带 info 的 ```，
 *  关栏 = 仅反引号的 ```；开栏期间带 info 的 ``` 是字面内容不是嵌套）。 */
function _trailingOpenFence(text) {
  if (text.indexOf('```') === -1) return '';
  let info = '';
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!info) {
      const m = /^```+[ \t]*([\w+#.-]*)/.exec(line);
      if (m && m[1]) info = m[1].toLowerCase();
    } else if (/^```+[ \t]*$/.test(line)) {
      info = '';
    }
  }
  return info;
}

/** 属性值转义（escapeHtml 不转引号，属性面必须自己来）。 */
function _attrEscape(/** @type {string} */ s) {
  return escapeHtml(s).replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

/**
 * 图围栏占位替换（mermaid / svg 共用；单一实现，不各造一套）。
 * 末尾那个未闭合围栏保持代码块（见 _trailingOpenFence）。
 * @param {string} html
 * @param {RegExp} re
 * @param {string} lang
 * @param {string} openFence
 * @param {string} srcAttr
 * @param {string} cls
 * @returns {string}
 */
function _swapFenceBlocks(html, re, lang, openFence, srcAttr, cls) {
  re.lastIndex = 0;
  let total = 0;
  while (re.exec(html) !== null) total++;
  if (total === 0) return html;
  let seen = 0;
  re.lastIndex = 0;
  return html.replace(re, (full, code) => {
    seen++;
    if (seen === total && openFence === lang) return full; // 未闭合尾围栏 = 仍是代码
    return `<div class="${cls}" ${srcAttr}="${code}"><div class="${cls}-body"><div class="${cls}-ph"></div></div></div>`;
  });
}
const RE_UICARD_BLOCK = /<pre><code class="language-uicard"[^>]*>([\s\S]*?)<\/code><\/pre>/g;

function _decodeFenceEntities(s) {
  return s
    .replace(/&#39;/g, "'")
    .replace(/&quot;/g, '"')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&amp;/g, '&');
}

function _swapUiCardBlocks(html, openFence) {
  RE_UICARD_BLOCK.lastIndex = 0;
  let total = 0;
  while (RE_UICARD_BLOCK.exec(html) !== null) total++;
  if (total === 0) return html;
  let seen = 0;
  RE_UICARD_BLOCK.lastIndex = 0;
  return html.replace(RE_UICARD_BLOCK, (full, code) => {
    seen++;
    if (seen === total && openFence === 'uicard') return full;
    const res = renderUiCard(_decodeFenceEntities(code));
    return res ? res.html : full;
  });
}

// human-face batch (2026-10-30, 设计稿 docs/design/20261030_human-readable-
// presentation.zh-CN.md 二期): marked v12 emits a fenced ```human block in the
// same shape as mermaid (plain <pre>, single language class, escaped body).
const RE_HUMAN_BLOCK = /<pre><code class="language-human"[^>]*>([\s\S]*?)<\/code><\/pre>/g;

export function renderMarkdownWithMath(text, parseVoice = true, opts) {
  if (!text) return '';
  const safe = !!(opts && opts.safe);
  // 流式快照闸（rich-render 批，作者令 2026-11-05 08:51 第 5 条）：`stream:true`
  // ⇒ 本次渲染是「消息还没写完」的中间帧，图围栏一律**保持代码块**（产出零 SVG，
  // 见 _renderMarkdownInternal 的 allowDiagram）。判据单点在管道里，调用点只报
  // 事实（自己是否流式中），不做任何围栏语法判断。
  const stream = !!(opts && opts.stream);
  // Report face is opt-in: only the chat face for root-owned messages asks
  // for it. Every other surface keeps its previous literal-tag rendering
  // (the retired gate defaulted off => tags stayed literal text).
  const reportFace = !!(opts && opts.report);
  // Streaming bypass (mem-diagnosis 20260907 D3): per-frame stream renders
  // re-parse the SAME growing text — every intermediate snapshot used to
  // enter this LRU and evict real entries until the hit rate hit 0. Stream
  // renderers pass { cache:false } and go straight to the parser; only
  // finish*/history renders (stable text) populate the cache.
  if (opts && opts.cache === false) return _renderMarkdownWithMath(text, parseVoice, safe, stream, reportFace);
  // 🔴 safe 是 key 的一部分：同一段文本在两条信任档下产物不同，混键会把
  // 「agent 面可信渲染」与「外部消息安全渲染」互相串味（缓存投毒面）。
  // stream 同理（同名文本在流式档下不产图围栏占位，终态档产）——混键会让
  // 图片在流式中途借缓存漏出。
  // `#` 待办引用代次（待办结构化批 2026-11-05）同理：待办清单变了，已缓存 HTML
  // 里的 chip 就可能指向改名/删除前的旧名 ⇒ 代次进键。
  const key = `${parseVoice ? 1 : 0}${typeof marked !== 'undefined' ? 1 : 0}${typeof katex !== 'undefined' ? 1 : 0}${getLocale()}|${mentionListState().gen}.${botMentionListState().gen}.${todoListState().gen}|${safe ? 'S' : 'T'}|${stream ? 'S' : 'F'}|${reportFace ? 'R' : 'r'}|${text}`;
  const hit = _mdCache.get(key);
  if (hit !== undefined) {
    _mdCache.delete(key);
    _mdCache.set(key, hit);
    return hit;
  }
  // 冷启动批⑤（2026-10-30 作者实证「偶发收到的消息以原始 markdown 文本显示
  // 不渲染」）：渲染器**永不抛** —— 修前一枚病态输入让 marked/KaTeX/DOM 后
  // 处理在 rAF 升级批中途抛错，链上后续消息全部滞留 textContent 原始态
  // （persistence.js 两升级批已同步加单元素护栏，双保险）。异常腿回落
  // escapeHtml 纯文本（安全、可读、绝不整行消失，也区别于编辑态显源码）。
  let html;
  try {
    html = _renderMarkdownWithMath(text, parseVoice, safe, stream, reportFace);
  } catch (e) {
    html = escapeHtml(text);
  }
  _mdCache.set(key, html);
  if (_mdCache.size > MD_CACHE_CAP) {
    _mdCache.delete(_mdCache.keys().next().value);
  }
  return html;
}

function _renderMarkdownWithMath(text, parseVoice, safe, stream, reportFace) {
  if (typeof marked === 'undefined') return escapeHtml(text);
  // safe 档（外部消息面）：渲染器形态不可用 ⇒ **整段回落转义纯文本**（fail
  // closed），绝不落到可信腿上——外部输入不接受「降级但仍可信」。
  let safeRenderer = null;
  if (safe) {
    safeRenderer = safeMarkedRenderer();
    if (!safeRenderer) return escapeHtml(text);
  }
  // voice 块补封批 2026-10-31（作者令「封存所有会话的 voice 块」，漏网面）：
  // 全双工 TTS 已随 #508 封存（voiceEnabled 缺席即封存），TTS 输出族
  // （<voice> 块 = .voice-block 可点绿字 + VoicePlayer 播报）是同源漏网——
  // 封存态下剥签按普通内联文本渲染（内容零丢失、零 .voice-block、零播放
  // 入口）；features.voice:true 解封时提取路径原样回归（零删除惯例）。
  if (parseVoice && !voiceEnabled()) {
    text = text.replace(RE_VOICE, '$1');
  }
  // output 块语法批（作者令 2026-10-31 16:13，16:16 修订标签式）：成对
  // `<report>…</report>` 标签 = 用户可见内容。提取照 voice 块同构（占位符
  // 先行、marked 后恢复）；平衡闸照 ```human 围栏「整段等闭合」同构——全部
  // 成对闭合才提取，散标签（流式中间态/手误）转义为字面文本：marked 会把裸
  // `<report>` 当 HTML 块把后续内容整段吞掉，必须先行掐断。无标签文本零改动
  // （降级语义：未包裹的旧内容照常全显，不吞历史消息）。
  // 根因修复（2026-12-08）：此前仅在 `reportFace === true` 时提取/转义 `<report>`，
  // 导致 Bot / Temp 会话、非 root 消息与增量流式路径把 `<report>` 裸送进 marked，
  // 触发 CommonMark Type 7 HTML 块吞掉首段至空行前的全部 Markdown（`**加粗**` /
  // `` `code` `` 裸露源码，空行后的列表却正常渲染），随后又被 sanitizeMarkdownHtml
  // 剥去 `<report>` 标签。无论是否摘除框外文本（摘除仍由调用方 `applyOutputFace`
  // 控制），管线本身都必须透明提取成对 `<report>`、转义散标签，绝不让裸标签
  // 破坏 Markdown 块边界。
  const outputBlocks = [];
  if (text.indexOf('<report>') !== -1 || text.indexOf('</report>') !== -1) {
    // 围栏安全批（作者令：块形态就是为了避开 md 语法冲突，提取器不能反被
    // 围栏骗了）：扫描/提取都先过 _maskCodeFences 掩码——围栏内的字面标签
    // 是代码内容，不触发剥离，也吃不到转义（转义会腐蚀围栏体）。与渠道侧
    // 单一实现源（scala nebflow.social.outbound.OutputBlock）同一条规则。
    const masked = _maskCodeFences(text);
    if (_outputTagsBalancedOn(masked)) {
      // 成对闭合 ⇒ 占位替换只落在围栏外的对上：掩码串上找对、按 1:1 偏移
      // 回原文 splice（尾→头，偏移保持有效；块序 = 出现序）。
      const pairs = [];
      RE_OUTPUT_PAIR.lastIndex = 0;
      let pm;
      while ((pm = RE_OUTPUT_PAIR.exec(masked)) !== null) {
        pairs.push({
          start: pm.index,
          end: pm.index + pm[0].length,
          inner: text.slice(pm.index + 8, pm.index + pm[0].length - 9).trim()
        });
      }
      for (let i = pairs.length - 1; i >= 0; i--) {
        const p = pairs[i];
        outputBlocks[i] = p.inner;
        text = text.slice(0, p.start) + `OUTPUTBLOCK${i}END` + text.slice(p.end);
      }
    } else {
      // 散标签（流式中间态/手误）只在围栏外转义为字面文本：marked 会把裸
      // `<report>` 当 HTML 块把后续内容整段吞掉，必须先行掐断。
      const tags = [];
      RE_OUTPUT_ANY_TAG.lastIndex = 0;
      let tm;
      while ((tm = RE_OUTPUT_ANY_TAG.exec(masked)) !== null) {
        tags.push({ start: tm.index, end: tm.index + tm[0].length, tag: tm[0] });
      }
      for (let i = tags.length - 1; i >= 0; i--) {
        const s = tags[i];
        text =
          text.slice(0, s.start) + (s.tag === '<report>' ? '&lt;report&gt;' : '&lt;/report&gt;') + text.slice(s.end);
      }
    }
  }
  // 防御其他未知自定义标签独占一行触发 CommonMark Type 7 HTML 块：
  // 非白名单 HTML/Math/SVG 标签且不在围栏内 ⇒ 转义尖括号，避免吞掉空行前段落的 Markdown。
  if (text.indexOf('<') !== -1) {
    const maskedLines = _maskCodeFences(text).split('\n');
    const rawLines = text.split('\n');
    let changed = false;
    for (let i = 0; i < maskedLines.length; i++) {
      const m = RE_STANDALONE_TAG_LINE.exec(maskedLines[i]);
      if (m && !KNOWN_HTML_TAGS.has(m[1].toLowerCase())) {
        rawLines[i] = rawLines[i].replace(/</g, '&lt;').replace(/>/g, '&gt;');
        changed = true;
      }
    }
    if (changed) text = rawLines.join('\n');
  }
  // Extract <voice>...</voice> blocks before any markdown processing (only for AI output, not thinking)
  const voiceBlocks = [];
  const msgTokens = [];
  if (parseVoice && voiceEnabled()) {
    let vp = text.replace(RE_VOICE, (m, content) => {
      voiceBlocks.push(content.trim());
      return `VOICEBLOCK${voiceBlocks.length - 1}END`;
    });
    return _renderMarkdownInternal(vp, voiceBlocks, false, outputBlocks, msgTokens, safe, safeRenderer, !stream);
  }
  return _renderMarkdownInternal(text, voiceBlocks, false, outputBlocks, msgTokens, safe, safeRenderer, !stream);
}

// ── <report> user-visible block (output 块语法批 2026-10-31) ────────────────
// 设计稿：docs/design/20261030_human-readable-presentation.zh-CN.md §11。
// 单管线透明面：标签不现形、内容照 markdown 渲染——canvas md viewer / wiki
// docs / flow 卡 / report 卡四面经此 pass 读得了 output 文档；聊天气泡面的
// 「只显块内容 + 角标展开」摘除语义在 chat.js/outputTag.js（不在管线内做，
// 那里需要源文本级的摘除与原文回填）。
//
/** Source-level gate: true only when the text has ≥1 `<report>...</report>` pair
 *  AND every tag is properly paired in order (no stray close, no nesting). The
 *  fast indexOf pre-check keeps the per-frame streaming hot path at one cheap
 *  scan for the overwhelmingly common no-tag case (same shape as
 *  _humanFencesBalanced). 围栏安全：扫描前先过 _maskCodeFences——围栏内的字面
 *  标签是内容不是结构。 */
function _outputTagsBalanced(text) {
  return _outputTagsBalancedOn(_maskCodeFences(text));
}

/** The balance walk on an ALREADY-masked text (fence regions are NUL runs, so
 *  their literal tags are invisible to the scan). */
function _outputTagsBalancedOn(masked) {
  if (masked.indexOf('<report>') === -1) return false;
  let open = false;
  let saw = false;
  const re = /<\/?report>/g;
  let m;
  while ((m = re.exec(masked)) !== null) {
    if (m[0] === '<report>') {
      if (open) return false; // nesting = not the agreed shape
      open = true;
      saw = true;
    } else {
      if (!open) return false; // stray close
      open = false;
    }
  }
  return saw && !open;
}

/** 同长掩码：``` 围栏区逐字符替换为 NUL（换行保留 ⇒ 偏移与原文 1:1）。围栏
 *  安全批（作者令原文：块形态当初就是为了避开 md 语法冲突，提取器不能反被
 *  围栏骗了）：围栏内字面 <report> 是内容不是结构。开栏 = trim 后以 ```
 *  开头的行；关栏 = trim 后仅 ≥3 个反引号的行（CommonMark；同 ```human 闸的
 *  读法）；未闭合围栏跑到底。与渠道侧单一实现源（scala
 *  nebflow.social.outbound.OutputBlock.maskFences）同一条规则。 */
function _maskCodeFences(text) {
  const lines = text.split('\n');
  let fence = 0;
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const t = line.trim();
    const ticks = (t.match(/^`+/) || [''])[0].length;
    if (fence) {
      lines[i] = '\u0000'.repeat(line.length);
      if (ticks >= fence && !t.slice(ticks).trim()) fence = 0;
    } else if (t.startsWith('>')) {
      lines[i] = '\u0000'.repeat(line.length);
    } else if (ticks >= 3) {
      lines[i] = '\u0000'.repeat(line.length);
      fence = ticks;
    } else {
      lines[i] = line.replace(/(`+)([\s\S]*?)\1/g, m => '\u0000'.repeat(m.length));
    }
  }
  return lines.join('\n');
}

/** Shared inner-content joiner: every balanced pair's body, blank-line joined —
 *  the chat face (outputTag.js) renders this as the whole visible message.
 *  围栏安全：对掩码串找对、按偏移回原文切片（围栏内的字面标签永不入块）。
 *  report 块可见性批（2026-11-20）：总闸 `outputBlock.enabled` 已退役，本提取器
 *  不再读任何开关——调用面（outputTag.hasOutputBlock / applyOutputFace /
 *  defer-output 标记）由**发射会话身份**决定是否呼它，非 root 面根本不进来。 */
export function extractOutputInner(text) {
  const masked = _maskCodeFences(text);
  if (!_outputTagsBalancedOn(masked)) return null;
  const parts = [];
  RE_OUTPUT_PAIR.lastIndex = 0;
  let m;
  while ((m = RE_OUTPUT_PAIR.exec(masked)) !== null) {
    parts.push(text.slice(m.index + 8, m.index + m[0].length - 9).trim());
  }
  return parts.length ? parts.join('\n\n') : null;
}

// ── ```human filter fence (human-face batch 2026-10-30) ────────────────────
// 设计稿：docs/design/20261030_human-readable-presentation.zh-CN.md §3 —
// 框内卡片化、框外 <details> 抽屉、单管线五面（聊天气泡 / Canvas md viewer /
// wiki docs / flow 卡片 / report 卡片）共用此 pass。
//
/** Source-level gate: true only when the text has ≥1 ```human fence AND every
 *  one is closed. Mirrors CommonMark fence semantics (a closing fence is 3+
 *  backticks with no info string; while a fence is open, a ```human line is
 *  literal content, not a nested opener). The fast includes() pre-check keeps
 *  the per-frame streaming hot path (cache:false) at one cheap scan for the
 *  overwhelmingly common no-fence case. */
function _humanFencesBalanced(text) {
  if (text.indexOf('```human') === -1) return false;
  let open = false;
  let saw = false;
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!open) {
      if (/^```human[ \t]*$/.test(line)) { saw = true; open = true; }
    } else if (/^```[ \t]*$/.test(line)) {
      open = false;
    }
  }
  return saw && !open;
}

/** Reverse marked's HTML escaping inside a fenced body so the card content can
 *  be re-rendered as markdown. Order matters: &amp; decodes LAST. */
function _decodeHumanEntities(s) {
  return s
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&amp;/g, '&');
}

// ── 代码块语法高亮（文档渲染批 2026-11-01）──────────────────────────────
// 修前语义：markdown 围栏（```lang）走 marked 原样输出 `<pre><code class=
// "language-x">`，除复制按钮外**没有任何着色**——vendor 里早就躺着
// highlight.min.js 与两套 github 主题 CSS（index.html:48-49,1196），但只有
// 工具调用正文（renderHighlightedContent）用它，文档/对话的代码块一直是裸
// `<pre><code>`。本补丁把同一枚 hljs 接到围栏腿上：零新依赖、零新 vendor。
//
// 口径（三条刻意的收缩，都是为了成本与确定性）：
//   1. 只高亮**带显式且 hljs 认识**的语言标签的围栏；无标签一律不动
//      （highlightAuto 对长文是 O(N·语言数)，流式重渲下不可控）。
//   2. 单块超过 [[FENCE_HIGHLIGHT_MAX_CHARS]] 字节直接放行原文——
//      大块日志不该在渲染路径上做词法分析。
//   3. 未知语言（hljs.getLanguage 返回假）同样放行原文：加个空 hljs 类只会
//      让主题色错位，不如保持现状。
//
// 位置契约：本 pass 必须跑在 mermaid 占位替换（图表不是代码）、human 卡
// 转换（卡不是代码）之后，`<pre>` 复制按钮包裹之前——包裹 pass 按 `<pre>`
// 配对扫描，先包裹会把 `</code></pre>` 挤到新位置。
const FENCE_HIGHLIGHT_MAX_CHARS = 20000;
// marked v12 的围栏形状：`<pre><code class="language-<x>">正文</code></pre>`
// （正文已 HTML 转义；mermaid.md 批的 RE_MERMAID_BLOCK 是同一形状的证据）。
const RE_FENCE_BLOCK = /<pre><code class="language-([\w+#.-]+)"([^>]*)>([\s\S]*?)<\/code><\/pre>/g;

/** 给带语言标签的围栏补 hljs 着色。纯函数：不认识的语言 / 超长 / hljs 缺席 /
 *  无匹配 ⇒ 逐字节原样返回。 */
function _highlightFencedCode(html) {
  if (typeof hljs === 'undefined') return html;
  RE_FENCE_BLOCK.lastIndex = 0;
  const out = html.replace(RE_FENCE_BLOCK, (m, lang, attrs, body) => {
    // 实体解码（marked 转义过一次）→ hljs 自己再转义一次，双向可逆；
    // 不解码就高亮会把 `&lt;` 当字面量切词，token 边界全错。
    const src = _decodeHumanEntities(body);
    if (src.length > FENCE_HIGHLIGHT_MAX_CHARS) return m;
    let res;
    try {
      if (!hljs.getLanguage(lang)) return m;
      res = hljs.highlight(src, { language: lang, ignoreIllegals: true });
    } catch (e) {
      return m; // 任何 hljs 异常都退回原文：渲染器永不抛（冷启动批⑤ 同款纪律）
    }
    if (!res || !res.value) return m;
    return `<pre><code class="language-${lang} hljs"${attrs}>${res.value}</code></pre>`;
  });
  RE_FENCE_BLOCK.lastIndex = 0;
  return out;
}

/** Post-marked transform: split the HTML on closed ```human blocks; render each
 *  fence body as a markdown card; wrap every outside chunk that carries text
 *  in a <details> drawer (whitespace-only chunks pass through untouched). */
function _transformHumanFace(html, humanStream) {
  const parts = [];
  let last = 0;
  let m;
  RE_HUMAN_BLOCK.lastIndex = 0;
  while ((m = RE_HUMAN_BLOCK.exec(html)) !== null) {
    if (m.index > last) parts.push({ kind: 'out', html: html.slice(last, m.index) });
    parts.push({ kind: 'card', code: m[1] });
    last = m.index + m[0].length;
  }
  RE_HUMAN_BLOCK.lastIndex = 0;
  if (!parts.length) return html;
  if (last < html.length) parts.push({ kind: 'out', html: html.slice(last) });
  let result = '';
  for (const p of parts) {
    if (p.kind === 'card') {
      // Inner render with noHuman=true: a nested ```human fence inside a card
      // stays a plain code block (no unbounded recursion).
      const inner = _renderMarkdownInternal(_decodeHumanEntities(p.code), [], true, undefined, [], false, null, humanStream);
      result += '<div class="nf-human-card">' + inner + '</div>';
    } else {
      const text = p.html.replace(/<[^>]+>/g, '').replace(/&nbsp;/g, ' ').trim();
      // 围栏语义定案（作者令 2026-10-30 20:13，重启后生效）：围栏在时 = 只显
      // 围栏内人面子，框外内容一律默认折叠（抽屉可展开），五档无渲染豁免——
      // 备考冲刺档 foldDefault="expand-findings" 的框外不折豁免随之退役（档参数
      // 保留在枚举/覆盖面，findings 展开的呈现语义移交下批 calibrate/渲染面
      // 细做）。无渲染支持的面（纯文本/外发）框外照常直出，信息无损。
      if (!text) {
        result += p.html;
      } else {
        const n = text.split('\n').filter((l) => l.trim()).length;
        const label = escapeHtml(t('human.details')) + ' (' + n + ')';
        result += '<details class="nf-human-details"><summary>' + label + '</summary>' + p.html + '</details>';
      }
    }
  }
  return result;
}

/**
 * msg-token chip 提取（msgchip 批）：非代码段内的带短名引用形态
 * {{msg:sid8-seq6|短名}} → MSGTOKENBLOCK<i>END 占位符（marked 前提取，尾部恢复）。
 * 只在 prose 分段调用（RE_CODE_SPLIT 奇偶分段，同 math/mentions 保护缝）——围栏与
 * 行内代码里的牌是代码内容，保持字面。store 缺席（理论不可达，防御）= 原样返回。
 */
function protectMsgTokens(seg, store) {
  if (!store || (seg.indexOf('{{msg') === -1 && seg.indexOf('引用未能解析') === -1 && !/unresolved\s+quote/i.test(seg))) return seg;
  // 残牌标记先收敛（chatmeta 批）：整段 `[引用未能解析：{{msg:…}}] 原因：…` → 一枚
  // 弱化小牌占位符；内层坏牌不再单独出牌（避免同段双牌）。
  seg = seg.replace(RE_UNRESOLVED_QUOTE, () => {
    store.push({ invalid: true, name: t('chat.msgTokenUnresolved') });
    return `MSGTOKENBLOCK${store.length - 1}END`;
  });
  return seg.replace(RE_MSG_TOKEN_ANY, (m) => {
    const exact = RE_MSG_TOKEN_NAMED.exec(m);
    if (exact) {
      store.push({ token: `{{msg:${exact[1]}-${exact[2]}|${exact[3]}}}`, name: exact[3] });
      return `MSGTOKENBLOCK${store.length - 1}END`;
    }
    if (RE_MSG_TOKEN_BARE.test(m)) return m;
    const barIdx = m.indexOf('|');
    if (barIdx === -1) return '';
    let label = m.slice(barIdx + 1, -2).replace(/[{}]/g, '').replace(/\s+/g, ' ').trim();
    if (!label) return '';
    if (label.length > 40) label = label.slice(0, 40) + '…';
    store.push({ invalid: true, name: label });
    return `MSGTOKENBLOCK${store.length - 1}END`;
  });
}

/** 裸形态牌面的显示名（id 截断——牌面短名缺省时的唯一确定读法）。 */
function defaultDelegateRefName(id) {
  return id.length <= 20 ? id : id.slice(0, 20) + '…';
}

/**
 * delegate 引用牌提取（delegate-ref-card 批片 1）：非代码段内的
 * `{{delegate:<id>|短名}}` / `{{delegate:<id>}}` → MSGTOKENBLOCK<i>END 占位符
 * （与 msg 牌同一条提取/恢复腿：marked 前提取、尾部恢复；只在 prose 分段调用 ⇒
 * 围栏与行内代码里的牌保持字面）。store 缺席或畸形 = 原样返回。
 */
function protectDelegateRefs(seg, store) {
  if (!store || seg.indexOf('{{delegate:') === -1) return seg;
  return seg.replace(RE_DELEGATE_REF_ANY, (m) => {
    const named = RE_DELEGATE_REF_NAMED.exec(m);
    const bare = named ? null : RE_DELEGATE_REF_BARE.exec(m);
    const id = named ? named[1] : bare ? bare[1] : '';
    if (!id) return m; // 畸形 ⇒ 字面透传（零噪声）
    store.push({
      kind: 'delegate',
      token: named ? `{{delegate:${id}|${named[2]}}}` : m,
      id,
      name: named ? named[2] : defaultDelegateRefName(id),
    });
    return `MSGTOKENBLOCK${store.length - 1}END`;
  });
}

// Keep this tokenizer in the existing JS module: readers and local test servers
// already serve utils.js as JavaScript and need no extra module MIME handling.
function createCjkEmphasisTokenizer(marked) {
  const tokenizer = new marked.Tokenizer();
  const original = tokenizer.emStrong;
  const originalUrl = tokenizer.url;
  const cjkPunct = /[\u00b7\u2013\u2014\u2018-\u201f\u2026\u3001-\u303f\uff01-\uff0f\uff1a-\uff20\uff3b-\uff40\uff5b-\uff65]/u;
  const cjkChar = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u;
  const cjkPunctBeforeStar = /[\u00b7\u2013\u2014\u2018-\u201f\u2026\u3001-\u303f\uff01-\uff0f\uff1a-\uff20\uff3b-\uff40\uff5b-\uff65](?=\*+)/gu;
  const urlCjkStop = /[\u3000-\u303f\u3040-\u30ff\u4e00-\u9fff\uac00-\ud7af\uff00-\uffef]/;
  tokenizer.emStrong = function (source, masked, previous) {
    let adjustedPrevious = previous;
    if (previous && !this.rules.inline.punctuation.exec(previous)) {
      const m = /^\*+(.)/u.exec(source);
      if (m && (cjkPunct.test(m[1]) || (cjkChar.test(previous) && /[\p{P}\p{S}]/u.test(m[1])))) {
        adjustedPrevious = ' ';
      }
    }
    const adjusted = masked.replace(cjkPunctBeforeStar, '字');
    return original.call(this, source, adjusted, adjustedPrevious);
  };
  tokenizer.url = function (source) {
    const tok = originalUrl.call(this, source);
    if (!tok || !tok.raw || tok.href?.startsWith('mailto:')) return tok;
    const stopIdx = tok.raw.search(urlCjkStop);
    if (stopIdx > 0) {
      return originalUrl.call(this, tok.raw.slice(0, stopIdx));
    }
    return tok;
  };
  return tokenizer;
}

function _copyBlockButtonHtml(extraClass = '') {
  const label = t('chat.copy');
  const cls = extraClass ? 'code-copy-btn ' + extraClass : 'code-copy-btn';
  return '<button class="' + cls + '" type="button" title="' + label + '"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="9" width="13" height="13" rx="2" ry="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg><span>' + label + '</span></button>';
}

function _renderMarkdownInternal(protected_, voiceBlocks, noHuman, outputBlocks, msgTokens, safe, safeRenderer, allowDiagram) {
  if (!msgTokens) msgTokens = [];
  if (allowDiagram === undefined) allowDiagram = true;
  // human-face batch (2026-10-30): the ```human filter fence renders ONLY when
  // every fence in the source is closed (streaming gate, 设计稿 §7.5 落地口径
  // 「整段等闭合」). An unclosed fence (mid-stream snapshot) falls through to
  // the normal code-block path — everything stays visible, nothing crashes, and
  // the card+drawer layout appears in one step the moment the fence closes.
  //
  // safe 档（外部消息面）关掉 ```human：那是 agent 产出的「人面卡」版式族，
  // 外部来信不该驱动版式分栏（正文照常全显，围栏退回普通代码块，零丢失）。
  const humanOn = !noHuman && !safe && _humanFencesBalanced(protected_);
  const mathBlocks = [];
  const mentionBlocks = [];
  // `#` 待办引用块（待办结构化批 2026-11-05）：与 @ 提及同一条保护/还原管线，
  // 代码段已在 RE_CODE_SPLIT 里被切走 ⇒ 围栏/行内代码内的 `#` 天然 inert。
  const todoBlocks = [];
  // Math is protected BEFORE marked.parse and restored AFTER it on the whole
  // HTML string, so the protection must be blind to code regions — otherwise
  // a `$` inside code (shell/JS snippets) is paired up and the KaTeX markup is
  // injected into <code>, corrupting the code text. Code regions are split out
  // first and passed through untouched: odd segments of the split are code
  // (fenced ``` / ~~~ or `inline` spans), even segments are math-eligible prose.
  const protectMath = (seg) => {
    // Note: uses capturing group instead of lookbehind for Safari < 16.4 compatibility
    const add = (math, display) => {
      mathBlocks.push({ display, math: math.trim() });
      return `MATHBLOCK${mathBlocks.length - 1}END`;
    };
    // Display math: $$...$$ and \[...\]
    seg = seg.replace(RE_MATH_DISPLAY_DOLLAR, (m, math) => add(math, true));
    seg = seg.replace(RE_MATH_DISPLAY_BRACKET, (m, math) => add(math, true));
    // Inline math: $...$ and \(...\). The opening delimiter must not be followed
    // by whitespace (or another $) and the closing one must not be preceded by
    // whitespace nor followed by a digit — otherwise currency prose such as
    // "$100 到 $200" pairs up and swallows the text in between.
    seg = seg.replace(RE_MATH_INLINE_DOLLAR,
      (fullMatch, prefix, math) => prefix + add(math, false));
    seg = seg.replace(RE_MATH_INLINE_PAREN,
      (fullMatch, prefix, math) => prefix + add(math, false));
    return seg;
  };
  protected_ = protected_
    .split(RE_CODE_SPLIT)
    .map((seg, i) => (i % 2 === 1
      ? seg
      : protectTodoRefs(
        protectMentions(protectMath(protectDelegateRefs(protectMsgTokens(seg, msgTokens), msgTokens)), mentionBlocks),
        todoBlocks)))
    .join('');
  // safe 档：**逐次调用**注入硬化渲染器（marked.parse 的 per-call option，
  // 实测不污染后续调用 ⇒ agent 面永远走默认渲染器；禁 marked.use 全局换装，
  // 那会在流式交叠时串档）。降级器缺席 ⇒ 上游已 fail closed（走不到这里）。
  let html = marked.parse(protected_, {
    headerIds: false,
    tokenizer: createCjkEmphasisTokenizer(marked),
    ...(safeRenderer ? { renderer: safeRenderer } : {}),
  });
  // Mermaid blocks (mermaid-md batch, 2026-10-23): a ```mermaid fence is a
  // DIAGRAM, not code — swap marked's `<pre><code class="language-mermaid">`
  // for a placeholder div BEFORE the copy-button pass below sees it (so no
  // copy chrome wraps a diagram). The placeholder carries the raw source in
  // `data-mermaid-src` (marked's HTML escaping survives the attribute; the DOM
  // hands the decoded source back at hydration) and js/mermaidRenderer.js
  // renders it asynchronously (lazy viewport, themed, strict-sandboxed). The
  // reserved-height body keeps layout stable while the library loads/renders,
  // and every face that shares this pipeline (canvas md viewer, wiki docs,
  // chat bubbles, flow cards, report cards) gets the same placeholder.
  //
  // rich-render 批（2026-11-05，作者令 08:51 第 5 条 + 08:53 + 08:55）：同一
  // 条腿现在管三件事 —— ① ```mermaid；② ```svg（白名单重建见 svgFence.js）；
  // ③ 流式闸：**两个判据同时成立**才出占位
  //     (a) 本次渲染不是流式快照（调用点报 opts.stream；AI 气泡本身是「整段
  //         只渲一次」的，见 chat.js appendAiText 的注释 —— 这一条护住的是
  //         thinking / dock / popup 这些仍然逐帧重渲的面）；
  //     (b) 该围栏在源码里**已闭合**（_trailingOpenFence）—— 半截围栏仍是代码
  //         块，围栏一闭合就整块出现一次。
  //   理由：逐 token 重渲 = 每帧一次 mermaid.render + 布局抖动，且半截语法必然
  //   报错；两条判据把「产图」钉在「这一版文本已经定稿」上。
  // Link Layer v0.1: pipeline-level URL chipping, LinkCards, source clusters,
  // and internal path chips (runs before uicard/mermaid/highlight so fenced &
  // inline code stay untouched).
  html = transformLinksAndPaths(html, { safe });
  html = _swapUiCardBlocks(html, _trailingOpenFence(protected_));
  if (allowDiagram) {
    const openFence = _trailingOpenFence(protected_);
    html = _swapFenceBlocks(html, RE_MERMAID_BLOCK, 'mermaid', openFence, 'data-mermaid-src', 'nf-mermaid');
    html = _swapFenceBlocks(html, RE_SVG_BLOCK, 'svg', openFence, 'data-svg-src', 'nf-svg');
  }
  // human-face pass (2026-10-30): a CLOSED ```human fence is a human-face card,
  // not code — its markdown body is rendered into `.nf-human-card`; every
  // outside chunk (before / between / after cards) collapses into a
  // `<details class="nf-human-details">` drawer. Runs BEFORE the <pre> copy-
  // button pass so a card never gets code chrome. Single pipeline ⇒ all five
  // markdown faces (chat bubbles, canvas md viewer, wiki docs, flow cards,
  // report cards) pick it up at once, same as the mermaid pass above.
  if (humanOn) html = _transformHumanFace(html, allowDiagram === false);
  // 代码块语法高亮（文档渲染批 2026-11-01）：图表占位与 human 卡都已出局，
  // 此处剩下的围栏才是真正的代码。跑在复制按钮包裹之前（见 _highlightFencedCode
  // 的位置契约）。
  html = _highlightFencedCode(html);
  // Wrap <pre> blocks with a copy button and close the wrapper in the SAME pass
  // (修法 2: one whole-string scan instead of two). The alternation keeps the
  // original per-tag output byte-for-byte: every `<pre…>` gets the wrap opener +
  // button + the tag itself ($&), every `</pre>` becomes `</pre></div>`.
  html = html.replace(RE_PRE_TAG, (tag) => {
    if (tag === '</pre>') return '</pre></div>';
    return '<div class="code-block-wrap">' + _copyBlockButtonHtml() + tag;
  });
  // Wrap every rendered <table> in .md-table-block > .md-table-wrap so wide tables
  // scroll horizontally inside their own box while the copy button stays anchored
  // at the outer top-right corner without drifting or covering header text.
  let tableDepth = 0;
  html = html.replace(RE_TABLE_TAG, (tag) => {
    if (tag[1] === '/') {
      if (tableDepth > 0) tableDepth -= 1;
      return tableDepth === 0 ? tag + '</div></div>' : tag;
    }
    const open = tableDepth === 0
      ? '<div class="md-table-block">' + _copyBlockButtonHtml('md-table-copy-btn') + '<div class="md-table-wrap">' + tag
      : tag;
    tableDepth += 1;
    return open;
  });
  // Restore output blocks (output 块语法批 2026-10-31): each pair's body is
  // rendered by a NESTED internal pass (own math/mermaid/<pre>-wrap handling),
  // so the restore runs AFTER the outer <pre> copy-button pass — restoring
  // earlier would double-wrap the inner code blocks. Tags stay invisible
  // (transparent face); the chat removal/expand semantics live in outputTag.js.
  if (outputBlocks && outputBlocks.length) {
    html = html.replace(RE_OUTPUT_RESTORE, (m, pIdx, idx) => {
      const inner = outputBlocks[parseInt(pIdx ?? idx, 10)] || '';
      // 信任档随嵌套下传（safe + 硬化渲染器）：output 块的内容同样来自外部
      // 消息面，不能靠「嵌套一层」逃出白名单。
      return '<div class="nf-output">' + _renderMarkdownInternal(inner, [], true, undefined, [], safe, safeRenderer) + '</div>';
    });
  }
  // Restore math blocks as KaTeX
  // rich-render 批（2026-11-05 作者令 08:53）：KaTeX 从「开屏就装」改为**按需
  // 装载**（index.html 不再挂 275KB 的 defer script）。katex 缺席时这里产出
  // 占位 span —— 占位里直接躺着**原始 LaTeX 文本**，所以「装载腿没跑到」的
  // 形态是回退到源码而不是空白；js/mathRender.js 首次入视口时装库、渲染、
  // 失败态可见。trust 恒 false（作者令：禁 \href/\htmlClass 一类注入面）。
  mathBlocks.forEach((block, i) => {
    const token = `MATHBLOCK${i}END`;
    const raw = block.display ? `$$${block.math}$$` : `$${block.math}$`;
    // 用函数形态替换：替换串里的 `$` 会被 String.replace 当特殊语法吃掉
    // （`$$` → `$`），LaTeX 源码里 `$` 不罕见，必须绕开这条解释链。
    if (typeof katex !== 'undefined') {
      try {
        const rendered = katex.renderToString(block.math, {
          displayMode: block.display,
          throwOnError: false,
          strict: 'ignore',
          // 作者令 2026-11-05 08:53：trust 恒 false —— `\href` / `\htmlClass` /
          // `\includegraphics` 一族在 trust:true 下会产出可点链接与原始 HTML
          // 片段，等于把 marked 那层的白名单在数学腿里绕开。
          trust: false
        });
        html = html.replace(token, () => markTrustedMath(rendered));
      } catch (e) {
        html = html.replace(token, () => escapeHtml(raw));
      }
      return;
    }
    html = html.replace(token, () => '<span class="nf-math" data-math-src="'
      + _attrEscape(block.math) + '" data-math-display="' + (block.display ? '1' : '0') + '">'
      + escapeHtml(raw) + '</span>');
  });
  // Restore voice blocks as clickable green spans
  html = html.replace(RE_VOICE_RESTORE, (m, idx) => {
    const i = parseInt(idx);
    const vtext = voiceBlocks[i] || '';
    return '<span class="voice-block" data-voice-index="' + i + '">' + escapeHtml(vtext) + '</span>';
  });
  // Restore mention blocks as clickable blue spans (shared-list longest match).
  html = restoreMentions(html, mentionBlocks);
  // Restore `#` 待办引用块同样式 chip（待办结构化批）：未匹配的 `#` 从未被
  // 换进占位符，所以这里只还原真命中，其余文本原样留着（不吞字）。
  html = restoreTodoRefs(html, todoBlocks);
  // Restore msg-token chips (msgchip 批): 带短名引用形态 → 可点小牌（牌面 = 短名）。
  // 交互面（popover/取数）单点在 js/chat/msgTokenChip.js —— 文档级事件委托，不在此绑
  // （innerHTML 重建会掉 listener；委托天然存活于流式/历史/重放全渲染腿）。
  if (msgTokens.length) {
    html = html.replace(RE_MSGTOKEN_RESTORE, (m, idx) => {
      const tok = msgTokens[parseInt(idx, 10)];
      if (!tok) return m;
      // delegate 引用牌（delegate-ref-card 批片 1）：与 msg 牌同一条恢复腿，只换外壳。
      // 牌面 = 短名（缺省 = id 截断）；点击/取数/小窗单点在 js/chat/delegateRefCard.js。
      if (tok.kind === 'delegate') {
        const hint = t('chat.delegateRefHint');
        return '<span class="delegate-ref-chip" data-delegate-ref="' + escapeHtml(tok.token)
          + '" data-delegate-id="' + escapeHtml(tok.id) + '" role="button" tabindex="0"'
          + ' aria-label="' + escapeHtml(tok.name + ' · ' + hint)
          + '" title="' + escapeHtml(hint) + '"><span class="delegate-ref-chip-text">'
          + escapeHtml(tok.name) + '</span></span>';
      }
      if (tok.invalid) {
        // 引用chip居中r2批：短名包内层 .msg-token-chip-text 承接省略号（外层
        // overflow 可见保 inline-block 基线，见 chat.css 同名注释）。
        return '<span class="msg-token-fallback" title="' + escapeHtml(tok.name) + '"><span class="msg-token-chip-text">' + escapeHtml(tok.name) + '</span></span>';
      }
      return '<span class="msg-token-chip" data-msg-token="' + escapeHtml(tok.token)
        + '" role="button" tabindex="0" aria-label="' + escapeHtml(tok.name + ' · ' + t('chat.msgTokenChipHint'))
        + '" title="' + escapeHtml(t('chat.msgTokenChipHint')) + '"><span class="msg-token-chip-text">' + escapeHtml(tok.name) + '</span></span>';
    });
  }
  // Tag images for lightbox zoom (click → full preview). Skip imgs that
  // already carry a class (raw HTML in markdown) to avoid duplicate attrs.
  html = html.replace(RE_IMG_TAG, '<img class="nf-zoom-img"');
  return sanitizeMarkdownHtml(html);
}

// === Plain-text face with mention spans (user messages) ===
/**
 * Build an inline ref chip element for a tokenized message/delegate reference.
 *
 * @param {{ kind?: string, id?: string, name: string, token: string, invalid?: boolean }} tok
 * @returns {HTMLSpanElement}
 */
function buildRefChipElement(tok) {
  const chip = document.createElement('span');
  const inner = document.createElement('span');
  inner.className = 'msg-token-chip-text';
  inner.textContent = tok.name;
  if (tok.kind === 'delegate') {
    const hint = t('chat.delegateRefHint');
    chip.className = 'delegate-ref-chip';
    chip.dataset.delegateRef = tok.token;
    chip.dataset.delegateId = tok.id;
    chip.setAttribute('role', 'button');
    chip.setAttribute('tabindex', '0');
    chip.setAttribute('aria-label', `${tok.name} · ${hint}`);
    chip.title = hint;
    inner.className = 'delegate-ref-chip-text';
  } else if (tok.invalid) {
    chip.className = 'msg-token-fallback';
    chip.title = tok.name;
  } else {
    const hint = t('chat.msgTokenChipHint');
    chip.className = 'msg-token-chip';
    chip.dataset.msgToken = tok.token;
    chip.setAttribute('role', 'button');
    chip.setAttribute('tabindex', '0');
    chip.setAttribute('aria-label', `${tok.name} · ${hint}`);
    chip.title = hint;
  }
  chip.appendChild(inner);
  return chip;
}

export function appendTextWithRefs(parent, text) {
  const s = String(text ?? '');
  if (!s) return;
  if (
    s.indexOf('{{msg') === -1 &&
    s.indexOf('{{delegate:') === -1 &&
    s.indexOf('引用未能解析') === -1 &&
    !/unresolved\s+quote/i.test(s)
  ) {
    parent.appendChild(document.createTextNode(s));
    return;
  }
  const store = [];
  let masked = protectMsgTokens(s, store);
  masked = protectDelegateRefs(masked, store);
  if (!store.length) {
    parent.appendChild(document.createTextNode(s));
    return;
  }
  let lastIdx = 0;
  const re = new RegExp(RE_MSGTOKEN_RESTORE.source, 'g');
  let match;
  while ((match = re.exec(masked)) !== null) {
    if (match.index > lastIdx) {
      parent.appendChild(document.createTextNode(masked.slice(lastIdx, match.index)));
    }
    const tok = store[parseInt(match[1], 10)];
    if (tok) {
      parent.appendChild(buildRefChipElement(tok));
    } else {
      parent.appendChild(document.createTextNode(match[0]));
    }
    lastIdx = match.index + match[0].length;
  }
  if (lastIdx < masked.length) {
    parent.appendChild(document.createTextNode(masked.slice(lastIdx)));
  }
}

export function renderTextWithRefs(el, text) {
  if (!el) return;
  el.textContent = '';
  appendTextWithRefs(el, text);
}

export function hydrateRefsInElement(root) {
  if (!root || typeof document === 'undefined' || !document.createTreeWalker) return;
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      const p = node.parentElement;
      if (!p) return NodeFilter.FILTER_REJECT;
      if (p.closest('code, pre, script, style, .msg-token-chip, .delegate-ref-chip, .msg-token-fallback')) {
        return NodeFilter.FILTER_REJECT;
      }
      const v = node.nodeValue || '';
      if (
        v.indexOf('{{msg') === -1 &&
        v.indexOf('{{delegate:') === -1 &&
        v.indexOf('引用未能解析') === -1 &&
        !/unresolved\s+quote/i.test(v)
      ) {
        return NodeFilter.FILTER_SKIP;
      }
      return NodeFilter.FILTER_ACCEPT;
    }
  });
  const targets = [];
  let n;
  while ((n = walker.nextNode())) targets.push(n);
  for (const node of targets) {
    const frag = document.createDocumentFragment();
    appendTextWithRefs(frag, node.nodeValue || '');
    node.parentNode?.replaceChild(frag, node);
  }
}

export function appendTextWithMentions(parent, text) {
  const { projects } = mentionListState();
  const { bots } = botMentionListState();
  const { todos } = todoListState();
  if (!projects.length && !bots.length && !todos.length) {
    appendTextWithRefs(parent, text);
    return;
  }
  let rest = text;
  for (;;) {
    // 两个触发符里取更靠前的那个（同一次扫描处理 @ Bot 与 # 项目/待办，顺序 = 文本顺序）。
    const atBot = bots.length ? rest.indexOf('@') : -1;
    const atHash = (projects.length || todos.length) ? rest.indexOf('#') : -1;
    /** @type {{ch: string, at: number}} */
    let pick = { ch: '@', at: atBot };
    if (atHash >= 0 && (atBot < 0 || atHash < atBot)) pick = { ch: '#', at: atHash };
    if (pick.at < 0) break;
    const { ch, at } = pick;
    const wordStart = isMentionWordStart(rest, at);
    if (!wordStart) {
      appendTextWithRefs(parent, rest.slice(0, at + 1));
      rest = rest.slice(at + 1);
      continue;
    }
    if (ch === '@') {
      const bhit = matchBotMentionAt(rest, at, bots);
      if (!bhit) {
        appendTextWithRefs(parent, rest.slice(0, at + 1));
        rest = rest.slice(at + 1);
        continue;
      }
      if (at > 0) appendTextWithRefs(parent, rest.slice(0, at));
      const span = document.createElement('span');
      span.className = 'bot-mention-tag';
      span.setAttribute('data-mention-kind', bhit.bot.kind || 'bot');
      span.setAttribute('data-bot-id', bhit.bot.id || '');
      span.setAttribute('data-bot-name', bhit.bot.name);
      span.setAttribute('role', 'button');
      span.setAttribute('tabindex', '0');
      span.appendChild(buildBotAvatarDom(bhit.bot));
      const nameSpan = document.createElement('span');
      nameSpan.className = 'bot-mention-name';
      nameSpan.textContent = '@' + rest.slice(at + 1, at + 1 + bhit.len);
      span.appendChild(nameSpan);
      parent.appendChild(span);
      rest = rest.slice(at + 1 + bhit.len);
      continue;
    }
    const phit = projects.length ? matchMentionAt(rest, at, projects) : null;
    if (phit) {
      if (at > 0) appendTextWithRefs(parent, rest.slice(0, at));
      const span = document.createElement('span');
      span.className = 'mention-tag';
      span.setAttribute('data-project', phit.canonical);
      span.textContent = '#' + rest.slice(at + 1, at + 1 + phit.len);
      parent.appendChild(span);
      rest = rest.slice(at + 1 + phit.len);
      continue;
    }
    const thit = todos.length ? matchTodoAt(rest, at, todos) : null;
    if (thit) {
      if (at > 0) appendTextWithRefs(parent, rest.slice(0, at));
      const span = document.createElement('span');
      span.className = 'todo-tag';
      span.setAttribute('data-todo', thit.todo.name);
      span.setAttribute('data-todo-id', thit.todo.id || '');
      span.setAttribute('data-todo-detail', thit.todo.detail || '');
      span.setAttribute('role', 'button');
      span.setAttribute('tabindex', '0');
      span.textContent = '#' + rest.slice(at + 1, at + 1 + thit.len);
      parent.appendChild(span);
      rest = rest.slice(at + 1 + thit.len);
      continue;
    }
    appendTextWithRefs(parent, rest.slice(0, at + 1));
    rest = rest.slice(at + 1);
  }
  if (rest) appendTextWithRefs(parent, rest);
}

// === User-message face with diagram fences (rich-render 批, 2026-11-05) ===
//
// 作者令 2026-11-05 08:51 第 1 条要求「至少覆盖 agent 回复与用户消息两种气泡
// 面」。用户气泡**整体不走 markdown**（既有裁定：用户输入不得被解释成 markdown，
// 见 appendTextWithMentions 头注），本批不推翻它——只放行**已闭合的图围栏**：
//   · ```mermaid / ```svg 围栏 → 与共享管线同形的占位 div（同一批
//     mermaidRenderer/svgFence 水合，不另起一套渲染）；
//   · 围栏外的一切仍是纯文本（+ @提及 span），零 markdown 解释；
//   · 未闭合围栏（流式中途/手误）整段按纯文本落地——内容零丢失，也不产图。
// 落 DOM 全走 createElement/setAttribute/textContent：无 HTML 串、无注入面。

/**
 * 用户气泡富文本：已闭合的 mermaid/svg 围栏 → 图占位；其余逐字纯文本。
 * @param {HTMLElement} parent
 * @param {string} text
 */
export function appendUserTextWithFences(parent, text) {
  const src = String(text || '');
  // 顺序化切分：一次线性扫描，prose 与围栏交替入列。
  /** @type {Array<{kind: 'text'|'mermaid'|'svg', text: string}>} */
  const parts = [];
  let prose = '';
  const flush = () => { if (prose) { parts.push({ kind: 'text', text: prose }); prose = ''; } };
  if (src.indexOf('```') !== -1) {
    const lines = src.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const open = /^```(mermaid|svg)[ \t]*$/.exec(lines[i]);
      if (!open) { prose += (prose ? '\n' : '') + lines[i]; continue; }
      let j = i + 1;
      while (j < lines.length && !/^```[ \t]*$/.test(lines[j])) j++;
      if (j >= lines.length) {
        // 未闭合：其余全部按纯文本（内容零丢失、不产图）
        prose += (prose ? '\n' : '') + lines.slice(i).join('\n');
        i = lines.length;
        break;
      }
      flush();
      parts.push({ kind: open[1] === 'svg' ? 'svg' : 'mermaid', text: lines.slice(i + 1, j).join('\n') });
      i = j;
    }
  } else {
    prose = src;
  }
  flush();
  for (const part of parts) {
    if (part.kind === 'text') { appendTextWithMentions(parent, part.text); continue; }
    const cls = part.kind === 'mermaid' ? 'nf-mermaid' : 'nf-svg';
    const box = document.createElement('div');
    box.className = cls;
    box.setAttribute(part.kind === 'mermaid' ? 'data-mermaid-src' : 'data-svg-src', part.text);
    const body = document.createElement('div');
    body.className = cls + '-body';
    const ph = document.createElement('div');
    ph.className = cls + '-ph';
    body.appendChild(ph);
    box.appendChild(body);
    parent.appendChild(box);
  }
}

// === One-shot DOM enhancement after the shared list first arrives ===
/**
 * Wrap plain-text `@<mounted-name>` hits in already-rendered bubbles with the
 * same .mention-tag spans the render pipeline emits. Runs ONCE per page load,
 * wired in main.js via mentionComplete.onProjectsArrival: bubbles rendered
 * while the list was still empty show plain text; this makes the styling
 * appear without any user action once the list lands.
 *
 * Pure text-node surgery — no re-render, no scroll writes — so scroll
 * position, msgScrollAnchor compensation and the follow latch are untouched.
 * Scope: message bubbles of the primary chat and agent popups. Skipped
 * subtrees: pre/code, voice blocks, KaTeX, existing mention spans, buttons,
 * svg, script/style — mention styling must never leak into non-prose.
 */
export function enhanceMentionSpansInDom() {
  const { projects } = mentionListState();
  const { bots } = botMentionListState();
  const { todos } = todoListState();
  if (!projects.length && !bots.length && !todos.length) return;
  const bubbles = document.querySelectorAll('#chat .bubble, .flow-agent-modal .bubble');
  bubbles.forEach((bubble) => {
    const walker = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT, {
      /**
       * @param {Node} node
       * @returns {number}
       */
      acceptNode(node) {
        const parent = node.parentElement;
        if (!parent) return NodeFilter.FILTER_REJECT;
        if (parent.closest('pre, code, .voice-block, .mention-tag, .bot-mention-tag, .todo-tag, .katex, button, svg, script, style')) {
          return NodeFilter.FILTER_REJECT;
        }
        return NodeFilter.FILTER_ACCEPT;
      },
    });
    // Advance BEFORE mutating: splitText/replaceWith below detach nodes, so
    // the walker's continuation must be captured first.
    /** @type {Node | null} */
    let node = walker.nextNode();
    while (node) {
      const textNode = /** @type {Text} */ (node);
      node = walker.nextNode();
      wrapMentionsInTextNode(textNode, projects, todos, bots);
    }
  });
}

/**
 * Splice every mention/todo-reference hit of ONE text node into spans,
 * right-to-left so earlier hit indices stay valid while splitting.
 *
 * @param {Text} textNode
 * @param {MentionProject[]} projects read-only shared snapshot
 * @param {MentionTodo[]} [todos] read-only shared snapshot（`#` 引用；缺省 = 不处理）
 * @param {MentionBot[]} [bots] read-only shared snapshot（`@` Bot 引用；缺省 = 不处理）
 */
function wrapMentionsInTextNode(textNode, projects, todos = [], bots = []) {
  const data = textNode.data;
  /** @type {Array<{start: number, len: number, canonical?: string, todo?: MentionTodo, bot?: MentionBot}>} */
  const hits = [];
  let scan = 0;
  while (scan < data.length) {
    const atBot = bots.length ? data.indexOf('@', scan) : -1;
    const atHash = (projects.length || todos.length) ? data.indexOf('#', scan) : -1;
    let idx = atBot;
    let ch = '@';
    if (atHash >= 0 && (atBot < 0 || atHash < atBot)) { idx = atHash; ch = '#'; }
    if (idx < 0) break;
    const wordStart = isMentionWordStart(data, idx);
    if (!wordStart) {
      scan = idx + 1;
      continue;
    }
    if (ch === '@') {
      const bhit = matchBotMentionAt(data, idx, bots);
      if (bhit) {
        hits.push({ start: idx, len: bhit.len, bot: bhit.bot });
        scan = idx + 1 + bhit.len;
        continue;
      }
    } else {
      const phit = projects.length ? matchMentionAt(data, idx, projects) : null;
      if (phit) {
        hits.push({ start: idx, len: phit.len, canonical: phit.canonical });
        scan = idx + 1 + phit.len;
        continue;
      }
      const thit = todos.length ? matchTodoAt(data, idx, todos) : null;
      if (thit) {
        hits.push({ start: idx, len: thit.len, todo: thit.todo });
        scan = idx + 1 + thit.len;
        continue;
      }
    }
    scan = idx + 1;
  }
  for (let h = hits.length - 1; h >= 0; h--) {
    const { start, len, canonical, todo, bot } = hits[h];
    textNode.splitText(start + 1 + len); // tail (rest of the node) becomes a sibling
    const mid = textNode.splitText(start); // mid = the '@<slice>' / '#<slice>' text node
    const span = document.createElement('span');
    if (bot) {
      span.className = 'bot-mention-tag';
      span.setAttribute('data-mention-kind', bot.kind || 'bot');
      span.setAttribute('data-bot-id', bot.id || '');
      span.setAttribute('data-bot-name', bot.name);
      span.setAttribute('role', 'button');
      span.setAttribute('tabindex', '0');
      span.appendChild(buildBotAvatarDom(bot));
      const nameSpan = document.createElement('span');
      nameSpan.className = 'bot-mention-name';
      nameSpan.textContent = mid.data;
      span.appendChild(nameSpan);
    } else if (todo) {
      span.className = 'todo-tag';
      span.setAttribute('data-todo', todo.name);
      span.setAttribute('data-todo-id', todo.id || '');
      span.setAttribute('data-todo-detail', todo.detail || '');
      span.setAttribute('role', 'button');
      span.setAttribute('tabindex', '0');
      span.textContent = mid.data;
    } else {
      span.className = 'mention-tag';
      span.setAttribute('data-project', canonical || '');
      span.textContent = mid.data;
    }
    mid.replaceWith(span);
  }
}

// === HTML escaping ===
export function escapeHtml(text) {
  const div = document.createElement('div');
  div.textContent = text;
  return div.innerHTML;
}

// === 工具卡设备角标（设备角标本名批 2026-10-27 作者令） ===
//
// 作者令原文：「不要用local，本地的也显示本地的设备名」（+ 2026-10-27 07:05 补充
// 裁决：隔离实例 `-iso-<hex8>` 后缀只剥显示面，完整原值放 title/tooltip）。
// 渲染单点：live（chat.js renderTool）与两条历史重放腿（persistence.js localStorage
// 缓存 / 后端历史恢复）共用本 helper——三处逐字同形，禁第二份拷贝。

// 「本机」字面判定词表：引擎侧 `device="local"` 是显式逃生门（fleet.enforceExplicitDevice
// 族），项目 origin 用 "self"（ProjectOrigin.Self）——两字面都按本机解析，大小写不敏感。
const SELF_DEVICE_LITERALS = new Set(['local', 'self']);

/**
 * 设备角标 HTML：入参 = 工具入参的 `device` 原值。
 *   · 本机字面（local/self）⇒ 解析本机设备名：花名册 self（多设备面板同源）→
 *     configData.selfDevice（引擎自身身份；引擎侧无身份文件已含主机名兜底）。
 *     显示名剥 `-iso-<hex8>` 后缀，title 保留完整原值；两源皆缺 ⇒ 空串（不渲染
 *     角标）——**绝不回退「local」字样**。
 *   · 对端名原样直出（现状不变）；空值 ⇒ 空串。
 */
export function deviceTagHtml(rawDevice) {
  const raw = String(rawDevice || '').trim();
  if (!raw) return '';
  let name = raw;
  let titleAttr = '';
  if (SELF_DEVICE_LITERALS.has(raw.toLowerCase())) {
    const self = currentSelfDeviceName();
    if (!self.display) return '';
    name = self.display;
    // 隔离实例（display ≠ full）才挂 tooltip：完整原始名（含 -iso 后缀）只进 title。
    if (self.full && self.full !== self.display) {
      titleAttr = ' title="' + escapeHtml(self.full) + '"';
    }
  }
  return '<span class="tool-device-tag"' + titleAttr + '>' + escapeHtml(name) + '</span>';
}

// === Lucide icons - subtree-scoped replacement ===
// lucide.createIcons() always scans document.querySelectorAll('[data-lucide]')
// (full-DOM walk, 50-200ms per call on large pages). Hot paths (message
// render, list refresh) should call createIconsIn(container) instead, which
// only walks the container subtree. Mimics lucide's own replaceElement:
// kebab name → PascalCase lookup, merges element attrs, applies
// "lucide lucide-<name>" classes. Falls back to global createIcons() when
// called without a root.
export function createIconsIn(root) {
  if (typeof lucide === 'undefined' || !lucide.icons || !lucide.createElement) return;
  if (!root) { lucide.createIcons(); return; }
  const els = [];
  if (root.matches && root.matches('[data-lucide]')) els.push(root);
  els.push(...root.querySelectorAll('[data-lucide]'));
  for (const el of els) {
    const name = el.getAttribute('data-lucide');
    if (!name) continue;
    // Same conversion lucide uses: kebab-case → PascalCase
    const pascal = name.replace(/(\w)(\w*)(_|-|\s*)/g, (m, c, p) => c.toUpperCase() + p.toLowerCase());
    const icon = lucide.icons[pascal];
    if (!icon) continue;
    const [tag, iconAttrs, children] = icon;
    /** @type {Record<string, string>} */
    const elAttrs = {};
    for (const a of el.attributes) elAttrs[a.name] = a.value;
    /** @type {Record<string, string>} */
    const attrs = { ...iconAttrs, 'data-lucide': name, ...elAttrs };
    const classes = ['lucide', `lucide-${name}`, ...(elAttrs.class ? elAttrs.class.split(' ') : [])]
      .map(c => c.trim()).filter(Boolean);
    attrs.class = [...new Set(classes)].join(' ');
    const svg = lucide.createElement([tag, attrs, children]);
    el.replaceWith(svg);
  }
}

// ── Status icon helper (ui-status-redesign 2026-10-05, 分叉①=A / ③=lucide) ──
// State markers that must render inside innerHTML templates (state words,
// pills, banners) without waiting for a createIconsIn pass. Renders the SAME
// vendored lucide geometry (kebab→Pascal lookup, currentColor stroke — JS
// strings must never hardcode a color; the consuming CSS class owns the
// semantic token). Falls back to an `<i data-lucide>` placeholder when the
// vendor lib has not loaded yet — a later createIconsIn pass upgrades it.
// Size via width/height attrs (matches agentManager's inline-style usage);
// always aria-hidden when paired with a visible status word — pass
// { labelled: true } for icon-only carriers so the caller attaches
// title/aria-label itself (usage rule ② of the design spec).
const _STATUS_ICON_PASCAL_RE = /(\w)(\w*)(_|-|\s*)/g;
export function statusIcon(name, size = 14, cls = '') {
  let svg = '';
  if (typeof lucide !== 'undefined' && lucide.icons && lucide.createElement) {
    const pascal = name.replace(_STATUS_ICON_PASCAL_RE, (m, c, p) => c.toUpperCase() + p.toLowerCase());
    const icon = lucide.icons[pascal];
    if (icon) {
      const el = lucide.createElement([
        icon[0],
        { ...icon[1], width: String(size), height: String(size), class: `st-ic ${cls}`.trim() },
        icon[2],
      ]);
      svg = el.outerHTML;
    }
  }
  if (!svg) {
    svg = `<i data-lucide="${name}" class="st-ic ${cls}" style="width:${size}px;height:${size}px"></i>`;
  }
  return svg;
}

// Shorthand alias for escapeHtml
export function esc(s) {
  const d = document.createElement('div');
  d.textContent = s;
  return d.innerHTML;
}

// ── P0 面板投影批（设计稿 20261030_background-task-lifecycle §3.4）───────────
// 后台任务健康枚举词表与容错归一（后端 BgHealth.normalize 同款语义，双端
// 兜底）：healthy/suspect/escalated 之外的任何值（缺字段/脏枚举/旧后端）一律
// 回落 'healthy'——面板行永不因脏数据崩，缺字段（旧后端快照）按最保守呈现。
// 返回 '' 表示输入为空串（调用方据此决定零渲染，保持旧行形态不膨胀）。
const BG_HEALTH_WORDS = ['healthy', 'suspect', 'escalated'];
export function bgHealthNorm(raw) {
  const s = String(raw || '').trim();
  if (!s) return '';
  return BG_HEALTH_WORDS.indexOf(s) >= 0 ? s : 'healthy';
}

// === Diff formatting (unified diff) ===
export function formatDiff(content) {
  if (!content) return null;
  const lines = content.split('\n');
  // Detect unified diff: must contain at least one @@ ... @@ hunk header
  const isUnified = lines.some(l => /^@@\s+-\d+(?:,\d+)?\s+\+\d+(?:,\d+)?\s+@@/.test(l));
  if (!isUnified) return null;

  let oldLine = 0, newLine = 0;
  const html = lines.map(line => {
    // Parse hunk header to reset line counters (don't render it)
    const hm = line.match(/^@@\s+-(\d+)(?:,\d+)?\s+\+(\d+)(?:,\d+)?\s+@@/);
    if (hm) { oldLine = +hm[1]; newLine = +hm[2]; return ''; }
    // Added line - uses new file line number
    if (line.startsWith('+')) {
      const n = newLine++;
      return '<div class="diff-line"><span class="diff-lineno">' + n + '</span><span class="diff-content diff-add">' + esc(line) + '</span></div>';
    }
    // Removed line - uses old file line number
    if (line.startsWith('-')) {
      const n = oldLine++;
      return '<div class="diff-line"><span class="diff-lineno">' + n + '</span><span class="diff-content diff-del">' + esc(line) + '</span></div>';
    }
    // Context line (space prefix) - both counters advance
    oldLine++; newLine++;
    return '<div class="diff-line"><span class="diff-lineno">' + (oldLine - 1) + '</span><span class="diff-content">' + esc(line) + '</span></div>';
  }).filter(Boolean).join('');
  return '<pre>' + html + '</pre>';
}

// === Tool label/summary localization ===

/**
 * Localize a tool label (the first line of tool cards).
 * Backend sends English like "Read(file.scala)" or "Bash\n  (npm run build)".
 * This replaces the tool name portion with the localized equivalent.
 */
export function localizeToolLabel(label) {
  if (!label) return label;
  const firstNewline = label.indexOf('\n');
  const firstLine = firstNewline >= 0 ? label.slice(0, firstNewline) : label;
  const rest = firstNewline >= 0 ? label.slice(firstNewline) : '';

  // "[MCP] toolName" pattern
  if (firstLine.startsWith('[MCP] ')) {
    const mcpName = firstLine.slice(6);
    const localPrefix = t('tool.MCP');
    if (localPrefix !== 'tool.MCP') {
      return '[' + localPrefix + '] ' + mcpName + rest;
    }
    return label;
  }

  // Match "ToolName(args)" - captures tool name and everything inside parens
  const m = firstLine.match(/^(\w+)\((.*)\)$/s);
  if (m) {
    const toolName = m[1];
    const args = m[2];
    const localName = t('tool.' + toolName);
    if (localName !== 'tool.' + toolName) {
      return localName + '(' + args + ')' + rest;
    }
    return label;
  }

  // Bare tool name without parens, e.g. "Bash" (when label is "Bash\n  (cmd)")
  // or "Card" (when label is "Card\n  (title)")
  const bareMatch = firstLine.match(/^(\w+)$/);
  if (bareMatch) {
    const localName = t('tool.' + bareMatch[1]);
    if (localName !== 'tool.' + bareMatch[1]) {
      return localName + rest;
    }
  }

  return label;
}

/**
 * Localize a tool result summary string.
 * Backend sends English like "3 lines", "File created", "2 files matched".
 */
export function localizeToolSummary(summary, toolLabel) {
  if (!summary) return summary;

  // Exact match patterns (most specific first)
  const exactMap = {
    'File created': () => t('tool.result.fileCreated'),
    'File updated': () => t('tool.result.fileUpdated'),
    'Edited': () => t('tool.result.edited'),
    'Created': () => t('tool.result.created'),
    'No output': () => t('tool.result.noOutput'),
    'No matches': () => t('tool.result.noMatches'),
    'No files found': () => t('tool.result.noFilesFound'),
    'Timed out': () => t('tool.result.timedOut'),
    'Blocked': () => t('tool.result.blocked'),
    'Interactive blocked': () => t('tool.result.interactiveBlocked'),
    'Background': () => t('tool.result.background'),
    'Sandbox bypassed': () => t('tool.result.sandboxBypassed'),
    'Auto-background': () => t('tool.result.autoBackground'),
  };

  if (exactMap[summary]) {
    const result = exactMap[summary]();
    if (result !== summary) return result;
  }

  // Regex patterns
  // "N lines"
  let rm = summary.match(/^(\d+) lines$/);
  if (rm) return t('tool.result.lines', { n: rm[1] });

  // "N lines of output"
  rm = summary.match(/^(\d+) lines of output$/);
  if (rm) return t('tool.result.linesOfOutput', { n: rm[1] });

  // "N lines fetched"
  rm = summary.match(/^(\d+) lines fetched$/);
  if (rm) return t('tool.result.linesFetched', { n: rm[1] });

  // "N files found"
  rm = summary.match(/^(\d+) files? found$/);
  if (rm) return t('tool.result.filesFound', { n: rm[1] });

  // "N files matched"
  rm = summary.match(/^(\d+) files? matched$/);
  if (rm) return t('tool.result.filesMatched', { n: rm[1] });

  // "N files with matches"
  rm = summary.match(/^(\d+) files with matches$/);
  if (rm) return t('tool.result.filesWithMatches', { n: rm[1] });

  // "N matches"
  rm = summary.match(/^(\d+) matches$/);
  if (rm) return t('tool.result.matches', { n: rm[1] });

  // "N lines added" / "N lines removed" / combo "Na added, Nr removed"
  rm = summary.match(/^(\d+) lines? added$/);
  if (rm) return t('tool.result.lineAdded', { n: rm[1] });
  rm = summary.match(/^(\d+) lines? removed$/);
  if (rm) return t('tool.result.lineRemoved', { n: rm[1] });

  // "Na added, Nr removed"
  rm = summary.match(/^(\d+) lines? added, (\d+) lines? removed$/);
  if (rm) return t('tool.result.lineAdded', { n: rm[1] }) + ', ' + t('tool.result.lineRemoved', { n: rm[2] });

  // "N of M lines"
  rm = summary.match(/^(\d+) of (\d+) lines$/);
  if (rm) return t('tool.result.ofLines', { current: rm[1], total: rm[2] });

  // "Task #N created"
  rm = summary.match(/^Task #(\d+) created$/);
  if (rm) return t('tool.result.taskCreated', { id: rm[1] });

  return summary;
}

// === Delegate prompt builder ===
export function buildDelegatePromptHtml(inputJson) {
  if (!inputJson) return '';
  try {
    const inp = typeof inputJson === 'string' ? JSON.parse(inputJson) : inputJson;
    if (inp.prompt) {
      return '<div class="delegate-prompt"><span class="delegate-prompt-label">Prompt</span><pre class="tool-body-pre">' + esc(inp.prompt) + '</pre></div>';
    }
  } catch (e) { /* not a delegate tool */ }
  return '';
}

// === Tool detail builder ===
export function buildToolDetail(inputJson, label) {
  if (!inputJson) return '';
  try {
    const input = JSON.parse(inputJson);
    const parts = [];
    if (input.file_path) parts.push('file: ' + input.file_path);
    if (input.command) parts.push('cmd: ' + input.command);
    if (input.url) parts.push('url: ' + input.url);
    if (input.query) parts.push('query: ' + input.query);
    if (input.pattern) parts.push('pattern: ' + input.pattern);
    if (input.path) parts.push('path: ' + input.path);
    if (parts.length === 0) return '';
    return '<div class="detail-cmd">' + esc(parts.join('  ')) + '</div>';
  } catch (e) {
    return '';
  }
}

// ═══ 工具卡折叠单源（ui-unification-20261103-chat-stream → 过程泄漏修复批 2026-11-04）═══
// 「执行命令 — N 行输出」信息密度收敛的**第二版**：默认面 = 一行摘要（工具名 +
// 单行关键参数 + 状态 + 图片引用件），正文与结果默认不进 DOM，整卡点击才装配
// 全文、再点卸下（懒渲染，理由见 mountToolCardBody 头注）。三条默认渲染腿
// （chat.js renderTool + persistence.js 历史与存储两腿）统一经 mountToolCardBody
// 建体；attachToolClick 兼任折叠状态机（整卡可点习惯保留，aria-expanded + title
// 联动，退役的第二行控件见 design-system.css ⑦ 段注）。
// 第一版（6f6b6a81d）的「≤TOOL_PREVIEW_LINES 行可见预览」即作者报的
// 「折叠态被撑长」回归面：TOOL_PREVIEW_LINES / capLines 仅作为 mountToolFold
// 非全文档的兼容读数保留（当前无生产腿走该档）。
export const TOOL_PREVIEW_LINES = 8;

/** card → 全文装配闭包 `(host) => void`（WeakMap 随卡生灭；折叠卡展开时的
 *  全文注入源）。闭包只**装**不返回 HTML 串：图片引用件是带 listener 的
 *  元素，串化会掉接线（tool-card-image-face 批）。 */
const FOLD_BODIES = new WeakMap();

/** delegate 入参的 prompt 原文（buildDelegatePromptHtml 的文本源，供预览截断）。 */
export function delegatePromptRaw(inputJson) {
  if (!inputJson) return null;
  try {
    const inp = typeof inputJson === 'string' ? JSON.parse(inputJson) : inputJson;
    return (inp && typeof inp.prompt === 'string' && inp.prompt) ? inp.prompt : null;
  } catch (e) { return null; }
}

/** 行数封顶：≤ n+1 行原文返回；超出取首 n 行 + 余量计数（「全文 N 行」读数）。 */
function capLines(text, n) {
  const lines = String(text).split('\n');
  if (lines.length <= n + 1) return { text: String(text), more: lines.length - n };
  return { text: lines.slice(0, n).join('\n'), more: lines.length - n };
}

// ══ 工具卡图片引用面（tool-card-image-face 批 2026-11-04）═════════════════
// 作者令：「图片是还是会存在工具卡片泄露出来的问题」。语义裁定：工具卡 = 摘要面
// （命令/参数 + 行数 + 状态），图片**绝不内嵌渲染**——折叠预览与展开全文同权。
// 卡内图片一律折叠为「🖼 图片 ×N」引用件（.tool-img-ref），点击走灯箱单点
// （lightbox.js 唯一出口，本地路径自动票据取数）——绝不内嵌渲染。
//
// 注入路径（本批实证，全库 200k+ 工具行扫描 2026-11-04）：
//   ① 工具结果正文里的 md 图片语法（`![alt](src)`，44 条 /Users|file:|data: 形态：
//      Read md 返图 / Bash cat md / Write 落 md 再回读）—— 本批 string 级折叠；
//   ② Mail 工具卡正文走 renderMarkdownWithMath（chat.js 卡内 markdown 面）——
//      marked 把图片语法渲染成真 <img>（同一批 foldToolCardMedia DOM 兜底收口）。
//
// 面定义：只认**块级独立行**的 md 图片语法（^/$ 锚）——正文行内的 `![…](…)`
// （例如 Bash 输出里碰巧出现的 shell 语法）原样保留，不做图片解读。

/** 独立行 md 图片语法：alt 不跨行，src 不含空白/括号（与链接目标惯例一致）。 */
const RE_TOOL_MD_IMG_LINE = /^[ \t]*!\[([^\]\n]*)\]\(([^()\s]+)[ \t]*\)[ \t]*$/;

/**
 * 工具正文切片：正文行原样保留，连续图片行并成一组（合成「图片 ×N」）。
 * @param {string} src
 * @returns {Array<{kind:'text', text:string}|{kind:'img', paths:string[], alts:string[]}>}
 */
function splitToolBodyImages(src) {
  /** @type {Array<{kind:'text', text:string}|{kind:'img', paths:string[], alts:string[]}>} */
  const blocks = [];
  /** @type {string[]} */
  let buf = [];
  /** @type {{kind:'img', paths:string[], alts:string[]}|null} */
  let cur = null;
  const flushText = () => {
    if (!buf.length) return;
    blocks.push({ kind: 'text', text: buf.join('\n') });
    buf = [];
  };
  for (const line of String(src || '').split('\n')) {
    const m = RE_TOOL_MD_IMG_LINE.exec(line);
    if (m) {
      if (!cur) { flushText(); cur = { kind: 'img', paths: [], alts: [] }; blocks.push(cur); }
      cur.paths.push(m[2]);
      cur.alts.push(m[1]);
      continue;
    }
    cur = null;
    buf.push(line);
  }
  flushText();
  return blocks;
}

/**
 * 「🖼 图片 ×N」引用件（灯箱单点出口；卡内零 <img>）。
 * @param {string[]} paths 图片地址（本地绝对路径 / data: / http(s)）
 * @param {string[]} alts
 */
function toolImgRefEl(paths, alts) {
  const ref = document.createElement('button');
  ref.type = 'button';
  ref.className = 'tool-img-ref';
  const label = t('chat.toolImgRef', { n: paths.length });
  ref.textContent = label;
  ref.setAttribute('aria-label', label);
  ref.dataset.imgCount = String(paths.length);
  ref.addEventListener('click', (e) => {
    e.stopPropagation(); // 不触发卡片折叠状态机（整卡可点）
    // 媒体点击统一批（P16 · 2026-11-11 作者令「电脑端的媒体统一都是canvas打开，
    // 手机端的媒体统一都是直接打开」）：同一分流单点——手机 = 系统直开（铸票/
    // objectURL 链见 mediaOpenRoute）；桌面 = 本机路径直接 Canvas 开件（md 源里
    // 的 /abs/path 形态，readFile 原生可开）；data:/远程 src 桌面维持灯箱。
    // 动态 import：utils 是叶子模块（mediaOpenRoute→popSheet→utils 静态会成环；
    // lightbox/popArtifacts 同理由，与上方灯箱腿同款先例）。
    // mobile-image-lightbox 批（2026-11-17）：「🖼 图片 ×N」引用件本身就是一组
    // ——group = 全部 paths（手机画廊左右滑整组切图）；桌面开首张，逐字不变。
    const items = paths.map((p, i) => ({
      kind: 'image',
      name: alts[i] || p.split('/').pop(),
      src: p,
      path: /^\/(?!\/)/.test(p) ? p : '',
    }));
    const raw = paths[0] || '';
    import('./mediaOpenRoute.js').then((mr) => mr.routeMediaClick(
      items[0] || { kind: 'image', name: alts[0] || raw.split('/').pop(), src: raw, path: /^\/(?!\/)/.test(raw) ? raw : '' },
      (p, n) => import('./popArtifacts.js').then((m) => m.openPopArtifact(p, n)).catch(() => {}),
      () => import('./lightbox.js').then((lb) => lb.openLightbox(raw, alts[0] || '')).catch(() => {}),
      items,
      0
    ));
  });
  return ref;
}

/**
 * 往容器装卡体正文（展开面单源）：文本段走既有高亮/转义管线，图片段装引用件。
 * 过程泄漏修复批（2026-11-04）后**只有展开面**走这里——默认面 = 单行摘要行
 * （label 行 + 图片引用件），正文与结果默认不进 DOM（懒装配）。
 * @param {HTMLElement} container
 * @param {{detailHtml?:string, promptText?:string|null, content?:string|null, label?:string, labelTail?:string}} spec
 * @param {boolean} full true=全文（展开面），false=预览面（≤TOOL_PREVIEW_LINES 行，遗留）
 */
const TOOL_EXPAND_CHUNK_LINES = 120;
const TOOL_EXPAND_CHUNK_CHARS = 16000;

function appendToolContentChunk(container, chunkText, label) {
  for (const block of splitToolBodyImages(chunkText)) {
    if (block.kind === 'img') { container.appendChild(toolImgRefEl(block.paths, block.alts)); continue; }
    const highlighted = renderHighlightedContent(block.text, label);
    container.insertAdjacentHTML('beforeend',
      highlighted || '<pre class="tool-body-pre">' + escapeHtml(block.text) + '</pre>');
  }
}

function mountToolFold(container, { detailHtml = '', promptText = null, content = null, label = '', labelTail = '' }, full) {
  if (detailHtml) container.insertAdjacentHTML('beforeend', detailHtml);
  // 摘要行只显 label 首行（单行摘要面）；label 第二行（"Tool(args)\n  (detail)" 形态
  // 的参数行）在这里随展开面回归，内容不因折叠而丢。
  if (labelTail) container.insertAdjacentHTML('beforeend',
    '<div class="detail-cmd">' + escapeHtml(labelTail.trim()) + '</div>');
  if (promptText) {
    const p = full ? { text: promptText } : capLines(promptText, TOOL_PREVIEW_LINES);
    container.insertAdjacentHTML('beforeend',
      '<div class="delegate-prompt"><span class="delegate-prompt-label">Prompt</span><pre class="tool-body-pre">' + escapeHtml(p.text) + '</pre></div>');
  }
  if (!content) return;
  const src = full ? String(content) : capLines(content, TOOL_PREVIEW_LINES).text;
  const lines = src.split('\n');
  if (!full || (lines.length <= TOOL_EXPAND_CHUNK_LINES && src.length <= TOOL_EXPAND_CHUNK_CHARS)) {
    appendToolContentChunk(container, src, label);
    return;
  }
  let cursor = 0;
  const renderNextChunk = (oldBtn) => {
    if (oldBtn) oldBtn.remove();
    let end = Math.min(cursor + TOOL_EXPAND_CHUNK_LINES, lines.length);
    let slice = lines.slice(cursor, end).join('\n');
    while (end > cursor + 1 && slice.length > TOOL_EXPAND_CHUNK_CHARS) {
      end = Math.max(cursor + 1, Math.floor(cursor + (end - cursor) / 2));
      slice = lines.slice(cursor, end).join('\n');
    }
    cursor = end;
    appendToolContentChunk(container, slice, label);
    const remaining = lines.length - cursor;
    if (remaining > 0) {
      const moreBtn = document.createElement('button');
      moreBtn.type = 'button';
      moreBtn.className = 'ds-tool-expand-more';
      moreBtn.textContent = `继续展开（剩余 ${remaining} 行）`;
      moreBtn.addEventListener('click', (e) => {
        e.stopPropagation();
        renderNextChunk(moreBtn);
      });
      container.appendChild(moreBtn);
    }
  };
  renderNextChunk(null);
}

/**
 * DOM 兜底收口：卡内任何漏网 <img>（Mail 卡 markdown 面、未来新腿）一律换成
 * 「🖼 图片 ×N」引用件——工具卡是摘要面，图片永不内嵌（语义单点）。
 * 连续同父图片合成一件。
 * @param {Element|null} root 工具卡元素
 * @returns {number} 折叠掉的 <img> 数
 */
export function foldToolCardMedia(root) {
  if (!root || typeof root.querySelectorAll !== 'function') return 0;
  const imgs = Array.from(root.querySelectorAll('img'));
  if (!imgs.length) return 0;
  const groups = [];
  for (const img of imgs) {
    const last = groups[groups.length - 1];
    if (last && last.parent === img.parentNode && last.tail === img.previousElementSibling) {
      last.items.push(img);
      last.tail = img;
    } else {
      groups.push({ parent: img.parentNode, items: [img], tail: img });
    }
  }
  for (const g of groups) {
    const paths = g.items.map(i => i.getAttribute('src') || '').filter(Boolean);
    const alts = g.items.map(i => i.getAttribute('alt') || '');
    if (paths.length) g.parent.insertBefore(toolImgRefEl(paths, alts), g.items[0]);
    g.items.forEach(i => i.remove());
  }
  return imgs.length;
}

/**
 * 建工具卡体（三条默认腿单源）。
 * 前置：card.innerHTML 已含 icon + .content + .label（本函数只往 .content 组装）。
 *
 * ══ 过程泄漏修复批（作者令 2026-11-04 14:14 · 问题②「折叠态被撑长」）═══════
 * 改前（ui-unification-20261103-chat-stream，commit 6f6b6a81d）：默认面 =
 * `.ds-tool-card__preview` 里 capLines(content, 8) 的**8 行预览** + `.detail-cmd`
 * 命令全文 + 展开控件 —— 卡还没点开就已经 264px 高（实测：24 行输出的 Bash 卡
 * `previewHeight=264px / cardHeight=297px`），作者「之前都只是一行简单的摘要，
 * 点击后才会呈现结果；现在还没点击，内容和结果就已经很长了」。
 *
 * 改后（本批）：默认面 = **一行摘要**——
 *   icon（状态：✓ / ✕）+ label 首行（工具名 — 单行关键参数，CSS nowrap +
 *   ellipsis 超长截断）+ 失败时的「失败」状态词 + 图片引用件（内联 chip）。
 * 正文/结果/命令全文/delegate prompt **默认一律不进 DOM**（懒装配：全文只在
 * 展开瞬间由 FOLD_BODIES 闭包装配，收起即卸）——默认面可见高度 = 0（正文面），
 * 卡片高度 = 一行。
 *
 * 取舍说明（任务要求「懒渲染 vs display:none + aria-hidden 二者择一说明理由」）：
 * 选**懒渲染**。理由 = 本批的判据是「默认态不得出现明细」；display:none 虽然
 * 视觉等价，但 24 行 × N 张卡的正文仍会进 DOM 并参与 hljs 高亮 + 布局度量
 * （#922 perf 台账同族成本），且「DOM 里有」与「默认态不渲染」在机械断言上不可
 * 区分（回归可借 display 反转复发）。懒渲染把「默认态有没有明细」变成 DOM 结构
 * 事实，断言打的是结构而不是样式开关。
 *
 * 返回 { hasBody } —— 真值时腿据此挂 attachToolClick（整卡可点 = 展开/收起）。
 */
export function mountToolCardBody(card, { detailHtml = '', promptText = null, content = null, label = '', labelTail = '' }) {
  const contentEl = card.querySelector('.content');
  if (!contentEl) return { hasBody: false };
  // ── ① 单行摘要面 ──────────────────────────────────────────────────────
  const preview = document.createElement('div');
  preview.className = 'ds-tool-card__preview';
  // label 行（工具名 — 单行关键参数）搬进摘要壳：CSS 单行 nowrap + ellipsis。
  const labelEl = contentEl.querySelector('.label');
  if (labelEl) preview.appendChild(labelEl);
  // 失败必须看得出（作者边界：不许把失败藏起来）——状态词随摘要行（成功由 ✓
  // 图标承载，不再加字：每卡都写「成功」= 纯噪声，visual-style 自解释铁律）。
  if (card.querySelector('.icon.err')) {
    const st = document.createElement('span');
    st.className = 'ds-tool-card__status';
    st.textContent = t('chat.toolStatusFailed');
    preview.appendChild(st);
  }
  // 图片引用件（tool-card-image-face 批语义不变）：卡内图片一律折叠成内联
  // 「🖼 图片 ×N」chip，点击走灯箱单点——摘要行内联，不占额外高度、绝不内嵌。
  if (content) {
    for (const block of splitToolBodyImages(String(content))) {
      if (block.kind === 'img') preview.appendChild(toolImgRefEl(block.paths, block.alts));
    }
  }
  contentEl.appendChild(preview);

  // ── ② 全文槽：空壳（折叠态零内容、零可见高度；.body hook 恒在）────────
  if (!detailHtml && !promptText && !content && !labelTail) return { hasBody: false };
  const body = document.createElement('div');
  body.className = 'body';
  contentEl.appendChild(body);
  const countLines = (s) => {
    const str = String(s);
    let n = 1;
    let idx = -1;
    while ((idx = str.indexOf('\n', idx + 1)) !== -1) n++;
    return n;
  };
  const total = (content ? countLines(content) : 0)
    + (promptText ? countLines(promptText) : 0);
  card.dataset.nfToolFoldTotal = String(total);
  card.setAttribute('aria-expanded', 'false');
  // 展开提示走 title（无视觉噪声的可达性面；i18n 键沿用同批成对键）
  card.title = t('chat.toolExpandMore', { n: total });
  FOLD_BODIES.set(card, (host) => {
    mountToolFold(host, { detailHtml, promptText, content, label, labelTail }, true);
  });
  return { hasBody: true };
}

// === Tool card click handler（整卡点击；折叠卡走状态机，遗留卡原样开合） ===
export function attachToolClick(card, bareProcess = false, bgFoldProcess = false) {
  if ((bareProcess || card.closest('[data-nf-bare-process-rows="1"]')) && !bgFoldProcess && !card.closest('[data-nf-bg-fold-process="1"]')) {
    const body = card.querySelector('.body');
    const buildFull = FOLD_BODIES.get(card);
    if (body) {
      if (buildFull) buildFull(body);
      body.classList.add('open');
    }
    card.removeAttribute('aria-expanded');
    card.removeAttribute('title');
    return;
  }
  card.addEventListener('click', () => {
    const body = card.querySelector('.body');
    if (!body) return;
    const buildFull = FOLD_BODIES.get(card);
    if (buildFull) {
      // 折叠状态机：全文只在展开瞬间进 DOM，收起即卸（往返无泄漏）。
      const opening = !body.classList.contains('open');
      if (opening) {
        body.innerHTML = '';
        buildFull(body);          // 装配式（图片引用件带 listener，不能串化）
        body.classList.add('open');
      } else {
        body.innerHTML = '';
        body.classList.remove('open');
      }
      // aria-expanded 与 title 跟着状态走（摘要行常驻可见，不随展开消失）
      card.setAttribute('aria-expanded', opening ? 'true' : 'false');
      card.title = opening
        ? t('chat.toolCollapse')
        : t('chat.toolExpandMore', { n: Number(card.dataset.nfToolFoldTotal || 0) });
    } else {
      body.classList.toggle('open');
      card.setAttribute('aria-expanded', body.classList.contains('open') ? 'true' : 'false');
    }
  });
}

// === Scroll helpers ===
//
// ── A-branch convergence (fpo-scroll, 2026-09-11) ────────────────────────
// Single source of truth for every "is the viewport still at the bottom?"
// decision in the chat / agent-stream family. Before this, four ad-hoc
// thresholds (40 / 60 / 80 / 100 px) were spread over main.js, utils.js,
// chat.js, turnGroup.js, cardRegistry.js and both agent popups — and two
// bypasses (chat.js renderInjectedBubble, main.js's second-pass timeout)
// yanked the viewport to the bottom regardless of where the user was
// reading. The whole family now reads NEAR_BOTTOM_PX / isNearBottom().

/**
 * NEAR_BOTTOM_PX — unified near-bottom follow threshold (200px, ~3 single-line
 * message rows, well below scrollPill's SHOW_AFTER_PX = 320).
 *
 * Semantics: distance-to-bottom below this = "near the bottom" → new messages,
 * streaming deltas, turn collapse, and composer height changes keep the viewport
 * pinned so the newest message footer stays completely visible above the bottom
 * floating chrome. Above this threshold the user is reading earlier history:
 * nothing scrolls under them unless they explicitly send a new message.
 */
export const NEAR_BOTTOM_PX = 200;

/** Distance (px) between the viewport bottom and the content bottom. */
export function scrollBottomDistance(el) {
  if (!el) return Infinity;
  return el.scrollHeight - el.scrollTop - el.clientHeight;
}

/** The single near-bottom judgement (within NEAR_BOTTOM_PX of the bottom). */
export function isNearBottom(el) {
  return scrollBottomDistance(el) < NEAR_BOTTOM_PX;
}

/**
 * Refresh the follow-intent latch (`view.stream.scrollSnapped`) from live
 * geometry. This is the scroll-listener hook for every view — the latch is a
 * *follow intent* snapshot, so it must only be written where the geometry is
 * authoritative (a real scroll event, or an explicit programmatic jump to the
 * bottom). See the A-branch path table for the staleness analysis.
 *
 * B4 (2026-10-04): ONE geometry probe per scroll event. The judgement computed
 * here doubles as `syncScrollPill`'s input whenever the latch element is the
 * same element the pill measures (`view.dom.chat` — true for the primary
 * window and both popups, which all pass their chat container). The pill sync
 * only re-probes when it is called with no judgement of its own (mutation
 * observer / post-write call sites), where the geometry really may have moved.
 *
 * 🔴 Registration discipline: this is the view's ONLY scroll listener. Call
 * sites must not add a second scroll listener that also calls it — that would
 * put two probes back on every scroll event (the B4 defect).
 */
export function pauseScrollFollow(view) {
  if (!view || !view.stream) return;
  view.stream.userPausedFollow = true;
  view.stream.scrollSnapped = false;
}

export function resumeScrollFollow(view) {
  if (!view || !view.stream) return;
  view.stream.userPausedFollow = false;
  view.stream.scrollSnapped = true;
}

export function updateScrollSnapped(view, el) {
  if (!view || !view.stream || !el) return;
  const atBottom = isNearBottom(el);
  view.stream.scrollSnapped = view.stream.userPausedFollow ? false : atBottom;
  syncScrollPill(view, el === view.dom?.chat ? atBottom : undefined);
}

/**
 * The single follow decision used by every content-append site:
 * follow intent (the latch, captured before the DOM grew) OR live geometry.
 * Yields immediately to explicit user scroll-up (`userPausedFollow`) even while
 * still inside NEAR_BOTTOM_PX.
 */
export function shouldFollowBottom(view, el) {
  if (!view || !view.stream || !el) return false;
  if (view.stream.userPausedFollow === true) return false;
  return view.stream.scrollSnapped === true || isNearBottom(el);
}

/**
 * Pin `chat` to the bottom when `force` is true (user-initiated send) or
 * `shouldFollowBottom(view, chat)` holds, and re-pin on the next animation
 * frame so async layout shifts (footer badge mount, composer height reset,
 * padding-bottom reserve update) never leave the newest footer clipped.
 */
export function pinChatToBottom(view, chat, { force = false } = {}) {
  if (!chat) return;
  const follow = force || shouldFollowBottom(view, chat);
  if (!follow) {
    if (view) syncScrollPill(view);
    return;
  }
  if (force && view && view.stream) {
    resumeScrollFollow(view);
  }
  chat.scrollTop = chat.scrollHeight;
  if (view && typeof view.motionEnabled === 'function' && !view.motionEnabled()) {
    syncScrollPill(view);
    return;
  }
  requestAnimationFrame(() => {
    if ((force && (!view || !view.stream)) || shouldFollowBottom(view, chat)) {
      chat.scrollTop = chat.scrollHeight;
    }
    if (view) syncScrollPill(view);
  });
}

export function smartScroll() {
  const view = state.getActiveView ? state.getActiveView() : null;
  if (!view) return;
  const chat = view.dom.chat;
  // UI-G (author 2026-10-03 19:59): a subagent / flow popup window is a static
  // display — it does not schedule scroll frames. One synchronous write instead
  // of an animation frame: same final scroll position (克制 ≠ 破功), no rAF on
  // that window. This is the single choke point every auto-scroll goes through
  // (chat.js alone calls it 23 times), so no call site needs its own check.
  if (typeof view.motionEnabled === 'function' && !view.motionEnabled()) {
    if (shouldFollowBottom(view, chat)) chat.scrollTop = chat.scrollHeight;
    syncScrollPill(view);
    return;
  }
  requestAnimationFrame(() => {
    if (shouldFollowBottom(view, chat)) chat.scrollTop = chat.scrollHeight;
    syncScrollPill(view);
  });
}

// ── "↓ N new messages" pill ─────────────────────────────────────────────
// Row-level counter of what arrived since the user left the bottom. Only
// REAL new messages count — thinking blocks, tool cards, system rows and
// sub-agent process rows are excluded (2026-09-13 口径; the criterion lives
// in countsAsRealMessage below). State is PER VIEW
// (view.stream.scrollPill), never a global singleton: the primary window
// and every agent popup keep their own count, element and observer.

/** view -> pill record. The WeakMap is the canonical home so a session
 *  switch (resetStream replaces view.stream) cannot orphan the DOM node. */
const _pillRecords = new WeakMap();

/** B4 (2026-10-04): the element a view's pill geometry is measured against —
 *  the same element `initScrollFollow` attaches to. Held here because
 *  `initScrollFollow` may run AFTER `updateScrollSnapped` (main.js attaches the
 *  window's scroll listener above its `initScrollFollow` call), so the pill
 *  itself cannot know the element at decision time. WeakMap ⇒ no leak. */
const _viewChats = new WeakMap();

function viewChat(view) {
  if (!view) return null;
  const el = _viewChats.get(view) || view.dom?.chat || null;
  if (el && !_viewChats.has(view)) _viewChats.set(view, el);
  return el;
}

function pillRecord(view) {
  let rec = _pillRecords.get(view);
  if (!rec) {
    rec = { el: null, pill: null, count: 0, unreadRows: new Set(), recentRows: new Set(), unreadTrack: { seenAbove: false }, persistOnOpen: false, atBottom: true, obs: null, userScrolled: false, pruneAt: 0 };
    _pillRecords.set(view, rec);
  }
  // Mirror onto the view's own stream state (per-view, as specified).
  if (view.stream && view.stream.scrollPill !== rec) view.stream.scrollPill = rec;
  return rec;
}

/** Where the pill lives: #main for the primary window (position:relative,
 *  hosts #chat + the absolutely positioned #input-area), the modal for an
 *  agent popup (its chat container's closest .flow-agent-modal). */
function pillHost(view) {
  const chat = view && view.dom && view.dom.chat;
  if (!chat) return null;
  const modal = chat.closest ? chat.closest('.flow-agent-modal') : null;
  if (modal) return modal;
  const main = document.getElementById('main');
  if (main && main.contains(chat)) return main;
  return null;
}

function ensureScrollPill(view) {
  const rec = pillRecord(view);
  if (rec.pill && rec.pill.el.isConnected) return rec.pill;
  const host = pillHost(view);
  if (!host) return null;
  const chat = viewChat(view) || view.dom.chat;
  // 胶囊单实现批（2026-11-06）：本体 = `js/scrollPill.js` 唯一工厂，与
  // 好友/群/设备会话窗（messages.js）、搜索回跳（searchReturnPill.js）同一枚
  // `.scroll-new-pill`（同一形态声明 css/chat.css）。本文件只保留 view 级**状态**
  // （count 计数 / 贴底 latch），几何与显隐口径全在组件里 —— 改一处四处同时改。
  rec.pill = createScrollPill({
    host,
    scrollEl: chat,
    // 底部参照件：主窗 = #input-area（多行输入会长高，组件每次落位现算）；
    // agent 弹窗 = 其 footer 条。
    anchor: () => (host.classList.contains('flow-agent-modal')
      ? host.querySelector('.flow-agent-footer')
      : document.getElementById('input-area')),
    // unreadjump 批（作者 2026-12-05 17:18）：「N 条未读」这一档的点击从「回到底部」
    // 改成「跳到**最上面**那条未读」。无未读档的行为逐字不变（仍是回到底部）；
    // 计数来源也不变（`rec.count` / `rec.unreadRows`，见 syncScrollPill）。
    attrs: { 'data-nf-unread-jump': 'main' },
    labelFor: ({ count }) => (count >= 1
      ? t('chat.unreadJump', { n: count })
      : t('chat.backToBottom')),
    onActivate: () => {
      if (rec.pill.count() >= 1 && jumpToFirstUnreadRow(view)) return;
      rec.pill.scrollToBottom();   // 无可定位目标或处于「回到底部」档 ⇒ 回底
    },
    onReturn: () => {
      rec.count = 0;
      rec.unreadRows.clear();
      if (rec.recentRows) rec.recentRows.clear();
      rec.unreadTrack.seenAbove = false;
      rec.persistOnOpen = false;
      resumeScrollFollow(view);
    },
  });
  rec.el = rec.pill.el;
  return rec.pill;
}

/** Park the pill just above whatever sits at the bottom of the view.
 *  单实现批：落位公式只在组件里（`scrollPill.park`，视口矩形反算，手机层收编窗
 *  与桌面窗同一式）——本文件不再保留第二份 offset 算术。 */
function positionScrollPill(view, el) {
  const rec = pillRecord(view);
  if (rec.pill) rec.pill.refresh();
}

/** Re-park a visible pill (called by main.js's #input-area ResizeObserver so a
 *  growing multi-line input can never be covered by the pill). */
export function refreshScrollPill(view) {
  const rec = view ? _pillRecords.get(view) : null;
  if (rec && rec.pill) rec.pill.refresh();
}

// ── "real new message" criterion (2026-09-13 口径裁定) ───────────────────
// Author 2026-09-12 20:36 (verbatim): 「新消息提醒的数字统计，目前应该是把思考
// 过程，工具都算了，只统计真的新消息。也就是没被自动收起的那些消息。」 The pill
// is the only user-visible counter that swallowed process noise: one turn
// (thinking + 5 tool calls + final reply) read as 9.
//
// COUNTED — what the author actually receives as a message:
//   .row.user is excluded: it was sent by this session.
//   .row.ai   (assistant visible reply)      W1
//   .row.card-content (card deliverable)     D4
//   .row.error (failed-turn terminal)        D5
//   .row.user + .bubble.injected is excluded under the user-role policy.
//
// NOT COUNTED — process noise / system traffic:
//   .thinking-row  思考过程                   W2
//   .tool          tool calls AND tool results (same class)  W2
//   .system        system rows                D5
//   .notice        system bubbles + compaction status cards
//                  (chat.js renderSystemBubble / buildCompactCardRow) —
//                  the same 系统提醒 family as .system, see D5
//   .agent-row     sub-agent process rows     D3
//   .bg-task-row   background-task receipts — excluded ONLY when the marker
//                  is present; no render-side marker is added for this (D6)
//
// D7: the judgement is STATIC (class-based, evaluated at append time) — the
// count never falls back when a turn later collapses, so the number stays
// monotonic (I-5). D9: the existing "row taller than the viewport" guard in
// initScrollFollow is untouched.
//
// The `.thinking-row` / `.tool` half restates the canonical tuck set from
// `turnGroup.js#isTuckableRow` (`.row.tool` + `.row.ai.thinking-row`, the
// "被自动收起" predicate). It is restated here rather than imported because
// (a) that symbol is module-private to turnGroup.js and (b) importing
// turnGroup.js from utils.js would close a new
// `utils.js → turnGroup.js → chat.js → utils.js` ESM cycle in a module that
// 29 files import (chat.js pulls `NEAR_BOTTOM_PX` out of here). Keep the two
// sets in sync if the tuck set ever changes.
export function countsAsRealMessage(row) {
  if (!row || !row.classList || !row.classList.contains('row')) return false;
  if (row.dataset && row.dataset.nfVirtualHistory === '1') return false;
  if (row.classList.contains('user')) return false;
  if (row.classList.contains('thinking-row')) return false;
  if (row.classList.contains('tool')) return false;
  if (row.classList.contains('system')) return false;
  if (row.classList.contains('notice')) return false;
  if (row.classList.contains('agent-row')) return false;
  if (row.classList.contains('bg-task-row')) return false;
  if (row.querySelector && row.querySelector('.bg-task-row')) return false;
  return true;
}

/** Recompute pill visibility + count from live geometry for one view.
 *
 *  `atBottom`, when passed, is a judgement already made this frame against the
 *  view's own chat element (see updateScrollSnapped) — reuse it instead of
 *  probing the geometry a second time. B4: at most one probe per scroll event.
 *  Callers that have no judgement of their own (mutation observer, post-write
 *  re-sync) omit it and pay the probe. */
export function syncScrollPill(view, atBottom) {
  if (!view || !view.dom || !view.dom.chat) return;
  const rec = pillRecord(view);
  const pill = ensureScrollPill(view);
  if (!pill) return;
  const chat = viewChat(view) || view.dom.chat;
  if (atBottom === undefined) atBottom = isNearBottom(chat);
  rec.atBottom = atBottom;
  if (atBottom && (!rec.persistOnOpen || rec.userScrolled)) {
    rec.count = 0;
    rec.unreadRows.clear();
    rec.unreadTrack.seenAbove = false;
    rec.persistOnOpen = false;
  }
  const liveUnread = [];
  for (const r of rec.unreadRows) {
    if (r && r.isConnected) liveUnread.push(r);
    else rec.unreadRows.delete(r);
  }
  rec.count = liveUnread.length;
  const displayCount = (liveUnread.length > 0 && !areRowsCompletelyVisible(chat, liveUnread))
    ? liveUnread.length
    : 0;
  pill.sync({ count: displayCount, atBottom, persistAtBottom: rec.persistOnOpen });
}

/** Pill click 腿已上抬组件（`scrollPill.js` 的 `scrollToBottom`：平滑贴底 +
 *  计数清零 + 尊重 reduced-motion）——本文件不再留第二份点击实现。 */

// ── 「N 条未读 → 点一次直达最早未读顶部」────────────────────────────────────

/** 主会话/Bot/临时会话/agent 弹窗：跳到最早那条未读行顶部并立即清空未读态。 */
function jumpToFirstUnreadRow(view) {
  const rec = pillRecord(view);
  const chat = viewChat(view);
  if (!chat) return false;
  /** @type {HTMLElement|null} */
  let row = null;
  for (const r of rec.unreadRows) { if (r && r.isConnected) { row = r; break; } }
  if (!row) return false;
  if (!jumpToRow(chat, row)) return false;
  flashArrival(row);
  // 点一次直达最早未读顶部即完成：立即清空未读行集并同步胶囊，绝不逐条往下步进。
  rec.unreadRows.clear();
  if (rec.recentRows) rec.recentRows.clear();
  rec.count = 0;
  rec.unreadTrack.seenAbove = false;
  rec.persistOnOpen = false;
  rec.userScrolled = false;
  rec.pruneAt = chat.scrollTop;
  syncScrollPill(view);
  return true;
}

/** 消费腿：用户已经看到（或全部完整落在有效可视区内）⇒ 清空并收起跳转胶囊。 */
function pruneMainUnread(view, chat) {
  const rec = pillRecord(view);
  if (!chat || !rec.unreadRows || !rec.unreadRows.size) return 0;
  /** @type {HTMLElement|null} */
  let first = null;
  const liveList = [];
  for (const r of rec.unreadRows) {
    if (r && r.isConnected) {
      if (!first) first = r;
      liveList.push(r);
    } else {
      rec.unreadRows.delete(r);
    }
  }
  if (!first) {
    const had = rec.count > 0;
    if (rec.recentRows) rec.recentRows.clear();
    rec.count = 0;
    rec.unreadTrack.seenAbove = false;
    rec.persistOnOpen = false;
    return had ? 1 : 0;
  }
  if (areRowsCompletelyVisible(chat, liveList) || hasReachedEarliestTop(chat, first, rec.unreadTrack)) {
    const n = rec.unreadRows.size || rec.count;
    rec.unreadRows.clear();
    if (rec.recentRows) rec.recentRows.clear();
    rec.count = 0;
    rec.unreadTrack.seenAbove = false;
    rec.persistOnOpen = false;
    return n || 1;
  }
  return 0;
}

let _pendingMainUnread = null;

/** 切换进入 Bot / 临时会话前记录未读条数（在 clearBotUnread 之前调用）。 */
export function captureMainUnreadOnOpen(sessionId, count) {
  const n = Math.max(0, Math.floor(Number(count) || 0));
  if (!sessionId || n < 1) { _pendingMainUnread = null; return; }
  _pendingMainUnread = { sessionId: String(sessionId), count: n };
}

/** 历史重放落底后，按开窗前未读条数种入主窗未读锚点（仅当未读消息不能在有效可视区内完整展示时展示）。 */
export function seedMainUnreadOnOpen(view, sessionId) {
  if (!_pendingMainUnread || !sessionId || _pendingMainUnread.sessionId !== String(sessionId)) return 0;
  const chat = viewChat(view);
  if (!chat) return 0;
  const n = _pendingMainUnread.count;
  _pendingMainUnread = null;
  const realRows = [...chat.querySelectorAll('.row')].filter(countsAsRealMessage);
  if (realRows.length < 1) return 0;
  const pick = realRows.slice(Math.max(0, realRows.length - n));
  const first = pick[0];
  if (!first) return 0;
  const rec = pillRecord(view);
  rec.unreadRows.clear();
  if (rec.recentRows) rec.recentRows.clear();
  rec.unreadTrack.seenAbove = false;
  if (areRowsCompletelyVisible(chat, pick)) return 0;
  for (const r of pick) rec.unreadRows.add(r);
  rec.count = rec.unreadRows.size;
  rec.persistOnOpen = rec.count >= 1;
  rec.userScrolled = false;
  syncScrollPill(view, true);
  return rec.count;
}

/**
 * Attach the per-view scroll-follow machinery: row-level MutationObserver +
 * the view's ONE scroll listener. Idempotent. Call once per view (primary at
 * startup, popups when their ChatView is created).
 *
 * 🔴 B4 (2026-10-04) — this is the ONLY place a scroll listener is attached for
 * a view. The listener refreshes the follow-intent latch and drives the ↓ N
 * pill from the judgement it already made, i.e. ONE geometry probe per scroll
 * event for both. Before the fix each view had TWO listeners (this one probing
 * for the pill + the call site's own probing for the latch) while the decision
 * sites ran three times per event — 6 forced layout reads per wheel step, the
 * measured B4 defect (`scrollHeightWidth` 360 / 60 steps vs the ≤120 criterion).
 *
 * `opts.onScroll` is the call site's pagination gate (main.js / bgAgentPopup.js
 * scroll-up → older page), run on the same event after the follow update. It is
 * registered with the view's one listener; a later call without it cannot add a
 * second listener (guarded by `rec.obs`).
 */
export function initScrollFollow(view, opts = {}) {
  const chat = view && view.dom && view.dom.chat;
  if (!chat) return;
  const rec = pillRecord(view);
  if (rec.obs) return;
  _viewChats.set(view, chat);
  rec.atBottom = isNearBottom(chat);
  if (!rec.recentRows) rec.recentRows = new Set();
  const recentRows = rec.recentRows;
  let subSyncRaf = 0;
  const promoteOverflowingRecent = () => {
    if (!recentRows.size || isNearBottom(chat)) return;
    const vis = getEffectiveVisibleRect(chat);
    if (!vis) return;
    for (const r of recentRows) {
      if (!r || !r.isConnected) { recentRows.delete(r); continue; }
      const b = r.getBoundingClientRect();
      if (b.bottom > vis.bottom + 2 && !rec.unreadRows.has(r)) {
        rec.unreadRows.add(r);
      }
    }
  };
  const scheduleSubSync = () => {
    if (subSyncRaf) return;
    subSyncRaf = requestAnimationFrame(() => {
      subSyncRaf = 0;
      if (!chat.isConnected) return;
      promoteOverflowingRecent();
      if (rec.unreadRows.size > 0) syncScrollPill(view);
    });
  };
  rec.obs = new MutationObserver((mutations) => {
    const arrived = [];
    const candidateRows = [];
    let hasSubtreeChange = false;
    let hasRemovedUnread = false;
    for (const m of mutations) {
      if (m.target !== chat || m.type !== 'childList') {
        const el = m.target instanceof Element ? m.target : m.target?.parentElement;
        if (el && el.closest('.history-page, .history-loader, .history-end')) continue;
        hasSubtreeChange = true;
        continue;
      }
      for (const n of m.removedNodes) {
        recentRows.delete(n);
        if (!n.isConnected && rec.unreadRows.delete(n)) {
          rec.count = Math.max(0, rec.count - 1);
          hasRemovedUnread = true;
        }
      }
      // Only rows appended at the END are new messages. `previousSibling` is
      // null for `chat.prepend(...)` (scroll-up pagination loading OLDER
      // messages) — those rows sit above the reading position and must never
      // count as "new".
      if (m.previousSibling === null) continue;
      for (const n of m.addedNodes) {
        if (!(n instanceof HTMLElement) || !n.classList.contains('row')) continue;
        // Only REAL new messages count: thinking blocks, tool calls/results,
        // system rows, sub-agent rows and marked background-task receipts are
        // process noise the turn strips anyway (countsAsRealMessage above).
        if (!countsAsRealMessage(n)) continue;
        candidateRows.push(n);
        recentRows.add(n);
        if (recentRows.size > 20) {
          const oldest = recentRows.values().next().value;
          if (oldest) recentRows.delete(oldest);
        }
        if (n.isConnected && rec.atBottom === false && !rec.unreadRows.has(n)) {
          rec.unreadRows.add(n);
          arrived.push({ role: 'ai' });
        }
      }
    }
    if (arrived.length === 0 && candidateRows.length === 0 && !hasRemovedUnread) {
      if (hasSubtreeChange && (rec.unreadRows.size > 0 || recentRows.size > 0)) scheduleSubSync();
      return;
    }
    // Rows that arrive while the user is away from the bottom are the only
    // ones that count ("since leaving the bottom"). `rec.atBottom` is the
    // pre-append snapshot: scroll events and the post-append rAF below keep
    // it current, so a big card appended *while pinned* is not counted.
    rec.count = countUnread(rec.count, arrived, rec.atBottom);
    syncScrollPill(view);
    // After this frame's own auto-scroll (scheduled at the append site) has
    // run, re-read the geometry: a landing at the bottom clears the count,
    // while a new row whose bottom still overflows the effective visible area
    // (e.g. arrived in the 0..NEAR_BOTTOM_PX gap without auto-scroll) is tracked.
    requestAnimationFrame(() => {
      if (candidateRows.length && !isNearBottom(chat)) {
        const vis = getEffectiveVisibleRect(chat);
        if (vis) {
          for (const n of candidateRows) {
            if (!n.isConnected || rec.unreadRows.has(n)) continue;
            const r = n.getBoundingClientRect();
            if (r.bottom > vis.bottom + 2) rec.unreadRows.add(n);
          }
        }
      }
      syncScrollPill(view);
    });
  });
  rec.obs.observe(chat, { childList: true, subtree: true, characterData: true });
  if (typeof ResizeObserver === 'function' && !rec.resizeObs) {
    let resizeRaf = 0;
    const onBoxResize = () => {
      if (resizeRaf) return;
      resizeRaf = requestAnimationFrame(() => {
        resizeRaf = 0;
        if (!chat.isConnected) return;
        syncScrollPill(view);
        if (rec.pill) rec.pill.refresh();
      });
    };
    rec.resizeObs = new ResizeObserver(onBoxResize);
    rec.resizeObs.observe(chat);
    if (chat.id === 'chat') {
      const inputArea = document.getElementById('input-area');
      if (inputArea) rec.resizeObs.observe(inputArea);
    }
    window.addEventListener('resize', onBoxResize, { passive: true });
  }
  // unreadjump 批：用户动作判据的唯一来源（滚轮/触屏/拖动/键盘落在**这条流上**）。
  // 为什么需要它：消费腿（滚过即已读）只该由「用户真的在读」推进；程序化滚动
  // （进场钉底 / 跟随到底 / 本机发送）不算 —— 否则 `rec.unreadRows` 会在用户
  // 还没看到的时候就少条。
  // 用户上滑意图最高优先：滚轮上滑 / 触控下滑（内容上移）/ 键盘上翻 / 拖动滚动条
  // 上移时，立即置 userPausedFollow=true 并清除 scrollSnapped，绝不被下一帧流式
  // 输出拉回底部；仅当用户主动滚回底部或点击回底按钮/发新消息时恢复跟随。
  let lastTouchY = null;
  let lastUserDownAt = 0;
  chat.addEventListener('wheel', (e) => {
    rec.userScrolled = true;
    if (e.deltaY < 0) {
      pauseScrollFollow(view);
      syncScrollPill(view);
    } else if (e.deltaY > 0) {
      lastUserDownAt = Date.now();
      if (view.stream && view.stream.userPausedFollow && scrollBottomDistance(chat) <= 4) {
        resumeScrollFollow(view);
        syncScrollPill(view, true);
      }
    }
  }, { passive: true });
  chat.addEventListener('touchstart', (e) => {
    rec.userScrolled = true;
    lastTouchY = e.touches && e.touches.length ? e.touches[0].clientY : null;
  }, { passive: true });
  chat.addEventListener('touchmove', (e) => {
    rec.userScrolled = true;
    const y = e.touches && e.touches.length ? e.touches[0].clientY : null;
    if (y !== null && lastTouchY !== null) {
      const dy = y - lastTouchY;
      if (dy > 2) {
        pauseScrollFollow(view);
        syncScrollPill(view);
      } else if (dy < -2) {
        lastUserDownAt = Date.now();
      }
    }
    if (y !== null) lastTouchY = y;
  }, { passive: true });
  chat.addEventListener('pointerdown', () => {
    rec.userScrolled = true;
    lastUserDownAt = Date.now();
  }, { passive: true });
  chat.addEventListener('keydown', (e) => {
    rec.userScrolled = true;
    if (e.key === 'ArrowUp' || e.key === 'PageUp' || e.key === 'Home' || (e.key === ' ' && e.shiftKey)) {
      pauseScrollFollow(view);
      syncScrollPill(view);
    } else if (e.key === 'ArrowDown' || e.key === 'PageDown' || e.key === 'End' || e.key === ' ') {
      lastUserDownAt = Date.now();
    }
  }, { passive: true });
  // The view's ONE scroll listener (B4). Latch + pill share this probe; the
  // caller's pagination gate rides the same event.
  let lastScrollTop = chat.scrollTop;
  chat.addEventListener('scroll', () => {
    const curTop = chat.scrollTop;
    const dist = scrollBottomDistance(chat);
    if (curTop < lastScrollTop - 1) {
      recentRows.clear();
      if (dist > 4) {
        pauseScrollFollow(view);
      }
    } else if (curTop > lastScrollTop + 1 && view.stream && view.stream.userPausedFollow
      && (dist <= 20 || (dist < NEAR_BOTTOM_PX && Date.now() - lastUserDownAt < 1500))) {
      resumeScrollFollow(view);
    }
    lastScrollTop = curTop;
    updateScrollSnapped(view, chat);
    // 消费腿（读几何在 pruneMainUnread 内是一整批纯读；按滚动增量节流）。
    if (rec.userScrolled && !isNearBottom(chat)
      && Math.abs(chat.scrollTop - rec.pruneAt) >= PRUNE_STEP_PX) {
      rec.pruneAt = chat.scrollTop;
      if (pruneMainUnread(view, chat)) syncScrollPill(view, false);
    }
    if (typeof opts.onScroll === 'function') opts.onScroll();
  }, { passive: true });
  syncScrollPill(view);
}

// === Syntax highlighting for code (highlight.js) ===
const EXT_TO_LANG = {
  js:'javascript',jsx:'javascript',ts:'typescript',tsx:'typescript',mjs:'javascript',cjs:'javascript',
  py:'python',rb:'ruby',rs:'rust',go:'go',java:'java',scala:'scala',kt:'kotlin',kts:'kotlin',
  swift:'swift',c:'c',h:'c',cpp:'cpp',hpp:'cpp',cc:'cpp',cxx:'cpp',
  cs:'csharp',fs:'fsharp',php:'php',pl:'perl',pm:'perl',
  html:'html',htm:'html',xhtml:'html',css:'css',scss:'scss',less:'less',
  xml:'xml',svg:'xml',json:'json',yaml:'yaml',yml:'yaml',toml:'ini',ini:'ini',
  sql:'sql',sh:'bash',bash:'bash',zsh:'bash',fish:'bash',
  md:'markdown',tex:'latex',sty:'latex',cls:'latex',
  vue:'vue',svelte:'svelte',dart:'dart',lua:'lua',r:'r',
  gradle:'groovy',groovy:'groovy',dockerfile:'dockerfile',Dockerfile:'dockerfile',
  makefile:'makefile',mk:'makefile',cmake:'cmake',
  erl:'erlang',hrl:'erlang',ex:'elixir',exs:'elixir',
  clj:'clojure',cljs:'clojure',edn:'clojure',
  proto:'protobuf',graphql:'graphql',gql:'graphql',
  diff:'diff',patch:'diff'
};

export function detectLangFromLabel(label) {
  if (!label) return null;
  // Try to extract file extension from Read label: "Read(file.ext)" or "(/path/to/file.ext)"
  const extMatch = label.match(/\.([a-zA-Z0-9]+)(?:\s|\)|,|$)/);
  if (extMatch) {
    const ext = extMatch[1].toLowerCase();
    return EXT_TO_LANG[ext] || null;
  }
  // Try to extract from file path in second line: '  ("/path/to/file.ext")'
  const pathMatch = label.match(/\/([^/]+\.[a-zA-Z0-9]+)"/);
  if (pathMatch) {
    const ext = pathMatch[1].split('.').pop().toLowerCase();
    return EXT_TO_LANG[ext] || null;
  }
  return null;
}

export function highlightCode(code, label) {
  if (!code || typeof hljs === 'undefined') return null;
  if (code.length < 10) return null;
  // Strip Read tool line number prefixes ("1\t", " 42\t") before passing to hljs
  const clean = code.replace(/^[ \t]*\d+\t/gm, '');
  if (clean.length < 10) return null;
  const lang = detectLangFromLabel(label || '');
  try {
    let result;
    if (lang) {
      if (hljs.getLanguage(lang)) {
        result = hljs.highlight(clean, { language: lang, ignoreIllegals: true });
      } else {
        result = hljs.highlightAuto(clean);
      }
    } else {
      result = hljs.highlightAuto(clean);
    }
    if (result && result.value) {
      return '<pre class="tool-body-pre hljs"><code class="hljs language-' + (result.language || '') + '">' + result.value + '</code></pre>';
    }
  } catch(e) {
    // Fall through to plain text
  }
  return null;
}

/**
 * Render tool content with appropriate highlighting.
 * Returns HTML string for the body, or null if no special rendering applies.
 * Priority: diff > syntax highlight (any tool) > null (plain text)
 */
export function renderHighlightedContent(content, label) {
  if (!content) return null;
  const diffHtml = formatDiff(content);
  if (diffHtml) return diffHtml;
  const hlHtml = highlightCode(content, label);
  if (hlHtml) return hlHtml;
  return null;
}

// === Code copy button handler ===
// ask-code-copy 修（2026-12-01，作者 18:56 反馈「canvas ask 代码块复制按钮点不动
// 复制不了」）三拼：
// ① 真根因（红相位六~十跑铁证）= ask 面板 stopPropagation——askDialog.js wire()
//    在 panel（buildAskDialogShell 整壳 ask-dock，覆盖全部气泡）上拦 click/
//    pointerdown 冒泡 ⇒ 下方 document 冒泡相委托收不到事件 ⇒ window.copyCode 从未
//    执行、无反馈、剪贴板不变——与安全上下文无关，8/8 格复现。修 = 委托改捕获相
//    （见下）：捕获自 document 下行，先于面板的冒泡拦截。
// ② copyCode 单源改 clipboard.js copyToClipboard：安全上下文仍 navigator.clipboard，
//    非安全上下文自动回退 textarea+execCommand('copy')——修次要加重因素（局域网
//    http 下 navigator.clipboard 缺失的同步 TypeError）。
// ③ 失败反馈接 markCopyFailed（R4 作者裁定「要提示但🔴不用 toast」——本批 brief 原文
//    写 toast，与在库裁定冲突，按在库裁定走并在批次报告明写偏离）；彻底失败保留
//    老语义就地选中文本，用户仍可 Ctrl+C。成功反馈节奏不变（chat.copied + .copied 2s）。
const _blockCopyTimers = new WeakMap();

function _flashBlockCopySuccess(btn) {
  const span = btn.querySelector('span');
  if (!span) return;
  if (!btn.dataset.nfOrigLabel) {
    btn.dataset.nfOrigLabel = span.textContent || t('chat.copy');
  }
  const orig = btn.dataset.nfOrigLabel;
  const prevTimer = _blockCopyTimers.get(btn);
  if (prevTimer) clearTimeout(prevTimer);
  span.textContent = t('chat.copied');
  btn.classList.add('copied');
  const timer = setTimeout(() => {
    span.textContent = orig;
    btn.classList.remove('copied');
    _blockCopyTimers.delete(btn);
  }, 2000);
  _blockCopyTimers.set(btn, timer);
}

function _selectElementContents(el) {
  if (!el) return;
  const range = document.createRange();
  range.selectNodeContents(el);
  const sel = window.getSelection();
  if (!sel) return;
  sel.removeAllRanges();
  sel.addRange(range);
}

function _extractTableCellParts(node, parts) {
  if (!node) return;
  if (node.nodeType === 3) {
    parts.push(node.nodeValue || '');
    return;
  }
  if (node.nodeType !== 1) return;
  const el = /** @type {Element} */ (node);
  if (el.classList && el.classList.contains('code-copy-btn')) return;
  if (el.tagName === 'BR') {
    parts.push('\n');
    return;
  }
  for (let i = 0; i < el.childNodes.length; i += 1) {
    _extractTableCellParts(el.childNodes[i], parts);
  }
}

function _escapeHtmlText(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function _cellToMarkdown(cell) {
  /** @type {string[]} */
  const parts = [];
  _extractTableCellParts(cell, parts);
  const clean = parts.join('').replace(/[\r\n\s]+/g, ' ').trim();
  return clean.replace(/\|/g, '\\|');
}

function _cellToCleanHtml(cell) {
  /** @type {string[]} */
  const parts = [];
  _extractTableCellParts(cell, parts);
  const lines = parts
    .join('')
    .split(/\r\n|\r|\n/)
    .map((line) => line.replace(/\s+/g, ' ').trim())
    .filter((line, idx, arr) => line.length > 0 || (arr.length > 1 && idx > 0 && idx < arr.length - 1));
  if (!lines.length) return '';
  return lines.map(_escapeHtmlText).join('<br>');
}

function _getTableAlignMarker(cell) {
  if (!cell) return '---';
  const raw = ((cell instanceof HTMLElement ? cell.style.textAlign : '') || cell.getAttribute('align') || '')
    .trim()
    .toLowerCase();
  if (raw === 'center') return ':---:';
  if (raw === 'right') return '---:';
  if (raw === 'left') return ':---';
  return '---';
}

/**
 * 从 DOM `<table>` 提取干净的 GFM Markdown 表格与干净 HTML 表格字符串。
 * @param {HTMLTableElement | null | undefined} table
 * @returns {{ mdTable: string, htmlTable: string } | null}
 */
export function extractTableClipboardData(table) {
  if (!table) return null;
  /** @type {HTMLTableRowElement[]} */
  const headRows = table.tHead ? Array.from(table.tHead.rows) : [];
  /** @type {HTMLTableRowElement[]} */
  const bodyRows = [];
  if (table.tBodies && table.tBodies.length) {
    for (const tb of Array.from(table.tBodies)) {
      bodyRows.push(...Array.from(tb.rows));
    }
  }
  if (table.tFoot) {
    bodyRows.push(...Array.from(table.tFoot.rows));
  }
  if (!headRows.length && !bodyRows.length && table.rows && table.rows.length) {
    const all = Array.from(table.rows);
    headRows.push(all[0]);
    bodyRows.push(...all.slice(1));
  }
  if (!headRows.length && !bodyRows.length) return null;

  const headerRow = headRows.length ? headRows[0] : bodyRows.shift();
  if (!headerRow) return null;
  const extraHeadRows = headRows.length > 1 ? headRows.slice(1) : [];
  const dataRows = [...extraHeadRows, ...bodyRows];

  const headerCells = Array.from(headerRow.cells);
  const colCount = Math.max(
    1,
    headerCells.length,
    ...dataRows.map((r) => r.cells.length)
  );

  const padRow = (cells, fn) => {
    const out = [];
    for (let i = 0; i < colCount; i += 1) {
      out.push(i < cells.length ? fn(cells[i]) : '');
    }
    return out;
  };

  const mdHeader = padRow(headerCells, _cellToMarkdown);
  const mdAlign = [];
  for (let i = 0; i < colCount; i += 1) {
    mdAlign.push(_getTableAlignMarker(headerCells[i]));
  }
  const mdDataRows = dataRows.map((r) => padRow(Array.from(r.cells), _cellToMarkdown));
  const formatMdRow = (cols) => '| ' + cols.join(' | ') + ' |';
  const mdTable = [
    formatMdRow(mdHeader),
    formatMdRow(mdAlign),
    ...mdDataRows.map(formatMdRow),
  ].join('\n');

  const htmlHeadCells = padRow(headerCells, _cellToCleanHtml)
    .map((c) => '<th>' + c + '</th>')
    .join('');
  const htmlBodyRows = dataRows
    .map((r) => {
      const tds = padRow(Array.from(r.cells), _cellToCleanHtml)
        .map((c) => '<td>' + c + '</td>')
        .join('');
      return '<tr>' + tds + '</tr>';
    })
    .join('');
  const htmlTable = '<table><thead><tr>' + htmlHeadCells + '</tr></thead><tbody>' + htmlBodyRows + '</tbody></table>';

  return { mdTable, htmlTable };
}

window.copyCode = function(btn) {
  const wrap = btn.closest('.code-block-wrap');
  const pre = wrap && wrap.querySelector('pre');
  const code = pre ? pre.textContent : '';
  if (!code) return;
  copyToClipboard(code).then((ok) => {
    if (!ok) {
      console.error('[chat] Code copy failed: clipboard API 与 execCommand 回退均未成功');
      markCopyFailed(btn); // R4：失败可见兜底（与 createMsgCopyButton 同源；🔴 不用 toast）
      _selectElementContents(pre);
      return;
    }
    _flashBlockCopySuccess(btn);
  });
};

window.copyTable = function(btn) {
  const block = btn.closest('.md-table-block');
  const table = /** @type {HTMLTableElement | null} */ (block && block.querySelector('.md-table-wrap > table'));
  const data = extractTableClipboardData(table);
  if (!data || !data.mdTable) return;
  const inCanvas = Boolean(btn.closest('.canvas-tab-pane, #canvas-panel, .mf-cv-host, .mf-canvas-page'));
  const writePromise = inCanvas
    ? copyToClipboard(data.mdTable)
    : copyRichToClipboard(data.mdTable, data.htmlTable);
  writePromise.then((ok) => {
    if (!ok) {
      console.error('[chat] Table copy failed: clipboard API 与 execCommand 回退均未成功');
      if (inCanvas) {
        import('./canvasNotify.js').then(({ ensureHost, publish }) => {
          ensureHost();
          publish({
            kind: 'table-copy-error',
            tone: 'error',
            slot: 'bottom',
            title: t('chat.copyFailed') || '复制失败',
            autoHideMs: 4000,
          });
        }).catch(() => {});
      } else {
        markCopyFailed(btn);
      }
      return;
    }
    _flashBlockCopySuccess(btn);
    if (inCanvas) {
      import('./canvasNotify.js').then(({ ensureHost, publish }) => {
        ensureHost();
        publish({
          kind: 'table-copy-ok',
          tone: 'success',
          slot: 'bottom',
          title: t('chat.copied') || '已复制',
          autoHideMs: 2500,
        });
      }).catch(() => {});
    }
  });
};

// document 级委托改【捕获相】（ask-code-copy 修 ①）：气泡所在面板普遍 stopPropagation
// 拦冒泡（askDialog.js wire() 的 panel 拦截即一例）。捕获相自 document 下行、先于一
// 切冒泡拦截；closest 闸仅认 .code-block-wrap 与 .md-table-block 内的 .code-copy-btn，
// 行为面零扩散。（bgTaskOutputPopup 等自带直连监听的面不受影响，多点一次为幂等重写。）
document.addEventListener('click', (event) => {
  const button = event.target instanceof Element && event.target.closest('.code-copy-btn');
  if (!(button instanceof HTMLElement)) return;
  const host = button.closest('.code-block-wrap, .md-table-block');
  if (!host) return;
  if (host.classList.contains('code-block-wrap')) window.copyCode(button);
  else if (host.classList.contains('md-table-block')) window.copyTable(button);
}, true);

// === Message copy button factory ===
// Creates a hover-revealed copy button for chat messages (user & AI).
// `text` is the raw text to copy (plain text for user, markdown for AI).
// Only one copy button shows the "copied" checkmark at a time - clicking a
// new one immediately clears the previous, so the checkmark always reflects
// the most recently copied content.
const COPY_SVG = '<svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="9" width="13" height="13" rx="2" ry="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>';
const CHECK_SVG = '<svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"/></svg>';

let _activeCopyBtn = null;
let _activeCopyTimeout = null;

/** R4（作者裁定 = 要提示）：复制失败**就地**兜底 —— 按钮转错误色 + 一行
 *  `aria-live` 文案（2s 自清）。三面共用一份实现（主对话 `createMsgCopyButton`
 *  的 catch 分支、好友面 messages.js 的 catch 分支都调它）。
 *  🔴 不用 toast（toast 属既有 UI 裁定面，本批边界外）；文案来自 i18n
 *  `chat.copyFailed`（禁硬编码中文）。幂等：同一按钮失败态未清前不叠加第二行。 */
export function markCopyFailed(btn) {
  if (!btn || btn.dataset.nfCopyFailed === '1') return;
  btn.dataset.nfCopyFailed = '1';
  btn.classList.add('copy-failed');
  const host = btn.parentElement;
  if (!host) return;
  const live = document.createElement('span');
  live.className = 'copy-failed-live';
  live.setAttribute('role', 'status');
  live.setAttribute('aria-live', 'polite');
  // ui-status-redesign（盘点 #43 / S6）：词前 circle-x 红图标 + 中性词。
  live.innerHTML = statusIcon('circle-x', 10, 'st-err') + t('chat.copyFailed');
  host.appendChild(live);
  setTimeout(() => {
    live.remove();
    btn.classList.remove('copy-failed');
    btn.dataset.nfCopyFailed = '0';
  }, 2000);
}

export function createMsgCopyButton(text) {
  const btn = document.createElement('button');
  btn.className = 'msg-copy';
  btn.title = t('chat.copy');
  btn.innerHTML = COPY_SVG;
  btn.onclick = async (e) => {
    e.stopPropagation();
    // Clear any previously active copy button so only one shows checkmark
    if (_activeCopyBtn && _activeCopyBtn !== btn) {
      _activeCopyBtn.innerHTML = COPY_SVG;
      _activeCopyBtn.classList.remove('copied');
    }
    clearTimeout(_activeCopyTimeout);
    try {
      const row = btn.closest('#chat > .row.ai');
      const filtered = row && document.documentElement.classList.contains('nf-hide-main-non-report');
      await navigator.clipboard.writeText(filtered ? (extractOutputInner(text) || '').trim() : text);
      btn.innerHTML = CHECK_SVG;
      btn.classList.add('copied');
      _activeCopyBtn = btn;
      _activeCopyTimeout = setTimeout(() => {
        btn.innerHTML = COPY_SVG;
        btn.classList.remove('copied');
        _activeCopyBtn = null;
        _activeCopyTimeout = null;
      }, 1500);
    } catch (err) {
      console.error('[chat] Copy failed:', err);
      markCopyFailed(btn);   // R4：失败可见兜底（原为「UI 零变化」）
    }
  };
  return btn;
}


/** Check whether a session/agent ID belongs to a background sub-agent
 *  (Delegate sub-agent: "delegate-<agent>-<uuid8>"; SubTask worker:
 *  "subtask-<uuid8>"; Project node: "node-<uuid8>"; Project dispatcher:
 *  "dispatcher-<uuid8>" - backend naming protocol). Single point of truth so
 *  future prefixes only need one change. Used for bg-agent popup routing.
 *  #28 可观测接线: node-/dispatcher- 会话进 subagent 面板（Processing 状态 +
 *  工具调用过程, 与 Delegate/SubTask 同一可观测性标准）。 */
export function isBgAgentId(id) {
  return typeof id === 'string' && (
    id.startsWith('delegate-') || id.startsWith('subtask-') ||
    id.startsWith('subagent-') || id.startsWith('workflow-') ||
    id.startsWith('node-') || id.startsWith('dispatcher-') ||
    // external-executors 批 #1225：外部 CLI delegate 会话（external-<exec>-<id>）。
    id.startsWith('external-')
  );
}

/** Mid-segment truncation for tool labels (2026-09-03 footer toolline fix):
 *  keep head + '…' + tail within `max` chars. Labels are `Tool(param)` — the
 *  head carries the tool name + param lead, the tail carries the filename /
 *  verb end of the param; both ends identify the call, the middle (long
 *  directory prefixes, URL queries) is the expendable part. Pure string
 *  function — no DOM, safe to assert in node. */
export function truncateMiddle(str, max = 96, tailKeep = 24) {
  const s = String(str ?? '');
  if (s.length <= max) return s;
  const headLen = max - tailKeep - 1; // 1 = the '…' itself
  if (headLen < 1) return s.slice(0, max);
  return s.slice(0, headLen) + '…' + (tailKeep > 0 ? s.slice(-tailKeep) : '');
}

// ── Shared minute-grid ticker (perf-481 A5: stagger / coalesce the cheap polls) ──
//
// WHY a shared ticker instead of one `setInterval(60_000)` per module: several
// independent cheap refreshes (project list fallback, task-panel relative
// timestamps) each owned their own 1-minute interval. Their phases were set at
// module load, so they drift apart and the page emits a burst of unrelated
// requests at arbitrary instants. Two modules on the same nominal period should
// share ONE timer, and that timer should sit on the wall-clock minute boundary
// so a refresh aligns with the user-visible "minute" instead of an arbitrary
// offset from page load.
//
// The ticker is LATE-ARMED: it schedules a self-correcting `setTimeout` to the
// next minute boundary, runs the subscribers once, then re-arms. That keeps the
// timer phase stable across the drift a plain `setInterval` accumulates.
//
// Visibility: a page that is not visible must do ZERO work — the timer stops
// (not just short-circuits) while `hidden` and re-arms on `visibilitychange`,
// so a backgrounded tab holds no pending timer and issues no requests.
//
// The subscriber set is the single source of truth for "who refreshes on the
// minute"; no module may create a second 1-minute polling timer.
/** @type {Set<() => void>} */
const minuteTickSubscribers = new Set();
let minuteTickTimer = null;

/** True while the shared minute ticker is armed (test/observability face). */
export function minuteTickerArmed() {
  return minuteTickTimer !== null;
}

function minuteTickDelay(now = Date.now()) {
  const ms = 60_000 - (now % 60_000);
  // 0-length delay would busy-spin exactly on the boundary; nudge by 1ms.
  return ms === 60_000 ? 1 : ms;
}

function armMinuteTick() {
  if (typeof document !== 'undefined' && document.hidden) {
    // Background ⇒ hold NO pending timer at all (a short-circuit inside the
    // callback would still wake the page once per minute).
    if (minuteTickTimer !== null) {
      clearTimeout(minuteTickTimer);
      minuteTickTimer = null;
    }
    return;
  }
  if (minuteTickTimer !== null) return;
  minuteTickTimer = setTimeout(() => {
    minuteTickTimer = null;
    // Re-arm FIRST so a throwing subscriber can never stop the cadence.
    armMinuteTick();
    for (const cb of [...minuteTickSubscribers]) {
      try { cb(); } catch { /* one subscriber must not break the others */ }
    }
  }, minuteTickDelay());
}

function onVisibilityForMinuteTick() {
  if (typeof document !== 'undefined' && !document.hidden) {
    armMinuteTick();
    // A tab waking up should not wait for the next boundary to catch up.
    for (const cb of [...minuteTickSubscribers]) {
      try { cb(); } catch { /* one subscriber must not break the others */ }
    }
  } else {
    armMinuteTick(); // hidden ⇒ drops the pending timer
  }
}

/**
 * Subscribe to the shared minute-grid tick (runs once per wall-clock minute,
 * only while the document is visible).
 * @param {() => void} cb
 * @returns {() => void} unsubscribe
 */
export function onMinuteTick(cb) {
  if (typeof cb !== 'function') return () => {};
  const first = minuteTickSubscribers.size === 0;
  minuteTickSubscribers.add(cb);
  if (first) {
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', onVisibilityForMinuteTick);
    }
    armMinuteTick();
  }
  return () => {
    minuteTickSubscribers.delete(cb);
    if (minuteTickSubscribers.size === 0 && minuteTickTimer !== null) {
      clearTimeout(minuteTickTimer);
      minuteTickTimer = null;
      if (typeof document !== 'undefined') {
        document.removeEventListener('visibilitychange', onVisibilityForMinuteTick);
      }
    }
  };
}

if (typeof window !== 'undefined') {
  const win = /** @type {Window & { __nfMdWarmed?: boolean }} */ (window);
  if (!win.__nfMdWarmed) {
    win.__nfMdWarmed = true;
    let warmTries = 0;
    const scheduleWarm = (fn, ms) => {
      const t = /** @type {any} */ (setTimeout(fn, ms));
      if (t && typeof t.unref === 'function') t.unref();
    };
    const warmMd = () => {
      try {
        if (typeof marked !== 'undefined') {
          renderMarkdownWithMath('### 预热 ok\n\n- 要点 **b** `c`\n\n```js\nfunction f(x) { return x; }\n```', true, { report: false });
        } else if (++warmTries < 100) {
          scheduleWarm(warmMd, 50);
        }
      } catch (_) {}
    };
    scheduleWarm(warmMd, 20);
  }
}
