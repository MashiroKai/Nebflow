// askDock.js — Canvas 文件 ask mode（2026-10-28 实施批；同日 22:42 v2.1 简化修订；
// 2026-10-29 三修批②：FAB 通知点改绿点未读条件显示）。
//
// 记事本批（作者令 2026-11-05 11:38「给 canvas 支持 ask 模式的文件，再加一个
// 按钮，放 ask 按钮旁边，同样风格的一个 note 按钮，方便用户点击记录一些思路的
// 一个记事本就行。不需要复杂功能，风格和 ask 的保持一致。然后也和 ask 一样点击
// 出来一个窗口，左上角可以调整窗口大小」）：本模块同时承载 `.note-fab` 与
// `.note-dock`——**同一组件、同一份样式、同一段尺寸状态机**，不是第二套浮窗：
//   · 钮：class = `ask-fab note-fab` ⇒ glass.css 圆钮级浮件档成员全部继承（材质/
//     hover/active/focus-visible/手机 48 档/`.gate-off` 闸），ask.css 只补一条
//     落位（margin-right 让开 ask 钮一格 8px，同一行同一中线）；
//   · 窗：class = `note-dock` ⇒ 座位/开合曲线/宽档 `--ask-dock-w`/`.closed`/
//     `.is-resizing`/手机档全部**以选择器成员身份**复用 `.ask-dock` 的既有规则；
//     刻意不挂 `.ask-dock` 身份类（那是既有 spec 的判据选择器，同一页第二个同身份
//     节点会让「ask 窗现在开没开」这类 querySelector 判断失真）；
//   · 拖柄：design-system.css `.ds-resize-handle` 原件（44 热区 / 直角弧），落位
//     复用 ask 面板左上外挂 14px 那条规则；
//   · 尺寸状态机：resizeLimits / applySize / bindResize **一份实现两个入参**（尺寸
//     面 surface：panel / handle / track / footer / varW / varH / onApply）。
// 内容 = 纯文本（无富文本/无页签/无分类），**每文件一份草稿**（与 ask 每文件一会
// 话同律；入口钮的可见性闸本来就只在文件卡亮），localStorage write-through
// （键 = branding 命名空间 + `note:<sid>`，sid 与 ask 同式 = sha256(absPath) 前
// 8 hex）⇒ 刷新/切卡往返不丢，收起再开还在；私密模式/quota 静默降级（与 ask
// 转录持久同律：体验加速面，不是正确性依赖）。
//
// 文档会话持久批（2026-11-01 作者令「现在文档的会话 我切文档之后会消失」）：
// 每文档转录 localStorage write-through（键 = branding 命名空间 + ask:sess:<sid>），
// 建账即注水（切回即现，不等回放）。动机链：会话 Map 是页内内存态，重载/重连
// 后只剩 askOpen 回放一条恢复腿；而重连置脏 stateSent ⇒ 发问补发 askOpen ⇒ 回放
// 快照与本地问答竞态，旧合并守卫只保最后一条 user 问 —— AI 答与更早轮次被快照
// 整表抹掉（「切文档再切回来记录没了」的实感 = 被抹后的页内存态随切卡一路呈现）。
// 修复双件：① 本地持久（重载/切卡往返零依赖回放时序）；② askState 合并改
// 「永不缩水」——ask 转录是只追加流（dock 面零编辑零删除），本地比快照长 ⇒
// 快照必是过期残影，保留本地；服务端真源仍由 textDelta/done 与下一次完整回放
// 追平。持久化是体验加速不是正确性依赖（私密模式 try/catch 静默；服务端
// .ui.json 仍是权威）。
//
// 三修②（作者令 2026-10-29「小点应为绿色通知点，只在有（未读）消息时显示」）：
// 旧「has-sess = 会话有过消息 → 紫点常显」退役。新口径 = 未读通知：AI/注入帧
// 到达时用户不在看着（dock 收起 ∨ 非当前文件）→ session.unread 置位 → 绿点
// （--color-primary）+ pulse 唤回提示；打开该会话（open / 开态 askState 回放）
// 即读 → 点熄。判定单点 syncUnreadDot()。
// 形态 = 样张 v2.1（作者八条令 + v2.1 减法令「简约一点。不需要两个箭头，就右侧
// 一个发送按钮就行，显示内容也尽量删掉不必要的消息」）：canvas 右下角最靠右
// 入口钮 → 毛玻璃输入条（输入 + 右侧唯一发送钮，转交钮自 UI 撤除）→ 气泡列从
// 按钮位置长出（弹幕式升腾、按龄渐隐、顶部渐变模糊过渡）→ 零面板/零弹窗/零遮罩。
// v2.1 显示面减法：气泡面只出 user/ai 两族——ghost 提示行、session 徽标、转交
// 回执等非问答呈现删掉或收进不可见处（转录数据仍存、服务端为权威，渲染面永久
// 过滤 sys；错误文本落助手气泡槽；主会话回问照 §7 以用户消息形态呈现）。
// 机制（docs/design/20261028_canvas-ask-mode-design.zh-CN.md）：
//   - 每文件独立 session（`ask-<hash(absPath)>`，切卡即切该文件的会话/上下文
//     ——作者令⑦）；收起保留、再开复现（§2 收起三通路 + §4 持久化）；
//   - 后端 WS 域（WsAskHandlers）：askOpen（绑定+历史回放）/askQuestion
//     （dispatchUserText 同腿流式）/askReply（§7 回问）；转交不再有独立入站帧
//     ——引擎侧工具经 HandoffToBotPort 投递，出站只有 `handoffReceipt` 回执帧
//     （转交通道统一批 2026-12-12）；
//   - 流式帧（textDelta/done/error 等）经 ws.js ask 拦截面（sessionId 前缀
//     `ask-`）路由进本模块，与主会话视图零交集（§2 z 序/视图排他同律）。
// 可见性闸（作者缺陷报 2026-10-29「Askmode怎么在插件面板里也有？」）：入口钮
//   只在文件型标签页（有真实文件 backing 的 canvas tab = active entry 携
//   absPath）挂载显示——插件面板/工具面板/图谱等非文件型 surface 零挂载零残
//   留，切卡离开文件 tab 即摘（syncGate → css .gate-off display:none）。
// md/html 类型硬约束闸（设计稿 §2「类型硬约束闸」，作者 2026-10-29 11:46 自裁）：
//   ask 能力仅 .md/.markdown/.html/.htm 四扩展名——非白名单文件 tab 与插件
//   面板同待遇（currentFile 赋值处过滤 → 入口不挂/隐藏）；后端 askOpen 同闸
//   拒答（AskSessions.isAskable 单点）——前端藏 + 后端拒双层防呆；存量绑定
//   仅闸新问题不清理（自然衰减 §9-8）。白名单前端单点 = mdHtmlGate.js。
// 移动（#988 同律）：气泡列 touch-action: pan-y 原生纵滚；canvasGestures 的
// zoneOf 对 .ask-dock/.ask-fab 返回 ''（surface 归属制，横滑零切卡）。
//
// ══ 组件化范式试点批（ask-paradigm-a，2026-11-03）══════════════════════════
// 本文件是「vanilla 组件范式」的**唯一试点面**（不扩散到任何其它面）：形态从
// 「一段自己拼 DOM 的插件代码」改成真组件 `<nf-ask-dock>`（light DOM）——
//   · 宿主 = `<nf-ask-dock>`，挂在原 mountHost() 决定的宿主里（桌面 #canvas-panel /
//     手机层 body，判据原样）；原 `.ask-fab` 与 `.ask-dock` **两个节点移进组件内部**，
//     仍是宿主里的兄弟关系（light DOM，`document.querySelector('.ask-fab')` 照旧命中）。
//   · 宿主零布局盒：css/ask.css 的 `nf-ask-dock { display: contents; }`——它不出盒、
//     不建定位包含块，所以 `.ask-fab` / `.ask-dock` 的绝对定位包含块仍是
//     #canvas-panel，几何与改前逐值一致（批报告附改前后 getBoundingClientRect 读数）。
//   · 对外只三个方法：open() / close() / syncSession()（语义 = 原 open / close /
//     syncToActiveTab）。模块导出面收敛为 initAskDock() + INTERNAL_CLASSES。
//   · 内部渲染一律走 js/dom.js 的 h()/frag()（禁 HTML 串）；**唯一例外**是 markdown
//     渲染腿（renderMarkdownWithMath 的返回值落到 ai 气泡），见 render() 的注释。
//   · 拖拽改尺寸的几何状态机（bindResize 起）**保持命令式原样**——它正是要验证的
//     「组件范式与命令式几何共存」：状态机只管 el 引用与 CSS 变量，不碰渲染树。
//   · 生命周期口径（component.js）：connectedCallback 清空 → template() 返回值
//     appendChild → mount(el, ctx)。**关键设计**：template 返回的是**同一对节点**
//     （模块级 el 缓存），所以宿主迁移（手机层 ↔ 桌面层，见 wireOnce 的 body
//     class 观察器）走的是「节点搬家」而不是「重建」——拖过的尺寸、已渲染的转录、
//     流式中的气泡、绑定过的监听全部原样保留，与改前「appendChild 搬两个节点」
//     逐字节同义。ctx.on 登记的全局监听随断开自动拆、重连自动挂回。

import { key } from './branding.js';
import state, { uiBridge } from './state.js';
import { sendWs, setAskFrameSink, onReconnect, onDisconnect } from './ws.js';
import { activeCanvasEntry, activeCanvasPane } from './canvas.js';
import { isAskableFile, isPdfFile } from './mdHtmlGate.js';
// ask-file-identity 批（2026-11-30）：会话号派生单点（规范拼写哈希，服务端同口径）。
import { askSidFor } from './askSid.js';
// PDF note/ask 批残留面收口（文本层批 2026-11-19）：侧边栏面板全链已删净（见
// scripts/check-pdf-entry-single-source.mjs），PDF 的 note/ask 只剩本文件这两颗钮。
// 页锚备注走既有 /api/pdf 域（复用路由，零新增），认证头走 flowHelpers 单点
// （与全站 REST 调用同源）。
import { authHeaders } from './flowHelpers.js';
// 输入行为包批（2026-11-02 作者令「文字输入框的逻辑做成一个包，参考主 agent
// 会话窗口的输入模式」）：键盘/IME 组字态/发送判定/中断状态机 = input/composer.js
// 统一实现（主会话同源）——组字期 Enter 只确认候选不发送、组字结束后才发送、
// Shift+Enter 换行；生成中发送钮转中断钮（与主会话 send/stop 同律）。
// （发送/中断的状态机实例随「Ask 对话框内核」搬进 askDialog.js；本文件只留 Esc
// 的组字判据 isImeComposing 与中断动作 stopAsk 的帧出口 requestTurnInterrupt——
// 两者都取自本包/内核的同一单点。）
import { isImeComposing, requestTurnInterrupt } from './input/composer.js';
// 组件化范式试点批（ask-paradigm-a）：DOM 构形走 dom.js 的 h()/frag()（零 HTML 串），
// 元素注册与生命周期走 component.js 的 define()（light DOM，禁开阴影根）。
import { h, frag } from './dom.js';
import { define } from './component.js';
// 抽取批（2026-11-18 作者令「选区操作重做」④）：Ask **对话框内核**（气泡列 + 输入条 +
// 流式/提交/中断/贴底跟随）抽成共用件 askDialog.js —— canvas 档与选区档各自 new 一份
// 实例（同一实现、两份座位/绑定），本文件只留画布侧脚手架（入口钮/记事本/可见性闸/
// 座位/会话账与落盘/拖拽改尺寸/画布专属帧）。
import { svgNode } from './askDialog.js';
// 尺寸状态机唯一实现（ask-parity 批 2026-12-05 从本文件抽出到 js/askResize.js）：
// 本档只用它的记事本面（ask 面归内核，见 askDialog.js 的 sizeSurface）。
import { applySize, bindResize, restoreSize } from './askResize.js';
import { createAskPanel, claimAskShell, releaseAskShell } from './askPanel.js';
// 入口钮单点（ask-entry-unify 批 2026-11-26，作者令逐字「主会话…多选的时候会出现
// ask…这个 ask 气泡要跟 canvas 的 ask 按钮一样」）：DOM 结构与 class 家族（
// `canvas-button ask-fab-base <站点类>`）由 js/askFab.js 一处产出 —— 本文件与
// js/selectionAsk.js 是同一个工厂的两个站点，不各自拼一遍。
import { createAskFab } from './askFab.js';
// canvas-inline-diff-review（2026-11-16）：diff 审阅退出会话问答路径（提案 diff
// 卡整体退役），ask_edit/ask_write 的直接落盘审阅态由 askEditReview 模块在 canvas
// 审阅页签呈现——本模块只把 askEdit* 帧路由过去，不再自持任何审阅态。
import { consumeApplied, consumeResolved, consumeAskState } from './askEditReview.js';
// 文本层批（2026-11-19）：PDF 的「选中 → ask」与 chat 选区档共用**同一**提问
// 组装件（selectionAsk.buildQuestion，上下文围栏口径单源）——不写第二份。
import { buildQuestion as buildSelectionQuestion } from './selectionAsk.js';
// ── 状态可见性与失败上报批（作者令 2026-11-18：「Canvas Ask 对话框的状态显示
//    不足…LLM 失败也没有报错」）────────────────────────────────────────────
// 状态判定与失败分类**全部**收在 js/askTurnState.js 一个纯模块里（单点 + 投影；
// 该模块零 import、零 DOM，scripts/check-ask-status.mjs 直接真跑它）。本文件只做
// 两件事：把事实喂进去、把结论渲染出来——**不许再判一次状态、不许再拼一份文案**
// （门禁 S2/S3/S4 把这条钉死：本文件出现任何状态字面量即红）。
//   · 事实 → askTurnState()  → 状态 id（唯一判定）
//   · 状态 → askStateView()  → 文案/观感/进度/诊断（唯一投影，本文件只读一次）
//   · 原始失败 → reportAskFailure() 单点：classifyAskFailure() 分类 + 就地 inline
//     + 复用既有通知三型里的 toast **error 档**（js/modal.js 的 __showToast 全局桥，
//     本文件不自建任何通知样式族）。
// 时间线（谁在什么时候上报；内核抽取批后，回合机制在内核、事实与投影在本文件）：
//   内核 submit 的 cfg.send 返回值（经通用挂钩 cfg.onQueued 回传）→ noteAskQueued()
//   流帧 textDelta → 首个 token 记 firstTokenAt、逐帧累计 chars（生成中的进度）
//   error 帧      → reportAskFailure（LLM 侧失败）
//   askError 帧   → reportAskFailure（服务端拒答；改前落在 switch 的 default 分支
//                   被**静默消费**——本批新增该 case）
//   静默看门      → askSilenceWatch()：ASK_SILENCE_MS 无帧 ⇒ reportAskFailure(超时)
//                   （改前这条只 settleTurn()：按钮还回来、界面零痕迹）
//   done/interrupted → 终态；interrupted 走「已中止」观感，**不是失败**（不弹错）。
// 帧事实的喂入口 = 内核 consume 的通用挂钩 cfg.onFrame(kind, msg, s)（内核只给
// 「哪一帧到了」，帧语义与上报仍收在本文件这一处）。
import {
  askTurnState, askStateView, classifyAskFailure, ASK_SILENCE_MS, ASK_STATE,
} from './askTurnState.js';
// ask-stream-ui（2026-11-17）的气泡列贴底跟随 + 「↓N 条新消息」胶囊（scrollPill.js
// 唯一工厂）与思考期 spinner（chat.css `.thinking-dot` 族）随「Ask 对话框内核」搬进
// askDialog.js —— canvas 档与选区档同一条腿，本文件不再直接依赖 scrollPill.js。

/**
 * 组件内部结构类名（单点声明；门禁 scripts/check-component-contract.mjs R4 的解析面）。
 * 对外只有一个方法面（open/close/syncSession）——**定义模块以外**的 web/js/** 文件
 * 拿这些类名当选择器即红（tests/** 除外：15 个既有 spec 直查它们是验收面，不是违规）。
 * @type {string[]}
 */
export const INTERNAL_CLASSES = [
  'ask-fab', 'ask-dock', 'ask-col', 'ask-colwrap', 'ask-input',
  'ask-bub', 'ask-send', 'ask-stop', 'ask-sess-dot',
  // 状态可见性与失败上报批（2026-11-18）：状态行三段仍只在本模块内建/查
  //（唯一写点 = syncTurnStatus；`.ask-state-line` 是组件私有身份，不是通知族）。
  'ask-state-line', 'ask-state-head', 'ask-state-dot', 'ask-state-text', 'ask-state-next', 'ask-state-foot', 'ask-state-diag',
  // 记事本批（2026-11-05）：同一组件的第二对节点，同样只在本模块内建/查。
  'note-fab', 'note-dock', 'note-body',
  // canvas-inline-diff-review（2026-11-16）：提案 diff 卡一族随问答路径整体退役
  //（审阅面移居 canvas 审阅页签，类名族 = askEditReview.js 的 .nf-ar-*）。
];

// ── 文案（i18n 键 = key('locale')，navController tt 同源）─────────────────
/** 界面语言档（状态投影按它取文案；与 tt() 同一个探测口，不再各探一次）。 */
function uiLang() {
  let lang = '';
  try { lang = localStorage.getItem(key('locale')) || ''; } catch { /* private mode */ }
  if (!lang) lang = document.documentElement.lang || navigator.language || '';
  return /^zh/i.test(lang) ? 'zh' : 'en';
}
function tt(zh, en) {
  return uiLang() === 'zh' ? zh : en;
}

/**
 * 状态行三段之间的分隔符（**唯一**一处；作者 2026-11-18 细观感令）。
 *
 * 形态 = **跟随前一段**：分隔符拼进前一段的文本尾巴，且前面挂一枚 U+00A0（不换行
 * 空格）把它与前一段的末字黏住。折行时它只能停在上一行的**行尾**，到不了下一行的
 * **行首**——`.ask-state-text` 本来就是 `white-space: nowrap`（整段原子），
 * `.ask-state-next` 是唯一可换行的一段，它自己的尾巴由这枚 NBSP 兜住。
 *
 * 改前是 `.ask-state-*::before { content: '·' }`（段首型）：375px 窄屏一折行，第二行
 * 就顶着一个孤零零的 `·`（实拍 `…/shots/mobile-fail-disconnect-disconnect-02-offline.png`）。
 * 前缀必须是 U+00A0，不许退化成普通空格（那会重新给出断点）——闸 S12 断言这个形态。
 */
const ASK_SEP = '\u00A0·';

