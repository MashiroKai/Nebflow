// composerCapsules.js — 主输入条胶囊组（作者令 2026-12-06 09:22 + 同日 14:58 设计修订）：
//   B 状态胶囊（语音光球正下方，离线/等待确认/整理中/工作中/后台在跑/空闲）；
//     状态色与**语音气泡同源**（作者令 2026-12-06 19:24：气泡按状态变色，胶囊只是
//     补文字说明 ⇒ 胶囊不写色值，只挂气泡的状态类，见 BUBBLE_STATE_CLASS）；
//   A 模型胶囊（**发送键下方**，只写模型名；点开 = 两级选择：先服务商、再该服务商
//     下的模型）；
//   C 思考强度选择胶囊（输入条内，与模型选择胶囊同款弹出选择框，写引擎现役 setThinking）。
//
// 纪律（本批硬约束）：
// ① 三件都是**读面 + 现役写接口**：显示值只取引擎/状态镜像里的真值；前端不猜、不
//    写死、不编档位。思考强度档位 = 引擎 ThinkingEffort（off|minimal|low|medium|high|max，
//    shared/ThinkingMode.scala:27-48），写路 = WS `setThinking`
//    （gateway/WsConfigHandlers.scala:86-137 全局层），回执 = `serverConfig{thinking}`
//    （js/main.js:3211-3214 落 state.thinkingMode）——前端零新增字段、后端零改动。
// ② 模型可选清单只来自引擎 WS `modelOptions`（WsConfigHandlers.scala:436-470），切换走
//    现役 `setSessionModel`（:474-520）。本地不硬编模型名。
// ③ 状态只由既有权威源派生（state.busySessionIds ← sessionBusy 帧；state.compacting
//    SessionIds ← compactStart/End；askPending 待答镜像 ← hub 权威快照；state.connected
//    ← WS 连接态）。**只走高优先级真实态，不加「思考中」这类推断词**（作者 2026-12-06
//    14:58 口径确认）。
// ④ 视觉不新开族：三枚胶囊外壳一律 `.mchain-chip`（含 .restricted/.mchip-window），
//    弹出菜单共用 `.composer-model-menu`（glass.css 单源注册）。
//
// 装配：main.js 在 initPendingAskSync 之后调 initComposerCapsules()（chatMount 已填好
// #input-bar）。chatUi 的 MAIN_COMPOSER_SHELL 保持零字节差，本模块在 #input-bar 内建
// 固定高度的底部保留带承载三件。
import state from './state.js';
import { t } from './i18n.js';
import { onMessage, sendWs } from './ws.js';
import { pendingConfirmCountForSession } from './askPending.js';
import { bgAgentRunningCount } from './micOrb.js';
import { placeStandPopover } from './components/standSelect.js';

export const CHIPS_ID = 'composer-chips';
export const MODEL_CHIP_ID = 'composer-model-chip';
export const STATUS_CHIP_ID = 'composer-status-chip';
export const STATUS_TEXT_ID = 'composer-status-text';
export const MODEL_MENU_ID = 'composer-model-menu';
export const THINK_CHIP_ID = 'composer-think-chip';
export const THINK_MENU_ID = 'composer-think-menu';
export const SAFETY_CHIP_ID = 'composer-safety-chip';
export const SAFETY_MENU_ID = 'composer-safety-menu';
export const SAFETY_MODES = ['confirm-edits', 'auto-edits', 'auto-all'];

/** 状态词（展示面）——映射表见 sessionStatusSnapshot / statusSnapshot。 */
export const STATUS_IDLE = 'idle';
export const STATUS_WORKING = 'working';
export const STATUS_WAITING = 'waiting';
export const STATUS_FROZEN_ERROR = 'frozen-error';
export const STATUS_FROZEN = 'frozen';
export const STATUS_COMPACTING = 'compacting';
export const STATUS_OFFLINE = 'offline';
export const STATUS_BGAGENTS = 'bgagents';

/**
 * 状态 → 语音气泡（#mic-orb-wrap）状态类：**状态的色值只从这里来**。
 * 气泡的 9 个状态色是 css/input.css 的单点声明（`.mic-orb-wrap.s-*` 的
 * `--orb-dot`：安全档 :1028-1039 / 亮档 :1076-1084，`--orb-dot` 既是气泡当前
 * 状态的语义色，也是点击涟漪色——消费点 js/micOrb.js:1416-1418），本模块**不写
 * 任何色值**，只把同一个类名挂到胶囊上让同一批声明生效（见 css/input.css 中
 * 与 `.mic-orb-wrap.s-*` 并列的 `.composer-status.s-*` 选择器）。
 *
 * 逐条对应关系（作者令 2026-12-06 19:24「跟气泡的样式类型匹配上」）：
 *   · offline   → s-offline   气泡与胶囊同一源（state.connected）
 *   · waiting   → s-frozen    气泡**没有**「待答」态；冻结族是它唯一的「停住、
 *                             等外部动作」态（灰调），字面区分靠文本
 *   · compacting→ s-processing 气泡 processing = 无产出的内部处理中
 *   · working   → s-nebula    气泡与胶囊同一源（state.busySessionIds）
 *   · bgagents  → s-bg        气泡与胶囊同一源（bgAgentRunningCount：面板行 store）
 *   · idle      → s-idle      无活动
 * 新增状态 = 本表加一行 + 气泡状态表本来就有的类名，**不许另造状态色**。
 */
const BUBBLE_STATE_CLASS = {
  [STATUS_OFFLINE]: 's-offline',
  [STATUS_WAITING]: 's-frozen',
  [STATUS_FROZEN_ERROR]: 's-frozenerr',
  [STATUS_FROZEN]: 's-frozen',
  [STATUS_COMPACTING]: 's-processing',
  [STATUS_WORKING]: 's-nebula',
  [STATUS_BGAGENTS]: 's-bg',
  [STATUS_IDLE]: 's-idle',
};


/**
 * 思考强度档位阶梯 —— 与引擎 ThinkingEffort wireName 逐字同序
 * （shared/ThinkingMode.scala:36-47）与设置页下拉的档位集合同构（js/sidebar.js:1269）。
 * 只做「滑块位置 → wire 名」的映射，不引入本地语义。
 */
export const EFFORT_LADDER = ['minimal', 'low', 'medium', 'high', 'max'];
export const EFFORT_OPTIONS = ['off', ...EFFORT_LADDER];

/** 档位 → 预算（token）：与设置页 js/sidebar.js:1268 同表，随 effort 一起写引擎。 */
export const EFFORT_BUDGETS = { minimal: 1024, low: 2048, medium: 8192, high: 32768, max: 65536 };

/**
 * modelOptions 帧的选项行（引擎 getAllModelsDetailed + label）。
 * @typedef {Object} ModelOption
 * @property {string} ref
 * @property {string} [label]
 * @property {string} [description]
 */

/** @type {ModelOption[]} */
let catalog = [];
/** @type {boolean} */
let catalogReceived = false;
/** @type {string} */
let catalogSessionId = '';
/** 菜单层级：'providers' 先选服务商，'models' 再选该服务商下的模型。 */
let menuLevel = 'providers';
/** @type {string} */
let menuProvider = '';

