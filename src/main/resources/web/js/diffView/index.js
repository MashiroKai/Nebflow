// js/diffView/index.js — 手机端两个差异面的**共享组件单源**（作者裁定
// 2026-11-18「手机diff 按推荐」；选型报告
// .stand/docs/mobile-diff-view-survey__20261118_232537.md §三 主推）。
//
// 底座 = CodeMirror 6 + @codemirror/merge（随包分发，见
// scripts/build-vendor-codemirror-merge.mjs 与 package.json.vendorAssets）。
// 两个面（delegate diff = js/diffCanvas.js、canvas ask diff =
// js/askEditReview.js）都**调用本组件**，不各留一套渲染器 —— 硬不变式①。
//
// 组件回答报告的 D1–D9：
//   D1 折行开关（lineWrapping，偏好持久化；手机缺省开）
//   D2 行号（lineNumbers）
//   D3 词级差异（highlightChanges ⇒ .cm-changedText）
//   D6 逐块接受/拒绝按钮改壳到 ≥44px（mergeControls 自定义元素）
//   D7 正文/行高 token 化（≥13px / 1.5）
//   D8 未变段折叠（collapseUnchanged）+ VCS 元信息在解析期丢弃（unifiedDiff.js）
//   D9 视口虚拟化由编辑面承接（不再自研按帧分块）
//   D4（让位带）与 D5（对比度）由容器 token 与主题 token 承担，见
//      css/diffView.css `.nf-dv-band` / css/stand-tokens.css `--nf-dv-*`。
//
// ── 本批（作者令 2026-11-19「diff 的逐块接受和全部接受的 UI 要设计一下 然后 diff
//    要展示 canvas 适配以及多文件 diff 适配 只有 ask 是有逐块接受 正常只查看 diff」）
// ───────────────────────────────────────────────────────────────────────────
// ① 审阅动作区**唯一落点在本组件**（delegate 只读模式零控件 = 模式闸门）：
//      · 逐块接受/拒绝 = 每个差异块内的行内动作带（mergeControls，≥44px）；
//      · 全部接受/全部拒绝 = 工具条左端两颗同档钮（.nf-dv-accept-all / -reject-all）。
//    「全部接受」走**既有通道同一语义**（= 把逐块动作批量化）：onChunkAction
//    (null, 'accept')，消费面（askEditReview）据此发 askEditAccept **不带 hunkId**
//    —— 既有协议已把「无 hunkId」定义为全量，故零新帧/零新参数。
// ② 状态可见：动作发出即就地给该块落 data-chunk-state="accepted|rejected" 并挂
//    状态标签（已接受/已拒绝）；等待期（防双发）由 setWaiting(true) 整组禁用。
// ③ 多文件：一段差异文本含多文件段时按文件分节（文件列表 + 每节计数 + 单文件
//    折叠/单选），逐块动作归属到**当前节**的 hunk 表（不落到别的文件）。
//
// 调用契约：
//   await mountDiff(host, {
//     original, current,            // 单文件 review 面直给基线/现文
//     diffText,                     // read 面：统一差异文本（可含多文件段；丢 VCS 元信息）
//     files,                        // 多文件面：[{path, original, current, hunks, added, removed, changeType}]
//     mode: 'read' | 'review',
//     hunks,                        // review 面：可审块表 [{id, oldStart, oldCount, newStart, newCount}]
//     onChunkAction(hunkId, action) // review 面：'accept' | 'reject'；hunkId=null ⇒ 全量
//     wrap, waiting
//   }) -> { view, destroy(), setWrap(bool), getWrap(), setWaiting(bool), loadFile(i) }

import { loadCodeMirror } from './cmLoader.js';
import { diffTheme } from './theme.js';
import { parseUnifiedDiffFiles, unifiedDiffToDocs } from './unifiedDiff.js';
import { mountShell } from './shell.js';

export { unifiedDiffToDocs, parseUnifiedDiffFiles } from './unifiedDiff.js';
export { DIFF_VIEW_CHROME, chromeButton } from './shell.js';

const WRAP_PREF_KEY = 'nf_diff_wrap';

/** Wrap preference (persisted; default ON — 手机缺省折行，D1). */
export function getWrapPref() {
  try {
    const v = localStorage.getItem(WRAP_PREF_KEY);
    if (v === '0') return false;
    if (v === '1') return true;
  } catch { /* private mode */ }
  return true;
}
function setWrapPref(v) {
  try { localStorage.setItem(WRAP_PREF_KEY, v ? '1' : '0'); } catch { /* ignore */ }
}