// ── 图标（lucide 同族线性图标；SVG 命名空间构形）────────────────────────
// 构形器 svgNode 单点 = askDialog.js（抽取批：Ask 对话框内核连同它的发送/中断图标
// 一起搬走，画布侧只留入口钮/记事本三枚；「命名空间必须 createElementNS」的理由
// 见该文件同名函数注）。
const STROKE = { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round' };

const ICONS = {
  // ask-entry-unify 批（2026-11-26）：chat/close 两枚随入口钮本体一并迁入
  // js/askFab.js（入口钮构造单点）；本档只留记事本那枚与它自己的字形。
  // 记事本批：便签/记事本语义（与 chat/close 同一线性图标族、同一 24 视框与
  // stroke-width 2 —— 18px 下读得出「一页带横线的纸」，不引入第二套图标语言）。
  note: () => svgNode('svg', { class: 'note-fab-ic', viewBox: '0 0 24 24', 'stroke-width': '2', ...STROKE },
    [
      svgNode('rect', { x: '4.5', y: '3.5', width: '15', height: '17', rx: '2.5' }),
      svgNode('path', { d: 'M8.5 8.5h7M8.5 12h7M8.5 15.5h4' }),
    ]),
};

/** @type {Map<string, {sid: string, absPath?: string, device?: string, fileName: string, objectUrl?: string, msgs: Array<{role: string, text: string}>, stateSent: boolean, bound?: boolean, openPromise?: Promise<boolean>|null, unread: boolean, busy?: boolean, recoveryUnknown?: boolean, askBufferedText?: string, lastFrameAt?: number, mailAddress?: string, turn?: object|null, handoff?: {status: string, handoffId: string, taskTitle: string, taskDetail: string, contextRefs: Array<unknown>, candidates: Array<{id?: string, name?: string, intro?: string, sessionId?: string}>, botName: string, botSessionId: string, error: string}|null}>} */
const sessions = new Map(); // key: canonical local path or device+remote source path
let el = null; // 组件内部节点引用 { fab, dock, col, colwrap, inputRow, resize, input, send, stop }（建一次，跨宿主迁移复用）
let root = null; // 组件宿主元素 <nf-ask-dock>（迁移时搬它）
let wired = false; // 元素级监听/观察器已绑（节点复用 ⇒ 只绑一次）
// 抽取批（2026-11-18）：气泡列贴底跟随 latch / 胶囊 / typing / 中断状态机实例
// 全部随「Ask 对话框内核」搬进 askDialog.js —— 本文件经 dlg.* 驱动（同一条腿，
// 只是所有者换成了对话框实例）。
/** 门面句柄（askPanel.js）：开/收/是否开着一律经它；内核实例 = askFace.dialog。 */
let askFace = null;
/** @type {ReturnType<typeof createAskPanel>['dialog']|null} */
let dlg = null;
let currentFile = ''; // canonical local path or remote source path of active file
let currentFileDevice = '';
let inited = false;
// 记事本批（2026-11-05）：当前草稿归属（absPath + 与 ask 同式的 sid）与落盘防抖拍。
let notePath = '';
let noteSid = '';
let noteTimer = 0;
// 持久化缺陷批（2026-11-05）：两层持久的状态位。本地镜像可用性 / 未落服务端的
// 脏编辑 / 最近一次推送内容（回执对账用）/ 服务端最近已知 mtime / 状态行 kind。
let noteLocalOk = true;
const noteEntries = new Map();
let noteWriteSequence = 0;
let noteStatus = '';

// ── PDF 页锚备注态（文本层批 2026-11-19）──────────────────────────────────
// 与通用记事本**互斥**（同一扇 .note-dock，只切内容模型）：`pdfMode=true` 时
// 记事本读写的都是「PDF 某一页的备注 + 该页选中摘录」，数据落
// `<dataRoot>/pdf-notes/<sha256>/p%04d.json`（PdfNotes.scala），经既有
// `/api/pdf/open` + `/api/pdf/note` 两条 REST 腿读写（**零新路由/帧/参数**）。
// 通用档（md/文本/canvas 文档）一行未动：每文件一份纯文本草稿，落 localStorage
// `note:<sid>` + 引擎 `<dataRoot>/ask/notes/<sid>.md`。
let pdfMode = false;
let pdfNoteTimer = 0;
/** 切页/切卡竞态代际：只有最后一代的回包允许落 UI（与 ask 的回放同律）。 */
let pdfNoteSeq = 0;
const pdfNote = {
  path: '',
  sha256: '',
  page: 0,
  version: 0,
  text: '',
  dirty: false,
  loading: false,
  parsed: false,
  pageCount: null,
  notePages: /** @type {number[]} */ ([]),
  // 页锚备注的「本页选中摘录」。必须在**看见选中的那一拍**记账：点入口钮
  // （mousedown）与聚焦记事本输入面都会收起 DOM 选区，落盘时再读 live 选区
  // 只会拿到空串（自动验收实测：摘录是内容模型的一部分，不是「此刻还选着才带」
  // 的瞬时装饰）。
  snippet: '',
};

// ── 每文档会话持久（2026-11-01 作者令批；头注「文档会话持久批」）────────────
// 键形 = key('ask:sess:<sid>')（branding 命名空间同源）；值 = {ts, msgs:[<持久行>]}。
// 行族 = PERSISTED_ROLES（**读写同一条**：写入过滤与读取过滤共用一份判别，不许
// 各写一遍——两份口径漂移就会写出「存得进读不回」的隐形丢行）。
// 容量闸：每会话尾留 60 行（= 服务端回放档 200 的常用子集，localStorage 行小）、
// 全局至多 24 份会话（ts 最旧先淘汰——切卡即触碰，活跃文档自然留驻）。
const SESS_STORE_PREFIX = 'ask:sess:';
const SESS_MAX_MSGS = 60;
const SESS_MAX_SESSIONS = 24;

/** 转录持久面的行族（**单点**：persistSession 与 loadPersisted 共用）。
 *  `card` = Card 工具载荷行（`___<AGENT>_HTML___`），与内存转录同形（role/text
 *  两字段、零新字段）。卡行曾按「过程件、重开局面的过程件、不占持久容量」被排除
 *  （card-tool-revive 批 2026-11-18 的设计选择）；作者令 2026-11-19「要留存」
 *  改判：回看/重载后卡本体必须**同一份载荷**仍在列内（不是重新渲染成文本或占位），
 *  故卡行与 user/ai 同族落盘。 */
const PERSISTED_ROLES = ['user', 'ai', 'card'];

/** 读某会话的本地转录（无/坏/私密模式 ⇒ null——调用方回落空账）。 */
function loadPersisted(sid) {
  if (!sid) return null;
  try {
    const raw = localStorage.getItem(key(SESS_STORE_PREFIX + sid));
    if (!raw) return null;
    const v = JSON.parse(raw);
    if (!v || !Array.isArray(v.msgs)) return null;
    const msgs = v.msgs
      .filter((m) => m && typeof m.text === 'string' && PERSISTED_ROLES.includes(m.role))
      .map(persistRow);
    return msgs;
  } catch { return null; }
}

/** 转录行 → 落盘行（附图批：images 只落 {name,path}——live 件的 objectURL 不可落盘）。 */
function persistRow(m) {
  const row = { role: m.role, text: m.text };
  // 时间戳随行落盘（canvas ask 时间分隔线批）：缺席不落键，旧行形态不变。
  if (typeof m.ts === 'number' && Number.isFinite(m.ts) && m.ts > 0) row.ts = m.ts;
  if (Array.isArray(m.images) && m.images.length) {
    const kept = m.images.filter((i) => i && typeof i.path === 'string' && i.path)
      .map((i) => ({ name: i.name || '', path: i.path }));
    if (kept.length) row.images = kept;
  }
  return row;
}

/** 写某会话的本地转录（write-through 单点；任何突变后调用）。 */
function persistSession(s) {
  if (!s || !s.sid) return;
  try {
    const rows = s.msgs
      .filter((m) => PERSISTED_ROLES.includes(m.role))
      .slice(-SESS_MAX_MSGS)
      .map(persistRow);
    localStorage.setItem(key(SESS_STORE_PREFIX + s.sid), JSON.stringify({ ts: Date.now(), msgs: rows }));
    pruneSessionStore();
  } catch { /* 私密模式 / quota —— 体验加速面，静默降级 */ }
}

/** 超额淘汰：ts 最旧的会话先出（活跃文档写时即触碰 = ts 刷新，自然留驻）。 */
function pruneSessionStore() {
  try {
    const found = [];
    const prefix = key(SESS_STORE_PREFIX);
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (!k || !k.startsWith(prefix)) continue;
      let ts = 0;
      try { const v = JSON.parse(localStorage.getItem(k)); if (v && typeof v.ts === 'number') ts = v.ts; } catch { /* 坏行按最旧算 */ }
      found.push({ k, ts });
    }
    if (found.length <= SESS_MAX_SESSIONS) return;
    found.sort((a, b) => a.ts - b.ts);
    for (const e of found.slice(0, found.length - SESS_MAX_SESSIONS)) {
      try { localStorage.removeItem(e.k); } catch { /* ignore */ }
    }
  } catch { /* ignore */ }
}

// 会话 id = 后端 AskSessions 单点（ask-file-identity 批 2026-11-30：**规范拼写**的
// sha256 前 8 hex，前缀 ask-）——派生实现整段移入 js/askSid.js 单点（词法归一复用
// canvasPath.canonicalFileKey，与服务端 AskSessions.canonicalSpelling 同口径），
// 本文件只留按 absPath 的 memo。
const sidPromises = new Map();
function ensureSid(absPath) {
  if (!sidPromises.has(absPath)) {
    sidPromises.set(absPath, askSidFor(absPath));
  }
  return sidPromises.get(absPath);
}

async function sessionFor(absPath, fileName, device = '') {
  const sessionKey = device ? `device:${device}:${absPath}` : absPath;
  let s = sessions.get(sessionKey);
  if (!s) {
    // 建账即注水（持久批 2026-11-01）：本地转录先上台，切回即现——askOpen 回放
    // 只是后续对账（服务端为权威），不再是恢复的唯一腿。
    const sid = device ? await askSidFor(`${device}\0${absPath}`) : await ensureSid(absPath);
    s = {
      sid,
      absPath,
      device,
      fileName: fileName || absPath.split(/[/\\]/).pop() || absPath,
      msgs: loadPersisted(sid) || [],
      stateSent: false,
      bound: false,
      openPromise: null,
      unread: false,
      // 转交通道统一批（2026-12-12）：本会话最近一次转交事实（面板状态行数据面，
      // 源 = 唯一回执帧 `handoffReceipt`）。会话内事实（非持久语义——服务端才是
      // 转交权威；重载后面板不再自称「已转交」）。
      handoff: null,
    };
    sessions.set(sessionKey, s);
  }
  if (fileName && s.fileName !== fileName) s.fileName = fileName;
  return s;
}

/** 同步取当前文件 session（未派生完 = null——渲染面忽略，流式面按 sid 反查）。 */
function activeSession() {
  if (!currentFile) return null;
  return sessions.get(currentFileDevice ? `device:${currentFileDevice}:${currentFile}` : currentFile) || null;
}

/** 打开/发问前确保 session 记录就绪（sid 派生 + 记录入 map）。 */
async function ensureActiveSession() {
  if (!currentFile) return null;
  const entry = activeCanvasEntry();
  return sessionFor(currentFile, entry ? entry.title : '', entry?.device || '');
}

// ── 挂载（幂等；桌面 = #canvas-panel 内右下角；手机层 = body 级 fixed——
//    Canvas 改造批⑨，2026-10-31 作者令「修 bug：标签页对话按钮消失」：
//    #canvas-panel 手机层 display:none，旧挂载面让 FAB 连带隐身 = 消失 bug；
//    手机层改挂 body（fixed 钉视口右下、底 dock 上方），层切换经 body class
//    观察器自动迁移宿主，桌面/移动两腿同一对元素零重建）────────────────────

/** 当前应挂载的宿主：手机层 = body（fixed 定位语境）；桌面 = #canvas-panel。 */
function mountHost() {
  return document.body.classList.contains('mobile-layer')
    ? document.body
    : document.getElementById('canvas-panel');
}

// ── 组件内部 DOM（建一次；跨宿主迁移复用同一对节点）──────────────────────

/** 入口钮（.ask-fab）：chat/close 两枚图标 + 未读绿点。
 *  ask-entry-unify 批（2026-11-26）：结构/类串/字形整段移交 js/askFab.js 的
 *  `createAskFab`（同一构造点也供主会话多选气泡）——本档只留站点身份类 `ask-fab`
 *  与站点文案，材质/态层/手机档由 css 圆钮级浮件档的成员名 `ask-fab-base` 供给。
 *  点击腿仍由本文件在装配后绑（`el.fab.addEventListener('click', …)`），跨站点
 *  交互不混进工厂。 */
function buildFab() {
  return createAskFab({
    className: 'ask-fab',
    title: tt('问这份文件（ask mode）', 'Ask this file (ask mode)'),
    label: tt('问这份文件', 'Ask this file'),
  });
}

/**
 * 对话框（.ask-dock）：拖柄 + 气泡列 + 输入条。
 * v2.1 减法（作者令 2026-10-28 22:42）：输入条只留右侧发送钮；ghost 提示行 /
 * session 徽标不渲染。输入行为包批（2026-11-02）：textarea rows=1 承载 Shift+Enter；
 * + 中断钮 .ask-stop（busy 态与发送钮互换）。顶缘渐隐 = 内容级 mask（2026-11-04
 * ask-fade-content-opacity 批）——面板内不渲染任何渐隐元素，渐隐本体在 ask.css
 * .ask-col 的 mask-image。
 * 类序契约：发送/中断两钮的 className **首 token** 必须是身份钩子 .ask-send /
 * .ask-stop（canvas-ask-dock spec T6a 读首 token），其后才是主会话组件类
 * `ds-turn-btn ds-turn-btn--send|--stop`（design-system.css §①b 单源）。
 *
 * 组件化范式试点批：两个按钮的 class 串从标记属性改成 h() 的 attrs 落
 * setAttribute，**串内容逐字不变**。下面这两行是原标记形态的**逐字引文**（不是
 * 构造点，构造点是 buildDock 里的 h() 调用）：canvas-ask-resize.spec 的 c7 判据
 * 在**源码文本面**按这两串逐字核对「面板 DOM 挂同一组件类」，而该 spec 属本批
 * 不许改动的验收面 —— 故在此保留逐字引用，改 class 串必须两处同改：
 *   <button class="ask-send ds-turn-btn ds-turn-btn--send">
 *   <button class="ask-stop ds-turn-btn ds-turn-btn--stop">
 */
function buildDialog() {
  askFace = createAskPanel({ dialog: {
    tt,
    panelClass: 'ask-dock',
    placeholder: tt('针对这份文件提问…', 'Ask about this file…'),
    activeSession,
    canSubmit: () => !!currentFile && isAskableFile(currentFile),
    ensureSession: () => ensureActiveSession(),
    mediaKey: (s) => (s && (s.absPath || s.sid)) || '',
    // 回答正文相对路径图片的基准（ask-image-ticket 批 2026-11-24）：canvas 档的
    // 「所问文档」= 当前活动文件卡（isAskableFile 闸后的 currentFile）。切卡即换
    // 基准——旧会话在飞的图片 pass 由内核的 epoch 闸弃写。
    docPath: () => currentFile,
    ensureBound: (s) => askOpen(s),
    // 状态可见性与失败上报批：sendWs 的返回值**不再被丢弃**（内核把它经通用挂钩
    // cfg.onQueued 原样回传）——false = 连接未开、帧进了 ws.js 的 pending 队列
    //（有界，连接恢复后按序补发）⇒ 落「已提交排队 / 会话未连接」态，界面直说现状
    // 并给出路（改前这一处境零可见性：问完就一个转圈）。
    // 附图批：第三参 = 图片载荷（主会话 userMessage.attachments 同形）；无图 ⇒ 帧不带该键。
    send: (s, v, media) => {
      const modelRef = (state.sessionModelSelections && s.sid && state.sessionModelSelections[s.sid]) || '';
      const thinking = (state.sessionThinkingSelections && s.sid && state.sessionThinkingSelections[s.sid]) || null;
      return sendWs({ type: 'askQuestion',
        sessionId: s.sid,
        content: v,
        ...(modelRef ? { modelRef } : {}),
        ...(thinking ? { thinking } : {}),
        ...(media && media.length ? { attachments: media } : {}),
      });
    },
    // 帧入队可见性（上同）：挂钩本体是通用的，这里只把回调指到本文件的上报单点。
    onQueued: (s, sent) => { noteAskQueued(s, !sent); },
    // 帧事实喂入口（状态可见性与失败上报批）：内核 consume 每收一帧就回调一次
    //（通用挂钩，内核不知道帧语义）；本文件按 msg.type 记事实/上报/重投影。
    onFrame: (kind, msg, s) => { onKernelFrame(kind, msg, s); },
    // 草稿变化即时重投影：「待发送 ⇄ 空闲」这一拍不必等 1s 节拍（状态可见性批）。
    onInput: () => { syncTurnStatus(); },
    // 中止动作（取消 ≠ 失败）：canvas 档自己收口回合事实（settleTurn({cancel:true})）
    // 并即刻还 UI；内核的 dlg.stopAsk 仍是未挂钩档（选区档）的默认实现。
    onStop: () => { stopAsk(); },
    workline: true,
    frameKind: canvasFrameKind,
    onUnread: () => syncUnreadDot(),
    onPersist: (s) => persistSession(s),
    onStateExtra: (msg) => {
      if (msg && msg.sessionId) {
        if (!state.sessionModelSelections) state.sessionModelSelections = {};
        if (msg.modelRef) state.sessionModelSelections[msg.sessionId] = msg.modelRef;
        else if (msg.modelRef === null) delete state.sessionModelSelections[msg.sessionId];
        if (!state.sessionThinkingSelections) state.sessionThinkingSelections = {};
        if (msg.thinking) state.sessionThinkingSelections[msg.sessionId] = msg.thinking;
        else if (msg.thinking === null) delete state.sessionThinkingSelections[msg.sessionId];
      }
      consumeAskState(msg);
    },
  } });
  dlg = askFace.dialog;
  // 状态行（状态可见性与失败上报批）：面板自己的独立一行，坐落在 `.ask-colwrap`
  // 与输入条之间（与记事本 `.note-status` 同一处方）；DOM 归本文件造，槽位用的是
  // 内核已暴露的输入条引用——不在内核里再添一套状态展示。
  const stateLine = buildStateLine();
  // 转交状态行（ask-scope 批 2026-11-18）：同一条缝——面板内独立一行事实，只出在
  // 本会话有转交事实时（写入见 renderHandoff）。作者线里它与状态行同写在旧
  // buildDialog 的返回 DOM；本树面板已由内核 createAskDialog 造壳（抽取批），故
  // 改为经 dlg.inputRow 槽位插入——DOM 形态（`.ask-handoff`[data-ask-handoff]）与
  // 作者线逐字相同。
  const handoffLine = buildHandoffLine();
  const botTargetBar = buildBotTargetBar();
  const anchor = (dlg.inputRow && dlg.inputRow.parentNode === dlg.panel) ? dlg.inputRow : null;
  dlg.panel.insertBefore(botTargetBar, anchor);
  dlg.panel.insertBefore(handoffLine, anchor); // anchor=null ⇒ 落到面板尾
  dlg.panel.insertBefore(stateLine, anchor);
  return dlg.panel;
}

