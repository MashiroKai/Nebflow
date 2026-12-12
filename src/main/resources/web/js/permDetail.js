// permDetail.js — 审批卡的**唯一**事实渲染点（危险类型 / 完整调用信息 / 作用域）。
//
// 报障（作者 2026-11-19 17:30 实拍）：控制台的 delegate 审批卡只有
// 「ⓘ 危险操作：」+「↗ 来自: stand (delegate-neb)」+「允许 Bash？」——
//   ① 要执行什么命令：没有；
//   ② 为什么算危险：没有（后端明明判了 2/3 档、命中哪条规则也有，只是没下发）；
//   ③ 作用域是哪台机器哪个目录：没有。
// 用户只能盲批。本模块把引擎已经算好的事实**照原样**渲染出来，**不做任何猜测**：
//   · 正文/理由/作用域一律取 `msg.permDetail`（后端 PermissionCardDetail 投影）；
//   · 缺席（旧后端帧 / 旧历史行）时只从 input 派生**调用正文**（那是工具参数本身），
//     理由与作用域宁可整块不渲染 —— 猜出来的「危险原因」比没有更糟。
//
// 瘦身批（作者 2026-11-21 追加令，逐字两条）：
//   ①「简化为只显示**完整调用信息 + 危险类型**，保留关键信息（工具名、参数实质内容、
//      危险等级标记、允许/拒绝操作），去掉冗余说明与装饰性段落」；
//   ②「**信息不要重复**——同一事实（工具名/参数/目标路径等）卡内只出现一次；若现状是
//      「摘要区+完整区」重复展示同一内容，改为摘要只留危险类型与一句话要点，全文只在
//      一处。验收时专门检查重复项。」
// 因此本卡的事实分工**互斥且完整**（每条事实恰有一个落点，见 renderPermDetail 正文）：
//   危险类型（档位 + 一句话要点） → 卡首横幅（chat.js 生产；本模块只在无横幅时补一行）
//   完整调用信息                  → `.perm-cmd` 一处（本模块生产，全文在 DOM、可展开）
//   作用域（设备/工作目录/目标路径）→ `.perm-scope` 一行（本模块生产，各一次）
//   （闸名 + 规则 id 不上卡：降噪令，host 裁定 B）
// 改前被删掉的**重复项**（逐条对应作者第二令）：
//   · 档位写了两次（横幅「危险操作」+ `.perm-risk-badge` 的「风险档 L2」）；
//   · 命中的规则标签写了两次（横幅 `{detail}` + `.perm-reason-label`）；
//   · 目标路径写了 2–3 次（`permDetail.command` 首行 + 同一 command 里的 JSON
//     `"file_path"` + `.perm-scope` 的目标路径 + `permissionDetails.js` 再印一遍）；
//   · Write 正文写了两次（`permission-payload-text` 预览 8 行 + `<details>` 全文）。
// 现改：`permissionDetails.js`（前端第二份「完整区」）整件退役 —— 调用正文只由本模块
// 的 `callBodyOf` 产出一次（Bash/Curl = 命令行原文；Write = 要写入的内容；Edit = -/+ 行；
// 其余 = 参数 JSON），目标路径只由作用域行给出。
//
// 版式（视觉返工批 2026-11-19 19:38，作者逐字「太丑了这也，要在原权限卡的基础上
// 进行优化，然后外部的大方框去掉」）：事实**内联在原卡的内容流里**——
//   · 不新增外层容器/边框/背景（上一版把三块装进一个带框的新容器 ⇒ 框里套框）；
//   · 调用正文沿用 `.bubble.ai pre` 既有的淡底 code 块语言（无边框）；
//   · 作用域压成**一行**轻量键值（设备 / 工作目录 / 目标路径），不做盒子。
// 折叠纪律：默认 6 行；超长**不静默截断** —— 全文都在 DOM 里，只是被 CSS 框住，
// 「展开全部（共 N 行）/ 收起」是真开关（键盘可达）。

// 弹卡 diff 统一渲染批（作者 2026-12-12 12:27/12:45 令「单行自动转多行，按项目内
// 统一渲染逻辑来」）：真实文件 diff 正文不再逐字纯文本，改**消费** utils.js 的
// `formatDiff`（工具卡 `renderHighlightedContent` 同一条产线：行号列 + 三态着色，
// `@@` 头只校行号不渲染）—— 零新渲染器、零新 vendor；无 `@@` 头时 formatDiff 返回
// null ⇒ 回退既有纯文本（Edit 载荷兜底腿契约不破）。
import { formatDiff } from './utils.js';