/** pane → mount generation; a newer mount invalidates an in-flight async load. */
const mountGen = new WeakMap();

/** 顶部标题数据（canvas 头部 chrome 的**文本面**；本批 2026-11-19）——
 *  只有调用面显式给 `title` 才构建标题段：delegate 阅读面自带 `.fcv-headpill`
 *  （同一条 canvas chrome，见 diffView.css §文件头胶囊批），此处再出一颗就是
 *  同屏两处标题。取文口径 = 文件名（单文件；与 canvas 页签名同源 baseName 读法）
 *  /「N 个文件」（多文件）+ 增删计数 + 审阅状态（review 面「N 块待审」）。 */
function normalizeTitle(t) {
  if (t == null) return null;
  if (typeof t === 'string') return t ? { file: t, counts: '', status: '', path: '' } : null;
  if (typeof t !== 'object') return null;
  const out = {
    file: String(t.file ?? t.name ?? ''),
    counts: String(t.counts ?? ''),
    status: String(t.status ?? ''),
    path: String(t.path ?? ''),
  };
  if (!out.file && !out.counts && !out.status) return null;
  return out;
}

function tt(zh, en) {
  let lang = '';
  try { lang = localStorage.getItem('nebflow_locale') || localStorage.getItem('neblink_locale') || ''; } catch { /* ignore */ }
  if (!lang) lang = document.documentElement.lang || navigator.language || '';
  return /^zh/i.test(lang) ? zh : en;
}

/** Mount options → 文件节表（顺序即呈现顺序）。三类输入互斥优先：
 *  files[] > original/current（单文件 review）> diffText（read 面，可多文件段）。 */
function normalizeSections(opts) {
  if (Array.isArray(opts.files) && opts.files.length) {
    return opts.files.map((f, i) => {
      const o = f && typeof f === 'object' ? f : {};
      return {
        path: String(o.path ?? ''),
        original: String(o.original ?? ''),
        current: String(o.current ?? ''),
        hunks: Array.isArray(o.hunks) ? o.hunks : [],
        added: Number(o.added) || 0,
        removed: Number(o.removed) || 0,
        changeType: String(o.changeType || 'modified'),
        index: i,
      };
    });
  }
  if (opts.original != null || opts.current != null) {
    return [{
      path: String(opts.path ?? ''),
      original: String(opts.original ?? ''),
      current: String(opts.current ?? ''),
      hunks: Array.isArray(opts.hunks) ? opts.hunks : [],
      added: 0, removed: 0, changeType: 'modified', index: 0,
    }];
  }
  if (opts.diffText != null) {
    const parsed = parseUnifiedDiffFiles(opts.diffText);
    return parsed.files.map((f, i) => ({
      path: f.path, original: f.docs.original, current: f.docs.current,
      hunks: [], added: f.added, removed: f.removed, changeType: f.changeType, index: i,
    }));
  }
  return [];
}

/** Resolve which review hunk a chunk button belongs to, from its DOM anchor.
 *  The merge view renders one `.cm-deletedChunk` anchor per diff chunk; we map
 *  its document position to the chunk list, then to the hunk table by the
 *  current-side line number (fallback: document order index).
 *  `hunks` is the **active file section's** table — 多文件下逐块归属因此天然正确。 */
function resolveHunk(cm, view, btn, hunks) {
  const dom = btn.closest('.cm-deletedChunk') || btn.closest('.cm-changedLine');
  let idx = -1;
  if (dom) {
    let pos = -1;
    try { pos = view.posAtDOM(dom); } catch { pos = -1; }
    if (pos >= 0) {
      // getChunks(state) → { chunks, side } | null（@codemirror/merge 6.12）。
      const res = cm.getChunks(view.state);
      const chunks = (res && res.chunks) || [];
      let best = Infinity;
      chunks.forEach((c, i) => {
        const d = pos < c.fromB ? c.fromB - pos : (pos > c.toB ? pos - c.toB : 0);
        if (d < best) { best = d; idx = i; }
      });
      if (idx >= 0) {
        let lineNo = -1;
        try { lineNo = view.state.doc.lineAt(Math.min(pos, view.state.doc.length)).number - 1; } catch { lineNo = -1; }
        if (lineNo >= 0) {
          const byLine = hunks.findIndex((h) => Number(h.newStart) === lineNo);
          if (byLine >= 0) return hunks[byLine].id;
        }
      }
    }
  }
  if (idx >= 0 && idx < hunks.length) return hunks[idx].id;
  return hunks.length === 1 ? hunks[0].id : null;
}

