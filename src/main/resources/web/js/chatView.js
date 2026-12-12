import { renderProviderFailureStatus } from './providerFailureStatus.js';
// chatView.js — Session-scoped chat view instance.
//
// Each window that displays a chat session holds one ChatView instance.
// The view owns its DOM references, streaming state, input state, and
// pagination — so handlers route by sessionId to the right view instead
// of relying on a global singleton + temporary swap.
//
// activeView is set once by ws.js before dispatching handlers (no save/
// restore). Rendering functions in chat.js read activeView to know which
// window's DOM + stream state to target. This is NOT the old swap
// mechanism — state lives on the view object, never copied to globals.

import state from './state.js';
import { cleanupCardIframes } from './cardRegistry.js';
// quote-message 一期：引用条随视图生命周期（切会话 = saveDraft/restoreDraft 往返，
// chat-message ref 在 pendingAttachments 里随草稿同存同取；strip 显隐在此单点同步）。
import { renderQuoteStrip } from './msgQuote.js';
// 程序化写值唯一入口（输入框显示缺陷批 2026-11-21，见 js/input/composer.js ⑥）。
import { setComposerText } from './input/autosize.js';

// ── Active view (set by ws.js before handler dispatch) ──────────────────
// Module-level mutable binding. ES module imports are live: when
// setActiveView changes this, all importers see the new value.
export let activeView = null;

export function setActiveView(v) { activeView = v; }

// P2-4 cycle cut: utils.js and cardRegistry.js read the active view through
// this state.js accessor instead of statically importing this module.
state.getActiveView = () => activeView;

// ── User-gesture view resolution (author 2026-12-12 batch · 主根因) ────────────
//
// `activeView` is ws.js's DISPATCH-TIME global: it is rewritten from each frame's
// sessionId and only restored inside the three popup-interceptor branches. A frame
// of ANOTHER session (or of a session with no ChatView) therefore leaves it null /
// pointing elsewhere for as long as that traffic keeps arriving — and every user
// gesture handler that read it went dead: 引用按钮/右键引用 silently returned
// false (msgQuote.startQuote), 附件引用 fell into the empty-view arm
// (attachments.appendRefToActiveView), 插件卡注入 threw on `null.sessionId`
// (input.injectUserMessage), 牌窗本地腿 judged the wrong session
// (chat.msgTokenChip.lookupLocal).
//
// This is the ONE resolution口径 those handlers must use. It never reads the
// dispatch-time global first: DOM ownership (the chat container the gesture
// actually happened in) → the session the user is looking at (state.activeSessionId)
// → the visible primary window. `activeView` survives only as the last resort so
// that no existing caller can newly receive null.
/**
 * @param {Node|null} [anchorEl] element the user acted on (row / chip / attPreview host)
 * @param {string} [preferredSessionId] session identity carried by the payload
 *   (e.g. a quote descriptor's `sessionId`) — used when the gesture has no DOM anchor
 * @returns {object|null} the ChatView that owns the gesture
 */
export function viewForUserAction(anchorEl, preferredSessionId) {
  const anchor = anchorEl instanceof Node ? anchorEl : null;
  if (anchor) {
    for (const view of Object.values(chatViews)) {
      const host = view && view.dom && view.dom.chat;
      if (host && host.contains(anchor)) return view;
    }
  }
  const sid = preferredSessionId || state.activeSessionId;
  if (sid) {
    const bound = findViewBySessionId(sid);
    if (bound) return bound;
  }
  const primary = chatViews.primary;
  if (primary && primary.mounted) return primary;
  return activeView || null;
}

// Same cycle-cut accessor as getActiveView (see state.js comment): leaf modules
// with no chatView.js import edge (msgQuote.js / chat/msgTokenChip.js) resolve
// the gesture view through state.
state.viewForUserAction = viewForUserAction;