/** @type {HTMLElement|null} */
let chipsEl = null;
/** @type {HTMLButtonElement|null} */
let modelChipEl = null;
/** @type {HTMLElement|null} */
let statusChipEl = null;
/** @type {HTMLElement|null} */
let statusTextEl = null;
/** @type {HTMLElement|null} */
let modelMenuEl = null;
/** @type {HTMLButtonElement|null} */
let thinkChipEl = null;
/** @type {HTMLElement|null} */
let thinkMenuEl = null;
/** @type {HTMLButtonElement|null} */
let safetyChipEl = null;
/** @type {HTMLElement|null} */
let safetyMenuEl = null;

let renderedStatus = '';
let renderedModel = '';
let renderedThink = '';
let renderedSafety = '';
/** @type {number|null} */
let pollTimer = null;

// ── 通用小工具 ──────────────────────────────────────────────────────────
/**
 * ref → 模型段（**只显示模型名，不显示 provider**；作者 2026-12-06 14:58 ②）。
 * @param {string} ref
 * @returns {string}
 */
export function modelNameOf(ref) {
  const raw = String(ref || '');
  return raw.includes('/') ? raw.slice(raw.indexOf('/') + 1) : raw;
}

/**
 * ref → provider 段（只出现在选择面里）。
 * @param {string} ref
 * @returns {string}
 */
export function providerOf(ref) {
  const raw = String(ref || '');
  return raw.includes('/') ? raw.slice(0, raw.indexOf('/')) : '';
}

/** @param {string} ref @returns {string} */
function labelFor(ref) {
  const hit = catalog.find(m => m && m.ref === ref);
  return hit && hit.label ? hit.label : modelNameOf(ref);
}

// ── 状态源（唯一判据）──────────────────────────────────────────────────
/**
 * 会话运行状态的**真实**来源快照，顺序即优先级：
 *   离线（WS 断开） > 等待确认（hub 待答镜像里本会话有卡） >
 *   整理中（compactStart..compactEnd） > 工作中（引擎 sessionBusy 帧置位） >
 *   后台智能体在跑（面板行 store：bgAgentRunningCount） > 空闲。
 *
 * 优先级依据（不是偏好，是证据）：
 *  ① 「工作中 > 后台在跑」与语音气泡的状态机同序（js/micOrb.js deriveState：
 *     nebula-busy > bg-agents）——气泡是这套状态语言的权威，胶囊另立第二套排序
 *     就会出现「胶囊说后台在跑、气泡显示工作中」的自相矛盾。
 *     实际可达性：后台智能体跑在 delegate/子会话里，本会话回合结束后 busy=false
 *     ⇒ 回合收尾后胶囊就显示后台在跑（作者要看见的那一面），不必与工作中抢位。
 *  ② 离线/等待确认/整理中排在前面：离线时其余镜像全部不可信（WS 断开后不再有帧），
 *     等待确认是**唯一需要人动手**的状态（回合被卡住等你答），整理中在引擎侧是
 *     独占阶段（会话不能同时产出与压缩）。
 * 无任何活动 ⇔ 'idle'（绝不因为「刚跑过」就留在工作中）。
 * @returns {{state: string, source: string, count: number}}
 */
/**
 * 任意会话的真实运行状态快照（单源：输入条状态胶囊与消息列表共用）：
 *   离线 > 等待确认（AskUser / 权限审批） > 错误 > 冻结中 > 整理中 > 工作中 > 后台在跑 > 空闲。
 * @param {string} sid
 * @param {{ activeBarEl?: HTMLElement|null }} [opts]
 * @returns {{state: string, source: string, count: number}}
 */
export function sessionStatusSnapshot(sid, opts = {}) {
  if (!state.connected) return { state: STATUS_OFFLINE, source: 'state.connected=false', count: 0 };
  if (sid && pendingConfirmCountForSession(sid) > 0) return { state: STATUS_WAITING, source: 'askPending:count>0', count: 0 };
  if (sid && state.errorRecovery && state.errorRecovery[sid]) return { state: STATUS_FROZEN_ERROR, source: 'state.errorRecovery', count: 0 };
  const bar = opts.activeBarEl || null;
  if (sid && ((state.frozenSessions && state.frozenSessions.has(sid)) || (bar && bar.classList.contains('frozen') && !bar.classList.contains('frozen-error')))) {
    return { state: STATUS_FROZEN, source: 'state.frozenSessions', count: 0 };
  }
  if (sid && state.compactingSessionIds && state.compactingSessionIds.has(sid)) return { state: STATUS_COMPACTING, source: 'state.compactingSessionIds', count: 0 };
  if (sid && state.busySessionIds && state.busySessionIds.has(sid)) return { state: STATUS_WORKING, source: 'state.busySessionIds', count: 0 };
  const bg = sid ? bgAgentRunningCount(sid) : 0;
  if (bg > 0) return { state: STATUS_BGAGENTS, source: 'sessionBgAgents:processing', count: bg };
  return { state: STATUS_IDLE, source: 'none', count: 0 };
}

export function statusSnapshot() {
  const sid = state.activeSessionId || '';
  const bar = sid ? document.getElementById('input-bar') : null;
  return sessionStatusSnapshot(sid, { activeBarEl: bar });
}

/**
 * 展示词。后台态必须带数量（作者令 2026-12-06 19:24：要「后台 2 个在跑」这类读数）
 * ——数量就是 statusSnapshot 里数出来的行数，不由展示面自己估。
 * @param {string} s 状态词
 * @param {number} [count] 后台在跑条数
 * @returns {string}
 */
export function statusWord(s, count) {
  if (s === STATUS_OFFLINE) return t('composer.status.offline');
  if (s === STATUS_WAITING) return t('composer.status.waiting');
  if (s === STATUS_FROZEN_ERROR) return t('composer.status.error');
  if (s === STATUS_FROZEN) return t('composer.status.frozen');
  if (s === STATUS_COMPACTING) return t('composer.status.compacting');
  if (s === STATUS_WORKING) return t('composer.status.working');
  if (s === STATUS_BGAGENTS) return t('composer.status.bgAgents', { n: count || 0 });
  return t('composer.status.idle');
}

/**
 * 状态色标用哪一个气泡状态类（BUBBLE_STATE_CLASS 的单点读口；未知态 ⇒ 空闲档）。
 * @param {string} s @returns {string}
 */
export function bubbleStateClass(s) {
  return BUBBLE_STATE_CLASS[s] || BUBBLE_STATE_CLASS[STATUS_IDLE];
}


// ── 模型读面 ────────────────────────────────────────────────────────────
/** @returns {string} */
function parsedConfigDefaultRef() {
  const pref = state.parsedConfig && state.parsedConfig.llm && state.parsedConfig.llm.fallback
    && state.parsedConfig.llm.fallback.preferred;
  return typeof pref === 'string' ? pref.trim() : '';
}

/** @param {string} raw @returns {string} */
function resolveRefInCatalog(raw) {
  const s = String(raw || '').trim();
  if (!s) return '';
  if (s.includes('/')) return s;
  const hit = catalog.find(m => m && m.ref && modelNameOf(m.ref) === s);
  return hit ? hit.ref : '';
}