/** canvas 档帧名 → 对话框内核动作（选区档另有一张表，见 selectionAsk.js）。 */
function canvasFrameKind(msg) {
  switch (msg.type) {
    case 'askState': return 'state';
    case 'askStatus': return null;
    case 'textDelta': return 'delta';
    case 'done': return 'done';
    case 'interrupted': return 'interrupted';
    case 'error': return 'error';
    // 卡载荷帧（ask-parity 批 2026-12-05）：`toolEnd` 的卡块认脸/落列/持久整段收进
    // 内核 consume 的 `case 'card'`（主会话选区档同一份实现）；本表只负责把帧名翻译
    // 成动作。非卡载荷的内核返回 false ⇒ 与改前一样零副作用。
    case 'toolEnd': return 'card';
    // 服务端拒答帧（askQuestion/askReply 的校验失败，见
    // gateway/WsAskHandlers.scala:186-193 等）：动作与 error 帧同律（落助手气泡槽 +
    // 收口回合）——改前这张表没有它 ⇒ frameKind 返回 null ⇒ 内核静默不消费
    //（「点了发送什么都没发生」的一条根因）。帧面区分（上报口径）在本文件的
    // onKernelFrame 里按 msg.type 保留。
    case 'askError': return 'error';
    case 'user': return 'user';
    default: return null;
  }
}

/**
 * 状态行（状态可见性与失败上报批 2026-11-18）。
 *
 * 它是**就地 inline** 那一型（通知三型 = toast / banner / inline，收敛结论在
 * feat/notice-unify-20261118）：一处就地的状态语言，不新开第四个样式族、不碰
 * toast 类名族（`.nebflow-toast*` 归 js/modal.js + css/modal.css 单源）。
 *
 * 位置刻意放在 `.ask-colwrap` 与 `.ask-input` **之间**（与记事本的 `.note-status`
 * 同一处方）：它是面板自己的独立一行，不进气泡列——气泡列是「答案面」，而
 * `.ask-stream-line` 那一条单行仍是**流式文本预览**（既有 spec 按逐字内容与
 * 计算样式钉着它，本批零触碰）。
 *
 * 三段：
 *   · `.ask-state-text` —— 状态文案（+ 进度/耗时），**唯一写点**在 syncTurnStatus；
 *   · `.ask-state-next` —— 可执行的下一步（只有前置不可用/失败才给）；
 *   · `.ask-state-diag` —— 可复制的诊断摘要（状态码/错误摘要/耗时/sid，已脱敏）；
 *     默认隐藏，点一下复制到剪贴板（复现线索）。
 * role=status + aria-live=polite：屏幕阅读器同样拿得到状态变化。
 */
function buildStateLine() {
  const stateDot = h('span', { class: 'ask-state-dot', 'aria-hidden': 'true' });
  stateDot.hidden = true;
  const stateText = h('span', { class: 'ask-state-text' });
  const stateHead = h('div', { class: 'ask-state-head' }, [stateDot, stateText]);
  const stateNext = h('span', { class: 'ask-state-next' });
  const retry = h('button', { type: 'button', class: 'ask-state-retry' }, [tt('重试', 'Retry')]);
  retry.hidden = true;
    retry.addEventListener('click', () => {
      const s = activeSession();
      if (!s || !state.connected) return;
      // 「重试」= 重新核对服务端权威事实（askOpen 只重放绑定 + askState 回放，
      // **不重发提问**）：回合事实仍未确认，先把 unconfirmed 立住，回放落地后
      // 由 onAskStateReplay 落真实终态或说明为什么核对不了。
      if (s.turn && s.turn.inflight) s.turn.unconfirmed = true;
      s.bound = false;
      s.stateSent = false;
      askOpen(s);
      if (s.sid) requestAskStatus(s);
      syncTurnStatus();
    });
  const stateDiag = h('button', {
    type: 'button',
    class: 'ask-state-diag',
    title: tt('复制诊断摘要', 'Copy diagnostic summary'),
  });
  stateDiag.hidden = true;
  stateDiag.addEventListener('click', (e) => {
    e.stopPropagation();
    const text = stateDiag.textContent || '';
    if (!text) return;
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        void navigator.clipboard.writeText(text).catch(() => {});
      }
    } catch { /* 剪贴板不可用：摘要本身可选可读，不静默吞错误提示以外的东西 */ }
    const prev = stateDiag.getAttribute('title') || '';
    stateDiag.setAttribute('title', tt('已复制', 'Copied'));
    setTimeout(() => { try { stateDiag.setAttribute('title', prev); } catch { /* detached */ } }, 1200);
  });
  const stateFoot = h('div', { class: 'ask-state-foot' }, [stateDiag, retry]);
  stateFoot.hidden = true;
  const line = h('div', {
    class: 'ask-state-line',
    'data-ask-state-line': true,
    role: 'status',
    'aria-live': 'polite',
  }, [stateHead, stateNext, stateFoot]);
  line.hidden = true;
  return line;
}

/**
 * 转交状态行（ask-scope 批 2026-11-18）：作者令「转交必须机器可读 + UI 可见（Ask
 * 面板要有明确状态，如「已转交主会话」+ 转交内容摘要），不许静默」。
 *
 * 形态 = 面板内的一行事实（不弹窗、不遮内容、不进气泡列——气泡面仍是两族制）；
 * 内容由 renderHandoff() 写入，无事实时整行 hidden（零占位、零空行）。
 * 结构与作者线逐字一致（`.ask-handoff` + data-ask-handoff + role=status）；
 * 差异只在**挂点**：作者线直接写在旧 buildDialog 的返回 DOM 里，本树该面板已由
 * 内核 createAskDialog 造壳（抽取批 2026-11-18），故改由 buildDialog 经
 * dlg.inputRow 槽位插入——DOM 形态与归属不变（本文件造、本文件写）。
 */
function buildHandoffLine() {
  return h('div', {
    class: 'ask-handoff',
    'data-ask-handoff': true,
    hidden: true,
    role: 'status',
    'aria-live': 'polite',
  });
}

function buildBotTargetBar() {
  return h('div', {
    class: 'ask-bot-target-bar',
    'data-ask-bot-bar': true,
    hidden: true,
  });
}

function renderBotTargetBar() {
  const bar = dlg?.panel?.querySelector('[data-ask-bot-bar]');
  if (!(bar instanceof HTMLElement)) return;
  bar.hidden = true;
  bar.textContent = '';
}

/**
 * 记事本入口钮（记事本批 2026-11-05）：class = `ask-fab note-fab` ——
 * **全部形态/材质/状态/手机档继承 .ask-fab**（glass.css 圆钮级浮件档成员 +
 * ask.css 的 48×48/圆/图标档/`.gate-off`），本批只加一条落位规则让它坐在 ask
 * 钮左邻（css/ask.css `.ask-fab.note-fab`）；DOM 顺序在 ask 钮之后（既有 spec
 * 以 `document.querySelector('.ask-fab')` 取 ask 钮，先者不动）。
 * 开态**不挂 `.open`**（那是 ask 钮的图标互换档）：本钮图标恒定、开态用
 * `aria-pressed` 表达——状态类不叠加，既有 `.ask-fab.open` 判据零歧义。
 */
function buildNoteFab() {
  return h('button', {
    type: 'button',
    class: 'canvas-button ask-fab note-fab',
    title: tt('记事本（记录思路）', 'Notes'),
    'aria-label': tt('记事本', 'Notes'),
    'aria-pressed': 'false',
  }, [ICONS.note()]);
}

/**
 * 记事本浮窗（记事本批）：class = `note-dock` + `closed`。
 * 座位/开合曲线（锚定 100% 100% 的同一 transition）/宽档 `--ask-dock-w`/`.closed`/
 * `.is-resizing`/`.gate-off` 闸/手机档**全部以「成员」身份复用 `.ask-dock` 的既有
 * 规则**（ask.css 那些规则的选择器名单里加了 `.note-dock`，值仍是单源一份）；
 * 本批新增的只有内容盒 `.note-body`（材质 = glass.css 面级浮件档成员，与本组件
 * 输入条同源）与一个纯文本 textarea。
 * ⚠ 这里**刻意不挂 `.ask-dock` 身份类**：`.ask-dock.closed` /
 * `.ask-dock:not(.closed)` 是既有 15 个 spec 的判据选择器（如 ask-input-composer
 * 的 dockClosed），同一页出现第二个 `.ask-dock` 节点会让「ask 窗现在开没开」这类
 * querySelector 判断失真。复用走选择器成员，不走类名叠加。
 * 拖柄与 ask 面板**同一个类、同一段落位**（`.ds-resize-handle` + 左上外挂 14px，
 * 可见形态 = design-system.css 那一条 ::before 直角弧，单小边框批同源），区别只是
 * data 钩子（`data-note-resize`）——ask 的 `[data-ask-resize]` 保持唯一（既有 spec
 * 直查它，本批零触碰）。
 */
function buildNoteDock() {
  const handle = h('div', {
    class: 'ds-resize-handle',
    'data-note-resize': true,
    role: 'separator',
    tabindex: '0',
    'aria-label': tt('拖拽调整记事本大小', 'Resize note'),
    title: tt('拖拽调整记事本大小（←→ 改宽 / ↑↓ 改高）', 'Drag to resize (←→ width / ↑↓ height)'),
  });
  const text = h('textarea', {
    placeholder: tt('随手记点什么…', 'Jot something down…'),
    'aria-label': tt('记事本', 'Notepad'),
    spellcheck: 'false',
  });
  // 持久化缺陷批（2026-11-05）：存储面状态行（默认隐藏；只有在本地镜像不可用 /
  // 引擎断连 / 超上限时才出现，文案是**事实句**不教学不打路径）。
  const status = h('div', { class: 'note-status', 'data-note-status': true, role: 'status', 'aria-live': 'polite' });
  status.hidden = true;
  return h('div', { class: 'note-dock closed' }, [
    handle,
    h('div', { class: 'note-body' }, [text]),
    status,
  ]);
}

/** 造内部 DOM + 绑元素级监听（只跑一次；节点跨宿主迁移复用）。 */
function ensureInner() {
  if (el) return;
  const fab = buildFab();
  const noteFab = buildNoteFab();
  const fabGroup = h('div', {
    class: 'stand-fab-group stand-fab-group--br',
    role: 'group',
    'aria-label': tt('画布操作', 'Canvas actions'),
  }, [fab, noteFab]);
  const dock = buildDialog();
  const noteDock = buildNoteDock();
  // 尺寸面（两个面板 = 同一段状态机的两个入参，见头注「记事本批」）：
  //   ask  = 列高受控（--ask-col-maxh），底部件输入条占高；
  //   note = 本体高受控（--note-h），无底部件。
  /** @type {import('./askResize.js').Surface} */
  const askSurface = {
    name: 'ask',
    panel: dock,
    handle: dock.querySelector('[data-ask-resize]'),
    track: dock.querySelector('.ask-col'),
    footer: dock.querySelector('.ask-input'),
    varW: '--ask-dock-w',
    varH: '--ask-col-maxh',
    onApply: null,
    lastSize: null,
    // 画布内容区（顶带上让位的硬界，见 js/askResize.js 的 resizeLimits 注）：canvas
    // 面的 DOM 由本档交出，状态机不认识 #canvas-content。
    contentHost: /** @type {HTMLElement|null} */ (document.getElementById('canvas-content')),
  };
  /** @type {import('./askResize.js').Surface} */
  const noteSurface = {
    name: 'note',
    panel: noteDock,
    handle: noteDock.querySelector('[data-note-resize]'),
    track: noteDock.querySelector('.note-body'),
    footer: null,
    varW: '--ask-dock-w',
    varH: '--note-h',
    onApply: null,
    lastSize: null,
  };
  el = {
    fabGroup,
    fab,
    noteFab,
    dock,
    noteDock,
    col: dock.querySelector('.ask-col'),
    colwrap: dock.querySelector('.ask-colwrap'),
    inputRow: dock.querySelector('.ask-input'),
    // 状态行（状态可见性与失败上报批）：唯一写点 = syncTurnStatus()。
    stateLine: dock.querySelector('[data-ask-state-line]'),
    stateDot: dock.querySelector('.ask-state-dot'),
    stateText: dock.querySelector('.ask-state-text'),
    stateNext: dock.querySelector('.ask-state-next'),
    stateFoot: dock.querySelector('.ask-state-foot'),
    stateRetry: dock.querySelector('.ask-state-retry'),
    stateDiag: dock.querySelector('.ask-state-diag'),
    // 转交状态行（ask-scope 批）：唯一写点 = renderHandoff()。
    handoff: dock.querySelector('[data-ask-handoff]'),
    resize: askSurface.handle,
    input: dock.querySelector('textarea'),
    send: dock.querySelector('.ask-send'),
    stop: dock.querySelector('.ask-stop'),
    noteResize: noteSurface.handle,
    noteBody: noteSurface.track,
    noteText: noteDock.querySelector('textarea'),
    noteStatus: noteDock.querySelector('[data-note-status]'),
    askSurface,
    noteSurface,
  };
  bindResize(el.noteSurface); // ask 面的拖柄绑定归内核（askDialog 的 sizeSurface）
  // 缩放空白批（2026-11-05 09:32）：截断线的 dock ResizeObserver 随状态机一并
  // 退役——底缘收口已是 .ask-col 的百分比 mask（与面板高无关），不再需要任何
  // 跟随实测盒的写入点（见 syncTruncLine 退役注）。
  wireElements();
}

/** 组件模板：返回**同一批节点**（frag 只是把它们搬进 fragment，不复制）。 */
function template() {
  ensureInner();
  if (extraBrFab && extraBrFab.parentElement !== el.fabGroup) {
    el.fabGroup.appendChild(extraBrFab);
  }
  return frag(el.fabGroup, el.dock, el.noteDock);
}

/**
 * 挂载组件宿主：在 mountHost() 决定的宿主里确保 `<nf-ask-dock>` 在场（幂等）。
 * appendChild 那一拍内 connectedCallback 同步跑完（template → mount），所以返回时
 * el 引用已就绪。
 * @returns {any} 组件宿主元素（null = 宿主面不存在）
 */
function mountRoot() {
  const host = mountHost();
  if (!host) return null;
  let node = host.querySelector(':scope > nf-ask-dock');
  if (!node) {
    node = document.createElement('nf-ask-dock');
    host.appendChild(node);
  }
  root = node;
  return node;
}

/** 视口/座位变化后按同一目标重夹（拖到极限再转屏不可把面板顶出视口）。 */
function reclampSize() {
  if (!el) return;
  for (const surface of [el.askSurface, el.noteSurface]) {
    if (surface && surface.lastSize) applySize(surface, surface.lastSize.w, surface.lastSize.h);
  }
}

// ── 元素级监听（只绑一次：节点跨宿主迁移复用，重绑会叠双份）─────────────────

function wireElements() {
  el.fab.addEventListener('click', (e) => { e.stopPropagation(); toggle(); });
  // Ask 对话框内核（发送/中断钮、输入条按键与 IME、多行长高、贴底跟随/胶囊、
  // 气泡穿入输入条的中线实测）全部随内核搬进 askDialog.js —— 这里只把画布侧
  // 「窗内点击/按下不外溢」的一条补上（内核的 wire() 已挡一次，与记事本同写法）。
  dlg.wire();
  el.dock.addEventListener('click', (e) => e.stopPropagation());
  el.dock.addEventListener('pointerdown', (e) => e.stopPropagation());
  el.input.addEventListener('focus', syncSeat);
  // ── 记事本批（2026-11-05）：入口钮 / 浮窗自身的事件 ─────────────────────
  // 开合与 ask 同律：钮再点即收；窗内点击/按下不外溢（画布空白点击的收起腿只
  // 认 #canvas-content 本体，这里再挡一道，与 ask dock 同写法）。
  el.noteFab.addEventListener('click', (e) => { e.stopPropagation(); toggleNote(); });
  el.noteDock.addEventListener('click', (e) => e.stopPropagation());
  el.noteDock.addEventListener('pointerdown', (e) => e.stopPropagation());
  // 重复绑定拆迁（文本层批 2026-11-19）：以上三件（noteFab click / noteDock
  // click / noteDock pointerdown）在基线里被逐字绑了**两遍**（同一 wireElements
  // 内两组同文注释 + 同三条语句）。md 档无感（openNote 首个 await 在摘 .closed
  // 之前 ⇒ 第二拍仍读到「未开」再开一次，结果同形）；PDF 档是**功能断点**
  // （点一次 = toggle 两次 = 开又收 ⇒ 单击不开窗）。同一份 DOM 只需一次绑定，
  // 拆掉重复的第二组。
  // 纯文本草稿：write-through 防抖 250ms（输入即存，切换卡/关窗/失焦都 flush）。
  el.noteText.addEventListener('input', noteInputChanged);
  el.noteText.addEventListener('blur', flushNote);
  // 持久化缺陷批：同浏览器多标签页直通（另一标签写同一文件 ⇒ 本页未编辑即采纳）。
  // 浏览器原生 storage 事件只在**其它**标签页写时派发，本页自己写不回流，无回环。
  window.addEventListener('storage', onNoteStorage);
}

/** 全局监听（每次连入登记；断开由基座 ctx.on 自动拆——迁移不留双份）。 */
function wireGlobals(ctx) {
  // 收起三通路之二：Esc。（输入行为包批：组字期 Esc = 输入法取消候选——键属
  // 输入法，不收起 dock；键位契约与主会话一致——主会话 Esc 同样让渡组字键。）
  // 记事本批：两个浮窗同一段判据，开着的那个先收——组字态取**各自**的输入面。
  ctx.on(document, 'keydown', (e) => {
    if (!el) return;
    const composer = isNoteOpen() ? el.noteText : el.input;
    if (isImeComposing(e, composer)) return;
    if (e.key !== 'Escape' || !isCanvasVisible()) return;
    if (isNoteOpen()) { closeNote(); return; }
    if (isOpen()) close();
  });
  ctx.on(document, 'canvas-tab-switched', onTabSwitch);
  ctx.on(document, 'canvas-tab-closed', onTabClosed);
  // 持久化缺陷批：页面关闭/隐藏前把最后一段输入同步落本地镜像（服务端推送会随
  // 连接一起走，下次打开由「本地 ts 更新 ⇒ 回推」对账补齐，不丢字）。
  ctx.on(window, 'pagehide', () => { flushNote(); });
  ctx.on(window, 'resize', () => { syncSeat(); reclampSize(); });
  // 批⑨：手机层根页切换（nf:mobile-nav）重落可见性闸——离开 canvas 页即隐。
  ctx.on(document, 'nf:mobile-nav', () => syncGate());
  // 批⑩：阅读器底栏挂载完成 → 座位重算（底栏入角落浮件占用集，见 syncSeat）。
  ctx.on(document, 'nf-reader-mounted', () => syncSeat());
  // 文本层批（2026-11-19）：PDF 正文可选中 ⇒ 记事本开窗时随选中页重锚
  // （`selectionchange` 覆盖鼠标/触屏/键盘三种选法；守门在 onPdfSelectionChanged
  // 内部——非 PDF 态零动作）。
  ctx.on(document, 'selectionchange', () => onPdfSelectionChanged());
  // Capture sees panel interactions even when the existing panel handlers stop bubbling.
  // Track all pointers, including those starting inside a panel, so a second finger
  // cannot dismiss it during a drag, selection, resize, or navigation gesture.
  const pointers = new Set();
  let candidate = null;
  ctx.on(document, 'pointerdown', (e) => {
    const busy = pointers.size > 0 || !e.isPrimary;
    pointers.add(e.pointerId);
    if (busy) { candidate = null; return; }
    if (e.button !== 0 || !el || !isCanvasVisible()) return;
    const target = e.target;
    if (!(target instanceof Node)) return;
    if ([el.dock, el.noteDock, el.fab, el.noteFab].some(node => node.contains(target))) return;
    if (target instanceof Element && target.closest('.composer-model-menu')) return;
    // The deck and viewport edges own pointerdown before an axis can be known.
    const edge = e.pointerType === 'touch' ? 20 : 64;
    if (e.clientX <= edge || e.clientX >= window.innerWidth - edge ||
        document.getElementById('deck-layer')?.classList.contains('live')) return;
    candidate = { id: e.pointerId, x: e.clientX, y: e.clientY, ask: isOpen(), note: isNoteOpen() };
  }, true);
  const moved = (e) => candidate && candidate.id === e.pointerId &&
    Math.hypot(e.clientX - candidate.x, e.clientY - candidate.y) > 8;
  ctx.on(document, 'pointermove', (e) => { if (moved(e)) candidate = null; }, true);
  ctx.on(document, 'pointerup', (e) => {
    pointers.delete(e.pointerId);
    if (!candidate || candidate.id !== e.pointerId) return;
    const tap = candidate;
    if (moved(e)) { candidate = null; return; }
    candidate = null;
    if (!el || !isCanvasVisible() || document.getElementById('deck-layer')?.classList.contains('live')) return;
    if (tap.ask && isOpen()) close();
    if (tap.note && isNoteOpen()) closeNote();
  }, true);
  ctx.on(document, 'pointercancel', (e) => { pointers.delete(e.pointerId); candidate = null; }, true);
  ctx.on(window, 'blur', () => { pointers.clear(); candidate = null; });
}