// ── Motion scope: the ONE window-role decision (UI-G, author 2026-10-03) ───
//
// Author ruling 19:59: 「只需要主Nebula有流式输出，气泡动画等效果，subagent窗口
// 要尽量克制，节省资源。」 Every motion switch in the render layer reads THIS
// predicate — no per-call-site special-casing. A view that renders a subagent /
// flow popup is built with its own id ('bgagent-…', 'flow-…', 'search-float'),
// only the main Nebula conversation is 'primary'.
//
// The switch has exactly TWO application points, both driven by this one
// predicate (nothing else may special-case a window role):
//
//   1. RENDER-TIME (CSS): a non-primary view's chat container gets the
//      `nf-static` class in the constructor below. ONE CSS rule
//      (chat.css `.nf-static, .nf-static *`) then zeroes every `animation`
//      and every `transition` inside that container — no per-element
//      handling, no per-feature opt-out list.
//   2. EVENT-TIME (JS): modules that would arm a timer / rAF read
//      `view.motionEnabled()` before arming it. Consumers:
//        · workline.js    — dots live-seconds setInterval, exit setTimeout,
//                           enter-late hold, terminal roll.
//        · popArtifacts.js — the expand/collapse height transition's timer.
//      `view.motionEnabled()` is a method (not a free function import) so the
//      leaf modules stay leaves: workline.js imports i18n + utils only, and
//      popArtifacts.js reaches it through the existing `state.getActiveView`
//      accessor — neither gains a chatView.js import edge.
export function isMainWindow(view) {
  return !!view && view.id === 'primary';
}

// ── ChatView class ──────────────────────────────────────────────────────

export class ChatView {
  /**
   * @param {string} id  — 'primary' (future: additional view IDs for multi-instance)
   * @param {object} dom — pre-resolved DOM refs for this window's chat subtree
   */
  constructor(id, dom) {
    this.id = id;
    this.dom = dom;
    this.sessionId = null;
    this.mounted = true;

    // ── Visibility gating ──
    // The primary view is always visible. Popup views (flow / bg-agent) start
    // hidden: while visible === false, ws.js dispatches their streaming events
    // with view=null so chat.js skips DOM rendering entirely (global state
    // buffers in state.js still accumulate — nothing is lost).
    this.visible = true;
    // Set when events were skipped while hidden. openStepPopup checks this to
    // force a full history refresh instead of showing stale/partial DOM.
    this.dirtyWhileHidden = false;

    // ── Streaming state ──
    this.stream = {
      aiText: '',
      currentAiBubble: null,
      thinkingText: '',
      currentThinkingBubble: null,
      currentAskBubble: null,
      askAnswerText: '',
      askMode: false,
      agentBubbles: {},
      activeAgentId: null,
      // activeSubAgents moved to state.sessionBgAgents (global, keyed by sessionId)
      // so agentDone events are processed even when the session isn't displayed.
      scrollSnapped: true,
      userPausedFollow: false,
      toolStreamText: '',
      toolStreamToolName: '',
    };

    // ── Input state ──
    this.pendingAttachments = [];
    this.inputDrafts = {};      // sessionId -> { text, attachments, skillMode }
    // @deprecated ⑤-A4（作者裁定 2026-09-12）：IME 组字态现由 imeGuard.js 的
    // 元素级判定承担（`el.dataset.imeComposing`，写入点唯一 = bindImeGuard）。
    // 本字段保留一版不删（本批未穷尽潜在读者面），新代码勿再读写。
    this.composing = false;

    // ── Skill mode ──
    this.skillMode = false;
    this.skillModeName = '';
    this.skillModeDesc = '';
    this.skillModeArgHint = '';

    // ── Compact mode ──
    this.compactMode = false;

    // ── Slash autocomplete ──
    this.slashMatches = [];
    this.slashSelectedIndex = -1;

    // ── Input history navigation (per-view) ──
    this.historyIndex = -1;
    this.historyDraft = '';
    /** Attachment objects the history recall added to `pendingAttachments` (replaced on the next recall). */
    this.historyRecalledAtts = [];
    /** Bumped on every recall so a slow payload read never lands on a newer position. */
    this.historyRecallTicket = 0;

    // ── Voice recognition ──
    this.recognition = null;

    // ── Pagination ──
    this.pagination = {
      offset: 0,
      total: 0,
      hasMore: false,
      loading: false,
      pendingInitialLoad: false,
    };

    // ── Send lock (prevents rapid double-send within a single view) ──
    this.isSending = false;

    // ── Motion role (UI-G 2026-10-03) ──
    // The single window-role switch every render module reads through
    // `view.motionEnabled()` (see isMainWindow above). Subagent / flow popup
    // views render static: no CSS animation, no periodic timers, no rAF loops.
    // Bound once so it can be passed around unbound.
    this.motionEnabled = () => isMainWindow(this);
    // Application point 1 (CSS): mark the non-primary container `nf-static`
    // ONCE, here, so the single chat.css rule kills every animation and every
    // transition inside it — the popup keeps its static content (克制 ≠ 破功)
    // but runs none of the main window's motion. Done at construction rather
    // than per-render so no render path can forget it.
    if (!isMainWindow(this) && this.dom && this.dom.chat) {
      this.dom.chat.classList.add('nf-static');
    }
  }