/** 折叠态默认可见行数（CSS 侧 `--perm-cmd-lines` 的唯一写点）。 */
export const PERM_CMD_FOLD_LINES = 6;

/**
 * `formatDiff` 产物（`<pre>…</pre>` 整块 HTML —— 工具卡按整块注入）的内层 HTML。
 * 弹卡正文元素**自身已是** `.perm-cmd` pre（折叠上限 `--perm-cmd-lines` 单点就钉在
 * 这一层），再套一层 `<pre>` 会多出 UA 外边距与第二个滚动容器 ⇒ 只取内层。
 * 形状不符（产物形态变了）返回 null ⇒ 调用方回退纯文本，契约不破。
 * @param {string} html
 * @returns {string|null}
 */
function formatDiffInner(html) {
  const m = /^<pre>([\s\S]*)<\/pre>$/.exec(html);
  return m ? m[1] : null;
}

/**
 * `.perm-cmd` 折叠/展开开关（折叠纪律单点：① 调用正文与 ①′ 真实 diff 正文共用）。
 * 行数上限只在 CSS（`--perm-cmd-lines`），JS 只翻类名与开关文案 —— 折叠/展开不写
 * 第二份尺寸。
 * @param {HTMLElement} host 开关挂载点（与正文同容器，紧随正文之后）
 * @param {HTMLElement} pre 正文元素（`.perm-cmd`）
 * @param {number} lines 「共 N 行」读数（按卡上**实际渲染**行计：`@@` 头不渲染，故
 *   真实 diff 的行数与载荷行数不等，读数以卡面为准）
 * @param {(key: string, params?: Record<string, string|number>) => string} t
 * @returns {HTMLButtonElement}
 */
function mountCmdFold(host, pre, lines, t) {
  const toggle = document.createElement('button');
  toggle.type = 'button';
  toggle.className = 'perm-cmd-toggle';
  toggle.hidden = true;
  const setExpanded = (on) => {
    pre.classList.toggle('expanded', on);
    toggle.textContent = on ? t('perm.detail.collapse') : t('perm.detail.expand', { lines });
    toggle.setAttribute('aria-expanded', on ? 'true' : 'false');
  };
  toggle.addEventListener('click', () => setExpanded(!pre.classList.contains('expanded')));
  host.appendChild(toggle);
  setExpanded(false);
  // 只有真的溢出才给开关（不溢出的正文不给死键）；rAF 等布局落定，
  // 宿主不可见（非活动会话）时 scrollHeight 恒 0 ⇒ 保守地按行数判定。
  const decide = () => {
    const overflowing = pre.scrollHeight > pre.clientHeight + 1;
    toggle.hidden = !(overflowing || lines > PERM_CMD_FOLD_LINES);
  };
  if (typeof requestAnimationFrame === 'function') requestAnimationFrame(decide);
  else decide();
  return toggle;
}

/** 后端 `targetPathOf` 认的路径键（作用域行给一次 ⇒ 正文块不再重复印）。 */
const PATH_KEYS = ['file_path', 'path', 'target', 'notebook_path'];

// ═══ 写类动词面（cu-write-card 批 2026-12-02 · 设计稿 cu-write-executor-and-windows
// support §四，确认卡样张作者 12-02 01:58 认可）═══
// 五写动词（desktop_click/type/key/scroll/focus）的卡 = 既有权限卡的事实位 + 写类专属四件：
//   动作摘要标题行 / 门控行（写类门控·逐条确认 + 本会话第 N 次/上限）/ scope 行
//  （single-action · 120s 未决自动拒绝 · 宿主名单语义）/ 卡尾宿主前置校验注。
// 键入/按键的**值本体永不上卡**（引擎侧 actionSummary 只给计数；前端兜底派生同规）。
const WRITE_VERB_ACTIONS = {
  desktop_type: 'type',
  desktop_click: 'click',
  desktop_key: 'key',
  desktop_scroll: 'scroll',
  desktop_focus: 'focus',
};

/**
 * 写类动词判定单点（问题句/允许键/横幅标签派生都走这里）。
 * @param {string} toolName
 * @returns {{ verb: string, actionKey: string }|null}
 */