// ── 一次性观察器（应用级生命周期；不问组件连接态）─────────────────────────

function wireObserversOnce() {
  // 批⑨：手机层开/关（body.mobile-layer 起落）迁移组件宿主——同一对元素在
  // #canvas-panel（absolute 锚面板）与 body（fixed 钉视口）间搬移。搬的是
  // `<nf-ask-dock>` 本身；基座的断开/连入走「同一对节点」路径（见 template），
  // 因此尺寸/转录/流式气泡/监听全部原样保留。
  if (typeof MutationObserver === 'function') {
    let mobileOn = document.body.classList.contains('mobile-layer');
    new MutationObserver(() => {
      const now = document.body.classList.contains('mobile-layer');
      if (now === mobileOn || !root) return;
      mobileOn = now;
      const host = mountHost();
      if (host && root.parentElement !== host) host.appendChild(root);
      syncGate();
      syncSeat();
      reclampSize(); // 层切换 = 钉位/视口语境变化，已拖过的尺寸按新上下限重夹
    }).observe(document.body, { attributes: true, attributeFilter: ['class'] });
  }
  if (typeof ResizeObserver === 'function') {
    // 画布开合（宽度过渡）会移动右下角座位——面板尺寸变化即重算。
    const panel = document.getElementById('canvas-panel');
    if (panel) new ResizeObserver(() => syncSeat()).observe(panel);
    // 气泡穿入输入条批（作者令 2026-11-05 16:50「气泡消息要能从输入框底下穿过，
    // 截止位置为输入框中间部分」）的中线实测（`--ask-under = 输入条高 / 2`）随
    // 「Ask 对话框内核」搬进 askDialog.js 的 wire()——单点一份，两个消费者同律。
  }
  if (typeof MutationObserver === 'function') {
    // 排布批③：角落圆钮簇晚于切卡事件挂载（readFile 异步渲染腿把查找/源码钮
    // 插进 pane）——文档树 childList 观察兜底重算座位（rAF 合帧，一帧至多一
    // 趟；座步行写入幂等同值，无回环面）。
    let seatRaf = 0;
    new MutationObserver(() => {
      if (!document.body.classList.contains('mobile-layer') || seatRaf) return;
      seatRaf = requestAnimationFrame(() => { seatRaf = 0; syncSeat(); });
    }).observe(document.body, { childList: true, subtree: true });
  }
  onDisconnect(() => {
    for (const s of sessions.values()) {
      settlePendingAskOpen(s, true);
      s.openPromise = null;
      if (s.busy || s.turn?.inflight) {
        // 已发出、未收到任何回执 ⇒ 事实是「结果未知」（不是失败、也不是未发出）。
        // 判据由 js/askTurnState.js 单点消费（unverified 态），本文件只落事实。
        const t = s.turn || turnOf(s);
        if (t.inflight && !t.queued) t.unconfirmed = true;
        // Keep s.askBufferedText across transient disconnects: if the stream resumes before
        // `done`, new deltas concatenate into the same bubble; if `askState` replay shows the
        // turn already finished, reconcileAfterReplay/case 'state' clears the stale buffer.
      }
    }
    syncTurnStatus();
  });
  onReconnect(() => {
    const cur = isOpen() ? activeSession() : null;
    for (const s of sessions.values()) {
      s.stateSent = false;
      s.bound = false;
      s.openPromise = null;
    }
    // 能自动恢复就必须自动恢复（作者令 2026-12-05「重连后要自动核对」）：把仍处
    // 「结果未知」的会话拉一次**权威回放**（askOpen 只重放绑定 + askState 回放，
    // 不重发提问）——回放落地后由 reconcileAfterReplay 落真实终态，核对不了才留提示。
    for (const s of sessions.values()) {
      const unconfirmed = !!(s.turn && s.turn.inflight && s.turn.unconfirmed);
      if (s === cur) askOpen(s, { force: true });
      else if (unconfirmed) askOpen(s);
      if ((s === cur || s.recoveryUnknown || unconfirmed) && s.sid) requestAskStatus(s);
    }
    syncTurnStatus();
    // 持久化缺陷批：断连期间没推上去的记事本编辑在重连后补推（含「本机离线写过
    // 内容」这一常见形态——不补推就等于那个文件在引擎侧永远是空的）。
    resyncNotesAfterReconnect();
  });
}

/**
 * 组件挂载钩子（基座在 connectedCallback 里调用；宿主迁移时也会再进一次）。
 * @param {any} host 组件宿主 `<nf-ask-dock>`（实例方法面挂在这里）
 * @param {any} ctx 基座实例上下文（ctx.on 登记的监听随断开自动拆）
 */
function onMount(host, ctx) {
  root = host;
  // 对外方法面：**只此三个**（语义 = 原 open / close / syncToActiveTab）。
  // 内部结构（类名/节点）不出组件门——外部一律走这三条腿。
  host.open = open;
  host.close = close;
  host.syncSession = syncToActiveTab;
  const reattached = wired; // 二次连入 = 宿主迁移（手机层 ↔ 桌面层）
  if (!wired) {
    wired = true;
    wireObserversOnce();
  }
  wireGlobals(ctx);
  if (!reattached) {
    // 持久化缺陷批：首挂即恢复尺寸偏好（记事本面；ask 面的恢复腿随尺寸状态机
    // 进了内核 openDom —— 两档同一条腿，见 askDialog.js 的 sizeSurface 注）。
    restoreSize(el.noteSurface);
    syncSeat();
    syncTurnStatus(); // 状态可见性批：首挂即落一次（默认空闲 = 状态行隐藏）
    renderHandoff(); // ask-scope 批：转交状态行随同一条重投影腿（同一份会话事实）
    return; // 首挂：与改前 mount() 尾部逐字同义
  }
  // 宿主迁移后补一拍（同一批节点、同一份会话状态；全部幂等）
  syncGate();
  syncUnreadDot();
  syncSeat();
  reclampSize();
  if (isOpen()) {
    dlg.render();
    dlg.snapCol(); // ask-stream-ui：宿主迁移前若已贴底，迁移后保持贴底（改前 render 自带钉底同义）
  }
  dlg.setTurnChrome(activeSession());
    syncTurnStatus(); // 状态可见性批：宿主迁移后重投影（同一份回合事实，零重建）
    renderHandoff(); // ask-scope 批：转交状态行随同一条重投影腿
}

// 组件注册（light DOM；tag 必须 nf- 前缀，由 component.js.define 硬闸）。
define({ tag: 'nf-ask-dock', template, mount: onMount });

function isCanvasVisible() {
  return document.body.classList.contains('canvas-open');
}

// ── 可见性闸（作者缺陷报 2026-10-29「Askmode怎么在插件面板里也有？」）──────
// 入口钮（连带 dock）只在文件型标签页在场：active entry 携 absPath = 有真实
// 文件 backing 的 canvas tab。插件面板/工具面板/图谱等非文件型 surface 零挂
// 载零残留——.gate-off = display:none（出布局出命中盒，非视觉弱化）。闸随
// syncToActiveTab 每拍落位：切卡/关卡/批量恢复的 active 变更全经 setActiveTab
// → canvas-tab-switched（或 canvas-tab-closed）事件到齐，初始无卡态同样吃闸。
// md/html 类型硬约束闸（设计稿 §2；作者 2026-10-29 11:46 自裁）：currentFile
// 赋值处即过滤非白名单扩展名——非 md/html 文件 tab 与插件面板同待遇（入口
// 不挂/隐藏，双层防呆之后端 isAskable 拒答）；白名单单点 = mdHtmlGate.js。
let extraBrFab = null;

export function syncBrFabGroup() {
  if (!el || !el.fabGroup) return;
  const mobile = document.body.classList.contains('mobile-layer');
  const mobilePageOk = !mobile ||
    !!(typeof window !== 'undefined' && (/** @type {any} */ (window)).__nfMobileNav
      && (/** @type {any} */ (window)).__nfMobileNav.top === 'canvas');
  if (extraBrFab && extraBrFab.parentElement !== el.fabGroup) {
    el.fabGroup.appendChild(extraBrFab);
  }
  const allBtns = [el.fab, el.noteFab, extraBrFab].filter(Boolean);
  const visibleBtns = allBtns.filter((btn) => {
    if (btn === extraBrFab && !mobilePageOk) return false;
    return !btn.hidden && !btn.classList.contains('gate-off');
  });
  const count = visibleBtns.length;
  el.fabGroup.classList.toggle('gate-off', count === 0);
  el.fabGroup.classList.toggle('is-single', count === 1);
  el.fabGroup.classList.toggle('is-pill', count >= 2);
  el.fabGroup.classList.toggle('action-pill-group', count >= 2);
  for (const btn of allBtns) {
    btn.classList.toggle('stand-fab-pill-btn', count >= 2);
    if (btn === extraBrFab) {
      btn.classList.toggle('g2-fab', count === 1);
    }
  }
}

export function setCanvasBrExtraFab(btn) {
  if (extraBrFab && extraBrFab !== btn && extraBrFab.parentElement === el?.fabGroup) {
    extraBrFab.remove();
  }
  extraBrFab = btn || null;
  if (el?.fabGroup && extraBrFab && extraBrFab.parentElement !== el.fabGroup) {
    el.fabGroup.appendChild(extraBrFab);
  }
  syncBrFabGroup();
}

function syncGate() {
  if (!el) return;
  const mobile = document.body.classList.contains('mobile-layer');
  // 批⑨：手机层 FAB 只在 canvas 页在场时亮——active 文件卡不因根页切换而
  // 变，缺本闸聊天根/工作台根会浮一颗无上下文对话钮。
  const mobilePageOk = !mobile ||
    !!(typeof window !== 'undefined' && (/** @type {any} */ (window)).__nfMobileNav
      && (/** @type {any} */ (window)).__nfMobileNav.top === 'canvas');
  const off = !currentFile || readerPanelOpen || !mobilePageOk;
  el.fab.classList.toggle('gate-off', off);
  el.dock.classList.toggle('gate-off', off);
  // 记事本批：同一闸同一拍（入口钮 + 窗一起摘——非文件卡/阅读面板开/非 canvas 页
  // 零残留；`.ask-fab.gate-off` / `.ask-dock|.note-dock.gate-off` 三条既有规则覆盖）。
  el.noteFab.classList.toggle('gate-off', off);
  el.noteDock.classList.toggle('gate-off', off);
  syncBrFabGroup();
  if (!off) syncNoteSeed(); // P2 续批④：入场可见拍重测种子落点（gate 摘后 rect 才有效）
}

// ── 阅读器面板让位（阅读器 P1 批，设计稿 §2.2：阅读菜单/TOC 抽屉开时 ──────
// ask-fab 与角落圆钮簇让位隐藏）——readerChrome.js 派发 nf-reader-panel-toggle
// （detail.open）；闸与可见性闸合成：syncGate off = 非文件卡 或 阅读面板开。
// 面板关/切书由 chrome 的对应 false 事件复位（其卸载路径必发）。
let readerPanelOpen = false;
document.addEventListener('nf-reader-panel-toggle', (e) => {
  const d = (/** @type {CustomEvent<{open?: boolean}>} */ (e)).detail;
  readerPanelOpen = !!(d && d.open);
  syncGate();
});

function syncToActiveTab() {
  const entry = activeCanvasEntry();
  // 可问面硬闸在赋值处生效（批⑩ 2026-10-31：md/html + 电子书 epub/mobi/azw3；
  // §7-A4 同律）：非白名单扩展名 = 视同非文件卡（''）。
  const file = entry && entry.absPath && isAskableFile(entry.absPath) ? entry.absPath : '';
  const device = entry?.device || '';
  const identity = `${device}\0${file}`;
  const switched = identity !== `${currentFileDevice}\0${currentFile}`;
  currentFileDevice = device;
  currentFile = file;
  syncGate(); // 可见性闸每拍落位（幂等；含初始无卡态与切回文件卡复现）
    syncTurnStatus(); // 状态可见性批：切卡即重投影（新会话的回合事实与草稿各归各位）
    renderHandoff(); // ask-scope 批：切卡即随会话呈现/撤除转交事实（同一条重投影腿）
  if (!switched) { syncSeat(); return; }
  // The composer DOM is shared, but its turn state belongs to the active file.
  dlg.setTurnChrome(activeSession());
  dlg.syncMedia?.();
  dlg.removeTyping();
  syncNoteForFile(); // 记事本批：切卡即切记事本（每文件一份草稿；旧草稿先 flush）
  syncUnreadDot(); // 通知点随 active session 的未读态落位（绿点只在有未读时显示）
  if (isOpen()) {
    if (currentFile) {
      dlg.render();
      dlg.snapCol(); // ask-stream-ui：切会话 = 新视图从底起读（旧会话的 latch/计数不带入）
      // 切卡即切 session（作者令⑦）：新文件的会话未回放过 → 即刻 askOpen
      // （绑定 + 历史回放；服务端为权威，重复帧幂等）。
      ensureActiveSession().then((loaded) => {
        if (isOpen() && loaded && !loaded.bound && currentFile) askOpen(loaded, { force: true });
      }).catch(() => {});
    } else close();
  }
  syncSeat();
}

function onTabSwitch(e) {
  const id = e.detail && e.detail.id;
  if (id) { syncToActiveTab(); }
}

function onTabClosed() {
  // 关掉的卡的 session 留在 map（服务端持久，重开同文件即复现）；活动卡变化
  // 即同步（含「最后一张关掉 → 无文件」情形）。
  syncToActiveTab();
}

// ── 座位（单行排布批 2026-11-01 作者令 16:18「功能钮靠左、ask 单独靠右，
//    一行两端对齐；对话框落在按钮行上一行」：文档工具簇已左锚化（split.css
//    .canvas-source-toggle 注）——与右缘 fab 不再同角，簇实测让位整腿退役；
//    fab 与簇行共中线。canvas 控件尺寸对齐批 2026-11-02（作者追加令 09:41）：
//    簇钮 40→48 ⇒ pane 底 16+壳底 8 → 面板系行带 [24..72]、中线 48px；fab 48
//    时 bottom = 48−24 = **24**（原 22 是 44 钮的旧中线值，中线本身不动）。
//    仍需让位的只剩通栏底栏 = 电子书阅读器 nav（fab 抬其上，输入条联动同距）。
//    移动端让位切换条同口径。）

/** 记事本种子落点对账（P2 续批④ 位置感知液态形变）：闭态种子的落点 = **note
 *  入口钮圆心**（stand-dev 插件包 `references/frontend/apple-design-language.md` §5.2「起点取被操作真实控件的 rect 中心」；
 *  改前种子恒 `translateY(…)` 只落 dock 右下角正下方 = ask 钮位——note 钮在
 *  ask 钮左邻一格，形变起手读作「ask 钮长出记事本」）。两条位移以**实测 rect**
 *  派生写进 --note-seed-dx/--note-seed-dy（座位 fixed/absolute、epub 阅读器
 *  让位抬升、safe-area 档、钮距档变化全部跟随）；CSS 闭态 transform 消费这两
 *  条变量（缺省 fallback = token 公式，见 ask.css 同批注）。钮不可见（gate-off
 *  /display:none）读数退化，跳过不写（保留上一次有效值或 fallback）；deck 整
 *  面板缩放属瞬态舞台态，不在对账集。 */
function syncNoteSeed() {
  if (!el) return;
  const fabR = el.noteFab.getBoundingClientRect();
  const dockR = el.noteDock.getBoundingClientRect();
  if (!(fabR.width > 0 && fabR.height > 0) || !(dockR.width > 0 && dockR.height > 0)) return;
  const seed = parseFloat(getComputedStyle(el.noteDock).getPropertyValue('--ask-seed-size'));
  const half = (Number.isFinite(seed) && seed > 0 ? seed : 48) / 2;
  const dx = (fabR.left + fabR.width / 2) - (dockR.right - half);
  const dy = (fabR.top + fabR.height / 2) - (dockR.bottom - half);
  el.noteDock.style.setProperty('--note-seed-dx', dx.toFixed(1) + 'px');
  el.noteDock.style.setProperty('--note-seed-dy', dy.toFixed(1) + 'px');
}