/** Mount the shared diff component into `host`.
 *  @param {HTMLElement} host
 *  @param {object} opts
 *  @returns {Promise<{view:any, destroy:Function, setWrap:Function, getWrap:Function,
 *                     setWaiting:Function, loadFile:Function, sections:Array}>} */
export async function mountDiff(host, opts = {}) {
  const cm = await loadCodeMirror();
  const { EditorState, EditorView, Compartment, lineNumbers, unifiedMergeView } = cm;
  const gen = (mountGen.get(host) || 0) + 1;
  mountGen.set(host, gen);

  let sections = normalizeSections(opts);
  if (!sections.length) {
    sections = [{ path: '', original: '', current: '', hunks: [], added: 0, removed: 0, changeType: 'modified', index: 0 }];
  }
  const mode = opts.mode === 'review' ? 'review' : 'read';
  const onChunkAction = typeof opts.onChunkAction === 'function' ? opts.onChunkAction : null;
  const multi = sections.length > 1;
  // ── tab 外壳（canvas-diff-p0 批 2026-12-01）：文件页签内的「Diff 视角」面
  //    （chrome:'tab'，由 askEditReview 的文件页签视角控制器挂载）—— 顶部信息
  //    由外壳吸顶条（.nf-dv-subbar）承担（确认令：吸顶条只放文件信息 + ‹ i/N ›），
  //    故不建标题胶囊与流内全量动作带（动作钮 = 页签级 chrome 圆钮，消费面建）。
  const tabChrome = opts.chrome === 'tab';

  host.textContent = '';
  const root = document.createElement('div');
  root.className = 'nf-dv';
  root.setAttribute('data-mode', mode);
  // 动作带形态（作者令 2026-11-19 两形态对照）：'flow'（缺省/推荐）= 流内右对齐玻璃
  // 控制带（零 position，与悬浮控件零交叠，谁都不让位）；'floating'（备选）= 同一
  // DOM/同一几何族，改由**对照页本地样式**把它摆成 canvas 右下角悬浮控件族 —— 组件
  // 只落 `data-chrome` 接缝，生产样式表零新增定位选择器（不动定位棘轮台账）。
  root.setAttribute('data-chrome', opts.chrome === 'floating' ? 'floating' : 'flow');
  if (multi) root.setAttribute('data-multifile', '1');
  // ── 顶部标题（canvas 特质批 2026-11-19）：与 canvas 卡头胶囊同一 chrome
  //    （居中玻璃胶囊 / 同一 --ds-* 间距与 --glass-* 配色 token）。
  //    tab 外壳形态不建胶囊（信息归外壳吸顶条，见上方 tabChrome 注）。
  const titleInfo = normalizeTitle(opts.title);
  if (titleInfo && !tabChrome) {
    const head = document.createElement('div');
    head.className = 'nf-dv-head';
    const pill = document.createElement('div');
    pill.className = 'nf-dv-title';
    const fileEl = document.createElement('span');
    fileEl.className = 'nf-dv-title-file';
    fileEl.textContent = titleInfo.file;
    if (titleInfo.path) fileEl.title = titleInfo.path;
    pill.append(fileEl);
    if (titleInfo.counts) {
      const countsEl = document.createElement('span');
      countsEl.className = 'nf-dv-title-counts';
      countsEl.textContent = titleInfo.counts;
      pill.append(countsEl);
    }
    if (titleInfo.status) {
      const statusEl = document.createElement('span');
      statusEl.className = 'nf-dv-title-status';
      statusEl.textContent = titleInfo.status;
      pill.append(statusEl);
    }
    head.append(pill);
    root.append(head);
  }

  const toolbar = document.createElement('div');
  toolbar.className = 'nf-dv-toolbar';
  const wrapBtn = document.createElement('button');
  wrapBtn.type = 'button';
  wrapBtn.className = 'nf-dv-wrapbtn';

  // 动作钮工厂（review 专用；read 模式根本不建 —— DOM 里零残留）。
  // G10（keyboard-focus-audit 批 2026-11-21 作者令「补可见键位提示」）：快捷键的
  // **所有权**在 askEditReview.js（⌘↩ 接受 / ⌘⌫ 拒绝，作用域 = 审阅页签激活），
  // 本处只负责两件事：aria-keyshortcuts（读屏可发现）+ 右侧可见键位提示
  // （.nf-dv-keyhint）。两处都给双写（Meta 与 Control），与实际 handler 的
  // `metaKey || ctrlKey` 口径一致。
  const isMacPlatform = /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent);
  const mkAction = (kind, label, aria) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'nf-dv-allbtn nf-dv-actionbtn nf-dv-' + kind;
    b.setAttribute('data-chunk-action', kind === 'accept-all' ? 'accept' : 'reject');
    b.setAttribute('data-scope', 'all');
    b.setAttribute('aria-label', aria);
    b.setAttribute('aria-keyshortcuts', kind === 'accept-all'
      ? 'Meta+Enter Control+Enter' : 'Meta+Backspace Control+Backspace');
    b.textContent = label;
    return b;
  };
  // 工具区（折行开关）留在顶部工具条；**动作区已迁 canvas 右下角控件带**
  // （review 专用，DOM 末尾建 —— 见下方 allbar 段）。read 模式只有工具区 ⇒
  // 折行钮仍在右缘，与迁移批几何逐值一致（零回归）。
  const tools = document.createElement('div');
  tools.className = 'nf-dv-tools';
  tools.append(wrapBtn);
  toolbar.append(tools);

  const editorHost = document.createElement('div');
  editorHost.className = 'nf-dv-editor';
  root.append(toolbar);

  // 多文件：文件列表（每节一行，含路径/计数，≥44px 触控档）在编辑面之上。
  let filesEl = /** @type {HTMLDivElement|null} */ (null);
  if (multi) {
    filesEl = document.createElement('div');
    filesEl.className = 'nf-dv-files';
    filesEl.setAttribute('role', 'list');
    root.append(filesEl);
  }
  root.append(editorHost);

  // ── 审阅动作区（作者令 2026-11-19：「一次全部接受或者拒绝」= canvas 右下角控件）──
  //    复用 canvas 底部控件组惯例：玻璃胶囊组容器 + 成员钮（材质单源 = css/glass.css
  //    的「按钮组：一份实现、两个消费族」共享声明；几何/落位留本组件样式表）。
  //    read 模式根本不建这些节点 ⇒ DOM 零残留（模式闸门）。
  //    与既有 canvas 右下角控件（.ask-fab / .note-fab）的共存规则：本带是组件内
  //    **流内控制带**（零 position），占自己的布局行 ⇒ 与任何 canvas 悬浮控件零
  //    交叠（谁也不用让位）；且两个 diff 面都是无 absPath 的面板页签，
  //    ask/note 入口钮本就吃 .gate-off 可见性闸 ⇒ 同屏不会出现两颗「右下角钮」。
  //    tab 外壳形态不建（动作区 = 页签级 chrome 圆钮；DOM 零残留）。
  if (mode === 'review' && !tabChrome) {
    const actions = document.createElement('div');
    actions.className = 'nf-dv-allbar';
    const group = document.createElement('div');
    group.className = 'nf-dv-allgroup';
    group.append(
      mkAction('accept-all', tt('全部接受', 'Accept all'), tt('全部接受（保留全部改动）', 'Accept all (keep every change)')),
      mkAction('reject-all', tt('全部拒绝', 'Reject all'), tt('全部拒绝（回退全部改动）', 'Reject all (revert every change)')),
    );
    actions.append(group);
    // G10 可见键位提示：只作**说明**，不绑定动作（动作归 askEditReview.js）。
    // 文案随平台取键位符号；aria-hidden 让读屏只读按钮自己的 aria-keyshortcuts，
    // 同一条信息不被念两遍。
    const hint = document.createElement('span');
    hint.className = 'nf-dv-keyhint';
    hint.setAttribute('aria-hidden', 'true');
    hint.textContent = isMacPlatform
      ? tt('⌘↩ 全部接受 · ⌘⌫ 全部拒绝', '⌘↩ accept all · ⌘⌫ reject all')
      : tt('Ctrl+Enter 全部接受 · Ctrl+Backspace 全部拒绝', 'Ctrl+Enter accept all · Ctrl+Backspace reject all');
    actions.append(hint);
    root.append(actions);
  }
  host.append(root);

  const wrapComp = new Compartment();
  const mergeComp = new Compartment();
  let wrap = opts.wrap == null ? getWrapPref() : !!opts.wrap;

  const controls = mode === 'review'
    ? (name /*, cmHandler */) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'nf-dv-chunkbtn nf-dv-chunkbtn-' + name;
      b.setAttribute('data-chunk-action', name);
      b.setAttribute('data-scope', 'chunk');
      b.setAttribute('aria-label', name === 'accept'
        ? tt('接受本块（保留该改动）', 'Accept this block (keep the change)')
        : tt('拒绝本块（回退该改动）', 'Reject this block (revert the change)'));
      // 定稿 ②（2026-12-02 块尾幽灵行）：图标-only 单勾/单叉圆钮（手机桌面同形；
      // 与底带双勾 ✓✓/✗✗ 区分 —— 单勾 = 这一块）。回调协议不变
      //（mousedown 捕获 → resolveHunk → onChunkAction(hunkId, action)）。
      b.innerHTML = '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
        + (name === 'accept'
          ? '<polyline points="20 6 9 17 4 12"/>'
          : '<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/>')
        + '</svg>';
      return b;
    }
    : false;

  // `collapse`：null = 展开全部未变段（折叠带整面退役）；其余 = 折叠配置
  // （缺省 {margin:3,minSize:4}，与迁移批逐值一致）。长按折叠带「展开全文 /
  //  恢复折叠」用同一条工厂切换（M13）。
  const mkMerge = (s, collapse) => unifiedMergeView({
    original: s.original,
    mergeControls: controls,
    gutter: true,
    highlightChanges: true,
    syntaxHighlightDeletions: false,
    collapseUnchanged: collapse === null ? false : (collapse || { margin: 3, minSize: 4 }),
  });

  let activeIdx = 0;
  const view = new EditorView({
    parent: editorHost,
    state: EditorState.create({
      doc: sections[activeIdx].current,
      extensions: [
        lineNumbers(),
        mergeComp.of(mkMerge(sections[activeIdx])),
        EditorView.editable.of(false),
        EditorState.readOnly.of(true),
        wrapComp.of(wrap ? EditorView.lineWrapping : []),
        diffTheme(cm),
      ],
    }),
  });

  const syncWrapBtn = () => {
    wrapBtn.textContent = wrap ? tt('折行', 'Wrap') : tt('不折行', 'No wrap');
    wrapBtn.setAttribute('aria-pressed', wrap ? 'true' : 'false');
    wrapBtn.title = wrap ? tt('关闭自动折行', 'Disable line wrapping') : tt('开启自动折行', 'Enable line wrapping');
  };
  const setWrap = (v) => {
    wrap = !!v;
    view.dispatch({ effects: wrapComp.reconfigure(wrap ? EditorView.lineWrapping : []) });
    setWrapPref(wrap);
    syncWrapBtn();
  };
  syncWrapBtn();
  wrapBtn.addEventListener('click', () => setWrap(!wrap));

  // ── 多文件：文件列表 + 单选装载（单文件折叠 = 只展开被选中的那一节）──
  /** @type {HTMLButtonElement[]} */ const fileRows = [];
  const syncFileRows = () => {
    fileRows.forEach((row, i) => {
      const on = i === activeIdx;
      row.setAttribute('aria-expanded', on ? 'true' : 'false');
      if (on) row.setAttribute('data-active', '1'); else row.removeAttribute('data-active');
    });
  };
  const loadFile = (i) => {
    const idx = Math.min(Math.max(Number(i) || 0, 0), sections.length - 1);
    if (idx !== activeIdx) {
      activeIdx = idx;
      const s = sections[idx];
      view.dispatch({
        changes: { from: 0, to: view.state.doc.length, insert: s.current },
        effects: mergeComp.reconfigure(mkMerge(s)),
        selection: { anchor: 0 },
      });
      try { view.scrollDOM.scrollTop = 0; } catch { /* noop */ }
      syncFileRows();
    }
    return activeIdx;
  };
  if (multi && filesEl) {
    sections.forEach((s, i) => {
      const row = document.createElement('button');
      row.type = 'button';
      row.className = 'nf-dv-file';
      row.setAttribute('data-file-index', String(i));
      row.setAttribute('data-file-path', s.path);
      const pathEl = document.createElement('span');
      pathEl.className = 'nf-dv-filepath';
      pathEl.textContent = s.path || '(unknown)';
      pathEl.title = s.path;
      const counts = document.createElement('span');
      counts.className = 'nf-dv-filecounts';
      const add = document.createElement('span');
      add.className = 'nf-dv-fileadd';
      add.textContent = '+' + (s.added || 0);
      const del = document.createElement('span');
      del.className = 'nf-dv-filedel';
      del.textContent = '−' + (s.removed || 0);
      counts.append(add, document.createTextNode(' '), del);
      row.append(pathEl, counts);
      row.addEventListener('click', () => loadFile(i));
      fileRows.push(row);
      filesEl.append(row);
    });
    syncFileRows();
  }

  // ── 逐块动作：跳过 merge 自带的本地合并（ask 面的语义是「标记已审 / 回写回退」，
  //    走 WS，不是本地合并）。动作发出即就地落**可见状态**（已接受/已拒绝）。──
  const chunkElOf = (btn) => btn.closest('.cm-deletedChunk') || btn.closest('.cm-changedLine');
  const paintChunk = (chunkEl, action) => {
    if (!chunkEl) return;
    const state = action === 'reject' ? 'rejected' : 'accepted';
    chunkEl.setAttribute('data-chunk-state', state);
    const band = chunkEl.querySelector('.cm-chunkButtons') || chunkEl;
    let lbl = band.querySelector('.nf-dv-chunkstate');
    if (!lbl) {
      lbl = document.createElement('span');
      lbl.className = 'nf-dv-chunkstate';
      band.append(lbl);
    }
    lbl.textContent = state === 'accepted' ? tt('已接受', 'Accepted') : tt('已拒绝', 'Rejected');
  };
  const paintAll = (action) => {
    root.querySelectorAll('.cm-deletedChunk').forEach((el) => paintChunk(el, action));
  };

  const onMouseDown = (e) => {
    const el = /** @type {HTMLElement|null} */ (e.target instanceof Element ? e.target : null);
    const btn = el && el.closest('.nf-dv-chunkbtn');
    if (!btn) return;
    e.preventDefault();
    e.stopPropagation();
    const action = btn.getAttribute('data-chunk-action') === 'reject' ? 'reject' : 'accept';
    const hunkId = resolveHunk(cm, view, btn, sections[activeIdx].hunks);
    paintChunk(chunkElOf(btn), action);
    if (onChunkAction && hunkId) onChunkAction(hunkId, action);
  };
  editorHost.addEventListener('mousedown', onMouseDown, true);

  // 全量动作：**同一回调、同一语义**（hunkId=null ⇒ 消费面发「无 hunkId」全量帧）。
  const onAllClick = (e) => {
    const el = /** @type {HTMLElement|null} */ (e.target instanceof Element ? e.target : null);
    const hit = el && el.closest('.nf-dv-actionbtn');
    const btn = /** @type {HTMLButtonElement|null} */ (hit);
    if (!btn || btn.disabled) return;
    e.preventDefault();
    const action = btn.getAttribute('data-chunk-action') === 'reject' ? 'reject' : 'accept';
    paintAll(action);
    if (onChunkAction) onChunkAction(null, action);
  };
  root.addEventListener('click', onAllClick);

  // 等待面（防双发）：整组动作钮禁用；不动折行开关与文件切换（可继续观察）。
  const setWaiting = (w) => {
    const on = !!w;
    root.setAttribute('data-waiting', on ? '1' : '0');
    root.querySelectorAll('.nf-dv-chunkbtn, .nf-dv-actionbtn').forEach((el) => {
      /** @type {HTMLButtonElement} */ (el).disabled = on;
    });
  };
  setWaiting(opts.waiting);

  // ══ ReviewEngine 适配器 + 外壳层（canvas-diff-p0 批 2026-12-01）════════════
  // 契约见 shell.js 文件头。导航 = getChunks（vendor 全局导出）滚动定位 +
  // 600ms 聚焦高亮环；i/N 经 onChangeIndex 同步外壳吸顶条。负控接缝
  // （_navEnabled/_swipeEnabled/_foldLongpressEnabled）供定向负控置 false。
  const chunkList = () => {
    const res = cm.getChunks(view.state);
    return (res && res.chunks) || [];
  };
  let navIdx = 0;
  let navCount = chunkList().length;
  if (navIdx >= navCount) navIdx = navCount ? navCount - 1 : 0;
  let navCb = null;
  let ringTimer = 0;
  let navHoldUntil = 0;         // 程序性滚动后短窗：scroll 同步挂起（计数不与自身打架）
  const emitNav = () => { if (navCb) navCb(navIdx, navCount); };
  /** 落点块 DOM 加 600ms 聚焦高亮环（.nf-dv-chunk-focus，CSS 动画）。 */
  const focusRing = (el) => {
    if (!el) return;
    el.classList.remove('nf-dv-chunk-focus');
    // 强制重排让同块连续导航也能重放动画。
    void el.offsetWidth;
    el.classList.add('nf-dv-chunk-focus');
    clearTimeout(ringTimer);
    ringTimer = setTimeout(() => el.classList.remove('nf-dv-chunk-focus'), 620);
  };
  const goToChange = (i) => {
    const chunks = chunkList();
    if (!chunks.length) return;
    navIdx = ((Number(i) || 0) % chunks.length + chunks.length) % chunks.length;
    navCount = chunks.length;
    const pos = Math.min(chunks[navIdx].fromB, view.state.doc.length);
    navHoldUntil = Date.now() + 400;
    view.dispatch({ effects: EditorView.scrollIntoView(pos, { y: 'center' }) });
    requestAnimationFrame(() => {
      let node = null;
      try {
        const at = view.domAtPos(pos);
        node = at.node.nodeType === 1 ? /** @type {Element} */ (at.node) : at.node.parentElement;
      } catch { /* pos 落虚拟化外：无环可挂，定位已发生 */ }
      const el = node && (node.closest('.cm-deletedChunk') || node.closest('.cm-changedLine'));
      focusRing(el);
    });
    emitNav();
  };
  // 手动滚动同步 i/N（契约成员 onChangeIndex；程序性滚动期间挂起）。
  let scrollSyncTimer = 0;
  const syncIndexFromScroll = () => {
    if (Date.now() < navHoldUntil) return;
    const chunks = chunkList();
    if (!chunks.length) return;
    let topPos = -1;
    try {
      const block = view.lineBlockAtHeight(view.scrollDOM.scrollTop);
      topPos = block.from;
    } catch { return; }
    let found = 0;
    chunks.forEach((c, k) => { if (c.fromB <= topPos) found = k; });
    if (found !== navIdx) { navIdx = found; navCount = chunks.length; emitNav(); }
  };
  const onScroll = () => {
    clearTimeout(scrollSyncTimer);
    scrollSyncTimer = setTimeout(syncIndexFromScroll, 200);
  };
  view.scrollDOM.addEventListener('scroll', onScroll, { passive: true });

  const adapter = {
    getChangeCount: () => { navCount = chunkList().length; if (navIdx >= navCount) navIdx = navCount ? navCount - 1 : 0; return navCount; },
    getActiveIndex: () => navIdx,
    goToChange,
    onChangeIndex: (cb) => { navCb = typeof cb === 'function' ? cb : null; },
    surface: editorHost,
    // 定向负控接缝（缺省全 true）：
    _navEnabled: true,
    _swipeEnabled: true,
    _foldLongpressEnabled: true,
    destroy: () => {
      clearTimeout(ringTimer);
      clearTimeout(scrollSyncTimer);
      view.scrollDOM.removeEventListener('scroll', onScroll);
    },
  };

  // ── 折叠带长按 400ms = 展开全文 ⇄ 恢复折叠（M13；点按展开是 merge 内建）───
  // 展开全文后工具区出现「恢复折叠」可见 affordance（不然无路可回）。
  let expandedAll = false;
  let foldTimer = 0;
  let foldSuppressUntil = 0;    // 长按已处理 ⇒ 放手 click 短窗内不进内建「展开该段」
  const foldAllBtn = document.createElement('button');
  foldAllBtn.type = 'button';
  foldAllBtn.className = 'nf-dv-foldallbtn';
  foldAllBtn.textContent = tt('恢复折叠', 'Re-collapse');
  foldAllBtn.setAttribute('aria-label', tt('恢复未变段折叠', 'Re-collapse unchanged ranges'));
  foldAllBtn.addEventListener('click', () => setCollapseAll(false));
  const syncFoldAllBtn = () => {
    if (expandedAll && !foldAllBtn.isConnected) tools.append(foldAllBtn);
    else if (!expandedAll && foldAllBtn.isConnected) foldAllBtn.remove();
  };
  /** 折叠 ⇄ 展开全文：重配 merge 扩展（同一条工厂），滚位与已画逐块状态保位。 */
  const setCollapseAll = (expand) => {
    if (expand === expandedAll) return;
    expandedAll = expand;
    const s = sections[activeIdx];
    const states = [...editorHost.querySelectorAll('.cm-deletedChunk')].map((el) => el.getAttribute('data-chunk-state'));
    const scrollTop = view.scrollDOM.scrollTop;
    view.dispatch({ effects: mergeComp.reconfigure(mkMerge(s, expand ? null : undefined)) });
    requestAnimationFrame(() => {
      view.scrollDOM.scrollTop = scrollTop;
      const els = [...editorHost.querySelectorAll('.cm-deletedChunk')];
      states.forEach((st, k) => { if (st && els[k]) paintChunk(els[k], st === 'rejected' ? 'reject' : 'accept'); });
    });
    syncFoldAllBtn();
  };
  const cancelFoldTimer = () => clearTimeout(foldTimer);
  // 放手（pointerup）即把压制窗收短到 250ms：只覆盖紧随的放手 click，
  // 不滞留压制之后的合法点按（M13 点按展开路径零误伤）。
  const onFoldUp = () => {
    cancelFoldTimer();
    if (Date.now() < foldSuppressUntil) foldSuppressUntil = Date.now() + 250;
  };
  const onFoldDown = (e) => {
    if (!adapter._foldLongpressEnabled) return;             // 定向负控接缝
    const el = /** @type {Element|null} */ (e.target instanceof Element ? e.target : null);
    if (!el || !el.closest('.cm-collapsedLines')) return;
    cancelFoldTimer();
    foldTimer = setTimeout(() => {
      foldSuppressUntil = Date.now() + 1000;   // 短窗自动过期（不滞留压制后续合法点按）
      setCollapseAll(!expandedAll);
      try { navigator.vibrate?.(8); } catch { /* 非触屏设备 */ }
    }, 400);
  };
  // 长按后的放手 click：捕获腿先于 merge 内建监听，拦下即零副作用。
  const onFoldClickCapture = (e) => {
    if (Date.now() > foldSuppressUntil) return;
    const el = /** @type {Element|null} */ (e.target instanceof Element ? e.target : null);
    if (el && el.closest('.cm-collapsedLines')) {
      e.preventDefault();
      e.stopPropagation();
    }
  };
  editorHost.addEventListener('pointerdown', onFoldDown, true);
  editorHost.addEventListener('pointerup', onFoldUp, true);
  editorHost.addEventListener('pointercancel', onFoldUp, true);
  const onFoldMove = (e) => {
    if (Math.abs(e.movementX || 0) > 6 || Math.abs(e.movementY || 0) > 6) cancelFoldTimer();
  };
  editorHost.addEventListener('pointermove', onFoldMove, true);
  editorHost.addEventListener('click', onFoldClickCapture, true);

  // ── 外壳层挂载：吸顶信息条（tab 形态带文件信息；其余形态标题胶囊已有信息）
  //    + ‹ i/N › 导航 + n/N、Alt+↑↓ 快捷键 + 左右滑手势（shell.js 单源）。──
  const shellApi = mountShell(root, {
    adapter,
    info: tabChrome ? titleInfo : null,
    tt,
  });

  const destroy = () => {
    shellApi.destroy();
    adapter.destroy();
    cancelFoldTimer();
    editorHost.removeEventListener('pointerdown', onFoldDown, true);
    editorHost.removeEventListener('pointerup', onFoldUp, true);
    editorHost.removeEventListener('pointercancel', onFoldUp, true);
    editorHost.removeEventListener('pointermove', onFoldMove, true);
    editorHost.removeEventListener('click', onFoldClickCapture, true);
    editorHost.removeEventListener('mousedown', onMouseDown, true);
    root.removeEventListener('click', onAllClick);
    if (mountGen.get(host) === gen) { try { view.destroy(); } catch { /* noop */ } }
    host.textContent = '';
  };

  // 挂载后若已被后续 mount 取代，立即拆掉（切换文件竞态）。
  if (mountGen.get(host) !== gen) destroy();

  const api = { view, destroy, setWrap, getWrap: () => wrap, setWaiting, loadFile, sections, adapter };
  // 测试/取证接缝：把组件 api 挂在编辑宿主上（规格与截图脚本读取虚拟化读数）。
  /** @type {any} */ (editorHost).__nfDiffApi = api;
  return api;
}