export function writeFaceOf(toolName) {
  const verb = String(toolName || '');
  const actionKey = WRITE_VERB_ACTIONS[verb];
  return actionKey ? { verb, actionKey } : null;
}

/**
 * 写类兜底摘要的**结构化**产物（值本体一律不取，只取计数/非敏感字段）。
 * 引擎 actionSummary（detail.command）在场时整个不用它 —— 它只服务旧帧/缺摘要的降级路。
 * @param {string} verb @param {Record<string, unknown>|null} obj
 */
function writeFallbackOf(verb, obj) {
  if (!obj) return { verb };
  const s = (k) => (typeof obj[k] === 'string' && obj[k] ? obj[k] : '');
  const out = { verb };
  if (s('app')) out.app = s('app');
  if (s('window')) out.window = s('window');
  if (s('control')) out.control = s('control');
  if (s('direction')) out.direction = s('direction');
  const text = s('text');
  if (text) out.chars = text.length; // 计数，永不取值本体
  const keys = s('keys');
  if (keys) out.keys = keys.length; // 同上（key 逐键也可拼凭据 ⇒ 同样只给计数）
  if (typeof obj.x === 'number' && typeof obj.y === 'number') { out.x = obj.x; out.y = obj.y; }
  return out;
}

/**
 * 工具参数归一化：live 帧里 `input` 是**对象**，落盘历史行里是**字符串**。
 * 改前 live 腿对对象调 JSON.parse ⇒ SyntaxError ⇒ detail 恒为空 ——
 * 这正是「危险操作：」后面空着、命令正文从不出现的直接成因。
 * @param {unknown} raw
 * @returns {Record<string, unknown>|null}
 */
export function normalizeToolInput(raw) {
  if (!raw) return null;
  if (typeof raw === 'object') return /** @type {Record<string, unknown>} */ (raw);
  if (typeof raw !== 'string') return null;
  try {
    const once = JSON.parse(raw);
    if (once && typeof once === 'object') return once;
    // 双编码（帧里是 JSON 字符串的 JSON）——历史行/旧生产者形态
    if (typeof once === 'string') {
      const twice = JSON.parse(once);
      if (twice && typeof twice === 'object') return twice;
    }
  } catch { /* 非 JSON ⇒ 无参数可读 */ }
  return null;
}

/** 旧路径兜底：从工具参数取出「要执行的命令」正文（逐字保留换行）。 */
export function commandTextFromInput(toolName, input) {
  if (!input) return '';
  if (typeof input.command === 'string' && input.command) return input.command;
  if (typeof input.url === 'string' && input.url) {
    const m = typeof input.method === 'string' ? input.method.toUpperCase() : 'GET';
    return m + ' ' + input.url;
  }
  for (const k of ['file_path', 'path', 'target', 'notebook_path']) {
    if (typeof input[k] === 'string' && input[k]) return input[k];
  }
  try { return JSON.stringify(input, null, 2); } catch { return ''; }
}

/**
 * 卡片事实的来源解析（**只读**，零判断）。
 * @param {{ toolName?: string, input?: unknown, permDetail?: any }} msg
 * @returns {{ tool: string, command: string, input: Record<string, unknown>|null,
 *   reason: null|{gate:string,ruleId:string,label:string,level:number,levelRuleId:string,levelLabel:string,safetyMode:string},
 *   scope: null|{device:string,cwd:string,target:string,remoteExec:boolean},
 *   diff: null|{status:string,text:string,reason:string,isNewFile:boolean,addedLines:number,removedLines:number},
 *   write: null|{verb:string,actionKey:string,sessionCount?:number,breakerLimit?:number,timeoutSec?:number,scope?:string} }}
 */
export function permDetailFrom(msg) {
  const tool = (msg && msg.toolName) || '';
  const d = msg && msg.permDetail;
  const normalized = normalizeToolInput(msg && msg.input);
  if (d && typeof d === 'object' && !Array.isArray(d)) {
    const toolName = typeof d.tool === 'string' && d.tool ? d.tool : tool;
    const wf = writeFaceOf(toolName);
    return {
      tool: toolName,
      command: typeof d.command === 'string' ? d.command : '',
      input: normalized,
      reason: d.reason && typeof d.reason === 'object' ? d.reason : null,
      scope: d.scope && typeof d.scope === 'object' ? d.scope : null,
      diff: d.diff && typeof d.diff === 'object' && !Array.isArray(d.diff) ? d.diff : null,
      // 写类面：引擎 cardExtra（write 键，批 B PermissionCardDetail.build 下发）优先；
      // 引擎帧缺 write 键时按工具名派生（计数缺席 ⇒ 卡面对应槽位如实不渲染）。
      write: wf ? (d.write && typeof d.write === 'object' && !Array.isArray(d.write)
        ? { ...d.write, ...wf }
        : { ...wf }) : null
    };
  }
  return {
    tool,
    command: commandTextFromInput(tool, normalized),
    input: normalized,
    reason: null,
    scope: null,
    diff: null,
    write: null
  };
}