function syncSeat() {
  if (!el) return;
  const mobile = document.body.classList.contains('mobile-layer');
  if (mobile) {
    // 批⑨：手机层 = body 级 fixed（ask.css 移动档钉位：底 dock 上方），
    // 面板锚让位计算整腿退役。
    // 批⑩：活动卡挂电子书阅读器时，底栏 ⋯ 右端与 fab 同角——fab 抬到底栏
    // 上方（nf-reader-mounted 触发本重算；reader-p1 移动触滑腿实证拦截）；
    // 输入条跟随同距（单行排布批 2026-11-01：dock 一并抬，钉 fab 上方）。
    const pane = document.querySelector('.canvas-tab-pane.active');
    const nav = pane && (/** @type {HTMLElement|null} */ (pane.querySelector('.epub-reader-nav')));
    if (nav && nav.offsetParent !== null) {
      const nr = nav.getBoundingClientRect();
      if (nr.width > 0 && nr.height > 0) {
        const fabBottom = Math.max(10, window.innerHeight - nr.top + 8);
        if (el.fabGroup) el.fabGroup.style.bottom = fabBottom + 'px';
        el.dock.style.bottom = (fabBottom + 48 + 10) + 'px';
        // 记事本批：两个入口钮同一行同一中线、两个窗同一条「fab 上一行」——
        // 让位值一份，跟着 fab/dock 一起抬（不是第二套座位计算）。
        el.noteDock.style.bottom = (fabBottom + 48 + 10) + 'px';
        syncNoteSeed(); // P2 续批④：座位抬了，种子落点跟着重测
        return;
      }
    }
    // 单行排布批（2026-11-01）：文档工具簇（查找/源码/引用）左锚化后与 body 级
    // fab（右缘钉位）异侧分行零交叠——簇实测让位腿退役；fab 回 css 钉位。
    if (el.fabGroup) el.fabGroup.style.bottom = '';
    el.dock.style.bottom = '';
    el.noteDock.style.bottom = '';
    syncNoteSeed(); // P2 续批④：座位回 CSS 钉位，种子落点重测
    return;
  }
  const panel = document.getElementById('canvas-panel');
  if (!panel) return;
  const panelRect = panel.getBoundingClientRect();
  // 基准 = 与左锚文档工具簇行共中线。件3 批（2026-11-05）：中线改**实测派生**——
  // 簇钮档从 48 收敛回顶部圆钮档 40（--cv-size-circle-lg）后「面板系中线 48 − fab
  // 半高 24 = 24」这条写死的中线数学会漂 4px（T1f 共中线判据 ≤2.5px 实测 dy=4 变红）。
  // 现口径：中线 = 面板底 → 簇钮盒中线（实测），fab 底距 = 中线 − fab 半高 ⇒ 尺寸档
  // 再改也不会漂；簇钮缺席（无活动内容页签）时按 token 兜底 壳底垫 8 + 行底距 16 + 半钮高。
  const fabH = (el.fab && el.fab.getBoundingClientRect().height) || 48;
  const rowBtn = panel.querySelector('.canvas-source-toggle, .canvas-ref-select, .canvas-find-toggle');
  const rowR = rowBtn ? rowBtn.getBoundingClientRect() : null;
  const tokenSize = parseFloat(getComputedStyle(panel).getPropertyValue('--cv-size-circle-lg')) || 40;
  const rowMid = rowR && rowR.height > 0 ? panelRect.bottom - (rowR.top + rowR.height / 2) : (24 + tokenSize / 2);
  const FAB_BOTTOM_BASE = Math.max(8, Math.round(rowMid - fabH / 2));
  let bottomPx = FAB_BOTTOM_BASE;
  // 通栏底栏（可见者取最上沿）：电子书阅读器底栏——批⑩ 2026-10-31：epub/mobi/
  // azw3 可问面 fab 上阅读器页（底栏 ⋯ 钮在右端，fab 不抬必拦截其命中，
  // reader-p1 A5 实证）。左锚工具簇与右缘 fab 异侧，不再入让位实测集。
  const floats = panel.querySelectorAll('.epub-reader-nav');
  let occupied = 0;
  floats.forEach((f) => {
    const box = /** @type {HTMLElement} */ (f);
    if (!(box instanceof HTMLElement) || box.hidden || box.offsetParent === null) return;
    const r = box.getBoundingClientRect();
    if (r.width === 0 && r.height === 0) return;
    occupied = Math.max(occupied, panelRect.bottom - r.top);
  });
  bottomPx = occupied > 0 ? occupied + 12 : FAB_BOTTOM_BASE;
  panel.style.setProperty('--ask-fab-bottom', bottomPx + 'px');
  syncNoteSeed(); // P2 续批④：桌面座位重算后种子落点跟着重测
}

// ── 开合（作者令⑧：transform-origin 锚定按钮圆心，开合同一曲线）───────────

function isOpen() { return !!askFace && askFace.isOpen(); }
const closeFromOtherAsk = () => root?.close();

// ── FAB 通知点（作者令 2026-10-29「三修②」：绿点=未读通知，无未读不显示）──
// 旧口径「has-sess = 会话有过消息 → 紫点常显」退役。未读判定单点：AI/注入帧
// 到达时用户不在看着（dock 收起 ∨ 非当前文件）即记未读；打开该会话即读。
function syncUnreadDot() {
  if (!el) return;
  const s = activeSession();
  const unread = !!(s && s.unread);
  el.fab.classList.toggle('has-unread', unread);
  if (!isOpen()) el.fab.classList.toggle('pulse', unread); // pulse=未读唤回提示（已读收起不再脉动）
}

/** 组件方法 open()：打开对话框（原型 open() 的对外契约，签名不变）。 */
async function open() {
  // 非文件卡入口已被可见性闸摘除；可问面硬闸复核（批⑩ 同律：md/html +
  // 电子书扩展名白名单；§7-A4 冗余守卫双层防呆）。
  if (!currentFile || !isAskableFile(currentFile)) return;
  if (isNoteOpen()) closeNote(); // 记事本批：视图排他（两个浮窗同座位，不叠压）
  // 文本层批：PDF 的选区必须在**点钮这一拍**同步读下（await 之后的聚焦与默认
  // 动作都会把它收掉 ⇒ 再读只得到空串，预填形同虚设）。
  const selAtOpen = pdfSelection();
  const s = await ensureActiveSession();
  if (!s) return;
  s.unread = false; // 打开即读：通知点熄灭（ask 三修 2026-10-29 未读语义）
  // 尺寸偏好恢复腿：ask 面由内核 openDom 落（两档同一条腿，见 askDialog.js）；
  // 记事本面在下方 openNote 自己的恢复点。
  claimAskShell(closeFromOtherAsk);
  askFace.open();
  el.fab.classList.add('open');
  el.fab.classList.remove('pulse');
  dlg.syncMedia?.();
  dlg.render();
  dlg.snapCol(); // ask-stream-ui：开窗即读 = 从最新一条起（未读清零 + 胶囊收敛）
  // 每次开窗都重放绑定（force）：askState 回放是服务端权威对账腿——此前已绑定过的
  // 会话在服务端可能有新转录（其它设备/Mail 续聊/转交回写），开窗 = 一次对账机会；
  // 重复帧幂等，零副作用。submit 的 ensureBound 走**非 force** 路径：未绑定才发，
  // 且与在飞打开共用同一 promise（发出 askQuestion 前等 askState 回绑 = 服务端权威 sid）。
  askOpen(s, { force: true });
  if (s.sid && state.connected) requestAskStatus(s);
  prefillAskFromSelection(selAtOpen); // 文本层批：PDF 选中正文直接成为提问正文（同一组装件）
  syncTurnStatus(); // 状态可见性批：开窗即落当前状态（含「会话未连接」前置口径）
  renderHandoff(); // ask-scope 批：开窗即落当前会话的转交事实
  renderBotTargetBar();
  syncSeat();
  setTimeout(() => { try { el.input.focus(); } catch { /* detached */ } }, 260);
}

/** 组件方法 close()：收起对话框（原型 close() 的对外契约，签名不变）。 */
function close() {
  if (!el) return;
  releaseAskShell(closeFromOtherAsk);
  askFace.close();
  el.fab.classList.remove('open');
  syncTurnStatus(); // 收起即隐状态行（isOpen() 参与判定，收起点零残留）
  renderHandoff(); // ask-scope 批：收起即隐转交状态行（同一条判定腿）
  syncUnreadDot(); // 已读收起 → 点/pulse 不亮；有未读 → pulse 提示（仅未读时）
}

function toggle() {
  if (isOpen()) close();
  else open();
}

// ── 记事本（作者令 2026-11-05 11:38；机制见头注「记事本批」）───────────────
// 与 ask 面板的三处同律，逐条对齐而非另起一套：
//   ① 开合 = 钮再点 / Esc / 画布空白点击（wireElements/wireGlobals 同两条腿）；
//   ② 视图排他 = 一个座位只坐一个浮窗（open↔openNote 互相先收对方）；
//   ③ 可见性闸 = 同一 syncGate 同一拍（非文件卡/阅读面板开/非 canvas 页一起摘）。
// 语义 = **每个文件一份纯文本草稿**（sid = sha256(absPath) 前 8 hex，与 ask 同式）。
//
// ══ 持久化缺陷批（2026-11-05 修，作者报障「Canvas Note 记录的内容会丢」）══
// 改前实测结论（见批报告复现表）：**内容只落 localStorage，引擎侧零写点**——
//   写点 = flushNote → localStorage.setItem(`<brand>_note:<sid>`)；读点 = openNote
//   → localStorage.getItem(同键)。字面上「写盘」了，但介质是「按 origin × 设备」
//   的易失层：换浏览器/换设备/换 origin（localhost ↔ 127.0.0.1、换端口、手机层
//   在另一台设备上）一律读不到，清站点数据即彻底丢失 —— 这是「没做到随文件」的
//   语义缺口，不是偶发 bug。
// 改后两层（真源 + 镜像）：
//   ① 本地镜像（localStorage，同步、零延迟、离线可读）= 快显层，不是真源；
//   ② 引擎侧真源（WS `askNoteGet`/`askNotePut` → `<dataRoot>/ask/notes/<sid>.md`，
//      单点 core/ask/AskNotes.scala）= 跨设备/跨浏览器/跨引擎重启的权威层。
// 读序：先画本地镜像（不等网络）→ 发 askNoteGet 对账；写序：镜像立即写 +
// 服务端防抖 300ms 推送（人手打字频率，不必每击键一趟）。
// 冲突判据（多标签页/多设备）：本地写时刻（`note:ts:<sid>` 单键）vs 服务端
// mtime —— 服务端更新且本地无未落盘编辑 ⇒ 采纳服务端；本地更新（离线写入没推
// 上去）⇒ 回推服务端；**平局取服务端**（与 ask 转录「服务端为权威」同律）。
// 同浏览器多标签页另有 `storage` 事件直通（本地无脏编辑即采纳对端写入）。
// 降级可读（禁静默）：本地写失败（隐私模式/quota）或引擎断连时，窗内状态行
// 直说事实（见 NOTE_STATUS_TEXT），不再「静默当作存好了」。

const NOTE_STORE_PREFIX = 'note:';
/** 本地写时刻（与正文分键：正文值保持纯字符串 —— 旧键原样可读，迁移零义）。 */
const NOTE_TS_PREFIX = 'note:ts:';
/** 服务端推送防抖（人手打字频率；关窗/切卡/失焦都立即 flush+推）。 */
const NOTE_PUSH_DELAY_MS = 300;

/** 状态行文案（事实句：只描述存储面状态与后果；空串 = 不显示）。 */
const NOTE_STATUS_TEXT = {
  'mirror-off': '本地缓存不可用：内容随引擎保存',
  unsaved: '引擎未连接：内容只在本机',
  'no-store': '存储不可用：关窗后内容会丢',
  'too-large': '超出单条上限（256 KB），未保存到引擎',
  'read-failed': '读取失败，本地草稿已保留，未写入引擎',
  conflict: '记事本存在冲突：本地草稿和引擎版本均已保留',
};

/** 读某文件的本地镜像（无/坏/私密模式 ⇒ 空；与 ask 转录持久同一降级口径）。 */
function loadNoteLocal(sid) {
  if (!sid) return { text: '', ts: 0 };
  try {
    const text = localStorage.getItem(key(NOTE_STORE_PREFIX + sid)) || '';
    const raw = localStorage.getItem(key(NOTE_TS_PREFIX + sid));
    const ts = raw ? Number(raw) : 0;
    return { text, ts: Number.isFinite(ts) ? ts : 0 };
  } catch { return { text: '', ts: 0 }; }
}

/** 读正文（短签名保留：调用方只要文本时不必解构）。 */
function loadNote(sid) { return loadNoteLocal(sid).text; }

/** 写本地镜像（正文 + 写时刻；空文本 = 删两键，不留空壳）。
 *  @returns {boolean} 是否写成功（false ⇒ 调用方落可读降级状态，不静默） */
function persistNoteLocal(sid, text, ts) {
  if (!sid) return false;
  try {
    if (text) {
      localStorage.setItem(key(NOTE_STORE_PREFIX + sid), text);
      localStorage.setItem(key(NOTE_TS_PREFIX + sid), String(ts || Date.now()));
    } else {
      localStorage.removeItem(key(NOTE_STORE_PREFIX + sid));
      localStorage.removeItem(key(NOTE_TS_PREFIX + sid));
    }
    return true;
  } catch { return false; }
}

/** 窗内状态行（可读降级）：kind = '' 隐藏；其余见 NOTE_STATUS_TEXT。 */
function setNoteStatus(kind) {
  noteStatus = kind || '';
  if (!el || !el.noteStatus) return;
  const text = NOTE_STATUS_TEXT[noteStatus] || '';
  el.noteStatus.textContent = text;
  el.noteStatus.hidden = !text;
}

/** 引擎侧真源：读（对账回包 = consumeFrame 的 askNoteState）。 */
function requestNote(sid) {
  if (!sid) return;
  sendWs({ type: 'askNoteGet', sessionId: sid });
}

// Draft text and its base are persisted together, including an empty unsent clear.
const NOTE_DRAFT_PREFIX = 'note:draft:';
function saveNoteEntry(sid, entry) {
  try {
    localStorage.setItem(key(NOTE_DRAFT_PREFIX + sid), JSON.stringify({ text: entry.text, version: entry.version, dirty: entry.dirty, held: entry.held, remote: entry.remote || null }));
    return persistNoteLocal(sid, entry.text);
  } catch { return false; }
}
function noteEntry(sid) {
  if (!noteEntries.has(sid)) {
    let saved = null;
    try { saved = JSON.parse(localStorage.getItem(key(NOTE_DRAFT_PREFIX + sid)) || 'null'); } catch { /* unavailable mirror */ }
    const valid = saved && typeof saved.text === 'string';
    noteEntries.set(sid, { text: valid ? saved.text : loadNote(sid), dirty: valid ? !!saved.dirty : !!loadNote(sid), version: valid && typeof saved.version === 'number' ? saved.version : null, timer: 0, flight: null, readFailed: false, held: !!(valid && saved.held), remote: valid ? saved.remote : null });
  }
  return noteEntries.get(sid);
}
/** Input handler body（命名函数：可执行测试切片可直接驱动它，不依赖事件绑定）。 */
function noteInputChanged() {
  if (pdfMode) {
    // PDF 态：脏标 + 页锚状态行即时重投影，防抖后落盘（关窗/失焦/切页立即 flush）。
    pdfNote.text = el.noteText.value;
    pdfNote.dirty = true;
    renderPdfNoteStatus({ page_verified: pdfNote.parsed });
    if (pdfNoteTimer) clearTimeout(pdfNoteTimer);
    pdfNoteTimer = setTimeout(() => { pdfNoteTimer = 0; flushPdfNote(); }, 400);
    return;
  }
  if (noteSid) { const entry = noteEntry(noteSid); entry.text = el.noteText.value; entry.dirty = true; saveNoteEntry(noteSid, entry); }
  if (noteTimer) clearTimeout(noteTimer);
  noteTimer = setTimeout(() => { noteTimer = 0; flushNote(); }, 250);
}
/** 重连后的记事本对账（命名函数：清 flight、把离线脏稿重新读一遍再补推）。 */
function resyncNotesAfterReconnect() {
  for (const [sid, entry] of noteEntries) { entry.flight = null; if (entry.dirty) requestNote(sid); }
}
function showNoteConflict(sid) {
  if (sid !== noteSid || !el || !el.noteStatus) return;
  const entry = noteEntry(sid);
  setNoteStatus('conflict');
  if (!entry.remote) return;
  const preview = document.createElement('pre');
  preview.textContent = entry.remote.text || tt('（服务端已清空）', '(Cleared on server)');
  const mine = document.createElement('button');
  mine.type = 'button'; mine.textContent = tt('保留本地', 'Keep local');
  const theirs = document.createElement('button');
  theirs.type = 'button'; theirs.textContent = tt('使用服务端', 'Use server');
  mine.addEventListener('click', () => resolveNoteConflict(sid, 'local'));
  theirs.addEventListener('click', () => resolveNoteConflict(sid, 'remote'));
  el.noteStatus.append(preview, mine, theirs);
}
function resolveNoteConflict(sid, choice) {
  const entry = noteEntry(sid);
  if (!entry.held || !entry.remote) return;
  const remote = entry.remote;
  if (choice === 'remote') { entry.text = remote.text; entry.dirty = false; }
  else if (choice === 'local') entry.dirty = true;
  else return;
  entry.version = remote.version; entry.held = false; entry.remote = null;
  saveNoteEntry(sid, entry);
  if (sid === noteSid && el) { el.noteText.value = entry.text; setNoteStatus(''); }
  if (entry.dirty) scheduleNotePush(sid, entry.text, 0);
}
function scheduleNotePush(sid, text, delay) {
  if (!sid) return;
  const entry = noteEntry(sid);
  entry.text = text; entry.dirty = true;
  saveNoteEntry(sid, entry);
  if (entry.timer) clearTimeout(entry.timer);
  entry.timer = setTimeout(() => {
    entry.timer = 0;
    if (entry.version === null || entry.readFailed || entry.held || entry.flight) return;
    const writeId = String(++noteWriteSequence);
    entry.flight = { writeId, text: entry.text };
    if (!sendWs({ type: 'askNotePut', sessionId: sid, text: entry.text, baseVersion: entry.version, writeId }) && sid === noteSid) setNoteStatus('unsaved');
  }, typeof delay === 'number' ? delay : NOTE_PUSH_DELAY_MS);
}
function flushNote() {
  if (pdfMode) { flushPdfNote(); return; }
  if (noteTimer) { clearTimeout(noteTimer); noteTimer = 0; }
  if (!el || !notePath || !noteSid) return;
  const entry = noteEntry(noteSid);
  if (!entry.dirty) return;
  entry.text = el.noteText.value;
  noteLocalOk = saveNoteEntry(noteSid, entry);
  scheduleNotePush(noteSid, entry.text);
  if (!noteLocalOk) setNoteStatus('mirror-off');
}
function applyServerNote(msg) {
  const sid = msg.sessionId || '';
  if (!sid || !noteEntries.has(sid)) return;
  const entry = noteEntry(sid);
  if (msg.error || typeof msg.version !== 'number' || typeof msg.text !== 'string') {
    entry.readFailed = true;
    if (sid === noteSid) setNoteStatus('read-failed');
    return;
  }
  if (entry.version !== null && msg.version < entry.version) return;
  entry.readFailed = false;
  if (entry.text !== msg.text && (entry.held || (entry.dirty && (entry.version === null || entry.version !== msg.version)))) {
    entry.held = true;
    entry.remote = { text: msg.text, version: msg.version };
    saveNoteEntry(sid, entry); showNoteConflict(sid); return;
  }
  entry.version = msg.version;
  if (entry.dirty && entry.text !== msg.text) { saveNoteEntry(sid, entry); scheduleNotePush(sid, entry.text, 0); return; }
  entry.dirty = false; entry.held = false; entry.remote = null; entry.text = msg.text;
  saveNoteEntry(sid, entry);
  if (sid === noteSid && el) { el.noteText.value = msg.text; setNoteStatus(''); }
}
function applyNoteAck(msg) {
  const sid = msg.sessionId || '';
  const entry = noteEntries.get(sid);
  if (!entry || !entry.flight || msg.writeId !== entry.flight.writeId) return;
  const sent = entry.flight.text;
  entry.flight = null;
  if (msg.ok && typeof msg.version === 'number') {
    entry.version = msg.version;
    if (entry.text === sent) entry.dirty = false;
    saveNoteEntry(sid, entry);
    if (entry.dirty) scheduleNotePush(sid, entry.text, 0);
    if (sid === noteSid) setNoteStatus('');
  } else if ((msg.error === 'conflict' || msg.error === 'version-required') && typeof msg.version === 'number' && typeof msg.text === 'string') {
    // 迟到/同一文本的回执：服务端已经是我们要写的文本（例：显式选了服务端副本后，
    // 在途写的 conflict 回执才到；或未知基线的旧页面对上了同一文本）⇒ 无需再让用户
    // 选择，直接采纳该版本。文本不同才保留两边并展示选择。
    if (msg.text === entry.text) {
      entry.version = msg.version; entry.dirty = false; entry.held = false; entry.remote = null;
      saveNoteEntry(sid, entry);
      if (sid === noteSid) setNoteStatus('');
    } else {
      entry.held = true; entry.remote = { text: msg.text, version: msg.version };
      saveNoteEntry(sid, entry); showNoteConflict(sid);
    }
  } else {
    if (msg.error === 'read-failed') entry.readFailed = true;
    if (sid === noteSid) setNoteStatus(msg.error === 'too-large' ? 'too-large' : msg.error === 'read-failed' ? 'read-failed' : 'unsaved');
  }
}
function onNoteStorage(e) {
  if (!el || !noteSid || e.key !== key(NOTE_STORE_PREFIX + noteSid)) return;
  const entry = noteEntry(noteSid);
  if (!entry.dirty && !entry.flight) requestNote(noteSid);
}

