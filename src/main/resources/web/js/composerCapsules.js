// composerCapsules.js — 主输入条的两枚胶囊：模型胶囊（切换本会话模型）+ 状态胶囊
// （会话真实运行状态）。作者令 2026-12-06 09:22：
// 「给我们主对话框 像一般agent一样的加上胶囊 可以切换模型的能力 然后在语音气泡
//   下面加上胶囊文字显示当前状态 几个字的 比如工作中」。
//
// 纪律（本批硬约束）：
// ① 两枚胶囊都是**读面**：显示值只取自引擎/状态镜像里的真值，前端不猜、不写死、
//    不做「一直工作中」这种假态（无活动 ⇒ 空闲）。
// ② 模型可选清单只来自引擎 WS `modelOptions`（WsConfigHandlers：providerRegistry
//    .getAllModelsDetailed + sessions 级 override 解析），本地不硬编模型名；
//    切换走引擎现役接口 `setSessionModel`（落 sessionModelOverrides ⇒ 对后续请求
//    真实生效，不复制一套前端选择态）。
// ③ 状态只由既有权威源派生（state.busySessionIds ← sessionBusy/sessionBusyStates
//    引擎帧；state.compactingSessionIds ← compactStart/compactEnd；askPending
//    待答镜像 ← hub 权威快照；state.connected ← WS 连接态）。
// ④ 视觉不新开一套胶囊：模型胶囊直接用 .mchain-chip（模型引用胶囊族，含
//    .restricted 灰显与 .mchip-window 小注），状态胶囊沿用同一外壳、只加状态点。
//
// 装配：main.js 在 initPendingAsks/Sync 之后调 initComposerCapsules()（此时
// chatMount 已把 #input-bar 填好）。模板本身不动（chatUi 的 MAIN_COMPOSER_SHELL
// 要保持 outerHTML 零字节差），两枚胶囊由本模块在 #input-bar 内建**保留槽**。
import state from './state.js';
import { t } from './i18n.js';
import { onMessage, sendWs } from './ws.js';
import { pendingAskCountForSession } from './askPending.js';

/** 槽位根（绝对定位在输入条底部保留带内）。 */
export const CHIPS_ID = 'composer-chips';
export const MODEL_CHIP_ID = 'composer-model-chip';
export const STATUS_CHIP_ID = 'composer-status-chip';
export const STATUS_TEXT_ID = 'composer-status-text';
export const MODEL_MENU_ID = 'composer-model-menu';

/** 状态词（展示面）——映射表见 #statusSnapshot。 */
const STATUS_IDLE = 'idle';
const STATUS_WORKING = 'working';
const STATUS_WAITING = 'waiting';
const STATUS_COMPACTING = 'compacting';
const STATUS_OFFLINE = 'offline';

/**
 * engine 侧 modelOptions 帧的选项行。
 * @typedef {Object} ModelOption
 * @property {string} ref
 * @property {string} [label]
 * @property {string} [description]
 * @property {boolean} [disabled]
 * @property {string} [disabledReason]
 */

/** @type {ModelOption[]} 最近一帧 modelOptions 的可选清单（引擎权威，非本地常量）。 */
let catalog = [];
/** @type {string} catalog 对应会话（防跨会话串味）。 */
let catalogSessionId = '';
/** @type {string} 引擎回报的会话级 override ref（'' = 跟随配置）。 */
let sessionOverride = '';
/** @type {string} 引擎回报的 override 来源（'override' | 'follow'）。 */
let overrideSource = 'follow';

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

/** 当前已渲染的状态（变更守卫：同值不写 DOM ⇒ 无跳动、无重排）。 */
let renderedStatus = '';
/** 当前已渲染的模型文案。 */
let renderedModel = '';
/** @type {number|null} */
let pollTimer = null;

// ── 短名 ────────────────────────────────────────────────────────────────
/**
 * ref → 可读短名。引擎 label 形如「provider / model」；缺失时退到 model 段。
 * @param {string} ref
 * @returns {string}
 */
function shortName(ref) {
  const raw = String(ref || '');
  const model = raw.includes('/') ? raw.slice(raw.indexOf('/') + 1) : raw;
  return model || raw;
}

/**
 * ref → 展示标签：优先引擎 label，其次缺省短名（永不显示裸 ref）。
 * @param {string} ref
 * @returns {string}
 */
function labelFor(ref) {
  if (!ref) return '';
  const hit = catalog.find(m => m && m.ref === ref);
  if (hit && hit.label) return hit.label;
  return shortName(ref);
}