/**
 * **完整调用信息**（`<pre class="perm-cmd">` 的唯一内容源）：这次调用实际会做什么。
 * 同一条事实在卡里只出现一次 —— 目标路径归作用域行，这里给正文：
 *   · Bash / Curl → 引擎投影的正文（命令行原文 / `METHOD url`，逐字）
 *   · Write      → 要写入的内容原文（不是 JSON 转义串，也不是「预览 + 全文」两份）
 *   · Edit       → 引擎下发了真实 diff（`detail.diff`）时给空正文（真实 diff 由
 *                  renderPermDetail 单独渲染）；旧帧回落请求载荷的 `-旧行 / +新行`
 *                  （附 `请求载荷，非文件实际 diff` 说明行）
 *   · 其余       → 参数 JSON（路径键剥掉 —— 作用域行已经给了一次）
 * @param {string} toolName
 * @param {Record<string, unknown>|null} input
 * @param {{ command?: string, scope?: any, tool?: string, diff?: any }} [detail]
 * @returns {{ text: string, note: string, diff: any,
 *   writeFallback?: {verb:string,app?:string,window?:string,control?:string,direction?:string,chars?:number,keys?:number,x?:number,y?:number} }}
 */
export function callBodyOf(toolName, input, detail) {
  const name = String(toolName || (detail && detail.tool) || '');
  const raw = detail && typeof detail.command === 'string' ? detail.command : '';
  const obj = input || null;
  const engineDiff = detail && detail.diff && typeof detail.diff === 'object' ? detail.diff : null;
  // 写类五动词（cu-write-card 批）：正文 = 引擎 actionSummary（已脱敏，值本体只有计数）
  // ——**绝不用**参数 JSON 兜底（那会把键入正文原文印上卡，脱敏红线）。引擎摘要缺席时
  // 走结构化降级（writeFallback），本地化拼装在 renderPermDetail（callBodyOf 无 t）。
  if (writeFaceOf(name)) {
    if (raw.trim()) return { text: raw, note: '', diff: null };
    return { text: '', note: '', diff: null, writeFallback: writeFallbackOf(name, obj) };
  }
  if (name === 'Bash' || name === 'Curl') {
    const cmd = obj && typeof obj.command === 'string' && obj.command ? obj.command : raw;
    return { text: raw || cmd, note: '', diff: null };
  }
  if (name === 'Write') {
    if (engineDiff) return { text: '', note: '', diff: engineDiff };
    const content = obj && typeof obj.content === 'string' ? obj.content : '';
    return { text: content, note: '', diff: null };
  }
  if (name === 'Edit') {
    if (engineDiff) return { text: '', note: '', diff: engineDiff };
    const oldS = obj && obj.old_string != null ? String(obj.old_string) : '';
    const newS = obj && obj.new_string != null ? String(obj.new_string) : '';
    if (oldS || newS) {
      const withPrefix = (v, p) => v.split('\n').map((line) => p + line).join('\n');
      const lines = [withPrefix(oldS, '-'), withPrefix(newS, '+')];
      if (obj && obj.replace_all) lines.push('replace_all: true');
      return { text: lines.join('\n'), note: 'chat.permRequestNotDiff', diff: null };
    }
  }
  // 其余工具（含 Write/Edit 缺参数时的兜底）：参数 JSON，路径键剥掉（作用域行已给一次）。
  if (obj) {
    const rest = {};
    for (const [k, v] of Object.entries(obj)) {
      if (PATH_KEYS.includes(k) && typeof v === 'string' && v) continue;
      rest[k] = v;
    }
    try {
      const text = JSON.stringify(Object.keys(rest).length ? rest : obj, null, 2);
      if (text && text !== '{}') return { text, note: '', diff: null };
    } catch { /* 不可序列化 ⇒ 无正文 */ }
  }
  return { text: '', note: '', diff: null };
}