function isNoteOpen() { return !!el && !el.noteDock.classList.contains('closed'); }

/** 打开记事本（与 ask 同一条开合曲线：摘 .closed 即入场）。 */
async function openNote() {
  if (!currentFile || !isAskableFile(currentFile)) return;
  if (isOpen()) close(); // 视图排他（同座位只坐一个浮窗）
  if (isPdfFile(currentFile)) {
    // PDF 态：同一扇窗，内容是「当前页（或选中页）的备注」。通用档的
    // notePath/noteSid 一并置空 ⇒ 两套数据面永不串写。
    pdfMode = true;
    notePath = ''; noteSid = '';
    // 旧文件（或上一拍）的脏稿先落 —— 必须在清台/换 sha 之前（否则清成空稿写回）。
    flushPdfNote();
    if (pdfNote.path !== currentFile) { pdfReset(); el.noteText.value = ''; }
    // 点钮这一拍的选区（同步读：任何 await 之后 mousedown/聚焦都会把它收掉）。
    const selAtOpen = pdfSelection();
    restoreSize(el.noteSurface); // 尺寸偏好同一恢复腿
    syncNoteSeed();
    el.noteDock.classList.remove('closed');
    el.noteFab.setAttribute('aria-pressed', 'true');
    syncSeat();
    await openPdfNote(selAtOpen);
    setTimeout(() => { try { el.noteText.focus(); } catch { /* detached */ } }, 260);
    return;
  }
  const path = currentFile;
  const sid = await ensureSid(path);
  if (!sid || currentFile !== path) return; // 派生期间切卡/关卡：让 syncNoteForFile 收口
  notePath = path;
  noteSid = sid;
  const entry = noteEntry(sid);
  el.noteText.value = entry.text; // ① 本地镜像先上台（不等网络）
  if (entry.held) showNoteConflict(sid); else setNoteStatus(noteLocalOk ? '' : 'mirror-off');
  requestNote(sid); // ② 引擎侧真源对账（回包 = consumeFrame 的 askNoteState）
  restoreSize(el.noteSurface); // ③ 尺寸偏好（与 ask 同一条恢复腿）
  syncNoteSeed(); // P2 续批④：形变起手前最后一测（落点 = 此刻 note 钮圆心）
  el.noteDock.classList.remove('closed');
  el.noteFab.setAttribute('aria-pressed', 'true');
  syncSeat();
  // 自动获得焦点（作者令「点击出来一个窗口」= 直接可写；与 ask 输入条同拍，
  // 等开合动效落定再聚，避免动效中途聚焦把首帧撑开）。
  setTimeout(() => { try { el.noteText.focus(); } catch { /* detached */ } }, 260);
}

/** 收起记事本（内容已在 write-through 里，收起来只是摘类，不丢字）。 */
function closeNote() {
  if (!el) return;
  flushNote();
  syncNoteSeed(); // P2 续批④：回落种子对准此刻 note 钮（开窗期间座位可能变过）
  el.noteDock.classList.add('closed');
  el.noteFab.setAttribute('aria-pressed', 'false');
}

function toggleNote() {
  if (isNoteOpen()) closeNote();
  else openNote();
}

/** 切卡即切记事本（每文件一份草稿）：旧草稿先 flush，再按新文件的 sid 注水。 */
async function syncNoteForFile() {
  if (!el) return;
  flushNote(); // 旧态先落（pdfMode 此刻仍是上一拍的值）
  if (!currentFile) {
    // 无文件卡：清空内存面（草稿本身已按文件落盘，不丢），窗一起收。
    pdfMode = false; pdfReset();
    notePath = '';
    noteSid = '';
    el.noteText.value = '';
    closeNote();
    return;
  }
  if (isPdfFile(currentFile)) {
    // PDF 态：同一颗钮、同一扇窗，内容模型切「页锚备注」（数据面见 PdfNotes）。
    pdfMode = true;
    notePath = ''; noteSid = '';
    syncPdfNoteForFile();
    return;
  }
  pdfMode = false; pdfReset();
  const path = currentFile;
  const sid = await ensureSid(path);
  if (!sid || currentFile !== path) return; // 派生期间又切卡：以最新一拍为准
  // 串写防线（持久化缺陷批实测）：派生是异步的，这段 await 期间用户可能又敲了
  // 字（内容仍属**旧**文件）。搬 sid 之前再收一次口——否则下一拍 flush 会把旧
  // 文件的文本写进新文件的键（改前存在的跨文件串写点）。
  if (notePath && notePath !== path) flushNote();
  notePath = path;
  noteSid = sid;
  const entry = noteEntry(sid);
  el.noteText.value = entry.text;
  if (entry.held) showNoteConflict(sid); else setNoteStatus(noteLocalOk ? '' : 'mirror-off');
  requestNote(sid); // 引擎侧真源对账（每文件独立生命周期，与问答回放零同步）
}

// ── PDF 页锚备注（文本层批 2026-11-19 作者令「让 canvas 的 note 和 ask 支持
//    pdf 的阅读」）───────────────────────────────────────────────────────────
// 单源纪律：入口仍是 `.note-fab` / `.ask-fab` 两颗既有钮、仍是同一扇 `.note-dock`
// / `.ask-dock`（同一壳、同一类、同一 token），**只切内容模型**——通用档是
// 「每文件一份纯文本草稿」，PDF 档是「页锚（文档摘要 + 1 起页码）+ 该页选中摘录」。
// 数据面**复用** PDF note/ask 批已落地的 REST 域（`/api/pdf/open`、`/api/pdf/note`）
// 与 `pdf-notes/<sha256>/p%04d.json`（PdfNotes.scala）——本段不新增任何路由、帧或
// 参数；页锚与选区的**读法**收在 viewers/pdf.js 一处（`pane._nfPdfPage()`
// / `pane._nfPdfSelection()`），本文件只消费那两条读数。
// 懒解析判据原样成立：打开与读/写备注都**不触发解析**（只有 ask 腿会）。

/** 当前活动 canvas pane 且是 PDF 视口（带两条读数钩子）——否则 null。 */
function pdfPane() {
  const pane = /** @type {any} */ (activeCanvasPane());
  return pane && typeof pane._nfPdfPage === 'function' ? pane : null;
}

/** 视口当前页（1 起；钩子缺席时回落 1）。 */
function pdfCurrentPage() {
  const pane = pdfPane();
  const n = pane ? Number(pane._nfPdfPage()) : 1;
  return Number.isInteger(n) && n > 0 ? n : 1;
}

/** 本 viewer 文本层内的选区 {page, text}；层外/跨页/null 一律 null。 */
function pdfSelection() {
  const pane = pdfPane();
  if (!pane || typeof pane._nfPdfSelection !== 'function') return null;
  try { return pane._nfPdfSelection(); } catch { return null; }
}

/** 状态行直写（与通用档 `setNoteStatus(kind)` 同一条元素；PDF 事实句不打表）。 */
function writeNoteStatusLine(text) {
  noteStatus = '';
  if (!el || !el.noteStatus) return;
  el.noteStatus.textContent = text || '';
  el.noteStatus.hidden = !(text || '');
}

/** 本页选中摘录记账（见 pdfNote.snippet 注）：只有落在当前页锚且非空才收。 */
function capturePdfSnippet() {
  const sel = pdfSelection();
  if (sel && sel.page === pdfNote.page && sel.text && sel.text.trim()) { pdfNote.snippet = sel.text; return true; }
  return false;
}

/** 页锚状态行：页号 + 页界判定 + 选中摘录/保存态（全部是事实，不教学）。 */
function renderPdfNoteStatus(meta) {
  if (!pdfMode) return;
  const parts = [tt(`第 ${pdfNote.page} 页`, `p. ${pdfNote.page}`)];
  if (meta && meta.out_of_range) parts.push(tt('超出页数', 'out of range'));
  else if (meta && meta.page_verified === false) parts.push(tt('页界未验证（未解析）', 'page unverified (not parsed)'));
  capturePdfSnippet(); // 摘录随身（选区一收就不可逆）
  if (pdfNote.snippet) parts.push(tt('已带选中摘录', 'selection captured'));
  parts.push(pdfNote.dirty ? tt('未保存', 'unsaved') : tt('已保存', 'saved'));
  writeNoteStatusLine(parts.join(' · '));
}

/** REST 腿（认证头单源 = flowHelpers.authHeaders；只调既有 /api/pdf 域）。 */
async function pdfApi(path, opts = {}) {
  const res = await fetch(path, {
    ...opts,
    headers: { 'Content-Type': 'application/json', ...authHeaders(), ...(opts.headers || {}) },
  });
  let body = {};
  try { body = await res.json(); } catch { body = {}; }
  return { ok: res.ok, status: res.status, body };
}

/** 文档身份（sha256）+ 解析态 + 有备注的页集：`POST /api/pdf/open`，**不解析**。 */
async function ensurePdfDoc(path) {
  if (pdfNote.path === path && pdfNote.sha256) return true;
  const { ok, body } = await pdfApi('/api/pdf/open', { method: 'POST', body: JSON.stringify({ path }) });
  if (!ok) return false;
  pdfNote.path = path;
  pdfNote.sha256 = String(body.sha256 || '');
  pdfNote.parsed = !!body.parsed;
  const m = body.manifest || null;
  pdfNote.pageCount = m && typeof m.page_count === 'number' ? m.page_count : null;
  pdfNote.notePages = Array.isArray(body.note_pages) ? body.note_pages : [];
  return !!pdfNote.sha256;
}

/** 读某页备注（`GET /api/pdf/note`，**不解析**）并上台（代际守卫防切页竞态）。 */
async function loadPdfPage(page) {
  const path = pdfNote.path;
  const sha = pdfNote.sha256;
  if (!sha) { writeNoteStatusLine(tt('无法读取该 PDF 的身份', 'Cannot read this PDF identity')); return; }
  const seq = ++pdfNoteSeq;
  pdfNote.loading = true;
  const { ok, body } = await pdfApi(`/api/pdf/note?sha256=${encodeURIComponent(sha)}&page=${page}`);
  if (seq !== pdfNoteSeq || pdfNote.path !== path) return; // 已被更晚的一拍取代
  pdfNote.loading = false;
  if (!ok) { writeNoteStatusLine(tt('读取失败：', 'Read failed: ') + (body.error || 'unknown')); return; }
  const note = body.note || null;
  pdfNote.page = page;
  pdfNote.version = note ? Number(note.version || 0) : 0;
  pdfNote.text = note ? String(note.text || '') : '';
  pdfNote.dirty = false;
  pdfNote.snippet = ''; // 换页：摘录随页锚重置，再由本拍 live 选区补记
  if (el) el.noteText.value = pdfNote.text;
  renderPdfNoteStatus(body);
}

/** 写当前页备注：`POST /api/pdf/note`（条件写；snippet = 该页选中正文，可空）。 */
async function savePdfNote() {
  const path = pdfNote.path;
  const sha = pdfNote.sha256;
  const page = pdfNote.page;
  const text = pdfNote.text;
  if (!sha || page < 1) return;
  // 摘录 = 记账下来的本页选中（开窗/改选那一拍收的），选中已收起时仍随备注落盘。
  const snippet = pdfNote.snippet || (() => {
    const sel = pdfSelection();
    return sel && sel.page === page ? sel.text : '';
  })();
  const seq = pdfNoteSeq;
  const { ok, status, body } = await pdfApi('/api/pdf/note', {
    method: 'POST',
    body: JSON.stringify({ sha256: sha, page, text, snippet, expected_version: pdfNote.version }),
  });
  if (seq !== pdfNoteSeq || pdfNote.path !== path) return;
  if (status === 409) {
    pdfNote.version = Number(body.current_version || 0);
    pdfNote.dirty = true;
    writeNoteStatusLine(tt(`冲突：第 ${page} 页备注已被他处修改（当前版本 ${pdfNote.version}）——重开本窗读回`,
      `Conflict: p.${page} changed elsewhere (version ${pdfNote.version}) — reopen to reload`));
    return;
  }
  if (!ok) {
    pdfNote.dirty = true;
    writeNoteStatusLine(tt('保存失败：', 'Save failed: ') + (body.error || 'unknown'));
    return;
  }
  pdfNote.version = Number(body.version || 0);
  if (Array.isArray(body.note_pages)) pdfNote.notePages = body.note_pages;
  renderPdfNoteStatus({ page_verified: pdfNote.parsed });
}

/** 脏稿落盘（防抖 / 关窗 / 失焦 / 切页四个触发点同一条腿）。 */
function flushPdfNote() {
  if (pdfNoteTimer) { clearTimeout(pdfNoteTimer); pdfNoteTimer = 0; }
  if (!el || !pdfNote.path || !pdfNote.dirty || pdfNote.loading) return;
  pdfNote.text = el.noteText.value;
  pdfNote.dirty = false;
  void savePdfNote();
}

/** 打开记事本（PDF 态）：按「选中页 ∨ 视口当前页」读回（脏稿由 openNote 先落）。
 *  `preSel` = 点钮那一拍**同步**读到的选区（此刻还在；入输入面聚焦后选区就收了）
 *  ——开窗的摘录记账必须用它，不能等回包再读 live 选区。 */
async function openPdfNote(preSel) {
  const path = currentFile;
  const loaded = await ensurePdfDoc(path);
  if (currentFile !== path) return; // 派生期间切卡：让 syncPdfNoteForFile 收口
  if (!loaded) { writeNoteStatusLine(tt('打开失败：无法读取该 PDF', 'Open failed: cannot read this PDF')); return; }
  const sel = (preSel && preSel.text && preSel.text.trim()) ? preSel : pdfSelection();
  await loadPdfPage(sel ? sel.page : pdfCurrentPage());
  if (sel && sel.text && sel.text.trim() && pdfNote.page === sel.page) {
    pdfNote.snippet = sel.text; // 开窗那一拍的选中摘录（页锚随它）
    renderPdfNoteStatus({ page_verified: pdfNote.parsed });
  }
}

/** 切卡注水（PDF 态）：窗未开 ⇒ 不取数（开窗时再读）；窗开着 ⇒ 换到新文件的
 *  页锚（旧文件的脏稿已由 syncNoteForFile 的 flushNote 收口）。 */
async function syncPdfNoteForFile() {
  pdfReset(); // 新文件：先清上一份页锚（并作废在途回包）
  if (!isNoteOpen()) return;
  const path = currentFile;
  const loaded = await ensurePdfDoc(path);
  if (!loaded || currentFile !== path) return;
  const sel = pdfSelection();
  await loadPdfPage(sel ? sel.page : pdfCurrentPage());
}

/** 离开 PDF 态：清内存面（备注本身按页落盘，不丢）。 */
function pdfReset() {
  if (pdfNoteTimer) { clearTimeout(pdfNoteTimer); pdfNoteTimer = 0; }
  pdfNoteSeq++;
  pdfNote.path = '';
  pdfNote.sha256 = '';
  pdfNote.page = 0;
  pdfNote.version = 0;
  pdfNote.text = '';
  pdfNote.dirty = false;
  pdfNote.loading = false;
  pdfNote.parsed = false;
  pdfNote.pageCount = null;
  pdfNote.notePages = [];
  pdfNote.snippet = '';
}

/** 选文 → 页锚重锚（开窗且草稿干净时才跟随；有脏稿绝不抢页）。 */
function onPdfSelectionChanged() {
  if (!pdfMode || !isNoteOpen()) return;
  const sel = pdfSelection();
  if (!sel) return;
  if (sel.page === pdfNote.page) {
    // 同页：只换摘录（此处必须记账——选区离开文本层就不可逆）。
    capturePdfSnippet();
    renderPdfNoteStatus({ page_verified: pdfNote.parsed });
    return;
  }
  if (pdfNote.dirty || pdfNote.loading) return;
  void loadPdfPage(sel.page);
}

/** 选文 → 提问正文（开窗即填；已有手写正文绝不覆盖）——与 chat 选区档同一条
 *  组装腿（selectionAsk.buildQuestion），入口仍是 `.ask-fab` 这一颗钮。 */
function prefillAskFromSelection(preSel) {
  if (!el || !isPdfFile(currentFile)) return;
  const sel = (preSel && preSel.text && preSel.text.trim()) ? preSel : pdfSelection();
  if (!sel || !sel.text || !sel.text.trim()) return;
  if (el.input.value.trim()) return;
  el.input.value = buildSelectionQuestion({ selected: sel.text, before: '', after: '' });
  el.input.style.height = 'auto';
  el.input.style.height = Math.min(el.input.scrollHeight, 120) + 'px';
}

// ── 渲染 / 落列跟随 / 思考指示 / 发送中断（抽取批 2026-11-18）──────────────
// 这四族（colAtBottom/colFollows/askPillSync/settleCol/snapCol、render/
// updateStreamingBubble、appendTyping/updateTypingText/removeTyping、submit/
// armTurn/settleTurn/stopAsk + 静默看门）**整段搬进共用件 askDialog.js**——
// 同一实现、两份实例；本文件经 `dlg.*` 驱动（canvas 档的绑定缝见 buildDialog 的
// createAskDialog cfg）。落列跟随律（贴底钉底 / 离底绝不抢滚动位 / typing 不计
// 不数）、双泡修复律（发问不预压空 ai 泡）等注释随代码一起搬走，不在此另写。