/** @returns {string} */
function firstConfiguredModelRef() {
  for (const opt of catalog) {
    if (opt && opt.ref && !disabledMarker(opt)) return opt.ref;
  }
  const providers = (state.parsedConfig && state.parsedConfig.llm && state.parsedConfig.llm.providers) || {};
  for (const [pid, p] of Object.entries(providers)) {
    if (!p || p.disabled === true) continue;
    const models = Array.isArray(p.models) ? p.models : [];
    for (const m of models) {
      const id = typeof m === 'string' ? m : (m && m.id);
      if (id) return `${pid}/${id}`;
    }
  }
  return '';
}

/**
 * 胶囊文案 = 引擎侧**实际生效**模型的**模型名**（无 provider 段）：
 *  - 会话级 override ⇒ 该 ref 的模型段；
 *  - 否则读默认路由（引擎 `modelOptions.defaultModel` / 配置 `llm.fallback.preferred`）；
 *  - 其次读最近一轮真实使用的模型（usageUpdate 帧 model）或首个可用已配置模型；
 *  - 仅当确认系统无任何已配置模型时 ⇒ 「未配置模型」空态提示。
 * @returns {{text: string, ref: string, source: string}}
 */
/** @param {string} [sid] @returns {string} */
function inheritedModelRef(sid = state.activeSessionId || '') {
  const botDefault = (state.botModelDefaults && sid && state.botModelDefaults[sid]) || '';
  if (botDefault) return botDefault;
  const defaultRef = (state.defaultModelRef || '').trim() || parsedConfigDefaultRef();
  if (defaultRef) return defaultRef;
  const used = (state.sessionModelInfo && sid && state.sessionModelInfo[sid] && state.sessionModelInfo[sid].model) || '';
  if (used) return resolveRefInCatalog(used) || String(used);
  return firstConfiguredModelRef() || '';
}

export function modelSnapshot(sid = state.activeSessionId || '') {
  const selected = (state.sessionModelSelections && sid && state.sessionModelSelections[sid]) || '';
  if (selected) return { text: modelNameOf(selected), ref: selected, explicit: selected, source: 'session-override' };
  const botDefault = (state.botModelDefaults && sid && state.botModelDefaults[sid]) || '';
  if (botDefault) return { text: modelNameOf(botDefault), ref: botDefault, explicit: '', source: 'bot-default' };
  const defaultRef = (state.defaultModelRef || '').trim() || parsedConfigDefaultRef();
  if (defaultRef) return { text: modelNameOf(defaultRef), ref: defaultRef, explicit: '', source: 'default' };
  const used = (state.sessionModelInfo && sid && state.sessionModelInfo[sid] && state.sessionModelInfo[sid].model) || '';
  if (used) return { text: modelNameOf(used), ref: resolveRefInCatalog(used) || String(used), explicit: '', source: 'follow-last-used' };
  const firstRef = firstConfiguredModelRef();
  if (firstRef) return { text: modelNameOf(firstRef), ref: firstRef, explicit: '', source: 'catalog-first' };
  if (catalogReceived || state.parsedConfig !== null) {
    return { text: t('composer.modelChip.noModel'), ref: '', explicit: '', source: 'none' };
  }
  return { text: '...', ref: '', explicit: '', source: 'loading' };
}

/**
 * 思考强度读面（会话覆盖 > 全局默认 → 胶囊文案与选中态）。
 * @param {string} [sid]
 * @returns {{effort: string, level: number, enabled: boolean, label: string, source: string}}
 */
export function thinkSnapshot(sid = state.activeSessionId || '') {
  const sessionTm = (state.sessionThinkingSelections && sid && state.sessionThinkingSelections[sid]) || null;
  const tm = sessionTm || state.thinkingMode || null;
  const enabled = !!(tm && tm.enabled !== false);
  const rawEffort = (tm && tm.effort) || '';
  let level = enabled ? EFFORT_LADDER.indexOf(rawEffort) : -1;
  if (enabled && level < 0) level = 2; // 缺省落中档位置
  const effort = enabled ? EFFORT_LADDER[level] : 'off';
  return {
    effort,
    level,
    enabled,
    label: enabled ? t('composer.think.level.' + effort) : t('settings.thinkingEffort.off'),
    source: sessionTm ? 'session-override' : 'default',
  };
}

export function safetyLabel(mode) {
  if (mode === 'auto-all') return t('composer.safety.autoAll');
  if (mode === 'auto-edits') return t('composer.safety.autoEdits');
  return t('composer.safety.confirmEdits');
}

export function safetySnapshot(sessionId = state.activeSessionId || '') {
  const sid = sessionId || '';
  const override = (sid && state.sessionSafetyOverrides && state.sessionSafetyOverrides[sid]) || '';
  const botDefault = (sid && state.botSafetyDefaults && state.botSafetyDefaults[sid]) || '';
  const globalDefault = state.defaultSafetyMode || state.parsedConfig?.safety?.defaultMode || 'confirm-edits';
  const normalizedGlobal = SAFETY_MODES.includes(globalDefault) ? globalDefault : 'confirm-edits';
  const inherited = SAFETY_MODES.includes(botDefault) ? botDefault : normalizedGlobal;
  const mirror = (sid && state.safetyModes && state.safetyModes[sid]) || '';
  const rawMode = override || mirror || inherited;
  const mode = SAFETY_MODES.includes(rawMode) ? rawMode : 'confirm-edits';
  const source = SAFETY_MODES.includes(override)
    ? 'override'
    : (SAFETY_MODES.includes(botDefault) ? 'bot' : 'follow');
  return {
    mode,
    override: SAFETY_MODES.includes(override) ? override : '',
    botDefault: SAFETY_MODES.includes(botDefault) ? botDefault : '',
    globalDefault: normalizedGlobal,
    inherited,
    source,
    label: safetyLabel(mode),
  };
}

function createShieldSvg() {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', '13');
  svg.setAttribute('height', '13');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  svg.classList.add('composer-safety-icon');
  const path = document.createElementNS(ns, 'path');
  path.setAttribute('d', 'M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z');
  svg.appendChild(path);
  return svg;
}

/** @param {ModelOption} opt @returns {string} 短状态标记（'' = 无） */
function disabledMarker(opt) {
  const ref = String(opt.ref || '');
  const pid = providerOf(ref);
  const providers = (state.parsedConfig && state.parsedConfig.llm && state.parsedConfig.llm.providers) || {};
  if (pid && providers[pid] && providers[pid].disabled === true) return t('composer.modelChip.markOff');
  if (pid && Object.keys(providers).length && !providers[pid]) return t('composer.modelChip.markOff');
  return '';
}

// ── 渲染 ────────────────────────────────────────────────────────────────
function renderStatus() {
  if (!statusChipEl || !statusTextEl) return;
  const snap = statusSnapshot();
  const word = statusWord(snap.state, snap.count);
  const cls = bubbleStateClass(snap.state);
  if (snap.state !== renderedStatus) {
    renderedStatus = snap.state;
    statusChipEl.dataset.state = snap.state;
    // 配色只换类：`.composer-status.s-*` 与 `.mic-orb-wrap.s-*` 共用同一批声明
    // （--orb-dot），本模块零色值。
    for (const c of Object.values(BUBBLE_STATE_CLASS)) statusChipEl.classList.toggle(c, c === cls);
    statusChipEl.dataset.bubbleState = cls;
  }
  if (word !== statusTextEl.textContent) statusTextEl.textContent = word;
  // 悬停补充：后台态把全句（含数量）与来源一起给，短词只占固定盒宽。
  const title = t('composer.status.title') + ' · ' + snap.source
    + (snap.state === STATUS_BGAGENTS ? ' · ' + t('composer.status.bgAgentsFull', { n: snap.count }) : '');
  if (statusChipEl.title !== title) statusChipEl.title = title;
}