/**
 * 渲染卡片事实（DOM 构建，零 innerHTML），挂在 `host` 的内容流里。
 *
 * `host` = 原权限卡的内容面（`.option-box`）——事实直接成为卡的前几行，
 * 不再是卡外的一个新框。`opts.before` 给出插入锚点（卡里的问句行），
 * 缺省追加到末尾。
 *
 * 互斥分工（每条事实恰一处）：横幅已经承载的要点不再复述 —— 判据由**生产横幅的那一处**
 * （chat.js / persistence.js）如实传入，本模块不猜：
 *   `opts.labelShown`  命中的规则人话标签已在横幅上（横幅文案含 `{detail}` 时）
 * 权限卡不显示风险分档（作者第 4 轮裁定）：档位只由横幅的语义色/文字承载。
 *
 * @param {HTMLElement} host
 * @param {ReturnType<typeof permDetailFrom>} detail
 * @param {(key: string, params?: Record<string, string|number>) => string} t
 * @param {{ before?: Element|null, labelShown?: boolean }} [opts]
 */
export function renderPermDetail(host, detail, t, opts = {}) {
  if (!host || !detail) return null;
  const body = callBodyOf(detail.tool, detail.input, detail);
  const engineDiff = body.diff || detail.diff || null;
  const write = detail.write || null;
  // 写类降级：引擎 actionSummary 缺席 ⇒ 本地化拼装脱敏摘要（值本体只有计数，
  // 键入/按键的原文在任何面上都不出现 —— 与引擎侧同一红线）。
  let bodyText = body.text || '';
  if (!bodyText.trim() && body.writeFallback) {
    const fb = body.writeFallback;
    const lines = [fb.verb];
    if (fb.app) lines.push('  app     = ' + JSON.stringify(fb.app));
    if (fb.window) lines.push('  window  = ' + JSON.stringify(fb.window));
    if (fb.control) lines.push('  control = ' + JSON.stringify(fb.control));
    if (fb.direction) lines.push('  direction = ' + fb.direction);
    if (typeof fb.chars === 'number') lines.push('  chars   = ' + t('perm.detail.write.chars', { n: fb.chars }));
    if (typeof fb.keys === 'number') lines.push('  keys    = ' + t('perm.detail.write.keys', { n: fb.keys }));
    if (typeof fb.x === 'number') lines.push('  xy      = ' + fb.x + ',' + fb.y);
    if (fb.verb === 'desktop_type') lines.push('  focus   = ' + t('perm.detail.write.focusLine'));
    lines.push('  audit   = events/desktop-write.jsonl');
    bodyText = lines.join('\n');
  }
  const hasCommand = bodyText.trim() !== '' || (detail.command || '').trim() !== '';
  const reason = detail.reason;
  const scope = detail.scope;
  if (!hasCommand && !reason && !scope && !engineDiff && !write) return null;
  const labelShown = opts.labelShown === true;
  const before = opts.before || null;

  const frag = document.createDocumentFragment();

  // ⓪ 真实文件 diff（authoritative-diff 批）：引擎在弹卡当刻读目标设备上的现文件、
  //    按工具语义预演后下发的 unified diff。标题如实写「文件实际 diff」；新文件全为
  //    + 行；不可达 / 读不到时如实标注原因并回退显示请求载荷（本块不存在）。
  //    渲染走 utils.js `formatDiff`（弹卡 diff 统一渲染批 2026-12-12）：行号列 + 三态，
  //    行号列由 CSS 承载吊挂沟槽，长行在内容列内折行（`chat.css` `.perm-realdiff`）。
  if (engineDiff && typeof engineDiff === 'object') {
    const status = typeof engineDiff.status === 'string' ? engineDiff.status : '';
    if (status === 'diff' || status === 'new_file') {
      const diffText = typeof engineDiff.text === 'string' ? engineDiff.text : '';
      if (diffText.trim()) {
        const box = document.createElement('div');
        box.className = 'perm-realdiff';
        const title = document.createElement('div');
        title.className = 'perm-realdiff-title';
        title.textContent =
          status === 'new_file'
            ? t('perm.detail.realdiff.newFile', { lines: String(engineDiff.addedLines || 0) })
            : t('perm.detail.realdiff.title');
        box.appendChild(title);
        const pre = document.createElement('pre');
        pre.className = 'perm-cmd perm-realdiff-body';
        // 统一渲染（2026-12-12 作者令）：优先消费 utils.js `formatDiff`（工具卡同一条
        // 产线，内部 `esc()` 转义）——行号列 / 删红加绿灰三态 / `@@` 头只校行号；
        // 返回 null（无 `@@` 头：Edit 载荷兜底腿、旧引擎）⇒ 逐字纯文本，契约不破。
        const formatted = formatDiff(diffText);
        const innerHtml = formatted ? formatDiffInner(formatted) : null;
        if (innerHtml !== null) pre.innerHTML = innerHtml;
        else pre.textContent = diffText;
        pre.tabIndex = 0;
        pre.setAttribute('aria-label', title.textContent);
        box.appendChild(pre);
        // 折叠纪律对真实 diff 同样成立（2026-12-12 与否决「压成 6 行小窗还不能展开」同批）：
        // 复用 ① 同款开关 + `--perm-cmd-lines` 单点；`scrollHeight` 判定对折行天然成立
        // （折行只改视觉行数，溢出判据不变），「共 N 行」按卡面实际渲染行计。
        const renderedRows = pre.querySelectorAll('.diff-line').length;
        mountCmdFold(box, pre, renderedRows || diffText.split('\n').length, t);
        frag.appendChild(box);
      }
    } else if (status === 'unavailable') {
      const why = typeof engineDiff.reason === 'string' ? engineDiff.reason : '';
      if (why) {
        const note = document.createElement('div');
        note.className = 'perm-cmd-note perm-realdiff-unavailable';
        note.textContent = t('perm.detail.realdiff.unavailable') + why;
        frag.appendChild(note);
      }
    }
  }

  // ① 完整调用信息：既有 code 块（淡底、无边框、等宽、长行横向滚动），默认 6 行可展开。
  //    写类卡先落一行摘要说明（样张作者认可面）：「动作摘要（参数经凭据遮蔽…不上卡）」——
  //    它声明的是**脱敏契约**，不是某条事实，故放正文上方一行（.perm-cmd-note 既有类）。
  let pre = null;
  if (bodyText.trim() !== '') {
    if (write) {
      const wnote = document.createElement('div');
      wnote.className = 'perm-cmd-note';
      wnote.textContent = t('perm.detail.write.summaryNote');
      frag.appendChild(wnote);
    } else if (body.note) {
      // 唯一保留的说明性一行：Edit 的 -/+ 是**请求载荷**而非文件实际 diff ——
      // 少了它会读成「文件已经长这样」。只此一处，不重复。
      const note = document.createElement('div');
      note.className = 'perm-cmd-note';
      note.textContent = t(body.note);
      frag.appendChild(note);
    }
    pre = document.createElement('pre');
    pre.className = 'perm-cmd';
    pre.textContent = bodyText;
    pre.tabIndex = 0;
    // 可见标签已去掉（作者令「内联进原卡内容流」）：语义名留给读屏。
    pre.setAttribute('aria-label', t('perm.detail.command') + (detail.tool ? ' · ' + detail.tool : ''));
    frag.appendChild(pre);
    // 折叠/展开开关走单点（与真实 diff 正文同一实现）；读数按正文逻辑行。
    mountCmdFold(frag, pre, bodyText.split('\n').length, t);
  }

  // ①′ 写类门控行（cu-write-card 批 · 样张第二事实行）：「写类门控 · 逐条确认」
  //    （引擎 reason.label；缺省回落 i18n）+「本会话第 N 次 / 熔断上限 L 次」
  //    （引擎 cardExtra.write 计数；缺席时只给标签——不猜数）。
  //    横幅上给的是**动词名**（levelLabel，见 chat.js 写类分支），规则标签不被横幅
  //    承载 ⇒ 这一行不复用 labelShown 跳过逻辑，恒渲染（写类卡的事实互斥分工）。
  if (write) {
    const gate = document.createElement('div');
    gate.className = 'perm-reason';
    const gl = document.createElement('span');
    gl.className = 'perm-reason-label';
    gl.textContent = (reason && typeof reason.label === 'string' && reason.label)
      || t('perm.detail.write.gateLabel');
    gate.appendChild(gl);
    const n = write.sessionCount;
    const limit = write.breakerLimit;
    if (Number.isFinite(Number(n)) && Number.isFinite(Number(limit))) {
      const gc = document.createElement('span');
      gc.textContent = t('perm.detail.write.count', { n: String(n), limit: String(limit) });
      gate.appendChild(gc);
    }
    frag.appendChild(gate);
  }

  // ② 理由（人话标签）：横幅已承载时不复述；无横幅的腿必须自足，标签落回这一行。
  //    **不显示**闸名 / 规则 id（作者令「不需要显示这种细节」，host 裁定 B：展示槽统一为
  //    人类可读白话，policy.* / 规则 id 不再上卡）。拦截判定本身不受影响。
  //    风险分档（L1/L2…）不在权限卡上显示（作者第 4 轮裁定）。
  //    写类卡跳过：reason.label 已由 ①′ 门控行承载（同一事实恰一处）。
  if (reason && !write) {
    const row = document.createElement('div');
    row.className = 'perm-reason';
    const labelText = typeof reason.label === 'string' ? reason.label : '';
    if (!labelShown) {
      const lb = document.createElement('span');
      lb.className = 'perm-reason-label';
      lb.textContent = labelText || t('perm.detail.noRule');
      row.appendChild(lb);
    }
    if (row.firstChild) frag.appendChild(row);
  }

  // ③ 作用域（细节小字，置于理由行之下）：**一行**轻量键值（设备 / 工作目录 / 目标路径），不装边框盒子。
  //    目标路径**只在这里**出现一次（正文块不再重复印）。
  //    写类卡换写类 scope 面（样张第三事实行）：scope single-action · {sec}s 未决自动拒绝
  //    · 宿主名单命中永不弹卡直接拒绝 —— 设备/目录/路径键对写类动词无意义（目标是窗口）。
  if (write) {
    const row = document.createElement('div');
    row.className = 'perm-scope';
    const mkItem = (keyText, valText, withKey) => {
      const item = document.createElement('span');
      item.className = 'perm-scope-item';
      if (withKey) {
        const kEl = document.createElement('span');
        kEl.className = 'perm-scope-key';
        kEl.textContent = keyText;
        item.appendChild(kEl);
      }
      const vEl = document.createElement('span');
      vEl.className = 'perm-scope-val';
      vEl.textContent = valText;
      item.appendChild(vEl);
      return item;
    };
    row.appendChild(mkItem('scope', String(write.scope || 'single-action'), true));
    const sec = Number(write.timeoutSec) || 300;
    row.appendChild(mkItem('', '· ' + t('perm.detail.write.timeoutNote', { sec: String(sec) }), false));
    row.appendChild(mkItem('', '· ' + t('perm.detail.write.hostNote'), false));
    frag.appendChild(row);
  } else if (scope) {
    const row = document.createElement('div');
    row.className = 'perm-scope';
    const pairs = [];
    if (typeof scope.device === 'string' && scope.device) {
      pairs.push(['perm.detail.device', scope.device + (scope.remoteExec ? ' ' + t('perm.detail.remoteExec') : '')]);
    }
    if (typeof scope.cwd === 'string' && scope.cwd) pairs.push(['perm.detail.cwd', scope.cwd]);
    if (typeof scope.target === 'string' && scope.target) pairs.push(['perm.detail.target', scope.target]);
    for (const [k, v] of pairs) {
      const item = document.createElement('span');
      item.className = 'perm-scope-item';
      const kEl = document.createElement('span');
      kEl.className = 'perm-scope-key';
      kEl.textContent = t(k);
      const vEl = document.createElement('span');
      vEl.className = 'perm-scope-val';
      // span 而非 <code>：`.bubble.ai code` 带行内淡底，作用域值要的是「一行字」不是 chip。
      vEl.textContent = v;
      item.appendChild(kEl);
      item.appendChild(vEl);
      row.appendChild(item);
    }
    if (row.firstChild) frag.appendChild(row);
  }

  if (!frag.firstChild) return null;
  if (before && before.parentNode === host) host.insertBefore(frag, before);
  else host.appendChild(frag);
  // 卡尾宿主前置校验注（cu-write-card 批 · 样张末行）：**append 到卡盒末尾**——
  // 调用点（chat.js / persistence.js 两条腿）都在选项按钮构建完之后 ⇒ 它落在按钮之下，
  // 与样张一致。写在 frag 外：不受 before 锚（问句行）约束。
  if (write) {
    const foot = document.createElement('div');
    foot.className = 'perm-cmd-note';
    foot.textContent = t('perm.detail.write.footNote');
    host.appendChild(foot);
  }
  return frag;
}