/**
 * 转交状态行（作者令「转交必须机器可读 + UI 可见，不许静默」；转交通道统一批
 * 2026-12-12 重写）。
 *
 * 数据面 = **唯一回执帧 `handoffReceipt`**（工具侧 HandoffToBotTool 单点发出；
 * 旧 ask 专属回执帧已随腿①退役）。三种态：
 *   · `delivered` ⇒ 轻量状态行「已转交 <目标 Bot 名> · 在它的会话里续聊」
 *     （作者裁定：delivered 只要状态行 + 续聊提示，不弹窗不遮内容）；
 *   · `selection_required` ⇒ 同一行内渲染**候选 Bot 点选 chips**（0 个或多个绑定
 *     Bot 时由用户点选；无绑定时候选 = 全部 Bot，绝不猜、绝不回落 default Bot）；
 *     点击走既有幂等点选腿 `POST /api/sessions/<sid>/handoff/select`
 *     （HandoffToBotTool.confirmSelection，与主会话卡同一实现），成功后本行转
 *     delivered；
 *   · 无事实 ⇒ 整行 `hidden`（零占位、零空行）。
 * 形态律：不进气泡列（气泡面仍是 user/ai 两族），不弹窗、不遮内容——面板 flex
 * 列里的一行事实。
 *
 * 写点：render() 已整段搬进共用件 askDialog.js（内核不认转交语义），故这里由
 * **canvas 档的重投影点** 调用：挂载 / 宿主迁移 / 切卡 / 开窗 / 收窗 + 收到
 * handoffReceipt（幂等，代价一次 querySelector 命中后的属性写）。这是本文件
 * `.ask-handoff` 的唯一写点。
 */
function renderHandoff() {
  if (!el || !el.handoff) return;
  const fact = (activeSession() || {}).handoff || null;
  const probe = el.handoff.hidden ? null : seamProbe();
  el.handoff.hidden = true;
  el.handoff.textContent = '';
  el.handoff.classList.remove('failed');
  if (!fact) {
    seamSettle(probe);
    return;
  }
  if (fact.status === 'selection_required') {
    const tag = h('span', { class: 'ask-handoff-tag' }, [tt('选择转交目标', 'Pick a target')]);
    const chips = h('span', { class: 'ask-handoff-chips' }, (fact.candidates || []).map((bot) => {
      const name = String(bot.name || bot.id || 'Bot');
      const chip = h('button', {
        type: 'button',
        class: 'ask-handoff-chip',
        'data-bot-id': String(bot.id || ''),
        title: bot.intro ? `${name} · ${bot.intro}` : name,
      }, [name]);
      chip.addEventListener('click', (e) => {
        e.preventDefault();
        e.stopPropagation();
        void confirmHandoffSelection(fact, bot);
      });
      return chip;
    }));
    if (!chips.childNodes.length) {
      chips.appendChild(h('span', { class: 'ask-handoff-body' }, [tt('（暂无可用 Bot）', '(no Bot available)')]));
    }
    el.handoff.append(tag, chips);
    el.handoff.hidden = false;
    seamSettle(probe);
    return;
  }
  const tagText = fact.error ? tt('转交未送达', 'Handoff failed') : tt('已转交', 'Handed off');
  const target = String(fact.botName || '').trim();
  const body = fact.error
    ? `：${fact.error}`
    : target
      ? ` ${target} · ${tt('在它的会话里续聊', 'continue in that session')}`
      : ` · ${tt('在目标会话里续聊', 'continue in the target session')}`;
  el.handoff.append(
    h('span', { class: 'ask-handoff-tag' }, [tagText]),
    h('span', { class: 'ask-handoff-body' }, [body])
  );
  if (fact.error) el.handoff.classList.add('failed');
  el.handoff.hidden = false;
  seamSettle(probe);
}

/**
 * 候选点选（幂等）：既有 `/handoff/select` 腿（服务端 = HandoffToBotTool.confirmSelection，
 * 一次性消费 + 409 重放语义）。成功 ⇒ 本会话事实转 delivered；409 ⇒ 已处理，按
 * delivered 呈现；其余 ⇒ toast error（显式可读，绝不静默）。
 */
async function confirmHandoffSelection(fact, bot) {
  const s = activeSession();
  if (!s || !s.sid) return;
  const row = el && el.handoff;
  row?.querySelectorAll('.ask-handoff-chip').forEach((chip) => {
    chip.disabled = true;
    chip.setAttribute('aria-disabled', 'true');
  });
  try {
    const res = await fetch(`/api/sessions/${encodeURIComponent(s.sid)}/handoff/select`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...authHeaders() },
      body: JSON.stringify({
        handoffId: fact.handoffId || '',
        targetBotId: bot.id || '',
        targetBotName: bot.name || '',
        taskTitle: fact.taskTitle || '',
        taskDetail: fact.taskDetail || '',
        contextRefs: Array.isArray(fact.contextRefs) ? fact.contextRefs : [],
      }),
    });
    const data = await res.json().catch(() => ({}));
    if (res.ok || res.status === 409) {
      s.handoff = {
        ...fact,
        status: 'delivered',
        candidates: [],
        botName: data.selectedBotName || bot.name || '',
        botSessionId: data.receipt?.targetSessionId || data.receipt?.botSessionId || bot.sessionId || '',
        error: '',
      };
      if (s === activeSession()) renderHandoff();
      return;
    }
    window.__showToast?.(data.error || tt('转交失败，请重试', 'Handoff failed, please retry'), 'error');
  } catch (err) {
    window.__showToast?.((err && err.message) || tt('网络错误，转交失败', 'Network error, handoff failed'), 'error');
  }
  row?.querySelectorAll('.ask-handoff-chip').forEach((chip) => {
    chip.disabled = false;
    chip.removeAttribute('aria-disabled');
  });
}

// ── 后端 WS 域（发 + 收）───────────────────────────────────────────────────

let askOpenSeq = 0;
const pendingAskOpens = new Map();

function normAskPath(p) {
  return String(p || '').trim().replace(/\\/g, '/');
}

function settlePendingAskOpen(entry, ok, requestId) {
  for (const [rid, pending] of pendingAskOpens) {
    if ((requestId && rid === requestId) || (entry && pending.entry === entry)) {
      clearTimeout(pending.timer);
      pendingAskOpens.delete(rid);
      if (pending.entry) pending.entry.openPromise = null;
      pending.resolve(ok);
    }
  }
}

function askOpen(s, opts) {
  if (!s) return Promise.resolve(false);
  const force = !!(opts && opts.force);
  if (!force && s.bound && s.stateSent) return Promise.resolve(true);
  if (!force && s.openPromise) return s.openPromise;
  if (force) settlePendingAskOpen(s, true); // 旧在飞打开按成功收口（重复帧幂等，服务端为权威）
  s.stateSent = true;
  const requestId = 'askopen-' + (++askOpenSeq);
  const sent = sendWs({
    type: 'askOpen',
    requestId,
    file: { absPath: s.absPath || currentFile, name: s.fileName, ...(s.device ? { device: s.device } : {}) },
  });
  if (!sent) return Promise.resolve(true);
  const p = new Promise((resolve) => {
    const timer = setTimeout(() => {
      pendingAskOpens.delete(requestId);
      if (s.openPromise === p) s.openPromise = null;
      resolve(true);
    }, 5000);
    pendingAskOpens.set(requestId, { entry: s, resolve, timer });
  });
  s.openPromise = p;
  return p;
}

// 发送（submit）/ typing 三件 / 中断**机制**（busy 位与中断钮让位）随「Ask 对话框
// 内核」搬进 askDialog.js（see 上方「渲染 / 落列跟随 / …」段）；本文件保留
//   · 中断**动作**（stopAsk，经 buildDialog 的 cfg.onStop 挂钩回内核停止钮）与
//     回合**事实**（s.turn）、状态行投影、失败上报（状态可见性批 2026-11-18）。

// ── 状态可见性与失败上报批（2026-11-18）：回合事实 + 单点投影 + 失败上报 ──────
// 内核管机制，本段只做三件事，且**不做任何状态判定**（判定唯一 = js/askTurnState.js）：
//   · 记录事实（s.turn：在飞 / 是否送达 / 首 token 时刻 / 已产出字数 / 失败分类 /
//     中止 / 超时 / 终态时刻）——帧事实由内核的通用挂钩 cfg.onFrame 喂进来；
//   · 重投影状态行（syncTurnStatus，唯一写点）；
//   · 失败上报单点（reportAskFailure：分类 + 就地 inline + toast error 档）。

/** 该会话的回合记录（懒建；字段语义 = js/askTurnState.js 的 askTurnState 入参）。 */
function turnOf(s) {
  if (!s) return null;
  if (!s.turn) {
    s.turn = {
      inflight: false, queued: false, sentAt: 0, firstTokenAt: 0, lastFrameAt: 0,
      chars: 0, failure: null, aborted: false, timedOut: false, settledAt: 0,
      stickyTerminal: false, activity: '', round: 0, resultPreview: '',
    };
  }
  return s.turn;
}

/**
 * 臂：该会话 turn 在飞 → 中断钮上位（机制在内核 dlg.armTurn：busy 位 + chrome；幂等）。
 * 已是在飞（流帧续臂）⇒ 只刷新 lastFrameAt / 投影响应，**不清事实**
 * （首个 token 时刻与已产出字数要跨整条流累计；清掉 = 进度面每帧归零）。
 * @param {any} s @param {{queued?: boolean, sentAt?: number}} [opts]
 */
function armTurn(s, opts) {
  const t = turnOf(s);
  const o = opts || {};
  if (!t.inflight) {
    t.queued = !!o.queued;
    t.sentAt = o.sentAt || Date.now();
    t.firstTokenAt = 0;
    t.chars = 0;
    t.failure = null;
    t.aborted = false;
    t.timedOut = false;
    t.settledAt = 0;
    t.stickyTerminal = false;
    t.activity = '';
    t.round = 0;
    t.resultPreview = '';
  }
  t.inflight = true;
  t.lastFrameAt = Date.now();
  dlg?.armTurn(s); // 机制（busy + 中断钮让位）唯一实现在内核
  syncTurnStatus();
}

/**
 * 收：终态（机制在内核 dlg.settleTurn：busy 清 + 中断钮让位；幂等——重复终态帧/
 * 重复点击零副作用）。
 * @param {any} s
 * @param {{cancel?: boolean, timeout?: boolean, failure?: object|null}} [outcome]
 */
function settleTurn(s, outcome) {
  if (!s) return;
  const t = turnOf(s);
  const o = outcome || {};
  t.unconfirmed = false;   // 拿到终态事实 ⇒ 「未知」当场结束（不许留着未知）
  t.unconfirmedNote = '';
  t.inflight = false;
  t.queued = false;
  t.settledAt = Date.now();
  t.aborted = !!o.cancel;
  t.timedOut = !!o.timeout;
  t.failure = o.failure || null;
  t.stickyTerminal = !!o.stickyTerminal;
  dlg?.settleTurn(s); // 机制唯一实现在内核
  syncTurnStatus();
}

/** 用户点停（画布档；经 buildDialog 的 cfg.onStop 挂在内核停止钮上）：帧出口走包
 *  单点（与主会话 #stop-btn 逐字节同帧）；UI 即刻收口（主会话 stop 同律「reset UI
 *  immediately」）——typing 撤除、已生成 ai 泡保留。中止 = 「已中止」态，**不是
 *  失败**：不弹错、不落错误样式（作者令明写）。 */
function stopAsk() {
  const s = activeSession();
  if (!s || !s.busy) return;
  requestTurnInterrupt(s.sid);
  settleTurn(s, { cancel: true });
  if (isOpen()) { dlg.removeTyping(); dlg.render(); dlg.snapCol(); } // 本机动作 → 点停即钉底
}

/**
 * 失败上报**单点**（分类 → 落状态 → 就地 inline 投影 → toast error 档）。
 * 四条曾静默/易静默的路径全部汇到这里：error 帧 / askError 帧 / 静默看门超时 /
 * 帧入队失败外的显式失败。**取消不走这里**（走 settleTurn({cancel:true})）。
 *
 * 诊断线索 = classifyAskFailure() 产出的 `diagnostic`（状态码 + 脱敏后的错误摘要
 * + 耗时 + sid），落 `.ask-state-diag`，点一下复制——**凭据永不出现在这条线上**
 * （脱敏是 js/askTurnState.js 的 redactDiagnostics 单点做的，不是纪律口号）。
 *
 * @param {any} s 会话记录
 * @param {{message?: string, status?: number, name?: string, busy?: boolean,
 *   aborted?: boolean, timedOut?: boolean}} [raw] 原始事实
 */
function reportAskFailure(s, raw) {
  if (!s) return;
  const t = turnOf(s);
  const now = Date.now();
  const wsOpen = !!(state.ws && state.ws.readyState === 1);
  const failure = classifyAskFailure({
    message: raw && raw.message,
    status: raw && raw.status,
    name: raw && raw.name,
    online: typeof navigator === 'undefined' || !('onLine' in navigator) ? true : navigator.onLine,
    wsOpen: wsOpen || !!state.connected,
    busy: !!(raw && raw.busy),
    aborted: !!(raw && raw.aborted),
    timedOut: !!(raw && raw.timedOut),
    elapsedMs: t.sentAt ? now - t.sentAt : 0,
    sid: s.sid,
  });
  settleTurn(s, { failure });
  const view = lastTurnView;
  if (view && view.toast && s === activeSession()) {
    // 通知三型复用：toast 的 **error 档**（js/modal.js 单一来源的全局桥；本文件
    // 不自建样式族、不自建类型表）。可执行的下一步在就地状态行上（`.ask-state-next`），
    // toast 只承担「这一下出问题了」的即时可见性——两种型别各司其职，不重复堆字。
    if (typeof window !== 'undefined' && window.__showToast) {
      window.__showToast(view.label, view.toast);
    }
  }
}

/** 帧未送达（内核 cfg.send 返回 false ⇒ 进了 ws.js 的 pending 队列）：落「已提交
 *  排队 / 会话未连接」。改前这个返回值被当场丢弃 ⇒ 这一处境在界面上**完全不可见**。 */
function noteAskQueued(s, queued) {
  const t = turnOf(s);
  if (!t) return;
  t.unconfirmed = false;
  armTurn(s, { queued });
}

/** 最近一次投影结论（reportAskFailure 读它决定是否弹 toast——投影只读一次）。 */
let lastTurnView = null;

/**
 * 状态行投影（**唯一**写点）：事实 → askTurnState() → askStateView() → 写 DOM。
 * 本文件只在这里读一次投影；别处不许再拼状态文案（门禁 S4）。
 */
// ── 缝行显隐的列盒位移补偿（chat-scroll-dup 批 2026-12-02）─────────────────
// 状态行/转交行坐在 .ask-colwrap 与输入条之间（buildDialog 的 insertBefore），
// 显隐 = dock 高度 ±行高；dock 底锚定、列盒贴顶 ⇒ 整列位移一格（实测 26.8px，
// evidence observe-r9-askchain chainDiff：ask-dock dH=-26.8、ask-colwrap
// dTop=+26.8，列盒/输入条自身高度零变化 ⇒ measureUnder 的 inputRow 观察者不
// 触发）。上滑阅读的人在每一次显隐里看到全列内容「跳一下」（作者现场
// 「上滑的时候 消息会跳 不连贯」的几何面）。用法：改动前 seamProbe() 记列顶、
// 改动后 seamSettle(probe) 下一帧量净位移，非贴底时 scrollTop += d 把行拉回
// 原视口位；实现单源 = 内核 dlg.colShiftProbe / dlg.colShiftSettle。
function seamProbe() {
  return (dlg && dlg.colShiftProbe && isOpen()) ? dlg.colShiftProbe() : null;
}
function seamSettle(probe) {
  if (probe !== null && dlg && dlg.colShiftSettle) dlg.colShiftSettle(probe);
}

function syncTurnStatus() {
  if (!el || !el.stateLine) return;
  const s = activeSession();
  const now = Date.now();
  const turn = s ? s.turn : null;
  const turnState = askTurnState({
    connected: !!state.connected,
    open: isOpen(),
    draft: el.input ? el.input.value : '',
    turn,
    now,
  });
  // 单一投影（作者 2026-12-05 12:44：「连接中断，状态未知 … 我不知道它在干嘛」）：
  // 改前这里有一处**就地改写**——`recovering ? {...projected, label: 连接中断…}` 把
  // 单点模块的结论整段盖掉（连已判定的失败也一起盖），于是「未知」既不是失败、
  // 也说不清执行了没有。现在只在状态机里分档（unverified / unsent / failed /
  // timeout），本处零改写。
  const view = askStateView(turnState, { lang: uiLang(), turn, now });
  // 动作钮可见性跟着**状态**走：未知（要核对）、未发出（可等自动补发/手动核对）、
  // 失败与超时（重试）四处都给同一颗既有钮；未连接时禁用（此刻核对不了）。
  const actNow = view.state === ASK_STATE.UNVERIFIED || view.state === ASK_STATE.UNSENT
    || view.state === ASK_STATE.FAILED || view.state === ASK_STATE.TIMEOUT;
  el.stateRetry.hidden = !actNow;
  el.stateRetry.disabled = !state.connected;
  if (view.state === ASK_STATE.UNVERIFIED) el.stateRetry.textContent = tt('重新核对', 'Re-check');
  else el.stateRetry.textContent = tt('重试', 'Retry');
  const hint = view.hint || '';
  const diag = view.diagnostic || '';
  const isCard = view.tone === 'warn' || view.tone === 'error' || actNow;
  // 分隔符**跟随前一段**（见 ASK_SEP）：行内胶囊态有后续段才补一枚，卡片态各自成行。
  const text = (view.detail ? `${view.label} · ${view.detail}` : view.label) + ((hint || diag) && !isCard ? ASK_SEP : '');
  const hintText = hint ? hint + (diag && !isCard ? ASK_SEP : '') : '';
  const shown = !view.quiet && isOpen();
  // 缝行显隐 = 列盒整体位移一格（chat-scroll-dup 批；唯一写点即此处）：
  // 翻显隐前记列顶，同拍内子段显隐落定后由 seamSettle 下一帧统一量净位移
  // 补偿（非贴底态；贴底态不补，钉底几何归 settleCol/snapCol）。
  const wasShown = !el.stateLine.hidden;
  const shiftProbe = (wasShown !== shown) ? seamProbe() : null;
  el.stateLine.hidden = !shown;
  el.stateLine.classList.toggle('is-warn', view.tone === 'warn');
  el.stateLine.classList.toggle('is-error', view.tone === 'error');
  el.stateLine.classList.toggle('is-card', isCard);
  if (el.stateDot) el.stateDot.hidden = !isCard;
  if (el.stateText.textContent !== text) el.stateText.textContent = text;
  if (el.stateNext.textContent !== hintText) el.stateNext.textContent = hintText;
  el.stateNext.hidden = !hint;
  if (el.stateDiag.textContent !== diag) el.stateDiag.textContent = diag;
  el.stateDiag.hidden = !diag;
  if (el.stateFoot) el.stateFoot.hidden = !actNow && !diag;
  seamSettle(shiftProbe);
  lastTurnView = view;
  return view;
}