function renderModel() {
  if (!modelChipEl) return;
  const snap = modelSnapshot();
  if (snap.text !== renderedModel) {
    renderedModel = snap.text;
    modelChipEl.textContent = snap.text;
    modelChipEl.title = t('composer.modelChip.title');
    modelChipEl.dataset.modelSource = snap.source;
  }
}

function renderThink() {
  if (!thinkChipEl) return;
  const snap = thinkSnapshot();
  const text = t('composer.think.chip', { label: snap.label });
  const key = snap.effort + '|' + text;
  if (key !== renderedThink) {
    renderedThink = key;
    thinkChipEl.textContent = text;
    thinkChipEl.dataset.level = snap.effort;
    thinkChipEl.title = t('composer.think.title') + ' · ' + snap.label;
    if (thinkMenuEl && !thinkMenuEl.hidden) renderThinkMenu();
  }
}

/** 菜单行（DOM 构建器写法，文本全走 textContent —— 组件契约 R5）。 */
function menuRow(/** @type {{ref: string, text: string, sub?: string, mark?: string, current?: boolean}} */ spec) {
  const row = document.createElement('button');
  row.type = 'button';
  row.className = 'composer-model-item';
  row.dataset.ref = spec.ref;
  row.setAttribute('role', 'option');
  if (spec.current) row.setAttribute('aria-selected', 'true');
  const name = document.createElement('span');
  name.className = 'composer-model-item-name';
  name.textContent = spec.text;
  row.appendChild(name);
  if (spec.mark) {
    // 极短状态标记（作者 2026-12-06 14:58 ⑤：不要长注，灰态用短词/图标 + tooltip）
    const mark = document.createElement('span');
    mark.className = 'composer-model-item-mark';
    mark.textContent = spec.mark;
    row.appendChild(mark);
    row.disabled = true;
    row.classList.add('restricted');
    row.setAttribute('aria-disabled', 'true');
    row.title = spec.sub || '';
  } else if (spec.sub) {
    const subEl = document.createElement('span');
    subEl.className = 'composer-model-item-sub';
    subEl.textContent = spec.sub;
    row.appendChild(subEl);
  }
  return row;
}

function renderMenu() {
  if (!modelMenuEl) return;
  const sid = state.activeSessionId || '';
  const snap = modelSnapshot(sid);
  const explicit = snap.explicit || '';
  const explicitProvider = providerOf(explicit);
  modelMenuEl.textContent = '';
  if (menuLevel === 'models') {
    const back = document.createElement('button');
    back.type = 'button';
    back.className = 'composer-model-back';
    back.dataset.action = 'back';
    back.textContent = t('composer.modelChip.back');
    modelMenuEl.appendChild(back);
    for (const opt of catalog) {
      if (!opt || !opt.ref || providerOf(opt.ref) !== menuProvider) continue;
      modelMenuEl.appendChild(menuRow({
        ref: opt.ref,
        text: modelNameOf(opt.ref),
        mark: disabledMarker(opt),
        sub: opt.description || '',
        current: !!(explicit && opt.ref === explicit),
      }));
    }
    return;
  }
  // 一级：先给「跟随类别（默认）」选项（附带当前实际生效模型），再列服务商
  const followRef = inheritedModelRef(sid);
  modelMenuEl.appendChild(menuRow({
    ref: '',
    text: t('delegate.modelFollowSlot'),
    sub: followRef ? modelNameOf(followRef) : '',
    current: !explicit,
  }));
  const seen = new Set();
  for (const opt of catalog) {
    if (!opt || !opt.ref) continue;
    const pid = providerOf(opt.ref);
    if (!pid || seen.has(pid)) continue;
    seen.add(pid);
    modelMenuEl.appendChild(menuRow({ ref: pid, text: pid, current: !!(explicit && pid === explicitProvider), sub: '' }));
  }
  if (!seen.size) {
    const empty = document.createElement('button');
    empty.type = 'button';
    empty.className = 'composer-model-item restricted';
    empty.disabled = true;
    empty.setAttribute('aria-disabled', 'true');
    empty.textContent = t('composer.modelChip.noModel');
    modelMenuEl.appendChild(empty);
  }
}

function renderThinkMenu() {
  if (!thinkMenuEl) return;
  const snap = thinkSnapshot();
  thinkMenuEl.textContent = '';
  for (const effort of EFFORT_OPTIONS) {
    const label = effort === 'off'
      ? t('settings.thinkingEffort.off')
      : t('composer.think.level.' + effort);
    const row = menuRow({
      ref: effort,
      text: label,
      current: snap.effort === effort,
    });
    row.dataset.effort = effort;
    thinkMenuEl.appendChild(row);
  }
}

function renderSafety() {
  if (!safetyChipEl) return;
  const snap = safetySnapshot();
  const key = snap.mode + '|' + snap.source + '|' + snap.label;
  if (key !== renderedSafety) {
    renderedSafety = key;
    const labelEl = safetyChipEl.querySelector('.composer-safety-label');
    if (labelEl) labelEl.textContent = snap.label;
    safetyChipEl.dataset.mode = snap.mode;
    safetyChipEl.dataset.safetySource = snap.source;
    safetyChipEl.title = t('composer.safety.title') + ' · ' + snap.label;
    if (safetyMenuEl && !safetyMenuEl.hidden) renderSafetyMenu();
  }
}

function buildSafetyMenuRows(menuEl, snap) {
  menuEl.textContent = '';
  for (const mode of SAFETY_MODES) {
    const row = menuRow({
      ref: mode,
      text: safetyLabel(mode),
      current: snap.mode === mode,
    });
    row.dataset.mode = mode;
    menuEl.appendChild(row);
  }
}

function renderSafetyMenu() {
  if (!safetyMenuEl) return;
  buildSafetyMenuRows(safetyMenuEl, safetySnapshot());
}

/**
 * @param {HTMLElement} menuEl
 * @param {HTMLElement} anchorEl
 * @param {{maxWidth: number, minWidth: number, align: 'right'|'center'}} opts
 */
function placePopover(menuEl, anchorEl, opts) {
  placeStandPopover(menuEl, anchorEl, { ...opts, fitWidth: true, prefer: 'up' });
}

function placeMenu() {
  if (!modelMenuEl || !modelChipEl) return;
  placePopover(modelMenuEl, modelChipEl, { maxWidth: 260, minWidth: 180, align: 'right' });
}

function placeThinkMenu() {
  if (!thinkMenuEl || !thinkChipEl) return;
  placePopover(thinkMenuEl, thinkChipEl, { maxWidth: 180, minWidth: 140, align: 'center' });
}

function placeSafetyMenu() {
  if (!safetyMenuEl || !safetyChipEl) return;
  placePopover(safetyMenuEl, safetyChipEl, { maxWidth: 240, minWidth: 156, align: 'center' });
}

function openMenu() {
  if (!modelMenuEl || !modelChipEl) return;
  closeThinkMenu();
  closeSafetyMenu();
  menuLevel = 'providers';
  menuProvider = '';
  const sid = state.activeSessionId || '';
  if (sid) sendWs({ type: 'getModelOptions', sessionId: sid });
  renderMenu();
  modelMenuEl.hidden = false;
  modelChipEl.setAttribute('aria-expanded', 'true');
  placeMenu();
}