  /** Reset streaming state — called when switching to a different session. */
  resetStream() {
    this.stream = {
      aiText: '',
      currentAiBubble: null,
      thinkingText: '',
      currentThinkingBubble: null,
      currentAskBubble: null,
      askAnswerText: '',
      askMode: false,
      agentBubbles: {},
      activeAgentId: null,
      scrollSnapped: true,
      userPausedFollow: false,
      toolStreamText: '',
      toolStreamToolName: '',
    };
  }

  /** Reset pagination state — called when loading a new session's history. */
  resetPagination() {
    if (this.pagination?.activeRequestTimer) {
      clearTimeout(this.pagination.activeRequestTimer);
    }
    if (this.pagination?.retryTimer) {
      clearTimeout(this.pagination.retryTimer);
    }
    this._paginationGen = (this._paginationGen || 0) + 1;
    this.pagination = {
      offset: 0,
      total: 0,
      hasMore: false,
      loading: false,
      pendingInitialLoad: true,
      pendingReconcile: false,
      viewGen: this._paginationGen,
      activeRequestId: null,
      activeRequestCursor: null,
      activeRequestTimer: null,
      retryTimer: null,
      retryCount: 0,
      windowVersion: null,
      trimVersion: null,
    };
  }

  /** Reset input mode state (skill mode, ask mode, compact mode). */
  resetInputModes() {
    this.skillMode = false;
    this.skillModeName = '';
    this.skillModeDesc = '';
    this.skillModeArgHint = '';
    this.compactMode = false;
    this.stream.askMode = false;
    // Reset DOM state — paddingLeft and indicator visibility from a previous
    // session's ask/skill/compact mode must not persist into the new session.
    if (this.dom.input) {
      this.dom.input.style.paddingLeft = '';
    }
    const askEl = document.getElementById('ask-indicator');
    const skillEl = document.getElementById('skill-indicator');
    const compactEl = document.getElementById('compact-indicator');
    if (askEl) askEl.classList.remove('show');
    if (skillEl) skillEl.classList.remove('show');
    if (compactEl) compactEl.classList.remove('show');
  }

  /** Reset all view state for a fresh session load. */
  resetAll() {
    this.resetStream();
    this.resetPagination();
    this.resetInputModes();
    this.pendingAttachments = [];
    this.slashMatches = [];
    this.slashSelectedIndex = -1;
    this.historyIndex = -1;
    this.historyDraft = '';
    this.historyRecalledAtts = [];
    this.historyRecallTicket += 1;
  }