// ── 状态源（唯一判据，展示词映射在此单点）──────────────────────────────
/**
 * 会话运行状态的**真实**来源快照。顺序即优先级：
 *   离线（WS 断开） > 等待确认（hub 待答镜像里本会话有卡） >
 *   整理中（compactStart..compactEnd） > 工作中（引擎 sessionBusy 帧置位） > 空闲。
 * 无任何活动 ⇔ 'idle'（绝不因为「刚跑过」就留在工作中）。
 * @returns {{state: string, source: string}}
 */
export function statusSnapshot() {
  const sid = state.activeSessionId || '';
  if (!state.connected) return { state: STATUS_OFFLINE, source: 'state.connected=false' };
  if (sid && pendingAskCountForSession(sid) > 0) {
    return { state: STATUS_WAITING, source: 'askPending:count>0' };
  }
  if (sid && state.compactingSessionIds.has(sid)) {
    return { state: STATUS_COMPACTING, source: 'state.compactingSessionIds' };
  }
  if (sid && state.busySessionIds.has(sid)) {
    return { state: STATUS_WORKING, source: 'state.busySessionIds' };
  }
  return { state: STATUS_IDLE, source: 'none' };
}

/** @param {string} s @returns {string} */
function statusWord(s) {
  if (s === STATUS_OFFLINE) return t('composer.status.offline');
  if (s === STATUS_WAITING) return t('composer.status.waiting');
  if (s === STATUS_COMPACTING) return t('composer.status.compacting');
  if (s === STATUS_WORKING) return t('composer.status.working');
  return t('composer.status.idle');
}

// ── 模型读面 ────────────────────────────────────────────────────────────
/**
 * 胶囊文案 = 引擎侧**实际生效**值：
 *  - 会话级 override（modelOptions.source==='override'）⇒ 该 ref 的引擎 label；
 *  - 否则 = 跟随配置：显示最近一轮**真实使用**的模型（usageUpdate 帧 model，
 *    引擎 B2 上报），没有读数时显示「默认」。
 * @returns {{text: string, ref: string, source: string}}
 */
export function modelSnapshot() {
  const sid = state.activeSessionId || '';
  const selected = (state.sessionModelSelections && sid && state.sessionModelSelections[sid]) || '';
  if (selected) {
    return { text: labelFor(selected), ref: selected, source: 'session-override' };
  }
  const used = (state.sessionModelInfo && sid && state.sessionModelInfo[sid] && state.sessionModelInfo[sid].model) || '';
  if (used) return { text: shortName(used), ref: String(used), source: 'follow-last-used' };
  return { text: t('composer.modelChip.follow'), ref: '', source: 'follow' };
}

/**
 * 选项不可选的原因（只认引擎/配置里的既成事实，不猜）。
 * @param {ModelOption} opt
 * @returns {string} '' = 可选
 */
function disabledReason(opt) {
  if (opt.disabled) return opt.disabledReason || t('composer.modelChip.reason.disabled');
  const ref = String(opt.ref || '');
  const pid = ref.includes('/') ? ref.slice(0, ref.indexOf('/')) : '';
  const providers = (state.parsedConfig && state.parsedConfig.llm && state.parsedConfig.llm.providers) || {};
  if (pid && providers[pid] && providers[pid].disabled === true) {
    return t('composer.modelChip.reason.disabled');
  }
  if (pid && Object.keys(providers).length && !providers[pid]) {
    return t('composer.modelChip.reason.unknown');
  }
  return '';
}