export function closeModelMenu() {
  if (!modelMenuEl || !modelChipEl) return;
  if (modelMenuEl.hidden) return;
  modelMenuEl.hidden = true;
  modelChipEl.setAttribute('aria-expanded', 'false');
}

function toggleMenu() {
  if (!modelMenuEl) return;
  if (modelMenuEl.hidden) openMenu();
  else closeModelMenu();
}

function openThinkMenu() {
  if (!thinkMenuEl || !thinkChipEl) return;
  closeModelMenu();
  closeSafetyMenu();
  renderThinkMenu();
  thinkMenuEl.hidden = false;
  thinkChipEl.setAttribute('aria-expanded', 'true');
  placeThinkMenu();
}

export function closeThinkMenu() {
  if (!thinkMenuEl || !thinkChipEl) return;
  if (thinkMenuEl.hidden) return;
  thinkMenuEl.hidden = true;
  thinkChipEl.setAttribute('aria-expanded', 'false');
}

function toggleThinkMenu() {
  if (!thinkMenuEl) return;
  if (thinkMenuEl.hidden) openThinkMenu();
  else closeThinkMenu();
}

function openSafetyMenu() {
  if (!safetyMenuEl || !safetyChipEl) return;
  closeModelMenu();
  closeThinkMenu();
  renderSafetyMenu();
  safetyMenuEl.hidden = false;
  safetyChipEl.setAttribute('aria-expanded', 'true');
  placeSafetyMenu();
}

export function closeSafetyMenu() {
  if (!safetyMenuEl || !safetyChipEl) return;
  if (safetyMenuEl.hidden) return;
  safetyMenuEl.hidden = true;
  safetyChipEl.setAttribute('aria-expanded', 'false');
}

function toggleSafetyMenu() {
  if (!safetyMenuEl) return;
  if (safetyMenuEl.hidden) openSafetyMenu();
  else closeSafetyMenu();
}

function commitSafety(mode) {
  closeSafetyMenu();
  const sid = state.activeSessionId || '';
  if (!sid) return;
  const next = SAFETY_MODES.includes(mode) ? mode : null;
  sendWs({ type: 'setSessionSafetyMode', sessionId: sid, safetyMode: next });
}

/**
 * 选中一项：把选择交给引擎（setSessionModel），显示值等引擎回执帧后再更新 ——
 * 「选中即生效」由服务端确认，不由前端自答。
 * @param {string} ref '' = 跟随配置
 */
function chooseModel(ref) {
  closeModelMenu();
  const sid = state.activeSessionId || '';
  if (!sid) return;
  sendWs({ type: 'setSessionModel', sessionId: sid, modelRef: ref || null });
}

/**
 * 写思考强度（引擎现役 setThinking 全局层；payload 形同设置页 js/sidebar.js:1270-1275）。
 * budgetTokens 必须随 effort 一起给：全局写路在缺席时回落 32000
 * （gateway/WsConfigHandlers.scala:113 的 getOrElse(32000)），只发 effort 会把
 * 预算悄悄打回 32000 —— 对 anthropic 族 thinking budget 是**实际生效值**，
 * 等价于「只改颜色不生效」。档位→预算表与设置页同表（js/sidebar.js:1268 是设置页
 * 局部常量，此处逐字复用该阶梯；表内容由 ThinkingEffort 语义固定，不另立口径）。
 * 显示值等引擎 serverConfig 回执后再更新（「选中即生效」由服务端确认）。
 * @param {string} effort wire 名（EFFORT_OPTIONS 之一）
 */
function commitThink(effort) {
  closeThinkMenu();
  const sid = state.activeSessionId || '';
  if (!effort || !sid) return;
  if (effort === 'off') {
    sendWs({ type: 'setSessionThinking', sessionId: sid, thinking: { enabled: false, budgetTokens: 32000 } });
    return;
  }
  const budgetTokens = EFFORT_BUDGETS[effort] ?? 32000;
  sendWs({ type: 'setSessionThinking', sessionId: sid, thinking: { enabled: true, effort, budgetTokens } });
}