  /** Switch this view to display a different session. */
  setSession(sessionId) {
    if (this.sessionId === sessionId) return;
    // Save current input draft for the session we're leaving
    if (this.sessionId) {
      this.saveDraft(this.sessionId);
    }
    this.sessionId = sessionId;
    this.resetAll();
    // Clear chat area — release card iframe observers/browsing contexts first
    if (this.dom.chat) {
      cleanupCardIframes(this.dom.chat);
      /* 液体玻璃 v2 批：手机端页标题入流层 .g2-chat-head（chatChrome.js 自 #header
         迁入的头像/会话名/记忆钮）随内容流留在首位 —— innerHTML='' 会连它一起销毁
         （agentProfile 的槽位节点只建一次，不重建），改为保留该层的定向清空。
         桌面无此节点 ⇒ 分支等价原 innerHTML=''（零行为差）。 */
      const head = this.dom.chat.querySelector(':scope > .g2-chat-head');
      if (head) {
        for (const node of [...this.dom.chat.childNodes]) {
          if (node !== head) this.dom.chat.removeChild(node);
        }
      } else {
        this.dom.chat.innerHTML = '';
      }
    }
    // Clear queue bar — will be re-rendered by the event listener in input.js
    if (this.dom.queueBar) {
      this.dom.queueBar.innerHTML = '';
      this.dom.queueBar.classList.remove('visible');
    }
    // Restore draft for the new session
    this.restoreDraft(sessionId);
    renderProviderFailureStatus(this, state.freezeDigest, (id, title) =>
      import('./bgAgentPopup.js').then(module => module.openStepPopup(id, '', title)));
    // Notify queue bar to re-render for the new session
    window.dispatchEvent(new CustomEvent('queuebar-refresh', { detail: { sessionId } }));
  }

  // ── Draft management ──────────────────────────────────────────────────

  saveDraft(sessionId) {
    if (!sessionId || !this.dom.input) return;
    const text = this.dom.input.value;
    const attachments = this.pendingAttachments;
    const skillMode = this.skillMode ? {
      name: this.skillModeName,
      desc: this.skillModeDesc,
      argHint: this.skillModeArgHint,
    } : null;
    if (text || attachments.length > 0 || skillMode) {
      this.inputDrafts[sessionId] = {
        text,
        attachments: JSON.parse(JSON.stringify(attachments)),
        skillMode,
      };
    } else {
      delete this.inputDrafts[sessionId];
    }
  }

  restoreDraft(sessionId) {
    if (!this.dom.input) return;
    const draft = this.inputDrafts[sessionId];
    // 程序化回填走唯一入口（输入框显示缺陷批 2026-11-21）：改前这里只写
    // `value` + `style.height='auto'` —— 塌陷后没有任何调用点再量高 ⇒ 多行草稿
    // 装进 1 行高的框（20 行草稿实测可见 7–8%），且光标落末尾而 scrollTop 留在
    // 旧值 ⇒ 用户看到「中间一段、没有完全显示」。入口把 写值/量高/锚定 一次做完。
    setComposerText(this.dom.input, draft ? (draft.text || '') : '');
    if (draft) {
      this.pendingAttachments = Array.isArray(draft.attachments) ? JSON.parse(JSON.stringify(draft.attachments)) : [];
    } else {
      this.pendingAttachments = [];
    }
    // Render attachment preview for restored image/file attachments
    if (this.dom.attPreview) {
      this.dom.attPreview.innerHTML = '';
      renderQuoteStrip({ attPreviewEl: this.dom.attPreview, attachments: this.pendingAttachments });
    }
  }
}

// ── Instance registry ───────────────────────────────────────────────────

/** Map of view id -> ChatView instance. */
export const chatViews = {};

/**
 * Find which ChatView is currently displaying the given session.
 * Returns the ChatView, or null if no view shows this session.
 */
export function findViewBySessionId(sessionId) {
  if (!sessionId) return null;
  for (const view of Object.values(chatViews)) {
    if (view.mounted && view.sessionId === sessionId) return view;
  }
  return null;
}

/**
 * Initialize the primary ChatView instance and register it.
 * Called from main.js after DOM is ready.
 *
 * The chatViews registry supports future multi-view expansion —
 * additional views can be registered via chatViews.<id> = new ChatView(...).
 */
export function initChatView(primaryDom) {
  chatViews.primary = new ChatView('primary', primaryDom);
}