// ── 渲染 ────────────────────────────────────────────────────────────────
function renderStatus() {
  if (!statusChipEl || !statusTextEl) return;
  const snap = statusSnapshot();
  const word = statusWord(snap.state);
  if (snap.state !== renderedStatus) {
    renderedStatus = snap.state;
    statusChipEl.dataset.state = snap.state;
    statusChipEl.title = t('composer.status.title') + ' · ' + snap.source;
  }
  if (word !== statusTextEl.textContent) statusTextEl.textContent = word;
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

/**
 * 菜单行（DOM 构建器写法，文本全走 textContent —— 组件契约 R5）。
 * @param {ModelOption} opt
 * @param {boolean} isCurrent
 * @returns {HTMLButtonElement}
 */
function buildMenuRow(opt, isCurrent) {
  const row = document.createElement('button');
  row.type = 'button';
  row.className = 'composer-model-item';
  row.dataset.ref = opt.ref;
  row.setAttribute('role', 'option');
  if (isCurrent) row.setAttribute('aria-selected', 'true');
  const name = document.createElement('span');
  name.className = 'composer-model-item-name';
  name.textContent = opt.label || shortName(opt.ref);
  row.appendChild(name);
  if (opt.description) {
    const desc = document.createElement('span');
    desc.className = 'composer-model-item-desc';
    desc.textContent = opt.description;
    row.appendChild(desc);
  }
  const reason = disabledReason(opt);
  if (reason) {
    row.disabled = true;
    row.classList.add('restricted');
    row.setAttribute('aria-disabled', 'true');
    const why = document.createElement('span');
    why.className = 'mchip-window';
    why.textContent = reason;
    row.appendChild(why);
  }
  return row;
}

function renderMenu() {
  if (!modelMenuEl) return;
  const sid = state.activeSessionId || '';
  const current = (state.sessionModelSelections && sid && state.sessionModelSelections[sid]) || '';
  modelMenuEl.textContent = '';
  const head = document.createElement('div');
  head.className = 'composer-model-menu-head';
  head.textContent = t('composer.modelChip.menuTitle');
  modelMenuEl.appendChild(head);
  // 「跟随配置」= 清会话 override（引擎侧 modelRef null 分支）。
  const follow = document.createElement('button');
  follow.type = 'button';
  follow.className = 'composer-model-item';
  follow.dataset.ref = '';
  follow.setAttribute('role', 'option');
  if (!current) follow.setAttribute('aria-selected', 'true');
  const followName = document.createElement('span');
  followName.className = 'composer-model-item-name';
  followName.textContent = t('composer.modelChip.follow');
  follow.appendChild(followName);
  modelMenuEl.appendChild(follow);
  for (const opt of catalog) {
    if (!opt || !opt.ref) continue;
    modelMenuEl.appendChild(buildMenuRow(opt, opt.ref === current));
  }
}

function placeMenu() {
  if (!modelMenuEl || !modelChipEl) return;
  const r = modelChipEl.getBoundingClientRect();
  const width = Math.min(300, Math.max(200, window.innerWidth - 24));
  modelMenuEl.style.width = width + 'px';
  modelMenuEl.style.left = Math.max(6, Math.min(r.left, window.innerWidth - width - 6)) + 'px';
  // 输入条在底部：优先向上展开，空间不足则向下。
  modelMenuEl.dataset.flip = 'up';
  modelMenuEl.style.top = '0px';
  modelMenuEl.style.bottom = 'auto';
  const h = modelMenuEl.offsetHeight || 240;
  if (r.top - h - 6 < 6) {
    modelMenuEl.dataset.flip = 'down';
    modelMenuEl.style.top = Math.round(r.bottom + 6) + 'px';
  } else {
    modelMenuEl.style.top = Math.round(r.top - h - 6) + 'px';
  }
}

function openMenu() {
  if (!modelMenuEl || !modelChipEl) return;
  const sid = state.activeSessionId || '';
  // 打开即向引擎要一次权威清单（不在前端攒状态）。
  if (sid) sendWs({ type: 'getModelOptions', sessionId: sid });
  renderMenu();
  modelMenuEl.hidden = false;
  modelChipEl.setAttribute('aria-expanded', 'true');
  placeMenu();
  const cur = modelMenuEl.querySelector('[aria-selected="true"]');
  if (cur && typeof /** @type {HTMLElement} */ (cur).focus === 'function') /** @type {HTMLElement} */ (cur).focus();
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

/**
 * 选中一项：直接把选择交给引擎（setSessionModel），显示值等引擎回执
 * （sessionModelSet 帧）后再更新 —— 「选中即生效」由服务端确认，不由前端自答。
 * @param {string} ref '' = 跟随配置
 */
function chooseModel(ref) {
  const sid = state.activeSessionId || '';
  closeModelMenu();
  if (!sid) return;
  sendWs({ type: 'setSessionModel', sessionId: sid, modelRef: ref || null });
}

// ── 装配 ────────────────────────────────────────────────────────────────
function buildChips(bar) {
  chipsEl = document.createElement('div');
  chipsEl.className = 'composer-chips';
  chipsEl.id = CHIPS_ID;

  statusChipEl = document.createElement('div');
  statusChipEl.className = 'mchain-chip composer-status';
  statusChipEl.id = STATUS_CHIP_ID;
  statusChipEl.dataset.state = STATUS_IDLE;
  statusChipEl.setAttribute('role', 'status');
  statusChipEl.setAttribute('aria-live', 'polite');
  const dot = document.createElement('span');
  dot.className = 'composer-status-dot';
  dot.setAttribute('aria-hidden', 'true');
  statusChipEl.appendChild(dot);
  statusTextEl = document.createElement('span');
  statusTextEl.className = 'composer-status-text';
  statusTextEl.id = STATUS_TEXT_ID;
  statusTextEl.textContent = statusWord(STATUS_IDLE);
  statusChipEl.appendChild(statusTextEl);

  modelChipEl = document.createElement('button');
  modelChipEl.type = 'button';
  modelChipEl.className = 'mchain-chip composer-model';
  modelChipEl.id = MODEL_CHIP_ID;
  modelChipEl.setAttribute('aria-haspopup', 'listbox');
  modelChipEl.setAttribute('aria-expanded', 'false');
  modelChipEl.setAttribute('aria-controls', MODEL_MENU_ID);
  modelChipEl.textContent = t('composer.modelChip.follow');

  chipsEl.appendChild(statusChipEl);
  chipsEl.appendChild(modelChipEl);
  bar.appendChild(chipsEl);
  // 保留带：输入条底部让出胶囊带高度（固定高度容器 ⇒ 状态切换零位移）。
  bar.classList.add('composer-has-chips');

  modelMenuEl = document.createElement('div');
  modelMenuEl.className = 'composer-model-menu';
  modelMenuEl.id = MODEL_MENU_ID;
  modelMenuEl.setAttribute('role', 'listbox');
  modelMenuEl.hidden = true;
  document.body.appendChild(modelMenuEl);

  modelChipEl.addEventListener('click', ev => {
    ev.preventDefault();
    ev.stopPropagation();
    toggleMenu();
  });
  modelMenuEl.addEventListener('click', ev => {
    const row = /** @type {HTMLElement|null} */ (ev.target instanceof Element
      ? ev.target.closest('.composer-model-item')
      : null);
    if (!row || /** @type {HTMLButtonElement} */ (row).disabled) return;
    chooseModel(row.dataset.ref || '');
  });
  document.addEventListener('pointerdown', ev => {
    const node = ev.target instanceof Node ? ev.target : null;
    if (!node) return;
    if (modelMenuEl && modelMenuEl.contains(node)) return;
    if (modelChipEl && modelChipEl.contains(node)) return;
    closeModelMenu();
  });
  document.addEventListener('keydown', ev => {
    if (ev.key === 'Escape') closeModelMenu();
  });
  window.addEventListener('resize', () => closeModelMenu());
}

function refreshAll() {
  // 会话切换 ⇒ 清单必须重新问引擎（不同会话的 override 不同）。
  const sid = state.activeSessionId || '';
  if (sid !== catalogSessionId) {
    catalogSessionId = sid;
    catalog = [];
    overrideSource = 'follow';
    if (sid) sendWs({ type: 'getModelOptions', sessionId: sid });
    renderMenu();
  }
  renderStatus();
  renderModel();
}

/**
 * 装配两枚胶囊（幂等）。
 * @returns {void}
 */
export function initComposerCapsules() {
  const bar = document.getElementById('input-bar');
  if (!bar) return;
  if (document.getElementById(CHIPS_ID)) return; // 已装配
  if (document.getElementById('input')) buildChips(bar);

  onMessage('modelOptions', msg => {
    if (!msg || msg.sessionId !== (state.activeSessionId || '')) return;
    catalog = Array.isArray(msg.models) ? msg.models.filter(m => m && m.ref) : [];
    sessionOverride = msg.current || '';
    overrideSource = msg.source === 'override' ? 'override' : 'follow';
    renderModel();
    if (modelMenuEl && !modelMenuEl.hidden) {
      renderMenu();
      placeMenu();
    }
  });
  for (const type of ['sessionModelSet', 'modelChanged', 'usageUpdate', 'done',
    'sessionBusy', 'sessionBusyStates', 'compactStart', 'compactEnd', 'askUser']) {
    onMessage(type, () => refreshAll());
  }
  window.addEventListener('session-compacting', () => renderStatus());
  window.addEventListener('composer-status-refresh', () => renderStatus());

  // 对账节拍：状态/待答镜像/会话切换由多处状态变更驱动（引擎帧分散在 main.js
  // 各处理器里），这里只做**读**：同值不写 DOM，不产生重排。
  if (pollTimer === null) pollTimer = setInterval(() => { refreshAll(); }, 1000);
  refreshAll();
  renderStatus();
  renderModel();

  // 只读测试钩子（不承载行为，只暴露胶囊自己的读数与状态源判定）。
  /** @type {any} */ (window).__composerCapsules = () => ({
    status: statusSnapshot(),
    statusText: statusTextEl ? statusTextEl.textContent || '' : '',
    model: modelSnapshot(),
    modelText: modelChipEl ? modelChipEl.textContent || '' : '',
    catalogCount: catalog.length,
    overrideRef: sessionOverride,
    overrideSource
  });
}