// ── 装配 ────────────────────────────────────────────────────────────────
function buildChips(bar) {
  chipsEl = document.createElement('div');
  chipsEl.className = 'composer-chips';
  chipsEl.id = CHIPS_ID;

  statusChipEl = document.createElement('div');
  statusChipEl.className = 'mchain-chip composer-status ' + bubbleStateClass(STATUS_IDLE);
  statusChipEl.id = STATUS_CHIP_ID;
  statusChipEl.dataset.state = STATUS_IDLE;
  statusChipEl.dataset.bubbleState = bubbleStateClass(STATUS_IDLE);
  statusChipEl.setAttribute('role', 'status');
  statusChipEl.setAttribute('aria-live', 'polite');
  const dot = document.createElement('span');
  dot.className = 'composer-status-dot';
  dot.setAttribute('aria-hidden', 'true');
  statusChipEl.appendChild(dot);
  statusTextEl = document.createElement('span');
  statusTextEl.className = 'composer-status-text';
  statusTextEl.id = STATUS_TEXT_ID;
  statusTextEl.textContent = statusWord(STATUS_IDLE, 0);
  statusChipEl.appendChild(statusTextEl);

  safetyChipEl = document.createElement('button');
  safetyChipEl.type = 'button';
  safetyChipEl.className = 'mchain-chip composer-model composer-safety';
  safetyChipEl.id = SAFETY_CHIP_ID;
  safetyChipEl.setAttribute('aria-haspopup', 'listbox');
  safetyChipEl.setAttribute('aria-expanded', 'false');
  safetyChipEl.setAttribute('aria-controls', SAFETY_MENU_ID);
  safetyChipEl.setAttribute('aria-label', t('composer.safety.title'));
  safetyChipEl.appendChild(createShieldSvg());
  const safetyLabelEl = document.createElement('span');
  safetyLabelEl.className = 'composer-safety-label';
  safetyLabelEl.textContent = safetySnapshot().label;
  safetyChipEl.appendChild(safetyLabelEl);

  thinkChipEl = document.createElement('button');
  thinkChipEl.type = 'button';
  thinkChipEl.className = 'mchain-chip composer-model composer-think';
  thinkChipEl.id = THINK_CHIP_ID;
  thinkChipEl.setAttribute('aria-haspopup', 'listbox');
  thinkChipEl.setAttribute('aria-expanded', 'false');
  thinkChipEl.setAttribute('aria-controls', THINK_MENU_ID);
  thinkChipEl.setAttribute('aria-label', t('composer.think.title'));
  thinkChipEl.textContent = t('composer.think.chip', { label: t('composer.think.level.medium') });

  modelChipEl = document.createElement('button');
  modelChipEl.type = 'button';
  modelChipEl.className = 'mchain-chip composer-model';
  modelChipEl.id = MODEL_CHIP_ID;
  modelChipEl.setAttribute('aria-haspopup', 'listbox');
  modelChipEl.setAttribute('aria-expanded', 'false');
  modelChipEl.setAttribute('aria-controls', MODEL_MENU_ID);
  modelChipEl.textContent = modelSnapshot().text;

  chipsEl.appendChild(statusChipEl);
  chipsEl.appendChild(safetyChipEl);
  chipsEl.appendChild(thinkChipEl);
  chipsEl.appendChild(modelChipEl);
  bar.appendChild(chipsEl);
  bar.classList.add('composer-has-chips');

  safetyMenuEl = document.createElement('div');
  safetyMenuEl.className = 'composer-model-menu composer-safety-menu';
  safetyMenuEl.id = SAFETY_MENU_ID;
  safetyMenuEl.setAttribute('role', 'listbox');
  safetyMenuEl.setAttribute('aria-label', t('composer.safety.title'));
  safetyMenuEl.hidden = true;
  document.body.appendChild(safetyMenuEl);

  thinkMenuEl = document.createElement('div');
  thinkMenuEl.className = 'composer-model-menu';
  thinkMenuEl.id = THINK_MENU_ID;
  thinkMenuEl.setAttribute('role', 'listbox');
  thinkMenuEl.setAttribute('aria-label', t('composer.think.title'));
  thinkMenuEl.hidden = true;
  document.body.appendChild(thinkMenuEl);

  modelMenuEl = document.createElement('div');
  modelMenuEl.className = 'composer-model-menu';
  modelMenuEl.id = MODEL_MENU_ID;
  modelMenuEl.setAttribute('role', 'listbox');
  modelMenuEl.hidden = true;
  document.body.appendChild(modelMenuEl);

  safetyChipEl.addEventListener('click', ev => {
    ev.preventDefault();
    ev.stopPropagation();
    toggleSafetyMenu();
  });
  safetyMenuEl.addEventListener('click', ev => {
    const row = ev.target instanceof Element ? /** @type {HTMLButtonElement|null} */ (ev.target.closest('button')) : null;
    if (!row || row.disabled) return;
    commitSafety(row.dataset.mode || '');
  });

  thinkChipEl.addEventListener('click', ev => {
    ev.preventDefault();
    ev.stopPropagation();
    toggleThinkMenu();
  });
  thinkMenuEl.addEventListener('click', ev => {
    const row = ev.target instanceof Element ? /** @type {HTMLButtonElement|null} */ (ev.target.closest('button')) : null;
    if (!row || row.disabled) return;
    const effort = row.dataset.effort || row.dataset.ref || '';
    commitThink(effort);
  });

  modelChipEl.addEventListener('click', ev => {
    ev.preventDefault();
    ev.stopPropagation();
    toggleMenu();
  });
  modelMenuEl.addEventListener('click', ev => {
    // 菜单行恒为 <button>（menuRow 构建器），按 HTMLButtonElement 收窄才拿得到 .disabled
    const row = ev.target instanceof Element ? /** @type {HTMLButtonElement|null} */ (ev.target.closest('button')) : null;
    if (!row) return;
    if (row.dataset.action === 'back') {
      menuLevel = 'providers';
      menuProvider = '';
      renderMenu();
      placeMenu();
      return;
    }
    if (row.disabled) return;
    const ref = row.dataset.ref || '';
    if (menuLevel === 'providers' && ref !== '') {
      menuProvider = ref;
      menuLevel = 'models';
      renderMenu();
      placeMenu();
      return;
    }
    chooseModel(ref);
  });
  document.addEventListener('pointerdown', ev => {
    const node = ev.target instanceof Node ? ev.target : null;
    if (!node) return;
    const inModel = (modelMenuEl && modelMenuEl.contains(node)) || (modelChipEl && modelChipEl.contains(node));
    const inThink = (thinkMenuEl && thinkMenuEl.contains(node)) || (thinkChipEl && thinkChipEl.contains(node));
    const inSafety = (safetyMenuEl && safetyMenuEl.contains(node)) || (safetyChipEl && safetyChipEl.contains(node));
    if (!inModel) closeModelMenu();
    if (!inThink) closeThinkMenu();
    if (!inSafety) closeSafetyMenu();
  });
  document.addEventListener('keydown', ev => {
    if (ev.key === 'Escape') {
      closeModelMenu();
      closeThinkMenu();
      closeSafetyMenu();
    }
  });
  window.addEventListener('resize', () => {
    closeModelMenu();
    closeThinkMenu();
    closeSafetyMenu();
  });
}

function refreshAll() {
  const sid = state.activeSessionId || '';
  if (sid !== catalogSessionId) {
    catalogSessionId = sid;
    catalog = [];
    catalogReceived = false;
    if (sid) sendWs({ type: 'getModelOptions', sessionId: sid });
    renderMenu();
  }
  renderStatus();
  renderSafety();
  renderModel();
  renderThink();
}

/**
 * 装配输入条胶囊组（幂等）。
 * @returns {void}
 */
export function initComposerCapsules() {
  const bar = document.getElementById('input-bar');
  if (!bar) return;
  if (document.getElementById(CHIPS_ID)) return;
  if (document.getElementById('input')) buildChips(bar);

  onMessage('modelOptions', msg => {
    if (!msg || msg.sessionId !== (state.activeSessionId || '')) return;
    catalogReceived = true;
    catalog = Array.isArray(msg.models) ? msg.models.filter(m => m && m.ref) : [];
    renderModel();
    renderSafety();
    if (modelMenuEl && !modelMenuEl.hidden) {
      renderMenu();
      placeMenu();
    }
  });
  for (const type of ['configData', 'configUpdated', 'sessionList', 'sessionModelSet', 'sessionThinkingSet', 'sessionSafetyModeSet', 'modelChanged', 'usageUpdate', 'done',
    'sessionBusy', 'sessionBusyStates', 'compactStart', 'compactEnd', 'compactComplete', 'compactFailed',
    'askUser', 'askUserClosed', 'askUserAnsweredRemote', 'pendingAsksSnapshot', 'askPermission', 'serverConfig',
    'frozen', 'resumed', 'error', 'errorEscalated',
    'agentStart', 'agentDone', 'activeAgents']) {
    // 微任务延后到同一 WS 帧的 main.js 状态写入之后再读镜像，避免注册顺序导致的 1s 轮询延迟。
    onMessage(type, () => queueMicrotask(() => refreshAll()));
  }
  window.addEventListener('session-compacting', () => renderStatus());
  window.addEventListener('nf:session-switched', () => refreshAll());
  window.addEventListener('nebflow-session-change', () => refreshAll());
  window.addEventListener('bot-list-changed', () => refreshAll());
  window.addEventListener('nf:pending-asks-changed', () => renderStatus());
  window.addEventListener('nf:session-runtime-updated', () => renderStatus());

  // 对账节拍（只读：同值不写 DOM）。状态/待答镜像/会话切换由多处状态变更驱动，
  // 引擎帧分散在 main.js 各处理器里 —— 这里只把镜像读出来，不另存第二份状态。
  if (pollTimer === null) pollTimer = setInterval(() => { refreshAll(); }, 1000);
  refreshAll();

  // 只读测试钩子（不承载行为）。
  /** @type {any} */ (window).__composerCapsules = () => ({
    status: statusSnapshot(),
    statusText: statusTextEl ? statusTextEl.textContent || '' : '',
    statusBubbleState: statusChipEl ? statusChipEl.dataset.bubbleState || '' : '',
    safety: safetySnapshot(),
    safetyText: safetyChipEl ? safetyChipEl.textContent || '' : '',
    model: modelSnapshot(),
    modelText: modelChipEl ? modelChipEl.textContent || '' : '',
    think: thinkSnapshot(),
    thinkText: thinkChipEl ? thinkChipEl.textContent || '' : '',
    menuLevel,
    catalogCount: catalog.length,
    refresh: refreshAll,
  });
}