// 静默看门（改前：只 dlg.settleTurn —— 按钮还回来、界面**零痕迹**，正是作者报的
// 「失败了也没报错」那条）。现在同一条判定走失败上报单点 = 就地 inline + toast。
// 帧到即续臂（lastFrameAt 刷新），活跃流永不误收；不 server-interrupt
// （freezetimeout B2「到点只呈现，不发 interrupt」同哲学——现在连**呈现**也有了）。
// 阈值 = js/askTurnState.js 的 ASK_SILENCE_MS 单点（本文件零硬编码）。
function askSilenceWatch(now) {
  for (const s of sessions.values()) {
    const t = s.turn;
    if (t && t.inflight && now - (t.lastFrameAt || 0) > ASK_SILENCE_MS) {
      // 看门判超时 = **已确定的失败**（分类器已落 timeout 类）⇒ 走失败文案 + 重试。
      // 改前这里在 reportAskFailure 之后又补一句 reviewing=true，把已定的失败盖回
      // 「连接中断，状态未知」——作者令：断连且已确定失败 → 按既有失败文案处理。
      reportAskFailure(s, { message: 'Connection interrupted', timedOut: true });
      syncTurnStatus();
    }
  }
}
let askStatusRequestSeq = 0;
const ASK_STATUS_POLL_MS = 5000;

function requestAskStatus(s) {
  if (!s || !s.sid || !state.connected) return false;
  const requestId = 'askstatus-' + (++askStatusRequestSeq);
  s.statusRequestId = requestId;
  s.lastStatusPollAt = Date.now();
  return sendWs({ type: 'askStatusGet', sessionId: s.sid, requestId });
}

function applyAskStatusSnapshot(s, msg, opts) {
  if (!s || !msg) return;
  if (msg.requestId && s.statusRequestId && msg.requestId !== s.statusRequestId) return;
  const o = opts || {};
  const tr = turnOf(s);
  s.lastStatusPollAt = Date.now();
  const streamingActive = !o.fromSnapshot && tr.inflight && (
    !!s.askBufferedText ||
    (tr.lastFrameAt && Date.now() - tr.lastFrameAt < ASK_SILENCE_MS)
  );
  if (msg.exists === false || msg.status === 'ended') {
    if (streamingActive) return;
    if (tr.inflight || s.busy || s.recoveryUnknown) settleTurn(s);
    s.recoveryUnknown = false;
    syncTurnStatus();
    return;
  }
  if (msg.running === true) {
    const startedAt = Number(msg.startedAt) || tr.sentAt || Date.now();
    armTurn(s, { queued: false, sentAt: startedAt });
    tr.queued = false;
    tr.stickyTerminal = false;
    tr.activity = typeof msg.activity === 'string' ? msg.activity : '';
    tr.round = Number(msg.round) || 0;
    if (msg.startedAt) tr.sentAt = Number(msg.startedAt);
    if (msg.lastActivityAt) tr.lastFrameAt = Math.max(tr.lastFrameAt || 0, Number(msg.lastActivityAt));
    s.recoveryUnknown = false;
    syncTurnStatus();
    return;
  }
  if (msg.queued === true) {
    const startedAt = Number(msg.startedAt) || tr.sentAt || Date.now();
    armTurn(s, { queued: true, sentAt: startedAt });
    tr.stickyTerminal = false;
    tr.activity = typeof msg.activity === 'string' ? msg.activity : '';
    s.recoveryUnknown = false;
    syncTurnStatus();
    return;
  }
  if (msg.status === 'failed') {
    const reason = typeof msg.reason === 'string' && msg.reason ? msg.reason : 'Request failed';
    if (!o.fromSnapshot || tr.inflight || s.busy) {
      reportAskFailure(s, { message: reason });
    } else {
      const failure = classifyAskFailure({ message: reason, sid: s.sid });
      settleTurn(s, { failure, stickyTerminal: true });
      if (msg.endedAt) tr.settledAt = Number(msg.endedAt);
    }
    s.recoveryUnknown = false;
    syncTurnStatus();
    return;
  }
  if (msg.status === 'cancelled') {
    if (o.fromSnapshot || tr.inflight || s.busy || s.recoveryUnknown) {
      settleTurn(s, { cancel: true, stickyTerminal: !!o.fromSnapshot });
      if (msg.endedAt) tr.settledAt = Number(msg.endedAt);
    }
    s.recoveryUnknown = false;
    syncTurnStatus();
    return;
  }
  if (msg.status === 'completed') {
    if (!o.fromSnapshot && tr.inflight && s.askBufferedText && tr.lastFrameAt && Date.now() - tr.lastFrameAt < 2000) {
      return;
    }
    if (o.fromSnapshot || tr.inflight || s.busy || s.recoveryUnknown) {
      settleTurn(s, { stickyTerminal: !!o.fromSnapshot });
      if (msg.endedAt) tr.settledAt = Number(msg.endedAt);
      tr.resultPreview = typeof msg.resultPreview === 'string' ? msg.resultPreview : '';
    }
    s.recoveryUnknown = false;
    syncTurnStatus();
    return;
  }
  if (msg.status === 'idle') {
    if (streamingActive) return;
    if (tr.inflight || s.busy || s.recoveryUnknown) {
      settleTurn(s);
    }
    s.recoveryUnknown = false;
    syncTurnStatus();
  }
}

// 1s 一拍：既续看门，也让「已等 N 秒 / 已 N 字」与终态驻留到期（→ 空闲）跟着走，
// 并在运行中/未知态时按 5s 节流兜底轮询服务端真值。
setInterval(() => {
  const now = Date.now();
  askSilenceWatch(now);
  if (state.connected) {
    for (const s of sessions.values()) {
      if (s.sid && (s.turn?.inflight || s.recoveryUnknown) && now - (s.lastStatusPollAt || 0) >= ASK_STATUS_POLL_MS) {
        requestAskStatus(s);
      }
    }
  }
  syncTurnStatus();
}, 1000);

/**
 * 内核帧事实喂入口（通用挂钩 cfg.onFrame 的消费者；内核只报「哪一帧到了」，
 * 帧语义/上报口径收在这一处）。按**线上帧名**（msg.type）分支——内核的动作已按
 * 画布档的 frameKind 表执行（askError 与 error 同律），这里只补本文件的事实与投影。
 */
/**
 * 重连对账（作者令 2026-12-05 12:44「重连后自动核对」）：断连时**已发出、零回执**的
 * 那一步，重连后由服务端权威回放核对，**零重发提问**（askOpen 只重放绑定）。
 *
 * 判据只用回放事实（gateway/WsAskHandlers.scala:232 encodeCanvasTranscript 的口径：
 * role = user / ai / sys）：
 *   · 转录末尾是 `ai` ⇒ 这一步的回答已在服务端 ⇒ 那一步**确实执行了**，落真实终态
 *     （提示当场消失，替换为真实结果）；
 *   · 末尾仍是 `user` ⇒ 服务端侧还没产出 ⇒ **核对不了**，保留提示并把「为什么」
 *     写进诊断行（一句，可点复制）。
 * 不猜、不重发：核对不出结论就老实说核对不出来。
 * @param {any} s 会话记录 @param {any} msg askState 帧
 */
function reconcileAfterReplay(s, msg) {
  const t = s && s.turn;
  if (!t || !t.inflight || !t.unconfirmed) return;
  const msgs = msg && Array.isArray(msg.messages) ? msg.messages : null;
  if (!msgs) {
    t.unconfirmedNote = tt('回放里没有会话正文，无法核对', 'The replay carried no transcript, so it cannot be checked');
    return;
  }
  const localUsers = Array.isArray(s.msgs) ? s.msgs.filter((m) => m.role === 'user').length : 0;
  const serverUsers = msgs.filter((m) => m && m.role === 'user').length;
  const lastRole = msgs.length ? String(msgs[msgs.length - 1].role || '') : '';
  if (serverUsers >= localUsers && (lastRole === 'ai' || lastRole === 'assistant')) {
    s.askBufferedText = '';
    settleTurn(s, {});   // 回放证明执行完成 ⇒ 真实结果（不是「未知」）
    return;
  }
  t.unconfirmedNote = tt('回放里还没有这一条的回答，可能仍在生成', 'The replay has no answer for this step yet — it may still be running');
}

function onKernelFrame(kind, msg, entry) {
  switch (msg.type) {
    case 'askState': {
      if (msg.askStatus) applyAskStatusSnapshot(entry, msg.askStatus, { fromSnapshot: true });
      // 回放可能刚把回合判终（内核同一帧内 settleTurn）⇒ 重投影一拍。
      // 断连后「结果未知」的回合在这里**自动对账**（服务端回放 = 权威事实）。
      reconcileAfterReplay(entry, msg);
      syncTurnStatus();
      break;
    }
    case 'textDelta': {
      // 进度面：首个**非空** token = 「等待响应 → 正在生成」的翻相点（与
      // updateTypingText 的 dots→文本同相）；chars = 已产出量近似。续臂由事实层做
      // （已是在飞时只刷 lastFrameAt，首 token 时刻与累计字数跨整条流保留）。
      armTurn(entry);
      const tr = turnOf(entry);
      // 收到流帧即证明 pending 队列已补发成功 ⇒ 「已提交排队」当场退场（改前该位
      // 一旦置上永不回零：补发后状态行仍写「已提交排队」，与实际「生成中」不符）。
      tr.queued = false;
      if (!tr.firstTokenAt && msg.delta) tr.firstTokenAt = Date.now();
      tr.chars += (msg.delta || '').length;
      syncTurnStatus();
      break;
    }
    case 'done': {
      settleTurn(entry);
      break;
    }
    case 'interrupted': {
      // 中断终态：走 **cancel** 收口 = 「已中止」态，**不是失败**（不弹错、不落
      // 错误样式；作者令：取消/中止不是失败）。
      settleTurn(entry, { cancel: true });
      break;
    }
    case 'error': {
      // LLM 侧失败：分类后的状态行文案 + 可执行的下一步 + 可复制的诊断摘要 + toast
      // error 档。气泡文案逐字不变（内核按同一帧落泡），**失败上报只从这一条腿出**。
      reportAskFailure(entry, { message: msg.message, status: msg.status, name: msg.name });
      break;
    }
    case 'askError': {
      // 服务端拒答帧（askQuestion/askReply 的校验失败，见
      // gateway/WsAskHandlers.scala:186-193 等）。**改前这个 type 在消费者的
      // switch 里根本没有 case ⇒ 被静默消费** ——「点了发送什么都没发生」的另一条
      // 根因（本批新增）。与 error 帧同待遇：分类 + 落泡（内核同律）+ 就地状态行 + toast。
      reportAskFailure(entry, { message: msg.message });
      break;
    }
    default:
      break;
  }
  void kind;
}

/** ws.js ask 拦截面：sessionId 前缀 `ask-` 的帧全部进这里（主视图零交集）。
 *  抽取批（2026-11-18）：问答内核帧（askState / textDelta / done / interrupted /
 *  error / user）**不再在本文件里各写一遍**——统一交给共用件 askDialog 的
 *  `dlg.consume(msg, entry)`（同一实现，canvas 档与选区档同律）；本文件只留
 *  画布专属帧（记事本 / 待审编辑 / 转交回执）与会话账反查。 */
function consumeFrame(msg) {
  const sid = msg.sessionId || '';
  // 记事本持久批（2026-11-05）：记事本帧**不依赖 ask 会话账**——记事本与问答是
  // 两个独立入口/独立生命周期（作者令 2026-11-05 11:38），故在 sessions 反查
  // 之前早退处理（页面刚打开、会话账还没建时也要能收对账回包）。
  if (msg.type === 'askNoteState') { applyServerNote(msg); return; }
  if (msg.type === 'askNoteAck') { applyNoteAck(msg); return; }
  // 绑定面：优先按 askOpen requestId 关联，其次按 sid 反查；askState 可按规范化路径精确对账服务端权威 SID。
  let entry = null;
  if (msg.requestId && pendingAskOpens.has(msg.requestId)) {
    entry = pendingAskOpens.get(msg.requestId).entry || null;
  }
  if (!entry && sid) {
    for (const s of sessions.values()) {
      if (s.sid && s.sid === sid) { entry = s; break; }
    }
  }
  if (!entry && msg.type === 'askState' && msg.file) {
    const targetPath = normAskPath(msg.file);
    for (const s of sessions.values()) {
      if (s.absPath && normAskPath(s.absPath) === targetPath && (s.device || '') === (msg.device || '')) { entry = s; break; }
    }
  }
  if (!entry) return; // 本页未见过的 ask 会话（其它设备/页面）——忽略。
  if (msg.type === 'askStatus') {
    applyAskStatusSnapshot(entry, msg, { fromSnapshot: !!msg.requestId });
    return;
  }
  if (msg.type === 'askState') {
    if (sid && entry.sid !== sid) {
      entry.sid = sid;
      if (!entry.msgs.length) {
        const persisted = loadPersisted(sid);
        if (persisted && persisted.length) entry.msgs = persisted;
      }
    }
    entry.bound = true;
    entry.projectName = msg.projectName || entry.projectName || '';
    entry.boundBots = Array.isArray(msg.boundBots) ? msg.boundBots : (entry.boundBots || []);
    if (entry.boundBots.length === 1 && !entry.targetBotId) {
      entry.targetBotId = entry.boundBots[0].id;
      entry.targetBot = entry.boundBots[0];
    }
    settlePendingAskOpen(entry, true, msg.requestId);
    if (entry === activeSession() && dlg.isOpen()) renderBotTargetBar();
  } else if (msg.type === 'askError') {
    settlePendingAskOpen(entry, false, msg.requestId);
  }
  if (['thinking', 'thinkingDelta', 'toolCallDetected', 'toolStart', 'toolArgDelta', 'toolEnd', 'roundComplete'].includes(msg.type)) {
    dlg.processWorkline(entry, msg);
    if (entry.busy) turnOf(entry).lastFrameAt = Date.now();
  }
  switch (msg.type) {
    case 'handoffReceipt': {
      // 转交通道统一批（作者 2026-12-12 裁定）：转交回执**只有一个帧**——
      // `handoffReceipt`（工具侧 HandoffToBotTool 单点发出，工具面 = HandoffToBot /
      // SendMessage(to="bot:...") / gitviz_handoff）。两种态：
      //   · receipt.status = 'selection_required' ⇒ 候选 Bot 点选（面板状态行出 chips，
      //     点击走既有幂等点选腿）；
      //   · 其余（delivered）⇒ 轻量状态行「已转交 <Bot 名> · 在它的会话里续聊」。
      // v2.1 减法纪律不受扰：气泡面仍只出 user/ai 两族（状态行走面板内独立一行，
      // 不落气泡列、不进转录）。
      const receipt = msg.receipt || {};
      const selectionRequired = receipt.status === 'selection_required';
      entry.handoff = {
        status: selectionRequired ? 'selection_required' : 'delivered',
        handoffId: receipt.handoffId || '',
        taskTitle: receipt.taskTitle || '',
        taskDetail: receipt.taskDetail || '',
        contextRefs: Array.isArray(receipt.contextRefs) ? receipt.contextRefs : [],
        candidates: Array.isArray(receipt.availableBots) ? receipt.availableBots : [],
        botName: receipt.targetBotName || receipt.botName || '',
        botSessionId: receipt.targetSessionId || receipt.botSessionId || '',
        error: msg.error || (receipt.status === 'delivered' ? '' : ''),
      };
      if (entry === activeSession()) renderHandoff();
      return;
    }
    case 'askEditApplied':
      // canvas-inline-diff-review：ask_edit/ask_write 直接落盘回执 → 审阅页签
      // （askEditReview）。未读律同流帧（用户不在看着 = 绿点唤回）——审阅页签
      // 开在 canvas，dock 未开也应唤回。
      if (!(entry === activeSession() && isOpen())) entry.unread = true;
      consumeApplied(msg);
      syncUnreadDot();
      return;
    case 'askEditResolved':
      // Accept/Reject/Dismiss 终态 → 审阅页签模块（更新重渲 / 冲突条 / 清账收页签
      // + 重载文件页签）。会话内不再留痕——审阅事实由 askState.review 回放。
      consumeResolved(msg);
      return;
    case 'toolEnd': {
      // 卡载荷帧（card-tool-revive 批 2026-11-18 作者裁定②，ask-parity 批 2026-12-05
      // 把「认哨兵 → push role='card' → 落列 → 写穿持久面 → 未读律」整段收进内核的
      // consume `case 'card'`，主会话选区档同一份实现；本处只留画布侧的未读点刷新）。
      // 非卡载荷（含 toolStart 之流）内核返回 false ⇒ 零副作用，与改前同律。
      if (dlg.consume(msg, entry)) syncUnreadDot();
      return;
    }
    default:
      // thinking / usageUpdate / compact* 等**未具名**过程帧：透明纪律（§6）
      // 不进气泡列，静默消费。
      // 注（card-tool-revive 批 2026-11-18 作者裁定②）：**载卡的工具帧已不在此列**——
      // `toolEnd` 由上方具名 case 消费（卡载荷落成对话列里的卡行）。仍走本 default 的
      // 只剩无载荷/非卡的工具帧（`toolStart` 的 content 实测为空串、toolCall* 等）。
      // 内核 frameKind 返回 null ⇒ dlg.consume 静默不消费（透明纪律 §6）。
      dlg.consume(msg, entry);
      return;
  }
}

// ── init（main.js 调用；幂等）─────────────────────────────────────────────

export async function openAskWithSelection(selText) {
  const txt = String(selText || '').trim();
  if (!currentFile || !isAskableFile(currentFile)) return false;
  if (!isOpen()) await open();
  if (txt) prefillAskFromSelection(txt);
  try { el?.input?.focus(); } catch { /* detached */ }
  return true;
}

export function initAskDock() {
  if (inited) return;
  inited = true;
  mountRoot();
  if (el) syncToActiveTab();
  setAskFrameSink(consumeFrame);
}

/**
 * 判断事件目标是否位于 ask/note 停靠容器（可选含 FAB）。
 * @param {EventTarget|null} target
 * @param {boolean} [includeFabs]
 * @returns {boolean}
 */
export function isInsideAskDock(target, includeFabs = false) {
  if (!(target instanceof Element)) return false;
  const sel = includeFabs
    ? '.ask-dock, .note-dock, .ask-fab, .note-fab'
    : '.ask-dock, .note-dock';
  return Boolean(target.closest(sel));
}

/**
 * 量测 Ask 面板内部非列表区（输入框、状态行、地址行、内边距）的总高度。
 * @param {HTMLElement} panel
 * @returns {number}
 */
export function measureAskPanelChromeHeight(panel) {
  const input = /** @type {HTMLElement|null} */ (panel.querySelector('.ask-input'));
  const stateLine = /** @type {HTMLElement|null} */ (panel.querySelector('.ask-state-line'));
  const addr = /** @type {HTMLElement|null} */ (panel.querySelector('.ask-addr'));
  const cs = getComputedStyle(panel);
  const padY = (parseFloat(cs.paddingTop) || 0) + (parseFloat(cs.paddingBottom) || 0);
  return (input ? input.offsetHeight : 48)
    + (stateLine && !stateLine.hidden ? stateLine.offsetHeight : 0)
    + (addr && !addr.hidden ? addr.offsetHeight : 0)
    + padY + 12;
}
uiBridge.isInsideAskDock = isInsideAskDock;
uiBridge.measureAskPanelChromeHeight = measureAskPanelChromeHeight;
uiBridge.openAskWithSelection = openAskWithSelection;