function fallbackCatalogOptions() {
  const opts = [];
  const providers = (state.parsedConfig && state.parsedConfig.llm && state.parsedConfig.llm.providers) || {};
  for (const [pid, p] of Object.entries(providers)) {
    const models = (p && Array.isArray(p.models)) ? p.models : [];
    for (const m of models) {
      const id = typeof m === 'string' ? m : (m && m.id);
      if (id) opts.push({ ref: `${pid}/${id}`, description: (m && m.description) || '' });
    }
  }
  if (!opts.length && Array.isArray(state.allModelRefs)) {
    for (const ref of state.allModelRefs) {
      if (ref) opts.push({ ref: String(ref), description: '' });
    }
  }
  return opts;
}

/**
 * 为 Ask 会话输入框挂载与 Bot 输入框完全一致的模型与思考强度选择框。
 * @param {HTMLElement} bar Ask 输入容器（.ask-input）
 * @param {() => string} getSessionId 返回当前 Ask 会话 ID
 * @returns {{ refresh: () => void, destroy: () => void }}
 */
export function mountAskComposerChips(bar, getSessionId) {
  const existing = bar.querySelector('.ask-composer-chips');
  if (existing) existing.remove();

  const chips = document.createElement('div');
  chips.className = 'composer-chips ask-composer-chips';

  const safetyChip = document.createElement('button');
  safetyChip.type = 'button';
  safetyChip.className = 'mchain-chip composer-model composer-safety ask-safety-chip';
  safetyChip.setAttribute('aria-haspopup', 'listbox');
  safetyChip.setAttribute('aria-expanded', 'false');
  safetyChip.setAttribute('aria-label', t('composer.safety.title'));
  safetyChip.appendChild(createShieldSvg());
  const askSafetyLabelEl = document.createElement('span');
  askSafetyLabelEl.className = 'composer-safety-label';
  safetyChip.appendChild(askSafetyLabelEl);

  const thinkChip = document.createElement('button');
  thinkChip.type = 'button';
  thinkChip.className = 'mchain-chip composer-model composer-think';
  thinkChip.setAttribute('aria-haspopup', 'listbox');
  thinkChip.setAttribute('aria-expanded', 'false');
  thinkChip.setAttribute('aria-label', t('composer.think.title'));

  const modelChip = document.createElement('button');
  modelChip.type = 'button';
  modelChip.className = 'mchain-chip composer-model';
  modelChip.setAttribute('aria-haspopup', 'listbox');
  modelChip.setAttribute('aria-expanded', 'false');

  chips.append(safetyChip, thinkChip, modelChip);
  bar.appendChild(chips);
  bar.classList.add('composer-has-chips');

  const safetyMenu = document.createElement('div');
  safetyMenu.className = 'composer-model-menu composer-safety-menu';
  safetyMenu.setAttribute('role', 'listbox');
  safetyMenu.setAttribute('aria-label', t('composer.safety.title'));
  safetyMenu.hidden = true;
  document.body.appendChild(safetyMenu);

  const thinkMenu = document.createElement('div');
  thinkMenu.className = 'composer-model-menu';
  thinkMenu.setAttribute('role', 'listbox');
  thinkMenu.setAttribute('aria-label', t('composer.think.title'));
  thinkMenu.hidden = true;
  document.body.appendChild(thinkMenu);

  const modelMenu = document.createElement('div');
  modelMenu.className = 'composer-model-menu';
  modelMenu.setAttribute('role', 'listbox');
  modelMenu.hidden = true;
  document.body.appendChild(modelMenu);

  let askCatalog = [];
  let askCatalogSid = '';
  let askMenuLevel = 'providers';
  let askMenuProvider = '';

  const currentCatalog = () => (askCatalog.length ? askCatalog : (catalog.length ? catalog : fallbackCatalogOptions()));

  const closeMenus = () => {
    if (!modelMenu.hidden) {
      modelMenu.hidden = true;
      modelChip.setAttribute('aria-expanded', 'false');
    }
    if (!thinkMenu.hidden) {
      thinkMenu.hidden = true;
      thinkChip.setAttribute('aria-expanded', 'false');
    }
    if (!safetyMenu.hidden) {
      safetyMenu.hidden = true;
      safetyChip.setAttribute('aria-expanded', 'false');
    }
    askMenuLevel = 'providers';
    askMenuProvider = '';
  };

  const renderAskSafety = () => {
    const sid = getSessionId() || '';
    const snap = safetySnapshot(sid);
    askSafetyLabelEl.textContent = snap.label;
    safetyChip.dataset.mode = snap.mode;
    safetyChip.dataset.safetySource = snap.source;
    safetyChip.title = t('composer.safety.title') + ' · ' + snap.label;
  };

  const renderAskModel = () => {
    const sid = getSessionId() || '';
    const snap = modelSnapshot(sid);
    modelChip.textContent = snap.text;
    modelChip.title = snap.ref || snap.text;
    modelChip.setAttribute('aria-label', t('composer.modelChip.label', { model: snap.text }));
  };

  const renderAskThink = () => {
    const sid = getSessionId() || '';
    const snap = thinkSnapshot(sid);
    thinkChip.textContent = t('composer.think.chip', { label: snap.label });
    thinkChip.title = snap.label;
    thinkChip.dataset.effort = snap.effort;
    thinkChip.classList.toggle('off', !snap.enabled);
  };

  const renderAskModelMenu = () => {
    const sid = getSessionId() || '';
    const snap = modelSnapshot(sid);
    const explicit = snap.explicit || '';
    const explicitProvider = providerOf(explicit);
    const list = currentCatalog();
    modelMenu.textContent = '';
    if (askMenuLevel === 'models') {
      const back = document.createElement('button');
      back.type = 'button';
      back.className = 'composer-model-back';
      back.dataset.action = 'back';
      back.textContent = t('composer.modelChip.back');
      modelMenu.appendChild(back);
      for (const opt of list) {
        if (!opt || !opt.ref || providerOf(opt.ref) !== askMenuProvider) continue;
        modelMenu.appendChild(menuRow({
          ref: opt.ref,
          text: modelNameOf(opt.ref),
          mark: disabledMarker(opt),
          sub: opt.description || '',
          current: !!(explicit && opt.ref === explicit),
        }));
      }
      return;
    }
    const followRef = inheritedModelRef(sid);
    modelMenu.appendChild(menuRow({
      ref: '',
      text: t('delegate.modelFollowSlot'),
      sub: followRef ? modelNameOf(followRef) : '',
      current: !explicit,
    }));
    const seen = new Set();
    for (const opt of list) {
      if (!opt || !opt.ref) continue;
      const pid = providerOf(opt.ref);
      if (!pid || seen.has(pid)) continue;
      seen.add(pid);
      modelMenu.appendChild(menuRow({ ref: pid, text: pid, current: !!(explicit && pid === explicitProvider), sub: '' }));
    }
    if (!seen.size) {
      const empty = document.createElement('button');
      empty.type = 'button';
      empty.className = 'composer-model-item restricted';
      empty.disabled = true;
      empty.setAttribute('aria-disabled', 'true');
      empty.textContent = t('composer.modelChip.noModel');
      modelMenu.appendChild(empty);
    }
  };

  const renderAskThinkMenu = () => {
    const sid = getSessionId() || '';
    const snap = thinkSnapshot(sid);
    thinkMenu.textContent = '';
    for (const effort of EFFORT_OPTIONS) {
      const label = effort === 'off'
        ? t('settings.thinkingEffort.off')
        : t('composer.think.level.' + effort);
      const row = menuRow({
        ref: effort,
        text: label,
        current: snap.effort === effort,
      });
      row.dataset.effort = effort;
      thinkMenu.appendChild(row);
    }
  };

  const renderAskSafetyMenu = () => {
    const sid = getSessionId() || '';
    buildSafetyMenuRows(safetyMenu, safetySnapshot(sid));
  };

  const refresh = () => {
    if (!bar.isConnected) return;
    const sid = getSessionId() || '';
    if (sid && sid !== askCatalogSid) {
      askCatalogSid = sid;
      askCatalog = [];
      sendWs({ type: 'getModelOptions', sessionId: sid });
    }
    renderAskSafety();
    renderAskModel();
    renderAskThink();
  };

  safetyChip.addEventListener('click', ev => {
    ev.preventDefault();
    ev.stopPropagation();
    if (!safetyMenu.hidden) {
      closeMenus();
      return;
    }
    closeMenus();
    renderAskSafetyMenu();
    safetyMenu.hidden = false;
    safetyChip.setAttribute('aria-expanded', 'true');
    placePopover(safetyMenu, safetyChip, { maxWidth: 240, minWidth: 156, align: 'center' });
  });

  safetyMenu.addEventListener('click', ev => {
    const row = ev.target instanceof Element ? /** @type {HTMLButtonElement|null} */ (ev.target.closest('button')) : null;
    if (!row || row.disabled) return;
    const mode = row.dataset.mode || '';
    const sid = getSessionId() || '';
    closeMenus();
    if (!sid) return;
    const next = SAFETY_MODES.includes(mode) ? mode : null;
    state.sessionSafetyOverrides ||= {};
    state.safetyModes ||= {};
    if (next) {
      state.sessionSafetyOverrides[sid] = next;
      state.safetyModes[sid] = next;
    } else {
      delete state.sessionSafetyOverrides[sid];
      state.safetyModes[sid] = safetySnapshot(sid).inherited;
    }
    renderAskSafety();
    sendWs({ type: 'setSessionSafetyMode', sessionId: sid, safetyMode: next });
  });

  thinkChip.addEventListener('click', ev => {
    ev.preventDefault();
    ev.stopPropagation();
    if (!thinkMenu.hidden) {
      closeMenus();
      return;
    }
    closeMenus();
    renderAskThinkMenu();
    thinkMenu.hidden = false;
    thinkChip.setAttribute('aria-expanded', 'true');
    placePopover(thinkMenu, thinkChip, { maxWidth: 200, minWidth: 132, align: 'center' });
  });

  thinkMenu.addEventListener('click', ev => {
    const row = ev.target instanceof Element ? /** @type {HTMLButtonElement|null} */ (ev.target.closest('button')) : null;
    if (!row || row.disabled) return;
    const effort = row.dataset.effort || row.dataset.ref || '';
    const sid = getSessionId() || '';
    closeMenus();
    if (!sid) return;
    const nextThinking = effort === 'off'
      ? { enabled: false, budgetTokens: 32000 }
      : { enabled: true, effort, budgetTokens: EFFORT_BUDGETS[effort] ?? 32000 };
    if (!state.sessionThinkingSelections) state.sessionThinkingSelections = {};
    state.sessionThinkingSelections[sid] = nextThinking;
    renderAskThink();
    sendWs({ type: 'setSessionThinking', sessionId: sid, thinking: nextThinking });
  });

  modelChip.addEventListener('click', ev => {
    ev.preventDefault();
    ev.stopPropagation();
    if (!modelMenu.hidden) {
      closeMenus();
      return;
    }
    closeMenus();
    const sid = getSessionId() || '';
    if (sid) sendWs({ type: 'getModelOptions', sessionId: sid });
    askMenuLevel = 'providers';
    askMenuProvider = '';
    renderAskModelMenu();
    modelMenu.hidden = false;
    modelChip.setAttribute('aria-expanded', 'true');
    placePopover(modelMenu, modelChip, { maxWidth: 260, minWidth: 180, align: 'right' });
  });

  modelMenu.addEventListener('click', ev => {
    const row = ev.target instanceof Element ? /** @type {HTMLButtonElement|null} */ (ev.target.closest('button')) : null;
    if (!row) return;
    if (row.dataset.action === 'back') {
      askMenuLevel = 'providers';
      askMenuProvider = '';
      renderAskModelMenu();
      placePopover(modelMenu, modelChip, { maxWidth: 260, minWidth: 180, align: 'right' });
      return;
    }
    if (row.disabled) return;
    const ref = row.dataset.ref || '';
    if (askMenuLevel === 'providers' && ref !== '') {
      askMenuProvider = ref;
      askMenuLevel = 'models';
      renderAskModelMenu();
      placePopover(modelMenu, modelChip, { maxWidth: 260, minWidth: 180, align: 'right' });
      return;
    }
    const sid = getSessionId() || '';
    closeMenus();
    if (!sid) return;
    if (!state.sessionModelSelections) state.sessionModelSelections = {};
    if (ref) state.sessionModelSelections[sid] = ref;
    else delete state.sessionModelSelections[sid];
    renderAskModel();
    sendWs({ type: 'setSessionModel', sessionId: sid, modelRef: ref || null });
  });

  const onPointerDown = ev => {
    const node = ev.target instanceof Node ? ev.target : null;
    if (!node) return;
    if (!modelMenu.contains(node) && !modelChip.contains(node) && !thinkMenu.contains(node) && !thinkChip.contains(node) && !safetyMenu.contains(node) && !safetyChip.contains(node)) {
      closeMenus();
    }
  };
  const onKeyDown = ev => {
    if (ev.key === 'Escape') closeMenus();
  };
  const onResize = () => closeMenus();
  document.addEventListener('pointerdown', onPointerDown);
  document.addEventListener('keydown', onKeyDown);
  window.addEventListener('resize', onResize);

  onMessage('modelOptions', msg => {
    if (!bar.isConnected) return;
    const sid = getSessionId() || '';
    if (!msg || !sid || msg.sessionId !== sid) return;
    askCatalog = Array.isArray(msg.models) ? msg.models.filter(m => m && m.ref) : [];
    renderAskModel();
    renderAskSafety();
    if (!modelMenu.hidden) {
      renderAskModelMenu();
      placePopover(modelMenu, modelChip, { maxWidth: 260, minWidth: 180, align: 'right' });
    }
  });
  for (const type of ['configData', 'configUpdated', 'sessionModelSet', 'sessionThinkingSet', 'sessionSafetyModeSet', 'askState']) {
    onMessage(type, () => queueMicrotask(() => refresh()));
  }

  refresh();
  return {
    refresh,
    destroy: () => {
      closeMenus();
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('resize', onResize);
      safetyMenu.remove();
      thinkMenu.remove();
      modelMenu.remove();
      chips.remove();
      bar.classList.remove('composer-has-chips');
    },
  };
}
